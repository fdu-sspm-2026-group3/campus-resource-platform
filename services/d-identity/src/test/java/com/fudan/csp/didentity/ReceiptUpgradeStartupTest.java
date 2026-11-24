package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.LoginModels.LoginResult;
import com.fudan.csp.didentity.application.LoginModels.UserView;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import com.fudan.csp.didentity.infrastructure.SigningKeyFile;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class ReceiptUpgradeStartupTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path directory;
    private JdbcTemplate jdbc;
    private Path rsa, mac;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void req_d_002_prepareDisposableV4DatabaseAndIndependentSecret() throws Exception {
        var flyway = Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .placeholders(Map.of("m2DemoRoomId", "0")).target("4").cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        rsa = directory.resolve("rsa/signing.jwk");
        SigningKeyFile.load(rsa, true);
        mac = directory.resolve("receipts/mac.key");
        Files.createDirectory(mac.getParent(), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        writeMac();
    }

    @Test
    void req_d_002_v4ReceiptIsProtectedBeforeServingAndReplaysSameSignedResponseAfterRestart() throws Exception {
        long user = jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'", Long.class);
        var key = SigningKeyFile.load(rsa, false);
        var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        var now = Clock.systemUTC().instant();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(),
                JwtClaimsSet.builder().subject(Long.toString(user)).issuedAt(now).expiresAt(now.plusSeconds(3600))
                        .claim("roles", List.of("SYSADMIN")).claim("permissions", List.of("IDENTITY_MANAGE")).build()))
                .getTokenValue();
        String response = json.writeValueAsString(new LoginResult(token, 3600,
                new UserView(user, "demo.admin", "管理员夹具", null, List.of("SYSADMIN"), List.of("IDENTITY_MANAGE"))));
        String raw = IdentityUserRepository.fingerprint("demo.admin", "Admin#2026", "WEB");
        jdbc.update("INSERT INTO login_receipt(scope,idempotency_key,request_hash,response) VALUES "
                + "('auth/login','legacy-login',?,CAST(? AS jsonb))", raw, response);
        jdbc.update("INSERT INTO login_receipt(scope,idempotency_key,request_hash,response) "
                + "SELECT 'legacy-extra','bulk-'||n,?,CAST(? AS jsonb) FROM generate_series(1,503) n", raw, response);
        String before = jdbc.queryForObject("SELECT response::text FROM login_receipt WHERE idempotency_key='legacy-login'", String.class);
        String protectedHash;
        try (var first = start(false)) {
            assertThat(jdbc.queryForObject("SELECT protection_version FROM login_receipt WHERE idempotency_key='legacy-login'", Integer.class)).isEqualTo(1);
            protectedHash = jdbc.queryForObject("SELECT request_hash FROM login_receipt WHERE idempotency_key='legacy-login'", String.class);
            assertThat(raw.equals(protectedHash)).isFalse();
            assertThat(jdbc.queryForObject("SELECT response::text FROM login_receipt WHERE idempotency_key='legacy-login'", String.class)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM receipt_secret_binding", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE protection_version=0", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE response=CAST(? AS jsonb)",
                    Long.class, response)).isEqualTo(504);
            assertThat(jdbc.queryForObject("SELECT count(DISTINCT request_hash) FROM login_receipt", Long.class)).isEqualTo(2);
            try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
                // Send the whole PostgreSQL script, including its dollar-quoted DO block.
                statement.execute(new org.springframework.core.io.ClassPathResource("db/migration/V5__receipt_digest_protection.sql")
                        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            }
            replay(first, response);
        }
        try (var restarted = start(false)) {
            assertThat(jdbc.queryForObject("SELECT request_hash FROM login_receipt WHERE idempotency_key='legacy-login'", String.class)).isEqualTo(protectedHash);
            replay(restarted, response);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "changed", "unsafe", "ephemeral"})
    void req_d_002_boundDatabaseRefusesLostWrongUnsafeOrEphemeralReplacementSecret(String mode) throws Exception {
        try (var initial = start(false)) {
            // Closing a real context commits the first binding before the fault is introduced.
            assertThat(initial.isActive()).isTrue();
        }
        if (mode.equals("missing")) Files.delete(mac);
        if (mode.equals("changed")) writeMac();
        if (mode.equals("unsafe")) Files.setPosixFilePermissions(mac, PosixFilePermissions.fromString("rw-r--r--"));
        byte[] previous = Files.exists(mac) ? Files.readAllBytes(mac) : null;
        String binding = jdbc.queryForObject("SELECT key_fingerprint FROM receipt_secret_binding", String.class);
        assertThatThrownBy(() -> { try (var rejected = start(mode.equals("ephemeral"))) {
            // A successful start is a failed rejection assertion below.
        }}).isInstanceOf(RuntimeException.class).hasStackTraceContaining("回执");
        assertThat(jdbc.queryForObject("SELECT key_fingerprint FROM receipt_secret_binding", String.class)).isEqualTo(binding);
        if (previous == null) assertThat(Files.exists(mac)).isFalse();
        else assertThat(java.util.Arrays.equals(previous, Files.readAllBytes(mac))).isTrue();
    }

    private void replay(ConfigurableApplicationContext context, String original) throws Exception {
        String base = "http://127.0.0.1:" + ((ServletWebServerApplicationContext) context).getWebServer().getPort()
                + "/api/d/identity/v1/auth/login";
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", "legacy-login");
        var http = new TestRestTemplate();
        var response = http.exchange(base, HttpMethod.POST, new HttpEntity<>(
                Map.of("username", "demo.admin", "password", "Admin#2026", "channel", "WEB"), headers), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(json.readTree(original).equals(response.getBody())).as("historical signed response is preserved").isTrue();
        var different = http.exchange(base, HttpMethod.POST, new HttpEntity<>(
                Map.of("username", "demo.student", "password", "Demo#2026", "channel", "WEB"), headers), JsonNode.class);
        assertThat(different.getStatusCode().value()).isEqualTo(409);
        assertThat(different.getBody().path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }

    private void writeMac() throws Exception {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        Files.writeString(mac, "csp-receipt-mac-v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "\n");
        Files.setPosixFilePermissions(mac, PosixFilePermissions.fromString("rw-------"));
    }

    private ConfigurableApplicationContext start(boolean ephemeral) {
        var props = new java.util.HashMap<String, Object>();
        props.put("server.port", "0");
        props.put("spring.datasource.url", PG.getJdbcUrl());
        props.put("spring.datasource.username", PG.getUsername());
        props.put("spring.datasource.password", PG.getPassword());
        props.put("d-identity.jwt.key-file", rsa.toString());
        props.put("d-identity.jwt.key-create-enabled", false);
        props.put("d-identity.jwt.ephemeral-enabled", false);
        props.put("d-identity.receipts.key-file", ephemeral ? "" : mac.toString());
        props.put("d-identity.receipts.key-create-enabled", true);
        props.put("d-identity.receipts.ephemeral-enabled", ephemeral);
        props.put("d-identity.audit.scheduler-enabled", false);
        return new SpringApplicationBuilder(DIdentityApplication.class).profiles("test")
                .initializers(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("receipt-startup-fixture", props))).run();
    }
}
