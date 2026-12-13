package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「往药箱加药/改药」的槽位解析单元测试。
 * <p>
 * 这套测试盯的是两件事：
 * <ol>
 *   <li><b>该抽到的要抽到</b>——老人说的用法（「睡前一次」「吃一个星期」）必须落到正确字段上，
 *       落到错字段上比抽不到更糟：抽不到只是多问一句，落错就是药箱里存了错数据；</li>
 *   <li><b>不该认的绝不认</b>——药名是唯一一个「填错也没人拦得住」的槽位。
 *       「一天两次」被当成药名，药箱里就会多出一个叫「一天两次」的药，
 *       所以下面一整组「不能当药名」的用例是护栏，别为了让识别率好看把它们删掉。</li>
 * </ol>
 */
class DrugBoxSlotParserTest {

    // ── 用量 ──────────────────────────────────────────────────────────────────

    @Test
    void 用量_一次两片_抽成2片() {
        assertEquals("2片", DrugBoxSlotParser.parseDosage("一次两片"));
    }

    @Test
    void 用量_半片_保留汉字半() {
        // 老人说「半片」比说「0.5片」自然，药箱里也显示得出来
        assertEquals("半片", DrugBoxSlotParser.parseDosage("半片"));
    }

    @Test
    void 用量_5毫升_抽成5毫升() {
        assertEquals("5毫升", DrugBoxSlotParser.parseDosage("一次5毫升"));
    }

    @Test
    void 用量_一天两次_不是用量() {
        // 「次」是在说次数，不是在说一次吃多少——量词是这两者的唯一分界
        assertNull(DrugBoxSlotParser.parseDosage("一天两次"));
    }

    @Test
    void 用量_一盒药_不是用量() {
        // 「一盒」是在说数量（开了一盒），不是一次吃多少；抽成用量会让老人每次吃药都被提醒「一盒」
        assertNull(DrugBoxSlotParser.parseDosage("医生开了一盒药"));
    }

    // ── 用量：量词表是穷举，老人嘴里的量词是开放的（2026-09-22 少爷实测）────────
    //
    // 起因：截图里老人答「一次吃一包」，系统回「我没听清，您再说一遍…比如『一片』或者『半片』」。
    // 量词白名单里没有「包」⇒ 这一句一个槽位都抽不到 ⇒ 判成"没听清" ⇒
    // 他答一次丢一次、怎么答都过不去。下面这组就是钉住这一类。

    @Test
    void 用量_一次吃一包_抽成1包() {
        assertEquals("1包", DrugBoxSlotParser.parseDosage("一次吃一包"));
    }

    @Test
    void 用量_一次一包_抽成1包() {
        assertEquals("1包", DrugBoxSlotParser.parseDosage("一次一包"));
    }

    @Test
    void 用量_一次两包_抽成2包() {
        assertEquals("2包", DrugBoxSlotParser.parseDosage("一次两包"));
    }

    @Test
    void 用量_一句话里用量与频率各归各位() {
        // 少爷实测的那一句：原先只认下「每日两次」，用量那半句被静默丢掉——
        // 于是他听见的确认话术里少了自己刚说的一件事，还没人告诉他少了
        DrugBoxSlotParser.Slots slots =
                DrugBoxSlotParser.parse("复方感冒灵颗粒，一天吃两次，一次吃一包");
        assertEquals("1包", slots.dosage(), "用量那半句必须接住");
        assertEquals("每日两次", slots.frequency(), "频率那半句也要在");
    }

    @Test
    void 用量_白名单外的量词也算用量_不许静默丢掉() {
        // 白名单是穷举、老人说的量词是开放的（「一吸」「一喷」这类外用/吸入剂很常见）。
        // 只要他明说了「一次 + 数量」，那一段就是用量——dosage 是自由文本，原样存下来远好过丢掉。
        assertEquals("1吸", DrugBoxSlotParser.parseDosage("一次一吸"));
        assertEquals("1枚", DrugBoxSlotParser.parseDosage("一次一枚"));
    }

    @Test
    void 用量_兜底不许把频率和疗程吞掉() {
        // 兜底正则放得宽，就必须用排除表把"跟在数字后面但不是用量"的字挡住
        assertNull(DrugBoxSlotParser.parseDosage("一次三顿"), "「顿」是频率单位");
        assertNull(DrugBoxSlotParser.parseDosage("一次一周"), "「周」是疗程单位");
    }

