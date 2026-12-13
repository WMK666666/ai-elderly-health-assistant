package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;

/**
 * 老人<b>自测体征记录</b>（血压 / 血糖）—— 给医生看的那个本子。
 * <p>
 * 对应数据库表：{@code elder_vital_record}（迁移 V23）。
 *
 * <p><b>为什么需要它（2026-09-27 少爷拍板）</b>：老人在家测完血压血糖要能<b>留痕</b>，
 * 复诊时拿得出来。项目里现有两条线都不合适 —— {@link ElderReminder} 是"要做的事"，
 * 没有"测得多少"这个位置；{@code medication_plan} 是"该吃哪顿药"，与体征无关。
 *
 * <p><b>一张表装两种体征</b>：血压和血糖都是「某个时刻 + 一个数值 + 一个结论」，
 * 差别只在列。拆两张表的话，"这一周的数据""和昨天比"每次都要 union，
 * 多一种体征（血氧、体温）就多一张表。故用 {@link SignType} 区分，用不上的列留空。
 *
 * <p><b>一天同一类型只留一行</b>（唯一键 {@code uk_vital_day_type}）：老人记错了、
 * 或者歇了一会儿重测，不该在列表里变成两行 —— 那会让"给医生看"的小结出现两条矛盾数据。
 * 后一次写入<b>覆盖</b>前一次的数与时刻。异常分级也依赖这一点：
 * "第二次录入仍异常"看的就是<b>覆盖后的最新值</b>。
 *
 * <p>⚠️ <b>{@link #level} 与 {@link #levelAgeBand} / {@link #levelDiabetic} 一律在写入时算好、一起落库</b>，
 * 不在查询时现算。三个理由：① 医生小结是"当时的判断"，阈值以后若调整不能把历史结论改掉；
 * ② 列表每行都要显示结论，几十行现算是白费；③ "第二次仍异常"要拿上一次的结果比。
 * 后两列还必须记 —— 年龄会逐年长、慢病史也可能后补，不记档位的话半年后没人说得清
 * 当年那个"偏高"是按什么标准算的。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("elder_vital_record")
public class VitalRecord extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 老人 user_id */
    @TableField("user_id")
    private Long userId;

    /** 体征类型：见 {@link SignType} */
    @TableField("sign_type")
    private String signType;

    /** 收缩压/高压 mmHg（仅血压） */
    @TableField("systolic")
    private Integer systolic;

    /** 舒张压/低压 mmHg（仅血压） */
    @TableField("diastolic")
    private Integer diastolic;

    /** 脉搏 次/分（仅血压，老人可不填） */
    @TableField("pulse")
    private Integer pulse;

    /** 血糖值 mmol/L（仅血糖）。⚠️ 用 {@link BigDecimal} 不用 double —— 数值列不该有二进制误差 */
    @TableField("glucose")
    private BigDecimal glucose;

    /** 测量时机：见 {@link MeasureTiming}（血糖用；血压可为空） */
    @TableField("measure_timing")
    private String measureTiming;

    /** 判定结果：见 {@link Level} */
    @TableField("level")
    private String level;

    /** 判定时用的是哪一档年龄标准（{@link com.example.backend.common.util.VitalAgeBand} 的 code） */
    @TableField("level_age_band")
    private String levelAgeBand;

    /**
     * 判定时是否按糖尿病目标：0 = 否（普通人群标准），1 = 是（慢病史含糖尿病）。
     * <p>与 {@link #levelAgeBand} 一样，是"这次判定用了什么口径"的留痕，不然后补的慢病史会让旧数据说不清。
     */
    @TableField("level_diabetic")
    private Integer levelDiabetic;

    /** 测量日期（北京时间）。冗余列，但是唯一键的一半，也是"按天分组"的抓手 */
    @TableField("record_date")
    private LocalDate recordDate;

    /** 测量时刻（北京时间）。老人自己填不了时间，默认 = 写入那一刻 */
    @TableField("measured_at")
    private LocalDateTime measuredAt;

    /** 来源：见 {@link Source} */
    @TableField("source")
    private String source;

    /**
     * 今日异常<b>是否已通知家属</b>：0 = 否，1 = 是。
     * <p>⚠️ 覆盖修改时<b>不重置</b> —— 今天已经通知过家属一次，下午又测一遍还是高，
     * 再通知一次是打扰且不增加信息量。口径是「同一人 同一类型 同一天 只通知一次」。
     */
    @TableField("guardian_notified")
    private Integer guardianNotified;

    /** 体征类型。{@code code} 与库里 {@code sign_type} 列逐字一致 */
    public enum SignType {

        /** 血压 */
        BLOOD_PRESSURE("blood_pressure", "血压"),

        /** 血糖 */
        BLOOD_SUGAR("blood_sugar", "血糖");

        private final String code;
        private final String description;

        SignType(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        /**
         * 未知码返回 {@code null}（刻意不给默认值）。
         * <p>{@code MedicationPlan.Status.fromCode} 那次的教训：未知码默认返回 PENDING，
         * 于是新加的第四种结局被静静算成"待处理"。宁可让调用方自己决定怎么兜底。
         */
        public static SignType fromCode(String code) {
            return Arrays.stream(values()).filter(t -> t.code.equals(code)).findFirst().orElse(null);
        }
    }

    /** 测量时机（血糖用）。老人说「空腹 / 饭后」时落到这里 */
    public enum MeasureTiming {

        FASTING("fasting", "空腹"),
        AFTER_MEAL("after_meal", "饭后"),
        /** 老人没说时机时的临时档 —— 判定按随机口径宽松处理，并应当追问他 */
        RANDOM("random", "随机"),
        BEFORE_BED("before_bed", "睡前");

        private final String code;
        private final String description;

        MeasureTiming(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        /** 未知码返回 {@code null}，同 {@link SignType#fromCode} 的判据 */
        public static MeasureTiming fromCode(String code) {
            return Arrays.stream(values()).filter(t -> t.code.equals(code)).findFirst().orElse(null);
        }
    }

    /**
     * 判定结果。
     * <p>
     * ⚠️ {@link #CRITICAL} 只对血压有意义（重度偏高），血糖不走这一档 ——
     * 血糖的"高"再高也是 {@link #HIGH}，不会升级成 critical。
     */
    public enum Level {

        NORMAL("normal", "正常"),
        HIGH("high", "偏高"),
        LOW("low", "偏低"),
        CRITICAL("critical", "重度偏高");

        private final String code;
        private final String description;

        Level(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        /** 未知码返回 {@code null}，同 {@link SignType#fromCode} 的判据 */
        public static Level fromCode(String code) {
            return Arrays.stream(values()).filter(l -> l.code.equals(code)).findFirst().orElse(null);
        }

        /** 是否属于"需要提醒他"的档（正常之外的三档） */
        public boolean isAbnormal() {
            return this != NORMAL;
        }
    }

    /** 记录来源 */
    public enum Source {

        /** 语音录入（对麦克风说"高压一百五低压九十五"） */
        VOICE("voice", "语音录入"),

        /** 页面按钮录入 */
        MANUAL("manual", "页面录入");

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

        /** 未知码返回 {@code null}，同 {@link SignType#fromCode} 的判据（让调用方决定兜底成哪个） */
        public static Source fromCode(String code) {
            return Arrays.stream(values()).filter(s -> s.code.equals(code)).findFirst().orElse(null);
        }
    }
}
