package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「帮我安排今天的吃药提醒」这件半成品的单元测试（#3，2026-09-22）。
 *
 * <p>要守住四条：
 * <ol>
 *   <li><b>先问排法，不许替老人选</b>——这是他这次提的第一件事：AI 不能替他安排药品；</li>
 *   <li><b>答「照药盒」就到此为止</b>，不要再多问四句（多数人就这么答，多问就是打搅）；</li>
 *   <li><b>答「我自己说」要一顿一顿问全</b>，且每一顿都能答「不吃」——否则吃两顿的老人
 *       永远在「中午吃什么」这一句上打转；</li>
 *   <li><b>排法没定就绝不往下办</b>（blocking），其余缺项允许空着收场。</li>
 * </ol>
 */
class MedicationPlanDraftTest {

    private final MedicationPlanDraft draft = new MedicationPlanDraft();

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    @Test
    void toolName_与工具注册名一致() {
        assertEquals("create_medication_plan", draft.toolName(),
                "草稿与工具名错开一个字符，追问就永远走不到");
    }

    // ── 缺什么 ──────────────────────────────────────────────────────────────

    @Test
    void 排法没定_只问排法这一句() {
        assertEquals(List.of(MedicationPlanDraft.SLOT_MODE), draft.missing(Map.of()));
        assertEquals("scheduleMode", draft.nextSlot(Map.of(), List.of()),
                "排法没定之前不该冒出第二个问题——他会以为系统在盘问他");
    }

