package com.example.backend.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.DailyLessonService;
import com.example.backend.service.ElderReminderService;
import com.example.backend.service.PlanService;
import com.example.backend.service.ProgressiveReminderService;
import com.example.backend.service.ai.DrugBoxSlotParser;
import com.example.backend.config.ScheduledLock.DistributedTaskLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.Duration;
import java.time.ZoneId;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 定时任务组件
 * 用于处理后台周期性任务
 */
@Component
public class ScheduledTask {

    private static final Logger logger = LoggerFactory.getLogger(ScheduledTask.class);

    @Autowired
    private UserMedicineBoxMapper userMedicineBoxMapper;

    @Autowired
    private MedicationPlanMapper medicationPlanMapper;

    /** 「这一味药此刻该吃哪一盒」的唯一口径在 PlanServiceImpl —— 0 点复制要用，别在这里再写一遍 */
    @Autowired
    private PlanService planService;

    @Autowired
    private DailyLessonService dailyLessonService;

    @Autowired
    private ProgressiveReminderService progressiveReminderService;

    @Autowired
    private ElderReminderService elderReminderService;

    @Autowired
    private DistributedTaskLock distributedTaskLock;

    // ── 这里原有「每天凌晨 1 点把过期药置 stopped」的任务，2026-09-19 已删除 ──────────────
    // 它唯一实际做的事情，是把过期药从老人眼前藏起来：药箱列表默认只给 active 状态，
    // 「已过期」提醒（MedicineBoxService.getTodayExpiredMedicines）也要求 active，
    // 两处同时把它排除掉 —— 结果是老人永远看不到「这盒过期了，该扔了」，
    // 而那恰恰是最该说给他听的一句话。过期的药不是垃圾，是还没扔的垃圾。
    //
    // 现在「过期」是**查询时算出来的**（拿 expiryDate 跟今天比），不是半夜偷偷改状态：
    // 药继续留在药箱里、带红条，老人什么时候想扔再扔；扔的动作由他自己做（丢弃 / 对 AI 说）。
    // 那个任务里的 newlyExpiredList 从加进来起就只是个打日志的 TODO，从未落库，一并删掉。
    //
    // 安全性已确认：日历两条生成路径本来就各自排除过期药
    // （本类 generateNextDayMedicationPlan 的「检查3」、PlanServiceImpl 生成时的 expiryDate 判断），
    // 所以不再改 status 也不会让老人吃到过期药。
    // 连带影响见 MedicineBoxServiceImpl.getShortageWarnings —— 那里的查询条件已补上「排除已过期」，
    // 否则过期药会被算成「还能吃 3 天，快去买」，那就成了让老人再去买一盒过期的。

    /**
     * 「这一份日程属于哪一味药」的键：认得出药品库的按 {@code drug_id}，认不出才退回 {@code box_item_id}。
     *
     * <p><b>为什么判重必须按药、不能只按盒</b>：同名多盒在<b>日历</b>上共用一份日程，
     * 今天那几行可能已经改挂到另一盒（上一盒吃光、自动换盒）。按盒比会把
     * 「今天已经排过这一味药」误判成「今天还没排」，于是又复制出一份 —— 同一顿两行。
     * 口径与 {@code PlanServiceImpl.sameDrugQuery} 一致：drug_id 为空时没有可共享的身份，只能按盒。
     */
    private static String planDrugKey(Long drugId, Long boxItemId) {
        if (drugId != null) {
            return "d" + drugId;
        }
        return boxItemId == null ? null : "b" + boxItemId;
    }

