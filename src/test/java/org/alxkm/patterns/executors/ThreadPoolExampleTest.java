package org.alxkm.patterns.executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How many threads a fixed pool uses. The number is exact: until the pool has all its threads it starts a
 * new one for every task, even if others are idle, and that thread begins with that task.
 */
@Timeout(value = 60, unit = SECONDS)
class ThreadPoolExampleTest {

    @ParameterizedTest(name = "a pool of {0} runs {1} tasks on {2} threads")
    @CsvSource({"1, 5, 1", "3, 20, 3", "2, 50, 2", "10, 10, 10", "10, 4, 4", "5, 0, 0"})
    void aPoolUsesOneThreadPerTaskUpToItsSize(int poolSize, int tasks, int threads) throws InterruptedException {
        assertEquals(threads, ThreadPoolExample.run(poolSize, tasks));
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        ThreadPoolExample.main(new String[0]);
    }
}
