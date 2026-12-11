package org.alxkm.patterns.collections;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * A cache of slow loads on a ConcurrentHashMap, and three ways to fill it.
 * <p>
 * Reading is the easy part: {@code get} takes no lock, so a hit never waits. The question is what
 * happens on a miss, when several threads ask for a key that is not there yet.
 * <ul>
 *   <li>{@link CheckThenLoadCache}: get, load if missing, put. Each call is thread-safe, the three
 *   together are not. Every caller that misses the key before the first put loads it again, so a slow or
 *   costly load, such as a database query, runs once per caller, which is what the cache was meant to
 *   stop. putIfAbsent instead of put would make the callers share one value, but they would still all
 *   load it.</li>
 *   <li>{@link ComputeIfAbsentCache}: {@code computeIfAbsent(key, loader)} loads each key once. It does
 *   so by running the load while it holds the lock of the key's bin, a slot of the table that other keys
 *   share. So while a key loads, a caller of any key in the same bin is BLOCKED, not only callers of that
 *   key. A thread BLOCKED on a lock ignores interrupts. A load that asks the map for another key in the
 *   same bin throws IllegalStateException("Recursive update"). The javadoc asks for a function that is
 *   short and simple and does not change the map; for such a function it is the right tool.</li>
 *   <li>{@link FutureCache}, the Memoizer of Java Concurrency in Practice: the map holds a Future per
 *   key. Putting it in takes a moment under the lock. The load runs afterwards, outside any lock, on the
 *   thread that put the Future in. Other callers of the key wait on the Future, and an interrupt gets
 *   them out. Keys in the same bin load at the same time, and a load may ask the cache for other keys. A
 *   failed load is removed, so the next caller tries again instead of getting the same failure for
 *   ever.</li>
 * </ul>
 * None of them lets a load ask, directly or through other keys, for its own key. In the future cache it
 * would wait for itself for ever.
 * <p>
 * The example uses "Aa" and "BB": different strings with the same hash code, 2112, so they always share
 * a bin.
 */
public class ConcurrentHashMapExample {

    /** A cache that loads a value the first time its key is asked for. */
    public interface Cache<K, V> {
        V get(K key) throws InterruptedException;
    }

    /** Broken: get, load if missing, put. */
    public static final class CheckThenLoadCache<K, V> implements Cache<K, V> {
        private final ConcurrentHashMap<K, V> values = new ConcurrentHashMap<>();
        private final Function<? super K, ? extends V> loader;

        public CheckThenLoadCache(Function<? super K, ? extends V> loader) {
            this.loader = Objects.requireNonNull(loader);
        }

        /** Every caller that misses the key before the first put loads it. */
        @Override
        public V get(K key) {
            V value = values.get(key);
            if (value == null) {
                value = loader.apply(key);
                values.put(key, value);
            }
            return value;
        }
    }

    /** Loads each key once, holding the lock of the key's bin while it loads. */
    public static final class ComputeIfAbsentCache<K, V> implements Cache<K, V> {
        private final ConcurrentHashMap<K, V> values = new ConcurrentHashMap<>();
        private final Function<? super K, ? extends V> loader;

        public ComputeIfAbsentCache(Function<? super K, ? extends V> loader) {
            this.loader = Objects.requireNonNull(loader);
        }

        @Override
        public V get(K key) {
            return values.computeIfAbsent(key, loader);
        }
    }

    /** Loads each key once, outside any lock: the map holds a Future per key. */
    public static final class FutureCache<K, V> implements Cache<K, V> {
        private final ConcurrentHashMap<K, Future<V>> futures = new ConcurrentHashMap<>();
        private final Function<? super K, ? extends V> loader;
        private final Runnable afterMiss;

        public FutureCache(Function<? super K, ? extends V> loader) {
            this(loader, () -> { });
        }

        /** As {@link #FutureCache(Function)}, running the hook after a caller has found no Future. */
        FutureCache(Function<? super K, ? extends V> loader, Runnable afterMiss) {
            this.loader = Objects.requireNonNull(loader);
            this.afterMiss = Objects.requireNonNull(afterMiss);
        }

        /**
         * Returns the value, loading it if no caller has. Waits while another caller loads it.
         *
         * @throws InterruptedException if interrupted while another caller loads the key.
         */
        @Override
        public V get(K key) throws InterruptedException {
            Future<V> future = futures.get(key);
            if (future == null) {
                afterMiss.run();
                // Two callers can both get here. putIfAbsent puts the first Future in and gives the second
                // caller that Future to wait on. put would give it back too, but leave the second caller's
                // Future in the map, one that nobody runs, and every later caller would wait for ever.
                FutureTask<V> task = new FutureTask<>(() -> loader.apply(key));
                future = futures.putIfAbsent(key, task);
                if (future == null) {
                    future = task;
                    task.run();
                }
            }
            try {
                return future.get();
            } catch (ExecutionException e) {
                // Remove this failed Future only. remove(key) could drop a new load another caller has
                // started since.
                futures.remove(key, future);
                throw unchecked(e.getCause()); // NOPMD PreserveStackTrace: the load's own exception, with its own trace
            }
        }

        private static RuntimeException unchecked(Throwable cause) {
            if (cause instanceof RuntimeException runtime) {
                return runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            return new IllegalStateException(cause);
        }
    }

    /** A loader whose loads wait until it is opened. It remembers every key it was asked to load. */
    static final class GatedLoader implements Function<String, String> {
        private final CountDownLatch gate = new CountDownLatch(1);
        private final List<String> loads = new CopyOnWriteArrayList<>();

