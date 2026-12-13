-- V19: 老人定时提醒补齐「四声时间线」里缺的两声
--
-- 背景（2026-09-23 少爷定案）：一顿药/一件要提醒的事，系统只该在这四个时刻开口——
--   T-10 分钟「即将到服药时间」  → 此刻起才允许记「我完成了」（按钮与语音两条路共用）
--   T        「该吃药了」
--   T+10 分钟「再次提醒您服药」
--   T+15 分钟 仍未完成 → 老人端 + 家属端各一条「已超时」，之后不再反复弹；当天内仍可补记
--
-- 用药日历那条线（medication_plan）本来就有前三声，只是提前量写的是 15 分钟、
-- 超时写的是 10 分钟；而 elder_reminder 这条线<b>完全</b>没有「提前」这一声
-- （它只有到点一次 + 到点后 15 分钟催办一次 + 24 小时后过期），老人是到点那一刻才第一次听见。
--
-- 为什么另加两列而不是复用 notify_count：
--   notify_count 的语义是「已经推过几次」（0=未推 / 1=到点推过 / 2=催办过），
--   它同时被两段扫描和前端「这是催办吗」的判断（notifyCount>=2）用着。
--   把「提前那一声」也算进这个计数，老数据里 notify_count=1 的行会被当成
--   "提前已经发过了"，到点那一声就永远不响 —— 迁移过的库里全是这种行。
--   两列各管自己那一声，语义单一，也不会把历史状态改错。
--
-- 滚动到下一次时这两列必须归零（见 ElderReminderServiceImpl#rollToNextOccurrence / #advance）：
-- 不归零的话，一个「每天」的提醒第二次到点就再也不会有提前提醒和超时通知。
ALTER TABLE elder_reminder
    ADD COLUMN pre_notified TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '是否已发「到点前10分钟」的提前提醒（1=已发，避免重复推）' AFTER notify_count,
    ADD COLUMN overdue_notified TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '是否已发「到点后15分钟仍未完成」的超时通知（1=已发，只发一次）' AFTER pre_notified;
