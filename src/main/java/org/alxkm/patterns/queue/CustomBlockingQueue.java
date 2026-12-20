package org.alxkm.patterns.queue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A bounded blocking queue built the way {@link java.util.concurrent.ArrayBlockingQueue} is: a ring
 * buffer, one lock, and two conditions on that lock, {@code notFull} for producers and
 * {@code notEmpty} for consumers.
 * <p>
 * Three things in {@link #put} and {@link #take} make it work, and {@link BrokenBlockingQueues}
 * gets each of them wrong:
 * <ul>
 *   <li><b>Two conditions.</b> A put() signals {@code notEmpty}, where only consumers wait, so the
 *   thread it wakes can use what it put. With one condition for both kinds of waiters, signal()
 *   wakes whichever thread has waited longest, which can be a producer woken by a put. That
 *   producer finds the queue still full and waits again, the signal is used up, and a consumer
 *   sleeps next to an item for ever. See {@link BrokenBlockingQueues.OneCondition}.</li>
 *   <li><b>signal(), not signalAll().</b> One put makes room for one take, so waking one consumer
 *   is enough, and two conditions make sure it is a consumer. signalAll() would be correct too, but
 *   every waiting consumer would wake to find one item. With a single condition, signalAll() is
 *   what makes the queue correct again, which is why the version built on synchronized has to use
 *   notifyAll().</li>
 *   <li><b>A while loop around await(), not an if.</b> A woken thread does not hold the lock yet.
 *   It joins the line for it, and a thread that called take() just now can get the lock first and
 *   take the item it was woken for. So a woken thread looks again. See
 *   {@link BrokenBlockingQueues.CheckingOnce}.</li>
 * </ul>
 * InterruptedException goes to the caller, and a put() or take() it ends has not changed the queue.
 * Null elements are refused, as ArrayBlockingQueue refuses them, so a null from take() can only mean
 * it read an empty slot.
 *
 * @param <E> the type of the elements.
 */
public class CustomBlockingQueue<E> implements BoundedQueue<E> {

    private static final int ITEMS_PER_PRODUCER = 20_000;

    private final RingBuffer<E> items;
    private final ReentrantLock lock;
    private final Condition notEmpty;
    private final Condition notFull;

    /**
     * Creates a queue that holds at most {@code capacity} elements.
     *
     * @param capacity the most elements the queue can hold, at least 1.
     */
    public CustomBlockingQueue(int capacity) {
        this(capacity, new ReentrantLock());
    }

    /**
     * Creates a queue on the given lock. The tests hold that lock to line threads up in front of it.
     */
    CustomBlockingQueue(int capacity, ReentrantLock lock) {
        this.items = new RingBuffer<>(capacity);
        this.lock = lock;
        this.notEmpty = lock.newCondition();
        this.notFull = lock.newCondition();
    }

    @Override
    public void put(E element) throws InterruptedException {
        Objects.requireNonNull(element, "element");
        lock.lockInterruptibly();
        try {
            while (items.isFull()) { // a loop: another producer may have filled the slot first
                notFull.await();
            }
            items.add(element);
            notEmpty.signal(); // only consumers wait on notEmpty
        } finally {
            lock.unlock();
        }
    }

    @Override
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (items.isEmpty()) { // a loop: another consumer may have taken the item first
                notEmpty.await();
            }
            E element = items.remove();
            notFull.signal(); // only producers wait on notFull
            return element;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int size() {
        lock.lock();
        try {
            return items.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Elements in a fixed array, added at one index and removed at another, both going round.
     * It does no locking and no checks: the queue that owns it holds its lock around every call, and
     * calls add() only when the buffer is not full and remove() only when it is not empty, as
     * ArrayBlockingQueue does with its own array.
     *
     * @param <E> the type of the elements.
     */
    static final class RingBuffer<E> {
        private final Object[] slots;
        private int putIndex;
        private int takeIndex;
        private int count;

        RingBuffer(int capacity) {
            if (capacity < 1) {
                throw new IllegalArgumentException("capacity must be at least 1: " + capacity);
            }
            this.slots = new Object[capacity];
        }

        boolean isFull() {
            return count == slots.length;
        }

        boolean isEmpty() {
            return count == 0;
        }

        int size() {
            return count;
        }

        /** Writes into the next slot, over whatever is there. */
        void add(E element) {
            slots[putIndex] = element;
            putIndex = (putIndex + 1) % slots.length;
            count++;
        }

        /** Reads the oldest slot and clears it. From an empty buffer that reads null. */
        @SuppressWarnings("unchecked")
        E remove() {
            E element = (E) slots[takeIndex];
            slots[takeIndex] = null;
            takeIndex = (takeIndex + 1) % slots.length;
            count--;
            return element;
        }
    }

    /**
     * Moves the same items through each queue, with two producers and two consumers on a queue of
     * one slot, and reports what arrived. A queue counts as stuck once nothing has been taken from it
     * for a second.
     *
     * @param args not used.
     * @throws InterruptedException if the main thread is interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        System.out.println("Two producers and two consumers, a queue of one slot, "
                + 2 * ITEMS_PER_PRODUCER + " items:");
        run("CustomBlockingQueue", new CustomBlockingQueue<>(1));
        run("OneCondition", new BrokenBlockingQueues.OneCondition<>(1));
        run("CheckingOnce", new BrokenBlockingQueues.CheckingOnce<>(1));
    }

    private static void run(String name, BoundedQueue<Integer> queue) throws InterruptedException {
        AtomicInteger delivered = new AtomicInteger();
        AtomicInteger nulls = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < 2; p++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
                        queue.put(i);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // stopped below: end quietly
                }
            }));
        }
        for (int c = 0; c < 2; c++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
                        (queue.take() == null ? nulls : delivered).incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // stopped below: end quietly
                }
            }));
        }
        int before;
        do {
            before = delivered.get() + nulls.get();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            for (Thread thread : threads) {
                thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            }
        } while (threads.stream().anyMatch(Thread::isAlive) && delivered.get() + nulls.get() != before);
        long stuck = threads.stream().filter(Thread::isAlive).count();
        threads.forEach(Thread::interrupt);
        for (Thread thread : threads) {
            thread.join();
        }
        System.out.printf("  %-21s delivered %6d, took %6d nulls, size() %d%s%n",
                name + ":", delivered.get(), nulls.get(), queue.size(),
                stuck == 0 ? "" : ", stuck with " + stuck + " threads waiting");
    }
}
