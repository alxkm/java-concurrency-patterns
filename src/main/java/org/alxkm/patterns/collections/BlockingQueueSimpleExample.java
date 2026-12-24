package org.alxkm.patterns.collections;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * A bounded buffer between the threads that produce events and one thread that writes them in batches,
 * the way an asynchronous log appender works. It shows what a BlockingQueue lets the producers do when the
 * buffer is full, and how the writer batches.
 * <p>
 * Every BlockingQueue operation comes in four forms. Choosing one decides what happens when the queue
 * cannot do it now:
 * <pre>
 *            throws       returns a value   waits      waits, then gives up
 *   insert   add(e)       offer(e)          put(e)     offer(e, time, unit)
 *   remove   remove()     poll()            take()     poll(time, unit)
 *   examine  element()    peek()
 * </pre>
 * For a producer facing a full buffer that is four policies, {@link WhenFull}: fail, drop the event, wait
 * for room, or wait a while and then drop. Waiting is backpressure: the producers slow down to the
 * writer's pace. That is right when no event may be lost, and wrong when the producer is a request thread
 * that must not stall because a disk is slow. Logback's AsyncAppender makes the same choice with its
 * neverBlock setting.
 * <p>
 * Mistakes to avoid:
 * <ul>
 *   <li>offer() with its result ignored ({@link BatchingWriter#submitAndForget}). When the buffer is full
 *   the event is gone and nothing says so. Dropping is a fine policy only if the drops are counted.</li>
 *   <li>Checking remainingCapacity() or size() before add(). Another producer can take the last slot in
 *   between, and add() throws anyway. Call offer() and look at its result.</li>
 *   <li>null. Every method refuses it, because poll() and peek() use null to mean "empty".</li>
 * </ul>
 * The writer takes one event, waiting for it if there is none, and then drainTo() moves every event
 * already queued, up to the batch size, in one call. Under load the batches grow, so each write, say a
 * flush to disk, carries many events. When events trickle in, each one is written at once instead of
 * waiting for a batch to fill.
 */
public class BlockingQueueSimpleExample {

    /** What a producer does when the buffer is full. */
    public sealed interface WhenFull {
        WhenFull FAIL = new Fail();
        WhenFull DROP = new Drop();
        WhenFull WAIT = new Wait();

        static WhenFull waitAtMost(Duration timeout) {
            return new WaitAtMost(timeout);
        }

        /** add(): throws IllegalStateException. */
        record Fail() implements WhenFull {
            @Override
            public String toString() {
                return "fail, add()";
            }
        }

        /** offer(): returns false at once, and the event is dropped and counted. */
        record Drop() implements WhenFull {
            @Override
            public String toString() {
                return "drop, offer()";
            }
        }

        /** put(): waits until the writer makes room. */
        record Wait() implements WhenFull {
            @Override
            public String toString() {
                return "wait, put()";
            }
        }

        /** offer(e, timeout): waits up to the timeout for room, then the event is dropped and counted. */
        record WaitAtMost(Duration timeout) implements WhenFull {
            public WaitAtMost {
                Objects.requireNonNull(timeout);
            }

            @Override
            public String toString() {
                return "wait at most " + timeout.toMillis() + " ms, offer(e, timeout)";
            }
        }
    }

    /** Producers submit events into a bounded buffer; one thread writes them to the sink in batches. */
    public static final class BatchingWriter<E> {
        private final BlockingQueue<E> buffer;
        private final int maxBatch;
        private final WhenFull whenFull;
        private final Consumer<? super List<E>> sink;
        private final LongAdder dropped = new LongAdder();

        public BatchingWriter(int capacity, int maxBatch, WhenFull whenFull, Consumer<? super List<E>> sink) {
            if (maxBatch < 1) {
                throw new IllegalArgumentException("a batch holds at least one event: " + maxBatch);
            }
            this.buffer = new ArrayBlockingQueue<>(capacity);
            this.maxBatch = maxBatch;
            this.whenFull = Objects.requireNonNull(whenFull);
            this.sink = Objects.requireNonNull(sink);
        }

        /**
         * Puts the event in the buffer, or, if the buffer is full, does what the policy says.
         *
         * @return true if the event was queued, false if it was dropped.
         * @throws IllegalStateException if the buffer is full and the policy is to fail.
         * @throws InterruptedException  if interrupted while waiting for room.
         */
        public boolean submit(E event) throws InterruptedException {
            return switch (whenFull) {
                case WhenFull.Fail() -> buffer.add(event);
                case WhenFull.Drop() -> countIfDropped(buffer.offer(event));
                case WhenFull.Wait() -> {
                    buffer.put(event);
                    yield true;
                }
                case WhenFull.WaitAtMost(Duration timeout) ->
                        countIfDropped(buffer.offer(event, timeout.toNanos(), TimeUnit.NANOSECONDS));
            };
        }

        /** Broken: offers the event and ignores the result, so an event dropped on a full buffer is never counted. */
        public void submitAndForget(E event) {
            buffer.offer(event);
        }

        private boolean countIfDropped(boolean queued) {
            if (!queued) {
                dropped.increment();
            }
            return queued;
        }

        /**
         * Waits for an event, then moves every event already queued, up to the batch size, and writes them
         * to the sink in one call.
         *
         * @return the number of events written.
         */
        public int writeNextBatch() throws InterruptedException {
            List<E> batch = new ArrayList<>(maxBatch);
            batch.add(buffer.take());
            buffer.drainTo(batch, maxBatch - 1);
            sink.accept(batch);
            return batch.size();
        }

        /** Events dropped because the buffer was full. */
        public long dropped() {
            return dropped.sum();
        }

        /** Events in the buffer, not yet written. */
        public int queued() {
            return buffer.size();
        }
    }

    private static void waitFor(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("gave up waiting for " + what);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("A buffer of 2 events, the writer not running yet, and a third event:");
        for (WhenFull policy : List.of(WhenFull.FAIL, WhenFull.DROP, WhenFull.WAIT,
                WhenFull.waitAtMost(Duration.ofMillis(100)))) {
            System.out.println("  " + policy + ": " + submitThirdEvent(policy));
        }

        List<List<String>> written = new CopyOnWriteArrayList<>();
        BatchingWriter<String> forgetful = new BatchingWriter<>(2, 10, WhenFull.DROP, written::add);
        for (int i = 1; i <= 5; i++) {
            forgetful.submitAndForget("event " + i);
        }
        forgetful.writeNextBatch();
        System.out.println("offer() with its result ignored: 5 events submitted, written " + written
                + ", dropped as far as anyone knows: " + forgetful.dropped());

        List<Integer> sizes = new CopyOnWriteArrayList<>();
        BatchingWriter<Integer> batching = new BatchingWriter<>(10, 3, WhenFull.WAIT, batch -> sizes.add(batch.size()));
        for (int i = 0; i < 7; i++) {
            batching.submit(i);
        }
        while (batching.queued() > 0) {
            batching.writeNextBatch();
        }
        System.out.println("7 events queued, batches of at most 3: " + sizes);

        sizes.clear();
        Thread writer = new Thread(() -> {
            try {
                batching.writeNextBatch();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "writer");
        writer.start();
        waitFor("the writer to wait", () -> writer.getState() == Thread.State.WAITING);
        System.out.println("Nothing queued: the writer is " + writer.getState() + "; one event comes in");
        batching.submit(7);
        writer.join();
        System.out.println("  and is written at once, in a batch of " + sizes);

        System.out.println("4 producers x 250 events, a buffer of 100, a write that takes 1 ms: "
                + writesUnderLoad(4, 250) + " writes");
    }

    private static String submitThirdEvent(WhenFull policy) throws InterruptedException {
        BatchingWriter<String> writer = new BatchingWriter<>(2, 1, policy, batch -> { });
        writer.submit("event 1");
        writer.submit("event 2");
        if (policy instanceof WhenFull.Wait) {
            Thread producer = new Thread(() -> {
                try {
                    writer.submit("event 3");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "producer");
            producer.start();
            waitFor("the producer to wait", () -> producer.getState() == Thread.State.WAITING);
            Thread.State whileFull = producer.getState();
            writer.writeNextBatch();
            producer.join();
            return "the producer was " + whileFull + " until the writer took an event, then " + writer.queued()
                    + " events queued";
        }
        long start = System.nanoTime();
        try {
            boolean queued = writer.submit("event 3");
            long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return (queued ? "queued" : "dropped") + " after " + tookMillis + " ms, dropped " + writer.dropped();
        } catch (IllegalStateException e) {
            return "IllegalStateException: " + e.getMessage();
        }
    }

    private static int writesUnderLoad(int producers, int eventsEach) throws InterruptedException {
        AtomicInteger writes = new AtomicInteger();
        BatchingWriter<Integer> writer = new BatchingWriter<>(100, 100, WhenFull.WAIT, batch -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            writes.incrementAndGet();
        });
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            Thread producer = new Thread(() -> {
                try {
                    for (int i = 0; i < eventsEach; i++) {
                        writer.submit(i);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            producer.start();
            threads.add(producer);
        }
        int written = 0;
        while (written < producers * eventsEach) {
            written += writer.writeNextBatch();
        }
        for (Thread producer : threads) {
            producer.join();
        }
        return writes.get();
    }
}
