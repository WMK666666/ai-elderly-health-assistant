package com.example.backend.service.ai;

import com.example.backend.common.util.DrugNameNormalizer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 药名纠错：老人说的药名对不上任何已知药品时，找出一个「像但不完全像」的候选，
 * 供上层反问「您说的是不是 XX？」。
 * <p>
 * <b>为什么需要它</b>：语音链路上药名是最容易听错的字段——「氨氯地平」听成「氨氯地瓶」、
 * 「阿司匹林」听成「阿斯匹林」。老人自己往往不知道说错了，直接照错名记录下去，
 * 既会让「我吃过了」对不上计划，也会让提醒里出现一个不存在的药名。
 * <p>
 * <b>为什么只做「建议」而绝不替老人改</b>：相似度再高也只是猜测。真正的判断权交给老人，
 * 他听到候选后点头才用，摇头就不用。这一点和 {@code RuleIntentResolver} 的
 * 「宁可不匹配，不可匹配错」是同一条原则。
 * <p>
 * 归一化复用 {@link DrugNameNormalizer}，所以它内置的变异规则表（拜新同→硝苯地平控释片、
 * 芬必得→布洛芬缓释胶囊等）自动生效。
 * <p>
 * ⚠️ 别把「别名」理解成数据库的 {@code drug_aliases} 表——那张表目前<b>没有任何代码读它</b>
 * （只在建表脚本和种子数据里存在）。真正参与比对的是 {@link DrugNameNormalizer} 里那张
 * 硬编码的 {@code NAME_VARIATIONS} 表。两者内容有交集但不一致，改别名时以代码里那张为准。
 * <p>
 * <b>「先看药品身份，再看字符串像不像」</b>：药品库里同一件药有通用名/商品名/俗名三个名字
 * （见 {@link DrugIdentity}），把「说了另一个名字」误判成「听岔了」会白问一句。
 * 所以判定分成两步：命中这件药的<b>任一</b>名字就不问；都不命中时才算相似度、才反问。
 */
@Component
public class DrugNameSuggester {

    /**
     * 相似度门槛。取值依据（用 {@link DrugNameNormalizer#calculateSimilarity} 实测）：
     * <pre>
     * 降压药   vs 苯磺酸氨氯地平片 → 0.00   ← 太远，不问（这是最高频的口语统称，问了反而打扰）
     * 阿莫西林 vs 阿司匹林         → 0.33   ← 略像，问（这两个真混了会吃错药）
     * 氨氯地瓶 vs 苯磺酸氨氯地平片 → 0.33   ← 听岔的字，问
     * 阿斯匹林 vs 阿司匹林         → 0.60   ← 错别字，问
     * </pre>
     * 定在 0.3 是「宁可多问一句，不要漏掉真错字」——反问只是多一句话，
     * 而记错药名会让后续的用药记录整体错位。
     * <p>
     * 注意相似度不是唯一判据：<b>一方包含另一方时直接算对上</b>（见 {@link #suggest}），
     * 所以「氨氯地平」对「苯磺酸氨氯地平片」虽然相似度有 0.5，也不会反问——
     * 说简称是老人的正常说法，而且工具自己的匹配就是按包含来的，本来就能命中。
     */
    public static final double SUGGEST_THRESHOLD = 0.3;

    /**
     * 药名前面常带的动词/介词（「吃阿斯匹林」「服用阿斯匹林」「拿阿斯匹林」）。
     * <p>
     * 之所以要单独列出来：相似度用的是字符集 Jaccard，<b>分母是两边的并集</b>。
     * 「吃阿莫西林」比「阿莫西林」多一个「吃」，交集没变、并集变大，
     * 相似度就从 0.33 掉到 0.29 —— 刚好掉到门槛以下，一个真错字就漏问了。
     * 所以比对时要把这个前缀削掉。
     */
    public static final String LEADING_VERBS = "吃服用喝拿买取倒端喂贴含喷滴涂抹擦量测打";

