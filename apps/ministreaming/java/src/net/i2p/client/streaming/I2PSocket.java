package net.i2p.client.streaming;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import net.i2p.data.Destination;

/**
 * <p>Streaming socket returned by {@link I2PSocketManager#connect(Destination)}.
 * <p>
 * Note that this is not a standard Java {@link java.net.Socket},
 * if you need one of those, use {@link I2PSocketManager#connectToSocket(Destination)} instead.
 */
public interface I2PSocket extends Closeable {
    /**
     * <p>Returns the Destination of this side of the socket.
     *
     * @return the Destination of this side of the socket
     */
    public Destination getThisDestination();

    /**
     * <p>The destination of the connected peer.
     *
     * @return the destination of the peer
     */
    public Destination getPeerDestination();

    /**
     * <p>Throws an IOException if the socket is closed; never returns null.
     * <p>
     * Note that operations on the returned stream may return an
     * {@link IOException} whose <i>cause</i> as returned by
     * {@link IOException#getCause} is an {@link I2PSocketException}.
     * If so, the client may retrieve a status code via
     * {@link I2PSocketException#getStatus} to provide specific feedback to the user.
     *
     * @return an InputStream to read from the socket, never null
     * @throws IOException on failure, including if the socket is closed
     */
    public InputStream getInputStream() throws IOException;

    /**
     * <p>Throws an IOException if the socket is closed; never returns null.
     * <p>
     * Note that operations on the returned stream may return an
     * {@link IOException} whose <i>cause</i> as returned by
     * {@link IOException#getCause} is an {@link I2PSocketException}.
     * If so, the client may retrieve a status code via
     * {@link I2PSocketException#getStatus} to provide specific feedback to the user.
     *
     * @return an OutputStream to write into the socket, never null
     * @throws IOException on failure, including if the socket is closed
     */
    public OutputStream getOutputStream() throws IOException;

    /**
     * <p>The options governing this socket's behaviour.
     *
     * @return the I2PSocketOptions governing this socket
     */
    public I2PSocketOptions getOptions();
    /**
     * <p>Configure the socket.
     * @param options I2PSocketOptions to set
     */
    public void setOptions(I2PSocketOptions options);

    /**
     * <p>How long we will wait blocked on a read() operation.  This is simply a
     * helper to query the I2PSocketOptions.
     *
     * @return milliseconds to wait, or -1 if we will wait indefinitely
     */
    public long getReadTimeout();

    /**
     * <p>Define how long we will wait blocked on a read() operation (-1 will make
     * the socket wait forever).  This is simply a helper to adjust the
     * I2PSocketOptions.
     *
     * @param ms timeout in ms
     */
    public void setReadTimeout(long ms);

    /**
     * <p>Whether this socket has been closed.
     *
     * @return true if this socket has been closed
     */
    public boolean isClosed();

    /**
     * <p>The remote port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getPort();

    /**
     * <p>The local port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getLocalPort();

    /**
     * <p>How many bytes have been sent over the lifetime of this socket.
     * @return bytes sent, or 0 if unknown
     */
    public default long getLifetimeBytesSent() { return 0; }

    /**
     * <p>How many bytes have been received over the lifetime of this socket.
     * @return bytes received, or 0 if unknown
     */
    public default long getLifetimeBytesReceived() { return 0; }

    /**
     * <p>Resets and closes this socket. Sends a RESET indication to the far-end.
     * This is the equivalent of setSoLinger(true, 0) followed by close() on a Java Socket.
     *
     * Non-blocking.
     * Any thread currently blocked in an I/O operation upon this socket will throw an IOException.
     * Once a socket has been reset, it is not available for further networking use
     * (i.e. can't be reconnected or rebound). A new socket needs to be created.
     * Resetting this socket will also close the socket's InputStream and OutputStream.
     *
     * @throws IOException on reset failure
     * @since 0.9.30
     */
    public void reset() throws IOException;
}
