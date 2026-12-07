package org.alxkm.antipatterns.busywaiting;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Waiting for another thread without burning a core, and without slipping back into a busy wait.
 * <p>
 * {@link BusyWaitingExample} spins on a volatile flag. The waiting thread stays RUNNABLE and keeps a
 * core busy until the flag changes, and nothing can stop it early, not even an interrupt. A blocked
 * thread costs nothing: the scheduler does not run it again until another thread wakes it. For a gate
 * that opens once, the options are:
 * <ul>
 *   <li><b>{@link LatchGate}</b>, a CountDownLatch of one. Two lines: interruptible, with a timed await
 *   if you need one, and an open() that comes before await() is not lost. Reach for this first.</li>
 *   <li><b>{@link MonitorGate}</b>, wait and notifyAll: what the latch does for you. A flag, set under
 *   the lock, so a waiter checks it and starts waiting in one step and cannot miss the notify. A while
 *   loop, not an if, because wait() can return with nothing changed. A private lock object, because
 *   anyone can lock a public one, or notify on it. And InterruptedException goes to the caller.</li>
 *   <li><b>{@link PollingGate}</b>, sleeping between looks. This is still polling, only slower. It uses
 *   little CPU, but wakes for nothing every interval and notices the gate up to a whole interval late.
 *   A shorter interval trades one cost for the other.</li>
 * </ul>
 * The earlier version of this class used wait and notifyAll, but caught InterruptedException, set the
 * flag again and went round its loop. wait() throws at once while the flag is set, so after an
 * interrupt the "resolution" was a busy wait again ({@link MonitorGate#awaitSwallowingInterrupts}).
 * It also synchronized on the object itself, which any caller could lock.
 * <p>
 * Spinning has its place, but only for waits shorter than parking and waking a thread, which is
 * microseconds, and with {@link Thread#onSpinWait()} in the loop. The JDK's synchronizers spin a
 * little before they park for that reason. A wait measured in milliseconds should block.
 */
public final class BusyWaitingResolution {

    private BusyWaitingResolution() {
    }

    /**
     * Starts closed and opens once. await() returns once it is open, at once if it already is.
     */
    public interface Gate {
        void open();

        void await() throws InterruptedException;
    }

    /**
     * The antipattern, for comparison: {@link BusyWaitingExample}'s loop. The waiter is RUNNABLE all
     * along, and an interrupt does not stop it.
     */
    public static final class SpinningGate implements Gate {
        private volatile boolean open;

        @Override
        public void open() {
            open = true;
        }

        @Override
        public void await() {
            while (!open) {
                Thread.onSpinWait(); // a hint to the CPU; the core stays busy all the same
            }
        }
    }

    /**
     * Looks, then sleeps for the interval, then looks again.
     */
    public static final class PollingGate implements Gate {
        private final long intervalMillis;
        private final AtomicLong looks = new AtomicLong();
        private volatile boolean open;

        public PollingGate(long intervalMillis) {
            this.intervalMillis = intervalMillis;
        }

        @Override
        public void open() {
            open = true;
        }

        @Override
        public void await() throws InterruptedException {
            while (true) {
                looks.incrementAndGet();
                if (open) {
                    return;
                }
                Thread.sleep(intervalMillis);
            }
        }

        /** How many times a waiter has looked at the gate, every interval while it is closed. */
        public long looks() {
            return looks.get();
        }
    }

    /**
     * wait and notifyAll, done right.
     */
    public static final class MonitorGate implements Gate {
        private final Object lock = new Object(); // private: nobody else can hold it or notify on it
        private boolean open; // guarded by lock

        @Override
        public void open() {
            synchronized (lock) {
                open = true;
                lock.notifyAll();
            }
        }

        @Override
        public void await() throws InterruptedException {
            synchronized (lock) {
                while (!open) { // a loop, not an if: wait() can return with nothing changed
                    lock.wait(); // releases the lock while waiting; an interrupt goes to the caller
                }
            }
        }

        /**
         * The earlier version's loop: it catches the InterruptedException, sets the flag again and
         * goes round, where wait() throws again at once. The original never stopped; this one gives up
         * after {@code giveUpAfter} rounds, so the demonstration ends.
         *
         * @return how many times wait() threw without waiting, or 0 if the gate opened first.
         */
        public int awaitSwallowingInterrupts(int giveUpAfter) {
            int wasted = 0;
            synchronized (lock) {
                while (!open) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        wasted++;
                        if (wasted == giveUpAfter) {
                            return wasted;
                        }
                    }
                }
            }
            return wasted;
        }

        /** For tests: wakes the waiters without opening, which is what a spurious wakeup looks like. */
        void wakeWithoutOpening() {
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    /**
     * A CountDownLatch of one: the same gate, written by somebody else.
     */
    public static final class LatchGate implements Gate {
        private final CountDownLatch latch = new CountDownLatch(1);

        @Override
        public void open() {
            latch.countDown();
        }

        @Override
        public void await() throws InterruptedException {
            latch.await();
        }
    }

    /**
     * What one wait cost.
     *
     * @param cpuNanos  the CPU time the waiting thread used, or -1 where the JVM cannot measure it.
     * @param lateNanos how long after open() the waiter's await() returned.
     */
    public record Cost(long cpuNanos, long lateNanos) {
    }

    /**
     * Starts a thread that waits on the gate, keeps the gate closed for {@code closedMillis}, then
     * opens it.
     *
     * @throws IllegalStateException if the waiter has not returned ten seconds after the gate opened.
     * @throws InterruptedException  if interrupted while keeping the gate closed or waiting for the waiter.
     */
    public static Cost measure(Gate gate, long closedMillis) throws InterruptedException {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        AtomicLong cpu = new AtomicLong(-1);
        AtomicLong returnedAt = new AtomicLong();
        Thread waiter = new Thread(() -> {
            long before = threads.getCurrentThreadCpuTime();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            returnedAt.set(System.nanoTime());
            long after = threads.getCurrentThreadCpuTime();
            cpu.set(before < 0 ? -1 : after - before);
        }, "waiter");
        waiter.setDaemon(true); // a spinner that is never released must not keep the JVM alive
        waiter.start();

        Thread.sleep(closedMillis); // the wait being measured, not a guess at when something happens
        long openedAt = System.nanoTime();
        gate.open();
        waiter.join(10_000);
        if (waiter.isAlive()) {
            throw new IllegalStateException("the waiter did not return after the gate opened");
        }
        return new Cost(cpu.get(), returnedAt.get() - openedAt);
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("A gate kept closed for 200 ms, one waiter:");
        print("spinning", measure(new SpinningGate(), 200));
        print("sleeping 50 ms between looks", measure(new PollingGate(50), 200));
        print("wait and notifyAll", measure(new MonitorGate(), 200));
        print("CountDownLatch", measure(new LatchGate(), 200));

        MonitorGate gate = new MonitorGate();
        Thread.currentThread().interrupt();
        int wasted = gate.awaitSwallowingInterrupts(10_000);
        Thread.interrupted(); // clear the flag the loop kept setting
        System.out.println("The earlier version, interrupted: wait() threw " + wasted
                + " times without waiting once");
    }

    private static void print(String name, Cost cost) {
        System.out.printf("  %-30s CPU %6.1f ms, returned %5.1f ms after open()%n",
                name, cost.cpuNanos() / 1e6, cost.lateNanos() / 1e6);
    }
}
