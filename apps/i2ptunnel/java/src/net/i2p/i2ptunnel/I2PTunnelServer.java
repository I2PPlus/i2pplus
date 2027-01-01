/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
import net.i2p.client.streaming.IncomingConnectionFilter;
import net.i2p.client.streaming.RouterRestartException;
import net.i2p.client.streaming.StatefulConnectionFilter;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.i2ptunnel.access.FilterFactory;
import net.i2p.i2ptunnel.access.InvalidDefinitionException;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;

/**
 * <p>Base I2P tunnel server for handling incoming connections.
 * <p>
 * I2PTunnelServer is the foundation for all I2P server tunnels that accept
 * incoming I2P connections and forward them to local TCP services. It manages
 * the lifecycle of I2PSocketManager, handles connection acceptance, and
 * provides connection forwarding to configured local destinations.
 * </p>
 * <p>
 * <b>Key Features:</b>
 * <ul>
 * <li>Accepts incoming I2P connections via {@link I2PServerSocket}</li>
 * <li>Forwards connections to configurable local TCP destinations</li>
 * <li>Supports SSL/TLS connections via {@link I2PSSLSocketFactory}</li>
 * <li>Provides port-based destination mapping (targetForPort.xx)</li>
 * <li>Implements connection filtering via {@link StatefulConnectionFilter}</li>
 * <li>Uses thread pool for concurrent connection handling</li>
 * </ul>
 * <p>
 * <b>Connection Flow:</b>
 * <ol>
 * <li>Client connects to I2P destination via I2PServerSocket</li>
 * <li>{@link #blockingHandle} is called with the I2PSocket</li>
 * <li>Local TCP socket is created via {@link #getSocket}</li>
 * <li>I2PTunnelRunner handles bidirectional data streaming</li>
 * </ol>
 * <p>
 * <b>Subclasses:</b> I2PTunnelHTTPServer, I2PTunnelIRCServer, and others
 * extend this class to provide protocol-specific handling while reusing
 * the core connection management infrastructure.
 * </p>
 *
 * @see I2PTunnelHTTPServer
 * @see I2PTunnelIRCServer
 * @see I2PSocketManager
 */
public class I2PTunnelServer extends I2PTunnelTask implements Runnable {

    /** <p>Logger for this tunnel server. */
    protected final Log _log;
    /** <p>Builds the outbound sockets used to reach each configured destination. */
    protected final I2PSocketManager sockMgr;
    /** <p>The listening server socket, null until the tunnel is started. */
    protected volatile I2PServerSocket i2pss;

    /** <p>Guards the server socket and the running flag across shutdown. */
    private final Object lock = new Object();
    /** <p>Passed to each I2PTunnelRunner so connection teardown serializes on it. */
    protected final Object slock = new Object();
    /** <p>Guards lazy creation of _sslFactory. */
    protected final Object sslLock = new Object();

    /** <p>Remote endpoint of the current connection, null for the listening server. */
    protected volatile InetAddress remoteHost;
    /** <p>Remote port of the current connection, 0 for the listening server. */
    protected volatile int remotePort;
    /**
     * <p>Client-visible log channel: every lifecycle notice and warning reported to the
     * I2P client (bad option values, unresolvable hosts, lingering connections).
     */
    protected final Logging l;
    /** <p>SSL factory for the client connections. */
    private I2PSSLSocketFactory _sslFactory;
    /** <p>Default read timeout, negative for no timeout. */
    private static final long DEFAULT_READ_TIMEOUT = -1;
    /** <p>Default timeout - override if desired. */
    protected volatile long readTimeout = DEFAULT_READ_TIMEOUT;
    /** <p>Config key to enable SSL. */
    public static final String PROP_USE_SSL = "useSSL";
    /** <p>Config key to enable unique local address. */
    public static final String PROP_UNIQUE_LOCAL = "enableUniqueLocal";
    /**
     * <p>Config key naming an alternate private key file. When set and readable, an
     * EdDSA_SHA512_Ed25519 subsession is added alongside a DSA_SHA1 primary
     * session; the primary is left alone if it is already not DSA_SHA1.
     *
     * @since 0.9.30
     */
    public static final String PROP_ALT_PKF = "altPrivKeyFile";

    /**
     * <p>Router context property to start a server tunnel with no filtering when the
     * access-filter file it was configured with cannot be read. Default false, so
     * a bad definition file does not quietly open a tunnel the operator meant to
     * restrict.
     *
     * @since 0.9.72+
     */
    static final String PROP_FILTER_ALLOW_ON_ERROR = "i2ptunnel.filter.allowOnError";

    /**
     * <p>Config key to cap concurrent inbound connections; 0 (default) = unlimited.
     * When the cap is reached, new connections are rejected promptly (HTTP: 503) instead of
     * being queued behind a saturated pool. This is the last-resort governor under duress;
     * normal operation should not reach it. Key: {@code tunnel.N.option.i2ptunnel.server.maxConnections}.
     * @since 0.9.71+
     */
    public static final String PROP_MAX_CONNECTIONS = "i2ptunnel.server.maxConnections";

    /**
     * <p>Config key to override the socket read timeout in ms; 0 (default) = shut down silent
     * connections promptly (HTTP server falls back to SERVER_READ_TIMEOUT_GET).
     * Key: {@code tunnel.N.option.i2ptunnel.server.readTimeout}.
     * @since 0.9.71+
     */
    public static final String PROP_READ_TIMEOUT = "i2ptunnel.server.readTimeout";

    /**
     * <p>Default write timeout for the outbound I2P stream (ms). Without a bounded value,
     * a stalled peer (send window not advancing, e.g. under a SYN flood) holds a server
     * handler thread for the full streaming disconnect timeout (default 120s) inside
     * {@code MessageOutputStream#flush} or {@code close()}. A bounded write timeout
     * fails when there is no ACK progress instead of blocking the handler. It does not
     * cap throughput for a peer that is progressing, so it is safe for legitimate slow
     * transfers.
     * 60s is long enough that a normal I2P RTO blip (~30s avgRTO) with no other
     * forward-ACK progress does not fail the write, while still bounding a dead peer
     * well under the 120s disconnect timeout. A tighter default (15s) was tried and
     * false-failed mid-body downloads whenever a single lost ACK spanned the window.
     */
    private static final long DEFAULT_WRITE_TIMEOUT = 60 * 1000L;

    /**
     * <p>Config key to override the outbound write timeout in ms (0 = use the streaming
     * default, which can be the full 120s disconnect timeout with no ACK progress).
     * Key: {@code tunnel.N.option.i2ptunnel.server.writeTimeout}.
     * @since 0.9.71+
     */
    public static final String PROP_WRITE_TIMEOUT = "i2ptunnel.server.writeTimeout";

    /**
     * <p>Config key to cap this tunnel's private server handler pool in threads.
     * Each server tunnel owns a per-port pool summed under the global
     * {@code i2ptunnel.serverHandler.threads} budget; unset or &lt; 2 follows the
     * Tuner-managed default ({@code i2ptunnel.server.threads}).
     * Key: {@code tunnel.N.option.i2ptunnel.server.threads}.
     * @since 0.9.71+
     */
    public static final String PROP_SERVER_THREADS = "i2ptunnel.server.threads";
    /** <p>Delay before recreating the server socket. */
    private static final long RECONNECT_DELAY_2MIN = 120 * 1000L;
    /** <p>Delay before the short recovery attempt. */
    private static final long RECONNECT_DELAY_10S = 10 * 1000L;
    /**
     * <p>Pool running the per-connection client handlers, taken from the
     * TunnelControllerGroup so server load stays inside its own thread budget.
     * Created in run(); null until then.
     */
    protected volatile ThreadPoolExecutor _clientExecutor;
    /**
     * <p>The controller group that owns this tunnel's runner pool, cached from
     * {@link TunnelControllerGroup#getInstance} once in {@link #run}. Cached
     * because the singleton accessor synchronizes on the class object, which a
     * per-request call would turn into contention across every tunnel thread.
     * @since 0.9.71+
     */
    protected volatile TunnelControllerGroup _tcg;
    /** <p>The open client connections, by hash. */
    private final Map<Integer, InetSocketAddress> _socketMap = new ConcurrentHashMap<>(4);
    /** <p>Filter deciding which connections to accept. */
    private volatile StatefulConnectionFilter _filter;

    /**
     * <p>Concurrent inbound connection cap, 0 = unlimited. Read from PROP_MAX_CONNECTIONS.
     * @since 0.9.71+
     */
    private volatile int _maxConnections;

    /**
     * <p>Active connection count used by the gate above.
     * @since 0.9.71+
     */
    private final AtomicInteger _activeConnections = new AtomicInteger();

