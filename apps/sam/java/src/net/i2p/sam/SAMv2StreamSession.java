package net.i2p.sam;
/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import net.i2p.I2PException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.ByteCache;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>SAMv2 STREAM session class.
 *
 */
class SAMv2StreamSession extends SAMStreamSession {
    /**
     * <p>Create a new SAM STREAM session.
     * <p>
     * Caller MUST call start().
     *
     * @param dest Base64-encoded destination and private keys (same format as PrivateKeyFile)
     * @param dir Session direction ("RECEIVE", "CREATE" or "BOTH")
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws SAMException if dir names no known direction, if {@code i2cp.tcp.port} is
     * not a number, or if the I2P session cannot be created
     */
    public SAMv2StreamSession(String dest, String dir, Properties props, SAMStreamReceiver recv)
            throws IOException, DataFormatException, SAMException {
        super(dest, dir, props, recv);
    }

    /**
     * <p>Create a new SAM STREAM session.
     * <p>
     * Caller MUST call start().
     *
     * @param destStream Input stream containing the destination and private keys (same format as PrivateKeyFile)
     * @param dir Session direction ("RECEIVE", "CREATE" or "BOTH")
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws SAMException if dir names no known direction, if {@code i2cp.tcp.port} is
     * not a number, or if the I2P session cannot be created
     */
    public SAMv2StreamSession(InputStream destStream, String dir, Properties props, SAMStreamReceiver recv)
            throws IOException, DataFormatException, SAMException {
        super(destStream, dir, props, recv);
    }

    /**
     * <p>Connect the SAM STREAM session to the specified Destination.
     *
     * @param id Unique id for the connection
     * @param dest Base64-encoded Destination to connect to
     * @param props Options to be used for connection
     * @return true if the communication with the SAM client is ok
     * @throws DataFormatException if the destination is not valid, including a
     *                             base32 address with no leaseset
     * @throws SAMInvalidDirectionException if trying to connect through a
     * receive-only session
     */
    @Override
    public boolean connect(int id, String dest, Properties props)
            throws DataFormatException, SAMInvalidDirectionException {
        if (!canCreate) {
            if (_log.shouldDebug()) _log.debug("Rejected a stream connect -> This session only receives");
            throw new SAMInvalidDirectionException("Trying to create connections through a receive-only session");
        }

        if (checkSocketHandlerId(id)) {
            if (_log.shouldWarn())
                _log.warn("Rejected a stream connect -> That stream id is already in use" +
                          " (ID: " + id + ')');
            return false;
        }

        // Resolve the destination here, not on the connector thread: a base32
        // address is looked up through this session, and the connect has not
        // started yet, so the client still gets INVALID_KEY for an address with
        // no leaseset.
        Destination d = destForConnect(dest);
        I2PSocketOptions opts = socketMgr.buildOptions(props);
        if (props.getProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT) == null) opts.setConnectTimeout((long) 60 * 1000);

        if (_log.shouldDebug()) _log.debug("Connecting a stream -> ID: " + id + " * To: " + SAMUtils.destLabel(d));

