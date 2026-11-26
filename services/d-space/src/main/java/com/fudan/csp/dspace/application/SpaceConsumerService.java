package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.databind.*;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import com.fudan.csp.dspace.infrastructure.SpaceManagementRepository;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class SpaceConsumerService {
    private final SpaceManagementRepository repository;
    private final SpaceManagementService management;
    private final ObjectMapper json;
    public SpaceConsumerService(SpaceManagementRepository repository, SpaceManagementService management, ObjectMapper json) {
        this.repository=repository; this.management=management; this.json=json;
    }
    public JsonNode rooms(Long department, String visibility, Boolean active) {
        if(department!=null && department<1 || visibility!=null && !Set.of("CAMPUS","DEPARTMENT").contains(visibility))
            throw new AvailabilityFailure.Invalid();
        var result=json.createArrayNode();
        repository.rooms().stream().filter(r -> department==null || department.equals(r.department()))
                .filter(r -> visibility==null || visibility.equals(r.visibility()))
                .filter(r -> active==null || active==r.active()).forEach(r -> result.add(room(r.id())));
        return result;
    }
    public JsonNode room(long room) {
        var out=(com.fasterxml.jackson.databind.node.ObjectNode)management.room(room,true);
        return out.put("type",out.path("roomType").textValue());
    }
    public JsonNode seat(long id) {
        var seat=repository.seat(id); repository.room(seat.room(),false); return reply(seat);
    }
    public JsonNode seats(long room, String socket, Boolean active) {
        repository.room(room,false);
        if(socket!=null && !Set.of("FIXED","RAIL","NONE").contains(socket)) throw new AvailabilityFailure.Invalid();
        var result=json.createArrayNode();
        repository.seats(room).stream().filter(s -> socket==null || socket.equals(s.socket()))
                .filter(s -> active==null || active==s.active()).forEach(s -> result.add(reply(s)));
        return result;
    }
    public JsonNode bulk(List<Long> ids) {
        if(ids.isEmpty() || ids.size()>100 || ids.stream().anyMatch(id -> id==null || id<1)
                || new HashSet<>(ids).size()!=ids.size()) throw new AvailabilityFailure.Invalid();
        var result=json.createArrayNode(); ids.stream().sorted().forEach(id -> result.add(seat(id))); return result;
    }
    private JsonNode reply(SpaceManagementRepository.SeatRow s) {
        return json.createObjectNode().put("seatId",s.id()).put("roomId",s.room())
                .put("seatNo",s.globalNumber()==null?s.localNumber():s.globalNumber())
                .put("legacySeatNo",s.localNumber()).put("globalNumberRegistered",s.globalNumber()!=null)
                .put("powerSocketType",s.socket()).put("active",s.active());
    }
}
