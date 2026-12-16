package org.alxkm.antipatterns.lockcontention;

import org.alxkm.antipatterns.lockcontention.StampedLockExample.Level;
import org.alxkm.antipatterns.lockcontention.StampedLockExample.Orders;
import org.alxkm.diagnostics.DeadlockDetector;
import org.alxkm.testsupport.Await;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An optimistic read has to notice a write that got in its way, a conversion has to look again when it was
 * refused, and the lock does not recognise the thread that holds it.
 * <p>
 * The stock calls the test back between reading its two numbers, and between seeing that there is enough
 * and taking it. Whatever has to happen at such a moment happens there, every time.
 */
@Timeout(value = 15, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StampedLockExampleTest {

    @Test
    void reservingMovesItemsFromAvailableToReserved() {
        StampedLockExample stock = new StampedLockExample(10);

        assertTrue(stock.reserve(3));
        assertEquals(new Level(7, 3), stock.level());
        assertFalse(stock.reserve(8), "one more than there is");
        assertEquals(new Level(7, 3), stock.level(), "an order that does not fit takes nothing");
        assertTrue(stock.reserve(7), "exactly what is left");
        assertEquals(new Level(0, 10), stock.level());
        assertFalse(stock.lock().isReadLocked() || stock.lock().isWriteLocked());
    }

    @Test
    void theRestIsReservedAtOnce() {
        StampedLockExample stock = new StampedLockExample(10);
        stock.reserve(3);

        assertEquals(7, stock.reserveTheRest());
        assertEquals(new Level(0, 10), stock.level());
        assertEquals(0, stock.reserveTheRest());
        assertFalse(stock.lock().isWriteLocked());
    }

    @Test
    void anUndisturbedReadTakesNoLock() {
        List<Integer> readLocksHeld = new ArrayList<>();
        StampedLockExample[] self = new StampedLockExample[1];
        self[0] = new StampedLockExample(10, () -> readLocksHeld.add(self[0].lock().getReadLockCount()));

        assertEquals(new Level(10, 0), self[0].level());
        assertEquals(List.of(0), readLocksHeld, "read once, with no read lock held");
    }

    /**
     * The reservation runs in the reading thread, in the middle of its read. If the read held a lock, the
     * reservation would wait for it and the test would never end.
     */
    @Test
    void aReadDisturbedByAWriteIsDoneAgainUnderTheReadLock() {
        List<Integer> readLocksHeld = new ArrayList<>();
        StampedLockExample[] self = new StampedLockExample[1];
        self[0] = reservingThreeDuringTheFirstRead(self, readLocksHeld);

        assertEquals(new Level(7, 3), self[0].level());
        assertEquals(List.of(0, 1), readLocksHeld, "first without a lock, then with one");
        assertFalse(self[0].lock().isReadLocked(), "and the lock is let go");
    }

    @Test
    void withoutValidatingADisturbedReadMixesTwoMoments() {
        StampedLockExample[] self = new StampedLockExample[1];
        self[0] = reservingThreeDuringTheFirstRead(self, new ArrayList<>());

        Level torn = self[0].levelWithoutValidating();

        assertEquals(new Level(10, 3), torn, "available from before the reservation, reserved from after");
        assertEquals(13, torn.total(), "there were never more than 10");
    }

    private static StampedLockExample reservingThreeDuringTheFirstRead(StampedLockExample[] self,
                                                                       List<Integer> readLocksHeld) {
        AtomicInteger calls = new AtomicInteger();
        return new StampedLockExample(10, () -> {
            int call = calls.getAndIncrement();
            if (call == 0) {
                readLocksHeld.add(self[0].lock().getReadLockCount());
                self[0].reserve(3);
            } else if (call > 1) { // call 1 is the reservation's own
                readLocksHeld.add(self[0].lock().getReadLockCount());
            }
        });
    }

    @Test
    void aReadDuringAWriteWaitsForItUnlessItDoesNotValidate() throws InterruptedException {
        StampedLockExample stock = new StampedLockExample(10);
        long stamp = stock.lock().writeLock();

        assertEquals(new Level(10, 0), stock.levelWithoutValidating(), "no lock, no question asked");
        AtomicReference<Level> seen = new AtomicReference<>();
        Thread reader = LockContentionExample.start("reader", () -> seen.set(stock.level()));
        Await.until("level() to wait for the lock", () -> waitsForAStampedLock(reader));
        assertNull(seen.get());

        stock.lock().unlockWrite(stamp);
        reader.join();
        assertEquals(new Level(10, 0), seen.get());
    }

    @Test
    void reservingTheRestWaitsForAReader() throws InterruptedException {
        StampedLockExample stock = new StampedLockExample(10);
        long stamp = stock.lock().readLock();

        AtomicLong rest = new AtomicLong();
        Thread writer = LockContentionExample.start("writer", () -> rest.set(stock.reserveTheRest()));
        Await.until("reserveTheRest() to wait for the lock", () -> waitsForAStampedLock(writer));
        assertEquals(new Level(10, 0), stock.levelWithoutValidating());

        stock.lock().unlockRead(stamp);
        writer.join();
        assertEquals(10, rest.get());
        assertEquals(new Level(0, 10), stock.level());
    }

    /**
     * Both buyers hold the read lock, so neither can convert while the other is in. One lets go, and by the
     * time it has the write lock the stock is gone.
     */
    @RepeatedTest(5)
    void ofTwoOrdersThatBothSawTheLastFiveOneGetsThem() throws InterruptedException {
        assertEquals(new Orders(1, new Level(0, 5)),
                StampedLockExample.twoOrdersForTheLastFive(stock -> stock.reserve(5)));
    }

    @Test
    void withoutLookingAgainBothOrdersGetTheLastFive() throws InterruptedException {
        assertEquals(new Orders(2, new Level(-5, 10)),
                StampedLockExample.twoOrdersForTheLastFive(stock -> stock.reserveWithoutLookingAgain(5)));
    }

    @Test
    void withoutLookingAgainIsFineAsLongAsNobodyElseOrders() {
        StampedLockExample stock = new StampedLockExample(5);

        assertFalse(stock.reserveWithoutLookingAgain(6));
        assertTrue(stock.reserveWithoutLookingAgain(5));
        assertEquals(new Level(0, 5), stock.level());
        assertFalse(stock.lock().isReadLocked() || stock.lock().isWriteLocked());
    }

    @Test
    void callingLevelWhileHoldingTheWriteLockWaitsForItself() throws InterruptedException {
        StampedLockExample stock = new StampedLockExample(10);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread stuck = LockContentionExample.start("stuck", () -> {
            try {
                stock.reserveTheRestCallingLevel();
            } catch (RuntimeException e) {
                thrown.set(e);
            }
        });
        Await.until("level() to wait for the lock", () -> waitsForAStampedLock(stuck));

        assertNull(DeadlockDetector.deadlockedAmong(stuck), "a thread waiting for itself, and the JVM cannot tell");
        stuck.interrupt();
        stuck.join(200);
        assertTrue(stuck.isAlive(), "readLock() does not give up when interrupted");

        // The lock does not know who holds it, so this thread may let go of it for the other one.
        assertTrue(stock.lock().tryUnlockWrite());
        stuck.join();
        assertInstanceOf(IllegalMonitorStateException.class, thrown.get(),
                "the write lock it wants to release is no longer held");
    }

    /**
     * Four threads reserve one at a time and look at the level after each. Every level has to add up, and
     * every reservation has to be counted.
     */
    @Test
    void everyReservationIsCountedAndEveryLevelAddsUp() throws InterruptedException {
        int threads = 4;
        int reservations = 25_000;
        long total = threads * reservations;
        StampedLockExample stock = new StampedLockExample(total);
        AtomicLong refused = new AtomicLong();
        AtomicReference<Level> torn = new AtomicReference<>();

        Concurrently.run(threads, reservations, () -> {
            if (!stock.reserve(1)) {
                refused.incrementAndGet();
            }
            Level level = stock.level();
            if (level.total() != total) {
                torn.set(level);
            }
        });

        assertNull(torn.get());
        assertEquals(0, refused.get());
        assertEquals(new Level(0, total), stock.level());
        assertFalse(stock.reserve(1));
    }

    private static boolean waitsForAStampedLock(Thread thread) {
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
        LockInfo lock = info == null ? null : info.getLockInfo();
        return lock != null && lock.getClassName().equals("java.util.concurrent.locks.StampedLock");
    }
}
