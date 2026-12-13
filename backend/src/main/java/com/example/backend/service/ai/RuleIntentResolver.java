package com.example.backend.service.ai;

import com.example.backend.common.util.ChineseNumberParser;
import com.example.backend.service.AlertAckService;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则层意图解析：用正则处理老人最高频、句式最固定的那几句话。
 * <p>
 * 为什么要这一层：实测本地 Qwen 7B 对老人口语（「半小时后」「那顿」「到时候」）意图解析
 * 通过率仅 50%，而这几句恰恰是最高频的。交给模型既不划算也不可靠，
 * 用规则处理是 0 延迟、0 成本、100% 确定。
 * <p>
 * <b>设计原则：宁可不匹配，不可匹配错。</b>
 * 规则层没命中会落到下一层（DeepSeek），代价只是多一次网络调用；
 * 但规则层若匹配错，就是直接做错事。因此：
 * <ul>
 *   <li>必须同时出现「时间表达」+「提醒动词」才认残提醒意图，缺一不匹配；</li>
 *   <li>推算出的时间已过、或时段歧义（如没说上午下午的「三点」）时不猜，返回空交由模型处理；</li>
 *   <li>无法确定提醒内容时返回空，不硬凑。</li>
 * </ul>
 * 所有匹配都会记录命中的规则名，便于排查「为什么这句话被这样理解」。
 */
@Slf4j
@Component
public class RuleIntentResolver {

    /** 规则命中结果：与模型返回的工具调用结构一致，便于链路统一执行 */
    @Getter
    public static class RuleMatch {
        private final String toolName;
        private final Map<String, Object> arguments;
        /** 命中的规则标识，写审计日志用 */
        private final String matchedRule;
        /**
         * 是否必须先向老人复述确认再落库。
         * 规则层是确定性匹配，但「确定性」指的是句式匹配，不代表听懂了对不对：
         * 时间可能听错、提醒内容可能截错、「我吃过了」可能指吃过饭了，
         * 而通知家属会真的发出短信。凡此类操作都要先复述一遍让老人确认。
         */
        private final boolean needsConfirmation;

        public RuleMatch(String toolName, Map<String, Object> arguments,
                         String matchedRule, boolean needsConfirmation) {
            this.toolName = toolName;
            this.arguments = arguments;
            this.matchedRule = matchedRule;
            this.needsConfirmation = needsConfirmation;
        }
    }

    // ── 时间表达 ────────────────────────────────────────────────────────────
    /** 「一小时后」「两个小时以后」「半小时后」「30分钟之后」 */
    private static final Pattern RELATIVE_HOURS =
            Pattern.compile("([0-9]+|[零一二两三四五六七八九十]+)\\s*个?\\s*小时\\s*(?:后|之后|以后|过后)");
    private static final Pattern RELATIVE_MINUTES =
            Pattern.compile("([0-9]+|[零一二两三四五六七八九十]+)\\s*分钟\\s*(?:后|之后|以后|过后)");
    private static final Pattern HALF_HOUR =
            Pattern.compile("半\\s*个?\\s*小时\\s*(?:后|之后|以后|过后)");

    /**
     * 「20:30」「8:05」这类用冒号写的钟点。
     * <p>
     * <b>为什么要在匹配之前先把它改成汉字写法</b>：老人说钟点就两种写法（「晚上八点半」和「20:30」），
     * 而下面 {@link #ABSOLUTE_CLOCK} 只认得「点/时」这一种。认不出的后果不是"规则层不管"——
     * 是整句落到模型层去填 {@code absoluteTime}，而模型不知道今天几号，
     * 实测稳定编成「1月1日」，后端一判"时间已过去"，老人听到的是「提醒时间已经过去了」。
     * 归一成「20点30分」之后，钟点正则与 {@link #LEADING_TIME_WORD} 的正文剥离都不必各加一条分支。
     * <p>
     * 两侧都限定为数字，避免把「帮我加药：阿司匹林」这种句子里的冒号也改掉。
     */
    private static final Pattern CLOCK_COLON = Pattern.compile("([0-9]{1,2})\\s*:\\s*([0-9]{1,2})");

    /** 「下午三点」「明天早上8点」「9点半」——时段与日期都可选 */
    private static final Pattern ABSOLUTE_CLOCK = Pattern.compile(
            "(今天|明天|后天|大后天)?\\s*"
                    + "(早上|早晨|上午|中午|下午|傍晚|晚上|夜里|夜里|凌晨)?\\s*"
                    + "([0-9]{1,2}|[零一二两三四五六七八九十]+)\\s*[点时](?:钟)?"
                    // 分钟要认中文数字：「两点十分」的「十分」若认不出，
                    // 它既进不了时刻（算成 2:00），又会被正文剥离漏掉 → 正文变成「十分吃药」，
                    // 到点念出来是「该十分吃药了」
                    + "(半|([0-9]{1,2}|[零一二两三四五六七八九十]+)\\s*分)?");

    // ── 提醒动词（必须有，否则不认作提醒意图）────────────────────────────
    private static final Pattern REMIND_VERB =
            Pattern.compile("(?:提醒我|提醒一下我|提醒|叫我|喊我|记得|别忘了|到时候\\s*提醒我)");
    /** 提醒动词之后的部分就是要做的事 */
    private static final Pattern REMIND_CONTENT =
            Pattern.compile("(?:提醒我|提醒一下我|提醒|叫我|喊我|记得|别忘了)\\s*([^，。！？,!?]+)");

    /**
     * 正文开头的时间词：「每天」「晚饭后」「睡前」，以及「八点」「三点半」这种钟点。
     * <p>
     * <b>为什么必须从正文里剥掉：</b>正文是到点念出来的那句话
     * （{@code ElderReminderServiceImpl#push} 里 {@code body = "该" + content + "了。"}），
     * 老人说「提醒我晚上八点吃降压药」时留着就成了「该晚上八点吃降压药了」——
     * 时间已经由 {@code absoluteTime}/{@code repeat} 承载，正文里再留一份只会念出病句。
     * <p>
     * 钟点那一路也要剥：{@code ABSOLUTE_CLOCK} 认得「晚上八点」并把它算成 20:00，
     * 但正文是从提醒动词之后截的，「八点」落在里面——只剥「晚上」而不剥「八点」，
     * 正文还是「八点吃降压药」，只是病句短了一截。
     * <p>
     * 只剥<b>开头</b>连续的几个词，不做全文替换：正文中间的时间词可能是动作的一部分
     *（「提醒我记录晚饭吃了什么」里的「晚饭」），全局替换会把话改坏。
     */
    private static final Pattern LEADING_TIME_WORD = Pattern.compile(
            "^("
                    + "[0-9一二两三四五六七八九十]{1,2}\\s*[点时](?:钟)?"
                    + "(?:半|(?:[0-9]{1,2}|[零一二两三四五六七八九十]+)\\s*分)?(?:钟头)?"
                    + "|每天|每日|天天|每晚|往后每天|以后每天"
                    + "|早饭前|早饭后|早餐前|早餐后|午饭前|午饭后|中饭后|午餐前|午餐后|"
                    + "晚饭前|晚饭后|晚餐前|晚餐后|"
                    + "早上|早晨|清晨|上午|中午|下午|傍晚|晚上|夜里|夜间|"
                    + "睡觉前|临睡前|上床前|睡前)"
                    + "\\s*");

    /**
     * 时间词剥掉之后挂在开头的尾巴：「八点<b>的时候</b>吃药」「下午三点<b>时</b>吃药」。
     * <p>
     * 只剥开头，而且<b>只在确实剥掉过时间词之后才剥</b>：单独剥「的时候」会把
     * 「提醒我吃药的时候叫我一声」这类句子里本来就该留的部分也吃掉。
     */
    private static final Pattern LEADING_TIME_TAIL = Pattern.compile("^(的时候|的时候儿|时)\\s*");

    // ── 已服药 ──────────────────────────────────────────────────────────────
    /** 服药动作：「吃过/吃完/吃了/服了/喝了」 */
    private static final Pattern TOOK_VERB =
            Pattern.compile("(?:吃|服|喝)(?:过|完|了)");
    /**
     * 药品泛指词：出现任一即认为这句话在说药，而不是在说饭。
     * 复用 {@link DrugNameSuggester#DRUG_WORD}，不另存一份——见那里的说明。
     */
    private static final Pattern DRUG_MENTION = DrugNameSuggester.DRUG_WORD;
    /** 光秃秃的那几句最典型的说法，如「我吃过了」「药吃了」 */
    private static final Pattern BARE_TOOK = Pattern.compile(
            "^(我)?(已经)?(把)?(药)?(都)?(吃|服|喝)(过|完)?了?(药)?$");

    /**
     * 「他自己说漏了这顿」——忘了吃 / 没吃 / 漏了这顿。
     * <p>
     * <b>为什么要单独认这一类（2026-09-25，S4）</b>：工具 {@code mark_dose_missed} 已随「跳过」整体删除，
     * 这句话在工具表里就没有对应项了。不认它会有两种坏结果：
     * <ul>
     *   <li>落进 {@code tryTookMedicine} 的「光报了个药名」那一支 —— 老人说「我忘了吃降压药」，
     *       系统回他「您是说我<b>吃过</b>降压药了吗」，意思正好说反；</li>
     *   <li>落进模型层，而模型会去凑最像的工具，最像的是 {@code stop_medicine}
     *       ⇒ <b>整盒药停掉、他以后再也收不到提醒</b>（对高血压老人等于断药）。</li>
     * </ul>
     * 认下来之后交 {@link #FORGOT_DOSE_TOOL}：它<b>不是一个工具</b>、一个字都不写库，
     * 只是按「这一顿现在处在时间线的哪一档」回他一句（见 {@code DoseTimeline#doseWindowReply}）。
     * <p>
     * <b>动词只收「吃 / 服 / 喝」</b>：多一个「用」就会把「这个药没用」也吞进来。
     */
    private static final Pattern FORGOT_DOSE = Pattern.compile(
            "(?:忘了|忘记|忘|漏了|漏|没|没有|还没有|还没|错过|没来得及|来不及)(?:再)?(?:吃|服|喝)");

    /**
     * 「别忘吃药」「不要忘了吃药」——这是在<b>叮嘱</b>，不是自认漏了。
     * 少了这道闸，「别忘吃药」会被当成「他没吃」而回一句「已经过了应该服药的时间」。
     */
    private static final Pattern FORGOT_ADVICE = Pattern.compile("(别忘|不要忘|莫忘|千万别忘|不能忘)");

    /**
     * 「忘了吃」后面跟的是饭、不是药 —— 「我忘了吃饭」也含「忘了吃」。
     * <p>
     * 这一类要整句放行（交回模型），不能回他「还未到这个药品的服药时间」：
     * 他说的不是药的事，答一句服药时间纯属答非所问。
     * <p>
     * 判据取「动词后面那一个字」而不是"整句有没有『药』字"：
     * 到点窗里最常说的恰恰是光秃秃的「我忘了吃」——那一句里没有「药」字，
     * 若改用"必须有药字"来做闸，最常见的那一句反而进不来（这条吃过亏，见 {@code MEMORY-notes}）。
     */
    private static final Pattern FORGOT_FOOD = Pattern.compile(
            "(?:吃|服|喝)(?:饭|菜|汤|水|粥|面|早点|早饭|午饭|晚饭|夜宵|水果|东西)");

