package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import static net.i2p.app.ClientAppState.*;

import gnu.getopt.Getopt;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import net.i2p.I2PAppContext;
import net.i2p.app.*;
import net.i2p.data.DataHelper;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.PortMapper;
import net.i2p.util.SimpleTimer2;
import java.io.Writer;

/**
 * <p>SAM bridge — listens on TCP, dispatches each client to a {@link SAMHandlerFactory}
 * handler via {@link SAMHandlerPool}, and tracks sessions in {@link SessionsDB}.
 * Entry point for all SAM v1/v2/v3 STREAM/DATAGRAM/RAW/MASTER sessions.
 */
public class SAMBridge implements Runnable, ClientApp {
    /** <p>Logger usable before the context exists. */
    private static final Log _logStatic = new Log(SAMBridge.class);
    /** <p>Logger for the SAM bridge. */
    private final Log _log;

    /** <p>When this bridge was instantiated, for the session-error grace window. */
    private final long _started = System.currentTimeMillis();

    /** <p>The listening channel for client connections. */
    private volatile ServerSocketChannel serverSocket; // NOSONAR volatile is correct: single-assignment visibility flag read by the accept loop
    /** <p>Host the bridge listens on. */
    private final String _listenHost;
    /** <p>Port the bridge listens on. */
    private final int _listenPort;
    /** <p>I2CP properties passed to the sessions. */
    private final Properties i2cpProps;
    /** <p>True if the bridge connections use SSL. */
    private final boolean _useSSL;
    /** <p>Config file holding the SAM keys. */
    private final File _configFile;
    /** <p>The thread running the accept loop. */
    private volatile Thread _runner; // NOSONAR volatile is correct: single-assignment visibility flag
    /** <p>Lock for the v3 datagram server state. */
    private final Object _v3DGServerLock = new Object();
    /** <p>The v3 datagram server, while running. */
    private SAMv3DatagramServer _v3DGServer;
    /**
     * <p>Pluggable "Secure Session Manager" for interactive, GUI-based session
     * confirmation. This will block the SAM Handler Factory at the HELLO phase.
     * during the createSAMHandler call. If it's null, then no interactive session
     * will be used and SAM will work without it.
     */
    private final SAMSecureSessionInterface _secureSession;

    /**
     * <p>Filename in which the name to private key mapping should
     * be stored (and loaded from).
     */
    private final String persistFilename;
    /**
     * <p>App designated destination name to the base64 of the I2P formatted
     * destination keys (Destination+PrivateKey+SigningPrivateKey).
     */
    private final Map<String, String> nameToPrivKeys;
    /** <p>The handlers serving open connections. */
    private final Set<Handler> _handlers;
    /** <p>The shared handler pool, while in use. */
    private volatile SAMHandlerPool _handlerPool; // NOSONAR volatile is correct: single-assignment visibility flag read by shutdown

    /** <p>True while the bridge accepts new connections. */
    private volatile boolean acceptConnections = true;

    /** <p>The app manager that started the bridge. */
    private final ClientAppManager _mgr;
    /** <p>Current state of the bridge app. */
    private volatile ClientAppState _state = UNINITIALIZED;

    /** <p>Default filename for persistent SAM private key storage. */
    public static final String DEFAULT_SAM_KEYFILE = "sam.keys";
    /** <p>Default filename for the SAM configuration file. */
    static final String DEFAULT_SAM_CONFIGFILE = "sam.config";
    /** <p>Config key naming the SAM key file. */
    private static final String PROP_SAM_KEYFILE = "sam.keyfile";
    /** <p>Config key enabling SSL for the bridge. */
    private static final String PROP_SAM_SSL = "sam.useSSL";
    /** <p>Property for the SAM TCP listen address. */
    public static final String PROP_TCP_HOST = "sam.tcp.host";
    /** <p>Property for the SAM TCP listen port. */
    public static final String PROP_TCP_PORT = "sam.tcp.port";
    /** <p>Property to enable SAM bridge authentication. */
    public static final String PROP_AUTH = "sam.auth";
    /** <p>Property prefix for SAM password hash entries. */
    public static final String PROP_PW_PREFIX = "sam.auth.";
    /** <p>Property suffix for SAM password hash entries. */
    public static final String PROP_PW_SUFFIX = ".shash";
    /** <p>Default listen address for the SAM TCP socket. */
    protected static final String DEFAULT_TCP_HOST = "127.0.0.1";
    /** <p>Default port for the SAM TCP socket. */
    protected static final String DEFAULT_TCP_PORT = "7656";

    /** <p>Property for the SAM datagram listen address. */
    public static final String PROP_DATAGRAM_HOST = "sam.udp.host";
    /** <p>Property for the SAM datagram listen port. */
    public static final String PROP_DATAGRAM_PORT = "sam.udp.port";
    /** <p>Default listen address for the SAM datagram socket. */
    protected static final String DEFAULT_DATAGRAM_HOST = "127.0.0.1";
    /** <p>Default port for the SAM datagram socket. */
    protected static final int DEFAULT_DATAGRAM_PORT_INT = 7655;
    /** <p>Default port string for the SAM datagram socket. */
    protected static final String DEFAULT_DATAGRAM_PORT = Integer.toString(DEFAULT_DATAGRAM_PORT_INT);