    /** 最多削几个前缀字：「服用阿斯匹林」要削掉「服用」两个 */
    private static final int MAX_LEADING_VERBS = 2;

    /**
     * 老人说药名时挂在名字<b>前面</b>的废字：「<b>我</b>阿司匹林吃完了」「<b>把</b>降压药停了」。
     * <p>
     * 「我」必须剥：规则层抽名是「取动词前面那一截」，于是「阿司匹林我吃完了」会被抽成
     * 「阿司匹林我」—— 而药箱里这盒叫「拜耳阿司匹林」，两头谁也不包含谁，匹配直接落空，
     * 系统回一句「药箱里没找到」。老人把药吃完了却销不掉账，那盒药会永远杵在他药箱里。
     * 实测（t14-1）就这么撞上的：同一次对话里「氨氯地平我吃完了」侥幸过了
     * （药箱里就叫「氨氯地平」，被包含关系救回来），「阿司匹林我吃完了」当场失败。
     */
    private static final Pattern SPOKEN_PREFIX_NOISE = Pattern.compile(
            "^(?:我|俺|咱|把|将|给|这个|那个|这|那|就|已经|也|还|都|又|再)+");

    /**
     * 挂在药名<b>后面</b>的废字：「阿司匹林<b>我</b>吃完了」「降压药<b>的</b>吃完了」。
     * <p>
     * 刻意<b>不剥「药」</b>：「降压药」「感冒药」的「药」是名字的一部分，剥了就对不上药箱。
     * 同理不剥剂型字（片/胶囊/颗粒…）。这里只剥人称、助词、语气词这些任何药名都不会有的字。
     */
    private static final Pattern SPOKEN_SUFFIX_NOISE = Pattern.compile(
            "(?:我|俺|咱|的|了|呀|啊|呢|吧|嘛|已经)+$");

    /**
     * 把老人嘴里那截名字削成可比对的名字：去掉前后挂着的「我 / 把 / 的 / 了」这类废字。
     * <p>
     * <b>为什么单独开一个方法而不是改各处的正则</b>：抽名的地方不止一处（吃完/停药/扔过期药/
     * 已服药/提醒正文），模型自己也可能把「阿司匹林我」当药名填进参数。若只在某一处改，
     * 剩下的入口照样带着废字——而这几处的后果是同一个：认不出药 → 该销的账销不掉。
     * 所以剥字只有这一份，各入口（含工具层比对前）统一调它。
     * <p>
     * <b>认不准就退回原样</b>：削完不足 2 个字说明削过头了（比如整句就是「我」），
     * 这时用原串——宁可带着废字匹配不上（那只是多问一句），也不要拿一个空名字去匹配
     * （空串会被 {@code contains} 判成「全都匹配」，那会误伤药箱里随便哪一盒）。
     *
     * @param spoken 从话里截出来的药名片段，允许带着前后的口语废字
     * @return 削干净的名字；削完太短或本来就没得削时返回原串（trim 后）
     */
    public static String spokenDrugName(String spoken) {
        if (spoken == null) {
            return null;
        }
        String raw = spoken.trim();
        if (raw.isEmpty()) {
            return raw;
        }
        // 先削前缀（「我把阿司匹林」），再削后缀（「阿司匹林我」）。
        // 两侧都削完才判断长度：只削一侧时「我把」会剩空串，那不是「削过头」，是不该判长度
        String noPrefix = SPOKEN_PREFIX_NOISE.matcher(raw).replaceFirst("");
        String stripped = SPOKEN_SUFFIX_NOISE.matcher(noPrefix).replaceFirst("").trim();
        if (stripped.length() < 2) {
            return raw;
        }
        return stripped;
    }

