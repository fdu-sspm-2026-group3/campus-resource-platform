package com.fudan.csp.m1seat.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class SearchExceptionHandler {
    @ExceptionHandler(SearchFailure.class)
    public ResponseEntity<ApiError> failure(SearchFailure e,HttpServletRequest r) {
        return ResponseEntity.status(e.status()).body(new ApiError(e.code(),e.getMessage(),
                (String)r.getAttribute("traceId"),e.details()));
    }
    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            java.time.DateTimeException.class})
    public ResponseEntity<ApiError> invalid(Exception e,HttpServletRequest r) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","参数格式或取值错误",r));
    }
    @ExceptionHandler(org.springframework.dao.CannotAcquireLockException.class)
    public ResponseEntity<ApiError> busy(Exception e,HttpServletRequest r) {
        return ResponseEntity.status(503).body(ApiError.of("UPSTREAM_UNAVAILABLE","预约服务繁忙，请使用相同请求键重试",r));
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e,HttpServletRequest r) {
        org.slf4j.LoggerFactory.getLogger(getClass()).error("请求失败 traceId={} exception={}",
                r.getAttribute("traceId"),e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(ApiError.of("INTERNAL_ERROR","服务内部错误",r));
    }
}
