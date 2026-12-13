package com.example.backend.service.ai;

import com.example.backend.common.util.ChineseNumberParser;
import com.example.backend.common.util.ExpiryDateParser;
import com.example.backend.model.entity.UserMedicineBox;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「往药箱加药 / 改药」的槽位解析：从老人一句话里抽出药名、用量、频率、疗程、时段。
 * <p>
 * <b>为什么要单独一层，而不是全靠模型：</b>
 * 模型路径下参数由模型填，但老人<b>补答</b>的时候（系统问「一天吃几次？」，他答「一天两次」）
 * 也要能解析——而<b>规则层是唯一「模型全挂了也还能用」的一层</b>。
 * 把这几类固定说法用正则接住，追问在离线时也能闭环。
 * <p>
 * <b>只抽不猜：</b>抽到就是抽到，抽不到返回 {@code null} 交给上层继续追问或交给模型，
 * <b>绝不为了凑齐字段而编一个值</b>。判据保守的理由和
 * {@link RuleIntentResolver} 的「宁可不匹配，不可匹配错」是同一条。
 * <p>
 * <b>「频率 → 时段」也收在这里</b>（{@link #inferTimeSlots}）：建计划和加药箱都要用，
 * 两处各写一份迟早会分叉——「睡前被排成早上」那个 bug 就出在这个映射上，
 * 所以它只能有一个真源。取值口径与前端 {@code AddToPlanModal.getRecommendedSlots}
 * 对齐（连「晚上→睡前」这种习惯都对齐），否则同一个频率在两边会推荐出不同时段。
 */
public final class DrugBoxSlotParser {

    /** 时段取值（与 {@code medication_plan.time_slot} 一致） */
    public static final String MORNING = "morning";
    public static final String NOON = "noon";
    public static final String EVENING = "evening";
    public static final String BEFORE_BED = "before_bed";

    /**
     * 「哪一天」一律按北京时间算。
     * <p>
     * 容器跑在 UTC，裸 {@code LocalDate.now()} 在北京凌晨 0-8 点会拿到昨天——
     * 那是"静默差一天"，不会报错，只会让「明年三月」算成去年的三月。
     */

    /**
     * 老人说「我不知道」的各种说法。
     * <p>
     * 收得比较宽是刻意的：<b>漏认的代价</b>是把这句"什么信息都没有的话"判成答非所问、
     * 半成品作废（老人会觉得系统突然听不懂他了）；<b>误认的代价</b>只是把某项记成空、
     * 接着问下一项——而空字段本来就是允许的。两边的代价不对称，所以宁可宽一点。
     * <p>
     * 但「不认识字」也要算进来：老人答不出有效期最常见的理由就是
     * 「我不认识字，药盒上的小字看不清」——那正是"这项我答不出"，
     * 不是"我要办别的事"。项目里这句话还有个专门的名字（{@code SELF_LIMITATION}）。
     */
    private static final Pattern UNKNOWN_ANSWER = Pattern.compile(
            "不晓得|不知道|不记得|不清楚|不明白|不确定|说不好|说不准|不好说"
                    + "|记不清|记不住|想不起|忘了|忘掉|没印象"
                    + "|没记|没写|没看|没数|没测|没留意|没留心|没注意|没把握"
                    + "|看不清|看不见|瞅不清|瞧不清|数不清|认不得|不认识字|不认字");


    /**
     * 一次抽出来的槽位。**null 一律表示「老人没说」**，不是「等于空字符串」——
     * 上层据 null 决定要不要追问，所以这个区别必须保住。
     *
     * @param drugName     药名候选。只是「看起来像名字」的一段文字，
     *                     能不能对上库里某个药由 {@link VoiceDrugNameResolver} 去查，本类不碰数据库
     * @param dosage       用量，如「1片」「2粒」「半片」「5毫升」
     * @param frequency    频率，**已归一成前端下拉框里的词形**（每日一次/两次/三次… 睡前服用…）；
     *                     老人说的时段词（早晚/睡前）会被吸收进这个词形里，不会单独留着
     * @param durationDays 疗程天数（含今天），如「吃一周」= 7；null = 没说或说了「长期」
     * @param timeSlots    该排哪几个时段。老人自己点了时段就照他说的排，只说了次数才按次数铺开；
     *                     连频率都没说时是空表（空表 = 别建计划，先追问）
     * @param quantityCount 老人说的「一共多少」的数目（「两盒」= 2、「30片」= 30）；null = 没说。
     *                      <b>它是总量，不是「一次吃多少」</b>——两者靠量词区分（见 {@link #parseQuantity}）
     * @param quantityUnit  那个数目的单位（「盒」「袋」「片」）。是容器词（盒/瓶/箱/板/条）时
     *                      还需要乘以一盒装量才是总数；散装词则它本身就是总数
     * @param expiryDate    有效期（已翻成 {@code yyyy-MM-dd}，截止到该月末）；
     *                      null = 没说、或者说了个认不出的说法（见 {@code ExpiryDateParser}）
     */
    public record Slots(String drugName, String dosage, String frequency,
                        Integer durationDays, List<String> timeSlots,
                        Integer quantityCount, String quantityUnit,
                        String expiryDate) {

        public boolean hasDrugName() {
            return drugName != null && !drugName.isBlank();
        }

        /**
         * 老人说了「一共多少」（「两盒」「30片」）。
         * <p>
         * 与 {@link #hasDosage()} 是两个槽位：这个决定<b>药箱里有总量多少</b>，
         * 那个决定<b>这顿吃多少</b>。「一次两片」是后者，「买了两盒」是前者。
         */
        public boolean hasQuantity() {
            return quantityCount != null && quantityUnit != null && !quantityUnit.isBlank();
        }

        public boolean hasDosage() {
            return dosage != null && !dosage.isBlank();
        }

        /**
         * 把「用量」那一格抹掉，别的原样留着。
         * <p>
         * 给「两片」这种<b>两可</b>的补答归位用：它既像「一次吃多少」又像「一共多少」，
         * 系统明明知道刚才问的是哪一项，就该按那一项归位，而不是两个槽位一起填
         * （见 {@link MedicineBoxDraft#merge}）。归位到总量时用这个。
         */
        public Slots withoutDosage() {
            return new Slots(drugName, null, frequency, durationDays, timeSlots,
                    quantityCount, quantityUnit, expiryDate);
        }

        /**
         * 把「一共多少」那一格抹掉（数连单位一起）。归位到用量时用这个。
         * 见 {@link #withoutDosage()}。
         */
        public Slots withoutQuantity() {
            return new Slots(drugName, dosage, frequency, durationDays, timeSlots,
                    null, null, expiryDate);
        }

        public boolean hasFrequency() {
            return frequency != null && !frequency.isBlank();
        }

        public boolean hasTimeSlots() {
            return timeSlots != null && !timeSlots.isEmpty();
        }

        /**
         * 老人说了有效期（「明年三月」「2027年5月」），已经翻成 {@code yyyy-MM-dd}。
         * <p>
         * 存翻好之后的日期而不是原话：原话要落地到
         * {@code user_medicine_box.expiry_date}（{@code LocalDate}），
         * 而"翻"这一步需要"今天是几号"——那属于调用时的环境，不该带进半成品里存五分钟。
         */
        public boolean hasExpiryDate() {
            return expiryDate != null && !expiryDate.isBlank();
        }

        /**
         * 这一句里到底抽到东西没有。
         * <p>
         * 追问环节靠它判断老人这句<b>是不是在回答</b>：一句都抽不到（「我今天心情不好」），
         * 就不能当他是在补槽位，得让他去说别的事，否则他真正的需求会被当成答非所问吞掉。
         * <p>
         * <b>「一共多少」也算数</b>：系统问「您买了几盒？」时，老人答的正是「两盒」
         * ——这句里没有药名、没有用法，只有总量。漏掉它，最该接住的那句回答会被判成
         * 答非所问丢掉，然后他再答一遍还是丢，追问等于白问。
         * <p>
         * 有效期同理：问「有效期到什么时候」时，他答的是「明年三月」——
         * 这句里连药名、数量都没有，只有日期。漏掉它同样会让最该接住的那句被扔掉。
         */
        public boolean hasAnything() {
            return hasDrugName() || hasDosage() || hasFrequency() || hasQuantity()
                    || durationDays != null || hasExpiryDate();
        }
    }

    // ── 用量：「一次两片」「2粒」「半片」「5毫升」 ──────────────────────────────
    //
    // 关键判据是量词：片/粒/袋/支/毫升… 是「一次吃多少」，而「次/顿」是「一天吃几次」。
    // 老人补答时经常只说「两片」或「两次」，全靠这个量词区分是填 dosage 还是填 frequency。
    // 「盒」刻意不在量词表里：「一盒药」是在说数量，不是在说一次吃多少。
    private static final Pattern DOSAGE = Pattern.compile(
            "(?:一次|每次|一顿)?\\s*([0-9]+|[一二两三四五六七八九十半])\\s*"
                    + "(片|粒|袋|包|贴|支|颗|丸|滴|喷|勺|毫升|ml|ML|克|g|G|毫克|mg)");

    /**
     * 用量形状的<b>兜底</b>：他明说了「一次/每次/一顿」+ 数字 + 任意一个汉字量词。
     * <p>
     * <b>为什么要有这一条（2026-09-22 少爷实测）</b>：上面那张白名单少一个字，就整句接不住——
     * 老人说「复方感冒灵颗粒一次吃一包」，白名单里没有「包」⇒ {@link #parseDosage} 返回 null ⇒
     * 这一句<b>一个槽位都抽不到</b>⇒ 被判成"没听清"⇒ 重问一遍还是同一句，
     * 他答一次丢一次，怎么答都过不去（而且重问的举例是「一片/半片」，跟他手上那袋冲剂对不上）。
     * <p>
     * 白名单是<b>穷举</b>，而老人嘴里的量词是<b>开放</b>的（包/袋/支/吸/枚/瓶盖/滴管…）。
     * 所以判据要反过来：<b>只要他明确说出了"一次 + 数量"，那一段就是用量</b>——
     * {@code dosage} 本身是自由文本（{@code varchar(50)}），原样存下来远好过丢掉。
     * <p>
     * 排除表 {@link #NONE_DOSE_UNITS} 里的字跟在数字后面时必定不是用量（那是频率/疗程/容器），
     * 留着它们是为了不让「一天三次」这类被兜底吞掉。判据顺序仍是
     * <b>先白名单、后兜底</b>：白名单认得的一律走白名单，兜底只接白名单接不住的那些。
     */
    private static final Pattern DOSAGE_SHAPE = Pattern.compile(
            "(?:一次|每次|一顿)\\s*([0-9]+|[一二两三四五六七八九十半])\\s*([\\u4e00-\\u9fa5])");

    /**
     * 这些字跟在数字后面时<b>不是</b>「一次吃多少」的量词：频率（次/顿/回）、
     * 疗程（天/日/周/月/年/星期）、容器（盒/瓶/箱/板/条）、以及零碎的量词（个/半/小时/点/分秒）。
     * <p>
     * 兜底正则会拿它挡一手，否则「一次三顿」会被读成用量「3顿」。
     */
    private static final String NONE_DOSE_UNITS = "次顿回天日周月年星期盒瓶箱板条个半小时点分秒";

    // ── 频率 ──────────────────────────────────────────────────────────────────
    //
    // ⚠️ 归一化的目标词形必须与前端「用药频率」下拉框的词表一致。
    // 那张表**只有一份**：frontend/src/utils/drugFrequency.js
    // （2026-09-23 定案 7 项：每日一次~四次 / 睡前服用 / 两天吃一次 / 三天吃一次）。
    // 此前它在 4 个文件里各写了一份、内容还不一样，所以这里原先那句
    // 「AddDrugModal / ConfirmDrugModal…」根本指不出唯一目标，撤掉重写。
    // 词形对不上的后果：老人语音加的药在药箱里显示成一句下拉框里从来没有的写法，
    // 前端编辑弹窗还会把它渲染成<b>空白</b>、一保存就把用法弄丢。
    /**
     * 次数说法里夹的那个动词：「一天<b>吃</b>三次」「一日<b>服</b>三次」「每天<b>分</b>两回」。
     * <p>
     * <b>为什么要单独抽成一个引用（2026-09-21 实测挖出）</b>：老人不会说「一天三次」这种
     * 说明书腔，他嘴里是「一天吃三次」。原先 {@link #TIMES_PER_DAY} 要求「一天」后面
     * <b>紧跟数字</b>，中间夹一个「吃」就整条匹配不上，于是这一句掉进了
     * {@link #parseFrequency} 末尾那条「光杆『一天』= 每日一次」的兜底 ——
     * <b>一天吃三次被记成一天一次</b>，老人拿到的提醒少响两次，而没有任何地方会报错。
     * <p>
     * 更糟的是同一个「夹动词」在 {@link #DURATION} 那边也有：那句的负向断言
     * （「天」后面跟的是不是 N 次）同样只认紧邻的数字，「一天吃三次」里的「吃」把它骗过去，
     * 于是这一句<b>同时</b>被读成「疗程 1 天」。两句各自少认一档，合起来就是
     * 「频率错 + 疗程凭空多出来」。
     * <p>
     * 收成一个引用而不是两处各写一份：这两条判据必须同时认得同一批说法，
     * 各写一份迟早有一处先改、另一处没跟上（这正是它们当初错法不一致的原因）。
     * 上限取 2 个字符，够「服用」「分着」这类两字说法。
     */
    private static final String DOSE_VERB = "(?:吃|服|用|喝|涂|擦|抹|喷|滴|含|分){0,2}";

    /** 「一天三次」「一天吃三次」「每日 2 次」「每日服用两次」「每天两顿」「1日3次」 */
    private static final Pattern TIMES_PER_DAY = Pattern.compile(
            "(?:一天|每天|每日|1日|1天|一日)\\s*" + DOSE_VERB
                    + "\\s*([0-9]+|[一两二三四五六七八九十])\\s*(?:次|顿|回)");
    /**
     * 「隔天一次」「隔日」「两天吃一次」「隔一天吃一次」—— <b>间隔 2 天</b>。
     * <p>
     * 必须容一个动词（{@link #DOSE_VERB}）：老人嘴里是「两天<b>吃</b>一次」，
     * 只写「两天一次」这种说明书腔会整条匹配不上——和 {@link #TIMES_PER_DAY} 当初踩的是同一个坑。
     * 又因为要求后面必须跟「一次」，光杆的「两天」（「这药还剩两天」）不会误命中；
     * 光杆的「隔天」「隔日」（老人说「这药隔天吃」）另开一支保留。
     * <p>
     * <b>取舍上取的是「两天 / 两日」而不是「隔一天」当词头</b>：这样
     * 「隔<b>两</b>天吃一次」不会被这里接住（它属于 {@link #THREE_DAY_INTERVAL}），
     * 两档不会互相抢。
     * 但「隔<b>一</b>天」必须<b>显式列进来</b>：它里面也含「一天吃一次」，
     * 漏了就会被 {@link #TIMES_PER_DAY} 抢成「每日一次」（实测：2026-09-23 第一批跑就是这样）。
     */
    private static final Pattern EVERY_OTHER_DAY = Pattern.compile(
            "(?:隔天|隔一天|隔日|隔一日|每隔一天|两天|两日)\\s*" + DOSE_VERB + "\\s*(?:一次|1次)"
                    + "|(?:隔天|隔日)");

    /**
     * 「三天吃一次」「三日一次」「隔两天吃一次」「每隔两天」—— <b>间隔 3 天</b>。
     * <p>
     * <b>必须在 {@link #EVERY_OTHER_DAY} 之前判</b>：「隔两天吃一次」里面能找到
     * 「两天吃一次」这一截，先判 2 天就会把「隔两天」当成「隔一天」——
     * 老人说的是三天一次，系统却两天催他一回。
     */
    private static final Pattern THREE_DAY_INTERVAL = Pattern.compile(
            "(?:三天|三日|隔两天|隔二日|每隔两天)\\s*" + DOSE_VERB + "\\s*(?:一次|1次)");
    /** 「睡前」「临睡前」「睡觉前」「晚上睡觉前」「每晚」 */
    private static final Pattern BEFORE_BED_WORD = Pattern.compile("(睡前|临睡|睡觉前|上床前|每晚)");
    /** 「早晚各一次」「早晚一次」→ 每日两次 */
    private static final Pattern MORNING_EVENING = Pattern.compile("(早晚)(?:各|都)?\\s*(?:一次|1次)?");
    /** 「早上和晚上各一次」「早上一顿晚上一顿」→ 每日两次（说的是两个时段，别只算一次） */
    private static final Pattern MORNING_AND_EVENING = Pattern.compile(
            "(?:早上|早晨|清晨|上午)[^，。；,;]{0,4}(?:晚上|夜里|夜间)"
                    + "|(?:晚上|夜里|夜间)[^，。；,;]{0,4}(?:早上|早晨|清晨|上午)");
    /** 「早中晚各一次」「一天三顿」「三餐」→ 每日三次 */
    private static final Pattern THREE_SLOTS = Pattern.compile("(早中晚|一天三顿|三餐|三顿)");
    /**
     * 「早上一次」「中午一次」→ 每日一次。
     * <p>
     * 白天这三个字配「一次」是个明确的说法（说了时段也说了次数），不算猜；
     * 晚上那一支单独拎出来见 {@link #EVENING_ONCE}——前端把「晚上」归到睡前，这里跟着走，
     * 否则同一个意思在药箱里是「每日一次」、在日历里却推荐「睡前」。
     */
    private static final Pattern DAYTIME_ONCE = Pattern.compile(
            "(?:早上|早晨|清晨|上午|中午|下午)\\s*(?:各|都)?\\s*(?:一次|1次)");
    /** 「晚上一次」「夜里一次」→ 睡前服用（对齐前端：它把「晚上」也算睡前） */
    private static final Pattern EVENING_ONCE = Pattern.compile(
            "(?:晚上|夜里|夜间|晚间)\\s*(?:各|都)?\\s*(?:一次|1次)");
    /** 「每周两次」「一个星期两次」 */
    private static final Pattern PER_WEEK = Pattern.compile(
            "(?:每周|每星期|每礼拜|一周|1周|一星期)\\s*([0-9]+|[一两二三四五六七八九十])\\s*(?:次|回)");
    /** 「每月一次」 */
    private static final Pattern PER_MONTH = Pattern.compile("(?:每月|每个月|1个月)\\s*(?:一次|1次)?");
    /** 饭前/饭后/空腹——不决定时段，但要原样留着，别被当成「没说频率」 */
    private static final Pattern MEAL_RELATED = Pattern.compile("(饭前|饭后|空腹)");
    /** 「需要的时候吃」「疼了再吃」 */
    private static final Pattern AS_NEEDED = Pattern.compile("(必要时|需要时|疼的时候|难受的时候|不舒服的时候)");
    /**
     * 老人自己把时段说出来了（连「晚上」也算）。
     * <p>
     * {@link #parse} 用它决定时段从哪推：<b>原句说了时段就从原句推，否则才从归一后的频率推</b>。
     * 因为归一成下拉框词形会丢掉时段信息——「晚上一次」变成「每日一次」，只看频率就排到早上了。
     */
    private static final Pattern EXPLICIT_SLOT = Pattern.compile(
            "(睡前|临睡|每晚|早中晚|早晚|三餐|三顿|早上|早晨|清晨|上午|中午|下午|晚上|夜里|夜间)");

    // ── 疗程：「吃一个星期」「七天」「一个月」「半个月」 ──────────────────────────
    //
    // 末尾那个负向断言是关键：没有它，「一天三次」会被当成「疗程 1 天」——
    // 因为「一天」正好符合「数字 + 天」。判断办法是看「天」后面跟的是不是「N 次/顿/回」，
    // 是就说明这是频率不是疗程。
    //
    // 断言里必须把 DOSE_VERB 一起带上（2026-09-21 修）：「一天**吃**三次」里那个「吃」
    // 正好卡在「天」和数字之间，只认紧邻数字的断言被它骗过去 ⇒ 这一句<b>同时也</b>被读成
    // 「疗程 1 天」，老人点完「好」药盒里就多出一个没人说过的结束日期。
    // 与 TIMES_PER_DAY 引同一份 DOSE_VERB：两处必须认得同一批说法，否则就会像这次一样
    // 各错各的（那边掉成每日一次、这边凭空多出 1 天）。
    //
    // 数字部分允许 1~3 个汉字，是为了「十五天」「二十天」这种复合数——
    // 只允许单个汉字时「吃十五天」会被解析成 **10 天**（「十」命中了，后面的「五」被丢掉），
    // 老人拿到的是个静默错的疗程：提醒少响五天，而没有任何地方会报错。
    private static final Pattern DURATION = Pattern.compile(
            "(?:吃|服用|用|喝|连着|连续|最近|先)?\\s*"
                    + "([0-9]+|[一二两三四五六七八九十]{1,3}|半|几)\\s*(?:个)?\\s*"
                    + "(天|日|周|星期|礼拜|月)"
                    + "(?!\\s*" + DOSE_VERB
                    + "\\s*(?:[0-9一二两三四五六七八九十])\\s*(?:次|顿|回))");

    /** 说了「长期」「一直」就是在说「没有结束日期」，别去编一个疗程 */
    private static final Pattern LONG_TERM = Pattern.compile("(长期|一直|常年|终身)");

    /**
     * 「明年」「今年」「2027年5月」「年底」这类<b>绝对</b>的年月说法。
     * <p>
     * <b>它是拿来把「日期」和「疗程」分开的（2026-09-21 实测）：</b>老人答「有效期到什么时候」
     * 说「明年三月」，{@link #DURATION} 会把里面的「三月」读成<b>3 个月 = 90 天</b>。
     * 于是确认话术念成「一次2滴、每日两次、<b>先吃 90 天</b>、有效期到2027年3月」——
     * <b>他答的是有效期，听到的却是一个疗程</b>；点「好」之后这个 90 天还会真的写进药盒。
     * <p>
     * 判据刻意只认「绝对年月」（含明年/今年/20xx年/年底这类词），<b>不含「一个月」「半个月」</b>：
     * 后者正是老人答「吃多久」的说法，判成日期就把真疗程整个丢了。
     */
    private static final Pattern ABSOLUTE_DATE_WORD = Pattern.compile(
            "今年|明年|后年|大后年|去年|前年|年底|年末|年终|年尾|月底|月末"
                    + "|20\\d{2}\\s*[-/年.]");

    // ── 「这不是药名」的判据 ──────────────────────────────────────────────────
    //
    // 药名是唯一一个「填错也没人拦得住」的槽位：用量填错老人能感觉到（吃一片还是两片），
    // 药名填错会一路存进药箱，药箱里就多出一个叫「一天两次」的药。
    // 所以这里的判据全部是「排除法」，宁可不认、退回追问一句。
    /**
     * 噪声词：出现在药名候选里就说明这一段不是药名，而是在答别的槽位。
     * <p>
     * 三类：<b>时间词</b>（点/小时/早上/晚上/睡前/每晚…）、<b>频率与疗程的字</b>
     * （次/顿/回、长期/一直）、<b>服药时机</b>（饭前/饭后/空腹）。
     * 拦的都是「整段就是在答别的槽位」的情况，不是「名字里恰好有这些字」——
     * 注意「片/粒/丸」<b>不在</b>这里：它们是剂型，是药名的组成部分。
     */
    private static final Pattern NAME_NOISE = Pattern.compile(
            "(点|分钟|小时|钟头|上午|下午|早上|早晨|清晨|中午|晚上|夜里|夜间|睡觉|睡前|临睡|每晚"
                    + "|今天|明天|后天|现在|时候|长期|一直|常年"
                    + "|次|顿|回|饭前|饭后|空腹)");

    /**
     * 功能词：出现它们就说明这一段是「让我做什么」而不是药名。
     * <p>
     * 没有这道闸，「帮我加入药箱」整段会被当成药名，一路存进药箱，
     * 老人看到药箱里多出一个叫「帮我加入药箱」的药。宁可返回 null 让上层追问。
     */
    private static final Pattern FUNCTION_WORDS = Pattern.compile(
            "(药箱|提醒|日历|计划|帮我|给我|请|麻烦|谢谢|一下|怎么|什么|可以|能不能|要|想|把|那个|这个)");

    /** 「一盒药」这种「数量 + 容器」不是药名 */
    private static final Pattern QUANTITY_CONTAINER = Pattern.compile(
            "^[0-9一二两三四五六七八九十]+(盒|瓶|包|箱|板|支)$");

    /**
     * 老人在说<b>他自己不行</b>，不是在报药名。
     * <p>
     * 起因同样是一句真话：「我不认识字，这药怎么放到药箱里去啊」。
     * 按逗号切开后第一段是「我不认识字」，{@code LEADING_FILLER} 削掉句首的「我」剩下
     * 「不认识字」——四个字、没有功能词、没有数量词、也不是纯槽位值，
     * <b>上面每一道门槛单看都过得去</b>，于是它顶替成了药名，
     * 老人听到的是「『不认识字』您一共买了多少？」，再答两句药箱里就真多出这么一盒药。
     * <p>
     * 这类话的共同点是说的都是他自己的处境，而<b>药名里不可能有这些字</b>，
     * 所以直接排除最稳：宁可退回追问一句，也不要存一个莫名其妙的药名进去。
     */
    private static final Pattern SELF_LIMITATION = Pattern.compile(
            "(不认识|认不得|认不出|不识字|看不清|看不懂|看不明白|弄不明白|搞不懂"
                    + "|不会弄|不会用|不会操作|不知道怎么|记不住|不知道)");

    /**
     * 整段就是个日期说法（「明年三月」「2027年5月」「年底」「还有半年」）。
     * <p>
     * <b>为什么它必须被排除（2026-09-21 端到端实测挖出）</b>：老人答「有效期到什么时候」时
     * 说的正是这一类话，而它逐条躲过了上面所有排除条件——「明年三月」4 个字、不带数字、
     * 不含噪声词与功能词、也不是「纯槽位值」。于是它顶替成药名，把刚记住的「红花油」顶掉：
     * 确认话术变成「您是让我把『明年三月』记到药箱里」。他不认字，这是唯一能拦住的一关；
     * 而更糟的是它会顺着 AI 兜底<b>写进 {@code drug_base}</b>，之后搜药、药名纠错都会反复命中它。
     * <p>
     * <b>判据是「整段都是日期字样」，不是「含『月』就排除」</b>：「月见草油」「夏枯草」里都有日期字，
     * 拿单字当罪名会连真药名一起误伤。所以这里要求整段只由日期词
     * （今年/明年/年底/月底/月/年/日/号/半）、数字、以及「还有/再过」这类前缀组成；
     * 只要夹进任何一个别的字就不算（「红花油明年三月过期」不会被当成纯日期）。
     * <p>
     * 刻意<b>不</b>调 {@link ExpiryDateParser#parse} 来判：那个方法按设计只要求"句子里含日期表达"，
     * 连「红花油明年三月过期」都返回日期，拿它当判据会把整句误判成日期；
     * 而「整段是不是日期」根本不需要知道今天是几号。
     */
    private static final Pattern DATE_ONLY = Pattern.compile(
            "^(?:还有|再过|剩下|不到|大概|差不多|约)?"
                    + "(?:今年|明年|后年|大后年|去年|前年|年底|年末|年终|年尾|月底|月末)?"
                    + "(?:下|上|这个|本)?"
                    + "(?:[0-9]{1,4}|[一二两三四五六七八九十〇零半]{1,4})?"
                    + "(?:年|个月|月)?"
                    + "(?:[0-9]{1,2}|[一二两三四五六七八九十〇零]{1,3})?"
                    + "(?:月|日|号)?"
                    // 「明年三月过期了」这类：日期后面缀着「过期/到期/失效」和语气词，也算整段是日期
                    + "(?:过期|到期|失效)?[了呢吧啊的]*$");

    /**
     * 「整段就是在答别的槽位」：纯频率/纯疗程/纯用量，不可能是药名。
     * <p>
     * 拦的是老人对追问的短答——问「一天吃几次」答「两次」，问「吃多久」答「一周」，
     * 问「一次吃多少」答「两片」。这些话整段命中这里，直接退回追问。
     */
    private static final Pattern SLOT_VALUE_ONLY = Pattern.compile(
            "^([0-9一二两三四五六七八九十半]+(次|顿|回)"
                    + "|[0-9一二两三四五六七八九十半]+个?(天|日|周|星期|礼拜|月)"
                    + "|[0-9一二两三四五六七八九十半]+(片|粒|袋|包|支|颗|丸|滴|喷|勺|贴|枚)"
                    + "|每天|每日|一天|长期|一直|必要时|需要时"
                    + "|早上|早晨|中午|下午|晚上|睡前|饭前|饭后|空腹)$");

    /** 药名看起来该长这样：以剂型词收尾 */
    private static final Pattern DRUG_NAME_LIKE = Pattern.compile(
            "[\\u4e00-\\u9fa5A-Za-z0-9]{2,12}"
                    + "(胶囊|片|颗粒|口服液|滴剂|喷剂|丸|散|膏|贴|栓|糖浆|混悬液|注射液|软膏)");

    /** 分句符：老人爱说「999感冒灵，一天两次」，逗号两边分别是药名和用法 */
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("[，。、；：！？,.;:!?\\s]+");

    /** 句首的客套/指代，切药名前削掉：「帮我」「我想」「麻烦」 */
    private static final Pattern LEADING_FILLER = Pattern.compile("^(帮我|给我|我想|我要|麻烦|请|你|我|把|就是|是)+");

    /**
     * 句首的<b>时间副词与日子说法</b>：「<b>刚刚</b>买了一盒降压药」「<b>昨天</b>买的那个药」
     * 「<b>今天</b>买了一盒感冒灵颗粒」。
     * <p>
     * <b>为什么必须单独有这一张表（2026-09-24 少爷实测挖出，t27 复现）</b>：
     * 削前缀的四张表（{@link #LEADING_FILLER} / {@code trimLeadingVerbs} /
     * {@link #LEADING_PARTICLE} / {@link #LEADING_QUANTITY}）<b>都只能从句首第一个字往后削，
     * 而里面一个时间词都没有</b>。于是——
     * <pre>
     * 「我刚刚买了一盒降压药」
     *   削掉「我」            → 「刚刚买了一盒降压药」
     *   首字「刚」不是动词     → trimLeadingVerbs 立刻停手，后面「买了一盒」再也削不动
     *   剩下的「了/一盒」不在  → 两张表都不是从头匹配，动不了
     *   ⇒ 整段 9 字（未超上限 12）、又躲过所有排除条件 ⇒ 整段当成药名
     * </pre>
     * 表现就是系统回头问「「<b>刚刚买了一盒降压药</b>」一次吃多少？」，写进药箱的也是这一整串。
     * <p>
     * 实测对照（同一个容器、同一句话只差句首两个字）：带「刚刚 / 刚 / 昨天 / 前几天」的
     * <b>四句全中</b>，而不带的「我买了一盒降压药」→ 正常抽出「降压药」——
     * 病根就锁定在句首这两个字上。
     * <p>
     * ⚠️ <b>只能当"前缀"削，绝不能塞进 {@link #NAME_NOISE}</b>：那张表是「出现就整段否掉」，
     * 而「新康泰克」「新癀片」是真药名 —— 把这类字放进去，老人说「新康泰克」就会被反问
     * "这药叫什么名字"（实测它现在是好的，别砸掉）。<b>所以这里连「新」都没敢列。</b>
     * <p>
     * ⚠️ 词表刻意<b>只收多字词、不收「前/上/下/早」这类单字</b>：「上清丸」「前列安通片」
     * 都是真药名，单字上表会把它削成「清丸」。
     * <p>
     * 与 {@link #NAME_NOISE} 里那几个日子字（今天/明天/后天/现在）是<b>同源不同用</b>：
     * 那张表管的是"老人答日期槽位时别把它当药名"（任意位置命中即排除），
     * 这张表管的是"句首挂着日子时把它削掉，好让后面的药名露出来"。两处都得有。
     */
    private static final Pattern LEADING_TIME_WORD = Pattern.compile(
            "^(?:刚刚才|刚刚|刚才|才刚|刚|才|最近|前阵子|前两天|前几天|前些天"
                    + "|昨天|昨晚|前天|上周|上个月|上回"
                    + "|今天|今早|今晚|明天|后天"
                    + "|早上|早晨|清晨|上午|中午|下午|晚上|夜里|夜间|睡前|临睡)+");

    /** 领起药名的动词/介词，切药名时要削掉 */
    private static final String LEADING_VERBS = "吃服用喝拿买取倒端喂贴含喷滴涂抹擦量测打加叫是";

    /**
     * 药名前面的「一份/一盒/两片/一次」这类成分，也要削掉。
     * 和 {@link #DOSAGE} 的区别是这里连「盒/瓶/次」都算（「一盒999感冒灵」削掉「一盒」只剩药名）。
     * <p>
     * 「个」在 2026-09-24 补进来：老人说「买了<b>一盒</b>降压药」与「买了<b>个</b>降压药」是同一件事，
     * 而从前只认「一盒」那种带数字的写法。
     */
    private static final Pattern LEADING_QUANTITY = Pattern.compile(
            "^(?:[0-9一二两三四五六七八九十半]+\\s*"
                    + "(?:片|粒|袋|支|颗|丸|滴|喷|勺|毫升|ml|ML|g|G|mg|盒|瓶|包|箱|板|个|次|顿|回)\\s*)+");

    /**
     * 前缀里的语气助词「了」+ 数量 + 量词：「买了两盒」「吃了三片」。
     * <p>
     * <b>这一类非削掉不可</b>：老人回答「您买了几盒」时说的就是「买了两盒」。
     * 削掉动词「买」之后剩下「了两盒」，它既不是数字开头（{@link #LEADING_QUANTITY}
     * 削不掉），又够长（≥3）、没有噪声词，于是被当成药名一路写进药箱——
     * 药箱里会多出一个叫「了两盒」的药。这是真机上试出来的，不是想出来的。
     * <p>
     * <b>为什么要限定「了 + 数字 + 量词」而不是把「了」直接当填充词：</b>
     * 药名里真有以「了」开头的（「了哥王片」）。只看首字就削，会把它削成「哥王片」；
     * 而后面紧跟着数字与量词时，这一段必定是在说数量，不可能是药名。
     * <p>
     * <b>2026-09-24 把「数字」放宽成可选、并补上「个」</b>：少爷实测那句
     * 「我刚买了<b>个</b>降压药，先放入药箱里」里，「了个」后面<b>没有数字</b>，
     * 旧判据原样放过，药名成了「了个降压药」。「了 + 量词」同样必定是在说数量，
     * 放宽到这一档仍然是安全的 —— 「了哥王片」后面跟的是「哥」，不是量词，照样不削。
     */
    private static final Pattern LEADING_PARTICLE = Pattern.compile(
            "^了(?=(?:[0-9一二两三四五六七八九十半]+\\s*)?"
                    + "(?:片|粒|袋|支|颗|丸|滴|喷|勺|毫升|ml|ML|盒|瓶|包|箱|板|条|个|次|顿|回))");

    /**
     * 光杆量词残片（没有数字跟着）：「买了一<b>个</b>降压药」削掉动词与「了」之后剩下的那个「个」。
     * <p>
     * <b>为什么单独一条而不是并进 {@link #LEADING_QUANTITY}</b>：那条要求前面必须有数字，
     * 而这里恰恰没有。把数字放宽成可选会顺手削掉「<b>片</b>仔癀」的「片」——
     * 所以这里<b>刻意把「片」「粒」排除在外</b>，只收那些不可能是药名首字的量词。
     */
    private static final Pattern LEADING_BARE_UNIT = Pattern.compile(
            "^(?:个|盒|瓶|包|箱|板|条|袋|支|颗|丸|滴|喷|勺)\\s*");

    /** 药名长度下限：两个字且没有剂型词/字母数字的，多半是症状或口语词（「头疼」） */
    private static final int MIN_DRUG_NAME_LENGTH = 3;
    /** 药名候选的长度上限（超过这个长度一定是把整句话当成了药名） */
    private static final int MAX_DRUG_NAME_LENGTH = 12;

    private DrugBoxSlotParser() {
    }

    /**
     * 解析一句话里的药箱槽位。
     * <p>
     * 容错优先：抽不到就留 null。老人说的话往往不完整（「医生今天刚开了一盒药，帮我加入药箱」
     * 里连药名都没有），那就是上层该追问的信号——不必在这里编。
     */
    public static Slots parse(String utterance) {
        return parse(utterance, LocalDate.now(BUSINESS_ZONE));
    }

    /**
     * 同上，但由调用方指定"今天"。
     * <p>
     * 为什么要留这个口子：有效期的口语说法里有一大半是相对的（「明年三月」「还有半年」），
     * 解析结果<b>依赖今天是几号</b>。而"今天"一旦在方法内部取，
     * 单测就只能靠改系统时钟来验证——那不叫测试，叫碰运气。
     * <p>
     * 时区取 {@code Asia/Shanghai}（容器跑在 UTC，裸 {@code LocalDate.now()} 在北京
     * 凌晨 0-8 点会拿到昨天，见项目时区约定）。
     */
    public static Slots parse(String utterance, LocalDate today) {
        String text = utterance == null ? "" : utterance.trim();
        if (text.isEmpty()) {
            return new Slots(null, null, null, null, List.of(), null, null, null);
        }

        String dosage = parseDosage(text);
        String frequency = parseFrequency(text);
        Integer durationDays = parseDurationDays(text);
        String drugName = parseDrugName(text);
        Quantity quantity = parseQuantity(text);
        LocalDate expiry = ExpiryDateParser.parse(text, today);

        // 时段：老人自己点了时段就照他说的排（「晚上一次」不能按「一次」铺到早上）；
        // 只说了次数才按次数铺开。连频率都没说 → 空表，上层据此去追问，别急着建计划。
        List<String> timeSlots = frequency == null
                ? List.of()
                : inferTimeSlots(EXPLICIT_SLOT.matcher(text).find() ? text : frequency);

        return new Slots(drugName, dosage, frequency, durationDays, timeSlots,
                quantity == null ? null : quantity.count(),
                quantity == null ? null : quantity.unit(),
                expiry == null ? null : expiry.toString());
    }

    /**
     * 老人这一句是不是在说「我不知道」。
     * <p>
     * <b>为什么它是一个独立的判据（2026-09-21 加）：</b>追问清单里每一项都可能被他一句
     * 「不知道」挡回来——药盒上的有效期看不清、一次吃几片答不上、买了几盒记不住。
     * 这类回答<b>一个槽位都抽不到</b>（它本来就什么信息都没有），于是
     * {@link Slots#hasAnything()} 是 false、{@code looksLikeAnswer} 判成"不像在回答"，
     * 半成品被丢掉、他这句话被当成一件新事去处理——
     * <b>「不知道」被当成了答非所问</b>，这才是最冤的一种。
     * <p>
     * 认出来之后的行为：这一项算问过了（进 {@code askedSlots}）、留空、接着问下一项。
     * 少爷 2026-09-21 的口径就是「哪怕他说不知道也要问一遍」——
     * 问一遍是系统的责任，答不出是他的事，两者都要有落点。
     */
    public static boolean isUnknownAnswer(String utterance) {
        return utterance != null && UNKNOWN_ANSWER.matcher(utterance).find();
    }

    // ── 各槽位 ────────────────────────────────────────────────────────────────

    /**
     * 用量。抽到的量词一定是「片/粒/袋…」，所以「一天两次」不会被误当成用量。
     * <p>
     * 「一次两片」这种把频率和用量写在一句里的说法也认——正则允许前面跟「一次/每次」。
     * <p>
     * <b>落在「一共多少」里的数字要跳过</b>：{@link #DOSAGE} 的「一次/每次/一顿」是<b>可选</b>的，
     * 于是「一共30片」里的「30片」也会被抽中。老人说的是「一共有 30 片」，
     * 确认话术却会念成「一次30片」——这正是他核对时最该看准的那一项，
     * 而放大十倍的剂量（华法林）是要命的。所以跳过它继续往下找真正的用量，
     * 而不是直接返回 null（「一次两片，一共30片」这种一句里两样都有的，后一个才是用量）。
     */
    static String parseDosage(String text) {
        Matcher matcher = DOSAGE.matcher(text);
        while (matcher.find()) {
            if (insideTotalQuantity(text, matcher.start())) {
                continue;
            }
            return normalizeNumber(matcher.group(1)) + normalizeUnit(matcher.group(2));
        }
        // 白名单没认出量词，但他确实说了「一次 + 数量」⇒ 那一段就是用量，原样接下。
        // 为什么不能返回 null 了事：null 的语义是"他没说"，接下去就是追问他一次吃多少；
        // 而他刚才正是回答这个问题的 —— 他会一直答同一句，系统一直说"我没听清"（死循环）。
        Matcher shape = DOSAGE_SHAPE.matcher(text);
        while (shape.find()) {
            if (insideTotalQuantity(text, shape.start())) {
                continue;
            }
            String unit = shape.group(2);
            if (NONE_DOSE_UNITS.indexOf(unit.charAt(0)) >= 0) {
                continue;   // 「一次三顿」这类：那是在说频率，不是用量
            }
            return normalizeNumber(shape.group(1)) + unit;
        }
        return null;
    }

    // ── 一共多少：「两盒」「30片」 ────────────────────────────────────────────
    //
    // 与用量（一次吃多少）靠量词区分，这是本类最容易搞混的一对：
    //   「一次两片」→ 用量 2 片；「买了两盒」→ 一共 2 盒。
    // 容器词（盒/瓶/箱/板/条）只在「买了多少」里出现 —— 没人说「一次一盒」，
    // 所以命中即可判定为总量；散装词（片/粒/袋…）两边都说得通，
    // 就得看句子里有没有「一次/每次」这类语境，有就说明那个数是每次的用量。
    /** 容器量词：命中即为「一共多少」 */
    private static final Pattern QUANTITY_CONTAINER_WORD = Pattern.compile(
            "([0-9]+|[一二两三四五六七八九十]+)\\s*(盒|瓶|箱|板|条)");
    /** 散装量词：需要用「一次/每次」语境排除掉用量含义 */
    private static final Pattern QUANTITY_LOOSE = Pattern.compile(
            "([0-9]+|[一二两三四五六七八九十]+)\\s*(袋|包|片|粒|支|颗|丸|滴|喷|勺|贴|枚|毫升|ml)");
    /** 出现这些词，说明句子里那个「数字 + 量词」在说一次吃多少，不是总量 */
    private static final Pattern DOSAGE_CONTEXT = Pattern.compile("(一次|每次|一顿|每顿|各)");

    /**
     * 「一共多少」的显式前缀：「一共」「总共」「共」「大约」。
     * <p>
     * <b>它比上面两条判据都硬。</b>上面那套靠「量词 + 语境」推断（容器词必是总量；
     * 散装词要看有没有「一次」），而老人主动说出「一共」时，那个数<b>一定</b>不是一次吃的量——
     * 这句是他在明说"我讲的是总数"。
     * <p>
     * <b>不认它的代价，2026-09-20 一次撞出两处：</b>
     * <ul>
     *   <li><b>被当成药名</b>：「把华法林钠片加入药箱，一共30片」→ 药名抽成「一共30片」。
     *       第一段被功能词「药箱」拦掉之后，第二段「一共30片」躲过了 {@link #QUANTITY_CONTAINER}
     *       （只认盒/瓶这类容器词收尾）与 {@link #SLOT_VALUE_ONLY}（要求数字打头，
     *       「一共」两个字在前面就不匹配），于是顶替成药名，一路写进药箱。
     *       老人听到的确认话术是「您是让我把『一共30片』记到药箱里」——
     *       而他不认字，这是唯一能拦住的一关。</li>
     *   <li><b>被当成用量</b>：{@link #DOSAGE} 里「一次/每次/一顿」是<b>可选</b>的，
     *       于是「一共30片」里的「30片」被抽成 dosage，确认话术念成
     *       「您是让我把『华法林钠片』记到药箱里，<b>一次30片</b>，对吗？」——
     *       老人说的是「一共有 30 片」，听起来是「一次吃 30 片」。
     *       这不是念错一个字，是把剂量放大了十倍，而且正是他核对时最该看准的那一项。</li>
     * </ul>
     * 两处用的是同一个判据，别再各写一份。
     * <p>
     * 单位表<b>刻意不含「次/顿/回」</b>：那是频率的单位，「一共两次」说的是吃几次，
     * 混进来会让 {@link #parseQuantity} 把它当成总量写进药箱。
     * 其余量与 {@link #DOSAGE} 的单位表一致，再补上容器词（盒/瓶/箱/板/条）。
     */
    private static final Pattern TOTAL_QUANTITY = Pattern.compile(
            "(一共|总共|共|大约|差不多)\\s*"
                    + "([0-9]+|[一二两三四五六七八九十半]+)\\s*"
                    + "(盒|瓶|箱|板|条|袋|包|片|粒|支|颗|丸|滴|喷|勺|贴|枚|毫升|ml|ML|克|g|G|毫克|mg)");


    /** 老人说的「一共多少」：数目 + 单位 */
    record Quantity(int count, String unit) {
    }

    /**
     * 抽「一共多少」。抽不到返回 null —— 交给上层追问，这里不编。
     * <p>
     * <b>三条判据，顺序有意义：</b>
     * <ol>
     *   <li><b>显式说了「一共/总共」</b>——这句是在明说"我讲的是总数"，最硬，先判它。
     *       顺带补掉一个缺口：「一次吃两片，一共30片」里两条都出现了，
     *       而下面那条散装判据见着「一次」就整句放弃，总量会被整个丢掉（老人答了却等于没答）；</li>
     *   <li><b>容器量词</b>（盒/瓶/箱…）——没人说「一次一盒」，命中即为总量；</li>
     *   <li><b>散装量词</b>（片/粒/袋…）——两边都说得通，得看句子里有没有「一次/每次」语境，
     *       有就说明那个数是每次的用量，不是总量。</li>
     * </ol>
     * 只在<b>显式说出了数字与量词</b>时才认（「两盒」「30片」）。追问「您一共买了多少？」时
     * 老人答的正是这种话，所以必须接得住；而「一盒药」这种当修饰语的情况没有数字，不猜。
     */
    static Quantity parseQuantity(String text) {
        Matcher total = TOTAL_QUANTITY.matcher(text);
        if (total.find()) {
            Integer count = parseAmount(total.group(2));
            if (count != null) {
                return new Quantity(count, total.group(3));
            }
        }
        Matcher container = QUANTITY_CONTAINER_WORD.matcher(text);
        if (container.find()) {
            Integer count = parseAmount(container.group(1));
            return count == null ? null : new Quantity(count, container.group(2));
        }
        Matcher loose = QUANTITY_LOOSE.matcher(text);
        if (loose.find() && !DOSAGE_CONTEXT.matcher(text).find()) {
            Integer count = parseAmount(loose.group(1));
            return count == null ? null : new Quantity(count, loose.group(2));
        }
        return null;
    }

    /**
     * 这个位置落在某个「一共/总共 + 数字 + 量词」短语里吗。
     * <p>
     * {@link #parseDosage} 靠它把总量误判成用量挡掉。**必须比位置、不能只比「前面有没有『一共』」**：
     * 「每天一次，一共30片」里「一共」并不贴着那个数字，只要判断「前面出现过一共」就会把
     * 前半句真正的用量也一起跳过。所以这里重新跑一遍 {@link #TOTAL_QUANTITY} 取它覆盖的区间。
     */
    private static boolean insideTotalQuantity(String text, int position) {
        Matcher total = TOTAL_QUANTITY.matcher(text);
        while (total.find()) {
            if (position >= total.start() && position < total.end()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 这个单位是不是「容器」（盒/瓶/箱/板/条）。
     * <p>
     * <b>为什么调用方必须知道这件事：</b>老人说的「两盒」不是一个可以直接存进药箱的数——
     * 药箱的 {@code total_quantity} 是<b>散装量</b>（片/袋/粒），跟「还能吃几天」
     * 用同一把尺子。而「盒」是容器，要知道一盒装多少才能换算。
     * <ul>
     *   <li>能拿到一盒装量 → × 出散装总量（「两盒」× 9 袋 = 18）；</li>
     *   <li>拿不到 → <b>不能把「2」直接当总量存</b>：用「2 盒」去配「一次 5 毫升」的用量，
     *       算出「还剩 0.2 天」，老人当天就会收到一条「药快没了」的假警报——
     *       比没有预警糟得多（同 {@code AddMedicineRequest#expiryDate} 那条原则）。</li>
     * </ul>
     * 所以这个判据必须只有一份，工具侧靠它决定「换算还是留空」。
     */
    public static boolean isContainerWordUnit(String unit) {
        return unit != null && QUANTITY_CONTAINER_WORD.matcher("1" + unit).matches();
    }

    /**
     * 频率，归一成<b>前端下拉框里已有的词形</b>
     * （每日一次~四次 / 睡前服用 / 两天吃一次 / 三天吃一次；真源 frontend/src/utils/drugFrequency.js）。
     * <p>
     * <b>顺序有意义，改动前先想清楚：</b>
     * <ol>
     *   <li>先判「点明时段」的说法（睡前/早晚/早中晚/晚上一次）；</li>
     *   <li>再判「只说次数」的说法（一天两次、每周三次）。</li>
     * </ol>
     * 「睡前一次」里既有「睡前」也有「一」，让次数先命中就会把它变成「每日一次」→
     * {@link #inferTimeSlots} 排到<b>早上</b>。这是已经踩过的坑。
     * <p>
     * <b>为什么放宽到包外可见（2026-09-23 由包私有改成 public）</b>：模型给工具填的频率是
     * <b>自由文本</b>，它落在 {@code AiToolServiceImpl} 那条路上，落库前必须过一遍
     * <b>同一份</b>归一化（那边若再写一份判断，就是又一处分叉源）。
     */
    public static String parseFrequency(String text) {
        if (BEFORE_BED_WORD.matcher(text).find()) {
            return "睡前服用";
        }
        if (THREE_SLOTS.matcher(text).find()) {
            return "每日三次";
        }
        if (MORNING_EVENING.matcher(text).find() || MORNING_AND_EVENING.matcher(text).find()) {
            return "每日两次";
        }
        // 间隔型要在次数型之前判：「两天吃一次」「三天吃一次」里的「两 / 三」说的是<b>间隔</b>，
        // 不是一天吃几次。顺序反了会被 TIMES_PER_DAY 吃掉，变成「每日两次 / 每日三次」。
        // 三天的又必须在两天之前：「隔两天吃一次」里含「两天吃一次」。
        if (THREE_DAY_INTERVAL.matcher(text).find()) {
            return "三天吃一次";
        }
        if (EVERY_OTHER_DAY.matcher(text).find()) {
            return "两天吃一次";
        }
        if (AS_NEEDED.matcher(text).find()) {
            return "必要时服用";
        }
        Matcher times = TIMES_PER_DAY.matcher(text);
        if (times.find()) {
            Integer count = parseAmount(times.group(1));
            return count == null ? null : "每日" + cnCount(count) + "次";
        }
        if (EVENING_ONCE.matcher(text).find()) {
            return "睡前服用";
        }
        if (DAYTIME_ONCE.matcher(text).find()) {
            return "每日一次";
        }
        Matcher perWeek = PER_WEEK.matcher(text);
        if (perWeek.find()) {
            Integer count = parseAmount(perWeek.group(1));
            return count == null ? null : "每周" + cnCount(count) + "次";
        }
        if (PER_MONTH.matcher(text).find()) {
            return "每月一次";
        }
        Matcher meal = MEAL_RELATED.matcher(text);
        if (meal.find()) {
            return meal.group(1) + "服用";
        }
        // 「每天」「每日」「一天」光杆出现 = 每日一次
        if (Pattern.compile("(每天|每日|一天|1天)").matcher(text).find()) {
            return "每日一次";
        }
        return null;
    }

    /**
     * 老人是否说了「长期」「一直」这类**没有结束日**的说法。
     * <p>
     * 为什么必须单独暴露：{@link #parseDurationDays} 对「说了长期」和「压根没说疗程」
     * 都返回 null，而这两件事在上层是<b>相反</b>的处理——
     * 一个是「不必再问、就一直吃下去」，另一个是「缺信息、该追问他吃多久」。
     * 调用方（提醒疗程、加药箱疗程）靠这个把两者分开。
     */
    public static boolean saysLongTerm(String text) {
        return text != null && LONG_TERM.matcher(text).find();
    }

    /**
     * 疗程天数（含今天）。「吃一个星期」= 7、「三天」= 3、「一个月」= 30、「半个月」= 15。
     * <p>
     * 说了「长期」就返回 null：那是「没有结束日期」的意思，不是「查不到的疗程」——
     * 上层据此不写 end_date，而每日复制计划的任务会一直延续下去。
     */
    static Integer parseDurationDays(String text) {
        if (LONG_TERM.matcher(text).find()) {
            return null;
        }
        // 说了绝对年月（「明年三月」「2027年5月」）→ 那是在说有效期，不是在说吃多久。
        // 不见这道闸：「明年三月」里的「三月」会被读成 90 天，确认话术变成
        // 「…先吃 90 天、有效期到2027年3月」——他答的是有效期，听到的却是个疗程。
        if (ABSOLUTE_DATE_WORD.matcher(text).find()) {
            return null;
        }
        // 「两天吃一次，先吃两周」里的「两天吃一次」是间隔，不是疗程。
        // 不先摘掉它，第一个数会被当成疗程天数：疗程比间隔还短，末次就是第一次（V18）
        Matcher matcher = DURATION.matcher(ReminderTimeResolver.withoutIntervalPhrase(text));
        if (!matcher.find()) {
            return null;
        }
        String numberText = matcher.group(1);
        String unit = matcher.group(2);
        // 「半个月」= 15 天；「半周」这种没法整算的就不猜
        if ("半".equals(numberText)) {
            return "月".equals(unit) ? 15 : null;
        }
        Integer amount = ChineseNumberParser.parse(numberText);
        if (amount == null) {
            return null;
        }
        return switch (unit) {
            case "天", "日" -> amount;
            case "周", "星期", "礼拜" -> amount * 7;
            case "月" -> amount * 30;
            default -> null;
        };
    }

    /**
     * 药名候选。**刻意保守：认不出就返回 null。**
     * <p>
     * 三条路，依次是：
     * <ol>
     *   <li><b>整句（削掉客套、动词、数量前缀后）本身就像个药名</b>——补答「阿司匹林」「一盒999感冒灵」走这条；</li>
     *   <li><b>分句后某一段像药名</b>——「999感冒灵，最近一个星期睡前吃」走这条，逗号前那截正好是药名；</li>
     *   <li><b>句子里以剂型词收尾的片段</b>——「吃点999感冒灵颗粒」走这条。</li>
     * </ol>
     * <b>为什么不从长句里硬切：</b>试过「把用量/频率/疗程的表达挖掉、剩下的当药名」那种残留法，
     * 结果「帮我加入药箱」会被切成一个叫「帮我加入药箱」的药名。正则切药名在自由口语上
     * 天然不可靠，所以不硬切——长句里夹着药名（「医生给我开了999感冒灵颗粒」）这种，
     * 交给两条更靠谱的路：模型路径按 schema 填 {@code drugName}，以及
     * {@link VoiceDrugNameResolver} 拿药品库里的名字去句子里做<b>包含匹配</b>（词表是封闭的，比正则准）。
     */
    static String parseDrugName(String text) {
        // 句首挂着时间词的句子（「我刚刚买了一盒降压药」），削完之后剩下的候选
        // **必须还看得出是个药名**（见 looksLikeDrug）。为什么非要有这道追加闸：
        // 「我今天心情不好」「今天天气不错」削掉「我/今天」之后，剩的「心情不好」「天气不错」
        // 一样是 4 个字、没有噪声词、没有功能词 —— 与「降压药」逐条都分不出来。
        // 而这两类句子的后果完全不同：前者是他在说闲话（那时**绝不能**把它当成药名，
        // 更不该接着追问「一次吃多少」），后者才是"句首两个字把药名挡住了"。
        // 判据取「有没有剂型字/药字」：这是药名与非药名之间唯一可靠的差别。
        // ⚠️ 这道闸**只在真削掉时间词时才加上**：不带时间词的句子一条都不受影响
        //（「帮我加一盒999感冒灵」的「999感冒灵」没有剂型字，照旧认得出）。
        boolean timeWordTrimmed = startsWithTimeWord(text);
        String whole = trimPrefixes(text);
        if (isDrugNameShaped(whole) && (!timeWordTrimmed || looksLikeDrug(whole))) {
            return whole;
        }
        for (String segment : SEGMENT_SPLIT.split(text)) {
            String candidate = trimPrefixes(segment);
            if (isDrugNameShaped(candidate)
                    && (!startsWithTimeWord(segment) || looksLikeDrug(candidate))) {
                return candidate;
            }
        }
        Matcher like = DRUG_NAME_LIKE.matcher(text);
        while (like.find()) {
            String candidate = trimPrefixes(like.group());
            if (isDrugNameShaped(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 句首（削掉「帮我/我想」这类客套之后）是不是挂着时间词。
     * <p>
     * 只用来决定「要不要给候选加一道『像药名』的追加闸」，不参与削字本身 ——
     * 削字在 {@link #trimPrefixes} 里，两处共用 {@link #LEADING_TIME_WORD} 同一张词表。
     */
    private static boolean startsWithTimeWord(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String afterFiller = LEADING_FILLER.matcher(text.trim()).replaceFirst("");
        return LEADING_TIME_WORD.matcher(afterFiller).find();
    }

    /**
     * 名字里带剂型字或「药」字（「降压药」「999感冒灵颗粒」「阿司匹林肠溶片」）。
     * <p>
     * <b>只在一种情形下当判据用（2026-09-24）</b>：句子句首挂着时间词、被削掉之后，
     * 剩下的候选必须还看得出是个药名。否则「我今天心情不好」削成「心情不好」、
     * 「今天天气不错」削成「天气不错」，光看长度和噪声词跟「降压药」一模一样，
     * 系统会把它当成药名接着问「「心情不好」一次吃多少？」——
     * 而这两句是<b>闲话</b>，半成品要让路，不能被追问劫持
     * （守这两条的用例：{@code MedicineBoxUpdateSlotDraftTest.说闲事不算在答_半成品要让路}、
     * {@code VoiceCommandServiceTest.抽不到槽位_规则层也没命中_当没听清}）。
     * <p>
     * ⚠️ 这不是"药名必须带剂型字"：不带时间词的句子照旧不看这一条，
     * 所以「帮我加一盒999感冒灵」里的「999感冒灵」不会被误伤。
     */
    private static boolean looksLikeDrug(String candidate) {
        return candidate != null && DRUG_FORM_WORD.matcher(candidate).find();
    }

    /**
     * 「药名长什么样」的收尾/尾部字：剂型字与「药」字。
     * 与 {@link #DRUG_NAME_LIKE} 那一串有交集但**不是同一份** —— 那一串用在
     * "从整句里捞出一段以剂型收尾的片段"（要求收尾），这一份用在"名字里带没带"（find）。
     * 两处用途不同，别合并。
     */
    private static final Pattern DRUG_FORM_WORD = Pattern.compile(
            "(药|片|粒|胶囊|颗粒|丸|散|膏|贴|栓|糖浆|口服液|滴剂|喷剂|混悬液|注射液|软膏|气雾剂|喷雾剂|凝胶|洗剂|酊)");

    /**
     * 「这一段看起来能不能当药名」——长度、噪声词、功能词、纯槽位值、总量短语逐项排除。
     * <p>
     * 全部是排除法：药名是唯一一个填错也没人拦得住的槽位，所以宁可多问一句。
     */
    private static boolean isDrugNameShaped(String candidate) {
        if (candidate == null) {
            return false;
        }
        String text = candidate.trim();
        if (text.length() > MAX_DRUG_NAME_LENGTH) {
            return false;
        }
        // 两个字又没有剂型词/字母数字的，多半是症状或口语词（「头疼」「嗓子」），不是药名
        if (text.length() < MIN_DRUG_NAME_LENGTH && !text.matches(".*[A-Za-z0-9].*")) {
            return false;
        }
        // 光杆数字不是药名。分句符里含空格，「一共 30 片」会被拆成「一共 / 30 / 片」，
        // 那个「30」正好借上面那道闸的漏洞过关（含数字 ⇒ 不算太短），下面每条判据也拦不住它，
        // 于是顶替成药名。药名里可以有数字（「999感冒灵」「维生素B6」），但不会只有数字。
        if (text.matches("[0-9]+")) {
            return false;
        }
        if (NAME_NOISE.matcher(text).find()
                || FUNCTION_WORDS.matcher(text).find()
                // 「我不认识字」这类：他说的是自己不行，不是某个药
                || SELF_LIMITATION.matcher(text).find()
                || QUANTITY_CONTAINER.matcher(text).find()
                || SLOT_VALUE_ONLY.matcher(text).find()
                // 「一共30片」整段就是一句总量，不是药名。上面两条拦不住它：
                // QUANTITY_CONTAINER 只认容器词收尾，SLOT_VALUE_ONLY 要求数字打头，
                // 而它前面顶着「一共」两个字。
                // 用 find 而不是 matches：总量黏在药名后面（「阿司匹林一共30片」）时，
                // matches 放它整段过去，药箱里就多出一个叫「阿司匹林一共30片」的药。
                // 这里宁可退回追问一句——名字填错是没人拦得住的那一类。
                || TOTAL_QUANTITY.matcher(text).find()
                // 「明年三月」整段就是个日期。上面几条拦不住它（不带数字、不含噪声词），
                // 见 DATE_ONLY 的说明 —— 它顶替药名的后果是一路写进药箱与药品库
                || DATE_ONLY.matcher(text).matches()) {
            return false;
        }
        // 光「药」「片」「粒」不是名字
        return !text.matches("^[药片粒袋支颗丸滴]+$");
    }

    /**
     * 落库、规则层共用的那个问题：「这一段配当药名吗」。
     * <p>
     * <b>为什么把它开成 public：</b>判据只该有一份。「什么像药名」这件事已经收在
     * {@link #isDrugNameShaped} 里（长度、噪声词、功能词、自我陈述、总量短语、日期……），
     * 而用到它的地方不止槽位解析——规则层从长句里切名字、AI 兜底往
     * {@code drug_base} 落库前也得过同一道闸。谁再抄一份，两份判据迟早分叉，
     * 而分叉的表现就是「一边觉得像药名、另一边觉得不像」，老人听到的话前后不一。
     */
    public static boolean looksLikeDrugName(String candidate) {
        return isDrugNameShaped(candidate);
    }

    /**
     * 这句里的那个「数字 + 散装量词」是不是<b>两可</b>的（「两片」「30粒」）——
     * 说得通「一次吃多少」，也说得通「一共多少」。
     * <p>
     * 判据是<b>两边都没有各自的独有标记</b>：
     * 有「一次/每次/一顿/每顿/各」→ 是用量；有「一共/总共/大约」或容器词（盒/瓶/箱/板/条）→ 是总量；
     * 两者都没有时（老人就说了「两片」两个字），只能靠「刚才问的是哪一项」来归位。
     * <p>
     * 为什么这件事要单独判而不是让两边都填（2026-09-21 端到端实测）：
     * 系统问「一次吃多少」，老人答「两片」，两个槽位被同时填上 ⇒
     * <b>「一共多少」这一步被静默跳过</b>，药箱里留下一个他没说过的总量，
     * 缺药预警就按这个编出来的数算「还能吃几天」——而那是少爷定的红线。
     */
    public static boolean cannotTellDosageFromTotal(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return !DOSAGE_CONTEXT.matcher(text).find()
                && !TOTAL_QUANTITY.matcher(text).find()
                && !QUANTITY_CONTAINER_WORD.matcher(text).find();
    }

    /**
     * 这盒药一天吃<b>哪几顿</b> —— <b>有列读列、没列才推</b>（V20，2026-09-24 少爷拍板）。
     * <p>
     * 「一天两次」只说了几顿，没说哪两顿：可能是早上+晚上，也可能是中午+晚上。
     * 老人选过一次之后，他的选择存在 {@code user_medicine_box.time_slots}；
     * 只要那列有值，就<b>一律以它为准</b>，不许再拿频率去推——推出来的默认值会把他的选择冲掉。
     * <p>
     * 列空 = 还没人问过他哪几顿（迁移前的老数据全是空）⇒ 退回 {@link #inferTimeSlots}，
     * 与加这一列之前的行为完全一致。
     */
    public static List<String> slotsOf(UserMedicineBox boxItem) {
        return boxItem == null
                ? List.of()
                : slotsOf(boxItem.getTimeSlots(), boxItem.getFrequency());
    }

    /**
     * 同上，接两个字符串的重载 —— 给只拿到 DTO（{@code MedicineBoxResponse}）的地方用。
     * 口径与读实体那一版<b>完全一样</b>，不许在两处各判一次"有没有值"。
     */
    public static List<String> slotsOf(String timeSlots, String frequency) {
        List<String> stored = parseTimeSlots(timeSlots);
        return stored.isEmpty() ? inferTimeSlots(frequency) : stored;
    }

    /**
     * 解析 {@code time_slots} 列（逗号分隔）→ 时段表，顺序按「早→中→晚→睡前」归位、不吃原串顺序。
     * <p>
     * 认不出的词<b>直接丢掉</b>，全认不出返回空表（由调用方决定退回推断）：
     * 宁可当他没说，也别把一个脏值当成一个时段去铺日历。
     */
    public static List<String> parseTimeSlots(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String slot : ALL_SLOTS) {
            for (String part : raw.split(",")) {
                if (slot.equals(part.trim()) && !result.contains(slot)) {
                    result.add(slot);
                    break;
                }
            }
        }
        return result;
    }

    /** 四个时段的固定顺序（与 {@code medication_plan.time_slot} 的显示顺序一致） */
    public static final List<String> ALL_SLOTS = List.of(MORNING, NOON, EVENING, BEFORE_BED);

    /**
     * 从药箱的「服用频率」文字推断该排哪几个时段。
     * <p>
     * <b>分两段，顺序不能颠倒：</b>
     * <ol>
     *   <li>老人<b>已经把时段说出来了</b>（「睡前」「早晚」「早中晚」）→ 照他说的排；</li>
     *   <li>他只说了<b>次数</b>（一天两次/三次）→ 才按次数铺开。</li>
     * </ol>
     * 之所以必须先判时段再判次数：「睡前一次」这句里既有「睡前」也有「一」，
     * 一旦让「一」先命中，就会把睡前吃排成<b>早上</b>——老人该睡的时候没被提醒，早上却响了。
     * <p>
     * <b>取值口径与前端 {@code AddToPlanModal.getRecommendedSlots} 一致</b>（含
     * 「晚上 → 睡前」这条习惯，以及「每日四次 → 早中晚睡前」）：同一个频率，
     * AI 建的计划和前端弹窗的推荐必须指向同一批时段，否则老人会看到两套说法。
     * <p>
     * 最后那条兜底刻意是「早晚两次」而不是「早上一次」：没认出来时
     * <b>宁可多提醒一次，也别漏掉一顿药</b>。
     */
    public static List<String> inferTimeSlots(String frequency) {
        if (frequency == null || frequency.isEmpty()) {
            return List.of(MORNING, EVENING);
        }
        // ① 已点明时段 → 照他说的排（必须在次数之前）
        if (frequency.contains("早中晚") || frequency.contains("三餐") || frequency.contains("三顿")) {
            return List.of(MORNING, NOON, EVENING);
        }
        if (frequency.contains("早晚")) {
            return List.of(MORNING, EVENING);
        }
        // 「早上…晚上」都说到了，是两个时段，别落到下面只取晚上
        if (hasAny(frequency, "早上", "早晨", "清晨", "上午") && hasAny(frequency, "晚上", "夜里", "夜间")) {
            return List.of(MORNING, EVENING);
        }
        // 「睡前」「晚上」都归睡前（21:00），跟前端 AddToPlanModal 的推荐保持一致
        if (hasAny(frequency, "睡前", "临睡", "每晚", "晚上", "夜里", "夜间")) {
            return List.of(BEFORE_BED);
        }
        if (hasAny(frequency, "早上", "早晨", "清晨", "上午")) {
            return List.of(MORNING);
        }
        if (hasAny(frequency, "中午", "下午")) {
            return List.of(NOON);
        }
        // ①′ 间隔服药：「两天吃一次 / 三天吃一次」里的「两 / 三」是<b>间隔</b>，不是一天吃几次。
        // 拦不住的话下面会按次数铺成「一天两次 / 一天三次」——老人隔天吃一次的药，
        // 系统却一天催他两回，还会把每日消耗算多一倍（缺药预警跟着提前）。
        // 间隔型一律排早上一次（时段本身由老人自己说的「早上/睡前」决定，那种情况在上面 ① 已经接住）。
        if (intervalDaysOf(frequency) > 1) {
            return List.of(MORNING);
        }
        // ② 只说了次数 → 按次数铺开
        if (frequency.contains("4") || frequency.contains("四")) {
            return List.of(MORNING, NOON, EVENING, BEFORE_BED);
        }
        if (frequency.contains("3") || frequency.contains("三")) {
            return List.of(MORNING, NOON, EVENING);
        }
        if (frequency.contains("2") || frequency.contains("两") || frequency.contains("二")) {
            return List.of(MORNING, EVENING);
        }
        if (frequency.contains("1") || frequency.contains("一")) {
            return List.of(MORNING);
        }
        return List.of(MORNING, EVENING);
    }

    // ── 间隔服药：「两天吃一次 / 三天吃一次」 ────────────────────────────────────
    //
    // 「今天该不该吃这盒药」这个判断要同时落到**三条互相独立的写入路径**上：
    // ① 0 点复制昨天（ScheduledTask）；② 今天没有计划时按历史时段补今天（PlanServiceImpl#getTodayPlan）；
    // ③ 改吃法重排明天（PlanServiceImpl#reschedulePlanForDate）。
    // 所以判据必须只有一份：intervalDaysOf + dueOn。
    // 各写一份的分叉后果已经见过（「改用法认得、改剩余量不认得」那类，见 #48）。

    /**
     * 频率 → <b>间隔天数</b>：1 = 每天都吃（默认）、2 = 「两天吃一次」、3 = 「三天吃一次」。
     * <p>
     * 认不出的一律当 1（每天），与 {@link #inferTimeSlots} 的兜底同一条原则：
     * <b>宁可多提醒一次，也别漏掉一顿药</b>——把每日型误判成间隔型会让老人少吃药，
     * 反过来只会多响一次。
     * <p>
     * 「隔日一次」是前端旧下拉框里的老词形（2026-09-23 起不再是可选项），
     * 药箱里已经存着的那些仍按 2 天算，别让它们退化成每天。
     */
    public static int intervalDaysOf(String frequency) {
        if (frequency == null || frequency.isBlank()) {
            return 1;
        }
        // 判据只有一份（与 elder_reminder 那条线共用）：对方返回 null 表示「没说间隔」，
        // 而这里是药箱口径——认不出一律按每天，宁可多提醒一次，也别漏掉一顿药
        Integer days = ReminderTimeResolver.intervalDaysOf(frequency);
        return days == null ? 1 : days;
    }

    /**
     * 这一天该不该吃这盒药 —— <b>间隔服药的唯一判据</b>。
     * <p>
     * 规则：以「开始服药日期」为<b>固定原点</b>往后数格子，天数差能被间隔整除的那天就该吃
     * （原点当天算第 0 格，所以开始吃的那天一定吃）。
     * <p>
     * <b>固定原点＝不用记「上次是哪天吃的」</b>：原点是
     * {@code user_medicine_box.start_date}，这个字段本来就有，不加列、不做数据迁移。
     * 反过来看，「上次哪天吃的」这种滚动记忆一旦漏记一次就把整个节奏带偏；
     * 而算格子是纯函数——同样的输入永远同样的答案，单测可以把日期参数化穷举。
     * <p>
     * 三个「不跳」的兜底都遵循同一条原则（宁可多提醒一次，也别漏掉一顿药）：
     * 间隔 = 1、{@code startDate} 为空（老数据没填）、{@code date} 早于原点 —— 都当每天吃。
     */
    public static boolean dueOn(String frequency, LocalDate startDate, LocalDate date) {
        int interval = intervalDaysOf(frequency);
        if (interval <= 1 || startDate == null || date == null || date.isBefore(startDate)) {
            return true;
        }
        return ChronoUnit.DAYS.between(startDate, date) % interval == 0;
    }

    // ── 小工具 ────────────────────────────────────────────────────────────────

    private static boolean hasAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 削掉「帮我/我想」「吃/服用」「一盒/两片」「刚刚/昨天」这些前缀，剩下的才是药名候选。
     * <p>
     * 五个判据要轮流上：「一盒999感冒灵」得先削「一盒」才能看出是药名，
     * 而削完可能又露出新的成分（「帮我吃阿司匹林」露出动词、「买了两盒」露出「了」），
     * 所以循环几轮再做判断。
     * <p>
     * 顺序是刻意的：<b>先削客套与指代，再削时间词，然后才是动词与数量</b>——
     * 「我刚刚买了一盒降压药」正是这个顺序走通的（削「我」→ 削「刚刚」→ 削「买」→
     * 削「了」→ 削「一盒」→ 剩「降压药」）。时间词若排在动词后面，
     * 首字「刚」不是动词就会把那一步卡死，整段原地留下（见 {@link #LEADING_TIME_WORD}）。
     */
    private static String trimPrefixes(String text) {
        String result = text == null ? "" : text.trim();
        for (int round = 0; round < 4; round++) {
            String before = result;
            result = LEADING_FILLER.matcher(result).replaceFirst("");
            result = LEADING_TIME_WORD.matcher(result).replaceFirst("");
            result = trimLeadingVerbs(result);
            result = LEADING_PARTICLE.matcher(result).replaceFirst("");
            result = trimLeadingQuantity(result);
            if (result.equals(before)) {
                break;
            }
        }
        return result.trim();
    }

    /** 「两」→「2」、「半」保留（「半片」比「0.5片」更像老人说的话） */
    private static String normalizeNumber(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        if (raw.matches("\\d+")) {
            return raw;
        }
        if ("半".equals(raw)) {
            return "半";
        }
        Integer digit = cnDigit(raw.charAt(0));
        return digit == null ? raw : String.valueOf(digit);
    }

    /**
     * 单个汉字数字 → 数值。真源在 {@link ChineseNumberParser}（全项目只该有一份）。
     * <p>
     * <b>别用「在字符串里找下标」那种写法</b>：{@code "零一二两三四五六七八九十".indexOf('两')}
     * 是 <b>3</b>，于是「两片」变成「3片」、「一天两次」变成「每日三次」——
     * 位置和数值在「两」这里就错开了，往后全错。这条血泪已经写进
     * {@link ChineseNumberParser#singleDigit(char)} 的逐字对照表里，别在别处再犯。
     */
    private static Integer cnDigit(char ch) {
        return ChineseNumberParser.singleDigit(ch);
    }

    /** 单位统一成小写字母形式，避免「ML」「ml」在同一列里混着存 */
    private static String normalizeUnit(String unit) {
        if (unit == null) {
            return "";
        }
        return switch (unit) {
            case "ML" -> "ml";
            case "G" -> "g";
            default -> unit;
        };
    }

    /** 1~10 的阿拉伯数字 → 中文（前端词表写的是「每日三次」不是「每日3次」） */
    private static String cnCount(int count) {
        String[] names = {"", "一", "两", "三", "四", "五", "六", "七", "八", "九", "十"};
        return count >= 1 && count <= 10 ? names[count] : String.valueOf(count);
    }

    private static Integer parseAmount(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        if ("半".equals(trimmed)) {
            return null;
        }
        if (trimmed.matches("\\d+")) {
            return Integer.valueOf(trimmed);
        }
        if ("几".equals(trimmed)) {
            return null;
        }
        Integer digit = cnDigit(trimmed.charAt(0));
        // 「零次」这种不算数：一天吃零次是没吃，不是有效频率
        return digit == null || digit == 0 ? null : digit;
    }

    private static String trimLeadingVerbs(String text) {
        String result = text;
        int guard = 0;
        while (!result.isEmpty() && guard++ < 4) {
            char first = result.charAt(0);
            if (LEADING_VERBS.indexOf(first) >= 0 && result.length() > 1) {
                result = result.substring(1);
            } else {
                break;
            }
        }
        return result.trim();
    }

    private static String trimLeadingQuantity(String text) {
        String result = text;
        for (int round = 0; round < 3; round++) {
            String stripped = LEADING_QUANTITY.matcher(result).replaceFirst("");
            if (stripped.equals(result)) {
                break;
            }
            result = stripped.trim();
        }
        // 再削一层「光杆量词」：「买了个降压药」削掉「买/了」之后剩的是「个降压药」
        // （见 LEADING_BARE_UNIT 的说明），不削掉它，药名就成了「个降压药」
        for (int round = 0; round < 3; round++) {
            String stripped = LEADING_BARE_UNIT.matcher(result).replaceFirst("");
            if (stripped.equals(result)) {
                break;
            }
            result = stripped.trim();
        }
        return result;
    }
}
