package net.i2p;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.UserPrincipal;
import java.util.Collections;
import java.util.HashSet;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppManagerImpl;
import net.i2p.client.naming.NamingService;
import net.i2p.crypto.AESEngine;
import net.i2p.crypto.CryptixAESEngine;
import net.i2p.crypto.DSAEngine;
import net.i2p.crypto.ElGamalEngine;
import net.i2p.crypto.HMAC256Generator;
import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.SHA256Generator;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.Base64;
import net.i2p.data.RoutingKeyGenerator;
import net.i2p.internal.InternalClientManager;
import net.i2p.stat.StatManager;
import net.i2p.util.Clock;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.FileUtil;
import net.i2p.util.FortunaRandomSource;
import net.i2p.util.I2PProperties;
import net.i2p.util.I2PProperties.I2PPropertyCallback;
import net.i2p.util.KeyRing;
import net.i2p.util.Log;
import net.i2p.util.LogManager;
import net.i2p.util.PortMapper;
import net.i2p.util.RandomSource;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.TempDirScanner;

/**
 * <p>Provide a base scope for accessing singletons that I2P exposes.  Rather than
 * using the traditional singleton, where any component can access the component
 * in question directly, all of those I2P related singletons are exposed through
 * a particular I2PAppContext.  This helps not only with understanding their use
 * and the components I2P exposes, but it also allows multiple isolated
 * environments to operate concurrently within the same JVM - particularly useful
 * for stubbing out implementations of the rooted components and simulating the
 * software's interaction between multiple instances.</p>
 * <p>
 * As a simplification, there is also a global context - if some component needs
 * access to one of the singletons but doesn't have its own context from which
 * to root itself, it binds to the I2PAppContext's {@link #getGlobalContext()}, which is
 * the first context that was created within the JVM, or a new one if no context
 * existed already.  This functionality is often used within the I2P core for.
 * logging - e.g. <pre>
 *     private static final Log _log = new Log(someClass.class);
 * </pre>
 * It is for this reason that applications that care about working with multiple
 * contexts should build their own context as soon as possible (within the main(..))
 * so that any referenced components will latch on to that context instead of
 * instantiating a new one.  However, there are situations in which both can be
 * relevant.
 */
public class I2PAppContext {
    /** <p>The context that components without explicit root are bound. */
    protected static volatile I2PAppContext _globalAppContext;

    /** <p>Override properties for this context. */
    protected final I2PProperties _overrideProps;
    /** <p>Config properties merged with the system properties. */
    private volatile Properties _mergedProps;

    /** <p>The context's stat manager, created on demand. */
    private StatManager _statManager;
    /** <p>The session key manager. */
    protected SessionKeyManager _sessionKeyManager;
    /** <p>The context's naming service, created on demand. */
    private NamingService _namingService;
    /** <p>The context's ElGamal engine, created on demand. */
    private ElGamalEngine _elGamalEngine;
    /** <p>The context's AES engine, created on demand. */
    private AESEngine _AESEngine;
    /** <p>The context's log manager, created on demand. */
    private LogManager _logManager;
    /** <p>The context's HMAC-SHA256 generator, created on demand. */
    private HMAC256Generator _hmac256;
    /** <p>The context's SHA-256 generator, created on demand. */
    private SHA256Generator _sha;
    /** <p>The context clock, overridden in RouterContext. */
    protected Clock _clock;
    /** <p>The context's DSA engine, created on demand. */
    private DSAEngine _dsa;
    /** <p>The context's secure random source, created on demand. */
    private RandomSource _random;
    /** <p>The context's key generator, created on demand. */
    private KeyGenerator _keyGenerator;
    /** <p>The key ring, overridden in RouterContext. */
    protected KeyRing _keyRing;
    /** <p>The context's shared timer, created on demand. */
    private SimpleTimer2 _simpleTimer2;
    /** <p>The context's port mapper for UPnP. */
    private final PortMapper _portMapper;
    /** <p>Whether the stat manager has been created. */
    private volatile boolean _statManagerInitialized;
    /**
     * <p>Whether the session key manager has been initialized.
     */
    protected volatile boolean _sessionKeyManagerInitialized;
    /** <p>Whether the naming service has been created. */
    private volatile boolean _namingServiceInitialized;
    /** <p>Whether the ElGamal engine has been created. */
    private volatile boolean _elGamalEngineInitialized;
    /** <p>Whether the AES engine has been created. */
    private volatile boolean _AESEngineInitialized;
    /** <p>Whether the log manager has been created. */
    private volatile boolean _logManagerInitialized;
    /** <p>Whether the HMAC generator has been created. */
    private volatile boolean _hmac256Initialized;
    /** <p>Whether the SHA generator has been created. */
    private volatile boolean _shaInitialized;
    /** <p>Whether the clock is initialized, used in RouterContext. */
    protected volatile boolean _clockInitialized;
    /** <p>Whether the DSA engine has been created. */
    private volatile boolean _dsaInitialized;
    /** <p>Whether the random source has been created. */
    private volatile boolean _randomInitialized;
    /** <p>Whether the key generator has been created. */
    private volatile boolean _keyGeneratorInitialized;
    /** <p>Whether the key ring is initialized, used in RouterContext. */
    protected volatile boolean _keyRingInitialized;
    /** <p>Whether the shared timer has been created. */
    private volatile boolean _simpleTimer2Initialized;
    /** <p>Shutdown tasks to run on context shutdown. */
    protected final Set<Runnable> _shutdownTasks;
    /** <p>The installation's base directory. */
    private final File _baseDir;
    /**
     * <p>Name of the log directory used when <code>i2p.dir.log</code> is not set: a
     * directory of this name under the router directory. Startup code that runs
     * before a context exists uses it to pick the same place.
     *
     * @since 0.9.72+
     */
    public static final String LOG_DIR_NAME = "logs";
    /**
     * <p>Name of the key directory used when <code>i2p.dir.keys</code> is not set: a
     * directory of this name under the router directory, holding the private key
     * files and their backups.
     *
     * @since 0.9.72+
     */
    public static final String KEYS_DIR_NAME = "PrivateKeys";
    /**
     * <p>Name of the directory for the process files - the wrapper's pid and status
     * files and the router's own <code>router.ping</code> - used when
     * <code>i2p.dir.pid</code> is not set: a directory of this name under the router
     * directory. The launcher script uses it to pick the same place.
     *
     * @since 0.9.72+
     */
    public static final String RUN_DIR_NAME = "run";

    /**
     * <p>Name of the directory holding the router's own identity - the key file with its
     * private keys and the published <code>router.info</code> built from them - used
     * when <code>i2p.dir.identity</code> is not set: a directory of this name under
     * the router directory. The two files are one thing: copying the directory to
     * another installation moves the identity there, and removing it makes the router
     * build a new one on the next start.
     *
     * @since 0.9.72+
     */
    public static final String IDENTITY_DIR_NAME = "routerId";

    /**
     * <p>Name of the directory under the key directory holding the key file of every
     * destination this router runs - one <code>.dat</code> file per tunnel and
     * client destination, named by the tunnel's <code>privKeyFile</code> option. A
     * key file named by a config value is a name in this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String DESTINATIONS_DIR_NAME = "destinations";

    /**
     * <p>Name of the directory under the key directory holding a copy of the key file
     * of every destination that was deleted - one copy per destination, never
     * pruned, so an old destination can be recovered. It is kept apart from
     * {@link #DESTINATIONS_DIR_NAME} so the live keys stay readable at a glance in a
     * directory that only ever holds what is running now.
     *
     * @since 0.9.72+
     */
    public static final String DESTINATION_BACKUP_DIR_NAME = "destinations-backup";

    /**
     * <p>Name of the directory under the key directory holding the router identities
     * this router replaced - the key file and router info of each, stamped with the
     * time they were replaced, kept so a rebuilt identity can be put back.
     *
     * @since 0.9.72+
     */
    public static final String IDENTITY_BACKUP_DIR_NAME = "router-keys-backup";

