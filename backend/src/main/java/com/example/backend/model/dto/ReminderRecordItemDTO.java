package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一周用药记录里 <b>「用药提醒」那一行的一天条目</b>。
 *
 * <p>对应的是 {@code elder_reminder_occurrence} 的一次（迁移 V22）——
 * 不是 {@code elder_reminder} 那一行整段疗程，而是"这一周响过的每一次"。
 * 这正是少爷要的"两线分开"：日历线看一顿一顿，提醒线看一次一次。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReminderRecordItemDTO {

    /** 这条提醒的 id（{@code elder_reminder.id}）—— 展示用，没有可点的动作 */
    private Long reminderId;

    /** 提醒正文（「提醒我吃降压药」「下午三点复诊」） */
    private String content;

    /** 建这条提醒时记下的药名；可能为空（老人没把药名说清） */
    private String drugName;

    /** 这一次的应响时刻（"08:00"），让老人自己就能对上"是哪一次" */
    private String dueTime;

    /**
     * 这一次的结果码：
     * <ul>
     *   <li>{@code done} 已完成（老人自己确认的）</li>
     *   <li>{@code missed} 已漏掉（过了 T+15 没确认，已通知家属）</li>
     *   <li>{@code pending} 进行中（还没到点）—— <b>不进完成率</b></li>
     * </ul>
     */
    private String status;

    /** 上面那个码的中文（已完成 / 已漏掉 / 进行中），后端给好，前端别自己翻 */
    private String statusLabel;
}
