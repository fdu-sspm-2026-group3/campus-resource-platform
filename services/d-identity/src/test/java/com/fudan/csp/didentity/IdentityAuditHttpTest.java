package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AuditDelivery;
import com.fudan.csp.didentity.infrastructure.AuditProjection;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.concurrent.Future;
import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "d-identity.audit.scheduler-enabled=false")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Testcontainers
class IdentityAuditHttpTest {
    private static final String BASE="/api/d/identity/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired JwtEncoder encoder;
    @Autowired Clock clock;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectProvider<AuditDelivery> delivery;
    private long sender,admin;

    @BeforeEach
    void req_d_004_prepareCommittedServiceIdentity() {
        jdbc.execute("TRUNCATE audit_event,audit_request_receipt,audit_inbox");
        sender=jdbc.queryForObject("INSERT INTO app_user(username,password_hash,display_name) "
                +"SELECT 'audit.test.service',password_hash,'审计测试服务' FROM app_user WHERE username='demo.admin' "
                +"ON CONFLICT(username) DO UPDATE SET enabled=TRUE,deleted_at=NULL RETURNING id",Long.class);
        admin=jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'",Long.class);
        jdbc.update("INSERT INTO service_identity(user_id,service_code) VALUES (?,'m1-seat') "
                +"ON CONFLICT(user_id) DO UPDATE SET deleted_at=NULL",sender);
        for(String code:new String[]{"AUDIT_SUBMIT","AUDIT_READ"}) {
            jdbc.update("INSERT INTO rbac_permission(code,name) VALUES (?,?) ON CONFLICT(code) DO NOTHING",code,code);
        }
        long role=jdbc.queryForObject("INSERT INTO rbac_role(code,name) VALUES ('AUDIT_TEST','审计测试') "
                +"ON CONFLICT(code) DO UPDATE SET deleted_at=NULL RETURNING id",Long.class);
        jdbc.update("DELETE FROM role_permission WHERE role_id=?",role);
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT ?,id FROM rbac_permission "
                +"WHERE code IN ('AUDIT_SUBMIT','AUDIT_READ')",role);
        for(long user:new long[]{sender,admin}) {
            jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?) ON CONFLICT DO NOTHING",user,role);
        }
    }

    @Test
    void req_d_004_acceptedEventIsDurableAndRepeatedDeliveryIsExactlyOnce() throws Exception {
        String token=token(sender,"m1-seat"),event=event("event-1","m1-seat");
        submit(token,event,"key-1","m1-seat").andExpect(status().isAccepted());
        submit(token,event,"key-1","m1-seat").andExpect(status().isAccepted());
        submit(token,event,"key-2","m1-seat").andExpect(status().isAccepted());
        assertThat(count("audit_inbox")).isEqualTo(1);
        assertThat(count("audit_request_receipt")).isEqualTo(2);
        assertThat(count("audit_event")).isZero(); // Worker disabled; 202 is durable acceptance, not immediate projection.
        AuditDelivery worker=delivery.getIfAvailable();
        assertThat(worker).as("真实持久队列投递实现").isNotNull();
        assertThat(worker.drain()).isEqualTo(1);
        assertThat(worker.drain()).isZero();
        assertThat(count("audit_event")).isEqualTo(1);
        mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+token(admin,null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].eventId").value("event-1"));
    }

    @Test
    void req_d_004_conflictingEventOrKeyRollsBackEveryNewSideEffect() throws Exception {
        String token=token(sender,"m1-seat"),first=event("event-1","m1-seat");
        submit(token,first,"key-1","m1-seat").andExpect(status().isAccepted());
        submit(token,event("event-2","m1-seat"),"key-1","m1-seat").andExpect(status().isConflict());
        submit(token,first.replace("TEST_ACTION","DIFFERENT_ACTION"),"key-2","m1-seat")
                .andExpect(status().isConflict());
        assertThat(count("audit_inbox")).isEqualTo(1);
        assertThat(count("audit_request_receipt")).isEqualTo(1);
    }

    @Test
    void req_d_004_signedServiceBindingAndHeaderMustAllAgree() throws Exception {
        String event=event("event-1","m1-seat");
        submit(token(admin,null),event,"key-1","m1-seat").andExpect(status().isForbidden());
        submit(token(sender,"m2-room"),event,"key-1","m1-seat").andExpect(status().isForbidden());
        submit(token(sender,"m1-seat"),event,"key-1","m2-room").andExpect(status().isForbidden());
        submit(token(sender,"m1-seat"),event("event-1","m2-room"),"key-1","m1-seat")
                .andExpect(status().isForbidden());
        assertThat(count("audit_inbox")).isZero();
    }

    @Test
    void req_d_004_revocationImmediatelyBlocksAnOldSignedToken() throws Exception {
        String token=token(sender,"m1-seat");
        submit(token,event("event-1","m1-seat"),"key-1","m1-seat").andExpect(status().isAccepted());
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code='AUDIT_SUBMIT') AND role_id="
                +"(SELECT id FROM rbac_role WHERE code='AUDIT_TEST')");
        submit(token,event("event-2","m1-seat"),"key-2","m1-seat").andExpect(status().isForbidden());
        assertThat(count("audit_inbox")).isEqualTo(1);
    }

    @Test
    void req_d_004_normalUserCannotReadAllAuditEvents() throws Exception {
        long student=jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.student'",Long.class);
        mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+token(student,null)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
    }

    @Test
    void req_d_004_invalidEventAndMissingKeyAreRejectedWithoutReceipt() throws Exception {
        String token=token(sender,"m1-seat");
        submit(token,"{}","key-1","m1-seat").andExpect(status().isBadRequest());
        submit(token,event("event-1","m1-seat").replace("\"actorId\":1024","\"actorId\":null"),"key-1","m1-seat")
                .andExpect(status().isBadRequest());
        submit(token,event("event-1","m1-seat"),"","m1-seat").andExpect(status().isBadRequest());
        assertThat(count("audit_inbox")).isZero();
        assertThat(count("audit_request_receipt")).isZero();
    }

    @Test
    void req_d_004_registeredServiceLoginIssuesSignedServiceClaim() throws Exception {
        String response=mvc.perform(post(BASE+"/auth/login").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key","audit-service-login")
                .content(json.writeValueAsString(Map.of("username","audit.test.service",
                        "password","Admin#2026","channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String token=json.readTree(response).path("accessToken").asText();
        submit(token,event("event-login","m1-seat"),"key-login","m1-seat").andExpect(status().isAccepted());
    }

    @Test
    void req_d_004_concurrentReplaysCommitOneEventAndOneReceipt() throws Exception {
        String token=token(sender,"m1-seat"),body=event("event-concurrent","m1-seat");
        var pool=Executors.newFixedThreadPool(4);
        try {
            var results=new ArrayList<Future<Integer>>();
            for(int i=0;i<4;i++) results.add(pool.submit(()->submit(token,body,"same-key","m1-seat")
                    .andReturn().getResponse().getStatus()));
            for(var result:results) assertThat(result.get(15,TimeUnit.SECONDS)).isEqualTo(202);
        } finally { pool.shutdownNow(); }
        assertThat(count("audit_inbox")).isEqualTo(1);
        assertThat(count("audit_request_receipt")).isEqualTo(1);
        assertThat(new AuditProjection(jdbc,transactions,clock).drain()).isEqualTo(1);
        assertThat(count("audit_event")).isEqualTo(1);
    }

    @Test
    void req_d_004_projectionFailureSurvivesAndANewWorkerRecoversTheAcceptedEvent() throws Exception {
        submit(token(sender,"m1-seat"),event("event-retry","m1-seat"),"key-retry","m1-seat")
                .andExpect(status().isAccepted());
        jdbc.execute("ALTER TABLE audit_event ADD CONSTRAINT audit_test_failure CHECK (event_id <> 'event-retry')");
        try {
            assertThat(delivery.getObject().drain()).isZero();
            assertThat(count("audit_event")).isZero();
            assertThat(jdbc.queryForObject("SELECT attempts FROM audit_inbox WHERE event_id='event-retry'",
                    Integer.class)).isEqualTo(1);
        } finally { jdbc.execute("ALTER TABLE audit_event DROP CONSTRAINT audit_test_failure"); }
        jdbc.update("UPDATE audit_inbox SET next_attempt_at=? WHERE event_id='event-retry'",
                java.time.OffsetDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC));
        var recovered=new AuditProjection(jdbc,transactions,clock);
        assertThat(recovered.drain()).isEqualTo(1);
        assertThat(new AuditProjection(jdbc,transactions,clock).drain()).isZero();
        assertThat(count("audit_event")).isEqualTo(1);
    }

    @Test
    void req_d_004_queryUsesIntersectionHalfOpenTimeAndStablePagination() throws Exception {
        String senderToken=token(sender,"m1-seat"),reader=token(admin,null);
        for(String id:new String[]{"a","b","c"}) {
            String body=event("event-"+id,"m1-seat");
            if(id.equals("c")) body=body.replace("10:00:00","11:00:00");
            submit(senderToken,body,"key-"+id,"m1-seat").andExpect(status().isAccepted());
        }
        assertThat(delivery.getObject().drain()).isEqualTo(3);
        for(int page=0;page<2;page++) {
            mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+reader)
                    .param("from","2026-11-25T10:00:00+08:00").param("to","2026-11-25T11:00:00+08:00")
                    .param("service","m1-seat").param("actorId","1024")
                    .param("resourceType","ROOM").param("resourceId","2").param("size","1")
                    .param("page",Integer.toString(page)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.items[0].eventId").value("event-"+(page==0?"a":"b")));
        }
        mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+reader)
                .param("resourceId","different")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+reader)
                .param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE+"/audit-events").header("Authorization","Bearer "+reader)
                .param("from","2026-11-25T10:00:00+08:00").param("to","2026-11-25T10:00:00+08:00"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void req_d_004_serviceBindingRevocationPreventsAnOldTokenFromReporting() throws Exception {
        String token=token(sender,"m1-seat");
        jdbc.update("UPDATE service_identity SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=?",sender);
        submit(token,event("event-revoked","m1-seat"),"key-revoked","m1-seat")
                .andExpect(status().isForbidden());
        assertThat(count("audit_inbox")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings={"MISSING_SYSTEM_ACTOR","PASSWORD","TOKEN","DEPTH"})
    void req_d_004_sensitiveOrUnboundedEventsAreRejected(String scenario) throws Exception {
        String body=event("event-invalid","m1-seat");
        if(scenario.equals("MISSING_SYSTEM_ACTOR")) {
            body=body.replace("\"actorId\":1024,","").replace("\"USER\"","\"SYSTEM\"");
        } else {
            String nested;
            if(scenario.equals("DEPTH")) {
                nested="{}";
                for(int i=0;i<35;i++) nested="{\"nested\":"+nested+"}";
            } else {
                nested="{\""+(scenario.equals("PASSWORD")?"password":"access_token")+"\":\"test-only\"}";
            }
            body=body.substring(0,body.length()-1)+",\"before\":"+nested+"}";
        }
        submit(token(sender,"m1-seat"),body,"key-invalid","m1-seat").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(count("audit_inbox")).isZero();
        assertThat(count("audit_request_receipt")).isZero();
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }

    private String token(long user,String service) {
        var claims=JwtClaimsSet.builder().subject(Long.toString(user))
                .expiresAt(clock.instant().plusSeconds(300));
        if(service!=null) claims.claim("service",service);
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(),claims.build())).getTokenValue();
    }

    private String event(String id,String service) {
        return "{\"eventId\":\""+id+"\",\"service\":\""+service+"\",\"actorId\":1024,"
                +"\"actorType\":\"USER\",\"action\":\"TEST_ACTION\",\"resourceType\":\"ROOM\","
                +"\"resourceId\":\"2\",\"occurredAt\":\"2026-11-25T10:00:00+08:00\","
                +"\"requestId\":\"b3f1c2a4-0000-4000-8000-000000000001\"}";
    }

    private ResultActions submit(String token,String body,String key,String service) throws Exception {
        return mvc.perform(post(BASE+"/audit-events").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization","Bearer "+token).header("X-Caller-Service",service)
                .header("Idempotency-Key",key).content(body));
    }
}
