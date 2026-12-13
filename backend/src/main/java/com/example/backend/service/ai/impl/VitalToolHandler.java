package com.example.backend.service.ai.impl;

import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.dto.VitalRecordOutcome;
import com.example.backend.model.dto.VitalRecordRequest;
import com.example.backend.model.entity.VitalRecord.SignType;
import com.example.backend.model.entity.VitalRecord.Source;
import com.example.backend.service.VitalAnalysisService;
import com.example.backend.service.VitalRecordingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「健康记录」模块的两个 AI 工具（第 19、20 个）的<b>入参出参适配层</b>。
 *
 * <p>独立成类而不是塞进 {@code AiToolServiceImpl}：那边已经装着 18 个工具的实现、四千行，
 * 再往里加两个会让"改一个工具要看四千行"。项目里 {@code AppModule}、{@code DailyLessonAction}、
 * {@code MedicineQuantityAdjust} 也都是这么分出去的 —— 挂进去的只有"一条 ToolSpec + 一个 execute 分支"。
 *
 * <p>⚠️ <b>本类不做判定、不写库、不拼话术</b>：录进去之后的事（判定标准、覆盖规则、家属通知、
 * 念什么话）全在 {@link VitalRecordingService} —— 那是页面按钮与语音<b>共用</b>的唯一入口。
 * 这里只把模型给的 JSON 拆成请求、再把结果包成 JSON。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VitalToolHandler {

    /** 记录工具名 */
    public static final String RECORD_TOOL_NAME = "record_vital_sign";

    /** 查询工具名 */
    public static final String QUERY_TOOL_NAME = "query_vital_signs";

    private final VitalRecordingService vitalRecordingService;
    private final VitalAnalysisService vitalAnalysisService;
    private final ObjectMapper objectMapper;

    // ────────────────────────── 参数 schema ──────────────────────────

    /**
     * {@code record_vital_sign} 的参数定义。
     *
     * <p>⚠️ <b>{@code required} 只放 signType</b>：刻意不把 systolic / diastolic / glucose 设为必填 ——
     * 一设必填，模型在"老人只说了高压"时会自己<b>编一个低压</b>来满足 schema。
     * 缺什么就让它如实缺着，由 {@link VitalRecordingService} 反问老人，这才安全。
     */
    public static Map<String, Object> recordParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("signType", Map.of("type", "string",
                "enum", List.of("blood_pressure", "blood_sugar"),
                "description", "体征类型：老人说血压传 blood_pressure，说血糖传 blood_sugar"));
        props.put("systolic", Map.of("type", "integer",
                "description", "高压/收缩压 mmHg。血压必填；老人没说他只报了低压时，不要猜，留空"));
        props.put("diastolic", Map.of("type", "integer",
                "description", "低压/舒张压 mmHg。血压必填；老人没说他只报了高压时，不要猜，留空"));
        props.put("pulse", Map.of("type", "integer",
                "description", "脉搏 次/分。老人说了才传，没说就留空（这一项不追问）"));
        props.put("glucose", Map.of("type", "number",
                "description", "血糖值 mmol/L。血糖必填；老人没说，不要猜，留空"));
        props.put("timing", Map.of("type", "string",
                "enum", List.of("fasting", "after_meal", "random", "before_bed"),
                "description", "测量时机，血糖用。老人说「空腹/饭前」传 fasting，"
                        + "说「饭后/吃完饭」传 after_meal，说「睡前」传 before_bed；他没说就不要传"));
        return Map.of("type", "object", "properties", props, "required", List.of("signType"));
    }

    /** {@code query_vital_signs} 的参数定义（都可选：不传就查两种类型、最近 7 天） */
    public static Map<String, Object> queryParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("signType", Map.of("type", "string",
                "enum", List.of("blood_pressure", "blood_sugar"),
                "description", "只查某一种就传；老人只提到一种（「我血压多少」「血糖怎么样」）才传，"
                        + "没说清楚就留空查两种"));
        props.put("days", Map.of("type", "integer",
                "description", "查最近几天，不传默认 7 天"));
        return Map.of("type", "object", "properties", props, "required", List.of());
    }

    // ────────────────────────── 工具一：记录 ──────────────────────────

    /**
     * 记录一次自测体征。
     *
     * <p>真正的活在 {@link VitalRecordingService#record} 里；这里只负责"把模型的 JSON 拆开、
     * 把结果包回去"。<b>数字不齐时那个方法会返回"要反问"</b>，
     * 于是语音链路会当场问他一句（"低压是多少？"），而不是猜一个数记下来。
     */
    public String recordVitalSign(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        if (args == null) {
            return jsonResult(false, "我没听清您测的是多少，您再说一次？");
        }

        VitalRecordRequest request = new VitalRecordRequest();
        request.setSignType(text(args, "signType"));
        request.setSystolic(integer(args, "systolic"));
        request.setDiastolic(integer(args, "diastolic"));
        request.setPulse(integer(args, "pulse"));
        request.setGlucose(decimal(args, "glucose"));
        request.setTiming(text(args, "timing"));
        request.setSource(Source.VOICE.getCode());

        VitalRecordOutcome outcome = vitalRecordingService.record(userId, request);
        return jsonResult(outcome.isSuccess(), outcome.getMessage(), outcome.toDataMap());
    }

    // ────────────────────────── 工具二：查询 ──────────────────────────

    /**
     * 回答「我血压多少」「最近血糖怎么样」。
     *
     * <p>⚠️ 只说<b>最近一次</b>的数值与结论 + 一句对比 —— <b>不念完整列表</b>：
     * 老人听不完，而且念到第三条他就忘了第一条。
     */
    public String queryVitalSigns(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String signTypeCode = args == null ? null : text(args, "signType");
        SignType signType = SignType.fromCode(signTypeCode);

        if (signType != null) {
            String one = describeOne(userId, signType);
            if (one == null) {
                return jsonResult(false, "您还没记过" + signType.getDescription()
                        + "呢。测完跟我说一声，我帮您记下来。");
            }
            return jsonResult(true, one, Map.of(signType.getCode(), one));
        }

        String bp = describeOne(userId, SignType.BLOOD_PRESSURE);
        String sugar = describeOne(userId, SignType.BLOOD_SUGAR);
        if (bp == null && sugar == null) {
            return jsonResult(false, "您还没记过血压血糖呢。测完跟我说一声，比如「高压一百五低压九十五」，"
                    + "我帮您记下来。");
        }
        String message = bp == null ? sugar : (sugar == null ? bp : bp + " " + sugar);
        Map<String, Object> data = new LinkedHashMap<>();
        if (bp != null) {
            data.put("bloodPressure", bp);
        }
        if (sugar != null) {
            data.put("bloodSugar", sugar);
        }
        return jsonResult(true, message, data);
    }

    /** 描述某一个类型；这个类型一条记录都没有时返回 {@code null} */
    private String describeOne(Long userId, SignType signType) {
        VitalAnalysis analysis = vitalAnalysisService.analyze(userId, signType.getCode());
        if (analysis == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("您最近一次").append(signType.getDescription()).append("是 ")
                .append(analysis.getLatestText()).append("，").append(analysis.getLevelLabel());
        if (analysis.getWeeklyMedianText() != null && analysis.getWeeklyCount() > 1) {
            sb.append("。这一周记了 ").append(analysis.getWeeklyCount()).append(" 次，中位数 ")
                    .append(analysis.getWeeklyMedianText());
        }
        if (Boolean.TRUE.equals(analysis.getImprovedVsYesterday()) && analysis.getYesterdayText() != null) {
            sb.append("。比昨天的 ").append(analysis.getYesterdayText()).append(" 好一点");
        }
        sb.append("。");
        return sb.toString();
    }

    // ────────────────────────── 内部工具 ──────────────────────────

    private JsonNode parseArgs(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.trim().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readTree(argumentsJson);
        } catch (Exception e) {
            log.warn("体征工具参数 JSON 解析失败: {}", argumentsJson);
            return null;
        }
    }

    private static String text(JsonNode args, String field) {
        if (args == null || !args.hasNonNull(field)) {
            return null;
        }
        String value = args.get(field).asText("");
        return value.isBlank() ? null : value.trim();
    }

    private static Integer integer(JsonNode args, String field) {
        if (args == null || !args.hasNonNull(field)) {
            return null;
        }
        JsonNode node = args.get(field);
        if (node.isNumber()) {
            return node.asInt();
        }
        String raw = node.asText("").trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            // 模型偶尔传 "150/95" 这种整串 —— 别抛异常，当成"没给"，交给上层反问他
            return null;
        }
    }

    private static BigDecimal decimal(JsonNode args, String field) {
        if (args == null || !args.hasNonNull(field)) {
            return null;
        }
        JsonNode node = args.get(field);
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String raw = node.asText("").trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String jsonResult(boolean success, String message) {
        return jsonResult(success, message, null);
    }

    private String jsonResult(boolean success, String message, Object data) {
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", success);
            result.put("message", message);
            if (data != null) {
                result.put("data", data);
            }
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            return "{\"success\":false,\"message\":\"结果序列化失败\"}";
        }
    }
}
