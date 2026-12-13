package com.example.backend.service.ai;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 提醒时间的口语换算：把老人说的「晚饭后」「睡前」落成钟点，并处理「每天」的首次时刻。
 *
 * <p><b>为什么要有这一层：</b>{@code elder_reminder} 存的是绝对时刻，而老人说时间用的是
 * 生活节律（「晚饭后」），不是钟点。此前只有两条路能落到绝对时刻——
 * 「X 小时后」和「几点几分」——「晚饭后」两边都接不住，只能指望模型猜一个钟点，
 * <b>而模型猜出来的数没有任何人能核对</b>（规则层至少是确定的）。
 * 换了这一层，最坏情况也只是把 18:00 排早了一小时，而确认话术会念出「每天下午 6:00」，
 * 老人当场就能改口说「七点」。
 *
 * <p><b>时钟与医生开的药的关系：</b>三餐前后的钟点取的是普遍作息（早饭 07:00/08:00、
 * 午饭 12:00/12:30、晚饭 17:30/18:00、睡前 21:00），刻意与
 * {@code ProgressiveReminderServiceImpl} 的四档时刻（08:00/12:00/18:00/21:00）对齐口径，
 * 免得同一个「早饭后」在用药日历和提醒里指向两个不同的时间。
 *
 * <p><b>三个调用方，所以必须只有一份：</b>{@link RuleIntentResolver}（离线时也能建提醒）、
 * {@code AiToolServiceImpl}（落库前算首次时刻）、{@link WriteActionPolicy}（念给老人核对）。
 * 各写一份的话，「每天」的首次时刻在一处是今天、另一处是明天，老人会听到两句不一样的话。
 */
public final class ReminderTimeResolver {

    /**
     * 「老人嘴里的时段词」词表 —— {@link #slotBySpokenLabel} 与 {@link #withoutSlotWords}
     * <b>共用这一份</b>。同一条说法分两处判，迟早一处认一处不认（这个项目栽过好几次）。
     */
    private static final List<String> BEFORE_BED_WORDS =
            List.of("睡前", "临睡", "睡觉前", "上床前", "临睡之前");
    private static final List<String> MORNING_WORDS =
            List.of("早上", "早晨", "清晨", "一早", "上午");
    private static final List<String> NOON_WORDS = List.of("中午", "晌午", "下午");
    private static final List<String> EVENING_WORDS = List.of("晚上", "夜里", "夜间", "晚间", "傍晚");

    /**
     * 口语时段 → 当天钟点。
     * <p>
     * <b>顺序有意义：长说法必须排在短说法之前。</b>匹配用的是「包含」，
     * 若「晚上」排在「晚饭前」前面，「晚饭前吃药」就会被当成「晚上吃药」而排到 18:00
     * （差半小时看着不多，但老人正是拿这个去核对饭点的）。
     * <p>
     * 刻意<b>不收光杆的「饭前」「饭后」</b>：老人说「饭后吃药」时没说哪一顿，
     * 猜一个具体钟点等于替他做决定；这种留给模型，它会结合上下文问或选。
     */
    private static final Map<String, LocalTime> COLLOQUIAL_SLOTS;

    static {
        Map<String, LocalTime> slots = new LinkedHashMap<>();
        slots.put("早饭前", LocalTime.of(7, 0));
        slots.put("早餐前", LocalTime.of(7, 0));
        slots.put("早晨", LocalTime.of(7, 0));
        slots.put("早饭后", LocalTime.of(8, 0));
        slots.put("早餐后", LocalTime.of(8, 0));
        slots.put("早上", LocalTime.of(8, 0));
        slots.put("上午", LocalTime.of(9, 0));
        slots.put("午饭前", LocalTime.of(11, 30));
        slots.put("午餐前", LocalTime.of(11, 30));
        slots.put("中午", LocalTime.of(12, 0));
        slots.put("午饭后", LocalTime.of(12, 30));
        slots.put("中饭后", LocalTime.of(12, 30));
        slots.put("午餐后", LocalTime.of(12, 30));
        slots.put("晚饭前", LocalTime.of(17, 30));
        slots.put("晚餐前", LocalTime.of(17, 30));
        slots.put("晚饭后", LocalTime.of(18, 0));
        slots.put("晚餐后", LocalTime.of(18, 0));
        slots.put("晚上", LocalTime.of(18, 0));
        slots.put("睡觉前", LocalTime.of(21, 0));
        slots.put("临睡前", LocalTime.of(21, 0));
        slots.put("上床前", LocalTime.of(21, 0));
        slots.put("睡前", LocalTime.of(21, 0));
        COLLOQUIAL_SLOTS = Collections.unmodifiableMap(slots);
    }

