package com.example.backend.service.monitor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.config.BusinessTimeZoneConfig;
import com.example.backend.mapper.AiBalanceSnapshotMapper;
import com.example.backend.mapper.AiUsageQueryMapper;
import com.example.backend.model.dto.monitor.UsageAggregateRow;
import com.example.backend.model.entity.AiBalanceSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用官方余额给"我们算的费用"对账。
 * <p>
 * <b>为什么这么绕：</b> DeepSeek 没有"按次返回费用"的接口，账单只能看控制台。
 * 但它有一个 {@code GET /user/balance}，而<b>余额的减少量就是真实扣费</b>。
 * 这条口径天然吸收了所有我们猜不准的东西：法定节假日档位、缓存命中判定、
 * 以及"同一个 key 在别处也用过"这种靠代码永远看不见的消费。
 * <p>
 * <b>这个方法有个硬限制，必须说清楚：官方余额只精确到分（0.01 元）。</b>
 * 我们这个项目一次问答大约 0.002 元，也就是说要攒五次才在余额上体现一分钱。
 * 所以"实扣"在小额窗口里永远是 0.00 或 0.01，拿它算偏差率会得到 ±50% 甚至 100% 的假信号。
 * 页面上的处理：实扣不足 5 分钱时，偏差率标成"样本太小"，只给数字不给结论。
 */
@Service
public class DeepSeekBalanceService {

    private static final Logger logger = LoggerFactory.getLogger(DeepSeekBalanceService.class);

    /** 对账窗口。24 小时既能覆盖"今天花了多少"，也不至于把上个月的充值搅进来。 */
    private static final int WINDOW_HOURS = 24;

    /** 实扣低于这个数（元）时，分币精度不足以判断偏差，页面标"样本太小"。 */
    private static final BigDecimal RELIABLE_THRESHOLD = new BigDecimal("0.05");

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final AiBalanceSnapshotMapper balanceMapper;
    private final AiUsageQueryMapper usageQueryMapper;

    @Value("${deepseek.api-url:https://api.deepseek.com/v1}")
    private String apiUrl;

    @Value("${deepseek.api-key:}")
    private String apiKey;

