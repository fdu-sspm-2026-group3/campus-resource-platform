package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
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
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Testcontainers
@Transactional
class ReceiptDigestHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void req_d_002_loginReceiptCannotBeUsedAsPublicFastPasswordGuessVerifier() throws Exception {
        login("digest-login");
        protectedDigest("auth/login", "digest-login",
                IdentityUserRepository.fingerprint("demo.admin", "Admin#2026", "WEB"));
    }

    @Test
    void req_d_004_serviceIssuanceReceiptAlsoProtectsPasswordAndRetainsReplay() throws Exception {
        String token = login("digest-admin");
        String body = json.writeValueAsString(Map.of("username", "digest.service", "password", "Digest-Password#2026",
                "service", "m2-room", "permissions", java.util.List.of("AUDIT_SUBMIT")));
        String path = "/api/d/identity/v1/admin/service-accounts";
        String first = mvc.perform(post(path).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "digest-service").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String second = mvc.perform(post(path).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "digest-service").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(first).equals(json.readTree(second))).as("service replay").isTrue();
        long caller = jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'", Long.class);
        protectedDigest("service-create:" + caller, "digest-service",
                IdentityUserRepository.fingerprint("digest.service", "Digest-Password#2026", "m2-room", "[AUDIT_SUBMIT]"));
    }

    private String login(String key) throws Exception {
        String response = mvc.perform(post("/api/d/identity/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key)
                .content(json.writeValueAsString(Map.of("username", "demo.admin", "password", "Admin#2026", "channel", "WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).path("accessToken").asText();
    }

    private void protectedDigest(String scope, String key, String publicGuess) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT request_hash,protection_version FROM login_receipt WHERE scope=? AND idempotency_key=?", scope, key);
        assertThat(publicGuess.equals(row.get("request_hash")))
                .as("a database copy alone must not verify public fast password guesses").isFalse();
        assertThat(((Number) row.get("protection_version")).intValue()).isEqualTo(1);
    }
}
