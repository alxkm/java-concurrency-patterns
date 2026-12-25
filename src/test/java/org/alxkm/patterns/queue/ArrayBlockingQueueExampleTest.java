package org.alxkm.patterns.queue;

import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who gets a free slot in an ArrayBlockingQueue, and why its workers must not wait for one.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ArrayBlockingQueueExampleTest {

    private final List<Thread> started = new ArrayList<>();
    private final List<String> done = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stopWhatStillWaits() throws InterruptedException {
        for (Thread thread : started) {
            thread.interrupt();
            thread.join();
        }
    }

    @Test
    void aFairQueueNeverLetsALaterThreadTakeTheSlot() throws InterruptedException {
        assertEquals(0, ArrayBlockingQueueExample.overtaken(true, 500));
    }

    @Test
    void theDefaultQueueLetsALaterThreadTakeTheSlot() throws InterruptedException {
        assertTrue(ArrayBlockingQueueExample.overtaken(false, 500) > 0);
    }

    @Test
    void submitWaitsForRoomAndJobsComeOutInOrder() throws Exception {
        ArrayBlockingQueueExample<String> queue = new ArrayBlockingQueueExample<>(1, false);
        queue.submit("a");
        Running<Void> producer = submitting(queue, "b");
        producer.awaitWaiting();
        assertEquals(1, queue.queued());

        assertEquals(1, queue.work(this::nothingMore));
        producer.result().get();
        assertEquals(1, queue.work(this::nothingMore));

        assertEquals(List.of("a", "b"), done);
    }

    @Test
    void newJobsGoToTheQueueWhileThereIsRoom() throws InterruptedException {
        ArrayBlockingQueueExample<String> queue = new ArrayBlockingQueueExample<>(3, false);
        queue.submit("a");

        assertEquals(1, queue.work(this::threeMoreForA));

        assertEquals(List.of("a"), done);
        assertEquals(3, queue.queued());
    }

    @Test
    void theWorkerDoesWhatDoesNotFit() throws InterruptedException {
        ArrayBlockingQueueExample<String> queue = new ArrayBlockingQueueExample<>(1, false);
        queue.submit("a");

        assertEquals(3, queue.work(this::threeMoreForA));

        assertEquals(List.of("a", "a3", "a2"), done);
        assertEquals(1, queue.queued(), "a1 did fit");
    }

    @Test
    void aWorkerPuttingBackHangsWhenAJobBringsUpMoreThanFits() throws Exception {
        ArrayBlockingQueueExample<String> queue = new ArrayBlockingQueueExample<>(2, false);
        queue.submit("a");

        Running<Integer> worker = start(() -> queue.workPuttingBack(this::threeMoreForA));

        assertStuck(worker, queue, 2);
        // Another worker, one that does not wait for room, is all it takes.
        queue.work(this::nothingMore);
        assertEquals(1, worker.result().get());
        assertEquals(List.of("a", "a1"), done);
    }

    @Test
    void aWorkerPuttingBackOneJobHangsWhenAWaitingProducerGetsTheSlot() throws Exception {
        ArrayBlockingQueueExample<String> queue = new ArrayBlockingQueueExample<>(1, true);
        queue.submit("a");
        Running<Void> producer = submitting(queue, "b");
        producer.awaitWaiting();

        Running<Integer> worker = start(() -> queue.workPuttingBack(job -> {
            done.add(job);
            return List.of("more of " + job);
        }));

        producer.result().get();
        assertStuck(worker, queue, 1);
        queue.work(this::nothingMore);
        assertEquals(1, worker.result().get());
        assertEquals(List.of("a", "b"), done);
    }

    @Test
    void workersThatNeverWaitForRoomFinishATreeOfJobs() throws Exception {
        ArrayBlockingQueueExample<Integer> queue = new ArrayBlockingQueueExample<>(2, true);
        CountDownLatch left = new CountDownLatch(1 + 4 + 16 + 64 + 256);
        for (int i = 0; i < 3; i++) {
            start(() -> {
                while (true) {
                    queue.work(level -> {
                        left.countDown();
                        return level == 0 ? List.of() : Collections.nCopies(4, level - 1);
                    });
                }
            });
        }

        queue.submit(4);

        assertTrue(left.await(10, SECONDS), () -> left.getCount() + " jobs left");
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        ArrayBlockingQueueExample.main(new String[0]);
    }

    /** The queue is full and its only worker is waiting in put(), so nothing will ever take from it. */
    private void assertStuck(Running<?> worker, ArrayBlockingQueueExample<?> queue, int full)
            throws InterruptedException {
        Await.until("the worker waiting with the queue full", () ->
                done.contains("a") && queue.queued() == full
                        && worker.thread().getState() == Thread.State.WAITING);
        assertFalse(worker.result().isDone());
    }

    private List<String> nothingMore(String job) {
        done.add(job);
        return List.of();
    }

    private List<String> threeMoreForA(String job) {
        done.add(job);
        return "a".equals(job) ? List.of("a1", "a2", "a3") : List.of();
    }

    private Running<Void> submitting(ArrayBlockingQueueExample<String> queue, String job) {
        return start(() -> {
            queue.submit(job);
            return null;
        });
    }

    private <V> Running<V> start(Callable<V> action) {
        FutureTask<V> result = new FutureTask<>(action);
        Thread thread = Thread.ofPlatform().daemon().start(result);
        started.add(thread);
        return new Running<>(thread, result);
    }

    private record Running<V>(Thread thread, FutureTask<V> result) {
        void awaitWaiting() throws InterruptedException {
            Await.until("the thread to wait", () -> thread.getState() == Thread.State.WAITING);
        }
    }
}
