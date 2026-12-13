package com.example.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「今天已知晓」记录的单测。
 *
 * <p>重点测两件真正会出错的事：
 * <ol>
 *   <li><b>键里带日期</b> —— 这样就不需要「算到当天零点」那套时区算术，
 *       而时区正是本项目最容易错的一处（容器是 UTC，库里存的是北京时间）；</li>
 *   <li><b>整组销优先于逐条</b> —— 老人说过一次「我知道了」，
 *       今天之内再扫出新的一条也不该重新念，否则他那句话就白说了。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class AlertAckServiceTest {

    @Mock private StringRedisTemplate redis;
    @Mock private SetOperations<String, String> ops;

    @Test
    void 键里带日期_所以不用算到当天零点() {
        assertEquals("alert-ack:6:2026-09-19",
                AlertAckService.redisKey(6L, LocalDate.of(2026, 9, 19)));
        assertNotEquals(AlertAckService.redisKey(6L, LocalDate.of(2026, 9, 19)),
                AlertAckService.redisKey(6L, LocalDate.of(2026, 9, 20)),
                "换一天就是另一个键：昨天的「已知晓」不会拦住今天的提醒");
    }

    @Test
    void 缺药键按药品id分开_过期药只有一个键() {
        assertEquals("shortage:12", AlertAckService.shortageKey(12L));
        assertNotEquals(AlertAckService.shortageKey(12L), AlertAckService.shortageKey(13L),
                "两种药要能分开记，不然回应了一种就把另一种也吞了");
        assertEquals("expired", AlertAckService.EXPIRED, "过期药在弹窗里合并成一行，所以只需要一个键");
    }

    @Test
    void 整组销之后_今天任何一条都算已经回应过() {
        when(redis.opsForSet()).thenReturn(ops);
        when(ops.members(anyString())).thenReturn(Set.of(AlertAckService.ALL));

        AlertAckService service = new AlertAckService(redis);
        assertTrue(service.isAcknowledged(6L, AlertAckService.EXPIRED));
        assertTrue(service.isAcknowledged(6L, AlertAckService.shortageKey(12L)),
                "整组销之后又扫出一盒新的缺药，今天也不该再念一遍");
    }

    @Test
    void 只回应了其中一条_另一条照样提醒() {
        when(redis.opsForSet()).thenReturn(ops);
        when(ops.members(anyString())).thenReturn(Set.of(AlertAckService.EXPIRED));

        AlertAckService service = new AlertAckService(redis);
        assertTrue(service.isAcknowledged(6L, AlertAckService.EXPIRED));
        assertFalse(service.isAcknowledged(6L, AlertAckService.shortageKey(12L)),
                "没回应过的缺药，该提醒还得提醒");
    }

    @Test
    void 记已知晓_写进今天的键并带上过期时间() {
        when(redis.opsForSet()).thenReturn(ops);

        new AlertAckService(redis).acknowledge(6L, List.of(AlertAckService.EXPIRED));

        verify(ops).add(anyString(), eq(AlertAckService.EXPIRED));
        verify(redis).expire(anyString(), any());
    }

    @Test
    void 没给键_什么都不写() {
        new AlertAckService(redis).acknowledge(6L, List.of());
        verify(redis, org.mockito.Mockito.never()).opsForSet();
    }
}