    /**
     * <p>Per-tunnel server handler pool cap, -1 = Tuner-managed default.
     * Read from PROP_SERVER_THREADS; re-applied live in {@link #optionsUpdated(I2PTunnel)}.
     * @since 0.9.71+
     */
    private volatile int _serverThreadOverride = -1;

    /**
     * <p>HTTP bidirectional server task, null for standard tunnel server.
     */
    protected I2PTunnelTask task;
    /**
     * <p>True for HTTP bidirectional server mode.
     */
    protected boolean bidir;
    /**
     * <p>Server ID for HTTP bidirectional proxies; not incremented, always 0.
     */
    protected static volatile long serverId = 0;
    /** <p>Default port of the client socket. */
    private static final int DEFAULT_LOCAL_PORT = 4488;
    /**
     * <p>Local port a HTTP bidir subclass hands to its proxy, replacing the
     * {@link #DEFAULT_LOCAL_PORT} placeholder. Unused by a standard server.
     */
    protected int localPort = DEFAULT_LOCAL_PORT;

    /**
     * <p>Non-blocking: the key is decoded and a disconnected socket manager is built
     * here; the session is only connected, and the server socket only opened, by
     * {@link #startRunning()}.
     *
     * @param host server hostname, kept as the remote host and named in the display name
     * @param port server port, kept as the remote port and named in the display name
     * @param privData Base64-encoded private key data,
     *                 format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param l logger receiving the client-visible notices and warnings
     * @param notifyThis dispatcher notified of this server's events, e.g. openServerResult
     * @param tunnel owning tunnel, supplying the RouterContext, client options and host
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    public I2PTunnelServer(InetAddress host, int port, String privData, Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super("Server at " + host.toString().replace("/", "") + ':' + port, notifyThis, tunnel);
        _log = tunnel.getContext().logManager().getLog(getClass());
        this.l = l;
        init(host, port, tunnel);
        ByteArrayInputStream bais = new ByteArrayInputStream(Base64.decode(privData));
        sockMgr = createManager(bais, null);
    }

    /**
     * <p>Non-blocking: the key file is read and a disconnected socket manager built
     * here; the session is only connected, and the server socket only opened, by
     * startRunning(). An unreadable file posts openServerResult "error" and throws.
     *
     * @param host server hostname, kept as the remote host and named in the display name
     * @param port server port, kept as the remote port and named in the display name
     * @param privkey file containing the private key data,
     *                format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param privkeyname the name of the privKey file, just for logging
     * @param l logger receiving the client-visible notices and warnings
     * @param notifyThis dispatcher notified of this server's events, e.g. openServerResult
     * @param tunnel owning tunnel, supplying the RouterContext, client options and host
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    public I2PTunnelServer(InetAddress host, int port, File privkey, String privkeyname, Logging l,
                           EventDispatcher notifyThis, I2PTunnel tunnel) {
        super("Server at " + host.toString().replace("/", "") + ':' + port, notifyThis, tunnel);
        _log = tunnel.getContext().logManager().getLog(getClass());
        this.l = l;
        init(host, port, tunnel);
        try (InputStream fis = new BufferedInputStream(new FileInputStream(privkey))) {
            sockMgr = createManager(fis, privkeyname);
        } catch (IOException ioe) {
            _log.error("Cannot read private key data for " + privkeyname, ioe);
            notifyEvent("openServerResult", "error");
            throw new IllegalArgumentException("Error starting server", ioe);
        }
    }

    /**
     * <p>Non-blocking: a disconnected socket manager is built from the already-open
     * key stream here; the session is only connected, and the server socket only
     * opened, by startRunning(). The stream is not closed by this constructor.
     *
     * @param host server hostname, kept as the remote host and named in the display name
     * @param port server port, kept as the remote port and named in the display name
     * @param privData stream containing the private key data,
     *                 format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param privkeyname the name of the privKey file, just for logging
     * @param l logger receiving the client-visible notices and warnings
     * @param notifyThis dispatcher notified of this server's events, e.g. openServerResult
     * @param tunnel owning tunnel, supplying the RouterContext, client options and host
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    public I2PTunnelServer(InetAddress host, int port, InputStream privData, String privkeyname, Logging l,  EventDispatcher notifyThis, I2PTunnel tunnel) {
        super("Server at " + host.toString().replace("/", "") + ':' + port, notifyThis, tunnel);
        _log = tunnel.getContext().logManager().getLog(getClass());
        this.l = l;
        init(host, port, tunnel);
        sockMgr = createManager(privData, privkeyname);
    }

    /**
     * <p>Non-blocking: wraps a socket manager the caller has already built and
     * connected, and marks the server open, so the caller is responsible for
     * the session rather than this constructor.
     *
     * @param host server hostname, kept as the remote host and named in the display name
     * @param port server port, kept as the remote port and named in the display name
     * @param sktMgr the existing socket manager
     * @param l logger receiving the client-visible notices and warnings
     * @param notifyThis dispatcher notified of this server's events, e.g. openServerResult
     * @param tunnel owning tunnel, supplying the RouterContext, client options and host
     * @since 0.8.9
     */
    public I2PTunnelServer(InetAddress host, int port, I2PSocketManager sktMgr,
                           Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super("Server at " + host.toString().replace("/", "") + ':' + port, notifyThis, tunnel);
        _log = tunnel.getContext().logManager().getLog(getClass());
        this.l = l;
        init(host, port, tunnel);
        sockMgr = sktMgr;
        open = true;
    }

    /**
     * <p>Opens the client socket and starts serving.
     *
     * @param host the host to bind to
     * @param port the port to bind to
     * @param tunnel the tunnel to connect through
     */
    private void init(InetAddress host, int port, I2PTunnel tunnel) {
        this.remoteHost = host;
        this.remotePort = port;
        buildSocketMap(tunnel.getClientOptions());
    }

    /** <p>Delay between the connection retries. */
    private static final int RETRY_DELAY = 15*1000;
    /** <p>Connection attempts before giving up. */
    private static final int MAX_RETRIES = 20;

