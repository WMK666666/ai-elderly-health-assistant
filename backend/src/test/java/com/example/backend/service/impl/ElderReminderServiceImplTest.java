package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.mapper.ElderReminderMapper;
import com.example.backend.mapper.ElderReminderOccurrenceMapper;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.ElderReminderOccurrence;
import com.example.backend.model.enums.EventType;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.GuardianAlertNotifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 老人定时提醒服务单元测试。
 * <p>
 * 重点覆盖两处最容易出错的逻辑：
 * 1. <b>落库前的时间校验</b>——AI 从口语推算出的时间可能离谱（「下个月」听成「下个年」），
 *    必须在写库前拦下来，否则会污染数据、半夜给老人推送通知。
 * 2. <b>状态推进的幂等边界</b>——老人可能连点两次「我完成了」，
 *    第二次必须失败（返回 false）而不是重复推进状态。
 */
@ExtendWith(MockitoExtension.class)
class ElderReminderServiceImplTest {


    @Mock private ElderReminderMapper elderReminderMapper;
    @Mock private ElderNotificationService elderNotificationService;
    /**
     * 通知家属那条出口（2026-09-23 从本类里抽出去的）：
     * 超时未完成时要经由它给每位在册家属各发一条短信，这里只验证"有没有把这件事交出去"，
     * 「发给谁、单条失败怎么办」由它自己的测试负责。
     */
    @Mock private GuardianAlertNotifier guardianAlertNotifier;

    /**
     * 逐次留痕表（迁移 V22）：本类只验"这一次有没有被记下来"，
     * 行的内容（due_at 取的是哪一刻、outcome 是哪一种）由 ArgumentCaptor 捕获后核对。
     */
    @Mock private ElderReminderOccurrenceMapper occurrenceMapper;

    private ElderReminderServiceImpl service;

