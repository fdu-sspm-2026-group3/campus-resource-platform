package com.fudan.csp.dnotify.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryTarget;
import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageEntity;
import com.fudan.csp.dnotify.infrastructure.MessageCreationLock;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageRepository;
import com.fudan.csp.dnotify.infrastructure.NotifyTemplateEntity;
import com.fudan.csp.dnotify.infrastructure.NotifyTemplateRepository;
import com.fudan.csp.dnotify.infrastructure.channel.ChannelRouter;
import jakarta.persistence.EntityManager;

/**
 * 通知创建与投递（REQ-D-012）。
 *
 * <p><b>关于事务边界</b>：LOG 渠道是本地日志操作，放在事务内无副作用。
 * 接入真实 EMAIL 时（G3-32）必须改为「先提交落库 → 事务外投递 → 更新状态」，
 * 避免外部调用长时间占用数据库连接与行锁。</p>
 */
@Service
public class MessageService {

    private final NotifyTemplateRepository templates;
    private final NotifyMessageRepository messages;
    private final ChannelRouter router;
    private final TemplateRenderer renderer;
    private final Clock clock;
    private final RetryPolicy retryPolicy;
    private final MessageCreationLock creationLock;
    private final RequestFingerprint fingerprints;
    private final EntityManager entityManager;
    private final ExternalDelivery external;
    private final DeliveryAttempts attempts;

    public MessageService(NotifyTemplateRepository templates,
                          NotifyMessageRepository messages,
                          ChannelRouter router,
                          TemplateRenderer renderer,
                          Clock clock,
                          RetryPolicy retryPolicy,
                          MessageCreationLock creationLock,
                          RequestFingerprint fingerprints,
                          EntityManager entityManager, ExternalDelivery external, DeliveryAttempts attempts) {
        this.templates = templates;
        this.messages = messages;
        this.router = router;
        this.renderer = renderer;
        this.clock = clock;
        this.retryPolicy = retryPolicy;
        this.creationLock = creationLock;
        this.fingerprints = fingerprints;
        this.entityManager = entityManager;
        this.external = external;
        this.attempts = attempts;
    }

