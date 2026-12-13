package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 口语时段换算单元测试。
 *
 * <p>这一层的价值全在「<b>顺序</b>」和「<b>不顺延</b>」两个坑上，所以用例也集中在这两处：
 * 前者决定「晚饭前」会不会被排成「晚上」的 18:00，后者决定每天重复的第一次落在今天还是明天。
 */
class ReminderTimeResolverTest {

    // ── 口语时段 → 钟点 ────────────────────────────────────────────────────

    @Test
    void 晚饭后_映射到傍晚六点() {
        assertEquals(LocalTime.of(18, 0), ReminderTimeResolver.colloquialSlot("每天晚饭后提醒我吃药"));
    }

    /**
     * 顺序护栏：词表用「包含」匹配，长的说法必须排在短的之前。
     * <p>
     * 「晚饭前」是 17:30，而「晚上」是 18:00。若「晚上」先被匹配上，
     * 老人说「晚饭前吃药」就会被排到晚半小时——他核对饭点时会觉得系统没听懂，但说不清哪里不对。
     */
    @Test
    void 晚饭前_不被晚上抢走() {
        assertEquals(LocalTime.of(17, 30), ReminderTimeResolver.colloquialSlot("每天晚饭前提醒我吃药"));
    }

    @Test
    void 三餐前后各有各的钟点() {
        assertEquals(LocalTime.of(7, 0), ReminderTimeResolver.colloquialSlot("早饭前"));
        assertEquals(LocalTime.of(8, 0), ReminderTimeResolver.colloquialSlot("早饭后"));
        assertEquals(LocalTime.of(11, 30), ReminderTimeResolver.colloquialSlot("午饭前"));
        assertEquals(LocalTime.of(12, 30), ReminderTimeResolver.colloquialSlot("午饭后"));
        assertEquals(LocalTime.of(17, 30), ReminderTimeResolver.colloquialSlot("晚饭前"));
        assertEquals(LocalTime.of(18, 0), ReminderTimeResolver.colloquialSlot("晚饭后"));
    }

    @Test
    void 睡前_映射到晚上九点() {
        assertEquals(LocalTime.of(21, 0), ReminderTimeResolver.colloquialSlot("每天睡觉前提醒我吃药"));
        assertEquals(LocalTime.of(21, 0), ReminderTimeResolver.colloquialSlot("每天睡前提醒我吃药"));
    }

    /**
     * 光杆的「饭前」「饭后」不认：老人没说哪一顿，猜一个钟点等于替他做决定。
     * 认不出就返回 null，交给模型层去问或去判断。
     */
    @Test
    void 没说哪一顿的饭后_不猜() {
        assertNull(ReminderTimeResolver.colloquialSlot("饭后提醒我吃药"));
        assertNull(ReminderTimeResolver.colloquialSlot("提醒我吃药"));
        assertNull(ReminderTimeResolver.colloquialSlot(null));
    }

    // ── 「每天」的识别 ──────────────────────────────────────────────────────

    @Test
    void 常见的每天说法都认() {
        assertTrue(ReminderTimeResolver.saysDaily("每天晚饭后提醒我吃药"));
        assertTrue(ReminderTimeResolver.saysDaily("每日提醒我量血压"));
        assertTrue(ReminderTimeResolver.saysDaily("天天都要吃药"));
        assertTrue(ReminderTimeResolver.saysDaily("每晚提醒我泡脚"));
    }

    /** 一次性提醒不该被误判成每天：否则老人说「明天早上八点提醒我复诊」会变成天天响 */
    @Test
    void 只说一次的说法不认每天() {
        assertFalse(ReminderTimeResolver.saysDaily("明天早上八点提醒我复诊"));
        assertFalse(ReminderTimeResolver.saysDaily("1小时后提醒我吃药"));
        assertFalse(ReminderTimeResolver.saysDaily(null));
    }

    // ── 首次时刻：每天重复才顺延 ────────────────────────────────────────────

