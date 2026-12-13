package com.example.backend.service;

import com.example.backend.model.dto.ElderMedicationPlanDTO;
import com.example.backend.model.dto.ElderSummaryDTO;
import com.example.backend.model.dto.ExpiringDrugDTO;
import com.example.backend.model.dto.GuardianDashboardDTO;
import com.example.backend.model.dto.GuardianRelationRequest;
import com.example.backend.model.dto.GuardianSummaryDTO;
import com.example.backend.model.entity.GuardianElderRelation;

import java.util.List;

/**
 * 监护人服务接口
 */
public interface GuardianService {

    /**
     * 获取监护人仪表盘数据
     *
     * @param guardianId 监护人ID
     * @return 仪表盘数据
     */
    GuardianDashboardDTO getDashboard(Long guardianId);

    /**
     * 获取关联老人列表
     *
     * @param guardianId 监护人ID
     * @return 老人摘要列表
     */
    List<ElderSummaryDTO> getElderList(Long guardianId);

    /**
     * 老人端查询已绑定自己的家属列表
     *
     * @param elderId 老人ID
     * @return 家属摘要列表
     */
    List<GuardianSummaryDTO> getGuardianList(Long elderId);

    /**
     * 获取老人详细信息
     *
     * @param guardianId 监护人ID
     * @param elderId    老人ID
     * @return 老人摘要信息
     */
    ElderSummaryDTO getElderDetail(Long guardianId, Long elderId);

    /**
     * 检查监护人是否有权访问老人数据
     *
     * @param guardianId 监护人ID
     * @param elderId    老人ID
     * @return 是否有权限
     */
    boolean hasPermission(Long guardianId, Long elderId);

    /**
     * 绑定监护关系
     *
     * @param guardianId 监护人ID（从SecurityContext获取）
     * @param request 绑定请求
     * @return 监护关系
     */
    GuardianElderRelation bindRelation(Long guardianId, GuardianRelationRequest request);

    /**
     * 解绑监护关系
     *
     * @param guardianId 监护人ID
     * @param elderId    老人ID
     */
    void unbindRelation(Long guardianId, Long elderId);

    /**
     * 获取老人临期药品列表
     *
     * @param elderId 老人ID
     * @return 临期药品列表
     */
    List<ExpiringDrugDTO> getExpiringDrugs(Long elderId);

    /**
     * 获取老人今日用药计划详情
     *
     * @param elderId 老人ID
     * @return 用药计划详情
     */
    ElderMedicationPlanDTO getMedicationPlan(Long elderId);

    /**
     * 家属代记「补服」：老人过了这顿没记上、家属打电话问清了、由家属把这笔记下来。
     *
     * <p>这是老人端那句话「这顿药已经过了时候啦，请和家属确定」的<b>下一棒</b>。</p>
     *
     * <p>只会成功一次：状态从 {@code missed} 用条件更新改成 {@code late_taken}，
     * 第二下改到 0 行直接拒，库存也不会被扣第二笔。</p>
     *
     * @param guardianId 家属 id（来自登录态，不接受前端传）
     * @param elderId    这顿药属于哪位老人（归属校验）
     * @param planId     用药计划那一顿的 id
     */
    void confirmLateTaken(Long guardianId, Long elderId, Long planId);
}
