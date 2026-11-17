package com.fudan.csp.dnotify.application;

import java.time.Instant;
import java.util.List;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.Recipient;

/**
 * 消息视图（对外返回，对应契约 components.schemas.Message）。
 *
 * <p>放在 application 层而非直接返回实体，避免 api 层依赖 infrastructure。</p>
 */
public record MessageView(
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
}
