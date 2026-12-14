package org.alxkm.patterns.collections;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * ConcurrentSkipListSet as the pending timeouts of a server: kept sorted by due time, cancelled with
 * remove(), and fired by taking the earliest one that is due. Many threads schedule, cancel and fire at
 * once, and no lock is taken.
 * <ul>
 *   <li><b>The order is the equality.</b> The set does not call equals(): two elements the comparator
 *   calls equal are the same element. Ordered by due time only, a second timeout due at the same moment
 *   is not added (add() returns false, and nobody looks), and cancelling it removes the first one. Ties
 *   have to be broken by something unique, here the order of scheduling.</li>
 *   <li><b>Peek, then remove, is two steps.</b> {@link Timeouts#takeDueWithFirstThenRemove(long)} looks
 *   at first(), checks it is due, and removes it without looking at what remove() returned. Two threads
 *   that see the same first() both fire it, and a timeout cancelled in between fires anyway. isEmpty()
 *   followed by first() has the same gap: another thread takes the last timeout and first() throws
 *   NoSuchElementException. If you must peek, the result of remove() is the claim: it is true for one
 *   thread only.</li>
 *   <li><b>One call does it.</b> {@link Timeouts#takeDue(long)} is headSet(due by now).pollFirst(): the
 *   view holds only the timeouts that are due, and pollFirst() removes the earliest of them and returns
 *   it to exactly one caller, retrying inside if another thread got there first. A cancel and a take of
 *   the same timeout are both remove() underneath, so exactly one of them wins.</li>
 * </ul>
 * The JDK's DelayQueue keeps timeouts too and its take() waits until one is due, but it is a heap: a
 * cancel is remove(Object), a linear scan. The skip list cancels in log time and never blocks, so the
 * thread that fires timeouts has to come back to look, as a server's event loop does anyway.
 */
public final class ConcurrentSkipListSetExample {

    private ConcurrentSkipListSetExample() {
    }

    /**
     * Something to run at a given time.
     *
     * @param dueAt when it is due, in milliseconds of some clock.
     * @param seq   the order in which it was scheduled; unique within one {@link Timeouts}.
     * @param name  what it is, for printing.
     */
    public record Timeout(long dueAt, long seq, String name) {
        @Override
        public String toString() {
            return name + "@" + dueAt;
        }
    }

    /**
     * Broken: two timeouts due at the same time compare equal, so the set keeps only one of them.
     */
    public static final Comparator<Timeout> BY_DUE_TIME_ONLY = Comparator.comparingLong(Timeout::dueAt);

    /**
     * By due time, and among timeouts due at the same time by the order they were scheduled in, so no two
     * timeouts compare equal.
     */
    public static final Comparator<Timeout> BY_DUE_TIME_THEN_SCHEDULING_ORDER =
            BY_DUE_TIME_ONLY.thenComparingLong(Timeout::seq);

    /**
     * Pending timeouts, safe to schedule, cancel and take from any number of threads.
     */
    public static final class Timeouts {
        private final ConcurrentSkipListSet<Timeout> pending;
        private final AtomicLong scheduled = new AtomicLong();

        public Timeouts() {
            this(BY_DUE_TIME_THEN_SCHEDULING_ORDER);
        }

        /**
         * @param order how to sort the timeouts. It also decides which two are the same timeout.
         */
        public Timeouts(Comparator<Timeout> order) {
            pending = new ConcurrentSkipListSet<>(order);
        }

        /**
         * @param dueAt when the timeout is due.
         * @param name  what it is.
         * @return the timeout, to cancel it with. Ordered by due time only, it may not be in the set at all.
         */
        public Timeout schedule(long dueAt, String name) {
            Timeout timeout = new Timeout(dueAt, scheduled.incrementAndGet(), name);
            pending.add(timeout);
            return timeout;
        }

        /**
         * @param timeout what {@link #schedule} returned.
         * @return true if this call cancelled it; false if it had already been taken or cancelled.
         */
        public boolean cancel(Timeout timeout) {
            return pending.remove(timeout);
        }

        /**
         * Takes the earliest timeout that is due by {@code now}. Each timeout goes to exactly one caller,
         * and never after a cancel that returned true.
         *
         * @param now the current time.
         * @return the timeout to fire, or empty if none is due.
         */
        public Optional<Timeout> takeDue(long now) {
            return Optional.ofNullable(pending.headSet(new Timeout(now, Long.MAX_VALUE, ""), true).pollFirst());
        }

        /**
         * Broken: peeks at first(), then removes it and ignores whether the remove did anything. Two
         * callers can take the same timeout, a cancelled timeout can still be taken, and first() can throw
         * NoSuchElementException after isEmpty() said false.
         *
         * @param now the current time.
         * @return the timeout to fire, or empty if none is due.
         */
        public Optional<Timeout> takeDueWithFirstThenRemove(long now) {
            return takeDueWithFirstThenRemove(now, () -> { });
        }

        /**
         * @param betweenFirstAndRemove runs after the earliest timeout is found due and before it is
         *                              removed; the tests and the demo take or cancel it there.
         */
        Optional<Timeout> takeDueWithFirstThenRemove(long now, Runnable betweenFirstAndRemove) {
            if (pending.isEmpty()) {
                return Optional.empty();
            }
            Timeout first = pending.first();
            if (first.dueAt() > now) {
                return Optional.empty();
            }
            betweenFirstAndRemove.run();
            pending.remove(first);
            return Optional.of(first);
        }

        /**
         * @return the pending timeouts, earliest first. Taken while others may change the set, so it may
         * miss changes made during the copy.
         */
        public List<Timeout> pending() {
            return List.copyOf(pending);
        }
    }

    /**
     * What happened when threads that take due timeouts raced a thread that cancels every other one.
     *
     * @param fired            timeouts taken, counting repeats.
     * @param cancelled        cancels that returned true.
     * @param firedTwice       takes of a timeout that had been taken already.
     * @param firedAfterCancel timeouts taken although a cancel of them returned true.
     * @param lost             timeouts neither taken nor cancelled.
     * @param noSuchElement    takes that threw NoSuchElementException.
     */
    record Race(int fired, int cancelled, int firedTwice, int firedAfterCancel, int lost, int noSuchElement) {
        @Override
        public String toString() {
            return "fired " + fired + ", cancelled " + cancelled + ", fired twice " + firedTwice
                    + ", fired after a cancel " + firedAfterCancel + ", lost " + lost
                    + ", NoSuchElementException " + noSuchElement;
        }
    }

    /**
     * Schedules {@code count} timeouts, all due, then lets {@code takers} threads take them, earliest
     * first, until none is left, while one more thread cancels every other one, latest first. The two
     * meet somewhere in the middle.
     *
     * @param count  how many timeouts.
     * @param takers how many threads take.
     * @param take   one take, given the timeouts.
     * @return what happened.
     * @throws InterruptedException if interrupted while waiting for the threads.
     */
    static Race race(int count, int takers, Function<Timeouts, Optional<Timeout>> take) throws InterruptedException {
        Timeouts timeouts = new Timeouts();
        List<Timeout> all = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            all.add(timeouts.schedule(i, "t" + i));
        }
        Queue<Timeout> fired = new ConcurrentLinkedQueue<>();
        Set<Timeout> cancelled = ConcurrentHashMap.newKeySet();
        AtomicInteger noSuchElement = new AtomicInteger();
        // The takers wait until the canceller runs; released together, they finished before it got going.
        CountDownLatch cancellerRuns = new CountDownLatch(1);

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < takers; i++) {
            threads.add(Thread.ofPlatform().name("taker-" + i).daemon().start(() -> {
                await(cancellerRuns);
                while (true) {
                    try {
                        Optional<Timeout> taken = take.apply(timeouts);
                        if (taken.isEmpty()) {
                            return;
                        }
                        fired.add(taken.get());
                    } catch (NoSuchElementException e) {
                        noSuchElement.incrementAndGet();
                    }
                }
            }));
        }
        threads.add(Thread.ofPlatform().name("canceller").daemon().start(() -> {
            cancellerRuns.countDown();
            for (int i = all.size() - 1; i >= 0; i -= 2) {
                if (timeouts.cancel(all.get(i))) {
                    cancelled.add(all.get(i));
                }
            }
        }));
        for (Thread thread : threads) {
            thread.join();
        }

        Set<Timeout> firedOnce = new HashSet<>(fired);
        int firedAfterCancel = (int) firedOnce.stream().filter(cancelled::contains).count();
        Set<Timeout> accounted = new HashSet<>(firedOnce);
        accounted.addAll(cancelled);
        return new Race(fired.size(), cancelled.size(), fired.size() - firedOnce.size(), firedAfterCancel,
                count - accounted.size(), noSuchElement.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the race did not start");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted before the race", e);
        }
    }

    /**
     * Runs the task in a new thread and waits for it, so it happens in the middle of what the caller is
     * doing, from another thread.
     */
    static void runInAnotherThread(Runnable task) {
        Thread thread = Thread.ofPlatform().name("another").start(task);
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for " + thread.getName(), e);
        }
    }

    private static String show(Optional<Timeout> taken) {
        return taken.map(Timeout::toString).orElse("nothing");
    }

    public static void main(String[] args) throws InterruptedException {
        Timeouts timeouts = new Timeouts();
        timeouts.schedule(300, "c");
        timeouts.schedule(100, "a");
        Timeout b = timeouts.schedule(200, "b");
        timeouts.schedule(200, "b2");
        System.out.println("Scheduled c, a, b, b2; pending, earliest first: " + timeouts.pending());
        System.out.println("At 150: takes " + show(timeouts.takeDue(150)) + ", then " + show(timeouts.takeDue(150))
                + "  <- b is not due yet");
        System.out.println("Cancel b: " + timeouts.cancel(b) + "; again: " + timeouts.cancel(b)
                + "; pending " + timeouts.pending());

        Timeouts byDueTimeOnly = new Timeouts(BY_DUE_TIME_ONLY);
        Timeout x = byDueTimeOnly.schedule(500, "x");
        Timeout y = byDueTimeOnly.schedule(500, "y");
        System.out.println("Ordered by due time only, scheduled x and y at 500: pending " + byDueTimeOnly.pending()
                + "  <- y equals x as far as the set knows");
        System.out.println("  cancel y: " + byDueTimeOnly.cancel(y) + ", pending " + byDueTimeOnly.pending()
                + ", at 500 takes " + show(byDueTimeOnly.takeDue(500)) + "  <- cancelling y cancelled " + x);

        Timeouts peeked = new Timeouts();
        peeked.schedule(100, "job");
        List<Optional<Timeout>> other = new ArrayList<>();
        Optional<Timeout> mine = peeked.takeDueWithFirstThenRemove(100,
                () -> runInAnotherThread(() -> other.add(peeked.takeDueWithFirstThenRemove(100))));
        System.out.println("first(), then remove(), another thread takes in between: it got " + show(other.get(0))
                + ", this thread got " + show(mine) + "  <- fired twice");

        Timeouts cancelledMeanwhile = new Timeouts();
        Timeout job = cancelledMeanwhile.schedule(100, "job");
        boolean[] cancelSaid = new boolean[1];
        Optional<Timeout> taken = cancelledMeanwhile.takeDueWithFirstThenRemove(100,
                () -> runInAnotherThread(() -> cancelSaid[0] = cancelledMeanwhile.cancel(job)));
        System.out.println("first(), then remove(), cancelled in between: cancel returned " + cancelSaid[0]
                + ", and the take still got " + show(taken));

        int count = 20_000;
        System.out.println("4 threads take " + count + " due timeouts while another cancels every other one:");
        System.out.println("  headSet(due).pollFirst(): " + race(count, 4, t -> t.takeDue(Long.MAX_VALUE)));
        System.out.println("  first(), then remove():   "
                + race(count, 4, t -> t.takeDueWithFirstThenRemove(Long.MAX_VALUE)) + "  (varies from run to run)");
    }
}
