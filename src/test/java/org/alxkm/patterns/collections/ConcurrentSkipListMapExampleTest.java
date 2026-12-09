package org.alxkm.patterns.collections;

import org.alxkm.patterns.collections.ConcurrentSkipListMapExample.EventWindow;
import org.alxkm.patterns.collections.ConcurrentSkipListMapExample.SynchronizedTreeMapWindow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NavigableMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import static org.alxkm.patterns.collections.ConcurrentSkipListMapExample.runInAnotherThread;
import static org.alxkm.patterns.collections.ConcurrentSkipListMapExample.startInAnotherThread;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ConcurrentSkipListMapExample}: a count of events over a sliding window on a
 * ConcurrentSkipListMap, the event lost by getOrDefault then put, the weakly consistent scan, and a
 * TreeMap behind Collections.synchronizedNavigableMap scanned with and without its lock.
 * <p>
 * The timeout runs each test on a separate thread, so a recorder that never gets the lock fails the test
 * instead of hanging the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentSkipListMapExampleTest {

    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "skip-list-test");
        thread.setDaemon(true);
        return thread;
    });

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
    }

    private static EventWindow skipListWith(long... times) {
        EventWindow window = new EventWindow(1_000);
        for (long at : times) {
            window.record(at);
        }
        return window;
    }

    private static SynchronizedTreeMapWindow treeMapWith(long... times) {
        SynchronizedTreeMapWindow window = new SynchronizedTreeMapWindow(1_000);
        for (long at : times) {
            window.record(at);
        }
        return window;
    }

    @Test
    void countsOnlyTheEventsInsideTheWindow() {
        EventWindow window = skipListWith(100, 400, 400, 900, 1_300, 1_700);

        assertEquals(4, window.countAt(1_000), "100, 400, 400 and 900");
        assertEquals(2, window.countAt(1_400), "900 and 1300; 400 is the start of the window, so it is out");
        assertEquals(2, window.countAt(2_000), "1300 and 1700");
        assertEquals(0, window.countAt(3_000));
    }

    @Test
    void theWindowIncludesItsEndAndExcludesItsStart() {
        EventWindow window = skipListWith(0, 1_000);

        assertEquals(1, window.countAt(1_000), "the event at 1000 counts, the one at 0 does not");
        assertEquals(1, window.countAt(999), "only the event at 0");
    }

    @Test
    void trimDropsOnlyWhatNoLaterWindowCanCount() {
        EventWindow window = skipListWith(100, 900, 1_000, 1_001, 1_500);
        long before = window.countAt(2_000);

        window.trim(2_000);

        assertEquals(List.of(1_001L, 1_500L), new ArrayList<>(window.copy().keySet()));
        assertEquals(before, window.countAt(2_000), "trimming changes no count it can still be asked for");
    }

    @Test
    void aWindowMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new EventWindow(0));
        assertThrows(IllegalArgumentException.class, () -> new SynchronizedTreeMapWindow(-1));
    }

    @Test
    void getAndPutLosesAnEventRecordedInBetween() {
        EventWindow window = new EventWindow(1_000);

        window.recordWithGetAndPut(500, () -> runInAnotherThread(() -> window.record(500)));

        assertEquals(1, window.countAt(1_000), "two events were recorded, the put overwrote one of them");
    }

    @Test
    void mergeLosesNothingWhenThreadsRecordTheSameMillisecond() throws Exception {
        EventWindow window = new EventWindow(1_000);
        int threads = 8;
        int perThread = 50_000;

        List<Future<?>> recorders = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            recorders.add(executor.submit(() -> {
                for (int j = 0; j < perThread; j++) {
                    window.record(500);
                }
            }));
        }
        for (Future<?> recorder : recorders) {
            recorder.get();
        }

        assertEquals((long) threads * perThread, window.countAt(1_000));
    }

    /**
     * Recorders, a thread that counts and a thread that trims run at once. Trimming removes only counts the
     * window can no longer include, so every event recorded inside it is still counted at the end.
     */
    @Test
    void recordingCountingAndTrimmingAtOnceLoseNothingInsideTheWindow() throws Exception {
        EventWindow window = new EventWindow(1_000);
        int threads = 4;
        int perThread = 20_000;
        LongAdder insideTheWindow = new LongAdder();
        AtomicBoolean recording = new AtomicBoolean(true);

        Future<?> trimmer = executor.submit(() -> {
            while (recording.get()) {
                window.trim(2_000);
            }
        });
        Future<Long> counter = executor.submit(() -> {
            long scans = 0;
            while (recording.get()) {
                long count = window.countAt(2_000);
                assertTrue(count >= 0 && count <= (long) threads * perThread, "impossible count " + count);
                scans++;
            }
            return scans;
        });
        List<Future<?>> recorders = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            recorders.add(executor.submit(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                for (int j = 0; j < perThread; j++) {
                    long at = random.nextLong(0, 2_000);
                    window.record(at);
                    if (at > 1_000) {
                        insideTheWindow.increment();
                    }
                }
            }));
        }
        for (Future<?> recorder : recorders) {
            recorder.get();
        }
        recording.set(false);
        trimmer.get();
        assertTrue(counter.get() > 0, "the counter never ran");

        window.trim(2_000);
        assertEquals(insideTheWindow.sum(), window.countAt(2_000));
        NavigableMap<Long, Long> left = window.copy();
        assertTrue(left.isEmpty() || left.firstKey() > 1_000, "trim left an old count: " + left.firstKey());
    }

    /**
     * During the scan, after it has read the count at 100, another thread records an event at 50 and then
     * one at 900. The scan has moved past 50, so it misses it, and finds 900 further on. Its total includes
     * the later event and not the earlier one, so it is not the count at any one moment. The specification
     * allows the scan to miss 900 as well; this skip list finds it because the new entry lies ahead.
     */
    @Test
    void aSkipListScanNeverThrowsAndIsNotAPictureOfOneMoment() {
        EventWindow window = skipListWith(100, 200, 300);

        long counted = window.countAt(1_000, () -> runInAnotherThread(() -> {
            window.record(50);
            window.record(900);
        }));

        assertEquals(4, counted, "100, 200, 300 and 900, without 50");
        assertEquals(5, window.countAt(1_000));
    }

    /**
     * Whatever happens during a scan, every entry that was there when it began and is still there is
     * counted. Each of the four old entries holds 1000 events and the scan meets 450 new ones on the way,
     * so a total of 4000 or more means none of the old entries was skipped.
     */
    @Test
    void aSkipListScanCountsEveryEntryThatWasThereWhenItBegan() {
        EventWindow window = new EventWindow(1_000);
        for (long at : new long[] {100, 200, 300, 400}) {
            for (int i = 0; i < 1_000; i++) {
                window.record(at);
            }
        }

        long counted = window.countAt(1_000, () -> runInAnotherThread(() -> {
            for (long at = 101; at < 1_000; at += 2) {
                window.record(at);
            }
        }));

        assertTrue(counted >= 4_000 && counted <= 4_000 + 450, "counted " + counted);
        assertEquals(4_000 + 450, window.countAt(1_000));
    }

    @Test
    void aSynchronizedTreeMapScannedWithoutItsLockThrowsWhenAKeyIsAdded() {
        SynchronizedTreeMapWindow window = treeMapWith(100, 200, 300);

        assertThrows(ConcurrentModificationException.class,
                () -> window.countWithoutTheLock(1_000, () -> runInAnotherThread(() -> window.record(50))));
    }

    /**
     * Raising an existing count is not a change to the map's shape, so the scan does not notice it and
     * reads the count without the lock. The exception is a best-effort check, not a guard.
     */
    @Test
    void withoutTheLockAChangedCountGoesUnnoticed() {
        SynchronizedTreeMapWindow window = treeMapWith(100, 200, 300);

        assertDoesNotThrow(() -> window.countWithoutTheLock(1_000, () -> runInAnotherThread(() -> window.record(300))));
    }

    @Test
    void holdingTheLockKeepsTheScanWholeAndMakesRecordersWait() throws InterruptedException {
        SynchronizedTreeMapWindow window = treeMapWith(100, 200, 300);
        AtomicReference<Thread> recorder = new AtomicReference<>();
        AtomicReference<Thread.State> stateDuringScan = new AtomicReference<>();

        long counted = window.countHoldingTheLock(1_000, () -> {
            recorder.set(startInAnotherThread(() -> {
                window.record(50);
                window.record(900);
            }));
            stateDuringScan.set(recorder.get().getState());
        });
        recorder.get().join();

        assertEquals(3, counted, "the scan holds the lock, so nothing is added while it runs");
        assertEquals(Thread.State.BLOCKED, stateDuringScan.get());
        assertEquals(5, window.countHoldingTheLock(1_000));
    }

    @Test
    void mainRuns() throws InterruptedException {
        ConcurrentSkipListMapExample.main(new String[0]);
    }
}
