package com.fudan.csp.dspace.api;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties="spring.datasource.hikari.connection-init-sql=SET lock_timeout='1500ms'")
class SeatRetirementTest extends ManagementHttpFixture {
    static final String V1="/api/d/space/v1", V2="/api/d/space/v2";
    long managedSeat(long room, String number) throws Exception {
        return expect(call("POST",V2+"/rooms/"+room+"/seats:batch",
                "{\"seats\":[{\"seatNo\":\""+number+"\",\"powerSocketType\":\"FIXED\"}]}",
                UUID.randomUUID().toString()),201).get(0).path("seatId").asLong();
    }
    int receipts(String intent) {
        return jdbc.queryForObject("SELECT count(*) FROM space_write_receipt "
                +"WHERE operation='SEAT_DELETE_V2' AND idempotency_key=?",Integer.class,intent);
    }
    @Test void req_d_008_softRetirementPreservesIdentityNumbersAndHidesEveryQuery() throws Exception {
        long room=room(); String number=UUID.randomUUID().toString();
        long seat=managedSeat(room,number);
        var original=jdbc.queryForMap("SELECT * FROM seat WHERE id=?",seat);
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        var after=jdbc.queryForMap("SELECT * FROM seat WHERE id=?",seat);
        for(String column:List.of("id","room_id","seat_no","global_seat_no","power_socket_type","active","created_at"))
            assertThat(after.get(column)).as(column).isEqualTo(original.get(column));
        assertThat(after.get("deleted_at")).isNotNull();
        assertThat(after.get("updated_at")).isEqualTo(after.get("deleted_at"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM space_seat_number WHERE seat_id=? AND seat_no=? "
                +"AND deleted_at IS NULL",Integer.class,seat,number)).isEqualTo(1);
        expect(call("GET",V1+"/seats/"+seat,null,null),404);
        expect(call("GET",V2+"/consumer/seats/"+seat,null,null),404);
        expect(call("GET",V2+"/consumer/seats?seatIds="+seat,null,null),404);
        for(String path:List.of(V1+"/rooms/"+room+"/seats",V2+"/rooms/"+room+"/seats",
                V2+"/consumer/rooms/"+room+"/seats"))
            assertThat(expect(call("GET",path,null,null),200)).isEmpty();
        expect(call("PUT",V2+"/seats/"+seat,
                "{\"seatNo\":\""+number+"\",\"powerSocketType\":\"FIXED\",\"active\":true}",
                UUID.randomUUID().toString()),404);
        long other=room();
        String batch="{\"seats\":[{\"seatNo\":\""+number+"\",\"powerSocketType\":\"NONE\"}]}";
        assertThat(expect(call("POST",V2+"/rooms/"+other+"/seats:batch",batch,
                UUID.randomUUID().toString()),409).path("code").asText()).isEqualTo("SEAT_NO_DUPLICATED");
        expect(call("POST",V1+"/rooms/"+room+"/seats:batch",batch,UUID.randomUUID().toString()),409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE room_id=?",Integer.class,other)).isZero();
        expect(call("DELETE",V2+"/seats/"+seat,null,UUID.randomUUID().toString()),404);
    }
    @Test void req_d_008_replayAfterParentRetirementIs204WithOneSeatAuditAndDifferentResourceConflicts() throws Exception {
        long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        expect(call("DELETE",V2+"/rooms/"+room,null,UUID.randomUUID().toString()),204);
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        assertThat(receipts(key)).isEqualTo(1);
        var payload=JSON.readTree(jdbc.queryForObject("SELECT o.payload::text FROM space_write_audit_outbox o "
                +"JOIN space_write_receipt r ON r.id=o.receipt_id "
                +"WHERE r.operation='SEAT_DELETE_V2' AND r.idempotency_key=?",String.class,key));
        assertThat(payload.path("action").asText()).isEqualTo("SEAT_DELETE");
        assertThat(payload.path("resourceType").asText()).isEqualTo("SEAT");
        assertThat(payload.path("resourceId").asText()).isEqualTo(Long.toString(seat));
        assertThat(payload.path("before").path("seatId").asLong()).isEqualTo(seat);
        assertThat(payload.has("after")).isFalse();
        assertThat(expect(call("DELETE",V2+"/seats/"+(seat+10000),null,key),409).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }
    @Test void req_d_008_livePermissionRevocationAndUnavailableAuthorizationBlockRetirementAndReplay() throws Exception {
        long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
        allowed=false;
        expect(call("DELETE",V2+"/seats/"+seat,null,key),403);
        assertThat(receipts(key)).isZero();
        allowed=true; authorizationStatus=503;
        expect(call("DELETE",V2+"/seats/"+seat,null,key),503);
        assertThat(receipts(key)).isZero();
        authorizationStatus=200;
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        allowed=false;
        expect(call("DELETE",V2+"/seats/"+seat,null,key),403);
        assertThat(receipts(key)).isEqualTo(1);
        assertThat(AUTH_CALLS).allSatisfy(body -> assertThat(body.path("permission").asText()).isEqualTo("SPACE_ADMIN"));
    }
    @Test void req_d_008_legacyUnregisteredInactiveSeatNeedsNoRenumberingAndDeletedParentRejectsNewIntent() throws Exception {
        long room=room(),seat=seat(room,"legacy-"+UUID.randomUUID());
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        assertThat(jdbc.queryForObject("SELECT global_seat_no IS NULL AND deleted_at IS NOT NULL "
                +"FROM seat WHERE id=?",Boolean.class,seat)).isTrue();
        long another=seat(room,"inactive-"+UUID.randomUUID());
        jdbc.update("UPDATE seat SET active=FALSE WHERE id=?",another);
        expect(call("DELETE",V2+"/seats/"+another,null,UUID.randomUUID().toString()),204);
        long hidden=seat(room,"parent-"+UUID.randomUUID());
        jdbc.update("UPDATE seat SET active=FALSE WHERE id=?",hidden);
        expect(call("DELETE",V2+"/rooms/"+room,null,UUID.randomUUID().toString()),204);
        expect(call("DELETE",V2+"/seats/"+hidden,null,UUID.randomUUID().toString()),404);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM seat WHERE id=?",Boolean.class,hidden)).isTrue();
    }
    @Test void req_d_008_bodyAndInvalidIdsAreRejectedAndChangedReplayBodyConflicts() throws Exception {
        long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
        expect(call("DELETE",V2+"/seats/"+seat,"{}",key),400);
        assertThat(receipts(key)).isZero();
        expect(call("DELETE",V2+"/seats/0",null,key),400);
        expect(call("DELETE",V2+"/seats/"+seat,null,null),400);
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        expect(call("DELETE",V2+"/seats/"+seat,"{}",key),409);
        expect(call("DELETE",V2+"/seats/999999999",null,UUID.randomUUID().toString()),404);
    }
    @Test void req_d_008_parallelSameAndDifferentIntentRetirementCommitOneTombstoneAndAudit() throws Exception {
        for(boolean same:List.of(true,false)) {
            long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
            String firstKey=UUID.randomUUID().toString(),secondKey=same?firstKey:UUID.randomUUID().toString();
            var start=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
            try {
                var a=pool.submit(() -> {start.await();return call("DELETE",V2+"/seats/"+seat,null,firstKey);});
                var b=pool.submit(() -> {start.await();return call("DELETE",V2+"/seats/"+seat,null,secondKey);});
                start.countDown();
                var statuses=List.of(a.get(15,TimeUnit.SECONDS).statusCode(),b.get(15,TimeUnit.SECONDS).statusCode());
                assertThat(statuses).containsExactlyInAnyOrderElementsOf(same?List.of(204,204):List.of(204,404));
                assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_audit_outbox o JOIN space_write_receipt r "
                        +"ON r.id=o.receipt_id WHERE r.operation='SEAT_DELETE_V2' AND r.room_id=?",Integer.class,room)).isEqualTo(1);
            } finally {pool.shutdownNow();}
        }
    }
    @Test void req_d_008_retirementAndSeatUpdateSerializeWithoutResurrectingSeat() throws Exception {
        long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
        var start=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
        String body="{\"seatNo\":\"renamed-"+UUID.randomUUID()+"\",\"powerSocketType\":\"NONE\",\"active\":true}";
        try {
            var a=pool.submit(() -> {start.await();return call("DELETE",V2+"/seats/"+seat,null,key);});
            var b=pool.submit(() -> {start.await();return call("PUT",V2+"/seats/"+seat,body,UUID.randomUUID().toString());});
            start.countDown();
            assertThat(a.get(15,TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertThat(b.get(15,TimeUnit.SECONDS).statusCode()).isIn(200,404);
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM seat WHERE id=?",Boolean.class,seat)).isTrue();
            expect(call("GET",V2+"/consumer/seats/"+seat,null,null),404);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_004_auditInsertTimeoutRollsBackTombstoneAndReceiptThenSameKeyCanSucceed() throws Exception {
        long room=room(),seat=managedSeat(room,UUID.randomUUID().toString());
        try(var c=DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
                var lock=c.createStatement()) {
            c.setAutoCommit(false);
            lock.execute("LOCK TABLE space_write_audit_outbox IN SHARE MODE");
            expect(call("DELETE",V2+"/seats/"+seat,null,key),500);
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM seat WHERE id=?",Boolean.class,seat)).isTrue();
            assertThat(receipts(key)).isZero();
            c.rollback();
        }
        expect(call("DELETE",V2+"/seats/"+seat,null,key),204);
        assertThat(receipts(key)).isEqualTo(1);
    }
}
