package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Destination;

/**
 * <p>Bridge to I2PSocket.
 * <p>
 * This extends Socket to make porting apps easier.
 * Methods throw IOExceptions like Sockets do, rather than returning
 * null for some methods.
 * <p>
 * StandardSockets are always bound, and always start out connected
 * (unless connectDelay is &gt; 0).
 * You may not create an unbound StandardSocket.
 * Create this through the SocketManager.
 *
 * @since 0.8.4
 */
public class StandardSocket extends Socket {
    /** <p>The streaming socket being wrapped. */
    private final I2PSocket _socket;
    /** <p>False once the connection is lost. */
    private volatile boolean _connected = true;
    /** <p>True once reading has stopped. */
    private volatile boolean _inputShutdown;
    /** <p>True once writing has stopped. */
    private volatile boolean _outputShutdown;
    /** <p>True once the socket is closed. */
    private volatile boolean _closed;

    /**
     * <p>Wraps an I2PSocket in a java.net.Socket.
     *
     * @param socket the I2PSocket that all traffic is delegated to
     */
    StandardSocket(I2PSocket socket) {
        _socket = socket;
    }

    /**
     * <p>Binding is not supported.
     * @throws UnsupportedOperationException always; the I2PSocket is supplied at
     *                                       construction, so there is nothing to bind
     */
    @Override
    public void bind(SocketAddress bindpoint) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Closes the socket and the underlying I2PSocket.
     */
    @Override
    public void close() throws IOException {
        if (_closed)
            throw new IOException("Already closed");
        _closed = true;
        _connected = false;
        _inputShutdown = true;
        _outputShutdown = true;
        _socket.close();
    }

    /**
     * <p>Connecting is not supported.
     * @throws UnsupportedOperationException always; the I2PSocket is supplied at
     *                                       construction, so there is nothing to connect
     */
    @Override
    public void connect(SocketAddress endpoint) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Connecting is not supported.
     * @throws UnsupportedOperationException always; the I2PSocket is supplied at
     *                                       construction, so there is nothing to connect
     */
    @Override
    public void connect(SocketAddress endpoint, int timeout) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Channel is not supported.
     * @return null always, unimplemented
     */
    @Override
    public SocketChannel getChannel() {
        return null;
    }

    /**
     * <p>No remote address.
     * @return null always
     */
    @Override
    public InetAddress getInetAddress() {
        return null;
    }

    /**
     * <p>Input stream from the underlying I2PSocket.
     * @return the input stream
     * @throws IOException if the socket has no input stream
     */
    @Override
    public InputStream getInputStream() throws IOException {
        InputStream rv = _socket.getInputStream();
        if (rv != null)
            return rv;
        throw new IOException("No stream");
    }

    /**
     * <p>Keep-alive setting.
     * @return true if keep-alive is enabled (inactivity action is SEND)
     */
    @Override
    public boolean getKeepAlive() {
        ConnectionOptions opts = (ConnectionOptions) _socket.getOptions();
        if (opts == null)
            return false;
        return opts.getInactivityAction() == ConnectionOptions.INACTIVITY_ACTION_SEND;
    }

    /**
     * <p>No local address.
     * @return null always
     */
    @Override
    public InetAddress getLocalAddress() {
        return null;
    }

    /**
     * <p>Local port.
     * @return the port or 0 if unknown
     */
    @Override
    public int getLocalPort() {
        return _socket.getLocalPort();
    }

    /**
     * <p>Local socket address.
     * @return an I2PSocketAddress, never null
     */
    @Override
    public SocketAddress getLocalSocketAddress() {
        return new I2PSocketAddress(_socket.getThisDestination(), _socket.getLocalPort());
    }

    /**
     * <p>OOB inline is not supported.
     * @return false always
     */
    @Override
    public boolean getOOBInline() {
        return false;
    }

    /**
     * <p>Output stream from the underlying I2PSocket.
     * @return the output stream
     * @throws IOException if the socket has no output stream
     */
    @Override
    public OutputStream getOutputStream() throws IOException {
        OutputStream rv = _socket.getOutputStream();
        if (rv != null)
            return rv;
        throw new IOException("No stream");
    }

    /**
     * <p>Remote port.
     * @return the port or 0 if unknown
     */
    @Override
    public int getPort() {
        return _socket.getPort();
    }

    /**
     * <p>Inbound buffer size.
     * @return the inbound buffer size, or 64KB if options are unavailable
     */
    @Override
    public int getReceiveBufferSize() {
        ConnectionOptions opts = (ConnectionOptions) _socket.getOptions();
        if (opts == null)
            return 64*1024;
        return opts.getInboundBufferSize();
    }

    /**
     * <p>Remote socket address.
     * @return an I2PSocketAddress, never null
     */
    @Override
    public SocketAddress getRemoteSocketAddress() {
        return new I2PSocketAddress(_socket.getPeerDestination(), _socket.getPort());
    }

    /**
     * <p>Returns the peer destination of the underlying I2PSocket.
     * @return the peer destination, non-null
     * @since 0.9.71+
     */
    public Destination getPeerDestination() {
        return _socket.getPeerDestination();
    }

