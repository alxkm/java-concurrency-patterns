package org.alxkm.patterns.locks;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Counts events and adds up their sizes. That is two numbers, and a reader needs both from the same
 * moment: an average made of the count of one moment and the sum of another is a number that never
 * existed.
 * <p>
 * That is the read lock's job here. A lone counter does not need a read-write lock: every increment is a
 * write, so it takes the write lock anyway, and reading a single long is already atomic and visible
 * through an AtomicLong (or a LongAdder when many threads add). With two fields the write lock makes the
 * pair change together, and the read lock keeps a reader from seeing it half changed, while readers
 * still do not wait for each other.
 * <ul>
 *   <li>{@link #totalsWithoutTheLock()} is the broken read. In the middle of {@link #add(long)} it gets
 *   the new sum with the old count.</li>
 *   <li>{@link #totals()} takes the read lock, so it waits for the add to finish.</li>
 *   <li>A read lock is shared only while no writer waits for it. Once a writer queues, new readers queue
 *   behind it, so that a steady stream of readers cannot keep the writer out forever. A thread that
 *   already holds the read lock may still take it again, so {@link #totalsReadAgainInThisThread()}
 *   works. {@link #totalsReadByAnotherThread(ExecutorService)} does not: holding the read lock, it waits
 *   for another thread that needs the read lock too. That thread waits behind the writer, the writer
 *   waits for the read lock to be let go, and the read lock is held by the thread that waits. Three
 *   threads, one lock, and nobody moves. The fix is to read first and hand over the {@link Totals},
 *   which cannot change, instead of holding the lock while another thread reads.</li>
 * </ul>
 * ReentrantReadWriteLockCounterExample has the same counter with no lock at all.
 */
public class ReentrantReadWriteLockCounter {

    /**
     * The count and the sum at one moment.
     *
     * @param count how many events.
     * @param sum   their sizes added up.
     */
    public record Totals(long count, long sum) {
        /**
         * Nothing counted yet.
         */
        public static final Totals ZERO = new Totals(0, 0);

        /**
         * @param amount the size of one more event.
         * @return the totals with that event counted.
         */
        public Totals plus(long amount) {
            return new Totals(count + 1, sum + amount);
        }

        /**
         * @return the mean size, or 0 before the first event.
         */
        public double average() {
            return count == 0 ? 0 : (double) sum / count;
        }
    }

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Runnable betweenTheTwoFields;
    private long count;
    private long sum;

    public ReentrantReadWriteLockCounter() {
        this(() -> { });
    }

    /**
     * @param betweenTheTwoFields runs inside every add(), under the write lock, after the sum has changed
     *                            and before the count has. Lets the tests and the demo read at that point.
     */
    ReentrantReadWriteLockCounter(Runnable betweenTheTwoFields) {
        this.betweenTheTwoFields = betweenTheTwoFields;
    }

    /**
     * Counts one event, under the write lock.
     *
     * @param amount the event's size.
     */
    public void add(long amount) {
        lock.writeLock().lock();
        try {
            sum += amount;
            betweenTheTwoFields.run();
            count++;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * @return the count and the sum from the same moment. Waits while an add is in progress; does not
     * wait for other readers.
     */
    public Totals totals() {
        lock.readLock().lock();
        try {
            return new Totals(count, sum);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Broken: reads the two fields without the lock. In the middle of an add it gets the new sum with the
     * old count. Nor is it promised to see an add at all: without the lock nothing orders the writer's
     * changes before this read.
     *
     * @return the count and the sum, maybe from different moments.
     */
    public Totals totalsWithoutTheLock() {
        return new Totals(count, sum);
    }

    /**
     * Takes the read lock, then reads the totals again in this thread. Works even when a writer is waiting
     * by then: the lock lets a thread that already reads read again.
     *
     * @return the totals from the second read.
     */
    public Totals totalsReadAgainInThisThread() {
        return totalsReadAgainInThisThread(() -> { });
    }

    /**
     * @param whileHoldingTheReadLock runs between taking the read lock and reading again; the tests and
     *                                the demo queue a writer there.
     */
    Totals totalsReadAgainInThisThread(Runnable whileHoldingTheReadLock) {
        lock.readLock().lock();
        try {
            whileHoldingTheReadLock.run();
            return totals();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Broken: takes the read lock, then asks another thread to read the totals and waits for the answer.
     * With no writer around the other thread shares the read lock and answers. With a writer waiting it
     * queues behind the writer, and this method never returns unless this thread is interrupted.
     *
     * @param other runs the second read.
     * @return the totals the other thread read.
     * @throws InterruptedException if this thread is interrupted while waiting for the answer, which is the
     *                              only way out once a writer waits.
     */
    public Totals totalsReadByAnotherThread(ExecutorService other) throws InterruptedException {
        return totalsReadByAnotherThread(other, () -> { });
    }

    /**
     * @param whileHoldingTheReadLock runs between taking the read lock and asking the other thread; the
     *                                tests and the demo queue a writer there.
     */
    Totals totalsReadByAnotherThread(ExecutorService other, Runnable whileHoldingTheReadLock)
            throws InterruptedException {
        lock.readLock().lock();
        try {
            whileHoldingTheReadLock.run();
            Future<Totals> answer = other.submit(this::totals);
            return answer.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("the other thread failed to read", e);
        } finally {
            lock.readLock().unlock();
        }
    }

    ReentrantReadWriteLock lock() {
        return lock;
    }
}
