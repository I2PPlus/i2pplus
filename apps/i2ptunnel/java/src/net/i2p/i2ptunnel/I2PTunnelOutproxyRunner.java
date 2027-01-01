package net.i2p.i2ptunnel;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLException;
import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.util.ByteCache;
import net.i2p.util.Clock;
import net.i2p.util.I2PAppThread;
import net.i2p.util.InternalSocket;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>I2PTunnelOutproxyRunner forwards data bidirectionally between two connected sockets:
 * one representing an external socket connection and the other an I2P socket connection.
 * It continuously transfers data until either side closes the connection or an error occurs.
 * <p>
 * The class manages two internal forwarding threads to handle each direction of the data flow,
 * maintains counters of bytes sent and received, and allows optional initial data to be sent
 * on either socket upon startup.
 * <p>
 * A user-provided callback can be invoked if no data (beyond initial data) is received before
 * the connection closes, enabling handling of timeouts or failures.
 * <p>
 * This class is designed for internal use within the I2P tunnel infrastructure and is not
 * maintained as a stable public API.
 *
 * @since 0.9.11
 */
public class I2PTunnelOutproxyRunner extends I2PAppThread {
    /** <p>Class log, also used as the prefix for each runner's per-connection log. */
    protected final Log _log;

    /** <p>The runner thread numbers, harvested back when a runner's run() ends. */
    private static final ThreadNames.Pool _runnerNames = new ThreadNames.Pool();
    /** <p>This runner's number, in use while it is alive. */
    private final int _runnerId;

    /** <p>Max bytes streamed in a packet - smaller packets might be filled up to this size. */
    private static final int MAX_PACKET_SIZE = 4 * 1024;
    /** <p>Socket buffer size, in bytes. */
    private static final int NETWORK_BUFFER_SIZE = MAX_PACKET_SIZE * 8;

    /** <p>The clear side socket to the outproxy. */
    private final Socket s;
    /** <p>The I2P side socket to the client. */
    private final Socket i2ps;
    /** <p>Lock for closing the sockets. */
    private final Object slock; // NOSONAR S1068

    /** <p>Latch signalling both directions have finished. */
    private final CountDownLatch finishLatch = new CountDownLatch(2);

    /** <p>Data already read from the I2P side. */
    private final byte[] initialI2PData;
    /** <p>Data already read from the clear side. */
    private final byte[] initialSocketData;

    /** <p>When the runner started up. */
    private final long startedOn;

/**
 * <p>Thread that forwards data between local socket and I2PSocket.
 * <p>
 * Stripped-down version of I2PTunnelRunner without SSL or read timeout support.
 * Intended for outproxy use only. Not maintained as stable public API.
 *
 * @since 0.9.11
 */
    private final I2PTunnelRunner.FailCallback onTimeout;

    /** <p>Bytes sent to the outproxy, counted across the copy threads. */
    private final AtomicLong totalSent = new AtomicLong(0);
    /** <p>Bytes received from the outproxy. */
    private final AtomicLong totalReceived = new AtomicLong(0);

    /**
     * <p>Create a runner that forwards between one external socket and one tunnel.
     * <p>
     * Does not start itself. Caller must call start().
     *
     * @param s external socket connection
     * @param i2ps I2P socket connection
     * @param slock socket lock object, non-null
     * @param initialI2PData initial data to send to I2P side, nullable
     * @param initialSocketData initial data to send to socket side, nullable
     * @param onTimeout fail callback if no data received (except initial), nullable
     */
    public I2PTunnelOutproxyRunner(Socket s, Socket i2ps, Object slock, byte[] initialI2PData,
                                   byte[] initialSocketData, I2PTunnelRunner.FailCallback onTimeout) {
        this.s = s;
        this.i2ps = i2ps;
        this.slock = slock;
        this.initialI2PData = initialI2PData;
        this.initialSocketData = initialSocketData;
        this.onTimeout = onTimeout;
        startedOn = Clock.getInstance().now();
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        if (_log.shouldInfo()) {
            _log.info("OutproxyRunner started");
        }
        _runnerId = _runnerNames.acquire();
        setName("Outproxy" + _runnerNames.suffix(_runnerId));
    }

