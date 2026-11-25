package com.fudan.csp.m3ticket.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.api.ApiError;
import com.fudan.csp.m3ticket.api.TicketPermissionFilter;
import com.fudan.csp.m3ticket.api.TicketTraceFilter;
import com.fudan.csp.m3ticket.infrastructure.TicketPermissionClient;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.web.client.RestTemplate;

/**
 * 认证与时钟（与 m1-seat / d-space 同一方案：JWKS 本地验签，不逐次调身份服务）。
 *
 * <p>契约 §5 已把权限码冻结为 {@code TICKET_REPORT} / {@code TICKET_READ} /
 * {@code TICKET_DISPATCH} / {@code TICKET_REPAIR}，另有 {@code x-required-relation}
 * 标注资源级关系。</p>
 *
 * <p>本类<b>只负责认证</b>：要求有效 JWT，用户身份取自令牌 {@code sub}
 * （不能是请求体里的字段）。按权限码授权属各接口自己的事 —— 当前唯一已实现的
 * {@code POST /tickets} 只需要 {@code TICKET_REPORT}，随该接口的鉴权块一起补；
 * 这里若提前按码拦截，会与"权限码还没在 d-identity 登记"的现状冲突
 * （docs/16 §5.1），导致联调全线 403。</p>
 */
@Configuration
public class TicketSecurityConfig {

    /**
     * 业务时钟。取 Asia/Shanghai 而不是 UTC：工单编号的日期段按业务日切分，
     * 用 UTC 会把北京时间 00:00–08:00 的工单算到前一天（契约示例 T20261020001）。
     */
    @Bean
    Clock ticketClock() {
        return Clock.system(TicketNoPolicy.BUSINESS_ZONE);
    }

    @Bean
    JwtDecoder ticketJwtDecoder(
            @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
            Clock clock) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(3000);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
                .restOperations(new RestTemplate(factory))
                .build();
        // 留 60 秒时钟偏移容忍：容器与身份服务不共享时钟源
        JwtTimestampValidator timestamp = new JwtTimestampValidator(Duration.ofSeconds(60));
        timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestamp, new JwtClaimValidator<>("exp", Objects::nonNull)));
        return decoder;
    }

    @Bean
    SecurityFilterChain ticketSecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json,
            TicketPermissionClient permissions, BuildProperties build)
            throws Exception {
        http.csrf(csrf -> csrf.disable())
                .addFilterBefore(new TicketTraceFilter(build.getVersion()), BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new TicketPermissionFilter(permissions, json), BearerTokenAuthenticationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health/**", "/actuator/info", "/v3/api-docs/**",
                                "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/api/m3/v1/**").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.decoder(decoder))
                        .authenticationEntryPoint((request, response, exception) -> ApiError.write(
                                json, request, response, 401, "UNAUTHENTICATED", "未登录或身份认证失败")))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, exception) -> ApiError.write(
                                json, request, response, 401, "UNAUTHENTICATED", "未登录或身份认证失败"))
                        .accessDeniedHandler((request, response, exception) -> ApiError.write(
                                json, request, response, 403, "FORBIDDEN_MISSING_PERMISSION", "缺少操作权限")));
        return http.build();
    }
}
