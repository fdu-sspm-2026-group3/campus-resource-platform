package com.fudan.csp.m1seat.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.api.ApiError;
import com.fudan.csp.m1seat.api.ResponseHeadersFilter;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

@Configuration
public class SearchSecurityConfig {
    @Bean @org.springframework.core.annotation.Order(1)
    SecurityFilterChain deviceSecurity(HttpSecurity http,BuildProperties build) throws Exception {
        // 设备凭据不能进入学生JWT解码器，也不能转发到身份服务。
        http.securityMatcher(new org.springframework.security.web.util.matcher.AntPathRequestMatcher(
                "/api/m1/v1/rooms/*/checkin-code","GET"))
                .csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ResponseHeadersFilter(build.getVersion()),BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(a->a.anyRequest().permitAll());
        return http.build();
    }
    @Bean Clock searchClock() { return Clock.systemUTC(); }
    @Bean JwtDecoder searchDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String uri,Clock clock) {
        var factory=new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        var rest=new RestTemplate(factory);
        rest.getInterceptors().add((request,body,execution)->{
            for(int attempt=0;;attempt++) {
                try { return execution.execute(request,body); }
                catch(java.io.IOException e) { if(attempt>=2) throw e; }
            }
        });
        var cache=new JwksCache(clock);
        try { String body=rest.getForObject(uri,String.class); if(body!=null) cache.put(uri,body); }
        catch(org.springframework.web.client.RestClientException e) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("JWKS预热失败，认证时重试");
        }
        var decoder=NimbusJwtDecoder.withJwkSetUri(uri).restOperations(rest).cache(cache).build();
        var timestamp=new JwtTimestampValidator(Duration.ofSeconds(60)); timestamp.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamp,new JwtClaimValidator<>("exp",Objects::nonNull)));
        return decoder;
    }
    @Bean SecurityFilterChain searchSecurity(HttpSecurity http,JwtDecoder decoder,ObjectMapper json,BuildProperties build)
            throws Exception {
        http.csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ResponseHeadersFilter(build.getVersion()),BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(a->a.requestMatchers("/actuator/health/**","/actuator/info","/v3/api-docs/**",
                        "/swagger-ui/**","/swagger-ui.html").permitAll()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/rooms/*/available-seats").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/rooms").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/seat-states/*/history").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/violations","/api/m1/v1/violations/restriction").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/violations/restrictions/*:release").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/statistics/rooms").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/operations/reservations").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/availability-check").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/room-blocks").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v2/room-blocks/maintenance-impact").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/reservations","/api/m1/v1/reservations/*").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/m1/v1/reservations:immediate").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/reservations","/api/m1/v1/reservations:immediate").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/reservations:reuse").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/reservations/*:cancel").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/checkins").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/room-blocks:block").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v2/room-blocks:block").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/room-blocks:claim").authenticated()
                        .requestMatchers(HttpMethod.POST,"/api/m1/v1/room-blocks:release").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o->o.jwt(j->j.decoder(decoder)).authenticationEntryPoint((r,s,e)->
                        ApiError.write(json,r,s,401,"UNAUTHENTICATED","未登录或身份认证失败")))
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->ApiError.write(json,r,s,401,
                        "UNAUTHENTICATED","未登录或身份认证失败")).accessDeniedHandler((r,s,x)->
                        ApiError.write(json,r,s,403,"FORBIDDEN_MISSING_PERMISSION","缺少操作权限")));
        return http.build();
    }
}
