package com.fudan.csp.dnotify.api.dto;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import com.fudan.csp.dnotify.application.CreateMessageCommand;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.Recipient;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code POST /messages} 请求体（契约 components.schemas.CreateMessageRequest）。
 */
public record CreateMessageRequest(

        @NotBlank
        @Size(max = 200)
        String bizKey,

        @NotBlank
        @Pattern(regexp = "^[A-Z][A-Z0-9_]{2,63}$",
                 message = "模板码必须是大写下划线，如 SEAT_REMIND_BEFORE")
        String templateCode,

        Channel channel,

        @NotEmpty
        @Size(max = 100)
        List<@NotNull @Valid Recipient> recipients,

        @NotNull
        Map<String, String> variables,

        OffsetDateTime scheduledAt) {

    public CreateMessageCommand toCommand() {
        return new CreateMessageCommand(
                bizKey,
                templateCode,
                channel,
                recipients,
                variables,
                scheduledAt == null ? null : scheduledAt.toInstant());
    }

    /** 供 Controller 判断是否有排期时间。 */
    public Instant scheduledInstant() {
        return scheduledAt == null ? null : scheduledAt.toInstant();
    }
}
