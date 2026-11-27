package com.fudan.csp.m2room.api;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class BookingParticipantsTest extends CompleteWorkflowFixture {
    static final List<String> LABEL_READS=new CopyOnWriteArrayList<>();
    static volatile int labelStatus=200;
    static volatile boolean wrongLabel;
    static {
        EXTERNAL.createContext("/identity/people/labels",e -> {
            LABEL_READS.add(e.getRequestURI().getRawQuery()+":"+e.getRequestHeaders().getFirst("Authorization")
                    +":"+e.getRequestHeaders().getFirst("X-Caller-Service"));
            var items=wrongLabel ? List.of(Map.of("id",900,"displayName","非本业务人员"))
                    : List.of(Map.of("id",10,"displayName","申请同学"),Map.of("id",20,"displayName","审批老师"));
            respond(e,labelStatus,Map.of("items",items));
        });
    }
    @BeforeEach void resetLabels(){LABEL_READS.clear();labelStatus=200;wrongLabel=false;}
    @Test void req_m2_003_applicantGetsRelatedNamesThroughServiceIdentity() throws Exception {
        long id=submit("labels-related");
        var result=ok(call("/room-bookings/"+id+"/participants",HttpMethod.GET,10,null,null),200);
        assertThat(result.path("namesAvailable").asBoolean()).isTrue();
        assertThat(result.path("items").size()).isEqualTo(2);
        assertThat(result.path("items").get(1).path("displayName").asText()).isEqualTo("审批老师");
        assertThat(LABEL_READS).hasSize(1);
        assertThat(LABEL_READS.get(0)).contains("10","20",":Bearer test-m2-service:m2-room");
    }
    @Test void req_m2_003_unrelatedCallerCannotTriggerPersonLookup() throws Exception {
        long id=submit("labels-forbidden");
        error(call("/room-bookings/"+id+"/participants",HttpMethod.GET,30,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
        assertThat(LABEL_READS).isEmpty();
    }
    @Test void req_m2_003_namesDegradeAndRejectUnexpectedPeopleWithoutHidingDetail() throws Exception {
        long id=submit("labels-degrade");
        for(boolean wrong:List.of(false,true)) {
            labelStatus=wrong?200:503;wrongLabel=wrong;
            var result=ok(call("/room-bookings/"+id+"/participants",HttpMethod.GET,10,null,null),200);
            assertThat(result.path("namesAvailable").asBoolean()).isFalse();
            assertThat(result.path("items").isEmpty()).isTrue();
            assertThat(detail(id).path("bookingId").asLong()).isEqualTo(id);
        }
    }
}
