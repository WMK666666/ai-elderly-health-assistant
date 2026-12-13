package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.dto.AcknowledgeAlertsRequest;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.dto.UpdateMedicineRequest;
import com.example.backend.service.AlertAckService;
import com.example.backend.service.MedicineBoxService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import java.util.List;

/**
 * 药品管理控制器
 * 所有接口通过JWT认证获取当前用户ID，不接受前端传入userId参数
 */
@RestController
@RequestMapping("/api/v1")
public class MedicineController {

    private final MedicineBoxService medicineBoxService;
    private final AlertAckService alertAckService;

    @Autowired
    public MedicineController(MedicineBoxService medicineBoxService,
                              AlertAckService alertAckService) {
        this.medicineBoxService = medicineBoxService;
        this.alertAckService = alertAckService;
    }

    /**
     * 获取当前认证用户的ID
     */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new RuntimeException("用户未认证");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 添加药品到药箱
     * POST /api/v1/box
     */
    @PostMapping("/box")
    public ResponseResult<Void> addMedicineToBox(@Valid @RequestBody AddMedicineRequest request) {
        Long userId = getCurrentUserId();
        medicineBoxService.addMedicineToBox(userId, request);
        return ResponseResult.success("添加成功", null);
    }

    /**
     * 获取药箱列表
     * GET /api/v1/box/list?status=active
     *
     * @param status 状态过滤：active（默认）/ stopped / all
     * @return 药箱列表
     */
    @GetMapping("/box/list")
    public ResponseResult<List<MedicineBoxResponse>> getMedicineBoxList(
            @RequestParam(required = false) String status) {
        Long userId = getCurrentUserId();
        List<MedicineBoxResponse> boxList = medicineBoxService.getMedicineBoxList(userId, status);
        return ResponseResult.success("success", boxList);
    }

    /**
     * 搜索药箱中药品
     * GET /api/v1/box/search?keyword=硝苯地平&status=active
     *
     * @param keyword 搜索关键词，支持模糊匹配药品名称、用量或备注
     * @param status 状态过滤：active（默认）/ stopped / all
     * @return 匹配的药箱条目列表
     */
    @GetMapping("/box/search")
    public ResponseResult<List<MedicineBoxResponse>> searchMedicineBox(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status) {
        Long userId = getCurrentUserId();
        List<MedicineBoxResponse> searchResults = medicineBoxService.searchMedicineBox(userId, keyword, status);
        return ResponseResult.success("success", searchResults);
    }

    /**
     * 修改药箱条目
     * PUT /api/v1/box/{id}
     *
     * @param id      药箱条目ID
     * @param request 更新请求（支持部分字段更新）
     * @return 操作结果
     */
    @PutMapping("/box/{id}")
    public ResponseResult<Void> updateMedicineBoxEntry(
            @PathVariable Long id,
            @Valid @RequestBody UpdateMedicineRequest request) {
        Long userId = getCurrentUserId();
        medicineBoxService.updateMedicineBoxEntry(userId, id, request);
        return ResponseResult.success("修改成功", null);
    }

    /**
     * 删除药箱条目
     * DELETE /api/v1/box/{id}
     *
     * @param id      药箱条目ID
     * @return 操作结果
     */
    @DeleteMapping("/box/{id}")
    public ResponseResult<Void> deleteMedicineBoxEntry(@PathVariable Long id) {
        Long userId = getCurrentUserId();
        medicineBoxService.deleteMedicineBoxEntry(userId, id);
        return ResponseResult.success("已移除", null);
    }

    /**
     * 更新药箱条目状态（部分更新）
     * PATCH /api/v1/box/{id}
     *
     * @param id      药箱条目ID
     * @param request 更新请求（支持部分字段更新）
     * @return 操作结果
     */
    @PatchMapping("/box/{id}")
    public ResponseResult<Void> updateMedicineBoxEntryStatus(
            @PathVariable Long id,
            @Valid @RequestBody UpdateMedicineRequest request) {
        Long userId = getCurrentUserId();
        medicineBoxService.updateMedicineBoxEntry(userId, id, request);
        return ResponseResult.success("修改成功", null);
    }

    /**
     * 获取今日已过期的药品列表
     * GET /api/v1/box/expired/today
     *
     * <p>注意：过期药<b>留在药箱里看得见</b>（不再有凌晨任务把它悄悄改状态藏起来），
     * 所以这里返回的是「有效期已过、且还没被老人处理掉」的那几盒。
     *
     * @return 今日已过期、仍在药箱里的药品列表
     */
    @GetMapping("/box/expired/today")
    public ResponseResult<List<MedicineBoxResponse>> getTodayExpiredMedicines() {
        Long userId = getCurrentUserId();
        List<MedicineBoxResponse> expiredList = medicineBoxService.getTodayExpiredMedicines(userId);
        return ResponseResult.success("success", expiredList);
    }

    /**
     * 获取缺药预警列表
     * GET /api/v1/box/shortage-warnings
     *
     * 基于服用频率、每次剂量和剩余药量计算剩余天数，
     * 返回剩余天数小于7天的活跃药品预警
     *
     * @return 缺药预警列表，按剩余天数升序排列
     */
    @GetMapping("/box/shortage-warnings")
    public ResponseResult<List<MedicineShortageWarningDTO>> getShortageWarnings() {
        Long userId = getCurrentUserId();
        List<MedicineShortageWarningDTO> warnings = medicineBoxService.getShortageWarnings(userId);
        return ResponseResult.success("success", warnings);
    }

    /**
     * 查询今天已经回应过的过期/缺药提醒
     * GET /api/v1/box/alerts/acknowledged
     *
     * <p>老人端打开时先查这个，才知道哪几条今天不该再弹、不该再念——
     * 否则他点过「我知道了」之后一刷新，同一句提醒又念一遍。
     *
     * @return 今天已知晓的提醒键（含「*」表示整组已回应）
     */
    @GetMapping("/box/alerts/acknowledged")
    public ResponseResult<List<String>> getAcknowledgedAlerts() {
        Long userId = getCurrentUserId();
        return ResponseResult.success("success", List.copyOf(alertAckService.acknowledged(userId)));
    }

    /**
     * 记下老人已回应今天的过期/缺药提醒（前端点「我知道了」走这里）
     * POST /api/v1/box/alerts/acknowledge
     *
     * <p>只记「今天不再念」，<b>不碰任何药品数据</b>：药照旧在药箱里，
     * 缺药预警也照旧算——明天想起来了还会提醒他。
     *
     * @param request keys 传 ["*"] 表示整组已知晓；也可以只传某几条
     * @return 记完之后今天已知晓的键
     */
    @PostMapping("/box/alerts/acknowledge")
    public ResponseResult<List<String>> acknowledgeAlerts(@RequestBody AcknowledgeAlertsRequest request) {
        Long userId = getCurrentUserId();
        alertAckService.acknowledge(userId, request.getKeys());
        return ResponseResult.success("success", List.copyOf(alertAckService.acknowledged(userId)));
    }
}
