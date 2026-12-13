package com.example.backend.common.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 用量文本解析单元测试。
 * <p>
 * 这套测试盯两件事：
 * <ol>
 *   <li><b>中文数字必须认出来</b>——「一次两包冲剂」是老人最普通的说法，
 *       而两份旧实现都只认阿拉伯数字与「半」，于是「两包」被算成 1 包：
 *       扣库存时少扣、算「还能吃几天」时把天数算多一倍。这是核心回归用例；</li>
 *   <li><b>「两」不能退化成 3</b>——中文数字若写成
 *       {@code "零一二两三四五六七八九十".indexOf(ch)}，「两」会返回下标 3。
 *       这个坑在 {@code DrugBoxSlotParser} 里踩过一次，这里是护栏。</li>
 * </ol>
 */
class DosageAmountParserTest {

    /** 用 compareTo 比较，避开 BigDecimal.equals 对 scale 的敏感（2 与 2.0 应视为相等） */
    private void assertAmount(String expected, String dosageText) {
        BigDecimal actual = DosageAmountParser.parse(dosageText);
        assertNotNull(actual, "应能解析：" + dosageText);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "解析结果不符 - 输入: " + dosageText + ", 实际: " + actual);
    }

    // ── 中文数字（核心回归）──────────────────────────────────────────────────

    @Test
    void 中文数字_两包_解析为2() {
        assertAmount("2", "两包");
    }

    @Test
    void 中文数字_三包冲剂_解析为3() {
        assertAmount("3", "三包冲剂");
    }

    @Test
    void 中文数字_一包_解析为1() {
        assertAmount("1", "一包");
    }

    @Test
    void 中文数字_一片_解析为1() {
        assertAmount("1", "一片");
    }

    @Test
    void 中文数字_五粒_解析为5() {
        assertAmount("5", "五粒");
    }

    @Test
    void 中文数字_十支_解析为10() {
        assertAmount("10", "十支");
    }

    /** 「两」是 2 不是 3：用 indexOf 实现的话这条会红 */
    @Test
    void 汉字数字_两_是2而不是下标3() {
        assertEquals(2, DosageAmountParser.digit('两').intValue());
    }

    // ── 阿拉伯数字与「半」──────────────────────────────────────────────────

    @Test
    void 阿拉伯数字_2片_解析为2() {
        assertAmount("2", "2片");
    }

    @Test
    void 半_半片_解析为0点5() {
        assertAmount("0.5", "半片");
    }

    @Test
    void 小数_0点5片_解析为0点5() {
        assertAmount("0.5", "0.5片");
    }

    @Test
    void 阿拉伯数字优先于汉字_1点5片_解析为1点5() {
        assertAmount("1.5", "1.5片");
    }

    // ── 护栏：这些不是用量，不能被解析出来 ────────────────────────────────

    /**
     * 「每日两次」的「两」是<b>次数</b>不是用量。
     * <p>
     * 这也是为什么汉字数字必须和量词成对匹配，而不是光找汉字数字 ——
     * 后者会把这句话解析成「一次 2 份」，一天的量直接翻倍。
     */
    @Test
    void 频率_每日两次_不算用量() {
        assertNull(DosageAmountParser.parse("每日两次"));
    }

    @Test
    void 频率_一天三次_不算用量() {
        assertNull(DosageAmountParser.parse("一天三次"));
    }

    @Test
    void 没有数字_药片_解析不出() {
        assertNull(DosageAmountParser.parse("药片"));
    }

    @Test
    void 零不是有效用量_0片_解析不出() {
        assertNull(DosageAmountParser.parse("0片"));
    }

    @Test
    void 空输入_解析不出() {
        assertNull(DosageAmountParser.parse(null));
        assertNull(DosageAmountParser.parse(""));
        assertNull(DosageAmountParser.parse("   "));
    }
}
