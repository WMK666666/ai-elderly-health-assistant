package com.example.backend.service.ai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「先从药箱里认出是哪一盒，再谈办什么事」这类工具的槽位草稿 —— 只差药名一项。
 *
 * <p><b>三个工具共用这一份实现</b>：{@code finish_medicine_box}（这盒吃完了）、
 * {@code discard_expired_medicine}（过期的扔了）、{@code stop_medicine}（以后不吃了）。
 * 它们要补的槽位完全相同（就是药名一项），差别只在<b>问法</b>和<b>问不动时怎么收场</b>——
 * 所以做成一份实现配三份文案，而不是抄三份。
 * 抄出来的那两份迟早会走岔：改一处忘了另一处，就会出现
 * 「同一个问题两个工具问得松紧不同」，而没人能解释为什么。
 *
 * <p><b>为什么必填只有药名、没有「不问也行」的字段</b>：认错盒子的代价是把一盒还在吃的药
 * 从药箱里悄悄拿走，而老人看不到少了一盒、缺药预警也不再报它。多问一句比这便宜得多。
 *
 * <p>无状态（见 {@link SlotDraft} 的说明）：半成品存在 {@link PendingActionStore} 里。
 */
public class NamedBoxSlotDraft implements SlotDraft {

    private final String toolName;
    private final String slotQuestion;
    private final String giveUpMessage;

    /**
     * @param toolName       服务的工具名，必须与 {@code AiToolServiceImpl} 注册的一致
     * @param slotQuestion   缺药名时问的那句 —— 要接着老人的话问（他说「扔了」就问「哪一盒扔了」），
     *                       回他一句「哪一盒吃完了」会让他以为上一句没被听懂
     * @param giveUpMessage  问不动了怎么收场，必须含明确否定（让他知道药箱没被动过）
     */
    protected NamedBoxSlotDraft(String toolName, String slotQuestion, String giveUpMessage) {
        this.toolName = toolName;
        this.slotQuestion = slotQuestion;
        this.giveUpMessage = giveUpMessage;
    }

    @Override
    public String toolName() {
        return toolName;
    }

    @Override
    public boolean looksLikeAnswer(String text) {
        return DrugBoxSlotParser.parse(text).hasAnything();
    }

    /**
     * 只并药名。
     * <p>
     * 刻意不复用 {@link MedicineBoxDraft#merge}：那一份会把用量、频率、总量一起并进来，
     * 而这三件事里它们全是多余字段 —— 传进工具也用不上，
     * 留在参数里反而会在审计日志里看着像老人还说了些别的。
     */
    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        DrugBoxSlotParser.Slots parsed = DrugBoxSlotParser.parse(text);
        if (parsed != null && parsed.hasDrugName()) {
            merged.put("drugName", parsed.drugName());
        }
        return merged;
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        return MedicineBoxDraft.missingToNameOneBox(arguments);
    }

    @Override
    public List<String> blocking(Map<String, Object> arguments) {
        return MedicineBoxDraft.missingToNameOneBox(arguments);
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        return slotQuestion;
    }

    @Override
    public int maxRounds() {
        return MedicineBoxDraft.MAX_ROUNDS;
    }

    @Override
    public String giveUpMessage() {
        return giveUpMessage;
    }
}
