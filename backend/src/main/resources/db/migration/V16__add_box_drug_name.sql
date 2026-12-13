-- V16：给「药箱那一行」补上名字（#42 药名真源统一）
--
-- 背景（为什么要加这一列）
--   原先「这盒药叫什么」没有一处专门存，只能靠 drug_id 去 drug_base 现查；而语音加进来的药
--   经常查不到药（老人说的名字药品库里没有），于是名字被塞进备注里写成一段机器标记
--   `{AI药品:小柴胡颗粒}老人说买了1盒…`。后果：
--     · 详情页「备注」栏把这串机器字原样显示给老人；
--     · 名字和备注共用一格，改备注就等于把药名改掉/删掉；
--     · 「有没有这盒药」的查重要在备注里做字符串匹配；
--     · 取名字的写法散在 8 处、优先级各不相同（详见 DrugDisplayName 的类注释）。
--
-- 本次只做两件事，**不改任何取名优先级**（优先级统一是代码里的事）：
--   ① 给 user_medicine_box 加 drug_name 一列，把备注里的机器标记搬进来；
--   ② 把备注里那段机器标记删掉，让备注回归"人话"。
--
-- 口径约定：**有 drug_id 的行 drug_name 留空**（名字以药品库为准，走 DrugDisplayName 的
-- 俗名→通用名→商品名）。只有"药品库里没有这药"的行才用 drug_name 存名字 ——
-- 这样同一件药不会因为入箱路径不同而出现两个名字。
--
-- 幂等性：Flyway 的迁移只跑一次，这里的 WHERE 条件同时保证「只动该动的行」。

-- ① 加列
ALTER TABLE user_medicine_box
    ADD COLUMN drug_name VARCHAR(200) NULL
        COMMENT '这一盒药叫什么。仅在药品库里查不到（drug_id 为空）时使用；有 drug_id 时留空，名字以 drug_base 为准'
        AFTER drug_id;

-- ② 把备注里的机器标记抠出来，搬进新列
--    （表达式与 UserMedicineBoxMapper.xml 里原先那份保持一致，确保搬过来的字一模一样）
UPDATE user_medicine_box
SET drug_name = TRIM(SUBSTRING(note,
        LOCATE('{AI药品:', note) + 6,
        LOCATE('}', note, LOCATE('{AI药品:', note)) - LOCATE('{AI药品:', note) - 6))
WHERE drug_name IS NULL
  AND note LIKE '%{AI药品:%}'
  AND LOCATE('}', note, LOCATE('{AI药品:', note)) > LOCATE('{AI药品:', note) + 6;

-- ③ 删掉备注里的机器标记，备注回归"人话"
--    机器标记原来是拼在备注最前面的，但这里按"任意位置"处理，免得以后有别的写法漏掉。
--    WHERE 里的 `LOCATE('}', …) > 0` 是必须的：找不到右花括号时 LOCATE 返回 0，
--    那样 SUBSTRING 会退化成"从 1 到末尾"，CONCAT 一下备注就被复制成两份。
UPDATE user_medicine_box
SET note = NULLIF(TRIM(CONCAT(
        SUBSTRING(note, 1, LOCATE('{AI药品:', note) - 1),
        SUBSTRING(note, LOCATE('}', note, LOCATE('{AI药品:', note)) + 1))), '')
WHERE note LIKE '%{AI药品:%}'
  AND LOCATE('}', note, LOCATE('{AI药品:', note)) > 0;

-- ④ 备注被删空的、原来就是空串的，统一成 NULL
--    （"没写备注"和"备注是空字符串"在库里要分得开，前端靠 null 判要不要显示那一栏）
UPDATE user_medicine_box SET note = NULL WHERE note = '';
