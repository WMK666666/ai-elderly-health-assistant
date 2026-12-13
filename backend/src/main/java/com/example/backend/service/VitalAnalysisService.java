package com.example.backend.service;

import com.example.backend.common.util.UserDiseaseFlags;
import com.example.backend.common.util.VitalAgeBand;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.dto.VitalDoctorSummary;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.VitalRecord;
import com.example.backend.model.entity.VitalRecord.Level;
import com.example.backend.model.entity.VitalRecord.MeasureTiming;
import com.example.backend.model.entity.VitalRecord.SignType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 体征数据的<b>对比分析</b>与<b>话术生成</b>。
 *
 * <p>这个类承担两件事，且都是刻意的：
 * <ol>
 *   <li><b>和昨天比、和这一周比</b> —— 一周用<b>中位数</b>（2026-09-27 少爷拍板）。
 *       老人血压偶尔测一次 170 很常见（紧张、刚走完路），用均值会被一次异常整个拉偏，
 *       于是"这一周还不错"这种结论可能被一次偶然的高值毁掉；中位数取"排中间那个"，不受极端值影响。
 *       例：这一周 7 次是 130/80、132/82、128/78、134/84、130/80、170/100、131/81 ——
 *       <b>均值 136/84（看着偏高）</b>，<b>中位数 131/81（正常）</b>。</li>
 *   <li><b>产出唯一一份文案</b> —— 模块页面显示的文字与 AI 口播念的是<b>同一份</b>
 *       （见 {@link VitalAnalysis#getSpokenText()}）。前端不许自己拼。</li>
 * </ol>
 *
 * <p>⚠️ <b>三条红线</b>（写进话术时不许越）：
 * ① 不下诊断（不说"你这是高血压"）；
 * ② 不让他自己调药（不说"降压药加半片"）—— 那是医生的活，出了事是我们担；
 * ③ 不说他不知道怎么做的建议（"注意休息""保持心态平和"等于没说）。
 * 每条建议必须是<b>今天就能做、且不用问人</b>的动作。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VitalAnalysisService {

    private final VitalRecordService vitalRecordService;
    private final UserAgeResolver userAgeResolver;
    private final UserMapper userMapper;

    /** 页面列表与对比默认看最近 7 天 */
    public static final int DEFAULT_WINDOW_DAYS = 7;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("M月d日");

    /**
     * 分析某一个体征类型（血压或血糖）。
     *
     * @return 该类型还没记过任何数据时返回 {@code null}（页面显示空态，AI 也不要编数字）
     */
    public VitalAnalysis analyze(Long userId, String signType) {
        VitalRecord latest = vitalRecordService.findLatest(userId, signType);
        if (latest == null) {
            return null;
        }

        SysUser user = userMapper.selectById(userId);
        Integer age = userAgeResolver.currentAge(user);
        VitalAgeBand band = VitalAgeBand.of(age);
        boolean diabetic = UserDiseaseFlags.hasDiabetes(user);

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        VitalRecord yesterday = vitalRecordService.findByDate(userId, signType, today.minusDays(1));
        List<VitalRecord> week = vitalRecordService.listByTypeAndRange(
                userId, signType, today.minusDays(DEFAULT_WINDOW_DAYS - 1L), today);

        SignType type = SignType.fromCode(signType);
        boolean isBp = type == SignType.BLOOD_PRESSURE;

        Level level = latest.getLevel() == null ? Level.NORMAL : Level.fromCode(latest.getLevel());
        if (level == null) {
            level = Level.NORMAL;
        }

        String latestText = isBp
                ? bpText(latest.getSystolic(), latest.getDiastolic())
                : decimalText(latest.getGlucose());
        String yesterdayText = yesterday == null ? null
                : (isBp ? bpText(yesterday.getSystolic(), yesterday.getDiastolic())
                        : decimalText(yesterday.getGlucose()));

        // 中位数（一周）
        String medianText = isBp
                ? bpText(medianInt(week, VitalRecord::getSystolic), medianInt(week, VitalRecord::getDiastolic))
                : decimalText(medianDecimal(week));

        int abnormalCount = (int) week.stream()
                .filter(r -> r.getLevel() != null && !Level.NORMAL.getCode().equals(r.getLevel()))
                .count();

        // 与昨天比 —— 两边都没数据就没法比（improvedVsYesterday = null）
        Boolean improved = null;
        if (yesterday != null) {
            improved = isImprovement(level, levelOf(yesterday),
                    isBp ? valueOf(latest.getSystolic()) : valueOf(latest.getGlucose()),
                    isBp ? valueOf(yesterday.getSystolic()) : valueOf(yesterday.getGlucose()));
        }

        String summary;
        String advice;
        if (level != Level.NORMAL) {
            // 异常优先：先把该做的事说清楚，别让"比昨天好一点"冲淡提醒
            summary = level.getDescription() + compareSuffix(improved, isBp);
            advice = abnormalAdvice(level, diabetic, isBp);
        } else if (Boolean.TRUE.equals(improved)) {
            summary = "今天比昨天健康";
            advice = String.format("今天的%s是 %s，比昨天的 %s 降下来了。这样挺好，接着保持。",
                    typeLabel(type), latestText, yesterdayText);
        } else if (medianText != null && isAboveMedian(latest, week, isBp)) {
            // 今天正常，但比这一周的中位数高 —— 说"稳"就不诚实了
            summary = "今天比这一周高一点";
            advice = String.format("这一周您的%s中位数是 %s，今天 %s。这几天吃得清淡点，盐少放，连着量几天看看。",
                    typeLabel(type), medianText, latestText);
        } else if (medianText != null) {
            summary = "一直挺稳的";
            advice = String.format("这一周您的%s中位数是 %s，今天 %s，一直挺稳的。继续保持这个状态。",
                    typeLabel(type), medianText, latestText);
        } else {
            summary = "正常";
            advice = String.format("今天的%s是 %s，正常。", typeLabel(type), latestText);
        }

        String spoken = buildSpoken(summary, advice);

        return VitalAnalysis.builder()
                .signType(signType)
                .signTypeLabel(typeLabel(type))
                .systolic(latest.getSystolic())
                .diastolic(latest.getDiastolic())
                .pulse(latest.getPulse())
                .glucose(latest.getGlucose())
                .measureTimingLabel(timingLabel(latest.getMeasureTiming()))
                .measuredAt(latest.getMeasuredAt())
                .level(level.getCode())
                .levelLabel(level.getDescription())
                .levelAgeBand(band.getCode())
                .levelAgeBandLabel(band.getDescription())
                .diabetic(diabetic)
                .age(age)
                .latestText(latestText)
                .yesterdayText(yesterdayText)
                .improvedVsYesterday(improved)
                .weeklyMedianText(medianText)
                .weeklyCount(week.size())
                .weeklyAbnormalCount(abnormalCount)
                .summary(summary)
                .advice(advice)
                .spokenText(spoken)
                .build();
    }

    /**
     * 异常时给老人的话术 —— <b>本项目的唯一一份异常话术</b>。
     *
     * <p>⚠️ 语音链路的"当场提醒"与页面上的建议<b>都调这里</b>。两处各写一份的话，
     * 迟早出现"语音说有点高、页面说正常"。
     *
     * @param level    判定结果（{@link Level#NORMAL} 时调用方不该调本方法）
     * @param diabetic 有没有糖尿病 —— 血糖偏高时两种说法<b>语义不同</b>：
     *                 没糖尿病的人血糖高是"可能要查病"，有糖尿病的人是"今天控得不够好"。
     *                 用同一句话，一句吓人、一句没用。
     * @param isBp     true = 血压，false = 血糖
     */
    public String abnormalAdvice(Level level, boolean diabetic, boolean isBp) {
        if (isBp) {
            return switch (level) {
                case LOW -> "这血压有点低，先坐下歇会儿，喝点水，再量一次；不舒服就给家里人打电话。";
                case HIGH -> "这血压有点高，歇会儿再量一次；不舒服就给家里人打电话。";
                case CRITICAL -> "这血压高得有点多，先别动，坐着歇一会儿再量一次；"
                        + "头晕、心慌、胸闷就给家里人打电话，严重就直接打 120。";
                default -> "";
            };
        }
        return switch (level) {
            case LOW -> "这血糖有点低，先吃两块糖或者喝口甜的，坐一会儿再量一次；不舒服就给家里人打电话。";
            case HIGH, CRITICAL -> diabetic
                    ? "这血糖比目标高一点，今天主食少吃两口、菜多吃点，歇会儿再量一次。"
                    : "这血糖有点高，歇会儿再量一次；要是连着几天都这样，去医院查一下。";
            // NORMAL 不该走到这里（调用方判过），留空串兜底，避免 switch 不穷尽编译失败。
            case NORMAL -> "";
        };
    }

    /**
     * 给医生看的小结 —— <b>一段纯文本</b>，前端原样显示（不加工、不重排）。
     *
     * <p>这一屏是为<b>诊室那一刻</b>设计的：老人坐在医生对面，掏手机、点一下、把屏幕递过去。
     * 所以不叫"导出"、不生成文件 —— 老人不会传文件，医生也不会为了看一次血压装个 App。
     * <p>⚠️ 必须写明<b>用的哪一档标准</b>，否则医生不知道这份判断是按什么口径给的。
     */
    public VitalDoctorSummary buildDoctorSummary(Long userId, int days) {
        SysUser user = userMapper.selectById(userId);
        Integer age = userAgeResolver.currentAge(user);
        VitalAgeBand band = VitalAgeBand.of(age);
        boolean diabetic = UserDiseaseFlags.hasDiabetes(user);

        LocalDate to = LocalDate.now(BUSINESS_ZONE);
        LocalDate from = to.minusDays(Math.max(days, 1) - 1L);

        StringBuilder sb = new StringBuilder();
        String name = user != null && user.getRealName() != null && !user.getRealName().isBlank()
                ? user.getRealName() : "老人";
        sb.append("【").append(name).append(" 健康记录小结】\n");
        sb.append("年龄：").append(age == null ? "未填写" : age + " 岁")
                .append("　（判定标准：").append(band.getDescription()).append("档")
                .append(diabetic ? "；有糖尿病，按糖尿病目标判）" : "）").append("\n");
        sb.append("统计区间：").append(from).append(" ~ ").append(to).append("\n");

        List<VitalAnalysis> analyses = new ArrayList<>();
        for (SignType type : SignType.values()) {
            VitalAnalysis a = analyze(userId, type.getCode());
            if (a != null) {
                analyses.add(a);
            }
        }

        if (analyses.isEmpty()) {
            sb.append("\n这段时间没有测量记录。\n");
        }
        for (VitalAnalysis a : analyses) {
            sb.append("\n").append(a.getSignTypeLabel()).append("　共 ").append(a.getWeeklyCount()).append(" 次");
            sb.append("　异常 ").append(a.getWeeklyAbnormalCount()).append(" 次");
            if (a.getWeeklyMedianText() != null) {
                sb.append("　中位数 ").append(a.getWeeklyMedianText());
            }
            sb.append("\n");
        }
        for (VitalAnalysis a : analyses) {
            sb.append("\n最近一次：")
                    .append(a.getMeasuredAt() == null ? "" : a.getMeasuredAt().format(DateTimeFormatter.ofPattern("M月d日 HH:mm")))
                    .append("　").append(a.getSignTypeLabel()).append(" ").append(a.getLatestText())
                    .append("　").append(a.getLevelLabel());
            break;
        }
        sb.append("\n");

        return VitalDoctorSummary.builder()
                .text(sb.toString())
                .age(age)
                .ageBandLabel(band.getDescription())
                .diabetic(diabetic)
                .from(from)
                .to(to)
                .build();
    }

    // ────────────────────────── 内部：差值方向 ──────────────────────────

    /**
     * 今天比"参考"那一次是变好还是变差。
     *
     * <p>判据顺序：<b>先比档次，档次相同再比数值</b>。
     * <ul>
     *   <li>今天正常、参考异常 ⇒ 变好；今天异常、参考正常 ⇒ 变差；</li>
     *   <li>档次相同：{@code low} 时"升上来"才是变好，其余（正常/偏高）"降下来"是变好。</li>
     * </ul>
     */
    private static boolean isImprovement(Level todayLevel, Level refLevel, double todayValue, double refValue) {
        if (todayLevel == Level.NORMAL && refLevel != Level.NORMAL) {
            return true;
        }
        if (todayLevel != Level.NORMAL && refLevel == Level.NORMAL) {
            return false;
        }
        if (todayLevel == Level.LOW) {
            return todayValue > refValue;
        }
        return todayValue < refValue;
    }

    /** 今天的最新值是否高于这一周的中位数（血压用收缩压代表） */
    private static boolean isAboveMedian(VitalRecord latest, List<VitalRecord> week, boolean isBp) {
        if (week.isEmpty()) {
            return false;
        }
        if (isBp) {
            Integer median = medianInt(week, VitalRecord::getSystolic);
            return median != null && latest.getSystolic() != null && latest.getSystolic() > median;
        }
        BigDecimal median = medianDecimal(week);
        return median != null && latest.getGlucose() != null
                && latest.getGlucose().compareTo(median) > 0;
    }

    private static String compareSuffix(Boolean improved, boolean isBp) {
        if (improved == null) {
            return "";
        }
        // 异常那档只补一句方向，别抢走话术的注意力
        return improved ? "（比昨天好一点）" : "（比昨天高一点）";
    }

    // ────────────────────────── 内部：中位数 ──────────────────────────

    /** 整数列的中位数（偶数个取中间两个的平均后四舍五入） */
    private static Integer medianInt(List<VitalRecord> records,
                                     java.util.function.Function<VitalRecord, Integer> getter) {
        List<Integer> values = records.stream().map(getter).filter(java.util.Objects::nonNull).sorted().toList();
        if (values.isEmpty()) {
            return null;
        }
        int size = values.size();
        if (size % 2 == 1) {
            return values.get(size / 2);
        }
        return (int) Math.round((values.get(size / 2 - 1) + values.get(size / 2)) / 2.0);
    }

    /** 血糖列的中位数（保留 1 位小数） */
    private static BigDecimal medianDecimal(List<VitalRecord> records) {
        List<BigDecimal> values = records.stream()
                .map(VitalRecord::getGlucose)
                .filter(java.util.Objects::nonNull)
                .sorted(Comparator.naturalOrder())
                .toList();
        if (values.isEmpty()) {
            return null;
        }
        int size = values.size();
        if (size % 2 == 1) {
            return values.get(size / 2).setScale(1, RoundingMode.HALF_UP);
        }
        return values.get(size / 2 - 1).add(values.get(size / 2))
                .divide(BigDecimal.valueOf(2), 1, RoundingMode.HALF_UP);
    }

    // ────────────────────────── 内部：小工具 ──────────────────────────

    private static Level levelOf(VitalRecord record) {
        Level level = record.getLevel() == null ? null : Level.fromCode(record.getLevel());
        return level == null ? Level.NORMAL : level;
    }

    private static double valueOf(Integer value) {
        return value == null ? 0 : value;
    }

    private static double valueOf(BigDecimal value) {
        return value == null ? 0 : value.doubleValue();
    }

    private static String bpText(Integer systolic, Integer diastolic) {
        if (systolic == null && diastolic == null) {
            return "—";
        }
        return (systolic == null ? "—" : systolic) + "/" + (diastolic == null ? "—" : diastolic);
    }

    private static String decimalText(BigDecimal value) {
        return value == null ? "—" : value.stripTrailingZeros().toPlainString();
    }

    private static String typeLabel(SignType type) {
        return type == null ? "指标" : type.getDescription();
    }

    private static String timingLabel(String timingCode) {
        MeasureTiming timing = timingCode == null ? null : MeasureTiming.fromCode(timingCode);
        return timing == null ? null : timing.getDescription();
    }

    /** AI 念的整段话 = 结论 + 停顿 + 建议（中间的逗号让 TTS 有自然停顿） */
    private static String buildSpoken(String summary, String advice) {
        if (advice == null || advice.isBlank()) {
            return summary;
        }
        return summary + "。" + advice;
    }
}
