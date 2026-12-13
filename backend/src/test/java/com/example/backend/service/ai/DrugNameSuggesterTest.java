package com.example.backend.service.ai;

import com.example.backend.common.util.DrugNameNormalizer;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 药名纠错建议器单测。
 * <p>
 * 这个类的输出直接决定「要不要多问老人一句」，所以两侧都要钉死：
 * <ul>
 *   <li><b>该问的必须问</b>：真错字（阿斯匹林/阿司匹林）漏掉，老人就会被记上一份不存在的药；</li>
 *   <li><b>不该问的绝不能问</b>：名字本来对得上、或差得十万八千里（降压药 / 苯磺酸氨氯地平片）
 *       还去反问，就是打扰——老人每天要听几十句播报，多一句废话的代价比看起来大。</li>
 * </ul>
 * 阈值是 0.3，所以下面每一条「该问/不该问」的用例同时也在钉住阈值的行为边界。
 */
class DrugNameSuggesterTest {

    private final DrugNameNormalizer normalizer = new DrugNameNormalizer();
    private final DrugNameSuggester suggester = new DrugNameSuggester(normalizer);

    private static final List<String> BOX = List.of("阿司匹林", "苯磺酸氨氯地平片");

    // ── 该问的 ──────────────────────────────────────────────────────────────

    @Test
    void 错别字_阿斯匹林_应当建议阿司匹林() {
        assertEquals(Optional.of("阿司匹林"), suggester.suggest("阿斯匹林", BOX));
    }

    @Test
    void 听岔的简称_氨氯地瓶_应当建议全名() {
        assertEquals(Optional.of("苯磺酸氨氯地平片"), suggester.suggest("氨氯地瓶", BOX));
    }

    @Test
    void 简称被全名包含_算对得上_不反问() {
        // 「氨氯地平」是「苯磺酸氨氯地平片」的一部分，工具的匹配就是这个方向
        // （name.contains(drugName)），本来就能配上。这里再反问一句纯属打扰。
        assertTrue(suggester.suggest("氨氯地平", BOX).isEmpty(),
                "老人说简称是正常说法，不该被当成听岔");
        assertTrue(suggester.suggest("阿斯", List.of("阿司匹林")).isEmpty());
    }

    @Test
    void 口语片段里带动词_吃阿斯匹林_也要认出来() {
        // 「吃」会把字符集 Jaccard 的分母撑大（0.60 → 0.50），
        // 所以比对前必须削掉动词前缀，否则高相似度的错字会被压到门槛以下
        assertEquals(Optional.of("阿司匹林"), suggester.suggest("吃阿斯匹林", BOX));
        assertEquals(Optional.of("阿司匹林"), suggester.suggest("服用阿斯匹林", BOX));
    }

    @Test
    void 带动词后仍要能区分两个不同的药_不因为削前缀就误判() {
        // 「吃阿莫西林」削掉「吃」后是「阿莫西林」，与「阿司匹林」相似度 0.33，
        // 这是真的像、真的该问——这两种药名字混了会吃错
        assertEquals(Optional.of("阿司匹林"), suggester.suggest("吃阿莫西林", BOX));
    }

    @Test
    void 建议回来的必须是药品原名_不是归一化后的名字() {
        // 念给老人听的得是 App 里显示的那个名字，他才能点头
        assertEquals(Optional.of("苯磺酸氨氯地平片"),
                suggester.suggest("氨氯地萍", List.of("苯磺酸氨氯地平片")));
    }

    @Test
    void 别名表生效_说商品名对得上通用名时不反问() {
        // 拜新同 归一化后就是 硝苯地平控释片，本来就是对得上的，不该问
        assertTrue(suggester.suggest("拜新同", List.of("硝苯地平控释片")).isEmpty());
    }

    // ── 不该问的 ────────────────────────────────────────────────────────────

    @Test
    void 名字完全一样_不反问() {
        assertTrue(suggester.suggest("阿司匹林", BOX).isEmpty());
    }

    @Test
    void 一方包含另一方_算对得上_不反问() {
        // 「阿司匹林」对「阿司匹林肠溶片」：同一盒药，问一句是打扰
        assertTrue(suggester.suggest("阿司匹林", List.of("阿司匹林肠溶片")).isEmpty());
        // 反向也要成立
        assertTrue(suggester.suggest("阿司匹林肠溶片", List.of("阿司匹林")).isEmpty());
    }

    @Test
    void 口语片段里已经含正确药名_不反问() {
        assertTrue(suggester.suggest("吃阿司匹林", BOX).isEmpty());
    }

