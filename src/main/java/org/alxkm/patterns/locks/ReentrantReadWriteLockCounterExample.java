package org.alxkm.patterns.locks;

import org.alxkm.patterns.locks.ReentrantReadWriteLockCounter.Totals;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Runs {@link ReentrantReadWriteLockCounter} through the cases its javadoc describes, and puts next to it
 * a counter that keeps the same two numbers with no lock at all.
 */
public final class ReentrantReadWriteLockCounterExample {

    private static final long AMOUNT = 3;

    private ReentrantReadWriteLockCounterExample() {
    }

    /**
     * The same count and sum with no lock: an immutable {@link Totals} in an AtomicReference. add() builds
     * the next Totals and swaps it in with compareAndSet, and tries again if another add got there first.
     * A reader gets the whole pair in one volatile read, so it never sees half an add and never waits for
     * a writer. The price is the retries: when many threads add at once, many of them build a Totals that
     * is thrown away and build it again.
     */
    public static final class AtomicTotalsCounter {
        private final AtomicReference<Totals> totals = new AtomicReference<>(Totals.ZERO);

        /**
         * @param amount the size of one more event.
         */
        public void add(long amount) {
            totals.updateAndGet(current -> current.plus(amount));
        }

        /**
         * @return the count and the sum from the same moment.
         */
        public Totals totals() {
            return totals.get();
        }
    }

    /**
     * Stops the next add() halfway, between the sum and the count, until released. Give it to the
     * counter's constructor and call {@link #arm()} just before the add to stop. Works once.
     */
    static final class Pause implements Runnable {
        private final AtomicBoolean armed = new AtomicBoolean();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void arm() {
            armed.set(true);
        }

        @Override
        public void run() {
            if (armed.getAndSet(false)) {
                reached.countDown();
                await(released, "the paused add to be released");
            }
        }

        void awaitReached() {
            await(reached, "an add to reach the pause");
        }

        void release() {
            released.countDown();
        }
    }

    /**
     * How many reads saw a sum that is not {@code AMOUNT} times their count.
     *
     * @param torn  reads that saw half an add.
     * @param reads all reads.
     */
    record TornReads(long torn, long reads) {
    }

    /**
     * Two threads add {@code AMOUNT}, 50,000 times each, while this thread keeps reading.
     *
     * @param add  adds one event.
     * @param read reads the totals.
     * @return how many of the reads were torn.
     * @throws InterruptedException if interrupted while waiting for the adding threads.
     */
    static TornReads tornReads(LongConsumer add, Supplier<Totals> read) throws InterruptedException {
        Thread[] adders = new Thread[2];
        for (int i = 0; i < adders.length; i++) {
            adders[i] = Thread.ofPlatform().name("adder-" + i).daemon().start(() -> {
                for (int j = 0; j < 50_000; j++) {
                    add.accept(AMOUNT);
                }
            });
        }
        long torn = 0;
        long reads = 0;
        do {
            Totals totals = read.get();
            reads++;
            if (totals.sum() != AMOUNT * totals.count()) {
                torn++;
            }
        } while (adders[0].isAlive() || adders[1].isAlive());
        for (Thread adder : adders) {
            adder.join();
        }
        return new TornReads(torn, reads);
    }

    /**
     * Starts a thread that adds the amount, and returns once that thread waits for the lock.
     *
     * @param counter the counter whose lock is held by the caller or another thread.
     * @param amount  what the writer adds once it gets in.
     * @return the writer thread.
     */
    static Thread queueAWriter(ReentrantReadWriteLockCounter counter, long amount) {
        Thread writer = Thread.ofPlatform().name("writer").daemon().start(() -> counter.add(amount));
        waitUntil("the writer to queue for the lock", () -> counter.lock().hasQueuedThread(writer));
        return writer;
    }

    static void waitUntil(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("gave up waiting for " + what);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static void await(CountDownLatch latch, String what) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("gave up waiting for " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for " + what, e);
        }
    }

    public static void main(String[] args) throws InterruptedException {
        readInTheMiddleOfAnAdd();
        readWhileOthersAdd();
        readAgainWhileAWriterWaits();
    }

