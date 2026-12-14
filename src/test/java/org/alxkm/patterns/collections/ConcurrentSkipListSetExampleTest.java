package org.alxkm.patterns.collections;

import org.alxkm.patterns.collections.ConcurrentSkipListSetExample.Race;
import org.alxkm.patterns.collections.ConcurrentSkipListSetExample.Timeout;
import org.alxkm.patterns.collections.ConcurrentSkipListSetExample.Timeouts;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout.ThreadMode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.alxkm.patterns.collections.ConcurrentSkipListSetExample.BY_DUE_TIME_ONLY;
import static org.alxkm.patterns.collections.ConcurrentSkipListSetExample.runInAnotherThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the pending timeouts. The broken take is driven through its hook: another thread takes or
 * cancels the timeout after first() and before remove(), so the double fire is certain, not a matter of
 * luck. The correct take is one call with no gap to step into, so it is tested under contention.
 */
@org.junit.jupiter.api.Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = ThreadMode.SEPARATE_THREAD)
class ConcurrentSkipListSetExampleTest {

    @Test
    void keepsTheTimeoutsSortedByDueTimeWhateverTheOrderOfScheduling() {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(300, "c");
        timeouts.schedule(100, "a");
        timeouts.schedule(200, "b");

        assertEquals("[a@100, b@200, c@300]", timeouts.pending().toString());
    }

    @Test
    void takesTheEarliestDueTimeoutAndNothingThatIsNotDue() {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(300, "c");
        timeouts.schedule(100, "a");
        timeouts.schedule(200, "b");

        assertEquals(Optional.empty(), timeouts.takeDue(50));
        assertEquals("a", name(timeouts.takeDue(250)));
        assertEquals("b", name(timeouts.takeDue(250)));
        assertEquals(Optional.empty(), timeouts.takeDue(250));
        assertEquals("c", name(timeouts.takeDue(300)));
        assertTrue(timeouts.pending().isEmpty());
    }

    @Test
    void aTimeoutIsDueAtItsDueTimeNotBefore() {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(100, "a");

        assertEquals(Optional.empty(), timeouts.takeDue(99));
        assertEquals("a", name(timeouts.takeDue(100)));
    }

    @Test
    void timeoutsDueAtTheSameTimeAreAllKeptAndFireInTheOrderTheyWereScheduled() {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(500, "x");
        timeouts.schedule(500, "y");
        timeouts.schedule(500, "z");

        assertEquals("[x@500, y@500, z@500]", timeouts.pending().toString());
        assertEquals("x", name(timeouts.takeDue(500)));
        assertEquals("y", name(timeouts.takeDue(500)));
        assertEquals("z", name(timeouts.takeDue(500)));
    }

    @Test
    void orderedByDueTimeOnlyASecondTimeoutAtTheSameTimeIsDropped() {
        Timeouts timeouts = new Timeouts(BY_DUE_TIME_ONLY);
        timeouts.schedule(500, "x");
        timeouts.schedule(500, "y");

        assertEquals("[x@500]", timeouts.pending().toString());
    }

    @Test
    void orderedByDueTimeOnlyCancellingTheDroppedTimeoutCancelsTheOther() {
        Timeouts timeouts = new Timeouts(BY_DUE_TIME_ONLY);
        timeouts.schedule(500, "x");
        Timeout y = timeouts.schedule(500, "y");

        assertTrue(timeouts.cancel(y), "the set found an equal timeout: x");
        assertTrue(timeouts.pending().isEmpty());
        assertEquals(Optional.empty(), timeouts.takeDue(500), "x never fires");
    }

    @Test
    void cancelWorksOnceAndOnlyBeforeTheTimeoutIsTaken() {
        Timeouts timeouts = new Timeouts();
        Timeout a = timeouts.schedule(100, "a");
        Timeout b = timeouts.schedule(200, "b");

        assertTrue(timeouts.cancel(a));
        assertFalse(timeouts.cancel(a), "already cancelled");
        assertEquals("b", name(timeouts.takeDue(1_000)), "a does not fire");
        assertFalse(timeouts.cancel(b), "already taken");
    }

