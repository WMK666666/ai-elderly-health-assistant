package com.example.backend.service.ai;

import com.example.backend.common.util.PackageSizeParser.PackageSize;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 「往药箱加药」这件半成品：还差哪几个字段、怎么问、老人的补答怎么并进去。
 * <p>
 * <b>为什么要单独一个类：</b>
 * 这几件事原本散在三处——工具的参数校验、{@link VoiceCommandService} 的追问、确认话术的措辞。
 * 一旦「哪些字段必填」有两份答案，就会出现「问了但没存」「存了但没问」这类对不上的毛病。
 * 这里把它收成一份：<b>必填项、缺项判据、追问话术、补答合并</b>，
 * 工具与语音链路都从这里取。
 * <p>
 * <b>为什么必填只剩两项（2026-09-18 起）：</b>
 * 老人的东西不全，追问的每一句都有代价——他可能听不清、可能觉得麻烦就放弃了。
 * 所以只问「不问就一定会出错」的两项：
 * <ul>
 *   <li>{@code drugName} —— 不知道是什么药，后面全是空转；</li>
 *   <li>{@code totalQuantity} —— 药箱里一共有多少。没有它就算不出「还能吃几天」，
 *       老人会一直吃到见底才发现，连补救的时间都没有。</li>
 * </ul>
 * <b>用量与频率不再是必填</b>：它们回答的是「怎么吃」，而怎么吃属于<b>用药日历</b>
 * （日历行的 {@code dosage_at_time} 与 {@code time_slot} 才是真源）。
 * 家里备的药（一盒创可贴、一瓶碘伏）往往答不出「一次几片」，
 * 逼他编一个值、或者在追问里卡住写不进去，都比直接记下来更糟。
 * 有效期留空 = 不知道（见 {@code AddMedicineRequest} 的说明），疗程留空 = 没有结束日期。
 * <b>补一个默认值比留空危险得多</b>——假的有效期会让定时任务把还能吃的药静默停掉。
 */
public final class MedicineBoxDraft {

    /** 工具名。与 {@code AiToolServiceImpl} 里注册的那一个必须一致 */
    public static final String TOOL_NAME = "add_medicine_box";

    /** 改药箱的工具名（改用量/频率，不改药名） */
    public static final String UPDATE_TOOL_NAME = "update_medicine_box";

    /**
     * 「这盒吃完了」的工具名：把剩余量改成 0，药箱列表里就不再显示它（软删除，记录不删）。
     * <p>
     * <b>为什么单开一个工具，而不是塞进 {@link #UPDATE_TOOL_NAME}</b>：
     * 「吃完了」是<b>让这盒药退出药箱</b>，「改成一天两次」是<b>改还在吃的药的吃法</b>，
     * 本来就是两件事。挤在一个工具里，模型只能靠参数去猜老人的意思
     * （是传 {@code remainingQuantity=0}，还是传 {@code frequency}？）——
     * 而老人嘴里那句「降压药吃完了」恰好两种意思都说得通。
     * 分成两个工具，歧义就在「选哪个工具」这一步被摊开，而不是藏在一个数字里。
     */
    public static final String FINISH_TOOL_NAME = "finish_medicine_box";

    /**
     * 「这盒过期了，我扔了」的工具名：把该药名在药箱里<b>已过期</b>的盒撤回药箱。
     * <p>
     * <b>为什么和 {@link #STOP_TOOL_NAME} 分成两个工具</b>（它们在数据库里动作相同，
     * 都是把 {@code status} 改成 stopped）：差别在<b>撤掉哪几盒</b>——
     * 「过期的扔了」只该动过期的那几盒，老人刚买回来的那盒必须留着；
     * 「以后不吃了」才是这个药整个撤掉。若合成一个工具、靠参数去分，
     * 模型得先知道药箱里哪一盒过期了才填得对，而它并不知道 ——
     * 于是参数就成了让模型替老人猜，猜错一次就是撤错盒。
     * 分开之后这件事由工具自己去查库判断，模型只负责听懂「扔过期」还是「不吃了」。
     */
    public static final String DISCARD_EXPIRED_TOOL_NAME = "discard_expired_medicine";

