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
    @ExceptionHandler({Missing.class, NoResourceFoundException.class})
    public ResponseEntity<ApiError> missing(Exception e, HttpServletRequest request) {
        return ResponseEntity.status(404).body(ApiError.of("RESOURCE_NOT_FOUND", "资源不存在或已注销", request));
    }
    @ExceptionHandler({ConstraintViolationException.class, MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> invalid(Exception e, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT", "请求参数格式或取值错误", request));
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e, HttpServletRequest request) {
        LOG.error("查询失败 traceId={} exception={}", request.getAttribute("traceId"), e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(ApiError.of("INTERNAL_ERROR", "服务内部错误", request));
    }
}
