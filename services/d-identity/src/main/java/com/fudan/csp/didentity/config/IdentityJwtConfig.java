package com.fudan.csp.didentity.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.security.interfaces.RSAPublicKey;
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
 * <p>密钥只存在内存中：身份服务重启后换新密钥，各消费方缓存 10 分钟后自动跟随
 * （docs/14 §1.3）。这样既不把私钥写进仓库（R-27），也不需要额外的密钥库运维。</p>
 */
@Configuration
public class IdentityJwtConfig {

    private static final Logger LOG = LoggerFactory.getLogger(IdentityJwtConfig.class);

    @Bean
    Clock identityClock() {
        return Clock.systemUTC();
    }

    @Bean
    IdentitySigningKey identitySigningKey() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048)
                .keyID(UUID.randomUUID().toString())
                .keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.RS256)
                .generate();
        // 只记录 kid，不记录任何密钥材料。
        LOG.info("已生成身份服务签名密钥 kid={}（内存态，重启后更换）", key.getKeyID());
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
