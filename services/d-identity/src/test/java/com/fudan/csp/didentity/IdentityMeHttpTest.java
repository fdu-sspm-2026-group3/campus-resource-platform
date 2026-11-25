package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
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
class IdentityMeHttpTest {
    private static final String BASE = "/api/d/identity/v1";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired Clock clock;

    @Test
    void req_d_002_meReturnsOnlyTheSignedInUsersContractFields() throws Exception {
        Session student = student();
        long adminId = jdbc.queryForObject("SELECT id FROM app_user WHERE username = 'demo.admin'", Long.class);
        String response = mvc.perform(get(BASE + "/me")
                        .header("Authorization", "Bearer " + student.accessToken())
                        .param("subjectId", Long.toString(adminId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode user = json.readTree(response);
        Set<String> fields = new HashSet<>();
        user.fieldNames().forEachRemaining(fields::add);

        assertThat(fields).containsExactlyInAnyOrder(
                "id", "username", "displayName", "departmentId", "roles", "permissions");
        assertThat(user.path("id").asLong()).isEqualTo(student.id()).isNotEqualTo(adminId);
        assertThat(user.path("username").asText()).isEqualTo("demo.student");
        assertThat(user.path("displayName").asText()).isEqualTo(student.displayName());
        assertThat(user.path("departmentId").asLong()).isEqualTo(student.departmentId());
        assertThat(json.convertValue(user.path("roles"), String[].class)).containsExactly("STUDENT");
        assertThat(json.convertValue(user.path("permissions"), String[].class))
                .containsExactlyInAnyOrder("ROOM_BOOKING_SUBMIT", "SEAT_BOOK", "TICKET_READ", "TICKET_REPORT");
    }

    @Test
    void req_d_002_meKeepsNullDepartmentForUnassignedUser() throws Exception {
        Session admin = login("demo.admin", "Admin#2026");
        String response = me(admin.accessToken()).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(response).path("departmentId").isNull()).isTrue();
    }

    @Test
    void req_d_002_meUsesCurrentProfileAndGrantsWithAnOldToken() throws Exception {
        Session student = student();
        assertThat(jdbc.update("UPDATE app_user SET display_name = ? WHERE id = ?",
                "更新后的展示名", student.id())).isEqualTo(1);
        assertThat(jdbc.update("UPDATE user_role SET deleted_at = CURRENT_TIMESTAMP "
                + "WHERE user_id = ? AND deleted_at IS NULL", student.id())).isEqualTo(1);

        me(student.accessToken()).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("更新后的展示名"))
                .andExpect(jsonPath("$.roles").isEmpty())
                .andExpect(jsonPath("$.permissions").isEmpty());
    }

    @Test
    void req_d_002_meRejectsAccountDisabledAfterLogin() throws Exception {
        Session student = student();
        assertThat(jdbc.update("UPDATE app_user SET enabled = false WHERE id = ?", student.id())).isEqualTo(1);
        me(student.accessToken()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
    }

    @Test
    void req_d_002_meRejectsAccountDeletedAfterLogin() throws Exception {
        Session student = student();
        assertThat(jdbc.update("UPDATE app_user SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?",
                student.id())).isEqualTo(1);
        me(student.accessToken()).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void req_d_002_meRequiresAValidLoginToken() throws Exception {
        mvc.perform(get(BASE + "/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        me("invalid-token").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void req_d_002_meRejectsInvalidOrUnknownSignedSubjects() throws Exception {
        for (String subject : new String[]{"not-a-user-id", "0", Long.toString(Long.MAX_VALUE)}) {
            var claims = JwtClaimsSet.builder().subject(subject)
                    .expiresAt(clock.instant().plusSeconds(60)).build();
            var header = JwsHeader.with(SignatureAlgorithm.RS256).build();
            String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
            me(token).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
    }

    private Session student() throws Exception {
        return login("demo.student", "Demo#2026");
    }

    private Session login(String username, String password) throws Exception {
        String response = mvc.perform(post(BASE + "/auth/login")
                        .header("Idempotency-Key", "me-test-" + username)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("username", username,
                                "password", password, "channel", "WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode login = json.readTree(response);
        JsonNode user = login.path("user");
        return new Session(user.path("id").asLong(), user.path("displayName").asText(),
                user.path("departmentId").asLong(), login.path("accessToken").asText());
    }

    private ResultActions me(String token) throws Exception {
        return mvc.perform(get(BASE + "/me").header("Authorization", "Bearer " + token));
    }

    private record Session(long id, String displayName, long departmentId, String accessToken) {}
}
