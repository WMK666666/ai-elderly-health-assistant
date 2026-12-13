package com.example.backend.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.entity.GuardianElderRelation;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.VitalRecord;
import com.example.backend.model.enums.EventType;
import com.example.backend.model.enums.RelationStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 体征异常时<b>通知家属</b> —— 「同一天第二次仍异常」那一档（2026-09-27 少爷拍板）。
 *
 * <p><b>为什么第一次不通知（这是刻意的，不是漏了）</b>：老人测血压本来就容易紧张、
 * 一紧张就偏高（白大衣效应）。<b>测一次就惊动子女，副作用是他以后不敢测、或者测高了瞒着不记</b> ——
 * 那这个模块就废了。先给他一次自己复量的机会，既留了面子，也把"真高"和"一时紧张"分开了。
 *
 * <p><b>第二次才通知</b>，且同一人 / 同一类型 / 同一天<b>只通知一次</b>
 * （落点是 {@code elder_vital_record.guardian_notified}，且覆盖修改时<b>不重置</b>它）。
 *
 * <p>⚠️ <b>通知文案里的"前一次"数值，必须在覆盖写入之前取下来</b>：
 * 本表是按 {@code (user_id, sign_type, record_date)} 唯一、<b>后写覆盖前写</b>的，
 * 覆盖之后第一次的数值就不存在了。所以调用方要把"覆盖前那一行"一起传进来
 * （{@link #notifyGuardianIfNeeded} 的 {@code beforeRecord} 参数）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VitalAlertNotifier {

    private final GuardianElderRelationMapper guardianElderRelationMapper;
    private final SmsNotificationService smsNotificationService;
    private final UserMapper userMapper;
    private final VitalRecordService vitalRecordService;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * 视情况通知家属。相同时刻可能调用多次，但只有满足全部条件那次会真的发出去。
     *
     * @param elderId     老人 user_id
     * @param beforeRecord <b>覆盖写入之前</b>今天那一行（今天还没记过时为 {@code null}）
     * @param afterRecord  刚刚落库的那一行（覆盖后的最新值）
     * @param analysis     对应的分析结果（要拿它的 level / 类型名 / 文案）
     * @return 是否真的发了通知
     */
    public boolean notifyGuardianIfNeeded(Long elderId, VitalRecord beforeRecord,
                                          VitalRecord afterRecord, VitalAnalysis analysis) {
        // ① 今天第一次记 ⇒ 只提醒老人本人，不惊动家属
        if (beforeRecord == null) {
            log.debug("体征异常·今天第一次，只提醒本人 - elderId: {}, type: {}", elderId, afterRecord.getSignType());
            return false;
        }
        // ② 已经通知过了（覆盖修改不重置这个标记）⇒ 同日只通知一次
        if (beforeRecord.getGuardianNotified() != null && beforeRecord.getGuardianNotified() == 1) {
            log.debug("体征异常·今日已通知过家属，跳过 - elderId: {}, type: {}", elderId, afterRecord.getSignType());
            return false;
        }
        // ③ 这次不正常才通知 —— "第二次仍异常"里的"异常"说的是覆盖后的最新值
        if (analysis == null || "normal".equals(analysis.getLevel())) {
            log.debug("体征异常·最新值正常，不通知 - elderId: {}, type: {}", elderId, afterRecord.getSignType());
            return false;
        }

        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(
                new LambdaQueryWrapper<GuardianElderRelation>()
                        .eq(GuardianElderRelation::getElderId, elderId)
                        .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode()));
        if (relations == null || relations.isEmpty()) {
            log.info("体征异常·老人没有绑定家属，无法通知 - elderId: {}", elderId);
            return false;
        }

        String message = buildMessage(elderId, beforeRecord, afterRecord, analysis);
        int notified = 0;
        for (GuardianElderRelation relation : relations) {
            SysUser guardian = userMapper.selectById(relation.getGuardianId());
            String phone = guardian != null ? guardian.getPhone() : "";
            try {
                smsNotificationService.sendNotification(relation.getGuardianId(), elderId,
                        EventType.HEALTH_ALERT.getCode(), message, phone);
                notified++;
            } catch (Exception e) {
                // 一个家属发失败不影响其余人 —— notify_guardian 同款判据
                log.error("体征异常·通知家属失败 - guardianId: {}", relation.getGuardianId(), e);
            }
        }

        if (notified == 0) {
            log.warn("体征异常·通知一个都没发出去 - elderId: {}", elderId);
            return false;
        }

        // 落"已通知"标记。⚠️ 失败也不抛：老人的语音已经说完，这时候报错对他没有任何帮助，
        //    而失败(标记没落)的后果只是"再来一次会重复通知"，比打断链路轻。
        vitalRecordService.markGuardianNotified(afterRecord.getId());
        log.info("体征异常·已通知家属 - elderId: {}, type: {}, 通知人数: {}",
                elderId, afterRecord.getSignType(), notified);
        return true;
    }

    /**
     * 通知文案（方案 §4.4）—— <b>带具体数值</b>（少爷拍板）。
     *
     * <p>说清「<b>几点、多少、已经做过什么</b>」三件事，让家属不用回电话就能判断要不要紧张；
     * 但不写成让子女立刻冲回家的口气。
     *
     * <p>例：{@code 【王大爷】今天测血压又偏高了：这次 15:40 是 148/92（前一次 8:12 是 150/95）。
     * 已经提醒他复量过了，估计是刚才走路没歇够，您方便的话打个电话问问。}
     */
    private String buildMessage(Long elderId, VitalRecord beforeRecord,
                                VitalRecord afterRecord, VitalAnalysis analysis) {
        SysUser elder = userMapper.selectById(elderId);
        String elderName = elder != null && elder.getRealName() != null && !elder.getRealName().isBlank()
                ? elder.getRealName() : "老人";
        String typeLabel = analysis.getSignTypeLabel();
        String levelWord = "low".equals(analysis.getLevel()) ? "又偏低了" : "又偏高了";

        List<String> parts = new ArrayList<>();
        parts.add("【" + elderName + "】今天测" + typeLabel + levelWord + "：");
        parts.add("这次 " + readingText(afterRecord));
        String beforeReading = readingText(beforeRecord);
        if (!beforeReading.isBlank()) {
            parts.add("（前一次 " + beforeReading + "）");
        }
        parts.add("。已经提醒他复量过了，您方便的话打个电话问问。");
        return String.join("", parts);
    }

    /** 把一行记录写成「15:40 是 148/92」/「15:40 饭后 是 12.3」 */
    private String readingText(VitalRecord record) {
        if (record == null) {
            return "";
        }
        String time = record.getMeasuredAt() == null ? "" : record.getMeasuredAt().format(TIME_FMT) + " ";
        if (record.getSystolic() != null || record.getDiastolic() != null) {
            return time + "是 " + (record.getSystolic() == null ? "—" : record.getSystolic())
                    + "/" + (record.getDiastolic() == null ? "—" : record.getDiastolic());
        }
        if (record.getGlucose() != null) {
            return time + "是 " + record.getGlucose().stripTrailingZeros().toPlainString();
        }
        return "";
    }
}
