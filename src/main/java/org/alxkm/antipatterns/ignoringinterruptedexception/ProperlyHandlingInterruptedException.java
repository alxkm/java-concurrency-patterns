package org.alxkm.antipatterns.ignoringinterruptedexception;

import org.alxkm.antipatterns.ignoringinterruptedexception.PropagatingInterruptedException.Source;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * What to do with InterruptedException where it cannot be passed on: in run(), in a lambda, and in a wait
 * that must not be given up.
 * <p>
 * Whatever the code does, the request to stop must not be lost. Either it stops and sets the flag again,
 * so that the code above can see why, or it carries on for a while and sets the flag again before it
 * returns.
 * <ul>
 *   <li>{@link #poller} is a task that asks a source over and over. Its run() cannot declare the
 *   exception, so the task lets it out of everything it calls and catches it once, at the top, where all
 *   that is left to do is stop. It sets the flag again for whoever owns the thread, an executor for
 *   example. It also looks at the flag before each attempt: an interrupt throws only in a call that
 *   waits, and a source that always answers at once never makes it wait.</li>
 *   <li>{@link #fetchEach} asks sources in a stream, and a lambda cannot throw the exception either. It
 *   wraps it in an unchecked one, but sets the flag first. The caller gets an exception, and the flag
 *   says what it was.</li>
 *   <li>{@link #getUninterruptibly} waits for a result that must not be abandoned, such as the outcome of a
 *   payment already sent. It goes on waiting when interrupted, but remembers, and sets the flag again
 *   before it returns. Putting a request off is allowed. Losing it is not.</li>
 * </ul>
 */
public final class ProperlyHandlingInterruptedException {

    private ProperlyHandlingInterruptedException() {
    }

    /**
     * A task that asks the source until it is interrupted, and hands every answer on.
     *
     * @param source  the source.
     * @param pause   how long to wait before asking again after a failure.
     * @param answers where the answers go.
     * @return the task. It ends with the thread's flag set.
     */
    public static Runnable poller(Source source, Duration pause, Consumer<String> answers) {
        return () -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    answers.accept(PropagatingInterruptedException.fetchWithRetry(source, pause));
                }
            } catch (InterruptedException e) {
                // The top of the task: there is no caller to pass it to, and stopping is what was asked.
                Thread.currentThread().interrupt();
            }
        };
    }

    /**
     * Asks each source in turn, in a stream.
     *
     * @param sources the sources.
     * @param pause   how long to wait before asking a source again.
     * @return the answers, in the order of the sources.
     * @throws IllegalStateException if interrupted, with the InterruptedException as its cause and the flag
     *                               set.
     */
    public static List<String> fetchEach(List<Source> sources, Duration pause) {
        return sources.stream()
                .map(source -> {
                    try {
                        return PropagatingInterruptedException.fetchWithRetry(source, pause);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted while fetching", e);
                    }
                })
                .toList();
    }

    /**
     * Waits for the result however often the thread is interrupted, and sets the flag again before
     * returning if it was.
     *
     * @param future the result to wait for.
     * @param <T>    its type.
     * @return the result.
     * @throws ExecutionException if the work that produces it failed.
     */
    public static <T> T getUninterruptibly(Future<T> future) throws ExecutionException {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Stops a poller in its pause, and waits for a result on a thread that has been interrupted.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted while waiting for the poller.
     * @throws ExecutionException   never: the result is not a failure.
     */
    public static void main(String[] args) throws InterruptedException, ExecutionException {
        AtomicInteger asked = new AtomicInteger();
        Source answersThreeTimes = () -> {
            if (asked.incrementAndGet() > 3) {
                throw new IOException("no answer");
            }
            return "answer " + asked.get();
        };
        Thread poller = new Thread(poller(answersThreeTimes, Duration.ofHours(1),
                answer -> System.out.println("poller got " + answer)));
        poller.start();
        while (poller.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        poller.interrupt();
        poller.join();
        System.out.println("poller stopped in its pause after " + asked.get() + " attempts");

        CompletableFuture<String> payment = CompletableFuture.supplyAsync(() -> "payment confirmed",
                CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS));
        Thread.currentThread().interrupt();
        String outcome = getUninterruptibly(payment);
        System.out.println(outcome + ", and the interrupt is still there: " + Thread.interrupted());
    }
}
