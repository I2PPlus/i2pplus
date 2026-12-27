/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;

/**
 * <p>HTTP client runner that filters response headers to enforce the
 * "Connection: close" header, ensuring browsers treat the connection as non-persistent,
 * even if the server doesn't comply.
 * <p>This class is internal and not part of a stable public API.
 * <p>Implements proper resource cleanup, supports optional keep-alive for both I2P and browser sockets,
 * and uses background threading for non-blocking socket closure when appropriate.
 * <p><b>Thread Safety:</b> This class is not thread-safe. It is expected to be used by a single connection thread.
 */
public class I2PTunnelHTTPClientRunner extends I2PTunnelRunner {
    /** <p>Time allowed for closing a socket. */
    private static final int CLOSE_SOCKET_TIMEOUT = 5000;
    /** <p>Delay before closing a socket. */
    private static final int SOCKET_CLOSE_DELAY = 100;

    /** <p>The stream writing the HTTP response. */
    private HTTPResponseOutputStream _hout;
    /** <p>True for a HEAD request. */
    private final boolean _isHead;

    /**
     * <p>Constructs a new HTTP client runner.
     *
     * @param s local socket (browser side)
     * @param i2ps connected I2P socket
     * @param slock synchronization lock for shared resources
     * @param initialI2PData initial data to send over I2P
     * @param sockList list of active I2P sockets
     * @param onFail callback for failure events
     * @param allowKeepAliveI2P if true, optionally keep I2P socket alive after response
     * @param allowKeepAliveSocket if true, optionally keep browser socket alive after response
     * @param isHead true if responding to an HTTP HEAD request (no body expected)
     * @throws IllegalArgumentException if keep-alive I2P is requested but browser socket keep-alive is disabled
     */
    public I2PTunnelHTTPClientRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                                     List<I2PSocket> sockList, FailCallback onFail,
                                     boolean allowKeepAliveI2P, boolean allowKeepAliveSocket,
                                     boolean isHead) {
        super(s, i2ps, slock, initialI2PData, null, sockList, onFail, allowKeepAliveI2P, allowKeepAliveSocket);
        if (allowKeepAliveI2P && !allowKeepAliveSocket)
            throw new IllegalArgumentException("Cannot keep I2P alive if browser socket is not kept alive");
        _isHead = isHead;
    }

    /**
     * <p>{@inheritDoc}
     * <p>True here: an HTTP request/response strictly precedes its response,
     * so a peer that never sends the first byte must be torn down by the
     * initial-response deadline instead of hanging the runner forever (read
     * timeouts are disabled for HTTP tunnels and the body stall timeout is
     * only armed after the first byte).
     *
     * @since 0.9.71+
     */
    @Override
    protected boolean trackInitialResponseDeadline() { return true; }

    /**
     * <p>
     * Returns a filtered HTTP response OutputStream that enforces the "Connection: close" header.
     * Should be called only once per instance.
     *
     * @return an output stream wrapping the socket's output stream that filters HTTP headers
     * @throws IllegalStateException if called more than once
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected OutputStream getSocketOut() throws IOException {
        if (_hout != null)
            throw new IllegalStateException("getSocketOut called multiple times");
        final OutputStream raw = super.getSocketOut();
        _hout = new HTTPResponseOutputStream(raw, super.getKeepAliveI2P(), super.getKeepAliveSocket(), _isHead, this);
        return _hout;
    }

    /**
     * <p>Should we keep the local browser socket open when done?
     * Checks the HTTPResponseOutputStream's keep-alive decision based on actual response headers.
     * @since 0.9.62
     */
    @Override
    boolean getKeepAliveSocket() {
        return _hout != null && _hout.getKeepAliveOut() && super.getKeepAliveSocket();
    }

    /**
     * <p>Should we keep the I2P socket open when done?
     * Checks the HTTPResponseOutputStream's keep-alive decision based on actual response headers.
     * @since 0.9.62
     */
    @Override
    boolean getKeepAliveI2P() {
        return _hout != null && _hout.getKeepAliveIn() && super.getKeepAliveI2P();
    }

    /**
     * <p>The reason code behind the response's keep-alive decision, so the client
     * can tell a reuse it never offered from one the response gave up.
     *
     * @return one of the {@link HTTPResponseOutputStream} {@code KEEPALIVE_*} codes,
     *         or {@link HTTPResponseOutputStream#KEEPALIVE_KEPT} when there is no
     *         response stream to ask
     * @since 0.9.72+
     */
    int getKeepAliveDropReason() {
        return _hout != null ? _hout.getKeepAliveDropReason() : HTTPResponseOutputStream.KEEPALIVE_KEPT;
    }

    /**
     * <p>The words for that reason, for the row the client writes naming the
     * destination whose connection was not reused.
     *
     * @return non-null prose naming what gave up the reuse
     * @since 0.9.72+
     */
    String keepAliveDropWords() {
        return _hout != null ? _hout.keepAliveDropWords() :
               "Nothing gave up the persistent connection";
    }

    /**
     * <p>Body-delivery progress from the HTTP response stream, for Range resume.
     *
     * @return progress snapshot, or null if the response stream is not up yet
     * @since 0.9.71+
     */
    @Override
    protected BodyProgress getBodyProgress() {
        if (_hout == null) {return null;}
        return new BodyProgress(_hout.getBodyReceived(), _hout.getDataExpected(),
                                _hout.getHeaderWritten(), _hout.canRangeResume());
    }

    /**
     * <p>Put the response stream into mid-body resume mode (swallow next headers).
     *
     * @since 0.9.71+
     */
    @Override
    protected void prepareBodyResume() {
        if (_hout != null) {_hout.prepareBodyResume();}
    }

    /**
     * <p>Whether the last body-resume attempt failed with a transient status
     * (408/502/503/504) rather than a real stall.  Observed once, then cleared
     * so the next attempt starts fresh.
     *
     * @return true if the last resume aborted with a transient status
     * @since 0.9.71+
     */
    @Override
    protected boolean wasTransientResumeFailure() {
        if (_hout == null || !_hout.isTransientResumeFailure()) {return false;}
        _hout.clearTransientResumeFailure();
        return true;
    }

    /**
     * <p>Peek at the latched transient-failure flag without clearing it — used
     * by the forwarder finally-block to keep the browser stream open while
     * the non-Range fallback is still pending.
     *
     * @return true if a transient status aborted the last resume attempt
     * @since 0.9.71+
     */
    @Override
    protected boolean hasTransientResumeFailure() {
        return _hout != null && _hout.isTransientResumeFailure();
    }

    /**
     * <p>Helper method to close resources quietly.
     *
     * @param resource may be null
     */
    private static void closeQuietly(AutoCloseable resource) {
        if (resource != null) {
            try {resource.close();}
            catch (Exception ignored) { /* ignored */ }
        }
    }

    /**
     * <p>Closes all streams and sockets, respecting keep-alive settings.
     * Optionally closes I2P socket in a background thread if keep-alive is enabled on the browser socket.
     */
    @Override
    protected void close(OutputStream out, InputStream in, OutputStream i2pout, InputStream i2pin,
                         Socket s, I2PSocket i2ps, Thread t1, Thread t2) throws InterruptedException {

        final boolean keepaliveSocket = getKeepAliveSocket();
        final boolean keepaliveI2P = getKeepAliveI2P();
        final boolean threadI2PClose = keepaliveSocket && !keepaliveI2P && i2pout != null && !i2ps.isClosed();

        if (_log.shouldDebug()) {
            _log.debug("Closing the HTTP client tunnel runner -> Keep the I2P session: " + keepaliveI2P
                       + "\n* Keep the local socket: " + keepaliveSocket + " * Close in a thread: " + threadI2PClose);
        }

        // Close I2P resources in background if needed
        if (threadI2PClose) {
            I2PSocketCloser closer = new I2PSocketCloser(i2pin, i2pout, i2ps);
            // Prefer this connection's own tunnel runner pool so a close task
            // never queues behind another dest's saturated pool.
            Executor exec = getRunnerExecutor();
            if (exec == null) {
                TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
                if (tcg != null) {exec = tcg.getClientExecutor();}
            }
            if (exec != null) {
                try {
                    exec.execute(closer);
                } catch (RejectedExecutionException e) {
                    if (_log.shouldWarn()) {
                        _log.warn("The executor refused the socket closer task -> Closing on its own thread" +
                                  Log.errorWords(e));
                    }
                    closer.start();
                }
            } else {
                closer.start();
            }
        } else {
            if (!keepaliveI2P) closeQuietly(i2pin);
            try {
                flushOrCloseI2POut(i2pout, keepaliveI2P);
            } catch (IOException ignored) { /* ignored */ }
        }

        // Close local socket resources
        if (!keepaliveSocket) {closeQuietly(in);}

        try {
            if (keepaliveSocket) {out.flush();}
            else {
                if (_hout != null) {_hout.flush();} // Ensure all buffered data is written before closing
                closeQuietly(out);
            }
        } catch (IOException ignored) { /* ignored */ }

        // Final close of I2P socket and browser socket if not kept alive
        if (!threadI2PClose && !keepaliveI2P) {closeQuietly(i2ps);}

        if (!keepaliveSocket) {closeQuietly(s);}

        // Wait for upstream thread to finish
        if (t1 != null) {
            t1.join(CLOSE_SOCKET_TIMEOUT);
            if (t1.isAlive() && _log.shouldWarn()) {
                _log.warn("Upstream thread did not finish within timeout");
            }
        }
    }

    /**
     * <p>Flushes or closes the socket output.
     *
     * @param i2pout the socket output to flush
     * @param keepaliveI2P true to keep the socket open
     * @throws IOException if the flushing fails
     */
    private static void flushOrCloseI2POut(OutputStream i2pout, boolean keepaliveI2P) throws IOException {
        if (keepaliveI2P) {
            if (i2pout != null) {i2pout.flush();}
        } else {
            closeQuietly(i2pout);
        }
    }

    /**
     * <p>Background thread to close I2P socket without blocking the main thread.
     */
    private class I2PSocketCloser extends I2PAppThread {
        /** <p>The socket input to drain. */
        private final InputStream in;
        /** <p>The socket output to close. */
        private final OutputStream out;
        /** <p>The socket to close. */
        private final I2PSocket s;

        /**
         * <p>Closes one client socket in the background.
         *
         * @param i2pin the socket input to drain
         * @param i2pout the socket output to close
         * @param i2ps the socket to close
         */
        public I2PSocketCloser(InputStream i2pin, OutputStream i2pout, I2PSocket i2ps) {
            this.in = i2pin;
            this.out = i2pout;
            this.s = i2ps;
            setName("SocketCloser");
            setDaemon(true);
        }

        @Override
        public void run() {
            closeQuietly(in);
            closeQuietly(out);
            closeQuietly(s);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(SOCKET_CLOSE_DELAY));
        }
    }
}