    private static void readInTheMiddleOfAnAdd() throws InterruptedException {
        Pause pause = new Pause();
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter(pause);
        counter.add(3);
        pause.arm();
        Thread writer = Thread.ofPlatform().name("writer").daemon().start(() -> counter.add(5));
        pause.awaitReached();

        Totals unlocked = counter.totalsWithoutTheLock();
        AtomicReference<Totals> locked = new AtomicReference<>();
        Thread reader = Thread.ofPlatform().name("reader").daemon().start(() -> locked.set(counter.totals()));
        waitUntil("the reader to queue for the lock", () -> counter.lock().hasQueuedThread(reader));
        Thread.State readerWhileAdding = reader.getState();
        pause.release();
        writer.join();
        reader.join();

        System.out.println("add(3), then add(5) stopped between the sum and the count:");
        System.out.println("  without the lock: " + unlocked + ", average " + unlocked.average()
                + "  <- the new sum with the old count");
        System.out.println("  with the read lock: " + readerWhileAdding + " until add(5) finished, then "
                + locked.get() + ", average " + locked.get().average());
    }

    private static void readWhileOthersAdd() throws InterruptedException {
        ReentrantReadWriteLockCounter unlocked = new ReentrantReadWriteLockCounter();
        ReentrantReadWriteLockCounter locked = new ReentrantReadWriteLockCounter();
        AtomicTotalsCounter atomic = new AtomicTotalsCounter();
        System.out.println("Two threads add " + AMOUNT + ", 50000 times each, while this thread reads:");
        print("without the lock", tornReads(unlocked::add, unlocked::totalsWithoutTheLock),
                "  (varies from run to run)");
        print("with the read lock", tornReads(locked::add, locked::totals),
                "  (far fewer reads: each waits for the adds queued before it)");
        print("AtomicReference, no lock", tornReads(atomic::add, atomic::totals), "  (no read waits)");
    }

    private static void print(String how, TornReads result, String note) {
        System.out.println("  " + how + ": " + result.torn() + " of " + result.reads() + " reads torn" + note);
    }

    private static void readAgainWhileAWriterWaits() throws InterruptedException {
        ReentrantReadWriteLockCounter counter = new ReentrantReadWriteLockCounter();
        counter.add(3);
        System.out.println("Holding the read lock, with a writer of 4 queued behind it:");

        AtomicReference<Thread> firstWriter = new AtomicReference<>();
        Totals again = counter.totalsReadAgainInThisThread(() -> firstWriter.set(queueAWriter(counter, 4)));
        firstWriter.get().join();
        System.out.println("  read again in this thread: " + again
                + "  <- a thread that reads may read again; the writer went after, " + counter.totals());

        AtomicReference<Thread> otherThread = new AtomicReference<>();
        ExecutorService other = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "other reader");
            thread.setDaemon(true);
            otherThread.set(thread);
            return thread;
        });
        AtomicReference<Thread> secondWriter = new AtomicReference<>();
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread reader = Thread.ofPlatform().name("reader").daemon().start(() -> {
            try {
                outcome.set(counter.totalsReadByAnotherThread(other,
                        () -> secondWriter.set(queueAWriter(counter, 4))));
            } catch (InterruptedException e) {
                outcome.set(e);
                Thread.currentThread().interrupt();
            }
        });
        waitUntil("the other reader to queue behind the writer", () -> otherThread.get() != null
                && counter.lock().hasQueuedThread(otherThread.get())
                && reader.getState() == Thread.State.WAITING);
        System.out.println("  read by another thread: this thread is " + reader.getState()
                + " for the answer, the writer " + secondWriter.get().getState()
                + " for the read lock, the other thread " + otherThread.get().getState() + " behind the writer");

        reader.interrupt();
        reader.join();
        secondWriter.get().join();
        other.shutdown();
        if (!other.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the other reader did not finish");
        }
        System.out.println("  only an interrupt gets it out: " + outcome.get().getClass().getSimpleName()
                + ", the read lock let go, the writer went, then the other thread read; now " + counter.totals());
    }
}
