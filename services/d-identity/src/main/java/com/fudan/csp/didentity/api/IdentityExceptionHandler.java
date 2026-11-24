package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.domain.IdentityException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** 统一异常出口（AGENTS.md R-13）：只暴露稳定错误码，日志仅记录异常类型与 traceId。 */
@RestControllerAdvice
public class IdentityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(IdentityExceptionHandler.class);

    /** 业务失败：错误码与状态由领域层决定，消息面向用户。 */
    @ExceptionHandler(IdentityException.class)
    public ResponseEntity<ApiError> business(IdentityException e, HttpServletRequest request) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.code(), e.getMessage(), request));
    }

    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            ConstraintViolationException.class, MethodArgumentTypeMismatchException.class,
            MissingRequestHeaderException.class, org.springframework.web.bind.MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> invalid(Exception e, HttpServletRequest request) {
        return ResponseEntity.badRequest()
                .body(ApiError.of("INVALID_ARGUMENT", "请求参数或请求头格式错误", request));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> missing(NoResourceFoundException e, HttpServletRequest request) {
        return ResponseEntity.status(404)
                .body(ApiError.of("RESOURCE_NOT_FOUND", "资源不存在", request));
    }

    @ExceptionHandler({org.springframework.dao.DataAccessResourceFailureException.class,
            org.springframework.transaction.CannotCreateTransactionException.class,
            org.springframework.dao.QueryTimeoutException.class})
    public ResponseEntity<ApiError> unavailable(Exception e, HttpServletRequest request) {
        // No durable acknowledgement is possible; let the caller retain its pending intent.
        LOG.warn("持久存储暂不可用 traceId={} exception={}",
                request.getAttribute("traceId"), e.getClass().getName());
        return ResponseEntity.status(503)
                .body(ApiError.of("UPSTREAM_UNAVAILABLE", "持久存储暂不可用，请稍后重试", request));
    }

    @ExceptionHandler(org.springframework.transaction.TransactionSystemException.class)
    public ResponseEntity<ApiError> failedTransaction(
            org.springframework.transaction.TransactionSystemException e, HttpServletRequest request) {
        // Preserve the application failure when the broken connection also prevents rollback.
        Throwable application = e.getApplicationException();
        if (application instanceof org.springframework.dao.DataAccessResourceFailureException
                || application instanceof org.springframework.dao.QueryTimeoutException) {
            return unavailable(e, request);
        }
        return unexpected(e, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e, HttpServletRequest request) {
        // 不把异常信息或堆栈回给调用方，也不记录请求体（可能含凭据）。
        LOG.error("请求失败 traceId={} exception={}", request.getAttribute("traceId"), e.getClass().getName());
        return ResponseEntity.status(500)
                .body(new ApiError("INTERNAL_ERROR", "服务内部错误",
                        (String) request.getAttribute("traceId"), Map.of()));
    }
}
