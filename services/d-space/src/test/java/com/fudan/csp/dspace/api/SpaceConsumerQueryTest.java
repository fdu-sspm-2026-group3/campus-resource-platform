package com.fudan.csp.dspace.api;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SpaceConsumerQueryTest extends ManagementHttpFixture {
    static final String BASE="/api/d/space/v2/consumer";
    @Test void req_d_007_schoolRoomIsAvailableToConsumerWithoutExposingNullToV1() throws Exception {
        String body=roomBody().replace("\"departmentId\":12","\"departmentId\":null")
                .replace("\"floor\":2","\"floor\":2,\"visibility\":\"CAMPUS\"");
        long room=expect(call("POST","/api/d/space/v2/rooms",body,key),201).path("roomId").asLong();
        var detail=expect(call("GET",BASE+"/rooms/"+room,null,null),200);
        assertThat(detail.path("departmentId").isNull()).isTrue();
        assertThat(detail.path("visibility").asText()).isEqualTo("CAMPUS");
        var list=expect(call("GET",BASE+"/rooms?visibility=CAMPUS&active=true",null,null),200);
        assertThat(list.findValues("roomId").stream().map(node -> node.asLong()).toList()).contains(room);
        expect(call("GET","/api/d/space/v1/rooms/"+room,null,null),404);
        expect(call("GET",BASE+"/rooms?departmentId=0",null,null),400);
    }
    @Test void req_d_008_consumerListsDetailsAndBulkShowRegistrationAndStableIds() throws Exception {
        long room=room(); String number=UUID.randomUUID().toString();
        long old=seat(room,"legacy-"+number);
        String body="{\"seats\":[{\"seatNo\":\""+number+"\",\"powerSocketType\":\"FIXED\"}]}";
        long registered=expect(call("POST","/api/d/space/v2/rooms/"+room+"/seats:batch",body,key),201)
                .get(0).path("seatId").asLong();
        var legacy=expect(call("GET",BASE+"/seats/"+old,null,null),200);
        assertThat(legacy.path("seatNo").asText()).isEqualTo("legacy-"+number);
        assertThat(legacy.path("globalNumberRegistered").asBoolean()).isFalse();
        var seats=expect(call("GET",BASE+"/rooms/"+room+"/seats?powerSocketType=FIXED",null,null),200);
        assertThat(seats.size()).isEqualTo(1);
        assertThat(seats.get(0).path("seatId").asLong()).isEqualTo(registered);
        assertThat(seats.get(0).path("globalNumberRegistered").asBoolean()).isTrue();
        var bulk=expect(call("GET",BASE+"/seats?seatIds="+registered+","+old,null,null),200);
        assertThat(bulk.size()).isEqualTo(2);
        assertThat(bulk.get(0).path("seatId").asLong()).isEqualTo(old);
        expect(call("GET",BASE+"/seats?seatIds="+old+","+old,null,null),400);
        expect(call("GET",BASE+"/seats?seatIds="+old+",999999999",null,null),404);
    }
    @Test void req_d_010_schoolDateExceptionAndMidnightUseSharedWindowParser() throws Exception {
        var body=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(roomBody());
        body.putNull("departmentId"); body.put("visibility","CAMPUS");
        body.set("weeklyOpenWindows",JSON.readTree("[{\"dayOfWeek\":1,\"windows\":[{\"from\":\"22:00\",\"to\":\"24:00\"}]}]"));
        body.set("openWindowExceptions",JSON.readTree("[{\"date\":\"2026-11-23\",\"windows\":[],\"reason\":\"关闭\"}]"));
        long room=expect(call("POST","/api/d/space/v2/rooms",body.toString(),key),201).path("roomId").asLong();
        var normal=expect(call("GET",BASE+"/rooms/"+room+"/open-windows?date=2026-11-30",null,null),200);
        assertThat(normal.path("windows").get(0).path("to").asText()).isEqualTo("24:00");
        var closed=expect(call("GET",BASE+"/rooms/"+room+"/open-windows?date=2026-11-23",null,null),200);
        assertThat(closed.path("available").asBoolean()).isFalse();
        assertThat(closed.path("exceptionReason").asText()).isEqualTo("关闭");
    }
}
