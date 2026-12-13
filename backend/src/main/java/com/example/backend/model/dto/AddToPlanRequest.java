package com.example.backend.model.dto;

import lombok.Data;
import java.util.List;

/**
 * 添加药品到用药计划的请求DTO
 */
@Data
public class AddToPlanRequest {
    /**
     * 用户ID（雪花算法生成的ID）
     */
    private Long userId;

    /**
     * 药箱条目ID
     */
    private Long boxItemId;

    /**
     * 选择的时间段列表
     * 如：["morning", "evening"] 表示早上和晚上
     */
    private List<String> timeSlots;

    /**
     * 开始服药日期（yyyy-MM-dd）。
     * <p>
     * <b>2026-09-23 起这个字段才存在</b>：原先「从哪天吃到哪天」是在<b>加药进药箱</b>时问的，
     * 于是出现一种荒唐的状态 —— 老人只是把家里囤的药记进药箱，系统就替他说了
     * 「从今天吃到三个月后」。少爷把这栏挪到了<b>加入用药日历</b>这一步：
     * 药箱只回答"家里有没有这盒药"（可能只是备用），"打算从哪天吃到哪天"是排日程时才说的事。
     * <p>
     * 为空 = 老人没填 → 后端按"今天就吃这一顿"处理，之后由 0 点复制往下滚。
     */
    private String startDate;

    /**
     * 结束服药日期（yyyy-MM-dd）。
     * <p>
     * 为空 = 老人没填 → 不铺未来，只排开始那一天，之后由 0 点复制接着滚
     * （与「药箱里开始/结束日期为空 = 还没安排」同一口径）。
     */
    private String endDate;

    /**
     * 用药频率（「每日两次」「两天吃一次」…）。
     * <p>
     * <b>2026-09-24 起这个字段才存在</b>：原先在<b>加药进药箱</b>时填（而且是必填），
     * 现在和起止日期一样搬到了<b>加入用药日历</b>这一步 —— 药箱只回答"家里有没有这盒药"。
     * <p>
     * 为空 = 老人这次没说 → 后端保持药箱里的原值不动（不是清空）；
     * 非空则写回药箱，并且<b>必须在铺日历行之前写回</b>：它是"隔几天吃一次"的判据，
     * 也是 0 点复制、缺药预警、家属周报共用的那一列。
     */
    private String frequency;

    /**
     * 每次用量（「1片」「0.5袋」）。
     * <p>
     * 为空 = 这次没说 → 保持原值。日历行上的"每次几片"与库存扣减都按它算。
     */
    private String dosage;
}
