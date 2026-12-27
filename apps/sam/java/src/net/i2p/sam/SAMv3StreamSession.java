/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

package net.i2p.sam;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.security.GeneralSecurityException;
import java.util.Properties;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;

/**
 * <p>SAMv3 STREAM session class.
 * <p>
 * Manages I2P streaming connections via the SAM v3 bridge. Supports
 * three modes: outgoing CONNECT, incoming ACCEPT (via a queue fed by
 * {@link MasterSession}), and FORWARD (proxy to a local host:port).
 * <p>
 * For subsessions created under a {@link MasterSession}, incoming
 * I2P sockets are placed on {@link #_acceptQueue} by the master's
 * acceptor thread and consumed by dedicated per-subsession accept
 * threads. This decouples the I2P accept loop from the per-client
 * SAM handler and allows multiple concurrent ACCEPT commands.
 *
 * @since 0.9.25
 */
class SAMv3StreamSession extends SAMStreamSession implements Session {

    /** <p>Buffer size for the stream forwarding, in bytes. */
    private static final int BUFFER_SIZE = 4096;
    /** <p>Largest accept queue allowed. */
    private static final int MAX_ACCEPT_QUEUE = 16384;
    /** <p>Seconds to wait for a queued socket before returning null. */
    private static final int ACCEPT_POLL_TIMEOUT_SECS = 60;

    /** <p>Lock for the socket server state. */
    private final Object socketServerLock = new Object();
    /** <p>This is ONLY set for FORWARD, not for ACCEPT. */
    private I2PServerSocket socketServer;
    /**
     * <p>Threads blocked waiting for an incoming socket, acceptor or forwarder,
     * so {@link #close()} can release every one of them with a poison socket.
     */
    private final AtomicInteger _acceptors = new AtomicInteger();
    /** <p>For subsession only, null otherwise. */
    private final LinkedBlockingQueue<I2PSocket> _acceptQueue;

    /** <p>Shared factory for the SSL forwarder sockets. */
    private static I2PSSLSocketFactory sslSocketFactory;

    /** <p>Nickname of the session, for the logs. */
    private final String nick;

    /**
     * <p>Return the nickname this session is registered under.
     * @return the nick, the name the client registered this STREAM session under
     */
    public String getNick() {
        return nick;
    }

    /**
     * <p>Create a new SAM STREAM session, according to information
     * registered with the given nickname
     * <p>
     * Caller MUST call start().
     *
     * @param login the nickname this session is registered under
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws SAMException if the destination or properties read from the record
     *                      name no known direction or cannot build a session, or
     *                      if the nickname is no longer registered
     */
    public SAMv3StreamSession(String login) throws IOException, DataFormatException, SAMException {
        this(getRec(login), login);
    }

    /**
     * <p>Builds a STREAM session from a record already looked up, so the
     * destination, the properties and the handler all come from one registration.
     * <p>
     * The nickname used to be read out of the sessions map three times, once for
     * each of the superclass arguments that needs it, so a record destroyed in
     * between threw a NullPointerException out of a constructor whose callers only
     * handle SAMException, and a session destroyed and re-created under the same
     * nickname in between built this session out of parts of two records.
     * <p>
     * Caller MUST call start().
     *
     * @param rec the registered session record to build from
     * @param login the nickname this session is registered under
     * @throws SAMException if the recorded destination names no known direction or
     *                      cannot build a session
     */
    private SAMv3StreamSession(SessionRecord rec, String login) throws SAMException {
        super(rec.getDest(), "__v3__", rec.getProps(), rec.getHandler());
        this.nick = login;
        _acceptQueue = null;
    }

    /**
     * <p>The session record registered under the nickname.
     * <p>
     * Package-visible for testing.
     *
     * @param login the nickname the session was registered under
     * @return the registered session record, never null because a missing one is
     *         thrown rather than returned
     * @throws SAMException if the nickname is not registered
     * @since 0.9.72+
     */
    static SessionRecord getRec(String login) throws SAMException {
        SessionRecord rec = getDB().get(login);
        if (rec == null)
            throw new SAMException("Record disappeared for nickname : \"" + login + "\"");
        return rec;
    }

    /**
     * <p>Build a Stream Session on an existing I2P session
     * registered with the given nickname
     * <p>
     * Caller MUST call start().
     *
     * @param login nickname of the session
     * @param props STREAM command arguments, read by the superclass
     * @param handler handler used to send STREAM replies back to the client
     * @param mgr socket manager used to create the stream sockets
     * @param listenPort local port to accept on, 0 for any port
     * @since 0.9.25
     */
    public SAMv3StreamSession(
            String login, Properties props, SAMv3Handler handler, I2PSocketManager mgr, int listenPort) {
        super(mgr, props, handler, listenPort);
        this.nick = login;
        _acceptQueue = new LinkedBlockingQueue<>(MAX_ACCEPT_QUEUE);
    }

