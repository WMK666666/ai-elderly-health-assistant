package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「医生说这盒药从明天吃到下周三，一天两次，早上和晚上，一次一片」那件半成品的槽位草稿（#49，2026-09-24）。
 *
 * <p><b>为什么是独立一件工具、而不是给「加入用药日历」补几个槽</b>：
 * 两件事的<b>主语不同</b>——「加入用药日历」的主语是<b>哪一天</b>（今天/明天，
 * 一天里好几盒药各吃什么），本件的主语是<b>哪一盒药</b>（一段日子 + 一天几顿）。
 * 塞进同一个工具，模型每回都得先猜"他是在说排一天、还是在说排一个疗程"，
 * 猜错的表现就是<b>静默按一天办</b>：老人说的是一周的药，日历上只排了明天一天。
 * 两条路要问的话、能不能并的槽、放弃时说什么也都不一样。
 *
 * <p><b>固定的五步（少爷定的顺序，2026-09-24）：</b>
 * <ol>
 *   <li>从哪天起；</li>
 *   <li>吃到哪天（含「一直吃」这条出路）；</li>
 *   <li>一天几次（话里带上「隔天吃一次」——那也是常见吃法，别让它没处说）；</li>
 *   <li><b>哪几顿</b>：早上、中午、晚上、睡前让他挑。一天两次可能是早上+晚上，
 *       也可能是中午+晚上，<b>只有他知道</b>——按「每日两次」硬推成早上+晚上就是替他决定，
 *       提醒会响在不对的时刻，而他不认字、不会改，只会把提醒关掉；</li>
 *   <li>一次吃多少。</li>
 * </ol>
 * 问完把这五样<b>整段念一遍</b>让他核对（见 {@link #confirmQuestion}）。
 *
 * <p><b>「凑够就停」</b>：第 3 步说了几次，第 4 步就只收几顿——收到数就往下走，
 * 不再追着问剩下两顿吃不吃。反过来，<b>凑不够就不排</b>：缺的这几顿是
 * {@link #blocking} 里的，问过一遍仍是空的就当场收手、并说清这事没办成
 * （见 {@link #giveUpMessage}）——他以为排上了却等不到响声，比明说没排更糟。
 *
 * <p><b>他一句里说全了就直接收</b>：老人常常一口气说完（「从明天起吃两周，
 * 一天两次，早上晚上各一片」），这时五步一步都不用问，直接进回念。
 * 追问是补缺的，不是必须走的仪式。
 *
 * <p><b>无状态</b>（{@link SlotDraft} 的硬要求）：本类不查库、不存东西，
 * 半成品存在 {@link PendingActionStore} 里。
 */
@Component
public class DrugCourseDraft implements SlotDraft {

    /** 工具名（与 {@code AiToolServiceImpl} 注册的一致） */
    public static final String TOOL = "create_drug_course";

    /** 从哪天起（{@code yyyy-MM-dd}） */
    public static final String SLOT_START = "startDate";

    /** 吃到哪天（{@code yyyy-MM-dd}），或 {@link #FOREVER} */
    public static final String SLOT_END = "endDate";

    /** 一天几次 */
    public static final String SLOT_FREQ = "frequency";

    /** 一次吃多少 */
    public static final String SLOT_DOSAGE = "dosage";

    /**
     * 「次数与他点的顿数对不上」这一问。
     * <p>
     * 为什么单列一个槽：老人说「一天两次」却点了三顿（早上、中午、晚上）——这是
     * <b>他自己矛盾了</b>，不是我们能替他决定的。次数不只决定问几句：
     * 缺药预警的「还能吃几天」、家属周报都拿它算数，猜错一次那两个数一起错。
     * 所以当面问一句「到底哪两顿」，比按哪一头办都稳（少爷 2026-09-24 拍板）。
     */
    public static final String SLOT_RECONCILE = "slotCountMismatch";

    /**
     * 「一直吃」要当面跟他核一次的那一问（#51 真机 e2e 挖出，2026-09-24 少爷让加的）。
     * <p>
     * 实测：老人说「医生说这盒药先吃两个星期」，模型第一轮就把止日填成了
     * {@link #FOREVER}，草稿见止日不缺便跳过了第 2 步 —— 最后念给他听的是「一直吃」，
     * <b>他说的两个星期一个字都没剩下</b>。后果是两头的：药吃完了还在提醒他吃，
     * 而本来该停的日子没人告诉他。
     * <p>
     * 所以只要止日是「一直吃」、且<b>他本人还没认过这一句</b>，就当面问一次。
     * 他不认，就当没定 —— 这不是多余的一问：「一直吃」是这几个槽里唯一一个
     * <b>错了会一直错下去</b>的值（其余几项答错了，回念那一遍他还能听出来）。
     */
    public static final String SLOT_END_CONFIRM = "endForeverConfirm";

    /**
     * 止日这一项「他自己说过、认过了」的标记，只活在半成品里。
     * <p>
     * 为什么需要它：止日常常是<b>模型替他填的</b>（他压根没提吃到哪天），
     * 而"填了"与"他说了"在 {@code arguments} 里长得一模一样。
     * 没有这个标记，要么每次都多问一句（他明明说了"一直吃"还被问一遍），
     * 要么一次都不问（疗程长度被静默吃掉）。
     */
    static final String END_ACK_KEY = "endAcked";

    /**
     * 「哪几顿还没凑够」在 {@link #blocking} 里占的名字。
     * <p>
     * 它不是一个真的槽位（没有哪一句话专答它），只是一个<b>能被念出来、能被记进日志</b>的说法：
     * 缺的若是这一档，收场时要说的是「哪几顿没问全」，而不是笼统的「没问全」。
     */
    public static final String SLOT_SLOTS_NEEDED = "timeSlotsNeeded";

    /**
     * 三问的分组名（少爷 2026-09-26 拍板：五问折成三问，一次问五个老人记不住、问五次又太啰嗦）。
     * <p>
     * <b>「问几次」按组走，「缺什么」仍按细槽位报</b>——{@link #missing} / {@link #blocking}
     * 一个字都没动（铺行、放弃、回念读的全是细槽位），只在<b>开口问</b>的时候把同组的一次问全：
     * <ol>
     *   <li>{@link #GROUP_DATES}：从哪天起 + 吃到哪天（含「一直吃」那次确认）；</li>
     *   <li>{@link #GROUP_RX}：一天几次 + 一次多少；</li>
     *   <li>哪几顿——<b>仍逐顿问</b>：凑够次数就停，次数对不上还要重选，这个「凑个数」的性子
     *       跟另外两问不一样，合成一问反而要多兜一圈。</li>
     * </ol>
     * 分组名只活在追问链里（{@code PendingActionStore.askedSlot/askedSlots}），不落库。
     */
    public static final String GROUP_DATES = "courseDates";

    /** 「一天几次 + 一次多少」合成的那一问（见 {@link #GROUP_DATES}） */
    public static final String GROUP_RX = "courseRx";

    /**
     * 「药箱里这一盒现在记着的值」在参数里的键（少爷 2026-09-26：预填要把现值念一遍）。
     * <p>
     * <b>为什么要单独的键、而不直接预填进真槽位</b>：真槽位一填上，{@link #missing} 就空了，
     * 三个问题一个都不会问——而他要的恰恰是"念着现值逐个问要不要改"。
     * 所以现值单独放一份：问的时候念它，他答「不改」就把它抄进真槽位，答了新值就按新的算。
     * <p>
     * 由<b>入口那一侧</b>（{@code VoiceCommandService} 认出这是给已有安排加/改药时）写进来，
     * 本类不查库（{@link SlotDraft} 要求无状态）。
     */
    public static final String CUR_START_KEY = "curStartDate";

    /** 现值的止日（见 {@link #CUR_START_KEY}） */
    public static final String CUR_END_KEY = "curEndDate";

    /** 现值的频率（见 {@link #CUR_START_KEY}） */
    public static final String CUR_FREQ_KEY = "curFrequency";

    /** 现值的用量（见 {@link #CUR_START_KEY}） */
    public static final String CUR_DOSAGE_KEY = "curDosage";

    /** 现值的哪几顿，逗号分隔（见 {@link #CUR_START_KEY}） */
    public static final String CUR_SLOTS_KEY = "curTimeSlots";

    /** 有没有现值可念（药箱里这盒记着怎么吃）。没这个标记就按从零开始问 */
    public static final String HAS_CUR_KEY = "hasCurrentCourse";

    /**
     * 「日历里本来就有这一味药的安排」这一问（少爷 2026-09-26）。
     * <p>
     * <b>为什么要先问这一句、而不是直接进三问</b>：日历上同一味药只有一份日程（乙方案）。
     * 老人第二次说「帮我把这盒药排一下」时，系统分不清他是要<b>新建</b>还是<b>改已有的</b>——
     * 分不清就会闷头再排一遍，把他自己定过的吃法覆盖掉，而他不会知道、也没人会告诉他。
     * 所以先当面问一句，答「要改」才进三问，答「不改」就什么都不动。
     */
    public static final String SLOT_MODIFY_CONFIRM = "modifyExistingCourse";

    /** 入口预检发现「日历里还有这一味药待服的行」时，由 {@code VoiceCommandService} 写进参数 */
    public static final String EXISTING_KEY = "existingCourseEntry";

    /**
     * 药品库里的规范名（入口预检端出来的），只用来<b>念</b>。
     * <p>
     * 少爷 2026-09-26：「反问药名按两个都念」—— 他说的那两个字与系统认的这盒，
     * 只念一个都会漏：只念他说的，他听不出系统认的正是这盒；只念规范名，他刚说的那三个字像没被听懂。
     * <p>
     * 不覆盖 {@code drugName}：那个是"他说的"，确认话术、写库都读它。
     */
    public static final String DRUG_DISPLAY_KEY = "drugDisplayName";

    /** 他在那一问上说了「要改」的标记（说了才进三问） */
    static final String MODIFY_ACK_KEY = "modifyAcked";

    /**
     * 「您说的是 A、B、C，这几样都要加吗？」这一问（少爷 2026-09-26，任务 98）。
     * <p>
     * <b>为什么要先问这一句、而不是直接逐味问三问</b>：老人一句话报了三味药，系统认到的是三件
     * 各不相同的药，而它<b>没有任何机会在这之前核一次"我认对了吗"</b>——认错一味（例如把随口提到的
     * 旧药也算进来）就要白问三轮，而且他听完三味的三问、最后点头时才发现多了一样。
     * 先把认到的那几样整段念一遍，他一句「对」就把"认药"这件事核完了。
     * <p>
     * <b>与 {@link #SLOT_MODIFY_CONFIRM} 的分工</b>：那一问管「日历里本来就有，要不要改」，
     * 是<b>逐味</b>的事（推进到某一味时才发现它有安排）；这一问管「您报的这几样我认对了没有」，
     * 是<b>整批</b>的事，所以排在它前面。
     */
    public static final String SLOT_DRUG_LIST = "drugListConfirm";

    /** 入口认到的那几味药（有序）。念清单、算「这是第几样」都用它 */
    public static final String DRUG_LIST_KEY = "drugList";

    /** 他认过「这几样都要加」的标记。没有它就还停在「都要加吗」那一问上 */
    public static final String LIST_ACK_KEY = "drugListAcked";

    /**
     * 还没问完的药名队列，<b>队首就是正在问的这一味</b>（办成一味就把它从队首去掉，
     * 见 {@link #advanceToNextDrug}）。
     * <p>
     * 为什么队列里也留着「正在问的这一味」：这样「还有没有下一味」只需要看队里是不是还剩两味
     * （见 {@link #hasBatchQueue}）——不必再额外记一个"问到第几个"的下标，
     * 少一个可以和队列不同步的字段。
     */
    public static final String QUEUE_KEY = "drugQueue";

    /**
     * 他在那一问上说了「不改」时，记在起日那一格上的值。
     * <p>
     * 与 {@link #DECLINE} 同一个手法：起日一填上，{@link #missing} 就自然不再往下问，
     * 整条追问当场收尾。区别只在收尾话术——那个是「先不排了」，这个是
     * 「不动它，现在记着的是……」（见 {@link #keepMessage}）：他改的主意是"别动"，
     * 不是"别办"，说成没办成会让他以为被取消了。
     */
    public static final String KEEP = "keepExisting";

    /** 「一直吃、没有结束的日子」 */
    public static final String FOREVER = "forever";

    /**
     * 「他不排了」时记在起日那一格上的值。
     * <p>
     * 为什么要占住起日这一格、而不是另开一个标记：起日一填上，{@link #missing} 就自然
     * 不再往下问（后面几项都排它后面），整条追问当场收尾——不用再教流程"拒排时别问了"。
     * 值的来源见 {@link #DECLINE_WORDS}。
     */
    public static final String DECLINE = "declined";

    /** 他说的时长（天数）暂存在半成品里，用来跟着起日重算止日；不落库 */
    static final String DURATION_KEY = "courseDurationDays";

    /**
     * 「他话里说了先备着、暂时不吃」这个意思的传参名（#50）。
     * <p>
     * <b>为什么要在参数里传</b>：这句话说在<b>第一句</b>里（「帮我加一盒阿司匹林，一天两次，
     * 先备着不吃」），而模型的 schema 里没有这一栏——它只会照常规听见"一天两次"就把它当
     * 「他现在要吃」。于是 {@code add_medicine_box} 一路按"从今天开始吃"排上，
     * 第二天早上的提醒就响了，而他刚说完不吃。
     * <p>
     * 由 {@code VoiceCommandService} 在派发前认一次（与「哪一天」同一个位置、同一条理由），
     * 工具侧读到就<b>只记进药箱、不排提醒</b>。
     */
    public static final String DECLINE_KEY = "declinedToStart";

    /** 这一顿吃（工具侧的 schema 也用它当取值，所以要 public） */
    public static final String YES = "yes";

    /** 这一顿不吃 */
    static final String NO = "no";

    /**
     * 「次数说不出来」的标记，只活在半成品里、不落库也不参与业务判断。
     * <p>
     * 存在的唯一理由是让 {@link #missing} 能分清「这一项还没问过」与
     * 「问过了、他说不知道」——不然后者会被反复问同一句。写法照抄
     * {@link ReminderDraft#INDEFINITE_FLAG}：<b>不拿数值当哨兵</b>，
     * 否则早晚有人拿它去算日期。
     */
    static final String UNKNOWN_FREQ_FLAG = "frequencyUnknown";

    /** 待重选（次数与顿数对不上）的标记，同样只活在半成品里 */
    static final String RECONCILE_FLAG = "reconcileTimeSlots";

    /** 一顿一顿问的顺序：早 → 中 → 晚 → 睡前（与屏幕上的四个时段同序） */
    public static final List<String> SLOTS = List.of(
            DrugBoxSlotParser.MORNING, DrugBoxSlotParser.NOON,
            DrugBoxSlotParser.EVENING, DrugBoxSlotParser.BEFORE_BED);


    /**
     * 他明确说不排了的说法（#50 少爷给的词表）。
     * <p>
     * 命中它要**立刻收尾**：这类话是一种答复（「先备着」「暂时不吃」），
     * 不是答非所问——按「没听清」处理会反复追问同一句，而他刚才已经说得很清楚了。
     * <p>
     * <b>词表刻意收窄，两个坑：</b>
     * <ul>
     *   <li>「以后吃」「备用」这类<b>光杆词不算</b>——「以后吃两片」是在答用量，
     *       不是拒排。要连着说（「以后再吃」「留着备用」）才算；</li>
     *   <li>「不用排」这类词<b>只有在没点名哪一顿时才算</b>（见 {@link #declined}）——
     *       「晚上不用排」说的是那一顿不吃，抢到"整件事不排了"上，他就会白丢一整段疗程。</li>
     * </ul>
     */
    private static final List<String> DECLINE_WORDS = List.of(
            "暂时不吃", "暂时不打算吃", "暂时先不吃", "先不吃",
            "先备着", "先放着", "先不排", "不用排", "不着急吃", "不急吃",
            "以后再吃", "留着备用");

    /** 他在「是不是一直吃」那句上点头/改口的说法（见 {@link #confirmWord}） */
    private static final List<String> CONFIRM_WORDS = List.of(
            "对", "是", "嗯", "没错", "一直", "长期", "吃下去", "不停");

    /** 他答不出「一天几次」的说法 */
    private static final List<String> UNKNOWN_WORDS = List.of(
            "不知道", "不清楚", "说不清", "说不准", "没准", "忘了", "记不清", "记不住",
            "医生没说", "大夫没说", "没告诉我", "看情况", "随便", "你定");

    /**
     * 他答「这一项不用改」的说法（少爷 2026-09-26：预填之后要能答"改成…"、也能答"不改"）。
     * <p>
     * <b>只在「问的是某一组、且该组有现值」时才算答</b>（见 {@link #isKeepAnswer}）：
     * 从零开始排一个疗程时没有"现值"可谈，那时他说「就这样」多半是让我们别再问了，
     * 硬当成"保持默认"会凭空替他填一个没念过、也没定过的值。
     * <p>
     * 「对」「是」「好」这类<b>刻意不收</b>：那几个字太通用，收进来会把无关的话也认成"不用改"。
     */
    private static final List<String> KEEP_WORDS = List.of(
            "不改", "不用改", "别改", "不换", "不用变", "不用动", "不用调",
            "就这样", "保持", "原样", "照旧", "不折腾");

    /**
     * 他答「日历里已经有安排了，要我帮您修改吗」时说「要改」的说法。
     * <p>
     * <b>判据顺序要紧</b>：{@link #declinesModify} 先判。他答「不改」时也带着一个「改」字，
     * 顺序反了会把「不改」读成「要改」—— 于是系统以为他要改，问完三问就把原有安排覆盖了，
     * 而他刚说的恰恰是别动。
     */
    private static final List<String> MODIFY_WORDS = List.of(
            "要改", "改一下", "改一改", "修改", "调整", "要调", "改吧", "换一下", "改");

    /** 他在那一问上说「不改」的说法（比 {@link #KEEP_WORDS} 宽：这是"整件事别动"的关口） */
    private static final List<String> DECLINE_MODIFY_WORDS = List.of(
            "不改", "不用改", "不修改", "不用修改", "别改", "不用动", "不用调", "先不改",
            "不用了", "不用", "就这样", "保持", "算了吧", "不折腾");

    /**
     * 他在「这几样都要加吗」上点头的说法。
     * <p>
     * <b>为什么这里收得比别处宽、连「对」「好」都收</b>：那一问是个<b>是/否题</b>
     * （「都要加吗？」），而老人答是/否从来就是「对」「嗯」「好」「可以」这几个字。
     * 别处的槽位是开放式问题，收这几个字会把无关的话认成答案；这里是封闭式的，
     * 不收才是漏 —— 他答了「好」，系统回一句「我没听清」，那一问就永远问不完。
     * <p>
     * 长度卡在 8 以内，也是同一条理由的反面：长句里冒出来的「好」多半不是应答
     * （「我这两天睡得挺好」），短答才是。
     */
    private static final List<String> BATCH_YES_WORDS = List.of(
            "都要", "都加", "都排", "都弄", "全都", "都行", "加吧", "排吧",
            "对", "是", "嗯", "好", "行", "可以", "没错");

    /**
     * 他在这句上说不加的说法。<b>必须先判它、再判点头</b>（同 {@link #MODIFY_WORDS} 的教训：
     * 「不是」里也有一个「是」，「不加」里也有「加」）。
     * <p>
     * 「不用」「都先」这两类<b>刻意不收</b>：「都要，不用一个一个问了」里也有「不用」，
     * 收进来会把一次点头读成拒绝，于是他一连说三遍「都要」系统都当没听见。
     * 「先不」收：「先不加了」是该收的。
     */
    private static final List<String> BATCH_NO_WORDS = List.of(
            "不是", "不加", "不要", "不用了", "不用加", "不排", "别加", "先不", "算了",
            "不行", "不可以", "不好");

    /**
     * 他还没想好（「我想想」「等一下再说」）——<b>既不算都加、也不算不加</b>。
     * <p>
     * 为什么不并进"不加"里：这两件事下一步完全不同 ——「不加」当场收尾、什么都不动；
     * 「我再想想」该做的是把那一问原样再念一遍等他。
     * 而这两个词里又都带着 {@link #BATCH_YES_WORDS} 的字（「嗯，我想想」带「嗯」），
     * 所以必须在这两个判据<b>之前</b>先拦一道，否则他一句"我再想想"会被当成"都加"，
     * 系统接着就一项一项问下去了。
     */
    private static final List<String> HESITATE_WORDS = List.of(
            "想想", "考虑", "等一下", "等等", "待会儿", "一会", "回头再说");

    @Override
    public String toolName() {
        return TOOL;
    }

    // ── 缺什么 ───────────────────────────────────────────────────────────────

    @Override
    public List<String> missing(Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        // 他说了不排了（「先备着」）→ 一项都不用再问，直接带着这个结果去收尾。
        // 起日那一格一旦被他后来改口给的真实日期覆盖，这里就不再命中，追问照常继续
        if (DECLINE.equals(text(args, SLOT_START))) {
            return List.of();
        }
        // 他说「别动现有的安排」→ 同样一项都不用再问（见 KEEP 的说明）
        if (KEEP.equals(text(args, SLOT_START))) {
            return List.of();
        }
        // 一句话说了好几味药 → 先只问这一句：他点头才逐味往下问，不点头一个字都不动。
        // 排在下面「日历里已有安排」之前：先核「我认对了哪几味」，再谈"其中哪一味要改"——
        // 顺序反了就会出现「他还在纠我认错了药，我却在问其中一味的旧吃法」。
        if (isBatch(args) && !listAcked(args)) {
            return List.of(SLOT_DRUG_LIST);
        }
        // 日历里本来就有这一味药的安排 → 先只问这一句：他要改才进三问，不改就什么都不动
        if (Boolean.TRUE.equals(args.get(EXISTING_KEY))
                && !Boolean.TRUE.equals(args.get(MODIFY_ACK_KEY))) {
            return List.of(SLOT_MODIFY_CONFIRM);
        }
        List<String> miss = new ArrayList<>();

        // 顺序就是该问的顺序。前面几项没定，后面几项问了也白问——
        // 但「没定的那几项要不要一起问」不必在这里判断：追问流程问完第一个再算一遍。
        if (text(args, SLOT_START).isEmpty()) {
            miss.add(SLOT_START);
        }
        if (text(args, SLOT_END).isEmpty()) {
            miss.add(SLOT_END);
        }
        // 「一直吃」没经他的口 → 核一次（见 SLOT_END_CONFIRM 的说明）
        if (FOREVER.equals(text(args, SLOT_END)) && !Boolean.TRUE.equals(args.get(END_ACK_KEY))) {
            miss.add(SLOT_END_CONFIRM);
        }
        if (text(args, SLOT_FREQ).isEmpty()) {
            miss.add(SLOT_FREQ);
        }

        // 次数与顿数对不上：当面问一句，别再往下走
        if (Boolean.TRUE.equals(args.get(RECONCILE_FLAG))) {
            miss.add(SLOT_RECONCILE);
            return miss;
        }

        // 哪几顿：只把「还没表态的那些顿」列出来，凑够次数就不再问
        int need = neededSlots(args);
        if (need > 0 && pickedCount(args) < need) {
            for (String slot : SLOTS) {
                if (text(args, slot).isEmpty()) {
                    miss.add(slot);
                }
            }
        }

        if (text(args, SLOT_DOSAGE).isEmpty()) {
            miss.add(SLOT_DOSAGE);
        }
        return miss;
    }

    /**
     * 真正「缺了就排不了」的那几项。
     * <p>
     * 用量<b>不在</b>里面：药箱里「怎么吃」本来就允许空着（见 V13/V14 两次把这两列改成
     * nullable），缺用量只是算不出更细的东西，不该因此把这盒药的疗程整段退掉。
     * 而「从哪天起」「吃到哪天」「一天几次」「哪几顿」缺一样，日历就铺不出来——
     * 问过一遍还是空，就该收手并说清没办（见 {@link SlotDraft#blockedForever}）。
     */
    @Override
    public List<String> blocking(Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        if (DECLINE.equals(text(args, SLOT_START))) {
            // 不排了不是"办不成"，是一件办成了的别的事，绝不能走放弃那条路再说一句「没办成」
            return List.of();
        }
        if (KEEP.equals(text(args, SLOT_START))) {
            // 「不动它」同理：他改的主意是"别动"，不是"别办"，说成没办成会让他以为被取消了
            return List.of();
        }
        List<String> blocking = new ArrayList<>();
        // 他连「这几味都要加吗」都还没答上 → 再往下问三问是白问。占一个"关键项"的名额，
        // 于是「问过一遍仍是空的」那条兜底会当整批办不成收手，而不是带着空槽位去写库
        if (isBatch(args) && !listAcked(args)) {
            blocking.add(SLOT_DRUG_LIST);
        }
        if (text(args, SLOT_START).isEmpty()) {
            blocking.add(SLOT_START);
        }
        if (text(args, SLOT_END).isEmpty()) {
            blocking.add(SLOT_END);
        }
        if (text(args, SLOT_FREQ).isEmpty()) {
            blocking.add(SLOT_FREQ);
        }
        if (Boolean.TRUE.equals(args.get(RECONCILE_FLAG))) {
            blocking.add(SLOT_RECONCILE);
        }
        int need = neededSlots(args);
        if (need > 0 && pickedCount(args) < need) {
            // 哪几顿缺着就代表"排哪几顿"这件事没定。占一个名字，好让日志与放弃话术
            // 能说清是哪一档缺（就是 {@link #SLOT_SLOTS_NEEDED}）
            blocking.add(SLOT_SLOTS_NEEDED);
        }
        return blocking;
    }

    // ── 三问：把细槽位折成"该开口问的那几问" ────────────────────────────────

    /**
     * 这一趟该问的那几问（按顺序）：元素要么是分组名（{@link #GROUP_DATES} / {@link #GROUP_RX}），
     * 要么是细槽位。
     * <p>
     * <b>为什么另起一个方法、不改 {@link #missing}</b>：missing 报的是"缺什么"这个<b>事实</b>，
     * 被兜底判定、放弃话术、日志一起读着——它一旦改成报分组名，「缺的是哪一档」这层信息就没了
     * （收场时要能说清"哪几顿没问全"）。这里只做一次"折"：把事实翻译成"该问的几句话"。
     * <p>
     * <b>两半都缺才合成一问</b>（少爷 2026-09-26 的折中口径）。这一点很要紧，别"顺手"简化成
     * 「只要这组缺着就报分组名」：老人答了起日、没答止日时，分组名已经被记进
     * {@code askedSlots}，再报分组名就会被判成"问过了"直接跳过 —— 止日永远问不出来，
     * 最后走"关键项缺着 → 放弃"，<b>他明明只说了一半，整个疗程却被丢掉</b>。
     * 所以半缺时退回细槽位，接着把那一半补齐。
     */
    private List<String> questionUnits(Map<String, Object> args) {
        List<String> miss = missing(args);
        List<String> units = new ArrayList<>();

        // ⚠️ 这两问<b>不属于三问里任何一组</b>，必须原样透出去。
        // 漏了它们的后果不是"少问一句"而是"一问都不问"：nextSlot 会返回 null，
        // 追问流程就照「缺的那几项都问过了」收尾 —— 要么带着空槽位去转二次确认
        // （「您是让我把「X」，对吗？」），要么直接说办不成。
        // 2026-09-26 实测：上一轮做的「日历里已有安排，要不要改」正是因为这个缺口
        // 在真机上一次都没问出来过（单测只测了 missing，没测 nextSlot）。
        if (miss.contains(SLOT_DRUG_LIST)) {
            units.add(SLOT_DRUG_LIST);
        }
        if (miss.contains(SLOT_MODIFY_CONFIRM)) {
            units.add(SLOT_MODIFY_CONFIRM);
        }

        boolean startMiss = miss.contains(SLOT_START);
        boolean endMiss = miss.contains(SLOT_END);
        boolean confirmMiss = miss.contains(SLOT_END_CONFIRM);
        if (startMiss && endMiss) {
            units.add(GROUP_DATES);          // 两半都缺 → 起止日期合成一问
        } else if (startMiss) {
            units.add(SLOT_START);
        } else if (endMiss) {
            units.add(SLOT_END);             // 只差止日 → 单问一句，别把整组重问一遍
        } else if (confirmMiss) {
            units.add(SLOT_END_CONFIRM);     // 「一直吃」要当面认一次，问法不一样，单独一档
        }

        boolean freqMiss = miss.contains(SLOT_FREQ);
        boolean doseMiss = miss.contains(SLOT_DOSAGE);
        if (freqMiss && doseMiss) {
            units.add(GROUP_RX);             // 两半都缺 → 频率用量合成一问
        } else if (freqMiss) {
            units.add(SLOT_FREQ);
        } else if (doseMiss) {
            units.add(SLOT_DOSAGE);
        }

        if (miss.contains(SLOT_RECONCILE)) {
            units.add(SLOT_RECONCILE);
        }
        for (String slot : SLOTS) {
            if (miss.contains(slot)) {
                units.add(slot);
            }
        }
        return units;
    }

    /**
     * 下一句该问哪一问（分组名或细槽位）；没得可问了返回 {@code null}。
     * <p>
     * 判据与默认实现一致：<b>「缺、且没问过」</b>。差别只在"缺什么"这一层用的是
     * {@link #questionUnits}（同组两半都缺时合并成一问，半缺时退回细槽位）。
     */
    @Override
    public String nextSlot(Map<String, Object> arguments, List<String> askedSlots) {
        for (String unit : questionUnits(arguments == null ? Map.of() : arguments)) {
            if (askedSlots != null && askedSlots.contains(unit)) {
                continue;
            }
            // 「不问也行」的那一项（用量）：它所属的第二问问过一遍就不再单独补问。
            // 与起日 / 止日 / 次数那几项<b>刻意不同</b>——那几项缺着就排不出来，补问是必须的
            // （见 questionUnits 里"答一半"的说明）；用量缺着只是算不出更细的东西
            // （药箱里"怎么吃"本来就允许空着），为它再单问一句是把三问又拖回四问。
            if (SLOT_DOSAGE.equals(unit) && askedSlots != null && askedSlots.contains(GROUP_RX)) {
                continue;
            }
            return unit;
        }
        return null;
    }

    /**
     * 最多问八轮：五个问题 + 四个时段最多占四轮（一天四次那档），正好。
     * <p>
     * 听不清、重复答都不占轮次（见 {@link #repeatedAnswer}）——
     * 他重复说一次「早上」不该拿他的额度抵账，那笔账要留给真正需要问的项。
     */
    @Override
    public int maxRounds() {
        return 8;
    }

    // ── 「像不像在答」 ────────────────────────────────────────────────────────

    @Override
    public boolean looksLikeAnswer(String text) {
        String raw = text == null ? "" : text;
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        return declined(raw)
                || CourseDateParser.parseDay(raw, today) != null
                || CourseDateParser.saysForever(raw)
                || !freqOf(raw).isEmpty()
                || unknownWord(raw)
                || keepWord(raw)
                || declinesModify(raw)
                || wantsModify(raw)
                || parsedSlot(raw) != null
                || saysNoDrug(raw)
                || batchYes(raw)
                || batchNo(raw)
                || DrugBoxSlotParser.parse(raw).hasDosage();
        // ⚠️ 「不改」这一类必须收进来：他是<b>在答</b>「要不要改」那一问，
        // 漏了它这句会被判成"没听清"，系统反复重问同一句、而他答的每一遍都对。
        // ⚠️ 时长（「吃两个星期」）与点头（「对」）**刻意不放进这里**，只认在
        // answersSlot(SLOT_END_CONFIRM) 那一档上。原因（2026-09-24 实测踩出来的）：
        // looksLikeAnswer 是「这句像不像在补答」的全局判据，一旦它认了，
        // 而老人答的又不是刚问的那一问，VoiceCommandService 会走进
        // 「该问的都问过了 → 放弃」那条路 —— 一句"吃两个星期"（本该记成疗程长度）
        // 会把整件疗程当场作废，比"没听清、再问一遍"糟得多。
        // 要让它在真机上既被记下、又不放弃，得动的是 VoiceCommandService 那道闸，
        // 那是所有草稿共用的判据，改动要先过少爷。
        // ⚠️ 2026-09-26 例外一处：`batchYes` 收的那几个字里带着「对」「嗯」「好」，
        // 它们正是"是/否题"的答法——收进来是为了让「这几样都要加吗」问得完
        // （不收就永远问不完，见 BATCH_YES_WORDS）。代价是别的那几问上他说一句光杆"好"
        // 也会被判成"像在答"，于是走到 merge→没进展→repeatedAnswer。那里已经补了一支
        // "光杆应声算重复、不算改口也不丢半成品"，见 repeatedAnswer。
    }

    @Override
    public boolean answersSlot(String slot, String text) {
        String raw = text == null ? "" : text;
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        if (SLOT_MODIFY_CONFIRM.equals(slot)) {
            // 「不改」与「要改」都算答。⚠️ 顺序在 wantsModify/declinesModify 里定死了：
            // 「不改」也含一个「改」字，先判"要改"就会把它读反，然后把老人的安排覆盖掉
            return declinesModify(raw) || wantsModify(raw);
        }
        if (SLOT_DRUG_LIST.equals(slot)) {
            // 「都加」与「不加」都算答。顺序在 batchYes/batchNo 里定死了（「不是」里也有「是」）。
            // 两支都不命中（「我再想想」这种）= 这句不算答 → 流程按"没听清"把那一问重念，
            // 半成品留着等他；这也正是我们不并进"不加"的原因（见 HESITATE_WORDS）
            return batchYes(raw) || batchNo(raw);
        }
        if (GROUP_DATES.equals(slot)) {
            // 起日、止日、时长、一直吃，以及「不用改」——这四类都算在答「日期」那一问
            return CourseDateParser.parseDay(raw, today) != null
                    || CourseDateParser.parseEndDay(raw, today) != null
                    || CourseDateParser.saysForever(raw)
                    || DrugBoxSlotParser.parse(raw).durationDays() != null
                    || keepWord(raw);
        }
        if (GROUP_RX.equals(slot)) {
            return !freqOf(raw).isEmpty() || unknownWord(raw)
                    || DrugBoxSlotParser.parse(raw).hasDosage() || keepWord(raw);
        }
        if (SLOT_START.equals(slot)) {
            return CourseDateParser.parseDay(raw, today) != null;
        }
        if (SLOT_END_CONFIRM.equals(slot)) {
            // 三种答法都算答：改口说个日子、说个时长、或者干脆认下"就是一直吃"
            return CourseDateParser.saysForever(raw)
                    || CourseDateParser.parseEndDay(raw, today) != null
                    || DrugBoxSlotParser.parse(raw).durationDays() != null
                    || confirmWord(raw);
        }
        if (SLOT_END.equals(slot)) {
            // 用 parseEndDay：他答「从明天起吃两周」时，那句里的日期词说的是开始那天
            return CourseDateParser.parseEndDay(raw, today) != null
                    || CourseDateParser.saysForever(raw)
                    || DrugBoxSlotParser.parse(raw).durationDays() != null;
        }
        if (SLOT_FREQ.equals(slot)) {
            // 「不知道」也算在答：他确实答了，只是答不出。判成答非所问会把整件事丢掉
            return !freqOf(raw).isEmpty() || unknownWord(raw);
        }
        if (SLOT_DOSAGE.equals(slot)) {
            return DrugBoxSlotParser.parse(raw).hasDosage();
        }
        if (SLOTS.contains(slot)) {
            // 问某一顿时他自己报了另一顿（「不用你问，我早上也吃」）也算在答，
            // 否则这句会被判成答非所问、前面问过的白问
            return parsedSlot(raw) != null || saysNoDrug(raw)
                    || CourseDateParser.parseDay(raw, today) != null;
        }
        return looksLikeAnswer(raw);
    }

    /**
     * 他这一句落在刚问的那一项上，却没带来任何新东西——<b>把说过的又说了一遍</b>。
     * <p>
     * 为什么要单独认（少爷 2026-09-24 的剧本）：系统问「还差两顿，中午、晚上、睡前？」，
     * 老人又答「早上」——早上他刚说过。这时系统该做的是<b>提醒他一句、然后接着问剩下的</b>
     * （「早上您刚刚说过了，剩下两顿呢」），而不是：
     * <ul>
     *   <li>把他这句当成"已经答过这一项"往下走（那剩下的两顿就永远问不出来了）；</li>
     *   <li>或者把整件事丢掉（他前面答的全白说）。</li>
     * </ul>
     * 只对<b>时段</b>生效：其余几项（日期、次数、用量）说第二遍不该被提醒——
     * 那通常是真的改口，而"改口以后说的算"是既有口径。
     */
    @Override
    public boolean repeatedAnswer(Map<String, Object> before, Map<String, Object> after, String askedSlot) {
        if (before == null || after == null) {
            return false;
        }
        // 他这一句<b>一个字段都没动</b>（前后两份参数一模一样）= 没进展。
        // <p>
        // 判据刻意<b>不依赖原话</b>：这一层看不到原话，只有前后两份参数（接口就这么定的）。
        // 一个字都没落下来，说明这句要么是光杆应声（「对」「好」）、要么是没听清，
        // 两种都该<b>把那一问再念一遍</b>，而不该"跳过它、去问下一个"——
        // 跳过去，那一问的答案就永远没了，最后走到"关键项缺着 → 整件办不成"。
        // <p>
        // <b>为什么要为它单开一条（2026-09-26）</b>：`batchYes` 把「对」「嗯」「好」这几个字
        // 收进了 {@link #looksLikeAnswer}（为的是让「这几样都要加吗」问得完），于是它们在
        // 别的几问上也会被判成"像在答"、一路走到 merge。没有这一条，他答一句「好」就会
        // 让系统把当前那一问跳过去。接住之后行为与"哪几顿"那一档完全一致：
        // 半成品留着、轮次不推进、把那一问换个说法再念（真正的收手仍由 MAX_RETRIES 兜着）。
        if (after.equals(before)) {
            return true;
        }
        boolean askingSlots = isTimeSlotQuestion(askedSlot) || SLOT_RECONCILE.equals(askedSlot);
        if (!askingSlots) {
            return false;
        }
        // 他已经点下过至少一顿才谈得上"重复"——第一次问时段时，任何一句都还没记下来过
        if (pickedCount(before) <= 0 && !SLOT_RECONCILE.equals(askedSlot)) {
            return false;
        }
        // 「有没有进展」只看两件事：点下了几顿、次数有没有改。
        // 其余项（起止日、用量）不参与：问时段时他顺带把别的补上了，那是加分，不是重复
        return pickedCount(after) == pickedCount(before)
                && text(after, SLOT_FREQ).equals(text(before, SLOT_FREQ));
    }

    /** 重复答时重念的那一句（「早上您刚刚说过了，剩下两顿呢」） */
    @Override
    public String repeatAnswerQuestion(String askedSlot, Map<String, Object> arguments, String text) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        if (SLOT_RECONCILE.equals(askedSlot)) {
            return "我还是没听清您要哪几顿——" + questionFor(SLOT_RECONCILE, args);
        }
        // 不是时段那一档（问他"从哪天起"、他答一句光杆「好」这种，见 {@link #repeatedAnswer}）：
        // 原样把那一问再念一遍就够了，别套"这一顿您刚说过了"的口气——他根本没提哪一顿
        if (!isTimeSlotQuestion(askedSlot)) {
            return questionFor(askedSlot, args);
        }
        String said = parsedSlot(text);
        String head;
        if (said != null) {
            head = ReminderTimeResolver.slotLabel(said) + "您刚刚说过了";
        } else if (namedSlots(text).isEmpty()) {
            // 他一个顿数都没报（光杆应声，或含混没听清）：说成"这一顿您刚说过了"会让他
            // 以为系统收到了他没说过的东西；如实说没听清，他才知道该补的是"哪一顿"
            head = "我还没听清您说的是哪一顿";
        } else {
            head = "这一顿您刚说过了";
        }
        int need = neededSlots(args);
        int left = Math.max(need - pickedCount(args), 1);
        return head + "，" + (left == 1 ? "还差一顿" : "剩下" + cn(left) + "顿") + "呢——"
                + String.join("、", remainingLabels(args)) + "。";
    }

    // ── 补答合并 ────────────────────────────────────────────────────────────

    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text) {
        return merge(arguments, text, null);
    }

    /**
     * @param askedSlot 刚问的那一项（从哪天起 / 吃到哪天 / 一天几次 / 某一顿 / 一次吃多少）
     */
    @Override
    public Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        Map<String, Object> merged = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        String raw = text == null ? "" : text;
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // ① 他说不排了 → 记下并停止追问（这是答复，不是答非所问）
        if (declined(raw)) {
            merged.put(SLOT_START, DECLINE);
            return merged;
        }

        // ①a 他答的是「日历里已经有安排了，要不要改」那一问 → 只有明确"要改"才进三问。
        //     默认（不说清）什么都不动：这是唯一一处「不答 = 不覆盖老人已有安排」的关口，
        //     宁可再问一遍，也不能猜他要改。
        if (SLOT_MODIFY_CONFIRM.equals(askedSlot)) {
            if (declinesModify(raw)) {
                merged.put(SLOT_START, KEEP);
                return merged;
            }
            if (wantsModify(raw) || saysNewUsage(raw, today)) {
                merged.put(MODIFY_ACK_KEY, true);
            }
            return merged;
        }

        // ①b 他答的是「这几样都要加吗」那一问 → 只有明确"都加"才逐味往下问。
        //     他说不加：「一个字都不动」，走既有的拒排收尾那条路（起日占上 DECLINE，
        //     整条追问当场收尾，落库那边读到就如实说"先不排"）。
        //     ⚠️ 他说了「都加」也<b>不 return</b>：他可能一句话把第一味的吃法也说了
        //     （「都要，从明天起吃两周，一天两次」），那些照样得接住，不能白说。
        if (SLOT_DRUG_LIST.equals(askedSlot)) {
            if (batchNo(raw)) {
                merged.put(SLOT_START, DECLINE);
                return merged;
            }
            if (batchYes(raw)) {
                merged.put(LIST_ACK_KEY, true);
            }
        }

        // ①b 他答「这一项不用改」→ 把药箱里现值抄进真槽位，这一问就算答完了。
        //     必须排在 applyXxx 之前：他这句里没有新值，只有"保持"这个意思，
        //     而且要在"有现值可保持"时才认（否则「就这样吧」会替他填一个没念过的值）。
        if (Boolean.TRUE.equals(merged.get(HAS_CUR_KEY)) && isKeepAnswer(raw, askedSlot)) {
            applyKeepCurrent(merged, askedSlot);
            return merged;
        }

        // ② 说全了的先接住：日期、时长、次数、哪几顿、用量，一样一样来。
        //    「能抽到的就覆盖」是接口定的口径——他在回答，再说一遍就是最新的意思。
        applyStart(merged, raw, today, askedSlot);
        applyEnd(merged, raw, today, askedSlot);
        // 他一句「对 / 是」认下了"一直吃"那一问：值没变，但从这一刻起算他自己认过的
        if (SLOT_END_CONFIRM.equals(askedSlot) && confirmWord(raw)) {
            merged.put(END_ACK_KEY, true);
        }
        applyFrequency(merged, raw);
        applyTimeSlots(merged, raw, askedSlot);
        applyDosage(merged, raw, askedSlot);

        // ②b 他刚答的是某一问、却只说了一半 → 另一半从药箱现值补齐。
        //     少爷要的「预填」就是这件事：他改哪一处就只动哪一处，同组另一处照药箱记着的算
        //     （「改成明天开始吃」只动起日，止日照旧；「改成一次两包」只动用量，频率照旧）。
        fillGroupFromCurrent(merged, askedSlot);

        // ③ 次数与他点的顿数对不上 → 挂一个待重选的标记，下一句就问他到底哪几顿。
        //    只在次数已知时才判；次数还不知道时先问次数，问完那句自然会回到这里
        if (!Boolean.TRUE.equals(merged.get(RECONCILE_FLAG))) {
            int need = neededSlots(merged);
            int have = pickedCount(merged);
            if (need > 0 && have > need) {
                merged.put(RECONCILE_FLAG, true);
            }
        }
        // 重选完对上了就把标记摘掉（对不上就留着，接着问他）
        if (Boolean.TRUE.equals(merged.get(RECONCILE_FLAG))) {
            int need = neededSlots(merged);
            if (need > 0 && pickedCount(merged) == need) {
                merged.remove(RECONCILE_FLAG);
            }
        }
        return merged;
    }

    /** 从哪天起 */
    private void applyStart(Map<String, Object> merged, String raw, LocalDate today, String askedSlot) {
        // 问的是「日期」那一问（起止日合成的那一问）时，他这句也要能抽出起日——
        // 不然「改成明天开始吃」（少爷给的例子）会被当成没答上，白问一轮
        LocalDate start = askedSlot == null || SLOT_START.equals(askedSlot) || GROUP_DATES.equals(askedSlot)
                ? CourseDateParser.parseDay(raw, today) : null;
        if (start == null) {
            return;
        }
        merged.put(SLOT_START, start.toString());
        // 起日改了，按原起日算出来的止日就跟着不准了——重算一遍（他说了时长的情况见 applyEnd）
        recomputeEnd(merged, today);
    }

    /**
     * 吃到哪天。
     * <p>
     * <b>日期说法优先于时长</b>，顺序不能颠倒：老人说「吃到下周三」时，
     * {@code DrugBoxSlotParser} 的时长解析会把那个「三」读成 3 天——而他要的是
     * <b>下周三</b>，两者差着好几天。
     * <p>
     * 用 {@link CourseDateParser#parseEndDay} 而不是 {@code parseDay}：
     * 老人一口气说全时是「从明天起吃两周」，那句里的日期词说的是<b>开始</b>那天，
     * 当止日会把疗程压成一天（见那里的说明）。
     */
    private void applyEnd(Map<String, Object> merged, String raw, LocalDate today, String askedSlot) {
        // 正在问止日的几档（「吃到哪天」、「是不是一直吃」、以及起止日合成的那一问）都算
        // "他此刻就在答这一项"，答出来的日子要盖掉模型先前替他填的那个值
        boolean asked = SLOT_END.equals(askedSlot) || SLOT_END_CONFIRM.equals(askedSlot)
                || GROUP_DATES.equals(askedSlot);
        // 「起止日合成」那一问（问的是"从哪天开始吃、吃到哪天"）上，光杆一个日子词
        // （「明天」）是**在答开始那天**，不能顺手也当成止日 —— 那会把整个疗程压成一天。
        // 2026-09-26 真机踩过：他说「明天」，日历上只铺了明天那一天，而他以为排的是一段。
        // 例外只有一种：他自己说了「就 / 只 / 光 / 仅」这类限定词（「就明天」），
        // 那才是"我就那一天"（判据见 CourseDateParser#saysJustThatDay，它同时排除
        // 「就从明天开始」里那个作语气词的「就」）。
        boolean bareDayWord = GROUP_DATES.equals(askedSlot)
                && !CourseDateParser.saysEndDay(raw)
                && !CourseDateParser.saysJustThatDay(raw);
        LocalDate end = bareDayWord ? null : CourseDateParser.parseEndDay(raw, today);
        // ⚠️ 他这一句里**明明白白说了**「吃到X」⇒ 那是他本人给的止日，必须盖掉模型
        //    先前替他填的「一直吃」——哪怕此刻问的并不是止日那一问。
        //    2026-09-26 真机：批量第一味答「从明天开始，吃到10月8号」，而那一问问的是**起日**
        //    ⇒ 止日沿用预填的"一直吃" ⇒ 日历铺满 300 天、止日落到 2027-07-23，
        //    **他说的 10月8号一个字都没剩下**（就是 #51 那个老毛病的另一条入口）。
        boolean explicitEnd = end != null && CourseDateParser.saysEndDay(raw);
        if (end != null && (asked || explicitEnd || text(merged, SLOT_END).isEmpty())) {
            merged.put(SLOT_END, end.toString());
            merged.put(END_ACK_KEY, true);
            merged.remove(DURATION_KEY);
            return;
        }
        if (CourseDateParser.saysForever(raw)) {
            merged.put(SLOT_END, FOREVER);
            merged.put(END_ACK_KEY, true);
            merged.remove(DURATION_KEY);
            return;
        }
        Integer days = DrugBoxSlotParser.parse(raw).durationDays();
        if (days != null && days > 0) {
            merged.put(DURATION_KEY, days);
            // 说了时长同样算他认过了：止日随即被重算成一个日子，不再是"一直吃"
            merged.put(END_ACK_KEY, true);
            recomputeEnd(merged, today);
        }
    }

    /** 时长 → 止日：起日 + (N-1) 天，因为「吃 7 天」含开始那天 */
    private void recomputeEnd(Map<String, Object> merged, LocalDate today) {
        Object rawDays = merged.get(DURATION_KEY);
        if (!(rawDays instanceof Integer days) || days <= 0) {
            return;
        }
        LocalDate start = parseDate(text(merged, SLOT_START));
        if (start == null) {
            return;
        }
        merged.put(SLOT_END, start.plusDays(days - 1L).toString());
    }

    /** 一天几次 */
    private void applyFrequency(Map<String, Object> merged, String raw) {
        String freq = freqOf(raw);
        if (!freq.isEmpty()) {
            merged.put(SLOT_FREQ, freq);
            merged.remove(UNKNOWN_FREQ_FLAG);
            return;
        }
        if (unknownWord(raw) && text(merged, SLOT_FREQ).isEmpty()) {
            merged.put(UNKNOWN_FREQ_FLAG, true);
        }
    }

    /**
     * 哪几顿。
     * <p>
     * 两种情形分开处理：<b>他点了时段</b>（「早上和晚上」「中午，晚上也吃」）就按点的记；
     * <b>他说这一顿不吃</b>（「睡前不用」）就记 {@link #NO}——留空与"还没问过"长得一样，
     * 会被反复追问同一句。
     */
    private void applyTimeSlots(Map<String, Object> merged, String raw, String askedSlot) {
        boolean reconciling = SLOT_RECONCILE.equals(askedSlot)
                || Boolean.TRUE.equals(merged.get(RECONCILE_FLAG));

        List<String> named = namedSlots(raw);
        if (!named.isEmpty()) {
            // 重选：他这一句就是答案，先把他上次点的全清掉，再按这句重填
            if (reconciling) {
                for (String slot : SLOTS) {
                    merged.remove(slot);
                }
            }
            for (String slot : named) {
                merged.put(slot, YES);
            }
            // 重选时，他没点到的顿一律算不吃（他刚在对「到底哪几顿」做取舍）
            if (reconciling) {
                for (String slot : SLOTS) {
                    if (!named.contains(slot)) {
                        merged.put(slot, NO);
                    }
                }
            }
            return;
        }

        // 没点名任何一顿、却说了「不吃」：那是对整件事的答复、或是这一顿不吃
        if (saysNoDrug(raw)) {
            String target = parsedSlot(raw);
            if (target == null && isTimeSlotQuestion(askedSlot)) {
                target = askedSlot;
            }
            if (target != null) {
                merged.put(target, NO);
            }
        }
    }

    /** 一次吃多少 */
    private void applyDosage(Map<String, Object> merged, String raw, String askedSlot) {
        // 他说「两片」时既像一次的量、也像一共买了多少；这一刻只可能是在回答用量那一问
        // （总量不在这件工具的槽位里），所以问的是用量就直接归位，不必再猜
        if (!SLOT_DOSAGE.equals(askedSlot) && !text(merged, SLOT_DOSAGE).isEmpty()) {
            return;
        }
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse(raw);
        if (slots.hasDosage()) {
            merged.put(SLOT_DOSAGE, slots.dosage());
        }
    }

    // ── 问法 ────────────────────────────────────────────────────────────────

    @Override
    public String questionFor(String slot, Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String subject = subject(args);
        switch (slot) {
            case SLOT_DRUG_LIST:
                return batchQuestion(args);
            case SLOT_MODIFY_CONFIRM:
                return "用药日历里已经有" + modifySubject(args) + "的安排了，要我帮您修改吗？"
                        + "不改也行，那我就一个字都不动。";
            case GROUP_DATES:
                return dateGroupQuestion(args, subject);
            case GROUP_RX:
                return rxGroupQuestion(args, subject);
            case SLOT_START:
                return subject + "从哪天开始吃？";
            case SLOT_END:
                // 出路要说给他听：他答不出一个日子时得有话可说，否则只能沉默、然后被当成答非所问
                return subject + "吃到哪天为止呀？说个日子，或者说「吃两个星期」也行；要一直吃，就说「一直吃」。";
            case SLOT_END_CONFIRM:
                // 两条出路都要摆出来（一直吃 / 到某一天为止），但**不举时长的例子**。
                // 原话术举的是「比如说『吃两个星期』」，而老人照着那句抄回来时，
                // 会被「像不像在答题」那道判据判成"没听清"，连错三次整件疗程当场作废
                // （2026-09-26 真机实测，多批独立跑都复现）。**举例子等于把老人往坑里引。**
                // 他自己想到说时长照样接得住 —— 见 VoiceCommandService 那道闸的取或改法。
                return subject + "是要一直吃下去吗？还是吃到哪一天为止？";
            case SLOT_FREQ:
                return subject + "一天吃几次？隔天吃一次、三天吃一次也行。";
            case SLOT_DOSAGE:
                return subject + "一次吃多少？";
            case SLOT_RECONCILE:
                return "您说的是一天" + cn(neededSlots(args)) + "次，可点了"
                        + cn(pickedCount(args)) + "顿——到底哪" + cn(neededSlots(args)) + "顿？";
            default:
                break;
        }
        if (SLOTS.contains(slot)) {
            return slotQuestion(args);
        }
        // 理论上到不了：missing 只会返回上面这几项
        return "还有一点我没记全，您再说说这盒药怎么吃。";
    }

    /**
     * 「日期」那一问（三问之首）。
     * <p>
     * <b>有现值就念着现值问"要不要改"</b>（少爷 2026-09-26：照药箱里这一盒记着的值念一遍）——
     * 老人真实的场景多半是"这盒药原来就这么吃、我只改一处"，从零问起等于让他把说过的话再说一遍。
     */
    private static String dateGroupQuestion(Map<String, Object> args, String subject) {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        String curStart = text(args, CUR_START_KEY);
        String curEnd = text(args, CUR_END_KEY);
        if (Boolean.TRUE.equals(args.get(HAS_CUR_KEY)) && !curStart.isEmpty()) {
            StringBuilder sb = new StringBuilder(subject).append("现在记的是从")
                    .append(spokenDate(curStart, today)).append("起");
            if (FOREVER.equals(curEnd)) {
                sb.append("一直吃");
            } else if (!curEnd.isEmpty()) {
                sb.append("吃到").append(spokenDate(curEnd, today));
            }
            sb.append("，要改吗？改的话说个新日子就行——比方说「从明天开始」或者「吃到10号」。");
            return sb.toString();
        }
        return subject + "从哪天开始吃、吃到哪天呀？说个日子就行；要一直吃，就说「一直吃」。";
    }

    /**
     * 「一天几次 + 一次多少」那一问（三问之二）。
     * <p>现值优先念现值（理由同 {@link #dateGroupQuestion}）。
     */
    private static String rxGroupQuestion(Map<String, Object> args, String subject) {
        String curFreq = text(args, CUR_FREQ_KEY);
        String curDosage = text(args, CUR_DOSAGE_KEY);
        if (Boolean.TRUE.equals(args.get(HAS_CUR_KEY)) && !curFreq.isEmpty()) {
            StringBuilder sb = new StringBuilder(subject).append("现在记的是「").append(curFreq).append("」");
            if (!curDosage.isEmpty()) {
                sb.append("、一次").append(curDosage);
            }
            sb.append("，要改吗？比方说「改成一天两包」。");
            return sb.toString();
        }
        return subject + "一天吃几次、一次吃多少？隔天吃一次、三天吃一次也行。";
    }

    /** 把半成品里存的日期念成「明天 / X月X日」；解析不了就原样念（宁可生硬，也别不念） */
    private static String spokenDate(String raw, LocalDate today) {
        LocalDate date = parseDate(raw);
        return date == null ? raw : CourseDateParser.spoken(date, today);
    }

    /** 「一天两次，是哪两顿——早上、中午、晚上、睡前？」/「记下了早上，还差一顿——中午、晚上、睡前？」 */
    private String slotQuestion(Map<String, Object> args) {
        int need = neededSlots(args);
        int have = pickedCount(args);
        // 四个时段<b>写全</b>（「早上」而不是「早」）：老人听的是这一句话，
        // 缩写他要在脑子里补一次，而他补的那一下未必跟屏幕上的标签一致
        String all = String.join("、", SLOTS.stream().map(ReminderTimeResolver::slotLabel).toList());
        if (have <= 0) {
            return "一天要吃" + cn(need) + "次，是哪" + cn(need) + "顿——" + all + "？";
        }
        return "记下了" + String.join("、", pickedLabels(args)) + "，还差"
                + cn(Math.max(need - have, 1)) + "顿——" + String.join("、", remainingLabels(args)) + "？";
    }

    /**
     * 止日比今天远出这么多天，核对时就要把「到底吃多久」说出来。
     * <p>
     * 取 90 天（三个月）而不是 30 天：慢性病一次开一到三个月的药是常态，
     * 卡在 30 天会把正常的长处方也拦一遍，念多了他会当成耳旁风。
     * 超过三个月的，只可能是"一直吃"（那是另一条出路）或者他把日子说错了。
     */
    static final int FAR_END_DAYS = 90;

    /** 「离现在快一年 / 大概三个月」——只用来让他感知那个日子有多远，不报精确天数 */
    private static String spanPhrase(LocalDate from, LocalDate to) {
        long days = ChronoUnit.DAYS.between(from, to);
        if (days >= 330) {
            return "快一年";
        }
        // 「大概N个月」而不是「N个多月」：后者在 180 天这种整月数上就是错话
        return "大概" + Math.max(Math.round(days / 30.0), 4) + "个月";
    }

    /**
     * 确认时念给他核对的那句整话（{@code WriteActionPolicy.describe} 转调）。
     * <p>
     * <b>为什么由本类出话术</b>：「哪几顿怎么念」「次数怎么说」这件事的知识只在本类里有一份，
     * 挪到 {@code WriteActionPolicy} 去写，两处迟早分叉——那边念的和他实际会被排上的对不上。
     * <p>
     * 五样一样不少（起日、止日、一天几次、哪几顿、一次多少）：这是他唯一一次能拦住错误的机会，
     * 而他核对时最该看准的就是日期和顿数。
     */
    public static String confirmQuestion(Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        String subject = subject(args);
        LocalDate start = parseDate(text(args, SLOT_START));
        String end = text(args, SLOT_END);
        // 先算在手上：下面判"是不是只排一天"要用（见句尾那句只说一天的确认）
        LocalDate to = FOREVER.equals(end) ? null : parseDate(end);

        StringBuilder sb = new StringBuilder();
        sb.append("您是让我把").append(subject);
        if (start != null) {
            sb.append("从").append(CourseDateParser.spoken(start, today)).append("起");
        }
        if (FOREVER.equals(end)) {
            sb.append("一直吃");
        } else if (to != null) {
            sb.append("排到").append(CourseDateParser.spoken(to, today));
        }
        String freq = text(args, SLOT_FREQ);
        if (!freq.isEmpty()) {
            sb.append("，按「").append(freq).append("」");
        }
        List<String> picked = pickedLabels(args);
        if (!picked.isEmpty()) {
            sb.append("，").append(String.join("、", picked));
        }
        String dosage = text(args, SLOT_DOSAGE);
        if (!dosage.isEmpty()) {
            sb.append("，一次").append(dosage);
        }
        if (start != null && start.equals(to)) {
            // 只排一天 —— 最容易被听漏的一种后果：他以为排的是一段，日历上却只有那一天。
            // 少爷 2026-09-26 定的口径：必须当面认一次，而且把那个日子**单独再说一遍**，
            // 不让他回头去对前面那串长句（起止、次数、顿数、用量一路念下来，早忘了）。
            // ⚠️ 触发条件只看"起止同一天"，**不看它是怎么来的**：「就明天」、自己说
            // 「明天到明天」、模型替他填成同一天，都走这一句。这是**后果的闸门**，
            // 不是某一句说法的补丁 —— 只给「就明天」加，别的路径排成一天就还是会静默。
            sb.append("。那我就只帮您排")
                    .append(CourseDateParser.spoken(start, today))
                    .append("这一天，对吗？");
        } else {
            sb.append("，对吗？");
        }
        // 止日远到离谱时，把后果一次说清（2026-10-26 少爷拍板的那条）。
        // <p>
        // 缘起：他今天说「吃到10月8号」，今天是 10 月 26 日，解析出来是**明年** 10 月 8 号
        // —— 347 天。原来这句话只念「排到10月8号」，他听完点头，日历就铺了一整年，
        // 中间一句都不再问（单测 DrugCourseDraftTest 里那条日期炸弹就是这件事的化石）。
        // <p>
        // 这里刻意<b>不加一轮新问答</b>：核对这一关本来就要他点头，缺的只是
        // 「把年份和后果说出来」。多加一轮反而多一个"他没听懂就随口应"的机会。
        if (to != null && ChronoUnit.DAYS.between(today, to) > FAR_END_DAYS) {
            sb.append("这一排就要吃到").append(CourseDateParser.spoken(to, today))
                    .append("，离现在").append(spanPhrase(today, to))
                    .append("——要是记错了日子，您现在说个新日子还来得及。");
        }
        // 一句话要办好几味时，补一句「这是三样里的第二样」：三遍回念中间最容易失位
        // ——他要么以为已经全办完了，要么以为还剩好几味。句尾这一句是唯一能让他定心的锚点。
        if (isBatch(args)) {
            List<String> all = stringList(args.get(DRUG_LIST_KEY));
            int index = all.size() - stringList(args.get(QUEUE_KEY)).size() + 1;
            if (index < 1 || index > all.size()) {
                index = 1;                 // 队列读不出来时按第一样念，宁可少一句定位，也不念出个空
            }
            sb.append("这是").append(cn(all.size())).append("样里的第")
                    .append(ordinalCn(index)).append("样。");
        }
        return sb.toString();
    }

    /**
     * 问不动了收场的那句话。
     * <p>
     * 必须有明确否定（不能让他以为疗程排上了），并且<b>把出路说给他听</b>：
     * 他不知道该说什么时，光一句「没办成」会让他彻底卡住。
     */
    @Override
    public String giveUpMessage() {
        return "这个疗程我先不排了，免得排错了。您想好了再说一遍，"
                + "比方说「这盒药从明天起吃两个星期，一天两次，早上和晚上，一次一片」";
    }

    // ── 词形识别 ────────────────────────────────────────────────────────────

    /** 他这句点明了哪几顿；一次点了两三顿也算（那正是排疗程时最常见的说法） */
    static List<String> namedSlots(String text) {
        return ReminderTimeResolver.mentionedSlots(text);
    }

    /**
     * 频率归一化。<b>不能直接拿 {@code isEmpty} 判 {@code parseFrequency} 的返回值</b>——
     * 那个方法认不出时返回的是 {@code null}（不是空串），照 isEmpty 用会当场 NPE。
     */
    static String freqOf(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String freq = DrugBoxSlotParser.parseFrequency(text.trim());
        return freq == null ? "" : freq;
    }

    /** 他这句话说到了一个时段（单个，用于判「像不像在答」与归位） */
    static String parsedSlot(String text) {
        List<String> named = namedSlots(text);
        return named.size() == 1 ? named.get(0) : null;
    }

    /** 他明确说这一顿不吃（或整件事不吃） */
    static boolean saysNoDrug(String text) {
        return MedicationPlanDraft.isNoDrug(text);
    }

    /**
     * 他话里说了「先备着 / 暂时不吃」这类<b>整件事不排了</b>的说法（工具侧判定也要用，故 public）。
     * <p>
     * <b>点名了哪一顿就不算</b>：词表里的「不用排」「不吃」在两种句子里都出现——
     * 「晚上不用排」说的是那一顿不吃（是{@link #SLOTS}上的一个答案），
     * 「这个先不用排」说的才是整件事。判据是<b>有没有点名时段</b>：
     * 点了名的交给时段那一套处理，没点名的才是拒排。混成一条，
     * 他答「晚上不吃」时系统会把整个疗程丢掉，而他刚说的只是少一顿。
     */
    public static boolean declined(String text) {
        if (text == null || text.isEmpty() || !namedSlots(text).isEmpty()) {
            return false;
        }
        for (String word : DECLINE_WORDS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 他在「是不是一直吃」那一问上点了头（「对」「是」「一直」…）。
     * <p>
     * 只在 {@link #SLOT_END_CONFIRM} 那一档上使用，<b>不进</b> {@link #looksLikeAnswer}：
     * 「对」「好」这种字太通用了，放到全局判据里会把别的槽的答句也认成"他在答止日"。
     */
    static boolean confirmWord(String text) {
        // 点头那几句都很短（「对」「是的」「一直吃」）。长句里冒出来的「是」
        // （「是不是该停药了」）不是应答，是提问——所以限个长度，别把它也算进来
        if (text == null || text.isEmpty() || text.length() > 6) {
            return false;
        }
        for (String word : CONFIRM_WORDS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    static boolean unknownWord(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (String word : UNKNOWN_WORDS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    // ── 现值 / 「不改」 ──────────────────────────────────────────────────────

    /**
     * 他这句是在说「这一项不用改」。
     * <p>
     * 两条：①问的确实是某一问（两个分组名之一，或落在一项细槽位上）②话落在 {@link #KEEP_WORDS} 里。
     * 还要额外要求"药箱里确实有现值"——那一条在调用点用 {@link #HAS_CUR_KEY} 判，这里看不到参数。
     * <p>
     * 「次数与顿数对不上」那一档<b>不算</b>：他刚点了三顿而次数写着两次，
     * 这一问的答案只能是"到底哪两顿"，没有"保持现状"这个出路（现状本身自相矛盾）。
     */
    static boolean isKeepAnswer(String raw, String askedSlot) {
        if (!keepWord(raw) || askedSlot == null || SLOT_RECONCILE.equals(askedSlot)) {
            return false;
        }
        return GROUP_DATES.equals(askedSlot) || GROUP_RX.equals(askedSlot)
                || SLOT_START.equals(askedSlot) || SLOT_END.equals(askedSlot)
                || SLOT_END_CONFIRM.equals(askedSlot) || SLOT_FREQ.equals(askedSlot)
                || SLOT_DOSAGE.equals(askedSlot)
                || SLOTS.contains(askedSlot) || SLOT_SLOTS_NEEDED.equals(askedSlot);
    }

    /** 他这句里有「不用改 / 保持原样」这层意思 */
    static boolean keepWord(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        for (String word : KEEP_WORDS) {
            if (raw.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把药箱里那盒「现在记着的值」抄进真槽位——他刚答的是「这一项不用改」。
     * <p>
     * <b>只抄他刚被问的那一问</b>，别顺手把另外两问也填上：那两问还没问过他，
     * 一并填了等于替他默认了没念过的值。
     */
    private static void applyKeepCurrent(Map<String, Object> merged, String askedSlot) {
        if (GROUP_DATES.equals(askedSlot) || SLOT_START.equals(askedSlot)
                || SLOT_END.equals(askedSlot) || SLOT_END_CONFIRM.equals(askedSlot)) {
            String curStart = text(merged, CUR_START_KEY);
            String curEnd = text(merged, CUR_END_KEY);
            if (!curStart.isEmpty()) {
                merged.put(SLOT_START, curStart);
            }
            if (FOREVER.equals(curEnd)) {
                merged.put(SLOT_END, FOREVER);
                merged.put(END_ACK_KEY, true);
            } else if (!curEnd.isEmpty()) {
                merged.put(SLOT_END, curEnd);
                merged.put(END_ACK_KEY, true);
            }
            return;
        }
        if (GROUP_RX.equals(askedSlot) || SLOT_FREQ.equals(askedSlot) || SLOT_DOSAGE.equals(askedSlot)) {
            String curFreq = text(merged, CUR_FREQ_KEY);
            String curDosage = text(merged, CUR_DOSAGE_KEY);
            if (!curFreq.isEmpty()) {
                merged.put(SLOT_FREQ, curFreq);
            }
            if (!curDosage.isEmpty()) {
                merged.put(SLOT_DOSAGE, curDosage);
            }
            return;
        }
        if (SLOTS.contains(askedSlot) || SLOT_SLOTS_NEEDED.equals(askedSlot)) {
            for (String slot : parseCurrentSlots(text(merged, CUR_SLOTS_KEY))) {
                merged.put(slot, YES);
            }
        }
    }

    /**
     * 他刚答的是某一问、却只说了一半 → 另一半从药箱现值补齐。
     * <p>
     * 这是少爷 2026-09-26 要的「预填」的实质：他改哪一处就只动哪一处，同组另一处照药箱记着的算
     * （「改成明天开始吃」只动起日、止日照旧；「改成一次两包」只动用量、频率照旧）。
     * <p>
     * 与 {@link #applyKeepCurrent} 的分工：那个是「他明说不改」，整组照抄现值；
     * 这个是「他改了一处」，<b>只补缺的那一半、绝不覆盖他刚说的</b>。
     * 没有现值时它天然是空转（现值那几个键是空的），从零排疗程不受影响。
     */
    private static void fillGroupFromCurrent(Map<String, Object> merged, String askedSlot) {
        if (askedSlot == null) {
            return;
        }
        boolean datesGroup = GROUP_DATES.equals(askedSlot) || SLOT_START.equals(askedSlot)
                || SLOT_END.equals(askedSlot) || SLOT_END_CONFIRM.equals(askedSlot);
        boolean rxGroup = GROUP_RX.equals(askedSlot) || SLOT_FREQ.equals(askedSlot)
                || SLOT_DOSAGE.equals(askedSlot);
        if (datesGroup) {
            if (text(merged, SLOT_START).isEmpty()) {
                String cur = text(merged, CUR_START_KEY);
                if (!cur.isEmpty()) {
                    merged.put(SLOT_START, cur);
                }
            }
            if (text(merged, SLOT_END).isEmpty()) {
                String cur = text(merged, CUR_END_KEY);
                if (FOREVER.equals(cur)) {
                    merged.put(SLOT_END, FOREVER);
                    merged.put(END_ACK_KEY, true);
                } else if (!cur.isEmpty()) {
                    merged.put(SLOT_END, cur);
                    merged.put(END_ACK_KEY, true);
                }
            }
            return;
        }
        if (rxGroup) {
            if (text(merged, SLOT_FREQ).isEmpty()) {
                String cur = text(merged, CUR_FREQ_KEY);
                if (!cur.isEmpty()) {
                    merged.put(SLOT_FREQ, cur);
                }
            }
            if (text(merged, SLOT_DOSAGE).isEmpty()) {
                String cur = text(merged, CUR_DOSAGE_KEY);
                if (!cur.isEmpty()) {
                    merged.put(SLOT_DOSAGE, cur);
                }
            }
            return;
        }
        // 哪几顿：他已经点了至少一顿就按他点的算；一顿都没点才拿现值顶上
        if ((SLOTS.contains(askedSlot) || SLOT_SLOTS_NEEDED.equals(askedSlot)) && pickedCount(merged) <= 0) {
            for (String slot : parseCurrentSlots(text(merged, CUR_SLOTS_KEY))) {
                merged.put(slot, YES);
            }
        }
    }

    /** 把「morning,evening」这样的现值串拆回时段名（认不出的丢掉，不猜） */
    static List<String> parseCurrentSlots(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        for (String part : raw.split("[,，、\\s]+")) {
            String trimmed = part.trim();
            if (SLOTS.contains(trimmed) && !result.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    // ── 「要不要改日历里已有的安排」 ──────────────────────────────────────────

    /**
     * 他这句是在说「要改」。
     * <p>
     * ⚠️ <b>调用点必须先判 {@link #declinesModify}</b>：「不改」也含一个「改」字，
     * 顺序反了会把它读成"要改"，然后问完三问就把老人自己定过的安排覆盖掉。
     * <p>
     * 短答（「改」「要改」「改吧」）直接算答复；长句里冒出来的一个「改」字不算——
     * 「我今天改成吃素了」不该被读成"要改这盒药的安排"。
     */
    static boolean wantsModify(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String t = raw.trim();
        if (t.length() <= 4 && t.contains("改")) {
            return true;
        }
        for (String word : MODIFY_WORDS) {
            if (t.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 他这句是在说「别动现有的安排」 */
    static boolean declinesModify(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        for (String word : DECLINE_MODIFY_WORDS) {
            if (raw.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 他这一句直接说了一个新值（新日子 / 新次数 / 新顿 / 新用量）——这也算「要改」。
     * <p>
     * 他答「改成明天开始吃」时本来就是在改；若因为他没说"要改"三个字就把这句当没听清，
     * 他会一直卡在那一问上（实测里老人不会照着我们的话术说话）。
     */
    private static boolean saysNewUsage(String raw, LocalDate today) {
        return CourseDateParser.parseDay(raw, today) != null
                || CourseDateParser.parseEndDay(raw, today) != null
                || CourseDateParser.saysForever(raw)
                || DrugBoxSlotParser.parse(raw).durationDays() != null
                || !freqOf(raw).isEmpty()
                || parsedSlot(raw) != null
                || DrugBoxSlotParser.parse(raw).hasDosage();
    }

    /** 「要不要改」那一问里怎么称呼这盒药：他说的名字与药品库的规范名<b>都念</b>（见 DRUG_DISPLAY_KEY） */
    private static String modifySubject(Map<String, Object> args) {
        String spoken = text(args, "drugName");
        String display = text(args, DRUG_DISPLAY_KEY);
        if (spoken.isEmpty()) {
            return display.isEmpty() ? "这盒药" : "「" + display + "」";
        }
        if (display.isEmpty() || display.equals(spoken)) {
            return "「" + spoken + "」";
        }
        return "「" + spoken + "」（" + display + "）";
    }

    /**
     * 他答「不改」之后收尾的那句话：<b>把现值念一遍</b>（少爷 2026-09-26：「仍把现值念一遍」）。
     * <p>
     * 为什么要念：他刚拒绝了一次修改，心里最没底的是"那现在到底是怎么安排的"。
     * 只回一句「好，不动」等于让他自己去日历里找——而他不认字、不会找。
     * <p>
     * 与 {@link #giveUpMessage} 是两件事：那个是"没办成"，这个是"办成了，就是保持原样"。
     */
    public static String keepMessage(Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        List<String> parts = new ArrayList<>();
        String start = text(args, CUR_START_KEY);
        String end = text(args, CUR_END_KEY);
        String freq = text(args, CUR_FREQ_KEY);
        String dosage = text(args, CUR_DOSAGE_KEY);
        List<String> slots = parseCurrentSlots(text(args, CUR_SLOTS_KEY));
        if (!start.isEmpty()) {
            parts.add("从" + spokenDate(start, today) + "起");
        }
        if (FOREVER.equals(end)) {
            parts.add("一直吃");
        } else if (!end.isEmpty()) {
            parts.add("吃到" + spokenDate(end, today));
        }
        if (!freq.isEmpty()) {
            parts.add(freq);
        }
        if (!slots.isEmpty()) {
            parts.add(String.join("、", slots.stream().map(ReminderTimeResolver::slotLabel).toList()));
        }
        if (!dosage.isEmpty()) {
            parts.add("一次" + dosage);
        }

        StringBuilder sb = new StringBuilder("好，那这个安排我一个字都不动。");
        if (parts.isEmpty()) {
            return sb.append(subject(args)).append("我这边没记着怎么吃，您随时跟我说一声就行。").toString();
        }
        return sb.append(subject(args)).append("现在记的是").append(String.join("，", parts))
                .append("。您想改哪一处，跟我说一声就行。").toString();
    }

    // ── 多味药队列（任务 98，2026-09-26） ────────────────────────────────────

    /**
     * 这一趟是不是「一句话说好几味药」——判据是<b>入口有没有写下那份清单</b>
     * （{@link #DRUG_LIST_KEY} 里至少两味），而不是"这句话里数出几个名词"：
     * 认药这件事只该有一处（{@code VoiceDrugNameResolver#mentionedAll}），
     * 本类不查库、也不重认一遍。
     */
    static boolean isBatch(Map<String, Object> args) {
        return stringList(args == null ? null : args.get(DRUG_LIST_KEY)).size() >= 2;
    }

    /** 那份清单他点头认过了没有 */
    static boolean listAcked(Map<String, Object> args) {
        return Boolean.TRUE.equals(args == null ? null : args.get(LIST_ACK_KEY));
    }

    /**
     * 队里还剩下不止一味 = 这一味办完还得接着问下一味。
     * <p>队列的队首就是<b>正在问的这一味</b>，所以"只剩一味"= 这是最后一味、问完就收尾。
     */
    public static boolean hasBatchQueue(Map<String, Object> args) {
        return stringList(args == null ? null : args.get(QUEUE_KEY)).size() >= 2;
    }

    /**
     * 这一味办完了：把它从队首去掉、换下一味上台。
     * <p>由 {@code VoiceCommandService} 在「老人点头 + 工具已执行」之后调用——
     * 只有真办完了才换味，半路换会把上一味的答案混进下一味。
     * <p>
     * <b>为什么换味时要把三问的槽位全清掉</b>：那些槽位记的是<b>上一味</b>的吃法，留着它们，
     * 下一味就会带着上一位的答案往下走 —— 表现是"老人还没答，第二味就自动排上了"，
     * 而错的是<b>药与用量的对应关系</b>（阿司匹林一次两片，氨氯地平也跟着两片），
     * 这种错他在回念里根本听不出来。
     * <p>
     * <b>现值那几个键（{@code cur*}、{@code hasCurrentCourse}、{@code existingCourseEntry}、
     * {@code modifyAcked}）一起清</b>：它们是「哪一盒药」的属性，换了一味就不作数了，
     * 得由调用方对新那味<b>重新查一遍</b>再写进来（查库在本类之外，{@link SlotDraft} 要求无状态）。
     * <p>
     * {@link #LIST_ACK_KEY} 反过来要<b>留着</b>：他对"这几样都要加"的那一次点头是对<b>整批</b>的授权，
     * 不该在第二味上再问一遍。{@link #DRUG_LIST_KEY}（那份清单）同样留着——念"这是第几样"要用它。
     *
     * @return 换味之后的新参数；队里已不足两味时原样返回（调用方该先用 {@link #hasBatchQueue} 判）
     */
    public static Map<String, Object> advanceToNextDrug(Map<String, Object> arguments) {
        Map<String, Object> next = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        List<String> queue = stringList(next.get(QUEUE_KEY));
        if (queue.size() < 2) {
            return next;
        }
        List<String> rest = new ArrayList<>(queue.subList(1, queue.size()));
        next.put(QUEUE_KEY, rest);
        next.put("drugName", rest.get(0));
        for (String slot : List.of(SLOT_START, SLOT_END, SLOT_FREQ, SLOT_DOSAGE,
                DrugBoxSlotParser.MORNING, DrugBoxSlotParser.NOON,
                DrugBoxSlotParser.EVENING, DrugBoxSlotParser.BEFORE_BED)) {
            next.remove(slot);
        }
        for (String key : List.of(END_ACK_KEY, DURATION_KEY, UNKNOWN_FREQ_FLAG, RECONCILE_FLAG,
                EXISTING_KEY, HAS_CUR_KEY, MODIFY_ACK_KEY, DRUG_DISPLAY_KEY,
                CUR_START_KEY, CUR_END_KEY, CUR_FREQ_KEY, CUR_DOSAGE_KEY, CUR_SLOTS_KEY)) {
            next.remove(key);
        }
        next.put(LIST_ACK_KEY, true);
        return next;
    }

    /** 「您说的是 A、B、C，这三样都要加吗？」——把认到的那几味整段念一遍让他核 */
    private static String batchQuestion(Map<String, Object> args) {
        List<String> names = stringList(args.get(DRUG_LIST_KEY));
        return "您说的是" + String.join("、", names) + "，这" + cn(names.size())
                + "样都要加吗？要加的话，我一个一个地问您怎么吃。";
    }

    /** 他在「这几样都要加吗」上点头了（见 {@link #BATCH_YES_WORDS}） */
    static boolean batchYes(String raw) {
        // ⚠️ batchNo 这一半不能少：「不是」里也含一个「是」，「不行」里也含一个「行」，
        // 不先排掉否定，他答「不是」会被读成点头，然后系统一项一项地问下去
        if (raw == null || raw.isEmpty() || raw.length() > 8 || hesitates(raw) || batchNo(raw)) {
            return false;
        }
        for (String word : BATCH_YES_WORDS) {
            if (raw.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 他在这句上说不加（见 {@link #BATCH_NO_WORDS}）。⚠️ 顺序：先判它、再判 {@link #batchYes} */
    static boolean batchNo(String raw) {
        if (raw == null || raw.isEmpty() || hesitates(raw)) {
            return false;
        }
        for (String word : BATCH_NO_WORDS) {
            if (raw.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 他还没想好（见 {@link #HESITATE_WORDS}）：两种答复都不算，把那一问原样再念一遍 */
    static boolean hesitates(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        for (String word : HESITATE_WORDS) {
            if (raw.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 把参数里那个"药名列表"读回来；不是列表、或里面没有有效名字，都当空列表（读不出就不多问） */
    static List<String> stringList(Object raw) {
        if (!(raw instanceof Collection<?> collection)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : collection) {
            if (item == null) {
                continue;
            }
            String name = String.valueOf(item).trim();
            if (!name.isEmpty() && !result.contains(name)) {
                result.add(name);
            }
        }
        return result;
    }

    /** 「第二样」里的那个序数：只用在「这是几样里的第几样」上（最多几味药，别为它引数字库） */
    static String ordinalCn(int n) {
        return switch (n) {
            case 1 -> "一";
            case 2 -> "二";
            case 3 -> "三";
            case 4 -> "四";
            case 5 -> "五";
            default -> String.valueOf(n);
        };
    }

    // ── 小工具 ──────────────────────────────────────────────────────────────

    /** 一天该吃几顿 = 按频率推出来的时段数（「每日两次」= 2，「两天吃一次」= 1） */
    static int neededSlots(Map<String, Object> args) {
        String freq = text(args, SLOT_FREQ);
        return freq.isEmpty() ? 0 : DrugBoxSlotParser.inferTimeSlots(freq).size();
    }

    static int pickedCount(Map<String, Object> args) {
        int count = 0;
        for (String slot : SLOTS) {
            if (YES.equals(text(args, slot))) {
                count++;
            }
        }
        return count;
    }

    /** 已经点下的几顿，念给他听用 */
    static List<String> pickedLabels(Map<String, Object> args) {
        List<String> labels = new ArrayList<>();
        for (String slot : SLOTS) {
            if (YES.equals(text(args, slot))) {
                labels.add(ReminderTimeResolver.slotLabel(slot));
            }
        }
        return labels;
    }

    /** 还没表态的那几顿，念给他听用 */
    static List<String> remainingLabels(Map<String, Object> args) {
        List<String> labels = new ArrayList<>();
        for (String slot : SLOTS) {
            if (text(args, slot).isEmpty()) {
                labels.add(ReminderTimeResolver.slotLabel(slot));
            }
        }
        return labels;
    }

    private static boolean isTimeSlotQuestion(String slot) {
        return slot != null && SLOTS.contains(slot);
    }

    /** 念数字：只用在一到四上（最多一天四顿），别为它引一个数字库 */
    static String cn(int n) {
        return switch (n) {
            case 1 -> "一";
            case 2 -> "两";
            case 3 -> "三";
            case 4 -> "四";
            default -> String.valueOf(n);
        };
    }

    /** 话术里的主语：他说的是哪一盒药 */
    private static String subject(Map<String, Object> args) {
        String name = text(args, "drugName");
        return name.isEmpty() ? "这盒药" : "「" + name + "」";
    }

    /** 解析半成品里存着的日期；解析不了返回 null（不猜）。工具侧落库前也用它 */
    public static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(Map<String, Object> args, String key) {
        Object value = args == null ? null : args.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