    /** 能提取出具体药名（带剂型后缀） */
    private static final Pattern DRUG_NAME_HINT = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,6}(?:片|胶囊|颗粒|口服液|丸))");

    /**
     * 句子里带着「他是在问」的字眼。
     * <p>
     * 只在「光报了个药名、没说吃没吃」那一条闸上用（见 {@link #tryTookMedicine}）：
     * 那种句子系统会反问「您是说我吃过 X 了吗」，而要是他本来就在问药理
     * （「阿司匹林肠溶片是饭前吃还是饭后吃」），这句反问纯属答非所问——
     * 该让这种句子落到模型层去回答，而不是被反问挡住。
     */
    private static final Pattern ASKING = Pattern.compile(
            "(吗|呢|么|\\?|？|怎么|怎样|咋|如何|能不能|可不可以|行不行|要不要|该不该|是不是"
                    + "|什么时候|什么|哪些|有没有|还是|多久|几时|能吃|吃不吃)");

    /**
     * 「他在说这盒药的档案」：改用法/改有效期/一共买了多少。
     * <p>
     * 只在 {@link #tryTookMedicine} 的「光报药名」那一条闸上用来让路。
     * 2026-09-21 实测：「小柴胡颗粒的<b>有效期改到</b>明年三月」与「小柴胡颗粒<b>一共买了</b>30片」
     * 里的「小柴胡颗粒」一样是「名字+剂型」，会被 {@link #DRUG_NAME_HINT} 从任意位置扫到；
     * 而那两句都没有 {@link #TOOK_VERB}、也不含 {@link #ASKING} 的字眼 ⇒
     * 老人会听见一句莫名其妙的「您是说我吃过小柴胡颗粒了吗」。
     * <p>
     * 让路只是「<b>不归 mark_dose_taken</b>」，并不是在这里判它归谁 ——
     * 交给模型层去认真正的意图（改档案走 update_medicine_box）。
     * 与「加动作词时同时想同形状的疑问句」是同一条：一条 pattern 只管一处、
     * 别在这儿顺手把归类也做了，否则两份判据迟早分叉。
     */
    private static final Pattern BOX_EDIT_HINT = Pattern.compile("(改|换成|调成|一共|买了|买来)");

    /**
     * 「他在<b>安排</b>吃药，不是在说已经吃了」（#51 真机 e2e 挖出，2026-09-24）。
     * <p>
     * 实测的原话：「医生说阿司匹林肠溶片先吃两个星期」，系统回的是
     * 「您是让我记下『阿司匹林肠溶片』已经吃过了吗？」—— 一句<b>安排</b>被听成了<b>销账</b>。
     * 根因是 {@link #DRUG_NAME_HINT} 抓到了「阿司匹林肠溶片」（名字+剂型），
     * 句子里既没有 {@link #TOOK_VERB}、也没有 {@link #ASKING} 的字眼，
     * 于是落进 {@code took-medicine/named-ask} 那条兜底。
     * 而疗程类话术天生就是这个形状（"医生说…先吃…"、"从明天吃到…"），
     * <b>每一句都会被打回"您吃过了吗"</b> ⇒ {@code create_drug_course} 一件都接不到。
     * <p>
     * 与 {@link #BOX_EDIT_HINT} 同一条做法：<b>只让路，不判归属</b>——
     * 这句话归"排疗程"还是"改档案"，交给模型层去认。
     * <p>
     * <b>为什么只挂在「没有动作词」那条分支上</b>：说他真吃过的句子（「阿司匹林我吃了两周了」）
     * 含 {@code TOOK_VERB}，不进这条分支；只有"光有药名、还没说吃没吃"的句子才用得上它，
     * 收得越窄越不会把销账那条路误伤。
     */
    private static final Pattern COURSE_HINT = Pattern.compile(
            "(医生说|大夫说|大夫讲|医生让|大夫让|医生开|医生给|医生嘱咐|先吃|开始吃|起吃|吃到"
                    + "|一直吃|长期吃|疗程|两个星期|两个礼拜|两星期|两周|一个星期|一周|一个月|半个月"
                    + "|安排|帮我排|排上)");

    /** 药名长度上限：超过这个长度说明截进来的多半不只是药名 */
    private static final int MAX_DRUG_NAME_LENGTH = 8;

    /**
     * 「整盒没了」的说法：吃完 / 吃光 / 喝完 / 喝光 / 用完 / 见底 / 没了。
     * <p>
     * 刻意<b>不含</b>「吃过 / 吃了」——那两句是「这顿吃了」，
     * 归 {@code mark_dose_taken}；差的就是「完 / 光 / 没」这一个字，
     * 而这一字之差决定了是「销掉今天这一顿」还是「让整盒药退出药箱」。
     */
    private static final Pattern FINISH_VERB = Pattern.compile(
            "(?:吃|服|喝|用)(?:完|光|尽)|见底|没有?了|光了");
    /** 「降压药吃完了」：取动词前面那一截当药名（不带剂型字的名字全靠这一条） */
    private static final Pattern FINISH_NAME_HINT = Pattern.compile(
            "^([\\u4e00-\\u9fa5]{2,8})(?:吃|服|喝|用)(?:完|光|尽)");

    // ── 过期扔了 / 以后不吃了 ────────────────────────────────────────────────
    /**
     * 「扔了过期药」：<b>过期 + 丢弃两个意思都要出现</b>才算。
     * <p>
     * 只认「扔」会误伤「这药过期了还能吃吗」（那是提问），只认「过期」更不行。
     * 两个意思都有，才基本可以确定他说的是「我把过期的那盒处理掉了」。
     */
    private static final Pattern DISCARD_EXPIRED_VERB = Pattern.compile("(扔|丢|倒|不要了)");
    private static final Pattern EXPIRED_WORD = Pattern.compile("(过期|失效|坏了)");

    /**
     * 「以后不吃了」的说法：不吃 / 不喝 / 不买 / 不用 / 停了。
     * <p>
     * 刻意<b>要求出现否定词</b>：「吃了」这两个字在「我吃过了」「吃完了」里都有，
     * 只认「吃了」会把那两句一起吞掉。
     * <p>
     * 另外给 {@link #REMINDER_TALK} 留了一道闸：见那里的说明。
     */
    private static final Pattern STOP_VERB = Pattern.compile(
            "(?:不|别|不再|不用|不要|以后不)(?:再|想)?(?:吃|喝|买|用)了?|停(?:药|了|掉)");
    /**
     * 明确在说「提醒」而不是在说药的句子，不参与「以后不吃了」的判定。
     * <p>
     * 不加这道闸，「不用提醒我了」会被 {@link #STOP_VERB} 当成「不用…了」而命中，
     * 于是一句取消提醒的话变成了「把这个药从药箱里撤掉」——撤错一次他明天就没药吃了。
     * 这正是规则层最该防的那种错：<b>宁可漏判交给模型，也不要错判直接落库</b>。
     */
    private static final Pattern REMINDER_TALK = Pattern.compile("(提醒|闹钟|叫醒|响)");

    /**
     * 明确在说「就某一次 / 就某一天」的句子，同样不参与「以后不吃了」的判定。
     * <p>
     * <b>这道闸是 2026-09-25 真机实测之后补的</b>：老人说「今天这顿降压药不吃了」，
     * 规则层只看字面（有否定词、有药名）就当成「把这个药撤掉」，直接出确认卡片
     * —— 老人点头就<b>整种药停掉、以后再也不提醒他吃</b>（对高血压老人等于断药）。
     * 实测日志：{@code 语音指令命中规则层 - 规则: stop-medicine, 工具: stop_medicine}。
     * <p>
     * 分界就一个字：<b>说没说"某一次"</b>。
     * <ul>
     *   <li>「<b>今天这顿</b>不吃了」「<b>晚上那次</b>不吃了」→ 说的是<b>一顿</b>，
     *       不等于整种药不吃了 ⇒ 规则层<b>不许抢答</b>，交回模型/反问；</li>
     *   <li>「阿司匹林<b>以后</b>不吃了」→ 没有"某一次"的字眼，照旧在这里认（这是它的正业）。</li>
     * </ul>
     * 代价是"漏判"：老人说「以后晚上都不吃了」也含「晚上」、会被推给模型，
     * 模型看得到上下文、能反问一句 —— 这正是规则层该守的方向：
     * <b>宁可漏判交给模型，也不要错判落库</b>（撤错一次他明天就没药吃了）。
     */
    private static final Pattern ONE_OCCASION_TALK = Pattern.compile(
            "(今天|今日|今儿|今晚|今早|昨天|明天|这顿|那顿|这一顿|那一顿|这一回|这次|这一次)"
                    + "|(早上|早晨|上午|中午|下午|傍晚|晚上|夜里|睡前)(的)?(这|那)?(一)?(顿|次)");

    /**
     * 药名里不会出现的时间/序数词。
     * <p>
     * 用来挡「提醒我十点吃降压药」这种情形——时间在提醒动词之后，正文会被抽成
     * 「十点吃降压药」，不加这道判断就会把整段当成药名。
     * <p>
     * 误伤是有的（中药「半夏」「月见草」、成药的「全天麻胶囊」都会被拦下），
     * 但方向是对的：<b>少填一个药名只是标题朴素一点，填错一个药名会让纠错环节拿着
     * 一个不存在的名字去反问老人。</b>
     */
    private static final Pattern TIME_NOISE = Pattern.compile(
            "(点|分|时|钟|天|号|月|年|星期|礼拜|上午|下午|中午|晚上|早上|早晨|傍晚|夜里|半)");

    // ── 通知家属 ────────────────────────────────────────────────────────────
    private static final Pattern RELATIVE_FAMILY = Pattern.compile(
            "(女儿|儿子|闺女|娃|老伴|老婆|老公|媳妇|女婿|孙子|孙女|外孙|家人|子女|孩子|亲属)");
    /**
     * 通知动词。注意这里刻意<b>不含「和」</b>：
     * 「降压药和什么一起吃」这类问句里也有「和」，会把咨询误判成要通知家属。
     */
    private static final Pattern NOTIFY_VERB =
            Pattern.compile("(告诉|通知|跟|让|转告|跟.*?说|跟.*?讲)");

    // ── 记血压 / 记血糖 ──────────────────────────────────────────────────────
    //
    // 为什么必须由规则层来认，不能交给模型（2026-09-27 少爷实测）：
    //   老人说「帮我记一下血压」，模型把它判成了**带路**——弹的是
    //   「『健康记录』是记录和查看血压血糖的地方，要我带您过去看看吗？」
    //   而他要的是**当场把数记下来**，不是去看一个页面。
    //   提示词里明明分了「看」与「报」，模型照样判错（和「今日养生里说的鸡蛋能不能吃」
    //   同一个病：判错的代价不该由老人承担）。规则层跑在模型之前，收口才拦得住。
    //
    // ⚠️ 动词必须出现在「血压/血糖」**之前**：「我想看看我的血压记录」里也有「记录」二字，
    //    但那两个字在体征名**后面**，是名词（"血压的记录"），不是"帮我记一下"的记。
    //    不这么排就会把"想看记录"当成"要记录"，老人只是想看却被追问数值。
    private static final Pattern VITAL_RECORD_VERB = Pattern.compile(
            "(?:记|记录|录|量|测|写下|写|输入|存|填|登)"
                    + "(?:一?下|一?下儿)?[^，。！？,!?]{0,4}(?:血压|血糖|高压|低压)");
    /**
     * 「帮我…血压」句式：ASR 经常把「记」听成「寄」「计」「既」，
     * 只靠动词认不干净，而他要办的事在这个句式里已经说死了。
     */
    private static final Pattern VITAL_HELP_ME = Pattern.compile(
            "(?:帮我|给我|替我|我要|我想|想|要)[^，。！？,!?]{0,4}(?:血压|血糖|高压|低压)");
    /**
     * 反过来的语序：「血糖记一下」「血糖帮我记一下」—— 先说体征名、再说动词。
     * <p>
     * ⚠️ 那条 {@code (?!录)} 的否定预查是<b>必须的</b>：没有它，「血压记录」会被读成
     * 「血压 + 记」，于是"想看看血压记录"变成"要记血压"。两个词只差一个字，
     * 而后果正好相反（一个带他去看、一个追着他问数值）。
     */
    private static final Pattern VITAL_SIGN_FIRST_VERB = Pattern.compile(
            "(?:血压|血糖|高压|低压)[^，。！？,!?]{0,3}(?:记(?!录)|量|测|写下)");
    /** 出现这些就是**想看**，不是想记 —— 必须先把它们排除掉 */
    private static final Pattern VITAL_VIEW_WORD = Pattern.compile(
            "(看看|看一|看下|查看|查一|查下|在哪|哪里|哪儿|怎么|怎样|如何"
                    + "|多少|怎么样|正常吗|高不高|低不低|有没有|是不是|给我看|我想看|要看|看看看)");

    // ── 往药箱加药 ──────────────────────────────────────────────────────────
    //
    // 触发条件刻意收得很窄：必须点明「加/放/记/存 …… 药箱」这个动宾结构。
    // 光有「药箱」两个字是在<b>查</b>药箱（「药箱里有什么药」），
    // 把查询当成写入会让老人问一句话就被系统问「这药叫什么名字」。
    // 时段/用量/频率怎么抽由 DrugBoxSlotParser 负责 —— 那一层也给追问用，
    // 两处各写一份抽法，追问补上的字段就会和第一次理解的对不上。
    private static final Pattern BOX_ADD = Pattern.compile(
            "(?:添加|加进|放进|记进|存进|加到|放到|记到|存到|加到|加入|放入|记入|存入)"
                    + "[^，。！？,!?]{0,6}药箱"
                    + "|药箱[^，。！？,!?]{0,6}(?:添加|加进|放进|记进|存进|加入|放入|记入|存入|加|放|记|存)");
    /**
     * 问句词：出现这些就是在<b>问</b>（问药箱里有什么、或者问怎么做），不是在往里加。
     * <p>
     * 后半类（怎么 / 如何 / 教我 / 在哪）是 2026-09-20 补的，起因是一句真话：
     * 「我不认识字，这药怎么放到药箱里去啊」被 {@link #BOX_ADD} 里的「放到…药箱」抓个正着，
     * 而那时候这张表里只有「什么/哪些/多少」这类<b>问有什么</b>的词，
     * 「怎么」不在其中 → 规则层把它当成加药指令，一路问到了「这药叫什么名字」。
     * 老人问的是<b>怎么走</b>，不是让你替他走——这一类句子该落到模型层去判成带路。
     */
    private static final Pattern BOX_QUERY = Pattern.compile(
            "(什么|哪些|多少|几盒|几种|有没有|还有|看看|查一下|念给我|说给我"
                    + "|怎么|怎样|咋|如何|教我|教教|教会|在哪|哪里|哪儿)");

    // ── 改药箱（改用法 / 有效期 / 总数）──────────────────────────────────────
    //
    // <b>为什么要给「改」单独一条规则（2026-09-22 修 #2）</b>：这句话原先一路落到模型层，
    // 而模型看到"没说要改成什么"就不调工具、改用一句自由文本反问「您想改哪一项」——
    // 那句反问<b>不落半成品</b>，老人下一句「一天吃一次」在系统手里是空的，
    // 只能回他一句「是哪盒药要改成一天吃一次」：<b>刚说过的药名就这么丢了</b>。
    // 药名丢在半路不是模型笨，是这条路上根本没有接住它的地方（见 {@code MedicineBoxUpdateSlotDraft}）。
    // 规则层接住之后：缺的项落成半成品，药名跟着半成品一起留着。
    private static final Pattern BOX_UPDATE_VERB = Pattern.compile(
            "(改成|改到|改为|改一下|修改|调整|换成|换到|变成|调成|改)");

    /**
     * 这句话里的「改」不是改药箱，而是别的事。
     * <p>
     * 「改天再说」是一句结束语；「改一下提醒/闹钟」动的是提醒那两条时间线
     * （见 {@link #tryStopMedicine} 里同一道闸）；密码、名字更是另一码事——
     * 药名本身就不许改，接进来只会得到一句含糊的「总数还没记下」。
     * 这些句子若被 {@link #BOX_UPDATE_VERB} 抓走，老人会听见系统问
     * 「您要改哪一盒药」，而他刚说的是别的事。
     */
    private static final Pattern NOT_BOX_UPDATE = Pattern.compile(
            "(改天|改日|改主意|提醒|闹钟|叫醒|密码|名字)");

    private static final DateTimeFormatter ABS_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /**
     * 尝试用规则解析一句话。
     *
     * @param utterance 老人原话（ASR 转写结果）
     * @param now       当前时间（由调用方传入，便于测试与保证同一请求内时间一致）
     * @return 命中则返回工具调用；未命中或不确定返回 {@link Optional#empty()}
     */
    /**
     * 「再说一遍」——<b>不是工具</b>，是"把上一条播报原样重念"这个动作。
     * <p>
     * 它没有参数、也不查库，所以不进 {@code TOOL_SPECS}（那是给模型看的工具清单）；
     * 它只是一个特殊工具名，让 {@code VoiceCommandService} 在<b>分发之前</b>认出这件事，
     * 从而在"取走待确认件"之前就把它拦下来——
     * 否则老人一句「再说一遍」会把待确认的动作取出来丢掉，他再说「好」时
     * 系统会答"没有等您确认的事了"，而他什么都没做错。
     */
    public static final String REPLAY_TOOL = "__replay";

    /**
     * 「我忘了吃 / 这顿没吃」——<b>同样不是工具</b>，是"按这一顿的时间档位回他一句"这个动作。
     * <p>
     * 与 {@link #REPLAY_TOOL} 同一路做法：不进 {@code TOOL_SPECS}（那是给模型看的工具清单），
     * 只是一个特殊工具名，让 {@code VoiceCommandService} 在分发时认出这件事，去算该回哪一句。
     * <p>
     * <b>为什么不落回模型（S4，2026-09-25）</b>：这句话没有对应工具，模型只能去凑最像的那一个
     * ——最像的是 {@code stop_medicine}（把整盒药停掉）。而且"回哪一句"要按
     * {@code DoseTimeline.doseWindowReply} 那条时间线来算，<b>模型手里没有 T，算不出来</b>。
     */
    public static final String FORGOT_DOSE_TOOL = "__forgot_dose";

    /**
     * 「再说一遍」的各种说法。
     * <p>
     * <b>刻意要求带量词</b>（一遍/一次/一下）：光说「再说」在生活里是"回头再说吧"，
     * 那是一句结束语，不是要求重念。少了这个限制，老人一句「这个回头再说」会被当成重播。
     * <p>
     * 「你刚才说什么」也要认，但<b>必须带「你/您」</b>：否则「医生<b>说什么时候</b>吃」
     * 里的那个"说…什么"会被当成反问——而那是老人最常问的一句话之一。
     */
    private static final Pattern REPLAY_REQUEST = Pattern.compile(
            "再(?:说|念|讲|读)一[遍次下回]"
                    + "|重复一[遍次下]"
                    + "|没听(?:清|见|到)"
                    + "|听不(?:清|见|到)"
                    + "|(?:你|您)(?:刚才|刚刚)?说的?(?:是)?什么");

    /**
     * 整句就是「说什么」的写法（「说什么？」「你说什么」）——这类要<b>整句匹配</b>，
     * 不能像上面那样用 {@code find}：否则「我该<b>说什么</b>好」也会中。
     */
    private static final Pattern REPLAY_WHAT_DID_YOU_SAY = Pattern.compile(
            "^(?:你|您)?说什么[呀啊了吗呢]*[？?。！!]*$");

    /**
     * 这些字眼说明他不是没听清，而是在说别的事——最典型的是
     * 「药盒上那行小字我<b>看不清</b>」（{@code SELF_LIMITATION}，答不出有效期）。
     * 只要句子里有它们，就不当重播请求。
     */
    private static final Pattern NOT_A_REPLAY = Pattern.compile("耳朵|耳背|小字|字太|看不清|不认识字|不认字");

    /**
     * 「今日养生」那张卡片（2026-09-26 加；卡片原名「今日一课」，同日改名）。
     * <p>
     * 为什么这一条要有规则层：老人说「把今日养生念给我听」是一句<b>句式固定、只会这么说</b>的话，
     * 交给模型判白白多花一次往返；而它的代价很清楚 —— 判不中时老人听到的不是"念课文"，
     * 而是一句答非所问的解释，他会以为这功能没有。
     * <p>
     * <b>必须带卡片的名字</b>（"养生"或旧名里的"课"）：老人平时说「念给我听」「读一下」
     * 指的是别的东西（药盒、说明书），光凭动词会把一大片日常说法抢过来。
     * <p>
     * <b>旧名字与听错的话要一并认</b>：少爷实测那次，老人说的是「帮我读一下，今日一刻」——
     * ASR 把「一课」听成了「一刻」，交给模型才认出来。规则层也把这两个错听形收进来
     * （{@code 一刻(?!钟)}，别去抢「等一刻钟」那种正常说法）。
     */
    private static final Pattern LESSON_WORD = Pattern.compile(
            // 现名：今日养生 / 养生小知识 / 健康小贴士
            "(?:今日|每日|每天|今天|今儿|这|那)[的个]*(?:养生|健康(?:小)?(?:知识|贴士))"
                    + "|养生|健康小知识|健康小贴士"
                    // 旧名（老人这么叫了照样办）与常见的听错形
                    + "|(?:今日|每日|每天|今天|今儿|这|那)[的个]*一?课|一课|一刻(?!钟)|一客"
                    + "|科普");

    /** 让他念的那几种说法 */
    private static final Pattern LESSON_SPEAK_VERB = Pattern.compile(
            "(念|读|讲|听|播放|播报|说给我听|念给我听|读给我听|讲给我听|听听|放一放)");

    /** 要换一篇的那几种说法 */
    private static final Pattern LESSON_REFRESH_VERB = Pattern.compile(
            "(换一?[篇个]|再换|重新生成|再来一?[篇个]|不想听|不要这篇|换个)");

    /**
     * 「接着念」—— 一段念完、我们问了「接着念下一段吗」之后，他回的那一声。
     * <p>
     * 用<b>整句匹配</b>：多带几个字（「接着念一下那个降压药的说明」）就说明他要的不是课文，
     * 那是另一件事。
     * <p>
     * ⚠️ 光杆「继续 / 接着」在什么场合都会命中这一条。这一点是可以接受的：
     * 正在补答（加药的追问链）时，补答那条路排在前面、会先把这句接走
     * （见 {@code VoiceCommandService#tryContinueSlotFilling}）；
     * 真正会被它抢走的只剩"老人对着屏幕随口一句继续"，而那多半就是想让养生课往下念。
     * <p>
     * 刻意<b>不收「念吧 / 读吧」</b>：那是「要不要我再念一遍」的回答（{@link #REPLAY_TOOL} 那条路），
     * 收进来会把重播抢成"念养生课"——他明明是要听刚才那句话，结果从头念起一篇课文。
     */
    private static final Pattern LESSON_CONTINUE = Pattern.compile(
            "^(好|行|嗯)?[，,]?(那就|那就再|再来)?(接着|接下去|继续|往下)(念|读|说|讲|放|来)?"
                    + "(吧|啊|呗|呀|呢)?[。！，,]?$");

    /**
     * 「不听了」—— 同一个处境里的拒绝。
     * <p>
     * 必须带「听 / 念 / 读」三个字之一：光一句「不用了」「算了」别处也在用
     * （问他要不要带路、要不要改药，他都答这两个字），收进来会把那些一并抢走。
     * <p>
     * ⚠️ 「不想听了」<b>不</b>归这一条：{@link #LESSON_REFRESH_VERB} 里的「不想听」先命中，
     * 那是有意保留的老口径 —— 他嫌这篇不好要换一篇。
     */
    private static final Pattern LESSON_STOP = Pattern.compile(
            "^(好|行)?[，,]?(先)?(不|别|不再|不用)(听|念|读)了?(吧|啊|呗|呀)?[。！，,]?$");

    /**
     * 整句就是「今日一课」四个字（可能带个语气词）—— 也是要念。
     * 用<b>整句匹配</b>而不是 find，否则「今日一课里说的那个药能不能吃」也会被当成"念一遍"，
     * 而那是一句真正的提问，念一遍课文答不了它。
     */
    private static final Pattern LESSON_ALONE = Pattern.compile(
            "^[^，。！？?]{0,10}?(?:一课|一刻|一客|养生|科普)[呢呀啊吧。！？?,，]*$");

    /**
     * 带这些字说明他是在<b>问</b>课文里的事，不是要听一遍（「一课里说的鸡蛋能不能吃吗」）。
     */
    private static final Pattern LESSON_QUESTION_HINT = Pattern.compile(
            "(吗|呢\\?|能不能|可不可以|是不是|对不对|为什么|怎么[办做吃]|要不要|有没有)");

    /**
     * 每日一课那两个按钮：念一遍 / 换一篇。
     * <p>
     * 命中就返回一个正常的 {@code RuleMatch}（工具 {@link DailyLessonAction#TOOL_NAME}），
     * 不像「再说一遍」那样是个特殊动作 —— 它确实对应一个工具，只是没有副作用而已。
     */
    private Optional<RuleMatch> tryDailyLessonAction(String text) {
        boolean mentionsLesson = LESSON_WORD.matcher(text).find();
        String trimmed = text.trim();

        // 「换一篇」先判：这类句子里往往也带"听"字（「这篇不想听，换一篇」），
        // 先判它才不会被"念"那条抢走。
        // 它<b>不强制要求带"课"字</b>：老人看着卡片说「换一篇」时不会把"课"说出来。
        // 但没有"课"字又带了"药"字（「把降压药换一个」）时不认 —— 那更可能是要改药箱。
        if (LESSON_REFRESH_VERB.matcher(text).find() && (mentionsLesson || !text.contains("药"))) {
            return Optional.of(new RuleMatch(DailyLessonAction.TOOL_NAME,
                    Map.of("action", DailyLessonAction.REFRESH.id()), "lesson/refresh", false));
        }

        // 「接着」和「不听了」都不带"养生""课"这些字 —— 它们是<b>对我上一句问话的回答</b>，
        // 所以不能等 mentionsLesson 那道闸。整句匹配已经把范围收得够窄（见两个常量的说明）。
        if (LESSON_CONTINUE.matcher(trimmed).matches()) {
            return Optional.of(new RuleMatch(DailyLessonAction.TOOL_NAME,
                    Map.of("action", DailyLessonAction.SPEAK.id()), "lesson/continue", false));
        }
        if (LESSON_STOP.matcher(trimmed).matches()) {
            return Optional.of(new RuleMatch(DailyLessonAction.TOOL_NAME,
                    Map.of("action", DailyLessonAction.STOP.id()), "lesson/stop", false));
        }

        if (!mentionsLesson) {
            return Optional.empty();
        }
        boolean asking = LESSON_QUESTION_HINT.matcher(text).find();
        if (!asking && (LESSON_SPEAK_VERB.matcher(text).find() || LESSON_ALONE.matcher(trimmed).matches())) {
            return Optional.of(new RuleMatch(DailyLessonAction.TOOL_NAME,
                    Map.of("action", DailyLessonAction.SPEAK.id()), "lesson/speak", false));
        }
        return Optional.empty();
    }

    /**
     * 这一句是不是在要求「把上一条播报再念一遍」。
     * <p>
     * 为什么它不返回 {@code RuleMatch} 的普通形态、而要有自己的常量：
     * 它对应的<b>不是一个工具</b>，没有参数、不查库，只是"重播"这个动作。
     * 详见 {@link #REPLAY_TOOL}。
     */
    private Optional<RuleMatch> tryReplay(String text) {
        if (NOT_A_REPLAY.matcher(text).find()) {
            return Optional.empty();
        }
        String trimmed = text.trim();
        if (REPLAY_REQUEST.matcher(trimmed).find()
                || REPLAY_WHAT_DID_YOU_SAY.matcher(trimmed).matches()) {
            return Optional.of(new RuleMatch(REPLAY_TOOL, Map.of(), "replay/again", false));
        }
        return Optional.empty();
    }

    public Optional<RuleMatch> resolve(String utterance, LocalDateTime now) {
        if (utterance == null || utterance.isBlank()) {
            return Optional.empty();
        }
        String text = normalizeClock(normalize(utterance));

        // 「今日一课」排在最前：句子里一旦说死了"课"这个字，他要的就是那张卡片上的按钮。
        // 放后面会被「再说一遍」抢走（「今日一课再念一遍」里既有课、又有"再…一遍"）——
        // 而他要的是重念<b>课文</b>，不是重念我上一条播报。
        Optional<RuleMatch> lesson = tryDailyLessonAction(text);
        if (lesson.isPresent()) {
            return lesson;
        }

        // 「再说一遍」排在最前：它是对"我上一条播报"提出的要求，与他说了什么内容无关。
        // 放在后面就有风险——「我没听清药名」这种句子里带着"药"，会被别的规则抢走。
        Optional<RuleMatch> replay = tryReplay(text);
        if (replay.isPresent()) {
            return replay;
        }

        Optional<RuleMatch> reminder = tryReminder(text, now);
        if (reminder.isPresent()) {
            return reminder;
        }
        // 「帮我记一下血压」排在加药箱之前：这类句子里没有药名也没有药箱，
        // 两边撞不上；而放在提醒之后是必须的——「提醒我量血压」是建提醒，不是记血压。
        Optional<RuleMatch> vital = tryRecordVitalSign(text);
        if (vital.isPresent()) {
            return vital;
        }
        Optional<RuleMatch> boxAdd = tryAddMedicineBox(text);
        if (boxAdd.isPresent()) {
            return boxAdd;
        }
        Optional<RuleMatch> finished = tryFinishMedicineBox(text);
        if (finished.isPresent()) {
            return finished;
        }
        Optional<RuleMatch> discardExpired = tryDiscardExpiredMedicine(text);
        if (discardExpired.isPresent()) {
            return discardExpired;
        }
        Optional<RuleMatch> stopped = tryStopMedicine(text);
        if (stopped.isPresent()) {
            return stopped;
        }
        // 改药箱排在「吃完 / 扔掉 / 不吃」之后：那三句各有把话说死的字（完·光·没了 / 过期+扔 / 不吃），
        // 句式上不会撞车；而「改」是一个很宽的字，让它最后走，前面几条确定的先落地
        Optional<RuleMatch> updated = tryUpdateMedicineBox(text);
        if (updated.isPresent()) {
            return updated;
        }
        Optional<RuleMatch> acknowledged = tryAcknowledgeAlerts(text);
        if (acknowledged.isPresent()) {
            return acknowledged;
        }
        // 「我忘了吃」必须排在「我吃了」前面（S4，2026-09-25）：
        // 两句里都有药名，而 tryTookMedicine 的「光报了个药名、没说吃」那一支会把
        // 「我忘了吃降压药」读成「您是说我吃过降压药了吗」——意思正好说反。
        // 排在它前面只改这一件事，其余各条的相对次序一个字没动。
        Optional<RuleMatch> forgot = tryForgotDose(text);
        if (forgot.isPresent()) {
            return forgot;
        }
        Optional<RuleMatch> took = tryTookMedicine(text);
        if (took.isPresent()) {
            return took;
        }
        return tryNotifyFamily(text);
    }

    /**
     * 「帮我记一下血压」「我刚量了血压」「血糖测了，记一下」这类 —— <b>要当场把数记下来</b>。
     * <p>
     * ⚠️ 与「带他去健康记录页」的区别就在这一个字上：他说「记 / 量 / 测」是<b>要办</b>，
     * 说「看 / 在哪 / 怎么」是<b>要带路</b>。{@link #VITAL_VIEW_WORD} 先把后者排除掉，
     * 剩下的才走记录。
     * <p>
     * 能抽到的字段全抽（见 {@link VitalSlotParser}），抽不到的留空 ——
     * 那正是要<b>追问</b>的信号：命中了才有人去问，不命中就只剩「我没听懂」，
     * 或者更糟：被模型当成"想去看看那个页面"。
     * <p>
     * 一个数都没抽到时也要照样返回命中：他刚说「帮我记一下血压」，
     * 接下来那句「一百五」得有地方接（见 {@link VitalSignDraft}）。
     */
    private Optional<RuleMatch> tryRecordVitalSign(String text) {
        if (VITAL_VIEW_WORD.matcher(text).find()) {
            return Optional.empty();
        }
        // 「提醒我量血压」要的是设个闹钟，不是现在就报数。
        // 与 tryStopMedicine 同一道闸（见那里的说明）：句子里出现「提醒/闹钟/叫醒/响」的
        // 一律不在这里认，宁可漏判交给模型——模型看得到上下文，会去建提醒。
        // 认错的代价是老人还没量就被追问「高压是多少」，而他会以为自己说错了。
        if (REMINDER_TALK.matcher(text).find()) {
            return Optional.empty();
        }
        if (!VITAL_RECORD_VERB.matcher(text).find()
                && !VITAL_HELP_ME.matcher(text).find()
                && !VITAL_SIGN_FIRST_VERB.matcher(text).find()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        String signType = VitalSlotParser.signTypeOf(text);
        if (signType != null) {
            args.put("signType", signType);
        }
        VitalSlotParser.Slots slots = VitalSlotParser.parse(text);
        if (slots.systolic() != null) {
            args.put("systolic", slots.systolic());
        }
        if (slots.diastolic() != null) {
            args.put("diastolic", slots.diastolic());
        }
        if (slots.pulse() != null) {
            args.put("pulse", slots.pulse());
        }
        if (slots.glucose() != null) {
            args.put("glucose", slots.glucose().doubleValue());
        }
        if (slots.timing() != null) {
            args.put("timing", slots.timing());
        }
        log.info("规则层命中记血压血糖 - 抽到: {}", args.keySet());
        // 必须二次确认（少爷 2026-10-06 定，见 ALWAYS_CONFIRM 里那一行的说明）：
        // 一句话把数说全的也先念一遍「高压150、低压95，对吗」，他点头才写。
        // ⚠️ 这里那个 true 不能省：规则层进来时走的是本方法的 needsConfirmation，
        //    ALWAYS_CONFIRM 只在模型层那条路上生效（两条路的判据并不共用）。
        //    只加清单、不改这里 ⇒ 规则层那句「血压150/95」照样直接落库，两条路又岔开。
        return Optional.of(new RuleMatch(VitalSignDraft.TOOL, args, "vital/record", true));
    }

    /**
     * 「医生今天给我开了一盒药，帮我加入药箱」这类。
     * <p>
     * 能抽到的字段全抽（见 {@link DrugBoxSlotParser}），缺的不编——
     * 一个字段都没抽到（老人只说「帮我加入药箱」）也照样返回命中，
     * 因为那正是要<b>追问</b>的信号：命中了才有人去问，不命中就只剩「我没听懂」。
     * <p>
     * 这句话能力有限（认不出长句里的药名），但它在<b>两个模型都挂掉</b>时是唯一的一层，
     * 而老人补答（「999感冒灵」「一天两次」）恰好都是短句，规则层吃得下。
     */
    private Optional<RuleMatch> tryAddMedicineBox(String text) {
        if (!BOX_ADD.matcher(text).find() || BOX_QUERY.matcher(text).find()) {
            return Optional.empty();
        }
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse(text);
        Map<String, Object> args = new LinkedHashMap<>();
        if (slots.hasDrugName()) {
            args.put("drugName", DrugNameSuggester.spokenDrugName(slots.drugName()));
        }
        if (slots.hasQuantity()) {
            // 数连单位一起传下去：要不要乘一盒装量得看药品库的规格，
            // 那是工具侧的活（见 AiToolServiceImpl#resolveTotalQuantity），规则层不查库
            args.put("totalQuantity", slots.quantityCount());
            args.put("totalQuantityUnit", slots.quantityUnit());
        }
        if (slots.hasDosage()) {
            args.put("dosage", slots.dosage());
        }
        if (slots.hasFrequency()) {
            args.put("frequency", slots.frequency());
        }
        if (slots.durationDays() != null) {
            args.put("durationDays", slots.durationDays());
        }
        log.info("规则层命中加药箱 - 抽到: {}", args.keySet());
        // 需要确认：药名与用法听岔一个，写进去的就是要一直照着吃的记录
        return Optional.of(new RuleMatch(MedicineBoxDraft.TOOL_NAME, args, "medicine-box/add", true));
    }

    /**
     * 「帮我把药箱里的小柴胡颗粒改成一天吃一次」这类——改已记在药箱里的档案。
     * <p>
     * <b>能抽到的字段全抽、抽不到的不编</b>（与加药那条同一个写法）：老人只说
     * 「帮我修改药箱里的小柴胡颗粒」时，args 里只有药名——那正是要<b>追问</b>的信号，
     * 命中了才有人接着问「您想改哪一项」，不命中就只剩「我没听懂」。
     * <p>
     * <b>整句必须提到药或药箱</b>，否则「改成六点吃」这种句子会被当成改药箱：
     * 他要改的很可能是提醒时间，而那件事归 {@code create_reminder} / {@code cancel_reminder}。
     * 宁可漏判交给模型（它看得到上下文），也不要错判到药箱上。
     * <p>
     * 刻意<b>不把「一共买了多少」拉进来</b>：那句话里没有"改"字，
     * 而「买了」在「我买了阿司匹林」里是<b>要往药箱里加一盒新的</b>——
     * 拉进来的代价是把加药认成改药。它照旧留给模型，规则层只做它拿得准的那一半。
     */
    private Optional<RuleMatch> tryUpdateMedicineBox(String text) {
        if (!BOX_UPDATE_VERB.matcher(text).find() || NOT_BOX_UPDATE.matcher(text).find()) {
            return Optional.empty();
        }
        // 问句（「怎么改」「药箱里还有几种」）不在这里接：他在问路，不是在让你动手。
        // 与 BOX_ADD 共用同一份问句词表，别各写一份
        if (BOX_QUERY.matcher(text).find()) {
            return Optional.empty();
        }
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse(text);
        if (!text.contains("药箱") && !DRUG_MENTION.matcher(text).find() && !slots.hasDrugName()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        if (slots.hasDrugName()) {
            // 与加药同一步：削掉「我/把/的」这类挂在名字上的废字。
            // 削不掉就配不上药箱里那一盒（两头互不包含），老人要改的药就改不着
            args.put("drugName", DrugNameSuggester.spokenDrugName(slots.drugName()));
        }
        if (slots.hasDosage()) {
            args.put("dosage", slots.dosage());
        }
        if (slots.hasFrequency()) {
            args.put("frequency", slots.frequency());
        }
        if (slots.hasExpiryDate()) {
            args.put("expiryDate", slots.expiryDate());
        }
        if (slots.quantityCount() != null) {
            // 数连单位一起传下去：要不要乘一盒装量得看药品库的规格，
            // 那是工具侧的活（见 AiToolServiceImpl#resolveTotalQuantity），规则层不查库
            args.put("totalQuantity", slots.quantityCount());
            args.put("totalQuantityUnit", slots.quantityUnit());
        }
        if (slots.durationDays() != null) {
            args.put("durationDays", slots.durationDays());
        }
        log.info("规则层命中改药箱 - 抽到: {}", args.keySet());
        // 需要确认：改的是他往后一直照着吃的记录，还连着明天的用药日历与已排的提醒
        return Optional.of(new RuleMatch(MedicineBoxDraft.UPDATE_TOOL_NAME, args,
                "medicine-box/update", true));
    }

    // ── 提醒：相对时间 ──────────────────────────────────────────────────────
    private Optional<RuleMatch> tryReminder(String text, LocalDateTime now) {
        // 必须同时有提醒动词，否则「一小时后吃药」这种陈述句不认（可能只是自言自语）
        Matcher verbMatcher = REMIND_VERB.matcher(text);
        if (!verbMatcher.find()) {
            return Optional.empty();
        }

        Integer delayMinutes = extractDelayMinutes(text);
        String content = extractContent(text);

        if (delayMinutes != null) {
            if (content.isEmpty()) {
                // 有时间但说不清要提醒什么，交给模型追问
                return Optional.empty();
            }
            LocalDateTime at = now.plusMinutes(delayMinutes);
            if (!at.isAfter(now)) {
                return Optional.empty();
            }
            return Optional.of(buildReminder(content, text, delayMinutes, at, "relative-time"));
        }

        // 绝对钟点
        Matcher clock = ABSOLUTE_CLOCK.matcher(text);
        LocalDateTime resolved = null;
        String dayHint = null;
        String periodHint = null;
        while (clock.find()) {
            String day = clock.group(1);
            String period = clock.group(2);
            Integer hour = parseNumber(clock.group(3));
            if (hour == null || hour > 24) {
                continue;
            }
            boolean half = "半".equals(clock.group(4));
            Integer minute = half ? 30 : parseMinuteOf(clock.group(4));
            LocalDateTime candidate = resolveClock(now, day, period, hour, minute);
            if (candidate != null) {
                resolved = candidate;
                dayHint = day;
                periodHint = period;
            }
        }
        // 口语时段（「晚饭后」「睡前」）里没有钟点数字，ABSOLUTE_CLOCK 认不出来，单独补一条路。
        // 没有它，「每天晚饭后提醒我吃药」这句只能落到模型层去猜一个钟点，
        // 而规则层是唯一「模型全挂了也还能用」的一层——老人最常说的恰恰就是这种说法
        if (resolved == null) {
            LocalTime colloquial = ReminderTimeResolver.colloquialSlot(text);
            if (colloquial != null) {
                resolved = LocalDateTime.of(now.toLocalDate(), colloquial);
                periodHint = "colloquial";
            }
        }
        if (resolved == null || content.isEmpty()) {
            return Optional.empty();
        }
        // 「每 N 天」与「每天」同属重复：这两种说法都要允许时间顺延到下一次
        Integer repeatDays = ReminderTimeResolver.repeatDaysOf("", text);
        boolean repeating = repeatDays != null;
        // 已过的时间不猜：一次性提醒里可能是老人说错了，交给模型处理更稳妥。
        // 但「每天」是他自己说的词，顺延到明天是这句话唯一的自洽读法，不算猜
        //（他 20:00 说「每天晚饭后吃药」，今天的 18:00 早过了，但他要的是以后每天）
        if (resolved.isBefore(now) && !repeating) {
            log.debug("规则层跳过：钟点已过（{}）", resolved);
            return Optional.empty();
        }
        resolved = ReminderTimeResolver.firstOccurrence(resolved, repeating, now);

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", content);
        args.put("absoluteTime", resolved.format(ABS_TIME_FMT));
        putRepeat(args, text);
        putDrugName(args, content);
        String rule = "absolute-time"
                + (dayHint != null ? "/" + dayHint : "")
                + (periodHint != null ? "/" + periodHint : "")
                + repeatSuffix(repeatDays);
        return Optional.of(new RuleMatch("create_reminder", args, rule, true));
    }

    private RuleMatch buildReminder(String content, String text, int delayMinutes,
                                    LocalDateTime at, String rule) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", content);
        args.put("delayMinutes", delayMinutes);
        args.put("absoluteTime", at.format(ABS_TIME_FMT));
        putRepeat(args, text);
        putDrugName(args, content);
        return new RuleMatch("create_reminder", args,
                rule + repeatSuffix(ReminderTimeResolver.repeatDaysOf("", text)), true);
    }

    /** 规则名里的重复段：日志要能一眼看出这一条是每天还是每 N 天 */
    private static String repeatSuffix(Integer repeatDays) {
        if (repeatDays == null) {
            return "";
        }
        return repeatDays >= 2 ? "/interval" + repeatDays : "/daily";
    }

    /**
     * 老人说了「每天」或「每 N 天」就把重复方式带上。
     * <p>
     * 疗程天数抽得到就带（「先吃一周」→ 7），<b>抽不到就留空</b>：留空在工具侧表示
     * 「不设结束日」，而「没说吃多久」正该被追问（判据见 {@code ReminderDraft}，
     * 与加药箱的槽位追问是同一套机制）。这里编一个 7 天就等于替医生定了疗程。
     */
    private void putRepeat(Map<String, Object> args, String text) {
        Integer repeatDays = ReminderTimeResolver.repeatDaysOf("", text);
        if (repeatDays == null) {
            return;
        }
        if (repeatDays >= 2) {
            args.put("repeat", "interval");
            args.put("intervalDays", repeatDays);
        } else {
            args.put("repeat", "daily");
        }
        Integer durationDays = DrugBoxSlotParser.parse(text).durationDays();
        if (durationDays != null) {
            args.put("durationDays", durationDays);
        }
    }

    /**
     * 正文里能认出药名时补上 {@code drugName}。
     * <p>
     * 补它做什么：{@code create_reminder} 的 schema 里写着「这条提醒与吃药有关时传 drugName，
     * 便于老人端渲染成『用药提醒』」，{@code ElderReminderServiceImpl.push} 正是据此选标题
     * （有药名 →「💊 用药提醒」，无 →「⏰ 定时提醒」）。模型路径会填，而规则层——
     * 也就是老人最高频的那条路——原来不填，于是老人说「提醒我吃降压药」，
     * 到点看到的标题却是「定时提醒」。
     * <p>
     * <b>判据刻意保守（「宁可不填，不可填错」）</b>：
     * <ol>
     *   <li>必须<b>以药品特征词结尾</b>——否则「吃苹果」会被当成吃某种叫「苹果」的药；</li>
     *   <li>长度 2–8——单字的「药」（「提醒我吃药」）不是药名，太长的多半截多了别的话；</li>
     *   <li>不含时间词——「提醒我十点吃降压药」的正文是「十点吃降压药」，
     *       这时该留空而不是把「十点吃降压药」整个当药名。</li>
     * </ol>
     * <p>
     * <b>返回值必须是 content 的子串</b>：纠错时 {@code VoiceDrugNameResolver.applyCorrection}
     * 用 {@code content.replace(drugName, 候选)} 把正文里的药名换掉，不是子串就换不动，
     * 老人到点听到的还是错名。本方法只取 content 的一段前缀，天然满足。
     * <p>
     * 已知的取舍：老人说「提醒我吃阿司匹林」（没有剂型后缀）时不填——宁可标题朴素一点，
     * 也不要为了好看去猜一个可能不是药的名字。
     */
    private void putDrugName(Map<String, Object> args, String content) {
        String drugName = extractDrugName(content);
        if (drugName != null) {
            // 削掉前后挂着的「我 / 把 / 的」这类废字。削的只是前缀和后缀，
            // 结果仍是 content 的子串，上面那条「必须是子串」的规矩不会破。
            args.put("drugName", DrugNameSuggester.spokenDrugName(drugName));
        }
    }

    /** 认得出返回药名，认不出返回 null。见 {@link #putDrugName} 的判据说明。 */
    private String extractDrugName(String content) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        String rest = content.substring(DrugNameSuggester.leadingVerbLength(content)).trim();
        if (rest.length() < 2 || rest.length() > MAX_DRUG_NAME_LENGTH) {
            return null;
        }
        if (!endsWithDrugWord(rest)) {
            return null;
        }
        if (TIME_NOISE.matcher(rest).find()) {
            return null;
        }
        return rest;
    }

    /**
     * 是否「以药品特征词结尾」。
     * <p>
     * 复用 {@link #DRUG_MENTION} 而不是另写一个结尾锚定的正则：两份同义的模式迟早会走散，
     * 到时候「什么算药」这件事就有两个答案了。这里只需要额外要求匹配落在末尾。
     */
    private boolean endsWithDrugWord(String rest) {
        Matcher matcher = DRUG_MENTION.matcher(rest);
        while (matcher.find()) {
            if (matcher.end() == rest.length()) {
                return true;
            }
        }
        return false;
    }

    /** 「半小时后」「一小时后」「30分钟后」→ 分钟数；识别不出返回 null */
    private Integer extractDelayMinutes(String text) {
        if (HALF_HOUR.matcher(text).find()) {
            return 30;
        }
        Matcher hours = RELATIVE_HOURS.matcher(text);
        if (hours.find()) {
            Integer n = parseNumber(hours.group(1));
            if (n != null && n > 0 && n <= 24) {
                return n * 60;
            }
        }
        Matcher minutes = RELATIVE_MINUTES.matcher(text);
        if (minutes.find()) {
            Integer n = parseNumber(minutes.group(1));
            if (n != null && n > 0 && n <= 24 * 60) {
                return n;
            }
        }
        return null;
    }

    /**
     * 抽出「要做的事」。
     * 取提醒动词之后到标点为止的片段，再剥掉残留的时间尾巴
     * （「提醒我1个小时后吃药」→「吃药」）与语气词。
     */
    private String extractContent(String text) {
        Matcher m = REMIND_CONTENT.matcher(text);
        String raw = null;
        while (m.find()) {
            String candidate = m.group(1).trim();
            if (!candidate.isEmpty()) {
                raw = candidate;
            }
        }
        if (raw == null) {
            return "";
        }
        // 提醒动词在前、时间在后的说法：「提醒我半个小时后吃药」
        raw = HALF_HOUR.matcher(raw).replaceFirst("");
        raw = RELATIVE_HOURS.matcher(raw).replaceFirst("");
        raw = RELATIVE_MINUTES.matcher(raw).replaceFirst("");
        // 去掉首尾的标点、连接词与语气词
        raw = raw.replaceAll("^[，。、,.:：；;\\s]+", "")
                .replaceAll("[，。、,.:：；;\\s]+$", "")
                .replaceAll("^(我|要|去|得|该|给)\\s*", "")
                .replaceAll("(一声|一下|呗|吧|啊|呀|哦|嘛|了)$", "")
                .trim();
        raw = stripLeadingTimeWords(raw);
        // 间隔说法的残留：「两天提醒我吃<u>一次</u>降压药」里的「一次」是「两天一次」的一部分，
        // 留着它念出来是「提醒您『吃一次降压药』」——比老人自己说的多一个词，
        // 他核对时会觉得系统改了他的话（V18）
        raw = raw.replaceAll("^(吃|服|用|喝)\\s*(?:一|1)次", "$1")
                 .replaceAll("^(?:一|1)次\\s*", "");
        // 太短的内容（如只剩「一声」）无意义，丢弃交给下一层
        if (raw.length() < 2) {
            return "";
        }
        return raw;
    }

    /**
     * 剥掉正文开头的时间词，最多剥三轮（「每天」「晚饭后」是两个词，需要剥两次）。
     * <p>
     * 剥到剥不动为止而不是一次到位，是为了不依赖词表的书写顺序——词表里
     * 只要有「每天」和「晚饭后」两条，「每天晚饭后吃药」就能连着剥干净。
     */
    private String stripLeadingTimeWords(String content) {
        String result = content;
        boolean strippedAny = false;
        for (int round = 0; round < 3; round++) {
            String stripped = LEADING_TIME_WORD.matcher(result).replaceFirst("").trim();
            if (stripped.equals(result)) {
                break;
            }
            result = stripped;
            strippedAny = true;
        }
        // 「20:30的时候吃药」剥掉「20点30分」之后还剩「的时候吃药」——
        // 「的时候」是时间词的尾巴，留着到点会念成「该的时候吃药了」
        if (strippedAny) {
            result = LEADING_TIME_TAIL.matcher(result).replaceFirst("").trim();
        }
        return result;
    }

    /**
     * 把「日期提示 + 时段 + 钟点」换算成具体时刻。
     * 时段与钟点冲突（如「凌晨三点」hour=3 正常；「晚上三点」不合理）时返回 null，不猜。
     */
    private LocalDateTime resolveClock(LocalDateTime now, String day, String period,
                                       int hour, int minute) {
        int h = hour;
        if (period != null) {
            switch (period) {
                case "早上":
                case "早晨":
                case "上午":
                    if (h >= 1 && h <= 11) {
                        // 保持原值
                    } else if (h == 12) {
                        return null; // 「上午12点」歧义，不猜
                    } else {
                        return null; // 「上午15点」不合理
                    }
                    break;
                case "中午":
                    if (h < 11 || h > 13) {
                        return null;
                    }
                    break;
                case "下午":
                case "傍晚":
                    // 「下午3点」→15点；已说「下午15点」的老人原样保留
                    if (h < 12) {
                        h += 12;
                    }
                    break;
                case "晚上":
                case "夜里":
                case "凌晨":
                    if (h < 12) {
                        h += 12;
                    }
                    break;
                default:
                    return null;
            }
        } else if (h <= 6) {
            // 没说上午下午的「三点」可能指凌晨三点也可能指下午三点，不猜
            return null;
        }

        if (h > 23) {
            return null;
        }

        LocalDate date = now.toLocalDate();
        if (day != null) {
            switch (day) {
                case "明天": date = date.plusDays(1); break;
                case "后天": date = date.plusDays(2); break;
                case "大后天": date = date.plusDays(3); break;
                default: break; // 今天
            }
        }
        return LocalDateTime.of(date, java.time.LocalTime.of(h, Math.min(minute, 59)));
    }

    // ── 这盒吃完了 ──────────────────────────────────────────────────────────

    /**
     * 「降压药吃完了」「板蓝根喝光了」—— 整盒没了，让这盒药退出药箱。
     * <p>
     * <b>为什么必须先于 {@link #tryTookMedicine} 判</b>：
     * 「吃完了」里也有「吃完」两个字，{@link #TOOK_VERB} 一样会命中，
     * 而规则层是<b>短路</b>的——轮不到模型选工具，「这顿吃了」就把「整盒没了」吃掉了。
     * 老人嘴里这两句话只差一个字，靠模型去分反而更不稳，
     * 所以在规则层先用「完 / 光 / 没了」这几个字把话说死。
     * <p>
     * <b>反过来也要守住</b>：「我吃过了」「药吃了」里没有完/光/没，
     * 落回 {@code mark_dose_taken}；而「饭吃完了」提的不是药，这里直接放行不给命中。
     */
    private Optional<RuleMatch> tryFinishMedicineBox(String text) {
        if (!FINISH_VERB.matcher(text).find()) {
            return Optional.empty();
        }
        // 带剂型后缀的（「阿司匹林片吃完了」）先按标准药名抽
        Matcher named = DRUG_NAME_HINT.matcher(text);
        String drugName = null;
        if (named.find()) {
            drugName = named.group(1);
        } else {
            // 「降压药吃完了」这种不带剂型字的：取动词前面那一截当名字
            Matcher lead = FINISH_NAME_HINT.matcher(text);
            if (lead.find()) {
                String candidate = lead.group(1);
                if (candidate.length() <= MAX_DRUG_NAME_LENGTH
                        && !TIME_NOISE.matcher(candidate).find()) {
                    drugName = candidate;
                }
            }
        }
        // 既没提药、也没抽出名字 ⇒ 多半是「饭吃完了」这类，交给模型，别把药箱动了
        if (drugName == null && !DRUG_MENTION.matcher(text).find()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        if (drugName != null) {
            // 「阿司匹林我吃完了」抽出来的是「阿司匹林我」，不削掉「我」就配不上药箱里的
            // 「拜耳阿司匹林」（两头互不包含），这一步削不掉 = 老人吃完的药销不掉账
            args.put("drugName", DrugNameSuggester.spokenDrugName(drugName));
        }
        // 一律 true：认错盒子的代价是把一盒还能吃的药从列表里拿走
        return Optional.of(new RuleMatch(MedicineBoxDraft.FINISH_TOOL_NAME, args,
                "finish-box", true));
    }

    // ── 过期药扔了 ──────────────────────────────────────────────────────────

    /**
     * 「过期的阿司匹林我扔了」「那盒过期药丢掉不要了」—— 把已经过期的那盒从药箱拿走。
     * <p>
     * <b>两个意思都要出现</b>：{@link #DISCARD_EXPIRED_VERB}（扔/丢/倒/不要了）
     * 与 {@link #EXPIRED_WORD}（过期/失效/坏了）缺一不可。
     * 只认「扔」会把「这药能扔吗」当成丢弃；只认「过期」更糟——
     * 「过期的药还能吃吗」是纯粹的提问，按丢弃处理等于不问自答地把老人的药划掉。
     * <p>
     * <b>为什么排在 {@link #tryFinishMedicineBox} 之后</b>：三件事都动药箱，
     * 但「吃完了」有「完/光/没了」把话说死，句式上不会撞车，排后面只是让最确定的先走。
     * <p>
     * 落库前由 {@code WriteActionPolicy} 复述确认，执行时也只动<b>真的过期</b>的那盒
     *（没过期的会回一句「还没过期，不扔」），所以这里认错名字的代价可控。
     */
    private Optional<RuleMatch> tryDiscardExpiredMedicine(String text) {
        if (!DISCARD_EXPIRED_VERB.matcher(text).find() || !EXPIRED_WORD.matcher(text).find()) {
            return Optional.empty();
        }
        String drugName = extractNameAroundExpiry(text);
        // 没点药名（「过期药我扔了」）也认：那盒是谁由药箱那一步去认，
        // 而「过期 + 扔了」已经足够说明他要动药箱。
        // 但整句连「药」字都没有（「那个东西过期了，扔了」）就别接——可能说的是冰箱里的菜
        if (drugName == null && !DRUG_MENTION.matcher(text).find()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        if (drugName != null) {
            args.put("drugName", DrugNameSuggester.spokenDrugName(drugName));
        }
        return Optional.of(new RuleMatch(MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME, args,
                "discard-expired", true));
    }

    // ── 以后不吃了 ──────────────────────────────────────────────────────────

    /**
     * 「阿司匹林以后不吃了」「这个药我停了」—— 整种药撤出药箱，以后不再提醒。
     * <p>
     * <b>先过 {@link #REMINDER_TALK} 这道闸</b>：句子里出现「提醒/闹钟/叫醒/响」的一律不在这里认。
     * 因为「以后不用提醒我吃降压药了」同时具备否定词与药名，规则层只看字面会读成
     * 「把降压药撤了」—— 而老人要的可能只是<b>关掉闹钟、药照吃</b>。撤错一次，他明天就没药吃了。
     * 宁可漏判交给模型：模型看得到上下文，能反问一句「是这药不吃了，还是只是不提醒了」。
     * <p>
     * <b>第二道闸 {@link #ONE_OCCASION_TALK}（2026-09-25 加）</b>：句子里限定了「某一次 / 某一天」的，
     * 也不在这里认 —— 「今天这顿不吃了」「晚上那次不吃了」说的是<b>一顿</b>，不是整种药停用。
     */
    private Optional<RuleMatch> tryStopMedicine(String text) {
        // 三道闸，缺一不可：
        //   ① 必须真有否定动词（否则「吃了」这两个字会把「我吃过了」一起吞掉）
        //   ② 说的是「提醒」的，不是它（要的是关闹钟，药照吃）
        //   ③ 说的是「某一次 / 某一天」的，也不是它（要的是跳过一顿，不是停药）
        // 第 ③ 道是实测后补的：不加它，「今天这顿降压药不吃了」会被直接读成「这药以后不吃了」，
        // 老人一确认，整种药就从药箱撤掉、以后再也不提醒（见 ONE_OCCASION_TALK 的说明）。
        if (!STOP_VERB.matcher(text).find()
                || REMINDER_TALK.matcher(text).find()
                || ONE_OCCASION_TALK.matcher(text).find()) {
            return Optional.empty();
        }
        String drugName = null;
        Matcher named = DRUG_NAME_HINT.matcher(text);
        if (named.find()) {
            drugName = named.group(1);
        }
        // 抽不出名字时整句必须提过「药」——「我不吃饭了」里也有「不吃」，那不是药箱的事
        if (drugName == null && !DRUG_MENTION.matcher(text).find()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        if (drugName != null) {
            args.put("drugName", DrugNameSuggester.spokenDrugName(drugName));
        }
        return Optional.of(new RuleMatch(MedicineBoxDraft.STOP_TOOL_NAME, args,
                "stop-medicine", true));
    }

    // ── 「我知道了」（回应过期/缺药提醒）────────────────────────────────────

    /**
     * 老人对提醒本身的回应：「我知道了」「晓得了」「听见了」「明白了」。
     * <p>
     * <b>为什么必须与「我吃了」分成两个工具</b>：这两句都是短促的回应，
     * 老人说完就不再有别的动作了 —— 而认错方向的后果完全不对称：
     * 把「我知道了」当成本顿已服药，家属看到的是一条<b>假的服药记录</b>
     *（他明明只是听见了）；反过来把「我吃了」当成「知道了」，只是漏记一次服药。
     * 所以两者各要一个铁证：这条要「知道了/听见了/明白了」，
     * 记服药那条要「吃过/吃了/服了」。
     */
    private static final Pattern ACK_VERB = Pattern.compile(
            "(?:我)?(?:已经)?(?:知道了|晓得?了|听见了|听到了|明白了|了解了)");

    /**
     * 「回应提醒」这类话的长度上限。
     * <p>
     * 超过这个长度多半就不只是回应了。长句里夹着一句「知道了」时，
     * 老人真正想办的多半是别的（「这些事我早就都知道了真的不用再念了」
     * 里还有话没说完），规则层不替他总结，交给模型看全文。
     * <p>
     * <b>注意它排在哪一步之后</b>：本方法在「丢弃过期药」「以后不吃了」之后才轮到，
     * 所以「这个药过期了我知道了要扔掉」这种句子会先被丢弃那条认走 —— 那是对的，
     * 回应只是空转，动作才会真的动药箱，老人不必再说一遍。
     */
    private static final int MAX_ACK_LENGTH = 15;

    // ── 「我知道了」 ────────────────────────────────────────────────────────

    /**
     * 「我知道了」「晓得了」—— 回应「有药过期了 / 有药快吃完了」这句提醒。
     * <p>
     * <b>不需要二次确认</b>：这句话不写任何药品数据，只把今天的提醒记成「他听见了」。
     * 反问一句「您确定您知道了吗」既没意义，又会让老人以为没说清。
     * <p>
     * <b>要排掉含「吃过/吃了/服了」的句子</b>：老人可能一口气说
     * 「我知道了，药我吃了」—— 那是两件事，规则层不拆句，交给模型分两步办。
     * 一句话里既有回应又有动作时，抢着办一半比不办更糟。
     */
    private Optional<RuleMatch> tryAcknowledgeAlerts(String text) {
        if (!ACK_VERB.matcher(text).find() || text.length() > MAX_ACK_LENGTH) {
            return Optional.empty();
        }
        if (TOOK_VERB.matcher(text).find()) {
            return Optional.empty();
        }
        // ⚠️ 最后一个参数是 needsConfirmation：必须与 {@link WriteActionPolicy#ALWAYS_CONFIRM}
        //    里有没有它保持一致（2026-10-29 加进确认清单时同步改成 true）。
        //    这两处只要岔开，就会出现"从规则层说『我知道了』直接销、换个说法从模型层进来要先确认"——
        //    同一件事两条路两种待遇，而受伤的是老人（那条路没有当面核对的机会）
        return Optional.of(new RuleMatch(AlertAckService.ACK_ALERTS_TOOL_NAME,
                new LinkedHashMap<>(), "acknowledge-alerts", true));
    }

    // ── 他自认漏了这顿（S4）────────────────────────────────────────────────

    /**
     * 「我忘了吃降压药」「早上那顿没吃」——他自认这一顿漏了。
     * <p>
     * <b>只负责认出这一类、并把话里能拿到的两样带上</b>（药名 / 时段），
     * "该回他哪一句"由 {@code VoiceCommandService} 拿屏幕与库里的时间算
     * （见 {@code DoseTimeline#doseWindowReply}）—— 规则层看不到屏幕、也不查库。
     * <p>
     * <b>三道闸，少一道都会误伤</b>：
     * <ul>
     *   <li>{@link #ASKING}：「我今天<b>有没有</b>吃降压药」是<b>问</b>，不是自认漏了。
     *       少了这道闸，他每问一次服药情况，系统就替他宣判一次"这顿漏了"；</li>
     *   <li>{@link #FORGOT_ADVICE}：「<b>别忘</b>吃药」是在叮嘱，不是自认；</li>
     *   <li>{@link #FORGOT_FOOD}：「我忘了<b>吃饭</b>」不是药的事，交回模型。</li>
     * </ul>
     * <b>闸门只挡"明显不是这一类"的说法，不挡含糊的</b>：这句话<b>一个字都不写库</b>，
     * 答错一句的代价远小于"漏掉他说的那一句"——漏掉了他就只剩模型层的自由文本，
     * 而模型手里没有 T。所以像「我以后没吃了」这种两可的说法照认（它可能含"以后不吃了"的意思，
     * 但那件事另有 {@link #tryStopMedicine} 在前面接，而回答不落库、说错不致害）。
     * <p>
     * 带上 {@code drugName} / {@code timeSlot} 是为了让他<b>不用再说一遍</b>：
     * 「早上那顿没吃」里那个「早上」正是判断该回哪一句的关键（早上那顿早过了、晚上那顿还没到）。
     * <p>
     * <b>两样都没有（光秃秃一句「我忘了吃」）也照样认</b>：到点窗正开着时，最常说的就是这一句。
     * 认下来不代表一定答得上 —— 认不出是哪一顿时由 {@code VoiceCommandService} 退回模型层
     * （那里至少还能问一句「您说的是哪一盒药」），而不是在这里赌一把。
     */
    private Optional<RuleMatch> tryForgotDose(String text) {
        if (!FORGOT_DOSE.matcher(text).find()
                || FORGOT_ADVICE.matcher(text).find()
                || FORGOT_FOOD.matcher(text).find()
                || ASKING.matcher(text).find()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        String drugName = extractDrugNameAfterForgot(text);
        if (drugName != null) {
            args.put("drugName", drugName);
        }
        putSpokenTimeSlot(text, args);
        // 一个字都不写库、也不惊动家属，所以不需要二次确认 —— 这句话只是回他一句
        return Optional.of(new RuleMatch(FORGOT_DOSE_TOOL, args, "forgot-dose", false));
    }

    /**
     * 抽「他自认漏了这顿」那句话里的药名，抽不到返回 null。
     * <p>
     * <b>必须先取动词之后那一截</b>：「我忘了吃阿司匹林片」若拿 {@link #DRUG_NAME_HINT} 扫全句，
     * 它 {@code {2,6}} 那段汉字会从「了」字起算，抽出<b>「了吃阿司匹林片」</b>——
     * 名字错两个字，后面按它去今天那一顿里找就一条都对不上，老人听见的是「还未到这个药品的服药时间」。
     * <p>
     * 动词后面抽不到时（「阿司匹林片<b>我忘了吃</b>」，名字在动词前面）再扫全句。
     * 与 {@link #tryTookMedicine} 同一条做法：抽出来还要过 {@link DrugBoxSlotParser#looksLikeDrugName}
     * 与 {@link DrugNameSuggester#spokenDrugName} 两道，免得把「一次吃两片」这类说法当成药名。
     */
    private String extractDrugNameAfterForgot(String text) {
        Matcher verb = FORGOT_DOSE.matcher(text);
        if (verb.find()) {
            String after = matchDrugName(text.substring(verb.end()));
            if (after != null && DrugBoxSlotParser.looksLikeDrugName(after)) {
                return after;
            }
        }
        String anywhere = matchDrugName(text);
        return anywhere != null && DrugBoxSlotParser.looksLikeDrugName(anywhere) ? anywhere : null;
    }

    // ── 已服药 ──────────────────────────────────────────────────────────────
    /**
     * 「我吃了」这件事的判据：<b>句子里要有动作词</b>（吃了 / 服了 / 用过 / 喝了）。
     * <p>
     * <b>为什么光有药名不算（2026-09-21 端到端实测挖出，少爷拍板）</b>：
     * 原先这条分支是「说得出具体药名（「阿司匹林片」）就基本可确定在说药，直接认」，
     * 而且是 {@code needsConfirmation=false}——<b>不问一句就写库</b>。
     * 于是老人随口说一句药名，就成了「他今天吃过这顿药」：计划被置为已完成、
     * 消耗一条 medication_log，家属周报里多出一条<b>假记录</b>。
     * 实测的原话是「阿司匹林肠溶片是饭前吃还是饭后吃」——一句提问被记成了服药。
     * <p>
     * 这与项目既有红线「<b>「我知道了」≠「我吃了」</b>」是同一条尺子：
     * 两个工具各要铁证。同一个方法下面那条兜底分支本来就把 {@code TOOK_VERB} 当硬条件，
     * 只有这条 named 分支绕过了它——那是自相矛盾的漏网处，不是有意的设计。
     * <p>
     * <b>光报药名时的两条出路</b>：
     * <ul>
     *   <li>像是在问（含 {@link #ASKING} 的字眼）→ 交给模型去答，规则层不碰；</li>
     *   <li>其余（到点窗里正摆着待服的那一盒，他照着念了句名字）→ 认，但<b>要反问一句</b>
     *       「您是说我吃过 X 了吗」，他点「好」才写库。代价是他真吃了、只报名字时多听一句反问；
     *       换来的是他随口提一句药名不会被记成服药。</li>
     * </ul>
     */
    private Optional<RuleMatch> tryTookMedicine(String text) {
        Map<String, Object> args = new LinkedHashMap<>();
        Matcher name = DRUG_NAME_HINT.matcher(text);
        if (name.find()) {
            String candidate = DrugNameSuggester.spokenDrugName(name.group(1));
            // 这个正则从任意位置起算，长句里切出来的那一段未必是药名：
            // 「一次吃两片」会被切成「一次吃两片」，然后再一路当成「他吃过了」。
            // 判据只有 DrugBoxSlotParser 那一份（它已经会排掉用量/频率/日期/总量这些说法），
            // 不在这里再写第二条正则——两份判据迟早分叉，而分叉的表现是名字时对时错。
            if (!DrugBoxSlotParser.looksLikeDrugName(candidate)) {
                return Optional.empty();
            }
            args.put("drugName", candidate);
            putSpokenTimeSlot(text, args);
            if (!TOOK_VERB.matcher(text).find()) {
                // 光报了个药名、没说吃 —— 不算「我吃了」。
                // 但「他在说这盒药的档案」的句子必须让路（改用法/有效期/一共买了多少）：
                // 那些句子里的药名同样会被 DRUG_NAME_HINT 扫到，见 BOX_EDIT_HINT 的说明。
                if (BOX_EDIT_HINT.matcher(text).find()) {
                    return Optional.empty();
                }
                // 他在安排吃药（「医生说…先吃两个星期」）→ 让路给模型，别问"您吃过了吗"
                if (COURSE_HINT.matcher(text).find()) {
                    return Optional.empty();
                }
                return ASKING.matcher(text).find()
                        ? Optional.empty()
                        : Optional.of(new RuleMatch("mark_dose_taken", args,
                                "took-medicine/named-ask", true));
            }
            // 说得出具体药名 + 有动作词（「阿司匹林片我吃了」）→ 认。
            //
            // <b>但"认"不等于"不用确认"（2026-09-22 少爷加的保险，#1）</b>：
            // 原来这里一律 {@code false}（说了药名就放行），实测出的问题是——
            // 一天两顿的那种药，他一句「阿司匹林我吃了」，系统静默把某一顿销了账，
            // 而<b>他从头到尾没听见过系统记的是哪一顿</b>。少爷的处置是
            // 「销账前把『这一顿』念出来」：销账一律先确认，确认句里那个时段由
            // {@code AiToolServiceImpl#enrichMarkDoseTaken} 只读补齐后念给他核。
            return Optional.of(new RuleMatch("mark_dose_taken", args, "took-medicine/named", true));
        }
        boolean barePhrase = BARE_TOOK.matcher(text).matches();
        boolean mentionsDrug = DRUG_MENTION.matcher(text).find();
        boolean tookVerb = TOOK_VERB.matcher(text).find();
        // 光提「药」不算：还必须有「吃过/吃了/服了」这个动作词。
        // 少了这一道，凡含「药」字的句子都会落成「这顿已经吃了」——
        // 「降压药能不能和阿司匹林一起吃」「三点提醒我吃药」都会中招，
        // 老人每问一句药的事，系统就反问他一遍「您吃过药了吗」。
        if (!barePhrase && !(mentionsDrug && tookVerb)) {
            // 「我吃过饭了」这类：既没提药、也不是标准短句 —— 宁可交给模型，别误判成服药
            return Optional.empty();
        }
        // 「我吃过了」存在「吃过饭了」的歧义，「药都吃了」也没说清是哪种药 —— 都要先复述确认
        putSpokenTimeSlot(text, args);
        return Optional.of(new RuleMatch("mark_dose_taken", args, "took-medicine/ambiguous", true));
    }

    /**
     * 老人嘴里说了时段（「我<b>晚上</b>的阿司匹林肠溶片已经吃了」）就把 {@code timeSlot} 一并带上。
     * <p>
     * <b>为什么必须带上（2026-09-22 少爷实测）</b>：一天吃两次的药，今天的计划里有两行
     * （早上 / 晚上）。只给药名的话两行都匹配，工具只能回一句「还有多份药没确认」——
     * 而他明明已经说了「晚上」，等于系统没听见。当时把整份文件翻了一遍：
     * {@code timeSlot} 一次都没出现过，是他自己说了、系统自己扔了。
     * <p>
     * <b>口径走 {@link ReminderTimeResolver#slotBySpokenLabel}</b>（按屏幕标签反查），
     * 不能用 {@code DrugBoxSlotParser.inferTimeSlots} —— 那是排程口径，那里「晚上」归睡前；
     * 而老年说的「晚上那次」指的是标签写着「晚上」的那一行（evening）。用错口径会一行都对不上。
     * <p>
     * 抽不到就<b>不填</b>：让工具那边去问「早上还是晚上」，绝不在这里替他挑一顿。
     */
    private void putSpokenTimeSlot(String text, Map<String, Object> args) {
        String slot = ReminderTimeResolver.slotBySpokenLabel(text);
        if (slot != null) {
            args.put("timeSlot", slot);
        }
    }

    // ── 通知家属 ────────────────────────────────────────────────────────────
    private Optional<RuleMatch> tryNotifyFamily(String text) {
        Matcher family = RELATIVE_FAMILY.matcher(text);
        if (!family.find() || !NOTIFY_VERB.matcher(text).find()) {
            return Optional.empty();
        }
        // 把动词与称呼剥掉，剩下的就是要传达的内容
        String message = NOTIFY_VERB.matcher(text).replaceAll("")
                .replace(family.group(1), "")
                .replaceAll("^(我|一下|一声|说|要)\\s*", "")
                .replaceAll("^[，。、,.:：；;\\s]+", "")
                .trim();
        if (message.length() < 2) {
            // 只说「告诉女儿」没说内容，交给模型追问
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("message", message);
        args.put("target", family.group(1));
        // 会真的发出短信给家属，撤回不了，必须复述确认
        return Optional.of(new RuleMatch("notify_guardian", args, "notify-family", true));
    }

    // ── 工具方法 ────────────────────────────────────────────────────────────

    /**
     * 从「过期药扔了」这类句子里抽药名。
     * <p>
     * <b>不能直接拿 {@link #DRUG_NAME_HINT} 扫全句</b>：那句正则的汉字部分是
     * {@code {2,6}}，从「期」字起算照样能凑够六个字再加剂型，
     * 于是「过期的阿司匹林片我扔了」抽出来成了「期的阿司匹林片」——
     * 名字错一个字，AI 就会拿着这个不存在的名字去反问老人，这一环就白走了。
     * <p>
     * 所以先看「过期」<b>之后</b>那一截（名字通常跟在「过期的」后面），
     * 抽不到再回看<b>之前</b>那一截（也有老人把药名说在前头：「阿司匹林片过期了」）。
     */
    private String extractNameAroundExpiry(String text) {
        Matcher expired = EXPIRED_WORD.matcher(text);
        if (!expired.find()) {
            return matchDrugName(text);
        }
        String after = text.substring(expired.end())
                .replaceFirst("^(的|那盒|这盒|盒|药|了|，|。|、)+", "");
        String name = matchDrugName(after);
        return name != null ? name : matchDrugName(text.substring(0, expired.start()));
    }

    /**
     * 抽一句里第一个「带剂型后缀」的药名，抽不到返回 null。
     * <p>
     * 抽出来还要过一遍 {@link DrugNameSuggester#spokenDrugName}：正则是「汉字 + 剂型字」，
     * 它不在乎前面挂的是不是废话——「我把阿司匹林片吃完了」会把「我把阿司匹林片」整个当药名。
     */
    private String matchDrugName(String text) {
        Matcher matcher = DRUG_NAME_HINT.matcher(text);
        return matcher.find() ? DrugNameSuggester.spokenDrugName(matcher.group(1)) : null;
    }

    /** 全角转半角 + 去多余空白，避免 ASR 输出全角数字时匹配不上 */
    private String normalize(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (char c : input.toCharArray()) {
            if (c == 0x3000) {
                sb.append(' ');
            } else if (c >= 0xFF01 && c <= 0xFF5E) {
                sb.append((char) (c - 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    /**
     * 把冒号写的钟点改写成汉字写法（{@link #CLOCK_COLON}）。
     * 放在 {@link #normalize} 之后：全角「：」已在那一步变成半角，这里只需认半角。
     */
    private static String normalizeClock(String text) {
        return CLOCK_COLON.matcher(text).replaceAll("$1点$2分");
    }

    /** 分钟片段：「半」→30；「15分」→15；「十分」→10；无→0 */
    private Integer parseMinuteOf(String group) {
        if (group == null || group.isEmpty()) {
            return 0;
        }
        String digits = group.replace("分", "").trim();
        Integer v = parseNumber(digits);
        if (v == null || v > 59) {
            return 0;
        }
        return v;
    }

    /**
     * 阿拉伯数字或中文数字 → int；识别不出返回 null。
     * <p>
     * 真源在 {@link ChineseNumberParser}：中文数字解法全项目只该有一份，
     * 各写各的就会出现「同一个『两』在不同地方算出不同的数」（这坑真踩过，
     * 见那个类的说明）。这里保留方法只是为了钟点/时长的调用点读起来自然。
     */
    Integer parseNumber(String raw) {
        return ChineseNumberParser.parse(raw);
    }
}
