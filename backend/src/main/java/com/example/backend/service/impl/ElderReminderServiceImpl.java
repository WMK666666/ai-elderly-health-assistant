package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.mapper.ElderReminderMapper;
import com.example.backend.mapper.ElderReminderOccurrenceMapper;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.ElderReminderOccurrence;
import com.example.backend.model.enums.EventType;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.GuardianAlertNotifier;
import com.example.backend.service.ai.MedicationReminderJudge;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 老人定时提醒服务实现。
 * <p>
 * 送达方式复用既有的 {@link ElderNotificationService#createNotification}：它内部完成
 * 「落库 elder_notification + 经 WebSocket 实时推送到老人端」，所以这里不重复实现推送通道。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ElderReminderServiceImpl implements ElderReminderService {


    /** 超过多久仍未处理，标记为过期（不清表，老人仍可回看） */
    static final int EXPIRE_AFTER_HOURS = 24;
    /** 单次扫描上限：异常数据不应把一次调度拖垮 */
    private static final int SCAN_LIMIT = 200;
    /** 允许创建的最远未来天数，防止把误识别的「2050年」落库 */
    private static final int MAX_FUTURE_DAYS = 365;
    /** 允许的轻微时钟偏差（前端与服务器时间不完全一致时，刚过去几十秒的提醒仍接受） */
    private static final int CLOCK_SKEW_MINUTES = 1;

    /** 老人端据此识别提醒类通知，进而渲染「我已完成」按钮 */
    public static final String NOTIFICATION_TYPE = "elder_reminder";

    private final ElderReminderMapper elderReminderMapper;
    private final ElderNotificationService elderNotificationService;
    private final ObjectMapper objectMapper;
    /** 通知家属的唯一出口（与用药日历那条线共用） */
    private final GuardianAlertNotifier guardianAlertNotifier;

    /**
     * 逐次留痕表（{@code elder_reminder_occurrence}，迁移 V22）—— 让「这周响了 5 次、他点了 3 次」
     * 算得出来（{@link ElderReminder} 的 {@code remindAt} 会被滚动覆盖，逐次结果留不住）。
     * <p>
     * ⚠️ <b>写入点只有两处，都在本类</b>：{@link #markDone}（老人确认完成）与
     * {@link #notifyOverdue}（T+15 判漏）。两处写同一份判据 —— 分开写迟早一处记 done 一处记 missed。
     */
    private final ElderReminderOccurrenceMapper occurrenceMapper;

    // ── 增删改查 ────────────────────────────────────────────────────────────

    @Override
    public ElderReminder create(CreateCommand command) {
        validate(command);

        ElderReminder reminder = new ElderReminder();
        reminder.setUserId(command.userId());
        reminder.setRemindAt(command.remindAt());
        reminder.setContent(command.content().trim());
        reminder.setSource(command.source() == null
                ? ElderReminder.Source.MANUAL.getCode()
                : command.source().getCode());
        reminder.setStatus(ElderReminder.Status.PENDING.getCode());
        // 必须显式写死：V15 的列有 DEFAULT 'none'，但 MyBatis-Plus 的 INSERT 是按实体拼列清单的，
        // 靠数据库默认值只在"这个字段恰好被省略"时才成立——不能把语义押在这上面
        reminder.setRepeatType(command.repeatType() == null
                ? ElderReminder.RepeatType.NONE.getCode()
                : command.repeatType().getCode());
        reminder.setRepeatUntil(command.repeatUntil());
        // 间隔天数只在 interval 这一档有意义，其余一律留 null：
        // 留着脏值，「这条到底是每天还是每 3 天」就得同时看两个字段才能答，
        // 而 {@link ElderReminder.RepeatType#stepDays} 是只看 repeat_type 决定要不要用它的
        reminder.setIntervalDays(ElderReminder.RepeatType.INTERVAL.getCode()
                .equals(reminder.getRepeatType()) ? command.intervalDays() : null);
        reminder.setDrugName(trimToNull(command.drugName()));
        reminder.setRawUtterance(trimToNull(command.rawUtterance()));
        reminder.setAiConversationId(command.aiConversationId());
        reminder.setNotifyCount(0);
        // 两声的标记必须显式归零（不是靠 V19 的 DEFAULT 0）：
        // MyBatis-Plus 的 INSERT 按实体拼列清单，靠数据库默认值只在"这个字段恰好被省略"时成立，
        // 与本类 create() 里 repeat_type 那条注释同一个理由
        reminder.setPreNotified(0);
        reminder.setOverdueNotified(0);

        elderReminderMapper.insert(reminder);
        log.info("创建定时提醒 - userId: {}, id: {}, 提醒时刻: {}, 内容: {}, 来源: {}, 重复: {}{}{}",
                command.userId(), reminder.getId(), command.remindAt(),
                reminder.getContent(), reminder.getSource(), reminder.getRepeatType(),
                ElderReminder.RepeatType.INTERVAL.getCode().equals(reminder.getRepeatType())
                        ? "（每 " + command.stepDays() + " 天）" : "",
                command.repeating()
                        ? "（到 " + (command.repeatUntil() == null ? "不再需要为止" : command.repeatUntil()) + "）"
                        : "");
        return reminder;
    }

    @Override
    public List<ElderReminder> listByDate(Long userId, LocalDate date) {
        LocalDateTime from = date.atStartOfDay();
        LocalDateTime to = date.atTime(LocalTime.MAX);
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getUserId, userId)
                // 已取消/已过期的不占老人视线；已完成保留，让老人看到自己做过什么
                .in(ElderReminder::getStatus,
                        ElderReminder.Status.PENDING.getCode(),
                        ElderReminder.Status.DONE.getCode())
                .ge(ElderReminder::getRemindAt, from)
                .le(ElderReminder::getRemindAt, to)
                .orderByAsc(ElderReminder::getRemindAt);
        return elderReminderMapper.selectList(query);
    }

    @Override
    public List<ElderReminder> listUpcoming(Long userId, LocalDateTime from, int limit) {
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getUserId, userId)
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .ge(ElderReminder::getRemindAt, from)
                .orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, SCAN_LIMIT)));
        return elderReminderMapper.selectList(query);
    }

    /**
     * 此刻该处理的提醒：已经到点的，<b>以及 10 分钟内就要到点的</b>。
     * <p>
     * <b>为什么要往未来多看 10 分钟</b>：提前提醒那一声（T-10）要么靠 WebSocket 推送
     * （只覆盖页面开着的情况），要么靠这里反查。只回 {@code remindAt <= now} 的话，
     * 页面刚打开的那一刻提前提醒还没到点，弹窗里空空如也，老人要再等几分钟、刷新一次才看见 ——
     * 那一声"提前"的意义就没了。窗口宽度就取 {@link DoseTimeline#PRE_REMIND_MINUTES}，
     * 与 {@code findPreNotifiable} 同一个常量。
     *
     * @param now 当前时间；只回看最近一天的，更早的不再翻出来打扰老人
     */
    @Override
    public List<ElderReminder> listDue(Long userId, LocalDateTime now) {
        if (userId == null || now == null) {
            return List.of();
        }
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getUserId, userId)
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .le(ElderReminder::getRemindAt, now.plusMinutes(DoseTimeline.PRE_REMIND_MINUTES))
                // 与调度扫描同一回看窗口：到点超过一天的提醒已被 expireOutdated 置为过期，
                // 这里再按同一界限卡一次，免得调度还没跑就把陈年提醒翻出来弹给老人
                .ge(ElderReminder::getRemindAt, now.minusHours(EXPIRE_AFTER_HOURS))
                .orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + SCAN_LIMIT);
        return elderReminderMapper.selectList(query);
    }

    @Override
    public ElderReminder findById(Long userId, Long reminderId) {
        if (userId == null || reminderId == null) {
            return null;
        }
        // 按 id 查必然是唯一一行（selectOne 在多行时会抛，这里不会）。
        // 带上 userId 是硬要求：老人端传来的 id 不能让他碰到别人的提醒
        return elderReminderMapper.selectOne(new LambdaQueryWrapper<ElderReminder>()
                .eq(ElderReminder::getId, reminderId)
                .eq(ElderReminder::getUserId, userId));
    }

    @Override
    @Transactional
    public boolean markDone(Long userId, Long reminderId) {
        // 先按同一份判据问一次"现在能不能记"（到点窗按钮、时间线按钮、日历、语音四条路都收在这里）。
        // 顺序是「先判时候、再动手」：老人早上说「晚上的降压药我吃了」时，
        // 若照旧销掉，他晚上就再也收不到这条提醒了 —— 而且他不会知道系统替他记了什么。
        ElderReminder reminder = findPending(userId, reminderId);
        if (reminder == null) {
            return false;
        }
        // ⚠️ 两类提醒的规矩不同（2026-09-24 少爷要求"堵死所有入口"时统一）：
        //   吃药的事 → [T-10, T+15)，过了这顿归家属；复诊/喝水 → 只卡下界，过一天也能点。
        // 判据在 MedicationReminderJudge 一处（四个入口共用），这里不另写一份
        if (!MedicationReminderJudge.completableNow(reminder.getContent(), reminder.getDrugName(),
                reminder.getRemindAt(), LocalDateTime.now(BUSINESS_ZONE))) {
            log.info("还不允许记完成 - userId: {}, id: {}, 到点: {}, 是吃药的事吗: {}",
                    userId, reminderId, reminder.getRemindAt(),
                    MedicationReminderJudge.isMedication(reminder.getContent(), reminder.getDrugName()));
            return false;
        }
        boolean done = finish(userId, reminderId, ElderReminder.Status.DONE);
        if (done) {
            // 落一行「这一次完成了」（留痕写入点①；语音与按钮两条路都收在 markDone）。
            // ⚠️ 用**确认前就取到的** reminder.getRemindAt() 当 due_at —— finish 里重复提醒会
            // 把 remindAt 滚到下一次，滚完再读就是下一天的时刻，留痕会记到错的那一次上。
            // 老人自己点的：confirmed_by 留 NULL（与 medication_log 同一套判据，NULL = 老人自记）。
            recordOccurrence(reminder, ElderReminderOccurrence.Outcome.DONE, null, null);
        }
        return done;
    }

    @Override
    public LocalDateTime pendingRemindAt(Long userId, Long reminderId) {
        ElderReminder reminder = findPending(userId, reminderId);
        return reminder == null ? null : reminder.getRemindAt();
    }

    @Override
    @Transactional
    public boolean cancel(Long userId, Long reminderId) {
        return finish(userId, reminderId, ElderReminder.Status.CANCELLED);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int shiftDailyTimeForDrug(Long userId, String drugName, LocalTime newTime) {
        if (userId == null || drugName == null || drugName.isBlank() || newTime == null) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        List<ElderReminder> pending = elderReminderMapper.selectList(
                new LambdaQueryWrapper<ElderReminder>()
                        .eq(ElderReminder::getUserId, userId)
                        .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                        // 「每 N 天」的提醒同样要挪：他改的是吃药的钟点，与隔几天吃一次无关，
                        // 不改的话这条会一直在他早已改掉的钟点上响（V18）
                        .in(ElderReminder::getRepeatType, ElderReminder.RepeatType.repeatingCodes())
                        .eq(ElderReminder::getDrugName, drugName)
                        // 只挪还没响过的那一次：已经响过的 remindAt 落在过去，
                        // 那是「本来该响的时间」，是事实，不改写
                        .gt(ElderReminder::getRemindAt, now));
        if (pending == null || pending.isEmpty()) {
            return 0;
        }
        int changed = 0;
        for (ElderReminder r : pending) {
            LocalDateTime moved = r.getRemindAt().with(newTime);
            // 新钟点今天已经过了（现在是下午，他改成「早上吃」）⇒ 这一顿本来就已经过去，
            // 直接落成过去时刻会让扫描任务当场补弹一次「该吃药了」，等于凭空多催一顿。
            // 顺延时必须<b>按本行的步长</b>跨，不能写死一天：「每 3 天」的提醒若只顺 1 天，
            // 相位就被挪歪了（往后变成 2、3、2 天这样乱跳），老人的吃药日不再有规律。
            int step = ElderReminder.RepeatType.stepDays(r.getRepeatType(), r.getIntervalDays());
            if (!moved.isAfter(now)) {
                moved = moved.plusDays(step);
            }
            ElderReminder update = new ElderReminder();
            update.setId(r.getId());
            update.setRemindAt(moved);
            // 挪完之后这一声要重新走：他可能是在"提前提醒刚发过、还没到点"的那 10 分钟里
            // 改了钟点（比如把「每天 20:00」改成「每天早上」）。不归零的话，
            // 新的那个时刻永远不会有提前提醒 —— 而它恰恰是最容易被漏掉的一声（V19）
            update.setPreNotified(0);
            update.setOverdueNotified(0);
            // 疗程的收尾时刻跟着一起挪：不挪的话「记 7 天」的最后一天
            // 会差出几小时——要么提前停掉，要么多响一次
            if (r.getRepeatUntil() != null) {
                LocalDateTime until = r.getRepeatUntil().with(newTime);
                if (until.isBefore(moved)) {
                    until = moved;
                }
                update.setRepeatUntil(until);
            }
            changed += elderReminderMapper.updateById(update);
        }
        log.info("改吃法联动每日提醒 - userId: {}, 药: {}, 新时刻: {}, 改了 {} 条",
                userId, drugName, newTime, changed);
        return changed;
    }

    /**
     * 把提醒推进到终态。
     * <p>
     * 用「条件更新」而不是「先查再改」：条件里带上 userId 与 status=pending，
     * 既天然做到「只能操作自己的提醒」，也避免老人连点两次时重复推进状态。
     * <p>
     * 推进成功才去清通知：条件更新影响 0 行说明这次是重复操作，那就什么都不该动。
     * <p>
     * <b>重复提醒的「我已完成」只完成这一天</b>（见 {@link #rollToNextOccurrence}）：
     * 整条滚到下一次继续响，直到疗程走完才真的落 done。
     */
    private boolean finish(Long userId, Long reminderId, ElderReminder.Status target) {
        if (userId == null || reminderId == null) {
            return false;
        }

        if (target == ElderReminder.Status.DONE) {
            RollOutcome rolled = rollToNextOccurrence(userId, reminderId);
            if (rolled == RollOutcome.ROLLED) {
                clearReminderNotifications(userId, reminderId);
                return true;
            }
            // 不是重复提醒、或重复提醒的最后一天已完成 → 落到下面的终态更新。
            // 其余情形（已经被处理过 / 找不到 / 并发被人滚走了）一律不动：
            // 这时若继续往下走，老人点第二下就会把整个疗程提前终结。
            if (rolled == RollOutcome.CONFLICT) {
                log.debug("提醒无需推进（并发或已处理）- userId: {}, id: {}", userId, reminderId);
                return false;
            }
        }

        LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
        update.eq(ElderReminder::getId, reminderId)
                .eq(ElderReminder::getUserId, userId)
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .set(ElderReminder::getStatus, target.getCode())
                .set(ElderReminder::getDoneAt, LocalDateTime.now(BUSINESS_ZONE));
        int affected = elderReminderMapper.update(null, update);
        if (affected <= 0) {
            log.debug("提醒状态未变更（可能已被处理或不属于该用户）- userId: {}, id: {}", userId, reminderId);
            return false;
        }

        log.info("提醒状态变更 - userId: {}, id: {}, → {}", userId, reminderId, target.getCode());
        clearReminderNotifications(userId, reminderId);
        return true;
    }

    /** 「我已完成」对重复提醒该做什么 */
    private enum RollOutcome {
        /** 滚到下一次了，整条继续待提醒 */
        ROLLED,
        /** 这是疗程里最后一次，可以落终态了 */
        TERM_FINISHED,
        /** 本来就不是重复提醒 → 照旧走终态 */
        NOT_REPEATING,
        /** 不该动（找不到 / 不是待提醒状态 / 并发已被人滚走） */
        CONFLICT
    }

    /**
     * 重复提醒的「这一次已完成」：把 {@code remindAt} 滚到下一次。
     * <p>
     * 判据是<b>下一次是否越过疗程末</b>，而不是「老人点了几次」——
     * 连点两下时第二次的条件更新会打空（{@code remindAt} 已被前一次改掉），
     * 返回值即 {@code NOT_APPLICABLE}，绝不能让第二下把剩下的疗程一起收掉。
     */
    private RollOutcome rollToNextOccurrence(Long userId, Long reminderId) {
        ElderReminder reminder = findPending(userId, reminderId);
        if (reminder == null) {
            // 找不到、或已经不是待提醒（老人刚点过、或已取消）
            return RollOutcome.CONFLICT;
        }
        if (!ElderReminder.RepeatType.isRepeating(reminder.getRepeatType())) {
            return RollOutcome.NOT_REPEATING;
        }

        // 「每天」是 1 天，「每 N 天」是 N 天——步长取自本行而不是写死 1：
        // 老人点「我已完成」之后下一次该哪天响，全靠这一步（V18）
        int step = ElderReminder.RepeatType.stepDays(reminder.getRepeatType(), reminder.getIntervalDays());
        LocalDateTime next = reminder.getRemindAt().plusDays(step);
        LocalDateTime until = reminder.getRepeatUntil();
        if (until != null && next.isAfter(until)) {
            // 最后一天完成了：这才是整个疗程的终点
            return RollOutcome.TERM_FINISHED;
        }

        LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
        update.eq(ElderReminder::getId, reminderId)
                .eq(ElderReminder::getUserId, userId)
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                // CAS 到原时刻：两个请求同时进来时只有一个能滚，另一个自然打空
                .eq(ElderReminder::getRemindAt, reminder.getRemindAt())
                .set(ElderReminder::getRemindAt, next)
                // 推送状态归零，下一次到点才会重新走「首次推送 → 未确认催办」那一套。
                // 刻意<b>不清 last_notify_at</b>：一是没必要（下一轮的首次推送自己会把它刷成当前时刻），
                // 二是 {@code .set(字段, null)} 在不同 MyBatis-Plus 版本上生成的是
                // 「= null 字面量」还是参数化占位符并不一致，不值得为一条关键 UPDATE 押这个不确定性
                .set(ElderReminder::getNotifyCount, 0)
                // 两声的标记也要归零：不归零的话，「每天」的提醒从第二次起就再没有
                // 提前提醒（pre_notified 还是 1）和超时通知（overdue_notified 还是 1）（V19）
                .set(ElderReminder::getPreNotified, 0)
                .set(ElderReminder::getOverdueNotified, 0);
        int affected = elderReminderMapper.update(null, update);
        if (affected <= 0) {
            return RollOutcome.CONFLICT;
        }

        log.info("重复提醒滚到下一次 - userId: {}, id: {}, {} → {}",
                userId, reminderId, reminder.getRemindAt(), next);
        return RollOutcome.ROLLED;
    }

    /** 取一条「待提醒」的提醒（既是权限校验也是状态校验）。对外只读的那一个是 {@link #findPending} 的公开版 */
    @Override
    public ElderReminder findPending(Long userId, Long reminderId) {
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getId, reminderId)
                .eq(ElderReminder::getUserId, userId)
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode());
        return elderReminderMapper.selectOne(query);
    }

    /**
     * 销掉这条提醒推出去的通知（已读 + 已处理）。
     * <p>
     * 失败不向调用方抛出：提醒本身已经改成终态了，这是既成事实；
     * 只让一个红点没消掉，不该把老人的确认操作报成失败。
     */
    private void clearReminderNotifications(Long userId, Long reminderId) {
        try {
            elderNotificationService.markNotificationsHandled(userId, reminderId, NOTIFICATION_TYPE);
        } catch (Exception e) {
            log.warn("清理提醒关联通知失败 - userId: {}, reminderId: {}, 错误: {}",
                    userId, reminderId, e.getMessage());
        }
    }

    // ── 调度 ────────────────────────────────────────────────────────────────

    @Override
    public int processDueReminders(LocalDateTime now) {
        int pushed = 0;

        // ⓪ 先结算重复提醒：把「该响的下一次」摆正，下面几段才能照常扫。
        //    顺序不能颠倒——滚动之后才可能产生一条 notifyCount=0、preNotified=0 的新到点提醒。
        settleRepeating(now);

        // ① 到点前 10 分钟：提前提醒（2026-09-23 新增）
        //    从前这条线是"到点那一刻才第一次听见"，老人正在厨房、正在午睡就错过了；
        //    与用药日历那一声对齐之后，两条线行为一致（少爷口径：两条都加）。
        //    窗口是「此刻之后 10 分钟内会响、且还没发过提前提醒」——严格取未来，
        //    所以后端重启补扫时不会把一条早就过点的提醒再当成"即将到点"发一遍。
        for (ElderReminder reminder : findPreNotifiable(now)) {
            if (pushPreRemind(reminder, now)) {
                pushed++;
            }
        }

        // ② 首次到点：该做某事了
        for (ElderReminder reminder : findScannable(now, now, 0, null)) {
            if (push(reminder, now, false)) {
                pushed++;
            }
        }

        // ③ 到点已过 10 分钟仍未确认：追加一次催办
        //    老人听力/记性都可能错过第一条通知，只推一次等于没提醒。
        //    这里额外要求「距上次推送也已过同样久」：否则后端重启/调度停摆后补扫时，
        //    一条早已超时的提醒会在同一轮扫描里同时命中 ② 和 ③，
        //    老人一次收到两条内容相近的通知（实测两条 created_at 时间戳完全相同）。
        LocalDateTime remindAgainBefore = now.minusMinutes(DoseTimeline.REMIND_AGAIN_AFTER_MINUTES);
        for (ElderReminder reminder : findScannable(now, remindAgainBefore, 1, remindAgainBefore)) {
            if (push(reminder, now, true)) {
                pushed++;
            }
        }

        // ④ 到点已过 15 分钟仍未完成：告诉老人一声、并通知家属（只发一次）
        //    它不改状态：状态一旦落终态，老人回来点「我完成了」就没得可点了
        //    ——「当天内依然可以补记」这条要求，就落在这个"不动状态"上。
        for (ElderReminder reminder : findOverdueUnnotified(now)) {
            if (notifyOverdue(reminder, now)) {
                pushed++;
            }
        }

        return pushed;
    }

    /**
     * 到点前 {@link DoseTimeline#PRE_REMIND_MINUTES} 分钟内、还没发过提前提醒的那些。
     * <p>
     * <b>为什么不用 {@code notifyCount}</b>：那一位的语义是"到点后推过几次"，
     * 前端还拿 {@code >=2} 判"这是不是催办"。把提前那一声算进去，迁移过的老库里
     * {@code notifyCount=1} 的行会被当成"提前已经发过"，到点那一声就永远不响（见 V19 的注释）。
     */
    private List<ElderReminder> findPreNotifiable(LocalDateTime now) {
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .eq(ElderReminder::getPreNotified, 0)
                // 严格看好未来这一小段：> now 保证它真的还没到点，
                // <= now+10 保证它就在眼前（不把明天那条提前一天念出来）
                .gt(ElderReminder::getRemindAt, now)
                .le(ElderReminder::getRemindAt, now.plusMinutes(DoseTimeline.PRE_REMIND_MINUTES))
                .orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + SCAN_LIMIT);
        return elderReminderMapper.selectList(query);
    }

    /**
     * 到点超过 {@link DoseTimeline#OVERDUE_AFTER_MINUTES} 分钟、还没发过「已超时」那些。
     * <p>
     * 回看窗口与 {@link #findScannable} 一致（24 小时）：停机几天后恢复时，
     * 那些早就该被"过期清理"收掉的行不该突然给家属发一串短信。
     */
    private List<ElderReminder> findOverdueUnnotified(LocalDateTime now) {
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .eq(ElderReminder::getOverdueNotified, 0)
                .le(ElderReminder::getRemindAt, now.minusMinutes(DoseTimeline.OVERDUE_AFTER_MINUTES))
                .ge(ElderReminder::getRemindAt, now.minusHours(EXPIRE_AFTER_HOURS))
                .orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + SCAN_LIMIT);
        return elderReminderMapper.selectList(query);
    }

    /**
     * 到点前的提前提醒：「再过十分钟该吃药了」。
     * <p>
     * 与到点那一声分开一个方法（而不是给 {@link #push} 加个参数），
     * 因为两者推进的字段不一样：这一声打的是 {@code pre_notified}，
     * 到点那一声打的是 {@code notify_count} + {@code last_notify_at}。混在一个方法里，
     * 迟早有人把 {@code preNotified} 也叠进 {@code notifyCount}，前端"这是催办吗"就全乱了。
     */
    private boolean pushPreRemind(ElderReminder reminder, LocalDateTime now) {
        try {
            String title = hasDrugName(reminder) ? "💊 用药提醒" : "⏰ 定时提醒";
            String body = "再过" + DoseTimeline.PRE_REMIND_MINUTES + "分钟该" + reminder.getContent()
                    + "了，先准备一下吧。";

            elderNotificationService.createNotification(
                    reminder.getUserId(), NOTIFICATION_TYPE, title, body,
                    buildExtraData(reminder));

            // 先推送再打标记：推送抛异常时不打，下一分钟还会重试
            LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
            update.eq(ElderReminder::getId, reminder.getId())
                    .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                    .set(ElderReminder::getPreNotified, 1);
            elderReminderMapper.update(null, update);

            log.info("推送提前提醒 - userId: {}, id: {}, 内容: {}, 到点: {}",
                    reminder.getUserId(), reminder.getId(), reminder.getContent(), reminder.getRemindAt());
            return true;
        } catch (Exception e) {
            log.error("推送提前提醒失败 - userId: {}, id: {}, 错误: {}",
                    reminder.getUserId(), reminder.getId(), e.getMessage(), e);
            return false;
        }
    }

    /**
     * 超时未完成：老人端一条「已通知家属」+ 家属各一条短信，然后把 {@code overdue_notified} 打上。
     * <p>
     * <b>刻意不改状态</b>：这条提醒还是 pending，老人下午回来点「我完成了」照样销得掉
     * （少爷口径：当天内依然可以补记）。把它置成终态，那一行就只剩"看"了 ——
     * 而这条线上很多事（复诊、喝水）本来就是过后才做得成。
     */
    private boolean notifyOverdue(ElderReminder reminder, LocalDateTime now) {
        try {
            String body = "「" + reminder.getContent() + "」还没有完成，我们已告诉您的家属一声。";
            elderNotificationService.createNotification(
                    reminder.getUserId(), NOTIFICATION_TYPE, "已通知家属", body,
                    buildExtraData(reminder));

            String elderName = guardianAlertNotifier.elderName(reminder.getUserId());
            String message = String.format("【提醒】%s今天%s的「%s」已超时%d分钟未完成，请关注！",
                    elderName, reminder.getRemindAt().toLocalTime().withSecond(0).withNano(0),
                    reminder.getContent(), DoseTimeline.OVERDUE_AFTER_MINUTES);
            // 锚点写 'reminder'：这条线本轮不做「补服」，但锚点先备好，
            // 家属端只对 ref_type='plan' 显示按钮，所以不会因此冒出多余的按钮。
            guardianAlertNotifier.notifyAll(reminder.getUserId(), EventType.MISSED_DOSE.getCode(), message,
                    "reminder", reminder.getId());

            LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
            update.eq(ElderReminder::getId, reminder.getId())
                    .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                    .set(ElderReminder::getOverdueNotified, 1);
            elderReminderMapper.update(null, update);

            // 落一行「这一次漏掉了」（留痕写入点②）。
            // 为什么必须在这里记：这一步**刻意不改状态**（老人当天回来还能补记），
            // 所以"今天这一次到底漏没漏"在 elder_reminder 上根本看不出来 —— 不记这一行，
            // 提醒线的完成率就永远差一个分母。
            recordOccurrence(reminder, ElderReminderOccurrence.Outcome.MISSED, null, null);

            log.info("提醒超时未完成已通知家属 - userId: {}, id: {}, 到点: {}",
                    reminder.getUserId(), reminder.getId(), reminder.getRemindAt());
            return true;
        } catch (Exception e) {
            log.error("提醒超时通知失败 - userId: {}, id: {}, 错误: {}",
                    reminder.getUserId(), reminder.getId(), e.getMessage(), e);
            return false;
        }
    }

    /**
     * 往逐次留痕表记一行 —— <b>唯一的写法</b>，两个写入点（{@link #markDone} / {@link #notifyOverdue}）共用。
     * <p>
     * <b>只记「吃药的事」</b>：{@link MedicationReminderJudge#isMedication} 为假的那一类
     * （老人自己设的「喝水」「复诊」）不进这本账。理由是这本账要算的是<b>医嘱执行情况</b>：
     * 两条线都承载医嘱、只是载体不同 —— 医生开的「一包混搭药」进不了药箱、只能走提醒线
     * （少爷 2026-09-25 纠正过这一点，别再按"谁建的"来分轻重）。
     * <p>
     * <b>幂等靠唯一键，不靠"先查一遍"</b>：超时扫描每分钟跑一次，而 {@code overdue_notified}
     * 那个标记与这次插入<b>不在同一个事务里</b>，中间崩一次就会重复插。库里
     * {@code uk_reminder_occurrence(reminder_id, due_at)} 让重复插入直接抛
     * {@link DuplicateKeyException}，这里当作"这一次已经记过"降级成 debug 日志。
     * <p>
     * <b>失败绝不能让主流程回滚</b>：这是账本，不是动作本身 —— 留痕这一行没写下，
     * 老人那一次「我完成了」照样算数，家属那条超时短信也照样发出去。
     */
    private void recordOccurrence(ElderReminder reminder, ElderReminderOccurrence.Outcome outcome,
                                  Long confirmedBy, String confirmedByRole) {
        if (reminder == null || reminder.getId() == null || reminder.getRemindAt() == null) {
            return;
        }
        if (!MedicationReminderJudge.isMedication(reminder.getContent(), reminder.getDrugName())) {
            return;
        }
        ElderReminderOccurrence row = new ElderReminderOccurrence();
        row.setReminderId(reminder.getId());
        row.setUserId(reminder.getUserId());
        row.setDueAt(reminder.getRemindAt());
        row.setOutcome(outcome.getCode());
        row.setConfirmedBy(confirmedBy);
        row.setConfirmedByRole(confirmedByRole);
        row.setConfirmedAt(LocalDateTime.now(BUSINESS_ZONE));
        try {
            occurrenceMapper.insert(row);
        } catch (DuplicateKeyException e) {
            // 这一次已经记过了（同一分钟扫了两遍 / 老人连点两下）—— 不是错误
            log.debug("留痕重复，忽略 - reminderId: {}, dueAt: {}",
                    reminder.getId(), reminder.getRemindAt());
        } catch (Exception e) {
            log.error("留痕写入失败（不影响主流程）- reminderId: {}, dueAt: {}, 错误: {}",
                    reminder.getId(), reminder.getRemindAt(), e.getMessage(), e);
        }
    }

    private boolean hasDrugName(ElderReminder reminder) {
        return reminder.getDrugName() != null && !reminder.getDrugName().isBlank();
    }

    /**
     * 结算重复提醒：把 {@code remindAt} 摆到「还没响过的那一次」。
     * <p>
     * <b>触发条件刻意是「下一次已经到点」（{@code remindAt + 1 天 ≤ now}），而不是「这一次超时未确认」。</b>
     * 两者差在老人漏服一次之后还收不收得到提醒：
     * <ul>
     *   <li>等未确认才滚 → 他今天没应声，明天 18:00 这行还停在今天（且 {@code notify_count} 已封顶
     *       到 2，不会再推），那一整天他一条提醒都收不到，直到次日凌晨才补推；</li>
     *   <li>按下一次已到就滚 → 明天 18:00 先滚到明天、推送状态归零，紧接着同轮的首次推送
     *       就把它推出去。<b>漏一次不该让整个疗程静默停摆</b>——医生开的药是按疗程吃的。</li>
     * </ul>
     * 停机几天时只跳到最近一次，不补偿一串（同 {@code push} 的「不追补」立场：
     * 把三天的药一次性念给老人听，他只会被吵到，不会补吃）。
     */
    int settleRepeating(LocalDateTime now) {
        if (now == null) {
            return 0;
        }
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .in(ElderReminder::getRepeatType, ElderReminder.RepeatType.repeatingCodes())
                // 候选条件刻意按「跨 1 天」放宽捞：每 N 天的下一次要到 now-N 天才真的到期，
                // 但 SQL 里没法按行取 N 比较，所以先捞出跨 1 天以上的<b>超集</b>，
                // 到 {@link #advance} 里再按各行的步长判它到底该不该动。
                // 反向松紧（改成按最大 N 收紧）会把刚创新的提醒漏掉：
                // 漏捞一行 = 整个疗程静默停摆，多捞几行 = 每分钟多扫几条走了 next 判定就不动的行。
                .le(ElderReminder::getRemindAt, now.minusDays(1))
                .orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + SCAN_LIMIT);

        List<ElderReminder> candidates = elderReminderMapper.selectList(query);
        int settled = 0;
        // 单条失败不能拖垮整轮：一天没滚成的行，下一分钟还会被同一条查询捞出来
        for (ElderReminder reminder : candidates) {
            try {
                if (advance(reminder, now)) {
                    settled++;
                }
            } catch (Exception e) {
                log.error("结算重复提醒失败 - id: {}, 错误: {}", reminder.getId(), e.getMessage(), e);
            }
        }
        return settled;
    }

    /**
     * 把一行的 {@code remindAt} 往后滚，或收尾整个疗程。
     * <p>
     * 直接按天数差算目标时刻，不做「一天一天往前加」的循环：疗程一长、或数据修好后
     * {@code remindAt} 停在很久以前，循环就会白跑上千轮（而这些都在每分钟的调度里跑）。
     * 安全性来自一个不变量：<b>{@code repeatUntil} 一定也是某个「应响时刻」</b>
     * （创建时由 {@code remindAt + 疗程天数 - 1} 算出），所以夹到 {@code repeatUntil} 是合法的。
     *
     * @return 这一行是否真的动了（没动就不算结算，避免日志里出现一批"已结算"的假象）
     */
    private boolean advance(ElderReminder reminder, LocalDateTime now) {
        LocalDateTime current = reminder.getRemindAt();
        LocalDateTime until = reminder.getRepeatUntil();

        // 当前这次已是疗程里最后一次 → 没有下一次可滚，整个疗程到此为止
        if (until != null && !current.isBefore(until)) {
            return closeOut(reminder, now);
        }

        // 每一步跨几天由本行的重复方式决定（每天=1，「每 N 天」=N），而<b>只挪整数步</b>是刻意的：
        // 库里没有「疗程首日」那一列，相位就锁在「remindAt 永远是某个整数步位置」这个不变量上。
        // 改成按距今天数直接跳到"最近的一次"，几周之后「每 3 天」就会漂成随机日子 ——
        // 老人拿它核对的是日历，偏一天他就不再相信这条提醒（V18）
        int step = ElderReminder.RepeatType.stepDays(reminder.getRepeatType(), reminder.getIntervalDays());
        long elapsedDays = java.time.temporal.ChronoUnit.DAYS.between(current, now);
        if (elapsedDays < step) {
            // 下一次还没到（每 N 天时绝大多数候选行都停在这里：上面的 SQL 是超集，见 settleRepeating）
            return false;
        }
        LocalDateTime next = current.plusDays((elapsedDays / step) * step);
        if (until != null && next.isAfter(until)) {
            next = until;
        }
        if (!next.isAfter(current)) {
            return false;
        }

        LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
        update.eq(ElderReminder::getId, reminder.getId())
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .eq(ElderReminder::getRemindAt, current)
                .set(ElderReminder::getRemindAt, next)
                // 推送状态归零（理由与不清 last_notify_at 的取舍见 rollToNextOccurrence）：
                // notifyCount + 提前/超时两个标记，一个都不能漏
                .set(ElderReminder::getNotifyCount, 0)
                .set(ElderReminder::getPreNotified, 0)
                .set(ElderReminder::getOverdueNotified, 0);
        int affected = elderReminderMapper.update(null, update);
        if (affected > 0) {
            log.info("重复提醒滚到下一次 - userId: {}, id: {}, {} → {}",
                    reminder.getUserId(), reminder.getId(), current, next);
        }
        return affected > 0;
    }

    /**
     * 疗程响完、最后一次也没确认 → 收尾。
     * <p>
     * 置 {@code expired} 而不是 {@code done}：{@code done} 的语义是「老人说自己完成了」，
     * 而这里恰恰相反——他一次都没应声。混成同一个状态，以后就没法回答
     * 「这条疗程是吃完了还是漏完了」。
     */
    private boolean closeOut(ElderReminder reminder, LocalDateTime now) {
        LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
        update.eq(ElderReminder::getId, reminder.getId())
                .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .eq(ElderReminder::getRemindAt, reminder.getRemindAt())
                .set(ElderReminder::getStatus, ElderReminder.Status.EXPIRED.getCode())
                .set(ElderReminder::getDoneAt, now);
        int affected = elderReminderMapper.update(null, update);
        if (affected > 0) {
            log.info("重复提醒疗程结束 - userId: {}, id: {}, 末次: {}",
                    reminder.getUserId(), reminder.getId(), reminder.getRemindAt());
        }
        return affected > 0;
    }

    /**
     * 查出该推送的提醒。
     *
     * @param now              当前时间，用于限定回看窗口
     * @param remindBefore     提醒时刻必须早于该时间
     * @param notifyCount      必须等于该推送次数（0=未推过，1=推过一次待催办）
     * @param lastNotifyBefore 非空时：上次推送时刻必须早于该时间（用于把两次推送隔开）
     */
    private List<ElderReminder> findScannable(LocalDateTime now, LocalDateTime remindBefore,
                                              int notifyCount, LocalDateTime lastNotifyBefore) {
        // 只回看最近 EXPIRE_AFTER_HOURS 小时：更早的属于历史数据，不该被重新翻出来打扰老人
        LocalDateTime earliest = now.minusHours(EXPIRE_AFTER_HOURS);
        LambdaQueryWrapper<ElderReminder> query = new LambdaQueryWrapper<>();
        query.eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                .eq(ElderReminder::getNotifyCount, notifyCount)
                .le(ElderReminder::getRemindAt, remindBefore)
                .ge(ElderReminder::getRemindAt, earliest);
        if (lastNotifyBefore != null) {
            // last_notify_at 为空说明状态不完整（推送与计数本应同一次更新写入），
            // 按「很久没提醒过」处理，仍然补一次催办，避免静默丢掉提醒
            query.and(w -> w.isNull(ElderReminder::getLastNotifyAt)
                    .or().le(ElderReminder::getLastNotifyAt, lastNotifyBefore));
        }
        query.orderByAsc(ElderReminder::getRemindAt)
                .last("LIMIT " + SCAN_LIMIT);
        return elderReminderMapper.selectList(query);
    }

    /**
     * 推送单条提醒并推进其推送状态。
     * <p>
     * 单条失败不影响其他提醒：一条脏数据不应该让整轮扫描中断。
     *
     * @return 是否推送成功
     */
    private boolean push(ElderReminder reminder, LocalDateTime now, boolean remindAgain) {
        try {
            String title = hasDrugName(reminder) ? "💊 用药提醒" : "⏰ 定时提醒";
            String body = remindAgain
                    ? "刚才提醒过您「" + reminder.getContent() + "」，完成了吗？"
                    : "该" + reminder.getContent() + "了。";

            elderNotificationService.createNotification(
                    reminder.getUserId(), NOTIFICATION_TYPE, title, body,
                    buildExtraData(reminder));

            // 先推送再改状态：若推送抛异常，notifyCount 不推进，下一分钟会重试
            LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
            update.eq(ElderReminder::getId, reminder.getId())
                    .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                    .set(ElderReminder::getNotifyCount, reminder.getNotifyCount() + 1)
                    .set(ElderReminder::getLastNotifyAt, now);
            elderReminderMapper.update(null, update);

            log.info("推送定时提醒 - userId: {}, id: {}, {}内容: {}",
                    reminder.getUserId(), reminder.getId(), remindAgain ? "再次提醒" : "首次", reminder.getContent());
            return true;

        } catch (Exception e) {
            log.error("推送定时提醒失败 - userId: {}, id: {}, 错误: {}",
                    reminder.getUserId(), reminder.getId(), e.getMessage(), e);
            return false;
        }
    }

    /** 附加数据：老人端点「我已完成」时回传 reminderId，前端据此渲染操作按钮 */
    private String buildExtraData(ElderReminder reminder) {
        try {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("reminderId", reminder.getId());
            extra.put("remindAt", reminder.getRemindAt().toString());
            extra.put("content", reminder.getContent());
            extra.put("drugName", reminder.getDrugName());
            return objectMapper.writeValueAsString(extra);
        } catch (Exception e) {
            // 附加数据只影响前端展示，序列化失败不应阻断提醒本身
            log.warn("提醒附加数据序列化失败 - id: {}, 错误: {}", reminder.getId(), e.getMessage());
            return null;
        }
    }

    @Override
    public int expireOutdated(LocalDateTime now) {
        LocalDateTime deadline = now.minusHours(EXPIRE_AFTER_HOURS);
        LambdaUpdateWrapper<ElderReminder> update = new LambdaUpdateWrapper<>();
        update.eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                // 只清算一次性提醒。重复提醒某一天漏了不该让整个疗程停摆
                // （那等于老人漏一次就再也收不到提醒），它的收尾由 settleRepeating 按疗程末判定。
                // 顺带解决一个时序问题：不排除的话，它会在「下一次已到点」之前
                // 被这里提前置为 expired，滚动逻辑就再也捞不到这行了。
                .eq(ElderReminder::getRepeatType, ElderReminder.RepeatType.NONE.getCode())
                .le(ElderReminder::getRemindAt, deadline)
                .set(ElderReminder::getStatus, ElderReminder.Status.EXPIRED.getCode());
        int affected = elderReminderMapper.update(null, update);
        if (affected > 0) {
            log.info("定时提醒过期清理完成 - 共 {} 条（提醒时刻早于 {}）", affected, deadline);
        }
        return affected;
    }

    // ── 校验与工具 ──────────────────────────────────────────────────────────

    /**
     * 入参校验。
     * <p>
     * 时间边界检查放在这里而不是数据库：AI 从口语里推算出的时间可能离谱
     * （如把「下个月」听成「下个年」），必须在落库前拦下来。
     */
    private void validate(CreateCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("创建提醒的参数为空");
        }
        if (command.userId() == null) {
            throw new IllegalArgumentException("缺少用户ID，无法创建提醒");
        }
        if (command.content() == null || command.content().isBlank()) {
            throw new IllegalArgumentException("提醒内容不能为空");
        }
        if (command.remindAt() == null) {
            throw new IllegalArgumentException("提醒时间不能为空");
        }
        // 「每 N 天」的 N 必须是个能落地的天数。
        // 挡在这里而不是让上层去兜：0 天会让这条提醒在同一时刻反复滚动（每轮扫描都推进一次），
        // 而 365 天和「一次性提醒」没有区别却占着重复提醒的豁免（永不过期）——
        // 两种都不该悄无声息地落库，宁可让老人再说一遍
        if (command.isInterval()) {
            Integer n = command.intervalDays();
            if (n == null || n < 2 || n > ElderReminder.MAX_INTERVAL_DAYS) {
                throw new IllegalArgumentException(
                        "隔几天提醒一次我没听清，您再说一遍是两天一次还是三天一次？");
            }
        }
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        if (command.remindAt().isBefore(now.minusMinutes(CLOCK_SKEW_MINUTES))) {
            throw new IllegalArgumentException("提醒时间已经过去了，请重新确认时间");
        }
        if (command.remindAt().isAfter(now.plusDays(MAX_FUTURE_DAYS))) {
            throw new IllegalArgumentException("提醒时间太远了，请确认是否说错了年份");
        }
        // 疗程末也走同一道上限：老人说「吃三年」时，落库的会是三年间每天一条提醒，
        // 中途他忘了取消就是长期的打扰——宁可让他改口说短一点
        if (command.repeatUntil() != null) {
            if (command.repeatUntil().isBefore(command.remindAt())) {
                throw new IllegalArgumentException("疗程结束时间不能早于第一次提醒的时间");
            }
            if (command.repeatUntil().isAfter(now.plusDays(MAX_FUTURE_DAYS))) {
                throw new IllegalArgumentException("这个疗程太长了，请确认要吃多久");
            }
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
