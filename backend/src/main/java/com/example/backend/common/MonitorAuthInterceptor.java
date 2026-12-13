package com.example.backend.common;

import com.example.backend.service.monitor.MonitorAccessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 监控接口的令牌校验（配合前端 {@code /system} 的密码门）。
 *
 * <p><b>这一层才是真正起作用的地方</b>：只把页面锁住、接口不锁，懂一点的人
 * 直接敲 {@code /api/monitor/balance} 照样能拿到余额 —— 锁页面等于没锁。
 * 所以 {@code /api/monitor/**} 除 {@code /auth} 之外，全部要求带
 * {@value #TOKEN_HEADER} 请求头，且令牌有效。
 *
 * <p>{@code /api/monitor/auth} 本身不能要求令牌（不然永远进不去），
 * 它由 {@link com.example.backend.config.WebMvcConfig} 里 exclude 掉。
 */
public class MonitorAuthInterceptor implements HandlerInterceptor {

    /** 前端把密码换来的令牌放在这个头里。 */
    public static final String TOKEN_HEADER = "X-Monitor-Token";

    private final MonitorAccessService accessService;
    private final ObjectMapper objectMapper;

    public MonitorAuthInterceptor(MonitorAccessService accessService, ObjectMapper objectMapper) {
        this.accessService = accessService;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        // 没配密码 = 这一页不开放。宁可打不开，也不要"忘配就公网裸奔"。
        if (!accessService.enabled()) {
            write(response, HttpStatus.FORBIDDEN, ResponseCode.FORBIDDEN.getCode(),
                    "监控页未开启（服务器未配置访问密码）");
            return false;
        }
        if (accessService.isValidToken(request.getHeader(TOKEN_HEADER))) {
            return true;
        }
        write(response, HttpStatus.UNAUTHORIZED, ResponseCode.UNAUTHORIZED.getCode(),
                "监控页未验证或验证已过期，请重新输入访问密码");
        return false;
    }

    private void write(HttpServletResponse response, HttpStatus status, int code, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ResponseResult.fail(code, message)));
    }
}
