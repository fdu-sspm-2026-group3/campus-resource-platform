package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.SubmissionConflictException;
import com.fudan.csp.m2room.application.SubmissionInputException;
import com.fudan.csp.m2room.application.SubmissionReadException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RoomBookingSubmissionController.class)
public class SubmissionExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(SubmissionExceptionHandler.class);

    @ExceptionHandler({SubmissionInputException.class, HttpMessageNotReadableException.class,
            HttpMediaTypeNotSupportedException.class})
    ResponseEntity<SecurityError> invalid(Exception failure, HttpServletRequest request) {
        return error(400, "INVALID_ARGUMENT", "申请参数、日期或时长不符合要求", request);
    }

    @ExceptionHandler(SubmissionReadException.class)
    ResponseEntity<SecurityError> upstream(SubmissionReadException failure, HttpServletRequest request) {
        return error(failure.status(), failure.code(), failure.getMessage(), request);
    }

    @ExceptionHandler(SubmissionConflictException.class)
    ResponseEntity<SecurityError> conflict(SubmissionConflictException failure, HttpServletRequest request) {
        return error(409, failure.code(), failure.getMessage(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<SecurityError> internal(Exception failure, HttpServletRequest request) {
        // SQL 和反序列化异常可能包含联系方式；只记录类型及本次追踪号。
        LOG.warn("submission failed traceId={} errorType={}", request.getAttribute("traceId"), failure.getClass().getSimpleName());
        return error(500, "INTERNAL_ERROR", "申请暂时无法保存，请稍后重试", request);
    }

    private ResponseEntity<SecurityError> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new SecurityError(code, message,
                (String) request.getAttribute("traceId"), Map.of()));
    }
}
