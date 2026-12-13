package com.example.backend.model.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 一次体征记录的<b>分析结果</b> —— 模块页面的文字与 AI 的口播<b>共用这一份</b>。
 *
 * <p><b>为什么必须是一份（2026-09-27 方案 §5.3）</b>：如果前端自己拼一套、AI 另拼一套，
 * 就会出现同一天页面写「偏高，建议复量」、AI 却念「没什么问题」—— 老人信谁？
 * 所以文案由后端一次产出，前端只负责显示、AI 只负责念。
 *
 * <p>⚠️ 这也是项目踩过的坑（AI 带路的 {@code data.spot}）：前后端各算一份真源，
 * 改一处漏一处，结果"后端算了却在这一层丢掉"，不亮、也不报错。
 */
@Data
@Builder
public class VitalAnalysis {

    // ── 这次的记录本身 ──

    /** 体征类型：blood_pressure / blood_sugar */
    private String signType;

    /** 类型中文名：血压 / 血糖（直接显示，不在前端再映射一次） */
    private String signTypeLabel;

    /** 最近一次的高压（血压才有） */
    private Integer systolic;

    /** 最近一次的低压（血压才有） */
    private Integer diastolic;

    /** 最近一次的脉搏（血压才有，老人可不填） */
    private Integer pulse;

    /** 最近一次的血糖（血糖才有） */
    private BigDecimal glucose;

    /** 测量时机中文名：空腹 / 饭后 / 随机 / 睡前（血糖才有） */
    private String measureTimingLabel;

    /** 最近一次的测量时刻（北京时间） */
    private LocalDateTime measuredAt;

    // ── 判定 ──

    /** normal / high / low / critical */
    private String level;

    /** 判定结果中文名：正常 / 偏高 / 偏低 / 重度偏高 */
    private String levelLabel;

    /** 用的哪一档年龄标准，如 {@code 65_79} */
    private String levelAgeBand;

    /** 年龄档中文名，如「65-79岁」（医生小结要显示，让医生知道按什么口径判的） */
    private String levelAgeBandLabel;

    /** 是否按糖尿病目标判的（医生小结要显示） */
    private boolean diabetic;

    /** 判定时用的年龄（推算后的），可能为 null（没填年龄） */
    private Integer age;

    // ── 对比 ──

    /** 最近一次数值的可读写法，如 {@code "150/95"} 或 {@code "8.9"} */
    private String latestText;

    /** 昨天同类型那次的写法，如 {@code "140/88"}；昨天没记过则为 null */
    private String yesterdayText;

    /** 与昨天比的结论：true=变好，false=变差，null=没法比（昨天没记过） */
    private Boolean improvedVsYesterday;

    /** 近 7 天的中位数写法，如 {@code "134/86"}；这周记过 0 次则为 null */
    private String weeklyMedianText;

    /** 近 7 天记了几次 */
    private int weeklyCount;

    /** 近 7 天里判定为异常（high/low/critical）的有几次 */
    private int weeklyAbnormalCount;

    // ── 文案（模块显示与 AI 口播共用） ──

    /** 一句话结论，如「今天比昨天健康」（模块大字显示，也是口播第一句） */
    private String summary;

    /** 建议或鼓励（模块小字显示，口播第二句） */
    private String advice;

    /**
     * AI 直接念的整段话 = summary + 数值 + advice。
     * <p>⚠️ 前端<b>不许</b>自己用 summary/advice 拼一遍 —— 拼出来必然与这里不一致。
     */
    private String spokenText;
}
