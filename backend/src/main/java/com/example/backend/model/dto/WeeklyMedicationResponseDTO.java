package com.example.backend.model.dto;

import lombok.Data;
import java.time.LocalDate;
import java.util.List;

/**
 * 一周用药记录（{@code GET /api/v1/plan/weekly}）—— <b>「用药日历 / 用药提醒」两条线并排</b>
 * （少爷 2026-09-25 方案 §六 A）。
 *
 * <p>从前这个响应只有日历线，于是老人端的一周记录里<b>压根看不到提醒</b> ——
 * 医生开的「一包混搭药」进不了药箱、只能靠提醒记，那部分就成了记录里的一个洞。
 *
 * <p><b>两组完成率由后端算好</b>（{@link #calendarStats} / {@link #reminderStats}）：
 * 前端只显示。界面上的数字原先是前端数数组长度数出来的，软删的顿照样被算进去
 * （少爷报的缺陷 1），所以这一轮的规矩是"数只有一个来源"。
 */
@Data
public class WeeklyMedicationResponseDTO {
    private LocalDate startDate;
    private LocalDate endDate;

    /** 用药日历那条线：每天那几顿 */
    private List<DailyMedicationDTO> dailyRecords;

    /** 用药提醒那条线：每天那几次（新增，与 {@link #dailyRecords} 同一天各占一组） */
    private List<DailyReminderDTO> dailyReminders;

    /** 用药日历线的完成情况（分子分母后端算好） */
    private CompletionStatsDTO calendarStats;

    /** 用药提醒线的完成情况（分子分母后端算好） */
    private CompletionStatsDTO reminderStats;
}