    /**
     * 创建并投递通知。
     *
     * <p><b>为什么 {@code noRollbackFor = NotifyException.class}</b>：
     * 渠道不可用时契约要求"消息落库为 FAILED 并进入重试队列"，同时返回 503。
     * 若用默认回滚规则，抛异常会把刚保存的 FAILED 行一并回滚——
     * 调用方拿到 503，事后却查不到任何记录，渠道恢复后也不会补发，
     * 等于静默丢弃（GAP-021）。因此显式声明该异常不触发回滚。
     * 真正的脏数据风险由"发之前先校验"（模板存在、变量齐全、停用检查）
     * 挡住，走到落库这一步时记录本身是合法的。</p>
     */
    @Transactional(noRollbackFor = NotifyException.class)
    public CreateResult create(CreateMessageCommand cmd) {
        NotifyActor actor = NotifyActor.current();
        if (actor.service() == null) throw NotifyActor.forbidden();
        creationLock.acquire(cmd.bizKey());
        String fingerprint = fingerprints.current(cmd);

        // ---- 幂等：同一 bizKey 只处理一次（REQ-D-012 / R-12）------------------
        var existing = messages.findByBizKey(cmd.bizKey());
        if (existing.isPresent()) {
            NotifyMessageEntity prev = existing.get();
            actor.requireSource(prev.getSourceService());
            String stored = prev.getRequestFingerprint();
            boolean matches = stored.startsWith("v2:") ? stored.equals(fingerprint)
                    : stored.equals(fingerprints.legacy(cmd)) && legacyScheduleMatches(prev, cmd);
            if (!matches) {
                throw NotifyException.idempotencyConflict(cmd.bizKey());
            }
            return new CreateResult(toView(prev), true);
        }

        var template = templates.findByCode(cmd.templateCode())
                .orElseThrow(() -> NotifyException.templateNotFound(cmd.templateCode()));

        // ---- 模板停用：新消息一律拒绝，不落库不发送（GAP-041）------------------
        // 已受理的 SCHEDULED 消息不受影响：它们保存的是渲染后的正文，
        // 调度器投递时不再回查模板，因此停用不会吞掉已经答应的提醒。
        if (!template.isEnabled()) {
            throw NotifyException.templateDisabled(cmd.templateCode());
        }

        // ---- 模板变量校验：缺失即拒绝，绝不发送半成品（REQ-D-014）--------------
        TemplateRenderer.validateDefinition(template.getSubject(), template.getBody(), template.getVariables());
        validateVariables(template, cmd.variables());

        var text = DefaultBusinessCopy.render(actor.service(), cmd.bizKey(), template, cmd.variables(),
                new DefaultBusinessCopy.Text(renderer.render(template.getSubject(), cmd.variables()),
                        renderer.render(template.getBody(), cmd.variables())));
        String subject = text.subject();
        String body = text.body();

        Channel requested = cmd.channel() == null ? Channel.AUTO : cmd.channel();
        var candidates = router.candidates(requested, cmd.recipients());
        NotificationChannel channel = candidates.isEmpty() ? null : candidates.get(0);

        Instant now = clock.instant();
        boolean scheduled = cmd.scheduledAt() != null && cmd.scheduledAt().isAfter(now);

        NotifyMessageEntity entity = new NotifyMessageEntity();
        entity.setMessageId(newMessageId());
        entity.setBizKey(cmd.bizKey());
        entity.setSourceService(actor.service());
        entity.setTemplateCode(cmd.templateCode());
        entity.setChannel(channel == null ? requested : channel.channel());
        entity.setRequestedChannel(requested);
        entity.setRecipients(cmd.recipients());
        entity.setVariables(cmd.variables());
        entity.setSubjectRendered(subject);
        entity.setBodyRendered(body);
        entity.setRequestFingerprint(fingerprint);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        // 保留原排期，即使已经到期；重放时不从状态倒推。
        entity.setScheduledAt(cmd.scheduledAt());

        if (scheduled) {
            // 定时：只落库，由 ScheduledDispatcher 到期投递（REQ-D-015）
            entity.setStatus(MessageStatus.SCHEDULED);
            entity.setAttemptCount(0);
            return persistedResult(entity);
        }

        if (candidates.stream().anyMatch(router::external)) {
            entity.setStatus(MessageStatus.FAILED);
            entity.setNextRetryAt(now);
            var persisted = persistedResult(entity);
            external.afterCommit(entity.getMessageId());
            return persisted;
        }

        // ---- 渠道不可用：落库为 FAILED 并排队，而不是只抛 503（REQ-D-017 / GAP-021）--
        // 契约承诺"消息已落库为 FAILED 并进入重试队列"。此前直接抛异常、不落库，
        // 调用方拿到的 503 只说明"这次没发出去"，事后查不到任何痕迹，
        // 渠道修好后也不会有补发——等于静默丢弃。
        if (channel == null) {
            entity.setStatus(MessageStatus.FAILED);
            entity.setAttemptCount(1);
            entity.setLastError("渠道不可用：" + requested);
            entity.setNextRetryAt(retryPolicy.nextAttempt(1, now));
            messages.save(entity);
            throw new NotifyException(ErrorCode.CHANNEL_UNAVAILABLE, 503,
                    "渠道不可用：" + requested + "，消息已落库为 FAILED 并进入重试队列，"
                            + "调用方应降级且不阻断主流程（REQ-D-017）",
                    java.util.Map.of("channel", requested.name(),
                            "messageId", entity.getMessageId()));
        }

        entity.setStatus(MessageStatus.SENT);
        entity.setSentAt(now);
        entity.setAttemptCount(1);

        messages.saveAndFlush(entity);
        NotificationChannel.DeliveryResult result = NotificationChannel.DeliveryResult.failure("渠道不可用");
        for (var candidate : candidates) {
            entity.setChannel(candidate.channel());
            List<String> addresses = cmd.recipients().stream().map(r ->
                    candidate.channel() == Channel.EMAIL ? r.email() : r.address()).toList();
            result = ChannelDelivery.send(candidate, new DeliveryTarget(subject, body, addresses), entity.getMessageId());
            attempts.record(entity.getMessageId(), candidate.channel(), result.success(), result.error(), now);
            if (result.success()) break;
        }

        if (!result.success()) {
            // 投递失败同样进入重试队列，不静默丢弃
            entity.setStatus(MessageStatus.FAILED);
            entity.setLastError(result.error());
            entity.setSentAt(null);
            entity.setNextRetryAt(retryPolicy.nextAttempt(1, now));
        }

        return persistedResult(entity);
    }

    private CreateResult persistedResult(NotifyMessageEntity entity) {
        NotifyMessageEntity saved = messages.saveAndFlush(entity);
        // 使用数据库保存的微秒值，保证首次和重放回执一致。
        entityManager.refresh(saved);
        return new CreateResult(toView(saved), false);
    }

