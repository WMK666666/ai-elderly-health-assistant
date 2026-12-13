package com.example.backend.service.monitor;

import com.example.backend.config.BusinessTimeZoneConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.CompositeHealth;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthComponent;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.Status;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「外面那几个依赖现在活着吗」—— 依赖体检。
 *
 * <p><b>为什么要有（2026-10-26 少爷提议）</b>：Redis 在这套系统里被 14 个类用着，
 * 但挂了几乎全是<b>静默降级</b>：药盒 OCR 的队列是 {@code catch (Exception ignored)}、
 * 限流退回本地计数只打一行 warn、语音追问的暂存读不到、药品详情缓存退化成每次查库。
 * 老人只会觉得"今天怎么怪怪的"，开发者不看 {@code docker logs} 就完全不知道。
 *
 * <p><b>为什么不自己写 PING / SELECT 1</b>：Spring Boot 的健康检查<b>已经在探了</b>
 * （{@code backend/Dockerfile} 里 HEALTHCHECK 每 30 秒打一次 {@code /actuator/health}，
 * 用的就是 redis/db 两个 indicator）。自己再写一套，等于两个地方各有一套判据，
 * 迟早出现"页面说好、容器说不健康"。所以这里<b>直接读同一份结果</b>，只做两件事：
 * 翻译成中文、把"挂了会怎样"一并说出来。
 *
 * <p><b>两个必须有的保护</b>：
 * <ol>
 *   <li><b>超时</b>：Redis 半死时，探测本身可能挂几十秒。所以探测放在单独的守护线程里，
 *       最多等 2.5 秒；等不到就报"探测超时"。<b>绝不能让看监控的请求被探测拖住</b>。</li>
 *   <li><b>单飞 + 缓存</b>：多个标签页同时刷新只探一次，10 秒内的重复请求直接给缓存。</li>
 * </ol>
 */
@Service
public class DependencyHealthService {

    private static final Logger logger = LoggerFactory.getLogger(DependencyHealthService.class);

    /** 探测结果缓存时长。 */
    private static final long CACHE_MILLIS = 10_000L;
    /** 单次探测最多等多久。Redis 半死时靠它兜底。 */
    private static final long PROBE_TIMEOUT_MILLIS = 2_500L;

    /**
     * 组件 → {显示名, 挂了会怎样}。
     * <p>
     * 后半句是这一页存在的意义：只写 "redis DOWN" 等于把 {@code docker inspect} 抄了一遍，
     * 开发者还得自己 translate 成"所以老人会遇到什么"。
     */
    private static final Map<String, String[]> LABELS = Map.of(
            "redis", new String[]{"Redis", "限流会退回本地计数（多实例时不生效）；语音追问的暂存读不到，老人会被要求重说；药盒 OCR 排队失效；登出黑名单失效"},
            "db", new String[]{"MySQL", "登录、用药计划、健康记录、监控用量全部失败；监控页自己也会少几块"},
            "diskSpace", new String[]{"磁盘", "剩余空间不足：上传的照片、日志写入可能失败"},
            "ping", new String[]{"应用", "应用自身的探活"},
            "livenessState", new String[]{"存活探针", "进程自身是否还活着"},
            "readinessState", new String[]{"就绪探针", "是否可以接流量"}
    );

    /** 展示顺序：先看最要紧的。 */
    private static final List<String> DISPLAY_ORDER =
            List.of("redis", "db", "diskSpace", "ping", "livenessState", "readinessState");

    /**
     * 最多允许多少个「已经超时但还没真正回来」的探测线程。
     * <p>
     * ⚠️ 为什么不用单线程池：{@code Future.cancel(true)} 打不断一个阻塞在 socket 上的
     * Lettuce 调用。单线程池一旦卡过一次，后续每次探测都在同一个线程后面排队，
     * 页面就永久显示「探测超时」—— 恰恰在最需要它说话的时候变成哑巴（2026-10-26 实测踩到）。
     * 所以改成「每次探测一个独立线程 + 最多 2 个在飞」，卡住的那个由它自己慢慢死，
     * 不占别人的路。
     */
    private static final int MAX_PROBE_IN_FLIGHT = 2;

