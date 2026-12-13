package com.example.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.ElderReminder;
import org.apache.ibatis.annotations.Mapper;

/**
 * 老人定时提醒 Mapper
 * <p>
 * 全部查询都可由 {@code LambdaQueryWrapper} 表达（按状态+时刻扫描、按人+时间查列表），
 * 因此这里不写自定义 SQL。逻辑删除由 {@code BaseEntity} 的 {@code @TableLogic} 自动处理。
 */
@Mapper
public interface ElderReminderMapper extends BaseMapper<ElderReminder> {
}
