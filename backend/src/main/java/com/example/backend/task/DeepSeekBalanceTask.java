package com.example.backend.task;

import com.example.backend.config.ScheduledLock.DistributedTaskLock;
import com.example.backend.service.monitor.DeepSeekBalanceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 每 10 分钟采一次 DeepSeek 官方余额，用于费用对账。
 * <p>
 * <b>为什么是 10 分钟：</b> 余额只精确到分，而一次问答约 0.002 元 —— 采得再密也看不出变化，
 * 只会白占行数；采得太稀（比如一小时）又会让"最近 24 小时"的起点漂移，跨过充值时刻的概率变大。
 * 10 分钟是"够用且不啰嗦"的折中：一天 144 行。
 * <p>
 * <b>为什么首次延迟 20 秒：</b> 应用刚起来时连接池、Flyway、定时任务都在抢资源，
 * 这时候去打外部 HTTPS 没有意义，还会让启动日志里多一条无关的超时。
 */
@Component
public class DeepSeekBalanceTask {

    private static final Logger logger = LoggerFactory.getLogger(DeepSeekBalanceTask.class);

    private static final String LOCK_NAME = "deepseek-balance-probe";

    /** 10 分钟。 */
    private static final long INTERVAL_MS = 10 * 60 * 1000L;

    private final DeepSeekBalanceService balanceService;
    private final DistributedTaskLock lock;

    public DeepSeekBalanceTask(DeepSeekBalanceService balanceService, DistributedTaskLock lock) {
        this.balanceService = balanceService;
        this.lock = lock;
    }

    @Scheduled(fixedDelay = INTERVAL_MS, initialDelay = 20_000L)
    public void sample() {
        String token = lock.tryAcquire(LOCK_NAME, Duration.ofMinutes(2));
        if (token == null) {
            // 多实例部署时只让一个实例去问官方接口，否则余额快照会重一份
            return;
        }
        try {
            balanceService.fetchAndStore();
        } catch (Exception exception) {
            logger.warn("余额采样异常（下一次继续）: {}", exception.getMessage());
        } finally {
            lock.release(LOCK_NAME, token);
        }
    }
}
