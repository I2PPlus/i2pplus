package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import freenet.support.CPUInformation.CPUID;
import freenet.support.CPUInformation.UnknownCPUException;
import gnu.getopt.Getopt;
import java.io.File;
import java.io.IOException;
import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.i2p.client.impl.I2PSessionImpl;
import net.i2p.crypto.SigUtil;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.crypto.FamilyKeyCrypto;
import net.i2p.router.message.GarlicMessageHandler;
import net.i2p.router.networkdb.PublishLocalRouterInfoJob;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.startup.CreateRouterInfoJob;
import net.i2p.router.startup.DataDirMigration;
import net.i2p.router.startup.HttpBlockReadme;
import net.i2p.router.startup.IdentityDirReadme;
import net.i2p.router.startup.KeyDirReadme;
import net.i2p.router.startup.PortableWorkingDir;
import net.i2p.router.startup.StartupJob;
import net.i2p.router.startup.WorkingDir;
import net.i2p.router.sybil.Analysis;
import net.i2p.router.tasks.*;
import net.i2p.router.transport.FIFOBandwidthLimiter;
import net.i2p.router.transport.UPnPScannerCallback;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.util.EventLog;
import net.i2p.router.util.LauncherPaths;
import net.i2p.stat.Rate;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.ByteCache;
import net.i2p.util.FileUtil;
import net.i2p.util.FortunaRandomSource;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.OrderedProperties;
import net.i2p.util.ReusableGZIPInputStream;
import net.i2p.util.ReusableGZIPOutputStream;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

/**
 * <p>
 * Core router implementation that manages I2P node lifecycle, configuration, and subsystem coordination.
 * Handles startup/shutdown, router info management, bandwidth capabilities, and provides the main entry point for both embedded and standalone router operation.
 * <p>
 * For embedded use, instantiate, call setKillVMOnEnd(false), and then call {@link #runRouter()}.
 */
public class Router implements RouterClock.ClockShiftListener {
    /** <p>Logger for the router. */
    private Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The router's config properties. */
    private final Map<String, String> _config;
    /** <p>Full path to the config file. */
    private String _configFilename;
    /** <p>Our router info, null until we have one. */
    private RouterInfo _routerInfo;
    /** <p>Lock guarding the router info. */
    private final ReentrantReadWriteLock _routerInfoLock = new ReentrantReadWriteLock(false);
    /** <p>Our router identity. */
    private RouterIdentity _routerIdent;
    /** <p>Hash of our router identity. */
    private Hash _routerHash;
    /** <p>Not for external use. */
    public final Object routerInfoFileLock = new Object();
    /** <p>Lock guarding writes to router.config. */
    private final Object _configFileLock = new Object();
    /** <p>When the router was started. */
    private long _started;
    /** <p>Whether shutdown exits the JVM. */
    private volatile boolean _killVMOnEnd;
    /** <p>Exit code set before a graceful shutdown. */
    private int _gracefulExitCode;
    /**
     * <p>Whether the graceful shutdown is on hold while the hosted server tunnels stop
     * on their configured delays. Set before the first timer starts and cleared when
     * the last one finishes, so a second shutdown request cannot start a second round.
     * Guarded by {@code _stateLock}.
     *
     * @since 0.9.72+
     */
    private boolean _gracefulShutdownDeferred;
    /**
     * <p>Counts shutdown requests, so a completion hook from a deferral that has been
     * cancelled or superseded can be recognised and dropped. Guarded by
     * {@code _stateLock}.
     *
     * @since 0.9.72+
     */
    private int _shutdownGeneration;
    /** <p>Listener notified on out-of-memory errors. */
    private I2PThread.OOMEventListener _oomListener;
    /** <p>Hook run when the JVM exits. */
    private ShutdownHook _shutdownHook;
    /** <p>Thread watching for a shutdown request. */
    private I2PThread _gracefulShutdownDetector;
    /** <p>Lock for the shutdown request flag. */
    private Object _gracefulShutdownLock;
    /** <p>Watchdog that restarts a hung router. */
    private RouterWatchdog _watchdog;
    /** <p>Thread running the watchdog. */
    private Thread _watchdogThread;
    /** <p>Thread touching the watchdog timestamp. */
    private MarkLiveliness _markLiveliness;
    /** <p>Log of events shown on the notifications page. */
    private final EventLog _eventLog;
    /** <p>Lock guarding the router state. */
    private final Object _stateLock = new Object();
    /** <p>Current state of the router. */
    private State _state = State.UNINITIALIZED;
    /** <p>Signer for our router family, if configured. */
    private FamilyKeyCrypto _familyKeyCrypto;
    /** <p>Whether loading the family key failed. */
    private boolean _familyKeyCryptoFail;
    /**
     * <p>Lock protecting the family key crypto.
     */
    public final Object _familyKeyLock = new Object();
    /** <p>Callback logging the UPnP scan results. */
    private UPnPScannerCallback _upnpScannerCallback;
    /** <p>How long the router was down before this run. */
    private long _downtime = -1;
    /** <p>The congestion cap last logged, to skip repeat warnings. */
    private char _lastCongestionCap = 0;
    /** <p>History of our bandwidth over time. */
    private BandwidthHistory _bandwidthHistory;

    /**
     * <p>Config string the cached share percentage was parsed from. Written after the
     * value below, and volatile so a reader that matches it sees that value too.
     */
    private volatile String _cachedSharePctProp;
    /** <p>Cached share of tunnels offered to clients. */
    private volatile double _cachedSharePct = DEFAULT_SHARE_PERCENTAGE / 100.0d;

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";
    /**
     * <p>Config property for the router config file location.
     */
    public static final String PROP_CONFIG_FILE = "router.configLocation";

    /**
     * <p>How far a peer's clock may be off and still have the dates it publishes
     * believed: message expirations, router-info publication dates, tunnel
     * build expirations, and the window a message id is remembered as a
     * duplicate. A router three minutes off is a working peer for the rest of
     * the network, so this stays at the value the rest of the network uses.
     *
     * @see #LEASE_FUDGE_FACTOR
     */
    public static final long CLOCK_FUDGE_FACTOR = 60L*1000;

    /**
     * <p>How close to expiry a lease may be and still be used, or still make a
     * lease set count as current. This is a margin on our own tunnel use, not a
     * judgement of a peer's clock, and it is deliberately tighter than
     * {@link #CLOCK_FUDGE_FACTOR}: republishing a lease set a minute before it
     * expires is a netDb write for nothing, while using a lease that has seven
     * seconds left on it is a message that will fail.
     *
     * @since 0.9.72+
     */
    public static final long LEASE_FUDGE_FACTOR = 30L*1000;

    /** <p>Used to differentiate routerInfo files on different networks. */
    private static final int DEFAULT_NETWORK_ID = 2;
    /** <p>Config key for the network id. */
    private static final String PROP_NETWORK_ID = "router.networkID";
    /** <p>The network id we communicate on. */
    private final int _networkID;

    /** <p>Coalesce stats this often - should be a little less than one minute, so the graphs get updated. */
    public static final int COALESCE_TIME = 50*1000;

    /** <p>This puts an 'H' in your routerInfo *.*/
    public static final String PROP_HIDDEN = "router.hiddenMode";
    /** <p>This does not put an 'H' in your routerInfo *.*/
    public static final String PROP_HIDDEN_HIDDEN = "router.isHidden";
    /** <p>New router keys at every restart. Disabled. */
    public static final String PROP_DYNAMIC_KEYS = "router.dynamicKeys";
    /**
     * <p>New router keys once only.
     *
     * @since 0.9.34
     */
    public static final String PROP_REBUILD_KEYS = "router.rebuildKeys";
    /** <p>Deprecated, use {@link #gracefulShutdownInProgress()}. */
    private static final String PROP_SHUTDOWN_IN_PROGRESS = "__shutdownInProgress";
    /**
     * <p>Config property for the inbound exploratory pool random key.
     */
    public static final String PROP_IB_RANDOM_KEY = TunnelPoolSettings.PREFIX_INBOUND_EXPLORATORY + TunnelPoolSettings.PROP_RANDOM_KEY;
    /**
     * <p>Config property for the outbound exploratory pool random key.
     */
    public static final String PROP_OB_RANDOM_KEY = TunnelPoolSettings.PREFIX_OUTBOUND_EXPLORATORY + TunnelPoolSettings.PROP_RANDOM_KEY;
    /** <p>File name for the event log. */
    private static final String EVENTLOG = "eventlog.txt";
    /** <p>Config key recording the loaded jbigi resource. */
    private static final String PROP_JBIGI = "jbigi.loadedResource";
    /** <p>Config key recording the processor the jbigi was chosen for. */
    private static final String PROP_JBIGI_PROCESSOR = "jbigi.lastProcessor";
    /**
     * <p>The update zip file name.
     */
    public static final String UPDATE_FILE = "i2pupdate.zip";
    /** <p>Whether congestion capability letters are published. */
    private static final boolean CONGESTION_CAPS = true;
    /** <p>Seconds allowed for a graceful shutdown. */
    private static final int SHUTDOWN_WAIT_SECS = 60;
    /** <p>Config key for the console's advanced mode. */
    private static final String PROP_ADVANCED = "routerconsole.advanced";
    /** <p>Config key relaxing the congestion cap rules. */
    private static final String PROP_RELAX_CONGESTION_CAP = "router.relaxCongestionCap";

    /**
     * <p>The event log file: {@code eventlog.txt} under the log directory. Package
     * visible so a test can pin where the event log lands without booting a router.
     *
     * @param ctx the context whose log directory holds the event log
     * @return the path of the event log, whether or not it exists yet
     * @since 0.9.72+
     */
    static File eventLogFile(I2PAppContext ctx) {
        return new File(ctx.getLogDir(), EVENTLOG);
    }

    /**
     * <p>Whether advanced mode is enabled.
     *
     * @return true if advanced mode is enabled
     */
    public boolean isAdvanced() {return getContext().getBooleanProperty(PROP_ADVANCED);}
    /** <p>Timezone the router started with, restored on shutdown. */
    private static final String ORIGINAL_TIMEZONE_ID;
    static {
        // If embedding I2P you may wish to disable one or more of the following
        // via the associated System property. Since 0.9.19.
        if (System.getProperty("I2P_DISABLE_DNS_CACHE_OVERRIDE") == null) {
            // grumble about sun's java caching DNS entries *forever* by default
            // so let's just keep 'em for a short time
            String dnsCacheTime = Integer.toString(15*60*1000);
            String dnsNegCacheTime = Integer.toString(5*60*1000);
            System.setProperty("sun.net.inetaddr.ttl", dnsCacheTime);
            System.setProperty("sun.net.inetaddr.negative.ttl", dnsNegCacheTime);
            System.setProperty("networkaddress.cache.ttl", dnsCacheTime);
            System.setProperty("networkaddress.cache.negative.ttl", dnsNegCacheTime);
        }

        if (System.getProperty("I2P_DISABLE_HTTP_KEEPALIVE_OVERRIDE") == null) {
            // (no need for keepalive)
            // Note that doc link above is wrong, it IS capital A Alive
            System.setProperty("http.keepAlive", "false");
        }
        // Save it for LogManager
        ORIGINAL_TIMEZONE_ID = TimeZone.getDefault().getID();
        if (System.getProperty("I2P_DISABLE_TIMEZONE_OVERRIDE") == null) {
            System.setProperty("user.timezone", "GMT");
            // just in case, let's make it explicit...
            TimeZone.setDefault(TimeZone.getTimeZone("GMT"));
        }
        // Note: I2P_DISABLE_OUTPUT_OVERRIDE implemented in startup/WorkingDir.java
    }

    /**
     * <p>Instantiation only. Starts no threads. Does not install updates.
     * RouterContext is created but not initialized.
     * You must call runRouter() after any constructor to start things up.
     * <p>
     * Config file name is "{@code router.config}" unless {@code router.configLocation} set in system properties.
     * <p>
     * See two-arg constructor for more information.
     *
     * @throws IllegalStateException since 0.9.19 if another router with this config is running
     */
    public Router() {this(null, null);}

    /**
     * <p>Instantiation only. Starts no threads. Does not install updates.
     * RouterContext is created but not initialized.
     * You must call runRouter() after any constructor to start things up.
     * <p>
     * Config file name is "{@code router.config}" unless {@code router.configLocation} set in envProps
     * or system properties.
     * <p>
     * See two-arg constructor for more information.
     *
     * @param envProps may be null
     * @throws IllegalStateException since 0.9.19 if another router with this config is running
     */
    public Router(Properties envProps) {this(null, envProps);}

    /**
     * <p>Instantiation only. Starts no threads. Does not install updates.
     * RouterContext is created but not initialized.
     * You must call runRouter() after any constructor to start things up.
     * <p>
     * See two-arg constructor for more information.
     *
     * @param configFilename may be null
     * @throws IllegalStateException since 0.9.19 if another router with this config is running
     */
    public Router(String configFilename) {this(configFilename, null);}

