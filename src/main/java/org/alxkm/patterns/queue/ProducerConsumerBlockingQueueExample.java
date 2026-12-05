package org.alxkm.patterns.queue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Producers and consumers on a bounded BlockingQueue, and how to stop the consumers without losing work.
 * <p>
 * Three things the pattern has to get right, each of which the earlier version of this example got wrong:
 * <ul>
 *   <li><b>Bound the queue.</b> put() on a full ArrayBlockingQueue waits, so a producer can never get more
 *   than the capacity ahead of the consumers. The earlier version used an unbounded LinkedBlockingQueue:
 *   a producer faster than its consumers would fill the heap instead of slowing down.</li>
 *   <li><b>Tell the consumers to stop with the data.</b> A consumer blocked in take() cannot see that the
 *   producers are done. Each producer finishes, then one {@link #STOP} item per consumer goes on the
 *   queue. The queue is FIFO, so a consumer reaches its STOP only after every item queued before it, and
 *   it stops without putting it back: one per consumer, or one consumer waits for ever. This is the
 *   "poison pill". The earlier consumer looped on {@code while (true)}, so its main() never ended.</li>
 *   <li><b>Let an interrupt end the loop.</b> Interrupting is the other way to stop a consumer, and what
 *   ExecutorService.shutdownNow() does. It stops the consumer where it is: take() throws at once, even
 *   with items still queued, and those items are never processed. Fine for "abandon everything", wrong
 *   for "finish up". And the consumer has to actually stop. The earlier one caught the
 *   InterruptedException, set the flag again and went round its loop, where take() threw again at once:
 *   from then on it spun at full speed and never waited again ({@link #consumeSwallowingInterrupts}).
 *   Its producer did the same, so after an interrupt every put() failed and the remaining items were
 *   dropped without a word. Restoring the flag is right only when the method then returns.</li>
 * </ul>
 * {@link org.alxkm.patterns.producerconsumer.BasicProducerConsumerExample} stops its consumers with
 * shutdownNow() once a latch says everything was consumed; this one lets them drain the queue themselves.
 */
public final class ProducerConsumerBlockingQueueExample {

    private ProducerConsumerBlockingQueueExample() {
    }

    /**
     * What travels on the queue.
     *
     * @param value the payload.
     */
    public record Item(int value) {
    }

    /**
     * The poison pill. Consumers compare with {@code ==}, so no real item, even one with the same value,
     * can stop them.
     */
    public static final Item STOP = new Item(-1);

    /**
     * Puts {@code count} items, {@code from} upwards. Waits while the queue is full. An interrupt ends
     * it: the exception goes to the caller, and no later item is put.
     */
    public static void produce(BlockingQueue<Item> queue, int from, int count) throws InterruptedException {
        for (int i = from; i < from + count; i++) {
            queue.put(new Item(i));
        }
    }

    /**
     * Takes items until it takes {@link #STOP}.
     *
     * @return the values taken, in order.
     * @throws InterruptedException if interrupted; whatever is still queued stays there.
     */
    public static List<Integer> consume(BlockingQueue<Item> queue) throws InterruptedException {
        List<Integer> taken = new ArrayList<>();
        while (true) {
            Item item = queue.take();
            if (item == STOP) {
                return taken;
            }
            taken.add(item.value());
        }
    }

    /**
     * The earlier consumer's loop: it restores the interrupt flag and goes round again, where take()
     * throws again at once. The original never stopped; this one gives up after {@code giveUpAfter}
     * rounds, so the demonstration ends.
     *
     * @return how many times take() threw without waiting.
     */
    public static int consumeSwallowingInterrupts(BlockingQueue<Item> queue, int giveUpAfter) {
        int wasted = 0;
        while (true) {
            try {
                Item item = queue.take();
                if (item == STOP) {
                    return wasted;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                wasted++;
                if (wasted == giveUpAfter) {
                    return wasted;
                }
            }
        }
    }

    /**
     * What the consumers took.
     *
     * @param takenPerConsumer the values each consumer took.
     * @param leftInQueue      how many items were still queued at the end; zero after a clean stop.
     */
    public record Result(List<List<Integer>> takenPerConsumer, int leftInQueue) {
    }

    /**
     * Producers put {@code 0 .. producers * perProducer - 1} between them through a queue of
     * {@code capacity}, consumers take them, and once every producer has finished one STOP per consumer
     * follows.
     *
     * @throws IllegalStateException if a thread does not finish within ten seconds.
     * @throws InterruptedException  if interrupted while waiting for the threads.
     */
    public static Result run(int producers, int perProducer, int consumers, int capacity) throws InterruptedException {
        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(capacity);
        List<List<Integer>> taken = new ArrayList<>();
        List<Thread> consumerThreads = new ArrayList<>();
        for (int c = 0; c < consumers; c++) {
            List<Integer> mine = new ArrayList<>();
            taken.add(mine);
            consumerThreads.add(start("consumer-" + c, () -> mine.addAll(consume(queue))));
        }
        List<Thread> producerThreads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int from = p * perProducer;
            producerThreads.add(start("producer-" + p, () -> produce(queue, from, perProducer)));
        }

        joinAll(producerThreads);
        for (int c = 0; c < consumers; c++) {
            queue.put(STOP); // after every real item, so each consumer drains the queue before it stops
        }
        joinAll(consumerThreads);
        return new Result(taken, queue.size());
    }

    @FunctionalInterface
    private interface Work {
        void run() throws InterruptedException;
    }

    /** A daemon thread, so a consumer that never gets its STOP cannot keep the JVM alive. */
    private static Thread start(String name, Work work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // and the thread ends here
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void joinAll(List<Thread> threads) throws InterruptedException {
        for (Thread thread : threads) {
            thread.join(10_000);
            if (thread.isAlive()) {
                throw new IllegalStateException(thread.getName() + " did not finish");
            }
        }
    }

    public static void main(String[] args) throws InterruptedException {
        Result result = run(2, 10_000, 3, 16);
        int total = 0;
        for (List<Integer> mine : result.takenPerConsumer()) {
            total += mine.size();
        }
        System.out.println("2 producers x 10,000 through a queue of 16, 3 consumers stopped by a pill each: took "
                + total + ", left in the queue " + result.leftInQueue());

        BlockingQueue<Item> queue = new ArrayBlockingQueue<>(4);
        Thread.currentThread().interrupt();
        int wasted = consumeSwallowingInterrupts(queue, 10_000);
        Thread.interrupted(); // clear the flag the loop kept setting
        System.out.println("A consumer that catches the interrupt and loops: take() threw " + wasted
                + " times without waiting once");
    }
}