    /**
     * 药品特征词。
     * <p>
     * 「这句话是不是在说药」全库只靠这一份：规则层用它把「我吃过了」与「我吃过饭了」分开、
     * 从提醒正文里认药名；工具层用它判断一条提醒是否与吃药有关（决定「我吃过了」能不能销掉它）。
     * 之所以不各写一份：这种词表一旦有两份，加了剂型却只改一处，行为就会在两个入口上分叉。
     */
    public static final Pattern DRUG_WORD = Pattern.compile(
            "(药|片|胶囊|颗粒|丸|口服液|滴剂|喷剂)");

    private final DrugNameNormalizer normalizer;

    public DrugNameSuggester(DrugNameNormalizer normalizer) {
        this.normalizer = normalizer;
    }

    /**
     * 一件药的全部名字，以及其中要念给老人的那一个。
     * <p>
     * <b>为什么需要它</b>：药品库里同一件药有三个名字（{@code generic_name} 通用名、
     * {@code trade_name} 商品名、{@code common_name} 俗名），而药箱显示给老人的是俗名。
     * 于是「老人说的是标准通用名」这件事在候选里「查无此名」，只能落到相似度上：
     * <pre>
     * 阿司匹林肠溶片（老人说的，通用名） vs 拜耳阿司匹林（药箱显示名）
     *   → 字符集交集 {阿,司,匹,林}=4，并集 9 → 0.44 ≥ 0.30 → 反问「您说的是不是拜耳阿司匹林？」
     * </pre>
     * 那不是听岔，那是同一件药的另一个名字。所以判断「要不要问」时必须先看
     * <b>是不是同一件药</b>（命中任一名字即算命中），而不是只看字符串像不像。
     *
     * @param displayName 建议时念出来的名字（老人认得的那个，通常是 App 里给他看的）
     * @param allNames    这件药的全部名字；命中其中任何一个都说明「说的就是它」
     */
    public record DrugIdentity(String displayName, List<String> allNames) {

        /**
         * 组装一件药，自动去重、去空、去首尾空白，并保证 {@code displayName} 一定在名单里
         * （否则会出现「显示名自己都匹配不上」这种自相矛盾）。
         */
        public static DrugIdentity of(String displayName, String... names) {
            LinkedHashSet<String> all = new LinkedHashSet<>();
            if (displayName != null && !displayName.isBlank()) {
                all.add(displayName.trim());
            }
            if (names != null) {
                for (String name : names) {
                    if (name != null && !name.isBlank()) {
                        all.add(name.trim());
                    }
                }
            }
            return new DrugIdentity(displayName == null ? "" : displayName.trim(), List.copyOf(all));
        }
    }

    /**
     * 在 {@code known} 里为 {@code spoken} 找一个候选。
     * <p>
     * 每个候选只有它自己一个名字，即「拿字符串本身当身份」。适用于<b>名字就是匹配依据</b>的场景
     * （如标记已服用时，工具就是拿这个药名去 {@code name.contains(drugName)} 配对的）。
     * 若一件药有多个名字、说哪个都算对，用 {@link #suggestByIdentity}。
     *
     * @param spoken 老人说的药名，也可以是含药名的口语片段（「吃阿斯匹林」）
     * @param known  候选全集（药箱药品名、今日计划药品名等，由调用方决定来源）
     * @return 需要反问时给出候选原名（念给老人听的应该是真名，不是归一化后的名字）；
     *         已经能对上、或差得太远时返回空——<b>这两种情况都不该反问</b>
     */
    public Optional<String> suggest(String spoken, Collection<String> known) {
        if (known == null || known.isEmpty()) {
            return Optional.empty();
        }
        List<DrugIdentity> identities = new ArrayList<>();
        for (String name : known) {
            identities.add(DrugIdentity.of(name));
        }
        return suggestByIdentity(spoken, identities);
    }

