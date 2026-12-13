package com.example.backend.service.ai;

import com.example.backend.service.ai.impl.VitalToolHandler;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「帮老人记一次血压 / 血糖」这件半成品的槽位草稿。
 *
 * <p><b>为什么非要有它</b>：老人说「帮我记一下血压」时一个数都还没给。
 * {@code VitalRecordingService} 缺数时会回一句「高压是多少？」，但<b>它自己没有记忆</b> ——
 * 而模型链路是<b>每句话独立成一条 user 消息、不带对话历史</b>（见 {@code buildMessages}）。
 * 于是他下一句答「一百五」时，系统已经不知道这是在答高压了，
 * 那句「一百五」会被当成一句新的话重新判一遍，问过的又问一遍，永远记不下来。
 * 有了这份草稿，缺什么就先问、问完把半成品留在 {@link PendingActionStore}，
 * 他那句补答才有地方接（这套流程是项目既有的，见 {@link SlotDraft}）。
 *
 * <p><b>槽位顺序</b>：先定「是血压还是血糖」，再一项一项问数值 —— 血压问高压、低压两项，
 * 血糖只问血糖值。<b>脉搏不追问</b>（他自己不说就空着，缺它不影响判定）。
 * <b>血糖的"饭前还是饭后"也不在这份清单里</b>：录的时候没说时机，服务会按"随机"先记下、
 * 再在回话里追一句问，而不是卡在这里不让他往下走。
 *
 * <p><b>⚠️ 绝不替他补数</b>：血压少低压就是少低压，猜一个写进去，
 * 他自己、以及之后看记录的医生，都会拿到一份假数据，且两人都看不出来。
 */
@Component
public class VitalSignDraft implements SlotDraft {

    public static final String TOOL = VitalToolHandler.RECORD_TOOL_NAME;

    public static final String SLOT_SIGN_TYPE = "signType";
    public static final String SLOT_SYSTOLIC = "systolic";
    public static final String SLOT_DIASTOLIC = "diastolic";
    public static final String SLOT_PULSE = "pulse";
    public static final String SLOT_GLUCOSE = "glucose";

    @Override
    public String toolName() {
        return TOOL;
    }

    /**
     * 他这句像不像在回答追问。
     * <p>
     * 认"他提了血压/血糖"也算 —— 问他「您测的是血压还是血糖呀」时，
     * 他答的就是「血压」两个字，一个数都没有。
     */
    @Override
    public boolean looksLikeAnswer(String text) {
        return VitalSlotParser.signTypeOf(text) != null || VitalSlotParser.hasMeasurement(text);
    }

    /**
     * 只在他这句<b>落在刚问的那一项上</b>时才算补答。
     * <p>
     * 为什么不能一律按 {@link #looksLikeAnswer}：问「高压是多少」时他答「血糖」，
     * 那是<b>改主意</b>（他忽然想起要先说血糖），不是答高压。
     * 按"像在回答"处理会把「血糖」塞进高压那一格，数值就记岔了。
     */
    @Override
    public boolean answersSlot(String slot, String text) {
        if (SLOT_SIGN_TYPE.equals(slot)) {
            return VitalSlotParser.signTypeOf(text) != null;
        }
        return VitalSlotParser.hasMeasurement(text);
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        return merge(arguments, text, null);
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        VitalSlotParser.Slots parsed = VitalSlotParser.parse(text);

        // 他改了主意（刚才说的是血压、这句说的是血糖）：旧类型那几个数必须清掉，
        // 否则「血糖 6.8」会被当成高压 6 记下来 —— 数值看着合法，判定却完全错了
        String spokenType = VitalSlotParser.signTypeOf(text);
        if (spokenType != null) {
            String kept = str(merged, SLOT_SIGN_TYPE);
            if (kept != null && !kept.equals(spokenType)) {
                merged.remove(SLOT_SYSTOLIC);
                merged.remove(SLOT_DIASTOLIC);
                merged.remove(SLOT_PULSE);
                merged.remove(SLOT_GLUCOSE);
            }
            merged.put(SLOT_SIGN_TYPE, spokenType);
        }

        String timing = parsed.timing();
        if (timing != null) {
            merged.put("timing", timing);
        }
        if (parsed.systolic() != null) {
            merged.put(SLOT_SYSTOLIC, parsed.systolic());
        }
        if (parsed.diastolic() != null) {
            merged.put(SLOT_DIASTOLIC, parsed.diastolic());
        }
        if (parsed.pulse() != null) {
            merged.put(SLOT_PULSE, parsed.pulse());
        }
        if (parsed.glucose() != null) {
            merged.put(SLOT_GLUCOSE, parsed.glucose().doubleValue());
        }

        // 他只是说了个数、没说那是哪一项（「一百五」）——按"刚问的是哪一项"归位。
        // 这一步是整个追问能不能走下去的关键：没有它，裸数永远进不了任何一格。
        boolean anchored = parsed.systolic() != null || parsed.diastolic() != null
                || parsed.glucose() != null || parsed.pulse() != null;
        if (!anchored) {
            if (SLOT_GLUCOSE.equals(askedSlot) && parsed.bareDecimal() != null) {
                merged.put(SLOT_GLUCOSE, parsed.bareDecimal().doubleValue());
            } else if (parsed.bareInt() != null) {
                if (SLOT_SYSTOLIC.equals(askedSlot)) {
                    merged.put(SLOT_SYSTOLIC, parsed.bareInt());
                } else if (SLOT_DIASTOLIC.equals(askedSlot)) {
                    merged.put(SLOT_DIASTOLIC, parsed.bareInt());
                } else if (SLOT_PULSE.equals(askedSlot)) {
                    merged.put(SLOT_PULSE, parsed.bareInt());
                }
            }
        }
        return merged;
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        String signType = str(arguments, SLOT_SIGN_TYPE);
        if (!VitalSlotParser.BLOOD_PRESSURE.equals(signType)
                && !VitalSlotParser.BLOOD_SUGAR.equals(signType)) {
            return List.of(SLOT_SIGN_TYPE);
        }
        List<String> missing = new ArrayList<>();
        if (VitalSlotParser.BLOOD_PRESSURE.equals(signType)) {
            if (num(arguments, SLOT_SYSTOLIC) == null) {
                missing.add(SLOT_SYSTOLIC);
            }
            if (num(arguments, SLOT_DIASTOLIC) == null) {
                missing.add(SLOT_DIASTOLIC);
            }
            return missing;
        }
        if (num(arguments, SLOT_GLUCOSE) == null) {
            missing.add(SLOT_GLUCOSE);
        }
        return missing;
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        if (SLOT_SYSTOLIC.equals(slot)) {
            return "高压是多少？";
        }
        if (SLOT_DIASTOLIC.equals(slot)) {
            return "低压是多少？";
        }
        if (SLOT_GLUCOSE.equals(slot)) {
            return "血糖是多少？";
        }
        return "您测的是血压还是血糖呀？";
    }

    /**
     * 问不动了怎么收场。
     * <p>
     * 必须说清<b>没记上</b>：他以为记上了、等会儿去看却发现没有，
     * 比当场告诉他没记上更糟（他会以为是自己记错了）。
     */
    @Override
    public String giveUpMessage() {
        return "这次没记上，数值我没问全。您想好了再跟我说一遍，我帮您记下来。";
    }

    private static String str(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return null;
        }
        Object value = arguments.get(key);
        return value == null ? null : String.valueOf(value).trim();
    }

    private static Number num(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return null;
        }
        Object value = arguments.get(key);
        return value instanceof Number number ? number : null;
    }
}
