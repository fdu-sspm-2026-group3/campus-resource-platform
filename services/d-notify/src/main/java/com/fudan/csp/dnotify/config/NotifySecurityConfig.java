package com.fudan.csp.dnotify.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dnotify.api.NotifyAccessFilter;
import com.fudan.csp.dnotify.api.NotifyErrorProjection;
import com.fudan.csp.dnotify.api.dto.ErrorResponse;
import com.fudan.csp.dnotify.infrastructure.NotifyIdentityClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

@Configuration
public class NotifySecurityConfig {
    @Bean
    JwtDecoder notifyJwtDecoder(
            @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String uri,
            @Value("${notify.identity.issuer}") String issuer, Clock clock) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        var decoder = NimbusJwtDecoder.withJwkSetUri(uri).restOperations(new RestTemplate(factory)).build();
        var timestamp = new JwtTimestampValidator(Duration.ofSeconds(60));
        timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamp,
                new JwtIssuerValidator(issuer), new JwtClaimValidator<>("exp", Objects::nonNull),
                new JwtClaimValidator<String>("sub", subject -> {
                    try { return subject != null && Long.parseLong(subject) > 0; }
                    catch (NumberFormatException invalid) { return false; }
                })));
        return decoder;
    }

    @Bean
    SecurityFilterChain notifySecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json,
            NotifyIdentityClient identity) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterAfter(new NotifyAccessFilter(identity, json), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.requestMatchers("/actuator/health/**", "/actuator/info",
                        "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html", "/error").permitAll()
                        .requestMatchers("/api/d/notify/v1/**").authenticated().anyRequest().denyAll())
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder)).authenticationEntryPoint(
                        (r, s, e) -> write(json, r, s, 401, "UNAUTHENTICATED", "身份认证失败")))
                .exceptionHandling(e -> e.authenticationEntryPoint(
                        (r, s, x) -> write(json, r, s, 401, "UNAUTHENTICATED", "身份认证失败"))
                        .accessDeniedHandler(
                                (r, s, x) -> write(json, r, s, 403, "FORBIDDEN_MISSING_PERMISSION", "缺少操作权限")));
        return http.build();
    }

    public static void write(ObjectMapper json, jakarta.servlet.http.HttpServletRequest request,
            jakarta.servlet.http.HttpServletResponse response, int status, String code, String message)
            throws java.io.IOException {
        response.setStatus(status); response.setContentType("application/json");
        json.writeValue(response.getOutputStream(),
                ErrorResponse.of(NotifyErrorProjection.code(request, code), message,
                        (String) request.getAttribute("traceId")));
    }
}
