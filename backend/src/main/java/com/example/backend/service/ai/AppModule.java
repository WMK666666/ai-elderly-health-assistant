package com.example.backend.service.ai;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 老人端有哪些功能页面，每个页面<b>是干什么的</b>，以及进去之后<b>该按哪里</b>。
 * <p>
 * 这是「AI 能带老人去哪」的唯一真源，三个地方共用它：
 * <ol>
 *   <li>{@link #ids()} 生成 {@code open_module} 工具的参数枚举 —— 模型只能从这几项里挑，
 *       编不出一个不存在的页面；</li>
 *   <li>{@link #describeAll()} 附进系统提示词 —— 模型讲「某页是干什么的」用的是这里的原话，
 *       <b>不是它自己以为这页应该能干什么</b>。承诺一个不存在的功能，比不回答更糟；</li>
 *   <li>{@link #labelOf(String)} 给确认话术取页面名。</li>
 * </ol>
 * <b>维护规则：加一个页面 = 这里加一项 + 前端 {@code App.js} 的 {@code activeTab} 支持它。</b>
 * 两边 id 必须逐字一致，否则会跳到一片空白。{@code AppModuleTest} 钉住了这一点。
 * <p>
 * <b>为什么白名单是写死的，而不是让模型自由发挥：</b>
 * 老人端只有这 8 个页面。让模型自己拼一个页面名出来，运气好是跳错地方，
 * 运气不好就是一片白屏 —— 而他正是不认字、只能听声音的那个用户，
 * 白屏对他没有任何自救手段。宁可跳不过去，也不能跳到一个不存在的地方。
 * <p>
 * <b>刻意不含「识别结果」页</b>：那个页面要先把照片传上去、识别出结果才有内容，
 * 直接跳过去只会是空的。它得由「识别药品」页自然走过去，不能当入口。
 *
 * @param id       前端 {@code activeTab} 的值，两边必须逐字一致
 * @param label    屏幕上的名字，也是念给他听的名字（与页面标题一致，不另起一套说法）
 * @param purpose  一句话说清「这页是干什么的」，是讲模块用途时的权威原话
 * @param spot     进去之后要高亮的那个元素（前端 {@code data-spot} 的值）；
 *                 没有明确「该按哪个」的页面给 null，这时只跳页、不指路
 * @param spotHint 念给他听的操作提示（如「您看屏幕中间那个方框，点一下就能拍照」）；
 *                 与 {@code spot} 同时为空
 */
public enum AppModule {

    HOME("home", "首页",
            "看今天该吃哪些药，想用别的功能也从这一页进去",
            null, null),

    UPLOAD("upload", "识别药品",
            "拍一张药盒的照片，我帮您认出这是什么药、该怎么吃",
            "upload",
            "您看屏幕中间那个方框，点一下就能拍照或者选照片。"),

    EXPLANATION("explanation", "用药说明",
            "看每种药的详细说明和注意事项",
            null, null),

    CONFLICT("conflict", "冲突检测",
            "看您正在吃的这些药之间有没有互相冲突",
            null, null),

    CALENDAR("calendar", "用药日历",
            "看今天和这几天每天该在什么时候吃哪几种药",
            null, null),

    HEALTH("health", "健康记录",
            "记录和查看您平时量的血压、血糖",
            "health",
            "您看上面那两颗按钮，点「记血压」就能把数记进来。"),

    DRUGS("drugs", "药箱管理",
            "看药箱里还有哪些药、还剩多少、什么时候过期",
            "drugs",
            "您看屏幕上「添加新药」那个按钮，点它就能把新药记进来。"),

    EMERGENCY("emergency", "紧急助手",
            "情况紧急时一键呼叫家人，也能看急救处理办法",
            null, null);

    /** 工具名。导航这个动作走的是工具调用，跟其它 19 个工具同一条路 */
    public static final String TOOL_NAME = "open_module";

    private final String id;
    private final String label;
    private final String purpose;
    private final String spot;
    private final String spotHint;

    AppModule(String id, String label, String purpose, String spot, String spotHint) {
        this.id = id;
        this.label = label;
        this.purpose = purpose;
        this.spot = spot;
        this.spotHint = spotHint;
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

    public String spot() {
        return spot;
    }

    public String spotHint() {
        return spotHint;
    }

    /**
     * 按 id 找页面，找不着就空。
     * <p>
     * <b>找不到时返回空而不是抛异常，也不要退回默认页</b>：模型偶尔会拼一个
     * 近似的 id（「medicineBox」这种），这时该做的是如实告诉老人「我没找到这个功能」，
     * 而不是把他送到一个不是他要去的页面 —— 他会以为系统坏了。
     */
    public static Optional<AppModule> byId(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String trimmed = id.trim();
        return Arrays.stream(values()).filter(m -> m.id.equals(trimmed)).findFirst();
    }

    /** 工具参数的枚举值（JSON Schema 的 {@code enum}） */
    public static List<String> ids() {
        return Arrays.stream(values()).map(AppModule::id).toList();
    }

    /** 给模型看的可选清单，如「首页 / 识别药品 / 用药说明 / …」 */
    public static String spokenChoices() {
        return Arrays.stream(values()).map(AppModule::label).collect(Collectors.joining(" / "));
    }

    /**
     * 附进系统提示词的模块清单 —— 模型讲「这页是干什么的」时的<b>唯一</b>依据。
     * <p>
     * 带上用途而不是只给名字，是因为老人问的常常是用途（「药箱管理有什么用」），
     * 只给名字等于逼模型自己编一个用途出来。
     */
    public static String describeAll() {
        StringBuilder sb = new StringBuilder();
        sb.append("老人端一共有这几个功能页面（回答「某功能是干什么的」时只能照着这里说，不要自己发挥）：\n");
        for (AppModule module : values()) {
            sb.append("- ").append(module.label).append("：").append(module.purpose).append('\n');
        }
        return sb.toString();
    }

    /** 页面名。id 认不出来时给一句兜底的话，永远不返回 null（null 会被念成「null」） */
    public static String labelOf(String id) {
        return byId(id).map(AppModule::label).orElse("那个功能");
    }

    /**
     * 确认话术：<b>把用途一起念出来</b>。
     * <p>
     * 这一点是刻意的：老人问「药箱管理是干什么的」，我们的回应是「要我带您过去吗」。
     * 他要是答「不用了」（只想知道是啥，不想现在过去），那这一问里必须已经含着答案，
     * 否则他一无所获 —— 问了、也没去成、还是不知道那是干什么的。
     * 于是"用途"放在问句前半截，"要不要带路"放在后半截，答哪个他都不亏。
     */
    public static String confirmQuestion(String id) {
        return byId(id)
                .map(m -> "「" + m.label + "」是用来" + m.purpose + "的。要我带您过去看看吗？")
                .orElse("我没找到这个功能。您是想到哪个页面去？");
    }

    /**
     * 跳页之后念给他的那句话。
     * <p>
     * 有 {@code spotHint} 时一并念出「该按哪里」——<b>这是本功能对不认字的老人真正的价值所在</b>：
     * 光把页面翻过去，他站在那儿还是不知道点哪个，等于没帮上。
     */
    public static String replyFor(AppModule module) {
        String head = "好，到「" + module.label + "」页面了。";
        if (module.spotHint == null || module.spotHint.isBlank()) {
            return head + "您看看屏幕，需要我做什么跟我说。";
        }
        return head + module.spotHint;
    }
}
