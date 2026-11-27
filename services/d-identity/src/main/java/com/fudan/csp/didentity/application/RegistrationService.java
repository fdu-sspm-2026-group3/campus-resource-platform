package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistrationService {
    private static final String SCOPE="auth/register";
    private static final Set<String> STUDENT_CAPABILITIES=Set.of(
            "SEAT_BOOK","ROOM_BOOKING_SUBMIT","TICKET_REPORT","TICKET_READ");
    private final JdbcTemplate jdbc;
    private final IdentityUserRepository credentials;
    private final PasswordEncoder passwords;
    private final ObjectMapper json;
    private final Clock clock;

    public RegistrationService(JdbcTemplate jdbc,IdentityUserRepository credentials,
            PasswordEncoder passwords,ObjectMapper json,Clock clock) {
        this.jdbc=jdbc; this.credentials=credentials;
        this.passwords=passwords; this.json=json; this.clock=clock;
    }

    @Transactional(timeout=15)
    public JsonNode register(JsonNode body,String key) {
        AdminInputs.fields(body,Set.of("username","password","displayName"));
        String username=AdminInputs.text(body,"username",64);
        if(!username.matches("[A-Za-z0-9][A-Za-z0-9_-]{2,63}")) throw invalid();
        String name=AdminInputs.text(body,"displayName",128).strip();
        String password=AdminInputs.password(body);
        if(key==null || key.isBlank() || key.length()>128) throw invalid();
        String digest=IdentityUserRepository.fingerprint(username,password,name);
        // Share administrator serialization: role changes and account state updates cannot interleave.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('identity-admin-mutation',0))");
        credentials.lockReceipt(SCOPE,key);
        var prior=credentials.findReceipt(SCOPE,key,digest);
        if(prior.isPresent()) {
            var current=credentials.findByUsername(username).orElseThrow(IdentityException::badCredentials);
            if(!passwords.matches(password,current.passwordHash())) throw IdentityException.badCredentials();
            if(!current.enabled()) throw IdentityException.accountDisabled();
            if(!prior.get().sameRequest()) throw new IdentityException(409,
                    "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","相同请求键不能用于不同注册资料");
            try { return json.readTree(prior.get().responseJson()); }
            catch(Exception e) { throw new IllegalStateException("注册回执不可读"); }
        }
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM app_user WHERE username=?)",
                Boolean.class,username))) throw new IdentityException(409,"USERNAME_UNAVAILABLE","该账号不可用，请更换账号");
        var roles=jdbc.queryForList("SELECT id FROM rbac_role WHERE code='STUDENT' AND built_in "
                +"AND deleted_at IS NULL AND NOT EXISTS(SELECT 1 FROM service_identity s JOIN user_role ur "
                +"ON ur.user_id=s.user_id WHERE ur.role_id=rbac_role.id)",Long.class);
        if(roles.size()!=1) throw unavailable();
        long role=roles.get(0);
        var grants=jdbc.queryForList("SELECT p.code FROM role_permission rp JOIN rbac_permission p "
                +"ON p.id=rp.permission_id AND p.deleted_at IS NULL WHERE rp.role_id=? "
                +"AND rp.deleted_at IS NULL",String.class,role);
        if(!STUDENT_CAPABILITIES.containsAll(grants) || !grants.contains("SEAT_BOOK")) throw unavailable();
        String encoded=passwords.encode(password);
        // ON CONFLICT avoids aborting the transaction if an independent writer reserves the name.
        var ids=jdbc.queryForList("INSERT INTO app_user(username,password_hash,display_name,department_id,enabled) "
                +"VALUES (?,?,?,NULL,TRUE) ON CONFLICT(username) DO NOTHING RETURNING id",Long.class,username,encoded,name);
        if(ids.isEmpty()) throw new IdentityException(409,"USERNAME_UNAVAILABLE","该账号不可用，请更换账号");
        long id=ids.get(0);
        jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?)",id,role);
        var result=json.createObjectNode().put("id",id).put("username",username).put("displayName",name);
        jdbc.update("INSERT INTO identity_change(actor_id,resource_kind,resource_id,action,after_value,created_at) "
                +"VALUES (?,'users',?,'REGISTER',CAST(? AS jsonb),?)",id,id,result.toString(),
                OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
        credentials.saveReceipt(SCOPE,key,digest,result.toString());
        return result;
    }

    private IdentityException invalid() { return IdentityException.invalidArgument("注册账号或请求键格式无效"); }
    private IdentityException unavailable() {
        return new IdentityException(503,"UPSTREAM_UNAVAILABLE","暂时无法开通学生账号，请联系管理员");
    }
}
