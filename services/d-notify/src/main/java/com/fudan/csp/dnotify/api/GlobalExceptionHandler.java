package com.fudan.csp.dnotify.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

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
    public ResponseEntity<ErrorResponse> handleNotify(NotifyException e, HttpServletRequest request) {
        return ResponseEntity.status(e.httpStatus())
                .body(new ErrorResponse(NotifyErrorProjection.code(request, e.code().name()),
                        e.getMessage(), traceId(request), e.details()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e, HttpServletRequest request) {
        Map<String, Object> details = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors().forEach(fe ->
                details.put(fe.getField(), Objects.toString(fe.getDefaultMessage(), "invalid")));
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("INVALID_ARGUMENT", "参数校验失败", traceId(request), details));
    }

    @ExceptionHandler({MissingRequestHeaderException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, HttpMessageNotReadableException.class,
            HandlerMethodValidationException.class})
    public ResponseEntity<ErrorResponse> handleBadRequest(Exception e, HttpServletRequest request) {
        return ResponseEntity.badRequest()
                .body(ErrorResponse.of("INVALID_ARGUMENT", "请求参数或 JSON 格式无效", traceId(request)));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ErrorResponse> handleNoRoute(Exception e, HttpServletRequest request) {
        // 必须单独处理：否则会被下面的 Exception 兜底捕获并转成 500，
        // 调用方与契约冒烟会把「接口不存在」误判为「服务内部错误」。
        return ResponseEntity.status(404)
                .body(ErrorResponse.of("RESOURCE_NOT_FOUND", "请求的接口不存在", traceId(request)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("未预期错误", e);
        return ResponseEntity.status(500)
                .body(ErrorResponse.of("INTERNAL_ERROR", "服务内部错误", traceId(request)));
    }

    private static String traceId(HttpServletRequest request) {
        Object trace = request.getAttribute("traceId");
        return trace instanceof String value ? value : UUID.randomUUID().toString();
    }
}
