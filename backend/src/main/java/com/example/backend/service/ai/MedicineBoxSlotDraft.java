package com.example.backend.service.ai;

import com.example.backend.common.util.PackageSizeParser.PackageSize;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 「加药箱」那件半成品的槽位草稿。
 *
 * <p><b>本类只做接线，判断全在 {@link MedicineBoxDraft}</b>：
 * 必填是哪些、缺项怎么判、话术怎么写，那里已经收成了一份真源，
 * 工具侧（{@code AiToolServiceImpl}）与确认话术（{@code WriteActionPolicy}）也都从那里取。
 * 若在这一层重写一遍判据，就又会变成「问的和存的不一致」——那正是当初抽出 MedicineBoxDraft 要治的病。
 *
 * <p>唯一带点新东西的是「问一共多少」时要查一下这盒药的一盒装量，
 * 好把问题问成老人答得上的样子（「一盒是 9 袋，您买了几盒？」）。
 * 这件事原先是 {@code VoiceCommandService} 干的，挪到这里是因为它属于「这件工具怎么问」，
 * 而不属于「追问流程怎么走」。
 */
@Component
public class MedicineBoxSlotDraft implements SlotDraft {

    private final DrugSpecLookup drugSpecLookup;

    public MedicineBoxSlotDraft(DrugSpecLookup drugSpecLookup) {
        this.drugSpecLookup = drugSpecLookup;
    }

    @Override
    public String toolName() {
        return MedicineBoxDraft.TOOL_NAME;
    }

    /**
     * 老人这句话像不像在回答追问。
     * <p>
     * <b>「我不知道」也算在回答</b>（2026-09-21 加）：它是追问里出现率极高的一句——
     * 药盒上的有效期看不清、买了几盒记不清——而它一个槽位也抽不到，
     * 照原来的判据会被当成"答非所问"、半成品作废、老人被系统"听不懂他"。
     * 认下来之后行为是：这一项算问过了，留空，接着问下一项。
     */
    @Override
    public boolean looksLikeAnswer(String text) {
        return DrugBoxSlotParser.parse(text).hasAnything()
                || DrugBoxSlotParser.isUnknownAnswer(text);
    }

    /**
     * 这一句是不是在回答<b>刚才问的那一项</b>（追问让路的判据，见 {@link SlotDraft#answersSlot}）。
     * <p>
     * <b>为什么不能直接照 {@link #looksLikeAnswer} 放行</b>：加药箱的槽位之间有重叠——
     * 问「一次吃多少」时老人答「两片」，他确实在回答；可要是他答的是一句
     * 「阿司匹林片吃完了」，这名字也像药名、也抽得出来，但那是<b>另一件事</b>，
     * 不能被正在进行的追问吞掉。
     * <p>
     * 「不知道」一律算答（它是正面对这一问的回应）：认下来之后这一项算问过、留空、接着问下一项。
     */
    @Override
    public boolean answersSlot(String slot, String text) {
        if (DrugBoxSlotParser.isUnknownAnswer(text)) {
            return true;
        }
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse(text);
        return switch (slot == null ? "" : slot) {
            case "drugName" -> slots.hasDrugName();
            case "dosage" -> slots.hasDosage();
            case "frequency" -> slots.hasFrequency();
            case "totalQuantity" -> slots.hasQuantity();
            case "expiryDate" -> slots.hasExpiryDate();
            // 认不出问的是哪一项时，只要抽到了任何槽位就当他是在答
            default -> slots.hasAnything();
        };
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        // 原话照传（askedSlot 为 null = 没有"刚问的是哪一项"这个上下文）：
        // 「他明说在改口」这条判据要看句子开头的说法，光有抽出来的槽位看不出来
        return MedicineBoxDraft.merge(arguments, DrugBoxSlotParser.parse(text), text, null);
    }

    /**
     * 带上「刚才问的是哪一项」的补答合并——加药箱是唯一会归错位的工具（见
     * {@link MedicineBoxDraft#merge}），所以它必须覆写这一条，把上下文传下去。
     */
    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        return MedicineBoxDraft.merge(arguments, DrugBoxSlotParser.parse(text), text, askedSlot);
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        // 想知道的（一共多少）也一起问，但问不出来不算挡路——见 blocking
        List<String> missing = new ArrayList<>(MedicineBoxDraft.missingToCreate(arguments));
        missing.addAll(MedicineBoxDraft.wantedMissing(arguments));
        return missing;
    }

    /**
     * 只有缺药名才真的办不成。
     * <p>
     * 「一共多少」问不出来就让它空着进药箱（总量空 ⇒ 不做缺药预警，见
     * {@code MedicineBoxDraft#WANTED} 的说明）。药进了柜子却不进药箱，
     * 连过期提醒都没有，那才是真的帮不上忙。
     */
    @Override
    public List<String> blocking(Map<String, Object> arguments) {
        return MedicineBoxDraft.missingToCreate(arguments);
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        return MedicineBoxDraft.questionFor(slot, arguments, packageSizeFor(slot, arguments));
    }

    @Override
    public int maxRounds() {
        return MedicineBoxDraft.MAX_ROUNDS;
    }

    @Override
    public String giveUpMessage() {
        // 「先不记了」比通用话术更具体：老人听得出来系统没往药箱里写东西
        // 走到这里只可能是药名还没问出来（数量空着也能记，见 blocking）
        return "这药叫什么我一时没听清，咱们先不记了，您照着药盒再说一遍";
    }

    /**
     * 问「一共多少」时顺手查一下这药一盒装多少。
     * <p>
     * <b>只在问总量这一句查库</b>：别的话术用不着装量，而问药名时连药名都还不知道，
     * 更谈不上查规格——多一次查询只会平白多一次失败的可能。
     * 查不到返回 null，{@link MedicineBoxDraft#questionFor} 会退回通用问法。
     */
    private PackageSize packageSizeFor(String slot, Map<String, Object> arguments) {
        if (!"totalQuantity".equals(slot) || arguments == null) {
            return null;
        }
        Object drug = arguments.get("drugName");
        return drug == null ? null : drugSpecLookup.packageSizeOf(String.valueOf(drug));
    }
}