    /**
     * 「这药以后不吃了」的工具名：把该药名在药箱里的<b>全部</b>盒撤回药箱。
     * <p>
     * <b>与 {@link #FINISH_TOOL_NAME} 的区别</b>：那是「吃完了」（药盒空了，剩余改 0），
     * 这是「不吃了」（药多半还剩着，比如医生换药了、吃着不舒服）。两者在药箱里
     * 都表现为「不再显示」，但记录的含义完全不同 ——
     * 家属回头看「这盒药是吃完了还是停了」，答的必须是两个不同的答案；
     * 库存账也不同（吃完了是消耗掉了，停用是还留在柜子里）。
     */
    public static final String STOP_TOOL_NAME = "stop_medicine";

    /**
     * 必填槽位，也是追问的先后顺序。
     * <p>
     * 药名放第一：老人刚说完「帮我加盒药」时，心里最清楚的是药名（药盒就在手上），
     * 而他往往答不上「一共买了多少」。按他自己最容易答的先问，第一句答得上，后面才愿意继续答。
     */
    public static final List<String> REQUIRED = List.of("drugName");

    /**
     * 想知道、但答不出也照记的字段。
     * <p>
     * 总量为什么会掉出必填（2026-09-19 定）：老人常常数不清——「买了几盒」「一盒几根」
     * 这种问题，他可能就是不记得。而把它留在必填里的代价是：数不出来 ⇒ 这盒药<b>根本进不了药箱</b>，
     * 过期提醒也就跟着没了。那比"不知道有多少"糟得多：药在柜子里，系统却当它不存在。
     * <p>
     * 空着也不是没代价：缺药预警算不出「还能吃几天」，那一栏就不报（见
     * {@code MedicineBoxServiceImpl#calculateShortageWarning} 对 NULL 的处理）。
     * 这是刻意的选择——<b>不报，好过报一个编出来的数字</b>。
     * <p>
     * <b>2026-09-21 从「只问总量」扩成四项（少爷拍板），这一条推翻了我原先的写法。</b>
     * 我原来的主张是「老人自己提到了吃法，才去问缺的那一项；完全没提就不问，别为难他」。
     * 少爷否掉的理由只有一句，但成立：<b>老人不知道系统要填哪些字段</b>。
     * 他不知道还有一个「一次吃多少」的空格在等着，所以"他没提"根本不能当成"他不需要"——
     * 追问是系统的责任，答不答得上才是他的事。
     * <p>
     * 于是口径改成：<b>字段缺了就问，一次问一个；他答「不知道」是允许的答案，
     * 记下这一项空着、接着问下一项</b>。由此带出一条必须配套的机制——
     * 问过的项<b>只问一次</b>（见 {@code PendingActionStore.PendingAction#askedSlots}），
     * 否则老人一回「不知道」，同一个问题会在下一轮原样再问一遍，五轮能问的全耗在同一句上。
     * <p>
     * 「吃到哪天为止」刻意不在这一档里：疗程天数只有医生开药才说得清，
     * 家里囤的药本来就没有期限，问了也答不出（少爷也说它「可有可无」）。
     * 老人主动说了就照记，系统不主动问。
     */
    public static final List<String> WANTED =
            List.of("dosage", "frequency", "totalQuantity", "expiryDate");

    /**
     * 追问最多问几轮（含第一轮）——问不动了就体面收场，别追着老人一直问。
     * <p>
     * 2026-09-21 从 3 提到 5：要问的字段变成四项（用量/频率/总量/有效期）+ 药名，
     * 三轮明显不够用，会出现"还没问到有效期就收手"。
     * <p>
     * 但它仍然是个上限而不是目标：正常情况下轮次会被「问过的项不再问」先一步用尽
     * （四项问完就没了），这个数字只是兜住「老人每句都答非所问」那种情形。
     */
    public static final int MAX_ROUNDS = 5;

    private MedicineBoxDraft() {
    }

    /** 这个工具是不是「往药箱加药」 */
    public static boolean isCreateTool(String toolName) {
        return TOOL_NAME.equals(toolName);
    }