    /**
     * <p>Instantiation only. Starts no threads. Does not install updates.
     * RouterContext is created but not initialized.
     * You must call runRouter() after any constructor to start things up.
     * <p>
     * If configFilename is non-null, configuration is read in from there.
     * Else if envProps is non-null, configuration is read in from the
     * location given in the {@code router.configLocation} property.
     * Else it's read in from the System property {@code router.configLocation}.
     * Else from the file "{@code router.config}".
     * <p>
     * The most important properties are {@code i2p.dir.base} (the install directory, may be read-only)
     * and {@code i2p.dir.config} (the user's configuration/data directory).
     * <p>
     * {@code i2p.dir.base} defaults to user.dir (CWD) but should almost always be set.
     * <p>
     * {@code i2p.dir.config} default depends on OS, user name (to detect if running as a service or not),
     * and auto-detection of whether there appears to be previous data files in the base dir.
     * See WorkingDir for details.
     * If the config dir does not exist, it will be created, and files migrated from the base dir,
     * in this constructor.
     * If files in an existing config dir indicate that another router is already running
     * with this directory, the constructor will delay for several seconds to be sure,
     * and then throw an IllegalStateException.
     *
     * @param configFilename may be null
     * @param envProps may be null
     * @throws IllegalStateException since 0.9.19 if another router with this config is running
     */
    public Router(String configFilename, Properties envProps) {
        _killVMOnEnd = true;
        _gracefulExitCode = -1;
        _config = new ConcurrentHashMap<>();

        if (configFilename == null) {
            if (envProps != null) {_configFilename = envProps.getProperty(PROP_CONFIG_FILE);}
            if (_configFilename == null) {_configFilename = System.getProperty(PROP_CONFIG_FILE, "router.config");}
        } else {_configFilename = configFilename;}

        /**
         * <p>We need the user directory figured out by now, so figure it out here rather than
         * in the RouterContext() constructor.
         * <p>
         * We have not read the config file yet. Therefore the base and config locations
         * are determined solely by properties (first envProps then System), for the purposes
         * of initializing the user's config directory if it did not exist.
         * <p>
         * If the base dir and/or config dir are set in the config file, they wil be used after
         * the initialization of the (possibly different) dirs determined by {@link WorkingDir}.
         * So for now, it doesn't make much sense to set the base or config dirs in the config file -
         * use properties instead. If for some reason, distros need this, we can revisit it.
         * <p>
         * Then add it to envProps (but not _config, we don't want it in the {@code router.config} file)
         * where it will then be available to all via _context.dir()
         * <p>
         * This call also migrates all files to the new working directory, including {@code router.config}.
         */

        // Do we copy all the data files to the new directory? default false
        String migrate = System.getProperty("i2p.dir.migrate");
        boolean migrateFiles = Boolean.parseBoolean(migrate);
        String isPortableStr = System.getProperty("i2p.dir.portableMode");
        boolean isPortable = Boolean.parseBoolean(isPortableStr);
        String userDir = (!isPortable) ? WorkingDir.getWorkingDir(envProps, migrateFiles) : PortableWorkingDir.getWorkingDir(envProps);
        /**
         * <p>
         * Use the {@code router.config} file specified in the {@code router.configLocation} property
         * (default "{@code router.config}")
         * if it is an absolute path, otherwise look in the userDir returned by getWorkingDir replace relative
         * path with absolute.
         */
        File cf = new File(_configFilename);
        if (!cf.isAbsolute()) {
            cf = new File(userDir, _configFilename);
            _configFilename = cf.getAbsolutePath();
        }

        readConfig();

        if (envProps == null) {envProps = new Properties();}
        envProps.putAll(_config);

        if (envProps.getProperty("i2p.dir.config") == null) {envProps.setProperty("i2p.dir.config", userDir);}
        // Save this in the context for the logger and apps that need it
        envProps.setProperty("i2p.systemTimeZone", ORIGINAL_TIMEZONE_ID);

        // Make darn sure we don't have a leftover I2PAppContext in the same JVM
        // e.g. on Android - see finalShutdown() also
        List<RouterContext> contexts = RouterContext.getContexts();
        if (contexts.isEmpty()) {RouterContext.killGlobalContext();}
        else if (SystemVersion.isAndroid()) {
            startupLog("Killing " + contexts.size() + " other routers in this JVM");
            contexts.clear();
            RouterContext.killGlobalContext();
        } else {startupLog("Found " + contexts.size() + " other routers in this JVM");}

        // The important thing that happens here is the directory paths are set and created
        // i2p.dir.router defaults to i2p.dir.config
        // i2p.dir.app defaults to i2p.dir.router
        // i2p.dir.log defaults to a logs/ directory under i2p.dir.router
        // i2p.dir.pid defaults to i2p.dir.router
        // i2p.dir.base defaults to user.dir == $CWD
        _context = new RouterContext(this, envProps, false);
        RouterContext.setGlobalContext(_context);

        // Put the key files and the log files into directories of their own, once.
        // This must happen before the event log is opened below - the pass moves the
        // file the log reads - and before the client applications are loaded, whose
        // configs name the key files the pass moves.
        if (DataDirMigration.migrate(_context)) {
            saveConfig(DataDirMigration.PROP_LAYOUT, Integer.toString(DataDirMigration.LAYOUT_VERSION));
        } else {
            // The process files and the launcher script are reconciled on every start,
            // not once. A launcher script that has not been updated writes them in the
            // data directory for as long as it is used, and a pass that ran once would
            // leave the run directory holding a pid for a service that stopped starts
            // ago.
            DataDirMigration.reconcile(_context);
        }

        // Say what the router's identity directory holds, for the first start that
        // finds no readme there.
        IdentityDirReadme.ensure(_context);

        // Say what is in the key directory, for the first start that has no readme there.
        KeyDirReadme.ensure(_context);

        // Say how the HTTP blocklists are used, for the first start that has no readme there.
        HttpBlockReadme.ensure(_context);

        _eventLog = new EventLog(_context, eventLogFile(_context));

        // This is here so that we can get the directory location from the context for the ping file
        // Check for other router but do not start a thread yet so the update doesn't cause a NCDFE
        if (!SystemVersion.isAndroid()) {
            for (int i = 0; i < 14; i++) {
                // Wrapper can start us up too quickly after a crash, the ping file
                // may still be less than LIVELINESS_DELAY (60s) old.
                // So wait at least 60s to be sure.
                if (isOnlyRouterRunning()) {
                    if (i > 0) {startupLog("No other router running -> Proceeding with startup");}
                    break;
                }
                if (i < 13) {
                    if (i == 0) {
                        startupLog("Another router may be running -> Waiting to be sure");
                    }
                    // yes this is ugly to sleep in the constructor.
                    try {Thread.sleep(5000);}
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    _eventLog.addEvent(EventLog.ABORTED, "Another router running");
                    startupLog("Another router appears to be running");
                    startupLog("Make sure old instances are shut down" +
                               " before starting up a new one.");
                    startupLog("If no other instance is running, delete: " +
                               getPingFile().getAbsolutePath());
                    throw new IllegalStateException(
                                       "Another router appears to be running" +
                                       " - make sure old instances are shut down" +
                                       " before starting up a new one." +
                                       " If no other instance is running, delete: " + getPingFile().getAbsolutePath());
                }
            }
        }

        if (_config.get("router.firstVersion") == null) {
            // These may be useful someday. First added in 0.8.2
            _config.put("router.firstVersion", RouterVersion.VERSION);
            String now = Long.toString(System.currentTimeMillis());
            _config.put("router.firstInstalled", now);
            _config.put("router.updateLastInstalled", now);
            // First added in 0.8.13
            _config.put("router.previousVersion", RouterVersion.VERSION);
            saveConfig();
        }
        int id = DEFAULT_NETWORK_ID;
        String sid = _config.get(PROP_NETWORK_ID);
        if (sid != null) {
            try {
                id = Integer.parseInt(sid);
                if (id < 2 || id > 254) {throw new IllegalArgumentException("Invalid " + PROP_NETWORK_ID);}
            } catch (NumberFormatException nfe) {throw new IllegalArgumentException("Invalid " + PROP_NETWORK_ID);}
        }
        _networkID = id;
        // for testing
        setUPnPScannerCallback(new LoggerCallback());
        changeState(State.INITIALIZED);
        // *********  Start no threads before here ********* //
    }

    /**
     * <p>Initializes the RouterContext.
     * Starts some threads. Does not install updates.
     * All this was in the constructor.
     * <p>
     * Could block for 10 seconds or forever if waiting for entropy.
     *
     * @since 0.8.12
     */
    private void startupStuff() {
        // *********  Start no threads before here ********* //
        _log = _context.logManager().getLog(Router.class);

        // NOW we can start the ping file thread.
        if (!SystemVersion.isAndroid()) {beginMarkingLiveliness();}

        // Apps may use this as an easy way to determine if they are in the router JVM
        // But context.isRouterContext() is even easier...
        // Both of these as of 0.7.9
        // As of 0.9.34, this is FULL_VERSION, not VERSION, which was the same as CoreVersion.VERSION
        // and thus not particularly useful.
        System.setProperty("router.version", RouterVersion.FULL_VERSION);

        // crypto init may block for 10 seconds waiting for entropy
        // we want to do this before context.initAll()
        // which will fire up several things that could block on the PRNG init
        warmupCrypto();

        // NOW we start all the activity
        _context.initAll();

        // Set wrapper.log permissions.
        // Just hope this is the right location, we don't know for sure,
        // but this is the same method used in LogsHelper and we have no complaints.
        // (we could look for the wrapper.config file and parse it I guess...)
        // If we don't have a wrapper, RouterLaunch does this for us.
        if (_context.hasWrapper()) {
            String tmpDir = System.getProperty("java.io.tmpdir");
            File f = new File(tmpDir, "wrapper.log");
            if (!f.exists()) {f = new File(_context.getBaseDir(), "wrapper.log");}
            SecureFileOutputStream.setPerms(f);
        }

        CryptoChecker.warnUnavailableCrypto(_context);

        _routerInfo = null;
        if (_log.shouldInfo()) {_log.info("New router created with config file " + _configFilename);}
        _oomListener = new OOMListener(_context);

        _shutdownHook = new ShutdownHook(_context);
        GracefulShutdown gs = new GracefulShutdown(_context); // NOSONAR S3252 false positive
        _gracefulShutdownLock = gs.getWakeLock();
        _gracefulShutdownDetector = new I2PAppThread(gs, "GraceShutdn", true);
        _gracefulShutdownDetector.setPriority(Thread.NORM_PRIORITY + 1);
        _gracefulShutdownDetector.start();

        _watchdog = new RouterWatchdog(_context);
        _watchdogThread = new I2PAppThread(_watchdog, "RtrWatchdog", true);
        _watchdogThread.setPriority(Thread.MAX_PRIORITY);
        _watchdogThread.start();
    }

    /**
     * <p>Not for external use.
     *
     * @since 0.8.8
     */
    public static final void clearCaches() {
        ByteCache.clearAll();
        SimpleByteCache.clearAll();
        Destination.clearCache();
        Translate.clearCache();
        Hash.clearCache();
        PublicKey.clearCache();
        SigningPublicKey.clearCache();
        SigUtil.clearCaches();
        I2PSessionImpl.clearCache();
        ReusableGZIPInputStream.clearCache();
        ReusableGZIPOutputStream.clearCache();
    }

    /**
     * <p>Configure the router to kill the JVM when the router shuts down, as well
     * as whether to explicitly halt the JVM during the hard fail process.
     * <p>
     * Defaults to true. Set to false for embedded before calling runRouter().
     *
     * @param shouldDie true to kill VM on shutdown, false for embedded use
     */
    public void setKillVMOnEnd(boolean shouldDie) {_killVMOnEnd = shouldDie;}

    /**
     * <p>Check whether the router is configured to kill the JVM on shutdown.
     *
     * @return true if VM will be killed on router shutdown
     */
    public boolean getKillVMOnEnd() {return _killVMOnEnd;}

    /**
     * <p>The absolute path to the router configuration file.
     *
     * @return absolute path to the configuration file
     */
    public String getConfigFilename() {return _configFilename;}

    /**
     * <p>Retrieve a configuration setting by name.
     *
     * @param name the configuration property name
     * @return the configuration value, or null if not set
     */
    public String getConfigSetting(String name) {return _config.get(name);}

    /**
     * <p>An unmodifiable set of all configuration property names.
     * <p>Warning: this is a live view of the configuration - use
     * {@link #saveConfig} or {@link #saveConfig(String, String)} when you
     * modify the returned set, otherwise the router may race with a concurrent
     * write.</p>
     *
     * @return unmodifiable Set of configuration property names (unsorted)
     */
    public Set<String> getConfigSettings() {return Collections.unmodifiableSet(_config.keySet());}

    /**
     * <p>An unmodifiable map of all configuration settings.
     *
     * @return unmodifiable Map of configuration property names to values (unsorted)
     */
    public Map<String, String> getConfigMap() {return Collections.unmodifiableMap(_config);}

    /**
     * <p>Our current router info.
     * Warning, may be null if called very early.
     * <p>
     * Warning - risk of deadlock - do not call while holding locks
     * <p>
     * Note: Due to lock contention, especially during a
     * rebuild of the router info, this may take a long time.
     * For determining the current status of the router, use
     * {@link net.i2p.router.RouterContext#commSystem}{@code getStatus()}.
     * @return the router info
     */
    public RouterInfo getRouterInfo() {
        _routerInfoLock.readLock().lock();
        try {return _routerInfo;}
        finally {_routerInfoLock.readLock().unlock();}
    }

