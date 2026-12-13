package com.example.backend.service.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

/**
 * 挂在 {@code aiRestTemplate} 上的用量采集拦截器。
 * <p>
 * <b>为什么选拦截器，而不是在每个调用点埋点：</b>
 * 模型调用散布在 {@code OpenAiCompatClient}（语音/文字主链路）、{@code DeepSeekServiceImpl}
 * （药名提取、药品详情、用药说明、追问、冲突分析 5 处）、{@code RagEmbeddingService} 等处。
 * 逐处埋点迟早漏一处，而漏掉的那一处正是你会怀疑数字不对的地方。
 * 这里是所有请求的必经之路，一次覆盖。
 * <p>
 * <b>只处理 {@code /chat/completions}：</b> 同一个客户端还发 ASR、TTS、embedding 请求，
 * 它们没有 {@code usage} 字段（或者含义不同），不能按 token 记账。
 * <p>
 * <b>⚠️ 流式（SSE）必须原样放行：</b> 一旦在这里把响应体读完，接口的回调就拿不到增量了，
 * 打字机效果会退化成"等全部生成完再一次性吐出来"。流式的用量由
 * {@code DeepSeekServiceImpl#chatStream} 自己从最后一块里解析。
 */
@Component
public class UsageCapturingInterceptor implements ClientHttpRequestInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(UsageCapturingInterceptor.class);

    private final ObjectMapper objectMapper;
    private final AiUsageRecorder recorder;

    public UsageCapturingInterceptor(ObjectMapper objectMapper, AiUsageRecorder recorder) {
        this.objectMapper = objectMapper;
        this.recorder = recorder;
    }

    @Override
    public ClientHttpResponse intercept(org.springframework.http.HttpRequest request, byte[] body,
                                        ClientHttpRequestExecution execution) throws IOException {
        long startedAt = System.currentTimeMillis();
        ClientHttpResponse response = execution.execute(request, body);

        URI uri = request.getURI();
        if (!isChatCompletion(uri)) {
            return response;
        }
        MediaType contentType = response.getHeaders().getContentType();
        if (contentType != null && MediaType.TEXT_EVENT_STREAM.includes(contentType)) {
            // 流式：读干会破坏增量回调，交给 chatStream 自己记
            return response;
        }

        byte[] payload;
        try {
            payload = StreamUtils.copyToByteArray(response.getBody());
        } catch (IOException exception) {
            logger.warn("AI 响应体读取失败，本次用量不计: {}", exception.getClass().getSimpleName());
            return response;
        }

        int latencyMs = (int) (System.currentTimeMillis() - startedAt);
        boolean success = response.getRawStatusCode() < 400;
        capture(request, payload, latencyMs, success);
        return new BufferedResponse(response, payload);
    }

    private void capture(org.springframework.http.HttpRequest request, byte[] payload,
                         int latencyMs, boolean success) {
        try {
            JsonNode root = payload.length == 0 ? null : objectMapper.readTree(payload);
            JsonNode usage = root == null ? null : root.path("usage");
            if (usage == null || usage.isMissingNode() || usage.isNull()) {
                if (!success) {
                    // 失败也算一次调用（多半没扣 token，但要让人看得见"今天失败了几次"）
                    AiUsageContext.countModelCall();
                    recorder.record(AiUsageContext.entry(), AiUsageContext.userId(),
                            providerOf(request.getURI()), null, 0, 0, 0, latencyMs, false, false);
                }
                return;
            }
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            // DeepSeek 用 prompt_cache_hit_tokens；OpenAI 系用 prompt_tokens_details.cached_tokens
            int cachedTokens = usage.path("prompt_cache_hit_tokens").asInt(
                    usage.path("prompt_tokens_details").path("cached_tokens").asInt(0));
            String model = root.path("model").asText(null);

            AiUsageContext.countModelCall();
            recorder.record(AiUsageContext.entry(), AiUsageContext.userId(), providerOf(request.getURI()),
                    model, promptTokens, cachedTokens, completionTokens, latencyMs, success, false);
        } catch (Exception exception) {
            logger.warn("AI 用量解析失败（不影响本次调用）: {}", exception.getClass().getSimpleName());
        }
    }

    private static boolean isChatCompletion(URI uri) {
        String path = uri.getPath();
        return path != null && path.endsWith("/chat/completions");
    }

    /**
     * 通道名：DeepSeek 走公网域名，Ollama 跑在宿主机 / 容器网段。
     * 认不出来就记主机名 —— 宁可难看，也不要编一个"已知通道"。
     */
    private static String providerOf(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        if (host.contains("deepseek")) {
            return "deepseek";
        }
        if (host.startsWith("127.") || host.equals("localhost") || host.contains("host.docker.internal")) {
            return "ollama";
        }
        return host.isEmpty() ? "unknown" : host;
    }

    /** 已经读进内存的响应，重新包一层给 RestTemplate 继续解析。 */
    private static final class BufferedResponse implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final byte[] payload;

        private BufferedResponse(ClientHttpResponse delegate, byte[] payload) {
            this.delegate = delegate;
            this.payload = payload;
        }

        @Override
        public HttpStatus getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public int getRawStatusCode() throws IOException {
            return delegate.getRawStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(payload);
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }
    }
}
