package org.alxkm.patterns.reactor;

import org.alxkm.testsupport.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One thread serves every connection, so what matters is what can stop that thread, what happens to the
 * connections when it stops, and that the trouble of one connection stays with that connection.
 * <p>
 * Whatever reaches the uncaught exception handler of a reactor thread is kept in {@code reported}, and every
 * test ends by checking that nothing did, or just the one bug it put there itself.
 */
@Timeout(value = 30, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReactorTest {

    private final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final List<Throwable> reported = new CopyOnWriteArrayList<>();
    private final List<Socket> clients = new ArrayList<>();
    private List<Throwable> expectedReports = List.of();
    private Reactor reactor;
    private Thread reactorThread;

    @AfterEach
    void stopTheReactor() throws IOException, InterruptedException {
        for (Socket client : clients) {
            client.close();
        }
        if (reactor != null) {
            reactor.stop();
        }
        if (reactorThread != null) {
            reactorThread.join(SECONDS.toMillis(5));
            assertFalse(reactorThread.isAlive(), "stop() should let the dispatch loop return");
        }
        assertEquals(expectedReports, reported);
    }

    /**
     * Verifies the full dispatch path: the reactor accepts a connection, registers it for reads and
     * hands the bytes that arrive to its handler.
     * <p>
     * Asserting only that {@link Socket#isConnected()} returns true would prove nothing, because the
     * OS completes the TCP handshake from the listen backlog whether or not the reactor ever calls
     * accept().
     */
    @Test
    void dispatchesReceivedDataToTheHandler() throws Exception {
        start((channel, data) -> received.add(text(data)));
        Socket client = connect();

        send(client, "ping");
        assertEquals("ping", nextReceived());
        send(client, "again");
        assertEquals("again", nextReceived(), "the connection stays registered");
    }

    /**
     * A reactor serves many connections from its single thread; none of them gets a thread of its
     * own, and none of them starves the others.
     */
    @Test
    void servesMultipleConnectionsFromOneThread() throws Exception {
        Set<Thread> threads = ConcurrentHashMap.newKeySet();
        start((channel, data) -> {
            threads.add(Thread.currentThread());
            received.add(text(data));
        });
        Set<String> seen = ConcurrentHashMap.newKeySet();
        for (String name : List.of("a", "b", "c", "d", "e")) {
            send(connect(), name);
        }
        for (int i = 0; i < 5; i++) {
            seen.add(nextReceived());
        }

        assertEquals(Set.of("a", "b", "c", "d", "e"), seen);
        assertEquals(Set.of(reactorThread), threads);
    }

    @Test
    void theHandlerGetsBytesNotMessages() throws Exception {
        List<Integer> sizes = new CopyOnWriteArrayList<>();
        start((channel, data) -> {
            sizes.add(data.remaining());
            received.add(text(data));
        });
        Socket client = connect();
        String message = "0123456789".repeat(300);

        send(client, message);
        StringBuilder all = new StringBuilder();
        while (all.length() < message.length()) {
            all.append(nextReceived());
        }

        assertEquals(message, all.toString());
        assertTrue(sizes.size() >= 3, "3000 bytes do not fit into fewer than 3 reads, got " + sizes);
        assertTrue(sizes.stream().allMatch(size -> size > 0 && size <= Reactor.READ_BUFFER_SIZE), sizes.toString());
    }

    @Test
    void aHandlerThatWaitsHoldsUpEveryOtherConnection() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        start((channel, data) -> {
            String text = text(data);
            received.add(text);
            if (text.equals("slow")) {
                await(release);
            }
        });
        Socket slow = connect();
        Socket other = connect();

        send(slow, "slow");
        assertEquals("slow", nextReceived());
        send(other, "quick");
        assertNull(received.poll(200, TimeUnit.MILLISECONDS), "the only thread is waiting in the handler");
        release.countDown();
        assertEquals("quick", nextReceived());
    }

    @Test
    void aBugInTheHandlerCostsOneConnectionAndIsReported() throws Exception {
        IllegalStateException bug = new IllegalStateException("bug");
        expectedReports = List.of(bug);
        start((channel, data) -> {
            String text = text(data);
            if (text.equals("bad")) {
                throw bug;
            }
            received.add(text);
        });
        Socket bad = connect();
        Socket good = connect();

        send(bad, "bad");
        assertEquals(-1, bad.getInputStream().read(), "the reactor should have closed the connection");
        send(good, "good");
        assertEquals("good", nextReceived());
        send(connect(), "new");
        assertEquals("new", nextReceived(), "new connections are still accepted");
    }

    @Test
    void aHandlerThatGivesUpOnAConnectionCostsOneConnection() throws Exception {
        start((channel, data) -> {
            String text = text(data);
            if (text.equals("bad")) {
                throw new IOException("protocol error");
            }
            received.add(text);
        });
        Socket bad = connect();
        Socket good = connect();

        send(bad, "bad");
        assertEquals(-1, bad.getInputStream().read(), "the reactor should have closed the connection");
        send(good, "good");
        assertEquals("good", nextReceived());
    }

    @Test
    void theReactorClosesAConnectionTheClientHasClosed() throws Exception {
        Map<String, SocketChannel> channels = new ConcurrentHashMap<>();
        start((channel, data) -> {
            String text = text(data);
            channels.put(text, channel);
            received.add(text);
        });
        Socket leaving = connect();
        Socket staying = connect();
        send(leaving, "leaving");
        nextReceived();
        send(staying, "staying");
        nextReceived();

        leaving.close();

        Await.until("the reactor to close its side", () -> !channels.get("leaving").isOpen());
        assertTrue(channels.get("staying").isOpen());
        send(staying, "still here");
        assertEquals("still here", nextReceived());
    }

    /**
     * While the reactor is held in the first call, data arrives on the two other connections, so it finds
     * both ready at once. The handler of the first one closes both.
     */
    @Test
    void aHandlerMayCloseAConnectionThatIsReadyToo() throws Exception {
        List<SocketChannel> others = new CopyOnWriteArrayList<>();
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch held = new CountDownLatch(1);
        start((channel, data) -> {
            String text = text(data);
            switch (text) {
                case "register" -> others.add(channel);
                case "hold" -> {
                    holding.countDown();
                    await(held);
                }
                case "close both" -> {
                    for (SocketChannel other : others) {
                        other.close();
                    }
                }
                default -> { }
            }
            received.add(text);
        });
        Socket one = connect();
        Socket two = connect();
        Socket holder = connect();
        send(one, "register");
        nextReceived();
        send(two, "register");
        nextReceived();

        send(holder, "hold");
        await(holding);
        send(one, "close both");
        send(two, "close both");
        held.countDown();

        assertEquals("hold", nextReceived());
        assertEquals("close both", nextReceived());
        send(holder, "fine");
        assertEquals("fine", nextReceived(), "the second call must not come, nor the reactor die");
    }

    /**
     * The order that used to kill the reactor: it has several connections ready, is in the handler of one of
     * them, and another thread stops it. Closing the selector there and then emptied the set of keys the
     * loop was going through.
     */
    @Test
    void stopLetsTheHandlerFinishAndDispatchesNothingMore() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch inTheHandler = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        start((channel, data) -> {
            String text = text(data);
            if (text.equals("hold")) {
                holding.countDown();
                await(held);
            } else if (text.startsWith("ready")) {
                inTheHandler.countDown();
                await(stopped);
            }
            received.add(text);
        });
        List<Socket> ready = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Socket client = connect();
            send(client, "hello");
            nextReceived();
            ready.add(client);
        }
        send(connect(), "hold");
        await(holding);
        for (Socket client : ready) {
            send(client, "ready");
        }
        held.countDown();
        assertEquals("hold", nextReceived());
        await(inTheHandler);

        reactor.stop();
        assertTrue(reactorThread.isAlive(), "stop() does not wait for the handler");
        stopped.countDown();
        reactorThread.join();

        assertEquals("ready", received.poll());
        assertNull(received.poll(), "four more were ready, but the reactor was told to stop");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"stop()", "interrupt()", "stop() from the handler"})
    void whenItEndsTheConnectionsAndThePortAreClosed(String how) throws Exception {
        start((channel, data) -> {
            String text = text(data);
            if (text.equals("stop")) {
                reactor.stop();
            }
            received.add(text);
        });
        Socket one = connect();
        Socket two = connect();
        send(one, "one");
        nextReceived();
        send(two, "two");
        nextReceived();
        int port = reactor.getPort();

        switch (how) {
            case "stop()" -> reactor.stop();
            case "interrupt()" -> reactorThread.interrupt();
            default -> send(one, "stop");
        }
        reactorThread.join();

        assertEquals(-1, one.getInputStream().read(), "a client should see that the server is gone");
        assertEquals(-1, two.getInputStream().read(), "a client should see that the server is gone");
        assertNobodyListensOn(port);
    }

    @Test
    void aReactorStoppedBeforeItRanClosesThePortAndDoesNotRun() throws Exception {
        reactor = new Reactor(0, (channel, data) -> { });
        int port = reactor.getPort();

        reactor.stop();
        assertNobodyListensOn(port);

        reactor.run();
        reactor.stop();
    }

    @Test
    void aSecondRunIsRefusedAndTheFirstGoesOn() throws Exception {
        start((channel, data) -> received.add(text(data)));
        send(connect(), "first");
        nextReceived();

        assertThrows(IllegalStateException.class, reactor::run);

        send(connect(), "second");
        assertEquals("second", nextReceived());
    }

    /**
     * Clients come, write and leave while the reactor is being stopped. Whatever it is doing at that moment,
     * its thread returns and does not die.
     */
    @Test
    void itCanBeStoppedAtAnyMoment() throws Exception {
        for (int round = 0; round < 200; round++) {
            start((channel, data) -> { });
            List<Socket> sockets = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Socket socket = new Socket("localhost", reactor.getPort());
                socket.getOutputStream().write('a');
                sockets.add(socket);
            }
            for (Socket socket : sockets) {
                socket.close();
            }
            reactor.stop();
            reactorThread.join(SECONDS.toMillis(5));
            assertFalse(reactorThread.isAlive(), "round " + round);
        }
    }

    @Test
    void mainRuns() throws Exception {
        Reactor.main(new String[0]);
    }

    private void start(EventHandler handler) throws IOException {
        // Port 0 lets the OS pick a free port, so the test cannot collide with a busy one.
        reactor = new Reactor(0, handler);
        reactorThread = Thread.ofPlatform().name("reactor").daemon()
                .uncaughtExceptionHandler((thread, error) -> reported.add(error))
                .start(reactor);
    }

    private Socket connect() throws IOException {
        Socket client = new Socket();
        clients.add(client);
        client.connect(new InetSocketAddress("localhost", reactor.getPort()), 5_000);
        client.setSoTimeout(5_000);
        return client;
    }

    private static void send(Socket client, String text) throws IOException {
        client.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(ByteBuffer data) {
        return StandardCharsets.UTF_8.decode(data).toString();
    }

    private String nextReceived() throws InterruptedException {
        String next = received.poll(5, SECONDS);
        assertTrue(next != null, "the handler was not called, reported so far: " + reported);
        return next;
    }

    private static void assertNobodyListensOn(int port) {
        assertThrows(ConnectException.class, () -> new Socket("localhost", port).close());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, SECONDS), "gave up waiting for the other thread");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
