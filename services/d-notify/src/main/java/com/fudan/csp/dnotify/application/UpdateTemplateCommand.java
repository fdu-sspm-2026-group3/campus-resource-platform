package com.fudan.csp.dnotify.application;

import java.util.List;

/**
 * 修改模板的入参。
 *
 * <p>不含 {@code code}：模板码是身份，创建后不可变。
 * 也不含 {@code enabled}：契约的 {@code UpdateTemplateRequest} 未定义该字段。</p>
 */
public record UpdateTemplateCommand(
        String name,
        String subject,
        String body,
        List<String> variables) {
}
