package org.alxkm.patterns.twophasetermination;

import org.alxkm.patterns.twophasetermination.TwoPhaseTermination.Hooks;
import org.alxkm.patterns.twophasetermination.TwoPhaseTermination.Sink;
import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a writer promises about the events it accepted, and what each half of the request to stop is for.
 * <p>
 * The tests hold threads at chosen points with gates, in the sink or in the hooks, and do what they need
 * while a thread is held. Only the two races at the end depend on timing, and they check a property that
 * holds whatever the timing was.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TwoPhaseTerminationTest {

    private static final Runnable NOTHING = () -> { };

    @TempDir
    Path dir;

    private final List<TwoPhaseTermination> writers = new ArrayList<>();
    private final List<Gate> gates = new CopyOnWriteArrayList<>();
    private final List<Throwable> reported = new CopyOnWriteArrayList<>();

    @AfterEach
    void endEveryWriter() throws InterruptedException {
        gates.forEach(Gate::open);
        for (TwoPhaseTermination writer : writers) {
            writer.terminateNow();
            writer.thread().join(SECONDS.toMillis(5));
            assertFalse(writer.thread().isAlive(), "a writer outlived its test");
        }
    }

    @Test
    void writesEveryEventInTheOrderItCame() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink);
        List<String> events = List.of("a", "b", "c", "d", "e");
        for (String event : events) {
            assertTrue(writer.submit(event));
        }

        writer.terminate();

        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(events, sink.written);
        assertEquals(1, sink.closed.get());
    }

    @Test
    void terminateReturnsAtOnceAndTheWriterStillWritesWhatItAccepted() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        Gate inFirstWrite = sink.holdBefore("first");
        TwoPhaseTermination writer = start(sink);
        writer.submit("first");
        inFirstWrite.awaitReached();
        writer.submit("second");
        writer.submit("third");

        // Returns while a write is held: asking to stop does not wait for the stop.
        writer.terminate();

        assertFalse(writer.submit("late"), "after terminate() events are refused");
        assertFalse(writer.awaitTermination(0, SECONDS));
        inFirstWrite.open();
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first", "second", "third"), sink.written);
        assertEquals(1, sink.closed.get());
    }

    @Test
    void terminateWakesAWriterThatIsWaitingForEvents() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink);
        writer.submit("only");
        Await.until("the writer to wait for the next event",
                () -> sink.written.size() == 1 && writer.thread().getState() == Thread.State.WAITING);

        writer.terminate();

        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("only"), sink.written);
        assertEquals(1, sink.closed.get());
    }

    @Test
    void aFlagAloneLeavesAWaitingWriterWaitingForEver() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink);
        awaitWaiting(writer);

        writer.terminateWithoutInterrupt();

        assertFalse(writer.submit("event"), "the flag refuses events, so none can come to wake the writer");
        assertFalse(writer.awaitTermination(300, MILLISECONDS));
        assertEquals(Thread.State.WAITING, writer.thread().getState());
        assertEquals(0, sink.closed.get(), "the sink is still open");

        // The interrupt is what was missing.
        writer.terminate();
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(1, sink.closed.get());
    }

    @Test
    void terminateDoesNotInterruptAWriteInProgress() throws Exception {
        Path file = dir.resolve("events.log");
        RecordingSink sink = new RecordingSink(fileChannelSink(file));
        Gate inFirstWrite = sink.holdBefore("first");
        TwoPhaseTermination writer = start(sink);
        writer.submit("first");
        inFirstWrite.awaitReached();
        writer.submit("second");

        writer.terminate();
        inFirstWrite.open();

        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first", "second"), Files.readAllLines(file));
    }

    @Test
    void anInterruptInTheMiddleOfAWriteClosesTheFileAndLosesWhatIsQueued() throws Exception {
        Path file = dir.resolve("events.log");
        RecordingSink sink = new RecordingSink(fileChannelSink(file));
        Gate inFirstWrite = sink.holdBefore("first");
        TwoPhaseTermination writer = start(sink);
        writer.thread().setUncaughtExceptionHandler((thread, e) -> reported.add(e));
        writer.submit("first");
        inFirstWrite.awaitReached();
        writer.submit("second");

        writer.terminateInterruptingAnywhere();
        inFirstWrite.open();

        assertTrue(writer.awaitTermination(5, SECONDS));
        Await.until("the writer's failure to be reported", () -> !reported.isEmpty());
        Throwable failure = reported.get(0);
        assertInstanceOf(UncheckedIOException.class, failure);
        assertInstanceOf(ClosedByInterruptException.class, failure.getCause(),
                "the FileChannel closed itself when its thread was interrupted");
        assertEquals(List.of(), Files.readAllLines(file), "neither the event in hand nor the one behind it");
        assertFalse(writer.submit("third"));
    }

    @Test
    void anInterruptThatComesJustAsAnEventIsTakenDoesNotReachItsWrite() throws Exception {
        Path file = dir.resolve("events.log");
        Gate taken = gate();
        TwoPhaseTermination writer = start(new RecordingSink(fileChannelSink(file)), new Hooks(NOTHING, taken::pass, NOTHING));
        awaitWaiting(writer);
        writer.submit("first");
        // take() has returned the event, and the writer has not yet said that it stopped waiting.
        taken.awaitReached();

        writer.terminate();
        taken.open();

        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first"), Files.readAllLines(file));
    }

    @Test
    void theWriterCannotGetPastTheLockBeforeTheInterruptHasArrived() throws Exception {
        Path file = dir.resolve("events.log");
        RecordingSink sink = new RecordingSink(fileChannelSink(file));
        Gate inFirstWrite = sink.holdBefore("first");
        Gate taken = gate();
        Gate interrupting = gate();
        TwoPhaseTermination writer = start(sink, new Hooks(NOTHING, taken::pass, interrupting::pass));
        awaitWaiting(writer);
        writer.submit("first");
        taken.awaitReached();
        // terminate() has seen that the writer is waiting, and is about to interrupt it.
        Thread terminator = run("terminator", writer::terminate);
        interrupting.awaitReached();

        taken.open();

        // The writer needs the lock to say it stopped waiting, and terminate() holds it until the interrupt
        // is sent. If it held it no longer, the writer would be in its write by now, and the interrupt
        // would land there.
        Await.until("the writer to wait for the lock, or to reach its write",
                () -> writer.thread().getState() == Thread.State.BLOCKED || inFirstWrite.isReached());
        interrupting.open();
        terminator.join(SECONDS.toMillis(5));
        inFirstWrite.open();
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first"), Files.readAllLines(file));
    }

    @Test
    void anEventIsEitherQueuedBeforeTerminateOrRefused() throws InterruptedException {
        Gate checked = gate();
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink, new Hooks(checked::pass, NOTHING, NOTHING));
        AtomicBoolean accepted = new AtomicBoolean();
        Thread submitter = run("submitter", () -> accepted.set(writer.submit("late")));
        checked.awaitReached();

        Thread terminator = run("terminator", writer::terminate);

        Await.until("terminate() to wait for the submit in progress",
                () -> terminator.getState() == Thread.State.BLOCKED);
        checked.open();
        submitter.join(SECONDS.toMillis(5));
        terminator.join(SECONDS.toMillis(5));
        assertTrue(accepted.get());
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("late"), sink.written);
    }

    @Test
    void aCheckOutsideTheLockAcceptsAnEventThatIsNeverWritten() throws InterruptedException {
        Gate checked = gate();
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink, new Hooks(checked::pass, NOTHING, NOTHING));
        AtomicBoolean accepted = new AtomicBoolean();
        Thread submitter = run("submitter", () -> accepted.set(writer.submitCheckingOutsideTheLock("late")));
        checked.awaitReached();

        writer.terminate();

        assertTrue(writer.awaitTermination(5, SECONDS), "the writer finished without waiting for the submit");
        checked.open();
        submitter.join(SECONDS.toMillis(5));
        assertTrue(accepted.get(), "the caller was told the event was accepted");
        assertEquals(List.of(), sink.written);
    }

    @Test
    void terminateNowGivesBackWhatItDidNotWrite() throws Exception {
        Path file = dir.resolve("events.log");
        RecordingSink sink = new RecordingSink(fileChannelSink(file));
        Gate inFirstWrite = sink.holdBefore("first");
        TwoPhaseTermination writer = start(sink);
        writer.submit("first");
        inFirstWrite.awaitReached();
        writer.submit("second");
        writer.submit("third");

        assertEquals(List.of("second", "third"), writer.terminateNow());

        assertFalse(writer.submit("late"));
        inFirstWrite.open();
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first"), Files.readAllLines(file), "the write in hand was finished, not interrupted");
        assertEquals(1, sink.closed.get());
    }

    @Test
    void terminateNowCutsPhaseTwoShort() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        Gate inFirstWrite = sink.holdBefore("first");
        Gate inSecondWrite = sink.holdBefore("second");
        TwoPhaseTermination writer = start(sink);
        writer.submit("first");
        inFirstWrite.awaitReached();
        writer.submit("second");
        writer.submit("third");
        writer.submit("fourth");
        writer.terminate();
        inFirstWrite.open();
        // Phase two: the writer is writing what it had accepted.
        inSecondWrite.awaitReached();

        assertEquals(List.of("third", "fourth"), writer.terminateNow());

        inSecondWrite.open();
        assertTrue(writer.awaitTermination(5, SECONDS));
        assertEquals(List.of("first", "second"), sink.written);
    }

    @Test
    void aWriteThatFailsEndsTheWriterAndClosesTheSink() throws InterruptedException {
        IOException diskFull = new IOException("disk full");
        RecordingSink sink = new RecordingSink(event -> {
            if ("bad".equals(event)) {
                throw diskFull;
            }
        });
        Gate beforeBad = sink.holdBefore("bad");
        TwoPhaseTermination writer = start(sink);
        writer.thread().setUncaughtExceptionHandler((thread, e) -> reported.add(e));
        writer.submit("good");
        writer.submit("bad");
        beforeBad.awaitReached();
        writer.submit("queued");

        beforeBad.open();

        assertTrue(writer.awaitTermination(5, SECONDS));
        Await.until("the writer's failure to be reported", () -> !reported.isEmpty());
        assertSame(diskFull, reported.get(0).getCause());
        assertEquals(List.of("good"), sink.written);
        assertEquals(1, sink.closed.get());
        assertFalse(writer.submit("after"), "a writer that has stopped refuses events");
        assertEquals(List.of("queued"), writer.terminateNow(), "what was queued can still be had");
    }

    @Test
    void awaitTerminationReturnsOnlyOnceTheSinkIsClosed() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        Gate closing = sink.holdClose();
        TwoPhaseTermination writer = start(sink);

        writer.terminate();

        closing.awaitReached();
        assertFalse(writer.awaitTermination(0, SECONDS));
        closing.open();
        assertTrue(writer.awaitTermination(5, SECONDS));
    }

    @Test
    void terminatingAgainChangesNothing() throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink);
        writer.submit("only");
        writer.terminate();
        writer.terminate();
        assertTrue(writer.awaitTermination(5, SECONDS));

        writer.terminate();
        assertEquals(List.of(), writer.terminateNow());

        assertTrue(writer.awaitTermination(0, SECONDS));
        assertEquals(List.of("only"), sink.written);
        assertEquals(1, sink.closed.get());
    }

    @Test
    void theWriterIsNotADaemonEvenWhenStartedFromOne() throws InterruptedException {
        AtomicReference<TwoPhaseTermination> started = new AtomicReference<>();
        Thread daemon = new Thread(() -> started.set(TwoPhaseTermination.start(new RecordingSink())));
        daemon.setDaemon(true);
        daemon.start();
        daemon.join(SECONDS.toMillis(5));
        writers.add(started.get());

        assertFalse(started.get().thread().isDaemon(),
                "a daemon writer would let the JVM exit with accepted events unwritten");
    }

    @Test
    void everyAcceptedEventIsWrittenWhenTerminateRacesTheSubmitters() throws InterruptedException {
        for (int round = 0; round < 20; round++) {
            Race race = race(false);

            assertEquals(race.accepted.size(), race.written.size(), "round " + round);
            assertEquals(new HashSet<>(race.accepted), new HashSet<>(race.written), "round " + round);
            assertInQueueOrder(race.written);
        }
    }

    @Test
    void everyAcceptedEventIsWrittenOrGivenBackExactlyOnce() throws InterruptedException {
        for (int round = 0; round < 20; round++) {
            Race race = race(true);

            List<String> both = new ArrayList<>(race.written);
            both.addAll(race.givenBack);
            assertEquals(race.accepted.size(), both.size(), "round " + round);
            assertEquals(new HashSet<>(race.accepted), new HashSet<>(both), "round " + round);
            assertInQueueOrder(both);
        }
    }

    @Test
    void mainEnds() throws InterruptedException {
        TwoPhaseTermination.main(new String[0]);
    }

    /**
     * Four threads submit until they are refused, and the writer is told to stop once it has written a
     * hundred events: with terminateNow() if {@code now}, else with terminate().
     */
    private Race race(boolean now) throws InterruptedException {
        RecordingSink sink = new RecordingSink();
        TwoPhaseTermination writer = start(sink);
        Queue<String> accepted = new ConcurrentLinkedQueue<>();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> submitters = new ArrayList<>();
        for (int id = 0; id < 4; id++) {
            String prefix = id + "-";
            submitters.add(run("submitter-" + id, () -> {
                awaitQuietly(go);
                for (int i = 0; i < 1_000_000; i++) {
                    String event = prefix + i;
                    if (!writer.submit(event)) {
                        return;
                    }
                    accepted.add(event);
                }
            }));
        }
        go.countDown();
        Await.until("the writer to write a hundred events", () -> sink.written.size() >= 100);
        List<String> givenBack = List.of();
        if (now) {
            givenBack = writer.terminateNow();
        } else {
            writer.terminate();
        }
        for (Thread submitter : submitters) {
            submitter.join(SECONDS.toMillis(10));
        }
        assertTrue(writer.awaitTermination(10, SECONDS));
        return new Race(List.copyOf(accepted), List.copyOf(sink.written), givenBack);
    }

    private record Race(List<String> accepted, List<String> written, List<String> givenBack) {
    }

    /**
     * Each submitter's events must come out in the order it submitted them.
     */
    private static void assertInQueueOrder(List<String> events) {
        Map<String, Integer> last = new HashMap<>();
        for (String event : events) {
            String submitter = event.substring(0, event.indexOf('-'));
            int number = Integer.parseInt(event.substring(event.indexOf('-') + 1));
            Integer before = last.put(submitter, number);
            assertTrue(before == null || before < number, event + " came after " + submitter + "-" + before);
        }
    }

    private TwoPhaseTermination start(Sink sink) {
        return start(sink, Hooks.NONE);
    }

    private TwoPhaseTermination start(Sink sink, Hooks hooks) {
        TwoPhaseTermination writer = TwoPhaseTermination.start(sink, hooks);
        writers.add(writer);
        return writer;
    }

    private static void awaitWaiting(TwoPhaseTermination writer) throws InterruptedException {
        Await.until("the writer to wait for an event", () -> writer.thread().getState() == Thread.State.WAITING);
    }

    private static Thread run(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.start();
        return thread;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Gate gate() {
        Gate gate = new Gate();
        gates.add(gate);
        return gate;
    }

    /**
     * Writes each event as a line through a FileChannel, which closes itself if its thread is interrupted.
     */
    private static Sink fileChannelSink(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
        return new Sink() {
            @Override
            public void write(String event) throws IOException {
                channel.write(ByteBuffer.wrap((event + "\n").getBytes(StandardCharsets.UTF_8)));
            }

            @Override
            public void close() throws IOException {
                channel.close();
            }
        };
    }

    /**
     * Holds every thread that reaches it until it is opened. An interrupt does not let a thread through,
     * and it is still set when the thread goes on, as it would be after any call that ignores it.
     */
    private static final class Gate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch opened = new CountDownLatch(1);

        void pass() {
            reached.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    opened.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        void awaitReached() throws InterruptedException {
            assertTrue(reached.await(10, SECONDS), "no thread reached the gate");
        }

        boolean isReached() {
            return reached.getCount() == 0;
        }

        void open() {
            opened.countDown();
        }
    }

    /**
     * Records what it writes and passes it on, and can hold the writer before a given event or before it
     * closes.
     */
    private final class RecordingSink implements Sink {
        final List<String> written = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger closed = new AtomicInteger();
        private final Map<String, Gate> before = new ConcurrentHashMap<>();
        private final Sink next;
        private volatile Gate onClose;

        RecordingSink() {
            this(event -> { });
        }

        RecordingSink(Sink next) {
            this.next = next;
        }

        Gate holdBefore(String event) {
            Gate gate = gate();
            before.put(event, gate);
            return gate;
        }

        Gate holdClose() {
            onClose = gate();
            return onClose;
        }

        @Override
        public void write(String event) throws IOException {
            Gate gate = before.get(event);
            if (gate != null) {
                gate.pass();
            }
            next.write(event);
            written.add(event);
        }

        @Override
        public void close() throws IOException {
            closed.incrementAndGet();
            if (onClose != null) {
                onClose.pass();
            }
            next.close();
        }
    }
}
