package org.alxkm.patterns.queue;

import org.alxkm.patterns.queue.CustomBlockingQueue.RingBuffer;

import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Two ways to get {@link CustomBlockingQueue} wrong that pass a test with one producer and one
 * consumer, and where each goes wrong once there are more.
 */
public final class BrokenBlockingQueues { // NOPMD MissingStaticMethodInNonInstantiatableClass: holds the two queues

    private BrokenBlockingQueues() {
    }

    /**
     * One condition for producers and consumers alike, and signal().
     * <p>
     * signal() wakes the thread that has waited longest, whichever kind it is. Take a queue of one
     * slot with two consumers waiting on an empty queue. A put() wakes the first consumer, and before
     * it gets the lock a second producer finds the queue full and waits. The first consumer takes the
     * item and its signal() wakes the second consumer, not the producer. That consumer finds the queue
     * empty and waits again. Nobody is left to signal: the producer waits next to an empty slot and the
     * consumer waits for the item the producer holds, both for ever.
     * <p>
     * signalAll() would fix it, since every waiter then looks, at the cost of waking all of them each
     * time. Two conditions fix it without that.
     *
     * @param <E> the type of the elements.
     */
    public static final class OneCondition<E> implements BoundedQueue<E> {
        private final RingBuffer<E> items;
        private final ReentrantLock lock;
        private final Condition changed;

        /**
         * Creates a queue that holds at most {@code capacity} elements.
         *
         * @param capacity the most elements the queue can hold, at least 1.
         */
        public OneCondition(int capacity) {
            this(capacity, new ReentrantLock());
        }

        OneCondition(int capacity, ReentrantLock lock) {
            this.items = new RingBuffer<>(capacity);
            this.lock = lock;
            this.changed = lock.newCondition();
        }

        @Override
        public void put(E element) throws InterruptedException {
            Objects.requireNonNull(element, "element");
            lock.lockInterruptibly();
            try {
                while (items.isFull()) {
                    changed.await();
                }
                items.add(element);
                changed.signal(); // BROKEN: can wake a producer, which waits again
            } finally {
                lock.unlock();
            }
        }

        @Override
        public E take() throws InterruptedException {
            lock.lockInterruptibly();
            try {
                while (items.isEmpty()) {
                    changed.await();
                }
                E element = items.remove();
                changed.signal(); // BROKEN: can wake a consumer, which waits again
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
    }

    /**
     * Two conditions and signal(), but an if around await() where a while belongs.
     * <p>
     * A woken thread has to get the lock again before await() returns, and a thread that has just
     * called take() can get it first. A consumer woken for an item then finds it gone, and with an if
     * it does not look: it reads the empty slot, returns null, and the count goes to -1. A producer
     * woken for a free slot that another producer has just filled writes over the oldest item, which
     * nobody will ever take.
     *
     * @param <E> the type of the elements.
     */
    public static final class CheckingOnce<E> implements BoundedQueue<E> {
        private final RingBuffer<E> items;
        private final ReentrantLock lock;
        private final Condition notEmpty;
        private final Condition notFull;

        /**
         * Creates a queue that holds at most {@code capacity} elements.
         *
         * @param capacity the most elements the queue can hold, at least 1.
         */
        public CheckingOnce(int capacity) {
            this(capacity, new ReentrantLock());
        }

        CheckingOnce(int capacity, ReentrantLock lock) {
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
                if (items.isFull()) { // BROKEN: the slot may be taken again by the time it wakes
                    notFull.await();
                }
                items.add(element);
                notEmpty.signal();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public E take() throws InterruptedException {
            lock.lockInterruptibly();
            try {
                if (items.isEmpty()) { // BROKEN: the item may be gone by the time it wakes
                    notEmpty.await();
                }
                E element = items.remove();
                notFull.signal();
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
    }
}
