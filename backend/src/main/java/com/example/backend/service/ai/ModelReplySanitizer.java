package com.example.backend.service.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「念给老人的那句话」的兜底清洗：剥掉模型的思考块，并认出「它是在自言自语、不是在跟老人说话」。
 * <p>
 * <b>为什么需要它（少爷 2026-09-21 实测提出）</b>：模型有时把<b>思考过程</b>当成回复直接给到老人，
 * 老人听到的是「用户说他的药还剩多少，我需要先查一下药箱，然后……」这种话。
 * 这类文本有两个来源，都拦不住：
 * <ol>
 *   <li>带 tool_calls 的那一轮里模型顺手写的"打算怎么做"——它<b>不是给老人看的</b>，
 *       协议上只是过程稿，但代码里好几处把那一轮的 content 当成了最终答复；</li>
 *   <li>推理型模型把思维链写在正文里（{@code  thinking…<｜end▁of▁thinking｜>} 或「思考过程：」）。</li>
 * </ol>
 * <p>
 * <b>为什么清洗点放在出口（这里）而不是某一家模型上：</b>换模型、加通道都不该重新踩一遍这个坑。
 * 只要"要念给老人听的文本"都从这里过一道，谁来当模型都一样。
 * <p>
 * <b>两条判据的分工：</b>
 * <ul>
 *   <li>{@link #clean(String)} / {@link #spokenText(String)} —— <b>剥</b>：把带标记的思考块、markdown、
 *       HTML 摘掉，并逐句丢掉"不是给老人听的那几句"（见 {@link #dropInternalNotes}），剩下的照用。
 *       这类还能救回来（正文往往跟在思考块后面、或者在过程稿的下一句）。</li>
 *   <li>{@link #looksLikeNarration(String)} —— <b>判</b>：整段都是自言自语、没有一句是对老人说的。
 *       这类救不回来（要念的那句根本不存在），只能整段换成别的话（工具自己的回话或兜底句）。</li>
 * </ul>
 */
public final class ModelReplySanitizer {

    private static final Logger log = LoggerFactory.getLogger(ModelReplySanitizer.class);
    /**
     * 成对的思考标记块，连同里面的内容一起删。
     * <p>
     * 用 {@code (?s)} 让 {@code .} 跨行：思维链是多行的，不跨行只能删掉开头那一个标签。
     */
    private static final Pattern THINK_BLOCK = Pattern.compile(
            "(?s)<\\s*(think|thinking|reasoning|analysis|scratchpad)\\s*>.*?<\\s*/\\s*\\1\\s*>"
                    + "|【\\s*(思考|分析|推理)\\s*】.*?(?=\\n\\n|$)");

    /**
     * 不带闭合标签的思考开头（模型偶尔只写开头）：「思考过程：」「分析：」「我的推理：」。
     * 删到这一行结束——后面的正文通常是另一段。
     */
    private static final Pattern THINK_PREFIX_LINE = Pattern.compile(
            "(?m)^\\s*(思考过程|思维链|我的思考|我的分析|分析|推理|reasoning)\\s*[:：].*$");

    /** 代码块与行内代码：老人不需要听代码 */
    private static final Pattern CODE_FENCE = Pattern.compile("(?s)```.*?```|`[^`]*`");

    /** HTML 标签（工具回话里偶尔带 <br> 之类） */
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");

    /** markdown 的强调与标题符号 */
    private static final Pattern MD_MARKS = Pattern.compile("[*_~#]+");

    /** 列表符号：念出来只会多一个"横杠" */
    private static final Pattern LIST_MARK = Pattern.compile("(?m)^\\s*[-•+>]+\\s*");

    // ── 判「整段是自言自语」的三个证据 ────────────────────────────────────────

    /**
     * 证据一：<b>用第三人称指代老人</b>。
     * <p>
     * 这是最硬的一条：跟老人说话时用的是「您」，只有在内部推理里才会把服务对象说成
     * 「用户」「老人」「他」。所以它出现的下一秒基本就能确定这不是给他听的话。
     * <p>
     * <b>为什么刻意不收「老人家」：</b>那是个<b>称呼语</b>——「老人家，您今天吃药了吗」
     * 是对着他说的话，不是背着他说话。收进来会把最暖的那种回话误判成独白。
     * 而真正在说他坏话的写法（「老人家说他……」）本来就含「老人说」，漏不掉。
     */
    private static final Pattern THIRD_PERSON = Pattern.compile(
            "用户|该用户|老人说|老人问|老人的|他说|她说|对方");

    /**
     * 证据二：<b>第一人称 + 系统动作</b>——在描述"我打算怎么查、怎么调用"，而不是在回答。
     * <p>
     * 为什么必须是"第一人称"而不能只认动词：{@code 应该先洗手} 这种是<b>给老人的叮嘱</b>，
     * 只认「需要先/应该先」会把正常建议也判成独白。真正分得开的是"这句话的主语是谁"——
     * 「我去查药箱」是它在对自己说话，「您先洗手」是在跟人说话。
     * <p>
     * 它下面还压着一道 {@code 不含「您」} 的闸（见 {@link #looksLikeNarration}）：
     * 光说「我需要先吃饭」还不够可疑，配上"通篇没有一处对老人说您"才作数。
     */
    private static final Pattern META_VERB = Pattern.compile(
            "(我|俺)(先|要|得|打算|准备|需要|来)?(先|去)?(查|查询|确认|调用|读取|获取|核对|判断|看一下|看看|找找)"
                    + "|让我(先|看|查|确认|问|试)|我需要|那么我|接下来(我|要)");

    /**
     * 证据三：<b>步骤连词成串</b>——「首先…其次…最后…」。
     * <p>
     * 单独一个「然后」不算（老人自己也这么说）：必须出现<b>两个不同</b>的步骤词才算独白。
     * 它同样要过"不含您"那道闸：给老人的分步叮嘱（「首先您……然后……」）是正常的回答。
     */
    private static final Pattern STEP_WORDS = Pattern.compile("首先|其次|然后|最后|第一步|第二步|第三步|接下来");

    /**
     * 证据四（2026-09-21 加）：<b>「我正在把这句话归个类」的过程稿</b>。
     * <p>
     * 实测念出去的一句：「<b>这是问药能不能一起吃，属于知识问题，不该调工具。</b>
     * 阿司匹林和阿莫西林能不能一起吃，得看您的情况，我帮您问问药师。」
     * 前半句是模型的<b>内部判断</b>（它在决定这句话走问答还是走工具），对老人毫无意义；
     * 而它上面两条旧判据<b>一条都不沾</b>——没有第三人称，也没有「我查/我调用」这种第一人称动作词，
     * 于是原样进了喇叭。这正是少爷 #91 要治的那件事，只是话形比预想的多一种。
     * <p>
     * <b>它与「含『您』就不算独白」那道闸怎么配合：逐句处理</b>（见 {@link #dropInternalNotes}）。
     * 同一段里常常前半句是过程稿、后半句真的在跟他说话（那句里一定有「您」）——
     * 整段判成独白会把后半句一起丢掉，而他的问题就白问了；逐句只丢过程稿那一句。
     * <p>
     * 判据刻意收窄，只认「元语言」的说法：药本身属于哪一类（「这个药属于青霉素类」）是
     * <b>正常回答</b>，不在其中——那句里也不含「知识/问题/指令/意图/工具」这几个词。
     */
    private static final Pattern SELF_CLASSIFY = Pattern.compile(
            // 「属于知识问题」「这属于问知识」
            "属于[^，。；！？]{0,8}(知识|问题|指令|意图|工具|范畴)"
                    // 「调工具」「调用函数」「走接口」
                    + "|(调|用|走)(用)?(工具|函数|接口)"
                    // 「不该调工具」「不用走工具」
                    + "|(不该|不要|不需要|不能|先别)(调|用|走)"
                    // 「这是问…」「那是提问」
                    + "|(这|那|这里|这个|那个)(是|就是|属于)(个)?(问|提问|知识)"
                    // 「归类」「判断意图」
                    + "|(归类|分类|判断意图|识别意图|意图判断|判定意图)"
                    // 「不是让我办事」（2026-09-26 真机原句：「**不是让我办事，**鸡蛋能不能吃，得看您…」）
                    // 这是它<b>在决定这句话归哪一类</b>时说的一句自言自语，老人听着只会发懵：
                    // 他没问"这是不是让你办事"，他问的是鸡蛋能不能吃。
                    // 主语（这/那/他/用户…）与"在/并"这些语气词都可选，因为模型写法不固定。
                    + "|(?:(?:这|那|他|她|它|用户|老人|这句话|这句)?(?:并|也|其实|根本)?"
                    + "(?:不(?:是|算)|并非|并没(?:有)?))(?:在)?(?:让|要|叫|使)我(?:办|做|干)(?:事|活|什么|啥)");

    /** 句子边界：句号感叹号问号分号换行（保留标点本身，切完再原样拼回去） */
    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[。！？!?；;\\n])");

    /** 子句边界：逗号顿号（同样保留标点，所以切完直接拼就是原句） */
    private static final Pattern CLAUSE_BREAK = Pattern.compile("(?<=[，,、])");

    /**
     * 老人听不懂时的那句兜底。
     * <p>
     * 措辞刻意含糊：「我一时说不好，您再问我一遍」——不装懂、也不编一句可能错的答案。
     * 对老人来说「再问一遍」比「收到一句答非所问的话」便宜得多。
     */
    public static final String UNSPEAKABLE_FALLBACK = "这个我一时说不好，您再问我一遍好吗";

    private ModelReplySanitizer() {
    }

    /**
     * 剥掉思考块与排版符号，留下可以念的正文。
     *
     * @return 清洗后的文本；原文本身为空时返回空串（不编内容）
     */
    public static String clean(String raw) {
        return collapse(stripMarkup(raw));
    }

    /**
     * 剥掉思考块、代码、标签与排版符号（**不**压空白——逐句丢过程稿要靠换行分句，
     * 压完就分不出来了，见 {@link #dropInternalNotes}）。
     */
    private static String stripMarkup(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw;
        text = THINK_BLOCK.matcher(text).replaceAll("");
        text = THINK_PREFIX_LINE.matcher(text).replaceAll("");
        text = CODE_FENCE.matcher(text).replaceAll("");
        text = HTML_TAG.matcher(text).replaceAll("");
        text = LIST_MARK.matcher(text).replaceAll("");
        text = MD_MARKS.matcher(text).replaceAll("");
        return text;
    }

    /**
     * 换行与多余空白压成单空格：TTS 会把换行读成停顿，但模型爱用换行排版。
     */
    private static String collapse(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /**
     * 「最终要念出去的那一句」——<b>这里是唯一的那条管线</b>：剥排版 → 逐句丢过程稿 → 压空白 → 判独白。
     * <p>
     * 为什么把这几步收成一个私有方法：{@link #speakable(String)} 与 {@link #forSpeech(String, String)}
     * 本来各拼一遍，只要有一处漏掉中间某步，老人就会又听到一次「用户说……我需要……」。
     * 判独白那一步刻意放在<b>丢完过程稿之后</b>：一段话里前半句是过程稿、后半句是给老人讲的话时，
     * 丢掉前半句之后剩下的那句就该照念，而不是因为整段"看着像自言自语"被一起换掉。
     *
     * @return 可以念的正文；没有可念的（空 / 判成独白）返回空串
     */
    private static String spokenText(String raw) {
        String stripped = stripMarkup(raw);
        if (stripped.isEmpty()) {
            return "";
        }
        String spoken = collapse(dropInternalNotes(stripped));
        return looksLikeNarration(spoken) ? "" : spoken;
    }

    /**
     * 逐句、逐子句丢掉「不是给老人听的那几句」——目前只认一种：自我分类式的过程稿
     * （「这是问…属于知识问题，不该调工具。」）。
     * <p>
     * <b>为什么是逐句 + 逐子句，而不是整段判独白：</b>模型爱把过程稿和真正的回答写在<u>同一段</u>里，
     * 前半句是它的判断、后半句是给老人讲的话（那句里一定有「您」）。整段扔掉的代价是
     * 把有用的那半句一起扔了 —— 老人问的事就白问了；只丢过程稿，剩下照念。
     * <p>
     * <b>为什么还要下到子句：</b>实测第二次念出去的是
     * 「阿司匹林和阿莫西林能不能一起吃，<b>这属于用药问题</b>，我帮您问问专门的药师。」——
     * 过程稿夹在中间，和给老人的话同属一句，句级判据因为这句里有「您」就放过了它。
     * 按逗号切开之后，那一截自己既不含「您」、又是元语言，正好该丢。
     * <p>
     * <b>为什么还要一道「这一截里没有『您』」的闸：</b>与 {@link #looksLikeNarration} 同一条理由——
     * 含有「您」就是在对老人说话，哪怕句式看着像自言自语的叮嘱（「首先您先把药分好，
     * 然后每天固定时间吃」）。这条闸保住了正常的叮嘱。
     * <p>
     * 刻意<b>不</b>并进 {@link #clean(String)}：那条路是「剥排版」，谁调它都只想去掉符号；
     * 「这句话该不该念」是 {@link #spokenText} 这条管线的事。两条路分开，判据才不会互相污染
     * （并进去会顺带改掉 {@link #looksLikeNarration} 对同一段话的结论）。
     */
    private static String dropInternalNotes(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        StringBuilder kept = new StringBuilder();
        for (String sentence : SENTENCE_BREAK.split(text)) {
            kept.append(dropInternalClauses(sentence));
        }
        // 子句被整段挑掉时可能留下一根光秃秃的逗号（「…一起吃，」），削掉它
        return kept.toString().replaceAll("[，,、]+\\s*$", "");
    }

    /**
     * 一句之内逐个子句看：是过程稿的那一截丢掉，剩下的照原样拼回去。
     * <p>
     * 切分用「零宽的后顾」保留标点本身（{@code (?<=[，,、])}），
     * 所以拼回去就是原句，不必再操心标点该补哪一个。
     */
    private static String dropInternalClauses(String sentence) {
        if (sentence == null || sentence.isBlank()) {
            return sentence == null ? "" : sentence;
        }
        StringBuilder kept = new StringBuilder();
        for (String clause : CLAUSE_BREAK.split(sentence)) {
            if (isInternalNote(clause)) {
                // 丢掉的那一截<b>留痕</b>（2026-09-21 加）：本类能认出来的话形全写在
                // SELF_CLASSIFY 那张词表里，而模型的说法是长不完的 —— 要加新话形，
                // 只能靠真实语料，而此前丢掉就丢掉了，事后想复盘只能去翻模型的原始返回。
                // 少爷实测那句「老人这句话信息不完整…我先问清楚，不猜」就是这么捞出来的：
                // 当时判据一条都不沾（见 SELF_CLASSIFY 的注释），只能从日志里看现场。
                log.info("回话里丢掉一截过程稿，不会念给老人 - {}", clause.trim());
            } else {
                kept.append(clause);
            }
        }
        return kept.toString();
    }

    /** 这一截是不是模型的内部判断：像过程稿，且整截没有一处是对老人说的（不含「您」） */
    private static boolean isInternalNote(String piece) {
        if (piece == null || piece.isBlank()) {
            return false;
        }
        String trimmed = piece.trim();
        return !trimmed.contains("您") && SELF_CLASSIFY.matcher(trimmed).find();
    }

    /**
     * 这一整段是不是"模型在自言自语"（不是在对老人说话）。
     * <p>
     * 三个证据（见上面的常量）：① 第三人称指代老人 ② 元叙述动词 ③ 步骤连词成串。
     * <p>
     * <b>为什么会用"宁可判错"的方向：</b>判成自言的后果只是换一句兜底话（老人再问一遍），
     * 判错的后果是把「用户说……我需要……」原样念给老人听——前者损失一句话，后者损失信任。
     */
    public static boolean looksLikeNarration(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String cleaned = clean(text);

        // ① 第三人称指代（单独就够：跟老人说话时不会把他叫成「用户」「老人」）
        if (THIRD_PERSON.matcher(cleaned).find()) {
            return true;
        }
        // 底下两条共用的一道闸：句子里出现过「您」= 这是在对老人说，不是在自言自语。
        // 没有它，正常叮嘱（「您先洗手，然后吃药」）会被判成独白。
        boolean talksToElder = cleaned.contains("您");

        // ② 元叙述动词 + 通篇没对老人说过「您」
        if (!talksToElder && META_VERB.matcher(cleaned).find()) {
            return true;
        }
        // ③ 两个以上不同的步骤连词（同样要求"没说您"）
        if (talksToElder) {
            return false;
        }
        Matcher steps = STEP_WORDS.matcher(cleaned);
        int hits = 0;
        int lastEnd = -1;
        StringBuilder seen = new StringBuilder();
        while (steps.find()) {
            String word = steps.group();
            if (seen.indexOf(word) < 0) {
                seen.append(word);
                hits++;
            }
            lastEnd = steps.end();
        }
        return hits >= 2 && lastEnd > 0;
    }

    /**
     * 这段文本能不能直接念给老人听：非空、且不像自言自语。
     * <p>
     * 调用方拿到 false 时的动作是"换一句"（工具自己的回话 / {@link #UNSPEAKABLE_FALLBACK}），
     * 而不是硬念。
     */
    public static boolean speakable(String raw) {
        return !spokenText(raw).isEmpty();
    }

    /**
     * 「要念给老人听的那一句」的完整入口：能念就念清洗后的，不能念就换 {@code fallback}。
     * <p>
     * 把两步收成一个方法，是为了让调用点<b>只写一行</b>——各出口各拼一遍
     * 「先 clean 再判再兜底」的话，迟早有一处漏掉中间那步，
     * 而漏掉的表现就是老人又听到一次「用户说……我需要……」。
     *
     * @param fallback 念不出来时改念的那句（办事类用「已经帮您办好了」，
     *                 提问类用 {@link #UNSPEAKABLE_FALLBACK}）
     */
    public static String forSpeech(String raw, String fallback) {
        String spoken = spokenText(raw);
        return spoken.isEmpty() ? fallback : spoken;
    }

    /**
     * <b>只摘思考块，其余一个字都不动</b>——给「用眼睛看」的通道用（聊天窗口、RAG 卡片）。
     * <p>
     * <b>为什么不能在这里也用 {@link #clean}：</b>那条通道的正文是靠 markdown 排版的
     * （列表、加粗、分段，急救话术还要念【紧急提醒】），{@link #clean} 会把排版符号和换行一起抹掉，
     * 屏幕上的回答会糊成一整段；而「整段判成自言自语就换掉」在文字通道上更不合适——
     * 他看得见上下文，一句自己琢磨的话至少还读得懂，换成「我一时说不好」反而什么都没答。
     * <p>
     * 所以文字通道只做最保守的一件事：把<b>确定不是给他看的</b>那一块（带标记的思考块）摘掉。
     * 它还有个额外好处——整段就是思考块时返回空串，调用方原有的"空 = 走兜底"分支会自动接手。
     */
    public static String stripThinking(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = THINK_BLOCK.matcher(raw).replaceAll("");
        text = THINK_PREFIX_LINE.matcher(text).replaceAll("");
        return text.trim();
    }
}