    /**
     * 每天凌晨0点执行：根据前一天的用药日历生成新的用药日历
     * Cron表达式：0 0 0 * * ? 表示每天凌晨0点执行
     *
     * <p>⚠️ {@code zone} 必须显式写：不写时用 JVM 默认时区，而容器默认是 UTC ——
     * 那样这条"0 点复制"实际会在<b>北京早上 8 点</b>才跑，当天 8:00 那顿药的行
     * 要等到 8:00 才铺出来，「T-10 提前提醒（07:50）」当天就赶不上了。
     * 全局默认时区虽已在 {@code BusinessTimeZoneConfig} 里设好，但这里写明更不容易被误删。
     */
    @Scheduled(cron = "0 0 0 * * ?", zone = "Asia/Shanghai")
    @Transactional(rollbackFor = Exception.class)
    public void generateNextDayMedicationPlan() {
        String lockToken = acquireLock("generate-next-day-plan");
        if (lockToken == null) return;
        logger.info("=== 开始执行生成下一天用药计划定时任务 ===");
        
        try {
            LocalDate today = LocalDate.now(BUSINESS_ZONE);
            LocalDate yesterday = today.minusDays(1);
            logger.info("当前日期: {}, 前一天: {}", today, yesterday);
            
            // 查询所有用户昨天的用药计划（不区分deleted状态，因为需要复制）
            LambdaQueryWrapper<MedicationPlan> queryWrapper = new LambdaQueryWrapper<>();
            queryWrapper.eq(MedicationPlan::getPlanDate, yesterday);
            
            List<MedicationPlan> yesterdayPlans = medicationPlanMapper.selectList(queryWrapper);
            logger.info("查询到{}个昨天的用药计划", yesterdayPlans.size());
            
            if (yesterdayPlans.isEmpty()) {
                logger.info("昨天没有用药计划，跳过生成");
                return;
            }
            
            int successCount = 0;
            int skippedCount = 0;
            int expiredCount = 0;
            int endedCount = 0;
            int failedCount = 0;
            // 「两天吃一次 / 三天吃一次」的药今天不是该吃的格子 → 不排今天。
            // 单独计数是为了能在日志里跟「停用/过期/已结束」区分开：
            // 那几种是**这盒药不该再吃**，这个只是**今天正好轮到不吃**。
            int intervalSkippedCount = 0;
            
            // 按用户分组处理
            Map<Long, List<MedicationPlan>> plansByUser = new HashMap<>();
            for (MedicationPlan plan : yesterdayPlans) {
                plansByUser.computeIfAbsent(plan.getUserId(), k -> new ArrayList<>()).add(plan);
            }
            
            // 为每个用户生成今天的用药计划
            for (Map.Entry<Long, List<MedicationPlan>> entry : plansByUser.entrySet()) {
                Long userId = entry.getKey();
                List<MedicationPlan> userPlans = entry.getValue();
                
                logger.info("为用户 {} 生成用药计划，昨天有 {} 个计划", userId, userPlans.size());

                // 「今天已经有计划的盒」——通常是刚被「改吃法」重排过的：
                // reschedulePlanForDate 已经把旧的删掉、按新频率写好了今天这一天。
                // 这样的盒**整盒跳过复制**。不跳的话有两个后果，实测都发生过：
                //   ① 昨天那套<b>旧时段</b>会在今天重新长出来 —— 老人刚把「一天三次」改成
                //      「一天一次」，中午晚上两顿又冒回来了，等于改了白改；
                //   ② 重排已经写过的那一行会再被复制一份 —— 同一顿药提醒他两次。
                // 一次性按用户捞出来，不是循环里一盒一查（那一盒一次查询是 N+1）。
                // ⚠️ 这个集合按「哪一味药」收敛，**不是按哪一盒**（少爷 2026-09-26）：
                //   同名多盒在日历上共用一份日程，今天那几行可能已经改挂到另一盒（上一盒吃光自动换盒）。
                //   这时若还按 box_item_id 比，就会把"今天已经排过这一味药"误判成"还没排"，
                //   于是又插一份 —— 同一顿出现两行，正是这次要修掉的那个重复。
                Set<String> scheduledToday = new HashSet<>();
                for (MedicationPlan p : medicationPlanMapper.selectList(
                        new LambdaQueryWrapper<MedicationPlan>()
                                .eq(MedicationPlan::getUserId, userId)
                                .eq(MedicationPlan::getPlanDate, today))) {
                    String key = planDrugKey(p.getDrugId(), p.getBoxItemId());
                    if (key != null) {
                        scheduledToday.add(key);
                    }
                }
                
                for (MedicationPlan yesterdayPlan : userPlans) {
                    try {
                        // 检查0：这盒今天已经有计划了（多半是刚改过吃法重排出来的）→
                        // 不要再用昨天那套覆盖它。跳过的效果是「重排结果自己往后滚动」：
                        // 今天保持重排后的样子，明天再由今天复制过去。
                        String yesterdayKey = planDrugKey(yesterdayPlan.getDrugId(),
                                yesterdayPlan.getBoxItemId());
                        if (yesterdayKey != null && scheduledToday.contains(yesterdayKey)) {
                            logger.info("今天已有这一味药的计划（可能刚改过吃法/刚换过盒），跳过复制 - drugId: {}, boxItemId: {}",
                                    yesterdayPlan.getDrugId(), yesterdayPlan.getBoxItemId());
                            skippedCount++;
                            continue;
                        }
                        // 检查对应的药箱条目是否有效
                        if (yesterdayPlan.getBoxItemId() != null) {
                            UserMedicineBox boxItem = userMedicineBoxMapper.selectById(yesterdayPlan.getBoxItemId());
                            
                            if (boxItem == null) {
                                logger.warn("药箱条目不存在，跳过 - boxItemId: {}", yesterdayPlan.getBoxItemId());
                                skippedCount++;
                                continue;
                            }
                            
                            // 检查1：药物是否已停用
                            if (!UserMedicineBox.Status.ACTIVE.getCode().equals(boxItem.getStatus())) {
                                logger.info("药物已停用，不加入今日计划 - boxItemId: {}, status: {}", 
                                        boxItem.getId(), boxItem.getStatus());
                                skippedCount++;
                                continue;
                            }
                            
                            // 检查2：结束服药日期是否已过
                            if (boxItem.getEndDate() != null && boxItem.getEndDate().isBefore(today)) {
                                logger.info("结束服药日期已过，不加入今日计划 - boxItemId: {}, endDate: {}", 
                                        boxItem.getId(), boxItem.getEndDate());
                                endedCount++;
                                continue;
                            }
                            
                            // 检查3：药物是否已过期
                            // 判据与全项目统一为「expiryDate < 今天才算过期」（到期当天还能吃），
                            // 详见 PlanServiceImpl 生成日程处那段说明
                            if (boxItem.getExpiryDate() != null && boxItem.getExpiryDate().isBefore(today)) {
                                logger.info("药物已过期，不加入今日计划 - boxItemId: {}, expiryDate: {}", 
                                        boxItem.getId(), boxItem.getExpiryDate());
                                expiredCount++;
                                continue;
                            }
                            
                            // 检查4：开始服药日期是否已到。
                            // 开始日期<b>为空 = 这盒还没安排</b>（2026-09-23 起药箱新增不再补今天）：
                            // 老人只是把一盒药记进药箱备着，没说从哪天开始吃 —— 此时不能替他排。
                            // 这一层必须显式判空：上面的 findServingBoxItems 靠 SQL 的
                            // start_date <= 今天 天然排除 NULL，而这里读的是"昨天留下的行"，
                            // 判空条件一漏，一个被清掉开始日期的盒子就会天天滚动着提醒他吃药。
                            if (boxItem.getStartDate() == null) {
                                logger.info("开始服药日期为空（这盒还没安排），不加入今日计划 - boxItemId: {}",
                                        boxItem.getId());
                                skippedCount++;
                                continue;
                            }
                            if (boxItem.getStartDate().isAfter(today)) {
                                logger.info("开始服药日期未到，不加入今日计划 - boxItemId: {}, startDate: {}", 
                                        boxItem.getId(), boxItem.getStartDate());
                                skippedCount++;
                                continue;
                            }

                            // 检查5：这盒是「两天/三天吃一次」的药，今天正好不是该吃的格子 → 今天不排。
                            // 跳的是<b>这一天的行</b>，不是把这盒药停掉：后天到格子了照样会有行。
                            // 判据真源在 DrugBoxSlotParser.dueOn（老词形「隔日一次」也按 2 天算），
                            // 跟「改吃法重排明天」用的是同一个纯函数——两处各写一份必然分叉。
                            if (!DrugBoxSlotParser.dueOn(boxItem.getFrequency(), boxItem.getStartDate(), today)) {
                                logger.info("今天不是该吃这盒的日子（间隔服药），不加入今日计划 - boxItemId: {}, frequency: {}, startDate: {}",
                                        boxItem.getId(), boxItem.getFrequency(), boxItem.getStartDate());
                                intervalSkippedCount++;
                                continue;
                            }
                        }
                        
                        // 创建新的用药计划
                        MedicationPlan newPlan = new MedicationPlan();
                        newPlan.setUserId(yesterdayPlan.getUserId());
                        newPlan.setDrugId(yesterdayPlan.getDrugId());
                        // 挂到「这一味药此刻在服的那一盒」，而不是昨天那行挂的那一盒：
                        // 昨晚那盒吃光了，今天的行就该从下一盒扣（先开先吃，少爷 2026-09-26 乙方案）。
                        // 查不到在服的盒（都停了/都空了/都过期了）→ 退回昨天的盒，与改动前一致。
                        Long servingBoxId = planService.resolveServingBoxId(
                                yesterdayPlan.getUserId(), yesterdayPlan.getDrugId());
                        newPlan.setBoxItemId(servingBoxId != null ? servingBoxId
                                : yesterdayPlan.getBoxItemId());
                        newPlan.setPlanDate(today);
                        newPlan.setTimeSlot(yesterdayPlan.getTimeSlot());
                        newPlan.setDosageAtTime(yesterdayPlan.getDosageAtTime());
                        newPlan.setStatus(MedicationPlan.Status.PENDING.getCode()); // 新计划状态为待服用
                        newPlan.setRemindBefore(yesterdayPlan.getRemindBefore());
                        
                        int result = medicationPlanMapper.insert(newPlan);
                        if (result > 0) {
                            successCount++;
                            logger.debug("成功创建用药计划 - planId: {}, drugId: {}, timeSlot: {}", 
                                    newPlan.getId(), newPlan.getDrugId(), newPlan.getTimeSlot());
                        }
                        
                    } catch (Exception e) {
                        // 单条失败不影响其他用户，但必须计数并在日志中完整记录，便于事后补偿
                        failedCount++;
                        logger.error("创建用药计划失败 - yesterdayPlanId: {}, userId: {}",
                                yesterdayPlan.getId(), yesterdayPlan.getUserId(), e);
                    }
                }
            }
            
            logger.info("=== 生成下一天用药计划完成 === 成功: {}, 跳过: {}, 已结束: {}, 已过期: {}, 间隔未到: {}, 失败: {}", 
                    successCount, skippedCount, endedCount, expiredCount, intervalSkippedCount, failedCount);
            if (failedCount > 0) {
                logger.warn("有 {} 条用药计划生成失败，请检查上方错误日志并手动补偿", failedCount);
            }
            
        } catch (Exception e) {
            logger.error("生成下一天用药计划定时任务执行失败", e);
        } finally {
            releaseLock("generate-next-day-plan", lockToken);
        }
    }

