package org.alxkm.patterns.monitorobject;

import org.alxkm.diagnostics.DeadlockDetector;
import org.alxkm.patterns.monitorobject.StockLevel.Change;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the stock level promises, and what calling listeners under its lock costs.
 * <p>
 * A gate listener holds a thread inside the listeners for as long as a test needs, so each order of
 * events is played exactly. The threads that end up in a deadlock are daemons and stay blocked: a
 * thread blocked on a monitor cannot be interrupted, which is part of what the tests show.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StockTest {

    private final List<Gate> gates = new CopyOnWriteArrayList<>();

    @AfterEach
    void openEveryGate() {
        gates.forEach(Gate::open);
    }

    @Test
    void reservesWhatThereIsAndRefusesMore() {
        Stock stock = new Stock(3);

        assertTrue(stock.reserve(2));
        assertFalse(stock.reserve(2), "only one left");
        assertEquals(new Change(1, 1), stock.current());
        stock.restock(4);
        assertEquals(new Change(2, 5), stock.current());
    }

    @Test
    void refusesQuantitiesBelowOneAndANegativeStart() {
        Stock stock = new Stock(1);

        assertThrows(IllegalArgumentException.class, () -> stock.reserve(0));
        assertThrows(IllegalArgumentException.class, () -> stock.restock(-1));
        assertThrows(IllegalArgumentException.class, () -> new Stock(-1));
        assertEquals(new Change(0, 1), stock.current());
    }

    @Test
    void everyListenerHearsOfEveryChangeButNotOfARefusal() {
        Stock stock = new Stock(2);
        List<Change> first = new ArrayList<>();
        List<Change> second = new ArrayList<>();
        stock.addListener(first::add);
        stock.addListener(second::add);

        stock.reserve(2);
        stock.reserve(1);
        stock.restock(3);

        List<Change> expected = List.of(new Change(1, 0), new Change(2, 3));
        assertEquals(expected, first);
        assertEquals(expected, second);
    }

    @Test
    void aSlowListenerDoesNotKeepAReaderWaiting() throws InterruptedException {
        assertEquals(new Change(1, 9), readWhileAListenerIsHeld(new Stock(10), stock -> stock.reserve(1)));
        assertEquals(new Change(1, 11), readWhileAListenerIsHeld(new Stock(10), stock -> stock.restock(1)));
    }

    /**
     * Holds a change inside the listeners and reads the stock level from another thread meanwhile.
     */
    private Change readWhileAListenerIsHeld(Stock stock, Consumer<Stock> change) throws InterruptedException {
        Gate gate = gate();
        stock.addListener(gate);
        Thread changing = daemon("changing", () -> change.accept(stock));
        gate.awaitEntered();

        AtomicReference<Change> read = new AtomicReference<>();
        Thread reading = daemon("reading", () -> read.set(stock.current()));
        reading.join(); // with the listener still held

        gate.open();
        changing.join();
        return read.get();
    }

    @Test
    void underTheLockASlowListenerKeepsAReaderWaiting() throws InterruptedException {
        NotifyingUnderTheLock stock = new NotifyingUnderTheLock(10);
        Gate gate = gate();
        stock.addListener(gate);
        Thread reserving = daemon("reserving", () -> stock.reserve(1));
        gate.awaitEntered();

        AtomicReference<Change> read = new AtomicReference<>();
        Thread reading = daemon("reading", () -> read.set(stock.current()));
        Await.until("the reader blocked on the stock's lock", () -> reading.getState() == Thread.State.BLOCKED);

        gate.open();
        reading.join();
        reserving.join();
        assertEquals(new Change(1, 9), read.get());
    }

    // A reservation is inside the listeners, held at a gate that comes before the dashboard. A refresh
    // takes the dashboard's lock and asks the stock level for the count. Then the gate opens and the
    // reservation goes on to the dashboard.

    @Test
    void aRefreshDuringTheListenersGoesThroughAndTheDashboardShowsTheNewest() throws InterruptedException {
        Stock stock = new Stock(10);
        Gate gate = gate();
        stock.addListener(gate);
        Dashboard dashboard = Dashboard.of(stock);
        Thread reserving = daemon("reserving", () -> stock.reserve(1));
        gate.awaitEntered();

        Thread refreshing = daemon("refreshing", dashboard::refresh);
        refreshing.join();
        assertEquals(9, dashboard.shown(), "the refresh got the count while the listeners were running");

        gate.open();
        reserving.join();
        assertEquals(9, dashboard.shown());
    }

    @Test
    void underTheLockARefreshDuringTheListenersDeadlocks() throws InterruptedException {
        NotifyingUnderTheLock stock = new NotifyingUnderTheLock(10);
        Gate gate = gate();
        stock.addListener(gate);
        Dashboard dashboard = Dashboard.of(stock);
        Thread reserving = daemon("reserving", () -> stock.reserve(1));
        gate.awaitEntered();

        Thread refreshing = daemon("refreshing", dashboard::refresh);
        Await.until("the refresh blocked on the stock's lock", () -> refreshing.getState() == Thread.State.BLOCKED);
        gate.open();

        Await.until("the JVM to find the two in a deadlock",
                () -> {
                    long[] found = DeadlockDetector.deadlockedAmong(reserving, refreshing);
                    return found != null && found.length == 2;
                });
        reserving.interrupt();
        refreshing.interrupt();
        assertNotNull(DeadlockDetector.deadlockedAmong(reserving, refreshing), "an interrupt does not get them out");
    }

    /**
     * A listener that restocks when the count runs low calls back into the stock level from onChange().
     * The restock tells every listener before the reservation that caused it has reached the dashboard,
     * so the dashboard hears of version 2 first and version 1 after it, and keeps version 2.
     */
    @Test
    void aListenerThatCallsBackMakesTheOthersHearOfChangesOutOfOrder() {
        Stock stock = new Stock(2);
        stock.addListener(change -> {
            if (change.available() < 2) {
                stock.restock(10);
            }
        });
        Dashboard dashboard = Dashboard.of(stock);
        List<Change> heard = new ArrayList<>();
        stock.addListener(heard::add);

        stock.reserve(1);

        assertEquals(List.of(new Change(2, 11), new Change(1, 1)), heard);
        assertEquals(11, dashboard.shown(), "the dashboard dropped version 1, which came after version 2");
        assertEquals(new Change(2, 11), stock.current());
    }

    @Test
    void manyThreadsReserveEachUnitOnceAndEveryVersionIsHeardOnce() throws InterruptedException {
        int units = 20_000;
        Stock stock = new Stock(units);
        Dashboard dashboard = Dashboard.of(stock);
        Set<Long> versions = ConcurrentHashMap.newKeySet();
        AtomicInteger heard = new AtomicInteger();
        stock.addListener(change -> {
            versions.add(change.version());
            heard.incrementAndGet();
        });
        AtomicInteger reserved = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            threads.add(daemon("reserving-" + t, () -> {
                while (stock.reserve(1)) {
                    reserved.incrementAndGet();
                }
            }));
        }
        threads.add(daemon("refreshing", () -> {
            while (stock.current().available() > 0) {
                dashboard.refresh();
            }
        }));
        for (Thread thread : threads) {
            thread.join();
        }

        assertEquals(units, reserved.get());
        assertEquals(units, heard.get());
        assertEquals(LongStream.rangeClosed(1, units).boxed().collect(Collectors.toSet()), versions);
        assertEquals(new Change(units, 0), stock.current());
        assertEquals(0, dashboard.shown());
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        Stock.main(new String[0]);
    }

    private Gate gate() {
        Gate gate = new Gate();
        gates.add(gate);
        return gate;
    }

    private static Thread daemon(String name, Runnable action) {
        return Thread.ofPlatform().daemon().name(name).start(action);
    }

    /** A listener that holds the first thread to reach it until the test opens it. */
    private static final class Gate implements StockLevel.Listener {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch open = new CountDownLatch(1);

        @Override
        public void onChange(Change change) {
            entered.countDown();
            try {
                open.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void awaitEntered() throws InterruptedException {
            assertTrue(entered.await(10, SECONDS), "nobody reached the gate");
        }

        void open() {
            open.countDown();
        }
    }
}
