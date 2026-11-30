package org.alxkm.patterns.atomics;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * Two values that must change together, and why two atomics do not make them atomic together.
 * <p>
 * A range has a lower and an upper bound, and the lower may never be above the upper. With one
 * AtomicInteger per bound ({@link TwoAtomics}), each bound is safe on its own, but each setter still
 * checks the other bound and then writes its own: a check-then-act across two variables. If one thread
 * sets the lower bound to 5 on [0, 10] while another sets the upper bound to 4, both checks pass, both
 * writes land, and the range is [5, 4]. Each step was atomic; the pair was not. (This is the NumberRange
 * example from Java Concurrency in Practice, 4.3.)
 * <p>
 * The fix ({@link OneReference}) keeps both bounds in one immutable object and replaces that object as a
 * whole with a compare-and-set:
 * <ul>
 *   <li>a write reads the current pair, builds a new one, checking the rule in its constructor, and
 *   swaps it in only if nobody replaced the pair meanwhile. If somebody did, it starts again from the new
 *   pair and checks again, so the second setter above sees [0, 4] and refuses 5;</li>
 *   <li>a read gets both bounds from one object, so it never pairs a lower bound from before an update
 *   with an upper bound from after it. Calling lower() and then upper() would still do that, which is why
 *   the class offers {@link OneReference#bounds()}.</li>
 * </ul>
 * The retry loop is what {@code AtomicReference.updateAndGet} does. It means the update function can run
 * more than once for one update, so it must not have side effects. It is written out here only so a test
 * can step in between the read and the compare-and-set.
 */
public final class AtomicReferenceExample {

    private AtomicReferenceExample() {
    }

    /**
     * A range of ints whose lower bound may never be above its upper bound.
     * <p>
     * The setters take an action that runs once, after the check and before the write. It stands for
     * another thread that runs while this one is paused at the worst moment; calling it inline makes that
     * interleaving certain instead of rare.
     */
    public interface Range {

        /**
         * @throws IllegalArgumentException if {@code lower} is above the upper bound.
         */
        void setLower(int lower, Runnable betweenCheckAndWrite);

        /**
         * @throws IllegalArgumentException if {@code upper} is below the lower bound.
         */
        void setUpper(int upper, Runnable betweenCheckAndWrite);

        /** @return both bounds, as {@code [lower, upper]}. */
        Bounds bounds();

        default void setLower(int lower) {
            setLower(lower, () -> { });
        }

        default void setUpper(int upper) {
            setUpper(upper, () -> { });
        }
    }

    /**
     * Both bounds, as one value. TwoAtomics can build one that breaks the rule, so the constructor does
     * not check it; {@link #isValid()} says whether it holds.
     */
    public record Bounds(int lower, int upper) {
        public boolean isValid() {
            return lower <= upper;
        }

        @Override
        public String toString() {
            return "[" + lower + ", " + upper + "]";
        }
    }

    /** Each bound in its own AtomicInteger. Each is atomic; the rule between them is not kept. */
    public static final class TwoAtomics implements Range {
        private final AtomicInteger lower;
        private final AtomicInteger upper;

        public TwoAtomics(int lower, int upper) {
            if (lower > upper) {
                throw new IllegalArgumentException(lower + " > " + upper);
            }
            this.lower = new AtomicInteger(lower);
            this.upper = new AtomicInteger(upper);
        }

        @Override
        public void setLower(int newLower, Runnable betweenCheckAndWrite) {
            if (newLower > upper.get()) {
                throw new IllegalArgumentException("lower " + newLower + " > upper " + upper.get());
            }
            betweenCheckAndWrite.run();
            lower.set(newLower);
        }

        @Override
        public void setUpper(int newUpper, Runnable betweenCheckAndWrite) {
            if (newUpper < lower.get()) {
                throw new IllegalArgumentException("upper " + newUpper + " < lower " + lower.get());
            }
            betweenCheckAndWrite.run();
            upper.set(newUpper);
        }

        /** Two separate reads: the pair may mix a bound from before an update with one from after it. */
        @Override
        public Bounds bounds() {
            return new Bounds(lower.get(), upper.get());
        }
    }

    /** Both bounds in one immutable pair, replaced as a whole by compare-and-set. */
    public static final class OneReference implements Range {
        private final AtomicReference<Bounds> bounds;

        public OneReference(int lower, int upper) {
            this.bounds = new AtomicReference<>(checked(lower, upper));
        }

        @Override
        public void setLower(int newLower, Runnable betweenCheckAndWrite) {
            update(current -> checked(newLower, current.upper()), betweenCheckAndWrite);
        }

        @Override
        public void setUpper(int newUpper, Runnable betweenCheckAndWrite) {
            update(current -> checked(current.lower(), newUpper), betweenCheckAndWrite);
        }

        /** One read of one object: both bounds are from the same moment. */
        @Override
        public Bounds bounds() {
            return bounds.get();
        }

        /**
         * updateAndGet, written out. The function builds the new pair from the current one and throws if
         * the pair would break the rule; then the pair is swapped in only if it is still the one the
         * function saw. Otherwise the loop starts again from the pair that replaced it.
         */
        private void update(UnaryOperator<Bounds> change, Runnable betweenCheckAndWrite) {
            Runnable pause = betweenCheckAndWrite;
            while (true) {
                Bounds current = bounds.get();
                Bounds next = change.apply(current);
                pause.run();
                pause = () -> { };
                if (bounds.compareAndSet(current, next)) {
                    return;
                }
            }
        }

        private static Bounds checked(int lower, int upper) {
            if (lower > upper) {
                throw new IllegalArgumentException(lower + " > " + upper);
            }
            return new Bounds(lower, upper);
        }
    }

    /**
     * The race from the class comment, forced: on [0, 10], setLower(5) checks the upper bound, and before
     * it writes, another thread runs setUpper(4).
     *
     * @return the range afterwards, and what happened to setLower(5).
     */
    public static String lowerAndUpperAtOnce(Range range) {
        String outcome;
        try {
            range.setLower(5, () -> range.setUpper(4));
            outcome = "setLower(5) went through";
        } catch (IllegalArgumentException e) {
            outcome = "setLower(5) refused: " + e.getMessage();
        }
        return range.bounds() + ", " + outcome;
    }

    public static void main(String[] args) {
        System.out.println("Two AtomicIntegers:  " + lowerAndUpperAtOnce(new TwoAtomics(0, 10))
                + "  <- lower above upper");
        System.out.println("One AtomicReference: " + lowerAndUpperAtOnce(new OneReference(0, 10))
                + "  <- the CAS failed, the retry saw upper 4");
    }
}