    /**
     * 每天早晨6:00执行：为所有有慢病史的用户预生成今日科普
     * 让用户在打开App时就能看到已生成的内容，无需等待AI响应
     *
     * <p>⚠️ {@code zone} 显式写北京：不写则按 JVM 默认时区（容器是 UTC）⇒ 实际会在北京 14:00 跑，
     * 「早晨 6:00 预生成」名不副实，老人早上打开 App 反而看不到今日内容。
     */
    @Scheduled(cron = "0 0 6 * * ?", zone = "Asia/Shanghai")
    public void generateDailyLessons() {
        String lockToken = acquireLock("generate-daily-lessons");
        if (lockToken == null) return;
        logger.info("=== 开始执行今日一课预生成定时任务 ===");
        try {
            dailyLessonService.generateDailyLessons();
            logger.info("=== 今日一课预生成定时任务完成 ===");
        } catch (Exception e) {
            logger.error("今日一课预生成定时任务执行失败", e);
        } finally {
            releaseLock("generate-daily-lessons", lockToken);
        }
    }

    /**
     * 每分钟执行：渐进式提醒扫描
     * 阶段推进：none → pre_remind(T-10分钟) → due_now(T) → remind_again(T+10分钟) → notify_family(T+15分钟)
     * 阈值唯一真源见 {@code com.example.backend.common.util.DoseTimeline}
     */
    @Scheduled(cron = "0 * * * * ?")
    public void progressiveReminderCheck() {
        String lockToken = acquireLock("progressive-reminders");
        if (lockToken == null) return;
        try {
            progressiveReminderService.processProgressiveReminders();
        } catch (Exception e) {
            logger.error("渐进式提醒定时任务执行失败", e);
        } finally {
            releaseLock("progressive-reminders", lockToken);
        }
    }

