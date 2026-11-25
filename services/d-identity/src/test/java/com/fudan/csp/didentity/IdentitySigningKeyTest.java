package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fudan.csp.didentity.config.IdentityJwtConfig;
import com.fudan.csp.didentity.config.IdentityJwtConfig.IdentitySigningKey;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;

class IdentitySigningKeyTest {
    @TempDir Path directory;

    @Test
    void req_d_002_restartKeepsKeyAndPreviouslyIssuedTokenValid() throws Exception {
        Path file=directory.resolve("identity/signing.jwk");
        AtomicReference<String> token=new AtomicReference<>();
        AtomicReference<String> kid=new AtomicReference<>();
        runner(file,true,false).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            IdentitySigningKey key=ctx.getBean(IdentitySigningKey.class);
            kid.set(key.key().getKeyID());
            token.set(ctx.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(
                    JwsHeader.with(SignatureAlgorithm.RS256).build(),
                    JwtClaimsSet.builder().subject("42").expiresAt(ctx.getBean(java.time.Clock.class).instant().plusSeconds(300)).build()))
                    .getTokenValue());
            assertThat(key.publicJwk().isPrivate()).isFalse();
        });
        assertThat(Files.isRegularFile(file)).isTrue();
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(file.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        byte[] first=Files.readAllBytes(file);
        runner(file,false,false).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(IdentitySigningKey.class).key().getKeyID()).isEqualTo(kid.get());
            assertThat(ctx.getBean(JwtDecoder.class).decode(token.get()).getSubject()).isEqualTo("42");
        });
        assertThat(Files.readAllBytes(file)).isEqualTo(first);
    }

    @Test
    void req_d_002_missingProvisionedKeyFailsInsteadOfGenerating() {
        Path file=directory.resolve("absent.jwk");
        runner(file,false,false).run(ctx -> assertThat(ctx).hasFailed());
        assertThat(Files.exists(file)).isFalse();
    }

    @Test
    void req_d_002_corruptFileIsNotOverwrittenEvenWhenCreationAllowed() throws Exception {
        Path file=write("corrupt.jwk","invalid key content");
        runner(file,true,false).run(ctx -> assertThat(ctx).hasFailed());
        assertThat(Files.readString(file)).isEqualTo("invalid key content");
    }

    @Test
    void req_d_002_publicOnlyKeyCannotBeUsedAsSigningSecret() throws Exception {
        Path file=write("public.jwk",new RSAKeyGenerator(2048).keyID("public-only").generate().toPublicJWK().toJSONString());
        String before=Files.readString(file);
        runner(file,true,false).run(ctx -> assertThat(ctx).hasFailed());
        assertThat(Files.readString(file)).isEqualTo(before);
    }

    @Test
    void req_d_002_weakRsaKeyIsRejected() throws Exception {
        KeyPairGenerator generator=KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        var pair=generator.generateKeyPair();
        RSAKey weak=new RSAKey.Builder((RSAPublicKey)pair.getPublic()).privateKey((RSAPrivateKey)pair.getPrivate())
                .keyID("weak-key").algorithm(JWSAlgorithm.RS256).keyUse(KeyUse.SIGNATURE).build();
        Path file=write("weak.jwk",weak.toJSONString());
        runner(file,false,false).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void req_d_002_symbolicKeyFileIsRejected() throws Exception {
        Path real=write("real.jwk",new RSAKeyGenerator(2048).keyID("real").generate().toJSONString());
        Path link=directory.resolve("link.jwk");
        Files.createSymbolicLink(link,real);
        runner(link,true,false).run(ctx -> assertThat(ctx).hasFailed());
        assertThat(Files.isSymbolicLink(link)).isTrue();
    }

    @Test
    void req_d_002_worldReadableSecretIsRejectedWithoutChangingIt() throws Exception {
        Path file=write("readable.jwk",new RSAKeyGenerator(2048).keyID("readable").generate().toJSONString());
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-r--r--"));
        runner(file,false,false).run(ctx -> assertThat(ctx).hasFailed());
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-r--r--"));
    }

    @Test
    void req_d_002_simultaneousFirstLoadsShareThePersistedKey() throws Exception {
        Path file=directory.resolve("concurrent/signing.jwk");
        var executor=Executors.newFixedThreadPool(2);
        try {
            var first=executor.submit(() -> kid(file,true));
            var second=executor.submit(() -> kid(file,true));
            assertThat(first.get()).isEqualTo(second.get());
            assertThat(RSAKey.parse(Files.readString(file)).getKeyID()).isEqualTo(first.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void req_d_002_ephemeralModeRequiresExplicitPermission() {
        runner(null,false,false).run(ctx -> assertThat(ctx).hasFailed());
        AtomicReference<String> first=new AtomicReference<>();
        runner(null,false,true).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            first.set(ctx.getBean(IdentitySigningKey.class).key().getKeyID());
        });
        runner(null,false,true).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(IdentitySigningKey.class).key().getKeyID()).isNotEqualTo(first.get());
        });
    }

    private Path write(String name,String value) throws Exception {
        Path file=directory.resolve(name);
        Files.writeString(file,value);
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private String kid(Path file,boolean create) {
        AtomicReference<String> id=new AtomicReference<>();
        runner(file,create,false).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            id.set(ctx.getBean(IdentitySigningKey.class).key().getKeyID());
        });
        return id.get();
    }

    private ApplicationContextRunner runner(Path file,boolean create,boolean ephemeral) {
        return new ApplicationContextRunner().withUserConfiguration(IdentityJwtConfig.class).withPropertyValues(
                "d-identity.jwt.key-file="+(file==null?"":file),
                "d-identity.jwt.key-create-enabled="+create,
                "d-identity.jwt.ephemeral-enabled="+ephemeral);
    }
}
