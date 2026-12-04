package org.alxkm.patterns.queue;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Work stealing, the job a double-ended queue is made for: each worker takes its own tasks from one end,
 * and idle workers steal from the other.
 * <p>
 * Every worker has a deque of its own. A task can fork more tasks, and they go on the head of the deque
 * of the worker that runs it. The worker takes from the head as well, so it runs its newest task first
 * (LIFO). An idle worker steals from the tail of another worker's deque, so it gets the oldest task
 * (FIFO). The two ends matter:
 * <ul>
 *   <li>In divide and conquer the newest task is the smallest piece, and its data is still in this
 *   core's cache. The oldest is the biggest piece left, so one steal gives the thief a lot of work and
 *   it does not have to come back soon.</li>
 *   <li>Owner and thieves work on opposite ends, so most of the time they do not compete for the same
 *   node.</li>
 * </ul>
 * With one shared FIFO queue every worker would compete for the same head on every task. This is how
 * ForkJoinPool schedules (see {@link org.alxkm.patterns.forkjoinpool.ForkJoinPoolExample}), though its
 * deques are arrays made for one owner, much cheaper than a ConcurrentLinkedDeque. Use ForkJoinPool for
 * real work; this is the idea in a few lines.
 * <p>
 * When is the work done? An empty deque does not say: another worker may be running a task that is about
 * to fork more. The pool counts pending tasks instead. A task is counted before it goes on a deque and
 * uncounted only after it has run, including any forks it made, so the count reaches zero only when no
 * task is queued and none is running. The earlier version of this example stopped its consumers at the
 * first empty deque, and called poll() after isEmpty(), which throws when another consumer gets there in
 * between; {@link ConcurrentLinkedQueueExample} has both of those bugs forced.
 */
public final class ConcurrentLinkedDequeExample {

    private ConcurrentLinkedDequeExample() {
    }

    /** A piece of work. It may fork more onto the deque of the worker running it. */
    @FunctionalInterface
    public interface Task {
        void run(Worker worker);
    }

    /**
     * Workers with a deque each.
     *
     * @param tasksRun how many tasks each worker ran.
     * @param steals   how many of those it took from another worker's deque.
     */
    public record Result(List<Integer> tasksRun, List<Integer> steals) {
    }

    /** A fixed set of workers. Submit the first tasks, then call {@link #run()} once. */
    public static final class Pool {
        private final List<Worker> workers = new ArrayList<>();
        private final AtomicInteger pending = new AtomicInteger();

        public Pool(int workers) {
            for (int i = 0; i < workers; i++) {
                this.workers.add(new Worker(this, i));
            }
        }

        /** Puts a task on the head of a worker's deque. */
        public void submit(int worker, Task task) {
            pending.incrementAndGet(); // before the task can be seen, so the count never misses it
            workers.get(worker).deque.offerFirst(task);
        }

        /**
         * Runs every worker on a thread of its own until no task is queued or running.
         *
         * @return what each worker did.
         * @throws InterruptedException if interrupted while waiting for the workers.
         */
        public Result run() throws InterruptedException {
            List<Thread> threads = new ArrayList<>();
            for (Worker worker : workers) {
                threads.add(new Thread(worker::work, "worker-" + worker.index));
            }
            for (Thread thread : threads) {
                thread.start();
            }
            for (Thread thread : threads) {
                thread.join();
            }
            List<Integer> run = new ArrayList<>();
            List<Integer> steals = new ArrayList<>();
            for (Worker worker : workers) {
                run.add(worker.tasksRun);
                steals.add(worker.steals);
            }
            return new Result(run, steals);
        }

        Worker worker(int index) {
            return workers.get(index);
        }
    }

    /** One worker of a {@link Pool}. Tasks see it, to fork onto its deque. */
    public static final class Worker {
        private final Pool pool;
        private final int index;
        private final Deque<Task> deque = new ConcurrentLinkedDeque<>();
        private int tasksRun; // written by this worker's thread only, read after it is joined
        private int steals;
        private final AtomicInteger emptyLooks = new AtomicInteger(); // read by a test while this runs

        private Worker(Pool pool, int index) {
            this.pool = pool;
            this.index = index;
        }

        /** Puts a task on the head of this worker's deque, where this worker takes it next. */
        public void fork(Task task) {
            pool.submit(index, task);
        }

        private void work() {
            while (true) {
                Task task = nextTask();
                if (task == null) {
                    emptyLooks.incrementAndGet();
                    if (pool.pending.get() == 0) {
                        return;
                    }
                    Thread.onSpinWait(); // a task is still running and may fork more
                    continue;
                }
                try {
                    task.run(this);
                    tasksRun++;
                } finally {
                    pool.pending.decrementAndGet(); // after the task and its forks are counted
                }
            }
        }

        /** @return how many times this worker has found every deque empty. */
        int emptyLooks() {
            return emptyLooks.get();
        }

        /**
         * The newest task of this worker's own deque, or else the oldest task of the next worker that
         * has one.
         *
         * @return the task, or null if every deque was empty when it looked.
         */
        Task nextTask() {
            Task own = deque.pollFirst();
            if (own != null) {
                return own;
            }
            int count = pool.workers.size();
            for (int i = 1; i < count; i++) {
                Task stolen = pool.workers.get((index + i) % count).deque.pollLast();
                if (stolen != null) {
                    steals++;
                    return stolen;
                }
            }
            return null;
        }
    }

    /**
     * Adds up {@code from .. to - 1} by splitting the range in two until a piece is at most
     * {@code leaf} long, forking one half each time.
     */
    public static Task sum(long from, long to, long leaf, AtomicLong total) {
        return worker -> {
            long lo = from;
            long hi = to;
            while (hi - lo > leaf) {
                long mid = (lo + hi) >>> 1;
                worker.fork(sum(mid, hi, leaf, total)); // the right half, for this worker or a thief
                hi = mid;
            }
            long subtotal = 0;
            for (long i = lo; i < hi; i++) {
                subtotal += i;
            }
            total.addAndGet(subtotal);
        };
    }

    public static void main(String[] args) throws InterruptedException {
        Pool pool = new Pool(4);
        AtomicLong total = new AtomicLong();
        pool.submit(0, sum(0, 10_000_000, 10_000, total));

        Result result = pool.run();

        System.out.println("Sum of 0 .. 9,999,999: " + total.get() + " (expected " + 9_999_999L * 10_000_000L / 2 + ")");
        System.out.println("One task submitted to worker 0. Tasks run per worker: " + result.tasksRun()
                + ", of them stolen: " + result.steals());
    }
}
