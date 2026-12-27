package org.alxkm.patterns.executors;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Where a ThreadPoolExecutor puts a new task, and what becomes of one it has no place for.
 * <p>
 * <b>The order is core threads, queue, extra threads.</b> A new task gets a new thread while there are
 * fewer than corePoolSize. After that it goes to the queue, even if maximumPoolSize is far away. Only when
 * the queue is full does the pool start an extra thread. So:
 * <ul>
 *   <li>With an unbounded queue maximumPoolSize means nothing. The pool never grows past its core.</li>
 *   <li>An extra thread begins with the task that did not fit, so that task overtakes all those in the
 *   queue.</li>
 *   <li>To have the threads first and the queue afterwards, make the core as large as the maximum and let
 *   core threads end when idle ({@link #threadsFirst}).</li>
 * </ul>
 * <b>With the queue full and all threads busy, the handler decides.</b> The default, AbortPolicy, throws.
 * The other three that come with the JDK can lose a task without telling anyone, and then a thread in
 * get() waits for ever:
 * <ul>
 *   <li>DiscardPolicy drops the new task, and leaves its future as it is.</li>
 *   <li>DiscardOldestPolicy does the same to the task that has waited longest.</li>
 *   <li>CallerRunsPolicy runs the task on the thread that submitted it, which also slows that thread down.
 *   But once the pool is shut down it drops the task, and so does DiscardOldestPolicy.</li>
 * </ul>
 * {@link #cancelNewest}, {@link #cancelOldest} and {@link #callerRunsOrThrows} make the same three choices
 * and tell whoever waits. They are handlers: {@code pool.setRejectedExecutionHandler(
 * ThreadPoolExecutorExample::cancelNewest)}.
 */
public final class ThreadPoolExecutorExample {
    private static final String ROW = "  %-20s %-11s %-20s %s%n";

    private ThreadPoolExecutorExample() {
    }

    /**
     * Creates a pool that starts extra threads only when its queue is full, as every ThreadPoolExecutor does.
     *
     * @param core      threads that are kept.
     * @param max       the most threads there can be.
     * @param queued    how many tasks can wait.
     * @param keepAlive how long an extra thread waits for a task before it ends.
     * @return the pool.
     */
    public static ThreadPoolExecutor queueFirst(int core, int max, int queued, Duration keepAlive) {
        return new ThreadPoolExecutor(core, max, keepAlive.toNanos(), TimeUnit.NANOSECONDS,
                new ArrayBlockingQueue<>(queued));
    }

    /**
     * Creates a pool that starts all its threads before it lets a task wait. Every thread is a core thread,
     * and an idle one ends, so the pool shrinks again, down to none.
     *
     * @param max       the most threads there can be.
     * @param queued    how many tasks can wait.
     * @param keepAlive how long a thread waits for a task before it ends, more than zero.
     * @return the pool.
     */
    public static ThreadPoolExecutor threadsFirst(int max, int queued, Duration keepAlive) {
        ThreadPoolExecutor pool = queueFirst(max, max, queued, keepAlive);
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * DiscardPolicy that tells: drops the new task and cancels its future, so get() throws
     * CancellationException. A task that came through execute() has no future, and is dropped in silence.
     *
     * @param task the task there is no place for.
     * @param pool the pool.
     */
    public static void cancelNewest(Runnable task, ThreadPoolExecutor pool) {
        cancel(task);
    }

    /**
     * DiscardOldestPolicy that tells: cancels the task that has waited longest and tries the new one again.
     * After shutdown() the queued tasks are still to be done, so it is the new one that is cancelled. The
     * pool's queue must have room for at least one task, or there is never anything to make room with.
     *
     * @param task the task there is no place for.
     * @param pool the pool.
     */
    public static void cancelOldest(Runnable task, ThreadPoolExecutor pool) {
        if (pool.isShutdown()) {
            cancel(task);
            return;
        }
        Runnable oldest = pool.getQueue().poll();
        if (oldest != null) { // a thread of the pool may have taken it just now
            cancel(oldest);
        }
        pool.execute(task);
    }

    /**
     * CallerRunsPolicy that tells: the thread that submits the task does it, unless the pool is shut down.
     *
     * @param task the task there is no place for.
     * @param pool the pool.
     * @throws RejectedExecutionException if the pool is shut down.
     */
    public static void callerRunsOrThrows(Runnable task, ThreadPoolExecutor pool) {
        if (pool.isShutdown()) {
            throw new RejectedExecutionException("the pool is shut down");
        }
        task.run();
    }

    private static void cancel(Runnable task) {
        if (task instanceof Future<?> future) {
            future.cancel(false);
        }
    }

    /**
     * Where the pool put each of the tasks, numbered from 1.
     *
     * @param started got a thread at once.
     * @param waiting went to the queue.
     * @param refused found no place.
     */
    public record Places(List<Integer> started, List<Integer> waiting, List<Integer> refused) {
    }

    /**
     * Gives the pool tasks that all last until the last one is submitted, sees where each one goes, and
     * then lets the pool finish them and end.
     *
     * @param pool  a pool that has had no tasks yet, with the default handler.
     * @param tasks how many tasks.
     * @return where they went.
     */
    static Places place(ThreadPoolExecutor pool, int tasks) {
        Places places = new Places(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        CountDownLatch allSubmitted = new CountDownLatch(1);
        try {
            for (int i = 1; i <= tasks; i++) {
                int threads = pool.getPoolSize();
                try {
                    pool.submit(waitFor(allSubmitted));
                    // No thread is free, so the task is in the queue unless there is a new thread for it.
                    (pool.getPoolSize() > threads ? places.started : places.waiting).add(i);
                } catch (RejectedExecutionException e) {
                    places.refused.add(i);
                }
            }
        } finally {
            allSubmitted.countDown();
            pool.shutdown();
        }
        return places;
    }

    /** What became of a task, once the pool has ended. */
    enum Fate {
        DONE, DONE_BY_THE_CALLER, REFUSED, CANCELLED,
        /** Neither done nor cancelled, and no thread left to do it: get() waits for ever. */
        FORGOTTEN
    }

    /**
     * What became of the last two of three tasks.
     *
     * @param second the one that was in the queue.
     * @param third  the one there was no place for.
     */
    record Fates(Fate second, Fate third) {
    }

    /**
     * Gives three tasks to a pool with one thread and room for one in the queue.
     *
     * @param handler  decides about the third task.
     * @param shutDown true to shut the pool down before the third task.
     * @return what became of the second and the third task.
     * @throws InterruptedException if interrupted.
     */
    static Fates oneTooMany(RejectedExecutionHandler handler, boolean shutDown) throws InterruptedException {
        ThreadPoolExecutor pool = queueFirst(1, 1, 1, Duration.ZERO);
        pool.setRejectedExecutionHandler(handler);
        CountDownLatch allSubmitted = new CountDownLatch(1);
        AtomicReference<Thread> ranThird = new AtomicReference<>();
        Future<?> second;
        Future<?> third;
        try {
            pool.submit(waitFor(allSubmitted));
            second = pool.submit(() -> { });
            if (shutDown) {
                pool.shutdown();
            }
            try {
                third = pool.submit(() -> ranThird.set(Thread.currentThread()));
            } catch (RejectedExecutionException e) {
                third = null;
            }
        } finally {
            allSubmitted.countDown();
            pool.shutdown();
        }
        if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the pool did not end");
        }
        Fate ofThird = third == null ? Fate.REFUSED : fateOf(third);
        if (ranThird.get() == Thread.currentThread()) {
            ofThird = Fate.DONE_BY_THE_CALLER;
        }
        return new Fates(fateOf(second), ofThird);
    }

    private static Fate fateOf(Future<?> future) {
        return switch (future.state()) {
            case SUCCESS -> Fate.DONE;
            case CANCELLED -> Fate.CANCELLED;
            case RUNNING -> Fate.FORGOTTEN; // not done, as state() has it; the pool has ended
            case FAILED -> throw new IllegalStateException(future.exceptionNow());
        };
    }

    private static Callable<Void> waitFor(CountDownLatch latch) {
        return () -> {
            latch.await();
            return null;
        };
    }

    /**
     * Shows where six tasks go in two pools, and what each handler does with one task too many.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        Duration keepAlive = Duration.ofSeconds(1);
        System.out.println("Six long tasks, at most 3 threads, room for 2 in the queue:");
        System.out.println("  core of 1:     " + place(queueFirst(1, 3, 2, keepAlive), 6));
        System.out.println("  threads first: " + place(threadsFirst(3, 2, keepAlive), 6));

        System.out.println("One thread, busy, and room for one. The second task waits, the third is one too many:");
        System.out.printf(ROW, "", "second", "third", "third, after shutdown()");
        printFates("AbortPolicy", new ThreadPoolExecutor.AbortPolicy());
        printFates("DiscardPolicy", new ThreadPoolExecutor.DiscardPolicy());
        printFates("DiscardOldestPolicy", new ThreadPoolExecutor.DiscardOldestPolicy());
        printFates("CallerRunsPolicy", new ThreadPoolExecutor.CallerRunsPolicy());
        printFates("cancelNewest", ThreadPoolExecutorExample::cancelNewest);
        printFates("cancelOldest", ThreadPoolExecutorExample::cancelOldest);
        printFates("callerRunsOrThrows", ThreadPoolExecutorExample::callerRunsOrThrows);
    }

    private static void printFates(String name, RejectedExecutionHandler handler) throws InterruptedException {
        Fates full = oneTooMany(handler, false);
        System.out.printf(ROW, name, full.second, full.third, oneTooMany(handler, true).third);
    }
}
