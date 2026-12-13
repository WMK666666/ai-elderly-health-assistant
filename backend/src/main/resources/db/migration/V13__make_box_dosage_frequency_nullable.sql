-- V13: 药箱的「每次用量 / 服用频率」改为非必填
--
-- 为什么要放开（2026-09-18 定下的方向：药箱 = 库存，用法归用药日历）：
--   1) 这两个字段的取值本来就来自「怎么吃」，而怎么吃是用药日历的事 ——
--      「每天晚饭后一包」这句话里的时段与每次用量属于日历行
--      （medication_plan.time_slot + dosage_at_time），
--      药箱只需要回答「一共有多少、什么时候过期」。
--   2) 家里备的药（老人自己买来囤的）常常答不出用法：一盒创可贴、一瓶碘伏，
--      老人说不出「一次几片、一天几次」。原来 NOT NULL 逼着必须编一个值，
--      或者让 AI 直接拒绝写入 —— 而这类药的真实需求只是「记在药箱里、快过期提醒我」。
--   3) 医生开的药根本不该进药箱（配好的散装混药没有库存与有效期语义），
--      它直接进用药日历/提醒，用法的存放位置本来就不是药箱。
--
-- ⚠️ 放开之后，依赖这两个字段的旧逻辑必须一起改，否则会**静默失效**（不报错、只是功能没了）：
--   * 缺药预警原用「剩余量 ÷ (dosage × parseFrequency(frequency))」算剩余天数，
--     且两者任一为空就 return null 不预警 —— 已改为从用药日历反推每日消耗
--     （见 MedicineBoxServiceImpl.calculateShortageWarning）。
--   * AI 加药箱原把这两项当必填、缺一项就拒绝执行 —— 必填已收敛为「药名 + 总量」
--     （见 MedicineBoxDraft.REQUIRED）。
--   * 药箱列表显示：为空时界面不显示该行即可，不补默认值
--     （补了会让老人以为这盒药有用法，而系统其实不知道）。
ALTER TABLE user_medicine_box
    MODIFY COLUMN dosage    VARCHAR(50) NULL
        COMMENT '每次用量（可空＝老人没答上来；怎么吃以用药日历的 dosage_at_time 为准）',
    MODIFY COLUMN frequency VARCHAR(50) NULL
        COMMENT '服用频率（可空＝老人没答上来；怎么吃以用药日历的 time_slot 为准）';
