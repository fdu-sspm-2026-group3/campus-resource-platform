package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.*;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
@Transactional
class ConfigCurrentAuthorizationHttpTest {
    private static final String ROOT="/api/d/identity/v1";
    private static final String KEY="m1.booking.max-hours";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired JwtEncoder encoder;
    @Autowired Clock clock;

    @Test
    void req_d_005_revokedConfigPermissionCannotWriteOrReplayWithAnOldToken() throws Exception {
        String token=login("demo.admin","Admin#2026");
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code='SYSTEM_CONFIG_WRITE')");
        update(token,"{\"value\":3}").andExpect(status().isForbidden());
        unchanged();
    }

    @Test
    void req_d_005_newConfigPermissionWorksWithoutIssuingAnotherToken() throws Exception {
        String token=login("demo.student","Demo#2026");
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT r.id,p.id "
                +"FROM rbac_role r CROSS JOIN rbac_permission p WHERE r.code='STUDENT' AND p.code='SYSTEM_CONFIG_WRITE'");
        update(token,"{\"value\":3}").andExpect(status().isOk()).andExpect(jsonPath("$.value").value(3));
    }

    @Test
    void req_d_005_disabledAndDeletedAccountsCannotReadOrModifyConfigurations() throws Exception {
        String token=login("demo.admin","Admin#2026");
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username='demo.admin'");
        mvc.perform(get(ROOT+"/configs/"+KEY).header("Authorization",token)).andExpect(status().isForbidden());
        update(token,"{\"value\":3}").andExpect(status().isForbidden());
        jdbc.update("UPDATE app_user SET enabled=TRUE,deleted_at=CURRENT_TIMESTAMP WHERE username='demo.admin'");
        mvc.perform(get(ROOT+"/configs").header("Authorization",token)).andExpect(status().isUnauthorized());
        update(token,"{\"value\":3}").andExpect(status().isUnauthorized());
        unchanged();
    }

    @ParameterizedTest
    @ValueSource(strings={"0","-1","not-a-user"})
    void req_d_005_invalidSignedSubjectCannotBecomeAConfigurationOperator(String subject) throws Exception {
        var claims=JwtClaimsSet.builder().subject(subject).claim("permissions",List.of("SYSTEM_CONFIG_WRITE"))
                .expiresAt(clock.instant().plusSeconds(300)).build();
        String token="Bearer "+encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(),claims)).getTokenValue();
        update(token,"{\"value\":3}").andExpect(status().isUnauthorized());
        unchanged();
    }

    @ParameterizedTest
    @ValueSource(strings={"{","[]","{\"value\":3,\"extra\":true}"})
    void req_d_005_malformedOrUnknownConfigurationFieldsDoNotWrite(String body) throws Exception {
        update(login("demo.admin","Admin#2026"),body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        unchanged();
    }

    @Test
    void req_d_005_explicitNullStillWorksForAnUnrestrictedJsonConfiguration() throws Exception {
        jdbc.update("INSERT INTO system_config(config_key,config_value) VALUES ('test.null','1'::jsonb)");
        mvc.perform(put(ROOT+"/configs/test.null").header("Authorization",login("demo.admin","Admin#2026"))
                .header("Idempotency-Key","explicit-null").contentType(MediaType.APPLICATION_JSON).content("{\"value\":null}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(org.hamcrest.Matchers.nullValue()));
    }

    private void unchanged() {
        assertThat(jdbc.queryForObject("SELECT config_value::int FROM system_config WHERE config_key=?",Integer.class,KEY)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key=?",Long.class,KEY)).isZero();
    }
    private ResultActions update(String token,String body) throws Exception {
        return mvc.perform(put(ROOT+"/configs/"+KEY).header("Authorization",token).header("Idempotency-Key","current-config")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
    private String login(String username,String password) throws Exception {
        String response=mvc.perform(post(ROOT+"/auth/login").header("Idempotency-Key","cfg-current-"+username)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("username",username,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(response).path("accessToken").asText();
    }
}
