package com.example.backend.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import javax.servlet.http.HttpServletRequest;
import javax.validation.ConstraintViolationException;
import java.util.stream.Collectors;

/** Keeps internal exception details out of public API responses. */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 只用来给监控页记一笔「刚才有 500」。
     * <p>
     * ⚠️ 这个类是所有接口的错误出口，改它有全局影响：<b>计数逻辑绝不允许影响原来那次错误的返回</b>。
     * 所以只在兜底分支加了一行内存自增（不查库、不写盘、不抛异常）。
     */
    private final com.example.backend.service.monitor.ApiFailureCounter failureCounter;

    public GlobalExceptionHandler(com.example.backend.service.monitor.ApiFailureCounter failureCounter) {
        this.failureCounter = failureCounter;
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ResponseResult<Void>> handleBusiness(BusinessException exception) {
        return ResponseEntity.status(toHttpStatus(exception.getCode()))
                .body(ResponseResult.fail(exception.getCode(), exception.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ResponseResult<Void>> handleValidation(MethodArgumentNotValidException exception) {
        String message = exception.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining(", "));
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.VALIDATION_ERROR.getCode(), message));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ResponseResult<Void>> handleConstraintViolation(ConstraintViolationException exception) {
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.VALIDATION_ERROR.getCode(), "请求参数校验失败"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ResponseResult<Void>> handleIllegalArgument(IllegalArgumentException exception) {
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.PARAM_ERROR.getCode(), exception.getMessage()));
    }

    /**
     * 参数格式不对（往数字参数里填了字母之类）。
     * <p>
     * <b>为什么单独接住（2026-10-26 少爷拍板）</b>：这类错原来落到最底下的兜底分支，
     * 回一句「系统内部错误」。实测 `?elderId=abc` 就是 500 —— 明明是调用方填错了，
     * 却说得像服务端崩了：既误导排查方向，又把这个数字算进了监控页的「5xx 故障数」，
     * 让真正的故障被手滑的请求淹掉。它不是服务端错误，就该是 400，也不该计数。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ResponseResult<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException exception) {
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.PARAM_ERROR.getCode(),
                        "参数格式不对：" + exception.getName()));
    }

    /** 少传了必填参数 —— 与上一条同理，属于调用方的问题，不是服务端故障。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ResponseResult<Void>> handleMissingParameter(MissingServletRequestParameterException exception) {
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.PARAM_ERROR.getCode(),
                        "缺少参数：" + exception.getParameterName()));
    }

    /**
     * 请求体不是合法 JSON —— 与上面两条同一类：调用方发的东西坏了，不是服务端故障。
     * <p>
     * ⚠️ 刻意<b>不回原始解析消息</b>（「Unexpected end-of-input within/between...」）：
     * 那句话是给程序员看的，且会暴露内部字段名。调用方只需要知道"你发的内容格式不对"。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ResponseResult<Void>> handleUnreadableBody(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest()
                .body(ResponseResult.fail(ResponseCode.PARAM_ERROR.getCode(), "请求内容格式不对"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ResponseResult<Void>> handleUnexpected(Exception exception, HttpServletRequest request) {
        log.error("Unhandled request error", exception);
        // 记一笔就返回，任何情况下都不让它改变这次错误的响应
        try {
            failureCounter.recordServer5xx(
                    request == null ? null : request.getMethod(),
                    // ⚠️ 只取路径，不带查询串：查询串里可能有老人 id 之类的东西
                    request == null ? null : request.getRequestURI(),
                    exception.getClass().getSimpleName(),
                    exception.getMessage());
        } catch (RuntimeException ignored) {
            // 计数失败无所谓，别把"记监控"变成第二个故障
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ResponseResult.fail(ResponseCode.INTERNAL_ERROR));
    }

    private String formatFieldError(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    private HttpStatus toHttpStatus(int code) {
        try {
            return HttpStatus.valueOf(code);
        } catch (IllegalArgumentException ignored) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }
}
