package com.example.backend.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.dto.ConfirmMedicationResponseDTO;
import com.example.backend.model.dto.TodayPlanResponseDTO;
import com.example.backend.model.dto.WeeklyMedicationResponseDTO;
import com.example.backend.model.dto.ReminderResponseDTO;
import java.time.LocalDate;
import java.util.List;

public interface PlanService extends IService<MedicationPlan> {
    // 原有方法保留不变

    /**
     * 获取今日用药计划
     */
    TodayPlanResponseDTO getTodayPlan();

    /**
     * 确认服药
     */
    ConfirmMedicationResponseDTO confirmMedication(Long planId);

    // 「跳过服药」skipMedication(Long) 已于 2026-09-25 删除（少爷拍板，方案 §五）：
    // 漏服由系统按时间判定（T+15 扫描 + 通知家属），不接受老人自己认领。

    /**
     * 获取待提醒记录（轮询用）
     */
    List<ReminderResponseDTO> getPendingReminders();

    /**
     * 根据家庭药箱自动生成今日用药计划
     */
    TodayPlanResponseDTO generateDailyPlanFromMedicineBox(Long userId);

    /**
     * 这一味药<b>此刻该吃哪一盒</b>的 id：开封最早、还有货、没过期、在服的那一盒
     * （与「今天吃哪盒」是同一把尺子，见 {@code PlanServiceImpl.findServingBoxItems}）。
     *
     * <p><b>为什么要单独开一个口</b>（少爷 2026-09-26 乙方案）：日历上「同一味药只有一份日程」，
     * 但这一份日程<b>挂在哪一盒</b>是会变的 —— 先开封那盒吃光，明天的行就该改从下一盒扣。
     * 0 点复制（{@code ScheduledTask.generateNextDayMedicationPlan}）自己不能算这件事，
     * 否则「先开先吃」的规则会长出第二份实现，两处必然分叉。
     *
     * @return 在服那一盒的 id；这一味药暂时没有可用盒（都停了/都空了/都过期了）时返回 {@code null}
     */
    Long resolveServingBoxId(Long userId, Long drugId);

    /**
     * 这一味药在用药日历里<b>还有没有「今天及以后、还没服」的行</b>（只读）。
     *
     * <p><b>为什么要单开一个口</b>（少爷 2026-09-26）：老人在语音里说「帮我把这盒药排一下」，
     * 若这味药日历上本来就有一份日程，系统必须先问一句「日历里已经有它的安排了，要我帮您修改吗」——
     * 而不是闷头再排一遍、把老人自己定过的吃法悄悄覆盖掉。判据要能一眼答出"有没有"，
     * 所以收在这里，别让调用方自己去拼 {@code medication_plan} 的查询条件。
     *
     * <p><b>范围是「今天及以后」而不是「明天及以后」</b>：今天还没到点的那几顿同样是"已有的安排"，
     * 老人此刻改的正是它。只看明天的话，今天新加的疗程会被判成"没有安排"，
     * 第二次说同一味药时系统会再排一遍 —— 而它明明已经在催他了。
     *
     * <p><b>止日过了就自然回到「没有安排」</b>：那些行都已经不在"今天及以后"里，
     * 老人下次说这味药，系统按新建走 —— 这正是要的（旧疗程结束了，他是在开一趟新的）。
     *
     * @param drugId     认出药品库的药按这一列跨盒看（同名多盒共用一份日程）
     * @param boxItemId  认不出药品库的药（{@code drugId} 为空）退回按盒看
     */
    boolean hasUpcomingPendingPlan(Long userId, Long drugId, Long boxItemId);

