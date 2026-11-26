package com.fudan.csp.dnotify.application;

import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.domain.Recipient;
import java.util.List;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Per-request actor verified against current identity, never reconstructed from business keys. */
public record NotifyActor(long userId, String service, boolean admin) {
    public static NotifyActor current() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && attributes.getRequest().getAttribute("notifyActor") instanceof NotifyActor actor) return actor;
        throw new NotifyException(ErrorCode.UNAUTHENTICATED, 401, "身份认证失败");
    }
    public void requireSource(String source) {
        if (!admin && (service == null || !service.equals(source))) throw forbidden();
    }
    public void requireRead(String source, List<Recipient> recipients) {
        if (admin) return;
        if (service != null) { requireSource(source); return; }
        if (recipients.stream().noneMatch(r -> Long.valueOf(userId).equals(r.userId()))) throw forbidden();
    }
    public MessageView visible(MessageView view) {
        if (admin || service != null) return view;
        return new MessageView(view.messageId(), view.bizKey(), view.templateCode(), view.channel(),
                view.status(), List.of(new Recipient(userId, null, null)), view.subject(), view.body(),
                view.scheduledAt(), view.sentAt(), view.attemptCount(), view.nextRetryAt(),
                view.lastError(), view.createdAt(), view.updatedAt());
    }
    public static NotifyException forbidden() {
        return new NotifyException(ErrorCode.FORBIDDEN_MISSING_PERMISSION, 403, "缺少权限或消息归属不符");
    }
}
