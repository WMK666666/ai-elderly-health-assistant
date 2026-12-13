-- 官方余额快照：用来对账「我们估算的费用」和「官方真实扣费」。
--
-- 为什么要这张表：官方没有"按调用返回费用"的接口，但有一个 /user/balance。
-- 余额的减少量就是真实扣费 —— 这是唯一能和官网对上的口径，
-- 比"按价目表推算"可信，也顺带吸收了节假日档位、缓存命中判定这些我们猜不准的东西。
--
-- 为什么余额存 DECIMAL(12,4) 而不是 DOUBLE：钱不能用浮点。
-- 官方返回的是字符串（"2.78"），存成 DECIMAL 才能保证"减法之后还是分的整数倍"，不会出现 0.019999999。
--
-- 为什么只留 30 天：这张表一天 144 行（10 分钟一采），30 天约 4300 行；
-- 页面上最多看 24 小时窗口，留 30 天是为了偶尔回看"这个月到底花了多少"。
CREATE TABLE ai_balance_snapshot (
    id                 BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    currency           VARCHAR(8)    NOT NULL DEFAULT 'CNY' COMMENT '币种，官方目前只有 CNY',
    total_balance      DECIMAL(12,4) NOT NULL COMMENT '总余额（充值 + 赠送）',
    granted_balance    DECIMAL(12,4) NOT NULL DEFAULT 0 COMMENT '赠送余额',
    topped_up_balance  DECIMAL(12,4) NOT NULL DEFAULT 0 COMMENT '充值余额',
    created_at         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '采样时刻（北京时间，由应用赋值）',
    PRIMARY KEY (id),
    KEY idx_balance_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT ='DeepSeek 官方余额快照（10 分钟一次，用于费用对账）';
