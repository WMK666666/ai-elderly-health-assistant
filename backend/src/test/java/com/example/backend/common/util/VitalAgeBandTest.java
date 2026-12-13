package com.example.backend.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 年龄分档。
 *
 * <p>分档线（65 / 80）是判定标准的分水岭，所以两个边界数字各钉一次。
 * <p>另外钉住 <b>{@code null} 年龄走最敏感档</b> —— 这条是价值判断不是技术判断：
 * 老人没填年龄时，宁可按"最容易触发提醒"的那一档报警，也不能因为没数据就静默变"正常"
 * （漏告知远比多告知严重）。
 */
class VitalAgeBandTest {

    @Test
    void 分档边界_64与65_79与80() {
        assertEquals(VitalAgeBand.LT65, VitalAgeBand.of(64));
        assertEquals(VitalAgeBand.AGE_65_79, VitalAgeBand.of(65));
        assertEquals(VitalAgeBand.AGE_65_79, VitalAgeBand.of(79));
        assertEquals(VitalAgeBand.GE80, VitalAgeBand.of(80));
    }

    @Test
    void 一个很年轻的年龄_也在第一档() {
        assertEquals(VitalAgeBand.LT65, VitalAgeBand.of(0));
        assertEquals(VitalAgeBand.LT65, VitalAgeBand.of(40));
    }

    @Test
    void 没填年龄_走UNKNOWN() {
        assertEquals(VitalAgeBand.UNKNOWN, VitalAgeBand.of(null));
    }

    @Test
    void UNKNOWN兜底到最敏感的那一档() {
        assertEquals(VitalAgeBand.LT65, VitalAgeBand.UNKNOWN.effective(),
                "没填年龄时按最敏感档判 —— 宁可多提醒一次，不能漏");

        // 其余档不被改动
        assertEquals(VitalAgeBand.LT65, VitalAgeBand.LT65.effective());
        assertEquals(VitalAgeBand.AGE_65_79, VitalAgeBand.AGE_65_79.effective());
        assertEquals(VitalAgeBand.GE80, VitalAgeBand.GE80.effective());
    }

    @Test
    void code与库里存的字符串一致() {
        assertEquals("lt65", VitalAgeBand.LT65.getCode());
        assertEquals("65_79", VitalAgeBand.AGE_65_79.getCode());
        assertEquals("ge80", VitalAgeBand.GE80.getCode());
        assertEquals("unknown", VitalAgeBand.UNKNOWN.getCode());
    }

    @Test
    void 未知code返回null_不给静默默认值() {
        assertNull(VitalAgeBand.fromCode("lt66"));
        assertNull(VitalAgeBand.fromCode(null));
        assertEquals(VitalAgeBand.GE80, VitalAgeBand.fromCode("ge80"));
    }
}
