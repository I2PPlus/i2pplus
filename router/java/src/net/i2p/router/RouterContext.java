package net.i2p.router;

import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.RoutingKeyGenerator;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.internal.InternalClientManager;
import net.i2p.router.client.ClientManagerFacadeImpl;
import net.i2p.router.crypto.ElGamalAESEngine;
import net.i2p.router.crypto.TransientSessionKeyManager;
import net.i2p.router.crypto.ratchet.ECIESAEADEngine;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.router.dummy.*;
import net.i2p.router.message.GarlicMessageParser;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseSegmentor;
import net.i2p.router.networkdb.kademlia.SegmentedNetworkDatabaseFacade;
import net.i2p.router.peermanager.PeerManagerFacadeImpl;
import net.i2p.router.peermanager.ProfileManagerImpl;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.startup.RouterAppManager;
import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.transport.FIFOBandwidthLimiter;
import net.i2p.router.transport.OutboundMessageRegistry;
import net.i2p.router.tunnel.TunnelDispatcher;
import net.i2p.router.tunnel.pool.TunnelPoolManager;
import net.i2p.util.I2PProperties.I2PPropertyCallback;
import net.i2p.util.KeyRing;

/**
 * <p>
 * Extended application context that provides centralized resource coordination for router instances.
 * Manages subsystem access, configuration, and resource isolation to enable multiple router instances within the same JVM without conflicts.
 */
public class RouterContext extends I2PAppContext {
    /** <p>The router object that created this context. */
    private final Router _router;
    /** <p>Manager of the I2CP client connections. */
    private ClientManagerFacade _clientManagerFacade;
    /** <p>Manager of the router's internal clients. */
    private InternalClientManager _internalClientManager;
    /** <p>Pool of reusable client messages. */
    private ClientMessagePool _clientMessagePool;
    /** <p>Queue of scheduled router jobs. */
    private JobQueue _jobQueue;
    /** <p>Pool of inbound network messages. */
    private InNetMessagePool _inNetMessagePool;
    /** <p>Pool of outbound network messages. */
    private OutNetMessagePool _outNetMessagePool;
    /** <p>Recent message ids for duplicate detection. */
    private MessageHistory _messageHistory;
    /** <p>Registry of outbound message handlers. */
    private OutboundMessageRegistry _messageRegistry;
    /** <p>The router's network database. */
    private SegmentedNetworkDatabaseFacade _netDb;
    /** <p>Manager of our session keys. */
    private KeyManager _keyManager;
    /** <p>The transport and message comm system. */
    private CommSystemFacade _commSystem;
    /** <p>Organizer of the peer profiles. */
    private ProfileOrganizer _profileOrganizer;
    /** <p>Manager of peer connections and tests. */
    private PeerManagerFacade _peerManagerFacade;
    /** <p>Manager of the peer profiles. */
    private ProfileManager _profileManager;
    /** <p>The bandwidth limiter for transports. */
    private FIFOBandwidthLimiter _bandwidthLimiter;
    /** <p>Manager of the tunnel pools. */
    private TunnelManagerFacade _tunnelManager;
    /** <p>Dispatcher of messages through tunnels. */
    private TunnelDispatcher _tunnelDispatcher;
    /** <p>Publisher of the router statistics. */
    private StatisticsManager _statPublisher;
    /** <p>The banlist of bad routers. */
    private Banlist _banlist;
    /** <p>The blocklist of bad networks. */
    private Blocklist _blocklist;
    /** <p>Validator of inbound messages. */
    private MessageValidator _messageValidator;
    /** <p>The router's connection throttle. */
    private RouterThrottle _throttle;
    /** <p>Manager of the router's internal apps. */
    private RouterAppManager _appManager;
    /** <p>Generator of our routing keys. */
    private RouterKeyGenerator _routingKeyGenerator;
    /** <p>Parser of garlic messages. */
    private GarlicMessageParser _garlicMessageParser;
    /** <p>Engine for the legacy ElGamal-AES encryption. */
    private ElGamalAESEngine _elGamalAESEngine;
    /** <p>Engine for the ratchet encryption types. */
    private ECIESAEADEngine _eciesEngine;
    /** <p>Tasks run at the end of final shutdown. */
    private final Set<Runnable> _finalShutdownTasks;
    /** <p>True once the context components are built. */
    private volatile boolean _initialized;
    /** <p>Lock for the first group of components. */
    private final Object _lock1 = new Object();
    /** <p>Lock for the second group of components. */
    private final Object _lock2 = new Object();
    /** <p>Lock for the third group of components. */
    private final Object _lock3 = new Object();

