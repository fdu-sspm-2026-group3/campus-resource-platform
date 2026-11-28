package com.fudan.csp.m1seat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(RoomBlockFixture.FixedTime.class)
class ReservationHistoryHttpTest {
    private static final String BASE="/api/m1/v1/reservations";
    private static final Instant NEXT_START=NOW.plusSeconds(3600);
    private static final Instant OLD=NOW.minusSeconds(86400);
    private static final ReminderFixture HTTP=new ReminderFixture();

    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {HTTP.properties(registry);}
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void prepare() {clear(jdbc); HTTP.resetReminder();}
    @AfterAll static void stop() {HTTP.close();}

    @Test void req_m1_009_ownerOnlyWithoutRevealingOtherReservations() throws Exception {
        long other=seed(901,OLD,3600,"COMPLETED");
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        read(BASE,"900",List.of()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        read(BASE+"?userId=901","900",List.of("SEAT_BOOK","SEAT_VIOLATION_READ_ALL"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        read(BASE+"/"+other,"900",List.of("SEAT_BOOK")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        read(BASE+"/999999","900",List.of("SEAT_BOOK")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        read(BASE+"?userId=900","900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.items").isEmpty());
        reuse(other,NEXT_START,"other").andExpect(status().isNotFound());
        reuse(other+100,NEXT_START,"unknown").andExpect(status().isNotFound());
        assertThat(count("seat_reservation")).isEqualTo(1);
    }

    @Test void req_m1_009_historyHasStablePagingAndHalfOpenOverlap() throws Exception {
        long older=seed(900,NOW.minusSeconds(3600),7200,"COMPLETED");
        long first=seed(900,NOW,3600,"VIOLATED"), second=seed(900,NOW,3600,"CANCELLED");
        seed(900,NOW.minusSeconds(7200),7200,"COMPLETED");
        seed(900,NOW.plusSeconds(3600),3600,"COMPLETED");
        seed(901,NOW,3600,"COMPLETED");
        String range="?from="+NOW+"&to="+NOW.plusSeconds(3600)+"&size=2";
        read(BASE+range,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2)).andExpect(jsonPath("$.items[0].reservationId").value(second))
                .andExpect(jsonPath("$.items[1].reservationId").value(first));
        read(BASE+range+"&page=1","900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].reservationId").value(older));
        read(BASE+"?page=2147483647&size=20","900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(5)).andExpect(jsonPath("$.items").isEmpty());
        read(BASE+"?from="+NOW+"&to="+NOW.plusNanos(1),"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));
    }

    @Test void req_m1_009_rejectsMalformedQueriesAndReuseBodies() throws Exception {
        for(String suffix:List.of("?from="+NOW,"?to="+NOW,"?from="+NOW+"&to="+NOW,
                "?from=invalid&to="+NOW,"?page=-1","?size=101","?size=0","?userId=0","/0")) {
            read(BASE+suffix,"900",List.of("SEAT_BOOK")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        long original=seed(900,OLD,3600,"COMPLETED");
        reuse(0,NOW,"zero").andExpect(status().isBadRequest());
        reuse(original,NOW,null).andExpect(status().isBadRequest());
        reuse(original,NOW.plusSeconds(1),"not-hour").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BOOKING_NOT_ON_HOUR"));
        long tooLong=seed(900,OLD,18000,"COMPLETED");
        reuse(tooLong,NOW,"too-long").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BOOKING_DURATION_EXCEEDED"));
    }

    @Test void req_m1_009_detailAndListUseCurrentStatusWithSavedDisplaySnapshot() throws Exception {
        String response=mvc.perform(post(BASE).header("Authorization",bearer("900",List.of("SEAT_BOOK")))
                        .header("Idempotency-Key","book").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("seatId",101,"timeFrom",NOW.toString(),
                                "timeTo",NOW.plusSeconds(3600).toString()))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id=JSON.readTree(response).path("reservationId").asLong();
        jdbc.update("UPDATE seat_reservation SET status='CHECKED_IN',checked_in_at=? WHERE id=?",Timestamp.from(NOW),id);
        HTTP.roomStatus=503; HTTP.configStatus=503;
        read(BASE+"/"+id,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CHECKED_IN")).andExpect(jsonPath("$.checkedInAt").value(NOW.toString()))
                .andExpect(jsonPath("$.roomName").value("自习室")).andExpect(jsonPath("$.seatNo").value("A101"))
                .andExpect(jsonPath("$.powerSocketType").value("FIXED"))
                .andExpect(jsonPath("$.checkinDeadline").value(NOW.plusSeconds(900).toString()));
        read(BASE,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].status").value("CHECKED_IN"))
                .andExpect(jsonPath("$.items[0].checkedInAt").value(NOW.toString()));
    }

    @Test void req_m1_009_legacyMetadataFallbackAndSavedCancellationSnapshot() throws Exception {
        long id=seed(900,OLD,3600,"RESERVED");
        HTTP.window=20;
        read(BASE+"/"+id,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.roomName").value("自习室")).andExpect(jsonPath("$.seatNo").value("A101"))
                .andExpect(jsonPath("$.checkinDeadline").value(OLD.plusSeconds(1200).toString()));
        HTTP.roomStatus=404;
        read(BASE,"900",List.of("SEAT_BOOK")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        HTTP.roomStatus=200;
        mvc.perform(post(BASE+"/"+id+":cancel").header("Authorization",bearer("900",List.of("SEAT_BOOK")))
                .header("Idempotency-Key","cancel-legacy")).andExpect(status().isOk());
        HTTP.roomStatus=404; HTTP.configStatus=503;
        read(BASE+"/"+id,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED")).andExpect(jsonPath("$.seatNo").value("A101"));
    }
    @Test void req_m1_009_legacyDisplayedDeadlineCannotExceedReservationEnd() throws Exception {
        long id=seed(900,OLD,3600,"RESERVED");
        HTTP.window=120;
        read(BASE+"/"+id,"900",List.of("SEAT_BOOK")).andExpect(status().isOk())
                .andExpect(jsonPath("$.checkinDeadline").value(OLD.plusSeconds(3600).toString()));
    }

    @Test void req_m1_009_reusesOriginalSeatAndDurationWithExactConcurrentReplay() throws Exception {
        long original=seed(900,OLD,7200,"COMPLETED");
        var pool=Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(()->reuse(original,NEXT_START,"reuse"));
            var second=pool.submit(()->reuse(original,NEXT_START,"reuse"));
            String response=first.get(15,TimeUnit.SECONDS).andExpect(status().isCreated())
                    .andExpect(jsonPath("$.seatId").value(101))
                    .andExpect(jsonPath("$.timeFrom").value(NEXT_START.toString()))
                    .andExpect(jsonPath("$.timeTo").value(NEXT_START.plusSeconds(7200).toString()))
                    .andReturn().getResponse().getContentAsString();
            assertThat(second.get(15,TimeUnit.SECONDS).andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString()).isEqualTo(response);
            HTTP.configStatus=503; HTTP.roomStatus=503;
            assertThat(reuse(original,NEXT_START,"reuse").andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString()).isEqualTo(response);
            reuse(original,NOW,"reuse").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
            assertThat(count("seat_reservation")).isEqualTo(2);
            assertThat(count("reservation_creation")).isEqualTo(1);
            assertThat(count("seat_reminder")).isEqualTo(2);
        } finally {pool.shutdownNow();}
    }

    @Test void req_m1_009_reuseReturnsSpecificConflictsAndEnforcesSuspension() throws Exception {
        long original=seed(900,OLD,3600,"COMPLETED");
        seed(901,NOW,3600,"RESERVED");
        reuse(original,NOW,"occupied").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_ALREADY_TAKEN"));
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref,time_from,time_to) "
                +"VALUES (7,'M2_APPROVAL','test-block',?,?)",Timestamp.from(NEXT_START),
                Timestamp.from(NEXT_START.plusSeconds(3600)));
        reuse(original,NEXT_START,"blocked").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_BLOCKED_BY_ROOM"))
                .andExpect(jsonPath("$.details.blockSource").value("M2_APPROVAL"))
                .andExpect(jsonPath("$.details.sourceRef").value("test-block"));
        long twoHours=seed(900,OLD,7200,"COMPLETED");
        reuse(twoHours,NOW.plusSeconds(8*3600),"closed").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_OUT_OF_OPEN_WINDOW"));
        HTTP.violationLimit=1;
        long violated=seed(900,OLD,3600,"VIOLATED");
        jdbc.update("INSERT INTO seat_violation(reservation_id,user_id,room_id,seat_id,reason,occurred_at) "
                +"VALUES (?,900,7,101,'CHECKIN_TIMEOUT',?)",violated,Timestamp.from(NOW));
        reuse(original,NEXT_START,"suspended").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SEAT_VIOLATION_LIMIT_REACHED"));
        assertThat(count("seat_reservation")).isEqualTo(4);
        assertThat(count("seat_reminder")).isZero();
    }

    private ResultActions read(String uri,String user,List<String> permissions) throws Exception {
        return mvc.perform(get(uri).header("Authorization",bearer(user,permissions)));
    }
    private ResultActions reuse(long source,Instant from,String key) throws Exception {
        var request=post(BASE+":reuse").header("Authorization",bearer("900",List.of("SEAT_BOOK")))
                .contentType("application/json").content(JSON.writeValueAsString(Map.of("reservationId",source,"timeFrom",from.toString())));
        if(key!=null) request.header("Idempotency-Key",key);
        return mvc.perform(request);
    }
    private String bearer(String user,List<String> permissions) throws Exception {
        return "Bearer "+HTTP.token(user,300,permissions);
    }
    private long seed(long user,Instant start,int seconds,String status) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                +"VALUES (101,7,?,?,?,?) RETURNING id",Long.class,user,Timestamp.from(start),
                Timestamp.from(start.plusSeconds(seconds)),status);
    }
    private int count(String table) {return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
}
