package com.example.backend.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 百度语音合成（TTS）配置类
 */
@Data
@Configuration
@EnableConfigurationProperties
@ConfigurationProperties(prefix = "baidu.tts")
public class BaiduTtsConfig {

    private String appId;

    private String apiKey;

    private String secretKey;

    /**
     * 百度access token获取地址
     */
    private static final String ACCESS_TOKEN_URL = "https://aip.baidubce.com/oauth/2.0/token";

    /**
     * 百度语音合成API地址
     */
    private static final String TTS_URL = "https://tsn.baidu.com/text2audio";

    /**
     * 语速，取值0-15，默认为5
     * <p>
     * 实际取值由前端按档位传（{@code useTTS.js} 把 0.6 映射成 3、1 映射成 5），
     * 这里只是没传时的兜底。
     */
    private int speed = 5;

    /**
     * 音调，取值0-15，默认为5
     */
    private int pitch = 5;

    /**
     * 音量，取值0-15，默认为5
     */
    private int volume = 5;

    /**
     * 发音人（音色）。
     * <p>
     * <b>0=度小美（女声）1=度小宇（男声）3=度逍遥（情感男声）4=度丫丫（童声）</b>，
     * 5003/5118/106/110/111/103 等属「精品音库」（本项目账号已开通，实测 10 个都能合成）。
     * <p>
     * 2026-09-21 由少爷听样音选定 <b>1（度小宇）</b>：原先的 3（度逍遥·情感男声）
     * 情感偏重、语速起伏大，念用药提醒时听着不够清爽。
     * <p>
     * 为什么把这个值挪进配置文件（原来写死在这里）：换音色是<b>纯听感决策</b>，
     * 每次都要重新试听、随时可能再改，而原先 {@code application.properties} 里
     * 只映射了 appId/apiKey/secretKey —— 想换一个音色得改 Java 再重新构建镜像。
     * 现在改成 {@code BAIDU_TTS_PER} 环境变量即可换，不必动代码。
     */
    private int per = 1;

    /**
     * 采样率格式。6 = wav（16k），项目前端按 wav 播放；改它要同步改前端 MIME。
     */
    private int aue = 6;

    public String getAccessTokenUrl() {
        return ACCESS_TOKEN_URL;
    }

    public String getTtsUrl() {
        return TTS_URL;
    }
}
