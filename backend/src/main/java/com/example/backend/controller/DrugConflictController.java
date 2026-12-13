package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.model.dto.DrugConflictRequest;
import com.example.backend.model.dto.DrugConflictResponse;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import com.example.backend.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * 药品冲突检测控制器
 * 提供药品冲突检测相关的REST API接口
 */
@RestController
@RequestMapping("/api/conflict")
@CrossOrigin(origins = "*")
public class DrugConflictController {

    private static final Logger logger = LoggerFactory.getLogger(DrugConflictController.class);

    @Autowired
    private DeepSeekService deepSeekService;

    @Autowired
    private UserMapper userMapper;

    /**
     * 获取当前认证用户的ID（数据库主键）
     */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new RuntimeException("用户未认证");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 当前用户的健康档案（过敏史/慢病史/身高体重/肾肝功能/孕期哺乳/烟酒）。
     * <p>
     * <b>为什么要在"只传药名"的那几条路径上补这一段（2026-09-27 修）</b>：
     * 规则式的过敏、慢病、肾功能、肝功能冲突（{@code DeepSeekServiceImpl.analyzeDrugConflicts}
     * 里那几段 {@code checkDrugXxxConflict}）<b>全靠请求体里带没带 profile 才跑</b>。
     * 在此之前，只有 {@link #checkWithUserProfile} 组了 profile，而前端真正调的是
     * {@code /check}、{@code /analyze}、{@code /quick-check-local} 三条 —— 都不带。
     * 结果就是：档案里写着「青霉素过敏」的老人，加一盒青霉素类的药时<b>一句警告都不会响</b>，
     * 而代码里那几段检查一直"看起来是接上了的"。
     * <p>
     * 收口在这里（而不是让前端改路由去调 {@code /check-with-profile}）的理由：
     * 判据只留一处，前端三处调用不用各自记住"要带档案"；以后再加档案字段也只改这一个地方。
     * <p>
     * 取不到当前用户（未登录/匿名）时返回 null，照旧按"没有档案"检测 —— 绝不能因为
     * 补档案这件事把原来能用的冲突检测弄挂。
     */
    private SysUser currentUserOrNull() {
        try {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication == null || !authentication.isAuthenticated()
                    || !(authentication.getPrincipal() instanceof Long)) {
                return null;
            }
            return userMapper.selectById((Long) authentication.getPrincipal());
        } catch (Exception e) {
            logger.warn("取当前用户档案失败，按无档案继续检测 - {}", e.getMessage());
            return null;
        }
    }

    /**
     * 把当前用户的档案填进请求体里。
     * <p>
     * 只填档案那几栏，不动调用方传进来的药名/保健品/饮料/食物——那些是他这次要查的东西。
     * 请求体是可写的（{@code @Data}），所以直接改它，不用另建一个对象再搬一遍字段
     *（搬一遍就要跟着 DTO 改，漏一个字段就是下一次"档案又没生效"）。
     */
    private void fillProfile(DrugConflictRequest request, SysUser user) {
        if (request == null || user == null) {
            return;
        }
        request.setAllergyHistory(user.getAllergyHistory());
        request.setChronicDiseases(user.getChronicDiseases());
        request.setGender(user.getGender());
        request.setAge(user.getAge());
        request.setHeight(user.getHeight());
        request.setWeight(user.getWeight());
        request.setKidneyFunction(user.getKidneyFunction());
        request.setLiverFunction(user.getLiverFunction());
        request.setIsPregnant(user.getIsPregnant());
        request.setIsBreastfeeding(user.getIsBreastfeeding());
        request.setIsSmoking(user.getIsSmoking());
        request.setIsDrinking(user.getIsDrinking());
    }

    /**
     * 按当前登录用户组一份"只带药名 + 他的健康档案"的请求。
     * 三条"只传药名"的路径都用它，口径只有这一处。
     */
    private DrugConflictRequest requestWithProfile(List<String> drugNames) {
        DrugConflictRequest request = DrugConflictRequest.builder()
                .drugNames(drugNames)
                .build();
        fillProfile(request, currentUserOrNull());
        return request;
    }

    /**
     * 检测多种药品之间的冲突
     *
     * @param drugNames 药品名称列表
     * @return 冲突检测报告
     */
    @PostMapping("/check")
    public ResponseResult<DrugConflictResponse> checkDrugConflicts(@RequestBody List<String> drugNames) {
        logger.info("收到药品冲突检测请求 - 药品列表: {}", drugNames);
            
        if (drugNames == null || drugNames.isEmpty()) {
            return ResponseResult.fail("药品列表不能为空");
        }

        // 补上当前老人的健康档案，规则式的过敏/慢病/肝肾冲突才跑得起来（见 currentUserOrNull）
        DrugConflictResponse result = deepSeekService.analyzeDrugConflicts(requestWithProfile(drugNames));
        return ResponseResult.success("冲突检测完成", result);
    }

