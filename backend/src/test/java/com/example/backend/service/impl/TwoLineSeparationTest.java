package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.common.util.DoseSettlement;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.ElderReminderMapper;
import com.example.backend.mapper.ElderReminderOccurrenceMapper;
import com.example.backend.mapper.MedicationLogMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.MedicationWeeklyReportMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.CompletionStatsDTO;
import com.example.backend.model.dto.WeeklyReportRequest;
import com.example.backend.model.dto.WeeklyReportResponse;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.ElderReminderOccurrence;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import com.example.backend.service.ReminderLineService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「周报 / 一周用药记录 —— 用药日历与用药提醒两条线分开」的<b>扳机测试</b>
 * （少爷 2026-09-25 拍板，方案 {@code output/周报与一周记录-两线分开-方案.md}）。
 *
 * <p>钉住三件不许被后人改坏的事：
 * <ol>
 *   <li><b>分母口径</b>：只算"结算过"的顿 —— 今天还没到点的不进分母。
 *       改回"数组长度"会让按时率<b>随着一天里的时刻自己涨</b>，家属看到的是个活数；</li>
 *   <li><b>系统作废的那几顿</b>（改吃法撤销）两桶都不进 —— 那是系统的决定，不该算老人头上；</li>
 *   <li><b>提醒线不能整条消失</b>：日历线一场空、提醒线有数时，周报不许说"本周暂无用药记录"
 *       —— 医生开的「一包混搭药」进不了药箱，只能走提醒线，那句话等于把一条承载医嘱的线藏起来。</li>
 * </ol>
 *
 * <p>⚠️ 用例刻意避开"今天某个固定时段到点了没"这种依赖运行时时钟的断言：
 * 早上跑绿、晚上跑红是最难查的一类测试。需要"今天"的行，一律用<b>认不出的时段</b>
 * （{@code DoseTimeline} 对认不出的时段判"没到点"），结果就与当前时刻无关了。
 */
@ExtendWith(MockitoExtension.class)
class TwoLineSeparationTest {

    private static final Long ELDER_ID = 1L;
    private static final Long REQUEST_USER_ID = 10001L;