    /**
     * 每分钟执行：老人定时提醒推送（「1 小时后提醒我吃降压药」这类绝对时间点）
     * <p>
     * 与上面的渐进式提醒是两回事，所以用两把不同的锁：
     * <ul>
     *   <li>渐进式提醒：读 medication_plan，按时段（上午/中午/晚上/睡前）触发，服务用药计划</li>
     *   <li>本任务：读 elder_reminder，按任意绝对时刻触发，服务「提醒我喝水/去复诊」等通用需求</li>
     * </ul>
     * 两者独立失败、互不影响。
     */
    @Scheduled(cron = "0 * * * * ?")
    public void elderReminderCheck() {
        String lockToken = acquireLock("elder-reminders");
        if (lockToken == null) return;
        try {
            int pushed = elderReminderService.processDueReminders(LocalDateTime.now(BUSINESS_ZONE));
            if (pushed > 0) {
                logger.info("=== 定时提醒推送完成 === 共 {} 条", pushed);
            }
        } catch (Exception e) {
            logger.error("定时提醒推送任务执行失败", e);
        } finally {
            releaseLock("elder-reminders", lockToken);
        }
    }

    /**
     * 每天凌晨3:00执行：把超过 24 小时仍未处理的提醒标记为过期
     * 只改状态不清表——老人回头还能看到「那天这条提醒我没处理」
     *
     * <p>⚠️ {@code zone} 显式写北京：不写则按 JVM 默认时区（容器是 UTC）⇒ 实际在北京 11:00 跑。
     * 这条是收拾旧账的（只认"超过 24 小时"），跑在哪一小时不算错，但写成北京才与文档一致。
     */
    @Scheduled(cron = "0 0 3 * * ?", zone = "Asia/Shanghai")
    public void expireOutdatedReminders() {
        String lockToken = acquireLock("expire-reminders");
        if (lockToken == null) return;
        try {
            elderReminderService.expireOutdated(LocalDateTime.now(BUSINESS_ZONE));
        } catch (Exception e) {
            logger.error("定时提醒过期清理任务执行失败", e);
        } finally {
            releaseLock("expire-reminders", lockToken);
        }
    }

