package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NonEmptyExceptionTest extends ManagementHttpFixture {
    private String rulesBody() throws Exception {
        var body=(ObjectNode)JSON.readTree(roomBody());
        body.set("weeklyOpenWindows",JSON.readTree(
                "[{\"dayOfWeek\":2,\"windows\":[{\"from\":\"00:00\",\"to\":\"02:00\"}]}]"));
        body.set("openWindowExceptions",JSON.readTree(
                "[{\"date\":\"2026-12-01\",\"windows\":[{\"from\":\"00:00\",\"to\":\"00:30\"}],\"reason\":\"缩短开放\"}]"));
        return body.toString();
    }
    @Test void req_x_013_nonEmptyDateExceptionUpdateOverridesWeeklyAndReplaysWithTypeAndAudit() throws Exception {
        var create=(ObjectNode)JSON.readTree(roomBody()); create.put("roomType","LAB");
        long room=expect(call("POST","/api/d/space/v2/rooms",create.toString(),key),201).path("roomId").asLong();
        String updateKey=UUID.randomUUID().toString(), body=rulesBody();
        var saved=expect(call("PUT","/api/d/space/v2/rooms/"+room,body,updateKey),200);
        assertThat(saved.path("roomType").asText()).isEqualTo("LAB");
        assertThat(expect(call("PUT","/api/d/space/v2/rooms/"+room,body,updateKey),200)).isEqualTo(saved);
        assertWindow(room);
        var configuration=expect(call("GET","/api/d/space/v2/rooms/"+room+"/opening-rules",null,null),200);
        assertThat(configuration.path("openWindowExceptions").get(0).path("windows").get(0).path("to").asText())
                .isEqualTo("00:30");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_open_exception_window w JOIN room_open_exception e "
                +"ON e.id=w.exception_id WHERE e.room_id=? AND w.deleted_at IS NULL",Integer.class,room)).isEqualTo(1);
        var audit=JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM space_write_audit_outbox o "
                +"JOIN space_write_receipt r ON r.id=o.receipt_id WHERE r.idempotency_key=?",String.class,updateKey));
        assertThat(audit.path("after").path("openingRules").path("openWindowExceptions").get(0)
                .path("windows").get(0).path("to").asText()).isEqualTo("00:30");
    }
    @Test void req_d_010_nonEmptyExceptionCreationAndLegacyUpdateUseSamePersistence() throws Exception {
        long room=expect(call("POST","/api/d/space/v2/rooms",rulesBody(),key),201).path("roomId").asLong();
        assertWindow(room);
        expect(call("PUT","/api/d/space/v1/rooms/"+room,rulesBody(),UUID.randomUUID().toString()),200);
        assertWindow(room);
    }
    private void assertWindow(long room) throws Exception {
        var day=expect(call("GET","/api/d/space/v2/consumer/rooms/"+room+"/open-windows?date=2026-12-01",null,null),200);
        assertThat(day.path("available").asBoolean()).isTrue();
        assertThat(day.path("exceptionReason").asText()).isEqualTo("缩短开放");
        assertThat(day.path("windows").size()).isEqualTo(1);
        assertThat(day.path("windows").get(0).path("from").asText()).isEqualTo("00:00");
        assertThat(day.path("windows").get(0).path("to").asText()).isEqualTo("00:30");
    }
}