        @Override
        public String apply(String key) {
            loads.add(key);
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while loading " + key, e);
            }
            return "value of " + key;
        }

        void open() {
            gate.countDown();
        }

        List<String> loads() {
            return List.copyOf(loads);
        }
    }

    /** A loader for which every key but {@code dependency} needs the cached value of {@code dependency}. */
    static Function<String, String> dependingOn(String dependency, AtomicReference<Cache<String, String>> cache) {
        return key -> {
            if (key.equals(dependency)) {
                return "value of " + key;
            }
            try {
                return "value of " + key + ", using " + cache.get().get(dependency);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while loading " + key, e);
            }
        };
    }

    /** A call to {@code cache.get(key)} on a thread of its own. */
    static final class Caller {
        private final Thread thread;
        private volatile Object outcome;

        Caller(Cache<String, String> cache, String key) {
            thread = new Thread(() -> {
                try {
                    outcome = cache.get(key);
                } catch (Throwable t) { // NOPMD AvoidCatchingThrowable: whatever the call threw is its outcome
                    outcome = t;
                }
            }, "caller of " + key);
            thread.setDaemon(true);
            thread.start();
        }

        Thread thread() {
            return thread;
        }

        Thread.State state() {
            return thread.getState();
        }

        /** Waits for the call to end and returns the value, or what the call threw. */
        Object outcome() throws InterruptedException {
            thread.join();
            return outcome;
        }
    }

    private static void waitFor(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("gave up waiting for " + what);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static String describe(Object outcome) {
        if (outcome instanceof Throwable t) {
            return t.getMessage() == null ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return String.valueOf(outcome);
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("Each load waits until the demo lets it finish. \"Aa\" and \"BB\" are different keys"
                + " with the same hash code, " + "Aa".hashCode() + ".");
        checkThenLoad();
        computeIfAbsent();
        futureCache();
    }

    private static void checkThenLoad() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new CheckThenLoadCache<>(loader);
        Caller first = new Caller(cache, "Aa");
        Caller second = new Caller(cache, "Aa");
        waitFor("both callers to load", () -> loader.loads().size() == 2);
        loader.open();
        first.outcome();
        second.outcome();
        System.out.println("Check, then load: two callers missed \"Aa\" and both loaded it, loads " + loader.loads());
    }

    private static void computeIfAbsent() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new ComputeIfAbsentCache<>(loader);
        Caller first = new Caller(cache, "Aa");
        waitFor("the first load", () -> loader.loads().size() == 1);
        Caller second = new Caller(cache, "Aa");
        Caller other = new Caller(cache, "BB");
        waitFor("both callers to block",
                () -> second.state() == Thread.State.BLOCKED && other.state() == Thread.State.BLOCKED);
        System.out.println("computeIfAbsent: while \"Aa\" loads, a second caller of \"Aa\" is " + second.state()
                + " and a caller of \"BB\" is " + other.state() + ", loads " + loader.loads());
        second.thread().interrupt();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        System.out.println("  the second caller, interrupted 50 ms ago, is still " + second.state());
        loader.open();
        System.out.println("  once the load ends: " + describe(first.outcome()) + ", " + describe(second.outcome())
                + ", " + describe(other.outcome()) + ", loads " + loader.loads());

        AtomicReference<Cache<String, String>> self = new AtomicReference<>();
        self.set(new ComputeIfAbsentCache<>(dependingOn("BB", self)));
        try {
            self.get().get("Aa");
        } catch (IllegalStateException e) {
            System.out.println("  a load of \"Aa\" that asks for \"BB\": " + describe(e));
        }
    }

    private static void futureCache() throws InterruptedException {
        GatedLoader loader = new GatedLoader();
        Cache<String, String> cache = new FutureCache<>(loader);
        Caller first = new Caller(cache, "Aa");
        waitFor("the first load", () -> loader.loads().size() == 1);
        Caller second = new Caller(cache, "Aa");
        Caller interrupted = new Caller(cache, "Aa");
        Caller other = new Caller(cache, "BB");
        waitFor("the callers of \"Aa\" to wait and \"BB\" to load",
                () -> second.state() == Thread.State.WAITING && interrupted.state() == Thread.State.WAITING
                        && loader.loads().size() == 2);
        System.out.println("Future cache: while \"Aa\" loads, other callers of \"Aa\" are " + second.state()
                + " and \"BB\" loads too, loads " + loader.loads());
        interrupted.thread().interrupt();
        System.out.println("  an interrupted caller of \"Aa\" leaves: " + describe(interrupted.outcome()));
        loader.open();
        System.out.println("  once the loads end: " + describe(first.outcome()) + ", " + describe(second.outcome())
                + ", " + describe(other.outcome()) + ", loads " + loader.loads());

        AtomicReference<Cache<String, String>> self = new AtomicReference<>();
        self.set(new FutureCache<>(dependingOn("BB", self)));
        System.out.println("  a load of \"Aa\" that asks for \"BB\": " + self.get().get("Aa"));

        AtomicInteger attempts = new AtomicInteger();
        Cache<String, String> flaky = new FutureCache<>(key -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("no connection");
            }
            return "value of " + key;
        });
        String firstTry;
        try {
            firstTry = flaky.get("Aa");
        } catch (IllegalStateException e) {
            firstTry = describe(e);
        }
        System.out.println("  a failed load is not kept: " + firstTry + ", then " + flaky.get("Aa"));
    }
}
