package com.example.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.VitalRecord;
import org.apache.ibatis.annotations.Mapper;

/**
 * 老人自测体征记录 Mapper（表 {@code elder_vital_record}，迁移 V23）。
 *
 * <p><b>为什么没有自定义 SQL</b>：写是"按唯一键覆盖"、读全是"按人 + 按类型 + 按时间范围"，
 * 都能用 {@code LambdaQueryWrapper} 表达（与 {@link ElderReminderOccurrenceMapper} 同样的理由）。
 *
 * <p><b>"覆盖修改"不靠 {@code ON DUPLICATE KEY UPDATE}、也不用库的唯一键兜底</b>：
 * 本项目没有并发录入场景（老人一次说一句话），而 {@code ON DUPLICATE KEY UPDATE}
 * 会把"哪些列该更新"散到 SQL 字符串里 —— 尤其 {@code guardian_notified} <b>必须不更新</b>
 * （同日只通知一次），这种"排除某一列"的规则写在 SQL 里最容易漏。
 * 所以由 {@code VitalRecordServiceImpl} 先按唯一键查、再决定 insert 还是 update，
 * 更新时只 set 业务列，{@code guardian_notified} 天然不动。
 * <p>⚠️ 但"先查再写"意味着查不到时静默走的 insert —— 改动这段必须跑单测（本项目踩过
 * MyBatis-Plus 查询静默失效的坑）。
 */
@Mapper
public interface VitalRecordMapper extends BaseMapper<VitalRecord> {
}