    /** <p>All live router contexts. */
    private static final List<RouterContext> _contexts = new CopyOnWriteArrayList<>();

    /**
     * <p>Caller MUST call {@link #initAll()} after instantiation.
     *
     * @param router may be null for unit tests if you are careful
     */
    public RouterContext(Router router) { this(router, null); }

    /**
     * <p>Caller MUST call initAll() after instantiation.
     *
     * @param router may be null for unit tests if you are careful
     * @param envProps configuration properties to override the defaults, or null to use none
     */
    public RouterContext(Router router, Properties envProps) {
        this(router, envProps, true);
    }

    /**
     * <p>Caller MUST call initAll() after instantiation.
     * NOT a public API, for use by Router only, NOT for external use.
     *
     * @param router may be null for unit tests if you are careful
     * @param envProps configuration properties to override the defaults, or null to use none
     * @param doInit should this context be used as the global one (if necessary)?
     *               Will only apply if there is no global context now.
     *               If false, caller should call {@link #setGlobalContext} afterwards.
     *
     * @since 0.9.33
     */
    RouterContext(Router router, Properties envProps, boolean doInit) {
        super(doInit, filterProps(envProps));
        _router = router;
        if (router == null) {
            // disable NTP when doing unit tests
            _overrideProps.setProperty("time.disabled", "true");
        }

        // Disabled here so that the router can get a context and get the
        // directory locations from it, to do an update, without having
        if (!_contexts.isEmpty())
            logManager().getLog(RouterContext.class).warn("Warning - More than one router in this JVM");
        _finalShutdownTasks = new CopyOnWriteArraySet<>();
        if (doInit) {
            // Bad practice, adding this to static List in constructor.
            // doInit will be false when instantiated via Router.
            _contexts.add(this);
            _finalShutdownTasks.add(new CleanupTask(this));
        }
    }

    /**
     * <p>The default context, unless there is one already.
     * NOT a public API, for use by Router only, NOT for external use.
     *
     * @param ctx context constructed with doInit = false
     * @return success (false if previously set)
     * @since 0.9.33
     */
    static boolean setGlobalContext(RouterContext ctx) {
        _contexts.add(ctx);
        ctx._finalShutdownTasks.add(new CleanupTask(ctx));
        return I2PAppContext.setGlobalContext(ctx);
    }

    /**
     * <p>Properties where the defaults must be different from those
     * in {@link I2PAppContext}.
     * <p>
     * Unless we are explicitly disabling the timestamper, we want to use it.
     * We need this now as the new timestamper default is disabled (so we don't
     * have each I2PAppContext creating their own SNTP queries all the time)
     * <p>
     * Set more PRNG buffers, as the default is now small for the I2PAppContext.
     *
     * @param envProps the properties to filter, may be null
     * @return the same properties with the router defaults added, never null
     */

    private static final Properties filterProps(Properties envProps) {
        if (envProps == null) {envProps = new Properties();}
        envProps.computeIfAbsent("time.disabled", key -> "false");
        envProps.computeIfAbsent("prng.buffers", key -> {
            long maxBuffs = 10;
            return Long.toString(maxBuffs / 2);
        });
        return envProps;
    }

    /**
     * <p>Remove a property provided during the context construction.
     * Only for use by the router. Others use {@link net.i2p.router.Router#saveConfig}.
     *
     * @param propName The name of the property.
     */
    void removeProperty(String propName) {
        _overrideProps.remove(propName);
    }

