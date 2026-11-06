package com.fudan.csp.dnotify.api.dto;

import java.util.List;

import com.fudan.csp.dnotify.application.CreateTemplateCommand;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code POST /templates} 请求体（契约 components.schemas.CreateTemplateRequest）。
 */
public record CreateTemplateRequest(

        @NotBlank
        @Pattern(regexp = "^[A-Z][A-Z0-9_]{2,63}$",
                 message = "模板码必须是大写下划线，如 SEAT_REMIND_BEFORE")
        String code,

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
        List<String> variables) {

    public CreateTemplateCommand toCommand() {
        return new CreateTemplateCommand(code, name, subject, body, variables);
    }
}
