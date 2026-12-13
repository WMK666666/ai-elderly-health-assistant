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
 * 「屏幕上那几行，您说的是哪一条」这件半成品的单元测试（2026-09-24 少爷重定销账口径）。
 *
 * <p><b>为什么问的事变了</b>：销账的候选从「这药今天还剩哪几顿」（问数据库）换成了
 * 「屏幕上那个窗里摆着的几行」（问屏幕，见 {@code AiToolServiceImpl#recordableDoseRows}）。
 * 于是要问老人的也从「哪一顿」变成「<b>哪一条，还是全都吃了</b>」——
 * 他正看着屏幕，答法自然会是「第一个」「阿司匹林那一条」，或者干脆「全都吃了」。
 *
 * <p>要守住四条：
 * <ol>
 *   <li><b>没有候选就不许多问一句</b> —— 编排器只在屏幕上摆着不止一条时才塞候选，
 *       没塞就等于这件事不存在，多问一句都是打搅；</li>
 *   <li><b>问句必须把候选念出来，并且明确给出「全都吃了」这条路</b> ——
 *       他不认字、也未必记得屏幕上摆着什么；</li>
 *   <li><b>拿不准就一条都不写</b> —— 药名命中两条时绝不能替他挑，销错一条比漏记一条更难发现；</li>
 *   <li><b>答不上来要能收尾，且收场话必须有明确否定</b> —— 让他以为记上了，比明说没记更糟。</li>
 * </ol>
 */
class TookMedicineSlotDraftTest {

    private final TookMedicineSlotDraft draft = new TookMedicineSlotDraft();

    /** 屏幕上传上来的一行：念给他听的那句话 + 记录 id（用药行给 planId、提醒行给 reminderId） */
    private static Map<String, Object> row(String label, Long planId, Long reminderId,
                                           String drugName, String timeSlot) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("label", label);
        if (planId != null) {
            r.put("planId", planId);
        }
        if (reminderId != null) {
            r.put("reminderId", reminderId);
        }
        if (drugName != null) {
            r.put("drugName", drugName);
        }
        if (timeSlot != null) {
            r.put("timeSlot", timeSlot);
        }
        return r;
    }

    /** 一条用药行（有 planId、有药名与时段） */
    private static Map<String, Object> planRow(long id, String drugName, String timeSlot, String label) {
        return row(label, id, null, drugName, timeSlot);
    }

    /** 一条语音提醒行（只有 reminderId 与内容） */
    private static Map<String, Object> reminderRow(long id, String content) {
        return row(content, null, id, null, null);
    }

    private static Map<String, Object> argsWithRows(List<Map<String, Object>> rows) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put(TookMedicineSlotDraft.DOSE_ROWS, rows);
        return a;
    }

    @Test
    void toolName_与工具注册名一致() {
        assertEquals("mark_dose_taken", draft.toolName(),
                "草稿与工具名错开一个字符，追问就永远走不到");
    }

    // ── 缺项判据：只有「候选存在」才问 ────────────────────────────────────────

    @Test
    void 没有候选_不问() {
        // 编排器只在「屏幕上不止一条能销」时才塞候选。没塞 = 不存在这个歧义，
        // 这一句要与其它任何一次销账完全一样，多问一句都是打搅
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("drugName", "阿司匹林肠溶片");
        assertTrue(draft.missing(a).isEmpty());
        assertNull(draft.nextSlot(a, List.of()));
    }

    @Test
    void 有候选但还没选中_要问() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        assertEquals(1, draft.missing(a).size());
        assertTrue(draft.nextSlot(a, List.of()) != null);
    }

    @Test
    void 已经选中了一条_不再问() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）")));
        a.put(TookMedicineSlotDraft.PLAN_IDS, List.of(5L));

        assertTrue(draft.missing(a).isEmpty(), "已经钉住是哪一条了，不该还挂在追问上");
    }

    // ── 补答合并 ────────────────────────────────────────────────────────────

    @Test
    void 老人答全都吃了_候选里每一条都记上() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                reminderRow(9, "吃降压药")));

        Map<String, Object> merged = draft.merge(a, "这两个我都吃了");

        assertEquals(List.of(5L), merged.get(TookMedicineSlotDraft.PLAN_IDS));
        assertEquals(List.of(9L), merged.get(TookMedicineSlotDraft.REMINDER_IDS),
                "用药行与提醒行要各归各的键：工具侧按这两个键分别落库");
        assertTrue(draft.missing(merged).isEmpty(), "填上之后就该往下走");
    }

    @Test
    void 老人答第一个_记的是第一条() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        Map<String, Object> merged = draft.merge(a, "第一个吃了");

        assertEquals(List.of(5L), merged.get(TookMedicineSlotDraft.PLAN_IDS));
    }

    @Test
    void 老人答药名_记的是那一条() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "硝苯地平片", "evening", "硝苯地平片（晚上）")));

        Map<String, Object> merged = draft.merge(a, "阿司匹林");

        assertEquals(List.of(5L), merged.get(TookMedicineSlotDraft.PLAN_IDS));
    }

    @Test
    void 老人答早上_记的是早上那一条() {
        // ⚠️ 不能拿排程口径（DrugBoxSlotParser#inferTimeSlots，把「晚上」归到睡前）来反查：
        // 老人说「早上」指的是屏幕上那一行叫「早上」的 —— 用排程口径会指到另一顿，销错账
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        Map<String, Object> merged = draft.merge(a, "早上那条");

        assertEquals(List.of(5L), merged.get(TookMedicineSlotDraft.PLAN_IDS));
    }

    @Test
    void 药名命中了不止一条_一条都不写() {
        // 同一种药一天两顿，他答「阿司匹林」对两行都成立 —— 绝不能替他挑一行。
        // 不写他会再被问一次（或答两次后体面收场），总好过拿一个猜的 id 去销账
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        Map<String, Object> merged = draft.merge(a, "阿司匹林");

        assertFalse(merged.containsKey(TookMedicineSlotDraft.PLAN_IDS),
                "命中两条时绝不许写 id，那会销错一顿药");
        assertFalse(draft.missing(merged).isEmpty(), "还挂在追问上，让他再答一次");
    }

    @Test
    void 他答的那一条本来就不在候选里_不写() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        Map<String, Object> merged = draft.merge(a, "中午吃的");

        assertFalse(merged.containsKey(TookMedicineSlotDraft.PLAN_IDS));
    }

    // ── 「像不像在答」与「答的是不是刚问那项」 ───────────────────────────────

    @Test
    void 说序号药名时段全都_都算在答_说别的闲事不算() {
        assertTrue(draft.looksLikeAnswer("第一个"));
        assertTrue(draft.looksLikeAnswer("早上那条"));
        assertTrue(draft.looksLikeAnswer("全都吃了"));
        assertFalse(draft.looksLikeAnswer("我今天心情不好"),
                "答非所问时半成品要能让路，不能把老人真正的需求吞掉");
    }

    @Test
    void 答不知道_算在答_不能当成没听清() {
        // 「不知道」是他答了但定不下来。若当成没听清，系统会把同一句原样再念一遍，
        // 而他仍然不知道 —— 这一趟追问就钉死在这里了。该体面收场
        assertTrue(draft.looksLikeAnswer("不知道"));
        assertTrue(draft.answersSlot(draft.missing(argsWithRows(
                List.of(planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）")))).get(0), "不知道"));
    }

    // ── 问法 ────────────────────────────────────────────────────────────────

    @Test
    void 问句要念出候选_并给出全都吃了这条路() {
        Map<String, Object> a = argsWithRows(List.of(
                planRow(5, "阿司匹林肠溶片", "morning", "阿司匹林肠溶片（早上）"),
                planRow(6, "阿司匹林肠溶片", "evening", "阿司匹林肠溶片（晚上）")));

        String question = draft.questionFor(draft.missing(a).get(0), a);

        assertTrue(question.contains("阿司匹林肠溶片（早上）") && question.contains("阿司匹林肠溶片（晚上）"),
                "必须把候选念出来，否则等于让他猜系统心里有哪几条。实际: " + question);
        assertTrue(question.contains("全都吃了"),
                "「全都吃了」是他最容易说出口的答法，这一问必须把它摆明。实际: " + question);
        assertFalse(question.contains("请老人"),
                "面向老人的话术不许出现第三人称。实际: " + question);
    }

    @Test
    void 收场话必须有明确否定并给出路() {
        String giveUp = draft.giveUpMessage();
        assertTrue(giveUp.contains("没敢") || giveUp.contains("没记") || giveUp.contains("先不"),
                "必须让他知道这几条没记上。实际: " + giveUp);
        assertTrue(giveUp.contains("第一个吃了") || giveUp.contains("全都吃了"),
                "要给一条最好走的出路（照屏幕念的短句），比让他重说整件事容易。实际: " + giveUp);
    }

    @Test
    void 最多问两轮() {
        // 定不下来本来就不该硬记：销错一条药的账，比漏记一条更糟
        assertEquals(2, draft.maxRounds());
    }

    @Test
    void 候选键不是列表_照样问但不崩() {
        // 键在 = 编排器已经声明「屏幕上有歧义」，所以仍然要问；
        // 值不是 List 只是念不出候选，退成一句笼统的问法，绝不能抛异常把整件事弄丢
        Map<String, Object> a = new LinkedHashMap<>();
        a.put(TookMedicineSlotDraft.DOSE_ROWS, "morning");

        assertEquals(1, draft.missing(a).size());
        assertEquals("您说的是哪一条呀？", draft.questionFor(draft.missing(a).get(0), a),
                "没有可念的候选时退回一句话，不能拼出半截句子");
    }

    @Test
    void 候选里的空元素被跳过() {
        // label 缺失时退成「这一条」，别把 null 拼进话术里念给他听
        Map<String, Object> noLabel = new LinkedHashMap<>();
        noLabel.put("planId", 5L);
        Map<String, Object> a = argsWithRows(List.of(noLabel));

        String question = draft.questionFor(draft.missing(a).get(0), a);

        assertFalse(question.contains("null"), "拼串遇空值会渲染出 null。实际: " + question);
    }
}
