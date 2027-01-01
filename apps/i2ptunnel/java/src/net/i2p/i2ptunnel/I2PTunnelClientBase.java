/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketManagerFactory;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;

/**
 * <p>Abstract base class for I2P client tunnels with common functionality.
 * <p>
 * Manages I2PSocketManager creation, local server socket setup,
 * connection threading, and framework for shared and non-shared client tunnels.
 * Handles SSL configuration, connection timeouts, and provides abstract methods
 * for connection-specific implementations.
 * <p>
 * Extended by specific tunnel types like HTTP clients, SOCKS proxies,
 * and standard TCP tunnels.
 */
public abstract class I2PTunnelClientBase extends I2PTunnelTask implements Runnable {

    /** <p>The logger. */
    protected final Log _log;
    /** <p>The application context. */
    protected final I2PAppContext _context;
    /** <p>The logging instance. */
    protected final Logging l;
    /** <p>Default connect timeout. */
    static final long DEFAULT_CONNECT_TIMEOUT = (long) 30*1000;
    /**
     * <p>Legacy cap on consecutive connect timeouts before abandoning tunnel
     * failover. The leg walk no longer stops on a timeout count — every
     * configured leg is tried while the pool has capacity — so the walk is
     * now bounded by {@link #REQUEST_CONNECT_DEADLINE_MS} instead. Retained
     * as a documented legacy bound.
     * @since 0.9.71+
     */
    static final int MAX_TIMEOUT_FAILOVER = 2;
    /**
     * <p>Single wall-clock budget for establishing one proxied request.
     * Naming lookups, every tunnel-failover leg, retry sleeps, and outer
     * connect re-walks all draw from one deadline computed from this budget
     * instead of each keeping an independent limit, so a quantity-4 leg walk
     * plus outer retries can no longer stack well past two minutes before
     * the request gives up.
     * <p>Sized to pay for two walk windows, because the walk is what the budget
     * spends: {@link #MAX_CONNECT_ATTEMPT_MS} is the window one walk gets and
     * {@link #maxTimeoutConnectRetries(long, long, boolean)} buys a second walk
     * only while the cap beside the deadline still covers one. At 120s a request
     * covered four of the eight outbound tunnels the proxy configures - two legs a
     * walk, two walks a request - and a destination reachable over the other four
     * surfaced as a 504 after every attempt had tried the same four. Measured on a
     * live router on 2026-12-23, nine of sixteen eepget attempts to a destination
     * this router hosts failed that way while the legs themselves ran 14.9s at the
     * median against the 16s floor.
     * <p>A walk sized to the pool it walks changes the split, not the budget: the
     * proxy's eight-tunnel pool now gets one 132s window inside this deadline, and
     * one walk of eight legs costs the same wall time as the two walks of four it
     * replaces while reaching twice as many of the pool's tunnels.
     *
     * @since 0.9.71+ (sized against two walk windows on 0.9.72+)
     */
    static final long REQUEST_CONNECT_DEADLINE_MS = 150 * 1000;
    /**
     * <p>Deadline sentinel for callers that have not adopted the shared
     * request budget (SOCKS, IRC, DCC, raw {@code createI2PSocket}): they
     * keep their original per-call limits because this sentinel never reads
     * as expired and never clamps.
     * @since 0.9.71+
     */
    static final long NO_DEADLINE = Long.MAX_VALUE;
    /**
     * <p>Minimum remaining budget for starting one connect leg. Streaming
     * floors its connect window at 16s ({@code CONNECT_TIMEOUT_FLOOR_MS}), so a
     * leg with less than this left cannot be sized honestly: the walk's share
     * is under the floor, and the leg either burns the shared deadline on an
     * attempt streaming cuts short or overruns it by the difference. The walk
     * skips such a leg instead.
     * @since 0.9.71+
     */
    static final long MIN_CONNECT_LEG_MS = 16 * 1000;
    /**
     * <p>One-shot deadline extension granted while the outbound tunnel pool is
     * still building ({@code poolState() == 0}) when the shared budget runs
     * out. No connect leg can succeed before the pool's first tunnel lands;
     * a healthy first build completes inside this window, so expiring the
     * request at the {@link #REQUEST_CONNECT_DEADLINE_MS} mark would discard a
     * request whose pool was seconds from ready. At most one extension per
     * request, keeping the worst case at {@link #REQUEST_CONNECT_DEADLINE_MS} +
     * this value.
     * @since 0.9.71+
     */
    static final long POOL_BUILD_DEADLINE_GRACE_MS = 45 * 1000;
    /**
     * <p>Counts a tunnel-failover walk that ended in failure against a destination
     * this router hosts itself. Named without "Time" so the console's Prometheus
     * exporter does not render it as a duration.
     * @since 0.9.72+
     */
    static final String STAT_WALK_HOSTED = "i2ptunnel.connectWalkHosted";
    /**
     * <p>The subset of {@link #STAT_WALK_HOSTED} where the hosted destination had
     * neither a usable inbound tunnel nor one being built - the one part of a
     * self-connect no client-side failover can replace.
     * @since 0.9.72+
     */
    static final String STAT_WALK_HOSTED_INBOUND_DEAD = "i2ptunnel.connectWalkHostedInboundDead";
    /** <p>Client ID counter. */
    private static final AtomicLong __clientId = new AtomicLong();
    /** <p>This client's ID. */
    protected long _clientId;
    /** <p>Guards sockMgr and mySockets. */
    protected final Object sockLock = new Object();
    /** <p>The socket manager. */
    protected I2PSocketManager sockMgr; // should be final and use a factory. LINT
    /** <p>List of active sockets. */
    protected final List<I2PSocket> mySockets = new ArrayList<>();
    /** <p>Whether we own our destination. */
    protected boolean _ownDest;
    /** <p>The destination. */
    protected Destination dest;
    /** <p>Local port. */
    private volatile int localPort;
    /** <p>Handler name. */
    private final String _handlerName;

    /**
     * <p>Protected for I2Ping since 0.9.11. Not for use outside package.
     */
    protected boolean listenerReady;
    /** <p>Server socket. */
    protected ServerSocket ss;
    /** <p>Start lock. */
    private final Object startLock = new Object();
    /** <p>Whether start is running. */
    private boolean startRunning;
    /** <p>Whether we are building tunnels. */
    private volatile boolean _buildingTunnels;
    /** <p>Tunnel builder thread. */
    private volatile Thread _tunnelBuilder;
    /** <p>Private key file path. */
    private String privKeyFile;
    /** <p>True if we are chained from a server. */
    private boolean chained;
    /** <p>Thread pool executor. */
    protected volatile ThreadPoolExecutor _executor;
    /** <p>True if we created _executor ourselves (TCG was null) and must shut it down on close. */
    private volatile boolean _ownExecutor;
    /** <p>Property name: max concurrently active client connections handled by one client tunnel. */
    public static final String PROP_MAX_CONNECTIONS = "i2ptunnel.maxConnections";
    /** <p>Default socket open timeout in ms, after which {@link #close} will proceed even with active sockets. */
    public static final long DEFAULT_SOCKET_OPEN_TIMEOUT = 30000;
    /**
     * <p>Default cap on concurrently handled client connections.
     * <p>
     * The accept/connect path runs on an unbounded {@link I2PTunnelClientBase.BlockingRunner} pool, so a flood of
     * inbound peer connections (e.g. tracker announces/scrapes) can spawn unlimited parallel
     * connect attempts - each with its own retry loop - starving legitimate browsing streams.
     * A hard concurrent-process cap sheds excess inbound load instead of amplifying it.
     * @since 0.9.71+
     */
    public static final int DEFAULT_MAX_CONNECTIONS = 256;
    /** <p>Resolved concurrent connection cap for this tunnel. Guards #manageConnection. */
    private volatile int _maxConnections;
    /**
     * <p>True when this tunnel's config explicitly set
     * {@value #PROP_MAX_CONNECTIONS}. When false the tunnel inherits the
     * Tuner-managed default cap (see {@link #getEffectiveMaxConnections}),
     * so the Tuner can raise/lower the floor without a tunnel restart. An
     * explicit override always wins over the Tuner default.
     */
    private volatile boolean _maxConnectionsCustomized;
    /** <p>Live reservation counter shared by the connections of this tunnel. */
    private final AtomicInteger _activeConnections = new AtomicInteger();
    /** <p>Socket open timeout in ms; close() will proceed after this even with active sockets. */
    private final long _socketOpenTimeout = DEFAULT_SOCKET_OPEN_TIMEOUT;
    /** <p>Time the tunnel was opened, for timeout checks in close(). */
    private long _openStarted;
    /** <p>This is ONLY for shared clients. */
    private static I2PSocketManager socketManager;

    /**
     * <p>The state of the shared socket manager. Only destroy and replace a
     * static shared client socket manager if it's been connected before.
     *
     * @since 0.9.20
     */
    private enum SocketManagerState {
        /** <p>Not connected yet. */
        INIT,
        /** <p>Connected and usable. */
        CONNECTED
    }
    /** <p>Whether this router's shared socket manager has connected yet. */
    private static SocketManagerState socketManagerState = SocketManagerState.INIT;
    /** <p>Property turning on SSL between the proxy and the client. */
    public static final String PROP_USE_SSL = I2PTunnelServer.PROP_USE_SSL;

    /**
     * <p>This constructor is used to add a client to an existing socket manager.
     * <p>
     * As of 0.9.21 this does NOT open the local socket. You MUST call
     * {@link #startRunning} for that. The local socket will be opened
     * immediately (ignoring the <code>i2cp.delayOpen</code> option).
     *
     * @param localPort if 0, use any port, get actual port selected with {@link #getLocalPort()}
     * @param l the logging instance
     * @param sktMgr the existing socket manager
     * @param tunnel the I2PTunnel instance
     * @param notifyThis the event dispatcher for notifications
     * @param clientId the client identifier
     */
    public I2PTunnelClientBase(int localPort, Logging l, I2PSocketManager sktMgr,
            I2PTunnel tunnel, EventDispatcher notifyThis, long clientId )
            throws IllegalArgumentException {
        super(localPort + " (uninitialized)", notifyThis, tunnel);
        chained = true;
        sockMgr = sktMgr;
        _clientId = clientId;
        _handlerName = "chained";
        this.localPort = localPort;
        this.l = l;
        _ownDest = true; // == ! shared client
        _context = tunnel.getContext();
        _log = _context.logManager().getLog(getClass());
        // chained tunnel: no client options yet, seed the gate with the built-in default cap.
        // This is only an initial seed; once manageConnection() begins admitting
        // connections it consults getEffectiveMaxConnections(), which for an
        // un-customized tunnel reads the Tuner-managed default (starting at
        // DEFAULT_MAX_CONNECTIONS) so runtime Tuner adjustments apply without a restart.
        _maxConnections = DEFAULT_MAX_CONNECTIONS;
        _maxConnectionsCustomized = false;
    }

    /**
     * <p>The main constructor.
     * <p>
     * As of 0.9.21 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call {@link #startRunning()} for that.
     * <p>
     * (0.9.20 claimed to be fast, but due to a bug it DID connect the manager
     * to the router. It did NOT open the local socket however, so it was still
     * necessary to call startRunning() for that.).
     *
     * @param localPort if 0, use any port, get actual port selected with getLocalPort()
     * @param ownDest whether to use an owned destination
     * @param l the logging instance
     * @param notifyThis the event dispatcher for notifications
     * @param handlerName the handler name
     * @param tunnel the I2PTunnel instance
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     * badly that we can't create a socketManager
     */
    public I2PTunnelClientBase(int localPort, boolean ownDest, Logging l,
                               EventDispatcher notifyThis, String handlerName,
                               I2PTunnel tunnel) throws IllegalArgumentException {
        this(localPort, ownDest, l, notifyThis, handlerName, tunnel, null);
    }

    /**
     * <p>Use this to build a client with a persistent private key.
     * <p>
     * As of 0.9.21 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call startRunning() for that.
     * <p>
     * (0.9.20 claimed to be fast, but due to a bug it DID connect the manager
     * to the router. It did NOT open the local socket however, so it was still
     * necessary to call startRunning() for that.).
     *
     * @param localPort if 0, use any port, get actual port selected with getLocalPort()
     * @param ownDest whether to use an owned destination
     * @param l the logging instance
     * @param notifyThis the event dispatcher for notifications
     * @param handlerName the handler name
     * @param tunnel the I2PTunnel instance
     * @param pkf Path to the private key file, or null to generate a transient key
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     * badly that we can't create a socketManager
     */
    public I2PTunnelClientBase(int localPort, boolean ownDest, Logging l,
                               EventDispatcher notifyThis, String handlerName,
                               I2PTunnel tunnel, String pkf) throws IllegalArgumentException{
        super(localPort + " (uninitialized)", notifyThis, tunnel);
        _clientId = __clientId.incrementAndGet();
        this.localPort = localPort;
        this.l = l;
        _ownDest = ownDest; // == ! shared client
        _handlerName = handlerName;
        _context = tunnel.getContext();
        _log = _context.logManager().getLog(getClass());

        // Normalize path so we can find it
        if (pkf != null) {
            File keyFile = TunnelController.filenameToFile(pkf);
            if (keyFile != null) {this.privKeyFile = keyFile.getAbsolutePath();}
        }

        // No need to load the netDb with leaseSets for destinations that will never be looked up
        boolean dccEnabled = (this instanceof I2PTunnelIRCClient) &&
                              Boolean.parseBoolean(tunnel.getClientOptions().getProperty(I2PTunnelIRCClient.PROP_DCC));
        if (!dccEnabled) {
            tunnel.getClientOptions().setProperty("i2cp.dontPublishLeaseSet", "true");
        }
        if (tunnel.getClientOptions().getProperty("i2p.streaming.answerPings") == null) {
            tunnel.getClientOptions().setProperty("i2p.streaming.answerPings", "false");
        }
        String capStr = tunnel.getClientOptions().getProperty(PROP_MAX_CONNECTIONS);
        _maxConnections = resolveMaxConnections(capStr);
        // Only an explicitly configured positive value counts as a per-tunnel override.
        // When the property is absent the tunnel inherits the Tuner-managed default cap
        // (getEffectiveMaxConnections()), allowing the Tuner to adjust it at runtime.
        _maxConnectionsCustomized = capStr != null;
    }

    /**
     * <p>Create the manager if it doesn't exist, AND connect it to the router and build tunnels.
     * <p>
     * Sets the this.sockMgr field if it is null, or if we want a new one.
     * This may take a LONG time if building a new manager.
     * <p>
     * We need a socket manager before {@link #getDefaultOptions()} and most other things.
     * @throws IllegalStateException if the I2CP configuration is b0rked so
     * badly that we cant create a socketManager
     */
    protected void verifySocketManager() {
        synchronized(sockLock) {
            I2PTunnel t = getTunnel();
            if (t == null) {
                if (_log.shouldWarn()) {
                    _log.warn("Tunnel is null -> Socket manager cannot be verified");
                }
                throw new IllegalStateException("I2PTunnelClientBase not properly initialized: tunnel is null");
            }

            boolean newManager = false;
            // Other shared client could have destroyed it
            if (this.sockMgr == null || this.sockMgr.isDestroyed()) {newManager = true;}
            else {
                I2PSession sess = sockMgr.getSession();
                if (sess.isClosed() &&
                           Boolean.parseBoolean(getTunnel().getClientOptions().getProperty("i2cp.closeOnIdle")) &&
                           Boolean.parseBoolean(getTunnel().getClientOptions().getProperty("i2cp.newDestOnResume"))) {
                    // Build a new socket manager and a new dest if the session is closed.
                    getTunnel().removeSession(sess);
                    String msg = "Opening tunnels for: " + getTunnel().getClientOptions().getProperty("inbound.nickname") +
                                 " -> Activity detected on listening port";
                    if (_log.shouldInfo()) {_log.info(msg);}
                    /*
                     * Make sure the old one is closed - if it's shared client,
                     * it will be destroyed in getSocketManager() with the correct locking
                     */
                    boolean shouldDestroy;
                    synchronized(I2PTunnelClientBase.class) {shouldDestroy = sockMgr != socketManager;}
                    if (shouldDestroy) {sockMgr.destroySocketManager();}
                    newManager = true;
                }  // else the old socket manager will reconnect the old session if necessary
            }
            if (newManager) {
                if (_ownDest) {this.sockMgr = buildSocketManager();}
                else {this.sockMgr = getSocketManager();}
            }
        }
        connectManager();
    }