    /**
     * 同上，但候选带上「药品身份」：命中一件药的<b>任何一个名字</b>都算已经对上，不再反问。
     * <p>
     * 和 {@link #suggest} 唯一的区别就在这一步。选哪个取决于调用方那件事
     * <b>事后靠什么匹配</b>：
     * <ul>
     *   <li>只把药名<b>记下来</b>（建提醒）→ 说这件药的哪个官方名都是对的，用本方法；</li>
     *   <li>要拿药名去<b>配对</b>某条记录（标记已服/漏服）→ 必须用配对时真正会比对的那个名字，
     *       用 {@link #suggest}。把全部名字都当身份会让「说商品名」既不反问又配不上，
     *       比多问一句糟得多。</li>
     * </ul>
     * 相似度仍在「显示名」之间算，这样反问念出来的是老人认得的那个名字。
     */
    public Optional<String> suggestByIdentity(String spoken, Collection<DrugIdentity> identities) {
        if (identities == null || identities.isEmpty()) {
            return Optional.empty();
        }
        String bestDisplay = null;
        double bestScore = 0.0;
        for (String anchor : anchors(spoken)) {
            for (DrugIdentity identity : identities) {
                if (identity == null) {
                    continue;
                }
                // ① 身份优先：命中这件药的任何一个名字 → 老人说的就是它，不需要纠错。
                //    「阿司匹林肠溶片」对「拜耳阿司匹林」走的就是这条路：
                //    两者是同一个 drug_id，念回去反而是把一个标准通用名改成俗名。
                if (hitsAnyName(anchor, identity)) {
                    return Optional.empty();
                }
                // ② 再看字符串像不像：只在显示名之间比，保证反问念的是老人认得的名字
                String normalizedDisplay = normalized(identity.displayName());
                if (normalizedDisplay.isEmpty()) {
                    continue;
                }
                double score = normalizer.calculateSimilarity(anchor, normalizedDisplay);
                if (score > bestScore) {
                    bestScore = score;
                    bestDisplay = identity.displayName();
                }
            }
        }

        if (bestDisplay == null || bestScore < SUGGEST_THRESHOLD) {
            return Optional.empty();
        }
        return Optional.of(bestDisplay);
    }

