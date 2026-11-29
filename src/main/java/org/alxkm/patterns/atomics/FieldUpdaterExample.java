package org.alxkm.patterns.atomics;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Atomic updates on ordinary volatile fields, without an Atomic* object per instance: a reference-counted
 * buffer, the way Netty counts references on its ByteBufs.
 * <p>
 * Why not an AtomicInteger field? An AtomicInteger is an object of its own, 16 bytes on a 64-bit JVM plus
 * the 4-byte reference to it, where a plain int field takes 4. For one counter that does not matter. For a
 * million pooled buffers it is a million extra objects for the collector to trace. A field updater is a
 * single static object that runs the compare-and-set on whichever instance it is given.
 * <p>
 * {@code newUpdater} checks three rules when it is created, and fails at once if one is broken:
 * <ul>
 *   <li>the field is volatile;</li>
 *   <li>its type is exact: an {@code int} for AtomicIntegerFieldUpdater, not an {@code Integer}, and for
 *   AtomicReferenceFieldUpdater the declared type of the field, not a supertype;</li>
 *   <li>the caller can access the field, so for a private field the updater is created in the class that
 *   declares it, as here.</li>
 * </ul>
 * One rule it cannot check: every write to the field has to go through the updater. A plain
 * {@code references++} somewhere else is a read and a separate write, and a compare-and-set running at the
 * same time cannot protect it.
 * <p>
 * Since Java 9 a {@link java.lang.invoke.VarHandle} does the same with less overhead per call and with the
 * weaker memory modes; see {@link VarHandleGauge}. The updaters are still all over older code, the JDK's
 * and Netty's included.
 */
public final class FieldUpdaterExample {

    private FieldUpdaterExample() {
    }

    /**
     * A buffer shared by several owners. It starts with one reference; each new owner calls
     * {@link #retain()}, each owner that is done calls {@link #release()}, and the release that drops the
     * count to zero frees it. {@link #freeNow()} frees it regardless, for a shutdown. Whichever comes first,
     * the free action runs once.
     */
    public static final class Buffer {
        private static final AtomicIntegerFieldUpdater<Buffer> REFERENCES =
                AtomicIntegerFieldUpdater.newUpdater(Buffer.class, "references");
        private static final AtomicLongFieldUpdater<Buffer> WRITTEN =
                AtomicLongFieldUpdater.newUpdater(Buffer.class, "written");
        private static final AtomicReferenceFieldUpdater<Buffer, Runnable> FREE =
                AtomicReferenceFieldUpdater.newUpdater(Buffer.class, Runnable.class, "free");

        private volatile int references = 1;
        private volatile long written;
        private volatile Runnable free;

        /**
         * @param free what to do once the buffer is no longer used, such as returning its memory to a pool.
         */
        public Buffer(Runnable free) {
            this.free = free;
        }

        /**
         * Adds an owner.
         * <p>
         * A loop rather than {@code getAndIncrement}: the increment has to be refused once the count is
         * zero. A plain increment would take a freed buffer from 0 to 1 and hand out memory that is already
         * back in the pool.
         *
         * @return this buffer.
         * @throws IllegalStateException if the buffer has been freed.
         */
        public Buffer retain() {
            while (true) {
                int current = references;
                if (current == 0) {
                    throw new IllegalStateException("retain() on a freed buffer");
                }
                if (REFERENCES.compareAndSet(this, current, current + 1)) {
                    return this;
                }
            }
        }

        /**
         * Removes an owner, and frees the buffer if it was the last.
         *
         * @return true if this call freed the buffer.
         * @throws IllegalStateException if the buffer has no owners left, which means one released twice.
         */
        public boolean release() {
            while (true) {
                int current = references;
                if (current == 0) {
                    throw new IllegalStateException("release() on a freed buffer");
                }
                if (REFERENCES.compareAndSet(this, current, current - 1)) {
                    return current == 1 && runFree();
                }
            }
        }

        /**
         * Frees the buffer now, whatever its count. Owners that still hold it get an exception from their
         * next retain() or release(), as they would after a double release.
         *
         * @return true if this call freed it; false if it had been freed already.
         */
        public boolean freeNow() {
            REFERENCES.set(this, 0);
            return runFree();
        }

        /**
         * getAndSet(null) hands the action to exactly one caller. A read followed by a separate write of
         * null would let a release and a freeNow both see the action and both run it.
         */
        private boolean runFree() {
            Runnable action = FREE.getAndSet(this, null);
            if (action == null) {
                return false;
            }
            action.run();
            return true;
        }

        /**
         * Counts bytes written into the buffer by any of its owners.
         *
         * @param bytes how many were written.
         * @return the total so far.
         */
        public long written(long bytes) {
            return WRITTEN.addAndGet(this, bytes);
        }

        /** @return how many owners the buffer has; zero once it is freed. */
        public int references() {
            return references;
        }

        /** @return true once the free action has been handed to a caller to run. */
        public boolean freed() {
            return free == null;
        }

        /** @return the bytes written so far. */
        public long written() {
            return written;
        }
    }

    public static void main(String[] args) throws InterruptedException {
        int[] frees = new int[1];
        Buffer buffer = new Buffer(() -> frees[0]++);

        Thread[] owners = new Thread[4];
        for (int i = 0; i < owners.length; i++) {
            owners[i] = new Thread(() -> {
                for (int j = 0; j < 10_000; j++) {
                    buffer.retain();
                    buffer.written(8);
                    buffer.release();
                }
            }, "owner-" + i);
            owners[i].start();
        }
        for (Thread owner : owners) {
            owner.join();
        }
        System.out.println("4 owners, 10,000 retain/write/release each: references=" + buffer.references()
                + ", written=" + buffer.written() + ", freed " + frees[0] + " times");

        System.out.println("The first owner releases: freed=" + buffer.release() + ", freed " + frees[0] + " time");
        try {
            buffer.retain();
        } catch (IllegalStateException e) {
            System.out.println("Retaining it afterwards: " + e.getMessage());
        }
    }
}
