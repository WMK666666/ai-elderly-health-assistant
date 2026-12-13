-- V22: 提醒线「逐次流水账」—— 让「这周响了 5 次、他点了 3 次」算得出来
--
-- 背景（2026-09-25 少爷拍板「方案 A」，见 output/周报与一周记录-两线分开-方案.md §二）：
--   两条线都要能算「医嘱执行情况」，但提醒线**算不出来**，卡在两条硬约束上：
--     ① elder_reminder 的 repeat_type=daily 是**一整段疗程的一行**：到点后 remind_at 滚到
--        下一次，本行**不会因为某一天确认或漏掉而终结** ⇒ 逐次完成情况**被覆盖**、没有留痕。
--     ② reminder_log 表**是空的**，而且它的语义是「提醒**发出去了**」（status=sent），
--        不是「老人**完成了**」—— 拿它算完成率是答非所问。
--   所以现在只有「这整条提醒最终 已完成/已取消/已过期」，没有逐次的账。
--
--   方案 A = 给提醒配一本流水账：**每一次响过、并有了结果的提醒记一行**。
--
-- ⚠️ 为什么必须落表、不能实时推：一条 daily 提醒一年响 365 次，而表里只留最后那一次；
--    「上周完成了几次」在覆盖之后就再也推不出来了。这不是性能问题，是**信息已经丢了**。
--
-- ⚠️ 与 medication_log 的分工（两线分开的口径）：
--    medication_log 记的是**用药日历**那一顿（medication_plan）；
--    本表记的是**用药提醒**那一次（elder_reminder）。两条线都在算医嘱执行情况，
--    只是载体不同 —— 医生开的「一包混搭药」进不了药箱、只能走提醒线（少爷 2026-09-25 纠正）。
--
-- ⚠️ 分母口径（少爷已定）：**只有"到过点"的才进分母** ——
--    日历线 = 过了 T+15 的那一顿；提醒线 = 本表里已有结果行的那一次。
--    分子 = 真正完成的（outcome='done'）。**家属补录不进分子**（补服不进分子、进分母）。
--
-- 写入点两处（都在 ElderReminderServiceImpl，一处都不许漏）：
--   ① 老人确认完成（到点窗按钮 / 语音「我完成了」）→ 两者都收在 markDone，写 outcome='done'
--   ② 超时判漏（T+15，notifyOverdue 通知家属那一刻）→ 写 outcome='missed'
--   ⚠️ 写入点必须**只此两处**：两处各写一份判据，迟早一处记 done 一处记 missed。
--
-- ⚠️ 幂等靠唯一键 uk_reminder_occurrence，不靠应用层判断：
--    超时扫描**每分钟跑一次**（processDueReminders），而"已通知家属"那个标记
--    （overdue_notified）与这次插入不在同一个事务里，中间崩一次就会重复插入。
--    唯一键让重复插入变成"改 0 行"，比在代码里查一遍更可靠（apply 时用 INSERT IGNORE 语义）。

CREATE TABLE IF NOT EXISTS `elder_reminder_occurrence`
(
    -- id 用 AUTO_INCREMENT 与其余表一致（BaseEntity 的 @TableId 是 IdType.AUTO）
    id                BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    reminder_id       BIGINT      NOT NULL COMMENT 'elder_reminder 主键：这是哪一条提醒',
    user_id           BIGINT      NOT NULL COMMENT '老人 user_id（冗余：按人按周统计时免联表）',
    due_at            DATETIME    NOT NULL COMMENT '这一次的应响时刻 —— 留痕的核心，逐次不再被覆盖',
    outcome           VARCHAR(16) NOT NULL COMMENT '这次的结果：done=老人确认完成，missed=超时判漏（已通知家属）',
    confirmed_by      BIGINT      NULL COMMENT '确认人 user_id；NULL = 老人自己',
    confirmed_by_role VARCHAR(16) NULL COMMENT '确认人身份：elder / guardian；NULL = 老人自己',
    confirmed_at      DATETIME    NOT NULL COMMENT '确认/判定的时刻（done=他点的那一下，missed=判漏那一刻）',
    created_at        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    -- 与 BaseEntity 对齐（@TableLogic 会往查询里加 deleted = 0，没有这列会直接报错）
    deleted           TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=未删除，1=已删除',
    PRIMARY KEY (id),
    -- 同一条提醒的同一个应响时刻只能有一行：这就是幂等闸（超时扫描每分钟一次）
    UNIQUE KEY `uk_reminder_occurrence` (`reminder_id`, `due_at`),
    -- 周报按「某人 + 某一周」算完成率走这一条
    KEY `idx_occurrence_user_due` (`user_id`, `due_at`),
    -- 按结果筛（算分子）走这一条
    KEY `idx_occurrence_outcome` (`outcome`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='用药提醒的逐次留痕（一次响过的提醒一行；方案 A）';
