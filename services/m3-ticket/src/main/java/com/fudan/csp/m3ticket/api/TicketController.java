package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.application.ReportTicketService;
import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3 工单接口（基础路径 {@code /api/m3/v1}，见契约 {@code servers}）。
 */
@RestController
@RequestMapping("/api/m3/v1")
public class TicketController {

    private static final int KEY_MIN_LENGTH = 8;
    private static final int KEY_MAX_LENGTH = 128;

    private final ReportTicketService service;
    private final ObjectMapper json;

    public TicketController(ReportTicketService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /**
     * 上报故障（REQ-M3-001）。
     *
     * <p>上报人取自 JWT 的 {@code sub}，<b>不接受</b>请求体传入 ——
     * 否则任何人都能以他人名义报修（契约 §5）。</p>
     */
    @PostMapping("/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    public TicketCreatedResponse report(
            @Valid @RequestBody ReportTicketRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        requireValidKey(idempotencyKey);
        ReportTicketCommand command = new ReportTicketCommand(
                currentUserId(jwt),
                request.roomId(),
                request.seatId(),
                request.category(),
                request.description(),
                request.images(),
                request.contactPhone());
        return TicketCreatedResponse.from(
                service.report(command, idempotencyKey, serialize(request)));
    }

    private static void requireValidKey(String idempotencyKey) {
        if (idempotencyKey.length() < KEY_MIN_LENGTH || idempotencyKey.length() > KEY_MAX_LENGTH) {
            throw new InvalidArgumentException(
                    "Idempotency-Key 长度必须在 " + KEY_MIN_LENGTH + "~" + KEY_MAX_LENGTH + " 之间",
                    Map.of("length", idempotencyKey.length()));
        }
    }

    private static long currentUserId(Jwt jwt) {
        String subject = jwt == null ? null : jwt.getSubject();
        try {
            return Long.parseLong(subject);
        } catch (RuntimeException e) {
            // 签名有效但主体不是用户 ID：既不能当匿名放行，也不能落到 500
            throw new InvalidArgumentException("令牌主体不是合法的用户 ID");
        }
    }

    private String serialize(ReportTicketRequest request) {
        try {
            return json.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化请求体用于幂等指纹", e);
        }
    }
}
