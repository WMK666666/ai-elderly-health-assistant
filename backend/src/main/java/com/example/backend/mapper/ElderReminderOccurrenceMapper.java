package com.example.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.ElderReminderOccurrence;
import org.apache.ibatis.annotations.Mapper;

/**
 * 用药提醒「逐次留痕」Mapper（表 {@code elder_reminder_occurrence}，迁移 V22）。
 *
 * <p><b>为什么没有自定义 SQL</b>：写是单行 {@code insert}、读只有"按人 + 按时段 + 按结果"
 * 这两类筛选，都能用 {@code LambdaQueryWrapper} 表达（与 {@link ElderReminderMapper} 同样的理由）。
 *
 * <p><b>幂等不在这一层做</b>：靠库里的唯一键 {@code uk_reminder_occurrence(reminder_id, due_at)}，
 * 由调用方捕获 {@code DuplicateKeyException} 当作"这次已经记过"。原因见
 * {@link ElderReminderOccurrence} 的类注释 —— 超时扫描每分钟一次，"先查再插"挡不住并发。
 */
@Mapper
public interface ElderReminderOccurrenceMapper extends BaseMapper<ElderReminderOccurrence> {
}
