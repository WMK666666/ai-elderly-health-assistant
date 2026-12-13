package com.example.backend.service.impl;

import com.example.backend.config.BaiduAsrConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpEntity;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 百度 ASR 服务单测。
 * <p>
 * 守住一条**踩了很久才找出来的接口约定**：百度短语音识别要求
 * <b>URL 上一个查询参数都不带，token 和 cuid 都必须放在 JSON body 里</b>。
 * <p>
 * 为什么值得专门写测试：这条跟网上绝大多数文档（URL 带 cuid &amp; token）
 * 相反。只要有人在 URL 上拼了参数，百度不会报"参数位置不对"，而是
 * 恒定返回 {@code err_no=3311 "param rate invalid."} —— 一句极具误导性的错，
 * 当年就是它把排查方向带偏到"采样率不对"上。所以这里断言死"URL 干净"。
 */
@ExtendWith(MockitoExtension.class)
class BaiduAsrServiceImplTest {

    private static final String ASR_URL = "https://vop.baidu.com/server_api";
    private static final byte[] AUDIO = "FAKE-WAV-BYTES".getBytes(StandardCharsets.UTF_8);

    @Mock private BaiduAsrConfig asrConfig;
    @Mock private RestTemplate restTemplate;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOperations;
    @Mock private MultipartFile file;

    @Spy private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks private BaiduAsrServiceImpl service;

    /** 把配置、Redis token 缓存、上传文件这三样备齐 */
    private void givenReadyRequest(String responseJson) throws Exception {
        when(asrConfig.getApiKey()).thenReturn("fake-ak");
        when(asrConfig.getSecretKey()).thenReturn("fake-sk");
        when(asrConfig.getAsrUrl()).thenReturn(ASR_URL);
        when(asrConfig.getFormat()).thenReturn("wav");
        when(asrConfig.getRate()).thenReturn(16000);
        when(asrConfig.getDevPid()).thenReturn(1537);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn("fake-access-token");

        when(file.isEmpty()).thenReturn(false);
        when(file.getBytes()).thenReturn(AUDIO);
        when(file.getOriginalFilename()).thenReturn("speech.wav");

        when(restTemplate.postForObject(anyString(), any(), eq(String.class))).thenReturn(responseJson);
    }

    @SuppressWarnings("unchecked")
    private HttpEntity<Map<String, Object>> captureRequest() {
        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<HttpEntity<Map<String, Object>>> requestCaptor =
                ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).postForObject(urlCaptor.capture(), requestCaptor.capture(), eq(String.class));

        String url = urlCaptor.getValue();
        // 核心断言：URL 必须干干净净，绝不能出现 ?cuid= / ?token= / ?access_token=
        assertEquals(ASR_URL, url, "URL 上不能带任何查询参数，token 与 cuid 都要放进 JSON body");
        assertFalse(url.contains("?"), "URL 不应含 ? 查询串");
        return requestCaptor.getValue();
    }

    @Test
    void URL不带查询参数且token与cuid都在body里() throws Exception {
        givenReadyRequest("{\"err_no\":0,\"err_msg\":\"success.\",\"result\":[\"我今天的药还剩多少？\"]}");

        String text = service.recognize(file);

        Map<String, Object> body = captureRequest().getBody();
        assertEquals("我今天的药还剩多少？", text);
        assertEquals("fake-access-token", body.get("token"), "token 必须在 body 里");
        assertEquals("elderly-health-assistant", body.get("cuid"), "cuid 必须在 body 里");
        assertEquals(16000, body.get("rate"));
        assertEquals(1, body.get("channel"));
        assertEquals(1537, body.get("dev_pid"));
        assertEquals("wav", body.get("format"));
        assertEquals(AUDIO.length, body.get("len"));
        assertTrue(body.containsKey("speech"), "音频 base64 必须在 body 里");
    }

    @Test
    void 网关层的error_code也要判失败而不是当成识别成功() throws Exception {
        // 这正是当年那个不存在的端点返回的东西：只有 error_code，没有 err_no。
        // 旧代码只判 err_no，asInt(0) 得 0，于是把明确的错误当成了「成功但没结果」。
        givenReadyRequest("{\"error_code\":3,\"error_msg\":\"Unsupported openapi method\"}");

        assertNull(service.recognize(file), "网关层错误必须返回 null，不能被静默吞成成功");
    }

    @Test
    void 识别服务层的err_no非零时返回null() throws Exception {
        givenReadyRequest("{\"err_no\":3311,\"err_msg\":\"param rate invalid.\"}");

        assertNull(service.recognize(file));
    }

    @Test
    void 返回空结果时返回null而不是空串() throws Exception {
        givenReadyRequest("{\"err_no\":0,\"err_msg\":\"success.\",\"result\":[]}");

        assertNull(service.recognize(file));
    }

    @Test
    void 未配置密钥时不发请求() {
        // isConfigured() = 「apiKey 有值 && secretKey 有值」，apiKey 为空即短路，
        // getSecretKey() 不会被调用。严格模式下多 stub 一个会报 UnnecessaryStubbing，
        // 所以这里只 stub apiKey。
        when(asrConfig.getApiKey()).thenReturn("");

        assertNull(service.recognize(file));
        org.mockito.Mockito.verifyNoInteractions(restTemplate);
    }
}
