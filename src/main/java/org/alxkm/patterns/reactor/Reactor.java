package org.alxkm.patterns.reactor;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Serves many connections from one thread.
 * <p>
 * The thread waits in {@link Selector#select()} until something is ready, and then deals with whatever
 * that is: a new connection is accepted and registered for reading, and bytes that arrived are read and
 * passed to an {@link EventHandler}. No connection has a thread of its own, and no call waits for one
 * particular connection.
 * <p>
 * One thread for everything means three things have to be right:
 * <ul>
 *   <li><b>Only that thread touches the selector's keys.</b> They are not thread-safe. Closing the selector
 *   from another thread empties the very set of keys the loop is going through, and the loop dies of a
 *   ConcurrentModificationException, not every time but now and then. So {@link #stop()} closes nothing.
 *   It leaves a note and wakes the thread, and the thread closes everything on its way out.</li>
 *   <li><b>One connection must not bring down the others.</b> If the handler throws, its connection is
 *   closed and the loop goes on. An exception that is a bug in the handler is reported to the thread's
 *   uncaught exception handler, as if the thread had died of it, so that it does not go unnoticed.</li>
 *   <li><b>The handler must not wait.</b> While it does, nobody else is served.</li>
 * </ul>
 * Closing a selector does not close the channels registered with it. Unless the reactor closes each of
 * them, the clients stay connected to a server that will never read from them again.
 */
public class Reactor implements Runnable {
    static final int READ_BUFFER_SIZE = 1024;

    private final Selector selector;
    private final ServerSocketChannel serverSocketChannel;
    private final EventHandler handler;

    /**
     * Set by whoever is going to close the channels: the thread in run(), or stop() if run() never began.
     */
    private final AtomicBoolean owned = new AtomicBoolean();
    private volatile boolean stopped;

    /**
     * Constructs a new Reactor listening on the specified port.
     *
     * @param port    The port to bind the server socket channel to. Pass {@code 0} to let the OS
     *                choose a free port, then read it back with {@link #getPort()}.
     * @param handler The handler invoked for data arriving on any accepted connection.
     * @throws IOException If an I/O error occurs while opening or configuring the channels.
     */
    public Reactor(int port, EventHandler handler) throws IOException {
        this.handler = handler;
        this.selector = Selector.open();
        this.serverSocketChannel = ServerSocketChannel.open();
        this.serverSocketChannel.bind(new InetSocketAddress(port));
        this.serverSocketChannel.configureBlocking(false);
        this.serverSocketChannel.register(selector, SelectionKey.OP_ACCEPT);
    }

    /**
     * Returns the port this reactor is actually listening on, which matters when it was constructed
     * with port {@code 0}.
     *
     * @return the bound local port.
     */
    public int getPort() {
        return serverSocketChannel.socket().getLocalPort();
    }

    /**
     * Serves connections until {@link #stop()} is called or the thread is interrupted, then closes them
     * all, and the port too. Give it a thread of its own. Returns at once if the reactor was stopped
     * before it began.
     *
     * @throws IllegalStateException if it has been run before.
     * @throws UncheckedIOException  if waiting for events or accepting a connection fails. No new
     *                               connection could come in after that, and a reactor that ends is easier
     *                               to notice than one that has gone deaf.
     */
    @Override
    public void run() {
        if (!owned.compareAndSet(false, true)) {
            if (stopped) {
                return;
            }
            throw new IllegalStateException("a reactor runs only once");
        }
        try {
            while (isRunning()) {
                selector.select();
                dispatchReadyKeys();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Reactor loop failed", e);
        } finally {
            closeEverything();
        }
    }

    private boolean isRunning() {
        return !stopped && !Thread.currentThread().isInterrupted();
    }

    private void dispatchReadyKeys() throws IOException {
        Iterator<SelectionKey> readyKeys = selector.selectedKeys().iterator();
        while (isRunning() && readyKeys.hasNext()) {
            SelectionKey key = readyKeys.next();
            readyKeys.remove();
            // Each channel is registered for one thing only, so the channel tells what is ready. Asking the
            // key, isReadable() and the like, throws if a handler has closed the channel in the meantime,
            // and isValid() first does not help when another thread closes it between the two calls.
            // Reading from a closed channel is just an IOException.
            if (key.channel() == serverSocketChannel) {
                acceptConnection();
            } else {
                serve((SocketChannel) key.channel());
            }
        }
    }

    /**
     * Accepts a pending connection and registers it for read readiness.
     * <p>
     * Registering the accepted channel is what keeps the connection alive in the reactor. Dropping
     * the returned channel here would leak the socket and mean the connection is never served.
     */
    private void acceptConnection() throws IOException {
        SocketChannel client = serverSocketChannel.accept();
        if (client == null) {
            return;
        }
        try {
            client.configureBlocking(false);
            client.register(selector, SelectionKey.OP_READ);
        } catch (IOException e) {
            // This one connection is no good. The port is fine, and so is everybody else.
            closeQuietly(client);
        }
    }

    /**
     * Reads what has arrived on one connection and passes it to the handler. Whatever goes wrong here
     * costs this connection and no other.
     */
    private void serve(SocketChannel client) {
        try {
            readFrom(client);
        } catch (IOException e) {
            // The other side is gone, or the handler gave up on it. That is everyday life for a server.
            closeQuietly(client);
        } catch (RuntimeException e) {
            // A bug in the handler. It must not stop the others from being served, nor go unnoticed.
            closeQuietly(client);
            Thread thread = Thread.currentThread();
            thread.getUncaughtExceptionHandler().uncaughtException(thread, e);
        }
    }

    private void readFrom(SocketChannel client) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(READ_BUFFER_SIZE);
        int read = client.read(buffer);
        if (read < 0) {
            // End of stream: the other side closed the connection. Closing it here cancels its key too.
            client.close();
        } else if (read > 0) {
            buffer.flip();
            handler.onRead(client, buffer);
        }
    }

    /**
     * Asks the reactor to stop and returns without waiting for it. The thread in {@link #run()} finishes
     * the handler call it is in, if any, dispatches nothing more, closes every connection and the port, and
     * returns; join it to know that this has happened. If the reactor was never run, this closes the port.
     * May be called from any thread, a handler included, and more than once.
     */
    public void stop() {
        stopped = true;
        if (owned.compareAndSet(false, true)) {
            closeEverything();
        } else {
            selector.wakeup();
        }
    }

    /**
     * Called once, by the only thread that still uses the selector.
     */
    private void closeEverything() {
        for (SelectionKey key : selector.keys()) {
            closeQuietly(key.channel());
        }
        closeQuietly(selector);
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing useful left to do for something we are already discarding.
        }
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        Reactor reactor = new Reactor(0, (channel, data) -> {
            String text = StandardCharsets.UTF_8.decode(data).toString();
            if (text.startsWith("bad")) {
                throw new IllegalArgumentException("cannot handle \"" + text + "\"");
            }
            String answer = text + ", says the thread " + Thread.currentThread().getName();
            channel.write(ByteBuffer.wrap(answer.getBytes(StandardCharsets.UTF_8)));
        });
        Thread thread = Thread.ofPlatform().name("reactor")
                .uncaughtExceptionHandler((t, e) -> System.out.println("  reported: " + e))
                .start(reactor);
        try (Socket anna = new Socket("localhost", reactor.getPort());
             Socket ben = new Socket("localhost", reactor.getPort())) {
            System.out.println("Two connections, one thread:");
            System.out.println("  anna: " + ask(anna, "hello"));
            System.out.println("  ben: " + ask(ben, "hi"));
            System.out.println("The handler throws on ben's next message:");
            System.out.println("  ben: " + ask(ben, "bad request"));
            System.out.println("  anna: " + ask(anna, "still there?"));

            reactor.stop();
            thread.join();
            System.out.println("After stop(): the thread is " + thread.getState() + ", anna: " + answerTo(anna));
        } finally {
            reactor.stop();
        }
    }

    private static String ask(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        return answerTo(socket);
    }

    private static String answerTo(Socket socket) throws IOException {
        byte[] answer = new byte[READ_BUFFER_SIZE];
        int length = socket.getInputStream().read(answer);
        return length < 0 ? "(connection closed)" : new String(answer, 0, length, StandardCharsets.UTF_8);
    }
}
