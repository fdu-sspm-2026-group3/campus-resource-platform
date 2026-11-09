package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Testcontainers
@Transactional
class IdentityAuthorizeHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    private static final String SUBMIT = "ROOM_BOOKING_SUBMIT";
    private static final String APPROVE = "ROOM_BOOKING_APPROVE";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void req_d_003_m2CanCheckCurrentApplicantsPermission() throws Exception {
        Session student = student();
        String body = json.writeValueAsString(Map.of("subjectId", student.subjectId(),
                "permission", SUBMIT, "resource", Map.of("roomId", 7, "type", "CLASSROOM")));
        authorize(student, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(true))
                .andExpect(jsonPath("$.reason").isNotEmpty())
                .andExpect(jsonPath("$.matchedRoles[0]").value("STUDENT"));
    }

    @Test
    void req_d_003_permissionDeniedIsSuccessfulQuery() throws Exception {
        Session student = student();
        authorize(student, request(student.subjectId(), APPROVE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false))
                .andExpect(jsonPath("$.reason").isNotEmpty())
                .andExpect(jsonPath("$.matchedRoles[0]").value("STUDENT"));
    }

    @Test
    void req_d_003_revocationTakesEffectWithoutRelogin() throws Exception {
        Session student = student();
        String body = request(student.subjectId(), SUBMIT);
        authorize(student, body).andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(true));

        // The same signed token still contains the old permissions after this database change.
        assertThat(jdbc.update("UPDATE user_role SET deleted_at = CURRENT_TIMESTAMP "
                + "WHERE user_id = ? AND deleted_at IS NULL", student.subjectId())).isEqualTo(1);

        authorize(student, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false))
                .andExpect(jsonPath("$.matchedRoles").isEmpty());
    }

    @Test
    void req_d_003_missingOrInvalidTokenIsUnauthorized() throws Exception {
        String body = request(1, SUBMIT);
        mvc.perform(post(BASE + "/authorize").contentType(MediaType.APPLICATION_JSON)
                .header("X-Caller-Service", "m2-room").content(body))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        authorize(new Session(1, "invalid-token"), body)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void req_d_003_callerServiceHeaderCannotAuthorizeAnotherSubject() throws Exception {
        Session student = student();
        long admin = jdbc.queryForObject("SELECT id FROM app_user WHERE username = 'demo.admin'", Long.class);
        assertThat(admin).isNotEqualTo(student.subjectId());
        authorize(student, request(admin, APPROVE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"))
                .andExpect(jsonPath("$.allowed").doesNotExist());
    }

    @Test
    void req_d_003_invalidPayloadReturnsContractError() throws Exception {
        Session student = student();
        String id = Long.toString(student.subjectId());
        for (String body : List.of("{}", "{", "null",
                "{\"subjectId\":0,\"permission\":\"ROOM_BOOKING_SUBMIT\"}",
                "{\"subjectId\":\"" + id + "\",\"permission\":\"ROOM_BOOKING_SUBMIT\"}",
                "{\"subjectId\":" + id + ",\"permission\":\" \"}",
                "{\"subjectId\":" + id + ",\"permission\":123}",
                "{\"subjectId\":" + id + ",\"permission\":\"ROOM_BOOKING_SUBMIT\",\"resource\":[]}",
                "{\"subjectId\":" + id + ",\"permission\":\"ROOM_BOOKING_SUBMIT\",\"extra\":true}")) {
            authorize(student, body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                    .andExpect(jsonPath("$.traceId").isNotEmpty());
        }
    }

    private Session student() throws Exception {
        JsonNode login = json.readTree(mvc.perform(post(BASE + "/auth/login")
                .header("Idempotency-Key", "authorize-test-student")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", "demo.student",
                        "password", "Demo#2026", "channel", "WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        return new Session(login.path("user").path("id").asLong(), login.path("accessToken").asText());
    }

    private String request(long subjectId, String permission) throws Exception {
        return json.writeValueAsString(Map.of("subjectId", subjectId, "permission", permission));
    }

    private ResultActions authorize(Session session, String body) throws Exception {
        return mvc.perform(post(BASE + "/authorize").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + session.accessToken())
                .header("X-Caller-Service", "m2-room").content(body));
    }

    private record Session(long subjectId, String accessToken) {}
}