    /**
     * <p>Create the socket manager from the private key data.
     *
     * @param privData the stream to read the destination and private key from
     * @param keyName the key file as the tunnel config names it, or null if the
     *                key was supplied inline rather than as a file; used only to
     *                say which key failed when the data will not load
     * @return the new socket manager
     * @throws IllegalArgumentException if the key data will not load or the I2CP
     *                                  configuration is so bad that no socket
     *                                  manager can be built
     * @since 0.9.8
     */
    private I2PSocketManager createManager(InputStream privData, String keyName) {
        Properties props = new Properties();
        props.putAll(getTunnel().getClientOptions());
        int portNum = I2PClient.DEFAULT_LISTEN_PORT;
        if (getTunnel().port != null) {
            try {portNum = Integer.parseInt(getTunnel().port);}
            catch (NumberFormatException nfe) {
                _log.error("Invalid port specified -> Reverting to " + portNum +
                       " * Port: " + getTunnel().port);
            }
        }

        try {
            IncomingConnectionFilter filter = createAccessFilter(_log, getTunnel().getContext(),
                                                                 getTunnel().filterDefinition, l);
            if (filter instanceof StatefulConnectionFilter) {
                _filter = (StatefulConnectionFilter) filter;
            }

            I2PSocketManager rv = I2PSocketManagerFactory.createDisconnectedManager(privData, getTunnel().host,
                                                                                    portNum, props, filter);
            rv.setName("I2PTunSrv");
            getTunnel().addSession(rv.getSession());
            String alt = props.getProperty(PROP_ALT_PKF);
            if (alt != null) {addSubsession(rv, alt);}
            return rv;
        } catch (I2PSessionException ise) {
            // The key data itself would not load. Say which key and what about it,
            // or the operator is left with "Can't create socket manager" and no way
            // to tell a truncated key from an unsupported key type.
            String finding = keyName != null ? "Cannot read the private key file " + keyName
                                             : "Cannot read the private key supplied in the tunnel config";
            throw new IllegalArgumentException(I2PTunnel.keyFileFailure(finding, ise), ise);
        } catch (IllegalArgumentException bad) {
            // The access filter did not load, so the tunnel never opened - say so
            // on the tunnel page as well as in the log.
            notifyEvent("openServerResult", "error");
            throw bad;
        } finally {
            try {privData.close();}
            catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Build the access filter a server tunnel was configured with.
     * <p>
     * A filter the operator named but that cannot be read is a policy that failed
     * to load, not an absence of policy. Continuing with
     * {@link IncomingConnectionFilter#ALLOW} started a restricted tunnel wide open
     * on a typo in the definition file, so startup is aborted unless the
     * escape-hatch property {@value #PROP_FILTER_ALLOW_ON_ERROR} is set.
     *
     * @param log the router log for this server
     * @param context the router context, for the escape-hatch property and for
     *                resolving a definition named by bare file name
     * @param filterDefinition the configured definition file name, or null for no
     *                         filtering. A name with no path data in it is a file in
     *                         the filter directory under the log directory; a path is
     *                         used as given.
     * @param logging the tunnel's console log, or null when there is none
     * @return the filter to apply, {@link IncomingConnectionFilter#ALLOW} when no
     *         definition is configured or the failure is tolerated
     * @throws IllegalArgumentException if the configured definition cannot be read
     *                                  and the failure is not tolerated
     * @since 0.9.72+
     */
    static IncomingConnectionFilter createAccessFilter(Log log, I2PAppContext context,
                                                       String filterDefinition, Logging logging) {
        if (filterDefinition == null)
            return IncomingConnectionFilter.ALLOW;
        File file = context.filterFile(filterDefinition);
        if (file == null)
            return IncomingConnectionFilter.ALLOW;
        try {
            return FilterFactory.createFilter(context, file);
        } catch (IOException | InvalidDefinitionException bad) {
            String msg = "Cannot start server tunnel with access filter " + file + ": " + bad.getMessage();
            if (context.getProperty(PROP_FILTER_ALLOW_ON_ERROR, false)) {
                if (log.shouldWarn())
                    log.warn("Access filter could not be read -> Starting unfiltered (" +
                             PROP_FILTER_ALLOW_ON_ERROR + ": true) * File: " + file +
                             Log.errorWords(bad));
                if (logging != null) {logging.log("▲ WARNING: " + msg);}
                return IncomingConnectionFilter.ALLOW;
            }
            log.error("Access filter could not be read -> Refusing to start the server tunnel * File: " + file, bad);
            if (logging != null) {logging.log("▲ ERROR: " + msg);}
            throw new IllegalArgumentException(msg, bad);
        }
    }

    /**
     * <p>Add an alternate EdDSA_SHA512_Ed25519 subsession alongside a DSA_SHA1
     * primary session.
     * <p>
     * Runs only when {@link #PROP_ALT_PKF} names a resolvable key file and the
     * primary session's destination really is DSA_SHA1; a primary session of
     * any other signature type is left alone. Any failure to read the file or
     * add the subsession is logged and null is returned, leaving the primary
     * session and its tunnel running without the alternate destination. The
     * signature type is declared here rather than read back from the key file,
     * so the nickname labels below assume an EdDSA key file.
     *
     * @param sMgr the primary session's socket manager
     * @param alt value of {@link #PROP_ALT_PKF}, a key file path
     * @return the subsession, or null if none was added
     * @since 0.9.30
     */
    private I2PSession addSubsession(I2PSocketManager sMgr, String alt) {
        File altFile = TunnelController.filenameToFile(alt);
        if (altFile == null) {return null;}
        I2PSession sess = sMgr.getSession();
        if (sess.getMyDestination().getSigType() != SigType.DSA_SHA1) {return null;}
        Properties props = new Properties();
        props.putAll(getTunnel().getClientOptions());
        // Distinguish the alternate destination from the primary in logs and
        // the console.
        String name = props.getProperty("inbound.nickname");
        if (name != null) {props.setProperty("inbound.nickname", name + " (EdDSA)");}
        name = props.getProperty("outbound.nickname");
        if (name != null) {props.setProperty("outbound.nickname", name + " (EdDSA)");}
        props.setProperty(I2PClient.PROP_SIGTYPE, "EdDSA_SHA512_Ed25519");
        try (InputStream privData = new BufferedInputStream(new FileInputStream(altFile))) {
            I2PSession rv = sMgr.addSubsession(privData, props);
            checkOfflineExpiration(rv, name, " alternate destination");
            return rv;
        } catch (IOException ioe) {
            _log.error("Failed to add sub-session", ioe);
            return null;
        } catch (I2PSessionException ise) {
            _log.error("Failed to add sub-session", ise);
            return null;
        }
    }

    /**
     * <p>Connect the session and subsessions with retries.
     *
     * @throws IllegalArgumentException if max retries reached
     */
    private void connectSessionWithRetry() {
        int retries = 0;
        boolean warnedAboutConnection = false;
        boolean warnedAboutSubsession = false;
        I2PSession session = sockMgr.getSession();
        while (session.isClosed()) {
            try {
                session.connect();
                List<I2PSession> subs = sockMgr.getSubsessions();
                if (!subs.isEmpty()) {
                    for (I2PSession sub : subs) {
                        try {
                            sub.connect();
                            if (_log.shouldInfo()) {_log.info("Connected sub-session " + sub);}
                        } catch (I2PSessionException ise) {
                            if (!warnedAboutSubsession) {
                                String msg = "Unable to connect sub-session " + sub;
                                this.l.log("▲ WARNING: " + msg);
                                _log.error(msg, ise);
                                warnedAboutSubsession = true;
                            }
                        }
                    }
                }
            } catch (I2PSessionException ise) {
                if (!open) {
                    return;
                }
                if (!warnedAboutConnection) {
                    String portNum = getTunnel().port;
                    if (portNum == null) {portNum = Integer.toString(I2PClient.DEFAULT_LISTEN_PORT);}
                    String msg;
                    if (getTunnel().getContext().isRouterContext()) {
                        msg = "✖ Unable to build tunnels for server at " + remoteHost.getHostAddress() + ':' + remotePort;
                    } else {
                        msg = "✖ Unable to connect to the router at " + getTunnel().host + ':' + portNum +
                              " and build tunnels for server at " + remoteHost.getHostAddress() + ':' + remotePort;
                    }
                    String exmsg = ise.getMessage();
                    boolean fail = exmsg != null && exmsg.contains("session limit exceeded");
                    if (!fail && ++retries < MAX_RETRIES) {
                        msg = msg + " -> Retrying in " + DataHelper.formatDuration(RETRY_DELAY);
                        this.l.log(msg);
                        if (_log.shouldWarn())
                            _log.warn(msg);
                    } else {
                        msg = msg.concat(" -> Giving up (maximum retries exceeded)");
                        this.l.log(msg);
                        _log.log(Log.CRIT, msg, ise);
                        throw new IllegalArgumentException(msg, ise);
                    }
                    warnedAboutConnection = true;
                }
            }
        }
    }

    /**
     * <p>Warning, blocks while connecting to router and building tunnels;
     *
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we can't create a socketManager
     * @since 0.9.8
     */
    private void connectManager() {
        Properties props = getTunnel().getClientOptions();
        String name = props.getProperty("inbound.nickname");
        if (name == null) {
            name = props.getProperty("outbound.nickname");
            if (name == null) {name = "";}
        }
        checkOfflineExpiration(sockMgr.getSession(), name, "");
        connectSessionWithRetry();
        String nickname = tunnel.getClientOptions().getProperty("inbound.nickname");
        String type = props.getProperty("type");
        String readyMsg = "✔ Tunnels ready for: " + nickname + " [" + (type != null ? type + " server" : "Server") +
                          " on " + remoteHost.getHostAddress() + ':' + remotePort + "]";
        l.log(readyMsg);
        notifyEvent("openServerResult", "ok");
        open = true;
    }

    /**
     * <p>Start running the I2PTunnelServer.
     * Warning, blocks while connecting to router and building tunnels;
     *
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    public synchronized void startRunning() {
        connectManager();
        StatefulConnectionFilter filter = _filter;
        if (filter != null) {filter.start();}
        boolean isDaemon = getTunnel().getContext().isRouterContext(); // prevent JVM exit when running outside the router
        Thread t = new I2PAppThread(this, "TunSv" + remotePort, isDaemon);
        t.start();
    }

    /**
     * <p>Check if the session's offline signature is about to expire.
     * Throws if expiration is imminent, logs a warning if soon.
     *
     * @param session the I2P session to check
     * @param name the tunnel name for log messages
     * @param detail extra text in log messages (e.g. " alternate destination")
     */
    private void checkOfflineExpiration(I2PSession session, String name, String detail) {
        if (!session.isOffline()) {return;}
        long exp = session.getOfflineExpiration();
        long remaining = exp - getTunnel().getContext().clock().now();
        if (remaining <= 10*60*1000) {
            String msg;
            if (remaining > 0) {
                msg = "Offline signature for tunnel " + name + detail + " expires in " + DataHelper.formatTime(exp);
            } else {
                msg = "Offline signature for tunnel " + name + detail + " expired " + DataHelper.formatTime(exp);
            }
            _log.log(Log.CRIT, msg);
            throw new IllegalArgumentException(msg);
        }
        if (remaining < 60*24*60*60*1000L) {
            String msg = "Offline signature for tunnel " + name + detail + " expires in " + DataHelper.formatDuration(remaining);
            if (_log.shouldWarn())
                _log.warn(msg);
            l.log("▲ WARNING: " + msg);
        }
    }

    /**
     * <p>Set the read idle timeout for newly-created connections (in milliseconds).
     * After this time expires without data being reached from the I2P network,
     * the connection itself will be closed.
     * <p>
     * Less than or equal to 0 means forever.
     * Default -1 (forever) as of 0.9.36 for standard tunnels, but extending classes may override.
     * Prior to that, default was 5 minutes, but did not work due to streaming bugs.
     * <p>
     * Applies only to future connections; calling this does not affect existing connections.
     *
     * @param ms socket read idle timeout in milliseconds; zero or less means no
     *           timeout, the -1 default
     */
    public void setReadTimeout(long ms) {readTimeout = ms;}

    /**
     * <p>Try to reserve a slot in the concurrent-connection gate.
     * Call right after accept(), before dispatching the handler. When this returns
     * false the connection must be rejected (rejectConnection) and never dispatched.
     * The reserved slot is released by {@link #releaseConnection()}, which runs in the handler's
     * finally block so it also fires on early returns and exceptions.
     *
     * @return true if under the cap (or unlimited), false if the cap is exceeded
     * @since 0.9.71+
     */
    protected boolean tryAcquireConnection() {
        return acquireConnectionSlot(_maxConnections, _activeConnections);
    }

    /**
     * <p>Release a reservation taken by {@link #tryAcquireConnection()}. Idempotent-safe only when
     * paired with the acquire; must run exactly once per accepted connection.
     * @since 0.9.71+
     */
    protected void releaseConnection() {
        releaseConnectionSlot(_activeConnections);
    }

    /**
     * <p>Decide whether a concurrent-connection slot is available and, if so, reserve it.
     * Pure decision, no router context: called by the accept loop right after accept(),
     * before a handler thread is consumed. Cap 0 = unlimited = always available and no
     * reservation is recorded. The caller MUST pair a successful reservation with
     * {@link #releaseConnectionSlot} (normally from the handler's finally block).
     *
     * @param maxConnections the configured cap; &lt;= 0 means unlimited
     * @param active the live reservation counter shared by all connections of the tunnel
     * @return true if a slot was reserved (or the cap is unlimited); false if over the cap
     * @since 0.9.71+
     */
    static boolean acquireConnectionSlot(int maxConnections, AtomicInteger active) {
        if (maxConnections <= 0) {return true;}
        if (active.incrementAndGet() > maxConnections) {
            active.decrementAndGet();
            return false;
        }
        return true;
    }

    /**
     * <p>Release a slot reserved by {@link #acquireConnectionSlot}. Clamped at zero so a config
     * change mid-flight (cap turned on while unlimited connections are live) can never
     * push the counter negative and permanently disable the gate.
     *
     * @param active the reservation counter shared by all connections of the tunnel
     * @since 0.9.71+
     */
    static void releaseConnectionSlot(AtomicInteger active) {
        int prev;
        do {
            prev = active.get();
            if (prev == 0) {return;}
        } while (!active.compareAndSet(prev, prev - 1));
    }

    /**
     * <p>Parse the per-tunnel server handler pool override.
     * Pure decision: null or non-numeric values yield -1 (use the Tuner-managed
     * default); values below the floor (&lt; 2) are also treated as "no override"
     * to match {@link TunnelControllerGroup#normalizeThreadOverride(int)}.
     *
     * @param st the raw option value; may be null
     * @return the override thread count, or -1 for the default
     * @since 0.9.71+
     */
    static int parseServerThreadOverride(String st) {
        if (st == null) {return -1;}
        try {
            int override = Integer.parseInt(st.trim());
            return override >= 2 ? override : -1;
        } catch (NumberFormatException nfe) {
            return -1;
        }
    }

    /**
     * <p>Decide whether a connection should be rejected because the handler
     * queue is already drowning. Pure decision, no router context: called
     * from the accept loop after accept() and before a handler thread is
     * consumed.
     * <p>Admission policy (high throughput, minimal drops):
     * <ul>
     * <li>Hard stop near queue capacity (would hit AbortPolicy anyway).</li>
     * <li>If any handler thread is free, admit — the backlog drains as soon
     * as work is submitted; rejecting while capacity exists only creates
     * empty responses the browser reports as failures.</li>
     * <li>Only when the pool is fully busy is a drain-time estimate applied:
     * {@code queueDepth * avgHandleMs / threads}. Reject only when that
     * exceeds {@link #MAX_QUEUE_DRAIN_MS}, so short bursts queue and
     * drain instead of being dropped, while a hopeless backlog fails
     * fast rather than pinning sockets for minutes.</li>
     * </ul>
     *
     * @param queueDepth current queued task count
     * @param capacity total queue capacity; &lt;= 0 disables this gate
     * @param active currently busy handler threads
     * @param threads pool max threads; &lt;= 0 disables this gate
     * @param avgHandleMs average ms a handler thread serves one connection;
     *                    &lt;= 0 uses {@link #DEFAULT_HANDLE_MS}
     * @return true if the connection should be rejected with a 503
     * @since 0.9.71+
     */
    static boolean shouldRejectOnQueue(int queueDepth, int capacity, int active, int threads,
                                       long avgHandleMs) {
        return rejectReason(queueDepth, capacity, active, threads, avgHandleMs) != REJECT_NONE;
    }

    /** <p>The connection is admitted. @since 0.9.72+ */
    static final int REJECT_NONE = 0;

    /**
     * <p>Rejected because the backlog has reached nine tenths of the queue's
     * capacity - the pool would throw it off the queue anyway.
     * @since 0.9.72+
     */
    static final int REJECT_QUEUE_FULL = 1;

    /**
     * <p>Rejected because every handler thread is busy and the backlog would take
     * longer than {@link #MAX_QUEUE_DRAIN_MS} to work off.
     * @since 0.9.72+
     */
    static final int REJECT_QUEUE_DRAIN = 2;

    /**
     * <p>Rejected by the per-tunnel connection-slot cap rather than by the handler
     * queue - a different gate, on a different resource, counted separately so a
     * saturated queue is never read as a cap that needs raising.
     * @since 0.9.72+
     */
    static final int REJECT_CONNECTION_CAP = 3;

    /**
     * <p>Why the admission gate refused a connection, or {@link #REJECT_NONE} when it
     * admits it. The two refusals are different faults and the old boolean could not
     * tell them apart: a queue at capacity says the queue is too small or the pool
     * stopped growing, a drain estimate over the budget says the handlers themselves
     * are slow. Counting them together would let a round tune whichever threshold the
     * wrong number pointed at.
     *
     * @param queueDepth current queued task count
     * @param capacity total queue capacity; &lt;= 0 disables this gate
     * @param active currently busy handler threads
     * @param threads pool max threads; &lt;= 0 disables this gate
     * @param avgHandleMs average ms a handler thread serves one connection;
     *                    &lt;= 0 uses {@link #DEFAULT_HANDLE_MS}
     * @return {@link #REJECT_NONE}, {@link #REJECT_QUEUE_FULL} or {@link #REJECT_QUEUE_DRAIN}
     * @since 0.9.72+
     */
    static int rejectReason(int queueDepth, int capacity, int active, int threads, long avgHandleMs) {
        if (capacity <= 0 || threads <= 0) {return REJECT_NONE;}
        if (queueDepth >= capacity * 9 / 10) {return REJECT_QUEUE_FULL;}
        // Free handlers: admit so the pool absorbs the connection immediately.
        if (active < threads) {return REJECT_NONE;}
        // Fully busy pool: estimate time to drain the backlog across `threads` workers.
        return queueDrainMs(queueDepth, threads, avgHandleMs) > MAX_QUEUE_DRAIN_MS ?
               REJECT_QUEUE_DRAIN : REJECT_NONE;
    }

    /**
     * <p>Milliseconds a fully busy pool would need to work off its backlog, at
     * {@code queueDepth * avgHandleMs / threads}. Split out so the row that reports a
     * drain reject can print the estimate that caused it rather than only the depth.
     *
     * @param queueDepth current queued task count
     * @param threads pool max threads; &lt;= 0 reports 0
     * @param avgHandleMs average ms a handler thread serves one connection;
     *                    &lt;= 0 uses {@link #DEFAULT_HANDLE_MS}
     * @return the drain estimate in ms
     * @since 0.9.72+
     */
    static long queueDrainMs(int queueDepth, int threads, long avgHandleMs) {
        if (threads <= 0) {return 0;}
        long handle = avgHandleMs > 0 ? avgHandleMs : DEFAULT_HANDLE_MS;
        return (queueDepth * handle) / threads;
    }

    /**
     * <p>Back-compat overload when the caller has no handle-time sample yet.
     * Uses {@link #DEFAULT_HANDLE_MS} for the drain estimate.
     *
     * @param queueDepth current queued task count
     * @param capacity total queue capacity; &lt;= 0 disables this gate
     * @param active currently busy handler threads
     * @param threads pool max threads; &lt;= 0 disables this gate
     * @return true if the connection should be rejected
     * @since 0.9.71+
     */
    static boolean shouldRejectOnQueue(int queueDepth, int capacity, int active, int threads) {
        return shouldRejectOnQueue(queueDepth, capacity, active, threads, DEFAULT_HANDLE_MS);
    }

    /**
     * <p>Fallback average handler time (ms) when no recent blockingHandleTime
     * sample is available for the drain estimate.
     * @since 0.9.71+
     */
    static final long DEFAULT_HANDLE_MS = 2_000L;
    /**
     * <p>Reject only when a fully busy pool would need longer than this to drain
     * the queue. Generous enough that normal bursts queue and complete
     * (minimal drops) without pinning sockets indefinitely.
     * @since 0.9.71+
     */
    static final long MAX_QUEUE_DRAIN_MS = 30_000L;

    /**
     * <p>Refuse an inbound connection when the gate cap is exceeded. Base implementation
     * closes the socket; I2PTunnelHTTPServer overrides to send a 503 first. Warnings are
     * rate-limited so a flood of rejections cannot spam the log.
     *
     * @param socket the accepted but undelivered I2PSocket to reject
     * @since 0.9.71+
     */
    protected void rejectConnection(I2PSocket socket) {
        rejectConnection(socket, false);
    }

    /**
     * <p>Refuse an inbound connection with an accurate reason. Queue-depth
     * rejects are not connection-cap rejects. Conflating them made every
     * saturated-queue drop look like a maxConnections trip (and logged
     * maxConnections=0 when the cap was unlimited).
     * <p>The queue-full metrics line is emitted by {@link #warnQueueFull}
     * with real pool active/max/queue values; this method only rate-limits
     * and closes so a flood cannot spam the log.
     *
     * @param socket the accepted but undelivered I2PSocket to reject
     * @param queueFull true if the handler queue gate rejected, false for the connection cap
     * @since 0.9.71+
     */
    protected void rejectConnection(I2PSocket socket, boolean queueFull) {
        closeSilently(socket);
        if (queueFull) {return;}
        // The queue gate counted its own reasons above; this one is the slot cap.
        addRejectStat(REJECT_CONNECTION_CAP);
        long now = System.currentTimeMillis();
        long last = _lastRejectWarn.get();
        if (now - last < REJECT_WARN_MS) {return;}
        if (_lastRejectWarn.compareAndSet(last, now)) {
            int max = _maxConnections;
            if (_log.shouldWarn())
                _log.warn("Connection cap reached for " + remoteHost + ':' + remotePort +
                          " -> Rejecting the new connection"
                          + "\n* Maximum: " + max + " * Active: " + _activeConnections.get());
        }
    }

    /**
     * <p>Rate-limited queue-full warning with the real pool metrics that drove
     * the gate (not the connection-slot counter, which is often 0 here), naming
     * which half of the gate fired.
     *
     * @param ex the saturated handler pool
     * @param queueDepth queued task count at reject time
     * @param active busy handler threads at reject time
     * @param threads pool maximum at reject time
     * @param reason {@link #REJECT_QUEUE_FULL} or {@link #REJECT_QUEUE_DRAIN}
     * @param avgHandleMs handler time sample behind the drain estimate, 0 for the default
     * @since 0.9.71+
     */
    private void warnQueueFull(ThreadPoolExecutor ex, int queueDepth, int active, int threads,
                               int reason, long avgHandleMs) {
        long now = System.currentTimeMillis();
        long last = _lastRejectWarn.get();
        if (now - last < REJECT_WARN_MS) {return;}
        if (!_lastRejectWarn.compareAndSet(last, now)) {return;}
        int cap = queueDepth + ex.getQueue().remainingCapacity();
        // Which half of the gate fired, in words, with the value that drove it: the
        // depth alone reads the same for a queue that is too small and for handlers
        // that are too slow, and those need different thresholds moved.
        String why;
        String measure;
        if (reason == REJECT_QUEUE_DRAIN) {
            why = "Backlog will not drain in time";
            measure = " * Drain estimate: " +
                      DataHelper.formatDuration(queueDrainMs(queueDepth, threads, avgHandleMs));
        } else {
            why = "Backlog at nine tenths of queue capacity";
            measure = "";
        }
        if (_log.shouldWarn())
            _log.warn("Handler queue full for " + remoteHost + ':' + remotePort + " -> " + why +
                      "\n* Queued connections: " + queueDepth + " of " + cap +
                      " * Threads: " + active + " of " + threads +
                      " * Connection slots: " + _activeConnections.get() + measure);
    }

    /**
     * <p>Count one admission-gate rejection under the stat for its reason. The three
     * counters are what a later round reads instead of the row: the row is
     * rate-limited to one per 30s per tunnel, so a flood of rejections logs a floor.
     *
     * @param reason one of {@link #REJECT_QUEUE_FULL}, {@link #REJECT_QUEUE_DRAIN} or
     *               {@link #REJECT_CONNECTION_CAP}
     * @since 0.9.72+
     */
    private void addRejectStat(int reason) {
        I2PAppContext ctx = getTunnel() != null ? getTunnel().getContext() : null;
        if (ctx == null) {return;}
        String name;
        switch (reason) {
            case REJECT_QUEUE_DRAIN: name = "i2ptunnel.serverHandler.rejectQueueDrain"; break;
            case REJECT_CONNECTION_CAP: name = "i2ptunnel.serverHandler.rejectConnectionCap"; break;
            default: name = "i2ptunnel.serverHandler.rejectQueueFull"; break;
        }
        ctx.statManager().addRateData(name, 1);
    }

    /**
     * <p>60s average of {@code i2ptunnel.serverHandler.blockingHandleTime} in ms - how
     * long a handler thread spends serving one connection, sampled when that
     * connection ends - for the queue drain estimate, or 0 when no recent sample
     * exists (caller falls back to the default). This is the right quantity for the
     * drain estimate because the handler task <em>is</em> the connection: a thread is
     * held for the whole exchange, not for the local connect. It is the wrong
     * quantity for a "handler is stuck" signal, which is what the Tuner used it for
     * before it read {@code socketConnectTime} instead.
     *
     * @return average connection service time, or 0 if unavailable
     * @since 0.9.71+
     */
    private long avgHandleMs() {
        I2PAppContext ctx = getTunnel() != null ? getTunnel().getContext() : null;
        if (ctx == null) {return 0;}
        RateStat rs = ctx.statManager().getRate("i2ptunnel.serverHandler.blockingHandleTime");
        if (rs == null) {return 0;}
        Rate rate = rs.getRate(60_000L);
        if (rate == null || rate.getLastEventCount() == 0) {return 0;}
        double avg = rate.getAverageValue();
        if (Double.isNaN(avg) || avg <= 0) {return 0;}
        return (long) avg;
    }

    /** <p>Minimum interval between gate-rejection warnings. @since 0.9.71+. */
    private static final long REJECT_WARN_MS = 30 * 1000L;
    /** <p>Last gate-rejection warning timestamp for rate limiting. @since 0.9.71+. */
    private final AtomicLong _lastRejectWarn = new AtomicLong();

    /**
     * <p>Get the read idle timeout for newly-created connections (in milliseconds).
     * <p>
     * Less than or equal to 0 means forever.
     * Default -1 (forever) as of 0.9.36 for standard tunnels, but extending classes may override.
     * Prior to that, default was 5 minutes, but did not work due to streaming bugs.
     *
     * @return The read timeout used for connections
     */
    public long getReadTimeout() {return readTimeout;}

    /**
     * <p>Return the socket manager, or null if destroyed.
     *
     * @return the socket manager, or null
     * @since 0.9.63
     */
    @Override
    public I2PSocketManager getSocketManager() {
        I2PSocketManager mgr = sockMgr;
        if (mgr != null && !mgr.isDestroyed())
            return mgr;
        return null;
    }

    /**
     * <p>Note that the tunnel can be reopened after this by calling startRunning().
     * This does not release all resources. In particular, the I2PSocketManager remains
     * and it may have timer threads that continue running.
     * <p>
     * To release all resources permanently, call {@link #destroy()}.
     *
     * @return true if the tunnel was closed successfully, false if connections exist and forced is false
     */
    public synchronized boolean close(boolean forced) {
        if (!open) return true;
        synchronized (lock) {
            if (!forced && !sockMgr.listSockets().isEmpty()) {
                l.log("There are still active connections!");
                for (I2PSocket skt : sockMgr.listSockets()) {l.log("->" + skt);}
                return false;
            }
            open = false;
            // Stop the connection filter's background work as part of a completed
            // close, not only on destroy — otherwise its housekeeping keeps
            // running between a successful close and a later destroy or reopen.
            StatefulConnectionFilter filter = _filter;
            if (filter != null) {filter.stop();}
            // Deregister this tunnel's private handler and runner pools; their
            // queued tasks drain and worker threads exit, freeing the share of
            // the global budgets. Done only once the close is committed, so a
            // refused close keeps the pools registered for the still-open tunnel.
            TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
            if (tcg != null) {tcg.serverStopped(this);}
            try {
                if (i2pss != null) {
                    i2pss.close();
                    i2pss = null;
                }
                I2PSession session = sockMgr.getSession();
                getTunnel().removeSession(session);
                session.destroySession();
            } catch (I2PException ex) {_log.error("Error destroying the session", ex);}
            return true;
        }
    }

    /**
     * <p>Note that the tunnel cannot be reopened after this by calling startRunning(),
     * as it will destroy the underlying socket manager.
     * This releases all resources.
     *
     * @since 0.9.17
     */
    @Override
    public synchronized boolean destroy() {
        close(true);
        sockMgr.destroySocketManager();
        StatefulConnectionFilter filter = _filter;
        if (filter != null) {filter.stop();}
        return true;
    }

    /**
     * <p>Update the I2PSocketManager.
     * And since 0.9.15, the target host and port.
     *
     * @since 0.9.1
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel || sockMgr == null) {return;}
        Properties props = tunnel.getClientOptions();
        if (props == null) {return;}
        // Bounded write timeout keeps a stalled outbound peer from holding a handler thread
        // for the full streaming disconnect timeout (default 120s). see effectiveWriteTimeout()
        long wt = effectiveWriteTimeout(props);
        I2PSocketOptions opts = sockMgr.buildOptions(props);
        if (wt > 0) {
            opts.setWriteTimeout(wt);
        }
        sockMgr.setDefaultOptions(opts);
        String mc = props.getProperty(PROP_MAX_CONNECTIONS, "0");
        try {
            int max = Integer.parseInt(mc);
            _maxConnections = Math.max(0, max);
        } catch (NumberFormatException nfe) {
            _maxConnections = 0;
            l.log("✖ Bad " + PROP_MAX_CONNECTIONS + ": " + mc);
        }
        String st = props.getProperty(PROP_SERVER_THREADS);
        if (st != null) {
            try {
                int override = Integer.parseInt(st.trim());
                _serverThreadOverride = override >= 2 ? override : -1;
            } catch (NumberFormatException nfe) {
                _serverThreadOverride = -1;
                l.log("✖ Bad " + PROP_SERVER_THREADS + ": " + st);
            }
        } else {
            _serverThreadOverride = -1;
        }
        // Resize the private handler pool live if the cap changed on a running tunnel.
        TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
        if (tcg != null) {tcg.refreshServerThreadOverride(this, _serverThreadOverride);}
        String rt = props.getProperty(PROP_READ_TIMEOUT, "0");
        try {
            long t = Long.parseLong(rt);
            readTimeout = t > 0 ? t : DEFAULT_READ_TIMEOUT;
        } catch (NumberFormatException nfe) {
            readTimeout = DEFAULT_READ_TIMEOUT;
            l.log("✖ Bad " + PROP_READ_TIMEOUT + ": " + rt);
        }
        // see TunnelController.setSessionOptions()
        String h = props.getProperty(TunnelController.PROP_TARGET_HOST);
        if (h != null) {
            try {remoteHost = InetAddress.getByName(h);}
            catch (UnknownHostException uhe) {l.log("✖ Unknown host: " + h);}
        }
        String p = props.getProperty(TunnelController.PROP_TARGET_PORT);
        if (p != null) {
            try {
                int port = Integer.parseInt(p);
                if (port > 0 && port <= 65535) {remotePort = port;}
                else {l.log("✖ Bad port: " + port);}
            } catch (NumberFormatException nfe) {l.log("✖ Bad port: " + p);}
        }
        buildSocketMap(props);
    }

    /**
     * <p>Determine the write timeout to bind the outbound I2P stream to, in ms.
     * <p>
     * A stalled peer (send window not advancing, e.g. under a SYN flood) otherwise holds a
     * server handler thread for the full streaming disconnect timeout (default 120s) inside
     * {@code MessageOutputStream#flush} or {@code close()}. Bounding the write timeout
     * fails when there is no ACK progress rather than blocking the handler; it does not
     * cap throughput for a peer that is progressing, so it is safe for legitimate slow
     * transfers.
     * <p>
     * If either the tunnel's own key ({@link #PROP_WRITE_TIMEOUT}) or the streaming
     * standard key ({@link I2PSocketOptions#PROP_WRITE_TIMEOUT}) is present, honor it:
     * return a negative value so the caller leaves the socket options' value untouched
     * (explicit tuning wins, including 0 meaning the unbounded streaming default). Otherwise
     * return the bounded default so unconfigured tunnels are protected.
     *
     * @param props the tunnel's client options; may be null
     * @return the write timeout in ms to apply, or negative to apply none
     * @since 0.9.71+
     */
    static long effectiveWriteTimeout(Properties props) {
        if (props != null &&
            (props.containsKey(PROP_WRITE_TIMEOUT) ||
             props.containsKey(I2PSocketOptions.PROP_WRITE_TIMEOUT))) {
            return -1;
        }
        return DEFAULT_WRITE_TIMEOUT;
    }

    /**
     * <p>Update the ports map.
     *
     * @param props the tunnel options, targetForPort.N entries define the map
     * @since 0.9.9
     */
    private void buildSocketMap(Properties props) {
        _socketMap.clear();
        for (Map.Entry<Object, Object> e : props.entrySet()) {
            String key = (String) e.getKey();
            if (key.startsWith("targetForPort.")) {
                key = key.substring("targetForPort.".length());
                try {
                    int myPort = Integer.parseInt(key);
                    String host = (String) e.getValue();
                    int colon = host.indexOf(':');
                    int port = Integer.parseInt(host.substring(colon + 1));
                    host = host.substring(0, colon);
                    InetSocketAddress isa = new InetSocketAddress(host, port);
                    if (isa.isUnresolved()) {
                        l.log("▲ Warning - cannot resolve address for port " + key + ": " + host);
                    }
                    _socketMap.put(Integer.valueOf(myPort), isa);
                } catch (NumberFormatException | IndexOutOfBoundsException ex) {
                    l.log("✖ Bad socket spec for port " + key + ": " + e.getValue());
                }
            }
        }
    }

    /**
     * <p>Runs the I2PTunnelServer to accept and handle incoming connections asynchronously.
     * <p>
     * Accepts connections in a loop, submitting each to the thread pool via
     * {@code execute()}. Handles expected exceptions with retries and logs errors.
     * On shutdown, gracefully terminates the pool.
     */
    public void run() {
        i2pss = sockMgr.getServerSocket();
        TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
        _tcg = tcg;
        ThreadPoolExecutor serverExec;
        if (tcg != null) {
            serverExec = tcg.getServerExecutor(this, _serverThreadOverride);
            // Private runner pool split from the client budget so this tunnel's
            // load cannot starve client tunnels (and vice versa).
            _clientExecutor = tcg.getServerRunnerExecutor(this, _maxConnections);
        } else {
            _clientExecutor = new TunnelControllerGroup.CustomThreadPoolExecutor();
            serverExec = null;
        }
        // Registered here as well as in I2PTunnelClientBase, because this class
        // does not extend it: a server-only router would otherwise have no
        // registration at all, and StatManager.addRateData drops an unregistered
        // stat at debug level, so the runner-pool rejections this counts would
        // vanish silently. createRequiredRateStat is idempotent, so the shared
        // name is safe to declare twice.
        if (getTunnel().getContext() != null) {
            getTunnel().getContext().statManager().createRequiredRateStat(
                "i2ptunnel.clientConnectionShed",
                "Server tunnel runner-pool rejections", "I2PTunnel",
                TunnelControllerGroup.RATES);
        }

        while (open) {
            I2PSocket i2ps = null;
            try {
                I2PServerSocket ci2pss = i2pss;
                if (ci2pss == null) {
                    throw new I2PException("I2PServerSocket closed");
                }
                i2ps = ci2pss.accept(); // blocking call

                final I2PSocket socketToHandle = i2ps;

                // Queue-depth admission gate: reject only when the pool is fully
                // busy and the backlog cannot drain within the budget, or near
                // hard capacity — never while a handler thread is free.
                if (serverExec != null) {
                    // Size to the load seen so far before judging it. Pools are
                    // sized from demand, but that sizing only ran on pool
                    // registration, so a pool opened while quiet would still be
                    // at its idle size here and reject with a nearly empty
                    // queue. Growing first means the gate judges saturation
                    // rather than a stale limit.
                    if (tcg != null) {tcg.growServerExecutorForLoad(this);}
                    int qDepth = serverExec.getQueue().size();
                    int qCap = qDepth + serverExec.getQueue().remainingCapacity();
                    int active = serverExec.getActiveCount();
                    int maxTh = serverExec.getMaximumPoolSize();
                    long handleMs = avgHandleMs();
                    int reason = rejectReason(qDepth, qCap, active, maxTh, handleMs);
                    if (reason != REJECT_NONE) {
                        addRejectStat(reason);
                        warnQueueFull(serverExec, qDepth, active, maxTh, reason, handleMs);
                        rejectConnection(socketToHandle, true);
                        continue;
                    }
                }

                // Connection admission gate: reserve a slot before dispatch so the rejection
                // happens here (prompt, and before a handler thread is consumed), not inside
                // the pool after saturation. Release runs in the handler wrapper's finally.
                if (!tryAcquireConnection()) {
                    rejectConnection(socketToHandle, false);
                    continue;
                }

                try {
                    if (serverExec != null) {
                        // execute(), not CompletableFuture.runAsync(): a saturated pool
                        // throws RejectedExecutionException synchronously from execute(),
                        // where runAsync() buries it in the returned future and the catch
                        // below never fires — the reserved connection slot then leaks and
                        // creeps to the cap permanently.
                        serverExec.execute(() -> {
                            try {
                                new Handler(socketToHandle).run();
                            } catch (Exception e) {
                                if (_log.shouldWarn())
                                    _log.warn("Handling connection for " + remoteHost + ':' + remotePort +
                                              " failed -> Closing socket" + Log.errorWords(e));
                                closeSilently(socketToHandle);
                            } finally {
                                releaseConnection();
                            }
                        });
                    } else {
                        try {
                            new Handler(socketToHandle).run();
                        } finally {
                            releaseConnection();
                        }
                    }
                    // Record pool stats for Tuner feedback
                    if (serverExec != null) {
                        getTunnel().getContext().statManager().addRateData("i2ptunnel.serverHandler.queueDepth", serverExec.getQueue().size());
                        getTunnel().getContext().statManager().addRateData("i2ptunnel.serverHandler.active", serverExec.getActiveCount());
                        if (_clientExecutor != null) {
                            getTunnel().getContext().statManager().addRateData("i2ptunnel.clientRunner.activeThreads", _clientExecutor.getActiveCount());
                        }
                    }
                } catch (RejectedExecutionException ree) {
                    _log.warnThrottled("server-pool-saturated",
                                       "Server handler pool saturated -> Closing the connection" +
                                       " * From: " + remoteHost.toString().replace("/", "") +
                                       ':' + remotePort);
                    closeSilently(socketToHandle);
                    releaseConnection();
                }

            } catch (RouterRestartException rre) {
                _log.warnThrottled("server-wait-router-restart",
                                   "Router is restarting -> Accept loop parked");
                closeSilently(i2ps);
                _log.warnThrottled("server-reconnect-after-restart",
                                   "Router is back -> Reconnecting the server socket");
                reconnectServerSocket();
            } catch (I2PException ipe) {
                _log.warnThrottled("server-accept-recover",
                                   "Cannot accept on the server socket -> Attempting to recover" +
                                   "\n* Reason: " + DataHelper.messageOf(ipe));
                closeSilently(i2ps);
                if (!recoverServerSocket()) {
                    break;
                }
            } catch (ConnectException ce) {
                closeSilently(i2ps);
                if (!open) {
                    break;
                }
                _log.warnThrottled("server-accept-reconnect",
                                   "Cannot accept on the server socket -> Reconnecting" +
                                   "\n* Reason: " + DataHelper.messageOf(ce));
                reconnectServerSocket();
            } catch (SocketTimeoutException ste) {
                closeSilently(i2ps);
            } catch (RuntimeException e) {
                if (_log.shouldError()) {
                    _log.error("Uncaught exception accepting", e);
                }
                closeSilently(i2ps);
                sleepIgnoringInterrupt(500L);
            }
        }
    }

    /**
     * <p>Sleep for the given duration, ignoring interruption (but restoring the flag).
     *
     * @param delayMs the time to sleep in milliseconds
     */
    private static void sleepIgnoringInterrupt(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Sleep for 2 minutes and recreate the server socket.
     */
    private void reconnectServerSocket() {
        sleepIgnoringInterrupt(RECONNECT_DELAY_2MIN);
        i2pss = sockMgr.getServerSocket();
    }

    /**
     * <p>Attempt to recover the server socket with a shorter delay.
     * On failure, destroy the tunnel.
     *
     * @return true if recovered, false if gave up
     */
    private boolean recoverServerSocket() {
        sleepIgnoringInterrupt(RECONNECT_DELAY_10S);
        try {
            i2pss = sockMgr.getServerSocket();
            if (i2pss == null) {
                throw new I2PException("Failed to recreate server socket");
            }
            if (_log.shouldInfo())
                _log.info("Successfully recovered server socket");
            return true;
        } catch (I2PException re) {
            _log.error("Failed to recover server socket, destroying tunnel", re);
            TunnelController tc = getTunnel().getController();
            if (tc != null) {
                tc.stopTunnel();
            } else {
                close(true);
            }
            return false;
        }
    }

    /**
     * <p>Close an I2P socket silently, ignoring any exceptions.
     *
     * @param s the socket to close, null is ignored
     */
    private static void closeSilently(I2PSocket s) {
        if (s != null) try { s.close(); } catch (IOException ioe) { /* ignore */ }
    }

    /**
     * <p>Run the blockingHandler.
     */
    private class Handler implements Runnable {
        /** <p>The I2P socket being served. */
        private final I2PSocket _i2ps;

        /**
         * <p>Builds the handler for one socket.
         *
         * @param socket the I2P socket to serve
         */
        public Handler(I2PSocket socket) {_i2ps = socket;}

        /**
         * <p>Handle the connection by delegating to blockingHandle().
         */
        @Override
        public void run() {
            long start = getTunnel().getContext().clock().now();
            try {blockingHandle(_i2ps);}
            catch (Throwable t) {_log.error("Uncaught error in I2PTunnel server", t);}
            getTunnel().getContext().statManager().addRateData("i2ptunnel.serverHandler.blockingHandleTime",
                               getTunnel().getContext().clock().now() - start);
        }
    }

    /**
     * <p>This is run in a thread from a limited-size thread pool via {@code Handler.run()},
     * except for a standard server (this class, no extension, as determined in getUsePool()),
     * it is run directly in the acceptor thread (see run()).
     * <p>
     * Handles an incoming I2P connection by forwarding it to the local TCP destination.
     * <p>
     * This method is called by the server socket's acceptance thread when a new
     * I2P connection arrives. It creates a local TCP socket connection and spawns
     * an I2PTunnelRunner to handle bidirectional data streaming between the
     * I2P and TCP connections.
     * </p>
     * <p>
     * <b>Implementation Notes:</b>
     * <ul>
     * <li>Subclasses that override this must call super.blockingHandle() or implement
     * full connection handling themselves</li>
     * <li>For protocol-specific handling (HTTP, IRC), spawn a handler thread and return</li>
     * <li>For simple forwarding, this base implementation handles all cases</li>
     * <li>Performance: local connections are fast enough to handle synchronously</li>
     * </ul>
     * <p>
     * <b>Error Handling:</b> SocketException and IOException are caught and logged,
     * with the socket being reset to notify the peer of the failure.
     * </p>
     *
     * @param socket the incoming I2P connection from a remote peer; never null
     * @see #getSocket(Hash, int)
     * @see I2PTunnelRunner
     */
    protected void blockingHandle(I2PSocket socket) {
        if (_log.shouldInfo()) {
            _log.info("Incoming connection to " + toString().replace("/", "") + " (port " + socket.getLocalPort() + ")" +
                      "\n* From: " + socket.getPeerDestination().calculateHash() + " port " + socket.getPort());
        }
        long afterAccept = getTunnel().getContext().clock().now();
        long afterSocket = -1;
        // local is fast, so synchronously. Does not need that many threads.
        try {
            socket.setReadTimeout(readTimeout);
            Socket s = getSocket(socket.getPeerDestination().calculateHash(), socket.getLocalPort());
            afterSocket = getTunnel().getContext().clock().now();
            I2PTunnelRunner runner = new I2PTunnelRunner(s, socket, slock, null, null,
                                           null, (I2PTunnelRunner.FailCallback) null);
            runner.setExecutor(_clientExecutor);
            try {
                _clientExecutor.execute(runner);
            } catch (RejectedExecutionException ree) {
                // pool saturated: close the local socket we just opened, the runner never ran
                if (_log.shouldWarn()) {_log.warn("Client handler pool saturated -> Closing connection to " +
                                                  getSocketString(socket.getLocalPort()));}
                try {s.close();}
                catch (IOException ioe) { /* ignored */ }
                try {socket.reset();}
                catch (IOException ioe) { /* ignored */ }
                return;
            }

            long afterHandle = getTunnel().getContext().clock().now();
            long timeToHandle = afterHandle - afterAccept;
            if ((timeToHandle > 1500) && (_log.shouldInfo())) {
                _log.info("Took a while (" + timeToHandle + "ms) to handle the request for " + remoteHost + ':' + remotePort +
                          " * Socket create: " + (afterSocket-afterAccept) + "ms");
            }
        } catch (SocketException ex) {
            int port = socket.getLocalPort();
            try {socket.reset();}
            catch (IOException ioe) { /* ignored */ }
            if (_log.shouldWarn()) {_log.warn("Failed to connect to server " + getSocketString(port));}
        } catch (IOException ex) {
            if (_log.shouldWarn()) {
                _log.warn("Failure attempting to connect to server " + getSocketString(socket.getLocalPort()) +
                          " -> " + DataHelper.messageOf(ex));
            }
        }
    }

    /**
     * <p>Creates a TCP socket connection to the configured destination.
     * <p>
     * This method resolves the target host and port for the incoming connection,
     * supporting port-based destination mapping via the client options. If a port
     * has a specific mapping (targetForPort.xx=host:port), that destination is used;
     * otherwise, the default remoteHost and remotePort are used.
     * </p>
     * <p>
     * <b>Port Mapping Configuration:</b>
     * <pre>
     * targetForPort.80=localhost:8080
     * targetForPort.443=localhost:8443
     * </pre>
     * <p>
     * <b>Special Ports:</b> Ports 443 and 22 are automatically flagged for non-SSL
     * handling to prevent SSL-over-SSL issues.
     * </p>
     *
     * @param from the hash of the peer's destination; used for local address binding
     * @param incomingPort the port on which the I2P connection was received
     * @return a connected TCP Socket to the appropriate local destination
     * @throws IOException if the socket cannot be created or connected
     * @see #getSocket(Hash, InetAddress, int)
     * @since 0.9.9
     */
    protected Socket getSocket(Hash from, int incomingPort) throws IOException {
        if (from == null) {
            throw new IOException("Peer destination hash is null");
        }
        InetAddress host = remoteHost;
        int port = remotePort;
        if (incomingPort != 0 && !_socketMap.isEmpty()) {
            InetSocketAddress isa = _socketMap.get(Integer.valueOf(incomingPort));
            if (isa != null) {
                host = isa.getAddress();
                if (host == null) {throw new IOException("Cannot resolve " + isa.getHostName());}
                port = isa.getPort();
            }
        }
        // Don't do SSL-over-SSL
        boolean force = incomingPort == 443 || incomingPort == 22;
        return getSocket(from, host, port, force);
    }

    /**
     * <p>Gets a human-readable string representation of the target socket.
     * <p>
     * This method is used for logging and error messages when socket creation
     * fails. It returns the configured destination address, taking into account
     * any port-specific mappings that may have been configured.
     * </p>
     * <p>
     * The returned string is formatted as "host:port" without any protocol prefix.
     * </p>
     *
     * @param incomingPort the incoming I2P connection port for lookup
     * @return the target host and port as a string, or default if not configured
     * @see #getSocket(Hash, int)
     * @since 0.9.62
     */
    protected String getSocketString(int incomingPort) {
        if (incomingPort != 0 && !_socketMap.isEmpty()) {
            InetSocketAddress isa = _socketMap.get(Integer.valueOf(incomingPort));
            if (isa != null) {return isa.getHostString() + ":" + isa.getPort();}
        }
        return remoteHost.getHostAddress() + ':' + remotePort;
    }

    /**
     * <p>Creates a TCP socket connection to the specified destination.
     * <p>
     * This convenience method delegates to getSocket() with forceNonSSL=false,
     * allowing SSL configuration to be controlled by client options.
     * </p>
     *
     * @param from the hash of the peer's destination
     * @param remoteHost the target InetAddress to connect to
     * @param remotePort the target port to connect to
     * @return a connected TCP Socket
     * @throws IOException if the socket cannot be created or connected
     * @see #getSocket(Hash, int)
     * @since 0.9.9
     */
    protected Socket getSocket(Hash from, InetAddress remoteHost, int remotePort) throws IOException {
        return getSocket(from, remoteHost, remotePort, false);
    }

    /**
     * <p>Get or lazily create the SSL socket factory.
     *
     * @return the shared SSL socket factory, created on first use
     * @throws IOException if the factory cannot be initialized, wrapping the
     *                     underlying security exception
     */
    private I2PSSLSocketFactory getOrCreateSSLFactory() throws IOException {
        synchronized(sslLock) {
            if (_sslFactory == null) {
                try {
                    _sslFactory = new I2PSSLSocketFactory(getTunnel().getContext(),
                                                           true, "certificates/i2ptunnel");
                } catch (GeneralSecurityException gse) {
                    IOException ioe = new IOException("SSL Fail");
                    ioe.initCause(gse);
                    throw ioe;
                }
            }
        }
        return _sslFactory;
    }

    /**
     * <p>Create a socket with a unique local address derived from the peer hash.
     *
     * @param from the peer's destination hash, supplying the unique local
     *             address bytes
     * @param remoteHost the address to connect to
     * @param remotePort the port to connect to
     * @param timeout the connect timeout in milliseconds
     * @return a connected socket bound to a unique loopback address
     * @throws IOException if the socket cannot be bound or connected
     */
    private Socket createUniqueLocalSocket(Hash from, InetAddress remoteHost, int remotePort, int timeout) throws IOException {
        byte[] addr;
        if (remoteHost instanceof Inet4Address) {
            addr = new byte[4];
            addr[0] = 127;
            System.arraycopy(from.getData(), 0, addr, 1, 3);
        } else {
            addr = new byte[16];
            addr[0] = (byte) 0xfd;
            System.arraycopy(from.getData(), 0, addr, 1, 15);
        }
        InetAddress local = InetAddress.getByAddress(addr);
        Socket s = new Socket();
        s.bind(new InetSocketAddress(local, 0));
        s.connect(new InetSocketAddress(remoteHost, remotePort), timeout);
        return s;
    }

    /**
     * <p>Create a plain (non-SSL) socket connection.
     *
     * @param host the address to connect to
     * @param port the port to connect to
     * @param timeout the connect timeout in milliseconds
     * @return a connected socket
     * @throws IOException if the connection fails
     */
    private static Socket createPlainSocket(InetAddress host, int port, int timeout) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), timeout);
        return s;
    }

    /**
     * <p>Get a regular or SSL socket depending on config.
     * The SSL config applies to all hosts/ports, unless forced off.
     *
     * @param from hash of the peer's destination for local address binding
     * @param remoteHost the target host to connect to
     * @param remotePort the target port to connect to
     * @param forceNonSSL true to skip SSL even when the SSL option is set
     * @return a connected regular or SSL socket
     * @throws IOException if the connection fails
     * @since 0.9.50
     */
    private Socket getSocket(Hash from, InetAddress remoteHost, int remotePort, boolean forceNonSSL) throws IOException {
        int timeout = TunnelControllerGroup.getSocketConnectTimeout();
        long start = getTunnel().getContext().clock().now();
        try {
            String opt = getTunnel().getClientOptions().getProperty(PROP_USE_SSL);
            if (!forceNonSSL && Boolean.parseBoolean(opt)) {
                return getOrCreateSSLFactory().createSocket(remoteHost, remotePort);
            }
            boolean unique = Boolean.parseBoolean(getTunnel().getClientOptions().getProperty(PROP_UNIQUE_LOCAL));
            if (unique && remoteHost.isLoopbackAddress()) {
                return createUniqueLocalSocket(from, remoteHost, remotePort, timeout);
            }
            return createPlainSocket(remoteHost, remotePort, timeout);
        } finally {
            getTunnel().getContext().statManager().addRateData("i2ptunnel.serverHandler.socketConnectTime",
                               getTunnel().getContext().clock().now() - start);
        }
    }

}
