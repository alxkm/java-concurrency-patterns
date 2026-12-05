package org.alxkm.patterns.queue;

import org.alxkm.patterns.queue.ProducerConsumerBlockingQueueExample.Item;
import org.alxkm.patterns.queue.ProducerConsumerBlockingQueueExample.Result;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.alxkm.patterns.queue.ProducerConsumerBlockingQueueExample.STOP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ProducerConsumerBlockingQueueExample}: the bounded queue holds producers back, the
 * pill stops consumers after the work, an interrupt stops them before it, and a consumer that swallows
 * the interrupt never waits again.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ProducerConsumerBlockingQueueExampleTest {

    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "queue-test");
        thread.setDaemon(true);
        return thread;
    });

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
        Thread.interrupted(); // a test that interrupts this thread must not leave the flag behind
    }

    /** Real threads: every item is taken exactly once, every consumer stops, nothing is left behind. */
    @Test
    void everyItemIsTakenOnceAndEveryConsumerStops() throws InterruptedException {
        int producers = 3;
        int perProducer = 10_000;

        Result result = ProducerConsumerBlockingQueueExample.run(producers, perProducer, 4, 8);

        int total = producers * perProducer;
        boolean[] seen = new boolean[total];
        int count = 0;
        for (List<Integer> mine : result.takenPerConsumer()) {
            for (int value : mine) {
                assertFalse(seen[value], "item " + value + " taken twice");
                seen[value] = true;
                count++;
            }
        }
        assertEquals(total, count, "items lost");
        assertEquals(0, result.leftInQueue(), "every STOP was taken too");
    }

    /** One producer's items reach a single consumer in the order they were put: the queue is FIFO. */
    @Test
    void aSingleConsumerSeesOneProducersItemsInOrder() throws InterruptedException {
        Result result = ProducerConsumerBlockingQueueExample.run(1, 1_000, 1, 4);

        List<Integer> taken = result.takenPerConsumer().get(0);
        assertEquals(1_000, taken.size());
        for (int i = 0; i < taken.size(); i++) {
            assertEquals(i, taken.get(i));
        }
    }

    @Test
    void aConsumerStopsAtThePillAfterTheItemsBeforeIt() throws InterruptedException {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(8);
        queue.addAll(List.of(new Item(1), new Item(2), new Item(3), STOP, new Item(4)));

        assertEquals(List.of(1, 2, 3), ProducerConsumerBlockingQueueExample.consume(queue));
        assertEquals(List.of(new Item(4)), List.copyOf(queue), "what comes after the pill is not its business");
    }

    /** STOP is compared by identity: an item that merely equals it is an ordinary item. */
    @Test
    void anItemEqualToThePillDoesNotStopAConsumer() throws InterruptedException {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(8);
        queue.addAll(List.of(new Item(-1), new Item(7), STOP));

        assertEquals(List.of(-1, 7), ProducerConsumerBlockingQueueExample.consume(queue));
    }

    /**
     * Interrupting is what shutdownNow() does. It stops the consumer at once, with the work still queued:
     * take() throws even though items are waiting.
     */
    @Test
    void anInterruptStopsAConsumerWithItemsStillQueued() {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(8);
        queue.addAll(List.of(new Item(1), new Item(2), new Item(3), STOP));

        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> ProducerConsumerBlockingQueueExample.consume(queue));

        assertEquals(4, queue.size(), "nothing was taken");
    }

    /**
     * The failure itself: once interrupted, the consumer that catches the exception and loops never waits
     * again. Every round throws at once, here a hundred thousand of them on an empty queue. If this ever
     * returns early, the example no longer shows the problem.
     */
    @Test
    void aConsumerThatSwallowsTheInterruptSpins() throws Exception {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(8);
        AtomicReference<Thread> consumer = new AtomicReference<>();
        Future<Integer> wasted = executor.submit(() -> {
            consumer.set(Thread.currentThread());
            return ProducerConsumerBlockingQueueExample.consumeSwallowingInterrupts(queue, 100_000);
        });
        Await.until("the consumer started", () -> consumer.get() != null);

        consumer.get().interrupt();

        assertEquals(100_000, wasted.get(10, TimeUnit.SECONDS));
    }

    /**
     * With no consumer, a producer gets exactly the capacity ahead and then waits in put(). Each take
     * lets it put one more.
     */
    @Test
    void aFullQueueHoldsTheProducerBack() throws Exception {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(2);
        AtomicReference<Thread> producer = new AtomicReference<>();
        Future<?> producing = executor.submit(() -> {
            producer.set(Thread.currentThread());
            ProducerConsumerBlockingQueueExample.produce(queue, 0, 4);
            return null;
        });

        Await.until("the producer waits on a full queue",
                () -> producer.get() != null && producer.get().getState() == Thread.State.WAITING);
        assertEquals(2, queue.size());
        assertFalse(producing.isDone());

        assertEquals(new Item(0), queue.take());
        Await.until("the producer put one more and waits again",
                () -> queue.size() == 2 && producer.get().getState() == Thread.State.WAITING);
        assertEquals(new Item(1), queue.take());
        assertEquals(new Item(2), queue.take());

        producing.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(new Item(3)), List.copyOf(queue));
    }

    /** An interrupted producer stops: no later item is put, and the caller learns why. */
    @Test
    void anInterruptedProducerPutsNothingMore() {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(8);

        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> ProducerConsumerBlockingQueueExample.produce(queue, 0, 5));

        assertTrue(queue.isEmpty());
    }

    @Test
    void mainRuns() throws InterruptedException {
        ProducerConsumerBlockingQueueExample.main(new String[0]);
    }
}
