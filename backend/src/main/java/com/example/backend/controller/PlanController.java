package com.example.backend.controller;

import com.example.backend.model.dto.ConfirmMedicationResponseDTO;
import com.example.backend.model.dto.TodayPlanResponseDTO;
import com.example.backend.model.dto.WeeklyMedicationResponseDTO;
import com.example.backend.model.dto.ReminderResponseDTO;
import com.example.backend.model.dto.AddToPlanRequest;
import com.example.backend.model.dto.MedicationActionRequest;
import com.example.backend.service.PlanService;
import com.example.backend.service.ProgressiveReminderService;
import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import com.example.backend.common.ResponseResult;
import com.example.backend.task.ScheduledTask;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

@RestController
@RequestMapping("/api/v1/plan")
@RequiredArgsConstructor
public class PlanController {

    private final PlanService planService;
    private final ScheduledTask scheduledTask;
    private final ProgressiveReminderService progressiveReminderService;

    /** 开发环境专用接口开关，生产环境由 application-prod 配置为 false */
    @Value("${app.development-endpoints-enabled:false}")
    private boolean developmentEndpointsEnabled;

    /**
     * 获取当前认证用户的ID（数据库主键）
     */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new RuntimeException("用户未认证");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 7.1 获取今日用药计划
     */
    @GetMapping("/today")
    public ResponseResult<TodayPlanResponseDTO> getTodayPlan() {
        return ResponseResult.success(planService.getTodayPlan());
    }

    /**
     * 7.2 确认服药
     */
    @PutMapping("/{planId}/confirm")
    public ResponseResult<ConfirmMedicationResponseDTO> confirmMedication(@PathVariable Long planId) {
        return ResponseResult.success("已记录服用", planService.confirmMedication(planId));
    }

    // ⚠️ 「7.3 跳过服药」`PUT /{planId}/skip` 已于 2026-09-25 **整个删除**（少爷拍板，方案 §五）：
    // 漏服是系统按时间判定的（T+15 扫描 + 通知家属），不该由老人一句话把判定权拿走，
    // 而且老人主动说「我忘了吃」恰恰最该让家属知道，原来这条路却悄悄记一笔、谁也不知道。
    // 实测库里 `skipped` / `cancelled` 都是 0 条 ⇒ 删掉不牵动任何历史数据。

    /**
     * 7.4 获取待提醒记录（轮询用）
     */
    @GetMapping("/reminders")
    public ResponseResult<List<ReminderResponseDTO>> getPendingReminders() {
        return ResponseResult.success(planService.getPendingReminders());
    }

    /**
     * 7.5 根据家庭药箱自动生成今日用药计划
     */
    @GetMapping("/generate-today")
    public ResponseResult<TodayPlanResponseDTO> generateDailyPlanFromMedicineBox() {
        Long userId = getCurrentUserId();
        return ResponseResult.success(planService.generateDailyPlanFromMedicineBox(userId));
    }

    /**
     * 7.6 将药箱中的药品添加到用药计划
     * <p>
     * 请求里可以带 {@code startDate / endDate}（2026-09-23 起）：老人在这一个弹窗里
     * 同时选"几点吃"和"从哪天吃到哪天"。不带就按今天一天排，之后由 0 点复制往下滚。
     * <p>
     * 日期解析放在这里、不放进 Service：Service 收的是 {@link LocalDate}，
     * 一份脏字符串不该传进事务里再失败。格式错要明说，静默当成 null 会变成
     * "老人填了 10 月 1 号，系统却按今天排"——他会一直等着 10 月的那次提醒。
     */
    @PostMapping("/add-from-box")
    public ResponseResult<Void> addBoxItemToPlan(@RequestBody AddToPlanRequest request) {
        Long userId = getCurrentUserId();
        planService.addBoxItemToMedicationPlan(userId, request.getBoxItemId(), request.getTimeSlots(),
                parsePlanDate(request.getStartDate(), "开始服药日期"),
                parsePlanDate(request.getEndDate(), "结束服药日期"),
                // 「怎么吃」两栏（2026-09-24 从加药页搬到这里）：为空 = 这次没说，后端保持原值
                request.getFrequency(), request.getDosage());
        return ResponseResult.success("已添加到用药日历", null);
    }

    /** 「yyyy-MM-dd」→ LocalDate；空/空白 = 没说（返回 null），格式错则明确报错 */
    private LocalDate parsePlanDate(String text, String fieldLabel) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(text.trim(), DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        } catch (DateTimeParseException e) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, fieldLabel + "格式不对，应该是 2026-09-23 这样");
        }
    }

    /**
     * 7.7 清空用户的所有用药计划（仅开发环境可用）
     */
    @DeleteMapping("/clear-all")
    public ResponseResult<Void> clearAllPlans() {
        ensureDevEndpoint();
        Long userId = getCurrentUserId();
        planService.clearAllPlans(userId);
        return ResponseResult.success("已清空所有用药计划", null);
    }

    /**
     * 7.8 获取一周内的用药记录（包括已删除但在查询范围内的记录）
     */
    @GetMapping("/weekly")
    public ResponseResult<WeeklyMedicationResponseDTO> getWeeklyMedicationRecords() {
        Long userId = getCurrentUserId();
        return ResponseResult.success(planService.getWeeklyMedicationRecords(userId));
    }

    /**
     * 7.9 统一用药操作接口（幂等）
     * 支持 confirm（确认服药，扣减库存）、skip（跳过服药，不扣减库存）、undo（撤销服药，恢复库存）
     */
    @PutMapping("/{planId}/action")
    public ResponseResult<ConfirmMedicationResponseDTO> executeMedicationAction(
            @PathVariable Long planId,
            @RequestBody MedicationActionRequest request) {
        Long userId = getCurrentUserId();
        if (request.getAction() == null || request.getAction().isEmpty()) {
            return ResponseResult.fail("参数错误：action 不能为空");
        }
        return ResponseResult.success(planService.executeMedicationAction(planId, userId, request.getAction()));
    }

    /**
     * 7.10 手动触发生成下一天用药计划（仅开发环境可用）
     * 生产环境由 app.development-endpoints-enabled=false 关闭
     */
    @PostMapping("/test/generate-next-day")
    public ResponseResult<Void> testGenerateNextDayPlan() {
        ensureDevEndpoint();
        scheduledTask.generateNextDayMedicationPlan();
        return ResponseResult.success("已手动触发生成下一天用药计划", null);
    }

    /**
     * 7.11 手动触发渐进式提醒扫描（仅开发环境可用）
     */
    @PostMapping("/test/progressive-reminder")
    public ResponseResult<Void> testProgressiveReminder() {
        ensureDevEndpoint();
        progressiveReminderService.processProgressiveReminders();
        return ResponseResult.success("已手动触发渐进式提醒扫描", null);
    }

    /**
     * 开发环境专用接口守卫：生产环境一律拒绝
     */
    private void ensureDevEndpoint() {
        if (!developmentEndpointsEnabled) {
            throw new BusinessException("该接口仅在开发环境可用");
        }
    }
}
