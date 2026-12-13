package com.example.backend.service.impl;

import com.example.backend.common.BusinessException;
import com.example.backend.common.util.DosageAmountParser;
import com.example.backend.common.util.DrugDisplayName;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.dto.MedicineQuantityAdjust;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.dto.UpdateMedicineRequest;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.model.enums.Severity;
import com.example.backend.service.MedicineBoxService;
import com.example.backend.service.PlanService;
import com.example.backend.service.ai.DrugBoxSlotParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 药箱服务实现类
 */
@Service
public class MedicineBoxServiceImpl implements MedicineBoxService {

    private static final Logger logger = LoggerFactory.getLogger(MedicineBoxServiceImpl.class);

    /** 服药日期按业务时区（Asia/Shanghai）算，不受容器时区影响 */

    private final UserMedicineBoxMapper userMedicineBoxMapper;
    private final UserMapper userMapper;
    private final MedicationPlanMapper medicationPlanMapper;
    private final DrugBaseMapper drugBaseMapper;
    private final PlanService planService;

    @Autowired
    public MedicineBoxServiceImpl(UserMedicineBoxMapper userMedicineBoxMapper,
                                 UserMapper userMapper,
                                 MedicationPlanMapper medicationPlanMapper,
                                 DrugBaseMapper drugBaseMapper,
                                 PlanService planService) {
        this.userMedicineBoxMapper = userMedicineBoxMapper;
        this.userMapper = userMapper;
        this.medicationPlanMapper = medicationPlanMapper;
        this.drugBaseMapper = drugBaseMapper;
        this.planService = planService;
    }

