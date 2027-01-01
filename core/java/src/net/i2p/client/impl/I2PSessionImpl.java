package net.i2p.client.impl;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionListener;
import net.i2p.client.LookupCallback;
import net.i2p.client.LookupResult;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Base32;
import net.i2p.data.BlindData;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.PrivateKey;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.client.TunnelStatusListener;
import net.i2p.data.i2cp.BlindingInfoMessage;
import net.i2p.data.i2cp.DestLookupMessage;
import net.i2p.data.i2cp.DestReplyMessage;
import net.i2p.data.i2cp.DestroySessionMessage;
import net.i2p.data.i2cp.GetBandwidthLimitsMessage;
import net.i2p.data.i2cp.GetDateMessage;
import net.i2p.data.i2cp.HostLookupMessage;
import net.i2p.data.i2cp.HostReplyMessage;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageReader;
import net.i2p.data.i2cp.MessagePayloadMessage;
import net.i2p.data.i2cp.RequestLeaseSetMessage;
import net.i2p.data.i2cp.RequestVariableLeaseSetMessage;
import net.i2p.data.i2cp.SessionId;
import net.i2p.data.i2cp.SessionStatusMessage;
import net.i2p.internal.I2CPMessageQueue;
import net.i2p.internal.InternalClientManager;
import net.i2p.internal.QueuedI2CPMessageReader;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>Implementation of an I2P session running over TCP.  This class is NOT thread safe -
 * only one thread should send messages at any given time
 * <p>
 * Public only for {@link #clearCache()}.
 * Except for methods defined in {@link I2PSession} and I2CPMessageEventListener,
 * not maintained as a public API, not for external use.
 * Use I2PClientFactory to get an I2PClient and then createSession().
 *
 */
@SuppressWarnings("PMD.CloseResource")
public abstract class I2PSessionImpl implements I2PSession, I2CPMessageReader.I2CPMessageEventListener {
    /** <p>Logger for this session. */
    protected final Log _log;
    /** <p>Our destination. */
    private final Destination _myDestination;
    /** <p>Private key for decryption. */
    private PrivateKey _privateKey;
    /** <p>Private key for signing. */
    private SigningPrivateKey _signingPrivateKey;
    /** <p>Configuration options. */
    private final Properties _options;
    /** <p>This session's ID. */
    private volatile SessionId _sessionId;
    /** <p>Currently granted lease set, or null. */
    protected volatile LeaseSet _leaseSet;
    /** <p>When the offline lease set expires. */
    private long _offlineExpiration;
    /** <p>Signature for the offline lease set. */
    private Signature _offlineSignature;
    /** <p>Transient signing public key for offline signatures. */
    protected SigningPublicKey _transientSigningPublicKey;
    /** <p>When the lease set was last signed for LS2. */
    private AtomicLong _lastLS2SignTime;

    /** <p>The registered subsessions. */
    private final List<SubSession> _subsessions;
    /** <p>The established subsessions by id. */
    private final ConcurrentHashMap<SessionId, SubSession> _subsessionMap;
    /** <p>Lock guarding the subsession lists. */
    private final Object _subsessionLock = new Object();
    /** <p>Router version that first supported subsessions. */
    private static final String MIN_SUBSESSION_VERSION = "0.9.21";
    /** <p>Whether the router supports subsessions. */
    private volatile boolean _routerSupportsSubsessions;

    /** <p>Hostname of router - will be null if in RouterContext. */
    protected final String _hostname;
    /** <p>Port number of router - will be 0 if in RouterContext. */
    protected final int _portNum;
    /** <p>Socket for communication. */
    protected volatile Socket _socket;
    /** <p>Reader that always searches for messages. */
    protected volatile I2CPMessageReader _reader;
    /** <p>Writer message queue. */
    protected volatile ClientWriterRunner _writer;

    /**
     * <p>Used for internal connections to the router.
     * If this is set, _socket and _writer will be null.
     *
     * @since 0.8.3
     */
    protected I2CPMessageQueue _queue;

    /** <p>Where session events are sent. */
    protected volatile I2PSessionListener _sessionListener;

    /** <p>Class that generates new messages. */
    protected final I2CPMessageProducer _producer;
    /** <p>Map of Long--&gt; MessagePayloadMessage. */
    protected Map<Long, MessagePayloadMessage> _availableMessages;

    /** <p>Hashes of lookups we are waiting for. */
    protected final LinkedBlockingQueue<LookupWaiter> _pendingLookups = new LinkedBlockingQueue<>();
    /** <p>Counter handing out lookup ids. */
    private final AtomicInteger _lookupID = new AtomicInteger();
    /** <p>Lock for bandwidth limit updates. */
    protected final Object _bwReceivedLock = new Object();
    /** <p>Current bandwidth limits. */
    protected volatile int[] _bwLimits;
    /** <p>The router's version string. */
    private volatile String _routerVersion;
    /** <p>Short hash of the local destination. */
    private volatile String _shortHash;

    /** <p>Handler map for I2CP message types. */
    protected final I2PClientMessageHandlerMap _handlerMap;

    /** <p>App context, kept separate so we can get rid of singletons. */
    protected final I2PAppContext _context;

    /** <p>Monitor for waiting until a lease set has been granted. */
    protected final Object _leaseSetWait = new Object();

    /** <p>The message describing the last session error. */
    private String _errorMessage;
    /** <p>Why the session failed, if it did. */
    private Throwable _errorCause;

    /**
     * <p>Session state enumeration.
     *
     * @since 0.9.8
     */
    protected enum State {
        /**
         * <p>Not yet connected.
         * @since 0.9.20
         */
        INIT,
        /** <p>Connection in progress. */
        OPENING,
        /**
         * <p>Date received from router.
         * @since 0.9.11
         */
        GOTDATE,
        /** <p>Session is open. */
        OPEN,
        /** <p>Session is closing. */
        CLOSING,
        /** <p>Session is closed. */
        CLOSED
    }

    /** <p>States counted as closed. */
    private static final Set<State> STATES_CLOSED = EnumSet.of(State.INIT, State.CLOSED);
    /** <p>States counted as opening. */
    private static final Set<State> STATES_OPENING = EnumSet.of(State.INIT, State.OPENING);
    /** <p>States counted as closed or opening. */
    private static final Set<State> STATES_CLOSED_OR_OPENING = EnumSet.of(State.INIT, State.CLOSED, State.OPENING);
    /** <p>States counted as closed or closing. */
    private static final Set<State> STATES_CLOSED_OR_CLOSING = EnumSet.of(State.INIT, State.CLOSED, State.CLOSING);
    /** <p>Current session state. */
    protected State _state = State.INIT;
    /** <p>Lock for state transitions. */
    protected final Object _stateLock = new Object();

    /**
     * <p>Thread that we tell when new messages are available, who then tells us
     * to fetch them.  The point of this is so that the fetch doesn't block the
     * reading of other messages (in turn, potentially leading to deadlock).
     */
    protected AvailabilityNotifier _availabilityNotifier;

    /** <p>When the session last sent or received. */
    private AtomicLong _lastActivity;
    /** <p>Whether the session is in reduced functionality mode. */
    private volatile boolean _isReduced;
    /** <p>Whether fast receive was requested. */
    private final boolean _fastReceive;
    /**
     * <p>Milliseconds a send waits for room in the write queue when it is full.
     * The wait is a park, and a caller that holds a lock across the send is
     * blocked for the whole of it, so the bound is settable rather than fixed.
     *
     * @since 0.9.72+
     */
    private final long _sendQueueTimeout;
    /** <p>Whether the router supports fast receive. */
    private volatile boolean _routerSupportsFastReceive;
    /** <p>Whether the router supports host lookups. */
    private volatile boolean _routerSupportsHostLookup;
    /** <p>Whether the router supports LS2. */
    private volatile boolean _routerSupportsLS2;
    /** <p>Whether the router returns blinding info. */
    private volatile boolean _routerSupportsBlindingInfo;

    /** <p>Listeners for tunnel status changes (tunnel failures and removals). */
    protected final Set<TunnelStatusListener> _tunnelStatusListeners = new CopyOnWriteArraySet<>();

    /** <p>Maximum size of the lookup cache. */
    protected static final int CACHE_MAX_SIZE = SystemVersion.isSlow() ? 64 : 256;
    /**
     * <p>Cache of Destination lookups, keyed by a Hash or a String.
     * <p>
     * Since 0.9.11 the key may be a String as well as a Hash.
     *
     * @since 0.8.9
     */
    private static final Map<Object, Destination> _lookupCache = new LHMCache<>(CACHE_MAX_SIZE);
    /** <p>Router version that first supported host lookups. */
    private static final String MIN_HOST_LOOKUP_VERSION = "0.9.11";
    /** <p>Cached failure result for lookups. */
    private static final LookupResult LOOKUP_FAILURE = new LkupResult(LookupResult.RESULT_FAILURE, null);

    /**
     * <p>Use Unix domain socket (or similar) to connect to a router.
     *
     * @since 0.9.14
     */
    protected static final String PROP_DOMAIN_SOCKET = "i2cp.domainSocket";
    /**
     * <p>Milliseconds a send waits for room in the write queue when it is full,
     * before the send fails. A caller that holds a lock across the send blocks
     * everyone waiting on that lock for the whole of the wait, so the bound has
     * to be settable. 0 fails at once when the queue is full.
     *
     * @since 0.9.72+
     */
    protected static final String PROP_SEND_QUEUE_TIMEOUT = "i2cp.sendQueueTimeout";
    /** <p>Usage quota checks run every 1 minute. */
    private static final long VERIFY_USAGE_TIME = (long) 60*1000;
    /** <p>The default wait for send capacity is 10 seconds. */
    private static final long DEFAULT_SEND_WAIT = (long) 10*1000;
    /** <p>Router version that first supported fast receive. */
    private static final String MIN_FAST_VERSION = "0.9.30";
    /** <p>Router version that first supported LS2. */
    private static final String MIN_LS2_VERSION = "0.9.38";
    /** <p>Router version that first returned blinding info. */
    private static final String MIN_BLINDINFO_VERSION = "0.9.43";

    /**
     * <p>Update the router version and related feature support flags.
     *
     * @param routerVersion as rcvd in the SetDateMessage, may be null for very old routers
     */
    void dateUpdated(String routerVersion) {
        _routerVersion = routerVersion;
        boolean isrc = _context.isRouterContext();
        _routerSupportsFastReceive = isrc || (routerVersion != null && !routerVersion.isEmpty() &&
                                     VersionComparator.comp(routerVersion, MIN_FAST_VERSION) >= 0);
        _routerSupportsHostLookup = isrc || (routerVersion != null && !routerVersion.isEmpty() &&
                                    VersionComparator.comp(routerVersion, MIN_HOST_LOOKUP_VERSION) >= 0);
        _routerSupportsSubsessions = isrc || (routerVersion != null && !routerVersion.isEmpty() &&
                                     VersionComparator.comp(routerVersion, MIN_SUBSESSION_VERSION) >= 0);
        _routerSupportsLS2 = isrc || (routerVersion != null && !routerVersion.isEmpty() &&
                                     VersionComparator.comp(routerVersion, MIN_LS2_VERSION) >= 0);
        _routerSupportsBlindingInfo = isrc || (routerVersion != null && !routerVersion.isEmpty() &&
                                      VersionComparator.comp(routerVersion, MIN_BLINDINFO_VERSION) >= 0);
        synchronized (_stateLock) {
            if (_state == State.OPENING) {changeState(State.GOTDATE);}
        }
    }

    /** <p>Default I2CP listen port. */
    public static final int LISTEN_PORT = I2PClient.DEFAULT_LISTEN_PORT;

    /** <p>Receive buffer size. */
    private static final int BUF_SIZE = SystemVersion.isSlow() ? 32*1024 : 128*1024;
    /** <p>Dummy session ID for messages before a real session is established. */
    static final SessionId DUMMY_SESSION = new SessionId(65535);

    /**
     * <p>For extension by SimpleSession (no dest).
     *
     * @param context the I2P app context
     * @param options session configuration options
     * @param handlerMap the I2CP message handler map
     */
    protected I2PSessionImpl(I2PAppContext context, Properties options, I2PClientMessageHandlerMap handlerMap) {
        this(context, options, handlerMap, null, false);
    }

    /**
     * <p>For extension by SubSession via {@link I2PSessionMuxedImpl} and I2PSessionImpl2.
     *
     * @param primary the muxed session sharing this session's context, handlers and producer
     * @param destKeyStream stream containing the private key data,
     * format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param options set of options to configure the router with, if null will use System properties
     * @throws I2PSessionException if the destination key stream cannot be read
     * or is not in the expected format
     * @since 0.9.21
     */
    protected I2PSessionImpl(I2PSessionImpl primary, InputStream destKeyStream, Properties options) throws I2PSessionException {
        this(primary.getContext(), options, primary.getHandlerMap(), primary.getProducer(), true);
        _availabilityNotifier = new AvailabilityNotifier();
        try {readDestination(destKeyStream);}
        catch (DataFormatException dfe) {throw new I2PSessionException("Error reading the destination key stream", dfe);}
        catch (IOException ioe) {throw new I2PSessionException("Error reading the destination key stream", ioe);}
    }

    /**
     * <p>Basic setup of the session's final fields.
     *
     * @param context the app context
     * @param options the session options
     * @param handlerMap the map of the message handlers
     * @param producer the I2CP message producer
     * @param hasDest true if a destination was supplied
     * @since 0.9.7
     */
    private I2PSessionImpl(I2PAppContext context, Properties options,
                           I2PClientMessageHandlerMap handlerMap,
                           I2CPMessageProducer producer,
                           boolean hasDest) {
        _context = context;
        _handlerMap = handlerMap;
        _log = context.logManager().getLog(getClass());
        _subsessions = new CopyOnWriteArrayList<>();
        _subsessionMap = new ConcurrentHashMap<>(4);
        if (options == null) {options = (Properties) System.getProperties().clone();}
        _options = loadConfig(options);
        _hostname = getHost();
        _portNum = getPort();
        _fastReceive = Boolean.parseBoolean(_options.getProperty(I2PClient.PROP_FAST_RECEIVE));
        _sendQueueTimeout = getSendQueueTimeout(_options.getProperty(PROP_SEND_QUEUE_TIMEOUT),
                                                _context.getProperty(PROP_SEND_QUEUE_TIMEOUT));
        if (hasDest) {
            _producer = producer;
            _availableMessages = new ConcurrentHashMap<>();
            _myDestination = new Destination();
            _privateKey = new PrivateKey();
            _signingPrivateKey = new SigningPrivateKey();
        } else {
            _producer = null;
            _availableMessages = null;
            _myDestination = null;
            _privateKey = null;
            _signingPrivateKey = null;
        }
        boolean isrc = _context.isRouterContext();
        _routerSupportsFastReceive = isrc;
        _routerSupportsHostLookup = isrc;
        _routerSupportsSubsessions = isrc;
        _routerSupportsLS2 = isrc;
        _lastLS2SignTime = new AtomicLong(0);
        _lastActivity = new AtomicLong(0);
    }

    /**
     * <p>Create a new session, reading the Destination, PrivateKey, and SigningPrivateKey
     * from the destKeyStream, and using the specified options to connect to the router
     * <p>
     * As of 0.9.19, defaults in options are honored.
     * <p>
     * This does NOT validate consistency of the destKeyStream,
     * e.g. pubkey/privkey match or valid offline sig. The router does that.
     *
     * @param context the I2P app context
     * @param destKeyStream stream containing the private key data,
     *                      format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param options set of options to configure the router with, if null will use System properties
     * @throws I2PSessionException if there is a problem loading the private keys
     */
    public I2PSessionImpl(I2PAppContext context, InputStream destKeyStream, Properties options) throws I2PSessionException {
        this(context, options, new I2PClientMessageHandlerMap(context), new I2CPMessageProducer(context), true);
        _availabilityNotifier = new AvailabilityNotifier();
        try {readDestination(destKeyStream);}
        catch (DataFormatException dfe) {throw new I2PSessionException("Error reading the destination key stream", dfe);}
        catch (IOException ioe) {throw new I2PSessionException("Error reading the destination key stream", ioe);}
    }

    /**
     * <p>Router must be connected or was connected... for now.
     *
     * @param privateKeyStream null for transient, if non-null must have same encryption keys as primary session
     * @param opts subsession options if any, may be null
     * @return a new subsession, non-null
     * @since 0.9.21
     *
     */
    @Override
    public I2PSession addSubsession(InputStream privateKeyStream, Properties opts) throws I2PSessionException {
        if (!_routerSupportsSubsessions) {throw new I2PSessionException("Router does not support sub-sessions");}
        SubSession sub;
        synchronized (_subsessionLock) {
            if (_subsessions.size() > _subsessionMap.size()) {
                throw new I2PSessionException("Sub-session request already pending");
            }
            sub = new SubSession(this, privateKeyStream, opts);
            for (SubSession ss : _subsessions) {
                if (ss.getPrivateKey().equals(sub.getPrivateKey())) {
                    throw new I2PSessionException("Duplicate sub-session");
                }
            }
            _subsessions.add(sub);
        }

        synchronized (_stateLock) {
            if (_state == State.OPEN) {_producer.connect(sub);} // else will be called in connect()
        }
        return sub;
    }

    /**
     * <p>No-op, this session has no subsessions.
     *
     * @since 0.9.21
     */
    @Override
    public void removeSubsession(I2PSession session) {
        if (!(session instanceof SubSession)) {return;}
        synchronized (_subsessionLock) {
            _subsessions.remove(session);
            SessionId id = ((SubSession) session).getSessionId();
            if (id != null) {_subsessionMap.remove(id);}
            // tell the subsession
            try {session.destroySession();} // doesn't really throw
            catch (I2PSessionException ise) { /* ignored */ }
        }
        Destination d = session.getMyDestination();
        if (d != null) {_context.keyRing().remove(d.calculateHash());}
    }

    /**
     * <p>List of subsessions, non-null, does not include the primary session.
     * @return the subsessions, in registration order
     * @since 0.9.21
     */
    @Override
    public List<I2PSession> getSubsessions() {
        synchronized (_subsessionLock) {return new ArrayList<>(_subsessions);}
    }

    /**
     * <p>Parse the config for anything we know about.
     * Also fill in the authorization properties if missing.
     *
     * @param opts the caller-supplied session options, copied and augmented
     * @return the configuration properties
     */
    private final Properties loadConfig(Properties opts) {
        Properties options = new Properties();
        options.putAll(filter(opts));

        // auto-add auth if required, not set in the options, and we are not in the same JVM
        if ((!_context.isRouterContext()) && _context.getBooleanProperty("i2cp.auth") &&
            ((!opts.containsKey(I2PClient.PROP_USER)) || (!opts.containsKey(I2PClient.PROP_PW)))) {
            String configUser = _context.getProperty(I2PClient.PROP_USER);
            String configPW = _context.getProperty(I2PClient.PROP_PW);
            if (configUser != null && configPW != null) {
                options.setProperty(I2PClient.PROP_USER, configUser);
                options.setProperty(I2PClient.PROP_PW, configPW);
            }
        }
        if (options.getProperty(I2PClient.PROP_FAST_RECEIVE) == null) {options.setProperty(I2PClient.PROP_FAST_RECEIVE, "true");}
        if (options.getProperty(I2PClient.PROP_RELIABILITY) == null) {options.setProperty(I2PClient.PROP_RELIABILITY, "none");}
        return options;
    }

    /**
     * <p>Minutes to wait for the first lease set during connect, from the session options if
     * set there, else from the router options, else the 1 hour default.
     *
     * @return minutes, at least 1
     * @since 0.9.71+
     */
    private int getTunnelBuildTimeout() {
        return getTunnelBuildTimeout(_options.getProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT),
                                     _context.getProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT));
    }

    /**
     * <p>Parse the tunnel build timeout, shared with the instance method and tests.
     * Invalid or non-positive values fall back to the 1 hour default.
     *
     * @param sessionValue per-session option value, or null
     * @param contextValue router option value, or null
     * @return minutes, at least 1
     * @since 0.9.71+
     */
    static int getTunnelBuildTimeout(String sessionValue, String contextValue) {
        String value = sessionValue != null ? sessionValue : contextValue;
        if (value != null) {
            try {
                int minutes = Integer.parseInt(value.trim());
                if (minutes > 0) {
                    return minutes;
                }
            } catch (NumberFormatException nfe) {
                /* unparseable or non-positive value; use the 60 minute default */
            }
        }
        return 60;
    }

    /**
     * <p>Milliseconds a send waits for room in the write queue when it is full,
     * from the session options if set there, else the client context, else the
     * 10 second default. The wait is a park, and a caller that holds a lock
     * across the send is blocked for the whole of it, so the bound is settable.
     *
     * @param sessionValue the session option, may be null
     * @param contextValue the client context value, may be null
     * @return ms to wait, 0 to fail at once when the queue is full; unparseable
     *         or negative values fall back to the 10 second default
     * @since 0.9.72+
     */
    static long getSendQueueTimeout(String sessionValue, String contextValue) {
        String value = sessionValue != null ? sessionValue : contextValue;
        if (value != null) {
            try {
                long ms = Long.parseLong(value.trim());
                if (ms >= 0) {
                    return ms;
                }
            } catch (NumberFormatException nfe) {
                /* unparseable value; use the 10 second default */
            }
        }
        return DEFAULT_SEND_WAIT;
    }

    /**
     * <p>I2CP host from the config.
     *
     * @return configured host name, or a placeholder for logging if not applicable
     * @since 0.9.7 was in {@link #loadConfig(Properties)}
     */
    private String getHost() {
        if (_context.isRouterContext()) {return "[Internal connection]";} // just for logging
        else if (SystemVersion.isAndroid() && Boolean.parseBoolean(_options.getProperty(PROP_DOMAIN_SOCKET))) {
            return "[DomainSocket connection]"; // just for logging
        }
        return _options.getProperty(I2PClient.PROP_TCP_HOST, "127.0.0.1");
    }

    /**
     * <p>I2CP port from the config.
     *
     * @return configured port, 0 if not applicable, or {@link #LISTEN_PORT} if unparseable
     * @since 0.9.7 was in loadConfig()
     */
    private int getPort() {
        if (_context.isRouterContext() || (SystemVersion.isAndroid() &&
            Boolean.parseBoolean(_options.getProperty(PROP_DOMAIN_SOCKET)))) {
            return 0; // just for logging
        }
        String portNum = _options.getProperty(I2PClient.PROP_TCP_PORT, LISTEN_PORT + "");
        try {return Integer.parseInt(portNum);}
        catch (NumberFormatException nfe) {
            if (_log.shouldWarn()) {
                _log.warn(getPrefix() + "Parsing configured I2CP port failed -> Using default" +
                          "\n* Port: " + portNum + " * Default: " + LISTEN_PORT +
                          Log.errorWords(nfe));
            }
            return LISTEN_PORT;
        }
    }

    /**
     * <p>Save some memory, don't pass along the pointless properties.
     * As of 0.9.19, defaults from options will be promoted to real values in rv.
     *
     * @param options the properties to filter, system and disallowed streaming
     *                keys are dropped
     * @return a new Properties without defaults
     */
    private Properties filter(Properties options) {
        Properties rv = new Properties();
        for (String key : options.stringPropertyNames()) {
            if (key.startsWith("java.") ||
                key.startsWith("javax.") ||
                (key.startsWith("i2p.streaming.") && !isAllowedStreamingProperty(key)) ||
                key.startsWith("user.") ||
                key.startsWith("os.") ||
                key.startsWith("sun.") ||
                key.startsWith("awt.") ||
                key.startsWith("file.") ||
                key.equals("line.separator") ||
                key.equals("path.separator") ||
                key.equals("prng.buffers") ||
                key.equals("router.trustedUpdateKeys") ||
                key.startsWith("router.update") ||
                key.startsWith("routerconsole.") ||
                key.startsWith("time.") ||
                key.startsWith("stat.") ||
                key.startsWith("gnu.") ||  // gnu JVM
                key.startsWith("net.i2p.router.web.") ||  // console nonces
                key.equals("loggerFilenameOverride") ||
                key.equals("router.version") ||
                key.equals("i2p.dir.base") ||
                key.equals("i2p.reseedURL") ||  // long
                key.startsWith("networkaddress.cache.") ||
                key.startsWith("http.") ||
                key.startsWith("jetty.") ||
                key.startsWith("org.mortbay.") ||
                key.startsWith("wrapper.")) {
                if (_log.shouldDebug()) {_log.debug("Skipping property: " + key);}
                continue;
            }
            String val = options.getProperty(key);
            rv.setProperty(key, val);
        }
        return rv;
    }

    /**
     * <p>Check if a streaming property should be allowed through the filter.
     * These are known-good streaming options that should be passed to the router.
     *
     * @param key the property key
     * @return true if the property should be allowed
     */
    private boolean isAllowedStreamingProperty(String key) {
        return key.equals("i2p.streaming.profile") ||
               key.equals("i2p.streaming.connectDelay") ||
               key.equals("i2p.streaming.readTimeout") ||
               key.equals("i2p.streaming.inactivityTimeout") ||
               key.equals("i2p.streaming.answerPings") ||
               key.equals("i2p.streaming.maxWindowSize") ||
               key.equals("i2p.streaming.congestionAvoid") ||
               key.equals("i2p.streaming.delayWindowed") ||
               key.equals("i2p.streaming.delayDirect") ||
               key.equals("i2p.streaming.maxConcurrentStreams") ||
               key.equals("i2p.streaming.initialWindowSize");
    }

    /**
     * <p>Update the tunnel and bandwidth settings.
     *
     * @since 0.8.4
     */
    @Override
    public void updateOptions(Properties options) {
        _options.putAll(filter(options));
        _producer.updateBandwidth(this);
        try {_producer.updateTunnels(this, 0);}
        catch (I2PSessionException ise) { /* ignored */ }
    }

    /**
     * <p>Does this session support fast receive?
     *
     * @return true if fast receive is supported
     * @since 0.9.4
     */
    public boolean getFastReceive() {return _fastReceive && _routerSupportsFastReceive;}

    /**
     * <p>Does this session support LS2?
     *
     * @return true if LS2 is supported
     * @since 0.9.38
     */
    public boolean supportsLS2() {return _routerSupportsLS2;}

    /**
     * <p>Lease set published by this session.
     *
     * @param ls the lease set to publish, or null to withdraw the current one
     */
    void setLeaseSet(LeaseSet ls) {
        _leaseSet = ls;
        if (ls != null) {
            synchronized (_leaseSetWait) {_leaseSetWait.notifyAll();}
            // Because of netdb isolation, a b32 lookup for a local dest ("loopback")
            // would force the router to fetch the LS from a floodfill.
            // Putting our dest in the lookup cache where other clients can
            // get it allows immediate resolution.
            Destination d = ls.getDestination();
            Hash h = d.calculateHash();
            synchronized (_lookupCache) {_lookupCache.put(h, d);}
        }
    }

    /**
     * <p>Current lease set published by this session.
     * Each lease in the lease set corresponds to one inbound tunnel allocated
     * to this session by the router, so the lease count is the number of
     * active inbound tunnels for this destination.
     *
     * @return the current lease set, or null if not yet published
     */
    public LeaseSet getLeaseSet() {return _leaseSet;}

    /**
     * <p>Change the session state.
     *
     * @param state the new state to move to, waking any waiter blocked on a state change
     */
    protected void changeState(State state) {
        if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Changing state to " + state);}
        synchronized (_stateLock) {
            _state = state;
            _stateLock.notifyAll();
        }
    }

    /**
     * <p>Load up the destKeyFile for our Destination, PrivateKey, and SigningPrivateKey.
     * As of 0.9.38, loads the offline data also. See PrivateKeyFile.
     * <p>
     * This does NOT validate consistency of the destKeyStream,
     * e.g. pubkey/privkey match or valid offline sig. The router does that.
     *
     * @param destKeyStream the stream to read the Destination, PrivateKey and
     *                      SigningPrivateKey from
     * @throws DataFormatException if the file is in the wrong format or keys are invalid
     * @throws IOException if there is a problem reading the file
     */
    private void readDestination(InputStream destKeyStream) throws DataFormatException, IOException {
        _myDestination.readBytes(destKeyStream);
        // we don't support EncTypes in Destinations,
        // but i2pd does, and also, this code is used from PrivateKeyFile to
        // read in router.keys.dat files and we will support EncTypes for RouterIdentities
        EncType etype = _myDestination.getPublicKey().getType();
        if (etype != EncType.ELGAMAL_2048) {_privateKey = new PrivateKey(etype);}
        _privateKey.readBytes(destKeyStream);
        SigType dtype = _myDestination.getSigningPublicKey().getType();
        _signingPrivateKey = new SigningPrivateKey(dtype);
        _signingPrivateKey.readBytes(destKeyStream);
        if (_signingPrivateKey.isOffline()) {
            _offlineExpiration = DataHelper.readLong(destKeyStream, 4) * 1000;
            int itype = (int) DataHelper.readLong(destKeyStream, 2);
            SigType type = SigType.getByCode(itype);
            if (type == null) {throw new DataFormatException("Unsupported transient signature type: " + itype);}
            _transientSigningPublicKey = new SigningPublicKey(type);
            _transientSigningPublicKey.readBytes(destKeyStream);
            _offlineSignature = new Signature(dtype);
            _offlineSignature.readBytes(destKeyStream);
            // replace SPK
            _signingPrivateKey = new SigningPrivateKey(type);
            _signingPrivateKey.readBytes(destKeyStream);
        }
    }

    /**
     * <p>Does this session have offline and transient keys?
     *
     * @return true if the session was created from an offline-signed destination
     * @since 0.9.38
     */
    @Override
    public boolean isOffline() {return _offlineSignature != null;}

    /**
     * <p>Java time (ms) or 0 if not initialized or does not have offline keys.
     * @return the expiry time, or 0 when unavailable
     * @since 0.9.38
     */
    @Override
    public long getOfflineExpiration() {return _offlineExpiration;}

    /**
     * <p>Null on error or if not initialized or does not have offline keys.
     * @return the signature, or null when unavailable
     * @since 0.9.38
     */
    @Override
    public Signature getOfflineSignature() {return _offlineSignature;}

    /**
     * <p>Null on error or if not initialized or does not have offline keys.
     * @return the signature, or null when unavailable
     * @since 0.9.38
     */
    @Override
    public SigningPublicKey getTransientSigningPublicKey() {return _transientSigningPublicKey;}

    /**
     * <p>Connect to the router and establish a session.  This call blocks until
     * a session is granted.
     * <p>
     * Should be threadsafe, other threads will block until complete.
     * Disconnect / destroy from another thread may be called simultaneously and
     * will (should?) interrupt the connect.
     * <p>
     * Connecting a primary session will not automatically connect subsessions.
     * Connecting a subsession will automatically connect the primary session
     * if not previously connected.
     *
     * @throws I2PSessionException if there is a configuration error or the router is
     *                             not reachable
     */
    @Override
    public void connect() throws I2PSessionException {
        synchronized (_stateLock) {
            boolean wasOpening = false;
            boolean loop = true;
            while (loop) {
                switch (_state) {
                    case INIT:
                        loop = false;
                        break;
                    case CLOSED:
                        if (wasOpening) {throw new I2PSessionException("Connect by other thread failed");}
                        loop = false;
                        break;
                    case OPENING:
                    case GOTDATE:
                        wasOpening = true;
                        try {_stateLock.wait((long) 10*1000);}
                        catch (InterruptedException ie) {throw new I2PSessionException("Interrupted waiting for the session to open", ie);}
                        break;
                    case CLOSING:
                        throw new I2PSessionException("Close in progress...");
                    case OPEN:
                        return;
                }
            }
            changeState(State.OPENING);
        }

        _availabilityNotifier.stopNotifying();

        if ((_options != null) &&
             (I2PClient.PROP_RELIABILITY_GUARANTEED.equals(_options.getProperty(I2PClient.PROP_RELIABILITY, I2PClient.PROP_RELIABILITY_BEST_EFFORT)))) {
            if (_log.shouldWarn())
                _log.warn("I2CP guaranteed delivery mode has been removed -> Using best effort");
        }

        boolean success = false;
        long startConnect = _context.clock().now();
        try {
            // protect w/ closeSocket()
            synchronized (_stateLock) {
                _errorMessage = null;
                _errorCause = null;
                // If we are in the router JVM, connect using the internal queue
                if (_context.isRouterContext()) {
                    // _socket and _writer remain null
                    InternalClientManager mgr = _context.internalClientManager();
                    if (mgr == null)
                        throw new I2PSessionException("Router is not ready for connections");
                    // the following may throw an I2PSessionException
                    _queue = mgr.connect();
                    _reader = new QueuedI2CPMessageReader(_queue, this);
                } else {
                    String errMsg = "Cannot load DomainSocketFactory";
                    if (SystemVersion.isAndroid() && _options.getProperty(PROP_DOMAIN_SOCKET) != null) {
                        try {
                            Class<?> clazz = Class.forName("net.i2p.client.DomainSocketFactory");
                            Constructor<?> ctor = clazz.getDeclaredConstructor(I2PAppContext.class);
                            Object fact = ctor.newInstance(_context);
                            Method createSocket = clazz.getDeclaredMethod("createSocket", String.class);
                            try {_socket = (Socket) createSocket.invoke(fact, _options.getProperty(PROP_DOMAIN_SOCKET));}
                            catch (InvocationTargetException e) {throw new I2PSessionException("Cannot create DomainSocket", e);}
                        } catch (ClassNotFoundException e) {throw new I2PSessionException(errMsg, e);}
                        catch (NoSuchMethodException e) {throw new I2PSessionException(errMsg, e);}
                        catch (InstantiationException e) {throw new I2PSessionException(errMsg, e);}
                        catch (IllegalAccessException e) {throw new I2PSessionException(errMsg, e);}
                        catch (InvocationTargetException e) {throw new I2PSessionException(errMsg, e);}
                    } else if (Boolean.parseBoolean(_options.getProperty(I2PClient.PROP_ENABLE_SSL))) {
                        try {
                            I2PSSLSocketFactory fact = new I2PSSLSocketFactory(_context, false, "certificates/i2cp");
                            _socket = fact.createSocket(_hostname, _portNum);
                            _socket.setKeepAlive(true);
                        } catch (GeneralSecurityException gse) {
                            IOException ioe = new IOException("SSL Failure");
                            ioe.initCause(gse);
                            throw ioe;
                        }
                    } else {
                        _socket = new Socket(_hostname, _portNum);
                        _socket.setKeepAlive(true);
                    }
                    // _socket.setSoTimeout(1000000); // Uhmmm we could really-really use a real timeout, and handle it.
                    OutputStream out = _socket.getOutputStream();
                    out.write(I2PClient.PROTOCOL_BYTE);
                    out.flush();
                    _writer = new ClientWriterRunner(out, this);
                    _writer.startWriting();
                    InputStream in = new BufferedInputStream(_socket.getInputStream(), BUF_SIZE);
                    _reader = new I2CPMessageReader(in, this);
                }
                if (_log.shouldDebug()) {_log.debug(getPrefix() + "-> Starting the reader");}
                _reader.startReading();
            }
            if (_log.shouldDebug()) {_log.debug(getPrefix() + "-> Requesting router date");}
            Properties auth = null;
            if ((!_context.isRouterContext()) && _options.containsKey(I2PClient.PROP_USER) && _options.containsKey(I2PClient.PROP_PW)) {
                // Only supported by routers 0.9.11 or higher, but we don't know the version yet.
                // Auth will also be sent in the SessionConfig.
                auth = new OrderedProperties();
                auth.setProperty(I2PClient.PROP_USER, _options.getProperty(I2PClient.PROP_USER));
                auth.setProperty(I2PClient.PROP_PW, _options.getProperty(I2PClient.PROP_PW));
            }
            sendMessage_unchecked(new GetDateMessage(CoreVersion.PUBLISHED_VERSION, auth));
            waitForDate();

            if (_log.shouldDebug()) {_log.debug(getPrefix() + "-> Before producer.connect()");}
            _producer.connect(this);
            if (_log.shouldDebug()) {_log.debug(getPrefix() + "-> After producer.connect()");}

            // wait until we have created a lease set
            int maxWait = getTunnelBuildTimeout() * 60;
            int waitcount = 0;
            while (_leaseSet == null) {
                if (waitcount++ > maxWait) {
                    throw new IOException("No tunnels built after waiting " + (maxWait / 60) + " minutes. Your network connection may be down, or there is severe network congestion.");
                }
                synchronized (_leaseSetWait) {_leaseSetWait.wait(1000);} // InterruptedException caught below
                // if we got a disconnect message while waiting
                synchronized (_stateLock) {
                    if (isClosed()) {
                        String msg = "Disconnected from router while waiting for tunnels";
                        if (_errorMessage != null) {msg = msg + ": " + _errorMessage;}
                        IOException ioe =  new IOException(msg);
                        if (_errorCause != null) {ioe.initCause(_errorCause);}
                        throw ioe;
                    }
                }
            }
            if (_log.shouldInfo()) {
                long connected = _context.clock().now();
                _log.info(getPrefix() + "-> LeaseSet created with Inbound tunnels after " + (connected - startConnect) + "ms");
            }
            Thread notifier = new I2PAppThread(_availabilityNotifier, "ClntNtfy", true);
            notifier.start();
            startIdleMonitor();
            startVerifyUsage();
            success = true;

            // now send CreateSessionMessages for all subsessions, one at a time, must wait for each response
            synchronized (_subsessionLock) {
                for (SubSession ss : _subsessions) {
                    if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Connecting sub-session " + ss);}
                    _producer.connect(ss);
                }
            }

        } catch (InterruptedException ie) {throw new I2PSessionException("Interrupted connecting the session to the router", ie);}
        catch (UnknownHostException uhe) {
            throw new I2PSessionException(getPrefix() + "-> Cannot connect to Router on " + _hostname + ':' + _portNum, uhe);
        } catch (IOException ioe) {
            String msg; // Generate the best error message as this will be logged
            if (_context.isRouterContext()) {
                msg = "Failed to build tunnels";
            } else if (SystemVersion.isAndroid() && _options.getProperty(PROP_DOMAIN_SOCKET) != null) {
                msg = "Failed to bind to Router on " + _options.getProperty(PROP_DOMAIN_SOCKET) + " to build tunnels";
            } else {msg = "Cannot connect Router on " + _hostname + ':' + _portNum + " to build tunnels";}
            if (ioe.getMessage() != null) {msg += "\n* " + ioe.getMessage();}
            throw new I2PSessionException(getPrefix() + msg, ioe);
        } finally {
            if (success) {changeState(State.OPEN);}
            else {
                _availabilityNotifier.stopNotifying();
                synchronized (_stateLock) {
                    changeState(State.CLOSING);
                    try {_producer.disconnect(this);}
                    catch (I2PSessionException ipe) { /* ignored */ }
                    closeSocket();
                }
            }
        }
    }

    /**
     * <p>Wait for a SetDate response from the router.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting
     * @throws IOException on I/O error
     * @since 0.9.11 moved from {@link #connect()}
     */
    protected void waitForDate() throws InterruptedException, IOException {
        if (_log.shouldDebug()) _log.debug(getPrefix() + "-> Waiting for SetDate response");
        int waitcount = 0;
        while (true) {
            if (waitcount++ > 30) {
                throw new IOException("No handshake received from Router");
            }
            synchronized (_stateLock) {
                if (_state == State.GOTDATE)
                        break;
                if (!STATES_OPENING.contains(_state))
                        throw new IOException("Socket closed, state=" + _state);
                    // InterruptedException caught by caller
                _stateLock.wait(1000);
            }
        }
        if (_log.shouldDebug()) _log.debug(getPrefix() + "-> Received a SetDate response");
    }

    /**
     * <p>Pull the unencrypted data from the message that we've already prefetched and
     * notified the user that its available.
     *
     * @return the data, or null on error
     */
    @Override
    public byte[] receiveMessage(int msgId) throws I2PSessionException {
        MessagePayloadMessage msg = _availableMessages.remove(Long.valueOf(msgId));
        if (msg == null) {
            // WARN, not ERROR: a client asking for a message it no longer holds is a
            // client-side race, not a router fault — typically a stream closed while
            // a message was in flight, or a double read. At ERROR it produced 350 of
            // the 354 error lines in a 75-minute window, which buried the four real
            // faults behind it. The router did nothing wrong, and this says so.
            _log.warnThrottled("session-message-not-buffered",
                               getPrefix() + "-> Requested message is no longer buffered * MsgID: " + msgId);
            return null;
        }
        updateActivity();
        return msg.getPayload().getUnencryptedData();
    }

    /**
     * <p>Throw away the received message, we don't want it.
     * Use instead of {@link #receiveMessage} to avoid gunzip overhead.
     *
     * @since 0.9.71
     */
    public void discardMessage(int msgId) {
        _availableMessages.remove(Long.valueOf(msgId));
    }

    /**
     * <p>Report abuse with regards to the given messageId.
     */
    @Override
    public void reportAbuse(int msgId, int severity) throws I2PSessionException {
        verifyOpen();
        _producer.reportAbuse(this, msgId, severity);
    }

    /**
     * <p>Receive a message status update.
     *
     * @param msgId the message ID
     * @param nonce router-assigned value identifying the request the update belongs to
     * @param status the MessageStatusMessage.STATUS_ code for the send outcome
     */
    public abstract void receiveStatus(int msgId, long nonce, int status);

    /**
     * <p>Receive a payload message and let the app know its available.
     *
     * @param msg the payload message
     */
    public void addNewMessage(MessagePayloadMessage msg) {
        Long mid = Long.valueOf(msg.getMessageId());
        _availableMessages.put(mid, msg);
        long id = msg.getMessageId();
        byte[] data = msg.getPayload().getUnencryptedData();
        if ((data == null) || (data.length <= 0)) {
            if (_log.shouldLog(Log.CRIT))
                _log.log(Log.CRIT, getName() + " -> Message with no unencrypted data * ID: " + id);
        } else {
            int size = data.length;
            _availabilityNotifier.available(id, size);
            if (_log.shouldInfo())
                _log.info(getPrefix() + "-> Notified availability for session " + _sessionId + ", message " + id);
        }
    }

    /**
     * <p>Fire up a periodic task to check for unclaimed messages.
     *
     * @since 0.9.1
     */
    protected void startVerifyUsage() {
        new VerifyUsage();
    }

    /**
     * <p>Check for unclaimed messages, without wastefully setting a timer for each
     * message. Just copy all unclaimed ones and check some time later.
     */
    private class VerifyUsage extends SimpleTimer2.TimedEvent {
        /** <p>Message ids whose usage needs checking. */
        private final List<Long> toCheck = new ArrayList<>();

        /** <p>Prepares the periodic usage quota check. */
        public VerifyUsage() {
            super(_context.simpleTimer2(), VERIFY_USAGE_TIME);
        }

        @Override
        public void timeReached() {
            if (isClosed()) {return;}
            if (!toCheck.isEmpty()) {
                for (Long msgId : toCheck) {
                    MessagePayloadMessage removed = _availableMessages.remove(msgId);
                    if (removed != null && _log.shouldWarn()) {
                        _log.warn(getPrefix() + "-> Unresponsive client left a message unprocessed * MsgID: " + msgId);
                    }
                }
                toCheck.clear();
            }
            toCheck.addAll(_availableMessages.keySet());
            schedule(VERIFY_USAGE_TIME);
        }
    }

    /**
     * <p>This notifies the client of payload messages.
     * Needs work.
     */
    protected class AvailabilityNotifier implements Runnable {
        /** <p>Message ids waiting for a send slot. */
        private final List<Long> _pendingIds;
        /** <p>Sizes of the messages waiting for a send slot. */
        private final List<Integer> _pendingSizes;
        /** <p>Whether the sender thread should keep running. */
        private volatile boolean _alive;

        /**
         * <p>Creates the notifier with its pending queues empty; ids and sizes are
         * queued by {@link #available} and drained by the run loop.
         */
        public AvailabilityNotifier() {
            _pendingIds = new ArrayList<>(2);
            _pendingSizes = new ArrayList<>(2);
        }

        /** <p>Stop notifying. */
        public void stopNotifying() {
            _alive = false;
            synchronized (AvailabilityNotifier.this) {
                AvailabilityNotifier.this.notifyAll();
            }
        }

        /**
         * <p>Notify that a message is available.
         *
         * @param msgId the message ID
         * @param size the unencrypted payload length in bytes
         */
        public void available(long msgId, int size) {
            synchronized (AvailabilityNotifier.this) {
                _pendingIds.add(Long.valueOf(msgId));
                _pendingSizes.add(Integer.valueOf(size));
                AvailabilityNotifier.this.notifyAll();
            }
        }
        @Override
        public void run() {
            _alive = true;
            while (_alive) {
                Long msgId = null;
                Integer size = null;
                synchronized (AvailabilityNotifier.this) {
                    if (_pendingIds.isEmpty()) {
                        try {AvailabilityNotifier.this.wait();}
                        catch (InterruptedException ie) { /* ignored */ } // nop
                    }
                    if (!_pendingIds.isEmpty()) {
                        msgId = _pendingIds.remove(0);
                        size = _pendingSizes.remove(0);
                    }
                }
                if ((msgId != null) && (size != null)) {
                    if (_sessionListener != null) {
                        try {
                            long before = System.currentTimeMillis();
                            _sessionListener.messageAvailable(I2PSessionImpl.this, msgId.intValue(), size.intValue());
                            long duration = System.currentTimeMillis() - before;
                            if ((duration > 100) && _log.shouldInfo())
                                _log.info("Message availability notification for " + msgId.intValue() +
                                          " took " + duration + "ms -> Notified " +
                                          _sessionListener.getClass().getName());
                        } catch (RuntimeException e) {
                            _log.log(Log.CRIT, "Error notifying app of message availability", e);
                        }
                    } else {
                        _log.log(Log.CRIT, "Unable to notify an app that " + msgId + " of size " + size +
                                           " bytes is available -> Dropped");
                    }
                }
            }
        }
    }

    /**
     * <p>The I2CPMessageEventListener callback.
     * Receive notification of some I2CP message and handle it if possible.
     * <p>
     * We route the message based on message type AND session ID.
     * <p>
     * The following types never contain a session ID and are not routable to
     * a subsession:
     * BandwidthLimitsMessage, DestReplyMessage
     * <p>
     * The following types may not contain a valid session ID
     * even when intended for a subsession, so we must take special care:
     * SessionStatusMessage.
     *
     * @param reader ignored, the session already holds its own connection
     */
    @Override
    public void messageReceived(I2CPMessageReader reader, I2CPMessage message) {
        int type = message.getType();
        SessionId id = message.sessionId();
        SessionId currId = _sessionId;
        if (id == null || (currId != null && id.equals(currId)) || (currId == null && type == SessionStatusMessage.MESSAGE_TYPE) ||
            (id.getSessionId() == 65535 && (type == HostReplyMessage.MESSAGE_TYPE || type == DestReplyMessage.MESSAGE_TYPE))) {
            // it's for us
            I2CPMessageHandler handler = _handlerMap.getHandler(type);
            if (handler != null) {
                handler.handleMessage(message, this);
                // Name the message, and keep the type number beside the name for
                // grepping. The handler is not named: it is looked up by type, so
                // it was always the message class plus "Handler" - the same word
                // twice on one line, and this line is the chattiest in the router.
                //
                // Throttled per type, because the handler it just called writes
                // its own line for the same message: 147,559 of these beside
                // 147,418 handler lines in the 25 minutes the log ring holds, two
                // lines for one arrival. The handler line carries the MsgID and
                // the payload size, so it stays per-message; this one is the
                // summary, and a burst of it now reads as one line that says how
                // large it was.
                _log.debugThrottled("received-" + type,
                                    getPrefix() + "-> Received " + message.getClass().getSimpleName() +
                                    " (Type: " + type + ')');
            } else if (_log.shouldWarn()) {
                _log.warn(getPrefix() + "-> Received an unhandleable message * Type: " + type);
            }
        } else {
            SubSession sub = _subsessionMap.get(id);
            if (sub != null) {
                // it's for a subsession
                sub.messageReceived(reader, message);
                if (_log.shouldDebug()) {_log.debug(getPrefix() + "-> Received " + message.getClass().getSimpleName() +
                                                    " for a subsession * Subsession: " + sub.getName());}
            } else if (id != null && type == SessionStatusMessage.MESSAGE_TYPE) {
                // look for a subsession without a session
                synchronized (_subsessionLock) {
                    for (SubSession sess : _subsessions) {
                        if (sess.getSessionId() == null) {
                            sess.messageReceived(reader, message);
                            id = sess.getSessionId();
                            if (id != null) {
                                if (id.equals(_sessionId)) {
                                    // shouldnt happen
                                    sess.setSessionId(null);
                                    // The id is printed as its number, not by
                                    // concatenating SessionId: its toString is
                                    // "[SessionID 123]", so the word appeared twice
                                    // and the brackets read as a broken link.
                                    if (_log.shouldWarn()) {
                                        _log.warn(getPrefix() + "Subsession rejected -> " +
                                                  "Session ID duplicates ours" +
                                                  " * Session ID: " + id.getSessionId());
                                    }
                                } else {
                                    SubSession old = _subsessionMap.putIfAbsent(id, sess);
                                    if (old != null) { // shouldnt happen
                                        sess.setSessionId(null);
                                        if (_log.shouldWarn()) {
                                            _log.warn(getPrefix() + "Subsession rejected -> " +
                                                      "Session ID already in use" +
                                                      " * Session ID: " + id.getSessionId());
                                        }
                                    }
                                }
                            }
                            return;
                        }
                        if (_log.shouldWarn()) {
                            _log.warn(getPrefix() + "-> No session to handle a message * Session ID: " + id + " * Type: " + type);
                        }
                    }
                }
            } else if (_log.shouldWarn()) { // it's for nobody
                _log.warn(getPrefix() + "-> No session to handle a message * Session ID: " + id + " * Type: " + type);
            }
        }
    }

    /**
     * <p>The I2CPMessageEventListener callback.
     * Receive notification of an error reading the I2CP stream.
     * As of 0.9.41, does NOT call sessionlistener.{@link #disconnected},
     * the I2CPMessageReader will call disconnected() also.
     *
     * @param reader ignored, only the error is used
     * @param error non-null
     */
    @Override
    public void readError(I2CPMessageReader reader, Exception error) {
        propagateError("There was an error reading data", error);
    }

    /**
     * <p>Retrieve the destination of the session.
     * @return the my destination
     */
    @Override
    public Destination getMyDestination() {return _myDestination;}

    /**
     * <p>Retrieve the decryption PrivateKey.
     *
     * @deprecated this key is unused
     * @return the decryption key
     */
    @Deprecated
    @Override
    public PrivateKey getDecryptionKey() {return _privateKey;}

    /**
     * <p>Retrieve the signing SigningPrivateKey.
     * As of 0.9.38, this will be the transient key if offline signed.
     * @return the private key
     */
    @Override
    public SigningPrivateKey getPrivateKey() {return _signingPrivateKey;}

    /**
     * <p>Retrieve the helper that generates I2CP messages.
     *
     * @return the I2CP message producer
     */
    I2CPMessageProducer getProducer() {return _producer;}

    /**
     * <p>For Subsessions.
     *
     * @return the I2CP message handler map
     * @since 0.9.21
     */
    I2PClientMessageHandlerMap getHandlerMap() {return _handlerMap;}

    /**
     * <p>For Subsessions.
     *
     * @return the I2P app context
     * @since 0.9.21
     */
    I2PAppContext getContext() {return _context;}

    /**
     * <p>Retrieve the configuration options, filtered.
     * All defaults passed in via constructor have been promoted to the primary map.
     * Reflects updates applied via {@link #updateOptions(Properties)}, including
     * router-side reconfiguration, so the effective tunnel quantity settings for
     * this session may be read from the returned properties.
     *
     * @return non-null, if instantiated with null options, this will be the System properties.
     * @since 0.9.71+
     */
    public Properties getOptions() {return _options;}

    /**
     * <p>Retrieve the session's ID.
     *
     * @return null if unset
     */
    SessionId getSessionId() {return _sessionId;}
    /**
     * <p>Session ID assigned by the router.
     * @param id the session ID to set
     */
    void setSessionId(SessionId id) {_sessionId = id;}

    /**
     * <p>The published timestamp of the last LS2 we signed.
     *
     * @return 0 if never
     * @since 0.9.64
     */
    long getLastLS2SignTime() {return _lastLS2SignTime.get();}

    /**
     * <p>The published timestamp of the last LS2 we signed.
     *
     * @param now the timestamp to set
     * @since 0.9.64
     */
    void setLastLS2SignTime(long now) {_lastLS2SignTime.set(now);}

    /** <p>Configure the listener. */
    @Override
    public void setSessionListener(I2PSessionListener lsnr) {_sessionListener = lsnr;}

    /**
     * <p>Has the session been closed (or not yet connected)?
     * False when open and during transitions. Synchronized.
     * @return true if the session is closed or not yet connected
     */
    @Override
    public boolean isClosed() {
        synchronized (_stateLock) {
            return STATES_CLOSED.contains(_state);
        }
    }

    /**
     * <p>Throws I2PSessionException if uninitialized, closed or closing.
     * Blocks if opening.
     *
     * @throws I2PSessionException if not open
     * @since 0.9.23
     */
    protected void verifyOpen() throws I2PSessionException {
        synchronized (_stateLock) {
            while (true) {
                switch (_state) {
                    case INIT:
                        throw new I2PSessionException("Not open, must call connect() first");

                    case OPENING:  // fall thru
                    case GOTDATE:
                        try {
                            _stateLock.wait((long) 5*1000);
                            continue;
                        } catch (InterruptedException ie) {
                            throw new I2PSessionException("Interrupted waiting for the destination to be published", ie);
                        }

                    case OPEN:
                        return;

                    case CLOSING:  // fall thru
                    case CLOSED:
                        throw new I2PSessionException("Already closed");
                }
            }
        }
    }

    /**
     * <p>Deliver an I2CP message to the router
     * As of 0.9.3, may block for several seconds if the write queue to the router is full.
     *
     * @param message the I2CP message to send
     * @throws I2PSessionException if the message is malformed or there is an error writing it out
     */
    void sendMessage(I2CPMessage message) throws I2PSessionException {
        verifyOpen();
        sendMessage_unchecked(message);
    }

    /**
     * <p>Deliver an I2CP message to the router.
     * Does NOT check state. Call only from connect() or other methods that need to
     * send messages when not in OPEN state.
     *
     * @param message the I2CP message to send
     * @throws I2PSessionException if the message is malformed or there is an error writing it out
     * @since 0.9.23
     */
    void sendMessage_unchecked(I2CPMessage message) throws I2PSessionException {
        if (_queue != null) {
            // internal
            try {
                if (!_queue.offer(message, _sendQueueTimeout)) {
                    throw new I2PSessionException("Timed out waiting while write queue was full");
                }
            } catch (InterruptedException ie) {throw new I2PSessionException("Interrupted sending a message to the router", ie);}
        } else {
            ClientWriterRunner writer = _writer;
            if (writer == null) {throw new I2PSessionException("Already closed or not open");}
            else {writer.addMessage(message);}
        }
    }

    /**
     * <p>Pass off the error to the listener
     * Misspelled, oh well.
     * Calls sessionlistener.errorOccurred().
     *
     * @param msg the error message
     * @param error non-null
     */
    void propagateError(String msg, Throwable error) {
        // Only log as WARN if the router went away
        int level;
        String msgpfx;
        if (error instanceof EOFException) {
            level = Log.WARN;
            msgpfx = "-> Router closed the connection * Detail: ";
        } else {
            level = Log.ERROR;
            msgpfx = "-> Error communicating with the router * Detail: ";
        }

        if (_log.shouldLog(level) && _context.isRouterContext()) {_log.log(level, getPrefix() + msgpfx + msg);}
        if (_sessionListener != null) {_sessionListener.errorOccurred(this, msg, null);}
        _errorMessage = msg; // Save for throwing out of connect()
        _errorCause = error;
    }

    /**
     * <p>Tear down the session, and do NOT reconnect.
     * <p>
     * Blocks if session has not been fully started.
     */
    @Override
    public void destroySession() {destroySession(true);}

    /**
     * <p>Tear down the session, and do NOT reconnect.
     * <p>
     * Will interrupt an open in progress.
     * Calls sessionlistener.disconnected().
     *
     * @param sendDisconnect if true, send disconnect message to router
     */
    public void destroySession(boolean sendDisconnect) {
        synchronized (_stateLock) {
            if (STATES_CLOSED_OR_CLOSING.contains(_state)) {return;}
            changeState(State.CLOSING);
        }
        if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Destroying the session");}
        clearPendingLookups();
        clearCache();
        if (_availableMessages != null)
            _availableMessages.clear();
        if (_myDestination != null) {
            I2CPMessageHandler h = _handlerMap.getHandler(RequestLeaseSetMessage.MESSAGE_TYPE);
            if (h instanceof RequestLeaseSetMessageHandler)
                ((RequestLeaseSetMessageHandler) h).removeLeaseSet(_myDestination);
            h = _handlerMap.getHandler(RequestVariableLeaseSetMessage.MESSAGE_TYPE);
            if (h instanceof RequestLeaseSetMessageHandler)
                ((RequestLeaseSetMessageHandler) h).removeLeaseSet(_myDestination);
        }
        if (sendDisconnect) {
            if (_producer != null) { // only null if overridden by I2PSimpleSession
                try {_producer.disconnect(this);}
                catch (I2PSessionException ipe) {
                    if (_log.shouldWarn()) {_log.warn("Error destroying the session -> " +  DataHelper.messageOf(ipe));}
                }
            } else if (!_context.isRouterContext()) {
                // Simple session, prevent error on router side in I2CP reader
                DestroySessionMessage dmsg = new DestroySessionMessage();
                dmsg.setSessionId(DUMMY_SESSION);
                try {
                    sendMessage_unchecked(dmsg);
                    try {Thread.sleep(20);} // give it a chance to get there
                    catch (InterruptedException ie) { /* ignored */ }
                } catch (I2PSessionException ise) { /* ignored */ }
            }
        }
        // SimpleSession does not initialize
        if (_availabilityNotifier != null) {_availabilityNotifier.stopNotifying();}
        closeSocket();
        _subsessionMap.clear();
        _tunnelStatusListeners.clear();
        if (_sessionListener != null) {_sessionListener.disconnected(this);}
    }

    /**
     * <p>Close the socket carefully.
     */
    private void closeSocket() {
        if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Closing the socket");}
        // maybe not the right place for this, but let's be sure
        Destination d = _myDestination;
        if (d != null) {_context.keyRing().remove(d.calculateHash());}
        synchronized (_stateLock) {
            changeState(State.CLOSING);
            locked_closeSocket();
            changeState(State.CLOSED);
        }
        synchronized (_subsessionLock) {
            for (SubSession sess : _subsessions) {
                d = sess.getMyDestination();
                if (d != null) {_context.keyRing().remove(d.calculateHash());}
                sess.changeState(State.CLOSED);
                sess.setSessionId(null);
                sess.setLeaseSet(null);
            }
        }
    }

    /**
     * <p>Close the socket carefully.
     * Caller must change state.
     */
    private void locked_closeSocket() {
        if (_reader != null) {_reader.stopReading(); _reader = null;}
        if (_queue != null) {_queue.close();} // internal
        if (_writer != null) {_writer.stopWriting(); _writer = null;}
        if (_socket != null) {
            try {_socket.close();}
            catch (IOException ioe) {propagateError("Caught an IO error closing the socket; ignored:", ioe);}
            finally {_socket = null;} // so when propagateError calls closeSocket, it doesnt loop
        }
        setSessionId(null);
        setLeaseSet(null);
    }

    /**
     * <p>The I2CPMessageEventListener callback.
     * Receive notification that the I2CP connection was disconnected.
     * Calls sessionlistener.disconnected().
     *
     * @param reader ignored, the session tracks its own connection
     */
    @Override
    public void disconnected(I2CPMessageReader reader) {disconnect();}

    /**
     * <p>Will interrupt a connect in progress.
     * Calls sessionlistener.disconnected().
     */
    protected void disconnect() {
        State oldState;
        synchronized (_stateLock) {
            if (STATES_CLOSED_OR_CLOSING.contains(_state)) {return;}
            oldState = _state;
            changeState(State.CLOSING);
        }
        if (_log.shouldWarn()) {_log.warn(getName() + " -> Disconnected");}
        clearPendingLookups();
        if (_sessionListener != null) _sessionListener.disconnected(this);
        if (oldState != State.OPENING && shouldReconnect()) { // don't try to reconnect if it failed before GETTDATE
            if (reconnect()) {
                if (_log.shouldInfo()) {_log.info(getPrefix() + "-> I2CP reconnection successful");}
                return;
            }
            if (_log.shouldError()) {_log.error(getPrefix() + "-> I2CP reconnection failed");}
        }

        if (_log.shouldError()) {_log.error(getPrefix() + "-> Disconnected from the router, not trying to reconnect");}

        closeSocket();
        changeState(State.CLOSED);
        synchronized (_leaseSetWait) {_leaseSetWait.notifyAll();} // break out of wait for initial LS in connect()
    }

    /** <p>The wait between reconnect tries tops out at 320 seconds. */
    private final static int MAX_RECONNECT_DELAY = 320*1000;
    /** <p>The first reconnect try waits 10 seconds. */
    private final static int BASE_RECONNECT_DELAY = 10*1000;

    /**
     * <p>Whether the session should attempt reconnection on disconnect.
     * @return true if the session should attempt to reconnect
     */
    protected boolean shouldReconnect() {return true;}

    /**
     * <p>Attempt to reconnect to the router.
     *
     * @return true if reconnected successfully
     */
    protected boolean reconnect() {
        closeSocket();
        if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Reconnecting");}
        int i = 0;
        while (true) {
            long delay = BASE_RECONNECT_DELAY << i;
            i++;
            if ((delay > MAX_RECONNECT_DELAY) || (delay <= 0)) {delay = MAX_RECONNECT_DELAY;}
            try {Thread.sleep(delay);}
            catch (InterruptedException ie) {return false;}

            try {
                connect();
                if (_log.shouldInfo()) {_log.info(getPrefix() + "-> Reconnected on attempt " + (i+1));}
                return true;
            } catch (I2PSessionException ise) {
                if (_log.shouldError()) {
                    _log.error(getName() + " -> Reconnect failed on attempt " + (i+1) +
                               " * Cause: " + DataHelper.messageOf(ise));
                }
            }
        }
    }

    /**
     * <p>Try hard to make a decent identifier as this will appear in error logs.
     * Returns "name state " with no arrow and no leading space: the subject never
     * owns the `Event -&gt; Result` spine, the message does, so a caller writes
     * {@code getPrefix() + "-> Doing a thing"}. An arrow here doubled the
     * spine at the 18 sites that supplied their own, and a leading space put a
     * blank before the first capital of every one of those messages.
     *
     * @return the prefix string
     */
    protected final String getPrefix() {
        StringBuilder buf = new StringBuilder();
        getName(buf);
        buf.append(' ').append(_state.toString()).append(' ');
        return buf.toString();
    }

    /**
     * <p>Session name for logging.
     *
     * @return the session name
     * @since 0.9.46
     */
    protected String getName() {
        StringBuilder buf = new StringBuilder();
        getName(buf);
        return buf.toString();
    }

    /**
     * <p>Append the session name for log messages.
     *
     * @param buf the buffer the nickname, or the class name if none is set, is
     *            appended to
     * @since 0.9.46
     */
    private void getName(StringBuilder buf) {
        String s = _options.getProperty("inbound.nickname");
        if (s != null) {buf.append(s);}
        else {buf.append(getClass().getSimpleName());}
    }

    /**
     * <p>Called by the message handler
     * on reception of DestReplyMessage.
     *
     * @param d non-null
     */
    void destReceived(Destination d) {
        Hash h = d.calculateHash();
        synchronized (_lookupCache) {_lookupCache.put(h, d);}
        for (LookupWaiter w : _pendingLookups) {
            if (h.equals(w.hash)) {
                synchronized (w) {
                    w.destination = d;
                    w.code = LookupResult.RESULT_SUCCESS;
                    w.notifyAll();
                }
            }
        }
    }

    /**
     * <p>Called by the message handler
     * on reception of DestReplyMessage.
     *
     * @param h non-null
     */
    void destLookupFailed(Hash h) {
        for (LookupWaiter w : _pendingLookups) {
            if (h.equals(w.hash)) {
                synchronized (w) {
                    w.code = LookupResult.RESULT_FAILURE;
                    w.notifyAll();
                }
            }
        }
    }

    /**
     * <p>Clear out all pending lookups and bw limit requests.
     *
     * @since 0.9.67
     */
    private void clearPendingLookups() {
        LookupWaiter w;
        while ((w = _pendingLookups.poll()) != null) {
            if (w.callback != null) {
                // asynch
                LkupResult result = new LkupResult(LookupResult.RESULT_FAILURE, null, (int) w.nonce);
                w.callback.complete(result);
            } else {
                // synch
                synchronized (w) {
                    w.code = LookupResult.RESULT_FAILURE;
                    w.notifyAll();
                }
            }
        }
        // if anybody is waiting for a bw message
        synchronized (_bwReceivedLock) {_bwReceivedLock.notifyAll();}
    }

    /**
     * <p>Called by the message handler
     * on reception of HostReplyMessage.
     *
     * @param nonce the lookup nonce
     * @param d non-null
     * @since 0.9.11
     */
    void destReceived(long nonce, Destination d) {
        // notify by nonce and hash
        Hash h = d.calculateHash();
        for (LookupWaiter w : _pendingLookups) {
            if (nonce == w.nonce || h.equals(w.hash)) {
                synchronized (_lookupCache) {
                    if (w.name != null) {_lookupCache.put(w.name, d);}
                    _lookupCache.put(h, d);
                }
                if (w.callback != null) {
                    // asynch
                    LkupResult result = new LkupResult(LookupResult.RESULT_SUCCESS, d, (int) w.nonce);
                    w.callback.complete(result);
                } else {
                    // synch
                    synchronized (w) {
                        w.destination = d;
                        w.code = LookupResult.RESULT_SUCCESS;
                        w.notifyAll();
                    }
                }
            }
        }
    }

    /**
     * <p>Called by the message handler
     * on reception of HostReplyMessage.
     *
     * @param nonce the lookup nonce
     * @param code the failure code
     * @since 0.9.11
     */
    void destLookupFailed(long nonce, int code) {
        for (LookupWaiter w : _pendingLookups) {
            if (nonce == w.nonce) {
                if (w.callback != null) {
                    // asynch
                    LkupResult result = new LkupResult(code, null, (int) nonce);
                    w.callback.complete(result);
                } else {
                    // synch
                    synchronized (w) {
                        w.code = code;
                        w.notifyAll();
                    }
                }
            }
        }
    }

    /**
     * <p>Called by the message handler.
     *
     * @param limits the bandwidth limits
     */
    void bwReceived(int[] limits) {
        _bwLimits = limits;
        synchronized (_bwReceivedLock) {
            _bwLimits = limits; // State change for SpotBugs
            _bwReceivedLock.notifyAll();
        }
    }

    /**
     * <p>Simple object to wait for lookup replies.
     *
     * @since 0.8.3
     */
    private static class LookupWaiter {
        /** <p>The request (Hash mode). */
        public final Hash hash;
        /** <p>The request (String mode). */
        public final String name;
        /** <p>The request (nonce mode). */
        public final long nonce;
        /** <p>The reply; synchronized on this. */
        public Destination destination;
        /**
         * <p>The return code; sync on this.
         *
         * @since 0.9.43
         */
        public int code;

        /**
         * <p>The callback.
         *
         * @since 0.9.67
         */
        public final LookupCallback callback;

        /**
         * <p>Waits for one destination lookup.
         *
         * @param h the destination hash to look up
         */
        public LookupWaiter(Hash h) {this(h, -1);}

        /**
         * <p>Waits for a destination lookup by hash.
         *
         * @param h the hash to look up
         * @param nonce the nonce to match the reply with
         * @since 0.9.11
         */
        public LookupWaiter(Hash h, long nonce) {
            this.hash = h;
            this.name = null;
            this.nonce = nonce;
            callback = null;
        }

        /**
         * <p>Waits for a destination lookup by name.
         *
         * @param name the local name to look up
         * @param nonce the nonce to match the reply with
         * @since 0.9.11
         */
        public LookupWaiter(String name, long nonce) {
            this.hash = null;
            this.name = name;
            this.nonce = nonce;
            callback = null;
        }

        /**
         * <p>A completed lookup, for a destination we already have.
         *
         * @param d the destination, taken as the answer
         * @since 0.9.43
         */
        public LookupWaiter(Destination d) {
            hash = null;
            name = null;
            nonce = 0;
            destination = d;
            callback = null;
        }

        /**
         * <p>Waits for a destination lookup by hash, with a callback.
         *
         * @param h the hash to look up
         * @param nonce the nonce to match the reply with
         * @param callback the callback to run with the result
         * @since 0.9.67
         */
        public LookupWaiter(Hash h, long nonce, LookupCallback callback) {
            this.hash = h;
            this.name = null;
            this.nonce = nonce;
            this.callback = callback;
        }

        /**
         * <p>Waits for a destination lookup by name, with a callback.
         *
         * @param name the local name to look up
         * @param nonce the nonce to match the reply with
         * @param callback the callback to run with the result
         * @since 0.9.67
         */
        public LookupWaiter(String name, long nonce, LookupCallback callback) {
            this.hash = null;
            this.name = name;
            this.nonce = nonce;
            this.callback = callback;
        }
    }

    /**
     * <p>Clear the lookup cache.
     *
     * @since 0.9.20
     */
    public static void clearCache() {
        synchronized (_lookupCache) {_lookupCache.clear();}
    }

    /**
     * <p>Blocking. Waits a max of 10 seconds by default.
     * See lookupDest with maxWait parameter to change.
     * Implemented in 0.8.3 in I2PSessionImpl;
     * previously was available only in {@link I2PSimpleSession}.
     * Multiple outstanding lookups are now allowed.
     *
     * @return null on failure
     */
    @Override
    public Destination lookupDest(Hash h) throws I2PSessionException {
        return lookupDest(h, (long) 10*1000);
    }

    /**
     * <p>Blocking. Waits a max of 10 seconds by default.
     *
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @return null on failure
     * @since 0.8.3
     */
    @Override
    public Destination lookupDest(Hash h, long maxWait) throws I2PSessionException {
        synchronized (_lookupCache) {
            Destination rv = _lookupCache.get(h);
            if (rv != null) {return rv;}
        }
        synchronized (_stateLock) {
            if (STATES_CLOSED_OR_OPENING.contains(_state)) { // not before GOTDATE
                if (_log.shouldInfo()) {_log.info("Session closed -> Cannot lookup [" + h.toShortBase32() + "]");}
                return null;
            }
        }
        LookupWaiter waiter;
        long nonce;
        if (_routerSupportsHostLookup) {
            nonce = _lookupID.incrementAndGet() & 0x7fffffff;
            waiter = new LookupWaiter(h, nonce);
        } else {
            nonce = 0; // won't be used
            waiter = new LookupWaiter(h);
        }
        _pendingLookups.offer(waiter);
        Destination rv = null;
        try {
            if (_routerSupportsHostLookup) {
                if (_log.shouldInfo()) {
                    _log.info("Sending HostLookup for [" + h.toShortBase32() + "]");
                }
                SessionId id = _sessionId;
                if (id == null)
                    id = DUMMY_SESSION;
                sendMessage_unchecked(new HostLookupMessage(id, h, nonce, maxWait));
            } else {
                if (_log.shouldInfo()) {_log.info("Sending DestLookup for [" + h.toShortBase32() + "]");}
                sendMessage_unchecked(new DestLookupMessage(h));
            }
            try {
                synchronized (waiter) {
                    waiter.wait(maxWait);
                    rv = waiter.destination;
                }
            } catch (InterruptedException ie) {throw new I2PSessionException("Interrupted waiting for the destination to appear", ie);}
        } finally {_pendingLookups.remove(waiter);}
        return rv;
    }

    /**
     * <p>Ask the router to lookup a Destination by host name.
     * Blocking. Waits a max of 10 seconds by default.
     * <p>
     * This only makes sense for a b32 hostname, OR outside router context.
     * Inside router context, just query the naming service.
     * Outside router context, this does NOT query the context naming service.
     * Do that first if you expect a local addressbook.
     * <p>
     * This will log a warning for non-b32 in router context.
     * <p>
     * See interface for suggested implementation.
     * <p>
     * Requires router side to be 0.9.11 or higher. If the router is older,
     * this will return null immediately.
     *
     * @since 0.9.11
     */
    @Override
    public Destination lookupDest(String name) throws I2PSessionException {
        return lookupDest(name, (long) 10*1000);
    }

    /**
     * <p>Ask the router to lookup a Destination by host name.
     * Blocking. See above for details.
     *
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @return null on failure
     * @since 0.9.11
     */
    @Override
    public Destination lookupDest(String name, long maxWait) throws I2PSessionException {
        LookupWaiter waiter = x_lookupDest(name, maxWait);
        if (waiter == null) {return null;}
        synchronized (waiter) {return waiter.destination;}
    }

    /**
     * <p>Ask the router to lookup a Destination by host name.
     * Blocking. See above for details.
     * Same as {@link #lookupDest} but with a failure code in the return value.
     *
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @return non-null
     * @since 0.9.43
     */
    @Override
    public LookupResult lookupDest2(String name, long maxWait) throws I2PSessionException {
        LookupWaiter waiter = x_lookupDest(name, maxWait);
        if (waiter == null) {return LOOKUP_FAILURE;}
        synchronized (waiter) {
            int code = waiter.code;
            Destination d = waiter.destination;
            if (d == null && code == LookupResult.RESULT_SUCCESS) {
                code = LookupResult.RESULT_FAILURE;
            }
            return new LkupResult(code, d);
        }
    }

    /**
     * <p>Ask the router to lookup a Destination by host name.
     * Blocking. See above for details.
     *
     * @param name the hostname to look up
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @return null on failure
     * @throws I2PSessionException if the thread is interrupted while waiting
     *                             for the router's reply
     * @since 0.9.11
     */
    private LookupWaiter x_lookupDest(String name, long maxWait) throws I2PSessionException {
        if (name.isEmpty()) {return null;}
        if (name.length() >= 516) { // Shortcut for b64
            try {return new LookupWaiter(new Destination(name));}
            catch (DataFormatException dfe) {return null;}
        }
        if (name.length() >= 256 && !_context.isRouterContext()) {return null;} // won't fit in Mapping
        synchronized (_lookupCache) {
            Destination rv = _lookupCache.get(name);
            if (rv != null) {return new LookupWaiter(rv);}
        }
        if (isClosed()) {
            if (_log.shouldInfo()) {_log.info("Session closed -> Cannot lookup " + name);}
            return null;
        }
        if (!_routerSupportsHostLookup) {
            // do them a favor and convert to Hash lookup
            if (name.length() == 60 && name.toLowerCase(Locale.US).endsWith(".b32.i2p")) {
                return new LookupWaiter(lookupDest(Hash.create(Base32.decode(name.toLowerCase(Locale.US).substring(0, 52))), maxWait));
            }
            // else unsupported
            if (_log.shouldWarn()) {_log.warn("Router does not support HostLookup for " + name);}
            return null;
        }
        int nonce = _lookupID.incrementAndGet() & 0x7fffffff;
        LookupWaiter waiter = new LookupWaiter(name, nonce);
        _pendingLookups.offer(waiter);
        try {
            if (_log.shouldInfo()) {_log.info("Sending HostLookup for " + name);}
            SessionId id = _sessionId;
            if (id == null) {id = DUMMY_SESSION;}
            sendMessage_unchecked(new HostLookupMessage(id, name, nonce, maxWait));
            try {
                synchronized (waiter) {
                    waiter.wait(maxWait);
                    return waiter;
                }
            } catch (InterruptedException ie) {throw new I2PSessionException("Interrupted waiting for the connection to be accepted", ie);}
        } finally {_pendingLookups.remove(waiter);}
    }

    /**
     * <p>Lookup a Destination by hostname.
     * Non-blocking.
     * If the result is cached or there is an immediate failure,
     * the result code will be something other than RESULT_DEFERRED, and the callback will NOT be called.
     *
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @param callback to return the result, non-null
     * @return non-null. If result code is RESULT_DEFERRED, callback will be called later
     * @since 0.9.67
     */
    @Override
    public LookupResult lookupDest(Hash h, long maxWait, LookupCallback callback) throws I2PSessionException {
        synchronized (_lookupCache) {
            Destination rv = _lookupCache.get(h);
            if (rv != null)
                return new LkupResult(LookupResult.RESULT_SUCCESS, rv);
        }
        synchronized (_stateLock) {
            // not before GOTDATE
            if (STATES_CLOSED_OR_OPENING.contains(_state))
                return LOOKUP_FAILURE;
        }
        if (!_routerSupportsHostLookup) {
            // older than 0.9.11, won't happen
            throw new I2PSessionException("Router does not support HostLookup for " + h);
        }
        int nonce = _lookupID.incrementAndGet() & 0x7fffffff;
        LookupWaiter waiter = new LookupWaiter(h, nonce, callback);
        _pendingLookups.offer(waiter);
        if (_log.shouldLog(Log.INFO))
            _log.info("Sending HostLookup for " + h);
        SessionId id = _sessionId;
        if (id == null)
            id = DUMMY_SESSION;
        if (maxWait > 60*1000)
            maxWait = (long) 60*1000;
        try {
            sendMessage_unchecked(new HostLookupMessage(id, h, nonce, maxWait));
        } catch (I2PSessionException ise) {
            _pendingLookups.remove(waiter);
            throw ise;
        }
        new LookupExpiration(waiter, maxWait);
        return new LkupResult(nonce);
    }

    /**
     * <p>Lookup a Destination by hash.
     * Non-blocking.
     * If the result is cached or there is an immediate failure,
     * the result code will be something other than RESULT_DEFERRED, and the callback will NOT be called.
     *
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @param callback to return the result, non-null
     * @return non-null. If result code is RESULT_DEFERRED, callback will be called later
     * @since 0.9.67
     */
    @Override
    public LookupResult lookupDest(String name, long maxWait, LookupCallback callback) throws I2PSessionException {
        if (name.isEmpty())
            return LOOKUP_FAILURE;
        // Shortcut for b64
        if (name.length() >= 516) {
            try {
                Destination rv = new Destination(name);
                return new LkupResult(LookupResult.RESULT_SUCCESS, rv);
            } catch (DataFormatException dfe) {
                return LOOKUP_FAILURE;
            }
        }
        // won't fit in Mapping
        if (name.length() >= 256 && !_context.isRouterContext())
            return LOOKUP_FAILURE;
        synchronized (_lookupCache) {
            Destination rv = _lookupCache.get(name);
            if (rv != null)
                return new LkupResult(LookupResult.RESULT_SUCCESS, rv);
        }
        synchronized (_stateLock) {
            // not before GOTDATE
            if (STATES_CLOSED_OR_OPENING.contains(_state))
                return LOOKUP_FAILURE;
        }
        if (!_routerSupportsHostLookup) {
            // older than 0.9.11, won't happen
            throw new I2PSessionException("Router does not support HostLookup for " + name);
        }
        int nonce = _lookupID.incrementAndGet() & 0x7fffffff;
        LookupWaiter waiter = new LookupWaiter(name, nonce, callback);
        _pendingLookups.offer(waiter);
        if (_log.shouldLog(Log.INFO))
            _log.info("Sending HostLookup for " + name);
        SessionId id = _sessionId;
        if (id == null)
            id = DUMMY_SESSION;
        if (maxWait > 60*1000)
            maxWait = (long) 60*1000;
        try {
            sendMessage_unchecked(new HostLookupMessage(id, name, nonce, maxWait));
        } catch (I2PSessionException ise) {
            _pendingLookups.remove(waiter);
            throw ise;
        }
        new LookupExpiration(waiter, maxWait);
        return new LkupResult(nonce);
    }

    /**
     * <p>Timeout for async lookup, if the router does not respond.
     * Should rarely happen.
     *
     * @since 0.9.67
     */
    private class LookupExpiration extends SimpleTimer2.TimedEvent {
        /** <p>The waiter whose lookup timed out. */
        private final LookupWaiter w;

        /**
         * <p>Prepares to time out one destination lookup.
         *
         * @param waiter the waiter to expire
         * @param maxWait ms to wait before expiring
         */
        public LookupExpiration(LookupWaiter waiter, long maxWait) {
            super(_context.simpleTimer2(), maxWait + 100);
            w = waiter;
        }
        public void timeReached() {
            if (_pendingLookups.remove(w)) {
                // router should always have responded
                if (_log.shouldWarn())
                    _log.warn(getPrefix() + "-> Router did not respond to a lookup * Nonce: " + w.nonce);
                if (w.callback != null) {
                    // callback should always be present
                    LkupResult result = new LkupResult(LookupResult.RESULT_FAILURE, null, (int) w.nonce);
                    w.callback.complete(result);
                }
            }
        }
    }

    /**
     * <p>Blocking. Waits a max of 5 seconds.
     * But shouldn't take long.
     * Implemented in 0.8.3 in I2PSessionImpl;
     * previously was available only in I2PSimpleSession.
     * Multiple outstanding lookups are now allowed.
     *
     * @return null on failure
     */
    @Override
    public int[] bandwidthLimits() throws I2PSessionException {
        synchronized (_stateLock) {
            // not before GOTDATE
            if (STATES_CLOSED_OR_OPENING.contains(_state)) {
                if (_log.shouldInfo()) {_log.info("Session for " + getName() + " closed -> Cannot get bandwidth limits");}
                return null;
            }
        }
        sendMessage_unchecked(new GetBandwidthLimitsMessage());
        try {synchronized (_bwReceivedLock) {_bwReceivedLock.wait((long) 5*1000);}}
        catch (InterruptedException ie) {throw new I2PSessionException("Interrupted waiting for bandwidth limits from the router", ie);}
        return _bwLimits;
    }

    /**
     * <p>Send blinding info to a peer.
     *
     * @since 0.9.43
     */
    @Override
    public void sendBlindingInfo(BlindData bd) throws I2PSessionException {
        if (!_routerSupportsBlindingInfo) {throw new I2PSessionException("Router does not support BlindingInfo");}
        if (_log.shouldInfo()) {_log.info("Sending BlindingInfo");}
        SessionId id = _sessionId;
        if (id == null) {id = DUMMY_SESSION;}
        sendMessage_unchecked(new BlindingInfoMessage(bd, id));
    }

    /**
     * <p>Always valid in RouterContext. Returns null if not yet connected in {@link I2PAppContext}.
     *
     * @return null if unknown
     * @since 0.9.46
     */
    @Override
    public String getRouterVersion() {
        if (_context.isRouterContext()) {return CoreVersion.PUBLISHED_VERSION;}
        return _routerVersion;
    }

    /** <p>Update the last activity timestamp. */
    protected void updateActivity() {
        _lastActivity.set(_context.clock().now());
        if (_isReduced) {
            _isReduced = false;
            if (_log.shouldWarn()) {
                _log.warn(getPrefix() + "-> Restoring the configured tunnel quantity");
            }
            try {_producer.updateTunnels(this, 0);}
            catch (I2PSessionException ise) {
                _log.error(getPrefix() + "-> Restoring the configured tunnel quantity failed", ise);
            }
        }
    }

    /**
     * <p>Time of last session activity in milliseconds.
     * @return the last activity timestamp
     */
    public long lastActivity() {return _lastActivity.get();}

    /** <p>Mark the session as reduced. */
    public void setReduced() {_isReduced = true;}

    /** <p>Starts the thread that closes idle sessions. */
    private void startIdleMonitor() {
        _isReduced = false;
        boolean reduce = Boolean.parseBoolean(_options.getProperty("i2cp.reduceOnIdle"));
        boolean close = Boolean.parseBoolean(_options.getProperty("i2cp.closeOnIdle"));
        if (reduce || close) {
            updateActivity();
            _context.simpleTimer2().addEvent(new SessionIdleTimer(_context, this, reduce, close), SessionIdleTimer.MINIMUM_TIME);
        }
    }

    /**
     * <p>The session's identity for logging: the short hash of its own destination,
     * then the name and state. Trimmed, so a session interpolated as a value -
     * {@code " * Session: " + session} - does not end the log line with a space.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(64);
        if (_myDestination != null) {
            if (_shortHash == null)
                _shortHash = _myDestination.calculateHash().toShortBase32();
            buf.append("[").append(_shortHash).append(']');
        } else {buf.append("[null dest]");}
        buf.append(' ').append(getPrefix().trim());
        return buf.toString();
    }
}
