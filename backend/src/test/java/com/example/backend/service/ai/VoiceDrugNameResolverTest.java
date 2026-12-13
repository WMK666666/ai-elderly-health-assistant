package com.example.backend.service.ai;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.backend.common.util.DrugNameNormalizer;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.service.MedicineBoxService;
import com.example.backend.service.PlanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 药名纠错前置检查单测。
 * <p>
 * 这个类有几个容易写错、写错了又不报错的地方，测试主要钉它们：
 * <ol>
 *   <li><b>候选从哪取</b>：建提醒取药箱、标记已服取今日计划、加药取药品库、改用法取药箱显示名。
 *       取错源不会崩，只会「反问完照样配不上」，白白多问老人一句；</li>
 *   <li><b>候选登记哪些名字</b>：判据是<b>候选词表必须等于工具匹配的词表</b>——
 *       登记少了会把同一件药的另一个名字（屏幕上明明写着）当成听岔、白问一句；
 *       登记多了会「不反问 + 配不上」造成静默失配。多一个少一个都要有实测依据，
 *       别凭方法名推断（这里踩过：注释说的 {@code resolveDrugName} 早已不存在）；</li>
 *   <li><b>纠正写回哪里</b>：建提醒的正文（content）才是到点播报出来的那句话，
 *       只改 drugName 不改 content，老人到点听到的还是那个错名。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class VoiceDrugNameResolverTest {

    private static final Long USER_ID = 1L;

    @Mock private MedicineBoxService medicineBoxService;
    @Mock private PlanService planService;
    @Mock private DrugBaseMapper drugBaseMapper;

    private VoiceDrugNameResolver resolver;
    private final DrugNameNormalizer normalizer = new DrugNameNormalizer();

    @BeforeEach
    void setUp() {
        resolver = new VoiceDrugNameResolver(new DrugNameSuggester(normalizer),
                medicineBoxService, planService, drugBaseMapper);
    }

    // ── 建提醒：候选取药箱 ──────────────────────────────────────────────────

    @Test
    void 建提醒_正文里的错药名_要连动词一起重建() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(box("阿司匹林"), box("苯磺酸氨氯地平片")));

        // 规则层走的就是这条路：参数里没有 drugName，药名混在 content 里
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃阿斯匹林");
        args.put("delayMinutes", 30);

        Optional<VoiceDrugNameResolver.Correction> result =
                resolver.resolve(USER_ID, "create_reminder", args);

        assertTrue(result.isPresent(), "「吃阿斯匹林」里的错字必须被发现");
        assertEquals("阿司匹林", result.get().candidate());
        assertEquals("吃阿司匹林", result.get().correctedArguments().get("content"),
                "动词「吃」要留着，念出来才是老人自己的说法");
        assertEquals("阿司匹林", result.get().correctedArguments().get("drugName"));
        assertEquals("您说的是不是「阿司匹林」？", result.get().question());
    }

    @Test
    void 建提醒_药名单独给时_正文里那处同名片段也要一起换() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(box("阿司匹林")));

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "吃阿斯匹林，两片");
        args.put("drugName", "阿斯匹林");

        Map<String, Object> corrected = resolver.resolve(USER_ID, "create_reminder", args)
                .orElseThrow().correctedArguments();

        assertEquals("吃阿司匹林，两片", corrected.get("content"),
                "正文没跟着改的话，到点播报给老人的还是错名——而正文才是播报的那句话");
        assertEquals("阿司匹林", corrected.get("drugName"));
    }

    @Test
    void 建提醒_名字本来对得上_不反问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(box("阿司匹林")));

        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "吃阿司匹林")).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "吃药", "drugName", "阿司匹林")).isEmpty());
    }

    @Test
    void 建提醒_差得远的正文_不反问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(box("阿司匹林")));

        // 「提醒我八点关煤气」这种正文里根本没有药名，不能因为药箱里有药就瞎问
        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "关煤气")).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "量血压")).isEmpty());
    }

    @Test
    void 建提醒_药箱为空_没候选可问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active")).thenReturn(List.of());

        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "吃阿斯匹林")).isEmpty());
    }

    @Test
    void 药箱里的未知药品占位名_不能当候选念给老人() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(box("未知药品")));

        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "吃阿斯匹林")).isEmpty(),
                "「未知药品」不是药名，念出来老人只会更糊涂");
    }

    // ── 建提醒：同一件药的「另一个名字」不该被当成听岔（T6-9）────────────────
    //
    // 数据库里的真实数据（drug_base id=11）：
    //   generic_name = 阿司匹林肠溶片    trade_name = 拜阿司匹灵    common_name = 拜耳阿司匹林
    // 药箱显示名取的是 common_name，所以老人口中的**通用名**在候选里「查无此名」，
    // 而字符集相似度 4/9 = 0.44 又刚好越过 0.3 阈值 —— 于是就出现了
    // 「老人说的是标准通用名，系统却反问他『您说的是不是拜耳阿司匹林？』」。
    // 那不是听岔，那是同一件药的另一个名字。

    @Test
    void 建提醒_说通用名而药箱显示俗名_同一件药_不反问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(boxWithNames("拜耳阿司匹林", "阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                        Map.of("content", "吃阿司匹林肠溶片")).isEmpty(),
                "老人说的是这件药的通用名，本来就能对上，不该反问他『是不是拜耳阿司匹林』");
    }

    @Test
    void 建提醒_说商品名_也属于同一件药_不反问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(boxWithNames("拜耳阿司匹林", "阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        // 「拜阿司匹灵」是 trade_name，与显示名「拜耳阿司匹林」相似度 0.57，原来也会被反问
        assertTrue(resolver.resolve(USER_ID, "create_reminder",
                        Map.of("content", "吃拜阿司匹灵")).isEmpty(),
                "商品名同属这件药，不该反问");
    }

    @Test
    void 建提醒_真的听岔了_仍然要问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(boxWithNames("拜耳阿司匹林", "阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        // 边界：放宽的只是「同一件药的别的名字」，真错字（司→斯）不在任何官方名里，
        // 必须照旧问出来 —— 否则纠错功能就白做了
        Optional<VoiceDrugNameResolver.Correction> result =
                resolver.resolve(USER_ID, "create_reminder", Map.of("content", "吃阿斯匹林"));

        assertTrue(result.isPresent(), "「阿斯匹林」不在任何官方名里，是真错字，必须问");
        assertEquals("拜耳阿司匹林", result.get().candidate());
    }

    // ── 标记已服/漏服：候选取今日计划 ───────────────────────────────────────

    @Test
    void 标记已服_候选取今日未服计划_而不是药箱() {
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(3L)));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        Optional<VoiceDrugNameResolver.Correction> result =
                resolver.resolve(USER_ID, "mark_dose_taken", Map.of("drugName", "氨氯地瓶"));

        assertTrue(result.isPresent());
        assertEquals("苯磺酸氨氯地平片", result.get().candidate());
        verify(medicineBoxService, never()).getMedicineBoxList(anyLong(), anyString());
    }

    @Test
    void 已删除的标记漏服_不再查库也不反问() {
        // 2026-09-25：mark_dose_missed 随「跳过」整体删除，它已从 DRUG_NAME_TOOLS 摘掉。
        // 万一模型还吐这个工具名，纠错环节不该为它跑一趟库、更不该拿着一份候选去反问老人
        // —— 反问本身就是"这事还能办"的暗示，而这条路已经不办了。
        assertTrue(resolver.resolve(USER_ID, "mark_dose_missed",
                Map.of("drugName", "氨氯地瓶")).isEmpty());
        verify(planService, never()).list(anyPlanQuery());
    }

    @Test
    void 标记已服_老人说的简称能被全名包含_工具本来就能配上_不反问() {
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(3L)));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        // 工具的匹配就是 name.contains(drugName)，「氨氯地平」本来就能命中
        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken",
                Map.of("drugName", "氨氯地平")).isEmpty());
    }

    @Test
    void 标记已服_说屏幕上的俗名_不再被反问() {
        // 2026-09-22 少爷实测：说「我晚上的三九感冒灵已经吃了」，系统反问
        // 「您说的是不是「感冒灵颗粒」？」—— 而用药日历上显示的是「三九感冒灵」。
        // 他被要求确认一个自己看不见的名字，只能干瞪眼。
        // 真实数据（drug_base id=1）：俗名 三九感冒灵 / 通用名 感冒灵颗粒 / 商品名 999感冒灵。
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(1L)));
        when(drugBaseMapper.selectById(1L))
                .thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));

        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken",
                        Map.of("drugName", "三九感冒灵")).isEmpty(),
                "屏幕上就写着这个名字，不该反问");
    }

    @Test
    void 标记已服_说商品名_也算同一件药_不反问() {
        // ⚠️ 这一条 2026-09-22 翻过断言：原断言是「必须照旧反问，因为工具只按通用名匹配」，
        // 依据是 AiToolServiceImpl.resolveDrugName（那个方法现在根本不存在）。
        // 实测当前工具：markDoseTaken → matchTodayDoses → drugNamesOf(plan)，
        // 拿的是俗名/通用名/商品名三个名字做「一个包含另一个」的比对
        // （原先 markDoseMissed 里也是同一份写法，该工具已于 2026-09-25 随「跳过」删除）。
        // 所以商品名本来就配得上，
        // 反倒要在这里反问一句，等于让老人确认一个他自己没说过的名字。
        // 钉住新判据：候选登记的名字必须与工具匹配的名字完全一致。
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(11L)));
        when(drugBaseMapper.selectById(11L))
                .thenReturn(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林"));

        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken",
                        Map.of("drugName", "拜阿司匹灵")).isEmpty(),
                "商品名工具也能配对，不必反问");
        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken",
                        Map.of("drugName", "拜耳阿司匹林")).isEmpty(),
                "俗名同理");
    }

    @Test
    void 标记已服_真听岔了才反问_且念的是屏幕上那个名字() {
        // 听岔（三个名字都不是）时才反问，而反问里念的必须是屏幕主名（俗名优先），
        // 他抬头才能在用药日历上对上——「您说的是不是「三九感冒灵」？」而不是「感冒灵颗粒」
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(1L)));
        when(drugBaseMapper.selectById(1L))
                .thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));

        Optional<VoiceDrugNameResolver.Correction> result =
                resolver.resolve(USER_ID, "mark_dose_taken", Map.of("drugName", "三九感灵"));

        assertTrue(result.isPresent(), "「三九感灵」不是这件药的任何名字，是真听岔了");
        assertEquals("三九感冒灵", result.get().candidate(),
                "反问里念的必须是屏幕上那个主名");
    }

    @Test
    void 标记已服_老人没说药名_没有可比对的对象_不反问() {
        // 「我吃过了」由 WriteActionPolicy 走确认流程去问是哪一种药，这里不该抢着反问
        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken", Map.of()).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken", Map.of("drugName", "  ")).isEmpty());
        verify(planService, never()).list(anyPlanQuery());
    }

    @Test
    void 今日没有未服计划_没候选可问() {
        when(planService.list(anyPlanQuery())).thenReturn(List.of());

        assertTrue(resolver.resolve(USER_ID, "mark_dose_taken",
                Map.of("drugName", "氨氯地平")).isEmpty());
    }

    // ── 加药箱：候选取药品库全库 ────────────────────────────────────────────
    //
    // 这条路与上面两条最根本的差别：候选**不能拿老人说的那个名字去查库**。
    // 那个名字之所以需要纠错，正是因为它在库里查不到 —— 「阿斯匹林」LIKE 不进
    // 「阿司匹林肠溶片」，照着错名搜只会搜出空集，纠错在最该起作用的一刻静默失效。
    // 所以候选是全量取的（drug_base 目前 96 行）。

    @Test
    void 加药_库里这件药老人说错了字_反问并纠正成通用名() {
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        Optional<VoiceDrugNameResolver.Correction> result = resolver.resolve(USER_ID,
                "add_medicine_box", Map.of("drugName", "阿斯匹林", "dosage", "1片", "frequency", "每日一次"));

        assertTrue(result.isPresent(), "「阿斯匹林」听岔了，必须问一句再往药箱里写");
        assertEquals("阿司匹林肠溶片", result.get().candidate(),
                "念给老人的应当是通用名：它既是工具最终写进药箱、以后一直显示给他的名字，"
                        + "也是库里必定匹配得上的名字");
        assertEquals("阿司匹林肠溶片", result.get().correctedArguments().get("drugName"));
    }

    @Test
    void 加药_纠正只换药名_用法原样留着() {
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("drugName", "阿斯匹林");
        args.put("dosage", "半片");
        args.put("frequency", "每晚一次");
        args.put("durationDays", 7);

        Map<String, Object> corrected = resolver.resolve(USER_ID, "add_medicine_box", args)
                .orElseThrow().correctedArguments();

        assertEquals("阿司匹林肠溶片", corrected.get("drugName"));
        assertEquals("半片", corrected.get("dosage"), "用量没听错，不能被纠错顺手改掉");
        assertEquals("每晚一次", corrected.get("frequency"));
        assertEquals(7, corrected.get("durationDays"));
    }

    @Test
    void 加药_说通用名或商品名_工具本来就能匹配_不反问() {
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                Map.of("drugName", "阿司匹林肠溶片")).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                        Map.of("drugName", "拜阿司匹灵")).isEmpty(),
                "工具比对通用名与商品名（firstTrusted），说商品名本来就能落上 drug_id");
    }

    @Test
    void 加药_说俗名_必须反问_因为工具只比通用名和商品名() {
        // ⚠️ 刻意钉住「俗名不算命中」，这条一旦被改坏就是静默失配。
        //
        // 真实数据（drug_base id=11）：通用名 阿司匹林肠溶片、商品名 拜阿司匹灵、俗名 拜耳阿司匹林
        // ——「拜耳阿司匹林」正是印在老人药盒上的字，他极可能就这么说。
        // 而工具 resolveDrugForBox 的比对范围只有通用名与商品名（firstTrusted），
        // 俗名一个都不在：库里的搜索能 LIKE 到那一行，但 trusted 的判据是互相包含，
        // 「拜耳阿司匹林」与「阿司匹林肠溶片」谁都不含谁 → 落不上 drug_id。
        //
        // 所以唯一能救的是纠错反问。若把俗名也登记成身份，这一句会被判成
        // 「说对了、不反问」，紧接着工具配不上：药箱里只留一个没有 drug_id 的名字、
        // 今天排不了提醒，可他还以为排上了。静默失配比多问一句糟得多。
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        Optional<VoiceDrugNameResolver.Correction> result =
                resolver.resolve(USER_ID, "add_medicine_box", Map.of("drugName", "拜耳阿司匹林"));

        assertTrue(result.isPresent(), "俗名换不来 drug_id，必须反问并纠正成通用名");
        assertEquals("阿司匹林肠溶片", result.get().candidate());
    }

    @Test
    void 加药_俗名与通用名毫无共同字_纠错无能为力_由工具的话术兜底() {
        // 这条记录的是一个**已知能力边界**，不是期望的产品行为：
        // 相似度是字符集 Jaccard，「扑热息痛」对「对乙酰氨基酚片」交集为 0，
        // 无论候选怎么取都算不出相似度，纠错不可能凭空问出这一句。
        // 这种说法的兜底在工具那一侧——resolveDrugForBox 落不上 drug_id 时会明确告诉老人
        // 「这药在药品库里没查到，今天先没法给它排提醒，您让家里人对一下药盒上的名字」，
        // 而不是假装排上了。想从根上解决得让工具也认俗名，
        // 但库里俗名有短而歧义的（id=2 的俗名「感冒灵」指的却是复方氨酚烷胺片），
        // 直接放宽会静默匹配错药，得单独设计。
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("对乙酰氨基酚片", "泰诺林", "扑热息痛")));

        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                Map.of("drugName", "扑热息痛")).isEmpty());
    }

    @Test
    void 加药_库里同通用名的多行_归并成一件药() {
        // 数据库真实数据：id=1 与 id=6 的通用名都是「感冒灵颗粒」，
        // 商品名分别是 999感冒灵 与 三九感冒灵。归并后两个商品名都算这件药的名字，
        // 说哪个都不该反问 —— 工具比对商品名，本来就落得上
        when(drugBaseMapper.selectList(anyDrugQuery())).thenReturn(List.of(
                drug("感冒灵颗粒", "999感冒灵", null),
                drug("感冒灵颗粒", "三九感冒灵", null)));

        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                Map.of("drugName", "999感冒灵")).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                Map.of("drugName", "三九感冒灵")).isEmpty());
    }

    @Test
    void 加药_库里真没有这个药_不硬凑一个候选() {
        when(drugBaseMapper.selectList(anyDrugQuery()))
                .thenReturn(List.of(drug("阿司匹林肠溶片", "拜阿司匹灵", "拜耳阿司匹林")));

        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                        Map.of("drugName", "二甲双胍")).isEmpty(),
                "库里没有像的，硬凑一个候选问出去只会让老人更糊涂（相似度不到阈值就不问）");
    }

    @Test
    void 加药_药品库为空_没候选可问() {
        when(drugBaseMapper.selectList(anyDrugQuery())).thenReturn(List.of());

        assertTrue(resolver.resolve(USER_ID, "add_medicine_box",
                Map.of("drugName", "阿斯匹林")).isEmpty());
    }

    // ── 改用法：候选取药箱显示名 ────────────────────────────────────────────
    //
    // 与加药那条路刻意不同：改用法没有任何「换一件药」的余地（药名不可改），
    // 它只是要在药箱里认出是哪一盒，而工具比的就是显示名这一个名字。

    @Test
    void 改用法_候选取药箱显示名_而不是药品库() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(boxWithNames("拜耳阿司匹林", "阿司匹林肠溶片",
                        "拜阿司匹灵", "拜耳阿司匹林")));

        Optional<VoiceDrugNameResolver.Correction> result = resolver.resolve(USER_ID,
                "update_medicine_box", Map.of("drugName", "阿司匹林肠溶片", "frequency", "每日两次"));

        assertTrue(result.isPresent());
        assertEquals("拜耳阿司匹林", result.get().candidate(),
                "工具 matchBoxItems 比的是药箱显示名，纠正必须换成它，否则改完照样找不到那一盒");
        verify(drugBaseMapper, never()).selectList(anyDrugQuery());
    }

    @Test
    void 改用法_显示名说对了_不反问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenReturn(List.of(boxWithNames("拜耳阿司匹林", "阿司匹林肠溶片",
                        "拜阿司匹灵", "拜耳阿司匹林")));

        assertTrue(resolver.resolve(USER_ID, "update_medicine_box",
                Map.of("drugName", "拜耳阿司匹林", "frequency", "每日两次")).isEmpty());
    }

    @Test
    void 改用法_药箱为空_没候选可问() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active")).thenReturn(List.of());

        assertTrue(resolver.resolve(USER_ID, "update_medicine_box",
                Map.of("drugName", "阿司匹林肠溶片", "frequency", "每日两次")).isEmpty());
    }

    // ── 不该介入的场景 ──────────────────────────────────────────────────────

    @Test
    void 只读工具_不查库不反问() {
        assertTrue(resolver.resolve(USER_ID, "query_medicine_box", Map.of()).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "query_today_reminders", Map.of()).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "create_medication_plan", Map.of()).isEmpty());
        verify(medicineBoxService, never()).getMedicineBoxList(anyLong(), anyString());
        verify(planService, never()).list(anyPlanQuery());
        verify(drugBaseMapper, never()).selectList(anyDrugQuery());
    }

    @Test
    void 参数不完整_安全返回空() {
        assertTrue(resolver.resolve(null, "create_reminder", Map.of("content", "吃药")).isEmpty());
        assertTrue(resolver.resolve(USER_ID, null, Map.of()).isEmpty());
        assertTrue(resolver.resolve(USER_ID, "create_reminder", null).isEmpty());
    }

    @Test
    void 查候选失败_跳过纠错而不是把老人正在办的事弄挂() {
        when(medicineBoxService.getMedicineBoxList(USER_ID, "active"))
                .thenThrow(new RuntimeException("数据库忙"));

        assertFalse(resolver.resolve(USER_ID, "create_reminder",
                Map.of("content", "吃阿斯匹林")).isPresent(),
                "纠错是锦上添花的一步，查库失败应当静默跳过，不能把异常抛给语音链路");
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /** IService 有两个 list 重载，直接写 any() 编译器分不清调哪个 */
    private static Wrapper<MedicationPlan> anyPlanQuery() {
        return ArgumentMatchers.any();
    }

    /** BaseMapper.selectList 也有单参/双参两个重载，同样要显式给目标类型 */
    private static Wrapper<DrugBase> anyDrugQuery() {
        return ArgumentMatchers.any();
    }

    private MedicineBoxResponse box(String drugName) {
        MedicineBoxResponse response = new MedicineBoxResponse();
        response.setDrugName(drugName);
        return response;
    }

    /**
     * 药箱条目要带上三个名字字段，才能验「同一件药的别的名字」。
     * 现实里 {@code drugName}（显示名）取的是 common_name，另外两个字段也一并返回，
     * 所以不需要额外查库。
     */
    private MedicineBoxResponse boxWithNames(String drugName, String genericName,
                                            String tradeName, String commonName) {
        MedicineBoxResponse response = box(drugName);
        response.setGenericName(genericName);
        response.setTradeName(tradeName);
        response.setCommonName(commonName);
        return response;
    }

    private MedicationPlan plan(Long drugId) {
        MedicationPlan plan = new MedicationPlan();
        plan.setId(9L);
        plan.setUserId(USER_ID);
        plan.setDrugId(drugId);
        plan.setPlanDate(LocalDate.now(BUSINESS_ZONE));
        plan.setStatus(MedicationPlan.Status.PENDING.getCode());
        return plan;
    }

    private DrugBase drug(String genericName, String tradeName, String commonName) {
        DrugBase drug = new DrugBase();
        drug.setGenericName(genericName);
        drug.setTradeName(tradeName);
        drug.setCommonName(commonName);
        return drug;
    }
}
