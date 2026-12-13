-- V15: 老人定时提醒支持「每天重复」
--
-- 为什么必须加：V10 建表时只会表达「某一绝对时刻提醒一次」，而医生开的药是**疗程**
-- （「每天晚饭后一包，先吃一周」）。老人说「每天」，系统却只排到今天，第二天就不响了 ——
-- 他会以为系统坏了。而 medication_plan 那条链路又不能复用（它每天 0 点复制次日计划，
-- 塞一次性提醒进去会被当作计划复制，语义互相污染，见 V10 顶部说明）。
--
-- 表达方式：**一行 = 一个疗程**，到点后把 remind_at 往前滚一天（实现见
-- ElderReminderServiceImpl#settleRepeating）。不预生成 N 行，原因有三：
--   1) 「长期吃」预生成不出来（要么排 365 行，要么只能排一天）；
--   2) 老人说「不用提醒我了」时要一次停掉整个疗程，N 行得批量改；而 AI 按内容匹配
--      取消提醒时（cancelReminder）会把 N 行同时命中 → 只能反问老人选哪一条；
--   3) 老人端「接下来有什么事」会被同一句话刷屏。
-- 代价：丢掉「哪一天吃没吃」的流水。已确认场景1 不进依从性统计与家属周报，
-- 所以这份流水暂时没人要；将来若要统计，需要另建流水表（不是改本表）。
ALTER TABLE elder_reminder
    ADD COLUMN repeat_type  VARCHAR(20) NOT NULL DEFAULT 'none'
        COMMENT '重复方式：none=只提醒一次，daily=每天同一时刻' AFTER status,
    ADD COLUMN repeat_until DATETIME NULL
        COMMENT '最后一次应响的时刻（含），由疗程天数算出；NULL=一直重复、没有结束日' AFTER repeat_type;
