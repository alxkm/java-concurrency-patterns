package org.alxkm.patterns.synchronizers;

import java.util.concurrent.CountDownLatch;

/**
 * A CountDownLatch lets threads wait until a number of tasks in other threads have ended.
 * <p>
 * The count goes down in a finally block. Without it, a task that throws never counts down, and whoever
 * waits for the tasks waits for ever. So the latch says that all the tasks have ended, not that they
 * succeeded.
 */
public class CountDownLatchExample {
    private final CountDownLatch latch;

    /**
     * Constructs a CountDownLatchExample with the given count.
     *
     * @param count how many tasks must end before the threads waiting at the latch go on.
     */
    public CountDownLatchExample(int count) {
        this.latch = new CountDownLatch(count);
    }

    /**
     * Runs a task on the calling thread and counts down when it ends, also if it ends by throwing.
     *
     * @param task the task.
     */
    public void performTask(Runnable task) {
        try {
            task.run();
        } finally {
            latch.countDown();
        }
    }

    /**
     * Waits until as many tasks have ended as the latch was created for. Returns at once if they have.
     *
     * @throws InterruptedException if the current thread is interrupted while waiting.
     */
    public void waitForCompletion() throws InterruptedException {
        latch.await();
    }

    /**
     * Counts the tasks that have not ended yet.
     *
     * @return how many tasks are still to end.
     */
    public long remaining() {
        return latch.getCount();
    }
}
