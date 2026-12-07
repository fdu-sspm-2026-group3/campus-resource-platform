package com.fudan.csp.m3ticket;

import com.fudan.csp.m3ticket.infrastructure.M1RoomBlockClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceClientTest {
    @Test void req_x_003_blockUsesV2AndReleaseKeepsV1WithStableKeys() throws Exception {
        var calls=new CopyOnWriteArrayList<String>();
        var server=HttpServer.create(new InetSocketAddress("localhost",0),0);
        server.createContext("/",e->{
            calls.add(e.getRequestURI().getPath()+" "+e.getRequestHeaders().getFirst("Idempotency-Key"));
            e.getRequestBody().readAllBytes();
            byte[] body=("{\"affectedSeatCount\":2,\"cancelledReservationCount\":1,\"restoredSeatCount\":2,"
                    +"\"stillBlockedSeats\":[],\"alreadyApplied\":false}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(200,body.length);
            try(var out=e.getResponseBody()) {out.write(body);}
        });
        server.start();
        try {
            var client=new M1RoomBlockClient("http://localhost:"+server.getAddress().getPort()+"/api/m1/v1",
                    "fixture-token",Duration.ofSeconds(1),Duration.ofSeconds(3));
            assertThat(client.block(42,7,"维修",900).affectedSeatCount()).isEqualTo(2);
            client.release(42,"完成");
            assertThat(calls).containsExactly("/api/m1/v2/room-blocks:block M3_MAINTENANCE:42:block",
                    "/api/m1/v1/room-blocks:release M3_MAINTENANCE:42:release");
        } finally {server.stop(0);}
    }
}
