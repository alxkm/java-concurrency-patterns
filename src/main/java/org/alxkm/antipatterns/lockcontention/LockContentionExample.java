package org.alxkm.antipatterns.lockcontention;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.Collections;
import java.util.NoSuchElementException;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Lock contention: slow work done while holding a lock that quick calls need too.
 * <p>
 * A shop keeps its prices and a page made from them. Looking up a price takes no time at all, rendering
 * the page takes a while. Both are guarded by the same lock, so for as long as a page is being rendered
 * nobody can look up a price. It is not the lock that is slow, it is what is done while holding it, and
 * a different kind of lock does not change that:
 * <ul>
 *   <li>{@link OneLock} renders inside synchronized. Every other call is BLOCKED until the page is
 *   ready.</li>
 *   <li>{@link OneReadWriteLock} renders under the read lock, since rendering only reads. Lookups do go
 *   on during a rendering, until somebody changes a price. The change waits for the rendering to end, and
 *   new readers queue behind a waiting writer, so from then on every lookup waits for the page
 *   again.</li>
 * </ul>
 * The difference shows in a thread dump as well. A thread waiting for a monitor is BLOCKED, and the dump
 * names the thread that holds it. A thread waiting for a read-write lock is WAITING, and while the lock
 * is held by readers there is no owner to name.
 * <p>
 * {@link LockContentionResolution} renders without holding the lock.
 */
public final class LockContentionExample {

    private LockContentionExample() {
    }

    /**
     * A rendered page.
     *
     * @param version how many price changes had been made when its prices were read. The higher one of
     *                two pages is the newer one.
     * @param text    what it says.
     */
    public record Page(long version, String text) {
        /**
         * Served until the first page is rendered.
         */
        public static final Page NONE = new Page(0, "");
    }

    /**
     * Prices, and a page made from them. Changing a price does not change the page; that takes a
     * {@link #rebuildPage()}.
     */
    public interface Catalogue {
        /**
         * @param product the product to price, new or known.
         * @param price   its price from now on.
         */
        void setPrice(String product, long price);

        /**
         * @param product the product to look up.
         * @return its price now.
         * @throws NoSuchElementException if it was never given one.
         */
        long price(String product);

        /**
         * @return the page being served, {@link Page#NONE} before the first one.
         */
        Page page();

        /**
         * Renders the page from the prices of now, which takes a while, and serves it.
         *
         * @return the page being served afterwards. It has every price that was set before this call.
         */
        Page rebuildPage();
    }

    /**
     * Broken: renders the page while holding the one lock everything needs.
     */
    public static final class OneLock implements Catalogue {
        private final Function<SortedMap<String, Long>, String> renderer;
        private final SortedMap<String, Long> prices = new TreeMap<>();
        private long version;
        private Page page = Page.NONE;

        /**
         * @param renderer turns the prices into the text of a page; slow.
         */
        public OneLock(Function<SortedMap<String, Long>, String> renderer) {
            this.renderer = renderer;
        }

        @Override
        public synchronized void setPrice(String product, long price) {
            prices.put(product, price);
            version++;
        }

        @Override
        public synchronized long price(String product) {
            return priceIn(prices, product);
        }

        @Override
        public synchronized Page page() {
            return page;
        }

        @Override
        public synchronized Page rebuildPage() {
            page = new Page(version, renderer.apply(Collections.unmodifiableSortedMap(prices)));
            return page;
        }
    }

    /**
     * Still broken: renders the page while holding the read lock. Lookups share the lock with the
     * rendering until a price change queues for it, and then wait behind that change.
     */
    public static final class OneReadWriteLock implements Catalogue {
        private final ReadWriteLock lock = new ReentrantReadWriteLock();
        private final Function<SortedMap<String, Long>, String> renderer;
        private final Runnable betweenTheTwoLocks;
        private final SortedMap<String, Long> prices = new TreeMap<>();
        private long version;
        private Page page = Page.NONE;

        /**
         * @param renderer turns the prices into the text of a page; slow.
         */
        public OneReadWriteLock(Function<SortedMap<String, Long>, String> renderer) {
            this(renderer, () -> { });
        }

        /**
         * @param betweenTheTwoLocks runs inside every rebuild, after the read lock is let go and before the
         *                           write lock is taken. Lets a test rebuild the page at that point.
         */
        OneReadWriteLock(Function<SortedMap<String, Long>, String> renderer, Runnable betweenTheTwoLocks) {
            this.renderer = renderer;
            this.betweenTheTwoLocks = betweenTheTwoLocks;
        }

