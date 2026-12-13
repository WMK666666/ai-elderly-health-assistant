package com.example.backend.service.monitor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 价格折算的边界校验。
 * <p>
 * 这几条看着琐碎，但都是会让页面上的钱数翻倍或归零的地方：
 * 高峰/空闲的四个分界时刻（9:00、12:00、14:00、18:00）、周末整天、以及"缓存命中数比输入总数还大"。
 */
class DeepSeekPricingTest {

    /** 2026-10-23 是周五（工作日）。 */
    private static final int FRIDAY = 23;

    private static LocalDateTime friday(int hour, int minute) {
        return LocalDateTime.of(2026, 10, FRIDAY, hour, minute);
    }

    @Test
    @DisplayName("工作日高峰时段：9:00-12:00 与 14:00-18:00，边界取左不取右")
    void peakWindowBoundaries() {
        assertFalse(DeepSeekPricing.isPeak(friday(8, 59)));
        assertTrue(DeepSeekPricing.isPeak(friday(9, 0)));
        assertTrue(DeepSeekPricing.isPeak(friday(11, 59)));
        // 12:00 整点起是午间空闲 —— 这一条最容易写成 < 13 或 <= 12
        assertFalse(DeepSeekPricing.isPeak(friday(12, 0)));
        assertFalse(DeepSeekPricing.isPeak(friday(13, 59)));
        assertTrue(DeepSeekPricing.isPeak(friday(14, 0)));
        assertTrue(DeepSeekPricing.isPeak(friday(17, 59)));
        assertFalse(DeepSeekPricing.isPeak(friday(18, 0)));
        assertFalse(DeepSeekPricing.isPeak(friday(23, 30)));
    }

    @Test
    @DisplayName("周末全天按空闲价")
    void weekendIsAlwaysIdle() {
        // 2026-10-24 周六、10-25 周日
        assertFalse(DeepSeekPricing.isPeak(LocalDateTime.of(2026, 10, 24, 10, 0)));
        assertFalse(DeepSeekPricing.isPeak(LocalDateTime.of(2026, 10, 25, 15, 0)));
    }

    @Test
    @DisplayName("空闲价按官网：输入未命中 ¥1、缓存命中 ¥0.02、输出 ¥4（每百万）")
    void idlePricePerMillion() {
        assertEquals(1.00, DeepSeekPricing.cost(1_000_000, 0, 0, false), 1e-9);
        assertEquals(0.02, DeepSeekPricing.cost(1_000_000, 1_000_000, 0, false), 1e-9);
        assertEquals(4.00, DeepSeekPricing.cost(0, 0, 1_000_000, false), 1e-9);
    }

    @Test
    @DisplayName("高峰价正好是空闲价的两倍")
    void peakIsDouble() {
        assertEquals(2.00, DeepSeekPricing.cost(1_000_000, 0, 0, true), 1e-9);
        assertEquals(8.00, DeepSeekPricing.cost(0, 0, 1_000_000, true), 1e-9);
    }

    @Test
    @DisplayName("真假一次语音指令的账：9.3k 输入 + 25 输出，空闲时段")
    void realVoiceCommandCost() {
        // 取自 2026-10-22 真机采集到的第一行数据（prompt=9264, completion=25）
        double cost = DeepSeekPricing.cost(9264, 0, 25, false);
        // 9264/1e6*1 + 25/1e6*4 = 0.009264 + 0.0001
        assertEquals(0.009364, cost, 1e-9);
    }

    @Test
    @DisplayName("缓存命中数大于输入总数时不产生负费用")
    void cachedTokensCannotExceedPrompt() {
        // 脏数据：cached 比 prompt 还大。若不夹住，未命中会变成负数、费用被抵掉甚至为负
        double cost = DeepSeekPricing.cost(100, 500, 0, false);
        assertTrue(cost >= 0, "费用不能为负");
        assertEquals(0.000002, cost, 1e-12);
    }

    @Test
    @DisplayName("负数 token 一律按 0 处理")
    void negativeTokensAreClamped() {
        assertEquals(0d, DeepSeekPricing.cost(-10, -10, -10, false), 1e-12);
    }
}
