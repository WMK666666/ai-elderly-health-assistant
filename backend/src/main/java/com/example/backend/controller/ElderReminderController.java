package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.model.dto.ElderReminderDTO;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.enums.ReminderStage;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.ai.MedicationReminderJudge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 老人端「定时提醒」控制器。
 * <p>
 * 为什么需要 HTTP 入口：提醒的送达靠 {@code elder_notification} + WebSocket，
 * 但推送只覆盖「页面此刻开着」。老人说「1 小时后提醒我吃降压药」时他多半不在看屏幕，
 * 期间完全可能关掉页面、切到别的 App。所以老人端还需要两个动作：
 * <ul>
 *   <li>{@code GET /due} —— 进页面时补拉「已到点但还没处理」的提醒，避免推送漏了就永远收不到</li>
 *   <li>{@code POST /{id}/done} —— 老人说「我吃过了」或点「我已完成」后把提醒收尾</li>
 * </ul>
 * 没有这两个入口时，提醒会一直挂在 pending，被调度反复催办，而老人<b>没有任何办法回应</b>。
 */
@RestController
@RequestMapping("/api/v1/elder/reminders")
public class ElderReminderController {

    private static final Logger logger = LoggerFactory.getLogger(ElderReminderController.class);


    private static final DateTimeFormatter DISPLAY_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 话术里只念钟点：「这条提醒 18:00 才到」，带上日期反而让老人去核对今天几号 */
    private static final DateTimeFormatter TIME_ONLY_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final ElderReminderService elderReminderService;

    public ElderReminderController(ElderReminderService elderReminderService) {
        this.elderReminderService = elderReminderService;
    }

    /**
     * 此刻该处理的提醒：已到点的，加上 {@code PRE_REMIND_MINUTES} 分钟内就要到点的，按提醒时刻升序。
     * <p>
     * 老人端在「登录后」和「页面重新可见时」各拉一次。返回空数组是正常情况，不是错误。
     * <p>
     * 往未来多看那 10 分钟是 2026-09-23 加的：提前提醒那一声（T-10）也要能在页面刚打开时
     * 就出现在弹窗里，否则老人得等几分钟、刷新一次才看见，那声"提前"就没意义了。
     */
    @GetMapping("/due")
    public ResponseResult<List<ElderReminderDTO>> listDue() {
        Long userId = getCurrentUserId();
        if (userId == null) {
            return ResponseResult.success(List.of());
        }
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        List<ElderReminder> due = elderReminderService.listDue(userId, now);
        List<ElderReminderDTO> result = new ArrayList<>();
        if (due != null) {
            for (ElderReminder reminder : due) {
                result.add(toDTO(reminder, now));
            }
        }
        logger.debug("补拉到点提醒 - userId: {}, 条数: {}", userId, result.size());
        return ResponseResult.success(result);
    }

