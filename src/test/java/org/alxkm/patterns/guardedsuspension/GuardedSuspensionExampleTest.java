package org.alxkm.patterns.guardedsuspension;

import org.alxkm.patterns.guardedsuspension.GuardedSuspensionExample.RequestQueue;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.alxkm.patterns.guardedsuspension.GuardedSuspensionExample.waits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link GuardedSuspensionExample}: balking, waiting and waiting a while on a request queue,
 * the request lost when the guard and the action are apart, and the timeout that never fires when
 * wait(timeout) sits in a plain loop.
 * <p>
 * The timeout runs each test on a separate thread, so a wait that never ends fails the test instead of
 * hanging the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GuardedSuspensionExampleTest {

    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "guarded-test");
        thread.setDaemon(true);
        return thread;
    });

    private final RequestQueue<String> queue = new RequestQueue<>();

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
    }

    /** A consumer running on its own thread, and how many times that thread had waited when it began. */
    private record Consumer<V>(Thread thread, long waitsBefore, Future<V> result) {
        long waitsSince() {
            return waits(thread) - waitsBefore;
        }
    }

    private <V> Consumer<V> start(Callable<V> work) throws InterruptedException {
        AtomicReference<Thread> thread = new AtomicReference<>();
        AtomicLong waitsBefore = new AtomicLong();
        Future<V> result = executor.submit(() -> {
            waitsBefore.set(waits(Thread.currentThread()));
            thread.set(Thread.currentThread());
            return work.call();
        });
        Await.until("the consumer started", () -> thread.get() != null);
        return new Consumer<>(thread.get(), waitsBefore.get(), result);
    }

    private static boolean waiting(Consumer<?> consumer) {
        Thread.State state = consumer.thread().getState();
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }

    @Test
    void pollBalksOnAnEmptyQueueAndTakesInArrivalOrder() {
        assertEquals(Optional.empty(), queue.poll());

        queue.put("a");
        queue.put("b");

        assertEquals(Optional.of("a"), queue.poll());
        assertEquals(Optional.of("b"), queue.poll());
        assertEquals(Optional.empty(), queue.poll());
    }

    @Test
    void takeWaitsForARequest() throws Exception {
        Consumer<String> consumer = start(queue::take);
        Await.until("the consumer is waiting", () -> waiting(consumer));
        assertFalse(consumer.result().isDone());

        queue.put("a");

        assertEquals("a", consumer.result().get(10, TimeUnit.SECONDS));
    }

    /** One request, two consumers: one takes it, the other goes back to waiting for the next. */
    @Test
    void oneRequestGoesToOneConsumer() throws Exception {
        Consumer<String> first = start(queue::take);
        Consumer<String> second = start(queue::take);
        Await.until("both consumers are waiting", () -> waiting(first) && waiting(second));

        queue.put("a");

        Await.until("one consumer took it", () -> first.result().isDone() || second.result().isDone());
        Consumer<String> left = first.result().isDone() ? second : first;
        Await.until("the other is waiting again", () -> waiting(left) && left.waitsSince() >= 2);
        assertFalse(left.result().isDone());

        queue.put("b");

        assertEquals(Set.of("a", "b"), Set.of(first.result().get(10, TimeUnit.SECONDS),
                second.result().get(10, TimeUnit.SECONDS)));
        assertEquals(0, queue.size());
    }

    /**
     * The guard and the action apart: between them another consumer takes the request this one saw, and
     * its removal throws. No second thread is needed, only the gap.
     */
    @Test
    void withTheGuardAndTheActionApartAnotherConsumerTakesTheRequest() {
        queue.put("a");
        AtomicReference<Optional<String>> other = new AtomicReference<>();

        assertThrows(NoSuchElementException.class, () -> queue.takeInTwoSteps(() -> other.set(queue.poll())));

        assertEquals(Optional.of("a"), other.get());
    }

    /** An interrupt ends the wait, which is how a pool's shutdownNow() stops a consumer. */
    @Test
    void anInterruptEndsTake() throws Exception {
        Consumer<String> consumer = start(queue::take);
        Await.until("the consumer is waiting", () -> waiting(consumer));

        consumer.thread().interrupt();

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> consumer.result().get(10, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedException.class, failure.getCause());
    }

    @Test
    void aTimedPollReturnsARequestThatComesInTime() throws Exception {
        Consumer<Optional<String>> consumer = start(() -> queue.poll(10, TimeUnit.SECONDS));
        Await.until("the consumer is waiting", () -> waiting(consumer));

        queue.put("a");

        assertEquals(Optional.of("a"), consumer.result().get(10, TimeUnit.SECONDS));
    }

    /**
     * Woken for nothing about every millisecond, the timed poll still returns empty once its timeout
     * is up. It does not give up at the first wakeup. Nor does it time each wait on its own, which would
     * never return while the wakeups go on, here for five seconds.
     */
    @Test
    void aTimedPollGivesUpAtTheDeadlineHoweverOftenItIsWoken() throws Exception {
        Future<?> nudging = executor.submit(() -> {
            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Thread.currentThread().isInterrupted() && System.nanoTime() < stop) {
                queue.nudge();
                TimeUnit.MILLISECONDS.sleep(1);
            }
            return null;
        });
        long waitsBefore = waits(Thread.currentThread());
        long start = System.nanoTime();

        Optional<String> nothing = queue.poll(200, TimeUnit.MILLISECONDS);

        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        nudging.cancel(true);
        assertEquals(Optional.empty(), nothing);
        assertTrue(took >= 200, "returned after " + took + " ms, before its timeout");
        assertTrue(took < 4_000, "returned after " + took + " ms, long after its 200 ms timeout");
        assertTrue(waits(Thread.currentThread()) - waitsBefore >= 2, "it was woken and waited again");
    }

    /**
     * Woken once, shortly before its deadline, the timed poll waits only for the time left. Waiting the
     * whole timeout again would return about 800 ms late.
     */
    @Test
    void aWakeupJustBeforeTheDeadlineDoesNotMakeTheWaitLonger() throws Exception {
        long start = System.nanoTime();
        Consumer<Optional<String>> consumer = start(() -> queue.poll(1, TimeUnit.SECONDS));
        Await.until("800 ms have passed", () -> waiting(consumer)
                && System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(800));

        queue.nudge();

        Await.until("it went back to waiting", () -> consumer.waitsSince() >= 2);
        assertEquals(Optional.empty(), consumer.result().get(10, TimeUnit.SECONDS));
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(took >= 1_000, "returned after " + took + " ms, before its timeout");
        assertTrue(took < 1_500, "returned after " + took + " ms; the wakeup made it wait longer");
    }

    /**
     * The timeout that never fires: on an empty queue, wait(20 ms) in a plain loop times out and waits
     * again, over and over. Only a request ends it.
     */
    @Test
    void waitWithATimeoutInAPlainLoopNeverTimesOut() throws Exception {
        Consumer<Optional<String>> consumer = start(() -> queue.pollWaitingInALoop(20));

        Await.until("four of its waits timed out", () -> consumer.waitsSince() >= 5);
        assertFalse(consumer.result().isDone());

        queue.put("a");

        assertEquals(Optional.of("a"), consumer.result().get(10, TimeUnit.SECONDS));
    }

    @Test
    void aNullRequestIsRefused() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
    }

    @Test
    void mainRuns() throws InterruptedException {
        GuardedSuspensionExample.main(new String[0]);
    }
}
