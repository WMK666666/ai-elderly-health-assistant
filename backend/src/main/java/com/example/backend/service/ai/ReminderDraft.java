package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 「医生开的药、每天晚饭后一袋」那件半成品的槽位草稿：缺的是<b>疗程有多长</b>。
 *
 * <p><b>为什么这一项要问、而不是留空：</b>留空在工具侧表示「一直重复、没有结束日」，
 * 而医生说「先吃一周」时老人心里是有数的。不问清就按「一直吃」排下去，
 * 七天后他还会每天被提醒一次——他不会觉得那是"疗程满了"，只会觉得系统乱响。
 * 反过来，硬编一个 7 天更糟：那是替医生定疗程。
 *
 * <p><b>为什么问得出结果比问得准更重要：</b>问法里直接把出路说给老人听
 * （「一直吃的话，就说『一直吃』」）。他答「不知道」「医生没说」是真实且常见的情况，
 * 这时必须让流程能收尾——否则三轮追问之后整件事被丢掉，他得从头说一遍。
 * 收尾的方式是记一个 {@link #INDEFINITE_FLAG}：<b>不设结束日，按「每天」继续</b>
 * （「每天」这个词是他自己说的，追问只是为了收窄疗程；收不到就回到它的字面意思）。
 *
 * <p>这个标记只活在半成品里，<b>不落库也不参与业务判断</b>：
 * 工具那边看到 {@code durationDays} 为空就当「一直重复」处理，
 * 所以它唯一的作用是让「已经问过了」这件事有地方记。
 */
@Component
public class ReminderDraft implements SlotDraft {

    /** 工具名。与 {@code AiToolServiceImpl} 里注册的那一个必须一致 */
    public static final String TOOL_NAME = "create_reminder";

    /** 唯一要问的槽位：疗程天数 */
    public static final String DURATION_SLOT = "durationDays";

    /**
     * 「已经问过疗程、老人答不出来了」的标记。
     * <p>
     * 不落库：它只影响追问环节的判断（{@link #missing} 看到它就闭嘴）。
     * 名字刻意不叫 {@code durationDays=0} 之类——用数值当哨兵，早晚会有人拿它去算日期。
     */
    static final String INDEFINITE_FLAG = "repeatIndefinite";

    /**
     * 老人答不出疗程的各种说法。
     * <p>
     * 收得比较宽（含「看情况」「吃完为止」）：这些都是<b>真实且合理的回答</b>，
     * 而他本来就没义务知道医生打算开多久。判不出来的后果是再问一轮，
     * 三轮问完就直接把这件提醒丢掉——比不排提醒还糟，因为他以为排上了。
     */
    private static final Pattern UNKNOWN_DURATION = Pattern.compile(
            "(不知道|不清楚|说不清|说不准|说不上|没准|医生没说|大夫没说|没告诉我|没说过"
                    + "|忘了|没记住|记不清|记不住|看情况|不用了就不吃|好了就不吃|好了为止"
                    + "|吃到好|吃完为止|吃完就不|没有了就不)");

    @Override
    public String toolName() {
        return TOOL_NAME;
    }

    /**
     * 这句像不像在回答「要吃几天」。
     * <p>
     * 认三种：一个天数（「七天」「一个星期」「半个月」）、一句「一直吃」、
     * 一句「不知道/医生没说」。第三种最容易被漏——只认数字的话，
     * 老人答「不知道」会被判成答非所问，半成品当场丢掉，他再说什么都接不回去了。
     */
    @Override
    public boolean looksLikeAnswer(String text) {
        String raw = text == null ? "" : text;
        return DrugBoxSlotParser.parse(raw).durationDays() != null
                || ReminderTimeResolver.saysLongTerm(raw)
                || UNKNOWN_DURATION.matcher(raw).find();
    }

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        String raw = text == null ? "" : text;

        // 天数优先：「不知道」之后又改口说「七天」时，以后者为准
        Integer days = DrugBoxSlotParser.parse(raw).durationDays();
        if (days != null) {
            merged.put(DURATION_SLOT, days);
            merged.remove(INDEFINITE_FLAG);
            return merged;
        }
        if (ReminderTimeResolver.saysLongTerm(raw) || UNKNOWN_DURATION.matcher(raw).find()) {
            merged.put(INDEFINITE_FLAG, true);
        }
        return merged;
    }

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        if (!isRepeating(arguments)) {
            // 只说了一次的事没有疗程可问（「1 小时后提醒我吃药」不需要问吃到哪天）
            return List.of();
        }
        if (arguments == null) {
            return List.of(DURATION_SLOT);
        }
        if (arguments.get(DURATION_SLOT) != null) {
            return List.of();
        }
        return Boolean.TRUE.equals(arguments.get(INDEFINITE_FLAG))
                ? List.of()
                : List.of(DURATION_SLOT);
    }

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        if (!DURATION_SLOT.equals(slot)) {
            return "还有一点我没记全，您再说说这件事。";
        }
        Object drug = arguments == null ? null : arguments.get("drugName");
        String name = drug == null ? "" : String.valueOf(drug).trim();
        String subject = name.isEmpty() ? "这个药" : "「" + name + "」";
        // 把出路一起说给老人听：他答不出天数时得有话可说，否则只能沉默（然后被当成答非所问丢掉）
        return subject + "要吃几天呀？想吃几天说个天数就行；要一直吃，就说「一直吃」。";
    }

    /**
     * 这条提醒是不是会重复（每天，或每 N 天）。
     * <p>
     * 「每 N 天」也要追问疗程：医生说「三天吃一次、先吃两周」时，疗程结束日之前他都会按这个吃法继续被提醒，
     * 而老人心里那句「吃两周」是有数的——把它问出来，比让他两周后自己发现强。
     * <p>
     * 除了 schema 约定的 {@code daily}，也认中文词：规则层算好参数传下来时一定是 {@code daily}，
     * 而模型偶尔会把「每天」原样填进这个字段。判据与工具侧、确认话术共用
     * {@link ReminderTimeResolver#repeatDaysOf} —— 同一条说法分三处判，迟早一处认一处不认。
     */
    private boolean isRepeating(Map<String, Object> arguments) {
        if (arguments == null) {
            return false;
        }
        String repeat = String.valueOf(arguments.get("repeat") == null ? "" : arguments.get("repeat")).trim();
        return ReminderTimeResolver.repeatDaysOf(repeat, String.valueOf(
                arguments.get("content") == null ? "" : arguments.get("content"))) != null;
    }
}