    /**
     * <p>Add a callback for property changes.
     *
     * @param callback the callback to be notified of property changes
     */
    public void addPropertyCallback(I2PPropertyCallback callback) {
        _overrideProps.addCallBack(callback);
    }

    /**
     * <p>The following properties may be used to replace various parts
     * of the context with dummy implementations for testing, by setting
     * the property to "true":
     * <pre>
     *  i2p.dummyClientFacade
     *  i2p.dummyNetDb
     *  i2p.dummyPeerManager
     *  i2p.dummyTunnelManager
     *  i2p.vmCommSystem (transport)
     * </pre>
     */
    public synchronized void initAll() {
        if (_initialized)
            throw new IllegalStateException();
        if (!getBooleanProperty("i2p.dummyClientFacade")) {
            ClientManagerFacadeImpl cmfi = new ClientManagerFacadeImpl(this);
            _clientManagerFacade = cmfi;
            _internalClientManager = cmfi;
        } else {
            _clientManagerFacade = new DummyClientManagerFacade(this);
            // internal client manager is null
        }
        _elGamalAESEngine = new ElGamalAESEngine(this);
        _eciesEngine = new ECIESAEADEngine(this);
        _garlicMessageParser = new GarlicMessageParser(this);
        _clientMessagePool = new ClientMessagePool(this);
        _jobQueue = new JobQueue(this);
        _jobQueue.startup();
        _inNetMessagePool = new InNetMessagePool(this);
        _outNetMessagePool = new OutNetMessagePool(this);
        _messageHistory = new MessageHistory(this);
        _messageRegistry = new OutboundMessageRegistry(this);
        _routingKeyGenerator = new RouterKeyGenerator(this);
        if (!getBooleanProperty("i2p.dummyNetDb"))
            _netDb = new FloodfillNetworkDatabaseSegmentor(this);
        else
            _netDb = new DummyNetworkDatabaseSegmentor(this);
        _keyManager = new KeyManager(this);
        if (!getBooleanProperty("i2p.vmCommSystem"))
            _commSystem = new CommSystemFacadeImpl(this);
        else
            _commSystem = new VMCommSystem(this);
        _profileOrganizer = new ProfileOrganizer(this);
        if (!getBooleanProperty("i2p.dummyPeerManager"))
            _peerManagerFacade = new PeerManagerFacadeImpl(this);
        else
            _peerManagerFacade = new DummyPeerManagerFacade();
        _profileManager = new ProfileManagerImpl(this);
        _bandwidthLimiter = new FIFOBandwidthLimiter(this);
        if (!getBooleanProperty("i2p.dummyTunnelManager"))
            _tunnelManager = new TunnelPoolManager(this);
        else
            _tunnelManager = new DummyTunnelManagerFacade();
        _tunnelDispatcher = new TunnelDispatcher(this);
        _statPublisher = new StatisticsManager(this);
        _banlist = new Banlist(this);
        _blocklist = new Blocklist(this);
        _messageValidator = new MessageValidator(this);
        _throttle = new RouterThrottleImpl(this);
        _appManager = new RouterAppManager(this);
        _initialized = true;
    }

    /**
     * <p>Retrieve the list of router contexts currently instantiated in this JVM.
     * This will always contain only one item (except when a simulation per the
     * MultiRouter is going on).
     *
     * @return an unmodifiable list (as of 0.8.8). May be empty.
     */
    public static List<RouterContext> listContexts() {
        return Collections.unmodifiableList(_contexts);
    }

    /**
     * <p>Same as {@link #listContexts()} but package private and modifiable.
     * The list should only be modified when a new
     * context is created or a router is shut down.
     *
     * @return the modifiable list of router contexts registered in this JVM
     * @since 0.8.8
     */
    static List<RouterContext> getContexts() {
        return _contexts;
    }

    /**
     * <p>Kill the global I2PAppContext, so it isn't still around
     * when we restart in the same JVM (Android).
     * Only do this if there are no other routers in the JVM.
     *
     * @since 0.8.8
     */
    static void killGlobalContext() {
        synchronized (I2PAppContext.class) {
            _globalAppContext = null;
        }
    }

