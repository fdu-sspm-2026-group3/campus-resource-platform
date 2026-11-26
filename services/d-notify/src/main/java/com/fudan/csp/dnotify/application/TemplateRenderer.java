package com.fudan.csp.dnotify.application;

import java.util.Map;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;

/**
 * 模板渲染：把 {@code ${var}} 占位替换为变量值。
 *
 * <p>管理保存和新消息受理共用占位声明校验；渲染时仍拒绝缺值，
 * 防止任何调用路径产生静默缺字的通知（REQ-D-014）。</p>
 */
@Component
public class TemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");

    public static void validateDefinition(String subject, String body, List<String> declared) {
        if (declared == null || declared.stream().anyMatch(name -> name == null)) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400,
                    "模板 variables 必须是非 null 字符串清单", Map.of("field", "variables"));
        }
        var undeclared = new LinkedHashSet<String>();
        for (String text : new String[] {subject, body}) {
            if (text == null) continue;
            Matcher matcher = PLACEHOLDER.matcher(text);
            while (matcher.find()) {
                String name = matcher.group(1);
                if (!declared.contains(name)) undeclared.add(name);
            }
        }
        if (!undeclared.isEmpty()) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400,
                    "模板占位符必须在 variables 中声明",
                    Map.of("undeclared", List.copyOf(undeclared)));
        }
    }

    public String render(String template, Map<String, String> variables) {
        if (template == null) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String value = variables == null ? null : variables.get(key);
            if (value == null || value.isBlank()) {
                throw new NotifyException(ErrorCode.TEMPLATE_VARIABLE_MISSING, 400,
                        "模板变量缺失", Map.of("missing", List.of(key)));
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
