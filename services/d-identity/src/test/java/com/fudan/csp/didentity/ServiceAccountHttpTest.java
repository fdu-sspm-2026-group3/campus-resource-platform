package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties="d-identity.audit.scheduler-enabled=false")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
@Transactional
class ServiceAccountHttpTest {
    private static final String BASE="/api/d/identity/v1";
    private static final String PASSWORD="Test-Only#2026";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void req_d_004_adminCanIssueARealServiceAndItsLoginCanReportAudit() throws Exception {
        String response=create(admin(),"service-create",request()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode account=json.readTree(response);
        assertThat(account.path("id").asLong()).isPositive();
        assertThat(account.path("service").asText()).isEqualTo("m1-seat");
        assertThat(response).doesNotContain(PASSWORD,"password","passwordHash");
        String token=login("svc.audit.test",PASSWORD);
        String event="{\"eventId\":\"service-issue-test\",\"service\":\"m1-seat\",\"actorId\":null,"
                +"\"actorType\":\"SYSTEM\",\"action\":\"TEST\",\"resourceType\":\"ROOM\","
                +"\"resourceId\":\"2\",\"occurredAt\":\"2026-11-25T10:00:00+08:00\","
                +"\"requestId\":\"b3f1c2a4-0000-4000-8000-000000000001\"}";
        mvc.perform(post(BASE+"/audit-events").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization",token).header("X-Caller-Service","m1-seat")
                .header("Idempotency-Key","service-report").content(event)).andExpect(status().isAccepted());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_inbox "
                +"WHERE event_id='service-issue-test'",Long.class)).isEqualTo(1);
    }

    @Test
    void req_d_001_sameKeyReplaysMetadataAndNeverStoresPlainPassword() throws Exception {
        String auth=admin();
        String first=create(auth,"service-create",request()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second=create(auth,"service-create",request()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(second).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='svc.audit.test'",Long.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT response::text FROM login_receipt "
                +"WHERE response->>'username'='svc.audit.test'",String.class))
                .allSatisfy(receipt -> assertThat(receipt).doesNotContain(PASSWORD));
        create(auth,"service-create",request().replace("m1-seat","m2-room")).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_identity",Long.class)).isEqualTo(1);
    }

    @Test
    void req_d_001_studentCannotIssueServicesAndOldAdminGrantsAreRechecked() throws Exception {
        create(login("demo.student","Demo#2026"),"service-denied",request()).andExpect(status().isForbidden());
        String admin=admin();
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code='IDENTITY_MANAGE')");
        create(admin,"service-denied",request()).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_identity",Long.class)).isZero();
    }

    @Test
    void req_d_001_reservedPrivilegeAndWeakPasswordAreRejected() throws Exception {
        String auth=admin();
        create(auth,"service-invalid",request().replace("AUDIT_SUBMIT","IDENTITY_MANAGE"))
                .andExpect(status().isBadRequest());
        create(auth,"service-invalid",request().replace(PASSWORD,"short")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_identity",Long.class)).isZero();
    }

    @Test
    void req_d_001_revokeStopsOldServiceTokenAndSameKeyCanRepeat() throws Exception {
        String auth=admin();
        JsonNode account=json.readTree(create(auth,"service-create",request()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        String serviceToken=login("svc.audit.test",PASSWORD);
        long id=account.path("id").asLong();
        for(int i=0;i<2;i++) mvc.perform(delete(BASE+"/admin/service-accounts/"+id)
                .header("Authorization",auth).header("Idempotency-Key","service-revoke"))
                .andExpect(status().isNoContent());
        mvc.perform(post(BASE+"/audit-events").header("Authorization",serviceToken)
                .header("X-Caller-Service","m1-seat").header("Idempotency-Key","revoked")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(get(BASE+"/admin/service-accounts").header("Authorization",auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    private String request() throws Exception {
        return json.writeValueAsString(Map.of("username","svc.audit.test","password",PASSWORD,
                "service","m1-seat","permissions",List.of("AUDIT_SUBMIT")));
    }

    private String admin() throws Exception { return login("demo.admin","Admin#2026"); }

    private String login(String user,String password) throws Exception {
        String response=mvc.perform(post(BASE+"/auth/login").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key","service-login-"+user)
                .content(json.writeValueAsString(Map.of("username",user,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(response).path("accessToken").asText();
    }

    private ResultActions create(String auth,String key,String request) throws Exception {
        return mvc.perform(post(BASE+"/admin/service-accounts").header("Authorization",auth)
                .header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(request));
    }
}
