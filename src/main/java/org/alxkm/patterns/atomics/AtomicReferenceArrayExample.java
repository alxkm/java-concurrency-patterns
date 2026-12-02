package org.alxkm.patterns.atomics;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Booking seats: one compare-and-set per array element, and what goes wrong without it.
 * <p>
 * Making an array field volatile does not make its elements volatile. {@code volatile Booking[] seats}
 * covers reads and writes of the field, the reference to the array; {@code seats[i] = b} is an ordinary
 * write to an ordinary element. And even if it were volatile, "book seat i if it is free" is a check
 * followed by a write. Two people who check at the same moment both see the seat free, both write, and
 * both are told they have it ({@link VolatileArraySeats}).
 * <p>
 * An AtomicReferenceArray gives every element the operations an AtomicReference has: volatile reads and
 * writes, and compareAndSet on one index. "Set seat i to this booking if it is still empty" is one step,
 * so of two people booking the same seat exactly one succeeds ({@link AtomicSeats}). Seats are
 * independent: booking seat 3 never makes a booking of seat 7 retry. Keeping the whole array in one
 * AtomicReference and copying it on every booking would also be correct, but then every booking
 * conflicts with every other.
 * <p>
 * compareAndSet compares references with {@code ==}, not equals(). {@link Seats#cancel} relies on it: it
 * takes the Booking that book() returned and clears the seat only if that same object is still there. If
 * Alice books, cancels and books again, a late cancel that still holds her first booking does nothing,
 * although the two bookings are equal records.
 */
public final class AtomicReferenceArrayExample {

    private AtomicReferenceArrayExample() {
    }

    /**
     * Proof of a booking. Two bookings by the same person are equal, but only the object book() returned
     * can cancel the booking it stands for.
     *
     * @param who who booked.
     */
    public record Booking(String who) {
    }

    /**
     * Numbered seats. book() takes an action that runs once, after the seat was seen to be free and before
     * it is taken. It stands for another thread that runs while this one is paused at the worst moment;
     * calling it inline makes that interleaving certain.
     */
    public interface Seats {

        /**
         * @return the booking if the seat was taken for {@code who}; null if it was not free.
         */
        Booking book(int seat, String who, Runnable betweenCheckAndWrite);

        /**
         * Frees the seat if {@code booking} still holds it.
         *
         * @return true if the seat was freed.
         */
        boolean cancel(int seat, Booking booking);

        /** @return the booking that holds the seat, or null if it is free. */
        Booking holder(int seat);

        default Booking book(int seat, String who) {
            return book(seat, who, () -> { });
        }
    }

    /** A volatile array: the reference is volatile, the elements are not, and booking is check-then-write. */
    public static final class VolatileArraySeats implements Seats {
        private volatile Booking[] seats; // volatile covers this field, not seats[i]

        public VolatileArraySeats(int count) {
            this.seats = new Booking[count];
        }

        @Override
        public Booking book(int seat, String who, Runnable betweenCheckAndWrite) {
            if (seats[seat] != null) {
                return null;
            }
            betweenCheckAndWrite.run();
            Booking booking = new Booking(who);
            seats[seat] = booking;
            return booking;
        }

        @Override
        public boolean cancel(int seat, Booking booking) {
            if (seats[seat] != booking) {
                return false;
            }
            seats[seat] = null;
            return true;
        }

        @Override
        public Booking holder(int seat) {
            return seats[seat];
        }
    }

    /** One compare-and-set per seat. */
    public static final class AtomicSeats implements Seats {
        private final AtomicReferenceArray<Booking> seats;

        public AtomicSeats(int count) {
            this.seats = new AtomicReferenceArray<>(count);
        }

        /**
         * The check before the CAS is only a shortcut that avoids building a booking for a seat that is
         * plainly taken. The CAS decides: it takes the seat only if it is still empty.
         */
        @Override
        public Booking book(int seat, String who, Runnable betweenCheckAndWrite) {
            if (seats.get(seat) != null) {
                return null;
            }
            betweenCheckAndWrite.run();
            Booking booking = new Booking(who);
            return seats.compareAndSet(seat, null, booking) ? booking : null;
        }

        /** Compares with {@code ==}: an equal booking made later is a different object and stays. */
        @Override
        public boolean cancel(int seat, Booking booking) {
            return seats.compareAndSet(seat, booking, null);
        }

        @Override
        public Booking holder(int seat) {
            return seats.get(seat);
        }
    }

    /**
     * The race from the class comment, forced: Alice sees seat 0 free, and before she takes it, Bob books
     * it.
     *
     * @return who was told they have the seat, and who holds it afterwards.
     */
    public static String aliceAndBobAtOnce(Seats seats) {
        List<String> confirmed = new ArrayList<>();
        Booking alice = seats.book(0, "alice", () -> {
            if (seats.book(0, "bob") != null) {
                confirmed.add("bob");
            }
        });
        if (alice != null) {
            confirmed.add("alice");
        }
        Booking holder = seats.holder(0);
        return "confirmed " + confirmed + ", seat held by " + (holder == null ? "nobody" : holder.who());
    }

    public static void main(String[] args) {
        System.out.println("volatile Booking[]:   " + aliceAndBobAtOnce(new VolatileArraySeats(1))
                + "  <- Bob holds a confirmation for a seat that is Alice's");
        System.out.println("AtomicReferenceArray: " + aliceAndBobAtOnce(new AtomicSeats(1))
                + "  <- Alice's CAS found the seat taken");

        Seats seats = new AtomicSeats(1);
        Booking first = seats.book(0, "alice");
        seats.cancel(0, first);
        Booking second = seats.book(0, "alice");
        System.out.println("A late cancel with Alice's first booking: freed=" + seats.cancel(0, first)
                + ", equal to the current one: " + first.equals(second) + ", seat held by " + seats.holder(0).who());
    }
}
