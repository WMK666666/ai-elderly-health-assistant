package com.example.backend.service.ai;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.dto.DrugDetailResponse;
import com.example.backend.model.dto.DrugSearchResponse;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.dto.MedicineQuantityAdjust;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.dto.TodayPlanItemDTO;
import com.example.backend.model.dto.TodayPlanResponseDTO;
import com.example.backend.model.dto.UpdateMedicineRequest;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.service.AlertAckService;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.DrugService;
import com.example.backend.service.MedicineBoxService;
import com.example.backend.service.PlanService;
import com.example.backend.service.SmsNotificationService;
import com.example.backend.service.ai.impl.AiToolServiceImpl;
import com.example.backend.service.ai.impl.VitalToolHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * AiToolServiceImpl 单测。
 * <p>
 * 覆盖三类约束：
 * <ol>
 *   <li><b>单一真源一致性</b>：工具定义（description）与系统提示词引导（buildToolGuidance）
 *       都必须包含该工具的全部触发话术，防止「改话术漏改一处」；</li>
 *   <li><b>参数缺失不落库</b>：时间解析不出来、药名对不上时，一律返回失败 JSON，
 *       不能猜着写数据；</li>
 *   <li><b>模糊匹配不替老人做主</b>：命中多条提醒 / 多份待服药时，列回去让模型追问，
 *       而不是随便挑一条执行。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class AiToolServiceImplTest {


    @Mock private MedicineBoxService medicineBoxService;
    @Mock private PlanService planService;
    @Mock private SmsNotificationService smsNotificationService;
    @Mock private GuardianElderRelationMapper guardianElderRelationMapper;
    @Mock private UserMapper userMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private DrugService drugService;
    @Mock private ElderReminderService elderReminderService;
    @Mock private AlertAckService alertAckService;
    /** 健康记录工具（record_vital_sign / query_vital_signs）——本测试不测它的内部逻辑，
     *  但构造器要求传，mock 掉即可；它的行为由 VitalRecordingServiceTest 覆盖。 */
    @Mock private VitalToolHandler vitalToolHandler;

    private AiToolServiceImpl toolService;

    /** 用真货而不是 mock：换算「两盒 × 一盒装量」的逻辑就在它里面，mock 掉等于把这段逻辑测没了 */
    private DrugSpecLookup drugSpecLookup;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        drugSpecLookup = new DrugSpecLookup(drugBaseMapper);
        toolService = new AiToolServiceImpl(medicineBoxService, planService, smsNotificationService,
                guardianElderRelationMapper, userMapper, drugBaseMapper, drugService, drugSpecLookup,
                elderReminderService, objectMapper, alertAckService, vitalToolHandler);
    }

    // ── 单一真源一致性 ──────────────────────────────────────────────────────

    /** 工具名 → 该工具的 triggers（与 TOOL_SPECS 对齐，加了工具就要在这里补一行） */
    private static final Map<String, List<String>> EXPECTED_TRIGGERS = Map.ofEntries(
            Map.entry("query_medicine_box", List.of("药箱里有什么药", "我都在吃什么药")),
            Map.entry("create_medication_plan", List.of("帮我安排今天的吃药计划", "今天的药怎么吃")),
            // 与 create_medication_plan 是两件事：这条排「某一盒药的一段日子」，那条排「哪一天」。
            // 混了会把一个疗程静默排成一天，所以两条的触发话术要各自认得出来
            Map.entry("create_drug_course",
                    List.of("医生说这盒药先吃两个星期",
                            "帮我安排阿司匹林从明天吃到下周三，一天两次",
                            "这盒药从今天起一天吃两次，早上晚上各一片")),
            // mark_dose_missed（「今天忘了吃XX药」）已于 2026-09-25 随「跳过」整体删除（少爷拍板）
            Map.entry("notify_guardian", List.of("通知", "告诉我家人", "让子女知道")),
            Map.entry("create_reminder", List.of("1小时后提醒我吃药", "明天早上8点提醒我复诊", "半小时后提醒我喝水")),
            Map.entry("query_today_reminders", List.of("我今天还有什么提醒", "今天还有什么事要做")),
            // 与 query_today_reminders 是两条时间线：这条查「今天该吃的药」，那条查「今天要做的事」
            Map.entry("query_medication_plan", List.of("我的用药日历", "今天还有什么药没吃", "今天该吃哪些药")),
            Map.entry("cancel_reminder", List.of("取消提醒", "不用提醒我了", "把那个提醒删了")),
            // 例句里没有「降压药吃完了」：那是「整盒没了」，归 finish_medicine_box
            Map.entry("mark_dose_taken", List.of("我吃过了", "药吃了", "刚吃过降压药")),
            Map.entry("add_medicine_box",
                    List.of("医生今天给我开了一盒药，帮我加入药箱", "帮我加一盒999感冒灵，一天两次")),
            // 改「还剩多少」：掉了几颗 / 自己数过 / 数不清，三件事同一个出口
            Map.entry("adjust_medicine_quantity",
                    List.of("阿司匹林掉了3片", "我数了降压药还有25片", "这个药我不知道还剩多少")),
            Map.entry("update_medicine_box",
                    List.of("把阿司匹林改成一天两次", "降压药以后一次吃两片")),
            Map.entry("finish_medicine_box", List.of("降压药吃完了", "板蓝根喝光了", "那盒药没了")),
            Map.entry("discard_expired_medicine", List.of("过期的阿司匹林我扔了", "那盒过期药丢掉不要了")),
            Map.entry("stop_medicine", List.of("阿司匹林以后不吃了", "那个药不用了，别再提醒我", "这个药我停了")),
            Map.entry("acknowledge_alerts", List.of("我知道了", "晓得了", "我听见了", "别再念了")),
            // 带路：老人问「某功能在哪/怎么用」，尤其他不认字。不改数据，只改界面
            Map.entry("open_module", List.of("药箱管理在哪", "我不认识字，这药怎么加到药箱里",
                    "用药日历怎么打开", "怎么看药有没有过期")),
            // 「今日养生」那张卡片的两个按钮（2026-09-26 加，同日随卡片改名）：
            // 念一遍 / 换一篇。它不改任何数据，所以不在确认集合里；也不带课文内容，课文由卡片那条链路念。
            // 旧名字（今日一课 / 每日一课）写进 description 里当同义词，不改 triggers ——
            // 老人真说旧名时由规则层兜着（见 RuleIntentResolver 的每日一课识别词）
            Map.entry("daily_lesson_action", List.of("念一下今日养生", "今天的养生内容讲的是什么",
                    "把养生小知识念给我听", "接着念", "不听了",
                    "这个不想听，换一篇", "重新生成今日养生")),
            // 健康记录（2026-09-27 加，第 19/20 个工具）：一条录入、一条查询。
            // ⚠️ 与 mark_dose_taken（「我吃了」=记吃药这件事）完全不同 —— 这两条记的是「测出来的数值」，
            // 混了会把「高压150」当成吃药销账。
            Map.entry("record_vital_sign", List.of("高压150低压95", "记一下血压", "量了血压150/95", "血糖6.8",
                    "测了血糖，饭后7.2", "帮我记一下今天的血压")),
            Map.entry("query_vital_signs", List.of("我血压多少", "最近血糖怎么样", "这几天血压正常吗", "我昨天量的多少",
                    "我这周测的怎么样")));

    @Test
    void 工具定义_数量与EXPECTED_TRIGGERS一致且名字正确() {
        List<Map<String, Object>> tools = toolService.getToolDefinitions();
        assertEquals(EXPECTED_TRIGGERS.size(), tools.size(),
                "工具数量变了就要同步更新 EXPECTED_TRIGGERS，否则一致性测试形同虚设");

        List<String> names = tools.stream()
                .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                .toList();
        assertTrue(names.containsAll(EXPECTED_TRIGGERS.keySet()),
                "实际工具名: " + names + "，期望包含: " + EXPECTED_TRIGGERS.keySet());
    }

    @Test
    void description_必须包含各自全部触发话术() {
        for (Map<String, Object> tool : toolService.getToolDefinitions()) {
            Map<?, ?> function = (Map<?, ?>) tool.get("function");
            String name = (String) function.get("name");
            String description = (String) function.get("description");
            for (String trigger : EXPECTED_TRIGGERS.get(name)) {
                assertTrue(description.contains(trigger),
                        "工具 " + name + " 的 description 缺少触发话术: " + trigger);
            }
        }
    }

    @Test
    void toolRule_必须包含全部工具名触发话术和参数用法() {
        String guidance = toolService.buildToolGuidance();
        for (Map.Entry<String, List<String>> entry : EXPECTED_TRIGGERS.entrySet()) {
            assertTrue(guidance.contains(entry.getKey()), "toolRule 缺少工具: " + entry.getKey());
            for (String trigger : entry.getValue()) {
                assertTrue(guidance.contains(trigger),
                        "toolRule 缺少触发话术: " + trigger + "（工具 " + entry.getKey() + "）");
            }
        }
        assertTrue(guidance.contains("timeSlot"), "toolRule 缺少 timeSlot 用法说明");
        assertTrue(guidance.contains("message"), "toolRule 缺少 message 用法说明");
        assertTrue(guidance.contains("→ 调用"), "toolRule 缺少「→ 调用」引导格式");
    }

    @Test
    void 未知工具_返回失败JSON() throws Exception {
        JsonNode json = read(toolService.execute(1L, "not_exist_tool", "{}"));
        assertFalse(json.path("success").asBoolean());
        assertTrue(json.path("message").asText().contains("未知工具"));
    }

    @Test
    void 已删除的mark_dose_missed_被当成未知工具拒掉() throws Exception {
        // 2026-09-25：「跳过 / 认领漏服」整体删除后，模型万一还吐这个工具名，
        // 必须落到 default 分支被明确拒掉 —— 绝不能静默匹配到别的工具上去。
        JsonNode json = read(toolService.execute(1L, "mark_dose_missed", "{\"drugName\":\"阿司匹林\"}"));
        assertFalse(json.path("success").asBoolean());
        assertTrue(json.path("message").asText().contains("未知工具"));
    }

    // ── create_reminder ─────────────────────────────────────────────────────

    @Test
    void createReminder_只给delayMinutes_按相对时长落库() throws Exception {
        when(elderReminderService.create(any())).thenReturn(persistedReminder(9L));

        JsonNode json = read(toolService.execute(1L,
                "create_reminder", "{\"content\":\"吃降压药\",\"delayMinutes\":60}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<ElderReminderService.CreateCommand> captor =
                ArgumentCaptor.forClass(ElderReminderService.CreateCommand.class);
        verify(elderReminderService).create(captor.capture());
        ElderReminderService.CreateCommand command = captor.getValue();

        assertEquals("吃降压药", command.content());
        assertEquals(1L, command.userId());
        assertEquals(ElderReminder.Source.AI, command.source(), "语音创建的提醒必须记成 AI 来源，便于事后追溯");
        long diff = Math.abs(Duration.between(
                command.remindAt(), LocalDateTime.now(BUSINESS_ZONE).plusMinutes(60)).toMinutes());
        assertTrue(diff <= 1, "提醒时刻应约为 60 分钟后，实际差 " + diff + " 分钟");
    }

    @Test
    void createReminder_absoluteTime优先于delayMinutes() {
        when(elderReminderService.create(any())).thenReturn(persistedReminder(9L));

        // 故意让两者冲突：显式钟点是能念给老人复核的，应当以它为准
        toolService.execute(1L, "create_reminder",
                "{\"content\":\"复诊\",\"delayMinutes\":9999,\"absoluteTime\":\"2026-12-31 08:30\"}");

        ArgumentCaptor<ElderReminderService.CreateCommand> captor =
                ArgumentCaptor.forClass(ElderReminderService.CreateCommand.class);
        verify(elderReminderService).create(captor.capture());
        assertEquals(LocalDateTime.of(2026, 12, 31, 8, 30), captor.getValue().remindAt());
    }

    @Test
    void createReminder_时间解析不出来_绝不落库() throws Exception {
        JsonNode json = read(toolService.execute(1L, "create_reminder",
                "{\"content\":\"吃药\",\"absoluteTime\":\"下周三\"}"));

        assertFalse(json.path("success").asBoolean());
        assertTrue(json.path("message").asText().contains("没听清"),
                "应明确告知时间没听清，实际: " + json.path("message").asText());
        verify(elderReminderService, never()).create(any());
    }

    @Test
    void createReminder_缺content_绝不落库() throws Exception {
        JsonNode json = read(toolService.execute(1L, "create_reminder", "{\"delayMinutes\":30}"));

        assertFalse(json.path("success").asBoolean());
        assertTrue(json.path("message").asText().contains("content"));
        verify(elderReminderService, never()).create(any());
    }

    @Test
    void createReminder_业务校验失败_把原因透传给模型() throws Exception {
        when(elderReminderService.create(any()))
                .thenThrow(new IllegalArgumentException("提醒时间已经过去了，请重新确认时间"));

        JsonNode json = read(toolService.execute(1L, "create_reminder",
                "{\"content\":\"吃药\",\"delayMinutes\":30}"));

        assertFalse(json.path("success").asBoolean());
        assertTrue(json.path("message").asText().contains("已经过去"),
                "校验原因要原样透传，模型才能引导老人改口。实际: " + json.path("message").asText());
    }

    // ── query_today_reminders ───────────────────────────────────────────────

    @Test
    void queryTodayReminders_只报未完成并把已完成单独计数() throws Exception {
        when(elderReminderService.listByDate(eq(1L), any())).thenReturn(List.of(
                reminder(11L, "喝水", LocalDateTime.now(BUSINESS_ZONE).plusHours(1), ElderReminder.Status.PENDING),
                reminder(12L, "吃药", LocalDateTime.now(BUSINESS_ZONE).minusHours(1), ElderReminder.Status.DONE)));

        JsonNode json = read(toolService.execute(1L, "query_today_reminders", "{}"));

        assertTrue(json.path("success").asBoolean());
        assertEquals(1, json.path("data").path("count").asInt(), "已完成的不该混进待办");
        assertEquals(1, json.path("data").path("doneCount").asInt());
        assertEquals(11L, json.path("data").path("reminders").get(0).path("reminderId").asLong());
    }

    @Test
    void queryTodayReminders_顺带报一句今天的药还有几顿没吃() throws Exception {
        // 老人分不清「提醒」和「该吃的药」——在他那儿是同一件事的两个部分。
        // 所以不管模型选了哪一件工具，两条线都要答上（2026-09-22 少爷定）。
        when(elderReminderService.listByDate(eq(1L), any())).thenReturn(List.of(
                reminder(11L, "喝水", LocalDateTime.now(BUSINESS_ZONE).plusHours(1), ElderReminder.Status.PENDING)));
        MedicationPlan missed = plan(21L, 1L, "morning");
        missed.setStatus(MedicationPlan.Status.MISSED.getCode());
        when(planService.list(anyPlanQuery())).thenReturn(List.of(missed));
        when(drugBaseMapper.selectById(1L)).thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));

        JsonNode json = read(toolService.execute(1L, "query_today_reminders", "{}"));

        assertTrue(json.path("success").asBoolean());
        assertEquals(1, json.path("data").path("count").asInt(), "主答仍是提醒");
        assertEquals(1, json.path("data").path("medicationRemainingCount").asInt(),
                "另一条线（今天没吃的药）也要放进 data，模型才念得出来");
        String message = json.path("message").asText();
        assertTrue(message.contains("另外，今天的药还有"), "回话要带一句日历，实际: " + message);
        assertTrue(message.contains("三九感冒灵"), "念的是屏幕上那个名字，实际: " + message);
    }

    // ── query_medication_plan（用药日历，与上面的提醒是两条时间线）────────────────
    //
    // 为什么单独一件工具：老人问「我的用药日历，还有什么药没吃」时，若清单里没有「用药日历」，
    // 模型只好拿最像的 query_today_reminders 去凑，答的是「您晚上8点有条提醒」，而他今天早上
    // 漏服的那顿药一个字没提（#4 实测）。
    // 但两条线**互为对方的补白**：谁被调起来，另一个都要顺带答一句（2026-09-22 少爷定）。

    @Test
    void queryMedicationPlan_漏服也算没吃_并按上午到睡前的顺序念() throws Exception {
        MedicationPlan missedMorning = plan(21L, 1L, "morning");
        missedMorning.setStatus(MedicationPlan.Status.MISSED.getCode());
        missedMorning.setDosageAtTime("1袋");
        MedicationPlan takenNoon = plan(22L, 1L, "noon");
        takenNoon.setStatus(MedicationPlan.Status.TAKEN.getCode());
        MedicationPlan pendingEvening = plan(23L, 2L, "evening");
        // 刻意乱序塞进去：日历必须自己按 上午→中午→晚上→睡前 排，不能照数据库返回顺序念，
        // 更不能靠 SQL 的 order by time_slot（那是字母序，念出来是「睡前、晚上、上午、中午」）
        when(planService.list(anyPlanQuery())).thenReturn(List.of(pendingEvening, takenNoon, missedMorning));
        when(drugBaseMapper.selectById(1L)).thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));
        when(drugBaseMapper.selectById(2L)).thenReturn(drug("硝苯地平缓释片", null, null));

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertEquals(2, json.path("data").path("remainingCount").asInt(),
                "漏服的那顿对老人来说就是「没吃」，必须算进来");
        assertEquals(1, json.path("data").path("takenCount").asInt());
        JsonNode remaining = json.path("data").path("remaining");
        assertEquals("morning", remaining.get(0).path("timeSlot").asText(), "要先念上午那顿");
        assertEquals("evening", remaining.get(1).path("timeSlot").asText());
        assertEquals("早上", remaining.get(0).path("timeSlotLabel").asText(),
                "口语标签走 ReminderTimeResolver（morning → 早上），不是枚举里的「上午」");
        assertEquals("三九感冒灵", remaining.get(0).path("drugName").asText(),
                "药名走 DrugDisplayName（箱名优先），不许各处自己写 if-else");
        assertEquals("已错过", remaining.get(0).path("statusLabel").asText());
        assertEquals("1袋", remaining.get(0).path("dosage").asText());
        assertTrue(json.path("message").asText().contains("2"),
                "回话要念出还有几顿没吃，实际: " + json.path("message").asText());
    }

    @Test
    void queryMedicationPlan_顺带报一句今天还有什么提醒() throws Exception {
        MedicationPlan missed = plan(21L, 1L, "morning");
        missed.setStatus(MedicationPlan.Status.MISSED.getCode());
        when(planService.list(anyPlanQuery())).thenReturn(List.of(missed));
        when(drugBaseMapper.selectById(1L)).thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));
        when(elderReminderService.listByDate(eq(1L), any())).thenReturn(List.of(
                reminder(11L, "复诊", LocalDateTime.now(BUSINESS_ZONE).plusHours(2), ElderReminder.Status.PENDING)));

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        assertTrue(json.path("success").asBoolean());
        assertEquals(1, json.path("data").path("remainingCount").asInt(), "主答仍是日历");
        assertEquals(1, json.path("data").path("reminderCount").asInt(),
                "另一条线（今天要做的事）也要放进 data");
        String message = json.path("message").asText();
        assertTrue(message.contains("另外，您今天还有 1 条提醒"), "实际: " + message);
        assertTrue(message.contains("复诊"), "要念出是哪件事，实际: " + message);
    }

    @Test
    void queryMedicationPlan_两条线都没内容时不硬凑话() throws Exception {
        when(planService.list(anyPlanQuery())).thenReturn(List.of());
        when(elderReminderService.listByDate(eq(1L), any())).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        // 没有内容就只说主答那一句，不许留个「另外，您今天还有 0 条提醒」的空壳
        assertEquals("今天的用药日历上还没有要吃的药", json.path("message").asText());
    }

    @Test
    void queryMedicationPlan_今天的药都吃完了() throws Exception {
        MedicationPlan taken = plan(21L, 1L, "morning");
        taken.setStatus(MedicationPlan.Status.TAKEN.getCode());
        when(planService.list(anyPlanQuery())).thenReturn(List.of(taken));
        when(drugBaseMapper.selectById(1L)).thenReturn(drug("感冒灵颗粒", "999感冒灵", "三九感冒灵"));

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        assertTrue(json.path("success").asBoolean());
        assertEquals(0, json.path("data").path("remainingCount").asInt());
        assertTrue(json.path("message").asText().contains("都吃完了"),
                "实际: " + json.path("message").asText());
    }

    @Test
    void queryMedicationPlan_日历上还没有药_要与都吃完分开说() throws Exception {
        when(planService.list(anyPlanQuery())).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        assertTrue(json.path("success").asBoolean());
        assertEquals(0, json.path("data").path("remainingCount").asInt());
        assertEquals(0, json.path("data").path("takenCount").asInt());
        // 「还没排过计划」和「今天都吃完了」是两件事，不能混成一句——前者老人会追问「那我该吃啥」
        assertTrue(json.path("message").asText().contains("还没有要吃的药"),
                "实际: " + json.path("message").asText());
    }

    @Test
    void queryMedicationPlan_跳过与取消的既不算吃了也不算没吃() throws Exception {
        MedicationPlan skipped = plan(21L, 1L, "morning");
        skipped.setStatus(MedicationPlan.Status.SKIPPED.getCode());
        MedicationPlan cancelled = plan(22L, 1L, "evening");
        cancelled.setStatus(MedicationPlan.Status.CANCELLED.getCode());
        when(planService.list(anyPlanQuery())).thenReturn(List.of(skipped, cancelled));

        JsonNode json = read(toolService.execute(1L, "query_medication_plan", "{}"));

        assertTrue(json.path("success").asBoolean());
        // 主动不做的一顿再念一遍，等于提醒他去做一件他已经决定不做的事
        assertEquals(0, json.path("data").path("remainingCount").asInt());
        assertEquals(0, json.path("data").path("takenCount").asInt());
        assertEquals(0, json.path("data").path("remaining").size());
        assertEquals(0, json.path("data").path("taken").size());
    }

    // ── cancel_reminder ─────────────────────────────────────────────────────

    @Test
    void cancelReminder_给了id直接取消() throws Exception {
        when(elderReminderService.cancel(1L, 77L)).thenReturn(true);

        JsonNode json = read(toolService.execute(1L, "cancel_reminder", "{\"reminderId\":77}"));

        assertTrue(json.path("success").asBoolean());
        verify(elderReminderService).cancel(1L, 77L);
    }

    @Test
    void cancelReminder_按内容命中多条_不替老人选择() throws Exception {
        when(elderReminderService.listUpcoming(eq(1L), any(), anyInt())).thenReturn(List.of(
                reminder(21L, "吃降压药", LocalDateTime.now(BUSINESS_ZONE).plusHours(1), ElderReminder.Status.PENDING),
                reminder(22L, "吃降压药（晚上）", LocalDateTime.now(BUSINESS_ZONE).plusHours(8), ElderReminder.Status.PENDING)));

        JsonNode json = read(toolService.execute(1L, "cancel_reminder", "{\"content\":\"降压药\"}"));

        assertFalse(json.path("success").asBoolean());
        // ⚠️ 这句断言 2026-09-22 改过：原话是「还有好几条用药提醒没处理，请老人说清…」，
        // 那是**系统内部话术漏到界面**（对着老人说「请老人」），而且没告诉他是哪几条。
        // 现在念的是「跟「降压药」有关的提醒有好几条，您说的是取消哪一条？」——判据是「他能接话」
        String message = json.path("message").asText();
        assertTrue(message.contains("取消哪一条"),
                "命中多条必须问成一句他能接的话，实际: " + message);
        assertFalse(message.contains("请老人"),
                "面向老人的话术不许出现第三人称，实际: " + message);
        assertEquals(2, json.path("data").path("candidates").size());
        verify(elderReminderService, never()).cancel(anyLong(), anyLong());
    }

    @Test
    void cancelReminder_按内容唯一命中_执行取消() throws Exception {
        when(elderReminderService.listUpcoming(eq(1L), any(), anyInt())).thenReturn(List.of(
                reminder(21L, "去社区医院复诊", LocalDateTime.now(BUSINESS_ZONE).plusHours(3), ElderReminder.Status.PENDING)));
        when(elderReminderService.cancel(1L, 21L)).thenReturn(true);

        JsonNode json = read(toolService.execute(1L, "cancel_reminder", "{\"content\":\"复诊\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(elderReminderService).cancel(1L, 21L);
    }

    @Test
    void cancelReminder_既没id也没内容_不查库() throws Exception {
        JsonNode json = read(toolService.execute(1L, "cancel_reminder", "{}"));

        assertFalse(json.path("success").asBoolean());
        // 同上：不许说「请老人」，要问成一句他能接的话
        assertTrue(json.path("message").asText().contains("取消哪一条"),
                "实际: " + json.path("message").asText());
    }

    // ── mark_dose_taken ─────────────────────────────────────────────────────

    // ⚠️ 2026-09-24 少爷重定了销账口径，这一组是**整组重写**的（原来的用例测的正是要废掉的老行为）。
    //
    // 老口径：候选 = "这个药今天还剩哪几顿"（问数据库）—— 于是老人明明在回应屏幕上那条提醒，
    // 系统却可能挑到另一顿去销（同一种药一天两顿就是两行），而销错的那顿从此在他眼里"已经吃了"。
    // 新口径：候选 = "屏幕上那个窗里摆着的、此刻还能销的那几行"（问屏幕），
    // 由编排器按屏幕上下文定死后写进 planIds / reminderIds，工具这边只认这两个键，
    // 锁不到就一个字都不动。所以「说了药名就能销」「多条就列候选回去」这类用例没有对应物了 ——
    // 那一层判断搬到了编排器那一侧（见 VoiceCommandServiceTest）与「哪一条还是全部」那个草稿。

    @Test
    void markDoseTaken_没锁定任何一条_一个字都不动() throws Exception {
        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        // 必须有明确否定：不能让他以为记上了（那比明说没记更糟）
        assertTrue(json.path("message").asText().contains("没记上"),
                "实际: " + json.path("message").asText());
        verify(planService, never()).executeMedicationAction(anyLong(), anyLong(), anyString());
        verify(elderReminderService, never()).markDone(anyLong(), anyLong());
    }

    @Test
    void markDoseTaken_锁定了屏幕上这一条_就销这一条() throws Exception {
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "morning"));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"planIds\":[5]}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        // 「已服用」在 PlanService 里对应 confirm 动作（支持的是 confirm/skip/undo 三种）
        verify(planService).executeMedicationAction(5L, 1L, "confirm");
        assertTrue(json.path("message").asText().contains("氨氯地平"),
                "回复里要出现药名，实际: " + json.path("message").asText());
    }

    @Test
    void markDoseTaken_答了全都吃了_锁定的几条一起销() throws Exception {
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "morning"));
        when(planService.getById(6L)).thenReturn(plan(6L, 4L, "evening"));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));
        when(drugBaseMapper.selectById(4L)).thenReturn(drug("阿司匹林肠溶片", null, null));

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"planIds\":[5,6]}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(planService).executeMedicationAction(5L, 1L, "confirm");
        verify(planService).executeMedicationAction(6L, 1L, "confirm");
        assertEquals(2, json.path("data").path("doses").size());
    }

    @Test
    void markDoseTaken_锁定的那条已经被办掉了_跳过不放话() throws Exception {
        // 从"锁定住这一条"到"真的落库"之间隔着老人点头那几秒，这期间它可能已经被点了按钮。
        // 那就不能再销一次，也不能把一条已办完的顿说成"吃过了"
        MedicationPlan done = plan(5L, 3L, "morning");
        done.setStatus(MedicationPlan.Status.COMPLETED.getCode());
        when(planService.getById(5L)).thenReturn(done);

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"planIds\":[5]}"));

        assertFalse(json.path("success").asBoolean());
        verify(planService, never()).executeMedicationAction(anyLong(), anyLong(), anyString());
    }

    @Test
    void markDoseTaken_别人那一条的id传来也不认() throws Exception {
        MedicationPlan other = plan(5L, 3L, "morning");
        other.setUserId(2L);
        when(planService.getById(5L)).thenReturn(other);

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"planIds\":[5]}"));

        assertFalse(json.path("success").asBoolean());
        verify(planService, never()).executeMedicationAction(anyLong(), anyLong(), anyString());
    }

    @Test
    void markDoseTaken_锁定的是一条吃药提醒_销掉它并复述() throws Exception {
        // 语音建的提醒落在 elder_reminder 表、不在 medication_plan 里：
        // 只销计划的话，老人说「我吃过了」之后那条提醒永远 pending，15 分钟后还会被催
        when(elderReminderService.findById(1L, 9L))
                .thenReturn(reminder(9L, "吃降压药", LocalDateTime.now(BUSINESS_ZONE),
                        ElderReminder.Status.PENDING));
        when(elderReminderService.markDone(1L, 9L)).thenReturn(true);

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"reminderIds\":[9]}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(elderReminderService).markDone(1L, 9L);
        assertTrue(json.path("message").asText().contains("吃降压药"),
                "要复述是哪条提醒完成了，实际: " + json.path("message").asText());
    }

    @Test
    void markDoseTaken_提醒销不动_如实说没记上() throws Exception {
        when(elderReminderService.findById(1L, 9L))
                .thenReturn(reminder(9L, "吃降压药", LocalDateTime.now(BUSINESS_ZONE),
                        ElderReminder.Status.PENDING));
        when(elderReminderService.markDone(1L, 9L)).thenReturn(false);

        JsonNode json = read(toolService.execute(1L, "mark_dose_taken", "{\"reminderIds\":[9]}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
    }

    // ── recordableDoseRows：屏幕上那几行里，此刻还让他自己销的是哪几条（2026-09-24）──
    //
    // 这是销账唯一的候选来源，取代了从前那个「这药今天还剩哪几顿」。
    // 判据方向都是「宁可不给」，四条：属于他本人、是今天那一行、还没被办掉、落在 [T-10, T+15) 里。
    // 另外「喝水」这类不是吃药的事永远不进候选。
    //
    // ⚠️ now 是**传进去**的（不是里面取系统钟）：判据本身就是"还在这顿的窗口里"，
    // 自己取钟的话这一层只能测出"当前钟点恰好成立"的结果，换个钟点就红
    //（这个项目已经吃过一次同样的亏，见 MEMORY-notes §三十五）。

    /** 某个时段"一定落在可记窗口里"的那一刻（钟点前 1 分钟） */
    private static LocalDateTime inWindow(String slot) {
        return LocalDate.now(BUSINESS_ZONE).atTime(
                DoseTimeline.slotTime(slot).minusMinutes(1));
    }

    @Test
    void 屏幕候选_窗里一条可销_给出这一条() {
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "morning"));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("plan", "08:00 苯磺酸氨氯地平片", List.of("苯磺酸氨氯地平片"), "due_now", 5L)),
                inWindow("morning"));

        assertEquals(1, rows.size(), "屏幕上这一条此刻能销，就该进候选");
        assertEquals(5L, ((Number) rows.get(0).get("planId")).longValue());
        assertEquals("morning", rows.get(0).get("timeSlot"));
        assertEquals("苯磺酸氨氯地平片（上午）", rows.get(0).get("label"),
                "label 是念给老人听的那一句，要带时段");
    }

    @Test
    void 屏幕候选_已经过了这顿_不进候选() {
        // T+15 之后这一顿归家属确认补服：老人自己再记就等于把"晚了几小时"写成"按时吃了"
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "morning"));

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("plan", "08:00 苯磺酸氨氯地平片", List.of("苯磺酸氨氯地平片"), "notify_family", 5L)),
                LocalDate.now(BUSINESS_ZONE).atTime(8, 20));

        assertTrue(rows.isEmpty(), "过了这顿不许老人自己销，实际: " + rows);
    }

    @Test
    void 屏幕候选_还没到提前量_不进候选() {
        // T-10 之前：老人早上说一句"晚上的降压药我吃了"会被记上，晚上那条提醒从此再也不响
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "morning"));

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("plan", "08:00 苯磺酸氨氯地平片", List.of("苯磺酸氨氯地平片"), "none", 5L)),
                LocalDate.now(BUSINESS_ZONE).atTime(7, 30));

        assertTrue(rows.isEmpty(), "还不到时候不许记，实际: " + rows);
    }

    @Test
    void 屏幕候选_已经办完的那一条_不进候选() {
        MedicationPlan done = plan(5L, 3L, "morning");
        done.setStatus(MedicationPlan.Status.COMPLETED.getCode());
        when(planService.getById(5L)).thenReturn(done);

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("plan", "08:00 苯磺酸氨氯地平片", List.of("苯磺酸氨氯地平片"), "due_now", 5L)),
                inWindow("morning"));

        assertTrue(rows.isEmpty(), "已经记过的顿不该再被销一次，实际: " + rows);
    }

    @Test
    void 屏幕候选_昨天那一顿摆在窗里_不进候选() {
        // 到点窗的回看窗口是 24 小时，窗里可能摆着昨天深夜那一顿。它当然早过了这顿，
        // 可单靠时刻判据会误伤：昨天 21:00 对着"今天 21:00"看，仍落在窗口里
        MedicationPlan yesterday = plan(5L, 3L, "before_bed");
        yesterday.setPlanDate(LocalDate.now(BUSINESS_ZONE).minusDays(1));
        when(planService.getById(5L)).thenReturn(yesterday);

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("plan", "21:00 苯磺酸氨氯地平片", List.of("苯磺酸氨氯地平片"), "due_now", 5L)),
                inWindow("before_bed"));

        assertTrue(rows.isEmpty(), "昨天那顿不该被当成今天能记的，实际: " + rows);
    }

    @Test
    void 屏幕候选_喝水这种提醒_永远不进候选() {
        // 老人说「我吃了」销不掉「喝水」：那不是同一件事，销掉之后他再也收不到那一声
        LocalDateTime at = LocalDate.now(BUSINESS_ZONE).atTime(16, 0);
        when(elderReminderService.findById(1L, 9L))
                .thenReturn(reminder(9L, "喝水", at, ElderReminder.Status.PENDING));

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("reminder", "16:00 喝水", List.of(), "due_now", 9L)), at);

        assertTrue(rows.isEmpty(), "「喝水」不是吃药的事，实际: " + rows);
    }

    @Test
    void 屏幕候选_窗里一条吃药提醒_进候选() {
        // 时刻用 remindAt 本身当 now：一定落在 [T-10, T+15) 里，所以这条不随钟点变红
        LocalDateTime at = LocalDate.now(BUSINESS_ZONE).atTime(18, 0);
        when(elderReminderService.findById(1L, 9L))
                .thenReturn(reminder(9L, "吃降压药", at, ElderReminder.Status.PENDING));

        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("reminder", "18:00 吃降压药", List.of(), "due_now", 9L)), at);

        assertEquals(1, rows.size());
        assertEquals(9L, ((Number) rows.get(0).get("reminderId")).longValue());
        assertEquals("吃降压药", rows.get(0).get("label"));
    }

    @Test
    void 屏幕候选_过期告警行没有唯一的那一条_不进候选() {
        // 过期行可能一行并了好几盒药，没有唯一对应的那一行；
        // 而且"我吃了"跟"这盒过期了"本来也不是同一件事
        List<Map<String, Object>> rows = toolService.recordableDoseRows(1L,
                screenOf(row("alert", "阿司匹林片 已经过期", List.of("阿司匹林片"), "none", null)),
                LocalDateTime.now(BUSINESS_ZONE));

        assertTrue(rows.isEmpty());
        verifyNoInteractions(planService);
    }

    @Test
    void 屏幕候选_屏幕上没有窗_一个候选都没有() {
        assertTrue(toolService.recordableDoseRows(1L, ScreenContext.EMPTY,
                LocalDateTime.now(BUSINESS_ZONE)).isEmpty());
        assertTrue(toolService.recordableDoseRows(1L, null,
                LocalDateTime.now(BUSINESS_ZONE)).isEmpty());
        assertTrue(toolService.recordableDoseRows(1L,
                ScreenContext.from(Map.of("tab", "home")),
                LocalDateTime.now(BUSINESS_ZONE)).isEmpty(),
                "只带了 tab、没有 items = 没有到点窗，一个候选都不该有");
    }

    // ── 「我忘了吃」该回他哪一句（S4，2026-09-25）────────────────────────────
    //
    // 三句里回哪一句，取决于「他指的那一顿现在处在时间线的哪一档」——
    // 「我忘了吃」这几个字本身不含任何时间信息，所以这一句算在服务端，模型不参与
    // （模型手里没有 T，让它挑就是让它编）。

    @Test
    void 忘了吃_屏幕上有到点窗_就用那一行的档位() {
        LocalDateTime now = LocalDateTime.of(2026, 9, 25, 18, 5);
        Map<String, Object> args = Map.of("drugName", "降压药");

        assertEquals("当前依然是可服药时间",
                toolService.doseWindowReply(1L, args,
                        screenOf(row("plan", "降压药 晚上", List.of("降压药"), "due_now", 7L)), now)
                        .orElseThrow());
        assertEquals("已经过了应该服药的时间，请联系家属",
                toolService.doseWindowReply(1L, args,
                        screenOf(row("plan", "降压药 晚上", List.of("降压药"), "notify_family", 7L)), now)
                        .orElseThrow());
        assertEquals("还未到这个药品的服药时间",
                toolService.doseWindowReply(1L, args,
                        screenOf(row("plan", "降压药 睡前", List.of("降压药"), "none", 8L)), now)
                        .orElseThrow());
    }

    @Test
    void 忘了吃_上一版前端没带档位_就不拿那一行当依据() {
        // 不带 stage ⇒ 这一行给不出档位。此时若把它当成 none 回「还未到服药时间」，
        // 而它其实已经过了这顿，方向就正好说反 —— 所以宁可回不出话（返回空），
        // 让编排层退回模型层去问一句「您说的是哪一盒药」
        LocalDateTime now = LocalDateTime.of(2026, 9, 25, 18, 5);
        assertTrue(toolService.doseWindowReply(1L, Map.of(),
                screenOf(row("plan", "降压药 晚上", List.of("降压药"), "", 7L)), now).isEmpty());
    }

    @Test
    void 忘了吃_屏幕上没窗_按他说的药名去找今天那一顿() {
        LocalDateTime now = LocalDate.now(BUSINESS_ZONE).atTime(18, 20);
        // 今天这盒药只有早上那一顿（08:00）：此刻早过了 T+15
        when(planService.list(anyPlanQuery())).thenReturn(List.of(plan(21L, 3L, "morning")));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        assertEquals("已经过了应该服药的时间，请联系家属",
                toolService.doseWindowReply(1L, Map.of("drugName", "苯磺酸氨氯地平片"),
                        ScreenContext.EMPTY, now).orElseThrow());
    }

    @Test
    void 忘了吃_他说了早上那顿_就只按早上那一顿算() {
        LocalDateTime now = LocalDate.now(BUSINESS_ZONE).atTime(18, 5);
        // 这盒药今天两顿：早上（早过了）与晚上（18:00，此刻正到点）。
        // 他说的是「早上那顿没吃」，就不该拿晚上那一顿当成他的意思。
        when(planService.list(anyPlanQuery())).thenReturn(List.of(
                plan(21L, 3L, "morning"), plan(22L, 3L, "evening")));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        assertEquals("已经过了应该服药的时间，请联系家属",
                toolService.doseWindowReply(1L,
                                Map.of("drugName", "苯磺酸氨氯地平片", "timeSlot", "morning"),
                                ScreenContext.EMPTY, now)
                        .orElseThrow());
    }

    @Test
    void 忘了吃_药名和时段都没说_屏幕上也没窗_不猜() {
        // 没有窗、又不知道是哪一盒药 —— 任何一句都是在替他编。
        // 返回空，由编排层退回模型层（那里至少还能问一句「您说的是哪一盒药」）。
        assertTrue(toolService.doseWindowReply(1L, Map.of(), ScreenContext.EMPTY,
                LocalDateTime.now(BUSINESS_ZONE)).isEmpty());
        verifyNoInteractions(planService);
    }

    @Test
    void 忘了吃_两条线都算_用药提醒那条也要捞() {
        LocalDateTime now = LocalDate.now(BUSINESS_ZONE).atTime(18, 20);
        // 医生开的混搭药进不了药箱、只能走提醒那条线 —— 只认用药日历会漏掉它
        when(planService.list(anyPlanQuery())).thenReturn(List.of());
        when(elderReminderService.listByDate(eq(1L), any())).thenReturn(List.of(
                reminder(9L, "吃降压药", LocalDate.now(BUSINESS_ZONE).atTime(18, 0),
                        ElderReminder.Status.PENDING)));

        assertEquals("已经过了应该服药的时间，请联系家属",
                toolService.doseWindowReply(1L, Map.of("drugName", "降压药"),
                        ScreenContext.EMPTY, now).orElseThrow());
    }

    /** 屏幕上传上来的一行：kind + 记录 id（refId）+ 档位 */
    private static Map<String, Object> row(String kind, String label, List<String> drugNames,
                                           String stage, Long refId) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("kind", kind);
        row.put("label", label);
        row.put("drugNames", drugNames);
        row.put("stage", stage);
        row.put("refId", refId);
        return row;
    }

    @SafeVarargs
    private static ScreenContext screenOf(Map<String, Object>... rows) {
        return ScreenContext.from(Map.of("tab", "calendar", "items", List.of(rows)));
    }

    // ── 销账确认前：把「要销的是哪几条」的名字补上，好让确认句念得出来（2026-09-24）──
    //
    // 销账的候选来自屏幕上那几行（见 「recordableDoseRows」），编排器在确认之前把它钉成
    // planIds / reminderIds。那串 id 是给机器认的，念给老人核对的得是「氨氯地平（早上）」这种名字。
    // 查不动时一个字都不补 —— 少念一个名字，好过念错一个（确认句还有“记下已经吃过了”那半句兜着）。

    @Test
    void 销账确认前_把锁定的用药行反查成名字_确认句才念得出() {
        when(planService.getById(5L)).thenReturn(plan(5L, 3L, "evening"));
        when(drugBaseMapper.selectById(3L)).thenReturn(drug("苯磺酸氨氯地平片", null, null));

        Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("planIds", List.of(5));
        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "mark_dose_taken", args);

        assertEquals(List.of("苯磺酸氨氯地平片（晚上）"),
                enriched.get(WriteActionPolicy.SPOKEN_DOSES),
                "确认句要念成「您是让我记下「苯磺酸氨氯地平片（晚上）」已经吃过了吗」");
        assertFalse(args.containsKey(WriteActionPolicy.SPOKEN_DOSES), "补参不能动传进来的那份（只读）");
        verify(planService, never()).executeMedicationAction(anyLong(), anyLong(), anyString());
    }

    @Test
    void 销账确认前_锁定的是一条吃药提醒_拿提醒内容当名字() {
        when(elderReminderService.findById(1L, 9L)).thenReturn(
                reminder(9L, "吃降压药", LocalDateTime.now(BUSINESS_ZONE), ElderReminder.Status.PENDING));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "mark_dose_taken",
                Map.of("reminderIds", List.of(9)));

        assertEquals(List.of("吃降压药"), enriched.get(WriteActionPolicy.SPOKEN_DOSES));
    }

    @Test
    void 销账确认前_锁定的一条都查不到_一个字都不补() {
        // planIds 指的那条查不到（或被别人那一条的 id 顶了）→ 不补名字，让话术退回笼统那半句
        when(planService.getById(5L)).thenReturn(null);

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "mark_dose_taken",
                Map.of("planIds", List.of(5)));

        assertFalse(enriched.containsKey(WriteActionPolicy.SPOKEN_DOSES));
    }

    @Test
    void 销账确认前_查库炸了也不把这件事卡死在确认之前() {
        when(planService.getById(5L)).thenThrow(new RuntimeException("库挂了"));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "mark_dose_taken",
                Map.of("planIds", List.of(5)));

        assertFalse(enriched.containsKey(WriteActionPolicy.SPOKEN_DOSES), "补不上名字不影响往下走");
    }

    // ── add_medicine_box（跨表写：药箱 + 用药日历）──────────────────────────
    //
    // 这组测试守的是两条容易被忽略的约束：
    //   1. **说了怎么吃就必须连日历一起排**。只往药箱里写一条记录、不排时段，
    //      提醒根本不会响，而老人以为已经加好了 ——「加成功了」是假的；
    //   2. **没说怎么吃就绝不排**。用法是用药日历的事，替老人编一个默认时段，
    //      等于替他决定什么时候吃什么药；但要**明说「没排提醒」**，
    //      否则他会一直等一条永远不会响的提醒。
    // 没有 drug_id 时也不能排（进不了日历的计划行永远显示不出来，那是在假装排上了）。

    @Test
    void 加药箱_字段齐了就一次把药箱和日历都写掉() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":18,\"totalQuantityUnit\":\"袋\","
                        + "\"dosage\":\"1袋\",\"frequency\":\"每日两次\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), slots.capture());

        assertEquals(1L, request.getValue().getDrugId(),
                "库里有这药就必须带上 drug_id，否则它进不了用药日历");
        assertEquals("感冒灵颗粒", request.getValue().getDrugName(),
                "写进药箱的应当是库里的通用名：老人说的「999感冒灵」只是它的商品名");
        assertEquals("1袋", request.getValue().getDosage());
        assertEquals("每日两次", request.getValue().getFrequency());
        assertEquals(0, new BigDecimal("18").compareTo(request.getValue().getTotalQuantity()),
                "老人说的散装量（18 袋）就是药箱里的总量，不必换算");
        assertEquals(List.of("morning", "evening"), slots.getValue(),
                "说了怎么吃就一定要连日历一起排；只写药箱不排时段，提醒不会响，而老人以为加好了");
    }

    @Test
    void 加药箱_缺了总量_照记进药箱_总量留空() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "add_medicine_box", "{\"drugName\":\"999感冒灵\"}"));

        // 数不出来也要记进药箱：药进不了药箱，连过期提醒都没有。
        // 缺的那栏就空着——缺药预警本来就会因为数量未知而自觉不报（见 calculateShortageWarning）
        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(anyLong(), request.capture(), any());
        assertNull(request.getValue().getTotalQuantity(), "问不出来就留空，绝不能自己估一个数");
    }

    @Test
    void 加药箱_只说了总量没说怎么吃_入箱不排日历并说明没排() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":18,\"totalQuantityUnit\":\"袋\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), slots.capture());

        assertNull(request.getValue().getDosage(), "老人没说用量，不能顺手编一个");
        assertNull(request.getValue().getFrequency(), "老人没说频率，不能顺手编一个");
        assertTrue(slots.getValue().isEmpty(),
                "没说怎么吃就不排时段：替他编一个默认时段等于替他决定什么时候吃药");
        assertTrue(json.path("message").asText().contains("没给您排提醒"),
                "「没排提醒」必须说出口，否则他会一直等一条永远不会响的提醒。实际: "
                        + json.path("message").asText());
    }

    @Test
    void 加药箱_按盒说的_照药品库规格换算成散装量() throws Exception {
        // 老人买的是「两盒」，药箱里的总量得是散装量（18 袋）——
        // 「还能吃几天」是用它除以日历上「一次吃多少」算出来的，尺子必须同一把
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenReturn(specDrug(1L, "感冒灵颗粒", "10g*9袋"));

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":2,\"totalQuantityUnit\":\"盒\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());

        assertEquals(0, new BigDecimal("18").compareTo(request.getValue().getTotalQuantity()),
                "「两盒 × 一盒 9 袋」= 18 袋；这里算错，缺药预警就会提前或滞后");
        assertTrue(json.path("message").asText().contains("18袋"),
                "念给老人的数要是散装量，与药箱里存的那个数一致。实际: "
                        + json.path("message").asText());
    }

    @Test
    void 加药箱_按盒说的但查不到一盒装量_总量留空不写假数() throws Exception {
        // 把「2 盒」的 2 直接当总量存，用「一次 5 毫升」的用量一除，
        // 算出「还剩 0.2 天」，老人当天就会收到一条「药快没了」的假警报 ——
        // 比没有预警糟得多。所以这时总量留空（缺药预警自动跳过），只把他的原话记进备注。
        when(drugService.searchDrugs("某某糖浆"))
                .thenReturn(List.of(searchResult(9L, "某某糖浆", null)));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());
        // 药品库查不到这条药的规格：mock 默认就返回 null，不必再 stub 一次

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"某某糖浆\",\"totalQuantity\":2,\"totalQuantityUnit\":\"盒\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());

        assertNull(request.getValue().getTotalQuantity(),
                "换算不出来就留空：写一个量纲不对的数会让缺药预警变成假警报");
        assertTrue(request.getValue().getNote().contains("两盒") || request.getValue().getNote().contains("2盒"),
                "老人说的话不能丢，记进备注里。实际: " + request.getValue().getNote());
        // 这条原来钉的是「回话里不许出现『一共』两个字」，用来挡住"念一个不可靠的数"。
        // 2026-09-21 起回话里**必须**提一句「一共多少先空着」——一个字不说的话，
        // 老人听到的是完整的「记到药箱里了」，会以为数量也记上了（少爷实测的自相矛盾）。
        // 所以判据改成两半：不许念数，但必须说清没记上。
        String reply = json.path("message").asText();
        assertFalse(reply.matches(".*一共\\s*[0-9].*"),
                "总量算不出来就不许念一个数。实际: " + reply);
        assertTrue(reply.contains("一共多少先空着"),
                "要当面说清总数没记上，不能只字不提。实际: " + reply);
        assertTrue(reply.contains("2盒"),
                "要念回他自己报的那个数（说的是两盒就念 2 盒，不能写成别的数）。实际: " + reply);
    }

    @Test
    void 加药箱_药品库里查不到_记下名字但明说今天排不了提醒() throws Exception {
        when(drugService.searchDrugs("某某新药")).thenReturn(List.of());
        when(drugService.getDrugDetailByName("某某新药")).thenReturn(null);
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"某某新药\",\"totalQuantity\":20,\"dosage\":\"1片\",\"frequency\":\"每日一次\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), slots.capture());

        assertNull(request.getValue().getDrugId());
        assertEquals("某某新药", request.getValue().getDrugName());
        assertTrue(slots.getValue().isEmpty(),
                "没有 drug_id 的药进不了日历，进不了日历就没有提醒 —— 这时宁可不排，"
                        + "也不能插一条永远不显示的记录假装排上了");
        assertTrue(json.path("message").asText().contains("没查到"),
                "排不了提醒必须明说，实际: " + json.path("message").asText());
    }

    @Test
    void 加药箱_老人说了多少就写多少_有效期不编默认值() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":18,\"dosage\":\"1袋\",\"frequency\":\"每日两次\"}"));

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());

        assertNull(request.getValue().getExpiryDate(),
                "老人没说有效期，留空 = 不知道；编一个「一年后过期」会让临期预警对该响的药永远不响");
        assertEquals(0, new BigDecimal("18").compareTo(request.getValue().getTotalQuantity()),
                "总量取老人说的那个数，既不多也不少——它服务缺药预警，改一个数就是改预警行为");
    }

    @Test
    void 加药箱_说了吃几天_结束日期按天数算() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":21,\"dosage\":\"1袋\",\"frequency\":\"每日两次\",\"durationDays\":7}"));

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        assertEquals(today.toString(), request.getValue().getStartDate(), "从今天开始吃");
        assertEquals(today.plusDays(6).toString(), request.getValue().getEndDate(),
                "「吃 7 天」是今天到第 7 天，所以 plusDays(6)；写成 plusDays(7) 会让老人多吃一天");
    }

    @Test
    void 加药箱_药箱里已经有这盒_不重复加() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵")));
        MedicineBoxResponse existing = new MedicineBoxResponse();
        existing.setBoxItemId(7L);
        existing.setDrugId(1L);
        existing.setDrugName("感冒灵颗粒");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(existing));

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":18,\"dosage\":\"1袋\",\"frequency\":\"每日两次\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("已经有"),
                "药箱里已经有就直说，并引导改用「改成怎么吃」，实际: " + json.path("message").asText());
        verify(medicineBoxService, never()).addMedicineWithPlan(anyLong(), any(), any());
    }

    @Test
    void 加药箱_库里的结果与老人说的不是一个药_绝不偷换药() throws Exception {
        // 老人说「阿莫西林」，搜索结果里先出来的是「头孢克肟分散片」——
        // 两者谁都不包含谁，那是两种药。宁可不用这个名字、排不上提醒，
        // 也绝不替他换成另一种药（与 mark_dose_taken 配对的判据同一套，不另立标准）
        when(drugService.searchDrugs("阿莫西林"))
                .thenReturn(List.of(searchResult(16L, "头孢克肟分散片", "世福素")));
        when(drugService.getDrugDetailByName("阿莫西林")).thenReturn(detail(16L, "头孢克肟分散片"));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"阿莫西林\",\"totalQuantity\":24,\"dosage\":\"1粒\",\"frequency\":\"每日三次\"}"));

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());

        assertNull(request.getValue().getDrugId(), "对不上就是没有 drug_id，绝不能套用别的药的 id");
        assertEquals("阿莫西林", request.getValue().getDrugName(), "名字也得是老人自己说的那个");
    }

    /**
     * 复现：老人只说「布洛芬」，库里缓释胶囊和儿童混悬液都「像」。
     * <p>
     * 搜索结果按创建时间<b>倒序</b>，所以「取第一条」实际等于<b>看谁新就用谁</b>——
     * 落到混悬液就是按错的剂型吃药。这里的选择是：多问一句（他再说两个字）
     * 换取不打错剂型，一条都不写。
     */
    @Test
    void 加药箱_库里好几件都像_一条都不写先问清() throws Exception {
        when(drugService.searchDrugs("布洛芬"))
                .thenReturn(List.of(searchResult(21L, "布洛芬混悬液", "美林"),
                        searchResult(20L, "布洛芬缓释胶囊", "芬必得")));

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"布洛芬\",\"totalQuantity\":20,\"dosage\":\"1粒\",\"frequency\":\"每日两次\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertEquals(2, json.path("data").path("candidates").size(),
                "认不准就把候选列回去让老人说清（与 update_medicine_box 的 matchBoxItems 同一条原则）");
        verify(medicineBoxService, never()).addMedicineWithPlan(anyLong(), any(), anySlots());
    }

    /**
     * 库里同一件药可能有多行（通用名相同、商品名不同）。<b>按 drug_id 去重会出错</b>：
     * 反问出去就成了「您要的是感冒灵颗粒，还是感冒灵颗粒？」——老人根本没法答。
     * 所以去重得按<b>显示名</b>（显示名取通用名），两行归并成一个选项。
     */
    @Test
    void 加药箱_同一件药在库里有多行_不算歧义() throws Exception {
        when(drugService.searchDrugs("999感冒灵"))
                .thenReturn(List.of(searchResult(1L, "感冒灵颗粒", "999感冒灵"),
                        searchResult(7L, "感冒灵颗粒", "三九感冒灵")));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "add_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"totalQuantity\":18,\"dosage\":\"1袋\",\"frequency\":\"每日三次\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<AddMedicineRequest> request = ArgumentCaptor.forClass(AddMedicineRequest.class);
        verify(medicineBoxService).addMedicineWithPlan(eq(1L), request.capture(), anySlots());
        assertEquals("感冒灵颗粒", request.getValue().getDrugName(),
                "显示名取通用名：药箱里念商品名会让人以为多了一盒新药");
    }

    // ── update_medicine_box（药名不可改；新用法从明天生效）──────────────────

    @Test
    void 改用法_只改用量_不重排日历() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"dosage\":\"2片\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<UpdateMedicineRequest> request = ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L), request.capture(), slots.capture());

        assertEquals("2片", request.getValue().getDosage());
        assertNull(request.getValue().getFrequency(), "老人没提频率，不能顺手改成别的");
        assertTrue(slots.getValue().isEmpty(), "只改用量时段照旧，不该去重排明天的日历");
    }

    @Test
    void 改用法_改了频率_明日按时段重排并告知() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日一次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"frequency\":\"每日三次\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L),
                ArgumentMatchers.<UpdateMedicineRequest>any(), slots.capture());

        assertEquals(List.of("morning", "noon", "evening"), slots.getValue(),
                "明天的时段是从最近几天的计划行复制出来的：频率变了不重排，老人会觉得「改了也没用」");
        assertTrue(json.path("message").asText().contains("从明天起"),
                "今天的行他已经看过、甚至吃过了，必须说清新的从明天生效，实际: "
                        + json.path("message").asText());
    }

    /**
     * 改吃法要同时把「已经排好的每天提醒」挪到新时段（2026-09-21 少爷定：要）。
     * <p>
     * 用药日历（{@code medication_plan}）与提醒（{@code elder_reminder}）是两条时间线：
     * 改频率只会重排日历，而那条提醒是老人当初让 AI 单独排的。
     * 不一起挪，他说完「改成睡前吃」，第二天照样在早上被叫去吃药 —— 等于没改成功。
     */
    @Test
    void 改用法_改了频率_已排的每天提醒也挪到新时段() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日一次")));
        when(elderReminderService.shiftDailyTimeForDrug(1L, "拜耳阿司匹林", LocalTime.of(21, 0)))
                .thenReturn(1);

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"frequency\":\"睡前服用\"}"));

        verify(elderReminderService).shiftDailyTimeForDrug(1L, "拜耳阿司匹林", LocalTime.of(21, 0));
        assertTrue(json.path("message").asText().contains("每天提醒"),
                "挪了就明说一句，否则老人不知道那条提醒也跟着变了，实际: "
                        + json.path("message").asText());
    }

    @Test
    void 改用法_只改用量_不动已排的提醒() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"dosage\":\"2片\"}"));

        verify(elderReminderService, never())
                .shiftDailyTimeForDrug(anyLong(), anyString(), ArgumentMatchers.<LocalTime>any());
    }

    @Test
    void 改用法_这盒药没有drug_id_不重排日历() throws Exception {
        MedicineBoxResponse noDrugId = boxItem(5L, "每日一次");
        noDrugId.setDrugId(null);
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(noDrugId));

        read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"frequency\":\"每日三次\"}"));

        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L),
                ArgumentMatchers.<UpdateMedicineRequest>any(), slots.capture());

        assertTrue(slots.getValue().isEmpty(),
                "这盒药从来没有 drug_id、也就从没进过日历，没有「明天」可排");
        verify(elderReminderService, never())
                .shiftDailyTimeForDrug(anyLong(), anyString(), ArgumentMatchers.<LocalTime>any());
    }

    @Test
    void 改用法_药名对不上任何一盒_不落库() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"阿莫西林\",\"frequency\":\"每日两次\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("没找到"),
                "找不到就如实说，实际: " + json.path("message").asText());
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
    }

    @Test
    void 改用法_好几盒名字相近_让老人说清是哪一盒() throws Exception {
        MedicineBoxResponse first = boxItem(5L, "每日两次");
        first.setDrugName("感冒灵颗粒");
        MedicineBoxResponse second = boxItem(6L, "每日三次");
        second.setDrugName("感冒灵胶囊");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(first, second));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"感冒灵\",\"frequency\":\"每日两次\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertEquals(2, json.path("data").path("candidates").size(),
                "认不准就一条都不动，把候选列回去让老人说清（与 mark_dose_taken 同一条原则）");
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
    }

    @Test
    void 改用法_没说改成什么样_不落库也不查药箱() throws Exception {
        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("改成什么样"),
                "要改成什么还没说，实际: " + json.path("message").asText());
        verify(medicineBoxService, never()).getMedicineBoxList(anyLong(), anyString());
    }

    // ── update_medicine_box 扩能力：有效期 / 总数量（2026-09-21 少爷选「甲」）────

    @Test
    void 改用法_改有效期_写进去且不重排日历() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"expiryDate\":\"2027-03-31\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<UpdateMedicineRequest> request = ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L), request.capture(), slots.capture());

        assertEquals("2027-03-31", request.getValue().getExpiryDate());
        assertTrue(slots.getValue().isEmpty(), "改有效期跟吃法无关，不该顺手去动明天的日历");
        assertTrue(json.path("message").asText().contains("有效期"),
                "回话要说清改了有效期，实际: " + json.path("message").asText());
    }

    @Test
    void 改用法_有效期格式解析不了_当成没说_不落库() throws Exception {
        // 刻意不 stub getMedicineBoxList：格式解析不了就是「没说」，
        // 在 nothingToUpdate 那一步就返回了，压根不该去查药箱（stub 了会报 UnnecessaryStubbing）
        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"expiryDate\":\"2027年3月\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("改成什么样"),
                "格式解析不了就当成没说、宁可不动它 —— 写进一个错日期会让老人提前扔掉还能吃的药，实际: "
                        + json.path("message").asText());
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
        verify(medicineBoxService, never()).getMedicineBoxList(anyLong(), anyString());
    }

    @Test
    void 改用法_改总数量_只动总量不动剩余() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"totalQuantity\":30}"));

        assertTrue(json.path("success").asBoolean(), json.toString());

        ArgumentCaptor<UpdateMedicineRequest> request = ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L), request.capture(),
                ArgumentMatchers.<List<String>>any());

        assertEquals(0, new BigDecimal("30").compareTo(request.getValue().getTotalQuantity()),
                "总数要写进去");
        assertNull(request.getValue().getRemainingQuantity(),
                "「一共买了多少」是历史，跟「还剩多少」是两件事，不能顺手改剩余（那是 adjust_quantity 的活）");
    }

    @Test
    void 改用法_总数量给0或负数_当成没说() throws Exception {
        // 同上：0/负数当成「没说」，判空那一步就返回了，不 stub 药箱查询
        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"totalQuantity\":0}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
    }

    // ── 改药认别名 / 总数带单位（2026-09-22 少爷点名修的两处）──────────────

    /**
     * 老人报的是药盒上印的商品名，药箱里显示的却是俗名 —— 要认得是同一盒。
     * <p>
     * 实测缺陷：药箱显示「三九感冒灵」，说「999感冒灵一次两袋」时模型把参数写成
     * 「999感冒灵」，两个串互不包含 ⇒ 他刚点完「好」就收到「药箱里没找到『999感冒灵』」。
     * 加药那条路认得这种说法（走药品库反查），两条路对同一件事的标准必须一致。
     */
    @Test
    void 改用法_说商品名也能认到那一盒() throws Exception {
        MedicineBoxResponse box = boxItem(5L, "每日两次");
        box.setDrugName("三九感冒灵");     // 屏幕上的名字（俗名优先）
        box.setCommonName("三九感冒灵");
        box.setGenericName("感冒灵颗粒");
        box.setTradeName("999感冒灵");     // 老人记得的是这个
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(box));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"999感冒灵\",\"dosage\":\"2袋\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L),
                ArgumentMatchers.<UpdateMedicineRequest>any(), ArgumentMatchers.<List<String>>any());
    }

    /** 别名只认「同一盒自己那几个名字」，不是"去药品库挑一个最像的"——跨药的相似名一律不认 */
    @Test
    void 改用法_别名也不许跨药乱认() throws Exception {
        MedicineBoxResponse box = boxItem(5L, "每日两次");
        box.setDrugName("三九感冒灵");
        box.setCommonName("三九感冒灵");
        box.setTradeName("999感冒灵");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(box));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"阿莫西林\",\"dosage\":\"2片\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
    }

    @Test
    void 改用法_总数带单位_回话念出单位() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"totalQuantity\":30,\"totalQuantityUnit\":\"片\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("一共 30片"),
                "少了单位老人会追问「30 什么」，实际: " + json.path("message").asText());
    }

    /** 按盒数说的，要照药品库的一盒装量换算成散装量再念（与加药那条路同一份换算） */
    @Test
    void 改用法_按盒数说的_照一盒装量换算成散装量再念() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));
        DrugBase spec = new DrugBase();
        spec.setSpecification("10g*9袋");
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any())).thenReturn(spec);

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"totalQuantity\":2,\"totalQuantityUnit\":\"盒\"}"));

        ArgumentCaptor<UpdateMedicineRequest> request = ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineWithPlan(eq(1L), eq(5L), request.capture(),
                ArgumentMatchers.<List<String>>any());
        assertEquals(0, new BigDecimal("18").compareTo(request.getValue().getTotalQuantity()),
                "2 盒 × 一盒 9 袋 = 18 袋：库里存的是散装量，存盒数会让缺药预警算错天数");
        assertTrue(json.path("message").asText().contains("一共 18袋"),
                "念的也得是换算后的散装量，实际: " + json.path("message").asText());
    }

    /** 一盒装多少查不到 ⇒ 一个数都不写，而且要当面说清（不能只回一句「改好了」） */
    @Test
    void 改用法_按盒数说但查不到一盒装量_不落库且当面说清() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        JsonNode json = read(toolService.execute(1L, "update_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\",\"totalQuantity\":2,\"totalQuantityUnit\":\"盒\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("一盒装多少"),
                "算不出来必须当面说，实际: " + json.path("message").asText());
        verify(medicineBoxService, never()).updateMedicineWithPlan(anyLong(), anyLong(), any(), any());
    }

    // ── 确认前只读补库：把"屏幕上那个名字"与他"嘴里那个名字"都补上（2026-09-22）──

    /** 一盒药两个名字，确认话术才念得全（屏幕上叫三九感冒灵，他记的是 999感冒灵） */
    private MedicineBoxResponse twoNamedBox() {
        MedicineBoxResponse box = boxItem(5L, "每日两次");
        box.setDrugName("三九感冒灵");
        box.setCommonName("三九感冒灵");
        box.setGenericName("感冒灵颗粒");
        box.setTradeName("999感冒灵");
        return box;
    }

    @Test
    void 确认前补库_改用法把屏幕名和他说的名都补上() {
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(twoNamedBox()));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "update_medicine_box",
                Map.of("drugName", "999感冒灵", "dosage", "2袋"));

        assertEquals(5L, enriched.get("boxItemId"), "确认时念的是哪一盒，点头后改的就得还是那一盒");
        assertEquals("三九感冒灵", enriched.get("boxDisplayName"), "屏幕上那个名字");
        assertEquals("999感冒灵", enriched.get("spokenDrugName"), "他嘴里那个名字");
    }

    @Test
    void 确认前补库_只说得出好几盒时不替他挑() {
        // 两盒同名：改用法认不准时工具自己会反问，这里绝不能先替他挑一盒
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次"), boxItem(6L, "每日两次")));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "update_medicine_box",
                Map.of("drugName", "拜耳阿司匹林", "dosage", "2片"));

        assertFalse(enriched.containsKey("boxItemId"), "认不准就别钉盒子，实际: " + enriched);
    }

    /** 改剩余量从前只比屏幕显示名 ⇒ 说商品名就"没找到"；判据收进 sameDrug 后两条路一致 */
    @Test
    void 确认前补库_改剩余量也认商品名() {
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(twoNamedBox()));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "adjust_medicine_quantity",
                Map.of("drugName", "999感冒灵", "mode", "deduct", "amount", 3));

        assertEquals(5L, enriched.get("boxItemId"), "认不出这一盒就念不出「还剩多少」");
        assertEquals("三九感冒灵", enriched.get("drugName"), "改剩余量仍以屏幕名打头");
        assertEquals("999感冒灵", enriched.get("spokenDrugName"));
    }

    /** 撤药类（吃完了/扔了/不吃了）同样要补，这几件改错了最难恢复 */
    @Test
    void 确认前补库_撤药类也补两个名字() {
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(twoNamedBox()));

        for (String tool : new String[]{"finish_medicine_box", "discard_expired_medicine", "stop_medicine"}) {
            Map<String, Object> enriched = toolService.enrichForConfirmation(1L, tool,
                    Map.of("drugName", "999感冒灵"));

            assertEquals(5L, enriched.get("boxItemId"), tool);
            assertEquals("三九感冒灵", enriched.get("boxDisplayName"), tool);
        }
    }

    /** 不在名单里的工具一个字都不补（加药只补「一共多少」那一项，这里连总数都没说） */
    @Test
    void 确认前补库_其它工具原样返回() {
        Map<String, Object> args = Map.of("drugName", "999感冒灵");

        assertEquals(args, toolService.enrichForConfirmation(1L, "add_medicine_box", args));
        verifyNoInteractions(medicineBoxService);
    }

    // ── 确认前补「一共多少」的单位（2026-09-22 少爷加）─────────────────────────
    //
    // 确认句从前只念裸数（「改成一共 30」），执行回话却带单位（「一共 30片」）：
    // 同一件事两处说法不一样，他会以为数被改过；而他说的可能是「两盒」，
    // 念成「一共 2」等于把一个对不上的数摆在他面前让他点头。

    @Test
    void 确认前补库_总数连单位一起补_好让确认句念得出量() {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "update_medicine_box",
                Map.of("drugName", "拜耳阿司匹林", "totalQuantity", 30, "totalQuantityUnit", "片"));

        assertEquals("30片", enriched.get(WriteActionPolicy.SPOKEN_TOTAL_KEY),
                "确认句要念「一共 30片」，光一个 30 他看不出是片还是盒");
        assertEquals(30, enriched.get("totalQuantity"),
                "原有参数一个字都不许改：这份参数要原样交给工具落库");
    }

    /** 按盒说的：照**屏幕上这盒药**的一盒装量换算（执行时用的就是它，念与写才不分叉） */
    @Test
    void 确认前补库_按盒数说的_照一盒装量换算成散装量再念() {
        MedicineBoxResponse box = boxItem(5L, "每日两次");
        box.setDrugName("三九感冒灵");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(box));
        DrugBase spec = new DrugBase();
        spec.setSpecification("10g*9袋");
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any())).thenReturn(spec);

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "update_medicine_box",
                Map.of("drugName", "三九感冒灵", "totalQuantity", 2, "totalQuantityUnit", "盒"));

        assertEquals("18袋", enriched.get(WriteActionPolicy.SPOKEN_TOTAL_KEY),
                "2 盒 × 一盒 9 袋：确认时念的必须与落库、与执行回话是同一个数");
    }

    /** 加药也要补：那时药箱里没有这一盒，但「一共多少」照样要念清（它本来就一定要问总数） */
    @Test
    void 确认前补库_加药也把总数补成带单位() {
        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "add_medicine_box",
                Map.of("drugName", "复方感冒灵颗粒", "totalQuantity", 30, "totalQuantityUnit", "片"));

        assertEquals("30片", enriched.get(WriteActionPolicy.SPOKEN_TOTAL_KEY));
        verifyNoInteractions(medicineBoxService);
    }

    /** 一盒装多少查不到 ⇒ 一个字都不补（话术退回裸数），绝不替他编一个单位 */
    @Test
    void 确认前补库_按盒说但查不到装量_不补单位() {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(5L, "每日两次")));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "update_medicine_box",
                Map.of("drugName", "拜耳阿司匹林", "totalQuantity", 2, "totalQuantityUnit", "盒"));

        assertFalse(enriched.containsKey(WriteActionPolicy.SPOKEN_TOTAL_KEY),
                "换不出散装量时不能念一个猜的数，实际: " + enriched);
    }

    // ── 改「还剩多少」（2026-09-20）───────────────────────────────────────────

    @Test
    void 掉了几片_走减掉_不是记成吃过() throws Exception {
        // 掉在地上没有吃，绝不能走记服药——那会进家属周报，等于给家属一条假记录
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")));
        when(medicineBoxService.adjustRemainingQuantity(eq(1L), eq(10L), any()))
                .thenReturn(new BigDecimal("17"));

        JsonNode json = read(toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"deduct\",\"amount\":3}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        ArgumentCaptor<MedicineQuantityAdjust> adjust =
                ArgumentCaptor.forClass(MedicineQuantityAdjust.class);
        verify(medicineBoxService).adjustRemainingQuantity(eq(1L), eq(10L), adjust.capture());
        assertTrue(adjust.getValue().isDeduct(), "掉了多少 → 减，实际: " + adjust.getValue().mode());
        assertEquals(0, adjust.getValue().amount().compareTo(new BigDecimal("3")));
        assertTrue(json.path("message").asText().contains("还剩 17"),
                "要把新数字念回来，实际: " + json.path("message").asText());
    }

    @Test
    void 自己数了_走直接改成这个数() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")));
        when(medicineBoxService.adjustRemainingQuantity(eq(1L), eq(10L), any()))
                .thenReturn(new BigDecimal("25"));

        toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"set\",\"amount\":25}");

        ArgumentCaptor<MedicineQuantityAdjust> adjust =
                ArgumentCaptor.forClass(MedicineQuantityAdjust.class);
        verify(medicineBoxService).adjustRemainingQuantity(eq(1L), eq(10L), adjust.capture());
        assertTrue(adjust.getValue().isSet(), "他数出来的数 → 直接写，实际: " + adjust.getValue().mode());
        assertEquals(0, adjust.getValue().amount().compareTo(new BigDecimal("25")));
    }

    @Test
    void 数不清_走清空_并把代价说出来() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")));
        when(medicineBoxService.adjustRemainingQuantity(eq(1L), eq(10L), any())).thenReturn(null);

        JsonNode json = read(toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"clear\"}"));

        ArgumentCaptor<MedicineQuantityAdjust> adjust =
                ArgumentCaptor.forClass(MedicineQuantityAdjust.class);
        verify(medicineBoxService).adjustRemainingQuantity(eq(1L), eq(10L), adjust.capture());
        assertTrue(adjust.getValue().isClear(), "数不清 → 清空，实际: " + adjust.getValue().mode());
        String reply = json.path("message").asText();
        assertTrue(reply.contains("不再提醒您还剩多少"),
                "代价必须明说，否则等于替他做了个他不知道的决定，实际: " + reply);
        assertTrue(reply.contains("过期的提醒还是照常"), "过期那条不受影响，要一并说清，实际: " + reply);
    }

    @Test
    void 同名好几盒_改正在吃的那一盒_不追问() throws Exception {
        // 服役制：最早开封的那盒上岗，老人手里拿的就是它
        MedicineBoxResponse openedFirst = boxItem(10L, "每日一次");
        openedFirst.setStartDate("2026-01-01");
        MedicineBoxResponse openedLater = boxItem(11L, "每日一次");
        openedLater.setStartDate("2026-08-01");
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(openedLater, openedFirst));   // 故意倒着给
        when(medicineBoxService.adjustRemainingQuantity(anyLong(), anyLong(), any()))
                .thenReturn(new BigDecimal("17"));

        toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"deduct\",\"amount\":3}");

        verify(medicineBoxService).adjustRemainingQuantity(eq(1L), eq(10L), any());
    }

    @Test
    void 确认阶段钉住了哪一盒_执行时就改那一盒() throws Exception {
        // 确认话术念的是 A 盒，老人点头之后改的必须还是 A 盒 ——
        // 同名多盒时若两次各自重新定位，可能念的是 A、改的却是 B（他听不出来）
        MedicineBoxResponse first = boxItem(10L, "每日一次");
        MedicineBoxResponse second = boxItem(11L, "每日一次");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(first, second));
        when(medicineBoxService.adjustRemainingQuantity(anyLong(), anyLong(), any()))
                .thenReturn(new BigDecimal("25"));

        toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"set\",\"amount\":25,\"boxItemId\":11}");

        verify(medicineBoxService).adjustRemainingQuantity(eq(1L), eq(11L), any());
    }

    @Test
    void 没说清掉了多少_不猜() throws Exception {
        JsonNode json = read(toolService.execute(1L, "adjust_medicine_quantity",
                "{\"drugName\":\"拜耳阿司匹林\",\"mode\":\"deduct\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).adjustRemainingQuantity(anyLong(), anyLong(), any());
    }

    @Test
    void 确认前_把现在剩多少和是哪一盒补进参数() {
        MedicineBoxResponse item = boxItem(10L, "每日一次");
        item.setRemainingQuantity(new BigDecimal("20"));
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(item));

        Map<String, Object> enriched = toolService.enrichForConfirmation(1L, "adjust_medicine_quantity",
                Map.of("drugName", "拜耳阿司匹林", "mode", "deduct", "amount", 3));

        assertEquals(10L, enriched.get("boxItemId"));
        assertEquals("20", enriched.get("currentRemaining"),
                "话术要念「原来剩 20，掉 3，还剩 17」，这个数只有库里有");
    }

    // ── 查药箱：两个「天数」由后端算好递给模型（2026-09-20）───────────────────

    @Test
    void 查药箱_带上算好的距到期天数与还能吃几天() throws Exception {
        // 老人问「有没有快过期的药」「还能吃多久」，模型自己算日期/除法会算错
        //（实测：今天 9-20、药 9-25 到期，它答「没有快过期的药」）
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(5), "20")));
        when(medicineBoxService.getStockDaysOverview(1L))
                .thenReturn(List.of(shortage(11L, "拜耳阿司匹林", 10)));

        JsonNode drugs = read(toolService.execute(1L, "query_medicine_box", "{}"))
                .path("data").path("drugs");

        assertEquals(1, drugs.size());
        assertEquals(5, drugs.get(0).path("daysUntilExpiry").asInt(),
                "距到期天数要由后端算好，别让模型拿 expiryDate 去减");
        assertEquals(10, drugs.get(0).path("remainingDays").asInt(),
                "还能吃几天要由后端算好，别让模型拿剩余量去除每天吃几片");
    }

    @Test
    void 查药箱_没填有效期就不给距到期天数_不给一个猜的数() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", null, "20")));
        when(medicineBoxService.getStockDaysOverview(1L)).thenReturn(List.of());

        JsonNode drug = read(toolService.execute(1L, "query_medicine_box", "{}"))
                .path("data").path("drugs").get(0);

        assertTrue(drug.path("daysUntilExpiry").isMissingNode(),
                "不知道就别给字段，模型才不会拿空值去算");
        assertTrue(drug.path("remainingDays").isMissingNode());
    }

    @Test
    void 查药箱_算剩余天数失败时仍给药箱清单() throws Exception {
        // 算法抛了也不能让「药箱里有什么」这个问题答不上来 —— 只是少了那两个天数字段
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(5), "20")));
        when(medicineBoxService.getStockDaysOverview(1L))
                .thenThrow(new RuntimeException("数据库连接断了"));

        JsonNode json = read(toolService.execute(1L, "query_medicine_box", "{}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertEquals("拜耳阿司匹林", json.path("data").path("drugs").get(0).path("drugName").asText());
        assertTrue(json.path("data").path("drugs").get(0).path("daysUntilExpiry").isMissingNode() == false,
                "距到期天数与数据库无关，照旧要给");
    }

    // ── 这盒吃完了 ──────────────────────────────────────────────────────────

    @Test
    void 标记吃完_把剩余量改成0_记录本身不删() throws Exception {
        // 第一次查是「找要标记的那一盒」；标记完再查时它已被排除（剩余0不进列表），所以第二返回空
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")))
                .thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        ArgumentCaptor<UpdateMedicineRequest> request =
                ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(10L), request.capture());
        // 0 = 吃完了：药箱列表查的是「NULL 或 >0」，所以它不再出现，但这一行还在库里，
        // 家属端和统计还能查到「这盒药什么时候吃完的」
        assertEquals(0, request.getValue().getRemainingQuantity().compareTo(BigDecimal.ZERO));
        assertNull(request.getValue().getStatus(), "软删除靠剩余量，不靠 status，别把两者混着用");
    }

    @Test
    void 标记吃完_同一种药还有一盒备货_今天的行一条都不取消() throws Exception {
        // 老人一次买两盒同名降压药：第一盒吃完了，第二盒还没拆。
        // 这时今晚这顿必须照常提醒（他吃的是第二盒），取消了等于让他断药
        MedicineBoxResponse spare = boxItem(11L, "每日一次");
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")))
                .thenReturn(List.of(spare));

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("data").path("stillInStock").asBoolean());
        assertTrue(json.path("message").asText().contains("还有一盒"),
                "得告诉他还有存货，否则他会以为药彻底没了、跑去再买一盒。实际: "
                        + json.path("message").asText());
        verify(planService, never()).cancelTodayPendingPlans(anyLong(), anyLong(), anyLong());
    }

    @Test
    void 标记吃完_整种药都没货了_才取消今天剩下的待服() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")))
                .thenReturn(List.of());
        when(planService.cancelTodayPendingPlans(1L, 10L, 11L)).thenReturn(2);

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertFalse(json.path("data").path("stillInStock").asBoolean());
        assertEquals(2, json.path("data").path("cancelledPlans").asInt());
        // 取消而不是记漏服：不是他忘了，是药没了，别让他在家属端多背一笔漏服
        verify(planService).cancelTodayPendingPlans(1L, 10L, 11L);
    }

    @Test
    void 标记吃完_认不准是哪一盒_一盒都不动() throws Exception {
        MedicineBoxResponse a = boxItem(10L, "每日一次");
        MedicineBoxResponse b = boxItem(11L, "每日两次");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(a, b));

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertEquals(2, json.path("data").path("candidates").size());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    @Test
    void 标记吃完_药箱里没这盒_如实说没找到() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"板蓝根\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /**
     * <b>核心回归（2026-09-20 端到端实测 t14-1 撞到的真 bug）。</b>
     * <p>
     * 老人说「阿司匹林我吃完了」，规则层是「取动词前面那一截」当药名，于是截出「阿司匹林我」；
     * 而药箱里这一盒叫「拜耳阿司匹林」——「阿司匹林我」与「拜耳阿司匹林」两头互不包含，
     * 匹配当场落空，系统回一句「药箱里没找到」。老人把药吃完了却销不掉账，
     * 那盒药会永远杵在他药箱里，缺药预警也跟着失灵。
     * <p>
     * 同一次实测里「氨氯地平我吃完了」侥幸过了（药箱里就叫「氨氯地平」，被包含关系救回来），
     * 说明这个 bug 是「看药箱里的名字有多长」随机发作的——所以必须拿全名更长的这一条来锁。
     */
    @Test
    void 标记吃完_说的名字里挂着我的字_也要配得上药箱里的全名() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, "每日一次")))
                .thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "finish_medicine_box",
                "{\"drugName\":\"阿司匹林我\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        ArgumentCaptor<UpdateMedicineRequest> request =
                ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(10L), request.capture());
        assertEquals(0, request.getValue().getRemainingQuantity().compareTo(BigDecimal.ZERO));
    }

    // ── 过期药扔了 / 这药以后不吃了 ──────────────────────────────────────────

    /**
     * <b>核心回归：只撤过期的那盒，老人刚买回来的那盒必须留着。</b>
     * <p>
     * 一次买两盒同名药很常见，第一盒过期了、第二盒还好好的。他说「过期的阿司匹林我扔了」，
     * 若把两盒一起撤掉，他就断药了 —— 而且断得毫无声张：药箱里少了一盒，
     * 缺药预警也不再报它，他不会知道。
     */
    @Test
    void 扔过期药_只撤过期的那盒_没过期的留着() throws Exception {
        MedicineBoxResponse expired = boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(-1), "3");
        MedicineBoxResponse fresh = boxItem(12L, 11L, "拜耳阿司匹林", daysFromToday(365), "30");
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(expired, fresh))   // 第一次：找候选
                .thenReturn(List.of(fresh));           // 撤掉之后：还剩没撤的那盒

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        ArgumentCaptor<UpdateMedicineRequest> request =
                ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(10L), request.capture());
        assertEquals("stopped", request.getValue().getStatus(),
                "撤出药箱靠 status；记录不删，家属回头还查得到「什么时候不吃了」");
        assertNull(request.getValue().getRemainingQuantity(),
                "不能顺手把剩余量改成 0 —— 那是「吃完了」的意思，会把停药记成正常吃完");
        verify(medicineBoxService, never()).updateMedicineBoxEntry(eq(1L), eq(12L), any());
        verify(planService, never()).cancelTodayPendingPlans(anyLong(), anyLong(), anyLong());
    }

    /**
     * 办完一件要报一件：扔了一盒之后，回话里得说清<b>还有哪几盒过期</b>。
     * <p>
     * 老人是一件事一件事说的（「药1我扔了」），说完就以为全办完了。
     * 不报剩余，他今天再也不会想起还有药2过期 —— 而他不认字，
     * 也不会自己去翻药箱那个页面。
     */
    @Test
    void 扔过期药_回话要报还剩哪几盒过期() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                // 第一次找候选：他只说了「拜耳阿司匹林」，两盒同名里挑出过期的那盒
                .thenReturn(List.of(
                        boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(-1), "3"),
                        boxItem(12L, 11L, "拜耳阿司匹林", daysFromToday(365), "30")))
                // 撤完之后再看：另一盒别的药还过期着
                .thenReturn(List.of(
                        boxItem(12L, 11L, "拜耳阿司匹林", daysFromToday(365), "30"),
                        boxItem(13L, 13L, "板蓝根颗粒", daysFromToday(-5), "6")));

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        String message = json.path("message").asText();
        assertTrue(message.contains("板蓝根颗粒"),
                "要报出还没处理的那盒过期药，否则他以为全办完了。实际: " + message);
        assertFalse(message.contains("拜耳阿司匹林已经过期"),
                "已经扔掉的那盒不能再被他以为还要扔一次。实际: " + message);
    }

    /** 办完一件要报一件：说「以后不吃了」之后，回话里得说清还有哪种快吃完了 */
    @Test
    void 以后不吃了_回话要报还剩哪种快吃完了() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(365), "5")))
                .thenReturn(List.of());
        when(medicineBoxService.getShortageWarnings(1L))
                .thenReturn(List.of(shortage(12L, "板蓝根颗粒", 2)));

        JsonNode json = read(toolService.execute(1L, "stop_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        String message = json.path("message").asText();
        assertTrue(message.contains("板蓝根颗粒"),
                "要报出还没处理的那种缺药。实际: " + message);
        assertTrue(message.contains("快吃完"), "缺药那半句要说清是什么事。实际: " + message);
    }

    /** 都处理完了也要回一句「都处理完了」：老人在等这句话，没等到会以为系统卡住了 */
    @Test
    void 扔掉最后一盒过期药_要说全都处理完了() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(-1), "3")))
                .thenReturn(List.of());
        when(medicineBoxService.getShortageWarnings(1L)).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("message").asText().contains("都处理完了"),
                "实际: " + json.path("message").asText());
    }

    /**
     * 那盒其实还没过期 → 一盒都不动，把话问回去。
     * <p>
     * 「扔了」是一句只听得到动作的话：是他把有效期记错了（那药其实还能吃），
     * 还是药名说岔了？两种都不该顺着他的话把一盒还在吃的药撤掉。
     */
    @Test
    void 扔过期药_那盒其实没过期_不动并问回去() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(30), "30")));

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertTrue(json.path("message").asText().contains("还没过期"),
                "要明说没动它，否则老人以为已经扔掉了。实际: " + json.path("message").asText());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /** 到期当天还能吃（全项目统一口径）：有效期正好是今天的药不算过期，不许撤 */
    @Test
    void 扔过期药_今天到期的还算没过期() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(0), "1")));

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /** 有效期没填 = 不知道 → 不能凭一个「不知道」就替他把药撤掉 */
    @Test
    void 扔过期药_没填有效期_一律当作没过期() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", null, "30")));

        JsonNode json = read(toolService.execute(1L, "discard_expired_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /** 以后不吃了：整种撤掉，今天剩下的待服一并取消（不取消，他晚上还会被提醒去吃） */
    @Test
    void 以后不吃了_整种撤掉_并取消今天剩下的待服() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(365), "5")))
                .thenReturn(List.of());
        when(planService.cancelTodayPendingPlans(1L, 10L, 11L)).thenReturn(2);

        JsonNode json = read(toolService.execute(1L, "stop_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        ArgumentCaptor<UpdateMedicineRequest> request =
                ArgumentCaptor.forClass(UpdateMedicineRequest.class);
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(10L), request.capture());
        assertEquals("stopped", request.getValue().getStatus());
        // 取消而不是记漏服：不是他忘了吃，是他不吃了，别让他在家属端多背一笔漏服
        assertEquals(2, json.path("data").path("cancelledPlans").asInt());
        verify(planService).cancelTodayPendingPlans(1L, 10L, 11L);
    }

    /** 同名两盒是同一种药 → 一次都撤掉，别让老人说两遍 */
    @Test
    void 以后不吃了_同名两盒一次都撤掉() throws Exception {
        MedicineBoxResponse a = boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(365), "5");
        MedicineBoxResponse b = boxItem(12L, 11L, "拜耳阿司匹林", daysFromToday(700), "30");
        when(medicineBoxService.getMedicineBoxList(1L, "active"))
                .thenReturn(List.of(a, b))
                .thenReturn(List.of());
        when(planService.cancelTodayPendingPlans(1L, 10L, 11L)).thenReturn(1);

        JsonNode json = read(toolService.execute(1L, "stop_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(10L), any());
        verify(medicineBoxService).updateMedicineBoxEntry(eq(1L), eq(12L), any());
    }

    /**
     * 药名是「包含」匹配的，所以「阿司匹林」会同时命中两种药（片剂 / 肠溶片）—— 那得停下来问。
     * <p>
     * 拿得到药品库身份时按身份分组：身份不同就是两种药，一次把两种都停掉
     * 等于替老人做了他没说的事。
     */
    @Test
    void 以后不吃了_命中两种不同的药_停下来问清() throws Exception {
        MedicineBoxResponse a = boxItem(10L, 11L, "拜耳阿司匹林", daysFromToday(365), "5");
        MedicineBoxResponse b = boxItem(12L, 12L, "拜耳阿司匹林肠溶片", daysFromToday(365), "20");
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of(a, b));

        JsonNode json = read(toolService.execute(1L, "stop_medicine",
                "{\"drugName\":\"拜耳阿司匹林\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        assertEquals(2, json.path("data").path("candidates").size());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /** 药箱里压根没这个药 → 如实说，别动任何东西 */
    @Test
    void 以后不吃了_药箱里没这药_如实说没找到() throws Exception {
        when(medicineBoxService.getMedicineBoxList(1L, "active")).thenReturn(List.of());

        JsonNode json = read(toolService.execute(1L, "stop_medicine",
                "{\"drugName\":\"板蓝根\"}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
    }

    /** 没给药名 → 不猜，让上层走追问；连药箱都不该去查 */
    @Test
    void 以后不吃了_没说药名_不猜也不查药箱() throws Exception {
        JsonNode json = read(toolService.execute(1L, "stop_medicine", "{}"));

        assertFalse(json.path("success").asBoolean(), json.toString());
        verify(medicineBoxService, never()).getMedicineBoxList(anyLong(), anyString());
    }

    // ── 我知道了（只销今天的提醒，不碰药品数据）─────────────────────────────

    /**
     * 老人说「我知道了」→ 整组记成已知晓，且<b>一颗药都不许动</b>。
     * <p>
     * 这是最容易被顺手写错的一条：既然叫「销账」，很容易顺手把过期药也标掉、
     * 把缺药也清掉 —— 但老人只是说他听见了，药还在柜子里躺着，
     * 明天该提醒的还得提醒。所以这里逐项 verify 药箱服务一次都没被写。
     */
    @Test
    void 我知道了_只记已知晓_不动药箱() throws Exception {
        JsonNode json = read(toolService.execute(1L, "acknowledge_alerts", "{}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(alertAckService).acknowledgeAll(1L);
        verify(medicineBoxService, never()).updateMedicineBoxEntry(anyLong(), anyLong(), any());
        verify(medicineBoxService, never()).deleteMedicineBoxEntry(anyLong(), anyLong());
        verifyNoInteractions(planService);
    }

    /** 回话要说清「药我没动」——否则老人以为扔过期药这件事系统已经替他办了 */
    @Test
    void 我知道了_回话要说清药箱没动() throws Exception {
        JsonNode json = read(toolService.execute(1L, "acknowledge_alerts", "{}"));

        String message = json.path("message").asText();
        assertTrue(message.contains("没动"), "实际: " + message);
        assertTrue(message.contains("过期"), "落点要落在过期药上，实际: " + message);
    }

    private JsonNode read(String json) throws Exception {
        return objectMapper.readTree(json);
    }

    /**
     * IService 有两个 list 重载（{@code list(Wrapper)} / {@code list(IPage)}），
     * 直接写 {@code any()} 编译器分不清调哪个。用带返回类型的辅助方法消歧义。
     */
    private static Wrapper<MedicationPlan> anyPlanQuery() {
        return ArgumentMatchers.any();
    }

    private ElderReminder persistedReminder(Long id) {
        ElderReminder reminder = new ElderReminder();
        reminder.setId(id);
        return reminder;
    }

    /** 药品库搜索结果的一条（drugName 是通用名，tradeName 是商品名） */
    private static DrugSearchResponse searchResult(Long id, String drugName, String tradeName) {
        DrugSearchResponse response = new DrugSearchResponse();
        response.setId(id);
        response.setDrugName(drugName);
        response.setTradeName(tradeName);
        return response;
    }

    /** 药网/AI 兜底查到的药品详情 */
    private static DrugDetailResponse detail(Long id, String genericName) {
        DrugDetailResponse response = new DrugDetailResponse();
        response.setId(id);
        response.setGenericName(genericName);
        return response;
    }

    /** 时段列表的参数匹配器：直接写 any() 会与泛型推断打架 */
    private static List<String> anySlots() {
        return ArgumentMatchers.any();
    }

    // ── 频率 → 时段 推导（建计划/加药箱都走它，排错时段等于在错的时间提醒老人）──────

    /**
     * 复现：老人说「睡前」，计划却被排到<b>早上</b>。
     * <p>
     * 根因是分支顺序——{@code contains("一")} 排在 {@code contains("睡前")} 之前，
     * 而「睡前一次」里的「一」先命中，于是返回 {@code morning}。
     * 对老人来说这就是「该吃药时没提醒、不该响时响了」。
     * 少爷举的场景「最近一个星期睡前吃」正好踩它。
     */
    @Test
    void 建计划_频率说的是睡前_必须排到睡前而不是早上() {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(boxItem(10L, "睡前一次")));

        toolService.execute(1L, "create_medication_plan", "{\"scheduleMode\":\"byBox\"}");

        assertEquals(List.of("before_bed"), capturedSlots(),
                "「睡前」必须排到 before_bed；排成 morning 就是「该睡时没提醒、早上却响了」");
    }

    /** 「早晚各一次」点明了两个时段，不能因为句尾那个「一」只排早上、把晚上丢掉 */
    @Test
    void 建计划_频率说的是早晚各一次_早晚都要排() {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
            .thenReturn(List.of(boxItem(10L, "早晚各一次")));

        toolService.execute(1L, "create_medication_plan", "{\"scheduleMode\":\"byBox\"}");

        assertEquals(List.of("morning", "evening"), capturedSlots(),
                "「早晚」两个时段都要排，漏掉晚上等于晚上不提醒");
    }

    /** 守住原有的按次数铺开：一天三次 = 早中晚（改分支顺序时别把它碰坏） */
    @Test
    void 建计划_频率说一天三次_照旧排早中晚() {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(boxItem(10L, "一天三次")));

        toolService.execute(1L, "create_medication_plan", "{\"scheduleMode\":\"byBox\"}");

        assertEquals(List.of("morning", "noon", "evening"), capturedSlots());
    }

    // ── create_medication_plan 的排法（#3，2026-09-22）───────────────────────
    //
    // 改之前：老人说「帮我安排今天的吃药计划」，系统直接按药盒上的「一天几次」铺开——
    // 药盒上写「一天三次」，就替他定成早中晚。可药盒那行字答不了「他一天到底什么时候吃」，
    // 他是按自己的节律吃的。替他定下的后果是提醒响在不对的时刻，而他不会去改，只会关掉提醒。
    // 现在两条路：照药盒（byBox）/ 他自己一顿一顿说（custom），由老人自己选。

    @Test
    void 建计划_没说清是照药盒还是自己说_一条都不排() throws Exception {
        JsonNode json = read(toolService.execute(1L, "create_medication_plan", "{}"));

        assertFalse(json.path("success").asBoolean(),
                "排法没定就不许排——它决定的是「谁来做主」，不是缺个字段");
        assertTrue(json.path("message").asText().contains("照药盒"),
                "要把两种排法说清，实际: " + json.path("message").asText());
        verifyNoInteractions(planService);
    }

    @Test
    void 建计划_老人说照药盒_按频率铺时段() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(boxItem(10L, "一天三次")));
        stubTodayPlan("拜耳阿司匹林");

        // 模型会把老人的原话直接填进 scheduleMode，所以中文说法也要认
        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"照药盒上写的\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertEquals(List.of("morning", "noon", "evening"), capturedSlots());
    }

    @Test
    void 建计划_老人自己说_按他说的时段一盒一盒排() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString())).thenReturn(List.of(
                boxItem(10L, 11L, "阿司匹林肠溶片", null, null),
                boxItem(20L, 12L, "苯磺酸氨氯地平片", null, null)));
        stubTodayPlan("阿司匹林肠溶片", "苯磺酸氨氯地平片");

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"custom\",\"morning\":\"阿司匹林\",\"evening\":\"氨氯地平\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertEquals(List.of("10→[morning]", "20→[evening]"), capturedAdds(),
                "他自己点的药和时段要一一对上，错位就是「早上响的是晚上的药」");
        String message = json.path("message").asText();
        assertTrue(message.contains("早上阿司匹林") && message.contains("晚上氨氯地平"),
                "排完要把排成了什么念给他听，他才知道对不对。实际: " + message);
    }

    @Test
    void 建计划_哪一顿不吃_就那一顿不排() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString())).thenReturn(List.of(
                boxItem(10L, 11L, "阿司匹林肠溶片", null, null)));
        stubTodayPlan("阿司匹林肠溶片");

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"custom\",\"morning\":\"阿司匹林\",\"noon\":\"none\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        assertEquals(List.of("10→[morning]"), capturedAdds(), "说「不吃」的那顿不该被排上");
    }

    @Test
    void 建计划_自己说_药名不在药箱_那顿不排并念出来() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString())).thenReturn(List.of(
                boxItem(10L, 11L, "阿司匹林肠溶片", null, null)));
        stubTodayPlan("阿司匹林肠溶片");

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"custom\",\"morning\":\"阿司匹林\",\"evening\":\"二甲双胍\"}"));

        assertEquals(List.of("10→[morning]"), capturedAdds(),
                "认不出的药名绝不能瞎排一个「像的」——提醒会响在另一个药上");
        assertTrue(json.path("message").asText().contains("二甲双胍"),
                "认不出的药名要念出来并说清那顿没排，实际: " + json.path("message").asText());
    }

    @Test
    void 建计划_自己说但一顿都没认上_不算办成() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString())).thenReturn(List.of(
                boxItem(10L, 11L, "阿司匹林肠溶片", null, null)));

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"custom\"}"));

        assertFalse(json.path("success").asBoolean(), "一顿都没排上就是没办成，不能报成功");
        verify(planService, never()).addBoxItemToMedicationPlan(anyLong(), anyLong(), any());
    }

    // ── 「照药盒排」的两个坑（2026-09-22 补，实测抓到的）────────────────────
    //
    // 加药箱那条路早就各堵了一道闸（`drugId != null && !frequency.isEmpty()`），
    // 建计划这条路当时漏了。两个坑都不报错，只是悄悄办错事：
    //   ① 药盒上没写怎么吃 → inferTimeSlots(null) 回落成「早上+晚上」，替他编了个吃药时间；
    //   ② 没对上药品库（drug_id 为空）→ INSERT 必抛（列 NOT NULL + 外键），
    //      异常被 try/catch 吞掉，回话照样说「今日用药计划已生成」。

    @Test
    void 建计划_照药盒排_药盒上没写怎么吃_不替他定时段() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(boxItem(10L, (String) null)));

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"byBox\"}"));

        assertFalse(json.path("success").asBoolean(), "一顿都排不上就不许报成功");
        verify(planService, never()).addBoxItemToMedicationPlan(anyLong(), anyLong(), any());
        assertTrue(json.path("message").asText().contains("没写怎么吃"),
                "要当面说清为什么没排，实际: " + json.path("message").asText());
    }

    @Test
    void 建计划_照药盒排_没对上药品库_排不进日历并如实说() throws Exception {
        // 说了怎么吃，但 drug_id 为空 —— 插进 medication_plan 必抛
        MedicineBoxResponse orphan = boxItem(12L, null, "小柴胡颗粒", null, null);
        orphan.setFrequency("一天三次");
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(orphan));

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"byBox\"}"));

        assertFalse(json.path("success").asBoolean(), "排不进日历就是没办成，不能报 executed");
        verify(planService, never()).addBoxItemToMedicationPlan(anyLong(), anyLong(), any());
        assertTrue(json.path("message").asText().contains("小柴胡颗粒"),
                "哪一盒没排上要念出来，实际: " + json.path("message").asText());
    }

    @Test
    void 建计划_照药盒排_今天本来就排好了_不重复排也不谎报() throws Exception {
        when(medicineBoxService.getMedicineBoxList(anyLong(), anyString()))
                .thenReturn(List.of(boxItem(10L, "一天三次")));
        // 这盒（drugId=11）今天早中晚三行都已经在了
        when(planService.list(anyPlanQuery())).thenReturn(List.of(
                plan(1L, 11L, "morning"), plan(2L, 11L, "noon"), plan(3L, 11L, "evening")));
        stubTodayPlan("拜耳阿司匹林");

        JsonNode json = read(toolService.execute(1L, "create_medication_plan",
                "{\"scheduleMode\":\"byBox\"}"));

        assertTrue(json.path("success").asBoolean(), json.toString());
        verify(planService, never()).addBoxItemToMedicationPlan(anyLong(), anyLong(), any());
        assertTrue(json.path("message").asText().contains("本来就排好了"),
                "重复点一次要说「本来就好了」，不能说成又排了一遍。实际: " + json.path("message").asText());
    }

    /** 取「刚才那次 addBoxItemToMedicationPlan 用的是哪些时段」（第 4 个参数是排到哪天） */
    @SuppressWarnings("unchecked")
    private List<String> capturedSlots() {
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(planService).addBoxItemToMedicationPlan(eq(1L), eq(10L), slots.capture(), any());
        return slots.getValue();
    }

    /**
     * 取「刚才那几次 addBoxItemToMedicationPlan 分别把哪一盒排进了哪几顿」，
     * 形如 {@code 10→[morning]} —— 自己说的那条路要一盒一盒对着看，光看时段看不出认没认错药。
     */
    @SuppressWarnings("unchecked")
    private List<String> capturedAdds() {
        ArgumentCaptor<Long> boxIds = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<List<String>> slots = ArgumentCaptor.forClass(List.class);
        verify(planService, atLeastOnce())
                .addBoxItemToMedicationPlan(eq(1L), boxIds.capture(), slots.capture(), any());
        List<String> out = new ArrayList<>();
        for (int i = 0; i < boxIds.getAllValues().size(); i++) {
            out.add(boxIds.getAllValues().get(i) + "→" + slots.getAllValues().get(i));
        }
        return out;
    }

    /** 让「生成今日计划」那一步成功返回（不 stub 的话工具会当成生成失败，看不到话术） */
    private void stubTodayPlan(String... drugNames) {
        List<TodayPlanItemDTO> items = new ArrayList<>();
        for (String name : drugNames) {
            TodayPlanItemDTO item = new TodayPlanItemDTO();
            item.setDrugName(name);
            item.setTimeSlotLabel("早上");
            item.setStatus("pending");
            items.add(item);
        }
        TodayPlanResponseDTO dto = new TodayPlanResponseDTO();
        dto.setItems(items);
        when(planService.generateDailyPlanFromMedicineBox(1L)).thenReturn(dto);
    }

    private MedicineBoxResponse boxItem(Long boxItemId, String frequency) {
        MedicineBoxResponse item = new MedicineBoxResponse();
        item.setBoxItemId(boxItemId);
        item.setDrugId(11L);
        item.setDrugName("拜耳阿司匹林");
        item.setDosage("1片");
        item.setFrequency(frequency);
        return item;
    }

    /** 需要自己控制身份/有效期/剩余量时用这个（过期判定和同名合组都看这几项） */
    private MedicineBoxResponse boxItem(Long boxItemId, Long drugId, String drugName,
                                        LocalDate expiryDate, String remaining) {
        MedicineBoxResponse item = new MedicineBoxResponse();
        item.setBoxItemId(boxItemId);
        item.setDrugId(drugId);
        item.setDrugName(drugName);
        item.setExpiryDate(expiryDate == null ? null : expiryDate.toString());
        item.setRemainingQuantity(remaining == null ? null : new BigDecimal(remaining));
        return item;
    }

    /** 相对今天算日期，免得测试写死「2026-09-01」过一阵就烂掉 */
    private LocalDate daysFromToday(long days) {
        return LocalDate.now(BUSINESS_ZONE).plusDays(days);
    }

    /** 缺药预警那条（「还能吃几天」由后端算好，这里只摆结果） */
    private MedicineShortageWarningDTO shortage(Long drugId, String drugName, int remainingDays) {
        MedicineShortageWarningDTO warning = new MedicineShortageWarningDTO();
        warning.setDrugId(drugId);
        warning.setDrugName(drugName);
        warning.setRemainingDays(remainingDays);
        return warning;
    }

    private ElderReminder reminder(Long id, String content, LocalDateTime remindAt, ElderReminder.Status status) {
        ElderReminder reminder = new ElderReminder();
        reminder.setId(id);
        reminder.setUserId(1L);
        reminder.setContent(content);
        reminder.setRemindAt(remindAt);
        reminder.setStatus(status.getCode());
        return reminder;
    }

    private MedicationPlan plan(Long planId, Long drugId, String timeSlot) {        MedicationPlan plan = new MedicationPlan();
        plan.setId(planId);
        plan.setUserId(1L);
        plan.setDrugId(drugId);
        plan.setPlanDate(LocalDate.now(BUSINESS_ZONE));
        plan.setTimeSlot(timeSlot);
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

    /**
     * 药品库里一条带规格的药 —— 换算「两盒 = 多少袋」要用规格里的装量。
     * <p>
     * 规格形态照库里真实的写（{@code 10g*9袋}），别图省事写「9 袋」：
     * 那就把这个解析器绕过去了，测试会绿，线上照样算错。
     */
    private static DrugBase specDrug(Long id, String genericName, String specification) {
        DrugBase drug = new DrugBase();
        drug.setId(id);
        drug.setGenericName(genericName);
        drug.setSpecification(specification);
        return drug;
    }

    // ── 带路（open_module）：只改界面，不碰库 ──────────────────────────────

    /**
     * 带路必须做到「一行库都不碰」。
     * <p>
     * 用 {@code verifyNoInteractions} 把所有依赖一起钉住：这是本项目第一个
     * <b>只改界面、不改数据</b>的工具。哪天有人在里面顺手加了一句写操作，
     * 「跳过去」就悄悄变成了老人不知情的副作用——而他从没让你动药箱。
     */
    @Test
    void 带路_不碰任何数据() throws Exception {
        String json = toolService.execute(1L, "open_module", "{\"module\":\"upload\"}");

        JsonNode node = objectMapper.readTree(json);
        assertTrue(node.path("success").asBoolean(), "实际: " + json);
        assertEquals("upload", node.path("data").path("tab").asText());
        assertEquals("识别药品", node.path("data").path("label").asText());
        assertFalse(node.path("message").asText().contains("null"), "实际: " + json);

        verifyNoInteractions(medicineBoxService, planService, smsNotificationService,
                guardianElderRelationMapper, userMapper, drugBaseMapper, drugService,
                elderReminderService, alertAckService);
    }

    /**
     * 模块 id 认不出来时：如实说没找到，<b>且不能给出 tab</b>。
     * <p>
     * 给了 tab 就等于把老人送到一个前端认不出的页面——白屏。他正是不认字的那位，
     * 白屏对他没有任何自救手段。宁可不跳。
     */
    @Test
    void 带路_模块不认识时_如实说没找到且不给tab() throws Exception {
        String json = toolService.execute(1L, "open_module", "{\"module\":\"medicineBox\"}");

        JsonNode node = objectMapper.readTree(json);
        assertFalse(node.path("success").asBoolean(), "认不出模块就不该报成功: " + json);
        assertTrue(node.path("data").path("tab").isMissingNode(),
                "不能给出一个会白屏的 tab: " + json);
        assertFalse(node.path("message").asText().isBlank(), "要有一句能念给老人听的话");
        assertFalse(node.path("message").asText().contains("null"), "实际: " + json);
    }

    @Test
    void 带路_参数整个没给或不合法时_不炸也不乱跳() throws Exception {
        assertFalse(objectMapper.readTree(toolService.execute(1L, "open_module", "{}"))
                .path("success").asBoolean());
        assertFalse(objectMapper.readTree(toolService.execute(1L, "open_module", "{\"module\":123}"))
                .path("success").asBoolean(), "模块传成数字也不该乱跳");
        assertFalse(objectMapper.readTree(toolService.execute(1L, "open_module", "不是JSON"))
                .path("success").asBoolean());
    }

    /**
     * 参数枚举必须锁死在这 7 页里。
     * <p>
     * 这是防「模型编一个页面名」的第一道闸：schema 里写清 {@code enum}，
     * 模型才知道自己只能挑，而不是自由发挥一个 {@code medicineBox} 出来。
     */
    @Test
    void 带路的参数_枚举锁死在白名单里() {
        Map<?, ?> schema = (Map<?, ?>) toolService.getToolDefinitions().stream()
                .map(t -> (Map<?, ?>) t.get("function"))
                .filter(f -> "open_module".equals(f.get("name")))
                .map(f -> f.get("parameters"))
                .findFirst()
                .orElseThrow();

        Map<?, ?> moduleProp = (Map<?, ?>) ((Map<?, ?>) schema.get("properties")).get("module");
        assertEquals(List.of("home", "upload", "explanation", "conflict", "calendar", "health", "drugs", "emergency"),
                moduleProp.get("enum"), "枚举必须等于老人端页签，多一个少一个都会跳错");
        assertEquals(List.of("module"), schema.get("required"));
    }
}
