package com.example.backend.service.ai;

import com.example.backend.common.util.PackageSizeParser;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「药箱加药半成品」单测：缺什么、怎么问、补答怎么并进去。
 * <p>
 * 这里最要紧的一条是<b>「必填」与「要问」分成了两回事</b>：
 * 能不能写进药箱只取决于药名一项（{@code REQUIRED}），而<b>要问哪些</b>是四项
 * （{@code WANTED}：一次吃多少 / 一天吃几次 / 一共多少 / 有效期到什么时候）。
 * <p>
 * <b>2026-09-21（少爷拍板）把 WANTED 从「只问总量」扩成四项，推翻了原来的写法。</b>
 * 原主张是"老人自己提了吃法才问缺的那项，没提就别为难他"；少爷否掉的理由是
 * <b>老人不知道系统要填哪些字段</b>——他不知道还有个「一次吃多少」的空格等着，
 * 所以"他没提"不能当成"他不需要"。追问是系统的责任，答不答得上才是他的事。
 * <p>
 * 于是下面这几条断言盯的是配套机制，别为了让某一处看起来更省事而放松：
 * <ul>
 *   <li>四项都缺时<b>全都要问</b>，顺序固定（先问他最容易答的）；</li>
 *   <li>但<b>缺了照样写得进去</b>（{@code missingToCreate} 只认药名）——
 *       问不出来顶多是"算不出还能吃几天"，而这盒药必须进药箱，否则连过期提醒都没有；</li>
 *   <li>留空是<b>安全</b>的，编一个默认值才危险。</li>
 * </ul>
 */
class MedicineBoxDraftTest {

    @Test
    void 必填只剩药名_四项想要但都不必须() {
        assertEquals(List.of("drugName"), MedicineBoxDraft.REQUIRED,
                "能不能写进药箱只看药名：不知道是什么药，后面全是空转");
        assertEquals(List.of("dosage", "frequency", "totalQuantity", "expiryDate"),
                MedicineBoxDraft.WANTED,
                "四项都缺就都要问（2026-09-21 口径）；顺序是先问他最容易答的用量");
        assertFalse(MedicineBoxDraft.REQUIRED.contains("dosage"),
                "用量仍然不是必填：家里备的药（创可贴、碘伏）答不出「一次几片」，"
                        + "但答不出不等于不能记");
        assertFalse(MedicineBoxDraft.REQUIRED.contains("frequency"));
    }

    @Test
    void 缺项按顺序报出来_药名不在其中_想要的是四项() {
        assertEquals(List.of("drugName"), MedicineBoxDraft.missingToCreate(Map.of()),
                "能不能写只看药名");

        Map<String, Object> onlyName = new LinkedHashMap<>();
        onlyName.put("drugName", "阿司匹林");
        // 四项都缺照样写得进药箱（missingToCreate 为空），但每一缺项都还要问
        assertTrue(MedicineBoxDraft.missingToCreate(onlyName).isEmpty());
        assertEquals(List.of("dosage", "frequency", "totalQuantity", "expiryDate"),
                MedicineBoxDraft.wantedMissing(onlyName));
    }