        @Override
        public void setPrice(String product, long price) {
            lock.writeLock().lock();
            try {
                prices.put(product, price);
                version++;
            } finally {
                lock.writeLock().unlock();
            }
        }

        @Override
        public long price(String product) {
            lock.readLock().lock();
            try {
                return priceIn(prices, product);
            } finally {
                lock.readLock().unlock();
            }
        }

        @Override
        public Page page() {
            lock.readLock().lock();
            try {
                return page;
            } finally {
                lock.readLock().unlock();
            }
        }

        /**
         * Serving the page is a write, and a thread holding the read lock cannot take the write lock: it
         * would wait for itself. So the read lock goes first, and in the gap another rebuild may serve a
         * newer page, which this one must not replace. All the care {@link LockContentionResolution}
         * takes, and the lookups wait anyway.
         */
        @Override
        public Page rebuildPage() {
            Page rendered;
            lock.readLock().lock();
            try {
                rendered = new Page(version, renderer.apply(Collections.unmodifiableSortedMap(prices)));
            } finally {
                lock.readLock().unlock();
            }
            betweenTheTwoLocks.run();
            lock.writeLock().lock();
            try {
                if (rendered.version() >= page.version()) {
                    page = rendered;
                }
                return page;
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    static long priceIn(SortedMap<String, Long> prices, String product) {
        Long price = prices.get(product);
        if (price == null) {
            throw new NoSuchElementException("no price for " + product);
        }
        return price;
    }

    /**
     * Renders "pear 5, plum 3". A rendering can be stopped halfway, to stand for a slow one.
     */
    static final class Renderer implements Function<SortedMap<String, Long>, String> {
        private final AtomicReference<Pause> next = new AtomicReference<>();

        /**
         * @return stops the next rendering before it reads a single price, until released.
         */
        Pause pauseTheNext() {
            Pause pause = new Pause();
            next.set(pause);
            return pause;
        }

        @Override
        public String apply(SortedMap<String, Long> prices) {
            Pause pause = next.getAndSet(null);
            if (pause != null) {
                pause.stopHere();
            }
            if (prices.isEmpty()) {
                return "nothing for sale";
            }
            return prices.entrySet().stream()
                    .map(entry -> entry.getKey() + " " + entry.getValue())
                    .collect(Collectors.joining(", "));
        }
    }

    /**
     * Holds one rendering until released.
     */
    static final class Pause {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitReached() {
            await(reached, "a rendering to begin");
        }

        void release() {
            released.countDown();
        }

        private void stopHere() {
            reached.countDown();
            await(released, "the rendering to be released");
        }

        private static void await(CountDownLatch latch, String what) {
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("gave up waiting for " + what);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + what, e);
            }
        }
    }

    static Thread start(String name, Runnable task) {
        return Thread.ofPlatform().name(name).daemon().start(task);
    }

    /**
     * Makes the call in a thread of its own and gives it a moment to come back.
     *
     * @param call what to call.
     * @return that it answered, or what its thread is waiting for.
     * @throws InterruptedException if interrupted while waiting for the call.
     */
    static String outcomeOf(Runnable call) throws InterruptedException {
        Thread caller = start("caller", call);
        caller.join(200);
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(caller.threadId());
        if (info == null) {
            return "answered";
        }
        String owner = info.getLockOwnerName();
        return info.getThreadState() + ", the lock is held by "
                + (owner == null ? "somebody the JVM cannot name" : owner);
    }

    public static void main(String[] args) throws InterruptedException {
        Renderer renderer = new Renderer();
        Catalogue oneLock = new OneLock(renderer);
        oneLock.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = start("page-rebuild", oneLock::rebuildPage);
        pause.awaitReached();
        System.out.println("While the page is rendered inside synchronized:");
        System.out.println("  price(pear): " + outcomeOf(() -> oneLock.price("pear")));
        pause.release();
        rebuild.join();

        Catalogue readWriteLock = new OneReadWriteLock(renderer);
        readWriteLock.setPrice("pear", 5);
        pause = renderer.pauseTheNext();
        rebuild = start("page-rebuild", readWriteLock::rebuildPage);
        pause.awaitReached();
        System.out.println("While the page is rendered under a read lock:");
        System.out.println("  price(pear): " + outcomeOf(() -> readWriteLock.price("pear")));
        System.out.println("  setPrice(pear, 7): " + outcomeOf(() -> readWriteLock.setPrice("pear", 7)));
        System.out.println("  price(pear) again: " + outcomeOf(() -> readWriteLock.price("pear"))
                + "  <- only reads, but queues behind the change");
        pause.release();
        rebuild.join();
    }
}
