package com.example.backend.config;

import com.example.backend.service.monitor.UsageCapturingInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.util.List;

/**
 * RestTemplate 配置类
 */
@Configuration
public class RestTemplateConfig {

    /** AI 用量的采集口：所有模型调用都从这个客户端出去，挂在这里一次覆盖全部调用点 */
    @Autowired
    private UsageCapturingInterceptor usageCapturingInterceptor;

    @Value("${rest.connection-timeout:10000}")
    private int connectionTimeout;

    @Value("${rest.read-timeout:30000}")
    private int readTimeout;

    @Value("${ai.rest.connection-timeout:10000}")
    private int aiConnectionTimeout;

    @Value("${ai.rest.read-timeout:120000}")
    private int aiReadTimeout;

    @Value("${tts.rest.connection-timeout:10000}")
    private int ttsConnectionTimeout;

    @Value("${tts.rest.read-timeout:30000}")
    private int ttsReadTimeout;

    /**
     * 通用 RestTemplate
     */
    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectionTimeout);
        factory.setReadTimeout(readTimeout);

        RestTemplate restTemplate = new RestTemplate();
        restTemplate.setRequestFactory(factory);

        return restTemplate;
    }

    /**
     * AI服务专用 RestTemplate（较长读取超时，适配大模型响应）
     */
    @Bean
    public RestTemplate aiRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(aiConnectionTimeout);
        factory.setReadTimeout(aiReadTimeout);

        RestTemplate restTemplate = new RestTemplate();
        restTemplate.setRequestFactory(factory);
        // 只挂采集拦截器：它按 URL 过滤，非 /chat/completions 的请求（ASR/TTS/embedding）原样放行
        restTemplate.setInterceptors(List.of(usageCapturingInterceptor));

        return restTemplate;
    }

    /**
     * TTS服务专用 RestTemplate
     */
    @Bean
    public RestTemplate ttsRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(ttsConnectionTimeout);
        factory.setReadTimeout(ttsReadTimeout);

        RestTemplate restTemplate = new RestTemplate();
        restTemplate.setRequestFactory(factory);

        return restTemplate;
    }
}
