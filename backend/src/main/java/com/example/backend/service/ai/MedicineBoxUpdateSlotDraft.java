package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 「改药箱」那件半成品的槽位草稿。
 *
 * <p><b>为什么要有它（2026-09-22 修 #2）</b>：加药箱一直有草稿（{@link MedicineBoxSlotDraft}），
 * 而 {@code update_medicine_box} 从来没有。于是老人说「帮我修改药箱里的小柴胡颗粒」时，
 * 规则层没命中、模型层又因为"没说要改成什么"不调工具（改用自由文本反问一句）——
 * 那一句反问<b>不落半成品</b>，他下一句「一天吃一次」落到系统手里是空的，
 * 只能回一句「是哪盒药要改成一天吃一次？」：<b>刚说过的药名就这么丢了</b>。
 * 有了草稿，缺什么就落成 {@code NEED_SLOTS} 的半成品，药名跟着半成品一起留着。
 *
 * <p><b>本类只做接线，判据全在 {@link MedicineBoxDraft}</b>：
 * 缺哪几项（{@code missingToUpdate}）、怎么说（{@code updateChangeQuestion}）、
 * 怎么把补答并进去（{@code merge}）都在那里，与工具侧、确认话术共用同一份。
 * 在这一层另写一遍判据，就又会出现「问的和存的不一致」。
 *
 * <p>与加药那张草稿的三处不同，都记在下面各自的覆写里。
 */
@Component
public class MedicineBoxUpdateSlotDraft implements SlotDraft {

    @Override
    public String toolName() {
        return MedicineBoxDraft.UPDATE_TOOL_NAME;
    }

    /**
     * 老人这句话像不像在回答追问。
     * <p>
     * 判据与加药那张草稿完全一致（能抽出任何槽位、或者是一句「不知道」）——
     * 因为改药箱要补的就是同一批字段，两处用不同尺子的话，
     * 同一句补答在「加药」时接得住、在「改药」时接不住，而老人听不出这有什么道理。
     * 「不知道」同样算（他说「我也不知道一天吃几次」时，这一项该记成问过、留空）。
     */
    @Override
    public boolean looksLikeAnswer(String text) {
        return DrugBoxSlotParser.parse(text).hasAnything()
                || DrugBoxSlotParser.isUnknownAnswer(text);
    }

    /**
     * 这一句是不是在回答<b>刚才问的那一项</b>。
     * <p>
     * 两种问法各对应什么，是这张草稿与加药那张最大的不同：
     * <ul>
     *   <li>问的是<b>药名</b> → 照加药那张的判据（抽得出名字才算答上）；</li>
     *   <li>问的是<b>「改哪一项」</b> → 只要他答出了任何一项可改的内容就算答上
     *       （用量/频率/有效期/总量/疗程都行）——
     *       这一问本来就是在问"你要改什么"，他给哪一样都算接着说了。</li>
     * </ul>
     * <p>
     * <b>为什么不许「改哪一项」这一问吃掉别的槽位</b>：他答的若是别的槽位（比如问"改哪一项"
     * 时他答「一天吃一次」），那本来就是要改的内容，收下；
     * 真正要防的是他把这里当成说新事的地方（「我今天心情不好」——一句槽位都抽不到，
     * 见 {@link #looksLikeAnswer} 那道闸），那种情况不会被认成补答。
     */
    @Override
    public boolean answersSlot(String slot, String text) {
        if (DrugBoxSlotParser.isUnknownAnswer(text)) {
            return true;
        }
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse(text);
        return switch (slot == null ? "" : slot) {
            case "drugName" -> slots.hasDrugName();
            case MedicineBoxDraft.SLOT_WHAT_TO_CHANGE -> hasSomethingToChange(slots);
            // 问的是哪一项认不出来时，只要抽到了任何槽位就当他是在答（与加药同一条）
            default -> slots.hasAnything();
        };
    }

