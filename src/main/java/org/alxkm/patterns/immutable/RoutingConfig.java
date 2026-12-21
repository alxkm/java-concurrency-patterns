package org.alxkm.patterns.immutable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Where to send requests: a list of servers and a timeout, read by every request thread and replaced
 * as a whole when the configuration is reloaded.
 * <p>
 * Request threads read it with no lock, and that is safe only because nothing about it can change
 * after it is built. A record does most of that: the class is final, the fields are private and final,
 * and there are no setters. Final fields also make it safe to publish: a thread that sees the
 * reference sees what the constructor wrote (see {@code SafePublicationStressTest} for what happens to
 * fields that are not final). What a record does not do is copy what the caller passes in. The list
 * here comes from the caller, and if the record kept that list, whoever holds it could change the
 * configuration under the readers' feet. So the compact constructor:
 * <ul>
 *   <li>copies the list with {@link List#copyOf}, which gives a list nobody can change, not even the
 *   caller. {@code Collections.unmodifiableList} would not do: it is a view of the caller's list, and
 *   the caller can still change what is behind it;</li>
 *   <li>checks the copy, not the caller's list. A check on the caller's list followed by a copy leaves
 *   a moment in which another thread can change the list, and the copy then is not what was checked.</li>
 * </ul>
 * Because the list it keeps cannot be changed, {@link #servers()} can hand it out as it is. Changing the
 * configuration means building a new one ({@link #withServer}, {@link #withTimeout}); a thread that
 * holds the old one keeps a consistent view of it. Swapping the shared reference to the new one safely
 * is a separate matter: see {@code AtomicReferenceExample}.
 * <p>
 * {@link BrokenRoutingConfigs} gets the copy wrong in each of the ways above.
 *
 * @param servers the servers, at least one, none of them null; the record keeps a copy.
 * @param timeout how long to wait for a server, more than zero.
 */
public record RoutingConfig(List<String> servers, Duration timeout) {

    private static final int REFILLS = 100_000;

    /**
     * Copies the servers, then checks the copy.
     */
    public RoutingConfig {
        servers = List.copyOf(servers); // first copy: List.copyOf also refuses null servers
        if (servers.isEmpty()) {        // then check what is kept
            throw new IllegalArgumentException("no servers");
        }
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be more than zero: " + timeout);
        }
    }

    /**
     * Returns a configuration with one more server. This one does not change.
     *
     * @param server the server to add.
     * @return the new configuration.
     */
    public RoutingConfig withServer(String server) {
        List<String> more = new ArrayList<>(servers);
        more.add(server);
        return new RoutingConfig(more, timeout);
    }

    /**
     * Returns a configuration with another timeout. This one does not change.
     *
     * @param newTimeout the timeout.
     * @return the new configuration.
     */
    public RoutingConfig withTimeout(Duration newTimeout) {
        return new RoutingConfig(servers, newTimeout);
    }

    /**
     * Builds each configuration from a list that its owner goes on using, and has a request thread
     * read the configuration while the owner does.
     *
     * @param args not used.
     * @throws InterruptedException if the main thread is interrupted.
     */
    public static void main(String[] args) throws InterruptedException {
        System.out.println("The owner of the list clears it after building the configuration:");
        System.out.println("  RoutingConfig:        " + afterTheOwnerClears(RoutingConfig::serversOf));
        System.out.println("  KeepsTheCallersList:  "
                + afterTheOwnerClears(s -> new BrokenRoutingConfigs.KeepsTheCallersList(s).servers()));
        System.out.println("  WrapsTheCallersList:  "
                + afterTheOwnerClears(s -> new BrokenRoutingConfigs.WrapsTheCallersList(s).servers()));

        System.out.println("Another thread empties the list right after somebody asks whether it is empty:");
        System.out.println("  RoutingConfig:        " + emptiedAfterTheCheck(RoutingConfig::serversOf));
        System.out.println("  ChecksBeforeCopying:  "
                + emptiedAfterTheCheck(s -> new BrokenRoutingConfigs.ChecksBeforeCopying(s).servers()));

        BrokenRoutingConfigs.ArrayComponent array = new BrokenRoutingConfigs.ArrayComponent(
                new String[] {"a:8080", "b:8080"});
        array.servers()[0] = "evil:8080";
        System.out.println("A record with an array, after servers()[0] = \"evil:8080\": "
                + List.of(array.servers()));

        System.out.println("A request thread reads the servers while the owner refills its list "
                + REFILLS + " times:");
        System.out.println("  RoutingConfig:        " + readWhileTheOwnerRefills(RoutingConfig::serversOf));
        System.out.println("  KeepsTheCallersList:  " + readWhileTheOwnerRefills(
                s -> new BrokenRoutingConfigs.KeepsTheCallersList(s).servers()));
    }

    private static List<String> serversOf(List<String> servers) {
        return new RoutingConfig(servers, Duration.ofSeconds(1)).servers();
    }

    /** What a configuration reports after the list it was built from has been cleared. */
    private static String afterTheOwnerClears(Function<List<String>, List<String>> build) {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        List<String> servers = build.apply(owners);
        owners.clear();
        return "servers() = " + servers;
    }

    private static String emptiedAfterTheCheck(Function<List<String>, List<String>> build) {
        try {
            return "servers() = " + build.apply(new EmptiedAfterTheCheck(List.of("a:8080")));
        } catch (IllegalArgumentException e) {
            return "refused: " + e.getMessage();
        }
    }

    /**
     * A list that another thread empties right after somebody has asked whether it is empty. The
     * emptying is done inline here, so that the moment is always the worst one.
     */
    static final class EmptiedAfterTheCheck extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        EmptiedAfterTheCheck(List<String> servers) {
            super(servers);
        }

        @Override
        public boolean isEmpty() {
            boolean empty = super.isEmpty();
            clear(); // the other thread, at the worst moment
            return empty;
        }
    }

    private static String readWhileTheOwnerRefills(
            Function<List<String>, List<String>> build) throws InterruptedException {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        List<String> servers = build.apply(owners);
        AtomicBoolean done = new AtomicBoolean();
        Thread owner = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < REFILLS; i++) {
                owners.clear();
                owners.add("a:8080");
                owners.add("b:8080");
            }
            done.set(true);
        });
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger wrong = new AtomicInteger();
        while (!done.get()) {
            reads.incrementAndGet();
            try {
                int seen = 0;
                for (String server : servers) {
                    seen += server == null ? 0 : 1;
                }
                if (seen != 2) {
                    wrong.incrementAndGet();
                }
            } catch (ConcurrentModificationException | NoSuchElementException e) {
                failures.incrementAndGet();
            }
        }
        owner.join();
        return reads.get() + " reads, " + wrong.get() + " saw other than 2 servers, "
                + failures.get() + " threw";
    }
}
