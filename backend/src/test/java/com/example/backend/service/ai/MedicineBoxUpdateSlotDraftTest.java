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
 * 「改药箱」这件半成品的单元测试（#2，2026-09-22）。
 *
 * <p>要守住三条：
 * <ol>
 *   <li><b>药名不许丢</b> —— 老人说「帮我修改药箱里的小柴胡颗粒」，下一句他答的是
 *       「一天吃一次」，系统再问一遍药名就等于他前面那句白说了。这条是这次修复的本体；</li>
 *   <li><b>「改哪一项」要问得出、也要能收下来</b> —— 问法里必须念出药名；
 *       他答上来的那一项要能归位（含「两片」这种两可说法）；</li>
 *   <li><b>问不到就体面收场</b> —— 一项都没说要改时绝不能往下办：
 *       带着没有 SET 的请求去更新，就是"报了成功其实没改"，而他以为改好了。</li>
 * </ol>
 */
class MedicineBoxUpdateSlotDraftTest {

    private final MedicineBoxUpdateSlotDraft draft = new MedicineBoxUpdateSlotDraft();

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    @Test
    void toolName_与工具注册名一致() {
        assertEquals(MedicineBoxDraft.UPDATE_TOOL_NAME, draft.toolName(),
                "草稿与工具名错开一个字符，追问就永远走不到（改写工具时最容易漏的一步）");
    }

    // ── 缺项判据 ────────────────────────────────────────────────────────────

    @Test
    void 只有药名_还要问改哪一项() {
        // 这就是 #2 的现场：老人说「帮我修改药箱里的小柴胡颗粒」，
        // 药名有了、可还没说要改什么 —— 该问的是「您想改哪一项」
        Map<String, Object> a = args("drugName", "小柴胡颗粒");
        assertEquals(List.of(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE), draft.missing(a));
        assertEquals(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, draft.nextSlot(a, List.of()));
    }

    @Test
    void 什么都没说_先问药名() {
        // 顺序有意义：药盒在他手上，药名是他此刻最容易答的；「要改哪一项」往往得想一想
        Map<String, Object> a = Map.of();
        assertEquals(List.of("drugName", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE), draft.missing(a));
        assertEquals("drugName", draft.nextSlot(a, List.of()));
    }

    @Test
    void 说了要改什么_就不再问() {
        assertTrue(draft.missing(args("drugName", "小柴胡颗粒", "frequency", "每日一次")).isEmpty());
        assertTrue(draft.missing(args("drugName", "小柴胡颗粒", "dosage", "2片")).isEmpty());
        assertTrue(draft.missing(args("drugName", "小柴胡颗粒", "expiryDate", "2027-03-31")).isEmpty());
        assertTrue(draft.missing(args("drugName", "小柴胡颗粒", "totalQuantity", "30")).isEmpty());
    }

    @Test
    void 空串与null一个待遇() {
        // 模型把参数填成空串是常事；两边分开判就会漏一边，
        // 表现为"明明没说要改什么，却不问、直接去更新"
        assertFalse(draft.missing(args("drugName", "小柴胡颗粒", "dosage", "")).isEmpty());
    }

    @Test
    void 两项都缺就办不成_药名与改哪一项都算挡路() {
        assertEquals(List.of("drugName", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE), draft.blocking(Map.of()));
        assertEquals(List.of(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE),
                draft.blocking(args("drugName", "小柴胡颗粒")));
        assertTrue(draft.blocking(args("drugName", "小柴胡颗粒", "dosage", "2片")).isEmpty());
    }

    // ── 补答合并（药名不许丢）────────────────────────────────────────────

    @Test
    void 药名跟着半成品留着_下一句只补要改的那项() {
        Map<String, Object> merged = draft.merge(args("drugName", "小柴胡颗粒"),
                "一天吃一次", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE);

        assertEquals("小柴胡颗粒", merged.get("drugName"),
                "他没提的字段不许被清掉 —— 药名丢了就又要问一遍，而他刚说过");
        // 归一成前端下拉框的词形（「一天吃一次」→「每日一次」），否则药箱里会显示成一句
        // 下拉框里从来没有的写法，前端也推荐不出时段
        assertEquals("每日一次", merged.get("frequency"));
        assertTrue(draft.missing(merged).isEmpty(), "补齐了就该往下走，不能还挂在追问上");
    }

    @Test
    void 答两片_归位到用量而不是同时填总量() {
        // 「两片」既像"一次吃多少"也像"一共多少"。问的是"改哪一项"（既不是用量也不是总量），
        // 若不替他定一项，两边都会被丢掉 —— 他会听见系统说"没听清"，然后重新问一句他刚答过的话。
        // 改药箱这个场景里，两可时按**用量**归位（要改总数的人一定会带「一共/买了」）
        Map<String, Object> merged = draft.merge(args("drugName", "小柴胡颗粒"),
                "两片", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE);

        assertEquals("2片", merged.get("dosage"));
        assertNull(merged.get("totalQuantity"),
                "不能顺手填总量：那会留下一个老人没说的总数，缺药预警照它算「还能吃几天」");
        assertTrue(draft.missing(merged).isEmpty());
    }