    /** 这个工具是不是「改药箱里某一盒的用法/有效期/总量」 */
    public static boolean isUpdateTool(String toolName) {
        return UPDATE_TOOL_NAME.equals(toolName);
    }

    /** 这个工具是不是「标记这盒吃完了」 */
    public static boolean isFinishTool(String toolName) {
        return FINISH_TOOL_NAME.equals(toolName);
    }

    /** 这个工具是不是「把过期的那盒扔了」 */
    public static boolean isDiscardExpiredTool(String toolName) {
        return DISCARD_EXPIRED_TOOL_NAME.equals(toolName);
    }

    /** 这个工具是不是「这药以后不吃了」 */
    public static boolean isStopTool(String toolName) {
        return STOP_TOOL_NAME.equals(toolName);
    }

    /**
     * 这个工具是不是「先从药箱里认出是哪一盒，再谈办什么事」那一类。
     * <p>
     * 三个工具共用同一条前置动作：{@code finish_medicine_box}、{@code discard_expired_medicine}、
     * {@code stop_medicine}。它们的追问都只差药名，屏幕上下文补药名也共用一处判断。
     */
    public static boolean needsBoxIdentity(String toolName) {
        return isFinishTool(toolName) || isDiscardExpiredTool(toolName) || isStopTool(toolName);
    }

    /**
     * 还差哪些必填项（按 {@link #REQUIRED} 的顺序）。
     *
     * @param arguments 已经拿到的参数，可能是模型填的，也可能是老人补答过的
     */
    public static List<String> missingToCreate(Map<String, Object> arguments) {
        List<String> missing = new ArrayList<>();
        for (String slot : REQUIRED) {
            if (isBlank(arguments, slot)) {
                missing.add(slot);
            }
        }
        return missing;
    }

    /**
     * 还差哪些「想要但不必填」的字段。
     * 只用来决定还要不要接着问（{@code MedicineBoxSlotDraft#missing}），
     * 不用来决定能不能写——能不能写看 {@link #missingToCreate(Map)}。
     */
    public static List<String> wantedMissing(Map<String, Object> arguments) {
        List<String> missing = new ArrayList<>();
        for (String slot : WANTED) {
            if (isBlank(arguments, slot)) {
                missing.add(slot);
            }
        }
        return missing;
    }

    /**
     * 标记「吃完了」时还差什么。
     * <p>
     * 只差药名一项，而且它<b>缺了就办不成</b>（追问流程的 {@code blocking} 与这里同一份答案）——
     * 不知道是哪一盒，就只能一盒都不动。这里刻意没有「不问也行」的字段：
     * 认错盒子的代价是把一盒还能吃的药从药箱里抹掉，那比多问一句贵得多。
     */
    public static List<String> missingToFinish(Map<String, Object> arguments) {
        return isBlank(arguments, "drugName") ? List.of("drugName") : List.of();
    }

    /**
     * 问是哪一盒吃完了。
     * <p>
     * 措辞刻意和加药箱那句「这药叫什么名字？」分开：老人刚说的是「吃完了」，
     * 回他一句「这药叫什么」会让他以为上一句没被听懂；顺着他的话问「哪一盒吃完了」
     * 才是接着上一句在说。
     */
    public static String finishQuestion() {
        return "您是说哪一盒吃完了？照着药盒把名字念给我听就行。";
    }

    /**
     * 「扔了过期药」和「以后不吃了」这两个工具缺什么。
     * <p>
     * 与 {@link #missingToFinish} 是同一个答案（只差药名），这里单列一个名字只是为了
     * 让两个新工具的代码读起来对得上自己的话 —— 老人说「扔了」「不吃了」时，
     * 追问里的「吃完了」三个字会很别扭，但**缺的字段确实是同一个**。
     * 刻意转发而不是各写一份：三处各写一份判据，迟早会有一处先改、另外两处没跟上。
     */
    public static List<String> missingToNameOneBox(Map<String, Object> arguments) {
        return missingToFinish(arguments);
    }