    /**
     * <p>Put a socket on the accept queue. Called by
     * {@code MasterSession.StreamAcceptor} when an I2P connection arrives
     * and matches this subsession's listen protocol and port.
     * <p>
     * Only for subsessions created with the 5-arg constructor;
     * the 1-arg constructor sets {@link #_acceptQueue} to null and
     * this method throws {@link IllegalStateException}.
     *
     * @param sock the accepted I2P socket
     * @return true if queued; false if the queue is full (caller must
     *         reset the socket)
     * @throws IllegalStateException if called on a non-subsession
     * @since 0.9.25
     */
    public boolean queueSocket(I2PSocket sock) {
        if (_acceptQueue == null) throw new IllegalStateException();
        return _acceptQueue.offer(sock);
    }

    /**
     * <p>Return how many accepted sockets are waiting to be handed to the client.
     *
     * @return the number of sockets waiting in the accept queue, 0 if not a subsession
     */
    public int getAcceptQueueSize() {
        return _acceptQueue != null ? _acceptQueue.size() : 0;
    }

    /**
     * <p>Take a socket from the accept queue, with a timeout to avoid
     * indefinite blocking on stale connections. Under heavy tracker
     * traffic, sockets may accumulate faster than the client can
     * consume them. A timeout ensures the acceptor thread can check
     * for shutdown and avoid leaking threads on idle sessions.
     *
     * @return the next queued socket, or null if the queue is empty
     *         after the timeout (caller must handle null). A subsession's
     *         close() puts a {@link PoisonSocket} here to end the waiter,
     *         recognized by {@code getPort() == PoisonSocket.POISON}.
     * @throws ConnectException if the thread is interrupted
     * @since 0.9.25
     */
    private I2PSocket acceptSocket() throws ConnectException {
        if (_acceptQueue == null) throw new IllegalStateException();
        try {
            return _acceptQueue.poll(ACCEPT_POLL_TIMEOUT_SECS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            ConnectException ce = new ConnectException("interrupted");
            ce.initCause(ie);
            throw ce;
        }
    }

    /**
     * <p>True if the socket is the end-of-queue marker a closed session leaves
     * behind, which is how an acceptor or a forwarder learns the session is gone.
     *
     * @param sock the socket taken from the accept queue, or null after a poll timeout
     * @return true if the queue is telling this thread to stop
     * @since 0.9.72+
     */
    static boolean isPoison(I2PSocket sock) {
        return sock != null && sock.getPort() == PoisonSocket.POISON;
    }

    /**
     * <p>How many markers {@link #close()} must offer so nobody is left blocked in
     * {@link #acceptSocket()}: one for each thread waiting now, plus one for a
     * thread that is about to enter the poll.
     *
     * @param waiters threads counted in {@link #_acceptors}, zero or more
     * @return the markers to offer, always more than the number of waiters
     * @since 0.9.72+
     */
    static int poisonCount(int waiters) {
        return waiters + 1;
    }

    /**
     * <p>Get the global sessions database shared by all SAM handlers.
     *
     * @return the sessions database
     */
    public static SessionsDB getDB() {
        return SAMv3Handler.sSessionsHash;
    }

    /**
     * <p>Resolve the destination a connect is going to. A base32 address is looked
     * up through this session instead of the router's naming service, so the
     * router fetches the lease set over our client tunnels and caches it in our
     * netdb - its own lookup would use the router's tunnels and leave ours
     * without it.
     *
     * @param dest a base32 address, a full base64 destination, or a hostname
     * @return the destination to connect to, never null
     * @throws DataFormatException if the base32 address has no lease set, the
     *                             lookup does not complete, or the destination
     *                             string is not valid at all
     * @since 0.9.72+
     */
    private Destination destForConnect(String dest) throws DataFormatException {
        if (SAMUtils.isB32Address(dest)) {
            Destination d;
            try {
                d = lookupDest(dest);
            } catch (I2PSessionException e) {
                DataFormatException dfe = new DataFormatException("Lease set lookup failed: " + dest);
                dfe.initCause(e);
                throw dfe;
            }
            if (d == null)
                throw new DataFormatException("Lease set not found: " + dest);
            return d;
        }
        return SAMUtils.getDest(dest);
    }

    /**
     * <p>Initiate an async STREAM CONNECT.  Validates parameters synchronously,
     * unregisters from the pool, then hands the blocking connect to a shared
     * connector thread pool.  Returns immediately — the caller's worker is
     * never blocked by an I2P connection attempt.
     * <p>
     * The ConnectTask handles all error reporting and pipe setup so the
     * calling worker is free to process other commands immediately.
     *
     * @param handler handler whose socket becomes the I2P data pipe
     * @param dest the destination to connect to - a base32 address, a base64
     *             destination, or a hostname
     * @param props the connection options read from the STREAM CONNECT command
     * @throws DataFormatException if dest cannot be resolved, including a base32
     *                             address with no lease set
     */
    public void connectAsync(SAMv3Handler handler, String dest, Properties props)
            throws DataFormatException {
        Destination d = destForConnect(dest);

        I2PSocketOptions opts = socketMgr.buildOptions(props);
        if (props.getProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT) == null)
            opts.setConnectTimeout((long) 60 * 1000);
        String fromPort = props.getProperty("FROM_PORT");
        if (fromPort != null) {
            try {
                opts.setLocalPort(Integer.parseInt(fromPort));
            } catch (NumberFormatException nfe) {
                throw new DataFormatException("Bad port " + fromPort);
            }
        }
        String toPort = props.getProperty("TO_PORT");
        if (toPort != null) {
            try {
                opts.setPort(Integer.parseInt(toPort));
            } catch (NumberFormatException nfe) {
                throw new DataFormatException("Bad port " + toPort);
            }
        }
        final boolean verbose = !Boolean.parseBoolean(props.getProperty("SILENT"));

        if (_log.shouldDebug()) _log.debug("Dispatching async STREAM CONNECT");

        // Unregister from pool before handing off so the selector stops
        // reading from this handler's socket immediately.
        handler.getBridge().unregisterHandlerFromPool(handler);

        handler.getBridge().getHandlerPool().getConnectors().execute(
            new ConnectTask(handler, d, opts, verbose, nick));
    }

