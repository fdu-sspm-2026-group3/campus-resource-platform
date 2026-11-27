package com.fudan.csp.didentity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CyclicBarrier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"d-identity.registration.source-limit=4",
        "d-identity.registration.global-limit=20"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
class StudentRegistrationHttpTest {
    private static final String ROOT="/api/d/identity/v1";
    private static final String PASSWORD="Registration-Test#2026";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;

    @BeforeEach
    void ownDatabase() {
        var flyway=Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId","0"))
                .cleanDisabled(false).load();
        flyway.clean(); flyway.migrate();
    }

    @Test
    void req_d_018_publicRegistrationCreatesOnlyStudentAndCanLogin() throws Exception {
        String raw=register("first",body("new_student"),"127.0.0.1",null)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode result=json.readTree(raw);
        assertThat(result.size()).isEqualTo(3);
        assertThat(raw).doesNotContain(PASSWORD,"password","accessToken");
        String hash=jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id=?",String.class,result.path("id").asLong());
        assertThat(hash).isNotEqualTo(PASSWORD);
        assertThat(passwords.matches(PASSWORD,hash)).isTrue();
        login("new_student",PASSWORD).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.roles[0]").value("STUDENT"))
                .andExpect(jsonPath("$.user.departmentId").doesNotExist())
                .andExpect(jsonPath("$.user.permissions").value(org.hamcrest.Matchers.hasItem("SEAT_BOOK")));
        assertThat(jdbc.queryForObject("SELECT department_id FROM app_user WHERE id=?",Long.class,result.path("id").asLong())).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change WHERE action='REGISTER'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT response::text||request_hash FROM login_receipt WHERE scope='auth/register'",String.class))
                .allSatisfy(s->assertThat(s).doesNotContain(PASSWORD,"password"));
    }

