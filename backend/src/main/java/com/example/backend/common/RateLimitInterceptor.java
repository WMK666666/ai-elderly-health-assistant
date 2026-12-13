package com.example.backend.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Per-user/IP fixed-window limiter for expensive AI endpoints. */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(RateLimitInterceptor.class);

    /**
     * 大模型桶：每分钟上限。
     * <p>
     * 2026-09-22 由 10 提到 20：一整套语音交互本身就是**多次请求**
     * （说话 = ASR + voice/command + TTS；答「好」= voice/confirm + TTS），
     * 加上追问链会一轮一请求，10 次/分钟实测只能来回 2 个回合就撞限流。
     * 播报与识别已摘到媒体桶（见 {@link #MEDIA_REQUESTS_PER_MINUTE}），这里再留出追问的余量。
     * <p>
     * 包级可见（不是 private）：单测要拿它当基准构造请求数，硬写数字迟早漂。
     */
    static final int MAX_REQUESTS_PER_MINUTE = 20;

    /**
     * 媒体桶：TTS / ASR / OCR 每分钟上限。
     * <p>
     * 这三个接口**不调大模型，但每个都按次计费**（百度语音、百度 OCR）。原先它们完全在限流之外，
     * 等于任一号可以无限刷——功能上没错，账上是真金白银。2026-10-22 少爷拍板给 90：
     * 一轮语音 = ASR + 指令 + TTS 共 3 次，90 次够老人连说 30 句，刷接口的人仍然刷不爆。
     * <p>
     * ⚠️ 必须与大模型桶分桶（Redis key 带 bucket 前缀）。共用一桶会让 TTS/ASR 把大模型的额度吃光，
     * 老人说两句就撞 429 —— 那正是 2026-09-22 把 TTS/ASR 摘出去的原因。
     */
    public static final int MEDIA_REQUESTS_PER_MINUTE = 90;

    /**
     * 大模型桶标识（指令解析、确认、问答）。
     * <p>
     * ⚠️ 值故意保留为 {@code "ai"} 而不是 {@code "llm"}：Redis key 形如 {@code rate-limit:ai:user:<id>}，
     * 仓库里十个冒烟探针（t10-2 / t102 / t110 / t18-4 …）开跑前都 `DEL` 这个键来清计数。
     * 改名的收益只是"更好看"，代价是那些脚本会去删一条不存在的键 —— 于是下一次跑探针
     * "莫名其妙"撞 429，被误判成功能坏了。**要改名就先把十个脚本一起改，否则别动。**
     */
    public static final String BUCKET_LLM = "ai";

    /** 媒体桶标识（TTS / ASR / 药盒 OCR）。 */
    public static final String BUCKET_MEDIA = "media";

    /**
     * 知识库桶：RAG 问答 + 药品冲突检测，每分钟上限。
     * <p>
     * <b>为什么要单独一个桶（2026-10-26）</b>：这两类接口都真调大模型
     * （RAG = 嵌入 + DeepSeek；冲突检测 = DeepSeek），却一直<b>完全在限流之外</b>——
     * 实测连打 25 次全部 200。登录用户写个循环就能把账户余额刷光，
     * 余额一归零，老人语音与冲突检测一起停摆。
     * <p>
     * 不和 {@link #BUCKET_LLM} 共用，是因为两条使用场景互不相干：
     * 共用会让老人「一边说话一边查知识库」互相挤额度（说话本身就是多次请求）。
     */
    public static final String BUCKET_RAG = "rag";

    /**
     * 知识库桶额度：30 次/分钟。
     * <p>
     * 正常使用撑死一分钟问两三次；30 是给「边问边追几个为什么」留的余量，
     * 同时把脚本刷接口压到 30 次/分（按一次问答约 0.13 分钱估算，满速刷一小时也就两毛多）。
     */
    public static final int RAG_REQUESTS_PER_MINUTE = 30;

    private final Map<String, RateLimitInfo> requestCounts = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    /** 本实例守哪个桶；只影响 Redis key 与日志，两桶互不相干。 */
    private final String bucket;
    /** 本实例的每分钟额度。 */
    private final int limit;
    /** 限流次数计数（监控页用）。null = 不统计（单测）。 */
    private final com.example.backend.service.monitor.ApiFailureCounter failureCounter;

    @Autowired
    public RateLimitInterceptor(ObjectMapper objectMapper, StringRedisTemplate redisTemplate,
                                com.example.backend.service.monitor.ApiFailureCounter failureCounter) {
        this(objectMapper, redisTemplate, BUCKET_LLM, MAX_REQUESTS_PER_MINUTE, failureCounter);
    }

    /** Kept for focused unit tests that do not load a Redis context. */
    public RateLimitInterceptor(ObjectMapper objectMapper) {
        this(objectMapper, null, BUCKET_LLM, MAX_REQUESTS_PER_MINUTE, null);
    }

    /** 不依赖 Redis 的构造器，单测直接用它造媒体桶。 */
    RateLimitInterceptor(ObjectMapper objectMapper, String bucket, int limit) {
        this(objectMapper, null, bucket, limit, null);
    }

    public RateLimitInterceptor(ObjectMapper objectMapper, StringRedisTemplate redisTemplate,
                                String bucket, int limit,
                                com.example.backend.service.monitor.ApiFailureCounter failureCounter) {
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.bucket = bucket;
        this.limit = limit;
        this.failureCounter = failureCounter;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        String userId = getAuthenticatedUserId();
        String who = userId != null ? "user:" + userId : "ip:" + getClientIp(request);
        if (redisTemplate != null) {
            try {
                // bucket 必须在 key 里：两桶各算各的账
                String redisKey = "rate-limit:" + bucket + ":" + who;
                Long count = redisTemplate.opsForValue().increment(redisKey);
                if (count != null && count == 1L) {
                    redisTemplate.expire(redisKey, java.time.Duration.ofMinutes(1));
                }
                if (count != null && count > limit) {
                    logger.warn("Rate limit exceeded: bucket={}, key={}, uri={}", bucket, who,
                            request.getRequestURI());
                    sendRateLimitResponse(response);
                    return false;
                }
                return true;
            } catch (RuntimeException exception) {
                logger.warn("Redis rate limiter unavailable; falling back to local limiter: {}",
                        exception.getClass().getSimpleName());
            }
        }

        // Redis 挂掉时的本地兜底：key 同样要带 bucket，否则两桶在这里又并成一桶
        RateLimitInfo info = requestCounts.computeIfAbsent(bucket + ":" + who,
                ignored -> new RateLimitInfo());

        synchronized (info) {
            long now = System.currentTimeMillis();
            if (now - info.lastResetTime >= 60_000L) {
                info.count.set(0);
                info.lastResetTime = now;
            }
            if (info.count.get() >= limit) {
                logger.warn("Rate limit exceeded: bucket={}, key={}, uri={}", bucket, who,
                        request.getRequestURI());
                sendRateLimitResponse(response);
                return false;
            }
            info.count.incrementAndGet();
        }
        return true;
    }

    private String getAuthenticatedUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getPrincipal() == null) {
            return null;
        }
        // ⚠️ Spring Security 会给未登录请求塞一个 AnonymousAuthenticationToken：
        // principal 是字符串 "anonymousUser"，而 isAuthenticated() 返回 true —— 上面那三个判空拦不住它。
        // 不排掉的话，所有匿名请求共用 "user:anonymousUser" 这一个桶：
        // 任何一个人刷满，全体未登录用户一起被挡（2026-10-22 实测在 Redis 里看到该 key 才发现）。
        // 匿名流量必须退回按 IP 记账。
        if (authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof String && "anonymousUser".equals(principal)) {
            return null;
        }
        return String.valueOf(principal);
    }

    private String getClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip == null || ip.isBlank() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getRemoteAddr();
        }
        return ip != null && ip.contains(",") ? ip.split(",", 2)[0].trim() : ip;
    }

    private void sendRateLimitResponse(HttpServletResponse response) throws IOException {
        // 被限流的次数要在监控页上看得到：正常老人一分钟撞一两次没事，
        // 一分钟几十次说明有人在刷（2026-10-26 加，内存计数、不记接口名）。
        if (failureCounter != null) {
            failureCounter.recordRateLimited();
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        ResponseResult<String> result = ResponseResult.fail(
                ResponseCode.TOO_MANY_REQUESTS.getCode(), "请求过于频繁，请稍后再试");
        response.getWriter().write(objectMapper.writeValueAsString(result));
    }

    private static class RateLimitInfo {
        private final AtomicInteger count = new AtomicInteger();
        private volatile long lastResetTime = System.currentTimeMillis();
    }
}
