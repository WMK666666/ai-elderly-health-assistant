package com.example.backend.common;

import com.example.backend.service.monitor.ApiFailureCounter;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 慢请求计数（只看规模，不记路径）。
 *
 * <p>为什么要有：一次请求卡 8 秒，和一次请求报 500，对老人的体感是一样的——"点了没反应"。
 * 但慢请求不会进异常日志，所以很容易被忽略。这里只数个数，页面上能看到"刚才有 3 次超过 3 秒"。
 *
 * <p><b>两个刻意的排除</b>：
 * <ul>
 *   <li>异步请求（SSE 流式问答）不计：{@code SseEmitter} 的连接可以挂 180 秒，
 *       计进去会让"慢请求"这个数字永远不清零，反而盖住真正的卡顿。</li>
 *   <li>阈值 3 秒：知识库问答本身就要几秒，那不算故障。</li>
 * </ul>
 */
public class SlowRequestInterceptor implements HandlerInterceptor {

    private static final String START_ATTR = SlowRequestInterceptor.class.getName() + ".start";

    private final ApiFailureCounter counter;

    public SlowRequestInterceptor(ApiFailureCounter counter) {
        this.counter = counter;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(START_ATTR, System.nanoTime());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception exception) {
        // 异步请求（流式问答）在这里不能按墙钟算：它的连接寿命本来就很长
        if (request.isAsyncStarted()) {
            return;
        }
        Object start = request.getAttribute(START_ATTR);
        if (!(start instanceof Long)) {
            return;
        }
        long costMillis = (System.nanoTime() - (Long) start) / 1_000_000L;
        counter.recordSlow(costMillis);
    }
}