    /** 老人话里的「每天」。只收他真说得出口的那几种措辞 */
    private static final Pattern DAILY_WORD =
            Pattern.compile("(每天|每日|天天|每晚|每个晚上|往后每天)");

    /**
     * 「每 N 天」的 N —— <b>只认 2 和 3</b>。
     * <p>
     * 为什么只有这两档：它们是医生说「两天吃一次」「三天吃一次」时会真说出口的词
     * （药箱下拉框 2026-09-23 定案：除 每日一~四次 / 睡前 之外只留这两档）。
     * 再往下认「四天一次」「一周两次」，代价是把「后天」「下一个周四」这类
     * 含数字的句子也接成间隔嘱托——宁可不认，让模型去问，也不替他定一个吃法。
     */
    private static final List<String> INTERVAL_THREE_WORDS =
            List.of("三天", "三日", "隔两天", "隔二天", "隔两日", "隔二日");
    private static final List<String> INTERVAL_TWO_WORDS =
            List.of("两天", "两日", "隔天", "隔日", "隔一天", "隔一日", "每隔一天");

    /**
     * 「三天后」「两天以后」这类是一次性的未来点，<b>不是</b>「每三天一次」。
     * <p>
     * 少了这一条，「三天后提醒我去复诊」会被记成每三天响一次的疗程 ——
     * 他那天复查一次就再也不用去了，却要三天被叫一次，直到他自己发现取消。
     */
    private static final Pattern DAYS_LATER = Pattern.compile("[两二三二2-3]天(?:之?后|以后|之後)");

    /**
     * 「两天吃一次」这类<b>间隔短语</b> —— 用来从句子里<b>摘掉</b>。
     * <p>
     * 为什么需要摘：疗程天数、用药频率这些槽位都是「看见 N 天就收」的，
     * 而「两天吃一次，先吃两周」里第一个「两天」是间隔、第二个「两周」才是疗程。
     * 不摘掉前者，第一个数会被当成疗程——于是「吃 2 天」比「每 2 天」还短，
     * 末次时刻就是第一次，这条疗程吃一顿就结束了（实测：2026-09-23 说这句话，
     * 确认话术念的是「就先记 2 天」）。
     */
    private static final Pattern INTERVAL_PHRASE = Pattern.compile(
            "(?:每隔两天|每隔三天|隔两天|隔二天|隔两日|隔二日|隔一天|隔一日|隔天|隔日|两天|两日|三天|三日)"
                    + "[^，。；,;]{0,6}?(?:一次|1次|回)"
                    // 「三天后复诊」是一次性的未来点，同样不该被读成疗程
                    + "|[两二三二2-3]天(?:之?后|以后|之後)");

    /** 抹掉句子里的间隔短语，剩下的才交给「疗程天数」这类槽位去读 */
    public static String withoutIntervalPhrase(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return INTERVAL_PHRASE.matcher(text).replaceAll("");
    }

    private ReminderTimeResolver() {
    }

    /** 这句话是不是在说「每天都要」 */
    public static boolean saysDaily(String text) {
        return text != null && DAILY_WORD.matcher(text).find();
    }

