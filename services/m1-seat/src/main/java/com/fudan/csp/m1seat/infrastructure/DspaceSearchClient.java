package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

/** HTTP-only master-data access; incomplete responses fail closed. */
@Component
public class DspaceSearchClient {
    public record Room(long id,Long departmentId,String visibility,boolean active,Integer floor,int capacity,String name,
                       String location) {}
    public record Seat(long id,String number,PowerSocketType socket,boolean active) {}
    public record LocatedSeat(long roomId,Seat seat) {}
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private final RestTemplate rest;
    private final String base;
    public DspaceSearchClient(@Value("${m1.d-space.base-url}") String base) {
        this.base=base.replaceAll("/+$","");
        var factory=new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        rest=new RestTemplate(factory);
    }
    public Room room(long id,Jwt token,String trace) {
        Room result = readRoom(get("/rooms/"+id,token,trace,true));
        if (result.id() != id) throw SearchFailure.upstream();
        return result;
    }

    public List<Room> rooms(Jwt token, String trace) {
        JsonNode nodes = get("/rooms", token, trace, false);
        if (!nodes.isArray()) throw SearchFailure.upstream();
        Map<Long, Room> rooms = new TreeMap<>();
        for (JsonNode node : nodes) {
            Room room = readRoom(node);
            if (rooms.putIfAbsent(room.id(), room) != null) throw SearchFailure.upstream();
        }
        return List.copyOf(rooms.values());
    }

    private static Room readRoom(JsonNode n) {
        try {
            long actual=positive(n,"roomId");
            Integer floor=n.hasNonNull("floor")?Math.toIntExact(positive(n,"floor")):null;
            String visibility=text(n,"visibility");
            if(!List.of("CAMPUS","DEPARTMENT").contains(visibility)) throw SearchFailure.upstream();
            Long department = n.hasNonNull("departmentId") ? positive(n,"departmentId") : null;
            if (department == null && !visibility.equals("CAMPUS")) throw SearchFailure.upstream();
            return new Room(actual,department,visibility,bool(n,"active"),floor,
                    Math.toIntExact(positive(n,"capacity")),text(n,"name"),n.hasNonNull("location")?text(n,"location"):null);
        } catch(IllegalArgumentException|ArithmeticException e) { throw SearchFailure.upstream(); }
    }
    public LocatedSeat seat(long id,Jwt token,String trace) {
        JsonNode n=get("/seats/"+id,token,trace,true);
        try {
            if(positive(n,"seatId")!=id) throw SearchFailure.upstream();
            return new LocatedSeat(positive(n,"roomId"),new Seat(id,text(n,"seatNo"),
                    PowerSocketType.valueOf(text(n,"powerSocketType")),bool(n,"active")));
        } catch(IllegalArgumentException e) { throw SearchFailure.upstream(); }
    }
    public List<Seat> seats(long room,Jwt token,String trace) {
        JsonNode nodes=get("/rooms/"+room+"/seats",token,trace,false);
        if(!nodes.isArray()) throw SearchFailure.upstream();
        List<Seat> seats=new ArrayList<>(); Set<Long> ids=new HashSet<>();
        try {
            for(JsonNode n:nodes) {
                long id=positive(n,"seatId");
                if(positive(n,"roomId")!=room || !ids.add(id)) throw SearchFailure.upstream();
                seats.add(new Seat(id,text(n,"seatNo"),PowerSocketType.valueOf(text(n,"powerSocketType")),bool(n,"active")));
            }
            return List.copyOf(seats);
        } catch(IllegalArgumentException e) { throw SearchFailure.upstream(); }
    }
    public List<OpenWindow> windows(SeatSearchCriteria q,Jwt token,String trace) {
        List<OpenWindow> windows=new ArrayList<>();
        LocalDate last=q.to().minusNanos(1).atZone(ZONE).toLocalDate();
        for(LocalDate date=q.from().atZone(ZONE).toLocalDate(); !date.isAfter(last); date=date.plusDays(1)) {
            JsonNode n=get("/rooms/"+q.roomId()+"/open-windows?date="+date,token,trace,false);
            if(positive(n,"roomId")!=q.roomId() || !date.toString().equals(text(n,"date"))
                    || !n.path("windows").isArray() || bool(n,"available")!=!n.path("windows").isEmpty()) {
                throw SearchFailure.upstream();
            }
            for(JsonNode w:n.path("windows")) {
                int start=minute(text(w,"from"),false),end=minute(text(w,"to"),true);
                if(start>=end) throw SearchFailure.upstream();
                Instant midnight=date.atStartOfDay(ZONE).toInstant();
                windows.add(new OpenWindow(midnight.plusSeconds(start*60L),midnight.plusSeconds(end*60L)));
            }
        }
        return OpenWindow.merge(windows);
    }
    private JsonNode get(String path,Jwt jwt,String trace,boolean roomLookup) {
        HttpHeaders headers=new HttpHeaders(); headers.setBearerAuth(jwt.getTokenValue());
        headers.set("X-Caller-Service","m1-seat"); headers.set("X-Request-Id",trace);
        for(int attempt=0;attempt<3;attempt++) {
            try {
                JsonNode result=rest.exchange(base+path,HttpMethod.GET,new HttpEntity<>(headers),JsonNode.class).getBody();
                if(result==null || result.isNull()) throw SearchFailure.upstream();
                return result;
            } catch(RestClientResponseException e) {
                if(roomLookup && e.getStatusCode().value()==404) {
                    throw new SearchFailure(404,"RESOURCE_NOT_FOUND","座位或自习室不存在或已注销");
                }
                if(!e.getStatusCode().is5xxServerError() || attempt==2) throw SearchFailure.upstream();
            } catch(RestClientException e) { if(attempt==2) throw SearchFailure.upstream(); }
        }
        throw SearchFailure.upstream();
    }
    private static long positive(JsonNode n,String key) {
        JsonNode v=n.path(key);
        if(!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<1) throw SearchFailure.upstream();
        return v.longValue();
    }
    private static String text(JsonNode n,String key) {
        if(!n.path(key).isTextual() || n.path(key).asText().isBlank()) throw SearchFailure.upstream();
        return n.path(key).asText();
    }
    private static boolean bool(JsonNode n,String key) {
        if(!n.path(key).isBoolean()) throw SearchFailure.upstream();
        return n.path(key).booleanValue();
    }
    private static int minute(String value,boolean end) {
        if(end && value.equals("24:00")) return 1440;
        if(!value.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) throw SearchFailure.upstream();
        LocalTime t=LocalTime.parse(value); return t.getHour()*60+t.getMinute();
    }
}
