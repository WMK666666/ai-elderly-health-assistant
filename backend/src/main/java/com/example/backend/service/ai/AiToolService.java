package com.example.backend.service.ai;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * AI 工具调用服务（Function Calling 工具执行层）
 * <p>
 * 让 LLM 从"只问答"升级为"能行动"：AI 识别用户意图后调用系统工具
 * （查药箱 / 建服药计划 / 标记漏服 / 通知家属），把执行结果带回对话。
 * 工具定义遵循 OpenAI / DeepSeek 兼容的 tools 格式。
 */
public interface AiToolService {

    /**
     * 获取工具定义列表（OpenAI / DeepSeek tools 格式）
     * <pre>
     * [{"type":"function","function":{"name":"...","description":"...","parameters":{...}}}]
     * </pre>
     * description 由 ToolSpec 的 summary + triggers 自动拼接（单一真源）。
     */
    List<Map<String, Object>> getToolDefinitions();

    /**
     * 生成系统提示词里的工具引导段落（few-shot，从 ToolSpec 自动生成）
     * <pre>
     * 工具能力：你可以调用系统工具帮老人真正办成事：
     * 1. 老人说「药箱里有什么药/我都在吃什么药」 → 调用 query_medicine_box
     * ...
     * </pre>
     * 与 getToolDefinitions() 共用同一份 ToolSpec，话术改一处两处自动同步。
     */
    String buildToolGuidance();

    /**
     * 执行工具并返回给 LLM 的结果 JSON 字符串
     *
     * @param userId        当前老人用户ID（数据库主键，从 JWT SecurityContext 获取）
     * @param toolName      工具名（query_medicine_box / create_medication_plan / mark_dose_taken / notify_guardian）
     * @param argumentsJson LLM 生成的工具参数 JSON（可为空字符串 "{}"）
     * @return 执行结果 JSON（成功/失败都由 LLM 归纳成自然语言回复给老人）
     */
    String execute(Long userId, String toolName, String argumentsJson);

    /**
     * 确认之前给参数补上"库里现在的真实值"（只读，不写库）。
     * <p>
     * 默认原样返回——绝大多数工具的话术只念参数本身就够了。需要它的只有那些
     * <b>话术里必须念出一个"算出来的结果"</b>的工具：改药箱数量要念
     * 「原来剩 20 片，掉 3 片，那就是还剩 17 片」，而"原来剩多少"只有库里知道，
     * 模型那句「掉了 3 片」里没有。
     * <p>
     * 顺带把定位到的对象 id 一起钉进参数：确认时念的是那一盒，执行时就还得是那一盒
     * （同名多盒时若两次各自重新定位，可能念的是 A 盒、改的却是 B 盒）。
     *
     * @return 补过事实的参数（新 Map，不改调用方那一份）
     */
    default Map<String, Object> enrichForConfirmation(Long userId, String toolName,
                                                      Map<String, Object> arguments) {
        return arguments;
    }

    /**
     * 只读预检：老人说的这个药名，药品库里<b>认不认得准</b>（#41，2026-09-21）。
     * <p>
     * <b>为什么这件事必须挪到确认之前问</b>：往药箱加药必过二次确认，而「认不准」原来是在
     * <b>工具里面</b>才发现的 —— 老人先被问「您是让我把 X 记到药箱里吗」，点了「好」之后
     * 才被告知「药品库里有好几种名字相近的药」。同一个问题问两遍，他会以为上一句自己没说清；
     * 更要命的是那次点头之后工具一行都没写，结论却是 {@code executed}，
     * 前端照着"数据真的变了"去刷四份清单，老人以为药已经加进去了。
     * <p>
     * 与 {@link VoiceDrugNameResolver} 的分工别混：那个管「名字像但不像」（听岔了字 →
     * 反问「您说的是不是 X」）；这个管「一句话命中了好几件药，认不准是哪一件」（→ 问「是 A 还是 B」）。
     *
     * @param drugName 从老人话里抽出来的药名（可能为空）
     * @return 认不准时给出候选（{@code {"candidates":[{"drugId":..,"drugName":..}]}}，与工具失败时
     *         返回的 data 同形，前端不必学第二种形状）；
     *         认得准 / 话里没名字 / 库外新药（要交给 AI 兜底补全）都返回空 —— 这几种都不该反问
     */
    default Optional<Map<String, Object>> ambiguousDrugCandidates(String drugName) {
        return Optional.empty();
    }

    /**
     * 只读预检：「给这一味药排/改疗程」这条路上，老人说的那盒药现在是什么状况（少爷 2026-09-26）。
     * <p>
     * <b>为什么必须在开口之前先看一眼</b>：用药日历上「同一味药只有一份日程」（乙方案）。
     * 老人第二次说「帮我把这盒药排一下」时，系统要能分清这是<b>新建</b>还是<b>改已有的</b>——
     * 分不清的后果是闷头再排一遍，把他自己定过的吃法悄悄覆盖掉，而他不会知道。
     * 判据（"日历里还有没有待服的行"）只有 {@code PlanService#hasUpcomingPendingPlan} 一份，
     * 这里只是把它连同药箱里那盒记着的现值一起端出来。
     * <p>
     * <b>只读</b>：真正写库仍然在老人点头之后，与 {@link #enrichForConfirmation} 同一条纪律。
     *
     * @param drugName 从老人话里抽出来的药名
     * @return 药箱里认不出这盒药时返回空；认得出来时给出
     *         {@code {boxItemId, spokenName, displayName, hasUpcomingPlan,
     *         frequency, dosage, startDate, endDate, timeSlots}} ——
     *         后五项是"药箱里这盒记着的现值"，供追问时念给他听
     */
    default Optional<Map<String, Object>> drugCourseEntry(Long userId, String drugName) {
        return Optional.empty();
    }

