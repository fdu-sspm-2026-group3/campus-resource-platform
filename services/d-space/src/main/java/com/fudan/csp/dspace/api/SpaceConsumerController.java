package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dspace.application.*;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/d/space/v2/consumer")
public class SpaceConsumerController {
    private final SpaceConsumerService service;
    private final SpaceOpeningService opening;
    public SpaceConsumerController(SpaceConsumerService service, SpaceOpeningService opening) {
        this.service=service; this.opening=opening;
    }
    @GetMapping("/rooms") public JsonNode rooms(@RequestParam(required=false) Long departmentId,
            @RequestParam(required=false) String visibility, @RequestParam(required=false) Boolean active) {
        return service.rooms(departmentId,visibility,active);
    }
    @GetMapping("/rooms/{room}") public JsonNode room(@PathVariable @Min(1) long room) { return service.room(room); }
    @GetMapping("/rooms/{room}/seats") public JsonNode seats(@PathVariable @Min(1) long room,
            @RequestParam(required=false) String powerSocketType, @RequestParam(required=false) Boolean active) {
        return service.seats(room,powerSocketType,active);
    }
    @GetMapping("/seats/{seat}") public JsonNode seat(@PathVariable @Min(1) long seat) { return service.seat(seat); }
    @GetMapping("/seats") public JsonNode bulk(@RequestParam List<Long> seatIds) { return service.bulk(seatIds); }
    @GetMapping("/rooms/{room}/open-windows") public SpaceOpeningService.Day windows(@PathVariable @Min(1) long room,
            @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate date) {
        return opening.consumerWindows(room,date);
    }
}
