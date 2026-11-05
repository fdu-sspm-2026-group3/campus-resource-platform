package com.fudan.csp.m1seat.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Explicit bounds prevent JDBC rounding from changing predicates over microsecond-precision columns. */
final class PostgresTimeBounds {
    private PostgresTimeBounds() {}
    static Timestamp floor(Instant value) { return Timestamp.from(value.truncatedTo(ChronoUnit.MICROS)); }
    static Timestamp ceiling(Instant value) {
        Instant floor=value.truncatedTo(ChronoUnit.MICROS);
        return Timestamp.from(floor.equals(value)?floor:floor.plusNanos(1000));
    }
}