    @Test
    void 差得太远_不反问() {
        // 「降压药」是最常见的口语统称，它和具体药名的字符几乎不重叠。
        // 这里要是问了，每天早上「提醒我吃降压药」都会莫名反问一句
        assertTrue(suggester.suggest("降压药", BOX).isEmpty());
        assertTrue(suggester.suggest("吃药", BOX).isEmpty());
        assertTrue(suggester.suggest("量血压", BOX).isEmpty());
        assertTrue(suggester.suggest("关煤气", BOX).isEmpty());
        assertTrue(suggester.suggest("买米", BOX).isEmpty());
    }

    @Test
    void 单个字_信息量太低_不拿去比对() {
        // 「吃药」归一化会把尾巴的「药」当冗余后缀剥掉，只剩一个「吃」在比，只会撞巧合
        assertTrue(suggester.suggest("吃药", BOX).isEmpty());
    }

    // ── 空值 ────────────────────────────────────────────────────────────────

    @Test
    void 空输入与空候选集_都安全返回空() {
        assertTrue(suggester.suggest(null, BOX).isEmpty());
        assertTrue(suggester.suggest("", BOX).isEmpty());
        assertTrue(suggester.suggest("   ", BOX).isEmpty());
        assertTrue(suggester.suggest("阿司匹林", null).isEmpty());
        assertTrue(suggester.suggest("阿司匹林", List.of()).isEmpty());
        // 候选集里混进空名/空串（药箱未关联药品时会这样）不能让整次判定崩掉
        assertTrue(suggester.suggest("阿司匹林", Arrays.asList("", "   ", null)).isEmpty());
    }

    // ── 动词前缀切分 ────────────────────────────────────────────────────────

    @Test
    void 动词前缀切分_用于把药名那截换掉而保留动词() {
        assertEquals(0, DrugNameSuggester.leadingVerbLength("阿斯匹林"));
        assertEquals(1, DrugNameSuggester.leadingVerbLength("吃阿斯匹林"));
        assertEquals(2, DrugNameSuggester.leadingVerbLength("服用阿斯匹林"));
        assertEquals(0, DrugNameSuggester.leadingVerbLength(null));
        assertEquals(0, DrugNameSuggester.leadingVerbLength(""));
        // 最多削两个字：再往后就不是动词了
        assertEquals(0, DrugNameSuggester.leadingVerbLength("复诊"));
    }

    // ── 阈值本身 ────────────────────────────────────────────────────────────

    /**
     * 阈值 0.3 是从这几个实测值推出来的，不是拍脑袋定的。
     * <p>
     * 这些数字一旦变了（比如换了相似度算法），「该问的不问 / 不该问的乱问」就会同时出现，
     * 所以把它钉在这里，改算法的人必须重新过一遍阈值。
     */
    @Test
    void 阈值0点3的依据_四个实测相似度() {
        assertEquals(0.00, similarity("降压药", "苯磺酸氨氯地平片"), 0.005,
                "口语统称和具体药名几乎不重叠，落在门槛外");
        assertEquals(0.33, similarity("阿司匹林", "阿莫西林"), 0.005,
                "两个真药名混了会吃错，落在门槛内");
        assertEquals(0.50, similarity("氨氯地平", "苯磺酸氨氯地平片"), 0.005,
                "简称对全名的相似度（本身够高，但因为一方包含另一方，实际不反问）");
        assertEquals(0.60, similarity("阿斯匹林", "阿司匹林"), 0.005,
                "错别字，落在门槛内");
        // 这一条是 T6-9 的来历：drug_base id=11 的通用名 vs 药箱显示名（俗名）。
        // 它们本来就是同一件药，却因为字符集重叠 4/9 刚好过门槛而被反问，
        // 所以「要不要问」不能只看相似度，必须先看是不是同一件药
        assertEquals(0.44, similarity("阿司匹林肠溶片", "拜耳阿司匹林"), 0.005,
                "同一件药的通用名与俗名，相似度刚好越过门槛——这就是当初误反问的那一格");

        assertEquals(0.3, DrugNameSuggester.SUGGEST_THRESHOLD, 1e-9);
    }

    // ── 药品身份：说了同一件药的另一个名字，不算听岔 ──────────────────────────