    private final HealthEndpoint healthEndpoint;
    private final ExecutorService probeExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "monitor-health-probe");
        thread.setDaemon(true);
        return thread;
    });
    /** 在飞的探测名额。拿不到名额说明前面的还没回来，直接说清楚，不排队。 */
    private final Semaphore probeSlots = new Semaphore(MAX_PROBE_IN_FLIGHT);
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private volatile Map<String, Object> cached;
    private volatile long cachedAt;

    public DependencyHealthService(@Autowired(required = false) HealthEndpoint healthEndpoint) {
        this.healthEndpoint = healthEndpoint;
    }

    @PreDestroy
    public void shutdown() {
        probeExecutor.shutdownNow();
    }

    public Map<String, Object> probe() {
        long now = System.currentTimeMillis();
        Map<String, Object> local = cached;
        if (local != null && now - cachedAt < CACHE_MILLIS) {
            return local;
        }
        // 有人正在探：直接给上一次的结果，不排队、不叠加
        if (!inFlight.compareAndSet(false, true)) {
            return local != null ? local : unknown("上一次探测还没结束");
        }
        try {
            Map<String, Object> fresh = doProbeWithTimeout();
            cached = fresh;
            cachedAt = System.currentTimeMillis();
            return fresh;
        } finally {
            inFlight.set(false);
        }
    }

    private Map<String, Object> doProbeWithTimeout() {
        if (healthEndpoint == null) {
            return unknown("actuator 未启用，无法体检");
        }
        if (!probeSlots.tryAcquire()) {
            // 前面已经有 2 次探测超时后还在阻塞：说明某个依赖是"连得上但不回话"，
            // 这时候再说"超时"没有信息量，直接把处境说清楚
            return unknown("上一次探测仍未返回：某个依赖连得上但不回话（已卡住 "
                    + MAX_PROBE_IN_FLIGHT + " 次）");
        }
        Future<Map<String, Object>> future = probeExecutor.submit(() -> {
            try {
                return doProbe();
            } finally {
                // 线程真正结束时才还名额：超时被放弃了的那次，等它自己退出来再还
                probeSlots.release();
            }
        });
        try {
            return future.get(PROBE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            logger.warn("依赖体检超时（{}ms）—— 某个依赖可能半死", PROBE_TIMEOUT_MILLIS);
            return unknown("探测超时（" + PROBE_TIMEOUT_MILLIS + "ms）：某个依赖可能连得上但极慢");
        } catch (Exception exception) {
            logger.warn("依赖体检失败 - {}", exception.getMessage());
            return unknown("探测失败：" + exception.getMessage());
        }
    }

    private Map<String, Object> doProbe() {
        HealthComponent root = healthEndpoint.health();
        Map<String, HealthComponent> components =
                root instanceof CompositeHealth ? ((CompositeHealth) root).getComponents() : Map.of();

        List<Map<String, Object>> items = new ArrayList<>();
        Status worst = Status.UP;

        for (String key : DISPLAY_ORDER) {
            HealthComponent component = components.get(key);
            if (component == null) {
                continue;
            }
            items.add(item(key, component));
            if (severity(component.getStatus()) > severity(worst)) {
                worst = component.getStatus();
            }
        }
        // 不在白名单里的组件也一并带上，免得以后加了新依赖页面看不见
        for (Map.Entry<String, HealthComponent> entry : components.entrySet()) {
            if (DISPLAY_ORDER.contains(entry.getKey())) {
                continue;
            }
            items.add(item(entry.getKey(), entry.getValue()));
            if (severity(entry.getValue().getStatus()) > severity(worst)) {
                worst = entry.getValue().getStatus();
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                .withNano(0).toString().replace('T', ' '));
        result.put("overall", worst.getCode());
        result.put("items", items);
        return result;
    }

    private Map<String, Object> item(String key, HealthComponent component) {
        String[] label = LABELS.get(key);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("name", label == null ? key : label[0]);
        item.put("status", component.getStatus().getCode());
        item.put("impact", label == null ? "" : label[1]);
        // details 只在 HealthIndicator 里有；CompositeHealth 没有
        String detail = "";
        if (component instanceof Health) {
            Object error = ((Health) component).getDetails().get("error");
            if (error != null) {
                detail = String.valueOf(error);
            }
        }
        item.put("detail", detail);
        return item;
    }

    /** DOWN > OUT_OF_SERVICE > UNKNOWN > UP，用来挑最差的那个当总状态。 */
    private int severity(Status status) {
        if (Status.DOWN.equals(status)) {
            return 4;
        }
        if (Status.OUT_OF_SERVICE.equals(status)) {
            return 3;
        }
        if (Status.UNKNOWN.equals(status)) {
            return 2;
        }
        return 1;
    }

    private Map<String, Object> unknown(String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                .withNano(0).toString().replace('T', ' '));
        result.put("overall", Status.UNKNOWN.getCode());
        result.put("items", List.of());
        result.put("detail", reason);
        return result;
    }
}