    /**
     * <p>Get when this runner started transferring data.
     * @return timestamp in ms
     */
    public long getStartedOn() {
        return startedOn;
    }

    /**
     * <p>Get the input stream from the external socket.
     *
     * @return the socket's input stream
     * @throws IOException if an I/O error occurs
     */
    protected InputStream getSocketIn() throws IOException {
        return s.getInputStream();
    }

    /**
     * <p>Get the output stream from the external socket.
     *
     * @return the socket's output stream
     * @throws IOException if an I/O error occurs
     */
    protected OutputStream getSocketOut() throws IOException {
        return s.getOutputStream();
    }

    /**
     * <p>Start forwarding data bidirectionally between the external socket
     * and the I2P socket. Sends any initial data first, then starts
     * two forwarding threads and waits for both to complete.
     * Invokes the timeout callback if no data was received.
     */
    @Override
    public void run() {
        try (Socket autoCloseS = s; Socket autoCloseI2PS = i2ps;
             InputStream in = (s instanceof InternalSocket) ? s.getInputStream() :
                     new BufferedInputStream(s.getInputStream(), 2 * NETWORK_BUFFER_SIZE);
             OutputStream out = s.getOutputStream();
             InputStream i2pin = i2ps.getInputStream();
             OutputStream i2pout = i2ps.getOutputStream()) {

            if (initialI2PData != null) {
                i2pout.write(initialI2PData);
                i2pout.flush();
            }
            if (initialSocketData != null) {
                out.write(initialSocketData);
                // Do not increment totalReceived here for initial data
            }

            if (_log.shouldDebug()) {
                _log.debug("Initial data written -> To the outproxy: "
                           + (initialI2PData != null ? initialI2PData.length : 0) + " bytes"
                           + " * To the socket: "
                           + (initialSocketData != null ? initialSocketData.length : 0) + " bytes");
            }

            Thread t1 = new StreamForwarder(in, i2pout, true);
            Thread t2 = new StreamForwarder(i2pin, out, false);
            t1.start();
            t2.start();

            // Await both forwarder threads completing
            finishLatch.await();

            if (_log.shouldDebug()) {
                _log.debug("Forwarders completed, closing connections and evaluating timeout job");
            }

            if (onTimeout != null) {
                if (_log.shouldDebug()) {
                    _log.debug("Runner has a timeout job -> Total received: " + totalReceived.get()
                            + " * Total sent: " + totalSent.get() + " * Job: " + onTimeout);
                }
                if (totalReceived.get() <= 0) {
                    onTimeout.onFail(null);
                }
            }
        } catch (InterruptedException ex) {
            // Preserve interrupt status
            Thread.currentThread().interrupt();
            if (_log.shouldError())
                _log.error("Interrupted (" + DataHelper.messageOf(ex) + ")");
        } catch (SSLException she) {
            _log.error("SSL error", she);
        } catch (IOException ex) {
            if (_log.shouldDebug())
                _log.debug("Error forwarding (" + DataHelper.messageOf(ex) + ")");
        } catch (IllegalStateException ise) {
            if (_log.shouldWarn())
                _log.warn("Forwarding through outproxy stopped -> Connection closed underneath us" +
                          Log.errorWords(ise));
        } catch (RuntimeException e) {
            if (_log.shouldError())
                _log.error("Internal error", e);
        } finally {
            // The runner is the thread, so this is where its name's number comes back.
            _runnerNames.release(_runnerId);
        }
    }

    /**
     * <p>Called to signal an error occurred and notify waiting threads.
     */
    public void errorOccurred() {
        while (finishLatch.getCount() > 0) {
            finishLatch.countDown();
        }
    }

