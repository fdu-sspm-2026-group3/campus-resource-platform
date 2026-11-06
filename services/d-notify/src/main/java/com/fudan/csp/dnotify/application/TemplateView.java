package com.fudan.csp.dnotify.application;

import java.time.Instant;
import java.util.List;

/**
 * 模板视图（对外返回，对应契约 components.schemas.Template）。
 */
public record TemplateView(
        String code,
        String name,
        String subject,
        String body,
        List<String> variables,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt) {
}
