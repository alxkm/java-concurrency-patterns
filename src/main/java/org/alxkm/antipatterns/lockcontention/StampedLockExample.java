package org.alxkm.antipatterns.lockcontention;

import org.alxkm.diagnostics.DeadlockDetector;

import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Stock of one product, guarded by a StampedLock: how many are available and how many are reserved.
 * Reserving moves some from one number to the other, so the two always add up to the same total.
 * <p>
 * A read lock lets readers in together, but each of them still writes to the lock to say it is there. With
 * many readers those writes are the contention. A StampedLock can do without: an optimistic read takes no
 * lock, it only asks afterwards whether a write got in its way.
 * <ul>
 *   <li>{@link #level()} reads both numbers, and only then asks {@code validate()}. Until it says yes they
 *   may be from different moments and must not be used. If it says no, the read is done again under the
 *   read lock. {@link #levelWithoutValidating()} leaves the question out and returns such a pair.</li>
 *   <li>{@link #reserve(long)} looks under the read lock and takes under the write lock. A read lock of a
 *   ReentrantReadWriteLock cannot be upgraded, a thread that tries waits for itself. Here
 *   {@code tryConvertToWriteLock()} either succeeds at once, with nobody in between, or returns 0. After a
 *   0 the thread has to let go, take the write lock and look again.
 *   {@link #reserveWithoutLookingAgain(long)} does not, and sells the last items twice.</li>
 *   <li>The lock is not reentrant and does not know which thread holds it.
 *   {@link #reserveTheRestCallingLevel()} holds the write lock and calls {@link #level()}, which waits for
 *   the read lock, so it waits for itself for ever. With synchronized or a ReentrantReadWriteLock the same
 *   code works. An interrupt does not help, and the JVM does not report a deadlock, since it sees no
 *   owner. {@link #reserveTheRest()} uses the fields directly.</li>
 * </ul>
 * All this is for values that belong together. A single number needs no lock to be read, volatile is enough.
 * And when the values fit into one small immutable object, as these two do, a volatile reference to it reads
 * even faster and has none of the traps above (PairReadBenchmark). A StampedLock is for state that is
 * changed in place because copying it for every write would cost too much.
 */
public final class StampedLockExample {

    /**
     * Both numbers at one moment.
     *
     * @param available how many can still be reserved.
     * @param reserved  how many are reserved.
     */
    public record Level(long available, long reserved) {
        /**
         * @return all there is. No reservation changes it.
         */
        public long total() {
            return available + reserved;
        }
    }

    private final StampedLock lock = new StampedLock();
    private final Runnable gap;
    private long available;
    private long reserved;

    /**
     * @param available how many there are, none of them reserved.
     */
    public StampedLockExample(long available) {
        this(available, () -> { });
    }

    /**
     * @param gap runs whenever another thread could spoil things: between reading the first number and the
     *            second, and between seeing that there is enough and taking it.
     */
    StampedLockExample(long available, Runnable gap) {
        this.available = available;
        this.gap = gap;
    }

    /**
     * Takes no lock unless a write gets in the way.
     *
     * @return both numbers from the same moment.
     */
    public Level level() {
        long stamp = lock.tryOptimisticRead();
        Level level = readBoth();
        if (lock.validate(stamp)) {
            return level;
        }
        stamp = lock.readLock();
        try {
            return readBoth();
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Broken: takes no lock and does not ask whether a write got in the way.
     *
     * @return both numbers, maybe from different moments.
     */
    public Level levelWithoutValidating() {
        return readBoth();
    }

    /**
     * Reserves as many as asked for, or nothing.
     *
     * @param count how many.
     * @return true if they were available.
     */
    public boolean reserve(long count) {
        long stamp = lock.readLock();
        try {
            while (available >= count) {
                gap.run();
                long writeStamp = lock.tryConvertToWriteLock(stamp);
                if (writeStamp != 0) {
                    stamp = writeStamp;
                    move(count);
                    return true;
                }
                // Other readers are in, and one of them may want to convert too. If both waited here, each
                // still holding its read lock, neither would move. So let go first; the loop looks again.
                lock.unlockRead(stamp);
                stamp = lock.writeLock();
            }
            return false;
        } finally {
            lock.unlock(stamp);
        }
    }

    /**
     * Broken: looks under the read lock, lets go of it, and takes under the write lock what it saw before.
     *
     * @param count how many.
     * @return true if they were available when it looked.
     */
    public boolean reserveWithoutLookingAgain(long count) {
        long stamp = lock.readLock();
        try {
            if (available < count) {
                return false;
            }
            gap.run();
        } finally {
            lock.unlockRead(stamp);
        }
        stamp = lock.writeLock();
        try {
            move(count);
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Reserves everything that is left.
     *
     * @return how many that was.
     */
    public long reserveTheRest() {
        long stamp = lock.writeLock();
        try {
            long rest = available;
            move(rest);
            return rest;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Broken: never returns. level() cannot read optimistically while the lock is held for writing, even by
     * this very thread, so it asks for the read lock and waits for the write lock to be let go.
     *
     * @return how many were left, if it ever did.
     */
    public long reserveTheRestCallingLevel() {
        long stamp = lock.writeLock();
        try {
            long rest = level().available();
            move(rest);
            return rest;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private Level readBoth() {
        long availableNow = available;
        gap.run();
        return new Level(availableNow, reserved);
    }

    private void move(long count) {
        available -= count;
        reserved += count;
    }

    StampedLock lock() {
        return lock;
    }

    /**
     * What came of two orders.
     *
     * @param confirmed how many of the two were told yes.
     * @param level     the stock afterwards.
     */
    record Orders(int confirmed, Level level) {
    }

    /**
     * Five in stock, two threads that each want all five, and neither goes on before both have seen that
     * there is enough.
     *
     * @param order reserves five and says whether it could.
     * @return what came of it.
     * @throws InterruptedException if interrupted while waiting for the two threads.
     */
    static Orders twoOrdersForTheLastFive(Predicate<StampedLockExample> order) throws InterruptedException {
        CyclicBarrier bothHaveLooked = new CyclicBarrier(2);
        AtomicInteger looks = new AtomicInteger();
        StampedLockExample stock = new StampedLockExample(5, () -> {
            if (looks.getAndIncrement() < 2) {
                await(bothHaveLooked);
            }
        });
        AtomicInteger confirmed = new AtomicInteger();
        Thread[] buyers = new Thread[2];
        for (int i = 0; i < buyers.length; i++) {
            buyers[i] = LockContentionExample.start("buyer-" + i, () -> {
                if (order.test(stock)) {
                    confirmed.incrementAndGet();
                }
            });
        }
        for (Thread buyer : buyers) {
            buyer.join(TimeUnit.SECONDS.toMillis(5));
            if (buyer.isAlive()) {
                throw new IllegalStateException(buyer.getName() + " never got its answer");
            }
        }
        return new Orders(confirmed.get(), stock.level());
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the other buyer", e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException("the other buyer did not come", e);
        }
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("10 in stock, and reserve(3) runs between the two reads of the level:");
        System.out.println("  without validate(): " + described(levelWithAReservationInTheMiddle(
                StampedLockExample::levelWithoutValidating)));
        System.out.println("  with validate(): " + described(levelWithAReservationInTheMiddle(
                StampedLockExample::level)));
        System.out.println("  the reader held no lock, so in both cases reserve(3) did not wait for it");

        System.out.println("5 in stock, two orders for 5, both look before either takes:");
        System.out.println("  look, let go, take: " + twoOrdersForTheLastFive(
                stock -> stock.reserveWithoutLookingAgain(5)));
        System.out.println("  convert, or let go and look again: " + twoOrdersForTheLastFive(
                stock -> stock.reserve(5)));

        callLevelWhileHoldingTheWriteLock();
    }

    private static Level levelWithAReservationInTheMiddle(
            Function<StampedLockExample, Level> read) {
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<StampedLockExample> self = new AtomicReference<>();
        StampedLockExample stock = new StampedLockExample(10, () -> {
            if (!done.getAndSet(true)) {
                self.get().reserve(3);
            }
        });
        self.set(stock);
        return read.apply(stock);
    }

    private static String described(Level level) {
        return level + ", " + level.total() + " in total";
    }

    private static void callLevelWhileHoldingTheWriteLock() throws InterruptedException {
        StampedLockExample stock = new StampedLockExample(10);
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        Thread stuck = LockContentionExample.start("stuck", () -> {
            try {
                stock.reserveTheRestCallingLevel();
            } catch (IllegalMonitorStateException e) {
                thrown.set(e);
            }
        });
        stuck.join(200);
        System.out.println("Holding the write lock, call level():");
        System.out.println("  " + stuck.getState() + " for itself; the JVM "
                + (DeadlockDetector.deadlockedAmong(stuck) == null ? "reports no deadlock" : "reports a deadlock"));
        stock.lock().tryUnlockWrite();
        stuck.join();
        System.out.println("  another thread unlocked it, the lock does not mind; the stuck one then failed to"
                + " unlock: " + thrown.get().getClass().getSimpleName());
    }
}
