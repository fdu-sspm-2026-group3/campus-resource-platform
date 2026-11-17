package com.fudan.csp.m2room.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.api.RequestTraceFilter;
import com.fudan.csp.m2room.api.SecurityError;
import com.fudan.csp.m2room.api.SubmissionPermissionFilter;
import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RoomSecurityConfig {
    @Bean
    JwtDecoder roomDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String uri,
            @Value("${csp.identity.connect-timeout-ms}") int connectTimeout,
            @Value("${csp.identity.read-timeout-ms}") int readTimeout, ObjectProvider<Clock> clocks) {
        // 未配置身份服务时仍可启动健康检查，但不能接受未经认证的业务请求。
        if (uri.isBlank()) return token -> { throw new BadJwtException("JWKS is not configured"); };
        Clock clock = clocks.getIfAvailable(Clock::systemUTC);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        var rest = new RestTemplate(factory);
        rest.getInterceptors().add((request, body, execution) -> {
            for (int attempt = 0;; attempt++) {
                try {
                    var response = execution.execute(request, body);
                    if (!response.getStatusCode().is5xxServerError() || attempt == 2) return response;
                    response.close();
                } catch (java.io.IOException failure) {
                    if (attempt == 2) throw failure;
                }
            }
        });
        var decoder = NimbusJwtDecoder.withJwkSetUri(uri).restOperations(rest).cache(new JwksCache(clock)).build();
        var timestamp = new JwtTimestampValidator(Duration.ofSeconds(60));
        timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamp,
                new JwtClaimValidator<>("exp", Objects::nonNull),
                new JwtClaimValidator<String>("sub", subject -> {
                    try { return subject != null && subject.matches("[1-9][0-9]*") && Long.parseLong(subject) > 0; }
                    catch (NumberFormatException invalid) { return false; }
                })));
        return decoder;
    }

    @Bean
    SecurityFilterChain roomSecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json,
            IdentityAuthorizationClient identity, BuildProperties build) throws Exception {
        http.securityMatcher("/api/m2/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new RequestTraceFilter(build.getVersion()), BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new SubmissionPermissionFilter(identity, json), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.decoder(decoder))
                        .authenticationEntryPoint((request, response, failure) -> SecurityError.write(json,
                                request, response, 401, "UNAUTHENTICATED", "未登录或身份认证失败")))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) ->
                        SecurityError.write(json, request, response, 401, "UNAUTHENTICATED", "请先登录"))
                        .accessDeniedHandler((request, response, failure) -> SecurityError.write(json,
                                request, response, 403, "FORBIDDEN_MISSING_PERMISSION", "没有操作权限")));
        return http.build();
    }

    private static final class JwksCache extends ConcurrentMapCache {
        private final Clock clock;
        private long expiresAt;
        private JwksCache(Clock clock) { super("m2-room-jwks", false); this.clock = clock; }
        @Override
        protected synchronized Object lookup(Object key) {
            if (clock.millis() >= expiresAt) super.clear();
            return super.lookup(key);
        }
        @Override
        public synchronized void put(Object key, Object value) {
            super.put(key, value);
            expiresAt = clock.millis() + Duration.ofMinutes(10).toMillis();
        }
    }
}