    @Test
    void 答一共三十片_不受用量归位影响_照样记总量() {
        Map<String, Object> merged = draft.merge(args("drugName", "小柴胡颗粒"),
                "一共30片", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE);

        assertEquals(30, merged.get("totalQuantity"));
        assertEquals("片", merged.get("totalQuantityUnit"));
        assertNull(merged.get("dosage"), "带「一共」的说法是用量/总量里的后者，不该被当成一次吃多少");
    }

    @Test
    void 答有效期_记到有效期而不是凭空多出一个疗程() {
        // 「明年三月」里的「三月」曾经被读成 90 天疗程：他答的是有效期，
        // 确认话术却念「先吃 90 天」，点「好」之后还真写进药盒
        Map<String, Object> merged = draft.merge(args("drugName", "小柴胡颗粒"),
                "明年三月", MedicineBoxDraft.SLOT_WHAT_TO_CHANGE);

        assertTrue(merged.get("expiryDate") != null, "有效期要记上，实际: " + merged);
        assertNull(merged.get("durationDays"), "绝对年月不是疗程，实际: " + merged);
        assertTrue(draft.missing(merged).isEmpty());
    }

    @Test
    void 答不知道_算在答_并进收场而不是当成没听清() {
        assertTrue(draft.looksLikeAnswer("不知道"));
        assertTrue(draft.answersSlot(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, "不知道"));
    }

    // ── 「像不像在答」「答的是不是刚问那项」─────────────────────────────────

    @Test
    void 说闲事不算在答_半成品要让路() {
        // 追问不能被用来劫持老人真正的需求：他说心情不好时，
        // 系统不该把它当成「要改什么」的答案，更不该继续追着问
        assertFalse(draft.looksLikeAnswer("我今天心情不好"));
        assertFalse(draft.looksLikeAnswer("今天天气不错"));
    }

    @Test
    void 答的是别的事_不算答上改哪一项() {
        // 问「您想改哪一项」时他答了一句药名（「小柴胡颗粒」）——
        // 那不是内容，是同一件事又说了一遍，不能算答上，否则会带着空字段往下走
        assertFalse(draft.answersSlot(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, "小柴胡颗粒"));
        assertTrue(draft.answersSlot(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, "一天吃一次"));
        assertTrue(draft.answersSlot(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, "一次两片"));
    }

    @Test
    void 问的是药名时_抽得出名字才算答上() {
        assertTrue(draft.answersSlot("drugName", "小柴胡颗粒"));
        assertFalse(draft.answersSlot("drugName", "一天吃一次"));
    }

    // ── 问法与收场 ──────────────────────────────────────────────────────────

    @Test
    void 问改哪一项_要念出药名() {
        String question = draft.questionFor(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE,
                args("drugName", "小柴胡颗粒"));

        assertTrue(question.contains("小柴胡颗粒"),
                "念出药名他才知道系统把上一句记住了，不必重说一下。实际: " + question);
        assertTrue(question.contains("一天吃两次") && question.contains("有效期"),
                "举例要覆盖他现在能改的几项，只举一项等于把他往那个方向带。实际: " + question);
        assertFalse(question.contains("请老人"), "面向老人的话术不许出现第三人称。实际: " + question);
        assertFalse(question.contains("「「"), "药名外面不许套两层引号。实际: " + question);
    }

    @Test
    void 问哪一盒_说法要顺着他的上一句() {
        String question = draft.questionFor("drugName", Map.of());
        assertTrue(question.contains("哪一盒"),
                "他说的是「帮我改一下」，回他一句「这药叫什么名字」会让他以为上一句没听懂。实际: " + question);
    }

    @Test
    void 药名还没问出来时_问改哪一项也不能拼出空引号() {
        String question = draft.questionFor(MedicineBoxDraft.SLOT_WHAT_TO_CHANGE, Map.of());
        assertFalse(question.contains("「」"), "没药名时用占位说法，别拼出空引号。实际: " + question);
        assertFalse(question.contains("null"), "实际: " + question);
    }

    @Test
    void 收场话必须有明确否定并给出路() {
        String giveUp = draft.giveUpMessage();
        assertTrue(giveUp.contains("不改了") || giveUp.contains("没改") || giveUp.contains("先不"),
                "必须让他知道这次没改。实际: " + giveUp);
        assertTrue(giveUp.contains("一天吃两次"),
                "要给一条最好走的出路（照着说一句就行的短句）。实际: " + giveUp);
    }

    @Test
    void 最多问两轮() {
        // 这件工具最多也只有两问（哪一盒、改哪一项），轮次上限本来轮不到起作用；
        // 写死它只是为了别继承加药那边的五轮额度
        assertEquals(2, draft.maxRounds());
    }
}
