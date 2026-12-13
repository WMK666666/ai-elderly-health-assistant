package com.example.backend.service.monitor;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;

/**
 * 给每个 AI 请求贴上「入口」标签，并补记「规则层直接答、没花钱」的那些请求。
 * <p>
 * <b>为什么需要补记：</b> 老人说「我吃了」，规则层直接就把账销了，一次模型都没调。
 * 如果只记模型调用，监控页上的「今日请求数」会比真实少一大截 ——
 * 您会误以为系统只服务了十几次，或者误以为语音便宜得离谱。
 * <p>
 * <b>为什么只对同步入口补记：</b> SSE 问答（{@code rag.stream}）在另一个线程池里跑完，
 * 本过滤器返回时它还没开始；在这里补记会和时间线错位。流式那条链路由
 * {@code chatStream} 自己记账。
 * <p>
 * <b>为什么排在最后（LOWEST_PRECEDENCE）：</b> 要等 Spring Security 把身份放进上下文之后，
 * 才拿得到 userId。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AiEntryFilter extends OncePerRequestFilter {

    /** 这些入口可能被规则层直接答完，需要兜底补一行 rule。 */
    private static final Set<String> RULE_CAPABLE = Set.of("voice.command", "voice.confirm", "rag.ask");

    private final AiUsageRecorder recorder;

    public AiEntryFilter(AiUsageRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String entry = resolveEntry(request);
        if (entry == null) {
            filterChain.doFilter(request, response);
            return;
        }

        long startedAt = System.currentTimeMillis();
        AiUsageContext.begin(entry, currentUserId());
        try {
            filterChain.doFilter(request, response);
        } finally {
            try {
                if (AiUsageContext.modelCalls() == 0 && RULE_CAPABLE.contains(entry)) {
                    recorder.recordRuleAnswered(entry, AiUsageContext.userId(),
                            (int) (System.currentTimeMillis() - startedAt));
                }
            } finally {
                AiUsageContext.clear();
            }
        }
    }

    /** 只认这几个入口；其余请求（含静态资源、普通 CRUD）一律不碰，不在热路径上加判断。 */
    private static String resolveEntry(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return null;
        }
        switch (uri) {
            case "/api/ai/voice/command":
                return "voice.command";
            case "/api/ai/voice/confirm":
                return "voice.confirm";
            case "/api/rag/ask":
                return "rag.ask";
            case "/api/rag/ask/stream":
                return "rag.stream";
            default:
                return null;
        }
    }

    private static Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        return principal instanceof Long ? (Long) principal : null;
    }
}
