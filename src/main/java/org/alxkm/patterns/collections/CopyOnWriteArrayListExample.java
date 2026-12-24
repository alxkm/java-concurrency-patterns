package org.alxkm.patterns.collections;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The servers a client may call, in a CopyOnWriteArrayList: read on every call, changed now and then.
 * <p>
 * Every change copies the array and puts the copy in place of the old one, so an array never changes once
 * readers can see it, and reading takes no lock. What follows from that is one rule: <b>each call on the
 * list looks at the array of that moment, and two calls may look at two different arrays</b>.
 * <ul>
 *   <li>size() and then get(i) is two calls. If a server is removed in between, get() throws
 *   ({@link #nextInTwoCalls}). {@link #next} takes one copy and works on that.</li>
 *   <li>A for-each loop is one call to iterator(), so it walks one array to the end. It cannot fail or
 *   skip a server, but it still visits one that was removed a moment ago ({@link #tellAll}). A loop over
 *   indexes makes new calls at every step, and skips a server when an earlier one is removed
 *   ({@link #tellAllByIndex}).</li>
 *   <li>clear() and then addAll() is two changes, and in between readers see an empty list
 *   ({@link #replaceByClearing}). {@link #replaceWith} adds first and removes afterwards.</li>
 * </ul>
 * Reading takes no lock, but changing does, and removeIf() runs its predicate while holding it. A slow
 * predicate holds up every other change ({@link #removeFailingUnderTheLock}).
 * <p>
 * If the servers only ever change all at once, a volatile field with an immutable List is simpler.
 */
public final class CopyOnWriteArrayListExample {
    private static final int PICKS = 1_000_000;

    private final CopyOnWriteArrayList<String> servers;
    private final AtomicInteger turn;

    /**
     * Starts with the given servers.
     *
     * @param servers the servers, in the order they take turns.
     */
    public CopyOnWriteArrayListExample(Collection<String> servers) {
        this(new CopyOnWriteArrayList<>(servers), 0);
    }

    /** Lets a test pass a list that does something between two calls, and start at any turn. */
    CopyOnWriteArrayListExample(CopyOnWriteArrayList<String> servers, int firstTurn) {
        this.servers = servers;
        this.turn = new AtomicInteger(firstTurn);
    }

    /**
     * Adds a server unless it is there already. The check and the change are one call.
     *
     * @param server the server to add.
     * @return true if it was added.
     */
    public boolean add(String server) {
        return servers.addIfAbsent(server);
    }

    /**
     * Removes a server.
     *
     * @param server the server to remove.
     * @return true if it was there.
     */
    public boolean remove(String server) {
        return servers.remove(server);
    }

    /**
     * Picks the server whose turn it is. The size and the server come from the same copy.
     *
     * @return the server to call.
     * @throws IllegalStateException if there are no servers.
     */
    public String next() {
        String[] now = servers.toArray(new String[0]);
        if (now.length == 0) {
            throw new IllegalStateException("no servers");
        }
        // floorMod, because the counter becomes negative after Integer.MAX_VALUE calls.
        return now[Math.floorMod(turn.getAndIncrement(), now.length)];
    }

    /**
     * BROKEN: asks for the size and then for the server. A server removed in between can leave the index
     * past the end.
     *
     * @return the server to call.
     * @throws IndexOutOfBoundsException if the list became too short after its size was read.
     */
    public String nextInTwoCalls() {
        int size = servers.size();
        if (size == 0) {
            throw new IllegalStateException("no servers");
        }
        return servers.get(Math.floorMod(turn.getAndIncrement(), size));
    }

    /**
     * Tells every server that was there when the walk began, whatever is added or removed meanwhile.
     *
     * @param message what to do with each server.
     */
    public void tellAll(Consumer<String> message) {
        for (String server : servers) {
            message.accept(server);
        }
    }

    /**
     * BROKEN: walks by index. When a server at or before the index is removed, the rest move down by one
     * and the walk steps over one of them. It can also run past the end, like {@link #nextInTwoCalls}.
     *
     * @param message what to do with each server.
     */
    public void tellAllByIndex(Consumer<String> message) {
        for (int i = 0; i < servers.size(); i++) { // NOPMD ForLoopCanBeForeach: the index is the bug shown
            message.accept(servers.get(i));
        }
    }

    /**
     * Checks every server with no lock held, then removes the failing ones in one change. The answer may
     * be out of date by then: a server that recovered during the walk is removed all the same.
     *
     * @param fails the check, which may be slow.
     */
    public void removeFailing(Predicate<String> fails) {
        List<String> failing = new ArrayList<>();
        for (String server : servers) {
            if (fails.test(server)) {
                failing.add(server);
            }
        }
        servers.removeAll(failing);
    }

    /**
     * SLOW: removeIf() holds the list's lock while it runs the check, so nobody can add or remove a server
     * until every check is done. Reading goes on. It is the right call when the check is quick.
     *
     * @param fails the check.
     */
    public void removeFailingUnderTheLock(Predicate<String> fails) {
        servers.removeIf(fails);
    }

    /**
     * Replaces the servers without ever leaving the list empty: for a moment readers see the old and the
     * new ones together. One replacement at a time, or each of two could remove what the other has added.
     *
     * @param replacement the servers to have from now on.
     */
    public void replaceWith(Collection<String> replacement) {
        List<String> wanted = List.copyOf(replacement);
        synchronized (this) {
            servers.addAllAbsent(wanted);
            servers.retainAll(wanted);
        }
    }

    /**
     * BROKEN: empties the list and then fills it. A reader in between finds no servers at all, and a lock
     * around the two would not help, because readers do not take it.
     *
     * @param replacement the servers to have from now on.
     */
    public void replaceByClearing(Collection<String> replacement) {
        servers.clear();
        servers.addAll(replacement);
    }

    /**
     * Picks servers while another thread changes the list, and counts the picks that fail.
     *
     * @param args not used.
     * @throws InterruptedException if interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        CopyOnWriteArrayListExample pool = new CopyOnWriteArrayListExample(List.of("a", "b"));
        Runnable removeAndAdd = () -> {
            pool.remove("b");
            pool.add("b");
        };
        System.out.println("Failed picks out of " + PICKS + " while another thread");
        System.out.println("  removes and adds a server, size() then get(): " + failures(pool::nextInTwoCalls, removeAndAdd));
        System.out.println("  removes and adds a server, one copy:          " + failures(pool::next, removeAndAdd));
        System.out.println("  replaces all, clear() then addAll():          "
                + failures(pool::next, () -> pool.replaceByClearing(List.of("c", "d"))));
        System.out.println("  replaces all, adding before removing:         "
                + failures(pool::next, () -> {
                    pool.replaceWith(List.of("a", "b"));
                    pool.replaceWith(List.of("c", "d"));
                }));

        CopyOnWriteArrayListExample walked = new CopyOnWriteArrayListExample(List.of("a", "b", "c"));
        List<String> told = new ArrayList<>();
        walked.tellAllByIndex(server -> {
            told.add(server);
            walked.remove("a");
        });
        System.out.println("Told by index while a is removed: " + told);
    }

    private static int failures(Supplier<String> pick, Runnable change) throws InterruptedException {
        AtomicBoolean done = new AtomicBoolean();
        Thread changer = Thread.ofPlatform().start(() -> {
            while (!done.get()) {
                change.run();
            }
        });
        int failures = 0;
        for (int i = 0; i < PICKS; i++) {
            try {
                pick.get();
            } catch (IndexOutOfBoundsException | IllegalStateException e) {
                failures++;
            }
        }
        done.set(true);
        changer.join();
        return failures;
    }
}