    @Test
    void 说照药盒_不再追问() {
        assertTrue(draft.missing(args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_BY_BOX))
                .isEmpty(), "多数人会说「照药盒上的就行」，一句话就该办完");
    }

    @Test
    void 说自己说_四顿都要问() {
        assertEquals(MedicationPlanDraft.SLOTS,
                draft.missing(args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM)));
    }

    @Test
    void 答了一顿_剩下的接着问_答过的不再问() {
        Map<String, Object> a = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM,
                DrugBoxSlotParser.MORNING, "阿司匹林肠溶片");
        assertEquals(List.of("noon", "evening", "before_bed"), draft.missing(a));
        assertEquals("noon", draft.nextSlot(a, List.of("scheduleMode", "morning")));
    }

    @Test
    void 四顿都答完_没得可问了() {
        Map<String, Object> a = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM,
                DrugBoxSlotParser.MORNING, "阿司匹林肠溶片",
                DrugBoxSlotParser.NOON, MedicationPlanDraft.NO_DRUG,
                DrugBoxSlotParser.EVENING, "氨氯地平",
                DrugBoxSlotParser.BEFORE_BED, MedicationPlanDraft.NO_DRUG);
        assertTrue(draft.missing(a).isEmpty());
        assertNull(draft.nextSlot(a, List.of()));
    }

    @Test
    void 只有排法是不办不成的_其余项缺了可以空着收场() {
        Map<String, Object> onlyMode = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM,
                DrugBoxSlotParser.MORNING, "阿司匹林肠溶片");
        assertTrue(draft.blocking(onlyMode).isEmpty(),
                "三顿没答上来不该把已经排上的那一顿一起扔掉");
        assertEquals(List.of(MedicationPlanDraft.SLOT_MODE), draft.blocking(Map.of()),
                "排法没定就真的办不成——它决定的是谁来做主");
    }

    // ── 排法的识别 ──────────────────────────────────────────────────────────

    @Test
    void 照药盒的各种说法都认() {
        assertEquals(MedicationPlanDraft.MODE_BY_BOX, MedicationPlanDraft.modeChoice("照药盒上写的排"));
        assertEquals(MedicationPlanDraft.MODE_BY_BOX, MedicationPlanDraft.modeChoice("你按药盒来"));
        assertEquals(MedicationPlanDraft.MODE_BY_BOX, MedicationPlanDraft.modeChoice("都行"));
        assertEquals(MedicationPlanDraft.MODE_BY_BOX, MedicationPlanDraft.modeChoice("你看着办"));
    }

    @Test
    void 我自己说的各种说法都认() {
        assertEquals(MedicationPlanDraft.MODE_CUSTOM, MedicationPlanDraft.modeChoice("我自己说"));
        assertEquals(MedicationPlanDraft.MODE_CUSTOM, MedicationPlanDraft.modeChoice("我想自己安排"));
        assertEquals(MedicationPlanDraft.MODE_CUSTOM, MedicationPlanDraft.modeChoice("我来说"));
    }

    @Test
    void 两种都不是_不猜() {
        assertNull(MedicationPlanDraft.modeChoice("嗯……那个吧"),
                "听不出他要哪种排法时不能挑一个——挑错就是替他决定了吃药时间");
    }

    @Test
    void 一句话里两种都出现_以他自己说为准() {
        // 「别照药盒来，我自己说」——后半句才是他真正要的
        assertEquals(MedicationPlanDraft.MODE_CUSTOM,
                MedicationPlanDraft.modeChoice("别照药盒来，我自己说"));
    }

    // ── 补答合并 ────────────────────────────────────────────────────────────

    @Test
    void 答照药盒_只填排法() {
        Map<String, Object> merged = draft.merge(Map.of(), "照药盒上写的就行");
        assertEquals(MedicationPlanDraft.MODE_BY_BOX, merged.get(MedicationPlanDraft.SLOT_MODE));
        assertTrue(draft.missing(merged).isEmpty());
    }

    @Test
    void 问哪一顿_他只说药名_归到刚问的那一顿() {
        Map<String, Object> base = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM);
        Map<String, Object> merged = draft.merge(base, "阿司匹林肠溶片", DrugBoxSlotParser.MORNING);

        assertTrue(String.valueOf(merged.get(DrugBoxSlotParser.MORNING)).contains("阿司匹林"),
                "实际: " + merged);
        assertEquals(MedicationPlanDraft.MODE_CUSTOM, merged.get(MedicationPlanDraft.SLOT_MODE),
                "他没提的字段不能被冲掉");
    }

    @Test
    void 问中午_他说晚上吃什么_归到晚上那一顿() {
        // 老人不按顺序答是常态（「中午不吃，晚上吃氨氯地平」）。他不等你问就说了时段，
        // 那就按他说的归位，别硬塞进刚问的那一项
        Map<String, Object> base = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM);
        Map<String, Object> merged = draft.merge(base, "晚上吃氨氯地平", DrugBoxSlotParser.NOON);

        assertEquals("氨氯地平", merged.get(DrugBoxSlotParser.EVENING));
        assertNull(merged.get(DrugBoxSlotParser.NOON), "这一顿他还没答，不能记成空值假装问过了");
    }

    @Test
    void 答不吃_记成不吃而不是留空() {
        Map<String, Object> base = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM);
        Map<String, Object> merged = draft.merge(base, "中午不吃", DrugBoxSlotParser.NOON);

        assertEquals(MedicationPlanDraft.NO_DRUG, merged.get(DrugBoxSlotParser.NOON),
                "留空与「还没问过」长得一样，会被反复追问同一句");
        assertFalse(draft.missing(merged).contains(DrugBoxSlotParser.NOON),
                "「不吃」也是一次有效的回答");
    }

    @Test
    void 抽不到药名也不说不吃_什么都不写() {
        Map<String, Object> base = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM);
        Map<String, Object> merged = draft.merge(base, "嗯……那个", DrugBoxSlotParser.MORNING);

        assertNull(merged.get(DrugBoxSlotParser.MORNING), "不能记一个空值假装问过了");
        assertEquals(List.of("morning", "noon", "evening", "before_bed"), draft.missing(merged));
    }

    @Test
    void 排法没答_却直接报了早上吃什么_就算他自己说() {
        Map<String, Object> merged = draft.merge(Map.of(), "早上吃阿司匹林肠溶片");

        assertEquals(MedicationPlanDraft.MODE_CUSTOM, merged.get(MedicationPlanDraft.SLOT_MODE),
                "他正在做的事本身就是答案。反过来把他这句丢掉、回一句「先不排了」，"
                        + "才是真损失——他刚说的那一顿白说了");
        assertEquals("阿司匹林肠溶片", merged.get(DrugBoxSlotParser.MORNING));
        assertEquals(List.of("noon", "evening", "before_bed"), draft.missing(merged),
                "接着该问中午了，不能再把排法问一遍");
    }

    @Test
    void 只是随口提了一句药_不动排法() {
        // 没点时段的一提，既不是排法也不是「哪一顿吃什么」——若也当成表态，
        // 他会莫名其妙被问四顿
        Map<String, Object> merged = draft.merge(Map.of(), "阿司匹林肠溶片");
        assertNull(merged.get(MedicationPlanDraft.SLOT_MODE));
        assertEquals(List.of(MedicationPlanDraft.SLOT_MODE), draft.missing(merged));
    }

    // ── 「像不像在答」 ────────────────────────────────────────────────────────

    @Test
    void 答排法算在答() {
        assertTrue(draft.looksLikeAnswer("照药盒上写的"));
        assertTrue(draft.answersSlot(MedicationPlanDraft.SLOT_MODE, "我自己说"));
        assertFalse(draft.answersSlot(MedicationPlanDraft.SLOT_MODE, "今天天气不错"));
    }

    @Test
    void 说闲话不算在答() {
        assertFalse(draft.looksLikeAnswer("我今天心情不好"),
                "答非所问时半成品要能让路，不能把老人真正的需求吞掉");
    }

    @Test
    void 问某一顿时_报了别的时段加药名也算在答() {
        assertTrue(draft.answersSlot(DrugBoxSlotParser.NOON, "晚上吃氨氯地平"));
        assertTrue(draft.answersSlot(DrugBoxSlotParser.NOON, "中午不吃"));
    }

    // ── 问法 ────────────────────────────────────────────────────────────────

    @Test
    void 问排法_两个选项都要说全() {
        String q = draft.questionFor(MedicationPlanDraft.SLOT_MODE, Map.of());
        assertTrue(q.contains("照药盒"), "要说出第一种排法，实际: " + q);
        assertTrue(q.contains("自己"), "要说出第二种排法，实际: " + q);
        assertFalse(q.contains("请老人"), "面向老人的话术不许出现第三人称。实际: " + q);
    }

    @Test
    void 问某一顿_念回已经记下的几顿() {
        Map<String, Object> a = args(MedicationPlanDraft.SLOT_MODE, MedicationPlanDraft.MODE_CUSTOM,
                DrugBoxSlotParser.MORNING, "阿司匹林肠溶片");
        String q = draft.questionFor(DrugBoxSlotParser.NOON, a);

        assertTrue(q.contains("早上阿司匹林肠溶片"),
                "他听着就知道刚才说的没丢，不用重复说。实际: " + q);
        assertTrue(q.contains("中午"), "实际: " + q);
        assertTrue(q.contains("不吃"), "要告诉他「不吃」也能答，实际: " + q);
    }

    @Test
    void 睡前那一顿用老人认得的词() {
        String q = draft.questionFor(DrugBoxSlotParser.BEFORE_BED, Map.of());
        assertTrue(q.contains("睡前"), "实际: " + q);
    }

    @Test
    void 收场话必须有明确否定并给出路() {
        String giveUp = draft.giveUpMessage();
        assertTrue(giveUp.contains("不排"), "必须让他知道没排上，实际: " + giveUp);
        assertTrue(giveUp.contains("照药盒"), "要给一条最好走的出路，实际: " + giveUp);
    }

    @Test
    void 最多问五轮_排法加四顿正好() {
        assertEquals(5, draft.maxRounds(),
                "少一轮就有一顿永远问不到；多一轮的答案无处安放");
    }

    // ── 排到哪一天：今天 / 明天（#4，2026-09-22 少爷实测）────────────────────
    //
    // 实测原话：老人说「帮我安排明天的用药提醒」，系统回的是「今天」的吃药提醒。
    // 他把哪一天说得清清楚楚，系统按默认那天办了 —— 更坏的是他会以为明天排好了，
    // 而明天到点一声不响。
    //
    // 口径（少爷拍板）：只做今天与明天两步。「每天」「一周」这类反复发生的
    // 是另一件事（它落的是 elder_reminder 那条滚动线），先不做；
    // 但那几个词**必须被认出来并当面回绝**，绝不静默按今天办 —— 那正是要修的病。

    @Test
    void 哪天_说明天就是明天() {
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW,
                MedicationPlanDraft.planDateChoice("明天"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW,
                MedicationPlanDraft.planDateChoice("帮我安排明天的用药提醒"));
        // 老人日常的几种说法
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW,
                MedicationPlanDraft.planDateChoice("明儿早上"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW,
                MedicationPlanDraft.planDateChoice("tomorrow"));
    }

    @Test
    void 哪天_没说就是空_由调用方按今天算() {
        assertEquals("", MedicationPlanDraft.planDateChoice(""),
                "没说哪一天 → 默认今天，但这里必须返回空串，好跟「明说了办不了」区分开");
        assertEquals("", MedicationPlanDraft.planDateChoice(null));
        assertEquals("", MedicationPlanDraft.planDateChoice("帮我安排吃药提醒"));
        assertEquals("", MedicationPlanDraft.planDateChoice("照药盒上写的排"));
    }

    @Test
    void 哪天_说今天就是今天() {
        assertEquals(MedicationPlanDraft.PLAN_DATE_TODAY,
                MedicationPlanDraft.planDateChoice("今天"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_TODAY,
                MedicationPlanDraft.planDateChoice("today"));
    }

    @Test
    void 哪天_后天每天一周这些办不了_必须认出来不许当今天() {
        // 认不出来 = 空串 = 按今天办，那就是"他说明天系统排今天"那个毛病的翻版
        assertEquals(MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE,
                MedicationPlanDraft.planDateChoice("后天"), "后天比明天更远，不能悄悄按今天办");
        assertEquals(MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE,
                MedicationPlanDraft.planDateChoice("帮我安排后天的药"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE,
                MedicationPlanDraft.planDateChoice("每天提醒我吃"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE,
                MedicationPlanDraft.planDateChoice("帮我排一周的"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE,
                MedicationPlanDraft.planDateChoice("下周一"));
    }

    @Test
    void 哪天_一句话里两天都出现_以他最后说的那天为准() {
        // 「今天不用，明天开始」：他改了口，要的是后说的那天
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW,
                MedicationPlanDraft.planDateChoice("今天不用，明天开始"));
        assertEquals(MedicationPlanDraft.PLAN_DATE_TODAY,
                MedicationPlanDraft.planDateChoice("明天不用，就今天"));
    }

    @Test
    void 哪天_他提了就记进半成品() {
        Map<String, Object> m = draft.merge(Map.of(), "帮我安排明天的用药提醒");
        assertEquals(MedicationPlanDraft.PLAN_DATE_TOMORROW, m.get(MedicationPlanDraft.SLOT_PLAN_DATE));

        // 他没提就一个都不写：留空 = 今天，而写一个"今天"进去反而分不清
        // 「他明说的」与「默认的」，回话也念不准
        Map<String, Object> none = draft.merge(Map.of(), "照药盒上写的排");
        assertFalse(none.containsKey(MedicationPlanDraft.SLOT_PLAN_DATE));
    }

    @Test
    void 确认话术念的那一天_必须是他要的那一天() {
        Map<String, Object> tomorrow = args(MedicationPlanDraft.SLOT_MODE,
                MedicationPlanDraft.MODE_BY_BOX, MedicationPlanDraft.SLOT_PLAN_DATE,
                MedicationPlanDraft.PLAN_DATE_TOMORROW);
        String q = MedicationPlanDraft.confirmQuestion(tomorrow);
        assertTrue(q.contains("明天"), "他说明天、系统念今天，他很可能顺着点「好」。实际: " + q);
        assertFalse(q.contains("今天"), "实际: " + q);

        Map<String, Object> today = args(MedicationPlanDraft.SLOT_MODE,
                MedicationPlanDraft.MODE_BY_BOX);
        assertTrue(MedicationPlanDraft.confirmQuestion(today).contains("今天"));
    }

    @Test
    void 追问排法时_也说他要的那一天() {
        Map<String, Object> tomorrow = args(MedicationPlanDraft.SLOT_PLAN_DATE,
                MedicationPlanDraft.PLAN_DATE_TOMORROW);
        String q = draft.questionFor(MedicationPlanDraft.SLOT_MODE, tomorrow);
        assertTrue(q.contains("明天"), "他刚说明天，回头问「今天的」，他会以为那句话被听丢了。实际: " + q);
    }

    @Test
    void 办不了的那天_要把那两个能办的说出来() {
        String msg = MedicationPlanDraft.outOfRangeMessage();
        assertTrue(msg.contains("今天"), "实际: " + msg);
        assertTrue(msg.contains("明天"), "实际: " + msg);
    }

    @Test
    void 收场话不点哪一天_因为这一刻拿不到那一天() {
        // 说错一天比不说更糟：他会以为系统排了另一天
        String giveUp = draft.giveUpMessage();
        assertFalse(giveUp.contains("今天的"), "实际: " + giveUp);
        assertFalse(giveUp.contains("明天的"), "实际: " + giveUp);
    }
}
