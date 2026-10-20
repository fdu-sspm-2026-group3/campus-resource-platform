package com.fudan.csp.dnotify.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.fudan.csp.dnotify.api.dto.ErrorResponse;
import com.fudan.csp.dnotify.domain.NotifyException;

/**
 * 统一异常转换（AGENTS.md R-13）。
 *
 * <p>禁止把 Java 异常栈或 SQL 错误返回给调用方：未知异常一律转
 * {@code INTERNAL_ERROR}，详细信息只写服务端日志。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(NotifyException.class)
    public ResponseEntity<ErrorResponse> handleNotify(NotifyException e) {
        return ResponseEntity.status(e.httpStatus())
                .body(new ErrorResponse(e.code().name(), e.getMessage(), traceId(), e.details()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        Map<String, Object> details = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors().forEach(fe ->
                details.put(fe.getField(), Objects.toString(fe.getDefaultMessage(), "invalid")));
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("INVALID_ARGUMENT", "参数校验失败", traceId(), details));
    }

    @ExceptionHandler({MissingRequestHeaderException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorResponse> handleBadRequest(Exception e) {
        return ResponseEntity.badRequest()
                .body(ErrorResponse.of("INVALID_ARGUMENT", e.getMessage(), traceId()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e) {
        log.error("未预期错误", e);
        return ResponseEntity.status(500)
                .body(ErrorResponse.of("INTERNAL_ERROR", "服务内部错误", traceId()));
    }

    private static String traceId() {
        // TODO: 接入 X-Request-Id / MDC 后改为透传调用方的追踪 ID
        return UUID.randomUUID().toString();
    }
}
