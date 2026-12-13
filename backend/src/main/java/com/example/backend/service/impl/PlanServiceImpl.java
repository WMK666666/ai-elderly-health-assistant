package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.example.backend.model.entity.*;
import com.example.backend.mapper.*;
import com.example.backend.model.dto.*;
import com.example.backend.model.enums.ReminderStage;
import com.example.backend.service.PlanService;
import com.example.backend.service.ReminderLineService;
import com.example.backend.service.ai.DrugBoxSlotParser;
import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import com.example.backend.common.util.DosageAmountParser;
import com.example.backend.common.util.DoseSettlement;
import com.example.backend.common.util.DoseTimeline;
import com.example.backend.common.util.DrugDisplayName;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

@Service
@RequiredArgsConstructor
public class PlanServiceImpl extends ServiceImpl<MedicationPlanMapper, MedicationPlan> implements PlanService {

    private static final Logger logger = LoggerFactory.getLogger(PlanServiceImpl.class);

    private final MedicationPlanMapper medicationPlanMapper;
    private final MedicationLogMapper medicationLogMapper;
    private final ReminderLogMapper reminderLogMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final UserMedicineBoxMapper userMedicineBoxMapper;
    private final UserMapper userMapper;
    /**
     * 用药提醒那条线（少爷 2026-09-25 方案 §六 A：一周用药记录要出两行）。
     * <p>只在本类读，一个字都不写 —— 留痕那一行由 {@code ElderReminderServiceImpl} 落。
     */
    private final ReminderLineService reminderLineService;

    private Long getCurrentUserId() {
        Object principal = SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        if (principal instanceof Long) {
            return (Long) principal;
        }
        throw new BusinessException(ResponseCode.UNAUTHORIZED, "用户未登录");
    }

    private String getTimeSlotLabel(String timeSlot) {
        // 直接匹配字符串，兼容 afternoon 和 night 旧数据
        return switch (timeSlot) {
            case "morning" -> "早上";
            case "noon" -> "中午";
            case "afternoon" -> "下午";
            case "evening" -> "晚上";
            case "before_bed" -> "睡前";
            case "night" -> "睡前";
            default -> "其他";
        };
    }

