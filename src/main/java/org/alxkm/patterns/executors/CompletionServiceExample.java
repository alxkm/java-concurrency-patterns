package org.alxkm.patterns.executors;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Asks many shops for a price and stops as soon as enough of them have answered.
 * <p>
 * Calling get() on one future after another waits for them in the order they were submitted, so a slow
 * shop at the front holds up all the answers behind it. An ExecutorCompletionService puts each future on
 * a queue when its task ends, and take() or poll() hands them out in that order. That is what
 * {@link #firstQuotes} needs. If one answer is enough, invokeAny() does the same in one call, and if
 * nothing is to be done before the last one is in, so does invokeAll() with a timeout.
 * <p>
 * What to take care of:
 * <ul>
 *   <li>The queue does not say which task a future belongs to. It is the same object that submit()
 *   returned, so a map from future to shop does.</li>
 *   <li>The first to end is not the first to succeed. Failing is often the fastest thing a task can do.</li>
 *   <li>One time limit for all the answers means polling for the time that is left, not for the whole
 *   limit each time.</li>
 *   <li>The answers nobody needs any more must be cancelled, or their tasks go on using the pool.</li>
 *   <li><b>take() waits for ever for a task that never ends up on the queue</b>, and that happens when
 *   someone calls shutdownNow() on the pool ({@link #quotesByTakeAndGet}). Cancelling the tasks that
 *   shutdownNow() returns, as {@link ExecutorServiceExample#stop} does, is not enough here. Those are
 *   wrappers. A cancelled wrapper puts its future on the queue although it is neither done nor cancelled,
 *   and then it is get() that waits for ever. So poll with a limit, and look at the future's state
 *   instead of calling get().</li>
 * </ul>
 */
public final class CompletionServiceExample {

    private CompletionServiceExample() {
    }

    /**
     * What the shops answered.
     *
     * @param prices     the prices by shop, in the order they came in.
     * @param failed     the shops that failed to answer, and why.
     * @param unanswered the shops that had not answered by the end, or were never asked.
     */
    public record Quotes(SequencedMap<String, Integer> prices, Map<String, Throwable> failed,
                         Set<String> unanswered) {
    }

    /**
     * Asks all the shops and returns when enough have named a price, when there is no one left to wait
     * for, or when the time is up. The shops still busy then are interrupted.
     *
     * @param pool   runs the tasks; it may be stopped meanwhile.
     * @param shops  asks a shop for its price, by the shop's name.
     * @param enough how many prices to wait for; a shop that fails does not count.
     * @param limit  how long to wait for all of it together.
     * @return the answers that came in.
     * @throws InterruptedException if interrupted while waiting; the shops still busy are interrupted too.
     */
    public static Quotes firstQuotes(ExecutorService pool, Map<String, Callable<Integer>> shops, int enough,
                                     Duration limit) throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        Quotes quotes = new Quotes(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashSet<>(shops.keySet()));
        CompletionService<Integer> answers = new ExecutorCompletionService<>(pool);
        SequencedMap<Future<Integer>, String> asked = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, Callable<Integer>> shop : shops.entrySet()) {
                try {
                    asked.put(answers.submit(shop.getValue()), shop.getKey());
                } catch (RejectedExecutionException e) {
                    continue; // never asked, so there is no answer to wait for
                }
            }
            for (int left = asked.size(); left > 0 && quotes.prices.size() < enough; left--) {
                Future<Integer> answer = answers.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (answer == null) {
                    break; // the time is up
                }
                add(asked.get(answer), answer, quotes);
            }
            return quotes;
        } finally {
            asked.keySet().forEach(answer -> answer.cancel(true)); // does nothing to those that are done
        }
    }

    private static void add(String shop, Future<Integer> answer, Quotes quotes) {
        switch (answer.state()) {
            case SUCCESS -> quotes.prices.put(shop, answer.resultNow());
            case FAILED -> quotes.failed.put(shop, answer.exceptionNow());
            case CANCELLED, RUNNING -> {
                return; // the pool was stopped before it got to this one
            }
        }
        quotes.unanswered.remove(shop);
    }

    /**
     * BROKEN if anyone else can stop the pool: takes as many answers as there are shops, and waits for each
     * without a limit. If a task never starts, it waits for ever.
     *
     * @param pool  runs the tasks.
     * @param shops each asks one shop for its price.
     * @return the prices in the order they came in, without the shops that failed.
     * @throws InterruptedException if interrupted while waiting.
     */
    public static List<Integer> quotesByTakeAndGet(ExecutorService pool, Collection<Callable<Integer>> shops)
            throws InterruptedException {
        CompletionService<Integer> answers = new ExecutorCompletionService<>(pool);
        shops.forEach(answers::submit);
        List<Integer> prices = new ArrayList<>();
        for (int i = 0; i < shops.size(); i++) {
            try {
                prices.add(answers.take().get());
            } catch (ExecutionException e) {
                continue; // this shop failed, the others may not
            }
        }
        return prices;
    }

    /**
     * Asks five shops for the first two prices, and then has the pool stopped while a caller waits.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        SequencedMap<String, Callable<Integer>> shops = new LinkedHashMap<>();
        shops.put("slow", () -> priceAfter(5_000, 80));
        shops.put("second", () -> priceAfter(300, 95));
        shops.put("broken", () -> {
            throw new IllegalStateException("closed");
        });
        shops.put("first", () -> priceAfter(100, 99));
        ExecutorService pool = Executors.newCachedThreadPool();
        long start = System.nanoTime();
        Quotes quotes = firstQuotes(pool, shops, 2, Duration.ofSeconds(3));
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        pool.shutdown();
        System.out.println("The first two prices, after " + millis + " ms: " + quotes);

        System.out.println("Three shops, one thread, and the pool is stopped during the first:");
        System.out.println("  take() and get(): " + whenStopped((stopped, asked) ->
                quotesByTakeAndGet(stopped, asked.values())));
        System.out.println("  firstQuotes():    " + whenStopped((stopped, asked) ->
                firstQuotes(stopped, asked, asked.size(), Duration.ofMinutes(1))));
    }

    private static int priceAfter(long millis, int price) throws InterruptedException {
        Thread.sleep(millis);
        return price;
    }

    /** One of the two ways to ask. */
    private interface Asking {
        Object ask(ExecutorService pool, SequencedMap<String, Callable<Integer>> shops) throws InterruptedException;
    }

    private static String whenStopped(Asking asking) throws InterruptedException {
        SequencedMap<String, Callable<Integer>> shops = new LinkedHashMap<>();
        for (String shop : List.of("a", "b", "c")) {
            shops.put(shop, () -> priceAfter(60_000, 1));
        }
        ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        CompletableFuture<Object> result = new CompletableFuture<>();
        Thread caller = Thread.ofPlatform().start(() -> {
            try {
                result.complete(asking.ask(pool, shops));
            } catch (InterruptedException e) {
                result.cancel(false);
            }
        });
        while (pool.getQueue().size() < 2) {
            Thread.onSpinWait(); // until all three are submitted
        }
        ExecutorServiceExample.stop(pool, Duration.ofMillis(100));
        if (caller.join(Duration.ofMillis(500))) {
            return "returned " + result.join();
        }
        caller.interrupt();
        caller.join();
        return "still waiting, although the pool has ended: " + pool.isTerminated();
    }
}
