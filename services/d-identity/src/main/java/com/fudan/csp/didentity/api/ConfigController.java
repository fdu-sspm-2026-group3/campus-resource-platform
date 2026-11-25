package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.AuditAccess;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.application.ConfigService;
import com.fudan.csp.didentity.application.ConfigService.ConfigEntry;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-D-005：配置中心。
 *
 * <p>Controller 只做协议转换；"谁能改"由业务事务内的当前 {@code SYSTEM_CONFIG_WRITE} 判定，
 * 操作人取自已验签 JWT 的 sub，不接受请求体指定。</p>
 */
@RestController
@RequestMapping("/api/d/identity/v1")
public class ConfigController {

    private final ConfigService configs;
    private final AuditAccess access;

    public ConfigController(ConfigService configs, AuditAccess access) {
        this.configs = configs;
        this.access = access;
    }

    @GetMapping("/configs")
    public Map<String, Object> list(@RequestParam(required = false) String prefix, @AuthenticationPrincipal Jwt jwt) {
        access.authenticated(IdentityPrincipal.subjectId(jwt));
        List<ConfigEntry> items = configs.list(prefix);
        return Map.of("items", items);
    }

    @GetMapping("/configs/{key}")
    public ResponseEntity<ConfigEntry> get(@PathVariable String key, @AuthenticationPrincipal Jwt jwt) {
        access.authenticated(IdentityPrincipal.subjectId(jwt));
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

        long operator = IdentityPrincipal.subjectId(jwt);
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("value")) {
            throw IdentityException.invalidArgument("配置请求体必须仅包含 value");
        }
        JsonNode value = body.get("value");
        // 幂等作用域含调用者：不同人用同一幂等键改同一配置不会互相顶掉
        String scope = "configs:" + operator + ":PUT:" + key;
        ConfigEntry entry = configs.update(key, value, operator, scope, idempotencyKey);
        return ResponseEntity.ok().eTag("\"" + entry.version() + "\"").body(entry);
    }

    @PostMapping("/configs/{key}:initialize")
    public ResponseEntity<ConfigEntry> initialize(@PathVariable String key,
            @RequestBody(required = false) JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {
        long operator = IdentityPrincipal.subjectId(jwt);
        String scope = "configs:" + operator + ":POST:" + key + ":initialize";
        ConfigEntry entry = configs.initialize(key, body, operator, scope, idempotencyKey);
        return ResponseEntity.status(201).eTag("\"" + entry.version() + "\"").body(entry);
    }
}
