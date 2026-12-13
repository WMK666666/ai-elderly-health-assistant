package com.example.backend.common.util;

import com.example.backend.model.entity.VitalRecord.Level;
import com.example.backend.model.entity.VitalRecord.MeasureTiming;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 血压 / 血糖判定阈值。
 *
 * <p>这个测试的作用不是"证明代码能跑"，而是<b>把每个容易写错的方向钉住</b>：
 * <ul>
 *   <li>血压"偏高"线<b>随年龄放松</b>（140→150），"偏低"线<b>也放松</b>（90→100）；
 *       而血糖"偏低"线<b>越老越紧</b>（3.9→4.4）。两个方向是反的，写反了没人看得出来。</li>
 *   <li>糖尿病档的"偏低"<b>只看低血糖线，不看目标下限</b> ——
 *       不然糖尿病老人每次空腹 5.0 都被报"偏低"，天天报警，最后他会把功能关掉。</li>
 *   <li>糖尿病档的"偏高"线是<b>目标上限（含端点）</b>，所以 7.2 达标、7.3 才偏高；
 *       无糖尿病档的"偏高"线是<b>异常线</b>，7.0 就偏高。压线含义不同。</li>
 *   <li>{@code critical} 优先于 {@code low}，{@code low} 优先于 {@code high}。</li>
 * </ul>
 */
class VitalThresholdsTest {

    private static final VitalAgeBand LT65 = VitalAgeBand.LT65;
    private static final VitalAgeBand MID = VitalAgeBand.AGE_65_79;
    private static final VitalAgeBand OLD = VitalAgeBand.GE80;

    // ────────────────────────── 血压：偏高线随年龄放松 ──────────────────────────

