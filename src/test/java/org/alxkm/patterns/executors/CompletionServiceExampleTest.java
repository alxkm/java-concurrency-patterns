package org.alxkm.patterns.executors;

import org.alxkm.patterns.executors.CompletionServiceExample.Quotes;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which answers firstQuotes() returns and when it stops waiting, and where a caller hangs that uses take()
 * and get() on a pool that is stopped.
 * <p>
 * The order of the answers is forced: a shop can wait until the task of another one has ended, which is
 * after its answer was put on the queue.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CompletionServiceExampleTest {

    private static final Duration LONG = Duration.ofMinutes(1);
    private static final Duration SHORT = Duration.ofMillis(200);

    /** Gets a permit whenever a task of a pool has ended and its future is on the queue. */
    private final Semaphore ended = new Semaphore(0);
    private final List<ThreadPoolExecutor> pools = new ArrayList<>();
    private final List<Thread> callers = new ArrayList<>();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final CountDownLatch busy = new CountDownLatch(1);
    private final List<String> interrupted = new CopyOnWriteArrayList<>();
    private final SequencedMap<String, Callable<Integer>> shops = new LinkedHashMap<>();
    private final RuntimeException closed = new IllegalStateException("closed");

    @AfterEach
    void endEverything() throws InterruptedException {
        for (Thread caller : callers) {
            caller.interrupt();
            assertTrue(caller.join(Duration.ofSeconds(10)), "the caller ignores the interrupt");
        }
        for (ThreadPoolExecutor pool : pools) {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, SECONDS));
        }
    }

    @Test
    void pricesComeInTheOrderOfArrival() throws InterruptedException {
        shops.put("slow", afterAnother(3));
        shops.put("quick", () -> 5);

        Quotes quotes = CompletionServiceExample.firstQuotes(pool(2), shops, 2, LONG);

        assertEquals(List.of(Map.entry("quick", 5), Map.entry("slow", 3)), List.copyOf(quotes.prices().entrySet()));
        assertEquals(Set.of(), quotes.unanswered());
    }

    @Test
    void enoughPricesEndTheWaitAndInterruptTheRest() throws InterruptedException {
        shops.put("busy", () -> waitAtTheGate("busy"));
        shops.put("quick", () -> {
            busy.await(); // or the busy one could be cancelled before it has begun
            return 5;
        });
        shops.put("next", afterAnother(4));
        ThreadPoolExecutor pool = pool(3);

        Quotes quotes = CompletionServiceExample.firstQuotes(pool, shops, 2, LONG);

        assertEquals(Map.of("quick", 5, "next", 4), quotes.prices());
        assertEquals(Set.of("busy"), quotes.unanswered());
        Await.until("the busy shop to be interrupted", () -> interrupted.equals(List.of("busy")));
    }

    @Test
    void moreThanEnoughIsNotTaken() throws InterruptedException {
        shops.put("quick", () -> 5);
        shops.put("next", afterAnother(4));

        assertEquals(Map.of("quick", 5), CompletionServiceExample.firstQuotes(pool(2), shops, 1, LONG).prices());
    }

    @Test
    void aFailureIsNotAPriceAndDoesNotEndTheWait() throws InterruptedException {
        shops.put("open", afterAnother(4));
        shops.put("closed", () -> {
            throw closed;
        });

        Quotes quotes = CompletionServiceExample.firstQuotes(pool(2), shops, 1, LONG);

        assertEquals(Map.of("open", 4), quotes.prices());
        assertEquals(Map.of("closed", closed), quotes.failed());
        assertEquals(Set.of(), quotes.unanswered());
    }

    /** Each price comes well within the limit after the one before, but all of them together take five times the limit. */
    @Test
    void theLimitIsForAllThePricesTogether() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            shops.put("shop " + i, () -> {
                Thread.sleep(SHORT.dividedBy(4));
                return 1;
            });
        }

        assertFalse(CompletionServiceExample.firstQuotes(pool(1), shops, 20, SHORT).unanswered().isEmpty());
    }

    @Test
    void whenTheTimeIsUpItReturnsWhatItHas() throws InterruptedException {
        shops.put("busy", () -> waitAtTheGate("busy"));
        shops.put("quick", () -> {
            busy.await(); // or the busy one could be cancelled before it has begun
            return 5;
        });

        Quotes quotes = CompletionServiceExample.firstQuotes(pool(2), shops, 2, Duration.ofSeconds(1));

        assertEquals(Map.of("quick", 5), quotes.prices());
        assertEquals(Set.of("busy"), quotes.unanswered());
        Await.until("the busy shop to be interrupted", () -> interrupted.equals(List.of("busy")));
    }

    @Test
    void aPoolThatTakesNoTasksMeansNoAnswers() throws InterruptedException {
        shops.put("a", () -> 1);
        shops.put("b", () -> 1);
        ThreadPoolExecutor pool = pool(1);
        pool.shutdown();

        Quotes quotes = CompletionServiceExample.firstQuotes(pool, shops, 1, LONG);

        assertEquals(Set.of("a", "b"), quotes.unanswered());
    }

    @Test
    void firstQuotesReturnsWhenThePoolIsStopped() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        threeShopsTheFirstBusy();
        FutureTask<Quotes> caller = callWithTwoQueued(pool, () ->
                CompletionServiceExample.firstQuotes(pool, shops, 3, LONG));

        ExecutorServiceExample.stop(pool, SHORT);

        Quotes quotes = caller.get();
        assertEquals(Set.of("b", "c"), quotes.unanswered());
        assertInstanceOf(InterruptedException.class, quotes.failed().get("a"));
    }

    @Test
    void anInterruptedCallerInterruptsTheShops() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        threeShopsTheFirstBusy();
        FutureTask<Quotes> caller = callWithTwoQueued(pool, () ->
                CompletionServiceExample.firstQuotes(pool, shops, 3, LONG));

        callers.get(0).interrupt();

        ExecutionException e = assertThrows(ExecutionException.class, caller::get);
        assertInstanceOf(InterruptedException.class, e.getCause());
        Await.until("the busy shop to be interrupted", () -> interrupted.equals(List.of("a")));
        Await.until("the pool to get through what was cancelled", () -> pool.getCompletedTaskCount() == 3);
    }

    @Test
    void takeAndGetReturnsThePricesWhenNobodyStopsThePool() throws InterruptedException {
        List<Integer> prices = CompletionServiceExample.quotesByTakeAndGet(pool(3), List.of(afterAnother(4), () -> 5));

        assertEquals(List.of(5, 4), prices);
    }

    @Test
    void takeWaitsForEverForTasksThatShutdownNowTookAway() throws Exception {
        assertHangs(ExecutorServiceExample::stopForgettingTheRest, LinkedBlockingQueue.class, "take");
    }

    @Test
    void getWaitsForEverWhenThoseTasksAreCancelled() throws Exception {
        assertHangs(ExecutorServiceExample::stop, FutureTask.class, "get");
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        CompletionServiceExample.main(new String[0]);
    }

    /** One of the two ways to stop a pool. */
    private interface Stop {
        boolean stop(ThreadPoolExecutor pool, Duration patience) throws InterruptedException;
    }

    /** The pool has no threads left, so whatever the caller waits for there will not come. */
    private void assertHangs(Stop how, Class<?> waitsIn, String method) throws Exception {
        ThreadPoolExecutor pool = pool(1);
        threeShopsTheFirstBusy();
        FutureTask<List<Integer>> caller = callWithTwoQueued(pool, () ->
                CompletionServiceExample.quotesByTakeAndGet(pool, shops.values()));

        how.stop(pool, SHORT);
        assertTrue(pool.awaitTermination(10, SECONDS));

        Await.until("the caller waiting in " + method + "()", () ->
                callers.get(0).getState() == Thread.State.WAITING && Arrays.stream(callers.get(0).getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals(waitsIn.getName())
                                && frame.getMethodName().equals(method)));
        assertFalse(caller.isDone());
    }

    private void threeShopsTheFirstBusy() {
        shops.put("a", () -> waitAtTheGate("a"));
        shops.put("b", () -> 1);
        shops.put("c", () -> 1);
    }

    private <V> FutureTask<V> callWithTwoQueued(ThreadPoolExecutor pool, Callable<V> call)
            throws InterruptedException {
        FutureTask<V> caller = new FutureTask<>(call);
        callers.add(Thread.ofPlatform().daemon().start(caller));
        busy.await();
        Await.until("two tasks in the queue", () -> pool.getQueue().size() == 2);
        return caller;
    }

    private Callable<Integer> afterAnother(int price) {
        return () -> {
            ended.acquire();
            return price;
        };
    }

    private int waitAtTheGate(String shop) throws InterruptedException {
        busy.countDown();
        try {
            gate.await();
            return 1;
        } catch (InterruptedException e) {
            interrupted.add(shop);
            throw e;
        }
    }

    private ThreadPoolExecutor pool(int threads) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 0, SECONDS, new LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().factory()) {
            @Override
            protected void afterExecute(Runnable task, Throwable thrown) {
                ended.release();
            }
        };
        pools.add(pool);
        return pool;
    }
}
