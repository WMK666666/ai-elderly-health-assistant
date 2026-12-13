-- V10: 老人定时提醒表
--
-- 为什么要单独建一张表，而不是给 medication_plan 加字段：
-- 1) medication_plan 是「时段制」——只有 plan_date(日期) + time_slot(上午/中午/晚上/睡前四选一)，
--    且 ProgressiveReminderServiceImpl 把时段硬编码映射到 08:00/12:00/18:00/21:00 四个时刻，
--    结构上表达不了「1 小时后提醒我」这种任意时间点；
-- 2) medication_plan 有「每天 0 点按前一天复制生成次日计划」的逻辑，
--    往里塞一次性提醒会被当作计划复制到第二天，语义互相污染；
-- 3) 提醒不该只服务于吃药——「提醒我喝水」「提醒我下午三点去复查」都是同一类需求，
--    用通用提醒表承载更自然。
CREATE TABLE IF NOT EXISTS elder_reminder
(
    id                 BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    user_id            BIGINT       NOT NULL COMMENT '老人用户ID（sys_user 主键）',
    remind_at          DATETIME     NOT NULL COMMENT '提醒时刻（绝对时间，本表存在的核心意义）',
    content            VARCHAR(200) NOT NULL COMMENT '提醒内容，如「吃降压药」「喝水」',
    source             VARCHAR(20)  NOT NULL DEFAULT 'MANUAL' COMMENT '来源：AI=语音创建，MANUAL=界面创建',
    status             VARCHAR(20)  NOT NULL DEFAULT 'pending' COMMENT '状态：pending=待提醒，done=已完成，cancelled=已取消，expired=已过期',
    drug_name          VARCHAR(100) NULL COMMENT '关联药品名（与吃药有关时记录，可空）',
    raw_utterance      VARCHAR(500) NULL COMMENT '老人原话（ASR 转写结果），用于审计与识别纠错',
    ai_conversation_id BIGINT       NULL COMMENT '创建它的 AI 对话记录ID，便于溯源「这句话是怎么变成这条提醒的」',
    done_at            DATETIME     NULL COMMENT '完成/取消时间',
    notify_count       INT          NOT NULL DEFAULT 0 COMMENT '已推送次数：0=未推，1=到时已推，2=未确认已追加催办',
    last_notify_at     DATETIME     NULL COMMENT '最后一次推送时间',
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted            TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=未删除，1=已删除',
    PRIMARY KEY (id),
    -- 每分钟扫描器的主查询：WHERE status='pending' AND remind_at <= now AND deleted=0
    KEY idx_reminder_due (status, remind_at),
    -- 老人端「我今天有什么提醒」按人按时间查
    KEY idx_reminder_user_time (user_id, remind_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='老人定时提醒（支持任意绝对时间点）';