    private MedicationPlan validatePlanOwnership(Long planId, Long userId) {
        // @TableLogic自动过滤deleted=1的数据，无需手动添加
        MedicationPlan plan = getOne(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getId, planId)
                .eq(MedicationPlan::getUserId, userId));
        if (plan == null) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "用药计划不存在");
        }
        return plan;
    }

    private void checkDuplicateOperation(Long planId) {
        // @TableLogic自动过滤deleted=1的数据
        Long count = medicationLogMapper.selectCount(new LambdaQueryWrapper<MedicationLog>()
                .eq(MedicationLog::getPlanId, planId));
        if (count > 0) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "今日该时段已记录过");
        }
    }

    private void markReminderAsRead(Long userId, Long planId) {
        // @TableLogic自动过滤deleted=1的数据
        reminderLogMapper.update(null, new LambdaUpdateWrapper<ReminderLog>()
                .eq(ReminderLog::getUserId, userId)
                .eq(ReminderLog::getPlanId, planId)
                .eq(ReminderLog::getRemindType, ReminderLog.RemindType.MISSED_ALERT.getCode())
                .eq(ReminderLog::getStatus, ReminderLog.Status.SENT.getCode())
                .set(ReminderLog::getStatus, ReminderLog.Status.READ.getCode())
                .set(ReminderLog::getUpdatedAt, LocalDateTime.now()));
    }

    @Override
    public TodayPlanResponseDTO getTodayPlan() {
        Long userId = getCurrentUserId();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // Mapper中的SQL已经包含deleted=0条件，保持不变
        List<MedicationPlan> plans = medicationPlanMapper.selectUserDailyPlans(userId, today);
        if (plans.isEmpty()) {
            TodayPlanResponseDTO response = new TodayPlanResponseDTO();
            response.setDate(today);
            response.setItems(List.of());
            return response;
        }

        List<MedicationLog> logs = medicationLogMapper.selectUserDailyLogs(userId, today);
        Map<Long, String> planStatusMap = logs.stream()
                .collect(Collectors.toMap(MedicationLog::getPlanId, MedicationLog::getStatus));

        List<Long> drugIds = plans.stream().map(MedicationPlan::getDrugId).collect(Collectors.toList());
        Map<Long, DrugBase> drugMap = drugBaseMapper.selectBatchIds(drugIds).stream()
                .collect(Collectors.toMap(DrugBase::getId, drug -> drug));

        // 药箱那一行也要查：名字以"这一盒"为准（用药箱列名 → 药品库俗名 → 通用名 → 商品名，
        // 见 DrugDisplayName）。没有它的话，"药品库里查不到的药"在日历上就只剩「未知药品」。
        Map<Long, UserMedicineBox> boxMap = boxItemMapOf(plans);

        List<TodayPlanItemDTO> items = plans.stream().map(plan -> {
            TodayPlanItemDTO item = new TodayPlanItemDTO();
            item.setPlanId(plan.getId());

            DrugBase drug = drugMap.get(plan.getDrugId());
            UserMedicineBox planBox = boxMap.get(plan.getBoxItemId());
            item.setDrugName(DrugDisplayName.ofBox(
                    planBox == null ? null : planBox.getDrugName(),
                    drug == null ? null : drug.getCommonName(),
                    drug == null ? null : drug.getGenericName(),
                    drug == null ? null : drug.getTradeName()));

            item.setDosageAtTime(plan.getDosageAtTime());
            item.setTimeSlot(plan.getTimeSlot());
            item.setTimeSlotLabel(getTimeSlotLabel(plan.getTimeSlot()));
            item.setRemindBefore(plan.getRemindBefore());
            item.setReminderStage(plan.getReminderStage());
            String storedStatus = planStatusMap.getOrDefault(plan.getId(),
                    plan.getStatus() != null ? plan.getStatus() : MedicationPlan.Status.PENDING.getCode());
            item.setStatus(resolveDisplayStatus(plan, storedStatus, today, LocalTime.now(BUSINESS_ZONE)));
            return item;
        }).collect(Collectors.toList());

        TodayPlanResponseDTO response = new TodayPlanResponseDTO();
        response.setDate(today);
        response.setItems(items);
        return response;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConfirmMedicationResponseDTO confirmMedication(Long planId) {
        Long userId = getCurrentUserId();
        MedicationPlan plan = validatePlanOwnership(planId, userId);
        checkDuplicateOperation(planId);

        MedicationLog log = new MedicationLog();
        log.setPlanId(planId);
        log.setUserId(userId);
        log.setStatus(MedicationLog.Status.TAKEN.getCode());
        log.setConfirmedAt(LocalDateTime.now());
        // created_at和updated_at由MyMetaObjectHandler自动填充，无需手动设置
        medicationLogMapper.insert(log);

        plan.setStatus(MedicationPlan.Status.COMPLETED.getCode());
        // updated_at由MyMetaObjectHandler自动填充
        updateById(plan);

        // 扣减库存（如果有 boxItemId）
        if (plan.getBoxItemId() != null) {
            updateInventory(plan.getBoxItemId(), plan.getDosageAtTime(), false);
        }

        markReminderAsRead(userId, planId);

        ConfirmMedicationResponseDTO response = new ConfirmMedicationResponseDTO();
        response.setLogId(log.getId());
        return response;
    }

    // ⚠️ 「跳过服药」skipMedication 已于 2026-09-25 整个删除（少爷拍板，方案 §五）。
    // 它写的是 log=SKIPPED + plan=CANCELLED —— 注意 plan 那一半还被另一条正经链路用着
    // （改吃法时把今天剩余待服写成 CANCELLED，见 removeRowsNotDue 那一带），
    // 删掉的是「老人一句话就能把自己这顿记成漏服、而且不通知家属」的那条路。

    @Override
    public List<ReminderResponseDTO> getPendingReminders() {
        Long userId = getCurrentUserId();
        List<ReminderLog> reminders = reminderLogMapper.selectUnreadReminders(userId);

        return reminders.stream().map(reminder -> {
            ReminderResponseDTO dto = new ReminderResponseDTO();
            dto.setReminderId(reminder.getId());
            dto.setType(reminder.getRemindType());
            dto.setContent(reminder.getContent());
            dto.setCreatedAt(reminder.getCreatedAt());
            return dto;
        }).collect(Collectors.toList());
    }

    @Override
    public TodayPlanResponseDTO generateDailyPlanFromMedicineBox(Long userId) {
        // userId 为数据库主键 id（由 SecurityContext 提供）
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 1. 查询数据库中已有的今日用药计划
        List<MedicationPlan> existingPlans = medicationPlanMapper.selectUserDailyPlans(userId, today);
        if (existingPlans.isEmpty()) {
            List<MedicationPlan> historicalPlans = medicationPlanMapper.selectList(new LambdaQueryWrapper<MedicationPlan>()
                    .eq(MedicationPlan::getUserId, userId)
                    .lt(MedicationPlan::getPlanDate, today)
                    .ge(MedicationPlan::getPlanDate, today.minusDays(30))
                    .orderByDesc(MedicationPlan::getPlanDate)
                    .orderByAsc(MedicationPlan::getId));
            Map<Long, Set<String>> slotsByDrug = historicalPlans.stream()
                    .collect(Collectors.groupingBy(MedicationPlan::getDrugId, LinkedHashMap::new,
                            Collectors.mapping(MedicationPlan::getTimeSlot, Collectors.toCollection(LinkedHashSet::new))));
            for (UserMedicineBox boxItem : findServingBoxItems(userId, today)) {
                Set<String> slots = slotsByDrug.get(boxItem.getDrugId());
                if (slots == null) continue;
                // 间隔服药：今天不是该吃的格子 → 不补今天。
                // 「按 30 天内历史时段补今天」是三个写入点里的第二个
                // （另两个：0 点复制昨天、改吃法重排明天），判据共用 DrugBoxSlotParser.dueOn。
                if (!DrugBoxSlotParser.dueOn(boxItem.getFrequency(), boxItem.getStartDate(), today)) {
                    continue;
                }
                for (String timeSlot : slots) {
                    MedicationPlan plan = new MedicationPlan();
                    plan.setUserId(userId);
                    plan.setDrugId(boxItem.getDrugId());
                    plan.setBoxItemId(boxItem.getId());
                    plan.setPlanDate(today);
                    plan.setTimeSlot(timeSlot);
                    plan.setDosageAtTime(boxItem.getDosage());
                    plan.setStatus(MedicationPlan.Status.PENDING.getCode());
                    plan.setRemindBefore(15);
                    medicationPlanMapper.insert(plan);
                }
            }
            existingPlans = medicationPlanMapper.selectUserDailyPlans(userId, today);
        }
        
        // 按药品ID分组已有的计划（用于判断哪些药品已有用户选择的时间段）
        Map<Long, List<MedicationPlan>> existingPlansByDrug = existingPlans.stream()
                .collect(Collectors.groupingBy(MedicationPlan::getDrugId));
        
        Map<String, MedicationPlan> existingPlanMap = new HashMap<>();
        for (MedicationPlan plan : existingPlans) {
            String key = plan.getDrugId() + "_" + plan.getTimeSlot();
            existingPlanMap.put(key, plan);
        }

        // 2. 查询家庭药箱中当前用户需要服用的药品（状态为active，且在服用日期范围内）
        List<UserMedicineBox> medicineBoxItems = findServingBoxItems(userId, today);

        if (medicineBoxItems.isEmpty()) {
            TodayPlanResponseDTO emptyResponse = new TodayPlanResponseDTO();
            emptyResponse.setDate(today);
            emptyResponse.setItems(List.of());
            return emptyResponse;
        }

        // 3. 获取所有药品ID，查询药品基础信息
        List<Long> drugIds = medicineBoxItems.stream()
                .map(UserMedicineBox::getDrugId)
                .collect(Collectors.toList());
        Map<Long, DrugBase> drugMap = drugBaseMapper.selectBatchIds(drugIds).stream()
                .collect(Collectors.toMap(DrugBase::getId, drug -> drug));

        // 4. 获取今日服药记录
        List<MedicationLog> logs = medicationLogMapper.selectUserDailyLogs(userId, today);
        Map<Long, String> planStatusMap = logs.stream()
                .collect(Collectors.toMap(MedicationLog::getPlanId, MedicationLog::getStatus));

        // 5. 根据药箱中的药品生成用药计划 - 只包含用户已选择过时间段的药品
        List<TodayPlanItemDTO> items = new ArrayList<>();

        for (UserMedicineBox boxItem : medicineBoxItems) {
            DrugBase drug = drugMap.get(boxItem.getDrugId());
            if (drug == null) continue;

            // 关键修改1：只有用户已经选择过时间段的药品才生成计划
            if (!existingPlansByDrug.containsKey(boxItem.getDrugId())) {
                continue; // 跳过未选择时间段的药品
            }

            // 关键修改2：检查药品是否过期，过期药品不生成用药计划
            // 判据与全项目其余几处统一为「expiryDate < 今天才算过期」，也就是**到期当天还能吃**：
            // 药盒上印的「有效期至 9 月 19 日」，9 月 19 日这一天它是好的。
            // 这里原先写的是 !isAfter(today)（到期当天就不给排），比别处早了一天 ——
            // 于是同一天里药箱不标红、过期弹窗也不报，日历却已经悄悄停了这顿药，
            // 老人看到的是「今天没提醒我吃这个」而没有任何解释。现在四处一个口径：
            // 前端 expiringDrugsResult、getTodayExpiredMedicines、本处、ScheduledTask 的日历复制。
            LocalDate expiryDate = boxItem.getExpiryDate();
            if (expiryDate != null && expiryDate.isBefore(today)) {
                logger.info("药品已过期，跳过生成用药计划 - 药品ID: {}, 药品名称: {}, 有效期: {}",
                        boxItem.getDrugId(), drug.getCommonName(), expiryDate);
                continue; // 跳过已过期药品
            }

            // 药名走唯一口径。这一条路上手里就有"这一盒"（boxItem），所以最优先用它的名字。
            String drugName = DrugDisplayName.ofBox(boxItem.getDrugName(),
                    drug.getCommonName(), drug.getGenericName(), drug.getTradeName());
            String dosage = boxItem.getDosage();

            // 使用用户已选择的时间段
            List<String> timeSlots = existingPlansByDrug.get(boxItem.getDrugId()).stream()
                    .map(MedicationPlan::getTimeSlot)
                    .distinct()
                    .collect(Collectors.toList());

            for (String timeSlot : timeSlots) {
                String key = boxItem.getDrugId() + "_" + timeSlot;

                TodayPlanItemDTO item = new TodayPlanItemDTO();

                // 如果已有计划，使用已有的planId和状态
                if (existingPlanMap.containsKey(key)) {
                    MedicationPlan existingPlan = existingPlanMap.get(key);
                    item.setPlanId(existingPlan.getId());
                    String storedStatus = planStatusMap.getOrDefault(existingPlan.getId(),
                            existingPlan.getStatus() != null ? existingPlan.getStatus() : MedicationPlan.Status.PENDING.getCode());
                    item.setStatus(resolveDisplayStatus(existingPlan, storedStatus, today, LocalTime.now(BUSINESS_ZONE)));
                } else {
                    item.setPlanId(null); // 新生成的计划，暂无ID
                    item.setStatus(MedicationPlan.Status.PENDING.getCode());
                }

                item.setDrugId(boxItem.getDrugId());
                item.setDrugName(drugName);
                item.setDosageAtTime(dosage);
                item.setTimeSlot(timeSlot);
                item.setTimeSlotLabel(getTimeSlotLabel(timeSlot));
                item.setRemindBefore(15); // 默认提前15分钟提醒
                item.setReminderStage(existingPlanMap.containsKey(key) ?
                        (existingPlanMap.get(key).getReminderStage() != null ? existingPlanMap.get(key).getReminderStage() : ReminderStage.NONE.getCode()) : ReminderStage.NONE.getCode());

                // 设置药箱条目ID和剩余数量（用于更新库存）
                item.setBoxItemId(boxItem.getId());
                item.setRemainingQuantity(boxItem.getRemainingQuantity() != null ? boxItem.getRemainingQuantity() : boxItem.getTotalQuantity());

                // 界面上跟在主名后面的「另一个名字」（前端渲染成「三九感冒灵（999感冒灵）」）。
                // 从前这里取的是通用名、而主名取的是俗名，两套优先级各自为政；
                // 现在两者都出自同一口径，括号里的名字保证<b>不等于主名</b>
                // （原先详情页出现过「三九感冒灵（…，三九感冒灵）」这种把主名抄一遍的写法）。
                item.setBoxDrugName(DrugDisplayName.aliasOf(drugName,
                        drug.getCommonName(), drug.getGenericName(), drug.getTradeName()));

                items.add(item);
            }
        }

        // 按时间段排序：早上 -> 中午 -> 晚上 -> 睡前
        items.sort((a, b) -> {
            int orderA = getTimeSlotOrder(a.getTimeSlot());
            int orderB = getTimeSlotOrder(b.getTimeSlot());
            return Integer.compare(orderA, orderB);
        });

        TodayPlanResponseDTO response = new TodayPlanResponseDTO();
        response.setDate(today);
        response.setItems(items);
        return response;
    }

    /**
     * 将频率字符串解析为服药时间段列表
     */
    /**
     * 按计划行上挂的药箱条目 id 批量取药箱那一行。
     * <p>
     * 为什么非得要它：药名的唯一口径（{@link DrugDisplayName}）第一优先是
     * <b>「这一盒」自己的名字</b>（{@code user_medicine_box.drug_name}）——
     * 那正是"药品库里查不到这药"时唯一记得名字的地方。
     * 只按 {@code drug_id} 去药品库取名的话，这类药在日历上就只剩「未知药品」。
     * 批量而不是逐行 {@code selectById}：日历一天几十行，逐行查就是几十次往返。
     */
    private Map<Long, UserMedicineBox> boxItemMapOf(List<MedicationPlan> plans) {
        List<Long> boxItemIds = plans.stream()
                .map(MedicationPlan::getBoxItemId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (boxItemIds.isEmpty()) {
            // 用 emptyMap 而不是 Map.of：Map.of 连 get(null) 都会抛 NPE，
            // 而这里紧接着就会用 boxMap.get(plan.getBoxItemId())，那个 id 允许是空
            return java.util.Collections.emptyMap();
        }
        return userMedicineBoxMapper.selectBatchIds(boxItemIds).stream()
                .collect(Collectors.toMap(UserMedicineBox::getId, box -> box));
    }

    private List<String> parseFrequencyToTimeSlots(String frequency) {
        List<String> timeSlots = new ArrayList<>();
        if (frequency == null || frequency.isEmpty()) {
            timeSlots.add("morning"); // 默认早上一次
            return timeSlots;
        }

        String freq = frequency.toLowerCase();

        if (freq.contains("四次") || freq.contains("4次")) {
            timeSlots.addAll(Arrays.asList("morning", "noon", "evening", "before_bed"));
        } else if (freq.contains("三次") || freq.contains("3次")) {
            timeSlots.addAll(Arrays.asList("morning", "noon", "evening"));
        } else if (freq.contains("两次") || freq.contains("2次") || freq.contains("一日二")) {
            timeSlots.addAll(Arrays.asList("morning", "evening"));
        } else if (freq.contains("一次") || freq.contains("1次") || freq.contains("每日") || freq.contains("qd")) {
            // 判断具体时间
            if (freq.contains("睡前") || freq.contains("晚上") || freq.contains("qn")) {
                timeSlots.add("before_bed");
            } else if (freq.contains("中午") || freq.contains("下午")) {
                timeSlots.add("noon");
            } else if (freq.contains("晚上")) {
                timeSlots.add("evening");
            } else {
                timeSlots.add("morning"); // 默认早上
            }
        } else {
            // 无法识别的频率，默认早上一次
            timeSlots.add("morning");
        }

        return timeSlots;
    }

    /**
     * 获取时间段的排序权重（兼容 afternoon 和 night 旧数据）
     */
    private int getTimeSlotOrder(String timeSlot) {
        return switch (timeSlot) {
            case "morning" -> 1;
            case "noon" -> 2;
            case "afternoon" -> 3;
            case "evening" -> 4;
            case "before_bed" -> 5;
            case "night" -> 6;
            default -> 7;
        };
    }

    /** 一次最多铺多少天的日历行。老人把手滑成三年时，不让他一笔写出上千行 */
    static final int MAX_FILL_DAYS = 366;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots) {
        addBoxItemToMedicationPlan(userId, boxItemId, timeSlots, LocalDate.now(BUSINESS_ZONE));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                           LocalDate date) {
        // 这一版是「排到指定那一天」（老人明说"帮我安排明天的药"）：
        // 开始日＝那一天，结束日跟着药箱里已经写着的疗程走，没写就只排那一天。
        LocalDate targetDate = date == null ? LocalDate.now(BUSINESS_ZONE) : date;
        UserMedicineBox boxItem = requireOwnedBox(userId, boxItemId);
        addBoxItemToMedicationPlan(userId, boxItemId, timeSlots, targetDate, boxItem.getEndDate());
    }

    @Override
    public void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                           LocalDate startDate, LocalDate endDate) {
        // 「怎么吃」留空 = 保持药箱里原值不动（老调用点：AI 照药盒排、前端只选时段）
        addBoxItemToMedicationPlan(userId, boxItemId, timeSlots, startDate, endDate, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                           LocalDate startDate, LocalDate endDate,
                                           String frequency, String dosage) {
        // 这一版说不出"他这回说的是一直吃"（传 null 的意思是"保持原值"），
        // 所以清空止日要显式走 8 参那一版（见 PlanService 的说明）
        addBoxItemToMedicationPlan(userId, boxItemId, timeSlots, startDate, endDate,
                frequency, dosage, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                           LocalDate startDate, LocalDate endDate,
                                           String frequency, String dosage, boolean clearEndDate) {
        addBoxItemToMedicationPlan(userId, boxItemId, timeSlots, startDate, endDate,
                frequency, dosage, clearEndDate, LocalDateTime.now(BUSINESS_ZONE));
    }

    /**
     * 同上，但「现在几点」由调用方给。
     * <p>
     * <b>为什么要能传进来</b>：这一版里有两个判据依赖"现在几点" —— 今天已经过了催办点的时段
     * <b>不铺</b>（免得它一出生就被判漏服、还通知家属），而且<b>不清</b>
     * （今早那顿他确实该吃，留着走完漏服判定）。自己取系统钟的话，单测就只能测出
     * "当前这个钟点恰好成立"的那种结果，换个钟点跑就红，等于没测 ——
     * 同 {@code AiToolService#recordableDoseRows} 显式传 now 的理由。
     * <p>
     * 包级可见：只给测试用（spring 事务由上面那个 public 入口开，内部调用不必再标）。
     */
    void addBoxItemToMedicationPlan(Long userId, Long boxItemId, List<String> timeSlots,
                                    LocalDate startDate, LocalDate endDate,
                                    String frequency, String dosage, boolean clearEndDate,
                                    LocalDateTime now) {
        if (timeSlots == null || timeSlots.isEmpty()) {
            // 没选时段 = 没说要按固定时段吃。不是错误，但也不该凭空替他排一顿
            return;
        }
        UserMedicineBox boxItem = requireOwnedBox(userId, boxItemId);

        LocalDate today = now.toLocalDate();
        LocalDate from = startDate == null ? today : startDate;
        // 结束日为空 = 老人没说吃到哪天 → 只排开始那一天，之后由 0 点复制接着滚。
        // 刻意<b>不</b>替他编一个疗程长度：编出来的那个数字会被 0 点复制当成真的，
        // 到点把药停了，而他从来没说过要停
        LocalDate to = endDate == null ? from : endDate;
        if (to.isBefore(from)) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "结束服药日期不能早于开始服药日期");
        }

        // 1. 先把「从哪天吃到哪天」「怎么吃」写回药箱。
        //    顺序要紧：间隔服药的格子原点就是 start_date、一天几顿看 frequency，
        //    先写回、再铺行，铺出来的格子才是按新吃法铺的
        //    （反过来会用旧起点把日子铺错一天，或照旧吃法铺成一天一顿）。
        //    这几列是"每天该不该排他"的唯一真源：0 点复制、按历史补今天、数格子、
        //    缺药预警、家属周报，以及「同名多盒哪盒在吃」全读它，
        //    所以它必须与日历同时更新。
        boxItem.setStartDate(from);
        if (endDate != null) {
            boxItem.setEndDate(endDate);
        }
        // 空 = 老人这次没说（比如只改了日期）→ 保留药箱里的原值，别把上次的吃法抹掉。
        // 只在"说了"的时候覆盖 —— 覆盖正是少爷要的语义：他改了就按他改的算。
        if (frequency != null && !frequency.isBlank()) {
            boxItem.setFrequency(frequency.trim());
        }
        if (dosage != null && !dosage.isBlank()) {
            boxItem.setDosage(dosage.trim());
        }
        // 「哪几顿」也一起记住（V20）。**只在这一版写**：7 参那版是"老人刚回答了怎么吃"的入口
        // （前端弹窗勾选、语音追问答完），他选的这顿数才算数。
        // 4/5 参那两版传进来的 slots 是**系统按频率推的**（照药盒排、加药箱），
        // 那种不算"老人定过的哪几顿"——写进去等于把推断值伪装成他的选择，以后又按它读回来。
        boxItem.setTimeSlots(String.join(",", timeSlots));
        userMedicineBoxMapper.updateById(boxItem);

        // 1b. 「以后一直吃」→ 把旧止日**清掉**（#49，少爷 2026-09-24 拍板甲）。
        //     不清的后果是静默的：药箱里留着上回那个止日，0 点复制抄到那天就不再往下抄，
        //     提醒自己停了，而他一个字都没被告知，更不会想到是几个月前那句话把它掐掉的。
        //     这一句本来只用来传"他没说吃到哪天"（= 保持原值），所以走不到这条路上，
        //     只有老人明说「一直吃」时才由上面那一版显式传 clearEndDate 进来。
        //     ⚠️ 不能用 updateById 清：它只更新非 null 字段，setEndDate(null) 被当成"不改"
        //     （同一个坑见 MedicineBoxServiceImpl 清空剩余量那处），必须显式 set null。
        if (clearEndDate && endDate == null) {
            userMedicineBoxMapper.update(null,
                    new LambdaUpdateWrapper<UserMedicineBox>()
                            .eq(UserMedicineBox::getId, boxItemId)
                            .set(UserMedicineBox::getEndDate, null));
            boxItem.setEndDate(null);
            logger.info("老人说的是一直吃，已清掉药箱里的旧止日 - userId: {}, boxItemId: {}",
                    userId, boxItemId);
        }

        // 2. 把「明天及以后」**不再需要**的行清掉，今天的一律不动。
        //
        //    为什么不"整段删掉再重铺"（第一版就是这么写的，被接口实测打回）：
        //    这里的删除是**软删**（MedicationPlan 走 `@TableLogic`），而一周视图
        //    **连软删的行一起查**（它要支持"撤销"，见 MedicationPlanMapper.xml 的
        //    selectUserWeeklyPlans）。删了再建，老人会在周视图里看到今天这顿并排出现两遍：
        //    一遍正常、一遍标着"已删除"。而且每点一次「加入用药日历」就把整个疗程
        //    标一遍 deleted —— 表里堆出一层看不见的旧行，效果却与"什么都不做"一样。
        //
        //    所以只精准删三处真正不再需要的（都限定 PENDING：已服/已跳过/已错过
        //    是已经发生的事，删了就等于篡改记录）：
        //      · 开始日之前的（他把开始日期往后推了）；
        //      · 结束日之后的（他把"吃到哪天"改短了）；
        //      · 他这次没勾的时段（那几顿以后不吃了）。
        LocalDate tomorrow = today.plusDays(1);
        // ⚠️ 判重与清理的"范围"从「这一盒」抬到「这一味药」（少爷 2026-09-26 拍板）：
        //   同一个 drug_id 的多盒药，在**药箱**里是几盒库存（各自有效期不同，要分开算），
        //   在**用药日历**上只有一份日程 —— 同一时间段同一味药不该出现第二行。
        //   认得出药品库的药（drug_id 非空）按 drug_id 跨盒收敛；
        //   药品库里查不到的药没有可共享的标识（plan 表只有 drug_id、没有药名列），
        //   只能退回按盒 —— 与改动前一致。
        LocalTime nowTime = now.toLocalTime();
        LambdaQueryWrapper<MedicationPlan> stale = sameDrugQuery(userId, boxItem)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                // 下限从「明天」放开到「今天」（2026-09-26 少爷拍板，修「开始」的第二个口子）：
                //   老人上午 10 点改口「改成明天开始吃」，原来那个「明天及以后」的范围
                //   **管不到今天那一行** —— 它照旧到点提醒、照旧被判漏服并通知家属。
                //   放开到今天就把它纳入射程；只清 PENDING，已服/漏服/补服仍是既成事实，不碰。
                .ge(MedicationPlan::getPlanDate, today)
                .and(w -> w.lt(MedicationPlan::getPlanDate, from)
                        .or().gt(MedicationPlan::getPlanDate, to)
                        .or().notIn(MedicationPlan::getTimeSlot, timeSlots));
        // 但今天**已经过了催办点**的时段不清（2026-09-26 少爷拍板）：
        //   今早那顿他确实该吃，不能因为他 10 点改了口就当没发生 —— 留着让它走完漏服判定、
        //   照常通知家属（守住「漏告知远比多告知严重」这条底线）。
        //   还没到点的（比如今晚那顿）才清：他都说改成明天开始了，今晚不该再催。
        List<String> passedSlots = passedSlotsToday(nowTime);
        if (!passedSlots.isEmpty()) {
            // 等价于 NOT (plan_date = 今天 AND time_slot IN 已过点的时段)
            stale.and(w -> w.ne(MedicationPlan::getPlanDate, today)
                    .or().notIn(MedicationPlan::getTimeSlot, passedSlots));
        }
        int removed = medicationPlanMapper.delete(stale);

        // 2b. 还有第四种「不再需要」：**按新的吃法，这一天本来就不该吃**（#47）。
        //     上面三条只认「区间外 / 这次没勾的时段」，认不出相位变了的那些行——
        //     踩过的例子：频率「每日两次」改成「两天吃一次」，明天那行还在日历里躺着，
        //     老人明天被白催一次；而且缺药预警的每日消耗是从日历倒推的，多出来的行会把消耗算大一倍。
        //     只对「间隔服药」（两天/三天吃一次）才有这回事，天天吃的药相位恒为"该吃"。
        removed += removeRowsNotDue(userId, boxItem, tomorrow, to);

        // 2c. 覆盖 = 把「这一味药已经排在日历上的那几顿」的**吃法**改成这次填的。
        //     少爷 2026-09-26 定的语义：后填的一盒不算"新建一份日程"，而是"改这一份日程"——
        //     老人已经有 A 盒的日历，现在把 B 盒填进来，是**覆盖**，不是再排一遍。
        //     ⚠️ 只改**用量**，**不改行上挂的那一盒**（乙方案）：挂的仍是"先开封、还没吃完"的那盒。
        //        理由是他真实行为就是先把开封那盒吃完 —— 不然那半盒放到过期就浪费了；
        //        等它吃光，下面的 deductInventory 会把「明天及以后」的行自动改挂到下一盒。
        //     ⚠️ 范围严格限定「明天及以后 + 未服」：已服/漏服/补服是既成事实，
        //        今天正在看的那几顿也不动（上午那顿可能已经吃过），与上面那条底线同源。
        int retuned = retuneUpcomingRows(userId, boxItem, tomorrow, to, timeSlots);

        // 3. 区间内逐日铺行（开始日已经过去的那几天不补，那些日子已经过去了）。
        //    已经存在的（哪一天, 哪个时段）跳过 —— 所以同样的入参再点一次，
        //    既不会多一行，也不会多一条软删记录。
        int created = fillPlanRows(userId, boxItem, from.isBefore(today) ? today : from, to, timeSlots, now);
        logger.info("加入用药日历 - userId: {}, boxItemId: {}, drugId: {}, 区间: {} ~ {}, 时段: {}, "
                        + "清掉 {} 行不再需要的旧计划，改了 {} 行的用量，铺出 {} 行",
                userId, boxItemId, boxItem.getDrugId(), from, to, timeSlots, removed, retuned, created);
    }

    /**
     * 把 {@code [from, to]} 里「按当前吃法不该吃」的行清掉，返回清掉的行数（#47）。
     *
     * <p><b>为什么不能靠 SQL 条件办</b>：判据是「以 start_date 为原点数格子，天数差能不被间隔整除」，
     * 这不是一列能比大小的值，只能逐行算。所以这里先捞出来再判——捞的是
     * <b>「明天及以后 + 还没服 + 落在区间内」</b>这么一小撮，不是整表。
     *
     * <p><b>判据只有一份</b>：{@link DrugBoxSlotParser#dueOn}，与铺行、0 点复制、
     * 改吃法重排共用。在这里再写一份取模，改天换了规则就是两处各说一套。
     *
     * <p><b>今天一行都不动</b>：调用点传进来的 from 已经是「明天」，
     * 与上面那条底线同源——今天的计划老人正在看，上午那顿可能已经吃过。
     */
    private int removeRowsNotDue(Long userId, UserMedicineBox boxItem,
                                 LocalDate from, LocalDate to) {
        // 天天吃的药（间隔 1）每格都该吃，没有"相位"这回事 —— 省一次查询
        if (DrugBoxSlotParser.intervalDaysOf(boxItem.getFrequency()) <= 1
                || from == null || to == null || to.isBefore(from)) {
            return 0;
        }
        // 按「这一味药」捞，不是按「这一盒」—— 换一盒重设吃法时，旧盒铺下的那几行同样要按新相位清掉
        List<MedicationPlan> stillPending = medicationPlanMapper.selectList(
                sameDrugQuery(userId, boxItem)
                        .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                        .ge(MedicationPlan::getPlanDate, from)
                        .le(MedicationPlan::getPlanDate, to));

        int removed = 0;
        for (MedicationPlan plan : stillPending) {
            if (DrugBoxSlotParser.dueOn(boxItem.getFrequency(), boxItem.getStartDate(),
                    plan.getPlanDate())) {
                continue;
            }
            medicationPlanMapper.deleteById(plan.getId());
            removed++;
            logger.info("改吃法后这一天不是该吃的日子，清掉这行 - planId: {}, date: {}, frequency: {}, 起点: {}",
                    plan.getId(), plan.getPlanDate(), boxItem.getFrequency(), boxItem.getStartDate());
        }
        return removed;
    }

    /**
     * 把 {@code [from, to]} 里该吃的日子铺成日历行，返回新建行数。
     * <p>
     * <b>为什么不是"只排一天、以后靠 0 点复制"</b>（2026-09-23 改）：
     * 0 点复制只捞得到<b>前一天</b>的行当模板。于是两种情形永远开不了头 ——
     * <ul>
     *   <li>老人说「从下个月一号开始吃」：那天之前一条行都没有，那天到了也没人复制它；</li>
     *   <li>间隔服药（两天吃一次）：不该吃的那天没有行，第二天就接不上，
     *       整个节奏<b>静默停摆</b>（老人不会知道，只会觉得"提醒怎么不响了"）。</li>
     * </ul>
     * 铺出来就没有这个「链头」问题；0 点复制仍在，负责区间之外的日子。
     * <p>
     * 已经存在行的（哪一天, 哪个时段）不重铺：老人今天已经服过的那几顿、以及
     * <b>这一味药已经占住的格子</b>，都要靠这一条保持原样。
     * ⚠️ 判重范围是「这一味药」（{@link #sameDrugQuery}）**而不是「这一盒」**：
     * 同名多盒在日历上共用一份日程，把 B 盒填进来时必须看得见 A 盒已经占住的那几格 ——
     * 否则一天里会冒出两行一模一样的药，也就是 2026-09-26 修掉的那个重复。
     */
    private int fillPlanRows(Long userId, UserMedicineBox boxItem, LocalDate from, LocalDate to,
                             List<String> timeSlots, LocalDateTime now) {
        if (from == null || to == null || from.isAfter(to)) {
            return 0;
        }
        // 有效期与结束日取小：不给过期药排日程是全项目统一口径，
        // 否则铺出来的行在药过期后仍躺在日历里，老人会看到一行他永远不该吃的药
        if (boxItem.getExpiryDate() != null && to.isAfter(boxItem.getExpiryDate())) {
            to = boxItem.getExpiryDate();
        }
        if (to.isAfter(from.plusDays(MAX_FILL_DAYS))) {
            to = from.plusDays(MAX_FILL_DAYS);
        }
        if (from.isAfter(to)) {
            logger.info("区间与有效期没有交集，不铺日历行 - boxItemId: {}, 有效期: {}",
                    boxItem.getId(), boxItem.getExpiryDate());
            return 0;
        }

        // 已有的行一次捞全（含已服 / 已跳过 / 已错过）：判重不能一天一次查，那是 N 次查询。
        // ⚠️ 按「这一味药」捞，**不按「这一盒」**：同名多盒在日历上共用一份日程，
        //    若只按本盒捞，把 B 盒填进来时看不见 A 盒已经占住的格子，
        //    一天里就会冒出第二行一模一样的药（2026-09-26 少爷拍板修的就是这个）。
        Set<String> occupied = new HashSet<>();
        for (MedicationPlan existing : medicationPlanMapper.selectList(
                sameDrugQuery(userId, boxItem)
                        .ge(MedicationPlan::getPlanDate, from)
                        .le(MedicationPlan::getPlanDate, to))) {
            occupied.add(existing.getPlanDate() + "|" + existing.getTimeSlot());
        }

        int created = 0;
        // 今天这个钟点（判「已过催办点」用）：与漏服扫描共用 DoseTimeline 那一份钟点。
        // 由调用方传进来，好让单测换一个钟点跑（见上面那个包级入口的说明）
        LocalDate nowDate = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            // 间隔服药：不是该吃的格子 → 整天不排。
            // 判据真源是 DrugBoxSlotParser.dueOn —— 与 0 点复制、按历史补今天、
            // 改吃法重排共用同一个纯函数，不在这里再写一份
            if (!DrugBoxSlotParser.dueOn(boxItem.getFrequency(), boxItem.getStartDate(), date)) {
                logger.info("{} 不是该吃这盒的日子（间隔服药），不铺该日 - boxItemId: {}, frequency: {}",
                        date, boxItem.getId(), boxItem.getFrequency());
                continue;
            }
            for (String timeSlot : timeSlots) {
                // 今天已经过了催办点的时段不铺（2026-09-26 少爷拍板，修「开始」的第一个口子）：
                //   老人上午 10 点加「早上吃」的药，若把今天早上那行铺出来，它**一出生就过了
                //   催办点**（早上 = 08:15），下一次漏服扫描立刻判「他今天早上没吃药」并通知家属
                //   —— 而他 10 点才把药加进来，早上那顿根本不存在。
                //   还没到点的时段照铺（他 10 点加「晚上吃」，今晚照常提醒）。
                //   已经占住的那几格不受影响：下面 occupied 判重会跳过它们，原来怎样还是怎样。
                if (date.equals(nowDate) && passedOverdue(timeSlot, nowTime)) {
                    logger.info("加入用药日历：{} 的 {} 已经过了催办点，不铺这一顿"
                                    + "（免得它一出生就被判漏服、还通知家属）- boxItemId: {}",
                            date, timeSlot, boxItem.getId());
                    continue;
                }
                if (!occupied.add(date + "|" + timeSlot)) {
                    continue; // 同一天同一时段已经有行了
                }
                MedicationPlan plan = new MedicationPlan();
                plan.setUserId(userId);
                plan.setDrugId(boxItem.getDrugId());
                // 挂到「这一味药当前在服的那一盒」（先开封的先吃），**不是**"这次被填进来的这一盒"。
                // 扣库存是按行上挂的这盒走的，挂对了才和 findServingBoxItems 的口径一致；
                // 等它吃光，deductInventory 会把「明天及以后」的行自动改挂到下一盒。
                plan.setBoxItemId(servingBoxIdFor(userId, boxItem));
                plan.setPlanDate(date);
                plan.setTimeSlot(timeSlot);
                plan.setDosageAtTime(boxItem.getDosage()); // 使用药箱中的用量
                plan.setStatus(MedicationPlan.Status.PENDING.getCode());
                plan.setRemindBefore(15); // 默认提前15分钟提醒
                medicationPlanMapper.insert(plan);
                created++;
            }
        }
        return created;
    }

    /** 四个时段（与药箱 {@code time_slots}、日历 {@code time_slot} 同一套取值） */
    private static final List<String> ALL_TIME_SLOTS = List.of(
            DrugBoxSlotParser.MORNING, DrugBoxSlotParser.NOON,
            DrugBoxSlotParser.EVENING, DrugBoxSlotParser.BEFORE_BED);

    /**
     * 今天这个钟点，哪几顿已经过了催办点（T+15）。
     * <p>
     * <b>判据只有一份</b>：{@link DoseTimeline#overdueAt}，与漏服扫描
     * （{@code MissedDoseMonitorServiceImpl}）用的是同一个函数 —— 在这里另写一套钟点，
     * 改了时段定义就会两处对不上，而这两处对不上的表现正是「药刚加进来就被判漏服」。
     */
    private static List<String> passedSlotsToday(LocalTime now) {
        List<String> passed = new ArrayList<>();
        if (now == null) {
            return passed;
        }
        for (String slot : ALL_TIME_SLOTS) {
            if (!now.isBefore(DoseTimeline.overdueAt(slot))) {
                passed.add(slot);
            }
        }
        return passed;
    }

    /** 这一顿（今天）是不是已经过了催办点 */
    private static boolean passedOverdue(String timeSlot, LocalTime now) {
        return now != null && !now.isBefore(DoseTimeline.overdueAt(timeSlot));
    }

    /** 取药箱条目并校验归属（"药箱条目不存在"和"不是你的药"要说成两件事） */
    private UserMedicineBox requireOwnedBox(Long userId, Long boxItemId) {
        UserMedicineBox boxItem = userMedicineBoxMapper.selectById(boxItemId);
        if (boxItem == null) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "药箱条目不存在");
        }
        if (!boxItem.getUserId().equals(userId)) {
            throw new BusinessException(ResponseCode.UNAUTHORIZED, "无权操作该药品");
        }
        return boxItem;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reschedulePlanForDate(Long userId, Long boxItemId, LocalDate date, List<String> timeSlots) {
        if (boxItemId == null || date == null) {
            return;
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 只动「还没到的那一天」。今天是底线：今天的计划行老人已经在看了，
        // 上午那顿可能已经吃过，删了重排就等于把「已服用」的痕迹抹掉。
        if (!date.isAfter(today)) {
            logger.warn("拒绝重排非未来的计划（只能改明天及以后）- userId: {}, boxItemId: {}, date: {}", 
                    userId, boxItemId, date);
            return;
        }

        UserMedicineBox boxItem = requireOwnedBox(userId, boxItemId);

        // 删「这一天及以后、还没服」的全部行。
        // 2026-09-23 从"只删这一天"扩成"删到疗程结束"——因为加入用药日历改成
        // **把整段区间一次铺出来**了。只重排明天的话，后天往后的行还是<b>旧吃法</b>铺的，
        // 老人看到的是「改了白改：一天三次到后天又自己长回来了」。
        // 已服 / 已跳过 / 已错过的不动：那是已经发生的事，删了就等于篡改记录。
        int removed = medicationPlanMapper.delete(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getBoxItemId, boxItemId)
                .ge(MedicationPlan::getPlanDate, date)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode()));

        // 铺到写着的疗程最后一天为止；疗程为空 = 没说吃到哪天 → 只排这一天，
        // 之后由 0 点复制接着滚（与「药箱里两列为空 = 还没安排」同一口径）
        LocalDate to = date;
        if (boxItem.getEndDate() != null) {
            if (boxItem.getEndDate().isBefore(date)) {
                // 疗程已经过完了：改了吃法也没有"以后"要排。
                // 清掉旧行就够了 —— 这里不能把 to 拉回 date，那等于凭空延长疗程
                logger.info("重排用药计划 - 疗程已过（endDate: {}），清除 {} 行后不再新建 - boxItemId: {}",
                        boxItem.getEndDate(), removed, boxItemId);
                return;
            }
            to = boxItem.getEndDate();
        }

        // 铺行前先拦一次「明天不是该吃的格子」：清完不建是有意义的结果，不是失败。
        // 「改了频率、明天恰好轮到不吃」正是这种情形：留着旧行会让老人在不该吃的
        // 那天被催一次，而且缺药预警的每日消耗是从日历反推的，多出来的行会把消耗算大一倍。
        // 真正的逐日判定在 fillPlanRows 里（同一个 dueOn），这里拦一次只是让日志更清楚。
        if (!DrugBoxSlotParser.dueOn(boxItem.getFrequency(), boxItem.getStartDate(), date)) {
            logger.info("该盒为间隔服药，{} 不是该吃的日子，重排后不排该日 - boxItemId: {}, frequency: {}, startDate: {}",
                    date, boxItemId, boxItem.getFrequency(), boxItem.getStartDate());
            return;
        }

        if (timeSlots == null || timeSlots.isEmpty()) {
            // 清完不建 = 「这药以后不用按固定时段吃了」，是有意义的结果，不是失败
            return;
        }

        // 改吃法重排：这里的 date 通常是「明天」（改吃法只重排明天及以后），
        // 落到今天才会碰到「今天已过催办点的时段不铺」那条；现取一次钟传进去
        int created = fillPlanRows(userId, boxItem, date, to, timeSlots, LocalDateTime.now(BUSINESS_ZONE));
        logger.info("重排用药计划 - 已清除 {} 行，重建 {} 行 - boxItemId: {}, 区间: {} ~ {}, slots: {}",
                removed, created, boxItemId, date, to, timeSlots);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int cancelTodayPendingPlans(Long userId, Long boxItemId, Long drugId) {
        if (userId == null || (boxItemId == null && drugId == null)) {
            return 0;
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        LambdaUpdateWrapper<MedicationPlan> update = new LambdaUpdateWrapper<>();
        update.eq(MedicationPlan::getUserId, userId)
                // 只动今天：昨天以前的那些是已经发生的记录，改了就篡改了历史
                .eq(MedicationPlan::getPlanDate, today)
                // 只动还没服的：已经把药吃下去的那几顿，取消不掉也说不通
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                .set(MedicationPlan::getStatus, MedicationPlan.Status.CANCELLED.getCode());
        // 两个定位条件是「或」：这个药今天挂在哪一盒上，都该一起取消。
        // 但身份拿不到时（drugId 为空）只按盒子找——按 drugId 外扩会连别的药一起取消
        update.and(w -> {
            if (boxItemId != null) {
                w.eq(MedicationPlan::getBoxItemId, boxItemId);
                if (drugId != null) {
                    w.or().eq(MedicationPlan::getDrugId, drugId);
                }
            } else {
                w.eq(MedicationPlan::getDrugId, drugId);
            }
        });

        int rows = medicationPlanMapper.update(null, update);
        logger.info("该药已无存货，取消今天剩余待服计划 - userId: {}, boxItemId: {}, drugId: {}, 取消 {} 条",
                userId, boxItemId, drugId, rows);
        return rows;
    }

    @Override
    public void clearAllPlans(Long userId) {
        int deletedCount;
        
        if (userId == null) {
            // 清空所有用户的用药计划
            deletedCount = medicationPlanMapper.delete(null);
            logger.info("已清空所有用药计划，共删除 {} 条记录", deletedCount);
        } else {
            // userId 为数据库主键 id（由 SecurityContext 提供）
            // 删除该用户的所有用药计划
            LambdaQueryWrapper<MedicationPlan> queryWrapper = new LambdaQueryWrapper<>();
            queryWrapper.eq(MedicationPlan::getUserId, userId);
            
            deletedCount = medicationPlanMapper.delete(queryWrapper);
            logger.info("已清空用户 {} 的所有用药计划，共删除 {} 条记录", userId, deletedCount);
        }
    }

    @Override
    public WeeklyMedicationResponseDTO getWeeklyMedicationRecords(Long userId) {
        // userId 为数据库主键 id（由 SecurityContext 提供），为空时从安全上下文获取
        Long actualUserId = (userId != null) ? userId : getCurrentUserId();

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate startDate = today.minusDays(6);

        List<MedicationPlan> weeklyPlans = medicationPlanMapper.selectUserWeeklyPlans(actualUserId, startDate, today);

        List<Long> drugIds = weeklyPlans.stream().map(MedicationPlan::getDrugId).collect(Collectors.toList());
        Map<Long, DrugBase> drugMap = new HashMap<>();
        if (!drugIds.isEmpty()) {
            drugBaseMapper.selectBatchIds(drugIds).forEach(drug -> drugMap.put(drug.getId(), drug));
        }

        List<Long> boxItemIds = weeklyPlans.stream()
                .map(MedicationPlan::getBoxItemId)
                .filter(id -> id != null)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, UserMedicineBox> boxItemMap = new HashMap<>();
        if (!boxItemIds.isEmpty()) {
            userMedicineBoxMapper.selectBatchIds(boxItemIds).forEach(box -> boxItemMap.put(box.getId(), box));
        }

        Map<LocalDate, List<MedicationRecordItemDTO>> dailyMap = new LinkedHashMap<>();
        for (LocalDate date = startDate; !date.isAfter(today); date = date.plusDays(1)) {
            dailyMap.put(date, new ArrayList<>());
        }

        for (MedicationPlan plan : weeklyPlans) {
            MedicationRecordItemDTO item = new MedicationRecordItemDTO();
            item.setPlanId(plan.getId());
            item.setDrugId(plan.getDrugId());
            DrugBase drug = drugMap.get(plan.getDrugId());
            UserMedicineBox recordBox = boxItemMap.get(plan.getBoxItemId());
            // 与「今日用药」用同一口径、同一个来源，免得同一盒药在两个页面上念两个名字
            String recordDrugName = DrugDisplayName.ofBox(
                    recordBox == null ? null : recordBox.getDrugName(),
                    drug == null ? null : drug.getCommonName(),
                    drug == null ? null : drug.getGenericName(),
                    drug == null ? null : drug.getTradeName());
            item.setDrugName(recordDrugName);
            item.setDosageAtTime(plan.getDosageAtTime());
            item.setTimeSlot(plan.getTimeSlot());
            item.setTimeSlotLabel(getTimeSlotLabel(plan.getTimeSlot()));
            item.setStatus(resolveDisplayStatus(plan, plan.getStatus(), today, LocalTime.now(BUSINESS_ZONE)));
            item.setDeleted(plan.getDeleted() != null && plan.getDeleted() == 1);

            if (recordBox != null) {
                item.setBoxDrugName(DrugDisplayName.aliasOf(recordDrugName,
                        drug == null ? null : drug.getCommonName(),
                        drug == null ? null : drug.getGenericName(),
                        drug == null ? null : drug.getTradeName()));
            }

            dailyMap.get(plan.getPlanDate()).add(item);
        }

        List<DailyMedicationDTO> dailyRecords = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        for (Map.Entry<LocalDate, List<MedicationRecordItemDTO>> entry : dailyMap.entrySet()) {
            DailyMedicationDTO daily = new DailyMedicationDTO();
            daily.setDate(entry.getKey());
            daily.setItems(entry.getValue());
            // 格子里那个「已服 x / 共 y」由后端算 —— 前端数数组长度是缺陷 1 的根（方案 §六 C）
            daily.setStats(dayCompletion(weeklyPlans, entry.getKey(), now));
            dailyRecords.add(daily);
        }

        WeeklyMedicationResponseDTO response = new WeeklyMedicationResponseDTO();
        response.setStartDate(startDate);
        response.setEndDate(today);
        response.setDailyRecords(dailyRecords);

        // ── 两线分开（少爷 2026-09-25 方案 §六 A / §六 C）────────────────────────────
        // 提醒那条线从前**压根没进过这个响应**，于是老人端一周记录里看不到它；
        // 而医生开的「一包混搭药」进不了药箱、只能走提醒线，那部分就成了记录里的一个洞。
        // 两组完成率一并由后端算好下发 —— 界面上的数字不该再由前端数数组长度数出来
        // （软删的顿被算进分母，就是那么来的）。
        response.setDailyReminders(reminderLineService.byDay(actualUserId, startDate, today));
        response.setReminderStats(reminderLineService.summarize(actualUserId, startDate, today));
        response.setCalendarStats(calendarCompletion(weeklyPlans, now));
        return response;
    }

    /**
     * 日历线的完成情况（分母 / 分子）—— <b>判据与周报同一把尺子</b>
     * （{@link DoseSettlement} 一处），所以"老人看到的一周记录"与"家属看到的周报"
     * 对同一周会给出同一个率。
     *
     * <p>⚠️ 入参这份 {@code weeklyPlans} 是<b>连软删一起查</b>的（{@code selectUserWeeklyPlans}，
     * 那个"显示"口径刻意留着软删行支持撤销）—— 而<b>算率必须排除软删</b>，
     * 所以这里第一件事就是把 {@code deleted = 1} 的挑出去。
     * 两个口径的分工是固定的：<b>显示看 {@code selectUserWeeklyPlans}，算率看这份统计</b>。
     */
    private CompletionStatsDTO calendarCompletion(List<MedicationPlan> plans, LocalDateTime now) {
        return completionOf(plans.stream().filter(p -> !isDeleted(p)).collect(Collectors.toList()), now);
    }

    /** 某一天日历线的完成情况 —— 7 格里的数，与周总览同一口径（否则总览就不可信了） */
    private CompletionStatsDTO dayCompletion(List<MedicationPlan> plans, LocalDate date, LocalDateTime now) {
        return completionOf(plans.stream()
                .filter(p -> date.equals(p.getPlanDate()) && !isDeleted(p))
                .collect(Collectors.toList()), now);
    }

    private boolean isDeleted(MedicationPlan plan) {
        return plan.getDeleted() != null && plan.getDeleted() == 1;
    }

    private CompletionStatsDTO completionOf(List<MedicationPlan> plans, LocalDateTime now) {
        int done = 0;
        int missed = 0;
        int lateTaken = 0;
        int inProgress = 0;

        for (MedicationPlan plan : plans) {
            switch (DoseSettlement.of(plan.getPlanDate(), plan.getTimeSlot(), plan.getStatus(), now)) {
                case TAKEN -> done++;
                case LATE_TAKEN -> lateTaken++;
                case MISSED -> missed++;
                case NOT_YET -> inProgress++;
                // VOID（系统作废）两桶都不进：它不是老人漏的，也不该拿它扣分
                case VOID -> { }
            }
        }

        int total = done + lateTaken + missed;
        return CompletionStatsDTO.builder()
                .totalCount(total)
                .doneCount(done)
                .missedCount(missed)
                .lateTakenCount(lateTaken)
                .inProgressCount(inProgress)
                .completionRate(total > 0 ? Math.round((double) done / total * 10000.0) / 100.0 : 0.0)
                .build();
    }

    private List<UserMedicineBox> findActiveMedicineBoxItems(Long userId, LocalDate today) {
        LambdaQueryWrapper<UserMedicineBox> query = new LambdaQueryWrapper<>();
        query.eq(UserMedicineBox::getUserId, userId)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode())
                .le(UserMedicineBox::getStartDate, today)
                .and(w -> w.isNull(UserMedicineBox::getEndDate).or().ge(UserMedicineBox::getEndDate, today));
        // 吃完的药不能再排日程。原先这里只认 status，于是出现了
        //「药箱列表里看不见了、明天日历里照样提醒他吃」的自相矛盾（2026-09-19）
        UserMedicineBox.onlyUnfinished(query);
        // 过期的同理，而且这一处比「别给过期药排日程」更要紧：
        // 过期药现在仍留在药箱里（已取消凌晨自动停用），若不过滤掉，
        // 同名两盒里那盒早就过期的可能因为「先开封」而被 findServingBoxItems 选成上岗的那一盒；
        // 它随后被生成日程时那道过期检查挡下，结果是好端端的新盒也没排上 ——
        // 老人今天这一顿药就从日历上凭空消失了。过期药不能占上岗的位子。
        query.and(w -> w.isNull(UserMedicineBox::getExpiryDate)
                .or().ge(UserMedicineBox::getExpiryDate, today));
        return userMedicineBoxMapper.selectList(query);
    }

    /**
     * 「同一味药」的查询范围：认得出药品库的药（drug_id 非空）按 <b>drug_id 跨盒</b>收敛，
     * 药品库里查不到的药只能退回按 <b>box_item_id</b>（plan 表只有 drug_id、没有药名列，
     * 没有可共享的标识）。
     *
     * <p><b>为什么要有这个共用入口</b>（少爷 2026-09-26 拍板）：药箱里同名多盒是几份库存，
     * 但用药日历上只有一份日程 —— 判重、清旧行、改吃法三处必须用同一把尺子。
     * 三处各写一个 {@code eq} 的话，改天换规则就是三处各说一套。
     */
    private LambdaQueryWrapper<MedicationPlan> sameDrugQuery(Long userId, UserMedicineBox boxItem) {
        LambdaQueryWrapper<MedicationPlan> query = new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId);
        if (boxItem.getDrugId() != null) {
            query.eq(MedicationPlan::getDrugId, boxItem.getDrugId());
        } else {
            query.eq(MedicationPlan::getBoxItemId, boxItem.getId());
        }
        return query;
    }

    /** 这一味药当前该吃哪一盒：开封最早的、还有货的、没过期的、在服的那一盒（见 findServingBoxItems）。 */
    private UserMedicineBox servingBoxOf(Long userId, Long drugId, LocalDate today) {
        if (drugId == null) {
            return null;
        }
        for (UserMedicineBox item : findServingBoxItems(userId, today)) {
            if (drugId.equals(item.getDrugId())) {
                return item;
            }
        }
        return null;
    }

    /**
     * 新铺的行该挂哪一盒。正常情况下就是"当前在服的那一盒"；
     * 万一它已经不在服（刚被停用/刚过期，而这一盒还在），退回挂正在被加入的这一盒，
     * 至少不会挂到一个空指针上。
     */
    private Long servingBoxIdFor(Long userId, UserMedicineBox boxItem) {
        UserMedicineBox serving = servingBoxOf(userId, boxItem.getDrugId(),
                LocalDate.now(BUSINESS_ZONE));
        if (serving != null) {
            return serving.getId();
        }
        return boxItem.getId();
    }

    /**
     * {@inheritDoc}
     * <p>
     * 单独开这个口是给 0 点复制用的：日历上「同一味药只有一份日程」，但这份日程挂在哪一盒会变
     * ——先开封那盒吃光，明天的行就该改从下一盒扣。让 {@code ScheduledTask} 自己算这件事，
     * 等于把「先开先吃」写第二遍。
     */
    @Override
    public Long resolveServingBoxId(Long userId, Long drugId) {
        UserMedicineBox serving = servingBoxOf(userId, drugId, LocalDate.now(BUSINESS_ZONE));
        return serving == null ? null : serving.getId();
    }

    @Override
    public boolean hasUpcomingPendingPlan(Long userId, Long drugId, Long boxItemId) {
        if (userId == null || (drugId == null && boxItemId == null)) {
            return false;
        }
        LambdaQueryWrapper<MedicationPlan> query = new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                // 「今天及以后」：今天还没到点的那几顿也是"已有的安排"，老人此刻要改的正是它。
                // 只看明天的话，今天新加的疗程会被判成"没有安排"，同一味药第二次说就被再排一遍
                // （口径见 PlanService#hasUpcomingPendingPlan）
                .ge(MedicationPlan::getPlanDate, LocalDate.now(BUSINESS_ZONE));
        // 认得出药品库的药按 drug_id 跨盒收敛（同名多盒共用一份日程）；
        // 认不出的退回按盒 —— 与 sameDrugQuery 同一把尺子，别在这儿另写一套
        if (drugId != null) {
            query.eq(MedicationPlan::getDrugId, drugId);
        } else {
            query.eq(MedicationPlan::getBoxItemId, boxItemId);
        }
        return medicationPlanMapper.selectCount(query) > 0;
    }

    /**
     * 「覆盖」：把这一味药**已经排在日历上、还没到**的那几顿的用量，改成这次填进来的吃法。
     *
     * <p>少爷 2026-09-26 定的语义 —— 老人已经有 A 盒的日历，再把 B 盒填进来是<b>修改覆盖</b>，
     * 不是再排一份日程。所以这里只更新剂量，<b>不新建行、也不改行上挂的那一盒</b>：
     * 挂的仍是"先开封、还没吃完"的那一盒（乙方案，他真实行为就是先把开封那盒吃完）。
     *
     * <p>范围严格限定 {@code [from, to]} 内的 PENDING 行，而调用点传进来的 {@code from} 已经是
     * <b>明天</b>：已服 / 漏服 / 补服是既成事实，今天正在看的那几顿也不动（上午那顿可能已经吃过）。
     */
    private int retuneUpcomingRows(Long userId, UserMedicineBox boxItem, LocalDate from, LocalDate to,
                                   List<String> timeSlots) {
        String dosage = boxItem.getDosage();
        if (dosage == null || dosage.isBlank() || from == null || to == null || to.isBefore(from)) {
            return 0;   // 这次没说用量（比如只改了日期）→ 保持原值，别把上次的吃法抹掉
        }
        LambdaUpdateWrapper<MedicationPlan> update = new LambdaUpdateWrapper<>();
        update.eq(MedicationPlan::getUserId, userId)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                .ge(MedicationPlan::getPlanDate, from)
                .le(MedicationPlan::getPlanDate, to)
                .in(MedicationPlan::getTimeSlot, timeSlots)
                .set(MedicationPlan::getDosageAtTime, dosage.trim());
        // 与 sameDrugQuery 同一把尺子：认得出药品库的药按药收敛，查不到的药按盒
        if (boxItem.getDrugId() != null) {
            update.eq(MedicationPlan::getDrugId, boxItem.getDrugId());
        } else {
            update.eq(MedicationPlan::getBoxItemId, boxItem.getId());
        }
        return medicationPlanMapper.update(null, update);
    }

    /**
     * 扣完库存后，若这一盒**刚好吃光**，就把这一味药「明天及以后」还没服的行改挂到下一盒
     * （先开的先吃，吃完自动轮到下一盒 —— 少爷 2026-09-26 的乙方案）。
     *
     * <p>⚠️ <b>今天的行刻意不动</b>：撤销（"我吃错了"）要把用量还回**原来那一盒**，
     * 靠的就是行上挂的 box_item_id 没被改过。只动明天及以后，撤销就永远精确。
     */
    private void switchToNextBoxIfExhausted(Long boxItemId) {
        UserMedicineBox used = userMedicineBoxMapper.selectById(boxItemId);
        if (used == null || used.getDrugId() == null) {
            return;
        }
        if (used.getRemainingQuantity() == null || used.getRemainingQuantity().signum() > 0) {
            return;     // 还剩着，或者数量没记清（NULL）→ 不换盒
        }
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        UserMedicineBox next = servingBoxOf(used.getUserId(), used.getDrugId(), today);
        if (next == null || next.getId().equals(boxItemId)) {
            return;     // 没有下一盒可接
        }
        int moved = medicationPlanMapper.update(null, new LambdaUpdateWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, used.getUserId())
                .eq(MedicationPlan::getDrugId, used.getDrugId())
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.PENDING.getCode())
                .ge(MedicationPlan::getPlanDate, today.plusDays(1))
                .set(MedicationPlan::getBoxItemId, next.getId()));
        if (moved > 0) {
            logger.info("这一盒吃光了，明天的日程改从下一盒扣 - 用完的盒: {}, 接手: {}, drugId: {}, 改了 {} 行",
                    boxItemId, next.getId(), used.getDrugId(), moved);
        }
    }

    /**
     * 今天真正在<b>吃</b>的那几盒：同名多盒时只有「先开封的那一盒」进日历。
     * <p>
     * <b>为什么要这一层</b>：日历是按盒生成的，柜子里放了两盒同名降压药就会产生
     * 两条一模一样的「晚上·降压药」——老人在今天吃什么这件事上根本没有
     * 「第几盒」这个概念，多出来的那行纯属噪音，还会让同一顿被扣两次库存。
     * <p>
     * <b>没上岗的那些盒去哪了</b>：仍在药箱列表里（那是「我囤了多少」的地方），
     * 也不影响缺药预警的合计口径——那边看的是同名总存货。
     * 等上岗这盒吃完，下一次生成日程时最早的那盒备货自然顶上来，
     * 老人看到的那一行从头到尾<b>长得一模一样</b>，不需要他做任何事。
     * <p>
     * <b>没有药品库身份（{@code drug_id} 为空）的盒各自独立</b>：系统是靠同一种身份
     * 才敢说「这两盒是同一种药」，拿不到身份时把名字不同但都没身份的合并在一起，
     * 就等于替老人决定两样东西是一回事。
     */
    private List<UserMedicineBox> findServingBoxItems(Long userId, LocalDate today) {
        List<UserMedicineBox> all = findActiveMedicineBoxItems(userId, today);
        Map<Long, UserMedicineBox> servingByDrug = new LinkedHashMap<>();
        List<UserMedicineBox> withoutIdentity = new ArrayList<>();
        for (UserMedicineBox item : all) {
            if (item.getDrugId() == null) {
                withoutIdentity.add(item);
                continue;
            }
            servingByDrug.merge(item.getDrugId(), item,
                    (kept, incoming) -> UserMedicineBox.compareByOpenOrder(kept, incoming) <= 0
                            ? kept : incoming);
        }
        List<UserMedicineBox> serving = new ArrayList<>(servingByDrug.values());
        serving.addAll(withoutIdentity);
        return serving;
    }

    private String resolveDisplayStatus(MedicationPlan plan, String storedStatus,
                                        LocalDate today, LocalTime now) {
        if (!MedicationPlan.Status.PENDING.getCode().equals(storedStatus)) return storedStatus;
        if (plan.getPlanDate() == null || plan.getPlanDate().isAfter(today)) return storedStatus;
        if (plan.getPlanDate().isBefore(today)) return MedicationPlan.Status.MISSED.getCode();

        // 时段钟点与"过多久算漏服"都取自 {@link DoseTimeline}（唯一真源）。
        // 这里<b>只算显示</b>、不改库：库里的状态由每分钟的渐进式提醒任务按同一组阈值落。
        // 两边阈值一旦不一致，老人会看到日历写着"漏服"、弹窗却还在催他吃药（2026-09-23 前的 +10 就是这样）。
        LocalTime slotTime = DoseTimeline.slotTimeOrNull(plan.getTimeSlot());
        return slotTime != null && !now.isBefore(slotTime.plusMinutes(DoseTimeline.OVERDUE_AFTER_MINUTES))
                ? MedicationPlan.Status.MISSED.getCode() : storedStatus;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConfirmMedicationResponseDTO executeMedicationAction(Long planId, Long userId, String action) {
        logger.info("执行用药操作 - planId: {}, userId: {}, action: {}", planId, userId, action);

        // userId 为数据库主键 id（由 SecurityContext 提供）
        // action 接口允许操作软删除的计划（撤销历史记录等场景），不走逻辑删除过滤
        MedicationPlan plan = medicationPlanMapper.selectByIdIgnoreDeleted(planId, userId);
        if (plan == null) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "用药计划不存在");
        }

        // 只剩两个动作了：confirm（我吃了）/ undo（撤销）。
        // 原来那个 "skip"（跳过服药）已于 2026-09-25 删除 —— 漏服由系统按时间判定，
        // 不接受老人自己认领；传 "skip" 现在会走 default 被明确拒掉（不静默当成别的事）。
        switch (action.toLowerCase()) {
            case "confirm":
                return executeConfirmAction(planId, userId, plan);
            case "undo":
                executeUndoAction(planId, userId, plan);
            default:
                throw new BusinessException(ResponseCode.PARAM_ERROR, "不支持的操作类型: " + action);
        }
    }

    /**
     * 解析用量字符串为数字。
     * 如："一片" -&gt; 1, "半片" -&gt; 0.5, "2片" -&gt; 2, "两包" -&gt; 2
     * <p>
     * <b>解析逻辑已收进 {@link DosageAmountParser}</b>（与缺药预警共用一份）。
     * 原先本类与 {@code MedicineBoxServiceImpl} 各写了一份，两份都只认阿拉伯数字与「半」，
     * 于是老人说「一次两包冲剂」会被算成 1 包 —— 扣库存时少扣、算「还能吃几天」时高估天数。
     * <p>
     * <b>兜底刻意是「按 1 份扣」而不是「不扣」</b>：走到这里说明老人已经确认吃过药了，
     * 库存必须跟着动。解析不出时少扣一份，比让库存原地不动更接近事实。
     */
    private BigDecimal parseDosage(String dosage) {
        BigDecimal amount = DosageAmountParser.parse(dosage);
        if (amount == null) {
            logger.warn("用量无法解析，按 1 份扣减 - dosage: {}", dosage);
            return BigDecimal.ONE;
        }
        return amount;
    }

    /**
     * 执行确认服药操作（扣减库存）
     */
    private ConfirmMedicationResponseDTO executeConfirmAction(Long planId, Long userId, MedicationPlan plan) {
        // 检查是否已记录过（幂等性）
        Long logCount = medicationLogMapper.selectCount(new LambdaQueryWrapper<MedicationLog>()
                .eq(MedicationLog::getPlanId, planId)
                .eq(MedicationLog::getStatus, MedicationLog.Status.TAKEN.getCode()));
        if (logCount > 0) {
            logger.info("该用药计划已确认过 - planId: {}", planId);
            // 幂等返回：已确认过
            ConfirmMedicationResponseDTO response = new ConfirmMedicationResponseDTO();
            response.setLogId(null);
            return response;
        }

        // 闸门（2026-09-24 少爷要求"堵死所有入口"）：服药记录只允许写在 [T-10, T+15) 里。
        // <p>
        // 前端那两颗按钮（用药日历、到点窗）已经不给点了，但**接口本身也得判** —— 少这一道，
        // 老人从到点窗那一侧（或任何直接打这个接口的地方）照样能把过了这顿的药记成"已服"，
        // 而"服药时间是医嘱的一部分"就此被抹掉，家属看到的服药率也成了假的。
        // 放在幂等检查**之后**：重复点的那一下本来就该照旧返回成功，不该被闸门改成报错。
        LocalDateTime doseAt = DoseTimeline.doseAt(plan.getPlanDate(), plan.getTimeSlot());
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        if (!DoseTimeline.recordableDoseNow(doseAt, now)) {
            boolean tooLate = doseAt != null && DoseTimeline.pastRecordWindow(doseAt, now);
            logger.info("不在可记录窗口内，拒绝确认服药 - planId: {}, 这一顿: {}, 现在: {}",
                    planId, doseAt, now);
            throw new BusinessException(ResponseCode.PARAM_ERROR,
                    tooLate ? DoseTimeline.PAST_DOSE_WINDOW_REPLY : "还不到记的时候呢");
        }

        // 创建用药记录
        MedicationLog log = new MedicationLog();
        log.setPlanId(planId);
        log.setUserId(userId);
        log.setStatus(MedicationLog.Status.TAKEN.getCode());
        log.setConfirmedAt(LocalDateTime.now());
        medicationLogMapper.insert(log);

        // 更新计划状态
        plan.setStatus(MedicationPlan.Status.COMPLETED.getCode());
        updateById(plan);

        // 扣减库存（如果有 boxItemId）
        if (plan.getBoxItemId() != null) {
            updateInventory(plan.getBoxItemId(), plan.getDosageAtTime(), false);
        }

        markReminderAsRead(userId, planId);

        ConfirmMedicationResponseDTO response = new ConfirmMedicationResponseDTO();
        response.setLogId(log.getId());
        return response;
    }

    /**
     * 执行撤销服药操作（恢复库存）
     */
    private void executeUndoAction(Long planId, Long userId, MedicationPlan plan) {
        // 查找并删除用药记录
        LambdaQueryWrapper<MedicationLog> logQuery = new LambdaQueryWrapper<MedicationLog>()
                .eq(MedicationLog::getPlanId, planId)
                .eq(MedicationLog::getStatus, MedicationLog.Status.TAKEN.getCode());
        MedicationLog log = medicationLogMapper.selectOne(logQuery);

        if (log == null) {
            logger.info("未找到已确认的用药记录 - planId: {}", planId);
            return;
        }

        // 删除用药记录
        medicationLogMapper.deleteById(log.getId());

        // 恢复计划状态（不走 @TableLogic 过滤，软删除的计划也允许改）
        // 时间由 Java 按业务时区给：SQL 里写 NOW() 会取 MySQL 会话时区（UTC），与框架填充差 8 小时
        medicationPlanMapper.updateStatusIgnoreDeleted(planId, MedicationPlan.Status.PENDING.getCode(),
                LocalDateTime.now(BUSINESS_ZONE));

        // 恢复库存（如果有 boxItemId）
        if (plan.getBoxItemId() != null) {
            updateInventory(plan.getBoxItemId(), plan.getDosageAtTime(), true);
        }
    }

    /**
     * 更新库存（原子操作）
     * @param boxItemId 药箱条目ID
     * @param dosage 用量
     * @param isRestore true=恢复（增加），false=扣减（减少）
     */
    @Override
    public void deductInventory(Long boxItemId, String dosage) {
        updateInventory(boxItemId, dosage, false);
    }

    private void updateInventory(Long boxItemId, String dosage, boolean isRestore) {
        if (boxItemId == null) {
            return;
        }

        BigDecimal amount = parseDosage(dosage);
        int rows;
        if (isRestore) {
            rows = userMedicineBoxMapper.restoreInventory(boxItemId, amount);
        } else {
            rows = userMedicineBoxMapper.deductInventory(boxItemId, amount);
        }

        if (rows == 0) {
            logger.warn("库存更新失败（记录不存在或remaining_quantity为NULL） - boxItemId: {}", boxItemId);
            return;
        }

        logger.info("库存更新成功 - boxItemId: {}, {}, amount: {}",
                boxItemId, isRestore ? "恢复" : "扣减", amount);

        if (!isRestore) {
            // 这一盒刚好吃光 → 把这一味药「明天及以后」的行改挂到下一盒（先开先吃，乙方案）。
            // 撤销（恢复）不走这一步：撤销本来就该落回原来那一盒。
            switchToNextBoxIfExhausted(boxItemId);
        }
    }
}
