package org.alxkm.antipatterns.ignoringinterruptedexception;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The fix wherever the method may declare it: let InterruptedException out.
 * <p>
 * {@link #fetchWithRetry} asks a source until it answers, and pauses after each failure. The pause is
 * where an interrupt finds the thread, and the exception it throws goes straight out to the caller. The
 * source is not asked again, and the caller keeps both facts: that there is no answer, and that the
 * thread was asked to stop. What stopping means is the caller's business, so the caller decides.
 * <p>
 * A Callable can let the exception out too, since call() may throw it, and an executor's shutdownNow() or
 * a Future's cancel(true) then ends the task in the middle of a pause. A Runnable cannot throw it, and
 * neither can a lambda passed to a stream: {@link ProperlyHandlingInterruptedException} shows what to do
 * there.
 */
public final class PropagatingInterruptedException {

    /**
     * Something that can fail and be asked again, such as another service.
     */
    @FunctionalInterface
    public interface Source {

        /**
         * Asks once.
         *
         * @return the answer.
         * @throws IOException if there is no answer this time.
         */
        String fetch() throws IOException;
    }

    private PropagatingInterruptedException() {
    }

    /**
     * Asks the source until it answers, with a pause after each failure.
     *
     * @param source the source.
     * @param pause  how long to wait before asking again.
     * @return the first answer.
     * @throws InterruptedException if the thread is interrupted during a pause, or already was when a pause
     *                              began. The source is not asked again.
     */
    public static String fetchWithRetry(Source source, Duration pause) throws InterruptedException {
        while (true) {
            try {
                return source.fetch();
            } catch (IOException noAnswer) {
                Thread.sleep(pause);
            }
        }
    }

    /**
     * Runs a task that asks a source with no answer and pauses for an hour, and shuts its pool down.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted while waiting for the pool.
     */
    public static void main(String[] args) throws InterruptedException {
        AtomicInteger attempts = new AtomicInteger();
        Source silent = () -> {
            attempts.incrementAndGet();
            throw new IOException("no answer");
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        pool.submit(() -> fetchWithRetry(silent, Duration.ofHours(1)));
        while (attempts.get() == 0) {
            Thread.onSpinWait();
        }

        pool.shutdownNow();

        boolean ended = pool.awaitTermination(10, TimeUnit.SECONDS);
        System.out.println("shutdownNow() ended the task in its pause: " + ended
                + ", after " + attempts.get() + " attempt");
    }
}
