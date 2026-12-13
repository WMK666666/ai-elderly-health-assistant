package com.example.backend.service;

import com.example.backend.model.entity.ElderReminder;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

/**
 * 老人定时提醒服务。
 * <p>
 * 存在的理由：既有的 {@code MedicationPlan} + {@code ProgressiveReminderServiceImpl} 只能按
 * 「日期 + 上午/中午/晚上/睡前」四个硬编码时刻提醒，表达不了「1 小时后提醒我」这类任意时间点。
 * 本服务承载任意绝对时刻的提醒（吃药、喝水、复诊……），并复用既有通知通道送达老人端。
 */
public interface ElderReminderService {

    /** 创建提醒的入参。字段较多，用命令对象避免一长串位置参数传错顺序。 */
    record CreateCommand(
            Long userId,
            LocalDateTime remindAt,
            String content,
            ElderReminder.Source source,
            String drugName,
            String rawUtterance,
            Long aiConversationId,
            ElderReminder.RepeatType repeatType,
            LocalDateTime repeatUntil,
            /**
             * 每 N 天重复一次时的 N（V18 新增）；只在 {@code repeatType=interval} 时有值。
             * <p>
             * 它与 {@code repeatUntil} 表达的是两件事——前者是<b>隔多久响一次</b>，
             * 后者是<b>整段疗程响到哪天为止</b>——合成一个参数就会退化成
             * 「先吃 7 天、每 3 天一次」这种数不清的配置项，所以分开放。
             */
            Integer intervalDays) {

        /**
         * 只提醒这一次（绝大多数）。
         * <p>
         * 之所以给工厂方法而不是让调用方填两个 null：{@code repeatType} 填错一个位置，
         * 老人说的一句「就今天」会变成每天响 —— 位置参数越多的记录越该靠名字传。
         */
        public static CreateCommand once(Long userId, LocalDateTime remindAt, String content,
                                         ElderReminder.Source source, String drugName,
                                         String rawUtterance, Long aiConversationId) {
            return new CreateCommand(userId, remindAt, content, source, drugName, rawUtterance,
                    aiConversationId, ElderReminder.RepeatType.NONE, null, null);
        }

        /**
         * 每天同一时刻提醒（医生开的药那种疗程）。
         *
         * @param repeatUntil 最后一次应响的时刻；null = 一直重复
         */
        public static CreateCommand daily(Long userId, LocalDateTime remindAt, String content,
                                          ElderReminder.Source source, String drugName,
                                          String rawUtterance, Long aiConversationId,
                                          LocalDateTime repeatUntil) {
            return new CreateCommand(userId, remindAt, content, source, drugName, rawUtterance,
                    aiConversationId, ElderReminder.RepeatType.DAILY, repeatUntil, null);
        }

        /**
         * 重复提醒的统一入口：既管「每天」，也管「每 N 天」。
         * <p>
         * 刻意<b>只留这一个建重复提醒的方法</b>（而不是再加一个 {@code everyNDays}）：
         * 两个方法只差参数类型，调用方迟早把 {@code null} 和 {@code 3} 传错位置 ——
         * 「疗程末在前还是间隔在前」这种事不该由人去记。{@code intervalDays} 为空或 {@code <2}
         * 一律当成每天，语义收缩只在<b>这一个地方</b>发生。
         *
         * @param intervalDays 每 N 天响一次；传 1 / null 表示每天
         * @param repeatUntil  最后一次应响的时刻；null = 一直重复
         */
        public static CreateCommand repeating(Long userId, LocalDateTime remindAt, String content,
                                              ElderReminder.Source source, String drugName,
                                              String rawUtterance, Long aiConversationId,
                                              Integer intervalDays, LocalDateTime repeatUntil) {
            boolean interval = intervalDays != null && intervalDays >= 2;
            return new CreateCommand(userId, remindAt, content, source, drugName, rawUtterance,
                    aiConversationId,
                    interval ? ElderReminder.RepeatType.INTERVAL : ElderReminder.RepeatType.DAILY,
                    repeatUntil, interval ? intervalDays : null);
        }

        /** 这条是不是重复提醒（每天、或每 N 天） */
        public boolean repeating() {
            return repeatType != null && ElderReminder.RepeatType.isRepeating(repeatType.getCode());
        }

        /** 往前滚一步跨几天：每天=1，「每 N 天」=N */
        public int stepDays() {
            return ElderReminder.RepeatType.stepDays(
                    repeatType == null ? null : repeatType.getCode(), intervalDays);
        }

        /**
         * 这条是不是「每 N 天」那一档 —— <b>只判档位，不判 N 合不合法</b>。
         * <p>
         * 合法性交给服务层 {@code ElderReminderServiceImpl#validate}：那里的报错话术能直接念给老人，
         * 而这里若顺手把 0 天「纠正」成每天，库里就少了一条「这句嘱托没听清」的痕迹。
         */
        public boolean isInterval() {
            return repeatType == ElderReminder.RepeatType.INTERVAL;
        }
    }

