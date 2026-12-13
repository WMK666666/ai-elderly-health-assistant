package com.example.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.AiBalanceSnapshot;
import org.apache.ibatis.annotations.Mapper;

/** 官方余额快照（只插入、只按时间范围查、只按时间清理）。 */
@Mapper
public interface AiBalanceSnapshotMapper extends BaseMapper<AiBalanceSnapshot> {
}
