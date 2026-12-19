package org.alxkm.antipatterns.ignoringinterruptedexception;

import org.alxkm.antipatterns.ignoringinterruptedexception.PropagatingInterruptedException.Source;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What is left of an interrupt after each way of catching InterruptedException.
 * <p>
 * The sources pause for an hour after a failure, so a pause never ends by itself while a test runs: if the
 * source is asked again, it is because the interrupt ended the pause, and if the thread carries on, it is
 * because the interrupt was lost. No test waits for time to pass, except the one that shows a thread still
 * waiting.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptedExceptionHandlingTest {

    private static final Duration AN_HOUR = Duration.ofHours(1);

    private final List<Thread> threads = new ArrayList<>();
    private final List<ScriptedSource> sources = new ArrayList<>();

    @AfterEach
    void endEveryThread() throws InterruptedException {
        sources.forEach(ScriptedSource::answerFromNowOn);
        for (Thread thread : threads) {
            thread.interrupt();
            thread.join(SECONDS.toMillis(5));
            assertFalse(thread.isAlive(), thread.getName() + " outlived its test");
        }
    }

    @Test
    void aSwallowedInterruptOnlyCutsOnePauseShort() throws InterruptedException {
        ScriptedSource source = source(1);
        Outcome outcome = new Outcome();
        Thread caller = start("caller", () -> outcome.returned(IgnoringInterruptedException.fetchWithRetry(source, AN_HOUR)));
        awaitPause(caller, source, 1);

        caller.interrupt();
        caller.join(SECONDS.toMillis(5));

        assertEquals("answer 2", outcome.value.get(), "the source was asked again");
        assertFalse(outcome.interrupted.get(), "and the caller cannot tell that anybody asked it to stop");
    }

    @Test
    void shutdownNowCannotEndATaskThatSwallowsTheInterrupt() throws InterruptedException {
        ScriptedSource source = source(-1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        pool.submit(() -> IgnoringInterruptedException.fetchWithRetry(source, AN_HOUR));
        Await.until("the first attempt", () -> source.attempts.get() == 1);

        pool.shutdownNow();

        Await.until("the next attempt", () -> source.attempts.get() == 2);
        assertFalse(pool.awaitTermination(200, MILLISECONDS), "the task is back in a pause of an hour");

        source.answerFromNowOn();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, SECONDS));
    }

    @Test
    void restoringTheFlagAndGoingRoundAgainTurnsThePausesIntoASpin() throws InterruptedException {
        ScriptedSource source = source(-1);
        Outcome outcome = new Outcome();
        Thread caller = start("caller",
                () -> outcome.returned(IgnoringInterruptedException.fetchWithRetryRestoringTheFlag(source, AN_HOUR)));
        awaitPause(caller, source, 1);

        caller.interrupt();

        Await.until("the source to be asked ten thousand times, with an hour's pause between attempts",
                () -> source.attempts.get() > 10_000);
        source.answerFromNowOn();
        caller.join(SECONDS.toMillis(5));
        assertTrue(outcome.interrupted.get(), "the flag was kept, and nobody stopped");
    }

    @Test
    void wrappingWithoutTheFlagMakesTheInterruptLookLikeAnyFailure() throws InterruptedException {
        ScriptedSource silent = source(-1);
        Outcome outcome = new Outcome();
        Thread caller = start("caller", () -> outcome.call(
                () -> IgnoringInterruptedException.fetchEachWrappingWithoutTheFlag(List.of(source(0), silent), AN_HOUR)));
        awaitPause(caller, silent, 1);

        caller.interrupt();
        caller.join(SECONDS.toMillis(5));

        assertInstanceOf(IllegalStateException.class, outcome.failure.get());
        assertInstanceOf(InterruptedException.class, outcome.failure.get().getCause());
        assertFalse(outcome.interrupted.get());
    }

    @Test
    void fetchWithRetryAsksAgainAfterEachPause() throws InterruptedException {
        ScriptedSource source = source(2);

        assertEquals("answer 3", PropagatingInterruptedException.fetchWithRetry(source, Duration.ofMillis(1)));
        assertEquals(3, source.attempts.get());
    }

    @Test
    void anInterruptDuringAPauseReachesTheCaller() throws InterruptedException {
        ScriptedSource source = source(-1);
        Outcome outcome = new Outcome();
        Thread caller = start("caller", () -> outcome.call(() -> PropagatingInterruptedException.fetchWithRetry(source, AN_HOUR)));
        awaitPause(caller, source, 1);

        caller.interrupt();
        caller.join(SECONDS.toMillis(5));

        assertInstanceOf(InterruptedException.class, outcome.failure.get());
        assertEquals(1, source.attempts.get(), "the source is not asked again");
    }

    @Test
    void anInterruptThatCameBeforeThePauseIsNotLost() {
        ScriptedSource source = source(-1);

        Thread.currentThread().interrupt();

        assertThrows(InterruptedException.class, () -> PropagatingInterruptedException.fetchWithRetry(source, AN_HOUR));
        assertEquals(1, source.attempts.get());
    }

    @Test
    void shutdownNowEndsATaskThatLetsTheExceptionOut() throws InterruptedException {
        ScriptedSource source = source(-1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<String> task = pool.submit(() -> PropagatingInterruptedException.fetchWithRetry(source, AN_HOUR));
        Await.until("the first attempt", () -> source.attempts.get() == 1);

        pool.shutdownNow();

        assertTrue(pool.awaitTermination(5, SECONDS));
        assertEquals(1, source.attempts.get());
        ExecutionException failure = assertThrows(ExecutionException.class, task::get);
        assertInstanceOf(InterruptedException.class, failure.getCause());
    }

    @Test
    void aPollerStopsInItsPauseAndLeavesTheFlagSet() throws InterruptedException {
        ScriptedSource source = new ScriptedSource(2, false);
        List<String> answers = new ArrayList<>();
        Outcome outcome = new Outcome();
        Runnable poller = ProperlyHandlingInterruptedException.poller(source, AN_HOUR, answers::add);
        Thread thread = start("poller", () -> outcome.ran(poller));
        awaitPause(thread, source, 3);

        thread.interrupt();
        thread.join(SECONDS.toMillis(5));

        assertFalse(thread.isAlive());
        assertEquals(List.of("answer 1", "answer 2"), answers);
        assertEquals(3, source.attempts.get());
        assertTrue(outcome.interrupted.get(), "the owner of the thread can see why the task ended");
    }

    @Test
    void aPollerStopsEvenWhenItNeverPauses() throws InterruptedException {
        ScriptedSource source = source(0);
        AtomicInteger answers = new AtomicInteger();
        Outcome outcome = new Outcome();
        Runnable poller = ProperlyHandlingInterruptedException.poller(source, AN_HOUR, answer -> answers.incrementAndGet());
        Thread thread = start("poller", () -> outcome.ran(poller));
        Await.until("the poller to get answers", () -> answers.get() > 100);

        thread.interrupt();
        thread.join(SECONDS.toMillis(5));

        assertFalse(thread.isAlive(), "with nothing that waits, only the flag can stop the loop");
        assertTrue(outcome.interrupted.get());
    }

    @Test
    void wrappingAfterSettingTheFlagKeepsTheInterrupt() throws InterruptedException {
        ScriptedSource silent = source(-1);
        Outcome outcome = new Outcome();
        Thread caller = start("caller", () -> outcome.call(
                () -> ProperlyHandlingInterruptedException.fetchEach(List.of(source(0), silent), AN_HOUR)));
        awaitPause(caller, silent, 1);

        caller.interrupt();
        caller.join(SECONDS.toMillis(5));

        assertInstanceOf(IllegalStateException.class, outcome.failure.get());
        assertInstanceOf(InterruptedException.class, outcome.failure.get().getCause());
        assertTrue(outcome.interrupted.get(), "the flag says what the exception was");
    }

    @Test
    void getUninterruptiblyWaitsOnAndSetsTheFlagWhenItReturns() throws InterruptedException {
        CompletableFuture<String> payment = new CompletableFuture<>();
        Outcome outcome = new Outcome();
        Thread caller = start("caller", () -> outcome.call(() -> ProperlyHandlingInterruptedException.getUninterruptibly(payment)));
        Await.until("the caller to wait", () -> caller.getState() == Thread.State.WAITING);

        caller.interrupt();
        caller.join(200);

        assertTrue(caller.isAlive(), "an interrupt does not make it give up the result");
        payment.complete("confirmed");
        caller.join(SECONDS.toMillis(5));
        assertEquals("confirmed", outcome.value.get());
        assertTrue(outcome.interrupted.get(), "the interrupt was put off, not lost");
    }

    @Test
    void getUninterruptiblyLeavesTheFlagAloneWhenNobodyInterrupts() throws ExecutionException {
        assertEquals("confirmed", ProperlyHandlingInterruptedException.getUninterruptibly(
                CompletableFuture.completedFuture("confirmed")));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void getUninterruptiblyPassesOnAFailure() {
        CompletableFuture<String> payment = CompletableFuture.failedFuture(new IOException("declined"));

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> ProperlyHandlingInterruptedException.getUninterruptibly(payment));

        assertEquals("declined", failure.getCause().getMessage());
    }

    @Test
    void theExamplesEnd() throws Exception {
        IgnoringInterruptedException.main(new String[0]);
        PropagatingInterruptedException.main(new String[0]);
        ProperlyHandlingInterruptedException.main(new String[0]);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    /**
     * A source that fails the given number of times and then answers, or never answers if the number is
     * negative.
     */
    private ScriptedSource source(int failures) {
        ScriptedSource source = new ScriptedSource(failures, true);
        sources.add(source);
        return source;
    }

    private Thread start(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        threads.add(thread);
        thread.start();
        return thread;
    }

    private static void awaitPause(Thread thread, ScriptedSource source, int attempts) throws InterruptedException {
        Await.until(thread.getName() + " to pause after attempt " + attempts,
                () -> source.attempts.get() == attempts && thread.getState() == Thread.State.TIMED_WAITING);
    }

    /**
     * Answers after a number of failures, or the other way round: a number of answers and then only
     * failures.
     */
    private static final class ScriptedSource implements Source {
        final AtomicInteger attempts = new AtomicInteger();
        private final int count;
        private final boolean failFirst;
        private final AtomicBoolean answerFromNowOn = new AtomicBoolean();

        ScriptedSource(int count, boolean failFirst) {
            this.count = count;
            this.failFirst = failFirst;
        }

        void answerFromNowOn() {
            answerFromNowOn.set(true);
        }

        @Override
        public String fetch() throws IOException {
            int attempt = attempts.incrementAndGet();
            boolean answers = failFirst ? count >= 0 && attempt > count : attempt <= count;
            if (answers || answerFromNowOn.get()) {
                return "answer " + attempt;
            }
            throw new IOException("no answer to attempt " + attempt);
        }
    }

    /**
     * What a call on another thread came to, and whether that thread's flag was set when it was over.
     */
    private static final class Outcome {
        final AtomicReference<Object> value = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean();

        void returned(Object result) {
            value.set(result);
            interrupted.set(Thread.currentThread().isInterrupted());
        }

        void ran(Runnable task) {
            task.run();
            interrupted.set(Thread.currentThread().isInterrupted());
        }

        void call(Callable<?> call) {
            try {
                value.set(call.call());
            } catch (Exception e) {
                failure.set(e);
            }
            interrupted.set(Thread.currentThread().isInterrupted());
        }
    }
}
