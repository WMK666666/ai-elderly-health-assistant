package com.example.backend.service;

/**
 * 渐进式提醒服务接口
 * 提醒阶段：none → pre_remind(T-10分钟) → due_now(T) → remind_again(T+10分钟) → notify_family(T+15分钟，落漏服)
 * <p>
 * 四个时刻的阈值只认 {@code com.example.backend.common.util.DoseTimeline}，本接口与实现都不自带分钟数。
 */
public interface ProgressiveReminderService {

    /**
     * 扫描并推进所有用药计划的提醒阶段
     * 由定时任务每分钟调用
     */
    void processProgressiveReminders();
}
