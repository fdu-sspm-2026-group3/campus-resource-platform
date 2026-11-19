package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import com.fudan.csp.dspace.domain.RoomCreation;
import com.fudan.csp.dspace.infrastructure.RoomCreationRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomCreationService {
    private final RoomCreationRepository repository;
    private final ObjectMapper json;
    private final Clock clock;
    public RoomCreationService(RoomCreationRepository repository, ObjectMapper json, Clock clock) {
        this.repository = repository; this.json = json; this.clock = clock;
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Reply(long roomId, String name, String location, long departmentId, int capacity,
            boolean active, Integer floor, String visibility) {}

    @Transactional
    public Reply create(long actor, String key, JsonNode body, String traceId) {
        if (actor <= 0) throw new AvailabilityFailure.InvalidActor();
        try { UUID.fromString(traceId); }
        catch (IllegalArgumentException | NullPointerException e) { throw new AvailabilityFailure.Invalid(); }
        var command = RoomCreation.parse(body);
        try {
            // Include allowed extension fields too; JSON property order is not a different intent.
            String hash = fingerprint(json.writeValueAsString(canonical(body)));
            repository.lockKey(actor, key);
            var receipt = repository.receipt(actor, key);
            if (receipt.isPresent()) {
                if (!receipt.get().hash().equals(hash)) throw new AvailabilityFailure.KeyConflict();
                return json.readValue(receipt.get().response(), Reply.class);
            }
            var now = clock.instant();
            long id = repository.create(command, now);
            var reply = new Reply(id, command.name(), command.location(), command.departmentId(),
                    command.capacity(), true, command.floor(), command.visibility());
            UUID eventId = UUID.randomUUID();
            var event = json.createObjectNode().put("eventId", eventId.toString()).put("service", "d-space")
                    .put("actorId", actor).put("actorType", "USER").put("action", "ROOM_CREATED")
                    .put("resourceType", "ROOM").put("resourceId", Long.toString(id))
                    .put("occurredAt", now.toString()).put("requestId", traceId);
            event.set("after", json.valueToTree(reply));
            repository.save(actor, key, id, hash, json.writeValueAsString(reply), eventId, event.toString(), now);
            return reply;
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize creation receipt", e); }
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = json.createObjectNode();
            var names = new java.util.TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> result.set(name, canonical(value.get(name))));
            return result;
        }
        if (value.isArray()) {
            var result = json.createArrayNode();
            value.forEach(item -> result.add(canonical(item)));
            return result;
        }
        return value;
    }

    private static String fingerprint(String command) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(command.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
}
