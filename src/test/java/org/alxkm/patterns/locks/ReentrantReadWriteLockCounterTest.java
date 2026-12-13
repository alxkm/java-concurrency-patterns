package org.alxkm.patterns.locks;

import org.alxkm.patterns.locks.ReentrantReadWriteLockCounter.Totals;
import org.alxkm.patterns.locks.ReentrantReadWriteLockCounterExample.AtomicTotalsCounter;
import org.alxkm.patterns.locks.ReentrantReadWriteLockCounterExample.Pause;
import org.alxkm.testsupport.Await;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.alxkm.patterns.locks.ReentrantReadWriteLockCounterExample.queueAWriter;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the count-and-sum counter on a read-write lock and the one without a lock. Reads in the
 * middle of an add are set up with {@link Pause}, which stops the add between its two fields; a thread is
 * known to wait for the lock once hasQueuedThread says so. No test sleeps for a guessed time.
 * <p>
 * The timeout runs each test on a separate thread: lock() ignores interrupts, so a bug that leaves the
 * test thread waiting for the lock would otherwise hang the build. Helper threads are daemons.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReentrantReadWriteLockCounterTest {

    @Test
    void countsTheEventsAndAddsUpTheirSizes() {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        assertEquals(Totals.ZERO, counter.totals());

        counter.add(3);
        counter.add(5);

        assertEquals(new Totals(2, 8), counter.totals());
        assertEquals(4.0, counter.totals().average());
    }

    @Test
    void totalsAddOneEventAndAverageWithoutRounding() {
        assertEquals(new Totals(2, 8), new Totals(1, 3).plus(5));
        assertEquals(2.5, new Totals(2, 5).average());
        assertEquals(0.0, Totals.ZERO.average());
    }

    /**
     * The add is stopped after the sum and before the count. The latch inside the pause orders the sum's
     * change before this read, and the count's change comes only after the release, so the torn pair is
     * certain, not a matter of luck.
     */
    @Test
    void aReadWithoutTheLockInTheMiddleOfAnAddSeesTheNewSumWithTheOldCount() throws Exception {
        Pause pause = new Pause();
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter(pause);
        counter.add(3);
        pause.arm();
        Thread writer = Thread.ofPlatform().daemon().start(() -> counter.add(5));
        pause.awaitReached();
        try {
            Totals torn = counter.totalsWithoutTheLock();

            assertEquals(new Totals(1, 8), torn, "the new sum with the old count");
            assertEquals(8.0, torn.average(), "an average no moment ever had");
        } finally {
            pause.release();
        }
        writer.join();
        assertEquals(new Totals(2, 8), counter.totalsWithoutTheLock());
    }

    @Test
    void aReadUnderTheReadLockWaitsForTheAddToFinish() throws Exception {
        Pause pause = new Pause();
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter(pause);
        counter.add(3);
        pause.arm();
        Thread writer = Thread.ofPlatform().daemon().start(() -> counter.add(5));
        pause.awaitReached();

        AtomicReference<Totals> read = new AtomicReference<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> read.set(counter.totals()));
        try {
            Await.until("the reader to wait for the lock", () -> counter.lock().hasQueuedThread(reader));
            assertTrue(reader.isAlive());
        } finally {
            pause.release();
        }
        writer.join();
        reader.join();
        assertEquals(new Totals(2, 8), read.get());
    }

    /**
     * Every add is the same size, so in every read the sum is that size times the count, unless the read
     * saw half an add.
     */
    @Test
    void underContentionNoAddIsLostAndNoReadIsTorn() throws Exception {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        Concurrently.run(8, 10_000, () -> counter.add(3));
        assertEquals(new Totals(80_000, 240_000), counter.totals());

        ReentrantReadWriteLockCounter read = new ReentrantReadWriteLockCounter();
        var result = ReentrantReadWriteLockCounterExample.tornReads(read::add, read::totals);
        assertEquals(0, result.torn(), result.reads() + " reads");
        assertTrue(result.reads() > 0);
        assertEquals(new Totals(100_000, 300_000), read.totals());
    }

    /**
     * While this thread holds the read lock a writer queues. Readers that arrive now wait behind the
     * writer, but this thread already reads, so it gets the read lock again, and before the writer.
     */
    @Test
    void aThreadThatReadsMayReadAgainWhileAWriterWaits() throws Exception {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        counter.add(3);
        AtomicReference<Thread> writer = new AtomicReference<>();

        Totals again = counter.totalsReadAgainInThisThread(() -> writer.set(queueAWriter(counter, 4)));

        assertEquals(new Totals(1, 3), again, "read again before the writer went");
        writer.get().join();
        assertEquals(new Totals(2, 7), counter.totals());
    }

    @Test
    void anotherThreadSharesTheReadLockWhenNoWriterWaits() throws Exception {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        counter.add(3);
        ExecutorService other = daemonPool();
        ExecutorService caller = daemonPool();
        try {
            Future<Totals> read = caller.submit(() -> counter.totalsReadByAnotherThread(other));

            assertEquals(new Totals(1, 3), read.get(10, TimeUnit.SECONDS));
        } finally {
            other.shutdownNow();
            caller.shutdownNow();
        }
    }

    /**
     * The reader holds the read lock and waits for the other thread. A writer queued in between waits for
     * the reader to let go, and the other thread waits behind the writer. All three wait for each other,
     * and only an interrupt of the reader, which waits in Future.get, gets it out.
     */
    @Test
    void aReadHandedToAnotherThreadWhileAWriterWaitsNeverReturns() throws Exception {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        counter.add(3);
        ReentrantReadWriteLock lock = counter.lock();
        AtomicReference<Thread> otherThread = new AtomicReference<>();
        ExecutorService other = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "other reader");
            thread.setDaemon(true);
            otherThread.set(thread);
            return thread;
        });
        AtomicReference<Thread> writer = new AtomicReference<>();
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(counter.totalsReadByAnotherThread(other, () -> writer.set(queueAWriter(counter, 4))));
            } catch (InterruptedException e) {
                outcome.set(e);
            }
        });
        try {
            Await.until("the other thread to wait behind the writer",
                    () -> otherThread.get() != null && lock.hasQueuedThread(otherThread.get()));
            Await.until("the reader to wait for the answer", () -> reader.getState() == Thread.State.WAITING);
            assertTrue(lock.hasQueuedThread(writer.get()), "the writer waits for the read lock");
            assertEquals(1, lock.getReadLockCount(), "held by the reader");
            assertTrue(writer.get().isAlive(), "the writer has not gone");

            reader.interrupt();
            reader.join();
            writer.get().join();
        } finally {
            other.shutdown();
        }
        assertTrue(other.awaitTermination(10, TimeUnit.SECONDS), "the other thread read in the end");
        assertInstanceOf(InterruptedException.class, outcome.get());
        assertEquals(0, lock.getReadLockCount(), "the interrupted reader let go of the read lock");
        assertEquals(new Totals(2, 7), counter.totals());
    }

    @Test
    void everyMethodLetsGoOfTheLock() throws Exception {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        ReentrantReadWriteLock lock = counter.lock();
        counter.add(3);
        assertFalse(lock.isWriteLocked());
        counter.totals();
        counter.totalsReadAgainInThisThread();
        ExecutorService other = daemonPool();
        try {
            counter.totalsReadByAnotherThread(other);
        } finally {
            other.shutdownNow();
        }
        assertEquals(0, lock.getReadLockCount());
        assertFalse(lock.isWriteLocked());
    }

    @Test
    void theReadLockIsLetGoWhenTheOtherThreadCannotBeAsked() {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        ExecutorService other = daemonPool();
        other.shutdown();

        assertThrows(RejectedExecutionException.class, () -> counter.totalsReadByAnotherThread(other));
        assertEquals(0, counter.lock().getReadLockCount());
    }

    @Test
    void theAtomicCounterCountsAndSums() {
        AtomicTotalsCounter counter = new AtomicTotalsCounter();
        assertSame(Totals.ZERO, counter.totals());

        counter.add(3);
        counter.add(5);

        assertEquals(new Totals(2, 8), counter.totals());
    }

    @Test
    void theAtomicCounterLosesNoAddAndTearsNoRead() throws Exception {
        AtomicTotalsCounter counter = new AtomicTotalsCounter();
        Concurrently.run(8, 10_000, () -> counter.add(3));
        assertEquals(new Totals(80_000, 240_000), counter.totals());

        AtomicTotalsCounter read = new AtomicTotalsCounter();
        var result = ReentrantReadWriteLockCounterExample.tornReads(read::add, read::totals);
        assertEquals(0, result.torn(), result.reads() + " reads");
        assertEquals(new Totals(100_000, 300_000), read.totals());
    }

    @Test
    void tornReadsCountsTheReadsWhoseSumIsNotThreeTimesTheCount() throws Exception {
        var torn = ReentrantReadWriteLockCounterExample.tornReads(amount -> { }, () -> new Totals(1, 8));
        assertTrue(torn.reads() > 0);
        assertEquals(torn.reads(), torn.torn());

        var whole = ReentrantReadWriteLockCounterExample.tornReads(amount -> { }, () -> new Totals(2, 6));
        assertEquals(0, whole.torn());
    }

    @Test
    void mainRuns() throws Exception {
        ReentrantReadWriteLockCounterExample.main(new String[0]);
    }

    private static ExecutorService daemonPool() {
        return Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "rw-counter-test");
            thread.setDaemon(true);
            return thread;
        });
    }
}
