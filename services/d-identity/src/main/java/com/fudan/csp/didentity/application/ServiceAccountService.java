package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.ConfigRepository;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.util.List;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ServiceAccountService {
    private static final Set<String> SERVICES=Set.of("m1-seat","m2-room","m3-ticket","d-space","d-notify");
    static final Set<String> GRANTS=Set.of("AUDIT_SUBMIT","IDENTITY_AUTHORIZE_ANY","SEAT_STATE_HISTORY_READ");
    private final JdbcTemplate jdbc;
    private final ConfigRepository receipts;
    private final ObjectMapper json;
    private final PasswordEncoder passwords;
    private final RbacAuthorization rbac;
    private final AuditAccess access;
    private final Clock clock;

    public ServiceAccountService(JdbcTemplate jdbc,ConfigRepository receipts,ObjectMapper json,
            PasswordEncoder passwords,RbacAuthorization rbac,AuditAccess access,Clock clock) {
        this.jdbc=jdbc; this.receipts=receipts; this.json=json; this.passwords=passwords;
        this.rbac=rbac; this.access=access; this.clock=clock;
    }

    @Transactional
    public JsonNode create(long caller,String key,JsonNode body) {
        access.require(caller,"IDENTITY_MANAGE");
        if(body==null || !body.isObject() || body.size()!=4) throw invalid();
        String username=text(body,"username"),password=text(body,"password"),service=text(body,"service");
        JsonNode permissions=body.path("permissions");
        int passwordCharacters=password.codePointCount(0,password.length());
        if(!username.matches("[a-zA-Z][a-zA-Z0-9._-]{2,63}") || passwordCharacters<12
                || passwordCharacters>128 || !SERVICES.contains(service) || !permissions.isArray()) throw invalid();
        Set<String> grants=new TreeSet<>();
        for(JsonNode grant:permissions) {
            if(!grant.isTextual() || !GRANTS.contains(grant.textValue()) || !grants.add(grant.textValue())) throw invalid();
        }
        String scope="service-create:"+caller;
        String hash=IdentityUserRepository.fingerprint(username,password,service,grants.toString());
        JsonNode replay=receipt(scope,key,hash);
        if(replay!=null) return replay;
        try {
            long id=jdbc.queryForObject("INSERT INTO app_user(username,password_hash,display_name) "
                    +"VALUES (?,?,?) RETURNING id",Long.class,username,passwords.encode(password),"服务："+service);
            long role=jdbc.queryForObject("INSERT INTO rbac_role(code,name) VALUES (?,?) RETURNING id",
                    Long.class,"SVC_ACCOUNT_"+id,"服务："+service);
            for(String grant:grants) {
                int added=jdbc.update("INSERT INTO role_permission(role_id,permission_id) "
                        +"SELECT ?,id FROM rbac_permission WHERE code=? AND deleted_at IS NULL",role,grant);
                if(added!=1) throw invalid();
            }
            jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?)",id,role);
            jdbc.update("INSERT INTO service_identity(user_id,service_code) VALUES (?,?)",id,service);
            JsonNode result=view(id);
            record(caller,id,"CREATE",null,result);
            receipts.saveReceipt(scope,key,hash,result.toString());
            // JSONB normalizes field order; the first response must match its persisted replay.
            return receipts.parse(receipts.receipt(scope,key,hash).orElseThrow().responseJson());
        } catch(DataIntegrityViolationException e) {
            throw new IdentityException(409,"CONFLICT","账号名称或有效服务绑定已存在");
        }
    }

    @Transactional(readOnly=true)
    public List<JsonNode> list(long caller) {
        access.require(caller,"IDENTITY_MANAGE");
        return jdbc.queryForList("SELECT s.user_id FROM service_identity s JOIN app_user u ON u.id=s.user_id "
                +"WHERE s.deleted_at IS NULL AND u.enabled AND u.deleted_at IS NULL "
                +"ORDER BY s.service_code",Long.class).stream().map(this::view).toList();
    }

    @Transactional
    public void revoke(long caller,long userId,String key) {
        access.require(caller,"IDENTITY_MANAGE");
        if(userId<1) throw invalid();
        String scope="service-revoke:"+caller+":"+userId;
        String hash=IdentityUserRepository.fingerprint(Long.toString(userId));
        if(receipt(scope,key,hash)!=null) return;
        boolean active=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM service_identity "
                +"WHERE user_id=? AND deleted_at IS NULL)",Boolean.class,userId));
        if(!active) throw new IdentityException(404,"RESOURCE_NOT_FOUND","服务账号不存在或已撤销");
        JsonNode before=view(userId);
        int changed=jdbc.update("UPDATE service_identity SET deleted_at=CURRENT_TIMESTAMP,"
                +"updated_at=CURRENT_TIMESTAMP WHERE user_id=? AND deleted_at IS NULL",userId);
        if(changed!=1) throw new IdentityException(404,"RESOURCE_NOT_FOUND","服务账号不存在或已撤销");
        jdbc.update("UPDATE app_user SET enabled=FALSE,updated_at=CURRENT_TIMESTAMP WHERE id=?",userId);
        JsonNode after=json.createObjectNode().put("id",userId).put("revoked",true);
        record(caller,userId,"REVOKE",before,after);
        receipts.saveReceipt(scope,key,hash,after.toString());
    }

    private void record(long actor,long id,String action,JsonNode before,JsonNode after) {
        jdbc.update("INSERT INTO identity_change(actor_id,resource_kind,resource_id,action,"
                +"before_value,after_value,created_at) VALUES (?,'service-accounts',?,?,CAST(? AS jsonb),CAST(? AS jsonb),?)",
                actor,id,action,before==null?null:before.toString(),after.toString(),
                OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
    }

    private JsonNode view(long id) {
        var record=jdbc.queryForMap("SELECT u.id,u.username,s.service_code FROM app_user u "
                +"JOIN service_identity s ON s.user_id=u.id WHERE u.id=?",id);
        var result=json.createObjectNode().put("id",id).put("username",(String)record.get("username"))
                .put("service",(String)record.get("service_code"));
        result.set("permissions",json.valueToTree(rbac.resolvePermissions(id).stream().sorted().toList()));
        var roleIds=jdbc.queryForList("SELECT ur.role_id FROM user_role ur JOIN rbac_role r ON r.id=ur.role_id "
                +"WHERE ur.user_id=? AND ur.deleted_at IS NULL AND r.deleted_at IS NULL ORDER BY ur.role_id",Long.class,id);
        result.put("roleId",roleIds.size()==1?roleIds.get(0):null);
        return result;
    }

    private JsonNode receipt(String scope,String key,String hash) {
        if(key==null || key.isBlank() || key.length()>128) throw invalid();
        // Serialize equal keys before checking receipts, including across multiple application instances.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",scope+":"+key);
        var prior=receipts.receipt(scope,key,hash);
        if(prior.isEmpty()) return null;
        if(!prior.get().sameRequest()) throw new IdentityException(409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","同一请求键不能用于不同服务账号操作");
        return receipts.parse(prior.get().responseJson());
    }

    private String text(JsonNode body,String name) {
        JsonNode value=body.path(name);
        if(!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }

    private IdentityException invalid() {
        return IdentityException.invalidArgument("服务账号、口令、请求键或权限范围无效");
    }
}
