package com.example.backend.common.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 「有效期到什么时候」解析器的单元测试（2026-09-21 新增）。
 * <p>
 * 它管的是<b>加药箱追问里最容易被答得含糊的那一项</b>：老人会说「明年三月」「还有半年」
 * 「记不清了」，而库里要的是 {@code yyyy-MM-dd}。三处口径各自都有它反过来的坏结果，
 * 所以下面按口径分成三组，别为了"识别率好看"把它们放宽：
 * <ol>
 *   <li><b>只到月 → 取月末</b>：取月初会把还能吃半个月的药提前判成过期，害他白扔一盒；</li>
 *   <li><b>只说月份 → 按今年算</b>：「5月」不滚到明年。老人是发现药过期了才来说的，
 *       滚成明年就等于把一盒过期药记成"还有大半年"，把危险藏起来；</li>
 *   <li><b>听不懂 → 空着</b>：编一个有效期会真的改变行为（排计划时会把"过期药"排除掉）。</li>
 * </ol>
 */
class ExpiryDateParserTest {

    /** 固定"今天"，免得测试在月底/年底自己飘 */
    private static final LocalDate TODAY = LocalDate.of(2026, 9, 21);

    // ── 明确说了年月 ─────────────────────────────────────────────────────────

    @Test
    void 年月都说了_取那个月的最后一天() {
        assertEquals(LocalDate.of(2027, 5, 31), ExpiryDateParser.parse("有效期到2027年5月", TODAY));
        assertEquals(LocalDate.of(2027, 5, 31), ExpiryDateParser.parse("2027-05", TODAY));
    }

    @Test
    void 只说了年_按那年年底() {
        assertEquals(LocalDate.of(2027, 12, 31), ExpiryDateParser.parse("保质期到2027年", TODAY));
    }

    @Test
    void 相对年_明年三月() {
        assertEquals(LocalDate.of(2027, 3, 31), ExpiryDateParser.parse("明年三月到期", TODAY));
        assertEquals(LocalDate.of(2026, 12, 31), ExpiryDateParser.parse("今年年底就到期了", TODAY));
    }

    @Test
    void 相对年不带月_按那年年底() {
        assertEquals(LocalDate.of(2027, 12, 31), ExpiryDateParser.parse("是明年到期", TODAY));
    }

    @Test
    void 已经过去的年份照实记_不往前滚() {
        // 老人翻出一盒老药，包装上印的就是这个年月。往前滚成明年，等于把过期药记成没过期
        assertEquals(LocalDate.of(2023, 5, 31), ExpiryDateParser.parse("2023年5月", TODAY));
    }

    // ── 口语锚点 ────────────────────────────────────────────────────────────

    @Test
    void 年底与月底() {
        assertEquals(LocalDate.of(2026, 12, 31), ExpiryDateParser.parse("年底", TODAY));
        assertEquals(LocalDate.of(2026, 9, 30), ExpiryDateParser.parse("月底到期", TODAY));
    }

    // 「下个月」：老人说个大概时最常用的一句（2026-09-22 加，修 #2 回归）
    @Test
    void 下个月_算到下个月的月末() {
        assertEquals(LocalDate.of(2026, 10, 31), ExpiryDateParser.parse("有效期到下个月", TODAY));
        assertEquals(LocalDate.of(2026, 10, 31), ExpiryDateParser.parse("下一个月", TODAY));
        assertEquals(LocalDate.of(2026, 10, 31), ExpiryDateParser.parse("下月到期", TODAY));
    }

    @Test
    void 下个月底_不能被判成本月的月底() {
        // 「下个月底」里也含「月底」二字：判据的顺序错了就会算成 9-30，整整差一个月
        assertEquals(LocalDate.of(2026, 10, 31), ExpiryDateParser.parse("下个月底", TODAY));
    }

    @Test
    void 还有半年() {
        assertEquals(LocalDate.of(2027, 3, 31), ExpiryDateParser.parse("还有半年呢", TODAY));
    }

    @Test
    void 还有N个月_中文数字也要认() {
        assertEquals(LocalDate.of(2026, 12, 31), ExpiryDateParser.parse("还有三个月", TODAY));
        assertEquals(LocalDate.of(2026, 11, 30), ExpiryDateParser.parse("还有两个月", TODAY));
        assertEquals(LocalDate.of(2026, 12, 31), ExpiryDateParser.parse("再过3个月", TODAY));
    }

    @Test
    void 还有N年() {
        assertEquals(LocalDate.of(2028, 9, 30), ExpiryDateParser.parse("还有两年才过期", TODAY));
    }

    // ── 只说月份 ────────────────────────────────────────────────────────────

    @Test
    void 只说了月份_按今年算_即使已经过去() {
        // 口径二：这个 5 月就是已经过去的那个 5 月，不能滚成明年
        assertEquals(LocalDate.of(2026, 5, 31), ExpiryDateParser.parse("5月", TODAY));
        assertEquals(LocalDate.of(2026, 1, 31), ExpiryDateParser.parse("一月份到期", TODAY));
    }

    // ── 护栏：不能被"顺手认出来"的东西 ──────────────────────────────────────

    @Test
    void 答不知道或听不清_一律空着() {
        assertNull(ExpiryDateParser.parse("不知道", TODAY), "答不出来就得空着，不能编一个日期");
        assertNull(ExpiryDateParser.parse("记不清了", TODAY));
        assertNull(ExpiryDateParser.parse("看不清上面的字", TODAY));
        assertNull(ExpiryDateParser.parse("", TODAY));
        assertNull(ExpiryDateParser.parse(null, TODAY));
    }

    @Test
    void 用药用法里的数字不许被当成月份() {
        // 「一天两次」「一次三片」也含数字加量词，而它们说的是怎么吃、不是有效期
        assertNull(ExpiryDateParser.parse("一天两次", TODAY));
        assertNull(ExpiryDateParser.parse("一次三片", TODAY));
        assertNull(ExpiryDateParser.parse("睡前吃一次", TODAY));
    }

    @Test
    void 吃半年是疗程不是有效期() {
        // 「还有半年」才是有效期；少了前缀就分不开，所以 MONTHS_LATER / HALF_YEAR 都强制要前缀
        assertNull(ExpiryDateParser.parse("吃半年", TODAY));
        assertNull(ExpiryDateParser.parse("先吃三个月", TODAY));
    }

    @Test
    void 月份越界不认() {
        // 「13月」是听错了，认下来就是替老人编一个日期
        assertNull(ExpiryDateParser.parse("13月", TODAY));
    }

    @Test
    void 没给今天也算不出来() {
        assertNull(ExpiryDateParser.parse("明年三月", null));
    }
}