    /** 问「是哪一盒过期的药扔了」。用词跟着老人的话走，别回他一句「吃完了」 */
    public static String discardExpiredQuestion() {
        return "您是说哪一盒过期的药扔掉了？照着药盒把名字念给我听就行。";
    }

    /** 问「是哪一种药以后不吃了」 */
    public static String stopQuestion() {
        return "您是说哪一种药以后不吃了？照着药盒把名字念给我听就行。";
    }

    /**
     * 「改药箱」时一个要改的字段都没说。
     * <p>
     * 改药箱跟加药箱不是一套必填规则：加药箱缺一项就写不出正确的记录，而改药箱只要
     * <b>说了要改什么</b>就行（只说改用量、不说频率是完全正常的一句话）。
     * 所以这里判的是「有没有可改的东西」，与 {@link #missingToCreate} 是两件事，
     * 但都收在同一个类里，免得「什么算说了」在不同地方有不同答案。
     */
    public static boolean nothingToUpdate(Map<String, Object> arguments) {
        return isBlank(arguments, "dosage")
                && isBlank(arguments, "frequency")
                && isBlank(arguments, "expiryDate")
                && (arguments == null || arguments.get("durationDays") == null)
                && (arguments == null || arguments.get("totalQuantity") == null);
    }

    /**
     * 「改药箱」追问里那个<b>不是字段</b>的槽位：他要改哪一项。
     * <p>
     * <b>为什么要给它一个名字（2026-09-22 修 #2）</b>：改药箱的必填不是「某个字段」，
     * 而是「至少说了一样要改的」。老人说「帮我修改药箱里的小柴胡颗粒」——药名有了，
     * 可还没有可改的内容（见 {@link #nothingToUpdate}）。这时该问的那一句既不是
     * 「一次吃多少」也不是「有效期到什么时候」，而是「您想改哪一项」；
     * 而追问流程靠<b>槽位名</b>记「这一问问过没有、他答的是哪一项」
     * （{@code PendingActionStore.PendingAction#askedSlot}），所以它必须有个名字。
     * <p>
     * 取值刻意<b>不与任何一个真字段同名</b>：同名的后果是 {@code askedSlots} 里那一笔
     * 会与「已经问过 dosage」混成一条，于是「改哪一项」和「一次吃多少」互相顶掉，
     * 两次追问只问得出一句。
     */
    public static final String SLOT_WHAT_TO_CHANGE = "whatToChange";

    /**
     * 改药箱还差什么：先认出是哪一盒（{@code drugName}），再说清要改哪一项。
     * <p>
     * 两项都<b>缺了就办不成</b>，所以没有「不问也行」的字段，追问流程的
     * {@code blocking} 直接用它：不知道是哪一盒，一盒也不敢动；
     * 不知道要改什么，就是拿着一条没有 SET 的 UPDATE 去撞 SQL——
     * 侥幸不报错也是「报了成功其实没改」。
     * <p>
     * 顺序上药名放第一：老人说「帮我改一下药箱里的药」时，心里最清楚的还是药名
     * （药盒就在手上），而「要改哪一项」往往得他想一想。按他最容易答的先问。
     */
    public static List<String> missingToUpdate(Map<String, Object> arguments) {
        List<String> missing = new ArrayList<>();
        if (isBlank(arguments, "drugName")) {
            missing.add("drugName");
        }
        if (nothingToUpdate(arguments)) {
            missing.add(SLOT_WHAT_TO_CHANGE);
        }
        return missing;
    }

    /**
     * 问「要改的是哪一盒」。
     * <p>
     * 措辞与 {@link #questionFor} 里加药那句（「这药叫什么名字？」）刻意分开：
     * 老人刚说的是「帮我改一下」，回他「这药叫什么名字」会让他以为上一句没被听懂；
     * 顺着他的话问「要改哪一盒」才是接着上一句在说
     * （与 {@link #finishQuestion} 的「哪一盒吃完了」同一条）。
     */
    public static String updateWhichBoxQuestion() {
        return "您要改哪一盒药？照着药盒把名字念给我听就行。";
    }