    /**
     * <p>Our current router identity.
     * Warning, may be null if called very early.
     * Lockless.
     *
     * @return the router identity
     * @since 0.9.67
     */
    public RouterIdentity getRouterIdentity() {return _routerIdent;}

    /**
     * <p>Our current router hash.
     * Warning, may be null if called very early.
     * Lockless.
     *
     * @return the router hash
     * @since 0.9.67
     */
    public Hash getRouterHash() {return _routerHash;}

    /**
     * <p>Caller must ensure info is valid - no validation done here.
     * Not for external use.
     * <p>
     * Warning - risk of deadlock - do not call while holding locks.
     *
     * @param info the router info to adopt as ours; the caller must ensure it is valid
     */
    public void setRouterInfo(RouterInfo info) {
        Log log;
        _routerInfoLock.writeLock().lock();
        try {
            if (!info.getIdentity().equals(_routerIdent)) {
                log = _log;
                if (_routerIdent != null) {log.log(Log.CRIT, "Changing router ident while running");} // shouldn't happen
                _routerIdent = info.getIdentity();
                _routerHash = _routerIdent.calculateHash();
            }
            _routerInfo = info;
        } finally {_routerInfoLock.writeLock().unlock();}
        log = _log;
        if (log != null && log.shouldInfo()) {log.info("Storing our RouterInfo" + info);}
        _context.jobQueue().addJob(new PersistRouterInfoJob(_context));
    }

    /**
     * <p>Used only by routerconsole.. to be deprecated?
     *
     * @return System time, NOT context time
     */
    public long getWhenStarted() {return _started;}

    /**
     * <p>Wall clock uptime.
     * This uses System time, NOT context time, so context clock shifts will
     * not affect it. This is important if NTP fails and the
     * clock then shifts from a SSU peer source just after startup.
     * @return the uptime in milliseconds since the router started
     */
    public long getUptime() {
        if (_started <= 0) {return 1000;} // racing on startup
        return Math.max(1000, System.currentTimeMillis() - _started);
    }

    /**
     * <p>The network ID. Default 2.
     * May be changed with the config property {@code router.networkID} (restart required).
     * Change only if running a test network to prevent cross-network contamination.
     *
     * @return 2 - 254
     * @since 0.9.25
     */
    public int getNetworkID() {return _networkID;}

    /**
     * <p>Non-null, but take care when accessing context items before runRouter() is called
     * as the context will not be initialized.
     *
     * @return non-null
     */
    public RouterContext getContext() {return _context;}

    /** <p>Logs the UPnP scan and port mapping results. */
    private class LoggerCallback implements UPnPScannerCallback {
        /**
         * <p>Callback that logs the UPnP/SSDP scan start and finish.
         */
        private LoggerCallback() {}

        /**
         * <p>Log that the SSDP scan is about to begin.
         */
        public void beforeScan() {
            if (_log.shouldInfo())
                _log.info("SSDP scan starting");
        }
        /**
         * <p>Log that the SSDP scan has finished.
         */
        public void afterScan() {
            if (_log.shouldInfo())
                _log.info("SSDP scan finished");
        }
    }

    /**
     * <p>For Android only.
     * MUST be set before runRouter() is called.
     *
     * @param callback the callback or null to clear it
     * @since 0.9.41
     */
    public synchronized void setUPnPScannerCallback(UPnPScannerCallback callback) {
        _upnpScannerCallback = callback;
    }

    /**
     * <p>For Android only.
     *
     * @return the callback or null if none
     * @since 0.9.41
     */
    public synchronized UPnPScannerCallback getUPnPScannerCallback() {
        return _upnpScannerCallback;
    }

    /**
     * <p>This must be called after instantiation.
     * Starts the threads. Does not install updates.
     * This is for embedded use.
     * Standard standalone installation uses {@link #main} instead, which
     * checks for updates and then calls this.
     * <p>
     * This may take quite a while, especially if NTP fails
     * or the system lacks entropy.
     *
     * @throws IllegalStateException if called more than once
     */
    public synchronized void runRouter() {
        synchronized(_stateLock) {
            if (_state != State.INITIALIZED) {throw new IllegalStateException();}
            changeState(State.STARTING_1);
        }
        String last = _config.get("router.previousFullVersion");
        if (last != null) {
            _eventLog.addEvent(EventLog.UPDATED, last + " ➜ " + RouterVersion.FULL_VERSION);
            saveConfig("router.previousFullVersion", null);
        }
        _eventLog.addEvent(EventLog.STARTED, RouterVersion.FULL_VERSION);
        startupStuff();
        changeState(State.STARTING_2);
        _started = System.currentTimeMillis();
        try {Runtime.getRuntime().addShutdownHook(_shutdownHook);}
        catch (IllegalStateException ise) { /* ignored */ }
        if (!SystemVersion.isAndroid()) {I2PThread.addOOMEventListener(_oomListener);}

        // message handlers
        _context.inNetMessagePool().registerHandlerJobBuilder(GarlicMessage.MESSAGE_TYPE, new GarlicMessageHandler(_context));

        if (_context.getBooleanProperty(PROP_REBUILD_KEYS)) {killKeys();}

        _context.messageValidator().startup();
        _context.tunnelDispatcher().startup();
        _context.inNetMessagePool().startup();
        _context.jobQueue().runQueue(1);
        //_context.jobQueue().addJob(new CoalesceStatsJob(_context));
        _context.simpleTimer2().addPeriodicEvent(new CoalesceStatsEvent(_context), COALESCE_TIME);
        // CoalesceStatsEvent self-reschedules in timeReached()
        // The first pass is one COALESCE_TIME away, and this line runs only after the
        // time sync and the netdb load. Record the moment so the graph watchdog judges
        // a sweep that has never run against the schedule, not against its own start.
        _context.statManager().coalesceTimerScheduled();
        _bandwidthHistory = new BandwidthHistory(_context);
        _bandwidthHistory.schedule(BandwidthHistory.SAMPLE_INTERVAL);
        _context.jobQueue().addJob(new UpdateRoutingKeyModifierJob(_context));
        _context.blocklist().startup();

        // An update re-stages eepget, eephead, i2ping and hostping with the
        // install path left empty, so an operator's edit to them is undone by
        // every update. Fill the path back in from the directory this router runs
        // from; a variable that already holds a value is left alone.
        if (_context.getProperty(LauncherPaths.PROP_ENABLED, true)) {
            new LauncherPaths(_context).fillIn();
        }

        synchronized(_configFileLock) {
            // persistent key for peer ordering since 0.9.17
            // These will be replaced in CreateRouterInfoJob if we rekey
            if (!_config.containsKey(PROP_IB_RANDOM_KEY) ||
                getEstimatedDowntime() > 12*60*60*1000L) {
                byte[] rk = new byte[32];
                _context.random().nextBytes(rk);
                _config.put(PROP_IB_RANDOM_KEY, Base64.encode(rk));
                _context.random().nextBytes(rk);
                _config.put(PROP_OB_RANDOM_KEY, Base64.encode(rk));
                saveConfig();
            }
        }

        // let the timestamper get us sync'ed
        // this will block for quite a while on a disconnected machine
        long before = System.currentTimeMillis();
        _context.clock().getTimestamper().waitForInitialization();
        long waited = System.currentTimeMillis() - before;
        if (_log.shouldInfo()) {_log.info("Waited " + waited + "ms to initialize");}
        changeState(State.STARTING_3);
        _context.jobQueue().addJob(new StartupJob(_context));
    }

    /**
     * <p>This updates the config with all settings found in the file.
     * It does not clear the config first, so settings not found in
     * the file will remain in the config.
     * <p>
     * This is synchronized with {@link #saveConfig()}.
     * Not for external use.
     */
    @SuppressWarnings({"unchecked", "rawtypes" })
    public void readConfig() {
        synchronized(_configFileLock) {
            String f = getConfigFilename();
            Properties config = getConfig(_context, f);
            Map foo = _config; // to avoid compiler errror
            foo.putAll(config);
        }
    }

    /**
     * <p>This does not use ctx.getConfigDir(), must provide a full path in filename
     * Caller must synchronize.
     *
     * @param ctx will be null at startup when called from constructor
     * @param filename full path of the config file to read
     * @return the settings read from that file, empty if the file does not exist
     */
    private static Properties getConfig(RouterContext ctx, String filename) {
        Log log = null;
        if (ctx != null) {
            log = ctx.logManager().getLog(Router.class);
            if (log.shouldDebug()) {log.debug("Config file: " + filename);}
        }
        Properties props = new Properties();
        try {
            File f = new File(filename);
            if (f.canRead()) {
                DataHelper.loadProps(props, f);
                props.remove(PROP_SHUTDOWN_IN_PROGRESS);
            } else {
                // normal not to exist at first install
                if (log != null && log.shouldWarn())
                    log.warn("Configuration file " + filename + " does not exist");
                else {System.err.println("Configuration file " + filename + " does not exist");} // NOSONAR
            }
        } catch (IOException ioe) {
            if (log != null) {log.error("Error loading the router configuration from " + filename, ioe);}
            else {System.err.println("Error loading the router configuration from " + filename + ": " + ioe);} // NOSONAR
        }
        return props;
    }

    /**
     * <p>State management - startup / shutdown states.
     *
     * @since 0.9.18
     */
    private enum State {
        /** <p>Nothing has run yet. */
        UNINITIALIZED,
        /** <p>Constructor complete. */
        INITIALIZED,
        /** <p>Startup: runRouter() called. */
        STARTING_1,
        /** <p>Startup: {@link #startupStuff()} complete, most of the time here is NTP. */
        STARTING_2,
        /** <p>NTP done, Job queue started, StartupJob queued, runRouter() returned. */
        STARTING_3,
        /** <p>RIs loaded. From STARTING_3. */
        NETDB_READY,
        /** <p>Non-zero-hop expl. tunnels built. From STARTING_3. */
        EXPL_TUNNELS_READY,
        /** <p>From NETDB_READY or EXPL_TUNNELS_READY. */
        RUNNING,
        /**
         * <p>A "soft" restart, primarily of the comm system, after
         * a port change or large step-change in system time.
         * Does not stop the whole JVM, so it is safe even in the absence
         * of the wrapper.
         * This is not a graceful restart - all peer connections are dropped immediately.
         */
        RESTARTING,
        /** <p>Cancellable shutdown has begun. */
        GRACEFUL_SHUTDOWN,
        /** <p>In {@link #shutdown(int)}. Non-cancellable shutdown has begun. */
        FINAL_SHUTDOWN_1,
        /** <p>In {@link #shutdown2(int)}. Killing everything. */
        FINAL_SHUTDOWN_2,
        /** <p>In {@link #finalShutdown(int)}. Final cleanup. */
        FINAL_SHUTDOWN_3,
        /** <p>All done. */
        STOPPED
    }

    /**
     * <p>For efficiency. EnumSets are bitmasks.
     *
     * @since 0.9.34
     */
    private static final Set<State> STATES_ALIVE =
        EnumSet.of(State.RUNNING, State.GRACEFUL_SHUTDOWN, State.STARTING_1, State.STARTING_2,
                   State.STARTING_3, State.NETDB_READY, State.EXPL_TUNNELS_READY);

    /** <p>States counted as a graceful shutdown. */
    private static final Set<State> STATES_GRACEFUL =
        EnumSet.of(State.GRACEFUL_SHUTDOWN, State.FINAL_SHUTDOWN_1, State.FINAL_SHUTDOWN_2,
                   State.FINAL_SHUTDOWN_3, State.STOPPED);

    /** <p>States counted as the final shutdown. */
    private static final Set<State> STATES_FINAL =
        EnumSet.of(State.FINAL_SHUTDOWN_1, State.FINAL_SHUTDOWN_2, State.FINAL_SHUTDOWN_3, State.STOPPED);

    /**
     * <p>Advance the router state machine, starting or stopping components as needed.
     *
     * @param state the new state to advance to
     * @since 0.9.18
     */
    private void changeState(State state) {
        State oldState;
        Log log;
        synchronized(_stateLock) {
            oldState = _state;
            _state = state;
            log = _log;
        }
        if (log != null && oldState != state && state != State.STOPPED && log.shouldWarn()) {
            log.warn("Router state change from " + oldState + " to " + state);
            //for debugging
            _context.logManager().flush();
        }
    }

    /**
     * <p>Check if the router is alive (in startup or running state).
     * True during initial startup, false during soft restart.
     *
     * @return true if router is in an alive state
     */
    public boolean isAlive() {
        synchronized(_stateLock) {return STATES_ALIVE.contains(_state);}
    }

    /**
     * <p>Whether the router is RUNNING, i.e. NetDB and expl. tunnels are ready.
     *
     * @return true if router is RUNNING, i.e NetDB and Expl. tunnels are ready.
     * @since 0.9.39
     */
    public boolean isRunning() {
        synchronized(_stateLock) {return _state == State.RUNNING;}
    }

