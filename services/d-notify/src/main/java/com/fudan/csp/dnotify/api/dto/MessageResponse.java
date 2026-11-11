package com.fudan.csp.dnotify.api.dto;

import java.time.Instant;
import java.util.List;

import com.fudan.csp.dnotify.application.MessageView;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.Recipient;

/**
 * {@code POST /messages} 响应体（契约 components.schemas.Message）。
 */
public record MessageResponse(
        String messageId,
        String bizKey,
        String templateCode,
        Channel channel,
        MessageStatus status,
        List<Recipient> recipients,
        String subject,
        String body,
        Instant scheduledAt,
        Instant sentAt,
        int attemptCount,
        Instant nextRetryAt,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {

    public static MessageResponse from(MessageView v) {
        return new MessageResponse(
                v.messageId(), v.bizKey(), v.templateCode(),
                v.channel(), v.status(), v.recipients(),
                v.subject(), v.body(),
                v.scheduledAt(), v.sentAt(),
                v.attemptCount(), v.nextRetryAt(), v.lastError(),
                v.createdAt(), v.updatedAt());
    }
}
