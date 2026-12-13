package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;
import java.util.Arrays;

/**
 * 用药提醒的<b>逐次留痕</b>实体 —— 一次响过的提醒一行。
 * <p>
 * 对应数据库表：{@code elder_reminder_occurrence}（迁移 V22）。
 *
 * <p><b>为什么需要它（2026-09-25 少爷拍板「方案 A」）</b>：{@link ElderReminder} 的
 * {@code repeat_type=daily} 是<b>一整段疗程的一行</b> —— 到点后 {@code remindAt} 滚到下一次，
 * 本行不会因为某一天确认或漏掉而终结 ⇒ <b>逐次结果被覆盖</b>。"这周响了 5 次、他点了 3 次"
 * 在覆盖之后就再也推不出来了（不是性能问题，是信息已经丢了）。
 * 所以给提醒配一本流水账，一次一行。
 *
 * <p><b>与 {@link MedicationLog} 的分工</b>：那边的行对应<b>用药日历</b>的一顿
 * （{@code medication_plan}）；这边的行对应<b>用药提醒</b>的一次（{@code elder_reminder}）。
 * 两条线都在算医嘱执行情况，只是载体不同 —— 医生开的「一包混搭药」进不了药箱、只能走提醒线。
 *
 * <p><b>分母口径（少爷已定）</b>：只有"到过点"的才进分母 —— 提醒线就是<b>本表里已有结果行的那一次</b>；
 * 分子 = {@link Outcome#DONE}。家属补录不进分子（补服不进分子、进分母）。
 *
 * <p><b>幂等</b>靠库里的唯一键 {@code uk_reminder_occurrence(reminder_id, due_at)}，不靠应用层判断：
 * 超时扫描每分钟跑一次，而"已通知家属"那个标记与这次插入不在同一事务里，中间崩一次就会重复插入。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("elder_reminder_occurrence")
public class ElderReminderOccurrence extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 这是哪一条提醒（{@code elder_reminder.id}） */
    @TableField("reminder_id")
    private Long reminderId;

    /**
     * 老人 user_id（冗余）。
     * <p>周报是「按人 + 按周」算完成率的，冗余这一列就不必每次联 {@code elder_reminder}。
     */
    @TableField("user_id")
    private Long userId;

    /** 这一次的<b>应响时刻</b> —— 留痕的核心（逐次不再被覆盖） */
    @TableField("due_at")
    private LocalDateTime dueAt;

    /** 这次的结果：见 {@link Outcome} */
    @TableField("outcome")
    private String outcome;

    /** 确认人 user_id；NULL = 老人自己（与 {@code medication_log.confirmed_by} 同一套判据） */
    @TableField("confirmed_by")
    private Long confirmedBy;

    /** 确认人身份：elder / guardian；NULL = 老人自己 */
    @TableField("confirmed_by_role")
    private String confirmedByRole;

    /** 确认/判定的时刻：done = 他点的那一下；missed = 判漏那一刻 */
    @TableField("confirmed_at")
    private LocalDateTime confirmedAt;

    /** 确认人身份的两个取值（与 {@code medication_log.confirmed_by_role} 同词） */
    public static final String ROLE_ELDER = "elder";
    public static final String ROLE_GUARDIAN = "guardian";

    /**
     * 这一次提醒的结果。
     * <p>
     * ⚠️ <b>不要给未知码一个默认值</b>：{@code MedicationPlan.Status.fromCode} 那次的教训是
     * 未知码默认返回 PENDING，于是新加的第四种结局被静静算成"待处理"。这里 {@link #fromCode}
     * 宁可返回 {@code null}，让调用方自己决定要不要兜底。
     */
    public enum Outcome {

        /** 老人确认完成（到点窗按钮 / 语音「我完成了」）—— <b>这是分子</b> */
        DONE("done", "已完成"),

        /** 超时判漏（T+15，同时也是通知家属那一刻）—— 进分母、不进分子 */
        MISSED("missed", "已漏掉");

        private final String code;
        private final String description;

        Outcome(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        /** 未知码返回 {@code null}（刻意不给默认值，见类注释） */
        public static Outcome fromCode(String code) {
            return Arrays.stream(values())
                    .filter(o -> o.code.equals(code))
                    .findFirst()
                    .orElse(null);
        }
    }
}
