package com.fudan.csp.m1seat.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class SearchExceptionHandler {
    @ExceptionHandler(SearchFailure.class)
    public ResponseEntity<ApiError> failure(SearchFailure e,HttpServletRequest r) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.code(),e.getMessage(),r));
    }
    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> invalid(Exception e,HttpServletRequest r) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","查询参数格式或取值错误",r));
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e,HttpServletRequest r) {
        org.slf4j.LoggerFactory.getLogger(getClass()).error("搜索失败 traceId={} exception={}",
                r.getAttribute("traceId"),e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(ApiError.of("INTERNAL_ERROR","服务内部错误",r));
    }
}
