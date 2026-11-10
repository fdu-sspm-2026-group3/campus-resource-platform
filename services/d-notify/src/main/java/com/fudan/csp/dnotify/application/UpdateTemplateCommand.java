package com.fudan.csp.dnotify.application;

import java.util.List;

/**
 * 修改模板的入参。
 *
 * <p>不含 {@code code}：模板码是身份，创建后不可变。
 * {@code enabled} 为 {@code null} 表示请求体省略了该字段，保持原值；
 * 非 {@code null} 时才覆盖，避免"只想改文案"的调用意外把模板停用（GAP-041）。</p>
 */
public record UpdateTemplateCommand(
        String name,
        String subject,
        String body,
        List<String> variables,
        Boolean enabled) {
}
