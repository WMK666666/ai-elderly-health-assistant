-- V24: AI 调用用量日志（监控页的数据源）
--
-- 为什么必须建这张表：
--   在此之前系统**一次 token 都没记过**（全仓库 grep 不到 prompt_tokens）。
--   「一次语音查询花了多少 token / 多少钱」这个问题，谁都答不了。
--   actuator 只能看进程占用（线程、连接池、内存），看不到模型消耗 —— 而模型消耗才是真花钱的地方。
--
-- 为什么单独一张表而不是塞进 ai_conversation_log：
--   那张表存的是「对话内容」，一行 = 一次完整对话，用于事后回溯；
--   这张表存的是「调用计量」，一行 = 一次模型调用，用于聚合统计。
--   一次对话可能触发 1~3 次模型调用（工具链会多轮），塞在一起就统计不准了。
--
-- 为什么只留 7 天：
--   这是运维指标，不是业务记录。7 天足够看趋势和排查；更久的历史应该进监控系统，不该压在业务库里。
CREATE TABLE IF NOT EXISTS ai_usage_log
(
    id                BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id           BIGINT      NULL COMMENT '发起请求的用户ID；匿名或系统调用为空',
    entry             VARCHAR(32) NOT NULL COMMENT '入口：voice.command/voice.confirm/rag.ask/rag.stream/other',
    provider          VARCHAR(32) NOT NULL COMMENT '通道：deepseek/ollama；rule=规则层直接答（没调模型，token 为 0）',
    model             VARCHAR(64) NULL COMMENT '模型名，如 deepseek-chat / qwen2.5:7b',
    prompt_tokens     INT         NOT NULL DEFAULT 0 COMMENT '输入 token（含缓存命中部分）',
    cached_tokens     INT         NOT NULL DEFAULT 0 COMMENT '其中缓存命中的输入 token：DeepSeek 单价约为未命中的 1/10~1/50，不分开记会把费用高估好几倍',
    completion_tokens INT         NOT NULL DEFAULT 0 COMMENT '输出 token',
    total_tokens      INT         NOT NULL DEFAULT 0 COMMENT '输入+输出合计',
    latency_ms        INT         NOT NULL DEFAULT 0 COMMENT '本次模型调用耗时（毫秒）',
    success           TINYINT     NOT NULL DEFAULT 1 COMMENT '1=成功，0=失败',
    estimated         TINYINT     NOT NULL DEFAULT 0 COMMENT '1=token 由字数估算（流式响应拿不到 usage 时），页面上要与精确值区分显示',
    created_at        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间（写入时按北京时区显式赋值）',
    PRIMARY KEY (id),
    -- 监控页主查询：按时间倒序取最近 N 条 / 统计今天
    KEY idx_usage_created (created_at),
    KEY idx_usage_user_created (user_id, created_at),
    KEY idx_usage_provider_created (provider, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='AI 调用用量日志（监控页数据源，只保留 7 天）';
