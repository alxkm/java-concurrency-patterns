package org.alxkm.patterns.atomics;

import org.alxkm.patterns.atomics.AtomicReferenceArrayExample.AtomicSeats;
import org.alxkm.patterns.atomics.AtomicReferenceArrayExample.Booking;
import org.alxkm.patterns.atomics.AtomicReferenceArrayExample.Seats;
import org.alxkm.patterns.atomics.AtomicReferenceArrayExample.VolatileArraySeats;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the seat booking example. The double booking is forced, not hoped for: the second booking
 * runs at the exact point between the first one's check and its write.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class AtomicReferenceArrayExampleTest {

    /**
     * The failure itself: both are told they have the seat, and Alice's write replaced Bob's. If this
     * ever comes out with one confirmation, the example no longer shows the problem.
     */
    @Test
    void aVolatileArrayConfirmsOneSeatTwice() {
        assertEquals("confirmed [bob, alice], seat held by alice",
                AtomicReferenceArrayExample.aliceAndBobAtOnce(new VolatileArraySeats(1)));
    }

    @Test
    void compareAndSetLetsOnlyOneOfThemHaveIt() {
        assertEquals("confirmed [bob], seat held by bob",
                AtomicReferenceArrayExample.aliceAndBobAtOnce(new AtomicSeats(1)));
    }

    /** A booking of another seat in the gap changes nothing: each element has its own compare-and-set. */
    @Test
    void seatsAreIndependent() {
        Seats seats = new AtomicSeats(2);

        Booking alice = seats.book(0, "alice", () -> seats.book(1, "bob"));

        assertNotNull(alice);
        assertSame(alice, seats.holder(0));
        assertEquals("bob", seats.holder(1).who());
    }

    @Test
    void aTakenSeatIsRefused() {
        Seats seats = new AtomicSeats(1);
        Booking alice = seats.book(0, "alice");

        assertNull(seats.book(0, "bob"));
        assertSame(alice, seats.holder(0));
    }

    /**
     * Alice books, cancels and books again. A late cancel holding her first booking must not free the
     * seat: the two bookings are equal, but compareAndSet compares references, and the seat holds the
     * second one.
     */
    @Test
    void aLateCancelDoesNotFreeANewerEqualBooking() {
        Seats seats = new AtomicSeats(1);
        Booking first = seats.book(0, "alice");
        assertTrue(seats.cancel(0, first));
        Booking second = seats.book(0, "alice");

        assertEquals(first, second, "equal records");
        assertNotSame(first, second);
        assertFalse(seats.cancel(0, first), "the first booking no longer holds the seat");
        assertSame(second, seats.holder(0));
    }

    /** The JDK behaviour the cancel rests on, on its own: an equal but different object does not match. */
    @Test
    void compareAndSetComparesReferencesNotEquals() {
        AtomicReferenceArray<Booking> array = new AtomicReferenceArray<>(1);
        array.set(0, new Booking("alice"));

        assertFalse(array.compareAndSet(0, new Booking("alice"), null));
        assertNotNull(array.get(0));
    }

    /**
     * Real threads, no forcing: eight threads try to book every seat. Each seat goes to exactly one of
     * them, and that one was told so; nobody else was.
     */
    @Test
    void underContentionEverySeatIsConfirmedOnce() throws Exception {
        int count = 2_000;
        Seats seats = new AtomicSeats(count);
        AtomicInteger next = new AtomicInteger();

        List<Booking[]> confirmedPerThread = Concurrently.collect(8, () -> {
            String who = "thread-" + next.getAndIncrement();
            Booking[] confirmed = new Booking[count];
            for (int seat = 0; seat < count; seat++) {
                confirmed[seat] = seats.book(seat, who);
            }
            return confirmed;
        });

        for (int seat = 0; seat < count; seat++) {
            int confirmations = 0;
            for (Booking[] confirmed : confirmedPerThread) {
                if (confirmed[seat] != null) {
                    confirmations++;
                    assertSame(confirmed[seat], seats.holder(seat), "seat " + seat + " is held by the one confirmed");
                }
            }
            assertEquals(1, confirmations, "seat " + seat);
        }
    }

    @Test
    void mainRuns() {
        AtomicReferenceArrayExample.main(new String[0]);
    }
}
