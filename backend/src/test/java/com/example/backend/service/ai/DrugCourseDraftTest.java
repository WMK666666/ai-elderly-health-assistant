package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「这盒药从明天吃到下周三，一天两次，早上和晚上，一次一片」这件半成品的单元测试（#49，2026-09-24）。
 *
 * <p>要守住六条（都是少爷定的口径）：
 * <ol>
 *   <li><b>固定的五步，顺序不许飘</b>：从哪天起 → 吃到哪天 → 一天几次 → 哪几顿 → 一次多少；</li>
 *   <li><b>凑够就停</b>：说了几次就只收几顿，不再追着问剩下的顿吃不吃；</li>
 *   <li><b>凑不够就不排</b>：哪几顿缺着算"缺了就办不成"，问过一遍仍空就收手；
 *       用量不算（药箱里"怎么吃"本来就允许空着）；</li>
 *   <li><b>重复答不推进、也不丢半成品</b>：他又说了一遍刚说过的早上，系统要提醒他一句
 *       再问剩下的，而不是当他答过了、也不是把整件事丢掉；</li>
 *   <li><b>次数与顿数对不上要当面问</b>：他说一天两次却点了三顿——那是他自己矛盾了，
 *       次数还要拿去算"还能吃几天"和家属周报，猜错一次两个数一起错；</li>
 *   <li><b>「先备着」是答复、不是答非所问</b>：命中就收尾，不该被反复追问同一句。</li>
 * </ol>
 */
class DrugCourseDraftTest {

    private static final LocalDate TODAY = LocalDate.now(BUSINESS_ZONE);

    private final DrugCourseDraft draft = new DrugCourseDraft();

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    private static String day(int plusDays) {
        return TODAY.plusDays(plusDays).toString();
    }

    @Test
    void toolName_与工具注册名一致() {
        assertEquals("create_drug_course", draft.toolName(),
                "草稿与工具名错开一个字符，追问就永远走不到");
    }

    // ── ① 三问（少爷 2026-09-26 拍板：五问折三问）────────────────────────────
    //
    //  一次问五个老人记不住、问五次又太啰嗦，折中成三问：
    //  （1）开始、结束日期（2）频率、用量（3）哪几顿。
    //  「缺什么」的判据（missing/blocking）仍按细槽位报，只有"开口问"这层折成三问。

    @Test
    void 第一问是起止日期_起止合成一问() {
        assertEquals(DrugCourseDraft.SLOT_START, draft.missing(Map.of()).get(0),
                "该问的第一项，顺序不许飘");
        assertEquals(DrugCourseDraft.GROUP_DATES, draft.nextSlot(Map.of(), List.of()),
                "起日与止日合成第一问，不再拆成两句问");
    }

