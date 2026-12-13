package com.example.backend.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 老人端「过期药 / 缺药」提醒的「今天已知晓」记录。
 *
 * <p><b>为什么不放前端内存</b>：老人点了「我知道了」之后若刷新页面又弹一遍，
 * 他会以为系统没听见、再点一次；说给 AI 听的那一路更是需要后端留痕，
 * 否则前端根本不知道他已经回应过。
 *
 * <p><b>为什么用 Redis 而不是落库</b>：这是一条<b>当天有效</b>的临时状态
 * （明天同一盒药该提醒还得提醒），过了今天就再没有意义。
 * 建一张表为它服务，等于把一次性状态养成长期负债：要迁移、要清理、
 * 要写查询条件；而 Redis 天然能带 TTL 自己消失。
 *
 * <p><b>键里带日期、而不是「算到当天零点」</b>：
 * {@code alert-ack:6:2026-09-19} 这样的键本身就限定了日期，
 * 于是不需要任何时区算术（本项目最容易错的一处），
 * TTL 只是兜底回收，给足 26 小时即可——真要有残留，第二天的键也不同，
 * 不影响任何判断。
 *
 * <p><b>「整组销」用 ALL 一个成员表示</b>，不逐条展开：
 * 老人说「我知道了」的意思是「今天别再念了」，而不是「我逐条确认过」。
 * 若展开成逐条，他点完之后系统又扫出一盒新的缺药，今天还会再念一遍——
 * 那他刚才那句话就白说了。
 */
@Service
@RequiredArgsConstructor
public class AlertAckService {

    /** 键前缀：{@code alert-ack:<userId>:<yyyy-MM-dd>} */
    private static final String PREFIX = "alert-ack:";

    /**
     * AI 工具名：老人对 AI 说「我知道了」时调它。
     * <p>
     * 常量放在这里而不是 {@code MedicineBoxDraft}：那里面是「要认出是哪一盒」的药箱操作，
     * 而这条不认药、也不动药品数据，只是把今天的提醒记成「听见了」。
     * 但工具名要同时被工具实现（{@code AiToolServiceImpl}）与规则兜底
     * （{@code RuleIntentResolver}）引用，所以必须只有一份。
     */
    public static final String ACK_ALERTS_TOOL_NAME = "acknowledge_alerts";

    /** 键存活时长：跨过一个整日还有富余，避免深夜里被提前回收 */
    private static final Duration TTL = Duration.ofHours(26);

    /** 整组销的成员：出现它即表示今天所有过期/缺药提醒都已回应 */
    public static final String ALL = "*";
    /** 过期药那一条（合并成一行，所以只需要一个键） */
    public static final String EXPIRED = "expired";
    /** 缺药按种分开：{@code shortage:<drugId>} */
    public static final String SHORTAGE_PREFIX = "shortage:";

    /** 与项目其他地方一致：库里存的是北京时间墙上时间 */

    private final StringRedisTemplate redis;

    /** 缺药提醒的键（一种药一个；同名多盒在缺药侧本来就合并成一条，所以用 drugId） */
    public static String shortageKey(Long drugId) {
        return SHORTAGE_PREFIX + drugId;
    }

    /** 今天的键（带日期，所以不需要算到当天零点） */
    static String redisKey(Long userId, LocalDate date) {
        return PREFIX + userId + ":" + date;
    }

    /**
     * 记下「今天这些提醒他知道了」。传 {@link #ALL} 表示整组销。
     *
     * @param keys 要标记的键；为空则什么都不做
     */
    public void acknowledge(Long userId, List<String> keys) {
        if (userId == null || keys == null || keys.isEmpty()) {
            return;
        }
        String key = todayKey(userId);
        redis.opsForSet().add(key, keys.toArray(new String[0]));
        redis.expire(key, TTL);
    }

    /** 记下「今天过期/缺药的提醒他全都知道了」 */
    public void acknowledgeAll(Long userId) {
        acknowledge(userId, List.of(ALL));
    }

    /** 今天已知晓的键（含 {@link #ALL} 时，调用方按「整组已知晓」处理） */
    public Set<String> acknowledged(Long userId) {
        if (userId == null) {
            return Set.of();
        }
        Set<String> members = redis.opsForSet().members(todayKey(userId));
        return members == null ? Set.of() : members;
    }

    /**
     * 这一条今天是否已经回应过。
     * <p>
     * 整组销（{@link #ALL}）优先：老人说过一次「我知道了」，
     * 今天之内无论哪一条都算已经回应过。
     */
    public boolean isAcknowledged(Long userId, String key) {
        if (userId == null || key == null) {
            return false;
        }
        Set<String> members = acknowledged(userId);
        return members.contains(ALL) || members.contains(key);
    }

    private String todayKey(Long userId) {
        return redisKey(userId, LocalDate.now(BUSINESS_ZONE));
    }
}