    /**
     * <p>Name of the directory under the key directory holding the Java keystores -
     * the TLS keypairs and certificates of the console, of I2CP, of tunnels that
     * authenticate clients by certificate, and of router families. A keystore named
     * by a config value is a name in this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String KEYSTORE_DIR_NAME = "keystore";

    /**
     * <p>Name of the directory under the log directory holding the tunnel access
     * filters: each definition file named in the tunnel manager, and the list and
     * recorder files those definitions name. A filter file named by a config value
     * or by a definition line is a name in this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String FILTER_DIR_NAME = "filter";

    /**
     * <p>Name of the directory holding the addressbook's own files: its config, its
     * subscriptions, the black and category lists, the host-check status, the
     * addressbook database and the address books themselves. An address book named
     * by a config value is a name in this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String ADDRESSBOOK_DIR_NAME = "addressbook";

    /**
     * <p>Name of the directory holding the router's regenerable caches: the reverse DNS
     * lookup cache, the blinded build cache, the round-robin database the graphs are
     * drawn from, the archive of news entries the console has fetched, and the
     * archive of news entries the console has fetched. None of it is configuration
     * and none of it is worth backing up - a cache directory loses nothing but work
     * if it goes. A cache file named by the code is a name in this directory, not a
     * path.
     *
     * @since 0.9.72+
     */
    public static final String CACHE_DIR_NAME = "cache";

    /**
     * <p>Name of the directory holding what the console's news fetcher leaves behind:
     * the news feed the console renders, and the router blocklist the same signed
     * feed carries. That blocklist is enforced by {@code net.i2p.router.Blocklist},
     * so neither file is a cache, and the directory is kept apart from
     * {@link #CACHE_DIR_NAME} for that reason. A feed file named by the code is a
     * name in this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String FEED_DIR_NAME = "feed";

    /**
     * <p>Name of the directory the HTTP server tunnels' blocklists live in: the URL
     * patterns the operator writes, and the client destinations those tunnels have
     * blocked. One directory because the two files are read and written together, by
     * the same code, for one feature. A blocklist file named by the code is a name in
     * this directory, not a path.
     *
     * @since 0.9.72+
     */
    public static final String HTTPBLOCK_DIR_NAME = "httpblock";

    /**
     * <p>Config property naming the installation directory - <code>webapps/</code>,
     * <code>docs/</code>, <code>geoip/</code>, the jars' own home. Defaults to the
     * JVM's working directory.
     */
    public static final String PROP_BASE_DIR = "i2p.dir.base";
    /**
     * <p>Config property naming the data directory - the <code>*.config</code> files
     * and the directories of the files that go with them: <code>logs/</code>,
     * <code>PrivateKeys/</code>, <code>addressbook/</code>, <code>cache/</code>,
     * <code>feed/</code>, <code>httpblock/</code>, <code>run/</code> and the
     * router's own <code>routerId/</code>. Defaults to the base
     * directory, and the router, pid, app and key directories default to it in turn.
     */
    public static final String PROP_CONFIG_DIR = "i2p.dir.config";
    /**
     * <p>Config property naming the directory the router keeps its egress files in -
     * <code>netDb/</code>, <code>peerProfiles/</code>, <code>router.config</code>.
     * The router's own identity files are not here: they are in the identity
     * directory, see {@link #PROP_IDENTITY_DIR}.
     * Defaults to the config directory.
     */
    public static final String PROP_ROUTER_DIR = "i2p.dir.router";
    /**
     * <p>Config property naming the directory for the process files - the wrapper's
     * <code>i2p.pid</code>, <code>i2p.status</code> and <code>i2p.java.status</code>,
     * and the router's <code>router.ping</code>. A process file named by the code is
     * a name in this directory, not a path. Defaults to a {@link #RUN_DIR_NAME}
     * directory under the router directory.
     */
    public static final String PROP_PID_DIR = "i2p.dir.pid";
    /**
     * <p>Config property naming the directory the log files live in - the router's
     * rotating logs, the event log, the ban log, the wrapper log. A log filename is
     * a name in this directory, not a path. Defaults to a {@link #LOG_DIR_NAME}
     * directory under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_LOG_DIR = "i2p.dir.log";
    /**
     * <p>Config property naming the directory the private key files live in - the
     * tunnel and client destinations' <code>.dat</code> files and the backups of
     * them. A key filename is a name in this
     * directory, not a path. Defaults to a {@link #KEYS_DIR_NAME} directory under
     * the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_KEYS_DIR = "i2p.dir.keys";
    /**
     * <p>Config property naming the directory the addressbook's files live in - its
     * config and subscriptions, the address books, and the database the naming
     * service writes. An address book named by a config value is a name in this
     * directory, not a path. Defaults to an {@link #ADDRESSBOOK_DIR_NAME} directory
     * under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_ADDRESSBOOK_DIR = "i2p.dir.addressbook";
    /**
     * <p>Config property naming the directory the router's regenerable caches live in -
     * the reverse DNS cache, the blinded build cache, the graphs' round-robin
     * database and the fetched news archive. A cache file is a
     * name in this directory, not a path. Defaults to a {@link #CACHE_DIR_NAME}
     * directory under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_CACHE_DIR = "i2p.dir.cache";
    /**
     * <p>Config property naming the directory the console's news fetcher leaves its
     * results in - the news feed the console renders and the router blocklist the
     * same signed feed carries. A feed file is a name in this directory, not a path.
     * Defaults to a {@link #FEED_DIR_NAME} directory under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_FEED_DIR = "i2p.dir.feed";
    /**
     * <p>Config property naming the directory the HTTP server tunnels' blocklists live
     * in - <code>httpblocklist.txt</code>, the URL patterns the operator writes, and
     * <code>blockedclients.txt</code>, the destinations the tunnels have blocked. A
     * blocklist file is a name in this directory, not a path. Defaults to
     * a {@link #HTTPBLOCK_DIR_NAME} directory under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_HTTPBLOCK_DIR = "i2p.dir.httpblock";
    /**
     * <p>Config property naming the directory the router's own identity lives in - its
     * key file and the published router info built from it. Both are named by the
     * code, not by a config value, so this is the only way to move them. Defaults to
     * an {@link #IDENTITY_DIR_NAME} directory under the router directory.
     *
     * @since 0.9.72+
     */
    public static final String PROP_IDENTITY_DIR = "i2p.dir.identity";
    /**
     * <p>Config property naming the directory applications may store data in -
     * <code>eepsite/</code>. Defaults to the router directory.
     */
    public static final String PROP_APP_DIR = "i2p.dir.app";
    /**
     * <p>Config property naming the directory the jars and native libraries are in.
     * Defaults to a <code>lib/</code> directory under the base directory.
     */
    public static final String PROP_LIB_DIR = "i2p.dir.lib";
    /**
     * <p>Config property naming the directory for temporary files. Defaults to a
     * <code>temp/</code> directory under the system temp directory.
     */
    public static final String PROP_TEMP_DIR = "i2p.dir.temp";
    /**
     * <p>Config property naming the directory an application's own files are in.
     */
    public static final String PROP_PORTABLE_MODE = "i2p.dir.portableMode";
    /** <p>Directory holding i2p.properties. */
    private final File _configDir;
    /** <p>Directory holding the router's egress files. */
    private final File _routerDir;
    /** <p>Directory for pid files. */
    private final File _pidDir;
    /** <p>Directory holding the log files. */
    private final File _logDir;
    /** <p>Directory holding the private key files and their backups. */
    private final File _keyDir;
    /** <p>Directory holding the key file of every destination this router runs. */
    private final File _destinationsDir;
    /**
     * <p>Directory holding the tunnel access filters, under the log directory. Created
     * on first use, not at construction - only a router running filtered server
     * tunnels needs it.
     */
    private volatile File _filterDir;
    /**
     * <p>Directory holding the Java keystores, under the key directory. Created on
     * first use, not at construction - only a router with a TLS endpoint needs it.
     */
    private volatile File _keystoreDir;
    /**
     * <p>Directory holding the addressbook's files. Created on first use, not at
     * construction - only a router running the addressbook app needs it.
     */
    private volatile File _addressbookDir;
    /**
     * <p>Directory holding the router's regenerable caches. Created on first use, not
     * at construction - only a router drawing graphs, doing reverse lookups or
     * blocking HTTP clients needs it.
     */
    private volatile File _cacheDir;
    /**
     * <p>Directory the console's news fetcher writes into. Created on first use, not at
     * construction - only a router that fetches news needs it.
     */
    private volatile File _feedDir;
    /**
     * <p>Directory of the HTTP server tunnels' blocklists. Created on first use, not at
     * construction - only a router running an HTTP server tunnel needs it.
     */
    private volatile File _httpblockDir;
    /**
     * <p>Directory of the router's own identity - its key file and the router info built
     * from it. Created on first use, not at construction - the startup pass and the
     * router-info jobs are the only callers, and both run after the context exists.
     */
    private volatile File _identityDir;
    /** <p>Directory of the running application. */
    private final File _appDir;
    /**
     * <p>Prefix of the scratch directory this context creates in the temp parent,
     * and of the leftovers this cleanup looks for.
     */
    private static final String TEMP_PREFIX = "i2p-";
    /** <p>Suffix of the scratch directory this context creates and looks for. */
    private static final String TEMP_SUFFIX = ".tmp";
    /**
     * <p>How long a leftover scratch directory must have gone untouched before this
     * cleanup treats it as abandoned: two keep-alive intervals, because a
     * running JVM re-touches every file in its own scratch directory once an
     * interval, so one that is being touched is in use.
     */
    private static final long STALE_TEMP_AGE = 2 * TempDirScanner.KEEPALIVE_INTERVAL;
    /** <p>Directory for scratch files. */
    private volatile File _tmpDir;
    /** <p>Directory holding the jar files. */
    private final File _libDir;
    /** <p>Random for unique temp directory names. */
    private final Random _tmpDirRand = new Random();
    /** <p>The context's client app manager. */
    private final ClientAppManager _appManager;
    /**
     * <p>Guards for the lazily created context components, split from one
     * big lock to avoid deadlocks.
     */
    private final Object _lock1 = new Object(), _lock2 = new Object(), _lock3 = new Object(), _lock4 = new Object(),
                         _lock5 = new Object(), _lock7 = new Object(), _lock8 = new Object(),
                         _lock10 = new Object(), _lock11 = new Object(), _lock12 = new Object(),
                         _lock13 = new Object(), _lock14 = new Object(), _lock16 = new Object(),
                         _lock17 = new Object(), _lock20 = new Object();

