package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.common.BusinessException;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.EmergencyEventMapper;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.MedicationLogMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.MedicationWeeklyReportMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.WeeklyReportRequest;
import com.example.backend.model.dto.WeeklyReportResponse;
import com.example.backend.model.entity.GuardianElderRelation;
import com.example.backend.model.entity.MedicationLog;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.MedicationWeeklyReport;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.PlanService;
import com.example.backend.service.ReminderLineService;
import com.example.backend.service.SmsNotificationService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「补服」（{@code late_taken}）的<b>扳机测试</b>。
 *
 * <p>这个新状态码有两种被后人不知不觉改坏的方式，而且<b>都不会报错</b>：</p>
 *
 * <ol>
 *   <li>{@code MedicationPlan.Status.fromCode} 对<b>未知码默认返回 PENDING</b>。
 *       哪天有人把 {@code LATE_TAKEN} 从枚举里删掉、或改了它的码值，
 *       补服就会被静静算成「待服用」—— 按时服药率的<b>分母被撑大</b>，
 *       数字看着还像正常的，没人会想到去查。</li>
 *   <li>{@code late_taken} 哪天被并进 {@code takenCount}，等于把「晚了几小时」洗成「按时」，
 *       本轮堵老人端就白堵了。所以下面把它钉在"分子分母都不进"上。</li>
 * </ol>
 *
 * <p>另外把补服落库那四道闸门也钉住 —— 少一道就会出脏数据
 * （没绑的人也能记、不是漏服也能记、三周前也能补、连点两下扣两笔库存）。</p>
 */
@ExtendWith(MockitoExtension.class)
class LateTakenTest {

    private static final Long GUARDIAN_ID = 9L;
    private static final Long ELDER_ID = 1L;
    private static final Long PLAN_ID = 555L;

