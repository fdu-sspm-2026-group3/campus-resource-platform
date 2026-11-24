package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;

/** Validated event and canonical content fingerprint, never containing the request's bearer token. */
public record AuditInput(String eventId, String service, Long actorId, String actorType, String action,
        String resourceType, String resourceId, OffsetDateTime occurredAt, UUID requestId,
        String payload, String hash) {
    private static final Set<String> FIELDS=Set.of("eventId","service","actorId","actorType","action",
            "resourceType","resourceId","before","after","occurredAt","requestId");
    private static final ObjectMapper CANONICAL=new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public static AuditInput parse(JsonNode body) {
        if(body==null || !body.isObject()) throw invalid();
        var names=body.fieldNames();
        while(names.hasNext()) if(!FIELDS.contains(names.next())) throw invalid();
        String type=text(body,"actorType");
        JsonNode actor=body.path("actorId");
        Long actorId=null;
        if(!actor.isNull() && !actor.isMissingNode()) {
            if(!actor.isIntegralNumber() || !actor.canConvertToLong() || actor.longValue()<1) throw invalid();
            actorId=actor.longValue();
        }
        if(!Set.of("USER","SYSTEM").contains(type) || ("USER".equals(type) && actorId==null)) throw invalid();
        for(String key:new String[]{"before","after"}) {
            if(body.has(key) && !body.path(key).isObject()) throw invalid();
        }
        try {
            String payload=CANONICAL.writeValueAsString(CANONICAL.convertValue(body,Object.class));
            return new AuditInput(text(body,"eventId"),text(body,"service"),actorId,type,text(body,"action"),
                    text(body,"resourceType"),text(body,"resourceId"),OffsetDateTime.parse(text(body,"occurredAt")),
                    UUID.fromString(text(body,"requestId")),payload,IdentityUserRepository.fingerprint(payload));
        } catch(IdentityException e) {
            throw e;
        } catch(Exception e) {
            throw invalid();
        }
    }

    private static String text(JsonNode node,String field) {
        JsonNode value=node.path(field);
        if(!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }

    private static IdentityException invalid() {
        return IdentityException.invalidArgument("审计事件字段或时间格式无效");
    }
}
