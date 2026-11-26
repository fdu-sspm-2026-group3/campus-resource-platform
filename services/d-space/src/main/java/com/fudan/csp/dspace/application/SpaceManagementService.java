package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.fudan.csp.dspace.domain.*;
import com.fudan.csp.dspace.infrastructure.SpaceManagementRepository;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Clock;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SpaceManagementService {
    private final SpaceManagementRepository repository;
    private final ObjectMapper json;
    private final Clock clock;
    private final org.springframework.beans.factory.ObjectProvider<SpaceRulesService> rules;
    public SpaceManagementService(SpaceManagementRepository repository, ObjectMapper json, Clock clock,
            org.springframework.beans.factory.ObjectProvider<SpaceRulesService> rules) {
        this.repository=repository; this.json=json; this.clock=clock; this.rules=rules;
    }
    public record Reply(int status, JsonNode body) {}
    public JsonNode room(long id, boolean v2) { return roomReply(requireRoom(id,v2,false),v2); }
    public JsonNode rooms() {
        var result=json.createArrayNode(); repository.rooms().forEach(r -> result.add(roomReply(r,true))); return result;
    }
    public JsonNode seats(long room, boolean v2) {
        requireRoom(room,v2,false);
        var result=json.createArrayNode(); repository.seats(room).forEach(s -> result.add(seatReply(s,v2))); return result;
    }
    private SpaceManagementRepository.RoomRow requireRoom(long id, boolean v2, boolean lock) {
        var r=repository.room(id,lock);
        if (!v2 && !r.v1Visible()) throw new SpaceData.Missing("教室");
        return r;
    }
    private ObjectNode roomReply(SpaceManagementRepository.RoomRow r, boolean v2) {
        var out=json.createObjectNode().put("roomId",r.id()).put("name",r.name()).put("location",r.location())
                .put("capacity",r.capacity()).put("active",r.active()).put("visibility",r.visibility());
        out.set("departmentId",json.valueToTree(r.department())); out.set("floor",json.valueToTree(r.floor()));
        if(v2) out.put("roomType",r.roomType()); return out;
    }
    private ObjectNode seatReply(SpaceManagementRepository.SeatRow s, boolean v2) {
        var out=json.createObjectNode().put("seatId",s.id()).put("roomId",s.room())
                .put("powerSocketType",s.socket()).put("active",s.active());
        out.set("seatNo",json.valueToTree(v2?s.globalNumber():s.localNumber()));
        if(v2) out.put("legacySeatNo",s.localNumber()); return out;
    }
    @Transactional
    public Reply write(long actor, String operation, long resource, String key, JsonNode body, boolean v2, String trace) {
        if(actor<=0) throw new AvailabilityFailure.InvalidActor();
        if(key==null || key.isBlank() || key.length()>128) throw new AvailabilityFailure.Invalid();
        String op=operation+(v2?"_V2":"");
        String hash=hash(op+":"+resource+":"+canonical(body));
        repository.lockKey(actor,op,key);
        var receipt=repository.receipt(actor,op,key);
        if(receipt.isPresent()) {
            var r=receipt.get();
            if(!r.hash().equals(hash)) throw new AvailabilityFailure.KeyConflict();
            try { return new Reply(r.status(),r.response()==null?null:json.readTree(r.response())); }
            catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
        }
        var now=clock.instant(); JsonNode before=null, after; long roomId=resource; int status=200;
        try {
            if(operation.equals("SEAT_DELETE")) {
                if(body!=null) throw new AvailabilityFailure.Invalid();
                var s=repository.seat(resource); roomId=s.room(); requireRoom(roomId,true,true);
                // Re-read after the common room lock: another writer may have retired the seat.
                s=repository.seat(resource); before=seatReply(s,true);
                repository.deleteSeat(resource,now); after=null; status=204;
            } else if(operation.equals("SEAT_UPDATE")) {
                var s=repository.seat(resource); roomId=s.room(); requireRoom(roomId,v2,true);
                s=repository.seat(resource); before=seatReply(s,v2);
                var number=seatInput(body,true,v2);
                if(v2 && !number.equals(s.globalNumber())) repository.reserveNumber(s.id(),number,now);
                repository.updateSeat(resource,number,body.path("powerSocketType").textValue(),body.path("active").booleanValue(),v2,now);
                after=seatReply(repository.seat(resource),v2);
            } else if(operation.equals("SEAT_BATCH_CREATE")) {
                requireRoom(roomId,v2,true);
                if(!body.isObject() || body.size()!=1 || !body.path("seats").isArray() || body.path("seats").isEmpty())
                    throw new AvailabilityFailure.Invalid();
                var numbers=new HashSet<String>(); var items=json.createArrayNode();
                for(var item:body.path("seats")) {
                    String number=seatInput(item,false,v2);
                    if(!numbers.add(number)) throw new ManagementFailure(409,"SEAT_NO_DUPLICATED");
                    long seat=repository.createSeat(roomId,number,item.path("powerSocketType").textValue(),now);
                    if(v2) {
                        repository.reserveNumber(seat,number,now);
                        repository.updateSeat(seat,number,item.path("powerSocketType").textValue(),true,true,now);
                    }
                    items.add(seatReply(repository.seat(seat),v2));
                }
                after=items; status=201;
            } else {
                SpaceManagementRepository.RoomRow previous=operation.equals("ROOM_CREATE")?null:requireRoom(roomId,v2,true);
                if(previous!=null) before=roomReply(previous,v2);
                if(before!=null && (operation.equals("ROOM_UPDATE") || operation.equals("ROOM_DELETE")))
                    ((ObjectNode)before).set("openingRules",rules.getObject().configuration(roomId));
                switch(operation) {
                    case "ROOM_CREATE", "ROOM_UPDATE" -> {
                        if(!body.isObject()) throw new AvailabilityFailure.Invalid();
                        var input=body.deepCopy();
                        String type=null;
                        if(v2 && body.has("roomType")) {
                            var value=((ObjectNode)input).remove("roomType");
                            if(!value.isTextual() || !value.textValue().matches("[A-Z][A-Z0-9_]{0,39}"))
                                throw new AvailabilityFailure.Invalid();
                            type=value.textValue();
                        }
                        boolean school=v2 && body.has("departmentId") && body.get("departmentId").isNull();
                        if(school) ((ObjectNode)input).put("departmentId",1);
                        if(previous!=null) {
                            if(!input.has("floor")) ((ObjectNode)input).set("floor",json.valueToTree(previous.floor()));
                            if(!input.has("visibility")) ((ObjectNode)input).put("visibility",previous.visibility());
                        }
                        var c=RoomCreation.parse(input);
                        if(school && !c.visibility().equals("CAMPUS")) throw new AvailabilityFailure.Invalid();
                        if(school && previous!=null && previous.v1Visible()) throw new ManagementFailure(409,"CONFLICT");
                        Long department=school?null:c.departmentId();
                        if(previous==null) { roomId=repository.create(c,department,now); status=201; }
                        else repository.update(roomId,c,department,now);
                        if(type!=null) repository.roomType(roomId,type);
                        repository.replaceRules(roomId,c,body.has("weeklyOpenWindows"),body.has("openWindowExceptions"),now);
                        after=roomReply(repository.room(roomId,false),v2);
                    }
                    case "ROOM_DELETE" -> {
                        if(repository.hasActiveSeats(roomId)) throw new ManagementFailure(409,"ROOM_HAS_ACTIVE_SEATS");
                        repository.delete(roomId,now); after=null; status=204;
                    }
                    case "ROOM_AVAILABILITY" -> {
                        if(!body.isObject() || body.size()!=2 || !body.path("active").isBoolean()
                                || !body.path("reason").isTextual() || body.path("reason").textValue().isBlank())
                            throw new AvailabilityFailure.Invalid();
                        repository.availability(roomId,body.path("active").booleanValue(),now);
                        after=roomReply(repository.room(roomId,false),v2);
                    }
                    default -> throw new IllegalArgumentException("Unknown operation");
                }
            }
        } catch(DuplicateKeyException e) { throw new ManagementFailure(409,"SEAT_NO_DUPLICATED"); }
        UUID eventId=UUID.randomUUID();
        var event=json.createObjectNode().put("eventId",eventId.toString()).put("service","d-space").put("actorId",actor)
                .put("actorType","USER").put("action",operation).put("resourceType",operation.startsWith("SEAT")?"SEAT":"ROOM")
                .put("resourceId",Long.toString(operation.equals("SEAT_UPDATE") || operation.equals("SEAT_DELETE")?resource:roomId))
                .put("occurredAt",now.toString()).put("requestId",trace);
        if(before!=null) event.set("before",before);
        // Audit accepts objects; batch details are wrapped without changing the response.
        if(after!=null) { if(after.isArray()) event.putObject("after").set("seats",after); else event.set("after",after.deepCopy()); }
        if(operation.equals("ROOM_UPDATE") || operation.equals("ROOM_CREATE"))
            ((ObjectNode)event.get("after")).set("openingRules",rules.getObject().configuration(roomId));
        if(operation.equals("ROOM_AVAILABILITY")) ((ObjectNode)event.get("after")).set("reason",body.get("reason"));
        repository.save(actor,op,key,roomId,hash,status,after,eventId,event,now);
        return new Reply(status,after);
    }
    private String seatInput(JsonNode body, boolean update, boolean global) {
        if(!body.isObject() || body.size()!=(update?3:2) || !body.path("seatNo").isTextual()
                || !body.path("powerSocketType").isTextual() || (update && !body.path("active").isBoolean()))
            throw new AvailabilityFailure.Invalid();
        String number=body.path("seatNo").textValue(), socket=body.path("powerSocketType").textValue();
        if(number.isBlank() || number.codePointCount(0,number.length())>64 || !Set.of("FIXED","RAIL","NONE").contains(socket)
                || (global && !number.equals(number.strip()))) throw new AvailabilityFailure.Invalid();
        return number;
    }
    private String canonical(JsonNode value) {
        if(value==null) return "null";
        if(value.isObject()) {
            var out=json.createObjectNode(); var names=new TreeSet<String>(); value.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> { try { out.set(name,json.readTree(canonical(value.get(name)))); }
                catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); } }); return out.toString();
        }
        if(value.isArray()) {
            var out=json.createArrayNode(); value.forEach(item -> {
                try { out.add(json.readTree(canonical(item))); }
                catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); } }); return out.toString();
        }
        return value.toString();
    }
    private String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
