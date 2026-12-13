package com.example.backend.service;

import com.example.backend.model.dto.CompletionStatsDTO;
import com.example.backend.model.dto.DailyReminderDTO;

import java.time.LocalDate;
import java.util.List;

/**
 * <b>用药提醒那条线</b>的账 —— 完成率与逐日明细都从这里出。
 *
 * <p><b>为什么单独一条线（少爷 2026-09-25 方案 §〇）</b>：提醒线不只是"老人自己的嘱托"——
 * 医生开的<b>一包混搭药</b>几种药配在一起、进不了药箱，只能靠提醒来记。
 * 所以两条线<b>都承载医嘱</b>，只是载体不同（一个一顿一顿、一个一次一次），
 * <b>不能用轻重区分</b>，必须分开显示。
 *
 * <p><b>数据源只能是 {@code elder_reminder_occurrence}（迁移 V22），不能拿
 * {@code elder_reminder} 现推</b>：{@code repeat_type=daily} 是<b>一整段疗程一行</b>，
 * 到点后 {@code remind_at} 滚到下一次、逐次结果被覆盖 ——
 * "这周响了 5 次、他点了 3 次"在覆盖之后就再也推不出来了。而且 {@code reminder_log}
 * 记的是"提醒<b>发出去了</b>"，不是"老人<b>完成了</b>"，答非所问。
 */
public interface ReminderLineService {

    /**
     * 提醒线的一组数（分母 / 分子 / 漏掉 / 进行中 / 完成率）。
     *
     * <p><b>分母 = 「到过点」的次数</b>（少爷口径）：已有留痕行的，加上"时间上已经过了 T+15
     * 但扫描还没落行"的那几次。后者若不算，服务停摆过一段之后完成率会虚高 ——
     * 而那正是最不该让家属少知道的时候。
     * <p><b>分子 = 老人自己确认的</b>（{@code outcome=done}）。
     */
    CompletionStatsDTO summarize(Long userId, LocalDate startDate, LocalDate endDate);

    /**
     * 逐日明细（老人端一周记录的第二行）。含"进行中"的那些 —— 它们是今天还没到点的提醒，
     * 该显示、但不进完成率。
     */
    List<DailyReminderDTO> byDay(Long userId, LocalDate startDate, LocalDate endDate);
}
