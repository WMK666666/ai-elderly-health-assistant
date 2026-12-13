package com.example.backend.service.monitor;

import com.example.backend.config.BusinessTimeZoneConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「系统现在累不累」—— 只读运行时快照。
 * <p>
 * <b>为什么直接读 MXBean，不读 actuator 的 {@code /actuator/metrics}：</b>
 * 那条路要先序列化 Prometheus 名字、解析 tag、还得处理"某个指标还没注册"的空值，
 * 而且 metrics 端点在管理端口上，本服务自己访问自己得绕一圈 HTTP。
 * 这些都是进程内的数字，直接问 JVM 最快也最准。
 * <p>
 * <b>为什么所有取数都包 try/catch：</b> 这一页是旁路。某个指标取不到时应该显示"—"，
 * 而不是让整页 500 —— 否则最需要看监控的时候（系统出问题）恰好看不到。
 */
@Service
public class SystemMetricsService {

    private static final Logger logger = LoggerFactory.getLogger(SystemMetricsService.class);

    private final DataSource dataSource;
    private final MeterRegistry meterRegistry;

    /**
     * {@code MeterRegistry} 标了 {@code required = false}：它由 actuator 提供，
     * 万一以后有人把 actuator 依赖摘掉，这一页应该少显示两个线程数，而不是整个应用起不来。
     */
    public SystemMetricsService(DataSource dataSource,
                                @Autowired(required = false) MeterRegistry meterRegistry) {
        this.dataSource = dataSource;
        this.meterRegistry = meterRegistry;
    }

