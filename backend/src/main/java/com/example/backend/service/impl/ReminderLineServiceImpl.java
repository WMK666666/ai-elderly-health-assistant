package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.mapper.ElderReminderMapper;
import com.example.backend.mapper.ElderReminderOccurrenceMapper;
import com.example.backend.model.dto.CompletionStatsDTO;
import com.example.backend.model.dto.DailyReminderDTO;
import com.example.backend.model.dto.ReminderRecordItemDTO;
import com.example.backend.model.entity.ElderReminder;
import com.example.backend.model.entity.ElderReminderOccurrence;
import com.example.backend.service.ReminderLineService;
import com.example.backend.service.ai.MedicationReminderJudge;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 用药提醒那条线的账 —— 见 {@link ReminderLineService} 的接口说明（为什么要它、数据源为什么只能
 * 是留痕表）。
 *
 * <p><b>本类只做"读 + 算"，一个字都不写库</b>：留痕那一行由
 * {@code ElderReminderServiceImpl#recordOccurrence} 在老人确认 / 超时判漏时落下，
 * 是那条链路的唯一写法。这里再插一手就会出现两处判据（一处记 done、一处记 missed）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReminderLineServiceImpl implements ReminderLineService {

    /** 业务时区。留痕的 {@code due_at} 是按北京时间写的，而容器跑在 UTC —— 与周报同一取舍。 */

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    /** 进行中：还没到点，显示出来但<b>不进分母</b> */
    private static final String STATUS_PENDING = "pending";

    private final ElderReminderOccurrenceMapper occurrenceMapper;
    private final ElderReminderMapper elderReminderMapper;

    @Override
    public CompletionStatsDTO summarize(Long userId, LocalDate startDate, LocalDate endDate) {
        if (userId == null || startDate == null || endDate == null) {
            return emptyStats();
        }
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        int done = 0;
        int missed = 0;
        for (ElderReminderOccurrence row : occurrences(userId, startDate, endDate)) {
            if (ElderReminderOccurrence.Outcome.DONE.getCode().equals(row.getOutcome())) {
                done++;
            } else {
                missed++;
            }
        }
        int inProgress = 0;
        for (Pending pending : notYetRecorded(userId, startDate, endDate, now)) {
            if (pending.overdue()) {
                // 时间上已经过了 T+15、留痕那一行却还没落 —— 扫描没跑到（服务停摆过）。
                // 按"漏"算，而不是当"还没有结果"放过：漏告知远比多告知严重，
                // 放过的方向恰好是"完成率虚高、家属少知道"。
                missed++;
            } else {
                inProgress++;
            }
        }

        int total = done + missed;
        return CompletionStatsDTO.builder()
                .totalCount(total)
                .doneCount(done)
                .missedCount(missed)
                // 提醒线没有"家属补服"这回事（本轮只对日历线做），恒 0
                .lateTakenCount(0)
                .inProgressCount(inProgress)
                .completionRate(total > 0 ? Math.round((double) done / total * 10000.0) / 100.0 : 0.0)
                .build();
    }

    @Override
    public List<DailyReminderDTO> byDay(Long userId, LocalDate startDate, LocalDate endDate) {
        Map<LocalDate, List<ReminderRecordItemDTO>> byDate = new LinkedHashMap<>();
        if (userId == null || startDate == null || endDate == null) {
            return new ArrayList<>();
        }
        // 先把区间里每一天都摆上（哪怕是空的）——与日历线一个规矩：
        // 某天没有提醒也要有那一天的位置，否则前端两行日期条对不齐。
        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            byDate.put(date, new ArrayList<>());
        }

        for (ElderReminderOccurrence row : occurrences(userId, startDate, endDate)) {
            LocalDate date = row.getDueAt().toLocalDate();
            List<ReminderRecordItemDTO> items = byDate.get(date);
            if (items == null) {
                continue;
            }
            boolean isDone = ElderReminderOccurrence.Outcome.DONE.getCode().equals(row.getOutcome());
            items.add(ReminderRecordItemDTO.builder()
                    .reminderId(row.getReminderId())
                    .dueTime(row.getDueAt().format(TIME_FORMAT))
                    .status(isDone ? "done" : "missed")
                    .statusLabel(isDone ? "已完成" : "已漏掉")
                    .build());
        }

        for (Pending pending : notYetRecorded(userId, startDate, endDate,
                LocalDateTime.now(BUSINESS_ZONE))) {
            LocalDate date = pending.dueAt().toLocalDate();
            List<ReminderRecordItemDTO> items = byDate.get(date);
            if (items == null) {
                continue;
            }
            items.add(item(pending));
        }

        // 按时刻从早到晚 —— 老人是照着一天的顺序看的，留痕行与"进行中"的那几条
        // 是两个来源拼起来的，不排一次就会"上午的排到下午后面"。日期在窗口内，时刻够用。
        for (List<ReminderRecordItemDTO> items : byDate.values()) {
            items.sort((a, b) -> String.valueOf(a.getDueTime()).compareTo(String.valueOf(b.getDueTime())));
        }

        List<DailyReminderDTO> result = new ArrayList<>();
        for (Map.Entry<LocalDate, List<ReminderRecordItemDTO>> entry : byDate.entrySet()) {
            result.add(DailyReminderDTO.builder()
                    .date(entry.getKey())
                    .items(entry.getValue())
                    // 某一格那个「完成 x / 共 y」也由后端算，前端不数数组长度（方案 §六 C）。
                    // 直接数已经摆好的 items，保证「格子里的点」与「格子上的数」永远一致。
                    .stats(dayStats(entry.getValue()))
                    .build());
        }
        return result;
    }

    /**
     * 一天那几项里数出完成情况 —— 分母只有已结算的（done / missed），
     * 「进行中」显示出来但不进分母（与 {@link #summarize} 同一口径，7 格加起来必须等于总览）。
     */
    private CompletionStatsDTO dayStats(List<ReminderRecordItemDTO> items) {
        int done = 0;
        int missed = 0;
        int inProgress = 0;
        for (ReminderRecordItemDTO item : items) {
            if ("done".equals(item.getStatus())) {
                done++;
            } else if ("missed".equals(item.getStatus())) {
                missed++;
            } else {
                inProgress++;
            }
        }
        int total = done + missed;
        return CompletionStatsDTO.builder()
                .totalCount(total)
                .doneCount(done)
                .missedCount(missed)
                .lateTakenCount(0)
                .inProgressCount(inProgress)
                .completionRate(total > 0 ? Math.round((double) done / total * 10000.0) / 100.0 : 0.0)
                .build();
    }

    /** 区间内的留痕行（已结算的每一次） */
    private List<ElderReminderOccurrence> occurrences(Long userId, LocalDate startDate, LocalDate endDate) {
        return occurrenceMapper.selectList(new LambdaQueryWrapper<ElderReminderOccurrence>()
                .eq(ElderReminderOccurrence::getUserId, userId)
                .ge(ElderReminderOccurrence::getDueAt, startDate.atStartOfDay())
                .lt(ElderReminderOccurrence::getDueAt, endDate.plusDays(1).atStartOfDay()));
    }

    /**
     * 区间内<b>还没落留痕</b>的那几次 —— 从 {@code elder_reminder} 上捞"应该响、还没结果"的。
     *
     * <p><b>为什么要 {@link MedicationReminderJudge#isMedication} 这一道筛</b>：
     * 留痕表里只有"吃药的事"（{@code recordOccurrence} 那一关拦的）。
     * 这里若不筛，老人设的「提醒我喝水」「下午三点复诊」会以"进行中"的身份混进来，
     * 于是两个数来自两个不同的总体 —— 分母里没有它们、显示里却有，数就说不通了。
     *
     * <p><b>为什么还要排掉"已经有留痕的"</b>：一条 daily 提醒响过之后 {@code remind_at}
     * 要等到次日才滚走（见 {@code settleRepeating}），在那之前它在库里仍是 pending、
     * {@code remind_at} 也还在今天 ⇒ 不排掉就会被重复算一次。
     */
    private List<Pending> notYetRecorded(Long userId, LocalDate startDate, LocalDate endDate,
                                         LocalDateTime now) {
        List<ElderReminder> pendingRows = elderReminderMapper.selectList(
                new LambdaQueryWrapper<ElderReminder>()
                        .eq(ElderReminder::getUserId, userId)
                        .eq(ElderReminder::getStatus, ElderReminder.Status.PENDING.getCode())
                        .ge(ElderReminder::getRemindAt, startDate.atStartOfDay())
                        .lt(ElderReminder::getRemindAt, endDate.plusDays(1).atStartOfDay()));

        Set<String> recorded = new HashSet<>();
        for (ElderReminderOccurrence row : occurrences(userId, startDate, endDate)) {
            recorded.add(key(row.getReminderId(), row.getDueAt()));
        }

        List<Pending> result = new ArrayList<>();
        for (ElderReminder reminder : pendingRows) {
            if (reminder.getRemindAt() == null
                    || !MedicationReminderJudge.isMedication(reminder.getContent(), reminder.getDrugName())
                    || recorded.contains(key(reminder.getId(), reminder.getRemindAt()))) {
                continue;
            }
            result.add(new Pending(reminder, reminder.getRemindAt(),
                    DoseTimeline.pastRecordWindow(reminder.getRemindAt(), now)));
        }
        return result;
    }

    private ReminderRecordItemDTO item(Pending pending) {
        ElderReminder reminder = pending.reminder();
        return ReminderRecordItemDTO.builder()
                .reminderId(reminder.getId())
                .content(reminder.getContent())
                .drugName(reminder.getDrugName())
                .dueTime(pending.dueAt().format(TIME_FORMAT))
                .status(pending.overdue() ? "missed" : STATUS_PENDING)
                .statusLabel(pending.overdue() ? "已漏掉" : "进行中")
                .build();
    }

    /** 留痕的唯一键（与库里 {@code uk_reminder_occurrence} 同一对） */
    private String key(Long reminderId, LocalDateTime dueAt) {
        return reminderId + "@" + dueAt;
    }

    private CompletionStatsDTO emptyStats() {
        return CompletionStatsDTO.builder()
                .totalCount(0).doneCount(0).missedCount(0).lateTakenCount(0)
                .inProgressCount(0).completionRate(0.0)
                .build();
    }

    /** 一次"应该响、还没落留痕"的提醒 */
    private record Pending(ElderReminder reminder, LocalDateTime dueAt, boolean overdue) {
    }
}
