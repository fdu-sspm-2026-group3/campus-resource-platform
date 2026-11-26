package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.dspace.infrastructure.OpenWindowRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class SpaceOpeningService {
    public record Window(String from, String to) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Day(long roomId, LocalDate date, boolean available, List<Window> windows, String exceptionReason) {}
    private final SpaceQueryService rooms;
    private final OpenWindowRepository repository;
    private final com.fudan.csp.dspace.infrastructure.SpaceManagementRepository management;
    public SpaceOpeningService(SpaceQueryService rooms, OpenWindowRepository repository,
            com.fudan.csp.dspace.infrastructure.SpaceManagementRepository management) {
        this.rooms = rooms; this.repository = repository; this.management=management;
    }
    public Day windows(long room, LocalDate date) {
        rooms.room(room);
        return resolve(room,date);
    }
    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Day consumerWindows(long room, LocalDate date) {
        management.room(room,false);
        return resolve(room,date);
    }
    private Day resolve(long room, LocalDate date) {
        var exception = repository.exception(room, date);
        // The existence of an exception overrides weekly rules even with no child windows.
        var minutes = exception.isPresent() ? repository.exceptionWindows(exception.get().id())
                : repository.weeklyWindows(room, date);
        var windows = minutes.stream().map(w -> new Window(time(w.start()), time(w.end()))).toList();
        return new Day(room, date, !windows.isEmpty(), windows, exception.map(e -> e.reason()).orElse(null));
    }
    private static String time(int minute) { return String.format(Locale.ROOT, "%02d:%02d", minute/60, minute%60); }
}
