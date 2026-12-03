package org.alxkm.patterns.queue;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Consuming a ConcurrentLinkedQueue from several threads, and the two ways the obvious loop goes wrong.
 * <p>
 * The queue is lock-free (Michael and Scott's algorithm): every single call is thread-safe and none of
 * them blocks. What it does not make safe is a decision built from two calls. The obvious consumer is
 * <pre>{@code
 * while (!queue.isEmpty()) {
 *     int item = queue.poll();
 *     ...
 * }
 * }</pre>
 * and it has two bugs:
 * <ul>
 *   <li><b>Check-then-act.</b> Two consumers see one item, both pass isEmpty(), one poll() gets it and
 *   the other gets null, which the unboxing to int turns into a NullPointerException
 *   ({@link #drainCheckingIsEmpty}). The fix is to call poll() alone and test its result for null; that
 *   is one atomic step.</li>
 *   <li><b>Empty is not finished.</b> A consumer that starts before the producers, or overtakes them,
 *   finds the queue empty and stops, and what is produced afterwards is never consumed. Nothing in the
 *   queue says whether more is coming. The producers have to say so separately, here with a count of
 *   producers still running, and the consumer stops only when that count is zero and the queue is empty.
 *   It has to poll once more after reading the count: an item offered between its last empty poll and
 *   the count reaching zero would otherwise be left behind ({@link #consumeUntilProducersAreDone}).</li>
 * </ul>
 * While it waits, this consumer spins. That costs a core, which is fine for a short wait or for a
 * consumer that has other work to do between polls. A consumer that only waits should use a
 * BlockingQueue and take(), which parks the thread instead.
 * <p>
 * Also: size() walks the whole queue and is only a guess while other threads change it, so it is no way
 * to decide anything either.
 */
public final class ConcurrentLinkedQueueExample {

    private ConcurrentLinkedQueueExample() {
    }

    /**
     * The obvious consumer: check isEmpty(), then poll() into an int.
     *
     * @param betweenCheckAndPoll runs once, after the first check and before the first poll. It stands for
     *                            another consumer that runs while this one is paused at the worst moment.
     * @return what this consumer took.
     * @throws NullPointerException if another consumer took the item between the check and the poll.
     */
    public static List<Integer> drainCheckingIsEmpty(Queue<Integer> queue, Runnable betweenCheckAndPoll) {
        List<Integer> taken = new ArrayList<>();
        Runnable pause = betweenCheckAndPoll;
        while (!queue.isEmpty()) {
            pause.run();
            pause = () -> { };
            int item = queue.poll();
            taken.add(item);
        }
        return taken;
    }

    /**
     * Takes items until the queue is empty and no producer is left to add more.
     *
     * @param producersLeft    how many producers are still running; each one decrements it after its last
     *                         offer.
     * @param afterAnEmptyPoll runs once, the first time a poll finds the queue empty, before the count is
     *                         read. It stands for the last producer finishing at the worst moment.
     * @return what this consumer took.
     */
    public static List<Integer> consumeUntilProducersAreDone(Queue<Integer> queue, AtomicInteger producersLeft,
                                                             Runnable afterAnEmptyPoll) {
        List<Integer> taken = new ArrayList<>();
        Runnable pause = afterAnEmptyPoll;
        while (true) {
            Integer item = queue.poll();
            if (item == null) {
                pause.run();
                pause = () -> { };
                if (producersLeft.get() == 0) {
                    // Every offer happened before the count reached zero, so one more poll sees them all.
                    item = queue.poll();
                    if (item == null) {
                        return taken;
                    }
                } else {
                    Thread.onSpinWait();
                    continue;
                }
            }
            taken.add(item);
        }
    }

    /**
     * Producers offer {@code 0 .. producers * perProducer - 1} between them, while consumers take them
     * with {@link #consumeUntilProducersAreDone}. The consumers start first.
     *
     * @return what each consumer took.
     * @throws InterruptedException if interrupted while waiting for the threads.
     */
    public static List<List<Integer>> produceAndConsume(int producers, int perProducer, int consumers)
            throws InterruptedException {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger producersLeft = new AtomicInteger(producers);
        List<List<Integer>> taken = new ArrayList<>();
        CountDownLatch consumersStarted = new CountDownLatch(consumers);
        List<Thread> threads = new ArrayList<>();

        for (int c = 0; c < consumers; c++) {
            List<Integer> mine = new ArrayList<>();
            taken.add(mine);
            threads.add(new Thread(() -> {
                consumersStarted.countDown();
                mine.addAll(consumeUntilProducersAreDone(queue, producersLeft, () -> { }));
            }, "consumer-" + c));
        }
        for (int p = 0; p < producers; p++) {
            int first = p * perProducer;
            threads.add(new Thread(() -> {
                awaitQuietly(consumersStarted);
                for (int i = first; i < first + perProducer; i++) {
                    queue.offer(i);
                }
                producersLeft.decrementAndGet();
            }, "producer-" + p));
        }
        for (Thread thread : threads) {
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        return taken;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>(List.of(1));
        try {
            drainCheckingIsEmpty(queue, queue::poll);
        } catch (RuntimeException e) {
            System.out.println("isEmpty() then poll(), with another consumer in between: " + e.getClass().getSimpleName());
        }

        System.out.println("isEmpty() loop started before the producer took: "
                + drainCheckingIsEmpty(new ConcurrentLinkedQueue<>(), () -> { }));

        List<List<Integer>> taken = produceAndConsume(2, 10_000, 2);
        int total = 0;
        for (List<Integer> mine : taken) {
            total += mine.size();
        }
        System.out.println("2 producers x 10,000, 2 consumers that poll and stop when the producers are done: took "
                + total);
    }
}