    @Test
    void 用量_一共30包_是总量不是用量() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("把复方感冒灵颗粒加入药箱，一共30包");
        assertNull(slots.dosage(), "「一共」明说了那是总数，不能当成一次吃多少");
        assertEquals(30, slots.quantityCount());
        assertEquals("包", slots.quantityUnit());
    }

    @Test
    void 一共多少_买了两包_是总量() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("买了两包");
        assertEquals(2, slots.quantityCount());
        assertEquals("包", slots.quantityUnit());
    }

    @Test
    void 包是散装量不是容器量() {
        // 「包」本身就是一个可以吃的量（一包冲剂），不需要再乘一盒装量——
        // 只有盒/瓶/箱/板/条那类才是容器
        assertFalse(DrugBoxSlotParser.isContainerWordUnit("包"));
        assertTrue(DrugBoxSlotParser.isContainerWordUnit("盒"));
    }

    // ── 频率 ──────────────────────────────────────────────────────────────────
    //
    // 归一化目标必须落在前端「用药频率」下拉框的词表里，下面每个断言右边都是下拉框里真实存在的值。

    @Test
    void 频率_睡前一次_归一成睡前服用() {
        assertEquals("睡前服用", DrugBoxSlotParser.parseFrequency("睡前一次"));
    }

    @Test
    void 频率_每晚一片_归一成睡前服用() {
        assertEquals("睡前服用", DrugBoxSlotParser.parseFrequency("每晚一片"));
    }

    @Test
    void 频率_一天两次_归一成每日两次() {
        assertEquals("每日两次", DrugBoxSlotParser.parseFrequency("一天两次"));
    }

    @Test
    void 频率_早晚各一次_归一成每日两次() {
        assertEquals("每日两次", DrugBoxSlotParser.parseFrequency("早晚各一次"));
    }

    @Test
    void 频率_早中晚各一次_归一成每日三次() {
        assertEquals("每日三次", DrugBoxSlotParser.parseFrequency("早中晚各一次"));
    }

    @Test
    void 频率_一天三顿_归一成每日三次() {
        assertEquals("每日三次", DrugBoxSlotParser.parseFrequency("一天三顿"));
    }

    @Test
    void 频率_隔天一次_归一成两天吃一次() {
        // 2026-09-23 起前端下拉框里的词形是「两天吃一次」，「隔日一次」已下架
        //（一个意思只留一个词）。归一化目标必须落在下拉框词表里，否则药箱会显示成
        // 一句下拉框里从来没有的写法，前端编辑弹窗还会把它渲染成空白。
        assertEquals("两天吃一次", DrugBoxSlotParser.parseFrequency("隔天一次"));
    }

    @Test
    void 频率_两天吃一次_带动词也能认() {
        // 老人嘴里夹了动词（「两天<b>吃</b>一次」）：只写「两天一次」这种说明书腔的
        // 正则会整条匹配不上，掉进末尾「每天」兜底被记成每日一次 —— 与「一天吃三次」
        // 当初踩的是同一个坑（见 DOSE_VERB 的注释）
        assertEquals("两天吃一次", DrugBoxSlotParser.parseFrequency("两天吃一次"));
    }

    @Test
    void 频率_隔一天吃一次_归一成两天吃一次() {
        // 「隔一天吃一次」里同样含「一天吃一次」—— 隔天那支必须先于按次数判的 TIMES_PER_DAY，
        // 否则会被抢成「每日一次」（2026-09-23 第一批跑就错成这样）
        assertEquals("两天吃一次", DrugBoxSlotParser.parseFrequency("隔一天吃一次"));
    }

    @Test
    void 频率_三天吃一次_归一成三天吃一次() {
        assertEquals("三天吃一次", DrugBoxSlotParser.parseFrequency("三天吃一次"));
    }

    @Test
    void 频率_隔两天吃一次_是三天一次不是两天() {
        // 「隔两天吃一次」里能找到「两天吃一次」这一截 —— 三天的判据必须排在两天之前，
        // 否则老人说的是三天一次，系统却两天催他一回
        assertEquals("三天吃一次", DrugBoxSlotParser.parseFrequency("隔两天吃一次"));
    }

    @Test
    void 频率_光杆的说还剩两天_不算间隔服药() {
        // 间隔词形要求后面跟「一次」，所以光杆的「两天」（说的是别的事）不会被它抢走
        assertNull(DrugBoxSlotParser.parseFrequency("这药还剩两天"));
    }

    @Test
    void 频率_每周两次_归一成每周两次() {
        assertEquals("每周两次", DrugBoxSlotParser.parseFrequency("每周两次"));
    }

    @Test
    void 频率_每月一次_归一成每月一次() {
        assertEquals("每月一次", DrugBoxSlotParser.parseFrequency("每月一次"));
    }

    @Test
    void 频率_饭前吃_归一成饭前服用() {
        assertEquals("饭前服用", DrugBoxSlotParser.parseFrequency("饭前吃"));
    }

    @Test
    void 频率_疼的时候吃_归一成必要时服用() {
        assertEquals("必要时服用", DrugBoxSlotParser.parseFrequency("疼的时候吃"));
    }

    @Test
    void 频率_早上一次_归一成每日一次() {
        // 时段 + 一次是明确说法（既说了时段也说了次数），不算猜
        assertEquals("每日一次", DrugBoxSlotParser.parseFrequency("早上一次"));
    }

    @Test
    void 频率_晚上一次_归一成睡前服用() {
        // 对齐前端 AddToPlanModal：它把「晚上」也算进睡前，否则药箱写「每日一次」、
        // 日历却推荐「睡前」，同一个意思两套说法
        assertEquals("睡前服用", DrugBoxSlotParser.parseFrequency("晚上一次"));
    }

    @Test
    void 频率_光说每天早上_归一成每日一次() {
        assertEquals("每日一次", DrugBoxSlotParser.parseFrequency("每天早上"));
    }

    @Test
    void 频率_没提吃法_返回null而不是编一个() {
        assertNull(DrugBoxSlotParser.parseFrequency("医生今天刚开了一盒药，帮我加入药箱"));
    }

    // ── 间隔服药：「两天吃一次 / 三天吃一次」（2026-09-23 新增） ────────────────
    //
    // 这两个频率要落到三条互相独立的写入路径上（0 点复制昨天、按历史时段补今天、
    // 改吃法重排明天），所以判据只有一份：intervalDaysOf + dueOn。下面既盯判据本身，
    // 也盯「不会把每天型的药误判成间隔型」（那样老人会少吃药）。

    @Test
    void 间隔_每天型的间隔天数是1() {
        assertEquals(1, DrugBoxSlotParser.intervalDaysOf("每日两次"));
        assertEquals(1, DrugBoxSlotParser.intervalDaysOf("睡前服用"));
        assertEquals(1, DrugBoxSlotParser.intervalDaysOf(null));
        assertEquals(1, DrugBoxSlotParser.intervalDaysOf(""));
    }

    @Test
    void 间隔_两天与三天吃一次分别是2和3() {
        assertEquals(2, DrugBoxSlotParser.intervalDaysOf("两天吃一次"));
        assertEquals(3, DrugBoxSlotParser.intervalDaysOf("三天吃一次"));
    }

    @Test
    void 间隔_老词形隔日一次仍按2天算() {
        // 「隔日一次」已从前端下拉框下架，但药箱里存着它的那些老数据不能因此退化成每天吃
        //（退化的后果是老人少吃药，且系统不会报任何错）
        assertEquals(2, DrugBoxSlotParser.intervalDaysOf("隔日一次"));
    }

    @Test
    void 间隔_每周两次不会被误判成两天一次() {
        // 「每周两次」里并没有「两天」，不能因为都带个「两」就判成间隔 2 天
        assertEquals(1, DrugBoxSlotParser.intervalDaysOf("每周两次"));
    }

    @Test
    void 时段_间隔服药只排早上一次() {
        // 关键坑：词里的「两 / 三」说的是<b>间隔</b>，不是一天吃几次。
        // 不拦的话会被按次数铺成一天两次 / 一天三次 —— 老人隔天吃一次的药，一天被催两回，
        // 而且缺药预警的每日消耗会跟着算多一倍。
        assertEquals(List.of("morning"), DrugBoxSlotParser.inferTimeSlots("两天吃一次"));
        assertEquals(List.of("morning"), DrugBoxSlotParser.inferTimeSlots("三天吃一次"));
    }

    @Test
    void 时段_每日型不受影响() {
        assertEquals(List.of("morning", "evening"), DrugBoxSlotParser.inferTimeSlots("每日两次"));
        assertEquals(List.of("morning", "noon", "evening"), DrugBoxSlotParser.inferTimeSlots("每日三次"));
        assertEquals(List.of("before_bed"), DrugBoxSlotParser.inferTimeSlots("睡前服用"));
    }

    @Test
    void 该不该吃_以开始服药日期为固定原点数格子() {
        LocalDate start = LocalDate.of(2026, 9, 1);
        // 间隔 2：9-01 吃、9-02 停、9-03 吃、9-04 停 …… 与「上次哪天吃的」无关（纯函数）
        assertTrue(DrugBoxSlotParser.dueOn("两天吃一次", start, LocalDate.of(2026, 9, 1)));
        assertFalse(DrugBoxSlotParser.dueOn("两天吃一次", start, LocalDate.of(2026, 9, 2)));
        assertTrue(DrugBoxSlotParser.dueOn("两天吃一次", start, LocalDate.of(2026, 9, 3)));
        assertFalse(DrugBoxSlotParser.dueOn("两天吃一次", start, LocalDate.of(2026, 9, 24)));
        // 间隔 3：9-01 / 9-04 / 9-07 ……
        assertTrue(DrugBoxSlotParser.dueOn("三天吃一次", start, LocalDate.of(2026, 9, 1)));
        assertFalse(DrugBoxSlotParser.dueOn("三天吃一次", start, LocalDate.of(2026, 9, 2)));
        assertFalse(DrugBoxSlotParser.dueOn("三天吃一次", start, LocalDate.of(2026, 9, 3)));
        assertTrue(DrugBoxSlotParser.dueOn("三天吃一次", start, LocalDate.of(2026, 9, 4)));
        assertTrue(DrugBoxSlotParser.dueOn("三天吃一次", start, LocalDate.of(2026, 9, 7)));
    }

    @Test
    void 该不该吃_每天型永远该吃() {
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertTrue(DrugBoxSlotParser.dueOn("每日两次", start, LocalDate.of(2026, 9, 2)));
        assertTrue(DrugBoxSlotParser.dueOn("睡前服用", start, LocalDate.of(2026, 9, 26)));
    }

    @Test
    void 该不该吃_没有开始日期就按每天吃() {
        // 老数据没填「开始服药日期」→ 无从数格子 → 宁可多提醒一次，也别漏掉一顿药
        assertTrue(DrugBoxSlotParser.dueOn("两天吃一次", null, LocalDate.of(2026, 9, 2)));
    }

    @Test
    void 该不该吃_查询日期早于原点时按每天吃() {
        assertTrue(DrugBoxSlotParser.dueOn("三天吃一次",
                LocalDate.of(2026, 9, 10), LocalDate.of(2026, 9, 2)));
    }

    // ── 疗程 ──────────────────────────────────────────────────────────────────

    @Test
    void 疗程_吃一个星期_等于7天() {
        assertEquals(7, DrugBoxSlotParser.parseDurationDays("吃一个星期"));
    }

    @Test
    void 疗程_三天_等于3天() {
        assertEquals(3, DrugBoxSlotParser.parseDurationDays("三天"));
    }

    @Test
    void 疗程_一个月_等于30天() {
        assertEquals(30, DrugBoxSlotParser.parseDurationDays("一个月"));
    }

    @Test
    void 疗程_半个月_等于15天() {
        assertEquals(15, DrugBoxSlotParser.parseDurationDays("半个月"));
    }

    @Test
    void 疗程_长期_返回null表示没有结束日期() {
        // 「长期」不是「查不到的疗程」而是「不设结束日期」，上层据 null 不写 end_date
        assertNull(DrugBoxSlotParser.parseDurationDays("长期吃"));
    }

    @Test
    void 疗程_一天三次_不能被当成疗程1天() {
        // 回归：没有负向断言时，「一天」正好符合「数字 + 天」，
        // 「一天三次」会被解析成疗程 1 天，第二天就不再提醒了
        assertNull(DrugBoxSlotParser.parseDurationDays("一天三次"));
    }

    @Test
    void 疗程_每天两次_不能被当成疗程1天() {
        assertNull(DrugBoxSlotParser.parseDurationDays("每天两次"));
    }

    // ── 药名（护栏组：不能认的绝不认）──────────────────────────────────────────

    @Test
    void 药名_光说药名_认得出来() {
        assertEquals("阿司匹林", DrugBoxSlotParser.parseDrugName("阿司匹林"));
    }

    @Test
    void 药名_前面带动词_削掉动词() {
        assertEquals("阿司匹林", DrugBoxSlotParser.parseDrugName("吃阿司匹林"));
    }

    @Test
    void 药名_前面带客套和数量_都能削掉() {
        assertEquals("999感冒灵", DrugBoxSlotParser.parseDrugName("帮我加一盒999感冒灵"));
    }

    @Test
    void 药名_带逗号的长句_取逗号前那截() {
        // 少爷举的场景：「999感冒灵，最近一个星期睡前吃」
        assertEquals("999感冒灵", DrugBoxSlotParser.parseDrugName("999感冒灵，最近一个星期睡前吃"));
    }

    @Test
    void 药名_完整场景_取出带剂型的全名() {
        assertEquals("999感冒灵颗粒",
                DrugBoxSlotParser.parseDrugName("帮我加一盒999感冒灵颗粒，一天两次，吃一周"));
    }

    // ── 句首时间词要削掉（2026-09-24 少爷实测：整段话被当成药名） ──────────────
    //
    // 病根：削前缀的几张表都只能从句首第一个字往后削，而里面一个时间词都没有。
    // 「我刚刚买了一盒降压药」削掉「我」之后首字是「刚」，不是动词，削除当场停手，
    // 后面「买了一盒」再也削不动，整段就当了药名 —— 系统回头问
    // 「「刚刚买了一盒降压药」一次吃多少？」，写进药箱的也是这一整串。
    // 下面这几句都是真机原话（只差句首两个字），别删。

    @Test
    void 药名_句首带刚刚_削掉时间词后取到药名() {
        assertEquals("降压药",
                DrugBoxSlotParser.parseDrugName("我刚刚买了一盒降压药，帮我加入药箱"));
    }

    @Test
    void 药名_句首带刚和个_削掉时间词与量词后取到药名() {
        assertEquals("降压药",
                DrugBoxSlotParser.parseDrugName("我刚买了个降压药，先放入药箱里"));
    }

    @Test
    void 药名_句首带昨天或前几天_同样削掉() {
        assertEquals("降压药",
                DrugBoxSlotParser.parseDrugName("我昨天买了一盒降压药，帮我加入药箱"));
        assertEquals("降压药",
                DrugBoxSlotParser.parseDrugName("我前几天买了一盒降压药，加进药箱"));
    }

    @Test
    void 药名_句首带刚刚才_削掉() {
        assertEquals("降压药",
                DrugBoxSlotParser.parseDrugName("刚刚才买了一盒降压药，加进药箱"));
    }

    @Test
    void 药名_句首带今天_也能取出药名() {
        // 少爷要求「一起收口」的那句：从前它会退回追问药名
        assertEquals("降压药", DrugBoxSlotParser.parseDrugName("今天买了一盒降压药"));
    }

    @Test
    void 药名_句首时间词后面跟闲话_不能被削成药名() {
        // 削时间词的追加闸：削完之后候选还得像药名（含剂型字/药字）。
        // 这两句去掉「我/今天」以后是「心情不好」「天气不错」——4 个字、没噪声词、
        // 没有功能词，跟「降压药」逐条都分不出来。它们是**闲话**，
        // 老人正被追问时系统必须让路，而不是拿着它接着问「一次吃多少」
        // （守这条的还有 MedicineBoxUpdateSlotDraftTest 与 VoiceCommandServiceTest 两条用例）
        assertNull(DrugBoxSlotParser.parseDrugName("我今天心情不好"));
        assertNull(DrugBoxSlotParser.parseDrugName("今天天气不错"));
    }

    @Test
    void 药名_句首时间词后面跟真药名_照旧抽得到() {
        // 与上一条成对：同样是「时间词 + 几个字」，差别只在后面是不是药名
        assertEquals("降压药", DrugBoxSlotParser.parseDrugName("我今天买了一盒降压药"));
        assertEquals("感冒灵颗粒", DrugBoxSlotParser.parseDrugName("今天买了一盒感冒灵颗粒"));
    }

    @Test
    void 药名_时间词在句首才削_药名里带日子字的不受影响() {
        // 削的是「句首前缀」，不是「时间词一律不算药名」
        assertEquals("999感冒灵", DrugBoxSlotParser.parseDrugName("帮我加一盒999感冒灵"));
    }

    @Test
    void 药名_以新字开头的真药名_不能被削坏() {
        // 「新」是最像时间前缀、却最容易误伤的一个：新康泰克 / 新癀片 / 新斯的明都是真药名。
        // 所以它既不在 LEADING_TIME_WORD 里，也不能进 NAME_NOISE（那张表是「出现就整段否掉」，
        // 会把这些药整段否掉，老人说「新康泰克」反而被反问"这药叫什么名字"）
        assertEquals("新康泰克", DrugBoxSlotParser.parseDrugName("新康泰克"));
        assertEquals("新康泰克", DrugBoxSlotParser.parseDrugName("帮我加一盒新康泰克"));
    }

    @Test
    void 药名_以上字开头的真药名_不能被削坏() {
        // 单字「上」没有上表（只收「上周/上个月」这类多字词）：上清丸是真药名
        assertEquals("上清丸", DrugBoxSlotParser.parseDrugName("上清丸"));
    }

    @Test
    void 药名_以片字开头的真药名_不能被削坏() {
        // 光杆量词那条刻意把「片」「粒」排除：片仔癀是真药名
        assertEquals("片仔癀", DrugBoxSlotParser.parseDrugName("片仔癀"));
    }

    @Test
    void 药名_答日期的短句_仍不能当成药名() {
        // 老人答「有效期到什么时候」时说「明天」「昨天」，削完时间词剩空串，
        // 仍然不是药名 —— 这条闸门不能被削前缀那一步顶掉
        assertNull(DrugBoxSlotParser.parseDrugName("明天"));
        assertNull(DrugBoxSlotParser.parseDrugName("昨天"));
    }

    @Test
    void 药名_帮我加入药箱_不能当成药名() {
        // 回归：残留法（把用法挖掉、剩下的当药名）会把这句整段变成药名，
        // 药箱里就多出一个叫「帮我加入药箱」的药
        assertNull(DrugBoxSlotParser.parseDrugName("帮我加入药箱"));
    }

    @Test
    void 药名_医生今天开了一盒药_不能当成药名() {
        assertNull(DrugBoxSlotParser.parseDrugName("医生今天刚开了一盒药，帮我加入药箱"));
    }

    @Test
    void 药名_一天两次_不能当成药名() {
        // 补答「一天两次」时，它答的是频率槽位，不能顺手变成药名
        assertNull(DrugBoxSlotParser.parseDrugName("一天两次"));
    }

    @Test
    void 药名_两个字的症状_不能当成药名() {
        // 「头疼」两个字又没剂型词，多半是在说症状而不是药名 —— 宁可退回追问
        assertNull(DrugBoxSlotParser.parseDrugName("头疼"));
    }

    // ── 频率 → 时段 ───────────────────────────────────────────────────────────
    //
    // 建计划和加药箱都走这个映射。排错时段 = 「该吃药时没提醒、不该响的时候响了」。

    @Test
    void 时段_睡前服用_排睡前() {
        assertEquals(List.of("before_bed"), DrugBoxSlotParser.inferTimeSlots("睡前服用"));
    }

    @Test
    void 时段_每晚_排睡前() {
        assertEquals(List.of("before_bed"), DrugBoxSlotParser.inferTimeSlots("每晚"));
    }

    @Test
    void 时段_每日一次_排早上() {
        assertEquals(List.of("morning"), DrugBoxSlotParser.inferTimeSlots("每日一次"));
    }

    @Test
    void 时段_每日两次_排早晚() {
        assertEquals(List.of("morning", "evening"), DrugBoxSlotParser.inferTimeSlots("每日两次"));
    }

    @Test
    void 时段_每日三次_排早中晚() {
        assertEquals(List.of("morning", "noon", "evening"), DrugBoxSlotParser.inferTimeSlots("每日三次"));
    }

    @Test
    void 时段_每日四次_排早中晚睡前() {
        // 与前端 AddToPlanModal.getRecommendedSlots 的推荐表逐条对齐：
        // 它给「四次」的推荐正是 morning/noon/evening/before_bed
        assertEquals(List.of("morning", "noon", "evening", "before_bed"),
                DrugBoxSlotParser.inferTimeSlots("每日四次"));
    }

    @Test
    void 时段_早晚都说到了_两个时段都要排() {
        // 回归：只取第一个时段会让晚上那顿药没人提醒
        assertEquals(List.of("morning", "evening"),
                DrugBoxSlotParser.inferTimeSlots("早上一片晚上一片"));
    }

    @Test
    void 时段_没说频率_兜底早晚两次() {
        // 兜底刻意是两次而不是一次：宁可多提醒一次，也别漏掉一顿药
        assertEquals(List.of("morning", "evening"), DrugBoxSlotParser.inferTimeSlots(null));
    }

    // ── 整句解析 ──────────────────────────────────────────────────────────────

    @Test
    void 整句_少爷举的例子_该有的都有() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("999感冒灵，最近一个星期睡前吃");

        assertEquals("999感冒灵", slots.drugName());
        assertEquals("睡前服用", slots.frequency());
        assertEquals(7, slots.durationDays());
        assertEquals(List.of("before_bed"), slots.timeSlots());
        assertFalse(slots.hasDosage(), "老人没说一次吃几片，用量必须留空等追问");
        assertFalse(slots.hasQuantity(), "老人也没说一共买了多少，总量同样留空等追问");
    }

    @Test
    void 整句_信息不全_一项都不许编() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("医生今天刚开了一盒药，帮我加入药箱");

        assertNull(slots.drugName(), "药名没说就必须留空");
        assertNull(slots.dosage(), "用量没说就必须留空——编一个默认用量是在替老人吃药");
        assertNull(slots.frequency());
        assertNull(slots.durationDays());
        assertTrue(slots.timeSlots().isEmpty(), "连频率都没有时不该排出时段（排了就会建计划）");
        assertTrue(slots.hasQuantity(), "「一盒」是老人亲口说的数，算说了总量（不是编造）");
    }

    @Test
    void 整句_跨药箱与日历_用法全都能落到字段上() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("帮我加一盒999感冒灵颗粒，一天两次，吃一周");

        assertEquals("999感冒灵颗粒", slots.drugName());
        assertEquals("每日两次", slots.frequency());
        assertEquals(7, slots.durationDays());
        assertEquals(List.of("morning", "evening"), slots.timeSlots());
    }

    @Test
    void 整句_空话_不炸也不编() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("   ");

        assertFalse(slots.hasDrugName());
        assertFalse(slots.hasQuantity());
        assertTrue(slots.timeSlots().isEmpty());
    }

    // ── 一共多少（与「一次吃多少」靠量词区分）────────────────────────────────

    @Test
    void 一共多少_容器量词命中就是总量() {
        // 「买了两盒」——没人说「一次一盒」，所以容器词命中即可判定为总量
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("买了两盒");

        assertEquals(2, slots.quantityCount());
        assertEquals("盒", slots.quantityUnit());
        assertTrue(slots.hasQuantity());
        assertTrue(slots.hasAnything(),
                "这句正是在回答「您买了几盒」——漏掉总量，最该接住的那句会被当成答非所问丢掉");
        assertFalse(slots.hasDosage(), "「两盒」不是一次吃多少");
    }

    @Test
    void 一共多少_说了每一次的算用量不是总量() {
        DrugBoxSlotParser.Slots once = DrugBoxSlotParser.parse("一次吃两片");
        assertFalse(once.hasQuantity(), "「一次两片」说的是一次吃多少，不是一共多少");
        assertEquals("2片", once.dosage());

        DrugBoxSlotParser.Slots total = DrugBoxSlotParser.parse("买了30片");
        assertEquals(30, total.quantityCount());
        assertEquals("片", total.quantityUnit());
    }

    @Test
    void 买了两盒_不能被当成药名写进药箱() {
        // 真机上试出来的：削掉动词「买」后剩下「了两盒」，它够长、没噪声词，
        // 于是被当成药名——药箱里会多出一个叫「了两盒」的药
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("买了两盒");

        assertNull(slots.drugName(), "「了两盒」不是药名，削掉「了」之后整段都是数量");
        assertEquals(2, slots.quantityCount(), "而数量要照常抽到");
        assertEquals("盒", slots.quantityUnit());
    }

    @Test
    void 以了开头的药名_不受影响() {
        // 削「了」的判据限定了「了 + 数字 + 量词」，所以真以「了」开头的药名不能碰坏
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("帮我加了哥王片，一天两次");

        assertEquals("了哥王片", slots.drugName(), "「了哥王片」是药名，不能削成「哥王片」");
    }

    @Test
    void 容器量词判据_盒瓶算容器_片袋不算() {
        // 调用方靠它决定「照规格乘一盒装量」还是「数本身就是总量」——
        // 判反了就会把 2 盒当成 2 片存进药箱，「还能吃几天」直接变成假警报
        assertTrue(DrugBoxSlotParser.isContainerWordUnit("盒"));
        assertTrue(DrugBoxSlotParser.isContainerWordUnit("瓶"));
        assertFalse(DrugBoxSlotParser.isContainerWordUnit("片"));
        assertFalse(DrugBoxSlotParser.isContainerWordUnit("袋"));
        assertFalse(DrugBoxSlotParser.isContainerWordUnit(null));
        assertFalse(DrugBoxSlotParser.isContainerWordUnit(""));
    }

    // ── 疗程天数：复合中文数字 ────────────────────────────────────────────────

    /**
     * 「吃十五天」不能算成 10 天。
     * <p>
     * 这是静默错的那一类：数值看着合理、流程照常走完，只是提醒少响五天，
     * 而任何地方都不会报错。根因是疗程正则原先只吃<b>单个</b>汉字
     *（「十」命中后把「五」丢掉），已改成允许 1~3 个汉字并交给
     * {@code ChineseNumberParser} 解析复合数。
     */
    @Test
    void 疗程_复合中文数字_十五天算十五天() {
        assertEquals(15, DrugBoxSlotParser.parse("吃十五天").durationDays());
        assertEquals(20, DrugBoxSlotParser.parse("吃二十天").durationDays());
        assertEquals(11, DrugBoxSlotParser.parse("吃十一天").durationDays());
        assertEquals(23, DrugBoxSlotParser.parse("吃二十三天").durationDays());
        assertEquals(7, DrugBoxSlotParser.parse("吃一个星期").durationDays());
        assertEquals(15, DrugBoxSlotParser.parse("吃半个月").durationDays());
        assertEquals(10, DrugBoxSlotParser.parse("吃十天").durationDays(),
                "「十天」原本就是对的，改完不能反而坏掉");
    }

    /**
     * 说个大概的「三五天」退回首个汉字，而不是判成「没说疗程」。
     * <p>
     * 判成「没说」的后果是再追问一轮，而老人已经答过了——他只会觉得系统没听懂。
     */
    @Test
    void 疗程_说不准的概数_退回首个汉字() {
        assertEquals(3, DrugBoxSlotParser.parse("三五天").durationDays());
    }

    @Test
    void 频率_不能被当成疗程() {
        // 负向断言的作用：「一天三次」里的「一天」不是疗程
        assertNull(DrugBoxSlotParser.parse("一天三次").durationDays());
        assertNull(DrugBoxSlotParser.parse("每日两次").durationDays());
    }

    /**
     * 「长期/一直」与「压根没说疗程」必须分得开。
     * <p>
     * 两者在 {@code parseDurationDays} 里都返回 null，但上层的处理是<b>相反</b>的：
     * 一个是不必再问、就一直吃下去，另一个是缺信息、该追问他吃多久。
     * 所以这个判据必须单独暴露给调用方。
     */
    @Test
    void 长期服用的判据_与没说分开() {
        assertTrue(DrugBoxSlotParser.saysLongTerm("一直吃"));
        assertTrue(DrugBoxSlotParser.saysLongTerm("长期服用"));
        assertTrue(DrugBoxSlotParser.saysLongTerm("常年吃这个药"));

        assertFalse(DrugBoxSlotParser.saysLongTerm("吃一周"));
        assertFalse(DrugBoxSlotParser.saysLongTerm("吃药"));
        assertFalse(DrugBoxSlotParser.saysLongTerm(null));
    }

    // ── 「一共30片」：既不能顶替药名，也不能变成「一次30片」 ────────────────────
    //
    // 这两处同源，都是「一共/总共 + 数字 + 量词」被当成了别的东西。少爷报的是前者
    // （药名抽成「一共30片」），但后者更危险：确认话术把老人说的「一共有 30 片」念成
    // 「一次30片」，而这正是他核对时最该看准的一项 —— 华法林一次 30 片是要命的。
    // 护栏在 DrugBoxSlotParser.TOTAL_QUANTITY 上，所以两面的用例放在一起。

    @Test
    void 药名_一共30片_不能当成药名() {
        // 它躲得过原有两个判据：QUANTITY_CONTAINER 只认容器词收尾、
        // SLOT_VALUE_ONLY 要求数字打头，而它前面顶着「一共」两个字
        assertNull(DrugBoxSlotParser.parseDrugName("一共30片"));
        assertNull(DrugBoxSlotParser.parseDrugName("一共 30 片"));
        assertNull(DrugBoxSlotParser.parseDrugName("总共两盒"));
        assertNull(DrugBoxSlotParser.parseDrugName("大约20毫升"));
    }

    @Test
    void 药名_带药名的整句_总量不能顶替药名() {
        // 少爷报的那句原文：第一段被功能词「药箱」拦掉后，第二段顶替成药名写进药箱
        assertEquals("华法林钠片",
                DrugBoxSlotParser.parseDrugName("把华法林钠片加入药箱，一共30片"));
    }

    @Test
    void 药名_总量黏在药名后面_退回追问而不是当成长名字() {
        // 老人没停顿、ASR 也没给标点时，整段连在一起。
        // 这条判据若写成「整段完全匹配」，它会放「阿司匹林一共30片」这种整段过去，
        // 药箱里就多出一个叫「阿司匹林一共30片」的药 —— 宁可退回追问一句。
        assertNull(DrugBoxSlotParser.parseDrugName("阿司匹林一共30片"));
    }

    // ── 日期说法不是药名（2026-09-21 端到端实测挖出） ─────────────────────────
    //
    // 「明年三月」躲得过上面每一道判据：4 个字、不带数字、不含噪声词与功能词、
    // 也不是"纯槽位值"。于是它顶替成药名，把刚记住的「红花油」顶掉 ——
    // 确认话术变成「您是让我把『明年三月』记到药箱里」，还会顺着 AI 兜底写进 drug_base。
    // 判据是「整段都是日期字样」，不是「含『月』就排除」（见 DrugBoxSlotParser.DATE_ONLY）。

    @Test
    void 药名_日期说法_不能当成药名() {
        assertNull(DrugBoxSlotParser.parseDrugName("明年三月"), "老人答有效期说的话不是药名");
        assertNull(DrugBoxSlotParser.parseDrugName("2027年5月"));
        assertNull(DrugBoxSlotParser.parseDrugName("前年十月"));
        assertNull(DrugBoxSlotParser.parseDrugName("年底"));
        assertNull(DrugBoxSlotParser.parseDrugName("月底"));
        assertNull(DrugBoxSlotParser.parseDrugName("还有半年"));
        assertNull(DrugBoxSlotParser.parseDrugName("下个月"));
    }

    @Test
    void 药名_名字里带年月字_照样是药名() {
        // 判据若写成「含『月』就是日期」，这些真药名会被一起误伤
        assertEquals("月见草油", DrugBoxSlotParser.parseDrugName("月见草油"));
        assertEquals("999感冒灵", DrugBoxSlotParser.parseDrugName("999感冒灵"));
    }

    @Test
    void 药名_夹着日期的整句_不算纯日期_照旧按药名规则判() {
        // DATE_ONLY 要求整段都是日期字样，夹了别的字就不算 ——
        // 否则「红花油明年三月过期」会被整句判成日期，反而冒出个日期当药名
        assertNull(DrugBoxSlotParser.parseDrugName("明年三月过期了"));
    }

    // ── 用量与总量两可的说法 ────────────────────────────────────────────────
    // 判据的用处见 MedicineBoxDraft.merge：两可时靠"刚问的是哪一项"归位，
    // 而不是两个槽位一起填（那会把「一共多少」这一整步静默跳过）。

    @Test
    void 两可_光说两片是两可的() {
        assertTrue(DrugBoxSlotParser.cannotTellDosageFromTotal("两片"));
        assertTrue(DrugBoxSlotParser.cannotTellDosageFromTotal("30粒"));
    }

    @Test
    void 两可_带着各自的独有标记时就不两可() {
        assertFalse(DrugBoxSlotParser.cannotTellDosageFromTotal("每次两片"), "「每次」明说是用量");
        assertFalse(DrugBoxSlotParser.cannotTellDosageFromTotal("一次吃两片"));
        assertFalse(DrugBoxSlotParser.cannotTellDosageFromTotal("一共30片"), "「一共」明说是总量");
        assertFalse(DrugBoxSlotParser.cannotTellDosageFromTotal("买了两盒"), "容器词明说是总量");
    }

    @Test
    void 两可_抹掉一格时别的槽位原样留着() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("两片");
        DrugBoxSlotParser.Slots noTotal = slots.withoutQuantity();

        assertFalse(noTotal.hasQuantity(), "总量那一格被抹掉了");
        assertEquals("2片", noTotal.dosage(), "用量那一格原样留着");
        assertTrue(slots.hasQuantity(), "原来的解析结果不受影响");
        assertFalse(slots.withoutDosage().hasDosage());
        assertTrue(slots.withoutDosage().hasQuantity());
    }

    // ── 日期说法也不是疗程（同一次实测挖出来的另一半） ───────────────────────

    @Test
    void 疗程_答有效期说的明年三月_不是90天疗程() {
        // DURATION 会把「三月」读成 3 个月 = 90 天。不拦的话确认话术念成
        // 「一次2滴、每日两次、先吃 90 天、有效期到2027年3月」——
        // 他答的是有效期，听到的却是个疗程，点「好」还会真写进药盒
        assertNull(DrugBoxSlotParser.parseDurationDays("明年三月"));
        assertNull(DrugBoxSlotParser.parseDurationDays("2027年5月"));
        assertNull(DrugBoxSlotParser.parseDurationDays("年底"));
    }

    @Test
    void 疗程_一个月半个月这些真疗程说法_照旧认得() {
        // 判据只认「绝对年月」（含明年/今年/年底/20xx年）：这两种正是老人答
        // 「吃多久」的说法，被当成日期丢掉就是把真疗程整个丢了
        assertEquals(30, DrugBoxSlotParser.parseDurationDays("一个月"));
        assertEquals(15, DrugBoxSlotParser.parseDurationDays("半个月"));
        assertEquals(7, DrugBoxSlotParser.parseDurationDays("吃一个星期"));
    }

    @Test
    void 用量_一共30片_不是一次吃30片() {
        // DOSAGE 里「一次/每次/一顿」是「可选」的，所以「30片」照样会被抽中。
        // 老人说的是「一共有 30 片」，听着像「一次吃 30 片」——剂量被放大十倍。
        assertNull(DrugBoxSlotParser.parseDosage("一共30片"));
    }

    @Test
    void 用量_一次两片一共30片_用量是两片() {
        // 一句里两样都有：要跳过总量那一截、继续找真正的用量。
        // 若写成「见着一共就整句放弃」，老人会白答一轮。
        assertEquals("2片", DrugBoxSlotParser.parseDosage("一次吃两片，一共30片"));
    }

    @Test
    void 一共多少_一共30片_抽成30片() {
        // 与用量相反：这个数本来就是总量，必须照常抽到
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("一共30片");

        assertEquals(30, slots.quantityCount());
        assertEquals("片", slots.quantityUnit());
        assertFalse(slots.hasDosage(), "这句里老人一次都没说，用量必须留空等追问");
        assertFalse(slots.hasDrugName());
    }

    @Test
    void 整句_把药名加入药箱一共30片_三个槽位各归各位() {
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("把华法林钠片加入药箱，一共30片");

        assertEquals("华法林钠片", slots.drugName(), "总量顶替药名会让药箱里多出一个假药");
        assertEquals(30, slots.quantityCount());
        assertEquals("片", slots.quantityUnit());
        assertFalse(slots.hasDosage(), "用量留空，等上层追问，不能拿总量顶上");
    }

    @Test
    void 一共两次_既不是总量也不是每日两次() {
        // 「次」刻意不在总量单位表里：那是「一共吃几次」，不是「一共多少片」；
        // 而它也不是「每日两次」（老人说的是总共两次，不是天天两次）
        DrugBoxSlotParser.Slots slots = DrugBoxSlotParser.parse("一共两次");

        assertFalse(slots.hasQuantity(), "「一共两次」不是药箱里的总量");
        assertNull(slots.frequency());
    }

    // ── 「我不认识字」不是药名（2026-09-20，端到端踩出来）────────────────

    /**
     * 老人那句真话的前半截。
     * <p>
     * 削掉句首的「我」之后剩「不认识字」——四个字、没有功能词、没有数量词、
     * 不是纯槽位值、也不是总量短语，<b>每一道门槛单看都过得去</b>，于是顶替成了药名。
     * 端到端的后果是：老人听到「『不认识字』您一共买了多少？」，再答两句，
     * 药箱里就真的多出一种叫「不认识字」的药。
     */
    @Test
    void 药名_我不认识字_不是药名() {
        assertNull(DrugBoxSlotParser.parseDrugName("我不认识字"));
        assertNull(DrugBoxSlotParser.parseDrugName("不认识字"));
        assertNull(DrugBoxSlotParser.parseDrugName("我看不清"));
        assertNull(DrugBoxSlotParser.parseDrugName("我不会弄"));
    }

    @Test
    void 药名_我不认识字这药怎么放到药箱里去_整句也抽不出药名() {
        // 整句里确实没有一个药名——「这药」是代词。抽不出来就该退回追问，不能硬凑一段
        assertNull(DrugBoxSlotParser.parseDrugName("我不认识字，这药怎么放到药箱里去啊"),
                "抽不出药名时返回 null，让上层去问他「这药叫什么名字」");
    }

    /**
     * 反证：真报了药名的整句照旧能抽出来——别把预防写成一律拒绝。
     */
    @Test
    void 药名_带自述的整句里有真药名时_照样抽得出来() {
        String name = DrugBoxSlotParser.parseDrugName("我不认识字，帮我加一盒999感冒灵颗粒");

        assertNotNull(name, "整句里有真药名时，前面的自述不能把它挡掉");
        assertTrue(name.contains("999感冒灵"), "实际: " + name);
    }

    /**
     * 「一天吃<b>三</b>次」——数字前面夹了个动词。
     * <p>
     * <b>为什么单拎出来一条（2026-09-21 少爷实测带出）</b>：老人补答时说的原话就是这句
     * （日志里它被 ASR 听成「你坚持三次」，所以第一次没被认出来；系统让他重说，他说的还是这句）。
     * 而 {@code TIMES_PER_DAY} 要求「一天」后面紧跟数字，夹一个「吃」就匹配不上，
     * 于是掉到最后那句兜底「光杆的『一天』= 每日一次」——<b>把一天三次记成一天一次</b>，
     * 不报错、他也不会发现，直到药吃少了。
     * <p>
     * <b>同一条 bug 的第二半（跑单测才看见）</b>：{@code DURATION} 的负向断言也被那个
     * 「吃」骗过去了，于是这一句<b>同时</b>被读成「疗程 1 天」。只测频率会漏掉它——
     * 频率对了、疗程却是凭空多出来的，老人点完「好」药盒里就多了个没人说过的结束日期。
     * 所以这一条把两半一起钉住：**夹动词的说法必须两处都认得**。
     */
    @Test
    void 频率_一天吃三次_不能掉成每日一次_也不能凭空多出疗程() {
        assertEquals("每日三次", DrugBoxSlotParser.parseFrequency("一天吃三次"));
        assertEquals("每日两次", DrugBoxSlotParser.parseFrequency("每天吃两回"));
        assertEquals("每日三次", DrugBoxSlotParser.parseFrequency("一日服三次"));
        // 不带动词的老说法照旧
        assertEquals("每日三次", DrugBoxSlotParser.parseFrequency("一天三次"));

        assertNull(DrugBoxSlotParser.parseDurationDays("一天吃三次"),
                "「一天吃三次」是在说频率，不是「吃一天」——不能凭空多出一个疗程");
        assertNull(DrugBoxSlotParser.parseDurationDays("一天三次"),
                "老说法同样不能被读成疗程（原先这条负向断言守的就是它，别改回去改了它）");
        // 真说疗程时照旧读得出来（别把预防写成一律拒绝）
        assertEquals(3, DrugBoxSlotParser.parseDurationDays("先吃三天"));
    }

    /**
     * 「两天吃一次」里的「两天」是<b>间隔</b>不是疗程（V18）。
     * <p>
     * 读反了的后果比"读不出来"严重得多：「两天吃一次、先吃两周」会被记成吃 2 天，
     * 而 2 天比间隔本身还短 —— 末次时刻就是第一次，这条提醒吃一顿就结束了。
     */
    @Test
    void 间隔短语_不被当成疗程天数() {
        assertNull(DrugBoxSlotParser.parseDurationDays("两天提醒我吃一次降压药"),
                "「两天…一次」是隔天吃，不是在说吃两天");
        assertEquals(14, DrugBoxSlotParser.parseDurationDays("两天吃一次，先吃两个星期"),
                "真正的疗程是「两个星期」，不能被前面的间隔抢走");
        assertEquals(7, DrugBoxSlotParser.parseDurationDays("三天吃一次，先吃一周"));
        // 「三天后」这种一次性说法同样不该凭空变成疗程
        assertNull(DrugBoxSlotParser.parseDurationDays("三天后提醒我复诊"));
    }
}
