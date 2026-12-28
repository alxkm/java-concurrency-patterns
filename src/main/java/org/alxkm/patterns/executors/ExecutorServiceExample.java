package org.alxkm.patterns.executors;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Sends one message to each customer on a thread pool, and finds out what became of every one of them. A
 * task given to an ExecutorService can end in more ways than by being done, and two of them are silent.
 * <p>
 * <b>It throws.</b> submit() puts the exception into the Future and nowhere else. If nobody calls get(),
 * nobody learns of it: nothing is logged and the pool goes on ({@link #sendLosingFailures}). Either keep
 * the futures and look at each ({@link #sendAll}), or use execute(), which lets the exception reach the
 * thread's uncaught exception handler ({@link #sendReportingFailures}).
 * <p>
 * <b>It never starts.</b> shutdownNow() interrupts the running tasks and returns the ones still in the
 * queue. The pool forgets those: their futures are neither done nor cancelled, so a thread in get() waits
 * for ever ({@link #stopForgettingTheRest}). The usual recipe, shutdown(), awaitTermination() and then
 * shutdownNow(), ignores that list. {@link #stop} cancels what is on it, and get() throws
 * CancellationException. The pool's own close() does not help: it waits for the tasks without a limit,
 * and when interrupted it calls shutdownNow() and drops the list as well.
 */
public final class ExecutorServiceExample {

    private ExecutorServiceExample() {
    }

    /** Sends a message to a customer. */
    @FunctionalInterface
    public interface Sender {
        void send(String customer) throws InterruptedException;
    }

    /** What became of one message. */
    public sealed interface Result {

        /** It was sent. */
        record Sent(String customer) implements Result {
        }

        /** Sending began and failed. If it was interrupted, the message may or may not have gone out. */
        record Failed(String customer, Throwable cause) implements Result {
        }

        /** Sending never began, because the pool refused the task or was stopped before its turn. */
        record NotStarted(String customer) implements Result {
        }
    }

    /**
     * Sends to every customer and waits for all of them.
     *
     * @param pool      runs the tasks; it may be stopped meanwhile, with {@link #stop}.
     * @param customers whom to send to.
     * @param sender    sends one message.
     * @return one result for each customer, in the same order.
     * @throws InterruptedException if interrupted while waiting; what is not sent yet is cancelled.
     */
    public static List<Result> sendAll(ExecutorService pool, List<String> customers, Sender sender)
            throws InterruptedException {
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (String customer : customers) {
                futures.add(submit(pool, customer, sender));
            }
            List<Result> results = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                results.add(resultOf(customers.get(i), futures.get(i)));
            }
            return results;
        } finally {
            futures.forEach(future -> future.cancel(true)); // does nothing to those that are done
        }
    }

    private static Future<?> submit(ExecutorService pool, String customer, Sender sender) {
        try {
            return pool.submit(() -> {
                sender.send(customer);
                return null;
            });
        } catch (RejectedExecutionException e) {
            Future<?> refused = new CompletableFuture<>();
            refused.cancel(false);
            return refused;
        }
    }

    private static Result resultOf(String customer, Future<?> future) throws InterruptedException {
        try {
            future.get();
            return new Result.Sent(customer);
        } catch (ExecutionException e) {
            return new Result.Failed(customer, e.getCause());
        } catch (CancellationException e) {
            return new Result.NotStarted(customer);
        }
    }

    /**
     * BROKEN: submits the tasks and drops the futures, and every exception with them.
     *
     * @param pool      runs the tasks.
     * @param customers whom to send to.
     * @param sender    sends one message.
     */
    public static void sendLosingFailures(ExecutorService pool, List<String> customers, Sender sender) {
        for (String customer : customers) {
            pool.submit(() -> {
                sender.send(customer);
                return null;
            });
        }
    }

    /**
     * Sends without waiting. A failure goes to the uncaught exception handler of the pool's thread, which
     * by default prints it. The thread ends and the pool starts another one in its place. The handler runs
     * after the pool has let go of the thread, so it may still be running when the pool has terminated.
     *
     * @param pool      runs the tasks.
     * @param customers whom to send to.
     * @param sender    sends one message.
     */
    public static void sendReportingFailures(ExecutorService pool, List<String> customers, Sender sender) {
        for (String customer : customers) {
            pool.execute(() -> {
                try {
                    sender.send(customer);
                } catch (InterruptedException e) {
                    throw new IllegalStateException("interrupted while sending to " + customer, e);
                }
            });
        }
    }

    /**
     * Stops the pool. Accepted tasks get some time to finish. After that the running ones are interrupted
     * and the ones that never started are cancelled, so that whoever waits for them is told. This does not
     * reach the futures of a CompletionService, which gives the pool wrappers and keeps the futures to
     * itself; {@link CompletionServiceExample} shows what to do there.
     *
     * @param pool     the pool to stop.
     * @param patience how long to wait for the tasks, and then again for the interrupted ones.
     * @return true if no task is running any more, false if one ignores the interrupt.
     * @throws InterruptedException if interrupted while waiting; the tasks are interrupted and cancelled first.
     */
    public static boolean stop(ExecutorService pool, Duration patience) throws InterruptedException {
        pool.shutdown();
        boolean ended = false;
        try {
            ended = pool.awaitTermination(patience.toNanos(), TimeUnit.NANOSECONDS);
        } finally {
            if (!ended) {
                for (Runnable neverStarted : pool.shutdownNow()) {
                    if (neverStarted instanceof Future<?> future) { // not so if it came through execute()
                        future.cancel(false);
                    }
                }
            }
        }
        return ended || pool.awaitTermination(patience.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * BROKEN: the usual recipe. It ignores what shutdownNow() returns, and whoever waits for one of those
     * tasks waits for ever.
     *
     * @param pool     the pool to stop.
     * @param patience how long to wait for the tasks, and then again for the interrupted ones.
     * @return true if no task is running any more, false if one ignores the interrupt.
     * @throws InterruptedException if interrupted while waiting.
     */
    public static boolean stopForgettingTheRest(ExecutorService pool, Duration patience) throws InterruptedException {
        pool.shutdown();
        if (pool.awaitTermination(patience.toNanos(), TimeUnit.NANOSECONDS)) {
            return true;
        }
        pool.shutdownNow();
        return pool.awaitTermination(patience.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Sends to customers of whom one has a bad address, and then stops a pool that is not done yet.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        List<String> customers = List.of("Ann", "Bob", "Cid");
        Sender badAddress = customer -> {
            if ("Bob".equals(customer)) {
                throw new IllegalArgumentException("bad address");
            }
        };
        System.out.println("Sending to Ann, Bob and Cid, Bob's address is bad:");
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            System.out.println("  submit() and get(): " + sendAll(pool, customers, badAddress));
        }
        System.out.println("  submit() alone:     " + failuresReported(pool ->
                sendLosingFailures(pool, customers, badAddress)) + " failures reported");
        System.out.println("  execute():          " + failuresReported(pool ->
                sendReportingFailures(pool, customers, badAddress)) + " failures reported");

        System.out.println("One thread, stopped while it sends to Ann. The caller waiting for all three:");
        System.out.println("  the rest cancelled: " + whatTheCallerGets(ExecutorServiceExample::stop));
        System.out.println("  the rest forgotten: " + whatTheCallerGets(ExecutorServiceExample::stopForgettingTheRest));
    }

    private static int failuresReported(Consumer<ExecutorService> sending) throws InterruptedException {
        AtomicInteger reported = new AtomicInteger();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2, task -> {
            Thread thread = Thread.ofPlatform()
                    .uncaughtExceptionHandler((failed, e) -> reported.incrementAndGet()).unstarted(task);
            threads.add(thread);
            return thread;
        })) {
            sending.accept(pool);
        }
        for (Thread thread : threads) {
            thread.join(); // the pool has ended, but a thread may still be in its handler
        }
        return reported.get();
    }

    /** One of the two ways to stop. */
    private interface Stop {
        boolean stop(ExecutorService pool, Duration patience) throws InterruptedException;
    }

    private static String whatTheCallerGets(Stop how) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        CountDownLatch sending = new CountDownLatch(1);
        CompletableFuture<List<Result>> results = new CompletableFuture<>();
        Thread caller = Thread.ofPlatform().start(() -> {
            try {
                results.complete(sendAll(pool, List.of("Ann", "Bob", "Cid"), customer -> {
                    sending.countDown();
                    Thread.sleep(Duration.ofMinutes(1)); // a slow mail server
                }));
            } catch (InterruptedException e) {
                results.cancel(false);
            }
        });
        sending.await();
        how.stop(pool, Duration.ofMillis(200));
        if (caller.join(Duration.ofMillis(500))) {
            return results.join().toString();
        }
        caller.interrupt();
        caller.join();
        return "still waiting, although the pool has ended: " + pool.isTerminated();
    }
}
