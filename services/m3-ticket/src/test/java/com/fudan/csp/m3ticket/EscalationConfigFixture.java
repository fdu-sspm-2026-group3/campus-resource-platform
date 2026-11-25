package com.fudan.csp.m3ticket;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** External HTTP transport fixture; it never substitutes M3 configuration or escalation logic. */
class EscalationConfigFixture implements AutoCloseable {
    final TicketFixture identity = new TicketFixture();
    final List<Request> requests = new CopyOnWriteArrayList<>();
    final MutableClock clock = new MutableClock();
    volatile int configStatus = 200;
    volatile int authStatus = 200;
    volatile boolean granted = true;
    volatile JsonNode dispatch;
    volatile JsonNode repair;
    volatile String etag;
    volatile CountDownLatch entered;
    volatile CountDownLatch release;
    final String serviceToken;

    EscalationConfigFixture() {
        try {
            serviceToken = token("m3-ticket");
            identity.server.removeContext("/authorize");
            identity.server.createContext("/authorize", exchange -> {
                requests.add(request(exchange));
                reply(exchange, authStatus, Map.of("allowed", granted, "reason", "CURRENT",
                        "matchedRoles", List.of()));
            });
            identity.server.createContext("/configs/", exchange -> {
                requests.add(request(exchange));
                var wait = release;
                if (wait != null) {
                    entered.countDown();
                    try { wait.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
                boolean first = exchange.getRequestURI().getPath().endsWith(key("dispatch"));
                JsonNode body = first ? dispatch : repair;
                exchange.getResponseHeaders().set("ETag", etag == null
                        ? "\"" + body.path("version").asText() + "\"" : etag);
                reply(exchange, configStatus, body);
            });
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    String token(String service) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject("91")
                .issueTime(Date.from(TicketFixture.NOW.minusSeconds(10)))
                .expirationTime(Date.from(TicketFixture.NOW.plusSeconds(86400)))
                .claim("permissions", List.of("AUDIT_SUBMIT"));
        if (service != null) claims.claim("service", service);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("ticket-test").build(),
                claims.build());
        jwt.sign(new RSASSASigner(identity.key.getPrivate()));
        return jwt.serialize();
    }

    void values(int first, int second, long version) {
        dispatch = entry(key("dispatch"), first, version);
        repair = entry(key("repair"), second, version);
    }
    static String key(String stage) { return String.join(".", "m3", stage, "timeout-minutes"); }
    static JsonNode entry(String key, int value, long version) {
        var n = TicketFixture.JSON.createObjectNode();
        n.put("key", key); n.put("value", value); n.put("version", version);
        n.put("updatedAt", "2026-11-06T02:00:00Z"); n.putNull("updatedBy");
        return n;
    }
    private Request request(HttpExchange exchange) throws java.io.IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        var headers = exchange.getRequestHeaders();
        return new Request(exchange.getRequestURI().getPath(), exchange.getRequestMethod(),
                headers.getFirst("Authorization"), headers.getFirst("X-Caller-Service"),
                headers.getFirst("X-Request-Id"), body);
    }
    private static void reply(HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
    record Request(String path, String method, String authorization, String caller, String trace, String body) {}
    @Override public void close() { identity.close(); }
    static class MutableClock extends Clock {
        volatile Instant instant = TicketFixture.NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
    @TestConfiguration static class Time {
        @Bean @Primary Clock onlineEscalationClock() { return EscalationOnlineConfigTest.D.clock; }
    }
}
