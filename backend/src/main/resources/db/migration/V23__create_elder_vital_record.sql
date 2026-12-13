-- V23: 老人自测体征记录（血压 / 血糖）+ 年龄「过年自动加一岁」的基准列
--
-- 背景（2026-09-27 少爷拍板）：
--   老人在家测完血压血糖，需要一个地方**留痕**，复诊时能拿出来说清楚。
--   项目里现有两条线都不合适：
--     · elder_reminder   是"要做的事"（提醒线），没有"测得多少"这个位置；
--     · medication_plan  是"该吃哪顿药"，与体征无关。
--   所以新建一张表。
--
-- ⚠️ 为什么血压和血糖**共用一张表、不用两张**：
--   两者都是「某个时刻 + 一个数值 + 一个结论」，差别只在列；
--   而"这一周的数据""和昨天比"这类查询天然是**跨类型、按时间**的，
--   拆表后每次都要 union，多一种体征（血氧、体温）就多一张表。故 sign_type 区分，用不上的列留空。
--
-- ⚠️ 一天内多次填入视为**覆盖修改**（少爷拍板）：
--   老人记错了、或者歇了一会儿重测，不该在列表里变成两行 —— 那会让"给医生看"的小结出现两条矛盾数据。
--   所以按 (user_id, sign_type, record_date) 唯一：同一天同一类型**只留一行**，
--   后一次写入覆盖前一次的数值与时刻（见 uk_vital_day_type）。
--   ⚠️ 异常分级也依赖这一点：**"第二次录入仍异常"看的就是覆盖后的最新值**。
--
-- ⚠️ record_date 是冗余列，但**必须有**：
--   唯一键不能建在 measured_at 的函数结果上（那样 MySQL 用不上索引），
--   而且"按天分组"是报表与小结论的核心动作。写入时由应用层按北京时间算好一起落库。
--   ⚠️ 一律用北京时间（BusinessTimeZoneConfig.BUSINESS_ZONE），不许用 SQL 的 NOW()/CURDATE()。
--
-- ⚠️ level 落库时算一次存下来，且**把用的哪一档标准一起记下来**（level_age_band / level_diabetic）：
--   阈值按年龄分段、且糖尿病老人换一套目标（都是少爷 2026-09-27 定）。
--   年龄会逐年长、慢病史也可能后补 —— 不记档位的话，半年后回头看一行旧数据，
--   没人知道当年的"偏高"是按哪一档算的、当时有没有糖尿病史。

