package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * DeepSeek 官方余额快照。
 * <p>
 * 一行 = 某一刻从 {@code /user/balance} 读到的一组数字。
 * 相邻快照的差就是这段时间的真实扣费 —— 比"按价目表推算"准，
 * 因为它天然包含了节假日档位、缓存命中判定这些我们猜不准的规则。
 * <p>
 * 金额一律用 {@link BigDecimal}：官方返回的是字符串 {@code "2.78"}，
 * 用 double 减两次就会出现 {@code 0.019999999}，页面上显示的偏差率会莫名其妙。
 */
@Data
@TableName("ai_balance_snapshot")
public class AiBalanceSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String currency;

    /** 总余额（充值 + 赠送） */
    private BigDecimal totalBalance;

    /** 赠送余额 —— 官方优先扣这部分，所以"看起来扣了多少"要看它有没有动 */
    private BigDecimal grantedBalance;

    /** 充值余额 */
    private BigDecimal toppedUpBalance;

    /** 采样时刻（北京时间，由应用赋值，不交给数据库默认值） */
    private LocalDateTime createdAt;
}
