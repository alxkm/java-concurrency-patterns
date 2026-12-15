package org.alxkm.antipatterns.lockcontention;

import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * StampedLock is easy to get wrong, because an optimistic read that fails validation has to be retried
 * under a real read lock. The counter must still count every increment.
 */
class StampedLockExampleTest {
    private static final int THREADS = 8;
    private static final int INCREMENTS = 25_000;

    @Test
    void everyIncrementIsCounted() throws InterruptedException {
        StampedLockExample counter = new StampedLockExample();

        Concurrently.run(THREADS, INCREMENTS, counter::increment);

        assertEquals(THREADS * INCREMENTS, counter.getCounter());
    }
}
