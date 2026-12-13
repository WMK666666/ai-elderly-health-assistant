package com.example.backend.common;

import com.example.backend.service.monitor.ApiFailureCounter;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GlobalExceptionHandlerTest {

    /** ⚠️ 计数器和 handler 必须是同一个实例，否则断言看不到 handler 记的那一笔。 */
    private final ApiFailureCounter counter = new ApiFailureCounter();

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(counter);

    @Test
    void businessExceptionUsesBusinessCodeAndDoesNotExposeStackTrace() {
        ResponseEntity<ResponseResult<Void>> response = handler.handleBusiness(
                new BusinessException(ResponseCode.PARAM_ERROR, "invalid request"));

        assertEquals(400, response.getStatusCodeValue());
        assertNotNull(response.getBody());
        assertEquals(400, response.getBody().getCode());
        assertEquals("invalid request", response.getBody().getMessage());
    }

    @Test
    void unexpectedExceptionUsesGenericMessage() {
        ResponseEntity<ResponseResult<Void>> response = handler.handleUnexpected(
                new IllegalStateException("database password"), null);

        assertEquals(500, response.getStatusCodeValue());
        assertNotNull(response.getBody());
        assertEquals(ResponseCode.INTERNAL_ERROR.getMessage(), response.getBody().getMessage());
    }

    /**
     * 监控页「近期异常」里那个 5xx 数字，唯一的来源就是这里的兜底分支。
     * <p>
     * 这条断言钉的是<b>口径</b>：真没接住的异常才算故障；业务拒绝（4xx）不算。
     * 少了它，以后谁把 recordServer5xx 挪到 handleBusiness 里，页面上的 5xx 就会虚高，
     * 而单看接口行为完全正常 —— 查起来会非常费劲。
     */
    @Test
    void onlyUnexpectedExceptionCountsAsServerError() {
        handler.handleBusiness(new BusinessException(ResponseCode.PARAM_ERROR, "invalid request"));
        assertEquals(0L, server5xx(), "4xx 业务拒绝不算服务端错误");

        handler.handleUnexpected(new IllegalStateException("boom"), null);
        assertEquals(1L, server5xx(), "兜底分支必须记一笔");
    }

    /**
     * 参数格式错（`?elderId=abc`）必须是 400，而且<b>不许算进故障数</b>。
     * <p>
     * 2026-10-26 少爷拍板：这类错原来落到兜底分支回「系统内部错误」，
     * 既误导排查方向（明明是调用方填错），又把 5xx 这个数字搅浑。
     */
    @Test
    void typeMismatchIsClientErrorAndNotCounted() throws NoSuchMethodException {
        MethodArgumentTypeMismatchException exception = new MethodArgumentTypeMismatchException(
                "abc", Long.class, "elderId", parameterOf(), null);

        ResponseEntity<ResponseResult<Void>> response = handler.handleTypeMismatch(exception);

        assertEquals(400, response.getStatusCodeValue());
        assertNotNull(response.getBody());
        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getBody().getCode());
        assertNotNull(response.getBody().getMessage());
        assertTrue(response.getBody().getMessage().contains("elderId"),
                "要说清是哪个参数不对，否则调用方只能一个个试");
        assertEquals(0L, server5xx(), "调用方填错参数不能算服务端故障");
    }

    /**
     * 发坏的 JSON 也是调用方的问题（400），而且<b>不许回原始解析消息</b>
     * ——「Unexpected end-of-input within/between Object entries」是给程序员看的。
     */
    @Test
    void unreadableBodyIsClientErrorAndNotCounted() {
        ResponseEntity<ResponseResult<Void>> response = handler.handleUnreadableBody(
                new HttpMessageNotReadableException("JSON parse error: Unexpected end-of-input"));

        assertEquals(400, response.getStatusCodeValue());
        assertNotNull(response.getBody());
        assertEquals("请求内容格式不对", response.getBody().getMessage(),
                "原始解析消息会暴露内部字段名，不许直接透出去");
        assertEquals(0L, server5xx(), "调用方发坏内容不能算服务端故障");
    }

    /** 造一个 MethodParameter：Spring 的异常构造器要它，而它只能从一个真方法上取。 */    private static MethodParameter parameterOf() throws NoSuchMethodException {
        Method method = GlobalExceptionHandlerTest.class.getDeclaredMethod("sampleEndpoint", Long.class);
        return new MethodParameter(method, 0);
    }

    @SuppressWarnings("unused")
    private void sampleEndpoint(Long elderId) {
        // 只为造 MethodParameter，不会被调用
    }

    private long server5xx() {
        Object totals = counter.recent(5).get("totals");
        Object value = ((Map<?, ?>) totals).get("server5xx");
        return ((Number) value).longValue();
    }
}
