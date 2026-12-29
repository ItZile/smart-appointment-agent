package com.itzile.demo2.booking.domain;

import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.Set;

import static com.itzile.demo2.booking.domain.AppointmentStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class AppointmentStatusTest {
    private final LocalDateTime start = LocalDateTime.of(2027, 1, 1, 9, 0);
    private final LocalDateTime deadline = start.minusMinutes(15);

    private Set<AppointmentStatus> targets(AppointmentStatus source, LocalDateTime now) {
        var states = EnumSet.allOf(AppointmentStatus.class);
        states.removeIf(s -> !source.canTransitionTo(s, now, deadline, start));
        return states;
    }

    @Test
    void deadlineBelongsToExpiry() {
        assertEquals(Set.of(CONFIRMED, CANCELLED), targets(PENDING, deadline.minusNanos(1_000_000)));
        assertEquals(Set.of(EXPIRED), targets(PENDING, deadline));
        assertEquals(Set.of(EXPIRED), targets(PENDING, deadline.plusSeconds(1)));
    }

    @Test
    void confirmedCannotExpireOrCancelAfterStart() {
        assertEquals(Set.of(CANCELLED), targets(CONFIRMED, deadline));
        assertEquals(Set.of(COMPLETED, NO_SHOW), targets(CONFIRMED, start));
    }

    @Test
    void terminalStatesCannotTransitionAgain() {
        for (var state : Set.of(COMPLETED, CANCELLED, EXPIRED, NO_SHOW)) {
            assertTrue(targets(state, deadline).isEmpty());
            assertTrue(targets(state, start).isEmpty());
        }
    }

    @Test
    void statusCodesAndStockAccounting() {
        var byCode = new AppointmentStatus[]{CONFIRMED, COMPLETED, CANCELLED, NO_SHOW, EXPIRED, PENDING};
        for (int i = 0; i < byCode.length; i++) {
            assertSame(byCode[i], AppointmentStatus.fromCode(i + 1));
            assertEquals(i != 2 && i != 4, byCode[i].occupiesSlot());
        }
        assertThrows(IllegalArgumentException.class, () -> AppointmentStatus.fromCode(7));
    }

    @Test
    void pendingRequiresDeadlineNoLaterThanStart() {
        assertThrows(IllegalArgumentException.class,
                () -> PENDING.canTransitionTo(CONFIRMED, deadline, null, start));
        assertThrows(IllegalArgumentException.class,
                () -> PENDING.canTransitionTo(CONFIRMED, deadline, start.plusSeconds(1), start));
        assertTrue(PENDING.canTransitionTo(EXPIRED, start, start, start));
    }
}
