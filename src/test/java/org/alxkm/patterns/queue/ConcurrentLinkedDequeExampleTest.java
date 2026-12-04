package org.alxkm.patterns.queue;

import org.alxkm.patterns.queue.ConcurrentLinkedDequeExample.Pool;
import org.alxkm.patterns.queue.ConcurrentLinkedDequeExample.Result;
import org.alxkm.patterns.queue.ConcurrentLinkedDequeExample.Task;
import org.alxkm.patterns.queue.ConcurrentLinkedDequeExample.Worker;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the work-stealing pool in {@link ConcurrentLinkedDequeExample}.
 * <p>
 * The timeout runs each test on a separate thread: idle workers spin without checking for interrupts,
 * so a pool that never sees the work finish would otherwise hang the build instead of failing the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentLinkedDequeExampleTest {

    /** One deque, both ends: its owner takes the newest task, a thief the oldest. */
    @Test
    void theOwnerTakesTheNewestTaskAndAThiefTheOldest() {
        Pool pool = new Pool(2);
        Task first = worker -> { };
        Task second = worker -> { };
        Task third = worker -> { };
        pool.submit(0, first);
        pool.submit(0, second);
        pool.submit(0, third);

        assertSame(third, pool.worker(0).nextTask(), "the owner works LIFO");
        assertSame(first, pool.worker(1).nextTask(), "a thief takes from the other end");
        assertSame(second, pool.worker(1).nextTask());
        assertNull(pool.worker(1).nextTask());
        assertNull(pool.worker(0).nextTask());
    }

    @Test
    void aThiefLooksAtEveryOtherWorker() {
        Pool pool = new Pool(3);
        Task onLast = worker -> { };
        Task onFirst = worker -> { };
        pool.submit(2, onLast);
        assertSame(onLast, pool.worker(0).nextTask(), "worker 0 finds worker 2's task past an empty worker 1");

        pool.submit(0, onFirst);
        assertSame(onFirst, pool.worker(1).nextTask(), "worker 1 wraps around past an empty worker 2 to worker 0");
    }

    /**
     * One task, given to worker 0, forks four tasks that can only finish if all four run at the same
     * time. That happens only if three of them are stolen; without stealing, the worker that forked them
     * would wait in the first one with nobody to meet.
     */
    @Test
    void forkedTasksAreStolenByIdleWorkers() throws InterruptedException {
        int workers = 4;
        Pool pool = new Pool(workers);
        CountDownLatch allRunning = new CountDownLatch(workers);
        Queue<Boolean> met = new ConcurrentLinkedQueue<>();
        pool.submit(0, worker -> {
            for (int i = 0; i < workers; i++) {
                worker.fork(w -> {
                    allRunning.countDown();
                    met.add(await(allRunning));
                });
            }
        });

        Result result = pool.run();

        assertEquals(List.of(true, true, true, true), List.copyOf(met), "every task met the other three");
        int steals = result.steals().stream().mapToInt(Integer::intValue).sum();
        // three of the four forks run away from the worker that forked them; the first task itself may
        // have been stolen too, if another worker started before worker 0
        assertTrue(steals == workers - 1 || steals == workers, "steals: " + steals);
        assertTrue(result.tasksRun().stream().allMatch(run -> run >= 1), "every worker ran a task: " + result);
        assertEquals(workers + 1, result.tasksRun().stream().mapToInt(Integer::intValue).sum());
    }

    /**
     * Real threads, divide and conquer: the total is exact, so no piece was lost or run twice, and the
     * pool ran exactly as many tasks as the split makes.
     */
    @Test
    void aForkedSumIsExactAndRunsEveryPieceOnce() throws InterruptedException {
        long n = 2_000_000;
        long leaf = 1_000;
        Pool pool = new Pool(4);
        AtomicLong total = new AtomicLong();
        pool.submit(0, ConcurrentLinkedDequeExample.sum(0, n, leaf, total));

        Result result = pool.run();

        assertEquals((n - 1) * n / 2, total.get());
        assertEquals(pieces(n, leaf), result.tasksRun().stream().mapToLong(Integer::longValue).sum());
    }

    @Test
    void aPoolWithNothingToDoStopsAtOnce() throws InterruptedException {
        Result result = new Pool(3).run();

        assertEquals(List.of(0, 0, 0), result.tasksRun());
        assertEquals(List.of(0, 0, 0), result.steals());
    }

    /**
     * A task that is running keeps the others from stopping, though every deque is empty: it may fork
     * more. Here the task waits until the two other workers have found every deque empty, then waits
     * until they have looked a few more times, which they only do if they did not stop, and only then
     * forks. A pool that stopped at the first empty look fails the second wait, inside the task, and the
     * fork never runs.
     * <p>
     * The task is submitted to worker 0, but whichever worker starts first may steal it, so "the other
     * two" are worked out inside the task.
     */
    @Test
    void idleWorkersKeepLookingWhileATaskRuns() throws InterruptedException {
        Pool pool = new Pool(3);
        AtomicLong lateRan = new AtomicLong();
        pool.submit(0, worker -> {
            List<Worker> others = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                if (pool.worker(i) != worker) {
                    others.add(pool.worker(i));
                }
            }
            awaitQuietly("the other two workers found every deque empty",
                    () -> others.get(0).emptyLooks() > 0 && others.get(1).emptyLooks() > 0);
            int before = others.get(0).emptyLooks() + others.get(1).emptyLooks();
            awaitQuietly("the other two workers are still looking",
                    () -> others.get(0).emptyLooks() + others.get(1).emptyLooks() > before + 10);
            worker.fork(w -> lateRan.incrementAndGet());
        });

        Result result = pool.run();

        assertEquals(1, lateRan.get());
        assertEquals(2, result.tasksRun().stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void mainRuns() throws InterruptedException {
        ConcurrentLinkedDequeExample.main(new String[0]);
    }

    private static long pieces(long length, long leaf) {
        if (length <= leaf) {
            return 1;
        }
        long left = length / 2;
        return pieces(left, leaf) + pieces(length - left, leaf);
    }

    private static void awaitQuietly(String description, BooleanSupplier condition) {
        try {
            Await.until(description, condition);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
