package com.fudan.csp.m3ticket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * 上报接口的真实 HTTP 夹具：本地 JWKS 端点 + 自签 JWT。
 *
 * <p>不依赖真实的 d-identity：验签公钥由本夹具现场生成并通过 HttpServer 暴露，
 * 这样测试只校验"本服务是否按契约验签并取 sub 作为上报人"，
 * 不把身份服务的可用性变成 m3 测试的前置条件。</p>
 */
class TicketFixture implements AutoCloseable {

    static final ObjectMapper JSON = new ObjectMapper();

    /** 固定时钟 2026-11-06T10:00+08:00（R-21：时间相关逻辑必须可注入）。 */
    static final Instant NOW = Instant.parse("2026-11-06T02:00:00Z");

    /** 固定时钟下的业务日期，用于断言工单编号中的日期段。 */
    static final String REPORT_DAY = "20261106";

    final KeyPair key;
    final HttpServer server;

    TicketFixture() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            key = generator.generateKeyPair();
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                RSAPublicKey pub = (RSAPublicKey) key.getPublic();
                String body = JSON.writeValueAsString(Map.of("keys", List.of(Map.of(
                        "kty", "RSA", "kid", "ticket-test", "alg", "RS256", "use", "sig",
                        "n", unsigned(pub.getModulus()), "e", unsigned(pub.getPublicExponent())))));
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.createContext("/authorize", exchange -> {
                // Existing business tests grant all operation capabilities via external HTTP.
                // Manager visibility still mirrors the intended caller fixture claim.
                var body = JSON.readTree(exchange.getRequestBody());
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                var claims = JSON.readTree(Base64.getUrlDecoder().decode(auth.substring(7).split("\\.")[1]));
                boolean manager = "TICKET_MANAGE".equals(body.path("permission").asText());
                boolean granted = !manager;
                for (var permission : claims.path("permissions")) {
                    if ("TICKET_MANAGE".equals(permission.asText())) granted = true;
                }
                byte[] bytes = JSON.writeValueAsBytes(Map.of("allowed", granted, "reason", "FIXTURE",
                        "matchedRoles", List.of()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.start();
        } catch (Exception e) {
            throw new IllegalStateException("无法启动 JWKS 夹具", e);
        }
    }

    void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://localhost:" + server.getAddress().getPort() + "/jwks");
        registry.add("m3.identity.base-url", () -> "http://localhost:" + server.getAddress().getPort());
    }

    String token(String subject) throws Exception {
        return token(subject, 300);
    }

    /** 带自定义权限码的令牌，用于管理端视角（{@code TICKET_MANAGE}）。 */
    String token(String subject, List<String> permissions) throws Exception {
        return token(subject, 300, permissions);
    }

    /**
     * 签发 RS256 JWT。
     *
     * @param lifetimeSeconds 相对固定时钟的有效期秒数；负值用于构造过期令牌
     */
    String token(String subject, int lifetimeSeconds) throws Exception {
        return token(subject, lifetimeSeconds, List.of("TICKET_REPORT"));
    }

    /**
     * @param permissions {@code permissions} 声明；服务端只按它判管理员，
     *                    因此管理端用例必须在令牌里真的带上 {@code TICKET_MANAGE}
     */
    String token(String subject, int lifetimeSeconds, List<String> permissions) throws Exception {
        long now = NOW.getEpochSecond();
        String header = b64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "ticket-test")));
        String payload = b64(JSON.writeValueAsBytes(Map.of(
                "sub", subject,
                "departmentId", 12,
                "permissions", permissions,
                "iat", now - 1,
                "exp", now + lifetimeSeconds)));
        String signingInput = header + "." + payload;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key.getPrivate());
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + b64(signature.sign());
    }

    static void clear(JdbcTemplate jdbc) {
        // 顺序按外键依赖：outbox 引用 tickets，必须先删；评分与日志同理
        for (String table : List.of("m3_outbox", "ticket_ratings", "ticket_transitions", "tickets")) {
            Boolean exists = jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table);
            if (Boolean.TRUE.equals(exists)) {
                jdbc.update("DELETE FROM " + table);
            }
        }
    }

    private static String b64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return b64(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /**
     * 覆盖应用里的系统时钟，使工单编号日期与序号可断言。
     *
     * <p>方法名<b>不能</b>叫 {@code ticketClock}：Boot 2.1 起默认禁止 bean 覆盖，
     * 与 {@code TicketSecurityConfig#ticketClock} 同名会抛
     * {@code BeanDefinitionOverrideException} 而不是"测试覆盖生效"。
     * 因此换一个名字，靠 {@code @Primary} 让按类型注入选中夹具这一份。
     * 这也是 docs/16 §2 记录的"Clock Bean 撞名"。</p>
     */
    @TestConfiguration
    static class FixedTime {
        @Bean
        @Primary
        Clock fixedBusinessClock() {
            return Clock.fixed(NOW, ZoneId.of("Asia/Shanghai"));
        }
    }
}
