package org.alxkm.antipatterns.lockcontention;

import org.alxkm.antipatterns.lockcontention.LockContentionExample.Page;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Pause;
import org.alxkm.antipatterns.lockcontention.LockContentionExample.Renderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The fixed catalogue while a page is being rendered, and what can go wrong once the lock is let go in the
 * middle. What it has in common with the broken ones is tested in {@link LockContentionExampleTest}.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LockContentionResolutionTest {

    private final Renderer renderer = new Renderer();
    private final LockContentionResolution catalogue = new LockContentionResolution(renderer);

    /**
     * Called from this thread. If any of them waited for the rendering, the test would never release it.
     */
    @Test
    void everyCallAnswersWhileAPageIsRendered() throws InterruptedException {
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        Thread rebuild = LockContentionExample.start("rebuild", catalogue::rebuildPage);
        pause.awaitReached();

        assertEquals(5, catalogue.price("pear"));
        catalogue.setPrice("pear", 7);
        assertEquals(7, catalogue.price("pear"));
        assertSame(Page.NONE, catalogue.page());
        assertEquals(new Page(2, "pear 7"), catalogue.rebuildPage(), "another page, rendered at the same time");

        pause.release();
        rebuild.join();
    }

    /**
     * The renderer reads the prices only after the change, so it would see 7 in anything but a copy.
     */
    @Test
    void aPriceChangedDuringTheRenderingIsNotOnThePage() throws InterruptedException {
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        AtomicReference<Page> returned = new AtomicReference<>();
        Thread rebuild = LockContentionExample.start("rebuild", () -> returned.set(catalogue.rebuildPage()));
        pause.awaitReached();
        catalogue.setPrice("pear", 7);
        catalogue.setPrice("plum", 3);
        pause.release();
        rebuild.join();

        assertEquals(new Page(1, "pear 5"), returned.get());
        assertEquals(new Page(1, "pear 5"), catalogue.page());
        assertEquals(new Page(3, "pear 7, plum 3"), catalogue.rebuildPage());
    }

    @Test
    void anOlderRebuildThatFinishesLastLeavesTheNewerPage() throws InterruptedException {
        Page returned = olderRebuildFinishesLast(LockContentionResolution::rebuildPage);

        assertEquals(new Page(2, "pear 7"), catalogue.page());
        assertEquals(new Page(2, "pear 7"), returned, "the older rebuild returns the page that is served");
    }

    @Test
    void servingWhateverFinishesLastPutsTheOlderPageBack() throws InterruptedException {
        Page returned = olderRebuildFinishesLast(LockContentionResolution::rebuildPageServingWhateverFinishesLast);

        assertEquals(new Page(1, "pear 5"), catalogue.page());
        assertEquals(new Page(1, "pear 5"), returned);
        assertEquals(7, catalogue.price("pear"), "the page now contradicts the price");
    }

    /**
     * Starts a rebuild with pear at 5, and while it renders sets pear to 7 and rebuilds again.
     *
     * @return what the older rebuild returned.
     */
    private Page olderRebuildFinishesLast(Function<LockContentionResolution, Page> rebuild)
            throws InterruptedException {
        catalogue.setPrice("pear", 5);
        Pause pause = renderer.pauseTheNext();
        AtomicReference<Page> returned = new AtomicReference<>();
        Thread older = LockContentionExample.start("older", () -> returned.set(rebuild.apply(catalogue)));
        pause.awaitReached();

        catalogue.setPrice("pear", 7);
        assertEquals(new Page(2, "pear 7"), rebuild.apply(catalogue));
        assertEquals(new Page(2, "pear 7"), catalogue.page());

        pause.release();
        older.join();
        return returned.get();
    }
}
