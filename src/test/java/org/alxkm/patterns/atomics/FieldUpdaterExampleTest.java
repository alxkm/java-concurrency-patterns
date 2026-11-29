package org.alxkm.patterns.atomics;

import org.alxkm.patterns.atomics.FieldUpdaterExample.Buffer;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link FieldUpdaterExample}: the counting under contention, the refusals that make it safe,
 * and the rules newUpdater enforces when it is created.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FieldUpdaterExampleTest {

    @Test
    void retainsAndReleasesFromManyThreadsCancelOut() throws InterruptedException {
        AtomicInteger frees = new AtomicInteger();
        Buffer buffer = new Buffer(frees::incrementAndGet);

        Concurrently.run(8, 20_000, () -> {
            buffer.retain();
            buffer.written(3);
            buffer.release();
        });

        assertEquals(1, buffer.references(), "no retain or release may be lost");
        assertEquals(8 * 20_000 * 3L, buffer.written());
        assertEquals(0, frees.get(), "the first reference was held throughout");

        assertTrue(buffer.release());
        assertEquals(1, frees.get());
    }

    /**
     * Every owner releases at the same moment. Exactly one of them takes the count to zero, and only that
     * one frees the buffer.
     */
    @Test
    void onlyTheLastReleaseFrees() throws Exception {
        int owners = 8;
        for (int round = 0; round < 500; round++) {
            AtomicInteger frees = new AtomicInteger();
            Buffer buffer = new Buffer(frees::incrementAndGet);
            for (int i = 1; i < owners; i++) {
                buffer.retain();
            }

            long freedBy = Concurrently.collect(owners, buffer::release).stream().filter(freed -> freed).count();

            assertEquals(1, freedBy, "round " + round);
            assertEquals(1, frees.get(), "round " + round);
            assertEquals(0, buffer.references());
        }
    }

    /**
     * Two threads free the same buffers at the same moment. Each buffer's action must run once.
     * <p>
     * The gap a broken version leaves, between reading the action and clearing it, is a few nanoseconds.
     * Two threads started together drift apart within a few buffers, so the threads meet before every
     * buffer on a spinning barrier, which keeps them within a fraction of a microsecond of each other.
     */
    @Test
    void twoFreesAtOnceRunTheActionOnce() throws InterruptedException {
        int buffers = 20_000;
        AtomicInteger frees = new AtomicInteger();
        Buffer[] all = new Buffer[buffers];
        for (int i = 0; i < buffers; i++) {
            all[i] = new Buffer(frees::incrementAndGet);
        }
        AtomicInteger arrived = new AtomicInteger();
        AtomicInteger freedHere = new AtomicInteger();

        Concurrently.run(2, 1, () -> {
            for (int i = 0; i < buffers; i++) {
                arrived.incrementAndGet();
                while (arrived.get() < 2 * (i + 1)) {
                    Thread.onSpinWait();
                }
                if (all[i].freeNow()) {
                    freedHere.incrementAndGet();
                }
            }
        });

        assertEquals(buffers, frees.get(), "every buffer freed, none twice");
        assertEquals(buffers, freedHere.get(), "one freeNow() per buffer reported that it freed it");
    }

    @Test
    void aFreedBufferCannotBeRetained() {
        AtomicInteger frees = new AtomicInteger();
        Buffer buffer = new Buffer(frees::incrementAndGet);
        assertTrue(buffer.release());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, buffer::retain);

        assertEquals("retain() on a freed buffer", thrown.getMessage());
        assertEquals(0, buffer.references(), "a refused retain leaves the count at zero");
        assertEquals(1, frees.get());
    }

    @Test
    void aDoubleReleaseIsRefused() {
        AtomicInteger frees = new AtomicInteger();
        Buffer buffer = new Buffer(frees::incrementAndGet);
        assertTrue(buffer.release());

        assertThrows(IllegalStateException.class, buffer::release);

        assertEquals(0, buffer.references(), "the count never goes below zero");
        assertEquals(1, frees.get());
    }

    @Test
    void aForcedFreeFreesOnceAndStopsTheOwners() {
        AtomicInteger frees = new AtomicInteger();
        Buffer buffer = new Buffer(frees::incrementAndGet).retain();

        assertFalse(buffer.freed());
        assertTrue(buffer.freeNow());
        assertTrue(buffer.freed());
        assertFalse(buffer.freeNow(), "the second call finds the action gone");

        assertEquals(1, frees.get());
        assertThrows(IllegalStateException.class, buffer::retain);
        assertThrows(IllegalStateException.class, buffer::release);
    }

    static final class NotVolatile {
        int count;
    }

    static final class Boxed {
        volatile Integer count;
    }

    static final class Named {
        volatile String name;
    }

    @Test
    void theFieldMustBeVolatile() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> AtomicIntegerFieldUpdater.newUpdater(NotVolatile.class, "count"));
        assertEquals("Must be volatile type", thrown.getMessage());
    }

    @Test
    void theFieldTypeMustMatchExactly() {
        IllegalArgumentException boxed = assertThrows(IllegalArgumentException.class,
                () -> AtomicIntegerFieldUpdater.newUpdater(Boxed.class, "count"));
        assertEquals("Must be integer type", boxed.getMessage());

        assertThrows(ClassCastException.class,
                () -> AtomicReferenceFieldUpdater.newUpdater(Named.class, Object.class, "name"),
                "a String field needs String.class, not a supertype");
    }

    /**
     * Buffer's fields are private, so only Buffer itself can make an updater for them. From any other
     * class, even one in the same package, newUpdater fails.
     */
    @Test
    void aPrivateFieldNeedsTheUpdaterInItsOwnClass() {
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> AtomicIntegerFieldUpdater.newUpdater(Buffer.class, "references"));
        assertInstanceOf(IllegalAccessException.class, thrown.getCause());

        AtomicIntegerFieldUpdater<PackagePrivate> fine =
                AtomicIntegerFieldUpdater.newUpdater(PackagePrivate.class, "count");
        PackagePrivate target = new PackagePrivate();
        assertEquals(1, fine.incrementAndGet(target), "a package-private volatile field is reachable from here");
        assertEquals(1, target.count);
    }

    static final class PackagePrivate {
        volatile int count;
    }

    @Test
    void mainRuns() throws InterruptedException {
        FieldUpdaterExample.main(new String[0]);
    }
}
