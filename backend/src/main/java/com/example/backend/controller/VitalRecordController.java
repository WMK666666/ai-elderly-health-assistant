package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.dto.VitalDoctorSummary;
import com.example.backend.model.dto.VitalRecordOutcome;
import com.example.backend.model.dto.VitalRecordRequest;
import com.example.backend.model.dto.VitalRecordView;
import com.example.backend.model.entity.VitalRecord;
import com.example.backend.model.entity.VitalRecord.Level;
import com.example.backend.model.entity.VitalRecord.MeasureTiming;
import com.example.backend.model.entity.VitalRecord.SignType;
import com.example.backend.service.VitalAnalysisService;
import com.example.backend.service.VitalRecordService;
import com.example.backend.service.VitalRecordingService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「健康记录」模块的页面接口（老人端第 8 个页签）。
 *
 * <p><b>录入走的是语音那条路同一个服务</b>（{@link VitalRecordingService}）：
 * 判定标准、覆盖规则、家属通知只有那一处实现。这是刻意的 ——
 * 页面按一套标准判"偏高"、语音按另一套判"正常"的话，
 * 老人先听语音说没事、再看见页面写偏高，<b>他不知道该信哪个</b>。
 *
 * <p>⚠️ 一律从 {@code SecurityContext} 取当前用户，<b>不接受前端传 userId</b> ——
 * 否则换个 id 就能看/改别人家的体征记录。
 */
@RestController
@RequestMapping("/api/v1/vital")
@CrossOrigin(origins = "*")
public class VitalRecordController {

    /** 列表默认看最近 30 天 */
    private static final int DEFAULT_LIST_DAYS = 30;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    @Autowired
    private VitalRecordingService vitalRecordingService;

    @Autowired
    private VitalRecordService vitalRecordService;

    @Autowired
    private VitalAnalysisService vitalAnalysisService;

    /** 当前认证用户的主键 id */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new RuntimeException("用户未认证");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 录入一次（页面那颗「记血压」「记血糖」按钮）。
     *
     * <p>⚠️ 数字不全时返回的 {@code outcome.success=false} 且带 {@code needInfoField}，
     * <b>没有落库</b> —— 前端据此把那个输入框标红，而不是猜一个数存下来。
     */
    @PostMapping("/records")
    public ResponseResult<VitalRecordOutcome> record(@RequestBody VitalRecordRequest request) {
        Long userId = getCurrentUserId();
        return ResponseResult.success(vitalRecordingService.record(userId, request));
    }

    /** 倒序列表（每行带后端算好的结论词与日期标签） */
    @GetMapping("/records")
    public ResponseResult<List<VitalRecordView>> list(
            @RequestParam(value = "days", defaultValue = "" + DEFAULT_LIST_DAYS) int days) {
        Long userId = getCurrentUserId();
        List<VitalRecord> records = vitalRecordService.listRecent(userId, days);
        List<VitalRecordView> views = new ArrayList<>(records.size());
        for (VitalRecord record : records) {
            views.add(toView(record));
        }
        return ResponseResult.success(views);
    }

    /**
     * 今日分析 —— 血压、血糖各一条（还没记过的类型不出现在结果里）。
     * <p>页面顶部那句"今天比昨天健康"/"这血压有点高"就来自这里，
     * 与 AI 口播念的是同一份文案。
     */
    @GetMapping("/analysis")
    public ResponseResult<List<VitalAnalysis>> analysis() {
        Long userId = getCurrentUserId();
        List<VitalAnalysis> result = new ArrayList<>(2);
        for (SignType type : SignType.values()) {
            VitalAnalysis analysis = vitalAnalysisService.analyze(userId, type.getCode());
            if (analysis != null) {
                result.add(analysis);
            }
        }
        return ResponseResult.success(result);
    }

    /**
     * 「给医生看」的整页小结 —— 后端返回<b>一段纯文本</b>，前端原样显示。
     * <p>不叫"导出"、不生成文件：老人不会传文件，医生也不会为了看一次血压装个 App。
     */
    @GetMapping("/doctor-summary")
    public ResponseResult<VitalDoctorSummary> doctorSummary(
            @RequestParam(value = "days", defaultValue = "" + VitalAnalysisService.DEFAULT_WINDOW_DAYS) int days) {
        Long userId = getCurrentUserId();
        return ResponseResult.success(vitalAnalysisService.buildDoctorSummary(userId, days));
    }

    // ────────────────────────── 装配视图 ──────────────────────────

    private VitalRecordView toView(VitalRecord record) {
        SignType type = SignType.fromCode(record.getSignType());
        Level level = Level.fromCode(record.getLevel());
        MeasureTiming timing = record.getMeasureTiming() == null
                ? null : MeasureTiming.fromCode(record.getMeasureTiming());
        LocalDate measuredDate = record.getRecordDate();

        return VitalRecordView.builder()
                .id(record.getId())
                .signType(record.getSignType())
                .signTypeLabel(type == null ? "" : type.getDescription())
                .systolic(record.getSystolic())
                .diastolic(record.getDiastolic())
                .pulse(record.getPulse())
                .glucose(record.getGlucose())
                .measureTimingLabel(timing == null ? null : timing.getDescription())
                .level(record.getLevel())
                .levelLabel(level == null ? "" : level.getDescription())
                .abnormal(level != null && level != Level.NORMAL)
                .measuredAt(record.getMeasuredAt())
                .recordDate(measuredDate == null ? null : measuredDate.toString())
                .dateLabel(dateLabel(measuredDate))
                .timeLabel(record.getMeasuredAt() == null ? "" : record.getMeasuredAt().format(TIME_FMT))
                .reading(reading(record))
                .source(record.getSource())
                .build();
    }

    /** 「今天 / 昨天 / 9月25日」—— 按北京时间算，"今天"的定义只有一处 */
    private static String dateLabel(LocalDate date) {
        if (date == null) {
            return "";
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        if (date.equals(today)) {
            return "今天";
        }
        if (date.equals(today.minusDays(1))) {
            return "昨天";
        }
        return date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
    }

    /**
     * 数值的可读写法。
     * <p>纯格式化，与判定无关 —— 判定只在 {@code VitalThresholds} 里。
     */
    private static String reading(VitalRecord record) {
        if (record.getSystolic() != null || record.getDiastolic() != null) {
            return (record.getSystolic() == null ? "—" : record.getSystolic())
                    + "/" + (record.getDiastolic() == null ? "—" : record.getDiastolic());
        }
        if (record.getGlucose() != null) {
            return record.getGlucose().stripTrailingZeros().toPlainString();
        }
        return "—";
    }
}