    /**
     * <p>Runnable that performs the blocking I2P socket connect in a connector
     * pool thread, then sets up pipes on success or reports the error to the
     * SAM client.
     */
    private class ConnectTask implements Runnable {
        /** <p>The handler that started the connect. */
        private final SAMv3Handler handler;
        /** <p>The destination to connect to. */
        private final Destination dest;
        /** <p>Socket options for the connect. */
        private final I2PSocketOptions opts;
        /** <p>True for extra logging. */
        private final boolean verbose;
        /** <p>Nickname of the session, for the logs. */
        private final String nick;

        /**
         * <p>Builds the connect task.
         *
         * @param handler the handler that started the connect
         * @param dest the destination to connect to
         * @param opts the socket options
         * @param verbose true for extra logging
         * @param nick the session nickname, for the logs
         */
        ConnectTask(SAMv3Handler handler, Destination dest, I2PSocketOptions opts,
                    boolean verbose, String nick) {
            this.handler = handler;
            this.dest = dest;
            this.opts = opts;
            this.verbose = verbose;
            this.nick = nick;
        }

        /**
         * <p>Connect to the requested destination and serve the connection until it closes.
         */
        public void run() {
            SAMBridge bridge = handler.getBridge();
            String hashPrefix = dest.calculateHash().toShortBase64();
            if (_log.shouldInfo())
                _log.info("STREAM CONNECT -> Starting on thread " + Thread.currentThread().getName() +
                          " to [" + hashPrefix + "] (Timeout: " +
                          DataHelper.formatDuration(opts.getConnectTimeout()) + ")");

            try {
                // Wait up to the connect timeout for the I2P session to be alive
                I2PSession session = socketMgr.getSession();
                if (session == null || session.isClosed()) {
                    if (_log.shouldWarn())
                        _log.warn("STREAM CONNECT: session not available for [" + hashPrefix + "]");
                    handler.notifyStreamResult(verbose, "I2P_ERROR", "Session not available");
                    handler.stopHandling();
                    return;
                }
                I2PSocket i2ps = socketMgr.connect(dest, opts);
                if (_log.shouldInfo())
                    _log.info("STREAM CONNECT: succeeded to [" + hashPrefix + "]");

                SessionRecord rec = SAMv3Handler.sSessionsHash.get(nick);
                if (rec == null) {
                    if (_log.shouldWarn())
                        _log.warn("Session gone after connect for " + nick);
                    i2ps.reset();
                    return;
                }

                handler.notifyStreamResult(verbose, "OK", null);
                handler.stealSocket();

                ReadableByteChannel fromClient = handler.getClientSocket();
                // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
                ReadableByteChannel fromI2P = Channels.newChannel(i2ps.getInputStream());
                WritableByteChannel toClient = handler.getClientSocket();
                // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
                WritableByteChannel toI2P = Channels.newChannel(i2ps.getOutputStream());

                rec.startThread(new I2PAppThread(
                    new Pipe(fromClient, toI2P, bridge, nick), "SAMPipeC2I"));
                rec.startThread(new I2PAppThread(
                    new Pipe(fromI2P, toClient, bridge, nick), "SAMPipeI2C"));
            } catch (NoRouteToHostException e) {
                reportError("CANT_REACH_PEER", e, hashPrefix);
            } catch (ConnectException e) {
                reportError("CONNECTION_REFUSED", e, hashPrefix);
            } catch (InterruptedIOException e) {
                reportError("TIMEOUT", e, hashPrefix);
            } catch (I2PException e) {
                reportError("I2P_ERROR", e, hashPrefix);
            } catch (IOException e) {
                reportError("I2P_ERROR", e, hashPrefix);
            } catch (RuntimeException e) {
                _log.log(Log.CRIT, "STREAM CONNECT: RuntimeException to [" + hashPrefix + "]", e);
                try {
                    handler.notifyStreamResult(verbose, "I2P_ERROR", "internal error");
                } catch (IOException ioe) { /* client gone */ }
                handler.stopHandling();
            }
        }