    /** MyBatis-Plus 的 Lambda 条件在裸单测里没有缓存会抛异常，先把用到的实体元信息补齐。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, MedicationPlan.class);
        TableInfoHelper.initTableInfo(assistant, MedicationLog.class);
        TableInfoHelper.initTableInfo(assistant, GuardianElderRelation.class);
        TableInfoHelper.initTableInfo(assistant, MedicationWeeklyReport.class);
        TableInfoHelper.initTableInfo(assistant, SysUser.class);
    }

    // ───────────────────────── ① 枚举：不许被静默算成「待服用」 ─────────────────────────

    @Test
    @DisplayName("late_taken 必须被 fromCode 认得 —— 否则它会静默变成 PENDING，把按时率分母撑大")
    void fromCode_recognizesLateTaken() {
        assertEquals(MedicationPlan.Status.LATE_TAKEN,
                MedicationPlan.Status.fromCode("late_taken"));
        assertEquals(MedicationLog.Status.LATE_TAKEN,
                MedicationLog.Status.fromCode("late_taken"));
    }

    // ───────────────────────── ② 家属代记的四种拒绝 ─────────────────────────

    @Mock private GuardianElderRelationMapper guardianElderRelationMapper;
    @Mock private UserMapper userMapper;
    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private EmergencyEventMapper emergencyEventMapper;
    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private SmsNotificationService smsNotificationService;
    @Mock private ElderNotificationService elderNotificationService;
    @Mock private PlanService planService;
    @Mock private MedicationLogMapper medicationLogMapper;
    // 2026-10-26 绑定加老人密码后新增的两个依赖；本测试不碰 bindRelation，给 mock 即可
    @Mock private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    @Mock private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    private GuardianServiceImpl guardianService() {
        return new GuardianServiceImpl(
                guardianElderRelationMapper, userMapper, medicationPlanMapper, emergencyEventMapper,
                userMedicineBoxMapper, drugBaseMapper, smsNotificationService, elderNotificationService,
                planService, medicationLogMapper, reminderLineService,
                passwordEncoder, stringRedisTemplate);
    }

    private MedicationPlan plan(String status, LocalDate planDate) {
        MedicationPlan plan = new MedicationPlan();
        plan.setId(PLAN_ID);
        plan.setUserId(ELDER_ID);
        plan.setStatus(status);
        plan.setPlanDate(planDate);
        plan.setBoxItemId(77L);
        plan.setDosageAtTime("1片");
        return plan;
    }

    @Test
    @DisplayName("没绑这位老人的账号，一律拒（老人本人也不行）")
    void rejectWhenNotBound() {
        when(guardianElderRelationMapper.selectCount(any())).thenReturn(0L);

        assertThrows(BusinessException.class,
                () -> guardianService().confirmLateTaken(GUARDIAN_ID, ELDER_ID, PLAN_ID));

        verify(planService, never()).deductInventory(any(), any());
        verify(medicationLogMapper, never()).insert(any());
    }

    @Test
    @DisplayName("不是「漏服」的那几顿不给补（已在 T+15 前自己记过、或本来就跳过）")
    void rejectWhenNotMissed() {
        when(guardianElderRelationMapper.selectCount(any())).thenReturn(1L);
        when(medicationPlanMapper.selectById(PLAN_ID))
                .thenReturn(plan(MedicationPlan.Status.TAKEN.getCode(), LocalDate.now(BUSINESS_ZONE)));

        assertThrows(BusinessException.class,
                () -> guardianService().confirmLateTaken(GUARDIAN_ID, ELDER_ID, PLAN_ID));

        verify(planService, never()).deductInventory(any(), any());
    }

    @Test
    @DisplayName("过了「当天+次日」的窗口就不再补 —— 不然上周那顿也能补，周报会被事后改写")
    void rejectWhenTooOld() {
        when(guardianElderRelationMapper.selectCount(any())).thenReturn(1L);
        when(medicationPlanMapper.selectById(PLAN_ID))
                .thenReturn(plan(MedicationPlan.Status.MISSED.getCode(),
                        LocalDate.now(BUSINESS_ZONE).minusDays(3)));

        assertThrows(BusinessException.class,
                () -> guardianService().confirmLateTaken(GUARDIAN_ID, ELDER_ID, PLAN_ID));

        verify(planService, never()).deductInventory(any(), any());
    }

    @Test
    @DisplayName("连点两下 / 两位家属同时点：条件更新改到 0 行 ⇒ 拒，且库存只扣过一笔")
    void rejectWhenCasTouchedNothing() {
        when(guardianElderRelationMapper.selectCount(any())).thenReturn(1L);
        when(medicationPlanMapper.selectById(PLAN_ID))
                .thenReturn(plan(MedicationPlan.Status.MISSED.getCode(), LocalDate.now(BUSINESS_ZONE)));
        // 第二下：状态已经不是 missed 了，UPDATE 命中 0 行
        when(medicationPlanMapper.update(any(), any(LambdaUpdateWrapper.class))).thenReturn(0);

        assertThrows(BusinessException.class,
                () -> guardianService().confirmLateTaken(GUARDIAN_ID, ELDER_ID, PLAN_ID));

        verify(planService, never()).deductInventory(any(), any());
        verify(medicationLogMapper, never()).insert(any());
    }

    // ───────────────────────── ③ 成功路径：落痕 + 扣一笔 ─────────────────────────

    @Test
    @DisplayName("成功一次：记录里写清「是家属替谁记的」，库存扣一笔")
    void success_stampsGuardianAndDeductsOnce() {
        when(guardianElderRelationMapper.selectCount(any())).thenReturn(1L);
        when(medicationPlanMapper.selectById(PLAN_ID))
                .thenReturn(plan(MedicationPlan.Status.MISSED.getCode(), LocalDate.now(BUSINESS_ZONE)));
        when(medicationPlanMapper.update(any(), any(LambdaUpdateWrapper.class))).thenReturn(1);

        guardianService().confirmLateTaken(GUARDIAN_ID, ELDER_ID, PLAN_ID);

        ArgumentCaptor<MedicationLog> captor = ArgumentCaptor.forClass(MedicationLog.class);
        verify(medicationLogMapper).insert(captor.capture());
        MedicationLog entry = captor.getValue();

        assertEquals(MedicationLog.Status.LATE_TAKEN.getCode(), entry.getStatus());
        assertEquals(PLAN_ID, entry.getPlanId());
        assertEquals(ELDER_ID, entry.getUserId());
        // 这两列是「这笔记是谁替谁记的」的唯一判据：老人自己记的永远是 NULL
        assertEquals(GUARDIAN_ID, entry.getConfirmedBy());
        assertEquals("guardian", entry.getConfirmedByRole());

        // 老人确实吃下去了 —— 库存扣且只扣一笔
        verify(planService).deductInventory(77L, "1片");
    }

    // ───────────────────────── ④ 周报扳机：不进分子也不进分母 ─────────────────────────

    @Mock private MedicationWeeklyReportMapper weeklyReportMapper;
    @Mock private DeepSeekService deepSeekService;
    /**
     * 提醒线（2026-09-25 两线分开）。这条用例只钉日历线，所以让它返回 {@code null} ——
     * 周报里所有取提醒线数的地方都必须能兜住 null（老快照、老前端都可能没有这组数）。
     */
    @Mock private ReminderLineService reminderLineService;

