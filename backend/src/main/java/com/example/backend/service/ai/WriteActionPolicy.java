package com.example.backend.service.ai;

import com.example.backend.model.dto.MedicineQuantityAdjust;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.service.AlertAckService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「二次确认」策略与话术：哪些动作要先复述一遍让老人点头，以及那句话怎么说。
 * <p>
 * 为什么必须确认：语音链路上有两个环节都可能听错——
 * ASR 转写会错字，模型解析时间会算错。一旦听错还直接落库，
 * 结果就是<b>在错误的时间提醒老人</b>，或者<b>把家属短信发出去</b>。
 * 所以凡是「会真正改数据、且参数可能被听错」的动作，都先复述一遍让老人点头。
 * <p>
 * 判断标准（照这个来，别凭感觉加）：
 * <ul>
 *   <li>只读的（查药箱、查提醒）—— 不需要确认。查错了再看一遍就行，没有代价。</li>
 *   <li>改数据但幂等、可撤销、不打扰别人的（建用药计划）—— 不需要确认。</li>
 *   <li>改数据且老人会因此被打扰的（建提醒）—— 要确认。算错时间就是在错误时间吵他。</li>
 *   <li>删数据的（取消提醒）—— 要确认。删错了他可能就错过吃药。</li>
 *   <li>对外发消息的（通知家属）—— 要确认。短信发出去了收不回来。</li>
 *   <li><b>让药退出药箱的（「这盒吃完了」「过期的扔了」「以后不吃了」）—— 要确认。</b>
 *       这三件事要么歧义大（老人说「降压药吃完了」可能只是想说「这顿吃了」），
 *       要么撤错盒的代价高（把一盒还在吃的药从列表里悄悄拿走，他不知道少了一盒，
 *       缺药预警也不再报它）。所以一律先把「是哪一盒、要拿它怎么样」念出来让他核一遍。</li>
 *   <li><b>改药箱的（加药 / 改用法）—— 要确认。</b>这跟「建用药计划」不是一回事：
 *       建计划是照药箱里已有的药排时间，错了下次改；而加药/改用法是<b>改药箱本身</b>，
 *       药名听岔了、用量听岔了，写进去的就是「一次两片」变成「一次两片半」这种
 *       直接影响他吃多少的记录，而且要一直按它提醒下去。</li>
 *   <li><b>带路的（带老人去某个功能页面）—— 也要确认（2026-09-20 定）。</b>
 *       它不改数据，按第一条标准本来该直接放行；要确认的理由不在数据，<b>在老人</b>：
 *       屏幕自己翻过去了，他会以为系统坏了，或者以为自己误点到了什么。
 *       先问一句「要我带您过去看看吗」，他心里有数，代价只是答一个「好」。</li>
 * </ul>
 */
public final class WriteActionPolicy {

    private static final DateTimeFormatter SPOKEN_DATE =
            DateTimeFormatter.ofPattern("M月d日");

    /**
     * 确认话术里「一共多少」那个<b>数与单位</b>的唯一键名（「30片」「18袋」）。
     * <p>
     * <b>为什么要有它（2026-09-22 少爷加）</b>：确认句原先直接念参数里的 {@code totalQuantity}，
     * 而老人答的「30片」与「两盒」在参数里都是"一个数 + 另一个单位字段"，念出来成了光秃秃的
     * 「一共 30」——30 片和 30 盒差好几倍，他点头前看不见是哪个量，记错了也无从发现；
     * 同一句话在执行回话里却有单位（「一共 30片」），两处对不上他会以为数被改过。
     * <p>
     * 这个键由 {@code AiToolServiceImpl#enrichForConfirmation} 在确认前<b>只读</b>算好，
     * 用的是和执行时<b>同一份换算</b>（{@code resolveTotalQuantity}）⇒ 念的和写的不会分叉。
     * 键名放这里是为了"念"与"算"两边只认一份。
     */
    public static final String SPOKEN_TOTAL_KEY = "totalQuantitySpoken";

    /**
     * 销账确认句里「要记下的是哪几条」的唯一键名（一个标签列表，如
     * {@code ["阿司匹林肠溶片（早上）"]}）。
     * <p>
     * <b>为什么要有它（2026-09-24 少爷定销账口径时加）</b>：老人说一句「我吃了」，
     * 系统就要销掉一顿 —— 而确认句里若<b>没有任何字提到是哪一顿</b>，他听不出系统记的是
     * 早上那次还是晚上那次，销错了也无从发现。从前这件事靠"再按药名去今天全天找一遍"，
     * 现在要销的那几条在编排器那一侧就按<b>屏幕上下文</b>定死了（{@code planIds} /
     * {@code reminderIds}），这里念的必须是<b>同一批 id</b> 反查出来的名字 ——
     * 否则又会出现"念的是 A、写的是 B"这种这轮正要消灭的分叉。
     * <p>
     * 键名放这里是为了"念"与"算"两边只认一份（同 {@link #SPOKEN_TOTAL_KEY} 那条理由）：
     * 由 {@code AiToolServiceImpl#enrichForConfirmation} 在确认前<b>只读</b>填好。
     */
    public static final String SPOKEN_DOSES = "spokenDoses";

