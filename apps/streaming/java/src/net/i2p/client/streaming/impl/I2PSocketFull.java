package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Destination;
import net.i2p.util.Log;

/**
 * <p>Bridge between the full streaming lib and the I2PSocket API.
 */
class I2PSocketFull implements I2PSocket {
    /** <p>Logger for this class. */
    private final Log log;
    /** <p>The connection the socket is full on, if any. */
    private volatile Connection _connection;
    /** <p>The remote end of the connection. */
    private final Destination _remotePeer;
    /** <p>The local end of the connection. */
    private final Destination _localPeer;
    /** <p>True once the event has been consumed. */
    private final AtomicBoolean _closed = new AtomicBoolean();

    /**
     * <p>Bridge between a connection and the I2PSocket API.
     * @param con the underlying connection, may be null
     * @param context the I2P application context
     */
    public I2PSocketFull(Connection con, I2PAppContext context) {
        log = context.logManager().getLog(I2PSocketFull.class);
        _connection = con;
        if (con != null) {
            _remotePeer = con.getRemotePeer();
            _localPeer = con.getSession().getMyDestination();
        } else
            _remotePeer = _localPeer = null;
    }

    /**
     * <p>Closes this socket.
     * <p>
     * Nonblocking:
     * Any thread currently blocked in an I/O operation upon this socket will throw an IOException.
     * Once a socket has been closed, it is not available for further networking use
     * (i.e. can't be reconnected or rebound). A new socket needs to be created.
     * Closing this socket will also close the socket's InputStream and OutputStream.
     *
     * @throws IOException if an I/O error occurs
     */
    public void close() throws IOException {
        if (!_closed.compareAndSet(false,true)) {
            return;
        }
        Connection c = _connection;
        if (c == null) return;
        boolean connected = c.getIsConnected();
        if (connected) {
            if (log.shouldInfo())
                log.info(closeLine(c, true));
        } else if (log.shouldDebug()) {
            log.debug(closeLine(c, false));
        }
        if (connected) {
            MessageInputStream in = c.getInputStream();
            MessageOutputStream out = c.getOutputStream();
            in.close();
            out.closeInternal();
            // this will cause any thread waiting in Connection.packetSendChoke()
            // to throw an IOE
            c.windowAdjusted();
        }
        destroy();
    }

    /**
     * <p>Resets and closes this socket. Sends a RESET indication to the far-end.
     * This is the equivalent of setSoLinger(true, 0) followed by {@link #close()} on a Java Socket.
     * <p>
     * Nonblocking.
     * Any thread currently blocked in an I/O operation upon this socket will throw an IOException.
     * Once a socket has been reset, it is not available for further networking use
     * (i.e. can't be reconnected or rebound). A new socket needs to be created.
     * Resetting this socket will also close the socket's InputStream and OutputStream.
     *
     * @throws IOException if an I/O error occurs
     * @since 0.9.30
     */
    public void reset() throws IOException {
        Connection c = _connection;
        if (c == null) return;
        boolean connected = c.getIsConnected();
        if (connected) {
            if (log.shouldInfo())
                log.info(resetLine(c, true));
        } else if (log.shouldDebug()) {
            log.debug(resetLine(c, false));
        }
        if (connected) {
            c.setDisconnectCause("Closed by the application");
            c.disconnect(false);
            // this will cause any thread waiting in Connection.packetSendChoke()
            // to throw an IOE
            c.windowAdjusted();
        }
        destroy();
    }

    /**
     * <p>Underlying connection.
     * @return the Connection carrying this socket's packets
     */
    Connection getConnection() { return _connection; }

    /**
     * <p>The line for the application closing this socket: what the router does
     * about the connection it holds, and which connection that was.
     * <p>
     * "Close called while connected" named the method that ran, not the event,
     * and said nothing about the outcome. It also ran at info for the case where
     * the connection was already gone - the router does nothing there - which is
     * where most of its 2,157 records in an 18-minute ring came from. Closing a
     * live connection stays at info; closing a dead one goes to debug.
     *
     * @param c the connection this socket carried
     * @param connected true if that connection was still up when the socket was closed
     * @return the line to log
     * @since 0.9.72+
     */
    static String closeLine(Connection c, boolean connected) {
        if (connected) {
            return "Closing the socket -> Disconnecting the connection\n* " + c;
        }
        return "Closing the socket -> The connection was already closed\n* " + c;
    }

