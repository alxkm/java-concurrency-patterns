package org.alxkm.patterns.collections;

import org.alxkm.patterns.collections.ConcurrentHashMapExample.Cache;
import org.alxkm.patterns.collections.ConcurrentHashMapExample.Caller;
import org.alxkm.patterns.collections.ConcurrentHashMapExample.CheckThenLoadCache;
import org.alxkm.patterns.collections.ConcurrentHashMapExample.ComputeIfAbsentCache;
import org.alxkm.patterns.collections.ConcurrentHashMapExample.FutureCache;
import org.alxkm.patterns.collections.ConcurrentHashMapExample.GatedLoader;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.alxkm.patterns.collections.ConcurrentHashMapExample.dependingOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ConcurrentHashMapExample}: a cache of slow loads filled by check-then-load, by
 * computeIfAbsent and by a map of Futures.
 * <p>
 * Loads go through a {@link GatedLoader}, so a test can hold a load open and look at the other callers
 * meanwhile. "Aa" and "BB" share a hash code and so a bin. The timeout runs each test on a separate
 * thread, so a caller that never gets the value fails the test instead of hanging the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentHashMapExampleTest {

    static Stream<Arguments> everyCache() {
        return Stream.of(
                Arguments.of("check, then load", (Function<Function<String, String>, Cache<String, String>>) CheckThenLoadCache::new),
                Arguments.of("computeIfAbsent", (Function<Function<String, String>, Cache<String, String>>) ComputeIfAbsentCache::new),
                Arguments.of("future", (Function<Function<String, String>, Cache<String, String>>) FutureCache::new));
    }

    static Stream<Arguments> cachesThatLoadOnce() {
        return everyCache().skip(1);
    }

    private static void awaitState(Caller caller, Thread.State state) throws InterruptedException {
        Await.until(caller.thread().getName() + " to be " + state, () -> caller.state() == state);
    }

    private static void awaitLoads(GatedLoader loader, int count) throws InterruptedException {
        Await.until(count + " loads", () -> loader.loads().size() == count);
    }

    @Test
    void aaAndBbShareAHashCode() {
        assertEquals("Aa".hashCode(), "BB".hashCode());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyCache")
    void callersTakingTurnsGetOneLoad(String name, Function<Function<String, String>, Cache<String, String>> cacheOf)
            throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        loader.open();
        Cache<String, String> cache = cacheOf.apply(loader);

        assertEquals("value of Aa", cache.get("Aa"));
        assertEquals("value of Aa", cache.get("Aa"));
        assertEquals("value of BB", cache.get("BB"));
        assertEquals(List.of("Aa", "BB"), loader.loads());
    }

    @Test
    void checkThenLoadLoadsAKeyOnceForEveryCallerThatMissedIt() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new CheckThenLoadCache<>(loader);

        Caller first = new Caller(cache, "Aa");
        Caller second = new Caller(cache, "Aa");
        Caller third = new Caller(cache, "Aa");
        awaitLoads(loader, 3);
        loader.open();

        assertEquals("value of Aa", first.outcome());
        assertEquals("value of Aa", second.outcome());
        assertEquals("value of Aa", third.outcome());
        assertEquals(List.of("Aa", "Aa", "Aa"), loader.loads());
    }

    @Test
    void computeIfAbsentLoadsAKeyOnceWhileOtherCallersOfItAreBlocked() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new ComputeIfAbsentCache<>(loader);

        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller second = new Caller(cache, "Aa");
        awaitState(second, Thread.State.BLOCKED);
        assertEquals(List.of("Aa"), loader.loads());
        loader.open();

        assertEquals("value of Aa", first.outcome());
        assertEquals("value of Aa", second.outcome());
        assertEquals(List.of("Aa"), loader.loads());
    }

    @Test
    void computeIfAbsentBlocksACallerOfAnotherKeyInTheSameBin() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new ComputeIfAbsentCache<>(loader);

        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller other = new Caller(cache, "BB");
        awaitState(other, Thread.State.BLOCKED);
        assertEquals(List.of("Aa"), loader.loads(), "\"BB\" has not started loading");
        loader.open();

        assertEquals("value of Aa", first.outcome());
        assertEquals("value of BB", other.outcome());
        assertEquals(List.of("Aa", "BB"), loader.loads());
    }

    /**
     * A thread waiting to enter a synchronized block does not react to an interrupt. The caller stays
     * BLOCKED, and once the load ends it returns the value with its interrupt still pending.
     */
    @Test
    void aCallerBlockedInComputeIfAbsentIgnoresAnInterrupt() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new ComputeIfAbsentCache<>(loader);
        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller second = new Caller(cache, "Aa");
        awaitState(second, Thread.State.BLOCKED);

        second.thread().interrupt();
        second.thread().join(200);

        assertEquals(Thread.State.BLOCKED, second.state(), "still waiting for the lock");
        loader.open();
        assertEquals("value of Aa", first.outcome());
        assertEquals("value of Aa", second.outcome());
    }

    @Test
    void computeIfAbsentThrowsWhenALoadAsksForAKeyInTheSameBin() {
        AtomicReference<Cache<String, String>> cache = new AtomicReference<>();
        cache.set(new ComputeIfAbsentCache<>(dependingOn("BB", cache)));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> cache.get().get("Aa"));
        assertEquals("Recursive update", e.getMessage());
    }

    @Test
    void theFutureCacheLoadsAKeyOnceWhileOtherCallersOfItWait() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new FutureCache<>(loader);

        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller second = new Caller(cache, "Aa");
        awaitState(second, Thread.State.WAITING);
        assertEquals(List.of("Aa"), loader.loads());
        loader.open();

        assertEquals("value of Aa", first.outcome());
        assertSame(first.outcome(), second.outcome(), "both callers get the one loaded value");
        assertEquals(List.of("Aa"), loader.loads());
    }

    /**
     * Both callers find no Future and wait for each other before going on, so both reach putIfAbsent.
     * Only the first puts its Future in and loads, the second waits on it, and a later caller finds the
     * Future that ran.
     */
    @Test
    void twoCallersThatMissTogetherStillGetOneLoad() throws InterruptedException {
        CyclicBarrier bothMissed = new CyclicBarrier(2);
        GatedLoader loader = new GatedLoader();
        loader.open();
        Cache<String, String> cache = new FutureCache<>(loader, () -> {
            try {
                bothMissed.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("the other caller did not miss", e);
            }
        });

        Caller first = new Caller(cache, "Aa");
        Caller second = new Caller(cache, "Aa");

        assertEquals("value of Aa", first.outcome());
        assertEquals("value of Aa", second.outcome());
        assertEquals(List.of("Aa"), loader.loads());

        Caller later = new Caller(cache, "Aa");
        later.thread().join(5_000);
        assertEquals(Thread.State.TERMINATED, later.state(), "a later caller waits on a Future that nobody runs");
        assertEquals("value of Aa", later.outcome());
        assertEquals(List.of("Aa"), loader.loads());
    }

    @Test
    void theFutureCacheLoadsKeysInTheSameBinAtTheSameTime() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new FutureCache<>(loader);

        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller other = new Caller(cache, "BB");
        awaitLoads(loader, 2);
        assertEquals(List.of("Aa", "BB"), loader.loads(), "\"BB\" loads while \"Aa\" is still loading");
        loader.open();

        assertEquals("value of Aa", first.outcome());
        assertEquals("value of BB", other.outcome());
    }

    @Test
    void aCallerWaitingInTheFutureCacheCanBeInterrupted() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new FutureCache<>(loader);
        Caller first = new Caller(cache, "Aa");
        awaitLoads(loader, 1);
        Caller second = new Caller(cache, "Aa");
        awaitState(second, Thread.State.WAITING);

        second.thread().interrupt();

        assertInstanceOf(InterruptedException.class, second.outcome());
        loader.open();
        assertEquals("value of Aa", first.outcome(), "the load goes on for the caller that started it");
        assertEquals("value of Aa", cache.get("Aa"));
        assertEquals(List.of("Aa"), loader.loads());
    }

    @Test
    void theFutureCacheLetsALoadAskForAnotherKey() throws InterruptedException {
        AtomicReference<Cache<String, String>> cache = new AtomicReference<>();
        cache.set(new FutureCache<>(dependingOn("BB", cache)));

        assertEquals("value of Aa, using value of BB", cache.get().get("Aa"));
        assertEquals("value of BB", cache.get().get("BB"));
    }

    /**
     * The first load fails while a second caller waits for it. Both see the failure, and the next call
     * loads again instead of getting the old failure.
     */
    @Test
    void theFutureCacheDoesNotKeepAFailedLoad() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        Cache<String, String> cache = new FutureCache<>(key -> {
            if (attempts.incrementAndGet() == 1) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("no connection");
            }
            return "value of " + key;
        });

        Caller first = new Caller(cache, "Aa");
        Await.until("the first load", () -> attempts.get() == 1);
        Caller second = new Caller(cache, "Aa");
        awaitState(second, Thread.State.WAITING);
        release.countDown();

        assertEquals("no connection", assertInstanceOf(IllegalStateException.class, first.outcome()).getMessage());
        assertEquals("no connection", assertInstanceOf(IllegalStateException.class, second.outcome()).getMessage());
        assertEquals("value of Aa", cache.get("Aa"));
        assertEquals("value of Aa", cache.get("Aa"));
        assertEquals(2, attempts.get(), "one failed load, one that worked, then a hit");
    }

    /** Many threads ask for the same few keys in different orders. Every key is still loaded once. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cachesThatLoadOnce")
    void underContentionEachKeyIsLoadedOnce(String name, Function<Function<String, String>, Cache<String, String>> cacheOf)
            throws InterruptedException {
        int keys = 200;
        AtomicIntegerArray loads = new AtomicIntegerArray(keys);
        Cache<String, String> cache = cacheOf.apply(key -> {
            loads.incrementAndGet(Integer.parseInt(key));
            Thread.yield();
            return "value of " + key;
        });
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> callers = new ArrayList<>();
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        for (int t = 0; t < threads; t++) {
            List<Integer> order = new ArrayList<>();
            for (int k = 0; k < keys; k++) {
                order.add(k);
            }
            Collections.shuffle(order);
            Thread caller = new Thread(() -> {
                try {
                    start.await();
                    for (int k : order) {
                        assertEquals("value of " + k, cache.get(String.valueOf(k)));
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            caller.setDaemon(true);
            caller.start();
            callers.add(caller);
        }
        start.countDown();
        for (Thread caller : callers) {
            caller.join();
        }

        assertTrue(failures.isEmpty(), () -> "callers failed: " + failures);
        for (int k = 0; k < keys; k++) {
            assertEquals(1, loads.get(k), "loads of key " + k);
        }
    }

    @Test
    void mainRuns() throws InterruptedException {
        ConcurrentHashMapExample.main(new String[0]);
    }
}
