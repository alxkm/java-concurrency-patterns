package org.alxkm.patterns.collections;

import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one call on a CopyOnWriteArrayList promises, and what goes wrong between two.
 * <p>
 * The tests do not wait for another thread to hit the gap: the list they pass in runs the other thread's
 * change itself, right after the first of the two calls.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CopyOnWriteArrayListExampleTest {

    private final InterruptedList servers = new InterruptedList("a", "b", "c");
    private final CopyOnWriteArrayListExample pool = new CopyOnWriteArrayListExample(servers, 0);
    private final List<String> told = new ArrayList<>();

    @Test
    void serversTakeTurns() {
        assertEquals(List.of("a", "b", "c", "a"), List.of(pool.next(), pool.next(), pool.next(), pool.next()));
    }

    @Test
    void turnsGoOnAfterTheCounterOverflows() {
        CopyOnWriteArrayListExample old = new CopyOnWriteArrayListExample(servers, Integer.MAX_VALUE);

        assertEquals("b", old.next()); // 2^31 - 1 is 1 modulo 3
        assertEquals("b", old.next()); // -2^31 is 1 modulo 3
        assertEquals("c", old.next());
    }

    @Test
    void anEmptyListHasNoNext() {
        CopyOnWriteArrayListExample empty = new CopyOnWriteArrayListExample(List.of());

        assertThrows(IllegalStateException.class, empty::next);
        assertThrows(IllegalStateException.class, empty::nextInTwoCalls);
    }

    @Test
    void aServerIsAddedOnceAndRemovedOnce() {
        assertTrue(pool.add("d"));
        assertFalse(pool.add("d"));
        assertEquals(List.of("a", "b", "c", "d"), servers);
        assertTrue(pool.remove("d"));
        assertFalse(pool.remove("d"));
    }

    @Test
    void sizeThenGetFailsWhenAServerIsRemovedInBetween() {
        CopyOnWriteArrayListExample atTheLast = new CopyOnWriteArrayListExample(servers, 2);
        servers.afterFirstCall = () -> servers.remove("a");

        assertThrows(IndexOutOfBoundsException.class, atTheLast::nextInTwoCalls);
    }

    @Test
    void oneCopyIsNotAffectedByARemoval() {
        CopyOnWriteArrayListExample atTheLast = new CopyOnWriteArrayListExample(servers, 2);
        servers.afterFirstCall = () -> servers.remove("a");

        assertEquals("c", atTheLast.next());
        assertEquals(List.of("b", "c"), servers, "the removal did happen in the middle");
    }

    @Test
    void aWalkVisitsTheServersThatWereThereWhenItBegan() {
        pool.tellAll(server -> {
            told.add(server);
            pool.remove("a");
            pool.remove("c");
            pool.add("d");
        });

        assertEquals(List.of("a", "b", "c"), told, "c is told although it is gone, d is not told");
        assertEquals(List.of("b", "d"), servers);
    }

    @Test
    void aWalkByIndexStepsOverAServer() {
        pool.tellAllByIndex(server -> {
            told.add(server);
            pool.remove("a");
        });

        assertEquals(List.of("a", "c"), told, "b was there all the time and was not told");
    }

    @Test
    void aSlowCheckHoldsUpNobody() throws InterruptedException {
        pool.removeFailing(server -> {
            if ("b".equals(server)) {
                assertTrue(joined(Thread.ofPlatform().start(() -> pool.add("d"))));
            }
            return !"a".equals(server);
        });

        assertEquals(List.of("a", "d"), servers, "d came after the walk began and was not checked");
    }

    @Test
    void aSlowCheckInRemoveIfHoldsUpChangesButNotReaders() throws InterruptedException {
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        Thread checker = Thread.ofPlatform().daemon().start(() -> pool.removeFailingUnderTheLock(server -> {
            checking.countDown();
            await(answer);
            return "b".equals(server);
        }));
        await(checking);
        Thread adder = Thread.ofPlatform().daemon().start(() -> pool.add("d"));

        Await.until("the adder blocked on the list's lock", () -> adder.getState() == Thread.State.BLOCKED);
        assertEquals("a", pool.next());
        answer.countDown();

        assertTrue(joined(checker));
        assertTrue(joined(adder));
        assertEquals(List.of("a", "c", "d"), servers);
    }

    @Test
    void clearThenAddAllShowsReadersAnEmptyList() {
        List<List<String>> seen = new ArrayList<>();
        servers.afterFirstCall = () -> seen.add(List.copyOf(servers));

        pool.replaceByClearing(List.of("c", "d"));

        assertEquals(List.of(List.of()), seen);
        assertEquals(List.of("c", "d"), servers);
    }

    @Test
    void addingBeforeRemovingShowsReadersBoth() {
        List<List<String>> seen = new ArrayList<>();
        servers.afterFirstCall = () -> seen.add(List.copyOf(servers));

        pool.replaceWith(List.of("c", "d"));

        assertEquals(List.of(List.of("a", "b", "c", "d")), seen);
        assertEquals(List.of("c", "d"), servers);
    }

    @Test
    void twoReplacementsDoNotRemoveWhatTheOtherAdded() throws InterruptedException {
        CountDownLatch halfway = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        servers.afterFirstCall = () -> {
            halfway.countDown();
            await(goOn);
        };
        Thread first = Thread.ofPlatform().daemon().start(() -> pool.replaceWith(List.of("x")));
        await(halfway);
        Thread second = Thread.ofPlatform().daemon().start(() -> pool.replaceWith(List.of("y")));
        // Without the lock the second one is over by now, and the first then removes its y.
        Await.until("the second replacement waiting or over", () -> second.getState() == Thread.State.BLOCKED
                || second.getState() == Thread.State.TERMINATED);
        goOn.countDown();

        assertTrue(joined(first));
        assertTrue(joined(second));
        assertEquals(List.of("y"), servers);
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        CopyOnWriteArrayListExample.main(new String[0]);
    }

    private static boolean joined(Thread thread) {
        try {
            return thread.join(Duration.ofSeconds(10));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Runs a change once, right after the first of the calls that the pool makes. */
    private static final class InterruptedList extends CopyOnWriteArrayList<String> {
        private static final long serialVersionUID = 1L;
        private transient volatile Runnable afterFirstCall;

        InterruptedList(String... servers) {
            super(servers);
        }

        private <T> T then(T result) {
            Runnable change = afterFirstCall;
            afterFirstCall = null;
            if (change != null) {
                change.run();
            }
            return result;
        }

        @Override
        public int size() {
            return then(super.size());
        }

        @Override
        public <T> T[] toArray(T[] a) {
            return then(super.toArray(a));
        }

        @Override
        public void clear() {
            super.clear();
            then(null);
        }

        @Override
        public int addAllAbsent(Collection<? extends String> c) {
            return then(super.addAllAbsent(c));
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            return then(super.retainAll(c));
        }
    }
}
