-- V20: 药箱记住「哪几顿」—— 时段的真源
--
-- 背景（2026-09-24 少爷拍板）：老人（或家属）说「一天两次」，只说了"几顿"，
-- 没说"哪两顿" —— 可能是早上+晚上，也可能是中午+晚上，得让他选一次。
-- 选完这件事**必须被记住**，否则两条路都会丢：
--   · 前端「加入用药日历」弹窗：日期/频率/用量三样都预填，只有时段是空的
--     （AddToPlanModal.js 里 useState([])），下次进来要重新勾；
--   · 语音排完疗程后：老人哪天改一次吃法，代码会按 frequency 重新推
--     （inferTimeSlots("每日两次") → 早上+晚上），他选的「中午+晚上」被**悄悄改掉**。
--
-- 为什么存字符串、不另开关联表：
--   一顿最多四个时段，取值只有 morning/noon/evening/before_bed 四个词，逗号分隔就够。
--   开表要多一次 JOIN、要管级联删，而这里只回答「这盒药一天哪几顿」一个问题。
--   与同表其它"这盒药怎么吃"的列（dosage / frequency）放在一起，
--   读者一眼能看出"怎么吃"的几样是齐的。
--
-- 空（NULL）= 还没人问过他"哪几顿"（迁移前的老数据全是这种）
--   ⇒ 行为与迁移前**完全一样**：继续按 frequency 推断（DrugBoxSlotParser.inferTimeSlots）。
--   所以**不需要回填**，也不需要对老数据做任何处理。
ALTER TABLE user_medicine_box
    ADD COLUMN time_slots VARCHAR(64) NULL
        COMMENT '这盒药一天吃哪几顿，逗号分隔（morning,noon,evening,before_bed）；空=没问过，按频率推'
        AFTER frequency;
