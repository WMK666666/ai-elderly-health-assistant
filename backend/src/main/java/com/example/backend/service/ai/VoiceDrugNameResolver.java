package com.example.backend.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.common.util.DrugDisplayName;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.service.MedicineBoxService;
import com.example.backend.service.PlanService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 语音指令的「药名纠错」前置检查：老人说的药名和已知药品「像但不完全像」时，
 * 把候选摆出来反问他一句，而不是照错名办下去。
 * <p>
 * <b>为什么要单独一层，而不是塞进工具里</b>：
 * 工具是「被放行之后把它做掉」，此时确认已经过完了。若在工具里反问，
 * 老人答「对」的时候动作已经落库、暂存的待确认件也已消费掉——没有任何机制再走一遍，
 * 他就必须把整句话重说一遍。所以纠错必须发生在<b>确认之前</b>，
 * 由确认环节顺带把候选念出来，老人答「对」时执行的就是纠正后的名字。
 * <p>
 * <b>候选从哪取（这一步决定了纠正后能不能真匹配上）</b>：
 * <ul>
 *   <li>{@code create_reminder}：取<b>药箱在服药品</b>，并且把每件药的<b>三个名字都登记成身份</b>
 *       （显示名/通用名/商品名/俗名）。提醒里的药名是做记录用的，登记全了才不会把
 *       「老人说了这件药的通用名」误判成听岔（详见 {@link #medicineBoxIdentities}）。</li>
 *   <li>{@code mark_dose_taken}：取<b>今日未服计划的药名</b>，
 *       登记<b>工具配对时真正会用的那一份名字</b>（俗名/通用名/商品名三个都登记）。
 *       候选若来自药箱就可能给出一个「今天压根没有计划」的药——纠正完照样对不上，白问一句。
 *       （原先与它并列的 {@code mark_dose_missed} 已于 2026-09-25 随「跳过」一并删除。）
 *       <b>判据是「候选词表必须等于工具匹配的词表」</b>：工具用哪几个名字配对（互含），
 *       这里就必须登记哪几个——少登记会对着屏幕上明明看得见的名字反问一句
 *       （2026-09-22 实测，详见 {@link #todayPlanIdentities}），多登记会「说对了、不反问」却配不上。</li>
 *   <li>{@code add_medicine_box}：取<b>药品库全库</b>（{@link #drugBaseIdentities}）。
 *       加药是往库里<b>找一件药</b>，而老人听岔的那个名字恰恰在库里查不到，
 *       所以候选只能全量取、不能拿错名去搜；登记通用名与商品名——
 *       正是工具 {@code resolveDrugForBox} 比对的那两个名字。</li>
 *   <li>{@code update_medicine_box}：取<b>药箱显示名</b>（{@link #boxDisplayIdentities}）。
 *       改用法要先在药箱里认出是哪一盒，工具比的就是显示名这一个名字。</li>
 * </ul>
 * <p>
 * 名字归一化与相似度判定全部委托 {@link DrugNameSuggester}，本类只负责
 * 「从哪取候选、登记哪些名字」和「把纠正写回参数」。
 */
@Component
public class VoiceDrugNameResolver {

    private static final Logger logger = LoggerFactory.getLogger(VoiceDrugNameResolver.class);


    /** 药箱里查不到药品基础信息时的占位名，它不是真药名，不能当候选念给老人 */
    private static final String UNKNOWN_DRUG_LABEL = "未知药品";

    /** 只有这些工具的参数里带药名，其余工具不查库、不反问 */
    private static final Set<String> DRUG_NAME_TOOLS = Set.of(
            "create_reminder",
            "mark_dose_taken",
            MedicineBoxDraft.TOOL_NAME,
            MedicineBoxDraft.UPDATE_TOOL_NAME);

    /**
     * 药品库候选最多取多少行。
     * <p>
     * 纠错是每次带药名的写命令都要跑一遍的，候选池不能随时间无限长——药品库会一直变大
     * （老人说了库外的新药时，AI 查到的那份会落库，见 {@code DrugService.getDrugDetailByName}）。
     * 上限给得宽（当前种子数据 96 行），真被截断时受影响的只是
     * 「最像的那个候选恰好排在截断之后」，而那种情况下本来也多半达不到相似度阈值、不会反问。
     */
    private static final int DRUG_BASE_SCAN_LIMIT = 500;

    /**
     * 整句反查时，库名至少这么长才敢认。
     * <p>
     * 库里两三字的名字不少（「感冒灵」这种），拿去做整句包含匹配太容易撞上——
     * 老人说「我要买感冒药」就会命中。3 是实测的界线：「红花油」3 字、「999感冒灵」7 字
     * 都要救得回来，两字的名字宁可留给规则层与追问去解决。
     */
    private static final int MIN_MENTION_LENGTH = 3;

    private final DrugNameSuggester suggester;
    private final MedicineBoxService medicineBoxService;
    private final PlanService planService;
    private final DrugBaseMapper drugBaseMapper;

    public VoiceDrugNameResolver(DrugNameSuggester suggester,
                                 MedicineBoxService medicineBoxService,
                                 PlanService planService,
                                 DrugBaseMapper drugBaseMapper) {
        this.suggester = suggester;
        this.medicineBoxService = medicineBoxService;
        this.planService = planService;
        this.drugBaseMapper = drugBaseMapper;
    }

    /**
     * 一次药名纠错的结果。
     *
     * @param heard              老人说的那个片段（原样，用于日志与话术里对照）
     * @param candidate          建议改成的药名（药品库里的真名，念给老人听的就是它）
     * @param correctedArguments 换好药名的参数，确认通过后应当用它去执行
     */
    public record Correction(String heard, String candidate, Map<String, Object> correctedArguments) {

        /** 反问话术。只问一句，不替老人下结论。 */
        public String question() {
            return "您说的是不是「" + candidate + "」？";
        }
    }

    /**
     * 判断这次工具调用要不要先做药名纠错。
     *
     * @return 需要反问时给出候选；药名本来就对得上、差得太远、或者这次调用不带药名时返回空
     */
    public Optional<Correction> resolve(Long userId, String toolName, Map<String, Object> arguments) {
        if (userId == null || toolName == null || arguments == null
                || !DRUG_NAME_TOOLS.contains(toolName)) {
            return Optional.empty();
        }
        String heard = anchorOf(toolName, arguments);
        if (heard.isBlank()) {
            return Optional.empty();
        }
        List<DrugNameSuggester.DrugIdentity> identities = identitiesFor(userId, toolName);
        if (identities.isEmpty()) {
            return Optional.empty();
        }

        Optional<String> candidate = suggester.suggestByIdentity(heard, identities);
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        logger.info("语音药名纠错命中 - userId: {}, 工具: {}, 听到: {}, 建议: {}",
                userId, toolName, heard, candidate.get());
        return Optional.of(new Correction(heard, candidate.get(),
                applyCorrection(toolName, arguments, heard, candidate.get())));
    }

    /**
     * 「这句话里直接提到了药品库的哪一件药」——给<b>槽位抽取</b>当兜底（#38）。
     * <p>
     * 与 {@link #resolve} 的区别是<b>问的问题不同</b>，别混：那个问「老人报的名字像不像库里的某个」
     * （名字已经有了，只是可能听岔 → 纠错）；本方法问「这句话里写着库里的哪个名字」
     * （名字压根没被抽出来 → 补抽）。
     * <p>
     * <b>为什么必须补这一步</b>：规则层抽药名要求以剂型词收尾（{@code DRUG_NAME_HINT} 只认
     * 片/胶囊/颗粒/口服液/丸），「帮我把999感冒灵加入药箱」里的名字没有后缀 ⇒ 抽不出 ⇒
     * {@code dispatch} 时 {@code drugName} 是空的 ⇒ 系统回头问老人「这药叫什么名字？」，
     * 而那句话他才刚说完。实测复现见 {@code output/smoke/t19-1-pending-recheck.py}。
     * <p>
     * <b>为什么也放行 {@link MedicineBoxDraft#UPDATE_TOOL_NAME}（2026-09-22 实测后扩，#2）</b>：
     * 原先它只在「往药箱加药」上开着，理由写的是「药箱那三个『先认出是哪一盒』的工具
     * 各有自己的抽名路（{@code FINISH_NAME_HINT} 等），改范围要另有一次实测」。
     * 那次实测在改药箱这条路上做了：<b>它根本没有自己那条路</b>——
     * 规则层给它的就是通用那份抽名（{@link DrugBoxSlotParser#parseDrugName}），
     * 而这句实测原话「帮我修改药箱里的小柴胡颗粒」里，整段被功能词「药箱」一票否决，
     * 抽出来的候选 「修改药箱里的小柴胡颗粒」又过不了闸 ⇒ <b>药名是空的</b> ⇒
     * 系统回头问老人「您要改哪一盒药」，而那句话他才刚说完，和他上一句说的正是同一个名字。
     * 与 #38（「帮我把999感冒灵加入药箱」）当初的情形一模一样。
     * <p>
     * 而它的候选源本来就对：{@link #identitiesFor} 对这件工具取的是<b>药箱显示名</b>
     * （改用法要先在药箱里认出是哪一盒），所以这次扩展不需要新造词表，只是把同一份
     * 候选也用在「整句反查」上。
     * <p>
     * 另外三件「先认出是哪一盒」的工具（吃完/扔掉/不吃）仍不在这里：它们确实各有抽名路，
     * 而且 {@code FINISH_VERB} 那一路本来就抽得更宽，不在这批实测范围内。
     *
     * @return 库里那件药的显示名（命中最长的那个库名）；这句话里没有库名时返回空
     */
    public Optional<String> mentionedIn(Long userId, String toolName, String utterance) {
        if (utterance == null || utterance.isBlank() || !supportsMentionLookup(toolName)) {
            return Optional.empty();
        }
        try {
            return suggester.mentionedName(utterance, identitiesFor(userId, toolName), MIN_MENTION_LENGTH);
        } catch (Exception e) {
            // 与纠错同一条原则：这一步是锦上添花，查候选失败不该把老人正在办的事弄挂
            logger.warn("整句反查药名失败，跳过 - userId: {}, 错误: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 「这句话提到了药箱里的<b>哪几味</b>药」——一句话说好几个疗程的入口判据
     * （少爷 2026-09-26，任务 98）。
     * <p>
     * <b>候选刻意取「药箱显示名」这一档</b>（{@link #boxDisplayIdentities}），不用
     * {@link #medicineBoxIdentities} 那一份「登记全部三个名字」的：这里返回的那几个字会一路
     * 当成 {@code drugName} 用，而工具侧认「是哪一盒」的唯一判据是
     * {@code firstBoxItemNamed → sameDrug}，比的就是<b>药箱显示名</b>。
     * 若拿通用名去认（老人说的是通用名、药箱显示的是俗名，如「阿司匹林肠溶片」对「拜耳阿司匹林」），
     * 认出来的是个工具配不上的名字 —— 他会听到「药箱里没找到「阿司匹林肠溶片」」，
     * 而这药明明摆在他的药箱里。**认得出的名字必须是工具认得的那个名字。**
     * <p>
     * 与 {@link #mentionedIn} 同一族：都是「话在他嘴里」的兜底，查库失败一律当没认到，
     * 绝不让这一步把老人正在办的事弄挂。
     *
     * @return 句中提到的药箱显示名，<b>按在句子里的先后</b>排序；没认到返回空表
     */
    public List<String> mentionedAll(Long userId, String utterance) {
        if (utterance == null || utterance.isBlank()) {
            return List.of();
        }
        try {
            return suggester.mentionedNames(utterance, boxDisplayIdentities(userId), MIN_MENTION_LENGTH);
        } catch (Exception e) {
            logger.warn("整句反查多味药名失败，跳过 - userId: {}, 错误: {}", userId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 哪些工具允许「拿这句话去反查库里/药箱里的名字」。
     * <p>
     * 收成一个判据而不是在 {@link #mentionedIn} 里写两遍 {@code equals}：
     * 这两件工具的共同点是<b>参数里那个药名必须先在库里/药箱里认出一件来</b>
     * （加药是找一件药，改药是认出一盒），而它们<b>都没有</b>自己的抽名路——
     * 一个名字抽不出来，系统就回头问老人一个他刚说过的名字。见 {@link #mentionedIn} 的说明。
     */
    private static boolean supportsMentionLookup(String toolName) {
        return MedicineBoxDraft.isCreateTool(toolName) || MedicineBoxDraft.isUpdateTool(toolName);
    }

    // ── 取「老人说的是哪个片段」 ──────────────────────────────────────────────

    /**
     * 找出这次调用里代表药名的那个片段。
     * <p>
     * {@code mark_dose_*} 的药名一定在 {@code drugName} 参数里。{@code create_reminder} 则两种都有：
     * <ul>
     *   <li>模型路径：模型按 schema 填 {@code drugName}；</li>
     *   <li>规则层：{@code RuleIntentResolver} 认得出来时也填（如「吃降压药」→「降压药」），
     *       但判据保守，认不出时不填——「提醒我吃阿司匹林」没有剂型后缀就会被放过。</li>
     * </ul>
     * 所以 {@code drugName} 为空时仍要退到正文里找，否则规则层认不出的那几种说法永远得不到纠错。
     */
    private String anchorOf(String toolName, Map<String, Object> arguments) {
        String drugName = text(arguments, "drugName");
        if (!drugName.isBlank()) {
            return drugName;
        }
        if ("create_reminder".equals(toolName)) {
            return text(arguments, "content");
        }
        return "";
    }

    // ── 取候选 ──────────────────────────────────────────────────────────────

    /**
     * 取候选药品。四条路都返回「药品身份」，但**登记进去的名字数量刻意不同**——
     * 这一点决定了「老人说了这件药的另一个名字」会不会被误判成听岔，写错就是白问一句
     * 或者静默失配，所以下面几段注释别合并、别"顺手统一"。
     */
    private List<DrugNameSuggester.DrugIdentity> identitiesFor(Long userId, String toolName) {
        try {
            return switch (toolName) {
                case "create_reminder" -> medicineBoxIdentities(userId);
                case MedicineBoxDraft.TOOL_NAME -> drugBaseIdentities();
                case MedicineBoxDraft.UPDATE_TOOL_NAME -> boxDisplayIdentities(userId);
                default -> todayPlanIdentities(userId);
            };
        } catch (Exception e) {
            // 纠错是「锦上添花」的一步，查候选失败不该把老人正在办的事一起弄挂
            logger.warn("药名纠错取候选失败，跳过纠错 - userId: {}, 工具: {}, 错误: {}",
                    userId, toolName, e.getMessage());
            return List.of();
        }
    }

    /**
     * 药品库全库，供「往药箱加药」纠错用。
     * <p>
     * <b>候选必须全量取，不能拿老人说的那个名字去 LIKE 查。</b>
     * 那个名字之所以需要纠错，正是因为它<b>在库里查不到</b>：
     * 「阿斯匹林」LIKE 不进「阿司匹林肠溶片」，照着错名搜只会搜出空集，
     * 于是纠错最该发挥作用的那一刻永远拿不到候选、静默失效。
     * <p>
     * <b>只登记通用名与商品名，刻意不含俗名</b>，理由是「登记了就等于承认不用纠错」：
     * 工具侧 {@code resolveDrugForBox} 是拿老人说的名字去比库里的
     * <b>通用名与商品名</b>，俗名根本不在它的比对范围里。以真实数据 id=11 为例
     * （通用名「阿司匹林肠溶片」、商品名「拜阿司匹灵」、俗名「拜耳阿司匹林」——
     * 后者正是印在老人药盒上的字，他极可能就这么说）：
     * 若把俗名也登记成身份，老人说「拜耳阿司匹林」会被判成「说对了、不反问」，
     * 而工具紧接着两个名字都配不上——药箱里只留下一个没有 drug_id 的名字，
     * 今天排不了提醒，可他还以为排上了。<b>静默失配比多问一句糟得多。</b>
     * <p>
     * 附带说明一个<b>能力边界</b>：相似度是字符集 Jaccard，所以俗名与通用名毫无共同字时
     * 这条路也算不出相似度、问不出话（如「扑热息痛」对「对乙酰氨基酚片」交集为 0）。
     * 那种说法由工具侧兜底——落不上 drug_id 时它会明说「库里没查到、今天排不了提醒」，
     * 而不是假装排上了。要让工具也认俗名得另做设计：库里俗名有短而歧义的
     * （id=2 的俗名「感冒灵」指的却是复方氨酚烷胺片），直接放宽会静默匹配错药。
     * <p>
     * 念给老人听的是<b>通用名</b>：它既是工具最终写进药箱、以后一直显示给他看的那个名字
     * （{@code addMedicineBox} 写入的就是搜索结果的 drugName），也是库里必定匹配得上的那个名字。
     * 若念商品名，纠正之后写进药箱的仍是通用名，等于他刚点头确认的名字转眼又变成另一个。
     */
    private List<DrugNameSuggester.DrugIdentity> drugBaseIdentities() {
        // 这里刻意【不用】.select(DrugBase::getGenericName, ...) 做列裁剪：
        // eq / orderByAsc 这类 lambda 是**惰性**的（先包成 SQL 片段，真正拼 SQL 时才解析），
        // 而 .select(SFunction...) 是**急切**的——建 wrapper 的当下就要把方法引用解析成列名，
        // 那时若 MyBatis-Plus 还没为该实体建好 TableInfo 缓存就会直接抛
        // 「can not find lambda cache for this entity」（单元测试没有容器扫描，必然如此）。
        // 要命的是本方法抛出的异常会被下面的 catch 当成「查候选失败」吞掉，
        // 结果是纠错静默失效、一句报错都没有。药品库是参考表、候选池本来就设了上限，
        // 多读几列的代价可以忽略，不值得为这点裁剪冒静默失效的风险。
        List<DrugBase> drugs = drugBaseMapper.selectList(new LambdaQueryWrapper<DrugBase>()
                .orderByAsc(DrugBase::getId)
                .last("LIMIT " + DRUG_BASE_SCAN_LIMIT));
        if (drugs == null || drugs.isEmpty()) {
            return List.of();
        }

        // 同一件药在库里可能是多行（通用名相同、商品名不同，如「感冒灵颗粒」有 999感冒灵 与 三九感冒灵），
        // 按通用名归并成一件药并集合两边的商品名，免得同一件药在反问里出现两遍
        Map<String, List<String>> tradeNamesByGeneric = new LinkedHashMap<>();
        for (DrugBase drug : drugs) {
            if (drug == null) {
                continue;
            }
            String generic = trimmed(drug.getGenericName());
            String trade = trimmed(drug.getTradeName());
            // 通用名缺失时退到商品名当显示名：那一行仍然是能匹配上的（firstTrusted 也比商品名）
            String display = generic.isEmpty() ? trade : generic;
            if (display.isEmpty()) {
                continue;
            }
            tradeNamesByGeneric.computeIfAbsent(display, key -> new ArrayList<>()).add(trade);
        }

        List<DrugNameSuggester.DrugIdentity> identities = new ArrayList<>();
        tradeNamesByGeneric.forEach((display, tradeNames) -> identities.add(
                DrugNameSuggester.DrugIdentity.of(display, tradeNames.toArray(new String[0]))));
        return identities;
    }

    /**
     * 药箱的显示名，供「改用法」纠错用：每个候选<b>只登记显示名</b>（与
     * {@link #todayPlanIdentities} 同理，与 {@link #medicineBoxIdentities} 刻意不同）。
     * <p>
     * 改用法时工具是拿 {@code matchBoxItems} 认是哪一盒的，判据
     * {@code trusted(drugName, item.getDrugName())} 比的就是<b>药箱显示名</b>这一个名字。
     * 于是老人说同一件药的通用名时工具照样配不上（显示给他的可能是俗名），
     * 而纠错正好能把它换成显示名。若把通用名也登记成身份，结果就是「不反问 + 配不上」：
     * 他得到一句「药箱里没找到「阿司匹林肠溶片」」，而这药明明就摆在他的药箱里。
     */
    private List<DrugNameSuggester.DrugIdentity> boxDisplayIdentities(Long userId) {
        List<DrugNameSuggester.DrugIdentity> identities = new ArrayList<>();
        for (MedicineBoxResponse item : activeBoxItems(userId)) {
            String display = displayName(item);
            if (!display.isEmpty()) {
                identities.add(DrugNameSuggester.DrugIdentity.of(display));
            }
        }
        return identities;
    }

    /**
     * 药箱药品：登记<b>全部三个名字</b>（显示名 + 通用名 + 商品名 + 俗名）。
     * <p>
     * 为什么这里可以放宽到「命中哪个名字都算对」：建提醒只是把药名<b>记下来</b>，
     * 不像 mark_dose_* 那样要拿它去配对某条记录。只要老人说的是这件药的某个官方名，
     * 记下来就是准确的，没有「记对了却配不上」的风险。
     * <p>
     * 不这么做就会出现这种结果（drug_base id=11 的真实数据）：
     * 药箱显示名是俗名「拜耳阿司匹林」，老人说的是通用名「阿司匹林肠溶片」，
     * 两者字符集相似度 4/9 = 0.44 刚好越过 0.3 阈值 → 反问他「您说的是不是拜耳阿司匹林？」。
     * 而他说的本来就是一个标准名，工具侧按通用名匹配也本来就能命中。
     * <p>
     * 三个名字都在 {@link MedicineBoxResponse} 里，不需要额外查库。
     */
    private List<DrugNameSuggester.DrugIdentity> medicineBoxIdentities(Long userId) {
        List<DrugNameSuggester.DrugIdentity> identities = new ArrayList<>();
        for (MedicineBoxResponse item : activeBoxItems(userId)) {
            String display = displayName(item);
            if (display.isEmpty()) {
                continue;
            }
            identities.add(DrugNameSuggester.DrugIdentity.of(display,
                    item.getGenericName(), item.getTradeName(), item.getCommonName()));
        }
        return identities;
    }

    /**
     * 今日未服计划里的药，当纠错候选。
     * <p>
     * <b>登记「这一件药的全部名字」，而且必须是工具配对时用的那一份</b>——这是本方法的全部要点。
     * 2026-09-22 少爷实测：「我晚上的三九感冒灵已经吃了」被反问
     * 「您说的是不是「感冒灵颗粒」？」，而屏幕上（用药日历）显示的是「三九感冒灵」——
     * 他被要求确认一个自己看不见的名字。根因是这里只登记了 {@code planDrugName}（通用名优先），
     * 于是「三九感冒灵」既没命中身份、又和各名字的相似度都不到阈值，就被当成了听岔。
     * <p>
     * <b>为什么登记全是安全的</b>（旧注释担心「登记全了会既不反问、又配不上」，实测不成立）：
     * 销账那两个工具配对时用的是 {@code drugNamesOf(plan)}（= 俗名/通用名/商品名三个），
     * 判据同样是「一个包含另一个」。所以凡这里登记的名字，工具一定配得上；
     * 反过来，登记的名字只要有一个工具配不上，就会出现「说对了、不反问，然后静默失配」——
     * <b>候选词表必须等于工具匹配的词表</b>，多一个少一个都是错。
     * <p>
     * {@code displayName} 取<b>屏幕上那个主名</b>（{@link DrugDisplayName#ofDrug}：俗名优先），
     * 因为它是唯一会被念出来做反问的名字（「您说的是不是「三九感冒灵」？」）。
     */
    private List<DrugNameSuggester.DrugIdentity> todayPlanIdentities(Long userId) {
        List<MedicationPlan> plans = planService.list(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getPlanDate, LocalDate.now(BUSINESS_ZONE))
                .ne(MedicationPlan::getStatus, MedicationPlan.Status.TAKEN.getCode()));
        if (plans == null || plans.isEmpty()) {
            return List.of();
        }
        List<DrugNameSuggester.DrugIdentity> identities = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (MedicationPlan plan : plans) {
            String screenName = planScreenName(plan);
            if (screenName.isBlank() || !seen.add(screenName)) {
                continue;
            }
            identities.add(DrugNameSuggester.DrugIdentity.of(screenName, planAllNames(plan)));
        }
        return identities;
    }

    /** 屏幕上（用药日历）这一行显示的主名：俗名优先，与 {@code DrugDisplayName.ofDrug} 同一口径 */
    private String planScreenName(MedicationPlan plan) {
        DrugBase drug = drugOfPlan(plan);
        if (drug == null) {
            return "";
        }
        String name = DrugDisplayName.ofDrug(drug.getCommonName(), drug.getGenericName(),
                drug.getTradeName());
        return DrugDisplayName.isUnknown(name) ? "" : name;
    }

    /** 这一件药的全部名字，顺序与销账工具配对时用的那份一致（见 {@code AiToolServiceImpl#drugNamesOf}） */
    private String[] planAllNames(MedicationPlan plan) {
        DrugBase drug = drugOfPlan(plan);
        if (drug == null) {
            return new String[0];
        }
        return new String[]{drug.getGenericName(), drug.getTradeName(), drug.getCommonName()};
    }

    private DrugBase drugOfPlan(MedicationPlan plan) {
        if (plan == null || plan.getDrugId() == null) {
            return null;
        }
        return drugBaseMapper.selectById(plan.getDrugId());
    }

    // ── 把纠正写回参数 ──────────────────────────────────────────────────────

    /**
     * 产出纠正后的参数。
     * <p>
     * {@code create_reminder} 要多做一步：它的正文（{@code content}）才是提醒真正念出来的那句话
     * （见 {@code ElderReminderServiceImpl.push}：body = "该" + content + "了。"）。
     * 只改 {@code drugName} 的话，到点播报给老人的还是那个错名，纠正等于没做。
     * <p>
     * 改正文时只换药名那一截，动词原样留着（「吃阿斯匹林」→「吃阿司匹林」），
     * 这样念出来仍是老人自己的说法。
     */
    private Map<String, Object> applyCorrection(String toolName, Map<String, Object> arguments,
                                                String heard, String candidate) {
        Map<String, Object> corrected = new LinkedHashMap<>(arguments);
        corrected.put("drugName", candidate);

        if (!"create_reminder".equals(toolName)) {
            return corrected;
        }
        String content = text(arguments, "content");
        if (content.isBlank()) {
            return corrected;
        }

        String drugNameArgument = text(arguments, "drugName");
        if (!drugNameArgument.isBlank()) {
            // 药名是单独给的：正文里出现的那处同名片段一起换掉。
            // 规则层填的 drugName 一定是 content 的子串（见 RuleIntentResolver.putDrugName），
            // 所以这里替得上；替不上说明参数来自模型且与正文对不齐，那就只改 drugName 本身。
            corrected.put("content", content.replace(drugNameArgument, candidate));
            return corrected;
        }
        // 药名是从正文里认出来的（规则层没认出来、或模型没填 drugName）：切掉开头的动词，换成「动词 + 候选」
        int prefixLength = DrugNameSuggester.leadingVerbLength(content);
        corrected.put("content", content.substring(0, prefixLength) + candidate);
        return corrected;
    }

    private String text(Map<String, Object> arguments, String key) {
        Object value = arguments.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** 药箱里「在用的」条目；查不到返回空表，让调用方只管判空 */
    private List<MedicineBoxResponse> activeBoxItems(Long userId) {
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        return box == null ? List.of() : box;
    }

    /**
     * 药箱条目的显示名。
     * <p>
     * 占位名「未知药品」要滤掉：那是药品库里查不到这药时留下的名字（见
     * {@code AiToolServiceImpl.resolveDrugForBox}），它<b>不是真药名</b>，
     * 拿它当候选反问会问出「您说的是不是「未知药品」？」。
     */
    private String displayName(MedicineBoxResponse item) {
        if (item == null) {
            return "";
        }
        String display = trimmed(item.getDrugName());
        return UNKNOWN_DRUG_LABEL.equals(display) ? "" : display;
    }

    private static String trimmed(String raw) {
        return raw == null ? "" : raw.trim();
    }
}