    @Test
    void 命中同一件药的任一名字_都不反问() {
        // 真实数据（drug_base id=11）：通用名 阿司匹林肠溶片 / 商品名 拜阿司匹灵 / 俗名 拜耳阿司匹林
        List<DrugNameSuggester.DrugIdentity> identities = List.of(
                DrugNameSuggester.DrugIdentity.of("拜耳阿司匹林", "阿司匹林肠溶片", "拜阿司匹灵"));

        assertTrue(suggester.suggestByIdentity("拜耳阿司匹林", identities).isEmpty());
        assertTrue(suggester.suggestByIdentity("阿司匹林肠溶片", identities).isEmpty(),
                "说通用名是老人的正常说法，而且工具侧按通用名匹配本来就能命中");
        assertTrue(suggester.suggestByIdentity("拜阿司匹灵", identities).isEmpty(),
                "商品名同属这件药");
    }

    @Test
    void 身份不命中时_相似度照旧起作用() {
        List<DrugNameSuggester.DrugIdentity> identities = List.of(
                DrugNameSuggester.DrugIdentity.of("拜耳阿司匹林", "阿司匹林肠溶片", "拜阿司匹灵"));

        // 真错字不在任何官方名里，仍然必须问出来 —— 放宽的只是「同一件药的另一个名字」
        assertEquals(Optional.of("拜耳阿司匹林"),
                suggester.suggestByIdentity("阿斯匹林", identities));
    }

    @Test
    void 身份只有一个名字时_与字符串版判定一致() {
        List<DrugNameSuggester.DrugIdentity> identities =
                List.of(DrugNameSuggester.DrugIdentity.of("阿司匹林"));

        assertEquals(suggester.suggest("阿斯匹林", BOX),
                suggester.suggestByIdentity("阿斯匹林", identities));
        assertTrue(suggester.suggestByIdentity("阿司匹林", identities).isEmpty());
    }

    @Test
    void 显示名自动进身份名单_不会自己匹配不上自己() {
        DrugNameSuggester.DrugIdentity identity =
                DrugNameSuggester.DrugIdentity.of("拜耳阿司匹林", "  ", null, "阿司匹林肠溶片");

        assertEquals("拜耳阿司匹林", identity.displayName());
        assertEquals(List.of("拜耳阿司匹林", "阿司匹林肠溶片"), identity.allNames(),
                "显示名必须自己也进名单，空名字要剔掉——否则会出现「显示名匹配不上自己」这种自相矛盾");
    }

    @Test
    void 身份集为空或全是空名字_安全返回空() {
        assertTrue(suggester.suggestByIdentity("阿斯匹林", null).isEmpty());
        assertTrue(suggester.suggestByIdentity("阿斯匹林", List.of()).isEmpty());
        assertTrue(suggester.suggestByIdentity("阿斯匹林",
                Arrays.asList(DrugNameSuggester.DrugIdentity.of("", "   "), null)).isEmpty());
    }

    // ── 老人嘴里那截名字挂着的废字 ──────────────────────────────────────────

    /**
     * 「阿司匹林<b>我</b>吃完了」——规则层是「取动词前面那一截」当药名，会把「我」一起截进来。
     * <p>
     * 实测（t14-1）撞到的就是它：药箱里那盒叫「拜耳阿司匹林」，
     * 「阿司匹林我」与它两头互不包含 → 判成「药箱里没这盒」→ 老人吃完的药销不掉账。
     */
    @Test
    void 药名后面挂着我字_要削掉() {
        assertEquals("阿司匹林", DrugNameSuggester.spokenDrugName("阿司匹林我"));
    }

    @Test
    void 药名前面挂着我和把字_要削掉() {
        assertEquals("阿司匹林片", DrugNameSuggester.spokenDrugName("我把阿司匹林片"));
    }

    @Test
    void 名字本来就干净_原样返回() {
        assertEquals("拜耳阿司匹林", DrugNameSuggester.spokenDrugName("拜耳阿司匹林"));
        assertEquals("999感冒灵", DrugNameSuggester.spokenDrugName("999感冒灵"));
    }

    @Test
    void 药字不能削_那是名字的一部分() {
        // 把「降压药」削成「降压」，老人药箱里的「苯磺酸氨氯地平片」就再也对不上了
        assertEquals("降压药", DrugNameSuggester.spokenDrugName("降压药的"));
        assertEquals("降压药", DrugNameSuggester.spokenDrugName("我降压药"));
    }

    @Test
    void 削完不足两个字_宁可原样退回_也不要拿空名字去匹配() {
        // 空名字在 contains 判据里会被当成「哪一盒都算对上」——那是误伤，比匹配不上严重得多
        assertEquals("我", DrugNameSuggester.spokenDrugName("我"));
        assertEquals("", DrugNameSuggester.spokenDrugName(""));
        assertEquals("", DrugNameSuggester.spokenDrugName("   "));
        assertNull(DrugNameSuggester.spokenDrugName(null));
    }

    // ── 整句反查：名字压根没被抽出来时，从话里把它认出来（#38） ──────────────