    /**
     * <p>Whether the router is RESTARTING (soft restart).
     *
     * @return true if router is RESTARTING (soft restart)
     * @since 0.9.40
     */
    public boolean isRestarting() {
        synchronized(_stateLock) {return _state == State.RESTARTING;}
    }

    /**
     * <p>Only for Restarter, after soft restart is complete.
     * Not for external use.
     *
     * @since 0.8.12
     */
    public void setIsAlive() {changeState(State.RUNNING);}

    /**
     * <p>Only for NetDB, after RIs are loaded.
     * Not for external use.
     *
     * @since 0.9.18
     */
    public void setNetDbReady() {
        boolean changed = false;
        synchronized(_stateLock) {
            if (_state == State.STARTING_3) {
                changeState(State.NETDB_READY);
                changed = true;
            } else if (_state == State.EXPL_TUNNELS_READY) {
                changeState(State.RUNNING);
                changed = true;
            }
        }
        if (changed && _context.netDb().isInitialized()) {
            if (_log.shouldWarn()) {_log.warn("NetDb ready -> Publishing our RouterInfo");}

            // Any previous calls to netdb().publish() did not actually publish, because netdb init was not complete
            Republish r = new Republish(_context);

            // This is called from PersistentDataStore.ReadJob, so we probably don't need to throw it to the timer queue,
            // but just to be safe
            r.schedule(0);

            // periodically update our RI and republish it to the flooodfills
            PublishLocalRouterInfoJob plrij = new PublishLocalRouterInfoJob(_context);
            plrij.getTiming().setStartAfter(_context.clock().now() + plrij.getDelay());
            _context.jobQueue().addJob(plrij);
        }
        if (changed) {
            _context.commSystem().initGeoIP();
            if (!SystemVersion.isSlow() && !_context.getBooleanProperty("i2np.allowLocal") &&
                _context.getProperty(Analysis.PROP_FREQUENCY, Analysis.DEFAULT_FREQUENCY) > 0) {
                // Registers and starts itself
                Analysis.getInstance(_context);
            }
        }
    }

    /**
     * <p>Only for Tunnel Building, after we have non-zero-hop expl. tunnels.
     * Not for external use.
     *
     * @since 0.9.18
     */
    public void setExplTunnelsReady() {
        synchronized(_stateLock) {
            if (_state == State.STARTING_3) {changeState(State.EXPL_TUNNELS_READY);}
            else if (_state == State.NETDB_READY) {changeState(State.RUNNING);}
            else if (_log.shouldWarn()) {
                _log.warn("Invalid state " + _state + " for setExplTunnelsReady()");
            }
        }
    }

    /**
     * <p>Is a graceful shutdown in progress? This may be cancelled.
     * Note that this also returns true if an uncancellable final shutdown is in progress.
     *
     * @return true while a graceful or final shutdown is running
     */
    public boolean gracefulShutdownInProgress() {
        synchronized(_stateLock) {return STATES_GRACEFUL.contains(_state);}
    }

    /**
     * <p>Is a final shutdown in progress? This may not be cancelled.
     *
     * @return whether final shutdown in progress
     * @since 0.8.12
     */
    public boolean isFinalShutdownInProgress() {
        synchronized(_stateLock) {return STATES_FINAL.contains(_state);}
    }

    /**
     * <p>Rebuild and republish our routerInfo since something significant
     * has changed.
     * This is a non-blocking rebuild.
     * <p>
     * Not for external use.
     * <p>
     * Warning - risk of deadlock - do not call while holding locks.
     */
    public void rebuildRouterInfo() {rebuildRouterInfo(false);}

    /**
     * <p>Rebuild and republish our routerInfo since something significant
     * has changed.
     * Not for external use.
     * <p>
     * Warning - risk of deadlock - do not call while holding locks.
     *
     * @param blockingRebuild ignored, operation is always nonblocking
     */
    public void rebuildRouterInfo(boolean blockingRebuild) {
        if (_log.shouldInfo()) {_log.info("Rebuilding our RouterInfo -> A republish follows");}
        // deadlock thru createAddresses() thru SSU REA... moved outside lock
        List<RouterAddress> addresses = _context.commSystem().createAddresses();
        _routerInfoLock.writeLock().lock();
        try {locked_rebuildRouterInfo(addresses);}
        finally {_routerInfoLock.writeLock().unlock();}
    }

    /**
     * <p>Rebuild and republish our routerInfo since something significant
     * has changed.
     *
     * @param addresses the current router addresses to publish
     */
    private void locked_rebuildRouterInfo(List<RouterAddress> addresses) {
        RouterInfo ri;
        if (_routerInfo != null) {ri = new RouterInfo(_routerInfo);}
        else {ri = new RouterInfo();}

        try {
            ri.setPublished(_context.clock().now());
            Properties stats = _context.statPublisher().publishStatistics();
            ri.setOptions(stats);
            ri.setAddresses(addresses);
            SigningPrivateKey key = _context.keyManager().getSigningPrivateKey();

            if (key == null) {
                _log.log(Log.CRIT, "Publishing our statistics failed -> Private signing key not known");
                return;
            }
            ri.sign(key);
            setRouterInfo(ri);
            if (!ri.isValid()) {throw new DataFormatException("Our RouterInfo has a BAD signature");}
            Republish r = new Republish(_context);
            r.schedule(0);
        } catch (DataFormatException dfe) {
            _log.log(Log.CRIT, "Signing our own RouterInfo failed", dfe);
        }
    }

    /**
     * <p>Family Key Crypto Signer / Verifier.
     * Not for external use.
     * If family key is set, first call Will take a while to generate keys.
     * Warning - risk of deadlock - do not call while holding locks
     * (other than routerInfoLock).
     *
     * @return null on initialization failure
     * @since 0.9.24
     */
    public FamilyKeyCrypto getFamilyKeyCrypto() {
        synchronized (_familyKeyLock) {
            if (_familyKeyCrypto == null && !_familyKeyCryptoFail) {
                try {_familyKeyCrypto = new FamilyKeyCrypto(_context);}
                catch (Exception e) {
                    // Could be IllegalArgumentException from key problems
                    _log.error("Failed to initialize family key crypto", e);
                    _familyKeyCryptoFail = true;
                }
            }
        }
        return _familyKeyCrypto;
    }

    /**
     * <p>Bandwidth class capability for 12 KB/s, publicizing our ballpark capacity.
     */
    public static final char CAPABILITY_BW12 = 'K';
    /**
     * <p>Bandwidth class capability for 32 KB/s.
     */
    public static final char CAPABILITY_BW32 = 'L';
    /**
     * <p>Bandwidth class capability for 64 KB/s.
     */
    public static final char CAPABILITY_BW64 = 'M';
    /**
     * <p>Bandwidth class capability for 128 KB/s.
     */
    public static final char CAPABILITY_BW128 = 'N';
    /**
     * <p>Bandwidth class capability for 256 KB/s.
     */
    public static final char CAPABILITY_BW256 = 'O';
    /**
     * <p>Bandwidth class capability for 512 KB/s.
     *
     * @since 0.9.18
     */
    public static final char CAPABILITY_BW512 = 'P';
    /**
     * <p>Bandwidth class capability for unlimited bandwidth.
     *
     * @since 0.9.18
     */
    public static final char CAPABILITY_BW_UNLIMITED = 'X';
    /** <p>For testing. */
    public static final String PROP_FORCE_BWCLASS = "router.forceBandwidthClass";

    /**
     * <p>Reachability capability.
     */
    public static final char CAPABILITY_REACHABLE = 'R';
    /**
     * <p>Unreachability capability.
     */
    public static final char CAPABILITY_UNREACHABLE = 'U';

    /**
     * <p>Congestion capability: the peer reports moderate, sustained congestion
     * (proposal 162, alongside {@link #CAPABILITY_CONGESTION_SEVERE} and
     * {@link #CAPABILITY_NO_TUNNELS}).
     *
     * @since 0.9.58, proposal 162
     */
    public static final char CAPABILITY_CONGESTION_MODERATE = 'D';
    /**
     * <p>Congestion capability: the peer reports severe congestion, at the level
     * where it should stop being selected for new tunnels.
     *
     * @since 0.9.58, proposal 162
     */
    public static final char CAPABILITY_CONGESTION_SEVERE = 'E';
    /**
     * <p>Congestion capability: the peer reports that it is up but cannot build
     * tunnels, so it can still serve existing ones.
     *
     * @since 0.9.58, proposal 162
     */
    public static final char CAPABILITY_NO_TUNNELS = 'G';

    /** <p>For testing. */
    public static final String PROP_FORCE_UNREACHABLE = "router.forceUnreachable";

    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_K = 0;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_L = 12;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_M = 48;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_N = 64;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_O = 128;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_P = 256;
    /**
     * <p>In binary (1024) Kbytes.
     *
     * @since 0.9.33
     */
    public static final int MIN_BW_X = 2000;

    /**
     * <p>The current bandwidth class.
     * For building our RI. Not for external use.
     *
     * @return a character to be added to the RI, one of "KLMNOPX"
     * @since 0.9.31
     */
    public char getBandwidthClass() {
        int bwLim = Math.min(_context.bandwidthLimiter().getInboundKBytesPerSecond(),
                             _context.bandwidthLimiter().getOutboundKBytesPerSecond());
        bwLim = (int)(bwLim * getSharePercentage());
        String force = _context.getProperty(PROP_FORCE_BWCLASS);

        if (force != null && !force.isEmpty()) {return force.charAt(0);}
        else if (bwLim < MIN_BW_L) {return CAPABILITY_BW12;}
        else if (bwLim <= MIN_BW_M) {return CAPABILITY_BW32;}
        else if (bwLim <= MIN_BW_N) {return CAPABILITY_BW64;}
        else if (bwLim <= MIN_BW_O) {return CAPABILITY_BW128;}
        else if (bwLim <= MIN_BW_P) {return CAPABILITY_BW256;}
        else if (bwLim <= MIN_BW_X) {return CAPABILITY_BW512;} // 512 supported as of 0.9.18; TODO adjust threshold
        else {return CAPABILITY_BW_UNLIMITED;} // Unlimited supported as of 0.9.18;
    }

    /**
     * <p>For building our RI. Not for external use.
     *
     * @return a capabilities string to be added to the RI
     */
    public String getCapabilities() {
        StringBuilder rv = new StringBuilder(4);
        boolean hidden = isHidden();
        char bw = hidden ? CAPABILITY_BW32 : getBandwidthClass();
        rv.append(bw);

        // 512 and unlimited supported as of 0.9.18;
        // if prop set to true, don't tell people we are ff even if we are - which means we likely won't get used at all
        if (_context.netDb().floodfillEnabled() && !_context.getBooleanProperty("router.hideFloodfillParticipant")) {
            rv.append(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL);
        }

        if (_context.getBooleanProperty(PROP_HIDDEN)) {rv.append(RouterInfo.CAPABILITY_HIDDEN);}

        if (hidden || _context.getBooleanProperty(PROP_FORCE_UNREACHABLE)) {
            rv.append(CAPABILITY_UNREACHABLE);
            return rv.toString();
        }
        boolean forceG = false;
        switch (_context.commSystem().getStatus()) {
            case OK:
            case IPV4_OK_IPV6_UNKNOWN:
            case IPV4_OK_IPV6_FIREWALLED:
            case IPV4_FIREWALLED_IPV6_OK:
            case IPV4_DISABLED_IPV6_OK:
            case IPV4_UNKNOWN_IPV6_OK:
            case IPV4_SNAT_IPV6_OK:
                rv.append(CAPABILITY_REACHABLE);
                break;

            case DIFFERENT:
            case HOSED:
            case IPV4_SNAT_IPV6_UNKNOWN:
                forceG = true;
                // fall through

            case REJECT_UNSOLICITED:
            case IPV4_DISABLED_IPV6_FIREWALLED:
                rv.append(CAPABILITY_UNREACHABLE);
                break;

            case DISCONNECTED:
            case UNKNOWN:
            case IPV4_UNKNOWN_IPV6_FIREWALLED:
            case IPV4_DISABLED_IPV6_UNKNOWN:
            case IPV4_FIREWALLED_IPV6_UNKNOWN:
            default:
                // no explicit capability
                break;
        }

        char cong = 0;
        int maxTunnels = _context.getProperty(RouterThrottleImpl.PROP_MAX_TUNNELS, RouterThrottleImpl.defaultMaxTunnels);
        boolean disableCongestionCaps = isAdvanced() && _context.getBooleanProperty(PROP_RELAX_CONGESTION_CAP);
        boolean capsEnabled = false;
        if (forceG || maxTunnels <= 0) {cong = CAPABILITY_NO_TUNNELS;}
        else if (SystemVersion.isSlow() || maxTunnels <= 1000 || !_context.commSystem().haveOutboundCapacity(94)) {cong = CAPABILITY_CONGESTION_MODERATE;}
        else {
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            if (numTunnels > 9 * maxTunnels / 10) {cong = CAPABILITY_CONGESTION_SEVERE;}
            else if (numTunnels > 8 * maxTunnels / 10) {cong = CAPABILITY_CONGESTION_MODERATE;}
            else {
                // this is a greatly simplified version of RouterThrottleImpl.acceptTunnelRequest()
                long maxLag = _context.jobQueue().getMaxLag();
                RateStat jobLag = _context.statManager().getRate("jobQueue.jobLag");
                long avgLag = 0;
                if (jobLag != null) {
                    Rate lagRate = jobLag.getRate(RateConstants.ONE_MINUTE);
                    avgLag = (long) lagRate.getAverageValue();
                }
                if (maxLag > 1000 && avgLag > 200 && getUptime() > 10*60*1000) {
                    if (maxLag > 1500 && avgLag > 300) {cong = CAPABILITY_CONGESTION_SEVERE;}
                    else {cong = CAPABILITY_CONGESTION_MODERATE;}
                } else {
                    double bwLim = getSharePercentage() * 1024 *
                                   Math.min(_context.bandwidthLimiter().getInboundKBytesPerSecond(),
                                            _context.bandwidthLimiter().getOutboundKBytesPerSecond());
                    if (bwLim < 4*1024) {cong = CAPABILITY_NO_TUNNELS;}
                    else {
                        RateStat rs = _context.statManager().getRate("tunnel.participatingMessageCountAvgPerTunnel");
                        double messagesPerTunnel = 0;
                        if (rs != null) {
                    // 10m period for smoother capacity planning
                    Rate r = rs.getRate(RateConstants.TEN_MINUTES);
                            if (r != null) {
                                RateAverages ra = RateAverages.getTemp();
                                messagesPerTunnel = r.computeAverages(ra, true).getAverage();
                            }
                        }
                        if (messagesPerTunnel < RouterThrottleImpl.DEFAULT_MESSAGES_PER_TUNNEL_ESTIMATE) {
                            messagesPerTunnel = RouterThrottleImpl.DEFAULT_MESSAGES_PER_TUNNEL_ESTIMATE;
                        }
                        double bpsAllocated = messagesPerTunnel * numTunnels * 1024 / (10 * 60);
                        if (_log.shouldDebug()) {_log.debug(capacityLine(bpsAllocated, bwLim));}
                        if (bpsAllocated > 0.9 * bwLim) {
                            cong = CAPABILITY_CONGESTION_SEVERE;
                            capsEnabled =true;
                        }
                        else if (bpsAllocated > 0.8 * bwLim) {
                            cong = CAPABILITY_CONGESTION_MODERATE;
                            capsEnabled =true;
                        }
                        else {cong = 0;}
                        if (capsEnabled && disableCongestionCaps) {
                            cong = 0;
                            if (_log.shouldWarn()) {
                                _log.warn("Not applying congestion caps due to bandwidth -> Disabled by config");
                            }
                        }
                    }
                }
            }
        }
        if (CONGESTION_CAPS) {
            if (cong != 0) {
                rv.append(cong);
            }
            String change = capChangeIfChanged(cong, _lastCongestionCap);
            if (change != null && _log.shouldWarn()) {
                _log.warn(change);
            }
            _lastCongestionCap = cong;
        }
        return rv.toString();
    }

