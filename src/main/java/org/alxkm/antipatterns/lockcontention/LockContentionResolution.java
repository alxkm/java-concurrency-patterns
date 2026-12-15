package org.alxkm.antipatterns.lockcontention;

import org.alxkm.antipatterns.lockcontention.LockContentionExample.Catalogue;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Page;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Pause;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Renderer;

import java.util.Collections;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The fix for {@link LockContentionExample}: the same lock, held only for the quick parts. A rebuild
 * copies the prices under the lock, renders the copy without it, and takes the lock again to serve the
 * page. Lookups and price changes go on while a page is being rendered.
 * <p>
 * Letting go of the lock in the middle has a price. What used to be one step is now three, and other
 * threads run in between:
 * <ul>
 *   <li>The renderer needs a copy. Given the live map it would read it while another thread writes.</li>
 *   <li>Two rebuilds can overlap, and the one that began first, with the older prices, may finish last.
 *   {@link #rebuildPageServingWhateverFinishesLast()} then puts the older page over the newer one, and
 *   there it stays until the next rebuild. {@link #rebuildPage()} remembers which version of the prices it
 *   copied and serves its page only if no newer one is there already.</li>
 *   <li>The rendering of the rebuild that lost was for nothing, and several can run at once. That is the
 *   trade: some wasted work instead of everybody waiting.</li>
 * </ul>
 * This helps when the lock is held for long. When it is held for a few instructions but by everybody all
 * the time, such as a counter, there is nothing to move out, and the way out is to share less: LongAdder
 * for a counter, a ConcurrentHashMap, which locks one bin at a time, for a map.
 */
public class LockContentionResolution implements Catalogue {
    private final Object lock = new Object();
    private final Function<SortedMap<String, Long>, String> renderer;
    private final SortedMap<String, Long> prices = new TreeMap<>();
    private long version;
    private Page page = Page.NONE;

    /**
     * @param renderer turns the prices into the text of a page; slow. Must be safe to call from several
     *                 threads at once, which a renderer called under the lock did not have to be.
     */
    public LockContentionResolution(Function<SortedMap<String, Long>, String> renderer) {
        this.renderer = renderer;
    }

    @Override
    public void setPrice(String product, long price) {
        synchronized (lock) {
            prices.put(product, price);
            version++;
        }
    }

    @Override
    public long price(String product) {
        synchronized (lock) {
            return LockContentionExample.priceIn(prices, product);
        }
    }

    @Override
    public Page page() {
        synchronized (lock) {
            return page;
        }
    }

    /**
     * {@inheritDoc}
     * If another rebuild has served a newer page in the meantime, that one stays and is returned.
     */
    @Override
    public Page rebuildPage() {
        Page rendered = render();
        synchronized (lock) {
            if (rendered.version() >= page.version()) {
                page = rendered;
            }
            return page;
        }
    }

    /**
     * Broken: serves the page it rendered without looking at what is being served by now. When two
     * rebuilds overlap and the older one finishes last, the older page replaces the newer.
     *
     * @return the page it rendered.
     */
    public Page rebuildPageServingWhateverFinishesLast() {
        Page rendered = render();
        synchronized (lock) {
            page = rendered;
            return page;
        }
    }

    private Page render() {
        SortedMap<String, Long> copy;
        long versionCopied;
        synchronized (lock) {
            copy = new TreeMap<>(prices);
            versionCopied = version;
        }
        return new Page(versionCopied, renderer.apply(Collections.unmodifiableSortedMap(copy)));
    }

    public static void main(String[] args) throws InterruptedException {
        Renderer renderer = new Renderer();
        LockContentionResolution catalogue = new LockContentionResolution(renderer);
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = LockContentionExample.start("page-rebuild", catalogue::rebuildPage);
        pause.awaitReached();
        System.out.println("While the page is rendered without the lock:");
        System.out.println("  price(pear): " + LockContentionExample.outcomeOf(() -> catalogue.price("pear")));
        System.out.println("  setPrice(pear, 7): "
                + LockContentionExample.outcomeOf(() -> catalogue.setPrice("pear", 7)));
        System.out.println("  price(pear) again: "
                + LockContentionExample.outcomeOf(() -> catalogue.price("pear")));
        pause.release();
        rebuild.join();

        System.out.println("Two rebuilds overlap, pear goes from 5 to 7 in between, the older one finishes last:");
        olderRebuildFinishesLast("serve whatever finishes last",
                LockContentionResolution::rebuildPageServingWhateverFinishesLast);
        olderRebuildFinishesLast("serve it only if nothing newer is there", LockContentionResolution::rebuildPage);
    }

    private static void olderRebuildFinishesLast(String how, Function<LockContentionResolution, Page> rebuild)
            throws InterruptedException {
        Renderer renderer = new Renderer();
        LockContentionResolution catalogue = new LockContentionResolution(renderer);
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread older = LockContentionExample.start("older rebuild", () -> rebuild.apply(catalogue));
        pause.awaitReached();
        catalogue.setPrice("pear", 7);
        rebuild.apply(catalogue);
        pause.release();
        older.join();
        System.out.println("  " + how + ": the page says " + catalogue.page().text() + ", price(pear) says "
                + catalogue.price("pear"));
    }
}
