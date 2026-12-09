package org.alxkm.patterns.collections;

import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Counting events over a sliding window, the job ConcurrentSkipListMap is made for.
 * <p>
 * The map keeps one count per millisecond, sorted by time, so "how many events in the last second" is a
 * range of keys: {@code subMap(now - window, now)}. A ConcurrentHashMap cannot answer that without
 * visiting every key. A TreeMap can, but it is not thread-safe. The skip list is sorted and safe to
 * change from many threads at once without a lock, so the threads that record events, count them and drop
 * old counts never wait for each other.
 * <p>
 * What the example shows:
 * <ul>
 *   <li>Each call is atomic, two calls together are not. {@code put(t, getOrDefault(t, 0) + 1)} loses
 *   an event when another thread records the same millisecond between the two calls. {@code merge}
 *   reads and writes the count in one step. When threads collide the skip list may run the function more
 *   than once, so it must have no side effects. {@code Long::sum} has none.</li>
 *   <li>A scan is weakly consistent. It never throws ConcurrentModificationException, and it sees every
 *   entry that was there when it began and is still there. A change made during the scan may or may not
 *   be seen: an entry added behind the scan's position is missed, one added further ahead is found. So a
 *   count is not a picture of one moment. It can include an event recorded after one it missed. That is
 *   fine for a rate limit or a dashboard, not for a rule that ties several keys together.</li>
 *   <li>The older choice, a TreeMap behind Collections.synchronizedNavigableMap, locks each call but not
 *   a scan, which is many calls. Scanning a view without holding the map's lock throws
 *   ConcurrentModificationException once another thread adds a key. When a thread only changes an
 *   existing count, nothing is thrown and the scan reads that count without the lock, so it may see an
 *   old value. Holding the lock for the whole scan fixes both, and stops every recorder until the scan
 *   ends.</li>
 * </ul>
 * Also worth knowing: {@code size()} walks the whole skip list and is only an estimate while other
 * threads change it, and null keys and values are refused.
 */
public class ConcurrentSkipListMapExample {

    /** Counts of events per millisecond on a ConcurrentSkipListMap, asked how many fell in a window. */
    public static final class EventWindow {
        private final ConcurrentSkipListMap<Long, Long> countsByMillis = new ConcurrentSkipListMap<>();
        private final long windowMillis;

        public EventWindow(long windowMillis) {
            this.windowMillis = positive(windowMillis);
        }

        /** Records one event at the given time. */
        public void record(long atMillis) {
            countsByMillis.merge(atMillis, 1L, Long::sum);
        }

        /**
         * Broken: reads the count, then writes it back plus one. An event that another thread records at
         * the same millisecond between the two calls is overwritten. The hook runs in that gap.
         */
        public void recordWithGetAndPut(long atMillis, Runnable betweenGetAndPut) {
            long seen = countsByMillis.getOrDefault(atMillis, 0L);
            betweenGetAndPut.run();
            countsByMillis.put(atMillis, seen + 1);
        }

        /** The number of events after {@code nowMillis - window} and up to {@code nowMillis}. */
        public long countAt(long nowMillis) {
            return countAt(nowMillis, () -> { });
        }

        /** As {@link #countAt(long)}, running the hook after the first count is read. */
        long countAt(long nowMillis, Runnable afterFirstEntry) {
            return sum(countsByMillis.subMap(nowMillis - windowMillis, false, nowMillis, true), afterFirstEntry);
        }

        /** Drops the counts that no window ending at {@code nowMillis} or later can include. */
        public void trim(long nowMillis) {
            countsByMillis.headMap(nowMillis - windowMillis, true).clear();
        }

        /** A copy of the counts, read the same weakly consistent way as a scan. */
        NavigableMap<Long, Long> copy() {
            return new TreeMap<>(countsByMillis);
        }

        @Override
        public String toString() {
            return countsByMillis.toString();
        }
    }

    /** The same counts on a TreeMap behind Collections.synchronizedNavigableMap, for comparison. */
    public static final class SynchronizedTreeMapWindow {
        private final NavigableMap<Long, Long> countsByMillis = Collections.synchronizedNavigableMap(new TreeMap<>());
        private final long windowMillis;

        public SynchronizedTreeMapWindow(long windowMillis) {
            this.windowMillis = positive(windowMillis);
        }

        /** Records one event at the given time. The wrapper locks the map for the call. */
        public void record(long atMillis) {
            countsByMillis.merge(atMillis, 1L, Long::sum);
        }

        /**
         * Broken: the wrapper locks the map for each call, but iterating a view is many calls. A key added
         * by another thread during the scan makes it throw ConcurrentModificationException.
         */
        public long countWithoutTheLock(long nowMillis) {
            return countWithoutTheLock(nowMillis, () -> { });
        }

        long countWithoutTheLock(long nowMillis, Runnable afterFirstEntry) {
            return sum(window(nowMillis), afterFirstEntry);
        }

