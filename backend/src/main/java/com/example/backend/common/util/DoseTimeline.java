package com.example.backend.common.util;

import com.example.backend.model.enums.ReminderStage;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * 服药时段与「一次服药的四声提醒」的<b>唯一真源</b>（2026-09-23 少爷定案）。
 *
 * <p><b>为什么要有这个类</b>：一顿药在系统里要走四个时刻 —— 提前提醒、到点、再次提醒、
 * 超时落漏服。这四个时刻原本散在四五处各写一遍：{@code ProgressiveReminderServiceImpl} 里一份
 * （提前 15、超时 10）、{@code PlanServiceImpl.resolveDisplayStatus} 里一份（+10 显示成漏服）、
 * {@code MissedDoseMonitorServiceImpl.isOverdue} 里<b>另起一套固定钟点</b>
 * （早 10:00 / 中 14:00 / 晚 21:00 / 睡前 23:00）、前端 {@code duePlanItems} 里又一份。
 * 只要有一份没跟上，老人看到的就是自相矛盾的两句话：日历上写着「漏服」，弹窗还在催他吃药。
 *
 * <p><b>产品口径（少爷拍板）</b>，T = 该服药的那一刻：
 * <pre>
 *   T-10 分钟  「即将到服药时间」  ← 此刻起「我吃了」按钮才可点，再往前一概不许记（按钮与语音两条路都拦）
 *   T          「该服药了」
 *   T+10 分钟  「再次提醒您服药」
 *   T+15 分钟  仍未记录 → 落漏服 / 显示未完成、通知家属
 * </pre>
 *
 * <p><b>「我吃了」的窗口是一段，不是半条射线（2026-09-24 少爷定）</b>：
 * 能记的区间是 <b>[T-10, T+15)</b> —— 两头都卡住，理由不一样：
 * <ul>
 *   <li>下界 T-10：再往前不许记。老人早上说一句「晚上的降压药我吃了」原本会被记上，
 *       于是晚上 18:00 那条提醒再也不会响，而系统以为他吃过了。</li>
 *   <li><b>上界 T+15：过了这顿就不许老人自己记了。</b>这一条是本轮新定的，起因是一个
 *       医生没说的话被系统说了：从前这里只有下界，于是老人可以把早上的药在晚上补记成
 *       「已服用」—— 而他吃下的时间已经变了。降压药跟昼夜节律走、部分激素药跟皮质醇走、
 *       抑酸药要求空腹，<b>服药时间是医嘱的一部分</b>，系统替他把一份错的时间记成"按时服用"，
 *       家属看到的服药率就是假的。</li>
 * </ul>
 * <p>
 * <b>⚠️ 这个区间只属于"服药记录"这一件事</b>，收在 {@link #recordableDoseNow} 里。
 * {@link #recordableNow} 是<b>另一条</b>判据（只卡下界），给"到点提醒的完成"用 ——
 * 两者一度被合成一个方法（2026-09-24 当天就拆回来了），结果是"提醒完成"那条路被一起卡住：
 * 老人 18:20 才想起来点「下午三点复诊」的完成按钮会被拒，可那条提醒本来就没有
 * "过时不许记"这回事。
 * <p>
 * 过了 T+15 之后这一顿走的是<b>家属那条路</b>：通知家属 → 家属联系老人 → 家属端确认补服。
 * 所以 {@link #recordableDoseNow} 返回 false 是<b>两种意思之一</b>：「还不到记的时候」或
 * 「已经过了这顿、不归你自己记了」，话术要分清楚（见 {@link #pastRecordWindow}）。
 *
 * <p><b>时段钟点是固定的四个</b>：早上 08:00 / 中午 12:00 / 晚上 18:00 / 睡前 21:00。
 * 它们同时是 {@code medication_plan.plan_date} 那一行"几点算到点"的口径。
 *
 * <p><b>⚠️ 前端有同一份照抄</b>：浏览器端 import 不到这个类，
 * {@code frontend/src/App.js} 里的 {@code getTimeBySlot} / {@code duePlanItems} / 日历按钮闸门
 * 抄的是同一组数字。<b>改这里必须同步改那边</b>，否则又是两处各说一套。
 */
public final class DoseTimeline {

    /** 提前量：到点前多少分钟弹「即将到服药时间」 */
    public static final int PRE_REMIND_MINUTES = 10;

    /** 记录闸门：到点前多少分钟起才允许记「我吃了」（按钮与语音共用这一条） */
    public static final int RECORDABLE_BEFORE_MINUTES = 10;

    /** 到点后多少分钟再提醒一声「再次提醒您服药」 */
    public static final int REMIND_AGAIN_AFTER_MINUTES = 10;

    /** 到点后多少分钟仍未记录就算漏服（落状态 + 通知家属） */
    public static final int OVERDUE_AFTER_MINUTES = 15;

    /**
     * 吃药的事、且已经过了这顿（T+15 及以后）时，对老人说的那一句（少爷 2026-09-24 定稿）。
     * <p>
     * <b>为什么收在这里</b>：三个入口是同一个处境 —— 语音销账（{@code VoiceCommandService}）、
     * 老人端「我完成了」按钮（{@code ElderReminderController}）、用药日历那一行（{@code PlanServiceImpl}）。
     * 各写一句就会出现"同一件事说三样话"，他会以为是三件不同的事。
     * 老人端 {@code ElderDueModal} 上那句是同一句话，但 JS 引不到这里，<b>改动必须两边一起</b>。
     */
    public static final String PAST_DOSE_WINDOW_REPLY = "这顿药已经过了时候啦，请和家属确定";

    // ── 「他自己说漏了吃」时按窗口状态回的那三句（少爷 2026-09-25 定稿，S4）───────────
    //
    // 为什么要分三句：从前"屏幕上没找到可销的行"被统一当成"已经过了这顿"，
    // 于是**还没到点**的老人会被告知"已经过了时候" —— 两句话方向正好相反，
    // 他会以为系统坏了（见 recordableDoseNow 返回 false 的两种缘故）。
    //
    // ⚠️ 与 PAST_DOSE_WINDOW_REPLY **不是同一句、也不要合并**：
    //    那一句是他"在到点窗里销账、而这一顿已过"时的定稿（2026-09-24，三个入口共用）；
    //    这三句是"他自己说漏了吃"时按窗口状态回答（2026-09-25）。两处处境不同、措辞也不同。

    /** 还没到 T-10（这一顿的提醒时间还没到） */
    public static final String NOT_YET_DOSE_REPLY = "还未到这个药品的服药时间";

    /** 落在 [T-10, T+15) —— 现在还能记，也还能吃 */
    public static final String RECORDABLE_DOSE_REPLY = "当前依然是可服药时间";

    /** 到了 T+15 及以后 —— 这顿归家属那条路 */
    public static final String PAST_DOSE_TIME_REPLY = "已经过了应该服药的时间，请联系家属";

    /**
     * 按「这一顿现在处在哪一段」回哪一句（见上面三条常量）。
     * <p>
     * 三段的分界就是别处那几个阈值，<b>不另写一份</b>：不到 T-10 = 还没到服药时间；
     * [T-10, T+15) = 仍可服药；T+15 及以后 = 已过、请联系家属。
     * <p>
     * 未知/空档位按"还没到"回：这句既不催他、也不惊动家属，是三者里最保守的一句。
     */
    public static String doseWindowReply(ReminderStage stage) {
        if (stage == ReminderStage.NOTIFY_FAMILY) {
            return PAST_DOSE_TIME_REPLY;
        }
        if (stage == null || stage == ReminderStage.NONE) {
            return NOT_YET_DOSE_REPLY;
        }
        return RECORDABLE_DOSE_REPLY;
    }

    /** 同上，直接给时刻时用。时刻缺失按"还没到"回。 */
    public static String doseWindowReply(LocalDateTime at, LocalDateTime now) {
        return doseWindowReply(at == null || now == null ? ReminderStage.NONE : stageOf(at, now));
    }

    /**
     * 这一顿（某天的某个时段）此刻处在哪一档。{@link #doseAt} 认不出时返回
     * {@link ReminderStage#NONE}（不猜，同 {@link #doseAt} 的理由）。
     */
    public static ReminderStage stageOf(LocalDate planDate, String timeSlot, LocalDateTime now) {
        LocalDateTime doseAt = doseAt(planDate, timeSlot);
        return doseAt == null ? ReminderStage.NONE : stageOf(doseAt, now);
    }

    private static final LocalTime MORNING = LocalTime.of(8, 0);
    private static final LocalTime NOON = LocalTime.of(12, 0);
    private static final LocalTime EVENING = LocalTime.of(18, 0);
    private static final LocalTime BEFORE_BED = LocalTime.of(21, 0);

    private DoseTimeline() {
    }

    /**
     * 时段 → 钟点，认不出的时段按早上 8 点。
     * <p>
     * 兜底取 8 点而不是 null：调用它的阶段推进不能因为一个脏时段就整段不跑
     * （那等于这顿药永远没有提醒）。
     */
    public static LocalTime slotTime(String timeSlot) {
        LocalTime time = slotTimeOrNull(timeSlot);
        return time == null ? MORNING : time;
    }

    /**
     * 时段 → 钟点，认不出时返回 {@code null}。
     * <p>
     * 给「只是展示、不该动手」的地方用（如 {@code resolveDisplayStatus}）：
     * 那里认不出时段时原样返回库里的状态，比猜一个 8 点把它显示成漏服要安全。
     */
    public static LocalTime slotTimeOrNull(String timeSlot) {
        if (timeSlot == null) {
            return null;
        }
        return switch (timeSlot) {
            case "morning" -> MORNING;
            case "noon" -> NOON;
            case "evening" -> EVENING;
            case "before_bed", "night" -> BEFORE_BED;
            default -> null;
        };
    }

    /** 时段中文名（播报与短信里念给老人听的版本） */
    public static String slotLabel(String timeSlot) {
        if (timeSlot == null) {
            return "";
        }
        return switch (timeSlot) {
            case "morning" -> "早上";
            case "noon" -> "中午";
            case "evening" -> "晚上";
            case "before_bed", "night" -> "睡前";
            default -> timeSlot;
        };
    }

    /** 提前提醒时刻：T-10 分钟 */
    public static LocalTime preRemindAt(String timeSlot) {
        return slotTime(timeSlot).minusMinutes(PRE_REMIND_MINUTES);
    }

    /** 再次提醒时刻：T+10 分钟 */
    public static LocalTime remindAgainAt(String timeSlot) {
        return slotTime(timeSlot).plusMinutes(REMIND_AGAIN_AFTER_MINUTES);
    }

    /** 漏服判定时刻：T+15 分钟 */
    public static LocalTime overdueAt(String timeSlot) {
        return slotTime(timeSlot).plusMinutes(OVERDUE_AFTER_MINUTES);
    }

    /**
     * 此刻这一顿还允许<b>老人自己</b>记吗 —— <b>只卡下界</b>（不到 T-10 不许记）。
     * <p>
     * 谁用它：<b>一条提醒的「我完成了」</b>——{@code ElderReminderController} 与
     * {@code ElderReminderServiceImpl#markDone}。老人 15:20 才想起来点「下午三点复诊」的完成按钮，
     * 这件事该让他办成；提醒过了一天才被记完成也不是错。
     * <p>
     * <b>⚠️ 它没有上界，这不是漏写（2026-09-24 拆回来的）</b>：当天一度把"服药"的
     * [T-10, T+15) 区间加在这里，于是"提醒完成"那条路被一起卡住 —— 过去的提醒再也完不成，
     * 而 {@code ElderReminderServiceImplTest} 里 4 个用例立刻变红。
     * 「过了这顿不给记」只属于服药，判据在 {@link #recordableDoseNow}。
     */
    public static boolean recordableNow(String timeSlot, LocalTime now) {
        return now != null && !now.isBefore(recordableFrom(timeSlot));
    }

    /**
     * 此刻这一顿药还允许<b>老人自己</b>记「我吃了」吗（= 落在 [T-10, T+15) 里）。
     * <p>
     * <b>销账这条链路专享</b>：老人端日历上那颗「我吃了」按钮、语音那条「我吃了」，
     * 以及 {@code AiToolServiceImpl#recordableDoseRows} 挑屏幕上还能销的那几行，都走它。
     * <b>按钮与语音必须是同一个判据</b>：只禁按钮的话，老人说一句
     * 「晚上的降压药我吃了」照样能提前销账。
     * <p>
     * 上界的道理见类注释；过了这一档就该说"这顿已经过了时候，得让孩子跟您确认"，
     * 而那个 false 与"还没到点"的 false 不是一回事——要分清就得问 {@link #pastRecordWindow}。
     */
    public static boolean recordableDoseNow(String timeSlot, LocalTime now) {
        if (now == null) {
            return false;
        }
        return !now.isBefore(recordableFrom(timeSlot)) && now.isBefore(overdueAt(timeSlot));
    }

    /**
     * 这一顿是不是<b>已经过了「我吃了」那个窗口</b>（= 到了 T+15 及以后）。
     * <p>
     * <b>为什么要单独分出这一问（2026-09-24）</b>：{@link #recordableDoseNow} 返回 false 有两种缘故，
     * 而它们对老人说的话正好相反 —— 一种该说「还不到记的时候呢，到 17:50 就能记了」，
     * 一种该说「这顿已经过了时候，我跟您家孩子说一声」。合成一句就必然有一半是错的：
     * 过了点还说"还不到时候"，老人会觉得系统坏了。
     */
    public static boolean pastRecordWindow(String timeSlot, LocalTime now) {
        return now != null && !now.isBefore(overdueAt(timeSlot));
    }

    /** 这一顿该在几点开始允许记录（用于话术里报时刻："17:50 之后就能记了"） */
    public static LocalTime recordableFrom(String timeSlot) {
        return slotTime(timeSlot).minusMinutes(RECORDABLE_BEFORE_MINUTES);
    }

    // ── 同一套阈值用在「绝对时刻」上（elder_reminder 那条线）────────────────────
    //
    // 定时提醒（「提醒我晚上八点吃药」「下午三点复诊」）的 T 不是时段钟点，而是它自己的
    // remindAt。四个时刻的间隔与用药日历<b>完全相同</b>，两条线共用这一组方法，
    // 才有"两条线一套时间线"这件事可言；各写一份就会出现"日历提前 10 分钟、提醒提前 15 分钟"
    // 这种老人一眼能看出来的不一致。

    /** 提前提醒时刻：T-10 分钟 */
    public static LocalDateTime preRemindAt(LocalDateTime at) {
        return at == null ? null : at.minusMinutes(PRE_REMIND_MINUTES);
    }

    /** 再次提醒时刻：T+10 分钟 */
    public static LocalDateTime remindAgainAt(LocalDateTime at) {
        return at == null ? null : at.plusMinutes(REMIND_AGAIN_AFTER_MINUTES);
    }

    /** 未完成判定时刻：T+15 分钟 */
    public static LocalDateTime overdueAt(LocalDateTime at) {
        return at == null ? null : at.plusMinutes(OVERDUE_AFTER_MINUTES);
    }

    /**
     * 这一刻事还允许被记「我完成了」吗 —— <b>只卡下界</b>（不到 T-10 不许记）。
     * <p>
     * 与 {@link #recordableNow(String, LocalTime)} 是同一条口径的两副面孔：
     * 一个是时段钟点，一个是绝对时刻。同 {@link #recordableNow(String, LocalTime)} 的说明，
     * <b>没有上界</b>：提醒的完成不该因为"过了时间"被拒。
     */
    public static boolean recordableNow(LocalDateTime at, LocalDateTime now) {
        return at != null && now != null
                && !now.isBefore(at.minusMinutes(RECORDABLE_BEFORE_MINUTES));
    }

    /**
     * 这条服药提醒此刻还允许<b>老人自己</b>销账吗（= 落在 [T-10, T+15) 里）。
     * <p>
     * 与 {@link #recordableDoseNow(String, LocalTime)} 同口径的绝对时刻版，给
     * {@code elder_reminder} 上那条<b>吃药</b>提醒用（「提醒我吃降压药」）。
     * <p>
     * <b>这里的上界不用防跨日</b>（与时段那一版不同）：{@code at} 是绝对时刻，
     * {@code at+15} 自然也在同一天那一侧，不存在"昨天那顿被今天同一钟点放进来"这种事。
     */
    public static boolean recordableDoseNow(LocalDateTime at, LocalDateTime now) {
        return at != null && now != null
                && !now.isBefore(at.minusMinutes(RECORDABLE_BEFORE_MINUTES))
                && now.isBefore(overdueAt(at));
    }

    /** 这条提醒是不是已经过了「我吃了」那个窗口（= 到了 T+15 及以后）。同 {@link #pastRecordWindow(String, LocalTime)} */
    public static boolean pastRecordWindow(LocalDateTime at, LocalDateTime now) {
        return at != null && now != null && !now.isBefore(overdueAt(at));
    }

    /**
     * 这一顿（<b>某天的某个时段</b>）是不是已经过了「我吃了」那个窗口 —— 用药日历那一行用。
     * <p>
     * 与 {@link #recordableDoseNow(LocalDate, String, LocalDateTime)} 是一对：
     * 那个说"现在能不能记"，这个说"是不是已经不归他自己记了"。
     * <p>
     * 时段认不出、或日期为空时返回 {@code false}（<b>不猜</b>）：猜一个 8 点会让一顿还没到点的药
     * 被判成漏服，而调用方拿它算的是<b>家属看到的按时服药率</b>。
     * <p>
     * ⚠️ 调用方若还要判"<b>昨天的</b>那顿"，光靠这里不够 —— 昨天的脏时段行会漏判。
     * 那种地方用 {@code DoseSettlement}（它把"日期在今天之前"也当作已过点）。
     */
    public static boolean pastRecordWindow(LocalDate planDate, String timeSlot, LocalDateTime now) {
        LocalDateTime doseAt = doseAt(planDate, timeSlot);
        return doseAt != null && pastRecordWindow(doseAt, now);
    }

    /**
     * 这一顿（<b>某天的某个时段</b>）的药，此刻还允许老人自己记吗 —— 用药日历那一行专用。
     * <p>
     * <b>为什么要它（2026-09-24 少爷要求"堵死所有入口"）</b>：前端的按钮可以不给点，
     * 但接口本身也得判 —— {@code PUT /api/v1/plan/{id}/action} 从前<b>没有任何时间闸门</b>，
     * 于是老人从到点窗那一侧照样能把过了这顿的药记成"已服"，而日历按钮与语音两条路都已经堵了。
     * 少这一道，"任何方法都不能自己补录"这句话就是假的。
     * <p>
     * 时段认不出时返回 {@code false}（不许记）：与前端同源 —— 前端那一行拿不到钟点时
     * （{@code minutesOfClock} 返回 null）也是判"不能记"，两处必须一个结论。
     */
    public static boolean recordableDoseNow(LocalDate planDate, String timeSlot, LocalDateTime now) {
        LocalDateTime doseAt = doseAt(planDate, timeSlot);
        return doseAt != null && recordableDoseNow(doseAt, now);
    }

    /**
     * 某天的某个时段是哪一刻（= 这一顿药的到点时刻）。
     * <p>
     * 日期为空、或时段认不出时返回 {@code null} —— <b>不猜</b>：猜一个 8 点会让闸门
     * 在错误的时间打开或关上，而调用方要拿它决定"要不要给老人记上"。
     */
    public static LocalDateTime doseAt(LocalDate planDate, String timeSlot) {
        LocalTime at = slotTimeOrNull(timeSlot);
        return (planDate == null || at == null) ? null : LocalDateTime.of(planDate, at);
    }

    /**
     * 这条提醒此刻处在哪一档（T-10 / T / T+10 / T+15）。
     * <p>
     * 用途：老人端要按档位决定弹窗标题、日历上怎么写、以及按钮能不能点。
     * <b>算在服务端</b>是为了让"提前 10 分钟、超时 15 分钟"只有这一处答案。
     *
     * @return 未到提前量时返回 {@link ReminderStage#NONE}（"还没到点，什么都别提醒"）
     */
    public static ReminderStage stageOf(LocalDateTime at, LocalDateTime now) {
        if (at == null || now == null) {
            return ReminderStage.NONE;
        }
        if (!now.isBefore(overdueAt(at))) {
            return ReminderStage.NOTIFY_FAMILY;
        }
        if (!now.isBefore(remindAgainAt(at))) {
            return ReminderStage.REMIND_AGAIN;
        }
        if (!now.isBefore(at)) {
            return ReminderStage.DUE_NOW;
        }
        if (!now.isBefore(preRemindAt(at))) {
            return ReminderStage.PRE_REMIND;
        }
        return ReminderStage.NONE;
    }
}
