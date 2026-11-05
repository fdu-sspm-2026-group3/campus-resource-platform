package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.ConfigService;
import com.fudan.csp.didentity.application.ConfigService.ConfigEntry;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-D-005：配置中心。
 *
 * <p>Controller 只做协议转换；"谁能改"由安全链的 {@code SYSTEM_CONFIG_WRITE} 判定，
 * 操作人取自已验签 JWT 的 sub，不接受请求体指定。</p>
 */
@RestController
@RequestMapping("/api/d/identity/v1")
public class ConfigController {

    private final ConfigService configs;

    public ConfigController(ConfigService configs) {
        this.configs = configs;
    }

    @GetMapping("/configs")
    public Map<String, Object> list(@RequestParam(required = false) String prefix) {
        List<ConfigEntry> items = configs.list(prefix);
        return Map.of("items", items);
    }

    @GetMapping("/configs/{key}")
    public ResponseEntity<ConfigEntry> get(@PathVariable String key) {
        ConfigEntry entry = configs.get(key);
        // 契约：ETag 为带双引号的十进制 version
        return ResponseEntity.ok().eTag("\"" + entry.version() + "\"").body(entry);
    }

    /**
     * 请求体按契约是 {@code { "value": <任意 JSON 值> }}。
     * 用 JsonNode 而不是 Map：Map 无法区分"字段缺失"与"显式 null"，
     * 而 ConfigValue 允许 null 值。
     */
    @PutMapping("/configs/{key}")
    public ResponseEntity<ConfigEntry> update(@PathVariable String key,
            @RequestBody(required = false) JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        JsonNode value = body != null && body.has("value") ? body.get("value") : null;
        long operator = Long.parseLong(jwt.getSubject());
        // 幂等作用域含调用者：不同人用同一幂等键改同一配置不会互相顶掉
        String scope = "configs:" + operator + ":PUT:" + key;
        ConfigEntry entry = configs.update(key, value, operator, scope, idempotencyKey);
        return ResponseEntity.ok().eTag("\"" + entry.version() + "\"").body(entry);
    }
}