    /**
     * 服务启动时补跑一次过期清理（2026-09-25 加）。
     * <p>
     * <b>为什么光有 03:00 那次不够</b>：这个清理每天只在凌晨 3 点跑一次，而开发机、演示机常关机或休眠——
     * 那一刻容器不在，任务就整个漏掉，库里会一直躺着一批「提醒时刻早于 24 小时、状态还挂着待处理」的行。
     * 实测（2026-09-25）：{@code elder_reminder} 的 id=176/177 就是这样残留成 {@code pending} 的
     * （前一夜 01:39 容器停机，03:00 那次没跑到）。
     * <p>
     * <b>补跑是安全的</b>：判据与 03:00 那次是同一份（{@code expireOutdated}），只清算
     * 「一次性 + 待处理 + 提醒时刻早于 24 小时前」，幂等；反复跑也不会误伤还没到点或重复型的提醒
     * （重复型某一天漏了由 {@code settleRepeating} 按疗程末收尾，不能在这里清）。
     * <p>
     * 用 {@code ApplicationReadyEvent} 而不是 {@code @PostConstruct}：前者在应用完全就绪后触发，
     * 数据库连接池、Mapper、分布式锁都已可用；后者在 Bean 初始化期间，依赖可能还没装配好。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void expireOutdatedRemindersOnStartup() {
        // 与 03:00 那次共用同一把锁：多实例滚动重启时只让一个跑
        String lockToken = acquireLock("expire-reminders");
        if (lockToken == null) return;
        try {
            int affected = elderReminderService.expireOutdated(LocalDateTime.now(BUSINESS_ZONE));
            if (affected > 0) {
                logger.info("启动补跑：定时提醒过期清理完成 - 共 {} 条", affected);
            }
        } catch (Exception e) {
            // 补跑失败不许拖住启动：03:00 那次照旧在，下次开机会再补一次
            logger.error("启动补跑定时提醒过期清理失败", e);
        } finally {
            releaseLock("expire-reminders", lockToken);
        }
    }

    private String acquireLock(String name) {
        try {
            return distributedTaskLock.tryAcquire(name, Duration.ofMinutes(5));
        } catch (RuntimeException exception) {
            logger.warn("Unable to acquire scheduled task lock: {}", exception.getClass().getSimpleName());
            return null;
        }
    }

    private void releaseLock(String name, String token) {
        try {
            distributedTaskLock.release(name, token);
        } catch (RuntimeException exception) {
            logger.warn("Unable to release scheduled task lock: {}", exception.getClass().getSimpleName());
        }
    }
}
