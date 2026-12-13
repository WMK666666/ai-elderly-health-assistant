package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一条线（用药日历 / 用药提醒）的完成情况 —— <b>分子分母都由后端算好下发</b>。
 *
 * <p><b>为什么数要后端算（少爷 2026-09-25 方案 §六 C）</b>：原先界面上的数字是前端
 * 数数组长度数出来的，于是"软删掉的那几顿还被算进去"这种错，前端改一次、后端又错一次。
 * 完成率的分子分母只该有一个来源，前端<b>只负责显示</b>。
 *
 * <p><b>分母口径</b>（{@code totalCount}）= <b>只含"结算过"的</b>：
 * 日历线见 {@code DoseSettlement}，提醒线见 {@code ElderReminderOccurrence}。
 * <b>分子</b>（{@code doneCount}）= 真正完成的 —— 日历线只有老人自己按时记的（{@code taken}），
 * 提醒线只有老人自己确认的（{@code done}）。<b>家属补录一律不进分子。</b>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CompletionStatsDTO {

    /** 分母：已经"到过点"的顿数 / 次数 */
    private Integer totalCount;

    /** 分子：真正完成的（按时记下 / 自己确认） */
    private Integer doneCount;

    /** 漏掉（日历线 = 漏服；提醒线 = 超时未确认）—— 进分母、不进分子 */
    private Integer missedCount;

    /** 补服（只有日历线有；提醒线恒 0）—— 进分母、不进分子 */
    private Integer lateTakenCount;

    /** 还没到点的（进行中）—— <b>不进分母</b>，只给界面显示 */
    private Integer inProgressCount;

    /** 完成率 = doneCount / totalCount × 100；分母为 0 时给 0 */
    private Double completionRate;
}
