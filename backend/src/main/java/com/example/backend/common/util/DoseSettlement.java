package com.example.backend.common.util;

import com.example.backend.model.entity.MedicationPlan;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一顿药用**「结算口径」**看，最终是什么结局 —— 周报与一周记录共用的<b>唯一一把尺子</b>
 * （2026-09-25 少爷拍板「两线分开」方案 §四）。
 *
 * <p><b>为什么要有这个类</b>：周报（{@code WeeklyReportServiceImpl}）和一周用药记录
 * （{@code PlanServiceImpl#getWeeklyMedicationRecords}）都要回答同一个问题 ——
 * 「这一顿算完成了、算漏了、还是还没轮到」——而它们此前各算各的。
 * 这与 {@link DoseTimeline} 被抽出来的理由是同一个：两份判据迟早分叉，
 * 于是"周报说按时率 5%、一周记录里那一顿却是绿的"这种自相矛盾就会出现。
 *
 * <p><b>它跟 {@code MedicationPlan.Status} 不是一回事，别混</b>：那个是库里存的<b>原始状态</b>，
 * 这个是<b>算率时</b>的口径。差别只在两种情形上：
 * <ul>
 *   <li><b>到过点却还写着 {@code pending}</b> —— 库里的状态是"没记录"，可时间上这顿早就该有结论了
 *       （{@link DoseTimeline#pastRecordWindow}）。算率时它就是<b>漏</b>，不是"还没轮到"。
 *       不这么算，"数字会自己变"的毛病会换个样子回来。</li>
 *   <li><b>{@code cancelled}</b> —— 那是<b>系统</b>写的（改吃法时把今天剩余待服作废，
 *       见 {@code PlanServiceImpl}），不是老人漏了。它既不该进分子也不该进分母 ⇒
 *       {@link Outcome#VOID}。</li>
 * </ul>
 *
 * <p><b>分母口径（少爷 2026-09-25 拍板）</b>：只有<b>「结算过」</b>的才进分母
 * （{@link Outcome#settled()}）。而"结算过"是**两条路任一条成立**：
 * <ol>
 *   <li><b>已有结论</b> —— 他记了（taken / completed）、家属补了（late_taken）、系统判漏了（missed）；</li>
 *   <li><b>时间上已经过了它那一顿</b> —— 日期在今天之前，或已经过了 T+15。</li>
 * </ol>
 * 两条都要，缺哪条都会出毛病：
 * <ul>
 *   <li>只要第 2 条（纯看时间）—— 他会发现"我 7:55 就记过了，怎么周报里没算我"。
 *       而且早上刚记完那一刻分母是 0，率会先变成 0/0 再慢慢长回来；</li>
 *   <li>只要第 1 条 —— 少爷要修的正是这个：<b>今天下午才吃的那顿不该现在就进分母</b>，
 *       否则按时率每隔几小时自己涨一次，家属看到的是个活数。</li>
 * </ul>
 *
 * <p>⚠️ <b>分子永远只有 {@link Outcome#TAKEN}</b>：补服（{@link Outcome#LATE_TAKEN}）
 * 进分母、不进分子 —— 它等于"老人晚了几小时"，把它算成按时，本轮堵老人端就白堵了
 * （{@code LateTakenTest} 有扳机用例钉着）。
 */
public final class DoseSettlement {

    /**
     * 这一顿在**算率那个口径**下的结局。
     * <p>
     * ⚠️ 未知码落到 {@link Outcome#NOT_YET} 之前会先过一遍"时间到了没"：
     * {@code MedicationPlan.Status.fromCode} 对未知码默认返回 {@code PENDING}，
     * 所以我们不能因为读到 PENDING 就当它"还没轮到"——今天是几号说了算。
     */
    public enum Outcome {

        /** 还没轮到它（日期还没到 / 还不到 T+15）。<b>不进分母</b> */
        NOT_YET,

        /** 老人在 [T-10, T+15) 里自己记的 —— <b>唯一的分子</b> */
        TAKEN,

        /** 家属核实后代记的补服：<b>进分母、不进分子</b> */
        LATE_TAKEN,

        /** 漏了（系统判的，或到过点还没记录）—— 进分母、不进分子 */
        MISSED,

        /** 系统作废（改吃法撤销的那几顿）：两桶都不进，别拿它算老人头上 */
        VOID;

        /** 结算过了吗 —— 这就是"到过点"，也是进分母的条件。 */
        public boolean settled() {
            return this == TAKEN || this == LATE_TAKEN || this == MISSED;
        }

        /** 算分子吗 —— 只有按时记下的才算。 */
        public boolean counted() {
            return this == TAKEN;
        }
    }

    private DoseSettlement() {
    }

    /**
     * 把（计划日期、时段、库里状态）翻成算率口径的结局。
     *
     * @param planDate 这一顿是哪一天的（可为 null ⇒ 判不出"到过点"，按 {@link Outcome#NOT_YET}）
     * @param timeSlot 时段（{@code morning/noon/evening/before_bed}）——
     *                 认不出时段且日期不在今天之前时同样按 {@link Outcome#NOT_YET}
     *                 （与 {@link DoseTimeline#pastRecordWindow} 同一取舍：不猜）
     * @param status   库里/记录里的原始状态码（大小写不敏感，可为 null）
     * @param now      此刻（北京时间）。为 null 时只有"已有结论"那一条路能成立
     */
    public static Outcome of(LocalDate planDate, String timeSlot, String status, LocalDateTime now) {
        MedicationPlan.Status raw = MedicationPlan.Status.fromCode(
                status == null ? null : status.trim().toLowerCase());

        if (raw == MedicationPlan.Status.CANCELLED) {
            return Outcome.VOID;
        }
        switch (raw) {
            case TAKEN:
            case COMPLETED:
                return Outcome.TAKEN;
            case LATE_TAKEN:
                return Outcome.LATE_TAKEN;
            case MISSED:
                return Outcome.MISSED;
            default:
                // pending / skipped / 认不得的码：库里的状态说明不了什么，交给时间判
                break;
        }
        return hasPassedItsWindow(planDate, timeSlot, now) ? Outcome.MISSED : Outcome.NOT_YET;
    }

    /**
     * 这一顿是不是<b>已经过了它那一顿</b>（= 日期在今天之前，或已过 T+15）。
     * <p>
     * 日期判据摆在前面是有用的：<b>昨天的顿无论时段认不认得出，都一定是过点了的</b>。
     * 少了它，一行脏时段的老数据会永远从分母里漏掉，而那正是"漏服"最该被算上的地方。
     */
    public static boolean hasPassedItsWindow(LocalDate planDate, String timeSlot, LocalDateTime now) {
        if (planDate == null || now == null) {
            return false;
        }
        return planDate.isBefore(now.toLocalDate())
                || DoseTimeline.pastRecordWindow(planDate, timeSlot, now);
    }
}
