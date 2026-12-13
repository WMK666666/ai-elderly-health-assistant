package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.model.enums.Severity;
import com.example.backend.service.PlanService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 缺药预警的消耗量算法。
 * <p>
 * 这块的依赖方向是<b>日历 → 药箱</b>（少爷 2026-09-18 定的方向）：
 * 一天吃多少，由「今天用药日历上排了几个时段、每顿多少」决定，
 * 不去读药箱自己的 dosage / frequency。这么改有两个具体原因，测试就是钉住它们：
 * <ol>
 *   <li><b>「每日两次」曾经被算成每天 1 次</b>——旧的 {@code parseFrequency} 中文数字表里
 *       没有「两」，于是「还能吃 20 天」实际只剩 10 天，预警来得太晚，
 *       老人药真没了才收到通知；</li>
 *   <li><b>用量/频率已改为非必填</b>（家里备的药本来就答不出用法），
 *       旧算法一见它们为空就整条跳过 —— 那会让缺药预警对大多数药静默失效。</li>
 * </ol>
 * 另有一条与消耗量无关、但同样会「静默说错话」的过滤：<b>过期药不许报缺药</b>，
 * 见 {@link #过期药不报缺药预警()}。
 */
@ExtendWith(MockitoExtension.class)
class MedicineShortageWarningTest {

    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private UserMapper userMapper;
    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private PlanService planService;

    private MedicineBoxServiceImpl service;

    private static final Long USER_ID = 6L;
    private static final Long BOX_ID = 99L;

    /**
     * 补实体元信息，让「查询条件里到底有没有这条过滤」能被断言看见。
     * <p>
     * 纯单测里没有 MyBatis 的启动流程，{@code LambdaQueryWrapper} 的 lambda 解析不了，
     * 一调 {@code getSqlSegment()} 就抛 {@code can not find lambda cache for this entity}。
     * 这个异常特别会骗人：真实代码里它一旦被「查库失败就跳过」的 catch 吞掉，
     * 功能就静默失效、接口照样返回 200。
     */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, UserMedicineBox.class);
    }

    @BeforeEach
    void setUp() {
        service = new MedicineBoxServiceImpl(userMedicineBoxMapper, userMapper,
                medicationPlanMapper, drugBaseMapper, planService);

        SysUser user = new SysUser();
        user.setId(USER_ID);
        when(userMapper.selectOne(any())).thenReturn(user);
    }

    // ── 消耗量从日历反推 ─────────────────────────────────────────────────────

    /** 两个时段各 1 包 → 每天 2 包；剩 10 包 → 还能吃 5 天 */
    @Test
    void 每日消耗按今天各时段用量之和_剩10吃5天() {
        givenBox(new BigDecimal("10"), "1包", "每日两次");
        givenTodayPlans("1包", "1包");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(new BigDecimal("2.00"), warning.getDailyConsumption(),
                "每日消耗应是两个时段的用量之和");
        assertEquals(5, warning.getRemainingDays().intValue());
    }

    /**
     * <b>核心回归：中文数字「两包」必须计入消耗。</b>
     * <p>
     * 旧实现只认阿拉伯数字与「半」，「两包」被算成 1 包 ⇒ 每天按 2 包算而不是 4 包，
     * 剩余天数会从 2 天算成 5 天。老人第 3 天就没药了，通知却还没发。
     */
    @Test
    void 中文数字用量两包要被算成2份_剩10吃2天() {
        givenBox(new BigDecimal("10"), null, null);
        givenTodayPlans("两包", "两包");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(new BigDecimal("4.00"), warning.getDailyConsumption(),
                "「两包」是 2 份；若被当成 1 份，剩余天数会算多一倍");
        assertEquals(2, warning.getRemainingDays().intValue());
    }

    /**
     * 药箱没写用量/频率（备用药的常态）时照样能算出预警 —— 这是把这两个字段
     * 改成非必填的前提条件：只要日历上有排期，消耗量就推得出来。
     */
    @Test
    void 药箱未填用量与频率_只要有日历排期就能预警() {
        givenBox(new BigDecimal("6"), null, null);
        givenTodayPlans("1片");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(6, warning.getRemainingDays().intValue());
        assertEquals("1片", warning.getDosage(),
                "药箱没写用量时应退到日历行上的用量显示，而不是留空");
    }

    // ── 算不出来时宁可不出预警 ───────────────────────────────────────────────

    /** 今天日历上没有这盒药的排期 → 「还能吃几天」无从谈起，不出预警 */
    @Test
    void 日历上没有排期_不出预警() {
        givenBox(new BigDecimal("10"), "1包", "每日两次");
        givenTodayPlans();

        assertTrue(service.getShortageWarnings(USER_ID).isEmpty());
    }

    /**
     * 剩余量未知 → 不出预警。
     * <p>
     * 刻意不补一个默认值：编个数出来，「还能吃几天」就成了假警报——
     * 与「有效期看不清就留空」是同一条原则。
     */
    @Test
    void 剩余量未知_不出预警而不是编一个默认值() {
        givenBox(null, "1包", "每日两次");

        assertTrue(service.getShortageWarnings(USER_ID).isEmpty());
    }

    /** 剩余量为 0 = 吃完了：药箱里都不显示了（软删除式），预警也跟着停 */
    @Test
    void 剩余量为0_视为吃完了_不再预警() {
        givenBox(BigDecimal.ZERO, "1包", "每日两次");

        assertTrue(service.getShortageWarnings(USER_ID).isEmpty(),
                "吃完了的药不该再报缺药——它在药箱里已经看不见了");
    }

    // ── 文案：0 天不等于「用尽」─────────────────────────────────────────────

    /**
     * <b>回归：剩 2 片、一天吃 3 片，剩余天数算出来是 0，但药还在柜子里。</b>
     * <p>
     * 报「已用尽」是假话 —— 他会以为药没了、以为系统替他清了，转头去翻药箱。
     * 真实意思是「今天就不够吃了」，那也正是他要做的事：今天就得买。
     */
    @Test
    void 剩余不够今天吃_文案不说用尽而说今天不够() {
        givenBox(new BigDecimal("2"), "1片", "每日三次");
        givenTodayPlans("1片", "1片", "1片");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(0, warning.getRemainingDays().intValue());
        assertEquals("今天的量都不够", warning.getWarningLevelDesc());
    }

    /** 正好剩一整天的量：这时说「只够今天」是实话，也比笼统一句「即将用尽」更让老人知道还剩多少 */
    @Test
    void 正好剩一天的量_文案说只够今天() {
        givenBox(new BigDecimal("3"), "1片", "每日三次");
        givenTodayPlans("1片", "1片", "1片");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(1, warning.getRemainingDays().intValue());
        assertEquals("只够今天", warning.getWarningLevelDesc());
    }

    /**
     * <b>核心回归（2026-09-19）：过期药不许报「快没了」。</b>
     * <p>
     * 药箱里的过期药从这天起不再被凌晨任务自动停用 —— 它要留在药箱里让老人看见、好去扔。
     * 于是它会带着 {@code status=active} 走进这里。若不排除，系统会对一盒已经不能吃的药说
     * 「还剩 3 天，建议提前购买」：轻则让他白跑一趟药店、买回一盒同款过期货，
     * 重则他把剩下那几片也吃了。
     * <p>
     * 判据是 {@code expiryDate < 今天}（到期当天还能吃），与前端 expiringDrugsResult、
     * getTodayExpiredMedicines 一处口径 —— 今天到期的药仍然要提醒他快没了。
     * <p>
     * 断言只能落在查询条件上：这里的 mapper 是 mock，不会真的按条件筛，
     * 所以只有盯住 SQL 片段才测得出「过滤到底加没加」。
     */
    @Test
    @SuppressWarnings("rawtypes")
    void 过期药不报缺药预警() {
        givenBox(new BigDecimal("2"), "1片", "每日一次");
        givenTodayPlans("1片");

        service.getShortageWarnings(USER_ID);

        ArgumentCaptor<Wrapper<UserMedicineBox>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMedicineBoxMapper).selectList(captor.capture());
        Wrapper<UserMedicineBox> wrapper = captor.getValue();
        // 必须带上参数值：MyBatis-Plus 生成的 SQL 里「今天」是个占位符
        // （expiry_date >= #{ew.paramNameValuePairs.MPGENVAL1}），
        // 只看 getSqlSegment() 看不出边界取的是哪一天
        String sql = wrapper.getSqlSegment() + " "
                + ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper) wrapper).getParamNameValuePairs();

        assertTrue(sql.contains("expiry_date"),
                "缺药预警的查询必须带上有效期条件，否则过期药会被算成「还能吃几天」；实际=" + sql);
        // 边界日必须按**业务时区**取：容器跑在 UTC，北京时间 0:00~8:00 这段裸用
        // LocalDate.now() 会拿到昨天 —— 那样这条断言只在白天成立、每天有 8 小时无故变红，
        // 而它要钉住的判据（"到期的当天还能吃"）本身与容器时区无关
        assertTrue(sql.contains(LocalDate.now(BUSINESS_ZONE).toString()),
                "「过期」的边界是今天：expiry_date 大于等于今天才留下；实际=" + sql);
        assertTrue(sql.toUpperCase().contains("IS NULL"),
                "有效期没填的药不能被这条过滤误伤 —— 未知不等于过期，NULL 要放行；实际=" + sql);
    }

    /** 剩余够吃很久的药不出现在预警列表里（列表只收 7 天以内的） */
    @Test
    void 剩余超过7天_不进预警列表() {
        givenBox(new BigDecimal("100"), "1包", "每日一次");
        givenTodayPlans("1包");

        assertTrue(service.getShortageWarnings(USER_ID).isEmpty());
    }

    // ── 同名多盒：按合计算，不盯着开封的那一盒 ────────────────────────────────

    /**
     * <b>核心回归（2026-09-19）：柜子里还有一整盒没拆时，不能按开封那盒算。</b>
     * <p>
     * 老人一次买两盒同名降压药很常见。只看开封的那一盒，它剩 2 片时系统就会喊
     * 「还能吃 2 天」，而柜子里还躺着一整盒。假警报比没警报更伤——
     * 喊多了他就不看了，真没药那天也不当回事。
     */
    @Test
    void 同名两盒_按合计算还能吃几天() {
        UserMedicineBox opened = box(BOX_ID, DRUG_ID, new BigDecimal("2"));
        UserMedicineBox spare = box(100L, DRUG_ID, new BigDecimal("3"));
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(opened, spare));
        givenTodayPlans("1片");

        MedicineShortageWarningDTO warning = singleWarning();

        assertEquals(5, warning.getRemainingDays().intValue(),
                "同名的两盒要加起来算（2+3=5 天）；只报 2 天是假警报");
        assertEquals(new BigDecimal("5"), warning.getRemainingQuantity(),
                "「还剩多少」也应当是合计，否则界面上的数字和天数对不上");
    }

    /** 组里有一盒数量没记清 → 合计就不可信，整组都不报（宁可不说，也不说错） */
    @Test
    void 同名两盒里有一盒数量没记清_整组不报() {
        UserMedicineBox opened = box(BOX_ID, DRUG_ID, new BigDecimal("2"));
        UserMedicineBox unknown = box(100L, DRUG_ID, null);
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(opened, unknown));
        // 刻意不 stub 今日计划：整组在算出「合计」那一步就该收手，根本不该去问日历

        assertTrue(service.getShortageWarnings(USER_ID).isEmpty(),
                "加上一个不知道多少的盒子，总数就算不准——那时候一个数字都不该报");
    }

    /** 取不到药品身份的药各自成一组：系统只有同一种身份才敢说「这两盒是一回事」 */
    @Test
    void 都是没有身份的盒_不许合并成一种药() {
        UserMedicineBox a = box(BOX_ID, null, new BigDecimal("2"));
        UserMedicineBox b = box(100L, null, new BigDecimal("2"));
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(a, b));
        givenTodayPlans("1片");

        List<MedicineShortageWarningDTO> warnings = service.getShortageWarnings(USER_ID);

        assertEquals(2, warnings.size(),
                "名字互不相同又都没有身份的两盒，合并起来算就是替老人决定它们是同一种药");
        assertEquals(2, warnings.get(0).getRemainingDays().intValue(),
                "各自按自己的 2 片算，而不是凑成 4 片");
    }

    /**
     * 「两天吃一次」的药，日历上不再天天有行。这时若仍照「有行那天吃多少＝每天吃多少」
     * 去算，剩余天数会被算少一半 —— 预警提前一倍时间喊「药快没了」，老人白跑一趟药店。
     */
    @Test
    void 间隔服药_每日消耗要按间隔摊薄() {
        // 剩余天数取得小小的是有意的：getShortageWarnings 只返回**不足 7 天**的那些，
        // 剩余量给多了（比如 10 片 / 每天 0.5 片 = 20 天）会被那个筛选摘掉，压根不进清单。
        givenBox(new BigDecimal("3"), "1片", "两天吃一次");
        givenTodayPlans("1片");

        List<MedicineShortageWarningDTO> warnings = service.getShortageWarnings(USER_ID);

        assertEquals(1, warnings.size());
        assertEquals(new BigDecimal("0.50"), warnings.get(0).getDailyConsumption(),
                "一天吃一片改成两天吃一片：平均每天消耗是 0.5 片");
        assertEquals(6, warnings.get(0).getRemainingDays().intValue(),
                "剩 3 片、两天才吃一片 ⇒ 能吃 6 天（不摊薄就成了 3 天，等于提前一倍时间喊他去买药）");
    }

    /**
     * 同上，「三天吃一次」剩余天数应是三倍，而不是照着当天那一行算成一样多。
     */
    @Test
    void 间隔服药_三天一次_剩余天数按三倍给() {
        // 同上：得让它落在「不足 7 天」的范围内，否则进不了 getShortageWarnings 的清单
        givenBox(new BigDecimal("2"), "1片", "三天吃一次");
        givenTodayPlans("1片");

        List<MedicineShortageWarningDTO> warnings = service.getShortageWarnings(USER_ID);

        assertEquals(1, warnings.size());
        assertEquals(new BigDecimal("0.33"), warnings.get(0).getDailyConsumption(),
                "三天吃一片 ⇒ 平均每天消耗 1/3 片");
        assertEquals(6, warnings.get(0).getRemainingDays().intValue(),
                "剩 2 片、三天吃一片 ⇒ 能吃 6 天（不摊薄就成了 2 天）");
    }

    // ── 脚手架 ───────────────────────────────────────────────────────────────

    private static final Long DRUG_ID = 77L;

    private void givenBox(BigDecimal remaining, String dosage, String frequency) {
        when(userMedicineBoxMapper.selectList(any()))
                .thenReturn(List.of(box(BOX_ID, null, remaining, dosage, frequency)));
    }

    private UserMedicineBox box(Long id, Long drugId, BigDecimal remaining) {
        return box(id, drugId, remaining, "1包", "每日两次");
    }

    private UserMedicineBox box(Long id, Long drugId, BigDecimal remaining,
                                String dosage, String frequency) {
        UserMedicineBox box = new UserMedicineBox();
        box.setId(id);
        box.setUserId(USER_ID);
        box.setDrugId(drugId);
        box.setDosage(dosage);
        box.setFrequency(frequency);
        box.setRemainingQuantity(remaining);
        return box;
    }

    private void givenTodayPlans(String... dosages) {
        List<MedicationPlan> plans = new java.util.ArrayList<>();
        for (String dosage : dosages) {
            MedicationPlan plan = new MedicationPlan();
            plan.setUserId(USER_ID);
            plan.setBoxItemId(BOX_ID);
            plan.setPlanDate(LocalDate.now(BUSINESS_ZONE));
            plan.setDosageAtTime(dosage);
            plans.add(plan);
        }
        when(medicationPlanMapper.selectList(any())).thenReturn(plans);
    }

    private MedicineShortageWarningDTO singleWarning() {
        List<MedicineShortageWarningDTO> warnings = service.getShortageWarnings(USER_ID);
        assertEquals(1, warnings.size(), "应恰好产生一条预警；实际=" + warnings);
        return warnings.get(0);
    }
}
