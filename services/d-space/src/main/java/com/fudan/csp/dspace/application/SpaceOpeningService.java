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
    public SpaceOpeningService(SpaceQueryService rooms, OpenWindowRepository repository) {
        this.rooms = rooms; this.repository = repository;
    }
    public Day windows(long room, LocalDate date) {
        rooms.room(room);
        var exception = repository.exception(room, date);
        // The existence of an exception overrides weekly rules even with no child windows.
        var minutes = exception.isPresent() ? repository.exceptionWindows(exception.get().id())
                : repository.weeklyWindows(room, date);
        var windows = minutes.stream().map(w -> new Window(time(w.start()), time(w.end()))).toList();
        return new Day(room, date, !windows.isEmpty(), windows, exception.map(e -> e.reason()).orElse(null));
    }
    private static String time(int minute) { return String.format(Locale.ROOT, "%02d:%02d", minute/60, minute%60); }
}