    @Override
    public void addMedicineToBox(Long userId, AddMedicineRequest request) {
        logger.info("添加药品到药箱 - userId (雪花算法ID): {}, drugId: {}, dosage: {}, frequency: {}",
                userId, request.getDrugId(), request.getDosage(), request.getFrequency());

        // 根据雪花算法 user_id 查询实际的自增主键 id
        Long actualUserId = requireUser(userId).getId();
        logger.info("用户 ID 映射 - userId: {}, 自增主键ID: {}", userId, actualUserId);

        // 检查是否已存在相同的药品（同名药品在active状态）
        // 优先使用 name 字段，如果不存在则使用 drugName 字段
        String drugNameToCheck = request.getName();
        if (drugNameToCheck == null || drugNameToCheck.isEmpty()) {
            drugNameToCheck = request.getDrugName();
        }
        
        if (drugNameToCheck != null && !drugNameToCheck.isEmpty()) {
            // 查重：药品库里查不到的药（drug_id 为空）名字存在 drug_name 一列；
            // 有 drug_id 的行 drug_name 是空的，所以这一句对它们天然不成立
            // —— 行为和 V16 之前在备注里找 `{AI药品:X}` 完全一致，只是数据换了地方。
            LambdaQueryWrapper<UserMedicineBox> existWrapper = new LambdaQueryWrapper<>();
            existWrapper.eq(UserMedicineBox::getUserId, actualUserId);
            existWrapper.eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
            existWrapper.eq(UserMedicineBox::getDrugName, drugNameToCheck);
            // 吃完的药不再参与查重：它虽然在列表里不显示了，记录还在、status 仍是 active。
            // 不当成已吃完的话，老人说「我又买了一盒降压药」会被这句拦下来，
            // 第二盒就永远加不进药箱（2026-09-19）
            UserMedicineBox.onlyUnfinished(existWrapper);
            // 过期的同样不参与查重。老人手上确实还有一盒过期的阿司匹林，但他刚买回来的是新的；
            // 「该药品已在药箱中」会把他堵死在「不让我加，可我那盒又不能吃」这一步上，
            // 而他唯一的出路是先去药箱里找到那盒旧的点丢弃 —— 一个他自己都未必知道该做的事。
            // 过期药留在药箱里是为了让他*看见*、好去扔（本类已取消凌晨自动停用），
            // 不是为了让它在「我有没有这种药」这笔账上继续占位子。
            existWrapper.and(w -> w.isNull(UserMedicineBox::getExpiryDate)
                    .or().ge(UserMedicineBox::getExpiryDate, LocalDate.now(BUSINESS_ZONE)));
            Long existCount = userMedicineBoxMapper.selectCount(existWrapper);
            if (existCount > 0) {
                logger.error("药品已存在 - userId: {}, drugName: {}", userId, drugNameToCheck);
                throw new BusinessException("该药品已在药箱中，请勿重复添加");
            }
        }

        UserMedicineBox medicineBox = new UserMedicineBox();
        medicineBox.setUserId(actualUserId);  // 使用自增主键 ID
        medicineBox.setDrugId(request.getDrugId());
        medicineBox.setDosage(request.getDosage());
        medicineBox.setFrequency(request.getFrequency());

        // 开始 / 结束服药日期：填了就存，**没填就留 NULL**（2026-09-23 起，之前是补今天）。
        //
        // 少爷口径：药箱只回答"家里有没有这盒药"——老人从药店拎回一盒药先记进药箱，
        // 那盒药可能只是**备用**，此时系统替他写下"从今天开始吃、吃到三个月后"，
        // 是在替他编一个他没说过的疗程。空着 = 还没安排，这盒就**不进用药日历、
        // 不产生缺药消耗、不占"同名多盒哪盒在吃"的位子**（findActiveMedicineBoxItems
        // 那句 start_date <= 今天 天然把 NULL 排除在外）。
        //
        // 真到要吃的那一刻，老人在药箱里点「加入用药日历」，那一步才会把两个日期
        // 写回这两列（见 PlanService#addBoxItemToMedicationPlan）——
        // 那时候他是明确说了"从哪天吃到哪天"的。
        //
        // 为什么不能裸用 LocalDate.now()：容器本身是 UTC，北京时间 0:00~8:00 这段
        // 容器还停在昨天，而「同名多盒哪盒先开封」正是按这一列排的，差一天就排错盒。
        if (request.getStartDate() != null && !request.getStartDate().isEmpty()) {
            medicineBox.setStartDate(LocalDate.parse(request.getStartDate(), DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }

        // 处理结束日期（同样：没填就留 NULL = 没说吃到哪天）
        if (request.getEndDate() != null && !request.getEndDate().isEmpty()) {
            medicineBox.setEndDate(LocalDate.parse(request.getEndDate(), DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }

        // 处理有效期：留空 = 老人看不清/不知道，此时存 NULL 而不是补一个默认值。
        // 为什么不补默认值：每日复制计划的定时任务会把 expiryDate <= 今天的药排除出当日计划，
        // 假值要么让过期药继续被排进计划（老人吃过期药），要么把还能吃的药静默停掉。
        // 存 NULL 时那个判断会跳过（它自带 expiryDate != null），行为是安全的。
        if (request.getExpiryDate() != null && !request.getExpiryDate().isEmpty()) {
            medicineBox.setExpiryDate(LocalDate.parse(request.getExpiryDate(),
                    DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }

        // 处理总数量和剩余数量
        if (request.getTotalQuantity() != null) {
            medicineBox.setTotalQuantity(request.getTotalQuantity());
            medicineBox.setRemainingQuantity(request.getTotalQuantity()); // 初始时剩余数量等于总数量
        }

        // 处理备注：备注就是备注，不再兼职存药名（V16 起）
        String note = request.getNote();
        // 名字（name 优先，退化到 drugName）只对「药品库里查不到这药」的行有意义：
        // 有 drug_id 的行名字以 drug_base 为准，写进 drug_name 反而会让同一件药
        // 因入箱路径不同而出现两个名字（见 DrugDisplayName 的口径）。
        String drugNameToStore = request.getName();
        if (drugNameToStore == null || drugNameToStore.isEmpty()) {
            drugNameToStore = request.getDrugName();
        }
        boolean unknownInDrugBase = request.getDrugId() == null || request.getDrugId() == 0;
        if (unknownInDrugBase && drugNameToStore != null && !drugNameToStore.isEmpty()) {
            medicineBox.setDrugName(drugNameToStore.trim());
        }
        medicineBox.setNote(note);

        // 处理状态，默认为 active
        if (request.getStatus() != null && !request.getStatus().isEmpty()) {
            medicineBox.setStatus(request.getStatus());
        } else {
            medicineBox.setStatus(UserMedicineBox.Status.ACTIVE.getCode());
        }

        int result = userMedicineBoxMapper.insert(medicineBox);
        logger.info("药品添加结果 - userId: {}, drugId: {}, 影响行数: {}", userId, request.getDrugId(), result);

        if (result <= 0) {
            throw new BusinessException("药品添加失败");
        }

        // 不再自动检查过期并修改status，允许用户手动丢弃过期药品
        // 过期药品仍然保留在药箱中，显示红色边框，用户可以点击"我已丢弃"按钮进行处理
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long addMedicineWithPlan(Long userId, AddMedicineRequest request, List<String> timeSlots) {
        addMedicineToBox(userId, request);

        Long actualUserId = requireUser(userId).getId();
        Long boxItemId = findNewestBoxItemId(actualUserId, request);
        if (boxItemId == null) {
            // 药已经插进去了，却定位不到它 —— 排计划就无从谈起。
            // 这里必须抛出去让事务回滚：留下一个排不进日历的药箱条目，
            // 老人看到的「加成功了」是假的（那盒药永远不会提醒他）
            throw new BusinessException("药品已写入但未能定位到药箱条目，请重试");
        }
        if (timeSlots != null && !timeSlots.isEmpty()) {
            planService.addBoxItemToMedicationPlan(actualUserId, boxItemId, timeSlots);
        }
        logger.info("添加药品并排入日历 - userId: {}, boxItemId: {}, 时段: {}", actualUserId, boxItemId, timeSlots);
        return boxItemId;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateMedicineWithPlan(Long userId, Long boxId, UpdateMedicineRequest request,
                                       List<String> timeSlots) {
        updateMedicineBoxEntry(userId, boxId, request);
        if (timeSlots == null || timeSlots.isEmpty()) {
            return;
        }
        // 只重排明天：今天那几行老人正在看、可能已经吃过（见 PlanService#reschedulePlanForDate）
        Long actualUserId = requireUser(userId).getId();
        planService.reschedulePlanForDate(actualUserId, boxId,
                LocalDate.now(BUSINESS_ZONE).plusDays(1), timeSlots);
    }

    /**
     * userId → SysUser，不存在直接抛。
     * <p>
     * 这个查询原先在六个方法里各写了一遍，加上「加药并排计划」这件事要跨越
     * 药箱与日历两张表、同一请求内要查两次用户，就把它收成一个方法了。
     */
    private SysUser requireUser(Long userId) {
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);
        if (user == null) {
            logger.error("用户不存在 - userId: {}", userId);
            throw new BusinessException("用户不存在");
        }
        return user;
    }

    /**
     * 定位刚插进去的那条药箱条目。
     * <p>
     * 为什么需要它：{@code insert} 之后没有回填主键（Mapper 是 MyBatis-Plus 默认的 insert，
     * 自增主键会回填到实体上，但 {@code addMedicineToBox} 没有把实体给我们）。
     * 所以按「和这次请求同一盒药」的条件取最新一条。
     * <p>
     * <b>这里的条件刻意与「重复添加检查」不完全相同</b>：那边还要排除已过期的，这边<b>不排除</b>。
     * 多这一个条件就会出人命 —— 老人要是加一盒已经过期的药（前端支持这个场景，会另弹窗提示），
     * 这里就返回 null，{@code addMedicineWithPlan} 随即抛异常、整笔回滚，药白加了。
     * 反过来少了这个条件不会漏掉任何东西：刚插进去的那条 id 最大，本来就排在最新一位。
     */
    private Long findNewestBoxItemId(Long actualUserId, AddMedicineRequest request) {
        LambdaQueryWrapper<UserMedicineBox> query = new LambdaQueryWrapper<>();
        query.eq(UserMedicineBox::getUserId, actualUserId)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        // 只排除吃完的。为什么不连着过期的一起排除，见上面的方法注释
        UserMedicineBox.onlyUnfinished(query);

        String drugName = request.getName();
        if (drugName == null || drugName.isEmpty()) {
            drugName = request.getDrugName();
        }
        if (request.getDrugId() != null && request.getDrugId() != 0L) {
            query.eq(UserMedicineBox::getDrugId, request.getDrugId());
        } else if (drugName != null && !drugName.isEmpty()) {
            // V16 起药名有自己的列（drug_name），不再从备注里抠 `{AI药品:X}`。
            // 语义没变（「名字对得上才算同一盒」），只是数据换了地方 —— 这一处要是漏改，
            // 上面 insert 成功、下面查不到，调用方立刻抛异常把整笔回滚，药白加了。
            query.eq(UserMedicineBox::getDrugName, drugName);
        } else {
            return null;
        }

        query.orderByDesc(UserMedicineBox::getId).last("LIMIT 1");
        UserMedicineBox item = userMedicineBoxMapper.selectOne(query);
        return item == null ? null : item.getId();
    }

    @Override
    public List<MedicineBoxResponse> getMedicineBoxList(Long userId, String status) {
        logger.info("获取药箱列表 - userId (雪花算法ID): {}, status: {}", userId, status);

        // 根据雪花算法 user_id 查询实际的自增主键 id
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();
        
        // 默认状态为 active
        if (status == null || status.isEmpty()) {
            status = UserMedicineBox.Status.ACTIVE.getCode();
        }

        List<MedicineBoxResponse> boxList = userMedicineBoxMapper.selectMedicineBoxList(actualUserId, status);
        logger.info("查询到药箱列表数量: {}", boxList.size());
        return boxList;
    }

    @Override
    public List<MedicineBoxResponse> searchMedicineBox(Long userId, String keyword, String status) {
        logger.info("搜索药箱中药品 - userId (雪花算法ID): {}, keyword: {}, status: {}", userId, keyword, status);

        // 根据雪花算法 user_id 查询实际的自增主键 id
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();
        
        // 默认状态为 active
        if (status == null || status.isEmpty()) {
            status = UserMedicineBox.Status.ACTIVE.getCode();
        }

        List<MedicineBoxResponse> searchResults = userMedicineBoxMapper.searchMedicineBox(actualUserId, keyword, status);
        logger.info("搜索到药箱条目数量: {}", searchResults.size());
        return searchResults;
    }

    @Override
    public void updateMedicineBoxEntry(Long userId, Long boxId, UpdateMedicineRequest request) {
        logger.info("修改药箱条目 - userId (雪花算法ID): {}, boxId: {}", userId, boxId);

        // 根据雪花算法 user_id 查询实际的自增主键 id
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();

        // 查询药箱条目，并进行越权校验
        UserMedicineBox medicineBox = userMedicineBoxMapper.selectById(boxId);
        if (medicineBox == null) {
            logger.error("药箱条目不存在 - boxId: {}", boxId);
            throw new BusinessException("药箱条目不存在");
        }

        // 越权校验：确认该药箱条目属于当前用户
        if (!medicineBox.getUserId().equals(actualUserId)) {
            logger.error("越权操作 - userId: {}, boxId: {}", userId, boxId);
            throw new BusinessException("无权修改该药箱条目");
        }

        // 药名只在「药品库里没有这药」的行上可改（有 drug_id 的行名字以药品库为准，
        // 这里放行会造成同一件药两个名字）。
        // 为什么必须能改：语音加药的名字是从他嘴里听来的，家属事后对着药盒发现听岔了
        // （把「小柴胡颗粒」听成「小柴胡冲剂」），得有个地方改回来，而不是只能删了重加。
        if (request.getDrugName() != null && !request.getDrugName().isEmpty()
                && (medicineBox.getDrugId() == null || medicineBox.getDrugId() == 0)) {
            medicineBox.setDrugName(request.getDrugName().trim());
        }
        // 只更新非空字段（部分更新）
        if (request.getDosage() != null && !request.getDosage().isEmpty()) {
            medicineBox.setDosage(request.getDosage());
        }
        if (request.getFrequency() != null && !request.getFrequency().isEmpty()) {
            medicineBox.setFrequency(request.getFrequency());
        }
        if (request.getStartDate() != null && !request.getStartDate().isEmpty()) {
            medicineBox.setStartDate(LocalDate.parse(request.getStartDate(), DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }
        if (request.getEndDate() != null && !request.getEndDate().isEmpty()) {
            medicineBox.setEndDate(LocalDate.parse(request.getEndDate(), DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }
        if (request.getExpiryDate() != null && !request.getExpiryDate().isEmpty()) {
            medicineBox.setExpiryDate(LocalDate.parse(request.getExpiryDate(), DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        }
        if (request.getTotalQuantity() != null) {
            medicineBox.setTotalQuantity(request.getTotalQuantity());
        }
        if (request.getRemainingQuantity() != null) {
            medicineBox.setRemainingQuantity(request.getRemainingQuantity());
        }
        if (request.getNote() != null && !request.getNote().isEmpty()) {
            medicineBox.setNote(request.getNote());
        }
        if (request.getStatus() != null && !request.getStatus().isEmpty()) {
            medicineBox.setStatus(request.getStatus());
        }

        int result = userMedicineBoxMapper.updateById(medicineBox);
        logger.info("修改药箱条目结果 - boxId: {}, 影响行数: {}", boxId, result);

        if (result <= 0) {
            throw new BusinessException("修改药箱条目失败");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteMedicineBoxEntry(Long userId, Long boxId) {
        logger.info("删除药箱条目 - userId (雪花算法ID): {}, boxId: {}", userId, boxId);

        // 根据雪花算法 user_id 查询实际的自增主键 id
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();

        // 查询药箱条目，并进行越权校验
        UserMedicineBox medicineBox = userMedicineBoxMapper.selectById(boxId);
        if (medicineBox == null) {
            logger.error("药箱条目不存在 - boxId: {}", boxId);
            throw new BusinessException("药箱条目不存在");
        }

        // 越权校验：确认该药箱条目属于当前用户
        if (!medicineBox.getUserId().equals(actualUserId)) {
            logger.error("越权操作 - userId: {}, boxId: {}", userId, boxId);
            throw new BusinessException("无权删除该药箱条目");
        }

        // 逻辑删除：将状态改为 stopped
        medicineBox.setStatus(UserMedicineBox.Status.STOPPED.getCode());
        int result = userMedicineBoxMapper.updateById(medicineBox);
        logger.info("删除药箱条目结果 - boxId: {}, 影响行数: {}", boxId, result);

        if (result <= 0) {
            throw new BusinessException("删除药箱条目失败");
        }

        // 同时删除该药箱条目对应的用药计划（硬删除，彻底删除）
        LambdaQueryWrapper<MedicationPlan> planQueryWrapper = new LambdaQueryWrapper<>();
        planQueryWrapper.eq(MedicationPlan::getUserId, actualUserId)
                      .eq(MedicationPlan::getBoxItemId, boxId);
        int planResult = medicationPlanMapper.delete(planQueryWrapper);
        logger.info("删除药箱条目对应的用药计划 - boxId: {}, 删除数量: {}", boxId, planResult);
    }

    @Override
    public List<MedicineBoxResponse> getTodayExpiredMedicines(Long userId) {
        logger.info("获取所有已过期且未丢弃的药品列表 - userId (雪花算法ID): {}", userId);

        // 根据雪花算法 user_id 查询实际的自增主键 id
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();
        // 今天必须按北京时间算：容器是 UTC，北京时间 0:00~8:00 这段裸用 now() 会拿到昨天，
        // 于是「昨天刚过期的那盒」在这 8 小时里查不出来 —— 老人要多等半天才会被提醒扔药
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 查询条件：status=active 且 expiryDate < 今天（只查询未丢弃的药品）
        LambdaQueryWrapper<UserMedicineBox> expiredWrapper = new LambdaQueryWrapper<>();
        expiredWrapper.eq(UserMedicineBox::getUserId, actualUserId)
                     .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode())
                     .lt(UserMedicineBox::getExpiryDate, today)
                     .orderByDesc(UserMedicineBox::getExpiryDate);
        // 吃完的药不再报过期：它已经在列表里看不见了，再弹一条「XX过期了」是句听不懂的话
        UserMedicineBox.onlyUnfinished(expiredWrapper);

        List<UserMedicineBox> expiredMedicines = userMedicineBoxMapper.selectList(expiredWrapper);
        
        // 转换为 MedicineBoxResponse
        List<MedicineBoxResponse> todayExpiredList = expiredMedicines.stream()
                .map(this::convertToResponse)
                .collect(java.util.stream.Collectors.toList());
        
        logger.info("查询到已过期且未丢弃的药品数量: {}", todayExpiredList.size());
        return todayExpiredList;
    }

    /**
     * 将 UserMedicineBox 转换为 MedicineBoxResponse
     */
    private MedicineBoxResponse convertToResponse(UserMedicineBox box) {
        MedicineBoxResponse response = new MedicineBoxResponse();
        response.setBoxItemId(box.getId());
        response.setDrugId(box.getDrugId());

        // 药名一律走唯一口径（见 DrugDisplayName）。
        // 这里原先自己写了一遍 if-else 挑字段，而用药日历那边写的是<b>另一套</b>优先级，
        // 于是同一盒药在「药箱」和「日历」上会念出两个名字 —— #42 就是这么来的。
        // 另外，"药品库里查不到这药"时原先要从备注里抠 `{AI药品:X}`，V16 起改读 drug_name 一列。
        DrugBase drug = null;
        if (box.getDrugId() != null && box.getDrugId() > 0) {
            // 有 drugId，从数据库查询药品信息
            try {
                drug = drugBaseMapper.selectById(box.getDrugId());
                if (drug != null) {
                    response.setGenericName(drug.getGenericName());
                    response.setTradeName(drug.getTradeName());
                    response.setCommonName(drug.getCommonName());
                    response.setSpecification(drug.getSpecification());
                }
            } catch (Exception e) {
                logger.warn("查询药品基础信息失败 - drugId: {}, error: {}", box.getDrugId(), e.getMessage());
            }
        }

        response.setDrugName(DrugDisplayName.ofBox(box.getDrugName(),
                drug == null ? null : drug.getCommonName(),
                drug == null ? null : drug.getGenericName(),
                drug == null ? null : drug.getTradeName()));
        
        // 如果还没有规格信息，设置为空字符串
        if (response.getSpecification() == null) {
            response.setSpecification("");
        }
        
        response.setDosage(box.getDosage());
        response.setFrequency(box.getFrequency());
        response.setStartDate(box.getStartDate() != null ? box.getStartDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : null);
        response.setEndDate(box.getEndDate() != null ? box.getEndDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : null);
        response.setExpiryDate(box.getExpiryDate() != null ? box.getExpiryDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : null);
        response.setTotalQuantity(box.getTotalQuantity());
        response.setRemainingQuantity(box.getRemainingQuantity());
        response.setNote(box.getNote());
        response.setStatus(box.getStatus());
        response.setCreatedAt(box.getCreatedAt() != null ? box.getCreatedAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : null);
        
        return response;
    }

    @Override
    public List<MedicineShortageWarningDTO> getShortageWarnings(Long userId) {
        logger.info("获取缺药预警 - userId (雪花算法ID): {}", userId);

        // 查询用户实际ID
        LambdaQueryWrapper<SysUser> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(SysUser::getId, userId);
        SysUser user = userMapper.selectOne(queryWrapper);

        if (user == null) {
            logger.error("用户不存在 - userId (雪花算法ID): {}", userId);
            throw new BusinessException("用户不存在");
        }

        Long actualUserId = user.getId();
        // 同 getTodayExpiredMedicines：这里的 today 也是"哪天才算过期"的判据，必须走北京时间。
        // 裸用 LocalDate.now() 时，容器 UTC 的清晨会把昨天已过期的药当成"今天到期的还能吃"，
        // 于是它一边不出现在过期清单里，一边又出现在缺药预警里喊老人「快吃完了，记得买」
        LocalDate today = LocalDate.now(BUSINESS_ZONE);

        // 查询所有活跃状态的药品
        LambdaQueryWrapper<UserMedicineBox> boxWrapper = new LambdaQueryWrapper<>();
        boxWrapper.eq(UserMedicineBox::getUserId, actualUserId)
                  .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        // 同理，吃完的药没有「快没了」这回事
        UserMedicineBox.onlyUnfinished(boxWrapper);
        // 过期药也不报「快没了」：都过期了还告诉他「还剩 3 天，建议提前购买」，
        // 等于让他再去买一盒已经不能吃的药。过期另有「已过期、请丢弃」那条线在说。
        // 判据与前端 expiringDrugsResult、本类的 getTodayExpiredMedicines 保持一致：
        // expiryDate < 今天才算过期（今天到期的还能吃最后一天，所以仍然该提醒他快没了）；
        // 有效期没填（NULL）= 不知道什么时候过期，照旧按能算的算，不因缺字段就整组沉默。
        boxWrapper.and(w -> w.isNull(UserMedicineBox::getExpiryDate)
                .or().ge(UserMedicineBox::getExpiryDate, today));
        List<UserMedicineBox> activeMedicines = userMedicineBoxMapper.selectList(boxWrapper);

        List<MedicineShortageWarningDTO> warnings = new ArrayList<>();
        for (MedicineShortageWarningDTO warning : stockDays(activeMedicines)) {
            // 只返回剩余天数小于7天的预警
            if (warning.getRemainingDays() != null && warning.getRemainingDays() < 7) {
                warnings.add(warning);
            }
        }

        // 按剩余天数升序排列（最紧急的排前面）
        warnings.sort(Comparator.comparingInt(w -> w.getRemainingDays() != null ? w.getRemainingDays() : Integer.MAX_VALUE));

        logger.info("缺药预警数量: {}", warnings.size());
        return warnings;
    }

    @Override
    public BigDecimal adjustRemainingQuantity(Long userId, Long boxId, MedicineQuantityAdjust adjust) {
        if (boxId == null || adjust == null) {
            throw new BusinessException("得先说清是哪一盒药、改成多少");
        }
        UserMedicineBox box = userMedicineBoxMapper.selectById(boxId);
        if (box == null) {
            throw new BusinessException("药箱里没有这一盒药");
        }
        if (!box.getUserId().equals(userId)) {
            logger.error("越权操作 - userId: {}, boxId: {}", userId, boxId);
            throw new BusinessException("无权修改该药箱条目");
        }

        if (adjust.isDeduct()) {
            BigDecimal amount = adjust.amount();
            if (amount == null || amount.signum() <= 0) {
                throw new BusinessException("得说清掉了多少");
            }
            // 原来剩多少没记清 → 减不了。这绝不是"先当 0 再减"或者"当没掉"：
            // 前者会无声地把他还在吃的药记成吃完，后者等于没听见他说的话。
            if (box.getRemainingQuantity() == null) {
                throw new BusinessException("这盒药原来剩多少没记清，减不了，请您数一下告诉我还有多少");
            }
            userMedicineBoxMapper.deductInventory(boxId, amount);   // SQL 里已夹到最小 0
            UserMedicineBox after = userMedicineBoxMapper.selectById(boxId);
            logger.info("AI 减药品数量 - userId: {}, boxId: {}, 减 {}，剩 {}",
                    userId, boxId, amount, after.getRemainingQuantity());
            return after.getRemainingQuantity();
        }

        if (adjust.isSet()) {
            BigDecimal amount = adjust.amount();
            if (amount == null || amount.signum() < 0) {
                throw new BusinessException("得说清还剩多少");
            }
            // 显式 set null 用不到这里（清空走下面），这条路上直接 updateById 即可
            UserMedicineBox target = new UserMedicineBox();
            target.setId(boxId);
            target.setRemainingQuantity(amount);
            userMedicineBoxMapper.updateById(target);
            logger.info("AI 改药品数量 - userId: {}, boxId: {}, 改成 {}", userId, boxId, amount);
            return amount;
        }

        if (adjust.isClear()) {
            // 必须显式 set null：updateById 只更新非 null 字段，setRemainingQuantity(null) 会被当成"不改"
            userMedicineBoxMapper.update(null,
                    new LambdaUpdateWrapper<UserMedicineBox>()
                            .eq(UserMedicineBox::getId, boxId)
                            .set(UserMedicineBox::getRemainingQuantity, null));
            logger.info("AI 清空药品数量 - userId: {}, boxId: {}（之后不再报缺药预警）", userId, boxId);
            return null;
        }

        throw new BusinessException("没说清要怎么改");
    }

    @Override
    public List<MedicineShortageWarningDTO> getStockDaysOverview(Long userId) {
        LambdaQueryWrapper<UserMedicineBox> boxWrapper = new LambdaQueryWrapper<>();
        boxWrapper.eq(UserMedicineBox::getUserId, userId)
                  .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        UserMedicineBox.onlyUnfinished(boxWrapper);
        return stockDays(userMedicineBoxMapper.selectList(boxWrapper));
    }

    /**
     * 把「每一种药还能吃几天」算一遍，**不带**「只报不足 7 天的」那道筛选。
     * <p>
     * 与 {@link #getShortageWarnings} 共用同一套算法（同名合计 ÷ 日历反推的每日消耗），
     * 只是出口不同：预警只要快没了的，AI 回答老人「XX 还能吃多久」却要能答出
     * 「还有一个多月」——那种药压根不进预警清单。筛选写在外面，
     * 免得两处各算一遍、算法慢慢走岔。
     * <p>
     * 算不出（没排日历 / 剩余量为 NULL）的那几条<b>直接不返回</b>：
     * 下游拿到的是「没有这个字段」，而不是一个瞎算的天数。
     */
    private List<MedicineShortageWarningDTO> stockDays(List<UserMedicineBox> activeMedicines) {
        List<MedicineShortageWarningDTO> result = new ArrayList<>();
        // 同名（同一种药）的几盒合起来算一次——见 groupByDrug 的说明
        for (DrugStock stock : groupByDrug(activeMedicines)) {
            try {
                MedicineShortageWarningDTO warning = calculateShortageWarning(stock);
                if (warning != null) {
                    result.add(warning);
                }
            } catch (Exception e) {
                logger.warn("计算药品剩余天数失败 - 药品: {}, error: {}", stock.describe(), e.getMessage());
            }
        }
        return result;
    }

    /**
     * 计算单个药品的缺药预警。
     * <p>
     * 算法：剩余天数 = 剩余数量 / 每日消耗量。
     * <p>
     * <b>每日消耗量从「用药日历」反推，不再读药箱的 dosage / frequency</b>
     * （2026-09-18 定的方向：日历 → 药箱）。原来是从药箱的用量文本 × 频率文本算，
     * 那条路上有两个必然的坑：
     * <ol>
     *   <li><b>「每日两次」会被算成每天 1 次</b>——{@code parseFrequency} 的中文数字表
     *       里没有「两」，于是「还能吃 20 天」实际只有 10 天，预警来得太晚；</li>
     *   <li><b>用量/频率一旦为空就整条跳过</b>——而它们已改为非必填（备用药本来就答不出用法），
     *       照旧读它们等于让缺药预警静默失效。</li>
     * </ol>
     * 而「今天日历上有几个时段、每顿多少」是<b>事实</b>，不是从字符串里猜出来的。
     */
    /**
     * 同一种药在药箱里的全部盒子（手上在吃的那盒 + 柜子里备着的其余几盒）。
     * <p>
     * <b>为什么要按「同一种药」聚合，而不是一盒一盒算（2026-09-19）</b>：
     * 老人一次买两盒同名降压药很常见。若只看开封的那一盒，它剩 2 片时
     * 系统就会喊「降压药还能吃 2 天」——而柜子里还躺着一整盒没拆。
     * 这是一条<b>纯粹的假警报</b>，而假警报比没警报更伤：喊多了他就不看了。
     * <p>
     * 另一个方向上的错误也得防：文档记忆里那条原则「数量没记清就不报」要跟着走，
     * 所以组里任何一盒的数量是空的，整组都不报——加起来的是一个算不准的数。
     *
     * @param boxes 同一种药的所有盒子，非空；第一个是最早开封的那盒（用来展示名字、规格）
     */
    private record DrugStock(String key, List<UserMedicineBox> boxes) {

        private String describe() {
            UserMedicineBox lead = boxes.get(0);
            return key + "(共" + boxes.size() + "盒, 首盒id=" + lead.getId() + ")";
        }
    }

    /**
     * 按「同一种药」分组。
     * <p>
     * <b>分组的钥匙是药品库身份 {@code drugId}</b>：系统只有拿到同一种身份，
     * 才敢说「这两盒是一回事」。取不到身份（AI 认不出的药）的各成一盒——
     * 那时把名字互不相同的两盒合并，就是替老人决定它们是同一种药，不能这么做。
     * <p>
     * 组内顺序按「谁先开封」排（与日历挑上岗那盒用的是同一把尺子
     * {@link UserMedicineBox#compareByOpenOrder}）：展示信息一律取最早的那盒，
     * 这样报警 Chester 上写的名字、规格，和老人今天在日历上看到的那一盒是同一盒。
     */
    private List<DrugStock> groupByDrug(List<UserMedicineBox> boxes) {
        Map<String, List<UserMedicineBox>> grouped = new LinkedHashMap<>();
        for (UserMedicineBox box : boxes) {
            String key = box.getDrugId() != null ? "drug:" + box.getDrugId() : "box:" + box.getId();
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(box);
        }
        List<DrugStock> stocks = new ArrayList<>();
        for (Map.Entry<String, List<UserMedicineBox>> entry : grouped.entrySet()) {
            List<UserMedicineBox> same = new ArrayList<>(entry.getValue());
            same.sort(UserMedicineBox::compareByOpenOrder);
            stocks.add(new DrugStock(entry.getKey(), List.copyOf(same)));
        }
        return stocks;
    }

    private MedicineShortageWarningDTO calculateShortageWarning(DrugStock stock) {
        List<UserMedicineBox> boxes = stock.boxes();
        UserMedicineBox lead = boxes.get(0);

        // 存货按同名<b>合计</b>，不是盯着开封的那一盒：那是这条链路上最会骗人的一栏
        BigDecimal remaining = BigDecimal.ZERO;
        for (UserMedicineBox box : boxes) {
            // 剩余量未知 → 算不出剩余天数。
            // 刻意不补默认值：编一个数字出来，「还能吃几天」就成了假警报，比没有预警更糟
            // （与「有效期看不清就留空」是同一条原则）。整组有任一盒没记清，这一组的总数就不可信。
            if (box.getRemainingQuantity() == null) {
                logger.debug("剩余量未知，跳过缺药预警 - {}", stock.describe());
                return null;
            }
            remaining = remaining.add(box.getRemainingQuantity());
        }

        // 全都吃完了：药箱列表里都不会再出现它（剩余 0 视同吃完，见药箱查询），
        // 也就没必要再报「已用尽」——报一条指向一个他已经看不见的东西，只会让人糊涂。
        // 早先这里是照「已用尽」报 CRITICAL 的，改为随列表一起沉默。
        if (remaining.signum() <= 0) {
            logger.debug("同名盒子全部吃完，不再预警 - {}", stock.describe());
            return null;
        }

        // 每日消耗按整组今天在日历上的安排算：备着的那些没排日历，自然不产生消耗。
        // 间隔服药（两天/三天吃一次）在这里要按间隔**摊薄**，见 dailyConsumptionOf。
        List<MedicationPlan> todayPlans = todayPlansOf(boxes);
        BigDecimal dailyConsumption = dailyConsumptionOf(boxes, todayPlans);
        if (dailyConsumption.signum() <= 0) {
            // 两种情形都算不出「每天吃多少」：
            //   · 今天日历上根本没这盒药（老人没在按它吃，或者只是囤着）；
            //   · 排了时段但每顿用量都没说（V14 起 dosage_at_time 可空，家里备的药常见）。
            // 一律跳过：宁可不预警，也不拿一个编出来的消耗量去报假警报——
            // 那会让老人白跑一趟药店。
            logger.debug("算不出每日消耗量（无当日计划或未说用量），跳过缺药预警 - {}", stock.describe());
            return null;
        }

        int remainingDays = remaining
                .divide(dailyConsumption, 0, RoundingMode.FLOOR)
                .intValue();

        return buildWarningDTO(lead, remaining, dailyConsumption, remainingDays, todayPlans);
    }

    /**
     * 这盒药今天在用药日历上的排期。
     * <p>
     * <b>刻意不筛 status</b>：已经吃过的行同样说明「这顿吃多少」，
     * 正是算每日消耗要用的信息。筛掉它们会让下午查询时消耗量突然变小。
     */
    private List<MedicationPlan> todayPlansOf(List<UserMedicineBox> boxes) {
        List<Long> boxIds = boxes.stream().map(UserMedicineBox::getId).toList();
        return medicationPlanMapper.selectList(new LambdaQueryWrapper<MedicationPlan>()
                .eq(MedicationPlan::getUserId, boxes.get(0).getUserId())
                .in(MedicationPlan::getBoxItemId, boxIds)
                .eq(MedicationPlan::getPlanDate, LocalDate.now(BUSINESS_ZONE)));
    }

    /**
     * 一天的消耗量 = 今天各时段的用量之和。
     * <p>
     * 口径与扣库存一致（{@code PlanServiceImpl.parseDosage}）：写了用量但解析不出时按 1 份算。
     * 两侧若不一致，会出现「一天扣了 2 份、预警却按 1 份算」这种对不上的账。
     * 用量为空的行直接不计——它是「没说」，不是「吃 0 份」。
     */
    private BigDecimal sumDosageAtTime(List<MedicationPlan> plans) {
        BigDecimal total = BigDecimal.ZERO;
        for (MedicationPlan plan : plans) {
            String text = plan.getDosageAtTime();
            if (text == null || text.isBlank()) {
                continue;
            }
            BigDecimal amount = DosageAmountParser.parse(text);
            total = total.add(amount == null ? BigDecimal.ONE : amount);
        }
        return total;
    }

    /**
     * 这组药「平均每天吃多少」＝ Σ 每盒（今天这盒要吃的一份 ÷ 它的间隔天数）。
     * <p>
     * <b>为什么要按间隔摊薄</b>：一盒「两天吃一次、一次一片」的药，剩 10 片其实能吃 20 天。
     * 不摊薄就会按 1 片/天算成 10 天 —— 预警提前一倍时间喊「药快没了」。
     * 这正是「两天吃一次」接进来之后最容易漏掉的一处：日历不再天天有行，
     * 但消耗口径如果还照「有行那天吃多少＝每天吃多少」算，剩余天数就是错的。
     * <p>
     * 摊薄等于「把这顿的量平均到它要管的那 N 天上」，所以：
     * <ul>
     *   <li>每日型（间隔 1）＝ 原口径，一分不变；</li>
     *   <li>间隔型且今天有行 ＝ 该行用量 ÷ N；</li>
     *   <li>间隔型且今天没行（正是跳天的那天）＝ 这一盒今天不计 ——
     *       与原先「备着没排日历就不产生消耗」是同一条口径，不编一个消耗量出来。</li>
     * </ul>
     */
    private BigDecimal dailyConsumptionOf(List<UserMedicineBox> boxes, List<MedicationPlan> todayPlans) {
        BigDecimal byBox = BigDecimal.ZERO;
        boolean matchedAnyBox = false;
        for (UserMedicineBox box : boxes) {
            List<MedicationPlan> mine = new ArrayList<>();
            for (MedicationPlan plan : todayPlans) {
                if (box.getId() != null && box.getId().equals(plan.getBoxItemId())) {
                    mine.add(plan);
                }
            }
            BigDecimal perDose = sumDosageAtTime(mine);
            if (perDose.signum() <= 0) {
                continue;
            }
            matchedAnyBox = true;
            int interval = DrugBoxSlotParser.intervalDaysOf(box.getFrequency());
            byBox = byBox.add(interval <= 1
                    ? perDose
                    : perDose.divide(BigDecimal.valueOf(interval), 4, RoundingMode.HALF_UP));
        }
        if (!matchedAnyBox) {
            // 今天的行一条都没挂在本组任何一盒上（老数据历史上按药名排的行、或这组还没排进日历）。
            // 这时「行属于哪一盒」这个依据不存在，退回**整组求和**的老口径：
            // 看得见的用量宁可按它去报，也别因为归属不明就彻底沉默。
            // （今天是跳天、todayPlans 本身为空的情形也走这里 —— 求和结果同样是 0，
            //   上层照老规矩跳过，两条路都收敛到「不报」。）
            return sumDosageAtTime(todayPlans);
        }
        return byBox;
    }

    /**
     * 构建缺药预警DTO。
     * <p>
     * {@code dosage} 优先用药箱自己的；药箱没写（备用药的常态，该字段已改为非必填）时
     * 退到当天日历行上的用量 —— 那个值系统明明算得出来，不该在界面上留个空。
     * {@code frequency} 仍读药箱：它同样已是非必填，为空时前端不显示即可，
     * 不在这里按「今天排了几个时段」去编一句「每日两次」的话。
     */
    private MedicineShortageWarningDTO buildWarningDTO(UserMedicineBox box, BigDecimal remainingQuantity,
                                                       BigDecimal dailyConsumption,
                                                       int remainingDays, List<MedicationPlan> todayPlans) {
        // 获取药品名称
        String specification = "";

        DrugBase drug = null;
        if (box.getDrugId() != null && box.getDrugId() > 0) {
            try {
                drug = drugBaseMapper.selectById(box.getDrugId());
                if (drug != null) {
                    specification = drug.getSpecification() != null ? drug.getSpecification() : "";
                }
            } catch (Exception e) {
                logger.warn("查询药品信息失败 - drugId: {}", box.getDrugId());
            }
        }

        // 药名口径与药箱列表、日历、家属短信共用同一份（V16 起第三档读 drug_name 列，
        // 不再从备注里抠 `{AI药品:X}`）—— 各写一份的话，同一种药在四个地方会显示成四个名字。
        String drugName = DrugDisplayName.ofBox(
                box.getDrugName(),
                drug == null ? null : drug.getCommonName(),
                drug == null ? null : drug.getGenericName(),
                drug == null ? null : drug.getTradeName());
        // 确定预警级别
        //
        // 「剩余 0 天」不等于「已经用尽」：剩余天数这里是**向下取整**的，
        // 剩 2 片、一天吃 3 片就算成 0 天 —— 药还在柜子里躺着，说「已用尽」是假话。
        // 说成「今天就不够吃了」才是它真正的意思，也才是他要做的事（今天就得买）。
        // 「只够今天」留给正好剩一整天的量（1 天）那种情形：那时它说的是实话，
        // 而且比笼统一句「即将用尽」更让老人知道还剩多少。
        String warningLevel;
        String warningLevelDesc;
        if (remainingDays <= 0) {
            warningLevel = Severity.CRITICAL.getCode();
            warningLevelDesc = "今天的量都不够";
        } else if (remainingDays == 1) {
            warningLevel = Severity.URGENT.getCode();
            warningLevelDesc = "只够今天";
        } else if (remainingDays <= 3) {
            warningLevel = Severity.URGENT.getCode();
            warningLevelDesc = "药品即将用尽";
        } else {
            warningLevel = Severity.WARNING.getCode();
            warningLevelDesc = "药品余量不足";
        }

        return MedicineShortageWarningDTO.builder()
                .boxItemId(box.getId())
                .drugId(box.getDrugId())
                .drugName(drugName)
                .specification(specification)
                .dosage(displayDosage(box, todayPlans))
                .frequency(box.getFrequency())
                .remainingQuantity(remainingQuantity)
                .dailyConsumption(dailyConsumption.setScale(2, RoundingMode.HALF_UP))
                .remainingDays(remainingDays)
                .warningLevel(warningLevel)
                .warningLevelDesc(warningLevelDesc)
                .build();
    }

    /**
     * 预警列表里要显示的「每次用量」。
     * <p>
     * 药箱自己的用量优先；它为空时退到当天日历行上的用量。药箱的用量已改为非必填
     * （备用药本来就答不出用法），但「今天这顿吃多少」在日历上是写着的 ——
     * 与其在界面上留个空，不如把算得出来的值显示出来。
     */
    private String displayDosage(UserMedicineBox box, List<MedicationPlan> todayPlans) {
        if (box.getDosage() != null && !box.getDosage().isBlank()) {
            return box.getDosage();
        }
        for (MedicationPlan plan : todayPlans) {
            String text = plan.getDosageAtTime();
            if (text != null && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }
}
