package org.alxkm.patterns.monitorobject;

/**
 * Shows the stock level, and is a monitor object too: one private lock around everything it holds.
 * <p>
 * It hears of changes as a listener, and refresh() asks the stock level directly. refresh() holds the
 * dashboard's lock while it asks, so that no change can be shown in between and then be overwritten by
 * an older count. Nothing is wrong with either method on its own. But refresh() takes the dashboard's
 * lock and then the stock level's, and a stock level that calls its listeners while it holds its own
 * lock takes them in the other order. See {@link NotifyingUnderTheLock}.
 */
public final class Dashboard implements StockLevel.Listener {
    private final Object lock = new Object();
    private final StockLevel stock;
    private int shown;
    private long shownVersion;

    /**
     * Creates a dashboard for the given stock level and starts listening to it.
     *
     * @param stock the stock level to show.
     * @return the dashboard.
     */
    public static Dashboard of(StockLevel stock) {
        Dashboard dashboard = new Dashboard(stock);
        stock.addListener(dashboard); // here, not in the constructor: no listener sees a half-built object
        return dashboard;
    }

    private Dashboard(StockLevel stock) {
        this.stock = stock;
    }

    @Override
    public void onChange(StockLevel.Change change) {
        synchronized (lock) {
            show(change);
        }
    }

    /**
     * Asks the stock level for the latest change and shows it.
     *
     * @return the count shown.
     */
    public int refresh() {
        synchronized (lock) {
            show(stock.current()); // the stock level's lock, taken while holding this one
            return shown;
        }
    }

    private void show(StockLevel.Change change) {
        if (change.version() > shownVersion) { // an older change that arrives late is dropped
            shownVersion = change.version();
            shown = change.available();
        }
    }

    /**
     * Returns the count on show.
     *
     * @return the count.
     */
    public int shown() {
        synchronized (lock) {
            return shown;
        }
    }
}
