package com.fudan.csp.dnotify.application;

import java.util.List;

/**
 * 新建模板的入参（application 层命令对象，避免依赖 api 层 DTO）。
 */
public record CreateTemplateCommand(
        String code,
        String name,
        String subject,
        String body,
        List<String> variables) {
}
