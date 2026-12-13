package com.example.backend.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容端点的统一客户端（带 Function Calling）。
 * <p>
 * 为什么需要它：项目里原先把 DeepSeek 的地址写成硬编码常量，紧急助手那边又用 @Value，
 * 两套写法各调各的。要接入本地 Ollama 时，如果没有统一入口，就得复制一份调用代码。
 * 而 DeepSeek 与 Ollama 的 {@code /v1/chat/completions} 请求与响应格式**完全一致**
 * （实测：{@code choices[0].message.tool_calls[].function.{name,arguments}} 逐字段相同），
 * 所以两者可以共用同一段代码，只是 baseUrl / apiKey / model 不同。
 * <p>
 * 调用失败一律抛 {@link ProviderUnavailableException}，由上层决定是否降级到下一个通道，
 * 本类不吞异常也不做降级决策——保持职责单一。
 */
@Slf4j
@Component
public class OpenAiCompatClient {

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    public OpenAiCompatClient(@Qualifier("aiRestTemplate") RestTemplate restTemplate,
                              ObjectMapper objectMapper) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
    }

    /** 一次模型调用的结果：要么是自然语言回答，要么是若干工具调用（或两者都有） */
    @Getter
    public static class ChatTurn {
        private final String content;
        private final List<ToolCall> toolCalls;

        public ChatTurn(String content, List<ToolCall> toolCalls) {
            this.content = content == null ? "" : content;
            this.toolCalls = toolCalls == null ? List.of() : toolCalls;
        }

        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }
    }

    /** 单个工具调用请求 */
    @Getter
    public static class ToolCall {
        private final String id;
        private final String name;
        /** 原始 JSON 字符串（两家厂商都返回字符串形式的 arguments，不在这里解析，交给业务层） */
        private final String arguments;

        public ToolCall(String id, String name, String arguments) {
            this.id = id;
            this.name = name;
            this.arguments = arguments == null ? "{}" : arguments;
        }
    }

    /** 通道不可用（网络异常、超时、非 200、响应格式异常）——调用方可据此降级 */
    public static class ProviderUnavailableException extends RuntimeException {
        public ProviderUnavailableException(String message) {
            super(message);
        }

        public ProviderUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 发起一次对话补全请求。
     *
     * @param provider    通道配置（baseUrl / apiKey / model / 名称，用于日志）
     * @param messages    完整消息列表（system + history + user，含上一轮的 assistant/tool 消息）
     * @param tools       工具定义；传 null 或空列表表示不启用 Function Calling
     * @param temperature 采样温度；意图解析建议 0（要确定性），闲聊可放宽
     * @param maxTokens   最大输出 token；传 null 用服务端默认
     * @return 模型回复，含自然语言内容与工具调用
     * @throws ProviderUnavailableException 通道不可用
     */
    public ChatTurn chat(LlmProvider provider,
                         List<Map<String, Object>> messages,
                         List<Map<String, Object>> tools,
                         double temperature,
                         Integer maxTokens) {

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", provider.getModel());
        body.put("messages", messages);
        body.put("temperature", temperature);
        body.put("stream", false);
        if (maxTokens != null && maxTokens > 0) {
            body.put("max_tokens", maxTokens);
        }
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Ollama 不校验该头，但统一带上，避免分支逻辑
        headers.set("Authorization", "Bearer " + provider.getApiKey());

        String url = provider.chatCompletionsUrl();
        try {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);

            if (response.getStatusCode() != HttpStatus.OK) {
                throw new ProviderUnavailableException(
                        provider.getName() + " 返回非 200：" + response.getStatusCode());
            }
            return parseTurn(provider, response.getBody());

        } catch (RestClientException e) {
            throw new ProviderUnavailableException(
                    provider.getName() + " 调用失败：" + e.getMessage(), e);
        }
    }

    /** 解析 OpenAI 兼容响应，抽出 content 与 tool_calls */
    private ChatTurn parseTurn(LlmProvider provider, String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new ProviderUnavailableException(provider.getName() + " 返回空响应体");
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);

            // 有的实现错误时也会返回 200，这里显式检查 error 字段
            if (root.has("error")) {
                throw new ProviderUnavailableException(
                        provider.getName() + " 返回错误：" + root.path("error").path("message").asText());
            }

            JsonNode message = root.path("choices").path(0).path("message");
            if (message.isMissingNode()) {
                throw new ProviderUnavailableException(
                        provider.getName() + " 响应缺少 choices[0].message");
            }

            List<ToolCall> calls = new ArrayList<>();
            JsonNode toolCalls = message.path("tool_calls");
            if (toolCalls.isArray()) {
                for (JsonNode tc : toolCalls) {
                    String id = tc.path("id").asText();
                    JsonNode fn = tc.path("function");
                    String name = fn.path("name").asText();
                    JsonNode argsNode = fn.path("arguments");
                    // arguments 可能是 JSON 字符串（标准）也可能是对象（部分实现），统一成字符串
                    String args = argsNode.isTextual() ? argsNode.asText() : argsNode.toString();
                    if (!name.isBlank()) {
                        calls.add(new ToolCall(id, name, args));
                    }
                }
            }

            JsonNode contentNode = message.path("content");
            String content = (contentNode.isMissingNode() || contentNode.isNull())
                    ? "" : contentNode.asText();

            return new ChatTurn(content, calls);

        } catch (ProviderUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderUnavailableException(
                    provider.getName() + " 响应解析失败：" + e.getMessage(), e);
        }
    }
}
