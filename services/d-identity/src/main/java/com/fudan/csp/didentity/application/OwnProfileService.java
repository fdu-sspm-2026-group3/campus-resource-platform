package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.ConfigRepository;
import com.fudan.csp.didentity.infrastructure.OwnProfileRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OwnProfileService {
    private final JdbcTemplate jdbc;
    private final AuditAccess access;
    private final OwnProfileRepository profiles;
    private final ConfigRepository receipts;
    private final AdminMutation digests;
    private final PasswordEncoder passwords;
    private final ObjectMapper json;
    private final Clock clock;
    public OwnProfileService(JdbcTemplate jdbc,AuditAccess access,OwnProfileRepository profiles,
            ConfigRepository receipts,AdminMutation digests,PasswordEncoder passwords,ObjectMapper json,Clock clock) {
        this.jdbc=jdbc; this.access=access; this.profiles=profiles; this.receipts=receipts;
        this.digests=digests; this.passwords=passwords; this.json=json; this.clock=clock;
    }

    @Transactional(readOnly=true)
    public JsonNode read(long caller) { ordinary(caller); return profiles.read(caller); }

    @Transactional(timeout=15)
    public JsonNode update(long caller,String key,JsonNode body) {
        lock(caller);
        ordinary(caller);
        OwnProfileInputs.profile(body);
        String scope=scope(caller,"profile"),hash=digests.fingerprint(body);
        key(key);
        var prior=receipts.receipt(scope,key,hash);
        if(prior.isPresent()) {
            same(prior.get());
            return receipts.parse(prior.get().responseJson());
        }
        var before=profiles.read(caller);
        if(before.path("version").asLong()!=body.path("expectedVersion").asLong())
            throw AdminMutation.conflict("资料已在其他页面更新，请重新载入后再保存");
        long version=before.path("version").asLong()+1;
        profiles.save(caller,body,version,now());
        var fields=json.createArrayNode();
        for(String field:Set.of("displayName","phone","email","avatar","preferences"))
            if(!body.path(field).equals(before.path(field))) fields.add(field);
        var event=json.createObjectNode().put("version",version);
        event.set("fields",fields);
        event(caller,"UPDATE_PROFILE",event);
        var response=profiles.read(caller);
        receipts.saveReceipt(scope,key,hash,response.toString());
        return response;
    }

    @Transactional(timeout=15)
    public JsonNode password(long caller,String key,JsonNode body) {
        lock(caller);
        ordinary(caller);
        AdminInputs.fields(body,Set.of("currentPassword","newPassword"));
        String current=OwnProfileInputs.password(body,"currentPassword",1);
        String next=OwnProfileInputs.password(body,"newPassword",12);
        key(key);
        String scope=scope(caller,"password"),hash=digests.fingerprint(body);
        var prior=receipts.receipt(scope,key,hash);
        String encoded=profiles.passwordHash(caller);
        if(prior.isPresent()) {
            same(prior.get());
            if(!passwords.matches(next,encoded)) throw IdentityException.badCredentials();
            return receipts.parse(prior.get().responseJson());
        }
        if(!passwords.matches(current,encoded)) throw IdentityException.badCredentials();
        if(current.equals(next)) throw IdentityException.invalidArgument("新密码应与当前密码不同");
        profiles.password(caller,passwords.encode(next),now());
        var response=json.createObjectNode().put("changed",true).put("requiresLogin",true)
                .put("existingSessionsExpireNormally",true);
        event(caller,"CHANGE_PASSWORD",json.createObjectNode().put("changed",true));
        receipts.saveReceipt(scope,key,hash,response.toString());
        return response;
    }

    private void ordinary(long caller) {
        access.authenticated(caller);
        if(Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM service_identity WHERE user_id=?)",Boolean.class,caller)))
            throw AuditAccess.forbidden();
    }
    private void lock(long caller) {
        // 与身份管理员共用锁，禁用与本人写入之间没有授权检查空隙。
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('identity-admin-mutation',0))");
        jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",caller);
    }
    private void key(String key) {
        if(key==null || key.isBlank() || key.length()>128) throw IdentityException.invalidArgument("请求键无效");
    }
    private void same(ConfigRepository.Receipt prior) {
        if(!prior.sameRequest()) throw new IdentityException(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                "相同请求键不能用于不同资料或密码");
    }
    private String scope(long caller,String operation) { return "own:"+caller+":"+operation; }
    private OffsetDateTime now() { return OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC); }
    private void event(long caller,String action,JsonNode value) {
        try {
            jdbc.update("INSERT INTO identity_change(actor_id,resource_kind,resource_id,action,after_value,created_at) "
                    +"VALUES (?,'own-profile',?,?,CAST(? AS jsonb),?)",caller,caller,action,value.toString(),now());
        } catch (org.springframework.dao.DataAccessException failure) {
            throw new IdentityException(503,"UPSTREAM_UNAVAILABLE","资料变更未能完整保存，请保留输入并重试");
        }
    }
}
