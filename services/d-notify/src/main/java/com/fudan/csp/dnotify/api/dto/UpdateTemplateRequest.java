package com.fudan.csp.dnotify.api.dto;

import java.util.List;

import com.fudan.csp.dnotify.application.UpdateTemplateCommand;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * {@code PUT /templates/{templateCode}} 请求体（契约 components.schemas.UpdateTemplateRequest）。
 *
 * <p>不含 {@code code}：模板码是身份，创建后不可变；请求体里即便带上也会被
 * Jackson 忽略。{@code enabled} 是可选字段，省略时保持原值（GAP-041）。</p>
 */
public record UpdateTemplateRequest(

        @NotBlank
        @Size(max = 100)
        String name,

        @NotBlank
        @Size(max = 200)
        String subject,

        @NotBlank
        @Size(max = 4000)
        String body,

        @NotNull
        List<String> variables,

        Boolean enabled) {

    public UpdateTemplateCommand toCommand() {
        return new UpdateTemplateCommand(name, subject, body, variables, enabled);
    }
}
