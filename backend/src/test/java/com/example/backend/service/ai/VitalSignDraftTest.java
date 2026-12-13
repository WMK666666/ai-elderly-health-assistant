package com.example.backend.service.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「帮我记一下血压」那件半成品的追问行为。
 *
 * <p>核心要验的是这两句能接上：系统问「高压是多少？」→ 他答「一百五」→ 高压真的落到 150。
 * 只要这一步接不上，整个"帮他记"就是一句空话（模型链路不带对话历史，
 * 没有半成品，他那句「一百五」会被当成一句全新的话）。
 */
class VitalSignDraftTest {

    private VitalSignDraft draft;

    @BeforeEach
    void setUp() {
        draft = new VitalSignDraft();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                map.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        return map;
    }

    @Test
    void 服务的是记录体征那个工具() {
        assertEquals("record_vital_sign", draft.toolName());
    }

    @Test
    void 缺什么按先类型后数值的顺序问() {
        assertEquals(List.of(VitalSignDraft.SLOT_SIGN_TYPE), draft.missing(args()),
                "连血压还是血糖都没说 → 先问这个");
        assertEquals(List.of(VitalSignDraft.SLOT_SYSTOLIC, VitalSignDraft.SLOT_DIASTOLIC),
                draft.missing(args("signType", "blood_pressure")));
        assertEquals(List.of(VitalSignDraft.SLOT_DIASTOLIC),
                draft.missing(args("signType", "blood_pressure", "systolic", 150)),
                "高压有了就只差低压");
        assertEquals(List.of(), draft.missing(args("signType", "blood_pressure",
                "systolic", 150, "diastolic", 95)), "齐了就一个都不缺");
        assertEquals(List.of(VitalSignDraft.SLOT_GLUCOSE),
                draft.missing(args("signType", "blood_sugar")));
    }

    @Test
    void 问法() {
        assertEquals("您测的是血压还是血糖呀？",
                draft.questionFor(VitalSignDraft.SLOT_SIGN_TYPE, args()));
        assertEquals("高压是多少？", draft.questionFor(VitalSignDraft.SLOT_SYSTOLIC, args()));
        assertEquals("低压是多少？", draft.questionFor(VitalSignDraft.SLOT_DIASTOLIC, args()));
        assertEquals("血糖是多少？", draft.questionFor(VitalSignDraft.SLOT_GLUCOSE, args()));
    }

    @Test
    @DisplayName("问高压时答「一百五」→ 高压落到 150")
    void 裸数按刚问的那一项归位() {
        Map<String, Object> merged =
                draft.merge(args("signType", "blood_pressure"), "一百五", VitalSignDraft.SLOT_SYSTOLIC);

        assertEquals(150, merged.get("systolic"), "实际: " + merged);
        assertNull(merged.get("diastolic"), "没问低压就不许填低压");
        // 一下子就齐了（还差低压），所以下一句该接着问低压
        assertEquals(List.of(VitalSignDraft.SLOT_DIASTOLIC), draft.missing(merged));
    }

    @Test
    @DisplayName("⚠️ 线上原话「150。」：ASR 加了个句号，照样得归到高压上")
    void 补答带标点也接得住() {
        assertEquals(150, draft.merge(args("signType", "blood_pressure"),
                "150。", VitalSignDraft.SLOT_SYSTOLIC).get("systolic"),
                "带句号的数字没归位 = 老人答对了系统却说没听清");
        assertEquals(95, draft.merge(args("signType", "blood_pressure"),
                "九十五，", VitalSignDraft.SLOT_DIASTOLIC).get("diastolic"));
        assertTrue(draft.answersSlot(VitalSignDraft.SLOT_SYSTOLIC, "150。"),
                "「150。」必须算答了高压，否则追问环节会把他挡在外面");
    }

    @Test
    void 接着答低压就齐了() {
        Map<String, Object> after = draft.merge(
                args("signType", "blood_pressure", "systolic", 150), "九十五",
                VitalSignDraft.SLOT_DIASTOLIC);

        assertEquals(150, after.get("systolic"));
        assertEquals(95, after.get("diastolic"));
        assertEquals(List.of(), draft.missing(after), "两个数都有了 → 可以落库了");
    }

    @Test
    void 一句话把两个数都说了也读得出来() {
        Map<String, Object> after = draft.merge(args("signType", "blood_pressure"), "150/95",
                VitalSignDraft.SLOT_SYSTOLIC);

        assertEquals(150, after.get("systolic"));
        assertEquals(95, after.get("diastolic"));
        assertEquals(List.of(), draft.missing(after));
    }

    @Test
    void 血糖记小数() {
        Map<String, Object> after =
                draft.merge(args("signType", "blood_sugar"), "七点二", VitalSignDraft.SLOT_GLUCOSE);

        assertEquals(7.2, after.get("glucose"));
        assertEquals(List.of(), draft.missing(after));
    }

    @Test
    @DisplayName("中途改主意说血糖 → 血压那几个数必须清掉")
    void 换了类型就清掉旧数() {
        Map<String, Object> after = draft.merge(
                args("signType", "blood_pressure", "systolic", 150), "血糖",
                VitalSignDraft.SLOT_SYSTOLIC);

        assertEquals("blood_sugar", after.get("signType"));
        assertNull(after.get("systolic"), "150 是血压的高压，不能留在血糖这条上: " + after);
    }

    @Test
    void 只有落在刚问那一项上才算补答() {
        assertTrue(draft.answersSlot(VitalSignDraft.SLOT_SIGN_TYPE, "血压"));
        assertTrue(draft.answersSlot(VitalSignDraft.SLOT_SYSTOLIC, "一百五"));
        // 问高压他却说了血糖 —— 那是改主意，不是答高压
        assertFalse(draft.answersSlot(VitalSignDraft.SLOT_SYSTOLIC, "血糖"));
        // 答非所问的一句话不该被当成补答（否则追问会劫持他真正想说的事）
        assertFalse(draft.answersSlot(VitalSignDraft.SLOT_DIASTOLIC, "明天提醒我吃药"));
    }

    @Test
    void 收场的话要说清没记上() {
        assertTrue(draft.giveUpMessage().contains("没记上"),
                "必须让他知道没记上：实际: " + draft.giveUpMessage());
    }
}