    /**
     * 创建一个提醒。
     * <p>
     * 注意：调用方应确保已经过「二次确认」——本方法只负责落库，不做确认交互。
     * <p>
     * {@code repeatType=daily} 时是一整段疗程：本行不会因为某一天确认或漏掉而终结，
     * 到点后 {@code remindAt} 会被滚到下一次（见 {@link #processDueReminders}），
     * 只有老人取消、或滚过 {@code repeatUntil} 才结束。
     *
     * @throws IllegalArgumentException 时间已过、时间过于久远、或内容为空时
     */
    ElderReminder create(CreateCommand command);

    /** 某天要提醒的事（老人端「我今天还有什么提醒」） */
    List<ElderReminder> listByDate(Long userId, LocalDate date);

    /**
     * 按 id 取一条（<b>限本人的</b>），取不到或不属于他都返回 {@code null}。
     * <p>
     * <b>为什么要它（2026-09-24）</b>：老人端到点窗里那一行现在会带 {@code elder_reminder.id}
     * 回到后端（见 {@code ScreenContext.ScreenItem#refId}），销账与收尾都要按这个 id
     * 把那一行查出来。只有 id、没有日期，{@link #listByDate} 用不上；
     * 而让它<b>带着 userId</b> 是硬要求 —— 光按 id 取会跨用户拿到别人的提醒。
     * <p>
     * <b>不限状态</b>：调用方要看的往往正是"它现在还是不是待处理"，
     * 按状态过滤等于把判断结论先吃掉（同 {@code AiToolServiceImpl#stillConfirmable} 那条理由）。
     */
    ElderReminder findById(Long userId, Long reminderId);

    /** 从某时刻起最近 N 条待提醒（用于「接下来有什么事」） */
    List<ElderReminder> listUpcoming(Long userId, LocalDateTime from, int limit);

    /**
     * 此刻该处理的提醒：已到点的，以及 {@code PRE_REMIND_MINUTES} 分钟内就要到点的。
     * <p>
     * 用于老人端「进页面时补拉」：实时推送只覆盖「页面已经开着」这一种情况，
     * 老人说「1 小时后提醒我」时他多半在别处，若这期间页面刷新过或刚打开 App，
     * 那条推送就永远收不到了——提醒等于没设。所以还要能按状态反查。
     * <p>
     * 往未来多看那 10 分钟，是为了让「提前提醒」这一声在页面刚打开时也拿得到
     * （窗口宽度见 {@code DoseTimeline#PRE_REMIND_MINUTES}，与调度侧同一个常量）。
     *
     * @param now 当前时间；只回看最近一天的，更早的不再翻出来打扰老人
     */
    List<ElderReminder> listDue(Long userId, LocalDateTime now);

    /**
     * 老人确认完成。仅本人可操作；已是终态则返回 false。
     * <p>
     * 连带把它推出去的那几条通知标记为「已读 + 已处理」——否则老人点「我已完成」之后，
     * 铃铛上那个红点还在，点开还看到一件自己刚做完的事。
     * <p>
     * <b>还没到点前 10 分钟的一律不认（返回 false）</b>：与日历上那个按钮、
     * 与语音那条路是同一道闸门（{@code DoseTimeline.recordableNow}）。
     * 只拦按钮的话，老人早上说一句「晚上的降压药我吃了」照样能把它销掉 ——
     * 而到了晚上他就再也收不到这条提醒了。调用方想知道"是不是时候没到"，
     * 用 {@link #recordableNow} 单独问一次，别拿 false 猜。
     */
    boolean markDone(Long userId, Long reminderId);

    /**
     * 这条提醒还没处理的话，它定在什么时刻；找不到 / 已处理 / 不是本人的返回 {@code null}。
     * <p>
     * <b>只读</b>，给调用方在动手之前把那句话说对：直接调 {@link #markDone} 而拿到 false 时，
     * 「还没到点」和「已经处理过了」是同一个 false，回话只能瞎猜 —— 而这两句话该说的内容
     * 完全不同（一句要报"到 17:50 就能记了"，另一句是"这条已经记过了"）。
     */
    LocalDateTime pendingRemindAt(Long userId, Long reminderId);

