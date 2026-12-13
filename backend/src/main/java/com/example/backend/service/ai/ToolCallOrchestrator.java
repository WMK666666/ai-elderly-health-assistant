package com.example.backend.service.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Function Calling 编排器：把「模型要调工具 → 执行 → 把结果回传 → 模型再决策」这段循环
 * 收拢到一处，供紧急助手链路与语音指令链路共用。
 * <p>
 * 抽取原因：原先这段循环写在 {@code AiEmergencyServiceImpl.callDeepSeekAI()} 里。
 * 语音指令链路要用同一套逻辑，如果复制一份，以后改协议细节（比如回传 assistant 消息的字段、
 * 最大轮数）就得改两个地方，迟早不一致。
 * <p>
 * 本类同时承担 <b>通道降级</b>：按 {@code ai.intent.chain} 的顺序逐个尝试
 * （DeepSeek 主力 → Ollama 离线兜底），前一个不可用就换下一个，全部失败才抛
 * {@link AllProvidersUnavailableException} 交由上层兜底。
 * <p>
 * <b>执行前拦截（{@link ToolGate}）</b>：循环本来是「一边决策一边执行」的，
 * 但语音指令里的写操作必须先向老人复述确认再落库——一旦执行就晚了。
 * 所以这里留了一个拦截点：闸门返回 false 时立即停止，且<b>不执行</b>该工具，
 * 把待执行的动作原样交给上层去走确认流程。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ToolCallOrchestrator {

    /** 最大工具调用轮数：防止「模型→工具→模型→工具」无限往复，把老人晾在等待里 */
    public static final int MAX_TOOL_ROUNDS = 3;

    private static final TypeReference<List<Map<String, Object>>> MESSAGE_LIST =
            new TypeReference<>() {};

    private static final TypeReference<Map<String, Object>> ARGUMENT_MAP =
            new TypeReference<>() {};

    private final LlmProviderRegistry providerRegistry;
    private final OpenAiCompatClient client;
    private final AiToolService toolService;
    private final ObjectMapper objectMapper;

    /** 执行前拦截：返回 false 表示「这一次先别执行」 */
    @FunctionalInterface
    public interface ToolGate {
        boolean allow(String toolName, Map<String, Object> arguments);
    }

    /**
     * 急救链路专用通道表：<b>只用主力大模型，不降级到本地小模型</b>。
     * <p>
     * 为什么不对急救链路开放降级：本地 Qwen 7B 在老人口语意图解析上通过率只有 50%
     * （实测，见 T0），让它去回答「胸痛怎么办」这种问题，自由发挥出来的错误建议
     * 比现有的<b>手写离线应答</b>危险得多——那批文案是人工审核过的安全话术。
     * 主力不可用时宁可回落到离线应答，也不要一个 7B 模型即兴发挥。
     */
    public static final List<String> SAFETY_CRITICAL_CHAIN = List.of("deepseek");

    /** 放行一切（紧急链路用：紧急情况没有时间再问一遍） */
    public static final ToolGate ALLOW_ALL = (toolName, arguments) -> true;

    /** 一次工具调用（工具名 + 已解析的参数，便于上层复述给老人听） */
    @Getter
    public static class ToolInvocation {
        private final String toolName;
        private final Map<String, Object> arguments;
        /**
         * 这个工具**执行之后返回的原始 JSON**（被闸门拦下、还没执行时为 null）。
         * <p>
         * <b>为什么必须留着它</b>：工具返回里有个 {@code success} 字段，工具用它说
         * 「这件事我没办成、原因写在 message 里」。原来这里只记了"调用了哪个工具"，
         * 结果只有 {@code resultAfterTool} 那一层拿得到，而模型链路（{@code VoiceCommandService}
         * 的 {@code hasExecution()} 分支）手上什么都没有，只能按"调用过 = 办成了"报 executed ——
         * 老人听到的是反问，前端却按办完把面板收掉。留着原始结果，两条链路才能用<b>同一个判据</b>。
         */
        private final String result;

        public ToolInvocation(String toolName, Map<String, Object> arguments) {
            this(toolName, arguments, null);
        }

        public ToolInvocation(String toolName, Map<String, Object> arguments, String result) {
            this.toolName = toolName;
            this.arguments = arguments == null ? Map.of() : arguments;
            this.result = result;
        }

        public String argumentAsText(String key) {
            Object value = arguments.get(key);
            return value == null ? "" : String.valueOf(value);
        }

        /** 工具返回的原始 JSON；被闸门拦下、尚未执行的为 null */
        public String getResult() {
            return result;
        }
    }

    /** 一轮编排的结果 */
    @Getter
    public static class Outcome {
        /** 模型的自然语言内容（可能为空串：只调工具不说话的轮次） */
        private final String content;
        /** 本轮真正执行过的工具（按执行顺序） */
        private final List<ToolInvocation> executions;
        /** 被闸门拦下、尚未执行的动作；为 null 表示没有拦截 */
        private final ToolInvocation blocked;
        /** 实际生效的通道名（rule 之外，deepseek / ollama） */
        private final String providerName;

        public Outcome(String content, List<ToolInvocation> executions,
                       ToolInvocation blocked, String providerName) {
            this.content = content == null ? "" : content;
            this.executions = executions == null ? List.of() : executions;
            this.blocked = blocked;
            this.providerName = providerName;
        }

        public boolean hasBlocked() {
            return blocked != null;
        }

        public boolean hasExecution() {
            return !executions.isEmpty();
        }
    }

    /** 链路上的通道全部不可用（网络异常 / 未配置 Key / 全部超时） */
    public static class AllProvidersUnavailableException extends RuntimeException {
        public AllProvidersUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 放行一切（紧急链路等场景的默认入口） */
    public Outcome run(List<Map<String, Object>> messages, double temperature, Integer maxTokens, Long userId) {
        return run(messages, temperature, maxTokens, userId, ALLOW_ALL);
    }

    /** 指定通道顺序 + 放行一切（急救链路用，把降级关掉且不做二次确认） */
    public Outcome runOn(List<String> providerNames, List<Map<String, Object>> messages,
                         double temperature, Integer maxTokens, Long userId) {
        return runOn(providerNames, messages, temperature, maxTokens, userId, ALLOW_ALL);
    }

    /**
     * 走一遍「模型 ↔ 工具」循环，通道按配置链路（{@code ai.intent.chain}）逐级降级。
     *
     * @param messages    完整消息列表（system + 历史 + 本轮用户输入）。本方法不会改动它
     * @param temperature 采样温度；意图/工具决策建议 0~0.3，要确定性
     * @param maxTokens   最大输出 token；null 用服务端默认
     * @param userId      当前老人用户ID，工具执行时作为数据隔离依据
     * @param gate        执行前拦截
     * @return 编排结果（含执行记录与被拦截动作）
     * @throws AllProvidersUnavailableException 所有通道都不可用
     */
    public Outcome run(List<Map<String, Object>> messages, double temperature, Integer maxTokens,
                       Long userId, ToolGate gate) {
        return runOn(providerRegistry.getChain(), messages, temperature, maxTokens, userId, gate);
    }

    /**
     * 按指定通道顺序执行（不使用全局配置链路）。
     * <p>
     * 急救链路传 {@link #SAFETY_CRITICAL_CHAIN}，把降级关掉；
     * 语音指令链路走默认的 {@link #run}，允许降级。
     *
     * @param providerNames 通道名顺序（可含 "rule"，会被自动跳过）
     */
    public Outcome runOn(List<String> providerNames, List<Map<String, Object>> messages,
                         double temperature, Integer maxTokens, Long userId, ToolGate gate) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("messages 不能为空");
        }

        // 先把入参固化成 JSON 字符串：每个通道各要一份干净副本，
        // 否则前一个通道追加的 assistant/tool 消息会带进下一个通道，导致消息序列非法
        final String baseJson;
        try {
            baseJson = objectMapper.writeValueAsString(messages);
        } catch (Exception e) {
            throw new IllegalArgumentException("messages 序列化失败", e);
        }

        List<String> tried = new ArrayList<>();
        boolean anyConfigured = false;
        OpenAiCompatClient.ProviderUnavailableException lastFailure = null;

        for (String name : providerNames) {
            // rule 不是模型，是正则匹配器，不参与这里的调用
            if (LlmProviderRegistry.RULE.equals(name)) {
                continue;
            }
            LlmProvider provider = providerRegistry.get(name);
            if (provider == null || !provider.isAvailable()) {
                log.debug("通道 {} 未配置或已关闭，跳过", name);
                continue;
            }
            anyConfigured = true;
            tried.add(name);
            try {
                Outcome outcome = runOn(provider, copyOfMessages(baseJson),
                        temperature, maxTokens, userId, gate);
                if (tried.size() > 1) {
                    log.info("通道降级成功：{} → {}（最终由 {} 完成）",
                            String.join("/", tried.subList(0, tried.size() - 1)), name, name);
                }
                return outcome;
            } catch (OpenAiCompatClient.ProviderUnavailableException e) {
                lastFailure = e;
                log.warn("通道 {} 调用失败，尝试降级：{}", name, e.getMessage());
            }
        }

        throw new AllProvidersUnavailableException(
                anyConfigured ? "通道 " + String.join("/", tried) + " 全部不可用"
                        : "没有任何可用的模型通道", lastFailure);
    }

    private Outcome runOn(LlmProvider provider, List<Map<String, Object>> messages,
                          double temperature, Integer maxTokens, Long userId, ToolGate gate) {

        List<Map<String, Object>> tools = toolService.getToolDefinitions();
        List<ToolInvocation> executions = new ArrayList<>();

        for (int round = 1; round <= MAX_TOOL_ROUNDS; round++) {
            OpenAiCompatClient.ChatTurn turn =
                    client.chat(provider, messages, tools, temperature, maxTokens);

            // 模型不打算调工具 → 这一轮就是最终答复
            if (!turn.hasToolCalls()) {
                return new Outcome(turn.getContent(), executions, null, provider.getName());
            }

            log.info("通道 {} 第 {} 轮请求工具调用 - 共 {} 个：{}",
                    provider.getName(), round, turn.getToolCalls().size(),
                    turn.getToolCalls().stream()
                            .map(OpenAiCompatClient.ToolCall::getName)
                            .toList());

            // 协议要求：含 tool_calls 的 assistant 消息必须原样回传，否则后续请求会被判为非法消息序列
            messages.add(assistantMessageWithToolCalls(turn));

            for (OpenAiCompatClient.ToolCall call : turn.getToolCalls()) {
                Map<String, Object> arguments = parseArguments(call.getArguments());

                if (!gate.allow(call.getName(), arguments)) {
                    log.info("工具调用被拦截，等待老人确认后执行 - userId: {}, tool: {}",
                            userId, call.getName());
                    return new Outcome(turn.getContent(), executions,
                            new ToolInvocation(call.getName(), arguments), provider.getName());
                }

                String result = toolService.execute(userId, call.getName(), call.getArguments());
                // 结果一并记下来：上层要靠它判「这件事到底办成没有」（见 ToolInvocation#result）
                executions.add(new ToolInvocation(call.getName(), arguments, result));
                messages.add(toolResultMessage(call.getId(), result));
            }
        }

        // 轮数用尽：说明模型一直在调工具不收敛，给空内容让上层决定怎么兜底
        log.warn("工具调用达到最大轮数 {} 仍未收敛 - userId: {}", MAX_TOOL_ROUNDS, userId);
        return new Outcome("", executions, null, provider.getName());
    }

    /** 重建含 tool_calls 的 assistant 消息（只保留协议必需字段） */
    private Map<String, Object> assistantMessageWithToolCalls(OpenAiCompatClient.ChatTurn turn) {
        List<Map<String, Object>> rawCalls = new ArrayList<>();
        for (OpenAiCompatClient.ToolCall call : turn.getToolCalls()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", call.getName());
            function.put("arguments", call.getArguments());

            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", call.getId());
            one.put("type", "function");
            one.put("function", function);
            rawCalls.add(one);
        }

        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", turn.getContent().isEmpty() ? null : turn.getContent());
        assistant.put("tool_calls", rawCalls);
        return assistant;
    }

    /** 工具执行结果消息；tool_call_id 必须与请求里的 id 对应 */
    private Map<String, Object> toolResultMessage(String callId, String result) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "tool");
        message.put("tool_call_id", callId);
        message.put("content", result);
        return message;
    }

    /** 参数解析失败按空参数处理：宁可让上层因缺参数而拒掉，也不要猜 */
    private Map<String, Object> parseArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(argumentsJson, ARGUMENT_MAP);
        } catch (Exception e) {
            log.warn("工具参数 JSON 解析失败，按空参数处理：{}", argumentsJson);
            return Map.of();
        }
    }

    private List<Map<String, Object>> copyOfMessages(String baseJson) {
        try {
            return objectMapper.readValue(baseJson, MESSAGE_LIST);
        } catch (Exception e) {
            throw new IllegalStateException("消息列表复制失败", e);
        }
    }
}
