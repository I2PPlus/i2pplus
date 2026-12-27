package net.i2p.sam;
/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.ByteArrayInputStream;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketManagerFactory;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Base64;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.ByteCache;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>SAM STREAM session — BOTH/CREATE/RECEIVE modes over an I2PSocketManager.
 * v1 bridge; v3 extends via "__v3__" direction to share the manager.
 *
 */
class SAMStreamSession implements SAMMessageSess {

    /** <p>Logger for this session's messages. */
    protected final Log _log;
    /** <p>Read buffer size for each socket reader. */
    protected final static int SOCKET_HANDLER_BUF_SIZE = 32768;
    /** <p>The receiver that decodes incoming SAM messages. */
    protected final SAMStreamReceiver recv;
    /** <p>The server this session belongs to. */
    protected final SAMStreamSessionServer server;
    /** <p>The socket manager used for outgoing connections. */
    protected final I2PSocketManager socketMgr;

    /** <p>Stream id → socket reader; Integer key, auto-negative ids for inbound. */
    private final HashMap<Integer,SAMStreamSessionSocketReader> handlersMap = new HashMap<>();
    /** <p>Stream id → sender for outbound data. */
    private final HashMap<Integer,StreamSender> sendersMap = new HashMap<>();

    /** <p>Counter for auto-generated negative stream ids. */
    private final AtomicInteger lastNegativeId = new AtomicInteger();

    /** <p>Whether this session may create outgoing connections. */
    protected final boolean canCreate;
    /** <p>Listen protocol. */
    private final int listenProtocol;
    /** <p>Listen port. */
    private final int listenPort;
    /** <p>Whether this is our own session, as opposed to a remote peer's. */
    protected final boolean _isOwnSession;

    /**
     * <p>Should we flush every time we get a STREAM SEND, or leave that up to
     * the streaming lib to decide?
     */
    protected final boolean forceFlush;

    /** <p>Config key for flushing on every STREAM SEND. */
    public static final String PROP_FORCE_FLUSH = "sam.forceFlush";
    /** <p>Default for {@link #PROP_FORCE_FLUSH}. */
    public static final String DEFAULT_FORCE_FLUSH = "false";

    /**
     * <p>Create a new SAM STREAM session.
     * <p>
     * Caller MUST call {@link #start()}.
     *
     * @param dest Base64-encoded destination and private keys,
     * and optional offline signature section (same format as PrivateKeyFile)
     * @param dir Session direction ("RECEIVE", "CREATE" or "BOTH") or "__v3__" if extended by SAMv3StreamSession
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws SAMException if dir names no known direction, if {@code i2cp.tcp.port} is
     * not a number, or if the I2P session cannot be created
     */
    public SAMStreamSession(String dest, String dir, Properties props,
                            SAMStreamReceiver recv) throws SAMException {
        this(new ByteArrayInputStream(Base64.decode(dest)), dir, props, recv);
    }

    /**
     * <p>Create a new SAM STREAM session.
     * <p>
     * Caller MUST call start().
     *
     * @param destStream Input stream containing the binary destination and private keys,
     * and optional offline signature section (same format as PrivateKeyFile)
     * @param dir Session direction ("RECEIVE", "CREATE" or "BOTH") or "__v3__" if extended by SAMv3StreamSession
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws SAMException if dir names no known direction, if {@code i2cp.tcp.port} is
     * not a number, or if the I2P session cannot be created
     */
    protected SAMStreamSession(InputStream destStream, String dir,
                               Properties props,  SAMStreamReceiver recv) throws SAMException {
        this.recv = recv;
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());