        /**
         * <p>Logs the failed connect once, then sends the error reply to the client.
         * <p>
         * One line, not two: each catch used to log the exception itself and then
         * log it again here, and the destination appeared only on the first of the
         * pair - the one the default WARN level hides.
         *
         * @param status the SAM result code to send, kept in the line as the
         *               greppable name of the failure
         * @param e the exception to log, not null
         * @param hashPrefix the destination's 6-character base64 hash
         */
        private void reportError(String status, Exception e, String hashPrefix) {
            if (_log.shouldWarn())
                _log.warn(connectFailureLine(status, e, hashPrefix));
            try {
                handler.notifyStreamResult(verbose, status, e.getMessage());
            } catch (IOException ioe) { /* client gone */ }
            handler.stopHandling();
        }
    }

    /**
     * <p>The one line written for a failed STREAM CONNECT: what was attempted, to
     * whom, why it failed, and the SAM result code the client was handed. The
     * exception's own class name is left out - the message says what happened,
     * and the class adds a package the reader has to decode.
     *
     * @param status the SAM result code sent to the client, e.g. CANT_REACH_PEER
     * @param e the failure, not null; its message is the reason, and its simple
     *          class name is used when there is no message
     * @param hashPrefix the destination's 6-character base64 hash
     * @return the log line, under 100 characters for a typical reason
     * @since 0.9.72+
     */
    static String connectFailureLine(String status, Exception e, String hashPrefix) {
        String reason = e.getMessage();
        if (reason == null || reason.isEmpty())
            reason = e.getClass().getSimpleName();
        return "STREAM CONNECT to [" + hashPrefix + "] failed -> " + reason + " (" + status + ')';
    }

    /**
     * <p>Nickname truncated to four characters.
     *
     * @param n the session nickname, any length
     * @return first 4 chars of the session nickname for thread names
     */
    private static String truncNick(String n) { return n.length() > 4 ? n.substring(0, 4) : n; }

    /**
     * <p>Accept a single incoming I2P stream and pipe data through the handler's
     * socket. Validation is synchronous; the blocking accept runs in a
     * dedicated thread so pool workers are never blocked waiting for an
     * incoming I2P connection.
     * <p>
     * Multiple simultaneous accepts are allowed (v3.2+).
     * Accepts and forwarding may not be done at the same time.
     *
     * @param handler handler whose socket becomes the I2P data pipe
     * @param verbose if true, send peer Destination as first line
     * @throws SAMException if a forwarding server is already active
     * @throws InterruptedIOException if session is gone
     */
    public void accept(SAMv3Handler handler, boolean verbose)
            throws SAMException, InterruptedIOException {

        synchronized (socketServerLock) {
            if (socketServer != null) {
                if (_log.shouldWarn())
                    _log.warn("A forwarding server is already defined for this destination");
                throw new SAMException("A forwarding server is already defined for this destination");
            }
        }

        SessionRecord rec = SAMv3Handler.sSessionsHash.get(nick);
        if (rec == null) throw new InterruptedIOException();

        _acceptors.incrementAndGet();
        final SAMv3Handler fHandler = handler;
        final boolean fVerbose = verbose;
        rec.startThread(new I2PAppThread(new Runnable() {
            /**
             * <p>Accept queued connections until the session is shut down.
             */
            @Override
            public void run() {
                try {
                    doAccept(fHandler, fVerbose);
                } finally {
                    _acceptors.decrementAndGet();
                }
            }
        }, "SAMAcc" + truncNick(nick)));
    }