    /** LambdaQueryWrapper 在裸单测里没有缓存会抛异常，先把实体元信息补齐。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, MedicationPlan.class);
        TableInfoHelper.initTableInfo(assistant, SysUser.class);
        TableInfoHelper.initTableInfo(assistant, ElderReminder.class);
        TableInfoHelper.initTableInfo(assistant, ElderReminderOccurrence.class);
    }

    // ─────────────────── ① 口径本身：DoseSettlement（纯函数，不碰库） ───────────────────

    private final LocalDateTime now = LocalDateTime.of(2026, 9, 25, 8, 20);
    private final LocalDate today = LocalDate.of(2026, 9, 25);

    @Test
    @DisplayName("昨天的顿无论时段写得多脏，都算到过点 —— 日期这一条判据就是给它兜底的")
    void yesterdayIsAlwaysSettled() {
        assertEquals(DoseSettlement.Outcome.MISSED,
                DoseSettlement.of(today.minusDays(1), "早上八点", "pending", now),
                "脏时段 + 无记录：这是最典型的真漏服，绝不能从分母里漏掉");
        assertEquals(DoseSettlement.Outcome.MISSED,
                DoseSettlement.of(today.minusDays(1), "evening", "pending", now));
    }

    @Test
    @DisplayName("今天的顿：到了 T+15 算漏；还没到点就既不进分子也不进分母")
    void todayDoseFollowsItsOwnWindow() {
        // 早上 8 点那一顿，T+15 = 8:15
        assertEquals(DoseSettlement.Outcome.MISSED,
                DoseSettlement.of(today, "morning", "pending",
                        LocalDateTime.of(2026, 9, 25, 8, 16)));
        assertEquals(DoseSettlement.Outcome.NOT_YET,
                DoseSettlement.of(today, "morning", "pending",
                        LocalDateTime.of(2026, 9, 25, 8, 14)));
        assertFalse(DoseSettlement.Outcome.NOT_YET.settled(), "还没到点的顿不许进分母");
    }

    @Test
    @DisplayName("已有结论的顿一律算「结算过」—— 他 7:55 就记了，不该等到 8:15 才被周报看见")
    void concludedDoseIsSettledRightAway() {
        DoseSettlement.Outcome taken = DoseSettlement.of(today, "morning", "taken",
                LocalDateTime.of(2026, 9, 25, 7, 55));
        assertEquals(DoseSettlement.Outcome.TAKEN, taken);
        assertTrue(taken.settled());
        assertTrue(taken.counted(), "按时记下的才是分子");
    }

    @Test
    @DisplayName("补服：进分母、不进分子 —— 它等于「晚了几小时」，算成按时就白堵了")
    void lateTakenSettlesButNeverCounts() {
        DoseSettlement.Outcome late = DoseSettlement.of(today, "morning", "late_taken", now);
        assertEquals(DoseSettlement.Outcome.LATE_TAKEN, late);
        assertTrue(late.settled());
        assertFalse(late.counted());
    }

    @Test
    @DisplayName("系统作废的那几顿（改吃法撤销）两桶都不进 —— 不是老人漏的，也不该拿它扣分")
    void cancelledIsVoid() {
        DoseSettlement.Outcome v = DoseSettlement.of(today.minusDays(1), "evening", "cancelled", now);
        assertEquals(DoseSettlement.Outcome.VOID, v);
        assertFalse(v.settled());
        assertFalse(v.counted());
    }

    // ─────────────────── ② 周报：分母 = 结算过的顿数，不是数组长度 ───────────────────

    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private MedicationLogMapper medicationLogMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private MedicationWeeklyReportMapper weeklyReportMapper;
    @Mock private DeepSeekService deepSeekService;
    @Mock private UserMapper userMapper;
    @Mock private ReminderLineService reminderLineService;

    private WeeklyReportServiceImpl weeklyReport() {
        return new WeeklyReportServiceImpl(medicationPlanMapper, medicationLogMapper, drugBaseMapper,
                weeklyReportMapper, deepSeekService, userMapper, reminderLineService);
    }

    private WeeklyReportResponse generate(LocalDate startDate, LocalDate endDate) {
        WeeklyReportRequest request = new WeeklyReportRequest();
        request.setUserId(REQUEST_USER_ID);
        request.setStartDate(startDate);
        request.setEndDate(endDate);
        return weeklyReport().generateWeeklyReport(request);
    }

    private void stubUser() {
        SysUser user = new SysUser();
        user.setId(ELDER_ID);
        when(userMapper.selectOne(any())).thenReturn(user);
    }

    private MedicationPlan plan(long id, String status, LocalDate planDate, String timeSlot) {
        MedicationPlan p = new MedicationPlan();
        p.setId(id);
        p.setUserId(ELDER_ID);
        p.setDrugId(77L);
        p.setStatus(status);
        p.setPlanDate(planDate);
        p.setTimeSlot(timeSlot);
        return p;
    }

    @Test
    @DisplayName("分母 = 结算过的顿数：今天还没到点的那顿不进分母（否则按时率会随时间自己涨）")
    void denominatorExcludesDosesNotYetDue() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        stubUser();
        when(medicationPlanMapper.selectUserWeeklyPlansActive(anyLong(), any(), any()))
                .thenReturn(new ArrayList<>(List.of(
                        // 昨天两顿：一顿按时、一顿漏 —— 都结算过了
                        plan(1L, "taken", today.minusDays(1), "morning"),
                        plan(2L, "missed", today.minusDays(1), "evening"),
                        // 今天一顿，时段认不出 ⇒ DoseTimeline 判「还没到点」，不进分母
                        plan(3L, "pending", today, "说不清的时段"))));

        WeeklyReportResponse.ReportStatistics st = generate(today, today).getStatistics();

        assertEquals(2, st.getTotalPlans(), "分母只该是结算过的两顿，不是查出来的三行");
        assertEquals(1, st.getTakenCount());
        assertEquals(1, st.getMissedCount());
        assertEquals(1, st.getPendingCount(), "还没到点的那顿只报个数，不进率");
        assertEquals(50.0, st.getComplianceRate(), 0.01);
    }

    @Test
    @DisplayName("系统作废的顿单独报，两桶都不进 —— 报告里看得见、但它不吃掉老人的分数")
    void voidDosesAreReportedButNotScored() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        stubUser();
        when(medicationPlanMapper.selectUserWeeklyPlansActive(anyLong(), any(), any()))
                .thenReturn(new ArrayList<>(List.of(
                        plan(1L, "missed", today.minusDays(1), "morning"),
                        // 改吃法撤销的那一顿：系统写的 cancelled
                        plan(2L, "cancelled", today.minusDays(1), "evening"))));

        WeeklyReportResponse.ReportStatistics st = generate(today, today).getStatistics();

        assertEquals(1, st.getTotalPlans());
        assertEquals(1, st.getMissedCount());
        assertEquals(0, st.getComplianceRate(), 0.01);
        assertEquals(1, st.getSkippedCount(), "作废的那顿要如实报出来，别让「计划 2 顿、报告只提 1 顿」说不通");
    }

    @Test
    @DisplayName("日历线一场空、提醒线有数：不许说「本周暂无用药记录」—— 混搭药只走提醒线")
    void reminderLineSurvivesEmptyCalendarLine() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        stubUser();
        // 日历线空
        when(medicationPlanMapper.selectUserWeeklyPlansActive(anyLong(), any(), any()))
                .thenReturn(new ArrayList<>());
        CompletionStatsDTO reminder = CompletionStatsDTO.builder()
                .totalCount(3).doneCount(2).missedCount(1).lateTakenCount(0)
                .inProgressCount(0).completionRate(66.67)
                .build();
        when(reminderLineService.summarize(ELDER_ID, today, today)).thenReturn(reminder);

        WeeklyReportResponse report = generate(today, today);

        assertNotNull(report.getReminderStats());
        assertEquals(3, report.getReminderStats().getTotalCount(), "提醒线那组数要原样带给前端");
        assertTrue(report.getAiSummary().contains("用药提醒"),
                "提醒线也承载医嘱，总结里必须提到，实际是：" + report.getAiSummary());
        assertFalse(report.getAiSummary().contains("本周暂无用药记录"),
                "日历线空 ≠ 这一周什么都没发生");
    }

    // ─────────────────── ③ 提醒线：分母 = 已有结果的那几次 ───────────────────

    @Mock private ElderReminderOccurrenceMapper occurrenceMapper;
    @Mock private ElderReminderMapper elderReminderMapper;

    private ReminderLineService reminderLine() {
        return new ReminderLineServiceImpl(occurrenceMapper, elderReminderMapper);
    }

    private ElderReminderOccurrence occurrence(long reminderId, LocalDateTime dueAt, String outcome) {
        ElderReminderOccurrence row = new ElderReminderOccurrence();
        row.setReminderId(reminderId);
        row.setUserId(ELDER_ID);
        row.setDueAt(dueAt);
        row.setOutcome(outcome);
        return row;
    }

    private ElderReminder reminder(long id, LocalDateTime remindAt, String content, String drugName) {
        ElderReminder r = new ElderReminder();
        r.setId(id);
        r.setUserId(ELDER_ID);
        r.setRemindAt(remindAt);
        r.setContent(content);
        r.setDrugName(drugName);
        r.setStatus(ElderReminder.Status.PENDING.getCode());
        return r;
    }

    @Test
    @DisplayName("提醒线：完成率 = 老人自己确认的次数 / 已有结果的那几次")
    void reminderRateCountsOnlyOwnConfirmations() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(
                occurrence(11L, today.atTime(8, 0), "done"),
                occurrence(11L, today.minusDays(1).atTime(8, 0), "missed"),
                occurrence(12L, today.minusDays(2).atTime(20, 0), "done"))));
        when(elderReminderMapper.selectList(any())).thenReturn(new ArrayList<>());

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today.minusDays(6), today);

        assertEquals(3, stats.getTotalCount());
        assertEquals(2, stats.getDoneCount());
        assertEquals(1, stats.getMissedCount());
        assertEquals(66.67, stats.getCompletionRate(), 0.01);
        assertEquals(0, stats.getLateTakenCount(), "提醒线没有「家属补服」这回事");
    }

    @Test
    @DisplayName("还没到点的提醒算「进行中」：显示出来，但不进分母")
    void notYetDueReminderIsInProgressOnly() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime soon = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(elderReminderMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(reminder(11L, soon, "提醒我吃降压药", "降压药"))));

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today.minusDays(1), today.plusDays(1));

        assertEquals(0, stats.getTotalCount(), "还没到点的不许进分母");
        assertEquals(1, stats.getInProgressCount());
        assertEquals(0.0, stats.getCompletionRate(), 0.01);
    }

    @Test
    @DisplayName("过了点却还没落留痕的（扫描没跑到）按漏算 —— 放过的方向正是「完成率虚高、家属少知道」")
    void overdueWithoutLedgerCountsAsMissed() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime past = LocalDateTime.now(BUSINESS_ZONE).minusHours(3);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(elderReminderMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(reminder(11L, past, "提醒我吃降压药", "降压药"))));

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today.minusDays(1), today.plusDays(1));

        assertEquals(1, stats.getTotalCount());
        assertEquals(1, stats.getMissedCount());
        assertEquals(0, stats.getInProgressCount());
    }

    @Test
    @DisplayName("非吃药类的提醒（喝水、复诊）不进这本账 —— 否则分母里混进另一拨东西")
    void nonMedicationReminderIsOutOfScope() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime past = LocalDateTime.now(BUSINESS_ZONE).minusHours(3);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(elderReminderMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(reminder(11L, past, "提醒我喝水", null))));

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today.minusDays(1), today.plusDays(1));

        assertEquals(0, stats.getTotalCount());
        assertEquals(0, stats.getInProgressCount());
    }

    @Test
    @DisplayName("已经有留痕的那一次不许再算一遍 —— daily 提醒响过后 remind_at 要次日才滚走")
    void alreadyRecordedReminderIsNotCountedTwice() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime due = today.atTime(8, 0);
        when(occurrenceMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(occurrence(11L, due, "done"))));
        // 同一条提醒、同一个应响时刻，在 elder_reminder 那边还是 pending 的
        when(elderReminderMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(reminder(11L, due, "提醒我吃降压药", "降压药"))));

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today, today);

        assertEquals(1, stats.getTotalCount(), "同一次只算一次");
        assertEquals(1, stats.getDoneCount());
        assertEquals(0, stats.getInProgressCount());
    }

    @Test
    @DisplayName("窗口里没有留痕、也没有待响的提醒 → 分母为 0，不报 NaN")
    void emptyWindowGivesZeroNotNaN() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(elderReminderMapper.selectList(any())).thenReturn(new ArrayList<>());

        CompletionStatsDTO stats = reminderLine().summarize(ELDER_ID, today, today);

        assertEquals(0, stats.getTotalCount());
        assertEquals(0.0, stats.getCompletionRate(), 0.01);
    }

    @Test
    @DisplayName("逐日明细：同一天的两个来源（留痕 + 待响）合在一起，并按时刻从早到晚")
    void byDayMergesBothSources() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime evening = today.atTime(20, 0);
        LocalDateTime morning = today.atTime(8, 0);
        when(occurrenceMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(occurrence(12L, evening, "missed"))));
        when(elderReminderMapper.selectList(any()))
                .thenReturn(new ArrayList<>(List.of(reminder(11L, morning, "提醒我吃降压药", "降压药"))));

        var days = reminderLine().byDay(ELDER_ID, today, today);

        assertEquals(1, days.size());
        assertEquals(2, days.get(0).getItems().size());
        assertEquals("08:00", days.get(0).getItems().get(0).getDueTime(), "两个来源拼起来后要重新按时刻排");
        assertEquals("20:00", days.get(0).getItems().get(1).getDueTime());
    }

    @Test
    @DisplayName("没到点的那一天也要有位置 —— 前端两行日期条要对得齐")
    void byDayKeepsEmptyDays() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        when(occurrenceMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(elderReminderMapper.selectList(any())).thenReturn(new ArrayList<>());

        var days = reminderLine().byDay(ELDER_ID, today.minusDays(6), today);

        assertEquals(7, days.size());
        assertTrue(days.stream().allMatch(d -> d.getItems().isEmpty()));
    }

    @Test
    @DisplayName("恰好卡在 T+15 那一刻也算到过点（与 DoseTimeline 同一把尺子）")
    void exactlyAtOverdueBoundary() {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime at = today.atTime(8, 0);
        assertTrue(DoseTimeline.pastRecordWindow(at, at.plusMinutes(15)),
                "T+15 与 DoseTimeline 必须一致，否则提醒线上会出现一个「既不算到点也不算进行中」的空档");
    }
}
