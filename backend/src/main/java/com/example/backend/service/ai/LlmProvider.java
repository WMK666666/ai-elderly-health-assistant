package com.example.backend.service.ai;

/**
 * 一个大模型通道的配置（不可变）。
 * <p>
 * DeepSeek 与本地 Ollama 都是 OpenAI 兼容端点，差别只有 baseUrl / apiKey / model，
 * 因此统一用本类描述，避免为每个供应商写一套调用代码。
 */
public class LlmProvider {

    /** 通道名，用于日志与降级顺序配置（如 rule / deepseek / ollama） */
    private final String name;
    /** 接口基地址，如 https://api.deepseek.com/v1 或 http://host.docker.internal:11434/v1 */
    private final String baseUrl;
    /** API Key；本地 Ollama 不校验，给个占位值即可 */
    private final String apiKey;
    /** 模型名，如 deepseek-chat / qwen2.5:7b */
    private final String model;
    /** 是否可用（配置里可整体关掉某条通道） */
    private final boolean available;

    public LlmProvider(String name, String baseUrl, String apiKey, String model, boolean available) {
        this.name = name;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null ? "" : model.trim();
        this.available = available && !this.baseUrl.isEmpty() && !this.model.isEmpty();
    }

    public String getName() {
        return name;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public String getModel() {
        return model;
    }

    /** 配置齐全且未被显式关闭 */
    public boolean isAvailable() {
        return available;
    }

    /** 拼出 chat completions 端点（容忍配置里多写的结尾斜杠） */
    public String chatCompletionsUrl() {
        String base = baseUrl;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/chat/completions";
    }

    @Override
    public String toString() {
        return name + "(" + model + "@" + baseUrl + ")";
    }
}
