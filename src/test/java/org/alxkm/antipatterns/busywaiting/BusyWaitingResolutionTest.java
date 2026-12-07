package org.alxkm.antipatterns.busywaiting;

import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.Cost;
import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.Gate;
import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.LatchGate;
import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.MonitorGate;
import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.PollingGate;
import org.alxkm.antipatterns.busywaiting.BusyWaitingResolution.SpinningGate;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for {@link BusyWaitingResolution}: every gate lets its waiters through once opened, the blocking
 * ones leave the waiter WAITING rather than running, the polling one keeps waking up, and a wait that
 * swallows interrupts turns back into a spin.
 * <p>
 * The timeout runs each test on a separate thread: a regression that spins, or waits for a lock it
 * cannot get, would otherwise hang the build instead of failing the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BusyWaitingResolutionTest {

    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "gate-test");
        thread.setDaemon(true);
        return thread;
    });

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
        Thread.interrupted(); // a test that interrupts this thread must not leave the flag behind
    }

    static Stream<Arguments> everyGate() {
        return Stream.of(
                Arguments.of("spinning", (Supplier<Gate>) SpinningGate::new),
                Arguments.of("polling", (Supplier<Gate>) () -> new PollingGate(1)),
                Arguments.of("monitor", (Supplier<Gate>) MonitorGate::new),
                Arguments.of("latch", (Supplier<Gate>) LatchGate::new));
    }

    static Stream<Arguments> interruptibleGates() {
        return everyGate().filter(gate -> !gate.get()[0].equals("spinning"));
    }

    static Stream<Arguments> blockingGates() {
        return everyGate().filter(gate -> gate.get()[0].equals("monitor") || gate.get()[0].equals("latch"));
    }

    /** Starts a thread that waits on the gate, and returns once it is running. */
    private Waiter startWaiting(Gate gate) throws InterruptedException {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<?> waiting = executor.submit(() -> {
            thread.set(Thread.currentThread());
            gate.await();
            return null;
        });
        Await.until("the waiter started", () -> thread.get() != null);
        return new Waiter(thread.get(), waiting);
    }

    private record Waiter(Thread thread, Future<?> waiting) {
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyGate")
    void openingLetsEveryWaiterThrough(String name, Supplier<Gate> gates) throws Exception {
        Gate gate = gates.get();
        List<Waiter> waiters = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            waiters.add(startWaiting(gate));
        }
        for (Waiter waiter : waiters) {
            assertFalse(waiter.waiting().isDone(), "a closed gate let a waiter through");
        }

        gate.open();

        for (Waiter waiter : waiters) {
            waiter.waiting().get(10, TimeUnit.SECONDS);
        }
    }

    /** An open() that comes before anybody waits is not lost. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("everyGate")
    void aGateOpenedFirstLetsALaterWaiterStraightThrough(String name, Supplier<Gate> gates) throws Exception {
        Gate gate = gates.get();
        gate.open();

        executor.submit(() -> {
            gate.await();
            return null;
        }).get(10, TimeUnit.SECONDS);
    }

    /** Interrupting the waiter ends its wait, which is how a pool's shutdownNow() stops it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("interruptibleGates")
    void anInterruptEndsTheWait(String name, Supplier<Gate> gates) throws Exception {
        Waiter waiter = startWaiting(gates.get());
        Await.until("the waiter is waiting", () -> waiter.thread().getState() == Thread.State.WAITING
                || waiter.thread().getState() == Thread.State.TIMED_WAITING);

        waiter.thread().interrupt();

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> waiter.waiting().get(10, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedException.class, failure.getCause());
    }

    /** A blocked waiter is not run at all until it is woken: WAITING, with no timeout to wake it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("blockingGates")
    void aBlockingGateLeavesTheWaiterWaiting(String name, Supplier<Gate> gates) throws Exception {
        Gate gate = gates.get();
        Waiter waiter = startWaiting(gate);

        Await.until("the waiter is blocked", () -> waiter.thread().getState() == Thread.State.WAITING);

        gate.open();
        waiter.waiting().get(10, TimeUnit.SECONDS);
    }

    /** Polling wakes up again and again while nothing has changed. */
    @Test
    void thePollingWaiterKeepsWakingUpForNothing() throws Exception {
        PollingGate gate = new PollingGate(1);
        Waiter waiter = startWaiting(gate);

        Await.until("the waiter looked five times", () -> gate.looks() >= 5);
        assertFalse(waiter.waiting().isDone());

        gate.open();
        waiter.waiting().get(10, TimeUnit.SECONDS);
    }

    /** Why the loop: a wakeup without open() sends the waiter back to waiting, not through the gate. */
    @Test
    void aWakeupWithoutOpeningDoesNotLetTheWaiterThrough() throws Exception {
        MonitorGate gate = new MonitorGate();
        Waiter waiter = startWaiting(gate);
        Await.until("the waiter is blocked", () -> waiter.thread().getState() == Thread.State.WAITING);
        long waitsBefore = waits(waiter.thread());

        gate.wakeWithoutOpening();

        // Woken, it has to take the lock again, look at the flag, and wait again.
        Await.until("the waiter is waiting again", () -> waits(waiter.thread()) > waitsBefore
                && waiter.thread().getState() == Thread.State.WAITING);
        assertFalse(waiter.waiting().isDone(), "a wakeup let the waiter through a closed gate");

        gate.open();
        waiter.waiting().get(10, TimeUnit.SECONDS);
    }

    /** How many times the thread has gone into WAITING or TIMED_WAITING so far. */
    private static long waits(Thread thread) {
        return ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId()).getWaitedCount();
    }

    /** Why a private lock: a caller that holds the gate's own monitor cannot keep it from opening. */
    @Test
    void holdingTheGatesMonitorDoesNotBlockOpening() throws Exception {
        MonitorGate gate = new MonitorGate();
        Waiter waiter = startWaiting(gate);

        synchronized (gate) {
            executor.submit(gate::open).get(10, TimeUnit.SECONDS);
            waiter.waiting().get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * The earlier version's failure: once interrupted, the waiter that catches the exception and loops
     * never waits again. Every round throws at once, here a hundred thousand of them.
     */
    @Test
    void aWaiterThatSwallowsTheInterruptSpins() throws Exception {
        MonitorGate gate = new MonitorGate();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<Integer> wasted = executor.submit(() -> {
            waiter.set(Thread.currentThread());
            return gate.awaitSwallowingInterrupts(100_000);
        });
        Await.until("the waiter is blocked", () -> waiter.get() != null
                && waiter.get().getState() == Thread.State.WAITING);

        waiter.get().interrupt();

        assertEquals(100_000, wasted.get(10, TimeUnit.SECONDS));
    }

    @Test
    void theSwallowingWaiterStillLeavesWhenTheGateOpens() throws Exception {
        MonitorGate gate = new MonitorGate();
        Future<Integer> wasted = executor.submit(() -> gate.awaitSwallowingInterrupts(100_000));
        gate.open();

        assertEquals(0, wasted.get(10, TimeUnit.SECONDS));
    }

    /** Spinning keeps a core busy for the whole wait; blocking costs next to nothing. */
    @Test
    void spinningCostsFarMoreCpuThanBlocking() throws InterruptedException {
        assumeTrue(ManagementFactory.getThreadMXBean().isCurrentThreadCpuTimeSupported(),
                "per-thread CPU time is not available here");

        Cost spinning = BusyWaitingResolution.measure(new SpinningGate(), 200);
        Cost latch = BusyWaitingResolution.measure(new LatchGate(), 200);

        assertTrue(spinning.cpuNanos() > latch.cpuNanos() * 10,
                "spinning used " + spinning.cpuNanos() + " ns of CPU, the latch " + latch.cpuNanos());
    }

    @Test
    void mainRuns() throws InterruptedException {
        BusyWaitingResolution.main(new String[0]);
    }
}
