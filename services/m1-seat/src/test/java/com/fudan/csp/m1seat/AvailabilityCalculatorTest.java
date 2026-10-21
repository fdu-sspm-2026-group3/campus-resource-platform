package com.fudan.csp.m1seat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fudan.csp.m1seat.domain.AvailabilityCalculator;
import com.fudan.csp.m1seat.domain.AvailabilityContext;
import com.fudan.csp.m1seat.domain.AvailabilityDecision;
import com.fudan.csp.m1seat.domain.OpenWindow;
import com.fudan.csp.m1seat.domain.ReservationWindow;
import com.fudan.csp.m1seat.domain.RoomBlockWindow;
import com.fudan.csp.m1seat.domain.SeatSnapshot;
import com.fudan.csp.m1seat.domain.RoomSnapshot;

/**
 * G1-12 red tests for REQ-M1-004.
 *
 * <p>The domain types and {@code AvailabilityCalculator} are intentionally
 * introduced by G1-13. These tests describe the single M1 availability
 * decision and must fail before that implementation exists.</p>
 */
class AvailabilityCalculatorTest {

    private static final Instant FROM = Instant.parse("2026-10-21T01:00:00Z");
    private static final Instant TO = Instant.parse("2026-10-21T03:00:00Z");

    @Test
    void req_m1_004_activeSeatAndRoomInsideOpenWindowAreBookable() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, true),
                new RoomSnapshot(7L, true),
                List.of(new OpenWindow(FROM, TO)),
                List.of(),
                List.of()));

        assertThat(decision.bookable()).isTrue();
    }

    @Test
    void req_m1_004_inactiveSeatIsRejectedAsSeatNotAvailable() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, false),
                new RoomSnapshot(7L, true),
                List.of(new OpenWindow(FROM, TO)),
                List.of(),
                List.of()));

        assertThat(decision.errorCode()).isEqualTo("SEAT_NOT_AVAILABLE");
    }

    @Test
    void req_m1_004_inactiveRoomIsRejectedAsSeatNotAvailable() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, true),
                new RoomSnapshot(7L, false),
                List.of(new OpenWindow(FROM, TO)),
                List.of(),
                List.of()));

        assertThat(decision.errorCode()).isEqualTo("SEAT_NOT_AVAILABLE");
    }

    @Test
    void req_m1_004_requestOutsideOpenWindowIsRejected() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, true),
                new RoomSnapshot(7L, true),
                List.of(new OpenWindow(FROM.plusSeconds(3600), TO.plusSeconds(3600))),
                List.of(),
                List.of()));

        assertThat(decision.errorCode()).isEqualTo("SEAT_OUT_OF_OPEN_WINDOW");
    }

    @Test
    void req_m1_004_overlappingRoomBlockIsRejectedWithBlockSource() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, true),
                new RoomSnapshot(7L, true),
                List.of(new OpenWindow(FROM, TO)),
                List.of(new RoomBlockWindow("M3_MAINTENANCE", "5521", FROM.plusSeconds(1800), TO)),
                List.of()));

        assertThat(decision.errorCode()).isEqualTo("SEAT_BLOCKED_BY_ROOM");
        assertThat(decision.details()).containsEntry("blockSource", "M3_MAINTENANCE")
                .containsEntry("sourceRef", "5521");
    }

    @Test
    void req_m1_004_overlappingActiveReservationIsRejected() {
        AvailabilityDecision decision = calculator().evaluate(context(
                new SeatSnapshot(10231L, true),
                new RoomSnapshot(7L, true),
                List.of(new OpenWindow(FROM, TO)),
                List.of(),
                List.of(new ReservationWindow("RESERVED", FROM.plusSeconds(1800), TO))));

        assertThat(decision.errorCode()).isEqualTo("SEAT_ALREADY_TAKEN");
    }

    private AvailabilityCalculator calculator() {
        return new AvailabilityCalculator();
    }

    private AvailabilityContext context(
            SeatSnapshot seat,
            RoomSnapshot room,
            List<OpenWindow> openWindows,
            List<RoomBlockWindow> roomBlocks,
            List<ReservationWindow> reservations) {
        return new AvailabilityContext(seat, room, FROM, TO, openWindows, roomBlocks, reservations);
    }
}