    /**
     * <p>The line for the application resetting this socket, which tells the peer
     * the connection is over rather than letting it drain.
     *
     * @param c the connection this socket carried
     * @param connected true if that connection was still up when the socket was reset
     * @return the line to log
     * @since 0.9.72+
     */
    static String resetLine(Connection c, boolean connected) {
        if (connected) {
            return "Resetting the socket -> Telling the peer the connection is over\n* " + c;
        }
        return "Resetting the socket -> The connection was already closed\n* " + c;
    }

    /**
     * <p>Stream for data received on this connection.
     *
     * @return non-null input stream
     * @throws IOException if the socket is closed
     */
    public InputStream getInputStream() throws IOException {
        Connection c = _connection;
        if (c != null)
            return c.getInputStream();
        throw new IOException("Socket closed");
    }

    /**
     * <p>Socket options for this socket.
     * @return the socket options, or null if the socket is closed
     */
    public I2PSocketOptions getOptions() {
        Connection c = _connection;
        if (c != null)
            return c.getOptions();
        else
            return null;
    }

    /**
     * <p>Output stream for sending data over this connection.
     *
     * @return non-null output stream
     * @throws IOException if the socket is closed
     */
    public OutputStream getOutputStream() throws IOException {
        Connection c = _connection;
        if (c != null)
            return c.getOutputStream();
        throw new IOException("Socket closed");
    }

    /**
     * <p>Gets the remote peer's destination.
     * @return the destination at the other end of the connection
     */
    public Destination getPeerDestination() { return _remotePeer; }

    /**
     * <p>Read timeout for this socket.
     * @return the read timeout in milliseconds, or -1 if no options are set
     */
    public long getReadTimeout() {
        I2PSocketOptions opts = getOptions();
        if (opts != null)
            return opts.getReadTimeout();
        else
            return -1;
    }

    /**
     * <p>Gets this side's destination.
     * @return the destination of the local session
     */
    public Destination getThisDestination() { return _localPeer; }

    /**
     * <p>New socket options.
     * @param options the new socket options
     */
    public void setOptions(I2PSocketOptions options) {
        Connection c = _connection;
        if (c == null) return;

        if (options instanceof ConnectionOptions)
            c.setOptions((ConnectionOptions)options);
        else
            c.setOptions(new ConnectionOptions(options));
    }

    /**
     * <p>Read timeout in milliseconds.
     * @param ms the read timeout in milliseconds
     */
    public void setReadTimeout(long ms) {
        Connection c = _connection;
        if (c == null) return;

        if (ms > Integer.MAX_VALUE)
            ms = Integer.MAX_VALUE;
        c.getInputStream().setReadTimeout((int)ms);
        c.getOptions().setReadTimeout(ms);
    }

    /**
     * <p>Whether the socket is closed or not connected.
     * @return true if the socket is closed or not connected
     */
    public boolean isClosed() {
        Connection c = _connection;
        return ((c == null) ||
                (!c.getIsConnected()) ||
                (c.getResetReceived()) ||
                (c.getResetSent()));
    }

    /** <p>Release the connection reference. */
    void destroy() {
        _connection = null;
    }

    /**
     * <p>Call from {@link net.i2p.client.streaming.impl.Connection#disconnectComplete}.
     * @since 0.8.13
     */
    void destroy2() {
        destroy();
    }

    /**
     * <p>The remote port.
     * @return the port or 0 if unknown
     * @since 0.8.9
     */
    public int getPort() {
        Connection c = _connection;
        return c == null ? I2PSession.PORT_UNSPECIFIED : c.getPort();
    }

    /**
     * <p>The local port.
     * @return the port or 0 if unknown
     * @since 0.8.9
     */
    public int getLocalPort() {
        Connection c = _connection;
        return c == null ? I2PSession.PORT_UNSPECIFIED : c.getLocalPort();
    }

    /**
     * <p>Total bytes sent over the socket's lifetime.
     * @return total bytes sent over this socket's lifetime, or 0 if not connected
     */
    @Override
    public long getLifetimeBytesSent() {
        Connection c = _connection;
        return c != null ? c.getLifetimeBytesSent() : 0;
    }

    /**
     * <p>Total bytes received over the socket's lifetime.
     * @return total bytes received over this socket's lifetime, or 0 if not connected
     */
    @Override
    public long getLifetimeBytesReceived() {
        Connection c = _connection;
        return c != null ? c.getLifetimeBytesReceived() : 0;
    }

    /**
     * <p>Description of this socket.
     */
    @Override
    public String toString() {
        Connection c = _connection;
        if (c == null)
            return super.toString();
        else
            return c.toString();
    }
}
