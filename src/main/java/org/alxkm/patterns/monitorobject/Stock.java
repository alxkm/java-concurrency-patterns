package org.alxkm.patterns.monitorobject;

import org.alxkm.diagnostics.DeadlockDetector;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A monitor object: a stock level whose state is private, behind one private lock, which every method
 * that touches the state holds. Callers need no locking of their own, and nobody outside can hold the
 * lock, so the class alone decides what happens under it.
 * <p>
 * Which is why it calls its listeners after it has let go of the lock: an open call. A listener is code
 * the stock level knows nothing about, and calling it under the lock hands that code the lock.
 * {@link NotifyingUnderTheLock} does that, and two things go wrong:
 * <ul>
 *   <li>A listener with a lock of its own, such as {@link Dashboard}, can deadlock with it. The
 *   stock level holds its lock and waits for the dashboard's; the dashboard's refresh() holds its own
 *   and waits for the stock level's. Neither class takes the two in a wrong order by itself, and
 *   neither can see the other's order: the cycle is only there once the listener is added.</li>
 *   <li>A slow listener keeps every caller waiting, even one that only wants to read the count.</li>
 * </ul>
 * Under the lock, the method changes the state and makes a {@link StockLevel.Change} to describe it;
 * after it, the method calls the listeners with that change. The list of listeners is a
 * CopyOnWriteArrayList, so it can be walked with no lock while another thread adds to it.
 * <p>
 * The price is order. Two threads that change the stock one after the other can call the listeners in
 * the other order, and a listener that calls back into the stock level from onChange() starts a new
 * round of calls before the first round has reached every listener. So a listener can hear of a change
 * after a newer one. Each change carries a version, and {@link Dashboard} ignores a change older than
 * what it shows.
 */
public final class Stock implements StockLevel {
    private static final long SLOW_LISTENER_MILLIS = 300;

    private static final int ROUNDS = 100_000;

    private final Object lock = new Object();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private Change current;

    /**
     * Creates a stock level.
     *
     * @param initial how many units there are to start with, at least 0.
     */
    public Stock(int initial) {
        if (initial < 0) {
            throw new IllegalArgumentException("initial stock below zero: " + initial);
        }
        this.current = new Change(0, initial);
    }

    @Override
    public boolean reserve(int quantity) {
        requirePositive(quantity);
        Change change;
        synchronized (lock) {
            if (quantity > current.available()) {
                return false;
            }
            change = new Change(current.version() + 1, current.available() - quantity);
            current = change;
        }
        tell(change); // an open call: this thread holds no lock while the listeners run
        return true;
    }

    @Override
    public void restock(int quantity) {
        requirePositive(quantity);
        Change change;
        synchronized (lock) {
            change = new Change(current.version() + 1, current.available() + quantity);
            current = change;
        }
        tell(change); // an open call
    }

    @Override
    public Change current() {
        synchronized (lock) {
            return current;
        }
    }

    @Override
    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    private void tell(Change change) {
        for (Listener listener : listeners) {
            listener.onChange(change);
        }
    }

    static void requirePositive(int quantity) {
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity must be at least 1: " + quantity);
        }
    }

    /**
     * Shows each problem on both stock levels: how long a reader waits while a slow listener runs, and
     * whether a dashboard and a stream of reservations deadlock.
     *
     * @param args not used.
     * @throws InterruptedException if the main thread is interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        System.out.println("A listener takes " + SLOW_LISTENER_MILLIS + " ms; another thread reads the count:");
        System.out.println("  Stock:                 " + readWhileAListenerIsSlow(new Stock(10)));
        System.out.println("  NotifyingUnderTheLock: " + readWhileAListenerIsSlow(new NotifyingUnderTheLock(10)));

        System.out.println("One thread reserves and restocks, another refreshes a dashboard, "
                + ROUNDS + " times each:");
        System.out.println("  Stock:                 " + reserveWhileTheDashboardRefreshes(new Stock(10)));
        System.out.println("  NotifyingUnderTheLock: " + reserveWhileTheDashboardRefreshes(new NotifyingUnderTheLock(10)));
    }

    private static String readWhileAListenerIsSlow(StockLevel stock) throws InterruptedException {
        CountDownLatch inTheListener = new CountDownLatch(1);
        stock.addListener(change -> {
            inTheListener.countDown();
            try {
                Thread.sleep(SLOW_LISTENER_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread reserving = Thread.ofPlatform().start(() -> stock.reserve(1));
        inTheListener.await();
        long start = System.nanoTime();
        int available = stock.current().available();
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        reserving.join();
        return "read " + available + " after " + waited + " ms";
    }

    private static String reserveWhileTheDashboardRefreshes(StockLevel stock) throws InterruptedException {
        Dashboard dashboard = Dashboard.of(stock);
        Thread reserving = Thread.ofPlatform().daemon().name("reserving").start(() -> {
            for (int i = 0; i < ROUNDS; i++) {
                stock.reserve(1);
                stock.restock(1);
            }
        });
        Thread refreshing = Thread.ofPlatform().daemon().name("refreshing").start(() -> {
            for (int i = 0; i < ROUNDS; i++) {
                dashboard.refresh();
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            reserving.join(50);
            refreshing.join(50);
            if (!reserving.isAlive() && !refreshing.isAlive()) {
                return "both finished, the dashboard shows " + dashboard.shown();
            }
            String cycle = deadlockAmong(reserving, refreshing);
            if (cycle != null) {
                // Threads blocked on a monitor cannot be interrupted. They are daemons, so the JVM can
                // still exit; in a server they would stay like this until it was restarted.
                return "deadlocked: " + cycle;
            }
        }
        return "still running after 10 s";
    }

    /**
     * Asks the JVM whether these threads are in a deadlock, and if so, says who waits for whom.
     */
    private static String deadlockAmong(Thread... threads) {
        long[] deadlocked = DeadlockDetector.deadlockedAmong(threads);
        if (deadlocked == null || deadlocked.length < threads.length) {
            return null;
        }
        StringBuilder cycle = new StringBuilder();
        for (Thread thread : threads) {
            ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
            if (!cycle.isEmpty()) {
                cycle.append("; ");
            }
            cycle.append(thread.getName()).append(" waits for a lock held by ").append(info.getLockOwnerName());
        }
        return cycle.toString();
    }
}
