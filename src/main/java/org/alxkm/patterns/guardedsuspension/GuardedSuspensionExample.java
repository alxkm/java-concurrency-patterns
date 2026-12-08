package org.alxkm.patterns.guardedsuspension;

import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Guarded suspension: a method that can act only when a condition holds waits until it does, then acts.
 * The check, the wait and the action all happen under one lock.
 * <p>
 * The pattern's usual example is a request queue: take() can remove a request only when there is one.
 * Doug Lea lists three things a method can do when its precondition does not hold:
 * <ul>
 *   <li><b>Balk:</b> give up at once. {@link RequestQueue#poll()} returns empty.</li>
 *   <li><b>Wait:</b> guarded suspension proper. {@link RequestQueue#take()} waits for a request.</li>
 *   <li><b>Wait a while:</b> {@link RequestQueue#poll(long, TimeUnit)} waits up to a timeout, then
 *   balks.</li>
 * </ul>
 * Two mistakes, each next to the right code:
 * <ul>
 *   <li><b>The guard and the action apart.</b> {@link RequestQueue#takeInTwoSteps} waits for a request
 *   in one synchronized block and removes it in another. Between the two the lock is free. Another
 *   consumer can take the request this one saw, and removeFirst() throws. The guard is true only while
 *   the lock under which it was checked is still held.</li>
 *   <li><b>A timeout that starts again.</b> {@link RequestQueue#pollWaitingInALoop} calls wait(timeout)
 *   in the usual while loop. Each wait is bounded, the whole is not. When a wait times out, the loop
 *   finds the queue still empty and waits again, for ever. The timed poll counts down to one deadline
 *   instead and waits only for the time left, however often it is woken.</li>
 * </ul>
 * The rest is the usual for wait and notifyAll, as in
 * {@link org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.MonitorGate}: a private lock, a while
 * loop around wait(), and InterruptedException passed to the caller. The earlier version of this class
 * did not pass it on. It caught it, set the flag again and went round its loop, where wait() throws at
 * once, so an interrupted waiter spun until it was signalled. It also synchronized on the object itself
 * and had no action, only a flag.
 * <p>
 * java.util.concurrent.BlockingQueue gives all three as poll(), take() and poll(timeout, unit). This is
 * what they do inside.
 */
public final class GuardedSuspensionExample {

    private GuardedSuspensionExample() {
    }

    /**
     * Requests in arrival order, taken by any number of consumers.
     *
     * @param <T> the request type.
     */
    public static final class RequestQueue<T> {
        private final Object lock = new Object(); // private: nobody else can hold it or notify on it
        private final Deque<T> requests = new ArrayDeque<>(); // guarded by lock

        public void put(T request) {
            Objects.requireNonNull(request, "request");
            synchronized (lock) {
                requests.addLast(request);
                lock.notifyAll();
            }
        }

        /** Balks: the oldest request, or empty at once if there is none. */
        public Optional<T> poll() {
            synchronized (lock) {
                return Optional.ofNullable(requests.pollFirst());
            }
        }

        /**
         * Waits until there is a request, then takes it, without letting go of the lock in between.
         *
         * @throws InterruptedException if interrupted while waiting; nothing is taken then.
         */
        public T take() throws InterruptedException {
            synchronized (lock) {
                while (requests.isEmpty()) { // a loop: wait() can return with the queue still empty
                    lock.wait(); // lets go of the lock while waiting, holds it again on return
                }
                return requests.removeFirst();
            }
        }

        /**
         * Waits at most {@code timeout} for a request. Every wakeup waits only for the time left until
         * one deadline, so being woken for nothing does not make it wait longer.
         *
         * @return the oldest request, or empty if none came in time.
         * @throws InterruptedException if interrupted while waiting; nothing is taken then.
         */
        public Optional<T> poll(long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (lock) {
                while (requests.isEmpty()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return Optional.empty();
                    }
                    TimeUnit.NANOSECONDS.timedWait(lock, left); // lock.wait() for at most what is left
                }
                return Optional.of(requests.removeFirst());
            }
        }

        /**
         * The guard and the action in two synchronized blocks. {@code afterGuard} runs between them,
         * with no lock held, which is where another consumer can take the request.
         *
         * @throws NoSuchElementException if the request it waited for was taken meanwhile.
         */
        public T takeInTwoSteps(Runnable afterGuard) throws InterruptedException {
            synchronized (lock) {
                while (requests.isEmpty()) {
                    lock.wait();
                }
            }
            afterGuard.run();
            synchronized (lock) {
                return requests.removeFirst();
            }
        }

        /**
         * wait(timeout) in the usual while loop. The timeout bounds each wait, not the whole: on an
         * empty queue this waits until a request comes, however long that takes, and never returns empty.
         */
        public Optional<T> pollWaitingInALoop(long timeoutMillis) throws InterruptedException {
            synchronized (lock) {
                while (requests.isEmpty()) {
                    lock.wait(timeoutMillis);
                }
                return Optional.of(requests.removeFirst());
            }
        }

        public int size() {
            synchronized (lock) {
                return requests.size();
            }
        }

        /**
         * Wakes every waiter without adding a request. To a waiter this looks like a spurious wakeup,
         * or a notifyAll() meant for somebody else.
         */
        void nudge() {
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    /** How many times the thread has gone into WAITING or TIMED_WAITING so far. */
    static long waits(Thread thread) {
        return ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId()).getWaitedCount();
    }

    public static void main(String[] args) throws InterruptedException {
        RequestQueue<String> queue = new RequestQueue<>();
        System.out.println("poll() on an empty queue balks at once: " + queue.poll());

        AtomicInteger nudges = new AtomicInteger();
        Thread nudger = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                queue.nudge();
                nudges.incrementAndGet();
                LockSupport.parkNanos(1_000_000);
            }
        }, "nudger");
        nudger.setDaemon(true);
        nudger.start();
        long start = System.nanoTime();
        Optional<String> nothing = queue.poll(200, TimeUnit.MILLISECONDS);
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        nudger.interrupt();
        nudger.join();
        System.out.println("poll(200 ms) on an empty queue while another thread called notifyAll() "
                + nudges.get() + " times: " + nothing + " after " + took + " ms");

        queue.put("request-1");
        AtomicReference<Optional<String>> other = new AtomicReference<>();
        try {
            queue.takeInTwoSteps(() -> other.set(queue.poll()));
        } catch (NoSuchElementException e) {
            System.out.println("Guard and action apart: another consumer took " + other.get().orElseThrow()
                    + " between them, and removeFirst() threw " + e.getClass().getSimpleName());
        }

        AtomicReference<Optional<String>> late = new AtomicReference<>();
        Thread looping = new Thread(() -> {
            try {
                late.set(queue.pollWaitingInALoop(20));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "looping");
        looping.setDaemon(true);
        looping.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (waits(looping) < 5 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        long timedOut = waits(looping) - 1;
        queue.put("request-2");
        looping.join();
        System.out.println("wait(20 ms) in a while loop: " + timedOut + " timeouts later it was still waiting,"
                + " and returned only when a request came: " + late.get());
    }
}
