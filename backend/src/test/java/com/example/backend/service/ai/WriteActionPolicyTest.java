package com.example.backend.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写操作二次确认策略单测。
 * <p>
 * 这是「老人会不会被 AI 乱改数据」的最后一道闸门，所以判断标准要钉死：
 * 改数据且老人会因此被打扰 / 删数据 / 对外发消息 → 必须确认；
 * 只读的、幂等可撤销的 → 不要确认（否则老人每查一次都得点一次「好」，比不确认还烦）。
 */
class WriteActionPolicyTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 17, 9, 0);

    // ── 该不该确认 ──────────────────────────────────────────────────────────

    @Test
    void 建提醒_取消提醒_通知家属_都要确认() {
        assertTrue(WriteActionPolicy.requiresConfirmation("create_reminder", Map.of("content", "吃药")));
        assertTrue(WriteActionPolicy.requiresConfirmation("cancel_reminder", Map.of("reminderId", 1)));
        assertTrue(WriteActionPolicy.requiresConfirmation("notify_guardian", Map.of("message", "我头晕")));
    }

    @Test
    @DisplayName("记血压血糖一律先确认：一句话说全的也不能直接落库（少爷 2026-10-06 定）")
    void 记血压血糖一律先确认() {
        Map<String, Object> withNumbers = new LinkedHashMap<>();
        withNumbers.put("signType", "blood_pressure");
        withNumbers.put("systolic", 150);
        withNumbers.put("diastolic", 95);
        assertTrue(WriteActionPolicy.requiresConfirmation(VitalSignDraft.TOOL, withNumbers),
                "数齐了也要先念一遍让他点头 —— 不然「一句说完直接记、分几句说完要点头」两档不一致，"
                        + "说得最顺的那批人反而没有核对关卡");
    }

    @Test
    void 只读工具一律不需要确认() {
        assertFalse(WriteActionPolicy.requiresConfirmation("query_today_reminders", Map.of()));
        assertFalse(WriteActionPolicy.requiresConfirmation("query_medicine_box", Map.of()));
    }

    /**
     * ⚠️ 这条断言 2026-09-22 反过来了（#3）。
     * <p>
     * 旧判据是「建用药计划幂等且可撤销，不用确认」。幂等仍然成立，但它漏了两件事：
     * <ol>
     *   <li>它会往用药日历里真写行 —— 是写操作，与其它写操作同一条待遇；</li>
     *   <li><b>更关键</b>：没进这个集合的工具会被编排器（模型路径）直接执行，
     *       而「照药盒还是您自己说」那一问长在 {@code dispatch} 里 —— 不列进来，
     *       草稿那一层根本没机会问。实测（2026-09-22）：改完 #3 走模型路径仍回 executed，
     *       面板写着「已经帮您办好了」，而库里一行计划都没加。</li>
     * </ol>
     */
    @Test
    void 建用药计划要确认_否则编排器直接执行_那一问没机会问() {
        assertTrue(WriteActionPolicy.requiresConfirmation("create_medication_plan", Map.of()));
    }

    /**
     * <b>2026-09-22 少爷加的保险（#1）：销账一律先确认。</b>
     * <p>
     * 原来这里是「说了药名就放行」，理由是"再反问一遍多余"。实测出的事把这条推翻了：
     * 一天两顿的药，他说一句「阿司匹林我吃了」，系统静默把某一顿销了账，
     * 而<b>他从来没听说过系统记的是哪一顿</b> —— 销错了也无从发现。
     * <p>
     * 新口径：<b>写操作一律先确认，销账也不例外</b>。确认句会把「这一顿」念出来
     * （时段由 {@code AiToolServiceImpl#enrichMarkDoseTaken} 在确认前只读补上），
     * 他答「好」才落库。销哨兵 `t22-1` 也是按这条判的
     * （他说了时段一样要走到二次确认，他才有机会核一眼）。
     */
    @Test
    void 标记已服_一律先确认_好把这一顿念出来给他核() {
        assertTrue(WriteActionPolicy.requiresConfirmation("mark_dose_taken",
                        Map.of("drugName", "阿司匹林")),
                "一天两顿的药，不说哪一顿就销账，他听不出系统记的是早上还是晚上");
        assertTrue(WriteActionPolicy.requiresConfirmation("mark_dose_taken",
                        Map.of("drugName", "阿司匹林", "timeSlot", "evening")),
                "他说了哪一顿也要走到确认，那一句正是他核对的机会");
        assertTrue(WriteActionPolicy.requiresConfirmation("mark_dose_taken", Map.of()),
                "「我吃过了」可能是吃过饭了，也可能没说是哪种药，更必须先确认");
    }

    @Test
    void 标记这盒吃完了_一律先确认并念出是哪一盒() {
        // 歧义最大的一句：「降压药吃完了」既可能是「这顿吃了」也可能是「整盒没了」
        Map<String, Object> args = Map.of("drugName", "降压药");
        assertTrue(WriteActionPolicy.requiresConfirmation("finish_medicine_box", args));
        assertTrue(WriteActionPolicy.requiresConfirmation("finish_medicine_box", Map.of()),
                "连哪一盒都不知道时更不能自己动手");

        String spoken = WriteActionPolicy.describe("finish_medicine_box", args, NOW);
        assertTrue(spoken.contains("降压药"), "必须把药名念出来让他核，实际: " + spoken);
        assertTrue(spoken.contains("吃光"), "要照老人的话说「吃光了」，实际: " + spoken);

        String noName = WriteActionPolicy.describe("finish_medicine_box", Map.of(), NOW);
        assertFalse(noName.contains("这盒药这一盒"),
                "药名没抽出来时占位词不能原样套进话术，实际: " + noName);
    }

    @Test
    void 过期药扔了_一律先确认并念出是哪一盒() {
        Map<String, Object> args = Map.of("drugName", "阿司匹林片");
        assertTrue(WriteActionPolicy.requiresConfirmation("discard_expired_medicine", args));
        assertTrue(WriteActionPolicy.requiresConfirmation("discard_expired_medicine", Map.of()),
                "连哪一盒都不知道时更不能自己动手");

        String spoken = WriteActionPolicy.describe("discard_expired_medicine", args, NOW);
        assertTrue(spoken.contains("阿司匹林片"), "必须把药名念出来让他核，实际: " + spoken);
        assertTrue(spoken.contains("过期"), "要说明白动的是过期那盒，实际: " + spoken);

        String noName = WriteActionPolicy.describe("discard_expired_medicine", Map.of(), NOW);
        assertFalse(noName.contains("null"), "药名没抽出来时别念出 null，实际: " + noName);
    }

    @Test
    void 以后不吃了_一律先确认并说清是不再提醒() {
        Map<String, Object> args = Map.of("drugName", "阿司匹林片");
        assertTrue(WriteActionPolicy.requiresConfirmation("stop_medicine", args));
        assertTrue(WriteActionPolicy.requiresConfirmation("stop_medicine", Map.of()));

        String spoken = WriteActionPolicy.describe("stop_medicine", args, NOW);
        assertTrue(spoken.contains("阿司匹林片"), "必须把药名念出来让他核，实际: " + spoken);
        assertTrue(spoken.contains("不再提醒"), "要顺带说清以后不提醒了，实际: " + spoken);
    }

    @Test
    void 三种药箱操作的话术互不混用() {
        Map<String, Object> args = Map.of("drugName", "阿司匹林片");
        String finish = WriteActionPolicy.describe("finish_medicine_box", args, NOW);
        String discard = WriteActionPolicy.describe("discard_expired_medicine", args, NOW);
        String stop = WriteActionPolicy.describe("stop_medicine", args, NOW);
        assertEquals(3, java.util.Set.of(finish, discard, stop).size(),
                "三件事听错哪一件都会动错药箱，话术必须各说各的");
    }

    /**
     * 「我知道了」改成<b>要确认</b>（少爷 2026-10-29 拍板）。
     * <p>
     * 原来这条断言是反过来的，理由写得很实在：「反问『您确定您知道了吗』既没意义，
     * 又让他以为没说清」。那个顾虑现在仍然成立 —— 所以改的不是"要不要确认"，
     * 而是<b>确认句念什么</b>：念出"哪两类提醒、销掉之后今天不再念"，
     * 他答「好」时脑子里是有内容的，不是被问了句空话。
     * <p>
     * 为什么值得多这一句：它是 20 个工具里唯一<b>不改药品数据、却能让提醒从此不再响</b>的。
     * 一句被注入的话、或一句听岔的「我知道了」，就能让他今天再也听不到过期药和缺药提醒，
     * 而他自己毫无察觉（漏告知远比多告知严重）。
     */
    @Test
    void 我知道了_要确认_并且念清销掉的是哪两类提醒() {
        assertTrue(WriteActionPolicy.requiresConfirmation("acknowledge_alerts", Map.of()),
                "它是唯一「不动数据却能让提醒不再响」的工具，必须当面核一句");

        String spoken = WriteActionPolicy.describe("acknowledge_alerts", Map.of(), NOW);
        assertTrue(spoken.contains("药快吃完了") && spoken.contains("过期"),
                "要念清销掉的是过期/缺药这两类，实际: " + spoken);
        assertTrue(spoken.contains("不再念"), "要念清效果是今天不再念，实际: " + spoken);
        assertFalse(spoken.contains("所有提醒"),
                "不能说成「今天所有提醒都不念了」—— 吃药提醒是另一套，这句不动它，"
                        + "说错了他会以为今天不用吃药。实际: " + spoken);
        assertFalse(spoken.contains("<") || spoken.contains(">"),
                "这句要念出来（TTS），不许夹 HTML 标签，实际: " + spoken);
    }

    @Test
    void 参数缺失时按需要确认处理_宁可多问一句() {
        // 参数解析失败会变成空 Map，此时不能因为「看起来没有危险参数」就放行
        assertTrue(WriteActionPolicy.requiresConfirmation("create_reminder", Map.of()));
        assertTrue(WriteActionPolicy.requiresConfirmation("notify_guardian", Map.of()));
    }

    @Test
    void 空工具名_不需要确认不报错() {
        assertFalse(WriteActionPolicy.requiresConfirmation(null, Map.of()));
        assertFalse(WriteActionPolicy.requiresConfirmation("", Map.of()));
    }

    // ── 复述话术 ────────────────────────────────────────────────────────────

    @Test
    void 复述建提醒_三十分钟内要说清几分钟后() {
        String spoken = WriteActionPolicy.describe("create_reminder",
                Map.of("content", "吃降压药", "delayMinutes", 30), NOW);

        assertTrue(spoken.contains("30分钟后"), "短时间内的提醒要直接说几分钟后，实际: " + spoken);
        assertTrue(spoken.contains("吃降压药"), spoken);
        assertTrue(spoken.contains("9:30"), "还要把钟点念出来供老人核对，实际: " + spoken);
    }

    @Test
    void 复述建提醒_有绝对时刻时念时刻不念几分钟后() {
        // 规则层两个参数都给（delayMinutes=60 + absoluteTime=10:00）。
        // 从前念「59分钟后，也就是上午 10:00」——老人说的是「一个小时后」，
        // 念回去变成 59 分钟他会以为自己说错了；而这个 59 是"从这一秒起算"，
        // 和他说出口的那一刻必然差几十秒，永远对不上。
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃药");
        args.put("delayMinutes", 60);
        args.put("absoluteTime", "2026-09-17 10:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertFalse(spoken.contains("分钟后"), "有绝对时刻就该念时刻，别把老人说的「一个小时」改口，实际: " + spoken);
        assertTrue(spoken.contains("上午 10:00"), "时刻要念出来供他核对钟点，实际: " + spoken);
    }

    // ── 改「还剩多少」：必须念回算出来的新数字（2026-09-20）───────────────────

    @Test
    void 改数量_要确认() {
        assertTrue(WriteActionPolicy.requiresConfirmation("adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "deduct", "amount", 3)),
                "数字听岔了会一直错下去，而他自己看不见系统记的数");
    }

    @Test
    void 复述改数量_掉几颗要把新数字念回来() {
        // 老人唯一一次核对的机会就是这句：原来 20，掉 3，那就是 17
        String spoken = WriteActionPolicy.describe("adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "deduct", "amount", 3,
                        "currentRemaining", "20"), NOW);

        assertTrue(spoken.contains("原来剩 20"), spoken);
        assertTrue(spoken.contains("掉 3"), spoken);
        assertTrue(spoken.contains("还剩 17"), "新数字必须算出来念给他听，实际: " + spoken);
    }

    @Test
    void 复述改数量_原来剩多少没记清就不硬算() {
        String spoken = WriteActionPolicy.describe("adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "deduct", "amount", 3), NOW);

        assertFalse(spoken.contains("还剩"), "不知道原来有多少就减不出新数字，不能编，实际: " + spoken);
        assertTrue(spoken.contains("您数一下"), "那就请他数一下，正好接得住下一句，实际: " + spoken);
    }

    @Test
    void 复述改数量_清空要把代价说出来() {
        String spoken = WriteActionPolicy.describe("adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "clear"), NOW);

        assertTrue(spoken.contains("不再提醒您还剩多少"),
                "他换来的是什么必须明说，实际: " + spoken);
        assertTrue(spoken.contains("过期"), "过期的那条照常，也要说清，实际: " + spoken);
    }

    @Test
    void 复述改数量_自己数过的直接念那个数() {
        String spoken = WriteActionPolicy.describe("adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "set", "amount", 25), NOW);

        assertTrue(spoken.contains("25"), spoken);
        assertTrue(spoken.contains("您数过了"), spoken);
    }

    // ── 改药箱档案：这一轮改的每一项都要念出来（#3，2026-09-22）────────────────
    //
    // 少爷实测：说「把小柴胡颗粒改成一天吃两次，一次吃两包」，回话只有「已经改成每日两次」。
    // 一手根因在量词白名单（「包」没被认出来），这里盯的是另一端：
    // 老人唯一一次核对的机会就是这句复述。只要它把改的每一项都念全，
    // 「系统只听见了一部分」这件事他当场就能听出来、当场能补；念漏了，他就以为全改了。

    @Test
    void 复述改药箱_这一轮改的每一项都要念全_不许只念一部分() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "小柴胡颗粒");
        args.put("dosage", "2包");
        args.put("frequency", "每日两次");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("一次2包"), "用量必须念出来，实际: " + spoken);
        assertTrue(spoken.contains("每日两次"), "频率必须念出来，实际: " + spoken);
        assertTrue(spoken.contains("小柴胡颗粒"), "还要说清是哪一盒，实际: " + spoken);
    }

    @Test
    void 复述改药箱_有效期与总数也要念回来_那是他刚亲口答的() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "复方感冒灵颗粒");
        args.put("expiryDate", "2027-03-01");
        args.put("totalQuantity", "30");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("有效期到"), "实际: " + spoken);
        assertTrue(spoken.contains("2027"), "年份要念出来，实际: " + spoken);
        assertTrue(spoken.contains("一共 30"), "总数要念出来，实际: " + spoken);
    }

    /**
     * 总数要<b>连单位一起</b>念（2026-09-22 少爷加）。
     * <p>
     * 「一共 30」这句可以是 30 片、也可以是 30 盒，差好几倍；而执行回话里是带单位的
     * （「一共 30片」）。点头前他看不见是哪个量，等于没有核对的机会。
     * 数与单位由 {@code enrichForConfirmation} 确认前只读算好，放 {@code totalQuantitySpoken}。
     */
    @Test
    void 复述改药箱_总数要连单位一起念() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "复方感冒灵颗粒");
        args.put("totalQuantity", "30");
        args.put("totalQuantityUnit", "片");
        args.put(WriteActionPolicy.SPOKEN_TOTAL_KEY, "30片");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("一共 30片"), "这里少一个单位，他就得点头认一个看不出对错的数，实际: " + spoken);
    }

    /** 换算不出来（按盒说的、一盒装多少没查到）⇒ 老实退回裸数，不替他编一个他没说过的量词 */
    @Test
    void 复述改药箱_拿不到单位就退回裸数_不许把盒改口成片() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "复方感冒灵颗粒");
        args.put("totalQuantity", "2");
        args.put("totalQuantityUnit", "盒");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("一共 2"), "实际: " + spoken);
        assertFalse(spoken.contains("一共 2片"), "他说的是盒，念成片他会以为整条记录都记错了，实际: " + spoken);
    }

    @Test
    void 复述改药箱_一项都没说要问清改哪一项_不能念一句空话() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "小柴胡颗粒");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("小柴胡颗粒"), "实际: " + spoken);
        assertTrue(spoken.contains("改"), "要问他要改哪一项，实际: " + spoken);
    }

    @Test
    void 复述建提醒_当天要说今天并用十二小时制() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "去社区医院复诊");
        args.put("absoluteTime", "2026-09-17 15:30");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("今天"), spoken);
        assertTrue(spoken.contains("下午 3:30"),
                "老人日常说「下午 3 点半」，不要念成「15:30」，实际: " + spoken);
    }

    @Test
    void 复述建提醒_次日要说明天() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "空腹抽血");
        args.put("absoluteTime", "2026-09-18 08:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("明天上午 8:00"), "实际: " + spoken);
    }

    @Test
    void 复述建提醒_更远的日期要带上月日() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "复查");
        args.put("absoluteTime", "2026-10-08 09:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("10月8日"), "实际: " + spoken);
    }

    // ── 「每天」的复述：老人核对的是「天天响」+「吃到哪天」两件事 ──────────

    @Test
    void 复述每天提醒_当天要说今天起每天且不念具体日期() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃降压药");
        args.put("absoluteTime", "2026-09-17 18:00");
        args.put("repeat", "daily");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("今天起每天"), "实际: " + spoken);
        assertTrue(spoken.contains("晚上 6:00"), "实际: " + spoken);
        assertFalse(spoken.contains("9月17日"),
                "念了具体日期老人会以为只响这一天，而实际是天天响，实际: " + spoken);
    }

    @Test
    void 复述每天提醒_今天的点已过要说明天起每天() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃降压药");
        args.put("absoluteTime", "2026-09-17 08:00");
        args.put("repeat", "daily");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("明天起每天上午 8:00"),
                "话术必须跟工具落库的顺延一致：他说「每天」而今天已过，第一次就在明天，实际: " + spoken);
    }

    @Test
    void 复述每天提醒_说了疗程要说清提醒多少天() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃阿莫西林");
        args.put("absoluteTime", "2026-09-17 18:00");
        args.put("repeat", "daily");
        args.put("durationDays", 7);

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("就先记 7 天"),
                "疗程天数最容易被听错（一周/一个月），必须念出来给他核对，实际: " + spoken);
        assertFalse(spoken.contains("往后每天"), "说了天数就不该再说「往后每天」，实际: " + spoken);
        assertFalse(spoken.contains("提醒您 7 天"),
                "同一句里两个「提醒您」会糊成一团（前半句已有「提醒您「X」」），实际: " + spoken);
    }

    @Test
    void 复述每天提醒_没说疗程要说清一直每天并给出退出口() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃降压药");
        args.put("absoluteTime", "2026-09-17 18:00");
        args.put("repeat", "daily");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("往后每天都这样"), "实际: " + spoken);
        assertTrue(spoken.contains("不用了跟我说一声"),
                "长期提醒要告诉他能随时叫停，否则他不敢答应，实际: " + spoken);
        assertFalse(spoken.contains("每天都提醒您"),
                "同一句里两个「提醒您」会糊成一团（前半句已有「提醒您「X」」），实际: " + spoken);
    }

    @Test
    void 复述每天提醒_中文的每天也能认出来() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃钙片");
        args.put("absoluteTime", "2026-09-17 18:00");
        args.put("repeat", "每天");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("今天起每天"),
                "模型偶尔把「每天」原样填进 repeat，口径要和工具侧一致，实际: " + spoken);
    }

    @Test
    void 复述每天提醒_没填repeat但话里说了每天也不能念成只今天一次() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "每天晚饭后吃降压药");
        args.put("absoluteTime", "2026-09-17 18:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("今天起每天"),
                "宁可念成每天（他听得出不对会纠正），也不能念成只响一次，实际: " + spoken);
    }

    @Test
    void 复述一次性提醒_不能凭空多出每天() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "去社区医院复诊");
        args.put("absoluteTime", "2026-09-18 08:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW);

        assertTrue(spoken.contains("明天上午 8:00"), "实际: " + spoken);
        assertFalse(spoken.contains("每天"), "一次性提醒多念一个「每天」会让他以为天天要去，实际: " + spoken);
        assertFalse(spoken.contains("就先记"), "一次性提醒不该带疗程尾巴，实际: " + spoken);
    }

    @Test
    void 药名纠错_每天的提醒也要把疗程一起念完() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃阿莫西林");
        args.put("drugName", "阿莫西林");
        args.put("absoluteTime", "2026-09-17 18:00");
        args.put("repeat", "daily");
        args.put("durationDays", 4);

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW,
                "您说的是不是「阿莫西林」？");

        assertTrue(spoken.startsWith("您说的是不是「阿莫西林」？"), "实际: " + spoken);
        assertTrue(spoken.contains("今天起每天晚上 6:00"),
                "纠错时也要念清是从今天起天天响，实际: " + spoken);
        assertTrue(spoken.contains("就先记 4 天"), "实际: " + spoken);
    }

    @Test
    void 复述取消提醒_带出要取消的内容() {
        String spoken = WriteActionPolicy.describe("cancel_reminder",
                Map.of("content", "吃降压药"), NOW);

        assertTrue(spoken.contains("取消"), spoken);
        assertTrue(spoken.contains("吃降压药"), spoken);
    }

    @Test
    void 复述通知家属_要念出要发的内容() {
        String spoken = WriteActionPolicy.describe("notify_guardian",
                Map.of("message", "我今天头晕"), NOW);

        assertTrue(spoken.contains("家里人"), spoken);
        assertTrue(spoken.contains("我今天头晕"), "短信内容必须念出来让老人核对，实际: " + spoken);
    }

    @Test
    void 复述标记已服_没说药名时问的是吃过药了吗() {
        String spoken = WriteActionPolicy.describe("mark_dose_taken", Map.of(), NOW);

        assertTrue(spoken.contains("吃过药"), "要问的是「吃过药了吗」而不是「吃药了吗」，实际: " + spoken);
    }

    @Test
    void 复述建提醒_时间解析不出来时不硬编一个时间() {
        String spoken = WriteActionPolicy.describe("create_reminder",
                Map.of("content", "吃药", "absoluteTime", "下周三"), NOW);

        assertFalse(spoken.contains("下周三"), "解析不了就别复述错误的时间，实际: " + spoken);
        assertTrue(spoken.contains("吃药"), spoken);
    }

    @Test
    void 复述未知工具_给通用话术不报错() {
        String spoken = WriteActionPolicy.describe("some_new_tool", Map.of(), NOW);

        assertEquals("要我帮您办这件事吗？", spoken);
    }

    // ── 药名纠错的反问话术 ──────────────────────────────────────────────────

    @Test
    void 药名纠错_建提醒要同时念出候选药名和提醒时间() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃阿司匹林");
        args.put("drugName", "阿司匹林");
        args.put("absoluteTime", "2026-09-18 08:00");

        String spoken = WriteActionPolicy.describe("create_reminder", args, NOW,
                "您说的是不是「阿司匹林」？");

        assertTrue(spoken.startsWith("您说的是不是「阿司匹林」？"),
                "药名是唯一被听错的字段，要放在最前面让他先否掉，实际: " + spoken);
        assertTrue(spoken.contains("明天上午 8:00"),
                "纠错时同时要念时间，他答「对」就等于药名和时间一起确认了，实际: " + spoken);
        assertFalse(spoken.contains("吃阿司匹林」吗"),
                "不能再照原样复述一遍：原样里那个错名会被又念一次，实际: " + spoken);
    }

    @Test
    void 药名纠错_提醒时间解析不出来也不硬编() {
        String spoken = WriteActionPolicy.describe("create_reminder",
                Map.of("content", "吃阿司匹林", "absoluteTime", "下周三"), NOW,
                "您说的是不是「阿司匹林」？");

        assertFalse(spoken.contains("下周三"), "实际: " + spoken);
        assertTrue(spoken.contains("阿司匹林"), spoken);
    }

    /**
     * ⚠️ 2026-09-25：这条原先还验 {@code mark_dose_missed}（反问话术里那句「我就帮您记成漏服」），
     * 随「跳过」整体删除后只剩 {@code mark_dose_taken} 这一半。
     * 但「别把吃过了记成漏服」这句断言留着 —— 它防的是**任何**工具被套上漏服话术，与工具存不存在无关。
     */
    @Test
    void 药名纠错_标记已服要说清接下来要做什么() {
        String taken = WriteActionPolicy.describe("mark_dose_taken",
                Map.of("drugName", "阿司匹林"), NOW, "您说的是不是「阿司匹林」？");
        assertTrue(taken.contains("已经吃过"), "实际: " + taken);
        assertFalse(taken.contains("漏服"), "别把「吃过了」记成「漏服」, 实际: " + taken);
    }

    /**
     * 药名纠错走的是另一个分支，最容易漏掉的正是「哪一顿」——
     * 老人说的是「我<b>晚上</b>的 999 感冒灵已经吃了」，反问只问药名对不对，
     * 他一点头就被记到早上那顿上了；而销错一顿的账比漏记一顿更难发现（#5，2026-09-22）。
     */
    @Test
    void 药名纠错_销账要连哪一顿一起念出来() {
        String taken = WriteActionPolicy.describe("mark_dose_taken",
                Map.of("drugName", "感冒灵颗粒", "timeSlot", "evening"), NOW,
                "您说的是不是「感冒灵颗粒」？");
        assertTrue(taken.contains("晚上"),
                "纠错时把时段吞了，他就核对不出记的是哪一顿，实际: " + taken);
        assertTrue(taken.contains("已经吃过"), taken);

        // （原先这里还验 mark_dose_missed —— 该工具已于 2026-09-25 随「跳过」删除）
    }

    @Test
    void 药名纠错_没说哪一顿就不编一个时段出来() {
        String taken = WriteActionPolicy.describe("mark_dose_taken",
                Map.of("drugName", "感冒灵颗粒"), NOW, "您说的是不是「感冒灵颗粒」？");

        assertFalse(taken.contains("早上") || taken.contains("晚上") || taken.contains("中午"),
                "他没说哪一顿就不许念时段，更不许编一个，实际: " + taken);
    }

    @Test
    void 没传纠错时话术与原来完全一致() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃降压药");
        args.put("delayMinutes", 30);

        assertEquals(WriteActionPolicy.describe("create_reminder", args, NOW),
                WriteActionPolicy.describe("create_reminder", args, NOW, ""),
                "空纠错必须走原路径，不能悄悄改了老人每天听到的话术");
    }

    // ── 带路（open_module）────────────────────────────────────────────────

    /**
     * 带路虽然<b>不改任何数据</b>，仍然要确认——理由不在数据，在老人：
     * 屏幕自己翻过去了，他会以为系统坏了，或者以为自己误点到了什么。
     */
    @Test
    void 带路也要二次确认() {
        assertTrue(WriteActionPolicy.requiresConfirmation(
                AppModule.TOOL_NAME, Map.of("module", "upload")));
    }

    @Test
    void 带路确认话术_先说清这页是干什么的_再问要不要过去() {
        AppModule upload = AppModule.byId("upload").orElseThrow();
        String spoken = WriteActionPolicy.describe(
                AppModule.TOOL_NAME, Map.of("module", "upload"), NOW);

        assertTrue(spoken.contains("识别药品"), "要念出页面名，实际: " + spoken);
        // 用途那一句直接跟白名单对齐，不另抄一份字面——
        // 抄字面的话，改了白名单里的用途这句话术就会悄悄不被检查
        assertTrue(spoken.contains(upload.purpose()), "要顺带说清用途，实际: " + spoken);
        assertTrue(spoken.contains("要我带您过去"), "实际: " + spoken);
    }

    /**
     * 模块 id 认不出来时也得是一句人话。
     * <p>
     * 这条路径上模型可能拼出一个不存在的 id（比如把 upload 写成 medicineBox），
     * 这时候绝不能让老人听到「您是要我带您去「null」页面吗」——他会以为系统坏了。
     */
    @Test
    void 带路确认话术_模块认不出时_也念不出null() {
        String spoken = WriteActionPolicy.describe(
                AppModule.TOOL_NAME, Map.of("module", "medicineBox"), NOW);

        assertFalse(spoken.contains("null"), "实际: " + spoken);
        assertFalse(spoken.isBlank());
    }

    @Test
    void 带路确认话术_连模块参数都没有时_不炸() {
        String spoken = WriteActionPolicy.describe(AppModule.TOOL_NAME, Map.of(), NOW);

        assertFalse(spoken.contains("null"), "实际: " + spoken);
        assertFalse(spoken.isBlank());
    }

    /**
     * 带路的话术里不能冒出药名反问。
     * <p>
     * {@code mark_dose_taken} 是按「没给药名就确认」判的，而带路本来就没有药名。
     * 两条路若共用了那一判断，老人会在「要我带您过去吗」之前先被反问一句
     * 「您说的是不是 XX 药？」，莫名其妙。这里把整句话钉死，顺带守住用途那一句。
     */
    @Test
    void 带路的话术里不会冒出药名反问() {
        String spoken = WriteActionPolicy.describe(AppModule.TOOL_NAME, Map.of("module", "home"), NOW);

        assertFalse(spoken.contains("您说的是不是"), "实际: " + spoken);
        assertEquals("「首页」是用来" + AppModule.byId("home").orElseThrow().purpose()
                + "的。要我带您过去看看吗？", spoken);
    }

    // ── 同一件药的两个名字都要念（2026-09-22 少爷定）─────────────────────────
    //
    // 屏幕上显示俗名「三九感冒灵」，老人记的是药盒上印的商品名「999感冒灵」。
    // 只念一个总有一半对不上：只念他说的，他没法核对屏幕上是哪一盒；
    // 只念屏幕那个，他以为系统在说别的药。
    // `boxDisplayName` / `spokenDrugName` 由 enrichForConfirmation 在确认前只读补上。

    /** 改用法：屏幕名打头，括号里带上他说的那个 */
    @Test
    void 复述改用法_两个名字都念() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "999感冒灵");
        args.put("spokenDrugName", "999感冒灵");
        args.put("boxDisplayName", "三九感冒灵");
        args.put("dosage", "2袋");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertTrue(spoken.contains("三九感冒灵"), "屏幕上那个名字要在最前面，实际: " + spoken);
        assertTrue(spoken.contains("就是您说的 999感冒灵"), "他嘴里那个也要念，实际: " + spoken);
    }

    /** 两个名字本来就一样时不要念成「X（就是您说的 X）」 */
    @Test
    void 复述改用法_名字相同时不加括号() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "拜耳阿司匹林");
        args.put("spokenDrugName", "拜耳阿司匹林");
        args.put("boxDisplayName", "拜耳阿司匹林");
        args.put("dosage", "2片");

        String spoken = WriteActionPolicy.describe("update_medicine_box", args, NOW);

        assertFalse(spoken.contains("就是您说的"), "实际: " + spoken);
        assertEquals(1, spoken.split("拜耳阿司匹林", -1).length - 1, "药名只该出现一次，实际: " + spoken);
    }

    /** 没补到库（纯单测、或那盒没认出来）时照旧只念参数里的名字，不额外造话 */
    @Test
    void 复述改用法_没补到屏幕名时只念他说的() {
        String spoken = WriteActionPolicy.describe("update_medicine_box",
                Map.of("drugName", "拜耳阿司匹林", "dosage", "2片"), NOW);

        assertTrue(spoken.contains("拜耳阿司匹林"), spoken);
        assertFalse(spoken.contains("就是您说的"), spoken);
    }

    /** 撤药类的话术（吃完了/扔了/不吃了）同样要两个名字都念 —— 这几件改错了最难恢复 */
    @Test
    void 复述撤药_两个名字都念() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "999感冒灵");
        args.put("spokenDrugName", "999感冒灵");
        args.put("boxDisplayName", "三九感冒灵");

        for (String tool : new String[]{"finish_medicine_box", "discard_expired_medicine", "stop_medicine"}) {
            String spoken = WriteActionPolicy.describe(tool, args, NOW);
            assertTrue(spoken.contains("三九感冒灵"), tool + " 实际: " + spoken);
            assertTrue(spoken.contains("就是您说的 999感冒灵"), tool + " 实际: " + spoken);
        }
    }

    /** 改剩余量：念新数字的同时也要把两个名字摆出来 */
    @Test
    void 复述改数量_两个名字都念() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "三九感冒灵");          // enrich 已把 drugName 换成屏幕名
        args.put("spokenDrugName", "999感冒灵");
        args.put("boxDisplayName", "三九感冒灵");
        args.put("mode", "set");
        args.put("amount", 25);

        String spoken = WriteActionPolicy.describe("adjust_medicine_quantity", args, NOW);

        assertTrue(spoken.contains("三九感冒灵"), spoken);
        assertTrue(spoken.contains("就是您说的 999感冒灵"), spoken);
        assertTrue(spoken.contains("还剩 25"), spoken);
    }
}
