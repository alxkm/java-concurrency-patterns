package org.alxkm.patterns.mutex;

import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * No increment is lost when many threads increment at once. Each thread has enough of them to do that the
 * threads overlap: with one increment for each task, a counter without a lock can pass.
 */
@Timeout(value = 60, unit = SECONDS)
class MutexExampleTest {

    private static final int THREADS = 8;
    private static final int INCREMENTS = 20_000;

    @Test
    void noIncrementIsLost() throws InterruptedException {
        MutexExample counter = new MutexExample();

        Concurrently.run(THREADS, INCREMENTS, counter::increment);

        assertEquals(THREADS * INCREMENTS, counter.getCounter());
    }
}
