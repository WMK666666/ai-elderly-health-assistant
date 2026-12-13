package com.example.backend.service.ai.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.dto.DrugDetailResponse;
import com.example.backend.model.dto.DrugSearchResponse;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.dto.MedicineQuantityAdjust;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.dto.TodayPlanResponseDTO;
import com.example.backend.model.dto.TodayPlanItemDTO;
import com.example.backend.model.dto.UpdateMedicineRequest;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.GuardianElderRelation;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.model.enums.EventType;
import com.example.backend.model.enums.RelationStatus;
import com.example.backend.model.enums.ReminderStage;
import com.example.backend.service.AlertAckService;
import com.example.backend.service.DrugService;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.MedicineBoxService;
import com.example.backend.service.PlanService;
import com.example.backend.service.SmsNotificationService;
import com.example.backend.service.ai.AiToolService;
import com.example.backend.service.ai.AppModule;
import com.example.backend.service.ai.CourseDateParser;
import com.example.backend.service.ai.DailyLessonAction;
import com.example.backend.service.ai.DrugBoxSlotParser;
import com.example.backend.service.ai.DrugCourseDraft;
import com.example.backend.service.ai.DrugNameSuggester;
import com.example.backend.service.ai.DrugSpecLookup;
import com.example.backend.service.ai.MedicineBoxDraft;
import com.example.backend.service.ai.MedicationPlanDraft;
import com.example.backend.service.ai.MedicationReminderJudge;
import com.example.backend.service.ai.ReminderTimeResolver;
import com.example.backend.service.ai.ScreenContext;
import com.example.backend.service.ai.TookMedicineSlotDraft;
import com.example.backend.service.ai.ToolSpec;
import com.example.backend.service.ai.WriteActionPolicy;
import com.example.backend.common.BusinessException;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.common.util.DrugDisplayName;
import com.example.backend.common.util.ExpiryDateParser;
import com.example.backend.common.util.PackageSizeParser.PackageSize;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * AI 工具调用实现：查药箱 / 建服药计划 / 标记漏服 / 标记已服 / 通知家属 / 建提醒 / 查提醒 / 取消提醒
 * <p>
 * 所有工具只在本服务内执行，参数来自 LLM 生成的 JSON（已通过 SafetyGuard 注入防护），
 * 返回统一 JSON 字符串由 LLM 归纳成老人听得懂的自然语言。
 * <p>
 * <b>写操作（建提醒/取消提醒/通知家属等）不在这里做二次确认</b>——确认由调用方在
 * 「执行前闸门」里完成（见 {@code ToolCallOrchestrator.ToolGate}），
 * 本层只负责「被放行之后把它做掉」。
 */
@Service
public class AiToolServiceImpl implements AiToolService {

    private static final Logger logger = LoggerFactory.getLogger(AiToolServiceImpl.class);

    /** 业务时区：老人都在国内，且 ScheduledTask 也按这个时区计算，保持一致 */

    private static final DateTimeFormatter ABS_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 只念钟点：每天重复的提醒说「每天 18:00」，带上日期反而让老人以为只有那一次 */
    private static final DateTimeFormatter TIME_ONLY_FMT =
            DateTimeFormatter.ofPattern("HH:mm");

    /** 疗程天数上限。老人说「吃三年」时不该真的排三年——中途他忘了取消就是长期打扰 */
    private static final int MAX_DURATION_DAYS = 365;

    /** 取消提醒/按内容匹配时最多看多少条待办，防止一次读取过量 */
    private static final int MATCH_LIMIT = 50;

    /** 药品库查不到名字时的兜底称呼（不要让回复里出现「null」） */
    private static final String UNKNOWN_DRUG_LABEL = "这份药";

    private final MedicineBoxService medicineBoxService;
    private final PlanService planService;
    private final SmsNotificationService smsNotificationService;
    private final GuardianElderRelationMapper guardianElderRelationMapper;
    private final UserMapper userMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final DrugService drugService;
    private final DrugSpecLookup drugSpecLookup;
    private final ElderReminderService elderReminderService;
    private final ObjectMapper objectMapper;
    private final AlertAckService alertAckService;
    /** 体征记录/查询（第 19、20 个工具）—— 实现体在 {@link VitalToolHandler}，那边有 4000 行隔壁的清净 */
    private final VitalToolHandler vitalToolHandler;

    public AiToolServiceImpl(MedicineBoxService medicineBoxService,
                             PlanService planService,
                             SmsNotificationService smsNotificationService,
                             GuardianElderRelationMapper guardianElderRelationMapper,
                             UserMapper userMapper,
                             DrugBaseMapper drugBaseMapper,
                             DrugService drugService,
                             DrugSpecLookup drugSpecLookup,
                             ElderReminderService elderReminderService,
                             ObjectMapper objectMapper,
                             AlertAckService alertAckService,
                             VitalToolHandler vitalToolHandler) {
        this.medicineBoxService = medicineBoxService;
        this.planService = planService;
        this.smsNotificationService = smsNotificationService;
        this.guardianElderRelationMapper = guardianElderRelationMapper;
        this.userMapper = userMapper;
        this.drugBaseMapper = drugBaseMapper;
        this.drugService = drugService;
        this.drugSpecLookup = drugSpecLookup;
        this.elderReminderService = elderReminderService;
        this.objectMapper = objectMapper;
        this.alertAckService = alertAckService;
        this.vitalToolHandler = vitalToolHandler;
    }

    /**
     * 工具规格列表（单一真源）：
     * 加工具 = 加一条 ToolSpec + 一个 execute 分支；改触发话术 = 改 triggers 数组。
     * description（getToolDefinitions）与系统提示词引导（buildToolGuidance）都从这里生成。
     */
    private static final List<ToolSpec> TOOL_SPECS = List.of(
            new ToolSpec(
                    "query_medicine_box",
                    "查询用户家庭药箱里正在服用的药品列表（药名、用量、频率、剩余数量、有效期，"
                            + "以及算好的「距到期天数」和「还能吃几天」）",
                    List.of("药箱里有什么药", "我都在吃什么药", "有没有快过期的药", "这个药还能吃多久"),
                    Map.of("type", "object", "properties", Map.of(), "required", List.of()),
                    "老人问「有没有快过期的药」「这个药还能吃几天」「还剩多少」都用这个工具查。"
                            + "返回里 daysUntilExpiry 是距到期还有几天（负数=已经过期，0=今天到期），"
                            + "remainingDays 是还能吃几天——**这两个数直接用返回里的，不要自己拿 expiryDate 减、"
                            + "也不要自己拿剩余量去除每天吃几片**（你算不准，算错过一次）。"
                            + "没有这两个字段就是没记清，如实说「这个没记清」，别估一个数。"
                            + "7 天以内算快过期了；remainingDays 是 0 表示今天的量都不够"),
            new ToolSpec(
                    "create_medication_plan",
                    "给用户排某一天的服药提醒（早上/中午/晚上/睡前各吃什么），把药箱里的药安排成那一天的服药计划",
                    List.of("帮我安排今天的吃药计划", "今天的药怎么吃", "帮我安排明天的用药提醒"),
                    Map.of("type", "object", "properties", Map.of(
                                    MedicationPlanDraft.SLOT_MODE, Map.of(
                                            "type", "string",
                                            "enum", List.of(MedicationPlanDraft.MODE_BY_BOX,
                                                    MedicationPlanDraft.MODE_CUSTOM),
                                            "description", "byBox=照药盒上写好的用法排；custom=老人自己一顿一顿说。"
                                                    + "老人还没表过态时不要传，让系统先问他"),
                                    MedicationPlanDraft.SLOT_PLAN_DATE, Map.of(
                                            "type", "string",
                                            "description", "老人说的是哪一天，**照他原话填**（「今天」「明天」）。"
                                                    + "他没提哪一天就不要传（默认今天）。"
                                                    + "他说的是「后天」「每天」「一周」这种也照原话填，"
                                                    + "系统会告诉他能不能排——**不许自己把它当成今天**"),
                                    "morning", Map.of("type", "string",
                                            "description", "早上吃什么药（scheduleMode=custom 时填）"),
                                    "noon", Map.of("type", "string",
                                            "description", "中午吃什么药（scheduleMode=custom 时填）"),
                                    "evening", Map.of("type", "string",
                                            "description", "晚上吃什么药（scheduleMode=custom 时填）"),
                                    "before_bed", Map.of("type", "string",
                                            "description", "睡前吃什么药（scheduleMode=custom 时填）")),
                            "required", List.of()),
                    "这个工具**不替老人决定**什么时候吃什么药。老人说「照药盒上写的排」「你安排就行」→ "
                            + "scheduleMode=byBox；老人自己点了药和时段（「早上吃阿司匹林，晚上吃氨氯地平」）→ "
                            + "scheduleMode=custom，并把药名填进对应的 morning/noon/evening/before_bed。"
                            + "**老人还没表过态、或者你听不出他想要哪种，就不要传 scheduleMode**——"
                            + "系统会先问他「照药盒还是自己说」，别替他选。"
                            + "某一顿他说不吃，就不要填那一项（或者填 none）。"
                            + "他提到「明天」时**必须**把 planDate 填上，不填系统会排到今天——"
                            + "他说的哪一天，排的就是哪一天"),
            // 与 create_medication_plan 是**两件主语不同的事**，描述里必须把分界说清楚：
            // 那个的主语是「哪一天」（今天/明天，一天里好几盒药各吃什么），
            // 这个的主语是「哪一盒药」（一段日子 + 一天几顿）。老人口中这两件事说法很像，
            // 模型拿错工具的后果是**静默按一天办**：他说的是一周的药，日历上只排了明天一天
            // （2026-09-24 少爷定的分界，见 DrugCourseDraft 的说明）。
            new ToolSpec(
                    DrugCourseDraft.TOOL,
                    "给用户**某一盒药**排一段日子（疗程）的服药提醒：从哪天起、吃到哪天、"
                            + "一天几次、一天里哪几顿各吃一次、一次吃多少。"
                            + "老人说「医生说这盒药先吃两个星期」「阿司匹林从明天吃到下周三，一天两次」"
                            + "这类**说的是某一盒药、且是一段日子**的安排时用它",
                    List.of("医生说这盒药先吃两个星期",
                            "帮我安排阿司匹林从明天吃到下周三，一天两次",
                            "这盒药从今天起一天吃两次，早上晚上各一片"),
                    createDrugCourseParameters(),
                    "参数 drugName 必填（用来定位是哪一盒药）。"
                            + "startDate 传 yyyy-MM-dd（他说的「明天」这类由系统换算，"
                            + "**他压根没提从哪天起就不要传**，系统会问他）；"
                            + "endDate 传 yyyy-MM-dd，他说的「一直吃/长期吃」传 " + DrugCourseDraft.FOREVER
                            + "，没说吃到哪天也不要传；"
                            + "frequency 填一天几次（「每日两次」「两天吃一次」）；"
                            + "morning / noon / evening / before_bed 填他点明的那几顿，填 yes，"
                            + "**他没说的顿一律不要传**——他不知道该吃哪几顿时系统会问他，替他填一个就是替他决定；"
                            + "dosage 填一次吃多少。"
                            + "只说「哪一天怎么吃」的走 create_medication_plan（那个排一天、可以是好几盒药），"
                            + "**两件事不要混**：混了会把他说的一个疗程静默排成一天"),
            // ⚠️ mark_dose_missed（「把某顿标记为漏服」/界面上的「已跳过」）已于 2026-09-25 **整体删除**
            // （少爷拍板，见 output/周报与一周记录-两线分开-方案.md §五）。两条理由：
            //   ① 漏服是**系统按时间判定**的（T+15 扫描 + 通知家属），不该由老人一句话把判定权拿走；
            //   ② 老人主动承认「我忘了吃」恰恰是**最该让家属知道**的事，原来那条路却悄悄记一笔、谁也不知道。
            // 删掉之后，「今天这顿不吃」这类话由 RuleIntentResolver 的 ONE_OCCASION_TALK 闸挡在规则层外、
            // 交回模型反问 —— 绝不能让它落进 stop_medicine（"以后不吃了"）把**整种药停掉**。
            new ToolSpec(
                    "notify_guardian",
                    "发短信通知用户绑定的家属",
                    List.of("通知", "告诉我家人", "让子女知道"),
                    notifyGuardianParameters(),
                    "参数 message 传要告知的内容"),
            new ToolSpec(
                    "create_reminder",
                    "在指定时间提醒用户做某件事（吃药、喝水、复诊等）。老人说「X 小时后 / 明天早上 / 几点提醒我……」，"
                            + "或说「每天/每天都」要按时做某件事时调用",
                    List.of("1小时后提醒我吃药", "明天早上8点提醒我复诊", "半小时后提醒我喝水",
                            "每天晚饭后提醒我吃药"),
                    createReminderParameters(),
                    "参数 content 必填，只写要做的事（如「吃降压药」），不要带时间词，"
                            + "也不要把「每天」「晚饭后」这类时间词写进 content；"
                            + "delayMinutes 与 absoluteTime 二选一：老人说「X 小时后」传 delayMinutes，"
                            + "说了具体钟点传 absoluteTime（格式 yyyy-MM-dd HH:mm）；与用药有关时可选传 drugName。"
                            + "老人说「每天/天天/每晚」时传 repeat=daily，说「两天一次/三天一次」时传"
                            + " repeat=interval 并把间隔天数放进 intervalDays，说了吃多少天再传 durationDays，"
                            + "没说他能吃多久就先别传——系统会追问他，别替他定疗程"),
            new ToolSpec(
                    "query_today_reminders",
                    "查询用户今天还有哪些待办的定时提醒（提醒是「要做的事」：吃药、喝水、复诊等），"
                            + "返回值里也带一份「今天该吃的药」的摘要",
                    List.of("我今天还有什么提醒", "今天还有什么事要做"),
                    Map.of("type", "object", "properties", Map.of(), "required", List.of()),
                    "结果里既有 reminders（待办提醒），也有 medicationRemaining（今天还没吃的药）。"
                            + "老人分不清这两样，所以两样都要念给他听：先念提醒，再带一句今天的药"),
            // 与 query_today_reminders 是**两条不同的时间线**：这条主答「今天该吃的药」
            // （用药日历），那条主答「今天要做的提醒」。老人口中这两件事说法很像，
            // 但数据是两批 —— 描述里必须把分界说清楚，否则模型会拿最像的那件去凑。
            // 但**不管选了哪一件，另一件都会被顺带答上**（两件工具互相带上对方），
            // 所以老人不会因为模型选错而漏听一条。
            new ToolSpec(
                    "query_medication_plan",
                    "查询用户今天的用药日历：今天该吃哪几顿（每顿的药名、时段、该吃多少）、"
                            + "哪几顿已经吃了、哪几顿还没吃。返回值里也带一份「今天要做的事」的摘要。"
                            + "老人问「我的用药日历」「今天还有什么药没吃」「今天该吃哪些药」时用它；"
                            + "他问的是「提醒」「要做什么事」时用 query_today_reminders（两条线的主答不同）",
                    List.of("我的用药日历", "今天还有什么药没吃", "今天该吃哪些药"),
                    Map.of("type", "object", "properties", Map.of(), "required", List.of()),
                    "没有参数。老人问「还有什么药没吃」时，把还没吃的那几顿念出来（哪一顿 + 药名），"
                            + "已经吃过的一顿也一并告诉他；一顿都没剩就说今天的药都吃完了。"
                            + "结果里还有 reminders 摘要（今天要做的事），也要带一句"),
            new ToolSpec(
                    "cancel_reminder",
                    "取消用户的一条定时提醒",
                    List.of("取消提醒", "不用提醒我了", "把那个提醒删了"),
                    cancelReminderParameters(),
                    "参数 reminderId 优先（从 query_today_reminders 的结果里取）；"
                            + "不知道 id 时传 content，用提醒内容里的关键词匹配"),
            new ToolSpec(
                    "mark_dose_taken",
                    "把用户今天某个药品的服药计划标记为「已服用」（该条计划会完成，并扣减药箱剩余数量）",
                    // 例句里刻意不放「降压药吃完了」：那句话既可能是「这顿吃了」也可能是
                    //「整盒吃光了」，放进来会把它钉死在前一种理解上（见 finish_medicine_box）
                    List.of("我吃过了", "药吃了", "刚吃过降压药"),
                    markDoseTakenParameters(),
                    "参数 drugName 传药品名；老人说了具体时段就传 timeSlot：morning/noon/evening/before_bed。"
                            + "只管「这一顿吃了」；老人说整盒吃光/喝光/没了走 finish_medicine_box"),
            new ToolSpec(
                    "add_medicine_box",
                    "往用户家庭药箱里新增一盒药；老人还说了怎么吃（一次多少、一天几次）时，"
                            + "一并从今天起排进用药日历，没说就只记进药箱、不排提醒再问他。"
                            + "必填：药名 drugName。一共多少 totalQuantity 老人说了就填、没说就别填；"
                            + "其余字段老人不说就别猜",
                    List.of("医生今天给我开了一盒药，帮我加入药箱", "帮我加一盒999感冒灵，一天两次"),
                    addMedicineBoxParameters(),
                    "老人一句话里往往只说得清药名和一共买了多少：说清哪几项就传哪几项，"
                            + "缺的由系统回头问他，不要自己编。"
                            + "durationDays 只在老人说了吃多久时传（「吃一个星期」传 7）；"
                            + "expiryDate 只在他真说出了年月时传，"
                            + "他说不知道/看不清/没提就一律不传（留空=这一盒没有临期提醒，"
                            + "编一个日期会让他提前扔掉还能吃的药）"),
            new ToolSpec(
                    MedicineQuantityAdjust.TOOL_NAME,
                    "改药箱里某盒药「还剩多少」。老人不小心把药弄掉地上、自己重新数过、"
                            + "或者数不清还剩多少，都用这个工具",
                    List.of("阿司匹林掉了3片", "我数了降压药还有25片", "这个药我不知道还剩多少"),
                    adjustQuantityParameters(),
                    "只改「还剩多少」，不改「一共买了多少」（那是历史，掉了几片它还是买过那么多）。\n"
                            + "参数 drugName 用来定位是哪一盒。mode 三选一：\n"
                            + "· deduct = 老人说掉了/洒了/弄丢了几颗，他知道**少了多少** → 传 amount=少的那个数，"
                            + "系统从原来剩的中减掉（减到负数按 0 算，那就是空了）；\n"
                            + "· set = 老人自己数了，他知道**现在还剩多少** → 传 amount=现在这个数；\n"
                            + "· clear = 老人说数不清/不知道还剩多少/没数 → 不传 amount，改成空。\n"
                            + "他只是说「这顿吃了」「刚吃过」走 mark_dose_taken（那是记服药，要进家属的记录）；\n"
                            + "他说「整盒吃完了/没了」走 finish_medicine_box；他说「以后不吃了」走 stop_medicine；\n"
                            + "他只是问「还剩多少」那是查药箱，走 query_medicine_box，不要动手改"),
            new ToolSpec(
                    "update_medicine_box",
                    "修改用户药箱里某盒药的用法：每次用量、服用频率、有效期、总数量（频率的改动从明天起生效）",
                    List.of("把阿司匹林改成一天两次", "降压药以后一次吃两片",
                            "小柴胡颗粒的有效期改到明年三月", "那盒药一共买了30片"),
                    updateMedicineBoxParameters(),
                    "参数 drugName 必填（用来定位是哪盒药）；"
                            + "dosage / frequency / expiryDate / totalQuantity 至少传一个。"
                            + "有效期的修改也走这里 —— 老人说「有效期改到…」「这药到几月过期」时**必须**用它，"
                            + "绝不套 mark_dose_taken（那是「记下这顿吃了」，跟改档案是两回事）。"
                            + "药名本身不能改：说错了要先把它从药箱里停掉再加正确的那盒"),
            new ToolSpec(
                    "finish_medicine_box",
                    "把药箱里某盒药标记为「吃完了」（剩余改成 0，药箱里就不再显示它，记录本身不删）",
                    List.of("降压药吃完了", "板蓝根喝光了", "那盒药没了"),
                    nameOnlyBoxParameters("吃完的那一盒药的名字，照老人说的写"),
                    "参数 drugName 必填（用来定位是哪盒药）。"
                            + "只在老人说整盒吃光/喝光/没有了时才用它；"
                            + "他只是说「这顿吃了」「刚吃过」应走 mark_dose_taken 记服药，不要搞混"),
            new ToolSpec(
                    MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME,
                    "把药箱里已经过期的那盒药从药箱里去掉（老人把过期的药扔掉了）。"
                            + "只动已过期的那几盒：他没扔的、还没过期的一盒都不动",
                    List.of("过期的阿司匹林我扔了", "那盒过期药丢掉不要了"),
                    nameOnlyBoxParameters("扔掉的那盒过期的药的名字，照老人说的写"),
                    "参数 drugName 必填（用来定位是哪盒药）。"
                            + "只在老人说的是「扔掉/丢掉/扔了/丢了」时才用它；"
                            + "他说的是「以后不吃了/不买了」（不是因为过期）走 stop_medicine；"
                            + "他说的是「吃完了/吃光了」走 finish_medicine_box，三件事不要搞混。"
                            + "那盒若其实还没过期，系统会拒掉并告诉他"),
            new ToolSpec(
                    MedicineBoxDraft.STOP_TOOL_NAME,
                    "把这个药从药箱里去掉，以后不再提醒他吃（老人说以后不吃了、不买了、停了）",
                    List.of("阿司匹林以后不吃了", "那个药不用了，别再提醒我", "这个药我停了"),
                    nameOnlyBoxParameters("以后不再吃的那种药的名字，照老人说的写"),
                    "参数 drugName 必填（用来定位是哪盒药）。"
                            + "只在老人明确说「以后不吃了/不买了/停了/不用了」时用它；"
                            + "他说的是「过期的扔了」走 discard_expired_medicine；"
                            + "他说的是「整盒吃光了」走 finish_medicine_box，三件事不要搞混"),
            new ToolSpec(
                    AlertAckService.ACK_ALERTS_TOOL_NAME,
                    "老人回应「有药过期了 / 有药快吃完了」这类提醒，说他知道了。"
                            + "把今天的过期药与缺药提醒整组记为已知晓，今天之内不再播报",
                    List.of("我知道了", "晓得了", "我听见了", "别再念了"),
                    Map.of("type", "object", "properties", Map.of(), "required", List.of()),
                    "这条只表示老人「听见了」，绝不等于他吃了药。"
                            + "老人说「我吃了」「刚吃过」走 mark_dose_taken，"
                            + "说「过期的扔了」走 discard_expired_medicine，说「以后不吃了」走 stop_medicine；"
                            + "只有在他明确回应提醒本身（知道了/听见了/明白了）时才用它。"
                            + "没有参数可传，也不要反问他要确认哪一条——他说这句的意思就是「今天别再念了」"),
            new ToolSpec(
                    AppModule.TOOL_NAME,
                    "带老人去某个功能页面。老人问某个功能在哪、是干什么的，"
                            + "或者他不认字、不知道该怎么操作时用它，把他带到那个页面上",
                    List.of("药箱管理在哪", "我不认识字，这药怎么加到药箱里", "用药日历怎么打开",
                            "怎么看药有没有过期", "我想看看我的血压记录", "健康记录在哪"),
                    openModuleParameters(),
                    "参数 module 只能从「" + AppModule.spokenChoices() + "」里选。"
                            + "老人说自己不认字、看不清、不会弄，而要做的是往药箱里记一盒药 → 选「识别药品」："
                            + "那一页拍张照片就能认出是什么药，不用他打字；"
                            + "「药箱管理」那一页要靠打字搜药名才能加，他办不到。"
                            + "老人说的事要靠某个页面才办得成、而他明显是想学怎么操作（「怎么弄」「在哪儿」），"
                            + "就用它把人带过去。"
                            + "⚠️ 血压血糖这三件事只差一个字，别弄混："
                            + "他说「我想看看血压」「我的血糖记录呢」「这几天的血压怎么样」是**想看**，"
                            + "选「健康记录」把他带过去；"
                            + "他说「我刚量了血压 150/95」「血糖 7.2，空腹的」是**报数**，"
                            + "走 record_vital_sign 替他记下来，不要用这个工具；"
                            + "他说「帮我记一下血压」「我量了血压」「血糖帮我记一下」是**要你记**，"
                            + "同样走 record_vital_sign（他还没报数，signType 填上、数值留空就行，"
                            + "系统会接着问他高压是多少）——他要的是把数记下来，"
                            + "不是想去看那个页面，别把他带到「健康记录」去。"
                            + "但他说的是「帮我加药」「帮我把这个记下来」是要你直接办，走 add_medicine_box，"
                            + "不要用这个工具——他问「怎么去」你要带路，他说「帮我办」你要动手，别搞混。"
                            + "他只是问某个药能不能吃、有什么副作用，那是知识问题，也不要用这个工具"),
            new ToolSpec(
                    DailyLessonAction.TOOL_NAME,
                    "替老人按「今日养生」卡片上的按钮：把今天的养生内容念给他听、接着往下念、给他换一篇、"
                            + "或者说一声不念了。",
                    List.of("念一下今日养生", "今天的养生内容讲的是什么", "把养生小知识念给我听",
                            "接着念", "不听了", "这个不想听，换一篇", "重新生成今日养生"),
                    DailyLessonAction.parameters(),
                    "参数 action 只能从「" + DailyLessonAction.spokenChoices() + "」里选。"
                            + "老人要让念这张卡片（他说「今日养生」「养生小知识」「今天讲的是什么」「读一下那个养生」；"
                            + "说「今日一课」「每日一课」「今天这一课」也是指它 —— 那是这张卡片以前的名字，"
                            + "他说错了名字也照样给他念）→ 播报；"
                            + "课文是按段念的，念完一段会问他「接着念下一段吗」，他答「接着」「继续」「往下念」"
                            + "也是要往下听 → 播报；"
                            + "他说「不听了」「别念了」「先不念了」→ 不听了；"
                            + "他要换一篇（「换一篇」「重新生成」「这个不想听」）→ 换一篇。"
                            + "这只是念一段文字、换一段文字，不用问他确认，直接办。"
                            + "他问的是养生内容里讲的那件事对不对、能不能照着做"
                            + "（比如「得了高血压是不是不能吃鸡蛋」），那是知识问题，不要用它 —— "
                            + "念一遍课文答不了这种问题"),
            new ToolSpec(
                    VitalToolHandler.RECORD_TOOL_NAME,
                    "记录老人自己测的血压或血糖数值（他说高压多少、低压多少，或者血糖多少）",
                    List.of("高压150低压95", "记一下血压", "量了血压150/95", "血糖6.8",
                            "测了血糖，饭后7.2", "帮我记一下今天的血压"),
                    VitalToolHandler.recordParameters(),
                    "老人报的数字照原样传，不要自己换算单位，也不要替他补他没说的项。"
                            + "血压要 systolic 和 diastolic 同时有才算完整 —— 他只说了高压就只传 systolic，"
                            + "**不要自己猜一个低压**（猜错了这份数据会一直错下去，他和医生都看不出来）；"
                            + "血糖同理。他说「一百五」这种只有一个数、听不出是血压还是血糖的，"
                            + "signType 也留空，让系统问他。"
                            + "血糖他说了「饭前/空腹」传 timing=fasting，说了「饭后」传 after_meal，"
                            + "没说就不要传。"
                            + "⚠️ 这与「我吃了」（mark_dose_taken，记的是吃药这件事）完全不同，不要搞混"),
            new ToolSpec(
                    VitalToolHandler.QUERY_TOOL_NAME,
                    "查老人最近的血压血糖记录，用来回答「我血压多少」「最近血糖怎么样」「这几天正常吗」",
                    List.of("我血压多少", "最近血糖怎么样", "这几天血压正常吗", "我昨天量的多少",
                            "我这周测的怎么样"),
                    VitalToolHandler.queryParameters(),
                    "days 不传默认查最近 7 天。回答时**只念最近一次的数值和结论**，"
                            + "再补一句与昨天或这一周的对比，不要念完整列表"
                            + "（老人听不完，念到第三条就忘了第一条）。"
                            + "返回里的 summary / advice / spokenText 已经写好了该怎么说，照着说就行，"
                            + "不要自己另算一遍高低"));

