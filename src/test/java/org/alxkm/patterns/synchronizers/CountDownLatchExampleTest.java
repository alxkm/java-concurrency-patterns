package org.alxkm.patterns.synchronizers;

import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * When a thread that waits for other threads' tasks goes on.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CountDownLatchExampleTest {

    @Test
    void theWaitEndsWithTheLastTask() throws Exception {
        CountDownLatchExample tasks = new CountDownLatchExample(2);
        FutureTask<Long> waiting = new FutureTask<>(() -> {
            tasks.waitForCompletion();
            return tasks.remaining();
        });
        Thread waiter = Thread.ofPlatform().daemon().start(waiting);

        tasks.performTask(() -> assertEquals(2, tasks.remaining(), "a task counts when it ends"));
        Await.until("the waiter to wait", () -> waiter.getState() == Thread.State.WAITING);
        assertFalse(waiting.isDone());
        tasks.performTask(() -> { });

        assertEquals(0, waiting.get());
    }

    @Test
    void aTaskThatThrowsCountsToo() throws InterruptedException {
        CountDownLatchExample tasks = new CountDownLatchExample(1);
        RuntimeException failure = new IllegalStateException("failed");

        assertSame(failure, assertThrows(IllegalStateException.class, () -> tasks.performTask(() -> {
            throw failure;
        })));

        assertEquals(0, tasks.remaining());
        tasks.waitForCompletion();
    }
}
