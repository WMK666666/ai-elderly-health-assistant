package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * 用药周报响应DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WeeklyReportResponse {
    
    /**
     * 报告ID
     */
    private String reportId;
    
    /**
     * 生成时间
     */
    private java.time.LocalDateTime generatedAt;
    
    /**
     * 用户ID
     */
    private Long userId;
    
    /**
     * 周报起始日期
     */
    private LocalDate startDate;
    
    /**
     * 周报结束日期
     */
    private LocalDate endDate;
    
    /**
     * 总体统计信息（<b>用药日历</b>那条线）
     */
    private ReportStatistics statistics;

    /**
     * 「用药提醒」那条线的完成情况（少爷 2026-09-25 方案 §六 B：两条线必须分开显示）。
     * <p>
     * <b>为什么不能跟 {@link #statistics} 合成一组</b>：两条线的<b>载体与粒度</b>不同 ——
     * 日历线是一顿一顿（{@code medication_plan}），提醒线是一次一次（{@code elder_reminder}）。
     * 医生开的「一包混搭药」进不了药箱、只能走提醒线，所以<b>提醒线也承载医嘱</b>，
     * 不能用"轻重"把它并掉。
     * <p>
     * 分母 / 分子由 {@code ReminderLineService} 按少爷口径算好（只算"到过点"的；
     * 分子只有老人自己确认的），前端只显示。
     */
    private CompletionStatsDTO reminderStats;

    /**
     * 每日详情列表
     */
    private List<DailySummary> dailySummaries;
    
    /**
     * AI生成的用药总结和建议
     */
    private String aiSummary;
    
    /**
     * 漏服药品列表
     */
    private List<String> missedDrugs;
    
    /**
     * 按时服药率最高的时段
     */
    private String bestTimeSlot;
    
    /**
     * 需要改进的时段
     */
    private String needsImprovementTimeSlot;
    
    /**
     * 完整报告文本（用于截图展示）
     */
    private String fullReportText;
    
    /**
     * 总体统计数据
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReportStatistics {
        /**
         * 总计划数
         */
        private Integer totalPlans;
        
        /**
         * 已服用数
         */
        private Integer takenCount;
        
        /**
         * 漏服数
         */
        private Integer missedCount;
        
        /**
         * 补服数（家属核实后代记：老人确实吃了，但不在医嘱那一顿的时间）
         * <p>与 {@link #complianceRate} **平行** —— 它既不进按时服药率的分子也不进分母，
         * 只是把"老人晚吃了、家属也确认了"这件事如实记下来，不让它永远挂在漏服上。</p>
         */
        private Integer lateTakenCount;
        
        /**
         * 跳过数
         */
        private Integer skippedCount;
        
        /**
         * 待服用数
         */
        private Integer pendingCount;
        
        /**
         * 按时服药率
         */
        private Double complianceRate;
        
        /**
         * 涉及药品种类数
         */
        private Integer drugVarietyCount;
    }
    
    /**
     * 每日汇总
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DailySummary {
        /**
         * 日期
         */
        private LocalDate date;
        
        /**
         * 星期几
         */
        private String dayOfWeek;
        
        /**
         * 当日计划数
         */
        private Integer totalPlans;
        
        /**
         * 已服用数
         */
        private Integer takenCount;
        
        /**
         * 漏服数
         */
        private Integer missedCount;
        
        /**
         * 当日合规率
         */
        private Double complianceRate;
        
        /**
         * 当日药品列表
         */
        private List<String> drugs;
    }
}
