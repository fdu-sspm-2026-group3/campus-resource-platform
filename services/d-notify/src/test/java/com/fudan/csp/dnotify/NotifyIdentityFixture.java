package com.fudan.csp.dnotify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Real HTTP identity/JWKS fixture; its account state changes independently of signed claims. */
class NotifyIdentityFixture {
    private static final ObjectMapper JSON = new ObjectMapper();
    final AtomicBoolean admin = new AtomicBoolean(true);
    final java.util.Set<Long> adminUsers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    final AtomicBoolean serviceEnabled = new AtomicBoolean(true);
    final AtomicInteger identityStatus = new AtomicInteger(200);
    final AtomicBoolean malformedIdentity = new AtomicBoolean(false);
    final AtomicInteger jwksRequests = new AtomicInteger();
    final KeyPair key;
    final HttpServer server;

    NotifyIdentityFixture() {
        try {
            adminUsers.add(90L);
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            key = generator.generateKeyPair();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/jwks", exchange -> {
                jwksRequests.incrementAndGet();
                var pub = (RSAPublicKey) key.getPublic();
                byte[] body = JSON.writeValueAsBytes(Map.of("keys", List.of(Map.of(
                        "kty", "RSA", "kid", "notify-test", "alg", "RS256", "use", "sig",
                        "n", unsigned(pub.getModulus()), "e", unsigned(pub.getPublicExponent())))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.createContext("/me", exchange -> {
                var claims = claims(exchange.getRequestHeaders().getFirst("Authorization"));
                int status = identityStatus.get();
                long id = Long.parseLong(claims.path("sub").asText());
                byte[] body = JSON.writeValueAsBytes(Map.of("id", malformedIdentity.get() ? -1 : id,
                        "permissions", adminUsers.contains(id) && admin.get() ? List.of("NOTIFY_ADMIN") : List.of()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.createContext("/authorize", exchange -> {
                var claims = claims(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = JSON.readTree(exchange.getRequestBody());
                boolean allowed = serviceEnabled.get()
                        && "AUDIT_SUBMIT".equals(request.path("permission").asText())
                        && claims.path("service").asText().equals(
                                exchange.getRequestHeaders().getFirst("X-Caller-Service"));
                byte[] body = JSON.writeValueAsBytes(Map.of("allowed", malformedIdentity.get() ? "invalid" : allowed, "reason", "FIXTURE",
                        "matchedRoles", List.of()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(identityStatus.get(), body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.start();
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        registry.add("notify.identity.base-url", () -> base);
    }

    String token(long user, String service) { return token(Long.toString(user), service, "csp-d-identity", 4102444800L); }
    String token(String subject, String service, String issuer, Long expiry) {
        try {
            var claims = new java.util.HashMap<String, Object>();
            claims.put("sub", subject); claims.put("iss", issuer);
            claims.put("permissions", List.of("NOTIFY_ADMIN", "AUDIT_SUBMIT"));
            if (expiry != null) claims.put("exp", expiry);
            if (service != null) claims.put("service", service);
            String input = b64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "notify-test")))
                    + "." + b64(JSON.writeValueAsBytes(claims));
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key.getPrivate());
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + b64(signature.sign());
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static com.fasterxml.jackson.databind.JsonNode claims(String auth) throws java.io.IOException {
        return JSON.readTree(Base64.getUrlDecoder().decode(auth.substring(7).split("\\.")[1]));
    }
    private static String b64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static String unsigned(BigInteger number) {
        byte[] bytes = number.toByteArray();
        return b64(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }
}