    /** 两条真实数据：id=1 通用名「感冒灵颗粒」/ 商品名「999感冒灵」；id=80 通用名「红花油」 */
    private static final List<DrugNameSuggester.DrugIdentity> LIB = List.of(
            DrugNameSuggester.DrugIdentity.of("感冒灵颗粒", "999感冒灵"),
            DrugNameSuggester.DrugIdentity.of("红花油"));

    @Test
    void 长句里没被抽出来的名字_整句反查要认得出来() {
        // 这两句正是实测里被反问「这药叫什么名字？」的那两句
        // （规则层 DRUG_NAME_HINT 只认片/胶囊/颗粒/口服液/丸，这两个名字都没有后缀）
        //
        // 断言为什么是「999感冒灵」而不是库的通用名「感冒灵颗粒」（2026-09-21）：
        // 这个值随后要念给老人听（追问「「X」一次吃多少？」）。念库的通用名，
        // 就成了「他说 999感冒灵、系统念 感冒灵颗粒、屏幕上写 三九感冒灵」——
        // 同一件药三个名字，他不知道系统在说哪一盒。念回他自己的话，他一定认得。
        // 而「原文」同样是库里的商品名 ⇒ 工具照样配得上，配对能力没被牺牲。
        assertEquals(Optional.of("999感冒灵"),
                suggester.mentionedName("帮我把999感冒灵加入药箱", LIB, 3));
        assertEquals(Optional.of("红花油"),
                suggester.mentionedName("帮我把红花油加入药箱", LIB, 3));
    }

    @Test
    void 整句反查_命中多个时取最长的那个() {
        // 长句里同时含短的与长的库名时，要念更具体的那一个
        List<DrugNameSuggester.DrugIdentity> lib = List.of(
                DrugNameSuggester.DrugIdentity.of("感冒灵"),
                DrugNameSuggester.DrugIdentity.of("感冒灵颗粒", "999感冒灵"));
        assertEquals(Optional.of("999感冒灵"),
                suggester.mentionedName("帮我把999感冒灵加入药箱", lib, 2),
                "命中的原文既是库里最长的那个名字，也是老人自己说的那几个字");
    }

    @Test
    void 整句反查_门槛之下不认短名字() {
        List<DrugNameSuggester.DrugIdentity> lib =
                List.of(DrugNameSuggester.DrugIdentity.of("感冒灵"));
        assertTrue(suggester.mentionedName("我要买点感冒灵备着", lib, 4).isEmpty(),
                "两三个字的名字在整句里太容易撞上，门槛之下就不该认");
        assertEquals(Optional.of("感冒灵"), suggester.mentionedName("我要买点感冒灵备着", lib, 3),
                "门槛放到 3 就认得出来——这就是 minLength 存在的意义");
    }

    @Test
    void 整句反查_ASR在数字与汉字间插了空格也要认() {
        assertEquals(Optional.of("999感冒灵"),
                suggester.mentionedName("帮我把 999 感冒灵 加入药箱", LIB, 3),
                "ASR 插的空格要在返回前剥掉，否则念回去是一串带空格的怪名字");
    }

    @Test
    void 整句反查_话里没有库名时返回空() {
        assertTrue(suggester.mentionedName("帮我把这个加入药箱", LIB, 3).isEmpty());
        assertTrue(suggester.mentionedName("", LIB, 3).isEmpty());
        assertTrue(suggester.mentionedName(null, LIB, 3).isEmpty());
        assertTrue(suggester.mentionedName("帮我把阿莫西林加入药箱", LIB, 3).isEmpty(),
                "库外的新药不该被硬认成别的药——宁可回头问一句");
    }

    // ── 第二趟：整名都落空时，试「库名的前缀」（2026-09-24 少爷指出的同族偏差） ──

    @Test
    void 整句反查_老人只说核心名_用库名前缀兜住() {
        // 库里存的是带剂型的全名，而老人说药名时少说剂型是常态：
        // 「帮我把阿司匹林加入药箱」对不上库名「阿司匹林肠溶片」，
        // 第一趟落空 → 系统回头问「这药叫什么名字？」，而他刚说完
        List<DrugNameSuggester.DrugIdentity> lib = List.of(
                DrugNameSuggester.DrugIdentity.of("阿司匹林肠溶片", "拜阿司匹灵"));
        assertEquals(Optional.of("阿司匹林"),
                suggester.mentionedName("帮我把阿司匹林加入药箱", lib, 3),
                "前缀命中的是他自己说的那几个字，工具侧按双向包含照样认这件药");
    }

