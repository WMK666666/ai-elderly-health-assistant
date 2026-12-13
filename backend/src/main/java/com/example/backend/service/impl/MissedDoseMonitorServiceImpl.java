package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.SmsNotificationLogMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.entity.*;
import com.example.backend.model.enums.EventType;
import com.example.backend.model.enums.RelationStatus;
import com.example.backend.service.MissedDoseMonitorService;
import com.example.backend.service.SmsNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 漏服监控服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MissedDoseMonitorServiceImpl implements MissedDoseMonitorService {

    /**
     * 业务时区。这个类干的事是「扫出今天的漏服并通知家属」，而扫描条件是
     * {@code plan_date = 今天}，那个日期是按北京时间写进库的；容器却是 UTC ——
     * 裸用无参的 {@code LocalDate.now()} 会在北京 0:00~8:00 扫到<b>昨天</b>那一批，
     * 于是昨天的漏服被重复催、今天的漏服一条不催。
     */

    private final GuardianElderRelationMapper guardianElderRelationMapper;
    private final MedicationPlanMapper medicationPlanMapper;
    private final SmsNotificationLogMapper smsNotificationLogMapper;
    private final UserMapper userMapper;
    private final SmsNotificationService smsNotificationService;

    @Override
    public void checkMissedDoses() {
        log.info("开始检查漏服情况");

        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 查询所有今日的待服用计划
        LambdaQueryWrapper<MedicationPlan> planQuery = new LambdaQueryWrapper<>();
        planQuery.eq(MedicationPlan::getPlanDate, today)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode());
        List<MedicationPlan> pendingPlans = medicationPlanMapper.selectList(planQuery);

        int missedCount = 0;
        for (MedicationPlan plan : pendingPlans) {
            // 判断是否超时：根据时段判断是否已过时
            if (isOverdue(plan)) {
                // 标记为漏服
                plan.setStatus(MedicationPlan.Status.MISSED.getCode());
                medicationPlanMapper.updateById(plan);

                // 通知家属
                notifyGuardians(plan);
                missedCount++;
            }
        }

        log.info("漏服检查完成，共发现 {} 条漏服记录", missedCount);
    }

    /**
     * 判断用药计划是否超时。
     * <p>
     * <b>口径已统一到 {@link DoseTimeline}（2026-09-23）</b>：这里原来自带一套<B>完全不同的钟点</B>
     * —— 早 10:00 / 中 14:00 / 晚 21:00 / 睡前 23:00，与真正在跑的阶段机
     * （时段钟点 8/12/18/21 加 15 分钟）对"睡前那顿几点算漏"给出两个答案。
     * 两套阈值并存时，同一个老人会在 21:15 收到"已通知家属"、又在 23:15 被这套再算一遍。
     * <p>
     * 比较用的"现在几点"必须按业务时区取：容器跑在 UTC，裸用无参的 {@code LocalTime.now()}
     * 会整整差 8 小时 —— 北京 22 点（UTC 14 点）时晚上的药明明还没吃，
     * 判据却认为"还没到点"，于是这顿漏服要拖到北京时间次日凌晨 5 点以后才被扫出来。
     */
    private boolean isOverdue(MedicationPlan plan) {
        LocalTime now = LocalTime.now(BUSINESS_ZONE);
        return !now.isBefore(DoseTimeline.overdueAt(plan.getTimeSlot()));
    }

    /**
     * 通知家属漏服情况
     */
    private void notifyGuardians(MedicationPlan plan) {
        // 查询老人的监护人
        LambdaQueryWrapper<GuardianElderRelation> relationQuery = new LambdaQueryWrapper<>();
        relationQuery.eq(GuardianElderRelation::getElderId, plan.getUserId())
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(relationQuery);

        // 查询老人姓名
        SysUser elder = userMapper.selectById(plan.getUserId());
        String elderName = elder != null ? elder.getRealName() : "老人";

        String message = String.format("【用药提醒】%s今日%s时段的药物已超时%d分钟未服用，请关注！",
                elderName, DoseTimeline.slotLabel(plan.getTimeSlot()), DoseTimeline.OVERDUE_AFTER_MINUTES);

        for (GuardianElderRelation relation : relations) {
            // 查询监护人手机号
            SysUser guardian = userMapper.selectById(relation.getGuardianId());
            String phone = guardian != null ? guardian.getPhone() : "";

            try {
                smsNotificationService.sendNotification(
                        relation.getGuardianId(),
                        plan.getUserId(),
                        EventType.MISSED_DOSE.getCode(),
                        message,
                        phone
                );
            } catch (Exception e) {
                log.error("通知家属失败 - guardianId: {}, elderId: {}",
                        relation.getGuardianId(), plan.getUserId(), e);
            }
        }
    }
}