    /**
     * <p>What router is this context working for?
     *
     * @return the Router instance, or null when constructed for unit tests
     */
    public Router router() { return _router; }

    /**
     * <p>Convenience method for getting the router hash.
     * Equivalent to context.{@link #router()}.getRouterInfo().getIdentity().getHash().
     *
     * @return may be null if called very early
     */
    public Hash routerHash() {
        if (_router == null) {return null;}
        return _router.getRouterHash();
    }

    /**
     * <p>How are we coordinating clients for the router?
     *
     * @return the ClientManagerFacade instance
     */
    public ClientManagerFacade clientManager() { return _clientManagerFacade; }
    /**
     * <p>Where do we toss messages for the clients (and where do we get client messages
     * to forward on from)?
     *
     * @return the ClientMessagePool instance
     */
    public ClientMessagePool clientMessagePool() { return _clientMessagePool; }
    /**
     * <p>Where do we get network messages from (aka where does the comm system dump what
     * it reads)?
     *
     * @return the InNetMessagePool instance
     */
    public InNetMessagePool inNetMessagePool() { return _inNetMessagePool; }
    /**
     * <p>Where do we put messages that the router wants to forwards onto the network?
     *
     * @return the OutNetMessagePool instance
     */
    public OutNetMessagePool outNetMessagePool() { return _outNetMessagePool; }
    /**
     * <p>Tracker component for monitoring what messages are wrapped in what containers
     * and how they proceed through the network.  This is fully for debugging, as when
     * a large portion of the network tracks their messages through this messageHistory
     * and submits their logs, we can correlate them and watch as messages flow from
     * hop to hop.
     *
     * @return the MessageHistory instance
     */
    public MessageHistory messageHistory() { return _messageHistory; }
    /**
     * <p>The registry is used by outbound messages to wait for replies.
     *
     * @return the OutboundMessageRegistry instance
     */
    public OutboundMessageRegistry messageRegistry() { return _messageRegistry; }

    /**
     * <p>The network database segmentor for advanced database access.
     *
     * @return the SegmentedNetworkDatabaseFacade instance
     * @since 0.9.61
     */
    public SegmentedNetworkDatabaseFacade netDbSegmentor() { return _netDb; }

    /**
     * <p>The main network database facade for standard database operations.
     *
     * @return the NetworkDatabaseFacade for the main network
     */
    public NetworkDatabaseFacade netDb() { return _netDb.mainNetDB(); }

    /**
     * <p>The client netDb for the given id.
     * Will return the main netDb if
     * the dbid is null or the client db is not found.
     *
     * @param id may be null
     * @return non-null
     * @since 0.9.61
     */
    public NetworkDatabaseFacade clientNetDb(Hash id) { return _netDb.clientNetDB(id); }

    /**
     * <p>The actual driver of the router, where all jobs are enqueued and processed.
     *
     * @return the JobQueue instance
     */
    public JobQueue jobQueue() { return _jobQueue; }

    /**
     * <p>Coordinates the router's ElGamal and DSA keys, as well as any keys given
     * to it by clients as part of a LeaseSet.
     *
     * @return the KeyManager instance
     */
    public KeyManager keyManager() { return _keyManager; }

    /**
     * <p>How do we pass messages from our outNetMessagePool to another router.
     *
     * @return the CommSystemFacade instance
     */
    public CommSystemFacade commSystem() { return _commSystem; }

    /**
     * <p>Organize the peers we know about into various tiers, profiling their
     * performance and sorting them accordingly.
     *
     * @return the ProfileOrganizer instance
     */
    public ProfileOrganizer profileOrganizer() { return _profileOrganizer; }

    /**
     * <p>Minimal interface for selecting peers for various tasks based on given
     * criteria.  This is kept seperate from the profile organizer since this
     * logic is independent of how the peers are organized (or profiled even).
     *
     * @return the PeerManagerFacade instance
     */
    public PeerManagerFacade peerManager() { return _peerManagerFacade; }

    /**
     * <p>Expose a simple API for various router components to take note of
     * particular events that a peer enacts (sends us a message, agrees to
     * participate in a tunnel, etc).
     *
     * @return the ProfileManager instance
     */
    public ProfileManager profileManager() { return _profileManager; }

