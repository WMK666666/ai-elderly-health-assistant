package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.model.dto.ElderReminderDTO;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.service.ElderReminderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 老人定时提醒控制器单元测试。
 * <p>
 * 这里钉过一件小事，但它曾真实地坑过老人：DTO 上曾有一个布尔 {@code followUp}，同时决定了弹窗的
 * 图标（⏳/💊）、标题（「还没完成吗」/「用药提醒」）和正文句式；它由 {@code notifyCount >= 2}
 * 推出来，曾一度写成 {@code >= 1}——字面没错，但推出去的那一次<b>正是老人还没回应的这一次</b>，
 * 于是老人第一次看到提醒就被问「还没完成吗？」。
 * <p>
 * 那个布尔已经删掉了：它只分得出「首次 / 催办」两档，而这条线现在是四声
 * （T-10 提前 / T 到点 / T+10 再次 / T+15 未完成），两档表达不了。取而代之的是后端算好的
 * {@code stage} 与 {@code overdue}（唯一真源 {@code DoseTimeline}）——
 * 前端只渲染、不再自己拿 {@code Date.now()} 减一遍。历史教训由 {@code DoseTimelineTest}
 * 的边界用例接着钉。
 */
@ExtendWith(MockitoExtension.class)
class ElderReminderControllerTest {


    @Mock private ElderReminderService elderReminderService;

    private ElderReminderController controller;

    @BeforeEach
    void setUp() {
        controller = new ElderReminderController(elderReminderService);
        // 控制器靠 SecurityContextHolder 取当前老人 id，且要求 principal 是 Long
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(6L, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private ElderReminder reminder(long id, String content, Integer notifyCount) {
        ElderReminder r = new ElderReminder();
        r.setId(id);
        r.setUserId(6L);
        r.setContent(content);
        r.setDrugName("降压药");
        r.setRemindAt(LocalDateTime.of(2026, 9, 17, 22, 55));
        r.setNotifyCount(notifyCount);
        r.setStatus(ElderReminder.Status.PENDING.getCode());
        return r;
    }

    /**
     * 同 {@link #reminder}，但把到点时刻改成「相对现在」。
     * <p>
     * 「我完成了」那道闸门看的是真实时钟（[T-10, T+15)），写死的时刻拿今天去比必然落在窗外，
     * 用例就会变成在测闸门而不是在测它本来要钉的那件事。
     */
    private ElderReminder pendingAt(LocalDateTime remindAt, Integer notifyCount) {
        ElderReminder r = reminder(13L, "吃降压药", notifyCount);
        r.setRemindAt(remindAt);
        return r;
    }

    private List<ElderReminderDTO> listDueWith(ElderReminder... reminders) {
        when(elderReminderService.listDue(eq(6L), any())).thenReturn(List.of(reminders));
        ResponseResult<List<ElderReminderDTO>> result = controller.listDue();
        assertNotNull(result.getData());
        return result.getData();
    }

    @Test
    void 字段映射_药名与提醒时刻都要带给前端() {
        List<ElderReminderDTO> due = listDueWith(reminder(13L, "吃降压药", 1));
        ElderReminderDTO dto = due.get(0);

        assertEquals(Long.valueOf(13L), dto.getReminderId());
        assertEquals("吃降压药", dto.getContent());
        assertEquals("降压药", dto.getDrugName(), "药名决定弹窗标题是「用药提醒」还是「定时提醒」");
        // 前端只取时分展示，这里仍按完整时间给，避免前端再各自解析一遍
        assertEquals("2026-09-17 22:55", dto.getRemindAt());
    }

    @Test
    void 提醒时刻为空时给空串_不让前端拿到null去拼字符串() {
        ElderReminder r = reminder(13L, "把药盒收好", 0);
        r.setRemindAt(null);

        List<ElderReminderDTO> due = listDueWith(r);

        assertEquals("", due.get(0).getRemindAt());
    }

    @Test
    void 未认证时返回空列表而不是报错_补拉这条路不能反过来把页面卡住() {
        SecurityContextHolder.clearContext();

        ResponseResult<List<ElderReminderDTO>> result = controller.listDue();

        assertNotNull(result.getData());
        assertTrue(result.getData().isEmpty());
        verify(elderReminderService, never()).listDue(any(), any());
    }

    @Test
    void 服务返回null时按空列表处理() {
        when(elderReminderService.listDue(eq(6L), any())).thenReturn(null);

        ResponseResult<List<ElderReminderDTO>> result = controller.listDue();

        assertTrue(result.getData().isEmpty());
    }

    @Test
    void 确认完成_正常变更时changed为true() {
        // 到点已过 5 分钟：在可记窗口里（控制器先取整条待办才判时候，见 markDone）
        when(elderReminderService.findPending(6L, 13L))
                .thenReturn(pendingAt(LocalDateTime.now(BUSINESS_ZONE).minusMinutes(5), 1));
        when(elderReminderService.markDone(6L, 13L)).thenReturn(true);

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.TRUE, result.getData().get("changed"));
        assertEquals(Long.valueOf(13L), result.getData().get("reminderId"));
    }

    @Test
    void 确认完成_重复点时changed为false且不算失败() {
        // 老人手抖连点两下不是错误，前端也不该为此弹报错
        when(elderReminderService.findPending(6L, 13L))
                .thenReturn(pendingAt(LocalDateTime.now(BUSINESS_ZONE).minusMinutes(5), 1));
        when(elderReminderService.markDone(6L, 13L)).thenReturn(false);

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.FALSE, result.getData().get("changed"));
    }

