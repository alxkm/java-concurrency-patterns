package org.alxkm.antipatterns.ignoringinterruptedexception;

import org.alxkm.antipatterns.ignoringinterruptedexception.PropagatingInterruptedException.Source;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Three ways to lose an interrupt, all in code that pauses between attempts to ask a source.
 * <p>
 * An interrupt is a request to stop. It is a flag on the thread, and a call that waits, such as sleep(),
 * answers it by throwing InterruptedException. Throwing clears the flag, so from then on the exception is
 * all that is left of the request. Code that catches it and does not pass it on has thrown the request
 * away:
 * <ul>
 *   <li>{@link #fetchWithRetry} catches it and carries on. The interrupt cuts one pause short, the source
 *   is asked again, and the caller gets an answer with the flag clear, as though nobody had asked it to
 *   stop. With a source that does not answer it goes on for ever, and an executor's shutdownNow() cannot
 *   end it.</li>
 *   <li>{@link #fetchWithRetryRestoringTheFlag} sets the flag again, which is right, and then goes round
 *   the loop, which is not. Every later sleep() sees the flag and throws at once, so the pauses are gone:
 *   the thread asks a failing source again and again, as fast as it can, and does not return to a caller
 *   that would look at the flag.</li>
 *   <li>{@link #fetchEachWrappingWithoutTheFlag} turns it into an unchecked exception, as code in a lambda
 *   has to, without setting the flag again. The caller gets an exception that looks like any other
 *   failure. A loop that goes on after failures for as long as the thread is not interrupted, as most
 *   pollers do, goes on.</li>
 * </ul>
 * The fixes are in {@link PropagatingInterruptedException} and {@link ProperlyHandlingInterruptedException}.
 */
public final class IgnoringInterruptedException {

    private IgnoringInterruptedException() {
    }

    /**
     * Broken: asks the source until it answers, and an interrupt during a pause only ends that pause.
     *
     * @param source the source.
     * @param pause  how long to wait before asking again.
     * @return the first answer, whether or not the thread was interrupted on the way.
     */
    public static String fetchWithRetry(Source source, Duration pause) {
        while (true) {
            try {
                return source.fetch();
            } catch (IOException noAnswer) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    // Nothing interrupts this thread.
                }
            }
        }
    }

    /**
     * Broken: sets the flag again after an interrupt, and then asks again. From the interrupt on there is no
     * pause between attempts.
     *
     * @param source the source.
     * @param pause  how long it was meant to wait before asking again.
     * @return the first answer, with the flag set if the thread was interrupted on the way.
     */
    public static String fetchWithRetryRestoringTheFlag(Source source, Duration pause) {
        while (true) {
            try {
                return source.fetch();
            } catch (IOException noAnswer) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Broken: asks each source in turn, in a stream. The lambda cannot throw InterruptedException, so it
     * wraps it, and the flag is lost on the way.
     *
     * @param sources the sources.
     * @param pause   how long to wait before asking a source again.
     * @return the answers, in the order of the sources.
     * @throws IllegalStateException if interrupted, with the InterruptedException as its cause and the flag
     *                               clear.
     */
    public static List<String> fetchEachWrappingWithoutTheFlag(List<Source> sources, Duration pause) {
        return sources.stream()
                .map(source -> {
                    try {
                        return PropagatingInterruptedException.fetchWithRetry(source, pause);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException("interrupted while fetching", e);
                    }
                })
                .toList();
    }

    /**
     * Interrupts each of the three while it pauses for an hour, and shows what is left of the interrupt.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted while waiting for the threads.
     */
    public static void main(String[] args) throws InterruptedException {
        Duration anHour = Duration.ofHours(1);

        AtomicInteger asked = new AtomicInteger();
        Source answersTheSecondTime = () -> {
            if (asked.incrementAndGet() < 2) {
                throw new IOException("no answer");
            }
            return "answer";
        };
        AtomicReference<String> outcome = new AtomicReference<>();
        Thread caller = new Thread(() -> outcome.set(fetchWithRetry(answersTheSecondTime, anHour)
                + ", interrupted: " + Thread.currentThread().isInterrupted()));
        interruptInItsPause(caller);
        System.out.println("swallowed: " + outcome.get() + ", after " + asked.get() + " attempts");

        AtomicInteger hammered = new AtomicInteger();
        Source answersAfterTenThousand = () -> {
            if (hammered.incrementAndGet() < 10_000) {
                throw new IOException("no answer");
            }
            return "answer";
        };
        long start = System.nanoTime();
        caller = new Thread(() -> fetchWithRetryRestoringTheFlag(answersAfterTenThousand, anHour));
        interruptInItsPause(caller);
        System.out.println("flag restored, loop kept: " + hammered.get() + " attempts in "
                + (System.nanoTime() - start) / 1_000_000 + " ms, with a pause of an hour between them");

        Source answers = () -> "answer";
        Source silent = () -> {
            throw new IOException("no answer");
        };
        caller = new Thread(() -> {
            try {
                fetchEachWrappingWithoutTheFlag(List.of(answers, silent), anHour);
            } catch (IllegalStateException e) {
                outcome.set(e.getMessage() + ", interrupted: " + Thread.currentThread().isInterrupted());
            }
        });
        interruptInItsPause(caller);
        System.out.println("wrapped: " + outcome.get());
    }

    private static void interruptInItsPause(Thread caller) throws InterruptedException {
        caller.start();
        while (caller.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        caller.interrupt();
        caller.join();
    }
}
