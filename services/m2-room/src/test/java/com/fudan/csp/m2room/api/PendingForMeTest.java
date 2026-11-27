package com.fudan.csp.m2room.api;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.assertj.core.api.Assertions.assertThat;

class PendingForMeTest extends CompleteWorkflowFixture {
    @Test void req_m2_007_currentPendingIsFilteredBeforePaginationAndCounts() throws Exception {
        long done=submit("pending-done"), moved=submit("pending-moved"), mine=submit("pending-mine");
        ok(action(done,20,"approve","done",Map.of()),200);
        ok(action(moved,20,"transfer","moved",Map.of("approverId",21,"reason","转交其他人员审批")),200);
        var result=ok(call("/room-bookings?pendingForMe=true&pageSize=1",HttpMethod.GET,20,null,null),200);
        assertThat(result.path("total").asInt()).isEqualTo(1);
        assertThat(result.path("items").get(0).path("bookingId").asLong()).isEqualTo(mine);
        assertThat(ok(call("/room-bookings?pendingForMe=true",HttpMethod.GET,21,null,null),200)
                .path("items").get(0).path("bookingId").asLong()).isEqualTo(moved);
    }
    @Test void req_m2_001_pendingRequiresCurrentApprovalPermission() throws Exception {
        submit("pending-denied"); denyPermission="ROOM_BOOKING_APPROVE";
        error(call("/room-bookings?pendingForMe=true",HttpMethod.GET,20,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
    }
}