    /**
     * <p>Pull the default context, creating a new one if necessary, else using
     * the first one created.
     * <p>
     * Warning - do not save the returned value, or the value of any methods below,
     * in a static field, or you will get the old context if a new router is
     * started in the same JVM after the first is shut down,
     * e.g. on Android.
     *
     * @return the global context for this JVM
     */
    public static I2PAppContext getGlobalContext() {
        // skip the global lock - _gAC must be volatile
        // http://www.cs.umd.edu/~pugh/java/memoryModel/DoubleCheckedLocking.html
        I2PAppContext rv = _globalAppContext;
        if (rv != null)
            return rv;

        synchronized (I2PAppContext.class) {
            if (_globalAppContext == null) {
                _globalAppContext = new I2PAppContext(false, null);
            }
        }
        return _globalAppContext;
    }

    /**
     * <p>Default context, unless there is one already.
     * NOT a public API, for use by RouterContext only, NOT for external use.
     *
     * @param ctx context constructed with doInit = false
     * @return success (false if previously set)
     * @since 0.9.33
     */
    protected static boolean setGlobalContext(I2PAppContext ctx) {
        synchronized (I2PAppContext.class) {
            if (_globalAppContext == null) {
                _globalAppContext = ctx;
                return true;
            }
        }
        // The call stack is the only thing that names who tried to install the
        // second context, so it is kept - but as the throwable of a real warning
        // on the log of the context still in force, not as a marker exception
        // printed to stdout, where it landed outside the router's logs and its
        // message ("I did it") said nothing.
        Log log = _globalAppContext.logManager().getLog(I2PAppContext.class);
        if (log.shouldWarn()) {
            log.warn(contextRejectedLine(ctx), new IllegalStateException("Context rejected: " +
                     (ctx != null ? ctx.getClass().getName() : "no context")));
        }
        return false;
    }

    /**
     * <p>The record for a context that was not installed because one already was.
     * <p>
     * The text written before this one went to stdout as "Warning - New context
     * not replacing old one, you now have a second one" - it did not say which
     * context was rejected, or that the first one stays in force, and a reader
     * of the router log never saw it at all.
     *
     * @param ctx the context that was rejected, null if there was none to install
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String contextRejectedLine(I2PAppContext ctx) {
        return "Second context rejected -> Keeping the context already in force" +
               "\n* Rejected: " + (ctx != null ? ctx.getClass().getName() : "no context");
    }

    /**
     * <p>Pull the default context, WITHOUT creating a new one.
     * Use this in static methods used early in router initialization,
     * where creating a context messes things up.
     *
     * @return context or null
     * @since 0.8.2
     */
    public static I2PAppContext getCurrentContext() {
        return _globalAppContext;
    }

    /**
     * <p>Create a brand new context.
     * WARNING: In almost all cases, you should use getGlobalContext() instead,
     * to avoid creating additional contexts, which may spawn numerous
     * additional resources and threads, and may be the cause of logging
     * problems or hard-to-isolate bugs.
     */
    public I2PAppContext() {
        this(true, null);
    }

    /**
     * <p>Create a brand new context.
     * WARNING: In almost all cases, you should use getGlobalContext() instead,
     * to avoid creating additional contexts, which may spawn numerous
     * additional resources and threads, and may be the cause of logging
     * problems or hard-to-isolate bugs.
     *
     * @param envProps environment properties, may be null
     */
    public I2PAppContext(Properties envProps) {
        this(true, envProps);
    }

