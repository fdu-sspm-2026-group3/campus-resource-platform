package com.fudan.csp.dnotify.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.Recipient;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 通知消息（表 {@code notify_message}）。
 *
 * <p>{@code bizKey} 唯一，保证同一业务动作只发送一次（REQ-D-012）。
 * {@code requestFingerprint} 用于判定"同键不同请求体"（R-12）。</p>
 */
@Entity
@Table(name = "notify_message")
@Getter
@Setter
@NoArgsConstructor
public class NotifyMessageEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "message_id", nullable = false, length = 64)
    private String messageId;

    @Column(name = "biz_key", nullable = false, length = 200)
    private String bizKey;

    @Column(name = "source_service", length = 32)
    private String sourceService;

    @Column(name = "template_code", nullable = false, length = 64)
    private String templateCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "channel", nullable = false, length = 16)
    private Channel channel;

    @Enumerated(EnumType.STRING)
    @Column(name = "requested_channel", length = 16)
    private Channel requestedChannel;

    @Column(name = "delivery_claim", length = 64)
    private String deliveryClaim;

    @Column(name = "delivery_claim_until")
    private Instant deliveryClaimUntil;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private MessageStatus status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "recipients", nullable = false, columnDefinition = "jsonb")
    private List<Recipient> recipients;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "variables", nullable = false, columnDefinition = "jsonb")
    private Map<String, String> variables;

    @Column(name = "subject_rendered", length = 200)
    private String subjectRendered;

    @Column(name = "body_rendered", columnDefinition = "text")
    private String bodyRendered;

    @Column(name = "request_fingerprint", nullable = false, length = 128)
    private String requestFingerprint;

    @Column(name = "scheduled_at")
    private Instant scheduledAt;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    /**
     * 下一次重试时刻（REQ-D-017 / GAP-021）。
     *
     * <p>{@code FAILED} 且非空 = 仍在重试队列，到点自动重投；
     * {@code FAILED} 且为空 = 重试耗尽，必须人工介入；其余状态恒为空。</p>
     */
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