    @Test
    void firstThenRemoveWorksWhenNobodyElseIsAround() {
        Timeouts timeouts = new Timeouts();
        assertEquals(Optional.empty(), timeouts.takeDueWithFirstThenRemove(100));
        timeouts.schedule(200, "b");
        timeouts.schedule(100, "a");

        assertEquals(Optional.empty(), timeouts.takeDueWithFirstThenRemove(99));
        assertEquals("a", name(timeouts.takeDueWithFirstThenRemove(100)));
        assertEquals("b", name(timeouts.takeDueWithFirstThenRemove(200)));
        assertTrue(timeouts.pending().isEmpty());
    }

    @Test
    void firstThenRemoveHandsTheSameTimeoutToTwoCallers() {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(100, "job");
        AtomicReference<Optional<Timeout>> other = new AtomicReference<>();

        Optional<Timeout> mine = timeouts.takeDueWithFirstThenRemove(100,
                () -> runInAnotherThread(() -> other.set(timeouts.takeDueWithFirstThenRemove(100))));

        assertEquals("job", name(other.get()));
        assertEquals("job", name(mine), "taken a second time");
    }

    @Test
    void firstThenRemoveTakesATimeoutWhoseCancelSucceeded() {
        Timeouts timeouts = new Timeouts();
        Timeout job = timeouts.schedule(100, "job");
        AtomicBoolean cancelled = new AtomicBoolean();

        Optional<Timeout> taken = timeouts.takeDueWithFirstThenRemove(100,
                () -> runInAnotherThread(() -> cancelled.set(timeouts.cancel(job))));

        assertTrue(cancelled.get(), "the cancel was told it worked");
        assertEquals("job", name(taken), "and the timeout fires anyway");
    }

    /**
     * Four threads take while another cancels every other timeout from the far end. However they meet,
     * every timeout is either taken once or cancelled, never both and never neither.
     */
    @RepeatedTest(5)
    void eachTimeoutIsTakenOnceOrCancelledNeverBoth() throws Exception {
        int count = 20_000;
        Race race = ConcurrentSkipListSetExample.race(count, 4, timeouts -> timeouts.takeDue(Long.MAX_VALUE));

        assertEquals(0, race.firedTwice(), race.toString());
        assertEquals(0, race.firedAfterCancel(), race.toString());
        assertEquals(0, race.lost(), race.toString());
        assertEquals(0, race.noSuchElement(), race.toString());
        assertEquals(count, race.fired() + race.cancelled(), race.toString());
    }

    /**
     * t0 to t3 are due at 0 to 3 and scheduled in that order, and the canceller, starting from the latest,
     * cancels t3 and t1. Once it is done, the one taker follows a script: the cancelled t3, t3 again, a
     * NoSuchElementException, then nothing. t0 and t2 are neither taken nor cancelled.
     */
    @Test
    void theRaceCountsWhatItSees() throws Exception {
        Timeout t3 = new Timeout(3, 4, "t3");
        Deque<Object> script = new ArrayDeque<>(List.of(t3, t3, new NoSuchElementException()));

        Race race = ConcurrentSkipListSetExample.race(4, 1, timeouts -> {
            waitUntilOnly(2, timeouts);
            Object next = script.poll();
            if (next instanceof NoSuchElementException e) {
                throw e;
            }
            return Optional.ofNullable((Timeout) next);
        });

        assertEquals(new Race(2, 2, 1, 1, 2, 1), race);
    }

    @Test
    void schedulingFromManyThreadsAtTheSameDueTimeLosesNothing() throws Exception {
        Timeouts timeouts = new Timeouts();
        Concurrently.run(8, 1_000, () -> timeouts.schedule(0, "t"));

        assertEquals(8_000, timeouts.pending().size());
    }

    @Test
    void mainRuns() throws Exception {
        ConcurrentSkipListSetExample.main(new String[0]);
    }

    private static String name(Optional<Timeout> taken) {
        return taken.map(Timeout::name).orElse("nothing");
    }

    private static void waitUntilOnly(int left, Timeouts timeouts) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (timeouts.pending().size() > left) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("the canceller did not finish");
            }
            Thread.onSpinWait();
        }
    }
}