    /** 一定需要确认的操作 */
    private static final Set<String> ALWAYS_CONFIRM = Set.of(
            "create_reminder",
            "cancel_reminder",
            "notify_guardian",
            "add_medicine_box",
            "update_medicine_box",
            // 改「还剩多少」：数字听岔了会一直错下去，而他自己看不见系统记的数，
            // 所以必须念回新数字让他核对（见 describeQuantityChange）
            MedicineQuantityAdjust.TOOL_NAME,
            // 排今天的吃药提醒：它会往用药日历里写一行行计划，是写操作；
            // 更要紧的是**它必须经过 dispatch 那条路**才能问出「照药盒还是您自己说」
            // （2026-09-22 实测：#3 改完后走模型路径仍报 executed，因为没进确认集合的工具
            //  会被编排器直接执行，草稿那一层根本没机会问）。列进来才有这一问。
            MedicationPlanDraft.TOOL,
            // 单药疗程（#49）：它一次往用药日历里铺**一整段日子**的行，比上一行那个（只有一天）
            // 影响面大得多——日子铺错了他会被连着提醒错好几天，而且中途他自己看不出来。
            // 更要紧的是它同样必须经过 dispatch 才能问出那五步（从哪天起 / 吃到哪天 /
            // 一天几次 / 哪几顿 / 一次多少）；没进这个集合的工具会被编排器直接执行，
            // 草稿那一层根本没机会问（2026-09-22 实测过同一件事，见上一行的说明）。
            DrugCourseDraft.TOOL,
            MedicineBoxDraft.FINISH_TOOL_NAME,
            MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME,
            MedicineBoxDraft.STOP_TOOL_NAME,
            // 带路本身<b>不改任何数据</b>，按上面那几条标准本来轮不到它确认。
            // 列进来是为了老人自己：页面突然自己翻过去，他会以为系统坏了、或者以为
            // 自己不小心点到了什么。先问一句「要我带您过去看看吗」，他心里有数。
            // 代价只是点一下「好」，换来的是他不会因为屏幕变化而慌。
            AppModule.TOOL_NAME,
            // 销账：**一律先确认**（2026-09-22 少爷加的保险，见 describe 里那条分支）。
            // 原来是「他报了药名就放行」，理由是"再反问一遍多余"。实测出的事把这条推翻了：
            // 一天两顿的那种药，一句「我吃了」就静默销掉某一顿，而<b>他从来没听说过
            // 系统记的是哪一顿</b> —— 销错了也无从发现。少爷的处置是
            // 「销账前把『这一顿』念出来」：确认句念成
            // 「您是让我记下「阿司匹林」晚上那次已经吃过了吗？」，他答「好」才落库。
            // 代价是多一次确认，换来的是他有一次核对的机会；
            // 而销错一顿的账比漏记一顿更难发现：漏记他有感觉，销错了那顿从此在他眼里"已经吃了"。
            "mark_dose_taken",
            // 记血压 / 记血糖（少爷 2026-10-06 定）：**一句话把数说全的，也要先念回数字让他点头**。
            // 同一件事原本有两档：一句话说完（「血压150/95」）由规则层直接落库、只在回话里念一遍；
            // 分几句说完（「帮我记血压」→ 150 → 95）补齐后由框架强制确认。
            // 结果是<b>越说得顺的老人越没有核对关卡</b>——一口气报完数的通常是会用手机的，
            // 而 ASR 一旦把 150 听成 115，那条路连一次当面核对的机会都没有，错数直接进库。
            // 现在两条路同档：都要念一遍「高压150、低压95，对吗」，他说「好」才写。
            // 代价（少爷已认下，选"不答就不记"）：他报完数就走开、没应声 ⇒ 这次<b>不落库</b>
            // （待确认 5 分钟过期）。漏记他自己有感觉，写错他却无从发现 —— 两害相权取其轻。
            VitalSignDraft.TOOL,
            // 「我知道了 / 今天别再念了」（2026-10-29 少爷拍板加进确认清单）。
            //
            // 原来它<u>不需要</u>确认，理由是"反问『您确定您知道了吗』既没意义、又让他以为没说清"——
            // 这个顾虑是真的（那句话确实没意义），所以<b>改的不是"要不要确认"，而是"确认句念什么"</b>：
            // 现在念的是「今天这些『药快吃完了』和『药过期了』的提醒都记成您知道了，今天不再念给您听」，
            // 他说「好」才销。念得清就不存在"让他以为没说清"。
            //
            // <b>为什么要这一步</b>：它是 20 个工具里唯一"不改药品数据、却能让提醒从此不再响"的一个 ——
            // 一句被注入的话（或一句听岔的「我知道了」）就能让他今天再也听不到过期药和缺药提醒，
            // 而他自己毫无察觉。按价值底线（漏告知远比多告知严重），这一句必须当面核。
            AlertAckService.ACK_ALERTS_TOOL_NAME);

    private WriteActionPolicy() {
    }

