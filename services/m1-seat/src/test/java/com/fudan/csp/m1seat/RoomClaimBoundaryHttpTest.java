package com.fudan.csp.m1seat;

import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** Contract-derived request boundaries and deterministic PostgreSQL transaction interleavings. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class RoomClaimBoundaryHttpTest {
    static final RoomBlockFixture HTTP = new RoomBlockFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void reset() { clear(jdbc); HTTP.reset(); }

    @Test void req_x_006_claimRejectsMismatchedAndOversizedKeysWithoutSideEffects() throws Exception {
        String ref = "key-boundary";
        String body = block("M2_APPROVAL", ref, FROM, TO);
        for (String key : new String[]{"M3_MAINTENANCE:" + ref + ":block",
                "M2_APPROVAL:different:block", "M2_APPROVAL:" + ref + ":release", "x".repeat(129)}) {
            var result = claim(body, key);
            assertThat(result.getStatusCode().value()).as("reject key %s", key).isEqualTo(400);
            assertThat(result.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
            assertZeroEffects();
        }
        assertThat(HTTP.calls.get()).as("invalid keys cannot reach space/config HTTP").isZero();
        assertThat(claim(body, key(ref)).getStatusCode().value()).isEqualTo(200);
        assertSuccessEffects();
    }

    @Test void req_x_006_claimWaitsForSameSourceTransactionThenReplaysOnce() throws Exception {
        String ref = "source-lock", body = block("M2_APPROVAL", ref, FROM, TO);
        var pool = Executors.newSingleThreadExecutor();
        try (var holder = holdLock(7103, "M2_APPROVAL\n" + ref)) {
            var result = pool.submit(() -> claim(body, key(ref)));
            awaitBlocked(7103, "M2_APPROVAL\n" + ref, result);
            assertZeroEffects();
            assertThat(HTTP.calls.get()).as("source serialization precedes space reads").isZero();
            holder.commit();
            var first = result.get(10, TimeUnit.SECONDS);
            assertThat(first.getStatusCode().value()).isEqualTo(200);
            assertSuccessEffects();
            HTTP.seatsStatus = 503;
            var replay = claim(body, key(ref));
            assertThat(replay.getStatusCode().value()).isEqualTo(200);
            var expected = new java.util.HashMap<>(first.getBody());
            expected.put("alreadyApplied", true);
            assertThat(replay.getBody()).isEqualTo(expected);
            assertSuccessEffects();
        } finally { pool.shutdownNow(); }
    }

    @Test void req_m2_006_claimSeesReservationCommittedByPrecedingRoomLockHolder() throws Exception {
        String ref = "room-lock", body = block("M2_APPROVAL", ref, FROM, TO);
        var pool = Executors.newSingleThreadExecutor();
        try (var holder = holdLock(7102, "7")) {
            var result = pool.submit(() -> claim(body, key(ref)));
            awaitBlocked(7102, "7", result);
            assertZeroEffects();
            try (var statement = holder.prepareStatement("INSERT INTO seat_reservation"
                    + "(seat_id,room_id,user_id,time_from,time_to,status) VALUES (101,7,12,?,?,'RESERVED')")) {
                statement.setObject(1, OffsetDateTime.parse(FROM));
                statement.setObject(2, OffsetDateTime.parse(TO));
                assertThat(statement.executeUpdate()).isOne();
            }
            holder.commit();
            var first = result.get(10, TimeUnit.SECONDS);
            assertThat(first.getStatusCode().value()).isEqualTo(409);
            assertThat(first.getBody().get("code")).isEqualTo("ROOM_TIME_CONFLICT");
            assertThat(count("seat_reservation")).isOne();
            assertThat(count("room_claim_conflict_receipt")).isOne();
            assertThat(count("room_block")).isZero();
            assertThat(count("seat_state_change_log")).isZero();
            assertThat(count("room_block_audit_outbox")).isZero();
            jdbc.update("UPDATE seat_reservation SET status='CANCELLED'");
            HTTP.roomStatus = 503;
            var replay = claim(body, key(ref));
            assertThat(replay.getStatusCode().value()).isEqualTo(409);
            assertThat(replay.getBody()).isEqualTo(first.getBody());
            assertThat(count("room_claim_conflict_receipt")).isOne();
            assertThat(count("room_block")).isZero();
        } finally { pool.shutdownNow(); }
    }

    private void awaitBlocked(int namespace, String resource, Future<?> result) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        do {
            int waiting = jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype='advisory'"
                    + " AND classid=?::oid AND objid=(hashtext(?)::bigint & 4294967295)::oid AND NOT granted",
                    Integer.class, namespace, resource);
            if (waiting == 1) return;
            assertThat(result.isDone()).as("claim must wait on PostgreSQL lock %s/%s", namespace, resource).isFalse();
            TimeUnit.MILLISECONDS.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("PostgreSQL claim waiter not observed for " + namespace + "/" + resource);
    }
    private Connection holdLock(int namespace, String resource) throws Exception {
        var connection = PG.createConnection("");
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(?,hashtext(?))")) {
            statement.setInt(1, namespace); statement.setString(2, resource);
            statement.execute();
        }
        return connection;
    }
    private ResponseEntity<Map> claim(String body, String key) throws Exception {
        var headers = new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(HTTP.token("200", 300)); headers.set("X-Caller-Service", "m2-room");
        headers.set("Idempotency-Key", key); headers.set("X-Request-Id", "claim-boundary-test");
        return http.exchange("/api/m1/v1/room-blocks:claim", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }
    private static String key(String ref) { return "M2_APPROVAL:" + ref + ":block"; }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }
    private void assertZeroEffects() {
        for (String table : new String[]{"room_block", "room_block_operation", "room_claim_conflict_receipt",
                "seat_state_change_log", "room_block_audit_outbox"}) assertThat(count(table)).as(table).isZero();
    }
    private void assertSuccessEffects() {
        assertThat(count("room_block")).isOne();
        assertThat(count("room_block_operation")).isOne();
        assertThat(count("room_claim_conflict_receipt")).isZero();
        assertThat(count("seat_state_change_log")).isEqualTo(2);
        assertThat(count("room_block_audit_outbox")).isOne();
    }
}
