package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.OpenWindow;
import com.fudan.csp.m1seat.domain.RoomMetrics;
import com.fudan.csp.m1seat.domain.SeatSearchCriteria;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.RoomStatisticsRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class RoomStatisticsService {
    public record Report(String version, String timezone, LocalDate from, LocalDate to, List<RoomMetrics> rooms) {}
    private record Schedule(long id, Set<Long> seats, List<OpenWindow> windows) {}

    private final DspaceSearchClient space;
    private final RoomStatisticsRepository repository;

    public RoomStatisticsService(DspaceSearchClient space, RoomStatisticsRepository repository) {
        this.space = space;
        this.repository = repository;
    }

    public Report report(LocalDate from, LocalDate to, Long roomId, Jwt jwt, String trace) {
        Object claim = jwt.getClaims().get("permissions");
        if (!(claim instanceof Collection<?> permissions) || !permissions.contains("STATISTICS_READ")) {
            throw new SearchFailure(403, "FORBIDDEN_MISSING_PERMISSION", "缺少运营统计查询权限");
        }
        if (from == null || to == null || !from.isBefore(to) || (roomId != null && roomId < 1)) {
            throw new IllegalArgumentException("非法统计日期或教室编号");
        }
        var start = from.atStartOfDay(RoomMetrics.ZONE).toInstant();
        var end = to.atStartOfDay(RoomMetrics.ZONE).toInstant();
        var rooms = roomId == null ? space.rooms(jwt, trace) : List.of(space.room(roomId, jwt, trace));
        List<Schedule> schedules = new ArrayList<>();
        for (var room : rooms) {
            Set<Long> seats = room.active()
                    ? space.seats(room.id(), jwt, trace).stream().filter(DspaceSearchClient.Seat::active)
                            .map(DspaceSearchClient.Seat::id).collect(Collectors.toUnmodifiableSet())
                    : Set.of();
            var windows = seats.isEmpty() ? List.<OpenWindow>of()
                    : space.windows(new SeatSearchCriteria(room.id(), start, end, null, null, null), jwt, trace);
            schedules.add(new Schedule(room.id(), seats, windows));
        }

        // Read all business counts in one database snapshot after completing upstream HTTP.
        var facts = repository.facts(schedules.stream().map(Schedule::id).toList(), start, end);
        List<RoomMetrics> metrics = new ArrayList<>();
        for (var schedule : schedules) {
            var data = facts.get(schedule.id());
            metrics.add(RoomMetrics.calculate(schedule.id(), schedule.seats(), schedule.windows(),
                    data.reservations(), data.completed(), data.violations()));
        }
        return new Report("v1", RoomMetrics.ZONE.getId(), from, to, List.copyOf(metrics));
    }
}
