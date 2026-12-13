package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CourseDateParser} 的单元测试（#49，2026-09-24）。
 *
 * <p>要守住三条：
 * <ol>
 *   <li><b>认不出的必须返回 null</b>——绝不猜。上层拿到 null 会再问一遍，
 *       而猜错一个日子，提醒会连着好几天响在错的时候；</li>
 *   <li><b>「下周三」和「周三」不能混</b>——差一整个星期，而那一周正是老人要的；</li>
 *   <li><b>时长不能当日期</b>——「吃两周」是疗程长度（归 {@code DrugBoxSlotParser}），
 *       这里若把它读成某一天，那两周就变成了一天。</li>
 * </ol>
 *
 * <p>固定用 2026-09-24（星期四）当"今天"，免得测试结果跟着运行日期飘。
 */
class CourseDateParserTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 9, 24);

    // ── 今天 / 明天 / 后天 ───────────────────────────────────────────────────

    @Test
    void 今天明天后天大后天() {
        assertEquals(TODAY, CourseDateParser.parseDay("今天", TODAY));
        assertEquals(TODAY, CourseDateParser.parseDay("就从今天开始吧", TODAY));
        assertEquals(TODAY.plusDays(1), CourseDateParser.parseDay("明天", TODAY));
        assertEquals(TODAY.plusDays(1), CourseDateParser.parseDay("明天开始吃", TODAY));
        assertEquals(TODAY.plusDays(2), CourseDateParser.parseDay("后天", TODAY));
        assertEquals(TODAY.plusDays(3), CourseDateParser.parseDay("大后天", TODAY));
    }

    /**
     * 一句话里两天都出现时取<b>后说</b>的那个。
     * <p>
     * 「今天不用，明天开始」这种改口话很常见，按固定优先级取"今天"就等于把他的话听反了——
     * 他会看到提醒从今天就开始响。
     */
    @Test
    void 一句话里两天_取后说的那个() {
        assertEquals(TODAY.plusDays(1), CourseDateParser.parseDay("今天不用，明天开始", TODAY));
        assertEquals(TODAY, CourseDateParser.parseDay("明天不行，今天就开始", TODAY));
    }

    // ── 周几 ────────────────────────────────────────────────────────────────

    @Test
    void 下周三_是下一个自然周的周三() {
        // 2026-09-24 是周四 → 下周一是 09-28 → 下周三 09-30
        assertEquals(LocalDate.of(2026, 9, 30), CourseDateParser.parseDay("下周三", TODAY));
        assertEquals(LocalDate.of(2026, 9, 30), CourseDateParser.parseDay("下个星期三", TODAY));
        assertEquals(LocalDate.of(2026, 9, 30), CourseDateParser.parseDay("下礼拜三", TODAY));
        // 下周一就是下一个自然周的周一，不能算成"3 天后"
        assertEquals(LocalDate.of(2026, 9, 28), CourseDateParser.parseDay("下周一", TODAY));
        assertEquals(LocalDate.of(2026, 10, 4), CourseDateParser.parseDay("下周日", TODAY));
    }

    /**
     * 光说「周三」= 本周内还没到的那一天，<b>已经过了就顺延到下周</b>。
     * <p>
     * 今天周四说「周三开始」，他指的一定是下周三 —— 人不会让一个疗程从昨天开始。
     */
    @Test
    void 光说周几_过了就顺延到下周() {
        assertEquals(LocalDate.of(2026, 9, 30), CourseDateParser.parseDay("周三", TODAY),
                "今天周四，他说的周三只能是下周三");
        assertEquals(LocalDate.of(2026, 9, 25), CourseDateParser.parseDay("周五", TODAY));
        // 今天正好是周三 → 就是今天
        assertEquals(TODAY, CourseDateParser.parseDay("周四", TODAY));
    }

    // ── 具体日子 ────────────────────────────────────────────────────────────

    @Test
    void 几月几号() {
        assertEquals(LocalDate.of(2026, 9, 26), CourseDateParser.parseDay("9月26号", TODAY));
        assertEquals(LocalDate.of(2026, 9, 26), CourseDateParser.parseDay("9月26日", TODAY));
        assertEquals(LocalDate.of(2026, 10, 8), CourseDateParser.parseDay("吃到10月8号", TODAY));
        assertEquals(LocalDate.of(2026, 9, 26), CourseDateParser.parseDay("九月二十六号", TODAY));
    }

    /**
     * 没写年份、而这一天今年已经过去了 → 指明年。
     * <p>
     * 老人说「从9月1号开始」而今天已经 9 月 24 号 —— 今年的 9 月 1 号是个已经过去的日子，
     * 他要的只可能是明年。反过来，若照今年算，日历上一条行都铺不出来（区间整个在过去）。
     */
    @Test
    void 没写年份_今年已过就指明年() {
        assertEquals(LocalDate.of(2027, 9, 1), CourseDateParser.parseDay("从9月1号开始", TODAY));
        assertEquals(LocalDate.of(2026, 10, 1), CourseDateParser.parseDay("从10月1号开始", TODAY));
    }

    @Test
    void 只说几号_按本月算_过了就取下个月() {
        assertEquals(LocalDate.of(2026, 9, 26), CourseDateParser.parseDay("26号", TODAY));
        assertEquals(LocalDate.of(2026, 10, 5), CourseDateParser.parseDay("5号", TODAY));
    }

    @Test
    void 几天后() {
        assertEquals(TODAY.plusDays(3), CourseDateParser.parseDay("三天后", TODAY));
        assertEquals(TODAY.plusDays(2), CourseDateParser.parseDay("再过两天", TODAY));
        assertEquals(TODAY.plusDays(1), CourseDateParser.parseDay("隔一天", TODAY));
    }

    // ── 认不出就返回 null ───────────────────────────────────────────────────

    @Test
    void 认不出来就返回null_绝不猜() {
        assertNull(CourseDateParser.parseDay("看情况吧", TODAY));
        assertNull(CourseDateParser.parseDay("", TODAY));
        assertNull(CourseDateParser.parseDay(null, TODAY));
        assertNull(CourseDateParser.parseDay("昨天", TODAY), "昨天开始的疗程没有意义，不该被认成今天");
    }

    /**
     * 「吃两周」「先吃一个星期」说的是<b>疗程多长</b>，不是"从哪天起"。
     * <p>
     * 这里若也把它认成日期，追问"从哪天起"时老人答「吃两周」，
     * 系统就会把一个时长当成某一天写进去——两件事必须分开。
     */
    @Test
    void 时长不是日期() {
        assertNull(CourseDateParser.parseDay("吃两周", TODAY));
        assertNull(CourseDateParser.parseDay("先吃一个星期", TODAY));
        assertNull(CourseDateParser.parseDay("一天两次", TODAY), "次数更不该被认成日期");
    }

    // ── 「一直吃」 ──────────────────────────────────────────────────────────

    @Test
    void 一直吃认得出() {
        assertTrue(CourseDateParser.saysForever("一直吃"));
        assertTrue(CourseDateParser.saysForever("这盒药长期吃"));
        assertFalse(CourseDateParser.saysForever("吃两周"));
        assertFalse(CourseDateParser.saysForever("吃到下周三"));
    }

    // ── 念给他听 ────────────────────────────────────────────────────────────

    /**
     * 念日期要<b>具体几月几号 + 相对说法</b>一起念。
     * <p>
     * 他嘴里说的是「明天」，系统记的必须是某个日子——只念「明天」他不知道系统记的是哪天，
     * 只念「9月25号」他对不上今天是几号。两个一起念才核得准。
     */
    @Test
    void 念日期_具体日子与相对说法一起念() {
        assertEquals("9月25号，就是明天", CourseDateParser.spoken(TODAY.plusDays(1), TODAY));
        assertEquals("9月24号，就是今天", CourseDateParser.spoken(TODAY, TODAY));
        assertEquals("9月26号，就是后天", CourseDateParser.spoken(TODAY.plusDays(2), TODAY));
        assertEquals("10月8号", CourseDateParser.spoken(LocalDate.of(2026, 10, 8), TODAY));
        // 跨年必须把年份念出来（2026-10-26）：只念「10月8号」，老人会以为是今年
        assertEquals("明年10月8号",
                CourseDateParser.spoken(LocalDate.of(TODAY.getYear() + 1, 10, 8), TODAY));
        assertEquals("去年10月8号",
                CourseDateParser.spoken(LocalDate.of(TODAY.getYear() - 1, 10, 8), TODAY));
        assertEquals(TODAY.getYear() + 2 + "年10月8号",
                CourseDateParser.spoken(LocalDate.of(TODAY.getYear() + 2, 10, 8), TODAY),
                "再远就报年份，不说'后年'");
    }

    // ── 「说开始」还是「只有那一天」（2026-09-26，疑点 B 的判据）─────────────
    //
    //  起止日合成那一问上，老人可能一口气说两个时间（「今天到十月一号」），
    //  也可能只说一个日子词（「明天」）。**后者多半是在答"开始那天"**，
    //  而 parseEndDay 对这两种句子都会返回一个日子 —— 要分开它们，只能看**标记在不在**。
    //  唯一的例外是他自己说了「就 / 只 / 光 / 仅」：那才是"我就那一天"。

    @Test
    void 说没说结束日_看标记在不在() {
        assertTrue(CourseDateParser.saysEndDay("吃到下周三"));
        assertTrue(CourseDateParser.saysEndDay("明天到十月一号"));
        assertTrue(CourseDateParser.saysEndDay("排到下个月"));
        assertFalse(CourseDateParser.saysEndDay("明天"), "光杆一个日子词，没说吃到哪天");
        assertFalse(CourseDateParser.saysEndDay("就明天"), "「就」收窄的是天数，不是指出结束日");
    }

    @Test
    void 说没说是只有那一天_要带就字才算() {
        assertTrue(CourseDateParser.saysJustThatDay("就明天"));
        assertTrue(CourseDateParser.saysJustThatDay("只明天"));
        assertTrue(CourseDateParser.saysJustThatDay("光今天"));
        assertFalse(CourseDateParser.saysJustThatDay("明天"), "没说「就/只」，那只是开始那天");
    }

    @Test
    void 就从明天开始里的那个就是语气词_不算只有那一天() {
        // 光看限定词会被这句骗到：「那就从明天起吧」说的是**从明天开始吃**，
        // 不是"只吃明天"。范围词（从 / 到 / 开始）一在场，一律不算"只有那一天"。
        assertFalse(CourseDateParser.saysJustThatDay("就从明天开始"),
                "这句里的「就」是语气词，说的是从明天开始吃");
        assertFalse(CourseDateParser.saysJustThatDay("明天到十月一号"));
        assertFalse(CourseDateParser.saysJustThatDay("只吃到十月一号"),
                "「只」限制的是排到哪一天，不是在说只有那一天");
    }

    // ── 「月底 / 月末」（少爷 2026-09-26：老人真会这么说，要认）────────────────

    @Test
    void 月底月末_就是那个月的最后一天() {
        LocalDate 月底 = LocalDate.of(2026, 9, 30);
        assertEquals(月底, CourseDateParser.parseDay("月底", TODAY));
        assertEquals(月底, CourseDateParser.parseDay("这个月底", TODAY));
        assertEquals(月底, CourseDateParser.parseDay("本月底", TODAY));
        assertEquals(月底, CourseDateParser.parseDay("这个月末", TODAY));
        assertEquals(月底, CourseDateParser.parseDay("9月底", TODAY), "说死了月份就按那个月");
    }

    @Test
    void 下个月底_要顺延一个月() {
        assertEquals(LocalDate.of(2026, 10, 31), CourseDateParser.parseDay("下个月底", TODAY));
        assertEquals(LocalDate.of(2026, 10, 31), CourseDateParser.parseDay("下月底", TODAY));
    }

    @Test
    void 吃到这个月底_止日认得出来() {
        // 真机踩的：说「明天开始，吃到这个月底」，"月底"一个数字都没有 ⇒ 六条日期判据全落空
        // ⇒ 系统回一句「吃到哪天为止呀？」——他明明说了止日，却被当成没说。
        assertEquals(LocalDate.of(2026, 9, 30),
                CourseDateParser.parseEndDay("吃到这个月底", TODAY));
        assertEquals(LocalDate.of(2026, 9, 30),
                CourseDateParser.parseEndDay("明天开始，吃到这个月底", TODAY));
    }
}
