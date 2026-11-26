package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Real socket boundary checks the frozen identity shape; not a substitute for cloud D-identity. */
class ReservationAuditFixture extends ReminderFixture {
    record Delivery(JsonNode body,String key,String caller,String trace,String bearer) {}
    final List<Delivery> deliveries=new CopyOnWriteArrayList<>();
    final Map<String,JsonNode> accepted=new ConcurrentHashMap<>();
    volatile boolean currentServiceAllowed=true,loseReply=false;
    final String serviceToken;
    ReservationAuditFixture() {
        try {
            var encoder=java.util.Base64
                    .getUrlEncoder().withoutPadding();
            String input=encoder.encodeToString(JSON.writeValueAsBytes(Map.of("alg","RS256","kid","block-test")))+"."
                    +encoder.encodeToString(JSON.writeValueAsBytes(Map.of("sub","700","service","m1-seat",
                    "permissions",List.of("AUDIT_SUBMIT"),"exp",NOW.plusSeconds(100000).getEpochSecond())));
            Signature signer=Signature.getInstance("SHA256withRSA"); signer.initSign(key.getPrivate());
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            serviceToken=input+"."+encoder.encodeToString(signer.sign());
        } catch(Exception e) {throw new IllegalStateException(e);}
        server.createContext("/api/d/identity/v1/audit-events",exchange->{
            var headers=exchange.getRequestHeaders();
            JsonNode body=JSON.readTree(exchange.getRequestBody());
            var request=new Delivery(body,headers.getFirst("Idempotency-Key"),headers.getFirst("X-Caller-Service"),
                    headers.getFirst("X-Request-Id"),headers.getFirst("Authorization"));
            deliveries.add(request);
            int status=auditStatus;
            try {
                SignedJWT jwt=SignedJWT.parse(request.bearer().substring(7));
                if(!jwt.verify(new RSASSAVerifier((RSAPublicKey)key.getPublic()))
                        || !"m1-seat".equals(jwt.getJWTClaimsSet().getStringClaim("service"))
                        || !"700".equals(jwt.getJWTClaimsSet().getSubject())
                        || !currentServiceAllowed || !"m1-seat".equals(request.caller())) status=403;
                Set<String> names=fieldNames(body);
                if(!Set.of("eventId","service","actorId","actorType","action","resourceType","resourceId",
                        "before","after","occurredAt","requestId").containsAll(names)
                        || !names.containsAll(Set.of("eventId","service","actorId","actorType","action",
                        "resourceType","resourceId","occurredAt","requestId"))
                        || !body.path("eventId").asText().equals(request.key())
                        || !body.path("service").asText().equals(request.caller())
                        || !body.path("requestId").asText().equals(request.trace())
                        || !body.has("actorId")
                        || (body.path("actorType").asText().equals("SYSTEM") && !body.path("actorId").isNull())
                        || (body.path("actorType").asText().equals("USER") && body.path("actorId").asLong()<1)) status=400;
                UUID.fromString(body.path("requestId").asText());
                java.time.Instant.parse(body.path("occurredAt").asText());
            } catch(Exception e) {status=400;}
            if(status==202) {
                JsonNode previous=accepted.putIfAbsent(request.key(),body);
                if(previous!=null && !previous.equals(body)) status=409;
                if(loseReply) {exchange.close(); return;}
            }
            byte[] response="{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,response.length);
            try(var out=exchange.getResponseBody()) {out.write(response);}
        });
    }
    static Set<String> fieldNames(JsonNode node) {
        Set<String> names=new HashSet<>(); node.fieldNames().forEachRemaining(names::add); return names;
    }
    @Override void properties(DynamicPropertyRegistry registry) {
        super.properties(registry); registry.add("m1.audit.token",()->serviceToken);
    }
    void resetAudit() {
        resetReminder(); deliveries.clear(); accepted.clear(); currentServiceAllowed=true; loseReply=false;
    }
}
