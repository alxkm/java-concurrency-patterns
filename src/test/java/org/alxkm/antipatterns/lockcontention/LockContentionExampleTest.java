package org.alxkm.antipatterns.lockcontention;

import org.alxkm.antipatterns.lockcontention.LockContentionExample.Catalogue;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.OneLock;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.OneReadWriteLock;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Page;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Pause;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Renderer;
import org.alxkm.testsupport.Await;
import org.alxkm.testsupport.Concurrently;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.NoSuchElementException;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What the two broken catalogues make the other callers wait for, and what all three catalogues, the fixed
 * one included, must do alike.
 * <p>
 * The renderer stops in the middle of a rendering until the test releases it, so "while a page is being
 * rendered" is a state the test is in, not a moment it has to hit.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LockContentionExampleTest {

    private final Renderer renderer = new Renderer();

    private static Stream<Arguments> quickCalls() {
        return Stream.of(
                Arguments.of("price", (Consumer<Catalogue>) catalogue -> catalogue.price("pear")),
                Arguments.of("setPrice", (Consumer<Catalogue>) catalogue -> catalogue.setPrice("pear", 7)),
                Arguments.of("page", (Consumer<Catalogue>) Catalogue::page));
    }

    @ParameterizedTest(name = "{0}() is BLOCKED by the rendering")
    @MethodSource("quickCalls")
    void oneLockKeepsEveryCallOutWhileAPageIsRendered(String name, Consumer<Catalogue> call)
            throws InterruptedException {
        Catalogue catalogue = new OneLock(renderer);
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = LockContentionExample.start("rebuild", catalogue::rebuildPage);
        pause.awaitReached();

        Thread caller = LockContentionExample.start(name, () -> call.accept(catalogue));
        Await.until(name + "() to wait for a lock the rendering thread holds", () -> {
            ThreadInfo info = infoOf(caller);
            return info != null && info.getLockOwnerId() == rebuild.threadId();
        });
        assertEquals(Thread.State.BLOCKED, caller.getState());

        pause.release();
        caller.join();
        rebuild.join();
        assertEquals(new Page(1, "pear 5"), catalogue.page());
    }

    @Test
    void underAReadLockLookupsGoOnWhileAPageIsRendered() throws InterruptedException {
        Catalogue catalogue = new OneReadWriteLock(renderer);
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = LockContentionExample.start("rebuild", catalogue::rebuildPage);
        pause.awaitReached();

        assertEquals(5, catalogue.price("pear"));
        assertSame(Page.NONE, catalogue.page());

        pause.release();
        rebuild.join();
    }

    /**
     * One price change is enough: it waits for the rendering, and from then on the lookups wait for it.
     */
    @Test
    void underAReadLockOneWaitingPriceChangeMakesEveryLookupWaitForThePage() throws InterruptedException {
        Catalogue catalogue = new OneReadWriteLock(renderer);
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = LockContentionExample.start("rebuild", catalogue::rebuildPage);
        pause.awaitReached();

        Thread writer = LockContentionExample.start("writer", () -> catalogue.setPrice("pear", 7));
        Await.until("setPrice() to wait for the lock", () -> waitsForAReadWriteLock(writer));
        AtomicLong seen = new AtomicLong();
        Thread reader = LockContentionExample.start("reader", () -> seen.set(catalogue.price("pear")));
        Await.until("price() to wait for the lock", () -> waitsForAReadWriteLock(reader));
        assertEquals(Thread.State.WAITING, reader.getState(), "not BLOCKED, which is for monitors only");
        assertNull(infoOf(reader).getLockOwnerName(), "a read lock has no owner for a thread dump to name");

        pause.release();
        reader.join();
        writer.join();
        rebuild.join();
        assertEquals(7, seen.get(), "the reader queued behind the writer, so it reads what the writer wrote");
    }

    /**
     * Renderings only read, so they share the read lock, and either may finish first.
     */
    @Test
    void underAReadLockTwoPagesCanBeRenderedAtOnce() throws InterruptedException {
        Catalogue catalogue = new OneReadWriteLock(renderer);
        catalogue.setPrice("pear", 5);
        Pause first = renderer.pauseTheNext();
        Thread one = LockContentionExample.start("one", catalogue::rebuildPage);
        first.awaitReached();
        Pause second = renderer.pauseTheNext();
        Thread two = LockContentionExample.start("two", catalogue::rebuildPage);
        second.awaitReached();

        first.release();
        second.release();
        one.join();
        two.join();
        assertEquals(new Page(1, "pear 5"), catalogue.page());
    }

    /**
     * A read lock cannot be turned into a write lock, so the page is served in a second step. The price
     * change and the whole other rebuild run in the gap between the two.
     */
    @Test
    void underAReadLockARebuildMustNotReplaceANewerPageServedInTheGap() {
        AtomicBoolean gapUsed = new AtomicBoolean();
        AtomicReference<Catalogue> self = new AtomicReference<>();
        Catalogue catalogue = new OneReadWriteLock(renderer, () -> {
            if (!gapUsed.getAndSet(true)) {
                self.get().setPrice("pear", 7);
                self.get().rebuildPage();
            }
        });
        self.set(catalogue);
        catalogue.setPrice("pear", 5);

        assertEquals(new Page(2, "pear 7"), catalogue.rebuildPage());
        assertEquals(new Page(2, "pear 7"), catalogue.page());
    }

    @Test
    void outcomeOfTellsAnAnswerFromAWait() throws InterruptedException {
        assertEquals("answered", LockContentionExample.outcomeOf(() -> { }));

        Object monitor = new Object();
        synchronized (monitor) {
            String outcome = LockContentionExample.outcomeOf(() -> {
                synchronized (monitor) {
                    monitor.notifyAll();
                }
            });
            assertEquals("BLOCKED, the lock is held by " + Thread.currentThread().getName(), outcome);
        }
    }

    private static Stream<Arguments> catalogues() {
        return Stream.of(
                catalogue("one lock", OneLock::new),
                catalogue("one read-write lock", OneReadWriteLock::new),
                catalogue("rendered without the lock", LockContentionResolution::new));
    }

    private static Arguments catalogue(String name,
                                       Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor) {
        return Arguments.of(name, constructor);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogues")
    void aPageHasThePricesOfTheRebuildNotLaterOnes(
            String name, Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor) {
        Catalogue catalogue = constructor.apply(renderer);
        catalogue.setPrice("plum", 3);
        catalogue.setPrice("pear", 4);
        catalogue.setPrice("pear", 5);
        assertSame(Page.NONE, catalogue.page(), "a price change alone renders nothing");

        Page first = catalogue.rebuildPage();
        assertEquals(new Page(3, "pear 5, plum 3"), first);

        catalogue.setPrice("pear", 7);
        assertEquals(first, catalogue.page());
        assertEquals(7, catalogue.price("pear"));
        assertEquals(new Page(4, "pear 7, plum 3"), catalogue.rebuildPage());
        assertEquals(new Page(4, "pear 7, plum 3"), catalogue.page());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogues")
    void anEmptyCatalogueHasAPageButNoPrices(
            String name, Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor) {
        Catalogue catalogue = constructor.apply(renderer);

        assertEquals(new Page(0, "nothing for sale"), catalogue.rebuildPage());
        assertEquals(new Page(0, "nothing for sale"), catalogue.page());
        assertThrows(NoSuchElementException.class, () -> catalogue.price("pear"));
        catalogue.setPrice("pear", 5);
        assertEquals(5, catalogue.price("pear"), "a failed lookup must let go of the lock");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogues")
    void aFailedRenderingKeepsTheOldPageAndLetsGoOfTheLock(
            String name, Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor)
            throws InterruptedException {
        AtomicBoolean broken = new AtomicBoolean();
        Catalogue catalogue = constructor.apply(prices -> {
            if (broken.get()) {
                throw new IllegalStateException("template not found");
            }
            return renderer.apply(prices);
        });
        catalogue.setPrice("pear", 5);
        Page before = catalogue.rebuildPage();
        broken.set(true);

        assertThrows(IllegalStateException.class, catalogue::rebuildPage);

        // From another thread: a lock this thread had failed to release would still let this thread in.
        Thread other = LockContentionExample.start("other", () -> catalogue.setPrice("pear", 7));
        other.join(SECONDS.toMillis(10));
        assertFalse(other.isAlive(), "setPrice() still waits, " + other.getState());
        assertEquals(7, catalogue.price("pear"));
        assertEquals(before, catalogue.page());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogues")
    void theRendererCannotChangeThePrices(
            String name, Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor) {
        Catalogue catalogue = constructor.apply(prices -> String.valueOf(prices.put("pear", 1L)));
        catalogue.setPrice("pear", 5);

        assertThrows(UnsupportedOperationException.class, catalogue::rebuildPage);
        assertEquals(5, catalogue.price("pear"));
    }

    /**
     * Eight threads change prices and rebuild the page, all at once. The last price change is followed by
     * a rebuild, so whatever the order, the page that stays has every change. No page is ever replaced by
     * an older one.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogues")
    void afterManyChangesAndRebuildsAtOnceTheNewestPageIsServed(
            String name, Function<Function<SortedMap<String, Long>, String>, Catalogue> constructor)
            throws InterruptedException {
        int threads = 8;
        int changes = 500;
        Catalogue catalogue = constructor.apply(renderer);
        AtomicLong next = new AtomicLong();
        AtomicReference<String> wentBack = new AtomicReference<>();

        Concurrently.run(threads, changes, () -> {
            long n = next.getAndIncrement();
            Page before = catalogue.page();
            catalogue.setPrice("product " + n % 10, n);
            Page after = catalogue.rebuildPage();
            if (after.version() <= before.version()) {
                wentBack.set("from " + before + " to " + after);
            }
        });

        assertNull(wentBack.get(), "each thread's own change should have moved the page on");
        Page served = catalogue.page();
        assertEquals(threads * changes, served.version(), "one version per price change, the last one served");
        assertEquals(served, catalogue.rebuildPage(), "the served page has the prices of now");
    }

    private static boolean waitsForAReadWriteLock(Thread thread) {
        ThreadInfo info = infoOf(thread);
        return info != null && info.getLockInfo() != null
                && info.getLockInfo().getClassName().startsWith(ReentrantReadWriteLock.class.getName());
    }

    private static ThreadInfo infoOf(Thread thread) {
        return ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
    }
}
