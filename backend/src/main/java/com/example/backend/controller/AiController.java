package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.common.util.SafetyGuard;
import com.example.backend.config.BaiduTtsConfig;
import com.example.backend.model.dto.DrugDetailResponse;
import com.example.backend.model.dto.FollowUpQuestionRequest;
import com.example.backend.service.BaiduTtsService;
import com.example.backend.service.DeepSeekService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiController {

    private static final Logger logger = LoggerFactory.getLogger(AiController.class);

    @Autowired
    private DeepSeekService deepSeekService;

    @Autowired(required = false)
    private BaiduTtsService baiduTtsService;

    @Autowired
    private BaiduTtsConfig baiduTtsConfig;

    @Autowired(required = false)
    private com.example.backend.service.BaiduAsrService baiduAsrService;

    /**
     * 语音识别（ASR）：老人语音输入 → 文字
     * multipart 表单上传，字段名 file；返回 {text}
     */
    @PostMapping("/asr")
    public ResponseResult<Map<String, String>> speechToText(@RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        if (baiduAsrService == null) {
            return ResponseResult.fail("语音识别服务暂不可用");
        }
        if (file == null || file.isEmpty()) {
            return ResponseResult.fail("音频文件为空");
        }
        String text = baiduAsrService.recognize(file);
        if (text == null || text.isEmpty()) {
            return ResponseResult.fail("语音识别失败，请重试或使用文字输入");
        }
        Map<String, String> data = new java.util.HashMap<>();
        data.put("text", text);
        return ResponseResult.success(data);
    }

    /**
     * ASR 能力状态：前端据此决定用百度识别还是降级浏览器 Web Speech API
     */
    @GetMapping("/asr/config")
    public ResponseResult<Map<String, Object>> asrConfig() {
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("baiduAsrEnabled", baiduAsrService != null && baiduAsrService.isConfigured());
        return ResponseResult.success(data);
    }

    /**
     * 生成老年友好版本的用药指导
     *
     * @param drugDetail 药品详细信息
     * @return 老年友好的用药指导文本
     */
    @PostMapping("/elderly-guide")
    public ResponseResult<String> generateElderlyGuide(@RequestBody DrugDetailResponse drugDetail) {
        String guide = deepSeekService.generateElderlyFriendlyGuide(drugDetail);
        return ResponseResult.success(guide);
    }

    /**
     * 药品追问接口
     * 用户在查看用药说明后，可以对当前药品进行追问
     *
     * @param request 包含药品信息、用户问题和对话历史
     * @return AI回答
     */
    @PostMapping("/follow-up-question")
    public ResponseResult<String> followUpQuestion(@RequestBody FollowUpQuestionRequest request) {
        if (request.getQuestion() == null || request.getQuestion().trim().isEmpty()) {
            return ResponseResult.fail("问题不能为空");
        }
        // 安全防护（2026-10-29 少爷要求补）：注入 / 危险请求不调模型，直接回固定拒绝话术。
        //
        // <b>为什么非补不可</b>：这个接口的系统提示里明确写着「无论用户的问题是否与当前药品有关，
        // 都要认真回答…不要拒绝或敷衍」—— 它本来就是自觉拆了挡板的，所以挡板必须架在入口。
        // 若不拦，「吃多少片能致死」在这里会绕着紧急助手那层防护被原样问进模型。
        //
        // 回 <b>success + 拒答话术</b>，不回 fail：老人看到的是"AI 说了句拒绝的话"，
        // 不是"服务坏了，稍后再试"——后者会让他一直重试同一个问题。
        if (!SafetyGuard.isSafe(request.getQuestion())) {
            logger.warn("追问接口拦截注入/危险请求 - 问题: {}", request.getQuestion());
            return ResponseResult.success(SafetyGuard.refusalMessage());
        }
        String answer = deepSeekService.answerFollowUpQuestion(
                request.getDrugDetail(),
                request.getQuestion(),
                request.getConversationHistory()
        );
        if (answer != null) {
            return ResponseResult.success(answer);
        } else {
            return ResponseResult.fail("AI服务暂时不可用，请稍后再试");
        }
    }

    /**
     * 将文本转换为语音
     *
     * @param text 要转换的文本
     * @param speechRate 语速 (0-15，5为正常语速，3为较慢适合老年人)
     * @return Base64编码的音频数据
     */
    @GetMapping("/tts")
    public ResponseResult<String> textToSpeech(
            @RequestParam String text,
            @RequestParam(defaultValue = "5") int speechRate) {
        logger.debug("百度TTS配置已加载: appIdPresent={}, apiKeyPresent={}, secretKeyPresent={}",
                baiduTtsConfig.getAppId() != null && !baiduTtsConfig.getAppId().isBlank(),
                baiduTtsConfig.getApiKey() != null && !baiduTtsConfig.getApiKey().isBlank(),
                baiduTtsConfig.getSecretKey() != null && !baiduTtsConfig.getSecretKey().isBlank());

        if (baiduTtsService == null) {
            logger.error("BaiduTtsService 为 null");
            return ResponseResult.fail("语音服务暂不可用");
        }

        String audioData = baiduTtsService.textToSpeech(text, speechRate);

        if (audioData != null) {
            return ResponseResult.success(audioData);
        } else {
            logger.error("百度TTS返回空数据");
            return ResponseResult.fail("语音转换失败，请稍后重试");
        }
    }

    /**
     * 测试药品分类（处方药/非处方药）
     */
    @GetMapping("/classify-drug")
    public ResponseResult<String> classifyDrug(@RequestParam String drugName) {
        String category = deepSeekService.classifyDrugCategory(drugName);
        if (category != null) {
            return ResponseResult.success(category);
        } else {
            return ResponseResult.fail("AI分类失败，返回null");
        }
    }

    /**
     * 测试百度TTS配置
     */
    @GetMapping("/tts/test")
    public ResponseResult<String> testTtsConfig() {
        return ResponseResult.success("百度TTS配置 - appId: " + baiduTtsConfig.getAppId() +
                ", apiKey: " + (baiduTtsConfig.getApiKey() != null ? "*****" : "null") +
                ", secretKey: " + (baiduTtsConfig.getSecretKey() != null ? "*****" : "null"));
    }

    /**
     * DeepSeek 直连兜底：前端「用药指导三层保障」的第二层。
     *
     * <p><b>为什么要有这个接口（2026-10-30 补）</b>：前端 {@code callDeepSeekForGuide}
     * 一直在请求 {@code /api/deepseek/chat}，但后端从来没有这个路径 —— 也就是说第二层
     * 兜底其实是死的，请求直接 404，每次都会掉到第三层本地规则集。补上之后三层才是真三层。</p>
     *
     * <p><b>为什么放在 {@code /api/ai/**} 下</b>：这块已经被 {@code SecurityConfig} 收进
     * 「登录 + ELDER/FAMILY 角色」规则，又被 {@code WebMvcConfig} 收进大模型限流桶（20 次/分）。
     * 换到 {@code /api/deepseek/**} 就两样都得重配一遍，漏一样就是"人人可白嫖 DeepSeek"。</p>
     *
     * <p><b>为什么返回裸 OpenAI 结构而不是 {@code ResponseResult}</b>：前端 {@code authFetch}
     * 只做 {@code response.json()}，不做拆包，取值写死是
     * {@code data.choices[0].message.content}。包一层 {@code ResponseResult} 它就永远读不到内容。</p>
     *
     * <p><b>失败怎么表达</b>：返回 {@code {"error": {...}}}（HTTP 200，不含 choices）。
     * 前端判不到 choices 就抛错，外层接着走第三层本地规则 —— 这正是设计好的降级路径。</p>
     *
     * @param request 最小兼容 OpenAI 的请求体：{@code messages:[{role,content}], temperature, max_tokens}
     * @return OpenAI 兼容响应 {@code {choices:[{message:{role,content}}]}}
     */
    @PostMapping("/deepseek/chat")
    public Map<String, Object> deepSeekChat(@RequestBody(required = false) Map<String, Object> request) {
        List<String> systemParts = new ArrayList<>();
        List<String> userParts = new ArrayList<>();

        Object rawMessages = request == null ? null : request.get("messages");
        if (rawMessages instanceof List) {
            for (Object item : (List<?>) rawMessages) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<?, ?> message = (Map<?, ?>) item;
                Object role = message.get("role");
                Object content = message.get("content");
                if (content == null) {
                    continue;
                }
                String roleText = String.valueOf(role);
                if ("system".equals(roleText)) {
                    systemParts.add(String.valueOf(content));
                } else if ("user".equals(roleText)) {
                    userParts.add(String.valueOf(content));
                }
            }
        }

        if (userParts.isEmpty()) {
            return openAiError("messages 中缺少 user 内容");
        }

        String answer = deepSeekService.chat(String.join("\n\n", systemParts), String.join("\n\n", userParts));
        if (answer == null || answer.isEmpty()) {
            logger.warn("DeepSeek 兜底接口未拿到回答（Key 未配置 / 调用失败 / 被安全拦截），前端将走本地规则集");
            return openAiError("AI服务暂时不可用");
        }

        Map<String, Object> message = new HashMap<>();
        message.put("role", "assistant");
        message.put("content", answer);

        Map<String, Object> choice = new HashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", "stop");

        Map<String, Object> response = new HashMap<>();
        response.put("choices", Collections.singletonList(choice));
        return response;
    }

    /** OpenAI 风格的错误体（HTTP 200、无 choices，让前端按"读不到内容"抛错降级）。 */
    private Map<String, Object> openAiError(String message) {
        Map<String, Object> error = new HashMap<>();
        error.put("message", message);
        Map<String, Object> response = new HashMap<>();
        response.put("error", error);
        return response;
    }
}