    @Test
    @DisplayName("周报：补服单独一桶，按时服药率的分子分母一个字不动")
    void weeklyReport_lateTakenIsItsOwnBucket() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 三顿药：一顿按时、一顿漏服、一顿补服
        MedicationPlan taken = plan(MedicationPlan.Status.TAKEN.getCode(), today);
        taken.setId(1L);
        MedicationPlan missed = plan(MedicationPlan.Status.MISSED.getCode(), today);
        missed.setId(2L);
        MedicationPlan late = plan(MedicationPlan.Status.LATE_TAKEN.getCode(), today);
        late.setId(3L);

        when(userMapper.selectOne(any())).thenReturn(sysUser());
        // 统计走的是**带 deleted = 0** 的那一条（2026-09-25 修：从前的 selectUserWeeklyPlans
        // 漏写 deleted = 0，软删行被算进分母）。显示那一侧仍用不带过滤的版本，两口径别混。
        when(medicationPlanMapper.selectUserWeeklyPlansActive(anyLong(), any(), any()))
                .thenReturn(new ArrayList<>(List.of(taken, missed, late)));
        when(drugBaseMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());
        // ⚠️ 周报的 planStatusMap 取自 medication_log（**有用药记录时以记录为准**），
        //    不是读 medication_plan.status —— 所以这三种结局都得各有一条记录。
        //    补服那条，正是家属点「老人已经补服」时真落下的那一笔。
        when(medicationLogMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(
                logOf(1L, MedicationLog.Status.TAKEN.getCode()),
                logOf(2L, MedicationLog.Status.MISSED.getCode()),
                logOf(3L, MedicationLog.Status.LATE_TAKEN.getCode()))));

        WeeklyReportServiceImpl service = new WeeklyReportServiceImpl(
                medicationPlanMapper, medicationLogMapper, drugBaseMapper,
                weeklyReportMapper, deepSeekService, userMapper, reminderLineService);

        WeeklyReportRequest request = new WeeklyReportRequest();
        request.setUserId(10001L);
        request.setStartDate(today);
        request.setEndDate(today);

        WeeklyReportResponse report = service.generateWeeklyReport(request);
        WeeklyReportResponse.ReportStatistics st = report.getStatistics();

        assertEquals(3, st.getTotalPlans());
        assertEquals(1, st.getTakenCount());
        assertEquals(1, st.getMissedCount());
        assertEquals(1, st.getLateTakenCount(), "补服必须单独落一桶");

        // 扳机：分子分母都不含补服 ⇒ 1/3 = 33.33%。若哪天补服被并进 takenCount，这条立刻红。
        assertEquals(33.33, st.getComplianceRate(), 0.01,
                "补服绝不能进按时服药率 —— 它等于把「晚了几小时」洗成「按时」");
        assertNotEquals(66.67, st.getComplianceRate(), 0.01);
    }

    private SysUser sysUser() {
        SysUser user = new SysUser();
        user.setId(ELDER_ID);
        return user;
    }

    private MedicationLog logOf(Long planId, String status) {
        MedicationLog entry = new MedicationLog();
        entry.setPlanId(planId);
        entry.setUserId(ELDER_ID);
        entry.setStatus(status);
        return entry;
    }
}
