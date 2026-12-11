package net.i2p.util;

import net.i2p.I2PAppContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

/**
 * <p>A simple in-JVM Socket using Piped Streams.
 * We use port numbers just like regular sockets.
 * Can only connect to InternalServerSocket.
 *
 * @since 0.7.9
 */
@SuppressWarnings("PMD.CloseResource")
public class InternalSocket extends Socket {
    /** <p>Stream the peer's bytes are read from. */
    private InputStream _is;
    /** <p>Stream bytes are written to the peer on. */
    private OutputStream _os;
    /** <p>Port the socket is connected to. */
    private final int _port;

    /**
     * <p>Server side.
     *
     * @param is the piped stream carrying data from the client to this end
     * @param os the piped stream carrying data from this end to the client
     */
    InternalSocket(InputStream is, OutputStream os) {
        _is = is;
        _os = os;
        _port = 1;
    }

    /**
     * <p>Client side.
     *
     * @param port &gt; 0
     * @throws IOException if the port is not positive, or no internal server
     * is listening on it
     */
    public InternalSocket(int port) throws IOException {
        if (port <= 0) throw new IOException("Bad port number");
        _port = port;
        InternalServerSocket.internalConnect(port, this);
    }

    /**
     * <p>Convenience method to return either a Socket or an InternalSocket.
     *
     * @param host the host requested, which is only honoured for the loopback
     * names inside a running router
     * @param port &gt; 0
     * @return an {@link InternalSocket} when running under a router and the host is a
     * loopback name, otherwise a TCP {@link Socket} to the host and port
     * @throws IOException if neither an internal socket nor a TCP socket to the
     * given host and port can be opened
     */
    public static Socket getSocket(String host, int port) throws IOException {
        if (I2PAppContext.getGlobalContext().isRouterContext() && (host.equals("127.0.0.1") || host.equals("localhost"))) {
            try {
                return new InternalSocket(port);
            } catch (IOException ioe) { /* ignored */ }
            // guess it wasn't really internal...
        }
        return new Socket(host, port);
    }

    /**
     * <p>Input stream connected to the internal server.
     * @return the input stream
     */
    @Override
    public synchronized InputStream getInputStream() {
        return _is;
    }

    /**
     * <p>Output stream connected to the internal server.
     * @return the output stream
     */
    @Override
    public synchronized OutputStream getOutputStream() {
        return _os;
    }

    /**
     * <p>Input stream.
     *
     * @param is the replacement stream, installed by the internal server after
     * a client has connected
     */
    void setInputStream(InputStream is) {
        _is = is;
    }

    /**
     * <p>Output stream.
     *
     * @param os the replacement stream, installed by the internal server after
     * a client has connected
     */
    void setOutputStream(OutputStream os) {
        _os = os;
    }

    /**
     * <p>Close both streams.
     */
    @Override
    public synchronized void close() {
        try {
            if (_is != null) {
                _is.close();
                _is = null;
            }
        } catch (IOException ie) { /* ignored */ }
        try {
            if (_os != null) {
                _os.close();
                _os = null;
            }
        } catch (IOException ie) { /* ignored */ }
    }

    /**
     * <p>True if either stream is null.
     * @return true once either stream has been shut down
     */
    @Override
    public synchronized boolean isClosed() {
        return _is == null || _os == null;
    }

    /**
     * <p>Descriptive label.
     */
    @Override
    public String toString() {
        return ("Internal socket");
    }

    /**
     * <p>Supported as of 0.9.34, if constructed with {@link TimeoutPipedInputStream}
     * and TimeoutPipedOutputStream. Otherwise, does nothing.
     *
     * @see TimeoutPipedInputStream
     */
    @Override
    public synchronized void setSoTimeout(int timeout) {
        if (_is != null && _is instanceof TimeoutPipedInputStream) ((TimeoutPipedInputStream) _is).setReadTimeout(timeout);
    }

    /**
     * <p>Always returns 0, even if {@link #setSoTimeout} was called.
     * @return the so timeout
     */
    @Override
    public int getSoTimeout() {
        return 0;
    }

    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     *
     * @return 1 if connected, -1 if not
     */
    @Override
    public int getLocalPort() {
        return isConnected() ? 1 : -1;
    }


    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     *
     * @return if connected: actual port for clients, 1 for servers; -1 if not
     */
    @Override
    public int getPort() {
        return isConnected() ? _port : 0;
    }


    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     *
     * @return -1 always
     */
    @Override
    public int getSoLinger() {
        return -1;
    }


    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     * @return true unless both streams are shut down; a plain socket is never "connected"
     */
    @Override
    public synchronized boolean isConnected() {
        return _is != null || _os != null;
    }

    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     * @return whether input shutdown
     */
    @Override
    public synchronized boolean isInputShutdown() {
        return _is == null;
    }

    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     * @return whether output shutdown
     */
    @Override
    public synchronized boolean isOutputShutdown() {
        return _os == null;
    }


    /**
     * <p>Does nothing as of 0.9.33, prior to that threw UnsupportedOperationException.
     */
    @Override
    public void setSoLinger(boolean on, int linger) { /* nop */ }


    /**
     * <p>Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     */
    @Override
    public synchronized void shutdownInput() throws IOException {
        if (_is != null) {
            _is.close();
            _is = null;
        }
    }

    /**
     * <p>Flushes (as the Socket javadocs advise) and closes.
     * Supported as of 0.9.33, prior to that threw UnsupportedOperationException.
     */
    @Override
    public void shutdownOutput() throws IOException {
        OutputStream out;
        synchronized (this) {
            out = _os;
        }
        if (out == null) return;
        // PipedOutputStream may not flush on close, not clear from javadocs
        try {
            out.flush();
            out.close();
        } finally {
            synchronized (this) {
                _os = null;
            }
        }
    }
}
