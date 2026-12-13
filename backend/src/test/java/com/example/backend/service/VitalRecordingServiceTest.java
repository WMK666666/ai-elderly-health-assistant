package com.example.backend.service;

import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.dto.VitalRecordOutcome;
import com.example.backend.model.dto.VitalRecordRequest;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.VitalRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 录入一次体征的规则 —— <b>页面按钮与语音两条路共用的那一份</b>。
 *
 * <p>钉住三件事，每一件都是"错了没人看得出来"的类型：
 * <ol>
 *   <li><b>数字不齐就反问，绝不替他补</b> —— 补一个低压上去，这份数据会一直错下去，
 *       他和医生都看不出来；</li>
 *   <li><b>同一天只有一行（后写覆盖前写）</b> —— 覆盖之后"第一次的数值"就没了，
 *       所以必须<b>在覆盖之前</b>把它取下来（通知家属的文案要说"前一次是多少"）；</li>
 *   <li><b>判定用的是推算年龄</b>（{@code UserAgeResolver}），不是库里那个死值 ——
 *       否则 80 岁的人会一直用 65-79 档的标准。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class VitalRecordingServiceTest {

    @Mock
    private VitalRecordService vitalRecordService;

    @Mock
    private VitalAnalysisService vitalAnalysisService;

    @Mock
    private VitalAlertNotifier vitalAlertNotifier;

    @Mock
    private UserAgeResolver userAgeResolver;

    @Mock
    private UserMapper userMapper;

    private VitalRecordingService service;

    @BeforeEach
    void setUp() {
        service = new VitalRecordingService(vitalRecordService, vitalAnalysisService,
                vitalAlertNotifier, userAgeResolver, userMapper);
    }

    // ────────────────────────── 数字不齐：反问，不落库 ──────────────────────────

    @Test
    void 听不出是血压还是血糖_先问清楚_不落库() {
        VitalRecordRequest request = new VitalRecordRequest();
        request.setSystolic(150);   // 老人只说了一个数 —— 可能是高压，也可能是血糖

        VitalRecordOutcome outcome = service.record(1L, request);

        assertFalse(outcome.isSuccess());
        assertEquals("signType", outcome.getNeedInfoField());
        assertNotNull(outcome.getMessage());
        verify(vitalRecordService, never()).saveOrUpdateToday(any());
    }

    @Test
    void 血压只说了高压_问低压_不落库() {
        stubUser(70);

        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType("blood_pressure");
        request.setSystolic(150);

        VitalRecordOutcome outcome = service.record(1L, request);

        assertFalse(outcome.isSuccess());
        assertEquals("diastolic", outcome.getNeedInfoField());
        verify(vitalRecordService, never()).saveOrUpdateToday(any());
    }

    @Test
    void 血糖没报数_问他血糖多少_不落库() {
        stubUser(70);

        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType("blood_sugar");

        VitalRecordOutcome outcome = service.record(1L, request);

        assertFalse(outcome.isSuccess());
        assertEquals("glucose", outcome.getNeedInfoField());
        verify(vitalRecordService, never()).saveOrUpdateToday(any());
    }

    // ────────────────────────── 判定用的是推算年龄 ──────────────────────────

    @Test
    void 血压判定按推算年龄走_不是库里那个死值() {
        // 库里填的是 79，但按"每年春节加一岁"推算出来已经 82 —— 必须按 82 判
        stubUser(82);
        when(vitalRecordService.findToday(1L, "blood_pressure")).thenReturn(null);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_pressure")).thenReturn(analysis("normal"));

        VitalRecordOutcome outcome = service.record(1L, bloodPressure(145, 89));

        assertTrue(outcome.isSuccess());
        // 145 对 65 岁以下算偏高，对 80 岁以上算平稳 —— 这里应该是"平稳"
        assertEquals("normal", outcome.getLevel(), "82 岁的人 145/89 是平稳的，用旧档就会误报偏高");

        ArgumentCaptor<VitalRecord> captor = ArgumentCaptor.forClass(VitalRecord.class);
        verify(vitalRecordService).saveOrUpdateToday(captor.capture());
        assertEquals("ge80", captor.getValue().getLevelAgeBand());
    }

    // ────────────────────────── 覆盖：第二次要拿得到第一次 ──────────────────────────

    @Test
    void 今天第一次记_secondTimeToday为false() {
        stubUser(70);
        when(vitalRecordService.findToday(1L, "blood_pressure")).thenReturn(null);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_pressure")).thenReturn(analysis("normal"));

        VitalRecordOutcome outcome = service.record(1L, bloodPressure(130, 80));

        assertFalse(outcome.isSecondTimeToday());
        // 第一次只提醒本人，通知器拿到的"覆盖前那一行"必须是 null
        verify(vitalAlertNotifier).notifyGuardianIfNeeded(eq(1L), isNull(), any(), any());
    }

    @Test
    void 今天第二次记_覆盖前那一行要传给通知器() {
        stubUser(75);
        VitalRecord first = new VitalRecord();
        first.setId(7L);
        first.setSystolic(150);
        first.setDiastolic(95);
        first.setGuardianNotified(0);

        when(vitalRecordService.findToday(1L, "blood_pressure")).thenReturn(first);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(7L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_pressure")).thenReturn(analysis("high"));
        when(vitalAlertNotifier.notifyGuardianIfNeeded(eq(1L), eq(first), any(), any())).thenReturn(true);

        VitalRecordOutcome outcome = service.record(1L, bloodPressure(148, 92));

        assertTrue(outcome.isSecondTimeToday());
        assertTrue(outcome.isGuardianNotified());
        // ⚠️ 覆盖之后第一次的数值就不存在了，所以必须把 first 原样传下去，
        //    通知文案里的"前一次 150/95"全靠它
        verify(vitalAlertNotifier).notifyGuardianIfNeeded(eq(1L), eq(first), any(), any());
    }

    @Test
    void 通知链路抛异常_也要把这次记录算成功() {
        stubUser(75);
        when(vitalRecordService.findToday(1L, "blood_pressure")).thenReturn(null);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_pressure")).thenReturn(analysis("high"));
        when(vitalAlertNotifier.notifyGuardianIfNeeded(anyLong(), any(), any(), any()))
                .thenThrow(new RuntimeException("短信通道炸了"));

        VitalRecordOutcome outcome = service.record(1L, bloodPressure(150, 95));

        assertTrue(outcome.isSuccess(),
                "通知家属失败不能把「已经记下了」这件事盖掉 —— 老人听到没记上会再测一遍，"
                        + "反而多出一条覆盖记录");
        assertFalse(outcome.isGuardianNotified());
    }

    // ────────────────────────── 血糖的时机 ──────────────────────────

    @Test
    void 血糖没说饭前饭后_记成随机并在回话里追问他() {
        stubUser(70);
        when(vitalRecordService.findToday(1L, "blood_sugar")).thenReturn(null);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_sugar")).thenReturn(analysis("normal"));

        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType("blood_sugar");
        request.setGlucose(new BigDecimal("6.8"));

        VitalRecordOutcome outcome = service.record(1L, request);

        assertTrue(outcome.isSuccess());
        ArgumentCaptor<VitalRecord> captor = ArgumentCaptor.forClass(VitalRecord.class);
        verify(vitalRecordService).saveOrUpdateToday(captor.capture());
        assertEquals("random", captor.getValue().getMeasureTiming());
        assertTrue(outcome.getMessage().contains("饭前还是饭后"),
                "空腹和饭后用的判定线完全不同，他补一句就能重判");
    }

    @Test
    void 血糖说了饭后_按饭后线判并记下时机() {
        stubUser(70);
        when(vitalRecordService.findToday(1L, "blood_sugar")).thenReturn(null);
        when(vitalRecordService.saveOrUpdateToday(any())).thenAnswer(inv -> {
            VitalRecord r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });
        when(vitalAnalysisService.analyze(1L, "blood_sugar")).thenReturn(analysis("high"));

        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType("blood_sugar");
        request.setGlucose(new BigDecimal("12.3"));
        request.setTiming("after_meal");

        VitalRecordOutcome outcome = service.record(1L, request);

        assertTrue(outcome.isSuccess());
        ArgumentCaptor<VitalRecord> captor = ArgumentCaptor.forClass(VitalRecord.class);
        verify(vitalRecordService).saveOrUpdateToday(captor.capture());
        assertEquals("after_meal", captor.getValue().getMeasureTiming());
        // 12.3 饭后对 70 岁是偏高（线是 11.1）
        assertEquals("high", captor.getValue().getLevel());
    }

    // ────────────────────────── 测试脚手架 ──────────────────────────

    private void stubUser(int age) {
        SysUser user = new SysUser();
        user.setUserId(1L);
        user.setAge(age);
        when(userMapper.selectById(1L)).thenReturn(user);
        when(userAgeResolver.currentAge(any(SysUser.class))).thenReturn(age);
    }

    private static VitalRecordRequest bloodPressure(int systolic, int diastolic) {
        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType("blood_pressure");
        request.setSystolic(systolic);
        request.setDiastolic(diastolic);
        return request;
    }

    private static VitalAnalysis analysis(String level) {
        return VitalAnalysis.builder()
                .signType("blood_pressure")
                .signTypeLabel("血压")
                .level(level)
                .levelLabel("normal".equals(level) ? "正常" : "偏高")
                .summary("正常".equals(level) ? "一直挺稳的" : "偏高")
                .advice("这血压有点高，歇会儿再量一次；不舒服就给家里人打电话。")
                .spokenText("偏高。这血压有点高，歇会儿再量一次；不舒服就给家里人打电话。")
                .build();
    }
}
