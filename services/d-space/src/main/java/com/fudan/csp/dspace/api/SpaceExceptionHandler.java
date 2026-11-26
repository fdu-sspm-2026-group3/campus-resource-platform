package com.fudan.csp.dspace.api;

import com.fudan.csp.dspace.domain.SpaceData.Missing;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class SpaceExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(SpaceExceptionHandler.class);
    @ExceptionHandler(com.fudan.csp.dspace.domain.ManagementFailure.class)
    public ResponseEntity<ApiError> management(com.fudan.csp.dspace.domain.ManagementFailure e, HttpServletRequest request) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.code(), "空间管理操作未完成：" + e.code(), request));
    }
    @ExceptionHandler({Missing.class, NoResourceFoundException.class})
    public ResponseEntity<ApiError> missing(Exception e, HttpServletRequest request) {
        return ResponseEntity.status(404).body(ApiError.of("RESOURCE_NOT_FOUND", "资源不存在或已注销", request));
    }
    @ExceptionHandler({ConstraintViolationException.class, MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.bind.MissingRequestHeaderException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            com.fudan.csp.dspace.domain.AvailabilityFailure.Invalid.class})
    public ResponseEntity<ApiError> invalid(Exception e, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT", "请求参数格式或取值错误", request));
    }
    @ExceptionHandler(com.fudan.csp.dspace.domain.AvailabilityFailure.KeyConflict.class)
    public ResponseEntity<ApiError> keyConflict(Exception e, HttpServletRequest request) {
        return ResponseEntity.status(409).body(ApiError.of("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                "该幂等键已用于不同请求", request));
    }
    @ExceptionHandler(com.fudan.csp.dspace.domain.AvailabilityFailure.InvalidActor.class)
    public ResponseEntity<ApiError> invalidActor(Exception e, HttpServletRequest request) {
        return ResponseEntity.status(401).header("WWW-Authenticate", "Bearer")
                .body(ApiError.of("UNAUTHENTICATED", "身份标识无效", request));
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e, HttpServletRequest request) {
        LOG.error("查询失败 traceId={} exception={}", request.getAttribute("traceId"), e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(ApiError.of("INTERNAL_ERROR", "服务内部错误", request));
    }
}