    /**
     * <p>Blocking accept executed in a dedicated thread so pool workers
     * are never blocked waiting for incoming I2P connections.
     *
     * @param handler the handler whose bridge accepts the connection
     * @param verbose true to report the incoming connection back to the SAM client
     */
    private void doAccept(SAMv3Handler handler, boolean verbose) {
        I2PSocket i2ps = null;
        SessionRecord rec = null;
        try {
            handler.getBridge().unregisterHandlerFromPool(handler);
            while (true) {
                if (_acceptQueue != null) {
                    i2ps = acceptSocket();
                    if (isPoison(i2ps)) {
                        // close() put this here to end us
                        if (_log.shouldDebug())
                            _log.debug("Accept ended -> Session closed for " + nick);
                        handler.stopHandling();
                        return;
                    }
                } else {
                    i2ps = socketMgr.getServerSocket().accept();
                }
                rec = SAMv3Handler.sSessionsHash.get(nick);
                if (rec == null) {
                    handler.stopHandling();
                    return;
                }
                if (i2ps != null) break;
                if (_log.shouldDebug())
                    _log.debug("Accept poll timeout for " + nick + " -> Re-polling");
            }
            if (verbose)
                handler.notifyStreamIncomingConnection(i2ps.getPeerDestination(), i2ps.getPort(), i2ps.getLocalPort());
            handler.stealSocket();

            ReadableByteChannel fromClient = handler.getClientSocket();
            // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
            ReadableByteChannel fromI2P = Channels.newChannel(i2ps.getInputStream());
            WritableByteChannel toClient = handler.getClientSocket();
            // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
            WritableByteChannel toI2P = Channels.newChannel(i2ps.getOutputStream());

            SAMBridge bridge = handler.getBridge();
            rec.startThread(new I2PAppThread(
                new Pipe(fromClient, toI2P, bridge, nick), "SAMPipeC2I"));
            rec.startThread(new I2PAppThread(
                new Pipe(fromI2P, toClient, bridge, nick), "SAMPipeI2C"));
        } catch (ConnectException e) {
            if (_log.shouldWarn()) _log.warn("Accept error -> " + e.getMessage());
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            handler.stopHandling();
        } catch (I2PException e) {
            if (_log.shouldWarn()) _log.warn("Accept error -> " + e.getMessage());
            handler.stopHandling();
        } catch (IOException e) {
            handler.stopHandling();
        }
    }

    /**
     * <p>Forward sockets from I2P to the host/port provided.
     * Accepts and forwarding may not be done at the same time.
     *
     * @param props session properties supplying HOST, PORT, SSL, and SILENT
     * @param sendPorts true to report the local port back to the client
     * @throws SAMException if PORT is missing or invalid, or a server is already defined
     * @throws InterruptedIOException if this session is no longer registered
     */
    public void startForwardingIncoming(Properties props, boolean sendPorts)
            throws SAMException, InterruptedIOException {
        SessionRecord rec = SAMv3Handler.sSessionsHash.get(nick);
        boolean verbose = !Boolean.parseBoolean(props.getProperty("SILENT"));

        if (rec == null) throw new InterruptedIOException();

        String msg = "";
        String portStr = props.getProperty("PORT");
        if (portStr == null) {
        	   msg = "Receiver port not specified";
            if (_log.shouldDebug()) _log.debug(msg);
            throw new SAMException(msg);
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException nfe) {
            throw new SAMException("Receiver port invalid: " + portStr);
        }

        String host = props.getProperty("HOST");
        if (host == null) {
            host = rec.getHandler().getClientIP();
            if (_log.shouldDebug())
                _log.debug("No host specified. Taken from the client socket : " + host + ':' + port);
        }
        boolean isSSL = Boolean.parseBoolean(props.getProperty("SSL"));
        if (_acceptors.get() > 0) {
            msg = "An accepting server is already defined for this destination";
            if (_log.shouldWarn()) _log.warn(msg);
            throw new SAMException(msg);
        }
        synchronized (this.socketServerLock) {
            if (this.socketServer != null) {
                msg = "A forwarding server is already defined for this destination";
                if (_log.shouldWarn()) _log.warn(msg);
                throw new SAMException(msg);
            }
            this.socketServer = this.socketMgr.getServerSocket();
        }

        SocketForwarder forwarder = new SocketForwarder(host, port, isSSL, verbose, sendPorts);
        // Counted as a waiter on _acceptQueue so close() poisons enough entries
        // to release the forwarder's own accept loop as well as the acceptors.
        _acceptors.incrementAndGet();
        rec.startThread(new I2PAppThread(new Runnable() {
            /**
             * <p>Forward until the loop ends, then stop counting as a waiter.
             */
            @Override
            public void run() {
                try {
                    forwarder.run();
                } finally {
                    _acceptors.decrementAndGet();
                }
            }
        }, "SAMStrmFwd"));
    }

