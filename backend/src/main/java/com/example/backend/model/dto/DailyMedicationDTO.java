package com.example.backend.model.dto;

import lombok.Data;
import java.time.LocalDate;
import java.util.List;

/**
 * 一周用药记录里 <b>「用药日历」那一行的某一天</b>。
 *
 * <p><b>为什么要带 {@link #stats}</b>（少爷方案 §六 C）：界面上那格「已服 x / 共 y」
 * 从前是前端数数组长度数出来的 —— 于是软删掉的顿照样被算进分母，
 * 而且"周总览说共 18 项、7 格加起来 21"这种自打嘴巴会反复出现。
 * 现在<b>分子分母都由后端按同一把尺子（{@code DoseSettlement}）算好</b>，前端只显示。
 */
@Data
public class DailyMedicationDTO {
    private LocalDate date;
    private List<MedicationRecordItemDTO> items;

    /**
     * 这一天的完成情况（分母只含"结算过"的顿，软删的已排除）。
     * <p>与周总览那两组数同一口径 —— 7 格加起来必须等于总览，否则总览就不该被信。
     */
    private CompletionStatsDTO stats;
}
