package com.fudan.csp.dspace.api;

import com.fudan.csp.dspace.application.SpaceQueryService;
import com.fudan.csp.dspace.domain.SpaceData.PowerSocketType;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/d/space/v1")
public class SpaceQueryController {
    private final SpaceQueryService service;
    private final com.fudan.csp.dspace.application.SpaceOpeningService opening;
    public SpaceQueryController(SpaceQueryService service,
            com.fudan.csp.dspace.application.SpaceOpeningService opening) { this.service = service; this.opening = opening; }

    @GetMapping("/rooms/{roomId}/open-windows")
    public com.fudan.csp.dspace.application.SpaceOpeningService.Day windows(@PathVariable @Min(1) long roomId,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
            java.time.LocalDate date) { return opening.windows(roomId, date); }

    @GetMapping("/rooms")
    public List<SpaceQueryResponse.Room> rooms(@RequestParam(required = false) Long departmentId,
            @RequestParam(required = false) Boolean active) {
        return service.rooms(departmentId, active).stream().map(SpaceQueryResponse.Room::from).toList();
    }

    @GetMapping("/rooms/{roomId}")
    public SpaceQueryResponse.Room room(@PathVariable @Min(1) long roomId) {
        return SpaceQueryResponse.Room.from(service.room(roomId));
    }

    @GetMapping("/rooms/{roomId}/seats")
    public List<SpaceQueryResponse.Seat> seats(@PathVariable @Min(1) long roomId,
            @RequestParam(required = false) PowerSocketType powerSocketType,
            @RequestParam(required = false) Boolean active) {
        return service.seats(roomId, powerSocketType, active).stream().map(SpaceQueryResponse.Seat::from).toList();
    }

    @GetMapping("/seats/{seatId}")
    public SpaceQueryResponse.Seat seat(@PathVariable @Min(1) long seatId) {
        return SpaceQueryResponse.Seat.from(service.seat(seatId));
    }
}
