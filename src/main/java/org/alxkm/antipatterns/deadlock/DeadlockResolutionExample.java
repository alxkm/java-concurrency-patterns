package org.alxkm.antipatterns.deadlock;

import org.alxkm.diagnostics.DeadlockDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Lock ordering: every thread takes any two locks in the same order, even when the code that takes
 * them is handed the locks in either order.
 * <p>
 * {@link DeadlockExample} has two threads take lock1 and lock2 in opposite orders. The earlier version
 * of this class fixed it by swapping the order in one of them, which works because both orders are
 * written in the source. The deadlock that reaches production usually has only one. A transfer takes
 * the payer's lock, then the payee's ({@link #transferInArgumentOrder}). Read alone, the method looks
 * consistent. But transfer(a, b) and transfer(b, a) running together take the same two locks in
 * opposite orders, and each can end up holding one and waiting for the other. With three accounts in
 * a ring (a pays b, b pays c, c pays a) the cycle has three threads, and no two of them alone could
 * deadlock.
 * <p>
 * The fix is to take the order from something every thread agrees on, not from the call.
 * {@link #transfer} locks the account with the smaller id first, whichever of the two is paying. In a
 * deadlock every thread waits for a lock held by the next one. With one order, a thread only ever waits
 * for a lock higher than any it holds. So the locks along a cycle would have to keep rising and still
 * come back round to the first, which they cannot.
 * <p>
 * The key has to be unique and must never change. Here it comes from a counter. A balance changes, and
 * a name need not be unique: two accounts with the same key are ordered by the arguments again. That is
 * also why System.identityHashCode is not enough on its own, as two live objects can share one. Java
 * Concurrency in Practice (10.1.2) uses it anyway and takes a third, global lock first when the two
 * hashes are equal.
 * <p>
 * Ordering works when every place that takes two of these locks follows it. When the second lock is out
 * of sight, taken inside a callback for instance, back off instead:
 * {@link org.alxkm.patterns.reentrantlock.ReentrantLockExample} tries the second lock with tryLock() and
 * lets go of the first when it fails.
 */
public final class DeadlockResolutionExample {

    private DeadlockResolutionExample() {
    }

    /**
     * A balance guarded by a private lock, and an id that fixes where that lock comes in the order.
     */
    public static final class Account {
        private static final AtomicLong NEXT_ID = new AtomicLong();

        private final long id;
        private final Object lock = new Object();
        private final String name;
        private long balance; // guarded by lock

        public Account(String name, long balance) {
            this(NEXT_ID.getAndIncrement(), name, balance);
        }

        /**
         * For tests only: lets two accounts share an id, to show what a key that is not unique does.
         */
        Account(long id, String name, long balance) {
            this.id = id;
            this.name = name;
            this.balance = balance;
        }

        public long id() {
            return id;
        }

        public long balance() {
            synchronized (lock) {
                return balance;
            }
        }

        Object lock() {
            return lock;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Moves money from one account to the other, locking the account with the smaller id first,
     * whichever of the two pays.
     *
     * @throws IllegalStateException if {@code from} does not have {@code amount}; nothing moves then.
     */
    public static void transfer(Account from, Account to, long amount) {
        transfer(from, to, amount, () -> { });
    }

    /**
     * {@link #transfer(Account, Account, long)} with an action that runs once the first lock is held,
     * before the second is taken. {@link #ring} uses it to give every transfer the worst timing.
     */
    static void transfer(Account from, Account to, long amount, Runnable afterFirstLock) {
        Account first = from.id < to.id ? from : to;
        Account second = first == from ? to : from;
        synchronized (first.lock) {
            afterFirstLock.run();
            synchronized (second.lock) { // the same lock again when from == to: synchronized is reentrant
                move(from, to, amount);
            }
        }
    }

    /**
     * The transfer that deadlocks: the payer's lock first, then the payee's. One order in the source,
     * two at run time.
     */
    public static void transferInArgumentOrder(Account from, Account to, long amount, Runnable afterFirstLock) {
        synchronized (from.lock) {
            afterFirstLock.run();
            synchronized (to.lock) {
                move(from, to, amount);
            }
        }
    }

    private static void move(Account from, Account to, long amount) {
        if (from.balance < amount) {
            throw new IllegalStateException(from + " has " + from.balance + ", cannot pay " + amount);
        }
        from.balance -= amount;
        to.balance += amount;
    }

    /**
     * One of the two transfers above, so {@link #ring} can run either.
     */
    @FunctionalInterface
    public interface Transfer {
        void run(Account from, Account to, long amount, Runnable afterFirstLock);
    }

    /**
     * Each account pays the next one and the last pays the first: thread {@code i} moves
     * {@code 10 * (i + 1)} from {@code accounts[i]} to the next account, one thread per account. Every
     * transfer gets the worst timing. Once it holds its first lock, it waits until each of the others
     * holds its own first lock too, is blocked waiting for a lock, or has finished. Nobody takes a second
     * lock while another transfer could still take a first.
     *
     * @return the names of the transfer threads the JVM found deadlocked, sorted; empty if every
     * transfer went through. Deadlocked threads are daemons and stay blocked for good.
     * @throws IllegalStateException if a transfer failed, or if the threads neither finished nor
     *                               deadlocked within ten seconds.
     * @throws InterruptedException  if interrupted while waiting for them.
     */
    public static List<String> ring(Transfer transfer, Account... accounts) throws InterruptedException {
        int count = accounts.length;
        Thread[] threads = new Thread[count];
        Set<Thread> holdingFirstLock = ConcurrentHashMap.newKeySet();
        Queue<RuntimeException> failures = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < count; i++) {
            Account from = accounts[i];
            Account to = accounts[(i + 1) % count];
            long amount = 10L * (i + 1);
            threads[i] = thread(from + "-to-" + to, failures,
                    () -> transfer.run(from, to, amount, () -> waitForTheOthers(threads, holdingFirstLock)));
        }
        for (Thread thread : threads) {
            thread.start();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            long[] deadlocked = DeadlockDetector.deadlockedAmong(threads);
            if (deadlocked != null) {
                return namesOf(deadlocked, threads);
            }
            if (allFinished(threads)) {
                throwFirst(failures);
                return List.of();
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
        throw new IllegalStateException("the transfers neither finished nor deadlocked");
    }

    /**
     * Runs right after a transfer takes its first lock: waits until no other transfer can take a first
     * lock any more, because it holds one, is blocked, or has finished.
     */
    private static void waitForTheOthers(Thread[] threads, Set<Thread> holdingFirstLock) {
        Thread me = Thread.currentThread();
        holdingFirstLock.add(me);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (Thread other : threads) {
            while (other != me && !holdingFirstLock.contains(other)
                    && other.getState() != Thread.State.BLOCKED && other.getState() != Thread.State.TERMINATED) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException(other.getName() + " neither took a lock nor blocked");
                }
                LockSupport.parkNanos(50_000);
            }
        }
    }

    /**
     * {@code threads} threads each make {@code perThread} transfers of 1 between random pairs of the
     * accounts, with {@link #transfer}. A pair can be the same account twice. To be sure no transfer
     * finds its payer empty, give every account at least {@code threads * perThread}.
     *
     * @throws IllegalStateException if a transfer failed, or if a thread did not finish within ten
     *                               seconds; the message then carries the JVM's deadlock report.
     * @throws InterruptedException  if interrupted while waiting for the threads.
     */
    public static void randomTransfers(List<Account> accounts, int threads, int perThread)
            throws InterruptedException {
        Queue<RuntimeException> failures = new ConcurrentLinkedQueue<>();
        List<Thread> payers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread payer = thread("payer-" + t, failures, () -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                for (int i = 0; i < perThread; i++) {
                    transfer(accounts.get(random.nextInt(accounts.size())),
                            accounts.get(random.nextInt(accounts.size())), 1);
                }
            });
            payer.start();
            payers.add(payer);
        }
        for (Thread payer : payers) {
            payer.join(10_000);
            if (payer.isAlive()) {
                throw new IllegalStateException(payer.getName() + " did not finish. "
                        + DeadlockDetector.describeDeadlocks());
            }
        }
        throwFirst(failures);
    }

    /** A daemon thread, not started, that keeps what it throws in {@code failures}. */
    private static Thread thread(String name, Queue<RuntimeException> failures, Runnable work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }, name);
        thread.setDaemon(true); // a deadlocked one must not keep the JVM alive
        return thread;
    }

    private static void throwFirst(Queue<RuntimeException> failures) {
        RuntimeException first = failures.peek();
        if (first != null) {
            throw new IllegalStateException("a transfer failed", first);
        }
    }

    private static boolean allFinished(Thread[] threads) {
        for (Thread thread : threads) {
            if (thread.getState() != Thread.State.TERMINATED) {
                return false;
            }
        }
        return true;
    }

    private static List<String> namesOf(long[] ids, Thread[] threads) {
        List<String> names = new ArrayList<>();
        for (long id : ids) {
            for (Thread thread : threads) {
                if (thread.threadId() == id) {
                    names.add(thread.getName());
                }
            }
        }
        names.sort(null);
        return names;
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("a pays b, b pays c, c pays a, each locking the payer first. Deadlocked: "
                + ring(DeadlockResolutionExample::transferInArgumentOrder,
                new Account("a", 100), new Account("b", 100), new Account("c", 100)));

        Account a = new Account("a", 100);
        Account b = new Account("b", 100);
        Account c = new Account("c", 100);
        List<String> deadlocked = ring(DeadlockResolutionExample::transfer, a, b, c);
        System.out.println("The same ring and timing, smaller id first. Deadlocked: " + deadlocked
                + ", balances a=" + a.balance() + ", b=" + b.balance() + ", c=" + c.balance());

        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            accounts.add(new Account("account-" + i, 100_000));
        }
        randomTransfers(accounts, 4, 25_000);
        long total = 0;
        for (Account account : accounts) {
            total += account.balance();
        }
        System.out.println("4 threads, 25,000 transfers each between random pairs of 5 accounts: total "
                + total + " of 500000");
    }
}
