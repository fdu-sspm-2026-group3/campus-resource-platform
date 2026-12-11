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
            String ids=e.getRequestURI().getRawQuery();
            var items=wrongLabel ? List.of(Map.of("id",900,"displayName","非本业务人员"))
                    : List.of(Map.of("id",10,"displayName","申请同学"),Map.of("id",20,"displayName","审批老师"))
                            .stream().filter(item -> List.of(ids.substring(4).split(","))
                                    .contains(item.get("id").toString())).toList();
            respond(e,labelStatus,Map.of("items",items));
        });
    }
    @BeforeEach void resetLabels(){LABEL_READS.clear();labelStatus=200;wrongLabel=false;}
    @Test void req_m2_006_previewLabelsOnlyMatchedApproversAndPreservesPreviewOnNameFailure() throws Exception {
        long version=rules("preview",rule("CLASSROOM","课程讨论",1,60,60,30)).path("version").asLong();
        String path="/room-booking-preview?roomId=7&from=2026-11-26T01:00:00Z"
                +"&to=2026-11-26T02:00:00Z&purpose=课程讨论";
        var result=ok(call(path,HttpMethod.GET,10,null,null),200);
        assertThat(result.path("ruleVersion").asLong()).isEqualTo(version);
        assertThat(result.path("ruleId").asLong()).isPositive();
        assertThat(result.path("approvalChain").get(0).path("approverDisplayName").asText()).isEqualTo("审批老师");
        assertThat(LABEL_READS).containsExactly("ids=20:Bearer test-m2-service:m2-room");
        labelStatus=503;
        var reduced=ok(call(path,HttpMethod.GET,10,null,null),200);
        assertThat(reduced.path("approvalChain").get(0).has("approverDisplayName")).isFalse();
        assertThat(reduced.path("approvalChain").get(0).path("approverId").asLong()).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking",Long.class)).isZero();
        denyPermission="ROOM_BOOKING_SUBMIT";
        int calls=LABEL_READS.size();
        error(call(path,HttpMethod.GET,10,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
        assertThat(LABEL_READS).hasSize(calls);
    }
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
