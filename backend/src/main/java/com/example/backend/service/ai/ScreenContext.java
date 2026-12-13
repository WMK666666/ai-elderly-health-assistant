package com.example.backend.service.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 老人按下麦克风那一刻，**屏幕上正摆着什么**。
 * <p>
 * 两个用处，都不是替老人做决定：
 * <ol>
 *   <li><b>看不见名字的那一盒</b>：老人对着药品详情页说「帮我把这个加入药箱」，
 *       这句话里没有一个字是药名 ——「这个」指的是屏幕中央那一盒。</li>
 *   <li><b>用序号指代某一行</b>：到点窗里摆着四五件事，他不认字也报不出药名，
 *       照着屏幕念「第一个我扔了」「药3以后不吃了」。见 {@link ScreenOrdinalResolver}。</li>
 * </ol>
 * <p>
 * <b>它是兜底，不是替他决定。</b>老人只要说出了名字，就以他嘴里说的为准；
 * 只有他一个字都没提（说了「这个」「第一个」）时，才拿屏幕上的名字顶上去——
 * 而且补上之后照常走二次确认，把名字念给他核对一遍。他看图说话时不慎说错，
 * 或者屏幕上那一行和他心里想的不是同一行，都还有退回去的机会。
 * <p>
 * 为什么不在 System Prompt 里告诉模型「老人正在看 X」：那是把决定权交给模型的判断，
 * 同一个「这个」今天是补齐、明天可能就被理解成别的意思。这里要的是一条<b>确定的规则</b>——
 * 缺药名就用屏幕上那一个，用完必须核对。
 * （清单仍会作为只读事实附在用户话前面，见 {@code VoiceCommandService} 里那一段：
 * 那是为了让模型"知道屏幕上有什么"，而不是让它替我们做序号映射。）
 *
 * 第三个用处（2026-09-20 加）：<b>老人此刻在哪个功能页面</b>。
 * 他问「这个模块是干什么的」「这页怎么用」时，「这个」指的是整个页面，
 * 而屏幕上摆着什么药、哪几行，都答不出「他在哪一页」。没有 {@code tab} 这一项，
 * 模型只能猜是哪一页 —— 猜错了就会认真讲解另一个模块，比不回答还误事。
 *
 * <p>第四个用处（2026-09-24 加）：<b>销账的锚点</b>。
 * 老人对着到点窗说「我吃了」，要销的是<b>他看见的那一行</b>，而不是"今天全天里名字对得上的某一顿"。
 * 所以每一行现在带着 {@link ScreenItem#refId}（那一行在库里的 id）；窗没开时后端拿不到任何行，
 * 那一句「我吃了」就一个字都不动（少爷口径：没有上下文不做任何动作）。
 * 相关的档位 {@link ScreenItem#stage} 用来区分「还在这顿里」与「已经过了这顿」——后者是家属的事。
 *
 * @param tab      老人此刻在哪个功能页面（前端 {@code activeTab} 的值，如 {@code upload}）；
 *                 取不到就是 null，老版本请求也没有这个字段
 * @param drugName 详情页正在展示的那盒药的名字（通用名优先，没有就用展示名）
 * @param items    到点窗里从上到下摆着的每一行（1 号在最上面）；没有窗就是空
 */
public record ScreenContext(String tab, String drugName, List<ScreenItem> items) {

    /**
     * 屏幕上的一行。
     *
     * @param kind      行类型：{@code plan}（用药计划）/ {@code reminder}（定时提醒）/ {@code alert}（过期或缺药）
     * @param label     这一行显示给老人的字（念出来也用它），如「阿司匹林片 已经过期」
     * @param drugNames 这一行涉及<b>哪几盒药</b>：用药行一盒；过期行可能一行并了好几盒；
     *                  定时提醒行（「喝水」「复诊」）不给药名 —— 它不是药的事
     * @param stage     这一行此刻处在时间线的哪一档（{@code pre_remind} / {@code due_now} /
     *                  {@code remind_again} / {@code notify_family}），由后端算好、前端原样带回。
     *                  <b>销账只看它区分"过了这顿没有"</b>：{@code notify_family} 那一档不给老人自己记
     *                  （2026-09-24 少爷口径）。老版本前端不带这个字段时为 null，那时退到按时刻算
     * @param refId     这一行对应的<b>数据库那一行</b>：用药行 = {@code medication_plan.id}、
     *                  提醒行 = {@code elder_reminder.id}；过期那类合并行没有唯一的一行，为 null。
     *                  <p>
     *                  <b>为什么要有它（2026-09-24 少爷定销账口径时加）</b>：老人说一句「我吃了」，
     *                  要销的必须是<b>他屏幕上看见的那一行</b>，不是今天全天里名字对得上的某一顿。
     *                  从前只能靠"药名 + 时段"去猜，一天两顿的同一种药就会猜错一顿；
     *                  有了这一行的 id，屏幕上摆着哪一条、销的就是哪一条。
     */
    public record ScreenItem(String kind, String label, List<String> drugNames, String stage, Long refId) {

        /**
         * 不带档位与 id 的行 —— 给只关心「哪一行是哪盒药」的老调用方（测试、序号映射）用。
         * <p>
         * 保留它是刻意的：加字段不该逼着十来处测试各改一行，那只会让人下次不敢加字段。
         */
        public ScreenItem(String kind, String label, List<String> drugNames) {
            this(kind, label, drugNames, null, null);
        }
    }

    /** 什么也没看着（老版本请求、或拿不到屏幕信息时就是这个） */
    public static final ScreenContext EMPTY = new ScreenContext(null, null, List.of());

    /**
     * 从 controller 收到的 JSON 里取出来。
     * <p>
     * 空白一律当没有——名字是空的就别顶替，让正常那条「这药叫什么名字？」接着问。
     */
    public static ScreenContext from(Map<String, Object> raw) {
        if (raw == null) {
            return EMPTY;
        }
        Object name = raw.get("drugName");
        String drugName = name == null ? null : String.valueOf(name).trim();
        if (drugName != null && drugName.isEmpty()) {
            drugName = null;
        }
        return new ScreenContext(str(raw.get("tab")), drugName, parseItems(raw.get("items")));
    }

    /** 屏幕上确实摆着一盒药（详情页），且叫得出名字 */
    public boolean hasDrugName() {
        return drugName != null && !drugName.isEmpty();
    }

    /** 到点窗开着，屏幕上有排好序的几行 */
    public boolean hasItems() {
        return items != null && !items.isEmpty();
    }

    /** 知道老人此刻在哪一页 */
    public boolean hasTab() {
        return tab != null && !tab.isBlank();
    }

    /** 当前页面的名字（念出来用它）；认不出来时给一句兜底的话，不会是 null */
    public String tabLabel() {
        return AppModule.labelOf(tab);
    }

    /**
     * 附在用户话前面的只读事实，<b>完整版</b>：他此刻在哪一页 + 屏幕上摆着什么。
     * <p>
     * 分两段拼而不是揉成一句：两件事各自可能没有（老人在首页时屏幕上没有"那几行"，
     * 老版本请求也不知道他在哪一页），缺哪段就去掉哪段，不要往对话里塞空段落。
     */
    public String describeScreen() {
        List<String> parts = new ArrayList<>();
        String location = describeLocation();
        if (!location.isEmpty()) {
            parts.add(location);
        }
        String items = describeItems();
        if (!items.isEmpty()) {
            parts.add(items);
        }
        return String.join("\n", parts);
    }

    /**
     * 「老人此刻在『识别药品』页面。」
     * <p>
     * <b>只说页面名，不把用途一起塞进来</b>：那份用途清单已经由系统提示词
     * （{@link AppModule#describeAll()}）统一给出，这里再说一遍只是把同一段话
     * 在提示词里重复两次，白占 token 还容易让模型以为是两处不同的来源。
     */
    private String describeLocation() {
        return AppModule.byId(tab)
                .map(module -> "（老人此刻在「" + module.label() + "」页面。）")
                .orElse("");
    }

    /**
     * 老人这句话在指屏幕上哪一盒药 —— 这是他没报名字时唯一的依据。
     * <p>
     * 先看序号（「第一个」「药3」），再看详情页那一盒。
     * <p>
     * <b>序号指向的那一行有几盒药时，返回空</b>：过期的药在窗里合并成一行，
     * 一行可能并着阿司匹林片和板蓝根两盒。这时替他挑一盒就是<b>替他决定扔哪一盒</b>，
     * 而这两盒药的处理方式可能完全不同。宁可交回去问一句「您说的是哪一盒」。
     *
     * @return 明确的、唯一的那一盒药的名字；定不下来就返回空
     */
    public Optional<String> drugNameFor(String utterance) {
        if (hasItems()) {
            Optional<Integer> index = ScreenOrdinalResolver.resolve(utterance, items.size());
            if (index.isPresent()) {
                List<String> names = items.get(index.get() - 1).drugNames();
                if (names != null && names.size() == 1) {
                    String only = names.get(0);
                    if (only != null && !only.isBlank()) {
                        return Optional.of(only.trim());
                    }
                }
                // 序号指到了，但那一行不是"一盒药"（定时提醒）或并了好几盒 —— 不猜
                return Optional.empty();
            }
        }
        return hasDrugName() ? Optional.of(drugName) : Optional.empty();
    }

    /**
     * 附在用户话前面的只读事实：「此刻屏幕上摆着这些」。
     * <p>
     * 给模型看是为了让它别乱猜 —— 老人说「第一个」时，它至少知道屏幕上第一行是什么，
     * 而不是把「第一个」当成药名去查药箱。序号到行的对应仍由
     * {@link #drugNameFor} 这条确定规则负责，这里只是让它"知道"。
     *
     * @return 没有清单时返回空串（不往对话里塞空段落）
     */
    public String describeItems() {
        if (!hasItems()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("（老人此刻屏幕上从上面到下面摆着这些，他可能用「第一个」「药2」来指代：\n");
        for (int i = 0; i < items.size(); i++) {
            ScreenItem item = items.get(i);
            sb.append(i + 1).append(". ").append(item.label());
            if (item.drugNames() != null && !item.drugNames().isEmpty()) {
                sb.append(" [药名：").append(String.join("、", item.drugNames())).append("]");
            }
            sb.append('\n');
        }
        sb.append("）");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<ScreenItem> parseItems(Object rawItems) {
        if (!(rawItems instanceof List)) {
            return List.of();
        }
        List<ScreenItem> parsed = new ArrayList<>();
        for (Object rawItem : (List<Object>) rawItems) {
            if (!(rawItem instanceof Map)) {
                continue;
            }
            Map<String, Object> map = (Map<String, Object>) rawItem;
            String label = str(map.get("label"));
            if (label == null) {
                // 没有 label 的行等于什么都没告诉后端，跳过；不要编一个占位名出来
                continue;
            }
            parsed.add(new ScreenItem(str(map.get("kind")), label, parseNames(map.get("drugNames")),
                    str(map.get("stage")), longOf(map.get("refId"))));
        }
        return List.copyOf(parsed);
    }

    /**
     * 取一个数字 id；不是数字就当没给。
     * <p>
     * <b>不抛异常、不猜</b>：前端给的是 JSON，脏值（{@code ""} / {@code null} / 一长串文本）
     * 在这里必须变成 null 而不是 0 —— 0 会长成一个"指向不存在那一行"的 id，
     * 而销账那边正是拿它去改数据库的。
     */
    private static Long longOf(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> parseNames(Object rawNames) {
        // 前端也可能直接给一个字符串（一行只有一盒药时这么写最省事）
        if (rawNames instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s.trim());
        }
        if (!(rawNames instanceof List)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object rawName : (List<Object>) rawNames) {
            String name = str(rawName);
            if (name != null) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
