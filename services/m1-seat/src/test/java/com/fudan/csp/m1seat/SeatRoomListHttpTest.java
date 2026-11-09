package com.fudan.csp.m1seat;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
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
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(RoomBlockFixture.FixedTime.class)
class SeatRoomListHttpTest {
    private static final String ROOMS = "/api/m1/v1/rooms";
    private static final RoomsFixture HTTP = new RoomsFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @BeforeEach void reset() { clear(jdbc); HTTP.reset(); HTTP.requestedRooms.clear(); }
    @AfterAll static void stop() { HTTP.close(); }

    @Test void req_m1_001_visibleRoomsUseSameAvailabilityAsSeatSearch() throws Exception {
        jdbc.update("INSERT INTO seat_reservation(room_id,seat_id,user_id,time_from,time_to,status) "
                +"VALUES (7,101,900,?,?,'RESERVED')", Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(3600)));
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref) VALUES (8,'M3_MAINTENANCE','fixture')");
        query(ROOMS).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].roomId").value(contains(7,8)))
                .andExpect(jsonPath("$[0].name").value("教室7"))
                .andExpect(jsonPath("$[0].location").value("教学楼2层"))
                .andExpect(jsonPath("$[0].openWindows[0].from").value("2026-10-22T16:00:00Z"))
                .andExpect(jsonPath("$[0].availableSeatCount").value(1))
                .andExpect(jsonPath("$[1].availableSeatCount").value(0));
        query(ROOMS+"/7/available-seats").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].seatId").value(contains(102)));
        assertThat(HTTP.requestedRooms).containsOnly(7,8);
    }

    @Test void req_m1_001_requiresAuthenticationAndAnOrderedRange() throws Exception {
        mvc.perform(get(ROOMS).param("from",FROM).param("to",TO)).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOMS).param("from",TO).param("to",FROM).header("Authorization","Bearer "+HTTP.token("900",300)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(HTTP.requestedRooms).isEmpty();
    }

    @Test void req_m1_001_spaceOutageReturnsServiceUnavailable() throws Exception {
        HTTP.roomStatus=503;
        query(ROOMS).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }

    private ResultActions query(String path) throws Exception {
        return mvc.perform(get(path).param("from",FROM).param("to",TO)
                .header("Authorization","Bearer "+HTTP.token("900",300)));
    }

    private static final class RoomsFixture extends RoomBlockFixture {
        final java.util.Set<Integer> requestedRooms=java.util.concurrent.ConcurrentHashMap.newKeySet();

        RoomsFixture() {
            String prefix="/api/d/space/v1/rooms";
            server.createContext(prefix, exchange -> {
                String tail=exchange.getRequestURI().getPath().substring(prefix.length());
                Object body;
                if (tail.isEmpty()) {
                    body=List.of(room(9,21,"DEPARTMENT",true),room(8,21,"CAMPUS",true),
                            room(10,12,"DEPARTMENT",false),room(7,12,"DEPARTMENT",true));
                } else {
                    String[] parts=tail.substring(1).split("/");
                    int id=Integer.parseInt(parts[0]);
                    requestedRooms.add(id);
                    if (parts.length==1) {
                        body=room(id,12,"DEPARTMENT",true);
                    } else if (parts[1].equals("seats")) {
                        body=id==7 ? List.of(seat(101,true),seat(102,true),seat(103,false))
                                : List.of(Map.of("seatId",104,"roomId",id,"seatNo","B01","powerSocketType","NONE","active",true));
                    } else {
                        body=Map.of("roomId",id,"date","2026-10-23","available",true,
                                "windows",List.of(Map.of("from","00:00","to","24:00")));
                    }
                }
                byte[] bytes=JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(roomStatus,bytes.length);
                try (var output=exchange.getResponseBody()) { output.write(bytes); }
            });
        }

        private static Map<String,Object> room(int id,int department,String visibility,boolean active) {
            return Map.of("roomId",id,"name","教室"+id,"location","教学楼2层","departmentId",department,
                    "visibility",visibility,"active",active,"floor",2,"capacity",30);
        }
    }
}
