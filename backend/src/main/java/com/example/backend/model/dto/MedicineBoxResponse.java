package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * 药箱列表响应 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MedicineBoxResponse {

    /**
     * 药箱条目ID
     */
    private Long boxItemId;

    /**
     * 药品ID
     */
    private Long drugId;

    /**
     * 药品显示名称（优先显示俗名，俗名为空时显示通用名）
     */
    private String drugName;

    /**
     * 通用名（化学名）
     */
    private String genericName;

    /**
     * 商品名
     */
    private String tradeName;

    /**
     * 俗名/别名
     */
    private String commonName;

    /**
     * 药品规格
     */
    private String specification;

    /**
     * 每次用量
     */
    private String dosage;

    /**
     * 服用频率
     */
    private String frequency;

    /**
     * 这盒药一天吃<b>哪几顿</b>，逗号分隔（{@code morning,noon,evening,before_bed}）。
     *
     * <p>与 {@link #frequency} 是"同一次问出来"的两半：几顿 + 哪几顿。
     * 「一天两次」可能是早上+晚上，也可能是中午+晚上，得老人自己定一次。
     *
     * <p><b>空 = 还没人问过他哪几顿</b>（老数据都是空）。前端「加入用药日历」弹窗按它预填
     * 上次勾的时段；空则维持原来的空勾选。
     */
    private String timeSlots;

    /**
     * 开始日期
     */
    private String startDate;

    /**
     * 结束日期
     */
    private String endDate;

    /**
     * 药品有效期
     */
    private String expiryDate;

    /**
     * 总数量
     */
    private BigDecimal totalQuantity;

    /**
     * 剩余数量
     */
    private BigDecimal remainingQuantity;

    /**
     * 备注
     */
    private String note;

    /**
     * 状态
     */
    private String status;

    /**
     * 创建时间
     */
    private String createdAt;
}
