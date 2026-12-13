package com.example.backend.service.monitor;

import com.example.backend.config.BusinessTimeZoneConfig;
import com.example.backend.mapper.AiUsageLogMapper;
import com.example.backend.mapper.AiUsageQueryMapper;
import com.example.backend.model.dto.monitor.UsageAggregateRow;
import com.example.backend.model.entity.AiUsageLog;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 监控页的数据组装：把「天/小时/入口/通道」四维聚合切成页面要的五种视图。
 * <p>
 * 所有时间界都按 {@link BusinessTimeZoneConfig#BUSINESS_ZONE}（北京时间）算，
 * 不交给数据库的 {@code CURDATE()} —— 容器是 UTC，差 8 小时。
 * <p>
 * 返回 {@code Map} 而不是 DTO：这些字段是给页面看的、会随页面一起改，
 * 用 DTO 的话每加一个指标要同时改实体、DTO、序列化三处，收益不抵成本。
 * 代价是没有编译期约束 —— 改字段名要自己 grep 前端。
 */
@Service
public class UsageQueryService {

    /** 页面最多往回看几天。与保留天数一致：更早的数据已经被清掉了，查了也是空。 */
    private static final int MAX_TREND_DAYS = 7;

    private final AiUsageLogMapper logMapper;
    private final AiUsageQueryMapper queryMapper;

    public UsageQueryService(AiUsageLogMapper logMapper, AiUsageQueryMapper queryMapper) {
        this.logMapper = logMapper;
        this.queryMapper = queryMapper;
    }

    /**
     * 今日汇总 + 最近 N 天趋势。
     *
     * @param days 趋势天数（1–7），超出范围会被夹到边界
     */
    public Map<String, Object> summary(int days) {
        int span = Math.max(1, Math.min(days, MAX_TREND_DAYS));
        LocalDate today = LocalDate.now(BusinessTimeZoneConfig.BUSINESS_ZONE);
        // 趋势从 (今天 - span + 1) 的 0 点起算，保证"7 天"是含今天在内的 7 个自然日
        LocalDateTime from = today.minusDays(span - 1L).atStartOfDay();

        List<UsageAggregateRow> rows = queryMapper.aggregateSince(from);

        Totals todayTotals = new Totals();
        Map<String, Totals> byEntry = new LinkedHashMap<>();
        Map<String, Totals> byProvider = new LinkedHashMap<>();
        Totals[] byHour = new Totals[24];
        Map<String, Totals> byDay = new LinkedHashMap<>();
        for (int i = 0; i < 24; i++) {
            byHour[i] = new Totals();
        }

        String todayKey = today.toString();
        for (UsageAggregateRow row : rows) {
            if (row.getDayKey() == null) {
                continue;
            }
            boolean peak = DeepSeekPricing.isPeak(
                    LocalDate.parse(row.getDayKey()).atTime(safeHour(row), 0));
            String provider = row.getProvider() == null ? "unknown" : row.getProvider();
            // 规则层直接作答、以及本地 Ollama，都不产生费用
            boolean billable = "deepseek".equals(provider);

            byDay.computeIfAbsent(row.getDayKey(), key -> new Totals())
                    .add(row, peak, billable);
            if (!todayKey.equals(row.getDayKey())) {
                continue;
            }
            todayTotals.add(row, peak, billable);
            byEntry.computeIfAbsent(row.getEntry() == null ? "other" : row.getEntry(),
                    key -> new Totals()).add(row, peak, billable);
            byProvider.computeIfAbsent(provider, key -> new Totals()).add(row, peak, billable);
            byHour[safeHour(row)].add(row, peak, billable);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", todayKey);
        result.put("now", LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                .withNano(0).toString().replace('T', ' '));
        result.put("today", todayTotals.toMap());
        result.put("entries", toSortedList(byEntry, "entry"));
        result.put("providers", toSortedList(byProvider, "provider"));
        result.put("hours", hourBuckets(byHour));
        result.put("days", dayBuckets(byDay, today, span));
        result.put("pricing", pricing());
        return result;
    }

    /** 最近若干条明细，最新在前。 */
    public List<Map<String, Object>> recent(int limit) {
        int size = Math.max(1, Math.min(limit, 100));
        List<AiUsageLog> rows = logMapper.selectList(new LambdaQueryWrapper<AiUsageLog>()
                .orderByDesc(AiUsageLog::getId)
                .last("LIMIT " + size));

        List<Map<String, Object>> list = new ArrayList<>(rows.size());
        for (AiUsageLog row : rows) {
            boolean billable = "deepseek".equals(row.getProvider());
            boolean peak = DeepSeekPricing.isPeak(row.getCreatedAt());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getId());
            // 不给 userId 原值：这个页面暂时不做登录校验，原值等于把"谁在用"摊在公网上
            item.put("userId", row.getUserId() == null ? null : maskUserId(row.getUserId()));
            item.put("entry", row.getEntry());
            item.put("provider", row.getProvider());
            item.put("model", row.getModel());
            item.put("promptTokens", row.getPromptTokens());
            item.put("cachedTokens", row.getCachedTokens());
            item.put("completionTokens", row.getCompletionTokens());
            item.put("totalTokens", row.getTotalTokens());
            item.put("latencyMs", row.getLatencyMs());
            item.put("success", row.getSuccess() != null && row.getSuccess() == 1);
            item.put("estimated", row.getEstimated() != null && row.getEstimated() == 1);
            item.put("peak", peak);
            item.put("costCny", billable
                    ? DeepSeekPricing.cost(safe(row.getPromptTokens()), safe(row.getCachedTokens()),
                    safe(row.getCompletionTokens()), peak)
                    : 0d);
            item.put("createdAt", row.getCreatedAt() == null ? null
                    : row.getCreatedAt().toString().replace('T', ' '));
            list.add(item);
        }
        return list;
    }

    private static int safeHour(UsageAggregateRow row) {
        Integer hour = row.getHourKey();
        if (hour == null) {
            return 0;
        }
        return Math.max(0, Math.min(hour, 23));
    }

    private static int safe(Integer value) {
        return value == null ? 0 : value;
    }

    /** 只露一个尾号：既能区分"这是两个人"，又不至于把账号画像交出去。 */
    private static String maskUserId(Long userId) {
        String text = String.valueOf(userId);
        return text.length() <= 1 ? "U*" : "U*" + text.substring(text.length() - 1);
    }

    private static List<Map<String, Object>> toSortedList(Map<String, Totals> source, String keyName) {
        List<Map<String, Object>> list = new ArrayList<>(source.size());
        source.forEach((key, totals) -> {
            Map<String, Object> item = totals.toMap();
            item.put(keyName, key);
            list.add(item);
        });
        // 按 token 降序：页面第一眼要看见"谁最贵"，而不是按字母排
        list.sort(Comparator.comparingLong(
                (Map<String, Object> item) -> (Long) item.get("totalTokens")).reversed());
        return list;
    }

    private static List<Map<String, Object>> hourBuckets(Totals[] byHour) {
        List<Map<String, Object>> list = new ArrayList<>(24);
        for (int hour = 0; hour < 24; hour++) {
            Map<String, Object> item = byHour[hour].toMap();
            item.put("hour", hour);
            list.add(item);
        }
        return list;
    }

    /** 补齐没有数据的那几天：趋势图上缺一格会被读成"那天是 0"，但其实可能是那天没开门。 */
    private static List<Map<String, Object>> dayBuckets(Map<String, Totals> byDay,
                                                       LocalDate today, int span) {
        List<Map<String, Object>> list = new ArrayList<>(span);
        for (int i = span - 1; i >= 0; i--) {
            String key = today.minusDays(i).toString();
            Totals totals = byDay.getOrDefault(key, new Totals());
            Map<String, Object> item = totals.toMap();
            item.put("date", key);
            list.add(item);
        }
        return list;
    }

    /** 把价格表原样带给前端：页面上要显示"按哪一版价格算的"，不能只给一个钱数。 */
    private static Map<String, Object> pricing() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("model", "deepseek-flash");
        map.put("currency", "CNY");
        map.put("unit", "per 1M tokens");
        map.put("inputCacheHitIdle", DeepSeekPricing.INPUT_CACHE_HIT_IDLE);
        map.put("inputCacheHitPeak", DeepSeekPricing.INPUT_CACHE_HIT_PEAK);
        map.put("inputCacheMissIdle", DeepSeekPricing.INPUT_CACHE_MISS_IDLE);
        map.put("inputCacheMissPeak", DeepSeekPricing.INPUT_CACHE_MISS_PEAK);
        map.put("outputIdle", DeepSeekPricing.OUTPUT_IDLE);
        map.put("outputPeak", DeepSeekPricing.OUTPUT_PEAK);
        map.put("peakHours", "周一至周五 09:00-12:00、14:00-18:00（北京时间）");
        map.put("quotedOn", DeepSeekPricing.QUOTED_ON);
        map.put("sourceUrl", DeepSeekPricing.SOURCE_URL);
        map.put("note", "不校正法定节假日；本地 Ollama 与规则层直接作答不计费");
        return map;
    }

    /** 一个可累加的计数器。合并四维聚合行时全靠它。 */
    private static final class Totals {
        private long requests;
        private long modelCalls;
        private long failures;
        private long estimatedRows;
        private long promptTokens;
        private long cachedTokens;
        private long completionTokens;
        private double cost;

        private void add(UsageAggregateRow row, boolean peak, boolean billable) {
            long count = row.getCnt() == null ? 0 : row.getCnt();
            long prompt = row.getPromptSum() == null ? 0 : row.getPromptSum();
            long cached = row.getCachedSum() == null ? 0 : row.getCachedSum();
            long completion = row.getCompletionSum() == null ? 0 : row.getCompletionSum();
            requests += count;
            if (row.getProvider() != null && !"rule".equals(row.getProvider())) {
                modelCalls += count;
            }
            failures += row.getFailCnt() == null ? 0 : row.getFailCnt();
            estimatedRows += row.getEstCnt() == null ? 0 : row.getEstCnt();
            promptTokens += prompt;
            cachedTokens += cached;
            completionTokens += completion;
            if (billable) {
                cost += DeepSeekPricing.cost((int) Math.min(prompt, Integer.MAX_VALUE),
                        (int) Math.min(cached, Integer.MAX_VALUE),
                        (int) Math.min(completion, Integer.MAX_VALUE), peak);
            }
        }

        private Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("requests", requests);
            map.put("modelCalls", modelCalls);
            map.put("failures", failures);
            map.put("estimatedRows", estimatedRows);
            map.put("promptTokens", promptTokens);
            map.put("cachedTokens", cachedTokens);
            map.put("completionTokens", completionTokens);
            // cached 是 prompt 的子集，不能加进去
            map.put("totalTokens", promptTokens + completionTokens);
            map.put("costCny", round4(cost));
            return map;
        }

        /** 保留 4 位小数：一次问答通常不到 1 分钱，2 位会全变成 0.00。 */
        private static double round4(double value) {
            return Math.round(value * 10000d) / 10000d;
        }
    }
}
