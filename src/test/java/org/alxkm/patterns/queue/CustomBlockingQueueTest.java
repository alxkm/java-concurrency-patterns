package org.alxkm.patterns.queue;

import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.stream.IntStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the bounded queue promises, and the two orders of events that break the versions in
 * {@link BrokenBlockingQueues}.
 * <p>
 * The tests that need an order hold the queue's lock themselves and start threads while they hold it.
 * Those threads line up for the lock in the order they were started, and a ReentrantLock lets them in
 * in that order once the test lets go. Nothing else is left to timing, apart from the stress test at
 * the end, which checks what must hold whatever the timing was.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CustomBlockingQueueTest {

    private final List<Thread> started = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopWhatIsStillWaiting() throws InterruptedException {
        started.forEach(Thread::interrupt);
        for (Thread thread : started) {
            thread.join();
        }
    }

    @Test
    void takesInTheOrderItPutAcrossTheEndOfTheArray() throws InterruptedException {
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(3);
        queue.put("a");
        queue.put("b");
        queue.put("c");
        assertEquals("a", queue.take());
        queue.put("d"); // into the slot "a" left, at the start of the array

        assertEquals(3, queue.size());
        assertEquals("b", queue.take());
        assertEquals("c", queue.take());
        assertEquals("d", queue.take());
        assertEquals(0, queue.size());
    }

    @Test
    void putWaitsWhileTheQueueIsFull() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(1, lock);
        queue.put("a");

        Call<Void> put = put(queue, "b");
        awaitWaitingOnACondition(lock, put);
        assertEquals(1, queue.size());

        assertEquals("a", queue.take());
        put.result();
        assertEquals("b", queue.take());
    }

    @Test
    void takeWaitsWhileTheQueueIsEmpty() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(1, lock);

        Call<String> take = take(queue);
        awaitWaitingOnACondition(lock, take);

        queue.put("a");
        assertEquals("a", take.result());
        assertEquals(0, queue.size());
    }

    @Test
    void anInterruptedPutOrTakeLeavesTheQueueAsItWas() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        CustomBlockingQueue<String> full = new CustomBlockingQueue<>(1, lock);
        full.put("a");
        Call<Void> put = put(full, "b");
        awaitWaitingOnACondition(lock, put);
        put.thread().interrupt();
        assertInstanceOf(InterruptedException.class, put.failure());
        assertEquals(1, full.size());
        assertEquals("a", full.take());

        ReentrantLock otherLock = new ReentrantLock();
        CustomBlockingQueue<String> empty = new CustomBlockingQueue<>(1, otherLock);
        Call<String> interrupted = take(empty);
        awaitWaitingOnACondition(otherLock, interrupted);
        Call<String> other = take(empty);
        awaitWaitingOnACondition(otherLock, other);
        interrupted.thread().interrupt();
        assertInstanceOf(InterruptedException.class, interrupted.failure());

        empty.put("c");
        assertEquals("c", other.result(), "the put goes to the consumer that is still waiting");
    }

    @Test
    void refusesNullsAndACapacityBelowOne() {
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(1);
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertEquals(0, queue.size());
        assertThrows(IllegalArgumentException.class, () -> new CustomBlockingQueue<String>(0));
    }

    // A put() whose signal reaches a producer. Two consumers wait on an empty queue of one slot. A
    // first put() wakes the first of them, and a second put() gets the lock before that consumer does
    // and has to wait. The consumer takes the item and signals: the second producer has to be woken,
    // or nobody will move again.

    @Test
    void aTakeWakesTheProducerThatWaitsBehindIt() throws Exception {
        Line line = signalAfterTheWrongWaiter(CustomBlockingQueue::new);

        line.firstPut().result();
        line.secondPut().result();
        assertEquals("a", line.firstTake().result());
        assertEquals("b", line.secondTake().result());
        assertEquals(0, line.queue().size());
    }

    @Test
    void oneConditionWakesAConsumerInsteadAndEveryoneWaitsForEver() throws Exception {
        Line line = signalAfterTheWrongWaiter(BrokenBlockingQueues.OneCondition::new);

        line.firstPut().result();
        assertEquals("a", line.firstTake().result());
        awaitWaitingOnACondition(line.lock(), line.secondPut());
        awaitWaitingOnACondition(line.lock(), line.secondTake());

        // An empty slot, a producer with an item for it and a consumer that wants one, and the lock
        // free with nobody in line for it. Only a signal could move either of them, and nobody is left
        // to send one: await() on a ReentrantLock condition does not wake up by itself.
        assertFalse(line.lock().isLocked());
        assertFalse(line.lock().hasQueuedThreads());
        assertEquals(0, line.queue().size());
    }

    private Line signalAfterTheWrongWaiter(BiFunction<Integer, ReentrantLock, BoundedQueue<String>> create)
            throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        BoundedQueue<String> queue = create.apply(1, lock);
        Call<String> firstTake = take(queue);
        awaitWaitingOnACondition(lock, firstTake);
        Call<String> secondTake = take(queue);
        awaitWaitingOnACondition(lock, secondTake);

        lock.lock();
        Call<Void> firstPut;
        Call<Void> secondPut;
        try {
            firstPut = put(queue, "a");
            awaitInLineForTheLock(lock, firstPut);
            secondPut = put(queue, "b");
            awaitInLineForTheLock(lock, secondPut);
        } finally {
            lock.unlock();
        }
        return new Line(lock, queue, firstPut, secondPut, firstTake, secondTake);
    }

    private record Line(ReentrantLock lock, BoundedQueue<String> queue, Call<Void> firstPut,
                        Call<Void> secondPut, Call<String> firstTake, Call<String> secondTake) {
    }

    // A take() that gets the lock before the consumer woken for the item. A consumer waits on an empty
    // queue. A put() and a second take() line up for the lock, in that order. The put() wakes the
    // waiting consumer, which joins the line behind the second take(), and that take() gets the item.

    @Test
    void aConsumerThatFindsItsItemGoneWaitsAgain() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(1, lock);
        Call<String> woken = take(queue);
        awaitWaitingOnACondition(lock, woken);

        Call<String> barging = putThenTake(lock, queue, "a");

        assertEquals("a", barging.result());
        awaitWaitingOnACondition(lock, woken);
        queue.put("b");
        assertEquals("b", woken.result());
        assertEquals(0, queue.size());
    }

    @Test
    void checkingOnceReadsTheEmptySlotAndTheCountGoesBelowZero() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        BrokenBlockingQueues.CheckingOnce<String> queue = new BrokenBlockingQueues.CheckingOnce<>(1, lock);
        Call<String> woken = take(queue);
        awaitWaitingOnACondition(lock, woken);

        Call<String> barging = putThenTake(lock, queue, "a");

        assertEquals("a", barging.result());
        assertNull(woken.result());
        assertEquals(-1, queue.size());
    }

    private Call<String> putThenTake(ReentrantLock lock, BoundedQueue<String> queue, String element)
            throws InterruptedException {
        lock.lock();
        try {
            Call<Void> put = put(queue, element);
            awaitInLineForTheLock(lock, put);
            Call<String> take = take(queue);
            awaitInLineForTheLock(lock, take);
            return take;
        } finally {
            lock.unlock();
        }
    }

    // The same for producers. A queue of one slot holds "a" and a producer waits to put "b". A take()
    // and a put("c") line up for the lock, in that order. The take() wakes the waiting producer, which
    // joins the line behind put("c"), and put("c") fills the slot.

    @Test
    void aProducerThatFindsItsSlotFilledWaitsAgain() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        CustomBlockingQueue<String> queue = new CustomBlockingQueue<>(1, lock);
        queue.put("a");
        Call<Void> woken = put(queue, "b");
        awaitWaitingOnACondition(lock, woken);

        Call<String> take = takeThenPut(lock, queue, "c");

        assertEquals("a", take.result());
        awaitWaitingOnACondition(lock, woken);
        assertEquals("c", queue.take());
        woken.result();
        assertEquals("b", queue.take());
    }

    @Test
    void checkingOnceWritesOverAnItemNobodyHasTaken() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        BrokenBlockingQueues.CheckingOnce<String> queue = new BrokenBlockingQueues.CheckingOnce<>(1, lock);
        queue.put("a");
        Call<Void> woken = put(queue, "b");
        awaitWaitingOnACondition(lock, woken);

        Call<String> take = takeThenPut(lock, queue, "c");

        assertEquals("a", take.result());
        woken.result();
        assertEquals(2, queue.size(), "two items counted in a queue of one slot");
        assertEquals("b", queue.take());
        assertNull(queue.take(), "\"c\" was written over: what is left is an empty slot");
    }

    private Call<String> takeThenPut(ReentrantLock lock, BoundedQueue<String> queue, String element)
            throws InterruptedException {
        lock.lock();
        try {
            Call<String> take = take(queue);
            awaitInLineForTheLock(lock, take);
            Call<Void> put = put(queue, element);
            awaitInLineForTheLock(lock, put);
            return take;
        } finally {
            lock.unlock();
        }
    }

    @Test
    void manyProducersAndConsumersGetEachItemThroughExactlyOnce() throws InterruptedException {
        int producers = 4;
        int perProducer = 20_000;
        CustomBlockingQueue<Integer> queue = new CustomBlockingQueue<>(2);
        Queue<Integer> taken = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int first = p * perProducer;
            threads.add(start(() -> {
                for (int i = first; i < first + perProducer; i++) {
                    queue.put(i);
                }
                return null;
            }).thread());
            threads.add(start(() -> {
                for (int i = 0; i < perProducer; i++) {
                    taken.add(queue.take());
                }
                return null;
            }).thread());
        }
        for (Thread thread : threads) {
            thread.join();
        }

        assertEquals(IntStream.range(0, producers * perProducer).boxed().toList(),
                taken.stream().sorted().toList());
        assertEquals(0, queue.size());
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        CustomBlockingQueue.main(new String[0]);
    }

    private Call<Void> put(BoundedQueue<String> queue, String element) {
        return start(() -> {
            queue.put(element);
            return null;
        });
    }

    private Call<String> take(BoundedQueue<String> queue) {
        return start(queue::take);
    }

    private <T> Call<T> start(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread thread = new Thread(task, "call-" + started.size());
        started.add(thread);
        thread.start();
        return new Call<>(thread, task);
    }

    /** A put() or take() running in a thread of its own. */
    private record Call<T>(Thread thread, FutureTask<T> task) {

        T result() throws InterruptedException, ExecutionException, TimeoutException {
            return task.get(10, SECONDS);
        }

        Throwable failure() throws InterruptedException, TimeoutException {
            try {
                task.get(10, SECONDS);
            } catch (ExecutionException e) {
                return e.getCause();
            }
            throw new AssertionError("expected " + thread.getName() + " to fail");
        }
    }

    private static void awaitInLineForTheLock(ReentrantLock lock, Call<?> call) throws InterruptedException {
        Await.until(call.thread().getName() + " in line for the lock", () -> lock.hasQueuedThread(call.thread()));
    }

    /**
     * Waits until the thread is parked and not in line for the lock. A thread in put() or take() parks
     * nowhere else, so it is in await().
     */
    private static void awaitWaitingOnACondition(ReentrantLock lock, Call<?> call) throws InterruptedException {
        Await.until(call.thread().getName() + " waiting on a condition",
                () -> call.thread().getState() == Thread.State.WAITING && !lock.hasQueuedThread(call.thread())
                        && !call.task().isDone());
        assertTrue(call.thread().isAlive());
    }
}
