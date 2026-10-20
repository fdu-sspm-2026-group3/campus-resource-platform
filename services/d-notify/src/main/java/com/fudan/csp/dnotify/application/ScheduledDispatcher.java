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
 * 定时通知投递器：扫描到期的 {@code SCHEDULED} 消息并投递（REQ-D-015）。
 *
 * <p>时间通过注入的 {@link Clock} 获取，测试中可用 {@code Clock.fixed(...)} 控制
 * （AGENTS.md R-21）。</p>
 *
 * <p>单批最多 100 条，避免一次扫描占用过多内存；投递失败的置为 {@code FAILED} 并记录原因，
 * 由后续重试机制（阶段 1 的 outbox）接手。</p>
 */
@Component
@ConditionalOnProperty(name = "notify.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class ScheduledDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ScheduledDispatcher.class);

    private static final int BATCH_SIZE = 100;

    private final NotifyMessageRepository messages;
    private final ChannelRouter router;
    private final Clock clock;

    public ScheduledDispatcher(NotifyMessageRepository messages, ChannelRouter router, Clock clock) {
        this.messages = messages;
        this.router = router;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${notify.dispatch-interval-ms:60000}")
    @Transactional
    public void dispatchDue() {
        Instant now = clock.instant();
        List<NotifyMessageEntity> due = messages
                .findTop100ByStatusAndScheduledAtLessThanEqualOrderByScheduledAtAsc(
                        MessageStatus.SCHEDULED, now);

        if (due.isEmpty()) {
            return;
        }
        log.debug("到期通知 {} 条，开始投递", due.size());
        due.forEach(m -> deliver(m, now));
    }

    private void deliver(NotifyMessageEntity message, Instant now) {
        NotificationChannel channel = router.resolve(message.getChannel());
        message.setUpdatedAt(now);

        if (channel == null) {
            message.setStatus(MessageStatus.FAILED);
            message.setLastError("渠道不可用：" + message.getChannel());
            log.warn("消息 {} 渠道不可用，置为 FAILED", message.getMessageId());
            return;
        }

        List<String> addresses = message.getRecipients().stream()
                .map(Recipient::address)
                .toList();

        NotificationChannel.DeliveryResult result = channel.send(
                new DeliveryTarget(message.getSubjectRendered(), message.getBodyRendered(), addresses));

        message.setAttemptCount(message.getAttemptCount() + 1);
        if (result.success()) {
            message.setStatus(MessageStatus.SENT);
            message.setSentAt(now);
            message.setLastError(null);
        } else {
            message.setStatus(MessageStatus.FAILED);
            message.setLastError(result.error());
            log.warn("消息 {} 投递失败：{}", message.getMessageId(), result.error());
        }
    }
}
