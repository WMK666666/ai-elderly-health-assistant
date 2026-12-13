-- V21: 「补服」这道新结局 —— 代记痕迹 + 周报快照 + 通知的动作锚点
--
-- 背景（2026-09-25 少爷拍板「按方案改」）：
--   上一轮已经把老人端的销账口堵死了（过了 T+15 不许他自己补录），理由是
--   **服药时间是医嘱的一部分** —— 把 18:40 才吃下去的那顿记成"18:00 按时服用"，
--   家属看到的服药率就是假的。
--
--   但堵死之后露出的缺口是：老人**确实吃了**，家属打电话也问清了，却**无处可记** ——
--   这顿药只能永远挂在「漏服」上，周报里永远是一笔欠账。
--
--   所以加第三种结局 late_taken（补服）：老人确实吃了，但不是医嘱那一顿的时间，
--   由家属核实后代记，**单独一口桶，不进按时服药率**。
--   一句话区分 taken 与 late_taken：**看这笔记是谁在什么时候记的**，
--   不看老人到底几点吃的（那个问不出来）。
--
-- 这一版只加"存得下"的列，不开新表：三张表各补它缺的那一样。
--
-- ── 1) medication_log：说清「这笔记是谁替谁记的」 ──────────────────────────
-- 补服由家属动手，但发生的是老人身上的事；而老人自己按时记的那条路径一个字都不动。
-- 所以判据只有一列：confirmed_by IS NULL ⇒ 老人自己记的。
--   补服那条：status='late_taken'、confirmed_at=now()、confirmed_by=家属id、
--              confirmed_by_role='guardian'、note='家属确认老人已补服'
--   老人自记：confirmed_by IS NULL（与迁移前完全一样，不需要回填）
ALTER TABLE `medication_log`
    ADD COLUMN `confirmed_by` BIGINT NULL
        COMMENT '代记人（家属 sys_user.id）；NULL = 老人自己记的' AFTER `user_id`,
    ADD COLUMN `confirmed_by_role` VARCHAR(16) NULL
        COMMENT '代记人身份：elder / guardian；NULL = 老人自己记的' AFTER `confirmed_by`;

-- ── 2) medication_weekly_report：周报快照也要存得下补服数 ─────────────────
-- 这张表把每期周报的数字**落了库**（taken_count / missed_count / skipped_count）。
-- 不补这一列的话，补服数只能每次实时重算，而历史周报一旦被重算就会"变脸"——
-- 报表里最忌讳这个。
-- ⚠️ 它与 compliance_rate 的关系是**平行**的：补服既不进分子也不进分母。
ALTER TABLE `medication_weekly_report`
    ADD COLUMN `late_taken_count` INT NOT NULL DEFAULT 0
        COMMENT '补服次数（不计入按时服药率的分子与分母）' AFTER `missed_count`;

-- ── 3) sms_notification_log：通知要能指着「是哪一顿」 ──────────────────────
-- 家属端那颗「老人已经补服」按钮要长在家属收到的那条漏服通知上，所以这条通知
-- 必须自己知道该补哪一顿。原来只有 guardian_id / elder_id / content（一段中文），
-- 从文案里正则抠时刻和药名是不可行的 —— 文案一改就全崩。
--   方案 A（本版采用）：加两列锚点，发通知时一起写。以后所有告警（临期药、
--                      紧急事件）都能照此长动作，不用每次再想一遍锚点。
--   被否的 B：正则抠 content。  C：通知卡只放跳转、不给按钮（家属要多跳一次）。
ALTER TABLE `sms_notification_log`
    ADD COLUMN `ref_type` VARCHAR(16) NULL
        COMMENT '关联对象类型：plan（用药计划的一顿）/ reminder（一次性提醒）；NULL=无锚点' AFTER `sms_type`,
    ADD COLUMN `ref_id` BIGINT NULL
        COMMENT '关联对象主键（配合 ref_type 定位"是哪一顿"）' AFTER `ref_type`;
