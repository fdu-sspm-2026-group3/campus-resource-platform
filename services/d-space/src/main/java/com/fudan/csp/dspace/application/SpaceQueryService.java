package com.fudan.csp.dspace.application;

import com.fudan.csp.dspace.domain.SpaceData.*;
import com.fudan.csp.dspace.infrastructure.SpaceQueryRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class SpaceQueryService {
    private final SpaceQueryRepository repository;
    public SpaceQueryService(SpaceQueryRepository repository) { this.repository = repository; }
    public List<Room> rooms(Long department, Boolean active) { return repository.rooms(department, active); }
    public Room room(long id) { return repository.room(id).orElseThrow(() -> new Missing("房间")); }
    public List<Seat> seats(long roomId, PowerSocketType socket, Boolean active) {
        room(roomId);
        return repository.seats(roomId, socket, active);
    }
    public Seat seat(long id) { return repository.seat(id).orElseThrow(() -> new Missing("座位")); }
}
