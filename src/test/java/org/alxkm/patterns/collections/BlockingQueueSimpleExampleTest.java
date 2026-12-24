package org.alxkm.patterns.collections;

import org.alxkm.patterns.collections.BlockingQueueSimpleExample.BatchingWriter;
import org.alxkm.patterns.collections.BlockingQueueSimpleExample.WhenFull;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link BlockingQueueSimpleExample}: what a producer does when the buffer is full under each
 * policy, the event lost by an ignored offer(), and the writer that batches with take() and drainTo().
 * <p>
 * Thread states are awaited, never slept for. The timeout runs each test on a separate thread, so a
 * producer or writer that never wakes fails the test instead of hanging the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BlockingQueueSimpleExampleTest {

    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "queue-test");
        thread.setDaemon(true);
        return thread;
    });

    private final List<List<String>> written = new CopyOnWriteArrayList<>();

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
    }

    static Stream<WhenFull> everyPolicy() {
        return Stream.of(WhenFull.FAIL, WhenFull.DROP, WhenFull.WAIT, WhenFull.waitAtMost(Duration.ofSeconds(1)));
    }

    /**
     * A writer whose buffer of 2 is already full. It writes one event at a time: with larger batches a
     * producer woken by take() may or may not get its event in before drainTo(), and so into the same batch.
     */
    private BatchingWriter<String> fullWriter(WhenFull policy) throws InterruptedException {
        BatchingWriter<String> writer = new BatchingWriter<>(2, 1, policy, written::add);
        assertTrue(writer.submit("event 1"));
        assertTrue(writer.submit("event 2"));
        return writer;
    }

    /** Runs the work on another thread and returns that thread with the work's future. */
    private <V> Running<V> start(Callable<V> work) throws InterruptedException {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<V> result = executor.submit(() -> {
            thread.set(Thread.currentThread());
            return work.call();
        });
        Await.until("the task to start", () -> thread.get() != null);
        return new Running<>(thread.get(), result);
    }

    private record Running<V>(Thread thread, Future<V> result) {
        void awaitState(Thread.State state) throws InterruptedException {
            Await.until(thread.getName() + " to be " + state, () -> thread.getState() == state);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyPolicy")
    void withRoomEveryPolicyQueuesTheEvent(WhenFull policy) throws InterruptedException {
        BatchingWriter<String> writer = new BatchingWriter<>(2, 10, policy, written::add);

        assertTrue(writer.submit("event 1"));
        assertEquals(1, writer.queued());
        assertEquals(0, writer.dropped());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyPolicy")
    void nullIsRefusedWhateverThePolicy(WhenFull policy) {
        BatchingWriter<String> writer = new BatchingWriter<>(2, 10, policy, written::add);

        assertThrows(NullPointerException.class, () -> writer.submit(null));
    }

    @Test
    void failThrowsWhenTheBufferIsFull() throws InterruptedException {
        BatchingWriter<String> writer = fullWriter(WhenFull.FAIL);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> writer.submit("event 3"));
        assertEquals("Queue full", e.getMessage());
        assertEquals(2, writer.queued());
    }

    @Test
    void dropReturnsAtOnceAndCountsTheEvent() throws InterruptedException {
        BatchingWriter<String> writer = fullWriter(WhenFull.DROP);

        assertFalse(writer.submit("event 3"));
        assertFalse(writer.submit("event 4"));

        assertEquals(2, writer.dropped());
        assertEquals(2, writer.queued());
    }

    @Test
    void waitHoldsTheProducerUntilTheWriterMakesRoom() throws Exception {
        BatchingWriter<String> writer = fullWriter(WhenFull.WAIT);

        Running<Boolean> producer = start(() -> writer.submit("event 3"));
        producer.awaitState(Thread.State.WAITING);
        assertFalse(producer.result().isDone());

        writer.writeNextBatch();

        assertTrue(producer.result().get());
        assertEquals(List.of(List.of("event 1")), written);
        writer.writeNextBatch();
        writer.writeNextBatch();
        assertEquals(List.of("event 3"), written.get(2));
    }

    @Test
    void aProducerWaitingForRoomStopsWhenInterrupted() throws Exception {
        BatchingWriter<String> writer = fullWriter(WhenFull.WAIT);
        Running<Boolean> producer = start(() -> writer.submit("event 3"));
        producer.awaitState(Thread.State.WAITING);

        producer.thread().interrupt();

        ExecutionException e = assertThrows(ExecutionException.class, () -> producer.result().get());
        assertInstanceOf(InterruptedException.class, e.getCause());
        assertEquals(2, writer.queued(), "the event was not queued");
    }

    @Test
    void waitAtMostDropsTheEventWhenNoRoomComesInTime() throws InterruptedException {
        BatchingWriter<String> writer = fullWriter(WhenFull.waitAtMost(Duration.ofMillis(200)));

        long start = System.nanoTime();
        boolean queued = writer.submit("event 3");
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(queued);
        assertTrue(tookMillis >= 200, "gave up after " + tookMillis + " ms");
        assertEquals(1, writer.dropped());
    }

    @Test
    void waitAtMostQueuesTheEventWhenRoomComesInTime() throws Exception {
        BatchingWriter<String> writer = fullWriter(WhenFull.waitAtMost(Duration.ofSeconds(20)));

        Running<Boolean> producer = start(() -> writer.submit("event 3"));
        producer.awaitState(Thread.State.TIMED_WAITING);
        writer.writeNextBatch();

        assertTrue(producer.result().get());
        assertEquals(0, writer.dropped());
        assertEquals(2, writer.queued());
    }

    @Test
    void offerWithItsResultIgnoredLosesEventsWithoutAWord() throws InterruptedException {
        BatchingWriter<String> writer = new BatchingWriter<>(2, 10, WhenFull.DROP, written::add);

        for (int i = 1; i <= 5; i++) {
            writer.submitAndForget("event " + i);
        }
        writer.writeNextBatch();

        assertEquals(List.of(List.of("event 1", "event 2")), written);
        assertEquals(0, writer.dropped(), "three events are gone and nothing counted them");
        assertEquals(0, writer.queued());
    }

    @Test
    void theWriterTakesWhatIsQueuedInBatchesOfAtMostTheMaximum() throws InterruptedException {
        BatchingWriter<String> writer = new BatchingWriter<>(10, 3, WhenFull.WAIT, written::add);
        for (int i = 1; i <= 7; i++) {
            writer.submit("event " + i);
        }

        assertEquals(3, writer.writeNextBatch());
        assertEquals(3, writer.writeNextBatch());
        assertEquals(1, writer.writeNextBatch());

        assertEquals(List.of(
                List.of("event 1", "event 2", "event 3"),
                List.of("event 4", "event 5", "event 6"),
                List.of("event 7")), written);
    }

    @Test
    void theWriterWaitsForAnEventAndWritesItWithoutWaitingForMore() throws Exception {
        BatchingWriter<String> writer = new BatchingWriter<>(10, 3, WhenFull.WAIT, written::add);

        Running<Integer> batch = start(writer::writeNextBatch);
        batch.awaitState(Thread.State.WAITING);
        assertTrue(written.isEmpty());
        writer.submit("event 1");

        assertEquals(1, batch.result().get());
        assertEquals(List.of(List.of("event 1")), written);
    }

    /**
     * Producers outrun a writer whose every write takes a millisecond, so events pile up and the writer
     * takes them in batches. Every event is written once, each producer's events stay in order, and no
     * batch is larger than the maximum.
     */
    @Test
    void underLoadTheBatchesGrowAndNothingIsLost() throws Exception {
        int producers = 4;
        int eventsEach = 500;
        int maxBatch = 50;
        BatchingWriter<String> writer = new BatchingWriter<>(100, maxBatch, WhenFull.WAIT, batch -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            written.add(batch);
        });
        List<Future<?>> running = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            String producer = "p" + p;
            running.add(executor.submit(() -> {
                for (int i = 0; i < eventsEach; i++) {
                    writer.submit(producer + " " + i);
                }
                return null;
            }));
        }

        int total = 0;
        while (total < producers * eventsEach) {
            total += writer.writeNextBatch();
        }
        for (Future<?> producer : running) {
            producer.get();
        }

        assertEquals(producers * eventsEach, total);
        assertTrue(written.size() < total, written.size() + " writes for " + total + " events");
        int[] next = new int[producers];
        for (List<String> batch : written) {
            assertTrue(batch.size() <= maxBatch, "a batch of " + batch.size());
            for (String event : batch) {
                String[] parts = event.split(" ");
                int producer = Integer.parseInt(parts[0].substring(1));
                assertEquals(next[producer]++, Integer.parseInt(parts[1]), "order of " + parts[0]);
            }
        }
        for (int p = 0; p < producers; p++) {
            assertEquals(eventsEach, next[p], "events written for p" + p);
        }
    }

    @Test
    void aBatchHoldsAtLeastOneEvent() {
        assertThrows(IllegalArgumentException.class, () -> new BatchingWriter<String>(10, 0, WhenFull.WAIT, written::add));
    }

    @Test
    void mainRuns() throws InterruptedException {
        BlockingQueueSimpleExample.main(new String[0]);
    }
}
