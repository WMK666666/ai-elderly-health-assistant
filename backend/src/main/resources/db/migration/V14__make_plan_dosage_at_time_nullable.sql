-- V14: 用药日历的「这顿吃多少」改为可空
--
-- 为什么（V13 的必然下一步）：
--   V13 把用法从药箱挪到了用药日历（药箱只管库存），而日历行的 dosage_at_time
--   原先是从药箱的 dosage 抄过来的（PlanServiceImpl 里 plan.setDosageAtTime(boxItem.getDosage())）。
--   药箱一可空，这条抄写就抄回一个 NULL —— 而列还是 NOT NULL，
--   于是**整条「加药并排计划」的事务回滚**：老人说完「一天两次」，
--   药没进药箱、提醒也没排上，只收到一句「我处理时出了点问题」。
--   代码对了、库没改，就是这种静默失败（只有真写一次才发现）。
--
-- 留空 = 不知道，刻意不补默认值（与 V13 同一条原则）：
--   * 扣库存：用量解析不出时按 1 份兜底（PlanServiceImpl.parseDosage 已有该兜底），
--     空值不会把库存一次扣成负数；
--   * 缺药预警：用量为空的行不计入「每日消耗」（MedicineBoxServiceImpl.sumDosageAtTime），
--     宁可不预警也不报假警报 —— 假警报会让老人白跑一趟药店；
--   * 界面：为空就不显示「用量：」那一行（前端已判空），不编一个「一次 1 份」骗他。
ALTER TABLE medication_plan
    MODIFY COLUMN dosage_at_time VARCHAR(50) NULL
        COMMENT '该时段用量（可空＝老人没说；扣库存与缺药预警按"未知"处理，不补默认值）';