    /**
     * 话里的「每 N 天」是几天：<b>2 / 3 / null（没说间隔）</b>。
     * <p>
     * 「隔<b>两</b>天」必须排在「两天」之前：它里面就含「两天」这一截，
     * 判反了把"三天一次"记成"两天一次"——老人会在不该吃药的那天被叫去吃药。
     * <p>
     * 认不出返回 {@code null} 而不是 1：<b>「没说间隔」和「每天」是两回事</b>。
     * 返回 1 会让「后天提醒我」这类句子被当成每天重复，而返回 null 只是让它保持原样。
     */
    public static Integer intervalDaysOf(String text) {
        if (text == null || text.isEmpty() || DAYS_LATER.matcher(text).find()) {
            return null;
        }
        if (containsAny(text, INTERVAL_THREE_WORDS)) {
            return 3;
        }
        return containsAny(text, INTERVAL_TWO_WORDS) ? 2 : null;
    }

    /**
     * 这条提醒的重复步长 —— <b> null=只提醒一次，1=每天，≥2=每 N 天 </b>。
     * <p>
     * 工具侧（{@code AiToolServiceImpl}）、确认话术（{@link WriteActionPolicy}）、
     * 槽位追问（{@link ReminderDraft}）、离线规则（{@link RuleIntentResolver}）四处都要判它，
     * 所以必须只有这一个实现：各写一份的话，会出现"确认时念的是每天、落库却是每 3 天"
     * 这种老人听得出来、却无从改口的偏差。
     *
     * @param repeat     工具参数里的 {@code repeat}（{@code none/daily/interval} 或老人原话）
     * @param otherTexts 兜底要扫的话（正文 / 时刻串）：模型有时把「每天」留在这些地方而不填 repeat
     */
    public static Integer repeatDaysOf(String repeat, String... otherTexts) {
        String field = repeat == null ? "" : repeat.trim();
        if (!field.isEmpty()) {
            Integer fromField = readRepeatDays(field);
            // repeat 填的是 {@code interval} 这个不带天数的枚举名时，模型常常把天数留在正文里
            // （「两天提醒我吃一次」→ repeat=interval，「两天」只在正文里）。
            // 只在<b>枚举名这一种情形</b>下去找：放宽到「填了中文词也算」的话，
            // 一条每天提醒的正文里出现「吃两天份的药」就会被翻成每 2 天——那是凭空改吃法。
            if ("interval".equalsIgnoreCase(field)) {
                for (String text : otherTexts) {
                    Integer days = intervalDaysOf(text);
                    if (days != null) {
                        return days;
                    }
                }
            }
            return fromField;
        }
        for (String text : otherTexts) {
            Integer days = readRepeatDays(text);
            if (days != null) {
                return days;
            }
        }
        return null;
    }

    private static Integer readRepeatDays(String words) {
        if (words == null || words.isEmpty() || "none".equalsIgnoreCase(words)) {
            return null;
        }
        Integer interval = intervalDaysOf(words);
        if (interval != null) {
            return interval;
        }
        if (saysDaily(words) || "daily".equalsIgnoreCase(words) || "interval".equalsIgnoreCase(words)) {
            return 1;
        }
        return null;
    }

    /**
     * 对着老人念的那个重复词：{@code null}→空串、1→「每天」、N→「每 N 天」。
     * <p>
     * 必须从这里取而不是各处拼字符串：确认话术、工具回话、老人端角标上写的是同一个东西，
     * 写两遍就会出现「确认时说每 3 天、落完库回话说每天」。
     */
    public static String repeatWord(Integer repeatDays) {
        if (repeatDays == null) {
            return "";
        }
        return repeatDays <= 1 ? "每天" : "每 " + repeatDays + " 天";
    }

    /**
     * 话里有没有「没有结束日」的说法（「一直吃」「长期」）。
     * <p>
     * 委托 {@link DrugBoxSlotParser}：那个判断只该有一份，否则「长期」在药箱里是「没有结束日期」、
     * 在提醒里却可能被当成「没说疗程」而反复追问老人。
     */
    public static boolean saysLongTerm(String text) {
        return DrugBoxSlotParser.saysLongTerm(text);
    }