    /**
     * 今天要提醒的事（含还没到点的）。
     * <p>
     * <b>它和 {@code /due} 的分工</b>：{@code /due} 只回「已经到点、还没处理」的，是给弹窗用的；
     * 这里是<b>整天</b>的清单，是给用药日历用的。两件事不能合并——
     * 晚上 8 点的提醒在早上就该出现在日历时间轴上（老人要能看到"今天一天都安排了什么"），
     * 但绝不能早上就弹窗催他。拿 {@code /due} 去当日历数据源，这些行会凭空消失。
     * <p>
     * 已取消 / 已过期的行不回（它们不占老人视线），已完成的行回（让他看到自己做过什么）。
     */
    @GetMapping("/today")
    public ResponseResult<List<ElderReminderDTO>> listToday() {
        Long userId = getCurrentUserId();
        if (userId == null) {
            return ResponseResult.success(List.of());
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        List<ElderReminder> reminders = elderReminderService.listByDate(userId, today);
        List<ElderReminderDTO> result = new ArrayList<>();
        if (reminders != null) {
            for (ElderReminder reminder : reminders) {
                result.add(toDTO(reminder, now));
            }
        }
        logger.debug("拉取今日定时提醒 - userId: {}, 日期: {}, 条数: {}", userId, today, result.size());
        return ResponseResult.success(result);
    }

    /**
     * 老人确认这条提醒已经完成。
     * <p>
     * 幂等：重复点或重复说不会出错，只是返回 {@code changed=false}。
     * 前端不需要为此弹报错——老人点了两下不构成「操作失败」。
     * <p>
     * <b>三种"记不上"，回话各不相同</b>（同一道闸门，判据在
     * {@link MedicationReminderJudge}，与到点窗按钮、时间线按钮、语音那条路共用一份）：
     * ①「还没到点」—— 报清楚几点之后能记；②「这条已经记过了」；③
     * <b>「过了这顿」（2026-09-24 少爷要求堵死所有入口）</b>——
     * 吃药的事过了 T+15 就归家属，老人端任何一条路都不再让它自己补录。
     * 只回一句含糊的"没能记下"，他会一直点。
     */
    @PostMapping("/{id}/done")
    public ResponseResult<Map<String, Object>> markDone(@PathVariable("id") Long id) {
        Long userId = getCurrentUserId();
        if (userId == null) {
            return ResponseResult.success("这条提醒已经处理过了",
                    Map.of("reminderId", id, "changed", false));
        }

        // 一次把整条取出来：判"能不能完成"不只看时刻，还要看它是吃药的事还是复诊/喝水
        // —— 两类规矩不同（吃药的过了这顿归家属；复诊过一天也能点完成）
        ElderReminder pending = elderReminderService.findPending(userId, id);
        if (pending == null) {
            logger.info("老人确认提醒完成但该提醒已处理 - userId: {}, reminderId: {}", userId, id);
            return ResponseResult.success("这条提醒已经处理过了",
                    Map.of("reminderId", id, "changed", false));
        }

        LocalDateTime remindAt = pending.getRemindAt();
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        String content = pending.getContent();
        String drugName = pending.getDrugName();

        // ③ 过了这顿：归家属。这一句与语音那条路是**同一句话**
        // （DoseTimeline.PAST_DOSE_WINDOW_REPLY，少爷 2026-09-24 定稿）——
        // 同一个处境说两句不同的话，他会以为是两件不同的事
        if (MedicationReminderJudge.pastDoseWindow(content, drugName, remindAt, now)) {
            logger.info("过了这顿，老人端不给记 - userId: {}, reminderId: {}, 到点: {}",
                    userId, id, remindAt);
            return ResponseResult.success(DoseTimeline.PAST_DOSE_WINDOW_REPLY,
                    Map.of("reminderId", id, "changed", false, "tooLate", true));
        }

        // ① 还没到点
        if (!MedicationReminderJudge.completableNow(content, drugName, remindAt, now)) {
            String reply = "还不到记的时候呢 —— 这条提醒 " + remindAt.format(TIME_ONLY_FMT)
                    + " 才到，到 " + DoseTimeline.preRemindAt(remindAt).format(TIME_ONLY_FMT) + " 就能记了。";
            logger.info("还没到点，暂不记完成 - userId: {}, reminderId: {}, 到点: {}", userId, id, remindAt);
            return ResponseResult.success(reply,
                    Map.of("reminderId", id, "changed", false, "tooEarly", true));
        }

        boolean changed = elderReminderService.markDone(userId, id);
        logger.info("老人确认提醒完成 - userId: {}, reminderId: {}, 实际变更: {}", userId, id, changed);
        return ResponseResult.success(changed ? "已经记下您完成了" : "这条提醒已经处理过了",
                Map.of("reminderId", id, "changed", changed));
    }

    private ElderReminderDTO toDTO(ElderReminder reminder, LocalDateTime now) {
        ElderReminderDTO dto = new ElderReminderDTO();
        dto.setReminderId(reminder.getId());
        dto.setContent(reminder.getContent());
        dto.setDrugName(reminder.getDrugName());
        dto.setRemindAt(reminder.getRemindAt() == null
                ? "" : reminder.getRemindAt().format(DISPLAY_TIME_FMT));
        // 「每天」的标识靠 repeat_type 判定（老数据默认 none），不靠 content 里有没有「每天」：
        // 老人自己说「每天饭后吃药」时那句原文里本来就带这个词，照它标会把一次性提醒也标成每天
        dto.setDaily(ElderReminder.RepeatType.isRepeating(reminder.getRepeatType()));
        // stepDays 对非法脏值退回 1 天，正好是我们想要的兜底：宁可按「每天」显示，
        // 也不要在角标上写出一个与实际滚动步长不符的天数
        dto.setIntervalDays(ElderReminder.RepeatType.stepDays(
                reminder.getRepeatType(), reminder.getIntervalDays()));
        dto.setLastOccurrence(isLastOccurrence(reminder));
        dto.setStatus(reminder.getStatus());
        // 时间线档位与「未完成」由后端算（唯一真源 DoseTimeline）：前端要拿它决定
        // 弹窗标题、日历那一行怎么写、按钮能不能点 —— 三件事各在浏览器里用 Date.now() 比一遍，
        // 就是把"提前 10 分钟、超时 15 分钟"这套阈值又抄了一份，早晚对不上
        ReminderStage stage = DoseTimeline.stageOf(reminder.getRemindAt(), now);
        dto.setStage(stage.getCode());
        dto.setOverdue(stage == ReminderStage.NOTIFY_FAMILY);
        // 是不是吃药的事 —— 前端靠它决定「我完成了」按钮给不给点：
        // 吃药的过了这顿归家属（不许自己补录），复诊/喝水过一天也能点（2026-09-24 少爷要求）
        dto.setMedicationKind(MedicationReminderJudge.isMedication(
                reminder.getContent(), reminder.getDrugName()));
        return dto;
    }

    /**
     * 当前这次到点是不是疗程的最后一次。
     * <p>
     * 判据取 {@code remindAt >= repeatUntil}（正常情况是相等，用「不早于」容忍数据被手工修过）：
     * 末次时刻本身就是某个"应响时刻"，两者相等即"这一次就是最后一次"。
     * {@code repeatUntil} 为空表示一直重复，永远不算末次。
     */
    private boolean isLastOccurrence(ElderReminder reminder) {
        return reminder.getRepeatUntil() != null
                && reminder.getRemindAt() != null
                && !reminder.getRemindAt().isBefore(reminder.getRepeatUntil());
    }

    /**
     * 获取当前认证用户的ID（数据库主键）；未认证时返回 null，
     * 由各方法自行决定是回空列表还是拒绝，避免这里抛异常把「补拉」也一起弄挂。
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
