package org.alxkm.patterns.queue;

/**
 * What the queues in this package offer, so that the example can run the same work on each.
 *
 * @param <E> the type of the elements.
 */
public interface BoundedQueue<E> {

    /**
     * Adds an element, waiting while the queue is full.
     *
     * @param element the element, not null.
     * @throws InterruptedException if the thread is interrupted while it waits.
     */
    void put(E element) throws InterruptedException;

    /**
     * Removes the oldest element, waiting while the queue is empty.
     *
     * @return the element.
     * @throws InterruptedException if the thread is interrupted while it waits.
     */
    E take() throws InterruptedException;

    /**
     * Returns how many elements the queue holds.
     *
     * @return the count.
     */
    int size();
}