    public DeepSeekBalanceService(@Qualifier("aiRestTemplate") RestTemplate restTemplate,
                                  ObjectMapper objectMapper,
                                  AiBalanceSnapshotMapper balanceMapper,
                                  AiUsageQueryMapper usageQueryMapper) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.balanceMapper = balanceMapper;
        this.usageQueryMapper = usageQueryMapper;
    }

    /**
     * 拉一次余额并落库。失败返回 null，只记日志 —— 对账是旁路，不能影响任何业务。
     *
     * @return 刚写入的快照；未配置 key 或接口不可用时返回 null
     */
    public AiBalanceSnapshot fetchAndStore() {
        String url = balanceUrl();
        if (url == null) {
            // 没配 key、或者 api-url 指向本地 Ollama / 自建代理时走这里：静默跳过，不刷日志
            return null;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setAccept(java.util.Collections.singletonList(MediaType.APPLICATION_JSON));
            headers.setBearerAuth(apiKey.trim());
            ResponseEntity<String> response = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(headers), String.class);

            JsonNode root = objectMapper.readTree(response.getBody());
            if (root == null || !root.path("is_available").asBoolean(true)) {
                logger.warn("DeepSeek 余额接口返回不可用");
                return null;
            }
            JsonNode info = root.path("balance_infos").path(0);
            if (info.isMissingNode() || info.isNull()) {
                logger.warn("DeepSeek 余额接口没有 balance_infos");
                return null;
            }
            AiBalanceSnapshot snapshot = new AiBalanceSnapshot();
            snapshot.setCurrency(info.path("currency").asText("CNY"));
            snapshot.setTotalBalance(decimal(info.path("total_balance").asText("0")));
            snapshot.setGrantedBalance(decimal(info.path("granted_balance").asText("0")));
            snapshot.setToppedUpBalance(decimal(info.path("topped_up_balance").asText("0")));
            // 显式写北京时间：容器是 UTC，交给 DEFAULT CURRENT_TIMESTAMP 会差 8 小时
            snapshot.setCreatedAt(LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE));
            balanceMapper.insert(snapshot);
            return snapshot;
        } catch (Exception exception) {
            logger.warn("拉取 DeepSeek 余额失败（不影响业务）: {}", exception.getMessage());
            return null;
        }
    }

    /** 对账报告：当前余额 + 窗口内「官方实扣」vs「我们估算」。 */
    public Map<String, Object> report() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("windowHours", WINDOW_HOURS);

        AiBalanceSnapshot latest = balanceMapper.selectOne(new LambdaQueryWrapper<AiBalanceSnapshot>()
                // 按时间取而不是按 id：id 只能说明"谁先写进来"，
                // 补采/重放时 id 大的反而是更早的时刻，页面上的"当前余额"就会指到旧值上。
                .orderByDesc(AiBalanceSnapshot::getCreatedAt)
                .orderByDesc(AiBalanceSnapshot::getId)
                .last("LIMIT 1"));
        if (latest == null) {
            result.put("available", false);
            result.put("reason", balanceUrl() == null
                    ? "未配置 DeepSeek API key（或接口地址不是官方域名），无法对账"
                    : "还没有采样，等下一个 10 分钟");
            return result;
        }

        result.put("available", true);
        result.put("currency", latest.getCurrency());
        result.put("totalBalance", latest.getTotalBalance());
        result.put("grantedBalance", latest.getGrantedBalance());
        result.put("toppedUpBalance", latest.getToppedUpBalance());
        result.put("sampledAt", latest.getCreatedAt() == null ? null
                : latest.getCreatedAt().toString().replace('T', ' '));

        LocalDateTime since = LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                .minusHours(WINDOW_HOURS);
        // 按时间正序取，后面的窗口计算要靠"谁在前谁在后"
        List<AiBalanceSnapshot> points = balanceMapper.selectList(
                new LambdaQueryWrapper<AiBalanceSnapshot>()
                        .ge(AiBalanceSnapshot::getCreatedAt, since)
                        .orderByAsc(AiBalanceSnapshot::getCreatedAt)
                        .orderByAsc(AiBalanceSnapshot::getId));

        if (points.size() < 2) {
            result.put("available", false);
            result.put("reason", "采样点不足（刚部署或刚重启），需要两个采样点才能算出余额差");
            return result;
        }

        // 从后往前找「最近一次余额上升」= 最近一次充值。从那次之后的余额才是干净起点，
        // 否则一次 10 元的充值会把 24 小时的实扣直接抹成负数。
        int startIndex = 0;
        for (int i = points.size() - 1; i >= 1; i--) {
            if (points.get(i).getTotalBalance().compareTo(points.get(i - 1).getTotalBalance()) > 0) {
                startIndex = i;
                break;
            }
        }
        AiBalanceSnapshot start = points.get(startIndex);
        AiBalanceSnapshot end = points.get(points.size() - 1);

        BigDecimal realSpend = start.getTotalBalance().subtract(end.getTotalBalance())
                .setScale(4, RoundingMode.HALF_UP);
        boolean recharged = startIndex > 0;
        result.put("realSpend", realSpend);
        result.put("rechargedInWindow", recharged);
        result.put("windowStart", start.getCreatedAt() == null ? null
                : start.getCreatedAt().toString().replace('T', ' '));
        result.put("snapshotCount", points.size());

        BigDecimal estimated = estimateSince(start.getCreatedAt());
        result.put("estimatedSpend", estimated.setScale(4, RoundingMode.HALF_UP));
        if (estimated.compareTo(BigDecimal.ZERO) > 0) {
            // 偏差 = 实扣 / 估算 - 1。负值表示官网比我们算的便宜（通常是缓存命中判定比我们宽）
            double deviation = realSpend.doubleValue() / estimated.doubleValue() - 1d;
            result.put("deviation", Math.round(deviation * 1000d) / 1000d);
        }

        boolean reliable = realSpend.compareTo(RELIABLE_THRESHOLD) >= 0;
        result.put("reliable", reliable);
        result.put("note", reliable
                ? "余额精度到分，偏差在 ±0.01 元以内属于正常"
                : "官方余额只精确到分，实扣不足 ¥0.05 时偏差率说明不了问题，等消费攒起来再看");
        return result;
    }

    /**
     * 同一窗口内我们自己估的费用。
     * <p>
     * 只算 {@code provider = deepseek}：本地 Ollama 与规则层不产生账单，
     * 把它们算进来会让"实扣 / 估算"永远小于 1，看起来像系统在偷偷少花钱。
     */
    private BigDecimal estimateSince(LocalDateTime from) {
        if (from == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (UsageAggregateRow row : usageQueryMapper.aggregateSince(from)) {
            if (!"deepseek".equals(row.getProvider()) || row.getDayKey() == null) {
                continue;
            }
            boolean peak = DeepSeekPricing.isPeak(
                    java.time.LocalDate.parse(row.getDayKey()).atTime(safeHour(row.getHourKey()), 0));
            double cost = DeepSeekPricing.cost(
                    toInt(row.getPromptSum()), toInt(row.getCachedSum()), toInt(row.getCompletionSum()), peak);
            total = total.add(BigDecimal.valueOf(cost));
        }
        return total;
    }

    private static int safeHour(Integer hour) {
        return hour == null ? 0 : Math.max(0, Math.min(hour, 23));
    }

    private static int toInt(Long value) {
        return value == null ? 0 : (int) Math.min(value, Integer.MAX_VALUE);
    }

    private static BigDecimal decimal(String text) {
        try {
            return new BigDecimal(text).setScale(4, RoundingMode.HALF_UP);
        } catch (Exception exception) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
    }

    /**
     * 拼出余额接口地址；对不了账时返回 null。
     * <p>
     * 从 {@code deepseek.api-url}（形如 {@code https://api.deepseek.com/v1}）推根域名，
     * 不硬编码 —— 否则换代理/换供应商时这里会静默打到官方去，用别人的余额对账。
     * 只认官方域名：指向本地 Ollama 时余额接口根本不存在，打过去只会每次刷一条 404。
     */
    private String balanceUrl() {
        if (apiKey == null || apiKey.trim().isEmpty() || apiUrl == null || apiUrl.trim().isEmpty()) {
            return null;
        }
        try {
            URI uri = URI.create(apiUrl.trim());
            String host = uri.getHost() == null ? "" : uri.getHost();
            if (!host.contains("deepseek")) {
                return null;
            }
            String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            return uri.getScheme() + "://" + host + port + "/user/balance";
        } catch (Exception exception) {
            return null;
        }
    }
}
