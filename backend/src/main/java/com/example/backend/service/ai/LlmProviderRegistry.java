package com.example.backend.service.ai;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型通道注册表：集中读取配置，按名字取出通道，并给出意图解析的降级顺序。
 * <p>
 * 架构决策（有实测依据）：本地 Qwen 7B 在老人口语场景的意图解析通过率仅 50%，
 * 而 deepseek-chat 为 100% 且更快，因此定位为
 * <b>规则层 → DeepSeek（主力） → Ollama（离线兜底）</b>。
 * 顺序由 {@code ai.intent.chain} 配置，默认 {@code rule,deepseek,ollama}。
 */
@Slf4j
@Component
public class LlmProviderRegistry {

    /** 规则层的标识名（不是大模型，是正则匹配器，但参与同一条链路） */
    public static final String RULE = "rule";

    private final Map<String, LlmProvider> providers = new LinkedHashMap<>();
    private final List<String> chain;

    public LlmProviderRegistry(
            @Value("${deepseek.api-url:https://api.deepseek.com/v1}") String deepseekUrl,
            @Value("${deepseek.api-key:}") String deepseekKey,
            @Value("${deepseek.model:deepseek-chat}") String deepseekModel,
            @Value("${ollama.api-url:http://host.docker.internal:11434/v1}") String ollamaUrl,
            @Value("${ollama.model:qwen2.5:7b}") String ollamaModel,
            @Value("${ollama.enabled:true}") boolean ollamaEnabled,
            @Value("${ai.intent.chain:rule,deepseek,ollama}") String chainConfig) {

        // DeepSeek：没配 Key 就视为不可用（原 DeepSeekServiceImpl 也是这个判断口径）
        LlmProvider deepseek = new LlmProvider(
                "deepseek", deepseekUrl, deepseekKey, deepseekModel,
                deepseekKey != null && !deepseekKey.isBlank());
        // Ollama：无 Key 校验，用占位值，靠 ollama.enabled 开关控制
        LlmProvider ollama = new LlmProvider(
                "ollama", ollamaUrl, "ollama", ollamaModel, ollamaEnabled);

        providers.put(deepseek.getName(), deepseek);
        providers.put(ollama.getName(), ollama);

        List<String> parsed = new ArrayList<>();
        for (String raw : chainConfig.split(",")) {
            String name = raw.trim().toLowerCase();
            if (name.isEmpty()) {
                continue;
            }
            if (RULE.equals(name) || providers.containsKey(name)) {
                parsed.add(name);
            } else {
                log.warn("ai.intent.chain 中出现未知通道「{}」，已忽略", name);
            }
        }
        this.chain = List.copyOf(parsed);

        log.info("意图解析链路: {}", String.join(" → ", chain));
        for (LlmProvider p : providers.values()) {
            log.info("  通道 {}: {}", p.getName(), p.isAvailable() ? p : "未启用/未配置");
        }
    }

    /** 按名字取通道；不存在返回 null */
    public LlmProvider get(String name) {
        return providers.get(name);
    }

    /** 意图解析的尝试顺序（含 "rule" 这个特殊项） */
    public List<String> getChain() {
        return chain;
    }

    /** 链路里是否包含规则层 */
    public boolean hasRuleLayer() {
        return chain.contains(RULE);
    }
}
