package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.ServerSocketChannel;
import net.i2p.I2PException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketAddress;

/**
 * <p>Bridge to I2PServerSocket.
 * <p>
 * This extends ServerSocket to make porting apps easier.
 * {@link #accept()} returns a real Socket (a StandardSocket).
 * accept() throws IOExceptions like ServerSockets do, rather than returning
 * null or throwing I2PExceptions.
 * <p>
 * StandardServerSockets are always bound.
 * You may not create an unbound StandardServerSocket.
 * Create this through the SocketManager.
 *
 * @since 0.8.4
 */
class StandardServerSocket extends ServerSocket {
    /** <p>The I2P listening socket this java.net server socket wraps. */
    private final I2PServerSocketFull _socket;

    /**
     * <p>Doesn't really throw IOE but super() does.
     *
     * @param socket the I2P server socket that accept() and {@link #close()} delegate to
     * @throws IOException always, from the no-argument ServerSocket constructor this must call
     */
    StandardServerSocket(I2PServerSocketFull socket) throws IOException {
        _socket = socket;
    }

    @Override
    public Socket accept() throws IOException {
        try {
            I2PSocket sock = _socket.accept();
            if (sock == null)
                throw new IOException("No socket");
            return new StandardSocket(sock);
        } catch (I2PException i2pe) {
            IOException ioe = new IOException("accept fail");
            ioe.initCause(i2pe);
            throw ioe;
        }
    }

    /**
     * <p>Binding is not supported.
     * @throws UnsupportedOperationException always, as an I2P server socket has no local address
     */
    @Override
    public void bind(SocketAddress endpoint) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Binding is not supported.
     * @throws UnsupportedOperationException always, as an I2P server socket has no local address
     */
    @Override
    public void bind(SocketAddress endpoint, int backlog) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void close() throws IOException {
        _socket.close();
    }

    /**
     * <p>Channel is not supported.
     * @return null always, unimplemented
     */
    @Override
    public ServerSocketChannel getChannel() {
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
     * <p>Local port is not available.
     * @return -1 always
     */
    @Override
    public int getLocalPort() {
        return -1;
    }

    /**
     * <p>Port in returned SocketAddress will be zero.
     *
     * @return an I2PSocketAddress as of 0.9.26; prior to that, returned null
     */
    @Override
    public SocketAddress getLocalSocketAddress() {
        return new I2PSocketAddress(_socket.getManager().getSession().getMyDestination(), 0);
    }

    /**
     * <p>Inbound buffer size.
     * @return the inbound buffer size, or 64KB if options are unavailable
     */
    @Override
    public int getReceiveBufferSize() {
        ConnectionOptions opts = (ConnectionOptions) ((I2PSocketManagerFull)_socket.getManager()).getDefaultOptions();
        if (opts == null)
            return 64*1024;
        return opts.getInboundBufferSize();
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
     * <p>Socket timeout.
     * @return the socket timeout in milliseconds
     */
    @Override
    public int getSoTimeout() {
        return (int) _socket.getSoTimeout();
    }

    /**
     * <p>Always bound.
     * @return true always
     */
    @Override
    public boolean isBound() {
        return true;
    }

    @Override
    public boolean isClosed() {
        return !((I2PSocketManagerFull)_socket.getManager()).getConnectionManager().getAllowIncomingConnections();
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
     * <p>Socket timeout.
     * @param timeout the timeout in milliseconds
     * @throws SocketException if the timeout could not be set
     */
    @Override
    public void setSoTimeout(int timeout) throws SocketException {
        _socket.setSoTimeout(timeout);
    }

    @Override
    public String toString() {
        return _socket.toString();
    }
}
