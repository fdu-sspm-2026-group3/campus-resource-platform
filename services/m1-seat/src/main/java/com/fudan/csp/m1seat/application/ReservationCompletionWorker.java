package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.infrastructure.CheckinRepository;
import com.fudan.csp.m1seat.infrastructure.ReservationCompletionRepository;
import com.fudan.csp.m1seat.infrastructure.ReservationCreationRepository;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Completion depends only on persisted check-in facts, not on the current upstream configuration. */
@Component
public class ReservationCompletionWorker {
    private final ReservationCompletionRepository completion;
    private final CheckinRepository bookings;
    private final ReservationCreationRepository rooms;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate transactions;
    public ReservationCompletionWorker(ReservationCompletionRepository completion,CheckinRepository bookings,
            ReservationCreationRepository rooms,JdbcTemplate jdbc,Clock clock,PlatformTransactionManager manager) {
        this.completion=completion; this.bookings=bookings; this.rooms=rooms; this.jdbc=jdbc; this.clock=clock;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(15);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public void runOnce() {
        for(var candidate:completion.candidates(clock.instant())) {
            if(Thread.currentThread().isInterrupted()) break;
            transactions.executeWithoutResult(status->{
                jdbc.execute("SET LOCAL lock_timeout='5s'");
                rooms.lockRoom(candidate.room());
                var current=bookings.booking(candidate.id());
                if(current.isEmpty()) return;
                var booking=current.get(); var now=clock.instant();
                // Recheck precise Instant after locking: JDBC/PG timestamp rounding must not complete early.
                if(booking.status().equals("CHECKED_IN") && booking.checkedIn()!=null
                        && !now.isBefore(booking.to())) completion.complete(booking,now);
            });
        }
    }
}
