package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.*;
import com.fudan.csp.m1seat.infrastructure.*;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** M1 owns resource arbitration; a network retry cannot reverse a committed conflict. */
@Service
public class RoomClaimService {
    public record Result(int status, JsonNode body) {}
    private final RoomBlockRepository blocks;
    private final RoomBlockCallerPolicy callers;
    private final ReservationCreationRepository locks;
    private final DspaceSearchClient space;
    private final SeatSearchRepository states;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final AvailabilityCalculator availability = new AvailabilityCalculator();

    public RoomClaimService(RoomBlockRepository blocks, RoomBlockCallerPolicy callers,
            ReservationCreationRepository locks, DspaceSearchClient space, SeatSearchRepository states,
            JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.blocks = blocks; this.callers = callers; this.locks = locks; this.space = space;
        this.states = states; this.jdbc = jdbc; this.json = json; this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 40)
    public Result claim(Block q, String key, String caller, Jwt jwt, String trace) {
        if (q.source() != Source.M2_APPROVAL || q.timeFrom() == null) {
            throw new IllegalArgumentException("申请占用须为M2来源及有限时段");
        }
        String operator = callers.authorize(q.source(), caller, jwt);
        RoomBlockService.validateKey(q.source(), q.sourceRef(), "block", key);
        blocks.lockSource(q.source(), q.sourceRef());
        String hash = blocks.hash(q);
        var rejected = jdbc.query("SELECT request_hash,response::text FROM room_claim_conflict_receipt"
                + " WHERE idempotency_key=?", (rs, index) -> {
                    if (!hash.equals(rs.getString(1))) throw reused();
                    try { return json.readTree(rs.getString(2)); }
                    catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                        throw new IllegalStateException("Invalid stored claim result");
                    }
                }, key);
        if (!rejected.isEmpty()) return new Result(409, rejected.get(0));
        var replay = blocks.replay("block", key, hash);
        if (replay.isPresent()) return new Result(200, replay.get());
        if (blocks.find(q.source(), q.sourceRef()).isPresent()) {
            throw new SearchFailure(409, "ROOM_BLOCK_SOURCE_CONFLICT", "该申请来源已有阻断生命周期");
        }
        var room = space.room(q.roomId(), jwt, trace);
        var seats = space.seats(q.roomId(), jwt, trace).stream().filter(DspaceSearchClient.Seat::active).toList();
        var criteria = new SeatSearchCriteria(q.roomId(), q.timeFrom(), q.timeTo(), null, null, null);
        var windows = space.windows(criteria, jwt, trace);
        // Every reservation and block writer uses this lock; READ_COMMITTED sees the preceding winner.
        locks.lockRoom(q.roomId());
        var state = states.state(criteria);
        var decision = availability.evaluateRoom(new RoomAvailabilityContext(
                new RoomSnapshot(room.id(), room.active()), seats.size(), q.timeFrom(), q.timeTo(),
                windows, state.blocks(), state.reservations()));
        var now = clock.instant();
        if (!decision.bookable()) {
            JsonNode body = json.valueToTree(Map.of("code", "ROOM_TIME_CONFLICT",
                    "message", "教室在申请时段不可占用", "traceId", trace,
                    "details", Map.of("roomId", q.roomId(), "sourceRef", q.sourceRef())));
            jdbc.update("INSERT INTO room_claim_conflict_receipt(idempotency_key,request_hash,response,created_at)"
                    + " VALUES (?,?,CAST(? AS jsonb),?)", key, hash, body.toString(), Timestamp.from(now));
            return new Result(409, body);
        }
        long id = blocks.insert(q, key, now);
        for (var seat : seats) blocks.log(seat.id(), q.roomId(), null, "BLOCKED_BY_APPROVAL", q.source(),
                q.sourceRef(), q.reason(), operator + ":" + q.requestedBy(), now);
        var body = blocks.complete("block", key, hash, Map.of("blockId", id, "roomId", q.roomId(),
                "affectedSeatCount", seats.size(), "status", "ACTIVE", "source", q.source().name(),
                "sourceRef", q.sourceRef(), "alreadyApplied", false, "stateLogCount", seats.size()), now, trace);
        return new Result(200, body);
    }

    private static SearchFailure reused() {
        return new SearchFailure(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", "同一请求键不能用于不同内容");
    }
}
