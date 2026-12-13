package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 「第一个」「药3」这类序号指代的解析单测。
 *
 * <p>这一层只有一件事要说清：<b>哪句在指屏幕、哪句不在</b>。
 * 它后面连着的是「把哪一盒药撤出药箱」，判宽了就是把别人正吃着的药停掉，
 * 所以护栏用例（不该匹配的）比正向用例更重要 —— 与 {@code RuleIntentResolverTest} 同一个道理。
 */
class ScreenOrdinalResolverTest {

    // ── 正向：确实在指屏幕上第几行 ──────────────────────────────────────────

    @Test
    void 第一个我扔了_指第一行() {
        assertEquals(Optional.of(1), ScreenOrdinalResolver.resolve("第一个我扔了", 4));
    }

    @Test
    void 第2项_阿拉伯数字也认() {
        assertEquals(Optional.of(2), ScreenOrdinalResolver.resolve("第2项不要了", 4));
    }

    @Test
    void 第三盒以后不吃了_量词盒() {
        assertEquals(Optional.of(3), ScreenOrdinalResolver.resolve("第三盒以后不吃了", 5));
    }

    @Test
    void 药3以后不吃了_编号挂在药后面() {
        assertEquals(Optional.of(3), ScreenOrdinalResolver.resolve("药3以后不吃了", 5));
    }

    @Test
    void 药二以后不吃了_中文数字走同一个解析器() {
        assertEquals(Optional.of(2), ScreenOrdinalResolver.resolve("药二以后不吃了", 5));
    }

    @Test
    void 最后那个不要了_要拿到总行数才算得出来() {
        assertEquals(Optional.of(4), ScreenOrdinalResolver.resolve("最后那个不要了", 4));
    }

    @Test
    void 最下面那个_和最后同义() {
        assertEquals(Optional.of(3), ScreenOrdinalResolver.resolve("最下面那个不要了", 3));
    }

    @Test
    void 底下的那个_量词前夹一个的也认() {
        assertEquals(Optional.of(4), ScreenOrdinalResolver.resolve("底下的那个不要了", 4));
    }

    /**
     * 一句话里指了两处（「先扔第一个，最后那个也扔了」）时<b>不猜</b>。
     * <p>
     * 他指的是两盒药，而一次只办得了一盒 —— 挑一个就是替他决定扔哪盒。
     * 这句的出口是追问「您说的是哪一盒」，他自己会挑一个说。
     */
    @Test
    void 同时报了号和最后_不猜() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("第一个我扔了最后那个也扔了吧", 4));
    }

    // ── 护栏：看着像序号，其实说的是别的 ────────────────────────────────────

    /**
     * 「第二天」说的是<b>日期</b>，不是"第 2 行"。
     * <p>
     * 放开量词就会把「第二天早上提醒我吃药」听成指代 —— 而后半句正是要排提醒，
     * 一旦被当成分行指代，这句提醒就会被挂到别的药上。
     */
    @Test
    void 第二天早上提醒我吃药_不是分行指代() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("第二天早上提醒我吃药", 4));
    }

    @Test
    void 第二次吃_不是分行指代() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("这个药第二次吃要注意什么", 4));
    }

    /**
     * 「药三天就吃完了」说的是疗程。
     * <p>
     * 没有那个否定环视，「药三」会被当成第 3 行 —— 老人明明在问"还能吃几天"，
     * 系统却以为他在指屏幕上第 3 行。
     */
    @Test
    void 药三天就吃完了_不是第3行() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("这盒药三天就吃完了", 4));
    }

    @Test
    void 药1天吃几次_不是第1行() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("这个药1天吃几次", 4));
    }

    /**
     * 「最后一顿」说的是这一件事的收尾，不是屏幕上最下面那一行。
     * <p>
     * 不挡这一手，老人说「最后一顿药吃完就不吃了」会被听成
     * 「把最下面那行那盒药停掉」——而这两件事根本不是同一盒药的事。
     */
    @Test
    void 最后一顿药吃完就不吃了_不是最下面那行() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("最后一顿药吃完就不吃了", 4));
    }

    @Test
    void 最后一片吃完就买_不是最下面那行() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("最后一片吃完就买", 3));
    }

    // ── 护栏：越界与空话 ────────────────────────────────────────────────────

    /**
     * 越界一律当没说过。
     * <p>
     * 屏幕上只有 3 行时，「第四个」多半是他数错了。这时候不能自作主张取最后一行：
     * 他嘴里的第 4 个和他心里的第 4 个不是同一件事，而猜错的代价是停掉一盒真在吃的药。
     * 交回去追问一句，他还有机会说清。
     */
    @Test
    void 第四个但屏上只有三行_不猜() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("第四个不要了", 3));
    }

    @Test
    void 一个序号都没有_空() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("这盒药我不想吃了", 4));
    }

    @Test
    void 空话与null_空() {
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve(null, 4));
        assertEquals(Optional.empty(), ScreenOrdinalResolver.resolve("   ", 4));
    }
}
