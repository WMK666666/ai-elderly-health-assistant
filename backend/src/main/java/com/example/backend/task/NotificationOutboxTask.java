package com.example.backend.task;

import com.example.backend.config.ScheduledLock.DistributedTaskLock;
import com.example.backend.websocket.WebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationOutboxTask {
    private final JdbcTemplate jdbcTemplate;
    private final WebSocketHandler webSocketHandler;
    private final DistributedTaskLock lock;

    /** 最大重试次数，超过后视为死信，停止重试 */
    private static final int MAX_ATTEMPTS = 10;

    @Scheduled(fixedDelay = 3000)
    public void dispatch() {
        String token = lock.tryAcquire("notification-outbox", Duration.ofSeconds(20));
        if (token == null) return;
        try {
            // ⚠️ 时间一律用 Java 按业务时区算好再传进来，不用 SQL 里的 NOW()：
            //    MySQL 容器的会话时区是 UTC，NOW() 会写成 UTC 时间。
            //    更要紧的是「写」和「比」必须用同一个钟 —— next_retry_at 由这里写、
            //    又由下面那条 SELECT 比，两边一个用 UTC 一个用北京时间就会差 8 小时，
            //    表现为重试要么立刻重发、要么晚 8 小时。
            LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id, user_id, payload FROM notification_outbox WHERE status = 'PENDING' AND attempts < ? AND (next_retry_at IS NULL OR next_retry_at <= ?) ORDER BY id LIMIT 50",
                    MAX_ATTEMPTS, now);
            for (Map<String, Object> row : rows) {
                long id = ((Number) row.get("id")).longValue();
                try {
                    webSocketHandler.sendMessageToUser(((Number) row.get("user_id")).longValue(), String.valueOf(row.get("payload")));
                    jdbcTemplate.update("UPDATE notification_outbox SET status='SENT', sent_at=?, updated_at=? WHERE id=? AND status='PENDING'", now, now, id);
                } catch (Exception error) {
                    int attempts = jdbcTemplate.update(
                            "UPDATE notification_outbox SET attempts=attempts+1, next_retry_at=DATE_ADD(?, INTERVAL LEAST(attempts + 1, 10) MINUTE), updated_at=? " +
                            "WHERE id=? AND attempts < ?", now, now, id, MAX_ATTEMPTS);
                    if (attempts == 0) {
                        // 已超过最大重试次数：标记为死信，停止重试
                        jdbcTemplate.update("UPDATE notification_outbox SET status='FAILED', updated_at=? WHERE id=? AND status='PENDING'", now, id);
                        log.error("通知 Outbox 重试超过 {} 次，标记为 FAILED（死信），id={}", MAX_ATTEMPTS, id, error);
                    } else {
                        log.warn("通知 Outbox 发送失败，稍后重试，id={}", id, error);
                    }
                }
            }
        } finally {
            lock.release("notification-outbox", token);
        }
    }
}
