package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 药品搜索响应DTO
 * 包含匹配度信息，用于智能搜索功能
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DrugSearchResponse {

    /**
     * 药品ID
     */
    private Long id;

    /**
     * 药品名称（通用名）
     */
    private String drugName;

    /**
     * 规格
     */
    private String specification;

    /**
     * 生产厂家
     */
    private String manufacturer;

    /**
     * 商品名
     */
    private String tradeName;

    /**
     * 俗名/别名。
     * <p>
     * <b>为什么要带它出来</b>（2026-09-21，#42）：界面上给老人看的是<b>俗名</b>
     * （药箱列表、日历、详情都是俗名优先），而语音回话从前只拿得到通用名与商品名，
     * 于是同一盒药「屏幕上叫三九感冒灵、耳朵里听到感冒灵颗粒」。
     * 药名口径统一在 {@link com.example.backend.common.util.DrugDisplayName}，
     * 这里把俗名一并查出来，AI 那边才可能和屏幕念同一个名字。
     */
    private String commonName;

    /**
     * 药品类别
     */
    private String category;

    /**
     * 匹配度（0-1）
     */
    private Double matchScore;

    /**
     * 匹配类型：exact（精确匹配）、fuzzy（模糊匹配）、category（类别匹配）、ai（AI识别）
     */
    private String matchType;
}