    /**
     * <p>Forwards incoming I2P connections to a local TCP host:port.
     * Runs in its own thread, accepting from the I2P server socket
     * and connecting to the local forwarding target. Each accepted
     * I2P socket is bridged to the local socket via {@link Pipe}.
     * <p>Created by the FORWARD command handler. Only one forwarder
     * may be active per session at a time.
     *
     * @since 0.9.60
     */
    private class SocketForwarder implements Runnable {
        /** <p>The clearnet host to forward to. */
        private final String host;
        /** <p>The clearnet port to forward to. */
        private final int port;
        /** <p>True to connect to the host with SSL. */
        private final boolean isSSL;
        /** <p>True for extra logging. */
        private final boolean verbose;
        /** <p>True to report the ports in the replies. */
        private final boolean sendPorts;

        /**
         * <p>Builds the forwarder for one clearnet connection.
         *
         * @param host the clearnet host to forward to
         * @param port the clearnet port to forward to
         * @param isSSL true to connect to the host with SSL
         * @param verbose true for extra logging
         * @param sendPorts true to report the ports in the replies
         */
        SocketForwarder(String host, int port, boolean isSSL, boolean verbose, boolean sendPorts) {
            this.host = host;
            this.port = port;
            this.verbose = verbose;
            this.sendPorts = sendPorts;
            this.isSSL = isSSL;
        }

        /**
         * <p>Forward one incoming I2P connection to the SAM client until it closes.
         */
        public void run() {
            while (getSocketServer() != null) {

                // wait and accept a connection from I2P side
                I2PSocket i2ps;
                try {
                    if (_acceptQueue != null) {
                        i2ps = acceptSocket();
                        if (isPoison(i2ps))
                            break;
                    } else {
                        i2ps = getSocketServer().accept();
                    }
                    if (i2ps == null) continue;
                } catch (SocketTimeoutException ste) {
                    continue;
                } catch (ConnectException ce) {
                    Log log = I2PAppContext.getGlobalContext().logManager().getLog(SAMv3StreamSession.class);
                    if (log.shouldWarn()) log.warn("Error accepting connection -> " + ce.getMessage());
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                } catch (I2PException ipe) {
                    Log log = I2PAppContext.getGlobalContext().logManager().getLog(SAMv3StreamSession.class);
                    if (log.shouldWarn()) log.warn("Error accepting connection -> " + ipe.getMessage());
                    break;
                }

                // open a socket towards client

                SocketChannel clientServerSock;
                try {
                    if (isSSL) {
                        I2PAppContext ctx = I2PAppContext.getGlobalContext();
                        synchronized (SAMv3StreamSession.class) {
                            if (sslSocketFactory == null) {
                                try {
                                    sslSocketFactory = new I2PSSLSocketFactory(ctx, true, "certificates/sam");
                                } catch (GeneralSecurityException gse) {
                                    Log log = ctx.logManager().getLog(SAMv3StreamSession.class);
                                    log.error("SSL error", gse);
                                    try {
                                        i2ps.reset();
                                    } catch (IOException ee) { /* ignored */ }
                                    throw new RuntimeException("SSL error", gse);
                                }
                            }
                        }
                        SSLSocket sock = (SSLSocket) sslSocketFactory.createSocket(host, port);
                        I2PSSLSocketFactory.verifyHostname(ctx, sock, host);
                        clientServerSock = new SSLSocketChannel(sock);
                    } else {
                        InetSocketAddress addr = new InetSocketAddress(host, port);
                        clientServerSock = SocketChannel.open(addr);
                    }
                } catch (IOException ioe) {
                    Log log = I2PAppContext.getGlobalContext().logManager().getLog(SAMv3StreamSession.class);
                    if (log.shouldWarn()) log.warn("Error forwarding -> " + ioe.getMessage());
                    try {
                        i2ps.reset();
                    } catch (IOException ee) { /* ignored */ }
                    continue;
                }

                // build pipes between both sockets
                try {
                    clientServerSock.socket().setKeepAlive(true);
                    if (this.verbose) {
                        if (sendPorts) {
                            SAMv3Handler.notifyStreamIncomingConnection(
                                    clientServerSock, i2ps.getPeerDestination(), i2ps.getPort(), i2ps.getLocalPort());
                        } else {
                            SAMv3Handler.notifyStreamIncomingConnection(clientServerSock, i2ps.getPeerDestination());
                        }
                    }
                    ReadableByteChannel fromClient = clientServerSock;
                    // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
                    ReadableByteChannel fromI2P = Channels.newChannel(i2ps.getInputStream());
                    WritableByteChannel toClient = clientServerSock;
                    // NOSONAR channel ownership transferred to the Pipe thread, which closes it in its finally block
                    WritableByteChannel toI2P = Channels.newChannel(i2ps.getOutputStream());
                    (new I2PAppThread(new Pipe(fromClient, toI2P, null, nick), "SAMFwdC2I")).start();
                    (new I2PAppThread(new Pipe(fromI2P, toClient, null, nick), "SAMFwdI2C")).start();

                } catch (IOException e) {
                    try {
                        clientServerSock.close();
                    } catch (IOException ee) { /* ignored */ }
                    try {
                        i2ps.reset();
                    } catch (IOException ee) { /* ignored */ }
                    continue;
                }
            }
            if (_log.shouldDebug())
                _log.debug("Socket forwarder closed for " + nick);
        }
    }