    /**
     * <p>Reuse address is not supported.
     * @return false always
     */
    @Override
    public boolean getReuseAddress() {
        return false;
    }

    /**
     * <p>Buffer size.
     * @return the buffer size, or 64KB if options are unavailable
     */
    @Override
    public int getSendBufferSize() {
        ConnectionOptions opts = (ConnectionOptions) _socket.getOptions();
        if (opts == null)
            return 64*1024;
        return opts.getInboundBufferSize();
    }

    /**
     * <p>SO_LINGER is not implemented.
     * @return -1 always (not implemented)
     */
    @Override
    public int getSoLinger() { return -1; }

    /**
     * <p>Socket timeout.
     * @return the socket timeout in milliseconds
     */
    @Override
    public int getSoTimeout() {
        I2PSocketOptions opts = _socket.getOptions();
        if (opts == null)
            return 0;
        long rv = opts.getReadTimeout();
        // Java Socket: 0 is forever, and we don't exactly have nonblocking
        if (rv > Integer.MAX_VALUE)
            rv = Integer.MAX_VALUE;
        else if (rv < 0)
            rv = 0;
        else if (rv == 0)
            rv = 1;
        return (int) rv;
    }

    /**
     * <p>TCP_NODELAY is not supported.
     * @return false always
     */
    @Override
    public boolean getTcpNoDelay() {
        // No option yet. See ConnectionDataReceiver
        return false;
    }

    /**
     * <p>Traffic class is not supported.
     * @return 0 always
     */
    @Override
    public int getTrafficClass() {
        return 0;
    }

    /**
     * <p>Always bound.
     * @return true always
     */
    @Override
    public boolean isBound() {
        return true;
    }

    /**
     * <p>Whether closed.
     * @return true once {@link #close()} has run, false on a live wrapper
     */
    @Override
    public boolean isClosed() {
        return _closed;
    }

    /**
     * <p>Whether connected.
     * @return true until close() has run, since the I2PSocket arrives connected
     */
    @Override
    public boolean isConnected() {
        return _connected;
    }

    /**
     * <p>Whether the input side has been shut down.
     * @return true if shutdownInput has been called
     */
    @Override
    public boolean isInputShutdown() {
        return _inputShutdown;
    }

    /**
     * <p>Whether the output side has been shut down.
     * @return true if shutdownOutput has been called
     */
    @Override
    public boolean isOutputShutdown() {
        return _outputShutdown;
    }

    /**
     * <p>Urgent data is not supported.
     * @throws UnsupportedOperationException always; the underlying I2PSocket has
     *                                       no urgent-data channel
     */
    @Override
    public void sendUrgentData(int data) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Keep-alive setting.
     * @param on true to enable keep-alive (inactivity action SEND), false for NOOP
     */
    @Override
    public void setKeepAlive(boolean on) {
        ConnectionOptions opts = (ConnectionOptions) _socket.getOptions();
        if (opts == null)
            return;
        if (on)
            opts.setInactivityAction(ConnectionOptions.INACTIVITY_ACTION_SEND);
        else
            opts.setInactivityAction(ConnectionOptions.INACTIVITY_ACTION_NOOP);  // DISCONNECT?
    }

    /**
     * <p>OOB inline setting.
     * @param on true to throw UnsupportedOperationException, false does nothing
     * @throws UnsupportedOperationException if on is true
     */
    @Override
    public void setOOBInline(boolean on) {
        if (on)
            throw new UnsupportedOperationException();
    }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    @SuppressWarnings("removal")
    public void setPerformancePreferences(int connectionTime, int latency, int bandwidth) { /* no-op */ }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setReceiveBufferSize(int size) { /* no-op */ }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setReuseAddress(boolean on) { /* no-op */ }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setSendBufferSize(int size) { /* no-op */ }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setSoLinger(boolean on, int linger) { /* no-op */ }

    /**
     * <p>Socket timeout.
     * @param timeout the timeout in milliseconds
     * @throws SocketException if the options are unavailable
     */
    @Override
    public void setSoTimeout(int timeout) throws SocketException {
        I2PSocketOptions opts = _socket.getOptions();
        if (opts == null)
            throw new SocketException("No options");
        // Java Socket: 0 is forever
        if (timeout == 0)
            timeout = -1;
        opts.setReadTimeout(timeout);
    }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setTcpNoDelay(boolean on) { /* no-op */ }

    /**
     * <p>Ignored, streaming sockets manage their own tuning.
     */
    @Override
    public void setTrafficClass(int tc) { /* no-op */ }

    /**
     * <p>Shuts down the input side, closing the underlying I2PSocket.
     */
    @Override
    public void shutdownInput() throws IOException {
        close();
    }

    /**
     * <p>Shuts down the output side, closing the underlying I2PSocket.
     */
    @Override
    public void shutdownOutput() throws IOException {
        close();
    }

    /**
     * <p>String representation of the underlying I2PSocket.
     */
    @Override
    public String toString() {
        return _socket.toString();
    }
}