    /**
     * <p>For ClientApp interface.
     * Recommended constructor for external use.
     * Does NOT open the listener socket or start threads; caller must call
     * {@link #startup()}.
     *
     * @param context the client context the bridge runs in, supplying the log
     * @param mgr  may be null
     * @param args non-null
     * @throws Exception on bad args
     * @since 0.9.6
     */
    public SAMBridge(I2PAppContext context, ClientAppManager mgr, String[] args) throws Exception {
        _log = context.logManager().getLog(SAMBridge.class);
        _mgr = mgr;
        _secureSession = null;
        Options options = getOptions(args);
        _listenHost = options.host;
        _listenPort = options.port;
        _useSSL = options.isSSL;
        persistFilename = options.keyFile;
        _configFile = options.configFile;
        nameToPrivKeys = new HashMap<>(8);
        _handlers = new HashSet<>(8);
        this.i2cpProps = options.opts;
        _state = INITIALIZED;
    }

    /**
     * <p>Build a new SAM bridge.
     * NOT recommended for external use.
     * <p>
     * Opens the listener socket but does NOT start the thread, and there's no
     * way to do that externally.
     * Use {@link #main}, or use the other constructor and call startup().
     * <p>
     * Deprecated for external use, to be made private.
     *
     * @param listenHost hostname to listen for SAM connections on ("0.0.0.0" for all)
     * @param listenPort port number to listen for SAM connections on
     * @param isSSL true to serve SAM connections over TLS
     * @param i2cpProps set of I2CP properties for finding and communicating with the router
     * @param persistFile location to store/load named keys to/from
     * @param configFile location of the config file to load settings from
     * @throws RuntimeException if a server socket can't be opened
     */
    public SAMBridge(String listenHost, int listenPort, boolean isSSL, Properties i2cpProps,
                     String persistFile, File configFile) {
        this(listenHost, listenPort, isSSL, i2cpProps,
                persistFile, configFile, null);

    }

    /**
     * <p>Build a new SAM bridge.
     * NOT recommended for external use.
     * <p>
     * Opens the listener socket but does NOT start the thread, and there's no
     * way to do that externally.
     * Use main(), or use the other constructor and call startup().
     * <p>
     * Deprecated for external use, to be made private.
     *
     * @param listenHost    hostname to listen for SAM connections on ("0.0.0.0" for
     *                      all)
     * @param listenPort    port number to listen for SAM connections on
     * @param isSSL     true to serve SAM connections over TLS
     * @param i2cpProps     set of I2CP properties for finding and communicating
     *                      with the router
     * @param persistFile   location to store/load named keys to/from
     * @param configFile    location of the config file to load settings from
     * @param secureSession an instance of a Secure Session to use
     * @throws RuntimeException if a server socket can't be opened
     *
     * @since 1.8.0
     */
    public SAMBridge(String listenHost, int listenPort, boolean isSSL, Properties i2cpProps,
            String persistFile, File configFile, SAMSecureSessionInterface secureSession) {
        _log = I2PAppContext.getGlobalContext().logManager().getLog(SAMBridge.class);
        _mgr = null;
        _listenHost = listenHost;
        _listenPort = listenPort;
        _useSSL = isSSL;
        _secureSession = secureSession;

        this.i2cpProps = i2cpProps;
        persistFilename = persistFile;
        _configFile = configFile;
        nameToPrivKeys = new HashMap<>(8);
        _handlers = new HashSet<>(8);
        loadKeys();
        try {
            openSocket();
        } catch (IOException e) {
            if (_log.shouldError())
                _log.error("Starting the SAM bridge failed on "
                           + (listenHost == null ? "0.0.0.0" : listenHost)
                           + ":" + listenPort, e);
            throw new RuntimeException(e);
        }
        _state = INITIALIZED;
    }

    /**
     * <p>Open and bind the server socket (TCP or SSL).
     *
     * @throws IOException if the socket cannot be bound to the host and port
     * @since 0.9.6
     */
    private void openSocket() throws IOException {
        if (!DEFAULT_TCP_HOST.equals(_listenHost) &&
            !"localhost".equals(_listenHost) &&
            !"::1".equals(_listenHost) &&
            !"0:0:0:0:0:0:0:1".equals(_listenHost) &&
            !(_useSSL && Boolean.parseBoolean(i2cpProps.getProperty(SAMBridge.PROP_AUTH)))) {
            String m = "SECURITY WARNING: SAM interface not restricted to localhost, and SSL and Authentication are not enabled." +
                       "\n* Remote access to local services may be possible -> Please check command line and configuration.";
            _log.logAlways(Log.WARN, m);
            System.out.println(m);
        }
        if (_useSSL) {
            SSLServerSocketFactory fact = SSLUtil.initializeFactory(i2cpProps);
            InetAddress addr;
            if (_listenHost != null && !_listenHost.equals("0.0.0.0"))
                addr = InetAddress.getByName(_listenHost);
            else
                addr = null;
            SSLServerSocket sock = (SSLServerSocket) fact.createServerSocket(_listenPort, 0, addr);
            I2PSSLSocketFactory.setProtocolsAndCiphers(sock);
            serverSocket = new SSLServerSocketChannel(sock);
        } else {
            serverSocket = ServerSocketChannel.open();
            if (_listenHost != null && !_listenHost.equals("0.0.0.0")) {
                serverSocket.socket().bind(new InetSocketAddress(_listenHost, _listenPort));
                if (_log.shouldDebug())
                    _log.debug("SAM bridge listening on " + _listenHost + ":" + _listenPort);
            } else {
                serverSocket.socket().bind(new InetSocketAddress(_listenPort));
                if (_log.shouldDebug())
                    _log.debug("SAM bridge listening on 0.0.0.0:" + _listenPort);
            }
        }
    }

