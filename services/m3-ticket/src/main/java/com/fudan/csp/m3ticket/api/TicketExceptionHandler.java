package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 把异常翻译成契约的错误结构（R-13）。
 *
 * <p>三类输入的落点必须一致：Bean Validation 失败、请求体无法反序列化
 * （含枚举值不合法、含未知字段）、缺少必填请求头 —— 都对调用方是"你传错了"，
 * 统一返回 {@code 400 INVALID_ARGUMENT}，而不是让 Spring 默认的
 * {@code /error} 结构漏出去。</p>
 */
@RestControllerAdvice
public class TicketExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(TicketExceptionHandler.class);

    @ExceptionHandler(TicketException.class)
    public ResponseEntity<ApiError> handleTicket(TicketException exception, HttpServletRequest request) {
        ApiError body = ApiError.of(exception.getCode(), exception.getMessage(), request, exception.details());
        return ResponseEntity.status(exception.httpStatus()).body(body);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleInvalidBody(MethodArgumentNotValidException exception,
            HttpServletRequest request) {
        Map<String, Object> fieldErrors = new LinkedHashMap<>();
        List<FieldError> errors = exception.getBindingResult().getFieldErrors();
        errors.forEach(error -> fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage()));
        return invalidArgument(request, "请求体不合法", Map.of("fieldErrors", fieldErrors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException exception,
            HttpServletRequest request) {
        // 不把 Jackson 的原始报文回显出去：里面可能带字段名与内部类型。
        // 但服务端必须留下原因，否则线上只能看到"400 但不知道哪个字段"
        log.debug("请求体无法解析：{} {}", request.getMethod(), request.getRequestURI(), exception);
        return invalidArgument(request, "请求体无法解析：字段缺失、类型不符或含未定义字段", Map.of());
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiError> handleMissingHeader(MissingRequestHeaderException exception,
            HttpServletRequest request) {
        return invalidArgument(request, "缺少必填请求头：" + exception.getHeaderName(),
                Map.of("header", exception.getHeaderName()));
    }

    /**
     * 路径参数类型不符（如 {@code /tickets/abc:dispatch}）。
     *
     * <p>不处理的话会落到 {@link #handleUnexpected} 变成 500 —— 而这是调用方传错了参数，
     * 契约 {@code TicketId} 声明的是 {@code int64}，非数字应当是 400。</p>
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException exception,
            HttpServletRequest request) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("parameter", exception.getName());
        details.put("value", String.valueOf(exception.getValue()));
        return invalidArgument(request, "参数类型不合法：" + exception.getName(), details);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception exception, HttpServletRequest request) {
        log.error("未预期的服务内部错误", exception);
        ApiError body = ApiError.of(ErrorCode.INTERNAL_ERROR.name(), "服务内部错误", request, Map.of());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    private static ResponseEntity<ApiError> invalidArgument(HttpServletRequest request, String message,
            Map<String, Object> details) {
        ApiError body = ApiError.of(ErrorCode.INVALID_ARGUMENT.name(), message, request, details);
        return ResponseEntity.badRequest().body(body);
    }
}