    /**
     * 「先认出是哪一盒」这类工具的参数：只要药名一项。
     * <p>
     * 三件药箱操作（吃完了 / 过期扔了 / 以后不吃了）的参数完全一样，
     * 只有 description 不同 —— 而那段 description 正是模型用来区分三者的依据，
     * 所以它是参数、不是常量。共用一份结构，免得三处的 {@code required} 写法慢慢走岔。
     */
    private static Map<String, Object> nameOnlyBoxParameters(String drugNameDescription) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string", "description", drugNameDescription));
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", props);
        parameters.put("required", List.of("drugName"));
        return parameters;
    }

    /**
     * {@code open_module} 的参数：只能从白名单里挑一个页面。
     * <p>
     * 用 JSON Schema 的 {@code enum} 把选择锁死，而不是写成自由字符串——
     * 模型自由发挥一个页面名出来，前端 {@code activeTab} 认不出，老人看到的就是一片白屏，
     * 而正是不认字、只能靠听的那位老人在看着屏幕。
     * <p>
     * 可选值就是 {@link AppModule}，所以「模型能去哪几页」和「前端有哪几页」
     * 不会有第二份清单需要同步。
     */
    private static Map<String, Object> openModuleParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("module", Map.of(
                "type", "string",
                "description", "要去哪个功能页面，只能从这几个里选：" + AppModule.spokenChoices(),
                "enum", AppModule.ids()));
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", props);
        parameters.put("required", List.of("module"));
        return parameters;
    }

    /** add_medicine_box 参数 JSON Schema */
    private static Map<String, Object> addMedicineBoxParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string",
                "description", "药品名称，照老人说的写，如「999感冒灵」。通用名/商品名/俗名都行"));
        props.put("totalQuantity", Map.of("type", "number",
                "description", "这盒药一共有多少。老人按散装量说的（「买了 30 片」「两袋」）就直接写这个数；"
                        + "他按盒/瓶说的（「买了两盒」）就写盒数，并把单位写进 totalQuantityUnit，"
                        + "系统会照药品库的一盒装量换算。"
                        + "他没说、或者说不清（「不知道」「记不住」）就不要填——"
                        + "这盒药照样要记进药箱，只是不做「是不是快吃完了」的检测。"
                        + "绝不能自己估一个数填上：估错了，缺药预警就会报假警报"));
        props.put("totalQuantityUnit", Map.of("type", "string",
                "description", "totalQuantity 的单位：「盒」「瓶」这类容器，或「片」「袋」「粒」这类散装量。"
                        + "老人没说单位就别传（系统按散装量处理）"));
        props.put("dosage", Map.of("type", "string",
                "description", "每次用量，如「1片」「半片」「5毫升」。老人没说就不要传"));
        // frequency 的词形必须照下面这 7 个说。为什么要在 schema 里点名（2026-09-23 实测）：
        // 模型原本会自创写法 —— 同一句「两天吃一次」它能写出「两天一次」「每两天一次」两种，
        // 落库前虽会再做一次归一化（normalizeFrequency），但**它自己写的确认句仍是那个自创词**
        // （实测确认语是「改成每两天一次吗」，而药箱里存的是「两天吃一次」）——
        // 老人听见的是一句、看见的是另一句。把这 7 个词形列给它，它照抄就两边一致了。
        props.put("frequency", Map.of("type", "string",
                "description", "服用频率，**必须**是这 7 个之一：每日一次、每日两次、每日三次、"
                        + "每日四次、睡前服用、两天吃一次、三天吃一次。"
                        + "（老人说「隔天吃」「两天吃一次」都填「两天吃一次」；"
                        + "说「三天吃一次」填「三天吃一次」。没有别的写法，不要自创。）"
                        + "老人没说就不要传"));
        props.put("durationDays", Map.of("type", "integer",
                "description", "要吃多少天（含今天）。老人说「吃一周」传 7、「三天」传 3；"
                        + "说「长期吃」或没提吃多久，就都不要传"));
        props.put("expiryDate", Map.of("type", "string",
                "description", "有效期，格式 yyyy-MM-dd。老人说得出「哪年哪月」时才传"
                        + "（「明年三月过期」→ 次年 03-31；「2027年5月」→ 2027-05-31，"
                        + "月份拿不到日就补该月最后一天）。"
                        + "他说「不知道」「看不清」或者一个字没提，就都不要传——"
                        + "留空只表示这一盒没有临期提醒，传一个编出来的日期会让他提前扔掉还能吃的药"));
        // required 里刻意不留 totalQuantity：留着它，模型为了凑齐参数会自己编一个
        // （常见是 30 或 1），那比空着坏得多——一个编出来的总量会让缺药预警算错天数。
        return Map.of("type", "object", "properties", props,
                "required", List.of("drugName"));
    }

    /** update_medicine_box 参数 JSON Schema */
    /** adjust_medicine_quantity 参数 JSON Schema：三种改法共用同一个工具 */
    private static Map<String, Object> adjustQuantityParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string",
                "description", "要改的那盒药的名称，用来在药箱里定位它"));
        props.put("mode", Map.of("type", "string",
                "enum", List.of(MedicineQuantityAdjust.MODE_DEDUCT, MedicineQuantityAdjust.MODE_SET,
                        MedicineQuantityAdjust.MODE_CLEAR),
                "description", "怎么改：老人说掉了/洒了/弄丢了几颗（他知道少了多少）→ deduct；"
                        + "他说自己数了还剩多少 → set；"
                        + "他说数不清/不知道还剩多少/没数 → clear"));
        props.put("amount", Map.of("type", "number",
                "description", "数量。deduct 是掉了多少，set 是现在还剩多少；clear 不用传"));
        return Map.of("type", "object", "properties", props,
                "required", List.of("drugName", "mode"));
    }

    private static Map<String, Object> updateMedicineBoxParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string",
                "description", "要改的那盒药的名称，用来在药箱里定位它"));
        props.put("dosage", Map.of("type", "string",
                "description", "改成每次吃多少，如「2片」。不改用量就别传"));
        props.put("frequency", Map.of("type", "string",
                "description", "改成怎么吃，**必须**是这 7 个之一：每日一次、每日两次、每日三次、"
                        + "每日四次、睡前服用、两天吃一次、三天吃一次。"
                        + "（老人说「隔天吃」「两天吃一次」都填「两天吃一次」；"
                        + "说「三天吃一次」填「三天吃一次」。没有别的写法，不要自创。）"
                        + "不改频率就别传"));
        props.put("durationDays", Map.of("type", "integer",
                "description", "改成还要吃多少天。老人没说吃多久就别传"));
        props.put("expiryDate", Map.of("type", "string",
                "description", "改成有效期，格式 yyyy-MM-dd。老人说得出「哪年哪月」时才传"
                        + "（「明年三月」→ 次年 03-31；「2027年5月」→ 2027-05-31，"
                        + "月份拿不到日就补该月最后一天）。"
                        + "他说「不知道」「看不清」或者一个字没提，就都不要传 —— "
                        + "编一个日期会让他提前扔掉还能吃的药"));
        props.put("totalQuantity", Map.of("type", "number",
                "description", "改成这盒药一共有多少。**只收散装量**（「一共30片」「两袋」→ 写 30 / 2）。"
                        + "他按盒/瓶说的（「买了两盒」）或说不清 → 不要传，回话里请他按片数/袋数说；"
                        + "绝不能自己估一个数填上：估错了，缺药预警就会报假警报"));
        props.put("totalQuantityUnit", Map.of("type", "string",
                "description", "totalQuantity 的单位，老人嘴里那个量词：「片」「袋」「粒」这类散装量，"
                        + "或「盒」「瓶」这类容器（写容器时系统会照药品库的一盒装量换算）。"
                        + "**能听出来就一定要传**：回话要念「一共 30 片」——少了单位，"
                        + "老人会追问「30 什么」。老人没说单位就别传"));
        return Map.of("type", "object", "properties", props,
                "required", List.of("drugName"));
    }

    /** create_reminder 参数 JSON Schema */
    private static Map<String, Object> createReminderParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("content", Map.of("type", "string",
                "description", "提醒要做的事，如「吃降压药」「去社区医院复诊」。只写事，"
                        + "不要带时间词，也不要把「每天」「晚饭后」这类词写进来"));
        props.put("delayMinutes", Map.of("type", "integer",
                "description", "距今多少分钟后提醒（老人说「1小时后」传 60，「半小时后」传 30，「20分钟后」传 20）。与 absoluteTime 二选一"));
        props.put("absoluteTime", Map.of("type", "string",
                "description", "具体的提醒时刻，格式 yyyy-MM-dd HH:mm（24 小时制）。老人说了具体钟点、或时间较远（明天/后天）时用这个。"
                        + "老人说的是口语时段（「晚饭后」「睡前」「早饭后」）时，按老人日常习惯换算成钟点："
                        + "早饭前 07:00、早饭后 08:00、上午 09:00、中午 12:00、午饭后 12:30、"
                        + "晚饭前 17:30、晚饭后 18:00、睡前 21:00"));
        props.put("repeat", Map.of("type", "string", "enum", List.of("none", "daily", "interval"),
                "description", "重复方式。老人说「每天」「天天」「每晚」「往后每天都」时传 daily；"
                        + "说「两天吃一次」「隔天一次」「隔一天一次」时传 interval 并令 intervalDays=2，"
                        + "说「三天吃一次」「隔两天一次」时传 interval 并令 intervalDays=3；"
                        + "只说某一次（「1小时后」「明天早上8点」）时不要传或传 none。"
                        + "除这三种之外不要自创词（「一周两次」不在这个范围内）"));
        props.put("intervalDays", Map.of("type", "integer",
                "description", "repeat=interval 时每几天响一次，只填 2 或 3（医生开的吃法只有这两种）。"
                        + "repeat 不是 interval 时不要传"));
        props.put("durationDays", Map.of("type", "integer",
                "description", "整个疗程要持续多少天（从第一次提醒那天算起），用于医生开的药这种疗程："
                        + "「吃一周」传 7、「三天」传 3、「半个月」传 15。"
                        + "只有 repeat 是 daily 或 interval 时才有意义；医生没说吃多久就先别传，系统会追问老人。"
                        + "注意它说的是「吃多久」，不是「隔几天吃一次」——后者是 intervalDays。"
                        + "老人说「一直吃」「长期」也不要传"));
        props.put("drugName", Map.of("type", "string",
                "description", "可选。这条提醒与吃药有关时传药名，便于老人端渲染成「用药提醒」"));
        return Map.of("type", "object", "properties", props, "required", List.of("content"));
    }

    /** cancel_reminder 参数 JSON Schema（reminderId 与 content 至少给一个，由工具内部校验） */
    private static Map<String, Object> cancelReminderParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("reminderId", Map.of("type", "integer",
                "description", "要取消的提醒ID，从 query_today_reminders 的结果里取"));
        props.put("content", Map.of("type", "string",
                "description", "提醒内容里的关键词，用于按内容匹配要取消哪一条"));
        return Map.of("type", "object", "properties", props, "required", List.of());
    }

    /** mark_dose_taken 参数 JSON Schema（两个参数都可省略：老人常说光秃秃的「我吃过了」） */
    private static Map<String, Object> markDoseTakenParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string",
                "description", "药品名称，通用名/商品名/俗名均可。老人没说清是哪种药时可省略"));
        props.put("timeSlot", Map.of("type", "string",
                "description", "可选，服药时段：morning（上午）/ noon（中午）/ evening（晚上）/ before_bed（睡前）。老人说了具体时段时才填"));
        return Map.of("type", "object", "properties", props, "required", List.of());
    }

    /** notify_guardian 参数 JSON Schema */
    private static Map<String, Object> notifyGuardianParameters() {
        Map<String, Object> msgProps = new LinkedHashMap<>();
        msgProps.put("message", Map.of("type", "string", "description", "要通知家属的内容（如「我今天头晕，有点不舒服」）"));
        return Map.of("type", "object", "properties", msgProps, "required", List.of("message"));
    }

    /**
     * 单药疗程（{@code create_drug_course}）参数 JSON Schema。
     * <p>
     * <b>四个时段槽只让模型填「他点明的顿」</b>（值 {@code yes}），没提到的顿一律留空——
     * 空 = 还没问过他，草稿会去问；替他填一个就是替他决定什么时候吃药，
     * 提醒会响在不对的时刻，而他不认字、不会改，只会把提醒关掉（{@code MedicationPlanDraft} 同款判据）。
     */
    private static Map<String, Object> createDrugCourseParameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drugName", Map.of("type", "string",
                "description", "药名，照老人说的写（用来定位药箱里是哪一盒）"));
        props.put(DrugCourseDraft.SLOT_START, Map.of("type", "string",
                "description", "从哪天开始吃，格式 yyyy-MM-dd。他没提从哪天起就不要传"));
        props.put(DrugCourseDraft.SLOT_END, Map.of("type", "string",
                "description", "吃到哪天，格式 yyyy-MM-dd；他说「一直吃/长期吃」就传 "
                        + DrugCourseDraft.FOREVER + "。他没说吃到哪天就不要传"));
        props.put(DrugCourseDraft.SLOT_FREQ, Map.of("type", "string",
                "description", "一天吃几次，用他说的词（如「每日两次」「两天吃一次」「睡前服用」）"));
        for (String slot : DrugCourseDraft.SLOTS) {
            props.put(slot, Map.of("type", "string", "enum", List.of(DrugCourseDraft.YES),
                    "description", "这一顿吃就填 yes（" + ReminderTimeResolver.slotLabel(slot)
                            + "）。他没提到的顿一律不要传"));
        }
        props.put(DrugCourseDraft.SLOT_DOSAGE, Map.of("type", "string",
                "description", "一次吃多少，如「一片」「5毫升」；他没说就不要传"));
        return Map.of("type", "object", "properties", props, "required", List.of("drugName"));
    }

    @Override
    public List<Map<String, Object>> getToolDefinitions() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolSpec spec : TOOL_SPECS) {
            // description = summary + 触发话术（单一真源，改 triggers 自动同步）
            String description = spec.getSummary() + "。用户说「" + spec.triggersText() + "」时调用";
            tools.add(tool(spec.getName(), description, spec.getParameters()));
        }
        return tools;
    }

    @Override
    public String buildToolGuidance() {
        StringBuilder guide = new StringBuilder();
        guide.append("\n工具能力：你可以调用系统工具帮老人真正办成事（不是假装答应）：\n");
        int i = 1;
        for (ToolSpec spec : TOOL_SPECS) {
            guide.append(i++).append(". 老人说「").append(spec.triggersText()).append("」 → 调用 ")
                    .append(spec.getName());
            if (!spec.getUsage().isEmpty()) {
                guide.append("（").append(spec.getUsage()).append("）");
            }
            guide.append("\n");
        }
        guide.append("调用工具后，把工具返回的结果用大白话告诉老人（如「您的药箱里有3种药：…」）。\n");
        return guide.toString();
    }

    private Map<String, Object> tool(String name, String description, Map<String, Object> parameters) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("description", description);
        function.put("parameters", parameters);
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "function");
        tool.put("function", function);
        return tool;
    }

    @Override
    public String execute(Long userId, String toolName, String argumentsJson) {
        try {
            switch (toolName == null ? "" : toolName) {
                case "query_medicine_box":
                    return queryMedicineBox(userId);
                case "create_medication_plan":
                    return createMedicationPlan(userId, argumentsJson);
                case DrugCourseDraft.TOOL:
                    return createDrugCourse(userId, argumentsJson);
                case "notify_guardian":
                    return notifyGuardian(userId, argumentsJson);
                case "create_reminder":
                    return createReminder(userId, argumentsJson);
                case "query_today_reminders":
                    return queryTodayReminders(userId);
                case "query_medication_plan":
                    return queryMedicationPlan(userId);
                case "cancel_reminder":
                    return cancelReminder(userId, argumentsJson);
                case "mark_dose_taken":
                    return markDoseTaken(userId, argumentsJson);
                case MedicineQuantityAdjust.TOOL_NAME:
                    return adjustMedicineQuantity(userId, argumentsJson);
                case "add_medicine_box":
                    return addMedicineBox(userId, argumentsJson);
                case "update_medicine_box":
                    return updateMedicineBox(userId, argumentsJson);
                case "finish_medicine_box":
                    return finishMedicineBox(userId, argumentsJson);
                case MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME:
                    return discardExpiredMedicine(userId, argumentsJson);
                case MedicineBoxDraft.STOP_TOOL_NAME:
                    return stopMedicine(userId, argumentsJson);
                case AlertAckService.ACK_ALERTS_TOOL_NAME:
                    return acknowledgeAlerts(userId);
                case AppModule.TOOL_NAME:
                    return openModule(argumentsJson);
                case DailyLessonAction.TOOL_NAME:
                    return dailyLessonAction(argumentsJson);
                case VitalToolHandler.RECORD_TOOL_NAME:
                    return vitalToolHandler.recordVitalSign(userId, argumentsJson);
                case VitalToolHandler.QUERY_TOOL_NAME:
                    return vitalToolHandler.queryVitalSigns(userId, argumentsJson);
                default:
                    return jsonResult(false, "未知工具: " + toolName);
            }
        } catch (Exception e) {
            logger.error("工具执行失败 - userId: {}, tool: {}, 错误: {}", userId, toolName, e.getMessage(), e);
            return jsonResult(false, "工具执行失败: " + e.getMessage());
        }
    }

    /**
     * 查药箱。
     * <p>
     * <b>「还有几天到期」「还能吃几天」这两个数由这里算好再递给模型</b>，
     * 不给它 expiryDate 让它自己减日期。实测过：今天 9-20、药 9-25 到期，
     * 模型自己算的结果是「没有快过期的药」——它不会做日期算术，
     * 而这两个数恰恰是老人最常问的（「有没有快过期的」「还能吃多久」）。
     * 「还能吃几天」复用缺药预警那套算法（同名合计 ÷ 日历反推的每日消耗），
     * 只是不加「只报不足 7 天」那道筛选，所以「还有一个多月」也答得出来。
     */
    private String queryMedicineBox(Long userId) {
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        if (box == null || box.isEmpty()) {
            return jsonResult(false, "药箱是空的，没有正在服用的药品");
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        Map<Long, Integer> daysLeftByDrug = new HashMap<>();
        try {
            for (MedicineShortageWarningDTO w : medicineBoxService.getStockDaysOverview(userId)) {
                if (w.getDrugId() != null && w.getRemainingDays() != null) {
                    daysLeftByDrug.put(w.getDrugId(), w.getRemainingDays());
                }
            }
        } catch (Exception e) {
            // 算不出来就只给药箱清单，两个天数字段缺席 —— 模型会说「没记清」，不会瞎编
            logger.warn("算剩余天数失败（本次只给药箱清单）- userId: {}, 错误: {}", userId, e.getMessage());
        }
        List<Map<String, Object>> drugs = new ArrayList<>();
        for (MedicineBoxResponse item : box) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("drugName", item.getDrugName());
            d.put("dosage", item.getDosage());
            d.put("frequency", item.getFrequency());
            d.put("remainingQuantity", item.getRemainingQuantity());
            d.put("expiryDate", item.getExpiryDate());
            // 距到期天数：负数 = 已经过期了，0 = 今天到期（今天还能吃最后一天）。
            // 有效期没填就不给这个字段 —— 不给比给一个「不知道」好，模型不会拿空值去算
            Integer daysUntilExpiry = daysUntil(item.getExpiryDate(), today);
            if (daysUntilExpiry != null) {
                d.put("daysUntilExpiry", daysUntilExpiry);
            }
            Integer daysLeft = item.getDrugId() == null ? null : daysLeftByDrug.get(item.getDrugId());
            if (daysLeft != null) {
                d.put("remainingDays", daysLeft);
            }
            drugs.add(d);
        }
        return jsonResult(true, "药箱查询成功", Map.of("count", drugs.size(), "drugs", drugs));
    }

    /** 距到期还有几天（负数=已过期）；有效期没填或格式不对返回 null，绝不猜 */
    private Integer daysUntil(String expiryDate, LocalDate today) {
        if (expiryDate == null || expiryDate.isBlank()) {
            return null;
        }
        try {
            return (int) java.time.temporal.ChronoUnit.DAYS.between(today, LocalDate.parse(expiryDate.trim()));
        } catch (Exception e) {
            logger.warn("有效期解析不出，不给距到期天数: {}", expiryDate);
            return null;
        }
    }

    /**
     * 安排今天的服药计划 —— 两条路，由 {@code scheduleMode} 决定走哪条（#3，2026-09-22）。
     *
     * <p><b>为什么原来那样是错的</b>：老版本拿到命令就直接按药盒上的「一天几次」铺开——
     * 药盒上写「一天三次」，系统就替他定成早中晚。可药盒那行字答不了「他一天到底什么时候吃」，
     * 他是按自己的节律吃的。替他定下的后果是提醒响在不对的时刻，而他不会去改，只会把提醒关掉。
     *
     * <p><b>两种排法</b>：
     * <ul>
     *   <li>{@link MedicationPlanDraft#MODE_BY_BOX}：照药盒上写好的用法排（原来的逻辑，按频率铺时段）；</li>
     *   <li>{@link MedicationPlanDraft#MODE_CUSTOM}：他自己一顿一顿说，每顿一个药名，由这里认盒排上。</li>
     * </ul>
     *
     * <p><b>排法没定就不许排</b>：这不是「缺个字段」，它决定的是「谁来做主」。
     * 语音链路里这一句会在确认与执行之前就问（见 {@code MedicationPlanDraft}）；
     * 走到这里还是空的，说明调用方绕过了那一层，如实说没排，绝不替他猜一个。
     */
    private String createMedicationPlan(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String mode = normalizePlanMode(textOf(args, MedicationPlanDraft.SLOT_MODE));
        if (mode.isEmpty()) {
            return jsonResult(false, "得先说清是照药盒上写好的用法排，还是您自己说早上吃什么、"
                    + "中午吃什么——我不替您定吃药的时间");
        }
        // 排到哪一天（2026-09-22 少爷实测）：老人说「帮我安排明天的」，老版本一律按今天办，
        // 回话还念「今天的吃药提醒」——他把哪一天说清了，系统却当作没听见。
        String when = MedicationPlanDraft.planDateChoice(textOf(args, MedicationPlanDraft.SLOT_PLAN_DATE));
        if (MedicationPlanDraft.PLAN_DATE_OUT_OF_RANGE.equals(when)) {
            // 后天 / 每天 / 一周这些办不了 —— 说清办不了，绝不悄悄按今天办。
            // 静默按今天办正是这次要修的那个毛病，只是换了日子而已
            return jsonResult(false, MedicationPlanDraft.outOfRangeMessage());
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate date = MedicationPlanDraft.PLAN_DATE_TOMORROW.equals(when)
                ? today.plusDays(1) : today;
        String day = MedicationPlanDraft.dayLabelOf(when);
        if (MedicationPlanDraft.MODE_BY_BOX.equals(mode)) {
            return createPlanFromBox(userId, date, day);
        }
        return createPlanBySpokenSlots(userId, args, date, day);
    }

    /**
     * 老人话里/模型给的排法，归一成两个枚举值；认不出返回空串（由上层如实说没排）。
     * <p>
     * 要吞下三套写法：schema 约定的英文（{@code byBox}/{@code custom}）、
     * 老人原话（「照药盒上写的」「我自己说」）、以及模型把原话直接填进来的情况 ——
     * 三种其实是一件事，分三处判就会有一处漏。
     */
    private static String normalizePlanMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String spoken = MedicationPlanDraft.modeChoice(raw);
        if (spoken != null) {
            return spoken;
        }
        if (MedicationPlanDraft.MODE_BY_BOX.equalsIgnoreCase(raw.trim())) {
            return MedicationPlanDraft.MODE_BY_BOX;
        }
        if (MedicationPlanDraft.MODE_CUSTOM.equalsIgnoreCase(raw.trim())) {
            return MedicationPlanDraft.MODE_CUSTOM;
        }
        return "";
    }

    /**
     * 照药盒上写好的用法排：按每盒的服用频率铺时段。
     *
     * <p><b>「照药盒排」不等于「无脑遍历药箱」</b>：这条路上有两个坑，
     * 加药箱那条路早就各堵了一道闸，这里当时漏了（2026-09-22 补）——
     * <ul>
     *   <li><b>药盒上没写怎么吃</b>（频率为空）：{@code inferTimeSlots(null)} 会回落成「早上+晚上」，
     *       于是替他编出了一个服用时间。<b>替他定吃药时间比不排更糟</b>——提醒会响在不对的时刻，
     *       而他不会去改，只会把提醒关掉。这类盒不排、当面说明。</li>
     *   <li><b>这盒没对上药品库</b>（drug_id 为空）：{@code medication_plan.drug_id} 是 NOT NULL 且带外键，
     *       插进去必抛异常；原来那句 try/catch 把它吞了，回话照样说「已生成」——
     *       老人听到的是"排好了"，日历上一条都没有。</li>
     * </ul>
     *
     * <p><b>幂等要说人话</b>：重复点一次不该说成「又排了一遍」。先读今天已排的「药+时段」，
     * 判重口径与 {@link PlanService#addBoxItemToMedicationPlan} 完全一致（只比 userId+drugId+日期+时段），
     * 否则会出现「我以为缺、它却跳过」——那就是"报了排上、其实没排"。
     */
    private String createPlanFromBox(Long userId, LocalDate date, String day) {
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        if (box == null || box.isEmpty()) {
            return jsonResult(false, "药箱是空的，没有可以安排计划的药品");
        }
        Set<String> scheduled = scheduledKeys(userId, date);
        List<String> added = new ArrayList<>();        // 这次新排上的
        List<String> already = new ArrayList<>();      // 那天本来就排好了的
        List<String> noUsage = new ArrayList<>();      // 药盒上没写怎么吃 → 不替他编
        List<String> unknownDrug = new ArrayList<>();  // 没对上药品库 → 排不进日历
        for (MedicineBoxResponse item : box) {
            if (item.getBoxItemId() == null) {
                continue;
            }
            String name = item.getDrugName() == null || item.getDrugName().isBlank()
                    ? "这一盒" : item.getDrugName();
            if (item.getFrequency() == null || item.getFrequency().isBlank()) {
                noUsage.add(name);
                continue;
            }
            if (item.getDrugId() == null) {
                unknownDrug.add(name);
                continue;
            }
            // 哪几顿优先读药箱上记着的（V20）：老人选过「中午+晚上」就照他选的排，
            // 别再拿「每日两次」去推断成「早上+晚上」——那是把他的选择冲掉
            List<String> slots = DrugBoxSlotParser.slotsOf(item.getTimeSlots(), item.getFrequency());
            boolean missing = slots.stream()
                    .anyMatch(slot -> !scheduled.contains(item.getDrugId() + "|" + slot));
            if (!missing) {
                already.add(name);
                continue;
            }
            try {
                planService.addBoxItemToMedicationPlan(userId, item.getBoxItemId(), slots, date);
                added.add(name);
            } catch (Exception e) {
                logger.warn("AI 照药盒排计划失败 - boxItemId: {}, 日期: {}, 错误: {}",
                        item.getBoxItemId(), date, e.getMessage());
                unknownDrug.add(name);
            }
        }
        String spoken = describeByBoxOutcome(added, already, noUsage, unknownDrug, day);
        // 一条都没排上（既没新排、也不是"本来就排好"）⇒ 如实说没办成，不许报 executed。
        if (added.isEmpty() && already.isEmpty()) {
            return jsonResult(false, spoken.isEmpty()
                    ? "药箱里的药都还没写怎么吃，我没法照药盒排" : spoken);
        }
        return planResult(userId, spoken, List.of(), date);
    }

    /**
     * 某一天已经排了哪些「药 + 时段」，键形如 {@code drugId|morning}。
     *
     * <p>判重口径必须与 {@link PlanService#addBoxItemToMedicationPlan} 一模一样
     * （userId + drugId + plan_date + time_slot，<b>不看 status</b>）——
     * 它那边是「有行就跳过」，我这边若多加了 status 过滤，就会算出一堆"缺的"，
     * 调过去却被跳过，最后报一个没排上的数。
     * <p>
     * <b>日期必须跟着走（2026-09-22）</b>：拿今天的键去判明天的重，明天明明一条都没有，
     * 却被算成"本来就排好了"，于是回话念「今天本来就排好了」——话错、事也没办。
     */
    private Set<String> scheduledKeys(Long userId, LocalDate date) {
        List<MedicationPlan> plans = planService.list(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getPlanDate, date));
        Set<String> keys = new LinkedHashSet<>();
        if (plans == null) {
            return keys;
        }
        for (MedicationPlan plan : plans) {
            if (plan.getDrugId() == null) {
                continue;
            }
            keys.add(plan.getDrugId() + "|" + plan.getTimeSlot());
        }
        return keys;
    }

    /**
     * 把「照药盒排」的结果分成四类说清楚：新排上的 / 本来就排好的 / 药盒没写用法的 / 系统还不认识的。
     * 后两类<b>都要当面说明为什么没排</b>——静默跳过会让他以为排上了。
     *
     * @param day 「今天」或「明天」，回话里说清是排到了哪一天
     */
    private String describeByBoxOutcome(List<String> added, List<String> already,
                                        List<String> noUsage, List<String> unknownDrug, String day) {
        List<String> parts = new ArrayList<>();
        if (!added.isEmpty()) {
            parts.add("已经照药盒上写好的用法，把" + day + "的排好了：" + String.join("、", added));
        }
        if (!already.isEmpty()) {
            parts.add("「" + String.join("」「", already) + "」" + day + "本来就排好了，不用再排");
        }
        if (!noUsage.isEmpty()) {
            parts.add("「" + String.join("」「", noUsage) + "」药盒上没写怎么吃，"
                    + "我不替您定什么时候吃——您说一声一次吃多少、什么时候吃，我再帮您排");
        }
        if (!unknownDrug.isEmpty()) {
            parts.add("「" + String.join("」「", unknownDrug) + "」这盒我还没认准是哪一种药，"
                    + "排不进日历——您重新加一次，我认准了就能帮您排");
        }
        return String.join("。", parts);
    }

    /**
     * 他自己一顿一顿说的排法：{@code morning/noon/evening/before_bed} 各一个药名，
     * 认到药箱里那一盒就把它排进那一顿。
     * <p>
     * <b>认不出来的药名不写库、要念出来</b>：他说的药如果不在药箱里，替他排一个「像的」
     * 比不排更坏——提醒会响在另一个药上。四顿一个都没认上就不算办成（返回失败）。
     */
    private String createPlanBySpokenSlots(Long userId, JsonNode args, LocalDate date, String day) {
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        if (box == null || box.isEmpty()) {
            return jsonResult(false, "药箱是空的，没有可以安排计划的药品");
        }
        List<String> arranged = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();
        for (String slot : MedicationPlanDraft.SLOTS) {
            String spoken = textOf(args, slot).trim();
            if (spoken.isEmpty() || MedicationPlanDraft.NO_DRUG.equalsIgnoreCase(spoken)) {
                continue;
            }
            MedicineBoxResponse target = firstBoxItemNamed(box, spoken);
            if (target == null) {
                unmatched.add(spoken);
                continue;
            }
            try {
                planService.addBoxItemToMedicationPlan(userId, target.getBoxItemId(),
                        List.of(slot), date);
                // 念回的是**他自己的说法**：他刚说完那两个字，听着最容易对上
                arranged.add(ReminderTimeResolver.slotLabel(slot) + spoken);
            } catch (Exception e) {
                logger.warn("AI 按老人说的时段排计划失败 - boxItemId: {}, 日期: {}, 错误: {}",
                        target.getBoxItemId(), date, e.getMessage());
                unmatched.add(spoken);
            }
        }
        if (arranged.isEmpty()) {
            String detail = unmatched.isEmpty()
                    ? "您一顿都没说吃什么"
                    : "「" + String.join("」「", unmatched) + "」我没在药箱里找到";
            return jsonResult(false, detail + "，所以一条提醒都没排。您先把它加进药箱，我再帮您排");
        }
        String message = "已经按您说的，把" + day + "的排好了：" + String.join("、", arranged);
        return planResult(userId, message, unmatched, date);
    }

    /**
     * 给<b>某一盒药</b>排一段日子（疗程）—— #49，2026-09-24。
     *
     * <p>与 {@link #createMedicationPlan} 的分工是<b>主语不同</b>：那个的主语是「哪一天」
     * （今天/明天，一天里好几盒药各吃什么），这个的主语是「哪一盒药」（一段区间 + 一天几顿）。
     * 两条路最后都落到同一张 {@code medication_plan} 表、同一个写入方法上，
     * 因为「老人哪天该吃哪顿」这件事在库里只有一张表在答 —— 分成两处存必然有一处先过期。
     *
     * <p><b>这一层的责任是"缺了关键项就别办"，不是"替他把缺的猜出来"</b>：
     * 五样（起日、止日、次数、哪几顿、用量）里的前四样缺一个，日历就铺不出他想要的样子，
     * 而铺错了他要好几天后才察觉得到（每天多响或少响一声，他不认字、不会改）。
     * 正常情况下追问层已经把它们问齐了（见 {@code DrugCourseDraft}），
     * 走到这里还缺着，说明有调用方绕过了那一层 —— 那就如实说没排，绝不补一个默认值。
     */
    private String createDrugCourse(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = textOf(args, "drugName");
        if (drugName.isBlank()) {
            return jsonResult(false, "得先说清是哪一盒药，我才好给您排");
        }
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        MedicineBoxResponse target = box == null ? null : firstBoxItemNamed(box, drugName);
        if (target == null) {
            return jsonResult(false, "「" + drugName + "」我没在药箱里找到，所以这个疗程没排。"
                    + "您先说一句「帮我加一盒" + drugName + "」，我再帮您排");
        }
        String displayName = DrugDisplayName.missing(target.getDrugName())
                ? drugName : target.getDrugName();

        // 「先备着 / 暂时不吃」：这不是"没办成"，是他改主意了 —— 如实收尾，
        // 绝不能走下面那条"没排成"的话，也绝不排
        if (DrugCourseDraft.DECLINE.equals(textOf(args, DrugCourseDraft.SLOT_START))) {
            return jsonResult(true, "好，那这个疗程我先不排。「" + displayName + "」还在药箱里放着，"
                    + "您想开始吃的时候跟我说一声「一天吃两次」这样的，我就给您排上");
        }

        // 「日历里本来就有它的安排，我不改」→ 一个字都不动，并把现值念一遍（少爷 2026-09-26）。
        // 这是他改主意"别动"，不是"别办"——所以走的是办成了的口气，绝不能落到下面那条"没排成"上。
        if (DrugCourseDraft.KEEP.equals(textOf(args, DrugCourseDraft.SLOT_START))) {
            Map<String, Object> keepArgs = objectMapper.convertValue(args, Map.class);
            return jsonResult(true, DrugCourseDraft.keepMessage(keepArgs));
        }

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate from = DrugCourseDraft.parseDate(textOf(args, DrugCourseDraft.SLOT_START));
        if (from == null) {
            return jsonResult(false, "我没听清「" + displayName + "」从哪天开始吃，所以这个疗程没排。"
                    + "您再说一遍哪天开始就行");
        }
        String endRaw = textOf(args, DrugCourseDraft.SLOT_END);
        boolean forever = DrugCourseDraft.FOREVER.equals(endRaw);
        LocalDate to = forever ? null : DrugCourseDraft.parseDate(endRaw);
        if (!forever && to == null) {
            return jsonResult(false, "我没听清「" + displayName + "」吃到哪天，所以这个疗程没排");
        }
        if (to != null && to.isBefore(from)) {
            return jsonResult(false, "「吃到」那个日子比「开始吃」还早，我怕记错了，先没排——您再说一遍");
        }

        String frequency = textOf(args, DrugCourseDraft.SLOT_FREQ);
        if (frequency.isBlank()) {
            return jsonResult(false, "我没记住「" + displayName + "」一天吃几次，所以这个疗程没排");
        }
        List<String> slots = new ArrayList<>();
        for (String slot : DrugCourseDraft.SLOTS) {
            if (DrugCourseDraft.YES.equals(textOf(args, slot))) {
                slots.add(slot);
            }
        }
        if (slots.isEmpty()) {
            // 时段为空时写入方法会直接 return（它那边"没选时段"是合法输入）——
            // 那就是老人听到"排好了"、日历上一条都没有。所以这里先拦下
            return jsonResult(false, "我没记住「" + displayName + "」一天是哪几顿吃，所以这个疗程没排");
        }
        String dosage = textOf(args, DrugCourseDraft.SLOT_DOSAGE);

        planService.addBoxItemToMedicationPlan(userId, target.getBoxItemId(), slots, from,
                forever ? null : to, frequency, dosage.isBlank() ? null : dosage, forever);
        logger.info("AI 排单药疗程 - userId: {}, boxItemId: {}, 药: {}, 区间: {} ~ {}, 频率: {}, 时段: {}, 用量: {}",
                userId, target.getBoxItemId(), displayName, from,
                forever ? "一直吃" : to, frequency, slots, dosage);

        return planResult(userId, courseSpoken(displayName, from, forever ? null : to, forever, frequency,
                slots, dosage), List.of(), from.isBefore(today) ? today : from);
    }

    /**
     * 排完疗程念给老人的那句。
     * <p>
     * 日子念成「9月25号，就是明天」——<b>具体日期 + 相对说法一起念</b>：
     * 老人口中说的一直是「明天」，而系统记的必须是某个日子，两个都念了他才核得准。
     */
    private static String courseSpoken(String displayName, LocalDate from, LocalDate to, boolean forever,
                                       String frequency, List<String> slots, String dosage) {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        StringBuilder sb = new StringBuilder();
        sb.append("已经给「").append(displayName).append("」排好了：从")
                .append(CourseDateParser.spoken(from, today)).append("起");
        if (forever) {
            sb.append("，一直吃");
        } else if (to != null) {
            sb.append("到").append(CourseDateParser.spoken(to, today));
        }
        sb.append("，按「").append(frequency).append("」");
        List<String> labels = new ArrayList<>();
        for (String slot : slots) {
            labels.add(ReminderTimeResolver.slotLabel(slot));
        }
        sb.append("——").append(String.join("、", labels));
        if (dosage != null && !dosage.isBlank()) {
            sb.append("，一次").append(dosage);
        }
        sb.append("。到点我就提醒您");
        return sb.toString();
    }

    /** 认盒的判据与其它工具同一份（{@link #sameDrug}）；同名多盒取列表里靠前的那盒，与服役制一致 */
    private MedicineBoxResponse firstBoxItemNamed(List<MedicineBoxResponse> box, String spoken) {
        for (MedicineBoxResponse item : box) {
            if (item.getBoxItemId() != null && sameDrug(spoken, item)) {
                return item;
            }
        }
        return null;
    }

    /**
     * 生成计划并把结果整理成回话。
     *
     * <p><b>只有排今天时才顺带把今日计划读回来（2026-09-22）</b>：{@code generateDailyPlan…}
     * 读的是<b>今天</b>那一份，拿它去回答一次「排明天」的请求，递给模型的会是今天的数据 ——
     * 模型很可能照着它念出「今天的药是……」这种话。明天那一趟只回话说果，
     * 计划本身在日历里，他明天打开就能看到。
     *
     * @param unmatched 没认出来的药名（为空表表示都排上了）
     * @param date      这一次排的是哪一天
     */
    private String planResult(Long userId, String message, List<String> unmatched, LocalDate date) {
        String spoken = message;
        if (unmatched != null && !unmatched.isEmpty()) {
            spoken = message + "。不过「" + String.join("」「", unmatched)
                    + "」我没在药箱里找到，那几顿还没排——您先把它加进药箱，我再帮您排";
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        if (!today.equals(date)) {
            // 明天这一趟：不读今日计划，只回话说果 + 带上排到哪天（前端照这个刷新/提示）
            return jsonResult(true, spoken, Map.of("planDate", date.toString(), "count", 0));
        }
        TodayPlanResponseDTO plan = planService.generateDailyPlanFromMedicineBox(userId);
        List<TodayPlanItemDTO> items = plan == null ? List.of() : plan.getItems();
        if (items == null || items.isEmpty()) {
            return jsonResult(false, "暂时无法生成今日用药计划，请先在用药日历中为药品选择服用时段");
        }
        List<Map<String, Object>> planItems = items.stream().map(item -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("drugName", item.getDrugName());
            m.put("timeSlotLabel", item.getTimeSlotLabel());
            m.put("dosageAtTime", item.getDosageAtTime());
            m.put("status", item.getStatus());
            return m;
        }).collect(Collectors.toList());
        return jsonResult(true, spoken, Map.of("count", planItems.size(), "plans", planItems));
    }

    /**
     * 按服用频率推断默认服药时段
     */
    /**
     * 频率 → 时段。真源在 {@link DrugBoxSlotParser#inferTimeSlots}：
     * 建计划和往药箱加药都要做这个映射，两处各写一份迟早分叉
     * （「睡前被排成早上」那个 bug 就出在这个映射上），所以这里只做转调。
     */
    private List<String> inferTimeSlots(String frequency) {
        return DrugBoxSlotParser.inferTimeSlots(frequency);
    }

    /**
     * 频率落库前先归一成**前端下拉框里的词形**。
     * <p>
     * 为什么必须这一步：模型填的频率是自由文本（给工具的 schema 只是个字符串），
     * 它会照自己的习惯写 —— 实测同一种意思它能写出「两天一次」「每两天一次」两种。
     * 药箱里于是出现一句下拉框里从来没有的写法，老人点开编辑框看到的就不是那 7 个选项之一。
     * <p>
     * 更要紧的是「隔几天吃一次」这个判据是<b>按词形</b>认的
     * （{@code DrugBoxSlotParser.intervalDaysOf}）：写法没归一，同一个意思就有可能被认成两种天数，
     * 于是这盒药有时按两天、有时按每天排。
     * <p>
     * 认不出来的保持原样（比如模型给了个英文缩写）：编一个不对的词形，比把原话留下来更糟。
     */
    private String normalizeFrequency(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String parsed = DrugBoxSlotParser.parseFrequency(raw.trim());
        return parsed != null ? parsed : raw.trim();
    }

    // ── 药箱写入：新增 / 修改（AI 操作药箱的唯一入口）────────────────────────
    //
    // 三条原则贯穿这一段：
    //   1. 只说老人说过的。除了药名和「一共多少」，其余字段缺了照收——
    //      用量/频率回答的是<b>怎么吃</b>，而怎么吃属于用药日历（日历行的
    //      dosage_at_time / time_slot 才是真源），家里备的药答不出「一次几片」非常正常。
    //   2. 说了怎么吃才排提醒。一个字都没说就只入箱，并且把「还没排提醒」说出来——
    //      替他排一个默认时段，等于替他决定什么时候吃什么药，比不排更糟。
    //   3. 「一共多少」拿不到散装量就留空。老人按盒说的能换算就换算，
    //      换算不出来宁可不写（见 resolveTotalQuantity），也别写一个会让预警误报的数。

    /**
     * 往药箱加一盒药；老人还说了怎么吃，就顺手排进用药日历。
     * <p>
     * 药名先去药品库查（模糊匹配）；查不到就让 AI 去药网补一份并落库（少爷提的问题 4）——
     * 目的是把药名写正确，写入的显示名也跟着药品库走。
     * <p>
     * <b>但补全不等于换药</b>：药网返回的名字必须和老人说的那个「一个包含另一个」才采用
     * （「999感冒灵」→「999感冒灵颗粒」是补全，「阿莫西林」→「头孢」是换药）。
     * 不满足就只能按老人说的名字原样记下，并且<b>不给排提醒</b>——
     * 排了也进不了日历（日历按 drug_id 找药，没有 id 的药根本显示不出来），
     * 与其让老人以为提醒排上了，不如把话说清楚。
     * <p>
     * <b>「记进药箱」与「排提醒」拆成两件事</b>（少爷 2026-09-18 拍板）：
     * 老人说「帮我加一盒 999 感冒灵」，他要的是「记下来」。医生开的药有用法、
     * 家里囤的药没有——用法不是药箱的事，是用药日历的事。所以这里没有用法就只入箱，
     * 并明说「还没排提醒」，他下次说一句「一天两次」就补上了。
     */
    @Override
    public Optional<Map<String, Object>> ambiguousDrugCandidates(String drugName) {
        if (drugName == null || drugName.isBlank()) {
            return Optional.empty();
        }
        // 只取「库内命中」那一半：searchDrugs + trustedCandidates 全是查询，一个字都不写。
        // <b>刻意不调 resolveDrugForBox</b>——它后面还有一步「库里没有就让 AI 去药网补全」，
        // 而那一步会把结果<b>落进 drug_base</b>。这里是确认之前的预检，
        // 若图省事直接调它，等于「老人还没点头，这盒药已经进了药品库」。
        List<DrugRef> inDb = trustedCandidates(drugName, drugService.searchDrugs(drugName));
        // 判据与工具内完全同源（同一个 trustedCandidates）：1 件=认得准、0 件=交给 AI 兜底、
        // 多件=认不准。认不准才反问，另两种都不该打扰老人。
        if (inDb.size() <= 1) {
            return Optional.empty();
        }
        logger.info("药名对应多件药，确认之前就转回问老人 - name: {}, 候选数: {}", drugName, inDb.size());
        return Optional.of(drugCandidates(inDb));
    }

    @Override
    public Optional<Map<String, Object>> drugCourseEntry(Long userId, String drugName) {
        if (userId == null || drugName == null || drugName.isBlank()) {
            return Optional.empty();
        }
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        MedicineBoxResponse target = box == null ? null : firstBoxItemNamed(box, drugName.trim());
        if (target == null) {
            return Optional.empty();
        }
        String spoken = drugName.trim();
        String displayName = DrugDisplayName.missing(target.getDrugName())
                ? spoken : target.getDrugName();
        // 判据只此一份（见 PlanService#hasUpcomingPendingPlan），这里一个字都不写
        boolean hasUpcoming = planService.hasUpcomingPendingPlan(userId, target.getDrugId(),
                target.getBoxItemId());

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("boxItemId", target.getBoxItemId());
        entry.put("spokenName", spoken);
        entry.put("displayName", displayName);
        entry.put("hasUpcomingPlan", hasUpcoming);
        entry.put("frequency", orEmpty(target.getFrequency()));
        entry.put("dosage", orEmpty(target.getDosage()));
        entry.put("startDate", orEmpty(target.getStartDate()));
        entry.put("endDate", orEmpty(target.getEndDate()));
        entry.put("timeSlots", orEmpty(target.getTimeSlots()));
        logger.info("疗程入口预检 - 说的: {}, 规范名: {}, 日历里还有安排: {}",
                spoken, displayName, hasUpcoming);
        return Optional.of(entry);
    }

    /** 药箱里「怎么吃」本来就允许空着，Map 值统一成空串，省得调用方处处判空 */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private String addMedicineBox(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        BigDecimal totalQuantity = decimalOf(args, "totalQuantity");
        String totalQuantityUnit = textOf(args, "totalQuantityUnit");
        String dosage = textOf(args, "dosage");
        String frequency = normalizeFrequency(textOf(args, "frequency"));
        Integer durationDays = intOf(args, "durationDays");
        String expiryDate = textOf(args, "expiryDate");

        List<String> missing = new ArrayList<>();
        Map<String, Object> provided = new LinkedHashMap<>();
        provided.put("drugName", drugName);
        provided.put("totalQuantity", totalQuantity);
        for (String slot : MedicineBoxDraft.missingToCreate(provided)) {
            missing.add(MedicineBoxDraft.label(slot));
        }
        if (!missing.isEmpty()) {
            return jsonResult(false, "还缺「" + String.join("、", missing) + "」，先问清楚老人再往药箱里记");
        }

        DrugResolution resolution = resolveDrugForBox(drugName);
        if (resolution.ambiguous()) {
            // 与 update_medicine_box 的 matchBoxItems 同一条原则：认不准就一条都不动，让老人说清。
            // 刻意不取第一条：搜索结果按创建时间倒序，取第一条等于「看谁新就用谁」
            return jsonResult(false, "药品库里有好几种名字相近的药，您说的是哪一种呀？",
                    drugCandidates(resolution.candidates()));
        }
        DrugRef drug = resolution.drug();
        if (inBox(userId, drug.drugId(), drug.displayName())) {
            // 老人嘴里说的（drugName）与屏幕上写的（drug.displayName()）常常对不上：
            // 他说「999感冒灵」这种俗名，屏幕写的是库里的「三九感冒灵」。只念屏幕名，
            // 他听到的是「我没说这个药啊」，于是再重复一遍、再被挡一次。
            // 两个名字都摆出来（与药箱详情「三九感冒灵（999感冒灵）」同一套写法，
            // 见 DrugDisplayName.aliasOf），他才能确认「说的就是这盒」。
            // 两个名字相同时不加括号，免得念成「X（就是您说的 X）」。
            String already = "药箱里已经有「" + drug.displayName() + "」";
            if (!DrugDisplayName.missing(drugName) && !drugName.equals(drug.displayName())) {
                already = "药箱里已经有「" + drug.displayName() + "」（就是您说的 " + drugName + "）";
            }
            return jsonResult(false, already + "了，不用再加一遍；要改用量的直接说改成怎么吃就行");
        }

        // 「一共多少」：老人按盒/瓶说的，要照药品库的一盒装量换算成散装量才算得出「还能吃几天」
        TotalQuantity quantity = resolveTotalQuantity(totalQuantity, totalQuantityUnit,
                drug.displayName());

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        AddMedicineRequest request = new AddMedicineRequest();
        request.setDrugId(drug.drugId());
        request.setDrugName(drug.displayName());
        request.setName(drug.displayName());
        // 没说就留 null，不写空串：「没答上来」与「等于空」在库里要分得开
        request.setDosage(dosage.isEmpty() ? null : dosage);
        request.setFrequency(frequency.isEmpty() ? null : frequency);
        request.setTotalQuantity(quantity.value());
        request.setNote(quantity.note());

        // 「要不要现在就开始吃」由老人的话决定（2026-09-24 少爷口径）。
        //
        //   · 他没说怎么吃 → 这多半是买回家先备着的药 → start_date / end_date 都留空。
        //     空 =「这盒还没安排」：0 点复制的检查4 看到 start_date 为 NULL 会直接跳过它
        //     （见 ScheduledTask），于是这盒药安安静静躺在药箱里，
        //     不会每天早上响一声、催他吃一盒他还没打算吃的药。
        //   · 他主动说了频率、或说了「吃 N 天」→ 说明买回来就要吃 → 从今天起算，
        //     并按他说的频率排进日历。
        //   · <b>他话里带了「先备着 / 暂时不吃」→ 只记进药箱，不排</b>（#50，2026-09-24 少爷拍板）。
        //     这一句说在<b>第一句</b>里（「帮我加一盒阿司匹林，一天两次，先备着不吃」），
        //     而模型照常规听见"一天两次"就填了频率 —— 只看频率就会排上，
        //     于是第二天早上的提醒响了，而他刚说完不吃。这一栏由 VoiceCommandService
        //     在派发前认出来塞进参数（值见 DrugCourseDraft#DECLINE_KEY）。
        //
        // 原先这里**无条件**写 startDate = 今天，等于系统替每一盒备用药宣布"从今天开吃"：
        // 老人只是记一下"家里囤了盒药"，第二天早上提醒就响了，而且他一句都没被告知。
        boolean declinedToStart = Boolean.TRUE.equals(args.path(DrugCourseDraft.DECLINE_KEY).asBoolean(false));
        boolean wantsToStart = !declinedToStart
                && (!frequency.isEmpty() || (durationDays != null && durationDays > 0));
        if (wantsToStart) {
            request.setStartDate(today.toString());
            if (durationDays != null && durationDays > 0) {
                // 吃 N 天 = 今天到第 N 天，所以是 plusDays(N-1)
                request.setEndDate(today.plusDays(durationDays - 1L).toString());
            }
        }
        // 有效期：老人说了就落库——它是「什么时候过期」这件事在系统里的唯一真源。
        //
        // 2026-09-21 改了这条注释原先的写法（原来写的是「有效期刻意不设：老人看不清小字，
        // 而编一个默认值会真的改变行为」）。**那半句依然成立，改的是前提**：
        // 有效期从这天起进了追问清单，老人是<b>被问过</b>才没有这一项的，不再是"我们没问他"。
        // 所以口径变成「他说了才写，说不出就留空」，而不是「一律不写」——
        // 前者是他答不出，后者是我们没问，两件事。
        LocalDate expiry = parseExpiryDate(expiryDate);
        request.setExpiryDate(expiry == null ? null : expiry.toString());

        // 两条「不排提醒」的路，理由不同：
        //   · 没有 drug_id —— 日历按 drug_id 找药，插进去也永远不显示；
        //   · 没说怎么吃 —— 用法归用药日历，替他编一个时段就是替他决定什么时候吃药；
        //   · 他说了先备着 —— 说了怎么吃也不算"现在要吃"（#50，见上）。
        boolean canSchedule = drug.drugId() != null && !frequency.isEmpty() && !declinedToStart;
        List<String> slots = canSchedule ? inferTimeSlots(frequency) : List.of();

        medicineBoxService.addMedicineWithPlan(userId, request, slots);
        logger.info("AI 往药箱加药成功 - userId: {}, drug: {}, drugId: {}, 总量: {}, 单位: {}, 时段: {}",
                userId, drug.displayName(), drug.drugId(), quantity.value(), quantity.unit(), slots);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("drugName", drug.displayName());
        // 药品库主键也回给前端：入箱后要拿它做冲突检测的「这条说的是不是我刚加的那盒」判据。
        // 显示名在两条链路上有两个写法（这里用通用名，药箱列表取俗名），拿名字做精确相等会认不出来
        // —— 认不出来的后果是那条冲突被**静默丢掉**，老人一句都听不到。id 只有一个写法。
        // null = 药品库里没有这药（下面那条分支会明说），此时前端只能退回按名字认。
        data.put("drugId", drug.drugId());
        data.put("dosage", dosage);
        data.put("frequency", frequency);
        data.put("totalQuantity", quantity.value());
        data.put("timeSlots", slots);
        data.put("expiryDate", expiry == null ? null : expiry.toString());

        // 两处要拼进回话的补充，三个分支共用：
        // ① 「一盒多少我没查到，所以总数先空着」——**必须说出来**（2026-09-21 加）。
        //    原先算不出总量时回话里只有量词那半句（quantity.spoken() 返回空串），
        //    老人听到的是「记到药箱里了」，会以为数量也记上了。
        // ② 有效期记成了哪年哪月——他是刚被问过才答的，得让他听到自己那句被怎么落下的。
        String caveat = quantity.caveat();
        String expiryPart = expiry == null ? "" : "，有效期记到" + spokenExpiry(expiry);

        if (drug.drugId() == null) {
            return jsonResult(true, "「" + drug.displayName() + "」我先记到药箱里了" + quantity.spoken()
                    + expiryPart + caveat
                    + "。不过这药在药品库里没查到，今天先没法给它排提醒，"
                    + "您让家里人对一下药盒上的名字，再跟我说一声就行", data);
        }
        // 他说了「先备着 / 暂时不吃」→ 说明了怎么吃也不排（#50）。
        // 这一句必须单独说，不能并到下面那条「药盒上没写怎么吃」里：
        // 那一条说的是"我们不知道该怎么吃"，这一条说的是"我们知道、但他说先不吃"——
        // 两件事的下一步完全不同（一个要他补一句吃法，一个要他哪天说"开始吃"）。
        if (declinedToStart) {
            String howPart = frequency.isEmpty() ? "" : "，怎么吃也记下了（" + frequency + "）";
            return jsonResult(true, "「" + drug.displayName() + "」我已经记到药箱里了" + quantity.spoken()
                    + expiryPart + caveat + howPart
                    + "，先不给您排提醒。等您想开始吃的时候，跟我说一句"
                    + "「这盒药从明天开始吃」，我就给您排上", data);
        }
        if (!canSchedule) {
            // 「记下了但没排提醒」必须说出来：老人以为排上了，直到该吃药的时候没响。
            // 「先当备用的放着」这半句 2026-09-24 才补得上：在这之前，药箱会被硬写上
            // 「从今天开始吃」，于是他嘴上听到的是"没排提醒"、库里写的却是"正在吃" ——
            // 两句话对不上，而下一句以库里那列为准（0 点复制、缺药预警都读它）。
            return jsonResult(true, "「" + drug.displayName() + "」我已经记到药箱里了" + quantity.spoken()
                    + expiryPart + caveat
                    + "，先当备用的放着，没给您排提醒。"
                    + "等您要开始吃的时候，跟我说一句「一天吃两次」这样的，我就给您排上", data);
        }
        String durationPart = (durationDays != null && durationDays > 0)
                ? "，先吃 " + durationDays + " 天" : "";
        // 只说频率、不读用量：老人可能压根没说一次吃多少（用法不是必填），
        // 念成「一次，每日两次」他听着就是个错句
        return jsonResult(true, "已经给「" + drug.displayName() + "」记到药箱里了" + quantity.spoken()
                + expiryPart + caveat
                + "，按「" + frequency + "」从今天起提醒您" + durationPart, data);
    }

    /**
     * 念给老人听的有效期：<b>只念到年月</b>。
     * <p>
     * 他答的就是年月（「明年三月」），「日」是我们按"有效期含该月最后一天"补出来的——
     * 把补出来的那个 31 念给他听，等于让他核对一个他从没说过、也无从核对的数字。
     */
    private static String spokenExpiry(LocalDate date) {
        return date.getYear() + "年" + date.getMonthValue() + "月";
    }

    /**
     * 有效期入参 → 日期。认不出就当"没说"（返回 null），绝不猜。
     * <p>
     * 三种写法都要接住：模型按 schema 给的是 {@code yyyy-MM-dd}；
     * 老人自己答的（走规则层追问那条路）是 {@code yyyy-MM} 或「明年三月」这种口语，
     * 由 {@link ExpiryDateParser} 收口。
     */
    private static LocalDate parseExpiryDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            return LocalDate.parse(text);
        } catch (Exception ignored) {
            // 不是完整日期，继续往下试
        }
        try {
            return YearMonth.parse(text).atEndOfMonth();
        } catch (Exception ignored) {
            // 不是年月，交给口语解析器
        }
        return ExpiryDateParser.parse(text, LocalDate.now(BUSINESS_ZONE));
    }

    /**
     * 「一共多少」→ 药箱里的散装总量（{@code user_medicine_box.total_quantity}）。
     * <p>
     * <b>为什么要换算而不能直接存：</b>药箱那个数和「一天吃多少」用同一把尺子算「还能吃几天」，
     * 所以它必须是<b>散装量</b>（片/袋/粒）。老人说的却是「盒」——容器。
     * 一盒装多少在药品库的规格里写着（{@code "10g*9袋"}），照它乘一下就行，
     * <b>不必再去问老人、也不必联网</b>。
     * <p>
     * <b>换不出来宁可不写</b>：把「2 盒」的 2 直接当总量存，用「一次 5 毫升」的用量去除，
     * 算出「还剩 0.2 天」，老人当天就会收到一条「药快没了」的假警报——
     * 比没有预警糟得多（同 {@link AddMedicineRequest#expiryDate} 那条原则）。
     * 所以这时总量留空（缺药预警自动跳过），只把他的原话记进备注，信息不丢。
     *
     * @param quantity          老人说的数
     * @param unit              那个数的单位（可能是「盒」，也可能是「片」）
     * @param drugDisplayName   药品库里的药名，用来取规格
     */
    private TotalQuantity resolveTotalQuantity(BigDecimal quantity, String unit, String drugDisplayName) {
        if (quantity == null || quantity.signum() <= 0) {
            // 他压根没说总量：不必解释，也没什么好念的
            return new TotalQuantity(null, null, null, null);
        }
        String spokenUnit = unit == null ? "" : unit;
        if (!DrugBoxSlotParser.isContainerWordUnit(spokenUnit)) {
            // 散装量（「30片」「两袋」）本身就是总量；连单位都没说时也按散装量收
            return new TotalQuantity(quantity, spokenUnit.isEmpty() ? null : spokenUnit, null, null);
        }
        PackageSize size = drugSpecLookup.packageSizeOf(drugDisplayName);
        if (size == null) {
            String heard = stripZeros(quantity) + spokenUnit;
            return new TotalQuantity(null, null,
                    "老人说买了" + heard + "，一盒装多少没查到，没算总量",
                    "您说的是" + heard + "，可这药一" + spokenUnit + "装多少我没查到，"
                            + "所以一共多少先空着——不影响提醒您吃药");
        }
        return new TotalQuantity(quantity.multiply(size.count()), size.unit(), null, null);
    }

    /**
     * 「一共多少」的换算结果：能算出散装量就给出值，只说得清容器数就只留一句备注。
     *
     * @param value               换算出来的散装量；算不出时为 null
     * @param unit                {@code value} 的单位
     * @param note                写进药箱备注的那句（老人的原话 + 为什么没算总量）
     * @param uncomputableSpeech  算不出总量时要<b>念给老人听</b>的那句；能算出来或他压根没说总量时为 null
     */
    private record TotalQuantity(BigDecimal value, String unit, String note, String uncomputableSpeech) {

        /**
         * 数与单位（「30袋」）。算不出总量时返回 {@code null} —— 调用方要能分清
         * 「没有数」和「数是 0」，前者不念、后者要念。
         * <p>
         * 单位拿不到时只给数：宁可他追问「30 什么」，也不要替他说一个他没说过的量词
         * （说了「片」而系统念「袋」，他会以为整条记录都记错了）。
         */
        String amount() {
            return value == null ? null : stripZeros(value) + (unit == null ? "" : unit);
        }

        /** 念给老人听的那半句（「，一共 18 袋」）。算不出总量时返回空串——不念一个不可靠的数 */
        String spoken() {
            String amount = amount();
            return amount == null ? "" : "，一共 " + amount;
        }

        /**
         * 算不出总量时要当面说出来的一句话；算得出（或他压根没说总量）时返回空串。
         * <p>
         * <b>为什么必须说出来（2026-09-21 修）</b>：老人报的是「一盒」，而这一盒装多少
         * 查不出来，于是总量只能留空。原先的回话里只有 {@link #spoken()} 那半句，
         * 它这时返回空串 —— 老人听到的是一句完整的「记到药箱里了」，自然会以为数量也记上了。
         * 少爷实测到的那个自相矛盾有一半就出在这里：<b>提问时引导他说「一盒」，
         * 执行时算不出来，却一个字都不提。</b>
         * <p>
         * <b>那句话里必须念他自己报的那个数</b>（2026-09-21 修）：这段文案原先把数量写死成
         * 「您说的是一盒」，而老人完全可能说的是「两瓶」「三包」——念成一个他没说过的数，
         * 他会以为系统把他的话听错了，接着就会怀疑别的字段也记错了。
         * 所以句子在 {@link #resolveTotalQuantity} 那边按他实际说的数与单位拼好再传进来。
         * <p>
         * {@code uncomputableSpeech} 只有容器量换算失败的情形才会非空；他压根没说总量时为空，
         * 那时不必解释（他自己知道没说）。
         */
        String caveat() {
            return uncomputableSpeech == null ? "" : "。" + uncomputableSpeech;
        }
    }

    private static String stripZeros(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /**
     * 改药箱里某盒药的用量或频率。
     * <p>
     * <b>药名本身改不了</b>：药名对应药品库里的一个身份，改名字等于换成另一种药。
     * 说错了要改，正确做法是先把那盒停掉再重新加——工具参数里没有药名以外的身份字段，
     * 从形状上就堵住了「把 A 药改成 B 药」这种事。
     * <p>
     * <b>新的用法从明天生效</b>：今天的计划行老人已经在看了，上午那顿甚至吃过了，
     * 改一次用法就把今天重排，等于抹掉他的服药记录。但明天的时段又是从最近几天的计划行
     * 复制出来的，所以频率变了必须把明天的行按新时段重建，否则「改了也没用」。
     */
    private String updateMedicineBox(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        String dosage = textOf(args, "dosage");
        String frequency = normalizeFrequency(textOf(args, "frequency"));
        Integer durationDays = intOf(args, "durationDays");
        String expiryRaw = textOf(args, "expiryDate");
        // 有效期只在格式真能解析时才认：模型偶尔写「2027年3月」这种，宁可不动它，
        // 也不要写进一个错的日期 —— 那会让老人提前扔掉还能吃的药。
        LocalDate expiry = parseDate(expiryRaw, null);
        // 总数只认正数；0 或负数没有意义，当成「没说」。刻意**不动 remaining**：
        // 「一共买了多少」是历史，跟「还剩多少」是两件事（后者走 adjust_quantity）。
        BigDecimal totalQuantity = decimalOf(args, "totalQuantity");
        if (totalQuantity != null && totalQuantity.signum() <= 0) {
            totalQuantity = null;
        }
        // 老人嘴里那个量词（「30片」的「片」、「两盒」的「盒」）。
        // 它有两个用处，都靠它才成立：① 容器词要照药品库的一盒装量换算成散装量；
        // ② 回话要念「一共 30 片」——从前只念「一共 30」，老人必然追问「30 什么」。
        String totalQuantityUnit = textOf(args, "totalQuantityUnit");

        if (drugName.isEmpty()) {
            return jsonResult(false, "得先说清是哪一盒药要改");
        }
        Map<String, Object> changeArgs = new LinkedHashMap<>();
        changeArgs.put("dosage", dosage);
        changeArgs.put("frequency", frequency);
        changeArgs.put("durationDays", durationDays);
        changeArgs.put("expiryDate", expiry != null ? expiry.toString() : null);
        changeArgs.put("totalQuantity", totalQuantity);
        if (MedicineBoxDraft.nothingToUpdate(changeArgs)) {
            return jsonResult(false, "要改成什么样还没说，是改用量的还是改次数的？");
        }

        List<MedicineBoxResponse> matched = matchBoxItems(userId, drugName);
        if (matched.isEmpty()) {
            return jsonResult(false, "药箱里没找到「" + drugName + "」，是不是要先把它加进药箱？");
        }
        if (matched.size() > 1) {
            // 与 mark_dose_taken 同一条原则：认不准就一条都不动，让老人说清
            List<Map<String, Object>> candidates = new ArrayList<>();
            for (MedicineBoxResponse item : matched) {
                Map<String, Object> option = new LinkedHashMap<>();
                option.put("boxItemId", item.getBoxItemId());
                option.put("drugName", item.getDrugName());
                option.put("dosage", item.getDosage());
                option.put("frequency", item.getFrequency());
                candidates.add(option);
            }
            return jsonResult(false, "药箱里有好几盒名字相近的药，您说的是哪一盒呀？", Map.of("candidates", candidates));
        }

        MedicineBoxResponse target = matched.get(0);
        UpdateMedicineRequest request = new UpdateMedicineRequest();
        if (!dosage.isEmpty()) {
            request.setDosage(dosage);
        }
        if (!frequency.isEmpty()) {
            request.setFrequency(frequency);
        }
        if (durationDays != null && durationDays > 0) {
            LocalDate start = parseDate(target.getStartDate(), LocalDate.now(BUSINESS_ZONE));
            request.setEndDate(start.plusDays(durationDays - 1L).toString());
        }
        if (expiry != null) {
            request.setExpiryDate(expiry.toString());
        }
        // 总量与单位在这一步才定得下来（要拿这一盒的药名去查药品库的一盒装量），
        // 所以换算与加药那条路共用同一份（见 resolveTotalQuantity）：容器词换成散装量、
        // 散装词直接用；换算不出来就**一个数都不写**——留空只会让缺药预警沉默，
        // 写个错数会让它误报（故不落库、当面说明）。
        TotalQuantity quantity = resolveTotalQuantity(totalQuantity, totalQuantityUnit,
                target.getDrugName());
        if (quantity.value() != null) {
            request.setTotalQuantity(quantity.value());
        }
        // 这一句只说了「买了两盒」、而这一盒装多少查不到 ⇒ 一个字都改不了（request 会是全空）。
        // 提前收口：带着全空请求去调更新，等于拿一条没有 SET 的 UPDATE 去撞 SQL，
        // 就算侥幸不报错，也是"报了成功其实没改"。
        boolean onlyTotal = dosage.isEmpty() && frequency.isEmpty()
                && durationDays == null && expiry == null;
        if (onlyTotal && quantity.value() == null) {
            return jsonResult(false, "「" + target.getDrugName() + "」的总数还没记下"
                    + quantity.caveat(), Map.of("boxItemId", target.getBoxItemId()));
        }

        // 只有频率变了才需要重排明天的时段；只改用量的话时段照旧。
        // 另外没有 drug_id 的药从来没进过日历，也没有明天可言，不必去排。
        List<String> slots = (frequency.isEmpty() || target.getDrugId() == null)
                ? List.of() : DrugBoxSlotParser.inferTimeSlots(frequency);

        medicineBoxService.updateMedicineWithPlan(userId, target.getBoxItemId(), request, slots);

        // 两条时间线互不联动：日历重排只管 medication_plan（用药日历）。
        // 老人之前让 AI 排的那条「每天提醒」活在 elder_reminder 里，不一起挪的话，
        // 他改完吃法到点仍然按老时段响 —— 说了「改晚上吃」却还在早上催，他会以为没改成功。
        int shiftedReminders = 0;
        if (!slots.isEmpty() && target.getDrugName() != null) {
            LocalTime newTime = ReminderTimeResolver.ofTimeSlot(slots.get(0));
            if (newTime != null) {
                shiftedReminders = elderReminderService.shiftDailyTimeForDrug(
                        userId, target.getDrugName(), newTime);
            }
        }
        logger.info("AI 改药箱成功 - userId: {}, boxItemId: {}, 用量: {}, 频率: {}, 明日时段: {}, 联动每日提醒: {} 条",
                userId, target.getBoxItemId(), dosage, frequency, slots, shiftedReminders);

        StringBuilder reply = new StringBuilder("已经把「").append(target.getDrugName()).append("」");
        List<String> changes = new ArrayList<>();
        if (!dosage.isEmpty()) {
            changes.add("改成一次" + dosage);
        }
        if (!frequency.isEmpty()) {
            changes.add("改成" + frequency);
        }
        if (durationDays != null && durationDays > 0) {
            changes.add("再吃 " + durationDays + " 天");
        }
        if (expiry != null) {
            changes.add("有效期改到 " + expiry.getYear() + "年" + expiry.getMonthValue()
                    + "月" + expiry.getDayOfMonth() + "日");
        }
        if (changes.isEmpty()) {
            // 这一次只动了总数：没有「改成…」的内容可填，单独起一个句子。
            // （换算不出来的情形已在上面提前返回，走不到这里。）
            reply.append("的总数记成一共 ").append(quantity.amount());
        } else {
            reply.append(String.join("，", changes));
            // 「，一共 30 袋」；没提总量时是空串。单位就靠这一句念出来
            reply.append(quantity.spoken());
        }
        if (!slots.isEmpty()) {
            reply.append("。今天的还按原来的提醒，从明天起按新的");
            if (shiftedReminders > 0) {
                reply.append("，您之前让我设的那个每天提醒也一起挪到")
                        .append(ReminderTimeResolver.slotLabel(slots.get(0))).append("了");
            }
        }
        return jsonResult(true, reply.toString(), Map.of("boxItemId", target.getBoxItemId()));
    }

    /**
     * 需要"确认前先看一眼药箱"的那几个工具：它们都要在话术里点名<b>是哪一盒</b>。
     * <p>
     * 加药不在其中 —— 那时药箱里还没有这一盒，没有"屏幕上的名字"可念。
     */
    private static final Set<String> BOX_CONFIRM_TOOLS = Set.of(
            MedicineBoxDraft.UPDATE_TOOL_NAME,
            MedicineQuantityAdjust.TOOL_NAME,
            MedicineBoxDraft.FINISH_TOOL_NAME,
            MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME,
            MedicineBoxDraft.STOP_TOOL_NAME);

    /**
     * 确认话术要念"算出来的数""是哪一盒"时，先只读地去库里看一眼。
     * <p>
     * 补三样东西：
     * <ol>
     *   <li>{@code boxItemId} —— 确认时念的是哪一盒，老人点头后改的就必须还是那一盒
     *       （同名多盒时"念 A 改 B"他根本听不出来）；</li>
     *   <li>{@code boxDisplayName} + {@code spokenDrugName} —— 屏幕上那个名字与他嘴里那个名字。
     *       两个不一样时要<b>都念</b>（见 {@code WriteActionPolicy#boxNameForConfirm}）；</li>
     *   <li>改剩余量特有的 {@code currentRemaining} / {@code dosageUnit}（要念「原来剩 20，掉 3，还剩 17」）。</li>
     * </ol>
     * 全程只读，真正写库仍在老人点头之后。
     */
    @Override
    public Map<String, Object> enrichForConfirmation(Long userId, String toolName,
                                                     Map<String, Object> arguments) {
        // 销账是另一类补参：它要的不是"哪一盒"，而是"哪一顿"（#1，2026-09-22 少爷加的保险）。
        // 单独一条支线，判据不混进下面那份药箱清单里
        if (MARK_DOSE_TAKEN_TOOL.equals(toolName)) {
            return enrichMarkDoseTaken(userId, arguments);
        }
        if (arguments == null || arguments.isEmpty()) {
            return arguments;
        }
        // 加药也要补「一共多少」的单位，但它**不在**下面那份名单里：那时药箱里还没有这一盒，
        // 没有"屏幕上那个名字"可念（见 BOX_CONFIRM_TOOLS 那段说明）。只补总数这一项。
        if (MedicineBoxDraft.TOOL_NAME.equals(toolName)) {
            Object spokenName = arguments.get("drugName");
            return withSpokenTotalQuantity(arguments,
                    spokenName == null ? "" : String.valueOf(spokenName).trim());
        }
        if (!BOX_CONFIRM_TOOLS.contains(toolName)) {
            return arguments;
        }
        String drugName = String.valueOf(arguments.getOrDefault("drugName", "")).trim();
        if (drugName.isEmpty()) {
            // 药名都没抽到，钉不了是哪一盒；但「一共多少」照样念得清楚，别连它一起丢
            return withSpokenTotalQuantity(arguments, "");
        }
        MedicineBoxResponse target;
        try {
            // 改用法/吃完了/扔了/不吃了：认不准（好几盒）时**一条都不挑**，让工具自己去反问，
            // 这里只补"唯一认得出"的那一盒；改剩余量沿用它的服役制（见 resolveQuantityTarget）。
            target = MedicineQuantityAdjust.TOOL_NAME.equals(toolName)
                    ? resolveQuantityTarget(userId, drugName, null)
                    : singleBoxOrNull(userId, drugName);
        } catch (Exception e) {
            // 定位失败不该把这件事卡死在确认之前——照原样往下走，由工具自己去报错
            logger.warn("确认前定位药箱条目失败，话术不补药名 - userId: {}, tool: {}, 药名: {}",
                    userId, toolName, drugName);
            return withSpokenTotalQuantity(arguments, drugName);
        }
        if (target == null) {
            return withSpokenTotalQuantity(arguments, drugName);
        }
        // 「一共多少」按**屏幕上这盒药的药名**去查一盒装量：执行时用的正是 target.getDrugName()
        // （见 updateMedicineBox），这边跟着它才能念出与落库同一个数
        String specName = target.getDrugName() == null || target.getDrugName().isBlank()
                ? drugName : target.getDrugName();
        Map<String, Object> enriched = new LinkedHashMap<>(
                withSpokenTotalQuantity(arguments, specName));
        enriched.put("boxItemId", target.getBoxItemId());
        enriched.put("spokenDrugName", cleanSpokenName(drugName));
        // 药箱里的显示名可能与他说的写法不同（俗名 vs 商品名），两个都带上，由话术决定怎么念
        if (target.getDrugName() != null && !target.getDrugName().isBlank()) {
            enriched.put("boxDisplayName", target.getDrugName());
        }
        if (!MedicineQuantityAdjust.TOOL_NAME.equals(toolName)) {
            return enriched;
        }
        if (target.getRemainingQuantity() != null) {
            enriched.put("currentRemaining", target.getRemainingQuantity().stripTrailingZeros().toPlainString());
        }
        // 改剩余量的话术以屏幕名打头（沿用原来的行为），别名由话术层补在括号里
        if (target.getDrugName() != null && !target.getDrugName().isBlank()) {
            enriched.put("drugName", target.getDrugName());
        }
        // 「掉了 3 片」比「掉了 3」好认：单位从这盒药的用量里取（「1片」→「片」），
        // 取不到就光念数字——总好过替他编一个单位
        String unit = unitOf(target.getDosage());
        if (!unit.isEmpty()) {
            enriched.put("dosageUnit", unit);
        }
        return enriched;
    }

    /**
     * 销账（{@code mark_dose_taken}）在确认前把「要销的是哪几条」补成念得出来的一句话。
     * <p>
     * <b>为什么要有它（2026-09-22 少爷加的保险，2026-09-24 按新口径改写）</b>：
     * 老人说一句「我吃了」，系统就把某一顿销了账 —— 而确认句里若<b>没有任何字提到是哪一顿</b>，
     * 他听不出系统记的是早上那次还是晚上那次，销错了也无从发现。
     * 所以确认前要念一句：「您是让我记下『阿司匹林肠溶片（早上）』已经吃过了吗？」
     * <p>
     * <b>改成读 id 而不是"再去猜一遍"</b>：要销的哪几条在编排器那一侧就按屏幕上下文定死了
     * （{@code planIds} / {@code reminderIds}）。这里若还照旧去"今天全天里按药名找一遍"，
     * 就会出现<b>念的是 A、写的是 B</b> 的分叉 —— 而这正是这轮改动要消灭的那个形状。
     * 现在念的就是待确认参数里那几张 id 反查出来的名字，老人点头后写掉的必然是同一批。
     * <p>
     * <b>只读、只多一个键</b>：不改 {@code planIds} / {@code reminderIds} 本身
     * （那一份参数会被原样存进待确认，老人点头后交给工具落库）。查不动时一个字都不补，
     * 让话术退回"记下已经吃过了吗"这半句：少念一个名字，好过念错一个。
     */
    private Map<String, Object> enrichMarkDoseTaken(Long userId, Map<String, Object> arguments) {
        if (arguments == null) {
            return arguments;
        }
        // 要销的是哪几条，编排器在确认之前已经钉进参数了（planIds / reminderIds，
        // 来源是屏幕上那几行 —— 见 AiToolService#recordableDoseRows）。
        // 这里只把它们反查成"念得出来的一句话"，供确认句念给老人核对。
        List<String> labels = new ArrayList<>();
        try {
            for (Long planId : TookMedicineSlotDraft.idsOf(arguments, TookMedicineSlotDraft.PLAN_IDS)) {
                MedicationPlan plan = planService.getById(planId);
                if (plan != null && userId.equals(plan.getUserId())) {
                    labels.add(planLabel(plan));
                }
            }
            for (Long reminderId : TookMedicineSlotDraft.idsOf(arguments, TookMedicineSlotDraft.REMINDER_IDS)) {
                ElderReminder reminder = elderReminderService.findById(userId, reminderId);
                if (reminder != null) {
                    labels.add(reminder.getContent());
                }
            }
        } catch (Exception e) {
            // 查不动就不补：照原样往下走，由工具自己去报错，别把这件事卡死在确认之前。
            // 少念一个名字而已 —— 确认句还有"记下已经吃过了"这半句兜着
            logger.warn("确认前补销账话术失败 - userId: {}, 错误: {}", userId, e.getMessage());
            return arguments;
        }
        if (labels.isEmpty()) {
            return arguments;
        }
        // 键名放 WriteActionPolicy 是为了"念"与"算"两边只认一份（同 SPOKEN_TOTAL_KEY 那条理由）
        Map<String, Object> enriched = new LinkedHashMap<>(arguments);
        enriched.put(WriteActionPolicy.SPOKEN_DOSES, labels);
        return enriched;
    }

    /** 销账的工具名；与 {@code WriteActionPolicy} 认的是同一个 */
    private static final String MARK_DOSE_TAKEN_TOOL = "mark_dose_taken";

    /**
     * 确认话术前把「一共多少」补成**数与单位**（「30片」「18袋」），放 {@link WriteActionPolicy#SPOKEN_TOTAL_KEY}。
     * <p>
     * <b>为什么要有它（2026-09-22 少爷加）</b>：确认句从前只念裸数（「改成一共 30」），
     * 而执行回话里带着单位（「一共 30片」）——同一件事两处说法不一样，他会以为数被改过；
     * 更要紧的是他说的可能是「两盒」，念成「一共 2」等于把一个对不上的数摆在他面前让他点头。
     * <p>
     * <b>用的是执行时那一份换算</b>：调的就是 {@link #resolveTotalQuantity}，药名也用执行时那个
     * （容器词要照药品库的一盒装量乘）⇒ 念的和写的不会分叉。
     * <p>
     * <b>只读、只多一个键</b>：不改原有的 {@code totalQuantity}/{@code totalQuantityUnit}——
     * 这份参数会被原样存进待确认、老人点头后交给工具落库，改它就是改落库的值。
     * 换算不出来（按盒说的、而一盒装多少没查到）时一个字都不补，让话术退回裸数：
     * 裸数含糊，但绝不替他编一个单位（同 {@code TotalQuantity.amount()} 那条原则）。
     *
     * @param drugNameHint 查一盒装量用的药名（改药箱传屏幕上那个名字，加药传他说的名字）
     */
    private Map<String, Object> withSpokenTotalQuantity(Map<String, Object> arguments, String drugNameHint) {
        BigDecimal quantity = decimalValue(arguments.get("totalQuantity"));
        if (quantity == null || quantity.signum() <= 0) {
            return arguments;
        }
        Object rawUnit = arguments.get("totalQuantityUnit");
        String unit = rawUnit == null ? "" : String.valueOf(rawUnit).trim();
        String spoken = resolveTotalQuantity(quantity, unit, drugNameHint).amount();
        if (spoken == null) {
            return arguments;
        }
        Map<String, Object> copy = new LinkedHashMap<>(arguments);
        copy.put(WriteActionPolicy.SPOKEN_TOTAL_KEY, spoken);
        return copy;
    }

    /** 取参数里的数值（模型可能给数字，也可能给字符串，如 {@code "30"}）；缺失或非法返回 null */
    private static BigDecimal decimalValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof BigDecimal value) {
            return value;
        }
        if (raw instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        try {
            String text = String.valueOf(raw).trim();
            return text.isEmpty() ? null : new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 「今天这顿还需要服」的状态白名单，见 {@link #matchTodayDoses} 的说明。
     * <p>
     * 只收两档：
     * <ul>
     *   <li>{@code PENDING} —— 还没吃；</li>
     *   <li>{@code MISSED} —— 过了点还没记，他可能正是来说「我补吃了」。</li>
     * </ul>
     * 已服用（{@code TAKEN} / {@code COMPLETED}）、已取消（{@code CANCELLED}，缺药取消的那顿）、
     * 已跳过（{@code SKIPPED}）一律不在内 —— 那些顿已经"不再需要服"了，
     * 把它们列进候选会让老人被问"已经做完的事"，甚至销到一条早被取消的顿上。
     */
    private static final List<String> DOSE_STILL_DUE_STATUSES = List.of(
            MedicationPlan.Status.PENDING.getCode(),
            MedicationPlan.Status.MISSED.getCode());

    /**
     * 销账落到"没有一条可销"时的那句兜底话。
     * <p>
     * <b>什么时候会念到它</b>：编排器那边已经按屏幕上下文分流过了（无窗走"答非所问"、
     * 过了这顿走漏服那一句），所以这里只兜两种更难堪的情形 —— 老人点头那几秒里
     * 那一条被别的请求销掉了，或者工具被别处直接调用、参数里根本没带 id。
     * <p>
     * <b>措辞的两条硬要求</b>：一要有明确否定（不能让他以为记上了，那比明说没记更糟），
     * 二要不提"系统""数据库"这些词（老人听不懂，只会觉得东西坏了）。
     * 所以是「这条没记上，您再说一次」而不是「没有找到待服用的用药计划」。
     */
    private static final String NOTHING_RECORDABLE_REPLY = "这条我没记上，您再跟我说一次好吗";

    /**
     * 按名字找出<b>唯一</b>的那一盒；一盒都没认出来、或认出来好几盒，都返回 {@code null}。
     * <p>
     * "好几盒"刻意不挑：这些工具改的是药箱本身（撤盒 / 改用法），挑错了要恢复很麻烦，
     * 所以宁可让话术少念一个名字，也不能在确认之前就替他挑一盒
     * （挑盒只发生在改剩余量那条路上，见 {@link #resolveQuantityTarget}）。
     */
    private MedicineBoxResponse singleBoxOrNull(Long userId, String drugName) {
        List<MedicineBoxResponse> matched = matchBoxItems(userId, drugName);
        return matched.size() == 1 ? matched.get(0) : null;
    }

    /** 用量文本里的单位：「1片」→「片」。取不到返回空，不猜 */
    private String unitOf(String dosage) {
        if (dosage == null || dosage.isBlank()) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([0-9]+\\.?[0-9]*)\\s*(\\S+)$").matcher(dosage.trim());
        return m.find() ? m.group(2) : "";
    }

    /**
     * 改药箱里某一盒药「还剩多少」。
     * <p>
     * 三种说法在老人嘴里是三件事，库里是同一个字段，所以收敛成一个工具 + 一个服务出口
     * （{@code MedicineBoxService#adjustRemainingQuantity}），判据只有一份。
     * <p>
     * <b>为什么"掉了几颗"不能走「记服药」那套</b>：记服药会写进食药记录、进家属周报，
     * 而掉在地上根本没吃——记进去就是给家属一条假记录（与「我知道了 ≠ 我吃了」同一条取向）。
     */
    private String adjustMedicineQuantity(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        String mode = textOf(args, "mode");
        if (drugName.isEmpty()) {
            return jsonResult(false, "得先说清是哪一盒药");
        }
        if (mode.isEmpty()) {
            return jsonResult(false, "得说清是掉了多少、还是现在还剩多少、还是数不清");
        }
        BigDecimal amount = decimalOf(args, "amount");
        if (!MedicineQuantityAdjust.MODE_CLEAR.equals(mode) && (amount == null || amount.signum() <= 0)) {
            return jsonResult(false, "得说清是多少");
        }

        MedicineBoxResponse target = resolveQuantityTarget(userId, drugName, args);
        if (target == null) {
            return jsonResult(false, "药箱里没找到「" + drugName + "」，是不是还没加进药箱？");
        }

        MedicineQuantityAdjust adjust = switch (mode) {
            case MedicineQuantityAdjust.MODE_DEDUCT -> MedicineQuantityAdjust.deduct(amount);
            case MedicineQuantityAdjust.MODE_SET -> MedicineQuantityAdjust.set(amount);
            case MedicineQuantityAdjust.MODE_CLEAR -> MedicineQuantityAdjust.clear();
            default -> null;
        };
        if (adjust == null) {
            return jsonResult(false, "没说清是掉了多少、还是现在还剩多少、还是数不清");
        }

        BigDecimal after;
        try {
            after = medicineBoxService.adjustRemainingQuantity(userId, target.getBoxItemId(), adjust);
        } catch (BusinessException e) {
            // 「原来剩多少没记清，减不了」这类要原话念回去，让他能接下一句
            return jsonResult(false, e.getMessage());
        }

        String name = target.getDrugName();
        String unit = unitOf(target.getDosage());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("boxItemId", target.getBoxItemId());
        data.put("remainingQuantity", after);
        if (adjust.isDeduct()) {
            logger.info("AI 减药品数量 - userId: {}, boxItemId: {}, 减 {}, 剩 {}",
                    userId, target.getBoxItemId(), amount, after);
            if (after != null && after.signum() <= 0) {
                return jsonResult(true, "「" + name + "」掉了 " + plain(amount) + unit + "，这下就空了，"
                        + "药箱里不再显示它。您要是还有一盒，记得跟我说一声。", data);
            }
            return jsonResult(true, "「" + name + "」掉了 " + plain(amount) + unit + "，现在还剩 "
                    + plain(after) + unit + "。", data);
        }
        if (adjust.isSet()) {
            logger.info("AI 改药品数量 - userId: {}, boxItemId: {}, 改成 {}",
                    userId, target.getBoxItemId(), amount);
            return jsonResult(true, "「" + name + "」我记成还剩 " + plain(after) + unit + "。", data);
        }
        logger.info("AI 清空药品数量 - userId: {}, boxItemId: {}", userId, target.getBoxItemId());
        // 代价要明说：不是"记下了"三个字——他得知道自己换来的是什么
        return jsonResult(true, "「" + name + "」还剩多少我记成「没记清」了。"
                + "这样我就不再提醒您还剩多少、什么时候该买了；过期的提醒还是照常。", data);
    }

    /** 药箱里那一盒：确认阶段钉住的优先，同名多盒时改"正在吃的那一盒" */
    private MedicineBoxResponse resolveQuantityTarget(Long userId, String drugName, JsonNode args) {
        // 确认话术里念的是"那一盒"，执行时就必须还是那一盒——参数里带了 id 就直接用，
        // 免得同名多盒时"念的是 A 盒、改的却是 B 盒"（数字念错他听不出来，改错盒子更听不出来）
        long pinned = args == null ? 0L : args.path("boxItemId").asLong(0L);
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        if (pinned > 0) {
            for (MedicineBoxResponse item : box) {
                if (item.getBoxItemId() != null && item.getBoxItemId() == pinned) {
                    return item;
                }
            }
        }
        List<MedicineBoxResponse> matched = new ArrayList<>();
        for (MedicineBoxResponse item : box) {
            // 判据与 matchBoxItems 同一份：他报商品名「999感冒灵」也要认到显示为「三九感冒灵」的那盒，
            // 否则同一句话在"改用法"上有反应、在"改剩余量"上就回"没找到"
            if (sameDrug(drugName, item)) {
                matched.add(item);
            }
        }
        if (matched.isEmpty()) {
            return null;
        }
        if (matched.size() == 1) {
            return matched.get(0);
        }
        // 同名好几盒：改他正在吃的那一盒（服役制——最早开封的那盒上岗），**不追问**。
        // 与「吃完了」「扔了」不同：那两件改错了要恢复很麻烦，所以那里必须问清是哪一盒；
        // 数量错了他说一句就能再改回来，而且下面还要把药名和数量念给他核对。
        MedicineBoxResponse serving = matched.get(0);
        for (MedicineBoxResponse item : matched) {
            if (openedEarlier(item, serving)) {
                serving = item;
            }
        }
        return serving;
    }

    /** 谁开封更早：先看 start_date（没填的算最晚），再看 id。与「服役制」同一把尺子 */
    private boolean openedEarlier(MedicineBoxResponse candidate, MedicineBoxResponse current) {
        String a = candidate.getStartDate() == null ? "9999-12-31" : candidate.getStartDate();
        String b = current.getStartDate() == null ? "9999-12-31" : current.getStartDate();
        if (!a.equals(b)) {
            return a.compareTo(b) < 0;
        }
        long ia = candidate.getBoxItemId() == null ? Long.MAX_VALUE : candidate.getBoxItemId();
        long ib = current.getBoxItemId() == null ? Long.MAX_VALUE : current.getBoxItemId();
        return ia < ib;
    }

    /** 数量念给老人听：20.0 要说成 20 */
    private String plain(BigDecimal value) {
        if (value == null) {
            return "没记清";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    /**
     * 把药箱里的某一盒标记为「吃完了」。
     * <p>
     * <b>做法是「把剩余量改成 0」，不是删记录</b>：药箱列表查的是
     * {@code remaining_quantity IS NULL OR remaining_quantity > 0}，所以改成 0 之后
     * 它就不再出现，而这一行本身还在库里——家属端和统计还能查到「这盒药什么时候吃完的」。
     * 这也正是「不让 AI 删除」那条原则能接受它的原因：原则禁的是<b>删行</b>，
     * 改一个状态值是允许的，而且留着行才有回退的余地（老人说错了还能改回来）。
     * <p>
     * <b>只改剩余量，不碰别的</b>：这盒药的用量、频率、有效期原样留着。
     * 老人下一回买到同一种药时说的是「我又买了一盒板蓝根」，那时由
     * {@code add_medicine_box} 另起一行（不复用吃完了的那一行）——
     * 复用就要把「上一盒什么时候吃完的」这条记录盖掉。
     */
    private String finishMedicineBox(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        if (drugName.isEmpty()) {
            return jsonResult(false, "得先说清是哪一盒药吃完了");
        }

        List<MedicineBoxResponse> matched = matchBoxItems(userId, drugName);
        if (matched.isEmpty()) {
            return jsonResult(false, "药箱里没找到「" + drugName + "」，是不是还没加进药箱？");
        }
        if (matched.size() > 1) {
            // 认不准就一盒都不动：把还能吃的药误记成吃完了，老人看不出少了一盒。
            // 候选项与「扔过期药」「以后不吃了」共用一份构造（describeBoxCandidates），
            // 免得同一件事在三处摆出来的字段不一样
            return jsonResult(false, "药箱里有好几盒名字相近的药，您说的是哪一盒吃完了？",
                    Map.of("candidates", describeBoxCandidates(matched)));
        }

        MedicineBoxResponse target = matched.get(0);
        UpdateMedicineRequest request = new UpdateMedicineRequest();
        request.setRemainingQuantity(BigDecimal.ZERO);
        medicineBoxService.updateMedicineBoxEntry(userId, target.getBoxItemId(), request);
        logger.info("AI 标记药品吃完 - userId: {}, boxItemId: {}, 药名: {}",
                userId, target.getBoxItemId(), target.getDrugName());

        // 这一盒吃完了，但这个药未必没货了——老人一次买两盒同名药很常见。
        // 柜子里还躺着一盒没拆的话，今晚这顿要照常提醒（他吃的是那一盒）；
        // 这时把今天的行取消掉，等于让他断药。只有整种药都见底了才取消。
        boolean stillInStock = hasAnotherBoxInStock(userId, target);
        int cancelled = 0;
        if (stillInStock) {
            logger.info("同一种药还有存货，今天的计划行一律保留 - userId: {}, 药名: {}",
                    userId, target.getDrugName());
        } else {
            cancelled = planService.cancelTodayPendingPlans(userId, target.getBoxItemId(), target.getDrugId());
        }

        StringBuilder reply = new StringBuilder("「").append(target.getDrugName()).append("」已经记成吃完了，")
                .append("药箱里不再显示它。");
        if (stillInStock) {
            // 不告诉他的话，他会以为这药彻底没了、可能跑去再买一盒
            reply.append("您还有一盒同名的没吃完，接着吃那一盒就行，提醒不断。");
        } else if (cancelled > 0) {
            reply.append("今天剩下的 ").append(cancelled).append(" 顿就不提醒了。");
        }
        reply.append("下回再买到这药，跟我说一声，我给您新记一盒。");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("boxItemId", target.getBoxItemId());
        data.put("stillInStock", stillInStock);
        data.put("cancelledPlans", cancelled);
        return jsonResult(true, reply.toString(), data);
    }

    /**
     * 药箱里还有没有<b>同一种药</b>没吃完的另一盒（备货）。
     * <p>
     * 判据用药品库身份 {@code drugId} 优先——同一种身份才敢说「这两盒是一回事」；
     * 拿不到身份时退回比药箱里显示的名字，不跨名字乱认。
     * <p>
     * 查的是 {@code getMedicineBoxList(active)}，它已经把「剩余为 0」排除了，
     * 所以刚被标记的那一盒不会算进来。
     */
    private boolean hasAnotherBoxInStock(Long userId, MedicineBoxResponse finished) {
        for (MedicineBoxResponse item : medicineBoxService.getMedicineBoxList(userId, "active")) {
            if (finished.getDrugId() != null) {
                if (finished.getDrugId().equals(item.getDrugId())) {
                    return true;
                }
            } else if (finished.getDrugName() != null
                    && finished.getDrugName().equals(item.getDrugName())) {
                return true;
            }
        }
        return false;
    }

    // ── 「过期的扔了」与「以后不吃了」 ────────────────────────────────────────

    /**
     * 老人把过期的那盒药扔了：把它从药箱里去掉。
     * <p>
     * <b>只动真正过期的那几盒</b>。老人说「过期的阿司匹林我扔了」时，
     * 药箱里可能还有一盒他刚买回来、还没过期的同名药 —— 那盒必须留着，
     * 所以这里不问「是哪一盒」而是按有效期自己筛。
     * <p>
     * <b>若一盒过期的都匹配不上就不动手</b>：老人说「扔了」而系统里那盒还没过期，
     * 要么是他记错了有效期（那盒其实还能吃），要么是药名说岔了。
     * 两种都不该顺着他的话把一盒还在吃的药撤掉，先把话问回去。
     */
    private String discardExpiredMedicine(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        if (drugName.isEmpty()) {
            return jsonResult(false, "得先说清是哪一盒过期的药扔掉了");
        }

        List<MedicineBoxResponse> matched = matchBoxItems(userId, drugName);
        if (matched.isEmpty()) {
            return jsonResult(false, "药箱里没找到「" + drugName + "」，是不是它本来就没加进药箱？");
        }

        List<MedicineBoxResponse> expired = new ArrayList<>();
        for (MedicineBoxResponse item : matched) {
            if (isExpired(item)) {
                expired.add(item);
            }
        }
        if (expired.isEmpty()) {
            return jsonResult(false,
                    "药箱里「" + matched.get(0).getDrugName() + "」还没过期，我先没动它。"
                            + "您是说它已经扔掉了，还是以后不吃了？",
                    Map.of("candidates", describeBoxCandidates(matched)));
        }

        int cancelled = removeFromBox(userId, expired, "扔过期药");
        String names = String.join("、", namesOf(expired));
        StringBuilder reply = new StringBuilder("「").append(names).append("」");
        if (expired.size() > 1) {
            reply.setLength(0);
            reply.append("过期的这 ").append(expired.size()).append(" 盒（").append(names).append("）");
        } else {
            reply.append("这盒过期的药");
        }
        reply.append("已经从药箱里去掉了，不再提醒您吃它。");
        if (cancelled > 0) {
            reply.append("今天剩下的 ").append(cancelled).append(" 顿也不提醒了。");
        }
        reply.append("以后买到新的了跟我说一声，我给您记一盒。");
        reply.append(remainingAlerts(userId));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("removedBoxItemIds", expired.stream().map(MedicineBoxResponse::getBoxItemId).toList());
        data.put("cancelledPlans", cancelled);
        return jsonResult(true, reply.toString(), data);
    }

    /**
     * 老人说这个药以后不吃了（不买了 / 停了 / 不用了）：把它整种从药箱里去掉。
     * <p>
     * <b>为什么整种撤掉、而不是只撤一盒</b>：老人心里想的是「这个药我不吃了」，
     * 不是柜子里具体哪一盒。留一盒在药箱里，明天又会给他排上日历、缺药预警还会喊他买，
     * 等于他说了不算。
     * <p>
     * <b>与 {@code finish_medicine_box} 的区别</b>：那是吃完了（剩余改 0，记录的是消耗），
     * 这是停用（药多半还剩着，记录的是「他不再吃它了」）。家属回头看这两件事的答案不同，
     * 所以不能共用一个工具 —— 共用了就只能靠模型猜是「吃光了」还是「不吃了」。
     */
    private String stopMedicine(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String drugName = cleanSpokenName(textOf(args, "drugName"));
        if (drugName.isEmpty()) {
            return jsonResult(false, "得先说清是哪一种药以后不吃了");
        }

        List<MedicineBoxResponse> matched = matchBoxItems(userId, drugName);
        if (matched.isEmpty()) {
            return jsonResult(false, "药箱里没找到「" + drugName + "」，是不是它本来就没加进药箱？");
        }

        // 药名是「包含」匹配的（与 finish/update 同一套判据），所以「阿司匹林」可能同时命中
        //「阿司匹林」和「阿司匹林肠溶片」—— 那是两种药。只有命中同一种药（同一个药品库身份，
        // 或者拿不到身份但名字一模一样）时才敢一次把几盒都撤掉；否则先问是哪一种。
        List<MedicineBoxResponse> sameDrug = sameDrugGroup(matched);
        if (sameDrug.isEmpty()) {
            return jsonResult(false, "药箱里有好几种名字相近的药，您说的是哪种以后不吃了？",
                    Map.of("candidates", describeBoxCandidates(matched)));
        }

        int cancelled = removeFromBox(userId, sameDrug, "以后不吃了");
        String names = String.join("、", namesOf(sameDrug));
        String reply;
        if (sameDrug.size() > 1) {
            reply = "「" + names + "」这 " + sameDrug.size() + " 盒都从药箱里去掉了";
        } else {
            reply = "「" + names + "」从药箱里去掉了";
        }
        if (cancelled > 0) {
            reply += "，今天剩下的 " + cancelled + " 顿也不提醒了";
        }
        reply += "，以后不会再提醒您吃它。哪天真要接着吃，跟我说一声，我给您记回来。";
        reply += remainingAlerts(userId);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("removedBoxItemIds", sameDrug.stream().map(MedicineBoxResponse::getBoxItemId).toList());
        data.put("cancelledPlans", cancelled);
        return jsonResult(true, reply, data);
    }

    /**
     * 老人说「我知道了」：把今天的过期药 / 缺药提醒整组记为已知晓。
     * <p>
     * <b>为什么敢整组销</b>：这句话的意思是「今天别再念了」，
     * 不是「我逐条确认过」。若展开成逐条，他回应完系统又扫出一盒新的缺药，
     * 今天还会再念一遍 —— 那他刚才那句就白说了。
     * <p>
     * <b>为什么不动任何药品数据</b>：「知道了」只说明他听见了，
     * 不代表他扔了过期药、也不代表他买了新药。药箱、用药日历、缺药预警一律照旧，
     * 明天该提醒的还会提醒。所以它<b>不需要二次确认</b>：
     * 反问一句「您确定您知道了吗」既没意义，又会让老人以为没说清。
     */
    private String acknowledgeAlerts(Long userId) {
        alertAckService.acknowledgeAll(userId);
        return jsonResult(true,
                "好，今天的过期药和快吃完的药提醒就不再念了。药箱里的药我没动，"
                        + "过期的那盒您方便时扔掉就行；明天要是还没买新的，我再提醒您。");
    }

    /**
     * 办完一件事之后，还有哪些要处理：过期的还有哪几盒、快吃完的还有哪几种。
     *
     * <p><b>为什么必须报这一句</b>：老人是一件事一件事说的（「药1我扔了」），
     * 说完这句他就以为全办完了。不报剩余，他今天再也不会想起还有药2过期、药4快没了 ——
     * 而那两件恰恰是他最容易忘的：他不认字，也不会自己去翻药箱那个页面。
     *
     * <p><b>口径与药箱/日历一致</b>：过期看「还在药箱里、且有效期已过」
     * （到期当天不算过期）；缺药走 {@code getShortageWarnings}——
     * 那是<b>同名合计</b>的口径，而且已经排除了过期药，所以不会把同一盒说两遍。
     *
     * <p>都处理完了也要说一句「都处理完了」：老人等着的那句话如果没来，
     * 他会以为系统卡住了，再问一遍。
     */
    private String remainingAlerts(Long userId) {
        List<String> expiredNames = new ArrayList<>();
        List<MedicineBoxResponse> box = medicineBoxService.getMedicineBoxList(userId, "active");
        if (box != null) {
            for (MedicineBoxResponse item : box) {
                if (isExpired(item)) {
                    expiredNames.add(item.getDrugName());
                }
            }
        }

        List<String> shortageNames = new ArrayList<>();
        List<MedicineShortageWarningDTO> warnings = medicineBoxService.getShortageWarnings(userId);
        if (warnings != null) {
            for (MedicineShortageWarningDTO warning : warnings) {
                shortageNames.add(warning.getDrugName());
            }
        }

        if (expiredNames.isEmpty() && shortageNames.isEmpty()) {
            return "药箱里过期的和快吃完的，眼下都处理完了。";
        }
        StringBuilder sb = new StringBuilder();
        if (!expiredNames.isEmpty()) {
            sb.append("还有「").append(String.join("、", expiredNames)).append("」已经过期，请及时扔掉");
        }
        if (!shortageNames.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append("还有「").append(String.join("、", shortageNames)).append("」快吃完了，记得提前买新的");
        }
        return sb.append("。").toString();
    }

    /**
     * 把这几盒从药箱里去掉（{@code status=stopped}，记录不删），并处理它们今天的用药计划。
     * <p>
     * <b>为什么不用「删除药箱条目」那个接口</b>：它会把这一盒的用药计划<b>硬删掉</b>。
     * 删掉之后「那天他到底吃了没」就查不出来了 —— 而停药这件事恰恰最需要留下痕迹
     *（家属会问「医生换药之后他还在吃原来那个吗」）。所以这里只改状态：
     * 今天的待服写成 CANCELLED（记成漏服会冤枉老人，删了就查不出今天本该吃几顿），
     * 明天的日历由每日生成任务按 status 自然不再排。
     *
     * @return 今天因此取消掉的待服顿数（0 表示没取消，或本来就没有）
     */
    private int removeFromBox(Long userId, List<MedicineBoxResponse> targets, String reason) {
        for (MedicineBoxResponse target : targets) {
            UpdateMedicineRequest request = new UpdateMedicineRequest();
            request.setStatus(UserMedicineBox.Status.STOPPED.getCode());
            medicineBoxService.updateMedicineBoxEntry(userId, target.getBoxItemId(), request);
            logger.info("AI 把药撤出药箱 - userId: {}, boxItemId: {}, 药名: {}, 原因: {}",
                    userId, target.getBoxItemId(), target.getDrugName(), reason);
        }

        // 整种药都撤光了才取消今天剩下的待服。还留着别的盒时一顿都不能动 ——
        // 那盒药他今天还照常要吃（老人一次买两盒、或者刚说「扔的是过期的，新买的那盒接着吃」）。
        // 判据走 hasAnotherBoxInStock：它查的是「药箱里还在用的」，刚撤掉的这几盒已经不在里面了。
        if (hasAnotherBoxInStock(userId, targets.get(0))) {
            logger.info("这一种药药箱里还有别的盒，今天的计划行一律保留 - 药名: {}",
                    targets.get(0).getDrugName());
            return 0;
        }
        return planService.cancelTodayPendingPlans(userId, targets.get(0).getBoxItemId(),
                targets.get(0).getDrugId());
    }

    /**
     * 命中的这几盒是不是<b>同一种药</b>。
     *
     * @return 是同一种 → 原样返回那几盒；跨了好几种 → 返回空列表（调用方负责问清）
     */
    private List<MedicineBoxResponse> sameDrugGroup(List<MedicineBoxResponse> matched) {
        Set<String> identities = new LinkedHashSet<>();
        for (MedicineBoxResponse item : matched) {
            identities.add(boxIdentity(item));
        }
        return identities.size() == 1 ? matched : List.of();
    }

    /**
     * 一盒药的身份键。
     * <p>
     * 药品库主键优先；拿不到身份（{@code drug_id} 为空）时退回药箱里显示的名字 ——
     * 名字不同又都没有身份的两盒，系统没有依据说它们是一回事（与缺药预警的 groupByDrug 同一条原则）。
     */
    private String boxIdentity(MedicineBoxResponse item) {
        if (item.getDrugId() != null) {
            return "id:" + item.getDrugId();
        }
        return "name:" + (item.getDrugName() == null ? "" : item.getDrugName());
    }

    /**
     * 回问「是哪一盒」时摆给老人看的候选项。三个工具（吃完了 / 扔过期 / 不吃了）共用一份，
     * 免得同样一件事在三处的字段长得不一样。
     */
    private List<Map<String, Object>> describeBoxCandidates(List<MedicineBoxResponse> items) {
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (MedicineBoxResponse item : items) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("boxItemId", item.getBoxItemId());
            option.put("drugName", item.getDrugName());
            option.put("remainingQuantity", item.getRemainingQuantity());
            if (item.getExpiryDate() != null) {
                option.put("expiryDate", item.getExpiryDate());
            }
            candidates.add(option);
        }
        return candidates;
    }

    private List<String> namesOf(List<MedicineBoxResponse> items) {
        List<String> names = new ArrayList<>();
        for (MedicineBoxResponse item : items) {
            names.add(item.getDrugName() == null ? UNKNOWN_DRUG_LABEL : item.getDrugName());
        }
        return names;
    }

    /**
     * 这盒药是不是已经过期。
     * <p>
     * 判据与全项目其余几处统一为「{@code expiryDate < 今天} 才算过期」，也就是<b>到期当天还能吃</b>
     *（见 {@code PlanServiceImpl} 生成日程处那段说明）。
     * <b>有效期没填 = 不知道，一律当作没过期</b> —— 不能凭一个「不知道」就替他把药从药箱里撤掉。
     */
    private boolean isExpired(MedicineBoxResponse item) {
        LocalDate expiry = parseDate(item.getExpiryDate(), null);
        return expiry != null && expiry.isBefore(LocalDate.now(BUSINESS_ZONE));
    }

    // ── 药名 → 药品库 身份 ──────────────────────────────────────────────────

    /**
     * 老人说的药名，在药品库里的身份。
     *
     * @param drugId      药品库主键；null = 药品库里没有这药（这时药箱里只会留下名字）
     * @param displayName 写进药箱、念给老人听的名字
     */
    private record DrugRef(Long drugId, String displayName) {
    }

    /**
     * 药名 → 药品库身份 的解析结果。
     * <p>
     * <b>为什么要多这一层，而不是直接返回一个 {@link DrugRef}：</b>「不止一件药都像」
     * 与「一件都不像」是两种完全不同的局面。前者必须停下来问老人（选错剂型就是吃错药），
     * 后者才该退回「按他说的名字先记下来」。只返回一个 DrugRef 表达不出这个差别，
     * 于是就只能悄悄取搜索结果的第一条——而搜索结果按创建时间倒序，
     * 等价于<b>看谁新就用谁</b>：老人说「布洛芬」，可能落到儿童混悬液；说「泰诺林」，
     * 可能落到混悬液而不是片剂。
     *
     * @param drug       确定的身份；歧义时为 null（此时不许往下走，必须先问清）
     * @param candidates 命中的候选（歧义时是全部候选），回问时摆给老人看
     */
    private record DrugResolution(DrugRef drug, List<DrugRef> candidates) {

        boolean ambiguous() {
            return drug == null && candidates != null && candidates.size() > 1;
        }

        static DrugResolution single(DrugRef drug) {
            return new DrugResolution(drug, List.of());
        }
    }

    /**
     * 查药名。库里先查；库里没有就让 AI 去药网补一份（DrugService 内部会把它落进 drug_base，
     * 下次再问就直接命中库里了），落库后再按名字查一次拿主键。
     * <p>
     * 任何一步拿不到可信的名字，都退回「老人说的名字 + 没有 drug_id」——
     * 记下来但排不了提醒，比编一个药名强。
     */
    private DrugResolution resolveDrugForBox(String spokenName) {
        List<DrugRef> inDb = trustedCandidates(spokenName, drugService.searchDrugs(spokenName));
        if (inDb.size() > 1) {
            // 好几件药都「像」→ 不挑。挑错的代价是老人按错的剂型吃药，
            // 而多问一句的代价只是他再说两个字
            logger.info("药名对应多件药，转回问老人 - name: {}, 候选数: {}", spokenName, inDb.size());
            return new DrugResolution(null, inDb);
        }
        if (inDb.size() == 1) {
            return DrugResolution.single(inDb.get(0));
        }

        DrugDetailResponse detail;
        try {
            detail = drugService.getDrugDetailByName(spokenName);
        } catch (Exception e) {
            // 药网查不动（没网/没配额）不该让「记到药箱」这件事整个失败
            logger.warn("药网查询失败，按老人说的名字记录 - name: {}, 错误: {}", spokenName, e.getMessage());
            return DrugResolution.single(new DrugRef(null, spokenName));
        }
        String generic = detail == null ? null : detail.getGenericName();
        // 匹不匹配与 trustedCandidates 同一套（只看通用名/商品名，理由见那边）；
        // 但**取值**走同一口径（俗名优先），否则「库内那条念俗名、AI 补出来的这条念通用名」，
        // 而这条裂缝正好落在「药网没收录、靠 AI 现补」的那些药上。
        boolean detailTrusted = detail != null && trusted(spokenName, generic);
        if (detailTrusted) {
            if (detail.getId() != null) {
                return DrugResolution.single(new DrugRef(detail.getId(), displayNameOf(
                        detail.getCommonName(), detail.getGenericName(), detail.getTradeName(), spokenName)));
            }
            // AI 那条路不回填主键，但此时它已经落库了，再查一次就能拿到 id。
            // 复查同样可能查出多件（AI 这个名字可能又叫别的东西），所以歧义判据要走同一套
            List<DrugRef> justSaved = trustedCandidates(spokenName, drugService.searchDrugs(spokenName));
            if (justSaved.size() > 1) {
                logger.info("AI 补全后药名仍对应多件药，转回问老人 - name: {}", spokenName);
                return new DrugResolution(null, justSaved);
            }
            if (justSaved.size() == 1) {
                return DrugResolution.single(justSaved.get(0));
            }
        }
        return DrugResolution.single(new DrugRef(null, spokenName));
    }

    /**
     * 搜索结果里所有和老人说的名字对得上的药。
     * <p>
     * 通用名、商品名、俗名任一对得上都算：老人常说商品名（「芬必得」），而库里存的是通用名
     * （「布洛芬缓释胶囊」）——两者字面相差十万八千里也仍是同一个药。
     * <p>
     * <b>显示名走 {@link DrugDisplayName}（俗名优先）</b>，也就是屏幕上那个名字。
     * 从前这里固定念通用名，结果同一盒药「屏幕上叫三九感冒灵、耳朵里听到感冒灵颗粒」——
     * 老人不认字，耳朵是他唯一的凭据，听见的和看见的对不上，他没法确认系统说的是不是他要的那盒。
     * <p>
     * 返回<b>全部</b>命中项而不是第一个，是为了让调用方判断「是不是有好几件都像」。
     * 判据刻意与 {@code update_medicine_box} 的 {@code matchBoxItems} 保持一致：
     * 认不准就一条都不动，让老人说清。
     */
    private List<DrugRef> trustedCandidates(String spokenName, List<DrugSearchResponse> candidates) {
        if (candidates == null) {
            return List.of();
        }
        List<DrugRef> trustedRefs = new ArrayList<>();
        // 按**显示名**去重，而不是按 drug_id：库里同一件药可能有多行（通用名相同、商品名不同，
        // 如「感冒灵颗粒」有 999感冒灵 与 三九感冒灵 两行）。按 id 去重会把它们当成两个选项，
        // 反问出去就成了「您要的是感冒灵颗粒，还是感冒灵颗粒？」——老人根本没法答
        Set<String> seenNames = new LinkedHashSet<>();
        for (DrugSearchResponse candidate : candidates) {
            if (candidate.getId() == null) {
                continue;
            }
            // 匹不匹配只看通用名与商品名（判据不动，与改动前一致）：
            // 俗名这一格在本库是"松别名"（感康的俗名写着「感冒灵」），拿它做包含匹配会把
            // 「999感冒灵」平白撞上「感冒灵」，老人明明说得清清楚楚却要被多问一句
            // —— 那是 2026-09-21 把俗名也塞进这个判据时踩出来的，已退回。
            // 俗名只参与**取值**（念哪个名字），不参与**认哪一件**。
            if (trusted(spokenName, candidate.getDrugName())
                    || trusted(spokenName, candidate.getTradeName())) {
                String name = displayNameOf(candidate.getCommonName(), candidate.getDrugName(),
                        candidate.getTradeName(), spokenName);
                if (seenNames.add(name)) {
                    trustedRefs.add(new DrugRef(candidate.getId(), name));
                }
            }
        }
        return trustedRefs;
    }

    /**
     * 库里的那一份叫什么：俗名 → 通用名 → 商品名，三个都没填就退回老人自己说的名字。
     * <p>
     * 退回 {@code spokenName} 而不是 {@link DrugDisplayName#UNKNOWN}：这里要的是"写进药箱、
     * 念给老人听"的名字，宁可原样重复他说的，也不要念出一句「未知药品」让他以为加错了。
     */
    private static String displayNameOf(String commonName, String genericName,
                                        String tradeName, String spokenName) {
        String name = DrugDisplayName.firstPresent(commonName, genericName, tradeName);
        return name == null ? spokenName : name;
    }

    /** 歧义时把候选摆出来（与 update_medicine_box 的 candidates 同形），让模型照实念给老人 */
    private static Map<String, Object> drugCandidates(List<DrugRef> candidates) {
        List<Map<String, Object>> options = new ArrayList<>();
        for (DrugRef candidate : candidates) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("drugId", candidate.drugId());
            option.put("drugName", candidate.displayName());
            options.add(option);
        }
        return Map.of("candidates", options);
    }

    /**
     * 这两个名字说的是不是同一个药：<b>一个包含另一个</b>。
     * <p>
     * 判据故意做得这么粗：药库里的名字通常比老人说的更全（「999感冒灵」→「999感冒灵颗粒」），
     * 那正是我们要补的；反过来老人也可能把全名说短。而只要两者谁都不包含谁，
     * 就说明这是两个不同的药，宁可不用这个名字也绝不偷偷换药
     * （与 {@code mark_dose_taken} 匹配计划时的判据同一套，不另立标准）。
     */
    private boolean trusted(String spoken, String candidate) {
        if (spoken == null || candidate == null) {
            return false;
        }
        // 说的一边先削掉「我 / 把 / 的」这类废字再比。
        // 「阿司匹林我」对「拜耳阿司匹林」是互不包含 → 判成两个药 → 老人说「吃完了」销不掉账；
        // 削成「阿司匹林」就含在「拜耳阿司匹林」里。削字只有 DrugNameSuggester 那一份，
        // 规则层、模型层（模型也可能把「我」填进参数）在这里一并覆盖。
        String a = DrugNameSuggester.spokenDrugName(spoken);
        String b = candidate.trim();
        if (a == null || a.isEmpty() || b.isEmpty()) {
            return false;
        }
        return b.contains(a) || a.contains(b);
    }

    /**
     * 工具参数里的药名一律先过这一道：削掉前后挂着的「我 / 把 / 的」这类废字。
     * <p>
     * 规则层已经削过一遍，这里是第二道——模型自己填的参数不受规则层管，
     * 而它同样会把「阿司匹林我」当药名写进来。削字的规则只有
     * {@link DrugNameSuggester#spokenDrugName} 那一份，这里只管转发。
     */
    private String cleanSpokenName(String spoken) {
        if (spoken == null) {
            return "";
        }
        String cleaned = DrugNameSuggester.spokenDrugName(spoken);
        return cleaned == null ? "" : cleaned;
    }

    /** 药箱里（在用的）是否已经有这盒药 */
    private boolean inBox(Long userId, Long drugId, String displayName) {
        for (MedicineBoxResponse item : medicineBoxService.getMedicineBoxList(userId, "active")) {
            if (drugId != null && drugId.equals(item.getDrugId())) {
                return true;
            }
            if (trusted(displayName, item.getDrugName())) {
                return true;
            }
        }
        return false;
    }

    /** 按药名在药箱里找出候选条目（包含匹配，与提醒那边一致） */
    /**
     * 老人嘴里的这个名字，说的是不是<b>这一盒</b>。比两轮：
     * <ol>
     *   <li>屏幕上显示的那个名字（{@link #trusted}）；</li>
     *   <li><b>这一盒自己在药品库里的其它名字</b>（俗名 / 通用名 / 商品名）。</li>
     * </ol>
     * <p>
     * <b>为什么要有第二轮（2026-09-22 修）</b>：同一件药有好几个名字，而它们分属不同场合 ——
     * 药箱里显示俗名「三九感冒灵」，老人记的却是印在药盒上的商品名「999感冒灵」。
     * 只比屏幕上那一个名字，这两个串互不包含，判成两种药 ⇒ 他刚点完「好」，
     * 系统回一句「药箱里没找到『999感冒灵』」。
     * 加药那条路（{@link #addMedicineBox}）走药品库反查，认得这种说法（它会念
     * 「药箱里已经有『三九感冒灵』（就是您说的 999感冒灵）了」）——
     * <b>同一件事，两条路的标准必须一致</b>。
     * <p>
     * <b>这也是唯一的判据入口</b>：凡"从名字找盒"的地方都调本方法（见 {@link #matchBoxItems}
     * 与 {@link #resolveQuantityTarget}）。从前改用法认识俗名、改剩余量不认识，
     * 同一个名字在两条路上一个有反应一个没反应，用户看到的就是"有时听得懂、有时听不懂"。
     * <p>
     * 第二轮<b>只认同一盒自己那几个名字</b>，不是"去药品库挑一个最像的"：
     * 这些名字同属一个 drug_id，认它不会换药；跨药的相似名一律不认
     * （判据仍由 {@link #trusted} 把关，一个包含另一个才算）。
     */
    private boolean sameDrug(String spoken, MedicineBoxResponse item) {
        return trusted(spoken, item.getDrugName())
                || trustedAny(spoken, DrugDisplayName.orderedNames(
                        item.getCommonName(), item.getGenericName(), item.getTradeName()));
    }

    /** 药箱里认出这几盒（判据见 {@link #sameDrug}）。一盒都没认出来时返回空表，由调用方决定怎么说 */
    private List<MedicineBoxResponse> matchBoxItems(Long userId, String drugName) {
        List<MedicineBoxResponse> matched = new ArrayList<>();
        for (MedicineBoxResponse item : medicineBoxService.getMedicineBoxList(userId, "active")) {
            if (sameDrug(drugName, item)) {
                matched.add(item);
            }
        }
        return matched;
    }

    /**
     * 说的名字对不对得上这几个名字里的任意一个。
     * <p>
     * 判据完全交给 {@link #trusted}（一个包含另一个），本方法只是把它多比几轮 ——
     * 别名不是"另一套口径"，只是同一件药的另一张脸。
     */
    private boolean trustedAny(String spoken, List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return false;
        }
        for (String candidate : candidates) {
            if (trusted(spoken, candidate)) {
                return true;
            }
        }
        return false;
    }

    private LocalDate parseDate(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * 通知家属（短信）
     */
    private String notifyGuardian(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String message = args != null ? args.path("message").asText("") : "";
        if (message == null || message.trim().isEmpty()) {
            return jsonResult(false, "缺少参数 message");
        }

        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(
                new LambdaQueryWrapper<GuardianElderRelation>()
                        .eq(GuardianElderRelation::getElderId, userId)
                        .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode()));
        if (relations == null || relations.isEmpty()) {
            return jsonResult(false, "当前没有绑定的家属，无法发送通知");
        }

        SysUser elder = userMapper.selectById(userId);
        String elderName = elder != null && elder.getRealName() != null ? elder.getRealName() : "老人";
        String fullMessage = "【" + elderName + "】" + message;
        int notified = 0;
        List<String> guardianNames = new ArrayList<>();
        for (GuardianElderRelation relation : relations) {
            SysUser guardian = userMapper.selectById(relation.getGuardianId());
            String phone = guardian != null ? guardian.getPhone() : "";
            try {
                smsNotificationService.sendNotification(relation.getGuardianId(), userId,
                        EventType.EMERGENCY_ALERT.getCode(), fullMessage, phone);
                notified++;
                if (guardian != null && guardian.getRealName() != null) {
                    guardianNames.add(guardian.getRealName());
                }
            } catch (Exception e) {
                logger.error("AI 通知家属失败 - guardianId: {}", relation.getGuardianId(), e);
            }
        }
        if (notified == 0) {
            return jsonResult(false, "通知家属发送失败，请稍后再试");
        }
        logger.info("AI 通知家属成功 - userId: {}, 通知人数: {}", userId, notified);
        return jsonResult(true, "已通知家属: " + String.join("、", guardianNames) + "，共" + notified + "人",
                Map.of("notified", notified, "guardians", guardianNames));
    }

    // ── 定时提醒（T3 新增，写 elder_reminder 表）────────────────────────────

    /**
     * 建定时提醒。
     * <p>
     * 时间解析优先级：{@code absoluteTime}（显式钟点）&gt; {@code delayMinutes}（相对时长）。
     * 两者都给且明显冲突时以 absoluteTime 为准并告警——显式钟点是能念给老人复核的，
     * 而相对时长再推算一次只会引入第二处误差。
     * <p>
     * <b>「每天」走的是同一条工具</b>：老人说「每天晚饭后提醒我吃药」，排的不是今天这一次，
     * 而是一整段疗程（一行 = 一个疗程）。确认话术会念出「每天下午 6:00」，
     * 老人当场就能核对他家的饭点对不对——这是他会核对的那一刻，比事后发现早了 23 小时。
     * <p>
     * 注意：走到这里说明已通过二次确认（闸门放行），本方法只负责落库。
     */
    private String createReminder(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String content = textOf(args, "content");
        if (content.isEmpty()) {
            return jsonResult(false, "缺少参数 content：不知道要提醒您做什么");
        }

        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        // null=只提醒一次，1=每天，≥2=每 N 天。步进天数只有这一处判（见 ReminderTimeResolver），
        // 因为同一个数还要出现在确认话术、回话、以及真正滚动这条提醒的那条 SQL 里
        Integer repeatDays = repeatDays(args);
        LocalDateTime remindAt = resolveRemindAt(args, now);
        if (remindAt == null) {
            return jsonResult(false, "这个时间我没听清，您再说一次具体是几点？");
        }
        // 重复提醒今天的点若已过就把第一次摆到明天（规则与确认话术共用一份，见 ReminderTimeResolver）：
        // 一次性提醒这时该报错让他再说一遍，但「每天/每 N 天」是他自己说的词，顺延不是猜时间
        remindAt = ReminderTimeResolver.firstOccurrence(remindAt, repeatDays != null, now);

        Integer durationDays = intOf(args, "durationDays");
        if (repeatDays != null && durationDays != null && durationDays < 1) {
            return jsonResult(false, "要吃几天我没听清，您再说一次要吃多久？");
        }
        // 「每 3 天吃一次」却说「吃 2 天」——疗程比间隔还短，那这个天数多半是把间隔听成了疗程
        // （模型与规则层都可能把「两天一次」里的「两天」当疗程）。真按它算，末次就是第一次，
        // 老人吃一顿就再也不响了；不如当成「没说疗程」，由追问或「一直吃」来收尾。
        if (repeatDays != null && repeatDays > 1 && durationDays != null
                && durationDays < repeatDays) {
            logger.warn("疗程天数比间隔还短，按没说疗程处理 - userId: {}, 重复: 每 {} 天, durationDays: {}",
                    userId, repeatDays, durationDays);
            durationDays = null;
        }
        // durationDays 为空 = 老人说「一直吃」或没说：不设结束日，由他一句话停（cancel 整条终止）。
        // 上限不在这里卡：天数换算出的 repeatUntil 会落到 ElderReminderServiceImpl#validate 的
        // 「一年内」那道闸上，那边的话术已经能直接念给老人听
        LocalDateTime repeatUntil = (repeatDays != null && durationDays != null)
                // 「每 N 天、共吃 D 天」的最后一次 = 首日之后、D 天内的最后一个间隔格。
                // 算出来的时刻必须是<b>某个真的会响的时刻</b>：滚动逻辑靠 remindAt==repeatUntil
                // 判定末次，落在两个格子之间的话末次永远判不出来，这条疗程会一直响下去。
                // 每天的情形（N=1）算下来与从前完全一致。
                ? remindAt.plusDays((durationDays - 1L) / repeatDays * repeatDays)
                : null;

        String drugName = cleanSpokenName(textOf(args, "drugName"));
        String boxedDrugName = drugName.isEmpty() ? null : drugName;
        try {
            ElderReminderService.CreateCommand command = repeatDays == null
                    ? ElderReminderService.CreateCommand.once(userId, remindAt, content,
                            ElderReminder.Source.AI, boxedDrugName, null, null)
                    : ElderReminderService.CreateCommand.repeating(userId, remindAt, content,
                            ElderReminder.Source.AI, boxedDrugName, null, null,
                            repeatDays, repeatUntil);
            ElderReminder created = elderReminderService.create(command);

            logger.info("AI 建提醒成功 - userId: {}, id: {}, 时刻: {}, 内容: {}, 重复: {}{}{}",
                    userId, created.getId(), remindAt, content, created.getRepeatType(),
                    repeatDays != null && repeatDays > 1 ? "（每 " + repeatDays + " 天）" : "",
                    repeatUntil == null ? "" : "，到 " + repeatUntil);

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reminderId", created.getId());
            data.put("remindAt", remindAt.format(ABS_TIME_FMT));
            data.put("content", content);
            data.put("repeat", created.getRepeatType());
            return jsonResult(true, createReminderReply(repeatDays, remindAt, content, durationDays), data);

        } catch (IllegalArgumentException e) {
            // 时间已过 / 过于久远 / 内容为空：把原因原样交给模型转述，引导老人改口
            return jsonResult(false, e.getMessage());
        }
    }

    /**
     * 建好提醒之后念给老人的那句话。
     * <p>
     * 重复提醒必须把「每天 / 每 3 天」和疗程一起念出来：只说「已定好 18:00 提醒您吃药」，
     * 老人会以为只管今天这一次，明天不响了就以为系统坏了（而且他没法察觉是"没排上"）。
     * <p>
     * 末尾刻意避开「提醒」二字：前半句已经是「每天 18:00 提醒您「X」」，
     * 再来一句「先提醒您 7 天」就是同一句里两个「提醒您」，老人听语音会糊成一团，
     * 分不清说的是"提醒了几次"还是"吃几天"。措辞与确认话术保持同一套。
     */
    private String createReminderReply(Integer repeatDays, LocalDateTime remindAt, String content,
                                       Integer durationDays) {
        if (repeatDays == null) {
            return "已定好：" + remindAt.format(ABS_TIME_FMT) + " 提醒您「" + content + "」";
        }
        // 「每天」还是「每 3 天」必须照实念：老人拿这句话去跟医生写的用法对照，
        // 念成每天而他其实该隔天吃，他会在不该吃药的那天吃下去
        String every = ReminderTimeResolver.repeatWord(repeatDays);
        String term = durationDays == null
                ? "，往后" + every + "都这样，不用了跟我说一声"
                : "，就先记 " + durationDays + " 天";
        return "已定好：" + every + " " + remindAt.format(TIME_ONLY_FMT) + " 提醒您「" + content + "」" + term;
    }

    /**
     * 老人说的重复步长：<b>null=只提醒一次，1=每天，≥2=每 N 天</b>。
     * <p>
     * 除了 schema 约定的 {@code daily}/{@code interval} 两种取值，也认「每天/天天/每晚」
     * 这类中文词——规则层是算好参数传下来的，而模型层偶尔会把中文原词填进这个字段，
     * 两种都接住比事后报错问老人划算。认词这件事本身委托
     * {@link ReminderTimeResolver#repeatDaysOf}：确认话术那边用的是同一个判断，
     * 各写一份就会出现「确认时念的是每 3 天、落库变成每天」。
     */
    private Integer repeatDays(JsonNode args) {
        String repeat = textOf(args, "repeat");
        Integer fromWords = ReminderTimeResolver.repeatDaysOf(repeat);
        Integer explicit = intOf(args, "intervalDays");
        boolean saidNone = repeat.isEmpty() || "none".equalsIgnoreCase(repeat);
        // 模型单独算了间隔天数就信它那个数（它可能把「隔两天」听成了 3）：
        // 但 repeat 明确写着 none 时不认——那表示它判断过"这不是重复的事"，别互相打架
        if (explicit != null && explicit >= 2 && !saidNone) {
            return Math.min(explicit, ElderReminder.MAX_INTERVAL_DAYS);
        }
        return fromWords;
    }

    /**
     * 给查询/取消的结果里带上「这条是不是每天重复」。
     * <p>
     * <b>只在重复时才写</b>：一次性提醒占了绝大多数，给每条都塞一个 {@code daily=false}
     * 只会让模型念给老人听时多一个念错的机会。
     */
    private void putRepeatFlag(Map<String, Object> target, ElderReminder reminder) {
        if (!ElderReminder.RepeatType.isRepeating(reminder.getRepeatType())) {
            return;
        }
        target.put("daily", true);
        // 间隔天数也要出去：模型念这段时要有依据，否则它会把「每 3 天」回述成「每天」（V18）
        int step = ElderReminder.RepeatType.stepDays(
                reminder.getRepeatType(), reminder.getIntervalDays());
        if (step > 1) {
            target.put("intervalDays", step);
        }
        if (reminder.getRepeatUntil() != null) {
            target.put("repeatUntil", reminder.getRepeatUntil().format(ABS_TIME_FMT));
        }
    }

    /**
     * 解析提醒时刻。
     * <p>
     * 支持 {@code yyyy-MM-dd HH:mm}（规则层与提示词约定的格式）、{@code HH:mm}（按今天算）、
     * ISO 的 {@code yyyy-MM-ddTHH:mm}。解析不出返回 null——<b>绝不猜时间</b>。
     * 只给了钟点且今天已过时不自动滚到明天：那是一种猜测，宁可让老人再说一次。
     */
    private LocalDateTime resolveRemindAt(JsonNode args, LocalDateTime now) {
        String absolute = textOf(args, "absoluteTime");
        Integer delay = intOf(args, "delayMinutes");

        if (!absolute.isEmpty()) {
            LocalDateTime parsed = parseAbsoluteTime(absolute, now);
            if (parsed == null) {
                logger.warn("提醒时间格式无法解析: {}", absolute);
                return null;
            }
            if (delay != null) {
                long diff = Math.abs(java.time.Duration.between(parsed, now.plusMinutes(delay)).toMinutes());
                if (diff > 1) {
                    logger.warn("提醒时间两处不一致（absoluteTime={}, delayMinutes={}）→ 以 absoluteTime 为准",
                            parsed, delay);
                }
            }
            return parsed;
        }

        if (delay != null && delay > 0) {
            return now.plusMinutes(delay);
        }
        return null;
    }

    private LocalDateTime parseAbsoluteTime(String raw, LocalDateTime now) {
        String value = raw.trim().replace('T', ' ').replace('/', '-');
        try {
            return LocalDateTime.parse(value, ABS_TIME_FMT);
        } catch (Exception ignored) {
            // 落到下面按「只给了钟点」再试一次
        }
        try {
            return LocalDateTime.of(now.toLocalDate(),
                    LocalTime.parse(value, DateTimeFormatter.ofPattern("HH:mm")));
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 查今天的待办提醒。
     * 只报未完成的：老人问「今天还有什么提醒」，已完成的不该混进来占他的注意力。
     * <p>
     * <b>顺带把用药日历也报一句</b>（2026-09-22 少爷定）：在老人那儿"提醒"和"该吃的药"
     * 是同一件事的两个部分，他不会分两次问。只答一边，他会以为另一边不存在。
     * 主答仍是提醒（先说的那句），日历只是一句带过。
     */
    private String queryTodayReminders(Long userId) {
        TodayReminders reminders = todayReminders(userId);
        List<Map<String, Object>> pending = reminders.pending();
        TodayDoses doses = todayDoses(userId);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", pending.size());
        data.put("doneCount", reminders.done());
        data.put("reminders", pending);
        // 另一条线（用药日历）也放进 data：模型看得见才念得出，别只靠 message 里那一句
        data.put("medicationRemainingCount", doses.remaining().size());
        data.put("medicationRemaining", doses.remaining());
        data.put("medicationTakenCount", doses.taken().size());

        if (pending.isEmpty()) {
            String message = reminders.done() > 0 ? "今天安排的提醒都完成了" : "今天没有安排提醒";
            return jsonResult(true, joinSentences(message, dosesTail(doses)), data);
        }
        return jsonResult(true, joinSentences("今天还有 " + pending.size() + " 条待办提醒",
                dosesTail(doses)), data);
    }

    /** 今天的待办提醒：还没办的清单 + 已办条数 */
    private record TodayReminders(List<Map<String, Object>> pending, int done) {
    }

    /**
     * 今天的待办提醒清单。只报未完成的：老人问「今天还有什么提醒」，
     * 已完成的不该混进来占他的注意力。
     * <p>
     * 与 {@link #todayDoses} 并列：两条线各有一个这样的「取数」方法，
     * 各自被两件工具共用（主答 + 顺带报一句），这样任何一边改了取数口径都不会只改一半。
     */
    private TodayReminders todayReminders(Long userId) {
        List<ElderReminder> all = elderReminderService.listByDate(userId, LocalDate.now(BUSINESS_ZONE));
        List<Map<String, Object>> pending = new ArrayList<>();
        int done = 0;
        if (all != null) {
            for (ElderReminder reminder : all) {
                if (ElderReminder.Status.DONE.getCode().equals(reminder.getStatus())) {
                    done++;
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("reminderId", reminder.getId());
                item.put("time", reminder.getRemindAt().format(ABS_TIME_FMT));
                // 只报钟点的那个（念给老人听用）：提醒这一句是"该做什么事"，
                // 「今天」已经在问题里了，再念一遍日期他只是要多听几个字
                item.put("timeLabel", reminder.getRemindAt().format(TIME_ONLY_FMT));
                item.put("content", reminder.getContent());
                // 标出「每天」：老人问「今天我还有什么提醒」时，答案里若是「每天」的事，
                // 模型才说得清「这条是每天都要做的」。少了它，重复提醒看起来和一次性的一模一样
                putRepeatFlag(item, reminder);
                pending.add(item);
            }
        }
        return new TodayReminders(pending, done);
    }

    /**
     * 查今天的用药日历：今天该吃哪几顿、哪几顿已经吃了、哪几顿还没吃。
     * <p>
     * <b>为什么必须单开一件工具（2026-09-22 修 #4，少爷实测）</b>：老人问
     * 「我的用药日历，还有什么药没吃？」时，工具清单里根本没有"用药日历"这一件，
     * 模型只能拿手边最像的 {@code query_today_reminders} 去凑——于是它真去查了、也答了，
     * 答的是「您今天还有一条提醒没办：晚上8点06分」，而他今天日历上那条早上漏服的三九感冒灵
     * 一个字没提。<b>它不是答错了，是被迫用错工具答的</b>：清单里没有，它就只有那一件能拿。
     * <p>
     * <b>两条时间线在这里各占一个工具</b>（口径见 {@code MedicationPlan} 与 {@code ElderReminder}）：
     * 这件主答「今天该吃的药」，那件主答「今天要做的提醒」。
     * 但<b>两条都得顺带带上另一条</b>（2026-09-22 少爷定）：老人口中这两件事说法几乎一样
     * （「今天还有什么没办」），他自己也分不清——在他那儿它们就是同一件事的两个部分。
     * 只答一条，他会以为另一条不存在。<b>所以"主答谁"只决定先说哪一句，不决定说不说。</b>
     * <p>
     * <b>「没吃」的口径</b>：待服用与已错过都算没吃——后者是系统判定的漏服，
     * 对老人来说同样是"这顿没吃"，而且是他最需要听见的那一条。
     * 跳过与取消的既不算吃了、也不算没吃：那是他（或系统按他的意思）主动不做的一顿，
     * 再念一遍等于提醒他去做一件已经决定不做的事（整种药没货时今天剩下的待服会被取消）。
     */
    private String queryMedicationPlan(Long userId) {
        TodayDoses doses = todayDoses(userId);
        List<Map<String, Object>> remaining = doses.remaining();
        List<Map<String, Object>> taken = doses.taken();
        TodayReminders reminders = todayReminders(userId);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", LocalDate.now(BUSINESS_ZONE).toString());
        data.put("remainingCount", remaining.size());
        data.put("takenCount", taken.size());
        data.put("remaining", remaining);
        data.put("taken", taken);
        // 另一条线（今天要做的事）也放进 data：模型看得见才念得出
        data.put("reminderCount", reminders.pending().size());
        data.put("reminders", reminders.pending());

        if (remaining.isEmpty()) {
            if (taken.isEmpty()) {
                // 「今天没有要吃的药」与「都吃完了」是两件事，别混成一句：
                // 前者多半是他还没排过计划，后者是他今天真的很乖 —— 老人会追问「那我该吃啥」
                return jsonResult(true,
                        joinSentences("今天的用药日历上还没有要吃的药", remindersTail(reminders)), data);
            }
            return jsonResult(true,
                    joinSentences("今天的药都吃完了", remindersTail(reminders)), data);
        }
        return jsonResult(true,
                joinSentences("今天还有 " + remaining.size() + " 顿药没吃", remindersTail(reminders)), data);
    }

    /** 今天用药日历的两侧：还没吃的（待服 + 漏服）、已经吃过的 */
    private record TodayDoses(List<Map<String, Object>> remaining, List<Map<String, Object>> taken) {
    }

    /**
     * 今天的用药日历，分「还没吃」「已经吃过」两侧。
     * <p>
     * 单拎出来是因为<b>两条线都要用到它</b>：查用药日历的那件工具主答它，
     * 查提醒的那件工具也要顺带报一句（见 {@link #dosesTail}）。
     */
    private TodayDoses todayDoses(Long userId) {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        // 日期必须用业务时区：medication_plan.plan_date 是按 Asia/Shanghai 写入的，
        // 而容器跑在 UTC —— 裸 now() 在北京 0~8 点会把「昨天」当成今天（口径见项目时区约定）
        List<MedicationPlan> plans = planService.list(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getPlanDate, today));

        // 一行一行按一天的顺序念：上午 → 中午 → 晚上 → 睡前。
        // 刻意不用 SQL 的 order by time_slot —— 那是按字母排的，念出来成了
        // 「睡前、晚上、上午、中午」，老人听着就是乱的
        List<MedicationPlan> ordered = new ArrayList<>(plans == null ? List.of() : plans);
        ordered.sort((a, b) -> Integer.compare(slotOrder(a), slotOrder(b)));

        List<Map<String, Object>> remaining = new ArrayList<>();
        List<Map<String, Object>> taken = new ArrayList<>();
        for (MedicationPlan plan : ordered) {
            String status = plan.getStatus() == null
                    ? MedicationPlan.Status.PENDING.getCode() : plan.getStatus();
            if (MedicationPlan.Status.TAKEN.getCode().equals(status)) {
                taken.add(planRow(plan, status));
            } else if (MedicationPlan.Status.PENDING.getCode().equals(status)
                    || MedicationPlan.Status.MISSED.getCode().equals(status)) {
                remaining.add(planRow(plan, status));
            }
        }
        return new TodayDoses(remaining, taken);
    }

    /**
     * 「另一条线」的那一句：今天还有哪些待办提醒。
     * <p>
     * 两条线各占一件工具，但老人分不清，所以两边都要顺带把另一条报一下
     * （见 {@link #queryMedicationPlan} 的说明）。没有就返回空串，让调用方什么都不加。
     */
    private String remindersTail(TodayReminders reminders) {
        List<Map<String, Object>> pending = reminders.pending();
        if (pending.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> item : pending) {
            parts.add(item.get("timeLabel") + " " + item.get("content"));
        }
        return "另外，您今天还有 " + parts.size() + " 条提醒：" + String.join("、", parts);
    }

    /**
     * 「另一条线」的那一句：今天的药还有几顿没吃。
     * <p>
     * 与 {@link #remindersTail} 对称。注意这里说的是「顿」而不是「件事」——
     * 两条线在老人耳朵里都是"吃药的提醒"，但"哪顿没吃"只有日历答得出来。
     */
    private String dosesTail(TodayDoses doses) {
        List<Map<String, Object>> remaining = doses.remaining();
        if (remaining.isEmpty()) {
            return doses.taken().isEmpty() ? "" : "另外，今天的药都吃完了";
        }
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> row : remaining) {
            Object label = row.getOrDefault("timeSlotLabel", row.get("timeSlot"));
            Object drug = row.get("drugName");
            parts.add(drug == null ? String.valueOf(label) : label + " " + drug);
        }
        return "另外，今天的药还有 " + remaining.size() + " 顿没吃：" + String.join("、", parts);
    }

    /** 把两句话拼成一段；空的那句直接不要（别留下一个光秃秃的句号） */
    private static String joinSentences(String first, String second) {
        if (second == null || second.isBlank()) {
            return first;
        }
        return first + "。" + second;
    }

    /** 日历里一行的先后：上午 → 中午 → 晚上 → 睡前（认不出的时段归到最前，不编顺序） */
    private static int slotOrder(MedicationPlan plan) {
        return MedicationPlan.TimeSlot.fromCode(plan.getTimeSlot()).ordinal();
    }

    /**
     * 用药日历上的一行：时段 + 药名 + 该吃多少 + 状态。
     * <p>
     * 这几样正是模型念给老人听时要用的，所以在这里就拼成人话能直接用的形状
     * （模型看不到数据库，它只知道返回了什么）。
     */
    private Map<String, Object> planRow(MedicationPlan plan, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("timeSlot", plan.getTimeSlot());
        // 认不出的时段不念：slotLabel 对认不出的值返回「新时间」，
        // 那是给"新排的提醒"用的说法，塞进日历里会把老人绕晕（见 ReminderTimeResolver#isKnownSlot）
        if (ReminderTimeResolver.isKnownSlot(plan.getTimeSlot())) {
            row.put("timeSlotLabel", ReminderTimeResolver.slotLabel(plan.getTimeSlot()));
        }
        String drugName = drugNameOfPlan(plan.getDrugId());
        if (!drugName.isBlank()) {
            row.put("drugName", drugName);
        }
        if (plan.getDosageAtTime() != null && !plan.getDosageAtTime().isBlank()) {
            row.put("dosage", plan.getDosageAtTime());
        }
        row.put("status", status);
        row.put("statusLabel", MedicationPlan.Status.fromCode(status).getDescription());
        return row;
    }

    /**
     * 日历那一行是哪件药。
     * <p>
     * 认不出就返回<b>空串，不编名字</b>：药名是老人唯一能核对的东西，
     * 给他念一句「未知药品」等于告诉他"这行不用管"——而那一行很可能正是他漏掉的那顿。
     * 空着不填，模型就只能说"有一条没写药名的"，比编一个假名诚实。
     */
    private String drugNameOfPlan(Long drugId) {
        if (drugId == null) {
            return "";
        }
        DrugBase drug = drugBaseMapper.selectById(drugId);
        if (drug == null) {
            return "";
        }
        String name = DrugDisplayName.ofDrug(drug.getCommonName(), drug.getGenericName(),
                drug.getTradeName());
        return DrugDisplayName.isUnknown(name) ? "" : name;
    }

    /**
     * 取消定时提醒。
     * <p>
     * reminderId 与 content 至少给一个。按内容匹配时若命中多条，<b>不替老人做选择</b>，
     * 把候选项列回去让模型追问是哪一条——取消错了老人可能就错过吃药。
     */
    private String cancelReminder(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        Integer reminderId = intOf(args, "reminderId");
        String keyword = textOf(args, "content");

        if (reminderId != null) {
            boolean ok = elderReminderService.cancel(userId, reminderId.longValue());
            if (ok) {
                logger.info("AI 取消提醒成功 - userId: {}, reminderId: {}", userId, reminderId);
                return jsonResult(true, "已经帮您取消了这条提醒",
                        Map.of("reminderId", reminderId));
            }
            return jsonResult(false, "没找到这条提醒，可能已经完成或取消了");
        }

        if (keyword.isEmpty()) {
            return jsonResult(false, "我不知道您想取消哪一条，您说一下要取消的是哪件事？");
        }

        LocalDateTime from = LocalDate.now(BUSINESS_ZONE).atStartOfDay();
        List<ElderReminder> candidates = elderReminderService.listUpcoming(userId, from, MATCH_LIMIT);
        List<ElderReminder> matched = new ArrayList<>();
        if (candidates != null) {
            for (ElderReminder reminder : candidates) {
                String content = reminder.getContent() == null ? "" : reminder.getContent();
                if (content.contains(keyword) || keyword.contains(content)) {
                    matched.add(reminder);
                }
            }
        }

        if (matched.isEmpty()) {
            return jsonResult(false, "今天和之后都没有找到和「" + keyword + "」有关的提醒");
        }
        if (matched.size() > 1) {
            List<Map<String, Object>> options = new ArrayList<>();
            for (ElderReminder reminder : matched) {
                Map<String, Object> option = new LinkedHashMap<>();
                option.put("reminderId", reminder.getId());
                option.put("time", reminder.getRemindAt().format(ABS_TIME_FMT));
                option.put("content", reminder.getContent());
                // 重复的提醒要在这里标出来：同一条「每天吃药」只有一行，不会因为重复
                // 就把候选撑成好几条（这正是「一行 = 一个疗程」换来的好处），
                // 但老人得知道取消掉的是整段疗程而不是今天这一次
                putRepeatFlag(option, reminder);
                options.add(option);
            }
            return jsonResult(false, "跟「" + keyword + "」有关的提醒有好几条，您说的是取消哪一条？",
                    Map.of("candidates", options));
        }

        ElderReminder target = matched.get(0);
        boolean ok = elderReminderService.cancel(userId, target.getId());
        if (!ok) {
            return jsonResult(false, "这条提醒已经完成或取消了");
        }
        logger.info("AI 按内容取消提醒成功 - userId: {}, reminderId: {}", userId, target.getId());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reminderId", target.getId());
        data.put("content", target.getContent());
        putRepeatFlag(data, target);
        // 重复提醒要说明「以后都不提醒了」：老人说的是「取消晚饭后那个提醒」，
        // 若只回一句「已经取消了」，他分不清是停了今天还是停了整段疗程（实际是整段）
        String prefix = ElderReminder.RepeatType.isRepeating(target.getRepeatType())
                ? "已经取消了每天提醒您「" : "已经取消了「";
        return jsonResult(true, prefix + target.getContent() + "」这条提醒", data);
    }

    // ── 已服药（「标记漏服」已于 2026-09-25 删除，这个方向只剩它了）──────────

    /**
     * 标记已服用。
     * <p>
     * 动作是 {@code confirm}（{@code PlanService} 支持 confirm/skip/undo 三种），
     * 成功后该条计划完成并扣减药箱数量。
     * <p>
     * <b>要销的是哪几条不由这里找</b>：2026-09-24 起改成由编排器按屏幕上下文锁定 id 传进来
     * （见下面的 planIds / reminderIds），工具不再自己按药名去"今天全天"里凑 ——
     * 那样找出来的可能是他没在看、也没在说的另一顿。
     * <p>
     * <b>同一次吃药可能留下两份记录</b>：{@code medication_plan}（这个药在计划里）与
     * {@code elder_reminder}（老人用语音说的「1 小时后提醒我吃降压药」建的那条，不在计划表里）。
     * 老人说「我吃过了」时，他心里指的是「刚才那条提醒」，不是数据库哪一行，
     * 所以两份都要收尾——只销计划的话，那条提醒会永远挂在 pending，
     * 15 分钟后被催办问「完成了吗？」，而老人怎么答都销不掉。
     * <p>
     * 顺序是<b>先提醒后计划</b>：提醒那边不可能失败（条件更新，失败即已被处理），
     * 而计划确认可能抛异常。反过来先做计划的话，一旦计划失败，提醒仍挂着继续催办，
     * 老人刚被告知「记下了」又被问「完成了吗」，只会觉得这东西坏了。
     */
    private String markDoseTaken(Long userId, String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        // 要销的是哪几条，由编排器**在确认之前**按屏幕上下文定好（见 VoiceCommandService#dispatch）。
        // 工具这边不再自己去"今天全天里找名字对得上的那一顿"（2026-09-24 少爷口径）——
        // 那样找出来的可能是他没有在看、也没有在说的另一顿。
        List<Long> planIds = longIdsOf(args, TookMedicineSlotDraft.PLAN_IDS);
        List<Long> reminderIds = longIdsOf(args, TookMedicineSlotDraft.REMINDER_IDS);

        // 一条都没锁定 → 一个字段都不动。
        // 走到这里只有两种情形，而两种都不该替他猜：
        //   · 屏幕上没有到点窗 —— 他那句「我吃了」不是在回应任何提醒，本来就该按答非所问处理；
        //   · 窗里的那几行都已经过了这顿 —— 那是补服，归家属那条路（老人端不给补）。
        if (planIds.isEmpty() && reminderIds.isEmpty()) {
            logger.info("销账没有可销的候选（无窗或已过这顿），一个字段都不动 - userId: {}, 药名: {}",
                    userId, textOf(args, "drugName"));
            return jsonResult(false, NOTHING_RECORDABLE_REPLY);
        }

        List<String> donePlanLabels = new ArrayList<>();
        List<Map<String, Object>> donePlanData = new ArrayList<>();
        for (Long planId : planIds) {
            MedicationPlan plan = planService.getById(planId);
            // 二次校验：从"锁定住哪一条"到"真的落库"之间隔着老人点头那几秒。
            // 这期间它可能已经被点了按钮、或被另一个请求销掉 —— 状态不再是"待服"就跳过。
            // 跳过而不是报错：他点头要办的事另有登记，多销一次（或把一条已取消的顿说成"吃过了"）才是真错。
            if (!stillConfirmable(plan, userId)) {
                logger.info("销账跳过一条（已不是待服状态）- userId: {}, planId: {}", userId, planId);
                continue;
            }
            planService.executeMedicationAction(plan.getId(), userId, "confirm");
            donePlanLabels.add(planLabel(plan));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("planId", plan.getId());
            row.put("drugName", drugNamesOf(plan).stream().findFirst().orElse(UNKNOWN_DRUG_LABEL));
            row.put("timeSlot", plan.getTimeSlot());
            donePlanData.add(row);
        }

        List<String> doneReminderLabels = new ArrayList<>();
        for (Long reminderId : reminderIds) {
            ElderReminder reminder = elderReminderService.findById(userId, reminderId);
            if (reminder == null) {
                continue;
            }
            // 语音建的提醒不在用药计划表里（「1 小时后提醒我吃降压药」）：它没有"已服用"这种状态，
            // 收尾就是把这条提醒标成已完成。失败不抛异常（见 markReminderDone）
            if (markReminderDone(userId, reminder) != null) {
                doneReminderLabels.add(reminder.getContent());
            }
        }

        if (donePlanLabels.isEmpty() && doneReminderLabels.isEmpty()) {
            logger.info("销账一条都没销成 - userId: {}, planIds: {}, reminderIds: {}",
                    userId, planIds, reminderIds);
            return jsonResult(false, NOTHING_RECORDABLE_REPLY);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        if (!donePlanData.isEmpty()) {
            data.put("doses", donePlanData);
            data.put("planId", donePlanData.get(0).get("planId"));
            data.put("drugName", donePlanData.get(0).get("drugName"));
            data.put("timeSlot", donePlanData.get(0).get("timeSlot"));
        }
        if (!doneReminderLabels.isEmpty()) {
            data.put("content", String.join("、", doneReminderLabels));
        }
        logger.info("AI 标记已服用成功 - userId: {}, 用药 {} 条, 提醒 {} 条",
                userId, donePlanLabels.size(), doneReminderLabels.size());
        return jsonResult(true, takenReply(donePlanLabels, doneReminderLabels), data);
    }

    /**
     * 销账成功之后念给他的那一句。
     * <p>
     * <b>单条与多条分开写</b>：只记一件事时念得细一点（名字 + 哪一顿），他听完就知道记的是这一顿；
     * 而「全都吃了」那种一次好几条的，逐条念一遍会让这句话长得像清单 ——
     * 他已经明确说过"全都"，只需要听到"都记上了"。
     */
    private String takenReply(List<String> planLabels, List<String> reminderLabels) {
        List<String> all = new ArrayList<>(planLabels);
        all.addAll(reminderLabels);
        if (all.size() == 1) {
            return "已经记下「" + all.get(0) + "」了";
        }
        return "已经记下这几样都完成了：" + String.join("、", all);
    }

    /** 「阿司匹林肠溶片（早上）」——话术与确认句共用，两处不能各念一套 */
    private String planLabel(MedicationPlan plan) {
        String name = drugNamesOf(plan).stream().findFirst().orElse(UNKNOWN_DRUG_LABEL);
        String slot = describeTimeSlot(plan.getTimeSlot());
        return slot == null || slot.isBlank() ? name : name + "（" + slot + "）";
    }

    /**
     * 这一条此刻还销得动吗（相对"待服"，且属于今天）。
     * <p>
     * 销账这条路<b>不走 {@link DoseTimeline#recordableDoseNow}</b>：闸门在编排器那一侧已经
     * 按屏幕上的档位把过了（窗里过的顿根本不进候选）。这里只防一种竞态 ——
     * 老人点头这几秒里它被别的请求改掉了。再卡一道时间，会出现
     * "他点头时窗里那行还在、真落库时刚好过了 15:00 就被拒"这种他无从理解的失败。
     */
    private boolean stillConfirmable(MedicationPlan plan, Long userId) {
        if (plan == null || !userId.equals(plan.getUserId())) {
            return false;
        }
        if (!LocalDate.now(BUSINESS_ZONE).equals(plan.getPlanDate())) {
            return false;
        }
        return DOSE_STILL_DUE_STATUSES.contains(plan.getStatus());
    }

    /** 参数里那一串 id（没有就给空表；不是数组、或元素不是数字都不算） */
    private static List<Long> longIdsOf(JsonNode args, String key) {
        List<Long> ids = new ArrayList<>();
        if (args == null) {
            return ids;
        }
        JsonNode node = args.get(key);
        if (node == null || !node.isArray()) {
            return ids;
        }
        for (JsonNode item : node) {
            if (item != null && item.canConvertToLong()) {
                ids.add(item.asLong());
            }
        }
        return ids;
    }

    /**
     * 屏幕上那个到点窗里，<b>此刻还让老人自己销账</b>的那几行（2026-09-24 少爷定口径）。
     * <p>
     * <b>这是销账唯一的候选来源</b>，取代了从前那个「这个药今天还剩哪几顿」的
     * {@code ambiguousDoseSlots}。两者差在<b>问的是谁</b>：
     * <ul>
     *   <li>旧的问"数据库"：今天全天待服的计划里，名字对得上这个药的有几顿 ——
     *       于是老人明明在回应屏幕上那条提醒，系统却可能挑到另一顿去销；</li>
     *   <li>新的问"屏幕"：老人按下麦克风那一刻，弹窗里摆着哪几行。他答的是眼前这一件事，
     *       系统就只在这一件事里做。</li>
     * </ul>
     * 屏幕上一个窗都没有时返回空表 —— 那一句「我吃了」就不该被当成销账
     * （少爷原话：「没有上下文，老人说我吃了，AI 不应该做任何动作」）。
     * <p>
     * <b>只读</b>：在二次确认与执行之前调用，把候选摆出来问一句「您说的是哪一条？」
     * <p>
     * <b>已经过了这顿的不进候选</b>：窗里那一行若已到"已通知家属"那一档，
     * 说明这顿走了补服那条路（家属确认），老人自己再记就等于把"晚了几小时"写成"按时吃了"。
     *
     * @param context 老人按下麦克风那一刻屏幕上的东西（见 {@link ScreenContext}）
     * @return 候选行（可能为空）。每一项形如
     *         {@code {"planId":12,"drugName":"阿司匹林肠溶片","timeSlot":"morning","label":"阿司匹林肠溶片（早上）"}}
     *         或 {@code {"reminderId":34,"label":"吃降压药"}}；
     *         两种都带 {@code label}（念给老人听的整句），草稿据此合并选中结果
     */
    @Override
    public List<Map<String, Object>> recordableDoseRows(Long userId, ScreenContext context,
                                                        LocalDateTime now) {
        if (userId == null || context == null || now == null || !context.hasItems()) {
            return List.of();
        }
        LocalTime nowTime = now.toLocalTime();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ScreenContext.ScreenItem item : context.items()) {
            if (item == null || item.refId() == null) {
                // 过期/缺药那类告警行：它没有唯一对应的那一行（一行可能并了好几盒药），
                // 而且"我吃了"跟"这盒过期了"本来也不是同一件事
                continue;
            }
            if ("plan".equals(item.kind())) {
                MedicationPlan plan = planService.getById(item.refId());
                if (isRecordablePlan(plan, userId, nowTime)) {
                    rows.add(planRow(plan));
                }
            } else if ("reminder".equals(item.kind())) {
                ElderReminder reminder = elderReminderService.findById(userId, item.refId());
                if (isRecordableReminder(reminder, userId, now)) {
                    rows.add(reminderRow(reminder));
                }
            }
        }
        if (!rows.isEmpty()) {
            logger.info("屏幕上此刻可销的行 - userId: {}, 共 {} 条", userId, rows.size());
        }
        return rows;
    }

    /**
     * 屏幕上这一行（用药计划）此刻还让老人自己记吗。
     * <p>
     * 两条判据，方向都是"宁可不给记"：
     * <ol>
     *   <li>{@link #stillConfirmable} —— 是他本人的、属于今天、且还没被办掉。
     *       最后那一条防的是"窗里摆着一条已经点过按钮的行"（前端刷新有延迟）；</li>
     *   <li>落在 {@code [T-10, T+15)} 里 —— 上界就是本轮新定的那条：<b>过了这顿归家属</b>。</li>
     * </ol>
     * <b>为什么"属于今天"要卡得这么死</b>：到点窗的回看窗口是 24 小时，窗里可能摆着
     * 昨天深夜那一顿。它当然早过了这顿，可单靠时刻判据会误伤 ——
     * 昨天 21:00 那一顿，对着"今天 21:00"看，仍然落在窗口里。
     */
    private boolean isRecordablePlan(MedicationPlan plan, Long userId, LocalTime now) {
        return stillConfirmable(plan, userId) && DoseTimeline.recordableDoseNow(plan.getTimeSlot(), now);
    }

    /**
     * 屏幕上这一行（定时提醒）此刻还让老人自己收尾吗。
     * <p>
     * 比用药计划多一条判据：<b>只认吃药相关的提醒</b>。老人说「我吃了」销不掉「喝水」「复诊」——
     * 那两件事他不是这个意思，而销掉之后他再也收不到那一声。
     * 判据取 {@link #isMedicationReminder}，与从前那条链路用的是同一份。
     */
    private boolean isRecordableReminder(ElderReminder reminder, Long userId, LocalDateTime now) {
        if (reminder == null || !userId.equals(reminder.getUserId())) {
            return false;
        }
        if (!ElderReminder.Status.PENDING.getCode().equals(reminder.getStatus())) {
            return false;
        }
        if (!isMedicationReminder(reminder)) {
            return false;
        }
        return DoseTimeline.recordableDoseNow(reminder.getRemindAt(), now);
    }

    /** 候选行 → 给草稿看的形状。{@code label} 是念给老人听的，{@code planId} 是执行时唯一的锚点 */
    private Map<String, Object> planRow(MedicationPlan plan) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("planId", plan.getId());
        row.put("drugName", drugNamesOf(plan).stream().findFirst().orElse(UNKNOWN_DRUG_LABEL));
        row.put("timeSlot", plan.getTimeSlot());
        row.put("label", planLabel(plan));
        return row;
    }

    /** 同 {@link #planRow}，指向 {@code elder_reminder} 那一行（语音建的提醒不在用药计划里） */
    private Map<String, Object> reminderRow(ElderReminder reminder) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("reminderId", reminder.getId());
        row.put("label", reminder.getContent());
        return row;
    }

    // ── 「我忘了吃」该回他哪一句（S4，2026-09-25 少爷定稿）──────────────────────

    @Override
    public Optional<String> doseWindowReply(Long userId, Map<String, Object> args,
                                            ScreenContext context, LocalDateTime now) {
        if (userId == null || now == null) {
            return Optional.empty();
        }
        String drugName = cleanSpokenName(mapText(args, "drugName"));
        String timeSlot = mapText(args, "timeSlot");

        // ① 屏幕上摆着到点窗 —— 档位是后端算好、前端原样带回来的，他多半正看着那一行说话。
        ReminderStage onScreen = stageOnScreen(context, drugName);
        if (onScreen != null) {
            return Optional.of(DoseTimeline.doseWindowReply(onScreen));
        }

        // ② 没有窗：按他说的药名 / 时段去今天的剂量里找这一顿。
        //    两样都拿不到时**不猜**（见接口上的说明）：没有窗、又不知道是哪一盒药，
        //    任何一句都是在替他编 —— 与销账那条路同一条尺子。
        if ((drugName == null || drugName.isBlank()) && (timeSlot == null || timeSlot.isBlank())) {
            return Optional.empty();
        }
        return closestDoseAt(userId, drugName, timeSlot, now)
                .map(at -> DoseTimeline.doseWindowReply(at, now));
    }

    /**
     * 屏幕上那一行此刻的档位；窗没开、或用不上任何一行时返回 {@code null}。
     * <p>
     * <b>只认 {@code plan} / {@code reminder} 两种行</b>：{@code alert} 那一行是
     * 「有药过期了 / 快吃完了」，它不是"这一顿"。
     * <p>
     * 档位那一串由前端原样带回，用 {@link ReminderStage#fromCode} 翻回枚举 ——
     * 它认不出时给 {@link ReminderStage#NONE}，而 NONE 正好就是"还没到服药时间"，
     * 也就是这三句里最保守的那一句：不催他、也不惊动家属。
     * <p>
     * 他报了药名就只在那几行里找名字对得上的；一行都对不上时返回 null，
     * 让调用方退到"按药名去今天的剂量里找"那一步 —— 他那句话也可能指的是别处那一顿。
     */
    private ReminderStage stageOnScreen(ScreenContext context, String drugName) {
        if (context == null || !context.hasItems()) {
            return null;
        }
        for (ScreenContext.ScreenItem item : context.items()) {
            if (item == null || item.stage() == null || item.stage().isBlank()) {
                continue;
            }
            if (!"plan".equals(item.kind()) && !"reminder".equals(item.kind())) {
                continue;
            }
            if (drugName != null && !drugName.isBlank() && !screenRowMentions(item, drugName)) {
                continue;
            }
            return ReminderStage.fromCode(item.stage());
        }
        return null;
    }

    /** 屏幕上这一行是不是在说这件药：先看它登记的药名，再看它显示出来的正文 */
    private boolean screenRowMentions(ScreenContext.ScreenItem item, String drugName) {
        List<String> names = item.drugNames();
        if (names != null) {
            for (String name : names) {
                if (name != null && (name.contains(drugName) || drugName.contains(name))) {
                    return true;
                }
            }
        }
        // 提醒行可能没登记药名（「提醒我吃降压药」建的时候名字没抽出来）：退一步看它的正文
        return item.label() != null && item.label().contains(drugName);
    }

    /**
     * 今天最像"他说的那一顿"的那个时刻。
     * <p>
     * <b>两条线都捞</b>（用药日历 {@code medication_plan} 与用药提醒 {@code elder_reminder}）：
     * 医生开的混搭药进不了药箱、只能走提醒那条线，两条线都是医嘱执行情况，不能只认一条。
     * 他说了时段（「早上那顿没吃」）就只在这个时段里找 —— 那句话里的「早上」正是判据。
     * <p>
     * <b>挑法（三档，先紧后松）</b>：
     * <ol>
     *   <li>有哪一顿正处在"还能吃"那一段（提前提醒 / 到点 / 再次提醒）⇒ 取最早的那一顿。
     *       那是他此刻最该吃、也最可能在说的那一顿；</li>
     *   <li>都没有 ⇒ 取"此刻之前最近的一顿"（他自认漏了，多半说的是已经过去的那顿）；</li>
     *   <li>连一顿过去的都没有（今天这几顿都还没到点）⇒ 取最早的一顿，
     *       于是回他「还未到这个药品的服药时间」——这正是对的那一句。</li>
     * </ol>
     * <b>不排除已服用/已跳过的那几行</b>：这里只回答"这一顿现在处在哪一档"，
     * 不判断他到底吃没吃；按状态筛会引入第二份口径，而两份口径迟早分叉。
     */
    private Optional<LocalDateTime> closestDoseAt(Long userId, String drugName, String timeSlot,
                                                  LocalDateTime now) {
        List<LocalDateTime> doses = new ArrayList<>(
                todayPlanDoseTimes(userId, drugName, timeSlot, now));
        doses.addAll(todayMedicationReminderTimes(userId, drugName, now));
        if (doses.isEmpty()) {
            return Optional.empty();
        }
        doses.sort(Comparator.naturalOrder());
        LocalDateTime inPlayEarliest = null;
        LocalDateTime latestPast = null;
        for (LocalDateTime at : doses) {
            ReminderStage stage = DoseTimeline.stageOf(at, now);
            if (stage == ReminderStage.NOTIFY_FAMILY) {
                latestPast = at;
            } else if (stage != ReminderStage.NONE && inPlayEarliest == null) {
                inPlayEarliest = at;
            }
        }
        if (inPlayEarliest != null) {
            return Optional.of(inPlayEarliest);
        }
        if (latestPast != null) {
            return Optional.of(latestPast);
        }
        return Optional.of(doses.get(0));
    }

    /** 今天用药日历上这件药各顿的到点时刻（时段是固定钟点，见 {@link DoseTimeline#doseAt}） */
    private List<LocalDateTime> todayPlanDoseTimes(Long userId, String drugName, String timeSlot,
                                                   LocalDateTime now) {
        List<MedicationPlan> plans = planService.list(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getPlanDate, now.toLocalDate()));
        List<LocalDateTime> times = new ArrayList<>();
        for (MedicationPlan plan : plans) {
            if (plan == null) {
                continue;
            }
            if (timeSlot != null && !timeSlot.isBlank() && !timeSlot.equals(plan.getTimeSlot())) {
                continue;
            }
            if (drugName != null && !drugName.isBlank() && !planMentions(plan, drugName)) {
                continue;
            }
            LocalDateTime at = DoseTimeline.doseAt(plan.getPlanDate(), plan.getTimeSlot());
            if (at != null) {
                times.add(at);
            }
        }
        return times;
    }

    /** 今天这批提醒里、吃药相关那几条的到点时刻 */
    private List<LocalDateTime> todayMedicationReminderTimes(Long userId, String drugName,
                                                             LocalDateTime now) {
        List<ElderReminder> reminders = elderReminderService.listByDate(userId, now.toLocalDate());
        List<LocalDateTime> times = new ArrayList<>();
        for (ElderReminder reminder : reminders) {
            if (reminder == null || reminder.getRemindAt() == null || !isMedicationReminder(reminder)) {
                continue;
            }
            if (drugName != null && !drugName.isBlank() && !reminderMentions(reminder, drugName)) {
                continue;
            }
            times.add(reminder.getRemindAt());
        }
        return times;
    }

    /** 这一行计划是不是在说这件药（药名要回药品库取，判据同 {@link #drugNamesOf}） */
    private boolean planMentions(MedicationPlan plan, String drugName) {
        for (String name : drugNamesOf(plan)) {
            if (name != null && (name.contains(drugName) || drugName.contains(name))) {
                return true;
            }
        }
        return false;
    }

    /** 这条提醒是不是在说这件药：先看建的时候存的药名，再看它的正文 */
    private boolean reminderMentions(ElderReminder reminder, String drugName) {
        String stored = reminder.getDrugName();
        if (stored != null && !stored.isBlank()
                && (stored.contains(drugName) || drugName.contains(stored))) {
            return true;
        }
        String content = reminder.getContent();
        return content != null && content.contains(drugName);
    }

    // ── 「我吃过了」顺带收尾定时提醒（T6-7）─────────────────────────────────

    /**
     * 收尾一条提醒，成功返回它，失败返回 null。
     * <p>
     * 失败不抛异常：提醒没销掉只意味着待会儿还会被催一次，
     * 而抛出去会把「计划已经标成已服」这件事也一起说成失败，那是更坏的结果。
     */
    private ElderReminder markReminderDone(Long userId, ElderReminder reminder) {
        if (!elderReminderService.markDone(userId, reminder.getId())) {
            logger.warn("收尾定时提醒未生效（可能已被处理）- userId: {}, reminderId: {}",
                    userId, reminder.getId());
            return null;
        }
        logger.info("AI 标记已服用时顺带收尾提醒 - userId: {}, reminderId: {}, 正文: {}",
                userId, reminder.getId(), reminder.getContent());
        return reminder;
    }

    /**
     * <b>「哪些提醒能被这次『我吃了』销掉」这件事，现在由屏幕上的那一行直接决定</b>
     * （2026-09-24 少爷定口径，见 {@link #recordableDoseRows}）。
     * <p>
     * 这里从前有两个方法：{@code findClosableReminders}（按药名去今天全天找能收尾的提醒）、
     * {@code describeReminders}（把那份候选列给模型转述）。它们是
     * <b>"AI 自己满世界找该销谁的账"</b>那个形状的另一半 —— 老人明明在回应屏幕上那一条，
     * 系统却可能挑到别处去；本轮一并撤掉，理由有两条：
     * <ul>
     *   <li>候选改为只认<b>屏幕上摆着的那一行</b>：他正看着它、正说着它；</li>
     *   <li>「认不准是哪一条」当面问他（见 {@link TookMedicineSlotDraft}），
     *       不再把一份候选清单丢给模型转述 —— 那种转述老人既听不清也答不上。</li>
     * </ul>
     * 留下来的 {@link #isMedicationReminder} 仍在用：判断一行提醒是不是"吃药的事"
     * （「喝水」「复诊」不能被一句「我吃了」销掉）。
     */

    /**
     * 「吃药相关」的提醒 —— 判据已收进 {@link MedicationReminderJudge#isMedication}。
     * <p>
     * 保留这个私有壳子只是让本类里几处调用点短一些；<b>判据本体不在这里</b>：
     * 老人端按钮、{@code ElderReminderController}、{@code ElderReminderServiceImpl#markDone}
     * 都要问同一个问题，各写一份就必然分叉（2026-09-24 少爷要求"堵死所有入口"时统一掉的）。
     */
    private boolean isMedicationReminder(ElderReminder reminder) {
        return MedicationReminderJudge.isMedication(reminder.getContent(), reminder.getDrugName());
    }

    /** 时段代码转老人听得懂的说法（别把 morning 念给老人听） */
    private String describeTimeSlot(String timeSlot) {
        if (timeSlot == null) {
            return "这次";
        }
        switch (timeSlot) {
            case "morning": return "上午";
            case "noon": return "中午";
            case "evening": return "晚上";
            case "before_bed": return "睡前";
            default: return "这次";
        }
    }

    /**
     * 解析用药计划对应的药品名。
     * <p>
     * 计划表本身不存药名（只有 {@code drug_id}），名字要从药品库取。
     * 药品库里药品被删或计划没关联到药品时返回空列表——
     * 调用方据此拒绝「未指定药名」的模糊匹配，而不是瞎认一个。
     * <p>
     * 为什么返回<b>全部</b>叫法而不是一个（#42）：老人嘴里说的是哪个名字不由我们决定。
     * 屏幕上写的是俗名，他大概率念俗名；也可能念药盒上的通用名。只认一个名字，
     * 另一种说法就会被判成「没有这一件」，他反复说都销不掉这次服药 ——
     * 而「销不掉」在下一次扫描时会变成一条漏服记录发给家属。
     * 显示（念给他听）取第一个，与屏幕同名。
     */
    private List<String> drugNamesOf(MedicationPlan plan) {
        if (plan.getDrugId() == null) {
            return List.of();
        }
        DrugBase drug = drugBaseMapper.selectById(plan.getDrugId());
        if (drug == null) {
            return List.of();
        }
        return DrugDisplayName.orderedNames(
                drug.getCommonName(), drug.getGenericName(), drug.getTradeName());
    }

    // ── 参数提取 ────────────────────────────────────────────────────────────

    /**
     * 从 {@code Map} 形态的参数里取一个字符串；缺失 / null / 空白都返回空串。
     * <p>
     * 与 {@link #textOf} 是同一条口径的两种载体：{@link #textOf} 读的是模型给的 {@code JsonNode}，
     * 这里读的是规则层给的 {@code Map}（见 {@code AiToolService#doseWindowReply}）。
     * 调用方一律按<b>空串</b>判断，不必到处判 null。
     */
    private static String mapText(Map<String, Object> args, String field) {
        if (args == null) {
            return "";
        }
        Object raw = args.get(field);
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    /** 取字符串参数；缺失/空白返回空串（调用方一律按空串判断，避免到处判 null） */
    private String textOf(JsonNode args, String field) {
        if (args == null) {
            return "";
        }
        JsonNode node = args.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.asText("").trim();
    }

    /**
     * 取数值参数（可用于小数）；缺失或非法返回 null。
     * <p>
     * 「一共多少」刻意用这个方法而不是 {@link #intOf}：药箱的 {@code total_quantity}
     * 是 {@code decimal(12,3)}，而模型给的可能是 {@code 18.0} 这种带小数点的数——
     * 走 {@code asInt()} 会被静默截断成 18（这次没事，但同样是「静默改掉老人说的数」）。
     */
    private BigDecimal decimalOf(JsonNode args, String field) {
        if (args == null) {
            return null;
        }
        JsonNode node = args.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        try {
            String text = node.asText("").trim();
            return text.isEmpty() ? null : new BigDecimal(text);
        } catch (NumberFormatException e) {
            logger.warn("参数 {} 不是合法数值: {}", field, node.asText());
            return null;
        }
    }

    /** 取整型参数；缺失或非法返回 null（区别于 0，0 会被上层当成「没给」） */
    private Integer intOf(JsonNode args, String field) {
        if (args == null) {
            return null;
        }
        JsonNode node = args.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asInt();
        }
        try {
            String text = node.asText("").trim();
            return text.isEmpty() ? null : Integer.valueOf(text);
        } catch (NumberFormatException e) {
            logger.warn("参数 {} 不是合法整数: {}", field, node.asText());
            return null;
        }
    }

    private JsonNode parseArgs(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.trim().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readTree(argumentsJson);
        } catch (Exception e) {
            logger.warn("工具参数 JSON 解析失败: {}", argumentsJson);
            return null;
        }
    }

    /**
     * 带路：只回答「去哪一页」，<b>一行库都不碰</b>。
     * <p>
     * 这是本项目第一个「不改数据、只改界面」的工具，它必须一直保持这个性质：
     * 跳页是老人随时能自己撤销的动作（点一下别的页签就回去了），
     * 一旦掺进任何写操作，「跳过去」就成了他不知情的副作用——而他并没让你动药箱。
     * <p>
     * 认不出模块 id 时返回一句如实的话、<b>不带 tab</b>：前端拿到空 tab 就不乱跳，
     * 他也知道系统没找到。比默默跳到一个不相干的页面强得多。
     */
    private String openModule(String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String moduleId = "";
        if (args != null) {
            JsonNode node = args.path("module");
            if (node.isTextual()) {
                moduleId = node.asText("").trim();
            }
        }
        Optional<AppModule> module = AppModule.byId(moduleId);
        if (module.isEmpty()) {
            logger.warn("open_module 收到不认识的模块: {}", moduleId);
            return jsonResult(false, "我没找到这个功能，您再说一次要去哪儿？");
        }
        AppModule target = module.get();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tab", target.id());
        data.put("label", target.label());
        // spot 为空串时前端不高亮任何东西——只跳页、不指路，这是几个页面的正常状态
        data.put("spot", target.spot() == null ? "" : target.spot());
        return jsonResult(true, AppModule.replyFor(target), data);
    }

    /**
     * 「每日一课」卡片上那两个按钮（播报 / 换一篇）。
     * <p>
     * 这里<b>不读课文、也不生成课文</b> —— 只把「按哪一个」交回前端，
     * 课文由卡片那条链路去念（见前端 {@code lessonSpeech.js}）。
     * 好处有两个：回话里不必塞几百字的课文（语音合成有长度上限，塞进去会念半截），
     * 也不必在后端再攒一套朗读逻辑（那会跟卡片按钮念出的声音不一样）。
     */
    private String dailyLessonAction(String argumentsJson) {
        JsonNode args = parseArgs(argumentsJson);
        String actionId = "";
        if (args != null) {
            JsonNode node = args.path("action");
            if (node.isTextual()) {
                actionId = node.asText("").trim();
            }
        }
        Optional<DailyLessonAction> action = DailyLessonAction.byId(actionId);
        if (action.isEmpty()) {
            logger.warn("daily_lesson_action 收到不认识的动作: {}", actionId);
            return jsonResult(false, "我没听清您要我念还是换一篇，您再说一次？");
        }
        DailyLessonAction target = action.get();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", target.id());
        data.put("label", target.label());
        return jsonResult(true, target.reply(), data);
    }

    private String jsonResult(boolean success, String message) {
        return jsonResult(success, message, null);
    }

    private String jsonResult(boolean success, String message, Object data) {
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", success);
            result.put("message", message);
            if (data != null) {
                result.put("data", data);
            }
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            return "{\"success\":false,\"message\":\"结果序列化失败\"}";
        }
    }
}
