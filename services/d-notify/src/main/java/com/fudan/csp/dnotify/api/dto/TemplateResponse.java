package com.fudan.csp.dnotify.api.dto;

import java.time.Instant;
import java.util.List;

import com.fudan.csp.dnotify.application.TemplateView;

/**
 * 模板响应体（契约 components.schemas.Template）。
 */
public record TemplateResponse(
        String code,
        String name,
        String subject,
        String body,
        List<String> variables,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt) {

    public static TemplateResponse from(TemplateView v) {
        return new TemplateResponse(
                v.code(), v.name(), v.subject(), v.body(),
                v.variables(), v.enabled(), v.createdAt(), v.updatedAt());
    }
}