    /**
     * <p>Retrieve the I2P private keystream for the given name, formatted
     * as a base64 string (Destination+PrivateKey+SessionPrivateKey, as I2CP
     * stores it).
     *
     * @param name Name of the destination
     * @return null if the name does not exist, else the stream
     */
    public String getKeystream(String name) {
        synchronized (nameToPrivKeys) {
            String val = nameToPrivKeys.get(name);
            if (val == null)
                return null;
            return val;
        }
    }

    /**
     * <p>Specify that the given keystream should be used for the given name.
     *
     * @param name   Name of the destination
     * @param stream Base64-encoded private key stream (Destination+PrivateKey+SigningPrivateKey)
     */
    public void addKeystream(String name, String stream) {
        synchronized (nameToPrivKeys) {
            nameToPrivKeys.put(name, stream);
        }
        storeKeys();
    }

    /**
     * <p>Load up the keys from the persistFilename.
     */
    @SuppressWarnings("unchecked")
    private void loadKeys() {
        synchronized (nameToPrivKeys) {
            nameToPrivKeys.clear();
            File file = new File(persistFilename);
            // now in config dir but check base dir too...
            if (!file.exists()) {
                if (file.isAbsolute())
                    return;
                file = new File(I2PAppContext.getGlobalContext().getConfigDir(), persistFilename);
                if (!file.exists())
                    return;
            }
            try {
                Properties props = new Properties();
                DataHelper.loadProps(props, file);
                // unchecked
                Map foo = props;
                nameToPrivKeys.putAll(foo);
                if (_log.shouldInfo())
                    _log.info("Loaded " + nameToPrivKeys.size() + " SAM private keys from " + file);
            } catch (IOException ioe) {
                _log.error("Reading the SAM keys failed for " + file, ioe);
            }
        }
    }

    /**
     * <p>Store the current keys to disk in the location specified on creation.
     */
    private void storeKeys() {
        synchronized (nameToPrivKeys) {
            File file = new File(persistFilename);
            // now in config dir but check base dir too...
            if (!file.exists() && !file.isAbsolute())
                file = new File(I2PAppContext.getGlobalContext().getConfigDir(), persistFilename);
            try {
                Properties props = new OrderedProperties();
                props.putAll(nameToPrivKeys);
                DataHelper.storeProps(props, file);
                if (_log.shouldInfo())
                    _log.info("Saved " + nameToPrivKeys.size() + " SAM private keys to " + file);
            } catch (IOException ioe) {
                _log.error("Writing the SAM keys failed for " + file, ioe);
            }
        }
    }

    /**
     * <p>Handlers must call on startup.
     *
     * @param handler the connection handler to add to the set stopped and
     * started with this bridge
     * @since 0.9.20
     */
    public void register(Handler handler) {
        if (_log.shouldDebug())
            _log.debug("Registered " + handlerName(handler));
        synchronized (_handlers) {
            _handlers.add(handler);
        }
    }

    /**
     * <p>Handlers must call on stop.
     *
     * @param handler the connection handler to drop from the set of handlers
     * started and stopped with this bridge
     * @since 0.9.20
     */
    public void unregister(Handler handler) {
        if (_log.shouldDebug())
            _log.debug("Unregistered " + handlerName(handler));
        synchronized (_handlers) {
            _handlers.remove(handler);
        }
    }

    /**
     * <p>A connection handler named for the log: what kind of handler it is and
     * the SAM client it serves, rather than the object identity an unqualified
     * {@code + handler} writes.
     *
     * @param handler the handler being registered, unregistered or stopped
     * @return a short name for the log, never null
     * @since 0.9.72+
     */
    private static String handlerName(Handler handler) {
        if (handler instanceof SAMHandler)
            return handler.getClass().getSimpleName() + " at " + ((SAMHandler) handler).getRemoteAddrPort();
        return handler.getClass().getSimpleName();
    }

    /**
     * <p>Access the shared handler pool for v3 connections.
     *
     * @return the handler pool, or null if not started
     * @since 0.9.62
     */
    SAMHandlerPool getHandlerPool() {
        return _handlerPool;
    }

    /**
     * <p>Count the named v3 sessions held in the SessionsDB, for the console
     * status page.
     *
     * @return number of registered streams from {@link SessionsDB}
     * @since 0.9.70+
     */
    public int getSessionCount() {
        return SAMv3Handler.sSessionsHash.size();
    }