    /**
     * 还没到点前 10 分钟就点「我完成了」：一句「已经处理过了」糊弄不过去。
     * <p>
     * 这里必须回「几点才能记」，而且<b>一个字都不能落库</b> ——
     * 落下去的话，他晚上就再也收不到这条提醒了，而系统替他记了什么他并不知道。
     */
    @Test
    void 确认完成_还没到点时回tooEarly且不落库() {
        LocalDateTime remindAt = LocalDateTime.now(BUSINESS_ZONE).plusMinutes(30);
        when(elderReminderService.findPending(6L, 13L)).thenReturn(pendingAt(remindAt, 0));

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.FALSE, result.getData().get("changed"));
        assertEquals(Boolean.TRUE, result.getData().get("tooEarly"),
                "要让前端知道这是「还没到点」而不是「已经记过」，不然老人会一直点");
        assertTrue(result.getMessage().contains(remindAt.format(DateTimeFormatter.ofPattern("HH:mm"))),
                "话术要念出这条提醒的真实时刻，实际: " + result.getMessage());
        verify(elderReminderService, never()).markDone(any(), any());
    }

    /**
     * 吃药的事过了 T+15：老人端任何一条路都不再让他自己补录
     * （2026-09-24 少爷要求「堵死所有入口」）。
     * <p>
     * 话术与语音那条路是<b>同一句</b>（{@code DoseTimeline.PAST_DOSE_WINDOW_REPLY}）——
     * 同一个处境说两句不同的话，老人会以为是两件不同的事，然后换一条路再试一遍。
     */
    @Test
    void 确认完成_用药提醒过了这顿_回定稿话术且不落库() {
        when(elderReminderService.findPending(6L, 13L))
                .thenReturn(pendingAt(LocalDateTime.now(BUSINESS_ZONE).minusMinutes(20), 2));

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.FALSE, result.getData().get("changed"));
        assertEquals(Boolean.TRUE, result.getData().get("tooLate"),
                "要让前端知道这是「过了这顿」而不是「已经记过」——两种拒绝的下一步完全不同");
        assertEquals("这顿药已经过了时候啦，请和家属确定", result.getMessage());
        verify(elderReminderService, never()).markDone(any(), any());
    }

    /**
     * 复诊提醒过了这顿照样能记。
     * <p>
     * 上下界那段区间只属于服药：老人 15:20 才想起来点「下午三点复诊」的完成按钮，
     * 这件事该让他办成 —— 拿服药那套去卡它，等于把一条正常能办的事拒之门外。
     */
    @Test
    void 确认完成_非用药提醒过了这顿_仍可完成() {
        ElderReminder visit = pendingAt(LocalDateTime.now(BUSINESS_ZONE).minusMinutes(20), 1);
        visit.setContent("下午三点复诊");
        visit.setDrugName(null);
        when(elderReminderService.findPending(6L, 13L)).thenReturn(visit);
        when(elderReminderService.markDone(6L, 13L)).thenReturn(true);

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.TRUE, result.getData().get("changed"));
        assertNull(result.getData().get("tooLate"));
    }

    /**
     * DTO 上要带「这是不是吃药的事」：前端靠它决定「我完成了」按钮给不给点。
     * <p>
     * 这个判断绝不能下到浏览器里各写一份 —— 「吃降压药」和「每早一片」都算吃药，
     * 前端认不全，认漏了就会给一个过点也照样能点的按钮。
     */
    @Test
    void 字段映射_吃药的事由后端算出交给前端() {
        ElderReminder dose = reminder(31L, "吃降压药", 1);
        ElderReminder water = reminder(32L, "喝水", 0);
        water.setDrugName(null);

        List<ElderReminderDTO> due = listDueWith(dose, water);

        assertTrue(due.get(0).isMedicationKind(), "带药名/含药字样的提醒算吃药的事");
        assertFalse(due.get(1).isMedicationKind(), "「喝水」不是吃药，过一天也能点完成");
    }

    /**
     * 档位与「未完成」由后端算好交给前端 —— 前端不再自己拿 {@code Date.now()} 减一遍。
     * <p>
     * 这条测试钉的是"只有一处答案"：四个阈值（T-10 / T / T+10 / T+15）一旦有第二份，
     * 老人看到的就是自相矛盾的两句话（日历写「漏服」、弹窗还在催他吃药）。
     */
    @Test
    void 拉取待处理提醒_带上时间线档位与未完成标记() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        ElderReminder soon = reminder(21L, "喝水", 0);
        soon.setRemindAt(now.plusMinutes(5));      // T-5：提前那一档
        ElderReminder late = reminder(22L, "吃降压药", 2);
        late.setRemindAt(now.minusMinutes(20));    // T+20：已超时、已通知家属
        when(elderReminderService.listDue(eq(6L), any())).thenReturn(List.of(soon, late));

        ResponseResult<List<ElderReminderDTO>> result = controller.listDue();

        List<ElderReminderDTO> due = result.getData();
        assertEquals("pre_remind", due.get(0).getStage());
        assertFalse(due.get(0).isOverdue());
        assertEquals("notify_family", due.get(1).getStage());
        assertTrue(due.get(1).isOverdue(), "超时那一档要在日历上写「未完成」");
    }

    @Test
    void 确认完成_未认证时不落库() {
        SecurityContextHolder.clearContext();

        ResponseResult<Map<String, Object>> result = controller.markDone(13L);

        assertEquals(Boolean.FALSE, result.getData().get("changed"));
        verify(elderReminderService, never()).markDone(any(), any());
    }
}