    /**
     * 全面分析药品冲突（支持药品、保健品、饮料、食物）
     *
     * @param request 冲突检测请求
     * @return 完整的冲突检测报告
     */
    @PostMapping("/analyze")
    public ResponseResult<DrugConflictResponse> analyzeDrugConflicts(@RequestBody DrugConflictRequest request) {
        logger.info("收到全面药品冲突分析请求 - 药品: {}, 保健品: {}, 饮料: {}, 食物: {}", 
                request.getDrugNames(), 
                request.getSupplements(), 
                request.getBeverages(), 
                request.getFoods());
            
        if (request.getDrugNames() == null || request.getDrugNames().isEmpty()) {
            return ResponseResult.fail("药品列表不能为空");
        }

        // 前端这条请求体里只有药名/保健品/饮料/食物，档案一栏都没有 —— 在这里补齐，
        // 免得"用药安全检查"页只查了药与药，却漏掉了药与他这个人的过敏史/慢病
        fillProfile(request, currentUserOrNull());

        DrugConflictResponse result = deepSeekService.analyzeDrugConflicts(request);
        return ResponseResult.success("冲突分析完成", result);
    }

    /**
     * 快速检测两种药品之间的冲突
     *
     * @param drugA 药品A名称
     * @param drugB 药品B名称
     * @return 冲突检测结果
     */
    @GetMapping("/quick-check")
    public ResponseResult<DrugConflictResponse> quickCheckConflict(
            @RequestParam String drugA,
            @RequestParam String drugB) {
        logger.info("收到快速冲突检测请求 - 药品A: {}, 药品B: {}", drugA, drugB);
            
        if (drugA == null || drugA.trim().isEmpty() || drugB == null || drugB.trim().isEmpty()) {
            return ResponseResult.fail("药品名称不能为空");
        }

        DrugConflictResponse result =
                deepSeekService.analyzeDrugConflicts(requestWithProfile(List.of(drugA, drugB)));
        return ResponseResult.success("快速检测完成", result);
    }

    /**
     * 快速冲突检测（本地规则，不经过AI，适合自动检测场景）
     * 直接返回结果，不等待AI响应，适合新药入箱等自动触发场景
     *
     * @param drugNames 药品名称列表
     * @return 冲突检测报告（本地规则检测结果）
     */
    @PostMapping("/quick-check-local")
    public ResponseResult<DrugConflictResponse> quickCheckLocalConflicts(@RequestBody List<String> drugNames) {
        logger.info("收到快速本地冲突检测请求 - 药品列表: {}", drugNames);
            
        if (drugNames == null || drugNames.isEmpty()) {
            return ResponseResult.fail("药品列表不能为空");
        }

        // 直接使用本地规则检测，不调用AI。
        // ⚠️ 本地规则那条路同样只在带 profile 时才跑过敏/慢病/肝肾那几段，
        // 所以这里也必须补档案 —— 否则"新药入箱"这个最需要它的场景反而是空白（见 currentUserOrNull）。
        // 接口契约是"不经过AI、毫秒级返回"，所以走本地规则那个重载，不能拿 analyzeDrugConflicts 顶替
        DrugConflictRequest request = DrugConflictRequest.builder()
                .drugNames(drugNames)
                .detailed(false)
                .build();
        fillProfile(request, currentUserOrNull());

        DrugConflictResponse result = deepSeekService.quickCheckWithLocalRules(request);
        return ResponseResult.success("快速本地检测完成", result);
    }

    /**
     * 结合用户健康档案进行全面冲突检测
     * 根据当前登录用户自动获取身高体重、肾肝功能、孕期/哺乳期、吸烟饮酒等关键用药因素，进行药品冲突检测
     *
     * @param drugNames 药品名称列表
     * @return 冲突检测报告
     */
    @PostMapping("/check-with-profile")
    public ResponseResult<DrugConflictResponse> checkWithUserProfile(
            @RequestBody List<String> drugNames) {
        Long userId = getCurrentUserId();
        logger.info("收到结合健康档案的冲突检测请求 - 用户ID: {}, 药品列表: {}", userId, drugNames);

        if (drugNames == null || drugNames.isEmpty()) {
            return ResponseResult.fail("药品列表不能为空");
        }

        // userId 为数据库主键 id（由 SecurityContext 提供）
        SysUser user = userMapper.selectById(userId);

        if (user == null) {
            return ResponseResult.fail("用户不存在");
        }

        DrugConflictRequest request = DrugConflictRequest.builder()
                .drugNames(drugNames)
                .allergyHistory(user.getAllergyHistory())
                .chronicDiseases(user.getChronicDiseases())
                .gender(user.getGender())
                .age(user.getAge())
                .height(user.getHeight())
                .weight(user.getWeight())
                .kidneyFunction(user.getKidneyFunction())
                .liverFunction(user.getLiverFunction())
                .isPregnant(user.getIsPregnant())
                .isBreastfeeding(user.getIsBreastfeeding())
                .isSmoking(user.getIsSmoking())
                .isDrinking(user.getIsDrinking())
                .detailed(true)
                .includeAlternatives(true)
                .build();

        DrugConflictResponse result = deepSeekService.analyzeDrugConflicts(request);
        // 回填 BMI 供前端展示
        result.setBmi(calculateBmi(user.getHeight(), user.getWeight()));
        return ResponseResult.success("冲突检测完成", result);
    }

    /**
     * 计算 BMI（体重 kg / 身高 m²）
     */
    private BigDecimal calculateBmi(BigDecimal heightCm, BigDecimal weightKg) {
        if (heightCm == null || weightKg == null) {
            return null;
        }
        BigDecimal heightM = heightCm.divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        if (heightM.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        return weightKg.divide(heightM.multiply(heightM), 2, RoundingMode.HALF_UP);
    }
}