    /**
     * 这次工具调用是否需要先向老人复述确认。
     *
     * @param toolName  工具名
     * @param arguments 模型/规则层给出的参数
     */
    public static boolean requiresConfirmation(String toolName, Map<String, Object> arguments) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        if (ALWAYS_CONFIRM.contains(toolName)) {
            return true;
        }
        return false;
    }

    /**
     * 把「准备做什么」翻译成一句念给老人听的话。
     * <p>
     * 要点：把<b>具体时间</b>念出来。老人最容易听错的就是时间，
     * 而复述时间正是确认环节最有价值的部分——他说「对」就说明时间听对了。
     *
     * @param now 用于把「今天/明天」说清楚，避免只念月日老人不知道是哪天
     */
    public static String describe(String toolName, Map<String, Object> arguments, LocalDateTime now) {
        return describe(toolName, arguments, now, "");
    }

    /**
     * 同上，但这次是「药名听岔了」的专项反问。
     *
     * @param drugNameQuestion 药名纠错的反问（如「您说的是不是「阿司匹林」？」），
     *                         没有纠错时传空串。传了它就用反问建整句话——
     *                         因为此时老人说的那个是错名，<b>不能再照原样复述一遍</b>，
     *                         否则等于把错名又念给他听，他听完还得自己发现不对。
     *                         但时间仍要一起念：他答「对」时既确认了药名也确认了时间。
     */
    public static String describe(String toolName, Map<String, Object> arguments, LocalDateTime now,
                                  String drugNameQuestion) {
        if (toolName == null) {
            return "要我帮您做这件事吗？";
        }
        if (drugNameQuestion != null && !drugNameQuestion.isBlank()) {
            return describeWithDrugCorrection(toolName, arguments, now, drugNameQuestion);
        }
        switch (toolName) {
            case "create_reminder":
                return "您是让我"
                        + describeRemindAt(arguments, now)
                        + "提醒您「" + text(arguments, "content") + "」吗？" + repeatTail(arguments);

            case "cancel_reminder": {
                String content = text(arguments, "content");
                if (content.isBlank()) {
                    return "您是让我取消这条提醒吗？";
                }
                return "您是要我取消「" + content + "」这条提醒吗？";
            }

            case "notify_guardian":
                return "您是要我给家里人发消息说「" + text(arguments, "message") + "」吗？";

            // 「我知道了 / 今天别再念了」：必须念出**要销掉的是哪两类**、**销掉之后的效果**。
            // 不能念成「您确定您知道了吗」—— 那句等于什么都没说，他答「好」也核不出任何东西。
            // 也不能说「今天所有提醒都不念了」：吃药提醒是另一套（用药日历/到点窗），这句话**不动它**，
            // 说错了他会以为今天干脆不用吃药了
            case AlertAckService.ACK_ALERTS_TOOL_NAME:
                return "您是说今天这些「药快吃完了」和「药过期了」的提醒都记成您知道了，"
                        + "今天就不再念这两类了吗？吃药的提醒照旧。";

            case "mark_dose_taken": {
                // 优先念「要销的那几条」（见 SPOKEN_DOSES 的说明）：一条就念细一点，
                // 他听完就知道记的是哪一顿；「全都吃了」那种一次好几条的，把几条一起念出来 ——
                // 那是他唯一一次能听见"系统准备记下的是哪几样"的机会。
                List<String> doses = stringList(arguments, SPOKEN_DOSES);
                if (doses.size() == 1) {
                    return "您是让我记下「" + doses.get(0) + "」已经吃过了吗？";
                }
                if (doses.size() > 1) {
                    return "您是让我记下这几样都吃过了吗？" + String.join("、", doses) + "。";
                }
                // 补不出那几条（纯单测直接调、或那几条恰好查不出来）→ 退回旧口径的话术。
                // 念不出是哪一顿，但"记下已经吃过了"这半句仍然是对的，总好过不念
                String drugName = text(arguments, "drugName");
                if (drugName.isBlank()) {
                    return "您是想记录已经吃过药了，对吗？";
                }
                // 他点了时段就念出来（#5，2026-09-22）：一天吃两次的药，光念药名他核对不出
                // 记的是早上那顿还是晚上那顿——而销错一顿的账，比漏记一顿更难发现
                String timeSlot = text(arguments, "timeSlot");
                if (ReminderTimeResolver.isKnownSlot(timeSlot)) {
                    return "您是让我记下「" + drugName + "」"
                            + ReminderTimeResolver.slotLabel(timeSlot) + "那次已经吃过了吗？";
                }
                return "您是让我记下「" + drugName + "」已经吃过了吗？";
            }

            case MedicineBoxDraft.TOOL_NAME: {
                // 复述里必须同时有药名和「一次吃多少、一天吃几次」——
                // 这三项正是老人自己最可能说错、也最该由他核对的
                String usage = boxUsage(arguments);
                if (usage.isBlank()) {
                    // 一句吃法都没说出来（追问时他答的都是「不知道」）：不能说「用法还没说清」——
                    // 老人不知道系统要填哪几个格子，那句话对他既笼统又没出路。
                    // 改成把**后果**说清 + 给一句他能照着说的话（见 boxUsage 的说明）。
                    return "您是让我把「" + boxDrugName(arguments) + "」记到药箱里吗？"
                            + "我还不知道您怎么吃，所以先只把它记进药箱、不给您排提醒——"
                            + "您说一句「一天吃两次」这样的，我就给您排上";
                }
                return "您是让我把「" + boxDrugName(arguments) + "」记到药箱里，"
                        + usage + "，对吗？";
            }

            case MedicineBoxDraft.UPDATE_TOOL_NAME: {
                String change = boxUsage(arguments);
                if (change.isBlank()) {
                    // 问法要覆盖他现在能改的每一项，不是只问「怎么吃」——
                    // 他这次可能就是想改有效期/总数，只问他吃法等于把他往错的方向带。
                    // 措辞真源在草稿那一侧（{@code MedicineBoxUpdateSlotDraft} 追问时说的是同一句），
                    // 两处各写一份的话，他会先听见「您想改什么」、答一句、再被换个说法问一遍
                    return MedicineBoxDraft.updateChangeQuestion(boxDrugName(arguments));
                }
                return "您是要把「" + boxDrugName(arguments) + "」改成"
                        + change + "吗？";
            }

            // 改数量：必须把**算出来的新数字**念回去。
            // 这是老人唯一一次核对的机会——他看不见系统里记的是多少，
            // 数字一旦听岔，后面每一次"还剩多少""该不该买"都跟着错，而且没人会发现。
            case MedicineQuantityAdjust.TOOL_NAME:
                return describeQuantityChange(arguments);

            // 「吃完了」必须把「是哪一盒」念出来让他核：老人说的是药名，
            // 而药箱里可能有一盒名字相近的（999感冒灵 / 999感冒灵颗粒），
            // 不问就把另一盒记成吃完了，等于把还能吃的药悄悄从药箱里拿走
            case MedicineBoxDraft.FINISH_TOOL_NAME: {
                String name = boxNameForConfirm(arguments);
                // 药名没抽出来时不能念成「这盒药这一盒」——那等于什么都没念
                return name.isBlank()
                        ? "您是说这一盒吃光了吗？"
                        : "您是说「" + name + "」这一盒吃光了吗？";
            }

            // 「扔了过期药」的复述里必须同时有药名和「过期的」两个信息：
            // 老人只说「阿司匹林我扔了」，而他刚买回来的那盒也在听着 ——
            // 确认句是拦住这个误会唯一的关口，工具那边也只会动过期的那些
            case MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME: {
                String name = boxNameForConfirm(arguments);
                return name.isBlank()
                        ? "您是说那盒过期的药扔掉了，从药箱里去掉吗？"
                        : "您是说「" + name + "」那盒过期的扔掉了，从药箱里去掉吗？";
            }

            // 「以后不吃了」要和「这顿吃了」「这盒吃完了」都分开：三种老人嘴里都可能带
            // 「吃了」两个字，而听错后果最远的一次就是把「以后不吃了」听成「吃完了」——
            // 那样药箱会当成他吃光了，家属回头看到的是一盒正常吃完的药，而不是一次停药
            case MedicineBoxDraft.STOP_TOOL_NAME: {
                String name = boxNameForConfirm(arguments);
                return name.isBlank()
                        ? "您是说这种药以后不吃了，从药箱里去掉、也不再提醒您吗？"
                        : "您是说「" + name + "」以后不吃了，从药箱里去掉、也不再提醒您吗？";
            }

            // 排今天的吃药提醒：这一次的争点就是「按什么排」，所以要把排法念出来
            // （照药盒上写好的 / 按他刚说的那几顿）。话术真源在草稿那一侧，见那里的说明
            case MedicationPlanDraft.TOOL:
                return MedicationPlanDraft.confirmQuestion(arguments);

            // 单药疗程：把五样一次念全（从哪天起、吃到哪天、一天几次、哪几顿、一次多少）。
            // 这是老人唯一一次能拦住错误的机会，而日子铺错了他要好几天后才察觉得到。
            // 话术真源在草稿那一侧，见那里的说明
            case DrugCourseDraft.TOOL:
                return DrugCourseDraft.confirmQuestion(arguments);

            // 带路：前半截先把「这页是干什么的」讲了，后半截才问要不要过去。
            // 于是同一个问句两种答法都不亏——答「不用了」的人（只想知道是啥）
            // 已经拿到答案了，不至于问了半天还是不知道；答「好」的人就过去
            case AppModule.TOOL_NAME:
                return AppModule.confirmQuestion(text(arguments, "module"));

            // 血压血糖：必须把**数值念回给他核对**。
            // 不写这一支就会落到 default 那句「要我帮您办这件事吗？」——
            // 那等于让他为一件说不出内容的事点头：数字听岔了（一百五听成一百四）
            // 他根本无从发现，而这份错数据要一直摆在他和医生眼前。
            case VitalSignDraft.TOOL:
                return describeVitalSign(arguments);

            default:
                return "要我帮您办这件事吗？";
        }
    }

    /**
     * 记血压 / 记血糖的确认话术：<b>把要记下的数原样念一遍</b>。
     * <p>
     * 为什么非念不可：ASR 听岔一个数是常事（「一百五」听成「一百四」），
     * 而这次点头就是唯一的核对机会 —— 记进去之后，他和医生看到的都是这个数，
     * 两人<b>都看不出它是听错的</b>。
     */
    private static String describeVitalSign(Map<String, Object> arguments) {
        String signType = text(arguments, "signType");
        if ("blood_sugar".equals(signType)) {
            String glucose = text(arguments, "glucose");
            if (glucose.isBlank()) {
                return "您是让我记下今天的血糖吗？";
            }
            return "您是让我记下今天的血糖 " + plainNumber(glucose) + timingSuffix(arguments) + "吗？";
        }
        String systolic = text(arguments, "systolic");
        String diastolic = text(arguments, "diastolic");
        if (systolic.isBlank() || diastolic.isBlank()) {
            return "您是让我记下今天的血压吗？";
        }
        return "您是让我记下今天的血压，高压 " + systolic + "、低压 " + diastolic + "吗？";
    }

    /** 血糖的"饭前/饭后"要一起念：两条判定线完全不同，他不核对就判错了 */
    private static String timingSuffix(Map<String, Object> arguments) {
        return switch (text(arguments, "timing")) {
            case "fasting" -> "（空腹）";
            case "after_meal" -> "（饭后）";
            case "before_bed" -> "（睡前）";
            default -> "";
        };
    }

    /**
     * 确认话术里怎么称呼这一盒：<b>屏幕上的名字</b>打头，后面括号里带上他嘴里说的那个
     * （两个不一样时才带）。
     * <p>
     * <b>为什么两个都要念（2026-09-22 少爷定）</b>：同一件药有好几个名字，
     * 屏幕上显示的是俗名「三九感冒灵」，而老人记的是印在药盒上的商品名「999感冒灵」。
     * 只念一个，总有一半对不上 —— 只念他说的那个，他没法核对屏幕上是哪一盒；
     * 只念屏幕那个，他以为系统在说别的药。与加药判重
     * （「药箱里已经有「三九感冒灵」（就是您说的 999感冒灵）了」）和用药日历
     * 是同一套写法（见 {@code DrugDisplayName.aliasOf}）。
     * <p>
     * {@code boxDisplayName} / {@code spokenDrugName} 由 {@code AiToolServiceImpl
     * #enrichForConfirmation} 在确认前<b>只读</b>补上。拿不到（纯单测、或那盒没认出来）时
     * 退回只念 {@code drugName}，不额外造话。
     *
     * @return 连名字都没有时返回空串，由调用方决定念什么（别念出「null」或空引号）
     */
    private static String boxNameForConfirm(Map<String, Object> arguments) {
        String boxName = text(arguments, "boxDisplayName");
        String spoken = text(arguments, "spokenDrugName");
        String main = boxName.isBlank() ? text(arguments, "drugName") : boxName;
        if (main.isBlank()) {
            return "";
        }
        return (spoken.isBlank() || spoken.equals(main)) ? main : main + "（就是您说的 " + spoken + "）";
    }

    /** 药箱话术里的药名（老人没说全时留个占位，别念出「null」） */
    private static String boxDrugName(Map<String, Object> arguments) {
        String name = boxNameForConfirm(arguments);
        return name.isBlank() ? "这盒药" : name;
    }

    /**
     * 「一次2片、每日两次，先吃 7 天、有效期到 2027 年 5 月」——加药与改药共用一份说法。
     * <p>
     * 一项都没说时返回<b>空串</b>（而不是「用法还没说清」）。为什么改掉那句话（2026-09-21）：
     * <ul>
     *   <li>「用法」对老人是个笼统的词——他不知道系统里有「一次吃多少」「一天吃几次」
     *       「有效期到什么时候」三个格子，「用法还没说清」等于把三件事糊成一件说给他听；</li>
     *   <li>更要紧的是这句话<b>没有出路</b>：他听完不知道要补什么、补哪一句才算说清。
     *       现在由各调用处换成「您说一句『一天吃两次』这样的，我就给您排上」。</li>
     * </ul>
     */
    private static String boxUsage(Map<String, Object> arguments) {
        List<String> parts = new ArrayList<>();
        String dosage = text(arguments, "dosage");
        if (!dosage.isBlank()) {
            parts.add("一次" + dosage);
        }
        String frequency = text(arguments, "frequency");
        if (!frequency.isBlank()) {
            parts.add(frequency);
        }
        Integer days = integer(arguments, "durationDays");
        if (days != null && days > 0) {
            parts.add("先吃 " + days + " 天");
        }
        // 有效期也念：它是他刚被问过、亲口答的那一项，念回来他才知道自己那句话被怎么记下的
        String expiry = text(arguments, "expiryDate");
        if (!expiry.isBlank()) {
            parts.add("有效期到" + spokenDate(expiry));
        }
        // 总数也念：他刚说的「一共买了多少」，念回来他才知道记得对不对（2026-09-21 加）
        //
        // **单位一起念（2026-09-22 少爷加）**：从前只念裸数。他答「30片」，确认句是「一共 30」；
        // 他答「两盒」，确认句还是「一共 2」——同一个「一共 2」可以是 2 片也可以是 2 盒，
        // 而执行回话里却带着单位（「一共 30片」），两处对不上他会以为数被改过。
        // 数与单位由 enrichForConfirmation 在确认前只读算好（与执行同一份换算），放 SPOKEN_TOTAL_KEY；
        // 拿不到（纯单测，或按盒说的而一盒装多少没查到）就退回裸数：
        // 裸数含糊，但总比他以为"这个数被系统丢了"强。
        String spokenTotal = text(arguments, SPOKEN_TOTAL_KEY);
        if (!spokenTotal.isBlank()) {
            parts.add("一共 " + spokenTotal);
        } else {
            String total = text(arguments, "totalQuantity");
            if (!total.isBlank()) {
                parts.add("一共 " + total.replaceAll("\\.0+$", ""));
            }
        }
        return String.join("、", parts);
    }

    /**
     * 「一次2片、每日两次」这种把已经记下的用法念成人话的说法——<b>对外的那一份</b>。
     * <p>
     * <b>为什么把它暴露出来（2026-09-21 加）</b>：追问里还有一种回话要用它——老人有一句没听清时，
     * 系统要把刚才那个问题再念一遍（见 {@code VoiceCommandService#repeatQuestion}）。
     * 那一刻他真正担心的是「前面说的白说了没有」，所以重念时先要把已经记下的念一句。
     * <p>
     * 复述（确认时）与重念必须是<b>同一份措辞</b>：两处各写一份，迟早出现
     * 「确认时念的是 2 片、重念时念的是两片」这种对不上的说法，而老人只会觉得系统在乱说。
     * 所以这里只做转发，不另写一套。
     */
    public static String spokenUsage(Map<String, Object> arguments) {
        return boxUsage(arguments);
    }

    /**
     * 把 {@code yyyy-MM-dd} 念成「2027 年 5 月」。
     * <p>
     * 只念到年月：老人答的就是年月，具体哪一天是我们按"有效期含该月最后一天"补出来的——
     * 把补出来的 31 念给他核对，他无从核对。认不出格式就原样返回，绝不静默吞掉。
     */
    private static String spokenDate(String isoDate) {
        Matcher matcher = Pattern.compile("(\\d{4})-(\\d{2})").matcher(isoDate.trim());
        if (!matcher.find()) {
            return isoDate;
        }
        return Integer.parseInt(matcher.group(1)) + "年" + Integer.parseInt(matcher.group(2)) + "月";
    }

    /**
     * 「哪一顿」的尾巴，例：{@code "晚上那次"}；他没点明时段就返回空串。
     * <p>
     * 销账（吃了/漏了）这件事有两重身份：<b>哪一盒药</b> + <b>哪一顿</b>。
     * 药名纠错的反问只解决前者，若不同时把时段念出来，老人一点头就会被记到另一顿上。
     * 只认已知时段（{@link ReminderTimeResolver#isKnownSlot}）——认不出的字若也念进去，
     * 确认话术里会出现「新时间那次」这种谁也看不懂的说法。
     */
    private static String slotTail(Map<String, Object> arguments) {
        String timeSlot = text(arguments, "timeSlot");
        return ReminderTimeResolver.isKnownSlot(timeSlot)
                ? ReminderTimeResolver.slotLabel(timeSlot) + "那次" : "";
    }

    /**
     * 药名听岔时的反问。一律「先问药名对不对，再说我准备怎么做」——
     * 药名是整句话里唯一被他听错的地方，先让他否掉它，比说完一长串再问「对吗」有效得多。
     */
    private static String describeWithDrugCorrection(String toolName, Map<String, Object> arguments,
                                                     LocalDateTime now, String drugNameQuestion) {
        switch (toolName) {
            case "create_reminder":
                return drugNameQuestion + "是的话，我" + trimTrailingPunctuation(
                        describeRemindAt(arguments, now)) + "提醒您。" + repeatTail(arguments);

            // 销账这两条也要念「哪一顿」——药名纠错走的是这个分支，最容易把时段漏掉。
            // 老人说的是「我<b>晚上</b>的 999 感冒灵已经吃了」，反问却只问药名对不对，
            // 他一点头就记到了早上那顿上；而销错一顿的账比漏记更难发现（#5）。
            case "mark_dose_taken": {
                // 有 SPOKEN_DOSES 就照它念（与 describe 里那条同源）：药名纠错这条路同样
                // 是最容易把"哪一顿"漏掉的地方 —— 只反问"药名对不对"，他一点头就记到别处去了
                List<String> doses = stringList(arguments, SPOKEN_DOSES);
                if (!doses.isEmpty()) {
                    return drugNameQuestion + "是的话，我就记下"
                            + String.join("、", doses) + "已经吃过了。";
                }
                String when = slotTail(arguments);
                return drugNameQuestion + "是的话，我就记下"
                        + (when.isEmpty() ? "它" : "您" + when) + "已经吃过了。";
            }

            // 加药箱：纠正后的名字 + 用法一起念完再让他点头。
            // 分开问两次（先问药名对不对、再问是不是这一次吃两片）老人会烦，
            // 而且两次反问之间他可能就改口说别的了
            case MedicineBoxDraft.TOOL_NAME: {
                String usage = boxUsage(arguments);
                if (usage.isBlank()) {
                    // 与 describe 里那条同源：没说法时不许念「用法还没说清」，改说清后果
                    return drugNameQuestion + "是的话，我就把它记到药箱里，"
                            + "还不太清楚您怎么吃，所以先只记药箱、不给您排提醒——"
                            + "您说一句「一天吃两次」这样的，我就给您排上。";
                }
                return drugNameQuestion + "是的话，我就把它记到药箱里，"
                        + usage + "，从今天起提醒您。";
            }

            case MedicineBoxDraft.UPDATE_TOOL_NAME: {
                String change = boxUsage(arguments);
                if (change.isBlank()) {
                    return drugNameQuestion + "是的话，我就改它——"
                            + "不过您还没说改成什么，您说一句「一天吃两次」，"
                            + "或者「有效期到明年三月」这样的就行。";
                }
                return drugNameQuestion + "是的话，我就把它改成" + change + "。";
            }

            case MedicineBoxDraft.FINISH_TOOL_NAME:
                return drugNameQuestion + "是的话，我就把这一盒记成吃完了，药箱里不再显示它。";

            case MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME:
                return drugNameQuestion + "是的话，我就把那盒过期的从药箱里去掉。";

            case MedicineBoxDraft.STOP_TOOL_NAME:
                return drugNameQuestion + "是的话，我就把它从药箱里去掉，以后不再提醒您吃它。";

            default:
                return drugNameQuestion;
        }
    }

    /**
     * 改药箱数量的确认话术。三种改法各念各的，共同点是**一定要念出新的那个数**。
     * <p>
     * 「原来剩多少」来自 {@code currentRemaining}（由 {@code enrichForConfirmation} 在确认前查库补上）。
     * 它缺失时（这盒本来就没记清）不能硬算：deduct 就没法减，如实说让他数一下——
     * 不补默认值、不假装知道，与「有效期看不清就留空」是同一条原则。
     */
    private static String describeQuantityChange(Map<String, Object> arguments) {
        String drugName = boxDrugName(arguments);
        String who = drugName.isBlank() ? "这一盒药" : "「" + drugName + "」";
        String mode = text(arguments, "mode");
        String amount = plainNumber(text(arguments, "amount"));
        String current = plainNumber(text(arguments, "currentRemaining"));
        // 「掉了 3 片」比「掉了 3」好认。单位取不到就光念数字——总好过替他编一个
        String unit = text(arguments, "dosageUnit");
        String amountWithUnit = amount.isEmpty() ? "" : amount + unit;
        String currentWithUnit = current.isEmpty() ? "" : current + unit;

        if (MedicineQuantityAdjust.MODE_CLEAR.equals(mode)) {
            // 代价要明说：他换来的是"以后不提醒还剩多少"，不明说等于替他做了个他不知道的决定
            return "您是说" + who + "剩下多少数不清了，让我记成「没记清」吗？"
                    + "那样我就不再提醒您还剩多少、什么时候该买了；过期的提醒还是照常。";
        }
        if (MedicineQuantityAdjust.MODE_SET.equals(mode)) {
            return "您是说" + who + "您数过了，还剩 " + amountWithUnit + "，让我照这个数记吗？";
        }
        if (MedicineQuantityAdjust.MODE_DEDUCT.equals(mode)) {
            if (current.isEmpty()) {
                // 原来剩多少没记清 → 减不出新数字。这句反问同时也是一次追问：
                // 他接着说「那还有 25 片」就正好走 set
                return "您是说" + who + "掉了 " + amountWithUnit + "吗？这盒原来剩多少没记清，"
                        + "减不出来——您数一下现在还有多少，告诉我？";
            }
            BigDecimal left = new BigDecimal(current)
                    .subtract(new BigDecimal(amount.isEmpty() ? "0" : amount));
            if (left.signum() < 0) {
                left = BigDecimal.ZERO;
            }
            return "您是说" + who + "掉了 " + amountWithUnit + "吗？原来剩 " + currentWithUnit + "，掉 "
                    + amountWithUnit + "，那就是还剩 " + plainNumber(left.toPlainString()) + unit + "，对吗？";
        }
        return "您是要改" + who + "的数量吗？";
    }

    /** 20.0 → 20：念给老人的数字不能带小数点后多余的 0 */
    private static String plainNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return new BigDecimal(raw.trim()).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return raw.trim();
        }
    }

    /** {@code describeRemindAt} 的返回值末尾带顿号，接在「我……」前面时要去掉，否则两个逗号连读 */
    private static String trimTrailingPunctuation(String text) {
        return text.replaceAll("[，,、]+$", "");
    }

    /**
     * 把绝对时刻说成人话：「今天下午 3:30」「明天上午 8:00」「每天下午 6:00」。
     * <p>
     * 重复提醒<b>不能带上具体日期</b>：念「8月13日下午 6:00」老人会以为只有那一天，
     * 而实际是天天响。但他得知道<b>从哪天开始</b>，所以说成「今天起每天 / 明天起每天」——
     * 「明天起」正是今天的点已过时工具会做的顺延（判据同 {@link ReminderTimeResolver}），
     * 两处若各算一遍，老人听到的话和实际排的时间就会不一样。
     */
    private static String describeRemindAt(Map<String, Object> arguments, LocalDateTime now) {
        if (isBlank(arguments, "absoluteTime") && integer(arguments, "delayMinutes") == null) {
            // 时间都没解析出来还硬问一遍「您确认吗」没有意义，让流程往下走由工具去报错
            return "到时候";
        }
        Integer repeatDays = repeatDays(arguments);
        LocalDateTime target = reminderTime(arguments, now);
        if (target == null) {
            return "到时候";
        }

        // 用「下午 3:30」而不是「15:30」：老人日常说话就是这个讲法，
        // 而他正是确认环节里要核对时间的那个人，念法必须是他习惯的
        String clock = periodWord(target) + " " + clock(target);

        if (repeatDays != null) {
            LocalDate targetDate = target.toLocalDate();
            String every = ReminderTimeResolver.repeatWord(repeatDays);
            String start = targetDate.equals(now.toLocalDate()) ? "今天起" + every
                    : targetDate.equals(now.toLocalDate().plusDays(1)) ? "明天起" + every : every;
            return start + clock + "，";
        }

        // 「59分钟后，也就是下午 2:42」这种说法刻意不用了：老人说的是「一个小时后」，
        // 念回去变成 59 分钟，他会以为自己说错了；而时刻本身他能看钟核对，且这里算的
        // 分钟数是「从这一秒起算」，和他说出口的那一刻必然差个几十秒。
        // 只有工具压根没给绝对时刻（无从念起）时才退回落差说法。
        if (!isBlank(arguments, "absoluteTime")) {
            if (target.toLocalDate().equals(now.toLocalDate())) {
                return "今天" + clock + "，";
            }
            if (target.toLocalDate().equals(now.toLocalDate().plusDays(1))) {
                return "明天" + clock + "，";
            }
            return target.format(SPOKEN_DATE) + clock + "，";
        }

        long minutes = java.time.Duration.between(now, target).toMinutes();
        if (minutes >= 0 && minutes < 60) {
            return minutes + "分钟后，也就是" + clock + "，";
        }
        if (target.toLocalDate().equals(now.toLocalDate())) {
            return "今天" + clock + "，";
        }
        if (target.toLocalDate().equals(now.toLocalDate().plusDays(1))) {
            return "明天" + clock + "，";
        }
        return target.format(SPOKEN_DATE) + clock + "，";
    }

    /**
     * 把参数里的时刻解成 {@link LocalDateTime}，重复提醒按同一份规则做顺延。
     * <p>
     * 顺延在这里也要算：确认话术是老人核对时间的<b>唯一</b>一次机会，
     * 若这里念的是今天、而工具落库时顺延到了明天，他核对的是一个不会发生的时刻。
     */
    private static LocalDateTime reminderTime(Map<String, Object> arguments, LocalDateTime now) {
        Integer repeatDays = repeatDays(arguments);
        LocalDateTime target = parse(text(arguments, "absoluteTime"));
        if (target != null) {
            return ReminderTimeResolver.firstOccurrence(target, repeatDays != null, now);
        }
        Integer delay = integer(arguments, "delayMinutes");
        if (delay != null && delay > 0) {
            return now.plusMinutes(delay);
        }
        return null;
    }

    /**
     * 重复步长：<b>null=只提醒一次，1=每天，≥2=每 N 天</b>。
     * <p>
     * 判据委托 {@link ReminderTimeResolver#repeatDaysOf} —— 它与工具落库那一处是同一份。
     * 这里是<b>确认话术</b>，念出来的重复方式必须与真的落到库里的完全一致：
     * 老人对着这句话点头，他核对的就是自己会不会在错的日期被叫去吃药。
     */
    private static Integer repeatDays(Map<String, Object> arguments) {
        String repeat = text(arguments, "repeat");
        Integer fromWords = ReminderTimeResolver.repeatDaysOf(
                repeat, text(arguments, "absoluteTime"), text(arguments, "content"));
        Integer explicit = integer(arguments, "intervalDays");
        boolean saidNone = repeat.isEmpty() || "none".equalsIgnoreCase(repeat);
        if (explicit != null && explicit >= 2 && !saidNone) {
            return Math.min(explicit, ElderReminder.MAX_INTERVAL_DAYS);
        }
        return fromWords;
    }

    /**
     * 重复提醒要在复述里补上「这个疗程有多长」。
     * <p>
     * 不补的话老人只听到「每天 18:00 提醒您吃药」，无从核对<b>要吃到哪天</b>——
     * 而疗程天数恰恰是最容易被听错、也最该由他确认的一项（「吃一周」听成「吃一个月」，
     * 他会连着被打扰一个月）。
     * <p>
     * 措辞刻意避开「提醒」二字：整句话前半截已经是「您是让我……提醒您「X」吗？」，
     * 末尾再来一句「先提醒您 7 天」就是同一句里两个「提醒您」，
     * 老人听语音会糊成一团，分不清说的是"提醒了几次"还是"吃几天"。
     * 说「就先记 7 天」既接上了前半句的动作（记这条提醒），又说清了天数。
     */
    private static String repeatTail(Map<String, Object> arguments) {
        Integer repeatDays = repeatDays(arguments);
        if (repeatDays == null) {
            return "";
        }
        Integer days = integer(arguments, "durationDays");
        if (days == null || days < 1) {
            return "往后" + ReminderTimeResolver.repeatWord(repeatDays) + "都这样，不用了跟我说一声。";
        }
        return "就先记 " + days + " 天。";
    }

    /** 12 小时制钟点（配合「上午/下午」一起念） */
    private static String clock(LocalDateTime time) {
        int hour = time.getHour() % 12;
        if (hour == 0) {
            hour = 12;
        }
        return hour + ":" + String.format("%02d", time.getMinute());
    }

    /** 「8 点」念成「上午 8 点」比裸报时间更容易听懂 */
    private static String periodWord(LocalDateTime time) {
        int hour = time.getHour();
        if (hour < 6) {
            return "凌晨";
        }
        if (hour < 12) {
            return "上午";
        }
        if (hour < 14) {
            return "中午";
        }
        if (hour < 18) {
            return "下午";
        }
        return "晚上";
    }

    private static LocalDateTime parse(String absolute) {
        if (absolute.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(absolute.trim().replace('T', ' ')
                    .replace('/', '-'), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static Integer integer(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return null;
        }
        Object value = arguments.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? null : Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isBlank(Map<String, Object> arguments, String key) {
        return text(arguments, key).isBlank();
    }

    /** 取一串字符串（话术里那些"可能有好几条"的项，如 {@link #SPOKEN_DOSES}）；没有 / 不是数组都给空表 */
    private static List<String> stringList(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return List.of();
        }
        Object raw = arguments.get(key);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String value = String.valueOf(item).trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }
}
