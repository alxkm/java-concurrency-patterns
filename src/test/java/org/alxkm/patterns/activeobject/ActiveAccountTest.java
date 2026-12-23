package org.alxkm.patterns.activeobject;

import org.alxkm.diagnostics.DeadlockDetector;
import org.alxkm.testsupport.Await;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an account with a thread of its own promises, and how that thread ends up waiting for itself.
 * <p>
 * Where the order matters, the test keeps the account's thread busy with a request of its own until
 * everything else is queued.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ActiveAccountTest {

    private final AtomicReference<Thread> accountThread = new AtomicReference<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, SECONDS,
            new LinkedBlockingQueue<>(), action -> {
                Thread thread = Thread.ofPlatform().daemon().name("account").unstarted(action);
                accountThread.set(thread);
                return thread;
            });
    private final CountDownLatch busy = new CountDownLatch(1);
    private final ActiveAccount account = new ActiveAccount(100, executor);

    /** Answers whatever a hung account still waits for, so that its thread can end. */
    @AfterEach
    void letTheAccountsThreadEnd() throws InterruptedException {
        busy.countDown();
        executor.shutdownNow().forEach(Runnable::run);
        assertTrue(executor.awaitTermination(10, SECONDS));
    }

    @Test
    void aCallReturnsBeforeItIsCarriedOutAndRequestsKeepTheirOrder() throws Exception {
        keepBusy();
        CompletableFuture<Long> deposit = account.deposit(50);
        CompletableFuture<Boolean> tooMuch = account.withdraw(151);
        CompletableFuture<Boolean> enough = account.withdraw(150);
        CompletableFuture<Long> left = account.balance();
        assertFalse(deposit.isDone());

        busy.countDown();

        assertEquals(150, deposit.get());
        assertFalse(tooMuch.get());
        assertTrue(enough.get());
        assertEquals(0, left.get());
    }

    @Test
    void depositsFromManyThreadsAreAllCounted() throws Exception {
        Concurrently.run(8, 5_000, () -> account.deposit(1));

        assertEquals(100 + 8 * 5_000, account.balance().get());
    }

    @Test
    void aFailedRequestReachesItsCallerAndTheAccountGoesOn() throws Exception {
        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> account.deposit(Long.MAX_VALUE).get());

        assertInstanceOf(ArithmeticException.class, failed.getCause());
        assertEquals(100, account.balance().get());
    }

    @Test
    void refusesAmountsBelowOneAtTheCall() {
        assertThrows(IllegalArgumentException.class, () -> account.deposit(0));
        assertThrows(IllegalArgumentException.class, () -> account.withdraw(-1));
    }

    @Test
    void closeCarriesOutWhatIsQueuedAndRefusesTheRest() throws Exception {
        keepBusy();
        CompletableFuture<Long> queued = account.deposit(1);
        account.close();
        assertThrows(RejectedExecutionException.class, account::balance);

        busy.countDown();

        assertEquals(101, queued.get());
        assertTrue(executor.awaitTermination(10, SECONDS));
    }

    @Test
    void aBalanceReadByOneRequestIsOutOfDateByTheNext() throws Exception {
        long seen = account.balance().get();
        account.withdraw(1).get(); // another caller

        assertFalse(account.withdraw(seen).get());
        assertEquals(99, account.withdrawAll().get(), "one request reads and takes together");
        assertEquals(0, account.balance().get());
    }

    @Test
    void aRequestThatWaitsForTheAccountNeverEnds() throws Exception {
        assertHangs(account.withdrawAllWaitingForItself(), 0);
    }

    @Test
    void aContinuationThatWaitsForTheAccountHangsItFromOutside() throws Exception {
        keepBusy();
        CompletableFuture<Boolean> emptied = account.balance().thenApply(all -> account.withdraw(all).join());
        busy.countDown();

        assertHangs(emptied, 1); // the request that kept it busy is over
    }

    @Test
    void theSameContinuationWorksWhenTheFutureIsAlreadyComplete() throws Exception {
        CompletableFuture<Long> balance = account.balance();
        balance.get();

        AtomicReference<Thread> ranOn = new AtomicReference<>();
        boolean emptied = balance.thenApply(all -> {
            ranOn.set(Thread.currentThread());
            return account.withdraw(all).join();
        }).get();

        assertTrue(emptied);
        assertSame(Thread.currentThread(), ranOn.get());
    }

    @Test
    void composingDoesNotWaitAndAsyncWaitsOnAnotherThread() throws Exception {
        keepBusy();
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        CompletableFuture<Boolean> composed = account.balance().thenCompose(account::withdraw);
        CompletableFuture<Long> async = account.deposit(7).thenApplyAsync(ignored -> {
            ranOn.set(Thread.currentThread());
            return account.balance().join();
        });
        busy.countDown();

        // The deposit was queued before the withdrawal of 100 that the first continuation makes.
        assertTrue(composed.get());
        async.get();
        assertNotSame(accountThread.get(), ranOn.get());
        assertEquals(7, account.balance().get());
    }

    @Test
    void theExampleEnds() throws Exception {
        ActiveAccount.main(new String[0]);
    }

    /**
     * The account's only thread is waiting and the request it waits for is in its queue. Nothing but
     * that thread takes from the queue, so this cannot change.
     */
    private void assertHangs(CompletableFuture<?> result, long finishedBefore) throws InterruptedException {
        Await.until("the account's thread waiting with a request in its queue", () ->
                accountThread.get().getState() == Thread.State.WAITING
                        && executor.getCompletedTaskCount() == finishedBefore
                        && executor.getActiveCount() == 1 && executor.getQueue().size() == 1);
        assertFalse(result.isDone());
        assertNull(DeadlockDetector.deadlockedAmong(accountThread.get()), "no lock, so the JVM sees no deadlock");
    }

    private void keepBusy() {
        executor.execute(() -> {
            try {
                busy.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
