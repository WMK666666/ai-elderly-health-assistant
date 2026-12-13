package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「要吃几天」这件半成品的单元测试。
 *
 * <p>重点在两处：<b>只说一次的事不该问疗程</b>（那句「1 小时后提醒我吃药」没有疗程可问），
 * 以及<b>老人答不出时流程必须能收尾</b>——收不了尾的追问比不问更糟，
 * 因为它会把一件本可以排上的提醒整个丢掉，而老人以为已经排上了。
 */
class ReminderDraftTest {

    private final ReminderDraft draft = new ReminderDraft();

    @Test
    void toolName_与工具注册名一致() {
        assertEquals("create_reminder", draft.toolName(),
                "草稿与工具名错开一个字符，追问就永远走不到");
    }

    // ── 缺项判据 ────────────────────────────────────────────────────────────

    @Test
    void 只说一次的事_不问疗程() {
        assertTrue(draft.missing(Map.of("repeat", "none")).isEmpty());
        assertTrue(draft.missing(Map.of()).isEmpty(), "没传 repeat 就是一次性的");
    }

    @Test
    void 每天重复且没说天数_要问疗程() {
        assertEquals(List.of(ReminderDraft.DURATION_SLOT), draft.missing(Map.of("repeat", "daily")));
    }

    @Test
    void 每天重复且说了天数_不再问() {
        assertTrue(draft.missing(Map.of("repeat", "daily", "durationDays", 7)).isEmpty());
    }

    @Test
    void 模型把每天填成中文也认() {
        // schema 约定的是 daily，模型偶尔会把老人的原话填进这个字段
        assertEquals(List.of(ReminderDraft.DURATION_SLOT), draft.missing(Map.of("repeat", "每天")));
    }

    // ── 补答合并 ────────────────────────────────────────────────────────────

    @Test
    void 老人答一个星期_记成七天() {
        Map<String, Object> merged = draft.merge(Map.of("repeat", "daily"), "一个星期");
        assertEquals(7, merged.get("durationDays"));
        assertTrue(draft.missing(merged).isEmpty());
    }

    /**
     * 复合中文数字的护栏：{@code DrugBoxSlotParser} 的疗程正则原先只吃单个汉字，
     * 「吃十五天」会被解成 10 天（「十」命中、后面那个「五」被丢掉）——
     * 老人拿到的是个静默错的疗程，少响五天而没有任何地方报错。
     */
    @Test
    void 老人答十五天_记成十五天() {
        assertEquals(15, draft.merge(Map.of("repeat", "daily"), "十五天").get("durationDays"));
        assertEquals(20, draft.merge(Map.of("repeat", "daily"), "二十天").get("durationDays"));
    }

    /**
     * 最要紧的一条：老人答「一直吃」时<b>不能再追问</b>。
     * <p>
     * 追问只是为了收窄疗程，收不到就回到「每天」这个词的字面意思——不设结束日。
     * 若这里继续追问，他会答第二遍「就是一直吃啊」，然后第三遍、然后整件事被丢掉：
     * 一句「以后每天提醒我吃药」的合理需求，被系统自己的追问流程耗没了。
     */
    @Test
    void 老人答一直吃_不再追问且不编天数() {
        Map<String, Object> merged = draft.merge(Map.of("repeat", "daily"), "一直吃");

        assertTrue(draft.missing(merged).isEmpty(), "答不出来必须能收尾");
        assertFalse(merged.containsKey("durationDays"),
                "不编天数：留空在工具侧就等于「不设结束日」，编一个数就是替医生定疗程");
    }

    @Test
    void 老人答不知道_同样能收尾() {
        Map<String, Object> merged = draft.merge(Map.of("repeat", "daily"), "不知道，医生没说");

        assertTrue(draft.missing(merged).isEmpty());
        assertFalse(merged.containsKey("durationDays"));
    }

    @Test
    void 先答不知道又改口说七天_以七天为准() {
        Map<String, Object> first = draft.merge(Map.of("repeat", "daily"), "说不清");
        Map<String, Object> second = draft.merge(first, "七天");

        assertEquals(7, second.get("durationDays"), "改口以后者为准");
        assertTrue(draft.missing(second).isEmpty());
    }

    @Test
    void 合并不清掉已有字段() {
        Map<String, Object> merged = draft.merge(
                Map.of("repeat", "daily", "content", "吃药", "drugName", "降压药"), "七天");

        assertEquals("吃药", merged.get("content"));
        assertEquals("降压药", merged.get("drugName"));
    }

    // ── 「这句像不像在补答」 ────────────────────────────────────────────────

    @Test
    void 三种有效回答都算补答() {
        assertTrue(draft.looksLikeAnswer("七天"));
        assertTrue(draft.looksLikeAnswer("一直吃"));
        assertTrue(draft.looksLikeAnswer("医生没说"));
    }

    /**
     * 答非所问不能当补答——半成品会被丢掉，他按新指令走。
     * <p>
     * 追问不能用来劫持老人真正的需求：他随口说一句「我今天心情不好」，
     * 系统不该把它当成疗程答案，更不该接着问下一轮。
     */
    @Test
    void 答非所问不算补答() {
        assertFalse(draft.looksLikeAnswer("我今天心情不好"));
        assertFalse(draft.looksLikeAnswer(""));
    }

    // ── 追问话术 ────────────────────────────────────────────────────────────

    @Test
    void 追问话术带上药名并给出出路() {
        String question = draft.questionFor(ReminderDraft.DURATION_SLOT, Map.of("drugName", "降压药"));

        assertTrue(question.contains("降压药"), "用上已经知道的信息，老人才知道系统记住了上一句，实际: " + question);
        assertTrue(question.contains("一直吃"),
                "得把出路说给老人听：他答不出天数时才有话可说，而不是沉默着被当成答非所问，实际: " + question);
    }

    @Test
    void 没药名时话术不出现空标签() {
        String question = draft.questionFor(ReminderDraft.DURATION_SLOT, Map.of());
        assertTrue(question.startsWith("这个药"), "实际: " + question);
    }
}
