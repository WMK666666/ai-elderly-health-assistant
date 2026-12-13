package com.example.backend.controller;

import com.example.backend.service.DeepSeekService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/ai/deepseek/chat} 的响应契约（2026-10-30 补接口时加）。
 *
 * <p><b>为什么要专门钉形状</b>：前端 {@code callDeepSeekForGuide} 取值写死是
 * {@code data.choices[0].message.content}，而且 {@code authFetch} <b>不做拆包</b>。
 * 只要后端顺手包了一层 {@code ResponseResult}（本控制器其他接口都是这么写的），
 * 前端就永远读不到内容、每次都掉到第三层本地规则 —— 接口"通了"但兜底"没生效"，
 * 是最难发现的那种半成功。所以这里断言的是<b>前端真正会读的那个键</b>。</p>
 *
 * <p>第二条钉降级路径：拿不到回答时<b>不许</b>出现 {@code choices}，
 * 前端判不到 choices 才会抛错、外层才接着走本地规则集。</p>
 */
@ExtendWith(MockitoExtension.class)
class AiControllerDeepSeekChatTest {

    @Mock
    private DeepSeekService deepSeekService;

    private AiController controller;

    @BeforeEach
    void setUp() {
        controller = new AiController();
        ReflectionTestUtils.setField(controller, "deepSeekService", deepSeekService);
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new HashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private static Map<String, Object> requestWith(List<Map<String, Object>> messages) {
        Map<String, Object> request = new HashMap<>();
        request.put("messages", messages);
        request.put("model", "deepseek-chat");
        return request;
    }

    @Test
    @DisplayName("成功时返回 OpenAI 结构：choices[0].message.content 能读出文本")
    void successReturnsOpenAiCompatibleShape() {
        when(deepSeekService.chat(anyString(), eq("请解释阿司匹林怎么吃"))).thenReturn("【这是什么药】解热镇痛药");

        Map<String, Object> response = controller.deepSeekChat(
                requestWith(Arrays.asList(message("user", "请解释阿司匹林怎么吃"))));

        Object choices = response.get("choices");
        assertNotNull(choices, "响应里必须有 choices，否则前端 data.choices[0] 直接是 undefined");
        assertTrue(choices instanceof List, "choices 必须是数组");
        Map<?, ?> first = (Map<?, ?>) ((List<?>) choices).get(0);
        Map<?, ?> message = (Map<?, ?>) first.get("message");
        assertEquals("assistant", message.get("role"));
        assertEquals("【这是什么药】解热镇痛药", message.get("content"));
        assertFalse(response.containsKey("error"));
    }

    @Test
    @DisplayName("system 与 user 分开传：system 走第一个参数，不许被拼进 userPrompt 冒充用户发言")
    void systemAndUserMessagesArePassedSeparately() {
        when(deepSeekService.chat(eq("你是药师"), eq("阿司匹林怎么吃"))).thenReturn("饭后再吃");

        controller.deepSeekChat(requestWith(Arrays.asList(
                message("system", "你是药师"),
                message("user", "阿司匹林怎么吃"))));

        verify(deepSeekService).chat("你是药师", "阿司匹林怎么吃");
    }

    @Test
    @DisplayName("AI 拿不到回答时不给 choices，只给 error，让前端降级到本地规则集")
    void nullAnswerFallsBackWithoutChoices() {
        when(deepSeekService.chat(anyString(), anyString())).thenReturn(null);

        Map<String, Object> response = controller.deepSeekChat(
                requestWith(Arrays.asList(message("user", "阿司匹林怎么吃"))));

        assertFalse(response.containsKey("choices"), "读不到内容时必须没有 choices，前端才会抛错降级");
        assertNotNull(response.get("error"));
    }

    @Test
    @DisplayName("messages 里没有 user 内容时直接返回 error，且不调用模型（不许白烧 token）")
    void emptyUserContentShortCircuits() {
        Map<String, Object> response = controller.deepSeekChat(requestWith(Arrays.asList(
                message("system", "你是药师"))));

        assertNotNull(response.get("error"));
        assertFalse(response.containsKey("choices"));
        verify(deepSeekService, never()).chat(anyString(), anyString());
    }

    @Test
    @DisplayName("请求体为 null 或 messages 缺失时不抛 NPE")
    void missingBodyIsHandled() {
        assertNotNull(controller.deepSeekChat(null).get("error"));
        assertNotNull(controller.deepSeekChat(new HashMap<>()).get("error"));
    }
}
