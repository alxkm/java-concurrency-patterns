package org.alxkm.patterns.reactor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;

/**
 * Handles the application-level work for one readiness event dispatched by a {@link Reactor}.
 * <p>
 * Splitting this out is the point of the Reactor pattern: the reactor owns demultiplexing (which
 * channel is ready?) and the handler owns interpretation (what do those bytes mean?). Keep
 * implementations short and non-blocking: they run on the reactor thread, so a slow handler stalls
 * every other connection.
 */
@FunctionalInterface
public interface EventHandler {

    /**
     * Called when bytes have been read from a connection.
     * <p>
     * These are bytes, not messages. One message may come in several calls, and one call may bring the end
     * of one message and the beginning of the next. A handler that needs whole messages has to keep the
     * unfinished part of each connection until the rest arrives.
     *
     * @param channel the connection the data arrived on, still registered with the reactor. It is
     *                non-blocking, so a write() may send only part of the buffer.
     * @param data    a buffer positioned at 0 and limited to the bytes just read.
     * @throws IOException if handling the data fails; the reactor closes the connection in response. It
     *                     does the same for a RuntimeException, and reports that one to the thread's
     *                     uncaught exception handler.
     */
    void onRead(SocketChannel channel, ByteBuffer data) throws IOException;
}
