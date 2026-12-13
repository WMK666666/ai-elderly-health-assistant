package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 家属端-老人今日用药计划DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ElderMedicationPlanDTO {

    /**
     * 老人ID
     */
    private Long elderId;

    /**
     * 老人姓名
     */
    private String elderName;

    /**
     * 今日计划总数
     */
    private Integer totalCount;

    /**
     * 已服用数
     */
    private Integer takenCount;

    /**
     * 待服用数
     */
    private Integer pendingCount;

    /**
     * 漏服数
     */
    private Integer missedCount;

    /**
     * 补服数（家属核实后代记的那几顿）
     * <p>与「已服用」分开报：补服是"老人晚吃了、家属确认了"，不是按时服用，也不是漏服。</p>
     */
    private Integer lateTakenCount;

    /**
     * 完成进度百分比（0-100）
     */
    private Integer progressPercent;

    /**
     * 用药计划明细列表（<b>用药日历</b>那条线：一顿一顿）
     */
    private List<ElderMedicationPlanItemDTO> items;

    /**
     * 今日「<b>用药提醒</b>」那条线（一次一次）。
     *
     * <p><b>为什么家属端也要两条线（少爷 2026-09-25 方案 §六 B / §七 #12）</b>：
     * 上面 {@link #items} 只覆盖得到药箱里的药；医生开的<b>一包混搭药</b>几种配在一起、
     * 进不了药箱，只能靠提醒来记 —— 也就是说提醒线<b>同样承载医嘱</b>，
     * 只看日历线会让家属漏掉一半。两条线并排摆，不分轻重。
     */
    private List<ReminderRecordItemDTO> reminderItems;

    /**
     * 今日提醒线的完成情况（分母只含"到过点"的，进行中不进分母）。
     * <p>与日历线那几个计数同一做法：<b>数由后端算好，前端只显示</b>。
     */
    private CompletionStatsDTO reminderStats;
}
