package org.alxkm.patterns.executors;

import org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate;
import org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fates;
import org.alxkm.patterns.executors.ThreadPoolExecutorExample.Places;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate.CANCELLED;
import static org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate.DONE;
import static org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate.DONE_BY_THE_CALLER;
import static org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate.FORGOTTEN;
import static org.alxkm.patterns.executors.ThreadPoolExecutorExample.Fate.REFUSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * When a pool grows, which task goes first, and what each handler does with a task too many.
 * <p>
 * No test depends on how long a task takes. The tasks that keep a pool busy end when the test says so.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ThreadPoolExecutorExampleTest {

    private static final Duration LONG = Duration.ofMinutes(1);

    private final CountDownLatch gate = new CountDownLatch(1);
    private final List<ThreadPoolExecutor> pools = new CopyOnWriteArrayList<>();
    private final List<String> ran = new CopyOnWriteArrayList<>();

    @AfterEach
    void endThePools() throws InterruptedException {
        gate.countDown();
        for (ThreadPoolExecutor pool : pools) {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, SECONDS));
        }
    }

    @Test
    void thePoolGrowsPastItsCoreOnlyWhenTheQueueIsFull() {
        assertEquals(new Places(List.of(1, 4, 5), List.of(2, 3), List.of(6)),
                ThreadPoolExecutorExample.place(pool(1, 3, 2), 6));
    }

    @Test
    void aQueueThatNeverFillsMakesTheMaximumMeaningless() {
        assertEquals(new Places(List.of(1), IntStream.rangeClosed(2, 40).boxed().toList(), List.of()),
                ThreadPoolExecutorExample.place(pool(1, 50, 10_000), 40));
    }

    @Test
    void aPoolCanStartItsThreadsBeforeItLetsATaskWait() {
        ThreadPoolExecutor pool = opened(ThreadPoolExecutorExample.threadsFirst(3, 2, LONG));

        assertEquals(new Places(List.of(1, 2, 3), List.of(4, 5), List.of(6)),
                ThreadPoolExecutorExample.place(pool, 6));
    }

    @Test
    void thatPoolShrinksToNothingWhenIdle() throws Exception {
        ThreadPoolExecutor pool = opened(ThreadPoolExecutorExample.threadsFirst(2, 1, Duration.ofMillis(20)));
        pool.submit(() -> { }).get();

        Await.until("the idle thread to end", () -> pool.getPoolSize() == 0);
        assertFalse(pool.isShutdown());
    }

    @Test
    void theTaskThatDoesNotFitOvertakesTheOnesInTheQueue() throws Exception {
        ThreadPoolExecutor pool = pool(1, 2, 1);
        pool.submit(this::waitAtTheGate);
        Future<?> second = pool.submit(() -> ran.add("second"));
        // Its thread may go on to the second task afterwards, so look at the order and not at the clock.
        Future<?> third = pool.submit(() -> ran.add("third"));

        third.get();
        second.get();
        assertEquals(List.of("third", "second"), ran);
    }

    static Stream<Arguments> handlers() {
        return Stream.of(
                arguments("AbortPolicy", new ThreadPoolExecutor.AbortPolicy(),
                        new Fates(DONE, REFUSED), REFUSED),
                arguments("DiscardPolicy", new ThreadPoolExecutor.DiscardPolicy(),
                        new Fates(DONE, FORGOTTEN), FORGOTTEN),
                arguments("DiscardOldestPolicy", new ThreadPoolExecutor.DiscardOldestPolicy(),
                        new Fates(FORGOTTEN, DONE), FORGOTTEN),
                arguments("CallerRunsPolicy", new ThreadPoolExecutor.CallerRunsPolicy(),
                        new Fates(DONE, DONE_BY_THE_CALLER), FORGOTTEN),
                arguments("cancelNewest", handler(ThreadPoolExecutorExample::cancelNewest),
                        new Fates(DONE, CANCELLED), CANCELLED),
                arguments("cancelOldest", handler(ThreadPoolExecutorExample::cancelOldest),
                        new Fates(CANCELLED, DONE), CANCELLED),
                arguments("callerRunsOrThrows", handler(ThreadPoolExecutorExample::callerRunsOrThrows),
                        new Fates(DONE, DONE_BY_THE_CALLER), REFUSED));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handlers")
    void aTaskTooMany(String name, RejectedExecutionHandler handler, Fates whenFull, Fate afterShutdown)
            throws InterruptedException {
        assertEquals(whenFull, ThreadPoolExecutorExample.oneTooMany(handler, false));
        assertEquals(new Fates(DONE, afterShutdown), ThreadPoolExecutorExample.oneTooMany(handler, true),
                "shutdown() leaves the queued task to be done");
    }

    @Test
    void whoeverWaitsForADiscardedTaskWaitsForEver() throws InterruptedException {
        ThreadPoolExecutor pool = fullPool(new ThreadPoolExecutor.DiscardPolicy());
        Future<?> discarded = pool.submit(() -> ran.add("extra"));
        Thread caller = Thread.ofPlatform().daemon().start(new FutureTask<>(discarded::get));
        try {
            gate.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, SECONDS));

            // The pool has no threads left, so nothing will ever complete the future.
            Await.until("the caller to wait", () -> caller.getState() == Thread.State.WAITING);
            assertFalse(discarded.isDone());
            assertEquals(List.of("queued"), ran);
        } finally {
            caller.interrupt();
            caller.join();
        }
    }

    @Test
    void cancellingTheOldestLeavesTheOthersAlone() throws Exception {
        ThreadPoolExecutor pool = pool(1, 1, 2);
        pool.setRejectedExecutionHandler(ThreadPoolExecutorExample::cancelOldest);
        pool.submit(this::waitAtTheGate);
        Future<?> oldest = pool.submit(() -> ran.add("oldest"));
        Future<?> next = pool.submit(() -> ran.add("next"));
        Future<?> newest = pool.submit(() -> ran.add("newest"));

        assertThrows(CancellationException.class, oldest::get);
        gate.countDown();
        next.get();
        newest.get();
        assertEquals(List.of("next", "newest"), ran);
    }

    @Test
    void aTaskWithoutAFutureIsDroppedInSilence() throws InterruptedException {
        ThreadPoolExecutor pool = fullPool(ThreadPoolExecutorExample::cancelNewest);

        pool.execute(() -> ran.add("extra"));

        gate.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, SECONDS));
        assertEquals(List.of("queued"), ran);
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        ThreadPoolExecutorExample.main(new String[0]);
    }

    /** One thread, held at the gate, and one task in the queue, which is then full. */
    private ThreadPoolExecutor fullPool(RejectedExecutionHandler handler) {
        ThreadPoolExecutor pool = pool(1, 1, 1);
        pool.setRejectedExecutionHandler(handler);
        pool.submit(this::waitAtTheGate);
        pool.submit(() -> ran.add("queued"));
        return pool;
    }

    private ThreadPoolExecutor pool(int core, int max, int queued) {
        return opened(ThreadPoolExecutorExample.queueFirst(core, max, queued, LONG));
    }

    private ThreadPoolExecutor opened(ThreadPoolExecutor pool) {
        pools.add(pool);
        return pool;
    }

    private static RejectedExecutionHandler handler(RejectedExecutionHandler handler) {
        return handler; // gives the method reference its type
    }

    private Void waitAtTheGate() throws InterruptedException {
        gate.await();
        return null;
    }
}