    /**
     * <p>Returns the I2PSocketManager for this task.
     * For non-shared clients returns the instance socket manager.
     * For shared clients returns the shared static socket manager.
     * @return the socket manager
     * @since 0.9.63
     */
    @Override
    public I2PSocketManager getSocketManager() {
        if (_ownDest) {
            synchronized (sockLock) {
                I2PSocketManager mgr = sockMgr;
                if (mgr != null && !mgr.isDestroyed())
                    return mgr;
            }
            return null;
        }
        return getSocketManager(getTunnel(), this.privKeyFile);
    }

    /**
     * <p>This is ONLY for shared clients.
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router.
     * Call {@link #verifySocketManager()} for that.
     *
     * @param tunnel the I2PTunnel instance
     * @param pkf the private key file path, or null
     * @return non-null
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    protected static synchronized I2PSocketManager getSocketManager(I2PTunnel tunnel, String pkf) {
        // shadows instance _log
        Log logger = tunnel.getContext().logManager().getLog(I2PTunnelClientBase.class);
        if (socketManager != null && !socketManager.isDestroyed()) {
            I2PSession s = socketManager.getSession();
            if (s.isClosed() && socketManagerState != SocketManagerState.INIT) {
                if (logger.shouldInfo()) {
                    logger.info("Rebuilding the socket manager -> Its session closed" +
                                " * Tunnel: " + tunnel.getClientOptions().getProperty("inbound.nickname"));
                }
                tunnel.removeSession(s);
                // Make sure the old one is closed
                socketManager.destroySocketManager();
                socketManagerState = SocketManagerState.INIT;
                // We could be here a LONG time, holding the lock
                socketManager = buildSocketManager(tunnel, pkf);
            } else {
                if (logger.shouldInfo()) {
                    logger.info("Keeping the socket manager -> Its session is still open" +
                                " * Tunnel: " + tunnel.getClientOptions().getProperty("inbound.nickname"));
                }
                // If some other tunnel created the session, we need to add it as our session too.
                // It's a Set in I2PTunnel
                tunnel.addSession(s);
            }
        } else {
            if (logger.shouldInfo()) {
                logger.info("[" + tunnel.getClientOptions().getProperty("inbound.nickname") +
                          "] Building new socket manager as there is none exists");
            }
            socketManager = buildSocketManager(tunnel, pkf);
        }
        return socketManager;
    }

    /**
     * <p>For NON-SHARED clients (ownDest = true).
     * <p>
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router.
     * Call verifySocketManager() for that.
     *
     * @return non-null
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    protected I2PSocketManager buildSocketManager() {
        return buildSocketManager(getTunnel(), this.privKeyFile, this.l);
    }

    /**
     * <p>Create a disconnected socket manager for the tunnel, with no private key file.
     * <p>
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router.
     * Call verifySocketManager() for that.
     *
     * @param tunnel the I2PTunnel instance
     * @return non-null
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    protected static I2PSocketManager buildSocketManager(I2PTunnel tunnel) {
        return buildSocketManager(tunnel, null);
    }

    /** <p>Pause before retrying a failed tunnel: 15 seconds. */
    private static final int RETRY_DELAY = 15*1000;
    /** <p>Most tunnel rebuild attempts before giving up. */
    private static final int MAX_RETRIES = 50;

    /**
     * <p>Create a disconnected socket manager for the tunnel, loading the
     * persistent client dest from pkf if it is non-null.
     * <p>
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router.
     * Call verifySocketManager() for that.
     *
     * @param tunnel the I2PTunnel instance
     * @param pkf absolute path or null
     * @return non-null
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    protected static I2PSocketManager buildSocketManager(I2PTunnel tunnel, String pkf) {
        return buildSocketManager(tunnel, pkf, null);
    }

    /**
     * <p>Create a disconnected socket manager for the tunnel, loading the
     * persistent client dest from pkf if it is non-null, and logging any
     * key file error to log.
     * <p>
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router.
     * Call verifySocketManager() for that.
     *
     * @param tunnel the I2PTunnel instance
     * @param pkf absolute path or null
     * @param log the logging instance
     * @return non-null
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    protected static I2PSocketManager buildSocketManager(I2PTunnel tunnel, String pkf, Logging log) {
        // shadows instance _log
        Log logger = tunnel.getContext().logManager().getLog(I2PTunnelClientBase.class);
        Properties props = new Properties();
        props.putAll(tunnel.getClientOptions());
        int portNum = I2PClient.DEFAULT_LISTEN_PORT;
        if (tunnel.port != null) {
            try {portNum = Integer.parseInt(tunnel.port);}
            catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Invalid port specified: " + tunnel.port, nfe);
            }
        }

        I2PSocketManager sockManager = null;
        String nickname = tunnel.getClientOptions().getProperty("inbound.nickname");
        try {
            if (pkf != null) {
                // Persistent client dest
                try (FileInputStream fis = new FileInputStream(pkf)) {
                    sockManager = I2PSocketManagerFactory.createDisconnectedManager(fis, tunnel.host, portNum, props);
                }
            } else {
                sockManager = I2PSocketManagerFactory.createDisconnectedManager(null, tunnel.host, portNum, props);
            }
        } catch (I2PSessionException ise) {
            // Name the key and the reason the data layer gave. "Can't create socket
            // manager" leaves a truncated key file indistinguishable from an
            // unsupported key type.
            String finding = pkf != null ? "Cannot read the private key file " + pkf
                                         : "Cannot create a new destination for the client";
            throw new IllegalArgumentException(I2PTunnel.keyFileFailure(finding, ise), ise);
        } catch (IOException ioe) {
            String failMsg = "Error opening key file for " + nickname + " -> ";
            if (log != null) {log.log("✖ " + failMsg + " -> Please review console logs for more info");}
            logger.error(failMsg + DataHelper.messageOf(ioe));
            throw new IllegalArgumentException("Error opening key file", ioe);
        }
        sockManager.setName("Client");
        if (logger.shouldInfo()) {logger.info("[" + nickname + "] Built a new socket manager: " + sockManager.getSession());}
        tunnel.addSession(sockManager.getSession());
        return sockManager;
    }

    /**
     * <p>Warning, blocks while connecting to router and building tunnels;
     * This may take a LONG time.
     *
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     * @since 0.9.20
     */
    private void connectManager() {
        boolean closed = sockMgr.getSession().isClosed();
        if (!closed) {return;}
        int retries = 0;
        _buildingTunnels = true;
        _tunnelBuilder = Thread.currentThread();
        try {
            while (closed) {
                try {
                    sockMgr.getSession().connect();
                    synchronized(I2PTunnelClientBase.class) {
                        if (sockMgr == socketManager) {socketManagerState = SocketManagerState.CONNECTED;}
                    }
                } catch (I2PSessionException ise) {
                    // Check if session actually connected despite exception
                    // This prevents false error messages when connection succeeds after exception
                    // Declare variables early so they're available in both branches
                    String host = getTunnel().host;
                    String portNum = getTunnel().port;
                    if (portNum == null) {portNum = Integer.toString(I2PClient.DEFAULT_LISTEN_PORT);}
                    String hostAndPort = host + ":" + portNum;
                    Logging log = this.l;

                    if (!sockMgr.getSession().isClosed()) {
                        synchronized(I2PTunnelClientBase.class) {
                            if (sockMgr == socketManager) {socketManagerState = SocketManagerState.CONNECTED;}
                        }
                        // Log successful startup - no scary error messages during initial build phase
                        String startMsg = "✔ Tunnel started for client at " + hostAndPort;
                        if (log != null) {log.log(startMsg);}
                        break;  // exit retry loop - connection succeeded
                    }
                    // Shadows instance _log
                    Log logger = getTunnel().getContext().logManager().getLog(I2PTunnelClientBase.class);
                    String exmsg = ise.getMessage();
                    boolean limitExceeded = exmsg != null &&
                                            exmsg.toLowerCase(Locale.US).contains("session limit exceeded");
                    boolean fail = !_buildingTunnels || limitExceeded;
                    if (!fail && ++retries < MAX_RETRIES) {
                        // Only log after multiple consecutive failures (3+) to avoid noise during normal startup
                        // Users don't need to see "retrying" messages - they'll see "Tunnel started" on success
                        if (retries >= 3 && log != null) {
                            log.log("Tunnel build struggling (" + retries + "/" + MAX_RETRIES + "), continuing");
                        }
                    } else {
                        String msg;
                        if (getTunnel().getContext().isRouterContext()) {msg = "✖ Unable to build tunnels for client at " + hostAndPort;}
                        else {msg = "✖ Cannot build client tunnels: No connection to router at " + hostAndPort;}
                        String failMsg = msg + " -> All attempts failed";
                        if (log != null) {log.log(failMsg);}
                        logger.log(Log.CRIT, failMsg, ise);
                        throw new IllegalArgumentException(msg, ise);
                    }
                    try {Thread.sleep(RETRY_DELAY);}
                    catch (InterruptedException ie) {Thread.currentThread().interrupt(); break;}
                }
                // _buildingTunnels set to false by close()
               closed = _buildingTunnels && sockMgr.getSession().isClosed();
            }
        } finally {
            _buildingTunnels = false;
            _tunnelBuilder = null;
        }
    }

    /**
     * <p>Get the local port.
     * @return the local port number
     */
    public final int getLocalPort() {return localPort;}

    /**
     * <p>Get the listen host address.
     * @param l the logging instance
     * @return the InetAddress for the listen host, or null on error
     */
    protected final InetAddress getListenHost(Logging l) {
        I2PTunnel t = getTunnel();
        if (t == null) {
            if (_log.shouldError()) _log.error("Tunnel is null -> No listen host to return");
            l.log("✖ Internal error: tunnel not initialized");
            notifyEvent("openBaseClientResult", "error");
            return null;
        }
        try {return InetAddress.getByName(getTunnel().listenHost);}
        catch (UnknownHostException uhe) {
            l.log("✖ Could not find listen host to bind to [" + getTunnel().host + "]");
            if (_log.shouldError()) _log.error("Error finding host to bind to -> " + DataHelper.messageOf(uhe));
            notifyEvent("openBaseClientResult", "error");
            return null;
        }
    }

    /**
     * <p>Actually open the local socket and start working on incoming connections.
     * *Must* be called by derived classes after initialization.
     * <p>
     * This will be fast if {@code i2cp.delayOpen} is true, but could take
     * a LONG TIME if it is false, as it connects to the router and builds tunnels.
     * <p>
     * Extending classes must check the value of boolean open after calling
     * super.startRunning(), if false then something went wrong.
     */
    public void startRunning() {
        I2PTunnel tun = getTunnel();
        if (tun == null) {
            if (_log.shouldWarn())
                _log.warn("Cannot start: tunnel is null");
            open = false;
            notifyEvent("openBaseClientResult", "error");
            return;
        }
        boolean openNow = !Boolean.parseBoolean(getTunnel().getClientOptions().getProperty("i2cp.delayOpen"));
        if (openNow) {
            while (sockMgr == null) {
                verifySocketManager();
                if (sockMgr == null) {
                    _log.error("Unable to connect to router and build tunnels for [" + _handlerName + "]");
                    try {Thread.sleep((long) 10*1000);}
                    catch (InterruptedException ie) {Thread.currentThread().interrupt(); return;}
                }
            }
        } // else delay creating session until createI2PSocket() is called
        startup();
    }

    /** <p>Opens the tunnel and starts the socket manager. */
    private void startup() {
        I2PTunnel tun = getTunnel();
        if (tun == null) {
            if (_log.shouldWarn())
                _log.warn("Tunnel is null in startup");
            open = false;
            notifyEvent("openBaseClientResult", "error");
            return;
        }
        if (_log.shouldDebug()) {_log.debug("Startup [ClientID " + _clientId + "]");}
        boolean isDaemon = tun.getContext().isRouterContext(); // prevent JVM exit when running outside the router
        open = true;
        _openStarted = _context.clock().now();
        Thread t = new I2PAppThread(this, "TunCl" + localPort, isDaemon);
        t.start();
        synchronized (this) {
            while (!listenerReady && open) {
                try {wait();}
                catch (InterruptedException e) { /* ignored */ } // ignore
            }
        }

        boolean ready;
        synchronized (this) {
            ready = listenerReady;
        }
        if (open && ready) {
            if (localPort > 0) { // -1 for I2Ping
                boolean openNow = !Boolean.parseBoolean(tun.getClientOptions().getProperty("i2cp.delayOpen"));
                String nickname = tun.getClientOptions().getProperty("inbound.nickname");
                String readyMsg = "✔ Tunnels ready for: " + nickname + " [" + _handlerName + "]";
                if ((openNow || chained) && !_handlerName.contains("Ping")) {l.log(readyMsg);}
                else if (!_handlerName.contains("Ping")) {l.log(readyMsg + " -> Standby mode");}
            }
            notifyEvent("openBaseClientResult", "ok");
        } else {
            l.log("✖ Client error for " + tun.listenHost + ':' + localPort + " -> Check router logs");
            notifyEvent("openBaseClientResult", "error");
        }

        synchronized (startLock) {
            startRunning = true;
            startLock.notifyAll();
        }
    }

