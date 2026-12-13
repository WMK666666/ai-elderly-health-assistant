package com.example.backend.service.monitor;

import com.example.backend.config.BusinessTimeZoneConfig;
import com.example.backend.mapper.AiUsageLogMapper;
import com.example.backend.model.entity.AiUsageLog;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 用量落库。一行 = 一次模型调用（或一次规则层直接作答）。
 * <p>
 * <b>为什么异步：</b> 老人说完一句话，链路上已经有 ASR、模型、TTS 三段等待。
 * 再在同步路径上挂一条 INSERT，等于为了统计给每次回答多加 1~2ms —— 不值得。
 * 代价是进程被强杀时可能丢最后几条样本；这是刻意的取舍，不是疏漏。
 * <p>
 * <b>为什么失败只记日志不抛：</b> 统计是旁路。数据库抖一下不该把老人的问话变成报错。
 */
@Slf4j
@Component
public class AiUsageRecorder {

    private final AiUsageLogMapper mapper;

    public AiUsageRecorder(AiUsageLogMapper mapper) {
        this.mapper = mapper;
    }

    @Async("taskExecutor")
    public void record(String entry, Long userId, String provider, String model,
                       int promptTokens, int cachedTokens, int completionTokens,
                       int latencyMs, boolean success, boolean estimated) {
        doRecord(entry, userId, provider, model, promptTokens, cachedTokens, completionTokens,
                latencyMs, success, estimated);
    }

    /**
     * ⚠️ 这两个公开方法都必须是 {@code @Async} 的入口，不能互相调用。
     * Spring 的异步靠代理：在同一个 Bean 内部 A 调 B，B 上的 {@code @Async} 不生效，
     * 会静默退化成同步 INSERT。所以两者都直接落到 {@link #doRecord}，谁都不调谁。
     */
    private void doRecord(String entry, Long userId, String provider, String model,
                          int promptTokens, int cachedTokens, int completionTokens,
                          int latencyMs, boolean success, boolean estimated) {
        try {
            AiUsageLog row = new AiUsageLog();
            row.setUserId(userId);
            row.setEntry(entry);
            row.setProvider(provider);
            row.setModel(model);
            row.setPromptTokens(Math.max(promptTokens, 0));
            row.setCachedTokens(Math.max(cachedTokens, 0));
            row.setCompletionTokens(Math.max(completionTokens, 0));
            row.setTotalTokens(Math.max(promptTokens, 0) + Math.max(completionTokens, 0));
            row.setLatencyMs(Math.max(latencyMs, 0));
            row.setSuccess(success ? 1 : 0);
            row.setEstimated(estimated ? 1 : 0);
            // 显式按北京时区赋值：容器是 UTC，交给数据库 CURRENT_TIMESTAMP 会差 8 小时
            row.setCreatedAt(LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE));
            mapper.insert(row);
        } catch (Exception exception) {
            log.warn("用量日志写入失败（不影响业务）: {}", exception.getClass().getSimpleName());
        }
    }

    /**
     * 记一次「没花 token」的请求。
     * <p>
     * 规则层能直接答的话（「我吃了」「今天还有什么药」），根本不会调模型。
     * 但页面上必须能看到这些请求 —— 否则「今天 37 次请求」里会凭空少掉一大截，
     * 让您误以为系统只服务了十几次。
     */
    @Async("taskExecutor")
    public void recordRuleAnswered(String entry, Long userId, int latencyMs) {
        doRecord(entry, userId, "rule", null, 0, 0, 0, latencyMs, true, false);
    }
}
