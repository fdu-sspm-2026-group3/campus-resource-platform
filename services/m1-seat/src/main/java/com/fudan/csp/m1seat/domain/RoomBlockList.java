package com.fudan.csp.m1seat.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.Source;
import java.time.Instant;
import java.util.List;

public record RoomBlockList(int page, int size, long total, List<Entry> items) {
    public enum Status { ACTIVE, RELEASED }

    public record Entry(long blockId, long roomId, Source source, String sourceRef,
                        @JsonInclude(JsonInclude.Include.ALWAYS) Instant timeFrom,
                        @JsonInclude(JsonInclude.Include.ALWAYS) Instant timeTo,
                        Status status, String reason, Instant createdAt, Instant releasedAt) {}
}
