package com.fudan.csp.dnotify.application;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * 模板渲染：把 {@code ${var}} 占位替换为变量值。
 *
 * <p><b>变量校验不在这里</b>：由 {@code MessageService.validateVariables} 在渲染前完成
 * （缺失即抛 {@code TEMPLATE_VARIABLE_MISSING}，REQ-D-014）。本类的空串兜底只用于
 * 防御性编程，正常路径不会走到。</p>
 */
@Component
public class TemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");

    public String render(String template, Map<String, String> variables) {
        if (template == null) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String value = variables == null ? null : variables.get(key);
            // 兜底：正常路径已被 validateVariables 拦截，这里只是防止 NPE
            m.appendReplacement(sb, Matcher.quoteReplacement(value == null ? "" : value));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