    /**
     * <p>Count the handlers currently serving a SAM connection, for the console
     * status page.
     *
     * @return number of connected handlers
     * @since 0.9.70+
     */
    public int getHandlerCount() {
        synchronized (_handlers) { return _handlers.size(); }
    }

    /**
     * <p>Count the handler-pool threads running a command, for the console
     * status page. Zero until the pool has been started.
     *
     * @return active pool worker threads, or 0 if pool not started
     * @since 0.9.70+
     */
    public int getPoolActiveCount() {
        SAMHandlerPool p = _handlerPool;
        return p != null ? p.getActiveCount() : 0;
    }

    /**
     * <p>Count every thread in the handler pool, busy or not, for the console
     * status page. Zero until the pool has been started.
     *
     * @return total pool worker threads, or 0 if pool not started
     * @since 0.9.70+
     */
    public int getPoolSize() {
        SAMHandlerPool p = _handlerPool;
        return p != null ? p.getPoolSize() : 0;
    }

    /**
     * <p>Count the commands waiting for a free pool thread, for the console
     * status page. Zero until the pool has been started.
     *
     * @return commands queued in the pool, or 0 if pool not started
     * @since 0.9.70+
     */
    public int getQueueSize() {
        SAMHandlerPool p = _handlerPool;
        return p != null ? p.getQueueSize() : 0;
    }

    /**
     * <p>Count the handlers registered with the pool, whether or not they are
     * currently running. Zero until the pool has been started.
     *
     * @return handlers registered in the pool, or 0 if pool not started
     * @since 0.9.70+
     */
    public int getPoolRegisteredCount() {
        SAMHandlerPool p = _handlerPool;
        return p != null ? p.getRegisteredCount() : 0;
    }

    /**
     * <p>Count handlers whose socket has been stolen for data streaming.
     * @return the stolen socket count
     * @since 0.9.70+
     */
    public int getStolenSocketCount() {
        synchronized (_handlers) {
            int count = 0;
            for (Handler h : _handlers) {
                if (h instanceof SAMv3Handler && ((SAMv3Handler)h).stolenSocket)
                    count++;
            }
            return count;
        }
    }

    /**
     * <p>Remove a v3 handler from the shared handler pool.
     * Called by {@link net.i2p.sam.SAMv3Handler#stopHandling}.
     *
     * @param handler non-null
     * @since 0.9.62
     */
    void unregisterHandlerFromPool(SAMv3Handler handler) {
        SAMHandlerPool pool = _handlerPool;
        if (pool != null)
            pool.unregister(handler);
    }

    /**
     * <p>Stop all the handlers.
     *
     * @since 0.9.20
     */
    private void stopHandlers() {
        List<Handler> handlers = null;
        synchronized (_handlers) {
            if (!_handlers.isEmpty()) {
                handlers = new ArrayList<>(_handlers);
                _handlers.clear();
            }
        }
        if (handlers != null) {
            for (Handler handler : handlers) {
                if (_log.shouldDebug())
                    _log.debug("Stopping " + handlerName(handler));
                handler.stopHandling();
            }
        }
    }

