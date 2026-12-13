package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.common.util.DoseSettlement;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationLogMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.MedicationWeeklyReportMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.CompletionStatsDTO;
import com.example.backend.model.dto.WeeklyReportRequest;
import com.example.backend.model.dto.WeeklyReportResponse;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationLog;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.MedicationWeeklyReport;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import com.example.backend.service.ReminderLineService;
import com.example.backend.service.WeeklyReportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 用药周报服务实现。
 *
 * <p><b>「两线分开」（少爷 2026-09-25 方案）</b>：本类算的是<b>用药日历</b>那条线
 * （{@code medication_plan}，一顿一顿）；<b>用药提醒</b>那条线（{@code elder_reminder}，
 * 一次一次）交给 {@link ReminderLineService}，两条线在响应里并排给（{@code statistics} /
 * {@code reminderStats}），谁都不并进谁 ——
 * 提醒线不只是"老人自己的嘱托"，医生开的「一包混搭药」进不了药箱、只能走提醒线，
 * 它同样承载医嘱。
 *
 * <p><b>分母口径（少爷 2026-09-25 拍板）</b>：只算<b>"结算过"</b>的顿
 * —— 判据收在 {@link DoseSettlement} 一处，{@code totalPlans} 就是它数出来的分母。
 * 从前这里是"全部行"，于是<b>数字会随时间自己涨</b>（下午吃一顿、按时率自己往上走一次），
 * 家属看到的是个活数；而且软删掉的顿仍占着分母。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeeklyReportServiceImpl implements WeeklyReportService {

    /**
     * 业务时区。周报的默认区间是「最近 7 天」、漏服判定要拿计划日期和当天比大小，
     * 而 {@code medication_plan.plan_date} 是按北京时间写的、容器却跑在 UTC ——
     * 裸用无参的 {@code LocalDate.now()} 会在北京 0:00~8:00 拿到昨天：
     * 区间整体错位一天，老人那天晚上的服药记录被挤出区间，家属看到的漏服数就变了。
     */

    private final MedicationPlanMapper medicationPlanMapper;
    private final MedicationLogMapper medicationLogMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final MedicationWeeklyReportMapper weeklyReportMapper;
    private final DeepSeekService deepSeekService;
    private final UserMapper userMapper;
    private final ReminderLineService reminderLineService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public WeeklyReportResponse generateWeeklyReport(WeeklyReportRequest request) {
        log.info("开始生成用药周报 - userId: {}, startDate: {}, endDate: {}", 
                request.getUserId(), request.getStartDate(), request.getEndDate());

        // 1. 将前端传入的 user_id (如 10001) 转换为数据库中的实际 ID (如 1)
        Long actualUserId = convertToActualUserId(request.getUserId());
        if (actualUserId == null) {
            log.warn("用户不存在 - userId: {}", request.getUserId());
            return buildEmptyReport(request.getUserId(),
                    request.getStartDate() != null ? request.getStartDate() : LocalDate.now(BUSINESS_ZONE).minusDays(6),
                    request.getEndDate() != null ? request.getEndDate() : LocalDate.now(BUSINESS_ZONE),
                    null);
        }

        // 2. 设置默认日期范围（最近7天）
        LocalDate endDate = request.getEndDate() != null ? request.getEndDate() : LocalDate.now(BUSINESS_ZONE);
        LocalDate startDate = request.getStartDate() != null ? request.getStartDate() : endDate.minusDays(6);

        // 2.5 提醒线的那组数**先算**，而不是等日历线有数据再算。
        //     理由：医生开的「一包混搭药」进不了药箱、只能走提醒线，
        //     所以完全可能"日历线一场空、提醒线却有好几次" —— 那时候周报不该说"本周暂无用药记录"，
        //     那等于把一条承载医嘱的线整条藏起来（少爷 2026-09-25 纠正过这个定性）。
        CompletionStatsDTO reminderStats = reminderLineService.summarize(actualUserId, startDate, endDate);

        // 3. 查询该用户一周内的所有用药计划
        //    ⚠️ 用 **Active** 那条（带 deleted = 0）：周报是"算率"的地方，软删的顿不能进分母。
        //    一周用药记录那个"显示"的地方才用不带 Active 的（它要留着软删行支持撤销）。
        List<MedicationPlan> weeklyPlans = medicationPlanMapper.selectUserWeeklyPlansActive(
                actualUserId, startDate, endDate);

        if (weeklyPlans.isEmpty()) {
            log.warn("该用户在指定日期范围内无用药计划 - userId: {} (actual: {})", request.getUserId(), actualUserId);
            return buildEmptyReport(request.getUserId(), startDate, endDate, reminderStats);
        }

        // 4. 获取药品信息映射
        Set<Long> drugIds = weeklyPlans.stream()
                .map(MedicationPlan::getDrugId)
                .collect(Collectors.toSet());
        Map<Long, DrugBase> drugMap = drugBaseMapper.selectBatchIds(drugIds).stream()
                .collect(Collectors.toMap(DrugBase::getId, drug -> drug));

        // 5. 获取用药记录（通过关联plan表查询指定日期范围内的记录）
        List<MedicationLog> logs = medicationLogMapper.selectList(new LambdaQueryWrapper<MedicationLog>()
                .eq(MedicationLog::getUserId, actualUserId)
                .inSql(MedicationLog::getPlanId,
                    "SELECT id FROM medication_plan WHERE user_id = " + actualUserId +
                    " AND plan_date >= '" + startDate + "' AND plan_date <= '" + endDate + "'")
        );

        Map<Long, String> planStatusMap = logs.stream()
                .collect(Collectors.toMap(MedicationLog::getPlanId, MedicationLog::getStatus, (v1, v2) -> v1));

        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        // 6. 统计总体数据
        WeeklyReportResponse.ReportStatistics statistics = calculateStatistics(weeklyPlans, planStatusMap, now);

        // 7. 按日期分组统计
        List<WeeklyReportResponse.DailySummary> dailySummaries = calculateDailySummaries(
                weeklyPlans, planStatusMap, drugMap, startDate, endDate, now);

        // 8. 计算漏服药品列表
        List<String> missedDrugs = calculateMissedDrugs(weeklyPlans, planStatusMap, drugMap, now);

        // 9. 计算最佳和最差时段
        Map<String, double[]> timeSlotStats = calculateTimeSlotStats(weeklyPlans, planStatusMap, now);
        String bestTimeSlot = findBestTimeSlot(timeSlotStats);
        String needsImprovementTimeSlot = findWorstTimeSlot(timeSlotStats);

        // 10. 生成AI总结（两条线都要提到 —— 混搭药就靠提醒那条线，漏说等于没说）
        String aiSummary = generateAISummary(statistics, reminderStats, dailySummaries, missedDrugs,
                bestTimeSlot, needsImprovementTimeSlot);

        // 11. 生成完整报告文本（用于截图展示）
        String fullReportText = generateFullReportText(statistics, reminderStats, dailySummaries,
                missedDrugs, bestTimeSlot, needsImprovementTimeSlot, aiSummary);

        // 12. 构建响应
        WeeklyReportResponse report = WeeklyReportResponse.builder()
                .reportId(UUID.randomUUID().toString())
                .generatedAt(LocalDateTime.now())
                .userId(request.getUserId())
                .startDate(startDate)
                .endDate(endDate)
                .statistics(statistics)
                .reminderStats(reminderStats)
                .dailySummaries(dailySummaries)
                .aiSummary(aiSummary)
                .missedDrugs(missedDrugs)
                .bestTimeSlot(bestTimeSlot)
                .needsImprovementTimeSlot(needsImprovementTimeSlot)
                .fullReportText(fullReportText)
                .build();

        // 13. 保存周报到数据库
        saveReportToDatabase(report, statistics, dailySummaries, missedDrugs);

        return report;
    }

    /**
     * 这一顿在"算率口径"下的结局 —— <b>本类所有统计的唯一入口</b>。
     * <p>
     * 判据本身在 {@link DoseSettlement}（周报与一周用药记录共用一把尺子）；
     * 这里只负责决定"喂给它哪个原始状态"：<b>有用药记录时以记录为准</b>（那是最贴近事实的一笔），
     * 没有就退回计划行自己的状态（系统判漏时写的是它）。两者都没有时传 {@code null} ——
     * 由 {@link DoseSettlement} 按时间判，这正是"到过点却没记录 ⇒ 漏"那条路。
     */
    private DoseSettlement.Outcome settlementOf(MedicationPlan plan,
                                                Map<Long, String> planStatusMap,
                                                LocalDateTime now) {
        String status = planStatusMap.get(plan.getId());
        if (status == null) {
            status = plan.getStatus();
        }
        return DoseSettlement.of(plan.getPlanDate(), plan.getTimeSlot(), status, now);
    }

    /**
     * 计算总体统计信息（<b>用药日历那条线</b>）。
     *
     * <p><b>分母 = 结算过的顿数</b>（{@link DoseSettlement.Outcome#settled()}），
     * 所以 {@code totalPlans} 不再是"数组长度"：软删的顿查不出来（Active 查询）、
     * 今天还没到点的那几顿也不算进来。这样按时率<b>不会随时间自己变</b>。
     *
     * <p>⚠️ <b>分子分母都不含补服</b>（{@code late_taken}）—— 补服进分母、不进分子。
     * 把它算成按时，等于把"晚了几小时"洗成"按时"，本轮堵老人端就白堵了
     * （{@code LateTakenTest} 有扳机用例钉着）。
     */
    private WeeklyReportResponse.ReportStatistics calculateStatistics(
            List<MedicationPlan> plans, Map<Long, String> planStatusMap, LocalDateTime now) {

        int takenCount = 0;
        int missedCount = 0;
        int voidCount = 0;
        int pendingCount = 0;
        int lateTakenCount = 0;

        for (MedicationPlan plan : plans) {
            switch (settlementOf(plan, planStatusMap, now)) {
                case TAKEN -> takenCount++;
                case LATE_TAKEN -> lateTakenCount++;
                case MISSED -> missedCount++;
                case NOT_YET -> pendingCount++;
                // VOID = 系统作废（改吃法时撤销的那几顿）。它既不是老人漏的、也不是老人吃的，
                // 两桶都不进，只是如实报个数出来，免得"计划里有 10 顿、报告里只看见 8 顿"。
                case VOID -> voidCount++;
            }
        }

        int settledCount = takenCount + lateTakenCount + missedCount;
        double complianceRate = settledCount > 0 ? (double) takenCount / settledCount * 100 : 0;
        long drugVarietyCount = plans.stream().map(MedicationPlan::getDrugId).distinct().count();

        return WeeklyReportResponse.ReportStatistics.builder()
                .totalPlans(settledCount)
                .takenCount(takenCount)
                .missedCount(missedCount)
                .lateTakenCount(lateTakenCount)
                .skippedCount(voidCount)
                .pendingCount(pendingCount)
                .complianceRate(Math.round(complianceRate * 100.0) / 100.0)
                .drugVarietyCount((int) drugVarietyCount)
                .build();
    }

    /**
     * 计算每日汇总。
     * <p>每行也用同一把尺子（{@link #settlementOf}）：{@code totalPlans} 是该日"结算过"的顿数。
     * 否则"本周按时率 5%"和下面七行日率会各说一套 —— 同一份报告里两个口径最容易挨骂。
     */
    private List<WeeklyReportResponse.DailySummary> calculateDailySummaries(
            List<MedicationPlan> plans, Map<Long, String> planStatusMap,
            Map<Long, DrugBase> drugMap, LocalDate startDate, LocalDate endDate, LocalDateTime now) {

        List<WeeklyReportResponse.DailySummary> summaries = new ArrayList<>();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            final LocalDate currentDate = date;
            List<MedicationPlan> dayPlans = plans.stream()
                    .filter(p -> currentDate.equals(p.getPlanDate()))
                    .collect(Collectors.toList());

            if (dayPlans.isEmpty()) {
                continue;
            }

            int settled = 0;
            int takenCount = 0;
            int missedCount = 0;
            Set<String> drugs = new HashSet<>();

            for (MedicationPlan plan : dayPlans) {
                DoseSettlement.Outcome outcome = settlementOf(plan, planStatusMap, now);
                if (outcome.settled()) {
                    settled++;
                }
                if (outcome.counted()) {
                    takenCount++;
                } else if (outcome == DoseSettlement.Outcome.MISSED) {
                    missedCount++;
                }

                DrugBase drug = drugMap.get(plan.getDrugId());
                if (drug != null) {
                    drugs.add(drug.getCommonName());
                }
            }

            double complianceRate = settled > 0 ? (double) takenCount / settled * 100 : 0;
            String dayOfWeek = getDayOfWeek(date.getDayOfWeek().getValue());

            summaries.add(WeeklyReportResponse.DailySummary.builder()
                    .date(date)
                    .dayOfWeek(dayOfWeek)
                    .totalPlans(settled)
                    .takenCount(takenCount)
                    .missedCount(missedCount)
                    .complianceRate(Math.round(complianceRate * 100.0) / 100.0)
                    .drugs(new ArrayList<>(drugs))
                    .build());
        }

        return summaries;
    }

    /**
     * 计算漏服药品列表。
     * <p>判据是"算率口径下判成漏的那几顿"，不是库里的 {@code missed} 码 ——
     * 到过点却没记录的那几顿同样是漏（{@link DoseSettlement} 里那条路）。
     */
    private List<String> calculateMissedDrugs(
            List<MedicationPlan> plans, Map<Long, String> planStatusMap,
            Map<Long, DrugBase> drugMap, LocalDateTime now) {

        return plans.stream()
                .filter(plan -> settlementOf(plan, planStatusMap, now) == DoseSettlement.Outcome.MISSED)
                .map(plan -> drugMap.get(plan.getDrugId()))
                .filter(Objects::nonNull)
                .map(DrugBase::getCommonName)
                .distinct()
                .collect(Collectors.toList());
    }

    /**
     * 计算各时段统计。
     * <p>只算结算过的顿：今天还没到点的那几顿若算进来，会让"表现最好/需改进时段"
     * 跟着一天里的时刻来回变。
     */
    private Map<String, double[]> calculateTimeSlotStats(
            List<MedicationPlan> plans, Map<Long, String> planStatusMap, LocalDateTime now) {

        Map<String, double[]> stats = new HashMap<>();

        for (MedicationPlan plan : plans) {
            DoseSettlement.Outcome outcome = settlementOf(plan, planStatusMap, now);
            if (!outcome.settled()) {
                continue;
            }
            String timeSlot = plan.getTimeSlot();

            stats.putIfAbsent(timeSlot, new double[]{0, 0}); // [total, taken]
            double[] slotStats = stats.get(timeSlot);
            slotStats[0]++;

            if (outcome.counted()) {
                slotStats[1]++;
            }
        }

        return stats;
    }

    /**
     * 找出按时服药率最高的时段
     */
    private String findBestTimeSlot(Map<String, double[]> timeSlotStats) {
        return timeSlotStats.entrySet().stream()
                .filter(entry -> entry.getValue()[0] > 0)
                .max(Comparator.comparingDouble(entry -> entry.getValue()[1] / entry.getValue()[0]))
                .map(Map.Entry::getKey)
                .map(this::getTimeSlotLabel)
                .orElse("无数据");
    }

    /**
     * 找出需要改进的时段
     */
    private String findWorstTimeSlot(Map<String, double[]> timeSlotStats) {
        return timeSlotStats.entrySet().stream()
                .filter(entry -> entry.getValue()[0] > 0)
                .min(Comparator.comparingDouble(entry -> entry.getValue()[1] / entry.getValue()[0]))
                .map(Map.Entry::getKey)
                .map(this::getTimeSlotLabel)
                .orElse("无数据");
    }

    /**
     * 生成AI总结
     */
    private String generateAISummary(WeeklyReportResponse.ReportStatistics statistics,
                                     CompletionStatsDTO reminderStats,
                                     List<WeeklyReportResponse.DailySummary> dailySummaries,
                                     List<String> missedDrugs,
                                     String bestTimeSlot,
                                     String needsImprovementTimeSlot) {

        try {
            // 构建AI提示词
            StringBuilder prompt = new StringBuilder();
            prompt.append("请根据以下用药数据生成一份简洁专业的用药周报总结（200字以内）：\n\n");
            prompt.append("【用药日历】");
            prompt.append(String.format("本周已结算%d次：按时服用%d次，补服%d次，漏服%d次，按时服药率%.1f%%\n",
                    statistics.getTotalPlans(), statistics.getTakenCount(),
                    lateTakenOf(statistics),
                    statistics.getMissedCount(), statistics.getComplianceRate()));
            // 提醒线必须写进提示词：医生开的混搭药进不了药箱、只能走这条线，
            // 总结里不提就等于家属不知道那几个疗程执行得怎么样。
            prompt.append(String.format("【用药提醒】本周应响%d次：已完成%d次，漏掉%d次，完成率%.1f%%\n",
                    reminderTotalOf(reminderStats), reminderDoneOf(reminderStats),
                    reminderMissedOf(reminderStats), reminderRateOf(reminderStats)));
            prompt.append(String.format("涉及药品种类：%d种\n", statistics.getDrugVarietyCount()));

            if (!missedDrugs.isEmpty()) {
                prompt.append(String.format("漏服药品：%s\n", String.join("、", missedDrugs)));
            }

            prompt.append(String.format("表现最好时段：%s\n", bestTimeSlot));
            prompt.append(String.format("需改进时段：%s\n\n", needsImprovementTimeSlot));

            prompt.append("请给出：\n");
            prompt.append("1. 对本周用药依从性的评价（两条线都要提到）\n");
            prompt.append("2. 针对漏服 / 漏掉的建议\n");
            prompt.append("3. 鼓励性话语\n");

            // 调用DeepSeek API生成总结
            // 注意：这里简化处理，实际应该调用deepSeekService的方法
            String aiResponse = callDeepSeekForSummary(prompt.toString());

            return aiResponse != null && !aiResponse.isEmpty()
                    ? aiResponse : getDefaultSummary(statistics, reminderStats);

        } catch (Exception e) {
            log.error("AI总结生成失败，使用默认总结", e);
            return getDefaultSummary(statistics, reminderStats);
        }
    }

    /**
     * 调用DeepSeek生成总结（简化版）
     */
    private String callDeepSeekForSummary(String prompt) {
        try {
            // 这里可以调用deepSeekService的通用方法
            // 由于DeepSeekService主要针对冲突检测，这里先返回null使用默认总结
            // 后续可以扩展DeepSeekService添加通用对话功能
            log.info("AI总结提示词：{}", prompt);
            return null; // 暂时返回null，使用默认总结
        } catch (Exception e) {
            log.error("调用DeepSeek失败", e);
            return null;
        }
    }

    /**
     * 生成默认总结
     */
    /** 补服数可能为 null（老周报的快照 JSON 里没这个字段），取数一律兜 0。 */
    private int lateTakenOf(WeeklyReportResponse.ReportStatistics statistics) {
        return statistics.getLateTakenCount() == null ? 0 : statistics.getLateTakenCount();
    }

    // 提醒线那组数同样可能缺（比如老前端 / 老快照），取数一律兜 0，别让总结整个炸掉。
    private int reminderTotalOf(CompletionStatsDTO stats) {
        return stats == null || stats.getTotalCount() == null ? 0 : stats.getTotalCount();
    }

    private int reminderDoneOf(CompletionStatsDTO stats) {
        return stats == null || stats.getDoneCount() == null ? 0 : stats.getDoneCount();
    }

    private int reminderMissedOf(CompletionStatsDTO stats) {
        return stats == null || stats.getMissedCount() == null ? 0 : stats.getMissedCount();
    }

    private double reminderRateOf(CompletionStatsDTO stats) {
        return stats == null || stats.getCompletionRate() == null ? 0.0 : stats.getCompletionRate();
    }

    private String getDefaultSummary(WeeklyReportResponse.ReportStatistics statistics,
                                     CompletionStatsDTO reminderStats) {
        StringBuilder summary = new StringBuilder();
        
        double rate = statistics.getComplianceRate();
        if (rate >= 90) {
            summary.append("【优秀】本周用药依从性非常好！继续保持规律服药的习惯。\n");
        } else if (rate >= 70) {
            summary.append("【良好】本周用药情况较好，但仍有提升空间。建议设置提醒，避免漏服。\n");
        } else if (rate >= 50) {
            summary.append("【一般】本周漏服次数较多，建议调整用药时间或使用药盒辅助。\n");
        } else {
            summary.append("【需改进】本周漏服严重，建议咨询医生调整用药方案或寻求家属协助监督。\n");
        }
        
        // 补服必须单独报一句：家属点了「老人已经补服」，按时服药率却不会涨，
        // 不说明白他会以为按钮没生效。
        if (lateTakenOf(statistics) > 0) {
            summary.append(String.format("\n另有%d次为家属确认的补服，未计入按时服药率。\n",
                    lateTakenOf(statistics)));
        }

        if (statistics.getMissedCount() > 0) {
            summary.append(String.format("\n本周共漏服%d次，建议设置手机闹钟或使用智能药盒提醒。\n", 
                    statistics.getMissedCount()));
        }

        // 提醒线单独报一句（少爷方案 §六 B）：医生开的「一包混搭药」进不了药箱、
        // 只能走这条线，不报就等于把一条承载医嘱的线整条藏起来。
        if (reminderTotalOf(reminderStats) > 0) {
            summary.append(String.format("\n【用药提醒】本周应响%d次，完成%d次，完成率%.0f%%。",
                    reminderTotalOf(reminderStats), reminderDoneOf(reminderStats),
                    reminderRateOf(reminderStats)));
            if (reminderMissedOf(reminderStats) > 0) {
                summary.append(String.format("其中%d次没有确认，请您留意。", reminderMissedOf(reminderStats)));
            }
            summary.append("\n");
        }
        
        summary.append("\n坚持规律服药是控制病情的关键，祝您健康！");
        
        return summary.toString();
    }

    /**
     * 生成完整报告文本（用于截图展示）
     */
    private String generateFullReportText(WeeklyReportResponse.ReportStatistics statistics,
                                          CompletionStatsDTO reminderStats,
                                          List<WeeklyReportResponse.DailySummary> dailySummaries,
                                          List<String> missedDrugs,
                                          String bestTimeSlot,
                                          String needsImprovementTimeSlot,
                                          String aiSummary) {
        
        StringBuilder report = new StringBuilder();
        report.append("=" .repeat(40)).append("\n");
        report.append("       AI用药周报\n");
        report.append("=" .repeat(40)).append("\n\n");
        
        // 用药日历那条线
        report.append("📅 用药日历\n");
        report.append("-".repeat(40)).append("\n");
        report.append(String.format("已结算：%d次\n", statistics.getTotalPlans()));
        report.append(String.format("按时服用：%d次\n", statistics.getTakenCount()));
        report.append(String.format("补服：%d次\n", lateTakenOf(statistics)));
        report.append(String.format("漏服：%d次\n", statistics.getMissedCount()));
        report.append(String.format("按时服药率：%.1f%%\n", statistics.getComplianceRate()));
        report.append(String.format("药品种类：%d种\n\n", statistics.getDrugVarietyCount()));

        // 用药提醒那条线（必须单列 —— 它也承载医嘱，见少爷 2026-09-25 的纠正）
        report.append("⏰ 用药提醒\n");
        report.append("-".repeat(40)).append("\n");
        report.append(String.format("应响：%d次\n", reminderTotalOf(reminderStats)));
        report.append(String.format("已完成：%d次\n", reminderDoneOf(reminderStats)));
        report.append(String.format("已漏掉：%d次\n", reminderMissedOf(reminderStats)));
        report.append(String.format("完成率：%.1f%%\n\n", reminderRateOf(reminderStats)));
        
        // 时段分析
        report.append("⏰ 时段分析\n");
        report.append("-".repeat(40)).append("\n");
        report.append(String.format("表现最好：%s\n", bestTimeSlot));
        report.append(String.format("需改进：%s\n\n", needsImprovementTimeSlot));
        
        // 漏服药品
        if (!missedDrugs.isEmpty()) {
            report.append("⚠️ 漏服药品\n");
            report.append("-".repeat(40)).append("\n");
            for (String drug : missedDrugs) {
                report.append("• ").append(drug).append("\n");
            }
            report.append("\n");
        }
        
        // 每日详情
        report.append("📅 每日详情（用药日历）\n");
        report.append("-".repeat(40)).append("\n");
        for (WeeklyReportResponse.DailySummary daily : dailySummaries) {
            report.append(String.format("%s (%s): %d/%d次 (%.0f%%)\n",
                    daily.getDate(), daily.getDayOfWeek(), 
                    daily.getTakenCount(), daily.getTotalPlans(),
                    daily.getComplianceRate()));
        }
        report.append("\n");
        
        // AI建议
        report.append("💡 AI建议\n");
        report.append("-".repeat(40)).append("\n");
        report.append(aiSummary);
        report.append("\n\n");
        
        report.append("=" .repeat(40)).append("\n");
        report.append("数据来源：安芯守护\n");
        report.append("生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
        report.append("=" .repeat(40));
        
        return report.toString();
    }

    /**
     * 构建空报告（这一周日历线一场空）。
     *
     * <p>⚠️ <b>提醒线照样要带上</b>：医生开的混搭药只能走提醒线，所以
     * "日历线空"不等于"这一周什么都没发生"。这时候的文案要分两种，
     * 不能一律说"本周暂无用药记录" —— 那会把提醒线那几次一起说没了。
     */
    private WeeklyReportResponse buildEmptyReport(Long userId, LocalDate startDate, LocalDate endDate,
                                                  CompletionStatsDTO reminderStats) {
        WeeklyReportResponse.ReportStatistics emptyStats = WeeklyReportResponse.ReportStatistics.builder()
                .totalPlans(0)
                .takenCount(0)
                .missedCount(0)
                .lateTakenCount(0)
                .skippedCount(0)
                .pendingCount(0)
                .complianceRate(0.0)
                .drugVarietyCount(0)
                .build();

        boolean hasReminderLine = reminderTotalOf(reminderStats) > 0;
        String summary = hasReminderLine
                ? String.format("本周用药日历上暂无记录；用药提醒应响%d次、完成%d次。", 
                        reminderTotalOf(reminderStats), reminderDoneOf(reminderStats))
                : "本周暂无用药记录，请先在药箱中添加药品并设置用药计划。";

        return WeeklyReportResponse.builder()
                .reportId(UUID.randomUUID().toString())
                .generatedAt(LocalDateTime.now())
                .userId(userId)
                .startDate(startDate)
                .endDate(endDate)
                .statistics(emptyStats)
                .reminderStats(reminderStats)
                .dailySummaries(new ArrayList<>())
                .aiSummary(summary)
                .missedDrugs(new ArrayList<>())
                .bestTimeSlot("无数据")
                .needsImprovementTimeSlot("无数据")
                .fullReportText(summary)
                .build();
    }

    /**
     * 将前端传入的 user_id (如 10001) 转换为数据库中的实际 ID (如 1)
     */
    private Long convertToActualUserId(Long userId) {
        if (userId == null) {
            return null;
        }
        
        LambdaQueryWrapper<SysUser> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(wrapper);
        
        return user != null ? user.getId() : null;
    }

    /**
     * 获取星期几的中文表示
     */
    private String getDayOfWeek(int dayOfWeek) {
        String[] days = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        return days[dayOfWeek];
    }

    /**
     * 获取时段的中文标签
     */
    private String getTimeSlotLabel(String timeSlot) {
        return switch (timeSlot) {
            case "morning" -> "早上";
            case "noon" -> "中午";
            case "afternoon" -> "下午";
            case "evening" -> "晚上";
            case "before_bed" -> "睡前";
            case "night" -> "睡前";
            default -> timeSlot;
        };
    }

    /**
     * 保存周报到数据库
     * <p>
     * ⚠️ 这里存的 {@code total_plans} 是<b>「结算过的顿数」</b>（新口径的分母），
     * 不再是"查出来的行数" —— 读这张表的报表要按新口径理解它。
     * 提醒线那组数<b>不落这张表</b>（它没有对应列）：{@code /api/weekly-report/latest}
     * 是每次重新算的，所以不会出现"读回来的报告少一条线"。
     */
    @Transactional(rollbackFor = Exception.class)
    private void saveReportToDatabase(
            WeeklyReportResponse report,
            WeeklyReportResponse.ReportStatistics statistics,
            List<WeeklyReportResponse.DailySummary> dailySummaries,
            List<String> missedDrugs) {
        
        try {
            MedicationWeeklyReport entity = new MedicationWeeklyReport();
            entity.setReportId(report.getReportId());
            entity.setUserId(report.getUserId());
            entity.setStartDate(report.getStartDate());
            entity.setEndDate(report.getEndDate());
            
            // JSON字段序列化 - 需要将LocalDate转换为字符串
            ObjectMapper jsonMapper = new ObjectMapper();
            jsonMapper.registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
            
            entity.setStatisticsJson(jsonMapper.writeValueAsString(statistics));
            entity.setDailySummariesJson(jsonMapper.writeValueAsString(dailySummaries));
            entity.setMissedDrugsJson(jsonMapper.writeValueAsString(missedDrugs));
            
            // AI生成内容
            entity.setAiSummary(report.getAiSummary());
            entity.setFullReportText(report.getFullReportText());
            
            // 关键指标（冗余字段）
            entity.setTotalPlans(statistics.getTotalPlans());
            entity.setTakenCount(statistics.getTakenCount());
            entity.setMissedCount(statistics.getMissedCount());
            entity.setLateTakenCount(lateTakenOf(statistics));
            entity.setSkippedCount(statistics.getSkippedCount());
            entity.setComplianceRate(java.math.BigDecimal.valueOf(statistics.getComplianceRate()));
            entity.setDrugVarietyCount(statistics.getDrugVarietyCount());
            
            // 时段分析
            entity.setBestTimeSlot(report.getBestTimeSlot());
            entity.setNeedsImprovementTimeSlot(report.getNeedsImprovementTimeSlot());
            
            // 时间戳
            entity.setGeneratedAt(report.getGeneratedAt());
            
            // 插入数据库
            weeklyReportMapper.insert(entity);
            
            log.info("用药周报已保存到数据库 - reportId: {}, userId: {}", 
                    report.getReportId(), report.getUserId());
            
        } catch (Exception e) {
            log.error("保存用药周报到数据库失败 - reportId: {}", report.getReportId(), e);
            // 不抛出异常，避免影响主流程
        }
    }
}
