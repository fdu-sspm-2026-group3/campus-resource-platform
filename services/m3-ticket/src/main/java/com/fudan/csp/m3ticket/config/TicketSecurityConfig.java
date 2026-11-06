package com.fudan.csp.m3ticket.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.api.ApiError;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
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
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

/**
 * 认证与时钟（与 m1-seat / d-space 同一方案：JWKS 本地验签，不逐次调身份服务）。
 *
 * <p>契约给本模块的写接口标注 {@code x-required-permission: authenticated}：
 * 只要求"是登录用户"，暂无模块内权限码。因此这里不对具体 authority 做限制，
 * 但<b>必须</b>要求有效 JWT —— 上报人身份来自令牌，不能是请求体里的字段。</p>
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
    SecurityFilterChain ticketSecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json)
            throws Exception {
        http.csrf(csrf -> csrf.disable())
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