    @Test
    void 血压_65岁以下_140就偏高() {
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(139, 89, LT65));
        assertEquals(Level.HIGH, VitalThresholds.assessBloodPressure(140, 89, LT65));
    }

    @Test
    void 血压_65岁以上_140还算平稳_150才偏高() {
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(140, 89, MID),
                "同样 140/89，65 岁的人该提醒、75 岁的人不用紧张");
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(149, 89, MID));
        assertEquals(Level.HIGH, VitalThresholds.assessBloodPressure(150, 89, MID));
    }

    @Test
    void 血压_低压偏高线不分年龄_都是90() {
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(120, 89, MID));
        assertEquals(Level.HIGH, VitalThresholds.assessBloodPressure(120, 90, MID));
    }

    // ────────────────────────── 血压：偏低线也随年龄放松 ──────────────────────────

    @Test
    void 血压_65岁以下_90算正常_89才偏低() {
        assertEquals(Level.LOW, VitalThresholds.assessBloodPressure(89, 60, LT65));
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(90, 60, LT65));
    }

    @Test
    void 血压_80岁以上_100以下就要提醒了() {
        assertEquals(Level.LOW, VitalThresholds.assessBloodPressure(99, 60, OLD),
                "80 岁以上收缩压 95 已经不是「正常偏低」，是要当心跌倒的那个区间");
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(100, 60, OLD));
        // 同一个人放到 65-79 档就是正常 —— 这就是分档的意义
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(95, 60, MID));
    }

    @Test
    void 血压_低压偏低线不分年龄_都是60() {
        assertEquals(Level.LOW, VitalThresholds.assessBloodPressure(110, 59, OLD));
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(110, 60, OLD));
    }

    // ────────────────────────── 血压：重度偏高 ──────────────────────────

    @Test
    void 血压_180或110以上是重度_不分年龄() {
        assertEquals(Level.CRITICAL, VitalThresholds.assessBloodPressure(180, 100, LT65));
        assertEquals(Level.CRITICAL, VitalThresholds.assessBloodPressure(180, 100, OLD));
        assertEquals(Level.HIGH, VitalThresholds.assessBloodPressure(179, 100, LT65));
        assertEquals(Level.CRITICAL, VitalThresholds.assessBloodPressure(120, 110, LT65));
        assertEquals(Level.HIGH, VitalThresholds.assessBloodPressure(120, 109, LT65));
    }

    @Test
    void 血压_重度优先于偏低_低优先于偏高() {
        // 高压 185 同时低压 55：该说的是"高得太多"，不是"有点低"
        assertEquals(Level.CRITICAL, VitalThresholds.assessBloodPressure(185, 55, LT65));
        // 高压 85（低）同时低压 95（高）：低血压会当场晕倒，先报低
        assertEquals(Level.LOW, VitalThresholds.assessBloodPressure(85, 95, LT65));
    }

    @Test
    void 血压_数字不全时不算异常_交给反问处理() {
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(150, null, LT65),
                "只有高压时该由调用方去问他低压，而不是在这里判一个「偏高」出来");
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodPressure(null, null, LT65));
    }

    // ────────────────────────── 血糖：无糖尿病（异常线） ──────────────────────────

    @Test
    void 血糖_无糖尿病_空腹线随年龄放松() {
        assertEquals(Level.NORMAL, sugar("6.9", MeasureTiming.FASTING, LT65, false));
        assertEquals(Level.HIGH, sugar("7.0", MeasureTiming.FASTING, LT65, false));
        assertEquals(Level.NORMAL, sugar("7.7", MeasureTiming.FASTING, MID, false));
        assertEquals(Level.HIGH, sugar("7.8", MeasureTiming.FASTING, MID, false));
        assertEquals(Level.NORMAL, sugar("8.2", MeasureTiming.FASTING, OLD, false));
        assertEquals(Level.HIGH, sugar("8.3", MeasureTiming.FASTING, OLD, false));
    }

    @Test
    void 血糖_无糖尿病_饭后线() {
        assertEquals(Level.NORMAL, sugar("11.0", MeasureTiming.AFTER_MEAL, LT65, false));
        assertEquals(Level.HIGH, sugar("11.1", MeasureTiming.AFTER_MEAL, LT65, false));
        assertEquals(Level.HIGH, sugar("13.9", MeasureTiming.AFTER_MEAL, OLD, false));
    }

    @Test
    void 血糖_低血糖线越老越紧() {
        assertEquals(Level.LOW, sugar("3.8", MeasureTiming.FASTING, LT65, false));
        assertEquals(Level.NORMAL, sugar("3.9", MeasureTiming.FASTING, LT65, false));
        assertEquals(Level.LOW, sugar("3.9", MeasureTiming.FASTING, MID, false));
        assertEquals(Level.LOW, sugar("4.3", MeasureTiming.FASTING, OLD, false));
        assertEquals(Level.NORMAL, sugar("4.4", MeasureTiming.FASTING, OLD, false));
    }

    @Test
    void 血糖_低优先于高() {
        // 低血糖先判：老人低血糖会直接晕倒，比高血糖危险
        assertEquals(Level.LOW, sugar("3.0", MeasureTiming.FASTING, OLD, false));
    }

    @Test
    void 血糖_没说时机时按非空腹宽松处理() {
        assertEquals(Level.NORMAL, sugar("8.0", MeasureTiming.RANDOM, LT65, false));
        assertEquals(Level.NORMAL, sugar("8.0", null, LT65, false));
    }

    // ────────────────────────── 血糖：有糖尿病（控制目标） ──────────────────────────

    @Test
    void 血糖_糖尿病档_空腹目标是上限含端点() {
        // 目标 5.0–7.2 ⇒ 7.2 达标，7.3 才偏高
        assertEquals(Level.NORMAL, sugar("7.2", MeasureTiming.FASTING, LT65, true),
                "7.2 本身在达标区间里，报偏高会让他白白紧张");
        assertEquals(Level.HIGH, sugar("7.3", MeasureTiming.FASTING, LT65, true));

        assertEquals(Level.NORMAL, sugar("8.3", MeasureTiming.FASTING, MID, true));
        assertEquals(Level.HIGH, sugar("8.4", MeasureTiming.FASTING, MID, true));
        assertEquals(Level.NORMAL, sugar("10.0", MeasureTiming.FASTING, OLD, true));
        assertEquals(Level.HIGH, sugar("10.1", MeasureTiming.FASTING, OLD, true));
    }

    @Test
    void 血糖_糖尿病档_目标下限不是偏低线() {
        // 糖尿病老人空腹 5.0 说明控制得好，绝不能报"偏低"
        assertEquals(Level.NORMAL, sugar("5.0", MeasureTiming.FASTING, OLD, true),
                "目标下限只是「理想控制」的下沿，低于它不是坏事 —— 报偏低会天天误报");
        assertEquals(Level.NORMAL, sugar("5.1", MeasureTiming.FASTING, OLD, true));
        // 真正的危险线是低血糖（<4.4 对 80 岁以上）
        assertEquals(Level.LOW, sugar("4.3", MeasureTiming.FASTING, OLD, true));
    }

    @Test
    void 血糖_糖尿病档比普通人群宽松() {
        // 同一个 7.5：没糖尿病的人要提示"去查一下"，有糖尿病的人只是"今天控得一般"
        assertEquals(Level.HIGH, sugar("7.5", MeasureTiming.FASTING, LT65, false));
        assertEquals(Level.NORMAL, sugar("7.5", MeasureTiming.FASTING, MID, true));
    }

    @Test
    void 血糖_没填年龄时_按最敏感档判() {
        // UNKNOWN 兜底到 LT65：空腹 7.0 就提示
        assertEquals(Level.HIGH, sugar("7.0", MeasureTiming.FASTING, VitalAgeBand.UNKNOWN, false));
        assertEquals(Level.HIGH, sugar("7.0", MeasureTiming.FASTING, null, false));
    }

    @Test
    void 血糖_没填值时不算异常() {
        assertEquals(Level.NORMAL, VitalThresholds.assessBloodSugar(null, MeasureTiming.FASTING, LT65, true));
    }

    private static Level sugar(String value, MeasureTiming timing, VitalAgeBand band, boolean diabetic) {
        return VitalThresholds.assessBloodSugar(new BigDecimal(value), timing, band, diabetic);
    }
}
