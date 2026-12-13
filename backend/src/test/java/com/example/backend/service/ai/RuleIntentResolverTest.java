package com.example.backend.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规则层意图解析单元测试。
 * <p>
 * 这套测试的意义不只是"验证现在能跑"，更是**锁住「宁可不匹配、不可匹配错」这条边界**：
 * 下面「不应匹配」的那批用例，是防止以后有人为了让通过率好看而把规则放得太宽的护栏。
 * 规则层匹配错会直接做错事，落到下一层只是多一次网络调用，代价完全不对称。
 */
class RuleIntentResolverTest {

    private final RuleIntentResolver resolver = new RuleIntentResolver();

    /** 固定「现在」，保证时间推算类断言不受运行时刻影响 */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 17, 15, 53);

    private Optional<RuleIntentResolver.RuleMatch> resolve(String text) {
        return resolver.resolve(text, NOW);
    }

    // ── 相对时间提醒 ────────────────────────────────────────────────────────

    @Test
    void relativeHours_oneHour_setsDelay60AndExtractsContent() {
        RuleIntentResolver.RuleMatch m = resolve("1个小时后提醒我吃降压药").orElseThrow();
        assertEquals("create_reminder", m.getToolName());
        assertEquals(60, m.getArguments().get("delayMinutes"));
        assertEquals("吃降压药", m.getArguments().get("content"));
        assertEquals("2026-09-17 16:53", m.getArguments().get("absoluteTime"));
        // 有药名，老人端才会把这条通知渲染成「💊 用药提醒」而不是「⏰ 定时提醒」
        assertEquals("降压药", m.getArguments().get("drugName"));
        assertTrue(m.isNeedsConfirmation(), "创建提醒必须复述确认后再落库");
    }

    @Test
    void relativeMinutes_thirtyMinutes_setsDelay30() {
        RuleIntentResolver.RuleMatch m = resolve("30分钟后提醒我关火").orElseThrow();
        assertEquals(30, m.getArguments().get("delayMinutes"));
        assertEquals("关火", m.getArguments().get("content"));
        assertFalse(m.getArguments().containsKey("drugName"), "关火与吃药无关，不该给药名");
    }

    @Test
    void halfHour_colloquial_setsDelay30() {
        // 这条正是本地 Qwen 7B 稳定失败的用例，规则层必须稳稳处理
        RuleIntentResolver.RuleMatch m = resolve("半小时后提醒我喝水").orElseThrow();
        assertEquals(30, m.getArguments().get("delayMinutes"));
        assertEquals("喝水", m.getArguments().get("content"));
        assertFalse(m.getArguments().containsKey("drugName"),
                "「喝水」不是吃药，填了药名会让老人端把这条提醒显示成用药提醒");
    }

    @Test
    void chineseNumeral_twoHours_setsDelay120() {
        RuleIntentResolver.RuleMatch m = resolve("两个小时后叫我吃药").orElseThrow();
        assertEquals(120, m.getArguments().get("delayMinutes"));
        assertEquals("吃药", m.getArguments().get("content"));
        assertFalse(m.getArguments().containsKey("drugName"),
                "「药」是统称不是药名：没有具体药名时宁可让标题朴素一点");
    }

    @Test
    void chineseNumeral_threeHours_setsDelay180() {
        RuleIntentResolver.RuleMatch m = resolve("三小时后提醒我吃药").orElseThrow();
        assertEquals(180, m.getArguments().get("delayMinutes"));
    }

    @Test
    void verbBeforeTime_stillExtractsContentWithoutTimeTail() {
        // 「提醒我半个小时后吃药」——时间在动词之后，内容里不应残留时间
        RuleIntentResolver.RuleMatch m = resolve("提醒我半个小时后吃药").orElseThrow();
        assertEquals(30, m.getArguments().get("delayMinutes"));
        assertEquals("吃药", m.getArguments().get("content"));
    }

    @Test
    void fullWidthDigits_areNormalized() {
        // ASR 可能输出全角数字，必须归一化后才能匹配
        RuleIntentResolver.RuleMatch m = resolve("１个小时后提醒我吃药").orElseThrow();
        assertEquals(60, m.getArguments().get("delayMinutes"));
    }

    // ── 绝对时间提醒 ────────────────────────────────────────────────────────

    @Test
    void absoluteClock_tomorrowMorning_rollsDateForward() {
        RuleIntentResolver.RuleMatch m = resolve("明天早上8点提醒我吃药").orElseThrow();
        assertEquals("2026-09-18 08:00", m.getArguments().get("absoluteTime"));
        assertEquals("吃药", m.getArguments().get("content"));
    }

    @Test
    void absoluteClock_afternoonOmega_isConvertedTo24Hour() {
        // 「下午三点」→15:00；但此刻已 15:53，时间已过 → 规则层不猜，交给模型
        assertTrue(resolve("下午三点提醒我吃药").isEmpty(),
                "钟点已过时不应自作主张，交给下一层");
    }

    @Test
    void absoluteClock_afternoonTomorrow_isAccepted() {
        RuleIntentResolver.RuleMatch m = resolve("明天下午三点提醒我吃药").orElseThrow();
        assertEquals("2026-09-18 15:00", m.getArguments().get("absoluteTime"));
    }

    @Test
    void absoluteClock_withoutPeriodAndEarlyHour_isAmbiguous_returnsEmpty() {
        // 「三点」没说上午下午，可能指凌晨三点也可能指下午三点 —— 不猜
        assertTrue(resolve("三点提醒我吃药").isEmpty());
    }

    // ── 冒号写的钟点（2026-09-20 实测：不认 → 落到模型 → 模型编成「1月1日」）──────

    @Test
    void absoluteClock_colonNotation_isRecognized() {
        // 老人说「20:30」和说「晚上八点半」是一回事，规则层必须都接得住。
        // 接不住的代价是整句落到模型层去填 absoluteTime，而模型不知道今天几号
        RuleIntentResolver.RuleMatch m = resolve("提醒我20:30吃药").orElseThrow();
        assertEquals("2026-09-17 20:30", m.getArguments().get("absoluteTime"));
        assertEquals("吃药", m.getArguments().get("content"));
    }

    @Test
    void absoluteClock_fullWidthColon_isRecognized() {
        // 全角冒号在 normalize 那一步转成半角，规则层看到的与上面那句是同一句
        RuleIntentResolver.RuleMatch m = resolve("提醒我20：30吃药").orElseThrow();
        assertEquals("2026-09-17 20:30", m.getArguments().get("absoluteTime"));
        assertEquals("吃药", m.getArguments().get("content"));
    }

    @Test
    void absoluteClock_colonNotation_timeTailIsNotLeftInContent() {
        // 「20:30的时候吃药」：时间词剥掉后「的时候」是它的尾巴，
        // 留着到点会念成「该的时候吃药了」
        RuleIntentResolver.RuleMatch m = resolve("提醒我20:30的时候吃药").orElseThrow();
        assertEquals("2026-09-17 20:30", m.getArguments().get("absoluteTime"));
        assertEquals("吃药", m.getArguments().get("content"));
    }

    @Test
    void absoluteClock_chineseMinute_isTakenIntoAccount_andNotLeftInContent() {
        // 「两点十分」：从前「十分」既进不了时刻（算成 14:00）又没被正文剥离
        // → 正文变成「十分吃药」，到点念出来是「该十分吃药了」
        RuleIntentResolver.RuleMatch m = resolve("明天下午两点十分提醒我吃药").orElseThrow();
        assertEquals("2026-09-18 14:10", m.getArguments().get("absoluteTime"));
        assertEquals("吃药", m.getArguments().get("content"));
        assertFalse(String.valueOf(m.getArguments().get("content")).contains("十分"),
                "分钟不能漏进正文，否则到点会念「该十分吃药了」");
    }

    // ── 提醒里的药名（T6-8）─────────────────────────────────────────────────

    @Test
    void drugName_absoluteTimePath_alsoFilled() {
        // 两条产出路径（相对时长 / 绝对钟点）都要填，漏一条就等于漏掉一半说法
        RuleIntentResolver.RuleMatch m = resolve("明天早上8点提醒我吃降压药").orElseThrow();
        assertEquals("吃降压药", m.getArguments().get("content"));
        assertEquals("降压药", m.getArguments().get("drugName"));
    }

    @Test
    void drugName_noDosageSuffix_isNotGuessed() {
        // 「阿司匹林」没有剂型后缀，与「吃苹果」在字面上无法区分 —— 宁可不填
        RuleIntentResolver.RuleMatch m = resolve("2小时后提醒我吃阿司匹林").orElseThrow();
        assertEquals("吃阿司匹林", m.getArguments().get("content"));
        assertFalse(m.getArguments().containsKey("drugName"),
                "认不出就别猜：填错药名会让纠错环节拿着一个不存在的名字去反问老人");
    }

    @Test
    void drugName_timeNoiseInContent_isNotTreatedAsDrugName() {
        // 时间在提醒动词之后 → 正文原本会被抽成「晚上八点吃降压药」。
        // 现在开头的时间词（含钟点）会被剥掉，正文干净了，药名也就能认出来了：
        // 不认识时间词时这条提醒的正文会念成「该晚上八点吃降压药了」，
        // 而到点报时本来就由 absoluteTime 负责，正文里那份只是病句
        RuleIntentResolver.RuleMatch m = resolve("提醒我晚上八点吃降压药").orElseThrow();
        assertEquals("吃降压药", m.getArguments().get("content"));
        assertEquals("降压药", m.getArguments().get("drugName"),
                "剥掉时间词后剩下的「降压药」以药品特征词收尾，认得出就该填——"
                        + "填了老人端才知道这是用药提醒");
    }

    @Test
    void drugName_mustBeSubstringOfContent() {
        // 不变量：纠错时用 content.replace(drugName, 候选) 换掉正文里的药名，
        // 不是子串就换不动，老人到点听到的还是那个错名（等于纠错没做）
        for (String text : List.of(
                "1个小时后提醒我吃降压药",
                "半小时后提醒我吃阿司匹林肠溶片",
                "明天早上8点提醒我吃二甲双胍片")) {
            RuleIntentResolver.RuleMatch m = resolve(text).orElseThrow();
            String drugName = (String) m.getArguments().get("drugName");
            String content = (String) m.getArguments().get("content");
            assertNotNull(drugName, "这条本该认得出药名: " + text);
            assertTrue(content.contains(drugName),
                    "药名必须是正文的子串，否则纠错替换不上 - 正文: " + content + "，药名: " + drugName);
        }
    }

    // ── 不应匹配的情形（护栏）──────────────────────────────────────────────

    @Test
    void noRemindVerb_isNotReminderIntent() {
        // 陈述句，可能只是自言自语，不认作提醒
        assertTrue(resolve("1个小时后吃药").isEmpty());
    }

    @Test
    void timeOnlyWithoutContent_returnsEmpty() {
        // 有时间但说不清要提醒什么 → 交给模型追问，而不是建一条空提醒
        assertTrue(resolve("1个小时后提醒我").isEmpty());
    }

    @Test
    void ateLunch_isNotTookMedicine() {
        // 「我吃过饭了」不是服药 —— 必须落到模型，不能误判成已服
        assertTrue(resolve("我吃过饭了").isEmpty(),
                "「吃过饭了」不能当成服药，否则会漏掉漏服告警");
    }

    @Test
    void drugKnowledgeQuestion_isNotNotifyFamily() {
        // 「和」曾被误当成通知动词，这条是护栏用例
        assertTrue(resolve("降压药能不能和阿司匹林一起吃").isEmpty());
    }

    // ── 他自认漏了这顿（S4，2026-09-25）────────────────────────────────────

    /**
     * 这一类话<b>一个字都不写库</b>：它对应的工具（{@code mark_dose_missed}）已随「跳过」整体删除，
     * 而漏服本来就该由系统按时间判（T+15 扫描 + 通知家属），不是老人说漏就漏。
     * 规则层只负责认出这一类、把话里的药名与时段带上，交给编排层去算该回哪一句。
     */
    @Test
    void 忘了吃_认出这一类_并把药名带上() {
        RuleIntentResolver.RuleMatch m = resolve("我忘了吃阿司匹林片").orElseThrow();
        assertEquals(RuleIntentResolver.FORGOT_DOSE_TOOL, m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
        assertFalse(m.isNeedsConfirmation(), "这句话只是回他一句，不落库、也不惊动家属");
    }

    /** 那句「早上」正是算「现在还能不能吃」的关键：早上那顿早过了、晚上那顿还没到 */
    @Test
    void 早上那顿没吃_时段要带上() {
        RuleIntentResolver.RuleMatch m = resolve("我早上那顿降压药没吃").orElseThrow();
        assertEquals(RuleIntentResolver.FORGOT_DOSE_TOOL, m.getToolName());
        assertEquals("morning", m.getArguments().get("timeSlot"));
    }

    /** 到点窗正开着时，最常说的恰恰是这一句 —— 它连药名和时段都没有，但也必须认 */
    @Test
    void 光秃秃一句我忘了吃_也要认() {
        RuleIntentResolver.RuleMatch m = resolve("我忘了吃").orElseThrow();
        assertEquals(RuleIntentResolver.FORGOT_DOSE_TOOL, m.getToolName());
        assertFalse(m.getArguments().containsKey("drugName"), "他没说药名，参数里就不该凭空多一个");
    }

    /**
     * <b>这条是本次修的那个真错</b>：从前它会掉进 {@code tryTookMedicine} 的
     * 「光报了个药名、没说吃」那一支，系统回他「您是说我<b>吃过</b>降压药了吗」——
     * 意思正好说反。
     */
    @Test
    void 忘了吃_绝不能落成我吃了() {
        assertEquals(RuleIntentResolver.FORGOT_DOSE_TOOL,
                resolve("我忘了吃降压药").orElseThrow().getToolName());
    }

    // ── 自认漏了这顿：三道闸（护栏）────────────────────────────────────────

    @Test
    void 忘了吃饭忘了喝水_都不是药的事() {
        assertTrue(resolve("我忘了吃饭").isEmpty(), "「忘了吃饭」回他一句服药时间，是答非所问");
        assertTrue(resolve("我忘了喝水").isEmpty());
    }

    @Test
    void 别忘吃药_是叮嘱不是自认() {
        assertTrue(resolve("别忘了吃药").isEmpty(),
                "这是在叮嘱自己/别人，不能当成「他没吃」");
    }

    @Test
    void 问今天有没有吃药_是问不是自认() {
        assertTrue(resolve("我今天有没有吃降压药").isEmpty(),
                "他每问一次服药情况，系统不能就替他宣判一次「这顿漏了」");
    }

    // ── 已服药 ──────────────────────────────────────────────────────────────

    @Test
    void bareTookPhrase_matchesButNeedsConfirmation() {
        // 这条是本地 Qwen 稳定失败的用例；规则层能认，但语义有歧义必须确认
        RuleIntentResolver.RuleMatch m = resolve("我吃过了").orElseThrow();
        assertEquals("mark_dose_taken", m.getToolName());
        assertTrue(m.isNeedsConfirmation(), "「我吃过了」可能指吃过饭，必须复述确认");
    }

    /**
     * <b>2026-09-22 少爷加的保险（#1）改了这条口径：销账一律先确认。</b>
     * <p>
     * 原来是「说清药名就直接认」；实测出的问题是——一天两顿的药，他一句
     * 「阿司匹林我吃了」，系统静默把某一顿销了账，而<b>他从来没听说过记的是哪一顿</b>。
     * 少爷的处置是「销账前把『这一顿』念出来」，所以不论他说没说时段都要走到确认，
     * 确认句里的时段由 {@code enrichMarkDoseTaken} 只读补齐后念出来。
     */
    @Test
    void namedDrugTook_一律先确认_好把这一顿念出来() {
        RuleIntentResolver.RuleMatch noSlot = resolve("阿司匹林片我吃了").orElseThrow();
        assertEquals("mark_dose_taken", noSlot.getToolName());
        assertEquals("阿司匹林片", noSlot.getArguments().get("drugName"));
        assertTrue(noSlot.isNeedsConfirmation(),
                "没说哪一顿就销账，他听不出系统记的是早上那次还是晚上那次");
        assertTrue(noSlot.getArguments().get("timeSlot") == null,
                "他没说时段，参数里就不该凭空多出一个时段");

        RuleIntentResolver.RuleMatch withSlot = resolve("晚上的阿司匹林片我吃了").orElseThrow();
        assertEquals("mark_dose_taken", withSlot.getToolName());
        assertEquals("evening", withSlot.getArguments().get("timeSlot"));
        assertTrue(withSlot.isNeedsConfirmation(),
                "他说了哪一顿也一样要确认——那一句正是他核对的机会");
    }

    /**
     * <b>2026-09-21 端到端实测的红色用例。</b>老人照着药盒念了一句名字，
     * 旧代码把它判成「我吃了」、而且<b>不问一句就写库</b>（计划置为已完成 + 消耗一条服药记录）。
     * <p>
     * 与「我知道了 ≠ 我吃了」是同一条尺子：光有药名不是铁证。
     * 但他确实可能就是在说「这顿吃了」——所以不是默不作声，而是<b>反问一句</b>让他点头。
     * 代价是他真吃了时多听一句反问；换来的是随口提一句药名不会被记成服药。
     */
    @Test
    void 光报药名不算我吃了_但要反问一句才写库() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林肠溶片").orElseThrow();
        assertEquals("mark_dose_taken", m.getToolName());
        assertEquals("阿司匹林肠溶片", m.getArguments().get("drugName"));
        assertTrue(m.isNeedsConfirmation(), "光有药名不是铁证：必须反问一句，他点头才写库");
    }

    /**
     * 一句提问曾经被记成服药：实测原话就是这句，系统回了「已记下「阿司匹林肠溶片」（上午）吃过了」。
     * 含问句字眼的句子不该进「我吃了」那条路，交给模型去答药理。
     */
    @Test
    void 问药理的句子_不该被当成我吃了() {
        assertTrue(resolve("阿司匹林肠溶片是饭前吃还是饭后吃").isEmpty());
    }

    /**
     * <b>2026-09-21 实测：说这盒药的档案，被反问「您吃过了吗」。</b>
     * 原话是「小柴胡颗粒的有效期改到明年三月」与「小柴胡颗粒一共买了30片」——
     * 「小柴胡颗粒」是「名字+剂型」，会被 {@code DRUG_NAME_HINT} 从任意位置扫到；
     * 两句都没有动作词（吃过/吃了/服了）、也不含问句字眼
     * ⇒ 老人听见的是一句莫名其妙的「您是说我吃过小柴胡颗粒了吗」。
     * <p>
     * 这条闸的作用是「<b>别归 mark_dose_taken</b>」，不是「一并别管」。
     * <p>
     * <b>2026-09-22 改断言（#2）</b>：这句现在由规则层直接认成 {@code update_medicine_box}。
     * 原先是「让路给模型去认真正的意图」，可实测模型看到「没说要改成什么」就<b>不调工具</b>、
     * 改用一句自由文本反问「您想改哪一项」——而那句反问不落半成品，
     * 老人下一句「一天吃一次」在系统手里是空的，只能再问「是哪盒药要改成一天吃一次」：
     * <b>刚说过的药名当场丢掉</b>。规则层自己接住之后，缺的那一项会被追问、
     * 药名跟着半成品一起留着。行为变好了，所以断言跟着改（不是为了让测试变绿）。
     * <p>
     * 「一共买了多少」那句仍返回空：它<b>没有「改」字</b>，而「买了」在
     * 「我买了阿司匹林」里是要往药箱里加一盒新的——认成改药反而更糟，留给模型看上下文。
     */
    @Test
    void 说这盒药的档案_不该被反问吃了没有() {
        RuleIntentResolver.RuleMatch expiry =
                resolve("小柴胡颗粒的有效期改到明年三月").orElseThrow();
        assertEquals("update_medicine_box", expiry.getToolName(),
                "「有效期改到」是在说这盒药的档案，不是说他吃了");
        assertEquals("小柴胡颗粒", expiry.getArguments().get("drugName"));
        assertEquals("2027-03-31", expiry.getArguments().get("expiryDate"));
        assertTrue(expiry.isNeedsConfirmation());

        assertTrue(resolve("小柴胡颗粒一共买了30片").isEmpty(),
                "没有「改」字：那句留给模型层，别在规则层认成改药");
        // 让路不是一刀切：真说了吃的，还得认
        assertEquals("mark_dose_taken", resolve("小柴胡颗粒我吃了").orElseThrow().getToolName());
    }

    // ── 改药箱（#2，2026-09-22）─────────────────────────────────────────────

    /**
     * <b>实测原话</b>：老人说「帮我修改药箱里的小柴胡颗粒」，系统回的是模型的一句自由文本
     * 「您想改哪一项？」——那句话不落半成品，他下一句「一天吃一次」在系统手里是空的，
     * 只能反问「是哪盒药要改成一天吃一次」。药名被问了第二遍，而他明明说过。
     * <p>
     * 规则层接住之后：命中 {@code update_medicine_box} 且带上药名，
     * 后面那句「您想改哪一项」由追问流程说，药名存在半成品里、跟着走到确认。
     */
    @Test
    void 只说改哪盒药_也要命中_好让系统接着追问() {
        RuleIntentResolver.RuleMatch m = resolve("帮我修改药箱里的小柴胡颗粒").orElseThrow();
        assertEquals("update_medicine_box", m.getToolName());
        assertTrue(m.isNeedsConfirmation(), "改的是他往后一直照着吃的记录，必须复述确认");
    }

    /** 说了要改成什么时，字段各归各位——追问与确认都靠这几个键 */
    @Test
    void 改药箱_能抽到的字段都抽到() {
        RuleIntentResolver.RuleMatch freq = resolve("把阿司匹林片改成一天两次").orElseThrow();
        assertEquals("update_medicine_box", freq.getToolName());
        assertEquals("阿司匹林片", freq.getArguments().get("drugName"));
        assertEquals("每日两次", freq.getArguments().get("frequency"));

        RuleIntentResolver.RuleMatch dosage = resolve("把阿司匹林片改成一次两片").orElseThrow();
        assertEquals("update_medicine_box", dosage.getToolName());
        assertEquals("2片", dosage.getArguments().get("dosage"));

        RuleIntentResolver.RuleMatch total = resolve("小柴胡颗粒一共30片，改成一天一次").orElseThrow();
        assertEquals("update_medicine_box", total.getToolName());
        assertEquals(30, total.getArguments().get("totalQuantity"));
        assertEquals("片", total.getArguments().get("totalQuantityUnit"));
        assertEquals("每日一次", total.getArguments().get("frequency"));
    }

    /**
     * <b>实测原话（少爷截图）</b>：老人说「把小柴胡颗粒改成一天吃两次，一次吃两包」，
     * 系统只回了「已经改成每日两次」——<b>用量那半句没了</b>。
     * <p>
     * 根因在量词白名单（当时没有「包」，见 {@code DrugBoxSlotParserTest}），
     * 不在这一层：规则层是「抽到什么传什么」。所以这条测试盯的是
     * <b>一句话里两项都要传下去、不许只传其中一项</b>——
     * 只要这一层漏了，「确认话术把改的每一项都念全」也就无从谈起。
     * <p>
     * 与 {@code WriteActionPolicyTest} 里那条「复述改药箱要念全每一项」是同一件事的两端：
     * 这一端是"别丢"，那一端是"丢了能被念出来"。
     */
    @Test
    void 改药箱_一句话里用量与频率_两项都要传下去() {
        RuleIntentResolver.RuleMatch m = resolve("把小柴胡颗粒改成一天吃两次，一次吃两包").orElseThrow();

        assertEquals("update_medicine_box", m.getToolName());
        assertEquals("小柴胡颗粒", m.getArguments().get("drugName"));
        assertEquals("每日两次", m.getArguments().get("frequency"));
        assertEquals("2包", m.getArguments().get("dosage"),
                "用量被丢掉，老人听到的就只有「改成每日两次」——他刚说的那半句白说了");
    }

    /**
     * 「改」是一个很宽的字，接错方向的代价不对称：老人听见的是一句他答不上来的
     * 「您要改哪一盒药」。所以这四类都不在这里接。
     */
    @Test
    void 这些改都不是改药箱() {
        assertTrue(resolve("改天再说吧").isEmpty(), "「改天」是一句结束语");
        // 这句会被提醒那条规则先接走（它含「提醒」），这里只断言**没被接到药箱上**：
        // 接到药箱上的表现是老人听见「您要改哪一盒药」，而他刚说的是提醒
        assertNotEquals("update_medicine_box",
                resolve("帮我把吃药提醒改成晚上八点")
                        .map(RuleIntentResolver.RuleMatch::getToolName).orElse(""),
                "改提醒归提醒那两条时间线");
        assertTrue(resolve("怎么改药箱里那个药的信息").isEmpty(), "问句不在这里接，他在问路");
        assertTrue(resolve("改成六点吃").isEmpty(), "没提药也没提药箱：多半是在改提醒时间");
    }

    /**
     * 「一次吃两片」是<b>用量</b>的说法，旧代码会从这个正则的任意位置切出「一次吃两片」当药名，
     * 再判成「我吃了」。切出来的那一段是不是药名，交给 {@code DrugBoxSlotParser} 那一份判据。
     */
    @Test
    void 用量说法_不该被切成药名再去记服药() {
        assertTrue(resolve("一次吃两片").isEmpty());
    }

    // ── 这盒吃完了 ──────────────────────────────────────────────────────────

    @Test
    void 药吃完了_走标记吃完而不是记这顿吃了() {
        // 「吃完了」里也有「吃完」，规则层短路，若判错就会把整盒没了办成销掉今天这一顿
        RuleIntentResolver.RuleMatch m = resolve("降压药吃完了").orElseThrow();
        assertEquals("finish_medicine_box", m.getToolName());
        assertEquals("降压药", m.getArguments().get("drugName"));
        assertTrue(m.isNeedsConfirmation(), "认错盒子就是把一盒还能吃的药从列表里拿走，必须确认");
    }

    @Test
    void 带剂型的名字吃完_按标准药名抽() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林片吃完了").orElseThrow();
        assertEquals("finish_medicine_box", m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
    }

    /**
     * <b>回归（2026-09-20 实测 t14-1）。</b>老人常把「我」插在药名和动词中间，
     * 而本方法抽名的方式是「取动词前面那一截」，会把「我」一起截进来。
     * <p>
     * 后果不是「名字念着别扭」这么轻：药箱里那盒叫「拜耳阿司匹林」，
     * 「阿司匹林我」与它两头互不包含 → 工具判成「药箱里没这盒」→ 老人吃完的药销不掉账，
     * 那盒药会永远杵在他药箱里。所以这里钉死抽出来的名字里不能带「我」。
     */
    @Test
    void 药名和动词中间夹着我_抽出来的名字不能带我字() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林我吃完了").orElseThrow();
        assertEquals("finish_medicine_box", m.getToolName());
        assertEquals("阿司匹林", m.getArguments().get("drugName"));
    }

    @Test
    void 把字开头的说法_抽名字时要削掉把字() {
        RuleIntentResolver.RuleMatch m = resolve("我把阿司匹林片吃完了").orElseThrow();
        assertEquals("finish_medicine_box", m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
    }

    @Test
    void 喝光了和没了_都算吃完了() {
        assertEquals("finish_medicine_box", resolve("板蓝根喝光了").orElseThrow().getToolName());
        assertEquals("finish_medicine_box", resolve("那盒药没了").orElseThrow().getToolName());
    }

    @Test
    void 没说是哪一盒吃完_也要命中_好让追问去问() {
        RuleIntentResolver.RuleMatch m = resolve("药吃完了").orElseThrow();
        assertEquals("finish_medicine_box", m.getToolName());
        assertFalse(m.getArguments().containsKey("drugName"),
                "「药」不是名字，抽不出来就留空交给追问，别拿泛指词当药名");
    }

    @Test
    void 吃过和吃了_仍归记这顿吃了_不被吃完抢走() {
        assertEquals("mark_dose_taken", resolve("我吃过了").orElseThrow().getToolName());
        assertEquals("mark_dose_taken", resolve("刚吃过降压药").orElseThrow().getToolName());
    }

    /** 光提药不算服药：必须有「吃过/吃了/服了」这个动作词，否则每句问药的话都要老人确认一遍 */
    @Test
    void 光提药没说吃过_不算记录服药() {
        assertTrue(resolve("这个药什么时候过期").isEmpty());
        assertTrue(resolve("降压药能不能和阿司匹林一起吃").isEmpty());
    }

    @Test
    void 饭吃完了_不是药_不命中() {
        assertTrue(resolve("饭吃完了").isEmpty(), "说的是饭，不能去动药箱");
    }

    // ── 过期药扔了 ──────────────────────────────────────────────────────────

    @Test
    void 过期药扔了_抽得出名字就带上() {
        RuleIntentResolver.RuleMatch m = resolve("过期的阿司匹林片我扔了").orElseThrow();
        assertEquals("discard_expired_medicine", m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
        assertTrue(m.isNeedsConfirmation(), "会真的把药从药箱拿走，必须复述确认");
    }

    @Test
    void 过期药扔了_没点名字也要命中_交给药箱去认() {
        RuleIntentResolver.RuleMatch m = resolve("过期药丢掉不要了").orElseThrow();
        assertEquals("discard_expired_medicine", m.getToolName());
        assertFalse(m.getArguments().containsKey("drugName"),
                "「药」不是名字，抽不出来就留空让追问去问");
    }

    @Test
    void 名字说在过期前面_也抽得出来() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林片过期了，我扔了").orElseThrow();
        assertEquals("discard_expired_medicine", m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
    }

    @Test
    void 光说过期没说扔_是提问_不命中() {
        assertTrue(resolve("过期的药还能吃吗").isEmpty(),
                "老人只是在问，不能顺手把药从药箱划掉");
    }

    @Test
    void 光说扔了没说过期_不命中() {
        assertTrue(resolve("那个东西扔了").isEmpty(), "没提药，可能说的是别的");
    }

    // ── 以后不吃了 ──────────────────────────────────────────────────────────

    @Test
    void 以后不吃了_抽得出名字就带上() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林片以后不吃了").orElseThrow();
        assertEquals("stop_medicine", m.getToolName());
        assertEquals("阿司匹林片", m.getArguments().get("drugName"));
        assertTrue(m.isNeedsConfirmation(), "撤掉一整种药不可逆，必须复述确认");
    }

    @Test
    void 停药了和不再买了_都算以后不吃了() {
        assertEquals("stop_medicine", resolve("降压药我停了").orElseThrow().getToolName());
        assertEquals("stop_medicine", resolve("那个药不用了，以后不买了").orElseThrow().getToolName());
    }

    @Test
    void 我不吃饭了_不是药_不命中() {
        assertTrue(resolve("我不吃饭了").isEmpty(), "说的是饭，不是药箱的事");
    }

    @Test
    void 说过期扔了_不被以后不吃了抢走() {
        assertEquals("discard_expired_medicine",
                resolve("过期的阿司匹林片我不要了").orElseThrow().getToolName());
    }

    @Test
    void 说提醒的话_不当作以后不吃了() {
        // 「不用提醒」是关闹钟，不是把药撤了 —— 撤错一次老人明天就没药吃
        assertTrue(resolve("以后不用提醒我吃降压药了").isEmpty(),
                "带「提醒」的句子交给模型判断，规则层宁可漏判");
    }

    // ── 我知道了（回应过期/缺药提醒）───────────────────────────────────────

    @Test
    void 我知道了_归回应提醒_不归吃药() {
        RuleIntentResolver.RuleMatch m = resolve("我知道了").orElseThrow();
        assertEquals("acknowledge_alerts", m.getToolName());
        // 2026-10-29 少爷拍板改成要确认：它不改药品数据，却是唯一「不动数据却能让提醒不再响」的工具
        // （销掉之后今天再也听不到过期药/缺药提醒，他毫无察觉）。⚠️ 这个布尔必须与
        // WriteActionPolicy.ALWAYS_CONFIRM 保持一致，两处岔开就会出现"规则层直接销、模型层要确认"
        assertTrue(m.isNeedsConfirmation(),
                "「我知道了」要念一遍再销，与 ALWAYS_CONFIRM 保持一致");
    }

    @Test
    void 晓得了和听见了_都算回应提醒() {
        assertEquals("acknowledge_alerts", resolve("晓得了").orElseThrow().getToolName());
        assertEquals("acknowledge_alerts", resolve("我听见了").orElseThrow().getToolName());
    }

    @Test
    void 我吃了_绝不被我知道了抢走() {
        assertEquals("mark_dose_taken", resolve("我吃过了").orElseThrow().getToolName());
        assertEquals("acknowledge_alerts", resolve("我知道了").orElseThrow().getToolName());
    }

    /**
     * 「我知道了，药我吃了」是两件事，规则层不拆句、也不抢着办一半。
     * <p>
     * 这里让位给「记服药」那条路：它本身要复述确认，
     * 老人答「对，吃的是降压药」时自然把两件事都带上了；
     * 反过来先把「知道了」办掉，服药那条就再没人问了。
     */
    @Test
    void 又说知道了又说我吃了_让位给记服药() {
        assertEquals("mark_dose_taken", resolve("我知道了，药我吃了").orElseThrow().getToolName());
    }

    /**
     * 长句里「知道了」和「扔掉」都有：归<b>动作</b>那条，不归回应。
     * <p>
     * 「回应」是空转（只记今天不念了），「动作」才会真的动药箱 ——
     * 两句都在时先办动作，老人少说一遍；而且丢弃那条本身要复述确认，
     * 他点头时两件事就都落地了。
     */
    @Test
    void 又说知道了又说要扔掉_归丢弃那条() {
        assertEquals("discard_expired_medicine",
                resolve("我女儿说这个药过期了我知道了要扔掉").orElseThrow().getToolName());
    }

    /** 很长的句子里只夹着「知道了」：不当作单纯回应，交给模型看全文 */
    @Test
    void 长句子里夹着知道了_不当作单纯回应() {
        assertTrue(resolve("这些事我早就都知道了真的不用再念了").isEmpty());
    }

    // ── 通知家属 ────────────────────────────────────────────────────────────

    @Test
    void notifyDaughter_extractsMessageWithoutRelationWord() {
        RuleIntentResolver.RuleMatch m = resolve("告诉女儿我头有点晕").orElseThrow();
        assertEquals("notify_guardian", m.getToolName());
        String message = String.valueOf(m.getArguments().get("message"));
        assertTrue(message.contains("晕"), "应保留症状内容，实际: " + message);
        assertFalse(message.contains("女儿"), "称呼应被剥掉，实际: " + message);
        assertTrue(m.isNeedsConfirmation(), "会真的发短信，必须确认后再发");
    }

    @Test
    void notifyFamily_withoutMessage_returnsEmpty() {
        // 只说了通知谁，没说内容 → 交给模型追问
        assertTrue(resolve("告诉女儿").isEmpty());
    }

    // ── 空输入 ──────────────────────────────────────────────────────────────

    @Test
    void blankInput_returnsEmpty() {
        assertTrue(resolver.resolve(null, NOW).isEmpty());
        assertTrue(resolver.resolve("", NOW).isEmpty());
        assertTrue(resolver.resolve("   ", NOW).isEmpty());
    }

    // ── 中文数字解析（会影响时间换算，单独覆盖边界）────────────────────────

    @Test
    void chineseNumeralParsing_boundaries() {
        assertEquals(1, resolver.parseNumber("一"));
        assertEquals(2, resolver.parseNumber("两"));
        assertEquals(10, resolver.parseNumber("十"));
        assertEquals(11, resolver.parseNumber("十一"));
        assertEquals(20, resolver.parseNumber("二十"));
        assertEquals(23, resolver.parseNumber("二十三"));
        assertEquals(99, resolver.parseNumber("九十九"));
        assertEquals(8, resolver.parseNumber("8"));
        assertEquals(60, resolver.parseNumber("60"));
        assertNull(resolver.parseNumber("不算数字"));
        assertNull(resolver.parseNumber(""));
    }

    // ── 每天重复：医生开的药是疗程，不是某一次 ────────────────────────────────

    /**
     * 「每天晚饭后提醒我吃药」是医生开药最常见的说法，而它此前<b>两层都接不住</b>：
     * {@code ABSOLUTE_CLOCK} 认不出「晚饭后」（没有钟点数字），
     * 模型层只能猜一个钟点，而猜出来的数没有任何人能核对。
     */
    @Test
    void 每天口语时段_落成钟点并标为重复() {
        RuleIntentResolver.RuleMatch m = resolve("每天晚饭后提醒我吃药").orElseThrow();

        assertEquals("create_reminder", m.getToolName());
        assertEquals("daily", m.getArguments().get("repeat"));
        assertEquals("2026-09-17 18:00", m.getArguments().get("absoluteTime"),
                "「晚饭后」按普遍作息换算成 18:00，并在确认话术里念出来让老人核对");
        assertEquals("吃药", m.getArguments().get("content"),
                "正文里的时间词要剥掉：留着到点会念成「该晚饭后吃药了」");
        assertTrue(m.isNeedsConfirmation());
    }

    @Test
    void 每天疗程_说了几天就带上_没说就不编() {
        RuleIntentResolver.RuleMatch withDays = resolve("每天晚饭后提醒我吃药，先吃一周").orElseThrow();
        assertEquals("daily", withDays.getArguments().get("repeat"));
        assertEquals(7, withDays.getArguments().get("durationDays"));

        RuleIntentResolver.RuleMatch noDays = resolve("每天晚饭后提醒我吃药").orElseThrow();
        assertFalse(noDays.getArguments().containsKey("durationDays"),
                "没说吃多久就留空——它会触发追问（见 ReminderDraft），编一个数等于替医生定疗程");
    }

    /**
     * 今天的点已过时，重复提醒顺延到明天；一次性提醒维持「不猜」。
     * <p>
     * 现在(15:53) 说「每天中午」——今天 12:00 已过。他说的是「每天」，
     * 第一次落在明天是这句话唯一的自洽读法；而一次性提醒里同样的话该交给模型，
     * 因为那更可能是他说错了时间。
     */
    @Test
    void 每天的点已过_顺延到明天_一次性的点已过_不猜() {
        RuleIntentResolver.RuleMatch daily = resolve("每天中午提醒我吃药").orElseThrow();
        assertEquals("2026-09-18 12:00", daily.getArguments().get("absoluteTime"));

        assertTrue(resolve("中午12点提醒我吃药").isEmpty(),
                "一次性提醒保持原样：已过的钟点不猜，宁可让老人再说一遍");
    }

    @Test
    void 没说到每天_就不是重复提醒() {
        RuleIntentResolver.RuleMatch m = resolve("晚饭后提醒我吃药").orElseThrow();

        assertEquals("2026-09-17 18:00", m.getArguments().get("absoluteTime"),
                "口语时段对一次性提醒也该认，否则「晚饭后提醒我」只能落到模型去猜");
        assertFalse(m.getArguments().containsKey("repeat"));
    }

    /** 光杆「饭后」不认：老人没说哪一顿，猜一个钟点等于替他做决定 */
    @Test
    void 没说哪一顿的饭后_规则层不猜() {
        assertTrue(resolve("饭后提醒我吃药").isEmpty());
    }

    // ── 「问怎么做」不能被当成「往药箱里加」（2026-09-20）──────────────────

    /**
     * 少爷给的原话，端到端踩出来的。
     * <p>
     * 「放到…药箱」这个动宾结构是真有的，{@code BOX_ADD} 抓到它没错；
     * 错在<b>它是一句问句</b>——老人问的是怎么走过去，不是让你替他走。
     * 规则层的原则是「宁可不匹配，不可匹配错」，这里正是匹配错了：
     * 一旦命中，它会接着追问药名与数量，而药名会被抽成「不认识字」。
     * 放行给模型层，模型会把它判成带路（open_module）。
     */
    @Test
    void 怎么放到药箱里_是问做法_不是加药指令() {
        assertTrue(resolve("我不认识字，这药怎么放到药箱里去啊").isEmpty(),
                "带「怎么」的一律是在问做法，规则层不能当成加药指令截走");
    }

    @Test
    void 问做法的其他说法_也都不当加药指令() {
        // 「教我 / 在哪 / 如何」与「怎么」是同一类：他想知道门在哪，不是让你进门
        assertTrue(resolve("教我怎么把药放进药箱").isEmpty(), "教我…");
        assertTrue(resolve("这个药箱在哪儿打开").isEmpty(), "在哪儿…");
        assertTrue(resolve("药箱管理怎么用").isEmpty(), "怎么用…");
        assertTrue(resolve("如何把药存进药箱").isEmpty(), "如何…");
    }

    /** 反证：真让他加的时候，规则层照旧要认——别把预防写成一律放行 */
    @Test
    void 真让加药时_规则层照旧命中_上面的放宽没有一刀切() {
        assertTrue(resolve("帮我加入药箱").isPresent(), "「帮我加入药箱」仍是加药指令");
        assertTrue(resolve("把阿司匹林放进药箱").isPresent(), "「把…放进药箱」仍是加药指令");
    }

    // ── 每 N 天（V18）───────────────────────────────────────────────────────

    @Test
    void 两天一次_规则层直接给出间隔参数() {
        RuleIntentResolver.RuleMatch m = resolve("两天提醒我吃一次降压药，晚饭后").orElseThrow();
        assertEquals("create_reminder", m.getToolName());
        assertEquals("interval", m.getArguments().get("repeat"));
        assertEquals(2, m.getArguments().get("intervalDays"));
        assertEquals("吃降压药", m.getArguments().get("content"),
                "「一次」是间隔说法的一部分，不该留在正文里——到点念的是他说的那句话");
        assertFalse(m.getArguments().containsKey("durationDays"),
                "「两天一次」里的两天是间隔不是疗程，当成疗程的话末次就是第一次");
    }

    @Test
    void 三天一次_跨度按间隔算() {
        RuleIntentResolver.RuleMatch m = resolve("每隔两天提醒我吃一次钙片，晚饭后").orElseThrow();
        assertEquals("interval", m.getArguments().get("repeat"));
        assertEquals(3, m.getArguments().get("intervalDays"), "「隔两天」= 每 3 天，不是 2 天");
    }

    /** 「后天复诊」是一次性的未来点，规则层不能把它变成每两/三天一次的疗程 */
    @Test
    void 后天_不是每两天一次() {
        RuleIntentResolver.RuleMatch m = resolve("后天上午九点提醒我去复诊").orElseThrow();
        assertFalse(m.getArguments().containsKey("repeat"),
                "「后天」是一次性的，实际: " + m.getArguments());
        assertFalse(m.getArguments().containsKey("intervalDays"), "不该凭空多出间隔天数");
    }

    /** 每天那条老路没被改坏：repeat=daily、仍然念得出疗程天数 */
    @Test
    void 每天_照旧是daily而不是间隔() {
        RuleIntentResolver.RuleMatch m = resolve("每天晚饭后提醒我吃降压药，吃七天").orElseThrow();
        assertEquals("daily", m.getArguments().get("repeat"));
        assertEquals(7, m.getArguments().get("durationDays"));
        assertFalse(m.getArguments().containsKey("intervalDays"), "每天不需要间隔天数");
    }

    // ── 安排吃药 ≠ 已经吃了（#51 真机 e2e 挖出，2026-09-24） ──────────────────
    //
    // 这一组是护栏：疗程类话术天生就是「药名（带剂型）+ 没有提问字眼 + 没有动作词」，
    // 与 took-medicine/named-ask 那条兜底的形状完全重合。
    // 不放这一层让路，老人说「医生说这盒药先吃两个星期」会听见
    // 「您是让我记下它已经吃过了吗」—— 一句安排被听成销账，疗程工具一件都接不到。

    @Test
    void 医生说先吃两个星期_不该被当成我吃过了() {
        assertTrue(resolve("医生说阿司匹林肠溶片先吃两个星期").isEmpty(),
                "这是在安排吃药，不是销账；让路给模型去认");
    }

    @Test
    void 吃到某天_不该被当成我吃过了() {
        assertTrue(resolve("阿司匹林肠溶片从明天吃到下周三").isEmpty());
    }

    @Test
    void 一直吃_不该被当成我吃过了() {
        assertTrue(resolve("降压药片以后一直吃").isEmpty());
    }

    /** 反过来：真说"吃了"的句子一条都不能被放走（收窄的那一半同样要锁住） */
    @Test
    void 真说吃了的句子_照旧走销账() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林肠溶片我吃了").orElseThrow();
        assertEquals("mark_dose_taken", m.getToolName());
    }

    @Test
    void 吃了两个星期了_仍是销账() {
        RuleIntentResolver.RuleMatch m = resolve("阿司匹林肠溶片我吃了两个星期了").orElseThrow();
        assertEquals("mark_dose_taken", m.getToolName(),
                "句中有「吃了」这个动作词，不该被安排信号抢走");
    }

    // ── 每日一课那两个按钮（2026-09-26 加） ──────────────────────────────────

    @Test
    void 让念今日一课_命中播报() {
        RuleIntentResolver.RuleMatch m = resolve("把今日一课念给我听").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("speak", m.getArguments().get("action"));
        assertFalse(m.isNeedsConfirmation(), "念一篇课文不该再问一遍要不要念");
    }

    // ── 卡片改名「今日养生」之后（2026-09-26 同日） ────────────────────────────

    @Test
    void 让念今日养生_命中播报() {
        RuleIntentResolver.RuleMatch m = resolve("念一下今日养生").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("speak", m.getArguments().get("action"));
    }

    @Test
    void 只说今日养生四个字_也是要念() {
        RuleIntentResolver.RuleMatch m = resolve("今日养生").orElseThrow();
        assertEquals("speak", m.getArguments().get("action"));
    }

    @Test
    void 老人说了旧名字_照样念() {
        // 卡片改名了，老人嘴上还是旧叫法 —— 不能因为换了名字就听不明白了
        RuleIntentResolver.RuleMatch m = resolve("念一下每日一课").orElseThrow();
        assertEquals("speak", m.getArguments().get("action"));
    }

    @Test
    void 听错的那句今日一刻_也认() {
        // 少爷实测原话：「帮我读一下，今日一刻」——ASR 把"一课"听成了"一刻"
        RuleIntentResolver.RuleMatch m = resolve("帮我读一下，今日一刻").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("speak", m.getArguments().get("action"));
    }

    @Test
    void 不拦_等一刻钟这种正常说法() {
        // 「一刻」要认，但不能连"一刻钟"一起抢走
        Optional<RuleIntentResolver.RuleMatch> m = resolve("我休息一刻钟再吃药");
        assertTrue(m.isEmpty() || !DailyLessonAction.TOOL_NAME.equals(m.get().getToolName()),
                "「一刻钟」被当成卡片名抢走了：" + m.map(RuleIntentResolver.RuleMatch::getToolName).orElse("-"));
    }

    @Test
    void 只说今日一课四个字_也是要念() {
        RuleIntentResolver.RuleMatch m = resolve("今日一课").orElseThrow();
        assertEquals("speak", m.getArguments().get("action"));
    }

    @Test
    void 要换一篇_命中换一篇() {
        RuleIntentResolver.RuleMatch m = resolve("这个不想听，换一篇").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("refresh", m.getArguments().get("action"));
    }

    @Test
    void 今日一课再念一遍_归课文而不是重播上一条播报() {
        // 这句里既有「课」又有「再…一遍」：他要的是重念课文，不是重念我上一句回话，
        // 所以每日一课那条规则必须排在「再说一遍」前面
        RuleIntentResolver.RuleMatch m = resolve("今日一课再念一遍").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("speak", m.getArguments().get("action"));
    }

    // ── 分段念之后那两声回答（2026-09-26 加） ────────────────────────────────
    // 课文改成一段一段念，念完一段会问他「接着念下一段吗」；有人问就得有答。
    // 这两声都不带"养生""课"这些字 —— 它们是对话里的回答，不是一句新指令。

    @Test
    void 答接着或继续_都是往下念() {
        for (String said : new String[]{"接着", "接着念", "继续", "继续念", "往下念", "好，接着", "接下去"}) {
            RuleIntentResolver.RuleMatch m = resolve(said).orElseThrow(
                    () -> new AssertionError("「" + said + "」没被认成接着念下一段"));
            assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName(), said);
            assertEquals("speak", m.getArguments().get("action"), said);
        }
    }

    @Test
    void 答不听了或别念了_都是停下() {
        for (String said : new String[]{"不听了", "不念了", "别念了", "先不念了", "不用念了"}) {
            RuleIntentResolver.RuleMatch m = resolve(said).orElseThrow(
                    () -> new AssertionError("「" + said + "」没被认成不听了"));
            assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName(), said);
            assertEquals("stop", m.getArguments().get("action"), said);
        }
    }

    @Test
    void 答不想听了_还是换一篇而不是停下() {
        // 「不想听」是早就定下的老口径：他嫌这篇不好，是要换一篇，
        // 不是不想再听下去。加「不听了」那一档时不能把它顺手改了。
        RuleIntentResolver.RuleMatch m = resolve("不想听了").orElseThrow();
        assertEquals(DailyLessonAction.TOOL_NAME, m.getToolName());
        assertEquals("refresh", m.getArguments().get("action"));
    }

    @Test
    void 光一句念吧_不能抢重播那条路的回答() {
        // 「念吧」是重播那条路的回答（他听不清刚那句话）。把它收进"接着念"，
        // 他明明想听刚才那句，结果从头念起一篇课文。
        Optional<RuleIntentResolver.RuleMatch> m = resolve("念吧");
        assertTrue(m.isEmpty() || !DailyLessonAction.TOOL_NAME.equals(m.get().getToolName()),
                "「念吧」被当成接着念养生课了");
    }

    @Test
    void 接着念别的东西_不能算接着念课文() {
        // 整句匹配的作用：多带了宾语就不是往下听课文，那是另一件事
        Optional<RuleIntentResolver.RuleMatch> m = resolve("接着念一下那个降压药的说明");
        assertTrue(m.isEmpty() || !DailyLessonAction.TOOL_NAME.equals(m.get().getToolName()),
                "「接着念…药的说明」被当成接着念养生课了");
    }

    @Test
    void 问课文里讲的事_不该被当成念一遍() {
        // 念一遍课文答不了「能不能吃鸡蛋」这种问题，得放给模型去答
        assertTrue(resolve("今日一课里说的鸡蛋能不能吃吗").isEmpty());
    }

    @Test
    void 与课无关的念给我听_不该被抢走() {
        // 老人平时说「念给我听」指的是药盒、说明书，不是每日一课
        assertTrue(resolve("把这盒药的说明念给我听").isEmpty());
    }

    // ── 记血压 / 记血糖（2026-09-27 加）────────────────────────────────────
    //
    // 起因是少爷实测的一张截图：老人说「帮我记一下血压」，模型把它判成了**带路**——
    // 弹的是「『健康记录』是用来记录和查看血压血糖的，要我带您过去看看吗？」
    // 而他要的是**当场把数记下来**。规则层跑在模型之前，所以由这里把它定死。
    //
    // ⚠️ 下面「不该命中」那几条比「该命中」的更要紧：多认一句只是被多问一句数值，
    //    认错一句，老人想看的东西变成了要他报数，他会以为是自己说错了。

    private void assertRecord(String text, String signType) {
        RuleIntentResolver.RuleMatch m = resolve(text).orElseThrow(
                () -> new AssertionError("「" + text + "」应该在规则层就命中记血压血糖，实际没命中"));
        assertEquals(VitalSignDraft.TOOL, m.getToolName(), "「" + text + "」走错工具了");
        assertEquals(signType, m.getArguments().get("signType"),
                "「" + text + "」的类型认错了: " + m.getArguments());
        assertTrue(m.isNeedsConfirmation(), "「" + text + "」必须带确认："
                + "分几句说完时框架会强制确认，一句话说全的这档若是 false，两条路就又岔开了");
    }

    @Test
    @DisplayName("帮我记一下血压 → 记录血压，不是带路")
    void 帮我记一下血压_是记录不是带路() {
        assertRecord("帮我记一下血压", "blood_pressure");
        assertRecord("帮我记一下血糖", "blood_sugar");
    }

    @Test
    @DisplayName("ASR 把「记」听成「寄」也认得出来")
    void 识别错字也认得出来() {
        // 少爷截图里那句原话就是「帮我寄一下血压」——ASR 听错了字。
        // 只靠动词认不干净，所以「帮我…血压」这个句式本身也要认
        assertRecord("帮我寄一下血压", "blood_pressure");
    }

    @Test
    void 各种语序都认() {
        assertRecord("我刚量了血压", "blood_pressure");
        assertRecord("记一下血压", "blood_pressure");
        assertRecord("血糖记一下", "blood_sugar");
        assertRecord("血糖帮我记一下", "blood_sugar");
        assertRecord("我要量血压", "blood_pressure");
    }

    @Test
    @DisplayName("⚠️ 想看血压记录 → 不许被当成要记录")
    void 想看的不许当成要记() {
        assertTrue(resolve("我想看看我的血压记录").isEmpty(),
                "「血压记录」里也有个「记录」，但它说的是「血压的记录」这个名词");
        assertTrue(resolve("我的血压记录在哪").isEmpty());
        assertTrue(resolve("血压记录怎么打开").isEmpty());
    }

    @Test
    void 查询与问句不许被当成要记() {
        assertTrue(resolve("我血压多少").isEmpty());
        assertTrue(resolve("最近血糖怎么样").isEmpty());
        assertTrue(resolve("这几天的血压正常吗").isEmpty());
    }

    @Test
    void 一个字都没提血压血糖就不命中() {
        assertTrue(resolve("帮我记一下").isEmpty());
        assertTrue(resolve("今天天气不错").isEmpty());
    }

    @Test
    @DisplayName("一句话把两个数都说了 → 直接带上数值，不用再问")
    void 数说全了就直接带上() {
        RuleIntentResolver.RuleMatch m = resolve("帮我记一下血压150/95").orElseThrow();
        assertEquals(VitalSignDraft.TOOL, m.getToolName());
        assertEquals(150, m.getArguments().get("systolic"));
        assertEquals(95, m.getArguments().get("diastolic"));
    }

    @Test
    @DisplayName("提醒我量血压 → 不许被当成现在就报数")
    void 提醒量血压不在这里认() {
        // 他要的是设个闹钟。规则层建提醒要时间，这句没给时间 ⇒ 规则层不接手、交给模型。
        // 但绝不能落到"记血压"上：他还没量，被追问「高压是多少」会以为自己说错了。
        Optional<RuleIntentResolver.RuleMatch> hit = resolve("提醒我量血压");
        if (hit.isPresent()) {
            assertNotEquals(VitalSignDraft.TOOL, hit.get().getToolName(),
                    "这句要的是建提醒，实际命中: " + hit.get().getMatchedRule());
        }
    }

    @Test
    @DisplayName("⚠️「帮我记一下血压」里不许抽出任何一个数")
    void 记一下血压里的一下不是数值() {
        // 「一下」被当成 1 的话，这句"要记血压"就变成"高压 = 1"——
        // 不报错、流程照常走完，只是老人和医生从此看一份假数据
        RuleIntentResolver.RuleMatch m = resolve("帮我记一下血压").orElseThrow();
        assertFalse(m.getArguments().containsKey("systolic"),
                "「一下」不能被当成高压: " + m.getArguments());
        assertFalse(m.getArguments().containsKey("diastolic"));
        assertFalse(m.getArguments().containsKey("glucose"));
    }
}
