package org.alxkm.patterns.immutable;

import org.alxkm.patterns.immutable.RoutingConfig.EmptiedAfterTheCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a configuration that is read with no lock has to keep to itself, and the four ways the broken
 * ones in {@link BrokenRoutingConfigs} let it out.
 * <p>
 * The other thread that changes a list is played inline, at the worst moment, so every test but one
 * gives the same result on every run. The one that uses a real second thread checks what must hold
 * whatever the timing.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RoutingConfigTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void changesToTheCallersListLaterDoNotShow() {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        RoutingConfig config = new RoutingConfig(owners, SECOND);

        owners.clear();
        owners.add("evil:8080");

        assertEquals(List.of("a:8080", "b:8080"), config.servers());
    }

    @Test
    void theServersCannotBeChangedThroughTheAccessor() {
        RoutingConfig config = new RoutingConfig(List.of("a:8080"), SECOND);

        assertThrows(UnsupportedOperationException.class, () -> config.servers().add("evil:8080"));
        assertThrows(UnsupportedOperationException.class, () -> config.servers().set(0, "evil:8080"));
        assertThrows(UnsupportedOperationException.class, () -> config.servers().clear());
        assertEquals(List.of("a:8080"), config.servers());
    }

    @Test
    void refusesNoServersANullServerAndATimeoutThatIsNotPositive() {
        List<String> withNull = new ArrayList<>();
        withNull.add(null);

        assertThrows(IllegalArgumentException.class, () -> new RoutingConfig(List.of(), SECOND));
        assertThrows(NullPointerException.class, () -> new RoutingConfig(withNull, SECOND));
        assertEquals("timeout", assertThrows(NullPointerException.class,
                () -> new RoutingConfig(List.of("a:8080"), null)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new RoutingConfig(List.of("a:8080"), Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new RoutingConfig(List.of("a:8080"), Duration.ofMillis(-1)));
    }

    @Test
    void aListEmptiedRightAfterTheCheckIsRefusedBecauseTheCopyIsWhatIsChecked() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new RoutingConfig(new EmptiedAfterTheCheck(List.of("a:8080")), SECOND));

        assertEquals("no servers", refused.getMessage());
    }

    @Test
    void withServerAndWithTimeoutBuildNewConfigurationsAndLeaveThisOneAsItWas() {
        Duration threeSeconds = Duration.ofSeconds(3);
        RoutingConfig config = new RoutingConfig(List.of("a:8080"), threeSeconds);

        RoutingConfig more = config.withServer("b:8080");
        RoutingConfig slower = config.withTimeout(Duration.ofSeconds(5));

        assertEquals(List.of("a:8080", "b:8080"), more.servers());
        assertEquals(threeSeconds, more.timeout());
        assertEquals(List.of("a:8080"), slower.servers());
        assertEquals(Duration.ofSeconds(5), slower.timeout());
        assertEquals(new RoutingConfig(List.of("a:8080"), threeSeconds), config);
    }

    @Test
    void configurationsWithTheSameServersAreEqualWhateverListTheyWereBuiltFrom() {
        RoutingConfig fromArrayList = new RoutingConfig(new ArrayList<>(List.of("a:8080", "b:8080")), SECOND);
        RoutingConfig fromLinkedList = new RoutingConfig(new LinkedList<>(List.of("a:8080", "b:8080")), SECOND);

        assertEquals(fromArrayList, fromLinkedList);
        assertEquals(fromArrayList.hashCode(), fromLinkedList.hashCode());
    }

    /**
     * The owner refills its list in another thread for as long as this thread reads. Whatever the
     * timing, every read sees the two servers the configuration was built with, and none throws.
     */
    @Test
    void aReaderSeesTheSameServersWhileTheOwnerRefillsItsList() throws InterruptedException {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        RoutingConfig config = new RoutingConfig(owners, SECOND);
        AtomicBoolean stop = new AtomicBoolean();
        Thread owner = Thread.ofPlatform().start(() -> {
            while (!stop.get()) {
                owners.clear();
                owners.add("evil:8080");
            }
        });
        try {
            for (int i = 0; i < 100_000; i++) {
                List<String> seen = new ArrayList<>();
                for (String server : config.servers()) {
                    seen.add(server);
                }
                assertEquals(List.of("a:8080", "b:8080"), seen);
            }
        } finally {
            stop.set(true);
            owner.join();
        }
    }

    @Test
    void keepingTheCallersListLetsTheCallerTakeEveryServerAway() {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        BrokenRoutingConfigs.KeepsTheCallersList config = new BrokenRoutingConfigs.KeepsTheCallersList(owners);

        owners.clear();

        assertTrue(config.servers().isEmpty(), "the constructor refused this, and here it is");
        assertThrows(IllegalArgumentException.class, () -> new BrokenRoutingConfigs.KeepsTheCallersList(owners));
    }

    @Test
    void keepingTheCallersListBreaksAReaderInTheMiddleOfItsLoop() {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        BrokenRoutingConfigs.KeepsTheCallersList config = new BrokenRoutingConfigs.KeepsTheCallersList(owners);

        Iterator<String> reader = config.servers().iterator();
        assertEquals("a:8080", reader.next());
        owners.add("c:8080"); // the owner, between two steps of a request thread

        assertThrows(ConcurrentModificationException.class, reader::next);
    }

    @Test
    void keepingTheCallersListLetsAnyReaderChangeIt() {
        BrokenRoutingConfigs.KeepsTheCallersList config =
                new BrokenRoutingConfigs.KeepsTheCallersList(new ArrayList<>(List.of("a:8080")));

        config.servers().set(0, "evil:8080");

        assertEquals(List.of("evil:8080"), config.servers());
    }

    @Test
    void anUnmodifiableViewRefusesChangesButShowsTheCallersOnes() {
        List<String> owners = new ArrayList<>(List.of("a:8080", "b:8080"));
        BrokenRoutingConfigs.WrapsTheCallersList config = new BrokenRoutingConfigs.WrapsTheCallersList(owners);

        assertThrows(UnsupportedOperationException.class, () -> config.servers().add("evil:8080"));
        owners.set(0, "evil:8080");
        owners.remove(1);

        assertEquals(List.of("evil:8080"), config.servers());
    }

    @Test
    void checkingBeforeCopyingKeepsWhatTheOtherThreadLeft() {
        BrokenRoutingConfigs.ChecksBeforeCopying config =
                new BrokenRoutingConfigs.ChecksBeforeCopying(new EmptiedAfterTheCheck(List.of("a:8080")));

        assertTrue(config.servers().isEmpty(), "the check passed, then the list was emptied, then copied");
    }

    @Test
    void aRecordKeepsTheArrayItWasGivenAndHandsItOut() {
        String[] owners = {"a:8080", "b:8080"};
        BrokenRoutingConfigs.ArrayComponent config = new BrokenRoutingConfigs.ArrayComponent(owners);

        owners[1] = "evil:8080";
        config.servers()[0] = "evil:8080";

        assertArrayEquals(new String[] {"evil:8080", "evil:8080"}, config.servers());
        assertNotEquals(new BrokenRoutingConfigs.ArrayComponent(new String[] {"a:8080"}),
                new BrokenRoutingConfigs.ArrayComponent(new String[] {"a:8080"}),
                "a record compares arrays by identity");
    }

    @Test
    void theExampleEnds() throws InterruptedException {
        RoutingConfig.main(new String[0]);
    }
}