    // --------------------------------------------------------------------------
    // 查询（REQ-D-016）
    // --------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public MessageView findById(String messageId) {
        NotifyActor actor = NotifyActor.current();
        return messages.findByMessageId(messageId)
                .map(entity -> {
                    actor.requireRead(entity.getSourceService(), entity.getRecipients());
                    return actor.visible(toView(entity));
                })
                .orElseThrow(() -> NotifyException.messageNotFound(messageId));
    }

    /**
     * 取消尚未发送的定时通知（REQ-D-015）。
     *
     * <p>只允许 {@code SCHEDULED} → {@code CANCELLED}；已发送或已取消的一律 409，
     * 避免调用方误以为"撤回了"而实际已经发出。</p>
     */
    @Transactional
    public MessageView cancel(String messageId) {
        NotifyActor actor = NotifyActor.current();
        NotifyMessageEntity entity = messages.findForUpdateByMessageId(messageId)
                .orElseThrow(() -> NotifyException.messageNotFound(messageId));
        actor.requireSource(entity.getSourceService());

        if (entity.getStatus() != MessageStatus.SCHEDULED) {
            throw NotifyException.notCancellable(messageId, entity.getStatus().name());
        }

        entity.setStatus(MessageStatus.CANCELLED);
        entity.setUpdatedAt(clock.instant());
        messages.save(entity);
        return toView(entity);
    }

    @Transactional(readOnly = true)
    public Page<MessageView> search(String bizKey, String status, String channel,
                                    Long recipientUserId, String businessKind, Long businessId, int page, int size) {
        NotifyActor actor = NotifyActor.current();
        String reference = null;
        if (businessKind != null || businessId != null) {
            if (!actor.admin()) throw NotifyActor.forbidden();
            if (!NotificationTarget.valid(businessKind, businessId)) {
                throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "业务类型和正整数编号必须成对提供");
            }
            reference = businessKind + ":" + businessId;
        }
        if (!actor.admin() && actor.service() == null) {
            if (recipientUserId != null && recipientUserId != actor.userId()) throw NotifyActor.forbidden();
            recipientUserId = actor.userId();
        }
        Pageable pageable = PageRequest.of(page, size);
        return messages.search(bizKey, status, channel, recipientUserId, actor.service(), reference, pageable)
                .map(entity -> actor.visible(toView(entity)));
    }

    // --------------------------------------------------------------------------

    /**
     * 校验模板声明的变量是否全部提供（REQ-D-014）。
     *
     * <p>空字符串也视为缺失：调用方传 {@code ""} 与不传等价，
     * 都会产出「您的座位 将于 开始」这类半成品。</p>
     */
    private static void validateVariables(NotifyTemplateEntity template, Map<String, String> provided) {
        List<String> required = template.getVariables() == null ? List.of() : template.getVariables();
        List<String> missing = required.stream()
                .filter(v -> provided == null
                        || provided.get(v) == null
                        || provided.get(v).isBlank())
                .toList();
        if (!missing.isEmpty()) {
            throw new NotifyException(ErrorCode.TEMPLATE_VARIABLE_MISSING, 400,
                    "模板变量缺失：" + String.join("、", missing),
                    Map.of("missing", missing, "templateCode", template.getCode()));
        }
    }

    private static String newMessageId() {
        return "ntf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static boolean legacyScheduleMatches(NotifyMessageEntity previous, CreateMessageCommand cmd) {
        if (previous.getScheduledAt() != null) {
            return previous.getScheduledAt().equals(cmd.scheduledAt());
        }
        // 旧版立即发送未存原始过去排期；只允许仍符合当时立即发送语义的重放。
        return cmd.scheduledAt() == null || !cmd.scheduledAt().isAfter(previous.getCreatedAt());
    }

    private static MessageView toView(NotifyMessageEntity e) {
        return new MessageView(
                e.getMessageId(),
                e.getBizKey(),
                e.getTemplateCode(),
                e.getChannel(),
                e.getStatus(),
                e.getRecipients(),
                e.getSubjectRendered(),
                e.getBodyRendered(),
                e.getScheduledAt(),
                e.getSentAt(),
                e.getAttemptCount(),
                e.getNextRetryAt(),
                e.getLastError(),
                e.getCreatedAt(),
                e.getUpdatedAt());
    }
}
