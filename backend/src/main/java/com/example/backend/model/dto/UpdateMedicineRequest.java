package com.example.backend.model.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 修改药箱条目请求DTO
 * 所有字段均为可选，支持部分字段更新
 */
@Data
public class UpdateMedicineRequest {

    /**
     * 这一盒药叫什么（最长200字符）。
     * <p>
     * <b>什么时候要传</b>：只用于"药品库里没有这药"的行（{@code drug_id} 为空）——
     * 那类行的名字就存在 {@code user_medicine_box.drug_name} 这一列里。
     * 家属在编辑弹窗里把备注改了/清了，名字不能跟着丢，所以改名和改备注是两条互不干扰的路。
     * <p>
     * 有 {@code drug_id} 的行<b>不必传</b>：它的名字以 {@code drug_base} 为准
     * （口径见 {@link com.example.backend.common.util.DrugDisplayName}），
     * 传了反而会让同一件药出现两个名字。
     */
    private String drugName;

    /**
     * 每次用量（如"1片""5ml"）
     */
    private String dosage;

    /**
     * 服用频率（如"每日两次""睡前"）
     */
    private String frequency;

    /**
     * 开始服用日期（yyyy-MM-dd）
     */
    private String startDate;

    /**
     * 预计结束日期（yyyy-MM-dd）
     */
    private String endDate;

    /**
     * 药品有效期（yyyy-MM-dd）
     */
    private String expiryDate;

    /**
     * 总数量（如30片、60片）
     */
    private BigDecimal totalQuantity;

    /**
     * 剩余数量
     */
    private BigDecimal remainingQuantity;

    /**
     * 备注说明（最长500字符）
     */
    private String note;

    /**
     * 状态：active（使用中）/ stopped（已停用）
     */
    private String status;
}
