package com.fudan.csp.m1seat.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.application.RoomBlockService;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.*;
import com.fudan.csp.m1seat.domain.RoomBlockList;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class RoomBlockController {
    public record BlockRequest(@NotNull @Positive Long roomId,@NotNull @Pattern(regexp="WHOLE_ROOM") String scope,
            @JsonProperty(required=true) Instant timeFrom,@JsonProperty(required=true) Instant timeTo,
            @NotNull Source source,@NotBlank @Size(max=64) String sourceRef,@NotBlank @Size(max=255) String reason,
            @NotNull @Positive Long requestedBy) {}
    public record ReleaseRequest(@NotNull Source source,@NotBlank @Size(max=64) String sourceRef,
            @NotBlank @Size(max=255) String reason) {}
    private final RoomBlockService service;
    public RoomBlockController(RoomBlockService service) { this.service=service; }

    @GetMapping("/api/m1/v1/room-blocks")
    public RoomBlockList list(@RequestParam("roomId") long roomId,
            @RequestParam(value = "status", required = false) RoomBlockList.Status status,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestHeader(value = "X-Caller-Service", required = false) String caller,
            @AuthenticationPrincipal Jwt jwt) {
        return service.list(roomId, status, page, size, caller, jwt);
    }

    @GetMapping("/api/m1/v2/room-blocks/maintenance-impact")
    public RoomBlockService.MaintenanceImpact impact(@RequestParam("roomId") long roomId,
            @RequestHeader(value = "X-Caller-Service", required = false) String caller,
            @AuthenticationPrincipal Jwt jwt) {
        return service.maintenanceImpact(roomId, caller, jwt);
    }

    @PostMapping("/api/m1/v1/room-blocks:release")
    public JsonNode release(@Valid @RequestBody ReleaseRequest q,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="X-Caller-Service",required=false) String caller,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest r) {
        return service.release(new Release(q.source(),q.sourceRef(),q.reason()),key,caller,jwt,(String)r.getAttribute("traceId"));
    }
    @PostMapping("/api/m1/v2/room-blocks:block")
    public JsonNode maintenance(@Valid @RequestBody BlockRequest q,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="X-Caller-Service",required=false) String caller,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest r) {
        return service.blockMaintenance(new Block(q.roomId(),q.timeFrom(),q.timeTo(),q.source(),q.sourceRef(),q.reason(),q.requestedBy()),
                key,caller,jwt,(String)r.getAttribute("traceId"));
    }
    @PostMapping("/api/m1/v1/room-blocks:block")
    public JsonNode block(@Valid @RequestBody BlockRequest q,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="X-Caller-Service",required=false) String caller,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest r) {
        return service.block(new Block(q.roomId(),q.timeFrom(),q.timeTo(),q.source(),q.sourceRef(),q.reason(),q.requestedBy()),
                key,caller,jwt,(String)r.getAttribute("traceId"));
    }
}
