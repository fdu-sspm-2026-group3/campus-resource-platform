package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RoomTypeTest extends ManagementHttpFixture {
    private static final String BASE="/api/d/space/v2";
    private String body(String type) throws Exception {
        var body=(ObjectNode)JSON.readTree(roomBody());
        if(type!=null) body.put("roomType",type);
        return body.toString();
    }
    @Test void req_d_007_storedDefaultAndCustomTypeReachConsumerAndPreserveV1Projection() throws Exception {
        long old=room();
        var consumer=expect(call("GET",BASE+"/consumer/rooms/"+old,null,null),200);
        assertThat(consumer.path("type").asText()).isEqualTo("GENERAL");
        assertThat(jdbc.queryForObject("SELECT room_type FROM room WHERE id=?",String.class,old)).isEqualTo("GENERAL");
        var created=expect(call("POST",BASE+"/rooms",body("LECTURE_HALL"),key),201);
        long id=created.path("roomId").asLong();
        assertThat(created.path("roomType").asText()).isEqualTo("LECTURE_HALL");
        var detail=expect(call("GET",BASE+"/consumer/rooms/"+id,null,null),200);
        assertThat(detail.path("type").asText()).isEqualTo("LECTURE_HALL");
        var list=expect(call("GET",BASE+"/consumer/rooms",null,null),200);
        assertThat(list.findValues("type").stream().map(n -> n.asText()).toList()).contains("LECTURE_HALL");
        var legacy=expect(call("GET","/api/d/space/v1/rooms/"+id,null,null),200);
        assertThat(legacy.has("type")).isFalse();
        assertThat(legacy.has("roomType")).isFalse();
    }
    @Test void req_d_008_updatePreservesOmittedTypeAndReplayAndAuditUseStoredValue() throws Exception {
        long id=expect(call("POST",BASE+"/rooms",body("LAB"),key),201).path("roomId").asLong();
        String updateKey=UUID.randomUUID().toString();
        var changed=expect(call("PUT",BASE+"/rooms/"+id,body("SEMINAR"),updateKey),200);
        assertThat(changed.path("roomType").asText()).isEqualTo("SEMINAR");
        expect(call("PUT","/api/d/space/v1/rooms/"+id,roomBody(),UUID.randomUUID().toString()),200);
        var preserved=expect(call("PUT",BASE+"/rooms/"+id,body(null),UUID.randomUUID().toString()),200);
        assertThat(preserved.path("roomType").asText()).isEqualTo("SEMINAR");
        assertThat(expect(call("PUT",BASE+"/rooms/"+id,body("SEMINAR"),updateKey),200)).isEqualTo(changed);
        expect(call("PUT",BASE+"/rooms/"+id,body("LAB"),updateKey),409);
        String audit=jdbc.queryForObject("SELECT payload::text FROM space_write_audit_outbox o "
                +"JOIN space_write_receipt r ON r.id=o.receipt_id WHERE r.idempotency_key=?",String.class,updateKey);
        var event=JSON.readTree(audit);
        assertThat(event.path("before").path("roomType").asText()).isEqualTo("LAB");
        assertThat(event.path("after").path("roomType").asText()).isEqualTo("SEMINAR");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_receipt WHERE idempotency_key=?",
                Integer.class,updateKey)).isEqualTo(1);
    }
    @Test void req_d_007_typeValidationAcceptsFortyAndRejectsNullEmptyLowercaseOrOverlength() throws Exception {
        for(String invalid:new String[]{""," ","lab","LAB-ROOM","A".repeat(41)}) {
            expect(call("POST",BASE+"/rooms",body(invalid),UUID.randomUUID().toString()),400);
        }
        var nullBody=(ObjectNode)JSON.readTree(body(null)); nullBody.putNull("roomType");
        expect(call("POST",BASE+"/rooms",nullBody.toString(),UUID.randomUUID().toString()),400);
        var valid=expect(call("POST",BASE+"/rooms",body("A".repeat(40)),key),201);
        assertThat(valid.path("roomType").asText()).isEqualTo("A".repeat(40));
        expect(call("POST","/api/d/space/v1/rooms",body("LAB"),UUID.randomUUID().toString()),400);
    }
}
