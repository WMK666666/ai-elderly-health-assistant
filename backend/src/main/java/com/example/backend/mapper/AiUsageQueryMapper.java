package com.example.backend.mapper;

import com.example.backend.model.dto.monitor.UsageAggregateRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 监控页专用的聚合查询。
 * <p>
 * <b>为什么不塞进 {@code AiUsageLogMapper}：</b> 那个是给"写"用的，
 * 这个只读、且 SQL 与页面指标强绑定（改指标就会改 SQL）。分开之后，
 * 以后给监控页加维度不会动到主链路的 Mapper。
 * <p>
 * <b>为什么一次查出「天 + 小时 + 入口 + 通道」四维，再由 Java 汇总：</b>
 * 今日总量、按入口、按通道、24 小时分布、7 天趋势，五个视图要的切法不同。
 * 分别发 5 条 SQL 会有 5 次全表扫描，而且分页之间数据可能变，加起来的数与总数对不上。
 * 一条查回来在内存里切，行数上界是「7 天 × 24 小时 × 入口数 × 通道数」，实际几百行。
 * <p>
 * ⚠️ <b>这里不能写 {@code CURDATE()} / {@code NOW()}：</b> 容器是 UTC，MySQL 的"今天"
 * 会比北京时间晚 8 小时 —— 早上 8 点打开页面会看到"今天"是昨天。时间界一律由 Java 算好传进来。
 */
@Mapper
public interface AiUsageQueryMapper {

    /**
     * 从 {@code from} 起的用量，按「天/小时/入口/通道」聚合。
     * <p>
     * 注意 {@code cached_tokens} 是 {@code prompt_tokens} 的<b>子集</b>，不是并列项 ——
     * 汇总时千万不要把两者相加当输入量，那样输入 token 会凭空翻倍。
     */
    @Select("SELECT DATE_FORMAT(created_at, '%Y-%m-%d') AS day_key, "
            + "       HOUR(created_at) AS hour_key, "
            + "       entry AS entry, "
            + "       provider AS provider, "
            + "       COUNT(*) AS cnt, "
            + "       COALESCE(SUM(prompt_tokens), 0) AS prompt_sum, "
            + "       COALESCE(SUM(cached_tokens), 0) AS cached_sum, "
            + "       COALESCE(SUM(completion_tokens), 0) AS completion_sum, "
            + "       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fail_cnt, "
            + "       COALESCE(SUM(CASE WHEN estimated = 1 THEN 1 ELSE 0 END), 0) AS est_cnt "
            + "FROM ai_usage_log "
            + "WHERE created_at >= #{from} "
            + "GROUP BY day_key, hour_key, entry, provider "
            + "ORDER BY day_key, hour_key")
    List<UsageAggregateRow> aggregateSince(@Param("from") LocalDateTime from);

    /** 物理删除早于某时刻的行。返回删除条数。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM ai_usage_log WHERE created_at < #{before}")
    int deleteBefore(@Param("before") LocalDateTime before);
}
