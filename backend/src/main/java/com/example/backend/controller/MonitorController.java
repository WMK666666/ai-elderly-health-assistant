package com.example.backend.controller;

import com.example.backend.common.ResponseResult;
import com.example.backend.service.monitor.ApiFailureCounter;
import com.example.backend.service.monitor.DeepSeekBalanceService;
import com.example.backend.service.monitor.DependencyHealthService;
import com.example.backend.service.monitor.MonitorAccessService;
import com.example.backend.service.monitor.SystemMetricsService;
import com.example.backend.service.monitor.UsageQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;

/**
 * 开发者监控页的数据接口（配合前端 {@code /system}）。
 * <p>
 * <b>全部只读，没有任何写操作</b> —— 这一页只回答问题，不改任何东西。
 * <p>
 * <b>访问控制（2026-10-26 少爷拍板）</b>：这一页原来 {@code permitAll}，
 * 任何能打开域名的人都能看到 AI 用量与 <b>DeepSeek 账户余额</b>。现在改成：
 * 打开页面先输访问密码（密码在服务端配置 {@code app.monitor.password}，来自 .env），
 * 验证通过后换一个随机令牌，后续请求都要带 {@code X-Monitor-Token}。
 * <p>
 * ⚠️ 令牌校验<b>不在本类</b>，在 {@code MonitorAuthInterceptor} ——
 * 因为要覆盖整个 {@code /api/monitor/**}，包括以后新加的接口，一个一个写会漏。
 */
@RestController
@RequestMapping("/api/monitor")
public class MonitorController {

    private final SystemMetricsService metricsService;
    private final UsageQueryService usageQueryService;
    private final DeepSeekBalanceService balanceService;
    private final MonitorAccessService accessService;
    private final DependencyHealthService dependencyHealthService;
    private final ApiFailureCounter failureCounter;

    public MonitorController(SystemMetricsService metricsService,
                             UsageQueryService usageQueryService,
                             DeepSeekBalanceService balanceService,
                             MonitorAccessService accessService,
                             DependencyHealthService dependencyHealthService,
                             ApiFailureCounter failureCounter) {
        this.metricsService = metricsService;
        this.usageQueryService = usageQueryService;
        this.balanceService = balanceService;
        this.accessService = accessService;
        this.dependencyHealthService = dependencyHealthService;
        this.failureCounter = failureCounter;
    }

    /**
     * 用访问密码换令牌。
     * <p>
     * 这是唯一不需要令牌的接口（否则永远进不去）。密码错误会计次：
     * 同一 IP 10 分钟错 5 次锁 10 分钟 —— 123456 这种密码不加限次，一分钟就能试穿。
     *
     * @param body {"password": "..."}
     * @return {"token": "随机串"}，前端存 sessionStorage（8 小时有效）
     */
    @PostMapping("/auth")
    public ResponseResult<Map<String, String>> auth(@RequestBody Map<String, String> body,
                                                    HttpServletRequest request) {
        String password = body == null ? null : body.get("password");
        String token = accessService.authenticate(password, clientIp(request));
        return ResponseResult.success("验证通过", Map.of("token", token));
    }

    /** 取真实来源 IP：走 nginx 时是 X-Forwarded-For 的第一个。 */
    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank() || "unknown".equalsIgnoreCase(forwarded)) {
            return request.getRemoteAddr();
        }
        return forwarded.contains(",") ? forwarded.split(",", 2)[0].trim() : forwarded;
    }

    /** 系统当前占用：CPU / 内存 / 线程 / 连接池 / 已运行时长。 */
    @GetMapping("/overview")
    public ResponseResult<Map<String, Object>> overview() {
        return ResponseResult.success(metricsService.overview());
    }

    /**
     * 依赖体检：Redis / MySQL / 磁盘 各自是死是活，以及「它挂了老人会遇到什么」。
     * <p>
     * 数据来自 Spring 自己的健康组件（与 docker 的 HEALTHCHECK 同源），不是另写一套 PING。
     * 探测有 2.5 秒超时和 10 秒缓存，<b>不会把看监控的请求拖住</b>。
     */
    @GetMapping("/dependencies")
    public ResponseResult<Map<String, Object>> dependencies() {
        return ResponseResult.success(dependencyHealthService.probe());
    }

    /**
     * 近期失败：近 N 分钟的 5xx / 429 / 慢请求（只数个数，不记是哪个接口 —— 查明细还是看 docker logs）。
     *
     * @param minutes 看多少分钟，1–60，默认 30
     */
    @GetMapping("/failures")
    public ResponseResult<Map<String, Object>> failures(
            @RequestParam(name = "minutes", defaultValue = "30") int minutes) {
        return ResponseResult.success(failureCounter.recent(minutes));
    }

    /**
     * 用量：今日汇总（总量、按入口、按通道、24 小时分布）+ 最近 N 天趋势。
     *
     * @param days 趋势天数，1–7，默认 7
     */
    @GetMapping("/usage")
    public ResponseResult<Map<String, Object>> usage(
            @RequestParam(name = "days", defaultValue = "7") int days) {
        return ResponseResult.success(usageQueryService.summary(days));
    }

    /** 最近若干条调用明细，最新在前。 */
    @GetMapping("/usage/recent")
    public ResponseResult<List<Map<String, Object>>> recent(
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseResult.success(usageQueryService.recent(limit));
    }

    /**
     * 费用对账：官方余额 + 窗口内「官方实扣」vs「我们估算」。
     * <p>
     * 这是唯一能和官网对上的口径。{@code available=false} 时看 {@code reason} ——
     * 常见原因是"刚部署，还没攒到两个采样点"，等下一个 10 分钟即可。
     */
    @GetMapping("/balance")
    public ResponseResult<Map<String, Object>> balance() {
        return ResponseResult.success(balanceService.report());
    }
}
