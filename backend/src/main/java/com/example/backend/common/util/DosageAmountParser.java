package com.example.backend.common.util;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用量文本 → 数量（{@code "2片"} → 2、{@code "半片"} → 0.5、{@code "两包"} → 2）。
 * <p>
 * <b>为什么要单独一个类：</b>
 * 这个解析原先在 {@code PlanServiceImpl} 与 {@code MedicineBoxServiceImpl} 里
 * <b>各写了一份</b>（一份给「服药确认扣库存」，一份给「缺药预警算每日消耗」）。
 * 两份都只认阿拉伯数字与「半」，于是老人说的<b>「两包」一律被算成 1 包</b>——
 * 扣库存时少扣、算「还能吃几天」时高估天数。
 * 「一次两包冲剂」是老人家最普通的说法，这里认不出来，缺药预警就永远算不准。
 * <p>
 * <b>真正的坑是「两」</b>：中文数字不能用「在字符串里找下标」那种写法
 * （{@code "零一二两三四五六七八九十".indexOf('两')} 是 <b>3</b>，于是「两片」变「3片」），
 * 必须逐字对照。这条教训在 {@code DrugBoxSlotParser.cnDigit} 里已经写过一次，
 * 本类照抄同一张表，别再第三次踩。
 * <p>
 * <b>解析不出时返回 {@code null}，而不是返回 1 或 0</b>：这两种兜底含义完全不同，
 * 该由调用方按自己的语义定 —— 扣库存可以保守地按 1 份扣，而算剩余天数时必须承认
 * 「不知道」（返回 0 会算出「还能吃 0 天」这种假警报）。把兜底留在调用方，本类只回答
 * 「这个字符串到底表达了多大量」。
 * <p>
 * 注意与 {@code DrugBoxSlotParser.parseDosage} 的分工：那一个是从<b>老人整句话</b>里
 * 抽用量槽位（输出「2片」，已经过归一），本类解析的是<b>已经存下来的用量文本</b>。
 * 职责不同，但中文数字表必须一致。
 */
public final class DosageAmountParser {

    /** 阿拉伯数字（含小数），「0.5片」「1.5片」都要认 */
    private static final Pattern ARABIC = Pattern.compile("(\\d+(?:\\.\\d+)?|\\.\\d+)");

    /**
     * 汉字数字 + 用量量词。
     * <p>
     * <b>刻意要求成对出现</b>：光找汉字数字会把「每日两次」的「两」抓出来当成 2 份用量。
     * 绑上量词后，「两次」因「次」不在表内而不匹配，而「两片」「一包」正常命中。
     * <p>
     * 「包」在本表里（上一份实现漏了它，而冲剂、颗粒剂恰恰按包数说是最常见的）。
     * 「次/顿」刻意不在表内 —— 它们是频率不是用量。
     */
    private static final Pattern CHINESE_WITH_UNIT = Pattern.compile(
            "([零〇一二两三四五六七八九十])\\s*"
                    + "(片|粒|袋|支|颗|丸|滴|喷|勺|包|瓶|盒|板|贴|毫升|ml|ML)");

    private DosageAmountParser() {
    }

    /**
     * 解析用量文本。
     *
     * @return 数量；<b>解析不出返回 {@code null}</b>（不是 0，也不是 1）
     */
    public static BigDecimal parse(String dosageText) {
        if (dosageText == null) {
            return null;
        }
        String text = dosageText.trim();
        if (text.isEmpty()) {
            return null;
        }

        // 「半」放在最前：它是唯一一个不写成数字的用量说法（「半片」），
        // 且「0.5片」不含「半」，两条路不会互相干扰。
        if (text.contains("半")) {
            return new BigDecimal("0.5");
        }

        // 阿拉伯数字优先于汉字数字：混写（「1片」）时阿拉伯更明确
        Matcher arabic = ARABIC.matcher(text);
        if (arabic.find()) {
            BigDecimal amount = new BigDecimal(arabic.group(1));
            // 「0片」等于没吃，不是有效用量
            return amount.signum() > 0 ? amount : null;
        }

        Matcher chinese = CHINESE_WITH_UNIT.matcher(text);
        if (chinese.find()) {
            Integer digit = digit(chinese.group(1).charAt(0));
            return digit == null || digit <= 0 ? null : BigDecimal.valueOf(digit);
        }

        return null;
    }

    /**
     * 单个汉字数字 → 数值。
     * <p>
     * <b>逐字对照，不要用 {@code indexOf}</b>：{@code "零一二两三四五六七八九十".indexOf('两')}
     * 返回的是下标 3，而「两」的数值是 2 —— 位置与数值在「两」这里就错开了，往后全错。
     */
    public static Integer digit(char ch) {
        return switch (ch) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            case '十' -> 10;
            default -> null;
        };
    }
}
