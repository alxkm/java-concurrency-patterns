package org.alxkm.patterns.activeobject;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * An active object: an account with a thread of its own. Calling a method puts a request on a queue and
 * returns a future at once; the account's thread takes the requests one at a time, in the order they
 * were queued.
 * <p>
 * The balance needs no lock and is not volatile, because only that one thread ever touches it. What a
 * caller gets instead of a lock is that <b>one request is atomic</b>. Two requests are not: other
 * callers' requests can come in between, so a balance read by one request may be out of date by the
 * next. An operation that has to read and then write is one request, like {@link #withdrawAll}.
 * <p>
 * The trap is that the account's thread must never wait for the account. If it does, the answer it waits
 * for is behind it in its own queue, and nobody else will get to it. There are two ways to do that:
 * <ul>
 *   <li>A method of the account calls another public one and waits for its future
 *   ({@link #withdrawAllWaitingForItself}). Inside a request, work on the fields directly.</li>
 *   <li>A caller does it from outside, in a continuation. The function given to thenApply() runs on the
 *   thread that completes the future, which is the account's. {@code balance().thenApply(b ->
 *   withdraw(b).join())} hangs. It does so only if the future was not complete yet when thenApply() was
 *   called; if it was, the function runs on the caller's thread and all is well, so the bug comes and
 *   goes. thenCompose() does not wait at all, and thenApplyAsync() waits on some other thread.</li>
 * </ul>
 * No lock is involved, so the JVM's deadlock detection reports nothing. In a thread dump it is one
 * thread, waiting in join().
 */
public final class ActiveAccount implements AutoCloseable {
    private final ExecutorService executor;
    private long balance; // touched only by the executor's one thread

    /**
     * Opens an account and starts its thread with the first request.
     *
     * @param balance the balance to start with.
     */
    public ActiveAccount(long balance) {
        this(balance, Executors.newSingleThreadExecutor(Thread.ofPlatform().name("active-account").factory()));
    }

    /**
     * Opens an account on the given executor, which must have exactly one thread. The example and the
     * tests use it to get at the queue of an account that hangs.
     */
    ActiveAccount(long balance, ExecutorService executor) {
        this.balance = balance;
        this.executor = executor;
    }

    /**
     * Adds to the balance.
     *
     * @param amount how much, at least 1.
     * @return the new balance; fails with ArithmeticException, changing nothing, if it does not fit a long.
     */
    public CompletableFuture<Long> deposit(long amount) {
        requirePositive(amount);
        return request(() -> {
            balance = Math.addExact(balance, amount);
            return balance;
        });
    }

    /**
     * Takes from the balance if there is enough. The check and the change are one request.
     *
     * @param amount how much, at least 1.
     * @return true if it was taken, false if there was not enough and nothing changed.
     */
    public CompletableFuture<Boolean> withdraw(long amount) {
        requirePositive(amount);
        return request(() -> {
            if (amount > balance) {
                return false;
            }
            balance -= amount;
            return true;
        });
    }

    /**
     * Reads the balance.
     *
     * @return the balance when the request's turn came; later requests may have changed it since.
     */
    public CompletableFuture<Long> balance() {
        return request(() -> balance);
    }

    /**
     * Takes everything there is, as one request.
     *
     * @return how much was taken.
     */
    public CompletableFuture<Long> withdrawAll() {
        return request(() -> {
            long all = balance; // already on the account's thread: use the field, not balance()
            balance = 0;
            return all;
        });
    }

    /**
     * BROKEN: takes everything there is, asking the account itself for the balance. The request for the
     * balance is queued behind this one, and this one does not end until it is answered.
     *
     * @return a future that never completes.
     */
    public CompletableFuture<Long> withdrawAllWaitingForItself() {
        return request(() -> {
            long all = balance().join();
            balance = 0;
            return all;
        });
    }

    /**
     * Stops taking requests. Those already queued are still carried out, and then the thread ends. This
     * does not wait for that; a request made after it throws RejectedExecutionException.
     */
    @Override
    public void close() {
        executor.shutdown();
    }

    private <T> CompletableFuture<T> request(Supplier<T> action) {
        return CompletableFuture.supplyAsync(action, executor);
    }

    private static void requirePositive(long amount) {
        if (amount < 1) {
            throw new IllegalArgumentException("amount must be at least 1: " + amount);
        }
    }

    /**
     * Empties an account in five ways and reports which of them come back.
     *
     * @param args not used.
     * @throws Exception if a request fails.
     */
    public static void main(String[] args) throws Exception {
        System.out.println("Emptying an account of 100:");
        empty("withdrawAll()", ActiveAccount::withdrawAll);
        empty("withdrawAllWaitingForItself()", ActiveAccount::withdrawAllWaitingForItself);
        empty("thenApply(withdraw.join())", account ->
                account.balance().thenApply(all -> account.withdraw(all).join()));
        empty("thenApplyAsync(withdraw.join())", account ->
                account.balance().thenApplyAsync(all -> account.withdraw(all).join()));
        empty("thenCompose(withdraw)", account -> account.balance().thenCompose(account::withdraw));
    }

    private static void empty(String name, Function<ActiveAccount, CompletableFuture<?>> how) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ActiveAccount account = new ActiveAccount(100, executor);
        // Keep the account busy until the whole chain is built, so that no future is complete too early.
        CountDownLatch built = new CountDownLatch(1);
        executor.submit(() -> {
            built.await();
            return null;
        });
        CompletableFuture<?> result = how.apply(account);
        built.countDown();
        String outcome;
        try {
            outcome = "returned " + result.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            outcome = "still waiting after 1 s";
        }
        System.out.printf("  %-32s %s%n", name, outcome);
        // Answers the request a hung account waits for, from this thread, so that its thread can end.
        executor.shutdownNow().forEach(Runnable::run);
    }
}