    /**
     * 问「要改哪一项」——<b>确认话术里那一句与这里同源</b>。
     * <p>
     * 为什么必须抽出来共用：改药箱的确认话术在「一项都没说要改」时说的正是这句
     * （{@code WriteActionPolicy#describe} 里那一支），而追问流程此刻也要说它。
     * 两处各写一份的代价是——老人先听见「您想改什么」，答一句，再听见同一件事
     * 换个说法被问一遍，他会以为自己上一句没说清。
     * <p>
     * 举例只举<b>我们接得住</b>的答案（与 {@link #totalQuantityQuestion} 同一条尺子）：
     * 「一天吃两次」落在频率上、「有效期到明年三月」落在有效期上，两条都是
     * {@link DrugBoxSlotParser} 认得出来的说法；刻意不举「两片」这种
     * 用量与总量都说得通的，那会把他引到一句要靠上下文才敢归位的话上。
     *
     * @param drugLabel 已认出的药名（没认出来时由调用方给占位，如「这盒药」）
     */
    public static String updateChangeQuestion(String drugLabel) {
        String subject = drugLabel == null || drugLabel.isBlank() ? "这盒药" : drugLabel;
        return "您是要改「" + subject + "」的哪一项？"
                + "比如说「一天吃两次」，或者「有效期到明年三月」";
    }

    /** 槽位的人话名字：追问话术与「还缺什么」的提示共用一份，免得两处叫法不一样 */
    public static String label(String slot) {
        return switch (slot == null ? "" : slot) {
            case "drugName" -> "药名";
            case "totalQuantity" -> "一共多少";
            case "dosage" -> "一次吃多少";
            case "frequency" -> "一天吃几次";
            case "expiryDate" -> "有效期到什么时候";
            case "durationDays" -> "吃多久";
            case SLOT_WHAT_TO_CHANGE -> "改哪一项";
            default -> "还差的信息";
        };
    }

    /**
     * 把老人这一句补答并进半成品。
     * <p>
     * <b>能抽到就覆盖，不是「只填空位」</b>：追问场景下老人是在<b>回答</b>，
     * 他再说一遍就是最新的意思（「不是 999，是 999 复方」这种要能改得动）。
     * 抽不到的槽位原样留着——他那句话里没提的字段，不该被清掉。
     * <p>
     * <b>「一共多少」连单位一起存</b>（{@code totalQuantity} + {@code totalQuantityUnit}）：
     * 「两盒」和「两袋」在老人嘴里是两件事，换算成药品箱里那个数之前不能丢单位。
     * 换算刻意<b>不在这里做</b>——它要查药品库的规格，而这里是纯函数；
     * 统一放到工具侧（{@code AiToolServiceImpl#addMedicineBox}），
     * 模型路径与规则层追问走的是同一份换算逻辑。
     *
     * @param draft  已有的半成品
     * @param parsed 从老人这句话里抽出来的槽位
     */
    public static Map<String, Object> merge(Map<String, Object> draft,
                                            DrugBoxSlotParser.Slots parsed) {
        return merge(draft, parsed, null, null);
    }

