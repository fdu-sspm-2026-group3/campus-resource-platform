package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.BookingFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackageClasses = RoomBookingController.class)
public class BookingErrorHandler {
    @ExceptionHandler(BookingFailure.class)
    public ResponseEntity<SecurityError> business(BookingFailure failure, HttpServletRequest request) {
        return error(failure.status(), failure.code(), failure.getMessage(), request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<SecurityError> invalid(HttpServletRequest request) {
        return error(400, "INVALID_ARGUMENT", "请求内容无法解析", request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<SecurityError> unexpected(HttpServletRequest request) {
        return error(500, "INTERNAL_ERROR", "申请处理失败，请稍后重试", request);
    }

    private ResponseEntity<SecurityError> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new SecurityError(code, message,
                (String) request.getAttribute("traceId"), Map.of()));
    }
}
