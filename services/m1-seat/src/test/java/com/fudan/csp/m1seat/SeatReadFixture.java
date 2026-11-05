package com.fudan.csp.m1seat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.*;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Real HTTP with controllable master data; JWT signatures still use the actual JWKS endpoint. */
class SeatReadFixture extends RoomBlockFixture {
    final HttpServer space;
    volatile boolean roomActive=true;
    volatile long department=99;
    volatile int seatStatus=200,windowStatus=200;
    volatile List<Map<String,String>> windows=List.of(Map.of("from","00:00","to","24:00"));
    SeatReadFixture() {
        try {
            space=HttpServer.create(new InetSocketAddress("localhost",0),0);
            space.createContext("/",e->{
                calls.incrementAndGet();
                String path=e.getRequestURI().getPath(); Object body; int code=200;
                if(path.endsWith("/seats")) { code=seatsStatus; body=seats; }
                else if(path.contains("/seats/")) {
                    long id=Long.parseLong(path.substring(path.lastIndexOf('/')+1));
                    var found=seats.stream().filter(s->s.get("seatId").equals(id)).findFirst();
                    code=found.isEmpty()?404:seatStatus; body=found.orElse(Map.of());
                } else if(path.endsWith("/open-windows")) {
                    code=windowStatus;
                    String date=e.getRequestURI().getQuery().replace("date=","");
                    body=Map.of("roomId",7,"date",date,"available",!windows.isEmpty(),"windows",windows);
                } else {
                    code=roomStatus; body=Map.of("roomId",7,"name","自习室","departmentId",department,
                            "visibility","DEPARTMENT","active",roomActive,"floor",2,"capacity",60);
                }
                byte[] bytes=JSON.writeValueAsBytes(body);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(code,bytes.length);
                try(var out=e.getResponseBody()) { out.write(bytes); }
            }); space.start();
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    @Override void properties(DynamicPropertyRegistry p) {
        super.properties(p); p.add("m1.d-space.base-url",()->"http://localhost:"+space.getAddress().getPort());
    }
    void resetRead() {
        reset(); roomActive=true; department=99; seatStatus=200; windowStatus=200;
        windows=List.of(Map.of("from","00:00","to","24:00"));
    }
    String permissionToken(String subject,Object permissions) throws Exception {
        var encoder=Base64.getUrlEncoder().withoutPadding();
        String input=encoder.encodeToString(JSON.writeValueAsBytes(Map.of("alg","RS256","kid","block-test")))+"."
                +encoder.encodeToString(JSON.writeValueAsBytes(Map.of("sub",subject,"departmentId",12,
                        "permissions",permissions,"roles",List.of("ADMIN"),"exp",NOW.getEpochSecond()+300)));
        Signature signer=Signature.getInstance("SHA256withRSA"); signer.initSign(key.getPrivate());
        signer.update(input.getBytes(StandardCharsets.US_ASCII)); return input+"."+encoder.encodeToString(signer.sign());
    }
    @Override public void close() { space.stop(0); super.close(); }
}