    /**
     * 这条提醒还等着处理吗 —— 是就把它整条给出来（含正文与药名），否则 {@code null}。
     * <p>
     * <b>为什么要它（2026-09-24）</b>：老人端点「我完成了」之前，
     * 后端要判"这是一条吃药的提醒、还是复诊/喝水"——两类提醒的规矩不一样
     * （吃药的过了这顿归家属，别的提醒过了多久都能点，见
     * {@link com.example.backend.service.ai.MedicationReminderJudge}）。
     * 那两样东西在实体上，光有 {@link #pendingRemindAt}（只有时刻）判不了。
     * <p>
     * {@link #pendingRemindAt} 仍留着：只关心时刻的调用方不必为了拿一个 {@code LocalDateTime}
     * 去接一整条实体。
     */
    ElderReminder findPending(Long userId, Long reminderId);

    /** 老人取消提醒。仅本人可操作；已是终态则返回 false */
    boolean cancel(Long userId, Long reminderId);

    /**
     * 每分钟调度入口：把到点的待提醒推送给老人，并推进状态。
     * <p>
     * 两段式：<br>
     * ① 到点前 10 分钟 → 提前提醒「再过10分钟该…了」<br>
     * ② 首次到点（notifyCount=0 且 remindAt ≤ now）→ 推送「该做某事了」<br>
     * ③ 到点后 10 分钟仍未确认（notifyCount=1）→ 追加一次催办，避免老人没注意到就彻底错过<br>
     * ④ 到点后 15 分钟仍未确认 → 老人端 + 家属端各一条「已超时」，只发一次（不改状态）
     * <p>
     * 四个时刻的间隔取自 {@code DoseTimeline}（与用药日历那条线同一组数字）。
     * <p>
     * 在此之前会先<b>结算重复提醒</b>（把 {@code remindAt} 滚到还没响过的那一次）。
     * 滚动必须在这一分钟级的地方做，不能交给每天 3:00 的过期任务：
     * 老人今天 18:00 没应声时，过期任务要等到<b>后天</b> 3:00 才够得着这行
     * （它的判据是 {@code remindAt <= now-24h}）——中间那一整天他不会收到任何提醒，
     * 而补推恰好落在凌晨三点。
     *
     * @return 本次实际推送的条数
     */
    int processDueReminders(LocalDateTime now);

    /**
     * 把超过 24 小时仍未处理的提醒标记为过期。
     * 不清表，只改状态——老人回头还是能看到「那天这条提醒我没处理」。
     * <p>
     * <b>只处理一次性提醒</b>：重复提醒某一天漏了不该让整个疗程停摆
     * （老人漏服一次就再也收不到提醒，是最糟的失败模式），它的收尾交给
     * {@link #processDueReminders} 的滚动逻辑按 {@code repeatUntil} 判定。
     *
     * @return 更新条数
     */
    int expireOutdated(LocalDateTime now);

    /**
     * 把某个药「每天同一时刻」的提醒，时刻挪到新的钟点（<b>日期不动</b>）。
     * <p>
     * 用在「老人改了吃法」之后。他让 AI 排了「每天晚饭后提醒我吃降压药，吃一周」，
     * 隔几天又把吃法改成早上 —— 那条提醒若不动，他会一直在<b>错的时间</b>被叫去吃那一顿。
     * 提醒走的是 {@code elder_reminder}（绝对时刻），日历走 {@code medication_plan}，
     * 改药箱频率只会重排日历，所以这一步必须单独做。
     * <p>
     * 只挪<b>还没响过</b>的那一次（{@code remindAt} 在未来）：已经响过的 {@code remindAt}
     * 落在过去，那是「本来该响的时间」，是事实，不改写。
     * <p>
     * 新钟点当天已经过了（下午改成「早上吃」）时，那一次顺延到下一天同一钟点：
     * 直接落成过去的时刻会被扫描任务当场补弹一次，等于凭空多催一顿。
     * 「每 N 天」的提醒顺延的是 <b>N 天</b>而不是一天——同样是为了保住「每隔几天」的相位不被挪歪。
     *
     * @param drugName 只动这个药的提醒（按 {@code elder_reminder.drug_name} 精确匹配）
     * @return 实际改了条数（没有匹配的提醒就返回 0，调用方不必当失败）
     */
    int shiftDailyTimeForDrug(Long userId, String drugName, LocalTime newTime);
}