    /**
     * <p>Was a static singleton, now a singleton for this bridge.
     * Instantiate and start server if it doesn't exist.
     * We only listen on one host and port, as specified in the
     * {@code sam.udp.host} and {@code sam.udp.port} properties.
     *
     * @param props non-null instantiate and start server if it doesn't exist
     * @return non-null
     * @throws IOException if can't bind to host/port, or if different than existing
     * @since 0.9.24
     */
    SAMv3DatagramServer getV3DatagramServer(Properties props) throws IOException {
        // TODO we could have multiple servers on different hosts/ports in the future.
        String host = props.getProperty(PROP_DATAGRAM_HOST, DEFAULT_DATAGRAM_HOST);
        int port;
        String portStr = props.getProperty(PROP_DATAGRAM_PORT, DEFAULT_DATAGRAM_PORT);
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            port = DEFAULT_DATAGRAM_PORT_INT;
        }
        synchronized (_v3DGServerLock) {
            if (_v3DGServer == null) {
                _v3DGServer = new SAMv3DatagramServer(this, host, port, props);
                _v3DGServer.start();
            } else {
                if (_v3DGServer.getPort() != port || !_v3DGServer.getHost().equals(host))
                    throw new IOException("Already have SAMv3 DatagramServer with host: " + host + ":" + port);
            }
            return _v3DGServer;
        }
    }

    /**
     * <p>Milliseconds since this bridge was instantiated, minimum 1000 while
     * racing on startup, mirroring Router.getUptime(). The bridge is
     * started by the router app manager during router startup, so this is
     * a close proxy for router uptime.
     *
     * @return the uptime in ms, minimum 1000
     * @since 0.9.71+
     */
    public long getUptime() {
        return Math.max(1000, System.currentTimeMillis() - _started);
    }

    /**
     * <p>Start the bridge.
     * @since 0.9.6
     */
    public synchronized void startup() throws IOException {
        if (_state != INITIALIZED)
            return;
        changeState(STARTING);
        synchronized (_handlers) {
            _handlers.clear();
        }
        loadKeys();
        try {
            openSocket();
        } catch (IOException e) {
            if (_log.shouldError())
                _log.error("Starting the SAM bridge failed on "
                           + (_listenHost == null ? "0.0.0.0" : _listenHost)
                           + ":" + _listenPort, e);
            changeState(START_FAILED, e);
            throw e;
        }
        _handlerPool = new SAMHandlerPool();
        startThread();
        _handlerPool.start();
    }

    /**
     * <p>Stop the bridge, shutting down the handler pool and the handlers and
     * sessions running on it.
     *
     * @since 0.9.6
     */
    public synchronized void shutdown(String[] args) {
        if (_state != RUNNING)
            return;
        changeState(STOPPING);
        acceptConnections = false;
        if (_handlerPool != null)
            _handlerPool.stop();
        stopHandlers();
        if (_runner != null)
            _runner.interrupt();
        else
            changeState(STOPPED);
    }

    /**
     * <p>Report the bridge's position in the ClientApp lifecycle.
     *
     * @return the current ClientAppState
     * @since 0.9.6
     */
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Report the constant service name, without the listen address.
     *
     * @return "SAM", the registration key for this bridge, never null and not
     *         translated
     * @since 0.9.6
     */
    public String getName() {
        return "SAM";
    }

    /**
     * <p>Return the display name.
     * @return the display name
     * @since 0.9.6
     */
    public String getDisplayName() {
        return "SAM " + _listenHost + ':' + _listenPort;
    }

    /**
     * <p>Record a state change with no associated error.
     *
     * @param state the new state of this client app
     * @since 0.9.6
     */
    private void changeState(ClientAppState state) {
        changeState(state, null);
    }

    /**
     * <p>Record the new state and tell the ClientAppManager about it, if there
     * is one.
     *
     * @param state the new state of this client app
     * @param e the error associated with the change, or null if none
     * @since 0.9.6
     */
    private synchronized void changeState(ClientAppState state, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, null, e);
    }

    ////// end ClientApp helpers

    private static class HelpRequestedException extends Exception {
        /** <p>Signals that the client asked for help. */
        private HelpRequestedException() {}
        /** <p>Serial version of the saved state. */
        static final long serialVersionUID = 0x1;
    }

    /**
     * <p>Usage:
     * <pre>
     * SAMBridge [ keyfile [listenHost ] listenPort [ name=val ]* ]
     * </pre>
     * <p>
     * or:
     * <pre>
     * SAMBridge [ name=val ]*
     * </pre>
     * <p>
     * name=val options are passed to the I2CP code to build a session,
     * allowing the bridge to specify an alternate I2CP host and port, tunnel
     * depth, etc.
     *
     * @param args [ keyfile [ listenHost ] listenPort [ name=val ]* ]
     */
    public static void main(String[] args) {
        try {
            Options options = getOptions(args);
            SAMBridge bridge = new SAMBridge(options.host, options.port, options.isSSL, options.opts,
                                             options.keyFile, options.configFile);
            bridge.startThread();
        } catch (RuntimeException e) {
            _logStatic.error("Failed to start SAM Bridge", e);
            usage();
            throw e;
        } catch (Exception e) {
            _logStatic.error("Failed to start SAM Bridge", e);
            usage();
            throw new RuntimeException(e);
        }
    }

    /**
     * <p>Start the listener thread and schedule periodic stale-session sweeps.
     *
     * @since 0.9.6
     */
    private void startThread() {
        I2PAppThread t = new I2PAppThread(this, "SAML" + _listenPort);
        if (Boolean.parseBoolean(System.getProperty("sam.shutdownOnOOM"))) {
            t.addOOMEventThreadListener(new I2PAppThread.OOMEventListener() {
                /**
                 * <p>Log the error and terminate on OutOfMemoryError.
                 */
                public void outOfMemory(OutOfMemoryError err) {
                    _log.error("The SAM bridge listener ran out of memory -> Exiting", err);
                    System.err.println("OOMed, die die die");
                    System.exit(-1);
                }
            });
        }
        t.start();
        _runner = t;
        // Schedule periodic sweeps for zombie SAM sessions (every 5 minutes)
        I2PAppContext.getGlobalContext().simpleTimer2().addEvent(
            new SimpleTimer2.TimedEvent(I2PAppContext.getGlobalContext().simpleTimer2()) {
                /**
                 * <p>Remove stale SAM sessions and reschedule the sweep.
                 */
                @Override
                public void timeReached() {
                    int removed = SAMv3Handler.sSessionsHash.removeStale((long) 10 * 60 * 1000);
                    if (removed > 0 && _log.shouldWarn()) {
                        _log.warn("Removed " + removed + " stale SAM session" + (removed > 1 ? "s" : ""));
                    }
                    schedule((long) 5 * 60 * 1000);
                }
            }, 5 * 60 * 1000);
    }

    /**
     * <p>Parsed command-line options for the SAM bridge.
     *
     * @since 0.9.6
     */
    private static class Options {
        /** <p>Host the bridge listens on. */
        private final String host;
        /** <p>Key file holding the SAM keys. */
        private final String keyFile;
        /** <p>Port the bridge listens on. */
        private final int port;
        /** <p>I2CP options for the sessions. */
        private final Properties opts;
        /** <p>True if the builder wants SSL. */
        private final boolean isSSL;
        /** <p>Config file for the SAM keys. */
        private final File configFile;

        /**
         * <p>Configure with parsed command-line values.
         *
         * @param host hostname to listen on
         * @param port TCP port to listen on
         * @param isSSL true to serve SAM over SSL
         * @param opts parsed name=value bridge options
         * @param keyFile keystore file name for SSL, may be null
         * @param configFile i2p-tunnel-props config file, may be null
         */
        public Options(String host, int port, boolean isSSL, Properties opts, String keyFile, File configFile) {
            this.host = host;
            this.port = port;
            this.opts = opts;
            this.keyFile = keyFile;
            this.isSSL = isSSL;
            this.configFile = configFile;
        }
    }

    /**
     * <p>Usage:
     * <pre>
     * SAMBridge [ keyfile [listenHost ] listenPort [ name=val ]* ]
     * </pre>
     * <p>
     * or:
     * <pre>
     * SAMBridge [ name=val ]*
     * </pre>
     * <p>
     * name=val options are passed to the I2CP code to build a session,
     * allowing the bridge to specify an alternate I2CP host and port, tunnel
     * depth, etc.
     *
     * @param args [ keyfile [ listenHost ] listenPort [ name=val ]* ]
     * @return non-null Options or throws Exception
     * @throws HelpRequestedException on command line problems
     * @throws IllegalArgumentException if specified config file does not exist
     * @throws IOException if specified config file cannot be read, or on SSL keystore problems
     * @since 0.9.6
     */
    private static Options getOptions(String[] args) throws Exception {
        String keyfile = null;
        int port = -1;
        String host = null;
        boolean isSSL = false;
        String cfile = null;
        Getopt g = new Getopt("SAM", args, "hsc:");
        int c;
        while ((c = g.getopt()) != -1) {
          switch (c) {
            case 's':
                isSSL = true;
                break;

            case 'c':
                cfile = g.getOptarg();
                break;

            case 'h':
            case '?':
            case ':':
            default:
                throw new HelpRequestedException();
          } // switch
        } // while

        int startArgs = g.getOptind();
        // possible args before ones containing '=';
        // (none)
        // key port
        // key host port
        int startOpts;
        for (startOpts = startArgs; startOpts < args.length; startOpts++) {
            if (args[startOpts].contains("="))
                break;
        }
        int numArgs = startOpts - startArgs;
        switch (numArgs) {
            case 0:
                break;

            case 2:
                keyfile = args[startArgs];
                try {
                    port = Integer.parseInt(args[startArgs + 1]);
                } catch (NumberFormatException nfe) {
                    throw new HelpRequestedException();
                }
                break;

            case 3:
                keyfile = args[startArgs];
                host = args[startArgs + 1];
                try {
                    port = Integer.parseInt(args[startArgs + 2]);
                } catch (NumberFormatException nfe) {
                    throw new HelpRequestedException();
                }
                break;

            default:
                throw new HelpRequestedException();
        }

        String scfile = cfile != null ? cfile : DEFAULT_SAM_CONFIGFILE;
        File file = new File(scfile);
        if (!file.isAbsolute())
            file = new File(I2PAppContext.getGlobalContext().getConfigDir(), scfile);

        Properties opts = new Properties();
        if (file.exists()) {
            DataHelper.loadProps(opts, file);
        } else if (cfile != null) {
            // only throw if specified on command line
            throw new IllegalArgumentException("Config file not found: " + file);
        }
        // command line trumps config file trumps defaults
        if (host == null)
            host = opts.getProperty(PROP_TCP_HOST, DEFAULT_TCP_HOST);
        if (port < 0) {
            try {
                port = Integer.parseInt(opts.getProperty(PROP_TCP_PORT, DEFAULT_TCP_PORT));
            } catch (NumberFormatException nfe) {
                throw new HelpRequestedException();
            }
        }
        if (keyfile == null)
            keyfile = opts.getProperty(PROP_SAM_KEYFILE, DEFAULT_SAM_KEYFILE);
        if (!isSSL)
            isSSL = Boolean.parseBoolean(opts.getProperty(PROP_SAM_SSL));
        if (isSSL) {
            // must do this before we add command line opts since we may be writing them back out
            boolean shouldSave = SSLUtil.verifyKeyStore(opts);
            if (shouldSave)
                DataHelper.storeProps(opts, file);
        }

        int remaining = args.length - startOpts;
        if (remaining > 0) {
            parseOptions(args, startOpts, opts);
        }
        return new Options(host, port, isSSL, opts, keyfile, file);
    }

    /**
     * <p>Parse key=value options starting at startArgs.
     *
     * @param args the command line arguments to parse
     * @param startArgs index of the first option to parse
     * @param props out parameter, any options found are added
     * @throws HelpRequestedException on any item not of the form key=value.
     */
    private static void parseOptions(String[] args, int startArgs, Properties props) throws HelpRequestedException {
        for (int i = startArgs; i < args.length; i++) {
            int eq = args[i].indexOf('=');
            if (eq <= 0)
                throw new HelpRequestedException();
            if (eq >= args[i].length() - 1)
                throw new HelpRequestedException();
            String key = args[i].substring(0, eq);
            String val = args[i].substring(eq + 1);
            key = key.trim();
            val = val.trim();
            if ((!key.isEmpty()) && (!val.isEmpty()))
                props.setProperty(key, val);
            else
                throw new HelpRequestedException();
        }
    }

    /** <p>Prints the command line usage text. */
    private static void usage() {
        System.err.println("Usage: SAMBridge [-s] [-c sam.config] [keyfile [listenHost] listenPortNum[ name=val]*]\n" +
                           "or:\n" +
                           "       SAMBridge [ name=val ]*\n" +
                           " -s: Use SSL\n" +
                           " -c sam.config: Specify config file\n" +
                           " keyfile: location to persist private keys (default sam.keys)\n" +
                           " listenHost: interface to listen on (0.0.0.0 for all interfaces)\n" +
                           " listenPort: port to listen for SAM connections on (default 7656)\n" +
                           " name=val: options to pass when connecting via I2CP, such as \n" +
                           "           i2cp.host=localhost and i2cp.port=7654\n" +
                           "\n" +
                           "Host and ports of the SAM bridge can be specified with the alternate\n" +
                            "form by specifying options " + SAMBridge.PROP_TCP_HOST + " and/or " +
                           SAMBridge.PROP_TCP_PORT +
                           "\n" +
                           "Options " + SAMBridge.PROP_DATAGRAM_HOST + " and " + SAMBridge.PROP_DATAGRAM_PORT +
                           " specify the listening ip\n" +
                           "range and the port of SAM datagram server. This server is\n" +
                           "only launched after a client creates the first SAM datagram\n" +
                           "or raw session, after a handshake with SAM version >= 3.0.\n" +
                           "\n" +
                           "The option loglevel=[DEBUG|WARN|ERROR|CRIT] can be used\n" +
                           "for tuning the log verbosity.");
    }

    /**
     * <p>Accept incoming SAM connections and dispatch to handlers.
     */
    public void run() {
        if (serverSocket == null)
            return;
        changeState(RUNNING);
        if (_mgr != null)
            _mgr.register(this);
        I2PAppContext.getGlobalContext().portMapper().register(_useSSL ? PortMapper.SVC_SAM_SSL : PortMapper.SVC_SAM,
                                                               _listenHost != null ? _listenHost : "127.0.0.1",
                                                               _listenPort);
        try {
            while (acceptConnections) {
                SocketChannel s = serverSocket.accept();

                /** <p>Handles initial SAM hello messages. */
                class HelloHandler implements Runnable, Handler {
                    /** <p>Incoming SAM socket channel. */
                    private final SocketChannel s;
                    /** <p>SAMBridge instance for this handler. */
                    private final SAMBridge parent;

                    HelloHandler(SocketChannel s, SAMBridge parent) {
                        this.s = s;
                        this.parent = parent;
                    }

                    /**
                     * <p>Process a single SAM handshake and dispatch to the appropriate handler.
                     */
                    public void run() {
                        parent.register(this);
                        try {
                            SAMHandler handler = SAMHandlerFactory.createSAMHandler(s, i2cpProps, parent);
                            if (handler == null) {
                                if (_log.shouldWarn())
                                    _log.warn("Rejected a SAM connection -> No handler could be created");
                                try {
                                    s.close();
                                } catch (IOException e) { /* ignored */ }
                                return;
                            }
                            if (handler instanceof SAMv3Handler) {
                                // v3 handlers use the shared NIO pool
                                SAMHandlerPool pool = parent.getHandlerPool();
                                if (pool != null) {
                                    pool.register((SAMv3Handler) handler);
                                } else {
                                    if (_log.shouldError())
                                        _log.error("Rejected a SAM connection -> No handler pool is available");
                                    try { s.close(); } catch (IOException ioe) { /* ignored */ }
                                }
                            } else {
                                // v1/v2 handlers get their own thread
                                handler.startHandling();
                            }
                        } catch (SAMException e) {
                            if (_log.shouldError())
                                _log.error("Creating the SAM handler failed", e);
                            String reply = "HELLO REPLY RESULT=I2P_ERROR MESSAGE=\"" + e.getMessage() + "\"\n";
                            SAMHandler.writeString(reply, s);
                            try { s.close(); } catch (IOException ioe) { /* ignored */ }
                        } catch (Exception ee) {
                            try { s.close(); } catch (IOException ioe) { /* ignored */ }
                            _log.log(Log.CRIT, "Handling a SAM connection failed unexpectedly", ee);
                        } finally {
                            parent.unregister(this);
                        }
                    }

                    /**
                     * <p>Close the handler socket.
                     * @since 0.9.20
                     */
                    public void stopHandling() {
                        try { s.close(); } catch (IOException ioe) { /* ignored */ }
                    }
                }
                /** <p>I2P app thread. */
                new I2PAppThread(new HelloHandler(s,this), "SAMHelloHdl").start();
            }
            changeState(STOPPING);
        } catch (Exception e) {
            if (acceptConnections)
                _log.error("Listening for SAM connections failed", e);
            else
                e = null;
            changeState(STOPPING, e);
        } finally {
            try {
                if (_log.shouldDebug())
                    _log.debug("Shutting down the SAM bridge -> Closing the server socket");
                if (serverSocket != null)
                    serverSocket.close();
            } catch (IOException e) { /* ignored */ }
            I2PAppContext.getGlobalContext().portMapper().unregister(_useSSL ? PortMapper.SVC_SAM_SSL : PortMapper.SVC_SAM);
            stopHandlers();
            changeState(STOPPED);
        }
    }

    /**
     * <p>Save the current configuration to disk.
     *
     * @throws IOException if the config file cannot be written
     * @since 0.9.24
     */
    public void saveConfig() throws IOException {
        DataHelper.storeProps(i2cpProps, _configFile);
    }

    /**
     * <p>Render the session table and handler summary as HTML.
     * Called by the router console debug page.
     *
     * @param out non-null
     * @throws IOException if the writer fails
     * @since 0.9.70+
     */
    public void renderSessionTableHTML(Writer out) throws IOException {
        Map<String, SessionRecord> sessions = SAMv3Handler.sSessionsHash.getAllEntries();
        if (sessions.isEmpty()) {
            out.write("<p id=noSAMsessions class=infohelp><i>No SAM sessions</i></p>\n");
            return;
        }
        List<String[]> rows = new ArrayList<String[]>(sessions.size());
        for (Map.Entry<String, SessionRecord> entry : sessions.entrySet()) {
            String nick = entry.getKey();
            SessionRecord rec = entry.getValue();
            SAMv3Handler handler = rec.getHandler();
            String dest = rec.getDest();
            String ip = handler != null ? handler.getClientIP() : "?";
            String style;
            if (handler != null) {
                Session sess = handler.getSession();
                if (sess instanceof MasterSession)
                    style = "MASTER";
                else if (sess instanceof SAMv3StreamSession)
                    style = "STREAM";
                else if (sess instanceof SAMv3RawSession)
                    style = "RAW";
                else if (sess instanceof SAMv3DatagramSession)
                    style = "DGRAM";
                else
                    style = "?";
            } else {
                style = "?";
            }
            String state;
            if (handler == null) {
                state = "orphan";
            } else if (handler.streamForwardingSocket) {
                state = "forwarding";
            } else if (handler.stolenSocket) {
                state = "stolen";
            } else if (handler.getSession() != null) {
                state = "control";
            } else {
                state = "idle";
            }
            String lastAccessStr = DataHelper.formatTime(rec.getLastAccessed());
            rows.add(new String[] {nick, style, dest, ip, state, lastAccessStr});
        }
        out.write(buildSessionTable(rows));
        out.write('\n');
    }

    /**
     * <p>Build the session table from rows of
     * {nickname, style, destination, handler IP, state, last accessed}.
     * The state cell carries a colored dot so the table reads at a glance.
     * Package-visible for testing.
     *
     * @param rows one entry per session
     * @return the table html, never null
     * @since 0.9.71+
     */
    static String buildSessionTable(List<String[]> rows) {
        StringBuilder buf = new StringBuilder(rows.size() * 128 + 128);
        buf.append("<table id=samsessions><thead><tr><th>Nickname</th>")
           .append("<th>Style</th><th>Destination</th><th>Handler IP</th>")
           .append("<th>State</th><th>Last Accessed</th></tr></thead>\n<tbody>\n");
        for (String[] r : rows) {
            buf.append("<tr><td><span>").append(DataHelper.escapeHTML(r[0]))
               .append("</span></td><td><span>").append(r[1])
               .append("</span></td><td><span>").append(DataHelper.escapeHTML(r[2]))
               .append("</span></td><td><span>").append(DataHelper.escapeHTML(r[3]))
               .append("</span></td><td><span class=\"appdot ")
               .append(stateDotClass(r[4])).append("\"></span>").append(r[4])
               .append("</td><td><span>").append(DataHelper.escapeHTML(r[5]))
               .append("</span></td></tr>\n");
        }
        buf.append("</tbody>\n</table>");
        return buf.toString();
    }

    /**
     * <p>Dot color for a session state: control is a live session, forwarding
     * and stolen are data paths, idle has no session yet, orphan lost its
     * handler.
     *
     * @param state one of control, forwarding, stolen, idle, orphan
     * @return the css modifier class, empty for the grey default
     */
    static String stateDotClass(String state) {
        if ("control".equals(state)) {return "green";}
        if ("forwarding".equals(state) || "stolen".equals(state)) {return "blue";}
        if ("orphan".equals(state)) {return "red";}
        return "";
    }

    /**
     * <p>Returns the interactive Secure Session manager which requires SAM
     * applications to seek "approval" for their initial connections from the user
     * before they can start the session.
     *
     * @return the secure session interface, or null if not configured
     * @since 1.8.0
     */
    public SAMSecureSessionInterface secureSession() {
        if (_secureSession == null) {
            if (_log.shouldLog(Log.DEBUG))
                _log.debug("No secure session configured for the bridge -> Using default I2CP auth");
            boolean attemptauth = Boolean.parseBoolean(i2cpProps.getProperty(SAMBridge.PROP_AUTH));
            if (attemptauth) {
                if (_log.shouldLog(Log.DEBUG))
                    _log.debug("Authentication enabled for the bridge -> Creating a secure session");
                return new SAMSecureSession();
            }
        }
        return _secureSession;
    }
}
