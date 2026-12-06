package org.alxkm.antipatterns.deadlock;

import org.alxkm.antipatterns.deadlock.DeadlockResolutionExample.Account;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link DeadlockResolutionExample}. The worst timing is forced by {@code ring}, not hoped
 * for: with the payer's lock first every ring deadlocks, and the JVM reports it; with the smaller id
 * first the same ring goes through.
 * <p>
 * The timeout runs each test on a separate thread: a transfer blocked on a monitor ignores interrupts,
 * so a regression would otherwise hang the build instead of failing the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DeadlockResolutionExampleTest {

    private static Account[] accounts(int count) {
        Account[] accounts = new Account[count];
        for (int i = 0; i < count; i++) {
            accounts[i] = new Account(String.valueOf((char) ('a' + i)), 100);
        }
        return accounts;
    }

    /**
     * The failure itself, reported by the JVM: two opposite transfers, or a ring of three or five, each
     * taking the payer's lock first. If this ever returns fewer names, the example no longer shows it.
     */
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 5})
    void aRingLockingThePayerFirstDeadlocks(int size) throws InterruptedException {
        Account[] ring = accounts(size);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            expected.add(ring[i] + "-to-" + ring[(i + 1) % size]);
        }
        expected.sort(null);

        assertEquals(expected, DeadlockResolutionExample.ring(DeadlockResolutionExample::transferInArgumentOrder, ring));
    }

    /** The same rings with the same timing, smaller id first: every transfer goes through. */
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 5})
    void theSameRingGoesThroughWithTheSmallerIdFirst(int size) throws InterruptedException {
        Account[] ring = accounts(size);

        assertEquals(List.of(), DeadlockResolutionExample.ring(DeadlockResolutionExample::transfer, ring));

        // Account i pays 10 * (i + 1) to the next one, so each gains 10 except the first, which gets back
        // what the last pays.
        for (int i = 0; i < size; i++) {
            long paid = 10L * (i + 1);
            long received = i == 0 ? 10L * size : 10L * i;
            assertEquals(100 - paid + received, ring[i].balance(), ring[i] + "'s balance");
        }
    }

    /**
     * Both transfers lock the same account first, so one waits before it holds anything. That is what
     * keeps the cycle from forming.
     */
    @Test
    void theSmallerIdIsLockedFirstWhicheverAccountPays() {
        Account a = new Account("a", 100);
        Account b = new Account("b", 100);
        assertTrue(a.id() < b.id(), "ids follow creation order");
        AtomicInteger checked = new AtomicInteger();
        Runnable onlyAIsHeld = () -> {
            assertTrue(Thread.holdsLock(a.lock()));
            assertFalse(Thread.holdsLock(b.lock()));
            checked.incrementAndGet();
        };

        DeadlockResolutionExample.transfer(a, b, 10, onlyAIsHeld);
        DeadlockResolutionExample.transfer(b, a, 30, onlyAIsHeld);

        assertEquals(2, checked.get());
        assertEquals(120, a.balance());
        assertEquals(80, b.balance());
    }

    /**
     * Why the key must be unique: two accounts that share an id fall back to the order of the
     * arguments, and the two opposite transfers deadlock again.
     */
    @Test
    void accountsThatShareAnIdDeadlockAgain() throws InterruptedException {
        Account a = new Account(7, "a", 100);
        Account b = new Account(7, "b", 100);

        assertEquals(List.of("a-to-b", "b-to-a"), DeadlockResolutionExample.ring(DeadlockResolutionExample::transfer, a, b));
    }

    /** Both locks are the same monitor, taken twice by one thread: synchronized is reentrant. */
    @Test
    void aTransferToTheSameAccountChangesNothing() {
        Account a = new Account("a", 100);

        DeadlockResolutionExample.transfer(a, a, 60);

        assertEquals(100, a.balance());
    }

    @Test
    void aTransferWithoutTheMoneyFailsAndMovesNothing() {
        Account a = new Account("a", 100);
        Account b = new Account("b", 100);

        assertThrows(IllegalStateException.class, () -> DeadlockResolutionExample.transfer(a, b, 101));

        assertEquals(100, a.balance());
        assertEquals(100, b.balance());
    }

    /** Real threads, no forcing: every transfer goes through and the total stays put. */
    @Test
    void manyRandomTransfersKeepTheTotal() throws InterruptedException {
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            accounts.add(new Account("account-" + i, 40_000));
        }

        DeadlockResolutionExample.randomTransfers(accounts, 4, 10_000);

        long total = 0;
        for (Account account : accounts) {
            total += account.balance();
        }
        assertEquals(200_000, total);
    }

    /**
     * A transfer that throws is reported, not lost with its thread. Poor pays 20 and has 0, or 10 if
     * rich paid first.
     */
    @Test
    void aFailedTransferIsReported() {
        Account rich = new Account("rich", 100);
        Account poor = new Account("poor", 0);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DeadlockResolutionExample.ring(DeadlockResolutionExample::transfer, rich, poor));

        String message = failure.getCause().getMessage();
        assertTrue(message.startsWith("poor has ") && message.endsWith(", cannot pay 20"), message);
    }

    @Test
    void mainRuns() throws InterruptedException {
        DeadlockResolutionExample.main(new String[0]);
    }
}
