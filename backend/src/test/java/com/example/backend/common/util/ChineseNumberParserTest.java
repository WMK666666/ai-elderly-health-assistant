package com.example.backend.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 中文数字解析。
 *
 * <p>这里最要紧的一条是 {@link #parse对三位数会退化成首字} —— 它解释了
 * 血压「一百五」为什么必须走 {@code parseWithHundreds}：用错方法会把 150 记成 1，
 * 而且一路不报错（数值看着合法，流程照常走完，只是老人和医生从此看一份假数据）。
 */
class ChineseNumberParserTest {

    @Test
    @DisplayName("⚠️ parse 对三位数会退化成首字 —— 血压绝不能用它")
    void parse对三位数会退化成首字() {
        // 钉住这个"错"本身：parse 只到 99，长串退回首字。
        // 它不是 bug 而是刻意保留的兜底（「三五天」要能算出个大概），
        // 但正因为有了它，三位数必须另走 parseWithHundreds。
        assertEquals(1, ChineseNumberParser.parse("一百五"),
                "这一条就是这个方法的既有行为；血压要的是 150，所以下面那组才必须用另一个方法");
        assertEquals(95, ChineseNumberParser.parse("九十五"), "两位数它是对的");
    }

    @Test
    void 血压口径的一百五是150不是105() {
        assertEquals(150, ChineseNumberParser.parseWithHundreds("一百五"),
                "口语里百后面只跟一个字，那个字说的是十位");
        assertEquals(105, ChineseNumberParser.parseWithHundreds("一百零五"),
                "真要说 105 他会带个零");
        assertEquals(130, ChineseNumberParser.parseWithHundreds("一百三十"));
        assertEquals(125, ChineseNumberParser.parseWithHundreds("一百二十五"));
        assertEquals(120, ChineseNumberParser.parseWithHundreds("一百二"));
    }

    @Test
    void 百位支持阿拉伯与两位数() {
        assertEquals(150, ChineseNumberParser.parseWithHundreds("150"));
        assertEquals(95, ChineseNumberParser.parseWithHundreds("九十五"));
        assertEquals(70, ChineseNumberParser.parseWithHundreds("七十"));
        assertEquals(200, ChineseNumberParser.parseWithHundreds("两百"));
        assertEquals(100, ChineseNumberParser.parseWithHundreds("一百"));
        assertNull(ChineseNumberParser.parseWithHundreds("没说"));
    }

    @Test
    void 血糖的小数读得准() {
        assertEquals(0, BigDecimal.valueOf(7.2).compareTo(ChineseNumberParser.parseDecimal("七点二")));
        assertEquals(0, BigDecimal.valueOf(6.8).compareTo(ChineseNumberParser.parseDecimal("6.8")));
        // 「六点二五」不能读成 6.2：差 0.05 在血糖上就是"正常"和"偏高"的分界
        assertEquals(0, BigDecimal.valueOf(6.25).compareTo(ChineseNumberParser.parseDecimal("六点二五")));
        assertEquals(0, BigDecimal.valueOf(7).compareTo(ChineseNumberParser.parseDecimal("七")));
        assertEquals(0, BigDecimal.valueOf(150).compareTo(ChineseNumberParser.parseDecimal("一百五")));
        assertNull(ChineseNumberParser.parseDecimal(""));
    }
}