    /**
     * <p>Bidirectional byte copier between a local socket and an I2P socket.
     * Created by CONNECT and FORWARDDIRECT handlers to shuttle data
     * between the SAM client's TCP connection and the I2P network.
     * <p>
     * Instances are registered as handlers in {@link SessionsDB} so
     * that the client's worker thread can return immediately and
     * data transfer continues on the NIO thread pool. The handler's
     * {@link #run()} method copies available data
     * on each NIO select tick.
     * <p>When either side reaches end-of-stream, {@link Handler#stopHandling()}
     * is called to tear down both channels and remove this handler
     * from the sessions database. Idle timeout is checked periodically
     * in {@code handle()} and forces a close if no data flows for
     * {@code IDLE_TIMEOUT_SECS} seconds.
     *
     * @since 0.9.60
     */
    private static class Pipe implements Runnable, Handler {
        /** <p>Channel the data is read from. */
        private final ReadableByteChannel in;
        /** <p>Channel the data is written to. */
        private final WritableByteChannel out;
        /** <p>Buffer used for the copies. */
        private final ByteBuffer buf;
        /** <p>The bridge that started the session. */
        private final SAMBridge bridge;
        /** <p>Nickname of the session, for the logs. */
        private final String nick;
        /** <p>When data last flowed in either direction. */
        private long lastTouch;

        /**
         * <p>Create a pipe without session tracking.
         * Used for short-lived forwarding (e.g., host-anonymous).
         *
         * @param in source channel (local socket input)
         * @param out destination channel (I2P socket output)
         * @param bridge the SAM bridge for idle timeout; may be null
         */
        public Pipe(ReadableByteChannel in, WritableByteChannel out, SAMBridge bridge) {
            this(in, out, bridge, null);
        }

        /**
         * <p>Create a pipe with session tracking. Touches the sessions
         * database periodically so the idle scanner does not reclaim
         * this session while data is flowing.
         *
         * @param in source channel (local socket input)
         * @param out destination channel (I2P socket output)
         * @param bridge the SAM bridge for idle timeout; may be null
         * @param nick session nickname for database touch; may be null
         */
        public Pipe(ReadableByteChannel in, WritableByteChannel out, SAMBridge bridge, String nick) {
            this.in = in;
            this.out = out;
            this.buf = ByteBuffer.allocate(BUFFER_SIZE);
            this.bridge = bridge;
            this.nick = nick;
            this.lastTouch = System.currentTimeMillis();
        }

        /**
         * <p>Pump bytes between the I2P connection and the SAM client's socket until
         * either side closes or the thread is interrupted.
         */
        public void run() {
            if (bridge != null) bridge.register(this);
            try {
                while (!Thread.interrupted() && (in.read(buf) >= 0 || buf.position() != 0)) {
                    buf.flip();
                    out.write(buf);
                    buf.compact();
                    if (nick != null) {
                        long now = System.currentTimeMillis();
                        if (now - lastTouch > 120_000L) {
                            SAMv3Handler.sSessionsHash.get(nick);
                            lastTouch = now;
                        }
                    }
                }
            } catch (IOException ioe) {
                // ignore
            } finally {
                try {
                    in.close();
                } catch (IOException e) { /* ignored */ }
                try {
                    buf.flip();
                    while (buf.hasRemaining()) {
                        out.write(buf);
                    }
                } catch (IOException e) { /* ignored */ }
                try {
                    out.close();
                } catch (IOException e) { /* ignored */ }
                if (bridge != null) bridge.unregister(this);
            }
        }

        /**
         * <p>Stop forwarding incoming I2P connections to the SAM client, and close the
         * client-side socket.
         *
         * @since 0.9.20
         */
        public void stopHandling() {
            try {
                in.close();
            } catch (IOException e) { /* ignored */ }
        }
    }

