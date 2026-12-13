package com.example.backend.model.dto.monitor;

import lombok.Data;

/**
 * 用量聚合的一行：同一「天 + 小时 + 入口 + 通道」的所有调用压成一条。
 * <p>
 * <b>为什么按小时分，而不是只按天：</b> 高峰/空闲价差一倍，而"是不是高峰"由<em>小时</em>决定。
 * 只按天聚合的话，一次发生在晚上 20:00 的调用会被算成高峰价，费用虚高一倍。
 * <p>
 * <b>为什么这里用 DTO 而不是 Map：</b> 列多（10 个）、全是数字，用 Map 时每个取值点都要写
 * 一次类型转换，还容易把 {@code BigDecimal} 当 {@code Long} 强转炸掉。
 */
@Data
public class UsageAggregateRow {

    /** yyyy-MM-dd，库里存的已是北京时间 */
    private String dayKey;

    /** 0–23，北京时间 */
    private Integer hourKey;

    private String entry;

    private String provider;

    /** 调用次数（含规则层直接作答的那些） */
    private Long cnt;

    private Long promptSum;

    private Long cachedSum;

    private Long completionSum;

    /** 失败次数 */
    private Long failCnt;

    /** token 由字数估算出来的行数 */
    private Long estCnt;
}