    @Test
    void 只有空白的值等于没填() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "阿司匹林");
        args.put("totalQuantity", "   ");

        // 空白算没填，所以四项仍全缺（不能因为塞了个空格就跳过「一共多少」这一问）
        assertEquals(List.of("dosage", "frequency", "totalQuantity", "expiryDate"),
                MedicineBoxDraft.wantedMissing(args));
        assertTrue(MedicineBoxDraft.missingToCreate(args).isEmpty());
    }

    @Test
    void 药名齐了就不缺了_用法没说不算缺() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "阿司匹林");
        args.put("totalQuantity", 30);

        assertTrue(MedicineBoxDraft.missingToCreate(args).isEmpty(),
                "只说得出药名和一盒多少也要能记进药箱");
    }

    @Test
    void 补答能抽到的就覆盖_抽不到的留着() {
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("drugName", "999感冒灵");

        // 老人这句只说了用量
        Map<String, Object> merged = MedicineBoxDraft.merge(draft,
                DrugBoxSlotParser.parse("一次吃两片"));

        assertEquals("999感冒灵", merged.get("drugName"), "这句没提药名，不能被清掉");
        assertEquals("2片", merged.get("dosage"));
        assertFalse(merged.containsKey("frequency"), "没抽到的字段不该凭空出现");
    }

    @Test
    void 追问总量_老人答两盒_数连单位一起并进来() {
        // 单位必须跟着走：能不能变成药箱里那个数得看药品库的规格，
        // 而换算发生在工具侧 —— 这里丢了单位，工具就没法判断要不要乘一盒装量
        Map<String, Object> merged = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("两盒"));

        assertEquals(2, merged.get("totalQuantity"));
        assertEquals("盒", merged.get("totalQuantityUnit"));
    }

    @Test
    void 老人改口_新说的覆盖旧的() {
        // 「不是那个，是另一个」也要能改得动，否则追问就成了单向输入。
        // 覆盖药名现在需要一个理由（见 MedicineBoxDraft#mayWriteDrugName）：这里给的是
        // 「他明说在改口」——句首那个「是」；另一个理由则是「问的就是药名」（下面那条用例）。
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("drugName", "阿司匹林");

        Map<String, Object> merged = MedicineBoxDraft.merge(draft,
                DrugBoxSlotParser.parse("是布洛芬"), "是布洛芬", null);

        assertEquals("布洛芬", merged.get("drugName"));
    }

    @Test
    void 疗程也一起并进来_它是可选的但说了就得记() {
        Map<String, Object> merged = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("999感冒灵，最近一个星期睡前吃"));

        assertEquals(7, merged.get("durationDays"));
        assertEquals("睡前服用", merged.get("frequency"));
    }

    // ── 补答归位：靠「刚问的是哪一项」（2026-09-21 端到端实测挖出） ──────────
    //
    // 「两片」既像「一次吃多少」又像「一共多少」。旧代码两个槽位一起填，
    // 于是真正该问的「一共多少」被静默跳过，药箱里留下一个老人没说过的总量，
    // 缺药预警就按这个编出来的数算「还能吃几天」。

    @Test
    void 归位_问用量时答两片_只填用量总量接着问() {
        Map<String, Object> filled = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("两片"), "两片", "dosage");

        assertEquals("2片", filled.get("dosage"));
        assertFalse(filled.containsKey("totalQuantity"), "「一共多少」还得接着问，不能被这句填掉");
    }

    @Test
    void 归位_问总量时答两片_只填总量() {
        Map<String, Object> filled = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("两片"), "两片", "totalQuantity");

        assertEquals(2, filled.get("totalQuantity"));
        assertEquals("片", filled.get("totalQuantityUnit"));
        assertFalse(filled.containsKey("dosage"), "问的是总量，就不能顺手当成一次吃两片");
    }

    @Test
    void 归位_带着独有标记时照标记走_不看问的是哪一项() {
        // 「一共30片」里那个数是总量 —— 这句话自己已经说清了，不需要靠上下文猜
        Map<String, Object> filled = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("一共30片"), "一共30片", "dosage");

        assertEquals(30, filled.get("totalQuantity"));
        assertFalse(filled.containsKey("dosage"));
    }

    @Test
    void 归位_答的是别的槽位_两可的那个数两项都不填() {
        // 他在答有效期却说了「两片」：这个数指什么不知道，不猜（与「只抽不猜」同一条尺子）
        Map<String, Object> filled = MedicineBoxDraft.merge(Map.of(),
                DrugBoxSlotParser.parse("两片"), "两片", "expiryDate");

        assertFalse(filled.containsKey("dosage"));
        assertFalse(filled.containsKey("totalQuantity"));
    }

    @Test
    void 药名_答别的槽位时抽出的像名字的东西_不能顶掉药名() {
        // F3 的实例：老人答有效期说「明年三月」，它被当成药名把「红花油」顶掉，
        // 确认话术变成「您是让我把『明年三月』记到药箱里」。
        // 第一道闸是「日期不算药名」（DrugBoxSlotParser），这里是第二道：
        // 问的不是药名时，药名一律只填空、不覆盖。
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("drugName", "红花油");

        Map<String, Object> merged = MedicineBoxDraft.merge(draft,
                DrugBoxSlotParser.parse("红花油片"), "红花油片", "expiryDate");

        assertEquals("红花油", merged.get("drugName"), "他答的不是药名，就不能改药名");
    }

    @Test
    void 药名_问的就是药名时_改口照样覆盖得动() {
        // 「不是那个，是另一个」要能改得动，否则追问就成了单向输入
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("drugName", "阿司匹林");

        Map<String, Object> merged = MedicineBoxDraft.merge(draft,
                DrugBoxSlotParser.parse("是布洛芬"), "是布洛芬", "drugName");

        assertEquals("布洛芬", merged.get("drugName"));
    }

    @Test
    void 药名_问的是别的槽位但明说改口_也覆盖得动() {
        // 他在答用量时突然说「不是那个，是布洛芬」——这是明说要换药，不能当没听见
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("drugName", "阿司匹林");

        Map<String, Object> merged = MedicineBoxDraft.merge(draft,
                DrugBoxSlotParser.parse("不是那个，是布洛芬"), "不是那个，是布洛芬", "dosage");

        assertEquals("布洛芬", merged.get("drugName"));
    }

    @Test
    void 问药名时不带主语_问到用量时带上已知药名() {
        String nameQuestion = MedicineBoxDraft.questionFor("drugName", Map.of());
        assertTrue(nameQuestion.contains("名字"), "实际: " + nameQuestion);

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "999感冒灵");
        String dosageQuestion = MedicineBoxDraft.questionFor("dosage", args);
        assertTrue(dosageQuestion.contains("999感冒灵"),
                "老人不用重说药名，话术里带上更省事。实际: " + dosageQuestion);

        String freqQuestion = MedicineBoxDraft.questionFor("frequency", args);
        assertTrue(freqQuestion.contains("999感冒灵"), "实际: " + freqQuestion);
    }

    @Test
    void 问总量_知道一盒装量就问盒数_老人不必拆开盒子数() {
        String question = MedicineBoxDraft.questionFor("totalQuantity",
                Map.of("drugName", "感冒灵颗粒"),
                new PackageSizeParser.PackageSize(new BigDecimal("9"), "袋"));

        assertTrue(question.contains("9袋"), "要把装量念出来，老人才答得上盒数。实际: " + question);
        assertTrue(question.contains("几盒"), "实际: " + question);
    }

    @Test
    void 问总量_拿不到装量就退回通用问法_不硬编一个数() {
        String question = MedicineBoxDraft.questionFor("totalQuantity",
                Map.of("drugName", "某某糖浆"), null);

        assertFalse(question.contains("盒是"), "拿不到装量就不能编一个念给老人。实际: " + question);
        assertTrue(question.contains("一共") && question.contains("多少"), "实际: " + question);
    }

    @Test
    void 认不出的槽位也要有话说_不能给老人念一句空话() {
        assertFalse(MedicineBoxDraft.questionFor("谁知道呢", Map.of()).isBlank());
        assertFalse(MedicineBoxDraft.questionFor(null, Map.of()).isBlank());
    }

    // ── 追问用量的「举例」要跟着剂型走（2026-09-22 少爷实测截图） ────────────
    //
    // 原话术写死「比如『一片』或者『半片』」。老人手上如果是袋装颗粒冲剂，
    // 这句话就在教他说一个他自己都不会说的答案：他照着自己那袋答「一次吃一包」，
    // 而系统既不认「包」（见 DrugBoxSlotParserTest）、举例又是「片」——
    // 他答也不是、不答也不是。截图里那一幕正是这个。
    //
    // 尺子与「一共买了多少」那条一致：举例只能是"他手上那盒药真的会出现的答案"，
    // 也就是我们接得住的答案。认得剂型就举对应量词，认不出才退回「片」。

    @Test
    void 追问用量_颗粒举袋或包_不许举片() {
        String q = MedicineBoxDraft.questionFor("dosage",
                Map.of("drugName", "复方感冒灵颗粒"));
        assertTrue(q.contains("一袋") || q.contains("一包"), "实际: " + q);
        assertFalse(q.contains("一片"), "袋装颗粒不该教老人说「一片」。实际: " + q);
    }

    @Test
    void 追问用量_剂型不同举例不同_胶囊举粒口服液举支贴剂举贴() {
        assertTrue(MedicineBoxDraft.questionFor("dosage",
                        Map.of("drugName", "阿莫西林胶囊")).contains("一粒"),
                "胶囊该举「粒」");
        assertTrue(MedicineBoxDraft.questionFor("dosage",
                        Map.of("drugName", "某某止咳糖浆")).contains("一支"),
                "口服液/糖浆该举「支」");
        assertTrue(MedicineBoxDraft.questionFor("dosage",
                        Map.of("drugName", "云南白药膏药")).contains("一贴"),
                "贴剂该举「贴」");
    }

    @Test
    void 追问用量_认不出剂型才退回片() {
        String q = MedicineBoxDraft.questionFor("dosage", Map.of("drugName", "阿司匹林"));
        assertTrue(q.contains("一片") || q.contains("半片"),
                "认不出剂型时保留片剂举例做兜底。实际: " + q);
    }

    @Test
    void 追问用量的举例_必须是我们接得住的答案() {
        // 这条把两半钉在一起：话术举的例 = 解析器认的量词。
        // 引导的答案接不住，老人照着念也是白念 —— 这正是截图那一幕的根因。
        DrugBoxSlotParser.Slots parsed = DrugBoxSlotParser.parse("一次吃一包");
        assertEquals("1包", parsed.dosage(),
                "话术举例: " + MedicineBoxDraft.questionFor("dosage",
                        Map.of("drugName", "复方感冒灵颗粒")));
    }
}
