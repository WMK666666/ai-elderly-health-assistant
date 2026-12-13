package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「念给老人的那句话」清洗器的单元测试（少爷 2026-09-21 提出：模型有时把思考过程当回复给老人）。
 * <p>
 * 这套测试盯两个方向，第二个方向更重要：
 * <ol>
 *   <li><b>要拦住的</b>——思考块、内部独白（「用户说……我需要先查……」）不能漏到老人耳朵里；</li>
 *   <li><b>不能误伤的</b>——正常回话里也会有「我看看」「然后」「老人家」这些字眼，
 *       判错的代价是把一句本来答得好好的话换成「我一时说不好」。所以下面专门有一组"不该拦"的用例，
 *       它们是护栏：为了让拦截率好看而放宽判据时，先看这组会不会挂。</li>
 * </ol>
 */
class ModelReplySanitizerTest {

    // ── 要拦住的 ──────────────────────────────────────────────────────────────

    @Test
    void 思考_带think标记的整块被剥掉_正文留下() {
        String raw = "<think>用户说要加药，我得先看看药箱里有没有这个药。</think>"
                + "好嘞，我这就帮您记到药箱里。";
        assertEquals("好嘞，我这就帮您记到药箱里。", ModelReplySanitizer.clean(raw));
    }

    @Test
    void 思考_中文思考标记的整块被剥掉() {
        String raw = "【思考】老人说的药名像是听岔了，先比对一下库里的名字。\n\n"
                + "您说的是不是阿司匹林？";
        assertTrue(ModelReplySanitizer.clean(raw).startsWith("您说的是不是"));
    }

    @Test
    void 思考_只有开头没有闭合标签的那一行被剥掉() {
        String raw = "分析：这句是在问知识，不用调工具。\n这个药一天吃两次。";
        assertFalse(ModelReplySanitizer.clean(raw).contains("分析"));
        assertTrue(ModelReplySanitizer.clean(raw).contains("一天吃两次"));
    }

    @Test
    void 独白_用第三人称指代老人_判成自言自语() {
        assertTrue(ModelReplySanitizer.looksLikeNarration("用户说他的药还剩多少，我看看。")); 
    }

    @Test
    void 独白_第一人称查系统_且通篇没对老人说您_判成自言自语() {
        assertTrue(ModelReplySanitizer.looksLikeNarration("我需要先查一下药箱里有没有这盒药。")); 
    }

    @Test
    void 独白_步骤连词成串_且通篇没对老人说您_判成自言自语() {
        assertTrue(ModelReplySanitizer.looksLikeNarration(
                "首先确认这是不是加药指令，然后调工具写库，最后回一句话。"));
    }

    @Test
    void 独白_第三人称与您同时出现_仍然算独白() {
        // ① 号证据没有"没说您"那道闸：它是最硬的一条，跟"顺嘴带了句您"不冲突
        assertTrue(ModelReplySanitizer.looksLikeNarration(
                "用户说要加药，我需要先看看您药箱里有没有。"));
    }

    @Test
    void 要念_判成独白时换兜底话术() {
        assertEquals(ModelReplySanitizer.UNSPEAKABLE_FALLBACK,
                ModelReplySanitizer.forSpeech("用户说要加药，我需要先调用工具。",
                        ModelReplySanitizer.UNSPEAKABLE_FALLBACK));
    }

    @Test
    void 要念_空内容时换兜底话术() {
        assertEquals("已经帮您办好了",
                ModelReplySanitizer.forSpeech("  ", "已经帮您办好了"));
    }

    // ── 不能误伤的（护栏） ────────────────────────────────────────────────────

    @Test
    void 不拦_正常回话原样念出来() {
        assertEquals("阿司匹林一天吃两次，饭后吃。",
                ModelReplySanitizer.forSpeech("阿司匹林一天吃两次，饭后吃。", "兜底"));
    }

    @Test
    void 不拦_称呼老人家是对着他说的话_不是独白() {
        // 「老人家」是个称呼语。把它当第三人称收进来，会把最暖的那种回话判成独白
        assertFalse(ModelReplySanitizer.looksLikeNarration("老人家，您今天的药吃了吗？"));
    }

    @Test
    void 不拦_单人份的我看看_带您_不算独白() {
        assertFalse(ModelReplySanitizer.looksLikeNarration("我看看您药箱里还剩几片。"));
    }

    @Test
    void 不拦_给老人的分步叮嘱_带您_不算独白() {
        assertFalse(ModelReplySanitizer.looksLikeNarration("首先您把药倒出来，然后温水送服。"));
    }

    @Test
    void 不拦_单独一个然后_不算步骤成串() {
        // 老人自己也说「然后」：必须两个不同的步骤词才算独白
        assertFalse(ModelReplySanitizer.looksLikeNarration("您先吃药，然后歇一会儿。"));
    }

    @Test
    void 不拦_应该先洗手是叮嘱不是系统动作() {
        // 「应该先」曾经被当成元叙述动词，会把正常建议判成独白
        assertFalse(ModelReplySanitizer.looksLikeNarration("应该先洗手，再拿药。"));
    }

