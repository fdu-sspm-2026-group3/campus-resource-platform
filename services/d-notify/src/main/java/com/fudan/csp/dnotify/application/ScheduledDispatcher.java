package com.fudan.csp.dnotify.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryTarget;
import com.fudan.csp.dnotify.domain.Recipient;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageEntity;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageRepository;
import com.fudan.csp.dnotify.infrastructure.channel.ChannelRouter;

/**
 * 通知投递器：扫描到期的 {@code SCHEDULED} 消息并投递（REQ-D-015），
 * 并重投到点的失败消息（REQ-D-017 / GAP-021）。
 *
 * <p>时间通过注入的 {@link Clock} 获取，测试中可用 {@code Clock.fixed(...)} 控制
 * （AGENTS.md R-21）。</p>
 *
 * <p>单批最多 100 条，避免一次扫描占用过多内存。投递失败的消息进入重试队列，
 * 按 {@link RetryPolicy} 的退避曲线自动重投，次数耗尽后置 {@code nextRetryAt=null}
 * 留给人工介入——<b>不静默丢弃</b>。</p>
 */
@Component
@ConditionalOnProperty(name = "notify.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class ScheduledDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ScheduledDispatcher.class);

    private final NotifyMessageRepository messages;
    private final ChannelRouter router;
    private final Clock clock;
    private final RetryPolicy retryPolicy;
    private final ExternalDelivery external;
    private final DeliveryAttempts attempts;

    public ScheduledDispatcher(NotifyMessageRepository messages, ChannelRouter router, Clock clock,
                               RetryPolicy retryPolicy, ExternalDelivery external, DeliveryAttempts attempts) {
        this.messages = messages;
        this.router = router;
        this.clock = clock;
        this.retryPolicy = retryPolicy;
        this.external = external; this.attempts = attempts;
    }

    @Scheduled(fixedDelayString = "${notify.dispatch-interval-ms:60000}",
            initialDelayString = "${notify.dispatch-initial-delay-ms:0}")
    @Transactional
    public void dispatchDue() {
        Instant now = clock.instant();

        // 先处理失败重试队列（REQ-D-017 / GAP-021）。
        // 放在定时投递之前：已到期的重试更"旧"，应当先于新到期的定时消息处理。
        retryFailed(now);

        List<NotifyMessageEntity> due = messages
                .findTop100ByStatusAndScheduledAtLessThanEqualOrderByScheduledAtAsc(
                        MessageStatus.SCHEDULED, now);

        if (due.isEmpty()) {
            return;
        }
        log.debug("到期通知 {} 条，开始投递", due.size());
        due.forEach(m -> deliver(m, now));
    }

    /**
     * 扫描到点的失败消息并重投（REQ-D-017 / GAP-021）。
     *
     * <p>只取 {@code next_retry_at} 非空且已到点的：{@code next_retry_at} 为空
     * 表示重试次数已耗尽，那条记录必须留给人工处理，不能被后台悄悄捞起来重试。</p>
     */
    private void retryFailed(Instant now) {
        List<NotifyMessageEntity> retryable =
                messages.findTop100ByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
                        MessageStatus.FAILED, now);

        if (retryable.isEmpty()) {
            return;
        }
        log.debug("待重试通知 {} 条，开始重投", retryable.size());
        retryable.forEach(m -> retry(m, now));
    }

    /** 重投一条失败消息：成功则收工，失败则按退避策略排下一次或彻底放弃。 */
    private void retry(NotifyMessageEntity message, Instant now) {
        var requested = message.getRequestedChannel() == null ? message.getChannel() : message.getRequestedChannel();
        var candidates = router.candidates(requested, message.getRecipients());
        if (candidates.stream().anyMatch(router::external)) {
            external.afterCommit(message.getMessageId());
            return;
        }
        NotificationChannel channel = candidates.isEmpty() ? null : candidates.get(0);
        message.setUpdatedAt(now);
        message.setAttemptCount(message.getAttemptCount() + 1);
        message.setStatus(MessageStatus.FAILED);
        message.setSentAt(null);

        if (channel == null) {
            // 渠道仍然不可用：继续排队，直到次数耗尽
            message.setLastError("渠道不可用：" + message.getChannel());
            message.setNextRetryAt(retryPolicy.nextAttempt(message.getAttemptCount(), now));
            log.warn("消息 {} 重试时渠道仍不可用，尝试次数 {}", message.getMessageId(),
                    message.getAttemptCount());
            return;
        }

        NotificationChannel.DeliveryResult result = NotificationChannel.DeliveryResult.failure("渠道不可用");
        for (var candidate : candidates) {
            message.setChannel(candidate.channel());
            List<String> addresses = message.getRecipients().stream().map(r ->
                    candidate.channel() == com.fudan.csp.dnotify.domain.Channel.EMAIL ? r.email() : r.address()).toList();
            result = ChannelDelivery.send(candidate, new DeliveryTarget(
                    message.getSubjectRendered(), message.getBodyRendered(), addresses), message.getMessageId());
            attempts.record(message.getMessageId(), candidate.channel(), result.success(), result.error(), now);
            if (result.success()) break;
        }

        if (result.success()) {
            message.setStatus(MessageStatus.SENT);
            message.setSentAt(now);
            message.setLastError(null);
            message.setNextRetryAt(null);
            log.info("消息 {} 重试成功（第 {} 次尝试）", message.getMessageId(),
                    message.getAttemptCount());
            return;
        }

        message.setLastError(result.error());
        Instant next = retryPolicy.nextAttempt(message.getAttemptCount(), now);
        message.setNextRetryAt(next);
        if (next == null) {
            log.error("消息 {} 重试次数已耗尽，需人工介入：{}", message.getMessageId(),
                    result.error());
        } else {
            log.warn("消息 {} 重试失败，下次重试 {}", message.getMessageId(), next);
        }
    }

    private void deliver(NotifyMessageEntity message, Instant now) {
        // First scheduled attempts need the same durable failure state as retries.
        retry(message, now);
    }

}
