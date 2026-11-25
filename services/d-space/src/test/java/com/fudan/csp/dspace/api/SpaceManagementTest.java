package com.fudan.csp.dspace.api;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SpaceManagementTest extends ManagementHttpFixture {
    static final String V1 = "/api/d/space/v1", V2 = "/api/d/space/v2";
    @Test void req_d_007_updateReplaysOriginalAndRejectsDifferentResource() throws Exception {
        long room = room(), other = room();
        String body = roomBody().replace("管理测试", "修改后");
        var first = expect(call("PUT", V1 + "/rooms/" + room, body, key), 200);
        assertThat(first.path("name").asText()).isEqualTo("修改后");
        assertThat(expect(call("PUT", V1 + "/rooms/" + room, body, key), 200)).isEqualTo(first);
        assertThat(expect(call("PUT", V1 + "/rooms/" + other, body, key), 409).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_receipt WHERE operation='ROOM_UPDATE'"
                + " AND idempotency_key=?", Integer.class, key)).isEqualTo(1);
    }
    @Test void req_d_007_deleteRequiresNoActiveSeatsAndSoftDeletesWithReplay() throws Exception {
        long room = room(), seat = seat(room, UUID.randomUUID().toString());
        assertThat(expect(call("DELETE", V1 + "/rooms/" + room, null, key), 409).path("code").asText())
                .isEqualTo("ROOM_HAS_ACTIVE_SEATS");
        expect(call("PUT", V1 + "/seats/" + seat,
                "{\"seatNo\":\"" + UUID.randomUUID() + "\",\"powerSocketType\":\"RAIL\",\"active\":false}", key), 200);
        expect(call("DELETE", V1 + "/rooms/" + room, null, key), 204);
        expect(call("DELETE", V1 + "/rooms/" + room, null, key), 204);
        expect(call("GET", V1 + "/rooms/" + room, null, null), 404);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM room WHERE id=?", Boolean.class, room)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE id=?", Integer.class, seat)).isEqualTo(1);
    }
    @Test void req_d_008_batchIsAtomicAndLegacyCrossRoomNumbersRemainAllowed() throws Exception {
        long room = room(), other = room();
        String number = UUID.randomUUID().toString();
        String body = "{\"seats\":[{\"seatNo\":\"" + number + "\",\"powerSocketType\":\"FIXED\"}]}";
        var first = expect(call("POST", V1 + "/rooms/" + room + "/seats:batch", body, key), 201);
        assertThat(first.get(0).path("active").asBoolean()).isTrue();
        assertThat(expect(call("POST", V1 + "/rooms/" + room + "/seats:batch", body, key), 201)).isEqualTo(first);
        expect(call("POST", V1 + "/rooms/" + other + "/seats:batch", body, UUID.randomUUID().toString()), 201);
        String duplicate = "{\"seats\":[{\"seatNo\":\"new-" + number + "\",\"powerSocketType\":\"NONE\"},"
                + "{\"seatNo\":\"" + number + "\",\"powerSocketType\":\"NONE\"}]}";
        assertThat(expect(call("POST", V1 + "/rooms/" + room + "/seats:batch", duplicate,
                UUID.randomUUID().toString()), 409).path("code").asText()).isEqualTo("SEAT_NO_DUPLICATED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE room_id=?", Integer.class, room)).isEqualTo(1);
    }
    @Test void req_d_010_rulesReplacePreserveClearAndRejectOverlapWithoutPartialUpdate() throws Exception {
        long room = room();
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(roomBody());
        body.set("weeklyOpenWindows", JSON.readTree("[{\"dayOfWeek\":1,\"windows\":[{\"from\":\"22:00\",\"to\":\"24:00\"}]}]"));
        body.set("openWindowExceptions", JSON.readTree("[{\"date\":\"2026-11-23\",\"windows\":[],\"reason\":\"考试\"}]"));
        expect(call("PUT", V1 + "/rooms/" + room, body.toString(), key), 200);
        var rules = expect(call("GET", V1 + "/rooms/" + room + "/opening-rules", null, null), 200);
        assertThat(rules.path("weeklyOpenWindows").get(0).path("windows").get(0).path("to").asText()).isEqualTo("24:00");
        expect(call("PUT", V1 + "/rooms/" + room, roomBody(), UUID.randomUUID().toString()), 200);
        assertThat(expect(call("GET", V1 + "/rooms/" + room + "/opening-rules", null, null), 200)).isEqualTo(rules);
        body.set("weeklyOpenWindows", JSON.readTree("[{\"dayOfWeek\":1,\"windows\":[{\"from\":\"08:00\",\"to\":\"12:00\"},"
                + "{\"from\":\"11:00\",\"to\":\"14:00\"}]}]"));
        expect(call("PUT", V1 + "/rooms/" + room, body.toString(), UUID.randomUUID().toString()), 400);
        assertThat(expect(call("GET", V1 + "/rooms/" + room + "/opening-rules", null, null), 200)).isEqualTo(rules);
        body.putArray("weeklyOpenWindows"); body.putArray("openWindowExceptions");
        expect(call("PUT", V1 + "/rooms/" + room, body.toString(), UUID.randomUUID().toString()), 200);
        assertThat(expect(call("GET", V1 + "/rooms/" + room + "/opening-rules", null, null), 200)
                .path("weeklyOpenWindows").size()).isZero();
    }
    @Test void req_d_007_currentPermissionRevokedBlocksEvenSuccessfulReplay() throws Exception {
        long room = room();
        expect(call("PUT", V1 + "/rooms/" + room, roomBody(), key), 200);
        allowed = false;
        expect(call("PUT", V1 + "/rooms/" + room, roomBody(), key), 403);
        assertThat(AUTH_CALLS).allSatisfy(body -> {
            assertThat(body.path("subjectId").asLong()).isEqualTo(17);
            assertThat(body.path("permission").asText()).isEqualTo("SPACE_MANAGE");
        });
        authorizationStatus = 503;
        expect(call("PUT", V1 + "/rooms/" + room, roomBody(), key), 503);
    }
    @Test void req_d_008_concurrentSameKeyCommitsOneBatchAndOneAudit() throws Exception {
        long room = room();
        String body = "{\"seats\":[{\"seatNo\":\"" + UUID.randomUUID() + "\",\"powerSocketType\":\"NONE\"}]}";
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { start.await(); return call("POST", V1 + "/rooms/" + room + "/seats:batch", body, key); });
            var b = pool.submit(() -> { start.await(); return call("POST", V1 + "/rooms/" + room + "/seats:batch", body, key); });
            start.countDown();
            assertThat(expect(a.get(15, TimeUnit.SECONDS), 201)).isEqualTo(expect(b.get(15, TimeUnit.SECONDS), 201));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE room_id=?", Integer.class, room)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_audit_outbox o JOIN space_write_receipt r"
                    + " ON r.id=o.receipt_id WHERE r.operation='SEAT_BATCH_CREATE' AND r.idempotency_key=?",
                    Integer.class, key)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
    @Test void req_d_007_schoolDepartmentIsNullOnlyInV2AndCannotHideLegacyRoom() throws Exception {
        String body = roomBody().replace("\"departmentId\":12", "\"departmentId\":null")
                .replace("\"floor\":2", "\"floor\":2,\"visibility\":\"CAMPUS\"");
        long id = expect(call("POST", V2 + "/rooms", body, key), 201).path("roomId").asLong();
        assertThat(expect(call("GET", V2 + "/rooms/" + id, null, null), 200).path("departmentId").isNull()).isTrue();
        expect(call("GET", V1 + "/rooms/" + id, null, null), 404);
        expect(call("PUT", V2 + "/rooms/" + room(), body, UUID.randomUUID().toString()), 409);
    }
    @Test void req_d_008_globalNumberSurvivesRenameAndV1CreatesRequireExplicitRegistration() throws Exception {
        long room = room(), other = room();
        String number = UUID.randomUUID().toString();
        String body = "{\"seats\":[{\"seatNo\":\"" + number + "\",\"powerSocketType\":\"FIXED\"}]}";
        long seat = expect(call("POST", V2 + "/rooms/" + room + "/seats:batch", body, key), 201).get(0).path("seatId").asLong();
        String renamed = "{\"seatNo\":\"renamed-" + number + "\",\"powerSocketType\":\"RAIL\",\"active\":false}";
        var after = expect(call("PUT", V2 + "/seats/" + seat, renamed, key), 200);
        assertThat(after.path("legacySeatNo").asText()).isEqualTo(number);
        expect(call("POST", V2 + "/rooms/" + other + "/seats:batch", body, UUID.randomUUID().toString()), 409);
        long legacy = seat(other, "legacy-" + number);
        var seats = expect(call("GET", V2 + "/rooms/" + other + "/seats", null, null), 200);
        assertThat(seats.get(0).path("seatId").asLong()).isEqualTo(legacy);
        assertThat(seats.get(0).path("seatNo").isNull()).isTrue();
    }
}
