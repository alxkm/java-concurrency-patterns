package org.alxkm.patterns.queue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the consumers in {@link ConcurrentLinkedQueueExample}. The two races are forced, not hoped
 * for: the other thread's step runs inline at the exact point where it does the damage.
 * <p>
 * The timeout runs each test on a separate thread: a consumer that never sees the producers finish spins
 * without checking for interrupts, and would otherwise hang the build instead of failing the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentLinkedQueueExampleTest {

    /** The failure itself: the other consumer takes the only item between isEmpty() and poll(). */
    @Test
    void isEmptyThenPollFailsWhenAnotherConsumerGetsThere() {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>(List.of(1));

        assertThrows(NullPointerException.class,
                () -> ConcurrentLinkedQueueExample.drainCheckingIsEmpty(queue, queue::poll));
    }

    @Test
    void anIsEmptyLoopStartedTooEarlyTakesNothing() {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>();

        assertEquals(List.of(), ConcurrentLinkedQueueExample.drainCheckingIsEmpty(queue, () -> { }));

        queue.offer(1);
        assertEquals(1, queue.size(), "produced after the consumer stopped, and left there");
    }

    /**
     * Unlike the isEmpty() loop, this consumer finds the queue empty before the producer has started and
     * stays: the latch makes the producer wait until the consumer has seen the empty queue.
     */
    @Test
    void aConsumerThatFindsTheQueueEmptyWaitsForTheProducer() throws Exception {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger producersLeft = new AtomicInteger(1);
        CountDownLatch consumerSawEmpty = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "consumer");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<List<Integer>> consumer = executor.submit(() -> ConcurrentLinkedQueueExample
                    .consumeUntilProducersAreDone(queue, producersLeft, consumerSawEmpty::countDown));

            assertTrue(consumerSawEmpty.await(10, TimeUnit.SECONDS));
            queue.offer(1);
            queue.offer(2);
            queue.offer(3);
            producersLeft.decrementAndGet();

            assertEquals(List.of(1, 2, 3), consumer.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * The consumer finds the queue empty while a producer is still running, and waits instead of
     * stopping. The producer then offers its last item and finishes before the consumer reads the count.
     * The consumer sees the count at zero, polls once more, and gets the item. Without that last poll the
     * item would be left in the queue.
     */
    @Test
    void anItemOfferedJustBeforeTheLastProducerFinishesIsTaken() {
        Queue<Integer> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger producersLeft = new AtomicInteger(1);

        List<Integer> taken = ConcurrentLinkedQueueExample.consumeUntilProducersAreDone(queue, producersLeft, () -> {
            queue.offer(42);
            producersLeft.decrementAndGet();
        });

        assertEquals(List.of(42), taken);
        assertTrue(queue.isEmpty());
    }

    /**
     * Real threads, consumers started first: every item produced is taken exactly once, and every
     * consumer stops.
     */
    @Test
    void everyItemIsTakenExactlyOnce() throws InterruptedException {
        int producers = 3;
        int perProducer = 20_000;

        List<List<Integer>> taken = ConcurrentLinkedQueueExample.produceAndConsume(producers, perProducer, 3);

        int total = producers * perProducer;
        boolean[] seen = new boolean[total];
        int count = 0;
        for (List<Integer> mine : taken) {
            for (int item : mine) {
                assertTrue(item >= 0 && item < total, "unexpected item " + item);
                assertTrue(!seen[item], "item " + item + " taken twice");
                seen[item] = true;
                count++;
            }
        }
        assertEquals(total, count, "items left behind");
    }

    @Test
    void mainRuns() throws InterruptedException {
        ConcurrentLinkedQueueExample.main(new String[0]);
    }
}