        boolean canReceive;
        boolean startAcceptor;
        if (dir.equals("BOTH")) {
            canCreate = true;
            canReceive = true;
            startAcceptor = true;
        } else if (dir.equals("__v3__")) {
            // we are super to SAMv3StreamSession, don't start thread, he handles it
            canCreate = true;
            canReceive = true;
            startAcceptor = false;
        } else if (dir.equals("CREATE")) {
            canCreate = true;
            canReceive = false;
            startAcceptor = false;
        } else if (dir.equals("RECEIVE")) {
            canCreate = false;
            canReceive = true;
            startAcceptor = true;
        } else {
            _log.error("Building the stream session failed -> An unknown direction" +
                       " (Direction: " + dir + ')');
            throw new SAMException("BUG! Wrong direction specified!");
        }

        if (_log.shouldDebug())
            _log.debug("Creating a SAM stream session");

        Properties allprops = (Properties) System.getProperties().clone();
        allprops.putAll(props);

        String i2cpHost = allprops.getProperty(I2PClient.PROP_TCP_HOST, "127.0.0.1");
        int i2cpPort = I2PClient.DEFAULT_LISTEN_PORT;
        String sport = allprops.getProperty(I2PClient.PROP_TCP_PORT);
        if (sport != null) {
            try {
                i2cpPort = Integer.parseInt(sport);
            } catch (NumberFormatException nfe) {
                throw new SAMException("Invalid I2CP port specified [" + sport + "]");
            }
        }
        if (!canReceive)
            allprops.setProperty("i2cp.dontPublishLeaseSet", "true");
        String name = allprops.getProperty("inbound.nickname");
        if (name == null || name.trim().isEmpty()) {
            name = this instanceof MasterSession ? "SAMMuxClnt" : "SAMTCPClnt";
            allprops.setProperty("inbound.nickname", name);
        }
        String name2 = allprops.getProperty("outbound.nickname");
        if (name2 == null || name2.trim().isEmpty())
            allprops.setProperty("outbound.nickname", name);

        _isOwnSession = true;
        if (_log.shouldDebug())
            _log.debug("Creating the I2P socket manager");
        try {
            // we do it this way so we get exceptions
            socketMgr = I2PSocketManagerFactory.createDisconnectedManager(destStream,
                                                            i2cpHost, i2cpPort, allprops);
            socketMgr.getSession().connect();
        } catch (I2PSessionException ise) {
            throw new SAMException("Error creating I2PSocketManager: " + ise.getMessage(), ise);
        }

        socketMgr.addDisconnectListener(new DisconnectListener());

        forceFlush = Boolean.parseBoolean(allprops.getProperty(PROP_FORCE_FLUSH, DEFAULT_FORCE_FLUSH));

        listenProtocol = I2PSession.PROTO_STREAMING;
        listenPort = I2PSession.PORT_ANY;