    /**
     * <p>Coordinate this router's bandwidth limits.
     *
     * @return the FIFOBandwidthLimiter instance
     */
    public FIFOBandwidthLimiter bandwidthLimiter() { return _bandwidthLimiter; }

    /**
     * <p>Coordinate this router's tunnels (its pools, participation, backup, etc).
     * Any configuration for the tunnels is rooted from the context's properties.
     *
     * @return the TunnelManagerFacade instance
     */
    public TunnelManagerFacade tunnelManager() { return _tunnelManager; }

    /**
     * <p>Handle tunnel messages, as well as coordinate the gateways.
     *
     * @return the TunnelDispatcher instance
     */
    public TunnelDispatcher tunnelDispatcher() { return _tunnelDispatcher; }

    /**
     * <p>If the router is configured to, gather up some particularly tasty morsels
     * regarding the stats managed and offer to publish them into the routerInfo.
     *
     * @return the StatisticsManager instance
     */
    public StatisticsManager statPublisher() { return _statPublisher; }

    /**
     * <p>The banlist for managing banned peers.
     *
     * @return the Banlist instance
     */
    public Banlist banlist() { return _banlist; }

    /**
     * <p>The blocklist for managing blocked peers.
     *
     * @return the Blocklist instance
     */
    public Blocklist blocklist() { return _blocklist; }

    /**
     * <p>The router keeps track of messages it receives to prevent duplicates, as
     * well as other criteria for "validity".
     *
     * @return the MessageValidator instance
     */
    public MessageValidator messageValidator() { return _messageValidator; }

    /**
     * <p>The router throttle controller for managing load.
     *
     * @return the RouterThrottle instance
     */
    public RouterThrottle throttle() { return _throttle; }

    @Override
    public String toString() {
        return "RouterContext: " + super.toString() + '\n' +
               _router + '\n' +
               _clientManagerFacade + '\n' +
               _clientMessagePool + '\n' +
               _jobQueue + '\n' +
               _inNetMessagePool + '\n' +
               _outNetMessagePool + '\n' +
               _messageHistory + '\n' +
               _messageRegistry + '\n' +
               _netDb + '\n' +
               _keyManager + '\n' +
               _commSystem + '\n' +
               _profileOrganizer + '\n' +
               _peerManagerFacade + '\n' +
               _profileManager + '\n' +
               _bandwidthLimiter + '\n' +
               _tunnelManager + '\n' +
               _statPublisher + '\n' +
               _banlist + '\n' +
               _messageValidator + '\n';
    }

    /**
     * <p>Tie in the router's config as properties, as well as whatever the
     * I2PAppContext says.
     *
     * @return the value of the named property, taken from {@code router.config} when set and
     * otherwise from the app context, or null if neither defines it
     */
    @Override
    public String getProperty(String propName) {
        if (_router != null) {
            String val = _router.getConfigSetting(propName);
            if (val != null) return val;
        }
        return super.getProperty(propName);
    }
    /**
     * <p>Tie in the router's config as properties, as well as whatever the
     * I2PAppContext says.
     *
     * @return the value of the named property, taken from {@code router.config} when set and
     * otherwise from the app context, or defaultVal if neither defines it
     */
    @Override
    public String getProperty(String propName, String defaultVal) {
        if (_router != null) {
            String val = _router.getConfigSetting(propName);
            if (val != null) return val;
        }
        return super.getProperty(propName, defaultVal);
    }

    /**
     * <p>Return an int with an int default.
     * @return the value of the named property parsed as an int, or defaultVal if it is
     * unset or does not parse as an integer
     */
    @Override
    public int getProperty(String propName, int defaultVal) {
        if (_router != null) {
            String val = _router.getConfigSetting(propName);
            if (val != null) {
                int ival = defaultVal;
                try {
                    ival = Integer.parseInt(val);
                } catch (NumberFormatException nfe) { /* ignored */ }
                return ival;
            }
        }
        return super.getProperty(propName, defaultVal);
    }