    /**
     * <p>Create a brand new context.
     * WARNING: In almost all cases, you should use getGlobalContext() instead,
     * to avoid creating additional contexts, which may spawn numerous
     * additional resources and threads, and may be the cause of logging
     * problems or hard-to-isolate bugs.
     * <p>
     * NOT a public API, for use by RouterContext only, NOT for external use.
     *
     * @param doInit should this context be used as the global one (if necessary)?
     *               Will only apply if there is no global context now.
     *
     * @param envProps environment properties, may be null
     */
    protected I2PAppContext(boolean doInit, Properties envProps) {
        synchronized (I2PAppContext.class) {
            _overrideProps = new I2PProperties();
            if (envProps != null)
                _overrideProps.putAll(envProps);
            _shutdownTasks = new ConcurrentHashSet<>(32);
            _portMapper = new PortMapper(this);
            _appManager = isRouterContext() ? null : new ClientAppManagerImpl(this);

   /*
    * Directories. These are all set at instantiation and will not be changed by
    * subsequent property changes.
    * All properties, if set, should be absolute paths.
    *
    * Name	Property 	Method		Files
    * -----	-------- 	-----		-----
    * Base	i2p.dir.base	getBaseDir()	webapps/, docs/, geoip/, licenses/, ...
    * Lib 	i2p.dir.lib 	getLibDir()	*.jar, libwrapper*.so
    * Temp	i2p.dir.temp	getTempDir()	Temporary files
    * Config	i2p.dir.config	getConfigDir()	*.config, logs/, PrivateKeys/, addressbook/, ...
    *
    * (the following all default to the same as Config, except where noted)
    *
    * PID	i2p.dir.pid	getPIDDir()	run/ - defaults under Router
    * Router	i2p.dir.router	getRouterDir()	netDb/, peerProfiles/, router.config, ...
    * Log	i2p.dir.log	getLogDir()	logs/ - defaults to a logs/ under Router
    * Keys	i2p.dir.keys	getKeyDir()	PrivateKeys/ - defaults to a PrivateKeys/ under Router
    * Identity	i2p.dir.identity	getIdentityDir()	routerId/ - defaults under Router
    * Addressbook	i2p.dir.addressbook	getAddressbookDir()	addressbook/ - defaults under Router
    * Cache	i2p.dir.cache	getCacheDir()	cache/ - defaults under Router
    * Feed	i2p.dir.feed	getFeedDir()	feed/ - defaults under Router
    * HTTP blocklists	i2p.dir.httpblock	getHttpblockDir()	httpblock/ - defaults under Router
    * App	i2p.dir.app	getAppDir()	eepsite/, ...
    *
    * A log filename is a name, not a path: LogManager.setBaseLogfilename()
    * drops the directory a configured value carries and the log dir supplies it.
    * A key, filter, keystore, address book, cache, feed or HTTP blocklist filename
    * is a name the same way - see keyFile(), filterFile(), keystoreFile(),
    * addressbookFile(), cacheFile(), feedFile(), httpblockFile() and identityFile().
    * The router's own identity files are named by the code, not by a config value,
    * and go in the identity directory - see getIdentityDir().
    *
    * Note that we can't control where the wrapper puts its files.
    *
    * The app dir is where all data files should be. Apps should always read and write files here,
    * using a constructor such as:
    *
    * String path = mypath;
    * File f = new File(path);
    * if (!f.isAbsolute())
    * f = new File(_context.geAppDir(), path);
    *
    * and never attempt to access files in the CWD using
    *
    * File f = new File("foo");
    *
    * An app should assume the CWD is not writable.
    *
    * Here in I2PAppContext, all the dirs default to CWD.
    * However these will be different in RouterContext, as Router.java will set
    * the properties in the RouterContext constructor.
    *
    * Apps should never need to access the base dir, which is the location of the base I2P install.
    * However this is provided for the router's use, and for backward compatibility should an app
    * need to look there as well.
    *
    * All dirs except the base and lib are created if they don't exist, but the creation will fail silently.
    * @since 0.7.6
    */

            String s = getProperty(PROP_BASE_DIR, System.getProperty("user.dir"));
            _baseDir = new File(s);

        // config defaults to base
            s = getProperty(PROP_CONFIG_DIR);
            if (s != null) {
                _configDir = new SecureDirectory(s);
                if (!_configDir.exists())
                    _configDir.mkdir();
            } else {
                _configDir = _baseDir;
            }

        // router defaults to config
            s = getProperty(PROP_ROUTER_DIR);
            if (s != null) {
                _routerDir = new SecureDirectory(s);
                if (!_routerDir.exists())
                    _routerDir.mkdir();
            } else {
                _routerDir = _configDir;
            }

        // pid defaults to router directory (as of 0.8.12, was system temp dir previously)
            s = getProperty(PROP_PID_DIR);
            if (s != null) {
                _pidDir = new SecureDirectory(s);
                if (!_pidDir.exists())
                    _pidDir.mkdir();
            } else {
                // the process files go in a run/ directory of their own, so the data
                // directory holds configuration and nothing that describes a process
                _pidDir = new SecureDirectory(_routerDir, RUN_DIR_NAME);
                if (!_pidDir.exists())
                    _pidDir.mkdir();
            }

        // log defaults to a logs/ directory under the router directory
            s = getProperty(PROP_LOG_DIR);
            if (s != null) {
                _logDir = new SecureDirectory(s);
                if (!_logDir.exists())
                    _logDir.mkdir();
            } else {
                _logDir = new SecureDirectory(_routerDir, LOG_DIR_NAME);
                if (!_logDir.exists())
                    _logDir.mkdir();
            }

        // keys defaults to a PrivateKeys/ directory under the router directory
            s = getProperty(PROP_KEYS_DIR);
            if (s != null) {
                _keyDir = new SecureDirectory(s);
                if (!_keyDir.exists())
                    _keyDir.mkdir();
            } else {
                _keyDir = new SecureDirectory(_routerDir, KEYS_DIR_NAME);
                if (!_keyDir.exists())
                    _keyDir.mkdir();
            }

        // destination keys go in a destinations/ directory under the key directory
            _destinationsDir = new SecureDirectory(_keyDir, DESTINATIONS_DIR_NAME);
            if (!_destinationsDir.exists())
                _destinationsDir.mkdir();

            s = getProperty(PROP_APP_DIR);
            if (s != null) {
                _appDir = new SecureDirectory(s);
                if (!_appDir.exists())
                    _appDir.mkdir();
            } else {
                _appDir = _routerDir;
            }

            s = getProperty(PROP_LIB_DIR);
            if (s != null) {
                _libDir = new File(s);
            } else {
                _libDir = new File(_baseDir, "lib");
            }
            String isPortableStr = System.getProperty(PROP_PORTABLE_MODE);
            boolean isPortable = Boolean.parseBoolean(isPortableStr);
            if (isPortable) {
            // In portable we like debug information :)
                System.err.println("Base directory:   " + _baseDir.getAbsolutePath());
                System.err.println("Lib directory:    " + _libDir.getAbsolutePath());
                System.err.println("Config directory: " + _configDir.getAbsolutePath());
                System.err.println("Router directory: " + _routerDir.getAbsolutePath());
                System.err.println("App directory:    " + _appDir.getAbsolutePath());
                System.err.println("Log directory:    " + _logDir.getAbsolutePath());
                System.err.println("PID directory:    " + _pidDir.getAbsolutePath());
                System.err.println("Temp directory:   " + getTempDir().getAbsolutePath());
            }

            if (doInit) {
            // Bad practice, sets a static field to this in constructor.
            // doInit will be false when instantiated via Router.
                setGlobalContext(this);
            }
        } // synch
    }

    /**
     * <p>This is the installation dir, often referred to as $I2P.
     * Applications should consider this directory read-only and never
     * attempt to write to it.
     * It may actually be read-only on a multi-user installation.
     * The config files in this directory are templates for user
     * installations and should not be accessed by applications.
     * The only thing that may be useful in here is the lib/ dir
     * containing the .jars.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getBaseDir() { return _baseDir; }

    /**
     * <p>The base dir for config files.
     * Applications may use this to access router configuration files if necessary.
     * Usually ~/.i2p on Linux and %APPDIR%\I2P on Windows.
     * In installations originally installed with 0.7.5 or earlier, and in
     * "portable" installations, this will be the same as the base dir.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getConfigDir() { return _configDir; }

    /**
     * <p>Where the router keeps its files.
     * Applications should not use this.
     * The same as the config dir for now.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getRouterDir() { return _routerDir; }

    /**
     * <p>Where the process files go - the wrapper's pid and status files and
     * {@code router.ping}. Applications should not use this.
     * A {@code run/} directory under the router directory as of 0.9.72; the router
     * directory before that, and the system temp dir before 0.8.12, which was a
     * problem for multi-user installations.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getPIDDir() { return _pidDir; }

    /**
     * <p>Where the router keeps its log directory - a directory of its own, not the
     * data directory. A log filename is a name in this directory, not a path.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getLogDir() { return _logDir; }

    /**
     * <p>Where the private key files live - the tunnel and client destinations'
     * <code>.dat</code> files, the router's mirrored keys, and the backups of
     * both. A key file named by a config value is a name in this directory, not a
     * path.
     *
     * @return the key directory, created if it did not exist
     * @since 0.9.72+
     */
    public File getKeyDir() { return _keyDir; }

    /**
     * <p>Where the key file of each destination this router runs lives - a
     * {@link #DESTINATIONS_DIR_NAME} directory under the key directory. The router's
     * own key file is the exception: it stays in the router directory, where it is
     * read before this directory exists.
     *
     * @return the destination key directory, created if it did not exist
     * @since 0.9.72+
     */
    public File getDestinationsDir() { return _destinationsDir; }

