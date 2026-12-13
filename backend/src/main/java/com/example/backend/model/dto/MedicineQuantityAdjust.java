package com.example.backend.model.dto;

import java.math.BigDecimal;

/**
 * 改一盒药「还剩多少」的三种改法。
 * <p>
 * 三种说法在老人嘴里是三件不同的事，落到库里却是同一个字段，所以收敛成一个出口：
 * <ul>
 *   <li>{@code deduct} ——「掉了三片」：他知道掉了多少，但不一定知道还剩多少 → 由系统减；</li>
 *   <li>{@code set}   ——「我数了，还有 25 片」：他知道现在有多少 → 直接写；</li>
 *   <li>{@code clear} ——「我数不清还剩多少」：他两个都不知道 → 改成空（NULL）。</li>
 * </ul>
 * <b>为什么清空是"改成 NULL"而不是"改成 0"</b>：0 是「吃完了」（药箱里不再显示它），
 * 而他其实是"不知道"，药还在吃。NULL 在缺药预警那边的含义正是"算不出、不报"
 * （见 {@code MedicineBoxServiceImpl#calculateShortageWarning}），两个语义对得上。
 */
public record MedicineQuantityAdjust(String mode, BigDecimal amount) {

    /** 工具名：改数量这件事在工具清单里只有一个出口 */
    public static final String TOOL_NAME = "adjust_medicine_quantity";

    public static final String MODE_DEDUCT = "deduct";
    public static final String MODE_SET = "set";
    public static final String MODE_CLEAR = "clear";

    public static MedicineQuantityAdjust deduct(BigDecimal amount) {
        return new MedicineQuantityAdjust(MODE_DEDUCT, amount);
    }

    public static MedicineQuantityAdjust set(BigDecimal amount) {
        return new MedicineQuantityAdjust(MODE_SET, amount);
    }

    public static MedicineQuantityAdjust clear() {
        return new MedicineQuantityAdjust(MODE_CLEAR, null);
    }

    public boolean isDeduct() {
        return MODE_DEDUCT.equals(mode);
    }

    public boolean isSet() {
        return MODE_SET.equals(mode);
    }

    public boolean isClear() {
        return MODE_CLEAR.equals(mode);
    }
}