        // non-blocking connection (SAMv2)
        StreamConnector connector = new StreamConnector(id, d, opts);
        I2PAppThread connectThread = new I2PAppThread(connector, "SAMStrm" + ThreadNames.seq(id));
        connectThread.start();
        return true;
    }

    /**
     * <p>SAM STREAM socket connecter, running in its own thread.
     *
     */
    private class StreamConnector implements Runnable {
        /** <p>The id of this session. */
        private final int id;
        /** <p>The destination the session connects to. */
        private final Destination dest;
        /** <p>The socket options of the session. */
        private final I2PSocketOptions opts;

        /**
         * <p>Create a new SAM STREAM session socket reader.
         *
         * @param id   Unique id assigned to the handler
         * @param dest Destination to reach
         * @param opts Socket options (I2PSocketOptions)
         */
        public StreamConnector(int id, Destination dest, I2PSocketOptions opts) {
            if (_log.shouldDebug()) _log.debug("Creating a stream connector (ID: " + id + ')');

            this.id = id;
            this.opts = opts;
            this.dest = dest;
        }

        /**
         * <p>Connects the socket to the destination, then writes to it until closed.
         */
        public void run() {
            if (_log.shouldDebug()) _log.debug("Stream connector running (ID: " + id + ')');

            try {
                try {
                    I2PSocket i2ps = socketMgr.connect(dest, opts);

                    createSocketHandler(i2ps, id);

                    recv.notifyStreamOutgoingConnection(id, "OK", null);
                } catch (DataFormatException e) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected STREAM CONNECT -> The destination is not valid" +
                                  " (ID: " + id + ')');
                    recv.notifyStreamOutgoingConnection(id, "INVALID_KEY", e.getMessage());
                } catch (ConnectException e) {
                    if (_log.shouldWarn()) _log.warn(SAMUtils.connectFailureLine("CONNECTION_REFUSED",
                                                 e, SAMUtils.destLabel(dest)));
                    recv.notifyStreamOutgoingConnection(id, "CONNECTION_REFUSED", e.getMessage());
                } catch (NoRouteToHostException e) {
                    if (_log.shouldWarn()) _log.warn(SAMUtils.connectFailureLine("CANT_REACH_PEER",
                                                 e, SAMUtils.destLabel(dest)));
                    recv.notifyStreamOutgoingConnection(id, "CANT_REACH_PEER", e.getMessage());
                } catch (InterruptedIOException e) {
                    if (_log.shouldWarn()) _log.warn(SAMUtils.connectFailureLine("TIMEOUT",
                                                 e, SAMUtils.destLabel(dest)));
                    recv.notifyStreamOutgoingConnection(id, "TIMEOUT", e.getMessage());
                } catch (I2PException e) {
                    if (_log.shouldWarn()) _log.warn(SAMUtils.connectFailureLine("I2P_ERROR",
                                                 e, SAMUtils.destLabel(dest)));
                    recv.notifyStreamOutgoingConnection(id, "I2P_ERROR", e.getMessage());
                }
            } catch (IOException e) {
                if (_log.shouldDebug()) _log.debug("Sending the disconnection notice failed (ID: " + id + ")", e);
            }

            if (_log.shouldDebug()) _log.debug("Stream connector stopped (ID: " + id + ')');
        }
    }

    /**
     * <p>Lets us push data through the stream without blocking, (even after exceeding
     * the I2PSocket's buffer).
     *
     * @param s I2PSocket
     * @param id the caller's own socket id, passed through to the sender
     * @return v2StreamSender
     * @throws IOException if the socket's output stream cannot be obtained
     */
    @Override
    protected StreamSender newStreamSender(I2PSocket s, int id) throws IOException {
        return new V2StreamSender(s, id);
    }

    /**
     * <p>Creates the version 2 socket reader for this session.
     */
    @Override
    protected SAMStreamSessionSocketReader newSAMStreamSessionSocketReader(I2PSocket s, int id) throws IOException {
        return new SAMv2StreamSessionSocketReader(s, id);
    }

    /** <p>Thread sending the v2 stream data. */
    private class V2StreamSender extends StreamSender {
        /** <p>The data chunks waiting to be sent. */
        private final List<ByteArray> _data;
        /** <p>Total bytes queued in the chunks. */
        private int _dataSize;
        /** <p>Cache supplying the chunk buffers. */
        private final ByteCache _cache;
        /** <p>Stream the data is written to. */
        private final OutputStream _out;
        /** <p>True while the sender thread runs. */
        private volatile boolean _stillRunning;
        /** <p>True to drain the queue before closing. */
        private volatile boolean _shuttingDownGracefully;
        /** <p>Lock for the sender thread state. */
        private final Object runningLock = new Object();

        /**
         * <p>Builds the sender for one stream session.
         *
         * @param s the socket the data is written to
         * @param id the id of the session
         * @throws IOException if the socket's output stream cannot be opened
         */
        public V2StreamSender(I2PSocket s, int id) throws IOException {
            super(s, id);
            _data = new ArrayList<>(1);
            _cache = ByteCache.getInstance(10, 32 * 1024);
            _out = s.getOutputStream();
            _stillRunning = true;
        }

        /**
         * <p>Send bytes through the SAM STREAM session socket sender.
         *
         * @param in Data stream of data to send
         * @param size Count of bytes to send
         * @throws IOException if the client didnt provide enough data
         */
        @Override
        public void sendBytes(InputStream in, int size) throws IOException {
            if (_log.shouldLog(Log.DEBUG))
                _log.debug("Queueing stream bytes -> Size: " + size + " bytes * ID: " + _id);

            ByteArray ba = _cache.acquire();

            int read = DataHelper.read(in, ba.getData(), 0, size);

            if (read != size)
                throw new IOException("Insufficient data from the SAM client (" + read + "/" + size + ")");

            ba.setValid(read);

            synchronized (_data) {
                if (_dataSize >= SOCKET_HANDLER_BUF_SIZE) {
                    _cache.release(ba, false);
                    recv.streamSendAnswer(_id, "FAILED", "BUFFER_FULL");
                } else {
                    _dataSize += size;
                    _data.add(ba);
                    _data.notifyAll();

                    if (_dataSize >= SOCKET_HANDLER_BUF_SIZE) {
                        recv.streamSendAnswer(_id, "OK", "BUFFER_FULL");
                    } else {
                        recv.streamSendAnswer(_id, "OK", "READY");
                    }
                }
            }
        }

        /**
         * <p>Stop a SAM STREAM session socket sender thread immediately.
         *
         */
        @Override
        public void stopRunning() {
            if (_log.shouldDebug()) _log.debug("Stopping the stream sender (ID: " + _id + ')');

            synchronized (runningLock) {
                if (_stillRunning) {
                    _stillRunning = false;

                    try {
                        i2pSocket.close();
                    } catch (IOException e) {
                        if (_log.shouldDebug()) _log.debug("Closing the SAM stream -> I2P socket failed", e);
                    }

                    synchronized (_data) {
                        _data.clear();
                        _data.notifyAll();
                    }
                }
            }
        }

        /**
         * <p>Stop a SAM STREAM session socket sender gracefully: stop the
         * sender thread once all pending data has been sent.
         */
        @Override
        public void shutDownGracefully() {
            if (_log.shouldDebug())
                _log.debug("Stopping the stream sender -> Draining the queue first" +
                           " (ID: " + _id + ')');
            _shuttingDownGracefully = true;
        }

        /**
         * <p>Pumps pending outgoing data to the peer until the stream shuts down.
         */
        @Override
        public void run() {
            if (_log.shouldDebug()) _log.debug("Stream sender running (ID: " + _id + ')');
            ByteArray data = null;

            while (_stillRunning) {
                data = null;

                try {
                    synchronized (_data) {
                        if (!_data.isEmpty()) {
                            int formerSize = _dataSize;
                            data = _data.remove(0);
                            _dataSize -= data.getValid();

                            if ((formerSize >= SOCKET_HANDLER_BUF_SIZE) && (_dataSize < SOCKET_HANDLER_BUF_SIZE))
                                recv.notifyStreamSendBufferFree(_id);
                        } else if (_shuttingDownGracefully) {
                            /* No data left and shutting down gracefully?
                            If so, stop the sender. */
                            stopRunning();
                            break;
                        } else {
                            /* Wait for data. */
                            _data.wait(5000);
                        }
                    }

                    if (data != null) {
                        try {
                            _out.write(data.getData(), 0, data.getValid());

                            if (forceFlush) {
                                // I don't like doing this, but it clears the buffer issues
                                _out.flush();
                            }
                        } catch (IOException ioe) {
                            // ok, the stream failed, but the SAM client didn't

                            if (_log.shouldLog(Log.WARN))
                                _log.warn("Writing stream bytes to the peer failed -> Dropping the stream" +
                                          " (ID: " + _id + ")" + Log.errorWords(ioe));

                            removeSocketHandler(_id);

                            stopRunning();

                        } finally {
                            _cache.release(data, false);
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) { /* ignored */ }
            }

            synchronized (_data) {
                _data.clear();
            }
        }
    }

    /**
     * <p>Set a receive limit on a stream.
     *
     * @param id the SAM stream id whose reader gets the limit
     * @param limit the receive limit in bytes
     * @param nolimit true for unlimited
     * @return true if the limit was set, false if the reader was not found
     */
    @Override
    public boolean setReceiveLimit(int id, long limit, boolean nolimit) {
        SAMStreamSessionSocketReader reader = getSocketReader(id);

        if (reader == null) {
            if (_log.shouldLog(Log.WARN))
                _log.warn("Ignored a receive limit -> No stream with that id (ID: " + id + ')');

            return false;
        }

        ((SAMv2StreamSessionSocketReader) reader).setLimit(limit, nolimit);

        return true;
    }

    /**
     * <p>SAM STREAM socket reader, running in its own thread.  It forwards
     * forward data to/from an I2P socket.
     *
     */
    public class SAMv2StreamSessionSocketReader extends SAMv1StreamSessionSocketReader {
        /**
         * <p>True when the receive byte cap is not enforced.
         */
        protected boolean nolimit;
        /**
         * <p>Maximum bytes the reader may take before it blocks.
         */
        protected long limit;
        /**
         * <p>Bytes received from the peer so far on this stream.
         */
        protected long totalReceived;

        /**
         * <p>Create a new SAM STREAM session socket reader.
         *
         * @param s Socket to be handled
         * @param id Unique id assigned to the handler
         * @throws IOException never thrown here, since the constructor only forwards to the superclass
         */
        public SAMv2StreamSessionSocketReader(I2PSocket s, int id) throws IOException {
            super(s, id);
        }

        /**
         * <p>Applies a new receive byte cap and wakes a blocked reader.
         * @param limit the number of bytes the reader may take before it blocks
         * @param nolimit true to drop the byte cap entirely, false to enforce the limit
         */
        public void setLimit(long limit, boolean nolimit) {
            synchronized (runningLock) {
                this.limit = limit;
                this.nolimit = nolimit;
                runningLock.notifyAll();
            }
            if (_log.shouldDebug())
                _log.debug("Set a receive limit for a stream -> ID: " + id +
                           (nolimit ? " * No limit" : " * Limit: " + limit + " bytes"));
        }

        /**
         * <p>Reads from the socket and forwards the data to the client connection.
         */
        @Override
        public void run() {
            if (_log.shouldDebug()) _log.debug("Stream reader running (ID: " + id + ')');

            int read = -1;
            ByteBuffer data = ByteBuffer.allocate(SOCKET_HANDLER_BUF_SIZE);

            try {
                InputStream in = i2pSocket.getInputStream();

                while (stillRunning) {
                    synchronized (runningLock) {
                        while (stillRunning && (!nolimit && totalReceived >= limit)) {
                            try {
                                runningLock.wait();
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        if (!stillRunning) break;
                    }

                    data.clear();
                    try (ReadableByteChannel ch = Channels.newChannel(in)) {
                        read = ch.read(data);
                    }

                    if (read == -1) {
                        if (_log.shouldDebug()) _log.debug("Stream connection closed (ID: " + id + ')');
                        break;
                    }

                    totalReceived += read;
                    data.flip();
                    recv.receiveStreamBytes(id, data);
                }
            } catch (IOException e) {
                if (_log.shouldDebug())
                    _log.debug("Reading stream bytes failed -> The reader stops" +
                               " (ID: " + id + ")", e);
            }

            try {
                i2pSocket.close();
            } catch (IOException e) {
                if (_log.shouldDebug()) _log.debug("Closing the SAM stream -> I2P socket failed", e);
            }

            if (stillRunning) {
                removeSocketHandler(id);
                // FIXME: we need error reporting here!

                try {
                    recv.notifyStreamDisconnection(id, "OK", null);
                } catch (IOException e) {
                    if (_log.shouldDebug()) _log.debug("Sending the disconnection notice failed (ID: " + id + ")", e);
                }
            }

            if (_log.shouldDebug()) _log.debug("Stream reader stopped (ID: " + id + ')');
        }
    }
}
