package org.alxkm.patterns.monitorobject;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The same stock level as {@link Stock}, but it calls its listeners while it still holds its lock.
 * <p>
 * It looks the safer of the two: every listener hears of the changes in the order they were made,
 * since the next change has to wait for the lock. But each listener now runs with the lock held. A
 * {@link Dashboard} whose refresh() holds its own lock and asks for the count closes a cycle: this
 * class holds its lock and waits for the dashboard's, the dashboard holds its own and waits for this
 * one. And while a slow listener runs, every caller waits, including one that only reads the count.
 */
public final class NotifyingUnderTheLock implements StockLevel {
    private final Object lock = new Object();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private Change current;

    /**
     * Creates a stock level.
     *
     * @param initial how many units there are to start with, at least 0.
     */
    public NotifyingUnderTheLock(int initial) {
        if (initial < 0) {
            throw new IllegalArgumentException("initial stock below zero: " + initial);
        }
        this.current = new Change(0, initial);
    }

    @Override
    public boolean reserve(int quantity) {
        Stock.requirePositive(quantity);
        synchronized (lock) {
            if (quantity > current.available()) {
                return false;
            }
            current = new Change(current.version() + 1, current.available() - quantity);
            tell(current); // BROKEN: the listeners run with this lock held
            return true;
        }
    }

    @Override
    public void restock(int quantity) {
        Stock.requirePositive(quantity);
        synchronized (lock) {
            current = new Change(current.version() + 1, current.available() + quantity);
            tell(current); // BROKEN: the listeners run with this lock held
        }
    }

    @Override
    public Change current() {
        synchronized (lock) {
            return current;
        }
    }

    @Override
    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    private void tell(Change change) {
        for (Listener listener : listeners) {
            listener.onChange(change);
        }
    }
}
