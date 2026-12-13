package com.example.backend.common.util;

import com.example.backend.model.enums.ReminderStage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一次服药的四声时间线（2026-09-23 少爷定案）的验收。
 *
 * <p>为什么这个类值得单独一测：这四个数字（10 / 10 / 15）散落过四五处
 * ——用药日历的阶段推进、日历上按钮能不能点、语音能不能销账、
 * 定时提醒那条线的四段扫描、前端那第二份照抄。
 * 其中任何一处算错，老人看到的就是自相矛盾的两句话（日历写「漏服」、弹窗还在催他吃药），
 * 而这种错不会抛异常、只会让数据悄悄错。所以把"那一刻算哪一档"钉死在这里。
 */
class DoseTimelineTest {

    /** 一条固定基准时刻：用它加减分钟来验证四声的边界 */
    private static final LocalDateTime T = LocalDateTime.of(2026, 9, 23, 18, 0);

    // ── 绝对时刻版：四声的边界必须一个不差 ──────────────────────────────

    @ParameterizedTest(name = "T{0} 分钟 → {1}")
    @CsvSource({
            // 还没进窗口
            "-30, NONE",
            "-11, NONE",
            // 提前提醒那一档（含左闭边界 T-10）
            "-10, PRE_REMIND",
            "-9,  PRE_REMIND",
            "-1,  PRE_REMIND",
            // 到点（T 本身就是"到时"）
            "0,   DUE_NOW",
            "1,   DUE_NOW",
            "9,   DUE_NOW",
            // 再次提醒那一档
            "10,  REMIND_AGAIN",
            "14,  REMIND_AGAIN",
            // 超时（落漏服 / 未完成 + 通知家属）
            "15,  NOTIFY_FAMILY",
            "120, NOTIFY_FAMILY",
    })
    @DisplayName("档位推进：T-10 / T / T+10 / T+15 四处边界各归各档")
    void stageOf_advancesOnTheExactBoundaries(int offsetMinutes, ReminderStage expected) {
        assertEquals(expected, DoseTimeline.stageOf(T, T.plusMinutes(offsetMinutes)),
                "T+" + offsetMinutes + " 分钟这一档算错了");
    }

    @Test
    @DisplayName("参数缺失一律当「还没到点」，绝不猜一个档出来")
    void stageOf_nullArguments_returnNone() {
        assertEquals(ReminderStage.NONE, DoseTimeline.stageOf(null, T));
        assertEquals(ReminderStage.NONE, DoseTimeline.stageOf(T, null));
    }

    // ── 记录闸门：按钮与语音共用同一个判据 ──────────────────────────────

    @ParameterizedTest(name = "T{0} 分钟时能不能记：{1}")
    @CsvSource({
            "-30, false",
            "-11, false",
            "-10, true",
            "-1,  true",
            "0,   true",
            "60,  true",
    })
    @DisplayName("T-10 之前一律不许记，一到 T-10 就放开")
    void recordableNow_absoluteTime_isGatedAtPreRemind(int offsetMinutes, boolean expected) {
        assertEquals(expected, DoseTimeline.recordableNow(T, T.plusMinutes(offsetMinutes)),
                "T+" + offsetMinutes + " 分钟时的闸门判错了");
    }

    // ── 时段版：与用药日历同一组钟点 ────────────────────────────────────

    @Test
    @DisplayName("四个固定钟点：早上 08:00 / 中午 12:00 / 晚上 18:00 / 睡前 21:00")
    void slotTime_mapsTheFourSlots() {
        assertEquals(LocalTime.of(8, 0), DoseTimeline.slotTime("morning"));
        assertEquals(LocalTime.of(12, 0), DoseTimeline.slotTime("noon"));
        assertEquals(LocalTime.of(18, 0), DoseTimeline.slotTime("evening"));
        assertEquals(LocalTime.of(21, 0), DoseTimeline.slotTime("before_bed"));
        // "night" 是历史别名，必须落到同一个钟点，否则老数据会在另一个时刻响
        assertEquals(LocalTime.of(21, 0), DoseTimeline.slotTime("night"));
    }

    @Test
    @DisplayName("时段认不出时：动手的地方兜底 8 点（不能整段不跑），只展示的地方给 null（不猜）")
    void slotTime_unknownSlot_fallsBackSafely() {
        assertEquals(LocalTime.of(8, 0), DoseTimeline.slotTime("谁也认不出的时段"),
                "阶段推进不能因为一个脏时段就整段不跑（那等于这顿药永远没有提醒）");
        assertNull(DoseTimeline.slotTimeOrNull("谁也认不出的时段"),
                "只展示的地方宁可原样返回库里的状态，也不要猜一个 8 点把它显示成漏服");
        assertNull(DoseTimeline.slotTimeOrNull(null));
    }