    /**
     * <p>The private key file a config value names. A value is a name in the
     * destination key directory, not a path, so this context's key directory decides
     * where it lives. An install that still has the file where it used to sit -
     * loose in the data directory, or in the key directory itself, from before the
     * destination directory existed - keeps using it, so a name resolves in the
     * destination directory first, then in the key directory, then in the data
     * directory, and only where the file actually is. A value that is an absolute
     * path is used as given, which is how a key file kept outside the data directory
     * altogether stays put.
     *
     * @param name name in the destination key directory, or an absolute path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File keyFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        if (rv.isAbsolute())
            return rv;
        File cur = new File(_destinationsDir, name);
        if (cur.exists())
            return cur;
        File keys = new File(_keyDir, name);
        if (keys.exists())
            return keys;
        File data = new File(_configDir, name);
        return data.exists() ? data : cur;
    }

    /**
     * <p>The filter directory the tunnel access filters live in: a
     * {@link #FILTER_DIR_NAME} directory under the log directory, created on first
     * call. Only a router running filtered server tunnels needs it, so it is not
     * created at construction.
     *
     * @return the filter directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getFilterDir() {
        File dir = _filterDir;
        if (dir == null) {
            dir = new SecureDirectory(_logDir, FILTER_DIR_NAME);
            if (!dir.exists())
                dir.mkdirs();
            _filterDir = dir;
        }
        return dir;
    }

    /**
     * <p>The filter file a tunnel config or a definition line names. A name with no
     * path data in it is a file in the filter directory, so a recorder writing to
     * <code>visitors.txt</code> writes to <code>logs/filter/visitors.txt</code>. An
     * install that still has the file in the <code>filter</code> directory beside
     * the data directory keeps using it, so a name resolves in the filter directory
     * first and in the old one only where the file actually is. A value with path
     * data in it is used as given, which is how a filter file kept somewhere else
     * stays where its owner put it.
     *
     * @param name name in the filter directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File filterFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        if (rv.isAbsolute())
            return rv;
        File cur = new File(getFilterDir(), name);
        if (cur.exists())
            return cur;
        File old = new File(_configDir, FILTER_DIR_NAME + File.separator + name);
        return old.exists() ? old : cur;
    }

    /**
     * <p>The directory the Java keystores live in: a {@link #KEYSTORE_DIR_NAME}
     * directory under the key directory, created on first call. Only a router with
     * an HTTPS console, a certificate-authenticating tunnel or a family needs it, so
     * it is not created at construction.
     *
     * @return the keystore directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getKeystoreDir() {
        File dir = _keystoreDir;
        if (dir == null) {
            dir = new SecureDirectory(_keyDir, KEYSTORE_DIR_NAME);
            if (!dir.exists())
                dir.mkdirs();
            _keystoreDir = dir;
        }
        return dir;
    }

    /**
     * <p>The keystore a config value names. A name with no path data in it is a file in
     * the keystore directory under the key directory; an install that still has it in
     * the <code>keystore</code> directory beside the data directory keeps using it
     * there, so a name resolves in the keystore directory first and in the old one
     * only where the file actually is. A value with path data in it is used as given,
     * which is how a keystore kept on another volume stays where its owner put it.
     *
     * @param name name in the keystore directory, or a path, may be null
     * @return the keystore to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File keystoreFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        if (rv.isAbsolute())
            return rv;
        File cur = new File(getKeystoreDir(), name);
        if (cur.exists())
            return cur;
        File old = new File(_configDir, KEYSTORE_DIR_NAME + File.separator + name);
        return old.exists() ? old : cur;
    }

    /**
     * <p>The directory the addressbook's files live in: an {@link #ADDRESSBOOK_DIR_NAME}
     * directory under the router directory, created on first call. Only a router
     * running the addressbook app needs it, so it is not created at construction.
     *
     * @return the addressbook directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getAddressbookDir() {
        File dir = _addressbookDir;
        if (dir == null) {
            dir = dirProperty(PROP_ADDRESSBOOK_DIR, ADDRESSBOOK_DIR_NAME);
            _addressbookDir = dir;
        }
        return dir;
    }

    /**
     * <p>The directory one of the directory properties names, or a directory of the
     * given name under the router directory when nothing is configured, created if it
     * did not exist. Used by the directories nothing needs until something asks for
     * them; the key and log directories are chosen at construction instead, because
     * the router reads them before anything else runs.
     *
     * @param prop the config property naming the directory, may be unset
     * @param name the directory's name under the router directory, if unset
     * @return the directory, created if it could be created
     */
    private File dirProperty(String prop, String name) {
        String s = getProperty(prop);
        File dir = s != null ? new SecureDirectory(s) : new SecureDirectory(_routerDir, name);
        if (!dir.exists())
            dir.mkdir();
        return dir;
    }

    /**
     * <p>The addressbook file a config value names - the addressbook database or one of
     * the address books. A name with no path data in it is a file in the addressbook
     * directory; an install that still has it loose in the data directory keeps
     * using it there, so a name resolves in the addressbook directory first and in
     * the data directory only where the file actually is. A value with path data in
     * it is used as given, which is how a book kept outside the data directory stays
     * where its owner put it - the published book in the eepsite docroot, for
     * example.
     *
     * @param name name in the addressbook directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File addressbookFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        if (rv.isAbsolute())
            return rv;
        File cur = new File(getAddressbookDir(), name);
        if (cur.exists())
            return cur;
        File old = new File(_configDir, name);
        return old.exists() ? old : cur;
    }

    /**
     * <p>The directory the router's regenerable caches live in: a
     * {@link #CACHE_DIR_NAME} directory under the router directory, created on first
     * call. Nothing outside it reads these files, and losing them costs work, not
     * state, so it is not created at construction.
     *
     * @return the cache directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getCacheDir() {
        File dir = _cacheDir;
        if (dir == null) {
            dir = dirProperty(PROP_CACHE_DIR, CACHE_DIR_NAME);
            _cacheDir = dir;
        }
        return dir;
    }

    /**
     * <p>The cache file the code names. A name with no path data in it is a file in the
     * cache directory; an install that still has it loose in the data directory
     * keeps using it there, so a name resolves in the cache directory first and in
     * the data directory only where the file actually is. A value with path data in
     * it is used as given.
     *
     * @param name name in the cache directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File cacheFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        if (rv.isAbsolute())
            return rv;
        File cur = new File(getCacheDir(), name);
        if (cur.exists())
            return cur;
        File old = new File(_configDir, name);
        return old.exists() ? old : cur;
    }

    /**
     * <p>The directory the console's news fetcher leaves its results in: a
     * {@link #FEED_DIR_NAME} directory under the router directory, created on first
     * call. A router that never fetches news has no use for it, so it is not created
     * at construction.
     *
     * @return the feed directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getFeedDir() {
        File dir = _feedDir;
        if (dir == null) {
            dir = dirProperty(PROP_FEED_DIR, FEED_DIR_NAME);
            _feedDir = dir;
        }
        return dir;
    }

    /**
     * <p>The feed file the code names, in the feed directory. A name with path data in
     * it is used as given.
     *
     * @param name name in the feed directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File feedFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        return rv.isAbsolute() ? rv : new File(getFeedDir(), name);
    }

    /**
     * <p>The directory the HTTP server tunnels' blocklists live in: a
     * {@link #HTTPBLOCK_DIR_NAME} directory under the router directory, created on
     * first call. A router running no HTTP server tunnel has no use for it, so it is
     * not created at construction.
     *
     * @return the blocklist directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getHttpblockDir() {
        File dir = _httpblockDir;
        if (dir == null) {
            dir = dirProperty(PROP_HTTPBLOCK_DIR, HTTPBLOCK_DIR_NAME);
            _httpblockDir = dir;
        }
        return dir;
    }

    /**
     * <p>The HTTP blocklist file the code names, in the blocklist directory. A name with
     * path data in it is used as given, so an operator who keeps the patterns
     * somewhere else - under version control, say - points at that file.
     *
     * @param name name in the blocklist directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File httpblockFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        return rv.isAbsolute() ? rv : new File(getHttpblockDir(), name);
    }

    /**
     * <p>The directory the router's own identity lives in: an {@link #IDENTITY_DIR_NAME}
     * directory under the router directory, created on first call. The two files in it
     * are the whole identity - the key file holding the router's private keys and the
     * published router info built from them - so copying the directory moves the
     * router's identity to another installation, and removing it gives this one a new
     * identity on the next start.
     *
     * @return the identity directory, which may not exist if it could not be created
     * @since 0.9.72+
     */
    public File getIdentityDir() {
        File dir = _identityDir;
        if (dir == null) {
            dir = dirProperty(PROP_IDENTITY_DIR, IDENTITY_DIR_NAME);
            _identityDir = dir;
        }
        return dir;
    }

