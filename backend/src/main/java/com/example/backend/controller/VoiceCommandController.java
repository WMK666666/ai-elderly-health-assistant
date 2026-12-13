package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.model.dto.VoiceCommandResult;
import com.example.backend.service.ai.ScreenContext;
import com.example.backend.service.ai.VoiceCommandService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 语音指令入口（方案 B：独立于知识问答链路）。
 * <p>
 * 前端交互：
 * <pre>
 * 老人按住麦克风说话
 *   → POST /api/ai/asr                 拿到文字
 *   → POST /api/ai/voice/command       判断是「办事」还是「提问」
 *       · type=executed  → 播报 reply 就完了
 *       · type=confirm   → 播报 reply（「您是让我……吗？」），并渲染「好 / 不用了」两个大按钮
 *       · type=knowledge → <b>reply 本身就是答案</b>，直接念给他听。
 *         2026-09-27 起这句答案由后端走问答链路（RAG）取回：查过药品知识库、带得出处、
 *         还带上他的健康档案 —— 前端不用再问一次。想知道出处时，面板上那个
 *         「看详细回答」会把他带到「用药问问」，那边会重新问一遍并把引用列出来。
 *         另外，「这个东西我能不能吃」这类问句在 {@link VoiceCommandService} 里
 *         是被<b>硬拦</b>下来直接走这条路的（不给模型判错成"念一遍课文"的机会）。
 *   → POST /api/ai/voice/confirm       老人在上面那句「您是让我……吗？」之后答「好」或「不用了」
 * </pre>
 * 之所以不复用 {@code /api/rag/ask/stream}：那条链路是 SSE 流式输出，
 * 而工具调用需要先拿到完整的 tool_calls 才能执行，两者在传输层互斥，理由详见
 * {@link VoiceCommandService} 的类注释。
 */
@RestController
@RequestMapping("/api/ai/voice")
public class VoiceCommandController {

    private static final Logger logger = LoggerFactory.getLogger(VoiceCommandController.class);

    private final VoiceCommandService voiceCommandService;

    public VoiceCommandController(VoiceCommandService voiceCommandService) {
        this.voiceCommandService = voiceCommandService;
    }

    /**
     * 处理一句语音指令。
     * 请求体：{@code {"utterance": "一小时后提醒我吃降压药"}}
     * <p>
     * 还可以多带一个 {@code context}：老人按下麦克风时屏幕上正摆着的东西。两件事：
     * <ul>
     *   <li>{@code drugName} —— 药品详情页正展示那一盒，
     *       例如 {@code {"context": {"drugName": "999感冒灵颗粒"}}}；</li>
     *   <li>{@code items} —— 到点窗里从上到下那几行，每行 {@code {kind, label, drugNames}}，
     *       老人照着屏幕念「第一个我扔了」「药3以后不吃了」时靠它对上号。</li>
     * </ul>
     * 它是<b>兜底</b>：老人嘴里报了药名就以他说的为准，只有他一个字都没提时才拿屏幕上的顶上去，
     * 而且补上之后照常走二次确认，把名字念给他核对。详见 {@link ScreenContext}。
     * 老版本的请求体没有这个字段也能照常工作。
     */
    @PostMapping("/command")
    public ResponseResult<VoiceCommandResult> command(@RequestBody Map<String, Object> body) {
        String utterance = body == null ? null : String.valueOf(body.get("utterance"));
        ScreenContext context = ScreenContext.from(rawContext(body));
        Long userId = getCurrentUserId();
        logger.info("收到语音指令 - userId: {}, 原话: {}, 屏幕上的药: {}",
                userId, utterance, context.hasDrugName() ? context.drugName() : "（没有）");
        return ResponseResult.success(voiceCommandService.handle(userId, utterance, context));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rawContext(Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Object context = body.get("context");
        return context instanceof Map ? (Map<String, Object>) context : null;
    }

    /**
     * 老人对二次确认的答复。
     * 请求体：{@code {"accepted": true}} —— true=照做，false=算了
     */
    @PostMapping("/confirm")
    public ResponseResult<VoiceCommandResult> confirm(@RequestBody Map<String, Object> body) {
        boolean accepted = body != null && Boolean.TRUE.equals(body.get("accepted"));
        Long userId = getCurrentUserId();
        logger.info("收到语音确认 - userId: {}, accepted: {}", userId, accepted);
        return ResponseResult.success(voiceCommandService.confirm(userId, accepted));
    }

    /**
     * 获取当前认证用户的ID（数据库主键）；未认证时返回 null，
     * 由服务层统一回一句「请先登录」，避免各处散落判空。
     */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof Long) {
            return (Long) authentication.getPrincipal();
        }
        return null;
    }
}
