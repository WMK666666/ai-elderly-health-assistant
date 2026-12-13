package com.example.backend.common.util;

import java.math.BigDecimal;

/**
 * 中文数字解析：全项目<b>唯一</b>的一份。
 *
 * <p><b>为什么必须收成一份：</b>项目里「中文数字」曾经有四份各写各的实现
 *（规则层的钟点、抽槽位的用量、算缺药预警的频率、解析用量的文本），
 * 后果是同一个「两」在不同地方算出不同的数——最典型的一次是
 * {@code "零一二两三四五六七八九十".indexOf('两')} 得到 <b>3</b>（位置）而不是 2（数值），
 * 于是「两片」被记成「3片」、「一天两次」被当成「每日三次」，
 * 而且<b>一路没有人报错</b>：它只是把老人的话悄悄算错了。
 * 现在只剩这一份 + 各调用方对它的委托，加新解析之前先看这里有没有现成的。
 *
 * <p>数值与位置在「两」这里错开的坑，靠<b>逐字对照表</b>避免，不靠字符串下标——
 * 这是写这类解析时最容易省掉、也最容易出事的一步。
 */
public final class ChineseNumberParser {

    private ChineseNumberParser() {
    }

    /**
     * 单个汉字数字 → 数值。
     * <p>
     * 认不出返回 <b>null</b>（而不是 0）：0 是个合法数值，用它当「认不出」会让
     *「零点」和「认不出的字」混成同一个结果。
     */
    public static Integer singleDigit(char ch) {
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

    /**
     * 阿拉伯数字或中文数字 → 数值，支持「一」到「九十九」。
     * <p>
     * <b>复合数必须支持</b>：老人说疗程时说「吃十五天」「二十天」，
     * 而只认单个汉字的解析会把「十五天」算成 <b>10 天</b>（「十」命中了，后面的「五」被丢掉）——
     * 这是最难发现的一类错：数值看着合理、流程照常走完，只是提醒少响五天。
     * <p>
     * 复合但拼不成数的（「三五天」这种说个大概的）退回<b>首个汉字</b>：
     * 老人表达模糊时宁可少算几天，也别判成「没说」再追问他一轮。
     *
     * @return 认不出返回 null
     */
    public static Integer parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.matches("[0-9]+")) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if ("十".equals(text)) {
            return 10;
        }
        // 「十一」~「十九」
        if (text.charAt(0) == '十') {
            Integer unit = singleDigit(text.charAt(text.length() - 1));
            return unit == null ? null : 10 + unit;
        }
        // 「二十」「二十一」
        int tenIndex = text.indexOf('十');
        if (tenIndex > 0) {
            Integer tens = singleDigit(text.charAt(tenIndex - 1));
            if (tens == null) {
                return null;
            }
            if (tenIndex == text.length() - 1) {
                return tens * 10;
            }
            Integer unit = singleDigit(text.charAt(tenIndex + 1));
            return unit == null ? null : tens * 10 + unit;
        }
        if (text.length() == 1) {
            return singleDigit(text.charAt(0));
        }
        return singleDigit(text.charAt(0));
    }

    /**
     * 同 {@link #parse(String)}，但支持到「几百几十几」——<b>血压、血糖这类三位数必须用它</b>。
     * <p>
     * ⚠️ <b>为什么不直接把「百」并进 {@code parse} 里</b>：{@code parse} 最后那句
     * 「认不出就退回首个汉字」是<b>刻意保留的兜底</b>——老人说「三五天」这种说个大概的，
     * 那里宁可少算几天，也不能判成"没说"再追问一轮。而这层兜底对三位数是**灾难**：
     * {@code parse("一百五")} 会命中首字「一」返回 <b>1</b>，
     * 血压 150 就变成 1，而且一路不报错。所以三位数另开一个方法，各自说清自己的口径。
     * <p>
     * ⚠️ <b>「一百五」是 150，不是 105</b>：口语里百后面只跟一个字，那个字说的是<b>十位</b>
     * （真要说 105 他会说「一百零五」）。「一百三十」「一百二十五」则照 {@code parse} 的结果加。
     *
     * @return 认不出返回 null
     */
    public static Integer parseWithHundreds(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.matches("[0-9]+")) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        int hundred = text.indexOf('百');
        if (hundred < 0) {
            return parse(text);
        }
        Integer hundreds = hundred == 0 ? 1 : singleDigit(text.charAt(hundred - 1));
        if (hundreds == null) {
            return null;
        }
        String rest = text.substring(hundred + 1);
        if (rest.isEmpty()) {
            return hundreds * 100;
        }
        // 「一百零五」：零后面那个数落在个位
        if (rest.charAt(0) == '零' || rest.charAt(0) == '〇') {
            String tail = rest.substring(1);
            if (tail.isEmpty()) {
                return hundreds * 100;
            }
            Integer unit = parse(tail);
            return unit == null ? hundreds * 100 : hundreds * 100 + unit;
        }
        Integer tail = parse(rest);
        if (tail == null) {
            return hundreds * 100;
        }
        return hundreds * 100 + (rest.length() == 1 ? tail * 10 : tail);
    }

    /**
     * 读一个可能带小数的数（血糖用：「7.2」「七点二」「六点二五」）。
     * <p>
     * 小数部分<b>逐位读</b>，不交给 {@link #parse(String)}：{@code parse("二五")} 会
     * 退回首字得到 2，于是「六点二五」被记成 6.2 —— 差了 0.05，在血糖上是"正常"和"偏高"的分界。
     *
     * @return 认不出返回 null
     */
    public static BigDecimal parseDecimal(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.matches("[0-9]+(\\.[0-9]+)?")) {
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        int dot = text.indexOf('点');
        if (dot < 0) {
            Integer whole = parseWithHundreds(text);
            return whole == null ? null : BigDecimal.valueOf(whole);
        }
        Integer whole = dot == 0 ? 0 : parseWithHundreds(text.substring(0, dot));
        if (whole == null) {
            return null;
        }
        StringBuilder frac = new StringBuilder();
        for (char ch : text.substring(dot + 1).toCharArray()) {
            Integer digit = singleDigit(ch);
            if (digit == null || digit > 9) {
                break;
            }
            frac.append(digit);
        }
        if (frac.length() == 0) {
            return BigDecimal.valueOf(whole);
        }
        try {
            return new BigDecimal(whole + "." + frac);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
