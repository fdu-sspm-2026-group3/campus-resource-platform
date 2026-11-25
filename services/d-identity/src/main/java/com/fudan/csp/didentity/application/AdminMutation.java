package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.ConfigRepository;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Serialize low-volume administrator writes so concurrent updates cannot remove every manager. */
@Service
public class AdminMutation {
    public record Change(String kind,long id,String action,JsonNode before,JsonNode after,JsonNode response) {}
    private final JdbcTemplate jdbc;
    private final AuditAccess access;
    private final ConfigRepository receipts;
    private final Clock clock;
    private final ObjectMapper canonical=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public AdminMutation(JdbcTemplate jdbc,AuditAccess access,ConfigRepository receipts,Clock clock) {
        this.jdbc=jdbc; this.access=access; this.receipts=receipts; this.clock=clock;
    }

    public String fingerprint(JsonNode body) {
        try {
            return IdentityUserRepository.fingerprint(canonical.writeValueAsString(canonical.convertValue(body,Object.class)));
        } catch(Exception e) { throw IdentityException.invalidArgument("请求体格式无效"); }
    }

    @Transactional(timeout=15)
    public JsonNode execute(long caller,String operation,String key,String hash,Supplier<Change> mutation) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('identity-admin-mutation',0))");
        access.require(caller,"IDENTITY_MANAGE");
        if(key==null || key.isBlank() || key.length()>128) throw IdentityException.invalidArgument("请求键无效");
        String scope="admin:"+caller+":"+operation;
        var prior=receipts.receipt(scope,key,hash);
        if(prior.isPresent()) {
            if(!prior.get().sameRequest()) throw new IdentityException(409,
                    "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","相同请求键不能用于不同管理操作");
            return receipts.parse(prior.get().responseJson());
        }
        try {
            Change change=mutation.get();
            long managers=jdbc.queryForObject("""
                    SELECT count(DISTINCT u.id) FROM app_user u
                    JOIN user_role ur ON ur.user_id=u.id AND ur.deleted_at IS NULL
                    JOIN rbac_role r ON r.id=ur.role_id AND r.deleted_at IS NULL
                    JOIN role_permission rp ON rp.role_id=r.id AND rp.deleted_at IS NULL
                    JOIN rbac_permission p ON p.id=rp.permission_id AND p.deleted_at IS NULL
                    WHERE u.enabled AND u.deleted_at IS NULL AND p.code='IDENTITY_MANAGE'
                      AND NOT EXISTS (SELECT 1 FROM service_identity s WHERE s.user_id=u.id)
                    """,Long.class);
            if(managers<1) throw conflict("至少保留一名启用的普通身份管理员");
            jdbc.update("INSERT INTO identity_change(actor_id,resource_kind,resource_id,action,"
                    +"before_value,after_value,created_at) VALUES (?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),?)",
                    caller,change.kind(),change.id(),change.action(),encode(change.before()),encode(change.after()),
                    OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
            receipts.saveReceipt(scope,key,hash,change.response().toString());
            return receipts.parse(receipts.receipt(scope,key,hash).orElseThrow().responseJson());
        } catch(DataIntegrityViolationException e) {
            throw conflict("资源标识已存在或仍被其他记录引用");
        }
    }

    private String encode(JsonNode node) { return node==null?null:node.toString(); }

    public static IdentityException conflict(String message) { return new IdentityException(409,"CONFLICT",message); }
    public static IdentityException missing() { return new IdentityException(404,"RESOURCE_NOT_FOUND","管理资源不存在或已删除"); }
}
