package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 「我吃了」那件半成品的槽位草稿 —— 只差「是屏幕上哪一条」。
 *
 * <p><b>它问的这件事变过一次（2026-09-24 少爷定销账口径）</b>：
 * 原来是「<b>哪一顿</b>」（早上还是晚上）—— 那时销账的候选来自数据库（今天全天里这药还剩几顿），
 * 于是要用"哪一顿"在他一天的两行里挑一行。现在候选改成<b>屏幕上那个窗里摆着的几行</b>
 * （见 {@code AiToolServiceImpl#recordableDoseRows}），问题就跟着变成
 * 「<b>哪一条，还是全都吃了</b>」—— 老人正看着屏幕，他嘴里最自然的答法是
 * 「第一个」「阿司匹林那一条」，或者「全都吃了」。
 * <p>
 * <b>「全都吃了」是他明确要的一个选项</b>：弹窗里同时摆着两三条时，
 * 逐条回答对老人是很重的负担，而"一次把几顿都记上"本来就是他真实的意思。
 *
 * <p><b>与其它几个草稿刻意不共用</b>：这里缺的是"指哪一行"，
 * 而 {@link NamedBoxSlotDraft} 那一族缺的是药名，问法、能不能并、放弃时说什么都不一样。
 *
 * <p><b>无状态</b>（接口的硬要求）：候选人选由调用方算好后放进 {@link #DOSE_ROWS}，
 * 本类自己不查库。
 */
@Component
public class TookMedicineSlotDraft implements SlotDraft {

    /** 工具名（与 {@code AiToolServiceImpl} 注册的一致） */
    public static final String TOOL = "mark_dose_taken";

    /**
     * 「屏幕上那几行」的暂存键。
     * <p>
     * 为什么要塞进 {@code arguments}、而不是让草稿自己去查：{@link SlotDraft} 的实现必须
     * <b>无状态</b>（见接口说明），而"老人此刻屏幕上摆着哪几行"要看那一瞬间的前端上下文 ——
     * 由已经拿着它的调用方（{@code VoiceCommandService}）算好放进来，
     * 草稿只负责「怎么问」和「怎么并」，职责不混。
     * <p>
     * 只有这个键存在时才追问（见 {@link #missing}）：屏幕上只剩一条能销的行时，
     * 编排器直接把那条钉进参数，不存在这一问。
     */
    public static final String DOSE_ROWS = "__doseRows";

    /**
     * 选中结果写回的两个键，也是<b>工具执行时唯一认的两种定位</b>。
     * <p>
     * <b>为什么用 id 而不是"药名 + 时段"</b>（这是本轮改动的核心）：老人说「我吃了」，
     * 要销的必须是他屏幕上看见的那一行。名字对得上的可能不止一行（同一种药一天两顿），
     * 而 id 只有一个答案。从前靠名字和时段去猜，猜错就把另一顿的账销掉，
     * 而那顿从此在他眼里"已经吃了" —— 比漏记一顿更不容易发现。
     */
    public static final String PLAN_IDS = "planIds";

    /** 同上，指向 {@code elder_reminder} 那一行（语音建的提醒不在用药计划里） */
    public static final String REMINDER_IDS = "reminderIds";

    /**
     * 追问的是「哪一条」这件事本身。
     * <p>
     * 它<b>不是一个真字段</b>，只是让那套通用流程知道"还差这一问"：
     * {@code missing} 报它、{@code questionFor} 认它、答上来之后 {@code merge} 把它变成
     * {@link #PLAN_IDS} / {@link #REMINDER_IDS}。借用一个槽位名，就不必再抄一遍追问流程。
     */
    private static final String SLOT = "whichRow";

    /**
     * 「全都吃了」的几种说法。
     * <p>
     * 用 {@code find} 而不是 {@code matches}：老人不会只答两个字，他会说
     * 「这两个我都吃了」「一起吃的」。只认整句相等就会把这些全判成"没听清"，
     * 然后一遍遍重问他同一个问题。
     */
    private static final Pattern ALL_ANSWER = Pattern.compile(
            "全部|全都|所有|每一样|每个都|都吃|都服|都喝|都咽|一块吃|一起吃|一起服|两个都|三个都|都记");

    @Override
    public String toolName() {
        return TOOL;
    }

    @Override
    public boolean looksLikeAnswer(String text) {
        // 药名没法在这里认（候选在 arguments 里，而这个方法拿不到）——
        // 那一种由 merge 兜住；这里只要认出「这一句像是在指某一行」的几个明显形状，
        // 剩下的（他答了别的药名）会走"没听清、重问一遍"，重问时候选会被念出来。
        //
        // 「不知道」也要算在答 —— 他答了但我们仍然定不了，这时该体面收场（走 blockedForever），
        // 而不是像"没听清"那样把问题再念一遍：再念一遍他还是想不起来
        return isAllAnswer(text)
                || ReminderTimeResolver.slotBySpokenLabel(text) != null
                || ScreenOrdinalResolver.resolve(text, 9).isPresent()
                || DrugNameSuggester.DRUG_WORD.matcher(text).find()
                || DrugBoxSlotParser.isUnknownAnswer(text);
    }

    @Override
    public boolean answersSlot(String slot, String text) {
        // 只差这一项，不存在"归错位"的可能
        return looksLikeAnswer(text);
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        return merge(arguments, text, SLOT);
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        List<Map<String, Object>> rows = rowsOf(merged);
        if (rows.isEmpty()) {
            return merged;
        }
        if (isAllAnswer(text)) {
            // 「全都吃了」：把屏幕上每一行都记上。
            // 这是少爷给的第二个选项，也是老人最容易说出口的那一句
            putIds(merged, rows);
            return merged;
        }
        // 认准是哪一条。命中必须<b>唯一</b>：模糊命中两条时一个字都不写，
        // 让他重新被问一次（或答两次后体面收场）—— 销错一条比漏记一条更难发现
        List<Map<String, Object>> hits = matchRows(rows, text);
        if (hits.size() == 1) {
            putIds(merged, hits);
        }
        return merged;
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        if (arguments == null || !arguments.containsKey(DOSE_ROWS)) {
            return List.of();
        }
        return hasPicked(arguments) ? List.of() : List.of(SLOT);
    }

    /**
     * 最多问两遍：第一遍问完他还说别的、第二遍仍定不下来就收手。
     * 定不下来本来就不该硬记 —— 销错一条药的账，比漏记一条更糟。
     */
    @Override
    public int maxRounds() {
        return 2;
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        List<Map<String, Object>> rows = rowsOf(arguments);
        if (rows.isEmpty()) {
            return "您说的是哪一条呀？";
        }
        // 把候选念出来：他不认字、也未必记得自己屏幕上摆着哪几条，
        // 而这一问正是他唯一一次能听见"系统认为有这几条"的机会
        String labels = rows.stream()
                .map(row -> "「" + labelOf(row) + "」")
                .collect(Collectors.joining("、"));
        return "您说的是" + labels + "里的哪一条？还是说全都吃了？";
    }

    @Override
    public String giveUpMessage() {
        // 必须有明确否定：不能让他以为这几条记上了。同时给两条最好走的出路 ——
        // 「第一个吃了」比让他重说整件事容易得多，「全都吃了」更省事
        return "这几样我没敢替您记，怕记错了；您想好了说一句「第一个吃了」，或者「全都吃了」就行";
    }

    /** 他说的是不是「全都吃了」 */
    static boolean isAllAnswer(String text) {
        return text != null && ALL_ANSWER.matcher(text).find();
    }

    /** 已经选中了至少一条 */
    private static boolean hasPicked(Map<String, Object> arguments) {
        return !idsOf(arguments, PLAN_IDS).isEmpty() || !idsOf(arguments, REMINDER_IDS).isEmpty();
    }

    /**
     * 把选中的那几条写回参数：用药行给 {@link #PLAN_IDS}、提醒行给 {@link #REMINDER_IDS}，
     * 两者互不干扰（一个窗里可能同时摆着用药计划和语音建的提醒）。
     * <p>
     * <b>为什么是 public</b>：编排器那边"屏幕上只剩一条"时也要写同一组键，
     * 而且返回给老人的话术就靠它。两处各写一份的话，迟早一处写 {@code planId} 一处写
     * {@code planIds}，而工具侧只认其中一个 —— 那种分叉不会报错，只会静默地一条都不销。
     */
    public static void putIds(Map<String, Object> arguments, List<Map<String, Object>> rows) {
        List<Long> planIds = new ArrayList<>();
        List<Long> reminderIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Long planId = longOf(row.get("planId"));
            if (planId != null) {
                planIds.add(planId);
                continue;
            }
            Long reminderId = longOf(row.get("reminderId"));
            if (reminderId != null) {
                reminderIds.add(reminderId);
            }
        }
        arguments.put(PLAN_IDS, planIds);
        arguments.put(REMINDER_IDS, reminderIds);
    }

    /**
     * 老人这一句指着候选里的哪几条。
     * <p>
     * 三种认法，都是老人照着屏幕能说出来的：<b>序号</b>（「第一个」）、
     * <b>药名</b>（「阿司匹林那条」）、<b>时段</b>（「早上那条」）。
     * 药名用包含匹配（他只会念出名字里的一截），所以可能命中不止一条 ——
     * 那正是调用方要判断"唯不唯一"的地方。
     */
    private static List<Map<String, Object>> matchRows(List<Map<String, Object>> rows, String text) {
        List<Map<String, Object>> hits = new ArrayList<>();

        // ① 序号：他照着屏幕念「第一个」「第二条」——屏幕上确实排着号
        Optional<Integer> index = ScreenOrdinalResolver.resolve(text, rows.size());
        if (index.isPresent()) {
            hits.add(rows.get(index.get() - 1));
            return hits;
        }

        // ② 药名
        for (Map<String, Object> row : rows) {
            String name = textOf(row, "drugName");
            if (!name.isEmpty() && (text.contains(name) || name.contains(text.trim()))) {
                hits.add(row);
            }
        }
        if (!hits.isEmpty()) {
            return hits;
        }

        // ③ 时段
        String slot = ReminderTimeResolver.slotBySpokenLabel(text);
        if (slot != null) {
            for (Map<String, Object> row : rows) {
                if (slot.equals(textOf(row, "timeSlot"))) {
                    hits.add(row);
                }
            }
        }
        return hits;
    }

    /** 行上念给老人听的那一句（「阿司匹林肠溶片（早上）」这样，由工具侧拼好） */
    private static String labelOf(Map<String, Object> row) {
        String label = textOf(row, "label");
        return label.isEmpty() ? "这一条" : label;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(Map<String, Object> arguments) {
        Object raw = arguments == null ? null : arguments.get(DOSE_ROWS);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                rows.add((Map<String, Object>) map);
            }
        }
        return rows;
    }

    /**
     * 从参数里取一串 id。
     * <p>
     * <b>为什么是 public</b>：读它的有两个地方，一个在 {@code service.ai}（草稿自己），
     * 一个在 {@code service.ai.impl}（工具执行时按这几个 id 去落库、补话术）。
     * 两边必须认同一份解析，否则会出现"草稿写进去的格式工具读不出来"这种静默失败。
     */
    public static List<Long> idsOf(Map<String, Object> arguments, String key) {
        Object raw = arguments == null ? null : arguments.get(key);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (Object item : list) {
            Long id = longOf(item);
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static Long longOf(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String textOf(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