    /**
     * 「这句话里直接写着哪个库名」——整句包含匹配，**不算相似度**。
     * <p>
     * 与 {@link #suggestByIdentity} 是<b>两个不同的问题</b>，别合并：那一个问
     * 「老人报的这个名字像不像库里的某个」（名字已经有了、只是可能听岔 → 纠错）；
     * 本方法问「这句话里是不是直接含着库里的某个名字」（名字压根没被抽出来 → 抽取）。
     * <p>
     * <b>为什么需要它（#38）</b>：规则层抽药名要求以剂型词收尾（{@code DRUG_NAME_HINT}
     * 只认 片/胶囊/颗粒/口服液/丸），于是「帮我把999感冒灵加入药箱」「帮我把红花油加入药箱」
     * 里的名字根本抽不出来，系统回头问老人「这药叫什么名字？」——而他刚刚说完。
     * 药品库是<b>封闭词表</b>，拿库名到整句里反查比正则切名字可靠得多
     * （{@code DrugBoxSlotParser#parseDrugName} 的注释里项目自己也是这个结论）。
     * <p>
     * <b>刻意用原文比、不做归一化</b>：归一化会做别名替换，而
     * {@code DrugNameNormalizer.NAME_VARIATIONS} 目前会把「泰诺林」替换成「酚麻美敏片林」
     * （已知遗留缺陷）。抽取这一步只需要「句子里有没有这几个字」，
     * 用原文比既不引这个 bug，也正合老人「照着药盒念」的实际情形。
     * 空白一律先去：ASR 会在数字与汉字之间插空格（「999 感冒灵」）。
     * <p>
     * <b>短名字不认</b>（{@code minLength}）：库里「感冒灵」这种两三字的名字满地都是，
     * 拿它做整句包含匹配，老人说「我要买感冒药」就误命中。短名留给规则层与追问去解决。
     * 多个库名同时被这句包含时<b>取最长的那个</b>——长的更具体（「999感冒灵」优于「感冒灵」）。
     *
     * @param sentence   老人这一整句话
     * @param identities 候选药品身份（来源由调用方决定：药品库全库 / 药箱 / 今日计划）
     * @param minLength  库名至少这么长才敢在整句里认
     * @return 这句话里**实际命中**的那段名字（已去空白）；没命中返回空。
     *         刻意<b>不</b>返回 {@code displayName}：念给老人听的应当是他自己说的那几个字，
     *         而 {@code displayName} 是库的通用名 —— 说商品名时被换成通用名，他就听不懂了。
     *         <p>
     *         ⚠️ 取值的来源有两档（2026-09-24 加的第二档）：
     *         <ul>
     *           <li><b>整名命中</b>（第一趟）→ 返回的就是库名原文，一定出自 {@code allNames}；</li>
     *           <li><b>前缀命中</b>（第二趟）→ 返回的是长库名被截出来的前缀
     *               （「阿司匹林肠溶片」→「阿司匹林」），<b>不</b>出自 {@code allNames}。
     *               仍然安全：工具认药名走的是 {@code trusted()} 的<b>双向包含</b>
     *               （{@code 阿司匹林肠溶片.contains(阿司匹林)} 成立），所以照样认得这件药；
     *               万一前缀同时命中好几件，工具那边会退回问老人，不会挑一件写进去。</li>
     *         </ul>
     */
    public Optional<String> mentionedName(String sentence, Collection<DrugIdentity> identities, int minLength) {
        if (sentence == null || identities == null || identities.isEmpty()) {
            return Optional.empty();
        }
        String text = sentence.replaceAll("\\s+", "");
        if (text.isEmpty()) {
            return Optional.empty();
        }
        String best = null;
        int bestLength = 0;
        for (DrugIdentity identity : identities) {
            if (identity == null) {
                continue;
            }
            for (String name : identity.allNames()) {
                if (name == null) {
                    continue;
                }
                String candidate = name.replaceAll("\\s+", "");
                // 只认「比已选中的更长」的命中，于是天然取最长
                if (candidate.length() < minLength || candidate.length() <= bestLength) {
                    continue;
                }
                if (text.contains(candidate)) {
                    // 返回**命中的那段原文**（老人自己说的那几个字），而不是 displayName。
                    //
                    // 为什么（2026-09-21）：这句话补齐出来的药名随后被写进 args.drugName，
                    // 一路念给老人听（追问「「X」一次吃多少？」）。从前这里返回的是库的通用名，
                    // 于是老人说「999感冒灵」、系统念「感冒灵颗粒」、药箱屏幕上又写着「三九感冒灵」
                    // —— 同一件药一句话里三个名字，他不知道系统在说哪一盒。
                    //
                    // 换成原文会不会配不上？不会，这条不变量要一起看：
                    // ① candidate 出自 identity.allNames()；
                    // ② add_medicine_box 这一路登记进 allNames 的只有通用名与商品名
                    //    （见 VoiceDrugNameResolver 类注释：那两个正是 resolveDrugForBox 会比对的名字）；
                    // ⇒ 返回的原文**一定**是工具认得的名字，配对能力与改之前完全相同。
                    // 反过来，**displayName 绝不能改成俗名**：俗名不在工具的比对名单里，
                    // 改了就成了「纠正完反而配不上」——比多一个名字糟得多。
                    best = candidate;
                    bestLength = candidate.length();
                }
            }
        }
        // 第二趟（只在第一趟一个字都没命中时跑）：试**库名的前缀**。
        //
        // 为什么要它（2026-09-24 少爷指出的同一族偏差）：老人说药名时少说剂型是常态，
        // 而库里存的是全名 ——「帮我把**阿司匹林**加入药箱」对不上「阿司匹林肠溶片」，
        // 于是第一趟落空、系统回头问「这药叫什么名字？」，而他刚说完。
        // 前缀一趟能把它截出「阿司匹林」；工具随后按**双向包含**比对（trusted），认的就是这件药。
        //
        // 为什么必须排在整名之后、且只在全落空时跑：整名命中更具体。
        // 反过来先跑前缀，「999感冒灵」会被截成「感冒灵」，而库里叫「感冒灵」的可能不止一件。
        //
        // ⚠️ 前缀里至少要有一个汉字：库里「999感冒灵」的前缀「999」只有三位数字，
        // 落在老人说的「我买了 999 片」这种句子上就是一次误命中。
        // ⚠️ 前缀长度仍按 minLength 卡（库里短名满地都是，拿两三个字去整句里找必然乱中）。
        if (best == null) {
            for (DrugIdentity identity : identities) {
                if (identity == null) {
                    continue;
                }
                for (String name : identity.allNames()) {
                    if (name == null) {
                        continue;
                    }
                    String candidate = name.replaceAll("\\s+", "");
                    for (int len = candidate.length() - 1; len >= minLength; len--) {
                        String prefix = candidate.substring(0, len);
                        if (!HAN.matcher(prefix).find()) {
                            continue;
                        }
                        if (prefix.length() > bestLength && text.contains(prefix)) {
                            best = prefix;
                            bestLength = prefix.length();
                        }
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * 「这句话提到了<b>哪几味</b>药」——一句话说好几味药的入口判据（少爷 2026-09-26，任务 98）。
     * <p>
     * <b>与 {@link #mentionedName} 的关系</b>：那个问「命中的是哪<b>一味</b>」（取最长的那个就收工），
     * 这个问「一共提到了哪<b>几味</b>」。判据同源（整名优先、前缀兜底、短名不认、前缀至少一个汉字），
     * 差别只在<b>收口方式</b>：
     * <ul>
     *   <li>同一个名字在句子里出现多次只算一次；</li>
     *   <li><b>重叠的命中只留长的、不重复计入</b>——同一段文字既命中「阿司匹林肠溶片」的整名、
     *       又命中另一件药的「阿司匹林」时，那是一处说法，不是两味药；</li>
     *   <li>结果按<b>在句子里的先后</b>排序，于是老人先说的那味先问，跟他自己数数的顺序一致。</li>
     * </ul>
     * <p>
     * <b>为什么必须去重、去重叠</b>：这个结果随后被念成「您说的是 A、B、C，这三样都要加吗？」，
     * 并决定接下来要问几轮三问。<b>多出一味 = 白问三轮；少一味 = 他点的那盒药被静默漏掉。</b>
     * <p>
     * <b>两趟都跑</b>（{@link #mentionedName} 是「整名全落空才跑前缀」）：多味场景下
     * 「阿司匹林肠溶片」与「999感冒灵」经常同句出现，前者要前缀兜底、后者整名就能命中，
     * 只跑一趟必然漏一味。
     */
    public List<String> mentionedNames(String sentence, Collection<DrugIdentity> identities, int minLength) {
        if (sentence == null || identities == null || identities.isEmpty()) {
            return List.of();
        }
        String text = sentence.replaceAll("\\s+", "");
        if (text.isEmpty()) {
            return List.of();
        }
        List<Hit> hits = new ArrayList<>();
        for (DrugIdentity identity : identities) {
            if (identity == null) {
                continue;
            }
            for (String name : identity.allNames()) {
                if (name == null) {
                    continue;
                }
                String candidate = name.replaceAll("\\s+", "");
                if (candidate.length() < minLength) {
                    continue;
                }
                if (text.contains(candidate)) {
                    hits.add(new Hit(text.indexOf(candidate), candidate));
                    continue;            // 整名已命中，这一件药不必再试前缀（整名更具体）
                }
                for (int len = candidate.length() - 1; len >= minLength; len--) {
                    String prefix = candidate.substring(0, len);
                    if (!HAN.matcher(prefix).find()) {
                        continue;
                    }
                    if (text.contains(prefix)) {
                        hits.add(new Hit(text.indexOf(prefix), prefix));
                        break;           // 一件药只收一个片段：最长的那个前缀
                    }
                }
            }
        }
        // 先按出现位置排；同一位置只留最长的那一段（重叠命中说的是同一处）
        hits.sort((a, b) -> a.start == b.start
                ? Integer.compare(b.name.length(), a.name.length())
                : Integer.compare(a.start, b.start));
        List<String> result = new ArrayList<>();
        int boundary = -1;               // 已被前面某一段占掉的文字右边界
        for (Hit hit : hits) {
            if (hit.start < boundary || result.contains(hit.name)) {
                continue;
            }
            result.add(hit.name);
            boundary = hit.start + hit.name.length();
        }
        return result;
    }

    /** 一处命中：在句子里的起始下标 + 命中的那段原文 */
    private record Hit(int start, String name) {
    }

    /** 至少一个汉字。用来挡「999感冒灵」前缀「999」那种纯数字的误命中 */
    private static final Pattern HAN = Pattern.compile("[\\u4e00-\\u9fa5]");

    /**
     * 老人的说法是否命中了这件药的某个名字。
     * <p>
     * 判据（相等 / 互为包含）刻意与工具侧配对的写法一致
     * （{@code name.contains(drugName) || drugName.contains(name)}）：
     * 只要这个方向能命中，工具自己就能配上，再问一句纯属打扰。
     * 包含方向两个都要，因为 {@code create_reminder} 的正文可能是
     * 「提醒我吃阿司匹林肠溶片」这种把药名裹在句子里的一整段。
     */
    private boolean hitsAnyName(String anchor, DrugIdentity identity) {
        for (String name : identity.allNames()) {
            String normalizedName = normalized(name);
            if (normalizedName.isEmpty()) {
                continue;
            }
            if (normalizedName.equals(anchor)
                    || normalizedName.contains(anchor)
                    || anchor.contains(normalizedName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 削掉开头的动词/介词，返回前缀长度。
     * <p>
     * 调用方拿它把「吃阿斯匹林」切成前缀 {@code "吃"} + 药名片段 {@code "阿斯匹林"}，
     * 纠正后按「前缀 + 候选」重建内容，这样提醒里念出来仍是老人自己的说法。
     * <p>
     * 返回的下标是<b>针对传入字符串</b>的，所以想拿它去切原文就必须传原文：
     * 归一化会删字符，拿归一化后的下标去切原文会切错位置。
     *
     * @param raw 要切分的字符串
     */
    public static int leadingVerbLength(String raw) {
        if (raw == null) {
            return 0;
        }
        int length = 0;
        while (length < raw.length() && length < MAX_LEADING_VERBS
                && LEADING_VERBS.indexOf(raw.charAt(length)) >= 0) {
            length++;
        }
        return length;
    }

    /**
     * 参与比对的所有形式：原文，以及削掉动词前缀后的形式。
     * <p>
     * 只留长度 ≥ 2 的片段：单个字（「吃药」归一化后只剩「吃」）信息量太低，
     * 拿它去算相似度只会撞出一堆巧合。
     */
    private List<String> anchors(String spoken) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        String raw = normalized(spoken);
        if (!raw.isEmpty()) {
            result.add(raw);
        }
        int prefixLength = leadingVerbLength(raw);
        if (prefixLength > 0) {
            String stripped = raw.substring(prefixLength).trim();
            if (stripped.length() >= 2) {
                result.add(stripped);
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * 归一化，失败/空值统一返回空串，调用方只需判 empty。
     * <p>
     * {@code normalize} 会做别名替换与冗余词剥离（「降压药」→「降压」），
     * 所以比较是在归一化后的形式之间做的，避免「X片」和「X」因为剂型后缀被判成两个药。
     */
    private String normalized(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String result = normalizer.normalize(raw);
        return result == null ? "" : result.trim();
    }
}
