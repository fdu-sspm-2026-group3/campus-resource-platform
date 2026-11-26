package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dspace.application.SpaceManagementService;
import com.fudan.csp.dspace.application.SpaceRulesService;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/d/space")
public class SpaceManagementController {
    private final SpaceManagementService service;
    private final SpaceRulesService rules;
    public SpaceManagementController(SpaceManagementService service, SpaceRulesService rules) {
        this.service=service; this.rules=rules;
    }
    @GetMapping("/v2/rooms") public JsonNode rooms() { return service.rooms(); }
    @GetMapping("/v2/rooms/{room}") public JsonNode room(@PathVariable @Min(1) long room) { return service.room(room,true); }
    @GetMapping("/v2/rooms/{room}/seats") public JsonNode seats(@PathVariable @Min(1) long room) { return service.seats(room,true); }
    @GetMapping("/{version:v1|v2}/rooms/{room}/opening-rules")
    public JsonNode rules(@PathVariable String version, @PathVariable @Min(1) long room) { return rules.rules(room,version.equals("v2")); }
    @PostMapping("/v2/rooms")
    public ResponseEntity<JsonNode> create(@RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key,
            @RequestBody JsonNode body, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"ROOM_CREATE",0,key,body,true,request);
    }
    @PutMapping("/{version:v1|v2}/rooms/{room}")
    public ResponseEntity<JsonNode> update(@PathVariable String version, @PathVariable @Min(1) long room,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key, @RequestBody JsonNode body,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"ROOM_UPDATE",room,key,body,version.equals("v2"),request);
    }
    @DeleteMapping("/{version:v1|v2}/rooms/{room}")
    public ResponseEntity<JsonNode> delete(@PathVariable String version, @PathVariable @Min(1) long room,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"ROOM_DELETE",room,key,null,version.equals("v2"),request);
    }
    @PostMapping("/{version:v1|v2}/rooms/{room}/seats:batch")
    public ResponseEntity<JsonNode> batch(@PathVariable String version, @PathVariable @Min(1) long room,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key, @RequestBody JsonNode body,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"SEAT_BATCH_CREATE",room,key,body,version.equals("v2"),request);
    }
    @PutMapping("/{version:v1|v2}/seats/{seat}")
    public ResponseEntity<JsonNode> seat(@PathVariable String version, @PathVariable @Min(1) long seat,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key, @RequestBody JsonNode body,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"SEAT_UPDATE",seat,key,body,version.equals("v2"),request);
    }
    @DeleteMapping("/v2/seats/{seat}")
    public ResponseEntity<JsonNode> deleteSeat(@PathVariable @Min(1) long seat,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key,
            @RequestBody(required=false) JsonNode body,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"SEAT_DELETE",seat,key,body,true,request);
    }
    @PutMapping("/v2/rooms/{room}/availability")
    public ResponseEntity<JsonNode> active(@PathVariable @Min(1) long room,
            @RequestHeader("Idempotency-Key") @Size(min=1,max=128) String key, @RequestBody JsonNode body,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return write(jwt,"ROOM_AVAILABILITY",room,key,body,true,request);
    }
    private ResponseEntity<JsonNode> write(Jwt jwt,String operation,long resource,String key,JsonNode body,
            boolean v2,HttpServletRequest request) {
        long actor;
        try { actor=Long.parseLong(jwt.getSubject()); }
        catch(NumberFormatException e) { throw new AvailabilityFailure.InvalidActor(); }
        var reply=service.write(actor,operation,resource,key,body,v2,(String)request.getAttribute("traceId"));
        return ResponseEntity.status(reply.status()).body(reply.body());
    }
}