    /**
     * 将药箱中的药品添加到用药计划（保存到数据库）
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots);

    /**
     * 同上，但排到<b>指定的那一天</b>（今天或明天）。
     * <p>
     * <b>为什么要多这一天参数（2026-09-22 少爷实测）</b>：老人说「帮我安排明天的用药提醒」，
     * 系统回的是「今天」的吃药提醒——他把话说明白了，系统却按默认的那天办了，
     * 而明天该吃的药到点一声不响。三参数的版本就是 {@code date = 今天} 的那一种情形，
     * 它现在转调本方法，所以「今天」的行为一个字没变。
     * <p>
     * <b>日期是"今天"还是"明天"由调用方定，本方法不替谁猜</b>：猜错一天等于提醒响在不该响的日子，
     * 而老人不会知道系统记成了哪天，只会觉得"提醒坏了"。
     * <p>
     * 有效期校验（{@code start_date} / {@code end_date}）也按<b>目标日期</b>判：
     * 明天就到期停药的那盒，排明天是排不进去的。
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots, LocalDate date);

    /**
     * 加入用药日历（2026-09-23 少爷口径）：<b>连带把「从哪天吃到哪天」一起定下来</b>。
     * <p>
     * 与上面两个版本的区别不只是多两个参数，而是<b>职责换了个位置</b>：
     * 「开始 / 结束服药日期」原先在<b>加药进药箱</b>时问，现在搬到了这一步 ——
     * 药箱只回答"家里有没有这盒药"（可能只是备用），"打算从哪天吃到哪天"是排日程时才说的事。
     * <p>
     * 本方法做三件事：
     * <ol>
     *   <li>把两个日期<b>写回药箱条目</b>（{@code user_medicine_box.start_date / end_date}）——
     *       它们是"每天该不该排他"的唯一真源：0 点复制、按历史补今天、间隔服药数格子，
     *       以及「同名多盒哪盒在吃」全都读这两列。<b>刻意不给 medication_plan 加列</b>：
     *       日历是"一天一行"的流水，疗程是这盒药的属性；同一件事存两处，必然有一处先过期。</li>
     *   <li>把区间内的日历行<b>铺出来</b>（{@code [max(开始日, 今天), min(结束日, 有效期)]}，
     *       间隔服药只铺该吃的那些天）。为什么要铺而不是只排一天：
     *       只排一天的话，"未来才开始吃"的盒子没有任何链头 —— 0 点复制只捞得到
     *       <b>前一天</b>的行，前一天没有行，这一盒就永远开不了头；
     *       间隔服药同理（不该吃的那天没有行，第二天就断链了）。</li>
     *   <li>铺之前先把该盒<b>今天及以后</b>的"还没服"的行清掉 —— 老人改了区间（或改了时段）
     *       等于重排整个未来。已服/已跳过/已错过的那几行留着：那是已经发生的事。</li>
     * </ol>
     * <p>
     * 幂等：同样的入参跑两遍，第二遍只删掉自己刚写的行再原样写回来。
     *
     * @param startDate 开始服药日期；为空按今天
     * @param endDate   结束服药日期；为空表示"没说吃到哪天"，只排开始那天，之后靠 0 点复制滚
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                    LocalDate startDate, LocalDate endDate);

    /**
     * 加入用药日历 —— 把「打算怎么吃」整组一次定下来（2026-09-24）。
     * <p>
     * 比上一版多 {@code frequency} / {@code dosage} 两项：这两栏原先在
     * <b>加药进药箱</b>时填，现在和起止日期一样搬到了这一步（少爷口径）——
     * 药箱只回答"家里有没有这盒药"（可能只是一盒还没打算吃的备用药，
     * 老人也常常答不出"一次几片"），"怎么吃"是排日程时才说的事。
     * <p>
     * <b>为什么频率必须先写回药箱、再铺行</b>（顺序要紧）：
     * {@code fillPlanRows} 靠 {@code boxItem.getFrequency()} 判"今天该不该吃"
     * （间隔服药的格子原点）与一天几顿。反过来先铺后写，铺出来的还是旧吃法，
     * 而且 0 点复制、缺药预警、周报读的都是药箱那一列 —— 三处会各说各话。
     *
     * @param frequency 用药频率；为空 = 没说，保持药箱里原值不动
     * @param dosage    每次用量；为空 = 没说，保持药箱里原值不动
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                    LocalDate startDate, LocalDate endDate,
                                    String frequency, String dosage);

    /**
     * 加入用药日历 —— 同上，但<b>允许把「吃到哪天」清空</b>（2026-09-24，#49 单药疗程）。
     * <p>
     * <b>为什么要有这一版：</b>上面那一版对 {@code endDate} 的"空"有固定含义——
     * <b>保持药箱里原值不动</b>（老人这次只改了别的项，别把上次说的止日抹掉），
     * 所以调用方传 null 是<b>没有表达力</b>的：它说不出"他这次说的是<b>一直吃</b>"这句话。
     * <p>
     * 而"一直吃"必须能覆盖掉旧的止日，否则是个<b>静默的错</b>：
     * 老人这回说「这盒药以后一直吃」，药箱里却还留着上回那个止日，
     * 0 点复制抄到那天<b>就不再往下抄了</b>——提醒自己停了，而他一个字都没被告知，
     * 更不会想到是几个月前说过的另一句话把它掐掉的。
     *
     * @param clearEndDate true = 把 {@code end_date} 写成 NULL（不设止日）；此时 {@code endDate} 应为 null
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                    LocalDate startDate, LocalDate endDate,
                                    String frequency, String dosage, boolean clearEndDate);

    /**
     * 重排某药<b>某一天</b>的计划行（先把那天该药已有的行删掉，再按新时段重建）。
     * <p>
     * <b>只能用在还没到的日子上</b>（方法内部会拦）：明日计划的时段是从最近几天的计划行
     * 复制出来的，所以「改了用法要明天生效」这件事，唯一的落点就是提前把明天的行改成新时段。
     * 反过来，拿它去动今天就会抹掉老人已经吃过的记录，所以那里必须拦住而不是「小心使用」。
     */
    void reschedulePlanForDate(Long userId, Long boxItemId, LocalDate date, List<String> timeSlots);

