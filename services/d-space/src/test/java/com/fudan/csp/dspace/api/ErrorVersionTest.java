package com.fudan.csp.dspace.api;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ErrorVersionTest extends ManagementHttpFixture {
    @Test void req_x_013_v1UpstreamFailureUsesLegacyCodeAndKeeps503AndNoSideEffects() throws Exception {
        long room=room();
        Integer before=jdbc.queryForObject("SELECT count(*) FROM space_write_receipt",Integer.class);
        authorizationStatus=503;
        var failure=expect(call("PUT","/api/d/space/v1/rooms/"+room,roomBody(),key),503);
        assertThat(failure.path("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(failure.path("details").path("reasonCode").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_receipt",Integer.class)).isEqualTo(before);
        assertThat(failure.path("traceId").asText()).isNotBlank();
    }
    @Test void req_x_013_v2KeepsCurrentUpstreamCodeAndRevocationStillPrecedesReplay() throws Exception {
        long room=room();
        authorizationStatus=503;
        assertThat(expect(call("PUT","/api/d/space/v2/rooms/"+room,roomBody(),key),503).path("code").asText())
                .isEqualTo("UPSTREAM_UNAVAILABLE");
        authorizationStatus=200;
        expect(call("PUT","/api/d/space/v1/rooms/"+room,roomBody(),key),200);
        allowed=false;
        var revoked=expect(call("PUT","/api/d/space/v1/rooms/"+room,roomBody(),key),403);
        assertThat(revoked.path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_receipt WHERE idempotency_key=?",
                Integer.class,key)).isEqualTo(1);
    }
    @Test void req_x_013_existingV1ConflictCodesKeepTheirOriginalMeaning() throws Exception {
        long room=room();
        seat(room,"legacy-"+UUID.randomUUID());
        assertThat(expect(call("DELETE","/api/d/space/v1/rooms/"+room,null,key),409).path("code").asText())
                .isEqualTo("ROOM_HAS_ACTIVE_SEATS");
        expect(call("PUT","/api/d/space/v1/rooms/"+room,roomBody(),key),200);
        assertThat(expect(call("PUT","/api/d/space/v1/rooms/"+room,roomBody().replace("管理测试","异体"),key),409)
                .path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }
}