    @Test
    @DisplayName("时段版的三个关键时刻：T-10 / T+10 / T+15")
    void slotTime_boundaries() {
        assertEquals(LocalTime.of(17, 50), DoseTimeline.recordableFrom("evening"));
        assertEquals(LocalTime.of(17, 50), DoseTimeline.preRemindAt("evening"));
        assertEquals(LocalTime.of(18, 10), DoseTimeline.remindAgainAt("evening"));
        assertEquals(LocalTime.of(18, 15), DoseTimeline.overdueAt("evening"));

        // 睡前 21:00 往前 10 分钟是 20:50，不跨日
        assertEquals(LocalTime.of(20, 50), DoseTimeline.recordableFrom("before_bed"));
        assertEquals(LocalTime.of(21, 15), DoseTimeline.overdueAt("before_bed"));
    }

    @Test
    @DisplayName("时段版的记录闸门：17:49 不许记、17:50 可以记")
    void recordableNow_slotVersion_isGatedAtPreRemind() {
        assertFalse(DoseTimeline.recordableNow("evening", LocalTime.of(17, 49)),
                "差一分钟也不行——早上把晚上的药记掉，正是这一批要堵的那件事");
        assertTrue(DoseTimeline.recordableNow("evening", LocalTime.of(17, 50)));
        assertTrue(DoseTimeline.recordableNow("evening", LocalTime.of(19, 0)));
        assertFalse(DoseTimeline.recordableNow("evening", null),
                "时间取不到时按「不能记」处理：宁可让老人晚点再点，也不要让他把晚上的药在早上记掉");
    }

    // ── 服药记录闸门：比"能记吗"多一条上界（2026-09-24 少爷定 [T-10, T+15)）────────
    //
    // ⚠️ 这两条守着**一对**判据，不能只测一边：录一条服药的是 recordableDoseNow（两头卡），
    // 而"提醒完成"走的是 recordableNow（只卡下界）。当天正是因为把上界加进了后者，
    // 老人过了点的提醒再也完不成（ElderReminderServiceImplTest 4 个用例立刻变红）。

    @ParameterizedTest(name = "T{0} 分钟时能不能记这一顿药：{1}")
    @CsvSource({
            "-30, false",
            "-11, false",
            "-10, true",
            "0,   true",
            "14,  true",
            "15,  false",
            "60,  false",
    })
    @DisplayName("服药记录：T-10 起可记，T+15 起过了这顿（归家属）")
    void recordableDoseNow_absoluteTime_isBoundedOnBothEnds(int offsetMinutes, boolean expected) {
        LocalDateTime now = T.plusMinutes(offsetMinutes);
        assertEquals(expected, DoseTimeline.recordableDoseNow(T, now),
                "T+" + offsetMinutes + " 分钟时服药闸门判错了");
        if (offsetMinutes >= 15) {
            // 对照：提醒完成那条判据没有上界 —— 过多久都还能点「我完成了」
            assertTrue(DoseTimeline.recordableNow(T, now),
                    "提醒完成不该被上界拦：T+" + offsetMinutes + " 仍然可记");
        }
    }

    @Test
    @DisplayName("时段版的服药闸门：17:50 起可记，18:15 起归家属")
    void recordableDoseNow_slotVersion_isBoundedOnBothEnds() {
        assertFalse(DoseTimeline.recordableDoseNow("evening", LocalTime.of(17, 49)));
        assertTrue(DoseTimeline.recordableDoseNow("evening", LocalTime.of(17, 50)));
        assertTrue(DoseTimeline.recordableDoseNow("evening", LocalTime.of(18, 14)));
        assertFalse(DoseTimeline.recordableDoseNow("evening", LocalTime.of(18, 15)),
                "过了这顿（18:15）就不给老人自己记了 —— 那是补服，归家属");
        assertFalse(DoseTimeline.recordableDoseNow("evening", LocalTime.of(19, 0)));
        assertFalse(DoseTimeline.recordableDoseNow("evening", null));

        // pastRecordWindow 用来把"过了这顿"与"还没到点"分开：两句话术完全相反
        assertTrue(DoseTimeline.pastRecordWindow("evening", LocalTime.of(18, 15)));
        assertFalse(DoseTimeline.pastRecordWindow("evening", LocalTime.of(17, 49)));
    }

    @Test
    @DisplayName("时段中文名：播报与家属短信里念的是这四个词")
    void slotLabel_readsLikeASentence() {
        assertEquals("早上", DoseTimeline.slotLabel("morning"));
        assertEquals("中午", DoseTimeline.slotLabel("noon"));
        assertEquals("晚上", DoseTimeline.slotLabel("evening"));
        assertEquals("睡前", DoseTimeline.slotLabel("before_bed"));
        assertEquals("睡前", DoseTimeline.slotLabel("night"));
        assertEquals("", DoseTimeline.slotLabel(null));
    }

