package com.example.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.AiUsageLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * AI 调用用量日志 Mapper。
 * <p>
 * 只有插入、聚合查询与按时间清理三种用途；聚合走 XML/注解里的自定义 SQL
 * （放在 {@code AiUsageQueryMapper} 里），这里保留 BaseMapper 供 insert/delete 使用。
 */
@Mapper
public interface AiUsageLogMapper extends BaseMapper<AiUsageLog> {
}