CREATE TABLE IF NOT EXISTS `elder_vital_record`
(
    -- id 用 AUTO_INCREMENT 与其余表一致（BaseEntity 的 @TableId 是 IdType.AUTO）
    id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id        BIGINT       NOT NULL COMMENT '老人 user_id',
    sign_type      VARCHAR(20)  NOT NULL COMMENT '体征类型：blood_pressure=血压，blood_sugar=血糖',
    -- 血压三项：血糖记录时留空
    systolic       SMALLINT     NULL COMMENT '收缩压/高压 mmHg（仅血压）',
    diastolic      SMALLINT     NULL COMMENT '舒张压/低压 mmHg（仅血压）',
    pulse          SMALLINT     NULL COMMENT '脉搏 次/分（仅血压，老人可不填）',
    -- 血糖一项：血压记录时留空
    glucose        DECIMAL(5, 1) NULL COMMENT '血糖值 mmol/L（仅血糖，保留 1 位小数）',
    measure_timing VARCHAR(20)  NULL COMMENT '测量时机：fasting=空腹，after_meal=饭后，random=随机，before_bed=睡前（血糖用；血压可为空）',
    -- 判定结果：**落库时算一次存下来**，不在查询时现算
    -- ⚠️ 为什么存下来：① 医生小结是"当时的判断"，阈值以后若调整不能把历史结论改掉；
    --    ② 前端列表每行都要显示结论，几十行现算一遍是白费；
    --    ③ "第二次仍异常"要拿上一次的结果比，存下来才能比。
    level          VARCHAR(16)  NOT NULL DEFAULT 'normal' COMMENT '判定：normal=正常，high=偏高，low=偏低，critical=重度偏高',
    -- 判定时用的是哪一档标准（都要记，否则旧数据说不清）
    level_age_band VARCHAR(16)  NOT NULL COMMENT '判定所用年龄档：lt65=65岁以下，65_79=65-79岁，ge80=80岁及以上，unknown=年龄未填（按最敏感档兜底）',
    level_diabetic TINYINT      NOT NULL DEFAULT 0 COMMENT '判定时是否按糖尿病目标：0=否（普通人群标准），1=是（慢病史含糖尿病）',
    record_date    DATE         NOT NULL COMMENT '测量日期（北京时间），与 measured_at 同源；唯一键与按天统计用',
    measured_at    DATETIME     NOT NULL COMMENT '测量时刻（北京时间）；老人自己填不了时间，默认=写入那一刻',
    source         VARCHAR(16)  NOT NULL DEFAULT 'voice' COMMENT '来源：voice=语音录入，manual=页面按钮录入',
    -- "今天第二次仍异常、已通知家属"的落点：避免同日反复通知
    guardian_notified TINYINT   NOT NULL DEFAULT 0 COMMENT '今日异常是否已通知家属：0=否，1=是（同日只通知一次）',
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    -- 与 BaseEntity 对齐（@TableLogic 会往查询里加 deleted = 0，没有这列会直接报错）
    deleted        TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=未删除，1=已删除',
    PRIMARY KEY (id),
    -- 一天同一类型只留一行：第二次录入走"改这一行"，这就是"覆盖修改"的落点
    UNIQUE KEY `uk_vital_day_type` (`user_id`, `sign_type`, `record_date`),
    -- 列表 / 一周统计 / 给医生的小结，都走这条
    KEY `idx_vital_user_time` (`user_id`, `measured_at`),
    KEY `idx_vital_user_type_date` (`user_id`, `sign_type`, `record_date`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='老人自测体征记录（血压/血糖，一天一类型一行，后写覆盖前写）';

-- ─────────────────────────────────────────────────────────────
-- 年龄「过年自动加一岁」的基准列（少爷 2026-09-27 拍板）
--
-- ⚠️ 为什么加这一列、而不是春节那天跑定时任务把 age 改一遍：
--   定时任务是"过年派个人去把档案上的数字改一遍"，那年要是服务没起来就永久错了、还没人知道
--   （本项目真出过：休眠会把整套容器停掉）；
--   本列是"档案上写着他这个年龄是哪天申报的"，要看的时候现算 —— 中间停多久都不影响结果。
--
-- 语义：**这个 age 值是从哪一天开始生效的**（申报日 / 改动日）。
--   推算当前年龄 = age + 「age_set_at 之后到今天，过了几个春节」（判据严格大于，见 ChineseNewYear）。
ALTER TABLE `sys_user`
    ADD COLUMN `age_set_at` DATE NULL COMMENT 'age 的生效日（申报/修改年龄那天）；推算当前年龄时"过了几个春节"从这天之后算起';

-- 存量数据：把现有用户的年龄视作"从今天起生效"
--   ⇒ 今年春节已过，到明年春节才会 +1，符合直觉；否则老用户会凭空多长一岁。
-- ⚠️ 用 DATE(UTC_TIMESTAMP() + 8h) 而不是 CURDATE()：MySQL 会话时区还是 UTC，
--    CURDATE() 在北京时间 00:00–08:00 之间会比北京日期少一天（BusinessTimeZoneConfig 同款判据）。
UPDATE `sys_user`
   SET `age_set_at` = DATE(DATE_ADD(UTC_TIMESTAMP(), INTERVAL 8 HOUR))
 WHERE `age` IS NOT NULL
   AND `age_set_at` IS NULL;
