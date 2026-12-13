package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * 一周用药记录里 <b>「用药提醒」那一行的某一天</b>。
 *
 * <p>与 {@link DailyMedicationDTO}（日历线）并列 —— 两条线同一天各占一组，
 * 界面上就是两行日期条（见少爷方案 §六 A）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DailyReminderDTO {

    private LocalDate date;

    /** 这一天响过（或正等着响）的每一次提醒，按时刻从早到晚 */
    private List<ReminderRecordItemDTO> items;

    /**
     * 这一天的完成情况（分母只含"已有结果"的那几次；"进行中"的不进分母）。
     * <p>与周总览那两组数同一口径 —— 7 格加起来必须等于总览（少爷方案 §六 C）。
     */
    private CompletionStatsDTO stats;
}
