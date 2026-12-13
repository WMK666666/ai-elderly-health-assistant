package com.example.backend.model.dto;

import java.util.Map;

/**
 * 语音指令的处理结果。
 * <p>
 * 前端（老人端）据 {@code type} 决定接下来做什么，所以类型必须穷举清楚，
 * 不能让前端靠猜：
 * <ul>
 *   <li>{@link #TYPE_EXECUTED} —— 已经替老人办完了，{@code reply} 直接播报</li>
 *   <li>{@link #TYPE_CONFIRM} —— 事情还没做，等老人确认（前端渲染大字号「好 / 不用了」两个按钮）</li>
 *   <li>{@link #TYPE_NEED_INFO} —— 事情还没做，<b>因为老人自己没说全</b>，
 *       {@code reply} 是一句追问，前端播报后等他<b>再说一句话</b>把信息补上。
 *       和 confirm 的区别在于「要老人做什么」：confirm 要的是「好/不用了」两个选项，
 *       这里要的是一句内容，屏幕上不能出现那两个按钮——按「好」按不出药名。</li>
 *   <li>{@link #TYPE_KNOWLEDGE} —— 这不是指令而是提问，前端应转到知识问答（RAG）链路去答</li>
 *   <li>{@link #TYPE_NAVIGATE} —— <b>页面已经翻过去了，但没有动任何数据</b>。
 *       {@code reply} 是念给他听的话（里头带着「进去之后该按哪」），{@code data.tab} 是要去的页面、
 *       {@code data.label} 是页面名。前端据此切页并高亮目标按钮，
 *       <b>不要像 {@code executed} 那样去刷那四份清单</b> —— 他不是办成了什么事，
 *       只是换了个地方站着，刷了也白刷。</li>
 *   <li>{@link #TYPE_REJECTED} —— 老人在确认环节说了「不用了」</li>
 *   <li>{@link #TYPE_REPLAY} —— <b>把上一条播报原样再念一遍</b>（老人说「再说一遍 / 没听清」）。
 *       什么事都没办、什么状态都没动，所以前端只需播报，<b>不要刷那四份清单</b>，
 *       也不要像 knowledge 那样再跑一次问答——他只是没听清，不是又问了一遍。</li>
 *   <li>{@link #TYPE_DEGRADED} —— 模型通道全挂了等异常情况，用兜底话术回一句</li>
 * </ul>
 */
public class VoiceCommandResult {

    public static final String TYPE_EXECUTED = "executed";
    public static final String TYPE_CONFIRM = "confirm";
    public static final String TYPE_NEED_INFO = "needInfo";
    public static final String TYPE_KNOWLEDGE = "knowledge";
    public static final String TYPE_NAVIGATE = "navigate";
    public static final String TYPE_REJECTED = "rejected";
    public static final String TYPE_REPLAY = "replay";
    public static final String TYPE_DEGRADED = "degraded";
    /**
     * 屏幕上某个按钮，由 AI 替老人按下去（2026-09-26 加）。
     * {@code data.action} 是动作 id，见 {@link com.example.backend.service.ai.DailyLessonAction}。
     */
    public static final String TYPE_UI_ACTION = "uiAction";

    /** 结果类型，见类注释 */
    private final String type;
    /** 给老人听/看的一句话（前端可直接送 TTS） */
    private final String reply;
    /** 涉及的工具名；没有工具时为 null */
    private final String toolName;
    /** 由哪一层得出的结论：rule / deepseek / ollama / confirmed */
    private final String source;
    /** 附加上下文（提醒ID、候选人列表等），前端/联调排查用 */
    private final Map<String, Object> data;

    private VoiceCommandResult(String type, String reply, String toolName,
                               String source, Map<String, Object> data) {
        this.type = type;
        this.reply = reply == null ? "" : reply;
        this.toolName = toolName;
        this.source = source;
        this.data = data == null ? Map.of() : data;
    }

