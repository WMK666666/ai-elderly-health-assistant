package com.example.backend.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class RateLimitInterceptorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, java.util.List.of()));
    }

    @Test
    void usesAuthenticatedPrincipalInsteadOfClientSuppliedUserId() throws Exception {
        RateLimitInterceptor interceptor = new RateLimitInterceptor(objectMapper);
        loginAs(42L);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/ai/chat");
        request.addHeader("X-User-Id", "attacker");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 用常量当基准，别硬写数字：阈值改一次（2026-09-22 已由 10 提到 20）就得想起来改这里
        int limit = RateLimitInterceptor.MAX_REQUESTS_PER_MINUTE;
        for (int i = 0; i < limit; i++) {
            assertTrue(interceptor.preHandle(request, response, mock(Object.class)));
        }
        assertFalse(interceptor.preHandle(request, response, mock(Object.class)));
        assertEquals(429, response.getStatus());
    }

    /**
     * 匿名请求必须退回按 IP 记账。
     * <p>
     * Spring Security 的 AnonymousAuthenticationToken 的 isAuthenticated() 是 true，
     * 不排掉就会让所有未登录请求共用 "user:anonymousUser" 一个桶 ——
     * 一个人刷满，全体未登录用户一起被挡。2026-10-22 在 Redis 里看到这个 key 才暴露。
     */
    @Test
    void anonymousRequestsFallBackToIpInsteadOfOneSharedBucket() throws Exception {
        RateLimitInterceptor interceptor = new RateLimitInterceptor(objectMapper);
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "anonymous-key", "anonymousUser",
                java.util.List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

        MockHttpServletRequest first = new MockHttpServletRequest("GET", "/api/ai/asr/config");
        first.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        for (int i = 0; i < RateLimitInterceptor.MAX_REQUESTS_PER_MINUTE; i++) {
            assertTrue(interceptor.preHandle(first, firstResponse, mock(Object.class)));
        }
        assertFalse(interceptor.preHandle(first, firstResponse, mock(Object.class)));

        MockHttpServletRequest second = new MockHttpServletRequest("GET", "/api/ai/asr/config");
        second.setRemoteAddr("10.0.0.2");
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(second, secondResponse, mock(Object.class)),
                "另一个 IP 不该被连坐");
    }

    @Test
    void mediaBucketAllowsNinetyThenRejects() throws Exception {
        RateLimitInterceptor media = new RateLimitInterceptor(objectMapper,
                RateLimitInterceptor.BUCKET_MEDIA, RateLimitInterceptor.MEDIA_REQUESTS_PER_MINUTE);
        loginAs(7L);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/ai/tts");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 90 是少爷 2026-10-22 定的额度：一轮语音 3 次，够老人连说 30 句
        for (int i = 0; i < RateLimitInterceptor.MEDIA_REQUESTS_PER_MINUTE; i++) {
            assertTrue(media.preHandle(request, response, mock(Object.class)),
                    "第 " + (i + 1) + " 次媒体请求不该被挡");
        }
        assertFalse(media.preHandle(request, response, mock(Object.class)));
        assertEquals(429, response.getStatus());
    }

    /**
     * 两桶必须各算各的账。
     * <p>
     * 这是整次改造的核心回归：若共用一个计数，TTS/ASR 会把大模型的 20 次额度吃光，
     * 老人说两句话就撞 429 —— 正是 2026-09-22 把播报/识别摘出大模型桶的原因。
     */
    @Test
    void exhaustingLlmBucketDoesNotBlockMediaBucket() throws Exception {
        RateLimitInterceptor llm = new RateLimitInterceptor(objectMapper);
        RateLimitInterceptor media = new RateLimitInterceptor(objectMapper,
                RateLimitInterceptor.BUCKET_MEDIA, RateLimitInterceptor.MEDIA_REQUESTS_PER_MINUTE);
        loginAs(9L);

        MockHttpServletRequest llmRequest = new MockHttpServletRequest("POST", "/api/ai/voice/command");
        MockHttpServletResponse llmResponse = new MockHttpServletResponse();
        for (int i = 0; i < RateLimitInterceptor.MAX_REQUESTS_PER_MINUTE; i++) {
            assertTrue(llm.preHandle(llmRequest, llmResponse, mock(Object.class)));
        }
        // 大模型桶已耗尽
        assertFalse(llm.preHandle(llmRequest, llmResponse, mock(Object.class)));

        // 同一个人，播报照样能出去
        MockHttpServletRequest ttsRequest = new MockHttpServletRequest("GET", "/api/ai/tts");
        MockHttpServletResponse ttsResponse = new MockHttpServletResponse();
        assertTrue(media.preHandle(ttsRequest, ttsResponse, mock(Object.class)),
                "大模型桶撞满后，播报不该被一起连坐");
        assertEquals(200, ttsResponse.getStatus());
    }
}