    public Map<String, Object> overview() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("now", LocalDateTime.now(BusinessTimeZoneConfig.BUSINESS_ZONE)
                .withNano(0).toString().replace('T', ' '));
        result.put("uptimeSeconds", uptimeSeconds());
        result.put("cpu", cpu());
        result.put("memory", memory());
        result.put("threads", threads());
        result.put("db", dbPool());
        return result;
    }

    private static long uptimeSeconds() {
        try {
            return Duration.ofMillis(ManagementFactory.getRuntimeMXBean().getUptime()).getSeconds();
        } catch (Exception exception) {
            return -1;
        }
    }

    /**
     * CPU 两个口径都要给：
     * <ul>
     *   <li>{@code systemLoad} —— 整台机器（含 MySQL、Redis 等其他容器）。容器里看到的是宿主机视角，
     *       所以这个数偏高不代表"我们的代码在忙"；</li>
     *   <li>{@code processLoad} —— 只有本 JVM。判断"是不是我们的接口在烧 CPU"看这个。</li>
     * </ul>
     * JDK 的 {@code getCpuLoad()} 偶尔返回负数（表示暂时算不出来），一律当"没有数据"。
     */
    private static Map<String, Object> cpu() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("processors", Runtime.getRuntime().availableProcessors());
        Double systemLoad = null;
        Double processLoad = null;
        try {
            java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
            if (base instanceof com.sun.management.OperatingSystemMXBean) {
                com.sun.management.OperatingSystemMXBean os =
                        (com.sun.management.OperatingSystemMXBean) base;
                double system = os.getCpuLoad();
                double process = os.getProcessCpuLoad();
                systemLoad = system < 0 ? null : round3(system);
                processLoad = process < 0 ? null : round3(process);
            }
        } catch (Exception exception) {
            logger.debug("读取 CPU 负载失败: {}", exception.getClass().getSimpleName());
        }
        map.put("systemLoad", systemLoad);
        map.put("processLoad", processLoad);
        return map;
    }

    private static Map<String, Object> memory() {
        Map<String, Object> map = new LinkedHashMap<>();
        try {
            MemoryMXBean bean = ManagementFactory.getMemoryMXBean();
            MemoryUsage heap = bean.getHeapMemoryUsage();
            MemoryUsage nonHeap = bean.getNonHeapMemoryUsage();
            long max = heap.getMax() <= 0 ? Runtime.getRuntime().maxMemory() : heap.getMax();
            map.put("heapUsedMb", mb(heap.getUsed()));
            map.put("heapMaxMb", mb(max));
            map.put("heapRatio", max <= 0 ? null : round3((double) heap.getUsed() / max));
            map.put("nonHeapMb", mb(nonHeap.getUsed()));
        } catch (Exception exception) {
            logger.debug("读取堆内存失败: {}", exception.getClass().getSimpleName());
        }
        try {
            java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
            if (base instanceof com.sun.management.OperatingSystemMXBean) {
                com.sun.management.OperatingSystemMXBean os =
                        (com.sun.management.OperatingSystemMXBean) base;
                map.put("physicalTotalMb", mb(os.getTotalMemorySize()));
                map.put("physicalFreeMb", mb(os.getFreeMemorySize()));
            }
        } catch (Exception exception) {
            logger.debug("读取物理内存失败: {}", exception.getClass().getSimpleName());
        }
        return map;
    }

    /**
     * 线程三个数：JVM 全进程存活/峰值、Tomcat 工作线程忙/现任/上限。
     * <p>
     * ⚠️ Tomcat 的数字<b>不能</b>用 {@code ManagementFactory.getPlatformMBeanServer()}
     * 查 {@code Catalina:type=ThreadPool,*} —— 实测查不到（返回空集，页面上就是三个"—"）。
     * 原因：Tomcat 的 MBean 注册在它自己的 Registry 里，不是平台 MBeanServer。
     * 这里改读 Micrometer（{@code tomcat.threads.busy} 等），它与 Tomcat 的 Registry 直连，
     * 实测带 tag {@code name="http-nio-8080"}。用 {@code gauges()} 取第一个而不是按 tag 硬找，
     * 免得以后换端口号（8080→别的）这页就静默变空。
     */
    private Map<String, Object> threads() {
        Map<String, Object> map = new LinkedHashMap<>();
        try {
            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            map.put("jvmLive", bean.getThreadCount());
            map.put("jvmPeak", bean.getPeakThreadCount());
        } catch (Exception exception) {
            logger.debug("读取 JVM 线程数失败: {}", exception.getClass().getSimpleName());
        }
        Double busy = gauge("tomcat.threads.busy");
        Double current = gauge("tomcat.threads.current");
        Double max = gauge("tomcat.threads.config.max");
        if (busy != null) {
            map.put("tomcatBusy", busy.intValue());
        }
        if (current != null) {
            map.put("tomcatCurrent", current.intValue());
        }
        if (max != null) {
            map.put("tomcatMax", max.intValue());
        }
        return map;
    }

    /** 取一个 gauge 当前值；指标不存在时返回 null（页面显示"—"），不抛异常。 */
    private Double gauge(String name) {
        if (meterRegistry == null) {
            return null;
        }
        try {
            for (Gauge item : meterRegistry.find(name).gauges()) {
                return item.value();
            }
        } catch (Exception exception) {
            logger.debug("读取指标 {} 失败: {}", name, exception.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * 连接池：借出/空闲/总连接与上限，外加"正在排队等连接"的线程数。
     * <p>
     * {@code waiting > 0} 持续存在才是真信号 —— 说明连接不够用了，接口开始排队变慢。
     * 只看 active 看不出问题：active 长期贴着 max 也可能是刚刚好。
     */
    private Map<String, Object> dbPool() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (!(dataSource instanceof HikariDataSource)) {
            return map;
        }
        HikariDataSource hikari = (HikariDataSource) dataSource;
        try {
            HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
            if (pool == null) {
                return map;
            }
            map.put("active", pool.getActiveConnections());
            map.put("idle", pool.getIdleConnections());
            map.put("total", pool.getTotalConnections());
            map.put("max", hikari.getMaximumPoolSize());
            map.put("waiting", pool.getThreadsAwaitingConnection());
        } catch (Exception exception) {
            logger.debug("读取 Hikari 连接池失败: {}", exception.getClass().getSimpleName());
        }
        return map;
    }

    private static double mb(long bytes) {
        return Math.round(bytes / 1024d / 1024d * 10d) / 10d;
    }

    private static double round3(double value) {
        return Math.round(value * 1000d) / 1000d;
    }
}