    /**
     * 同上，但带上<b>「刚才问的是哪一项」</b>——补答要归位，靠的就是它。
     * <p>
     * <b>为什么需要这个上下文（2026-09-21 端到端实测挖出）</b>：有一类说法两个槽位都说得通。
     * 系统问「一次吃多少」，老人答「两片」——散装量词（片/粒/袋…）在「一次吃多少」与
     * 「一共多少」两边都成立（{@link DrugBoxSlotParser#parseQuantity} 自己写了这个取舍）。
     * 不看上下文就会把<b>两个槽位一起填上</b>，于是真正该问的「一共多少」被静默跳过，
     * 药箱里留下一个他没说过的总量，缺药预警按这个编出来的数算「还能吃几天」。
     * 而追问那一刻系统明明知道刚问的是哪一项——那是最便宜、也最可靠的一条信息。
     * <p>
     * 归位规则（判据收在 {@link DrugBoxSlotParser#cannotTellDosageFromTotal}）：
     * <ul>
     *   <li>两边之一有<b>独有标记</b>（「一次/每次」对用量、「一共/买了/盒/瓶」对总量）→ 照标记走，
     *       哪怕他一句里两样都说了（「一次吃两片，一共30片」）也照样各归各位；</li>
     *   <li>两可、且问的正是这两项之一 → <b>只填问的那一项</b>，另一项留空接着问；</li>
     *   <li>两可、但问的既不是用量也不是总量（他在答有效期却说了「两片」）→ 两项都不填。
     *       <b>不知道是哪一项就不填</b>，与「只抽不猜」是同一条尺子。</li>
     * </ul>
     * <b>药名只填空、要覆盖得有个理由</b>（见 {@link #mayWriteDrugName}）：老人答别的槽位时
     * 顺口带出的像名字的东西（典型是有效期那句「明年三月」），不能把他说过的药名顶掉。
     * 他真要改口换药时说一句「不是那个，是另一个」，照样改得动。
     *
     * @param utterance 老人的原话。归位要看句子里有没有「一次/每次/一共/买了/盒」这类独有标记，
     *                  所以光有抽出来的槽位还不够，得拿原话再问一遍
     * @param askedSlot 刚才问的是哪一项（药名/用量/频率/总量/有效期）。
     *                  <b>null = 没有追问上下文</b>（只有单测与直接调用会给 null，真实链路一定会给）：
     *                  两可的量退回老办法（两边都填），药名那格仍走 {@link #mayWriteDrugName}
     */
    public static Map<String, Object> merge(Map<String, Object> draft,
                                            DrugBoxSlotParser.Slots parsed,
                                            String utterance,
                                            String askedSlot) {
        Map<String, Object> merged = new LinkedHashMap<>(draft == null ? Map.of() : draft);
        if (parsed == null) {
            return merged;
        }
        // ── 两可的量（「两片」）先归位，再往槽位里放 ──────────────────────────
        // 只有"用量与总量都抽到了、而且两边都没有独有标记"时才需要上下文；
        // 「一次吃两片，一共30片」这种两样都说得清清楚楚的，照原样都填。
        if (askedSlot != null && utterance != null && parsed.hasDosage() && parsed.hasQuantity()
                && DrugBoxSlotParser.cannotTellDosageFromTotal(utterance)) {
            if ("dosage".equals(askedSlot)) {
                parsed = parsed.withoutQuantity();
            } else if ("totalQuantity".equals(askedSlot)) {
                parsed = parsed.withoutDosage();
            } else {
                // 他答的那一项既不是用量也不是总量 —— 这个数到底指什么不知道，不猜
                parsed = parsed.withoutDosage().withoutQuantity();
            }
        }
        if (parsed.hasDrugName() && mayWriteDrugName(merged, utterance, askedSlot)) {
            merged.put("drugName", parsed.drugName());
        }
        if (parsed.hasDosage()) {
            merged.put("dosage", parsed.dosage());
        }
        if (parsed.hasFrequency()) {
            merged.put("frequency", parsed.frequency());
        }
        if (parsed.durationDays() != null) {
            merged.put("durationDays", parsed.durationDays());
        }
        if (parsed.hasQuantity()) {
            merged.put("totalQuantity", parsed.quantityCount());
            merged.put("totalQuantityUnit", parsed.quantityUnit());
        }
        if (parsed.hasExpiryDate()) {
            merged.put("expiryDate", parsed.expiryDate());
        }
        return merged;
    }

    /**
     * 问老人一句。**一次只问一个**。
     * <p>
     * 为什么不把缺的几项合成一句问完：「这药叫什么？一次吃几片？一天吃几次？」——
     * 一次问三件事，老人多半只答最后一件，还会觉得被盘问。
     * 一件一件问，每问一句他都能答上，才走得完。
     * <p>
     * 话术里用上已经知道的药名（「这盒药」→「『阿司匹林』一次吃几片」），
     * 老人听着就知道系统已经把药名记住了，不用重复说，也更容易顺着答。
     */
    public static String questionFor(String slot, Map<String, Object> arguments) {
        return questionFor(slot, arguments, null);
    }

