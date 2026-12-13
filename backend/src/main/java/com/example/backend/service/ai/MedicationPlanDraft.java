package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「帮我安排今天的吃药提醒」那件半成品的槽位草稿（#3，2026-09-22）。
 *
 * <p><b>为什么必须问一句再排</b>：原来的 {@code create_medication_plan} 拿到命令就直接按药盒上的
 * 「一天几次」铺开——药盒上写「一天三次」，系统就替他定成早中晚。可老人一天到底什么时候吃、
 * 是不是每顿都吃，药盒上那行字答不了；他是按自己一天的节律吃的。
 * 替他决定的结果是提醒响在不对的时刻，而他不会去改，只会把提醒关掉。
 * <p>
 * <b>少爷拍的口径（乙打头、甲兜底）</b>：
 * <ol>
 *   <li><b>乙打头</b>：先问一句「照药盒上写好的排，还是您自己说」——
 *       多数人会说「照药盒上的就行」，一句话就办完，不比原来多几步；</li>
 *   <li><b>甲兜底</b>：他说「我自己说」，就一顿一顿问「您早上吃什么？中午吃什么？晚上吃什么？」
 *       每顿收一个药名（用药箱里已有的药认），答「不吃」就跳过这一顿。</li>
 * </ol>
 * 两条出口都汇到同一个工具，由它去写库（见 {@code AiToolServiceImpl#createMedicationPlan}）。
 *
 * <p><b>与其它草稿刻意不共用</b>：这里缺的是「排法」和「每顿吃什么」，
 * 与「哪一盒药」「一次吃多少」都不是一回事，问法、能不能并、放弃时说什么都不同。
 *
 * <p><b>无状态</b>（接口的硬要求）：半成品存在 {@link PendingActionStore} 里，本类不查库。
 */
@Component
public class MedicationPlanDraft implements SlotDraft {

    /** 工具名（与 {@code AiToolServiceImpl} 注册的一致） */
    public static final String TOOL = "create_medication_plan";

    /** 「照药盒上写好的用法排」 */
    public static final String MODE_BY_BOX = "byBox";

    /** 「我自己一样一样说」 */
    public static final String MODE_CUSTOM = "custom";

    /** 先问的这一项：排法 */
    public static final String SLOT_MODE = "scheduleMode";

    /**
     * 排到<b>哪一天</b>（2026-09-22 少爷实测）。
     * <p>
     * <b>为什么必须补这一项</b>：老人说「帮我安排<b>明天</b>的用药提醒」，
     * 系统回的是「<b>今天</b>」的吃药提醒——他把哪一天说得清清楚楚，系统却按默认那天办了。
     * 这件错比"没听懂"更坏：他会以为明天已经排好了，而明天到点一声不响。
     * <p>
     * <b>只做今天与明天两步（少爷拍板）</b>：「每天」「一周」这类<b>反复发生</b>的排法
     * 是另一件事（它要落的是 {@code elder_reminder} 那条滚动线，不是日历上的一天），
     * 先把"哪一天"说准，再谈重复。所以本项只认三个值，
     * 更远的（后天/每天/一周）走 {@link #PLAN_DATE_OUT_OF_RANGE} 如实说办不了，
     * <b>绝不悄悄按今天办</b>——那正是这次要修的那个毛病。
     */
    public static final String SLOT_PLAN_DATE = "planDate";

    /** 排今天（老人没提哪一天时的默认） */
    public static final String PLAN_DATE_TODAY = "today";

    /** 排明天 */
    public static final String PLAN_DATE_TOMORROW = "tomorrow";

    /** 他说的那一天我们办不了（后天 / 每天 / 一周…）——要当面说清，不许静默按今天办 */
    public static final String PLAN_DATE_OUT_OF_RANGE = "outOfRange";

    /**
     * 某一顿明确「不吃」时记下的值。
     * <p>
     * 为什么不干脆留空：留空与「还没问过」长得一模一样，{@link #missing} 就分不清
     * 「该问的还没问」和「问过了、他说不吃」——后者会被反复追问同一句。
     * <p>
     * 用 {@code none} 而不是中文：这个值会进 args、进审计日志，也可能被模型看见，
     * 用一个不会被当成药名的英文词最不容易出岔子。
     */
    public static final String NO_DRUG = "none";

    /** 一顿一顿问的顺序：早 → 中 → 晚 → 睡前 */
    public static final List<String> SLOTS = List.of(
            DrugBoxSlotParser.MORNING, DrugBoxSlotParser.NOON,
            DrugBoxSlotParser.EVENING, DrugBoxSlotParser.BEFORE_BED);

    @Override
    public String toolName() {
        return TOOL;
    }

    // ── 缺什么 ───────────────────────────────────────────────────────────────

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        String mode = text(arguments, SLOT_MODE);
        if (mode.isEmpty()) {
            // 排法没定，后面都不用谈：先问这一句，他答「照药盒」就到此为止
            return List.of(SLOT_MODE);
        }
        if (isByBox(mode)) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (String slot : SLOTS) {
            if (text(arguments, slot).isEmpty()) {
                missing.add(slot);
            }
        }
        return missing;
    }

    /**
     * 真正「缺了就不该往下办」的，只有排法这一项。
     * <p>
     * 四个时段里剩下没答上来的，就当那一顿不吃——追问是系统的责任，问过一遍就够，
     * 再问下去是盘问。而排法不同：它没定，这件事根本没法开始。
     */
    @Override
    public List<String> blocking(Map<String, Object> arguments) {
        return text(arguments, SLOT_MODE).isEmpty() ? List.of(SLOT_MODE) : List.of();
    }

    /**
     * 最多问五轮：排法 1 句 + 四顿各 1 句，正好问完。
     * <p>
     * 再往上加没有意义——超出这五项的答案无处安放；而少一轮就意味着有一顿永远问不到。
     */
    @Override
    public int maxRounds() {
        return 5;
    }

    // ── 「像不像在答」 ────────────────────────────────────────────────────────

    @Override
    public boolean looksLikeAnswer(String text) {
        return modeChoice(text) != null
                || parsedSlot(text) != null
                || isNoDrug(text);
    }

    @Override
    public boolean answersSlot(String slot, String text) {
        if (SLOT_MODE.equals(slot)) {
            return modeChoice(text) != null;
        }
        // 问某一顿时，他自己报了另一顿 + 药名（「不等你问，我一起说了」）也算在答 ——
        // 否则这句会被判成答非所问，前面问过的白问
        return parsedSlot(text) != null || isNoDrug(text);
    }

    // ── 补答合并 ────────────────────────────────────────────────────────────

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        return merge(arguments, text, null);
    }

    /**
     * @param askedSlot 刚问的那一项（排法，或某一顿）
     */
    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);

        // ① 他这句话里自己报了哪一顿（「早上吃阿司匹林」）——不问他也会这么说，先接住
        String explicit = parsedSlot(text);
        if (explicit != null) {
            applySlotAnswer(merged, explicit, text);
        }

        // ② 排法：只在还没定的时候定。他改口可以由后面的话覆盖，但**绝不替他猜**
        if (text(merged, SLOT_MODE).isEmpty()) {
            String mode = modeChoice(text);
            if (mode != null) {
                merged.put(SLOT_MODE, mode);
            }
        }

        // ③ 问的是某一顿、而他没有报时段（「阿司匹林」），就归到刚问的那一顿
        if (askedSlot != null && SLOTS.contains(askedSlot) && text(merged, askedSlot).isEmpty()
                && explicit == null) {
            applySlotAnswer(merged, askedSlot, text);
        }

        // ③′ 哪一天：他这句话里提了就记下（「帮我安排明天的」）。没提就不写 ——
        // 留空 = 今天，那是默认；写一个"今天"进去反而分不清「他明说的」与「默认的」
        if (text(merged, SLOT_PLAN_DATE).isEmpty()) {
            String day = planDateChoice(text);
            if (!day.isEmpty()) {
                merged.put(SLOT_PLAN_DATE, day);
            }
        }

        // ④ 他没明说排法、却直接报了「哪一顿吃什么」——那就是在「自己一样一样说」。
        // 这不算替他决定：他正在做的事本身就是答案。反过来，把他这句话丢掉、
        // 回一句「先不排了」，才是真损失 —— 他刚说的那一顿白说了，还得从头再来一遍。
        // 只有到这一步（确实记下了某一顿）才认，随口一句「早上吃阿司匹林」不会被误当成表态。
        if (text(merged, SLOT_MODE).isEmpty() && !plannedParts(merged).isEmpty()) {
            merged.put(SLOT_MODE, MODE_CUSTOM);
        }
        return merged;
    }

    /**
     * 把一句「这一顿吃什么」记到 {@code slot} 上。
     * <p>
     * 抽不到药名、又没有说「不吃」，就什么都不写——留给上层按「还没问过」处理，
     * 而不是记一个空值假装问过了。
     */
    private void applySlotAnswer(Map<String, Object> merged, String slot, String text) {
        if (isNoDrug(text)) {
            merged.put(slot, NO_DRUG);
            return;
        }
        String drug = spokenDrugName(text);
        if (!drug.isEmpty()) {
            merged.put(slot, drug);
        }
    }

    /**
     * 从「早上吃阿司匹林肠溶片」这类整句里把药名抽出来。
     * <p>
     * 为什么要有「摘掉时段词再试一次」这第二手：整句顶着时间词，过不了药名闸，
     * 于是那一顿被当成没答上来 —— 而老人回答「那您早上吃什么药」时，
     * 说整句是很自然的说法（他习惯把时段一起带上）。
     */
    private static String spokenDrugName(String text) {
        String direct = DrugBoxSlotParser.parse(text).drugName();
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        String again = DrugBoxSlotParser.parse(ReminderTimeResolver.withoutSlotWords(text)).drugName();
        return again == null ? "" : again;
    }

    // ── 问法 ────────────────────────────────────────────────────────────────

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        if (SLOT_MODE.equals(slot)) {
            // 两个选项都要说全，别只问「您想怎么排」——老人不知道有哪几种排法。
            // 「今天/明天」也要跟着他说过的那一天走：他刚说明天，回头再问「今天的」，
            // 他会以为系统把自己那句话听丢了
            return dayLabel(arguments) + "的吃药提醒，是要我照药盒上写好的用法给您排，"
                    + "还是您自己一样一样说？";
        }
        String label = ReminderTimeResolver.slotLabel(slot);
        String planned = plannedSoFar(arguments);
        String head = planned.isEmpty() ? "" : planned + "。";
        return head + "那您" + label + "吃什么药？（不吃就说一声「不吃」）";
    }

    /** 把已经记下的几顿念一遍：他听着就知道刚才说的没丢，不用重复说 */
    private static String plannedSoFar(Map<String, Object> arguments) {
        List<String> parts = plannedParts(arguments);
        return parts.isEmpty() ? "" : String.join("、", parts);
    }

    /** 已经记下的几顿，形如 {@code 早上阿司匹林肠溶片}、{@code 中午不吃} */
    private static List<String> plannedParts(Map<String, Object> arguments) {
        List<String> parts = new ArrayList<>();
        for (String slot : SLOTS) {
            String v = text(arguments, slot);
            if (v.isEmpty()) {
                continue;
            }
            parts.add(ReminderTimeResolver.slotLabel(slot) + (NO_DRUG.equals(v) ? "不吃" : v));
        }
        return parts;
    }

    /**
     * 确认时念给老人核对的那句话（{@code WriteActionPolicy.describe} 转调）。
     * <p>
     * <b>为什么由本类出话术</b>：排法这一件事的知识（有哪两种、怎么认）只在本类里有一份。
     * 挪到 WriteActionPolicy 去写，两处就会慢慢分叉 —— 那边认的排法与这边多问的那句对不上。
     */
    public static String confirmQuestion(Map<String, Object> arguments) {
        // 确认时说的那一天必须是他要的那一天：他说明天、系统念今天，等于把话说回错的地方，
        // 而他很可能就顺着点「好」——那正好把提醒排到错的日子上
        String day = dayLabel(arguments);
        if (isByBox(text(arguments, SLOT_MODE))) {
            return "您是让我照药盒上写好的用法，把" + day + "的吃药提醒排上吗？";
        }
        List<String> parts = plannedParts(arguments);
        if (parts.isEmpty()) {
            return "您是让我把" + day + "的吃药提醒排上吗？";
        }
        return "您是让我按您说的，把" + day + "的排上吗——" + String.join("、", parts) + "？";
    }

    @Override
    public String giveUpMessage() {
        // 必须有明确否定：不能让他以为提醒已经排上了（以为排上了却听不到响，比明说没排更糟）。
        // 刻意不说"今天"：这一刻两人正谈着哪一天，而本方法拿不到那个上下文，
        // 说错一天比不说更糟（他会以为系统排了另一天）。
        return "吃药提醒我先不排了，免得排错了。您想好了说一句「照药盒上写的排」就行";
    }

    // ── 词形识别 ────────────────────────────────────────────────────────────

    /**
     * 老人这句话说的是哪一天？三选一，说不出来返回空串。
     * <p>
     * <b>为什么"说不出来"与"说了一个办不了的"必须分开</b>：
     * 前者是「他没提哪一天」→ 按今天办，这是默认，没问题；
     * 后者是「他明说了后天/每天/一周」→ <b>我们办不了，就得当面说办不了</b>。
     * 两者混成一个空串，就等于把他明说过的日子悄悄改成今天——正是这次要修的那个毛病。
     * <p>
     * <b>明天要排在今天前面判</b>：「明天」两个字里不含「今天」，但老人会说
     * 「今天不用，明天开始」——一句话里两天都出现时，他真正要的是后说的那天。
     * 这里按<b>最后出现</b>的那个日期词定，而不是按固定优先级。
     * <p>
     * 值的来源有两路（schema 约定值 + 老人原话），与 {@link #modeChoice} 同一套写法：
     * 分两处判，迟早有一处漏。
     */
    public static String planDateChoice(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.trim();
        // 先认 schema 那两个约定值（模型直接填 today/tomorrow 的情形）
        if (PLAN_DATE_TODAY.equalsIgnoreCase(text)) {
            return PLAN_DATE_TODAY;
        }
        if (PLAN_DATE_TOMORROW.equalsIgnoreCase(text)) {
            return PLAN_DATE_TOMORROW;
        }
        // 再认老人原话：取"最后出现"的那个说法，因为改口时后说的才算
        int today = lastIndexOfAny(text, "今天", "今日", "今儿", "当天");
        int tomorrow = lastIndexOfAny(text, "明天", "明日", "明儿", "第二天", "转天");
        int beyond = lastIndexOfAny(text, "后天", "大后天", "外天",
                "每天", "每日", "天天", "每周", "每星期", "每礼拜",
                "一周", "一个星期", "一礼拜", "1周", "7天", "七天",
                "下周", "下星期", "下礼拜", "下个月", "下月", "月底", "明年");
        int latest = Math.max(today, Math.max(tomorrow, beyond));
        if (latest < 0) {
            return "";
        }
        if (latest == beyond) {
            return PLAN_DATE_OUT_OF_RANGE;
        }
        return latest == tomorrow ? PLAN_DATE_TOMORROW : PLAN_DATE_TODAY;
    }

    /** 这几个词在 {@code text} 里最后一次出现的位置；没出现返回 -1 */
    private static int lastIndexOfAny(String text, String... words) {
        int latest = -1;
        for (String word : words) {
            int at = text.lastIndexOf(word);
            if (at > latest) {
                latest = at;
            }
        }
        return latest;
    }

    /** 这一趟排的是哪天：只有明确说"明天"才是明天，其余（没说 / 说了办不了的）都按今天 */
    public static boolean isTomorrow(Map<String, Object> arguments) {
        return PLAN_DATE_TOMORROW.equals(text(arguments, SLOT_PLAN_DATE));
    }

    /**
     * 他说的那一天我们办不了。
     * <p>
     * 调用方命中它就该<b>直接如实回绝</b>，不许往下排——用今天顶上去，
     * 老人会以为"后天那顿"排好了，而后天到点一声不响（见 {@link #SLOT_PLAN_DATE} 的说明）。
     */
    public static boolean isOutOfRange(Map<String, Object> arguments) {
        return PLAN_DATE_OUT_OF_RANGE.equals(text(arguments, SLOT_PLAN_DATE));
    }

    /** 话术里那两个字：明天 / 今天。所有提到"哪一天"的说法都从这里取，别各写一份 */
    public static String dayLabel(Map<String, Object> arguments) {
        return dayLabelOf(text(arguments, SLOT_PLAN_DATE));
    }

    /** 同上，直接给他说的那个值（工具侧解析完日期后要念哪一天时用） */
    public static String dayLabelOf(String planDateValue) {
        return PLAN_DATE_TOMORROW.equals(planDateValue) ? "明天" : "今天";
    }

    /**
     * 他说的日子我们办不了时要说的那句话。
     * <p>
     * 必须<b>把他说的那个日子说清楚我们没办</b>，并给出我们现在能办的两步——
     * 只说「办不了」他会不知道下一步说什么。这段话也是"每天/一周"那批需求
     * 落地前的诚实兜底：现在能做的只有今天和明天。
     */
    public static String outOfRangeMessage() {
        return "我现在只能帮您排今天和明天的吃药提醒——"
                + "每天重复的那种还没学会，怕给您排错了。您先说一句「安排今天的」或者「安排明天的」吧";
    }

    private static boolean isByBox(String mode) {
        return MODE_BY_BOX.equals(mode);
    }

    /** 老人这句话说的是哪种排法？两种都不是就返回 null（绝不猜） */
    public static String modeChoice(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        // 「我自己说」优先于「照药盒」：一句话里两样都出现时（「别照药盒来，我自己说」），
        // 后半句才是他真实的意思
        if (containsAny(text, "我自己", "我来说", "自己说", "自己定", "自己挑", "自己选",
                "我自己安排", "自己安排", "我来定", "我选", "我说了算")) {
            return MODE_CUSTOM;
        }
        if (containsAny(text, "药盒", "照盒", "按盒", "纸上写", "说明书", "标签",
                "你安排", "你决定", "都行", "随便", "听你的", "看着办")) {
            return MODE_BY_BOX;
        }
        return null;
    }

    /**
     * 他明确说这一顿不吃。
     * <p>
     * 为什么要单独认：「不吃」一个槽位都抽不到，会被判成「不像在答」而当成没听清，
     * 于是同一句再问一遍——而他刚才已经答得清清楚楚了。
     */
    static boolean isNoDrug(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return containsAny(text, "不吃", "没有吃", "没吃", "不用吃", "不需要", "没安排", "不用排",
                "不排", "跳过", "空着", "没药");
    }

    /**
     * 他这句话里自己点明了哪一顿；没点明、或者一次点了两顿（说不清）就返回 null。
     * <p>
     * 复用 {@link ReminderTimeResolver#slotBySpokenLabel}：它是**按屏幕标签反查**的口径，
     * 与排程口径（把「晚上」归睡前）刻意不同 —— 老人说的「晚上那次」指的是标签写着「晚上」的那一顿。
     */
    static String parsedSlot(String text) {
        String slot = ReminderTimeResolver.slotBySpokenLabel(text);
        return slot != null && SLOTS.contains(slot) ? slot : null;
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Map<String, Object> arguments, String key) {
        Object value = arguments == null ? null : arguments.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
