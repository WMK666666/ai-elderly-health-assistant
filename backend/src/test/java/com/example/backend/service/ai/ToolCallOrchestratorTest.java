package com.example.backend.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ToolCallOrchestrator 单测。
 * <p>
 * 这是紧急助手链路与语音指令链路共用的核心循环，重点验证四件事：
 * <ol>
 *   <li><b>通道降级</b>：主力不可用要换下一个，全挂才抛异常；</li>
 *   <li><b>消息列表隔离</b>：降级换通道时不能把上一个通道留下的 assistant/tool 消息带过去
 *       （消息序列非法会被服务端直接拒掉），也不能改动调用方传进来的原始列表；</li>
 *   <li><b>执行前拦截</b>：闸门返回 false 时工具<b>不得执行</b>，动作要原样交回上层；</li>
 *   <li><b>轮数上限</b>：模型反复调工具不收敛时必须停下来，不能把老人一直晾着。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class ToolCallOrchestratorTest {

    @Mock private LlmProviderRegistry providerRegistry;
    @Mock private OpenAiCompatClient client;
    @Mock private AiToolService toolService;

    private ToolCallOrchestrator orchestrator;

    private final LlmProvider deepseek =
            new LlmProvider("deepseek", "https://api.deepseek.com/v1", "sk-test", "deepseek-chat", true);
    private final LlmProvider ollama =
            new LlmProvider("ollama", "http://host.docker.internal:11434/v1", "ollama", "qwen2.5:7b", true);

    @BeforeEach
    void setUp() {
        orchestrator = new ToolCallOrchestrator(providerRegistry, client, toolService, new ObjectMapper());
    }

    @Test
    void 无工具调用_直接返回自然语言内容() {
        onlyChannel(deepseek);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("今天有 2 条提醒", List.of()));

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(messages(), 0.1, 200, 1L);

        assertEquals("今天有 2 条提醒", outcome.getContent());
        assertFalse(outcome.hasExecution());
        assertFalse(outcome.hasBlocked());
        assertEquals("deepseek", outcome.getProviderName());
        verify(toolService, never()).execute(any(), any(), any());
    }

    @Test
    void 命中工具_执行后把结果回传再收敛_并解析出参数供复述用() {
        onlyChannel(deepseek);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("", List.of(toolCall("call_1", "create_reminder", "{\"content\":\"吃降压药\"}"))))
                .thenReturn(turn("好的，到点我会提醒您", List.of()));
        when(toolService.execute(1L, "create_reminder", "{\"content\":\"吃降压药\"}"))
                .thenReturn("{\"success\":true,\"message\":\"已定好\"}");

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(messages(), 0.1, 200, 1L);

        assertEquals("好的，到点我会提醒您", outcome.getContent());
        assertEquals(1, outcome.getExecutions().size());
        assertEquals("create_reminder", outcome.getExecutions().get(0).getToolName());
        // 参数被解析成 Map：二次确认要靠它把「几点提醒什么事」复述给老人
        assertEquals("吃降压药", outcome.getExecutions().get(0).argumentAsText("content"));
        verify(toolService).execute(1L, "create_reminder", "{\"content\":\"吃降压药\"}");
    }

    @Test
    void 闸门拦截_工具不得执行且动作原样交回() {
        onlyChannel(deepseek);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("", List.of(toolCall("call_1", "create_reminder",
                        "{\"content\":\"吃降压药\",\"delayMinutes\":30}"))));

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(
                messages(), 0.1, 200, 1L, (toolName, arguments) -> false);

        assertTrue(outcome.hasBlocked(), "闸门拒绝后应把动作交回上层");
        assertFalse(outcome.hasExecution());
        assertEquals("create_reminder", outcome.getBlocked().getToolName());
        assertEquals(30, outcome.getBlocked().getArguments().get("delayMinutes"));
        verify(toolService, never()).execute(any(), any(), any());
    }

    @Test
    void 闸门只拦写操作_读操作照常执行() {
        onlyChannel(deepseek);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("", List.of(toolCall("c1", "query_today_reminders", "{}"))))
                .thenReturn(turn("今天有 1 条", List.of()));
        when(toolService.execute(1L, "query_today_reminders", "{}")).thenReturn("{\"success\":true}");

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(
                messages(), 0.1, 200, 1L, (toolName, arguments) -> true);

        assertFalse(outcome.hasBlocked());
        assertEquals(1, outcome.getExecutions().size());
        verify(toolService).execute(1L, "query_today_reminders", "{}");
    }

    @Test
    void 主力通道不可用_降级到下一通道() {
        when(providerRegistry.getChain()).thenReturn(List.of("deepseek", "ollama"));
        when(providerRegistry.get("deepseek")).thenReturn(deepseek);
        when(providerRegistry.get("ollama")).thenReturn(ollama);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenThrow(new OpenAiCompatClient.ProviderUnavailableException("超时"));
        when(client.chat(eq(ollama), any(), any(), anyDouble(), any()))
                .thenReturn(turn("本地回答", List.of()));

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(messages(), 0.1, 200, 1L);

        assertEquals("ollama", outcome.getProviderName());
        assertEquals("本地回答", outcome.getContent());
    }

    @Test
    void 降级换通道时_不能带上一个通道留下的消息也不能改动入参() {
        when(providerRegistry.getChain()).thenReturn(List.of("deepseek", "ollama"));
        when(providerRegistry.get("deepseek")).thenReturn(deepseek);
        when(providerRegistry.get("ollama")).thenReturn(ollama);
        // 主力先要求调工具（此时它会往自己的消息副本里追加 assistant/tool 消息），第二轮才炸
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("", List.of(toolCall("c1", "query_medicine_box", "{}"))))
                .thenThrow(new OpenAiCompatClient.ProviderUnavailableException("第二轮超时"));
        when(toolService.execute(any(), eq("query_medicine_box"), any())).thenReturn("{\"success\":true}");
        when(client.chat(eq(ollama), any(), any(), anyDouble(), any()))
                .thenReturn(turn("本地回答", List.of()));

        List<Map<String, Object>> original = messages();
        orchestrator.run(original, 0.1, 200, 1L);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(client).chat(eq(ollama), captor.capture(), any(), anyDouble(), any());

        assertEquals(1, captor.getValue().size(),
                "降级后的通道必须拿到干净的消息列表，否则服务端会因消息序列非法而报错");
        assertEquals(1, original.size(), "不得改动调用方传进来的消息列表");
    }

    @Test
    void 链路里的rule_被跳过且未配置的通道被跳过() {
        when(providerRegistry.getChain()).thenReturn(List.of("rule", "deepseek", "ollama"));
        // deepseek 没配 url/key → available=false，应被跳过
        when(providerRegistry.get("deepseek"))
                .thenReturn(new LlmProvider("deepseek", "", "", "deepseek-chat", true));
        when(providerRegistry.get("ollama")).thenReturn(ollama);
        when(client.chat(eq(ollama), any(), any(), anyDouble(), any()))
                .thenReturn(turn("本地回答", List.of()));

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(messages(), 0.1, 200, 1L);

        assertEquals("ollama", outcome.getProviderName());
        verify(client, never()).chat(eq(deepseek), any(), any(), anyDouble(), any());
    }

    @Test
    void 全部通道不可用_抛异常交由上层兜底() {
        onlyChannel(deepseek);
        when(client.chat(any(), any(), any(), anyDouble(), any()))
                .thenThrow(new OpenAiCompatClient.ProviderUnavailableException("网络不可达"));

        assertThrows(ToolCallOrchestrator.AllProvidersUnavailableException.class,
                () -> orchestrator.run(messages(), 0.1, 200, 1L));
    }

    @Test
    void 一个通道都没配置_也抛异常而不是静默返回空() {
        when(providerRegistry.getChain()).thenReturn(List.of("rule"));

        assertThrows(ToolCallOrchestrator.AllProvidersUnavailableException.class,
                () -> orchestrator.run(messages(), 0.1, 200, 1L));
    }

    @Test
    void 模型反复调工具不收敛_达到上限就停() {
        onlyChannel(deepseek);
        when(client.chat(eq(deepseek), any(), any(), anyDouble(), any()))
                .thenReturn(turn("", List.of(toolCall("c1", "query_today_reminders", "{}"))));
        when(toolService.execute(any(), eq("query_today_reminders"), any())).thenReturn("{\"success\":true}");

        ToolCallOrchestrator.Outcome outcome = orchestrator.run(
                messages(), 0.1, 200, 1L, (toolName, arguments) -> true);

        assertEquals(ToolCallOrchestrator.MAX_TOOL_ROUNDS, outcome.getExecutions().size(),
                "轮数必须被封顶，否则模型不收敛时老人要一直等");
        assertEquals("", outcome.getContent());
    }

    @Test
    void 急救链路常量_不含本地小模型() {
        assertFalse(ToolCallOrchestrator.SAFETY_CRITICAL_CHAIN.contains("ollama"),
                "急救链路不得降级到本地小模型：它给错建议比人工审核过的离线话术危险");
        assertTrue(ToolCallOrchestrator.SAFETY_CRITICAL_CHAIN.contains("deepseek"));
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    private void onlyChannel(LlmProvider provider) {
        when(providerRegistry.getChain()).thenReturn(List.of(provider.getName()));
        when(providerRegistry.get(provider.getName())).thenReturn(provider);
    }

    private List<Map<String, Object>> messages() {
        List<Map<String, Object>> messages = new ArrayList<>();
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", "一小时后提醒我吃降压药");
        messages.add(user);
        return messages;
    }

    private OpenAiCompatClient.ChatTurn turn(String content, List<OpenAiCompatClient.ToolCall> calls) {
        return new OpenAiCompatClient.ChatTurn(content, calls);
    }

    private OpenAiCompatClient.ToolCall toolCall(String id, String name, String arguments) {
        return new OpenAiCompatClient.ToolCall(id, name, arguments);
    }
}