    /** 已替老人办好一件事 */
    public static VoiceCommandResult executed(String reply, String toolName, String source, Map<String, Object> data) {
        return new VoiceCommandResult(TYPE_EXECUTED, reply, toolName, source, data);
    }

    /** 事情还没做，等老人确认。reply 是要念给老人复述的那句话 */
    public static VoiceCommandResult needConfirm(String reply, String toolName, Map<String, Object> data) {
        return new VoiceCommandResult(TYPE_CONFIRM, reply, toolName, "confirm", data);
    }

    /**
     * 事情还没做，因为老人自己没说全。reply 是一句追问，等他再说一句话补上。
     * <p>
     * {@code source} 记成 {@code ask}：审计里要能一眼分出「这句话是我在问他」还是
     * 「这句话是我在复述给他确认」，两者都是反问但后续动作完全不同。
     */
    public static VoiceCommandResult needInfo(String reply, String toolName, Map<String, Object> data) {
        return new VoiceCommandResult(TYPE_NEED_INFO, reply, toolName, "ask", data);
    }

    /** 老人没让办事，而是在提问 —— 交给知识问答链路 */
    public static VoiceCommandResult knowledge(String reply, String source) {
        return new VoiceCommandResult(TYPE_KNOWLEDGE, reply, null, source, null);
    }

    /**
     * 页面翻过去了，什么事都没办。
     * <p>
     * {@code toolName} 刻意留空：前端区分"该跳页"靠的是 {@code type}，
     * 这里再塞一个工具名只会多一处要保持同步的字符串。
     * <p>
     * {@code tab} 为空时给空串占位、不抛异常：这表示后端没解析出目标页，
     * 前端拿到空 tab 会原样忽略（只把那句话念完）。一个解析不出来的页面
     * 不该把整条语音链路弄挂 —— 老人还以为系统死了。
     */
    public static VoiceCommandResult navigate(String reply, String tab, String label,
                                              String spot, String source) {
        return new VoiceCommandResult(TYPE_NAVIGATE, reply, null, source,
                Map.of("tab", tab == null ? "" : tab,
                        "label", label == null ? "" : label,
                        // 「进去之后该按哪儿」——真源是 AppModule 的 spot，前端照着它亮光圈。
                        // 空串 = 这一页没有唯一入口，只跳页、不指路（多数页面的正常状态）。
                        "spot", spot == null ? "" : spot));
    }

    /** 老人在确认环节拒绝了 */
    public static VoiceCommandResult rejected(String reply) {
        return new VoiceCommandResult(TYPE_REJECTED, reply, null, "confirm", null);
    }

    /**
     * 把上一条播报原样再念一遍。
     * <p>
     * {@code source} 记成 {@code replay}：审计里要能一眼分出「这句是我在重播」还是
     * 「这句是我刚答的」——两者的回复内容可能一模一样，但只有后者意味着系统真的干了活。
     */
    public static VoiceCommandResult replay(String reply) {
        return new VoiceCommandResult(TYPE_REPLAY, reply, null, "replay", null);
    }

    /** 异常兜底：通道不可用、参数缺失等 */
    public static VoiceCommandResult degraded(String reply) {
        return new VoiceCommandResult(TYPE_DEGRADED, reply, null, null, null);
    }

    /**
     * AI 替老人按了屏幕上一个按钮（念今日一课 / 换一篇）。
     * <p>
     * 这里<b>刻意不带课文内容</b>：念课文这件事仍归卡片那条链路，
     * 后端只说"去按哪一个"。这样既没有把几百字塞进一句回话的篇幅问题，
     * 也不会出现"回话念一遍、按钮念一遍，两处声音不一样"的割裂。
     */
    public static VoiceCommandResult uiAction(String reply, String action, String source) {
        return new VoiceCommandResult(TYPE_UI_ACTION, reply, null, source,
                Map.of("action", action == null ? "" : action));
    }

    public String getType() {
        return type;
    }

    public String getReply() {
        return reply;
    }

    public String getToolName() {
        return toolName;
    }

    public String getSource() {
        return source;
    }

    public Map<String, Object> getData() {
        return data;
    }
}
