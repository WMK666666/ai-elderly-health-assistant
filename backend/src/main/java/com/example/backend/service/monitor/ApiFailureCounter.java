package com.example.backend.service.monitor;

import com.example.backend.config.BusinessTimeZoneConfig;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.LongAdder;

/**
 * 「刚才是不是在报错」—— 失败计数（只数，不记内容）。
 *
 * <p><b>为什么只数不记</b>：完整版（把异常写到表里、页面上看明细）要动全局异常出口，
 * 还要处理脱敏、写放大、同一个异常死循环刷表。2026-10-26 与少爷商量后先做轻的一档：
 * <b>只回答"有没有在报错、报得多不多"，不回答"报的是什么"</b>。
 *
 * <p>三个数：
 * <ul>
 *   <li><b>5xx</b>：真正没接住的异常（{@code GlobalExceptionHandler} 的兜底分支）。
 *       业务拒绝（比如"无权访问"）是 4xx，不算故障，不计入。</li>
 *   <li><b>429</b>：限流拦下的请求。正常老人偶尔撞一次没事；一分钟几十次就是有人在刷。</li>
 *   <li><b>慢请求</b>：超过 3 秒才返回的请求。知识库问答本来就要几秒，所以只做规模观察，
 *       不当故障看。</li>
 * </ul>
 *
 * <p><b>代价必须说清</b>：全在内存里，<b>重启清零</b>；只看最近一小时；不记录是哪个接口出错。
 * 要查"到底哪条报错"还是得看 {@code docker logs}。
 */
@Service
public class ApiFailureCounter {

    /** 慢请求阈值：3 秒。知识库流式问答有 180 秒的连接寿命，但它不走这个拦截器（SSE 立即返回）。 */
    public static final long SLOW_THRESHOLD_MILLIS = 3_000L;

    /** 保留多久的分钟桶。比页面最多看 60 分钟多留几分钟，避免边界上算不到。 */
    private static final int KEEP_MINUTES = 65;

    /**
     * 最近失败明细留多少条（2026-10-26 少爷选的那一档：A）。
     * <p>
     * 为什么只留 50 条、只放内存：这一档要回答的是「刚才那 4 次是什么」，
     * 不是「上个月哪天xx接口炸过」。落到数据库要多一张表，还要处理三件事——
     * 某个接口死循环会疯狂写表、异常消息里可能带老人姓名手机号要脱敏、
     * 数据库本身故障时这条写入会二次失败。50 条内存环形缓冲换掉这三件事，值。
     * <p>
     * 代价必须说清：<b>重启就没了</b>，页面刷新太快会顶掉旧的。
     */
    public static final int RECENT_LIMIT = 50;

    /** 单条消息最多留多少字：异常消息里的 SQL 语句能有好几千字，不截断会把这一屏撑爆。 */
    private static final int MESSAGE_LIMIT = 240;

    private static final DateTimeFormatter MINUTE_FORMAT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter SECOND_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ConcurrentHashMap<Long, Bucket> buckets = new ConcurrentHashMap<>();

    /** 最近失败明细，最新在前。 */
    private final Deque<FailureRecord> recentFailures = new ConcurrentLinkedDeque<>();

