package com.fudan.csp.dnotify.application;

import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageEntity;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageRepository;
import com.fudan.csp.dnotify.infrastructure.channel.ChannelRouter;

/** Durable lease is committed before SMTP; transport runs without a database transaction. */
@Service
public class ExternalDelivery {
    private final NotifyMessageRepository messages;
    private final ChannelRouter router;
    private final DeliveryAttempts attempts;
    private final Clock clock;
    private final RetryPolicy retry;
    private final TransactionTemplate tx;
    public ExternalDelivery(NotifyMessageRepository messages, ChannelRouter router, DeliveryAttempts attempts,
                            Clock clock, RetryPolicy retry, PlatformTransactionManager manager) {
        this.messages = messages; this.router = router; this.attempts = attempts; this.clock = clock; this.retry = retry;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public void afterCommit(String id) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { deliver(id); }
        });
    }
    public void deliver(String id) {
        NotifyMessageEntity message = tx.execute(status -> {
            var row = messages.findForUpdateByMessageId(id).orElseThrow();
            var now = clock.instant();
            if (row.getStatus() == MessageStatus.SENT || row.getStatus() == MessageStatus.CANCELLED
                    || row.getStatus() == MessageStatus.FAILED && row.getNextRetryAt() == null
                    || row.getDeliveryClaimUntil() != null && row.getDeliveryClaimUntil().isAfter(now)
                    || row.getStatus() == MessageStatus.SCHEDULED && row.getScheduledAt().isAfter(now)
                    || row.getStatus() == MessageStatus.FAILED && row.getNextRetryAt() != null
                        && row.getNextRetryAt().isAfter(now)) return null;
            row.setDeliveryClaim(UUID.randomUUID().toString());
            row.setDeliveryClaimUntil(now.plusSeconds(120));
            row.setStatus(MessageStatus.FAILED);
            row.setAttemptCount(row.getAttemptCount() + 1);
            row.setNextRetryAt(row.getDeliveryClaimUntil());
            row.setUpdatedAt(now);
            messages.saveAndFlush(row);
            return row;
        });
        if (message == null) return;
        Channel requested = message.getRequestedChannel() == null ? message.getChannel() : message.getRequestedChannel();
        var candidates = router.candidates(requested, message.getRecipients());
        NotificationChannel.DeliveryResult result = NotificationChannel.DeliveryResult.failure("渠道不可用：" + requested);
        Channel actual = requested;
        for (var candidate : candidates) {
            actual = candidate.channel();
            var addresses = message.getRecipients().stream().map(r ->
                    candidate.channel() == Channel.EMAIL ? r.email() : r.address()).toList();
            result = ChannelDelivery.send(candidate, new NotificationChannel.DeliveryTarget(
                    message.getSubjectRendered(), message.getBodyRendered(), addresses), id);
            var recordedResult = result;
            var recordedChannel = actual;
            tx.executeWithoutResult(status -> attempts.record(id, recordedChannel, recordedResult.success(),
                    recordedResult.error(), clock.instant()));
            if (result.success()) break;
        }
        var finalResult = result;
        var finalChannel = actual;
        tx.executeWithoutResult(status -> {
            var row = messages.findForUpdateByMessageId(id).orElseThrow();
            if (!message.getDeliveryClaim().equals(row.getDeliveryClaim())) return;
            var now = clock.instant();
            row.setChannel(finalChannel);
            row.setStatus(finalResult.success() ? MessageStatus.SENT : MessageStatus.FAILED);
            row.setSentAt(finalResult.success() ? now : null);
            row.setLastError(finalResult.error());
            row.setNextRetryAt(finalResult.success() ? null : retry.nextAttempt(row.getAttemptCount(), now));
            row.setDeliveryClaim(null); row.setDeliveryClaimUntil(null); row.setUpdatedAt(now);
        });
    }
}
