package com.example.backend.common.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 春节日期表与"过年自动加一岁"的推算。
 *
 * <p>这里钉的主要是<b>边界</b>：春节那一天到底算不算。老人恰好在春节当天填年龄、
 * 或者恰好在春节那天测血压，差一天就会差一岁 —— 而这一岁正好卡在 65 / 80 的分档线上，
 * 于是同一个 145 的高压，前一天算"偏高要提醒"、后一天算"平稳不用紧张"。
 * 这种错没人看得出来，所以只能用测试钉住。
 */
class ChineseNewYearTest {

    @Test
    void 春节前一天_还没长岁() {
        // 2026 年春节是 2 月 17 日
        assertEquals(0, ChineseNewYear.countBetween(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 16)));
    }

    @Test
    void 春节当天_算长了一岁() {
        assertEquals(1, ChineseNewYear.countBetween(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 17)));
    }

    @Test
    void 申报日恰在春节当天_当年不算_要等下一个春节() {
        LocalDate setAt = LocalDate.of(2027, 2, 6);   // 2027 年春节正是这天

        assertEquals(0, ChineseNewYear.countBetween(setAt, LocalDate.of(2027, 2, 6)),
                "刚在春节当天申报了年龄，当天就长一岁是错的");
        assertEquals(0, ChineseNewYear.countBetween(setAt, LocalDate.of(2028, 1, 25)));
        assertEquals(1, ChineseNewYear.countBetween(setAt, LocalDate.of(2028, 1, 26)),
                "2028 年春节是 1 月 26 日，过了这天才是 1 岁");
    }

    @Test
    void 跨三个春节() {
        // 2027-02-06、2028-01-26、2029-02-13
        assertEquals(3, ChineseNewYear.countBetween(LocalDate.of(2026, 3, 1), LocalDate.of(2029, 2, 13)));
    }

    @Test
    void 起点在春节之前_那一次也算() {
        // 2026-02-01 到 2026-12-31 之间，2026-02-17 那次春节在里面
        assertEquals(1, ChineseNewYear.countBetween(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 12, 31)));
    }

    @Test
    void 终点不在起点之后_算零次() {
        assertEquals(0, ChineseNewYear.countBetween(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 4, 1)));
        assertEquals(0, ChineseNewYear.countBetween(null, LocalDate.of(2026, 5, 1)),
                "没有起点就不该加岁");
        assertEquals(0, ChineseNewYear.countBetween(LocalDate.of(2026, 5, 1), null));
    }

    @Test
    void 推算年龄_申报之后每过一个春节长一岁() {
        LocalDate setAt = LocalDate.of(2026, 9, 27);

        assertEquals(79, ChineseNewYear.currentAge(79, setAt, LocalDate.of(2026, 12, 31)));
        assertEquals(79, ChineseNewYear.currentAge(79, setAt, LocalDate.of(2027, 2, 5)));
        assertEquals(80, ChineseNewYear.currentAge(79, setAt, LocalDate.of(2027, 2, 6)),
                "过了 2027 年春节就该 80 —— 这正是判定从 65-79 档跳到 80 档的那一刻");
        assertEquals(81, ChineseNewYear.currentAge(79, setAt, LocalDate.of(2028, 1, 26)));
    }

    @Test
    void 没填年龄_返回null_不去编一个() {
        assertNull(ChineseNewYear.currentAge(null, LocalDate.of(2026, 1, 1), LocalDate.of(2030, 1, 1)));
    }

    @Test
    void 没有申报日_不凭空加岁() {
        // 迁移前的老数据、或调用方没查这一列时：宁可不加，也不能加错
        assertEquals(79, ChineseNewYear.currentAge(79, null, LocalDate.of(2035, 1, 1)));
    }

    @Test
    void 表覆盖范围内_每年都能查到春节() {
        for (int year = ChineseNewYear.MIN_YEAR; year <= ChineseNewYear.MAX_YEAR; year++) {
            assertNotNull(ChineseNewYear.of(year), year + " 年的春节查不到（断年会让所有人的年龄少算一岁）");
        }
    }

    @Test
    void 春节永远落在一月或二月() {
        // 这是个"表里手抄错一位"的兜底：抄成 2026-03-17 这种一眼看不出来的错
        for (int year = ChineseNewYear.MIN_YEAR; year <= ChineseNewYear.MAX_YEAR; year++) {
            LocalDate festival = ChineseNewYear.of(year);
            assertEquals(year, festival.getYear());
            assertEquals(true, festival.getMonthValue() == 1 || festival.getMonthValue() == 2,
                    year + " 年的春节日期看着不对：" + festival);
        }
    }
}