    /**
     * 从话里认出口语时段对应的钟点。认不出返回 null（<b>不猜</b>）。
     */
    public static LocalTime colloquialSlot(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, LocalTime> entry : COLLOQUIAL_SLOTS.entrySet()) {
            if (text.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 用药日历的时段（morning / noon / evening / before_bed）→ 提醒钟点。
     * <p>
     * 用在「老人改了吃法之后，把那条每天提醒挪到新的时段」：日历记的是时段，
     * 而 {@code elder_reminder} 存的是绝对时刻，两边得有个一致的换算。
     * 取各时段最典型的那一个钟点，与上面 {@link #COLLOQUIAL_SLOTS} 的关键值保持一致
     * （早饭后 08:00、中午 12:00、晚饭后 18:00、睡前 21:00）——两处不一致的话，
     * 老人改完吃法会看到提醒落在跟他说法对不上的时刻上。
     */
    public static LocalTime ofTimeSlot(String timeSlot) {
        if (timeSlot == null) {
            return null;
        }
        return switch (timeSlot) {
            case DrugBoxSlotParser.MORNING -> LocalTime.of(8, 0);
            case DrugBoxSlotParser.NOON -> LocalTime.of(12, 0);
            case DrugBoxSlotParser.EVENING -> LocalTime.of(18, 0);
            case DrugBoxSlotParser.BEFORE_BED -> LocalTime.of(21, 0);
            default -> null;
        };
    }

    /**
     * 时段 → 对着老人说的那个词（「改成吃法」的回话里要用）。
     * <p>
     * 不复用 {@link #COLLOQUIAL_SLOTS} 的键：那是给老人说的词去反查钟点的表，
     * 同一个钟点挂着「晚饭后」「晚上」好几个说法，反着查会随实现顺序飘。
     */
    public static String slotLabel(String timeSlot) {
        String label = labelOf(timeSlot);
        return label == null ? "新时间" : label;
    }

    /**
     * 这个时段词认不认得 —— 决定它能不能念给老人听。
     * <p>
     * 为什么要单独判：{@link #slotLabel} 对认不出的值返回「新时间」，
     * 那句话是给「新排的提醒」用的，直接塞进确认话术会念成「您晚上那次已经吃过了吗」
     * 这种自相矛盾的话。认不出就不念，一个字都不编。
     */
    public static boolean isKnownSlot(String timeSlot) {
        return labelOf(timeSlot) != null;
    }

    private static String labelOf(String timeSlot) {
        if (timeSlot == null) {
            return null;
        }
        return switch (timeSlot) {
            case DrugBoxSlotParser.MORNING -> "早上";
            case DrugBoxSlotParser.NOON -> "中午";
            case DrugBoxSlotParser.EVENING -> "晚上";
            case DrugBoxSlotParser.BEFORE_BED -> "睡前";
            default -> null;
        };
    }

    /**
     * 老人嘴里说的时段 → 计划行上的时段。<b>按 {@link #slotLabel} 的显示词反查。</b>
     * <p>
     * <b>为什么不能复用 {@link DrugBoxSlotParser#inferTimeSlots}</b>：那是<b>排程</b>口径，
     * 里面刻意把「晚上」归到<b>睡前</b>（为了和前端 {@code AddToPlanModal} 的推荐一致，
     * 见那里的说明）。而老人指着屏幕说「<b>晚上</b>那次我吃了」时，他指的是标签写着
     * 「晚上」的那一行 —— 那是 {@code evening}。拿排程口径去销账，「晚上」会算成
     * {@code before_bed}，一行都对不上，于是本该销掉的那顿报「认不准」。
     * <p>
     * 2026-09-22 少爷实测（「我晚上的阿司匹林肠溶片已经吃了」→「还有多份药没确认」）踩的就是这个：
     * 规则层当时压根没往上带时段。
     * <p>
     * <b>说不清就不猜</b>：一个时段词都没说、或者同时说了两个（「早上晚上」）→ 返回 {@code null}，
     * 由上层去问老人，而不是替他挑一个（挑错等于把另一顿的药销错账）。
     */
    public static String slotBySpokenLabel(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        // 「睡前」「临睡」最具体：与「晚上」同时出现时（「晚上睡前吃」）以它为准
        if (containsAny(text, BEFORE_BED_WORDS)) {
            return DrugBoxSlotParser.BEFORE_BED;
        }
        boolean morning = containsAny(text, MORNING_WORDS);
        boolean noon = containsAny(text, NOON_WORDS);
        boolean evening = containsAny(text, EVENING_WORDS);
        if ((morning ? 1 : 0) + (noon ? 1 : 0) + (evening ? 1 : 0) != 1) {
            return null;
        }
        if (morning) {
            return DrugBoxSlotParser.MORNING;
        }
        if (noon) {
            return DrugBoxSlotParser.NOON;
        }
        return DrugBoxSlotParser.EVENING;
    }

    /**
     * 这一句里<b>提到了哪几顿</b>（可能不止一个），按「早 → 中 → 晚 → 睡前」的顺序返回。
     * <p>
     * <b>与 {@link #slotBySpokenLabel} 的分工</b>：那个答的是「他指的是<b>哪一顿</b>」，
     * 说不清（一个都没说、或同时说了两个）就返回 {@code null}，由上层去问老人——
     * 销账那种场景下挑错一顿就是销错账。而这里答的是「他这句话里<b>出现了</b>哪几个时段」，
     * 一次出现两三个正是要的结果：老人排疗程时会一口气说完「早上和晚上都吃」（#49）。
     * 两件事都不该由另一件顶替，所以两份判据各自留着，但<b>词表共用上面那四个常量</b>。
     * <p>
     * 「睡前」优先于「晚上」：与 {@code slotBySpokenLabel} 同一条口径——
     * 老人说「晚上睡前吃」时，他要的是睡前那一顿，不是两顿。
     */
    static List<String> mentionedSlots(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        boolean beforeBed = containsAny(text, BEFORE_BED_WORDS);
        List<String> slots = new java.util.ArrayList<>();
        if (containsAny(text, MORNING_WORDS)) {
            slots.add(DrugBoxSlotParser.MORNING);
        }
        if (containsAny(text, NOON_WORDS)) {
            slots.add(DrugBoxSlotParser.NOON);
        }
        // 「晚上睡前」只算睡前那一顿：睡前是更具体的说法
        if (containsAny(text, EVENING_WORDS) && !beforeBed) {
            slots.add(DrugBoxSlotParser.EVENING);
        }
        if (beforeBed) {
            slots.add(DrugBoxSlotParser.BEFORE_BED);
        }
        return slots;
    }

    /**
     * 把句子里的时段词摘掉，剩下的交给药名解析。
     * <p>
     * <b>为什么要这一手</b>：老人答「早上吃什么药」时爱说整句「<b>早上</b>吃阿司匹林肠溶片」，
     * 而整句过不了药名闸（句首顶着时间词），于是那一顿被当成没答上来。
     * 摘掉时段词之后剩的「吃阿司匹林肠溶片」是标准形状，药名就出来了。
     * <p>
     * 词表就是 {@link #slotBySpokenLabel} 用的那一份 —— 同一条说法分两处判，
     * 迟早一处认一处不认（这个项目栽过好几次）。
     */
    public static String withoutSlotWords(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        for (List<String> words : List.of(BEFORE_BED_WORDS, MORNING_WORDS, NOON_WORDS, EVENING_WORDS)) {
            for (String word : words) {
                out = out.replace(word, "");
            }
        }
        return out;
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 首次该响的时刻。
     * <p>
     * 与一次性提醒<b>刻意不同</b>：老人 20:00 说「每天晚饭后提醒我吃药」，今天的 18:00 已经过了——
     * 一次性提醒这时该报错让他再说一遍（可能是他说错了时间），
     * 但他说的是「每天」，把第一次摆到明天是这句话唯一的自洽读法，不是猜时间。
     * 若连这点都不做，老人会收到一句「提醒时间已经过去了」，然后以为这个功能坏了。
     *
     * @param daily 是不是每天重复
     */
    public static LocalDateTime firstOccurrence(LocalDateTime remindAt, boolean daily,
                                                LocalDateTime now) {
        if (remindAt == null || now == null || !daily) {
            return remindAt;
        }
        return remindAt.isAfter(now) ? remindAt : remindAt.plusDays(1);
    }
}
