package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationLogMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.ReminderLogMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.TodayPlanResponseDTO;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.ReminderLineService;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 用药日历的「同名多盒」与「取消今天剩余待服」两组行为。
 * <p>
 * 这两件事共用同一条业务判断——<b>「今天吃哪一盒」看的是上岗的那一盒，
 * 「这种药还有没有」看的是同名合计</b>。下面把这条判断的两侧都钉住：
 * 一侧是日历只排一行，另一侧是药没货了才取消那几顿。
 */
@ExtendWith(MockitoExtension.class)
class PlanServiceImplTest {

    private static final Long USER_ID = 1L;
    private static final Long DRUG_ID = 77L;

    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private MedicationLogMapper medicationLogMapper;
    @Mock private ReminderLogMapper reminderLogMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private UserMapper userMapper;
    /** 一周用药记录里的「用药提醒」那一行（2026-09-25 两线分开）—— 本类用例走不到它，只需占位 */
    @Mock private ReminderLineService reminderLineService;

    private PlanServiceImpl planService;

    /**
     * 纯单测里没有 MyBatis 启动流程，Lambda 条件（{@code MedicationPlan::getBoxItemId} 这类）
     * 会抛 {@code can not find lambda cache for this entity}。
     * <p>
     * 这不是测试写法的问题，而是那个异常<b>特别会骗人</b>：在线上的真实代码里，
     * 它一旦被「查库失败就跳过」的 catch 吞掉，功能就静默失效、接口照样返回 200
     * （{@code DrugNameNormalizer} 那一轮就栽在这上面）。
     * 所以这里把实体元信息补齐，让断言真的能看到 SQL，而不是让测试绕开它。
     */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, MedicationPlan.class);
        TableInfoHelper.initTableInfo(assistant, UserMedicineBox.class);
    }

    @BeforeEach
    void setUp() {
        planService = new PlanServiceImpl(medicationPlanMapper, medicationLogMapper, reminderLogMapper,
                drugBaseMapper, userMedicineBoxMapper, userMapper, reminderLineService);
    }

    // ── 同名多盒：日历只排一行 ──────────────────────────────────────────────

    @Test
    void 同名两盒_今天只排一行_先开封的那一盒上岗() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        // 今天已经有「晚上」这一行（日历是按「药+时段」一行记的）
        when(medicationPlanMapper.selectUserDailyPlans(USER_ID, today))
                .thenReturn(List.of(existingPlan(100L)));
        // 药箱里两盒同名：100 是 9/1 加的，200 是 9/15 加的
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(
                box(200L, LocalDateTime.of(2026, 9, 15, 10, 0)),
                box(100L, LocalDateTime.of(2026, 9, 1, 10, 0))));
        when(drugBaseMapper.selectBatchIds(any())).thenReturn(List.of(drug()));

        TodayPlanResponseDTO response = planService.generateDailyPlanFromMedicineBox(USER_ID);

        assertEquals(1, response.getItems().size(),
                "柜子里放两盒同名药，今天不该出现两行一模一样的「晚上·降压药」");
        assertEquals(100L, response.getItems().get(0).getBoxItemId(),
                "上岗的应当是先开封的那一盒（先买的先吃）——否则明天「吃的是哪一盒」会随数据库返回顺序摇摆");
    }

    @Test
    void 同一种药还有备货时_药箱查询必须排除已吃完的() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        when(medicationPlanMapper.selectUserDailyPlans(USER_ID, today)).thenReturn(List.of(existingPlan(100L)));
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of());

        planService.generateDailyPlanFromMedicineBox(USER_ID);

        ArgumentCaptor<Wrapper<UserMedicineBox>> captor = wrapperCaptor();
        verify(userMedicineBoxMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("remaining_quantity"),
                "吃完的药（剩余 0）不能被排进日历——否则会变成「列表里看不见、明天照样提醒吃」。实际: " + sql);
    }

    @Test
    void 不是同一种药_各自排一行_不许合并() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        when(medicationPlanMapper.selectUserDailyPlans(USER_ID, today))
                .thenReturn(List.of(existingPlan(100L)));
        UserMedicineBox other = box(300L, LocalDateTime.of(2026, 9, 2, 10, 0));
        other.setDrugId(88L);
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(
                box(100L, LocalDateTime.of(2026, 9, 1, 10, 0)), other));
        when(drugBaseMapper.selectBatchIds(any())).thenReturn(List.of(drug()));

        TodayPlanResponseDTO response = planService.generateDailyPlanFromMedicineBox(USER_ID);

        // 只有 77 号药今天有排期，88 号今天没排过 → 仍然只有一行；
        // 关键是「合并」只发生在同一种身份之内，两种药不会被并成一顿
        assertEquals(1, response.getItems().size());
    }

    // ── 药彻底没货：取消今天剩下那几顿 ──────────────────────────────────────

    @Test
    void 取消今天待服_改成已取消而不是漏服或删除() {
        when(medicationPlanMapper.update(any(), any())).thenReturn(2);

        int rows = planService.cancelTodayPendingPlans(USER_ID, 100L, DRUG_ID);

        assertEquals(2, rows);
        String sql = capturedUpdateSql();
        assertTrue(sql.contains("cancelled"),
                "要写成「已取消」：记漏服会冤枉老人（不是他忘了，是药没了），删了则查不出今天本该吃几顿。实际: " + sql);
        assertTrue(sql.contains("plan_date"),
                "只动今天，改昨天以前的行等于篡改历史记录。实际: " + sql);
        assertTrue(sql.contains("status") && sql.contains("box_item_id"),
                "既要按状态筛出还没服的那几顿（已吃下去的取消不掉），又要按盒子定位到这种药。实际: " + sql);
    }

    @Test
    void 取消今天待服_拿不到药品身份时只按盒子找_不外扩() {
        when(medicationPlanMapper.update(any(), any())).thenReturn(1);

        planService.cancelTodayPendingPlans(USER_ID, 100L, null);

        String sql = capturedUpdateSql();
        assertTrue(sql.contains("box_item_id"), "至少要按盒子找到它。实际: " + sql);
        assertFalse(sql.contains("drug_id"),
                "身份为空时按药品外扩会连别的药一起取消——那时系统并不知道这两盒是不是一种药。实际: " + sql);
    }

    @Test
    void 取消今天待服_一个定位条件都没有时直接返回不查库() {
        assertEquals(0, planService.cancelTodayPendingPlans(USER_ID, null, null));
        verify(medicationPlanMapper, org.mockito.Mockito.never()).update(any(), any());
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /**
     * 把 wrapper 拼成一段可读文本。
     * <p>
     * <b>必须带上参数值</b>：MyBatis-Plus 生成的 SQL 里值是占位符
     * （{@code status = #{ew.paramNameValuePairs.MPGENVAL1}}），
     * 只看 {@code getSqlSegment()} 是看不到「改成了 cancelled」的——
     * 那样这条测试就算把状态改错也发现不了。
     */
    @SuppressWarnings("rawtypes")
    private String capturedUpdateSql() {
        ArgumentCaptor<Wrapper<MedicationPlan>> captor = wrapperCaptor();
        verify(medicationPlanMapper).update(any(), captor.capture());
        Wrapper<MedicationPlan> wrapper = captor.getValue();
        String boundValues = String.valueOf(
                ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper) wrapper).getParamNameValuePairs());
        return wrapper.getSqlSegment() + " " + wrapper.getSqlSet() + " " + boundValues;
    }

    @SuppressWarnings("unchecked")
    private <T> ArgumentCaptor<Wrapper<T>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private MedicationPlan existingPlan(Long boxItemId) {
        MedicationPlan plan = new MedicationPlan();
        plan.setId(1L);
        plan.setUserId(USER_ID);
        plan.setDrugId(DRUG_ID);
        plan.setBoxItemId(boxItemId);
        plan.setPlanDate(LocalDate.now(BUSINESS_ZONE));
        plan.setTimeSlot("evening");
        plan.setDosageAtTime("1片");
        plan.setStatus(MedicationPlan.Status.PENDING.getCode());
        return plan;
    }

    private UserMedicineBox box(Long id, LocalDateTime createdAt) {
        UserMedicineBox item = new UserMedicineBox();
        item.setId(id);
        item.setUserId(USER_ID);
        item.setDrugId(DRUG_ID);
        item.setDosage("1片");
        item.setRemainingQuantity(new BigDecimal("10"));
        item.setStartDate(LocalDate.now(BUSINESS_ZONE).minusDays(30));
        item.setStatus(UserMedicineBox.Status.ACTIVE.getCode());
        item.setCreatedAt(createdAt);
        return item;
    }

    private DrugBase drug() {
        DrugBase base = new DrugBase();
        base.setId(DRUG_ID);
        base.setCommonName("苯磺酸氨氯地平片");
        base.setGenericName("苯磺酸氨氯地平片");
        return base;
    }
}