    /**
     * 记一次真没接住的异常。
     * <p>
     * ⚠️ 参数里<b>只放路径、不放查询串</b>：查询串里可能有老人 id 之类的东西，
     * 而这里只是给开发者看"哪个接口在炸"，不需要具体是谁。
     */
    public void recordServer5xx(String method, String path, String exceptionType, String message) {
        Bucket bucket = bucketOf(System.currentTimeMillis());
        bucket.server5xx.increment();
        bucket.lastServer5xxAt = System.currentTimeMillis();
        remember(new FailureRecord(
                LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE).format(SECOND_FORMAT),
                method,
                path,
                exceptionType,
                flatten(message)));
    }

    private void remember(FailureRecord record) {
        recentFailures.addFirst(record);
        // 环形缓冲：多的从尾巴上丢（尾巴是最旧的）
        while (recentFailures.size() > RECENT_LIMIT) {
            recentFailures.pollLast();
        }
    }

    /** 异常消息压成一行、截断。换行会把页面上的表格单元格撑成好几行。 */
    private static String flatten(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        String flat = message.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= MESSAGE_LIMIT ? flat : flat.substring(0, MESSAGE_LIMIT) + "…";
    }

    public void recordRateLimited() {
        bucketOf(System.currentTimeMillis()).rateLimited.increment();
    }

    public void recordSlow(long costMillis) {
        if (costMillis >= SLOW_THRESHOLD_MILLIS) {
            bucketOf(System.currentTimeMillis()).slow.increment();
        }
    }

    /**
     * 最近 N 分钟的三个计数 + 逐分钟序列。
     *
     * @param minutes 看多少分钟，1–60，默认 30
     */
    public Map<String, Object> recent(int minutes) {
        int window = Math.max(1, Math.min(60, minutes));
        long nowMinute = currentMinute();
        trim(nowMinute - KEEP_MINUTES);

        long total5xx = 0;
        long total429 = 0;
        long totalSlow = 0;
        Long last5xxAt = null;

        List<Map<String, Object>> series = new ArrayList<>();
        for (long minute = nowMinute - window + 1; minute <= nowMinute; minute++) {
            Bucket bucket = buckets.get(minute);
            long s5xx = bucket == null ? 0 : bucket.server5xx.sum();
            long s429 = bucket == null ? 0 : bucket.rateLimited.sum();
            long slow = bucket == null ? 0 : bucket.slow.sum();
            total5xx += s5xx;
            total429 += s429;
            totalSlow += slow;
            if (bucket != null && bucket.lastServer5xxAt > 0
                    && (last5xxAt == null || bucket.lastServer5xxAt > last5xxAt)) {
                last5xxAt = bucket.lastServer5xxAt;
            }
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("minute", minuteLabel(minute));
            point.put("server5xx", s5xx);
            point.put("rateLimited", s429);
            point.put("slow", slow);
            series.add(point);
        }

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("server5xx", total5xx);
        totals.put("rateLimited", total429);
        totals.put("slow", totalSlow);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("windowMinutes", window);
        result.put("slowThresholdMs", SLOW_THRESHOLD_MILLIS);
        result.put("totals", totals);
        result.put("lastServer5xxAt", last5xxAt == null ? null : timeLabel(last5xxAt));
        result.put("series", series);
        // 最近失败明细（最新在前）。⚠️ 它跟上面的分钟桶**不是同一段时间**：
        // 桶只留一小时，明细只留 50 条 —— 报错很密时，明细可能只覆盖几分钟。
        // 两者对不上是正常的，别拿"明细条数"去校验"5xx 总数"。
        result.put("recent", new ArrayList<>(recentFailures));
        return result;
    }

    private Bucket bucketOf(long epochMillis) {
        return buckets.computeIfAbsent(epochMillis / 60_000L, ignored -> new Bucket());
    }

    /** 删掉过老的分钟桶，避免这个 Map 无限长（一小时最多 65 个键，其实很小，但不留"以为不会涨"的坑）。 */
    private void trim(long oldestKeep) {
        buckets.keySet().removeIf(minute -> minute < oldestKeep);
    }

    private long currentMinute() {
        return System.currentTimeMillis() / 60_000L;
    }

    /** 分钟号 → "22:15"，按业务时区（北京时间）显示。 */
    private String minuteLabel(long epochMinute) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(epochMinute * 60),
                        BusinessTimeZoneConfig.BUSINESS_ZONE)
                .format(MINUTE_FORMAT);
    }

    private String timeLabel(long epochMillis) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMillis),
                        BusinessTimeZoneConfig.BUSINESS_ZONE)
                .format(SECOND_FORMAT);
    }

    /**
     * 一条失败明细。字段刻意少：时间、方法、路径、异常类型、消息。
     * <p>
     * 没有请求体、没有用户 id、没有 header —— 这一档只回答「哪个接口在炸、炸的什么」，
     * 想知道"是谁在操作"应该去看业务日志，不该往监控页里塞。
     */
    public static final class FailureRecord {

        private final String at;
        private final String method;
        private final String path;
        private final String type;
        private final String message;

        FailureRecord(String at, String method, String path, String type, String message) {
            this.at = at;
            this.method = method;
            this.path = path;
            this.type = type;
            this.message = message;
        }

        public String getAt() {
            return at;
        }

        public String getMethod() {
            return method;
        }

        public String getPath() {
            return path;
        }

        public String getType() {
            return type;
        }

        public String getMessage() {
            return message;
        }
    }

    private static final class Bucket {
        private final LongAdder server5xx = new LongAdder();
        private final LongAdder rateLimited = new LongAdder();
        private final LongAdder slow = new LongAdder();
        private volatile long lastServer5xxAt;
    }
}
