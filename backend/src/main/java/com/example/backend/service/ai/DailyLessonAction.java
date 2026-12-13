package com.example.backend.service.ai;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 「今日养生」这张卡片上，AI 能替老人按的那几个按钮：播报、换一篇、不听了。
 * <p>
 * 这张卡片原名「今日一课」，2026-09-26 按少爷的指示改名：课文讲的是养生科普，
 * 不是上课，「课」字既让老人有负担、也没说清里面是什么。
 * <p>
 * <b>为什么是「替他按按钮」而不是「把课文念出来」</b>（2026-09-26 定）：
 * 老人提出的是「能不能对着麦克风说一句，让它给我念」。最直白的做法是后端把整篇课文塞进
 * 回话里让语音去念 —— 但课文有三四百字，语音合成有长度上限，超了就会念一半或者干脆不出声，
 * 而且同一篇课文在「回话」和「卡片」两处各念一套，声音还不一样。
 * 改成<b>只回一个动作</b>（去念 / 去换），课文仍由卡片那条链路念，
 * 篇幅问题不存在了，两处的声音和内容也天然一致。
 * <p>
 * <b>「不听了」这一档为什么也要有</b>（2026-09-26 加，同日课文改成分段念）：
 * 课文现在是一段一段念的，念完一段会问他「接着念下一段吗」—— 有人问，就得有"不要"这个答案。
 * 缺了它，他说「不听了」会被当成一件新的事交给模型，而模型并不知道他正在听课文，
 * 答出来的话跟他刚说的那句对不上；正在念的那一段也没人停。
 * <p>
 * <b>为什么不必二次确认</b>：念一篇课文、换一篇课文、停下不念，都不改动老人的任何数据，
 * 也不产生"记错了要撤销"的后果。它跟带路（{@link AppModule}）不一样 ——
 * 带路会把屏幕整块翻过去，老人不在首页时会以为自己走丢了，所以那一项要先问一句。
 *
 * @param id     前端认的动作 id，两边必须逐字一致
 * @param label  念给老人听的按钮名（跟卡片上那颗按钮的字保持一致）
 * @param purpose 一句话说清这个动作做了什么，给模型看
 * @param reply  命中之后念给他的那句话
 */
public enum DailyLessonAction {

    SPEAK("speak", "播报",
            "把今天的「今日养生」从头念一遍给他听；老人刚听完一段、说「接着」时要往下念下一段，也是它",
            "好，这就把今天的养生内容念给您听。"),

    REFRESH("refresh", "换一篇",
            "把今天的「今日养生」换一篇新的",
            "好，这就给您换一篇，稍等一下。"),

    STOP("stop", "不听了",
            "老人说不想再往下听了 —— 正在念的那一段就停在这儿，别再念了",
            "好，那就不念了，您什么时候想听再叫我。");

    /** 工具名 */
    public static final String TOOL_NAME = "daily_lesson_action";

    private final String id;
    private final String label;
    private final String purpose;
    private final String reply;

    DailyLessonAction(String id, String label, String purpose, String reply) {
        this.id = id;
        this.label = label;
        this.purpose = purpose;
        this.reply = reply;
    }

    public String id() {
        return id;
    }

    public String label() {
        return label;
    }

    public String purpose() {
        return purpose;
    }

    public String reply() {
        return reply;
    }

    /** 按 id 找动作，找不着就空（跟 {@link AppModule#byId} 一个规矩：认不出就别硬办） */
    public static Optional<DailyLessonAction> byId(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String trimmed = id.trim();
        return Arrays.stream(values()).filter(a -> a.id.equals(trimmed)).findFirst();
    }

    /** 工具参数的枚举值（JSON Schema 的 {@code enum}），模型只能从这几项里挑 */
    public static List<String> ids() {
        return Arrays.stream(values()).map(DailyLessonAction::id).toList();
    }

    /** 给模型看的可选清单，如「播报 / 换一篇 / 不听了」 */
    public static String spokenChoices() {
        return Arrays.stream(values()).map(DailyLessonAction::label).collect(Collectors.joining(" / "));
    }

    /** 工具参数的 JSON Schema：动作只能从白名单里挑 */
    public static Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("action", Map.of(
                "type", "string",
                "description", "要做哪个动作，只能从这几个里选：" + spokenChoices()
                        + "。老人要让念今日养生/养生小知识/今天讲的是什么（说「今日一课」「每日一课」"
                        + "也是指它，那是旧名字，同样照着办）→ 播报；"
                        + "课文是一段一段念的，念完一段会问他接着念吗，他答「接着」「继续」→ 播报；"
                        + "他嫌这篇不想听、要换一个 → 换一篇；"
                        + "他说不听了、别念了、先不念了 → 不听了",
                "enum", ids()));
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", props);
        parameters.put("required", List.of("action"));
        return parameters;
    }
}
