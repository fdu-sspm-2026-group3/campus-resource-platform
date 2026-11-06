package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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

/**
 * G2-06：登录签发 JWT 与 JWKS 公钥发布的真实 HTTP 行为（REQ-D-002）。
 *
 * <p>夹具为真实 PostgreSQL（R-18），登录使用 R__seed_identity.sql 的演示账号，
 * 因此同时证明种子可用。不 mock 认证、密码校验或签名逻辑。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class IdentityLoginHttpTest {

    private static final String LOGIN = "/api/d/identity/v1/auth/login";
    private static final String JWKS = "/api/d/identity/v1/.well-known/jwks.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private String loginBody(String username, String password) throws Exception {
        return JSON.writeValueAsString(Map.of("username", username, "password", password, "channel", "WEB"));
    }

    private ResultActions attempt(String username, String password, String key) throws Exception {
        return mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key).content(loginBody(username, password)));
    }

    private String token(String username, String password, String key) throws Exception {
        String body = attempt(username, password, key)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).path("accessToken").asText();
    }

    private static JsonNode jwtPayload(String token) throws Exception {
        String[] parts = token.split("\\.");
        assertThat(parts).as("JWT 必须由三段组成").hasSize(3);
        return JSON.readTree(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
    }

    @Test
    void req_m1_008_crossUserViolationPermissionIsLimitedToDesignatedRoles() throws Exception {
        String permission="SEAT_VIOLATION_READ_ALL";
        assertThat(jwtPayload(token("demo.admin","Admin#2026","violation-admin")).path("permissions"))
                .extracting(JsonNode::asText).contains(permission);
        assertThat(jwtPayload(token("demo.student","Demo#2026","violation-student")).path("permissions"))
                .extracting(JsonNode::asText).doesNotContain(permission);
        assertThat(jdbc.queryForList("""
                SELECT r.code FROM role_permission rp
                JOIN rbac_role r ON r.id=rp.role_id
                JOIN rbac_permission p ON p.id=rp.permission_id
                WHERE rp.deleted_at IS NULL AND p.code=?
                """,String.class,permission)).containsExactlyInAnyOrder("SYSTEM_ADMIN","OPERATIONS_ADMIN");
    }

    @Test
    void req_d_002_seededStudentCanLoginAndTokenCarriesRolesAndPermissions() throws Exception {
        String body = attempt("demo.student", "Demo#2026", "login-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken", not(emptyString())))
                .andExpect(jsonPath("$.expiresIn", greaterThan(0)))
                .andExpect(jsonPath("$.user.username", is("demo.student")))
                .andExpect(jsonPath("$.user.displayName", not(emptyString())))
                .andExpect(jsonPath("$.user.roles", hasItem("STUDENT")))
                .andExpect(jsonPath("$.user.permissions", hasItem("SEAT_BOOK")))
                // 院系取自种子关联；REQ-M1-001 的可见性过滤依赖它
                .andExpect(jsonPath("$.user.departmentId", notNullValue()))
                .andReturn().getResponse().getContentAsString();

        JsonNode payload = jwtPayload(JSON.readTree(body).path("accessToken").asText());
        assertThat(payload.path("sub").asText()).as("sub 必须是用户 ID 字符串").matches("\\d+");
        assertThat(payload.path("exp").isIntegralNumber()).as("exp 必须是 Unix 秒").isTrue();
        assertThat(payload.path("departmentId").isIntegralNumber())
                .as("departmentId 必须进令牌，否则 M1 无法做院系可见性过滤").isTrue();
        assertThat(payload.path("permissions").toString()).contains("SEAT_BOOK");
        assertThat(payload.path("roles").toString()).contains("STUDENT");
    }

    @Test
    void req_d_002_wrongPasswordReturns401WithoutRevealingWhichFieldFailed() throws Exception {
        attempt("demo.student", "wrong-password", "login-bad")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is("BAD_CREDENTIALS")))
                .andExpect(jsonPath("$.message", not(containsStringIgnoringCase("password"))))
                // 不得回显凭据
                .andExpect(jsonPath("$.message", not(containsString("wrong-password"))));
    }

    @Test
    void req_d_002_unknownUserReturnsSameErrorAsWrongPassword() throws Exception {
        String missing = mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "login-absent")
                        .content(loginBody("no-such-user", "Demo#2026")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is("BAD_CREDENTIALS")))
                .andReturn().getResponse().getContentAsString();
        String wrong = attempt("demo.student", "wrong-password", "login-wrong")
                .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(missing).path("message").asText())
                .as("用户不存在与密码错误必须给出同一提示，避免账号枚举")
                .isEqualTo(JSON.readTree(wrong).path("message").asText());
    }

    @Test
    void req_d_002_disabledAccountCannotLogin() throws Exception {
        jdbc.update("UPDATE app_user SET enabled = FALSE WHERE username = 'demo.student'");
        attempt("demo.student", "Demo#2026", "login-disabled")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("ACCOUNT_DISABLED")));
    }

    @Test
    void req_d_002_sameKeyAndSameBodyReplaysFirstToken() throws Exception {
        String first = token("demo.student", "Demo#2026", "replay-key");
        String second = token("demo.student", "Demo#2026", "replay-key");
        assertThat(second).as("同键同体必须返回首次签发的令牌，不重复签发").isEqualTo(first);
    }

    @Test
    void req_d_002_sameKeyWithDifferentBodyReturns409() throws Exception {
        token("demo.student", "Demo#2026", "conflict-key");
        attempt("demo.admin", "Admin#2026", "conflict-key")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY")));
    }

    @Test
    void req_d_002_replayStillRequiresValidCredentials() throws Exception {
        String first = token("demo.student", "Demo#2026", "replay-after-change");
        // 口令变更后，旧幂等键不能再换出可用令牌
        jdbc.update("UPDATE app_user SET password_hash = 'not-a-valid-hash' WHERE username = 'demo.student'");
        attempt("demo.student", "Demo#2026", "replay-after-change")
                .andExpect(status().isUnauthorized());
        assertThat(first).isNotEmpty();
    }

    @Test
    void req_d_002_loginWithoutIdempotencyKeyIsRejected() throws Exception {
        mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("demo.student", "Demo#2026")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("INVALID_ARGUMENT")));
    }

    @Test
    void req_d_002_blankCredentialsAreRejectedAsInvalidArgument() throws Exception {
        mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "blank").content(loginBody("", "")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("INVALID_ARGUMENT")));
    }

    @Test
    void req_d_002_jwksIsPublicAndExposesOnlyPublicMaterial() throws Exception {
        String body = mvc.perform(get(JWKS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys", hasSize(1)))
                .andExpect(jsonPath("$.keys[0].kty", is("RSA")))
                .andExpect(jsonPath("$.keys[0].use", is("sig")))
                .andExpect(jsonPath("$.keys[0].alg", is("RS256")))
                .andExpect(jsonPath("$.keys[0].kid", not(emptyString())))
                .andExpect(jsonPath("$.keys[0].n", not(emptyString())))
                .andExpect(jsonPath("$.keys[0].e", not(emptyString())))
                .andReturn().getResponse().getContentAsString();

        JsonNode jwk = JSON.readTree(body).path("keys").get(0);
        assertThat(jwk.fieldNames()).toIterable()
                .as("RsaPublicJwk 为 additionalProperties:false，字段必须恰好是契约列出的六个")
                .containsExactlyInAnyOrder("kty", "kid", "use", "alg", "n", "e");
        assertThat(body).doesNotContainIgnoringCase("private");
    }

    @Test
    void req_d_002_jwksKeyVerifiesTheIssuedToken() throws Exception {
        String token = token("demo.student", "Demo#2026", "jwks-match");
        JsonNode keys = JSON.readTree(mvc.perform(get(JWKS)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("keys");
        assertThat(keys).hasSize(1);

        // 用 JWKS 公布的 n/e 重建公钥并验签：证明令牌确由对外公布的这把钥匙签出，
        // 这是各服务"本地验签、不逐次调用身份服务"能够成立的前提。
        var n = new BigInteger(1, Base64.getUrlDecoder().decode(keys.get(0).path("n").asText()));
        var e = new BigInteger(1, Base64.getUrlDecoder().decode(keys.get(0).path("e").asText()));
        var key = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key);
        String[] parts = token.split("\\.");
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    void req_d_002_tokenCannotBeForgedWithAnotherKey() throws Exception {
        String token = token("demo.student", "Demo#2026", "forgery");
        String[] parts = token.split("\\.");
        // 篡改 sub 后签名必须失效
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                        .replace("\"sub\":\"", "\"sub\":\"9").getBytes(StandardCharsets.UTF_8));
        JsonNode keys = JSON.readTree(mvc.perform(get(JWKS)).andReturn().getResponse().getContentAsString())
                .path("keys");
        var n = new BigInteger(1, Base64.getUrlDecoder().decode(keys.get(0).path("n").asText()));
        var e = new BigInteger(1, Base64.getUrlDecoder().decode(keys.get(0).path("e").asText()));
        var key = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key);
        verifier.update((parts[0] + "." + forgedPayload).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2])))
                .as("篡改载荷后签名必须验证失败").isFalse();
    }
}
