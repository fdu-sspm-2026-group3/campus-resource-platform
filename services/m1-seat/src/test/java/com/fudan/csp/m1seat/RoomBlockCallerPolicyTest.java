package com.fudan.csp.m1seat;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.application.RoomBlockCallerPolicy;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.Source;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.assertj.core.api.Assertions.*;

class RoomBlockCallerPolicyTest {
    private Jwt identity(String subject) { return Jwt.withTokenValue("unit-fixture").header("alg","test").subject(subject).build(); }
    @Test void req_x_006_missingSharedOrWrongServiceIdentityFailsClosed() {
        for(var policy:List.of(new RoomBlockCallerPolicy("","300"),new RoomBlockCallerPolicy("200","200"),
                new RoomBlockCallerPolicy("100","300")))
            assertThatThrownBy(()->policy.authorize(Source.M2_APPROVAL,"m2-room",identity("200")))
                    .isInstanceOfSatisfying(SearchFailure.class,e->assertThat(e.status()).isEqualTo(403));
    }
    @Test void req_x_006_matchingSubjectsStillRequireMatchingCallerAndSource() {
        try (var external = new RoomBlockFixture()) {
        var current = new com.fudan.csp.m1seat.infrastructure.RoomServiceAuthorization(
                "http://localhost:" + external.server.getAddress().getPort());
        var policy=new RoomBlockCallerPolicy("200","300",current);
        assertThat(policy.authorize(Source.M2_APPROVAL,"m2-room",identity("200"))).isEqualTo("m2-room");
        assertThat(policy.authorize(Source.M3_MAINTENANCE,"m3-ticket",identity("300"))).isEqualTo("m3-ticket");
        assertThatThrownBy(()->policy.authorize(Source.M3_MAINTENANCE,"m2-room",identity("300")))
                .isInstanceOfSatisfying(SearchFailure.class,e->assertThat(e.status()).isEqualTo(403));
        }
    }
}