    /**
     * <b>老人说「我吃了」时，屏幕上那几行里此刻还让他自己销账的</b>（2026-09-24 少爷定口径）。
     * <p>
     * <b>这是销账唯一的候选来源</b>，取代了从前那个「这个药今天还剩哪几顿」的
     * {@code ambiguousDoseSlots}。两者差在<b>问的是谁</b>：
     * <ul>
     *   <li>旧的问"数据库"：今天全天待服的计划里，名字对得上这个药的有几顿 ——
     *       于是老人明明在回应屏幕上那条提醒，系统却可能挑到另一顿去销（一天两顿的同一种药就是两行）；</li>
     *   <li>新的问"屏幕"：老人按下麦克风那一刻，弹窗里摆着哪几行。他答的是眼前这一件事，
     *       系统就只在这一件事里做。</li>
     * </ul>
     * 屏幕上一个窗都没有时返回空表 —— 那一句「我吃了」就不该被当成销账
     * （少爷原话：「没有上下文，老人说我吃了，AI 不应该做任何动作」）。
     * <p>
     * <b>只读</b>：要在二次确认与执行之前调用，把候选摆出来问一句「您说的是哪一条？」
     * <p>
     * <b>已经过了这顿的不进候选</b>：窗里摆着的那一行若已到"已通知家属"那一档，
     * 说明这顿走了补服那条路（家属确认），老人自己再记就等于把"晚了几小时"写成"按时吃了"。
     *
     * @param context 老人按下麦克风那一刻屏幕上的东西（见 {@link ScreenContext}）
     * @param now     此刻（{@code Asia/Shanghai}）。<b>显式传进来而不是在里面取系统钟</b>：
     *                判据是「还在这顿的窗口里」，若自己取钟，这一层就没法在单测里验 ——
     *                只能测出"当前这个钟点恰好成立"的那种结果，而它在别的钟点会红
     *                （这个项目已经吃过一次同样的亏，见 {@code MEMORY-notes} §三十五）。
     * @return 候选行（可能为空）。每一项形如
     *         {@code {"planId":12,"drugName":"阿司匹林肠溶片","timeSlot":"morning","label":"阿司匹林肠溶片（早上）"}}
     *         或 {@code {"reminderId":34,"label":"吃降压药"}}；
     *         两种都带 {@code label}（念给老人听的整句），草稿据此合并选中结果
     */
    default List<Map<String, Object>> recordableDoseRows(Long userId, ScreenContext context,
                                                         LocalDateTime now) {
        return List.of();
    }

    /**
     * <b>老人自认「我忘了吃」时，该回他哪一句</b>（2026-09-25 少爷定稿，S4）。
     * <p>
     * 三句，按「这一顿现在处在时间线的哪一档」分（真源 {@code DoseTimeline#doseWindowReply}）：
     * 还没到 T-10 ⇒「还未到这个药品的服药时间」；[T-10, T+15) ⇒「当前依然是可服药时间」；
     * T+15 及以后 ⇒「已经过了应该服药的时间，请联系家属」。
     * <p>
     * <b>为什么要算在服务端</b>：模型手里没有 T —— 「我忘了吃」这句话本身不含任何时间信息，
     * 该说哪一句取决于<b>这一顿</b>几点。让模型挑，它只能编。规则层只负责认出这句话，
     * 算档位这件事在这里统一做。
     * <p>
     * <b>挑选依据分两级，都一样：他指的那一顿必须找得到，找不到就不猜。</b>
     * <ol>
     *   <li>屏幕上有到点窗 → 用窗里那一行的档位（后端早就算好、前端原样带回来的，
     *       而且他多半正看着它说话）。他报了药名就只在那几行里找名字对得上的；</li>
     *   <li>屏幕上没有窗 → 按他说的<b>药名 / 时段</b>去今天的剂量里找（用药计划 + 用药提醒两条线）。
     *       两样都拿不到时<b>返回空</b>：没有窗、又不知道是哪一盒药，
     *       任何一句都是在替他编 —— 与销账那条路同一条尺子（没有上下文，不动）。</li>
     * </ol>
     *
     * @param args    规则层从话里抽到的 {@code drugName} / {@code timeSlot}（都可能没有）
     * @param context 老人按下麦克风那一刻屏幕上的东西（见 {@link ScreenContext}）
     * @param now     此刻（{@code Asia/Shanghai}），同 {@link #recordableDoseRows} 显式传入
     * @return 该对他说的话；找不到他指的那一顿时返回空
     */
    default Optional<String> doseWindowReply(Long userId, Map<String, Object> args,
                                             ScreenContext context, LocalDateTime now) {
        return Optional.empty();
    }
}
