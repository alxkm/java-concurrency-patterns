package org.alxkm.patterns.queue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * A bounded queue of jobs, where doing a job may bring up more jobs, as a crawler finds links on a page.
 * It shows the two things to know about an ArrayBlockingQueue besides put() and take().
 * <p>
 * <b>Who gets the free slot.</b> When the queue is full, put() waits. A take() wakes the producer that has
 * waited longest, but by default it does not keep the slot for it: any thread that comes along before the
 * producer is running again may take the slot, and the producer goes back to waiting, now behind all the
 * others. The second constructor argument, {@code fair}, makes threads get the queue's lock in the order
 * they asked for it, so a thread that comes after the take() is behind the producer. It costs throughput,
 * because the lock is handed to a thread that first has to wake up.
 * <p>
 * <b>Workers must not wait for room in the queue they empty.</b> If every worker is in put() with a new job
 * ({@link #workPuttingBack}), nobody is left to take one, and they wait for ever. The default order hides
 * this: a worker has just freed a slot by its own take(), and usually gets it back before a waiting
 * producer does. It works in a quiet test and hangs under load, or as soon as one job brings up more jobs
 * than there is room for. {@link #work} never waits: what does not fit, the worker does itself.
 *
 * @param <T> the type of the jobs.
 */
public final class ArrayBlockingQueueExample<T> {
    private final BlockingQueue<T> jobs;

    /**
     * Creates an empty queue.
     *
     * @param capacity how many jobs fit.
     * @param fair     true to let waiting threads go first.
     */
    public ArrayBlockingQueueExample(int capacity, boolean fair) {
        jobs = new ArrayBlockingQueue<>(capacity, fair);
    }

    /**
     * Adds a job from outside, waiting for room. Right for a producer, which should slow down when the
     * workers cannot keep up.
     *
     * @param job the job.
     * @throws InterruptedException if interrupted while waiting; the job is not added.
     */
    public void submit(T job) throws InterruptedException {
        jobs.put(job);
    }

    /**
     * Counts the jobs in the queue.
     *
     * @return how many jobs wait for a worker.
     */
    public int queued() {
        return jobs.size();
    }

    /**
     * Takes one job, waiting for it if there is none, and does it. New jobs go to the queue as long as
     * there is room, for other workers to take. The rest this worker does itself before it returns, the
     * newest first, which keeps the list of them short.
     *
     * @param worker does a job and returns the jobs it brought up.
     * @return how many jobs were done.
     * @throws InterruptedException if interrupted while waiting for a job.
     */
    public int work(Function<? super T, ? extends List<T>> worker) throws InterruptedException {
        Deque<T> own = new ArrayDeque<>();
        own.push(jobs.take());
        int done = 0;
        while (!own.isEmpty()) {
            for (T job : worker.apply(own.pop())) {
                if (!jobs.offer(job)) {
                    own.push(job);
                }
            }
            done++;
        }
        return done;
    }

    /**
     * BROKEN: takes one job, does it and waits for room for the new ones. When all workers wait here, no
     * one makes room.
     *
     * @param worker does a job and returns the jobs it brought up.
     * @return how many jobs were done, always 1.
     * @throws InterruptedException if interrupted while waiting.
     */
    public int workPuttingBack(Function<? super T, ? extends List<T>> worker) throws InterruptedException {
        for (T job : worker.apply(jobs.take())) {
            jobs.put(job);
        }
        return 1;
    }

    /**
     * Lets a producer wait at a full queue, then takes a job and at once offers another one, and counts how
     * often the offer gets the slot that the producer was waiting for.
     *
     * @param fair   how to create the queue.
     * @param rounds how many times to try.
     * @return how many times the producer was overtaken.
     * @throws InterruptedException if interrupted.
     */
    static int overtaken(boolean fair, int rounds) throws InterruptedException {
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(1, fair);
        int overtaken = 0;
        for (int i = 0; i < rounds; i++) {
            queue.put("first");
            Thread producer = start(() -> queue.put("waited"));
            while (producer.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
            }
            queue.take();
            if (queue.offer("came later")) {
                overtaken++;
                queue.take();
            }
            producer.join();
            queue.take();
        }
        return overtaken;
    }

    /**
     * Counts how often a waiting producer is overtaken, and then does a tree of jobs in both ways.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        System.out.println("A producer waiting at a full queue was overtaken, out of 1000 times:");
        System.out.println("  by default: " + overtaken(false, 1000));
        System.out.println("  fair:       " + overtaken(true, 1000));

        System.out.println("364 jobs, 2 workers, room for 4 in the queue:");
        System.out.println("  waiting for room:           " + doTree(ArrayBlockingQueueExample::workPuttingBack));
        System.out.println("  doing what does not fit:    " + doTree(ArrayBlockingQueueExample::work));
    }

    /** One of the two ways to work. */
    private interface Way {
        int work(ArrayBlockingQueueExample<Integer> queue, Function<Integer, List<Integer>> worker)
                throws InterruptedException;
    }

    /** Every job with a level above 0 brings up three jobs of the level below. */
    private static String doTree(Way way) throws InterruptedException {
        int total = 364; // 1 + 3 + 9 + 27 + 81 + 243
        CountDownLatch left = new CountDownLatch(total);
        ArrayBlockingQueueExample<Integer> queue = new ArrayBlockingQueueExample<>(4, false);
        Function<Integer, List<Integer>> worker = level -> {
            left.countDown();
            return level == 0 ? List.of() : Collections.nCopies(3, level - 1);
        };
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            workers.add(start(() -> {
                while (true) {
                    way.work(queue, worker);
                }
            }));
        }
        queue.submit(5);
        boolean finished = left.await(1, TimeUnit.SECONDS);
        String result = finished ? "all done"
                : "stuck after " + (total - left.getCount()) + " jobs, with " + queue.queued() + " in the queue";
        for (Thread thread : workers) {
            thread.interrupt();
            thread.join();
        }
        return result;
    }

    /** Something that waits. */
    private interface Waiting {
        void run() throws InterruptedException;
    }

    private static Thread start(Waiting action) {
        return Thread.ofPlatform().daemon().start(() -> {
            try {
                action.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // told to stop
            }
        });
    }
}
