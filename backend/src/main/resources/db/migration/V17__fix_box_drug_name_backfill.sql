-- V17：修补 V16 的「备注 → drug_name」回填（#42 药名真源统一）
--
-- V16 加列成功了，但两段搬迁一条都没命中。原因是一个 LIKE 写法：
--   V16 用 `note LIKE '%{AI药品:%}'` 表达「备注里含机器标记」。
--   而 MySQL 的 LIKE 是**整串匹配** —— 末尾那个 `}` 的意思是「这串字必须以 } 结尾」。
--   机器标记却是拼在备注**最前面**的一段前缀，后面还跟着人写的备注：
--       {AI药品:小柴胡颗粒}老人说买了1盒，一盒装多少没查到，没算总量
--   它永远不可能以 `}` 结尾 ⇒ 条件恒为假 ⇒ 名字没搬进新列、标记也没从备注里删掉。
--
-- 为什么当场没看出来：同一个 WHERE 里还有一句 LOCATE('{AI药品:', note)，
-- 那是**包含**语义、确实找得到（返回 1）。两个判据对同一串字给出相反结论，
-- 只看 LOCATE 非 0 就会以为条件成立。
-- 判据（写 WHERE 时先念一遍中文）：
--   · 「含某段字」→ `LIKE '%字%'`（两端都要 %），或干脆 `LOCATE(...) > 0`；
--   · `LIKE '%字}'` 读作「以 } 结尾」，不是「含 }」。
-- 下面统一用 LOCATE：`{ } :` 虽不是 LIKE 通配符，但少一层"这句到底匹不匹配整串"的解释更稳。
--
-- 幂等：WHERE 要求「标记还在」且 / 或「drug_name 仍为空」，重复执行不会重复搬、也不会把
-- 已经修好的备注再截一刀。

-- ① 把备注里的机器标记搬进 drug_name（只在它还是空的时候搬，不覆盖已有的名字）
UPDATE user_medicine_box
SET drug_name = TRIM(SUBSTRING(note,
        LOCATE('{AI药品:', note) + 6,
        LOCATE('}', note, LOCATE('{AI药品:', note)) - LOCATE('{AI药品:', note) - 6))
WHERE drug_name IS NULL
  AND LOCATE('{AI药品:', note) > 0
  AND LOCATE('}', note, LOCATE('{AI药品:', note)) > LOCATE('{AI药品:', note) + 6;

-- ② 把标记从备注里删掉，备注回归"人话"
--    `LOCATE('}', …) > 0` 这个护栏必须有：找不到右花括号时 LOCATE 返回 0，
--    SUBSTRING 会退化成「从 1 到末尾」，CONCAT 一下备注就被复制成两份。
UPDATE user_medicine_box
SET note = NULLIF(TRIM(CONCAT(
        SUBSTRING(note, 1, LOCATE('{AI药品:', note) - 1),
        SUBSTRING(note, LOCATE('}', note, LOCATE('{AI药品:', note)) + 1))), '')
WHERE LOCATE('{AI药品:', note) > 0
  AND LOCATE('}', note, LOCATE('{AI药品:', note)) > 0;

-- ③ 备注被删空的、原来就是空串的，统一成 NULL
--    （「没写备注」和「备注是空字符串」在库里要分得开，前端靠 null 判要不要显示那一栏）
UPDATE user_medicine_box SET note = NULL WHERE note = '';