    /**
     * 同上，但问「一共多少」时若能拿到「一盒装量」，问法会具体得多。
     * <p>
     * 为什么值得多这一个参数：老人买的是<b>盒</b>，不是袋。「您买了多少袋呀」需要他
     * 拆开盒子数一遍——而盒子多半已经拆完扔了，他数不出来；换成
     * 「一盒是 9 袋，您买了几盒？」，他只需答盒数。同一个信息，
     * <b>问法差一句，答不答得上完全不同</b>。
     * 装量拿不到时（规格里没有星号的那类）退回通用问法，仍然问得下去。
     *
     * @param packageSize 一盒装量，可为 null（拿不到就别硬编一个）
     */
    public static String questionFor(String slot, Map<String, Object> arguments,
                                     PackageSize packageSize) {
        String drug = text(arguments, "drugName");
        String subject = drug.isBlank() ? "这盒药" : "「" + drug + "」";
        return switch (slot == null ? "" : slot) {
            case "drugName" -> "这药叫什么名字？您照着药盒念给我听就行。";
            case "totalQuantity" -> totalQuantityQuestion(subject, packageSize);
            case "dosage" -> subject + "一次吃多少？" + dosageExample(drug);
            case "frequency" -> subject + "一天吃几次？比如说「一天两次」「睡前吃一次」。";
            case "expiryDate" -> expiryQuestion(subject);
            default -> "还有一点我没记全，您再说说这药怎么吃。";
        };
    }

