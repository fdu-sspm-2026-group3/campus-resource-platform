package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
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
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
@Transactional
class CrossSubjectAuthorizeHttpTest {
    private static final String BASE="/api/d/identity/v1";
    private static final String ANY="IDENTITY_AUTHORIZE_ANY";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder encoder;
    @Autowired Clock clock;

    @Test
    void req_d_003_currentAdminGrantAllowsAnotherSubjectAndRevocationStopsOldToken() throws Exception {
        String admin=login("demo.admin","Admin#2026");
        query(admin,student(),"ROOM_BOOKING_SUBMIT","m2-room")
                .andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(true))
                .andExpect(jsonPath("$.matchedRoles[0]").value("STUDENT"));
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code=?)",ANY);
        query(admin,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.allowed").doesNotExist());
    }

    @Test
    void req_d_003_explicitCustomRoleWorksWithoutAnAdministratorRoleName() throws Exception {
        long caller=student();
        long role=jdbc.queryForObject("INSERT INTO rbac_role(code,name) VALUES ('CUSTOM_REVIEWER','评审') RETURNING id",Long.class);
        jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?)",caller,role);
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT ?,id FROM rbac_permission WHERE code=?",role,ANY);
        query(login("demo.student","Demo#2026"),adminId(),"SYSTEM_CONFIG_WRITE","m2-room")
                .andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(true));
    }

    @Test
    void req_d_003_registeredServiceLoginCanQueryOnlyWithMatchingProof() throws Exception {
        JsonNode account=service();
        String token=login(account.path("username").asText(),"Service-Test#2026");
        query(token,student(),"ROOM_BOOKING_SUBMIT","m2-room")
                .andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(true));
        query(token,student(),"ROOM_BOOKING_SUBMIT","m1-seat").andExpect(status().isForbidden());
        query(token,student(),"ROOM_BOOKING_SUBMIT",null).andExpect(status().isForbidden());
        // A genuine signed token from before binding must not gain service authority retroactively.
        query(token(account.path("id").asLong(),null),student(),"ROOM_BOOKING_SUBMIT","m2-room")
                .andExpect(status().isForbidden());
        query(token(account.path("id").asLong(),"m1-seat"),student(),"ROOM_BOOKING_SUBMIT","m2-room")
                .andExpect(status().isForbidden());
    }

    @Test
    void req_d_003_revokedServiceBindingCannotBeTreatedAsAnOrdinaryPrivilegedUser() throws Exception {
        JsonNode account=service();
        String auth=login(account.path("username").asText(),"Service-Test#2026");
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isOk());
        jdbc.update("UPDATE service_identity SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=?",account.path("id").asLong());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isForbidden());
    }

    @Test
    void req_d_003_servicePermissionIsCheckedLiveAndDoesNotRequireAuditSubmit() throws Exception {
        JsonNode account=service();
        String auth=login(account.path("username").asText(),"Service-Test#2026");
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isOk());
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id IN "
                +"(SELECT role_id FROM user_role WHERE user_id=?)",account.path("id").asLong());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isForbidden());
    }

    @Test
    void req_x_006_selfServiceAuthorizationRequiresCurrentBindingAndMatchingCaller() throws Exception {
        JsonNode account = service();
        long id = account.path("id").asLong();
        String auth = login(account.path("username").asText(), "Service-Test#2026");
        query(auth, id, ANY, "m2-room").andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(true));
        query(auth, id, ANY, "m3-ticket").andExpect(status().isForbidden());
        query(token(id, null), id, ANY, "m2-room").andExpect(status().isForbidden());
        jdbc.update("UPDATE service_identity SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=?", id);
        query(auth, id, ANY, "m2-room").andExpect(status().isForbidden());
    }

    @Test
    void req_d_003_disabledOrDeletedCallerCannotQueryOtherUsers() throws Exception {
        String auth=login("demo.admin","Admin#2026");
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?",adminId());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isForbidden());
        jdbc.update("UPDATE app_user SET enabled=TRUE,deleted_at=CURRENT_TIMESTAMP WHERE id=?",adminId());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isUnauthorized());
    }

    @Test
    void req_d_003_unknownDisabledAndDeletedTargetsHaveTheSameDeniedShape() throws Exception {
        String auth=login("demo.admin","Admin#2026");
        query(auth,Long.MAX_VALUE,"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.matchedRoles").isEmpty());
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?",student());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.matchedRoles").isEmpty());
        jdbc.update("UPDATE app_user SET enabled=TRUE,deleted_at=CURRENT_TIMESTAMP WHERE id=?",student());
        query(auth,student(),"ROOM_BOOKING_SUBMIT","m2-room").andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.matchedRoles").isEmpty());
    }

    @Test
    void req_d_003_headerAloneNeverAllowsStudentToInspectAnAdministrator() throws Exception {
        query(login("demo.student","Demo#2026"),adminId(),"SYSTEM_CONFIG_WRITE","m2-room")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.matchedRoles").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_identity",Long.class)).isZero();
    }

    private long student() { return jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.student'",Long.class); }
    private long adminId() { return jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'",Long.class); }

    private JsonNode service() throws Exception {
        String response=mvc.perform(post(BASE+"/admin/service-accounts").header("Authorization",login("demo.admin","Admin#2026"))
                .header("Idempotency-Key","cross-service").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username","svc.cross.test","password","Service-Test#2026",
                        "service","m2-room","permissions",List.of(ANY)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(response);
    }

    private String token(long id,String service) {
        var claims=JwtClaimsSet.builder().subject(Long.toString(id)).expiresAt(clock.instant().plusSeconds(300));
        if(service!=null) claims.claim("service",service);
        return "Bearer "+encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(),
                claims.build())).getTokenValue();
    }

    private String login(String username,String password) throws Exception {
        String response=mvc.perform(post(BASE+"/auth/login").header("Idempotency-Key","cross-login-"+username)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("username",username,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(response).path("accessToken").asText();
    }

    private ResultActions query(String token,long target,String permission,String caller) throws Exception {
        var request=post(BASE+"/authorize").header("Authorization",token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("subjectId",target,"permission",permission,
                        "resource",Map.of("roomId",2))));
        if(caller!=null) request.header("X-Caller-Service",caller);
        return mvc.perform(request);
    }
}
