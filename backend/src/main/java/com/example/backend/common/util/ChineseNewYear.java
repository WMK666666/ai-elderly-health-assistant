package com.example.backend.common.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.Month;
import java.util.HashMap;
import java.util.Map;

/**
 * 春节（农历正月初一）日期表 —— 用来算「过了几个年」，从而「每年过年自动加一岁」。
 *
 * <p><b>为什么是硬编码的表，而不是算出来的（2026-09-27 少爷拍板「过年自动加一岁」时确认）</b>：
 * <b>Java 标准库算不了中国农历</b> —— {@code java.time.chrono} 只提供 ISO / 日本 / 民国 /
 * 泰国 / 伊斯兰历，<b>没有中国农历</b>（{@code ChineseChronology} 不存在）。
 * 所以只能落一张表，和项目里 {@code ReminderTimeResolver} 硬编码"早饭后 = 08:00"是同一个路子。
 *
 * <p>春节日期是<b>已定的天文事实</b>（朔望月 + 定朔），不受政策或商业影响，落表是安全的；
 * 唯一要维护的是"表快用完时补新的年份"。
 *
 * <p>表内日期经两个独立来源逐条核对一致：<b>香港天文台</b>（hko.gov.hk 官方农历数据）
 * 与 chinesecalendaronline。
 *
 * <p>⚠️ <b>表内断年会在类加载时直接抛异常</b>，而不是静默跳过 —— 少一年就是少算一岁，
 * 而且没人看得出来（老人自己也不知道系统给他算错了）。
 */
public final class ChineseNewYear {

    private static final Logger logger = LoggerFactory.getLogger(ChineseNewYear.class);

    /** 表覆盖的第一年 */
    public static final int MIN_YEAR = 2025;

    /** 表覆盖的最后一年。⚠️ 超过它就走 {@link #FALLBACK_MONTH_DAY} 近似，并打 warn 提醒补表 */
    public static final int MAX_YEAR = 2050;

    /**
     * 表外用这个日期近似（2 月 4 日 —— 春节日期的中位数附近）。
     * <p>影响：最多差几天，且只会影响"正好卡在 65/80 岁那两个边界"的老人，一天内。
     * 为这个边界把代码复杂化不值得，但要在日志里留痕。
     */
    private static final Month FALLBACK_MONTH = Month.FEBRUARY;
    private static final int FALLBACK_DAY = 4;

    private static final Map<Integer, LocalDate> SPRING_FESTIVAL = new HashMap<>();

    static {
        // 农历正月初一（春节）
        put(2025, 1, 29);
        put(2026, 2, 17);
        put(2027, 2, 6);
        put(2028, 1, 26);
        put(2029, 2, 13);
        put(2030, 2, 3);
        put(2031, 1, 23);
        put(2032, 2, 11);
        put(2033, 1, 31);
        put(2034, 2, 19);
        put(2035, 2, 8);
        put(2036, 1, 28);
        put(2037, 2, 15);
        put(2038, 2, 4);
        put(2039, 1, 24);
        put(2040, 2, 12);
        put(2041, 2, 1);
        put(2042, 1, 22);
        put(2043, 2, 10);
        put(2044, 1, 30);
        put(2045, 2, 17);
        put(2046, 2, 6);
        put(2047, 1, 26);
        put(2048, 2, 14);
        put(2049, 2, 2);
        put(2050, 1, 23);

        // 断年自检：2025..2050 一年都不能少
        for (int year = MIN_YEAR; year <= MAX_YEAR; year++) {
            if (!SPRING_FESTIVAL.containsKey(year)) {
                throw new IllegalStateException(
                        "春节日期表缺 " + year + " 年 —— 少一年就是少算一岁，且没有任何外部症状。请补表。");
            }
        }
    }

    private ChineseNewYear() {
    }

    private static void put(int year, int month, int day) {
        SPRING_FESTIVAL.put(year, LocalDate.of(year, month, day));
    }

    /**
     * 某一年的春节（正月初一）。
     *
     * <p>⚠️ 年份超出 {@link #MIN_YEAR}–{@link #MAX_YEAR} 时，返回 {@link #FALLBACK_MONTH} 月
     * {@link #FALLBACK_DAY} 日的近似值，并打一条 warn —— 那是 2050 年之后的事，
     * 届时日志会提醒维护者补表。
     */
    public static LocalDate of(int year) {
        LocalDate exact = SPRING_FESTIVAL.get(year);
        if (exact != null) {
            return exact;
        }
        logger.warn("春节日期表未覆盖 {} 年（表范围 {}-{}），按 {}-{}-{} 近似计算，请补表",
                year, MIN_YEAR, MAX_YEAR, year, FALLBACK_MONTH.getValue(), FALLBACK_DAY);
        return LocalDate.of(year, FALLBACK_MONTH, FALLBACK_DAY);
    }

    /**
     * 数「过了几个春节」—— 即 {@code from} 之后（<b>严格大于</b>）到 {@code to}（含）之间有几个正月初一。
     *
     * <p><b>为什么是"严格大于"</b>：老人恰好在春节当天申报了年龄，不该当天就长一岁。
     * 例：2027-02-06（正是春节）填了 79 岁 ⇒ 2027 这次不算，+0；
     * 到 2028-01-26（下一个春节）之后才 +1。
     *
     * @param from 起点（不含）。为 {@code null} 时返回 0 —— 调用方没拿到申报日时不该凭空加岁
     * @param to   终点（含）
     * @return 春节次数；{@code to} 不在 {@code from} 之后时返回 0
     */
    public static int countBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || !to.isAfter(from)) {
            return 0;
        }
        int count = 0;
        // 从 from 前一年开始找：春节最早落在 1 月 21 日，所以要往前多找一年，
        // 才不会漏掉"from 是 1 月初、春节在 1 月中下旬"这种情形。
        for (int year = from.getYear() - 1; year <= to.getYear() + 1; year++) {
            LocalDate festival = of(year);
            if (festival.isAfter(from) && !festival.isAfter(to)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 推算当前年龄：申报年龄 + 申报日之后过了几个春节。
     *
     * <p>本方法是「过年自动加一岁」的<b>唯一算法出口</b>，业务侧请统一调
     * {@code UserAgeResolver.currentAge(...)}，不要各自算一遍。
     *
     * @param baseAge   老人申报的年龄（可能为 {@code null}）
     * @param ageSetAt  那个年龄是哪天申报/修改的（可能为 {@code null}）
     * @param today     今天（北京时间）
     * @return 当前年龄；{@code baseAge} 为 {@code null} 时返回 {@code null}
     */
    public static Integer currentAge(Integer baseAge, LocalDate ageSetAt, LocalDate today) {
        if (baseAge == null) {
            return null;
        }
        if (ageSetAt == null) {
            // 没有申报日（迁移前的老数据、或调用方没查这一列）：
            // 不动它，也不凭空加岁 —— 加错岁比不加更坏。
            return baseAge;
        }
        return baseAge + countBetween(ageSetAt, today);
    }
}
