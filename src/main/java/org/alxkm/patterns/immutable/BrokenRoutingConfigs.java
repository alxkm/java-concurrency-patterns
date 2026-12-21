package org.alxkm.patterns.immutable;

import java.util.Collections;
import java.util.List;

/**
 * Four configurations that look immutable, with final fields and no setters, and that whoever holds
 * the right reference can still change under the threads that read them with no lock.
 * <p>
 * Each one checks in its constructor that there is at least one server, as {@link RoutingConfig}
 * does, and each one can end up with none.
 */
public final class BrokenRoutingConfigs { // NOPMD MissingStaticMethodInNonInstantiatableClass: holds the four

    private BrokenRoutingConfigs() {
    }

    /**
     * Keeps the list it was given. The field is final, but final only means the field keeps pointing
     * at the same list: the caller still holds that list and can change it. Clearing it leaves a
     * configuration with no servers, which the constructor refused, and a request thread iterating the
     * list while the caller changes it gets a ConcurrentModificationException, or worse, a wrong answer.
     * Anybody can also change it through {@link #servers()}.
     */
    public static final class KeepsTheCallersList {
        private final List<String> servers;

        /**
         * Checks the list and keeps it.
         *
         * @param servers the servers, at least one.
         */
        public KeepsTheCallersList(List<String> servers) {
            if (servers.isEmpty()) {
                throw new IllegalArgumentException("no servers");
            }
            this.servers = servers; // BROKEN: the caller's list, which the caller can go on changing
        }

        /**
         * Returns the servers.
         *
         * @return the list the constructor was given.
         */
        public List<String> servers() {
            return servers;
        }
    }

    /**
     * Keeps an unmodifiable view of the list it was given. It looks right: add() on what
     * {@link #servers()} returns throws UnsupportedOperationException. But a view is not a copy. The
     * caller's list is still behind it, the caller can still change that list, and every change shows
     * through.
     */
    public static final class WrapsTheCallersList {
        private final List<String> servers;

        /**
         * Checks the list and keeps a view of it.
         *
         * @param servers the servers, at least one.
         */
        public WrapsTheCallersList(List<String> servers) {
            if (servers.isEmpty()) {
                throw new IllegalArgumentException("no servers");
            }
            this.servers = Collections.unmodifiableList(servers); // BROKEN: a view, not a copy
        }

        /**
         * Returns the servers.
         *
         * @return a view that cannot be changed through, of a list that can.
         */
        public List<String> servers() {
            return servers;
        }
    }

    /**
     * Copies the list, but checks the caller's list first and copies it after. Between the two, another
     * thread that holds the list can empty it: the check passed on a list with servers and the copy has
     * none. Copy first and check the copy, and nothing another thread does can get in between.
     */
    public static final class ChecksBeforeCopying {
        private final List<String> servers;

        /**
         * Checks the list, then keeps a copy.
         *
         * @param servers the servers, at least one.
         */
        public ChecksBeforeCopying(List<String> servers) {
            if (servers.isEmpty()) { // BROKEN: checks a list that can still change
                throw new IllegalArgumentException("no servers");
            }
            this.servers = List.copyOf(servers);
        }

        /**
         * Returns the servers.
         *
         * @return the copy, which may not be what was checked.
         */
        public List<String> servers() {
            return servers;
        }
    }

    /**
     * A record with an array. A record copies nothing: it keeps the array it was given and its accessor
     * returns that same array, so anybody who has either can write into it. Its equals() compares arrays
     * by identity too, so two records with the same servers are not equal.
     *
     * @param servers the servers, at least one.
     */
    public record ArrayComponent(String[] servers) {

        /**
         * Checks the array and keeps it.
         */
        public ArrayComponent {
            if (servers.length == 0) {
                throw new IllegalArgumentException("no servers");
            }
        }
    }
}