    @Test
    void 第一问答一半仍属第一问_答完轮到频率用量() {
        Map<String, Object> 只有起始日 = args(DrugCourseDraft.SLOT_START, day(1));
        assertEquals(DrugCourseDraft.SLOT_END,
                draft.nextSlot(只有起始日, List.of(DrugCourseDraft.GROUP_DATES)),
                "他答一半（只说了起日）→ 接着把止日补齐。这里若返回分组名，会被 askedSlots "
                        + "判成「已经问过」直接跳过，止日永远问不出来，最后整个疗程被丢掉");

        Map<String, Object> 有起止日 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14));
        assertEquals(DrugCourseDraft.GROUP_RX,
                draft.nextSlot(有起止日, List.of(DrugCourseDraft.GROUP_DATES)),
                "日期问完了 → 第二问问「一天几次 + 一次多少」");
    }

    @Test
    void 前两问都问过了_轮到哪几顿() {
        Map<String, Object> 有前两项 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次");
        assertEquals(DrugBoxSlotParser.MORNING,
                draft.nextSlot(有前两项, List.of(DrugCourseDraft.GROUP_DATES, DrugCourseDraft.GROUP_RX)),
                "用量他没说也就作罢（用量不算「不问就办不成」）——第二问问过一遍就够，"
                        + "直接进第三问哪几顿");
    }

    @Test
    void 说全了就一步都不用问() {
        Map<String, Object> 全了 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES,
                DrugCourseDraft.SLOT_DOSAGE, "一片");
        assertTrue(draft.missing(全了).isEmpty(),
                "老人常常一口气说完，追问是补缺的、不是必须走的仪式");
    }

    // ── ② 凑够就停 ──────────────────────────────────────────────────────────

    @Test
    void 一天两次_收够两顿就不问第三顿() {
        Map<String, Object> 一顿 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES);
        List<String> 缺 = draft.missing(一顿);
        assertFalse(缺.contains(DrugBoxSlotParser.MORNING), "已经答过的那顿不该再问");
        assertTrue(缺.contains(DrugBoxSlotParser.NOON), "还差一顿，剩下的顿要能问到");
        assertEquals(DrugBoxSlotParser.NOON,
                draft.nextSlot(一顿, List.of(DrugCourseDraft.GROUP_DATES,
                        DrugCourseDraft.GROUP_RX, DrugBoxSlotParser.MORNING)),
                "前两问都问过了，第三问还差一顿：剩下的顿要能问到");

        Map<String, Object> 两顿 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES);
        assertTrue(draft.missing(两顿).stream().noneMatch(DrugCourseDraft.SLOTS::contains),
                "凑够了就停，不再追着问中午和睡前吃不吃");
    }

    @Test
    void 隔天吃一次_只问一顿() {
        Map<String, Object> 一顿 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "两天吃一次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES);
        assertTrue(draft.missing(一顿).stream().noneMatch(DrugCourseDraft.SLOTS::contains),
                "「两天吃一次」的「两」是间隔、不是一天两顿——问了两顿就等于让他一天吃两次");
    }

    // ── ③ 凑不够就不排 ──────────────────────────────────────────────────────

    @Test
    void 一天两次只凑到一顿_算缺了就不办() {
        // 四顿全表了态、只点下一顿 → 凑不够
        Map<String, Object> 差一顿 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.NOON, DrugCourseDraft.NO,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.NO,
                DrugBoxSlotParser.BEFORE_BED, DrugCourseDraft.NO);
        assertTrue(draft.blocking(差一顿).contains(DrugCourseDraft.SLOT_SLOTS_NEEDED),
                "哪几顿缺着就不该排——排了他会被少提醒一顿，而他不认字、不会改");
        assertTrue(draft.missing(差一顿).contains(DrugCourseDraft.SLOT_DOSAGE),
                "用量该问，但它不算「不问就办不成」");
    }

    @Test
    void 用量不算缺了就不办() {
        Map<String, Object> 只差用量 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14), DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES);
        assertTrue(draft.blocking(只差用量).isEmpty(),
                "药箱里「怎么吃」本来就允许空着，答不出一片还是两片不该把整段疗程退掉");
    }

    // ── ④ 重复答 ────────────────────────────────────────────────────────────

    @Test
    void 又说了一遍刚说过的早上_算重复答() {
        Map<String, Object> 答前 = args(DrugCourseDraft.SLOT_FREQ, "每日三次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES);
        Map<String, Object> 答后 = draft.merge(答前, "早上");
        assertTrue(draft.repeatedAnswer(答前, 答后, DrugBoxSlotParser.NOON),
                "他重复说了一遍已经记下的那顿，系统要提醒他一句、接着问剩下的");
        assertEquals("早上您刚刚说过了，剩下两顿呢——中午、晚上、睡前。",
                draft.repeatAnswerQuestion(DrugBoxSlotParser.NOON, 答后, "早上"));
    }

    @Test
    void 第一次答早上不算重复() {
        Map<String, Object> 答前 = args(DrugCourseDraft.SLOT_FREQ, "每日三次");
        Map<String, Object> 答后 = draft.merge(答前, "早上");
        assertFalse(draft.repeatedAnswer(答前, 答后, DrugBoxSlotParser.MORNING),
                "还没记下任何一顿时，任何一句都不是「重复」");
        assertEquals(DrugCourseDraft.YES, 答后.get(DrugBoxSlotParser.MORNING));
    }

    @Test
    void 重复答不占用日期那一类槽位() {
        Map<String, Object> 答前 = args(DrugCourseDraft.SLOT_START, day(1));
        Map<String, Object> 答后 = draft.merge(答前, "明天");
        assertFalse(draft.repeatedAnswer(答前, 答后, DrugCourseDraft.SLOT_START),
                "改口说同一个日子是「改口」，不该被拦——只有凑个数的时段槽才有这回事");
    }

    // ── ⑤ 次数与顿数对不上 ──────────────────────────────────────────────────

    @Test
    void 说一天两次却点三顿_当面问到底哪两顿() {
        Map<String, Object> 三顿 = args(DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.NOON, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES);
        Map<String, Object> 合并 = draft.merge(三顿, "都吃");
        assertEquals(Boolean.TRUE, 合并.get(DrugCourseDraft.RECONCILE_FLAG),
                "他自己矛盾了，不该由系统挑一头");
        assertTrue(draft.missing(合并).contains(DrugCourseDraft.SLOT_RECONCILE));
        assertTrue(draft.blocking(合并).contains(DrugCourseDraft.SLOT_RECONCILE));
        assertTrue(draft.questionFor(DrugCourseDraft.SLOT_RECONCILE, 合并).contains("到底哪两顿"));
    }

    @Test
    void 重选之后对上数_标记摘掉() {
        Map<String, Object> 合并 = draft.merge(
                args(DrugCourseDraft.SLOT_FREQ, "每日两次",
                        DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                        DrugBoxSlotParser.NOON, DrugCourseDraft.YES,
                        DrugBoxSlotParser.EVENING, DrugCourseDraft.YES),
                "都吃");
        Map<String, Object> 重选 = draft.merge(合并, "早上和晚上");

        assertNull(重选.get(DrugCourseDraft.RECONCILE_FLAG));
        assertEquals(DrugCourseDraft.YES, 重选.get(DrugBoxSlotParser.MORNING));
        assertEquals(DrugCourseDraft.YES, 重选.get(DrugBoxSlotParser.EVENING));
        assertEquals(DrugCourseDraft.NO, 重选.get(DrugBoxSlotParser.NOON),
                "他刚在对「到底哪几顿」做取舍，没点到的那顿就是不吃了");
        assertFalse(draft.missing(重选).contains(DrugCourseDraft.SLOT_RECONCILE));
    }

    // ── ⑥ 拒排 ──────────────────────────────────────────────────────────────

    @Test
    void 说先备着_整件事收尾且不说没办成() {
        Map<String, Object> 合并 = draft.merge(Map.of(), "先备着，先不吃");
        assertEquals(DrugCourseDraft.DECLINE, 合并.get(DrugCourseDraft.SLOT_START));
        assertTrue(draft.missing(合并).isEmpty(), "收尾之后一项都不再问");
        assertTrue(draft.blocking(合并).isEmpty(),
                "「不排了」不是「没办成」，绝不能走放弃那条路再说一句我没办成");
        assertTrue(draft.looksLikeAnswer("先备着"),
                "这是一句答复，不是答非所问——判错了会反复追问同一句");
    }

    @Test
    void 拒排之后改口_追问照常继续() {
        Map<String, Object> 拒排 = draft.merge(Map.of(), "暂时不吃");
        Map<String, Object> 改口 = draft.merge(拒排, "那还是从明天开始吧");
        assertEquals(day(1), 改口.get(DrugCourseDraft.SLOT_START));
        assertFalse(draft.missing(改口).isEmpty(), "改了口就该接着问吃到哪天");
    }

    /**
     * 「晚上不用排」说的是<b>那一顿</b>不吃，不是整件事不排。
     * <p>
     * 词表里的「不用排」两种句子里都出现，混成一条的后果是：他答一句「晚上不吃」，
     * 整个疗程被丢掉，而他刚说的只是少一顿。
     */
    @Test
    void 点了名的顿说不吃_不算整件事不排() {
        assertFalse(DrugCourseDraft.declined("晚上不用排"));
        assertTrue(DrugCourseDraft.declined("这个先不用排"));
    }

    // ── 吃到哪天：一直吃 / 说时长 ───────────────────────────────────────────

    @Test
    void 说一直吃_没有结束的日子() {
        Map<String, Object> 合并 = draft.merge(args(DrugCourseDraft.SLOT_START, day(1)), "一直吃");
        assertEquals(DrugCourseDraft.FOREVER, 合并.get(DrugCourseDraft.SLOT_END));
    }

    /**
     * 「吃两周」是时长，要跟着起始日算成止日（含开始那天，所以是 +13）。
     * <p>
     * 算错一天的表现是"少提醒一天"或"多提醒一天"，而老人只会以为疗程结束了——
     * 他不会去数日历。
     */
    @Test
    void 说吃两周_算成止日() {
        Map<String, Object> 合并 = draft.merge(args(DrugCourseDraft.SLOT_START, day(1)), "吃两周");
        assertEquals(day(14), 合并.get(DrugCourseDraft.SLOT_END));

        // 先说时长、后说起始日，也要跟着起日重算
        Map<String, Object> 先时长 = draft.merge(Map.of(), "吃两周");
        Map<String, Object> 再起日 = draft.merge(先时长, "从明天开始");
        assertEquals(day(14), 再起日.get(DrugCourseDraft.SLOT_END));
    }

    @Test
    void 一次说全_日期和时长都接得住() {
        Map<String, Object> 合并 = draft.merge(Map.of(),
                "从明天起吃两周，一天两次，早上晚上，一次吃一片");
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_START));
        assertEquals(day(14), 合并.get(DrugCourseDraft.SLOT_END),
                "「从明天起吃两周」里的「明天」是开始那天，绝不能被当成止日——"
                        + "那样疗程会被压成一天，而老人说的是一整个疗程");
        assertEquals("每日两次", 合并.get(DrugCourseDraft.SLOT_FREQ));
        assertEquals(DrugCourseDraft.YES, 合并.get(DrugBoxSlotParser.MORNING));
        assertEquals(DrugCourseDraft.YES, 合并.get(DrugBoxSlotParser.EVENING));
        assertTrue(draft.missing(合并).isEmpty(), "一口气说完的，一句都不用再问");
    }

    // ── 追问话术 ────────────────────────────────────────────────────────────

    @Test
    void 问一天几次_要把隔天吃一次这条出路说出来() {
        Map<String, Object> 差频率 = args(DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14));
        String 问 = draft.questionFor(DrugCourseDraft.SLOT_FREQ, 差频率);
        assertTrue(问.contains("隔天吃一次"),
                "他答不出「一天几次」时得有话可说，否则只能沉默、然后被当成答非所问");
    }

    @Test
    void 问哪几顿_要把四个时段念全() {
        String 问 = draft.questionFor(DrugBoxSlotParser.MORNING,
                args(DrugCourseDraft.SLOT_FREQ, "每日两次"));
        assertTrue(问.contains("早上"));
        assertTrue(问.contains("中午"));
        assertTrue(问.contains("晚上"));
        assertTrue(问.contains("睡前"));
    }

    // ── 回念 ────────────────────────────────────────────────────────────────

    @Test
    void 回念要把五样一次念全() {
        String 话 = DrugCourseDraft.confirmQuestion(args("drugName", "阿司匹林肠溶片",
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(14),
                DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES,
                DrugCourseDraft.SLOT_DOSAGE, "一片"));
        assertTrue(话.contains("阿司匹林肠溶片"), "得说清是哪一盒");
        assertTrue(话.contains("就是明天"), "日子要念到他能对上「明天」");
        assertTrue(话.contains("每日两次"));
        assertTrue(话.contains("早上、晚上"), "念清我记的是哪几顿");
        assertTrue(话.contains("一次一片"));
    }

    /**
     * 收场话必须有明确否定，并且把出路说给他听。
     * <p>
     * 他以为排上了却等不到响声，比明说没排更糟；而光说「没办成」他又不知道该说什么。
     */
    @Test
    void 收场话要说清没排_并给出路() {
        assertTrue(draft.giveUpMessage().contains("先不排"));
        assertTrue(draft.giveUpMessage().contains("一天两次"),
                "得给个能照着说的例子，否则他只能干着急");
    }

    // ── 「一直吃」要当面核一次（#51 真机 e2e 挖出，2026-09-24） ────────────────
    //
    // 真机实测：老人说「医生说这盒药先吃两个星期」，模型第一轮就把止日填成了 forever，
    // 草稿见止日不缺便跳过第 2 步 —— 最后念给他听的是「一直吃」，两个星期一个字没剩下。
    // 排成一直吃的后果是药吃完了还在提醒、该停的日子没人告诉他。

    @Test
    void 止日是一直吃但老人没认过_要问一次() {
        List<String> miss = draft.missing(args(
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, DrugCourseDraft.FOREVER));
        assertTrue(miss.contains(DrugCourseDraft.SLOT_END_CONFIRM),
                "模型替他填的「一直吃」不能就这么算数，实际: " + miss);
    }

    @Test
    void 他自己说过一直吃_就不再问了() {
        // 走一遍 merge：他答「一直吃」= 他自己认过
        Map<String, Object> merged = draft.merge(
                args(DrugCourseDraft.SLOT_START, day(1)),
                "一直吃", DrugCourseDraft.SLOT_END_CONFIRM);
        assertFalse(draft.missing(merged).contains(DrugCourseDraft.SLOT_END_CONFIRM),
                "他已经点头了，别再问第二遍");
    }

    @Test
    void 他改口说时长_止日按时长重算且不再问() {
        // 「对」之后又说「吃两个星期」的情形：时长要盖掉 forever
        Map<String, Object> merged = draft.merge(
                args(DrugCourseDraft.SLOT_START, day(1),
                        DrugCourseDraft.SLOT_END, DrugCourseDraft.FOREVER),
                "吃两个星期", DrugCourseDraft.SLOT_END_CONFIRM);
        assertEquals(day(14), merged.get(DrugCourseDraft.SLOT_END),
                "「两个星期」= 14 天，含开始那天，实际: " + merged.get(DrugCourseDraft.SLOT_END));
        assertFalse(draft.missing(merged).contains(DrugCourseDraft.SLOT_END_CONFIRM));
    }

    @Test
    void 他答对_就算认下了一直吃() {
        Map<String, Object> merged = draft.merge(
                args(DrugCourseDraft.SLOT_START, day(1),
                        DrugCourseDraft.SLOT_END, DrugCourseDraft.FOREVER),
                "对", DrugCourseDraft.SLOT_END_CONFIRM);
        assertEquals(DrugCourseDraft.FOREVER, merged.get(DrugCourseDraft.SLOT_END));
        assertFalse(draft.missing(merged).contains(DrugCourseDraft.SLOT_END_CONFIRM));
    }

    @Test
    void 止日是个具体日子_不额外多问这一句() {
        // 具体的日子在回念那一遍里念得清清楚楚，他听得出对错，不必再单问一次
        assertFalse(draft.missing(args(
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, day(13))).contains(DrugCourseDraft.SLOT_END_CONFIRM));
    }

    @Test
    void 这一问把两条出路摆出来_但不许再举时长的例子() {
        String 问 = draft.questionFor(DrugCourseDraft.SLOT_END_CONFIRM, args("drugName", "阿司匹林"));
        assertTrue(问.contains("一直吃"), "要让他听出系统记的是一直吃，实际: " + 问);
        assertTrue(问.contains("哪一天"), "要把另一条出路（到某一天为止）摆出来，"
                + "否则他答不出「那是多久」、只会顺着说「对」，实际: " + 问);
        // ⚠️ 反倒要钉住「例子不许再出现」（2026-09-26 少爷拍板撤掉）：
        // 原话术举的是「比如说『吃两个星期』」，老人照着那句抄回来时会被
        // 「像不像在答题」那道判据判成"没听清"、连错三次整件疗程作废（真机实测）。
        // **举例子等于把老人往坑里引**，所以撤掉；他自己想到说时长照样接得住。
        assertFalse(问.contains("两个星期") || 问.contains("比如说"),
                "不许再举时长的例子：举了老人就会照着说，实际: " + 问);
    }

    @Test
    void 吃两个星期_在止日那一问上算答() {
        // ⚠️ 时长仍然**不进** looksLikeAnswer（那条全局判据管的是"这句像不像在补答"，
        // 认了它、而他答的又不是刚问的那一问时，会走到「该问的都问过了 → 放弃」那条路）。
        // 他能被接住，靠的是 VoiceCommandService 那道闸**取或**：
        // 「答的就是刚问那一项」本身就足够 —— 见
        // VoiceCommandServiceTest#止日那一问他答时长_要接住不能当没听清。
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_END_CONFIRM, "吃两个星期"));
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_END_CONFIRM, "吃一个月"));
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_END_CONFIRM, "一直吃"));
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_END_CONFIRM, "对"), "点头也算认下了");
    }

    // ── 起止日合成那一问：说一个时间 vs 说两个时间（2026-09-26 少爷拍板 (b)）────
    //
    //  这一问问的是「从哪天开始吃、吃到哪天」。老人只答一个日子词（「明天」）时，
    //  他多半只在答**开始那天**；顺手把它也当止日，整个疗程就压成一天（真机踩过：
    //  他说「明天」，日历上只铺了明天那一天，而他以为排的是一段）。
    //  唯一的例外：他自己说了「就 / 只 / 光 / 仅」——那才是"我就那一天"。

    @Test
    void 起止日合成那一问_光杆一个日子词只当开始日() {
        Map<String, Object> 合并 = draft.merge(Map.of(), "明天", DrugCourseDraft.GROUP_DATES);
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_START), "「明天」是开始那天");
        assertNull(合并.get(DrugCourseDraft.SLOT_END),
                "不能顺手也当止日 —— 那会把整个疗程压成一天");
    }

    @Test
    void 起止日合成那一问_说了就才是只有那一天() {
        Map<String, Object> 合并 = draft.merge(Map.of(), "就明天", DrugCourseDraft.GROUP_DATES);
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_START));
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_END),
                "他说「就明天」= 就那一天，止日就该记成同一天");
    }

    @Test
    void 起止日合成那一问_一口气说两个时间两半都收() {
        LocalDate 止 = TODAY.plusDays(5);
        String 说法 = "今天到" + 止.getMonthValue() + "月" + 止.getDayOfMonth() + "号";
        Map<String, Object> 合并 = draft.merge(Map.of(), 说法, DrugCourseDraft.GROUP_DATES);
        assertEquals(TODAY.toString(), 合并.get(DrugCourseDraft.SLOT_START),
                "「今天」是开始那天（不能被后面的日子抢走）");
        assertEquals(止.toString(), 合并.get(DrugCourseDraft.SLOT_END));
    }

    @Test
    void 就从明天开始不能把止日也填成明天() {
        Map<String, Object> 合并 = draft.merge(Map.of(), "就从明天开始", DrugCourseDraft.GROUP_DATES);
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_START));
        assertNull(合并.get(DrugCourseDraft.SLOT_END), "他说的是「从…开始」，止日还没说");
    }

    // ── 只排一天：确认时必须当面认一次（少爷 2026-09-26）─────────────────────

    @Test
    void 只排一天_确认话术要当面说清只有那一天() {
        String 话 = DrugCourseDraft.confirmQuestion(args("drugName", "索密痛",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(1)));
        assertTrue(话.contains("只帮您排"),
                "只排一天最容易被听漏（他以为排的是一段），必须单独认一次。实际: " + 话);
        assertTrue(话.contains("这一天"),
                "要把那个日子单独再说一遍，别让他回头去对前面那串长句。实际: " + 话);
    }

    @Test
    void 排的是一段日子_确认话术不掺那句只说一天() {
        String 话 = DrugCourseDraft.confirmQuestion(args("drugName", "索密痛",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(6)));
        assertFalse(话.contains("只帮您排"), "排的是一段，别吓他。实际: " + 话);
    }

    // ── 他本人说了止日 ⇒ 必须盖掉模型替他填的「一直吃」（2026-09-26 真机，少爷让修）──

    @Test
    void 他明说了吃到哪天_要盖掉预填的一直吃() {
        // 真机踩的：批量第一味答「从明天开始，吃到10月8号」，而那一问问的是**起日**
        // ⇒ 止日沿用模型预填的「一直吃」⇒ 日历铺满 300 天、止日落到 2027-07-23，
        //    他说的 10月8号一个字都没剩下。
        //
        // ⚠️ 期望值必须按**今天**推算，不能写死某个日子（2026-10-26 修）。
        // 原来写死 "2026-10-08"：一到 10 月 9 日，「10月8号」就滚到明年，
        // 这条测试天天红到次年 10 月 8 日 —— 而它要守的只是
        // 「他本人说的止日盖掉了预填的一直吃」，跟具体哪一年无关。
        LocalDate spoken = LocalDate.of(TODAY.getYear(), 10, 8);
        if (!spoken.isAfter(TODAY)) {
            spoken = spoken.plusYears(1);
        }
        Map<String, Object> 已有 = Map.of(DrugCourseDraft.SLOT_END, DrugCourseDraft.FOREVER);
        Map<String, Object> 合并 = draft.merge(已有, "从明天开始，吃到10月8号",
                DrugCourseDraft.SLOT_START);
        assertEquals(spoken.toString(), 合并.get(DrugCourseDraft.SLOT_END),
                "他本人说的那天才算数，不能被「一直吃」吃掉。实际: " + 合并.get(DrugCourseDraft.SLOT_END));
    }

    // ── 止日远到离谱：核对时必须把「明年」和后果说出来（2026-10-26 少爷拍板 A）──

    @Test
    void 止日跨年时_核对要说清明年的日子和后果() {
        // 他今天说「吃到10月8号」而今天是 10 月 26 日 ⇒ 解析成明年，差将近一年。
        // 原来核对只念「排到10月8号」，他听完点头，日历就铺了一整年 —— 他听不出异样。
        Map<String, Object> args = args(
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, TODAY.plusDays(300).toString());
        String question = DrugCourseDraft.confirmQuestion(args);

        assertTrue(question.contains("大概10个月") || question.contains("快一年"),
                "远日子要把'吃多久'说出来，实际: " + question);
        assertTrue(question.contains("记错了") && question.contains("还来得及"),
                "必须把出路说给他听（说个新日子），实际: " + question);
    }

    @Test
    void 正常疗程的核对_不多嘴() {
        // 两周的药加一句「您是不是记错了」＝ 每盒药都念一遍，他会当成耳旁风
        Map<String, Object> args = args(
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, TODAY.plusDays(14).toString());
        String question = DrugCourseDraft.confirmQuestion(args);

        assertFalse(question.contains("记错了"), "短疗程不该念这句，实际: " + question);
    }

    @Test
    void 止日跨年的核对_年份要念出来() {
        LocalDate nextYear = TODAY.plusYears(1);
        Map<String, Object> args = args(
                DrugCourseDraft.SLOT_START, day(1),
                DrugCourseDraft.SLOT_END, nextYear.toString());
        String question = DrugCourseDraft.confirmQuestion(args);

        assertTrue(question.contains("明年"),
                "跨年的日子只念「X月X号」他一定会以为是今年，实际: " + question);
    }

    @Test
    void 没提止日时_预填的一直吃不许被顺手改掉() {
        Map<String, Object> 已有 = Map.of(DrugCourseDraft.SLOT_END, DrugCourseDraft.FOREVER);
        Map<String, Object> 合并 = draft.merge(已有, "明天", DrugCourseDraft.SLOT_START);
        assertEquals(DrugCourseDraft.FOREVER, 合并.get(DrugCourseDraft.SLOT_END),
                "他没提止日，就不该顺手把「一直吃」改成别的");
    }

    @Test
    void 吃到这个月底_止日落在那个月的最后一天() {
        LocalDate 月底 = TODAY.withDayOfMonth(TODAY.lengthOfMonth());
        Map<String, Object> 合并 = draft.merge(Map.of(), "明天开始，吃到这个月底",
                DrugCourseDraft.GROUP_DATES);
        assertEquals(day(1), 合并.get(DrugCourseDraft.SLOT_START));
        assertEquals(月底.toString(), 合并.get(DrugCourseDraft.SLOT_END),
                "「月底」要认 —— 以前它一个数字都没有，六条日期判据全落空，"
                        + "系统会把「他明明说了止日」当成没说。实际: " + 合并.get(DrugCourseDraft.SLOT_END));
    }

    @Test
    void 点头那几句限长_长句里的字不算() {
        assertTrue(draft.confirmWord("对"));
        assertTrue(draft.confirmWord("是的"));
        assertFalse(draft.confirmWord("是不是这个药该停了"),
                "这是提问不是应答，长句里的「是」不该被算进去");
    }

    // ── ⑦ 三问的问法 + 现值预填（少爷 2026-09-26）─────────────────────────────
    //
    //  药箱里这盒本来就记着怎么吃时，问法要念着现值问「要不要改」——
    //  他真实的动作多是"只改一处"，从零问起等于让他把说过的话再说一遍。

    @Test
    void 两半都缺_第一问把起止日期合成一句() {
        String 问 = draft.questionFor(DrugCourseDraft.GROUP_DATES, args("drugName", "阿司匹林"));
        assertTrue(问.contains("从哪天开始吃"), "要把起日问出来，实际: " + 问);
        assertTrue(问.contains("吃到哪天"), "止日也要在同一句里问，实际: " + 问);
    }

    @Test
    void 两半都缺_第二问把频率用量合成一句() {
        String 问 = draft.questionFor(DrugCourseDraft.GROUP_RX, args("drugName", "阿司匹林"));
        assertTrue(问.contains("一天吃几次"), "实际: " + 问);
        assertTrue(问.contains("一次吃多少"), "实际: " + 问);
    }

    @Test
    void 有现值_第一问念着现值问要不要改() {
        Map<String, Object> 有现值 = args("drugName", "阿司匹林",
                DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_START_KEY, day(0),
                DrugCourseDraft.CUR_END_KEY, day(13));
        String 问 = draft.questionFor(DrugCourseDraft.GROUP_DATES, 有现值);
        assertTrue(问.contains("现在记的是从"), "得把现值念出来，实际: " + 问);
        assertTrue(问.contains("要改吗"), "要给他一个「不改」的出路，实际: " + 问);
        assertTrue(问.contains("就是今天"), "日子要念到他对得上，实际: " + 问);
    }

    @Test
    void 有现值_第二问念着频率用量问要不要改() {
        Map<String, Object> 有现值 = args("drugName", "阿司匹林",
                DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次",
                DrugCourseDraft.CUR_DOSAGE_KEY, "1片");
        String 问 = draft.questionFor(DrugCourseDraft.GROUP_RX, 有现值);
        assertTrue(问.contains("每日两次"), "实际: " + 问);
        assertTrue(问.contains("1片"), "实际: " + 问);
        assertTrue(问.contains("要改吗"), "实际: " + 问);
    }

    @Test
    void 答不改_把药箱现值抄进真槽位() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_START_KEY, day(0),
                DrugCourseDraft.CUR_END_KEY, day(13),
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次",
                DrugCourseDraft.CUR_DOSAGE_KEY, "1片",
                DrugCourseDraft.CUR_SLOTS_KEY, "morning,evening");
        Map<String, Object> 答后 = draft.merge(有现值, "不用改", DrugCourseDraft.GROUP_DATES);

        assertEquals(day(0), 答后.get(DrugCourseDraft.SLOT_START));
        assertEquals(day(13), 答后.get(DrugCourseDraft.SLOT_END));
        assertTrue(draft.missing(答后).stream().noneMatch(s -> DrugCourseDraft.SLOT_START.equals(s)
                        || DrugCourseDraft.SLOT_END.equals(s)),
                "第一问答完了，接下来该问第二问。实际还缺: " + draft.missing(答后));
    }

    @Test
    void 答不改_只抄他刚被问的那一问() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_START_KEY, day(0),
                DrugCourseDraft.CUR_END_KEY, day(13),
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次");
        Map<String, Object> 答后 = draft.merge(有现值, "不用改", DrugCourseDraft.GROUP_DATES);

        assertNull(答后.get(DrugCourseDraft.SLOT_FREQ),
                "第二问还没问过他——顺手把频率也填上等于替他默认一个没念过的值");
    }

    @Test
    void 改成明天开始吃_只改起日() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_START_KEY, day(0),
                DrugCourseDraft.CUR_END_KEY, day(13));
        Map<String, Object> 答后 = draft.merge(有现值, "改成明天开始吃", DrugCourseDraft.GROUP_DATES);

        assertEquals(day(1), 答后.get(DrugCourseDraft.SLOT_START), "少爷给的例子：单改起日");
        assertNotEquals(day(0), 答后.get(DrugCourseDraft.SLOT_START));
    }

    @Test
    void 改成一天三次_只改频率() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_FREQ_KEY, "每日一次",
                DrugCourseDraft.CUR_DOSAGE_KEY, "1片");
        Map<String, Object> 答后 = draft.merge(有现值, "改成一天三次", DrugCourseDraft.GROUP_RX);

        assertEquals("每日三次", 答后.get(DrugCourseDraft.SLOT_FREQ),
                "少爷要的就是这种单字段修改：他改哪一项，就只动那一项");
    }

    @Test
    void 改成一次两包_只改用量() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次",
                DrugCourseDraft.CUR_DOSAGE_KEY, "1片");
        Map<String, Object> 答后 = draft.merge(有现值, "改成一次两包", DrugCourseDraft.GROUP_RX);

        assertEquals("每日两次", 答后.get(DrugCourseDraft.SLOT_FREQ), "频率他没提，不该被改掉");
        assertEquals("2包", String.valueOf(答后.get(DrugCourseDraft.SLOT_DOSAGE)),
                "用量要改成两包（解析器把「两」归一成「2」）");
    }

    @Test
    void 没有现值时说不改_不算保持默认() {
        Map<String, Object> 答后 = draft.merge(args(), "不改", DrugCourseDraft.GROUP_DATES);
        assertNull(答后.get(DrugCourseDraft.SLOT_START),
                "从零排疗程时没有「现值」可保持——这句话不该凭空填一个没念过的值");
    }

    @Test
    void 哪几顿那一问答不改_把现值的顿抄上() {
        Map<String, Object> 有现值 = args(DrugCourseDraft.HAS_CUR_KEY, true,
                DrugCourseDraft.CUR_SLOTS_KEY, "morning,evening");
        Map<String, Object> 答后 = draft.merge(有现值, "不用改", DrugBoxSlotParser.MORNING);

        assertEquals(DrugCourseDraft.YES, 答后.get(DrugBoxSlotParser.MORNING));
        assertEquals(DrugCourseDraft.YES, 答后.get(DrugBoxSlotParser.EVENING));
    }

    @Test
    void 不改要能当成在答_不能被当成没听清() {
        assertTrue(draft.looksLikeAnswer("不改"), "这是答复，不是答非所问");
        assertTrue(draft.answersSlot(DrugCourseDraft.GROUP_DATES, "不改"));
        assertTrue(draft.answersSlot(DrugCourseDraft.GROUP_RX, "不用改"));
        assertTrue(draft.isKeepAnswer("就这样", DrugCourseDraft.GROUP_DATES));
        assertFalse(draft.isKeepAnswer("就这样", DrugCourseDraft.SLOT_RECONCILE),
                "「到底哪两顿」没有「保持现状」这个出路：现状本身自相矛盾");
    }

    // ── ⑧ 「日历里已经有安排了，要不要改」（少爷 2026-09-26）──────────────────

    @Test
    void 日历里已有安排_先只问要不要改() {
        List<String> 缺 = draft.missing(args(DrugCourseDraft.EXISTING_KEY, true));
        assertEquals(List.of(DrugCourseDraft.SLOT_MODIFY_CONFIRM), 缺,
                "他要改才进三问、不改就什么都不动——所以先只问这一句，别把三问一起倒出来");
    }

    @Test
    void 要改那一问_药名两个都念() {
        Map<String, Object> 参数 = args("drugName", "阿司匹林",
                DrugCourseDraft.DRUG_DISPLAY_KEY, "阿司匹林肠溶片");
        String 问 = draft.questionFor(DrugCourseDraft.SLOT_MODIFY_CONFIRM, 参数);
        assertTrue(问.contains("阿司匹林"), "他说的那个名字要念，实际: " + 问);
        assertTrue(问.contains("阿司匹林肠溶片"), "药品库的规范名也要念，实际: " + 问);
        assertTrue(问.contains("修改"), "实际: " + 问);
    }

    @Test
    void 答不改_一个字都不动且不再问() {
        Map<String, Object> 合并 = draft.merge(args(DrugCourseDraft.EXISTING_KEY, true), "不用改了",
                DrugCourseDraft.SLOT_MODIFY_CONFIRM);
        assertEquals(DrugCourseDraft.KEEP, 合并.get(DrugCourseDraft.SLOT_START));
        assertTrue(draft.missing(合并).isEmpty(), "收了尾就不再问");
        assertTrue(draft.blocking(合并).isEmpty(),
                "「不动它」不是「没办成」，绝不能走放弃那条路再说一句没办成");
    }

    @Test
    void 答要改_才进三问() {
        Map<String, Object> 合并 = draft.merge(args(DrugCourseDraft.EXISTING_KEY, true), "要改",
                DrugCourseDraft.SLOT_MODIFY_CONFIRM);
        assertFalse(合并.containsKey(DrugCourseDraft.SLOT_START),
                "只是点了头、还没说新值——起日不该凭空冒出一个值来");
        List<String> 缺 = draft.missing(合并);
        assertFalse(缺.contains(DrugCourseDraft.SLOT_MODIFY_CONFIRM), "已经答过了，别再问第二遍");
        assertTrue(缺.contains(DrugCourseDraft.SLOT_START), "这才开始问第一问（起止日期）");
    }

    @Test
    void 直接说新吃法_也算要改() {
        Map<String, Object> 合并 = draft.merge(args(DrugCourseDraft.EXISTING_KEY, true),
                "改成明天开始吃", DrugCourseDraft.SLOT_MODIFY_CONFIRM);
        assertFalse(draft.missing(合并).contains(DrugCourseDraft.SLOT_MODIFY_CONFIRM),
                "他没说「要改」三个字，可他答的就是新吃法——卡在这一句上他就一直过不去");
    }

    @Test
    void 要改与不改都要能当成在答() {
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_MODIFY_CONFIRM, "不用改"));
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_MODIFY_CONFIRM, "要改"));
        assertTrue(draft.looksLikeAnswer("不改"), "这是答复，不是答非所问");
    }

    @Test
    void 不改之后的收尾话要把现值念一遍() {
        String 话 = DrugCourseDraft.keepMessage(args("drugName", "阿司匹林",
                DrugCourseDraft.CUR_START_KEY, day(0),
                DrugCourseDraft.CUR_END_KEY, day(13),
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次",
                DrugCourseDraft.CUR_SLOTS_KEY, "morning,evening",
                DrugCourseDraft.CUR_DOSAGE_KEY, "1片"));
        assertTrue(话.contains("阿司匹林"), "得说清是哪一盒，实际: " + 话);
        assertTrue(话.contains("就是今天"), "现值要念到他对得上，实际: " + 话);
        assertTrue(话.contains("每日两次"), "实际: " + 话);
        assertTrue(话.contains("早上、晚上"), "实际: " + 话);
        assertTrue(话.contains("一次1片"), "实际: " + 话);
    }

    // ── ⑨ 一句话说了好几味药（少爷 2026-09-26，任务 98）─────────────────────
    //
    //  老人常常一口气报三味药。那时的顺序是：先把认到的那几味<b>整段念一遍</b>核一次
    //  （「您说的是 A、B、C，这三样都要加吗？」），他点头之后才<b>逐味</b>走三问，
    //  每味各自回念、各自点头、各自落库。要守住三条：
    //    ① 点头之前一问都不许往下走（认错了药就要白问三轮）；
    //    ② 换味时上一味的答案必须清干净（否则第二味会带着第一味的吃法自动排上）；
    //    ③ 只剩一味时不再接话（那是最后一味，办完就收尾）。

    /** 一句话报了三味药时，入口写下来的那几样东西 */
    private static Map<String, Object> 三味药清单() {
        List<String> 清单 = List.of("阿司匹林", "氨氯地平", "二甲双胍");
        return args(DrugCourseDraft.DRUG_LIST_KEY, List.copyOf(清单),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(清单),
                "drugName", 清单.get(0));
    }

    @Test
    void 一句话说三味药_先只问一句都要加吗() {
        assertEquals(List.of(DrugCourseDraft.SLOT_DRUG_LIST), draft.missing(三味药清单()),
                "点头之前一问都不许往下走：认错一味就要白问三轮");
        String 问 = draft.questionFor(DrugCourseDraft.SLOT_DRUG_LIST, 三味药清单());
        for (String 名 : List.of("阿司匹林", "氨氯地平", "二甲双胍")) {
            assertTrue(问.contains(名), "念清单要把认到的每一味都念出来，漏一味他就核不全。实际: " + 问);
        }
        assertTrue(问.contains("三样都要加吗"), "实际: " + 问);
    }

    @Test
    void 答都要_才轮到三问的第一问() {
        Map<String, Object> 合并 = draft.merge(三味药清单(), "都要", DrugCourseDraft.SLOT_DRUG_LIST);
        assertFalse(draft.missing(合并).contains(DrugCourseDraft.SLOT_DRUG_LIST), "答过了就别再问");
        assertEquals(DrugCourseDraft.GROUP_DATES, draft.nextSlot(合并, List.of()),
                "点头之后才进三问，且问的是队首那一味（起止日期）");
        assertEquals("阿司匹林", 合并.get("drugName"), "第一味上台，别把主语漏了");
    }

    @Test
    void 答不加_整批一个字都不动() {
        Map<String, Object> 合并 = draft.merge(三味药清单(), "不加了", DrugCourseDraft.SLOT_DRUG_LIST);
        assertEquals(DrugCourseDraft.DECLINE, 合并.get(DrugCourseDraft.SLOT_START),
                "「不加」走的是既有的拒排收尾那条路：起日占上 DECLINE，整条追问当场收尾");
        assertTrue(draft.missing(合并).isEmpty(), "收了尾就不再问");
        assertTrue(draft.blocking(合并).isEmpty(),
                "「不加」是一件办成了的别的事，绝不能走放弃那条路再说一句没办成");
    }

    @Test
    void 答我再想想_既不算都加也不算不加_那一问原样再念() {
        String 原话 = "嗯……我再想想";
        assertFalse(draft.answersSlot(DrugCourseDraft.SLOT_DRUG_LIST, 原话),
                "没想好不是答复——他要是一句「我再想想」被当成「都加」，系统就一项一项问下去了");
        assertFalse(draft.looksLikeAnswer(原话), "判成不像在答 → 流程把那一问原样重念，半成品留着等他");
        assertFalse(draft.batchYes(原话), "带「嗯」也不算点头（见 HESITATE_WORDS）");
    }

    @Test
    void 不加要压过都要_不是里也有个是() {
        assertTrue(draft.batchNo("不是"), "先判「不加」再判点头，「不是」里也含一个「是」");
        assertFalse(draft.batchYes("不是"));
        assertTrue(draft.batchYes("都要"));
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_DRUG_LIST, "好"), "是/否题上「好」就是点头");
        assertTrue(draft.answersSlot(DrugCourseDraft.SLOT_DRUG_LIST, "都加吧"));
    }

    @Test
    void 只说一味药_不走清单那一问() {
        Map<String, Object> 一味 = args(DrugCourseDraft.DRUG_LIST_KEY, List.of("阿司匹林"),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(List.of("阿司匹林")),
                "drugName", "阿司匹林");
        assertFalse(DrugCourseDraft.isBatch(一味), "一味药就照原有的单药三问走，别凭空多问一句");
        assertEquals(DrugCourseDraft.SLOT_START, draft.missing(一味).get(0));
    }

    @Test
    void 换下一味_把上一味的三问槽位和现值全清干净() {
        Map<String, Object> 上一味答完 = args(DrugCourseDraft.DRUG_LIST_KEY,
                List.of("阿司匹林", "氨氯地平", "二甲双胍"),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(
                        List.of("阿司匹林", "氨氯地平", "二甲双胍")),
                DrugCourseDraft.LIST_ACK_KEY, true,
                "drugName", "阿司匹林",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(14),
                DrugCourseDraft.SLOT_FREQ, "每日两次", DrugCourseDraft.SLOT_DOSAGE, "一片",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES,
                DrugCourseDraft.CUR_FREQ_KEY, "每日两次",
                DrugCourseDraft.HAS_CUR_KEY, true);
        Map<String, Object> 换过 = DrugCourseDraft.advanceToNextDrug(上一味答完);

        assertEquals("氨氯地平", 换过.get("drugName"), "队首往后挪一味");
        assertEquals(List.of("氨氯地平", "二甲双胍"), 换过.get(DrugCourseDraft.QUEUE_KEY));
        for (String 键 : List.of(DrugCourseDraft.SLOT_START, DrugCourseDraft.SLOT_END,
                DrugCourseDraft.SLOT_FREQ, DrugCourseDraft.SLOT_DOSAGE,
                DrugBoxSlotParser.MORNING, DrugBoxSlotParser.EVENING,
                DrugCourseDraft.CUR_FREQ_KEY, DrugCourseDraft.HAS_CUR_KEY)) {
            assertFalse(换过.containsKey(键), "上一味的答案漏给下一味，第二味会带着第一味的吃法自动排上，"
                    + "错的是药与用量的对应关系，他根本听不出来。漏下来的键: " + 键);
        }
        assertEquals(Boolean.TRUE, 换过.get(DrugCourseDraft.LIST_ACK_KEY),
                "他对「这几样都要加」的那次点头是对整批的授权，不该在第二味上重问一遍");
        assertEquals(DrugCourseDraft.GROUP_DATES, draft.nextSlot(换过, List.of()), "换了味，三问从头问起");
    }

    @Test
    void 只剩最后一味_不再接下一味() {
        Map<String, Object> 最后一味 = args(DrugCourseDraft.DRUG_LIST_KEY,
                List.of("阿司匹林", "氨氯地平", "二甲双胍"),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(List.of("二甲双胍")),
                "drugName", "二甲双胍");
        assertFalse(DrugCourseDraft.hasBatchQueue(最后一味),
                "队里只剩一味 = 这是最后一味，办完就该收尾，别再造一句问话出来");
        assertTrue(DrugCourseDraft.hasBatchQueue(三味药清单()),
                "队首就是正在问的这一味：三味在队里 = 办完一味还有一味要接");
    }

    @Test
    void 整批的回念里要说清这是第几样() {
        String 第一样 = DrugCourseDraft.confirmQuestion(args("drugName", "阿司匹林",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(14),
                DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES,
                DrugCourseDraft.DRUG_LIST_KEY, List.of("阿司匹林", "氨氯地平", "二甲双胍"),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(
                        List.of("阿司匹林", "氨氯地平", "二甲双胍"))));
        assertTrue(第一样.contains("三样里的第一样"),
                "三遍回念中间他最容易失位，句尾要说清办到第几样了。实际: " + 第一样);

        String 第二样 = DrugCourseDraft.confirmQuestion(args("drugName", "氨氯地平",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(14),
                DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES,
                DrugCourseDraft.DRUG_LIST_KEY, List.of("阿司匹林", "氨氯地平", "二甲双胍"),
                DrugCourseDraft.QUEUE_KEY, new java.util.ArrayList<>(
                        List.of("氨氯地平", "二甲双胍"))));
        assertTrue(第二样.contains("三样里的第二样"), "实际: " + 第二样);
    }

    @Test
    void 单药的回念里不该冒出第几样() {
        String 话 = DrugCourseDraft.confirmQuestion(args("drugName", "阿司匹林",
                DrugCourseDraft.SLOT_START, day(1), DrugCourseDraft.SLOT_END, day(14),
                DrugCourseDraft.SLOT_FREQ, "每日两次",
                DrugBoxSlotParser.MORNING, DrugCourseDraft.YES,
                DrugBoxSlotParser.EVENING, DrugCourseDraft.YES));
        assertFalse(话.contains("样里的第"), "只说了一味药，念一句「这是三样里的第一样」他只会莫名其妙。实际: " + 话);
    }

    @Test
    void 清单那一问与要不要改那一问_都要透得到下一问() {
        // 这两问不属于三问里任何一组，而 nextSlot 是在 questionUnits 上选的——
        // 漏在它外面，nextSlot 就返回 null，追问流程照「缺的都问过了」收尾：
        // 他还没说要不要加，系统就念着"您是让我把「X」…，对吗"去转二次确认了
        assertEquals(DrugCourseDraft.SLOT_DRUG_LIST, draft.nextSlot(三味药清单(), List.of()),
                "「这几样都要加吗」必须真能问出来");
        assertEquals(DrugCourseDraft.SLOT_MODIFY_CONFIRM,
                draft.nextSlot(args(DrugCourseDraft.EXISTING_KEY, true), List.of()),
                "「日历里已有安排，要不要改」同一条：漏了它这一问在真机上一次都问不出来");
    }

    @Test
    void 光杆应声没带来新东西_算重复_半成品留着重问() {
        Map<String, Object> 参数 = args("drugName", "阿司匹林");
        assertTrue(draft.repeatedAnswer(参数, 参数, DrugCourseDraft.GROUP_DATES),
                "他说一句光杆「好」，一个字段都没落下来——该把那一问再念一遍，"
                        + "而不是「跳过它去问下一个」（跳过去，那一问的答案就永远没了）");
    }
}