    @Test
    void 每天重复_今天的点已过就顺延到明天() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 20, 0);
        LocalDateTime todayEvening = LocalDateTime.of(2026, 9, 20, 18, 0);

        assertEquals(LocalDateTime.of(2026, 9, 21, 18, 0),
                ReminderTimeResolver.firstOccurrence(todayEvening, true, now),
                "老人 20:00 说「每天晚饭后」，今天的 18:00 已过——他说的是每天，第一次落在明天才对");
    }

    /**
     * 一次性提醒<b>刻意不顺延</b>：这是「宁可不匹配，不可匹配错」的同一条道理。
     * 他 20:00 说「今天晚饭后提醒我吃药」时，更可能是说错了时间，
     * 直接排到明天等于把一句听不懂的话办成了一件他不想要的事。
     */
    @Test
    void 一次性提醒_今天的点已过不顺延() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 20, 0);
        LocalDateTime todayEvening = LocalDateTime.of(2026, 9, 20, 18, 0);

        assertEquals(todayEvening, ReminderTimeResolver.firstOccurrence(todayEvening, false, now),
                "一次性提醒保持原样，由服务层报错让老人再说一次");
    }

    @Test
    void 还没到点则原样返回() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 20, 0);
        LocalDateTime tomorrow = LocalDateTime.of(2026, 9, 21, 8, 0);

        assertEquals(tomorrow, ReminderTimeResolver.firstOccurrence(tomorrow, true, now));
    }

    // ── 每 N 天（V18）───────────────────────────────────────────────────────

    @Test
    void 两天一次与三天一次_各归各的间隔() {
        assertEquals(2, ReminderTimeResolver.intervalDaysOf("两天提醒我吃一次降压药"));
        assertEquals(2, ReminderTimeResolver.intervalDaysOf("隔天吃一次"));
        assertEquals(3, ReminderTimeResolver.intervalDaysOf("三天提醒我吃一次"));
        assertEquals(3, ReminderTimeResolver.intervalDaysOf("隔两天吃一次"));
    }

    /**
     * 「隔两天」里面含「两天」这一截，判反了就是 2 天一次——
     * 老人会在不该吃药的那天被叫去吃药，比漏一顿更坏。
     */
    @Test
    void 隔两天_必须判成三天而不是两天() {
        assertEquals(3, ReminderTimeResolver.intervalDaysOf("每隔两天提醒我吃一次"));
    }

    /**
     * 「三天后提醒我复诊」是一次性的未来点，不是每三天一次的疗程。
     * 少了这条护栏，他去复查一次就再也不用去了，却要三天被叫一次。
     */
    @Test
    void 三天后_不是每三天() {
        assertNull(ReminderTimeResolver.intervalDaysOf("三天后提醒我去复诊"));
        assertNull(ReminderTimeResolver.intervalDaysOf("两天以后提醒我喝水"));
    }

    @Test
    void 只说每天_没有间隔() {
        assertNull(ReminderTimeResolver.intervalDaysOf("每天晚饭后提醒我吃药"));
        assertNull(ReminderTimeResolver.intervalDaysOf(null));
    }

    @Test
    void 重复步长_认枚举值也认老人原话() {
        assertEquals(1, ReminderTimeResolver.repeatDaysOf("daily"));
        assertEquals(1, ReminderTimeResolver.repeatDaysOf("interval"));
        assertEquals(1, ReminderTimeResolver.repeatDaysOf("每天"));
        assertEquals(2, ReminderTimeResolver.repeatDaysOf("两天一次"));
        assertEquals(3, ReminderTimeResolver.repeatDaysOf("interval", "三天吃一次"));
        assertNull(ReminderTimeResolver.repeatDaysOf("none"));
        // 模型把「每天」留在正文里而不填 repeat 字段时，靠兜底字段接住
        assertEquals(1, ReminderTimeResolver.repeatDaysOf("", "记得每天吃药"));
        assertNull(ReminderTimeResolver.repeatDaysOf("", "明天早上八点提醒我"));
    }

    /** 念给老人听的重复词必须只有一份：确认话术、工具回话、角标都用这一个 */
    @Test
    void 重复词_每天与每N天() {
        assertEquals("每天", ReminderTimeResolver.repeatWord(1));
        assertEquals("每 3 天", ReminderTimeResolver.repeatWord(3));
        assertEquals("", ReminderTimeResolver.repeatWord(null));
    }
}
