package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"dspace.audit.scheduling-enabled=false", "dspace.audit.token="})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class ManagementHttpFixture {
    static final ObjectMapper JSON = new ObjectMapper();
    static final RSAKey KEY = key();
    static final HttpServer IDENTITY = identity();
    static volatile boolean allowed = true;
    static volatile int authorizationStatus = 200;
    static final List<JsonNode> AUTH_CALLS = Collections.synchronizedList(new ArrayList<>());
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    String token, key;

    @DynamicPropertySource static void identityProperties(DynamicPropertyRegistry registry) {
        String base = "http://localhost:" + IDENTITY.getAddress().getPort();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        registry.add("dspace.d-identity.base-url", () -> base);
    }
    @BeforeEach void resetIntent() throws Exception {
        allowed = true; authorizationStatus = 200; AUTH_CALLS.clear();
        key = UUID.randomUUID().toString(); token = token(17, List.of("SPACE_ADMIN"));
    }
    HttpResponse<String> call(String method, String path, String body, String intent) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("X-Request-Id", UUID.randomUUID().toString());
        if (intent != null) builder.header("Idempotency-Key", intent);
        if (body != null) builder.header("Content-Type", "application/json");
        return HttpClient.newHttpClient().send(builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
    JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        if (status == 204) { assertThat(response.body()).isEmpty(); return JSON.nullNode(); }
        return JSON.readTree(response.body());
    }
    String roomBody() {
        return "{\"name\":\"管理测试\",\"location\":\"测试楼\",\"departmentId\":12,\"capacity\":60,\"floor\":2}";
    }
    long room() throws Exception {
        return expect(call("POST", "/api/d/space/v1/rooms", roomBody(), UUID.randomUUID().toString()), 201)
                .path("roomId").asLong();
    }
    long seat(long room, String number) {
        return jdbc.queryForObject("INSERT INTO seat(room_id,seat_no,power_socket_type,created_at,updated_at)"
                + " VALUES (?,?,'NONE',now(),now()) RETURNING id", Long.class, room, number);
    }
    String token(long actor, List<String> permissions) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject(Long.toString(actor)).claim("permissions", permissions)
                        .expirationTime(Date.from(Instant.now().plusSeconds(600))).build());
        jwt.sign(new RSASSASigner(KEY)); return jwt.serialize();
    }
    static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID("space-management-test").generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    static HttpServer identity() {
        try {
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.createContext("/authorize", exchange -> {
                AUTH_CALLS.add(JSON.readTree(exchange.getRequestBody()));
                String response = "{\"allowed\":" + allowed + ",\"reason\":\"TEST\",\"matchedRoles\":[]}";
                byte[] body = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(authorizationStatus, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.start(); return server;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