    /**
     * <p>Return a long with a long default.
     *
     * @return the value of the named property parsed as a long, or defaultVal if it is
     * unset or does not parse as a long
     * @since 0.9.4
     */
    @Override
    public long getProperty(String propName, long defaultVal) {
        if (_router != null) {
            String val = _router.getConfigSetting(propName);
            if (val != null) {
                long rv = defaultVal;
                try {
                    rv = Long.parseLong(val);
                } catch (NumberFormatException nfe) { /* ignored */ }
                return rv;
            }
        }
        return super.getProperty(propName, defaultVal);
    }

    /**
     * <p>New Properties with system and context properties.
     *
     * @return a fresh copy, never null
     * @since 0.8.4
     */
    @Override
    public Properties getProperties() {
        Properties rv = super.getProperties();
        if (_router != null)
            rv.putAll(_router.getConfigMap());
        return rv;
    }

    @Override
    protected void initializeClock() {
        synchronized (_lock1) {
            if (_clock == null) {
                RouterClock rc = new RouterClock(this);
                rc.start();
                _clock = rc;
            }
            _clockInitialized = true;
        }
    }

    /** <p>Override to support storage in {@code router.config}. */
    @Override
    public KeyRing keyRing() {
        if (!_keyRingInitialized)
            initializeKeyRing();
        return _keyRing;
    }

    @Override
    protected void initializeKeyRing() {
        synchronized (_lock2) {
            if (_keyRing == null)
                _keyRing = new PersistentKeyRing(this);
            _keyRingInitialized = true;
        }
    }

    /**
     * <p>Remove all shutdown tasks from the context.
     * Used during router shutdown to clear pending tasks.
     *
     * @since 0.8.8
     */
    void removeShutdownTasks() {
        _shutdownTasks.clear();
    }

    /**
     * <p>Add a task to be run during final shutdown.
     * This is called after all context resources have been cleaned up.
     * No logging or context resources will be available during task execution.
     *
     * @param task the Runnable to execute during final shutdown
     * @since 0.8.8
     */
    public void addFinalShutdownTask(Runnable task) {
        _finalShutdownTasks.add(task);
    }

    /**
     * <p>The set of final shutdown tasks.
     *
     * @return the Set of Runnable tasks to execute during final shutdown
     * @since 0.8.8
     */
    Set<Runnable> getFinalShutdownTasks() {
        return _finalShutdownTasks;
    }

    /**
     * <p>Use this instead of context instanceof RouterContext.
     *
     * @return true always, as this class is the router's own context
     * @since 0.7.9
     */
    @Override
    public boolean isRouterContext() {
        return true;
    }

    /**
     * <p>Whether {@link #initAll()} has run, and so whether every subsystem is built. A
     * context created for a caller that only needs a clock or a stat manager is never
     * initialized, and it stays in this JVM's context list, so the next caller that asks for
     * "the" context is handed one with no netDb, no job queue and no comm system, and fails
     * in a getter of its own rather than where the empty context came from.
     *
     * @return true once every subsystem has been built
     * @since 0.9.72+
     */
    public boolean isInitialized() {
        return _initialized;
    }

    /**
     * <p>Use this to connect to the router in the same JVM.
     *
     * @return the client manager
     * @since 0.8.3
     */
    @Override
    public InternalClientManager internalClientManager() {
        return _internalClientManager;
    }

    /**
     * <p>The RouterAppManager.
     *
     * @return the RouterAppManager holding this router's client applications
     * @since 0.9.4
     */
    @Override
    public ClientAppManager clientAppManager() {
        return _appManager;
    }

    /**
     * <p>The RouterAppManager.
     * For convenience, same as {@link #clientAppManager()}, no cast required.
     *
     * @return the same RouterAppManager that clientAppManager() returns, already typed
     * as the router-specific subclass
     * @since 0.9.11
     */
    public RouterAppManager routerAppManager() {
        return _appManager;
    }