    /**
     * <p>One of the router's identity files, in the identity directory. A name with path
     * data in it is used as given, so an installation that keeps its identity
     * somewhere else - on a mount only the router can reach - points at those files.
     *
     * @param name name in the identity directory, or a path, may be null
     * @return the file to read or write, or null if there is no name
     * @since 0.9.72+
     */
    public File identityFile(String name) {
        if (name == null)
            return null;
        name = name.trim();
        if (name.isEmpty())
            return null;
        File rv = new File(name);
        return rv.isAbsolute() ? rv : new File(getIdentityDir(), name);
    }

    /**
     * <p>Where applications may store data.
     * The same as the config dir for now, but may change in the future.
     * Apps should be careful not to overwrite router files.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public File getAppDir() { return _appDir; }

    /**
     * <p>Where anybody may store temporary data.
     * This is a directory created in the system temp dir on the
     * first call in this context, and is deleted on JVM exit.
     * Applications should create their own directory inside this directory
     * to avoid collisions with other apps.
     *
     * @return dir constant for the life of the context
     * @since 0.7.6
     */
    public final File getTempDir() {
        // fixme don't synchronize every time
        synchronized (_lock1) {
            if (_tmpDir == null) {
                // Clean up stale temp directories from previous sessions
                cleanupStaleTempDirs();

                String d = getProperty(PROP_TEMP_DIR, System.getProperty("java.io.tmpdir"));
                // our random() probably isn't warmed up yet
                byte[] rand = new byte[6];
                _tmpDirRand.nextBytes(rand);
                String f = TEMP_PREFIX + Base64.encode(rand) + TEMP_SUFFIX;
                _tmpDir = new SecureDirectory(d, f);
                if (_tmpDir.exists()) {
                    // good or bad ? loop and try again?
                } else if (_tmpDir.mkdir()) {
                    _tmpDir.deleteOnExit();
                    if (!SystemVersion.isWindows() && !SystemVersion.isMac() && !SystemVersion.isAndroid())
                        new TempDirScanner(this);
                } else {
                    System.err.println("Could not create temp dir " + _tmpDir.getAbsolutePath() +
                                       " -> Trying the router dir");
                    _tmpDir = new SecureDirectory(_routerDir, "tmp");
                    _tmpDir.mkdirs();
                    if (!_tmpDir.exists())
                        System.err.println("Could not create temp dir " +
                                           _tmpDir.getAbsolutePath());
                }
            }
            return _tmpDir;
        }
    }

    /**
     * <p>This is the library dir, which is usually $I2P/lib.
     * It contains all the jars (i.e. the classpath).
     * Most applications will not need this, and must treat this directory as read-only.
     *
     * @return dir constant for the life of the context
     * @since 0.9.52
     */
    public File getLibDir() { return _libDir; }

    /** <p>Don't rely on deleteOnExit(). */
    public void deleteTempDir() {
        synchronized (_lock1) {
            if (_tmpDir != null) {
                FileUtil.rmdir(_tmpDir, false);
                _tmpDir = null;
            }
        }
    }