    /**
     * <p>What one congestion capability means in words. The capability letters are
     * the RouterInfo wire values - 'D' moderate, 'E' severe, 'G' no tunnels -
     * and a log line carrying only one of them says nothing to a reader who
     * does not have the spec open.
     *
     * @param cong the capability char, or 0 for no congestion capability
     * @return the words to show, never the bare char
     * @since 0.9.72+
     */
    static String congestionCapName(char cong) {
        switch (cong) {
            case CAPABILITY_CONGESTION_MODERATE: return "Moderate congestion";
            case CAPABILITY_CONGESTION_SEVERE: return "Severe congestion";
            case CAPABILITY_NO_TUNNELS: return "No capacity for new tunnels";
            case 0: return "No congestion cap";
            default: return "Unknown congestion cap";
        }
    }

    /**
     * <p>The line for the congestion capability changing, naming both the level
     * this router now advertises and the one it advertised before, so the
     * reader can tell an appearance from a lifting from an escalation.
     *
     * @param now the capability now advertised, or 0 for none
     * @param before the capability advertised on the previous pass, or 0 for none
     * @return the line to log
     * @since 0.9.72+
     */
    static String capChangeLine(char now, char before) {
        return "Congestion capability changed -> " + congestionCapName(now) +
               " * Previous: " + congestionCapName(before);
    }

    /**
     * <p>The line for a change in the advertised congestion capability, or null if
     * nothing changed. Both directions are a finding: a cap the router stops
     * advertising matters as much as one it starts, and the old code reported
     * only appearances while leaving the suppression field set, so a cap that
     * went away and came back read as if it had never left.
     *
     * @param now the capability now advertised, or 0 for none
     * @param before the capability advertised on the previous pass, or 0 for none
     * @return the line to log, or null to log nothing
     * @since 0.9.72+
     */
    static String capChangeIfChanged(char now, char before) {
        return now == before ? null : capChangeLine(now, before);
    }

    /**
     * <p>The bandwidth estimate the congestion decision was made on. Both values
     * are rates, so both carry their unit, and the ratio between them is the
     * number the thresholds are actually compared with.
     *
     * @param allocatedBps bytes per second the participating tunnels would use
     * @param limitBps bytes per second of the router's own bandwidth limit
     * @return the line to log
     * @since 0.9.72+
     */
    static String capacityLine(double allocatedBps, double limitBps) {
        StringBuilder buf = new StringBuilder(96);
        buf.append("Capacity check -> Estimating the bandwidth the tunnels use")
           .append("\n* Allocated: ").append(Math.round(allocatedBps / 1024)).append(" KB/s");
        if (limitBps > 0) {
            buf.append(" * Limit: ").append(Math.round(limitBps / 1024)).append(" KB/s")
               .append(" * Use: ").append(Math.round(allocatedBps * 100 / limitBps)).append('%');
        } else {
            buf.append(" * Limit: 0 KB/s * Use: not measurable");
        }
        return buf.toString();
    }

    /**
     * <p>Whether the router is hidden.
     * This checks the config only. We don't check the current RI
     * due to deadlocks.
     *
     * @return true if the router is hidden
     */
    public boolean isHidden() {
        if (_context.getBooleanProperty(PROP_HIDDEN)) {return true;}
        String h = _context.getProperty(PROP_HIDDEN_HIDDEN);
        if (h != null) {return Boolean.parseBoolean(h);}
        return _context.commSystem().isInStrictCountry();
    }

    /**
     * <p>The router's event log, shared with the console pages that render it.
     *
     * @return the router's event log, which the console pages render
     * @since 0.9.3
     */
    public EventLog eventLog() {return _eventLog;}

    /**
     * <p>Names of the router's own identity files - the published router info, the key
     * file, and the old-format key file an installation that old may still hold. They
     * are resolved in the identity directory; see {@link #rebuildFiles}.
     */
    private static final String[] _identityNames = new String[] {
        CreateRouterInfoJob.INFO_FILENAME,
        CreateRouterInfoJob.KEYS_FILENAME,
        CreateRouterInfoJob.KEYS2_FILENAME,
    };

    /**
     * <p>Names of the transport state a new identity makes useless - the replay
     * protection state of the two transports. It is not part of the identity, so it
     * stays in the router directory, but it is dropped along with the identity it
     * belongs to.
     */
    private static final String[] _transportNames = new String[] {
        "connectionTag.keys",
        "ssu2tokens.txt"
    };

    /**
     * <p>The files to kill when a new router identity is built: the identity files in the
     * identity directory and the transport state in the router directory. An identity
     * file still loose in the router directory, from before the identity directory
     * existed, is included as well, so a rebuild does not leave half an identity
     * behind.
     *
     * @param ctx the context whose directories hold the identity files
     * @return the files to remove, whether or not they exist, with no path listed
     *         twice
     * @since 0.9.72+
     */
    static List<File> rebuildFiles(I2PAppContext ctx) {
        List<File> rv = new ArrayList<>(10);
        for (String name : _identityNames) {
            addIdentityFile(rv, ctx.identityFile(name));
            addIdentityFile(rv, new File(ctx.getRouterDir(), name));
        }
        for (String name : _transportNames)
            addIdentityFile(rv, new File(ctx.getRouterDir(), name));
        return rv;
    }

    /**
     * <p>Adds one of the rebuild's files unless that path is already listed, so a file
     * that resolves to the same place from both directories is not deleted - or backed
     * up - twice.
     *
     * @param files the list being built
     * @param file the file to add, may be null
     */
    private static void addIdentityFile(List<File> files, File file) {
        if (file != null && !files.contains(file)) {files.add(file);}
    }

    /**
     * <p>Keep the identity this router is about to replace, so a rebuild can be put
     * back. The backup directory is cleared first - a replaced identity is of value
     * once, and a router that rekeys on every restart would otherwise pile up hashes
     * no peer knows any more - and then the two files that make an identity are
     * copied in, stamped with the time of the rebuild.
     * <p>
     * A failure to copy is logged and does not stop the rebuild: the identity is
     * being discarded anyway.
     *
     * @param ctx the context whose key directory holds the backup
     * @param files the identity files about to be deleted
     * @since 0.9.72+
     */
    static void backupIdentity(I2PAppContext ctx, List<File> files) {
        Log log = ctx.logManager().getLog(Router.class);
        File dir = new SecureDirectory(ctx.getKeyDir(), I2PAppContext.IDENTITY_BACKUP_DIR_NAME);
        File[] previous = dir.listFiles();
        if (previous != null) {
            for (File f : previous) {
                if (!f.delete() && log.shouldWarn())
                    log.warn("Could not remove the previous identity backup -> " +
                             "The new one is written beside it" +
                             "\n* File: " + f.getName());
            }
        }
        if (!dir.exists() && !dir.mkdirs()) {
            if (log.shouldWarn())
                log.warn("Router identity backup could not be written -> " +
                         "The old identity is deleted without a copy" +
                         "\n* Directory: " + dir.getPath());
            return;
        }
        long stamp = System.currentTimeMillis();
        for (File f : files) {
            String name = f.getName();
            if (!CreateRouterInfoJob.KEYS2_FILENAME.equals(name) && !CreateRouterInfoJob.INFO_FILENAME.equals(name)) {continue;}
            if (!f.isFile()) {continue;}
            File to = new File(dir, name + '-' + stamp);
            if (FileUtil.copy(f, to, false, true)) {
                if (log.shouldInfo())
                    log.info("Saved the router identity being replaced -> Copied to " + to.getPath());
            } else if (log.shouldWarn()) {
                log.warn("Router identity backup failed -> " +
                         "The old identity is deleted without a copy" +
                         "\n* File: " + f.getPath());
            }
        }
    }

    /**
     * <p>Not for external use.
     */
    public void killKeys() {
        List<File> files = rebuildFiles(_context);
        backupIdentity(_context, files);
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            if (f.exists()) {
                boolean removed = f.delete();
                sb.setLength(0);
                if (removed) {
                    if (_log.shouldInfo())
                        _log.info(sb.append("Removing old identity file: ")
                                    .append(f.getPath()).toString());
                } else {
                    if (_log.shouldWarn())
                        _log.warn(sb.append("Could not remove old identity file: ")
                                    .append(f.getPath()).toString());
                }
            }
        }