        /**
         * Scans holding the map's own lock, as the Collections javadoc requires. Every recorder waits until
         * the scan ends.
         */
        public long countHoldingTheLock(long nowMillis) {
            return countHoldingTheLock(nowMillis, () -> { });
        }

        long countHoldingTheLock(long nowMillis, Runnable afterFirstEntry) {
            synchronized (countsByMillis) {
                return sum(window(nowMillis), afterFirstEntry);
            }
        }

        private NavigableMap<Long, Long> window(long nowMillis) {
            return countsByMillis.subMap(nowMillis - windowMillis, false, nowMillis, true);
        }
    }

    private static long positive(long windowMillis) {
        if (windowMillis <= 0) {
            throw new IllegalArgumentException("the window must be positive: " + windowMillis);
        }
        return windowMillis;
    }

    private static long sum(NavigableMap<Long, Long> window, Runnable afterFirstEntry) {
        long total = 0;
        boolean first = true;
        for (long count : window.values()) {
            total += count;
            if (first) {
                first = false;
                afterFirstEntry.run();
            }
        }
        return total;
    }

    /** Runs the task in a new thread and waits for it to finish. */
    static void runInAnotherThread(Runnable task) {
        Thread thread = startInAnotherThread(task);
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for " + thread.getName(), e);
        }
    }

    /**
     * Starts the task in a new thread and returns once that thread has finished or is blocked on a lock,
     * so a caller holding the lock can see it wait.
     */
    static Thread startInAnotherThread(Runnable task) {
        Thread thread = new Thread(task, "recorder");
        thread.setDaemon(true);
        thread.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.TERMINATED && thread.getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException(thread.getName() + " neither finished nor blocked: " + thread.getState());
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return thread;
    }

    public static void main(String[] args) throws InterruptedException {
        EventWindow window = new EventWindow(1_000);
        for (long at : new long[] {100, 400, 400, 900, 1_300, 1_700}) {
            window.record(at);
        }
        System.out.println("Events per millisecond: " + window);
        System.out.println("In the second up to 1000 ms: " + window.countAt(1_000));
        System.out.println("In the second up to 2000 ms: " + window.countAt(2_000));
        window.trim(2_000);
        System.out.println("Kept after trimming at 2000 ms: " + window);

        EventWindow lossy = new EventWindow(1_000);
        lossy.recordWithGetAndPut(500, () -> runInAnotherThread(() -> lossy.record(500)));
        System.out.println("getOrDefault then put, two events at 500 ms: counted " + lossy.countAt(1_000));

        EventWindow busy = new EventWindow(1_000);
        Thread[] recorders = new Thread[4];
        for (int i = 0; i < recorders.length; i++) {
            recorders[i] = new Thread(() -> {
                for (int j = 0; j < 100_000; j++) {
                    busy.record(500);
                }
            });
            recorders[i].start();
        }
        for (Thread recorder : recorders) {
            recorder.join();
        }
        System.out.println("merge, 4 threads x 100000 events at 500 ms: counted " + busy.countAt(1_000));

        System.out.println("Events at 100, 200 and 300 ms; during a scan another thread records one at 50 ms,"
                + " then one at 900 ms:");
        EventWindow skipList = new EventWindow(1_000);
        for (long at : new long[] {100, 200, 300}) {
            skipList.record(at);
        }
        long seen = skipList.countAt(1_000, () -> runInAnotherThread(() -> {
            skipList.record(50);
            skipList.record(900);
        }));
        System.out.println("  skip list: counted " + seen + ", missed 50 but saw 900; " + skipList.countAt(1_000)
                + " after the scan");

        SynchronizedTreeMapWindow unlocked = new SynchronizedTreeMapWindow(1_000);
        for (long at : new long[] {100, 200, 300}) {
            unlocked.record(at);
        }
        try {
            long unlockedCount = unlocked.countWithoutTheLock(1_000, () -> runInAnotherThread(() -> {
                unlocked.record(50);
                unlocked.record(900);
            }));
            System.out.println("  synchronized TreeMap, scanned without its lock: counted " + unlockedCount);
        } catch (ConcurrentModificationException e) {
            System.out.println("  synchronized TreeMap, scanned without its lock: ConcurrentModificationException");
        }

        SynchronizedTreeMapWindow locked = new SynchronizedTreeMapWindow(1_000);
        for (long at : new long[] {100, 200, 300}) {
            locked.record(at);
        }
        Thread[] recorder = new Thread[1];
        Thread.State[] stateDuringScan = new Thread.State[1];
        long counted = locked.countHoldingTheLock(1_000, () -> {
            recorder[0] = startInAnotherThread(() -> {
                locked.record(50);
                locked.record(900);
            });
            stateDuringScan[0] = recorder[0].getState();
        });
        recorder[0].join();
        System.out.println("  synchronized TreeMap, scanned holding its lock: counted " + counted
                + ", the recorder was " + stateDuringScan[0] + " until the scan ended; "
                + locked.countHoldingTheLock(1_000) + " after the scan");
    }
}
