package org.alxkm.patterns.executors;

import org.alxkm.patterns.executors.ExecutorServiceExample.Result;
import org.alxkm.patterns.executors.ExecutorServiceExample.Result.Failed;
import org.alxkm.patterns.executors.ExecutorServiceExample.Result.NotStarted;
import org.alxkm.patterns.executors.ExecutorServiceExample.Result.Sent;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What becomes of tasks that fail and of tasks that never start, and who is told.
 * <p>
 * The pool has one thread. Where a test needs tasks that have not started, the first one is held at a gate
 * and the others are in the queue behind it.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ExecutorServiceExampleTest {

    private static final List<String> CUSTOMERS = List.of("a", "b", "c");
    private static final Duration LONG = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(50);

    private final List<Throwable> reported = new CopyOnWriteArrayList<>();
    private final List<Thread> poolThreads = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(1, task -> {
        Thread thread = Thread.ofPlatform().daemon()
                .uncaughtExceptionHandler((failed, e) -> reported.add(e)).unstarted(task);
        poolThreads.add(thread);
        return thread;
    });
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final List<Thread> started = new ArrayList<>();
    private final RuntimeException badAddress = new IllegalArgumentException("bad address");

    @AfterEach
    void endEverything() throws InterruptedException {
        gate.countDown();
        pool.shutdownNow();
        for (Thread thread : started) {
            thread.interrupt();
            thread.join();
        }
        assertTrue(pool.awaitTermination(10, SECONDS));
    }

    @Test
    void sendAllTellsWhatBecameOfEachInOrder() throws InterruptedException {
        List<Result> results = ExecutorServiceExample.sendAll(pool, CUSTOMERS, this::badAddressForB);

        assertEquals(List.of(new Sent("a"), new Failed("b", badAddress), new Sent("c")), results);
        assertEquals(List.of("a", "c"), sent);
    }

    @Test
    void aPoolThatTakesNoTasksMeansNoneStarted() throws InterruptedException {
        pool.shutdown();

        assertEquals(List.of(new NotStarted("a"), new NotStarted("b"), new NotStarted("c")),
                ExecutorServiceExample.sendAll(pool, CUSTOMERS, sent::add));
        assertEquals(List.of(), sent);
    }

    @Test
    void submitAloneTellsNobodyOfAFailure() throws InterruptedException {
        ExecutorServiceExample.sendLosingFailures(pool, CUSTOMERS, this::badAddressForB);

        assertTrue(ExecutorServiceExample.stop(pool, LONG));
        assertEquals(List.of("a", "c"), sent);
        assertEquals(List.of(), reportedByNow());
    }

    @Test
    void executeReportsAFailureAndThePoolGoesOn() throws InterruptedException {
        ExecutorServiceExample.sendReportingFailures(pool, CUSTOMERS, this::badAddressForB);

        assertTrue(ExecutorServiceExample.stop(pool, LONG));
        assertEquals(List.of("a", "c"), sent);
        assertEquals(List.of(badAddress), reportedByNow());
    }

    @Test
    void executeReportsAnInterruptedMessageToo() throws InterruptedException {
        ExecutorServiceExample.sendReportingFailures(pool, List.of("a"), this::sendWhenTheGateOpens);

        assertTrue(ExecutorServiceExample.stop(pool, Duration.ofMillis(500)));
        assertInstanceOf(InterruptedException.class, reportedByNow().get(0).getCause());
    }

    @Test
    void stopLetsAcceptedTasksFinish() throws Exception {
        FutureTask<List<Result>> caller = sendAllWithTheFirstHeld();
        FutureTask<Boolean> stopping = start(() -> ExecutorServiceExample.stop(pool, LONG));
        Await.until("the pool to be shut down", pool::isShutdown);
        gate.countDown();

        assertTrue(stopping.get());
        assertEquals(List.of(new Sent("a"), new Sent("b"), new Sent("c")), caller.get());
    }

    @Test
    void stopTellsTheCallerWhichTasksNeverStarted() throws Exception {
        FutureTask<List<Result>> caller = sendAllWithTheFirstHeld();

        assertTrue(ExecutorServiceExample.stop(pool, Duration.ofMillis(500)));

        List<Result> results = caller.get();
        assertInstanceOf(InterruptedException.class, assertInstanceOf(Failed.class, results.get(0)).cause());
        assertEquals(List.of(new NotStarted("b"), new NotStarted("c")), results.subList(1, 3));
        assertEquals(List.of(), sent);
    }

    @Test
    void theUsualRecipeLeavesTheCallerWaitingForEver() throws Exception {
        FutureTask<List<Result>> caller = sendAllWithTheFirstHeld();

        assertTrue(ExecutorServiceExample.stopForgettingTheRest(pool, Duration.ofMillis(500)));

        assertCallerIsStuck(caller);
    }

    @Test
    void invokeAllWaitsForEverInTheSameWay() throws Exception {
        List<Callable<Object>> tasks = CUSTOMERS.stream()
                .map(customer -> Executors.callable(() -> {
                    try {
                        sendWhenTheGateOpens(customer);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                })).toList();
        FutureTask<?> caller = start(() -> pool.invokeAll(tasks));
        awaitTwoQueued();

        assertTrue(ExecutorServiceExample.stopForgettingTheRest(pool, Duration.ofMillis(500)));

        assertCallerIsStuck(caller);
    }

    @Test
    void stopSaysWhenATaskIgnoresTheInterrupt() throws InterruptedException {
        pool.execute(this::waitForTheGateWhateverHappens);

        assertFalse(ExecutorServiceExample.stop(pool, SHORT));
    }

    @Test
    void anInterruptedStopStillCancelsTheRest() throws Exception {
        FutureTask<List<Result>> caller = sendAllWithTheFirstHeld();
        FutureTask<Boolean> stopping = start(() -> ExecutorServiceExample.stop(pool, LONG));
        Await.until("the pool to be shut down", pool::isShutdown);
        started.get(1).interrupt();

        ExecutionException e = assertThrows(ExecutionException.class, stopping::get);
        assertInstanceOf(InterruptedException.class, e.getCause());
        assertEquals(List.of(new NotStarted("b"), new NotStarted("c")), caller.get().subList(1, 3));
    }

    @Test
    void anInterruptedCallerCancelsWhatIsNotSent() throws Exception {
        FutureTask<List<Result>> caller = sendAllWithTheFirstHeld();
        started.get(0).interrupt();

        ExecutionException e = assertThrows(ExecutionException.class, caller::get);
        assertInstanceOf(InterruptedException.class, e.getCause());
        assertSame("free", pool.submit(() -> "free").get(), "the pool goes on, with the gate still closed");
        assertEquals(List.of(), sent);
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        ExecutorServiceExample.main(new String[0]);
    }

    /** Everything reported by a pool that has ended. Its threads call their handlers after that. */
    private List<Throwable> reportedByNow() throws InterruptedException {
        for (Thread thread : poolThreads) {
            thread.join();
        }
        return reported;
    }

    /** No thread of the pool is left, so nothing will ever complete the futures the caller waits for. */
    private void assertCallerIsStuck(FutureTask<?> caller) throws InterruptedException {
        assertTrue(pool.isTerminated());
        Await.until("the caller to wait", () -> started.get(0).getState() == Thread.State.WAITING);
        assertFalse(caller.isDone());
        assertEquals(List.of(), sent);
    }

    private FutureTask<List<Result>> sendAllWithTheFirstHeld() throws InterruptedException {
        FutureTask<List<Result>> caller = start(() ->
                ExecutorServiceExample.sendAll(pool, CUSTOMERS, this::sendWhenTheGateOpens));
        awaitTwoQueued();
        return caller;
    }

    private void awaitTwoQueued() throws InterruptedException {
        Await.until("one task running and two in the queue", () ->
                pool.getActiveCount() == 1 && pool.getQueue().size() == 2);
    }

    private void badAddressForB(String customer) {
        if ("b".equals(customer)) {
            throw badAddress;
        }
        sent.add(customer);
    }

    private void sendWhenTheGateOpens(String customer) throws InterruptedException {
        gate.await();
        sent.add(customer);
    }

    private void waitForTheGateWhateverHappens() {
        while (true) {
            try {
                gate.await();
                return;
            } catch (InterruptedException e) {
                // this is the task that ignores it
            }
        }
    }

    private <V> FutureTask<V> start(Callable<V> action) {
        FutureTask<V> result = new FutureTask<>(action);
        started.add(Thread.ofPlatform().daemon().start(result));
        return result;
    }
}
