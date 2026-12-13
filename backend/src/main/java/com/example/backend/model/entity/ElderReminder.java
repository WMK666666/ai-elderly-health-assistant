package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 老人定时提醒实体类
 * 对应数据库表：elder_reminder
 * <p>
 * 与 {@link MedicationPlan} 的区别：本表用 {@code remindAt}（绝对时刻）表达触发时间，
 * 因此能承载「1 小时后提醒我吃降压药」这类任意时间点；用药计划则是「日期 + 四选一时段」。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("elder_reminder")
public class ElderReminder extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /**
     * 老人用户ID
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 提醒时刻（绝对时间）
     */
    @TableField("remind_at")
    private LocalDateTime remindAt;

    /**
     * 提醒内容，如「吃降压药」「喝水」
     */
    @TableField("content")
    private String content;

    /**
     * 来源：AI=语音创建，MANUAL=界面创建
     */
    @TableField("source")
    private String source;

    /**
     * 状态：pending / done / cancelled / expired
     */
    @TableField("status")
    private String status;

    /**
     * 重复方式：none=只提醒一次，daily=每天同一时刻，interval=每 N 天同一时刻。
     * <p>
     * 「一行 = 一个疗程」：重复提醒到点后不置终态，而是把 {@code remindAt} 往前滚一步
     * （{@code ElderReminderServiceImpl#settleRepeating}），所以 {@code remindAt} 永远指向
     * <b>还没响过的那一次</b>。这样扫描器的主查询一行都不用改。
     * 「一步」是 1 天还是 N 天，由 {@link RepeatType#stepDays} 按本字段与 {@code intervalDays} 决定。
     */
    @TableField("repeat_type")
    private String repeatType;

    /**
     * 最后一次应响的时刻（含）；NULL = 一直重复、没有结束日（V15 新增）。
     * <p>
     * 存的是<b>时刻</b>而不是日期：能与 {@code remindAt} 直接比大小，不必再做「日期转当天钟点」
     * 那种换算——换算多一步就多一个把 18:00 提醒变成 00:00 的机会。
     */
    @TableField("repeat_until")
    private LocalDateTime repeatUntil;

    /**
     * 每 N 天重复一次时的那个 N（V18 新增）。
     * <p>
     * 只在 {@code repeat_type=interval} 时有值，其余情形一律 {@code null}——
     * 留着脏值会让「这条其实是每天，只是某次手改残留下的 3」这种数据没法分辨。
     * <p>
     * 不设「锚点（疗程首日）」列：{@code remindAt} 恒指向<b>还没响过的那一次</b>，
     * 而滚动只允许加 N 的整数倍，相位就天然锁在创建那一刻了（见
     * {@code ElderReminderServiceImpl#advance}）。列越少，能被改坏的状态越少。
     */
    @TableField("interval_days")
    private Integer intervalDays;

    /**
     * 关联药品名（与吃药有关时记录）
     */
    @TableField("drug_name")
    private String drugName;

    /**
     * 老人原话（ASR 转写结果），用于审计与识别纠错
     */
    @TableField("raw_utterance")
    private String rawUtterance;

    /**
     * 创建它的 AI 对话记录ID，用于溯源
     */
    @TableField("ai_conversation_id")
    private Long aiConversationId;

    /**
     * 完成/取消时间
     */
    @TableField("done_at")
    private LocalDateTime doneAt;

    /**
     * 已推送次数：0=未推，1=到时已推，2=未确认已追加催办
     */
    @TableField("notify_count")
    private Integer notifyCount;

    /**
     * 最后一次推送时间
     */
    @TableField("last_notify_at")
    private LocalDateTime lastNotifyAt;

    /**
     * 是否已发过「到点前 10 分钟」的提前提醒（V19 新增）。
     * <p>
     * <b>为什么不并进 {@code notifyCount}</b>：那一位数的语义是「到点后推过几次」
     * （0=未推 / 1=到点推过 / 2=催办过），前端还拿 {@code >=2} 判"这是不是催办"。
     * 把提前那一声算进去，迁移过的老库里 {@code notifyCount=1} 的行会被当成
     * "提前已经发过了"，到点那一声就永远不响。两列各管自己那一声。
     * <p>
     * 滚动到下一次时必须归零，否则「每天」的提醒从第二次起就再没有提前提醒。
     */
    @TableField("pre_notified")
    private Integer preNotified;

    /**
     * 是否已发过「到点后 15 分钟仍未完成」的超时通知（V19 新增）。
     * <p>
     * 用布尔列而不是"每分钟扫一次都发"：这一声的意义是<b>通知家属</b>，
     * 重复发等于每分钟给儿女发一条短信。同样必须在滚动时归零。
     */
    @TableField("overdue_notified")
    private Integer overdueNotified;

    /**
     * 来源枚举
     */
    public enum Source {
        AI("AI", "语音创建"),
        MANUAL("MANUAL", "界面创建");

        private final String code;
        private final String description;

        Source(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }
    }

    /**
     * 重复方式枚举。
     * <p>
     * 最初刻意只留两档（none / daily）：老人说得出的时间表达里只有「每天」高频且确定，
     * 其余都先交给 {@code RuleIntentResolver} 按「X 小时后 / 几点」接住，不预先铺一整套 RRULE。
     * <p>
     * 第三档 {@link #INTERVAL} 是医生开的药逼出来的：医嘱里的「两天吃一次」「三天吃一次」
     * 在 {@code medication_plan} 那条线已经支持（{@code DrugBoxSlotParser#dueOn}），
     * 而 {@code elder_reminder} 这条线还在向上取整整成「每天」，两边对同一句话给出两种排法。
     * 仍然<b>不铺通用 RRULE</b>：只补「每 N 天同一时刻」这一种，N 另存
     * {@link ElderReminder#intervalDays}，因为它是唯一能确定到「天」的那一档。
     */
    public enum RepeatType {
        NONE("none", "只提醒一次"),
        DAILY("daily", "每天同一时刻"),
        /** 每 N 天同一时刻；N 见 {@link ElderReminder#intervalDays} */
        INTERVAL("interval", "每 N 天同一时刻");

        private final String code;
        private final String description;

        RepeatType(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        /** 判「这条是不是重复提醒」。null 与未知值都按不重复处理（老数据 repeat_type 默认 none） */
        public static boolean isRepeating(String code) {
            return DAILY.code.equals(code) || INTERVAL.code.equals(code);
        }

        /**
         * 这两者在 SQL 里是一道 {@code repeat_type IN (...)} 条件，合并成一个常量表，
         * 免得「加了 interval 忘了 settleRepeating」这类漏改（V15 只判 daily 那一处）。
         */
        public static List<String> repeatingCodes() {
            return List.of(DAILY.code, INTERVAL.code);
        }

        /**
         * 这条提醒每往前滚一步跨几天。
         * <p>
         * 只有 {@link #INTERVAL} 的 duration 取自 {@code intervalDays}；其余一律 1 天。
         * <b>非法值（null / {@code <2} / 超出上限）一律退回 1 天</b>，而不是拒绝：
         * 这条提醒已经躺在库里了，退回每天至少还会响，当成 0 天会在同一时刻反复滚动。
         *
         * @param repeatType   库里的 {@code repeat_type}
         * @param intervalDays 库里的 {@code interval_days}
         */
        public static int stepDays(String repeatType, Integer intervalDays) {
            if (!INTERVAL.code.equals(repeatType) || intervalDays == null || intervalDays < 2) {
                return 1;
            }
            return Math.min(intervalDays, MAX_INTERVAL_DAYS);
        }
    }

    /** 间隔型提醒允许的最大间隔天数（超过这个数的「每 N 天」多半是听错了一句「每隔半小时」之类） */
    public static final int MAX_INTERVAL_DAYS = 30;

    /**
     * 状态枚举
     * <p>
     * 相比用药计划的六态，这里刻意保持最小集合：提醒只有「还没到点 / 已提醒 / 取消 / 过期」四种，
     * 是否服药这种业务语义由 MedicationLog 负责，提醒表不承载。
     */
    public enum Status {
        PENDING("pending", "待提醒"),
        DONE("done", "已完成"),
        CANCELLED("cancelled", "已取消"),
        EXPIRED("expired", "已过期");

        private final String code;
        private final String description;

        Status(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static Status fromCode(String code) {
            for (Status status : values()) {
                if (status.code.equals(code)) {
                    return status;
                }
            }
            return PENDING;
        }
    }
}
