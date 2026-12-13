package com.example.backend.common.util;

/**
 * 健康判定的<b>年龄档</b> —— 阈值按这三档分开（2026-09-27 少爷拍板「按年龄段作为分析标准」）。
 *
 * <p>分界线取 <b>65</b> 与 <b>80</b>：国内高血压指南本来就按这两条线区分"老年人"与"高龄老人"
 * 的降压目标，不是随手切的。
 *
 * <p><b>为什么年龄越大，"偏高"线越松、"偏低"线也越松</b>：高龄老人血压压得过低，
 * 跌倒、晕厥的风险比略高更大；而 150 上下对 80 岁以上是常见可接受范围。
 * 血糖则相反 —— 年龄越大"偏高"线越松，但"偏低"线越<b>紧</b>（老人低血糖会直接晕倒、摔伤）。
 *
 * <p>⚠️ <b>{@link #UNKNOWN}（年龄未填）走最敏感的那一档</b>，见 {@link #effective()}。
 * 这符合项目一贯的价值底线：<b>漏告知远比多告知严重</b> —— 宁可多提示一次，不能漏。
 */
public enum VitalAgeBand {

    /** 65 岁以下 */
    LT65("lt65", "65岁以下"),

    /** 65–79 岁 */
    AGE_65_79("65_79", "65-79岁"),

    /** 80 岁及以上 */
    GE80("ge80", "80岁及以上"),

    /** 年龄没填 —— 判定时按 {@link #LT65} 兜底 */
    UNKNOWN("unknown", "年龄未填");

    private final String code;
    private final String description;

    VitalAgeBand(String code, String description) {
        this.code = code;
        this.description = description;
    }

    /** 与库里 {@code elder_vital_record.level_age_band} 列逐字一致 */
    public String getCode() {
        return code;
    }

    public String getDescription() {
        return description;
    }

    /**
     * 由年龄分档；{@code null} 走 {@link #UNKNOWN}。
     *
     * @param age 推算后的当前年龄（见 {@code UserAgeResolver}），可为 {@code null}
     */
    public static VitalAgeBand of(Integer age) {
        if (age == null) {
            return UNKNOWN;
        }
        if (age < 65) {
            return LT65;
        }
        return age < 80 ? AGE_65_79 : GE80;
    }

    /**
     * 实际用于判定的档 —— {@link #UNKNOWN} 落回 {@link #LT65}（最敏感、最容易触发提醒）。
     *
     * <p>所有阈值表在查之前都必须先过一层 {@code effective()}，
     * 否则 {@link #UNKNOWN} 会查不到任何阈值、判出一片"正常"（这正是"漏告知"）。
     */
    public VitalAgeBand effective() {
        return this == UNKNOWN ? LT65 : this;
    }

    /** 未知码返回 {@code null}（同项目里其它枚举的判据：宁可让调用方兜底，不给静默默认值） */
    public static VitalAgeBand fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (VitalAgeBand band : values()) {
            if (band.code.equals(code)) {
                return band;
            }
        }
        return null;
    }
}
