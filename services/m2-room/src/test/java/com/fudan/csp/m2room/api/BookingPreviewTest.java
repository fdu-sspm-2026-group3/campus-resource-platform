package com.fudan.csp.m2room.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.assertj.core.api.Assertions.assertThat;

class BookingPreviewTest extends CompleteWorkflowFixture {
    private static final String PATH="/room-booking-preview?roomId=7&from=2026-11-26T01:00:00Z"
            +"&to=2026-11-26T02:00:00Z&purpose=课程讨论";
    @Test void req_m2_006_previewReadsActualFlowWithoutCreatingApplicationOrSideEffects() throws Exception {
        var result=ok(call(PATH,HttpMethod.GET,10,null,null),200);
        assertThat(result.path("roomId").asInt()).isEqualTo(7);
        assertThat(result.path("maxMinutes").asInt()).isEqualTo(240);
        assertThat(result.path("bookable").asBoolean()).isTrue();
        assertThat(result.path("approvalChain").get(0).path("approverId").asLong()).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking",Long.class)).isZero();
        assertThat(WRITES).isEmpty();
    }
    @Test void req_m2_001_previewRequiresCurrentSubmitPermission() throws Exception {
        denyPermission="ROOM_BOOKING_SUBMIT";
        error(call(PATH,HttpMethod.GET,10,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
        assertThat(WRITES).isEmpty();
    }
    @Test void req_m2_006_previewRejectsNonWholeHourBeforeCheckingResources() throws Exception {
        for (String start : java.util.List.of("01:30:00", "01:00:01", "01:00:00.000001")) {
            var path=PATH.replace("01:00:00Z",start+"Z");
            error(call(path,HttpMethod.GET,10,null,null),400,"INVALID_ARGUMENT");
        }
        error(call(PATH.replace("02:00:00Z","02:30:00Z"),HttpMethod.GET,10,null,null),400,"INVALID_ARGUMENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking",Long.class)).isZero();
        assertThat(WRITES).isEmpty();
    }
}
