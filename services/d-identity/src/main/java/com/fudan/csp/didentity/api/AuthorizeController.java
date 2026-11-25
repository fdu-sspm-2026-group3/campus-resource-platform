package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.AuthorizeService;
import com.fudan.csp.didentity.application.AuthorizeService.Decision;
import com.fudan.csp.didentity.domain.IdentityException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** REQ-D-003: expose the existing permission check over the v1 HTTP contract. */
@RestController
@RequestMapping("/api/d/identity/v1")
public class AuthorizeController {

    private final AuthorizeService authorization;

    public AuthorizeController(AuthorizeService authorization) {
        this.authorization = authorization;
    }

    @PostMapping("/authorize")
    public Decision authorize(@AuthenticationPrincipal Jwt jwt, @RequestBody JsonNode body,
            @RequestHeader(value = "X-Caller-Service", required = false) String callerService) {
        if (!body.isObject()) {
            throw IdentityException.invalidArgument("请求体必须是 JSON 对象");
        }
        JsonNode subjectId = body.path("subjectId");
        JsonNode permission = body.path("permission");
        JsonNode resource = body.get("resource");
        if (!subjectId.isIntegralNumber() || !subjectId.canConvertToLong() || subjectId.longValue() <= 0
                || !permission.isTextual() || permission.textValue().isBlank()
                || (resource != null && !resource.isObject()) || body.size() != (resource == null ? 2 : 3)) {
            throw IdentityException.invalidArgument("权限查询参数无效");
        }
        // Resource-specific approval rules remain with the business service.
        return authorization.authorize(IdentityPrincipal.subjectId(jwt), subjectId.longValue(),
                permission.textValue(), jwt.getClaimAsString("service"), callerService);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> invalidBody(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT", "请求体格式错误", request));
    }
}
