package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.PowerSocketType;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import com.fudan.csp.m1seat.infrastructure.BookingConfigClient;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.ReservationHistoryRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class ReservationHistoryService {
    public record MaintenanceCancellation(String reason, boolean noViolation, Instant cancelledAt) {}
    public record Reservation(long reservationId, long seatId, long roomId, String roomName, String seatNo,
                              PowerSocketType powerSocketType, Instant timeFrom, Instant timeTo, String status,
                              Instant checkinDeadline, Instant checkedInAt,
                              @JsonInclude(JsonInclude.Include.NON_NULL)
                              MaintenanceCancellation maintenanceCancellation) {}
    public record Page(List<Reservation> items, int page, int size, long total) {}

    private final ReservationHistoryRepository repository;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;

    public ReservationHistoryService(ReservationHistoryRepository repository, DspaceSearchClient space,
                                     BookingConfigClient config) {
        this.repository = repository;
        this.space = space;
        this.config = config;
    }

    public Page list(Long requestedUser, Instant from, Instant to, int page, int size, Jwt jwt, String trace) {
        long user = ReservationCreationService.bookingUser(jwt);
        if ((requestedUser != null && requestedUser < 1) || page < 0 || size < 1 || size > 100
                || (from == null) != (to == null) || (from != null && !from.isBefore(to))) {
            throw new IllegalArgumentException("非法预约历史筛选参数");
        }
        if (requestedUser != null && requestedUser != user) {
            throw new SearchFailure(403, "FORBIDDEN_MISSING_PERMISSION", "只能查询本人的预约");
        }
        var result = repository.list(user, from, to, page, size);
        return new Page(views(result.rows(), jwt, trace), page, size, result.total());
    }

    public Reservation detail(long id, Jwt jwt, String trace) {
        long user = ReservationCreationService.bookingUser(jwt);
        if (id < 1) {
            throw new IllegalArgumentException("非法预约编号");
        }
        var row = repository.detail(user, id)
                .orElseThrow(() -> new SearchFailure(404, "RESOURCE_NOT_FOUND", "预约不存在"));
        return views(List.of(row), jwt, trace).get(0);
    }

    private List<Reservation> views(List<ReservationHistoryRepository.Row> rows, Jwt jwt, String trace) {
        // 本地只读事务结束后解析遗留展示字段，不改写历史回执。
        Map<Long, DspaceSearchClient.Room> rooms = new HashMap<>();
        Map<Long, DspaceSearchClient.LocatedSeat> seats = new HashMap<>();
        Integer legacyWindow = null;
        List<Reservation> result = new ArrayList<>();
        for (var row : rows) {
            ReservationCreated snapshot = row.snapshot();
            var cancellation = row.maintenanceReason() == null || row.maintenanceCancelledAt() == null ? null
                    : new MaintenanceCancellation(row.maintenanceReason(), true, row.maintenanceCancelledAt());
            if (snapshot == null) {
                var seat = legacySeat(seats, row, jwt, trace);
                var room = legacyRoom(rooms, row, jwt, trace);
                if (legacyWindow == null) {
                    legacyWindow = config.positiveInteger("m1.checkin.window-minutes", jwt, trace);
                }
                result.add(new Reservation(row.id(), row.seat(), row.room(), room.name(), seat.number(),
                        seat.socket(), row.from(), row.to(), row.status(),
                        earlier(row.from().plusSeconds(legacyWindow * 60L), row.to()), row.checkedInAt(), cancellation));
            } else {
                result.add(new Reservation(row.id(), row.seat(), row.room(), snapshot.roomName(), snapshot.seatNo(),
                        snapshot.powerSocketType(), row.from(), row.to(), row.status(),
                        earlier(snapshot.checkinDeadline(), row.to()), row.checkedInAt(), cancellation));
            }
        }
        return List.copyOf(result);
    }

    private static Instant earlier(Instant deadline, Instant end) {
        return deadline.isBefore(end) ? deadline : end;
    }

    private DspaceSearchClient.Seat legacySeat(Map<Long, DspaceSearchClient.LocatedSeat> seats,
                                              ReservationHistoryRepository.Row row, Jwt jwt, String trace) {
        try {
            var located = seats.computeIfAbsent(row.seat(), id -> space.seat(id, jwt, trace));
            if (located.roomId() != row.room()) {
                throw SearchFailure.upstream();
            }
            return located.seat();
        } catch (SearchFailure e) {
            if (e.status() == 404) throw SearchFailure.upstream();
            throw e;
        }
    }

    private DspaceSearchClient.Room legacyRoom(Map<Long, DspaceSearchClient.Room> rooms,
                                              ReservationHistoryRepository.Row row, Jwt jwt, String trace) {
        try {
            return rooms.computeIfAbsent(row.room(), id -> space.room(id, jwt, trace));
        } catch (SearchFailure e) {
            if (e.status() == 404) throw SearchFailure.upstream();
            throw e;
        }
    }
}
