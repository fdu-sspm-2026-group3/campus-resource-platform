package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.ConfigRepository;
import com.fudan.csp.didentity.infrastructure.ConfigRepository.ConfigRow;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * REQ-D-005：配置读取、修改与变更留痕。
 *
 * <p>修改的幂等作用域按"认证调用者 + 方法 + 完整路径"隔离（契约要求），
 * 因此两个不同的人用同一个幂等键改同一个键不会互相顶掉。</p>
 */
@Service
public class ConfigService {

    private static final Pattern ROOM_DURATION =
            Pattern.compile("m2\\.room\\.[1-9][0-9]*\\.max-booking-minutes");
    private static final Pattern INITIALIZABLE_ROOM_DURATION =
            Pattern.compile("m2\\.room\\.([1-9][0-9]{0,18})\\.max-booking-minutes");

    private final ConfigRepository repository;
    private final ObjectMapper json;
    private final AuditAccess access;

    public ConfigService(ConfigRepository repository, ObjectMapper json, AuditAccess access) {
        this.repository = repository;
        this.json = json;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public ConfigEntry get(String key) {
        ConfigRow row = repository.find(key).orElseThrow(() -> IdentityException.configNotFound(key));
        return toEntry(row);
    }

    @Transactional(readOnly = true)
    public List<ConfigEntry> list(String prefix) {
        // prefix 上限 128，与契约一致；超长按参数错误处理而不是静默截断
        if (prefix != null && prefix.length() > 128) {
            throw IdentityException.invalidArgument("prefix 过长");
        }
        return repository.list(prefix).stream().map(this::toEntry).toList();
    }

    /**
     * 修改既有配置。
     *
     * @param operatorId 取自经验证的身份，不接受请求体指定
     * @param scope      幂等作用域（调用者 + 方法 + 路径）
     */
    @Transactional
    public ConfigEntry update(String key, JsonNode value, long operatorId, String scope, String idempotencyKey) {
        access.require(operatorId, "SYSTEM_CONFIG_WRITE");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw IdentityException.invalidArgument("缺少或非法的 Idempotency-Key");
        }
        if (value == null) {
            throw IdentityException.invalidArgument("缺少 value");
        }

        // 新值指纹：同键同体返回首次结果，同键异体 409
        String fingerprint = fingerprint(key, value);

        // Equal intent keys serialize before reading a receipt, including across service instances.
        repository.lockReceipt(scope, idempotencyKey);
        var existing = repository.receipt(scope, idempotencyKey, fingerprint);
        if (existing.isPresent()) {
            if (!existing.get().sameRequest()) {
                throw new IdentityException(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                        "相同请求键不能用于不同的配置修改");
            }
            return toEntryFromJson(repository.parse(existing.get().responseJson()));
        }

        // Validate only the declared per-room namespace; other keys may contain arbitrary JSON.
        if (ROOM_DURATION.matcher(key).matches()) {
            // Preserve the contract: PUT never creates a missing configuration.
            repository.find(key).orElseThrow(() -> IdentityException.configNotFound(key));
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 60) {
                throw IdentityException.invalidArgument("教室时长必须为 60～2147483647 的 JSON 整数分钟");
            }
        }

        ConfigRow updated = repository.update(key, value.toString(), operatorId)
                .orElseThrow(() -> IdentityException.configNotFound(key));
        ConfigEntry entry = toEntry(updated);
        repository.saveReceipt(scope, idempotencyKey, fingerprint, toJson(entry));
        return entry;
    }

    /** Creating a duration configuration does not create or verify a space resource. */
    @Transactional
    public ConfigEntry initialize(String key, JsonNode body, long operatorId, String scope, String idempotencyKey) {
        // Live authorization must also guard successful receipt replay.
        access.require(operatorId, "SYSTEM_CONFIG_WRITE");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw IdentityException.invalidArgument("缺少或非法的 Idempotency-Key");
        }
        var namespace = INITIALIZABLE_ROOM_DURATION.matcher(key);
        if (!namespace.matches()) {
            throw IdentityException.invalidArgument("只能初始化规范教室编号的预约时长配置");
        }
        try {
            Long.parseLong(namespace.group(1));
        } catch (NumberFormatException e) {
            throw IdentityException.invalidArgument("教室编号超出正 int64 范围");
        }
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("value")) {
            throw IdentityException.invalidArgument("配置请求体必须仅包含 value");
        }
        JsonNode value = body.get("value");
        String fingerprint = fingerprint(key, value);
        repository.lockReceipt(scope, idempotencyKey);
        var receipt = repository.receipt(scope, idempotencyKey, fingerprint);
        if (receipt.isPresent()) {
            if (!receipt.get().sameRequest()) {
                throw new IdentityException(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                        "相同请求键不能用于不同的配置初始化");
            }
            return toEntryFromJson(repository.parse(receipt.get().responseJson()));
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 60) {
            throw IdentityException.invalidArgument("教室时长必须为 60～2147483647 的 JSON 整数分钟");
        }
        ConfigRow created = repository.initialize(key, value.toString(), operatorId)
                .orElseThrow(() -> new IdentityException(409, "CONFLICT", "配置已存在，请使用修改入口"));
        ConfigEntry entry = toEntry(created);
        repository.saveReceipt(scope, idempotencyKey, fingerprint, toJson(entry));
        return entry;
    }

    private String fingerprint(String key, JsonNode value) {
        return com.fudan.csp.didentity.infrastructure.IdentityUserRepository
                .fingerprint(key, value.toString());
    }

    private String toJson(ConfigEntry entry) {
        ObjectNode node = json.createObjectNode();
        node.put("key", entry.key());
        node.set("value", entry.value());
        node.put("version", entry.version());
        node.put("updatedAt", entry.updatedAt().toString());
        if (entry.updatedBy() == null) {
            node.putNull("updatedBy");
        } else {
            node.put("updatedBy", entry.updatedBy());
        }
        return node.toString();
    }

    private ConfigEntry toEntryFromJson(JsonNode node) {
        Long updatedBy = node.path("updatedBy").isNull() || node.path("updatedBy").isMissingNode()
                ? null : node.path("updatedBy").asLong();
        return new ConfigEntry(node.path("key").asText(), node.path("value"),
                node.path("version").asLong(),
                java.time.OffsetDateTime.parse(node.path("updatedAt").asText()), updatedBy);
    }

    private ConfigEntry toEntry(ConfigRow row) {
        try {
            return new ConfigEntry(row.key(), json.readTree(row.valueJson()), row.version(),
                    row.updatedAt(), row.updatedBy());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("配置值无法解析", e);
        }
    }

    /**
     * 契约 ConfigEntry：required 含 updatedBy，且种子数据下就是 null。
     * 必须显式输出 null——全局配置里 default-property-inclusion: non_null
     * 会把这个字段整个丢掉，消费方解析时就会缺字段。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record ConfigEntry(String key, JsonNode value, long version,
            java.time.OffsetDateTime updatedAt, Long updatedBy) {
    }
}
