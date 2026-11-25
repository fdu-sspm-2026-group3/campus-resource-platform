package com.fudan.csp.dspace.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dspace.api.ApiError;
import com.fudan.csp.dspace.api.ResponseHeadersFilter;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.*;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

@Configuration
public class QuerySecurityConfig {
    @Bean Clock queryClock() { return Clock.systemUTC(); }

    @Bean
    JwtDecoder queryJwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String uri,
            Clock clock) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(3000);
        var rest = new RestTemplate(factory);
        rest.getInterceptors().add((request, body, execution) -> {
            for (int attempt = 0; ; attempt++) {
                try { return execution.execute(request, body); }
                catch (java.io.IOException e) { if (attempt >= 2) throw e; }
            }
        });
        var cache = new JwksCache(clock);
        // 身份服务暂不可达时仍启动；缓存命中的已知公钥可继续本地验签。
        try {
            String jwks = rest.getForObject(uri, String.class);
            if (jwks != null) cache.put(uri, jwks);
        }
        catch (RestClientException e) { LoggerFactory.getLogger(getClass()).warn("JWKS 预热失败，将在认证时重试"); }
        var decoder = NimbusJwtDecoder.withJwkSetUri(uri).restOperations(rest).cache(cache).build();
        var timestamp = new JwtTimestampValidator(Duration.ofSeconds(60));
        timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamp,
                new JwtClaimValidator<>("exp", Objects::nonNull)));
        return decoder;
    }

    @Bean
    SecurityFilterChain querySecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json,
            BuildProperties build, @Value("${dspace.d-identity.base-url}") String identityBase) throws Exception {
        var authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("permissions");
        authorities.setAuthorityPrefix("");
        var authentication = new JwtAuthenticationConverter();
        authentication.setJwtGrantedAuthoritiesConverter(authorities);
        http.csrf(csrf -> csrf.disable()).sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ResponseHeadersFilter(build.getVersion()), BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new CurrentSpacePermission(identityBase, json), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.requestMatchers("/actuator/health/**", "/actuator/info",
                        "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/d/space/v1/**", "/api/d/space/v2/**").authenticated()
                        .requestMatchers("/api/d/space/v1/**", "/api/d/space/v2/**").hasAuthority("SPACE_MANAGE").anyRequest().denyAll())
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(authentication))
                        .authenticationEntryPoint((r, s, e) -> ApiError.write(json, r, s, 401,
                                "UNAUTHENTICATED", "未登录或身份认证失败")))
                .exceptionHandling(e -> e.authenticationEntryPoint((r, s, x) -> ApiError.write(json, r, s, 401,
                        "UNAUTHENTICATED", "未登录或身份认证失败"))
                        .accessDeniedHandler((r, s, x) -> ApiError.write(json, r, s, 403,
                                "FORBIDDEN_MISSING_PERMISSION", "缺少操作权限")));
        return http.build();
    }
}