    /**
     * 他这一句里有没有「可以拿去改」的内容。
     * <p>
     * 判据与 {@link MedicineBoxDraft#nothingToUpdate} 正好互补：那边是"一项都没说"，
     * 这边是"至少说了一项"。两边必须认同一批字段，否则会出现
     * 「他说了一句我们收下了、却仍然算什么都没说」这种自己跟自己顶牛的状态
     * （表现是追问原地打转，直到把轮次用完）。
     */
    private static boolean hasSomethingToChange(DrugBoxSlotParser.Slots slots) {
        return slots.hasDosage() || slots.hasFrequency() || slots.hasExpiryDate()
                || slots.hasQuantity() || slots.durationDays() != null;
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        return merge(arguments, text, null);
    }

    /**
     * 把补答并进半成品。
     * <p>
     * 归位判据整份转发给 {@link MedicineBoxDraft#merge}（能抽到就覆盖、抽不到的留着、
     * 两可的量按"刚问的是哪一项"归位），这里只做一件事：<b>把「改哪一项」翻译成两项之一</b>。
     * <p>
     * <b>为什么按 dosage 归位</b>：老人答「两片」这种两可说法时，
     * {@code MedicineBoxDraft.merge} 要在"用量"与"总量"之间选一个——而此刻问的
     * 既不是用量也不是总量（问的是"您想改哪一项"），照原样传下去两项都会被丢掉，
     * 他会听见系统说"没听清"然后重新问一遍他自己刚答过的话。
     * 改药箱这个场景里，「一次吃多少」远比「一共买了多少」常见；而真要改总数的人
     * 一定带着「一共/买了」这类独有标记，那种说法本来就不走这条归位（见
     * {@link DrugBoxSlotParser#cannotTellDosageFromTotal}），不受影响。
     * <p>
     * <b>猜错也不落库</b>：确认话术会把改后的用法念回给他核对
     * （{@code WriteActionPolicy#spokenUsage}），说错了还来得及改口——
     * 而把它丢掉则是一条死路。
     */
    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        String slot = MedicineBoxDraft.SLOT_WHAT_TO_CHANGE.equals(askedSlot) ? "dosage" : askedSlot;
        return MedicineBoxDraft.merge(arguments, DrugBoxSlotParser.parse(text), text, slot);
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        return MedicineBoxDraft.missingToUpdate(arguments);
    }

    /**
     * 两项都缺了就办不成：不知道是哪一盒，一盒也不敢动；不知道要改什么，
     * 带着一个全空请求去更新就是"报了成功其实没改"。
     */
    @Override
    public List<String> blocking(Map<String, Object> arguments) {
        return MedicineBoxDraft.missingToUpdate(arguments);
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        if (MedicineBoxDraft.SLOT_WHAT_TO_CHANGE.equals(slot)) {
            // 药名这时一定已经问到/答上了，所以问法里带上它（同 MedicineBoxDraft.questionFor 的做法）；
            // 引号由 updateChangeQuestion 自己加，这里传裸名字，别裹成「「X」」
            return MedicineBoxDraft.updateChangeQuestion(text(arguments, "drugName"));
        }
        return MedicineBoxDraft.updateWhichBoxQuestion();
    }

    /**
     * 问满几轮就收手——改药箱最多也就两问（哪一盒、改哪一项），
     * 用不到加药那边五轮的额度。留着默认值而不是调小，只是因为"两问答完就没了"，
     * 轮次上限本来就轮不到起作用（见 {@link SlotDraft#nextSlot}）。
     */
    @Override
    public int maxRounds() {
        return 2;
    }

    @Override
    public String giveUpMessage() {
        // 走到这里只可能是两种：药名一直没问出来，或者"要改哪一项"他答不上/答非所问。
        // 说清「没改」并给一句他能照着说的话（同 boxUsage 里那句"没有出路就不说"的原则）
        return "您要改什么我还没听明白，这次就先不改了。您想好了再说一句，"
                + "比如「一天吃两次」或者「有效期到明年三月」";
    }

    private static String text(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