    /**
     * MyBatis-Plus 的 LambdaQueryWrapper / LambdaUpdateWrapper 靠「实体 → 列名」的缓存工作，
     * 这份缓存平时由 MyBatis 扫描 Mapper 时建立。纯单元测试没有 Spring 容器，
     * 必须手动初始化，否则一碰 Lambda 包装器就报
     * {@code can not find lambda cache for this entity}。
     */
    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant =
                new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ElderReminder.class);
    }

    @BeforeEach
    void setUp() {
        service = new ElderReminderServiceImpl(
                elderReminderMapper, elderNotificationService, new ObjectMapper(), guardianAlertNotifier,
                occurrenceMapper);
    }

    private ElderReminderService.CreateCommand command(LocalDateTime remindAt, String content) {
        return ElderReminderService.CreateCommand.once(
                1L, remindAt, content, ElderReminder.Source.AI, null, "原话", null);
    }

    /**
     * 一条「待提醒」的提醒。
     * <p>
     * 为什么每个 markDone 用例都要先把它挂上：确认完成时服务会先按 id 查一次这行，
     * 才知道它是「每天重复」（要滚到下一次）还是「只提醒一次」（就此收尾）。
     * 不挂的话查到 null，服务会判成「已被处理过」而什么都不做。
     *
     * @param repeatType {@link ElderReminder.RepeatType} 的 code
     */
    private ElderReminder pending(LocalDateTime remindAt, String repeatType) {
        ElderReminder reminder = new ElderReminder();
        reminder.setId(100L);
        reminder.setUserId(1L);
        reminder.setRemindAt(remindAt);
        reminder.setContent("吃降压药");
        reminder.setStatus(ElderReminder.Status.PENDING.getCode());
        reminder.setRepeatType(repeatType);
        reminder.setNotifyCount(1);
        return reminder;
    }

    // ── 创建：正常路径 ──────────────────────────────────────────────────────

    @Test
    void create_validCommand_persistsWithPendingStatus() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(60);

        service.create(command(at, "吃降压药"));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        ElderReminder saved = captor.getValue();

        assertEquals(1L, saved.getUserId());
        assertEquals(at, saved.getRemindAt());
        assertEquals("吃降压药", saved.getContent());
        assertEquals(ElderReminder.Source.AI.getCode(), saved.getSource());
        assertEquals(ElderReminder.Status.PENDING.getCode(), saved.getStatus(),
                "新建的提醒必须是待提醒状态");
        assertEquals(0, saved.getNotifyCount(), "新建时推送次数必须归零，否则会漏推");
    }

    @Test
    void create_nullSource_defaultsToManual() {
        ElderReminderService.CreateCommand cmd = ElderReminderService.CreateCommand.once(
                1L, LocalDateTime.now(BUSINESS_ZONE).plusMinutes(10), "喝水", null, null, null, null);

        service.create(cmd);

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        assertEquals(ElderReminder.Source.MANUAL.getCode(), captor.getValue().getSource());
    }

    @Test
    void create_blankDrugName_storedAsNull() {
        ElderReminderService.CreateCommand cmd = ElderReminderService.CreateCommand.once(
                1L, LocalDateTime.now(BUSINESS_ZONE).plusMinutes(10), "喝水",
                ElderReminder.Source.AI, "   ", "原话", null);

        service.create(cmd);

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        assertNull(captor.getValue().getDrugName(), "空白药名应归一化为 null，避免前端渲染出空标签");
    }

    // ── 创建：校验拦截 ──────────────────────────────────────────────────────

    @Test
    void create_pastTime_isRejected() {
        LocalDateTime past = LocalDateTime.now(BUSINESS_ZONE).minusMinutes(5);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.create(command(past, "吃降压药")));
        assertTrue(e.getMessage().contains("已经过去"), "提示语要说人话，实际: " + e.getMessage());
        verify(elderReminderMapper, never()).insert(any());
    }

    @Test
    void create_smallClockSkewWithinOneMinute_isAccepted() {
        // 前端与服务器时间可能差几秒，刚过去不到 1 分钟的提醒不应被判为「已过期」
        LocalDateTime slightlyPast = LocalDateTime.now(BUSINESS_ZONE).minusSeconds(20);

        assertDoesNotThrow(() -> service.create(command(slightlyPast, "吃降压药")));
    }

    @Test
    void create_tooFarInFuture_isRejected() {
        LocalDateTime farFuture = LocalDateTime.now(BUSINESS_ZONE).plusDays(400);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.create(command(farFuture, "去医院复查")));
        assertTrue(e.getMessage().contains("太远"), "提示语要说人话，实际: " + e.getMessage());
        verify(elderReminderMapper, never()).insert(any());
    }

    @Test
    void create_blankContent_isRejected() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(10);
        assertThrows(IllegalArgumentException.class, () -> service.create(command(at, "   ")));
        verify(elderReminderMapper, never()).insert(any());
    }

    @Test
    void create_nullUserId_isRejected() {
        ElderReminderService.CreateCommand cmd = ElderReminderService.CreateCommand.once(
                null, LocalDateTime.now(BUSINESS_ZONE).plusMinutes(10), "喝水",
                ElderReminder.Source.AI, null, null, null);
        assertThrows(IllegalArgumentException.class, () -> service.create(cmd));
        verify(elderReminderMapper, never()).insert(any());
    }

    // ── 状态推进：幂等边界 ──────────────────────────────────────────────────

    @Test
    void markDone_affectedRow_returnsTrue() {
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));
    }

    @Test
    void markDone_alreadyFinished_returnsFalse() {
        // 条件更新只影响 0 行：说明该提醒已被处理（或不属于该用户）
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(0);

        assertFalse(service.markDone(1L, 100L), "重复点击「我完成了」必须失败，不能重复推进状态");
    }

    @Test
    void markDone_nullUserId_returnsFalseWithoutQuerying() {
        assertFalse(service.markDone(null, 100L));
        verify(elderReminderMapper, never()).update(any(), any());
    }

    @Test
    void cancel_nullReminderId_returnsFalseWithoutQuerying() {
        assertFalse(service.cancel(1L, null));
        verify(elderReminderMapper, never()).update(any(), any());
    }

    @Test
    void markDone_changed_alsoClearsItsNotifications() {
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));

        // 不销通知的话，老人点完「我已完成」铃铛上的红点还在，
        // 点开还能看到一件自己刚做完的事
        verify(elderNotificationService)
                .markNotificationsHandled(1L, 100L, ElderReminderServiceImpl.NOTIFICATION_TYPE);
    }

    @Test
    void markDone_nothingChanged_doesNotTouchNotifications() {
        // 条件更新影响 0 行 = 这次是重复操作（老人连点了两下），什么都不该动
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(0);

        assertFalse(service.markDone(1L, 100L));

        verify(elderNotificationService, never())
                .markNotificationsHandled(any(), any(), any());
    }

    @Test
    void markDone_notificationClearingFails_stillReportsSuccess() {
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);
        when(elderNotificationService.markNotificationsHandled(any(), any(), any()))
                .thenThrow(new RuntimeException("Redis 连接不上"));

        // 提醒本身已经改成终态了，这是既成事实。
        // 只让一个红点没消掉，不该把老人刚做的确认报成失败——他会以为自己没点中而反复点
        assertTrue(service.markDone(1L, 100L), "销通知失败不该把提醒完成报成失败");
    }

    // ── 逐次留痕（V22，方案 A）：写入点① 完成 ──────────────────────────────

    /**
     * 完成一次 → 留一行 {@code done}，而且 {@code due_at} 必须是<b>确认前</b>的那一次时刻。
     * <p>
     * 「每天重复」这条最容易记错：{@code finish} 里会把 {@code remindAt} 滚到明天，
     * 滚完再读就成了明天那一刻 —— 那会把「今天这一次完成了」记成「明天那一次完成了」。
     * 而周报只看这一列，错一天是看不出来的（数字还是那么好看）。
     */
    @Test
    void markDone_留痕记的是确认前的那一次() {
        LocalDateTime today = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(today, ElderReminder.RepeatType.DAILY.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));

        ArgumentCaptor<ElderReminderOccurrence> captor =
                ArgumentCaptor.forClass(ElderReminderOccurrence.class);
        verify(occurrenceMapper).insert(captor.capture());
        ElderReminderOccurrence row = captor.getValue();
        assertEquals(100L, row.getReminderId());
        assertEquals(1L, row.getUserId());
        assertEquals(today, row.getDueAt(), "due_at 必须是确认前那一刻，不是滚完的明天");
        assertEquals(ElderReminderOccurrence.Outcome.DONE.getCode(), row.getOutcome());
        assertNull(row.getConfirmedBy(), "老人自己点的：confirmed_by 留 NULL（NULL = 老人自记）");
    }

    /**
     * 非「吃药的事」（老人自己设的「喝水」「复诊」）<b>不进这本账</b>。
     * <p>
     * 这本账要算的是<b>医嘱执行情况</b>：两条线都承载医嘱、只是载体不同
     * （医生开的「一包混搭药」进不了药箱、只能走提醒线），所以判定按"是不是吃药的事"，
     * 不按"是谁建的"。
     */
    @Test
    void markDone_非吃药的事_不留痕() {
        ElderReminder water = new ElderReminder();
        water.setId(100L);
        water.setUserId(1L);
        water.setRemindAt(LocalDateTime.now(BUSINESS_ZONE));
        water.setContent("喝水");
        water.setStatus(ElderReminder.Status.PENDING.getCode());
        water.setRepeatType(ElderReminder.RepeatType.NONE.getCode());
        water.setNotifyCount(1);
        when(elderReminderMapper.selectOne(any())).thenReturn(water);
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));

        verify(occurrenceMapper, never()).insert(any());
    }

    /** 重复点第二下（条件更新打空）不留痕 —— 那一下什么都没做，记上就等于凭空多出一次「完成」 */
    @Test
    void markDone_重复点击_不留痕() {
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(0);

        assertFalse(service.markDone(1L, 100L));

        verify(occurrenceMapper, never()).insert(any());
    }

    /**
     * 留痕写不进去，<b>不许把「完成」报成失败</b>：它是账本，不是动作本身。
     * <p>
     * 报成失败的话，老人会以为没点中而反复点 —— 而提醒其实早就落成终态了。
     */
    @Test
    void markDone_留痕写失败_仍然报成功() {
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(LocalDateTime.now(BUSINESS_ZONE), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);
        when(occurrenceMapper.insert(any())).thenThrow(new RuntimeException("库抖了一下"));

        assertTrue(service.markDone(1L, 100L), "留痕失败不该把老人刚做的确认报成失败");
    }

    // ── 到点待处理补拉（老人端进页面时反查）────────────────────────────────

    @Test
    void listDue_nullArguments_returnEmptyWithoutQuerying() {
        assertTrue(service.listDue(null, LocalDateTime.now(BUSINESS_ZONE)).isEmpty());
        assertTrue(service.listDue(1L, null).isEmpty());
        verify(elderReminderMapper, never()).selectList(any());
    }

    @Test
    void listDue_doesNotFilterByKind_returnsEverythingPending() {
        // 补拉窗口刻意不做「是不是吃药」的判断：那是工具层销提醒时才关心的事。
        // 在这里过滤会让「喝水」「关火」这类提醒在老人端彻底不可见，
        // 而它们正是老人用语音建得最多的一类。
        ElderReminder drinkWater = new ElderReminder();
        drinkWater.setId(1L);
        drinkWater.setContent("喝水");
        ElderReminder takeDrug = new ElderReminder();
        takeDrug.setId(2L);
        takeDrug.setContent("吃降压药");
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(drinkWater, takeDrug));

        List<ElderReminder> due = service.listDue(1L, LocalDateTime.now(BUSINESS_ZONE));

        assertEquals(2, due.size());
        assertEquals("喝水", due.get(0).getContent(), "顺序应按提醒时刻升序透传，不在 Java 层重排");
    }

    // ── 扫描推送 ────────────────────────────────────────────────────────────

    @Test
    void processDueReminders_noCandidates_pushesNothing() {
        when(elderReminderMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, service.processDueReminders(LocalDateTime.now(BUSINESS_ZONE)));
        verify(elderNotificationService, never())
                .createNotification(any(), any(), any(), any(), any());
    }

    /**
     * T-10 分钟那一档：提前打个招呼，并打上 {@code pre_notified}。
     * <p>
     * 这一个是 2026-09-23 给定时提醒这条线补的「第一声」。从前它只有"到点那一刻才第一次听见"，
     * 老人在厨房、在午睡就整条错过了；用药日历那侧早就有这一声，两条线行为必须一致。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void processDueReminders_aboutToStart_pushesPreviewOnce() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        ElderReminder soon = new ElderReminder();
        soon.setId(6L);
        soon.setUserId(1L);
        // 还有 4 分钟到点：落在 T-10 的窗口里
        soon.setRemindAt(now.plusMinutes(4));
        soon.setContent("吃降压药");
        soon.setDrugName("降压药");
        soon.setStatus(ElderReminder.Status.PENDING.getCode());
        soon.setPreNotified(0);

        // ⓪结算空 → ①提前提醒命中 → 其余全空
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(), List.of(soon), List.of(), List.of(), List.of());
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.processDueReminders(now));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(elderNotificationService).createNotification(
                eq(1L), eq(ElderReminderServiceImpl.NOTIFICATION_TYPE),
                any(), body.capture(), any());
        assertTrue(body.getValue().contains("再过10分钟"),
                "提前那一声要说清「还有多久」，实际: " + body.getValue());
        assertTrue(body.getValue().contains("吃降压药"), "要说清是哪件事，实际: " + body.getValue());

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.contains("pre_notified"),
                "要打上「提前已发」的标记，否则下一分钟还会再发一遍，实际: " + sqlSet);
        assertFalse(sqlSet.contains("notify_count"),
                "提前那一声不能算进 notify_count（它是「到点后推过几次」），实际: " + sqlSet);
    }

    @Test
    void processDueReminders_dueReminder_notifiesAndAdvancesNotifyCount() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        ElderReminder due = new ElderReminder();
        due.setId(7L);
        due.setUserId(1L);
        due.setRemindAt(now.minusMinutes(2));
        due.setContent("吃降压药");
        due.setDrugName("降压药");
        due.setStatus(ElderReminder.Status.PENDING.getCode());
        due.setNotifyCount(0);

        // 五段扫描各查一次，顺序 = processDueReminders 里的 ⓪①②③④：
        // ⓪重复提醒结算（没有）→ ①提前提醒（没有）→ ②首次到点命中 → ③催办（空）→ ④超时未通知（空）
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(), List.of(), List.of(due), List.of(), List.of());

        assertEquals(1, service.processDueReminders(now));

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extra = ArgumentCaptor.forClass(String.class);
        verify(elderNotificationService).createNotification(
                eq(1L), eq(ElderReminderServiceImpl.NOTIFICATION_TYPE),
                title.capture(), body.capture(), extra.capture());

        assertTrue(title.getValue().contains("用药提醒"), "有药名时应显示用药提醒，实际: " + title.getValue());
        assertEquals("该吃降压药了。", body.getValue(), "文案要是老人听得懂的大白话");
        assertTrue(extra.getValue().contains("\"reminderId\":7"),
                "附加数据要带 reminderId，前端才能渲染「我已完成」按钮，实际: " + extra.getValue());

        // 推送成功后推进 notifyCount，否则下一分钟会重复推送同一条
        verify(elderReminderMapper, times(1)).update(isNull(), any());
    }

    @Test
    void processDueReminders_notifyFailure_doesNotAdvanceState() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        ElderReminder due = new ElderReminder();
        due.setId(7L);
        due.setUserId(1L);
        due.setRemindAt(now.minusMinutes(2));
        due.setContent("吃降压药");
        due.setStatus(ElderReminder.Status.PENDING.getCode());
        due.setNotifyCount(0);

        // 五段扫描的各查一次，顺序同上：②命中、其余为空
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(), List.of(), List.of(due), List.of(), List.of());
        when(elderNotificationService.createNotification(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("推送通道异常"));

        assertEquals(0, service.processDueReminders(now));
        // 关键：推送失败时不能推进 notifyCount，否则这条提醒会被永久错过
        verify(elderReminderMapper, never()).update(any(), any());
    }

    /**
     * T+10 分钟这一声（2026-09-23 新增的第三声）。
     * <p>
     * 措辞必须是「刚才提醒过您……完成了吗？」而不是「您还没吃」这类催命口气 ——
     * 这一声响起时他可能正在厨房倒水，被质问一句会觉得自己被盯着（少爷口径：语气要尊重老人）。
     */
    @Test
    void processDueReminders_tenMinutesLate_pushRemindAgainWithRespectfulCopy() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        ElderReminder waiting = new ElderReminder();
        waiting.setId(8L);
        waiting.setUserId(1L);
        // 到点已过 12 分钟：落在 T+10 那一档（且还没到 T+15）
        waiting.setRemindAt(now.minusMinutes(12));
        waiting.setContent("吃降压药");
        waiting.setDrugName("降压药");
        waiting.setStatus(ElderReminder.Status.PENDING.getCode());
        waiting.setNotifyCount(1);
        waiting.setLastNotifyAt(now.minusMinutes(11));

        // ⓪结算空 → ①提前提醒空 → ②首次到点空 → ③再次提醒命中 → ④超时空
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(), List.of(), List.of(), List.of(waiting), List.of());
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.processDueReminders(now));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(elderNotificationService).createNotification(
                eq(1L), eq(ElderReminderServiceImpl.NOTIFICATION_TYPE),
                any(), body.capture(), any());

        assertTrue(body.getValue().contains("吃降压药"), "再提醒要重述原事项，实际: " + body.getValue());
        assertTrue(body.getValue().contains("完成了吗"), "要带一句追问，老人只知道时间到了不够，实际: " + body.getValue());
        assertFalse(body.getValue().contains("还没吃"),
                "不能写成「您还没吃」这种质问口气，实际: " + body.getValue());

        // 再提醒后 notifyCount 推到 2，此后 ②③ 都不会再扫到它
        verify(elderReminderMapper, times(1)).update(isNull(), any());
    }

    /**
     * T+15 分钟：老人端一条「已通知家属」，家属各一条短信，且<b>只发一次</b>。
     * <p>
     * 三个断言各自防一件事：
     * <ul>
     *   <li>通知里必须带「已超时 15 分钟」与老人姓名 —— 家属拿到的是一条短信，
     *       没有药名和老人名字，他根本不知道说的是谁、哪件事；</li>
     *   <li>更新必须打 {@code overdue_notified} 且<b>不动 status</b> ——
     *       状态一落终态，老人回来点「我完成了」就没得可点了（「当天内依然可以补记」靠它）；</li>
     *   <li>只发一次靠 SQL 里的 {@code overdue_notified = 0}（另一个用例按 SQL 段断言）。</li>
     * </ul>
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void processDueReminders_fifteenMinutesLate_notifiesElderAndFamilyOnce() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        ElderReminder overdue = new ElderReminder();
        overdue.setId(9L);
        overdue.setUserId(1L);
        overdue.setRemindAt(now.minusMinutes(20));
        overdue.setContent("吃降压药");
        overdue.setDrugName("降压药");
        overdue.setStatus(ElderReminder.Status.PENDING.getCode());
        overdue.setNotifyCount(2);
        overdue.setOverdueNotified(0);

        // ⓪~③ 全空，只有 ④ 超时未通知命中
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(), List.of(), List.of(), List.of(), List.of(overdue));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);
        when(guardianAlertNotifier.elderName(1L)).thenReturn("张大爷");

        assertEquals(1, service.processDueReminders(now));

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(elderNotificationService).createNotification(
                eq(1L), eq(ElderReminderServiceImpl.NOTIFICATION_TYPE),
                title.capture(), body.capture(), any());
        assertEquals("已通知家属", title.getValue());
        assertTrue(body.getValue().contains("还没有完成"),
                "老人端要说明白「没完成」这件事，实际: " + body.getValue());
        assertTrue(body.getValue().contains("家属"), "老人端要告诉他已经通知了家属，实际: " + body.getValue());

        // 家属短信：谁、哪件事、晚了多久，一个都不能少
        ArgumentCaptor<String> sms = ArgumentCaptor.forClass(String.class);
        // 验的是**五参那一版**（末尾多 refType/refId）：这两个字段是家属端「老人已经补服」
        // 按钮的锚点（方案 A，随补服一起落地）。提醒线本轮不做补服，锚点固定
        // 'reminder' + 本条提醒 id；家属端只对 ref_type='plan' 出按钮，写了也不会多出按钮。
        verify(guardianAlertNotifier).notifyAll(eq(1L), eq(EventType.MISSED_DOSE.getCode()), sms.capture(),
                eq("reminder"), eq(9L));
        assertTrue(sms.getValue().contains("张大爷"), "家属短信要带老人姓名，实际: " + sms.getValue());
        assertTrue(sms.getValue().contains("吃降压药"), "家属短信要带事项名，实际: " + sms.getValue());
        assertTrue(sms.getValue().contains("15分钟"), "家属短信要带超时时长，实际: " + sms.getValue());

        // 逐次留痕（V22，写入点②）：判漏这一下必须留下「这一次漏掉了」。
        // 为什么非记不可：本方法**刻意不改状态**（老人当天回来还能补记），
        // 所以"今天这一次到底漏没漏"在 elder_reminder 上根本看不出来 —— 不记这一行，
        // 提醒线的完成率就永远差一个分母（分母＝到过点的次数）。
        ArgumentCaptor<ElderReminderOccurrence> ledger =
                ArgumentCaptor.forClass(ElderReminderOccurrence.class);
        verify(occurrenceMapper).insert(ledger.capture());
        assertEquals(ElderReminderOccurrence.Outcome.MISSED.getCode(), ledger.getValue().getOutcome());
        assertEquals(9L, ledger.getValue().getReminderId());
        assertEquals(now.minusMinutes(20), ledger.getValue().getDueAt(),
                "due_at 记的是这一次的应响时刻，不是判漏的那一刻");

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.contains("overdue_notified"),
                "要打上「已超时通知」的标记，否则下一分钟会给家属再发一条，实际: " + sqlSet);
        assertFalse(sqlSet.contains("status"),
                "这一条不能落终态：老人今天内还要能补记，落了就再也点不上了，实际: " + sqlSet);
    }

    /**
     * 回归测试：三段查询各自的条件一位都不能少。
     * <ul>
     *   <li>① 提前提醒必须认 {@code pre_notified}（而不是 {@code notify_count}——
     *       迁移过的老库里 {@code notifyCount=1}，混用会让"到点"那一声永远不响）；</li>
     *   <li>③ 催办必须带「距上次推送也超过 10 分钟」，否则后端重启补扫时
     *       一条早已超时的提醒会在同一轮里同时命中 ② 和 ③，老人一次收到两条内容相近的通知；</li>
     *   <li>④ 超时通知必须认 {@code overdue_notified}，否则每分钟都给家属发一遍短信。</li>
     * </ul>
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void processDueReminders_remindAgainQuery_isGuardedByLastNotifyInterval() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of());

        service.processDueReminders(now);

        ArgumentCaptor<LambdaQueryWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        // 五次：⓪重复提醒结算 → ①提前提醒 → ②首次到点 → ③再次提醒 → ④超时通知
        verify(elderReminderMapper, times(5)).selectList(captor.capture());

        String preSegment = captor.getAllValues().get(1).getCustomSqlSegment();
        assertTrue(preSegment.contains("pre_notified"),
                "提前提醒那一段必须按 pre_notified 去重，实际: " + preSegment);
        assertFalse(preSegment.contains("notify_count"),
                "提前提醒不能混进 notify_count（老库里它已是 1，会让到点那一声永远不响），实际: " + preSegment);

        String remindAgainSegment = captor.getAllValues().get(3).getCustomSqlSegment();
        assertTrue(remindAgainSegment.contains("last_notify_at"),
                "再次提醒那一段缺少「上次推送时间」条件，同一条提醒会在同一轮被推两次，实际: " + remindAgainSegment);

        String overdueSegment = captor.getAllValues().get(4).getCustomSqlSegment();
        assertTrue(overdueSegment.contains("overdue_notified"),
                "超时通知必须按 overdue_notified 去重，否则每分钟都会给家属发一条，实际: " + overdueSegment);
    }

    /**
     * 还没到 T-10 就点「我完成了」：必须被拒（少爷口径：往前一律不允许）。
     * <p>
     * 只拦按钮是不够的 —— 老人早上说一句「晚上的降压药我吃了」走的也是这个方法，
     * 拦不住的话他晚上就再也收不到这条提醒了，而系统替他记了什么他并不知道。
     */
    @Test
    void markDone_beforePreRemindWindow_isRejected() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(now.plusMinutes(30), ElderReminder.RepeatType.NONE.getCode()));

        assertFalse(service.markDone(1L, 100L), "离到点还有半小时，不该允许记完成");

        verify(elderReminderMapper, never()).update(any(), any());
        verify(elderNotificationService, never()).markNotificationsHandled(any(), any(), any());
    }

    /** 进了 T-10 的窗口就该允许记了：拦早了会让老人到点反而记不上（比放宽更坏） */
    @Test
    void markDone_withinPreRemindWindow_isAccepted() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(now.plusMinutes(5), ElderReminder.RepeatType.NONE.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L), "还有 5 分钟到点，这一档已经可以记了");
    }

    /**
     * 吃药的事、已经过了这顿（T+15 及以后）：老人端不许再自己补录
     * （2026-09-24 少爷要求「堵死所有入口」）。
     * <p>
     * 这一道<b>必须落在服务层</b>而不是只挂在按钮上：到点窗那条路、语音那条路、日历那条路
     * 最后都会落到这个方法。只禁按钮的话，老人从别处照样能把这顿记成"已服"，
     * 而家属看到的服药率就此变成一个假数字 —— 「任何方法都不能自己补录」也就成了空话。
     */
    @Test
    void markDone_用药提醒过了这顿_拒绝且不落库() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(now.minusMinutes(20), ElderReminder.RepeatType.NONE.getCode()));

        assertFalse(service.markDone(1L, 100L), "过了 T+15 的那顿药不归老人自己记");

        verify(elderReminderMapper, never()).update(any(), any());
        verify(elderNotificationService, never()).markNotificationsHandled(any(), any(), any());
    }

    /**
     * 复诊/喝水这类提醒<b>没有</b>「过了这顿」这回事。
     * <p>
     * 老人 15:20 才想起来点「下午三点复诊」的完成按钮，这件事该让他办成 ——
     * 上下界那条区间只属于服药（{@code DoseTimeline} 类注释里写着当天是怎么拆回来的）。
     */
    @Test
    void markDone_非用药提醒过了很久_仍然允许完成() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        ElderReminder visit = pending(now.minusHours(3), ElderReminder.RepeatType.NONE.getCode());
        visit.setContent("下午三点复诊");
        when(elderReminderMapper.selectOne(any())).thenReturn(visit);
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L), "复诊提醒没有'过时不许记'这回事");
    }

    @Test
    void expireOutdated_reportsAffectedRows() {
        when(elderReminderMapper.update(isNull(), any())).thenReturn(3);

        assertEquals(3, service.expireOutdated(LocalDateTime.now(BUSINESS_ZONE)));
    }

    // ── 每天重复：一行 = 一个疗程 ────────────────────────────────────────────

    @Test
    void create_dailyRepeat_persistsRepeatFields() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusHours(2);
        LocalDateTime until = at.plusDays(6);

        service.create(ElderReminderService.CreateCommand.daily(
                1L, at, "吃晚饭后的药", ElderReminder.Source.AI, null, "原话", null, until));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        ElderReminder saved = captor.getValue();
        assertEquals(ElderReminder.RepeatType.DAILY.getCode(), saved.getRepeatType());
        assertEquals(until, saved.getRepeatUntil());
        assertEquals(ElderReminder.Status.PENDING.getCode(), saved.getStatus(),
                "整段疗程只有一行，它必须先处于待提醒");
        assertEquals(0, saved.getNotifyCount());
    }

    @Test
    void create_once_writesRepeatTypeExplicitly() {
        // 显式写 'none'：V15 那条列默认值只在「这个字段被 INSERT 语句省略」时生效，
        // 而 MyBatis-Plus 是按实体拼列清单的——把语义押在数据库默认值上，
        // 换个字段填充策略就会把一次性提醒变成永久重复
        service.create(command(LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30), "喝水"));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        assertEquals(ElderReminder.RepeatType.NONE.getCode(), captor.getValue().getRepeatType());
        assertNull(captor.getValue().getRepeatUntil());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void markDone_daily_rollsToNextDayInsteadOfFinishing() {
        // ⚠️ 取「现在」而不是写死某一天：服务端销账要先过 [T-10, T+15) 那道闸
        // （吃药的事过了这顿归家属，2026-09-24），写死的过去时刻会被它拦下，
        // 这条用例就变成在测闸门而不是在测滚动
        LocalDateTime today = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(today, ElderReminder.RepeatType.DAILY.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L), "每天重复的「我已完成」只完成今天这一次");

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(today.plusDays(1)), "应滚到次日同一时刻，实际: " + values);
        assertFalse(values.contains(ElderReminder.Status.DONE.getCode()),
                "完成一天不该把整个疗程结束掉——明天还要响");
        // 两个「这一声发过没有」的标记必须一起归零：不归零的话，「每天」的提醒从第二天起
        // 就再也没有提前提醒（pre_notified 还是 1）和超时通知（overdue_notified 还是 1）（V19）
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.contains("pre_notified"), "滚动要复位提前提醒标记，实际: " + sqlSet);
        assertTrue(sqlSet.contains("overdue_notified"), "滚动要复位超时通知标记，实际: " + sqlSet);
    }

    /**
     * 老人连点两下「我已完成」时，第二次的条件更新会打空（{@code remindAt} 已被第一下改掉）。
     * <p>
     * 这一下<b>绝不能落到终态</b>：落到 done 就等于「今天点快了，后面几天的药都不提醒了」，
     * 而这恰恰是老人完全看不出来的那种故障——他只以为自己点了两下。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void markDone_dailyTwiceTapped_doesNotFinishCourseEarly() {
        // 同上一例：时刻取「现在」，免得被消账闸门拦在门外而测不到「连点两下」本身
        LocalDateTime today = LocalDateTime.now(BUSINESS_ZONE);
        when(elderReminderMapper.selectOne(any()))
                .thenReturn(pending(today, ElderReminder.RepeatType.DAILY.getCode()));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(0);

        assertFalse(service.markDone(1L, 100L), "重复点击不该把剩下的疗程一起收掉");

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertFalse(values.contains(ElderReminder.Status.DONE.getCode()),
                "滚不动时不能退化成「整条完成」，实际: " + values);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void markDone_dailyLastDay_finishesCourse() {
        // 顺序是「先判时候、再动手」：这里要测的是"最后一天该落 done"，
        // 所以时刻必须落在可记窗口里 —— 取"现在"，让闸门先放行
        LocalDateTime lastDay = LocalDateTime.now(BUSINESS_ZONE);
        ElderReminder last = pending(lastDay, ElderReminder.RepeatType.DAILY.getCode());
        last.setRepeatUntil(lastDay);
        when(elderReminderMapper.selectOne(any())).thenReturn(last);
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(ElderReminder.Status.DONE.getCode()),
                "最后一天完成才是整个疗程的终点，实际: " + values);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_nextOccurrenceArrived_rollsForward() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 18, 0);
        ElderReminder daily = pending(now.minusDays(1), ElderReminder.RepeatType.DAILY.getCode());
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.settleRepeating(now));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(now), "应滚到「刚到的这一次」，同一轮扫描紧接着就会推它");
        assertTrue(values.contains(0), "推送状态要归零，今晚才会重新走首次推送");
    }

    /**
     * 后端停机几天后重启：只滚到<b>最近一次</b>，不补偿一串。
     * <p>
     * 补偿一串等于把三天的药一次念给老人听（同 {@code push} 的「不追补」立场），
     * 他既不会被提醒到，还会被连着的通知吵一遍。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_stoppedForDays_rollsOnlyToLatestOccurrence() {
        LocalDateTime threeDaysAgo = LocalDateTime.of(2026, 9, 17, 18, 0);
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 10, 0);
        ElderReminder daily = pending(threeDaysAgo, ElderReminder.RepeatType.DAILY.getCode());
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.settleRepeating(now));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(LocalDateTime.of(2026, 9, 19, 18, 0)),
                "应滚到最近一次（9/19 18:00），而不是滚到未来或补推一串，实际: " + values);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_clampsToCourseEnd() {
        LocalDateTime start = LocalDateTime.of(2026, 9, 18, 18, 0);
        LocalDateTime until = LocalDateTime.of(2026, 9, 19, 18, 0);
        LocalDateTime now = LocalDateTime.of(2026, 9, 21, 10, 0);
        ElderReminder daily = pending(start, ElderReminder.RepeatType.DAILY.getCode());
        daily.setRepeatUntil(until);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.settleRepeating(now));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(until), "按天数差算出的目标超出疗程时要夹到疗程末，实际: " + values);
        assertFalse(values.contains(LocalDateTime.of(2026, 9, 21, 18, 0)),
                "不能滚出疗程范围，否则疗程末之后还会响一次");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_lastDayMissed_closesOutAsExpired() {
        LocalDateTime lastDay = LocalDateTime.of(2026, 9, 19, 18, 0);
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 18, 0);
        ElderReminder daily = pending(lastDay, ElderReminder.RepeatType.DAILY.getCode());
        daily.setRepeatUntil(lastDay);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.settleRepeating(now));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(ElderReminder.Status.EXPIRED.getCode()),
                "最后一次也没确认 → 置 expired（不是 done：done 的语义是老人说自己完成了），实际: " + values);
    }

    /**
     * 结算查询必须只碰「每天重复且待提醒」的行。
     * <p>
     * 少了 {@code repeat_type} 这个条件，一次性提醒也会被拿去按天滚动——
     * 老人说「1 小时后提醒我吃药」会变成每天都响。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_queryIsLimitedToDailyPending() {
        when(elderReminderMapper.selectList(any())).thenReturn(List.of());

        service.settleRepeating(LocalDateTime.of(2026, 9, 20, 18, 0));

        ArgumentCaptor<LambdaQueryWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(elderReminderMapper).selectList(captor.capture());
        LambdaQueryWrapper<ElderReminder> query = captor.getValue();
        assertTrue(query.getCustomSqlSegment().contains("repeat_type"),
                "结算查询缺 repeat_type 条件，实际: " + query.getCustomSqlSegment());
        assertTrue(query.getParamNameValuePairs().containsValue(ElderReminder.RepeatType.DAILY.getCode()),
                "结算只该针对每天重复的提醒");
    }

    /**
     * 过期清算必须放过重复提醒。
     * <p>
     * 否则老人漏一次，整条疗程会在次日凌晨被置成 expired —— 他从此再也收不到提醒，
     * 而系统里没有一行日志会告诉他这件事（回头也从 pending 里查不到了）。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void expireOutdated_queryExcludesRepeating() {
        when(elderReminderMapper.update(isNull(), any())).thenReturn(0);

        service.expireOutdated(LocalDateTime.of(2026, 9, 20, 3, 0));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<ElderReminder> update = captor.getValue();
        assertTrue(update.getCustomSqlSegment().contains("repeat_type"),
                "过期清算缺 repeat_type 条件，实际: " + update.getCustomSqlSegment());
        assertTrue(update.getParamNameValuePairs()
                        .containsValue(ElderReminder.RepeatType.NONE.getCode()),
                "只该清算一次性提醒，重复提醒的收尾交给 settleRepeating");
    }

    /**
     * 漏服一次之后，第二天照常收到提醒。
     * <p>
     * 这条是「每天重复」最核心的验收：结算与首次推送必须在<b>同一轮扫描</b>里接上。
     * 若结算被放到每天 3:00 的过期任务里，老人今天没应声就会导致<b>明天一整天收不到提醒</b>
     * （行还停在今天、且 notifyCount 已封顶到 2），补推恰好落在凌晨三点。
     */
    @Test
    void processDueReminders_settledRowIsPushedInTheSameRound() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 18, 0);
        ElderReminder daily = pending(now.minusDays(1), ElderReminder.RepeatType.DAILY.getCode());
        daily.setDrugName("降压药");
        daily.setNotifyCount(2);
        // ⓪结算命中该行 → ①提前提醒空 → ②首次到点命中它（结算后 notifyCount 与两个标记都归零）
        // → ③再次提醒空 → ④超时通知空
        when(elderReminderMapper.selectList(any()))
                .thenReturn(List.of(daily), List.of(), List.of(daily), List.of(), List.of());
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.processDueReminders(now), "结算之后同一轮就该把它推出去");

        verify(elderNotificationService).createNotification(
                eq(1L), eq(ElderReminderServiceImpl.NOTIFICATION_TYPE), any(), any(), any());
    }

    // ── 改吃法 → 把「每天同一时刻」的提醒挪到新钟点（2026-09-21 少爷定：要）──────

    @Test
    void shiftDailyTimeForDrug_只换钟点_日期不动() {
        LocalDateTime base = LocalDateTime.now(BUSINESS_ZONE).plusDays(2)
                .withHour(8).withMinute(0).withSecond(0).withNano(0);
        ElderReminder daily = pending(base, ElderReminder.RepeatType.DAILY.getCode());
        daily.setDrugName("降压药");
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.updateById(any())).thenReturn(1);

        assertEquals(1, service.shiftDailyTimeForDrug(1L, "降压药", LocalTime.of(21, 0)));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).updateById(captor.capture());
        assertEquals(base.withHour(21), captor.getValue().getRemindAt(),
                "只该换钟点：日期与分钟都得原样留着");
    }

    /**
     * 下午改成「早上吃」：新钟点今天已经过去了。
     * <p>
     * 若直接落成过去时刻，每分钟扫描的调度会<b>当场补弹一次</b>「该吃药了」——
     * 等于凭空多催一顿。必须顺延到明天同一钟点。
     * <p>
     * 断言写成「挪完仍在未来」而不是钉死某一天：本用例跑在任何时刻都得成立，
     * 而「在过去」正是这条 bug 的形态。
     */
    @Test
    void shiftDailyTimeForDrug_新钟点今天已过_顺延到明天() {
        LocalDateTime before = LocalDateTime.now(BUSINESS_ZONE);
        LocalDateTime base = before.plusHours(1);
        ElderReminder daily = pending(base, ElderReminder.RepeatType.DAILY.getCode());
        daily.setDrugName("降压药");
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.updateById(any())).thenReturn(1);

        assertEquals(1, service.shiftDailyTimeForDrug(1L, "降压药", LocalTime.MIDNIGHT));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).updateById(captor.capture());
        LocalDateTime moved = captor.getValue().getRemindAt();
        assertEquals(LocalTime.MIDNIGHT, moved.toLocalTime(), "钟点要落在新时段上");
        assertTrue(moved.isAfter(LocalDateTime.now(BUSINESS_ZONE)),
                "挪完必须仍在未来，否则扫描会立刻补弹一次，实际: " + moved);
        // 「不能比原来那次还早」只在 base 还落在今天时才说得通（2026-09-22 修掉这条时间敏感的断言）。
        // 23 点之后跑这条用例必然红：base = now+1h 已经跨到第二天凌晨 00:0X，而新钟点是零点——
        // 顺延后的 00:00 本就在 base 之前八分钟，可它**完全正确**：
        // 老人要的就是零点吃，原来那个 00:08 只是 base 恰好跨了天，不是他定下的时刻。
        // 真正要守的是上面那条「不许落成过去时刻」——那才是这条 bug 的形态。
        if (base.toLocalDate().equals(LocalDateTime.now(BUSINESS_ZONE).toLocalDate())) {
            assertFalse(moved.isBefore(base), "不能比原来那次还早，实际: " + moved);
        }
        assertFalse(moved.isAfter(base.plusDays(1)), "最多顺延一天，实际: " + moved);
    }

    @Test
    void shiftDailyTimeForDrug_疗程收尾时刻一起挪_且不早于下次响() {
        LocalDateTime base = LocalDateTime.now(BUSINESS_ZONE).plusDays(1)
                .withHour(8).withMinute(0).withSecond(0).withNano(0);
        ElderReminder daily = pending(base, ElderReminder.RepeatType.DAILY.getCode());
        daily.setDrugName("降压药");
        // 收尾就在同一天的 08:00：只挪 remindAt 不挪它，疗程最后一天会差出 13 小时
        daily.setRepeatUntil(base);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(daily));
        when(elderReminderMapper.updateById(any())).thenReturn(1);

        service.shiftDailyTimeForDrug(1L, "降压药", LocalTime.of(21, 0));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).updateById(captor.capture());
        ElderReminder saved = captor.getValue();
        assertEquals(base.withHour(21), saved.getRepeatUntil(), "收尾时刻要跟着挪");
        assertFalse(saved.getRepeatUntil().isBefore(saved.getRemindAt()),
                "收尾不能早于下一次该响的时刻，否则这次挪完就再也不响了");
    }

    @Test
    void shiftDailyTimeForDrug_说空药名_一条都不动() {
        assertEquals(0, service.shiftDailyTimeForDrug(1L, "  ", LocalTime.of(21, 0)));

        verifyNoInteractions(elderReminderMapper);
    }

    // ── 每 N 天（V18）───────────────────────────────────────────────────────

    @Test
    void create_每N天_落库带间隔天数() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30);

        service.create(ElderReminderService.CreateCommand.repeating(
                1L, at, "吃降压药", ElderReminder.Source.AI, null, "原话", null, 3, null));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        ElderReminder saved = captor.getValue();
        assertEquals(ElderReminder.RepeatType.INTERVAL.getCode(), saved.getRepeatType());
        assertEquals(3, saved.getIntervalDays(), "隔几天必须落库，否则滚动时无从知道步长");
        assertEquals(3, ElderReminder.RepeatType.stepDays(saved.getRepeatType(), saved.getIntervalDays()));
    }

    /** 间隔填 1 / 空 = 每天：这两档不该沾上 interval_days，免得库里出现自相矛盾的行 */
    @Test
    void create_每天_不留间隔天数() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30);

        service.create(ElderReminderService.CreateCommand.repeating(
                1L, at, "吃降压药", ElderReminder.Source.AI, null, "原话", null, 1, null));

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).insert(captor.capture());
        ElderReminder saved = captor.getValue();
        assertEquals(ElderReminder.RepeatType.DAILY.getCode(), saved.getRepeatType());
        assertNull(saved.getIntervalDays(), "每天不是间隔型，interval_days 必须留空");
        assertEquals(1, ElderReminder.RepeatType.stepDays(saved.getRepeatType(), saved.getIntervalDays()));
    }

    /**
     * 间隔天数必须是「能落地的天数」：0 天会让这条提醒在同一时刻反复滚动（每轮扫描都推一次），
     * 而不设上限的脏值会让「每 500 天」这种听错的话变成一条永不过期的重复提醒。
     */
    @Test
    void create_间隔天数不是天数_拒绝落库() {
        LocalDateTime at = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30);
        ElderReminderService.CreateCommand zero = new ElderReminderService.CreateCommand(
                1L, at, "吃降压药", ElderReminder.Source.AI, null, "原话", null,
                ElderReminder.RepeatType.INTERVAL, null, 0);
        ElderReminderService.CreateCommand huge = new ElderReminderService.CreateCommand(
                1L, at, "吃降压药", ElderReminder.Source.AI, null, "原话", null,
                ElderReminder.RepeatType.INTERVAL, null, 999);

        assertThrows(IllegalArgumentException.class, () -> service.create(zero));
        assertThrows(IllegalArgumentException.class, () -> service.create(huge));
        verify(elderReminderMapper, never()).insert(any());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void markDone_每三天_滚到三天后() {
        // 时刻取「现在」：消账闸门在服务端，写死的过去时刻会被判成"过了这顿"
        LocalDateTime today = LocalDateTime.now(BUSINESS_ZONE);
        ElderReminder interval = pending(today, ElderReminder.RepeatType.INTERVAL.getCode());
        interval.setIntervalDays(3);
        when(elderReminderMapper.selectOne(any())).thenReturn(interval);
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(service.markDone(1L, 100L));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper, times(1)).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(today.plusDays(3)), "「每 3 天」应滚到 9/23，实际: " + values);
        assertFalse(values.contains(today.plusDays(1)),
                "不能按每天滚——他会在不该吃药的那天被叫去吃药，实际: " + values);
    }

    /**
     * 相位护栏：停机几天后重启，「每 3 天」必须落在<b>整数格</b>上。
     * <p>
     * 上次 9/17 18:00、现在是 9/23 10:00 —— 该响过的格子是 9/20（9/23 那次今晚 18:00 才到）。
     * 若照「天数差」直接跳（每天那套写法），会跳到 9/22，"每 3 天"就漂成随机日子了。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_每三天_按整数格跳() {
        LocalDateTime last = LocalDateTime.of(2026, 9, 17, 18, 0);
        LocalDateTime now = LocalDateTime.of(2026, 9, 23, 10, 0);
        ElderReminder interval = pending(last, ElderReminder.RepeatType.INTERVAL.getCode());
        interval.setIntervalDays(3);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(interval));
        when(elderReminderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(1, service.settleRepeating(now));

        ArgumentCaptor<LambdaUpdateWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(elderReminderMapper).update(isNull(), captor.capture());
        Collection<Object> values = captor.getValue().getParamNameValuePairs().values();
        assertTrue(values.contains(LocalDateTime.of(2026, 9, 20, 18, 0)),
                "应落在 9/20 这个格子上，实际: " + values);
        assertFalse(values.contains(LocalDateTime.of(2026, 9, 22, 18, 0)),
                "照天数差跳会漂掉相位，实际: " + values);
    }

    /** 下一次还没到（隔 3 天、才过 2 天）就不该动：SQL 那道超集条件会把它捞出来，判定在这里 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_间隔还没到_不动() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 20, 18, 0);
        ElderReminder interval = pending(now.minusDays(2), ElderReminder.RepeatType.INTERVAL.getCode());
        interval.setIntervalDays(3);
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(interval));

        assertEquals(0, service.settleRepeating(now));

        verify(elderReminderMapper, never()).update(isNull(), any());
    }

    /** 结算查询必须同时覆盖「每天」与「每 N 天」，漏了后者那条疗程会静默停摆 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void settleRepeating_查询覆盖两种重复() {
        when(elderReminderMapper.selectList(any())).thenReturn(List.of());

        service.settleRepeating(LocalDateTime.of(2026, 9, 20, 18, 0));

        ArgumentCaptor<LambdaQueryWrapper<ElderReminder>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(elderReminderMapper).selectList(captor.capture());
        LambdaQueryWrapper<ElderReminder> query = captor.getValue();
        // 必须先取 SQL：参数值是拼 SQL 时才写进 paramNameValuePairs 的（惰性），直接读会拿到空
        assertTrue(query.getCustomSqlSegment().contains("repeat_type"),
                "结算查询缺 repeat_type 条件，实际: " + query.getCustomSqlSegment());
        Collection<Object> values = query.getParamNameValuePairs().values();
        assertTrue(values.contains(ElderReminder.RepeatType.DAILY.getCode())
                        || values.contains(ElderReminder.RepeatType.repeatingCodes()),
                "结算得把每天重复的捞进来，实际: " + values);
        assertTrue(values.contains(ElderReminder.RepeatType.INTERVAL.getCode())
                        || values.contains(ElderReminder.RepeatType.repeatingCodes()),
                "结算也得把「每 N 天」的捞进来——漏了它整条疗程就再也不响了，实际: " + values);
    }

    /**
     * 改吃法挪钟点时，「每 N 天」那一步要跨 N 天而不是一天。
     * <p>
     * 只顺一天的话这条提醒的间隔就变成了"2、3、2 天"这样乱跳——
     * 老人按日历核对吃药日时会发现对不上，而他不明白是自己改吃法改出来的。
     */
    @Test
    void shiftDailyTimeForDrug_每三天_顺延三天() {
        // base 取今天 23:30（一定在未来或刚过，查询由 mock 返回），新钟点取 00:00（一定已过今天）
        LocalDateTime base = LocalDateTime.now(BUSINESS_ZONE)
                .withHour(23).withMinute(30).withSecond(0).withNano(0);
        LocalTime newTime = LocalTime.of(0, 0);
        ElderReminder interval = pending(base, ElderReminder.RepeatType.INTERVAL.getCode());
        interval.setIntervalDays(3);
        interval.setDrugName("降压药");
        when(elderReminderMapper.selectList(any())).thenReturn(List.of(interval));
        when(elderReminderMapper.updateById(any())).thenReturn(1);

        service.shiftDailyTimeForDrug(1L, "降压药", newTime);

        ArgumentCaptor<ElderReminder> captor = ArgumentCaptor.forClass(ElderReminder.class);
        verify(elderReminderMapper).updateById(captor.capture());
        assertEquals(base.with(newTime).plusDays(3), captor.getValue().getRemindAt(),
                "「每 3 天」的提醒改吃法后应顺延 3 天，实际: " + captor.getValue().getRemindAt());
    }
}
