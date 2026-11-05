package com.fudan.csp.m1seat.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

public record SeatStateHistory(long seatId,String seatNo,long roomId,List<Change> records) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Change(Instant occurredAt,String fromStatus,String toStatus,String source,
            String sourceRef,String reason,String operator) {}
}
