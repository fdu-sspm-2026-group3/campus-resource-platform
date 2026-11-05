package com.fudan.csp.didentity.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.api.ApiError;
import com.fudan.csp.didentity.api.ResponseHeadersFilter;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * REQ-D-002 / REQ-D-005：端点访问策略。
 *
 * <ul>
 *   <li>{@code /auth/login} 与 {@code /.well-known/jwks.json} 必须公开——前者是获取令牌的唯一入口，
 *       后者是消费方验签的前提；两者都不能要求 Bearer。</li>
 *   <li>其余端点要求有效 JWT；配置修改还需要 {@code SYSTEM_CONFIG_WRITE}。</li>
 * </ul>
 */
@Configuration
public class IdentitySecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        // cost=10 与 R__seed_identity.sql 中的种子哈希一致
        return new BCryptPasswordEncoder(10);
    }

    @Bean
    SecurityFilterChain identitySecurity(HttpSecurity http, ObjectMapper json, BuildProperties build)
            throws Exception {
        var authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("permissions");
        authorities.setAuthorityPrefix("");
        var authentication = new JwtAuthenticationConverter();
        authentication.setJwtGrantedAuthoritiesConverter(authorities);

        http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ResponseHeadersFilter(build.getVersion()), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health/**", "/actuator/info", "/v3/api-docs/**",
                                "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/d/identity/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/d/identity/v1/.well-known/jwks.json").permitAll()
                        .requestMatchers(HttpMethod.PUT, "/api/d/identity/v1/configs/*")
                        .hasAuthority("SYSTEM_CONFIG_WRITE")
                        .requestMatchers("/api/d/identity/v1/**").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o -> o
                        .jwt(j -> j.jwtAuthenticationConverter(authentication))
                        .authenticationEntryPoint((r, s, e) -> ApiError.write(json, r, s, 401,
                                "UNAUTHENTICATED", "未登录或身份认证失败")))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((r, s, x) -> ApiError.write(json, r, s, 401,
                                "UNAUTHENTICATED", "未登录或身份认证失败"))
                        .accessDeniedHandler((r, s, x) -> ApiError.write(json, r, s, 403,
                                "FORBIDDEN_MISSING_PERMISSION", "缺少操作权限")));
        return http.build();
    }
}