    /**
     * <p>Create the session key manager for the router, picking the implementation
     * from the router's configured encryption type: a RatchetSKM for an
     * ECIES_X25519 key, otherwise a TransientSessionKeyManager.
     * Overridden here because I2PAppContext returns a dummy SessionKeyManager.
     *
     * @since 0.9.15
     */
    @Override
    protected void initializeSessionKeyManager() {
        synchronized (_lock3) {
            if (_sessionKeyManager == null) {
                PublicKey pk = keyManager().getPublicKey();
                if (_router != null && _router.isFinalShutdownInProgress()) {
                    // dummy, RatchetSKM would start the ECIES threads just to stop them
                    _sessionKeyManager = new SessionKeyManager(this);
                } else if (pk != null && pk.getType() == EncType.ECIES_X25519) {
                    RatchetSKM rskm = new RatchetSKM(this);
                    _sessionKeyManager = rskm;
                } else {
                    TransientSessionKeyManager tskm = new TransientSessionKeyManager(this);
                    _sessionKeyManager = tskm;
                }
            }
            _sessionKeyManagerInitialized = true;
        }
    }

    /**
     * <p>Determine how much do we want to mess with the keys to turn them
     * into something we can route.  This is context specific because we
     * may want to test out how things react when peers don't agree on
     * how to skew.
     * <p>
     * Returns same thing as {@link #routerKeyGenerator()}.
     * Overrides I2PAppContext, returns non-null in RouterContext and null in I2PAppContext.
     *
     * @return non-null
     * @since 0.9.16
     */
    @Override
    public RoutingKeyGenerator routingKeyGenerator() {
        return _routingKeyGenerator;
    }

    /**
     * <p>The routing key generator for this context.
     *
     * @return the RouterKeyGenerator instance
     * @since 0.9.16
     */
    public RouterKeyGenerator routerKeyGenerator() {
        return _routingKeyGenerator;
    }

    /**
     * <p>The garlic message parser for this context.
     * Since we only need one parser instance, this is lazily initialized.
     *
     * @return the GarlicMessageParser instance
     * @since 0.9.20
     */
    public GarlicMessageParser garlicMessageParser() {
        return _garlicMessageParser;
    }

    /**
     * <p>Access the ElGamal/AES+SessionTag engine for this context.  The algorithm
     * makes use of the context's sessionKeyManager to coordinate transparent
     * access to the sessionKeys and sessionTags, as well as the context's elGamal
     * engine (which in turn keeps stats, etc).
     *
     * @return the ElGamalAESEngine instance
     * @since 0.9.38 moved from superclass (app context)
     */
    public ElGamalAESEngine elGamalAESEngine() {
        return _elGamalAESEngine;
    }

    /**
     * <p>Access the ECIES/AEAD engine for this context.  The algorithm
     * makes use of the sessionKeyManager to coordinate transparent
     * access to the sessionKeys and sessionTags.
     *
     * @return the ECIESAEADEngine instance
     * @since 0.9.44
     */
    public ECIESAEADEngine eciesEngine() {
        return _eciesEngine;
    }

    /**
     * <p>How long this router was down before it started, or 0 if unknown.
     * <p>
     * This may be used for a determination of whether to regenerate keys, for example.
     * We use the timestamp of the previous ping file left behind on crash,
     * as set by isOnlyRouterRunning(), if present.
     * Otherwise, the last STOPPED entry in the event log.
     * <p>
     * May take a while to run the first time, if it has to go through the event log.
     * Once called, the result is cached.
     *
     * @return downtime in ms or 0 if unknown
     * @since 0.9.47
     */
    public long getEstimatedDowntime() {
        if (_router == null)
            return 0L;
        return _router.getEstimatedDowntime();
    }

    /**
     * <p>Cleanup task to remove this context from the static contexts list.
     * This prevents memory leaks when routers are shut down.
     */
    private static class CleanupTask implements Runnable {
        /** <p>The context being cleaned up. */
        private final RouterContext _ctx;

        /**
         * <p>Prepares to clean up a dead context.
         *
         * @param ctx the context to clean up
         */
        CleanupTask(RouterContext ctx) {
            _ctx = ctx;
        }

        @Override
        public void run() {
            _contexts.remove(_ctx);
        }
    }
}
