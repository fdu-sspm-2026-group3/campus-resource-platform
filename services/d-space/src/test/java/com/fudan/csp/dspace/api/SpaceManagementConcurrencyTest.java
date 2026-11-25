package com.fudan.csp.dspace.api;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SpaceManagementConcurrencyTest extends ManagementHttpFixture {
    static final String V1="/api/d/space/v1",V2="/api/d/space/v2";
    @Test void req_d_008_differentRoomsRaceForGlobalNumberOnlyOneCommits() throws Exception {
        long first=room(),second=room(); String number=UUID.randomUUID().toString();
        String body="{\"seats\":[{\"seatNo\":\""+number+"\",\"powerSocketType\":\"NONE\"}]}";
        var gate=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(() -> {gate.await();return call("POST",V2+"/rooms/"+first+"/seats:batch",body,key);});
            var b=pool.submit(() -> {gate.await();return call("POST",V2+"/rooms/"+second+"/seats:batch",body,UUID.randomUUID().toString());});
            gate.countDown();
            assertThat(List.of(a.get(15,TimeUnit.SECONDS).statusCode(),b.get(15,TimeUnit.SECONDS).statusCode()))
                    .containsExactlyInAnyOrder(201,409);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE global_seat_no=?",Integer.class,number)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM space_seat_number WHERE seat_no=?",Integer.class,number)).isEqualTo(1);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_007_crossRequestDeleteAndSeatRegistrationCannotLeaveActiveSeatOnDeletedRoom() throws Exception {
        long room=room(); var gate=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        String body="{\"seats\":[{\"seatNo\":\""+UUID.randomUUID()+"\",\"powerSocketType\":\"FIXED\"}]}";
        try {
            var a=pool.submit(() -> {gate.await();return call("POST",V1+"/rooms/"+room+"/seats:batch",body,key);});
            var b=pool.submit(() -> {gate.await();return call("DELETE",V1+"/rooms/"+room,null,key);});
            gate.countDown();int batch=a.get(15,TimeUnit.SECONDS).statusCode(),deleted=b.get(15,TimeUnit.SECONDS).statusCode();
            assertThat((batch==201 && deleted==409) || (batch==404 && deleted==204))
                    .as("batch=%s delete=%s",batch,deleted).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat s JOIN room r ON r.id=s.room_id "
                    +"WHERE r.id=? AND r.deleted_at IS NOT NULL AND s.active AND s.deleted_at IS NULL",Integer.class,room)).isZero();
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_010_fullRuleReplacementAuditRetainsBeforeAndAfterConfiguration() throws Exception {
        long room=room();
        var body=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(roomBody());
        body.set("weeklyOpenWindows",JSON.readTree("[{\"dayOfWeek\":2,\"windows\":[{\"from\":\"08:00\",\"to\":\"12:00\"}]}]"));
        expect(call("PUT",V1+"/rooms/"+room,body.toString(),key),200);
        body.putArray("weeklyOpenWindows");
        String next=UUID.randomUUID().toString();
        expect(call("PUT",V1+"/rooms/"+room,body.toString(),next),200);
        var payload=JSON.readTree(jdbc.queryForObject("SELECT o.payload::text FROM space_write_audit_outbox o "
                +"JOIN space_write_receipt r ON r.id=o.receipt_id WHERE r.operation='ROOM_UPDATE' AND r.idempotency_key=?",
                String.class,next));
        assertThat(payload.path("before").path("openingRules").path("weeklyOpenWindows").size()).isEqualTo(1);
        assertThat(payload.path("after").path("openingRules").path("weeklyOpenWindows").size()).isZero();
    }
}