    /**
     * <p>Delete the scratch directories left behind by earlier sessions, and only
     * those that are ours and no longer in use. The parent is the system temp
     * dir by default, which every local user may write to, so an entry that
     * merely looks like one of ours is not enough to delete it.
     */
    private void cleanupStaleTempDirs() {
        String tempParent = getProperty(PROP_TEMP_DIR, System.getProperty("java.io.tmpdir"));
        File parentDir = new File(tempParent);
        if (!parentDir.exists() || !parentDir.isDirectory()) {
            return;
        }

        // The same clock the keep-alive scanner stamps files with, so the two
        // agree on what "untouched" means.
        long cutoff = System.currentTimeMillis() - STALE_TEMP_AGE;
        File[] files = parentDir.listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if (!name.startsWith(TEMP_PREFIX) || !name.endsWith(TEMP_SUFFIX)) {
                    continue;
                }
                try {
                    if (isStaleOwnTempDir(file, _configDir, cutoff)) {
                        FileUtil.rmdir(file, false);
                    }
                } catch (Exception e) {
                    // Ignore cleanup errors, just continue
                }
            }
        }
    }

    /**
     * <p>Is this entry ours to delete? It has to be a real directory and not a
     * link - a link somebody else made in a world-writable parent can point at
     * our own config dir, and deleting "what is underneath" would empty it; it
     * has to have been created by the same user that owns our config dir, since
     * anybody else's entry is not ours to remove; and nothing inside it may have
     * been modified since the cutoff, because another JVM running on this host
     * re-touches everything in its own scratch directory every
     * {@link TempDirScanner#KEEPALIVE_INTERVAL}, whether or not it is the one
     * that created it.
     * <p>
     * Anything this method cannot find out - an owner it cannot read, a
     * filesystem without ownership - counts as not ours, so the cleanup does
     * nothing rather than delete something it cannot account for.
     *
     * @param dir the entry found in the temp parent
     * @param ours a path we created, our config directory, to compare owners with
     * @param cutoff an entry modified at or after this time is still in use
     * @return true if the directory may be deleted
     * @since 0.9.72+
     */
    static boolean isStaleOwnTempDir(File dir, File ours, long cutoff) {
        try {
            if (Files.isSymbolicLink(dir.toPath())) {return false;}
            if (!dir.isDirectory()) {return false;}
            UserPrincipal us = Files.getOwner(ours.toPath(), LinkOption.NOFOLLOW_LINKS);
            UserPrincipal them = Files.getOwner(dir.toPath(), LinkOption.NOFOLLOW_LINKS);
            return us.equals(them) && isUnmodifiedSince(dir, cutoff);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * <p>Has nothing inside this directory been modified at or after the cutoff?
     * A link's own time is read through the link, which can only ever make the
     * directory look younger and in use; the link is not followed for the
     * recursion, so a directory on the other side of it is not searched.
     *
     * @param dir the directory to check
     * @param cutoff an entry modified at or after this time counts as in use
     * @return true if every entry inside is older than the cutoff
     * @since 0.9.72+
     */
    @SuppressWarnings("PMD.AvoidInfiniteRecursion")
    static boolean isUnmodifiedSince(File dir, long cutoff) {
        if (dir.lastModified() >= cutoff) {return false;}
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                if (kid.lastModified() >= cutoff) {return false;}
                if (!Files.isSymbolicLink(kid.toPath()) && kid.isDirectory() &&
                    !isUnmodifiedSince(kid, cutoff)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * <p>Access the configuration attributes of this context, using properties
     * provided during the context construction, or falling back on
     * System.getProperty if no properties were provided during construction
     * (or the specified prop wasn't included).
     *
     * @param propName the property name
     * @return the property value, or null
     */
    public String getProperty(String propName) {
        if (_overrideProps != null) {
            String rv = _overrideProps.getProperty(propName);
            if (rv != null)
                return rv;
        }
        return System.getProperty(propName);
    }

    /**
     * <p>Access the configuration attributes of this context, using properties
     * provided during the context construction, or falling back on
     * System.getProperty if no properties were provided during construction
     * (or the specified prop wasn't included).
     *
     * @param propName the property name
     * @param defaultValue the default value
     * @return the property value, or the default
     */
    public String getProperty(String propName, String defaultValue) {
        if (_overrideProps != null) {
            if (_overrideProps.containsKey(propName))
                return _overrideProps.getProperty(propName, defaultValue);
        }
        return System.getProperty(propName, defaultValue);
    }

    /**
     * <p>Return an int with an int default.
     *
     * @param propName the property name
     * @param defaultVal the default value
     * @return the property value, or the default
     */
    public int getProperty(String propName, int defaultVal) {
        String val = null;
        if (_overrideProps != null) {
            val = _overrideProps.getProperty(propName);
            if (val == null)
                val = System.getProperty(propName);
        }
        int ival = defaultVal;
        if (val != null) {
            try {
                ival = Integer.parseInt(val);
            } catch (NumberFormatException nfe) {
                // invalid integer, use default
            }
        }
        return ival;
    }

    /**
     * <p>Return a long with a long default.
     *
     * @param propName the property name
     * @param defaultVal the default value
     * @return the property value, or the default
     * @since 0.9.4
     */
    public long getProperty(String propName, long defaultVal) {
        String val = null;
        if (_overrideProps != null) {
            val = _overrideProps.getProperty(propName);
            if (val == null)
                val = System.getProperty(propName);
        }
        long rv = defaultVal;
        if (val != null) {
            try {
                rv = Long.parseLong(val);
            } catch (NumberFormatException nfe) {
                // invalid long, use default
            }
        }
        return rv;
    }

    /**
     * <p>Return a float with a float default.
     *
     * @param propName the property name
     * @param defaultVal the default value
     * @return the property value, or the default
     * @since 0.9.58+
     */
    public final float getProperty(String propName, float defaultVal) {
        String val = null;
        if (_overrideProps != null) {
            val = _overrideProps.getProperty(propName);
            if (val == null)
                val = System.getProperty(propName);
        }
        float rv = defaultVal;
        if (val != null) {
            try {
                rv = Float.parseFloat(val);
            } catch (NumberFormatException nfe) {
                // invalid float, use default
            }
        }
        return rv;
    }

    /**
     * <p>Return a boolean with a boolean default.
     *
     * @param propName the property name
     * @param defaultVal the default value
     * @return the property value, or the default
     * @since 0.7.12
     */
    public final boolean getProperty(String propName, boolean defaultVal) {
        String val = getProperty(propName);
        if (val == null)
            return defaultVal;
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Default false.
     *
     * @param propName the property name
     * @return the boolean property
     * @since 0.7.12
     */
    public boolean getBooleanProperty(String propName) {
        return Boolean.parseBoolean(getProperty(propName));
    }

    /**
     * <p>Boolean property, defaulting to true if not set.
     *
     * @param propName the property name
     * @return the boolean property default true
     * @since 0.7.12
     */
    public boolean getBooleanPropertyDefaultTrue(String propName) {
        return getProperty(propName, true);
    }

    /**
     * <p>Access the configuration attributes of this context, listing the properties
     * provided during the context construction, as well as the ones included in
     * System.getProperties.
     * <p>
     * WARNING - not overridden in RouterContext, doesn't contain router config settings,
     * use {@link #getProperties()} instead.
     *
     * @return set of Strings containing the names of defined system properties
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public Set<String> getPropertyNames() {
        return new HashSet<>(getProperties().stringPropertyNames());
    }

    /**
     * <p>Access the configuration attributes of this context, listing the properties
     * provided during the context construction, as well as the ones included in
     * System.getProperties.
     *
     * @return new Properties with system and context properties
     * @since 0.8.4
     */
    public Properties getProperties() {
        if (_mergedProps == null) {
            synchronized (this) {
                if (_mergedProps == null) {
                    _mergedProps = new Properties();
                    _mergedProps.putAll(System.getProperties());
                    _mergedProps.putAll(_overrideProps);
                }
            }
        }
        return new Properties(_mergedProps);
    }

    /**
     * <p>Add a callback, which will fire upon changes in the property
     * given in the specific callback.
     * <p>
     * This is an intentional no-op in a plain I2PAppContext: its properties are
     * only populated in the constructor, so there is nothing to notify. A
     * subclass that allows properties to change at runtime overrides this to
     * register the callback with its I2PProperties - see
     * {@link net.i2p.router.RouterContext#addPropertyCallback}. Callers that depend on
     * property-change notifications must therefore only do so in such a
     * context.
     *
     * @param callback The implementation of the callback.
     */
    public void addPropertyCallback(I2PPropertyCallback callback) {
        // no property changes possible in a base context
    }
    /**
     * <p>The statistics component with which we can track various events
     * over time.
     *
     * @return the stat manager
     */
    public StatManager statManager() {
        if (!_statManagerInitialized)
            initializeStatManager();
        return _statManager;
    }

    /** <p>Creates the stat manager from the config. */
    private void initializeStatManager() {
        synchronized (_lock2) {
            if (_statManager == null)
                _statManager = new StatManager(this);
            _statManagerInitialized = true;
        }
    }

    /**
     * <p>The session key manager which coordinates the sessionKey / sessionTag
     * data.  This component allows transparent operation of the
     * ElGamal/AES+SessionTag algorithm, and contains all of the session tags
     * for one particular application.
     * <p>
     * This is deprecated for client use, it should be used only by the router
     * as its own key manager. Not that clients are doing end-to-end crypto anyway.
     * <p>
     * For client crypto within the router,
     * use {@link net.i2p.router.RouterContext#clientManager}{@code getClientSessionKeyManager(}dest)
     * <p>
     * As of 0.9.15, this returns a dummy SessionKeyManager in I2PAppContext.
     * The dummy SKM does NOT handle session tags.
     * Overridden in RouterContext to return the full TransientSessionKeyManager.
     *
     * @return the session key manager
     */
    public SessionKeyManager sessionKeyManager() {
        if (!_sessionKeyManagerInitialized)
            initializeSessionKeyManager();
        return _sessionKeyManager;
    }

    /**
     * <p>Initialize the session key manager.
     */
    protected void initializeSessionKeyManager() {
        synchronized (_lock3) {
            if (_sessionKeyManager == null)
                //_sessionKeyManager = new PersistentSessionKeyManager(this);
                _sessionKeyManager = new SessionKeyManager(this);
            _sessionKeyManagerInitialized = true;
        }
    }

    /**
     * <p>Pull up the naming service used in this context.  The naming service itself
     * works by querying the context's properties, so those props should be
     * specified to customize the naming service exposed.
     *
     * @return the naming service
     */
    public NamingService namingService() {
        if (!_namingServiceInitialized)
            initializeNamingService();
        return _namingService;
    }

    /** <p>Creates the naming service from the config. */
    private void initializeNamingService() {
        synchronized (_lock4) {
            if (_namingService == null) {
                _namingService = NamingService.createInstance(this);
            }
            _namingServiceInitialized = true;
        }
    }

    /**
     * <p>This is the ElGamal engine used within this context.  While it doesn't
     * really have anything substantial that is context specific (the algorithm
     * just does the algorithm), it does transparently use the context for logging
     * its performance and activity.  In addition, the engine can be swapped with
     * the context's properties (though only someone really crazy should mess with
     * it ;).
     *
     * @return the ElGamal engine
     */
    public ElGamalEngine elGamalEngine() {
        if (!_elGamalEngineInitialized)
            initializeElGamalEngine();
        return _elGamalEngine;
    }

    /** <p>Creates the ElGamal engine. */
    private void initializeElGamalEngine() {
        synchronized (_lock5) {
            if (_elGamalEngine == null)
                _elGamalEngine = new ElGamalEngine(this);
            _elGamalEngineInitialized = true;
        }
    }

    /**
     * <p>Ok, I'll admit it, there is no good reason for having a context specific AES engine.
     * We don't really keep stats on it, since its just too fast to matter.
     * Though for the crazy people out there, we do expose a way to disable it.
     *
     * @return the AES engine
     */
    public AESEngine aes() {
        if (!_AESEngineInitialized) {initializeAESEngine();}
        return _AESEngine;
    }

    /** <p>Creates the AES engine. */
    private void initializeAESEngine() {
        synchronized (_lock7) {
            if (_AESEngine == null) {_AESEngine = new CryptixAESEngine(this);}
            _AESEngineInitialized = true;
        }
    }

    /**
     * <p>Query the log manager for this context, which may in turn have its own
     * set of configuration settings (loaded from the context's properties).
     * Each context's logManager keeps its own isolated set of Log instances with
     * their own log levels, output locations, and rotation configuration.
     *
     * @return the log manager
     */
    public LogManager logManager() {
        if (!_logManagerInitialized)
            initializeLogManager();
        return _logManager;
    }

    /** <p>Creates the log manager from the config. */
    private void initializeLogManager() {
        synchronized (_lock8) {
            if (_logManager == null)
                _logManager = new LogManager(this);
            _logManagerInitialized = true;
        }
    }

    /**
     * <p>Overwrites the LogManager instance to be used by the router.
     * This should only be called after the Router is instantiated but
     * before it is started.  Calling this at any other time can have
     * unpredictable side effects.
     *
     * @param logManager the LogManager instance to use
     * @since 0.9.41
     */
    public void setLogManager(LogManager logManager) {
        synchronized (_lock8) {
            _logManager = logManager;
            _logManagerInitialized = true;
        }
    }

    /**
     * <p>Un-deprecated in 0.9.38.
     *
     * @return the HMAC256 generator
     */
    public HMAC256Generator hmac256() {
        if (!_hmac256Initialized)
            initializeHMAC256();
        return _hmac256;
    }

    /**
     * <p>Deprecated, used only by syndie.
     *
     * @deprecated used only by syndie
     */
    @Deprecated
    private void initializeHMAC256() {
        synchronized (_lock10) {
            if (_hmac256 == null) {
                _hmac256 = new HMAC256Generator(this);
            }
            _hmac256Initialized = true;
        }
    }

    /**
     * <p>Our SHA256 instance (see the hmac discussion for why its context specific).
     *
     * @return the SHA256 generator
     */
    public SHA256Generator sha() {
        if (!_shaInitialized)
            initializeSHA();
        return _sha;
    }

    /** <p>Creates the SHA-256 generator. */
    private void initializeSHA() {
        synchronized (_lock11) {
            if (_sha == null)
                _sha= new SHA256Generator(this);
            _shaInitialized = true;
        }
    }

    /**
     * <p>Our DSA engine (see HMAC and SHA above).
     *
     * @return the DSA engine
     */
    public DSAEngine dsa() {
        if (!_dsaInitialized)
            initializeDSA();
        return _dsa;
    }

    /** <p>Creates the DSA engine. */
    private void initializeDSA() {
        synchronized (_lock12) {
            if (_dsa == null)
                _dsa = new DSAEngine(this);
            _dsaInitialized = true;
        }
    }

    /**
     * <p>Component to generate ElGamal, DSA, and Session keys.  For why it is in
     * the appContext, see the DSA, HMAC, and SHA comments above.
     *
     * @return the key generator
     */
    public KeyGenerator keyGenerator() {
        if (!_keyGeneratorInitialized)
            initializeKeyGenerator();
        return _keyGenerator;
    }

    /** <p>Creates the key generator. */
    private void initializeKeyGenerator() {
        synchronized (_lock13) {
            if (_keyGenerator == null)
                _keyGenerator = new KeyGenerator(this);
            _keyGeneratorInitialized = true;
        }
    }

    /**
     * <p>The context's synchronized clock, which is kept context specific only to
     * enable simulators to play with clock skew among different instances.
     *
     * @return the context's Clock, initialized on the first call and shared by every caller
     */
    public Clock clock() {
        if (!_clockInitialized)
            initializeClock();
        return _clock;
    }

    /**
     * <p>Initialize the clock.
     */
    protected void initializeClock() { // overridden in RouterContext
        synchronized (_lock14) {
            if (_clock == null)
                _clock = new Clock(this);
            _clockInitialized = true;
        }
    }

    /**
     * <p>Determine how much do we want to mess with the keys to turn them
     * into something we can route.  This is context specific because we
     * may want to test out how things react when peers don't agree on
     * how to skew.
     * <p>
     * As of 0.9.16, returns null in I2PAppContext.
     * You must be in RouterContext to get a generator.
     *
     * @return null always
     */
    public RoutingKeyGenerator routingKeyGenerator() {
        return null;
    }

    /**
     * <p>Basic hash map.
     *
     * @return the key ring
     */
    public KeyRing keyRing() {
        if (!_keyRingInitialized)
            initializeKeyRing();
        return _keyRing;
    }

    /**
     * <p>Initialize the key ring.
     */
    protected void initializeKeyRing() {
        synchronized (_lock16) {
            if (_keyRing == null)
                _keyRing = new KeyRing();
            _keyRingInitialized = true;
        }
    }

    /**
     * <p>The random source for this context, created on first use.
     * <p>
     * The first caller initializes it, holding a lock so that concurrent
     * callers share one instance; every later caller gets that same object.
     * The instance is a FortunaRandomSource, seeded from /dev/urandom and
     * ./prngseed.rnd, so the first call may block while it gathers entropy.
     *
     * @return the random source, non-null
     */
    public RandomSource random() {
        if (!_randomInitialized)
            initializeRandom();
        return _random;
    }

    /** <p>Creates the secure random source. */
    private void initializeRandom() {
        synchronized (_lock17) {
            if (_random == null)
                _random = new FortunaRandomSource(this);
            _randomInitialized = true;
        }
    }

    /**
     * <p>WARNING - Shutdown tasks are not executed in an I2PAppContext.
     * You must be in a RouterContext for the tasks to be executed
     * at shutdown.
     * This method moved from Router in 0.7.1 so that clients
     * may use it without depending on {@code router.jar}.
     *
     * @param task the Runnable to invoke during shutdown
     * @since 0.7.1
     */
    public void addShutdownTask(Runnable task) {
        _shutdownTasks.add(task);
    }

    /**
     * <p>Remove a shutdown task.
     *
     * @param task the previously added Runnable to drop from the shutdown set
     * @since 0.9.53
     */
    public void removeShutdownTask(Runnable task) {
        _shutdownTasks.remove(task);
    }

    /**
     * <p>List of shutdown tasks.
     *
     * @return an unmodifiable Set of shutdown tasks
     * @since 0.7.1
     */
    public Set<Runnable> getShutdownTasks() {
        return Collections.unmodifiableSet(_shutdownTasks);
    }

    /**
     * <p>Use this instead of context instanceof RouterContext.
     *
     * @return false always in I2PAppContext
     * @since 0.7.9
     */
    public boolean isRouterContext() {
        return false;
    }

    /**
     * <p>Use this to connect to the router in the same JVM.
     *
     * @return always null in I2PAppContext, the client manager if in RouterContext
     * @since 0.8.3
     */
    public InternalClientManager internalClientManager() {
        return null;
    }

    /**
     * <p>Is the wrapper present?
     *
     * @return true if the wrapper is present
     * @since 0.8.8
     */
    public boolean hasWrapper() {
        return SystemVersion.hasWrapper();
    }

    /**
     * <p>Basic mapping from service names to ports.
     *
     * @return the port mapper
     * @since 0.8.12
     */
    public PortMapper portMapper() {
        return _portMapper;
    }

    /**
     * <p>Use instead of {@link net.i2p.util.SimpleTimer2#getInstance}.
     *
     * @return the SimpleTimer2 instance
     */
    public SimpleTimer2 simpleTimer2() {
        if (!_simpleTimer2Initialized)
            initializeSimpleTimer2();
        return _simpleTimer2;
    }

    /** <p>Creates the shared timer. */
    private void initializeSimpleTimer2() {
        synchronized (_lock20) {
            if (_simpleTimer2 == null)
                _simpleTimer2 = new SimpleTimer2(this);
            _simpleTimer2Initialized = true;
        }
    }

    /**
     * <p>The ClientAppManager for this context, non-null in a standalone context
     * and null in a router context. RouterContext overrides this to return the
     * RouterAppManager.
     *
     * @return the app manager, null in a router context
     * @since 0.9.11, in RouterContext since 0.9.4
     */
    public ClientAppManager clientAppManager() {
        return _appManager;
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
     * @return 0 always in app context
     * @since 0.9.47
     */
    public long getEstimatedDowntime() {
        return 0L;
    }
}