    /**
     * 「一次吃多少」的举例要<b>跟着剂型走</b>（2026-09-22 少爷实测）。
     * <p>
     * 原来这里写死「比如『一片』或者『半片』」。老人手上如果是袋装颗粒冲剂，
     * 这句话就在教他说一个他自己都不会说的答案：他照着自己那袋说「一次吃一包」，
     * 而系统原先既不认「包」（见 {@code DrugBoxSlotParser.DOSAGE}）、举的例子又是「片」——
     * 他答也不是、不答也不是。截图里那一幕正是这个：他明明答了「一次吃一包」，
     * 系统回「我没听清，您再说一遍：『复方感冒灵颗粒』一次吃多少？比如『一片』或者『半片』」。
     * <p>
     * <b>举例只能是"他手上那盒药真的会出现的答案"</b>——与「一共买了多少」那条
     * （{@link #totalQuantityQuestion}：拿不到一盒装量时不许举例「一盒」）是同一条原则：
     * 引导的答案必须是我们接得住的、他答得出的。认得剂型就举对应量词，认不出才退回「片」。
     * <p>
     * 只认名字里带的剂型词（不查药品库）：这一刻要的不是精确规格，而是一句他听得懂的举例，
     * 而药名本身就写着剂型（「复方感冒灵颗粒」）。
     */
    private static String dosageExample(String drugName) {
        String name = drugName == null ? "" : drugName;
        if (containsAny(name, "颗粒", "冲剂", "散剂", "散", "粉剂")) {
            return "比如「一袋」或者「一包」。";
        }
        if (containsAny(name, "胶囊", "胶丸")) {
            return "比如「一粒」或者「两粒」。";
        }
        if (containsAny(name, "口服液", "糖浆", "合剂", "混悬", "溶液")) {
            return "比如「一支」或者「10毫升」。";
        }
        if (containsAny(name, "滴眼", "滴鼻", "滴耳", "滴剂")) {
            return "比如「一滴」或者「两滴」。";
        }
        if (containsAny(name, "喷雾", "气雾", "喷剂")) {
            return "比如「一喷」或者「两喷」。";
        }
        if (containsAny(name, "软膏", "乳膏", "凝胶", "膏药", "贴剂", "贴")) {
            return "比如「一贴」或者「涂一次」。";
        }
        // 片剂与丸剂，以及认不出剂型时的兜底
        return "比如「一片」或者「半片」。";
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 问「一共买了多少」。
     * <p>
     * <b>拿不到装量时不许再举例「一盒」「两瓶」（2026-09-21 修）。</b>
     * 原先两种情形共用一句「说个大概就行，比如『一盒』『两瓶』」，于是出现了一个
     * 少爷实测到的自相矛盾：系统引导老人答「一盒」→ 老人答了 →
     * 执行时按「盒」去换散装量、换不出来（规格里根本没有星号）→ 总量留空，
     * 回话里却已经说不出总数。<b>先承诺能算，再发现算不了。</b>
     * <p>
     * 判据很简单：<b>举例只能举"我们接得住"的答案。</b>散装量（「30 片」「两袋」）
     * 本身就是总量、不需要任何换算，所以拿不到装量时只举这类例子；
     * 容器量（「一盒」）必须等装量查得出来才敢引导他说。
     *
     * @param packageSize 一盒装量，可为 null
     */
    private static String totalQuantityQuestion(String subject, PackageSize packageSize) {
        if (packageSize == null) {
            return subject + "您一共买了多少？说个数就行，比如「30 片」「两袋」。"
                    + "记不清也没事，您说一声「不知道」，我先记下来。";
        }
        // 量词跟着药走：糖浆问「几瓶」、软膏问「几支」、片剂问「几盒」——
        // 老人手上拿着什么就问什么，他才答得顺（见 PackageSize#containerWord）
        String word = packageSize.containerWord();
        return subject + "一" + word + "是" + packageSize.describe() + "，您买了几" + word + "？";
    }

    /**
     * 问「有效期到什么时候」。
     * <p>
     * <b>刻意把「不知道」的出路一起说出来。</b>这句问的是老人几乎必然看不清的东西
     * （药盒上的有效期是钢印小字，还是打在皱巴巴的封口上），他答不出时的自然反应是
     * 支支吾吾、或者干脆不说话了——那就等于追问白问。先把「不知道也行」说明白，
     * 他才知道这不是一道必须答对的题。
     * <p>
     * 答上来时只接受月粒度：老人说得出的一般是「明年三月」「2027年5月」这种，
     * 没人会说「2027 年 5 月 18 号」。具体到哪天由 {@code ExpiryDateParser} 按保守口径补全。
     */
    private static String expiryQuestion(String subject) {
        return subject + "有效期到什么时候？看看药盒上写的是哪年哪月，说个大概就行。"
                + "看不清或者没写，您说一声「不知道」，不影响记下来。";
    }

    /**
     * 药名这一格能不能写。<b>只填空；要覆盖得有个理由。</b>
     * <p>
     * <b>为什么覆盖要收窄（2026-09-21 端到端实测挖出）</b>：老人答有效期说的「明年三月」
     * 曾被当成药名，把刚记住的「红花油」顶掉，确认话术变成「您是让我把『明年三月』记到药箱里」。
     * 名字填错是<b>没人拦得住的那一类</b>——他不认字，确认话术是他唯一能核对的地方。
     * <p>
     * 三个理由里的任何一个成立，才允许覆盖：
     * <ol>
     *   <li><b>原来就是空的</b>——填进去，谈不上覆盖；</li>
     *   <li><b>问的就是药名</b>——他再报一遍就是最新的意思；</li>
     *   <li><b>他明说在改口</b>（「不是那个，是另一个」）——见 {@link #CORRECTION}。
     *       少了这一条，老人答完用量想换个药就换不动了，追问成了单向输入。</li>
     * </ol>
     */
    private static boolean mayWriteDrugName(Map<String, Object> merged, String utterance,
                                           String askedSlot) {
        if (isBlank(merged, "drugName") || "drugName".equals(askedSlot)) {
            return true;
        }
        return utterance != null && CORRECTION.matcher(utterance.trim()).find();
    }

    /**
     * 老人明说在改口的开场白：「不是那个，是布洛芬」「说错了，是…」「换成…」。
     * <p>
     * 刻意只认<b>句首</b>：句中偶然出现的「不是」多半是别的意思
     * （「这药是不是饭后吃」），拿它当改口信号会让一句提问改掉药名。
     */
    private static final Pattern CORRECTION = Pattern.compile(
            "^(是|不是|不对|不叫|错了|说错了|应该是|改成|换成|换成是|另[一外]个|那个不对)");

    private static boolean isBlank(Map<String, Object> arguments, String key) {
        return text(arguments, key).isBlank();
    }

    private static String text(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