    /**
     * <p>Return the server socket this session accepts incoming I2P connections on.
     * @return the socket server
     */
    protected I2PServerSocket getSocketServer() {
        synchronized (this.socketServerLock) {
            return this.socketServer;
        }
    }
    /**
     * <p>Stop forwarding an incoming connection coming from I2P.
     * @throws SAMException if no socket server has been defined for this destination
     * @throws InterruptedIOException if the session record for this nickname has
     *                                already been removed
     */
    public void stopForwardingIncoming() throws SAMException, InterruptedIOException {
        SessionRecord rec = SAMv3Handler.sSessionsHash.get(nick);

        if (rec == null) throw new InterruptedIOException();

        I2PServerSocket server = null;
        boolean shared;
        synchronized (this.socketServerLock) {
            if (this.socketServer == null) {
            	 String msg = "No socket server is defined for this destination";
                if (_log.shouldDebug()) _log.debug(msg);
                throw new SAMException(msg);
            }
            server = this.socketServer;
            this.socketServer = null;
            shared = _acceptQueue != null;
        }
        if (shared) {
            // A subsession does not own the server socket - the primary session
            // and the other subsessions are still accepting on it, and the
            // forwarder's loop ends when the reference above goes null.
            if (_log.shouldDebug())
                _log.debug("Stopping the subsession forwarder -> Leaving the shared socket server open");
            return;
        }
        if (_log.shouldDebug())
            _log.debug("Stopping the forwarder -> Closing the socket server");
        try {
            server.close();
        } catch (I2PException e) { /* ignore */ }
    }

    /**
     * <p>Close the stream session, ending the acceptor and forwarder threads of a
     * subsession first.
     */
    @Override
    public void close() {
        synchronized (this.socketServerLock) {
            this.socketServer = null;
        }
        if (_acceptQueue != null) {
            // Each waiter is blocked in acceptSocket(), and the queue is this
            // subsession's own, so release them with a poison socket each rather
            // than closing the server socket the primary session still owns.
            I2PSocket poison = new PoisonSocket();
            int cnt = poisonCount(_acceptors.get());
            for (int i = 0; i < cnt; i++)
                _acceptQueue.offer(poison);
        }
        if (_isOwnSession) socketMgr.destroySocketManager();
    }

    /**
     * <p>End-of-queue marker for a subsession's accept queue, recognized by
     * {@code getPort() == POISON}. A subsession's acceptor and forwarder threads
     * block in {@link #acceptSocket()}, so {@link #close()} releases them by
     * offering one of these each instead of closing the shared server socket.
     * Nothing is ever read through a poison socket, so every accessor returns
     * null or a harmless default.
     *
     * @since 0.9.72+
     */
    static class PoisonSocket implements I2PSocket {

        /** <p>What {@link #getPort()} returns, identifying this socket as the marker. */
        public static final int POISON = -1;

        /**
         * <p>Builds the marker. There is nothing to hold - it carries no
         * destination, streams or options - so one instance may be offered to
         * every waiter.
         */
        PoisonSocket() {
        }

        /**
         * <p>No destination on either side.
         *
         * @return null, always
         */
        @Override
        public Destination getThisDestination() {
            return null;
        }

        /**
         * <p>No destination on either side.
         *
         * @return null, always
         */
        @Override
        public Destination getPeerDestination() {
            return null;
        }

        /**
         * <p>Nothing to read.
         *
         * @return null, always
         */
        @Override
        public InputStream getInputStream() {
            return null;
        }

        /**
         * <p>Nothing to write.
         *
         * @return null, always
         */
        @Override
        public OutputStream getOutputStream() {
            return null;
        }

        /**
         * <p>No socket options.
         *
         * @return null, always
         */
        @Override
        public I2PSocketOptions getOptions() {
            return null;
        }

        /**
         * <p>Ignored - the marker is never used for I/O.
         *
         * @param options the options to ignore
         */
        @Override
        public void setOptions(I2PSocketOptions options) {
        }

        /**
         * <p>No read timeout applies.
         *
         * @return -1, always, meaning no timeout
         */
        @Override
        public long getReadTimeout() {
            return -1;
        }

        /**
         * <p>Ignored - the marker is never used for I/O.
         *
         * @param ms the timeout to ignore
         */
        @Override
        public void setReadTimeout(long ms) {
        }

        /**
         * <p>The session this marker stands for is over.
         *
         * @return true, always
         */
        @Override
        public boolean isClosed() {
            return true;
        }

        /**
         * <p>The value callers compare against to recognize the marker.
         *
         * @return {@link #POISON}
         */
        @Override
        public int getPort() {
            return POISON;
        }

        /**
         * <p>No local port, as for the peer port.
         *
         * @return {@link #POISON}
         */
        @Override
        public int getLocalPort() {
            return POISON;
        }

        /**
         * <p>Ignored - the marker is never used for I/O.
         */
        @Override
        public void reset() {
        }

        /**
         * <p>Ignored - the marker holds no resources.
         */
        @Override
        public void close() {
        }

        /**
         * <p>The marker's name, for the logs.
         *
         * @return POISON
         */
        @Override
        public String toString() {
            return "POISON";
        }
    }
}