    /**
     * <p>Forwards data from {@link InputStream} to OutputStream.
     * Flushes are batched by checking available bytes without forced sleeps.
     */
    private class StreamForwarder extends I2PAppThread {
        /** <p>Stream the data is read from. */
        private final InputStream in;
        /** <p>Stream the data is written to. */
        private final OutputStream out;
        /** <p>Name of the direction being copied. */
        private final String direction;
        /** <p>True when copying toward I2P. */
        private final boolean _toI2P;
        /** <p>Cache supplying the copy buffers. */
        private final ByteCache _cache;

        /**
         * <p>Constructs a forwarder thread for one data direction.
         * @param in InputStream to read from
         * @param out OutputStream to write to
         * @param toI2P true if forwarding toward I2P side
         */
        private StreamForwarder(InputStream in, OutputStream out, boolean toI2P) {
            this.in = in;
            this.out = out;
            this._toI2P = toI2P;
            this.direction = toI2P ? "[To outproxy]" : "[From outproxy]";
            this._cache = ByteCache.getInstance(32, NETWORK_BUFFER_SIZE);
            setName((_toI2P ? "OutpTX" : "OutpRX") + _runnerNames.suffix(_runnerId));
        }

        /**
         * <p>Pump datagrams between the external socket and the tunnel until either side closes.
         */
        @Override
        public void run() {
            String from = "todo";  // Can be improved with socket info
            String to = "todo";

            if (_log.shouldDebug()) {
                _log.debug(direction + " Forwarding between [" + from + "] and [" + to + "]");
            }

            ByteArray ba = _cache.acquire();
            byte[] buffer = ba.getData();
            try {
                int len;
                // Batch flush every 64KB or when no more data available
                int flushedSinceLast = 0;
                final int FLUSH_THRESHOLD = 64 * 1024;

                while ((len = in.read(buffer)) != -1) {
                    if (len > 0) {
                        out.write(buffer, 0, len);
                        if (_toI2P)
                            totalSent.addAndGet(len);
                        else
                            totalReceived.addAndGet(len);
                        flushedSinceLast += len;
                    }

                    // Flush if no more data available or flushed enough
                    if (in.available() == 0 || flushedSinceLast >= FLUSH_THRESHOLD) {
                        out.flush();
                        flushedSinceLast = 0;
                    }
                }
            } catch (SocketException ex) {
                if (_log.shouldDebug()) {
                    _log.debug(direction + " Socket closed - error reading/writing (" + DataHelper.messageOf(ex) + ")");
                }
            } catch (InterruptedIOException ex) {
                if (_log.shouldWarn())
                    _log.warn(direction + " Closing connection due to timeout (" + DataHelper.messageOf(ex) + ")");
                // Restore interrupt state
                Thread.currentThread().interrupt();
            } catch (IOException ex) {
                if (_log.shouldWarn() && !Thread.currentThread().isInterrupted()) {
                    _log.warn(direction + " Error forwarding (" + DataHelper.messageOf(ex) + ")");
                }
            } finally {
                _cache.release(ba);

                try {
                    in.close();
                } catch (IOException ex) {
                    if (_log.shouldWarn())
                        _log.warn(direction + " Error closing input stream (" + DataHelper.messageOf(ex) + ")");
                }
                try {
                    // If onTimeout is set, don't close output stream from socket side if no data received
                    if (!(onTimeout != null && !_toI2P && totalReceived.get() <= 0)) {
                        out.close();
                    } else if (_log.shouldInfo()) {
                        _log.info(direction + " Not closing stream to write the error message");
                    }
                } catch (IOException ioe) {
                    if (_log.shouldWarn())
                        _log.warn(direction + " Error closing output stream (" + DataHelper.messageOf(ioe) + ")");
                }

                finishLatch.countDown();

                if (_log.shouldInfo()) {
                    _log.info(direction + " Done forwarding between [" + from + "] and [" + to + "]");
                }
            }
        }
    }
}
