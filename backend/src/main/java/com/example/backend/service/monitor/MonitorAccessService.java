package com.example.backend.service.monitor;

import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 监控页（前端 {@code /system}）的密码门。
 *
 * <p><b>为什么要有（2026-10-26 少爷拍板）</b>：这一页原来 {@code permitAll}，
 * 任何能打开域名的人都能看到 AI 用量、耗时分布，以及 <b>DeepSeek 账户余额</b>。
 * 少爷的取舍是：余额该看（不然监控没意义），但页面要挡一下 —— 打开先输密码。
 *
 * <p><b>⚠️ 密码绝不能写在前端判断</b>。写成 {@code if (input === '123456')}，
 * 任何人按 F12、或者下载那个 js 搜一下就是明文，等于玻璃门。
 * 所以密码只在<b>服务端配置</b>里（{@code app.monitor.password}，来自 .env，不进仓库），
 * 前端只负责把用户输入送上来，换回一个随机令牌。
 *
 * <p><b>为什么令牌放内存而不是 Redis</b>：这一页是运维自用，单实例部署；
 * 令牌丢了最坏结果就是重新输一次密码。放内存反而少一个「Redis 挂了就打不开页面」的故障面。
 * 代价：<b>后端重启后需要重新输密码</b>，这是刻意的。
 *
 * <p><b>边界（必须说清）</b>：123456 这种密码挡的是「随手点进来的人」，
 * 挡不住「专门想进来的人」——后者只有真登录才管用。所以这里加了错误次数限制，
 * 至少让它不能被一分钟内试穿。
 */
@Service
public class MonitorAccessService {

    private static final Logger logger = LoggerFactory.getLogger(MonitorAccessService.class);

    /** 令牌有效期：8 小时（一个工作日）。 */
    private static final long TOKEN_TTL_MILLIS = 8 * 60 * 60 * 1000L;

    /** 同一 IP 10 分钟内最多错 5 次。 */
    private static final int MAX_FAILS = 5;
    private static final long FAIL_WINDOW_MILLIS = 10 * 60 * 1000L;

    private final String password;
    private final SecureRandom random = new SecureRandom();

    /** token -> 过期时间戳。 */
    private final Map<String, Long> tokens = new ConcurrentHashMap<>();
    /** ip -> 失败记录。 */
    private final Map<String, FailRecord> fails = new ConcurrentHashMap<>();

    public MonitorAccessService(@Value("${app.monitor.password:}") String password) {
        this.password = password;
    }

    /** 是否配置了密码。没配 = 这一页不开放（安全默认，不给"忘配就等于放行"留口子）。 */
    public boolean enabled() {
        return password != null && !password.isBlank();
    }

    /**
     * 校验密码并签发令牌。
     *
     * @param rawPassword 用户输入的密码
     * @param clientIp    用于错误次数计数的来源 IP
     * @return 随机令牌（32 位十六进制），前端存 sessionStorage
     */
    public String authenticate(String rawPassword, String clientIp) {
        if (!enabled()) {
            throw new BusinessException(ResponseCode.FORBIDDEN, "监控页未开启（服务器未配置访问密码）");
        }

        String ip = clientIp == null ? "unknown" : clientIp;
        FailRecord record = fails.computeIfAbsent(ip, ignored -> new FailRecord());
        synchronized (record) {
            long now = System.currentTimeMillis();
            if (now - record.windowStart > FAIL_WINDOW_MILLIS) {
                record.count = 0;
                record.windowStart = now;
            }
            if (record.count >= MAX_FAILS) {
                throw new BusinessException(ResponseCode.TOO_MANY_REQUESTS,
                        "密码错误次数过多，请 10 分钟后再试");
            }
            if (!matches(rawPassword)) {
                record.count++;
                logger.warn("监控页密码错误 - ip: {}, 本次窗口内第 {} 次", ip, record.count);
                throw new BusinessException(ResponseCode.FORBIDDEN, "密码不正确");
            }
            record.count = 0;
        }

        byte[] raw = new byte[16];
        random.nextBytes(raw);
        String token = HexFormat.of().formatHex(raw);
        tokens.put(token, System.currentTimeMillis() + TOKEN_TTL_MILLIS);
        sweepExpired();
        logger.info("监控页密码验证通过 - ip: {}, 剩余有效令牌数: {}", ip, tokens.size());
        return token;
    }

    /** 令牌是否有效。过期的顺手清掉，不让内存无界增长。 */
    public boolean isValidToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        Long expiresAt = tokens.get(token);
        if (expiresAt == null) {
            return false;
        }
        if (expiresAt < System.currentTimeMillis()) {
            tokens.remove(token);
            return false;
        }
        return true;
    }

    /** 定长时间比较，避免按字节比较泄露密码长度/前缀特征。 */
    private boolean matches(String rawPassword) {
        if (rawPassword == null) {
            return false;
        }
        return MessageDigest.isEqual(
                password.getBytes(StandardCharsets.UTF_8),
                rawPassword.getBytes(StandardCharsets.UTF_8));
    }

    private void sweepExpired() {
        long now = System.currentTimeMillis();
        tokens.entrySet().removeIf(entry -> entry.getValue() < now);
    }

    private static class FailRecord {
        private int count;
        private long windowStart = System.currentTimeMillis();
    }
}