    /**
     * 把<b>今天</b>还没服的该药计划改成「已取消」，返回改了几条。
     * <p>
     * <b>为什么是「已取消」而不是删、也不是「漏服」</b>：
     * <ul>
     *   <li>删了就查不出「今天本来该吃几顿」；</li>
     *   <li>记成漏服是<b>冤枉人</b>——不是老人忘了，是药没了，
     *       而家属端的漏服统计只认 {@code MISSED}，他会因此多背一笔；</li>
     *   <li>{@code CANCELLED} 既不进漏服统计，也不再触发到点提醒，
     *       而记录仍在，看得出这顿是「取消了」而不是「吃了」。</li>
     * </ul>
     * 已经吃过的那几顿（{@code TAKEN}）一条都不动——那是服药记录，
     * 药吃完了不等于没吃过。
     * <p>
     * <b>只在「这种药彻底没货了」时调用</b>：柜子里还有一盒备货的话，
     * 晚上这顿是要照常提醒的（他吃的是那一盒），取消了等于让他断药。
     *
     * @param boxItemId 该药在药箱里的条目；传 null 表示只按 drugId 找
     * @param drugId    药品库身份；为 null 时只按 boxItemId 找
     *                  （身份拿不到时不敢按「同一种药」外扩，会误伤别的药）
     */
    int cancelTodayPendingPlans(Long userId, Long boxItemId, Long drugId);

    /**
     * 清空用户的所有用药计划（仅用于测试）
     */
    void clearAllPlans(Long userId);

    /**
     * 获取用户一周内的用药记录（包括已删除但在查询范围内的记录）
     */
    WeeklyMedicationResponseDTO getWeeklyMedicationRecords(Long userId);

    /**
     * 扣一笔药箱库存。
     *
     * <p><b>为什么要在接口上开这个口子</b>：家属代记「补服」也要扣一笔 —— 老人确实吃了。
     * 而"扣多少"（{@code DosageAmountParser} 解析，解析不出来按 1 份）和
     * "怎么扣"（{@code deductInventory} 的条件更新）都在 {@code PlanServiceImpl} 里，
     * 在别处再抄一份就是"两处各写一遍"—— 哪天解析规则改了必然只改一处。
     * 这个项目已经在"同名多盒 / 两条提醒线"上栽过好几次。</p>
     *
     * @param boxItemId 药箱那一行的 id；为 null 时什么都不做（这顿药没挂药箱）
     * @param dosage    这顿的用量文本，如 "1片"
     */
    void deductInventory(Long boxItemId, String dosage);


    /**
     * 统一执行用药操作（幂等接口）
     * @param planId 用药计划ID
     * @param userId 用户ID
     * @param action 操作类型：confirm（确认服药）、skip（跳过服药）、undo（撤销服药）
     */
    ConfirmMedicationResponseDTO executeMedicationAction(Long planId, Long userId, String action);
}
