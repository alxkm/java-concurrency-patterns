package org.alxkm.patterns.executors;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Three pools from the Executors class, given the same five tasks, and how many threads each one uses.
 * <p>
 * No task ends before the last one is submitted, so no thread is free to take a second task until then.
 * That makes the numbers exact: 3 for the fixed pool of 3, 5 for the cached pool, 1 for the single thread.
 */
public class ExecutorsExample {

    /** Tasks submitted to each pool. */
    private static final int TASKS = 5;

    public static void main(String[] args) {
        // Example 1: FixedThreadPool
        System.out.println("FixedThreadPool used " + fixedThreadPoolExample() + " threads");

        // Example 2: CachedThreadPool
        System.out.println("CachedThreadPool used " + cachedThreadPoolExample() + " threads");

        // Example 3: SingleThreadExecutor
        System.out.println("SingleThreadExecutor used " + singleThreadExecutorExample() + " threads");
    }

    /**
     * A fixed pool caps the thread count whatever arrives: 5 tasks, 3 threads.
     *
     * @return how many distinct threads ran the tasks.
     */
    public static int fixedThreadPoolExample() {
        System.out.println("FixedThreadPool Example:");

        // Create a FixedThreadPool with 3 threads
        ExecutorService executor = Executors.newFixedThreadPool(3);

        Set<Long> threadIds = submitTasks(executor);
        shutdownExecutor(executor);
        return threadIds.size();
    }

    /**
     * A cached pool creates a thread per task when none is free, so it has no upper bound. Convenient,
     * and the reason it is the wrong default for untrusted load: the thread count follows the arrival
     * rate.
     *
     * @return how many distinct threads ran the tasks.
     */
    public static int cachedThreadPoolExample() {
        System.out.println("\nCachedThreadPool Example:");

        // Create a CachedThreadPool
        ExecutorService executor = Executors.newCachedThreadPool();

        Set<Long> threadIds = submitTasks(executor);
        shutdownExecutor(executor);
        return threadIds.size();
    }

    /**
     * A single-thread executor runs everything on one thread, in submission order. That ordering is
     * the reason to pick it: it serialises work without you writing a lock.
     *
     * @return how many distinct threads ran the tasks, which is always 1.
     */
    public static int singleThreadExecutorExample() {
        System.out.println("\nSingleThreadExecutor Example:");

        // Create a SingleThreadExecutor
        ExecutorService executor = Executors.newSingleThreadExecutor();

        Set<Long> threadIds = submitTasks(executor);
        shutdownExecutor(executor);
        return threadIds.size();
    }

    /**
     * Submits the same tasks to whichever executor it is given. They all wait for the last one to be
     * submitted, and so keep their threads busy until then.
     *
     * @param executor the executor under demonstration.
     * @return the ids of the threads that ran the tasks; read it after the executor has drained.
     */
    private static Set<Long> submitTasks(ExecutorService executor) {
        Set<Long> threadIds = ConcurrentHashMap.newKeySet();
        CountDownLatch allSubmitted = new CountDownLatch(1);
        for (int i = 0; i < TASKS; i++) {
            final int taskId = i;
            executor.submit(() -> {
                threadIds.add(Thread.currentThread().threadId());
                System.out.println("Task " + taskId + " executed by thread: " + Thread.currentThread().getName());
                try {
                    allSubmitted.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        allSubmitted.countDown();
        return threadIds;
    }

    /**
     * Shutdown the given executor.
     *
     * @param executor the executor to shutdown
     */
    private static void shutdownExecutor(ExecutorService executor) {
        // Shutdown the executor
        executor.shutdown();
        try {
            // Wait for all tasks to complete or for 5 seconds, whichever comes first
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                // If not all tasks completed within 5 seconds, force shutdown
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            // Interrupted while waiting: cancel the stragglers and hand the interrupt on, rather
            // than returning as though the pool had drained.
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}

