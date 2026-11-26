package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.infrastructure.CurrentStatisticsPermission;
import com.fudan.csp.m1seat.infrastructure.ResourceReservationRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class ResourceReservationService {
    public record Reservation(long reservationId, long roomId, long seatId, Instant timeFrom, Instant timeTo, String status) {}
    public record Page(List<Reservation> items, int page, int size, long total) {}
    private static final Set<String> STATUSES = Set.of("RESERVED", "CHECKED_IN", "COMPLETED", "VIOLATED", "CANCELLED");
    private final CurrentStatisticsPermission permission;
    private final ResourceReservationRepository repository;
    public ResourceReservationService(CurrentStatisticsPermission permission, ResourceReservationRepository repository) {
        this.permission = permission; this.repository = repository;
    }
    public Page list(LocalDate from, LocalDate to, Long room, Long seat, String status,
                     int page, int size, Jwt jwt, String trace) {
        permission.require(jwt, trace);
        if (from == null || to == null || !from.isBefore(to) || ChronoUnit.DAYS.between(from, to) > 31
                || room != null && room < 1 || seat != null && seat < 1
                || status != null && !STATUSES.contains(status) || page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("资源日程筛选无效");
        }
        var zone = ZoneId.of("Asia/Shanghai");
        var result = repository.list(from.atStartOfDay(zone).toInstant(), to.atStartOfDay(zone).toInstant(),
                room, seat, status, page, size);
        return new Page(result.items().stream().map(row -> new Reservation(row.reservationId(), row.roomId(),
                row.seatId(), row.timeFrom(), row.timeTo(), row.status())).toList(), page, size, result.total());
    }
}