    /**
     * <p>Create the default options (using the default timeout, etc).
     * Warning, this does not make a copy of I2PTunnel's client options,
     * it modifies them directly.
     *
     * @return the default socket options
     */
    protected I2PSocketOptions getDefaultOptions() {
        if (sockMgr == null) {
            throw new IllegalStateException("Socket manager not initialized; call verifySocketManager() first");
        }
        Properties defaultOpts = getTunnel().getClientOptions();
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT)) {
            opts.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT);
        }
        return opts;
    }

    /**
     * <p>Create the default options (using the default timeout, etc).
     * Warning, this does not make a copy of I2PTunnel's client options,
     * it modifies them directly.
     * Do not use overrides for per-socket options.
     *
     * @param overrides the properties to override
     * @return the default socket options with overrides
     */
    protected I2PSocketOptions getDefaultOptions(Properties overrides) {
        if (sockMgr == null) {
            throw new IllegalStateException("Socket manager not initialized; call verifySocketManager() first");
        }
        Properties defaultOpts = new Properties();
        defaultOpts.putAll(getTunnel().getClientOptions());
        defaultOpts.putAll(overrides);
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT)) {
            opts.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT);
        }
        return opts;
    }

    /**
     * <p>Update the I2PSocketManager.
     *
     * @since 0.9.1
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel) {return;}
        I2PSocketManager sm = _ownDest ? sockMgr : socketManager;
        if (sm == null) {return;}
        Properties props = tunnel.getClientOptions();
        sm.setDefaultOptions(sm.buildOptions(props));
    }

    /**
     * <p>Create a new I2PSocket towards to the specified destination,
     * adding it to the list of connections actually managed by this
     * tunnel.
     *
     * @param dest The destination to connect to, non-null
     * @return a new I2PSocket
     * @throws I2PException if there is an I2P-related problem
     * @throws ConnectException if the peer refuses the connection
     * @throws NoRouteToHostException if the peer is not found or not reachable
     * @throws InterruptedIOException if the connection times out
     */
    public I2PSocket createI2PSocket(Destination dest) throws I2PException, ConnectException, NoRouteToHostException, InterruptedIOException {
        return createI2PSocket(dest, 0);
    }

    /**
     * <p>Create a new I2PSocket towards to the specified destination,
     * adding it to the list of connections actually managed by this
     * tunnel.
     *
     * @param dest The destination to connect to, non-null
     * @param port The destination port to connect to 0 - 65535
     * @return a new I2PSocket
     * @throws I2PException if there is an I2P-related problem
     * @throws ConnectException if the peer refuses the connection
     * @throws NoRouteToHostException if the peer is not found or not reachable
     * @throws InterruptedIOException if the connection times out
     * @since 0.9.9
     */
    public I2PSocket createI2PSocket(Destination dest, int port) throws I2PException, ConnectException, NoRouteToHostException, InterruptedIOException {
        verifySocketManager();
        I2PSocketOptions opts = getDefaultOptions();
        opts.setPort(port);
        return createI2PSocket(dest, opts);
    }

    /**
     * <p>Create a new I2PSocket towards to the specified destination,
     * adding it to the list of connections actually managed by this
     * tunnel.
     * <p>With multiple inbound or outbound tunnels configured
     * ({@code inbound.quantity > 1} or {@code outbound.quantity > 1}),
     * the session's tunnel pool has multiple tunnels. If a connect attempt
     * fails with {@link NoRouteToHostException}, the method retries,
     * allowing the session's tunnel pool to select a different tunnel.
     * This provides robust delivery and automatic tunnel failover.
     *
     * @param dest The destination to connect to, non-null
     * @param opt Option to be used to open when opening the socket
     * @return a new I2PSocket
     *
     * @throws ConnectException if the peer refuses the connection
     * @throws NoRouteToHostException if the peer is not found or not reachable
     * @throws InterruptedIOException if the connection times out
     * @throws I2PException if there is some other I2P-related problem
     */
    public I2PSocket createI2PSocket(Destination dest, I2PSocketOptions opt) throws I2PException, ConnectException, NoRouteToHostException, InterruptedIOException {
        return createI2PSocket(dest, opt, NO_DEADLINE);
    }

    /**
     * <p>Create a new I2PSocket bounded by a shared request deadline.
     * <p>
     * The HTTP proxy threads one request-scoped deadline through naming,
     * the failover walk, retry sleeps, and outer retries
     * ({@link #REQUEST_CONNECT_DEADLINE_MS}). The walk starts no leg once
     * the deadline has passed and shortens each leg's connect timeout to the
     * remaining budget, so the whole operation cannot exceed the deadline by
     * a full connect timeout. Because a deadline may shorten {@code opt} in
     * place, a caller passing one must not share the options object with
     * other requests.
     *
     * @param dest The destination to connect to, non-null
     * @param opt Option to be used to open the socket
     * @param deadlineMs absolute wall-clock deadline in ms since the epoch,
     *                   or {@link #NO_DEADLINE} for no shared budget
     * @return a new I2PSocket
     * @throws I2PException if there is some other I2P-related problem
     * @throws ConnectException if the peer refuses the connection
     * @throws NoRouteToHostException if the peer is not found or not reachable after retries
     * @throws InterruptedIOException if the connection times out
     * @since 0.9.71+
     */
    I2PSocket createI2PSocket(Destination dest, I2PSocketOptions opt, long deadlineMs)
            throws I2PException, ConnectException, NoRouteToHostException, InterruptedIOException {
        if (dest == null) {throw new NullPointerException();}
        verifySocketManager();
        I2PSocket i2ps = createI2PSocketWithFailover(dest, opt, deadlineMs);
        synchronized (sockLock) {mySockets.add(i2ps);}
        return i2ps;
    }

    /**
     * <p>How many failover legs one walk to this tunnel's destination has, taken
     * from the larger of the tunnel's configured inbound and outbound pool
     * quantities - the router picks a tunnel per attempt, so the walk cannot know
     * which tunnels it will get, and it has to be long enough to try as many as
     * the pool is configured to hold.
     * <p>One when the tunnel is not available or the options do not say. A
     * malformed quantity falls back to one rather than to zero, which would make
     * the walk attempt nothing.
     *
     * @return the configured leg count, 1 or more
     * @since 0.9.72+
     */
    int configuredTunnelCount() {
        I2PTunnel t = getTunnel();
        if (t == null) {return 1;}
        String inQ = t.getClientOptions().getProperty("inbound.quantity");
        String outQ = t.getClientOptions().getProperty("outbound.quantity");
        int inCount = 1, outCount = 1;
        if (inQ != null) { try { inCount = Math.max(1, Integer.parseInt(inQ)); } catch (NumberFormatException nfe) { /* use 1 */ } }
        if (outQ != null) { try { outCount = Math.max(1, Integer.parseInt(outQ)); } catch (NumberFormatException nfe) { /* use 1 */ } }
        return Math.max(inCount, outCount);
    }

    /**
     * <p>Create a new I2PSocket with retry/failover across the session's tunnel pool.
     * <p>
     * With multiple inbound or outbound tunnels configured, the session's
     * tunnel pools have multiple tunnels available. If a connection attempt
     * fails with {@link NoRouteToHostException}, the method retries,
     * allowing the session's tunnel pool to select a different tunnel.
     * The walk is additionally bounded by {@code deadlineMs}: no new leg is
     * started after the deadline, each leg's connect timeout is clamped
     * to the remaining budget (a default is substituted when the caller
     * requested none, and legs with less than {@link #MIN_CONNECT_LEG_MS}
     * left are skipped rather than doomed), and one pool-state snapshot is
     * taken per failure to decide whether another leg is worthwhile.
     * <p>A destination this router hosts itself is failed fast: its inbound pool
     * is read once, at the first failure, and a pool with neither a usable tunnel
     * nor one being built ends the walk there, because that is the leg no client
     * failover can replace.
     *
     * @param dest The destination to connect to, non-null
     * @param opt the socket options, passed to the connection manager for the
     *            attempt
     * @param deadlineMs absolute wall-clock deadline in ms since the epoch,
     *                   or {@link #NO_DEADLINE} for no shared budget
     * @return a new I2PSocket
     * @throws I2PException if there is some other I2P-related problem
     * @throws ConnectException if the peer refuses the connection
     * @throws NoRouteToHostException if the peer is not found or not reachable after retries
     * @throws InterruptedIOException if the connection times out
     * @since 0.9.71+
     */
    private I2PSocket createI2PSocketWithFailover(Destination dest, I2PSocketOptions opt, long deadlineMs)
            throws I2PException, ConnectException, NoRouteToHostException, InterruptedIOException {
        // Determine number of tunnels from both inbound and outbound config
        // for retry count — both pools can have dead tunnels
        int tunnelCount = configuredTunnelCount();
        NoRouteToHostException lastEx = null;
        int timeoutFailures = 0;
        int legsFailed = 0;
        // Legs streaming refused before a SYN went out. Counted apart from
        // legsFailed because a refusal used no outbound tunnel and cost no time,
        // so a walk of four refusals is not four attempts at four tunnels.
        int legsRefused = 0;
        // The per-leg timeout has to travel on the options object, which the
        // caller owns and may reuse. Hold the caller's value so it is always
        // handed back unchanged: a shrunken timeout left behind would silently
        // shorten every later connect that reuses these options.
        final long callerTimeoutMs = opt.getConnectTimeout();
        final long callerMaxMs = opt.getMaxConnectTimeout();
        // Same discipline for the cooldown exemption: the walk owns the flag, the
        // caller's value is handed back.
        final boolean callerSkipCooldown = opt.getSkipConnectCooldown();
        // Why the walk ended where it did. The leg tallies say how far it got;
        // only this says whether the remaining legs were skipped or never existed.
        String stopReason = null;
        // When the walk began, so the row can report the window it actually ran
        // under: the caller's deadline may be tighter than the attempt cap, and a
        // "no time left" stop cannot be read without knowing which of the two bound
        // cut the walk short.
        final long walkStartMs = System.currentTimeMillis();
        // Whether the destination is one this router hosts itself, and how many of
        // that destination's inbound tunnels can still carry a message. Read once,
        // at the first failure: a self-connect crosses four of our own tunnel sets,
        // and a hosted destination with no inbound tunnel answers on none of them.
        // Null means "not ours, or we cannot tell".
        int[] hostedInbound = null;
        int[] hostedLeases = null;
        boolean hostedChecked = false;
        try {
            for (int i = 0; i < tunnelCount; i++) {
                long now = System.currentTimeMillis();
                if (isDeadlineExpired(deadlineMs, now)) {
                    if (lastEx != null) {
                        stopReason = walkStopReason(false, false, false, false, true, false,
                                                    legsFailed + legsRefused, tunnelCount);
                        break;
                    }
                    throw new NoRouteToHostException("Connect deadline expired before first attempt");
                }
                // Fit this leg into the time left: substitute a real timeout when
                // none was requested, shrink to the share of the remaining budget
                // this leg is owed, and skip the leg entirely when the budget is
                // below streaming's connect floor (attempting it would only
                // burn the deadline).
                long legTimeoutMs = legConnectTimeoutMs(opt.getConnectTimeout(), deadlineMs, now,
                                                        tunnelCount - i);
                if (legTimeoutMs < 0 && deadlineMs != NO_DEADLINE) {
                    if (lastEx != null) {
                        stopReason = walkStopReason(false, false, false, false, false, true,
                                                    legsFailed + legsRefused, tunnelCount);
                        break;
                    }
                    throw new NoRouteToHostException("Connect deadline expired before first attempt");
                }
                if (legTimeoutMs > 0 && legTimeoutMs != opt.getConnectTimeout()) {
                    opt.setConnectTimeout(legTimeoutMs);
                }
                // Streaming scales the connect timeout by the Tuner's
                // connect-timeout multiplier, up to 200%, and the cap is applied
                // after that scaling. Measured on a live router: the 30s this
                // class asks for became a 57,950ms wait, so a single leg ate
                // half the request's connect budget and the retry loop never
                // ran. Pinning the cap to the leg's budget is what makes the
                // caller's deadline the deadline.
                long legCapMs = legConnectCapMs(legTimeoutMs, callerMaxMs);
                if (legCapMs > 0 && legCapMs != opt.getMaxConnectTimeout()) {
                    opt.setMaxConnectTimeout(legCapMs);
                }
                // Leg 1 earns the destination strike, and legs after it must not
                // be refused by it. Streaming refuses a connect to a destination
                // that just failed, before a SYN is queued, and the walk reads a
                // refusal as a reason to stop - so one timeout ended the walk and
                // the other configured tunnels were never tried. Measured on a
                // live router on 2026-12-06: 138 walks stopped at leg 1 of 4 and
                // 15 reached leg 2.
                if (legSkipsConnectCooldown(i)) {
                    opt.setSkipConnectCooldown(true);
                }
                try {
                    I2PSocket s = sockMgr.connect(dest, opt);
                    if (_log.shouldInfo() && i > 0) {
                        _log.info("Connected after retry " + i + " (tunnel failover)");
                    }
                    return s;
                } catch (NoRouteToHostException e) {
                    lastEx = e;
                    boolean timedOut = isConnectTimeout(e);
                    if (timedOut) {timeoutFailures++;}
                    // A refusal never reached the fabric, so it is not a leg in
                    // the sense the summary reports: counting it as one is what
                    // made a walk that tried no outbound tunnel at all read as
                    // "4/4 tunnel legs".
                    boolean coolingDown = isConnectCooldown(e);
                    if (coolingDown) {legsRefused++;} else {legsFailed++;}
                    int state = poolState();
                    boolean poolDown = state <= -1;
                    boolean poolBuilding = state == 0;
                    if (!hostedChecked) {
                        hostedChecked = true;
                        hostedInbound = hostedInboundCounts(dest);
                        hostedLeases = hostedLeaseCarryCounts(dest);
                    }
                    // Nothing on the other side of a self-connect to answer on: the
                    // hosted destination's inbound pool is the one leg the client's own
                    // failover cannot replace, so the remaining legs would each spend
                    // the connect floor delivering a SYN into nothing.
                    boolean hostedDead = hostedInboundIsDead(hostedInbound);
                    // ...or something to answer on, but no way in to it: the pool has
                    // tunnels and the published leases name gateways this router holds no
                    // session to, so every leg delivers into a lease already known dead.
                    boolean hostedLeasesDead = hostedLeasesUnreachable(hostedLeases);
                    boolean more = shouldContinueFailover(tunnelCount, i + 1, timeoutFailures,
                                                          poolDown, poolBuilding, coolingDown,
                                                          hostedDead, hostedLeasesDead);
                    // Per-leg detail is an intermediate step within one logical
                    // connect, so it belongs at DEBUG: at WARN it fanned a single
                    // failure out into one line per configured leg. The overall
                    // outcome is reported once, after the walk.
                    if (_log.shouldDebug()) {
                        _log.debug("Connect failed (tunnel " + i + "/" + tunnelCount + "): " +
                                   DataHelper.messageOf(e) + (more ? ", retrying" : ", giving up"));
                    }
                    if (!more) {
                        stopReason = walkStopReason(hostedDead, hostedLeasesDead, poolDown,
                                                    coolingDown, false, false,
                                                    i + 1, tunnelCount);
                        break;
                    }
                }
            }
            if (stopReason == null && (legsFailed > 0 || legsRefused > 0)) {
                // the for-loop ran out of legs without a break
                stopReason = walkStopReason(false, false, false, false, false, false,
                                            legsFailed + legsRefused, tunnelCount);
            }
        } finally {
            opt.setConnectTimeout(callerTimeoutMs);
            opt.setMaxConnectTimeout(callerMaxMs);
            opt.setSkipConnectCooldown(callerSkipCooldown);
        }
        if (legsFailed > 0 || legsRefused > 0) {
            recordHostedWalk(hostedInbound);
            if (_log.shouldInfo()) {
                long nowMs = System.currentTimeMillis();
                long remainingMs = deadlineMs == NO_DEADLINE ?
                                   -1 : Math.max(0, deadlineMs - nowMs);
                long windowMs = deadlineMs == NO_DEADLINE ?
                                -1 : Math.max(0, deadlineMs - walkStartMs);
                _log.info(walkFailureLine(destinationTag(dest), legsFailed, legsRefused,
                                          timeoutFailures, tunnelCount,
                                          lastEx != null ? DataHelper.messageOf(lastEx) : null, stopReason,
                                          remainingMs, windowMs,
                                          hostedInboundSegment(hostedInbound),
                                          hostedLeaseSegment(hostedLeases)));
            }
        }
        throw (lastEx != null) ? lastEx :
            new NoRouteToHostException("Failed to connect after " + tunnelCount + " attempts");
    }

    /**
     * <p>Why a tunnel-failover walk stopped where it did, in words.
     * <p>The count of legs that failed was reported; the reason the walk stopped
     * trying was not. Measured on a live router on 2026-12-06, 143 walks stopped
     * at leg 1 of 4 and 13 at leg 2, and nothing in the log said whether the
     * outbound pool was down, the attempt window had run out, a leg's share of
     * the window fell under streaming's connect floor, or the walk simply ran out
     * of configured legs. Those four outcomes need different fixes, and one of
     * them (a pool that is down) makes the other three irrelevant.
     * <p>Ordered by what the router can act on: a dead pool ends the walk for a
     * reason no later leg could change, a cooldown refusal ends it because every
     * remaining leg is refused in the same millisecond
     * ({@link #shouldContinueFailover(int, int, int, boolean, boolean, boolean)}),
     * and the two window bounds end it before a leg is attempted at all.
     *
     * @param poolDown true if {@link #poolState} reported the pool provably dead
     * @param coolingDown true if the last leg was streaming's cooldown refusal
     * @param deadlineExpired true if the attempt window expired before a leg ran
     * @param legBudgetTooSmall true if the window left for the next leg fell under
     *                          streaming's connect floor ({@link #legConnectTimeoutMs})
     * @param legsTried legs attempted so far, failed or refused
     * @param tunnelCount legs configured for the walk
     * @return the reason, capitalized as a log segment value, never null
     * @since 0.9.72+
     */
    static String walkStopReason(boolean poolDown, boolean coolingDown, boolean deadlineExpired,
                                 boolean legBudgetTooSmall, int legsTried, int tunnelCount) {
        return walkStopReason(false, false, poolDown, coolingDown, deadlineExpired,
                              legBudgetTooSmall, legsTried, tunnelCount);
    }

    /**
     * <p>The same reason with the self-connect case first.
     * <p>A destination this router hosts is reachable only through its own inbound
     * tunnels, so when that pool holds neither a usable tunnel nor one being built,
     * no leg of the walk can deliver a SYN - and it is the one failure the client's
     * own failover cannot work around. On a live router on 2026-12-23, 122 of 230
     * SYN-failure rows were against destinations hosted here, and walks of up to
     * eight legs spent the request's whole connect budget discovering that at leg 1.
     *
     * @param hostedInboundDead true when the destination is hosted here and its
     *                          inbound pool holds nothing usable and nothing building
     *                          ({@link #hostedInboundIsDead(int[])})
     * @param hostedLeasesDead true when the destination is hosted here and none of its
     *                         live published leases can carry the message
     *                         ({@link #hostedLeasesUnreachable(int[])}) - the tunnels
     *                         exist, the gateways the leases name do not answer
     * @param poolDown true if {@link #poolState} reported the pool provably dead
     * @param coolingDown true if the last leg was streaming's cooldown refusal
     * @param deadlineExpired true if the attempt window expired before a leg ran
     * @param legBudgetTooSmall true if the window left for the next leg fell under
     *                          streaming's connect floor ({@link #legConnectTimeoutMs})
     * @param legsTried legs attempted so far, failed or refused
     * @param tunnelCount legs configured for the walk
     * @return the reason, capitalized as a log segment value, never null
     * @since 0.9.72+
     */
    static String walkStopReason(boolean hostedInboundDead, boolean hostedLeasesDead,
                                 boolean poolDown, boolean coolingDown,
                                 boolean deadlineExpired, boolean legBudgetTooSmall,
                                 int legsTried, int tunnelCount) {
        if (hostedInboundDead) {return "No inbound tunnel for a destination we host";}
        if (hostedLeasesDead) {return "No advertised lease reaches us";}
        if (poolDown) {return "Outbound pool down";}
        if (coolingDown) {return "Destination in connect cooldown";}
        if (deadlineExpired) {return "Connect deadline expired";}
        if (legBudgetTooSmall) {return "No time left for another leg";}
        return legsTried >= tunnelCount ? "All configured legs tried" : "Walk ended early";
    }

    /**
     * <p>How a row names the destination a connect walk was for.
     * <p>Eight characters of the destination's base32 form, which is what the
     * console linkifier resolves and what streaming's "Connect to [xxxxxxxx]" row
     * prints, so a walk row and the handshake row for the same destination join on
     * the text. The hash is cached on the destination after the first call, so this
     * costs nothing on the connect path.
     *
     * @param dest the destination the walk was for, may be null
     * @return 8 characters of base32 without brackets, or null when the destination
     *         is null or its keys are not initialized, in which case the caller
     *         leaves the destination out of the row rather than naming it wrongly
     * @since 0.9.72+
     */
    static String destinationTag(Destination dest) {
        if (dest == null) {return null;}
        try {
            return dest.getHash().toShortBase32();
        } catch (IllegalStateException ise) {
            // Keys and cert not initialized: there is no hash to print.
            return null;
        }
    }

    /**
     * <p>The one line that reports a whole tunnel-failover walk.
     * <p>It used to write "4/4 tunnel legs (4 timed out)" for a walk whose four
     * legs were all refused by streaming before a SYN went out, so the count read
     * as four outbound tunnels tried and the reason read as four timeouts. Legs
     * that never reached the fabric are reported apart from legs that did, and a
     * walk that never sent a SYN says so instead of counting legs.
     * <p>The stop reason ({@link #walkStopReason}) rides beside the tallies,
     * because "1/4 tunnel legs" without it does not say whether three legs were
     * skipped or there were no more to try. It is left off the all-refused form,
     * whose subject already names the cooldown.
     * <p>The destination leads the subject. Three log shards held 244 of these rows
     * and not one of them said which destination the walk was for, so the failures
     * of a self-connect to a destination this router hosts could not be told apart
     * from a failure to an external one - the distinction the whole connect-reliability
     * question turns on. The hash is the house 8-character bracketed base32 form, the
     * same one streaming's "Connect to [xxxxxxxx] failed" row uses, so the two rows
     * join on it and the console linkifier resolves it.
     * <p>Segments move to a {@code \n* } continuation line when the reason is
     * long enough to push the emitted line past the house limit.
     *
     * @param destHash the destination the walk was connecting to, as 8 characters of
     *                 base32 without brackets; null leaves it out of the subject
     * @param legsFailed legs that ran and failed, having used an outbound tunnel
     * @param legsRefused legs streaming refused before a SYN was sent
     * @param timeoutFailures legs that failed as a connect timeout
     * @param tunnelCount legs configured for the walk
     * @param reason the last leg's failure message, may be null
     * @param stopReason why the walk stopped, from {@link #walkStopReason};
     *                   null or empty leaves the segment off
     * @param remainingMs what the request's connect deadline still held when the
     *                    walk ended, or a negative value when the request ran with
     *                    no deadline; the time-left and leg-floor segments are left
     *                    off with it
     * @param windowMs the walk window it was given - the caller's deadline less the
     *                 moment the walk began, or a negative value with no deadline;
     *                 printed beside the time left so the two bounds can be told
     *                 apart
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String walkFailureLine(String destHash, int legsFailed, int legsRefused,
                                  int timeoutFailures, int tunnelCount, String reason,
                                  String stopReason, long remainingMs, long windowMs) {
        return walkFailureLine(destHash, legsFailed, legsRefused, timeoutFailures, tunnelCount,
                               reason, stopReason, remainingMs, windowMs, null);
    }

    /**
     * <p>The same row for a walk to a destination this router hosts itself.
     * <p>Every parameter is as in the form above; the extra one carries the state of
     * the hosted destination's inbound pool, which is the only part of a self-connect
     * that no outbound tunnel can make up for.
     *
     * @param destHash the destination the walk was connecting to, as 8 characters of
     *                 base32 without brackets; null leaves it out of the subject
     * @param legsFailed legs that ran and failed, having used an outbound tunnel
     * @param legsRefused legs streaming refused before a SYN was sent
     * @param timeoutFailures legs that failed as a connect timeout
     * @param tunnelCount legs configured for the walk
     * @param reason the last leg's failure message, may be null
     * @param stopReason why the walk stopped, from {@link #walkStopReason};
     *                   null or empty leaves the segment off
     * @param remainingMs what the request's connect deadline still held when the
     *                    walk ended, or a negative value when the request ran with
     *                    no deadline
     * @param windowMs the walk window it was given, or a negative value with no
     *                 deadline
     * @param hostedSegment what the inbound pool of a destination we host had, from
     *                      {@link #hostedInboundSegment(int[])}; null leaves the
     *                      segment off, which is the case for every destination we
     *                      do not host
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String walkFailureLine(String destHash, int legsFailed, int legsRefused,
                                  int timeoutFailures, int tunnelCount, String reason,
                                  String stopReason, long remainingMs, long windowMs,
                                  String hostedSegment) {
        return walkFailureLine(destHash, legsFailed, legsRefused, timeoutFailures, tunnelCount,
                               reason, stopReason, remainingMs, windowMs, hostedSegment, null);
    }

    /**
     * <p>The same row, additionally carrying the advertised leases of a destination this
     * router hosts.
     * <p>The inbound-pool count and the lease count answer different questions and both
     * are needed to read a failed self-connect: the first says whether the destination has
     * tunnels to answer on, the second says whether this router can reach the gateways
     * those tunnels are advertised through. A pool holding seven GOOD inbound tunnels
     * alongside five advertised leases, none of them reachable, is the state 31 of 33
     * failed connects to one hosted destination were in on a live router on 2026-12-23,
     * and only the second number makes the row say so.
     *
     * @param destHash the destination the walk was connecting to, as 8 characters of
     *                 base32 without brackets; null leaves it out of the subject
     * @param legsFailed legs that ran and failed, having used an outbound tunnel
     * @param legsRefused legs streaming refused before a SYN was sent
     * @param timeoutFailures legs that failed as a connect timeout
     * @param tunnelCount legs configured for the walk
     * @param reason the last leg's failure message, may be null
     * @param stopReason why the walk stopped, from {@link #walkStopReason};
     *                   null or empty leaves the segment off
     * @param remainingMs what the request's connect deadline still held when the
     *                    walk ended, or a negative value when the request ran with
     *                    no deadline
     * @param windowMs the walk window it was given, or a negative value with no
     *                 deadline
     * @param hostedSegment what the inbound pool of a destination we host had, from
     *                      {@link #hostedInboundSegment(int[])}; null leaves the
     *                      segment off
     * @param leaseSegment what those advertised leases could carry, from
     *                     {@link #hostedLeaseSegment(int[])}; null leaves the segment
     *                     off, which is the case for every destination we do not host
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String walkFailureLine(String destHash, int legsFailed, int legsRefused,
                                  int timeoutFailures, int tunnelCount, String reason,
                                  String stopReason, long remainingMs, long windowMs,
                                  String hostedSegment, String leaseSegment) {
        StringBuilder sb = new StringBuilder(128);
        String target = destHash != null ? "Connect to [" + destHash + "] " : "Connect ";
        if (legsFailed == 0 && legsRefused > 0) {
            // streaming has already logged the window and the strike count at WARN;
            // repeating its message here only lengthens this line, and the exception
            // carries it to the caller regardless.
            sb.append(target).append("refused before any SYN was sent" +
                                   " -> Destination in connect cooldown");
        } else {
            sb.append(target).append("failed after ").append(legsFailed).append('/')
              .append(tunnelCount).append(" tunnel legs -> ")
              .append(reason != null ? reason : "no route to host");
        }
        // The stop reason leads the segments: it is the finding, the tallies only
        // break the legs down.
        List<String> segments = new ArrayList<String>(5);
        if (legsFailed > 0 && stopReason != null && !stopReason.isEmpty()) {
            segments.add("Stopped: " + stopReason);
            // The two numbers that decided it. "No time left for another leg" was
            // the whole story of 142 walks in a row on a live router without either
            // figure being printed, so the branch had to be reconstructed by pairing
            // 182 log lines to time one leg: the time the request still had, and the
            // floor a leg must clear to be started at all.
            // The window leads them. On a live router on 2026-12-22, 41 of 45 one-leg
            // walks reported "Left: 10s" and nothing said what the walk had been given
            // to spend, so the same row read the same way whether the attempt cap was
            // the bound or the request's own deadline had already clamped the walk
            // below that cap - and those two need opposite fixes.
            if (remainingMs >= 0) {
                if (windowMs >= 0) {
                    segments.add("Window: " + DataHelper.formatDuration(windowMs));
                }
                segments.add("Left: " + DataHelper.formatDuration(remainingMs));
                segments.add("Leg floor: " + DataHelper.formatDuration(MIN_CONNECT_LEG_MS));
            }
        }
        if (timeoutFailures > 0) {segments.add("Timed out: " + timeoutFailures);}
        if (legsRefused > 0) {segments.add("Refused: " + legsRefused);}
        // A destination we host is reachable only through its own inbound tunnels, so
        // their state explains a self-connect failure in a way no outbound-tunnel
        // tally can: 122 of 230 SYN-failure rows on a live router on 2026-12-23 were
        // against destinations this router hosts itself, and the row said only
        // "1/8 tunnel legs". It follows the tallies, which say how far the walk got,
        // because this says what it was walking into.
        if (hostedSegment != null && !hostedSegment.isEmpty()) {
            segments.add(hostedSegment);
        }
        if (leaseSegment != null && !leaseSegment.isEmpty()) {
            segments.add(leaseSegment);
        }
        // Length of the line being built, not of the whole entry, so a wrapped
        // entry packs its segments onto the continuation line instead of spending
        // one line each.
        int lineLen = sb.length();
        for (String seg : segments) {
            if (lineLen + 3 + seg.length() <= 100) {
                sb.append(" * ").append(seg);
                lineLen += 3 + seg.length();
            } else {
                sb.append("\n* ").append(seg);
                lineLen = 3 + seg.length();
            }
        }
        return sb.toString();
    }

    /**
     * <p>Whether another tunnel-failover attempt is worthwhile after a connect failure.
     * <p>
     * Stops immediately when the outbound pool is provably dead (no valid tunnels,
     * none building). Further legs cannot succeed and each leg may burn the full
     * connect timeout.  When a timeout occurred, walks <b>all</b> configured legs
     * (up to {@code tunnelCount}) so a pool with several dead tunnels does not
     * give up after {@link #MAX_TIMEOUT_FAILOVER} legs while healthy legs remain
     * untried.  Non-timeout failures (NoRoute, refused) also walk all legs.
     *
     * @param tunnelCount configured max failover legs (max inbound/outbound quantity)
     * @param attemptsMade legs already attempted (1-based)
     * @param timeoutFailures consecutive timeout-style failures so far
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true after the failure
     * @return true to try the next tunnel leg
     * @since 0.9.71+
     */
    static boolean shouldContinueFailover(int tunnelCount, int attemptsMade, int timeoutFailures, boolean poolDown) {
        return shouldContinueFailover(tunnelCount, attemptsMade, timeoutFailures, poolDown, false);
    }

    /**
     * <p>Whether another tunnel-failover attempt is worthwhile after a connect failure.
     * <p>
     * Stops immediately when the outbound pool is provably dead.  Otherwise walks
     * all configured legs ({@code attemptsMade < tunnelCount}) regardless of how
     * many were timeouts — giving up after {@link #MAX_TIMEOUT_FAILOVER} while
     * healthy legs remain wastes the failover budget and surfaces "giving up" at
     * tunnel 1/4.  {@code poolBuilding} no longer extends the timeout cap; it is
     * retained for call-site compatibility and future tuning.
     *
     * @param tunnelCount configured max failover legs (max inbound/outbound quantity)
     * @param attemptsMade legs already attempted (1-based)
     * @param timeoutFailures consecutive timeout-style failures so far
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true after the failure
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @return true to try the next tunnel leg
     * @since 0.9.71+
     */
    static boolean shouldContinueFailover(int tunnelCount, int attemptsMade, int timeoutFailures,
                                          boolean poolDown, boolean poolBuilding) {
        return shouldContinueFailover(tunnelCount, attemptsMade, timeoutFailures, poolDown,
                                      poolBuilding, false);
    }

    /**
     * <p>Whether another tunnel-failover attempt is worthwhile after a connect
     * failure, including the case where streaming refused the attempt outright.
     * <p>A refusal ends the walk. The failover exists to reach the destination by
     * a <em>different outbound tunnel</em>, and a refusal is not a verdict about
     * a tunnel: streaming gates it on the destination's cooldown, so once one leg
     * is refused every remaining leg of the same walk is refused too, in the same
     * millisecond, without a SYN and without an outbound tunnel being used.
     * <p>Measured on a live router on 2026-11-24: a walk that should have tried
     * four outbound tunnels reported "4/4 tunnel legs" having tried none of them
     * — legs 1 through 3 were all refused at 0 ms — and across the window 308
     * legs were refused against 49 that sent a SYN. Walking them cost nothing but
     * it also bought nothing, and it hid from the log that the failover never ran.
     *
     * @param tunnelCount configured max failover legs (max inbound/outbound quantity)
     * @param attemptsMade legs already attempted (1-based)
     * @param timeoutFailures consecutive timeout-style failures so far
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true after the failure
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @param coolingDown true when the failure is streaming's cooldown refusal,
     *                    carrying how long the destination is still cooling down
     * @return true to try the next tunnel leg
     * @since 0.9.72+
     */
    static boolean shouldContinueFailover(int tunnelCount, int attemptsMade, int timeoutFailures,
                                          boolean poolDown, boolean poolBuilding,
                                          boolean coolingDown) {
        return shouldContinueFailover(tunnelCount, attemptsMade, timeoutFailures, poolDown,
                                      poolBuilding, coolingDown, false, false);
    }

    /**
     * <p>Whether another tunnel-failover attempt is worthwhile, including the case
     * where the destination is one this router hosts itself.
     * <p>A hosted destination is reachable only through its own inbound tunnels, so
     * when that pool holds neither a usable tunnel nor one being built, every
     * remaining leg delivers its SYN into nothing and each one may burn the full
     * connect floor. This is the same fail-fast the dead outbound pool earns, on the
     * side of a self-connect the client's tunnel pool cannot work around: on a live
     * router on 2026-12-23, 122 of 230 SYN-failure rows were against destinations
     * hosted here, and 52 of those walks stopped at leg 1 or 2 of 8 on their own,
     * leaving the rest of the request's connect budget to be spent on legs that
     * could not land.
     *
     * @param tunnelCount configured max failover legs (max inbound/outbound quantity)
     * @param attemptsMade legs already attempted (1-based)
     * @param timeoutFailures consecutive timeout-style failures so far
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true after the failure
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @param coolingDown true when the failure is streaming's cooldown refusal,
     *                    carrying how long the destination is still cooling down
     * @param hostedInboundDead true when the destination is hosted here and its
     *                          inbound pool holds nothing usable and nothing building
     *                          ({@link #hostedInboundIsDead(int[])})
     * @param hostedLeasesDead true when the destination is hosted here, publishes live
     *                         leases, and none of them can carry the message
     *                         ({@link #hostedLeasesUnreachable(int[])}) - the pool has
     *                         tunnels, but this router cannot reach the gateways the
     *                         published leases name
     * @return true to try the next tunnel leg
     * @since 0.9.72+
     */
    static boolean shouldContinueFailover(int tunnelCount, int attemptsMade, int timeoutFailures,
                                          boolean poolDown, boolean poolBuilding,
                                          boolean coolingDown, boolean hostedInboundDead,
                                          boolean hostedLeasesDead) {
        if (poolDown || coolingDown || hostedInboundDead || hostedLeasesDead) {return false;}
        // Walk every configured leg: a timeout on leg 1 must not prevent
        // trying legs 2..N when the pool still has capacity.
        return attemptsMade < tunnelCount;
    }

    /**
     * <p>Pure decision: is this leg exempt from the per-destination connect
     * cooldown the walk's own earlier legs may have earned?
     * <p>Streaming refuses a connect to a destination that just failed, before a
     * SYN is queued, and a refusal ends the walk
     * ({@link #shouldContinueFailover(int, int, int, boolean, boolean, boolean)}).
     * The strike that refuses leg 2 was earned by leg 1, on a different outbound
     * tunnel, so the walk's remaining tunnels were never tried: measured on a
     * live router on 2026-12-06, 138 walks stopped at leg 1 of 4 and only 15
     * reached leg 2. The first leg stays subject to the cooldown — that is the
     * case the cooldown exists for, a caller dialing a destination it failed to
     * reach moments ago over the same paths.
     *
     * @param legIndex zero-based index of the leg about to be attempted
     * @return true when this leg must not be refused by a running cooldown
     * @since 0.9.72+
     */
    static boolean legSkipsConnectCooldown(int legIndex) {
        return legIndex > 0;
    }

    /**
     * <p>Whether the outer HTTP connect loop should retry after a failure.
     * createI2PSocketWithFailover already walked every tunnel leg; this
     * decides whether to re-enter that walk.
     * <p>Policy: always allow at least one timeout retry so a pool that was
     * mid-build when the first walk started can finish its replacements.
     * While {@code poolBuilding}, allow a second timeout wait (the in-flight
     * builds may still complete).  Stop immediately when the pool is
     * provably dead, or when the general connect budget is exhausted.
     *
     * @param connectAttempts total connect attempts so far (1-based after failure)
     * @param timeoutConnectAttempts timeout-style attempts so far
     * @param timedOut true when the failure classified as a connect timeout
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @param browserClosed true if the browser already hung up (abort now)
     * @return true to sleep and retry the outer connect loop
     * @since 0.9.71+
     */
    static boolean shouldOuterRetryConnect(int connectAttempts, int timeoutConnectAttempts,
                                           boolean timedOut, boolean poolDown,
                                           boolean poolBuilding, boolean browserClosed) {
        return shouldOuterRetryConnect(connectAttempts, timeoutConnectAttempts, timedOut, poolDown,
                                       poolBuilding, browserClosed, poolBuilding ? 2 : 1);
    }

    /**
     * <p>Whether the outer HTTP connect loop should retry after a failure, with the
     * timeout-attempt ceiling supplied by the caller.
     * <p>The ceiling is the one knob that decides whether a connect that died fast
     * gets another chance. A handshake on a path that is dropping SYN-ACKs now
     * tears itself down after a few seconds, per
     * {@code Connection.computeSynPhaseBudgetMs()}, instead of grinding through the
     * whole connect window, and the evidence says the next attempt is the good one:
     * measured against one remote eepsite, handshakes that completed took
     * 647-1704 ms, so a fresh connection is far cheaper than the handshake it
     * replaces. Capping timeout-classified attempts at one throws that away and
     * fails the request; the ceiling is therefore sized from the deadline budget
     * that is actually left ({@link #maxTimeoutConnectRetries}).
     *
     * @param connectAttempts total connect attempts so far (1-based after failure)
     * @param timeoutConnectAttempts timeout-style attempts so far
     * @param timedOut true when the failure classified as a connect timeout
     * @param poolDown true if {@link #poolIsDefinitivelyDown} was true
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @param browserClosed true if the browser already hung up (abort now)
     * @param maxTimeoutRetries ceiling on timeout-classified attempts, from
     *                          {@link #maxTimeoutConnectRetries(long, long, boolean)}
     * @return true to sleep and retry the outer connect loop
     * @since 0.9.72+
     */
    static boolean shouldOuterRetryConnect(int connectAttempts, int timeoutConnectAttempts,
                                           boolean timedOut, boolean poolDown,
                                           boolean poolBuilding, boolean browserClosed,
                                           int maxTimeoutRetries) {
        if (browserClosed) {return false;}
        if (poolDown) {return false;}
        if (connectAttempts >= I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES) {return false;}
        if (timedOut) {
            return timeoutConnectAttempts < Math.max(1, maxTimeoutRetries);
        }
        return true;
    }

    /**
     * <p>Whether the outer HTTP connect loop should retry after a failure,
     * given the single pool-state snapshot taken for that failure.
     * <p>
     * Both derived flags ({@code poolDown}, {@code poolBuilding}) come from
     * one {@link #poolState} reading so a failure never mixes two pool
     * observations — the reflective pool query is relatively expensive and
     * one failure must not repeat it.  Stops immediately when the shared
     * request deadline has passed, regardless of remaining attempt budget.
     *
     * @param connectAttempts total connect attempts so far (1-based after failure)
     * @param timeoutConnectAttempts timeout-style attempts so far
     * @param timedOut true when the failure classified as a connect timeout
     * @param poolState the single {@link #poolState} reading for this failure
     * @param deadlineExpired true when the shared request deadline has passed
     * @return true to sleep and retry the outer connect loop
     * @since 0.9.71+
     */
    static boolean shouldOuterRetryConnect(int connectAttempts, int timeoutConnectAttempts,
                                           boolean timedOut, int poolState,
                                           boolean deadlineExpired) {
        if (deadlineExpired) {return false;}
        return shouldOuterRetryConnect(connectAttempts, timeoutConnectAttempts, timedOut,
                                       poolState <= -1, poolState == 0, false);
    }

    /**
     * <p>Ceiling on timeout-classified connect attempts that the remaining request
     * deadline can pay for.
     * <p>The fixed ceiling of one (two while the pool is building) was calibrated
     * for attempts that each burn most of a 30 s connect timeout, where a second
     * try genuinely cannot fit. It is the wrong shape for an attempt that fails
     * fast: the shared request deadline is
     * {@link I2PTunnelHTTPClient#REQUEST_CONNECT_DEADLINE_MS}, so a handshake that
     * gave up after a few seconds leaves the budget almost untouched, and the next
     * attempt is measured to be the cheap one. Size the ceiling from what is left
     * instead, charging each attempt the time the last one actually took, and
     * bound the total by {@link #MAX_TIMEOUT_CONNECT_RETRIES} so a destination that
     * is simply gone still fails in bounded time.
     *
     * @param remainingDeadlineMs ms left before the shared connect deadline
     *                            (negative or 0 means the budget is spent)
     * @param observedAttemptMs wall time the attempt just failed after; 0 or less
     *                          falls back to {@link #MIN_CONNECT_ATTEMPT_STEP_MS}
     * @param poolBuilding true when {@link #poolState} reports builds in flight,
     *                     which keeps the historical two-attempt floor
     * @return the ceiling on timeout-classified attempts, at least 1
     * @since 0.9.72+
     */
    static int maxTimeoutConnectRetries(long remainingDeadlineMs, long observedAttemptMs,
                                        boolean poolBuilding) {
        return maxTimeoutConnectRetries(remainingDeadlineMs, observedAttemptMs, poolBuilding,
                                        MAX_CONNECT_SPEND_MS);
    }

    /**
     * <p>Whether the outer HTTP connect loop should retry after a failure, with the
     * per-request connect-spend cap supplied by the caller.
     *
     * @param remainingDeadlineMs ms left before the shared connect deadline
     *                            (negative or 0 means the budget is spent)
     * @param observedAttemptMs wall time the attempt just failed after; 0 or less
     *                          falls back to {@link #MIN_CONNECT_ATTEMPT_STEP_MS}
     * @param poolBuilding true when {@link #poolState} reports builds in flight
     * @param connectSpendCapMs ceiling on the wall time this request may spend on
     *                          connect attempts, from
     *                          {@link #MAX_CONNECT_SPEND_MS}; &lt;= 0 means no cap
     *                          beyond the deadline
     * @return the ceiling on timeout-classified attempts, at least 1
     * @since 0.9.72+
     */
    static int maxTimeoutConnectRetries(long remainingDeadlineMs, long observedAttemptMs,
                                        boolean poolBuilding, long connectSpendCapMs) {
        int floor = poolBuilding ? 2 : 1;
        if (remainingDeadlineMs <= 0) {return floor;}
        long budget = connectSpendCapMs > 0
                      ? Math.min(remainingDeadlineMs, connectSpendCapMs)
                      : remainingDeadlineMs;
        long step = Math.max(MIN_CONNECT_ATTEMPT_STEP_MS, observedAttemptMs);
        long affordable = budget / step;
        if (affordable <= floor) {return floor;}
        return (int) Math.min(MAX_TIMEOUT_CONNECT_RETRIES, affordable);
    }

    /**
     * <p>Ceiling on the wall time one request spends on connect attempts, and the
     * budget each attempt is given by {@link #attemptDeadlineMs(long, long)}.
     * <p>The shared request deadline is
     * {@link I2PTunnelHTTPClient#REQUEST_CONNECT_DEADLINE_MS} (150s), which is
     * far more than a browser should wait for the first byte of a small asset:
     * sizing the retry ceiling against it allowed four 4s give-ups plus backoff,
     * measured end-to-end at 25s for a single image, against a 10.9s p90 before
     * the give-up existed.
     * <p>Raised from 15s to 30s on a router whose outbound pools had drained to
     * 2-3 of 8 tunnels: there a handshake does not fail in 4s, it fails at the
     * connect-window floor after 10-15s, and a 15s budget bought exactly one
     * attempt — the retry ceiling it sizes came out at zero, so the request
     * died on a single handshake.
     * <p>Sized from the attempt window rather than picked: two windows at
     * {@link #MIN_FAILOVER_LEGS_PER_ATTEMPT} legs at {@link #MIN_CONNECT_LEG_MS}, so
     * a request on a pool small enough for the minimum window can make two walks. On
     * a wider pool one walk already tries every tunnel in it, because
     * {@link #walkWindowMs(int)} gives the attempt a leg for each configured tunnel,
     * so the ceiling this cap sizes comes out at one there by design - a second walk
     * would ask the same tunnels again. Measured on a live router on 2026-12-24
     * against an eight-tunnel client pool: 21 of 31 failed walks reached 8/8 tunnel
     * legs, and the give-up rows reading "Connect timed out after 1 attempt" fell
     * from 20 in one window to 1 in the next. The hard ceiling
     * {@link #MAX_TIMEOUT_CONNECT_RETRIES} still bounds the total.
     *
     * @since 0.9.72+
     */
    static final long MAX_CONNECT_SPEND_MS = 2 * I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;

    /**
     * <p>Failover legs one attempt window has to be able to hold. The attempt cap
     * below is derived from this and {@link #MIN_CONNECT_LEG_MS} rather than
     * picked, so the two cannot drift apart and leave the walk structurally
     * unable to reach the leg the failover exists for.
     * <p>Four, not two. The case the walk is for is a pool holding several
     * outbound tunnels of which some are dropping SYNs, and a walk that can only
     * ever start the first tunnels never gets to a working one. The proxy
     * configures eight outbound tunnels, so a two-leg walk tries a quarter of the
     * pool per walk and, with the retry ceiling at two walks per request, half of
     * it per request - and the destination that answers on the fifth tunnel reads
     * as a 504. Measured on a live router on 2026-12-22: 142 of 142 failing walks
     * ended with "No time left for another leg", 114 of them after the first leg of
     * eight, and none past the second, while the legs ran 14.9s at the median and
     * 17.2s at the worst of 182 measured legs.
     * <p>This is the floor, not the window. A walk sized only to it still covers
     * half of an eight-tunnel pool: measured on 2026-12-23, 13 of 13 failing walks
     * ended at "failed after 4/8 tunnel legs" with 4.1s to 4.9s left, under the leg
     * floor, and 94 of 101 connects to one hosted destination died that way. The
     * window a walk actually gets comes from {@link #walkWindowMs(int)}, which
     * follows the configured pool.
     *
     * @since 0.9.72+ (four legs on 2026-12-23)
     */
    static final int MIN_FAILOVER_LEGS_PER_ATTEMPT = 4;

    /**
     * <p>Wall time (ms) an attempt window carries on top of the legs it must hold,
     * for what a leg costs besides its own connect timeout: the per-destination
     * permit queue, the destination lookup, and the gap between streaming giving up
     * and the next leg starting.
     * <p>Four seconds, from the live measurement rather than picked: legs ran 14.9s
     * at the median against a 16s floor, and 17.2s at the worst, so the leg itself
     * fits under the floor and the shortfall that ended 142 walks in a row is the
     * overhead around it. Without the slack the second leg of a two-leg window is
     * refused by {@link #legConnectTimeoutMs(long, long, long, int)} on the floor.
     *
     * @since 0.9.72+
     */
    static final long CONNECT_LEG_SLACK_MS = 4 * 1000;

    /**
     * <p>Wall time one failover walk may take, capped out of the request's
     * {@link #MAX_CONNECT_SPEND_MS} budget by {@link #attemptDeadlineMs(long, long)}.
     * <p>This is the <b>minimum</b> window. The window a walk to a given
     * destination actually gets is {@link #walkWindowMs(int)}, which holds a leg
     * for every tunnel that destination's pool is configured with - a walk sized
     * only to this constant tries four of an eight-tunnel pool's tunnels and stops.
     * <p>Sized from the leg floor, not picked: it has to hold
     * {@link #MIN_FAILOVER_LEGS_PER_ATTEMPT} legs at {@link #MIN_CONNECT_LEG_MS}
     * plus {@link #CONNECT_LEG_SLACK_MS}, and it stays inside
     * {@link #MAX_CONNECT_SPEND_MS} so the retry ceiling still has a budget to size
     * itself against.
     * <p>The legs have to fit with room to spare, not exactly. Measured on a live
     * router on 2026-12-22: 142 of 142 failing walks ended with "No time left for
     * another leg", 114 of them after the first leg of eight, and none past the
     * second, while the legs themselves ran 14.9s at the median and 17.2s at the
     * worst of 182 measured legs. A window of exactly two floors therefore buys
     * one walk in practice, and the destination that failed the first leg opened
     * 4.3s later on the leg the walk never started.
     * <p>The window alone does not deliver those legs. Measured live on
     * 2026-11-24 a 15s window left 6.2s after a leg died at 8.8s, under the leg
     * floor, and the walk reported "Connect failed after 1/4 tunnel legs" for a
     * pool holding four outbound tunnels. Raising the window to 20s changed
     * nothing: {@link #legConnectTimeoutMs(long, long, long, int)} gave the first
     * leg {@code min(30s, 20s)}, streaming ran it to its SYN give-up at 18s, and
     * the same one-leg walk came out the other end. The window is only honoured
     * because each leg now takes its share of it.
     *
     * @since 0.9.72+
     */
    static final long MAX_CONNECT_ATTEMPT_MS =
            MIN_CONNECT_LEG_MS * MIN_FAILOVER_LEGS_PER_ATTEMPT + CONNECT_LEG_SLACK_MS;

    /**
     * <p>Smallest per-attempt cost (ms) charged against the remaining deadline by
     * {@link #maxTimeoutConnectRetries}, so a connect that failed almost
     * immediately cannot make the budget look like it buys an unlimited number of
     * attempts.
     *
     * @since 0.9.72+
     */
    static final long MIN_CONNECT_ATTEMPT_STEP_MS = 1000;

    /**
     * <p>Hard ceiling on timeout-classified connect attempts, however much deadline
     * budget is left, so an unreachable destination fails in bounded time instead
     * of spending the whole request budget on handshakes.
     *
     * @since 0.9.72+
     */
    static final int MAX_TIMEOUT_CONNECT_RETRIES = 4;

    /**
     * <p>Whether the outer HTTP connect loop should retry after a failure, given the
     * single pool-state snapshot and the deadline budget left for this request.
     *
     * @param connectAttempts total connect attempts so far (1-based after failure)
     * @param timeoutConnectAttempts timeout-style attempts so far
     * @param timedOut true when the failure classified as a connect timeout
     * @param poolState the single {@link #poolState} reading for this failure
     * @param deadlineExpired true when the shared request deadline has passed
     * @param maxTimeoutRetries ceiling on timeout-classified attempts, from
     *                          {@link #maxTimeoutConnectRetries(long, long, boolean)}
     * @return true to sleep and retry the outer connect loop
     * @since 0.9.72+
     */
    static boolean shouldOuterRetryConnect(int connectAttempts, int timeoutConnectAttempts,
                                           boolean timedOut, int poolState,
                                           boolean deadlineExpired, int maxTimeoutRetries) {
        if (deadlineExpired) {return false;}
        return shouldOuterRetryConnect(connectAttempts, timeoutConnectAttempts, timedOut,
                                       poolState <= -1, poolState == 0, false, maxTimeoutRetries);
    }

    /**
     * <p>Compute the shared connect deadline for a request starting now.
     *
     * @param nowMs current time in ms since the epoch
     * @return the absolute deadline ({@code nowMs + REQUEST_CONNECT_DEADLINE_MS})
     * @since 0.9.71+
     */
    static long connectDeadlineFrom(long nowMs) {
        return nowMs + REQUEST_CONNECT_DEADLINE_MS;
    }

    /**
     * <p>Whether a shared connect deadline has passed.
     * Pure decision — no clock access, safe for unit tests.  With
     * {@link #NO_DEADLINE} this is always false, so callers that have not
     * adopted the shared budget keep their original behavior.
     *
     * @param deadlineMs absolute deadline in ms since the epoch
     * @param nowMs current time in ms since the epoch
     * @return true when {@code nowMs} has reached or passed the deadline
     * @since 0.9.71+
     */
    static boolean isDeadlineExpired(long deadlineMs, long nowMs) {
        return nowMs >= deadlineMs;
    }

    /**
     * <p>Clamp a requested timeout to the time left before a shared deadline.
     * Used for naming lookups, retry sleeps, and per-leg connect timeouts so
     * no single step can spend budget the rest of the request still needs.
     * Pure decision. No clock access, safe for unit tests.
     *
     * @param requestedMs the timeout the step would use with no deadline
     * @param deadlineMs absolute deadline in ms since the epoch, or {@link #NO_DEADLINE}
     * @param nowMs current time in ms since the epoch
     * @return the requested timeout reduced to the remaining budget; 0 when
     * the deadline has passed (callers must skip the step)
     * @since 0.9.71+
     */
    static long clampToDeadlineMs(long requestedMs, long deadlineMs, long nowMs) {
        long remainingMs = isDeadlineExpired(deadlineMs, nowMs) ? 0 : deadlineMs - nowMs;
        return Math.min(requestedMs, remainingMs);
    }

    /**
     * <p>Compute the connect timeout to apply to one failover leg under a
     * shared deadline. Pure decision. No clock access, safe for unit tests.
     * <p>Three behaviors the raw clamp lacked: a caller that requested no
     * timeout at all ({@code requestedMs <= 0}, which streaming can report
     * when its effective connect window is not yet established) gets
     * {@link #DEFAULT_CONNECT_TIMEOUT} instead of waiting forever against a
     * wall-clock budget; the result is clamped to the remaining budget; and
     * a budget smaller than {@link #MIN_CONNECT_LEG_MS} returns {@code -1}
     * so the walk skips the leg rather than starting an attempt streaming
     * will cut short anyway. With {@link #NO_DEADLINE} the requested value
     * is passed through untouched, preserving legacy behavior for callers
     * that have not adopted the shared budget.
     *
     * <p>The leg also takes no more than its share of what is left. Handing a leg
     * the whole remaining window is what made a four-leg walk die on the first
     * tunnel: the leg ran to streaming's SYN give-up, the seconds left fell under
     * {@link #MIN_CONNECT_LEG_MS}, and the walk reported one leg of four while the
     * pool held several outbound tunnels. The share is sized by how many legs the
     * time left can still hold at the floor, so the window is spent on the tunnels
     * the failover exists to try rather than on the first one it finds.
     *
     * @param requestedMs the leg timeout the options carry; {@code <= 0} means no timeout requested
     * @param deadlineMs absolute deadline in ms since the epoch, or {@link #NO_DEADLINE}
     * @param nowMs current time in ms since the epoch
     * @param legsRemaining legs this walk has still not started, this one included
     * @return the timeout to apply to the options, or {@code -1} to skip this leg
     * @since 0.9.71+ (the {@code legsRemaining} share is 0.9.72+)
     */
    static long legConnectTimeoutMs(long requestedMs, long deadlineMs, long nowMs,
                                    int legsRemaining) {
        if (deadlineMs == NO_DEADLINE) {return requestedMs;}
        long remainingMs = isDeadlineExpired(deadlineMs, nowMs) ? 0 : deadlineMs - nowMs;
        if (remainingMs < MIN_CONNECT_LEG_MS) {return -1;}
        long budgeted = requestedMs > 0 ? requestedMs : DEFAULT_CONNECT_TIMEOUT;
        // Never plan for more legs than the floor can fit, or every leg ends up
        // below it and the walk starts none. Dividing by that count keeps each
        // share at or above the floor without a further clamp.
        long fits = Math.max(1, remainingMs / MIN_CONNECT_LEG_MS);
        long legs = Math.min(Math.max(1, legsRemaining), fits);
        return Math.min(budgeted, remainingMs / legs);
    }

    /**
     * <p>The per-socket cap on the connect window for one failover leg. Pure
     * decision. No clock access, safe for unit tests.
     * <p>Streaming derives the window as {@code connectTimeout x Tuner
     * multiplier}, then clamps it to the per-socket cap when one is set,
     * otherwise to the router-wide {@code i2p.streaming.maxConnectTimeout}. A
     * leg budget on its own is therefore advisory: the multiplier can double it.
     * Returning the leg budget as the cap is what makes the budget real.
     * <p>A caller that set its own cap keeps it when it is tighter, so an
     * explicit per-tunnel ceiling is never loosened here.
     *
     * @param legTimeoutMs the connect timeout chosen for this leg, {@code <= 0}
     *                     when none was requested
     * @param callerMaxMs the cap the caller's options already carry, 0 when they
     *                    defer to the router-wide default
     * @return the cap to apply to the options, 0 to leave the default in force
     * @since 0.9.72+
     */
    static long legConnectCapMs(long legTimeoutMs, long callerMaxMs) {
        if (legTimeoutMs <= 0) {return callerMaxMs;}
        if (callerMaxMs > 0) {return Math.min(callerMaxMs, legTimeoutMs);}
        return legTimeoutMs;
    }

    /**
     * <p>The deadline for one failover walk, as opposed to the whole request. Pure
     * decision. No clock access, safe for unit tests.
     * <p>A walk that runs to the request deadline leaves the retry loop nothing
     * to spend, so a request whose first handshake failed reports failure after
     * one long wait instead of several short ones. Capping the walk at
     * {@link #MAX_CONNECT_ATTEMPT_MS} leaves the rest of the budget for
     * attempts made against fresh tunnels and a fresh pool state.
     *
     * @param requestDeadlineMs the request's absolute deadline, or
     *                          {@link #NO_DEADLINE}
     * @param attemptStartMs wall clock at which this attempt started
     * @return the absolute deadline for this attempt
     * @since 0.9.72+
     */
    static long attemptDeadlineMs(long requestDeadlineMs, long attemptStartMs) {
        return attemptDeadlineMs(requestDeadlineMs, attemptStartMs,
                                 MIN_FAILOVER_LEGS_PER_ATTEMPT);
    }

    /**
     * <p>The walk deadline for a destination whose pool holds {@code tunnelCount}
     * tunnels. Pure decision, no clock access.
     * <p>The window has to hold a leg for every tunnel the walk will try. Measured
     * on a live router on 2026-12-23: against the proxy's eight-tunnel client pool
     * with the four-leg window, 13 of 13 failing walks ended at "failed after 4/8
     * tunnel legs" with 4.1s to 4.9s left - under the 16s floor, so the fifth leg
     * was refused rather than skipped for want of time - and 94 of 101 connects to
     * one hosted destination died that way. The walk loop already iterates the full
     * configured count; only the window was sized for half of it.
     * <p>Two walks of four legs and one walk of eight cost the same wall time out
     * of the request's {@link #REQUEST_CONNECT_DEADLINE_MS}, and the single walk
     * reaches twice as many tunnels, so the longer window trades nothing away.
     *
     * @param requestDeadlineMs the request's absolute deadline, or
     *                          {@link #NO_DEADLINE}
     * @param attemptStartMs wall clock at which this attempt started
     * @param tunnelCount legs this walk has to hold, from {@link
     *                    #configuredTunnelCount()}
     * @return the absolute deadline for this attempt
     * @since 0.9.72+
     */
    static long attemptDeadlineMs(long requestDeadlineMs, long attemptStartMs, int tunnelCount) {
        if (requestDeadlineMs == NO_DEADLINE) {return NO_DEADLINE;}
        return Math.min(requestDeadlineMs, attemptStartMs + walkWindowMs(tunnelCount));
    }

    /**
     * <p>Wall time (ms) one failover walk needs to hold {@code tunnelCount} legs -
     * each leg at {@link #MIN_CONNECT_LEG_MS}, plus {@link #CONNECT_LEG_SLACK_MS}
     * for what a leg costs around its own connect timeout. Never less than
     * {@link #MAX_CONNECT_ATTEMPT_MS}, the window a walk holds even for a pool
     * configured with fewer tunnels than {@link #MIN_FAILOVER_LEGS_PER_ATTEMPT}.
     *
     * @param tunnelCount legs the walk has to hold
     * @return the walk window in ms
     * @since 0.9.72+
     */
    static long walkWindowMs(int tunnelCount) {
        int legs = Math.max(MIN_FAILOVER_LEGS_PER_ATTEMPT, tunnelCount);
        return legs * MIN_CONNECT_LEG_MS + CONNECT_LEG_SLACK_MS;
    }

    /**
     * <p>One-shot deadline extension for a request whose outbound tunnel pool is
     * still building when the shared deadline runs out. Pure decision. No
     * clock access, safe for unit tests.
     * <p>Pool state 0 means the pool exists with no valid tunnel yet but
     * builds are in progress: no connect leg can succeed until one lands,
     * and a healthy first build finishes well inside the grace window.
     * Without this, a request racing a cold pool died at the full budget a
     * few seconds before its pool came up — the observed SYN-timeout
     * failure mode. The extension is granted at most once per request so
     * the worst case stays bounded by
     * {@link #REQUEST_CONNECT_DEADLINE_MS} + {@link #POOL_BUILD_DEADLINE_GRACE_MS},
     * and only when the deadline has actually expired (an expiring request
     * with a healthy pool still fails on schedule).
     *
     * @param deadlineMs current deadline in ms since the epoch
     * @param nowMs current time in ms since the epoch
     * @param poolState latest {@link #poolState} reading (0 = still building)
     * @param alreadyExtended true if this request already consumed its grace
     * @return the extended deadline, or {@code deadlineMs} unchanged when no
     * extension applies
     * @since 0.9.71+
     */
    static long extendDeadlineForBuildingPool(long deadlineMs, long nowMs, int poolState,
                                              boolean alreadyExtended) {
        if (alreadyExtended || poolState != 0 || !isDeadlineExpired(deadlineMs, nowMs))
            return deadlineMs;
        return deadlineMs + POOL_BUILD_DEADLINE_GRACE_MS;
    }

    /**
     * <p>For timeout wording.
     *
     * @param e the throwable whose cause chain, up to eight links deep, is scanned
     * @return true if the cause chain looks like a connect/read timeout
     * @since 0.9.71+
     */
    static boolean isConnectTimeout(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 8) {
            String m = t.getMessage();
            if (m != null) {
                String lm = m.toLowerCase(Locale.US);
                if (lm.contains("timed out") || lm.contains("timeout")) {return true;}
            }
            Throwable cause = t.getCause();
            if (cause == t) {break;}
            t = cause;
        }
        return false;
    }

    /**
     * <p>Streaming's wording for a connect it refused before a SYN went out, because
     * the destination's own connect cooldown was still running, and the suffix it
     * appends with how much of that window is left.
     * <p>This mirrors {@code ConnectionManager.ERR_CONNECT_BACKOFF} and
     * {@code ConnectionManager.BACKOFF_LEFT}. The two modules meet only through
     * the exception message — {@code ConnectionManager} is package-private — so
     * the wording is pinned by a test on each side rather than by a shared symbol.
     *
     * @since 0.9.72+
     */
    static final String CONNECT_COOLDOWN_ERROR =
        "Connect deferred: destination in connect cooldown";

    /**
     * <p>What {@link #CONNECT_COOLDOWN_ERROR} is followed by when the refusal
     * carries its window.
     *
     * @since 0.9.72+
     */
    static final String CONNECT_COOLDOWN_LEFT = " * Cooldown left: ";

    /**
     * <p>Did streaming refuse this connect outright, rather than a path failing to
     * answer? The distinction decides what a retry can achieve: a leg that timed
     * out says nothing about the other outbound tunnels the pool holds, so the
     * failover walk should try them; a refusal is streaming's verdict about the
     * <em>destination</em>, and every remaining leg of the walk will be refused
     * the same way in the same instant.
     * <p>Measured on a live router on 2026-11-24: 308 legs were refused in 0 ms
     * against 49 that ever sent a SYN, and the walk still reported "4/4 tunnel
     * legs" as though it had tried four outbound tunnels.
     *
     * @param e the throwable whose cause chain, up to eight links deep, is scanned
     * @return true if the failure is a cooldown refusal, not a path failure
     * @since 0.9.72+
     */
    static boolean isConnectCooldown(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 8) {
            String m = t.getMessage();
            if (m != null && m.startsWith(CONNECT_COOLDOWN_ERROR)) {return true;}
            Throwable cause = t.getCause();
            if (cause == t) {break;}
            t = cause;
        }
        return false;
    }

    /**
     * <p>How much longer the destination's connect cooldown has to run, as the
     * refusal reported it.
     * <p>The refusal is only useful if the caller can wait it out: a caller that
     * sleeps on its own fixed ladder can spend its whole connect budget inside
     * the window and still never make an attempt after it lapses. Measured live:
     * one request slept 1s, 2s, 4s, 8s, 16s and 32s — 63s — against a 39s
     * window, and died at its deadline without a second SYN.
     *
     * @param e the throwable whose cause chain, up to eight links deep, is scanned
     * @return the cooldown left in ms, or -1 when the failure is not a refusal or
     *         the refusal carried no window
     * @since 0.9.72+
     */
    static long connectCooldownMs(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 8) {
            String m = t.getMessage();
            if (m != null && m.startsWith(CONNECT_COOLDOWN_ERROR + CONNECT_COOLDOWN_LEFT)) {
                int at = (CONNECT_COOLDOWN_ERROR + CONNECT_COOLDOWN_LEFT).length();
                long seconds = 0;
                int digits = 0;
                while (at < m.length() && Character.isDigit(m.charAt(at))) {
                    seconds = seconds * 10 + (m.charAt(at) - '0');
                    digits++;
                    at++;
                }
                // No digits, or not the seconds unit streaming writes, is not a
                // window we can act on.
                if (digits > 0 && at < m.length() && m.charAt(at) == 's') {
                    return seconds * 1000;
                }
                return -1;
            }
            Throwable cause = t.getCause();
            if (cause == t) {break;}
            t = cause;
        }
        return -1;
    }

    /**
     * <p>And none are being built, so further connect retries cannot succeed.
     *
     * @return true if the client outbound tunnel pool provably has no tunnels
     * @since 0.9.71+
     */
    protected boolean poolIsDefinitivelyDown() {
        return poolState() <= -1;
    }

    /**
     * <p>Router-context only, best-effort check of the client outbound tunnel pool.
     * Uses reflection so i2ptunnel compiles against core alone.
     * The router creates a per-client pool keyed by session hash;
     * getValidTunnelCount() counts non-failed, non-expired tunnels,
     * getInProgressCount() counts builds in progress.
     *
     * @return 1 if the pool has valid tunnels, 0 if it exists but is still
     *         building, -1 if it exists but is dead (no valid, none building),
     *         -2 if unknown (standalone client, no router pool)
     * @since 0.9.71+
     */
    protected int poolState() {
        I2PAppContext ctx = getTunnel().getContext();
        if (ctx == null || !ctx.isRouterContext()) {return -2;}
        try {
            Object tm = ctx.getClass().getMethod("tunnelManager").invoke(ctx);
            if (tm == null) {return -2;}
            I2PSession session = sockMgr.getSession();
            if (session == null || session.getMyDestination() == null) {return -2;}
            Hash client = session.getMyDestination().calculateHash();
            Object pool = tm.getClass().getMethod("getOutboundPool", Hash.class).invoke(tm, client);
            if (pool == null) {return -2;}
            int valid = ((Number) pool.getClass().getMethod("getValidTunnelCount").invoke(pool)).intValue();
            int inProgress = ((Number) pool.getClass().getMethod("getInProgressCount").invoke(pool)).intValue();
            if (valid > 0) {return 1;}
            return inProgress > 0 ? 0 : -1;
        } catch (Exception e) {
            return -2;
        }
    }

    /**
     * <p>How many of this destination's inbound tunnels this router holds, when the
     * destination is one it hosts itself.
     * <p>A self-connect crosses four of our own tunnel sets - the client's outbound
     * leg, the hosted destination's inbound leg, its outbound leg for the reply and
     * the client's inbound leg - and the hosted destination's inbound leg is the one
     * no amount of client-side failover can replace: a message to a destination we
     * host is delivered by that destination's inbound tunnels or not at all. On a
     * live router on 2026-12-23, 122 of 230 "SYN not acknowledged" rows were against
     * destinations this router hosts, and the walk row could not say whether the
     * destination had any inbound tunnel to answer on.
     * <p>Router-context only, best-effort, like {@link #poolState()}: reflection keeps
     * i2ptunnel compiling against core alone, and anything unexpected is reported as
     * unknown rather than as zero, so a standalone client is never read as a dead pool.
     *
     * @param dest the destination the walk is connecting to, may be null
     * @return two counts, usable tunnels then tunnels being built; null when the
     *         destination is null, is not hosted by this router, or cannot be told
     * @since 0.9.72+
     */
    protected int[] hostedInboundCounts(Destination dest) {
        I2PAppContext ctx = getTunnel() != null ? getTunnel().getContext() : null;
        if (ctx == null || !ctx.isRouterContext() || dest == null) {return null;}
        Hash destHash;
        try {
            destHash = dest.getHash();
        } catch (IllegalStateException ise) {
            // Keys and cert not initialized: there is no hash to look the pool up by.
            return null;
        }
        try {
            Object tm = ctx.getClass().getMethod("tunnelManager").invoke(ctx);
            if (tm == null) {return null;}
            Object pool = tm.getClass().getMethod("getInboundPool", Hash.class).invoke(tm, destHash);
            if (pool == null) {
                // No inbound client pool for that hash: this router does not host the
                // destination, so the walk is an ordinary outbound connect.
                return null;
            }
            int valid = ((Number) pool.getClass().getMethod("getValidTunnelCount").invoke(pool)).intValue();
            int building = ((Number) pool.getClass().getMethod("getInProgressCount").invoke(pool)).intValue();
            return new int[] {Math.max(0, valid), Math.max(0, building)};
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Whether a hosted destination's inbound side can carry this message at all.
     * <p>Pure decision - no context access, safe for unit tests.
     *
     * @param counts the counts from {@link #hostedInboundCounts(Destination)}, may be
     *               null when the destination is not ours or cannot be told
     * @return true only when the destination is hosted here and has neither a usable
     *         inbound tunnel nor one being built; null counts are not dead, they are
     *         unknown
     * @since 0.9.72+
     */
    static boolean hostedInboundIsDead(int[] counts) {
        return counts != null && counts[0] <= 0 && counts[1] <= 0;
    }

    /**
     * <p>How the walk row reports a hosted destination's inbound side.
     * <p>Pure formatting - no context access, safe for unit tests.
     *
     * @param counts the counts from {@link #hostedInboundCounts(Destination)}, may be
     *               null
     * @return the segment to print, or null to leave it off the row entirely for a
     *         destination we do not host
     * @since 0.9.72+
     */
    static String hostedInboundSegment(int[] counts) {
        if (counts == null) {return null;}
        if (counts[0] > 0) {
            return "Our inbound tunnels: " + counts[0];
        }
        if (counts[1] > 0) {
            // Being rebuilt is a different finding from being gone: the next leg may
            // well land on the new tunnel, so the walk is right to keep going.
            return "Our inbound tunnels: 0, " + counts[1] + " building";
        }
        return "Our inbound tunnels: 0";
    }

    /**
     * <p>How many of a hosted destination's advertised leases this router could deliver
     * to, when the destination is one it hosts itself.
     * <p>The inbound pool being healthy is not enough. A self-connect is delivered
     * through the leases the hosted destination publishes, and a lease names a gateway
     * this router may hold no transport session to, or a tunnel the pool replaced after
     * the publish. Either way the SYN leaves over a healthy outbound leg and never
     * arrives: measured on a live router on 2026-12-23, 31 of 33 connects to one hosted
     * destination gave up with an unanswered SYN, 22 of them after walking all eight
     * configured legs, while that destination's pool held seven GOOD inbound tunnels and
     * its published leases named gateways this router held no session to.
     * <p>Router-context only, best-effort, like {@link #hostedInboundCounts(Destination)}
     * - reflection keeps i2ptunnel compiling against core alone, and anything unexpected
     * is reported as unknown rather than as zero.
     *
     * @param dest the destination the walk is connecting to, may be null
     * @return two counts, live leases then carrying leases; null when the destination is
     *         null, is not hosted by this router, or cannot be told
     * @since 0.9.72+
     */
    protected int[] hostedLeaseCarryCounts(Destination dest) {
        I2PAppContext ctx = getTunnel() != null ? getTunnel().getContext() : null;
        if (ctx == null || !ctx.isRouterContext() || dest == null) {return null;}
        Hash destHash;
        try {
            destHash = dest.getHash();
        } catch (IllegalStateException ise) {
            // Keys and cert not initialized: there is no hash to look the leases up by.
            return null;
        }
        try {
            Object tm = ctx.getClass().getMethod("tunnelManager").invoke(ctx);
            if (tm == null) {return null;}
            Object rv = tm.getClass().getMethod("hostedLeaseCarryCounts", Hash.class).invoke(tm,
                                                                                            destHash);
            return rv instanceof int[] ? (int[]) rv : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Whether a hosted destination publishes leases this router cannot use at all.
     * <p>Pure decision - no context access, safe for unit tests. The distinction from a
     * destination that has published nothing is deliberate: with no live leases the pool
     * is still rebuilding and a later leg may land, so the walk keeps going. With live
     * leases that none of them can carry, the failure is this router's own sessions to
     * its advertised gateways, and no further leg of a client-side walk changes that.
     *
     * @param counts the counts from {@link #hostedLeaseCarryCounts(Destination)}, may be
     *               null when the destination is not ours or cannot be told
     * @return true only when the destination is hosted here, has live leases, and none of
     *         them can carry the message; null counts are not dead, they are unknown
     * @since 0.9.72+
     */
    static boolean hostedLeasesUnreachable(int[] counts) {
        return counts != null && counts[0] > 0 && counts[1] <= 0;
    }

    /**
     * <p>How the walk row reports a hosted destination's advertised leases.
     * <p>Pure formatting - no context access, safe for unit tests.
     *
     * @param counts the counts from {@link #hostedLeaseCarryCounts(Destination)}, may be
     *               null
     * @return the segment to print, or null to leave it off the row entirely for a
     *         destination we do not host
     * @since 0.9.72+
     */
    static String hostedLeaseSegment(int[] counts) {
        if (counts == null) {return null;}
        if (counts[0] <= 0) {
            return "Our advertised leases: 0";
        }
        if (counts[1] <= 0) {
            return "Our advertised leases: " + counts[0] + ", none reachable";
        }
        return "Our advertised leases: " + counts[0] + ", " + counts[1] + " reachable";
    }

    /**
     * <p>Counts one finished walk against the hosted-destination stats.
     * <p>The pair separates the two answers the census could not reach before: how
     * many failed connects are self-connects at all, and how many of those failed
     * while the destination we host had no inbound tunnel to answer on.
     *
     * @param counts the counts from {@link #hostedInboundCounts(Destination)}, may be
     *               null, in which case nothing is counted
     * @since 0.9.72+
     */
    private void recordHostedWalk(int[] counts) {
        if (counts == null || _context == null) {return;}
        _context.statManager().addRateData(STAT_WALK_HOSTED, 1);
        if (hostedInboundIsDead(counts)) {
            _context.statManager().addRateData(STAT_WALK_HOSTED_INBOUND_DEAD, 1);
        }
    }

    /**
     * <p>Non-final since 0.9.11.
     * open will be true before being called.
     * Any overrides must set listenerReady = true and then notifyAll() if setup is successful,
     * and must call close() and then notifyAll() on failure or termination.
     */
    @Override
    public void run() {
        InetAddress addr = getListenHost(l);
        if (addr == null) {
            close(true);
            open = false;
            synchronized (this) {notifyAll();}
            return;
        }

        I2PTunnel t = getTunnel();
        if (t == null) {
            // should not happen, but be safe
            close(true);
            open = false;
            synchronized (this) {notifyAll();}
            return;
        }

        try {
            Properties opts = getTunnel().getClientOptions();
            ss = createServerSocket(opts, addr);

            // If a free port was requested, find out what we got
            if (localPort == 0) {localPort = ss.getLocalPort();}
            notifyEvent("clientLocalPort", Integer.valueOf(ss.getLocalPort()));
            // Notify constructor that port is ready
            synchronized (this) {
                listenerReady = true;
                notifyAll();
            }

            // Wait until we are authorized to process data
            waitForStartRunning();

            initializeExecutor();
            while (open) {
                Socket s = ss.accept();
                manageConnection(s);
            }
        } catch (IOException ex) {
            synchronized (sockLock) {mySockets.clear();}
            if (open) {
                String address = addr.getHostAddress();
                // messageOf, not getMessage(): a bind failure on a closed or
                // already-detached socket carries no message, and the old line threw
                // NPE from inside its own catch, so an operator saw a stack trace
                // instead of the bind reason.
                String row = listenFailRow(address, localPort, DataHelper.messageOf(ex));
                _log.error(row);
                boolean wasStopped = close(true);
                if (wasStopped) {
                    try {Thread.sleep(500);}
                    catch (InterruptedException ie) {Thread.currentThread().interrupt(); /* ignored */ }
                    if (!open) {
                        if (_log.shouldInfo())
                            _log.info("Tunnel on " + address + ":" + localPort + " restarting");
                        notifyEvent("openBaseClientResult", "started");
                        return;
                    }
                }
                l.log("✖ " + row);
                notifyEvent("openBaseClientResult", "error");
            }
            synchronized (this) {notifyAll();}
        }
    }

    /**
     * <p>The row for a tunnel's local listening socket that could not be opened - the
     * reason the bind failed and the address and port it failed on.
     * <p>The old line put the socket in the sentence and the exception's own words after
     * the arrow, so a bind failure ran past the log page, and the one message it reworded
     * was {@code Address already used} - not a string any JDK emits, so the advice about a
     * second I2P instance never reached an operator. The bind conflict is matched on the
     * words the JDKs actually say now, and the socket is what is in use, not the address.
     * <p>A failure with no message names the exception class rather than logging nothing,
     * and the JDK's own trailing detail is dropped from a conflict row because the row has
     * already said what it means.
     *
     * @param address the local address the tunnel tried to listen on
     * @param port the local port the tunnel tried to listen on
     * @param words the bind failure's own words, from {@link DataHelper#messageOf}
     * @return the row, on one line for any address a JDK renders, never null
     * @since 0.9.72+
     */
    static String listenFailRow(String address, int port, String words) {
        String socket = address + ':' + port;
        if (words.startsWith("Address already in use")) {
            return Log.packRow("Error listening for connections -> " + socket + " is already in use",
                               "Advice: Ensure you only have one instance of I2P running");
        }
        String reason = words.replace("java.net.BindException: ", "");
        if (reason.length() > REASON_LIMIT) {
            reason = reason.substring(0, REASON_LIMIT - TRUNCATION.length()) + TRUNCATION;
        }
        return Log.packRow("Error listening for connections -> " + reason,
                           "Port: " + socket);
    }

    /**
     * <p>House maximum for one emitted log line, the width {@link Log#packRow} lays rows
     * to. Restated here because the packer's own constant is package-private to core.
     */
    private static final int LINE_LIMIT = 100;

    /**
     * <p>Characters the bind failure's own words may use in the listen-failure row.
     * <p>Computed, not guessed: the log page less the row's fixed words, so a JDK message
     * longer than this is cut rather than pushing the port off the finding's line. The
     * string below is that row with an empty reason in it.
     */
    static final int REASON_LIMIT = LINE_LIMIT - "Error listening for connections -> ".length();

    /** <p>Marks a failure message cut to {@link #REASON_LIMIT}, counted inside the budget. */
    private static final String TRUNCATION = "...";

    /**
     * <p>Create the local server socket, with SSL if enabled.
     *
     * @param opts the client options
     * @param addr the local bind address
     * @return the bound server socket
     * @throws IOException if the socket cannot be created
     */
    private ServerSocket createServerSocket(Properties opts, InetAddress addr) throws IOException {
        boolean useSSL = Boolean.parseBoolean(opts.getProperty(PROP_USE_SSL));
        if (!useSSL) {return new ServerSocket(localPort, 0, addr);}
        // Was already done in GeneralHelper.updateTunnelConfig() when saving the config.
        // We should never be generating the cert here.
        // Add the local interface and all targets to the cert.
        Set<String> altNames = new HashSet<>(4);
        String intfc = getTunnel().listenHost;
        if (intfc != null && !intfc.equals("0.0.0.0") && !intfc.equals("::") &&
            !intfc.equals("0:0:0:0:0:0:0:0")) {altNames.add(intfc);}

        // We can't easily get to the targetDestination property,
        // or the _addrs List in I2PTunnelClient, or the target argument in I2PTunnel from here,
        // but it shouldn't matter, we should never be generating the cert here.

        boolean wasCreated = SSLClientUtil.verifyKeyStore(opts, "", altNames);
        if (wasCreated) {
            // From here, we can't save the config.
            // We shouldn't get here, as SSL isn't the default, so it would be enabled via the GUI only.
            // If it was done manually, the keys will be regenerated at every startup, which is bad.
            _log.logAlways(Log.WARN, "Created new I2PTunnel SSL keys but can't save the config -> Disable and enable via I2PTunnel GUI");
        }
        SSLServerSocketFactory fact = SSLClientUtil.initializeFactory(opts);
        ServerSocket rv = fact.createServerSocket(localPort, 0, addr);
        I2PSSLSocketFactory.setProtocolsAndCiphers((SSLServerSocket) rv);
        return rv;
    }

    /**
     * <p>Wait until startRunning() authorizes connection processing.
     */
    private void waitForStartRunning() {
        synchronized (startLock) {
            while (!startRunning) {
                try {startLock.wait();}
                catch (InterruptedException ie) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Get this tunnel's private runner pool from the tunnel controller group
     * (or create one locally if the group was never started). The pool is a
     * share of the global clientRunnerMax budget so another dest's flood
     * cannot consume every runner thread.
     */
    private void initializeExecutor() {
        TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
        if (tcg != null) {
            // Customized tunnels pin their own ceiling; default tunnels pass 0 so
            // the pool tracks the live Tuner-managed default on every rebalance
            // instead of freezing the value captured at tunnel start.
            int ceiling = resolveRunnerCeiling(_maxConnectionsCustomized, getEffectiveMaxConnections());
            _executor = tcg.getClientRunnerExecutor(getTunnel(), ceiling);
        } else {
            /* Fallback in case TCG.getInstance() is null, never instantiated and we were not started by TCG.
             * Maybe a plugin loaded before TCG? Should be rare.
             * Locally owned, so we shut it down in close().
             */
            _executor = new TunnelControllerGroup.CustomThreadPoolExecutor();
            _ownExecutor = true;
        }
        // Create the shedding/failure observables once (idempotent). These count the
        // two ways a client connection ends with zero response bytes: exceed the
        // concurrent-connection gate (manageConnection) and an uncaught runner error
        // (BlockingRunner). Both surface to a proxy browser as an empty response, so
        // the Tuner's maxConnections param and post-mortems need them as rate stats.
        if (_context != null) {
            _context.statManager().createRequiredRateStat("i2ptunnel.clientConnectionShed",
                        "Client tunnel connections shed at cap", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            _context.statManager().createRequiredRateStat("i2ptunnel.clientConnectionFailed",
                        "Client tunnel connections lost to uncaught error", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            // A request that never reached a destination at all. The resolve failure
            // was only ever a warn row, rate-limited per destination, and a measured
            // router logged 16 of them in one ring window with nothing on /stats to
            // say whether a site was down or merely slow. Split by cause, because the
            // two are different faults: a base32 or blinded address means the network
            // has no LeaseSet for the destination, a nickname means the naming service
            // did not answer in time.
            _context.statManager().createRequiredRateStat("i2ptunnel.resolveFailedLeaseSet",
                        "Requests for a destination whose LeaseSet the network does not have (count)", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            _context.statManager().createRequiredRateStat("i2ptunnel.resolveFailedName",
                        "Requests for a destination name the naming service could not resolve (count)", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            // A self-connect to a destination this router hosts itself crosses four of
            // our own tunnel sets, and the walk row could not say which side failed: of
            // 230 "SYN not acknowledged" rows on a live router on 2026-12-23, 122 were
            // against destinations hosted here. Counting the walks apart, and the ones
            // whose hosted destination had no inbound tunnel apart from those, is what
            // turns "the site is slow" into a decision about which pool to fix.
            _context.statManager().createRequiredRateStat(STAT_WALK_HOSTED,
                        "Connect walks that failed to a destination this router hosts (count)", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            _context.statManager().createRequiredRateStat(STAT_WALK_HOSTED_INBOUND_DEAD,
                        "Of those, walks while the hosted destination had no inbound tunnel (count)", "I2PTunnel",
                        TunnelControllerGroup.RATES);
            // Tuner I2PTunnelClientRunnerMaxParam primary — ensure present even
            // if the group never registered per-pool stats (fallback executor).
            _context.statManager().createRequiredRateStat("i2ptunnel.clientRunner.activeThreads",
                        "Client runner active threads", "I2PTunnel",
                        TunnelControllerGroup.RATES);
        }
    }

    /**
     * <p>Resolve the max-concurrent-connections cap from the tunnel's configured value.
     * <p>
     * Pure decision - no context access, safe for unit tests. Returns the configured
     * value when it is a positive integer, otherwise the built-in default. A configured
     * value of 0 or negative is rejected so a typo cannot disable the flood-shedding cap.
     *
     * @param configured the raw integer string from {@link #PROP_MAX_CONNECTIONS}, may be null
     * @return the connection cap to use: the parsed value if positive, else {@link #DEFAULT_MAX_CONNECTIONS}
     * @since 0.9.71+
     */
    static int resolveMaxConnections(String configured) {
        if (configured == null) {return DEFAULT_MAX_CONNECTIONS;}
        try {
            int v = Integer.parseInt(configured.trim());
            if (v > 0) {return v;}
        } catch (NumberFormatException nfe) { /* fall through to default */ }
        return DEFAULT_MAX_CONNECTIONS;
    }

    /**
     * <p>The effective concurrent-connection cap for this tunnel at the moment the
     * accept loop admits a connection. Reads the Tuner-managed default dynamically
     * so the floor can move without a tunnel restart, unless this tunnel declared an
     * explicit {@value #PROP_MAX_CONNECTIONS} override (which always wins).
     * <p>The Tuner raises this gate under sustained load so excess inbound
     * connections are handed to executor threads instead of being shed (a shed close
     * with zero bytes is what an HTTP proxy browser reports as an empty response),
     * and lowers it back toward the floor when idle to bound memory/FD usage.
     *
     * @return the effective cap: &gt;= 1 when gated, 0 meaning unlimited
     * @since 0.9.71+
     */
    int getEffectiveMaxConnections() {
        return resolveEffectiveMaxConnections(_maxConnectionsCustomized, _maxConnections,
                                              TunnelControllerGroup.getClientDefaultMaxConnections());
    }

    /**
     * <p>Pure decision helper for {@link #getEffectiveMaxConnections}: pick the
     * per-tunnel override when one was explicitly configured, otherwise the
     * Tuner-managed default cap. Package-visible and context-free so unit tests
     * can exercise it without a live tunnel.
     *
     * @param customized whether this tunnel declared an explicit
     * {@value #PROP_MAX_CONNECTIONS} override
     * @param ownCap      the tunnel's resolved cap ({@link #resolveMaxConnections} result)
     * @param globalDefault the Tuner-managed default cap
     * @return the effective cap: &gt;= 1 when gated, 0 meaning unlimited
     * @since 0.9.71+
     */
    static int resolveEffectiveMaxConnections(boolean customized, int ownCap, int globalDefault) {
        if (customized) {return ownCap;}
        // No explicit override: fall through to the Tuner-managed default, but never
        // regress to an uninitialized (<= 0) shared value — keep the resolved ownCap.
        if (globalDefault <= 0) {return ownCap;}
        return globalDefault;
    }

    /**
     * <p>Ceiling to pin on this tunnel's runner pool at creation time.
     * <p>
     * Customized tunnels keep their explicit cap; un-customized tunnels pass 0
     * so {@link TunnelControllerGroup} resolves the live Tuner default on each
     * rebalance rather than freezing the start-time value (ceiling staleness).
     *
     * @param customized true when the tunnel set its own maxConnections
     * @param effectiveMax the tunnel's resolved effective maxConnections
     * @return the explicit ceiling, or 0 to track the live default
     * @since 0.9.71+
     */
    static int resolveRunnerCeiling(boolean customized, int effectiveMax) {
        return customized ? effectiveMax : 0;
    }

    /**
     * <p>Manage the connection just opened on the specified socket.
     *
     * @param s Socket to take care of
     */
    protected void manageConnection(Socket s) {
        if (s == null) return;
        ThreadPoolExecutor tpe = _executor;
        if (tpe == null) {
            _log.error("No executor for socket!");
            writeShedResponse(s);
            return;
        }
        // Hard cap on concurrently handled connections. During an inbound flood (e.g.
        // tracker announces/scrapes) every accepted socket would otherwise spawn
        // unbounded parallel connect+retry work, starving legitimate streams. When the
        // cap is reached we shed the excess connection immediately instead of amplifying.
        int effectiveMax = getEffectiveMaxConnections();
        if (!I2PTunnelServer.acquireConnectionSlot(effectiveMax, _activeConnections)) {
            if (_log.shouldWarn()) {
                _log.warn("Connection limit reached -> Shedding the new inbound connection"
                          + " (Cap: " + effectiveMax + " * Active: " + _activeConnections.get() + ")");
            }
            // Rate-stat for Tuner feedback and post-mortem: events/min of shedding.
            // This is the observable the Tuner uses to raise the default cap before
            // connections are dropped (P3 instrumentation).
            if (_context != null) {_context.statManager().addRateData("i2ptunnel.clientConnectionShed", 1L);}
            writeShedResponse(s);
            return;
        }
        // Tuner feedback on the live per-tunnel pool (not the shared fallback).
        // Sampled under load on every admit so clientRunner.max can grow from
        // observed active threads, not only after a shed.
        TunnelControllerGroup.sampleRunnerActiveThreads(tpe);
        try {tpe.execute(new BlockingRunner(s));}
        catch (RejectedExecutionException ree) {
            // One load-aware rebalance + retry before shedding: an idle
            // sibling may shrink its claim and free budget for this pool.
            TunnelControllerGroup.rebalanceRunnerPoolsNow();
            try {
                tpe.execute(new BlockingRunner(s));
                TunnelControllerGroup.sampleRunnerActiveThreads(tpe);
                return;
            } catch (RejectedExecutionException ree2) {
                // Still full after rebalance. Return the slot and shed rather
                // than leaking the reservation.
                I2PTunnelServer.releaseConnectionSlot(_activeConnections);
                if (_log.shouldWarn()) {
                    _log.warn("Client pool saturated after rebalance -> Shedding the connection"
                              + "\n* Threads: " + tpe.getActiveCount() + " of " + tpe.getMaximumPoolSize()
                              + " * Queued jobs: " + tpe.getQueue().size()
                              + " * Open: " + _activeConnections.get());
                }
                // Mirrors the cap-path shed stat: a rejection here would otherwise close
                // the socket with zero bytes (empty proxy response). Count it so the
                // Tuner grows the worker pool instead of holding back.
                if (_context != null) {_context.statManager().addRateData("i2ptunnel.clientConnectionShed", 1L);}
                writeShedResponse(s);
            }
        }
    }

    /**
     * <p>Best-effort shed response on the browser-facing socket, then close it.
     * <p>
     * The default is a silent close (non-HTTP tunnels). HTTP subclasses override
     * this to emit a real status line. A cookie-capped meta-refresh page or a
     * 503 — so browsers never see an empty response for a shed connection.
     *
     * @param s the accepted socket being shed; never null
     * @since 0.9.71+
     */
    protected void writeShedResponse(Socket s) {
        try {s.close();}
        catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Blocking runner, used during the connection establishment.
     */
    private class BlockingRunner implements Runnable {
        /** <p>The client socket being served. */
        private final Socket _s;
        /**
         * <p>Copies bytes between one client socket and the tunnel.
         *
         * @param s the client socket to serve
         */
        public BlockingRunner(Socket s) { _s = s; }
        @Override
        public void run() {
            try {clientConnectionRun(_s);}
            catch (Throwable t) {
                /*
                 * Probably an IllegalArgumentException from connecting to the router
                 * in a delay-open or close-on-idle tunnel (in connectManager() above),
                 * or an uncaught streaming failure. Either ends by closing the browser
                 * socket with no response bytes, which a proxy reports as an empty
                 * response. Count it as a first-class observable (P3): if these are
                 * happening, this counter climbs even though the router logs are quiet.
                 */
                _log.error("Uncaught error in I2PTunnel client", t);
                if (_context != null) {_context.statManager().addRateData("i2ptunnel.clientConnectionFailed", 1L);}
                try {_s.close();}
                catch (IOException ioe) { /* ignored */ }
            } finally {
                // Return the concurrency slot so the next queued inbound connection can proceed.
                I2PTunnelServer.releaseConnectionSlot(_activeConnections);
            }
        }
    }

    /**
     * <p>Note that the tunnel can be reopened after this by calling startRunning().
     * This may not release all resources. In particular, the I2PSocketManager remains
     * and it may have timer threads that continue running.
     * <p>
     * To release all resources permanently, call {@link #destroy()}.
     * <p>
     * Does nothing if open is already false.
     * Sets open = false but does not notifyAll().
     *
     * @return true if the tunnel is closed, or false if connections were still
     *         active and the close was refused
     */
    public boolean close(boolean forced) {
        I2PTunnel t = getTunnel();
        String nickname = "unknown";
        if (t != null) {
            String tmp = t.getClientOptions().getProperty("inbound.nickname");
            if (tmp != null) nickname = tmp;
        }

        if (_log.shouldDebug()) {
            _log.debug("Closing -> " + (forced ? "Forced" : "Not forced") + " * " + (open ? "Open" : "Closed") +
                       " * Socket manager: " + sockMgr);
        }
        if (forced) {
            Thread tb = _tunnelBuilder;
            if (tb != null) {
                _buildingTunnels = false;
                tb.interrupt();
            }
        }
        if (!open) return true;
        synchronized (sockLock) {
            if (sockMgr != null) {
                mySockets.retainAll(sockMgr.listSockets());
                if ((!forced) && (!mySockets.isEmpty())) {
                    if (_openStarted > 0 && (System.currentTimeMillis() - _openStarted) > _socketOpenTimeout) {
                        String timeoutMsg = "Timed out waiting for active connections to close in " + nickname + " tunnel, proceeding with close";
                        if (_log.shouldWarn())
                            _log.warn(timeoutMsg);
                        l.log(timeoutMsg);
                    } else {
                        String noCloseMsg = "Not closing " + nickname + " tunnel -> Active connections remain...";
                        l.log(noCloseMsg);
                        if (_log.shouldDebug())
                            _log.debug(noCloseMsg);
                        for (I2PSocket s : mySockets) {l.log(" -> " + s.toString());}
                        return false;
                    }
                }
                if (!chained) {
                    I2PSession session = sockMgr.getSession();
                    getTunnel().removeSession(session);
                    if (_ownDest) {
                        try {session.destroySession();}
                        catch (I2PException ex) { /* ignored */ }
                    }
                    // TCG will try to destroy it too
                } // else the app chaining to this one closes it!
            }
            if (!toString().contains("-1")) {l.log("‣ Stopping client tunnel: " + nickname + "…");} // hide from i2ping
            open = false;
            try {if (ss != null) ss.close();}
            catch (IOException ex) {
                if (_log.shouldDebug()) {_log.debug("Error closing tunnel " + nickname + " -> " + DataHelper.messageOf(ex));}
                return false;
            }
        }
        // shut down the executor only if we own it; TCG-owned per-tunnel pools
        // are shut down and deregistered so their budget share is freed.
        if (_ownExecutor) {
            ThreadPoolExecutor tpe = _executor;
            if (tpe != null) {tpe.shutdownNow();}
        } else {
            TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
            if (tcg != null && t != null) {tcg.runnerStopped(t);}
        }
        return true;
    }

    /**
     * <p>Returns the socket open timeout in ms; close() will proceed after this
     * even with active sockets.
     *
     * @return the socket open timeout in milliseconds
     * @since 0.9.71+
     */
    public long getSocketOpenTimeout() { return _socketOpenTimeout; }

    /**
     * <p>Note that the tunnel cannot be reopened after this by calling startRunning(),
     * as it will destroy the underlying socket manager.
     * This releases all resources if not a shared client.
     * For shared client, the router will kill all the remaining streaming timers at shutdown.
     *
     * @since 0.9.17
     */
    @Override
    public synchronized boolean destroy() {
        close(true);
        if (_ownDest) {
            I2PSocketManager sm = sockMgr;
            if (sm != null) {sm.destroySocketManager();}
        }
        return true;
    }

    /**
     * <p>Close a socket silently.
     * @param s the socket to close
     */
    public static void closeSocket(Socket s) {
        try {s.close();}
        catch (IOException ex) { /* ignored */ }
    }

    /**
     * <p>Manage a connection in a separate thread. This only works if
     * you do not override {@link #manageConnection}.
     * <p>
     * This is run in a thread from an unlimited-size thread pool,
     * so it may block or run indefinitely.
     *
     * @param s the socket to manage
     */
    protected abstract void clientConnectionRun(Socket s);

}
