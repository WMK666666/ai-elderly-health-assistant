-- V18: 老人定时提醒支持「每 N 天一次」
--
-- 为什么必须加：V15 只做了「每天重复」，而医生的嘱托里还有「两天吃一次」「三天吃一次」
-- 这种间隔吃法（与药箱下拉框同一批定案：除 每日一~四次 / 睡前 之外，只认这两种间隔）。
-- 老人照着医嘱说「两天提醒我吃一次降压药」，系统却排成了每天响 ——
-- 他会在不该吃药的那天被叫去吃药，这比漏提醒更糟。
--
-- 表达方式沿用 V15 的「一行 = 一个疗程」：repeat_type 加一个 interval 值，
-- 间隔天数另存一列（不把数字塞进 repeat_type 拼成 interval_3 ——
-- 那样每一处按 repeat_type 查询的 SQL 都得改成前缀匹配，迟早漏一处）。
-- 滚动态不需要「锚点」列：remind_at 恒指向还没响过的那一次，每次只按 N 的整数倍往前挪，
-- 相位天然锁在创建那一刻（见 ElderReminderServiceImpl#advance）。
ALTER TABLE elder_reminder
    MODIFY COLUMN repeat_type VARCHAR(20) NOT NULL DEFAULT 'none'
        COMMENT '重复方式：none=只提醒一次，daily=每天同一时刻，interval=每 N 天同一时刻（N 见 interval_days）',
    ADD COLUMN interval_days TINYINT UNSIGNED NULL DEFAULT NULL
        COMMENT '每 N 天一次的间隔天数；仅 repeat_type=interval 时有意义，其余一律 NULL' AFTER repeat_type;
