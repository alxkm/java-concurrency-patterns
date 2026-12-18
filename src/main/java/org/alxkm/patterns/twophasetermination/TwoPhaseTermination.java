package org.alxkm.patterns.twophasetermination;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A thread that writes events, and is stopped in two phases.
 * <p>
 * Any thread may {@link #submit} an event. The writer's own thread takes them one at a time, in the order
 * they came, and writes them to a {@link Sink}. Stopping it takes two phases:
 * <ol>
 *   <li><b>The request.</b> {@link #terminate()} refuses new events from then on, wakes the writer if it is
 *   waiting for one, and returns at once.</li>
 *   <li><b>The stop.</b> The writer stops where its work allows: it writes the events it had already
 *   accepted, closes the sink and ends. {@link #awaitTermination} waits for that.</li>
 * </ol>
 * The request is a flag and an interrupt, because each reaches the writer where the other does not:
 * <ul>
 *   <li>The writer reads the flag before it waits for the next event. But a flag cannot wake a thread that is
 *   already waiting. No more events will come, so it waits for ever: see {@link #terminateWithoutInterrupt()}.</li>
 *   <li>An interrupt wakes it from take(). But an interrupt lands wherever the thread happens to be, and in
 *   the middle of a write it can break the write: a {@link java.nio.channels.FileChannel} written to by an
 *   interrupted thread closes itself, see {@link #terminateInterruptingAnywhere()}. So the writer is
 *   interrupted only while it waits for an event, and the rest of the time the flag is enough.</li>
 * </ul>
 * An executor is this pattern. {@link #terminate()} is what shutdown() does: a ThreadPoolExecutor interrupts
 * only the threads that are waiting for a task, and runs the tasks already queued. {@link #terminateNow()}
 * is close to shutdownNow(), which returns the tasks that never started.
 * <p>
 * The writer's thread is not a daemon. Until it is terminated it keeps the JVM running, rather than letting
 * it exit with accepted events unwritten.
 */
public final class TwoPhaseTermination {

    /**
     * Where the events go. Only the writer's thread calls it, so it need not be thread-safe.
     */
    @FunctionalInterface
    public interface Sink extends Closeable {

        /**
         * Writes one event.
         *
         * @param event the event.
         * @throws IOException if it cannot be written. The writer then stops: see
         *                     {@link TwoPhaseTermination#submit}.
         */
        void write(String event) throws IOException;

        /**
         * Called once, by the writer's thread, after its last write. Does nothing unless overridden.
         *
         * @throws IOException if closing fails.
         */
        @Override
        default void close() throws IOException {
            // Nothing to close.
        }
    }

    /**
     * Points where a test can hold a thread. They do nothing otherwise.
     *
     * @param afterTheCheck      in submit, after the flag was read and before the event is queued.
     * @param afterTheTake       in the writer, after take() returned an event and before it says it is no
     *                           longer waiting.
     * @param beforeTheInterrupt in terminate(), when the writer is waiting, before it is interrupted.
     */
    record Hooks(Runnable afterTheCheck, Runnable afterTheTake, Runnable beforeTheInterrupt) {
        static final Hooks NONE = new Hooks(() -> { }, () -> { }, () -> { });
    }

    private final Sink sink;
    private final Hooks hooks;
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private final CountDownLatch terminated = new CountDownLatch(1);
    private final Thread writer;

    /**
     * Guards the flag, the queue's door and {@link #waiting}. Private, so that no other code can hold it.
     */
    private final Object lock = new Object();

    /**
     * Set under the lock. Read under it too, except by the broken submit.
     */
    private volatile boolean terminating;

    /**
     * True while the writer is in take(), or about to be. Only then may it be interrupted.
     */
    private boolean waiting;

    private TwoPhaseTermination(Sink sink, Hooks hooks) {
        this.sink = sink;
        this.hooks = hooks;
        this.writer = new Thread(this::writeUntilTerminated, "event-writer");
        // A new thread is a daemon if the thread that made it is one, so this is said explicitly.
        this.writer.setDaemon(false);
    }

    /**
     * Starts a writer.
     *
     * @param sink where the events go.
     * @return the writer, already running.
     */
    public static TwoPhaseTermination start(Sink sink) {
        return start(sink, Hooks.NONE);
    }

    static TwoPhaseTermination start(Sink sink, Hooks hooks) {
        TwoPhaseTermination started = new TwoPhaseTermination(sink, hooks);
        started.writer.start();
        return started;
    }

    /**
     * Hands an event to the writer.
     *
     * @param event the event.
     * @return {@code true} if the writer will write it, unless {@link #terminateNow()} gives it back first or
     * a write before it fails. {@code false} once termination was asked for or the writer has stopped, and
     * then the event is not written.
     */
    public boolean submit(String event) {
        // The check and the add are one step under the lock, and terminate() sets the flag under the same
        // lock. So an event is either in the queue before the flag is set, where phase two will find it,
        // or refused.
        synchronized (lock) {
            if (terminating) {
                return false;
            }
            hooks.afterTheCheck().run();
            events.add(event);
            return true;
        }
    }

    /**
     * Broken: reads the flag without the lock. If terminate() comes between the check and the add, the
     * writer can finish and end in that gap, and the event is then put into a queue nobody reads. The
     * caller is told it was accepted, and it is never written.
     *
     * @param event the event.
     * @return {@code true} even when the event will never be written.
     */
    public boolean submitCheckingOutsideTheLock(String event) {
        if (terminating) {
            return false;
        }
        hooks.afterTheCheck().run();
        events.add(event);
        return true;
    }

    /**
     * Phase one: from now on events are refused, and the writer, once it has written those it accepted,
     * closes the sink and ends. Returns at once. Calling it again does nothing.
     */
    public void terminate() {
        synchronized (lock) {
            terminating = true;
            // Interrupted under the lock, and only if it is waiting: the writer clears the interrupt under
            // the same lock as soon as take() returns, so the interrupt cannot reach a write.
            if (waiting) {
                hooks.beforeTheInterrupt().run();
                writer.interrupt();
            }
        }
    }

    /**
     * Broken: sets the flag and nothing else. A writer that is waiting for an event never reads it. No event
     * will come to wake it, since they are all refused now, so it waits for ever and the sink is never
     * closed.
     */
    public void terminateWithoutInterrupt() {
        synchronized (lock) {
            terminating = true;
        }
    }

    /**
     * Broken: interrupts the writer wherever it is, as the textbook version of the pattern does. If it is in
     * the middle of a write, the write sees the interrupt. A FileChannel closes itself then, the event is lost,
     * and so is everything still queued behind it.
     */
    public void terminateInterruptingAnywhere() {
        synchronized (lock) {
            terminating = true;
        }
        writer.interrupt();
    }

    /**
     * Stops after the write in progress, if there is one, and gives back the events not yet written. Every
     * accepted event is either written or in the returned list, never both. Unlike shutdownNow() with a
     * running task, it does not interrupt the write in progress, for the reason given in the class comment.
     *
     * @return the events that will not be written, in the order they came.
     */
    public List<String> terminateNow() {
        terminate();
        List<String> notWritten = new ArrayList<>();
        events.drainTo(notWritten);
        return notWritten;
    }

    /**
     * Waits for phase two to end: the writer has written what it was going to and closed the sink.
     *
     * @param timeout how long to wait at most.
     * @param unit    the unit of {@code timeout}.
     * @return {@code true} if the writer has ended, {@code false} if the time ran out first.
     * @throws InterruptedException if the waiting thread is interrupted.
     */
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return terminated.await(timeout, unit);
    }

    Thread thread() {
        return writer;
    }

    /**
     * The writer's thread. If a write or the close fails, it ends with an UncheckedIOException, which goes
     * to the thread's uncaught exception handler, and from then on events are refused.
     */
    private void writeUntilTerminated() {
        try (Sink out = sink) {
            for (String event = nextEvent(); event != null; event = nextEvent()) {
                out.write(event);
            }
            // Phase two. Nothing can be added now, so what is queued is all there will be. terminateNow()
            // may take the rest at the same time; each event goes to one of the two.
            for (String event = events.poll(); event != null; event = events.poll()) {
                out.write(event);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Writing events failed", e);
        } finally {
            synchronized (lock) {
                terminating = true;
            }
            terminated.countDown();
        }
    }

    /**
     * Returns the next event, waiting for one if need be, or {@code null} once termination was asked for.
     */
    private String nextEvent() {
        synchronized (lock) {
            if (terminating) {
                return null;
            }
            waiting = true; // NOPMD UnusedAssignment: terminate() reads it
        }
        try {
            String event = events.take();
            hooks.afterTheTake().run();
            return event;
        } catch (InterruptedException e) {
            // Only terminate() interrupts this thread, and it sets the flag first. The interrupt has done its
            // job, which was to wake the thread, and the flag says the rest.
            return null;
        } finally {
            synchronized (lock) {
                waiting = false;
                // terminate() may have interrupted just after take() returned an event. That interrupt is
                // answered too, since the flag is read before the next wait, and it must not reach the write.
                Thread.interrupted();
            }
        }
    }

    /**
     * Shows both ways to stop on a sink that is slow to write: terminate() writes everything that was
     * accepted, terminateNow() gives back what it did not write.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted while waiting for a writer.
     */
    public static void main(String[] args) throws InterruptedException {
        System.out.println("terminate(): the writer writes what it accepted, then stops");
        TwoPhaseTermination writer = start(new SlowConsole());
        for (int i = 1; i <= 4; i++) {
            writer.submit("event " + i);
        }
        writer.terminate();
        System.out.println("  accepted after terminate(): " + writer.submit("late event"));
        writer.awaitTermination(10, TimeUnit.SECONDS);

        System.out.println("terminateNow(): the writer finishes the event in hand and gives back the rest");
        writer = start(new SlowConsole());
        for (int i = 1; i <= 4; i++) {
            writer.submit("event " + i);
        }
        System.out.println("  given back: " + writer.terminateNow());
        writer.awaitTermination(10, TimeUnit.SECONDS);
    }

    /**
     * Prints each event after a short pause, so that some are still queued when the writer is told to stop.
     */
    private static final class SlowConsole implements Sink {

        @Override
        public void write(String event) throws IOException {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException stopped = new InterruptedIOException("interrupted while writing " + event);
                stopped.initCause(e);
                throw stopped;
            }
            System.out.println("  written: " + event);
        }

        @Override
        public void close() {
            System.out.println("  sink closed");
        }
    }
}