        // now that we have random ports, keeping the same port would be bad
        synchronized(_configFileLock) {
            _config.remove(UDPTransport.PROP_INTERNAL_PORT);
            _context.removeProperty(UDPTransport.PROP_INTERNAL_PORT);
            _config.remove(UDPTransport.PROP_EXTERNAL_PORT);
            _context.removeProperty(UDPTransport.PROP_EXTERNAL_PORT);
            _config.remove(UDPTransport.PROP_FIXED_PORT);
            _context.removeProperty(UDPTransport.PROP_FIXED_PORT);
            _config.remove(UDPTransport.PROP_SSU2_SP);
            _context.removeProperty(UDPTransport.PROP_SSU2_SP);
            _config.remove(UDPTransport.PROP_SSU2_IKEY);
            _context.removeProperty(UDPTransport.PROP_SSU2_IKEY);
            _config.remove(NTCPTransport.PROP_I2NP_NTCP_PORT);
            _context.removeProperty(NTCPTransport.PROP_I2NP_NTCP_PORT);
            _config.remove(NTCPTransport.PROP_NTCP2_SP);
            _context.removeProperty(NTCPTransport.PROP_NTCP2_SP);
            _config.remove(NTCPTransport.PROP_NTCP2_IV);
            _context.removeProperty(NTCPTransport.PROP_NTCP2_IV);
            _config.remove(PROP_IB_RANDOM_KEY);
            _context.removeProperty(PROP_IB_RANDOM_KEY);
            _config.remove(PROP_OB_RANDOM_KEY);
            _context.removeProperty(PROP_OB_RANDOM_KEY);
            _config.remove(PROP_REBUILD_KEYS);
            _context.removeProperty(PROP_REBUILD_KEYS);
            saveConfig();
        }
    }

    /**
     * <p>Rebuild a new identity the hard way - delete all of our old identity
     * files, then reboot the router.
     * <p>
     * Calls exit(), never returns.
     * <p>
     * Not for external use.
     */
    @SuppressWarnings("java:S1181")
    public synchronized void rebuildNewIdentity() {
        if (_shutdownHook != null) {
            try {Runtime.getRuntime().removeShutdownHook(_shutdownHook);}
            catch (IllegalStateException ise) { /* ignored */ }
        }
        killKeys();
        for (Runnable task : _context.getShutdownTasks()) {
            if (_log.shouldWarn()) {_log.warn("Running shutdown task " + task.getClass());}
            try {task.run();}
            catch (Throwable t) {_log.log(Log.CRIT, "Error running Shutdown Task", t);} // NOSONAR shutdown path
        }
        _context.removeShutdownTasks();
        // hard and ugly
        if (_context.hasWrapper()) {_log.log(Log.CRIT, "Restarting with new Router Identity");}
        else {_log.log(Log.CRIT, "Shutting down because old Router Identity was INVALID -> Restart I2P");}
        finalShutdown(EXIT_HARD_RESTART);
    }

    /**
     * <p>Could block for 10 seconds or forever.
     */
    private void warmupCrypto() {
        String oldLoaded = _context.getProperty(PROP_JBIGI);
        String oldProcessor = _context.getProperty(PROP_JBIGI_PROCESSOR);
        String processor = null;
        if (SystemVersion.isX86()) {
            /**
             * <p>
             * Check to see if processor changed since last time we ran, or if we detected a different
             * processor model due to CPUID code changes, or if we changed 32/64 bit.
             * If so, delete the old jbigi.so file, to protect against a JVM crash.
             * <p>
             * We do this before calling elGamalEngine(), which calls NBI.
             * We take care not to access the NBI class yet.
             */
            try {
                processor = CPUID.getInfo().getCPUModelString();
                if (SystemVersion.is64Bit()) {processor += "/64";}
                if (oldProcessor != null && !oldProcessor.equals(processor)) {
                    // delete old so file
                    boolean isWin = SystemVersion.isWindows();
                    boolean isMac = SystemVersion.isMac();
                    String osName = System.getProperty("os.name").toLowerCase(Locale.US);
                    // only do this on these OSes
                    boolean goodOS = isWin || isMac || osName.contains("linux") || osName.contains("freebsd");
                    File jbigiJar = new File(_context.getLibDir(), "jbigi.jar");
                    if (goodOS && jbigiJar.exists() && _context.getBaseDir().canWrite()) {
                        String libPrefix = isWin ? "" : "lib";
                        String libSuffix;
                        if (isWin) {
                            libSuffix = ".dll";
                        } else if (isMac) {
                            libSuffix = ".jnilib";
                        } else {
                            libSuffix = ".so";
                        }
                        File jbigiLib = new File(_context.getBaseDir(), libPrefix + "jbigi" + libSuffix);
                        if (jbigiLib.canWrite()) {
                            String path = jbigiLib.getAbsolutePath();
                            boolean success = FileUtil.copy(path, path + ".bak", true, true);
                            if (success) {
                                success = jbigiLib.delete();
                                if (success) {
                                    if (_log.shouldInfo())
                                        _log.info("Processor change detected, moved jbigi library to " +
                                                           path + ".bak");
                                    if (_log.shouldInfo())
                                        _log.info("Check logs for successful installation of new library");
                                }
                            }
                        }
                    }
                }
            } catch (UnknownCPUException e) { /* ignored */ }
        }
        _context.random().nextBoolean();
        // Instantiate to fire up the YK refiller thread
        _context.elGamalEngine();
        String loaded = NativeBigInteger.getLoadedResourceName();
        Map<String, String> changes = null;
        if (loaded != null && !loaded.equals(oldLoaded)) {
            changes = new HashMap<>(2);
            changes.put(PROP_JBIGI, loaded);
        }
        if (processor != null && !processor.equals(oldProcessor)) {
            if (changes == null) {changes = new HashMap<>(1);}
            changes.put(PROP_JBIGI_PROCESSOR, processor);
        }
        if (changes != null) {saveConfig(changes, null);}
    }

    /** <p>Shut down after all tunnels are gone. */
    public static final int EXIT_GRACEFUL = 2;
    /** <p>Shut down immediately. */
    public static final int EXIT_HARD = 3;
    /** <p>Shut down immediately. */
    public static final int EXIT_OOM = 10;
    /** <p>Shut down immediately, and tell the wrapper to restart. */
    public static final int EXIT_HARD_RESTART = 4;
    /** <p>Shut down after all tunnels are gone, and tell the wrapper to restart. */
    public static final int EXIT_GRACEFUL_RESTART = 5;

    /**
     * <p>Shutdown with no chance of cancellation.
     * Blocking, will call exit() and not return unless setKillVMOnExit(false) was previously called,
     * or a final shutdown is already in progress.
     * May take several seconds as it runs all the shutdown hooks.
     *
     * @param exitCode one of the EXIT_* values, non-negative
     * @throws IllegalArgumentException if exitCode negative
     */
    public synchronized void shutdown(int exitCode) {
        if (exitCode < 0) {throw new IllegalArgumentException();}
        synchronized(_stateLock) {
            if (_state == State.FINAL_SHUTDOWN_1 ||
                _state == State.FINAL_SHUTDOWN_2 ||
                _state == State.FINAL_SHUTDOWN_3 ||
                _state == State.STOPPED)
                return;
            changeState(State.FINAL_SHUTDOWN_1);
        }
        _context.throttle().setShutdownStatus();
        if (_shutdownHook != null) {
            try {Runtime.getRuntime().removeShutdownHook(_shutdownHook);}
            catch (IllegalStateException ise) { /* ignored */ }
        }
        shutdown2(exitCode);
    }

    /**
     * <p>Cancel the JVM runtime hook before calling this.
     * Called by the ShutdownHook.
     * NOT to be called by others, use shutdown().
     *
     * @param exitCode one of the EXIT_* values, non-negative
     * @throws IllegalArgumentException if exitCode negative
     */
    @SuppressWarnings("java:S1181")
    public synchronized void shutdown2(int exitCode) {
        if (exitCode < 0) {throw new IllegalArgumentException();}
        changeState(State.FINAL_SHUTDOWN_2);
        // help us shut down esp. after OOM
        int priority = (exitCode == EXIT_OOM) ? Thread.MAX_PRIORITY - 1 : Thread.NORM_PRIORITY + 2;
        Thread.currentThread().setPriority(priority);
        String exitString = "";
        if (exitCode == 2) {exitString = "graceful shutdown";}
        else if (exitCode == 3) {exitString = "hard shutdown";}
        else if (exitCode == 4) {exitString = "hard restart";}
        else if (exitCode == 5) {exitString = "graceful restart";}
        else if (exitCode == 10) {exitString = "forced restart (Out of Memory error)";}
        if (exitCode >= 2) {_log.log(Log.CRIT, "Initiating " + exitString);}
        // So we can get all the way to the end
        // No, you can't do Thread.currentThread.setDaemon(false)
        if (_killVMOnEnd) {
            try {(new Spinner()).start();}
            catch (Throwable t) { /* ignored */ } // NOSONAR shutdown path
        }
        ((RouterClock) _context.clock()).removeShiftListener(this);
        // if GracefulShutdown didn't call us
        if (Thread.currentThread() != _gracefulShutdownDetector)
            _gracefulShutdownDetector.interrupt();
        _context.random().saveSeed();
        I2PThread.removeOOMEventListener(_oomListener);
        // Run the shutdown hooks first in case they want to send some goodbye messages
        // Maybe we need a delay after this too?
        LinkedList<Thread> tasks = new LinkedList<>();
        LinkedList<String> owners = new LinkedList<>();
        for (Runnable task : _context.getShutdownTasks()) {
            String owner = shutdownTaskOwner(task);
            if (_log.shouldWarn()) {_log.warn(shutdownTaskStartRow(owner));}
            try {
                Thread t = new I2PAppThread(task, SHUTDOWN_THREAD_NAME + '-' + owner);
                t.setDaemon(true);
                t.start();
                tasks.add(t);
                owners.add(owner);
            } catch (Throwable t) {_log.log(Log.CRIT, "Error running the shutdown task from " +
                                                       owner, t);} // NOSONAR shutdown path
        }
        long waitSecs = SHUTDOWN_WAIT_SECS;
        if (SystemVersion.isSlow()) {waitSecs *= 2;}
        final long maxWait = System.currentTimeMillis() + (waitSecs *1000);
        Thread th;
        while ((th = tasks.poll()) != null) {
            String owner = owners.poll();
            long toWait = maxWait - System.currentTimeMillis();
            if (toWait <= 0) {
                _log.logAlways(Log.WARN, "Shutdown tasks took more than " + waitSecs + "s to run");
                tasks.clear();
                break;
            }
            try {th.join(toWait);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (th.isAlive()) {
                _log.logAlways(Log.WARN, shutdownTaskTimeoutRow(owner, waitSecs));
                tasks.clear();
                break;
            } else if (_log.shouldInfo()) {_log.info(shutdownTaskFinishedRow(owner));}
        }

        // Set the last version to the current version, since 0.8.13
        if (!RouterVersion.VERSION.equals(_config.get("router.previousVersion"))) {
            saveConfig("router.previousVersion", RouterVersion.VERSION);
        }

        _context.removeShutdownTasks();
        _context.deleteTempDir();

        // All in-JVM clients should be gone by now,
        // unless they are stuck waiting for tunnels.
        // If we have any of those, or external clients,
        // we will wait below for the I2CP disconnect messages to get to them.
        boolean waitForClients = _killVMOnEnd && !_context.clientManager().listClients().isEmpty();
        int delay = 2000;
        if (_log.shouldWarn()) {_log.warn("Stopping ClientManager");}
        try {_context.clientManager().shutdown();}
        catch (Throwable t) {_log.error("[ClientManager] " + DataHelper.messageOf(t));} // NOSONAR shutdown path
        if (waitForClients) {
            // Give time for the disconnect messages to get to them
            // so they can shut down correctly before the JVM goes away.
            // Held under the Router monitor: shutdown() is one-shot, and the
            // monitor keeps a second caller out of the sequence while this wait
            // and the subsystem teardown below run.
            try {Thread.sleep(delay);} catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if (_log.shouldWarn()) {
                _log.warn("Done waiting " + delay + "ms for clients to disconnect, terminating subsystems");
            }
        }

        shutdownSubsystems();

        List<RouterContext> contexts = RouterContext.getContexts();
        contexts.remove(_context);

        // shut down I2PAppContext tasks here

        try {_context.elGamalEngine().shutdown();}
        catch (Throwable t) {_log.log(Log.CRIT, "[ElGamal engine] " + DataHelper.messageOf(t));}

        if (contexts.isEmpty()) { /* ignored */ } // any thing else to shut down?
        else {
            _log.logAlways(Log.WARN, "Warning - " + contexts.size() + " routers remaining in this JVM, not releasing all resources");
        }
        try {((FortunaRandomSource)_context.random()).shutdown();}
        catch (Throwable t) {_log.log(Log.CRIT, "[FortunaRandomSource] " + DataHelper.messageOf(t));}

        // logManager shut down in finalShutdown()
        _watchdog.shutdown();
        _watchdogThread.interrupt();
        _eventLog.addEvent(EventLog.STOPPED, exitString);
        finalShutdown(exitCode);
    }

    /** <p>Name of the thread a shutdown task runs on, with its owner behind it. */
    private static final String SHUTDOWN_THREAD_NAME = "ShutTask";

    /**
     * <p>The class a shutdown task belongs to, in the form a log row and a thread name can carry.
     * <p>A task is usually a lambda, and a lambda's own class name is generated -
     * {@code net.i2p.util.SimpleTimer2$$Lambda/0x00000000371df2a0} - so the row for a task named
     * the thing that made it, badly, and nothing else: all 110 rows of one live shutdown read
     * that way. The class that defined the lambda is the part of that name before the marker, and
     * an inner or anonymous class is named by the class it sits in.
     *
     * @param task the task about to run
     * @return the simple name of the class the task belongs to, never null
     * @since 0.9.72+
     */
    static String shutdownTaskOwner(Runnable task) {
        String name = task.getClass().getName();
        int lambda = name.indexOf("$$Lambda");
        if (lambda > 0) {name = name.substring(0, lambda);}
        int pkg = name.lastIndexOf('.');
        if (pkg > 0) {name = name.substring(pkg + 1);}
        // The last name a nested class carries is the one worth reading. A bare number is what an
        // anonymous class is left with, and it says nothing about the task behind it.
        for (int last = name.lastIndexOf('$'); last > 0; last = name.lastIndexOf('$')) {
            String inner = name.substring(last + 1);
            if (inner.isEmpty() || Character.isDigit(inner.charAt(0))) {
                name = name.substring(0, last);
            } else {
                name = inner;
                break;
            }
        }
        return name;
    }

    /**
     * <p>The row for a shutdown task as it is started, naming the class it belongs to.
     *
     * @param owner the class the task belongs to, from {@link #shutdownTaskOwner}
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String shutdownTaskStartRow(String owner) {
        return "Running the shutdown task from " + owner;
    }

    /**
     * <p>The row for a shutdown task still running when the wait for the shutdown tasks ended.
     * <p>The row that stood here named only the thread, and every shutdown task runs on a thread
     * with the same name, so the one row that says the shutdown stalled could not say what
     * stalled.
     *
     * @param owner the class the task belongs to, from {@link #shutdownTaskOwner}
     * @param waitSecs seconds the router waited for the tasks before giving up
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String shutdownTaskTimeoutRow(String owner, long waitSecs) {
        return "Shutdown task from " + owner + " did not finish in " + waitSecs + "s";
    }

    /**
     * <p>The row for a shutdown task that finished inside the wait.
     *
     * @param owner the class the task belongs to, from {@link #shutdownTaskOwner}
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String shutdownTaskFinishedRow(String owner) {
        return "Shutdown task from " + owner + " finished";
    }

    /**
     * <p>Shut down all router subsystems.
     * Error handling level depends on log verbosity:
     * debug → full stack trace, advanced → message only, else → silent.
     *
     * @since 0.9.70+
     */
    private void shutdownSubsystems() {
        boolean debug = _log.shouldDebug();
        boolean advanced = isAdvanced();
        shutdownOne("NamingService", debug, advanced, () -> _context.namingService().shutdown());
        shutdownOne("JobQueue", debug, advanced, () -> _context.jobQueue().shutdown());
        shutdownOne("TunnelManager", debug, advanced, () -> _context.tunnelManager().shutdown());
        shutdownOne("TunnelDispatcher", debug, advanced, () -> _context.tunnelDispatcher().shutdown());
        shutdownOne("NetworkDb", debug, advanced, () -> _context.netDbSegmentor().shutdown());
        shutdownOne("CommSystem", debug, advanced, () -> _context.commSystem().shutdown());
        shutdownOne("BandwidthLimiter", debug, advanced, () -> _context.bandwidthLimiter().shutdown());
        shutdownOne("PeerManager", debug, advanced, () -> _context.peerManager().shutdown());
        shutdownOne("MessageRegistry", debug, advanced, () -> _context.messageRegistry().shutdown());
        shutdownOne("MessageValidator", debug, advanced, () -> _context.messageValidator().shutdown());
        shutdownOne("InboundNetPool", debug, advanced, () -> _context.inNetMessagePool().shutdown());
        shutdownOne("ClientMessagePool", debug, advanced, () -> _context.clientMessagePool().shutdown());
        shutdownOne("SessionKeyManager", debug, advanced, () -> _context.sessionKeyManager().shutdown());
        shutdownOne("ECIES engine", debug, advanced, () -> _context.eciesEngine().shutdown());
        shutdownOne("MessageHistoryLogger", debug, advanced, () -> _context.messageHistory().shutdown());
        shutdownOne("StatsManager", debug, advanced, () -> _context.statManager().shutdown());
        if (_bandwidthHistory != null) {
            shutdownOne("BandwidthHistory", debug, advanced, () -> _bandwidthHistory.save());
        }
    }

    /**
     * <p>Shut down a single subsystem, with error logging appropriate to verbosity.
     *
     * @param name subsystem name for logging
     * @param debug if true, log full stack trace on error
     * @param advanced if true, log message-only on error
     * @param task the shutdown operation
     * @since 0.9.70+
     */
    private void shutdownOne(String name, boolean debug, boolean advanced, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            if (debug) {
                _log.error("Shutdown task " + name + " failed", t);
            } else if (advanced) {
                String msg = t.getMessage();
                if ("TunnelDispatcher".equals(name) && msg != null) {
                    msg = msg.replace("Cannot invoke \"net.i2p.router.tunnel.TunnelGateway$Receiver.getSendTo()\"",
                                      "Cannot send to TunnelGateway");
                }
                _log.error("Shutdown task " + name + " failed -> " + (msg != null ? msg : t.getClass().getName()));
            }
        }
    }

    /**
     * <p>Disable dynamic key functionality for the moment, as it may be harmful and doesn't
     * add meaningful anonymity.
     */
    private static final boolean ALLOW_DYNAMIC_KEYS = true;

    /**
     * <p>Cancel the JVM runtime hook before calling this.
     *
     * @param exitCode one of the EXIT_* values, non-negative
     */
    @SuppressWarnings("java:S1181")
    private synchronized void finalShutdown(int exitCode) {
        changeState(State.FINAL_SHUTDOWN_3);
        clearCaches();
        if (exitCode == 2) {_log.log(Log.CRIT, "Completed graceful shutdown");}
        else if (exitCode == 3) {_log.log(Log.CRIT, "Completed hard shutdown");}
        try {_context.logManager().shutdown();} catch (Throwable t) { /* ignored */ }
        try {BanLogger.shutdown();} catch (Throwable t) { /* ignored */ }
        if (_markLiveliness != null) {
            _markLiveliness.cancel();
            _markLiveliness = null;
        }
        if (ALLOW_DYNAMIC_KEYS && _context.getBooleanProperty(PROP_DYNAMIC_KEYS)) {killKeys();}

        if (!SystemVersion.isAndroid()) {
            File f = getPingFile();
            if (!f.delete() && _log.shouldWarn())
                _log.warn("Failed to delete ping file " + f.getName());
        }

        // Only do this on Android. On desktop, rogue threads
        // may create a new I2PAppContext before the JVM stops
        // if we delete this one.
        if (SystemVersion.isAndroid()) {RouterContext.killGlobalContext();}

        // Since 0.8.8, for Android and the wrapper
        for (Runnable task : _context.getFinalShutdownTasks()) {
            try {task.run();}
            catch (Throwable t) {
                if (_log.shouldWarn())
                    _log.warn("Running final shutdown task " + t);
            }
        }
        _context.getFinalShutdownTasks().clear();

        if (_killVMOnEnd) {
            // Let the runtime shutdown hooks run before the JVM goes away.
            // finalShutdown() holds the Router monitor for the whole sequence,
            // which is what keeps a second shutdown caller from re-entering a
            // context that is already being torn down.
            try {Thread.sleep(1000);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            // allow the Runtime shutdown hooks to execute
            Runtime.getRuntime().exit(exitCode);
        }
        changeState(State.STOPPED);
    }

    /**
     * <p>Non-blocking shutdown.
     * <p>
     * Call this if we want the router to kill itself as soon as we aren't
     * participating in any more tunnels (etc).  This will not block and doesn't
     * guarantee any particular time frame for shutting down.  To shut the
     * router down immediately, use {@link #shutdown}.  If you want to cancel
     * the graceful shutdown (prior to actual shutdown ;), call
     * {@link #cancelGracefulShutdown}.
     * <p>
     * Exit code will be EXIT_GRACEFUL.
     * <p>
     * Shutdown delay will be from zero to 11 minutes.
     */
    public void shutdownGracefully() {shutdownGracefully(EXIT_GRACEFUL);}

    /**
     * <p>Non-blocking shutdown.
     * <p>
     * Call this with EXIT_HARD or EXIT_HARD_RESTART for a non-blocking,
     * hard, non-graceful shutdown with a brief delay to allow a UI response
     * <p>
     * Returns silently if a final shutdown is already in progress.
     *
     * @param exitCode one of the EXIT_* values, non-negative
     * @throws IllegalArgumentException if exitCode negative
     */
    public void shutdownGracefully(int exitCode) {
        if (exitCode < 0) {throw new IllegalArgumentException();}
        boolean defer;
        final int generation;
        synchronized(_stateLock) {
            if (isFinalShutdownInProgress()) {return;} // too late
            if (_gracefulShutdownDeferred) {return;}   // the servers are already being stopped
            defer = defersForDelayedServers(exitCode);
            _gracefulShutdownDeferred = defer;
            generation = ++_shutdownGeneration;
        }
        if (defer) {
            net.i2p.i2ptunnel.TunnelControllerGroup tcg = net.i2p.i2ptunnel.TunnelControllerGroup.getInstance();
            // Stop the hosted servers first, on their configured delays, and begin the
            // shutdown proper only once they are all down. Announcing first would put
            // every server's offline time inside the router's own downtime, which is
            // the correlation the delay exists to break.
            if (tcg != null && tcg.prepareGracefulShutdown(new Runnable() {
                public void run() {beginGracefulShutdown(exitCode, generation);}
            })) {
                if (_log.shouldInfo()) {
                    _log.info("Holding the graceful shutdown -> Stopping the hosted servers first");
                }
                return;
            }
            synchronized(_stateLock) {_gracefulShutdownDeferred = false;}
        }
        beginGracefulShutdown(exitCode, generation);
    }

    /**
     * <p>Whether a shutdown request stops the hosted server tunnels on their
     * configured delays before the router announces anything.
     * <p>Only the graceful codes. The console's Shutdown immediately and Restart
     * immediately actions arrive here as {@link #EXIT_HARD} and
     * {@link #EXIT_HARD_RESTART}, and a request that says immediately must not be held
     * for the length of a configured server delay, which runs to minutes.
     *
     * @param exitCode one of the EXIT_* values
     * @return true to stop the delayed servers first and begin the shutdown afterwards
     * @since 0.9.72+
     */
    static boolean defersForDelayedServers(int exitCode) {
        return exitCode == EXIT_GRACEFUL || exitCode == EXIT_GRACEFUL_RESTART;
    }

    /**
     * <p>The graceful shutdown sequence itself: tell the network we are leaving, stop
     * accepting transit tunnels, and wake the shutdown monitor so it can finish the job
     * once participation drains.
     * <p>Run at once when there is nothing to wait for, and from the delayed-server
     * completion hook when there was - see {@link #shutdownGracefully(int)}. The
     * generation is the one that request carried: a shutdown cancelled while the
     * servers were still stopping must not be started by the last server's timer, so a
     * hook from a superseded generation does nothing.
     *
     * @param exitCode one of the EXIT_* values, non-negative
     * @param generation the shutdown request this call belongs to
     * @since 0.9.72+
     */
    private void beginGracefulShutdown(int exitCode, int generation) {
        synchronized(_stateLock) {
            if (isFinalShutdownInProgress()) {return;} // too late
            if (generation != _shutdownGeneration) {return;} // cancelled or superseded
            _gracefulShutdownDeferred = false;
            changeState(State.GRACEFUL_SHUTDOWN);
            _gracefulExitCode = exitCode;
        }
        _context.throttle().setShutdownStatus();
        synchronized (_gracefulShutdownLock) {_gracefulShutdownLock.notifyAll();}
    }

    /**
     * <p>Cancel any prior request to shut the router down gracefully.
     * <p>
     * Returns silently if a final shutdown is already in progress.
     */
    public void cancelGracefulShutdown() {
        synchronized(_stateLock) {
            if (isFinalShutdownInProgress()) {return;} // too late
            changeState(State.RUNNING);
            _gracefulExitCode = -1;
            // Supersedes any deferral still counting down, so the last server's timer
            // does not start the shutdown this caller just cancelled.
            _shutdownGeneration++;
            _gracefulShutdownDeferred = false;
        }
        _context.throttle().cancelShutdownStatus();
        net.i2p.i2ptunnel.TunnelControllerGroup tcg = net.i2p.i2ptunnel.TunnelControllerGroup.getInstance();
        if (tcg != null) {
            tcg.cancelDelayedShutdown();
        }
        synchronized (_gracefulShutdownLock) {_gracefulShutdownLock.notifyAll();}
    }

    /**
     * <p>
     * What exit code do we plan on using when we shut down (or -1, if there isn't a graceful shutdown planned).
     *
     * @return one of the EXIT_* values or -1
     */
    public int scheduledGracefulExitCode() {
        synchronized(_stateLock) {return _gracefulExitCode;}
    }

    /**
     * <p>How long until the graceful shutdown will kill us?
     *
     * @return -1 if no shutdown in progress.
     */
    public long getShutdownTimeRemaining() {
        synchronized(_stateLock) {
            if (_gracefulExitCode <= 0) return -1; // maybe Long.MAX_VALUE would be better?
            if (_gracefulExitCode == EXIT_HARD || _gracefulExitCode == EXIT_HARD_RESTART) {return 0;}
        }
        long exp = _context.tunnelManager().getLastParticipatingExpiration();
        if (exp < 0) {return 0;}
        else {return Math.max(0, exp + 2*CLOCK_FUDGE_FACTOR - _context.clock().now());}
    }

    /**
     * <p>Save the current config options (returning true if save was
     * successful, false otherwise)
     * <p>
     * Synchronized with file read in {@link #getConfig}.
     *
     * @return true if the properties were written, false if the write failed
     */
    public boolean saveConfig() {
        try {
            Properties ordered = new OrderedProperties();
            synchronized(_configFileLock) {
                ordered.putAll(_config);
                DataHelper.storeProps(ordered, new File(_configFilename));
            }
        } catch (IOException ioe) {
                // warning, _log will be null when called from constructor
                if (_log != null) {_log.error("Error saving the config to " + _configFilename, ioe);}
                else {System.err.println("Error saving the config to " + _configFilename + ": " + ioe);} // NOSONAR
                return false;
        }
        return true;
    }

    /**
     * <p>Updates the current config with the given key/value and then saves it.
     * Prevents a race in the interval between _config.put()/_config.remove() and saveConfig(),
     * Synchronized with getConfig() / saveConfig().
     *
     * @param name setting to add/change/remove before saving
     * @param value if non-null, updated value; if null, setting will be removed
     * @return true if the config file was written
     * @since 0.8.13
     */
    public boolean saveConfig(String name, String value) {
        synchronized(_configFileLock) {
            if (value != null) {_config.put(name, value);}
            else {_config.remove(name); _context.removeProperty(name);}
            return saveConfig();
        }
    }

    /**
     * <p>Updates the current config and then saves it.
     * Prevents a race in the interval between _config.putAll()/_config.remove() and saveConfig(),
     * Synchronized with getConfig() / saveConfig().
     *
     * @param toAdd settings to add/change before saving, may be null or empty
     * @param toRemove settings to remove before saving, may be null or empty
     * @return true if the config file was written
     * @since 0.8.13
     */
    @SuppressWarnings({"unchecked", "rawtypes" })
    public boolean saveConfig(Map toAdd, Collection<String> toRemove) {
        synchronized(_configFileLock) {
            if (toAdd != null) {_config.putAll(toAdd);}
            if (toRemove != null) {
                for (String s : toRemove) {_config.remove(s); _context.removeProperty(s);}
            }
            return saveConfig();
        }
    }

    /**
     * <p>The clock shift listener.
     * Restart the router if we should.
     *
     * @since 0.8.8
     */
    public void clockShift(long delta) {
        if (delta > -60*1000 && delta < 60*1000) {return;}
        synchronized(_stateLock) {
            if (gracefulShutdownInProgress() || !isAlive()) {return;}
        }
        _eventLog.addEvent(EventLog.CLOCK_SHIFT, Long.toString(delta) + "ms");
        // update the routing key modifier
        _context.routerKeyGenerator().generateDateBasedModData();
        if (delta > 0) {_log.error("Restarting after a large clock shift forward by " + DataHelper.formatDuration(delta));}
        else {_log.error("Restarting after a large clock shift backward by " + DataHelper.formatDuration(0 - delta));}
        restart();
    }

    /**
     * <p>
     * A "soft" restart, primarily of the comm system, after a port change or large step-change in system time.
     * Does not stop the whole JVM, so it is safe even in the absence of the wrapper.
     * This is not a graceful restart - all peer connections are dropped immediately.
     * <p>
     * As of 0.8.8, this returns immediately and does the actual restart in a separate thread.
     * Poll {@link #isAlive()} if you need to know when the restart is complete.
     * <p>
     * Not recommended for external use.
     */
    public synchronized void restart() {
        synchronized(_stateLock) {
            if (gracefulShutdownInProgress() || !isAlive()) {return;}
            changeState(State.RESTARTING);
        }
        ((RouterClock) _context.clock()).removeShiftListener(this);
        // Stop accepting tunnels, etc.
        // This also prevents netdb from immediately expiring all the RIs
        _started = System.currentTimeMillis(); // NOSONAR S3252 false positive
        synchronized(_configFileLock) {_downtime = 1;}
        Thread t = new I2PThread(new Restarter(_context), "RtrRestart");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        t.start();
    }

    /**
     * <p>Usage: Router [rebuild]
     * No other options allowed, for now
     * Instantiates Router(), and either installs updates and exits,
     * or calls runRouter().
     * <p>
     * Not recommended for embedded use.
     * Applications bundling I2P should instantiate a Router and call runRouter().
     *
     * @param args null ok
     * @throws IllegalArgumentException if an unrecognized option is given, or more than
     *                                  one argument is passed
     */
    public static void main(String[] args) {
        boolean rebuild = false;
        if (args != null) {
            boolean error = false;
            Getopt g = new Getopt("router", args, "");
            int c;
            while ((c = g.getopt()) != -1) {
                switch (c) {
                    default:
                        error = true;
                }
            }
            int remaining = args.length - g.getOptind();
            if (remaining > 1) {error = true;}
            else if (remaining == 1) {
                rebuild = args[g.getOptind()].equals("rebuild");
                if (!rebuild) {error = true;}
            }
            if (error) {throw new IllegalArgumentException();}
        }

        System.out.println("Starting I2P+ " + RouterVersion.FULL_VERSION + "..."); // NOSONAR CLI startup
        Router r;
        try {r = new Router();}
        catch (IllegalStateException ise) {System.exit(-1); return;}
        if (rebuild) {r.rebuildNewIdentity();}
        else {
            /**
             * <p>This is here so that we can get the directory location from the context for the
             * zip file and the base location to unzip to. If it does an update, it never returns.
             * I guess it's better to have the other-router check above this, we don't want to
             * overwrite an existing running router's jar files, except for ours.
             */
            InstallUpdate.installUpdates(r);
            // *********  Start no threads before here ********* //
            r.runRouter();
        }
    }

    /**
     * <p>Returns the file recording when the router last ran.
     *
     * @return the ping file
     */
    private File getPingFile() {
        String s = _context.getProperty("router.pingFile", "router.ping");
        File f = new File(s);
        if (!f.isAbsolute()) {f = new File(_context.getPIDDir(), s);}
        return f;
    }

    /** <p>Interval between watchdog liveliness touches, one minute. */
    private static final long LIVELINESS_DELAY = 60L*1000;

    /**
     * <p>Writes a startup line to stderr, before the log system exists. The
     * service wrapper prefixes its own level to every stderr line, so the
     * message carries none.
     *
     * @param msg the line to write
     */
    private static void startupLog(String msg) {
        System.err.println(msg); // NOSONAR startup, before the log system is up
    }

    /**
     * <p>Check the file "{@code router.ping}", but if
     * that file already exists and was recently written to, return false as there is
     * another instance running.
     *
     * @return true if the router is the only one running
     * @since 0.8.2
     */
    private boolean isOnlyRouterRunning() {
        File f = getPingFile();
        if (f.exists()) {
            long lastWritten = f.lastModified();
            long downtime = System.currentTimeMillis() - lastWritten;
            synchronized(_configFileLock) {
                if (downtime > 0 && _downtime < 0) {_downtime = downtime;}
            }
            if (downtime > LIVELINESS_DELAY) {
                startupLog("Old router was not shut down gracefully -> Deleting " + f);
                if (!f.delete()) {
                    startupLog("Failed to delete liveness file " + f.getName());
                }
                if (lastWritten > 0) {
                    _eventLog.addEvent(EventLog.CRASHED, Translate.getString("{0} ago",
                                       DataHelper.formatDuration2(downtime), _context, BUNDLE_NAME));
                }
            } else {return false;}
        }
        return true;
    }

    /**
     * <p>Start a thread that will periodically update the file "{@code router.ping}".
     * {@link #isOnlyRouterRunning()} MUST have been called previously.
     */
    private void beginMarkingLiveliness() {
        File f = getPingFile();
        _markLiveliness = new MarkLiveliness(this, f, LIVELINESS_DELAY - (5*1000));
        _markLiveliness.schedule(LIVELINESS_DELAY - (5*1000));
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
     * @return the estimated downtime
     * @since 0.9.47
     */
    public long getEstimatedDowntime() {
        synchronized(_configFileLock) {
            if (_downtime >= 0) {return _downtime;}
            long stopped = _eventLog.getLastEvent(EventLog.STOPPED, _context.clock().now() - 365*24*60*60*1000L);
            long downtime = stopped > 0 ? _started - stopped : 0;
            if (downtime < 0) {downtime = 0;}
            if (_log.shouldWarn()) {
                _log.warn("Router has been down for " + DataHelper.formatDuration(downtime));
            }
            _downtime = downtime;
            return downtime;
        }
    }

    /**
     * <p>Only for soft restart. Not for external use.
     *
     * @param downtime the expected downtime in milliseconds, clamped up to a minimum of 1
     * @since 0.9.47
     */
    public void setEstimatedDowntime(long downtime) {
        if (downtime <= 0) {downtime = 1;}
        synchronized(_configFileLock) {_downtime = downtime;}
    }

    /**
     * <p>Property naming the share of our bandwidth that tunnels may consume.
     */
    public static final String PROP_BANDWIDTH_SHARE_PERCENTAGE = "router.sharePercentage";
    /**
     * <p>Default share, as a percentage of the configured bandwidth limits.
     */
    public static final int DEFAULT_SHARE_PERCENTAGE = 90;

    /**
     * <p>What fraction of the bandwidth specified in our bandwidth limits should
     * we allow to be consumed by participating tunnels?
     *
     * @return a number less than one, not a percentage!
     */
    public double getSharePercentage() {
        String pct = _context.getProperty(PROP_BANDWIDTH_SHARE_PERCENTAGE);
        if (pct != null && pct.equals(_cachedSharePctProp)) {
            return _cachedSharePct;
        }
        double share;
        if (pct != null) {
            try {
                share = shareFromProperty(pct);
            } catch (NumberFormatException nfe) {
                if (_log.shouldInfo()) {_log.info("Unable to get the share percentage");}
                share = DEFAULT_SHARE_PERCENTAGE / 100.0d;
            }
        } else {
            share = DEFAULT_SHARE_PERCENTAGE / 100.0d;
        }
        // The value first, then the string it is cached under. A reader that matches
        // the string returns the value without recomputing, so publishing the string
        // first let it hand back the share from before the change - on the config
        // page's own thread and, with no barrier between the two writes, on the
        // tunnel-admission threads that read this every second.
        _cachedSharePct = share;
        _cachedSharePctProp = pct;
        return share;
    }

    /**
     * <p>The share of our bandwidth that participating tunnels may consume, from the
     * configured string. A value above one is read as a percentage, so 90 and 0.9
     * both mean ninety percent; a value of one or below is taken as the fraction.
     * <p>
     * Package-visible for testing.
     *
     * @param pct the configured value, non-null
     * @return the share as a fraction of the configured limits
     * @throws NumberFormatException if the configured value is not a number
     * @since 0.9.72+
     */
    static double shareFromProperty(String pct) {
        double d = Double.parseDouble(pct);
        return (d > 1) ? d / 100d : d;
    }

    /**
     * <p>Max of inbound and outbound rate in bytes per second.
     * @return the 1s rate
     */
    public int get1sRate() {return get1sRate(false);}

    /**
     * <p>When outboundOnly is false, outbound rate in bytes per second.
     * When true, max of inbound and outbound rate in bytes per second.
     * @param outboundOnly true to report just the outbound rate, false for the larger of the two
     * @return the 1s rate
     */
    public int get1sRate(boolean outboundOnly) {
        FIFOBandwidthLimiter bw = _context.bandwidthLimiter();
        int out = (int)bw.getSendBps();
        if (outboundOnly) {return out;}
        return (int)Math.max(out, bw.getReceiveBps());
    }

    /**
     * <p>Inbound rate in bytes per second.
     * @return the 1s rate in
     */
    public int get1sRateIn() {
        FIFOBandwidthLimiter bw = _context.bandwidthLimiter();
        return (int) bw.getReceiveBps();
    }

    /**
     * <p>Max of inbound and outbound rate in bytes per second.
     * @return the 15s rate
     */
    public int get15sRate() {return get15sRate(false);}

    /**
     * <p>When outboundOnly is false, outbound rate in bytes per second.
     * When true, max of inbound and outbound rate in bytes per second.
     * @param outboundOnly true to report just the outbound rate, false for the larger of the two
     * @return the 15s rate
     */
    public int get15sRate(boolean outboundOnly) {
        FIFOBandwidthLimiter bw = _context.bandwidthLimiter();
        int out = (int)bw.getSendBps15s();
        if (outboundOnly) {return out;}
        return (int)Math.max(out, bw.getReceiveBps15s());
    }

    /**
     * <p>Inbound rate in bytes per second.
     * @return the 15s rate in
     */
    public int get15sRateIn() {
        FIFOBandwidthLimiter bw = _context.bandwidthLimiter();
        return (int) bw.getReceiveBps15s();
    }

    /**
     * <p>Max of inbound and outbound rate in bytes per second.
     * @return the 1m rate
     */
    public int get1mRate() {return get1mRate(false);}

    /**
     * <p>When outboundOnly is false, outbound rate in bytes per second.
     * When true, max of inbound and outbound rate in bytes per second.
     * @param outboundOnly true to report just the outbound rate, false for the larger of the two
     * @return the 1m rate
     */
    public int get1mRate(boolean outboundOnly) {
        int send = 0;
        StatManager mgr = _context.statManager();
        RateStat rs = mgr.getRate("bw.sendRate");
        if (rs != null) {send = (int)rs.getRate(RateConstants.ONE_MINUTE).getAverageValue();}
        if (outboundOnly) {return send;}
        int recv = 0;
        rs = mgr.getRate("bw.recvRate");
        if (rs != null) {recv = (int)rs.getRate(RateConstants.ONE_MINUTE).getAverageValue();}
        return Math.max(send, recv);
    }

    /**
     * <p>Inbound rate in bytes per second.
     * @return the 1m rate in
     */
    public int get1mRateIn() {
        StatManager mgr = _context.statManager();
        RateStat rs = mgr.getRate("bw.recvRate");
        int recv = 0;
        if (rs != null) {recv = (int)rs.getRate(RateConstants.ONE_MINUTE).getAverageValue();}
        return recv;
    }

}