    @Test
    void 不拦_空文本不算独白() {
        assertFalse(ModelReplySanitizer.looksLikeNarration(""));
        assertFalse(ModelReplySanitizer.looksLikeNarration(null));
    }

    // ── 自我分类式过程稿（#91 还没做干净的那一处，2026-09-21 实测念了出去） ──────
    //
    // 实测原话：「这是问药能不能一起吃，属于知识问题，不该调工具。 阿司匹林和阿莫西林
    // 能不能一起吃，得看您的情况，我帮您问问药师。」前半句是模型的内部判断，
    // 而它两条旧判据都不沾（没有第三人称、没有「我查/我调用」）—— 于是原样进了喇叭。
    // 处理方式是**逐句**丢：同一段里后半句是真在跟老人说话的（那句里有「您」），不能一起丢。

    @Test
    void 过程稿_自我分类那一句不念_后面的正经回答照念() {
        String raw = "这是问药能不能一起吃，属于知识问题，不该调工具。"
                + "阿司匹林和阿莫西林能不能一起吃，得看您的情况，我帮您问问药师。";

        String spoken = ModelReplySanitizer.forSpeech(raw, "兜底");

        assertFalse(spoken.contains("属于"), "过程稿不该念出去： " + spoken);
        assertFalse(spoken.contains("调工具"), "过程稿不该念出去： " + spoken);
        assertTrue(spoken.contains("我帮您问问药师"), "后面那句是真回答，必须留着： " + spoken);
    }

    @Test
    void 过程稿_整段都是过程稿时换兜底话术() {
        assertEquals(ModelReplySanitizer.UNSPEAKABLE_FALLBACK,
                ModelReplySanitizer.forSpeech("这属于知识问题，不该调工具。",
                        ModelReplySanitizer.UNSPEAKABLE_FALLBACK));
    }

    @Test
    void 过程稿_夹在同一句里的分类子句_只丢那一截() {
        // 第二次实测念出去的话形：过程稿夹在中间，和给老人的话同属一句，
        // 句级判据因为这句里有「您」就放过了它 —— 所以要下到子句
        String raw = "阿司匹林和阿莫西林能不能一起吃，这属于用药问题，我帮您问问专门的药师。";

        assertEquals("阿司匹林和阿莫西林能不能一起吃，我帮您问问专门的药师。",
                ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    @Test
    void 过程稿_换行分句也能认出来() {
        String spoken = ModelReplySanitizer.forSpeech(
                "这句属于知识问题，不该调工具。\n阿司匹林要饭后吃，您记住了。", "兜底");
        assertEquals("阿司匹林要饭后吃，您记住了。", spoken);
    }

    @Test
    void 不拦_药属于哪一类是正常回答_不是过程稿() {
        // 「属于」这两个字本身不是罪：说药属于哪一类是在回答老人
        String raw = "这个药属于青霉素类，吃了可能会过敏。";
        assertEquals(raw, ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    @Test
    void 不拦_带您的叮嘱即使像步骤稿_也照念() {
        String raw = "首先您把药倒出来，然后温水送服。";
        assertEquals(raw, ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    // ── 「不是让我办事」这类开头的自我判断（2026-09-26 真机捞回来的） ──────────

    @Test
    void 开头的不是让我办事_被当成过程稿丢掉() {
        // 真机原句：「不是让我办事， 鸡蛋能不能吃，得看您有没有别的毛病，我让懂医的给您细说。」
        // 前半句是它在给自己归类，老人没问这个；后半句才是答他的话，要保住
        String raw = "不是让我办事， 鸡蛋能不能吃，得看您有没有别的毛病，我让懂医的给您细说。";
        assertEquals("鸡蛋能不能吃，得看您有没有别的毛病，我让懂医的给您细说。",
                ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    @Test
    void 带主语的这不是在让我干活_同样丢掉() {
        String raw = "这不是在让我干活，您这个我得去问问药师。";
        assertEquals("您这个我得去问问药师。", ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    @Test
    void 不拦_对老人说他不用干活是正常叮嘱() {
        // 同样是"不…干活"，但带「您」= 在对他说话，不能当成过程稿丢掉
        String raw = "您今天不用干活，好好歇着。";
        assertEquals(raw, ModelReplySanitizer.forSpeech(raw, "兜底"));
    }

    // ── 看的那条通道（聊天窗口） ──────────────────────────────────────────────

    @Test
    void 摘思考_保留markdown排版不抹平() {
        String raw = "**注意**\n- 饭后吃\n- 别喝酒";
        assertEquals(raw, ModelReplySanitizer.stripThinking(raw));
    }

    @Test
    void 摘思考_整段都是思考时返回空_交给上游走离线应答() {
        assertEquals("", ModelReplySanitizer.stripThinking(""));
        // 整段只有思考内容 → 摘完什么都不剩。上游原来的"空 = 走离线应答"分支会自动接手
        assertEquals("", ModelReplySanitizer.stripThinking(
                "<think>用户问的是能不能一起吃，这不是让我办事。</think>"));
    }
}
