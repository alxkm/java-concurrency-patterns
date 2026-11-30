package org.alxkm.patterns.atomics;

import org.alxkm.patterns.atomics.AtomicReferenceExample.Bounds;
import org.alxkm.patterns.atomics.AtomicReferenceExample.OneReference;
import org.alxkm.patterns.atomics.AtomicReferenceExample.Range;
import org.alxkm.patterns.atomics.AtomicReferenceExample.TwoAtomics;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests for the range example. The race between the two setters is forced, not hoped for: the other
 * setter runs at the exact point between the check and the write.
 * <p>
 * The timeout runs each test on a separate thread: a compare-and-set loop does not check for interrupts,
 * so a broken one that retries forever would otherwise hang the build instead of failing the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AtomicReferenceExampleTest {

    /**
     * The failure itself. If this ever comes out as a valid range, the example no longer shows the
     * problem.
     */
    @Test
    void twoAtomicsEndUpWithLowerAboveUpper() {
        assertEquals("[5, 4], setLower(5) went through",
                AtomicReferenceExample.lowerAndUpperAtOnce(new TwoAtomics(0, 10)));
    }

    @Test
    void oneReferenceRefusesTheSecondSetterOnRetry() {
        assertEquals("[0, 4], setLower(5) refused: 5 > 4",
                AtomicReferenceExample.lowerAndUpperAtOnce(new OneReference(0, 10)));
    }

    /** The same race the other way round: the lower bound moves first, and setUpper(4) is refused. */
    @Test
    void oneReferenceRefusesTheUpperBoundToo() {
        Range range = new OneReference(0, 10);

        assertThrows(IllegalArgumentException.class, () -> range.setUpper(4, () -> range.setLower(5)));

        assertEquals(new Bounds(5, 10), range.bounds());
    }

    /**
     * Another thread changes the pair between the read and the compare-and-set, but the change does not
     * conflict. The CAS fails, and the retry builds on the new pair: both changes are kept. Replacing the
     * CAS with a plain set would write [5, 10] and lose the upper bound of 20.
     */
    @Test
    void aRetryKeepsTheOtherThreadsChange() {
        Range range = new OneReference(0, 10);
        AtomicInteger interruptions = new AtomicInteger();

        range.setLower(5, () -> {
            interruptions.incrementAndGet();
            range.setUpper(20);
        });

        assertEquals(new Bounds(5, 20), range.bounds());
        assertEquals(1, interruptions.get(), "the pause stands for one other thread, not one per retry");
    }

    @Test
    void anInvalidBoundIsRefusedWithoutARace() {
        Range range = new OneReference(0, 10);

        assertThrows(IllegalArgumentException.class, () -> range.setLower(11));
        assertThrows(IllegalArgumentException.class, () -> range.setUpper(-1));
        assertThrows(IllegalArgumentException.class, () -> new OneReference(3, 2));
        assertThrows(IllegalArgumentException.class, () -> new TwoAtomics(3, 2));

        assertEquals(new Bounds(0, 10), range.bounds());
    }

    /**
     * Real threads, no forcing: random bounds from four threads, each also reading the pair. No read may
     * ever see the lower bound above the upper.
     */
    @Test
    void underContentionEveryReadIsAValidRange() throws InterruptedException {
        Range range = new OneReference(0, 100);
        AtomicInteger invalid = new AtomicInteger();
        AtomicReference<Bounds> firstInvalid = new AtomicReference<>();

        Concurrently.run(4, 50_000, () -> {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            try {
                if (random.nextBoolean()) {
                    range.setLower(random.nextInt(101));
                } else {
                    range.setUpper(random.nextInt(101));
                }
            } catch (IllegalArgumentException refused) {
                // the other bound was in the way; expected often
            }
            Bounds seen = range.bounds();
            if (!seen.isValid()) {
                invalid.incrementAndGet();
                firstInvalid.compareAndSet(null, seen);
            }
        });

        assertEquals(0, invalid.get(), () -> "first invalid range seen: " + firstInvalid.get());
    }

    @Test
    void mainRuns() {
        AtomicReferenceExample.main(new String[0]);
    }
}
