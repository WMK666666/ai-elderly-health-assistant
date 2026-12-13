-- V12: ai_conversation_log 补充 updated_at 列
--
-- 原因与 V9 修 rag_feedback 时完全一致：
-- AiConversationLog 继承 BaseEntity，而 BaseEntity 的 updatedAt 带
-- @TableField(fill = FieldFill.INSERT_UPDATE)，MyMetaObjectHandler.insertFill 会在
-- 插入前把它填成 now()，于是 MyBatis-Plus 的 INSERT 语句里必然带上 updated_at 列。
-- 但 V1 建 ai_conversation_log 时没有这列，INSERT 会报 Unknown column 'updated_at'。
--
-- 为什么这个缺陷直到现在才被发现：它与 AiConversationLog 里一对 boolean 重载
-- （isSafetyCheckPassed / setSafetyCheckPassed(boolean)）造成的 MyBatis 反射歧义叠加，
-- 反射异常先抛出，把这个 SQL 错误挡在后面；而 saveLog 把两者都 catch 成一行 error 日志，
-- 对外只表现为「查不到对话历史」，不表现为报错。清掉反射歧义后本列即为下一道拦路石，
-- 故一并补上（与其它表保持一致的命名与位置）。
ALTER TABLE ai_conversation_log
    ADD COLUMN updated_at DATETIME NULL COMMENT '更新时间' AFTER created_at;
