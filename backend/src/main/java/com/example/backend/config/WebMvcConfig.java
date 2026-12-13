package com.example.backend.config;

import com.example.backend.common.ActiveTimeInterceptor;
import com.example.backend.common.RateLimitInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;

/**
 * Web MVC配置
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final RateLimitInterceptor rateLimitInterceptor;
    /** 媒体桶：TTS / ASR / 药盒 OCR 共用一个「90 次/分钟」的额度，与大模型桶分开记账。 */
    private final RateLimitInterceptor mediaRateLimitInterceptor;
    /** 知识库桶：RAG 问答 / 药品冲突检测，30 次/分钟，同样单独记账。 */
    private final RateLimitInterceptor ragRateLimitInterceptor;
    private final ActiveTimeInterceptor activeTimeInterceptor;
    private final DevelopmentOnlyEndpointFilter developmentOnlyEndpointFilter;
    /** 监控页密码门（2026-10-26）：/api/monitor/** 除 /auth 外都要带令牌。 */
    private final com.example.backend.service.monitor.MonitorAccessService monitorAccessService;
    /** 失败计数（监控页「近期失败」块用）。 */
    private final com.example.backend.service.monitor.ApiFailureCounter failureCounter;
    private final ObjectMapper objectMapper;

    public WebMvcConfig(RateLimitInterceptor rateLimitInterceptor, ActiveTimeInterceptor activeTimeInterceptor,
                        DevelopmentOnlyEndpointFilter developmentOnlyEndpointFilter,
                        ObjectMapper objectMapper, StringRedisTemplate redisTemplate,
                        com.example.backend.service.monitor.MonitorAccessService monitorAccessService,
                        com.example.backend.service.monitor.ApiFailureCounter failureCounter) {
        this.rateLimitInterceptor = rateLimitInterceptor;
        this.activeTimeInterceptor = activeTimeInterceptor;
        this.developmentOnlyEndpointFilter = developmentOnlyEndpointFilter;
        this.objectMapper = objectMapper;
        this.monitorAccessService = monitorAccessService;
        this.failureCounter = failureCounter;
        // 同一个类造第二个实例：额度与 Redis key 前缀都不同，所以不能复用上面那个 bean
        this.mediaRateLimitInterceptor = new RateLimitInterceptor(objectMapper, redisTemplate,
                RateLimitInterceptor.BUCKET_MEDIA, RateLimitInterceptor.MEDIA_REQUESTS_PER_MINUTE, failureCounter);
        this.ragRateLimitInterceptor = new RateLimitInterceptor(objectMapper, redisTemplate,
                RateLimitInterceptor.BUCKET_RAG, RateLimitInterceptor.RAG_REQUESTS_PER_MINUTE, failureCounter);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 注册限流拦截器，只对AI相关接口生效。
        //
        // 但"AI 相关"不等于"昂贵"：播报（TTS）与语音识别（ASR）是**每次交互的固定开销**，
        // 它们本身不调用大模型，却和真正贵的指令/确认共用同一个桶。实测算下来
        // （老人说一句话 = ASR + voice/command + TTS 共 3 次；点一下「我知道了」
        // = voice/confirm + TTS 又 2 次）⇒ 一分钟只能来回 2 个回合，第 3 句必撞 429。
        // 2026-09-22 少爷口径：**只对真调大模型的接口限流，把播报和识别摘出去**。
        registry.addInterceptor(rateLimitInterceptor)
                .addPathPatterns("/api/emergency/**")
                .addPathPatterns("/api/ai/**")
                .excludePathPatterns("/api/ai/tts", "/api/ai/tts/**")
                .excludePathPatterns("/api/ai/asr", "/api/ai/asr/**");

        // 媒体桶：播报、识别、药盒 OCR。它们不调大模型，但**每个都按次计费**（百度语音 / 百度 OCR）。
        // 原先这三类完全在限流之外，任一号可无限刷 —— 2026-10-22 补上，额度 90 次/分钟。
        // 与大模型桶**分开记账**：共用一桶的话，TTS/ASR 会把 20 次的大模型额度吃光，
        // 老人说两句就撞 429，那正是 2026-09-22 把它们摘出去的原因。
        registry.addInterceptor(mediaRateLimitInterceptor)
                .addPathPatterns("/api/ai/tts", "/api/ai/tts/**")
                .addPathPatterns("/api/ai/asr", "/api/ai/asr/**")
                .addPathPatterns("/api/v1/drug/recognize", "/api/v1/drug/recognize/**");

        // 知识库桶：这两条路都真调大模型，原先完全在限流之外（2026-10-26 补上，30 次/分钟）。
        // ⚠️ 只覆盖「问答/检测」这类消耗型接口；/api/rag/ingest 那种运维接口另有口令，
        // 不靠限流兜底（限制次数不等于限制权限）。
        registry.addInterceptor(ragRateLimitInterceptor)
                .addPathPatterns("/api/rag/**")
                .addPathPatterns("/api/conflict/**");

        // 注册活跃时间拦截器，对老人端和家属端关键接口生效
        registry.addInterceptor(activeTimeInterceptor)
                .addPathPatterns("/api/v1/plan/**")
                .addPathPatterns("/api/v1/box/**")
                .addPathPatterns("/api/emergency/**")
                .addPathPatterns("/api/v1/daily-lesson/**")
                .addPathPatterns("/api/v1/drug/recognize/**")
                .addPathPatterns("/api/ai/**")
                .addPathPatterns("/api/v1/drug/**")
                .addPathPatterns("/api/conflict/**")
                .addPathPatterns("/api/v1/guardian/**");

        registry.addInterceptor(developmentOnlyEndpointFilter)
                .addPathPatterns("/**/test/**");

        // 监控页密码门：/api/monitor/auth 是「拿密码换令牌」的入口，不能被自己挡住。
        // ⚠️ 只锁前端页面不锁接口 = 没锁：绕过页面直接敲 /api/monitor/balance 照样出余额。
        registry.addInterceptor(new com.example.backend.common.MonitorAuthInterceptor(monitorAccessService, objectMapper))
                .addPathPatterns("/api/monitor/**")
                .excludePathPatterns("/api/monitor/auth");

        // 慢请求计数：只看「刚才有没有卡」，不记路径。
        // 排除流式问答：SseEmitter 的连接可以挂 180 秒，算进去这个数字永远不清零。
        registry.addInterceptor(new com.example.backend.common.SlowRequestInterceptor(failureCounter))
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/rag/ask/stream", "/api/ai/tts", "/api/ai/asr");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Uploaded files are never served as public static resources.
    }
}