    @Test
    void 整句反查_整名能命中就不走前缀() {
        // 前缀只在整名一个字都没命中时才跑：先跑前缀会把「999感冒灵」截成「感冒灵」
        assertEquals(Optional.of("999感冒灵"),
                suggester.mentionedName("帮我把999感冒灵加入药箱", LIB, 3));
    }

    @Test
    void 整句反查_纯数字前缀不算命中() {
        // 库里「999感冒灵」的前缀「999」只有三位数字，
        // 落在「我买了 999 片」这种句子上就是一次误命中，所以前缀里必须有一个汉字
        List<DrugNameSuggester.DrugIdentity> lib =
                List.of(DrugNameSuggester.DrugIdentity.of("999感冒灵"));
        assertTrue(suggester.mentionedName("我买了999片药", lib, 3).isEmpty());
    }

    @Test
    void 整句反查_前缀一样守长度门槛() {
        List<DrugNameSuggester.DrugIdentity> lib =
                List.of(DrugNameSuggester.DrugIdentity.of("布洛芬缓释胶囊"));
        assertEquals(Optional.of("布洛芬"), suggester.mentionedName("我吃布洛芬", lib, 3));
        assertTrue(suggester.mentionedName("我吃布洛芬", lib, 4).isEmpty(),
                "门槛 4 时「布洛芬」三个字不够，宁可回头问一句");
    }

    // ── 一句话认多味药（少爷 2026-09-26，任务 98）─────────────────────────────
    //
    //  这一份的返回值会一路当成"他要办哪几味"用：多一味 = 白问三轮，少一味 = 他点的那盒药
    //  被静默漏掉。所以下面每条钉的都是"几味、哪几味、按什么顺序"。

    @Test
    void 一句话说三味药_按他说的先后认出来() {
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(
                DrugNameSuggester.DrugIdentity.of("阿司匹林"),
                DrugNameSuggester.DrugIdentity.of("氨氯地平片"),
                DrugNameSuggester.DrugIdentity.of("二甲双胍"));
        assertEquals(List.of("阿司匹林", "氨氯地平片", "二甲双胍"),
                suggester.mentionedNames("把阿司匹林、氨氯地平片、二甲双胍都加上", 药箱, 3),
                "顺序要跟着他嘴里说的先后走，他才对得上自己数的那一遍");
    }

    @Test
    void 少说剂型也算_前缀能兜住好几味() {
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(
                DrugNameSuggester.DrugIdentity.of("阿司匹林肠溶片"),
                DrugNameSuggester.DrugIdentity.of("氨氯地平片"));
        assertEquals(List.of("阿司匹林", "氨氯地平"),
                suggester.mentionedNames("阿司匹林和氨氯地平都排上", 药箱, 3),
                "多味场景下「整名命中」和「要前缀兜底」常常同句出现，只跑一趟必然漏一味");
    }

    @Test
    void 同一味说两遍_只算一味() {
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(DrugNameSuggester.DrugIdentity.of("阿司匹林"));
        assertEquals(List.of("阿司匹林"),
                suggester.mentionedNames("阿司匹林，就是那个阿司匹林", 药箱, 3),
                "说两遍要是算成两味，系统会照两味问三轮，还多排一份");
    }

    @Test
    void 重叠命中只算一味() {
        // 「阿司匹林肠溶片」与另一件药的名字「阿司匹林」命中同一段文字：那是一处说法，不是两味药
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(
                DrugNameSuggester.DrugIdentity.of("阿司匹林肠溶片"),
                DrugNameSuggester.DrugIdentity.of("阿司匹林"));
        assertEquals(List.of("阿司匹林肠溶片"),
                suggester.mentionedNames("阿司匹林肠溶片", 药箱, 3));
    }

    @Test
    void 一句里没提药_一味都不认() {
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(DrugNameSuggester.DrugIdentity.of("阿司匹林"));
        assertTrue(suggester.mentionedNames("我今天心情不好", 药箱, 3).isEmpty());
    }

    @Test
    void 整批这一路_纯数字前缀一样不算命中() {
        List<DrugNameSuggester.DrugIdentity> 药箱 = List.of(DrugNameSuggester.DrugIdentity.of("999感冒灵"));
        assertTrue(suggester.mentionedNames("我买了999片药", 药箱, 3).isEmpty(),
                "前缀「999」里一个汉字都没有，落在「我买了999片」上就是一次误命中");
        assertEquals(List.of("999感冒灵"), suggester.mentionedNames("999感冒灵我吃了", 药箱, 3));
    }

    private double similarity(String a, String b) {
        return normalizer.calculateSimilarity(normalizer.normalize(a), normalizer.normalize(b));
    }
}
