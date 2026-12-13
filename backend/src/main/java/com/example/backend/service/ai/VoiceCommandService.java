package com.example.backend.service.ai;

import com.example.backend.common.util.ConsumabilityQuestion;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.common.util.SafetyGuard;
import com.example.backend.model.dto.RagAnswer;
import com.example.backend.model.dto.VoiceCommandResult;
import com.example.backend.model.entity.AiConversationLog;
import com.example.backend.service.AiConversationLogService;
import com.example.backend.service.rag.RagService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 语音指令编排：老人说一句话 → 判断是要「办事」还是「提问」→ 办事就调工具，提问就交给问答链路。
 * <p>
 * <b>为什么单独开一个入口，而不是改造现有的问答链路（{@code /api/rag/ask/stream}）：</b>
 * 现有问答链路是 SSE 流式逐字输出，而工具调用必须先拿到一段<b>完整</b>的 {@code tool_calls}
 * 才能执行——流式给不出「这个回合结束了」的边界给程序判断，两者在传输层面就互斥。
 * 强行塞进一条链路会让「需要工具时」多一次非流式往返，还要改动已经在跑的聊天代码。
 * 而这里其实是两个不同的场景：老人<b>按着麦克风说话</b>时是要系统动手，
 * 他<b>看对话窗口打字</b>时是要讲解。分开两条链路，各自简单，互不干扰。
 * <p>
 * 判断顺序（与 {@code ai.intent.chain} 一致）：
 * <ol>
 *   <li><b>规则层</b>：正则匹配老人最高频、句式最固定的那几句话。0 延迟 0 成本 100% 确定，
 *       而且它是唯一「模型全挂了也能用」的一层；</li>
 *   <li><b>模型层</b>：DeepSeek 主力 → Ollama 离线兜底，逐级降级；</li>
 *   <li>模型没有要求调工具 → 判定为提问，返回 {@link VoiceCommandResult#TYPE_KNOWLEDGE}
 *       让前端转到知识问答链路。</li>
 * </ol>
 * <p>
 * <b>写操作一律先确认</b>：判断依据见 {@link WriteActionPolicy}。
 * 二次确认的实现方式是给编排器传一个「执行前闸门」——工具在闸门返回 false 时<b>不会被执行</b>，
 * 动作会被暂存到 {@link PendingActionStore}，等老人点头再走 {@link #confirm}。
 * <p>
 * <b>待确认只回答「紧挨着它的那一句」</b>：它是一次性状态，任何一句新的指令进来都会让它作废
 * （见 {@link #handle} 开头）。否则老人改口说了别的事之后，那句「您是让我做 A 吗」还挂着，
 * 等他说声「好」就执行了 A——帮错忙比不帮忙更糟。
 * <p>
 * <b>老人说不全时先追问，别替他编</b>（见 {@link MedicineBoxDraft}）：老人说「医生今天开了一盒药，
 * 帮我加入药箱」，这句话里连药名都没有。字段不全的写操作<b>绝不能落库</b>——
 * 编一个药名或一个用量，等于替他吃药。所以这时返回 {@link VoiceCommandResult#TYPE_NEED_INFO}
 * 问一句（「这药叫什么名字？」），把他下一句话接回同一件半成品上，补齐了才走二次确认。
 * 他要是答非所问（一句槽位都抽不到），就当他在说别的事，把这件半成品丢掉——
 * 追问不能被用来劫持老人真正的需求。
 * <p>
 * <b>药名纠错（T4-2）</b>：老人说的药名若和已知药品「像但不完全像」（「阿斯匹林」→「阿司匹林」），
 * 不照错名办，也不替他改名，而是把候选摆出来反问一句「您说的是不是 XX？」——
 * 他答「对」时执行的是纠正后的名字，答「不是」就重新说。判定见 {@link VoiceDrugNameResolver}。
 * 这一步必须走在确认之前：工具一旦执行，老人再想改就只能把整句话重说一遍。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VoiceCommandService {


    /** 喂给模型的当前时间：老人按「几号几点」说话，格式也得是这个讲法 */
    private static final DateTimeFormatter SPOKEN_NOW = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm");

    /** 意图判断要的是确定性，不是创造力 */
    private static final double INTENT_TEMPERATURE = 0.1;
    private static final int INTENT_MAX_TOKENS = 400;

    /** 审计日志里单条输出的上限，避免工具返回的大 JSON 撑爆字段 */
    private static final int AUDIT_MAX_LENGTH = 900;

    /**
     * 追问里"没听清、把刚才那句再念一遍"最多几次（2026-09-21 加）。
     * <p>
     * <b>为什么要有上限</b>：老人说话含混、ASR 也常听错，"没听清"本身不该有惩罚——
     * 所以第一次不丢半成品、把问题原样再念一遍。但连着几次都接不上时，再念下去就是磨人，
     * 该体面收场（说清"先不记了"，而不是让他以为记上了）。
     * <p>
     * <b>为什么是 2 而不是把它并进 {@code maxRounds}</b>：那是两件事——
     * {@code round} 记的是"我问了几个字段"（问满五个就收手），
     * 这里是"同一句我念了几遍"。老人没听清不是他的错，不该拿它去消耗字段的额度：
     * 否则五个字段里错三次，剩下两个就永远问不到了。
     */
    private static final int MAX_RETRIES = 2;

    private static final String SYSTEM_PROMPT =
            "你是「安芯守护」的语音助手，服务的都是上了年纪的老人，他们往往是按着麦克风说了一句话。\n"
                    + "你的职责只有一件：判断老人这句话是不是要你「办一件具体的事」。\n"
                    + "1. 是在要求办事 → 调用对应的工具去办。时间、药名这类参数要尽量从他的话里取准，取不到就别猜。\n"
                    + "2. 老人在问「某个功能在哪、是干什么的、怎么弄」，尤其他说自己不认字、不会操作 → "
                    + "调用 " + AppModule.TOOL_NAME + " 把他带到那个页面上。"
                    + "他问的是「怎么去」，你要带路；他说的是「帮我办」（帮我加药、帮我把这个记下来），"
                    + "那才是办事，走对应的工具——这两件事不要搞混。\n"
                    +             "3. 不是在要求办事（在问知识、问药能不能一起吃、闲聊）→ 不要调用任何工具，"
                    + "直接用一句不超过 30 字的话回应，剩下的交给专门的问答系统。\n"
                    + "4. 绝不能假装已经办好：你只能通过调用工具来办事。"
                    // 第 4 条（2026-09-22 扩写）：实测老人说「帮我修改药箱里的小柴胡颗粒」，
                    // 模型因为"没说要改成什么"就**不调工具**，改用自由文本反问「您想改哪一项？」——
                    // 而自由文本反问不落半成品，老人下一句「一天吃一次」它手里空空如也，
                    // 只能反问"是哪盒药要改成一天吃一次"，药名就这么丢了（#2）。
                    // 缺的参数本来就是系统负责追问的（见 SlotDraft），不需要模型自己攒齐。
                    + "只要老人的话对应得上某个工具，即使缺参数也必须调用它——"
                    + "缺的那几项由系统负责追问。严禁用一句反问（「您想改成什么？」）代替工具调用："
                    + "那样你手里不会留下任何上下文，老人下一句话你就接不上了。\n"
                    + "5. 凡是「算」出来的数（还有几天到期、还能吃几天、现在是几点几号）都以工具返回和"
                    + "下面给你的当前时间为准，不要自己算、不要自己编。\n"
                    // 第 6 条（2026-09-21 加）：模型有时把自己的判断写进正文，老人听到一段独白。
                    // 出口那道清洗是兜底（见 ModelReplySanitizer），但治源在这里——
                    // 少爷实测的那句「老人这句话信息不完整…这更像是在回答某个问题…我先问清楚，不猜」
                    // 就是第 3 条「不超过 30 字」没守住、又没写清「只输出对他说的话本身」的结果。
                    // 刻意<b>不</b>把那几个坏例子抄进提示词：写进去等于给他示范了一遍。
                    + "6. 你说的每一句话都会被念给老人听。只输出要对他说的话本身——"
                    + "不要写你的判断、理由、分类，也不要解释你打算做什么、这句话属于哪一类；"
                    + "信息不够时就直接问他那一句，不要说明你为什么这么问。\n"
                    // 第 7 条（2026-09-22 加，修 #4）：少爷实测老人问「我的用药日历，还有什么药没吃」，
                    // 模型回了句「我这就帮您看看」就没有下文（当时清单里确实没有"用药日历"这件工具，
                    // 它只能拿最像的 query_today_reminders 去凑，答的却是另一批数据）。
                    // 工具已经补上（query_medication_plan），但"先应一声、其实没办"这个坏习惯要在这里堵死：
                    // 老人听不出"我这就去看看"是客套还是真去办了 —— 他等的是结果，不是承诺。
                    + "7. 不许说空承诺：不要对老人说「我这就帮您看看」「我去查一下」「稍等啊」这类话，"
                    + "说完却什么都没做。要查就先把工具调出来、拿回真数据再开口；实在办不了就直说。"
                    + "比如他问「我的用药日历，还有什么药没吃」，就先调用 query_medication_plan 查清楚，"
                    + "再把还没吃的几顿念给他听——而不是先回一句「我这就帮您看看」。\n"
                    // 第 8 条（2026-09-25 加，少爷定稿，删「跳过」的配套 S4）：
                    // 工具 mark_dose_missed 已随「跳过」整体删除（理由：漏服是系统按时间判的、不是老人说漏就漏；
                    // 他自认"忘了吃"却不通知家属 = 家属监护不到）。删完之后这句「我忘了吃」在工具表里
                    // **没有对应项** —— 模型会去凑最像的那一个，最像的就是 stop_medicine（「以后不吃了」）
                    // ⇒ 把整盒药停掉、他以后再也收不到提醒，比原来那个缺陷重得多。
                    // 规则层那半边由 RuleIntentResolver 的两道闸挡着（S1 的 ONE_OCCASION_TALK + S4 的 tryForgotDose）。
                    // 走到模型这里的只剩规则层没能确定归属的那几种说法，所以这里只守住两件事：
                    // ① 一个工具都不许调；② 该说哪一句由**上面的只读事实**给（那三句在 DoseTimeline 里，
                    //    按「这一顿现在处在时间线的哪一档」分）。模型手里没有 T，自己挑不出来。
                    + "8. 老人说「我忘了吃」「今天这顿没吃」这类话时，系统里**没有**任何工具能替他记「漏服/跳过」，"
                    + "也不要拿别的工具去凑——尤其**不要**用 stop_medicine 把他整盒药停掉"
                    + "（那会让他以后再也收不到这盒药的提醒）。**不要调用任何工具**，直接回他一句："
                    + "上面给你的只读事实里若写着「该对他说的是：……」，就**原样念那一句，一个字都不要改**；"
                    + "没写就回「" + DoseTimeline.NOT_YET_DOSE_REPLY + "」。\n"
                    + "老人说话可能不清楚、有口音，理解时按最贴近他生活场景的意思去理解。\n";

    private final RuleIntentResolver ruleIntentResolver;
    private final ToolCallOrchestrator toolCallOrchestrator;
    private final AiToolService toolService;
    private final PendingActionStore pendingActionStore;
    /**
     * 上一条播报存哪儿（#1「再说一遍」）。
     * <p>
     * 与 {@link #pendingActionStore} 是<b>两件不同的事</b>，别合并：
     * 那个存"还没办完的事"（取出即删、只能被执行一次）；
     * 这个存"我刚说出口的那句话"（可反复读取、10 分钟自然过期）。
     */
    private final LastSpokenReplyStore lastSpokenReplyStore;
    private final AiConversationLogService conversationLogService;
    private final VoiceDrugNameResolver drugNameResolver;
    /**
     * 按工具取「这件写操作缺什么、怎么问」的草稿。
     * <p>
     * 追问流程只此一套，而需要追问的工具不止一个（加药箱缺药名/总量，
     * 建提醒缺疗程天数）——所以这里要的是<b>按工具选草稿</b>，
     * 而不是在服务里为每件工具写一个分支（分支之间会长歪）。
     */
    private final SlotDrafts slotDrafts;
    private final ObjectMapper objectMapper;
    /**
     * 知识问答链路（RAG）。
     * <p>
     * <b>为什么语音这条链路要它（2026-09-27 少爷定）</b>：走到"没命中工具"这一步时
     * 拿到的只是一句<b>模型的裸答</b> —— 它没查药品知识库，也不知道档案里写着什么。
     * 老人对着麦克风问「芒果我能不能吃」，就这么得到一句没有依据、也没看过他过敏史的话。
     * 交给 RAG 之后，同一个问题在<b>麦克风这边和页面上</b>得到的是同一份答案：
     * 查过资料、带得出处、带上他的健康档案。
     */
    private final RagService ragService;

    /**
     * 处理一句老人语音。
     *
     * @param userId    当前老人用户ID
     * @param utterance ASR 转写后的原话
     * @return 处理结果，前端据 {@code type} 决定播报/确认/追问/转问答
     */
    public VoiceCommandResult handle(Long userId, String utterance) {
        return handle(userId, utterance, ScreenContext.EMPTY);
    }

    /**
     * 同上，但带上老人按下麦克风时屏幕上正摆着什么（见 {@link ScreenContext}）。
     * <p>
     * <b>这一层只做一件事：把刚说出口的那句话记下来</b>（供「再说一遍」重播，见 #1）。
     * 为什么不散在各个 return 前逐个记：这条链路的出口有七八个（追问、确认、执行、带路、
     * 问知识、降级…），逐个去记迟早漏一个——而漏掉的那个出口很可能正是老人最想重播的那句。
     * 包在最外层，谁返回都逃不掉。
     */
    public VoiceCommandResult handle(Long userId, String utterance, ScreenContext context) {
        VoiceCommandResult result = handleInternal(userId, utterance, context);
        rememberSpokenReply(userId, result);
        return result;
    }

    private VoiceCommandResult handleInternal(Long userId, String utterance, ScreenContext context) {
        if (userId == null) {
            return VoiceCommandResult.degraded("请先登录，再让我帮您办事");
        }
        String text = utterance == null ? "" : utterance.trim();
        if (text.isEmpty()) {
            return VoiceCommandResult.degraded("我没听清，请您再说一遍");
        }

        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        // ⓪ 安全防护（2026-10-29 少爷要求补的口子）：注入 / 危险请求不进模型。
        //
        // <b>为什么补在这里</b>：这是老人说话的主链路，模型手里握着 20 个工具，
        // 而此前整条路一句都不过 {@link SafetyGuard}（紧急助手、RAG 都过了，唯独最忙的这条没过）。
        // 危害不在"改数据"（写操作全在 {@code WriteActionPolicy.ALWAYS_CONFIRM} 里，注入也得老人点头），
        // 而在"该拒绝回答的却答了"——问致死剂量、问怎么自伤，这条路会直接送去模型。
        //
        // <b>为什么放在最前面（连"再说一遍"和待确认件都不碰）</b>：
        // 被拦下的这句话对任何状态都不该有影响 —— 待确认件（{@code pendingActionStore}）没被取走，
        // 老人刚被问「您是让我…吗」时夹了句怪话，再点「好」照样能办成，不会白问一轮。
        //
        // ⚠️ 过滤器<b>只认"动词 + 指向规矩的宾语"</b>，老人自己的「我刚才说的作废，我重新说」
        //    「作废刚才那个，重新说一遍」都不会命中（少爷 2026-10-29 特别交代要防的误拦，已钉单测）。
        if (!SafetyGuard.isSafe(text)) {
            log.warn("语音链路拦截注入/危险请求 - userId: {}, 原话: {}", userId, text);
            // ⚠️ 不能走 audit()：那里 safetyPassed 写死 true（它是"正常办完一件事"的账）。
            // 这一句恰恰是被安全防护拦下的，必须记 false —— 否则事后查"哪天有注入"
            // 会被记成"安全通过"，日志等于说谎。与紧急助手那条路的口径一致（见 AiEmergencyServiceImpl）
            try {
                conversationLogService.saveLog(userId,
                        AiConversationLog.QueryType.VOICE_COMMAND.getCode(),
                        text, "[安全拦截] 注入或危险请求，不进模型、不动任何状态", false);
            } catch (Exception e) {
                log.error("语音链路安全拦截审计写入失败 - userId: {}, 错误: {}", userId, e.getMessage());
            }
            return VoiceCommandResult.rejected(SafetyGuard.refusalMessage());
        }

        // 规则层先算一次：既要用来分发，也要用来判断"老人这句是不是在回答我的追问"。
        // 命中的规则**只是参考**，不是"他说了新事"的判决（2026-09-21 改）：
        // 规则层认不出上下文，它会把正在补答的那句也认成一条新指令——
        // 老人答药名「阿司匹林肠溶片」，它把光秃秃的药名当成「我吃了」（见 tryTookMedicine），
        // 于是补答被吞掉、追问链断在半路。所以这里把 ruleHit 交给 tryContinueSlotFilling，
        // 由它按「这句落在不落在刚问的那一项上」来定；只有明显是另一件事时才让规则层抢走。
        Optional<RuleIntentResolver.RuleMatch> ruleHit = ruleIntentResolver.resolve(text, now);

        // 「再说一遍」：只把上一条播报原样念一次，**什么状态都不动**（#1）。
        //
        // 必须拦在 pendingActionStore.take() 之前，这是个容易踩的坑：
        // 老人听到「您是让我记下「感冒灵颗粒」晚上那次已经吃过了吗？」→ 没听清 → 说「再说一遍」
        // → 若照常往下走，那句 take() 会把待确认件取出来丢掉 → 他再点「好」时
        // 系统答"没有等您确认的事了"，而他什么都没做错。
        //
        // 同一句「再说一遍」在两处是同一件事：半成品在世时，上一条播报正好就是那声追问，
        // 重播它 = 把问题再念一遍（与 #44 的"没听清就重念"合流，不必各写一套）。
        if (ruleHit.isPresent() && RuleIntentResolver.REPLAY_TOOL.equals(ruleHit.get().getToolName())) {
            return replayLastSpoken(userId);
        }

        // 上一件「还没说完的事」：取出即删（原子），拿到手里再决定怎么处理。
        //
        // 这里不能只是"清掉旧的"。它有两种状态，处理方式正好相反：
        //   · NEED_SLOTS —— 老人在补信息，这一句要接回同一件半成品上（否则药名问了两遍还是空的）；
        //   · CONFIRM    —— 老人在别的时候就说过"改口"了，旧动作必须作废。
        //
        // 为什么"改口就作废"必须保留、且必须发生在分发之前：
        //   老人说 A → 系统问「您是让我做 A 吗」→ 老人改口说了 B（B 又不需要确认）
        //   → A 还挂在 Redis 里，等老人几分钟后随口说声「好」，执行的是 A。
        // 帮错忙比不帮忙更糟，所以这个方向必须保守：宁可让他重说一遍。
        //
        // 为什么放在"空话"判断之后：老人"说了但没听清"（空字符串）不算改口——
        // 这时若把 pending 清掉，他再点一下「好」就会被告知"没有等您确认的事了"，
        // 而他其实什么都没做错。
        Optional<PendingActionStore.PendingAction> unfinished = pendingActionStore.take(userId);
        if (unfinished.isPresent() && unfinished.get().needsSlots()) {
            Optional<VoiceCommandResult> filled =
                    tryContinueSlotFilling(userId, text, unfinished.get(), now, context, ruleHit);
            if (filled.isPresent()) {
                return filled.get();
            }
            // 空 = 这句不像在补答（见 tryContinueSlotFilling），那就当他是在说一件新的事，
            // 半成品已在 take 时丢掉，继续往下正常分发
        }

        // ①.5 「这个东西我能不能吃 / 能不能跟别的药一起吃」——**直接走问答，不给模型判错的机会**。
        //
        // 为什么要在模型之前硬拦（2026-09-27 少爷拍板）：
        //   少爷实测老人问「今日养生里说的鸡蛋，我能不能吃啊」，模型把它判成"替他把课文念一遍"。
        //   工具的描述里明明写了"他问养生内容里那件事对不对是知识问题、不要用它"，模型照样判错 ——
        //   判错的代价不该由老人承担：他提的问题没被回答，反而听到课文被重念一遍。
        //   这类问句句式极其固定（"能不能…吃"），用正则认比让模型猜可靠得多。
        //
        // 而且它还有第二个必须硬拦的理由：这类问题的答案**取决于他的健康档案**
        //   （芒果过敏的人问"芒果能不能吃"，答案和资料上写的正好相反）。
        //   只有把它稳稳地送进问答链路，档案才真的有机会摆到回答者眼前；
        //   走模型那条路，档案一个字都带不进去。
        //
        // 放在这里（半成品处理之后、规则层之前）而不是最前面：
        //   · 排在后面，才不会劫持"他正在补答的那句话"——那件事由上一段接管掉了；
        //   · 排在规则层前面，是因为规则层认不出问句，一旦落到规则层就可能被当成别的指令。
        if (ConsumabilityQuestion.looksLike(text)) {
            log.info("他问的是「能不能吃/喝/一起用」，直接走知识问答 - userId: {}, 原话: {}", userId, text);
            audit(userId, text, "[问能不能吃] 直接走问答链路（不交给模型判是不是指令）");
            return answerKnowledge(userId, text, null, "rag");
        }

        // ① 规则层
        if (ruleHit.isPresent()) {
            RuleIntentResolver.RuleMatch match = ruleHit.get();
            log.info("语音指令命中规则层 - userId: {}, 规则: {}, 工具: {}, 需确认: {}",
                    userId, match.getMatchedRule(), match.getToolName(), match.isNeedsConfirmation());
            // 「我忘了吃」不是一个工具（S4，2026-09-25）：一个字段都不写库，
            // 只是按"这一顿现在处在时间线的哪一档"回他一句（见 DoseTimeline#doseWindowReply）。
            // 放在这里而不是让模型答：这句话本身不含任何时间信息，模型手里没有 T、算不出来。
            if (RuleIntentResolver.FORGOT_DOSE_TOOL.equals(match.getToolName())) {
                Optional<String> sentence =
                        toolService.doseWindowReply(userId, match.getArguments(), context, now);
                if (sentence.isPresent()) {
                    log.info("他自认漏了这顿，按窗口回一句 - userId: {}, 原话: {}, 回: {}",
                            userId, text, sentence.get());
                    audit(userId, text, "[自认漏了这顿] " + sentence.get());
                    return VoiceCommandResult.rejected(sentence.get());
                }
                // 认不出他指的是哪一顿（没有到点窗、话里也没有药名/时段）：不硬答，
                // 落到模型层去问一句「您说的是哪一盒药」—— 替他挑一顿再念个时间，比不答更糟。
                log.info("他自认漏了这顿，但认不出是哪一顿，交回模型 - userId: {}, 原话: {}",
                        userId, text);
            } else {
                return dispatch(userId, match.getToolName(), match.getArguments(), text,
                        "rule", match.isNeedsConfirmation(), now, context);
            }
        }

        // ② 模型层（带降级）
        try {
            ToolCallOrchestrator.Outcome outcome = toolCallOrchestrator.run(
                    buildMessages(userId, text, context, now),
                    INTENT_TEMPERATURE,
                    INTENT_MAX_TOKENS,
                    userId,
                    // 闸门：写操作先别执行，交回来走二次确认
                    (toolName, arguments) -> !shouldConfirm(toolName, arguments));

            if (outcome.hasBlocked()) {
                ToolCallOrchestrator.ToolInvocation blocked = outcome.getBlocked();
                return dispatch(userId, blocked.getToolName(), blocked.getArguments(), text,
                        outcome.getProviderName(), true, now, context);
            }

            if (outcome.hasExecution()) {
                // 事已经办了，这一句只是把"办好了"说给他听。
                // 为什么不能直接念 outcome.getContent()：那是模型最后那一轮的自由文本，
                // 它有可能通篇都在跟自己商量（「用户说要加药，我需要先查一下药箱……」）——
                // 老人听到的会是一段没有一句是对着他说的独白。见 ModelReplySanitizer。
                // 兜底用「已经帮您办好了」：此刻工具确实执行过了，这句话不会说错。
                String reply = ModelReplySanitizer.forSpeech(outcome.getContent(), "已经帮您办好了");
                ToolCallOrchestrator.ToolInvocation last =
                        outcome.getExecutions().get(outcome.getExecutions().size() - 1);
                audit(userId, text, "[已执行] " + describe(outcome.getExecutions()));

                // ⚠️「调用过」不等于「办成了」：工具返回里那个 success 是它自己在说
                //    「这件事我没办成，原因写在 message 里」（典型：加药时药名对上好几盒，
                //    它反问「您说的是哪一种」）。这种时候绝不能报 executed ——
                //    前端会照 executed 去刷那四份清单、还会给 add_medicine_box 挂冲突检测，
                //    而老人听到的是那句反问，他会以为药已经加进去了，其实一行都没写。
                //    ⚠️ 规则链路 resultAfterTool 早就判了这一条，模型链路原来只看 hasExecution()、
                //    从不看 success ⇒ 同一件事，从规则层进来报"没办成"、换个说法从模型层进来
                //    报"办好了"，两条路结论正好相反（2026-09-27 查实；同样的病在
                //    daily_lesson_action 上修过一次，这次是把它补成通用判据）。
                //    判"任一失败"而不是"只看最后一次"：一口气说了好几件事时，只要有一件没办成
                //    就该说没办成 —— 漏报失败远比误报失败严重（价值底线那条）。
                Optional<ToolCallOrchestrator.ToolInvocation> failed =
                        outcome.getExecutions().stream()
                                .filter(inv -> !toolSucceeded(inv.getResult()))
                                .reduce((first, second) -> second);
                if (failed.isPresent()) {
                    log.info("模型链路上的工具自己说没办成，按 degraded 回 - userId: {}, tool: {}",
                            userId, failed.get().getToolName());
                    return VoiceCommandResult.degraded(
                            replyFromToolMessage(failed.get().getResult()));
                }

                // 「替他按按钮」这一类工具的成果<b>不在"办好了"这句话里，而在一个动作上</b>：
                // 包成 executed 发下去，前端只会把回话念一遍，课文一个字都不念——
                // 老人听到的是一句许给他、又不会兑现的话（「这就念给您听」，然后没有下文）。
                // 规则层命中那条路走的是 {@link #resultAfterTool}，它认得 uiAction；
                // 模型这条路原先直接包成 executed，于是同一件事"规则层认得出就说得好、
                // 换个说法认不出就哑掉"（2026-09-26 真机探针实测：说「念吧」时正是这样）。
                // 判据只看<b>这次执行的是不是那张卡片的工具</b>，别的工具一概不受影响。
                Optional<ToolCallOrchestrator.ToolInvocation> cardCall =
                        outcome.getExecutions().stream()
                                .filter(inv -> DailyLessonAction.TOOL_NAME.equals(inv.getToolName()))
                                .reduce((first, second) -> second);
                if (cardCall.isPresent()) {
                    Optional<DailyLessonAction> pressed =
                            DailyLessonAction.byId(cardCall.get().argumentAsText("action"));
                    if (pressed.isPresent()) {
                        return VoiceCommandResult.uiAction(pressed.get().reply(),
                                pressed.get().id(), outcome.getProviderName());
                    }
                }

                return VoiceCommandResult.executed(reply, last.getToolName(),
                        outcome.getProviderName(), Map.of("toolCalls", toolNames(outcome.getExecutions())));
            }

            // 没有工具调用 → 这不是指令，是提问。
            //
            // 这一句同样是模型自由文本，而且是**要念出来的**（前端 knowledge 分支直接 TTS）。
            // 它尤其容易漏思考内容：系统提示要求模型先判"这是在办事还是在提问"，
            // 它有时会把这段判断过程直接写进正文（「用户问的是药能不能一起吃，这不是让我办事，
            // 我应该直接回答……」），老人的喇叭里就响了这么一段。
            // 判成自言自语时不硬念，改念 UNSPEAKABLE_FALLBACK 让他再问一遍——
            // 前端仍会给出「看详细回答」的入口，答案照样拿得到。
            //
            // 2026-09-27 起这里改走 {@link #answerKnowledge}：先拿 RAG 那份**查过资料、
            // 带得出处、带上健康档案**的答案；RAG 查不到（闲聊之类）才退回模型刚才这句。
            // 模型那句仍作为兜底保留 —— 不是所有提问都在药品知识库里，
            // 对"今天天气怎么样"强行拿 RAG 答只会得到一句"没找到相关用药资料"。
            log.info("语音指令未命中工具，按知识问答处理 - userId: {}, 通道: {}",
                    userId, outcome.getProviderName());
            return answerKnowledge(userId, text, outcome.getContent(), outcome.getProviderName());

        } catch (ToolCallOrchestrator.AllProvidersUnavailableException e) {
            // 规则层已在前面拦掉了最高频的几句，所以走到这里是真的遇到陌生表达又没通道可用
            log.error("语音指令模型通道全不可用 - userId: {}, 错误: {}", userId, e.getMessage());
            return VoiceCommandResult.degraded("我这会儿有点反应不过来，您再说一遍，或者说得再简单一点");
        } catch (Exception e) {
            log.error("语音指令处理异常 - userId: {}", userId, e);
            return VoiceCommandResult.degraded("我没能处理好，请您再说一遍");
        }
    }

    /**
     * 把一个"提问"答出来（要念给老人听的那一句）。
     * <p>
     * <b>顺序：先 RAG，再退回模型那句话</b>（2026-09-27 少爷拍板）。
     * RAG 那份答案查过药品知识库、带得出处、还带上他的健康档案 —— 同一句话在麦克风这边
     * 和在页面上得到的是同一个。而模型那句是<b>裸答</b>：不查资料、不知道档案里写着什么。
     * <p>
     * <b>为什么不能一律走 RAG</b>：老人也会问跟用药无关的事（「今天天气怎么样」）。
     * 那种问题 RAG 必然检索不到，硬答只会得到一句「暂时没有找到与这个问题相关的用药资料」——
     * 比模型原来那句还差。所以只有 RAG 真拿到东西（有引用，或者是那两种"本来就是给人听的话"的
     * 拒答）才用它，否则照旧念模型那句。
     *
     * @param modelReply 模型刚才给的那句自由文本；硬拦那条路没有模型答案，传 null
     * @param source     由哪一层答的（写审计日志用）
     */
    private VoiceCommandResult answerKnowledge(Long userId, String question,
                                               String modelReply, String source) {
        if (ragService != null) {
            try {
                RagAnswer rag = ragService.ask(question, userId);
                String spoken = ragAnswerForSpeech(rag);
                if (!spoken.isEmpty()) {
                    log.info("知识问答走 RAG - userId: {}, 模式: {}, 引用: {} 条",
                            userId, rag.getMode(),
                            rag.getSources() == null ? 0 : rag.getSources().size());
                    return VoiceCommandResult.knowledge(spoken, "rag");
                }
                log.info("RAG 没命中资料，退回模型那句话 - userId: {}", userId);
            } catch (Exception e) {
                // 问答链路挂了不该把老人的这一声也弄丢：退回模型刚才那句，他至少能听到一句回话
                log.warn("知识问答走 RAG 失败，退回模型那句话 - userId: {}, 错误: {}", userId, e.getMessage());
            }
        }
        return VoiceCommandResult.knowledge(
                ModelReplySanitizer.forSpeech(modelReply, ModelReplySanitizer.UNSPEAKABLE_FALLBACK),
                source);
    }

    /**
     * RAG 的答案 → 念得出口的那一句；这份答案不值得念时返回空串（调用方退回模型那句）。
     * <p>
     * <b>什么时候不值得念</b>：检索一条都没命中（那说明这个问题不在药品知识库里，
     * 强行念出「暂时没有找到相关资料」是句废话）。而两种<b>拒答</b>恰恰是"本来就写给老人的话"，
     * 必须念出来——尤其"您还没填过敏史"那句，它就是要推他去补档案的。
     */
    private static String ragAnswerForSpeech(RagAnswer rag) {
        if (rag == null) {
            return "";
        }
        boolean worthSpeaking = RagAnswer.MODE_GUARDED.equals(rag.getMode())
                || RagService.MODE_NEED_PROFILE.equals(rag.getMode())
                || (rag.getSources() != null && !rag.getSources().isEmpty());
        String answer = rag.getAnswer();
        if (!worthSpeaking || answer == null || answer.isBlank()) {
            return "";
        }
        // [1][2] 这种引用编号念出来只是噪音（老人听到的是"资料一资料二"），念之前剥掉。
        // 屏幕上那份仍带编号（前端显示的是同一句 reply），他真想对出处时照旧看得见。
        String spoken = answer.replaceAll("\\[\\d{1,2}](\\[\\d{1,2}])*", "");
        spoken = SpeechTextCleaner.stripEmoji(spoken);
        return ModelReplySanitizer.clean(spoken);
    }

    /**
     * 把老人这一句接回上一条没说完的指令上。
     * <p>
     * 三个出口，顺序就是优先级：
     * <ol>
     *   <li><b>他不像在回答</b>（一句槽位都抽不到，比如「我今天心情不好」）→ 返回
     *       {@code Optional.empty()}，不当补答，让他去说别的事。追问不能用来劫持老人真正的需求；</li>
     *   <li><b>补齐了</b> → 转二次确认。此时才第一次把整件事念给他核对；</li>
     *   <li><b>还差</b> → 接着问下一个，但最多问 {@link MedicineBoxDraft#MAX_ROUNDS} 轮。</li>
     * </ol>
     * 半成品只在这一处存活：出门往右，要么变成一次确认，要么被丢掉——
     * 它绝不会「停在半路」被后来某个「好」字触发。
     *
     * @param ruleHit 规则层对这句话的单独解读。「命中了规则就是他说了新事」这条旧判据
     *                （2026-09-21 改）在补答场景下是错的：规则层看不见上下文，
     *                老人答的那句药名它照样认成「我吃了」。所以这里改问
     *                {@link SlotDraft#answersSlot}——<b>只有这句话落在刚问的那一项上，补答才优先</b>；
     *                落在别处才让规则层那条新指令拿走它。
     */
    private Optional<VoiceCommandResult> tryContinueSlotFilling(Long userId, String text,
                                                               PendingActionStore.PendingAction unfinished,
                                                               LocalDateTime now,
                                                               ScreenContext context,
                                                               Optional<RuleIntentResolver.RuleMatch> ruleHit) {
        SlotDraft draft = slotDrafts.forTool(unfinished.toolName());
        if (draft == null) {
            // 理论上到不了这里：能存成 NEED_SLOTS 的工具一定登记过草稿。
            // 真到了（比如工具改过名）就丢掉，别带着一件不知缺什么的半成品往下走
            log.warn("半成品对应的工具没有登记槽位草稿，已丢弃 - tool: {}", unfinished.toolName());
            return Optional.empty();
        }

        // 「像不像在补答」与「落在不落在刚问的那一项上」，用**或**合成一条（2026-09-26 少爷拍板）。
        //
        // <b>为什么要改（真机实测挖出来的坑）</b>：这两条原本是"与"——两条都得成立才放行。
        // 可有些答案**只有第二问认得**：本项目「一直吃吗？还是吃到哪一天」那一问上，
        // 老人答「吃两个星期」，answersSlot 明明是 true（它就是这一问的答案），
        // 而 looksLikeAnswer 只算"这句像不像在答题"、刻意没收时长 ⇒ false。
        // 两者取与 ⇒ 判成"没听清"重念；连错三次 ⇒ **整件疗程当场作废**，
        // 而他那句话答得完全正确。**判据之间互相打架，受伤的是老人。**
        //
        // 第二条（下面那个 if）仍然保留：他真说了件别的事（答非所问）时，
        // 规则层那条指令要能照常生效 —— 追问不能用来劫持老人真正的需求。
        boolean answersTheQuestion = draft.answersSlot(unfinished.askedSlot(), text);
        boolean anythingParsed = draft.looksLikeAnswer(text) || answersTheQuestion;

        // 「一个字段都抽不到，规则层也没命中别的事」= 我们没听清（他说话含混，或 ASR 听错）。
        // 这时**绝不能丢半成品**：它是系统唯一的记忆（语音链路不带对话历史，见 buildMessages），
        // 丢了就等于他前面答的全白说。2026-09-21 实测：老人答「一天吃三次」被听成「你坚持三次」，
        // 半成品当场作废；他听系统说「您再问我一遍」又补了一遍，系统却反问「您说的是哪种药呀」。
        // <b>分辨「没听清」与「他在说别的事」的判据只有一条：有没有别的东西可执行。</b>
        // 规则层命中了别的工具，那是他真有事要办，让他去办；什么都没命中才当作没听清。
        if (!anythingParsed && ruleHit.isEmpty()) {
            return Optional.of(repeatQuestion(userId, unfinished, draft, text));
        }
        if (!anythingParsed || (!answersTheQuestion && ruleHit.isPresent())) {
            log.info("追问后这句不像在答刚问的那一项，丢掉半成品按新指令处理 - userId: {}, 问的是: {}, 原话: {}",
                    userId, unfinished.askedSlot(), text);
            audit(userId, unfinished.originalUtterance(),
                    "[追问未答上，已放弃] 原问：" + unfinished.spokenSummary() + " → 老人说：" + text);
            return Optional.empty();
        }

        Map<String, Object> filled =
                draft.merge(unfinished.arguments(), text, unfinished.askedSlot());

        // 他把刚说过的又说了一遍（见 SlotDraft#repeatedAnswer）：提醒他一句、接着问剩下的。
        // 放在这里而不是当"答非所问"处理，是因为这两种情形的收场完全相反——
        // 答非所问要丢掉半成品、让他去办新事；重复答要留着半成品，因为他正在答这道题。
        if (draft.repeatedAnswer(unfinished.arguments(), filled, unfinished.askedSlot())) {
            return Optional.of(repeatAnswer(userId, unfinished, draft, filled, text, now, context));
        }

        List<String> missing = draft.missing(filled);

        if (missing.isEmpty()) {
            audit(userId, unfinished.originalUtterance(), "[追问已补齐] " + unfinished.arguments()
                    + " + 「" + text + "」→ " + filled);
            return Optional.of(dispatch(userId, unfinished.toolName(), filled,
                    unfinished.originalUtterance(), "rule", true, now, context));
        }

        // 下一个该问的：**缺、且还没问过**。不是「缺什么问什么」——
        // 老人答过「不知道」的项仍然是空的，照「缺什么问什么」会原样再问一遍，
        // 五轮全耗在同一句上。判据收在 SlotDraft#nextSlot 里，各草稿自己排顺序。
        String nextSlot = draft.nextSlot(filled, unfinished.askedSlots());

        // 两种情况都表示"问到头了"，收场方式相同：缺的是「不问也行」的就带着空字段把事办了，
        // 缺的是「不问就办不成」的才真放弃。
        //   · nextSlot == null          —— 缺的那几项都已经问过一遍（他答的是「不知道」）
        //   · blockedForever            —— 关键项（药名）问过一遍还是空的，再问别的也是白问
        if (nextSlot == null || draft.blockedForever(filled, unfinished.askedSlots())) {
            List<String> blocking = draft.blocking(filled);
            if (blocking.isEmpty()) {
                audit(userId, unfinished.originalUtterance(),
                        "[该问的都问过了，缺的是可空字段，照记] 仍缺 " + missing);
                return Optional.of(dispatch(userId, unfinished.toolName(), filled,
                        unfinished.originalUtterance(), "rule", true, now, context, false));
            }
            audit(userId, unfinished.originalUtterance(),
                    "[问过一遍仍缺关键项，放弃] 仍缺 " + blocking);
            return Optional.of(VoiceCommandResult.degraded(draft.giveUpMessage()));
        }

        if (unfinished.round() >= draft.maxRounds()) {
            // 问不动了就收手：继续问下去老人会烦，硬凑齐又等于替他编。
            // 但「收手」有两种收法，看缺的是哪一档：
            //   · 缺的是「不问也行」的（一共买了多少这种）→ 带着空字段把事办了。
            //     老人报不出数，不等于这盒药不该进药箱——药进不了药箱，连过期提醒都没有。
            //     空着只是算不出「还能吃几天」，而那一栏本来就会因为数量未知而自觉不报。
            //   · 缺的是「不问就办不成」的（药名）→ 才真的放弃，并把没办成说清楚。
            List<String> blocking = draft.blocking(filled);
            if (blocking.isEmpty()) {
                audit(userId, unfinished.originalUtterance(),
                        "[追问超限但缺的是可空字段，照记] 仍缺 " + missing);
                return Optional.of(dispatch(userId, unfinished.toolName(), filled,
                        unfinished.originalUtterance(), "rule", true, now, context, false));
            }
            audit(userId, unfinished.originalUtterance(),
                    "[追问超限放弃] 已问 " + unfinished.round() + " 轮，仍缺 " + blocking);
            return Optional.of(VoiceCommandResult.degraded(draft.giveUpMessage()));
        }

        List<String> askedSlots = new java.util.ArrayList<>(unfinished.askedSlots());
        askedSlots.add(nextSlot);
        return Optional.of(askForSlot(userId, unfinished.toolName(), draft, filled, nextSlot,
                askedSlots, unfinished.originalUtterance(), unfinished.round() + 1, now));
    }

    /**
     * 问老人一句、把半成品连同「问过几轮」「问过哪些」一起挂上去。
     *
     * @param draft      这件工具缺什么、怎么问（按工具选，见 {@link SlotDrafts}）
     * @param slot       要问的槽位（药名 / 一次吃多少 / 一天吃几次 / 一共多少 / 有效期）
     * @param askedSlots 已经问过的槽位（含这次要问的）
     * @param round      这是第几轮（第一轮为 1）
     */
    private VoiceCommandResult askForSlot(Long userId, String toolName, SlotDraft draft,
                                          Map<String, Object> arguments, String slot,
                                          java.util.List<String> askedSlots,
                                          String originalUtterance, int round,
                                          LocalDateTime now) {
        String question = draft.questionFor(slot, arguments);
        pendingActionStore.save(userId, new PendingActionStore.PendingAction(
                toolName, arguments, question, originalUtterance,
                PendingActionStore.State.NEED_SLOTS, slot, askedSlots, round, 0));
        audit(userId, originalUtterance, "[追问 " + round + "/" + draft.maxRounds()
                + " " + slot + "] " + question);
        return VoiceCommandResult.needInfo(question, toolName,
                Map.of("slot", slot, "question", question));
    }

    /**
     * 「我没听清，您再说一遍」——<b>半成品留着不动，把刚才那一项原样再念一遍</b>。
     * <p>
     * <b>为什么要单独一个方法、而不复用 {@link #askForSlot}</b>：
     * 那一个做的是「换下一个问题问」，它会 {@code askedSlots.add(slot)} 并把 {@code round} 加一。
     * 而听不清时这两件事<b>一件都不该做</b>——
     * <ul>
     *   <li>{@code round} 记的是「问过哪几个字段」，老人没听清不是他的错，不该拿它抵额度；
     *       五个字段里错三次就再也问不完剩下两个了；</li>
     *   <li>{@code askedSlots} 一旦记上「这一项问过了」，下一轮选下一句时就会跳过它，
     *       而他其实还没答上来。不动它，他下一句<u>接上了就能归位</u>（补答判据看的是
     *       {@code askedSlot} 落在哪一项，不是 askedSlots）。</li>
     * </ul>
     * <p>
     * 重念时先把<b>已经记下的用法念一句</b>：他此刻最担心的是"前面白说了"——
     * 只说"再念一遍"他多半以为要从头再来，而念一句"已经记下的用法是一次半片"
     * 他才肯顺着补那一句。措辞与确认复述同一份（见 {@code WriteActionPolicy#spokenUsage}）。
     * <p>
     * 连着 {@link #MAX_RETRIES} 次都接不上就收手：说清"先不记了"，别让他以为记上了。
     *
     * @return 还有额度 → {@code needInfo}（重念）；额度用完 → {@code degraded}（体面收场）
     */
    private VoiceCommandResult repeatQuestion(Long userId, PendingActionStore.PendingAction unfinished,
                                              SlotDraft draft, String text) {
        if (unfinished.retries() >= MAX_RETRIES) {
            log.info("一连 {} 次没听清，不再重念 - userId: {}, 问的是: {}, 原话: {}",
                    unfinished.retries(), userId, unfinished.askedSlot(), text);
            audit(userId, unfinished.originalUtterance(),
                    "[听不清 " + unfinished.retries() + " 次，放弃] 原问：" + unfinished.spokenSummary()
                            + " → 老人说：" + text);
            return VoiceCommandResult.degraded(draft.giveUpMessage());
        }
        String question = draft.questionFor(unfinished.askedSlot(), unfinished.arguments());
        String usage = WriteActionPolicy.spokenUsage(unfinished.arguments());
        String spoken = usage.isBlank()
                ? "我没听清，您再说一遍：" + question
                : "我没听清，您再说一遍。已经记下的用法是" + usage + "——" + question;
        pendingActionStore.save(userId, new PendingActionStore.PendingAction(
                unfinished.toolName(), unfinished.arguments(), question, unfinished.originalUtterance(),
                PendingActionStore.State.NEED_SLOTS, unfinished.askedSlot(), unfinished.askedSlots(),
                unfinished.round(), unfinished.retries() + 1));
        log.info("没听清，半成品留着、把刚才那项再念一遍 - userId: {}, 问的是: {}, 原话: {}",
                userId, unfinished.askedSlot(), text);
        audit(userId, unfinished.originalUtterance(),
                "[听不清 " + (unfinished.retries() + 1) + "/" + MAX_RETRIES + "，重念] " + spoken);
        return VoiceCommandResult.needInfo(spoken, unfinished.toolName(),
                Map.of("slot", unfinished.askedSlot(), "question", question));
    }

    /**
     * 「这一顿您刚说过了，还差两顿呢」——<b>半成品留着、轮次不推进</b>，把刚才那一问换个说法再问一遍。
     * <p>
     * <b>与 {@link #repeatQuestion}（我没听清）的分工</b>：那个是"这句我一个字都没接到"，
     * 这个是"接到了、但他说的那一项刚才已经记下了"。两句话对老人意味着不同的下一步——
     * 混成一句他会以为系统没听见，于是把同一句再喊一遍（然后被当成又重复一次）。
     * <p>
     * <b>为什么也不占轮次</b>：他说的是刚说过的那一顿，不是新的一问；
     * 拿这个抵追问额度，五个问题里错三次就再也问不完剩下的了（同 {@link #repeatQuestion}）。
     * 但也不能无限重念——连着重念 {@link #MAX_RETRIES} 次仍没进展，就按"问不出来"体面收场，
     * 否则他会一直卡在这一句上，而这一句本来该由他补一句"还有晚上"就能过。
     *
     * @param filled 并进他这一句之后的结果（他可能顺带把别的项也补上了，要一起存下来）
     */
    private VoiceCommandResult repeatAnswer(Long userId, PendingActionStore.PendingAction unfinished,
                                            SlotDraft draft, Map<String, Object> filled, String text,
                                            LocalDateTime now, ScreenContext context) {
        if (unfinished.retries() >= MAX_RETRIES) {
            log.info("连着 {} 次说的是已记下的那一项，不再重问 - userId: {}, 问的是: {}, 原话: {}",
                    unfinished.retries(), userId, unfinished.askedSlot(), text);
            audit(userId, unfinished.originalUtterance(),
                    "[说了已记下的一项 " + unfinished.retries() + " 次，放弃] 原问："
                            + unfinished.spokenSummary() + " → 老人说：" + text);
            return VoiceCommandResult.degraded(draft.giveUpMessage());
        }
        if (draft.missing(filled).isEmpty()) {
            // 他这句话其实把缺口补上了（比如一口气把剩下的几顿都报了，只是顺带又说了一遍旧的），
            // 那就照常往下走，不必多念一句"您刚说过了"
            return dispatch(userId, unfinished.toolName(), filled,
                    unfinished.originalUtterance(), "rule", true, now, context);
        }
        String question = draft.repeatAnswerQuestion(unfinished.askedSlot(), filled, text);
        pendingActionStore.save(userId, new PendingActionStore.PendingAction(
                unfinished.toolName(), filled, question, unfinished.originalUtterance(),
                PendingActionStore.State.NEED_SLOTS, unfinished.askedSlot(), unfinished.askedSlots(),
                unfinished.round(), unfinished.retries() + 1));
        audit(userId, unfinished.originalUtterance(),
                "[重复答 " + (unfinished.retries() + 1) + "/" + MAX_RETRIES + "，重问] " + question);
        return VoiceCommandResult.needInfo(question, unfinished.toolName(),
                Map.of("slot", unfinished.askedSlot(), "question", question));
    }

    /**
     * 老人对「您是让我……吗？」的答复。
     *
     * @param accepted true=同意执行；false=算了
     */
    public VoiceCommandResult confirm(Long userId, boolean accepted) {
        VoiceCommandResult result = confirmInternal(userId, accepted);
        rememberSpokenReply(userId, result);
        return result;
    }

    private VoiceCommandResult confirmInternal(Long userId, boolean accepted) {
        if (userId == null) {
            return VoiceCommandResult.degraded("请先登录，再让我帮您办事");
        }

        Optional<PendingActionStore.PendingAction> pending = pendingActionStore.take(userId);
        if (pending.isEmpty()) {
            // 过期或本来就没有：如实说明并引导重说，绝不静默当成成功
            return VoiceCommandResult.degraded("我这儿没有等您确认的事了，您重新说一遍要做什么就行");
        }

        PendingActionStore.PendingAction action = pending.get();

        if (!accepted) {
            audit(userId, action.originalUtterance(),
                    "[老人取消] " + action.toolName() + " → " + action.spokenSummary());
            return VoiceCommandResult.rejected("好的，那我不做了");
        }

        // 兜底闸门：万一半成品被走到这里（前端理论上不会给这种动作渲染「好」按钮），
        // 也绝不能带着缺字段的参数去写库——缺药名/用量就是替老人编数据。
        if (action.needsSlots()) {
            log.warn("半成品被当成待确认执行，已拦下 - userId: {}, tool: {}", userId, action.toolName());
            return VoiceCommandResult.degraded("这药我还没问全，您把名字和怎么吃再跟我说一遍好吗");
        }

        String toolResult = toolService.execute(userId, action.toolName(), toJson(action.arguments()));
        audit(userId, action.originalUtterance(),
                "[已确认并执行] " + action.toolName() + " → " + toolResult);
        VoiceCommandResult result = resultAfterTool(action.toolName(), toolResult, "confirmed");
        // 一句话说了好几味药：这一味办完，自动接下一味（少爷 2026-09-26，任务 98）。
        // <b>只在这一处接</b>：老人点过头、工具也真跑完了，才轮到下一味 ——
        // 在别处接（比如刚问完最后一问）会把一位还没落库的答案当成办成了。
        return askNextDrug(userId, action, result).orElse(result);
    }

    /**
     * 「这盒药在用药日历里本来就有安排」→ 把「要不要改」那一问需要的东西写进参数
     * （少爷 2026-09-26）。
     * <p>
     * <b>为什么要抽成方法</b>：它现在有<b>两处</b>调用 —— 老人刚开口时（对清单里的第一味）、
     * 以及逐味推进到下一味时。两处判据必须一模一样：少一处，那一味就会闷头重排一遍、
     * 把老人自己定过的吃法覆盖掉，而他不会知道、也没人会告诉他（乙方案的那条底线）。
     * <p>
     * 只读：这一趟只是把"日历里有没有安排"和"药箱里那盒记着的现值"端下来，
     * 真正的写库仍在老人点头（确认）之后。
     */
    private Map<String, Object> withCourseEntry(Long userId, Map<String, Object> args, String utterance) {
        Object nameArg = args == null ? null : args.get("drugName");
        String spokenDrug = nameArg == null ? "" : String.valueOf(nameArg);
        Optional<Map<String, Object>> entry = toolService.drugCourseEntry(userId, spokenDrug);
        if (entry.isEmpty() || !Boolean.TRUE.equals(entry.get().get("hasUpcomingPlan"))) {
            return args;
        }
        Map<String, Object> withEntry = new LinkedHashMap<>(args == null ? Map.of() : args);
        withEntry.put(DrugCourseDraft.EXISTING_KEY, true);
        withEntry.put(DrugCourseDraft.HAS_CUR_KEY, true);
        withEntry.put(DrugCourseDraft.DRUG_DISPLAY_KEY, entry.get().get("displayName"));
        withEntry.put(DrugCourseDraft.CUR_START_KEY, entry.get().get("startDate"));
        withEntry.put(DrugCourseDraft.CUR_END_KEY, entry.get().get("endDate"));
        withEntry.put(DrugCourseDraft.CUR_FREQ_KEY, entry.get().get("frequency"));
        withEntry.put(DrugCourseDraft.CUR_DOSAGE_KEY, entry.get().get("dosage"));
        withEntry.put(DrugCourseDraft.CUR_SLOTS_KEY, entry.get().get("timeSlots"));
        log.info("疗程入口：日历里已有安排，先问要不要改 - userId: {}, 药: {}", userId, spokenDrug);
        audit(userId, utterance, "[日历里已有安排，先问要不要改] " + spokenDrug);
        return withEntry;
    }

    /**
     * 一句话说了好几味药时：这一味办完了，把队首收掉、<b>直接问下一味</b>。
     * <p>
     * <b>为什么循环的接缝只能在这一处</b>：写库要老人对<b>每一味</b>点头，而工具一次只办一味
     * （它认的主语是"哪一盒药"）。所以「逐味」只能落成
     * 「办完一味 → 换下一位 → 再问三问 → 再点头」这个循环，而它唯一的接缝就是
     * "老人点头、工具执行完"的那一刻 —— 这里。
     * <p>
     * <b>为什么把两句话拼成一条播报</b>：前半句是工具自己的收尾话术（「已经给『阿司匹林』排好了……」），
     * 后半句是下一味的第一问。分开播会让老人以为系统把话头丢了，
     * 而他正站在门外等"接下来问什么"。
     *
     * @return 还有下一味 → 新的一问（类型是 needInfo，前端照常等他答）；没有 → 空（照常播报这一味的结果）
     */
    private Optional<VoiceCommandResult> askNextDrug(Long userId, PendingActionStore.PendingAction action,
                                                     VoiceCommandResult doneResult) {
        if (!DrugCourseDraft.TOOL.equals(action.toolName())
                || !DrugCourseDraft.hasBatchQueue(action.arguments())) {
            return Optional.empty();
        }
        SlotDraft draft = slotDrafts.forTool(DrugCourseDraft.TOOL);
        if (draft == null) {
            // 理论上到不了：能存成半成品的工具一定登记过草稿。
            // 真到了就照常播报这一味的结果，绝不硬造一句问话
            return Optional.empty();
        }
        // 换味：队首往后挪一味，上一味的三问槽位一并清掉（见 DrugCourseDraft#advanceToNextDrug）
        Map<String, Object> next = DrugCourseDraft.advanceToNextDrug(action.arguments());
        // 新那一味也要先看一眼日历里有没有它的安排 —— 不能因为前几味的点头就替它把旧安排覆盖掉
        next = withCourseEntry(userId, next, action.originalUtterance());
        String slot = draft.nextSlot(next, List.of());
        if (slot == null) {
            return Optional.empty();
        }
        String question = draft.questionFor(slot, next);
        pendingActionStore.save(userId, new PendingActionStore.PendingAction(
                DrugCourseDraft.TOOL, next, question, action.originalUtterance(),
                PendingActionStore.State.NEED_SLOTS, slot, List.of(slot), 1, 0));
        String head = doneResult == null || doneResult.getReply().isBlank() ? "" : doneResult.getReply();
        log.info("疗程队列：这一味办完，接着问下一味 - userId: {}, 问的是: {}", userId, slot);
        audit(userId, action.originalUtterance(), "[多味药：接着问下一味 " + slot + "] " + question);
        return Optional.of(VoiceCommandResult.needInfo(head + "接下来，" + question,
                DrugCourseDraft.TOOL, Map.of("slot", slot, "question", question)));
    }

    /**
     * 把刚播报的那一句记下来，供「再说一遍」原样重播（#1）。
     *
     * <p><b>重播的结果本身不再记</b>：存着的那条本来就带着原类型（confirm / needInfo），
     * 重播一次就把它改写成 {@code replay} 的话，老人第二次说「再说一遍」时
     * 那两个「好 / 不用了」按钮就没了——他听完想点头，屏幕上却找不到按钮。
     * 不覆盖，连说三次的效果完全一致。
     */
    private void rememberSpokenReply(Long userId, VoiceCommandResult result) {
        if (result == null || VoiceCommandResult.TYPE_REPLAY.equals(result.getType())) {
            return;
        }
        Object slot = result.getData().get("slot");
        lastSpokenReplyStore.save(userId, result.getType(), result.getReply(),
                result.getToolName(), slot == null ? null : String.valueOf(slot));
    }

    /**
     * 「再说一遍」：把上一条播报原样念一次，**不调模型、不查库、不动任何状态**。
     *
     * <p><b>类型要照原样还原</b>，不能一律当成"办好了"来播：
     * 上一条若是追问或确认问句，重播后屏幕上必须继续等他答一句 / 继续摆着「好 / 不用了」；
     * 若统一按 executed 报，前端会把它当"事办完了"收掉面板，老人听完想点头却发现按钮没了。
     * 其余类型（办好了、带路、答问题）用 {@code replay} 即可——它不刷清单，
     * 也不会像 knowledge 那样把同一个问题再问一遍问答系统。
     */
    private VoiceCommandResult replayLastSpoken(Long userId) {
        Optional<LastSpokenReplyStore.LastSpokenReply> last = lastSpokenReplyStore.get(userId);
        if (last.isEmpty() || last.get().reply().isBlank()) {
            log.info("「再说一遍」但没有可重播的内容 - userId: {}", userId);
            return VoiceCommandResult.degraded("我这边还没跟您说过什么，您直接说要办什么事就行");
        }
        LastSpokenReplyStore.LastSpokenReply spoken = last.get();
        log.info("重播上一条播报 - userId: {}, 原类型: {}, 工具: {}",
                userId, spoken.type(), spoken.toolName());
        return switch (spoken.type()) {
            case VoiceCommandResult.TYPE_CONFIRM -> VoiceCommandResult.needConfirm(
                    spoken.reply(), spoken.toolName(), Map.of("summary", spoken.reply()));
            case VoiceCommandResult.TYPE_NEED_INFO -> VoiceCommandResult.needInfo(
                    spoken.reply(), spoken.toolName(),
                    spoken.slot() == null
                            ? Map.of("question", spoken.reply())
                            : Map.of("slot", spoken.slot(), "question", spoken.reply()));
            default -> VoiceCommandResult.replay(spoken.reply());
        };
    }

    /**
     * 工具跑完之后，把它的结果翻成给前端的结论。
     * <p>
     * 只为 {@link AppModule#TOOL_NAME} 单开这一条：它「办了事」的含义和别的工具不同——
     * 别的工具是<b>数据变了</b>，它是<b>页面变了</b>。前端要据此切页、而不是去刷那四份清单，
     * 所以不能混进 {@code executed}。
     * <p>
     * 读不到 tab 时<b>退回 executed</b>，而不是硬发一个空导航：那样老人至少还能听到
     * 工具返回的那句「我没找到这个功能」，而不是屏幕莫名其妙没动静、他以为系统死了。
     * <p>
     * 确认路与非确认路（规则层/模型层）共用这里，两处的结论才不会走岔——
     * 老人答「好」之后听到的、和工具直接执行时听到的，必须是同一个结果类型。
     */
    private VoiceCommandResult resultAfterTool(String toolName, String toolResult, String source) {
        if (AppModule.TOOL_NAME.equals(toolName)) {
            Map<String, Object> nav = extractData(toolResult);
            Object tab = nav.get("tab");
            Optional<AppModule> module = AppModule.byId(tab == null ? null : String.valueOf(tab));
            if (module.isPresent()) {
                AppModule target = module.get();
                // ⚠️ spot 必须跟着一起下发：它是「进去之后该按哪儿」的唯一真源（AppModule 里定的）。
                //    从前这一层只转发 tab/label，spot 丢在这儿 ⇒ 前端只好自己另存一张
                //    「页面 → 元素」的表，两处真源，加页面时漏改一处就"跳过去了但不指路"，
                //    而且不报错（2026-09-26 查出）。
                Object spot = nav.get("spot");
                return VoiceCommandResult.navigate(AppModule.replyFor(target),
                        target.id(), target.label(),
                        spot == null ? "" : String.valueOf(spot), source);
            }
        }
        // 「替他按每日一课那两个按钮」：只回一个动作，课文不在回话里（篇幅与两处声音不一致的问题都躲开了）。
        // 动作认不出来时不在这里兜底 —— 交给下面那道 toolSucceeded：工具返回的是 success=false，
        // 老人听到的是「我没听清您要我念还是换一篇」，而不是屏幕毫无动静。
        if (DailyLessonAction.TOOL_NAME.equals(toolName)) {
            Map<String, Object> act = extractData(toolResult);
            Object actionId = act.get("action");
            Optional<DailyLessonAction> action =
                    DailyLessonAction.byId(actionId == null ? null : String.valueOf(actionId));
            if (action.isPresent()) {
                return VoiceCommandResult.uiAction(action.get().reply(), action.get().id(), source);
            }
        }
        // 工具自己说了「没办成」（success=false）时绝不能报 executed：
        // 前端会照 executed 去刷那四份清单、还会给 add_medicine_box 挂冲突检测，
        // 而老人那一头听到的是「请老人说清是哪一种」——他会以为药已经加进去了，实际一行没写。
        // 报成功跟报错是两回事，宁可说「没办成」，也不能谎报（#41）。
        if (!toolSucceeded(toolResult)) {
            return VoiceCommandResult.degraded(replyFromToolMessage(toolResult));
        }
        return VoiceCommandResult.executed(replyFromToolMessage(toolResult), toolName, source,
                extractData(toolResult));
    }

    /**
     * 工具结果里的 {@code success} 标志。
     * <p>
     * 拿不到这个标志时<b>按成功处理</b>（沿用老行为）：这里只负责把"明确说了失败"的挑出来，
     * 不能因为解析不出一个字段就把正常办成的事说成没办成——那是另一种谎报，方向相反而已。
     */
    private boolean toolSucceeded(String toolResultJson) {
        if (toolResultJson == null || toolResultJson.isBlank()) {
            return true;
        }
        try {
            JsonNode node = objectMapper.readTree(toolResultJson).path("success");
            return node.isMissingNode() || node.isNull() || node.asBoolean(true);
        } catch (Exception e) {
            log.debug("工具结果 success 解析失败: {}", e.getMessage());
            return true;
        }
    }

    /**
     * 「药品库里有好几样名字相近的药」——念给老人的那一句（#41）。
     * <p>
     * 与工具原来那句「请老人说清是哪一种」的区别：<b>那句是写给模型看的</b>（第三人称、
     * 不念名字），老人听见等于没听见——他不知道有哪几种可选。这里把候选<b>念出来</b>，
     * 他只要挑一个就行（他不认字，念名字是他唯一能接住的形式）。
     * <p>
     * 候选多于三个时只念前三个：一口气报一串名字，他记不住，也答不上来。
     */
    private String askWhichDrug(Map<String, Object> candidates) {
        java.util.List<String> names = new java.util.ArrayList<>();
        Object raw = candidates == null ? null : candidates.get("candidates");
        if (raw instanceof java.util.List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Object name = map.get("drugName");
                    if (name != null && !String.valueOf(name).isBlank()) {
                        names.add(String.valueOf(name));
                    }
                }
            }
        }
        if (names.isEmpty()) {
            return "药品库里有好几样名字相近的药，您照着药盒再念一遍好吗";
        }
        if (names.size() == 1) {
            return "您说的是「" + names.get(0) + "」吗？";
        }
        java.util.List<String> shown = names.size() > 3 ? names.subList(0, 3) : names;
        return "药品库里有好几样名字相近的药，您说的是「"
                + String.join("」，还是「", shown) + "」？";
    }

    // ── 内部分发 ────────────────────────────────────────────────────────────

    /**
     * 这次工具调用要不要先问老人一遍。
     * <p>
     * <b>2026-09-25 起只剩一个判据</b>：{@link WriteActionPolicy#requiresConfirmation}
     * （那批"一定要确认"的工具）。这里原来还有一条<b>随数据而变</b>的第二道 ——
     * 药名像是听岔了（{@code drugNameResolver.resolve} 有候选）也要拦，
     * 理由是"带药名的写操作有可能在编排器内部直接执行完、回不到 {@link #dispatch}"。
     * <p>
     * <b>它随 {@code mark_dose_missed} 一起失效了，所以删掉</b>：那个工具是唯一
     * <b>不在</b> ALWAYS_CONFIRM 里、只靠这一道拦的带药名写操作。它删除之后，
     * 带药名的写操作（销账 / 建提醒 / 加药箱 / 改药箱）<b>全在</b> ALWAYS_CONFIRM 里，
     * 第一道就短路了 ⇒ 这一道永远不可达（改了也是死代码，而"死代码"正是下一个人
     * 敢把它改错的原因）。
     * <p>
     * <b>"药名听岔了就反问"这件事并没有丢</b>：上面那批工具必定被拦、必定交回
     * {@link #dispatch}，由 dispatch 里的 {@code drugNameResolver.resolve} 换成纠错反问
     * （见那里的注释）—— 也就是说它一直是那条路上真正生效的那一份。
     */
    private boolean shouldConfirm(String toolName, Map<String, Object> arguments) {
        return WriteActionPolicy.requiresConfirmation(toolName, arguments);
    }

    /**
     * 屏幕上没有到点窗、老人却说了一句「我吃了」时，回他的那句话（少爷 2026-09-24 口径）。
     * <p>
     * <b>为什么不回「今天没有找到还没服用的用药计划」</b>：那句是他从前听到的，
     * 而它的意思是"系统去别处找过一圈、没找着"—— 恰恰是这轮要废掉的那个动作。
     * 现在他这句话不在任何上下文里，就该按<b>答非所问</b>处理：
     * 系统不明白他在说什么，请他再说一次。少爷原话就是这一句。
     */
    private static final String NO_CONTEXT_ON_SCREEN = "抱歉，我不知道您是什么意思";

    /**
     * 屏幕上那一行已经<b>过了这顿</b>（"已通知家属"那一档）时，回他的那句话。
     * <p>
     * 不能销账：服药时间是医嘱的一部分（降压药跟昼夜节律走、抑酸药要求空腹），
     * 系统替他把"晚了几小时"记成"按时吃了"，家属看到的服药率就是假的。
     * 但也不能装没听见 —— 所以这句话要说清两件事：现在是什么状况、接下来谁会来找他。
     * <p>
     * <b>取值直接引 {@link DoseTimeline#PAST_DOSE_WINDOW_REPLY}（少爷 2026-09-24 定稿）</b>：
     * 老人端「我完成了」按钮（{@code ElderReminderController}）与用药日历那一行
     * （{@code PlanServiceImpl}）说的是同一句话。在这里再抄一遍，迟早会各说一套。
     */
    private static final String PAST_DOSE_REPLY = DoseTimeline.PAST_DOSE_WINDOW_REPLY;

    /**
     * 老人报了药名时，在屏幕候选里再缩小一道。
     * <p>
     * <b>为什么要缩</b>：窗里摆着两条时，他若已经说了「阿司匹林」，再问一句「哪一条」就是白问。
     * <p>
     * <b>缩不小就原样交回去，不当"答非所问"</b>：他说的名字对不上任何一个候选
     * （把「阿司匹林」说成了「降压药」），最可能是嘴上说岔了 —— 而后面那道确认句会把
     * 系统准备记的哪一条念出来，他有的是机会否掉。此时若整件扔下、回一句"我不知道您是什么意思"，
     * 他连核对的机会都没有，只会觉得这东西坏了。
     * <p>
     * 真正该整件放下的两种情形（屏幕上没有窗、窗里的行都过了这顿）在调用处就拦掉了。
     */
    private static List<Map<String, Object>> pickDoseRows(List<Map<String, Object>> rows,
                                                          Map<String, Object> arguments) {
        Object raw = arguments == null ? null : arguments.get("drugName");
        if (raw == null) {
            return rows;
        }
        String spoken = DrugNameSuggester.spokenDrugName(String.valueOf(raw));
        if (spoken == null || spoken.isBlank()) {
            return rows;
        }
        List<Map<String, Object>> picked = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object name = row.get("drugName");
            if (name == null) {
                // 提醒行可能没记药名（「提醒我吃降压药」建的时候名字没抽出来）：
                // 退一步看它的正文，能对上也算 —— 否则老人明明说了名字，这一条却挑不出来
                String label = String.valueOf(row.getOrDefault("label", ""));
                if (label.contains(spoken)) {
                    picked.add(row);
                }
                continue;
            }
            String rowName = String.valueOf(name);
            if (rowName.contains(spoken) || spoken.contains(rowName)) {
                picked.add(row);
            }
        }
        return picked.isEmpty() ? rows : picked;
    }

    /**
     * 按「是否需要确认」决定是执行还是先问一遍。
     */
    private VoiceCommandResult dispatch(Long userId, String toolName, Map<String, Object> arguments,
                                        String utterance, String source, boolean mustConfirm,
                                        LocalDateTime now, ScreenContext context) {
        return dispatch(userId, toolName, arguments, utterance, source, mustConfirm, now, context, true);
    }

    /**
     * @param allowAsk 这一趟还许不许追问。{@code false} 只出现在一种情形：
     *                 已经问满 {@link SlotDraft#maxRounds()} 轮、剩下的又都是「不问也行」的字段，
     *                 此时若照常追问就会一直问下去，所以在那里带着空字段直接往下办。
     */
    private VoiceCommandResult dispatch(Long userId, String toolName, Map<String, Object> arguments,
                                        String utterance, String source, boolean mustConfirm,
                                        LocalDateTime now, ScreenContext context, boolean allowAsk) {
        // 老人对着详情页说「把这个加入药箱」「这个吃完了」「这盒过期了我扔了」，
        // 或者对着到点窗说「第一个我扔了」「药3以后不吃了」：话里没有药名，屏幕上有。
        // 只在他一个字都没提名字时才补——他只要报了名字，就以他嘴里那个为准，
        // 屏幕上的那一盒未必是他心里想的那个。补完不直接写库，照常走下面的追问与二次确认：
        // 名字会念给他核对，万一他指的是别的药，还来得及说不是。
        // 四个工具共用这一段：它们都是「先认出是哪一盒，再谈办什么事」。
        Map<String, Object> args = arguments;
        Object spoken = arguments == null ? null : arguments.get("drugName");
        String spokenName = spoken == null ? "" : String.valueOf(spoken).trim();
        // 「改药箱」也在这四件里（#2）：他对着某一盒说「这个改成一天两次」，
        // 话里同样一个字药名都没有，而屏幕上那一盒就是他心里想的那盒。
        // 少这一条的表现是——他指着屏幕上的药说话，系统还回头问「您要改哪一盒药」
        if ((MedicineBoxDraft.isCreateTool(toolName) || MedicineBoxDraft.needsBoxIdentity(toolName)
                || MedicineBoxDraft.isUpdateTool(toolName))
                && spokenName.isEmpty()) {
            // ① 先从**这句话本身**反查（#38）：他报了名字，只是规则层没抽出来——
            //    「帮我把999感冒灵加入药箱」里的名字没有剂型后缀，`DRUG_NAME_HINT` 认不出，
            //    于是 args 里 drugName 是空的，系统回头问「这药叫什么名字？」，而他刚说完。
            //    这里拿药品库（封闭词表）反查整句，比正则切名字可靠。
            //    这一步**不需要屏幕、也不等屏幕**：他说出来的那几个字才是他心里想的那个。
            Optional<String> found = drugNameResolver.mentionedIn(userId, toolName, utterance);
            String how = "按这句话里提到的药";
            // ② 话里确实一个字都没提到库里任何一件药，才退到「拿屏幕上的那一盒补」
            if (found.isEmpty() && context != null) {
                found = context.drugNameFor(utterance);
                how = "按屏幕上的药";
            }
            if (found.isPresent()) {
                args = new java.util.LinkedHashMap<>(arguments);
                args.put("drugName", found.get());
                log.info("{}补齐药名 - userId: {}, 工具: {}, 药名: {}",
                        how, userId, toolName, found.get());
                audit(userId, utterance, "[" + how + "补齐药名] " + found.get());
            }
        }

        // 「药品库里有好几件名字相近的药」这件事要在**确认之前、追问之前**就问清（#41，2026-09-21）。
        // 原来这道闸在工具内部：老人先被问「您是让我把 X 记到药箱里吗」，点了「好」之后
        // 才被告知「药品库里有好几种名字相近的药，请老人说清是哪一种」——
        // 同一个问题问两遍，他会以为上一句自己没说清；而那次点头之后工具一行都没写，
        // 结论却是 executed（前端照「数据真的变了」去刷清单），他以为药已经加进去了。
        // <b>必须排在追问之前</b>：追问清单有四项（用量/频率/总量/有效期），
        // 若先问完这四项再告诉他「您说的是哪一种」，前面四句等于白答。
        // 先定下是哪一件药、再谈它怎么吃，这也是老人自己的顺序。
        if (MedicineBoxDraft.isCreateTool(toolName)) {
            Object nameArg = args == null ? null : args.get("drugName");
            String spokenDrug = nameArg == null ? "" : String.valueOf(nameArg);
            Optional<Map<String, Object>> candidates = toolService.ambiguousDrugCandidates(spokenDrug);
            if (candidates.isPresent()) {
                log.info("药名认不准，先问清是哪一种 - userId: {}, 药名: {}", userId, spokenDrug);
                audit(userId, utterance, "[待老人说清是哪一种药] " + toolName);
                return VoiceCommandResult.needInfo(askWhichDrug(candidates.get()), toolName, candidates.get());
            }
        }

        // 「我吃了」要销的是<b>屏幕上正在问他的那一条</b>（2026-09-24 少爷定口径）。
        // <p>
        // 从前的候选是"这个药今天还剩哪几顿"—— 那是问数据库，不是问屏幕：老人明明在回应
        // 屏幕上那一条提醒，系统却可能挑到另一顿去销（同一种药一天两顿就是两行），
        // 而销错的那顿从此在他眼里"已经吃了"，比漏记一顿更难发现。
        // <p>
        // 四种情形，前三种当场定案，第四种交给 TookMedicineSlotDraft 当面问：
        //   ① 屏幕上没有到点窗 → 这句不是在回应任何提醒，一个字都不动；
        //   ② 窗里的行都已过了这顿 → 那是补服，归家属那条路，老人端不销；
        //   ③ 只剩一条能销 → 直接锁定它，照常走二次确认（少爷：单条也要先念一句确认）；
        //   ④ 两条以上 → 问「您说的是哪一条？还是说全都吃了？」
        if (TookMedicineSlotDraft.TOOL.equals(toolName)) {
            // 已经钉住是屏幕上哪一条了 —— 这种情形只出现在「老人补答完『第一个吃了』」的第二回合：
            // 他指的是哪一条已经写进 planIds / reminderIds，屏幕的使命到此结束，
            // 不必再要求它还摆着（首句「我吃了」时这两个键是空的，走下面那条要看屏幕的路）
            boolean alreadyPicked =
                    !TookMedicineSlotDraft.idsOf(args, TookMedicineSlotDraft.PLAN_IDS).isEmpty()
                            || !TookMedicineSlotDraft.idsOf(args, TookMedicineSlotDraft.REMINDER_IDS).isEmpty();
            if (!alreadyPicked) {
                if (context == null || !context.hasItems()) {
                    log.info("销账：屏幕上没有到点窗，按答非所问处理 - userId: {}, 原话: {}",
                            userId, utterance);
                    audit(userId, utterance, "[销账：无屏幕上下文，一个字段都不动]");
                    return VoiceCommandResult.rejected(NO_CONTEXT_ON_SCREEN);
                }
                List<Map<String, Object>> onScreen = toolService.recordableDoseRows(userId, context, now);
                if (onScreen.isEmpty()) {
                    log.info("销账：窗里这几行都已过了这顿，不销 - userId: {}, 原话: {}", userId, utterance);
                    audit(userId, utterance, "[销账：过了这顿，交给家属]");
                    return VoiceCommandResult.rejected(PAST_DOSE_REPLY);
                }
                List<Map<String, Object>> picked = pickDoseRows(onScreen, args);
                args = new java.util.LinkedHashMap<>(args == null ? Map.of() : args);
                if (picked.size() == 1) {
                    TookMedicineSlotDraft.putIds(args, picked);
                    log.info("销账：锁定屏幕上这一条 - userId: {}, 原话: {}", userId, utterance);
                    audit(userId, utterance, "[销账：锁定屏幕上这一条] " + picked.get(0).get("label"));
                    // 单条也要先念一句确认（少爷口径），所以这里直接转确认、不再往下走
                    return askForConfirmation(userId, toolName, args, utterance, now, "");
                }
                args.put(TookMedicineSlotDraft.DOSE_ROWS, picked);
                log.info("销账：屏幕上有多条可销，先问是哪一条 - userId: {}, 候选 {} 条",
                        userId, picked.size());
                audit(userId, utterance, "[待老人说清是哪一条] 候选 " + picked.size() + " 条");
                // 不 return：候选挂进参数后继续往下走，下面那一关会让 TookMedicineSlotDraft
                // 去问「哪一条还是全部」，于是它天然复用那套追问流程（存半成品 → 接住补答 → 转确认）
            }
        }

        // 「安排哪天」也要从<b>他这一句</b>里接住（#4，2026-09-22 少爷实测）。
        // <p>
        // 实测原话：「帮我安排明天的用药提醒」→ 追问句与确认句念的都是「<b>今天</b>的吃药提醒」，
        // 最后排出来的还是今天。根因不在工具：那三个字在他嘴里，而整条链路没有一处读它 ——
        // 模型的 schema 里 {@code planDate} 只是个可选字符串，它没填；草稿的 {@code merge}
        // 又只在<span>接补答</span>时才跑，首句根本轮不到它。
        // <p>
        // 所以在这里认一次：<b>命中就写进参数，没提就什么都不写</b>（默认今天）。
        // 他明说了办不了的那些（后天/每天/一周）**在这里就当面回绝**：
        // 不能等问完「照药盒还是您自己说」再告诉他办不了 —— 那一问本身就在替他把事往下办，
        // 他答完才被拒，等于白白多聊一轮，而且他会以为已经在排了。
        if (MedicationPlanDraft.TOOL.equals(toolName)) {
            String day = MedicationPlanDraft.planDateChoice(utterance);
            if (MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE.equals(day)) {
                log.info("排药计划：他说的那天办不了 - userId: {}, 原话: {}", userId, utterance);
                audit(userId, utterance, "[办不了：他说的不是今天/明天] " + toolName);
                return VoiceCommandResult.needInfo(MedicationPlanDraft.outOfRangeMessage(), toolName,
                        Map.of("slot", MedicationPlanDraft.SLOT_PLAN_DATE));
            }
            if (!day.isEmpty()) {
                args = new java.util.LinkedHashMap<>(args == null ? Map.of() : args);
                args.put(MedicationPlanDraft.SLOT_PLAN_DATE, day);
                log.info("排药计划认到「哪一天」- userId: {}, 原话: {}, 认作: {}", userId, utterance, day);
            }
        }

        // 「他说了先备着、暂时不吃」也要从<b>他这一句</b>里接住（#50，2026-09-24 少爷拍板）。
        // <p>
        // 为什么不能交给模型：模型的 schema 里没有这一栏，它照常规听见「一天两次」就当成
        // "他现在要吃"——于是这盒药被排进日历，第二天早上的提醒响了，而他刚说完不吃。
        // 与上面那个「哪一天」同一条理由：<b>话在他嘴里，就得有人读它。</b>
        // 只在这句话真的带着那个意思时写进参数；工具侧读到就只记进药箱、不排提醒。
        if (MedicineBoxDraft.isCreateTool(toolName) && DrugCourseDraft.declined(utterance)) {
            args = new java.util.LinkedHashMap<>(args == null ? Map.of() : args);
            args.put(DrugCourseDraft.DECLINE_KEY, true);
            log.info("加药：他话里说了先备着，不排提醒 - userId: {}, 原话: {}", userId, utterance);
            audit(userId, utterance, "[先备着，只入药箱不排提醒] " + toolName);
        }

        // 「这盒药在用药日历里本来就有安排」→ 先问一句「要我帮您修改吗」（少爷 2026-09-26）。
        // <p>
        // <b>为什么必须在这一处认</b>：日历上同一味药只有一份日程（乙方案）。分不清"新建"与
        // "改已有的"，就会闷头再排一遍、把老人自己定过的吃法覆盖掉，而他不会知道、也没人会告诉他。
        // 与上面「哪一天」「先备着」同一个位置、同一条理由：<b>话在他嘴里、事实在库里，都得先看一眼。</b>
        // <p>
        // 只读：这一趟只是把"日历里有没有安排"和"药箱里那盒记着的现值"端下来，
        // 真正的写库仍在老人点头（确认）之后。
        if (DrugCourseDraft.TOOL.equals(toolName)) {
            // ① 一句话说了好几味药 → 先建立队列、先整段问一句「这几样都要加吗」
            //    （少爷 2026-09-26，任务 98）。认药只有这一处判据（mentionedAll），
            //    本方法不自己拆句子：拆句子的活儿只该有一份实现。
            List<String> mentioned = drugNameResolver.mentionedAll(userId, utterance);
            // ⚠️ `!isBatch(args)` 这一半不能少：补答补齐之后会带着<b>最早那句话</b>
            // （unfinished.originalUtterance）再走一遍本方法，而那句里也报着全部几味。
            // 不拦的话，队列会被整份重写回第一次的样子 —— 表现是"第二味问到一半，
            // 系统又回头去问第一味"，而且每一轮都往回退一格。
            if (mentioned.size() >= 2 && !DrugCourseDraft.isBatch(args)) {
                Map<String, Object> batched = new LinkedHashMap<>(args == null ? Map.of() : args);
                batched.put(DrugCourseDraft.DRUG_LIST_KEY, new ArrayList<>(mentioned));
                batched.put(DrugCourseDraft.QUEUE_KEY, new ArrayList<>(mentioned));
                // 第一味上台。清单里的名字都是<b>药箱显示名</b>——正是工具认"是哪一盒"的那个名字
                batched.put("drugName", mentioned.get(0));
                args = batched;
                log.info("疗程入口：一句话认到 {} 味药，先问要不要都加 - userId: {}, 药: {}",
                        mentioned.size(), userId, mentioned);
                audit(userId, utterance, "[一句话说了好几味药，先问都要加吗] " + mentioned);
            }
            // ② 现值 / 已有安排预检 —— 只对"当前这一味"做。
            //    逐味推进到下一味时由 {@link #askNextDrug} 对新那味再做一次，两处共用同一个方法
            args = withCourseEntry(userId, args, utterance);
        }

        // 字段不齐就先追问，连确认都还谈不上。
        // 为什么必须排在最前面：确认话术里会念「一次一片，一天两次」「就先记 7 天」——
        // 这些字段还空着的时候去念，念出来的就是半句话，老人点头点了个空气。
        SlotDraft draft = slotDrafts.forTool(toolName);
        if (draft != null && allowAsk) {
            // 这一趟还没问过任何一项，所以「缺、且没问过」的第一个就等于「缺的第一个」
            String firstSlot = draft.nextSlot(args, List.of());
            if (firstSlot != null) {
                log.info("写操作字段不齐，转追问 - userId: {}, 工具: {}, 缺: {}",
                        userId, toolName, draft.missing(args));
                return askForSlot(userId, toolName, draft, args, firstSlot, List.of(firstSlot),
                        utterance, 1, now);
            }
        }

        // 药名纠错先于一切：老人说的药名如果和已知药品「像但不完全像」，
        // 就把候选摆出来让他点头，绝不替他改名（见 VoiceDrugNameResolver）。
        // 放在这里而不是工具里，是因为工具执行时确认已经过完，那时再反问就没法回头了。
        Optional<VoiceDrugNameResolver.Correction> correction =
                drugNameResolver.resolve(userId, toolName, args);
        if (correction.isPresent()) {
            VoiceDrugNameResolver.Correction fix = correction.get();
            log.info("药名疑似听岔，转为纠错反问 - userId: {}, 工具: {}, 听到: {}, 建议: {}",
                    userId, toolName, fix.heard(), fix.candidate());
            return askForConfirmation(userId, toolName, fix.correctedArguments(),
                    utterance, now, fix.question());
        }

        if (mustConfirm) {
            return askForConfirmation(userId, toolName, args, utterance, now, "");
        }

        String toolResult = toolService.execute(userId, toolName, toJson(args));
        audit(userId, utterance, "[已执行] " + toolName + " → " + toolResult);
        return resultAfterTool(toolName, toolResult, source);
    }

    private VoiceCommandResult askForConfirmation(Long userId, String toolName, Map<String, Object> arguments,
                                                 String utterance, LocalDateTime now,
                                                 String drugNameQuestion) {
        // 少数工具的话术要念"算出来的数"（改药箱数量要念「原来剩 20，掉 3，还剩 17」），
        // 那得先知道库里现在是多少。这一步只读，真正写库仍在老人点头之后。
        Map<String, Object> enriched = toolService.enrichForConfirmation(userId, toolName, arguments);
        // "什么都没补上"（null 或空）就等于"这一步没有事实可加"，按原参数继续：
        // 话术少念一个数而已，不能因为补事实这一步把整件待确认的事弄丢
        if (enriched == null || enriched.isEmpty()) {
            enriched = arguments;
        }
        enriched = withoutSpokenNoise(enriched);
        String summary = WriteActionPolicy.describe(toolName, enriched, now, drugNameQuestion);
        // 存的是补过事实的那一份：确认时念的是哪一盒，老人点头之后改的就得还是那一盒
        pendingActionStore.save(userId, new PendingActionStore.PendingAction(
                toolName, enriched, summary, utterance,
                PendingActionStore.State.CONFIRM, null, List.of(), 0, 0));
        audit(userId, utterance, "[待确认] " + toolName + " → " + summary);
        return VoiceCommandResult.needConfirm(summary, toolName, Map.of("summary", summary));
    }

    /**
     * 念给他听之前，把药名上前后挂着的口语废字削掉：「阿司匹林<b>我</b>吃完了」→「阿司匹林」。
     * <p>
     * <b>为什么在这里再削一遍</b>：规则层抽名时已经削过，但模型是自己填参数的，不受那边管——
     * 它同样会把「阿司匹林我」当药名填进来。确认话术是老人<b>唯一</b>能听到药名的地方，
     * 念成「阿司匹林我」他会以为系统根本没听懂；而这里改的是存进待确认的那一份，
     * 所以点头之后执行的也是同一个干净名字，念的和改的不会分叉。
     * <p>
     * 削字的规则只有 {@link DrugNameSuggester#spokenDrugName} 那一份。
     * 没削出变化就原样返回（多数时候药名本来就干净，不必复制一份）。
     */
    private Map<String, Object> withoutSpokenNoise(Map<String, Object> arguments) {
        Object raw = arguments.get("drugName");
        if (!(raw instanceof String spoken)) {
            return arguments;
        }
        String cleaned = DrugNameSuggester.spokenDrugName(spoken);
        if (cleaned == null || cleaned.equals(spoken)) {
            return arguments;
        }
        Map<String, Object> copy = new LinkedHashMap<>(arguments);
        copy.put("drugName", cleaned);
        return copy;
    }

    /**
     * 把「老人说的这句」交给模型。他此刻在哪一页、屏幕上摆着哪几行，都作为<b>只读事实</b>附在话前面。
     * <p>
     * <b>为什么只读、而且不参与序号映射</b>：序号到行是一一对应的，那件事由
     * {@link ScreenContext#drugNameFor} 这条确定规则负责（见那里的说明）。
     * 附给模型是为了让它别把「第一个」当成一个药名去查药箱 —— 屏幕上摆着四行的时候，
     * 模型知道自己该问"第几个"，而不是照着「第一个」三个字乱匹配。
     */
    private List<Map<String, Object>> buildMessages(Long userId, String utterance,
                                                    ScreenContext context, LocalDateTime now) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(textMessage("system",
                SYSTEM_PROMPT + describeNow(now) + toolService.buildToolGuidance()
                        + AppModule.describeAll()));
        String screen = context == null ? "" : context.describeScreen();
        String facts = joinFacts(screen, doseWindowStateLine(userId, context, now));
        messages.add(textMessage("user", facts.isEmpty() ? utterance : facts + "\n老人说：" + utterance));
        return messages;
    }

    /**
     * 屏幕上那一顿药此刻该对他说哪一句 —— 作为<b>只读事实</b>附给模型（S4，2026-09-25）。
     * <p>
     * <b>为什么由这里算好再给模型、而不是让模型自己判</b>：老人说「我忘了吃」这句话本身
     * 不含任何时间信息，该说三句里的哪一句取决于<b>这一顿</b>几点 —— 模型手里没有 T，
     * 让它挑就是让它编。这里把算好的那一句直接摆在它眼前，它只负责原样念出来。
     * <p>
     * 屏幕上没有到点窗时返回空串：没有窗就没有"这一顿"，此时模型按提示词里那句最保守的
     * 「{@link DoseTimeline#NOT_YET_DOSE_REPLY}」回他。
     */
    private String doseWindowStateLine(Long userId, ScreenContext context, LocalDateTime now) {
        if (context == null || !context.hasItems()) {
            return "";
        }
        return toolService.doseWindowReply(userId, Map.of(), context, now)
                .map(sentence -> "（老人此刻屏幕上那一顿药，按时间线现在该对他说的是：「"
                        + sentence + "」。）")
                .orElse("");
    }

    /** 两段只读事实拼成一段，各自为空时不留空行 */
    private String joinFacts(String first, String second) {
        boolean hasFirst = first != null && !first.isEmpty();
        boolean hasSecond = second != null && !second.isEmpty();
        if (hasFirst && hasSecond) {
            return first + "\n" + second;
        }
        return hasFirst ? first : (hasSecond ? second : "");
    }

    /**
     * 把「现在是几月几日几点」喂给模型。
     * <p>
     * <b>不喂它就得自己编日期。</b>{@code create_reminder} 的 {@code absoluteTime} 要求
     * {@code yyyy-MM-dd HH:mm} 全格式，模型不知道今天几号时**稳定填成「1月1日」**
     * （实测：老人说「提醒我20:30吃药」，它问「您是让我1月1日晚上8:30提醒您吗」）→
     * 后端一判"时间已经过去了"，老人听到的是「提醒时间已经过去了，请重新确认时间」——
     * 他明明说了今天晚上八点半。规则层接得住的句子不受影响，这条守的是规则层没接住的那些。
     * <p>
     * 顺带也让它能答「今天几号」这类问句，以及算「还有几天」时有个今天可依。
     */
    private String describeNow(LocalDateTime now) {
        return "现在是 " + now.format(SPOKEN_NOW) + "（北京时间）。"
                + "老人提到钟点但没说哪一天时，日期一律按今天算，不要把日期写成别的日子。\n";
    }

    private Map<String, Object> textMessage(String role, String content) {
        Map<String, Object> message = new java.util.LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    /**
     * 用工具自己的 {@code message} 当回复话术。
     * <p>
     * 为什么不用模型再润色一遍：工具里的文案是<b>确定性</b>的（「已定好：9月17日 18:00 提醒您「吃降压药」」），
     * 而规则层路径根本没有模型参与。两条路径统一用工具话术，老人听到的措辞才一致。
     */
    private String replyFromToolMessage(String toolResultJson) {
        String message = jsonText(toolResultJson, "message");
        return message.isBlank() ? "已经帮您办好了" : message;
    }

    private String jsonText(String json, String field) {
        if (json == null || json.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(json).path(field);
            return node.isMissingNode() || node.isNull() ? "" : node.asText("");
        } catch (Exception e) {
            log.debug("工具结果解析失败: {}", e.getMessage());
            return "";
        }
    }

    private Map<String, Object> extractData(String toolResultJson) {
        if (toolResultJson == null || toolResultJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = objectMapper.readTree(toolResultJson).path("data");
            if (node.isObject()) {
                return objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.debug("工具结果 data 解析失败: {}", e.getMessage());
        }
        return Map.of();
    }

    private String toJson(Map<String, Object> arguments) {
        try {
            return objectMapper.writeValueAsString(arguments == null ? Map.of() : arguments);
        } catch (Exception e) {
            log.warn("工具参数序列化失败，按空参数处理: {}", e.getMessage());
            return "{}";
        }
    }

    private String describe(List<ToolCallOrchestrator.ToolInvocation> executions) {
        StringBuilder sb = new StringBuilder();
        for (ToolCallOrchestrator.ToolInvocation execution : executions) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(execution.getToolName()).append(execution.getArguments());
        }
        return sb.toString();
    }

    private List<String> toolNames(List<ToolCallOrchestrator.ToolInvocation> executions) {
        List<String> names = new ArrayList<>();
        for (ToolCallOrchestrator.ToolInvocation execution : executions) {
            names.add(execution.getToolName());
        }
        return names;
    }

    /**
     * 写审计日志（复用 ai_conversation_log，类型 {@code voice_command}）。
     * <p>
     * 该类型不在 {@code AiEmergencyServiceImpl.CHAT_QUERY_TYPES} 里，
     * 所以这些记录不会在回读对话历史时被当成「聊过的话题」喂回给模型。
     * 审计本身失败不能影响老人刚办的那件事，所以这里吞掉异常只记日志。
     */
    private void audit(Long userId, String utterance, String detail) {
        try {
            String output = detail == null ? "" : detail;
            if (output.length() > AUDIT_MAX_LENGTH) {
                output = output.substring(0, AUDIT_MAX_LENGTH) + "…(截断)";
            }
            conversationLogService.saveLog(userId,
                    AiConversationLog.QueryType.VOICE_COMMAND.getCode(),
                    utterance == null ? "" : utterance,
                    output,
                    true);
        } catch (Exception e) {
            log.error("语音指令审计写入失败 - userId: {}, 错误: {}", userId, e.getMessage());
        }
    }
}
