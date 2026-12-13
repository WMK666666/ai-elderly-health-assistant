package com.example.backend.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 血压 / 血糖 字段抽取。
 *
 * <p>第一组用例钉的是这一类解析<b>最容易出事、也最难发现</b>的那一种错：
 * 「帮我记一下血压」里的「一下」被当成数值 1。它不会报错、流程照常走完，
 * 只是老人那句"要记血压"变成了"高压 = 1"。
 */
class VitalSlotParserTest {

    private static int num(BigDecimal value) {
        return value == null ? -1 : value.intValue();
    }

    @Test
    @DisplayName("⚠️「帮我记一下血压」不许抽出任何一个数")
    void 记一下血压里的一下不是数值() {
        VitalSlotParser.Slots slots = VitalSlotParser.parse("帮我记一下血压");

        assertNull(slots.systolic(), "「一下」不能被当成高压: " + slots.systolic());
        assertNull(slots.diastolic());
        assertNull(slots.glucose());
        assertNull(slots.bareInt(), "「一下」不能被当成裸数: " + slots.bareInt());
        assertEquals(VitalSlotParser.BLOOD_PRESSURE, slots.signType());
        assertFalse(VitalSlotParser.hasMeasurement("帮我记一下血压"),
                "这句话里一个测量值都没有 —— 有就会立刻被当成答了高压");
    }

    @Test
    void 带标签的数字读得准() {
        assertEquals(150, VitalSlotParser.parse("高压一百五").systolic());
        assertEquals(95, VitalSlotParser.parse("低压九十五").diastolic());
        assertEquals(150, VitalSlotParser.parse("高压是一百五十").systolic());
        assertEquals(72, VitalSlotParser.parse("脉搏七十二").pulse());
        assertEquals(0, BigDecimal.valueOf(7.2)
                .compareTo(VitalSlotParser.parse("血糖七点二").glucose()));
    }

    @Test
    void 连着报两个数也分得开() {
        VitalSlotParser.Slots pair = VitalSlotParser.parse("150/95");
        assertEquals(150, pair.systolic());
        assertEquals(95, pair.diastolic());

        VitalSlotParser.Slots spoken = VitalSlotParser.parse("高压150低压95");
        assertEquals(150, spoken.systolic());
        assertEquals(95, spoken.diastolic());
    }

    @Test
    void 只说了个数就按裸数收着() {
        assertEquals(150, VitalSlotParser.parse("一百五").bareInt());
        assertEquals(95, VitalSlotParser.parse("九十五").bareInt());
        assertEquals(150, VitalSlotParser.parse("一百五左右").bareInt());
        assertEquals(150, VitalSlotParser.parse("150").bareInt());
        // 血糖是小数，走另一格
        assertEquals(0, BigDecimal.valueOf(6.8)
                .compareTo(VitalSlotParser.parse("6.8").bareDecimal()));
        assertEquals(0, BigDecimal.valueOf(7.2)
                .compareTo(VitalSlotParser.parse("七点二").bareDecimal()));
    }

    @Test
    @DisplayName("⚠️ ASR 带的句号不许把数值挡在外面（线上原话就是「150。」）")
    void 带标点的数值照样抽得出来() {
        assertEquals(150, VitalSlotParser.parse("150。").bareInt());
        assertEquals(95, VitalSlotParser.parse("九十五，").bareInt());
        assertEquals(150, VitalSlotParser.parse(" 150. ").bareInt());
        assertEquals(150, VitalSlotParser.parse("高压，150。").systolic(), "标签与数字之间夹了逗号");
        assertEquals(95, VitalSlotParser.parse("低压：九十五！").diastolic());
        assertEquals(0, BigDecimal.valueOf(7.2)
                .compareTo(VitalSlotParser.parse("血糖 7.2。").glucose()));
        assertEquals(0, BigDecimal.valueOf(6.8)
                .compareTo(VitalSlotParser.parse("6.8。").bareDecimal()));
        assertEquals(VitalSlotParser.BLOOD_PRESSURE, VitalSlotParser.signTypeOf("血压。"));
        assertEquals("fasting", VitalSlotParser.parse("空腹，血糖六点一。").timing());
        assertTrue(VitalSlotParser.hasMeasurement("150。"), "整串匹配被句号打穿 = 他答了却说没听清");
        assertTrue(VitalSlotParser.hasMeasurement("一百五。"));
    }

    @Test
    void 削标点不许把值本身削掉() {
        // 中段的点与斜杠是值本身
        assertEquals(0, BigDecimal.valueOf(7.2)
                .compareTo(VitalSlotParser.parse("7.2").bareDecimal()));
        VitalSlotParser.Slots pair = VitalSlotParser.parse("150/95。");
        assertEquals(150, pair.systolic());
        assertEquals(95, pair.diastolic());
        // 只有标点 → 没有值
        assertFalse(VitalSlotParser.hasMeasurement("。"));
        assertNull(VitalSlotParser.parse("。").bareInt());
        assertNull(VitalSlotParser.parse("。").bareDecimal());
    }

    @Test
    void 测血压还是测血糖听不出来就不替他猜() {
        assertEquals(VitalSlotParser.BLOOD_PRESSURE, VitalSlotParser.signTypeOf("帮我记一下血压"));
        assertEquals(VitalSlotParser.BLOOD_SUGAR, VitalSlotParser.signTypeOf("帮我记一下血糖"));
        assertEquals(VitalSlotParser.BLOOD_PRESSURE, VitalSlotParser.signTypeOf("高压一百五"));
        assertNull(VitalSlotParser.signTypeOf("血压和血糖都记一下"), "两个都提到 → 不知道指哪个");
        assertNull(VitalSlotParser.signTypeOf("帮我记一下"), "一样都没提");
    }

    @Test
    void 饭前饭后认得出() {
        assertEquals("fasting", VitalSlotParser.parse("空腹血糖六点一").timing());
        assertEquals("after_meal", VitalSlotParser.parse("饭后血糖七点二").timing());
        assertEquals("before_bed", VitalSlotParser.parse("睡前血糖六点八").timing());
        assertNull(VitalSlotParser.parse("血糖七点二").timing());
    }

    @Test
    void 有没有测量值() {
        assertTrue(VitalSlotParser.hasMeasurement("一百五"));
        assertTrue(VitalSlotParser.hasMeasurement("高压150"));
        assertTrue(VitalSlotParser.hasMeasurement("6.8"));
        assertFalse(VitalSlotParser.hasMeasurement("血压"));
        assertFalse(VitalSlotParser.hasMeasurement("好的"));
        assertFalse(VitalSlotParser.hasMeasurement("明天再说吧"));
    }
}