        if (startAcceptor) {
            server = new SAMStreamSessionServer();
        } else {
            server = null;
        }
    }

    /**
     * <p>Create a new SAM STREAM session on an existing socket manager.
     * v3 only.
     *
     * @param mgr the socket manager owning the session's listening sockets
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @param listenport port for the listener, 1-65535 or PORT_ANY (0) for all
     * @since 0.9.25
     */
    protected SAMStreamSession(I2PSocketManager mgr, Properties props, SAMStreamReceiver recv, int listenport) {
        this.recv = recv;
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        if (_log.shouldDebug())
            _log.debug("Creating a SAM stream session");
        canCreate = true;
        Properties allprops = (Properties) System.getProperties().clone();
        allprops.putAll(props);
        _isOwnSession = false;
        socketMgr = mgr;
        socketMgr.addDisconnectListener(new DisconnectListener());
        forceFlush = Boolean.parseBoolean(allprops.getProperty(PROP_FORCE_FLUSH, DEFAULT_FORCE_FLUSH));
        listenProtocol = I2PSession.PROTO_STREAMING;
        listenPort = listenport;
        server = null;
    }

    /**
     * <p>Start the SAM STREAM session server, if applicable.
     *
     * @since 0.9.25
     */
    public void start() {
        if (server != null) {
            Thread t = new I2PAppThread(server, "SAMStrmSrv");
            t.start();
        }
    }

    /**
     * <p>Get the I2CP protocol for this session's listener.
     *
     * @return the I2CP protocol
     * @since 0.9.25
     */
    public int getListenProtocol() {
        return listenProtocol;
    }

    /**
     * <p>Get the port for this session's listener.
     *
     * @return the listen port
     * @since 0.9.25
     */
    public int getListenPort() {
        return listenPort;
    }

    /** <p>Closes SAM session when the underlying I2P manager disconnects. */
    protected class DisconnectListener implements I2PSocketManager.DisconnectListener {
        /**
         * <p>
         * The enclosing SAMStreamSession is what {@link #sessionDisconnected()} closes; this inner
         * class adds no state, and the compiler supplies the outer instance.
         */
        protected DisconnectListener() {}

        /** <p>I2P manager disconnected — close all handlers and session. */
        public void sessionDisconnected() {
            close();
        }
    }

    /**
     * <p>Get the SAM STREAM session Destination.
     *
     * @return The SAM STREAM session Destination.
     */
    public Destination getDestination() {
        return socketMgr.getSession().getMyDestination();
    }

    /**
     * <p>Connect the SAM STREAM session to the specified Destination.
     *
     * @param id Unique id for the connection
     * @param dest Base64-encoded Destination to connect to
     * @param props Options to be used for connection
     *
     * @return true if successful
     * @throws DataFormatException if the destination is not valid, including a
     *                             base32 address with no leaseset
     * @throws SAMInvalidDirectionException if trying to connect through a
     * receive-only session
     * @throws ConnectException if the destination refuses connections
     * @throws NoRouteToHostException if the destination can't be reached
     * @throws InterruptedIOException if the connection timeouts
     * @throws I2PException if there's another I2P-related error
     * @throws IOException if the connection fails for a reason not covered by
     * the more specific subclasses listed above
     */
    public boolean connect ( int id, String dest, Properties props ) throws I2PException, SAMInvalidDirectionException, IOException {
        if (!canCreate) {
            if (_log.shouldDebug())
                _log.debug("Rejected a stream connect -> This session only receives");
            throw new SAMInvalidDirectionException("Trying to create connections through a receive-only session");
        }

        if (checkSocketHandlerId(id)) {
            if (_log.shouldDebug())
                _log.debug("Rejected a stream connect -> That id is already in use (ID: " + id + ")");
            return false;
        }

        Destination d = destForConnect(dest);

        I2PSocketOptions opts = socketMgr.buildOptions(props);
        if (props.getProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT) == null)
            opts.setConnectTimeout((long) 60 * 1000);

        if (_log.shouldDebug())
            _log.debug("Connecting a stream -> ID: " + id + " * To: " + SAMUtils.destLabel(d));

    // blocking connection (SAMv1)

        I2PSocket i2ps = socketMgr.connect(d, opts);

        createSocketHandler(i2ps, id);

    recv.notifyStreamOutgoingConnection ( id, "OK", null );

        return true;
    }

    /**
     * <p>Send bytes through a SAM STREAM session.
     *
     * @param id stream id the bytes are sent on
     * @param in supplies the bytes to send; exactly size bytes are read from it
     * @param size Count of bytes to send
     * @return True if the data was queued for sending, false otherwise
     * @throws IOException if the bytes cannot be read from in or written to the
     *                     connection
     */
    public boolean sendBytes(int id, InputStream in, int size) throws IOException {
        StreamSender sender = getSender(id);

        if (sender == null) {
            if (_log.shouldWarn())
                _log.warn("Sending stream bytes failed -> No handler for that id (ID: " + id + ")");
            // even though it failed, we need to read those bytes!
            for (int i = 0; i < size; i++) {
                int c = in.read();
                if (c == -1)
                    break;
            }
            return false;
        }

        sender.sendBytes(in, size);
        return true;
    }

    /**
     * <p>Lookup a destination through the I2CP session.
     * Blocking.
     *
     * @param name Base64 or b32 destination name to look up
     * @return the Destination or null
     * @since 0.9.69
     */
    public Destination lookupDest(String name) throws I2PSessionException {
        return SAMMessageSession.lookupDest(socketMgr.getSession(), name);
    }

    /**
     * <p>Resolve the destination a stream connect is going to. A base32 address
     * is looked up through the session rather than the router's naming service,
     * so the leaseset comes back over the client's own tunnels and is cached in
     * the client's netdb: the router-side lookup would use the router's tunnels,
     * would tell the router (and whoever it asks) which name the client is
     * dialing, and would leave a destination reachable only over the client's
     * tunnels unresolvable.
     *
     * @param session the I2P session whose tunnels perform the lookup
     * @param dest a base32 address, a full base64 destination, or a hostname
     * @return the destination to connect to, never null
     * @throws DataFormatException if the base32 address has no leaseset, the
     *                             lookup does not complete, or the destination
     *                             string is not valid at all
     * @since 0.9.72+
     */
    static Destination destForConnect(I2PSession session, String dest) throws DataFormatException {
        if (SAMUtils.isB32Address(dest)) {
            Destination d;
            try {
                d = SAMMessageSession.lookupDest(session, dest);
            } catch (I2PSessionException e) {
                DataFormatException dfe = new DataFormatException(SAMUtils.LEASESET_LOOKUP_FAILED + dest);
                dfe.initCause(e);
                throw dfe;
            }
            if (d == null)
                throw new DataFormatException(SAMUtils.LEASESET_NOT_FOUND + dest);
            return d;
        }
        return SAMUtils.getDest(dest);
    }

    /**
     * <p>Resolve the destination of a stream connect on this session, looking a
     * base32 address up over the client's own tunnels.
     *
     * @param dest a base32 address, a full base64 destination, or a hostname
     * @return the destination to connect to, never null
     * @throws DataFormatException if the base32 address has no leaseset, the
     *                             lookup does not complete, or the destination
     *                             string is not valid at all
     * @see #destForConnect(I2PSession, String)
     * @since 0.9.72+
     */
    Destination destForConnect(String dest) throws DataFormatException {
        return destForConnect(socketMgr.getSession(), dest);
    }

    /**
     * <p>Close a SAM STREAM session.
     *
     */
    public void close() {
        if (server != null) {
            server.stopRunning();
        }
        removeAllSocketHandlers();
        recv.stopStreamReceiving();
        if (_isOwnSession)
            socketMgr.destroySocketManager();
    }

    /**
     * <p>Is the underlying streaming socket manager destroyed?
     *
     * @return true if the underlying socket manager has been destroyed
     * @since 0.9.61
     */
    public boolean isDestroyed() { return socketMgr.isDestroyed(); }

    /**
     * <p>Close a connection managed by the SAM STREAM session.
     *
     * @param id connection id of the handler to remove
     * @return true on success
     */
    public boolean closeConnection(int id) {
        if (!checkSocketHandlerId(id)) {
            if (_log.shouldDebug())
                _log.debug("Closing a stream failed -> No stream with that id (ID: " + id + ")");
            return false;
        }
        removeSocketHandler(id);

        return true;
    }

    /**
     * <p>Sending bytes is not supported in a STREAM or MASTER session; always throws.
     * @throws I2PSessionException always, since sending bytes is unsupported
     * @since 0.9.25 moved from subclass SAMv3StreamSession to implement SAMMessageSess
     */
    public boolean sendBytes(String s, byte[] b, int pr, int fp, int tp) throws I2PSessionException {
        throw new I2PSessionException("Unsupported in STREAM or MASTER session");
    }

    /**
     * <p>Sending bytes is not supported in a STREAM or MASTER session; always throws.
     * @throws I2PSessionException always, since sending bytes is unsupported
     * @since 0.9.25
     */
    public boolean sendBytes(String s, byte[] b, int pr, int fp, int tp,
                             boolean sendLeaseSet, int sendTags,
                             int tagThreshold, int expiration)
                                 throws I2PSessionException {
        throw new I2PSessionException("Unsupported in STREAM or MASTER session");
    }

    /**
     * <p>Create a new SAM STREAM session socket handler, detaching its thread.
     *
     * @param s Socket to be handled
     * @param id Socket id, or 0 if it must be auto-generated
     *
     * @return An id associated to the socket handler
     */
    protected int createSocketHandler ( I2PSocket s, int id ) {
        SAMStreamSessionSocketReader reader;
        StreamSender sender;
        if (id == 0) {
            id = createUniqueId();
        }

        try {
            reader = newSAMStreamSessionSocketReader(s, id);
            sender = newStreamSender(s, id);
        } catch (IOException e) {
            _log.error("Creating the SAM stream handlers failed", e);
            recv.stopStreamReceiving();
            return 0;
        }

        synchronized (handlersMap) {
            handlersMap.put(Integer.valueOf(id), reader);
            sendersMap.put(Integer.valueOf(id), sender);
        }

        I2PAppThread t = new I2PAppThread(reader, "SAMStrmRX" + ThreadNames.seq(id));
        t.start();
        t = new I2PAppThread(sender, "SAMStrmTX" + ThreadNames.seq(id));
        t.start();

        return id;
    }

    /**
     * <p>Create a unique id, always negative.
     *
     * @return the new unique handler id
     */
    private int createUniqueId() {
        return lastNegativeId.decrementAndGet();
    }

    /**
     * <p>Get a SAM STREAM session socket handler.
     *
     * @param id the connection's handler id
     * @return the socket reader for that id, or null if none is registered
     */
    protected SAMStreamSessionSocketReader getSocketReader ( int id ) {
        synchronized (handlersMap) {
            return handlersMap.get(Integer.valueOf(id));
        }
    }
    /**
     * <p>Look up stream sender by connection id.
     *
     * @param id the connection's handler id
     * @return the sender for that id, or null if none is registered
     */
    private StreamSender getSender(int id) {
        synchronized (handlersMap) {
            return sendersMap.get(Integer.valueOf(id));
        }
    }

    /**
     * <p>Check whether a SAM STREAM session socket handler id is still in use.
     *
     * @param id Handler id
     * @return True if in use
     */
    protected boolean checkSocketHandlerId ( int id ) {
        synchronized (handlersMap) {
            return (!(handlersMap.get(Integer.valueOf(id)) == null));
        }
    }

    /**
     * <p>Remove and gracefully close a SAM STREAM session socket handler.
     *
     * @param id Handler id to be removed
     */
    protected void removeSocketHandler ( int id ) {
        SAMStreamSessionSocketReader reader;
        StreamSender sender;

        synchronized (handlersMap) {
            Integer iid = Integer.valueOf(id);
            reader = handlersMap.remove(iid);
            sender = sendersMap.remove(iid);
        }

        if (reader != null)
            reader.stopRunning();
        if (sender != null)
            sender.shutDownGracefully();
        if (_log.shouldDebug())
            _log.debug("Removed the stream handlers -> Closed gracefully (ID: " + id + ")");
    }

    /**
     * <p>Remove and hard close all the socket handlers managed by this SAM
     * STREAM session.
     *
     */
    private void removeAllSocketHandlers() {
        synchronized (handlersMap) {
            for (Map.Entry<Integer, SAMStreamSessionSocketReader> e : handlersMap.entrySet()) {
                 Integer id = e.getKey();
                 e.getValue().stopRunning();
                 StreamSender s = sendersMap.get(id);
                 if (s != null)
                     s.shutDownGracefully();
            }
            handlersMap.clear();
            sendersMap.clear();
        }
    }

    /**
     * <p>SAM STREAM session server, running in its own thread.  It will
     * wait for incoming connections from the I2P network.
     *
     */
    public class SAMStreamSessionServer implements Runnable {

        /** <p>Lock for server running state. */
        private final Object runningLock = new Object();
        /** <p>Cleared to tell the reader thread to stop. */
        private volatile boolean stillRunning = true;

        /** <p>Server socket. */
        private final I2PServerSocket serverSocket;

        /**
         * <p>Create a new SAM STREAM session server.
         *
         */
        public SAMStreamSessionServer() {
            if (_log.shouldDebug())
                _log.debug("Creating the SAM stream accept loop");

            serverSocket = socketMgr.getServerSocket();
        }

        /**
         * <p>Stop a SAM STREAM session server.
         *
         */
        public void stopRunning() {
            if (_log.shouldDebug())
                _log.debug("Stopping the SAM stream accept loop");
            synchronized (runningLock) {
                if (stillRunning) {
                    stillRunning = false;
                    try {
                        serverSocket.close();
                    } catch (I2PException e) {
                        _log.error("Closing the SAM stream server socket failed", e);
                    }
                }
            }
        }

        /**
         * <p>Accepts incoming connections and serves them until the session closes.
         */
        public void run() {
            if (_log.shouldDebug())
                _log.debug("SAM stream accept loop running");
            I2PSocket i2ps;

            while (stillRunning) {
                try {
                    i2ps = serverSocket.accept();
                    if (i2ps == null)
                        break;

                    int id = createSocketHandler(i2ps, 0);
                    if (id == 0) {
                        _log.error("Accepted an incoming stream -> No handler could be created");
                        i2ps.reset();
                        continue;
                    }

                    if (_log.shouldDebug())
                        _log.debug("Accepted an incoming stream -> New stream (ID: " + id + ")");

                    recv.notifyStreamIncomingConnection ( id, i2ps.getPeerDestination() );
                } catch (I2PException e) {
                    if (_log.shouldDebug())
                        _log.debug("SAM stream accept loop failed -> Session stops accepting", e);
                    break;
                } catch (IOException e) {
                    if (_log.shouldDebug())
                        _log.debug("SAM stream accept loop failed -> Session stops accepting", e);
                    break;
                }
            }

            try {
                serverSocket.close(); // In case it wasn't closed, yet
            } catch (I2PException e) {
                if (_log.shouldDebug())
                    _log.debug("Closing the SAM stream -> Server socket failed", e);
            }

            close();

            if (_log.shouldDebug())
                _log.debug("SAM stream accept loop stopped");
        }

    }

    /**
     * <p>Set a receive limit for a stream.
     * Protocol v1 does not support this.
     *
     * @param id stream id the limit would apply to; ignored
     * @param limit the receive limit
     * @param nolimit true for no limit
     * @return always false
     */
    boolean setReceiveLimit ( int id, long limit, boolean nolimit ) {
        if (_log.shouldDebug())
            _log.debug("Protocol v1 does not support a receive limit for streams");
    return false;
    }

    /**
     * <p>Reads bytes off one tunnel socket and pushes them to the SAM client,
     * running in its own thread. Declared static: this base reader holds no
     * reference to the enclosing SAMStreamSession instance, so it does not need
     * an implicit outer handle.
     */
    public static class SAMStreamSessionSocketReader implements Runnable {

        /** <p>The tunnel socket this reader drains. */
        protected final I2PSocket i2pSocket;

        /** <p>Guards the run loop's state against a concurrent stop. */
        protected final Object runningLock = new Object();

        /** <p>Guarded by runningLock; cleared on stop. */
        protected volatile boolean stillRunning = true;

        /** <p>Stream id for this reader. */
        protected final int id;

        /**
         * <p>Create a new SAM STREAM session socket reader.
         *
         * @param s Socket to be handled
         * @param id Unique id assigned to the handler
         */
        public SAMStreamSessionSocketReader ( I2PSocket s, int id ) {
            i2pSocket = s;
            this.id = id;
    }

        /**
         * <p>Stop a SAM STREAM session socket reader thread immediately.
         */
        public void stopRunning() { /* no-op */ }

        /**
         * <p>Run the socket reader loop.
         */
        @Override
        public void run() { /* no-op */ }

    }

    /**
     * <p>Create a new SAM STREAM session socket reader.
     *
     * @param s Socket to be handled
     * @param id Unique id assigned to the handler
     * @return the socket reader
     * @throws IOException if the socket reader cannot be created
     */
    protected SAMStreamSessionSocketReader
      newSAMStreamSessionSocketReader ( I2PSocket s, int id ) throws IOException {
        return new SAMv1StreamSessionSocketReader ( s, id );
    }

    /**
     * <p>SAMv1StreamSessionSocketReader.
     */
    public class SAMv1StreamSessionSocketReader extends SAMStreamSessionSocketReader {
        /**
         * <p>Create a new SAM STREAM session socket reader.
         *
         * @param s Socket to be handled
         * @param id Unique id assigned to the handler
         * @throws IOException if the reader for that socket cannot be created
         */

        public SAMv1StreamSessionSocketReader ( I2PSocket s, int id ) throws IOException {
            super(s, id);
            if (_log.shouldDebug())
                _log.debug("Starting a stream reader (ID: " + id + ")");
        }

        /**
         * <p>Stop a SAM STREAM session socket reader thead immediately.
         *
         */
        @Override
        public void stopRunning() {
            if (_log.shouldDebug())
                _log.debug("Stopping the stream reader (ID: " + id + ")");
            synchronized (runningLock) {
                if (stillRunning) {
                    stillRunning = false;
                }
                runningLock.notifyAll();
            }
        }

        /**
         * <p>Reads from the socket, forwarding bytes to the client until it ends.
         */
        @Override
        public void run() {
            if (_log.shouldDebug())
                _log.debug("Stream reader running (ID: " + id + ")");

            int read = -1;
            ByteBuffer data = ByteBuffer.allocate(SOCKET_HANDLER_BUF_SIZE);

            try {
                InputStream in = i2pSocket.getInputStream();

                while (stillRunning) {
                    (data).clear();
                    try (ReadableByteChannel ch = Channels.newChannel(in)) {
                        read = ch.read(data);
                    }
                    if (read == -1) {
                        if (_log.shouldDebug())
                            _log.debug("Stream connection closed (ID: " + id + ")");
                        break;
                    }
                    // not ByteBuffer to avoid Java 8/9 issues with flip()
                    (data).flip();
                    recv.receiveStreamBytes(id, data);
                }
            } catch (IOException e) {
                if (_log.shouldDebug())
                    _log.debug("Receiving SAM stream bytes failed", e);
            }

            try {
                i2pSocket.close();
            } catch (IOException e) {
                if (_log.shouldDebug())
                    _log.debug("Closing the SAM stream -> I2P socket failed", e);
            }

            if (stillRunning) {
                removeSocketHandler(id);
                // FIXME: we need error reporting here!
                try {
                    recv.notifyStreamDisconnection(id, "OK", null);
                } catch (IOException e) {
                    if (_log.shouldDebug())
                        _log.debug("Sending the disconnection notice failed (ID: " + id + ")", e);
                }
            }

            if (_log.shouldDebug())
                _log.debug("Stream reader stopped (ID: " + id + ")");
        }
    }

        /**
         * <p>Lets us push data through the stream without blocking, even after
         * exceeding the I2PSocket's buffer.
         */
        protected static abstract class StreamSender implements Runnable {

            /**
             * <p>Stream id assigned by the client for this sender.
             */
            protected final int _id;
            /**
             * <p>i2pSocket.
             */
            protected final I2PSocket i2pSocket;

            /**
             * <p>Create a new StreamSender.
             *
             * @param s the I2PSocket to write to
             * @param id the stream id
             * @throws IOException if the output stream cannot be obtained
             */
            public StreamSender ( I2PSocket s, int id ) throws IOException {
            _id = id;
            i2pSocket = s;
    }

        /**
         * <p>Send bytes through the SAM STREAM session socket sender.
         *
         * @param in Data input stream
         * @param size Count of bytes to send
         * @throws IOException if the client didnt provide enough data
         */
        public abstract void sendBytes ( InputStream in, int size ) throws IOException;

        /**
         * <p>Stop a SAM STREAM session socket sender thread immediately.
         *
         */
        public abstract void stopRunning();

        /**
         * <p>Stop a SAM STREAM session socket sender gracefully: stop the
         * sender thread once all pending data has been sent.
         */
        public abstract void shutDownGracefully();

        /**
         * <p>Writes the sender's queued payloads to the peer; each subclass implements it.
         */
        public abstract void run();
    }

    /**
     * <p>Creates the sender that writes this socket's outgoing data.
     *
     * @param s the I2PSocket the sender writes to
     * @param id the stream id assigned by the client
     * @return a sender bound to the socket and id
     * @throws IOException if the socket output stream cannot be obtained
     */
    protected StreamSender newStreamSender ( I2PSocket s, int id ) throws IOException {
      return new V1StreamSender ( s, id );
    }

    /** <p>SAM V1 stream session sender. */
    private class V1StreamSender extends StreamSender {
        /** <p>Pending outbound data buffers. */
        private final List<ByteArray> _data;
        /** <p>Byte cache for packet buffers. */
        private final ByteCache _cache;
        /** <p>Output stream for the I2P socket. */
        private final OutputStream _out;
        /** <p>Still running. */
        private volatile boolean _stillRunning;
        /** <p>Shutting down gracefully. */
        private volatile boolean _shuttingDownGracefully;
        /** <p>Lock for sender running state. */
        private final Object runningLock = new Object();

    /**
     * <p>V1StreamSender.
     *
     * @param s the socket to send stream data over
     * @param id the connection's handler id
     * @throws IOException if the socket's output stream cannot be opened
     */
    public V1StreamSender ( I2PSocket s, int id ) throws IOException {
        super ( s, id );
            _data = new ArrayList<>(1);
            _cache = ByteCache.getInstance(4, 32*1024);
            _out = s.getOutputStream();
            _stillRunning = true;
        }

        /**
         * <p>Send bytes through the SAM STREAM session socket sender.
         *
         * @throws IOException if the client didnt provide enough data
         */
        @Override
        public void sendBytes(InputStream in, int size) throws IOException {
            if (_log.shouldDebug())
                _log.debug("Queueing stream bytes -> Size: " + size + " bytes * ID: " + _id);

            ByteArray ba = _cache.acquire();
            int read = DataHelper.read(in, ba.getData(), 0, size);
            if (read != size)
                throw new IOException("Insufficient data from the SAM client (" + read + "/" + size + ")");

            ba.setValid(read);
            synchronized (_data) {
                _data.add(ba);
                _data.notifyAll();
            }
        }

        /**
         * <p>Stop a SAM STREAM session socket sender thread immediately.
         *
         */
        @Override
        public void stopRunning() {
            if (_log.shouldDebug())
                _log.debug("Stopping the stream sender (ID: " + _id + ")");
            synchronized (runningLock) {
                if (_stillRunning) {
                    _stillRunning = false;
                    try {
                        i2pSocket.close();
                    } catch (IOException e) {
                        if (_log.shouldDebug())
                            _log.debug("Closing the SAM stream -> I2P socket failed", e);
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
                _log.debug("Stopping the stream sender -> Draining the queue first (ID: " + _id + ")");
            _shuttingDownGracefully = true;
        }

        /**
         * <p>Writes queued payloads to the peer until the sender is stopped.
         */
        @Override
        public void run() {
            if (_log.shouldDebug())
                _log.debug("Stream sender running (ID: " + _id + ")");
            ByteArray data = null;
            while (_stillRunning) {
                data = null;
                try {
                    synchronized (_data) {
                        if (!_data.isEmpty()) {
                            data = _data.remove(0);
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
                            if (_log.shouldWarn())
                                _log.warn("Writing stream bytes to the peer failed -> Dropping the stream" +
                                          " (ID: " + _id + ")" + Log.errorWords(ioe));

                            removeSocketHandler(_id);
                            stopRunning();

                        } finally {
                            _cache.release(data);
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (_data) {
                _data.clear();
            }
        }
    }
}
