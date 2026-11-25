package com.fudan.csp.didentity.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.security.interfaces.RSAPublicKey;
import java.nio.file.Path;
import com.fudan.csp.didentity.infrastructure.SigningKeyFile;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * REQ-D-002：JWT 的签发密钥与本地验签器。
 *
 * <p>ADR-0010：部署密钥在受限文件中保持稳定，普通重启不撤销令牌；
 * 仅隔离测试可显式允许内存密钥。无效秘密文件拒绝启动，不静默生成替代品。</p>
 */
@Configuration
public class IdentityJwtConfig {

    private static final Logger LOG = LoggerFactory.getLogger(IdentityJwtConfig.class);

    @Bean
    Clock identityClock() {
        return Clock.systemUTC();
    }

    @Bean
    IdentitySigningKey identitySigningKey(
            @Value("${d-identity.jwt.key-file:}") String file,
            @Value("${d-identity.jwt.key-create-enabled:false}") boolean create,
            @Value("${d-identity.jwt.ephemeral-enabled:false}") boolean ephemeral) throws Exception {
        RSAKey key;
        if (!file.isBlank()) {
            key = SigningKeyFile.load(Path.of(file), create);
            LOG.info("已载入持久身份签名密钥 kid={}", key.getKeyID());
        } else {
            if (!ephemeral) throw new IllegalStateException("必须配置身份签名秘密文件");
            key = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString())
                    .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).generate();
            LOG.warn("隔离临时模式：身份签名密钥不持久 kid={}", key.getKeyID());
        }
        return new IdentitySigningKey(key);
    }

    @Bean
    JwtEncoder jwtEncoder(IdentitySigningKey signingKey) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signingKey.key())));
    }

    @Bean
    JwtDecoder jwtDecoder(IdentitySigningKey signingKey, Clock clock,
            @Value("${d-identity.jwt.clock-skew-seconds:60}") long skewSeconds) throws Exception {
        RSAPublicKey publicKey = signingKey.key().toRSAPublicKey();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256).build();
        JwtTimestampValidator timestamp = new JwtTimestampValidator(Duration.ofSeconds(skewSeconds));
        timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestamp, new JwtClaimValidator<>("exp", Objects::nonNull)));
        return decoder;
    }

    /** 签名密钥的持有载体；对外只暴露 {@link #publicJwk()}。 */
    public record IdentitySigningKey(RSAKey key) {
        public RSAKey publicJwk() {
            return key.toPublicJWK();
        }
    }
}