    // ── 档位高低：阶段推进「只许往前走」全靠它 ──────────────────────────

    @Test
    @DisplayName("档位高低顺序：老数据里的 overdue 与 due_now 同档，remind_again 夹在它们与 notify_family 之间")
    void rank_ordersTheFourVoices() {
        assertTrue(ReminderStage.NONE.rank() < ReminderStage.PRE_REMIND.rank());
        assertTrue(ReminderStage.PRE_REMIND.rank() < ReminderStage.DUE_NOW.rank());
        // 同档才让老行被"再次提醒"正常推着走（当年"超时提醒"那一档已并入通知家属）
        assertEquals(ReminderStage.DUE_NOW.rank(), ReminderStage.OVERDUE.rank());
        assertTrue(ReminderStage.DUE_NOW.rank() < ReminderStage.REMIND_AGAIN.rank());
        assertTrue(ReminderStage.REMIND_AGAIN.rank() < ReminderStage.NOTIFY_FAMILY.rank());
    }

    @Test
    @DisplayName("枚举 ↔ code 来回转换不失真，认不出的 code 落到 none")
    void stage_fromCode_isRoundTripSafe() {
        for (ReminderStage stage : ReminderStage.values()) {
            assertEquals(stage, ReminderStage.fromCode(stage.getCode()));
        }
        assertEquals(ReminderStage.NONE, ReminderStage.fromCode("不认识的档"));
        assertEquals(ReminderStage.NONE, ReminderStage.fromCode(null));
    }

    // ── 「他自己说漏了吃」时按窗口状态回的那三句（S4，2026-09-25 少爷定稿）──────

    @ParameterizedTest(name = "T{0} 分钟 → 回哪一句")
    @CsvSource({
            // 还没到 T-10：这一顿还没到
            "-30, 还未到这个药品的服药时间",
            "-11, 还未到这个药品的服药时间",
            // [T-10, T+15)：现在还能吃，也还能记
            "-10, 当前依然是可服药时间",
            "0,   当前依然是可服药时间",
            "14,  当前依然是可服药时间",
            // T+15 及以后：这顿归家属那条路
            "15,  已经过了应该服药的时间，请联系家属",
            "600, 已经过了应该服药的时间，请联系家属",
    })
    void doseWindowReply_按这一顿现在处在哪一档回话(int offsetMinutes, String expected) {
        // 参数顺序是（这一顿几点，现在几点）：T 是到点时刻，now = T + offset
        assertEquals(expected, DoseTimeline.doseWindowReply(T, T.plusMinutes(offsetMinutes)));
    }

    @Test
    @DisplayName("这三句与「到点窗里销账、而这一顿已过」那句**不是同一句**（两处处境不同，别合并）")
    void doseWindowReply_isNotThePastWindowReply() {
        assertNotEquals(DoseTimeline.PAST_DOSE_WINDOW_REPLY,
                DoseTimeline.doseWindowReply(T, T.plusMinutes(20)));
    }

    @Test
    @DisplayName("时刻拿不到时按最保守的那句回：不催他、也不惊动家属")
    void doseWindowReply_缺时刻按还没到回() {
        assertEquals(DoseTimeline.NOT_YET_DOSE_REPLY, DoseTimeline.doseWindowReply(null, T));
        assertEquals(DoseTimeline.NOT_YET_DOSE_REPLY, DoseTimeline.doseWindowReply(T, null));
    }

    @Test
    @DisplayName("给了档位就直接用：NONE 归「还没到」，notify_family 归「已过」，其余都算「还能吃」")
    void doseWindowReply_byStage() {
        assertEquals(DoseTimeline.NOT_YET_DOSE_REPLY, DoseTimeline.doseWindowReply(ReminderStage.NONE));
        assertEquals(DoseTimeline.RECORDABLE_DOSE_REPLY,
                DoseTimeline.doseWindowReply(ReminderStage.PRE_REMIND));
        assertEquals(DoseTimeline.RECORDABLE_DOSE_REPLY,
                DoseTimeline.doseWindowReply(ReminderStage.DUE_NOW));
        assertEquals(DoseTimeline.RECORDABLE_DOSE_REPLY,
                DoseTimeline.doseWindowReply(ReminderStage.REMIND_AGAIN));
        // overdue 是老数据里的历史档（当年"超时提醒"已并入通知家属），它仍算"还能吃"那一档
        assertEquals(DoseTimeline.RECORDABLE_DOSE_REPLY,
                DoseTimeline.doseWindowReply(ReminderStage.OVERDUE));
        assertEquals(DoseTimeline.PAST_DOSE_TIME_REPLY,
                DoseTimeline.doseWindowReply(ReminderStage.NOTIFY_FAMILY));
    }
}
