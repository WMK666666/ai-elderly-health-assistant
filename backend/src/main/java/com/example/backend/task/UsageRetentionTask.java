package com.example.backend.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.config.BusinessTimeZoneConfig;
import com.example.backend.config.ScheduledLock.DistributedTaskLock;
import com.example.backend.mapper.AiBalanceSnapshotMapper;
import com.example.backend.mapper.AiUsageQueryMapper;
import com.example.backend.model.entity.AiBalanceSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 用量日志的 7 天滚动清理。
 * <p>
 * <b>为什么要清：</b> 一行 = 一次模型调用。按每天几百次算，一年就是十几万行；
 * 而这一页只回答"最近几天花了多少"，更早的明细除了占磁盘没有任何用处。
 * 保留 7 天与页面的趋势窗口一致 —— 页面上能点的最长范围，就是库里还在的范围。
 * <p>
 * <b>为什么 03:30 跑：</b> 避开 0 点那段日切任务（用药日历复制、到点提醒重排都在那附近），
 * 别和它们抢连接池。凌晨也没人用，删多少行都不影响体验。
 * <p>
 * ⚠️ <b>物理删除，不可恢复。</b> 这里没有逻辑删除 —— 流水表留 delete_flag 只会让查询多一个条件，
 * 而"7 天后消失"本身就是需求。
 */
@Component
public class UsageRetentionTask {

    private static final Logger logger = LoggerFactory.getLogger(UsageRetentionTask.class);

    /** 保留天数。改这里同时要改页面趋势上限，两边说的是同一件事。 */
    private static final int KEEP_DAYS = 7;

    /**
     * 余额快照留 30 天，比用量日志长。
     * 用量只回答"这几天花了多少"；余额快照还要能回答"这个月到底充了多少、花了多少"，
     * 而且它一天才 144 行，多留三周也不心疼。
     */
    private static final int BALANCE_KEEP_DAYS = 30;

    private static final String LOCK_NAME = "ai-usage-retention";

    private final AiUsageQueryMapper queryMapper;
    private final AiBalanceSnapshotMapper balanceMapper;
    private final DistributedTaskLock lock;

    public UsageRetentionTask(AiUsageQueryMapper queryMapper,
                              AiBalanceSnapshotMapper balanceMapper,
                              DistributedTaskLock lock) {
        this.queryMapper = queryMapper;
        this.balanceMapper = balanceMapper;
        this.lock = lock;
    }

    @Scheduled(cron = "0 30 3 * * ?", zone = "Asia/Shanghai")
    public void purgeExpired() {
        String token = lock.tryAcquire(LOCK_NAME, Duration.ofMinutes(10));
        if (token == null) {
            // 另一个实例正在清，跳过 —— 多实例部署时不加锁会两条 DELETE 撞在一起
            logger.info("用量清理：另一个实例正在执行，跳过");
            return;
        }
        try {
            LocalDateTime before = LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                    .minusDays(KEEP_DAYS)
                    .toLocalDate()
                    .atStartOfDay();
            int deleted = queryMapper.deleteBefore(before);
            if (deleted > 0) {
                logger.info("用量清理：删除 {} 之前的数据 {} 行", before, deleted);
            }
            LocalDateTime balanceBefore = LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                    .minusDays(BALANCE_KEEP_DAYS)
                    .toLocalDate()
                    .atStartOfDay();
            int balanceDeleted = balanceMapper.delete(new LambdaQueryWrapper<AiBalanceSnapshot>()
                    .lt(AiBalanceSnapshot::getCreatedAt, balanceBefore));
            if (balanceDeleted > 0) {
                logger.info("余额快照清理：删除 {} 之前的 {} 行", balanceBefore, balanceDeleted);
            }
        } catch (Exception exception) {
            logger.warn("用量清理失败（下一天会再试）: {}", exception.getMessage());
        } finally {
            lock.release(LOCK_NAME, token);
        }
    }
}
