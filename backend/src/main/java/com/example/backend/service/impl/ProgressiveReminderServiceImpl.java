package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.common.util.DrugDisplayName;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.model.enums.EventType;
import com.example.backend.model.enums.ReminderStage;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.GuardianAlertNotifier;
import com.example.backend.service.ProgressiveReminderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 渐进式提醒服务实现
 * <p>
 * 一顿药四声（阈值全部来自 {@link DoseTimeline}，本类不再自带任何分钟数）：
 * <pre>
 *   none → pre_remind(T-10) → due_now(T) → remind_again(T+10) → notify_family(T+15，落漏服)
 * </pre>
 * 说明：原 overdue 阶段已合并到 notify_family，避免到时提醒关闭后1分钟又反复弹窗。
 * <p>
 * <b>2026-09-23 的调整（少爷拍板）</b>：提前量 15→10；新增 T+10 的「再次提醒您服药」一档；
 * 通知家属的阈值 10→15 分钟。改前这里写死 15 与 10，而 {@code PlanServiceImpl} 的展示层
 * 写死 +10 落漏服 —— 于是「再次提醒」这一声根本没有出现的余地：刚过 10 分钟，
 * 那一行在接口里已经变成"漏服"、被前端从到点清单里过滤掉了。
 * 现在三处口径都指向 {@link DoseTimeline}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProgressiveReminderServiceImpl implements ProgressiveReminderService {


    private final MedicationPlanMapper medicationPlanMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final UserMedicineBoxMapper userMedicineBoxMapper;
    private final ElderNotificationService elderNotificationService;
    /** 通知家属只有这一处出口（与定时提醒那条线共用），本类不再自己查关系表、发短信 */
    private final GuardianAlertNotifier guardianAlertNotifier;

    @Override
    public void processProgressiveReminders() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalTime now = LocalTime.now(BUSINESS_ZONE);

        // 查询今日所有 pending 状态的用药计划
        LambdaQueryWrapper<MedicationPlan> query = new LambdaQueryWrapper<>();
        query.eq(MedicationPlan::getPlanDate, today)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode());
        List<MedicationPlan> pendingPlans = medicationPlanMapper.selectList(query);

        int preRemindCount = 0;
        int dueNowCount = 0;
        int remindAgainCount = 0;
        int familyNotifyCount = 0;

        for (MedicationPlan plan : pendingPlans) {
            // 目标档只按「现在几点」算，不按"当前档再走一步"推：
            // 后端重启、调度停摆之后补扫时，一次就能追到此刻该在的那一档，
            // 不然一条早就过了 15 分钟的 pending 还得重新把四声逐次走一遍才算漏服。
            LocalTime slotTime = DoseTimeline.slotTime(plan.getTimeSlot());
            ReminderStage current = ReminderStage.fromCode(plan.getReminderStage());
            ReminderStage target = stageAt(slotTime, now);

            // 只许往前走：跨过一次就不再回头（同一档也不重复推送）
            if (target.rank() <= current.rank()) {
                continue;
            }

            updatePlanStage(plan, target.getCode());

            switch (target) {
                case PRE_REMIND -> {
                    sendPreRemindNotification(plan);
                    preRemindCount++;
                }
                case DUE_NOW -> {
                    sendDueNowNotification(plan);
                    dueNowCount++;
                }
                case REMIND_AGAIN -> {
                    sendRemindAgainNotification(plan);
                    remindAgainCount++;
                }
                case NOTIFY_FAMILY -> {
                    notifyFamily(plan);
                    familyNotifyCount++;
                }
                default -> {
                }
            }
        }

        if (preRemindCount + dueNowCount + remindAgainCount + familyNotifyCount > 0) {
            log.info("渐进式提醒处理完成 - 提前提醒: {}, 到时: {}, 再次提醒: {}, 通知家属: {}",
                    preRemindCount, dueNowCount, remindAgainCount, familyNotifyCount);
        }
    }

    /**
     * 此刻这一顿该处在哪一档。
     * <p>
     * 提前量之前返回 {@link ReminderStage#NONE}（"还没到点，什么都别弹"），
     * 这也是「往前的时间一律不许提醒、也不许记」的那条线。
     */
    private ReminderStage stageAt(LocalTime slotTime, LocalTime now) {
        if (!now.isBefore(slotTime.plusMinutes(DoseTimeline.OVERDUE_AFTER_MINUTES))) {
            return ReminderStage.NOTIFY_FAMILY;
        }
        if (!now.isBefore(slotTime.plusMinutes(DoseTimeline.REMIND_AGAIN_AFTER_MINUTES))) {
            return ReminderStage.REMIND_AGAIN;
        }
        if (!now.isBefore(slotTime)) {
            return ReminderStage.DUE_NOW;
        }
        if (!now.isBefore(slotTime.minusMinutes(DoseTimeline.PRE_REMIND_MINUTES))) {
            return ReminderStage.PRE_REMIND;
        }
        return ReminderStage.NONE;
    }

    /**
     * 更新计划提醒阶段
     */
    private void updatePlanStage(MedicationPlan plan, String stage) {
        LambdaUpdateWrapper<MedicationPlan> update = new LambdaUpdateWrapper<>();
        update.eq(MedicationPlan::getId, plan.getId())
                .set(MedicationPlan::getReminderStage, stage);
        medicationPlanMapper.update(null, update);
        plan.setReminderStage(stage);
    }

    /**
     * 阶段1：提前提醒 - 通过WebSocket推送温和提醒
     */
    private void sendPreRemindNotification(MedicationPlan plan) {
        String drugName = getDrugName(plan);
        String timeSlotLabel = DoseTimeline.slotLabel(plan.getTimeSlot());
        String title = "即将到服药时间";
        String content = String.format("您%s的%s将在%d分钟后需要服用，请做好准备。",
                timeSlotLabel, drugName, DoseTimeline.PRE_REMIND_MINUTES);

        try {
            elderNotificationService.createNotification(
                    plan.getUserId(), EventType.MEDICATION_REMINDER.getCode(), title, content, null);
        } catch (Exception e) {
            log.warn("提前提醒推送失败 - planId: {}", plan.getId(), e);
        }
    }

    /**
     * 阶段2：到时提醒 - 通过WebSocket推送正常提醒
     */
    private void sendDueNowNotification(MedicationPlan plan) {
        String drugName = getDrugName(plan);
        String timeSlotLabel = DoseTimeline.slotLabel(plan.getTimeSlot());
        String title = "该服药了";
        String content = String.format("您%s的%s已到服药时间，请及时服用。", timeSlotLabel, drugName);

        try {
            elderNotificationService.createNotification(
                    plan.getUserId(), EventType.MEDICATION_REMINDER.getCode(), title, content, null);
        } catch (Exception e) {
            log.warn("到时提醒推送失败 - planId: {}", plan.getId(), e);
        }
    }

    /**
     * 阶段3：再次提醒（T+10 分钟）。
     * <p>
     * 措辞按"尊重老人"写：「再次提醒您服药」，不写「您还没吃」「该吃药了」这类催命口气 ——
     * 这一声响起时他可能正忙着、或者正在厨房倒水，被质问一句会觉得自己被盯着。
     * 内容里也只陈述事实（还没有记录），把要不要现在吃留给他自己判断。
     */
    private void sendRemindAgainNotification(MedicationPlan plan) {
        String drugName = getDrugName(plan);
        String timeSlotLabel = DoseTimeline.slotLabel(plan.getTimeSlot());
        String title = "再次提醒您服药";
        String content = String.format("您%s的%s还没有记录服用，方便的话现在就服用吧。",
                timeSlotLabel, drugName);

        try {
            elderNotificationService.createNotification(
                    plan.getUserId(), EventType.MEDICATION_REMINDER.getCode(), title, content, null);
        } catch (Exception e) {
            log.warn("再次提醒推送失败 - planId: {}", plan.getId(), e);
        }
    }

    /**
     * 阶段3：通知家属 - 短信通知 + 标记漏服 + 老人端通知
     */
    @Transactional(rollbackFor = Exception.class)
    public void notifyFamily(MedicationPlan plan) {
        // 标记为漏服
        plan.setStatus(MedicationPlan.Status.MISSED.getCode());
        medicationPlanMapper.updateById(plan);

        String drugName = getDrugName(plan);
        String timeSlotLabel = DoseTimeline.slotLabel(plan.getTimeSlot());

        // 同时给老人端推送通知（让老人知道已通知家属）
        try {
            String elderTitle = "已通知家属";
            String elderContent = String.format("您%s的%s还没有记录服用，我们已告诉您的家属一声，方便时记得服用。",
                    timeSlotLabel, drugName);
            elderNotificationService.createNotification(
                    plan.getUserId(), EventType.MEDICATION_REMINDER.getCode(), elderTitle, elderContent, null);
        } catch (Exception e) {
            log.warn("老人端漏服通知推送失败 - planId: {}", plan.getId(), e);
        }

        // 查询老人姓名
        String elderName = guardianAlertNotifier.elderName(plan.getUserId());

        String message = String.format("【用药提醒】%s今日%s的%s已超时%d分钟未服用，请及时关注！",
                elderName, timeSlotLabel, drugName, DoseTimeline.OVERDUE_AFTER_MINUTES);

        // 发给谁、怎么发、单条失败怎么办 —— 全在 GuardianAlertNotifier 里（两条提醒线共用一处）
        // 带上锚点：家属端靠它知道这条漏服通知说的是"哪一顿"，
        // 才能在那条通知上长一颗「老人已经补服」。
        guardianAlertNotifier.notifyAll(plan.getUserId(), EventType.MISSED_DOSE.getCode(), message,
                "plan", plan.getId());

        log.info("已通知家属漏服情况 - planId: {}, elderId: {}", plan.getId(), plan.getUserId());
    }

    /**
     * 这盒药叫什么 —— 唯一口径见 {@link DrugDisplayName}。
     * <p>
     * 为什么要连药箱那一行一起查：从前这里只按 {@code drug_id} 取俗名，取不到就返回字面量
     * <b>「药物」</b>，而这两个字是<b>要印进家属短信</b>的：
     * 「【用药提醒】XX今日睡前的<b>药物</b>已超时15分钟未服用」——
     * 家属拿着这条短信根本不知道是哪盒药，等于没提醒。
     * 药箱那一行记的正是"这一盒"的名字（药品库里查不到的药只有这里记得住名字）。
     */
    private String getDrugName(MedicationPlan plan) {
        UserMedicineBox box = plan.getBoxItemId() == null
                ? null : userMedicineBoxMapper.selectById(plan.getBoxItemId());
        DrugBase drug = plan.getDrugId() == null
                ? null : drugBaseMapper.selectById(plan.getDrugId());
        return DrugDisplayName.ofBox(
                box == null ? null : box.getDrugName(),
                drug == null ? null : drug.getCommonName(),
                drug == null ? null : drug.getGenericName(),
                drug == null ? null : drug.getTradeName());
    }
}