    @Test
    void req_d_018_replayKeepsFirstResultEvenAfterDisplayNameChanges() throws Exception {
        String first=register("replay",body("replay_user"),"127.0.0.1",null)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        jdbc.update("UPDATE app_user SET display_name='changed' WHERE username='replay_user'");
        assertThat(register("replay",body("replay_user"),"127.0.0.1",null)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).isEqualTo(first);
        var changed=body("replay_user"); changed.put("displayName","other");
        register("replay",changed,"127.0.0.1",null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='replay_user'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isEqualTo(1);
    }

    @Test
    void req_d_018_replayRechecksCurrentPasswordEnabledAndDeletion() throws Exception {
        register("current",body("current_user"),"127.0.0.1",null).andExpect(status().isCreated());
        jdbc.update("UPDATE app_user SET password_hash=? WHERE username='current_user'",passwords.encode("Changed-Test#2026"));
        register("current",body("current_user"),"127.0.0.1",null).andExpect(status().isUnauthorized());
        jdbc.update("UPDATE app_user SET password_hash=?,enabled=false WHERE username='current_user'",passwords.encode(PASSWORD));
        register("current",body("current_user"),"127.0.0.1",null).andExpect(status().isForbidden());
        jdbc.update("UPDATE app_user SET deleted_at=CURRENT_TIMESTAMP WHERE username='current_user'");
        register("current",body("current_user"),"127.0.0.1",null).andExpect(status().isUnauthorized());
    }

    @Test
    void req_d_018_accountNamesCannotBeReusedAfterSoftDeletion() throws Exception {
        register("existing",body("reserved_user"),"127.0.0.1",null).andExpect(status().isCreated());
        register("duplicate",body("reserved_user"),"127.0.0.1",null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("USERNAME_UNAVAILABLE"));
        jdbc.update("UPDATE app_user SET deleted_at=CURRENT_TIMESTAMP WHERE username='reserved_user'");
        register("deleted",body("reserved_user"),"127.0.0.1",null).andExpect(status().isConflict());
    }

    @Test
    void req_d_018_rejectsSelfAssignedRolesPermissionsDepartmentAndEnabled() throws Exception {
        int i=1;
        for(String field:List.of("roleIds","permissions","departmentId","enabled","service")) {
            var request=body("privileged"); request.put(field,field.equals("enabled")?false:List.of(1));
            register("invalid",request,"127.0.0."+i++,null).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='privileged'",Long.class)).isZero();
    }

    @Test
    void req_d_018_validatesPasswordBytesUsernameMissingBodyAndKey() throws Exception {
        int source=1;
        for(String password:List.of("short","密".repeat(25)," ".repeat(12))) {
            var request=body("invalid"); request.put("password",password);
            register("invalid",request,"10.0.0."+source++,null).andExpect(status().isBadRequest());
        }
        for(String username:List.of("ab","svc.account"," space","<script>")) {
            register("invalid",body(username),"10.0.0."+source++,null).andExpect(status().isBadRequest());
        }
        register(null,body("missing_key"),"10.0.1.1",null).andExpect(status().isBadRequest());
        register("empty",null,"10.0.1.2",null).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
    }

    @Test
    void req_d_018_missingOrOverprivilegedStudentRoleFailsClosed() throws Exception {
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT r.id,p.id FROM rbac_role r,"
                +"rbac_permission p WHERE r.code='STUDENT' AND p.code='IDENTITY_MANAGE'");
        register("privileged-role",body("role_user"),"127.0.0.1",null).andExpect(status().isServiceUnavailable());
        jdbc.update("UPDATE rbac_role SET deleted_at=CURRENT_TIMESTAMP WHERE code='STUDENT'");
        register("missing-role",body("role_user"),"127.0.0.1",null).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
    }

    @Test
    void req_d_018_concurrentSameIntentHasOneUserBindingReceiptAndHistory() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        var barrier=new CyclicBarrier(2);
        try {
            var a=executor.submit(()->{barrier.await();return register("same",body("parallel_user"),"127.0.0.1",null)
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();});
            var b=executor.submit(()->{barrier.await();return register("same",body("parallel_user"),"127.0.0.1",null)
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();});
            assertThat(a.get()).isEqualTo(b.get());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM user_role WHERE user_id="
                    +"(SELECT id FROM app_user WHERE username='parallel_user')",Long.class)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test
    void req_d_018_historyFailureRollsBackUserBindingAndReceipt() throws Exception {
        jdbc.execute("ALTER TABLE identity_change ADD CONSTRAINT registration_fixture CHECK(action <> 'REGISTER')");
        register("rollback",body("rollback_user"),"127.0.0.1",null).andExpect(status().isInternalServerError());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='rollback_user'",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE scope='auth/register'",Long.class)).isZero();
    }

    @Test
    void req_d_018_persistentRateLimitIgnoresForgedForwardingHeaders() throws Exception {
        for(int i=0;i<4;i++) register("limited"+i,body("limited"+i),"127.0.0.1","10.0.0."+i)
                .andExpect(status().isCreated());
        register("limited5",body("limited5"),"127.0.0.1","10.0.0.99").andExpect(status().isTooManyRequests());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='limited5'",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT max(attempts) FROM registration_budget",Long.class)).isEqualTo(5);
        assertThat(jdbc.queryForList("SELECT bucket FROM registration_budget",String.class))
                .allSatisfy(s->assertThat(s).doesNotContain("127.0.0.1","10.0.0."));
    }

    @Test
    void req_d_018_gatewayRequestIdCannotInvalidateErrorTraceSchema() throws Exception {
        var response=mvc.perform(post(ROOT+"/auth/register")
                .header("X-Request-Id","0123456789abcdef0123456789abcdef")
                .header("Idempotency-Key","gateway-trace")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body("ab"))))
                .andExpect(status().isBadRequest()).andReturn().getResponse();
        String trace=json.readTree(response.getContentAsString()).path("traceId").asText();
        assertThat(UUID.fromString(trace).toString()).isEqualTo(trace);
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(trace);
    }

    private Map<String,Object> body(String username) {
        return new HashMap<>(Map.of("username",username,"password",PASSWORD,"displayName","注册测试"));
    }
    private ResultActions register(String key,Object body,String source,String forwarded) throws Exception {
        var req=post(ROOT+"/auth/register").with(r->{r.setRemoteAddr(source);return r;});
        if(key!=null) req.header("Idempotency-Key",key);
        if(forwarded!=null) req.header("X-Forwarded-For",forwarded);
        if(body!=null) req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(req);
    }
    private ResultActions login(String username,String password) throws Exception {
        return mvc.perform(post(ROOT+"/auth/login").header("Idempotency-Key",UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username",username,"password",password,"channel","WEB"))));
    }
}
