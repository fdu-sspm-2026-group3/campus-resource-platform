package com.fudan.csp.dnotify.application;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * 模板渲染：把 {@code ${var}} 占位替换为变量值。
 *
 * <p><b>当前行为（G3-04）</b>：变量缺失时替换为空字符串。
 * 这是<b>故意留下的缺陷</b>——G3-08 的测试会断言"缺失变量应拒绝发送"，
 * 此时变红；G3-09 加入校验后变绿。这样"测试先行"有真实证据。</p>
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
            // TODO(G3-09): 改为缺失即抛 TEMPLATE_VARIABLE_MISSING
            m.appendReplacement(sb, Matcher.quoteReplacement(value == null ? "" : value));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
