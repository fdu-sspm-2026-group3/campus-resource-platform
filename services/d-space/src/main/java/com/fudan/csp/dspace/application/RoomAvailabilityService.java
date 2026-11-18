package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import com.fudan.csp.dspace.infrastructure.RoomAvailabilityRepository;
import com.fudan.csp.dspace.infrastructure.SpaceQueryRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomAvailabilityService {
    private final RoomAvailabilityRepository repository;
    private final SpaceQueryRepository queries;
    private final ObjectMapper json;
    private final Clock clock;
    public RoomAvailabilityService(RoomAvailabilityRepository repository, SpaceQueryRepository queries,
            ObjectMapper json, Clock clock) {
        this.repository = repository; this.queries = queries; this.json = json; this.clock = clock;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Reply(long roomId, String name, String location, long departmentId, int capacity,
            boolean active, Integer floor, String visibility) {}
    public record Change(boolean active, String reason) {}

    @Transactional
    public Reply update(long actor, long roomId, String key, Change command, String traceId) {
        if (actor <= 0) throw new AvailabilityFailure.InvalidActor();
        try { UUID.fromString(traceId); }
        catch (IllegalArgumentException | NullPointerException e) { throw new AvailabilityFailure.Invalid(); }
        var canonical = json.createObjectNode().put("roomId", roomId)
                .put("active", command.active()).put("reason", command.reason());
        String hash = fingerprint(canonical.toString());
        repository.lockKey(actor, key);
        var receipt = repository.receipt(actor, key);
        if (receipt.isPresent()) {
            if (!receipt.get().hash().equals(hash)) throw new AvailabilityFailure.KeyConflict();
            try { return json.readValue(receipt.get().response(), Reply.class); }
            catch (JsonProcessingException e) { throw new IllegalStateException("Invalid stored availability reply", e); }
        }
        boolean previous = repository.lockRoom(roomId);
        var now = clock.instant();
        repository.setActive(roomId, command.active(), now);
        var room = queries.room(roomId).orElseThrow(() -> new com.fudan.csp.dspace.domain.SpaceData.Missing("房间"));
        var reply = new Reply(room.id(), room.name(), room.location(), room.departmentId(), room.capacity(),
                room.active(), room.floor(), room.visibility());
        UUID eventId = UUID.randomUUID();
        var event = json.createObjectNode().put("eventId", eventId.toString()).put("service", "d-space")
                .put("actorId", actor).put("actorType", "USER").put("action", "ROOM_AVAILABILITY_CHANGED")
                .put("resourceType", "ROOM").put("resourceId", Long.toString(roomId))
                .put("occurredAt", now.toString()).put("requestId", traceId);
        event.putObject("before").put("active", previous);
        event.putObject("after").put("active", command.active()).put("reason", command.reason());
        try {
            // The room change, reply and audit intent commit together, without an HTTP call under locks.
            repository.save(actor, key, roomId, hash, json.writeValueAsString(reply), eventId, event.toString(), now);
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize availability reply", e); }
        return reply;
    }

    private static String fingerprint(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
}
