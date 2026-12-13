package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import com.example.backend.common.util.DrugDisplayName;
import com.example.backend.mapper.*;
import com.example.backend.model.dto.CompletionStatsDTO;
import com.example.backend.model.dto.DailyReminderDTO;
import com.example.backend.model.dto.ElderMedicationPlanDTO;
import com.example.backend.model.dto.ElderMedicationPlanItemDTO;
import com.example.backend.model.dto.ElderSummaryDTO;
import com.example.backend.model.dto.ExpiringDrugDTO;
import com.example.backend.model.dto.GuardianDashboardDTO;
import com.example.backend.model.dto.GuardianRelationRequest;
import com.example.backend.model.dto.GuardianSummaryDTO;
import com.example.backend.model.dto.ReminderRecordItemDTO;
import com.example.backend.model.entity.*;
import com.example.backend.model.enums.EventType;
import com.example.backend.model.enums.RelationStatus;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.GuardianService;
import com.example.backend.service.PlanService;
import com.example.backend.service.ReminderLineService;
import com.example.backend.service.SmsNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 监护人服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GuardianServiceImpl implements GuardianService {

    /**
     * 业务时区。<b>凡是要和库里存的日期比大小、或要算「今天」的地方，都得用它。</b>
     * <p>
     * 库里 {@code medication_plan.plan_date} 是按北京时间写的，而容器本身跑在 UTC：
     * 裸用无参的 {@code LocalDate.now()} 在这两地的日期不同的那 8 小时（北京 0:00~8:00）会拿到<b>昨天</b>，
     * 家属端看到的就是「今天的服药情况」全是空的、「还有几天到期」少一天 ——
     * 而这不是报错，是悄悄少一天，没人会想到去查时区。
     */

    /**
     * 「补服」能往回补几天（含当天）。
     *
     * <p>值 1 = <b>只允许当天 + 次日</b>：家属是<b>被通知了才去打电话</b>的，
     * 他动手的时间就在那一晚到第二天；三周前的一顿补上来没有意义，只会把周报搅浑。</p>
     *
     * <p>⚠️ 方案里这一项列为待少爷拍板（备选：最近 3 天 / 不限）。
     * 要放宽只改这个数，别去动下面的判断。</p>
     */
    private static final int LATE_TAKEN_WINDOW_DAYS = 1;

    private final GuardianElderRelationMapper guardianElderRelationMapper;
    private final UserMapper userMapper;
    private final MedicationPlanMapper medicationPlanMapper;
    private final EmergencyEventMapper emergencyEventMapper;
    private final UserMedicineBoxMapper userMedicineBoxMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final SmsNotificationService smsNotificationService;
    private final ElderNotificationService elderNotificationService;
    /** 扣库存走它 —— 与老人自己点「我吃了」是同一条路径（见 {@link PlanService#deductInventory}）。 */
    private final PlanService planService;
    private final MedicationLogMapper medicationLogMapper;
    /**
     * 「用药提醒」那条线的账（少爷 2026-09-25 方案 §六 B / §七 #12）。
     *
     * <p>家属端详情页原先只有用药日历一条线，医生开的「一包混搭药」在提醒线上、
     * 家属完全看不到。两线并排摆，不分轻重。
     */
    private final ReminderLineService reminderLineService;

    /**
     * 校验「老人登录密码」用的。绑定关系本来就是凭「知道老人账号」建立的，
     * 2026-10-26 安全审计实测发现：任何登录用户输一个 elderId 就能绑到别人家老人身上，
     * 绑上之后所有家属接口的归属校验全部放行 —— 等于把老人全部数据交出去。
     * 所以现在要求同时知道老人的登录密码。
     */
    private final PasswordEncoder passwordEncoder;

    /** 绑定密码错误计数（Redis）。Redis 不可用时退化为「不锁次数」，密码本身照样校验。 */
    private final StringRedisTemplate redisTemplate;

    /** 同一家属账号，10 分钟内最多错 5 次。 */
    private static final int BIND_PASSWORD_MAX_FAILS = 5;
    private static final Duration BIND_PASSWORD_FAIL_WINDOW = Duration.ofMinutes(10);
    private static final String BIND_PASSWORD_FAIL_KEY_PREFIX = "bind-pwd-fail:";

    @Override
    public GuardianDashboardDTO getDashboard(Long guardianId) {
        log.info("获取监护人仪表盘数据 - guardianId: {}", guardianId);

        List<ElderSummaryDTO> elderList = getElderList(guardianId);

        // 统计活跃告警数（所有关联老人的待处理事件总数）
        int activeAlertCount = 0;
        for (ElderSummaryDTO elder : elderList) {
            activeAlertCount += elder.getActiveAlertCount();
        }

        return GuardianDashboardDTO.builder()
                .elderCount(elderList.size())
                .activeAlertCount(activeAlertCount)
                .unreadNotificationCount(smsNotificationService.getUnreadCount(guardianId))
                .elders(elderList)
                .build();
    }

    @Override
    public List<ElderSummaryDTO> getElderList(Long guardianId) {
        log.info("获取关联老人列表 - guardianId: {}", guardianId);

        // 1. 查询关联关系
        LambdaQueryWrapper<GuardianElderRelation> relationQuery = new LambdaQueryWrapper<>();
        relationQuery.eq(GuardianElderRelation::getGuardianId, guardianId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(relationQuery);

        if (relations.isEmpty()) {
            log.info("未找到关联老人 - guardianId: {}", guardianId);
            return new ArrayList<>();
        }

        List<Long> elderIds = relations.stream()
                .map(GuardianElderRelation::getElderId)
                .collect(Collectors.toList());

        // 2. 批量查询老人基本信息
        List<SysUser> elders = userMapper.selectBatchIds(elderIds);
        Map<Long, SysUser> elderMap = elders.stream()
                .collect(Collectors.toMap(SysUser::getId, u -> u));

        // 3. 批量查询今日用药计划
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LambdaQueryWrapper<MedicationPlan> planQuery = new LambdaQueryWrapper<>();
        planQuery.in(MedicationPlan::getUserId, elderIds)
                .eq(MedicationPlan::getPlanDate, today);
        List<MedicationPlan> allPlans = medicationPlanMapper.selectList(planQuery);
        Map<Long, List<MedicationPlan>> plansByElder = allPlans.stream()
                .collect(Collectors.groupingBy(MedicationPlan::getUserId));

        // 4. 批量查询活跃告警数
        LambdaQueryWrapper<EmergencyEvent> eventQuery = new LambdaQueryWrapper<>();
        eventQuery.in(EmergencyEvent::getElderId, elderIds)
                .eq(EmergencyEvent::getIsResolved, 0);
        List<EmergencyEvent> activeEvents = emergencyEventMapper.selectList(eventQuery);
        Map<Long, Long> alertCountByElder = activeEvents.stream()
                .collect(Collectors.groupingBy(EmergencyEvent::getElderId, Collectors.counting()));

        // 5. 批量查询用药数量
        LambdaQueryWrapper<UserMedicineBox> boxQuery = new LambdaQueryWrapper<>();
        boxQuery.in(UserMedicineBox::getUserId, elderIds)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        // 吃完的不计数：这是「老人手上有多少种药」，吃完的已经不在他手上了
        UserMedicineBox.onlyUnfinished(boxQuery);
        List<UserMedicineBox> allBoxes = userMedicineBoxMapper.selectList(boxQuery);
        Map<Long, Long> medCountByElder = allBoxes.stream()
                .collect(Collectors.groupingBy(UserMedicineBox::getUserId, Collectors.counting()));

        // 6. 组装结果
        List<ElderSummaryDTO> elderList = new ArrayList<>();

        for (Long elderId : elderIds) {
            SysUser elder = elderMap.get(elderId);
            if (elder == null) {
                log.warn("未找到老人 - elderId: {}", elderId);
                continue;
            }

            // 计算今日用药统计
            List<MedicationPlan> plans = plansByElder.getOrDefault(elderId, new ArrayList<>());
            int pendingCount = 0, takenCount = 0, missedCount = 0, lateTakenCount = 0;
            for (MedicationPlan plan : plans) {
                String planStatus = plan.getStatus();
                if (MedicationPlan.Status.PENDING.getCode().equals(planStatus)) {
                    pendingCount++;
                } else if (MedicationPlan.Status.TAKEN.getCode().equals(planStatus)) {
                    takenCount++;
                } else if (MedicationPlan.Status.MISSED.getCode().equals(planStatus)) {
                    missedCount++;
                } else if (MedicationPlan.Status.LATE_TAKEN.getCode().equals(planStatus)) {
                    // 补服：老人晚吃了、家属也确认了 —— 既不进 takenCount（不能洗成按时），
                    // 也不算 missedCount（家属已经处理过，别再挂在他头上）。单独一桶。
                    lateTakenCount++;
                }
            }

            // 最后活跃时间（优先使用 lastActiveTime，兜底使用 updatedAt）
            LocalDateTime effectiveLastActiveTime = elder.getLastActiveTime() != null ? elder.getLastActiveTime() : elder.getUpdatedAt();

            elderList.add(ElderSummaryDTO.builder()
                    .elderId(elder.getId())
                    .realName(elder.getRealName())
                    .age(elder.getAge())
                    .gender(elder.getGender())
                    .medicationCount(medCountByElder.getOrDefault(elderId, 0L).intValue())
                    .todayPendingCount(pendingCount)
                    .todayTakenCount(takenCount)
                    .todayMissedCount(missedCount)
                .todayLateTakenCount(lateTakenCount)
                    .activeAlertCount(alertCountByElder.getOrDefault(elderId, 0L).intValue())
                    .lastActiveTime(effectiveLastActiveTime)
                    .build());
        }

        log.info("找到 {} 个关联老人 - guardianId: {}", elderList.size(), guardianId);
        return elderList;
    }

    @Override
    public List<GuardianSummaryDTO> getGuardianList(Long elderId) {
        log.info("老人查询已绑定家属列表 - elderId: {}", elderId);

        // 1. 查询所有 active 状态的家属绑定关系
        LambdaQueryWrapper<GuardianElderRelation> relationQuery = new LambdaQueryWrapper<>();
        relationQuery.eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(relationQuery);

        if (relations.isEmpty()) {
            log.info("老人未绑定任何家属 - elderId: {}", elderId);
            return new ArrayList<>();
        }

        List<Long> guardianIds = relations.stream()
                .map(GuardianElderRelation::getGuardianId)
                .collect(Collectors.toList());

        // 2. 批量查询家属用户信息
        List<SysUser> guardians = userMapper.selectBatchIds(guardianIds);
        Map<Long, SysUser> guardianMap = guardians.stream()
                .collect(Collectors.toMap(SysUser::getId, u -> u));

        // 3. 组装结果
        List<GuardianSummaryDTO> guardianList = new ArrayList<>();

        for (GuardianElderRelation relation : relations) {
            SysUser guardian = guardianMap.get(relation.getGuardianId());
            if (guardian == null) {
                log.warn("未找到家属 - guardianId: {}", relation.getGuardianId());
                continue;
            }

            // 最后活跃时间（优先使用 lastActiveTime，兜底使用 updatedAt）
            LocalDateTime effectiveLastActiveTime = guardian.getLastActiveTime() != null ? guardian.getLastActiveTime() : guardian.getUpdatedAt();

            guardianList.add(GuardianSummaryDTO.builder()
                    .guardianId(guardian.getId())
                    .realName(guardian.getRealName())
                    .phone(guardian.getPhone())
                    .age(guardian.getAge())
                    .gender(guardian.getGender())
                    .relationType(relation.getRelationType())
                    .lastActiveTime(effectiveLastActiveTime)
                    .build());
        }

        log.info("找到 {} 个绑定家属 - elderId: {}", guardianList.size(), elderId);
        return guardianList;
    }

    @Override
    public ElderSummaryDTO getElderDetail(Long guardianId, Long elderId) {
        log.info("获取老人详细信息 - guardianId: {}, elderId: {}", guardianId, elderId);
        return buildElderSummary(elderId);
    }

    @Override
    public boolean hasPermission(Long guardianId, Long elderId) {
        LambdaQueryWrapper<GuardianElderRelation> query = new LambdaQueryWrapper<>();
        query.eq(GuardianElderRelation::getGuardianId, guardianId)
                .eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        return guardianElderRelationMapper.selectCount(query) > 0;
    }

    @Override
    public GuardianElderRelation bindRelation(Long guardianId, GuardianRelationRequest request) {
        log.info("绑定监护关系 - guardianId: {}, elderId: {}, elderUsername: {}",
                guardianId, request.getElderId(), request.getElderUsername());

        // 先按 elderId 或 elderUsername 把老人查出来（查不到不算错，留给下面统一校验处理）。
        // ⚠️ 2026-10-26：这里原本查不到就抛「未找到该老人用户：xxx」，
        // 等于给攻击者一个「这个用户名存在吗」的探测器。现在查不到与密码错共用一句话。
        SysUser elderUser;
        if (request.getElderId() != null) {
            elderUser = userMapper.selectById(request.getElderId());
        } else if (request.getElderUsername() != null && !request.getElderUsername().isBlank()) {
            LambdaQueryWrapper<SysUser> userQuery = new LambdaQueryWrapper<>();
            userQuery.eq(SysUser::getUsername, request.getElderUsername())
                    .eq(SysUser::getRole, "elder");
            elderUser = userMapper.selectOne(userQuery);
        } else {
            elderUser = null;
        }

        // 唯一一道门：必须同时知道「老人账号」和「老人登录密码」，否则绑不上。
        // 判据只写在这一处，下面两条分支（新建 / 解绑后恢复）都走它 ——
        // 少走一条就等于「先绑、解绑、再绑」可以免密。
        verifyElderCredential(guardianId, elderUser, request.getElderPassword());
        Long elderId = elderUser.getId();

        // 检查是否已存在active关联
        LambdaQueryWrapper<GuardianElderRelation> existQuery = new LambdaQueryWrapper<>();
        existQuery.eq(GuardianElderRelation::getGuardianId, guardianId)
                .eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        if (guardianElderRelationMapper.selectCount(existQuery) > 0) {
            throw new BusinessException("监护关系已存在");
        }

        // 检查是否存在inactive关联（解绑过的），如果有则恢复
        LambdaQueryWrapper<GuardianElderRelation> inactiveQuery = new LambdaQueryWrapper<>();
        inactiveQuery.eq(GuardianElderRelation::getGuardianId, guardianId)
                .eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.INACTIVE.getCode());
        GuardianElderRelation inactiveRelation = guardianElderRelationMapper.selectOne(inactiveQuery);
        if (inactiveRelation != null) {
            inactiveRelation.setStatus(RelationStatus.ACTIVE.getCode());
            inactiveRelation.setRelationType(request.getRelationType());
            guardianElderRelationMapper.updateById(inactiveRelation);
            log.info("监护关系恢复成功 - id: {}", inactiveRelation.getId());
            // 通知老人
            sendBindNotification(guardianId, elderId, request.getRelationType());
            return inactiveRelation;
        }

        GuardianElderRelation relation = new GuardianElderRelation();
        relation.setGuardianId(guardianId);
        relation.setElderId(elderId);
        relation.setRelationType(request.getRelationType());
        relation.setStatus(RelationStatus.ACTIVE.getCode());

        guardianElderRelationMapper.insert(relation);

        log.info("监护关系绑定成功 - id: {}", relation.getId());
        // 通知老人
        sendBindNotification(guardianId, elderId, request.getRelationType());
        return relation;
    }

    /**
     * 校验「老人账号 + 老人登录密码」。
     *
     * <p><b>为什么必须要有这一关（2026-10-26 安全审计）</b>：在此之前，
     * {@code POST /api/v1/guardian/bind} 只要传一个 {@code elderId} 就直接 insert 一条 active 关系，
     * <b>不问任何凭据</b>。实测：注册一个家属账号 → 绑 elderId=6 → 立刻读到那位老人的姓名、年龄、
     * 用药与健康数据。而绑上之后，家属端所有接口的归属校验（{@code hasPermission}）全都放行。
     *
     * <p><b>三处刻意的设计</b>：
     * <ol>
     *   <li>账号不存在、角色不是老人、密码不对 —— <b>对外统一一句「老人账号或密码不正确」</b>。
     *       分开说等于送攻击者一个「这个用户名存在吗 / 这是个老人号吗」的探测器。</li>
     *   <li>密码错误要计次（Redis，同一家属账号 10 分钟内 5 次）。老人自己设的密码通常不复杂，
     *       不限次就可以被挨个试。Redis 挂掉时退化为不限次，但<b>密码本身照样校验</b>，
     *       不会因为缓存不可用就放行。</li>
     *   <li>校验通过后清掉计数 —— 免得真家属前面错几次、后面绑定成功还被锁着。</li>
     * </ol>
     *
     * @param guardianId  发起绑定的家属账号（计次用）
     * @param elderUser   查出来的老人账号；查不到传 null
     * @param rawPassword 家属填写的老人登录密码（明文，只在内存里比一次）
     */
    private void verifyElderCredential(Long guardianId, SysUser elderUser, String rawPassword) {
        if (elderUser == null || !"elder".equals(elderUser.getRole())) {
            log.warn("绑定监护关系被拒：老人账号不存在或角色不符 - guardianId: {}", guardianId);
            throw new BusinessException(ResponseCode.FORBIDDEN, "老人账号或密码不正确");
        }

        String failKey = BIND_PASSWORD_FAIL_KEY_PREFIX + guardianId;
        Long fails = readBindPasswordFails(failKey);
        if (fails != null && fails >= BIND_PASSWORD_MAX_FAILS) {
            log.warn("绑定监护关系被拒：密码错误次数超限 - guardianId: {}, fails: {}", guardianId, fails);
            throw new BusinessException(ResponseCode.TOO_MANY_REQUESTS,
                    "密码错误次数过多，请 10 分钟后再试");
        }

        boolean matched = rawPassword != null && !rawPassword.isEmpty()
                && elderUser.getPassword() != null
                && passwordEncoder.matches(rawPassword, elderUser.getPassword());
        if (!matched) {
            recordBindPasswordFail(failKey);
            log.warn("绑定监护关系被拒：老人密码不正确 - guardianId: {}, elderId: {}",
                    guardianId, elderUser.getId());
            throw new BusinessException(ResponseCode.FORBIDDEN, "老人账号或密码不正确");
        }

        clearBindPasswordFails(failKey);
        log.info("老人凭据校验通过 - guardianId: {}, elderId: {}", guardianId, elderUser.getId());
    }

    private Long readBindPasswordFails(String key) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            String value = redisTemplate.opsForValue().get(key);
            return value == null ? 0L : Long.parseLong(value);
        } catch (RuntimeException exception) {
            // 计次是加固手段，不是判据本身；Redis 不可用时不该让真家属绑不上
            log.warn("读取绑定密码错误次数失败，本次不做次数限制 - {}", exception.getMessage());
            return null;
        }
    }

    private void recordBindPasswordFail(String key) {
        if (redisTemplate == null) {
            return;
        }
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, BIND_PASSWORD_FAIL_WINDOW);
            }
        } catch (RuntimeException exception) {
            log.warn("记录绑定密码错误次数失败 - {}", exception.getMessage());
        }
    }

    private void clearBindPasswordFails(String key) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.delete(key);
        } catch (RuntimeException exception) {
            log.warn("清除绑定密码错误次数失败 - {}", exception.getMessage());
        }
    }

    @Override
    public void unbindRelation(Long guardianId, Long elderId) {
        log.info("解绑监护关系 - guardianId: {}, elderId: {}", guardianId, elderId);

        LambdaQueryWrapper<GuardianElderRelation> query = new LambdaQueryWrapper<>();
        query.eq(GuardianElderRelation::getGuardianId, guardianId)
                .eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        GuardianElderRelation relation = guardianElderRelationMapper.selectOne(query);

        if (relation == null) {
            throw new BusinessException("未找到有效的监护关系");
        }

        relation.setStatus(RelationStatus.INACTIVE.getCode());
        guardianElderRelationMapper.updateById(relation);

        log.info("监护关系解绑成功 - guardianId: {}, elderId: {}", guardianId, elderId);
    }

    @Override
    public List<ExpiringDrugDTO> getExpiringDrugs(Long elderId) {
        log.info("获取老人临期药品 - elderId: {}", elderId);

        LocalDate threshold = LocalDate.now(BUSINESS_ZONE).plusDays(30);

        LambdaQueryWrapper<UserMedicineBox> query = new LambdaQueryWrapper<>();
        query.eq(UserMedicineBox::getUserId, elderId)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode())
                .le(UserMedicineBox::getExpiryDate, threshold)
                .ge(UserMedicineBox::getExpiryDate, LocalDate.now(BUSINESS_ZONE));
        // 已经吃完的药谈「快过期了」没有意义——它根本不在他手上了
        UserMedicineBox.onlyUnfinished(query);
        List<UserMedicineBox> boxes = userMedicineBoxMapper.selectList(query);
        if (boxes.isEmpty()) {
            log.info("未找到临期药品 - elderId: {}", elderId);
            return new ArrayList<>();
        }

        // 批量查询药品名称
        List<Long> drugIds = boxes.stream()
                .map(UserMedicineBox::getDrugId)
                .filter(id -> id != null)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, DrugBase> drugMap = drugIds.isEmpty() ? Map.of()
                : drugBaseMapper.selectBatchIds(drugIds).stream()
                        .collect(Collectors.toMap(DrugBase::getId, d -> d));

        List<ExpiringDrugDTO> result = new ArrayList<>();
        for (UserMedicineBox box : boxes) {
            DrugBase drug = drugMap.get(box.getDrugId());
            // 药名口径走 DrugDisplayName（#42）：家属看到的药名要和老人屏幕上那个一样，
            // 否则家属在电话里说「你那盒感冒灵颗粒」、老人屏幕上写着「三九感冒灵」，对不上。
            // 第三档是 box.drugName —— 药品库里查不到的药，名字只存在药箱那一行上；
            // 从前这里固定念通用名、且不读 drug_name，那类药在家属端一律显示成「未知药品」。
            String drugName = DrugDisplayName.ofBox(
                    box.getDrugName(),
                    drug == null ? null : drug.getCommonName(),
                    drug == null ? null : drug.getGenericName(),
                    drug == null ? null : drug.getTradeName());

            int daysUntilExpiry = (int) java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(BUSINESS_ZONE), box.getExpiryDate());

            result.add(ExpiringDrugDTO.builder()
                    .boxItemId(box.getId())
                    .drugId(box.getDrugId())
                    .drugName(drugName)
                    .expiryDate(box.getExpiryDate())
                    .remainingQuantity(box.getRemainingQuantity())
                    .daysUntilExpiry(daysUntilExpiry)
                    .build());
        }

        log.info("找到 {} 个临期药品 - elderId: {}", result.size(), elderId);
        return result;
    }

    /**
     * 构建老人摘要信息
     */
    private ElderSummaryDTO buildElderSummary(Long elderId) {
        // 查询老人基本信息
        LambdaQueryWrapper<SysUser> userQuery = new LambdaQueryWrapper<>();
        userQuery.eq(SysUser::getId, elderId);
        SysUser elder = userMapper.selectOne(userQuery);

        if (elder == null) {
            log.warn("未找到老人 - elderId: {}", elderId);
            return null;
        }

        // 查询今日用药计划统计
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LambdaQueryWrapper<MedicationPlan> planQuery = new LambdaQueryWrapper<>();
        planQuery.eq(MedicationPlan::getUserId, elderId)
                .eq(MedicationPlan::getPlanDate, today);
        List<MedicationPlan> todayPlans = medicationPlanMapper.selectList(planQuery);

        int pendingCount = 0;
        int takenCount = 0;
        int missedCount = 0;
        int lateTakenCount = 0;
        for (MedicationPlan plan : todayPlans) {
            String planStatus = plan.getStatus();
            if (MedicationPlan.Status.PENDING.getCode().equals(planStatus)) {
                pendingCount++;
            } else if (MedicationPlan.Status.TAKEN.getCode().equals(planStatus)) {
                takenCount++;
            } else if (MedicationPlan.Status.MISSED.getCode().equals(planStatus)) {
                missedCount++;
            } else if (MedicationPlan.Status.LATE_TAKEN.getCode().equals(planStatus)) {
                // 补服：老人晚吃了、家属也确认了 —— 既不进 takenCount（不能洗成按时），
                // 也不算 missedCount（家属已经处理过，别再挂在他头上）。单独一桶。
                lateTakenCount++;
            }
        }

        // 查询活跃告警数（待处理的紧急事件）
        LambdaQueryWrapper<EmergencyEvent> eventQuery = new LambdaQueryWrapper<>();
        eventQuery.eq(EmergencyEvent::getElderId, elderId)
                .eq(EmergencyEvent::getIsResolved, 0);
        Long alertCount = emergencyEventMapper.selectCount(eventQuery);

        // 查询用药数量（药箱中active状态的药品数）
        LambdaQueryWrapper<UserMedicineBox> boxQuery = new LambdaQueryWrapper<>();
        boxQuery.eq(UserMedicineBox::getUserId, elderId)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        // 与上面几处同口径：吃的当然是还没吃完的那些
        UserMedicineBox.onlyUnfinished(boxQuery);
        Long medicationCount = userMedicineBoxMapper.selectCount(boxQuery);

        // 最后活跃时间（优先使用 lastActiveTime，兜底使用 updatedAt）
        LocalDateTime effectiveLastActiveTime = elder.getLastActiveTime() != null ? elder.getLastActiveTime() : elder.getUpdatedAt();

        return ElderSummaryDTO.builder()
                .elderId(elder.getId())
                .realName(elder.getRealName())
                .age(elder.getAge())
                .gender(elder.getGender())
                .medicationCount(medicationCount.intValue())
                .todayPendingCount(pendingCount)
                .todayTakenCount(takenCount)
                .todayMissedCount(missedCount)
                .todayLateTakenCount(lateTakenCount)
                .activeAlertCount(alertCount.intValue())
                .lastActiveTime(effectiveLastActiveTime)
                .build();
    }

    @Override
    public ElderMedicationPlanDTO getMedicationPlan(Long elderId) {
        log.info("获取老人今日用药计划 - elderId: {}", elderId);

        SysUser elder = userMapper.selectById(elderId);
        String elderName = elder != null ? elder.getRealName() : "未知";

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        List<MedicationPlan> plans = medicationPlanMapper.selectUserDailyPlans(elderId, today);

        int takenCount = 0, pendingCount = 0, missedCount = 0, skippedCount = 0, lateTakenCount = 0;
        List<ElderMedicationPlanItemDTO> items = new ArrayList<>();

        for (MedicationPlan plan : plans) {
            String specification = "";
            DrugBase planDrug = null;
            if (plan.getDrugId() != null) {
                planDrug = drugBaseMapper.selectById(plan.getDrugId());
                if (planDrug != null) {
                    specification = planDrug.getSpecification();
                }
            }
            // 同上：与老人屏幕同名（俗名优先），取不到才印「未知药品」
            String drugName = DrugDisplayName.ofDrug(
                    planDrug == null ? null : planDrug.getCommonName(),
                    planDrug == null ? null : planDrug.getGenericName(),
                    planDrug == null ? null : planDrug.getTradeName());

            String planStatus = plan.getStatus();
            if (MedicationPlan.Status.TAKEN.getCode().equals(planStatus) || "completed".equals(planStatus)) {
                takenCount++;
            } else if (MedicationPlan.Status.PENDING.getCode().equals(planStatus)) {
                pendingCount++;
            } else if (MedicationPlan.Status.MISSED.getCode().equals(planStatus)) {
                missedCount++;
            } else if (MedicationPlan.Status.LATE_TAKEN.getCode().equals(planStatus)) {
                // 补服：老人晚吃了、家属也确认了 —— 既不进 takenCount（不能洗成按时），
                // 也不算 missedCount（家属已经处理过，别再挂在他头上）。单独一桶。
                lateTakenCount++;
            } else if (MedicationPlan.Status.SKIPPED.getCode().equals(planStatus)) {
                skippedCount++;
            }

            items.add(ElderMedicationPlanItemDTO.builder()
                    .planId(plan.getId())
                    .drugId(plan.getDrugId())
                    .drugName(drugName)
                    .specification(specification)
                    .dosageAtTime(plan.getDosageAtTime())
                    .timeSlot(plan.getTimeSlot())
                    .timeSlotLabel(getTimeSlotLabel(plan.getTimeSlot()))
                    .status(plan.getStatus())
                    .statusLabel(getStatusLabel(plan.getStatus()))
                    .build());
        }

        int totalCount = plans.size();
        int progressPercent = totalCount > 0 ? (takenCount + skippedCount) * 100 / totalCount : 0;

        // ── 「用药提醒」那条线（今日）—— 与上面的日历线**并排**，不分轻重 ──
        // 它与日历线不同源（读留痕表 elder_reminder_occurrence + 未销账的 elder_reminder），
        // 合并不了、也不该合成一个分母：日历线是"一顿一顿"，提醒线是"一次一次"。
        // 医生开的一包混搭药进不了药箱、只在这条线上 —— 少摆这一组，家属就少看一半医嘱。
        List<ReminderRecordItemDTO> reminderItems = new ArrayList<>();
        CompletionStatsDTO reminderStats = null;
        try {
            List<DailyReminderDTO> reminderDays = reminderLineService.byDay(elderId, today, today);
            if (reminderDays != null && !reminderDays.isEmpty()
                    && reminderDays.get(0).getItems() != null) {
                reminderItems = reminderDays.get(0).getItems();
            }
            reminderStats = reminderLineService.summarize(elderId, today, today);
        } catch (Exception e) {
            // 提醒线算不出来，不能连累日历线 —— 家属端至少还能看到药箱那一半。
            // 但必须留日志：静默吞掉就成了"家属少看一半医嘱还不知道"。
            log.warn("计算今日用药提醒线失败 - elderId: {}", elderId, e);
        }

        return ElderMedicationPlanDTO.builder()
                .elderId(elderId)
                .elderName(elderName)
                .totalCount(totalCount)
                .takenCount(takenCount)
                .pendingCount(pendingCount)
                .missedCount(missedCount)
                .lateTakenCount(lateTakenCount)
                .progressPercent(progressPercent)
                .items(items)
                .reminderItems(reminderItems)
                .reminderStats(reminderStats)
                .build();
    }

    private String getTimeSlotLabel(String timeSlot) {
        switch (timeSlot) {
            case "morning": return "早上";
            case "noon": return "中午";
            case "afternoon": return "下午";
            case "evening": return "晚上";
            case "before_bed": return "睡前";
            case "night": return "夜间";
            default: return timeSlot;
        }
    }

    private String getStatusLabel(String status) {
        switch (status) {
            case "pending": return "待服用";
            case "taken": return "已服用";
            case "missed": return "已漏服";
            case "late_taken": return "已补服（家属确认）";
            case "skipped": return "已跳过";
            case "completed": return "已完成";
            default: return status;
        }
    }

    /**
     * 家属代记「补服」—— 见 {@link GuardianService#confirmLateTaken}。
     *
     * <p>四道闸门按顺序过；过了就一个事务里做三件事：改计划状态、落一条服药记录、扣一笔库存。</p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void confirmLateTaken(Long guardianId, Long elderId, Long planId) {
        // ① 必须是在绑家属。老人本人不行 —— 他这条路本轮刚堵掉（服药时间改不得）。
        if (!hasPermission(guardianId, elderId)) {
            throw new BusinessException("无权操作该老人的用药记录");
        }

        MedicationPlan plan = medicationPlanMapper.selectById(planId);
        if (plan == null || !elderId.equals(plan.getUserId())) {
            throw new BusinessException("用药记录不存在");
        }

        // ② 只补「已经判成漏服」的那几顿 —— 也就是系统已经通知过家属的那些。
        //    没到 T+15 的不给补（那是老人自己的事，别让家属替他点）；
        //    taken / late_taken / skipped 都不给补（幂等，防连点两下）。
        if (!MedicationPlan.Status.MISSED.getCode().equals(plan.getStatus())) {
            throw new BusinessException("这顿药不是「漏服」，不需要补记");
        }

        // ③ 日期窗口：太旧的不再补。
        //    不限的话，「上周三那顿」事后也能补 ⇒ 那一周的周报数字会被**事后改写**，报表就不可信了。
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        if (plan.getPlanDate() == null
                || plan.getPlanDate().isBefore(today.minusDays(LATE_TAKEN_WINDOW_DAYS))) {
            throw new BusinessException("这顿药已经过去太久，不再支持补记");
        }

        // ④ 条件更新当幂等闸：只有此刻还停在 missed 才改得动。
        //    两位家属同时点、或同一个人连点两下 —— 第二下改到 0 行，直接拒，库存也就只扣一笔。
        LambdaUpdateWrapper<MedicationPlan> cas = new LambdaUpdateWrapper<>();
        cas.eq(MedicationPlan::getId, planId)
                .eq(MedicationPlan::getStatus, MedicationPlan.Status.MISSED.getCode())
                .set(MedicationPlan::getStatus, MedicationPlan.Status.LATE_TAKEN.getCode());
        if (medicationPlanMapper.update(null, cas) == 0) {
            throw new BusinessException("这顿药已经记过了");
        }

        // 落记录 —— confirmed_by 是「这笔记是谁替谁记的」的唯一判据（老人自记的永远是 NULL）
        MedicationLog logEntry = new MedicationLog();
        logEntry.setPlanId(planId);
        logEntry.setUserId(plan.getUserId());
        logEntry.setStatus(MedicationLog.Status.LATE_TAKEN.getCode());
        logEntry.setConfirmedAt(LocalDateTime.now(BUSINESS_ZONE));
        logEntry.setConfirmedBy(guardianId);
        logEntry.setConfirmedByRole("guardian");
        logEntry.setNote("家属确认老人已补服");
        medicationLogMapper.insert(logEntry);

        // 库存照扣一笔：老人确实吃下去了
        planService.deductInventory(plan.getBoxItemId(), plan.getDosageAtTime());

        log.info("家属代记补服完成 - guardianId: {}, elderId: {}, planId: {}", guardianId, elderId, planId);
    }



    /**
     * 绑定成功后通知老人
     */
    private void sendBindNotification(Long guardianId, Long elderId, String relationType) {
        try {
            SysUser guardian = userMapper.selectById(guardianId);
            String guardianName = guardian != null ? guardian.getRealName() : "家属";
            String guardianPhone = guardian != null && guardian.getPhone() != null ? guardian.getPhone() : "";
            String relationship = relationType != null ? relationType : "家属";

            String title = "家属绑定通知";
            String content = guardianName + "（" + relationship + "）已绑定您，您可以选择将其添加为紧急联系人";

            // 构建extraData JSON
            Map<String, Object> extraData = new HashMap<>();
            extraData.put("guardianId", guardianId);
            extraData.put("guardianName", guardianName);
            extraData.put("guardianPhone", guardianPhone);
            extraData.put("relationship", relationship);

            String extraJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(extraData);
            elderNotificationService.createNotification(elderId, EventType.BIND_REQUEST.getCode(), title, content, extraJson);
            log.info("绑定通知已发送 - elderId: {}, guardianId: {}", elderId, guardianId);
        } catch (Exception e) {
            log.error("发送绑定通知失败 - elderId: {}, guardianId: {}", elderId, guardianId, e);
        }
    }
}
