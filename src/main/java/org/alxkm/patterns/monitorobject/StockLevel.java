package org.alxkm.patterns.monitorobject;

/**
 * How many units of an item are left, and who wants to hear when that changes. {@link Stock} and
 * {@link NotifyingUnderTheLock} differ only in where they call the listeners.
 */
public interface StockLevel {

    /**
     * Takes units out of stock if there are enough of them.
     *
     * @param quantity how many, at least 1.
     * @return true if they were taken, false if there were not enough and nothing changed.
     */
    boolean reserve(int quantity);

    /**
     * Puts units into stock.
     *
     * @param quantity how many, at least 1.
     */
    void restock(int quantity);

    /**
     * Returns the latest change: how many units are left, and its version.
     *
     * @return the latest change, version 0 before the first one.
     */
    Change current();

    /**
     * Adds a listener that hears of every change from now on.
     *
     * @param listener the listener.
     */
    void addListener(Listener listener);

    /**
     * A change to the stock level.
     *
     * @param version counts the changes, so the change with the higher version is the newer one.
     *                Listeners can hear of changes out of order, and this is how they tell.
     * @param available how many units were left after this change.
     */
    record Change(long version, int available) {
    }

    /**
     * Hears of changes. It is code the stock level knows nothing about: it may be slow, it may take
     * locks of its own, and it may call back into the stock level.
     */
    @FunctionalInterface
    interface Listener {

        /**
         * Called after each change.
         *
         * @param change the change.
         */
        void onChange(Change change);
    }
}
