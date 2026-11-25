package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import com.fudan.csp.didentity.config.IdentityJwtConfig.IdentitySigningKey;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class IdentityTestIsolationTest {
    @TempDir static Path home;
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired IdentitySigningKey signingKey;

    @DynamicPropertySource
    static void isolatedHome(DynamicPropertyRegistry properties) {
        properties.add("user.home",()->home.toString());
    }

    @Test
    void req_d_002_defaultIntegrationTestsNeverCreateDeveloperSigningSecrets() {
        assertThat(signingKey.key().isPrivate()).isTrue();
        assertThat(signingKey.publicJwk().isPrivate()).isFalse();
        assertThat(Files.exists(home.resolve(".csp/identity/signing.jwk"))).isFalse();
        assertThat(Files.exists(home.resolve(".csp/identity-receipts/mac.key"))).isFalse();
    }
}
