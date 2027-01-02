package org.klomp.snark;

import java.io.File;
import java.io.FileFilter;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.io.Serializable;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.text.Collator;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.app.NavService;
import net.i2p.app.NotificationService;
import net.i2p.client.I2PClient;
import net.i2p.client.streaming.I2PSocketManager.DisconnectListener;
import net.i2p.crypto.SHA1Hash;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.update.*;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Escapes;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;
import net.i2p.util.UIMessages;
import org.klomp.snark.comments.Comment;
import org.klomp.snark.comments.CommentSet;
import org.klomp.snark.dht.DHT;
import org.klomp.snark.dht.KRPC;

/**
 * <p>Central manager for multiple torrent downloads and the I2PSnark application.
 *
 * <p>This class is the core controller that manages:
 *
 * <ul>
 * <li>Multiple torrent instances (Snarks) and their lifecycle
 * <li>Configuration management and persistence
 * <li>Peer coordination and bandwidth management
 * <li>Tracker communication and DHT integration
 * <li>Web interface and user interaction
 * <li>Torrent file monitoring and auto-loading
 * <li>Magnet link handling
 * <li>Comments and metadata management
 * </ul>
 *
 * <p>As a ClientApp, it integrates with the I2P router application framework and can be started,
 * stopped, and monitored through the standard I2P interfaces.
 */
public class SnarkManager implements CompleteListener, ClientApp, DisconnectListener {

    /**
     * <p>Map of (canonical) filename of the .torrent file to Snark instance. This is a CHM so
     * {@link #listTorrentFiles()} need not be synced, but all adds, deletes, and the DirMonitor should sync
     * on it.
     */
    private final Map<String, Snark> _snarks;

    /** <p>Snarks by info hash; synchronize on _snarks. */
    private final Map<SHA1Hash, Snark> _infoHashToSnark;
    /** <p>Snarks by filtered base name; synchronize on _snarks. */
    private final Map<String, Snark> _filteredBaseNameToSnark;

    /** <p>Prevents DirMonitor from deleting torrents that don't have a torrent file yet. */
    private final Set<String> _magnets;

    /** <p>Lock keeping concurrent snark adds from duplicating work. */
    private final Object _addSnarkLock;
    /** <p>File holding the global snark config. */
    private File _configFile;
    /** <p>Directory holding the per-torrent config files. */
    private File _configDir;
    /** <p>File holding the global metadata. */
    private File _metadataFile;
    /** <p>The loaded global metadata. */
    private Properties _metadata;
    /** <p>When the metadata file was last written, 0 before the first write. */
    private long _metadataWritten;
    /** <p>True while a metadata change is waiting for the queued write. */
    private boolean _metadataDirty;
    /** <p>The queued write of the metadata file, null when none is pending. */
    private volatile ScheduledFuture<?> _metadataSave;

    /** <p>One lock for all config, files for simplicity. */
    private final Object _configLock = new Object();

    /** <p>The loaded global config. */
    private Properties _config;
    /**
     * <p>What we remember about the BEP 15 (udp) support of the trackers we
     * announce to over http, with the probe that finds it out. Null until the
     * config is loaded.
     */
    private TrackerProbe _trackerProbe;
    /** <p>The application context. */
    private final I2PAppContext _context;
    /** <p>Webapp context path used in links. */
    private final String _contextPath;
    /** <p>Display name of the webapp. */
    private final String _contextName;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Translated strings for the web UI. */
    private final UIMessages _messages;
    /** <p>Shared utilities and settings for the torrents. */
    private final I2PSnarkUtil _util;
    /** <p>Peer coordinators shared between torrents. */
    private final PeerCoordinatorSet _peerCoordinatorSet;
    /** <p>Accepts incoming peer connections. */
    private final ConnectionAcceptor _connectionAcceptor;
    /** <p>Shares bandwidth between the torrents. */
    private final BandwidthManager _bwManager;
    /** <p>Thread monitoring the running torrents. */
    private Thread _monitor;
    /** <p>True while the manager is running. */
    private volatile boolean _running;
    /** <p>True while the manager shuts down. */
    private volatile boolean _stopping;
    /** <p>Trackers by URL. */
    private final Map<String, Tracker> _trackerMap;
    /** <p>Torrent create filters by name. */
    private final Map<String, TorrentCreateFilter> _torrentCreateFilterMap;
    /**
     * <p>The update manager we registered our torrents with, null until we do.
     * Volatile: written by the registration timer, read by stop() from the
     * webapp's shutdown thread.
     */
    private volatile UpdateManager _umgr;
    /**
     * <p>The handler we registered with {@link #_umgr}, null until we do. Volatile,
     * for the same reason.
     */
    private volatile UpdateHandler _uhandler;
    /**
     * <p>The pending update-manager registration event, kept so stop() can cancel
     * it and so a re-armed event can be told from a stale one. Volatile: armed
     * by start(), cancelled by stop() from another thread.
     */
    private volatile Register _registerEvent;
    /**
     * <p>Whether the "no update manager" warning has been logged since the last
     * successful registration, kept so the retry does not repeat it every minute.
     */
    private boolean _registerWarned;
    /**
     * <p>The state reported to the ClientAppManager, tracked so the console and the
     * app manager can tell a running I2PSnark from a stopped one.
     */
    private volatile ClientAppState _state = ClientAppState.INITIALIZED;
    /** <p>Timer stopping idle torrents. */
    private SimpleTimer2.TimedEvent _idleChecker;
    /**
     * <p>The destination cycling event, kept so stop() can cancel its chain.
     * Volatile: written by start(), cancelled by stop() from another thread.
     */
    private volatile SimpleTimer2.TimedEvent _destCycle;

    /**
     * <p>Max concurrent DHT lookup threads (zzzot lookups).
     * @since 0.9.71+
     */
    private static final int MAX_LOOKUP_CONCURRENCY = 16;
    /**
     * <p>Age past which a lookup torrent is swept. Package-visible so the boundary can be
     * pinned by test rather than restated as a literal.
     */
    static final long LOOKUP_STALE_MS = 10 * 60 * 1000;
    /** <p>Marker in the display name of a torrent created by a metadata lookup. */
    private static final String LOOKUP_NAME_PREFIX = "Lookup [";
    /** <p>Marker in the storage path of a torrent created by a metadata lookup. */
    private static final String LOOKUP_PATH_MARKER = "zzzot-lookup";
    /** <p>Caps concurrent magnet and torrent lookups. */
    private final Semaphore _lookupSemaphore = new Semaphore(MAX_LOOKUP_CONCURRENCY, true);
    /** <p>Infohash to time (ms) when the lookup was created, for stale cleanup. */
    private final Map<SHA1Hash, Long> _lookupCreationTimes = new ConcurrentHashMap<>(16);

    /**
     * <p>First hold-off applied to an info hash whose metadata lookup timed out, in millis.
     *
     * @since 0.9.72+
     */
    static final long LOOKUP_BACKOFF_INITIAL_MS = 5 * 60 * 1000L;

    /**
     * <p>Ceiling on that hold-off, in millis. A hash nobody in the swarm can serve stays quiet for
     * two hours instead of being re-spawned as a full magnet torrent - destination, announce
     * loop, DHT rounds and a metadata-file rewrite - every hour.
     *
     * @since 0.9.72+
     */
    static final long LOOKUP_BACKOFF_MAX_MS = 2 * 60 * 60 * 1000L;

    /**
     * <p>Shortest gap between two lookup attempts for one key, in millis, whatever the previous
     * attempt returned: zzzot re-asks on every page refresh.
     *
     * @since 0.9.72+
     */
    static final long LOOKUP_MIN_GAP_MS = 5 * 1000L;

    /**
     * <p>Entries {@link #_lookupRetries} holds before the ones whose hold-off has expired are
     * swept, so a router shown a long tail of dead hashes does not grow the map for ever.
     */
    private static final int LOOKUP_RETRY_MAP_MAX = 1024;

    /**
     * <p>Per-key metadata-lookup failure state: timeouts so far, and the earliest time the next
     * attempt may start. Never persisted - a router restart is a fair chance to ask again.
     */
    private final Map<SHA1Hash, LookupRetry> _lookupRetries = new ConcurrentHashMap<>(16);
    /** <p>How often one torrent may be told every lookup slot is taken, in ms. */
    private static final long LOOKUP_BUSY_LOG_MS = 5 * 60 * 1000L;
    /** <p>When a busy-slot rejection was last named for each torrent. */
    private final Map<SHA1Hash, Long> _lookupBusyLogged = new ConcurrentHashMap<>(16);
    /** <p>Busy-slot rejections folded into the next named line instead of logged. */
    private final AtomicLong _lookupBusySuppressed = new AtomicLong();
    /** <p>True while stale lookups are being cleaned up. */
    private volatile boolean _staleLookupCleanupRunning;
    /**
     * <p>Snark's own scheduler for periodic chores, deliberately not {@link SimpleTimer2}.
     *
     * <p>{@code SimpleTimer2} has two worker threads shared by every periodic event in
     * the router, including the stats coalesce sweep. A Snark chore that contends for a
     * lock therefore does not merely delay itself: consuming a worker there stops the
     * coalesce sweep, which silently freezes every RRD graph. That is exactly what a
     * stale-lookup cleanup blocked in {@code SnarkManager} did to this router.
     *
     * <p>Single-threaded, so overlapping cleanups cannot occur and the existing
     * {@link #_staleLookupCleanupRunning} guard remains sufficient. The thread is a
     * daemon and is not started until the first task is submitted.
     *
     * @since 0.9.71+
     */
    private final ScheduledExecutorService _snarkScheduler;

    /** <p>True to randomize each torrent's startup delay. */
    private volatile boolean _randomizeStartupDelay = true;
    /** <p>True to serve the browser API. */
    private volatile boolean _browserApiEnabled;
    /** <p>Raw comma-separated config value, for the config form. */
    private volatile String _browserApiHosts = "";
    /** <p>Resolved allowed hosts (excluding loopback, which is always allowed). */
    private volatile Set<InetAddress> _browserApiHostSet = new HashSet<>();

    /** <p>I2CP host to connect to the router on. */
    public static final String PROP_I2CP_HOST = "i2psnark.i2cpHost";
    /** <p>I2CP port to connect to the router on. */
    public static final String PROP_I2CP_PORT = "i2psnark.i2cpPort";
    /** <p>Extra session options, "name=value" space-separated. */
    public static final String PROP_I2CP_OPTS = "i2psnark.i2cpOptions";
    /** <p>Uploader limit summed across all torrents. */
    public static final String PROP_UPLOADERS_TOTAL = "i2psnark.uploaders.total";
    /** <p>Upload bandwidth cap across all torrents, in KBps. */
    public static final String PROP_UPBW_MAX = "i2psnark.upbw.max";

    /**
     * <p>Download bandwidth cap across all torrents, in KBps.
     *
     * @since 0.9.62
     */
    public static final String PROP_DOWNBW_MAX = "i2psnark.downbw.max";

    /**
     * <p>Take the bandwidth caps from the router snark is connected to instead of snark's own
     * <code>i2psnark.upbw.max</code> and <code>i2psnark.downbw.max</code>, so snark stops
     * queueing bytes the router will not move. Config only, no UI control, off by default.
     *
     * @since 0.9.72+
     */
    public static final String PROP_BW_FROM_ROUTER = "i2psnark.bwFromRouter";

    /**
     * <p>Minimum request pipeline depth for outbound requests.
     *
     * @since 0.9.71+
     */
    public static final String PROP_MIN_PIPELINE = "i2psnark.pipeline.min";
    /**
     * <p>Maximum request pipeline depth for outbound requests.
     *
     * @since 0.9.71+
     */
    public static final String PROP_MAX_PIPELINE = "i2psnark.pipeline.max";
    /**
     * <p>Chunk size for outbound piece requests.
     *
     * @since 0.9.71+
     */
    public static final String PROP_PARTSIZE = "i2psnark.pipeline.partsize";
    /**
     * <p>Cap on a single piece request from a peer.
     *
     * @since 0.9.71+
     */
    public static final String PROP_MAX_PARTSIZE = "i2psnark.pipeline.maxPartsize";

    /**
     * <p>Max uncompleted piece prefetches per uploading peer. Bounds pinned buffers
     * to this many times the request part size on each connection.
     *
     * @since 0.9.72+
     */
    public static final String PROP_PREFETCH_INFLIGHT = "i2psnark.prefetch.inflight";
    /**
     * <p>Ceiling on the shared piece-prefetch thread pool, i.e. how many piece
     * blocks may be read from disk at once across all torrents.
     *
     * @since 0.9.72+
     */
    public static final String PROP_PREFETCH_THREADS = "i2psnark.prefetch.threads";

    /** <p>Directory the downloaded torrent data is stored in. */
    public static final String PROP_DIR = "i2psnark.dir";

    /**
     * <p>Configuration key for the staging directory where incomplete files are
     * written until a file's pieces are all downloaded, at which point the
     * file is copied into the data directory. Unset or empty disables the
     * feature.
     *
     * @since 0.9.71+
     */
    public static final String PROP_TEMP_DIR = "i2psnark.tempDir";

    /**
     * <p>Configuration key for the directory where .torrent files are stored,
     * separate from the data directory. Unset or empty falls back to the
     * data directory.
     *
     * @since 0.9.71+
     */
    public static final String PROP_TORRENT_DIR = "i2psnark.torrentDir";

    /** <p>Config prefix for per-torrent metadata. */
    private static final String PROP_META_PREFIX = "i2psnark.zmeta.";
    /** <p>Per-torrent key marking whether the torrent runs at startup; absent means run it. */
    static final String PROP_META_RUNNING = "running";
    /** <p>Metadata key for the last-save time. */
    private static final String PROP_META_STAMP = "stamp";
    /** <p>Metadata key for the torrent's data directory. */
    private static final String PROP_META_BASE = "base";
    /** <p>Metadata key for the downloaded pieces. */
    private static final String PROP_META_BITFIELD = "bitfield";
    /** <p>Metadata key for the file priorities. */
    private static final String PROP_META_PRIORITY = "priority";
    /** <p>Metadata key for the bytes uploaded. */
    private static final String PROP_META_UPLOADED = "uploaded";
    /** <p>Metadata key for when the torrent was added. */
    private static final String PROP_META_ADDED = "added";
    /** <p>Metadata key for when the torrent completed. */
    private static final String PROP_META_COMPLETED = "completed";
    /** <p>Metadata key for the magnet URI. */
    private static final String PROP_META_MAGNET = "magnet";
    /** <p>Metadata key for the magnet's display name. */
    private static final String PROP_META_MAGNET_DN = "magnet_dn";
    /** <p>Metadata key for the magnet's trackers. */
    private static final String PROP_META_MAGNET_TR = "magnet_tr";
    /** <p>Metadata key for the magnet's target directory. */
    private static final String PROP_META_MAGNET_DIR = "magnet_dir";
    /** <p>Config prefix for remembered magnet URIs. */
    private static final String PROP_META_MAGNET_PREFIX = "i2psnark.magnet.";

    /**
     * <p>Torrent meta key for comments.
     *
     * @since 0.9.31
     */
    private static final String PROP_META_COMMENTS = "comments";

    /**
     * <p>Torrent meta key for activity level.
     *
     * @since 0.9.42
     */
    private static final String PROP_META_ACTIVITY = "activity";

    /**
     * <p>Deprecated per-torrent keys removed in 0.9.71+.
     * preserveFileNames is now global; inOrder was removed entirely.
     * Stripped on load and migration.
     *
     * @since 0.9.71+
     */
    private static final String DEPRECATED_PRESERVE_FILE_NAMES = "preserveFileNames";
    /** <p>Retired config key for in-order downloading. */
    private static final String DEPRECATED_IN_ORDER = "inOrder";

    /** <p>Suffix of each torrent's config file. */
    private static final String CONFIG_FILE_SUFFIX = ".config";
    /** <p>Config file name within the config directory; the webapp's name only selects the directory. */
    public static final String CONFIG_FILE = "i2psnark" + CONFIG_FILE_SUFFIX;
    /** <p>Suffix of each torrent's gzipped comments file. */
    private static final String COMMENT_FILE_SUFFIX = ".comments.txt.gz";
    /** <p>Name of the global metadata file. */
    private static final String METADATA_FILE = "i2psnark.metadata";
    /** <p>Prefix of metadata keys inside a config. */
    private static final String META_PREFIX = "zmeta.";
    /** <p>Whether files in the data directory are world-readable. */
    public static final String PROP_FILES_PUBLIC = "i2psnark.filesPublic";

    /**
     * <p>Preallocate the storage of new torrents.
     *
     * @since 0.9.66+
     */
    public static final String PROP_PREALLOCATE_FILES = "i2psnark.preallocateFiles";

    /** <p>{@code true}: preallocate new torrents' storage. */
    public static final String DEFAULT_PREALLOCATE_FILES = "true";

    /**
     * <p>Add BEP 47 padding files to new torrents.
     *
     * @since 0.9.71+
     */
    public static final String PROP_SHOULD_PAD_FILES = "i2psnark.shouldPadFiles";

    /** <p>{@code false}: leave new torrents unpadded. */
    public static final String DEFAULT_SHOULD_PAD_FILES = "false";

    /**
     * <p>Hide the transient zzzot metadata lookups from the torrent list. Config
     * only, no config-page control.
     *
     * @since 0.9.72+
     */
    public static final String PROP_HIDE_LOOKUPS = "i2psnark.hideLookups";

    /** <p>{@code false}: show zzzot lookups in the torrent list. */
    public static final String DEFAULT_HIDE_LOOKUPS = "false";

    /**
     * <p>Disconnect peers that cancel most of what they request. On by default; conservative
     * thresholds and a minimum-volume guard protect legitimate peers under congestion.
     *
     * @since 0.9.71+
     */
    public static final String PROP_BAN_DISCARD_RATIO = "i2psnark.banDiscardRatio";

    /** <p>{@code true}: auto-ban peers with an excessive discard ratio. */
    public static final String DEFAULT_BAN_DISCARD_RATIO = "true";

    /**
     * <p>Duration of the ban applied to peers with an excessive discard ratio, in minutes.
     *
     * @since 0.9.71+
     */
    public static final String PROP_BAN_DISCARD_PERIOD = "i2psnark.banDiscardPeriod";

    /** <p>Discard-ratio bans last an hour. */
    public static final int DEFAULT_BAN_DISCARD_PERIOD = 60;
    /** <p>Ancient "i2snark" typo in old configs, migrated to {@link #PROP_AUTO_START}. */
    public static final String PROP_OLD_AUTO_START = "i2snark.autoStart"; // oops
    /** <p>Auto-start saved torrents on startup. */
    public static final String PROP_AUTO_START =
            "i2psnark.autoStart"; // convert in migration to new config file
    /** <p>Whether torrents start on add by default. */
    private final boolean DEFAULT_AUTO_START;
    /**
     * <p>Old single-value startup delay, kept for migration.
     *
     * @deprecated since 2.13.0 replaced by PROP_STARTUP_DELAY_MIN/MAX
     */
    public static final String PROP_STARTUP_DELAY = "i2psnark.startupDelay";
    /** <p>Shortest delay before an auto-started torrent, in minutes. */
    public static final String PROP_STARTUP_DELAY_MIN = "i2psnark.startupDelayMin";
    /** <p>Longest delay before an auto-started torrent, in minutes. */
    public static final String PROP_STARTUP_DELAY_MAX = "i2psnark.startupDelayMax";
    /** <p>Seconds between automatic page refreshes. */
    public static final String PROP_REFRESH_DELAY = "i2psnark.refreshSeconds";
    /** <p>Torrents listed per page. */
    public static final String PROP_PAGE_SIZE = "i2psnark.pageSize";
    /** <p>Router console property holding the theme shared by all webapps. */
    public static final String RC_PROP_THEME = "routerconsole.theme";
    /** <p>Router console property applying one theme to all webapps. */
    public static final String RC_PROP_UNIVERSAL_THEMING = "routerconsole.universal.theme";
    /** <p>Theme I2PSnark uses when universal theming is off. */
    public static final String PROP_THEME = "i2psnark.theme";
    /** <p>Theme used until the user picks one. */
    public static final String DEFAULT_THEME = "ubergine";

    /**
     * <p>Start the page panels collapsed.
     *
     * @since 0.9.32
     */
    public static final String PROP_COLLAPSE_PANELS = "i2psnark.collapsePanels";

    /**
     * <p>Show the torrents-page status filter.
     *
     * @since 0.9.34
     */
    public static final String PROP_SHOW_STATUSFILTER = "i2psnark.showStatusFilter";

    /** <p>{@code false}: hide the status filter. */
    public static final String DEFAULT_SHOW_STATUSFILTER = "false";

    /**
     * <p>Load the image lightbox viewer.
     *
     * @since 0.9.34
     */
    public static final String PROP_ENABLE_LIGHTBOX = "i2psnark.enableLightbox";

    /** <p>{@code true}: load the lightbox viewer. */
    public static final String DEFAULT_ENABLE_LIGHTBOX = "true";

    /**
     * <p>Keep the add-torrent and create-torrent forms on every page, not just page one.
     *
     * @since 0.9.38
     */
    public static final String PROP_ENABLE_ADDCREATE = "i2psnark.enableAddCreate";

    /** <p>{@code false}: show the add/create forms only on page one. */
    public static final String DEFAULT_ENABLE_ADDCREATE = "false";
    /** <p>Config property enabling opentracker lists. */
    private static final String PROP_USE_OPENTRACKERS = "i2psnark.useOpentrackers";
    /** <p>Announce URLs of the open trackers, used as backups. */
    public static final String PROP_OPENTRACKERS = "i2psnark.opentrackers";
    /** <p>Announce URLs offered per torrent for private trackers. */
    public static final String PROP_PRIVATETRACKERS = "i2psnark.privatetrackers";
    /** <p>Config property enabling DHT lookups. */
    private static final String PROP_USE_DHT = "i2psnark.enableDHT";
    /** <p>Config property enabling smart piece sorting. */
    private static final String PROP_SMART_SORT = "i2psnark.smartSort";
    /** <p>Config property selecting the UI language. */
    private static final String PROP_LANG = "i2psnark.lang";
    /** <p>Config property selecting the country. */
    private static final String PROP_COUNTRY = "i2psnark.country";

    /**
     * <p>Config key enabling ratings display.
     *
     * @since 0.9.31
     */
    private static final String PROP_RATINGS = "i2psnark.ratings";

    /**
     * <p>Config key enabling comments display.
     *
     * @since 0.9.31
     */
    private static final String PROP_COMMENTS = "i2psnark.comments";

    /**
     * <p>Config key for the comments author name.
     *
     * @since 0.9.31
     */
    private static final String PROP_COMMENTS_NAME = "i2psnark.commentsName";

    /**
     * <p>Ceiling on the number of files one torrent may contain.
     *
     * @since 0.9.58
     */
    public static final String PROP_MAX_FILES_PER_TORRENT = "i2psnark.maxFilesPerTorrent";

    /**
     * <p>Config key prefix for API keys.
     *
     * @since 0.9.67
     */
    private static final String PROP_API_PREFIX = "i2psnark.apikey.";

    /**
     * <p>Whether to preserve original file names from the torrent.
     * When false (default), filenames are filtered to remove illegal filesystem characters.
     * When true, original filenames are used but may cause errors on some filesystems;
     * a per-file fallback to safe names occurs with a warning message.
     *
     * @since 0.9.71+
     */
    static final String PROP_PRESERVE_FILE_NAMES = "i2psnark.preserveFileNames";

    /**
     * <p>Whether the nonce-free browser API (magnet/torrent add) is enabled.
     * @since 0.9.71+
     */
    public static final String PROP_BROWSER_API = "i2psnark.browserApi";

    /**
     * <p>Comma-separated hosts (IPs or hostnames) allowed to use the browser API
     * without a nonce, in addition to loopback. Ignored when PROP_BROWSER_API is false.
     * @since 0.9.71+
     */
    public static final String PROP_BROWSER_API_HOSTS = "i2psnark.browserApiHosts";

    /**
     * <p>Configured cap on the number of log messages.
     *
     * @since 0.9.61+
     */
    public static final String PROP_MAX_MESSAGES = "i2psnark.maxLogMessages";

    /**
     * <p>Randomize the hop count of inbound torrent tunnels.
     *
     * @since 0.9.64+
     */
    public static final String PROP_VARY_INBOUND_HOPS = "i2psnark.varyInboundHops";

    /** <p>Randomize the hop count of outbound torrent tunnels. */
    public static final String PROP_VARY_OUTBOUND_HOPS = "i2psnark.varyOutboundHops";

    /**
     * <p>Whether each torrent runs on its own destination.
     *
     * @since 0.9.71+
     */
    public static final String PROP_MULTI_DEST = "i2psnark.multiDest";

    /**
     * <p>Maximum number of destinations in multi-dest mode, 0 for one per torrent.
     *
     * @since 0.9.71+
     */
    public static final String PROP_MULTI_DEST_MAX = "i2psnark.multiDestMax";

    /**
     * <p>Client identity spoofing: empty (default) to identify as I2PSnark,
     * "random" to pick a random known client profile per destination per run,
     * or the name of a known client (e.g. "Vuze") to always impersonate it.
     * Applies to the tracker peer ID and User-Agent, the BT handshake peer ID,
     * the BEP 10 extension handshake "v" string, and webseed fetches.
     *
     * @since 0.9.71+
     */
    public static final String PROP_CLIENT_ID = "i2psnark.clientId";

    /**
     * <p>Optional comma-separated subset of client names, see
     * {@link org.klomp.snark.ClientID#profiles}, to choose from when
     * {@link #PROP_CLIENT_ID} is "random"; unknown names are ignored.
     *
     * @since 0.9.71+
     */
    public static final String PROP_CLIENT_IDS = "i2psnark.clientIds";

    /**
     * <p>Whether running torrents are periodically stopped and restarted so their
     * destinations rotate to fresh identities, breaking long-lived linkage
     * between the router's IP and the torrents' destinations at trackers and in
     * the DHT. Destinations are ephemeral anyway, changing on every router
     * restart. This extends that to within a run. The cycle is skipped while
     * any torrent is actively downloading, and only the torrents running when
     * the cycle fires are restarted.
     *
     * @since 0.9.71+
     */
    public static final String PROP_DEST_CYCLE = "i2psnark.destCycle";

    /** <p>Destinations cycle every this long, plus a random jitter. */
    private static final long DEST_CYCLE_INTERVAL = 3 * (long) 60 * 60 * 1000;

    /** <p>Random jitter added to each destination cycle, so routers do not rotate in lockstep. */
    private static final int DEST_CYCLE_JITTER = 60 * 60 * 1000;

    /** <p>Delay after the stop-all before restarting, long enough for the Disconnector to close the old session. */
    private static final long DEST_CYCLE_RESTART_DELAY = 70 * 1000;

    /**
     * <p>Delay before the first attempt to register the torrents with the update
     * manager, so the router is up and the routerconsole has registered it.
     */
    private static final long REGISTER_INITIAL_DELAY = 4 * (long) 60 * 1000;

    /**
     * <p>How often that registration is re-checked afterwards. The update manager is
     * registered by the router's own app manager, and a routerconsole redeploy
     * replaces that instance, so one attempt at start-up can find nothing at all,
     * or hold on to a manager that is no longer the live one. A re-check is one
     * map lookup and one comparison, and nothing is re-registered unless the
     * manager actually changed.
     */
    private static final long REGISTER_INTERVAL = 60 * 1000L;

    /**
     * <p>Stagger batched starts with a random delay, so torrents that start together
     * cannot be correlated by trackers or DHT peers, and tunnel builds are spread
     * out. Disable to start all torrents in a batch immediately.
     *
     * @since 0.9.71+
     */
    public static final String PROP_RANDOMIZE_STARTUP = "i2psnark.randomizeStartupDelay";

    /** <p>Default cap on destinations so many torrents share destinations instead of exhausting memory. */
    public static final int DEFAULT_MULTI_DEST_MAX = 50;
    /** <p>Absolute maximum for the destination cap. */
    public static final int MAX_MULTI_DEST = 1000;

    /** <p>Lowest upload bandwidth limit the configuration accepts, in KBps. */
    public static final int MIN_UP_BW = 5;
    /** <p>Lowest download bandwidth limit the configuration accepts, in KBps. */
    public static final int MIN_DOWN_BW = 2 * MIN_UP_BW;
    /** <p>Initial upload bandwidth cap across all torrents, in KBps. */
    public static final int DEFAULT_MAX_UP_BW = 1024;
    /** <p>Default download bandwidth cap, in KB/s. */
    static final int DEFAULT_MAX_DOWN_BW = 1024;

    /**
     * <p>Characters one line of the I2CP option dump may use before the next option
     * wraps onto a continuation line. The logging guide's limit is 100 columns for
     * an emitted line, and the dump leads with the host it is connecting to, so the
     * options get less than half of it - all six of them on one line ran to 207
     * characters, which no reader can scan or compare against i2cp.opts.
     */
    private static final int OPT_LINE_LIMIT = 70;
    /** <p>Initial shortest delay before an auto-started torrent, in minutes. */
    public static final int DEFAULT_STARTUP_DELAY_MIN = 3;
    /** <p>Initial longest delay before an auto-started torrent, in minutes. */
    public static final int DEFAULT_STARTUP_DELAY_MAX = 10;
    /** <p>Initial seconds between automatic page refreshes. */
    public static final int DEFAULT_REFRESH_DELAY_SECS = 5;
    /** <p>Default number of torrents per page. */
    private static final int DEFAULT_PAGE_SIZE = 50;
    /** <p>Tunnel quantity the default I2CP options ask for, in each direction. */
    public static final int DEFAULT_TUNNEL_QUANTITY = 16;
    /** <p>Delay between per-destination torrent starts, allowing each destination's tunnels to build. */
    private static final long MULTI_DEST_STAGGER_MS = 8 * 1000;
    /** <p>Initial ceiling on the number of files one torrent may contain. */
    public static final int DEFAULT_MAX_FILES_PER_TORRENT = 2000;

    /**
     * <p>Wait before the next auto-started torrent in a batch when multi-destination mode is
     * on, once per pool, spreading out tunnel builds and decoupling start times from batch
     * order. No wait in single-dest mode, where all torrents share the one session, or
     * when randomize startup delay is disabled.
     *
     * @since 0.9.71+
     */
    private void multiDestStartDelay() {
        if (!_util.getMultiDest() || !_randomizeStartupDelay) {
            return;
        }
        sleep(startDelay(_context.random()));
        // an interrupt during the delay means shutdown; the auto-start loops
        // check _running, so bail out instead of starting into a stopped manager
        if (!_running) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Random delay between auto-started torrents in multi-dest mode, 30-90 seconds.
     *
     * @param rnd source of randomness
     * @return delay in milliseconds
     * @since 0.9.71+
     */
    static long startDelay(Random rnd) {
        return 30L * 1000 + 1000L * rnd.nextInt(61);
    }

    /**
     * <p>Sleep, restoring the interrupt flag on interruption so callers' stop
     * checks (and any later sleep) end the wait early instead of sleeping
     * out the full delay during shutdown.
     *
     * @param ms delay in milliseconds
     * @since 0.9.71+
     */
    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** <p>Appended to the old flat config file name to form the config directory name. */
    public static final String CONFIG_DIR_SUFFIX = ".d";
    /** <p>Prefix of the per-torrent data subdirectories. */
    private static final String SUBDIR_PREFIX = "s";
    /** <p>Alphabet used in the subdirectory names. */
    private static final String B64 = Base64.ALPHABET_I2P;
    /** <p>Characters stripped from comment text. */
    private static final Pattern COMMENT_CLEANUP = Pattern.compile("[\n\r<>#;]");
    /** <p>Trailing .torrent suffix stripped from display names. */
    private static final Pattern TORRENT_SUFFIX = Pattern.compile("\\.torrent$");
    /** <p>Default messages kept per torrent. */
    private static final int DEFAULT_MAX_MESSAGES = 50;

    /**
     * <p>"name", "announceURL=websiteURL" pairs '=' in announceURL must be escaped as &#44;
     *
     * <p>Please use host name, not b32 or full dest, in announce URL. Ensure in default hosts.txt.
     * Please use host name, not b32 or full dest, in website URL. Ensure in default hosts.txt.
     */
    private static final String[] DEFAULT_TRACKERS = {
        "Postman", "http://tracker2.postman.i2p/announce.php=http://tracker2.postman.i2p/",
        "BT", "http://opentracker.bt.i2p/a=http://opentracker.bt.i2p/stats",
         "DgTrack", "http://opentracker.dg2.i2p/a=http://opentracker.dg2.i2p/",
         "DgTrack (UDP)", "udp://w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p:6969/=http://opentracker.dg2.i2p/",
        "R4SAS", "http://opentracker.r4sas.i2p/a=http://opentracker.r4sas.i2p/stats",
        "InsulaOcculta", "http://tracker.insulaocculta.i2p/a=http://insulaocculta.i2p/",
        "InsulaOcculta [UDP]", "udp://tracker.insulaocculta.i2p:6969/=http://insulaocculta.i2p/",
        "Sigma", "http://sigmatracker.i2p/a=http://sigmatracker.i2p/",
        //"Simp", "http://opentracker.simp.i2p/a=http://opentracker.simp.i2p/tracker",
        //"Simp [UDP]", "udp://opentracker.simp.i2p:6969/=http://opentracker.simp.i2p/tracker/",
        "Skank", "http://opentracker.skank.i2p/a=http://opentracker.skank.i2p/tracker",
        "Skank [UDP]", "udp://opentracker.skank.i2p:6969/=http://opentracker.skank.i2p/tracker/",
        "Actix", "http://opentracker-actix.i2p/announce=http://opentracker-actix.i2p/",
        "FattyDove", "http://opentracker.fattydove.i2p/a=http://opentracker.fattydove.i2p/",
        "LocalCache", "http://opentracker.localcache.i2p/a=http://opentracker.localcache.i2p/",
        "Observations", "http://opentracker-observations.i2p/a=http://opentracker-observations.i2p/",
        "Public", "http://opentracker-public.i2p/announce=http://opentracker-public.i2p/",
        "YetAnother", "http://yet-another-public-tracker.i2p/announce=http://yet-another-public-tracker.i2p/",
    };

    /** <p>URL. This is our equivalent to {@code router.utorrent.com} for bootstrap. */
    public static final String DEFAULT_BACKUP_TRACKER = "udp://opentracker.dg2.i2p:6969/";

    /** <p>URLs, comma-separated. Used for "announce to open trackers also". */
    private static final String DEFAULT_OPENTRACKERS =
        "http://opentracker.bt.i2p/a," +
        "http://opentracker.dg2.i2p/a," +
        "http://opentracker.r4sas.i2p/a," +
        //"http://opentracker.simp.i2p/a," +
        "http://opentracker.skank.i2p/a," +
        "http://sigmatracker.i2p/a," +
        "http://tracker.insulaocculta.i2p/a," +
        "http://opentracker-actix.i2p/announce," +
        "http://opentracker.fattydove.i2p/a," +
        "http://opentracker.localcache.i2p/a," +
        "http://opentracker-observations.i2p/a," +
        "http://opentracker-public.i2p/announce," +
        "http://yet-another-public-tracker.i2p/announce";

    /**
     * <p>Default set of tracker announce URLs to use when no torrent trackers are configured.
     */
    public static final Set<String> DEFAULT_TRACKER_ANNOUNCES;

    /** <p>Host names for config form. */
    static final Set<String> KNOWN_OPENTRACKERS = new HashSet<>(Arrays.asList(new String[] {
        "opentracker.bt.i2p", "ev5dpxvcmshi6mil7gaon3b2wbplwylzraxs4wtz7dd5lzdsc2dq.b32.i2p",
        "opentracker.dg2.i2p", "w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p",
        "opentracker.r4sas.i2p", "punzipidirfqspstvzpj6gb4tkuykqp6quurj6e23bgxcxhdoe7q.b32.i2p",
        //"opentracker.simp.i2p", "wc4sciqgkceddn6twerzkfod6p2npm733p7z3zwsjfzhc4yulita.b32.i2p",
        "opentracker.skank.i2p", "by7luzwhx733fhc5ug2o75dcaunblq2ztlshzd7qvptaoa73nqua.b32.i2p",
        "sigmatracker.i2p", "qimlze77z7w32lx2ntnwkuqslrzlsqy7774v3urueuarafyqik5a.b32.i2p",
        "tracker.insulaocculta.i2p", "2rv2kch37xsn2fqdz6huyevq76njop4inumscnspklh3ufo7mkwa.b32.i2p",
        "opentracker-actix.i2p", "cbrjdqygiogbtn4w5ngducnc3l3ipkt7e2muisfnuea4zek4bmhq.b32.i2p",
        "opentracker.fattydove.i2p", "svece3bxv4vqlt2zuut5ww4ztkwunfcnab55pmnjjb6zfei3noha.b32.i2p",
        "opentracker.localcache.i2p", "trackfmu3by6nhkibnw5exyhibjrvxl6k3e4y54wmjy4bvqgs3ha.b32.i2p",
        "opentracker-observations.i2p", "7o3d4x4jpk3pvmmposhfqhc44zsy2dbtayfapuic3nuhh3r4grqq.b32.i2p",
        "opentracker-public.i2p", "vej4thpwphy6vit6v6abirqyvhporm7whrbyk74vvjhppfmd3plq.b32.i2p",
        "yet-another-public-tracker.i2p", "ybi4axxg4bduwsenutmsynz2plfdb4jzr2vhapvprvzcxskx2foa.b32.i2p",
    }));

    /** <p>Filters blocking torrent creation by default. */
    private static final String[] DEFAULT_TORRENT_CREATE_FILTERS = {
        ".backup files", ".backup", "ends_with",
        ".bak files", ".bak", "ends_with",
        ".nfo files", ".nfo", "ends_with",
        "DO_NOT_MIRROR.exe", "DO_NOT_MIRROR.exe", "contains",
        "Hidden unix files", ".", "starts_with",
        "macOS folder metadata", "DS_Store", "contains",
        "Synology NAS metadata", "@eaDir", "contains",
        "Temporary backup files", "~", "ends_with"
    };

    static {
        Set<String> ann = new HashSet<>(8);
        for (int i = 1; i < DEFAULT_TRACKERS.length; i += 2) {
            if (DEFAULT_TRACKERS[i - 1].equals("TheBland")
                    && !SigType.ECDSA_SHA256_P256.isAvailable()) {
                continue;
            }
            String[] urls = DataHelper.split(DEFAULT_TRACKERS[i], "=", 2);
            ann.add(urls[0]);
        }
        DEFAULT_TRACKER_ANNOUNCES = Collections.unmodifiableSet(ann);
    }

    /** <p>Comma delimited list of name=announceURL=baseURL for the trackers to be displayed. */
    public static final String PROP_TRACKERS = "i2psnark.trackers";

    /**
     * <p>Comma delimited list of name=filterPattern for torrent create filters. Deprecated. If
     * detected, filters will be converted to new storage and then this config will be removed.
     */
    public static final String PROP_TORRENT_CREATE_FILTERS = "i2psnark.torrent_create_filters";

    /** <p>Filename for serialized torrent filters config. */
    public static final String PROP_TORRENT_FILTERS_CONFIG = "filters.conf";

    /**
     * <p>For embedded.
     *
     * @param ctx the I2P context to run in
     */
    public SnarkManager(I2PAppContext ctx) {
        this(ctx, "/i2psnark", "i2psnark");
    }

    /**
     * <p>For webapp.
     *
     * @param ctx the I2P context to run in
     * @param ctxPath generally "/i2psnark"
     * @param ctxName generally "i2psnark"
     * @since 0.9.6
     */
    public SnarkManager(I2PAppContext ctx, String ctxPath, String ctxName) {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "SnarkSched");
            t.setDaemon(true);
            return t;
        };
        _snarkScheduler = Executors.newSingleThreadScheduledExecutor(tf);
        _snarks = new ConcurrentHashMap<>();
        _infoHashToSnark = new HashMap<>();
        _filteredBaseNameToSnark = new HashMap<>();
        _magnets = new ConcurrentHashSet<>();
        _addSnarkLock = new Object();
        _context = ctx;
        _contextPath = ctxPath;
        _contextName = ctxName;
        _log = _context.logManager().getLog(SnarkManager.class);
        _messages = new UIMessages(DEFAULT_MAX_MESSAGES);
        _util = new I2PSnarkUtil(_context, ctxName, this);
        _peerCoordinatorSet = new PeerCoordinatorSet();
        _connectionAcceptor = new ConnectionAcceptor(_util, _peerCoordinatorSet);
        _bwManager =
                new BandwidthManager(ctx, DEFAULT_MAX_UP_BW * 1024, DEFAULT_MAX_DOWN_BW * 1024);
        DEFAULT_AUTO_START = true;
        String cfile = ctxName + CONFIG_FILE_SUFFIX;
        File configFile = new File(cfile);
        if (!configFile.isAbsolute()) {
            configFile = new File(_context.getConfigDir(), cfile);
        }
        _configDir = migrateConfig(configFile);
        _configFile = new File(_configDir, CONFIG_FILE);
        _metadataFile = new File(_configDir, METADATA_FILE);
        _trackerMap = new ConcurrentHashMap<>(4);
        _torrentCreateFilterMap = new ConcurrentHashMap<>(3);
        synchronized (_configLock) {
            locked_loadConfig(null);
            loadMetadata();
            migrateToMetadata();
        }
        synchronized (_configLock) {
            _trackerProbe = new TrackerProbe(_util, this, _config);
        }
        _util.setTrackerProbe(_trackerProbe);
        if (!ctx.isRouterContext()) {
            Runtime.getRuntime()
                    .addShutdownHook(
                            new Thread(new TempDeleter(_util.getTempDir()), "SnarkDelTemp"));
        }
    }

    /**
     * <p>
     * Caller _must_ call loadConfig(file) before this if setting new values for i2cp host/port or
     * i2psnark.dir. Idempotent: a second call while running does nothing, so the
     * app manager starting us and the webapp starting us cannot leave two
     * directory monitors or two registrations behind.
     */
    public synchronized void start() {
        if (_running) {
            return;
        }
        changeState(ClientAppState.STARTING);
        _running = true;
        _stopping = false;
        ClientAppManager cmgr = _context.clientAppManager();
        if ("i2psnark"
                .equals(
                        _contextName)) { // Register with the ClientAppManager so rpc plugin can
                                         // find us (only if default instance)
            if (cmgr != null) {
                cmgr.register(this);
            }
        } else { // Register link with NavHelper
            if (cmgr != null) {
                ClientApp app = cmgr.getRegisteredApp("NavHelper");
                if (app instanceof NavService) {
                    String name = DataHelper.stripHTML(_contextPath.substring(1));
                    ((NavService) app).registerApp(
                            name, name, _contextPath, null, "/themes/console/images/i2psnark.png");
                }
            }
        }
        _monitor = new I2PAppThread(new DirMonitor(), "SnarkDirMon", true);
        _monitor.start();
        if (_context.isRouterContext()
                && "i2psnark".equals(_contextName)) { // only if default instance
            _registerEvent = new Register();
            _registerEvent.schedule(REGISTER_INITIAL_DELAY);
        }
        _idleChecker = new IdleChecker(this, _peerCoordinatorSet);
        _idleChecker.schedule(3 * (long) 60 * 1000);
        _destCycle = new DestCycle();
        _destCycle.schedule(DEST_CYCLE_INTERVAL + _context.random().nextInt(DEST_CYCLE_JITTER));
        if (!_context.isRouterContext()) {
            String lang = _config.getProperty(PROP_LANG);
            if (lang != null) {
                String country = _config.getProperty(PROP_COUNTRY, "");
                Translate.setLanguage(lang, country);
            }
        }
        changeState(ClientAppState.RUNNING);
    }

    /**
     * <p>Only used in app context.
     *
     * @since 0.9.27
     */
    private static class TempDeleter implements Runnable {
        /** <p>The file to delete. */
        private final File file;

        /**
         * <p>Deletes one file when it goes out of scope.
         *
         * @param f the file to delete
         */
        public TempDeleter(File f) {
            file = f;
        }

        public void run() {
            FileUtil.rmdir(file, false);
        }
    }

    /**
     * <p>The update manager the torrents can be registered with, if there is one.
     * The registered app of that name is not necessarily an update manager, and
     * the cast used to be unchecked, which threw on the timer thread.
     *
     * @param cmgr the app manager to ask, null in a router context until it is up
     * @return the update manager, or null if none is registered or the app under
     *         that name is something else
     * @since 0.9.72+
     */
    static UpdateManager pickUpdateManager(ClientAppManager cmgr) {
        if (cmgr == null) {
            return null;
        }
        ClientApp app = cmgr.getRegisteredApp(UpdateManager.APP_NAME);
        return app instanceof UpdateManager ? (UpdateManager) app : null;
    }

    /**
     * <p>Drop our registration from whichever update manager we hold, if any, and
     * forget both it and our handler.
     *
     * @since 0.9.72+
     */
    private void unregisterFromUpdateManager() {
        UpdateManager umgr = _umgr;
        UpdateHandler handler = _uhandler;
        if (umgr != null && handler != null) {
            umgr.unregister(handler, UpdateType.ROUTER_SIGNED, UpdateMethod.TORRENT);
            umgr.unregister(handler, UpdateType.ROUTER_SIGNED_SU3, UpdateMethod.TORRENT);
        }
        _umgr = null;
        _uhandler = null;
    }

    /**
     * <p>Registers the torrents with the update manager, then re-checks every
     * REGISTER_INTERVAL that it is still the live one. The update manager is
     * registered by the router's own app manager and a routerconsole redeploy
     * replaces that instance, so a single attempt at start-up can find nothing at
     * all, or register with one that is later replaced.
     *
     * @since 0.9.4
     */
    private class Register extends SimpleTimer2.TimedEvent {
        /**
         * <p>Re-arms itself, so it is not the one-shot it used to be.
         * The pool is given here because a TimedEvent with no pool is never
         * queued at all - schedule() warns and drops the event.
         */
        private Register() {
            super(_context.simpleTimer2());
        }

        @Override
        public void timeReached() {
            if (!_running) {
                return;
            }
            UpdateManager current = pickUpdateManager(_context.clientAppManager());
            if (current != _umgr) {
                unregisterFromUpdateManager();
                _umgr = current;
                if (current != null) {
                    _uhandler = new UpdateHandler(_context, current, SnarkManager.this);
                    current.register(_uhandler, UpdateType.ROUTER_SIGNED, UpdateMethod.TORRENT, 10);
                    current.register(_uhandler, UpdateType.ROUTER_SIGNED_SU3, UpdateMethod.TORRENT, 10);
                    _registerWarned = false;
                    if (_log.shouldInfo())
                        _log.info("Registered I2PSnark with Update Manager for Router updates");
                }
            }
            if (_umgr == null && !_registerWarned) {
                // retried every minute, so say it once, until a manager shows up
                _registerWarned = true;
                if (_log.shouldWarn())
                    _log.warn("No Update Manager found: cannot register I2PSnark for Router updates");
            }
            schedule(REGISTER_INTERVAL);
        }
    }

    /**
     * <p>DisconnectListener interface.
     *
     * @since 0.9.53
     */
    @Override
    public void sessionDisconnected() {
        if (!_context.isRouterContext()) {
            _stopping = true;
        }
    }

    /**
     * <p>Called by the webapp at Jetty shutdown.
     * Stops all torrents. Does not close the tunnel, so the announces have a chance.
     * Fix this so an individual webapp stop will close the tunnel.
     * Runs inline. Idempotent: the app manager shutting us down after the webapp
     * already did, or a second call from either, does nothing.
     */
    public synchronized void stop() {
        if (!_running) {
            return;
        }
        changeState(ClientAppState.STOPPING);
        _running = false;
        _stopping = true;
        if (_registerEvent != null) {
            _registerEvent.cancel();
            _registerEvent = null;
        }
        unregisterFromUpdateManager();
        if (_monitor != null) {
            _monitor.interrupt();
        }
        _connectionAcceptor.halt();
        if (_idleChecker != null) {
            _idleChecker.cancel();
        }
        if (_destCycle != null) {
            _destCycle.cancel();
        }
        _snarkScheduler.shutdownNow();
        _trackerProbe.stop();
        stopAllTorrents(true);
        // Nothing runs after this, so a queued metadata write has to happen here or
        // the changes it carries are lost
        ScheduledFuture<?> ms = _metadataSave;
        if (ms != null) {
            ms.cancel(false);
        }
        synchronized (_configLock) {
            if (_metadataDirty) {
                _metadataDirty = false;
                _metadataWritten = _context.clock().now();
                writeMetadata();
            }
        }
        ClientAppManager cmgr = _context.clientAppManager();
        if ("i2psnark".equals(_contextName)) { // only if default instance
            if (cmgr != null) {
                cmgr.unregister(this);
            }
        } else {
            if (cmgr != null) {
                ClientApp app = cmgr.getRegisteredApp("NavHelper");
                if (app instanceof NavService) {
                    String name = DataHelper.stripHTML(_contextPath.substring(1));
                    ((NavService) app).unregisterApp(name); // Unregister link with NavHelper
                }
            }
        }
        changeState(ClientAppState.STOPPED);
    }

    /**
     * <p>Whether the manager is in the process of stopping.
     *
     * @return true from the moment {@link #stop} is entered, false while still running
     * @since 0.9.1
     */
    public boolean isStopping() {
        return _stopping;
    }

    /**
     * <p>ClientApp method. Starts the manager, so the app manager can start I2PSnark
     * the way it starts any other client app. Idempotent with the webapp having
     * started us already.
     *
     * @since 0.9.30
     */
    @Override
    public void startup() {
        start();
    }

    /**
     * <p>ClientApp method. Stops the manager. The arguments are those a client app
     * started by the app manager is shut down with, and I2PSnark takes none.
     *
     * @param args the arguments the app manager shuts a client app down with,
     *             none of which I2PSnark takes
     * @since 0.9.30
     */
    @Override
    public void shutdown(String[] args) {
        stop();
    }

    /**
     * <p>ClientApp method. The state the manager is actually in, so the console and
     * the app manager can tell a running I2PSnark from a stopped one.
     *
     * @return INITIALIZED before it has been started or stopped, then STARTING or
     *         RUNNING, and STOPPING or STOPPED once stopped
     * @since 0.9.30
     */
    @Override
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Record a state change and tell the app manager about it.
     *
     * @param state the new state
     * @since 0.9.72+
     */
    private void changeState(ClientAppState state) {
        changeState(state, null, null);
    }

    /**
     * <p>Record a state change and tell the app manager about it, so the client apps
     * page and any listener see what this app is doing.
     *
     * @param state the new state
     * @param msg what to report beside it, null for nothing
     * @param e a failure to report, null for none
     * @since 0.9.72+
     */
    private synchronized void changeState(ClientAppState state, String msg, Exception e) {
        _state = state;
        ClientAppManager cmgr = _context.clientAppManager();
        if (cmgr != null) {
            cmgr.notify(this, state, msg, e);
        }
    }

    /**
     * <p>ClientApp method.
     *
     * @return "i2psnark", identifying this client app in logs and to the
     *         router console
     * @since 0.9.30
     */
    @Override
    public String getName() {
        return "i2psnark";
    }

    /**
     * <p>ClientApp method.
     *
     * @return the display name
     * @since 0.9.30
     */
    @Override
    public String getDisplayName() {
        return "i2psnark: " + _contextPath;
    }

    /**
     * <p>The I2PSnarkUtil instance for this manager.
     *
     * @return I2PSnarkUtil instance
     */
    public I2PSnarkUtil util() {
        return _util;
    }

    /**
     * <p>Whether batched torrent starts are staggered with a random delay, so torrents
     * starting together cannot be correlated, and tunnel builds are spread out.
     *
     * @return true to stagger batched starts (default)
     * @since 0.9.71+
     */
    public boolean getRandomizeStartupDelay() {
        return _randomizeStartupDelay;
    }

    /**
     * <p>Whether running torrents are periodically restarted with fresh
     * destinations.
     *
     * @return true to cycle destinations (default)
     * @since 0.9.71+
     */
    public boolean shouldDestCycle() {
        return Boolean.parseBoolean(_config.getProperty(PROP_DEST_CYCLE, "true"));
    }

    /**
     * <p>The bandwidth listener for this manager.
     *
     * @return bandwidth listener
     */
    @Override
    public BandwidthListener getBandwidthListener() {
        return _bwManager;
    }

    /**
     * <p>When the last add message arrived.
     *
     * @since 0.9.64+
     */
    private long lastAddedMessageTimestamp;
    /** <p>Text of the last status message added. */
    private String lastAddedMessage;
    /** <p>Guards the dedupe pair above; addMessage is called from many threads. */
    private final Object _messageDedupeLock = new Object();

    /**
     * <p>Update the duplicate-suppression state and report whether this message
     * should be queued: the same text within the same second is suppressed.
     * The check and the update must be atomic, or concurrent callers both
     * see "different" and queue the message twice, or leave a torn pair.
     *
     * @param currentTime the current time in seconds
     * @param message the message text, not null
     * @return true if the message should be added
     * @since 0.9.72+
     */
    boolean shouldQueueMessage(long currentTime, String message) {
        synchronized (_messageDedupeLock) {
            boolean add = lastAddedMessageTimestamp != currentTime
                    || !message.equals(lastAddedMessage);
            lastAddedMessageTimestamp = currentTime;
            lastAddedMessage = message;
            return add;
        }
    }

    /**
     * <p>Escape a message for HTML display, preserving intentional '&nbsp;' spacers.
     *
     * <p>Escaping is {@link Escapes#html}, the tree's one escaper, so quotes and
     * the backtick go as well as the ampersand and the angles. The literal
     * {@code &nbsp;} in the message is then put back, since house messages use it
     * as a spacer: the restore matches only the exact text the escaper produces
     * for that one sequence, and what it puts back is a constant entity, so it
     * cannot re-open markup.
     *
     * @param message the raw message text, not null
     * @return the message with HTML metacharacters escaped
     */
    public static String escapeMessage(String message) {
        return Escapes.html(message).replace("&amp;nbsp;", "&nbsp;");
    }

    /**
     * <p>Whether a screen message belongs to a transient metadata lookup rather than a user
     * torrent. The message text carries the torrent's name, and a lookup torrent is named
     * "Lookup [hash8]" or "lookup-*" and lives under a "zzzot-lookup" directory, so the
     * same markers that identify the torrent identify its messages.
     *
     * @param message the message text as it is queued
     * @return true if the message is about a metadata lookup
     * @since 0.9.72+
     */
    static boolean isLookupMessage(String message) {
        return message != null
                && (message.contains("Lookup [")
                    || message.contains("zzzot-lookup")
                    || message.contains("lookup-"));
    }

    /**
     * <p>Whether this message is kept out of the screen log. A lookup is a probe, not a torrent
     * the user added, and it is deleted minutes after it resolves, so with the torrent list
     * hiding lookups its messages are noise that pushes the traffic about real torrents off
     * the visible log - the router log still carries them. With the list showing lookups the
     * messages stay, as they are then the only trace of a lookup in the console.
     *
     * @param hideLookups the {@link I2PSnarkUtil#hideLookups()} setting
     * @param message the message text as it is queued
     * @return true to leave the message out of the screen log
     * @since 0.9.72+
     */
    static boolean hidesLookupMessage(boolean hideLookups, String message) {
        return hideLookups && isLookupMessage(message);
    }

    /**
     * <p>Use if it does not include a link. Escapes '&lt;' and '&gt;' before queueing.
     *
     * @param message text to queue for the messages page
     */
    public void addMessage(String message) {
        long currentTime = System.currentTimeMillis() / 1000;
        if (shouldQueueMessage(currentTime, message)) {
            addMessageNoEscape(escapeMessage(message));
        }
        if (_log.shouldInfo()) {
            _log.info(message);
        }
    }

    /**
     * <p>Use if it includes a link. Does not escape '&lt;' and '&gt;' before queueing.
     *
     * @param message HTML to queue for the messages page, unescaped
     * @since 0.9.14.1
     */
    public void addMessageNoEscape(String message) {
        long currentTime = System.currentTimeMillis() / 1000;
        if (shouldQueueMessage(currentTime, message)
                && !hidesLookupMessage(_util.hideLookups(), message)) {
            _messages.addMessageNoEscape(getTime() + "&nbsp; " + message);
        }
        if (_log.shouldInfo()) {
            _log.info(message);
        }
    }

    /**
     * <p>Queue a message and, when running standalone, print it to stdout.
     *
     * @param message the message to queue
     * @since 0.9.71+
     */
    public void addMessageAndPrint(String message) {
        addMessage(message);
        printToConsole(message);
    }

    /**
     * <p>Queue a message and, when running standalone, print possibly different text to stdout.
     *
     * @param message the message to queue
     * @param print the text to print, or null for no output
     * @since 0.9.71+
     */
    public void addMessageAndPrint(String message, String print) {
        addMessage(message);
        printToConsole(print);
    }

    /**
     * <p>Queue a message and, when running standalone, print it to stdout.
     *
     * @param message the message to queue
     * @since 0.9.71+
     */
    public void addMessageNoEscapeAndPrint(String message) {
        addMessageNoEscape(message);
        printToConsole(message);
    }

    /**
     * <p>Queue a message and, when running standalone, print possibly different text to stdout.
     *
     * @param message the message to queue
     * @param print the text to print, or null for no output
     * @since 0.9.71+
     */
    public void addMessageNoEscapeAndPrint(String message, String print) {
        addMessageNoEscape(message);
        printToConsole(print);
    }

    /**
     * <p>Queue an unescaped message for the messages page, and print it standalone,
     * without the INFO mirror the addMessage methods write. Use for an action
     * that already logs its own line, so the log does not carry the same event
     * twice - the messages page and the standalone output still get it.
     *
     * @param message HTML to queue for the messages page, unescaped
     * @param print the text to print, or null for no output
     * @since 0.9.72+
     */
    private void queueAndPrint(String message, String print) {
        long currentTime = System.currentTimeMillis() / 1000;
        if (shouldQueueMessage(currentTime, message)
                && !hidesLookupMessage(_util.hideLookups(), message)) {
            _messages.addMessageNoEscape(getTime() + "&nbsp; " + message);
        }
        printToConsole(print);
    }

    /**
     * <p>Print a message to stdout when running standalone, replacing any HTML
     * nbsp entities so the console output is readable.
     *
     * @param msg the text to print, or null for no output
     * @since 0.9.71+
     */
    private void printToConsole(String msg) {
        if (!_context.isRouterContext()) {
            System.out.println(" • " + msg.replace("&nbsp;", " "));
        }
    }

    /**
     * <p>Date format for recent messages.
     */
    private static final ThreadLocal<DateFormat> DATE_FORMAT = new ThreadLocal<DateFormat>() {
        @Override
        protected DateFormat initialValue() {
            SimpleDateFormat fmt = new SimpleDateFormat("dd/MM HH:mm:ss", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return fmt;
        }
    };

    /**
     * <p>The current time as bold UTC "dd/MM HH:mm:ss" HTML, prefixed to each queued message.
     *
     * @return the formatted time in bold HTML, not a bare number
     */
    public String getTime() {
        long now = System.currentTimeMillis();
        String date = DATE_FORMAT.get().format(new Date(now));
        return "<b class=date>" + date + "</b>";
    }

    /**
     * <p>The list of recent UI messages for display on the web page.
     *
     * @return list of recent messages
     */
    public List<UIMessages.Message> getMessages() {
        return _messages.getMessages();
    }

    /**
     * <p>Discard every queued UI message.
     */
    public void clearMessages() {
        _messages.clear();
    }

    /**
     * <p>Clear through this id.
     *
     * @param id discard messages up to and including this one
     * @since 0.9.33
     */
    public void clearMessages(int id) {
        _messages.clearThrough(id);
    }

    /**
     * <p>Whether the files in the data directory are world-readable.
     *
     * @return default false
     * @since 0.8.9
     */
    public boolean areFilesPublic() {
        return Boolean.parseBoolean(_config.getProperty(PROP_FILES_PUBLIC));
    }

    /**
     * <p>Whether new torrents preallocate their storage files.
     *
     * @return default true
     * @since 0.9.66+
     */
    public boolean shouldPreallocateFiles() {
        return Boolean.parseBoolean(
                _config.getProperty(PROP_PREALLOCATE_FILES, DEFAULT_PREALLOCATE_FILES));
    }

    /**
     * <p>Whether newly added torrents should be started automatically.
     *
     * @return true if newly added torrents should be started automatically
     */
    @Override
    public boolean shouldAutoStart() {
        return Boolean.parseBoolean(
                _config.getProperty(PROP_AUTO_START, Boolean.toString(DEFAULT_AUTO_START)));
    }

    /**
     * <p>Whether smart sort is enabled in the web interface.
     *
     * @return default false
     * @since 0.9.23
     */
    public boolean isSmartSortEnabled() {
        String val = _config.getProperty(PROP_SMART_SORT);
        if (val == null) {
            return false;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Whether the web interface collapses panels by default.
     *
     * @return default true
     * @since 0.9.32
     */
    public boolean isCollapsePanelsEnabled() {
        String val = _config.getProperty(PROP_COLLAPSE_PANELS);
        if (val == null) {
            return I2PSnarkUtil.DEFAULT_COLLAPSE_PANELS;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Whether the status filter bar is shown in the web interface.
     *
     * @return default false
     * @since 0.9.34
     */
    public boolean isShowStatusFilter() {
        String val = _config.getProperty(PROP_SHOW_STATUSFILTER);
        if (val == null) {
            return I2PSnarkUtil.DEFAULT_SHOW_STATUSFILTER;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Whether the lightbox is used to display large images in the web interface.
     *
     * @return default true
     * @since 0.9.34
     */
    public boolean isEnableLightbox() {
        String val = _config.getProperty(PROP_ENABLE_LIGHTBOX);
        if (val == null) {
            return I2PSnarkUtil.DEFAULT_ENABLE_LIGHTBOX;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Whether hops are randomly varied for inbound torrent tunnels.
     *
     * @return default false
     * @since 0.9.64+
     */
    public boolean isVaryInboundHops() {
        String val = _config.getProperty(PROP_VARY_INBOUND_HOPS);
        if (val == null) {
            return I2PSnarkUtil.DEFAULT_VARY_INBOUND_HOPS;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>Whether hops are randomly varied for outbound torrent tunnels.
     *
     * @return default false
     * @since 0.9.64+
     */
    public boolean isVaryOutboundHops() {
        String val = _config.getProperty(PROP_VARY_OUTBOUND_HOPS);
        if (val == null) {
            return I2PSnarkUtil.DEFAULT_VARY_OUTBOUND_HOPS;
        }
        return Boolean.parseBoolean(val);
    }

    /**
     * <p>How often the web page refreshes itself.
     *
     * @return -1 for never
     * @since 0.8.9
     */
    public int getRefreshDelaySeconds() {
        return I2PSnarkUtil.parseInt(_config.getProperty(PROP_REFRESH_DELAY), DEFAULT_REFRESH_DELAY_SECS);
    }

    /**
     * <p>Maximum number of files a torrent may contain.
     *
     * @return the max files per torrent
     * @since 0.9.46 (I2P+)
     */
    public int getMaxFilesPerTorrent() {
        return I2PSnarkUtil.parseInt(_config.getProperty(PROP_MAX_FILES_PER_TORRENT), DEFAULT_MAX_FILES_PER_TORRENT);
    }

    /**
     * <p>Maximum number of messages kept for display on the web page.
     *
     * @return the max log messages
     * @since 0.9.61+ (I2P+)
     */
    public int getMaxLogMessages() {
        return I2PSnarkUtil.parseInt(_config.getProperty(PROP_MAX_MESSAGES), DEFAULT_MAX_MESSAGES);
    }

    /**
     * <p>For GUI.
     *
     * @return the page size
     * @since 0.9.6
     */
    public int getPageSize() {
        return I2PSnarkUtil.parseInt(_config.getProperty(PROP_PAGE_SIZE), DEFAULT_PAGE_SIZE);
    }

    /**
     * <p>A random startup delay in minutes, uniformly between the configured
     * minimum and maximum, to avoid correlating auto-starts across routers.
     *
     * @return delay in minutes, 0 when not running inside the router
     */
    private int getStartupDelayMinutes() {
        if (!_context.isRouterContext()) {
            return 0;
        }
        int min = getInt(PROP_STARTUP_DELAY_MIN, DEFAULT_STARTUP_DELAY_MIN);
        int max = getInt(PROP_STARTUP_DELAY_MAX, DEFAULT_STARTUP_DELAY_MAX);
        if (max < min) {
            int tmp = max;
            max = min;
            min = tmp;
        }
        return min + _context.random().nextInt(max - min + 1);
    }

    /**
     * <p>The configured torrent data directory.
     *
     * @return the directory, from the config or the webapp name
     */
    public File getDataDir() {
        String dir = _config.getProperty(PROP_DIR, _contextName);
        File f;
        if (areFilesPublic()) {
            f = new File(dir);
        } else {
            f = new SecureDirectory(dir);
        }
        if (!f.isAbsolute()) {
            if (areFilesPublic()) {
                f = new File(_context.getAppDir(), dir);
            } else {
                f = new SecureDirectory(_context.getAppDir(), dir);
            }
        }
        return f;
    }

    /**
     * <p>Return the configured torrent file directory, or the data directory
     * if not set. Torrent metadata (.torrent) files are stored here when
     * configured separately from downloaded data.
     *
     * @return the directory for .torrent files
     * @since 0.9.71+
     */
    public File getTorrentDir() {
        String dir = _config.getProperty(PROP_TORRENT_DIR);
        if (dir == null || dir.trim().isEmpty()) {
            return getDataDir();
        }
        dir = dir.trim();
        File f = new File(dir);
        if (!f.isAbsolute()) {
            f = new File(_context.getAppDir(), dir);
        }
        return f;
    }

    /**
     * <p>For RPC.
     *
     * @return the config dir
     * @since 0.9.30
     */
    public File getConfigDir() {
        return _configDir;
    }

    /**
     * <p>Migrate the old flat config file to the new config dir. Extracts per-torrent
     * zmeta entries into the metadata file and writes the remaining config.
     * Caller must synch.
     *
     * @param oldFile the old flat config file to migrate from, may not exist
     * @return the new config directory, non-null
     * @throws RuntimeException on creation fail
     * @since 0.9.15
     */
    private File migrateConfig(File oldFile) {
        File dir = new SecureDirectory(oldFile + CONFIG_DIR_SUFFIX);
        if ((!dir.exists()) && (!dir.mkdirs())) {
            _log.error("Error creating I2PSnark config dir " + dir);
            throw new RuntimeException("Error creating I2PSnark config dir " + dir);
        }
        // move the DHT file as-is
        String oldName = oldFile.toString();
        if (oldName.endsWith(CONFIG_FILE_SUFFIX)) {
            String oldDHT = oldName.replace(CONFIG_FILE_SUFFIX, KRPC.DHT_FILE_SUFFIX);
            File oldDHTFile = new File(oldDHT);
            if (oldDHTFile.exists()) {
                File newDHTFile = new File(dir, "i2psnark" + KRPC.DHT_FILE_SUFFIX);
                FileUtil.rename(oldDHTFile, newDHTFile);
            }
        }
        if (!oldFile.exists()) {
            return dir;
        }
        Properties oldProps = new Properties();
        try {
            DataHelper.loadProps(oldProps, oldFile);
            // a good time to fix this ancient typo
            String auto = (String) oldProps.remove(PROP_OLD_AUTO_START);
            if (auto != null) {
                oldProps.setProperty(PROP_AUTO_START, auto);
            }
        } catch (IOException ioe) {
            _log.error("Error loading I2PSnark config " + oldFile, ioe);
            return dir;
        }
        // Gather the props for each torrent, removing them from config
        // old b64 of hash as key
        Map<String, Properties> configs = new HashMap<>(16);
        for (Iterator<Map.Entry<Object, Object>> iter = oldProps.entrySet().iterator();
                iter.hasNext(); ) {
            Map.Entry<Object, Object> e = iter.next();
            String k = (String) e.getKey();
            if (k.startsWith(PROP_META_PREFIX)) {
                iter.remove();
                String v = (String) e.getValue();
                try {
                    k = k.substring(PROP_META_PREFIX.length());
                    String h = k.substring(0, 28); // length of b64 of 160 bit infohash
                    k = k.substring(29); // skip '.'
                    Properties tprops = configs.get(h);
                    if (tprops == null) {
                        tprops = new OrderedProperties();
                        configs.put(h, tprops);
                    }
                    if (k.equals(PROP_META_BITFIELD)) {
                        // old config was timestamp,bitfield; split them
                        int comma = v.indexOf(',');
                        if (comma > 0 && v.length() > comma + 1) {
                            tprops.put(PROP_META_STAMP, v.substring(0, comma));
                            tprops.put(PROP_META_BITFIELD, v.substring(comma + 1));
                        } else {
                            tprops.put(PROP_META_STAMP, v);
                        } // timestamp only??
                    } else {
                        tprops.put(k, v);
                    }
                } catch (IndexOutOfBoundsException ioobe) {
                    continue;
                }
            }
        }
        // Now write torrent properties directly into metadata
        _metadata = new OrderedProperties();
        for (Map.Entry<String, Properties> e : configs.entrySet()) {
            String b64 = e.getKey();
            Properties props = e.getValue();
            if (props.isEmpty()) {
                continue;
            }
            b64 = b64.replace('$', '=');
            byte[] ih = Base64.decode(b64);
            if (ih == null || ih.length != 20) {
                continue;
            }
            mergeIntoMetadata(ih, props);
        }
        // Save metadata file
        _metadataFile = new File(dir, METADATA_FILE);
        try {
            DataHelper.storeProps(_metadata, _metadataFile);
        } catch (IOException ioe) {
            _log.error("Error storing metadata " + _metadataFile, ioe);
        }
        // now store in new location, minus the zmeta entries
        File newFile = new File(dir, CONFIG_FILE);
        Properties newProps = new OrderedProperties();
        newProps.putAll(oldProps);
        try {
            DataHelper.storeProps(newProps, newFile);
        } catch (IOException ioe) {
            _log.error("Error storing I2PSnark config " + newFile, ioe);
            return dir;
        }
        oldFile.delete();
        if (_log.shouldInfo())
            _log.info("Legacy I2PSnark configuration file migrated from " + oldFile + " to " + dir);
        return dir;
    }

    /** <p>How long to cache a per-torrent config before reloading, covers manual file edits. */
    private static final long CONFIG_CACHE_TTL = 60 * 1000;

    /** <p>Guarded by _configLock. */
    private final Map<SHA1Hash, ConfigCacheEntry> _configCache = new HashMap<>(8);

    /**
     * <p>A cached per-torrent config.
     *
     * @since 0.9.68+
     */
    private static class ConfigCacheEntry {
        /** <p>The config read for one torrent. */
        private final Properties props;
        /** <p>Time the config was read. */
        private final long loaded;

        /**
         * <p>Caches one torrent's config read.
         *
         * @param props the properties that were read
         */
        public ConfigCacheEntry(Properties props) {
            this.props = props;
            loaded = System.currentTimeMillis();
        }
    }

    /**
     * <p>The config for a torrent.
     *
     * @param snark the torrent whose config properties are wanted
     * @return non-null, possibly empty
     * @since 0.9.15
     */
    private Properties getConfig(Snark snark) {
        return getConfig(snark.getInfoHash());
    }

    /**
     * <p>The config for a torrent.
     *
     * @param ih 20-byte infohash
     * @return non-null, possibly empty
     * @since 0.9.15
     */
    private Properties getConfig(byte[] ih) {
        SHA1Hash hash = new SHA1Hash(ih);
        synchronized (_configLock) {
            ConfigCacheEntry ce = _configCache.get(hash);
            if (ce != null && ce.loaded + CONFIG_CACHE_TTL > System.currentTimeMillis()) {
                Properties rv = new OrderedProperties();
                rv.putAll(ce.props);
                return rv;
            }
            Properties rv = new OrderedProperties();
            String prefix = META_PREFIX + I2PSnarkUtil.toHex(ih) + ".";
            for (String key : _metadata.stringPropertyNames()) {
                if (key.startsWith(prefix)) {
                    rv.setProperty(key.substring(prefix.length()), _metadata.getProperty(key));
                }
            }
            _configCache.put(hash, new ConfigCacheEntry(rv));
            return rv;
        }
    }

    /**
     * <p>Build a metadata key for a torrent property.
     *
     * @param ih the 20-byte infohash of the torrent the property belongs to
     * @param prop the property name to store under that torrent's prefix
     * @return the flat metadata key: META_PREFIX, the hex infohash and prop,
     *         joined with dots
     * @since 0.9.71+
     */
    private static String metaKey(byte[] ih, String prop) {
        return META_PREFIX + I2PSnarkUtil.toHex(ih) + "." + prop;
    }

    /**
     * <p>Load the metadata file into _metadata.
     * Called once at startup, under _configLock.
     *
     * @since 0.9.71+
     */
    private void loadMetadata() {
        _metadata = new OrderedProperties();
        if (_metadataFile.exists()) {
            try {
                DataHelper.loadProps(_metadata, _metadataFile);
            } catch (IOException ioe) {
                _log.error("Error loading metadata " + _metadataFile, ioe);
            }
            stripDeprecatedKeys();
        }
    }

    /**
     * <p>Remove deprecated per-torrent keys from metadata.
     * preserveFileNames is now global; inOrder was removed entirely.
     *
     * @since 0.9.71+
     */
    private void stripDeprecatedKeys() {
        List<Object> toRemove = null;
        for (Object key : _metadata.keySet()) {
            String s = (String) key;
            if (s.endsWith("." + DEPRECATED_PRESERVE_FILE_NAMES)
                || s.endsWith("." + DEPRECATED_IN_ORDER)) {
                if (toRemove == null) toRemove = new ArrayList<>(4);
                toRemove.add(key);
            }
        }
        if (toRemove != null) {
            for (Object key : toRemove) {
                _metadata.remove(key);
            }
        }
    }

    /**
     * <p>Shortest spacing between two full rewrites of the metadata file, in ms. A
     * lookup torrent mutates the metadata when it starts and again when it is
     * purged, and the file is one serialization of every torrent's config, so
     * without a floor a burst of lookups rewrites the whole file every couple of
     * seconds.
     */
    static final long METADATA_SAVE_MIN_INTERVAL_MS = 30 * 1000;

    /**
     * <p>Decide whether a metadata mutation writes the file on the spot or leaves it to
     * the queued write. The first mutation of a burst writes at once, so a lone
     * change is durable immediately; later mutations inside the interval are covered
     * by one trailing write, which is what a lookup purge storm needs.
     *
     * @param now the current time in ms
     * @param lastWrite when the file was last written, 0 before the first write
     * @param queued whether a trailing write is already scheduled
     * @param minInterval the shortest spacing two full rewrites may have, in ms
     * @return true to write the file now, false to leave it to the queued write
     * @since 0.9.72+
     */
    static boolean writeMetadataNow(long now, long lastWrite, boolean queued, long minInterval) {
        return !queued && now - lastWrite >= minInterval;
    }

    /**
     * <p>Record a metadata mutation: write the file now, or leave it dirty for the
     * trailing write scheduled here.
     * Called under _configLock after every mutation.
     *
     * @since 0.9.71+
     */
    private void saveMetadata() {
        long now = _context.clock().now();
        if (writeMetadataNow(now, _metadataWritten, _metadataSave != null,
                             METADATA_SAVE_MIN_INTERVAL_MS)) {
            _metadataWritten = now;
            writeMetadata();
            return;
        }
        _metadataDirty = true;
        if (_metadataSave != null) {
            return;
        }
        try {
            _metadataSave = _snarkScheduler.schedule(this::writeDirtyMetadata,
                                                     METADATA_SAVE_MIN_INTERVAL_MS,
                                                     TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ree) {
            // Snark is shutting down, so nothing will run the queued write; do it
            // here rather than lose the change
            _metadataSave = null;
            _metadataDirty = false;
            _metadataWritten = now;
            writeMetadata();
        }
    }

    /**
     * <p>Write the metadata file if a mutation left it dirty, and clear the queued flag
     * first so a mutation made during the write schedules the next write. Runs on
     * Snark's own scheduler rather than SimpleTimer2 for the reason given at
     * {@link #_snarkScheduler}: this takes the config lock and does disk I/O.
     */
    private void writeDirtyMetadata() {
        synchronized (_configLock) {
            _metadataSave = null;
            if (!_metadataDirty) {
                return;
            }
            _metadataDirty = false;
            _metadataWritten = _context.clock().now();
            writeMetadata();
        }
    }

    /**
     * <p>Write the whole metadata file out. Called with _configLock held.
     */
    private void writeMetadata() {
        try {
            DataHelper.storeProps(_metadata, _metadataFile);
        } catch (IOException ioe) {
            _log.error("Saving the torrent metadata failed -> Keeping the in-memory copy"
                       + " * File: " + _metadataFile, ioe);
        }
    }

    /**
     * <p>Migrate per-torrent config files into the single metadata file.
     * One-time operation at startup: scans sX/ subdirs and flat/grouped
     * files, merges them into _metadata, then deletes the old files.
     *
     * @since 0.9.71+
     */
    private void migrateToMetadata() {
        if (_metadataFile.exists() && _metadata.size() > 0) {
            return;
        }
        int migrated = 0;
        // Scan legacy B64 subdirs
        for (int i = 0; i < B64.length(); i++) {
            File subdir = new File(_configDir, SUBDIR_PREFIX + B64.charAt(i));
            if (!subdir.isDirectory()) {
                continue;
            }
            File[] configs = subdir.listFiles();
            if (configs == null) {
                continue;
            }
            for (File f : configs) {
                if (!f.isFile() || !f.getName().endsWith(CONFIG_FILE_SUFFIX)) {
                    continue;
                }
                SHA1Hash ih = configFileToInfoHash(f);
                if (ih == null) {
                    continue;
                }
                Properties props = new Properties();
                try {
                    I2PSnarkUtil.loadProps(props, f);
                } catch (IOException ioe) {
                    continue;
                }
                mergeIntoMetadata(ih.getData(), props);
                migrated++;
                // Move comment file if present
                moveCommentFile(f, ih.getData());
                f.delete();
            }
            String[] remaining = subdir.list();
            if (remaining != null && remaining.length == 0) {
                subdir.delete();
            }
        }
        // Scan flat/grouped .config files directly in _configDir or subdirs
        scanForConfigFiles(_configDir, migrated);
        if (migrated > 0) {
            synchronized (_configLock) {
                saveMetadata();
            }
            if (_log.shouldInfo())
                _log.info("Migrated " + migrated + " torrent config files to metadata");
        }
    }

    /**
     * <p>Recursively scan for .config files and migrate them.
     * Skips the root config dir itself (only scans children).
     *
     * @param dir the directory to scan, its subdirectories included
     * @param migrated count of files migrated so far, threaded through the recursion
     * @return the running total of migrated files, including those found in dir
     * @since 0.9.71+
     */
    private int scanForConfigFiles(File dir, int migrated) {
        File[] children = dir.listFiles();
        if (children == null) {
            return migrated;
        }
        for (File f : children) {
            if (f.isDirectory()) {
                migrated = scanForConfigFiles(f, migrated);
            } else if (f.isFile() && f.getName().endsWith(CONFIG_FILE_SUFFIX)
                       && !f.getName().equals(CONFIG_FILE)) {
                // Try to extract infohash from the infohash property
                Properties props = new Properties();
                try {
                    I2PSnarkUtil.loadProps(props, f);
                } catch (IOException ioe) {
                    continue;
                }
                String hex = props.getProperty("infohash");
                SHA1Hash ih = null;
                if (hex != null && hex.length() == 40) {
                    byte[] ihBytes = new byte[20];
                    try {
                        for (int j = 0; j < 20; j++) {
                            ihBytes[j] = (byte) (Integer.parseInt(hex.substring(j * 2, (j * 2) + 2), 16) & 0xff);
                        }
                        ih = new SHA1Hash(ihBytes);
                    } catch (NumberFormatException nfe) {
                        // fall through
                    }
                }
                if (ih == null) {
                    ih = configFileToInfoHash(f);
                }
                if (ih != null && !_metadata.containsKey(metaKey(ih.getData(), PROP_META_RUNNING))) {
                    mergeIntoMetadata(ih.getData(), props);
                    migrated++;
                    moveCommentFile(f, ih.getData());
                }
                f.delete();
            }
        }
        return migrated;
    }

    /**
     * <p>Merge per-torrent properties into _metadata.
     *
     * @param ih the 20-byte infohash of the torrent the properties belong to
     * @param props the per-torrent properties to copy in; the internal infohash
     *              key and the deprecated keys are skipped
     * @since 0.9.71+
     */
    private void mergeIntoMetadata(byte[] ih, Properties props) {
        String prefix = META_PREFIX + I2PSnarkUtil.toHex(ih) + ".";
        for (String key : props.stringPropertyNames()) {
            // Don't store internal migration keys
            if (key.equals("infohash")) {
                continue;
            }
            // Skip deprecated per-torrent keys (preserveFileNames is global, inOrder removed)
            if (key.equals(DEPRECATED_PRESERVE_FILE_NAMES) || key.equals(DEPRECATED_IN_ORDER)) {
                continue;
            }
            _metadata.setProperty(prefix + key, props.getProperty(key));
        }
    }

    /**
     * <p>Move a comment file from legacy/subdir location to config dir root.
     *
     * @param configConf the legacy config file whose companion comment file is moved
     * @param ih the 20-byte infohash, unused: the comment name comes from the file name
     * @since 0.9.71+
     */
    private void moveCommentFile(File configConf, byte[] ih) {
        String baseName = configConf.getName();
        if (!baseName.endsWith(CONFIG_FILE_SUFFIX)) {
            return;
        }
        String commentName = baseName.substring(0,
                baseName.length() - CONFIG_FILE_SUFFIX.length())
                + COMMENT_FILE_SUFFIX;
        File oldComment = new File(configConf.getParentFile(), commentName);
        if (oldComment.exists()) {
            File newComment = new File(_configDir, commentName);
            FileUtil.rename(oldComment, newComment);
        }
    }

    /**
     * <p>The comment file for a torrent, stored alongside the config.
     *
     * @param ih 20-byte infohash
     * @return the path the comment file would be at, whether or not it exists
     * @since 0.9.31
     */
    private File commentFile(byte[] ih) {
        String hex = I2PSnarkUtil.toHex(ih);
        return new File(_configDir, hex + COMMENT_FILE_SUFFIX);
    }

    /**
     * <p>The comments for a torrent.
     *
     * @return null if none
     * @since 0.9.31
     */
    @Override
    public CommentSet getSavedComments(Snark snark) {
        File com = commentFile(snark.getInfoHash());
        if (com.exists()) {
            try {
                return new CommentSet(com);
            } catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Reading a torrent's comments failed -> Starting with no comments" +
                              "\n* File: " + com + SnarkLogFormatter.error(ioe));
            }
        }
        return null;
    }

    /**
     * <p>Save the comments for a torrent. Caller must synchronize on comments.
     *
     * @param comments non-null
     * @since 0.9.31
     */
    @Override
    public void locked_saveComments(Snark snark, CommentSet comments) {
        File com = commentFile(snark.getInfoHash());
        try {
            comments.save(com);
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {
                _log.warn("Comment save error -> " + DataHelper.messageOf(ioe));
            }
        }
    }

    /**
     * <p>Extract the info hash from a config file name.
     *
     * @param file the config file whose name is the hex infohash
     * @return the infohash parsed from the name, null if the name is not 40 hex
     *         digits plus the config suffix
     * @since 0.9.20
     */
    private static SHA1Hash configFileToInfoHash(File file) {
        String name = file.getName();
        if (name.length() != 40 + CONFIG_FILE_SUFFIX.length()
                || !name.endsWith(CONFIG_FILE_SUFFIX)) {
            return null;
        }
        String hex = name.substring(0, 40);
        byte[] ih = new byte[20];
        try {
            for (int i = 0; i < 20; i++) {
                ih[i] = (byte) (Integer.parseInt(hex.substring(i * 2, (i * 2) + 2), 16) & 0xff);
            }
        } catch (NumberFormatException nfe) {
            return null;
        }
        return new SHA1Hash(ih);
    }

    /**
     * <p>The cap for one direction when snark follows the router's own limit instead of its own.
     * A router that publishes no limit for a direction - a standalone snark JVM, or a router set
     * to unlimited - leaves snark's configured cap in place.
     *
     * @param routerKBps the router's limit for that direction, 0 if unlimited, negative if absent
     * @param snarkKBps snark's own configured cap for that direction, in KBps
     * @return the cap to use, in KBps
     * @since 0.9.72+
     */
    static int bwFromRouter(int routerKBps, int snarkKBps) {
        return routerKBps > 0 ? routerKBps : snarkKBps;
    }

    /**
     * <p>Load the config from the given file.
     *
     * @param filename null to set initial defaults
     */
    public void loadConfig(String filename) {
        synchronized (_configLock) {
            locked_loadConfig(filename);
            _trackerProbe.reload(_config);
        }
    }

    /**
     * <p>Load the config from the given file. Caller must hold _configLock.
     *
     * @param filename null to set initial defaults
     */
    private void locked_loadConfig(String filename) {
        if (_config == null) {
            _config = new OrderedProperties();
        }
        if (filename != null) {
            File cfg = new File(filename);
            if (!cfg.isAbsolute()) {
                cfg = new File(_context.getConfigDir(), filename);
            }
            _configDir = migrateConfig(cfg);
            _configFile = new File(_configDir, CONFIG_FILE);
            if (_configFile.exists()) {
                try {
                    DataHelper.loadProps(_config, _configFile);
                } catch (IOException ioe) {
                    _log.error("Error loading I2PSnark config " + _configFile, ioe);
                }
            }
        }
        // now add sane defaults
        if (!_config.containsKey(PROP_I2CP_HOST)) {
            _config.setProperty(PROP_I2CP_HOST, "127.0.0.1");
        }
        if (!_config.containsKey(PROP_I2CP_PORT)) {
            _config.setProperty(PROP_I2CP_PORT, Integer.toString(I2PClient.DEFAULT_LISTEN_PORT));
        }
        if (!_config.containsKey(PROP_I2CP_OPTS)) {
            _config.setProperty(
                    PROP_I2CP_OPTS,
                    "inbound.length=3 outbound.length=3"
                            + " inbound.quantity="
                            + DEFAULT_TUNNEL_QUANTITY
                            + " outbound.quantity="
                            + DEFAULT_TUNNEL_QUANTITY);
        }
        if (!_config.containsKey(PROP_UPLOADERS_TOTAL)) {
            _config.setProperty(PROP_UPLOADERS_TOTAL, "" + Snark.MAX_TOTAL_UPLOADERS);
        }
        if (!_config.containsKey(PROP_DIR)) {
            _config.setProperty(PROP_DIR, _contextName);
        }
        if (!_config.containsKey(PROP_AUTO_START)) {
            _config.setProperty(PROP_AUTO_START, Boolean.toString(DEFAULT_AUTO_START));
        }
        if (!_config.containsKey(PROP_REFRESH_DELAY)) {
            _config.setProperty(PROP_REFRESH_DELAY, Integer.toString(DEFAULT_REFRESH_DELAY_SECS));
        }
        if (!_config.containsKey(PROP_STARTUP_DELAY_MIN)) {
            if (_config.containsKey(PROP_STARTUP_DELAY)) {
                try {
                    // migrate the old single value to a fixed range
                    int old = Integer.parseInt(_config.getProperty(PROP_STARTUP_DELAY));
                    _config.setProperty(PROP_STARTUP_DELAY_MIN, Integer.toString(old));
                    _config.setProperty(PROP_STARTUP_DELAY_MAX, Integer.toString(old));
                    _config.remove(PROP_STARTUP_DELAY);
                } catch (NumberFormatException nfe) { /* fall through to defaults */ }
            }
            if (!_config.containsKey(PROP_STARTUP_DELAY_MIN)) {
                _config.setProperty(PROP_STARTUP_DELAY_MIN, Integer.toString(DEFAULT_STARTUP_DELAY_MIN));
            }
            if (!_config.containsKey(PROP_STARTUP_DELAY_MAX)) {
                _config.setProperty(PROP_STARTUP_DELAY_MAX, Integer.toString(DEFAULT_STARTUP_DELAY_MAX));
            }
        }
        if (!_config.containsKey(PROP_PAGE_SIZE)) {
            _config.setProperty(PROP_PAGE_SIZE, Integer.toString(DEFAULT_PAGE_SIZE));
        }
        if (!_config.containsKey(PROP_THEME)) {
            _config.setProperty(PROP_THEME, DEFAULT_THEME);
        }
        if (!_config.containsKey(PROP_RATINGS)) {
            _config.setProperty(PROP_RATINGS, "true");
        }
        if (!_config.containsKey(PROP_COMMENTS)) {
            _config.setProperty(PROP_COMMENTS, "true");
        }
        if (!_config.containsKey(PROP_COMMENTS_NAME)) {
            _config.setProperty(PROP_COMMENTS_NAME, "");
        }
        if (!_config.containsKey(PROP_COLLAPSE_PANELS)) {
            _config.setProperty(
                    PROP_COLLAPSE_PANELS, Boolean.toString(I2PSnarkUtil.DEFAULT_COLLAPSE_PANELS));
        }
        if (!_config.containsKey(PROP_SHOW_STATUSFILTER)) {
            _config.setProperty(PROP_SHOW_STATUSFILTER, "false");
        }
        if (!_config.containsKey(PROP_ENABLE_LIGHTBOX)) {
            _config.setProperty(PROP_ENABLE_LIGHTBOX, "true");
        }
        if (!_config.containsKey(PROP_UPBW_MAX)) {
            _config.setProperty(PROP_UPBW_MAX, Integer.toString(DEFAULT_MAX_UP_BW));
        }
        if (!_config.containsKey(PROP_DOWNBW_MAX)) {
            _config.setProperty(PROP_DOWNBW_MAX, Integer.toString(DEFAULT_MAX_DOWN_BW));
        }
        if (!_config.containsKey(PROP_BW_FROM_ROUTER)) {
            _config.setProperty(PROP_BW_FROM_ROUTER, "false");
        }
        if (!_config.containsKey(PROP_BAN_DISCARD_RATIO)) {
            _config.setProperty(PROP_BAN_DISCARD_RATIO, DEFAULT_BAN_DISCARD_RATIO);
        }
        if (!_config.containsKey(PROP_BAN_DISCARD_PERIOD)) {
            // One-time migration: configs saved before the discard-ratio ban upgrade
            // persist the old default (false); re-apply the new default.
            _config.setProperty(PROP_BAN_DISCARD_RATIO, DEFAULT_BAN_DISCARD_RATIO);
            _config.setProperty(
                    PROP_BAN_DISCARD_PERIOD, Integer.toString(DEFAULT_BAN_DISCARD_PERIOD));
        }
        // Pipeline tunables. Apply before any PeerState exists so standalone config is honored.
        int minPipe = getInt(PROP_MIN_PIPELINE, PeerState.MIN_PIPELINE);
        int maxPipe = getInt(PROP_MAX_PIPELINE, PeerState.MAX_PIPELINE);
        int chunkSize = getInt(PROP_PARTSIZE, PeerState.PARTSIZE);
        int maxChunk = getInt(PROP_MAX_PARTSIZE, PeerState.MAX_PARTSIZE);
        PeerState.setPipelineParams(minPipe, maxPipe, chunkSize, maxChunk);
        // Upload-side prefetch depth. Applied here for the same reason: before any
        // peer connection has queued a piece.
        PeerConnectionOut.setPrefetchParams(
                getInt(PROP_PREFETCH_INFLIGHT, PeerConnectionOut.MAX_PREFETCH_INFLIGHT),
                getInt(PROP_PREFETCH_THREADS, PeerConnectionOut.MAX_PREFETCH_THREADS));
        updateConfig();
        // Initialize bandwidth from config (not from I2CP detection)
        int maxdown = getInt(PROP_DOWNBW_MAX, DEFAULT_MAX_DOWN_BW);
        int maxup = getInt(PROP_UPBW_MAX, DEFAULT_MAX_UP_BW);
        if (Boolean.parseBoolean(_config.getProperty(PROP_BW_FROM_ROUTER))) {
            // Follow what the router we are connected to is allowed to move instead. The keys
            // are the router's own (FIFOBandwidthRefiller); a standalone snark JVM has neither,
            // and no limit there means snark's own cap stands.
            maxdown = bwFromRouter(
                    _context.getProperty("i2np.bandwidth.inboundKBytesPerSecond", -1), maxdown);
            maxup = bwFromRouter(
                    _context.getProperty("i2np.bandwidth.outboundKBytesPerSecond", -1), maxup);
            if (_log.shouldInfo()) {
                _log.info("Bandwidth limits taken from the router -> Download: "
                          + maxdown + " KB/s * Upload: " + maxup + " KB/s");
            }
        }
        _bwManager.setDownBWLimit(maxdown * 1024L);
        _bwManager.setUpBWLimit(maxup * 1024L);
        _util.setBanDiscardRatio(
                Boolean.parseBoolean(_config.getProperty(PROP_BAN_DISCARD_RATIO)));
        _util.setBanDiscardPeriod(
                getInt(PROP_BAN_DISCARD_PERIOD, DEFAULT_BAN_DISCARD_PERIOD) * (long) 60 * 1000);
    }

    /**
     * <p>Whether themes are applied across all applications.
     *
     * @return the universal theming
     * @since 0.9.31
     */
    public boolean getUniversalTheming() {
        return _context.getBooleanProperty(RC_PROP_UNIVERSAL_THEMING);
    }

    /**
     * <p>The current theme for this web interface.
     *
     * @return String -- the current theme
     */
    public String getTheme() {
        String theme;
        if (getUniversalTheming()) {
            // Fetch console theme option (or use our default if it doesn't exist)
            theme = _context.getProperty(RC_PROP_THEME, DEFAULT_THEME);
            String[] themes = getThemes();
            boolean themeExists = false;
            for (int i = 0; i < themes.length; i++) { // Ensure that theme exists
                if (themes[i].equals(theme)) {
                    themeExists = true;
                    break;
                }
            }
            if (!themeExists) {
                // Since the default is not "light", explicitly check if universal theme is
                // "classic"
                if (theme.equals("classic")) {
                    theme = "light";
                } else {
                    theme = DEFAULT_THEME;
                }
                _config.setProperty(PROP_THEME, DEFAULT_THEME);
            }
        } else {
            theme = _config.getProperty(PROP_THEME, DEFAULT_THEME);
        }
        return theme;
    }

    /**
     * <p>All themes available for this web interface.
     *
     * @return String[] -- Array of all the themes found, non-null, unsorted
     */
    public String[] getThemes() {
        String[] themes;
        if (_context.isRouterContext()) {
            File dir = new File(_context.getBaseDir(), "docs/themes/snark");
            FileFilter fileFilter =
                    new FileFilter() {
                        public boolean accept(File file) {
                            return file.isDirectory();
                        }
                    };
            File[] dirnames = dir.listFiles(fileFilter);
            if (dirnames != null) {
                List<String> th = new ArrayList<>(dirnames.length);
                for (int i = 0; i < dirnames.length; i++) {
                    String name = dirnames[i].getName();
                    if (name.equals("images")) {
                        continue;
                    }
                    th.add(name);
                }
                themes = th.toArray(new String[th.size()]);
            } else {
                themes = new String[0];
            }
        } else {
            themes =
                    new String[] {
                        "classic", "dark", "light", "midnight", "ubergine", "vanilla", "zilvero"
                    };
        }
        return themes;
    }

    /**
     * <p>Whether a theme name is one of the available themes. Config ingress
     * only: the value is rendered into a JS string literal and a class
     * attribute, so a name outside the available set must never be stored.
     *
     * @param theme the requested theme name, may be null
     * @param themes the available themes from {@link #getThemes()}
     * @return true if the theme is available and may be stored
     * @since 0.9.72+
     */
    static boolean isAvailableTheme(String theme, String[] themes) {
        if (theme == null) {
            return false;
        }
        for (String t : themes) {
            if (t.equals(theme)) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Call from DirMonitor since {@link #loadConfig(String)} is called before
     * router I2CP is up. We also use this as a test that the router is there for
     * standalone.
     *
     * @return true if we got a response from the router
     */
    private boolean getBWLimit() {
        int[] limits = BWLimits.getBWLimits(_util.getI2CPHost(), _util.getI2CPPort());
        if (limits == null) {
            return false;
        }
        // Bandwidth limits are not updated from I2CP detected values
        // Only user-configured values are used
        return true;
    }

    /** <p>Re-reads the config file if it changed on disk. */
    private void updateConfig() {
        String i2cpHost = _config.getProperty(PROP_I2CP_HOST);
        int i2cpPort = getInt(PROP_I2CP_PORT, I2PClient.DEFAULT_LISTEN_PORT);
        String opts = _config.getProperty(PROP_I2CP_OPTS);
        Map<String, String> i2cpOpts = new HashMap<>();
        if (opts != null) {
            StringTokenizer tok = new StringTokenizer(opts, " ");
            while (tok.hasMoreTokens()) {
                String pair = tok.nextToken();
                int split = pair.indexOf('=');
                if (split > 0) {
                    i2cpOpts.put(pair.substring(0, split), pair.substring(split + 1));
                }
            }
        }
        _util.setI2CPConfig(i2cpHost, i2cpPort, i2cpOpts);
        if (_log.shouldInfo()) {
            // the map's own toString is {key=value}; the house form is key: value.
            // The keys stay exactly as the operator wrote them in i2cp.opts, since
            // that is what a reader compares them against, and they are sorted so
            // two runs of the same config print the same line. Each line is capped
            // and the rest wrap - a full set of six options ran to 207 characters
            StringBuilder buf = new StringBuilder(96)
                    .append("Configuring I2PSnark -> I2CP host: ")
                    .append(i2cpHost).append(':').append(i2cpPort);
            int line = buf.length();
            for (Map.Entry<String, String> entry : new TreeMap<>(i2cpOpts).entrySet()) {
                String seg = entry.getKey() + ": " + entry.getValue();
                if (line + 3 + seg.length() > OPT_LINE_LIMIT) {
                    buf.append("\n* ").append(seg);
                    line = 2 + seg.length();
                } else {
                    buf.append(" * ").append(seg);
                    line += 3 + seg.length();
                }
            }
            _log.info(buf.toString());
        }

        _util.setMaxUploaders(getInt(PROP_UPLOADERS_TOTAL, Snark.MAX_TOTAL_UPLOADERS));
        _util.setMaxUpBW(getInt(PROP_UPBW_MAX, DEFAULT_MAX_UP_BW));
        _util.setMaxFilesPerTorrent(
                getInt(PROP_MAX_FILES_PER_TORRENT, DEFAULT_MAX_FILES_PER_TORRENT));
        _util.setShouldPadFiles(parseShouldPadFiles(_config));
        _util.setHideLookups(parseHideLookups(_config));
        int startDelayMin = getInt(PROP_STARTUP_DELAY_MIN, DEFAULT_STARTUP_DELAY_MIN);
        int startDelayMax = getInt(PROP_STARTUP_DELAY_MAX, DEFAULT_STARTUP_DELAY_MAX);
        if (startDelayMax < startDelayMin) {
            int tmp = startDelayMax;
            startDelayMax = startDelayMin;
            startDelayMin = tmp;
        }
        _util.setStartupDelayMin(startDelayMin);
        _util.setStartupDelayMax(startDelayMax);
        _util.setFilesPublic(areFilesPublic());
        _util.setPreallocateFiles(shouldPreallocateFiles());
        _util.setPreserveFileNames(Boolean.parseBoolean(_config.getProperty(PROP_PRESERVE_FILE_NAMES, "false")));
        _util.setOpenTrackers(getListConfig(PROP_OPENTRACKERS, DEFAULT_OPENTRACKERS));
        String useOT = _config.getProperty(PROP_USE_OPENTRACKERS);
        boolean bOT = useOT == null || Boolean.parseBoolean(useOT);
        _util.setUseOpenTrackers(bOT);
        // careful, so we can switch default to true later
        _util.setUseDHT(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_USE_DHT, Boolean.toString(I2PSnarkUtil.DEFAULT_USE_DHT))));
        _util.setRatingsEnabled(Boolean.parseBoolean(_config.getProperty(PROP_RATINGS, "true")));
        _util.setCommentsEnabled(Boolean.parseBoolean(_config.getProperty(PROP_COMMENTS, "true")));
        _util.setCommentsName(_config.getProperty(PROP_COMMENTS_NAME, ""));
        _util.setCollapsePanels(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_COLLAPSE_PANELS,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_COLLAPSE_PANELS))));
        _util.setShowStatusFilter(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_SHOW_STATUSFILTER,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_SHOW_STATUSFILTER))));
        _util.setEnableLightbox(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_ENABLE_LIGHTBOX,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_ENABLE_LIGHTBOX))));
        _util.setEnableLightbox(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_ENABLE_LIGHTBOX,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_ENABLE_LIGHTBOX))));
        _util.setVaryInboundHops(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_VARY_INBOUND_HOPS,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_VARY_INBOUND_HOPS))));
        _util.setVaryOutboundHops(
                Boolean.parseBoolean(
                        _config.getProperty(
                                PROP_VARY_OUTBOUND_HOPS,
                                Boolean.toString(I2PSnarkUtil.DEFAULT_VARY_OUTBOUND_HOPS))));
        _util.setMultiDest(Boolean.parseBoolean(_config.getProperty(PROP_MULTI_DEST, "false")));
        _randomizeStartupDelay = Boolean.parseBoolean(_config.getProperty(PROP_RANDOMIZE_STARTUP, "true"));
        _util.setMaxDest(parseMaxDest(_config.getProperty(PROP_MULTI_DEST_MAX, Integer.toString(DEFAULT_MULTI_DEST_MAX))));
        _util.setClientId(_config.getProperty(PROP_CLIENT_ID, ""));
        _util.setClientIdCandidates(ClientID.parseCandidateList(_config.getProperty(PROP_CLIENT_IDS, "")));

        for (String c : _config.stringPropertyNames()) {
            if (c.startsWith(PROP_API_PREFIX)) {
                String tgt = c.substring(PROP_API_PREFIX.length());
                String key = _config.getProperty(c);
                // we only support one for now
                _util.setAPI(tgt, key);
                break;
            }
        }

        _browserApiEnabled = Boolean.parseBoolean(_config.getProperty(PROP_BROWSER_API, "false"));
        _browserApiHosts = _config.getProperty(PROP_BROWSER_API_HOSTS, "");
        _browserApiHostSet = resolveBrowserApiHosts(_browserApiHosts);

        File dd = getDataDir();

        if (dd.isDirectory()) {
            if (!dd.canWrite()) {
                String msg = _t("No write permissions for data directory") + ": " + dd;
                addMessageAndPrint(msg);
            }
        } else {
            if (!dd.mkdirs()) {
                String msg = _t("Data directory cannot be created") + ": " + dd;
                addMessageAndPrint(msg);
            }
        }

        String tempDir = validateTempDir(getTempDirProp());
        // Apply to new storages via the util, like the other config options
        _util.setTempDirProp(tempDir);
        initTrackerMap();
        initTorrentCreateFilterMap();
    }

    /**
     * <p>Re-reads the entire config file from disk and activates any settings
     * that differ from the applied ones, so edits to i2psnark.config take
     * effect without a restart. Called by the directory monitor on its
     * periodic scan. Changed values are re-applied through the same
     * {@link #updateConfig()} path used at startup. Settings removed from the file
     * keep their current value.
     *
     * @since 0.9.71+
     */
    private void rereadConfig() {
        if (_configFile == null || !_configFile.exists()) {
            return;
        }
        Properties props = new OrderedProperties();
        try {
            DataHelper.loadProps(props, _configFile);
        } catch (IOException ioe) {
            _log.error("Error re-reading I2PSnark config " + _configFile, ioe);
            return;
        }
        synchronized (_configLock) {
            boolean differs = false;
            for (String key : props.stringPropertyNames()) {
                if (!props.getProperty(key).equals(_config.getProperty(key))) {
                    differs = true;
                    break;
                }
            }
            if (!differs) {
                return;
            }
            _config.putAll(props);
            updateConfig();
            PeerState.setPipelineParams(
                    getInt(PROP_MIN_PIPELINE, PeerState.MIN_PIPELINE),
                    getInt(PROP_MAX_PIPELINE, PeerState.MAX_PIPELINE),
                    getInt(PROP_PARTSIZE, PeerState.PARTSIZE),
                    getInt(PROP_MAX_PARTSIZE, PeerState.MAX_PARTSIZE));
            PeerConnectionOut.setPrefetchParams(
                    getInt(PROP_PREFETCH_INFLIGHT, PeerConnectionOut.MAX_PREFETCH_INFLIGHT),
                    getInt(PROP_PREFETCH_THREADS, PeerConnectionOut.MAX_PREFETCH_THREADS));
        }
    }

    /**
     * <p>Parses the {@link #PROP_SHOULD_PAD_FILES} value from the given
     * properties, applying the default when absent or unparsable.
     *
     * @param props the config properties
     * @return whether BEP 47 padding files are added to new torrents
     * @since 0.9.71+
     */
    static boolean parseShouldPadFiles(Properties props) {
        return Boolean.parseBoolean(
                props.getProperty(PROP_SHOULD_PAD_FILES, DEFAULT_SHOULD_PAD_FILES));
    }

    /**
     * <p>Parses the {@link #PROP_HIDE_LOOKUPS} value from the given properties,
     * applying the default when absent or unparsable. Pure decision, separated
     * from the config read so it can be pinned by test.
     *
     * @param props the config properties
     * @return whether zzzot metadata lookups are hidden from the torrent list
     * @since 0.9.72+
     */
    static boolean parseHideLookups(Properties props) {
        return Boolean.parseBoolean(
                props.getProperty(PROP_HIDE_LOOKUPS, DEFAULT_HIDE_LOOKUPS));
    }

    /**
     * <p>Reads the {@link #PROP_TEMP_DIR} property, trimming whitespace and
     * stripping surrounding double quotes (so the value may contain spaces).
     * An unset, blank, or quoted-empty value disables the staging feature.
     *
     * @return the staging directory, or null if disabled
     * @since 0.9.71+
     */
    private String getTempDirProp() {
        return cleanTempDirProp(_config.getProperty(PROP_TEMP_DIR));
    }

    /**
     * <p>Trims whitespace and strips surrounding double quotes, so the value may
     * contain spaces. An unset, blank, or quoted-empty value disables the
     * staging feature.
     *
     * @param s the raw configured value, may be null or blank
     * @return the staging directory, or null if disabled
     * @since 0.9.71+
     */
    private static String cleanTempDirProp(String s) {
        if (s != null) {
            s = s.trim();
            while (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
                s = s.substring(1, s.length() - 1).trim();
            }
            if (s.isEmpty()) {
                s = null;
            }
        }
        return s;
    }

    /**
     * <p>Validates the staging directory: creates it if missing, checks write
     * permission, and warns (returning null) when it is unusable.
     *
     * @param tempDir the raw configured value, or null
     * @return the cleaned usable staging directory, or null if disabled or unusable
     * @since 0.9.71+
     */
    private String validateTempDir(String tempDir) {
        String cleaned = cleanTempDirProp(tempDir);
        if (cleaned != null) {
            File td = new File(cleaned);
            if (td.isDirectory()) {
                if (!td.canWrite()) {
                    String msg = _t("No write permissions for temp directory") + ": " + td;
                    addMessageAndPrint(msg);
                    cleaned = null;
                }
            } else if (!td.mkdirs()) {
                String msg = _t("Temp directory cannot be created") + ": " + td;
                addMessageAndPrint(msg);
                cleaned = null;
            }
        }
        return cleaned;
    }

    /**
     * <p>Checks a torrent's target directory is usable.
     *
     * @param torrentDir the directory to check
     * @return the error to show, null if the directory is fine
     */
    private String validateTorrentDir(String torrentDir) {
        if (torrentDir == null || torrentDir.trim().isEmpty()) {
            return null;
        }
        String cleaned = torrentDir.trim();
        File td = new File(cleaned);
        if (td.isDirectory()) {
            if (!td.canWrite()) {
                String msg = _t("No write permissions for torrent directory") + ": " + td;
                addMessageAndPrint(msg);
                return null;
            }
        } else if (!td.mkdirs()) {
            String msg = _t("Torrent directory cannot be created") + ": " + td;
            addMessageAndPrint(msg);
            return null;
        }
        return cleaned;
    }

    /**
     * <p>Reads an int from the config.
     *
     * @param prop the property to read
     * @param defaultVal the value when unset or malformed
     * @return the configured value
     */
    private int getInt(String prop, int defaultVal) {
        String p = _config.getProperty(prop);
        if (p != null) {
            return I2PSnarkUtil.parseInt(p.trim(), defaultVal);
        }
        return defaultVal;
    }

    /**
     * <p>Parse the destination cap, clamping invalid and out-of-range values to zero, which
     * restores one destination per torrent.
     *
     * @param s the raw property value, or null
     * @return a value in [0, MAX_MULTI_DEST]
     */
    private static int parseMaxDest(String s) {
        int rv = 0;
        if (s != null) {
            rv = I2PSnarkUtil.parseInt(s.trim(), 0);
        }
        if (rv < 0 || rv > MAX_MULTI_DEST) {
            rv = 0;
        }
        return rv;
    }

    /**
     * <p>All params may be null or need trimming.
     *
     * @param dataDir absolute path for the data directory, or null to leave it alone;
     *                changing it stops and removes every non-magnet torrent
     * @param filesPublic true to make new data directory files world-readable
     * @param autoStart true to auto-start saved torrents
     * @param refreshDelay seconds between page refreshes, negative to disable,
     *                     or null to leave it alone
     * @param startDelayMin shortest delay before an auto-started torrent in minutes,
     *                      or null to leave it alone
     * @param startDelayMax longest delay before an auto-started torrent in minutes,
     *                      swapped with the minimum if lower, or null to leave it alone
     * @param pageSize torrents listed per page, 5 or more, zero or less for all,
     *                 or null to leave it alone
     * @param i2cpHost I2CP host to connect to, or null to keep the current one
     * @param i2cpPort I2CP port to connect to, or null to keep the current one
     * @param i2cpOpts space-separated "name=value" session options, not null
     * @param upLimit uploader limit summed across all torrents, or null to leave it alone
     * @param upBW upload bandwidth cap in KBps, or null to leave it alone
     * @param downBW download bandwidth cap in KBps, or null to leave it alone
     * @param useOpenTrackers true to announce to the open trackers as backups
     * @param useDHT true to participate in the DHT
     * @param theme theme name to use when universal theming is off, or null to leave it alone
     * @param lang standalone language as "lang_COUNTRY", ignored in router context,
     *             or null to leave it alone
     * @param enableRatings true to collect and show peer ratings
     * @param enableComments true to fetch and show peer comments
     * @param commentName author name for our own comments, or null to clear it
     * @param collapsePanels true to start the page panels collapsed
     * @param showStatusFilter true to show the torrents-page filter bar
     * @param enableLightbox true to load the image lightbox viewer
     * @param enableAddCreate true to keep the add/create forms on every page
     * @param enableVaryInboundHops true to randomize the inbound tunnel hop count
     * @param enableVaryOutboundHops true to randomize the outbound tunnel hop count
     * @param multiDest true to give each torrent a destination of its own
     * @param multiDestMax destination cap in multi-dest mode, zero for one per torrent,
     *                     or null to leave it alone
     * @param randomizeStartup true to stagger batched torrent starts
     * @param apiTarget API target base path, honored only alongside a non-empty apiKey
     * @param apiKey API key, honored only alongside a non-empty apiTarget
     * @param maxFiles ceiling on the files one torrent may contain, at least 1,
     *                 or null to leave it alone
     * @param preallocateFiles true to preallocate storage for new torrents
     * @param tempDir staging directory for incomplete files, or null to disable staging
     * @param torrentDir directory for .torrent files, or null to reset to the data directory
     * @param preserveFileNames true to keep the torrent's own file names
     */
    public void updateConfig(
            String dataDir,
            boolean filesPublic,
            boolean autoStart,
            String refreshDelay,
            String startDelayMin,
            String startDelayMax,
            String pageSize,
            String i2cpHost,
            String i2cpPort,
            String i2cpOpts,
            String upLimit,
            String upBW,
            String downBW,
            boolean useOpenTrackers,
            boolean useDHT,
            String theme,
            String lang,
            boolean enableRatings,
            boolean enableComments,
            String commentName,
            boolean collapsePanels,
            boolean showStatusFilter,
            boolean enableLightbox,
            boolean enableAddCreate,
            boolean enableVaryInboundHops,
            boolean enableVaryOutboundHops,
            boolean multiDest,
            String multiDestMax,
            boolean randomizeStartup,
            String apiTarget,
            String apiKey,
            String maxFiles,
            boolean preallocateFiles,
            String tempDir,
            String torrentDir,
            boolean preserveFileNames) {
        synchronized (_configLock) {
            locked_updateConfig(
                    dataDir,
                    filesPublic,
                    autoStart,
                    refreshDelay,
                    startDelayMin,
                    startDelayMax,
                    pageSize,
                    i2cpHost,
                    i2cpPort,
                    i2cpOpts,
                    upLimit,
                    upBW,
                    downBW,
                    useOpenTrackers,
                    useDHT,
                    theme,
                    lang,
                    enableRatings,
                    enableComments,
                    commentName,
                    collapsePanels,
                    showStatusFilter,
                    enableLightbox,
                    enableAddCreate,
                    enableVaryInboundHops,
                    enableVaryOutboundHops,
                    multiDest,
                    multiDestMax,
                    randomizeStartup,
                    apiTarget,
                    apiKey,
                    maxFiles,
                    preallocateFiles,
                    tempDir,
                    torrentDir,
                    preserveFileNames);
        }
    }

    /**
     * <p>Applies the settings form under the config lock.
     *
     * @param dataDir the new data directory
     * @param filesPublic true to serve files publicly
     * @param autoStart true to start torrents on add
     * @param refreshDelay the UI refresh delay
     * @param startDelayMin the shortest startup delay
     * @param startDelayMax the longest startup delay
     * @param pageSize the torrents per page
     * @param i2cpHost the I2CP host
     * @param i2cpPort the I2CP port
     * @param i2cpOpts the I2CP options
     * @param upLimit the max uploaders
     * @param upBW the upload bandwidth cap
     * @param downBW the download bandwidth cap
     * @param useOpenTrackers true to use opentracker lists
     * @param useDHT true to use DHT
     * @param theme the UI theme
     * @param lang the UI language
     * @param enableRatings true to show ratings
     * @param enableComments true to show comments
     * @param commentName the poster name
     * @param collapsePanels true to start panels collapsed
     * @param showStatusFilter true to show the status filter
     * @param enableLightbox true to enable the lightbox
     * @param enableAddCreate true to enable add and create
     * @param enableVaryInboundHops true to vary inbound hop counts
     * @param enableVaryOutboundHops true to vary outbound hop counts
     * @param multiDest true to allow multiple destinations
     * @param multiDestMax the destination cap
     * @param randomizeStartup true to randomize startup delays
     * @param apiTarget the browser API target
     * @param apiKey the browser API key
     * @param maxFiles the file listing cap
     * @param preallocateFiles true to preallocate space
     * @param tempDir the temporary download directory
     * @param torrentDir the torrent directory
     * @param preserveFileNames true to keep original file names
     */
    private void locked_updateConfig(
            String dataDir,
            boolean filesPublic,
            boolean autoStart,
            String refreshDelay,
            String startDelayMin,
            String startDelayMax,
            String pageSize,
            String i2cpHost,
            String i2cpPort,
            String i2cpOpts,
            String upLimit,
            String upBW,
            String downBW,
            boolean useOpenTrackers,
            boolean useDHT,
            String theme,
            String lang,
            boolean enableRatings,
            boolean enableComments,
            String commentName,
            boolean collapsePanels,
            boolean showStatusFilter,
            boolean enableLightbox,
            boolean enableAddCreate,
            boolean enableVaryInboundHops,
            boolean enableVaryOutboundHops,
            boolean multiDest,
            String multiDestMax,
            boolean randomizeStartup,
            String apiTarget,
            String apiKey,
            String maxFiles,
            boolean preallocateFiles,
            String tempDir,
            String torrentDir,
            boolean preserveFileNames) {
        boolean changed = false;
        boolean interruptMonitor = false;

        if (upLimit != null) {
            int limit = I2PSnarkUtil.parseInt(upLimit.trim(), _util.getMaxUploaders());
            if (limit != _util.getMaxUploaders()) {
                if (limit >= Snark.MIN_TOTAL_UPLOADERS) {
                    _util.setMaxUploaders(limit);
                    changed = true;
                    _config.setProperty(PROP_UPLOADERS_TOTAL, Integer.toString(limit));
                    String msg = _t("Total uploaders limit changed to {0}", limit);
                    addMessageAndPrint(msg);
                } else {
                    String msg = _t("Minimum uploaders limit is {0}", Snark.MIN_TOTAL_UPLOADERS);
                    addMessageAndPrint(msg);
                }
            }
        }
        if (upBW != null) {
            int limit = I2PSnarkUtil.parseInt(upBW.trim(), _util.getMaxUpBW());
            if (limit != _util.getMaxUpBW()) {
                if (limit >= MIN_UP_BW) {
                    _util.setMaxUpBW(limit);
                    _bwManager.setUpBWLimit(limit * 1024L);
                    changed = true;
                    _config.setProperty(PROP_UPBW_MAX, Integer.toString(limit));
                    String msg = _t("Up BW limit changed to {0}KBps", limit);
                    addMessageAndPrint(msg);
                } else {
                    String msg = _t("Minimum up bandwidth limit is {0}KBps", MIN_UP_BW);
                    addMessageAndPrint(msg);
                }
            }
        }
        if (downBW != null) {
            int limit = I2PSnarkUtil.parseInt(downBW.trim(), (int) (_bwManager.getDownBWLimit() / 1024));
            if (limit != _bwManager.getDownBWLimit() / 1024) {
                if (limit >= MIN_DOWN_BW) {
                    _bwManager.setDownBWLimit(limit * 1024L);
                    _config.setProperty(PROP_DOWNBW_MAX, Integer.toString(limit));
                    changed = true;
                    String msg = _t("Maximum download speed changed to {0}KB/s", limit);
                    addMessageAndPrint(msg);
                } else {
                    String msg = _t("Download speed limit is {0}KB/s", MIN_DOWN_BW);
                    addMessageAndPrint(msg);
                }
            }
        }

        String restart =
                _t(
                        "Note: You may need to stop and restart your torrents or restart I2PSnark"
                            + " in order to effect this change.");

        if (_util.enableVaryInboundHops() != enableVaryInboundHops) {
            _config.setProperty(PROP_VARY_INBOUND_HOPS, Boolean.toString(enableVaryInboundHops));
            if (enableVaryInboundHops) {
                addMessage(_t("Enabled +0/1 tunnel hop randomization on Inbound tunnels"));
            } else {
                addMessage(_t("Disabled tunnel hop randomization on Inbound tunnels"));
            }
            addMessage(restart);
            _util.setEnableVaryInboundHops(enableVaryInboundHops);
            changed = true;
        }

        if (_util.enableVaryOutboundHops() != enableVaryOutboundHops) {
            _config.setProperty(PROP_VARY_OUTBOUND_HOPS, Boolean.toString(enableVaryOutboundHops));
            if (enableVaryOutboundHops) {
                addMessage(_t("Enabled +0/1 tunnel hop randomization on Outbound tunnels"));
            } else {
                addMessage(_t("Disabled tunnel hop randomization on Outbound tunnels"));
            }
            addMessage(restart);
            _util.setEnableVaryOutboundHops(enableVaryOutboundHops);
            changed = true;
        }

        if (_util.getMultiDest() != multiDest) {
            _config.setProperty(PROP_MULTI_DEST, Boolean.toString(multiDest));
            if (multiDest) {
                addMessage(_t("Enabled a separate destination for each torrent"));
            } else {
                addMessage(_t("Disabled a separate destination for each torrent"));
            }
            addMessage(restart);
            _util.setMultiDest(multiDest);
            changed = true;
        }

        if (multiDestMax != null) {
            int maxDest = parseMaxDest(multiDestMax);
            if (maxDest != _util.getMaxDest()) {
                _util.setMaxDest(maxDest);
                changed = true;
                _config.setProperty(PROP_MULTI_DEST_MAX, Integer.toString(maxDest));
                if (maxDest > 0) {
                    addMessage(_t("Maximum destinations changed to {0}", maxDest));
                } else {
                    addMessage(_t("Unlimited destinations restored (one per torrent)"));
                }
                addMessage(restart);
            }
        }

        if (_randomizeStartupDelay != randomizeStartup) {
            _config.setProperty(PROP_RANDOMIZE_STARTUP, Boolean.toString(randomizeStartup));
            if (randomizeStartup) {
                addMessage(_t("Enabled randomizing torrent start times"));
            } else {
                addMessage(_t("Disabled randomizing torrent start times"));
            }
            addMessage(restart);
            _randomizeStartupDelay = randomizeStartup;
            changed = true;
        }

        if (startDelayMin != null && _context.isRouterContext()) {
            int min = I2PSnarkUtil.parseInt(startDelayMin.trim(), _util.getStartupDelayMin());
            int max = _util.getStartupDelayMax();
            if (startDelayMax != null) {
                max = I2PSnarkUtil.parseInt(startDelayMax.trim(), max);
            }
            if (max < min) {
                int tmp = max;
                max = min;
                min = tmp;
            }
            if (min != _util.getStartupDelayMin() || max != _util.getStartupDelayMax()) {
                _util.setStartupDelayMin(min);
                _util.setStartupDelayMax(max);
                changed = true;
                _config.setProperty(PROP_STARTUP_DELAY_MIN, Integer.toString(min));
                _config.setProperty(PROP_STARTUP_DELAY_MAX, Integer.toString(max));
                _config.remove(PROP_STARTUP_DELAY);
                String msg =
                        _t(
                                "Startup delay range changed to {0} - {1}",
                                DataHelper.formatDuration2(min * (60L * 1000)),
                                DataHelper.formatDuration2(max * (60L * 1000)));
                addMessageNoEscape(msg);
            }
        }

        if (refreshDelay != null) {
            int secs = I2PSnarkUtil.parseInt(refreshDelay.trim(), getRefreshDelaySeconds());
            if (secs != getRefreshDelaySeconds()) {
                changed = true;
                _config.setProperty(PROP_REFRESH_DELAY, Integer.toString(secs));
                if (secs >= 0) {
                    String msg =
                            _t(
                                    "Refresh time changed to {0}",
                                    DataHelper.formatDuration2(secs * 1000L));
                    addMessageNoEscapeAndPrint(msg);
                } else {
                    String msg = _t("Refresh disabled");
                    addMessageAndPrint(msg);
                }
            }
        }

        if (pageSize != null) {
            int size = I2PSnarkUtil.parseInt(pageSize.trim(), getPageSize());
            if (size <= 0) {
                size = 999999;
            } else if (size < 5) {
                size = 5;
            }
            if (size != getPageSize()) {
                changed = true;
                pageSize = Integer.toString(size);
                _config.setProperty(PROP_PAGE_SIZE, pageSize);
                addMessage(_t("Page size changed to {0}", pageSize));
            }
        }

        // set this before we check the data dir
        if (areFilesPublic() != filesPublic) {
            _config.setProperty(PROP_FILES_PUBLIC, Boolean.toString(filesPublic));
            _util.setFilesPublic(filesPublic);
            if (filesPublic) {
                String msg = _t("New files will be publicly readable");
                addMessageAndPrint(msg);
            } else {
                String msg = _t("New files will not be publicly readable");
                addMessageAndPrint(msg);
            }
            changed = true;
        }

        if (dataDir != null && !dataDir.equals(getDataDir().getAbsolutePath())) {
            dataDir = DataHelper.stripHTML(dataDir.trim());
            File dd = areFilesPublic() ? new File(dataDir) : new SecureDirectory(dataDir);
            if (_util.connected()) {
                addMessage(_t("Stop all torrents before changing data directory"));
            } else if (!dd.isAbsolute()) {
                addMessage(_t("Data directory must be an absolute path") + ": " + dataDir);
            } else if (!dd.exists() && !dd.mkdirs()) {
                String msg = _t("Data directory cannot be created") + ": " + dataDir;
                addMessageAndPrint(msg);
            } else if (!dd.isDirectory()) {
                String msg = _t("Not a directory") + ": " + dataDir;
                addMessageAndPrint(msg);
            } else if (!dd.canRead()) {
                String msg = _t("Unreadable") + ": " + dataDir;
                addMessageAndPrint(msg);
            } else {
                if (!dd.canWrite()) {
                    String msg = _t("No write permissions for data directory") + ": " + dataDir;
                    addMessageAndPrint(msg);
                }
                changed = true;
                interruptMonitor = true;
                synchronized (_snarks) {
                    for (Snark snark : _snarks.values()) {
                        // leave magnets alone, remove everything else
                        if (snark.getMetaInfo() != null) {
                            stopTorrent(snark, true);
                        }
                    }
                    _config.setProperty(PROP_DIR, dataDir);
                }
                String msg = _t("Data directory changed to {0}", dataDir);
                addMessageAndPrint(msg);
            }
        }

        // Standalone (app context) language.
        // lang will generally be null since it is hidden from the form if in router context.
        if (lang != null
                && !_context.isRouterContext()
                && lang.length() >= 2
                && lang.length() <= 6) {
            int under = lang.indexOf('_');
            String nlang;
            String ncountry;
            if (under > 0 && lang.length() > under + 1) {
                nlang = lang.substring(0, under);
                ncountry = lang.substring(under + 1);
            } else {
                nlang = lang;
                ncountry = "";
            }
            String olang = _config.getProperty(PROP_LANG);
            String ocountry = _config.getProperty(PROP_COUNTRY);
            if (!nlang.equals(olang) || !ncountry.equals(ocountry)) {
                changed = true;
                _config.setProperty(PROP_LANG, nlang);
                _config.setProperty(PROP_COUNTRY, ncountry);
                Translate.setLanguage(nlang, ncountry);
            }
        }

        // Start of I2CP stuff.
        // i2cpHost will generally be null since it is hidden from the form if in router context.
        int oldI2CPPort = _util.getI2CPPort();
        String oldI2CPHost = _util.getI2CPHost();
        int port = oldI2CPPort;
        if (i2cpPort != null) {
            port = I2PSnarkUtil.parseInt(i2cpPort, oldI2CPPort);
        }

        Map<String, String> opts = new HashMap<>();
        i2cpOpts = DataHelper.stripHTML(i2cpOpts);
        StringTokenizer tok = new StringTokenizer(i2cpOpts, " \t\n");
        while (tok.hasMoreTokens()) {
            String pair = tok.nextToken();
            int split = pair.indexOf('=');
            if (split > 0) {
                opts.put(pair.substring(0, split), pair.substring(split + 1));
            }
        }
        Map<String, String> oldOpts = new HashMap<>();
        String oldI2CPOpts = _config.getProperty(PROP_I2CP_OPTS);
        if (oldI2CPOpts == null) oldI2CPOpts = "";
        tok = new StringTokenizer(oldI2CPOpts, " \t\n");
        while (tok.hasMoreTokens()) {
            String pair = tok.nextToken();
            int split = pair.indexOf('=');
            if (split > 0) {
                oldOpts.put(pair.substring(0, split), pair.substring(split + 1));
            }
        }

        boolean reconnect =
                i2cpHost != null
                        && !i2cpHost.trim().isEmpty()
                        && port > 0
                        && (port != _util.getI2CPPort() || !oldI2CPHost.equals(i2cpHost));
        if (reconnect || !oldOpts.equals(opts)) {
            boolean snarksActive = false;
            if (reconnect) {
                for (Snark snark : _snarks.values()) {
                    if (!snark.isStopped()) {
                        snarksActive = true;
                        break;
                    }
                }
            }
            if (_log.shouldDebug()) {
                _log.debug("Reconfiguring the I2CP connection -> Host: " + i2cpHost +
                           " * Port: " + port +
                           "\n* Opts: " + opts + " * Old opts: " + oldOpts);
            }
            if (snarksActive) {
                Properties p = new Properties();
                p.putAll(opts);
                _util.setI2CPConfig(i2cpHost, port, p);
                _util.setVaryInboundHops(enableVaryInboundHops);
                _util.setVaryOutboundHops(enableVaryOutboundHops);
                int max = getInt(PROP_UPBW_MAX, DEFAULT_MAX_UP_BW);
                _util.setMaxUpBW(max);
                _bwManager.setUpBWLimit(max * 1024L);
                String msg =
                        _t("I2CP and tunnel changes will take effect after stopping all torrents");
                addMessageAndPrint(msg);
            } else if (!reconnect) {
                // The usual case, the other two are if not in router context
                _config.setProperty(PROP_I2CP_OPTS, i2cpOpts.trim());
                String msg = _t("I2CP options changed to: {0}", i2cpOpts);
                addMessageAndPrint(msg);
                _util.setI2CPConfig(oldI2CPHost, oldI2CPPort, opts);
            } else {
                // Won't happen, I2CP host/port, are hidden in the GUI if in router context
                if (_util.connected()) {
                    _util.disconnect();
                    String msg = _t("Disconnecting old I2CP destination");
                    addMessageAndPrint(msg);
                }
                String msg =
                        _t("I2CP options changed to: {0}", i2cpHost + ':' + port + ' ' + i2cpOpts);
                addMessageAndPrint(msg);
                _util.setI2CPConfig(i2cpHost, port, opts);
                int max = getInt(PROP_UPBW_MAX, DEFAULT_MAX_UP_BW);
                _util.setMaxUpBW(max);
                _bwManager.setUpBWLimit(max * 1024L);
                boolean ok = _util.connect();
                if (!ok) {
                    msg =
                            _t(
                                    "Unable to connect with the new settings, reverting to the old"
                                        + " I2CP settings");
                    addMessageAndPrint(msg);
                    _util.setI2CPConfig(oldI2CPHost, oldI2CPPort, oldOpts);
                    ok = _util.connect();
                    if (!ok) {
                        msg = _t("Unable to reconnect with the old settings!");
                        addMessageAndPrint(msg);
                    }
                } else {
                    msg = _t("Reconnected on the new I2CP destination");
                    addMessageAndPrint(msg);
                    _config.setProperty(PROP_I2CP_HOST, i2cpHost.trim());
                    _config.setProperty(PROP_I2CP_PORT, "" + port);
                    _config.setProperty(PROP_I2CP_OPTS, i2cpOpts.trim());
                    // no PeerAcceptors/I2PServerSockets to deal with, since all snarks are inactive
                    for (Snark snark : _snarks.values()) {
                        if (snark.restartAcceptor()) {
                            msg = _t("I2CP listener restarted for \"{0}\"", snark.getBaseName());
                            addMessageAndPrint(msg);
                            // this is the common ConnectionAcceptor, so we only need to do it once
                            break;
                        }
                    }
                }
            }
            changed = true;
        } // reconnect || changed options

        if (shouldAutoStart() != autoStart) {
            _config.setProperty(PROP_AUTO_START, Boolean.toString(autoStart));
            if (autoStart) {
                addMessage(_t("Enabled autostart"));
            } else {
                addMessage(_t("Disabled autostart"));
            }
            changed = true;
        }

        if (_util.shouldUseOpenTrackers() != useOpenTrackers) {
            _config.setProperty(PROP_USE_OPENTRACKERS, useOpenTrackers + "");
            String msg;
            if (useOpenTrackers) {
                msg = _t("Enabled open trackers - torrent restart required to take effect.");
                addMessageAndPrint(msg);
            } else {
                msg = _t("Disabled open trackers - torrent restart required to take effect.");
                addMessageAndPrint(msg);
            }
            _util.setUseOpenTrackers(useOpenTrackers);
            changed = true;
        }

        if (_util.shouldUseDHT() != useDHT) {
            _config.setProperty(PROP_USE_DHT, Boolean.toString(useDHT));
            if (useDHT) {
                addMessage(_t("Enabled DHT."));
            } else {
                addMessage(_t("Disabled DHT."));
            }
            if (_util.connected()) {
                String msg = _t("DHT change requires tunnel shutdown and reopen") + ".";
                addMessageAndPrint(msg);
            }
            _util.setUseDHT(useDHT);
            changed = true;
        }

        if (_util.ratingsEnabled() != enableRatings) {
            _config.setProperty(PROP_RATINGS, Boolean.toString(enableRatings));
            if (enableRatings) {
                addMessage(_t("Enabled Ratings."));
            } else {
                addMessage(_t("Disabled Ratings."));
            }
            _util.setRatingsEnabled(enableRatings);
            changed = true;
        }

        if (_util.commentsEnabled() != enableComments) {
            _config.setProperty(PROP_COMMENTS, Boolean.toString(enableComments));
            if (enableComments) {
                addMessage(_t("Enabled Comments."));
            } else {
                addMessage(_t("Disabled Comments."));
            }
            _util.setCommentsEnabled(enableComments);
            changed = true;
        }
        if (commentName == null) {
            commentName = "";
        } else {
            commentName = COMMENT_CLEANUP.matcher(commentName.trim()).replaceAll("");
            if (commentName.length() > Comment.MAX_NAME_LEN) {
                commentName = commentName.substring(0, Comment.MAX_NAME_LEN);
            }
        }
        if (!_util.getCommentsName().equals(commentName)) {
            _config.setProperty(PROP_COMMENTS_NAME, commentName);
            addMessage(_t("Comments name set to {0}.", '"' + commentName + '"'));
            _util.setCommentsName(commentName);
            changed = true;
        }

        if (theme != null && isAvailableTheme(theme, getThemes())) {
            if (!theme.equals(_config.getProperty(PROP_THEME))) {
                _config.setProperty(PROP_THEME, theme);
                changed = true;
            }
        }

        if (_util.collapsePanels() != collapsePanels) {
            _config.setProperty(PROP_COLLAPSE_PANELS, Boolean.toString(collapsePanels));
            if (collapsePanels) {
                addMessage(_t("Collapsible panels enabled."));
            } else {
                addMessage(_t("Collapsible panels disabled."));
            }
            _util.setCollapsePanels(collapsePanels);
            changed = true;
        }

        if (_util.showStatusFilter() != showStatusFilter) {
            _config.setProperty(PROP_SHOW_STATUSFILTER, Boolean.toString(showStatusFilter));
            if (getRefreshDelaySeconds() > 0) {
                if (showStatusFilter) {
                    addMessage(_t("Torrent filter bar enabled."));
                } else {
                    addMessage(_t("Torrent filter bar disabled."));
                }
                _util.setShowStatusFilter(showStatusFilter);
                changed = true;
            }
        }

        if (_util.enableLightbox() != enableLightbox) {
            _config.setProperty(PROP_ENABLE_LIGHTBOX, Boolean.toString(enableLightbox));
            if (enableLightbox) {
                addMessage(_t("Lightbox enabled for image thumbnails."));
            } else {
                addMessage(_t("Lightbox disabled for image thumbnails."));
            }
            _util.setEnableLightbox(enableLightbox);
            changed = true;
        }

        if (_util.enableAddCreate() != enableAddCreate) {
            _config.setProperty(PROP_ENABLE_ADDCREATE, Boolean.toString(enableAddCreate));
            if (enableAddCreate) {
                addMessage(_t("Add and Create sections enabled on all torrent listing pages."));
            } else {
                addMessage(
                        _t(
                                "Add and Create sections to display only on first page of multipage"
                                    + " torrent listing pages."));
            }
            _util.setEnableAddCreate(enableAddCreate);
            changed = true;
        }

        if (apiKey != null && !apiKey.isEmpty() && apiTarget != null && !apiTarget.isEmpty()) {
            apiKey = DataHelper.stripHTML(apiKey.trim());
            apiTarget = DataHelper.stripHTML(apiTarget.trim());
            String oldk = _util.getAPIKey();
            String oldt = _util.getAPITarget();
            if (!apiKey.equals(oldk) || !apiTarget.equals(oldt)) {
                _config.setProperty(PROP_API_PREFIX + apiTarget, apiKey);
                _util.setAPI(apiTarget, apiKey);
                addMessage(_t("API key updated."));
                changed = true;
            }
        }

        if (_util.getPreallocateFiles() != preallocateFiles) {
            _config.setProperty(PROP_PREALLOCATE_FILES, Boolean.toString(preallocateFiles));
            _util.setPreallocateFiles(preallocateFiles);
            if (preallocateFiles) {
                addMessage(_t("Preallocate files for new torrents enabled."));
            } else {
                addMessage(_t("Preallocate files for new torrents disabled."));
            }
            changed = true;
        }

        if (_util.getPreserveFileNames() != preserveFileNames) {
            _config.setProperty(PROP_PRESERVE_FILE_NAMES, Boolean.toString(preserveFileNames));
            _util.setPreserveFileNames(preserveFileNames);
            if (preserveFileNames) {
                addMessage(_t("Preserve original file names enabled."));
            } else {
                addMessage(_t("Preserve original file names disabled."));
            }
            changed = true;
        }

        if (maxFiles != null) {
            int limit = I2PSnarkUtil.parseInt(maxFiles.trim(), _util.getMaxFilesPerTorrent());
            if (limit != _util.getMaxFilesPerTorrent()) {
                if (limit >= 1) {
                    _util.setMaxFilesPerTorrent(limit);
                    changed = true;
                    _config.setProperty(PROP_MAX_FILES_PER_TORRENT, Integer.toString(limit));
                    String msg = _t("Maximum files per torrent changed to {0}", limit);
                    addMessageAndPrint(msg);
                } else {
                    String msg = _t("Invalid maximum files per torrent: {0}", limit);
                    addMessageAndPrint(msg);
                }
            }
        }

        String newTempDir = validateTempDir(tempDir);
        String oldTempDir = _util.getTempDirProp();
        boolean tempDirChanged =
                newTempDir != null ? !newTempDir.equals(oldTempDir) : oldTempDir != null;
        if (tempDirChanged) {
            if (newTempDir != null) {
                _config.setProperty(PROP_TEMP_DIR, newTempDir);
                _util.setTempDirProp(newTempDir);
                addMessage(_t("Temp directory for staging changed to {0}", newTempDir));
            } else {
                _config.remove(PROP_TEMP_DIR);
                _util.setTempDirProp(null);
                addMessage(_t("Temp directory staging disabled."));
            }
            changed = true;
        }

        String newTorrentDir = validateTorrentDir(torrentDir);
        String oldTorrentDir = _config.getProperty(PROP_TORRENT_DIR);
        boolean torrentDirChanged =
                newTorrentDir != null ? !newTorrentDir.equals(oldTorrentDir) : oldTorrentDir != null;
        if (torrentDirChanged) {
            if (newTorrentDir != null) {
                _config.setProperty(PROP_TORRENT_DIR, newTorrentDir);
                addMessage(_t("Torrent directory changed to {0}", newTorrentDir));
            } else {
                _config.remove(PROP_TORRENT_DIR);
                addMessage(_t("Torrent directory reset to data directory."));
            }
            changed = true;
            interruptMonitor = true;
        }

        if (changed) {
            saveConfig();
            // Data dir changed. This will stop and remove all old torrents, and add the new ones
            if (interruptMonitor) {
                _monitor.interrupt();
            }
        }
    }

    /**
     * <p>The configured private tracker list.
     *
     * @return non-null, fixed size, may be empty or unmodifiable
     * @since 0.9.1
     */
    public List<String> getPrivateTrackers() {
        return getListConfig(PROP_PRIVATETRACKERS, null);
    }

    /**
     * <p>Whether the nonce-free browser API for adding torrents is enabled.
     *
     * @return whether the browser api is enabled
     * @since 0.9.71+
     */
    public boolean browserApiEnabled() {
        return _browserApiEnabled;
    }

    /**
     * <p>The raw comma-separated browser API allowed hosts config, for the config form.
     * @return non-null, may be empty
     * @since 0.9.71+
     */
    public String getBrowserApiHosts() {
        return _browserApiHosts;
    }

    /**
     * <p>Set and persist the browser API enable flag and allowed hosts list.
     * The change takes effect immediately; no restart required.
     *
     * @param enable whether the browser API is enabled at all
     * @param hosts comma-separated hostnames or IPs, may be null/empty
     * @since 0.9.71+
     */
    public void setBrowserApi(boolean enable, String hosts) {
        synchronized (_configLock) {
            if (hosts == null) {hosts = "";}
            hosts = hosts.trim();
            if (enable != _browserApiEnabled || !hosts.equals(_browserApiHosts)) {
                _browserApiEnabled = enable;
                _browserApiHosts = hosts;
                _browserApiHostSet = resolveBrowserApiHosts(hosts);
                _config.setProperty(PROP_BROWSER_API, Boolean.toString(enable));
                if (hosts.isEmpty()) {
                    _config.remove(PROP_BROWSER_API_HOSTS);
                } else {
                    _config.setProperty(PROP_BROWSER_API_HOSTS, hosts);
                }
                saveConfig();
            }
        }
    }

    /**
     * <p>Set and persist the API key for remote access, mirroring the apiKey/apiTarget
     * handling in updateConfig. Empty key clears nothing (existing behavior).
     *
     * @param target the API target base path
     * @param key the API key
     * @since 0.9.71+
     */
    public void setAPI(String target, String key) {
        synchronized (_configLock) {
            if (key != null && !key.isEmpty() && target != null && !target.isEmpty()) {
                key = DataHelper.stripHTML(key.trim());
                target = DataHelper.stripHTML(target.trim());
                String oldk = _util.getAPIKey();
                String oldt = _util.getAPITarget();
                if (!key.equals(oldk) || !target.equals(oldt)) {
                    _config.setProperty(PROP_API_PREFIX + target, key);
                    _util.setAPI(target, key);
                    addMessage(_t("API key updated."));
                    saveConfig();
                }
            }
        }
    }

    /**
     * <p>Whether the given remote address may use the browser API without a nonce.
     * Loopback is always allowed; otherwise the host must be listed in the
     * PROP_BROWSER_API_HOSTS config. Does not check the enable flag.
     *
     * @param host remote address string from the request
     * @return true for loopback, or for a host resolving to PROP_BROWSER_API_HOSTS; false for an
     *         unresolvable or unlisted address
     * @since 0.9.71+
     */
    public boolean isBrowserApiHost(String host) {
        if (host == null) {return false;}
        if (isLoopbackHost(host)) {return true;}
        Set<InetAddress> allowed = _browserApiHostSet;
        if (allowed.isEmpty()) {return false;}
        try {
            InetAddress addr = InetAddress.getByName(host);
            return allowed.contains(addr);
        } catch (UnknownHostException uhe) {
            return false;
        }
    }

    /**
     * <p>Parse a comma-separated host list into resolved addresses.
     * Unresolvable or malformed entries are skipped; loopback entries are
     * redundant (always allowed) and skipped.
     *
     * @param hosts comma-separated hostnames or IPs, may be null
     * @return non-null set of resolved addresses, may be empty
     * @since 0.9.71+
     */
    public static Set<InetAddress> resolveBrowserApiHosts(String hosts) {
        Set<InetAddress> rv = new HashSet<>(8);
        if (hosts == null || hosts.isEmpty()) {return rv;}
        StringTokenizer tok = new StringTokenizer(hosts, ",");
        while (tok.hasMoreTokens()) {
            String entry = tok.nextToken().trim();
            if (entry.isEmpty() || isLoopbackHost(entry)) {continue;}
            try {
                InetAddress[] addrs = InetAddress.getAllByName(entry);
                for (InetAddress addr : addrs) {
                    rv.add(addr);
                }
            } catch (UnknownHostException uhe) {
                continue;
            }
        }
        return rv;
    }

    /**
     * <p>IPv4 loopback (127/8), IPv6 loopback, and "localhost".
     *
     * @param host remote address string from the request
     * @return whether the host is a loopback address
     * @since 0.9.71+
     */
    public static boolean isLoopbackHost(String host) {
        if (host == null) {return false;}
        if (host.equals("localhost")) {return true;}
        if (host.startsWith("127.")) {return true;}
        if (host.equals("::1")) {return true;}
        if (host.equals("0:0:0:0:0:0:0:1")) {return true;}
        return false;
    }

    /**
     * <p>Save the given open tracker list.
     *
     * @param ot null to restore default
     * @since 0.9.1
     */
    public void saveOpenTrackers(List<String> ot) {
        setListConfig(PROP_OPENTRACKERS, ot);
        if (ot == null) {
            ot = getListConfig(PROP_OPENTRACKERS, DEFAULT_OPENTRACKERS);
        }
        _util.setOpenTrackers(ot);
        String msg = _t("Open Tracker list changed - torrent restart required to take effect.");
        addMessageAndPrint(msg);
        saveConfig();
    }

    /**
     * <p>Save the given private tracker list.
     *
     * @param pt null ok, default is none
     * @since 0.9.1
     */
    public void savePrivateTrackers(List<String> pt) {
        setListConfig(PROP_PRIVATETRACKERS, pt);
        String msg = _t("Private tracker list changed - affects newly created torrents only.");
        addMessageAndPrint(msg);
        saveConfig();
    }

    /**
     * <p>Deserialize the given list property from the config.
     *
     * @param prop the config property holding a comma-separated list
     * @param dflt default or null
     * @return the split values, non-null and fixed size, empty if neither the
     *         property nor the default is set
     * @since 0.9.1
     */
    private List<String> getListConfig(String prop, String dflt) {
        String val = _config.getProperty(prop);
        if (val == null) {
            val = dflt;
        }
        if (val == null) {
            return Collections.emptyList();
        }
        return Arrays.asList(DataHelper.split(val, ","));
    }

    /**
     * <p>Serialize the given list into the config for the given property, does NOT save it.
     *
     * @param prop the config property to write to, removed when values is empty
     * @param values may be null or empty
     * @return the comma-separated config string, non-null
     * @since 0.9.1
     */
    private String setListConfig(String prop, List<String> values) {
        if (values == null || values.isEmpty()) {
            _config.remove(prop);
            return "";
        }
        StringBuilder buf = new StringBuilder(64);
        for (String s : values) {
            if (buf.length() > 0) {
                buf.append(',');
            }
            buf.append(s);
        }
        String rv = buf.toString();
        _config.setProperty(prop, rv);
        return rv;
    }

    /**
     * <p>Write the config to the config file, queueing a message on failure.
     */
    public void saveConfig() {
        try {
            synchronized (_configLock) {
                DataHelper.storeProps(_config, _configFile);
            }
        } catch (IOException ioe) {
            String msg = _t("Unable to save the config to {0}", _configFile.getAbsolutePath());
            addMessageAndPrint(msg);
        }
    }

    /**
     * <p>Set or clear one property of the global config, in memory. The caller
     * saves the file. Used for the machine's own records, such as the learned
     * BEP 15 support of a tracker, not for anything the user edits through a
     * page.
     *
     * @param key the property key, not null
     * @param value the value, null to remove the key
     * @since 0.9.72+
     */
    void setConfigProperty(String key, String value) {
        synchronized (_configLock) {
            if (value == null) {
                _config.remove(key);
            } else {
                _config.setProperty(key, value);
            }
        }
    }

    /**
     * <p>What we know about the BEP 15 (udp) support of the trackers we announce
     * to over http, and the probe that finds it out.
     *
     * @return the probe, never null once the manager is constructed
     * @since 0.9.72+
     */
    TrackerProbe getTrackerProbe() {
        return _trackerProbe;
    }

    /**
     * <p>Canonical .torrent filenames that we are dealing with. An unsynchronized copy.
     *
     * @return the filenames, a copy that may change under the caller
     */
    public Set<String> listTorrentFiles() {
        return new HashSet<>(_snarks.keySet());
    }

    /**
     * <p>Grab the torrent given the (canonical) filename of the .torrent file.
     *
     * @param filename canonical .torrent filename
     * @return Snark or null
     */
    public Snark getTorrent(String filename) {
        synchronized (_snarks) {
            return _snarks.get(filename);
        }
    }

    /**
     * <p>Snapshot of the loaded torrents as an unmodifiable collection.
     *
     * @return a live unmodifiable view of the loaded torrents, empty if none are loaded
     * @since 0.9.4
     */
    public Collection<Snark> getTorrents() {
        return Collections.unmodifiableCollection(_snarks.values());
    }

    /**
     * <p>Grab the torrent given the base name of the storage.
     *
     * @param filename must be the filtered name, which may be different than the metainfo's name
     * @return Snark or null
     * @since 0.7.14
     */
    public Snark getTorrentByBaseName(String filename) {
        synchronized (_snarks) {
            return _filteredBaseNameToSnark.get(filename);
        }
    }

    /**
     * <p>Grab the torrent given the info hash.
     *
     * @param infohash the torrent's info hash
     * @return Snark or null
     * @since 0.8.4
     */
    public Snark getTorrentByInfoHash(byte[] infohash) {
        synchronized (_snarks) {
            return _infoHashToSnark.get(new SHA1Hash(infohash));
        }
    }

    /**
     * <p>Add the snark. Caller must sync on _snarks.
     *
     * @param torrentFile the torrent file path used as the map key
     * @param snark the torrent to register under that path, its infohash and its
     *              storage base name
     * @since 0.9.42
     */
    private void putSnark(String torrentFile, Snark snark) {
        _snarks.put(torrentFile, snark);
        _infoHashToSnark.put(new SHA1Hash(snark.getInfoHash()), snark);
        Storage storage = snark.getStorage();
        if (storage != null) {
            _filteredBaseNameToSnark.put(storage.getBaseName(), snark);
        }
    }

    /**
     * <p>Remove the snark. Caller must sync on _snarks.
     *
     * @param snark the torrent to drop from the name, infohash and base-name maps
     * @since 0.9.42
     */
    private void removeSnark(Snark snark) {
        _snarks.remove(snark.getName());
        _infoHashToSnark.remove(new SHA1Hash(snark.getInfoHash()));
        Storage storage = snark.getStorage();
        if (storage != null) {
            _filteredBaseNameToSnark.remove(storage.getBaseName());
        }
    }

    /**
     * <p>Remove the snark. Caller must sync on _snarks.
     *
     * @param torrentFile the path the snark was registered under
     * @return the removed Snark or null
     * @since 0.9.42
     */
    private Snark removeSnark(String torrentFile) {
        Snark snark = _snarks.remove(torrentFile);
        if (snark != null) {
            _infoHashToSnark.remove(new SHA1Hash(snark.getInfoHash()));
            Storage storage = snark.getStorage();
            if (storage != null) {
                _filteredBaseNameToSnark.remove(storage.getBaseName());
            }
        }
        return snark;
    }

    /**
     * <p>Rename the torrent file to add a .BAD suffix, log messages.
     *
     * @param torrentFile the bad torrent file to delete, or rename with a .BAD suffix
     * @since 0.9.42
     */
    private void disableTorrentFile(String torrentFile) {
        File sfile = new File(torrentFile);
        File rename = new File(torrentFile + ".BAD");
        String msg;
        if (rename.exists()) {
            if (sfile.delete()) {
                msg = _t("Torrent file deleted: {0}", sfile.toString());
                addMessageAndPrint(msg);
            } else {
                if (FileUtil.rename(sfile, rename)) {
                    msg =
                            _t(
                                    "Torrent file moved from {0} to {1}",
                                    sfile.toString(), rename.toString());
                    addMessageAndPrint(msg);
                }
            }
        }
    }

    /**
     * <p>Caller must verify this torrent is not already added.
     *
     * @param filename the absolute path to save the metainfo to, generally ending in ".torrent"
     * @param baseFile may be null, if so look in dataDir
     * @param dontAutoStart must be false, AND running=true or null in metadata, to start
     * @return true if the torrent is now loaded, false if the metainfo file is unreadable
     *         or a torrent with that name is already running
     * @throws RuntimeException if the storage for the torrent cannot be created
     */
    private boolean addTorrent(String filename, File baseFile, boolean dontAutoStart) {
        return addTorrent(filename, baseFile, dontAutoStart, null);
    }

    /**
     * <p>Caller must verify this torrent is not already added.
     *
     * @param filename the absolute path to save the metainfo to, generally ending in ".torrent"
     * @param baseFile may be null, if so look in dataDir
     * @param dontAutoStart must be false, AND running=true or null in metadata, to start
     * @param dataDir must exist, or null to default to snark data directory
     * @return true if the torrent is now loaded, false if the metainfo file is unreadable
     *         or a torrent with that name is already running
     * @throws RuntimeException if the storage for the torrent cannot be created
     * @since 0.9.17
     */
    private boolean addTorrent(
            String filename, File baseFile, boolean dontAutoStart, File dataDir) {
        File sfile = new File(filename);
        String msg;
        try {
            filename = sfile.getCanonicalPath();
        } catch (IOException ioe) {
            _log.error("Unable to add torrent: " + filename + " (" + DataHelper.messageOf(ioe) + ")");
            msg = _t("Error: Could not add torrent: {0}", filename) + " (" + ioe.getMessage() + ")";
            addMessageAndPrint(msg);
            return false;
        }
        if (dataDir == null) {
            dataDir = getDataDir();
        }
        Snark torrent;
        synchronized (_snarks) {
            torrent = _snarks.get(filename);
        }
        // Don't hold the _snarks lock while verifying the torrent
        if (torrent == null) {
            synchronized (_addSnarkLock) { // Double-check
                synchronized (_snarks) {
                    if (_snarks.get(filename) != null) {
                        msg = _t("Torrent already running: {0}", filename);
                        addMessageAndPrint(msg);
                        return false;
                    }
                }

                FileInputStream fis = null;
                try {
                    fis = new FileInputStream(sfile);
                } catch (IOException ioe) {
                    // catch this here so we don't try do delete it below
                    msg =
                            _t("Cannot open \"{0}\"", sfile.getName())
                                    + ": "
                                    + ioe.getLocalizedMessage();
                    addMessageAndPrint(msg);
                    return false;
                }

                try {
                    // This is somewhat wasteful as this metainfo is thrown away,
                    // the real one is created in the Snark constructor.
                    // TODO: Make a Snark constructor where we pass the MetaInfo in as a parameter.
                    MetaInfo info = new MetaInfo(fis);
                    try {
                        fis.close();
                        fis = null;
                    } catch (IOException e) { /* ignored */ }

                    // These tests may be duplicates, but not if we were called
                    // from the DirMonitor, which only checks for dup torrent file names.
                    Snark snark = getTorrentByInfoHash(info.getInfoHash());
                    if (snark != null) {
                        // If the existing one is a lookup or magnet, remove it and
                        // replace with the real torrent (the TODO from 0.8.4).
                        // This happens when a DHT lookup resolves: gotMetaInfo writes
                        // the .torrent to the torrent dir, DirMonitor picks it up,
                        // and we get here because the magnet is still in _snarks.
                        String existingName = snark.getName();
                        boolean isLookup = _magnets.contains(existingName)
                                || (existingName != null && existingName.startsWith("Lookup ["));
                        if (isLookup) {
                            if (_log.shouldInfo()) {
                                _log.info("Replacing lookup magnet with real torrent: " + existingName);
                            }
                            synchronized (_snarks) {
                                removeSnark(snark);
                            }
                            snark.stopTorrent();
                            _magnets.remove(existingName);
                            removeMagnetStatus(snark.getInfoHash());
                        } else {
                            msg =
                                    _t(
                                            "Torrent with this info hash is already running: {0}",
                                            snark.getBaseName());
                            addMessageAndPrint(msg);
                            return false;
                        }
                    }
                    String name = info.getName();
                    snark = getTorrentByBaseName(name);
                    if (snark != null) {
                        msg =
                                _t(
                                        "Torrent with the same data location is already running:"
                                            + " {0}",
                                        snark.getBaseName());
                        addMessageAndPrint(msg);
                        return false;
                    }
                    String filtered = Storage.filterName(name);
                    if (!filtered.equals(name)) {
                        snark = getTorrentByBaseName(filtered);
                        if (snark != null) {
                            addMessage(_t("Torrent with the same data location is already running: {0}", snark.getBaseName()));
                            return false;
                        }
                    }

                    String rejectMessage = validateTorrent(info);
                    if (rejectMessage != null) {
                        throw new IOException(rejectMessage);
                    }

                    // TODO load saved closest DHT nodes and pass to the Snark ?
                    // This may take a LONG time
                    if (baseFile == null) {
                        baseFile = getSavedBaseFile(info.getInfoHash());
                    }
                    if (_log.shouldInfo()) {
                        // the torrent directory is fixed configuration and Storage
                        // logs the data location, so the file name is the only part
                        // of either path that varies
                        _log.info("New torrent loaded -> " + new File(filename).getName());
                    }
                    torrent =
                            new Snark(
                                    _util,
                                    filename,
                                    null,
                                    -1,
                                    null,
                                    null,
                                    this,
                                    _peerCoordinatorSet,
                                    _connectionAcceptor,
                                    dataDir.getPath(),
                                    baseFile);
                    loadSavedFilePriorities(torrent);
                    synchronized (_snarks) {
                        putSnark(filename, torrent);
                    }
                } catch (IOException ioe) {
                    // close before rename/delete for windows
                    if (fis != null)
                        try {
                            fis.close();
                            fis = null;
                        } catch (IOException ioe2) { /* ignored */ }
                    String err =
                            _t("Torrent in \"{0}\" is invalid", sfile.toString())
                                    + ": "
                                    + ioe.getLocalizedMessage();
                    addMessageAndPrint(err);
                    _log.error(err, ioe);
                    disableTorrentFile(filename);
                    return false;
                } catch (OutOfMemoryError oom) {
                    String s =
                            _t(
                                            "ERROR - Out of memory, cannot create torrent from {0}",
                                            sfile.getName())
                                    + ": "
                                    + oom.getLocalizedMessage();
                    addMessage(s);
                    throw new Snark.RouterException(s, oom);
                } catch (Throwable t) {
                    String s =
                            _t("ERROR - cannot create torrent from {0}", sfile.getName())
                                    + ": "
                                    + t.getLocalizedMessage();
                    addMessage(s);
                    throw new Snark.RouterException(s, t);
                } finally {
                    if (fis != null) {
                        try {
                            fis.close();
                        } catch (IOException ioe) { /* ignored */ }
                    }
                }
            }
        } else {
            msg = _t("Torrent already running: {0}", filename);
            addMessageAndPrint(msg);
            return false;
        }
        // ok, snark created, now let's start it up or configure it further
        Properties config = getConfig(torrent);
        String prop = config.getProperty(PROP_META_RUNNING);
        boolean running = prop == null || Boolean.parseBoolean(prop);
        prop = config.getProperty(PROP_META_ACTIVITY);
        if (prop != null && torrent.getStorage() != null) {
            long activity = I2PSnarkUtil.parseLong(prop, torrent.getStorage().getActivity());
            torrent.getStorage().setActivity(activity);
        }

        // Were we running last time?
        String link = linkify(torrent);
        String torrentLink = link.replace(" ", "%20").replace("a%20href", "a href");
        if (!dontAutoStart && shouldAutoStart() && running) {
            if (!_util.connected()) {
                msg = _t("Initializing I2PSnark and opening tunnels") + "...";
                if (!_context.isRouterContext()) {
                    System.out.println(" • " + msg);
                }
                boolean ok = _util.connect();
                if (!ok) {
                    if (_context.isRouterContext()) {
                        addMessage(_t("Unable to connect to I2P"));
                    } else {
                        msg =
                                _t("Error connecting to I2P - check your I2CP settings!")
                                        + ' '
                                        + _util.getI2CPHost()
                                        + ':'
                                        + _util.getI2CPPort();
                        addMessageAndPrint(msg);
                    }
                }
            }
            torrent.startTorrent();
            addMessageNoEscapeAndPrint(
                    _t("Torrent added and started: {0}", torrentLink),
                    _t("Torrent added and started: {0}", torrent.getBaseName()));
        } else {
            addMessageNoEscapeAndPrint(
                    _t("Torrent added: {0}", torrentLink),
                    _t("Torrent added: {0}", torrent.getBaseName()));
        }

        MetaInfo info = torrent.getMetaInfo();
        if (!TrackerClient.isValidAnnounce(info.getAnnounce())) {
            // The messages page names the torrent in full - it can wrap, and the
            // operator needs to recognise the torrent. Standalone stdout gets the same
            // text with the name capped, the way every Snark log line caps it, because
            // a scene release name runs past 60 characters and a terminal line cannot
            // wrap. Same msgid, so the only difference is the argument.
            String name = info.getName();
            String shortName = SnarkLogFormatter.torrent(info);
            String warnMsg;
            String printMsg;
            if (info.isPrivate()) {
                warnMsg = _t("ERROR - No I2P trackers in private torrent \"{0}\"", name);
                printMsg = _t("ERROR - No I2P trackers in private torrent \"{0}\"", shortName);
            } else if (!_util.getOpenTrackers().isEmpty()) {
                warnMsg =
                        _t("Warning - No I2P trackers in \"{0}\", will announce to I2P open" +
                           " trackers and DHT only.", name);
                printMsg =
                        _t("Warning - No I2P trackers in \"{0}\", will announce to I2P open" +
                           " trackers and DHT only.", shortName);
            } else if (_util.shouldUseDHT()) {
                warnMsg =
                        _t("Warning - No I2P trackers in \"{0}\", and open trackers are" +
                           " disabled, will announce to DHT only.", name);
                printMsg =
                        _t("Warning - No I2P trackers in \"{0}\", and open trackers are" +
                           " disabled, will announce to DHT only.", shortName);
            } else {
                warnMsg =
                        _t("Warning - No I2P trackers in \"{0}\", and DHT and open trackers" +
                           " are disabled, you should enable open trackers or DHT before" +
                           " starting the torrent.", name);
                // Nothing to announce to, and the torrent is left stopped, so the
                // standalone line says that in the same words TrackerClient uses when
                // it stops a torrent for the same reason.
                printMsg =
                        _t("No valid trackers for {0} - enable opentrackers or DHT", shortName);
                dontAutoStart = true;
            }
            addMessageAndPrint(warnMsg, printMsg);
        }

        return true;
    }

    /**
     * <p>Add a torrent with the info hash alone (magnet / maggot).
     *
     * @param name hex or b32 name from the magnet link
     * @param ih 20 byte info hash
     * @param trackerURL may be null
     * @param updateStatus should we save this magnet to metadata, to persist it across restarts,
     * in case we don't get the metadata before shutdown?
     * @throws RuntimeException if the data location for the magnet cannot be created
     * @since 0.8.4
     */
    public void addMagnet(String name, byte[] ih, String trackerURL, boolean updateStatus) {
        // updateStatus is true from UI, false from startup bulk add
        addMagnet(name, ih, trackerURL, updateStatus, updateStatus, null, this);
    }

    /**
     * <p>Add a torrent with the info hash alone (magnet / maggot).
     *
     * @param name hex or b32 name from the magnet link
     * @param ih 20 byte info hash
     * @param trackerURL may be null
     * @param updateStatus should we save this magnet to metadata, to persist it across restarts,
     * in case we don't get the metadata before shutdown?
     * @param dataDir must exist, or null to default to snark data directory
     * @throws RuntimeException if the data location for the magnet cannot be created
     * @since 0.9.17
     */
    public void addMagnet(
            String name, byte[] ih, String trackerURL, boolean updateStatus, File dataDir) {
        // updateStatus is true from UI, false from startup bulk add
        addMagnet(name, ih, trackerURL, updateStatus, updateStatus, dataDir, this);
    }

    /**
     * <p>Add a torrent with the info hash alone (magnet / maggot) External use is for UpdateRunner.
     *
     * @param name hex or b32 name from the magnet link
     * @param ih 20 byte info hash
     * @param trackerURL may be null
     * @param updateStatus should we save this magnet to metadata, to persist it across restarts,
     *                     in case we don't get the metadata before shutdown?
     * @param autoStart true to start fetching right away
     * @param dataDir must exist, or null to default to snark data directory
     * @param listener to intercept callbacks, should pass through to this
     * @return the new Snark or null on failure
     * @throws RuntimeException if the data location for the magnet cannot be created
     * @since 0.9.4
     */
    public Snark addMagnet(
            String name,
            byte[] ih,
            String trackerURL,
            boolean updateStatus,
            boolean autoStart,
            File dataDir,
            CompleteListener listener) {
        String dirPath = dataDir != null ? dataDir.getAbsolutePath() : getDataDir().getPath();
        String msg;
        Snark torrent =
                new Snark(
                        _util,
                        name,
                        ih,
                        trackerURL,
                        listener,
                        _peerCoordinatorSet,
                        _connectionAcceptor,
                        dirPath);

        synchronized (_snarks) {
            Snark snark = getTorrentByInfoHash(ih);
            if (snark != null) {
                msg =
                        _t(
                                "Torrent with this info hash is already running: {0}",
                                snark.getBaseName());
                addMessageAndPrint(msg);
                return null;
            }
            // Tell the dir monitor not to delete us
            _magnets.add(name);
            if (updateStatus) {
                saveMagnetStatus(ih, dirPath, trackerURL, name);
            }
            putSnark(name, torrent);
        }
        if (autoStart) {
            startTorrent(ih);
            DHT dht = _util.getDHT();
            boolean shouldWarn =
                    _util.connected()
                            && _util.getOpenTrackers().isEmpty()
                            && ((!_util.shouldUseDHT()) || dht == null || dht.size() <= 0);
            if (shouldWarn) {
                msg =
                        _t(
                                "Open trackers are disabled and we have no DHT peers. Fetch of {0}"
                                    + " may not succeed until you start another torrent, enable"
                                    + " open trackers, or enable DHT.",
                                name);
                addMessageAndPrint(msg);
            }
        } else {
            msg = _t("Adding {0}", name);
            addMessageAndPrint(msg);
        }
        return torrent;
    }

    /**
     * <p>Stop and delete a torrent running in magnet mode.
     *
     * @param snark a torrent with a fake file name ("Magnet xxxx")
     * @since 0.8.4
     */
    public void deleteMagnet(Snark snark) {
        synchronized (_snarks) {
            removeSnark(snark);
        }
        snark.stopTorrent();
        _magnets.remove(snark.getName());
        removeMagnetStatus(snark.getInfoHash());
        removeTorrentStatus(snark);
    }

    /**
     * <p>Result of a DHT metadata lookup — name plus combined size of data files.
     * Size is {@code MetaInfo.getDataLength()} (excludes BEP47 padding), i.e. the
     * sum of {@code getLengths()} for non-padding files; for single-file torrents
     * equal to {@code getTotalLength()}. Zero if metadata unavailable.
     * @since 0.9.71+
     */
    public static class TorrentInfo {
        /** <p>Torrent display name ({@code MetaInfo.getName()}). */
        public final String name;
        /** <p>Combined size of data files in bytes (excludes padding). */
        public final long size;
        /**
         * <p>Assemble the name and size resolved by a metadata lookup.
         *
         * @param name torrent display name
         * @param size combined size of the data files in bytes, zero if unknown
         */
        public TorrentInfo(String name, long size) {
            this.name = name;
            this.size = size;
        }
        @Override
        public String toString() { return name + " (" + DataHelper.formatSize2(size) + ")"; }
    }

    /**
     * <p>Reports that a metadata lookup was rejected because every lookup slot is
     * taken. A herd of console requests for one torrent all hit the same full
     * pool, and each used to log its own pair of lines - 36,000 in a day, 5,197
     * of them byte-identical on adjacent lines - so one torrent is named at most
     * once per {@link #LOOKUP_BUSY_LOG_MS} and the rest are counted and reported
     * on the next line that is allowed through.
     *
     * @param how the lookup path, "name" or "info"
     * @param infoHash the torrent the rejected request was for
     * @since 0.9.72+
     */
    private void logLookupBusy(String how, byte[] infoHash) {
        if (!_log.shouldInfo()) {return;}
        long now = _context.clock().now();
        SHA1Hash key = new SHA1Hash(infoHash);
        Long last = _lookupBusyLogged.get(key);
        if (last != null && now - last < LOOKUP_BUSY_LOG_MS) {
            _lookupBusySuppressed.incrementAndGet();
            return;
        }
        _lookupBusyLogged.put(key, now);
        // keep the map bounded when many distinct torrents are being rejected
        if (_lookupBusyLogged.size() > 200) {
            _lookupBusyLogged.values().removeIf(t -> now - t >= LOOKUP_BUSY_LOG_MS);
        }
        long suppressed = _lookupBusySuppressed.getAndSet(0);
        if (_log.shouldInfo())
            _log.info("Lookup by " + how + " -> All " + MAX_LOOKUP_CONCURRENCY
                      + " lookup slots busy * Infohash: " + SnarkLogFormatter.infoHash(infoHash)
                      + (suppressed > 0 ? " * Repeats suppressed: " + suppressed : ""));
    }

    /**
     * <p>Per-key metadata-lookup failure state, kept in {@link #_lookupRetries}.
     */
    private static class LookupRetry {

        /** <p>Timeouts this key has had so far. */
        int failures;

        /** <p>Earliest time the next lookup attempt for this key may start, in millis. */
        long retryAt;

        /**
         * <p>A key that has never timed out: no failures and no hold-off, so its next
         * lookup may start at once.
         */
        LookupRetry() {
        }
    }

    /**
     * <p>How long to hold a key off after this many metadata-lookup timeouts: five minutes,
     * doubling, capped at two hours. A hash no peer in the swarm can serve gets asked about
     * again and again by the console, and every attempt is a full magnet torrent - destination,
     * announce loop, DHT get_peers rounds, peer dials, and a rewrite of the metadata file when
     * it is purged - so what the asking costs is what makes a ceiling worth having.
     *
     * @param failures timeouts for the key so far, at least one
     * @return the hold-off in millis, never more than {@link #LOOKUP_BACKOFF_MAX_MS}
     * @since 0.9.72+
     */
    static long lookupBackoffMs(int failures) {
        if (failures <= 1) {
            return LOOKUP_BACKOFF_INITIAL_MS;
        }
        // 32 doublings of five minutes overflow a long, and the cap is reached far sooner
        if (failures >= 32) {
            return LOOKUP_BACKOFF_MAX_MS;
        }
        return Math.min(LOOKUP_BACKOFF_INITIAL_MS << (failures - 1), LOOKUP_BACKOFF_MAX_MS);
    }

    /**
     * <p>The earliest time a key may be looked up again after this many timeouts, never sooner
     * than the floor between attempts.
     *
     * @param now the current time, in millis
     * @param failures timeouts for the key so far, at least one
     * @return the time of the next allowed attempt, in millis
     * @since 0.9.72+
     */
    static long lookupRetryAt(long now, int failures) {
        return now + Math.max(LOOKUP_MIN_GAP_MS, lookupBackoffMs(failures));
    }

    /**
     * <p>True while a key is inside its hold-off window, so the lookup is refused here instead of
     * by starting a torrent that times out again. The window expires: a hash that finally has
     * peers willing to serve it is asked about again, at worst two hours later. A hash that is
     * already running as a torrent never reaches this check.
     *
     * @param infoHash the torrent being asked about
     * @return true if the next allowed attempt has not been reached yet
     */
    boolean lookupDeferred(byte[] infoHash) {
        return lookupDeferred(infoHash, _context.clock().now());
    }

    /**
     * <p>The hold-off check with the clock supplied, for the tests.
     *
     * @param infoHash the torrent being asked about
     * @param now the current time, in millis
     * @return true if the next allowed attempt has not been reached yet
     */
    boolean lookupDeferred(byte[] infoHash, long now) {
        LookupRetry retry = _lookupRetries.get(new SHA1Hash(infoHash));
        return retry != null && now < retry.retryAt;
    }

    /**
     * <p>When the next lookup attempt for a key is allowed, or -1 if the key is not being held
     * off. Package-private for the tests.
     *
     * @param infoHash the torrent being asked about
     * @return the earliest allowed attempt, in millis
     */
    long lookupRetryTime(byte[] infoHash) {
        LookupRetry retry = _lookupRetries.get(new SHA1Hash(infoHash));
        return retry != null ? retry.retryAt : -1L;
    }

    /**
     * <p>Records what one lookup attempt returned. A resolved hash stops being held off; a timeout
     * pushes the next attempt back by the doubling window and says so once, as the attempt
     * itself already logged its own lines.
     *
     * @param infoHash the torrent that was asked about
     * @param found true if the metadata was resolved
     */
    void recordLookupResult(byte[] infoHash, boolean found) {
        recordLookupResult(infoHash, found, _context.clock().now());
    }

    /**
     * <p>The same, with the clock supplied, for the tests.
     *
     * @param infoHash the torrent that was asked about
     * @param found true if the metadata was resolved
     * @param now the current time, in millis
     */
    void recordLookupResult(byte[] infoHash, boolean found, long now) {
        SHA1Hash key = new SHA1Hash(infoHash);
        if (found) {
            _lookupRetries.remove(key);
            return;
        }
        LookupRetry retry = _lookupRetries.get(key);
        if (retry == null) {
            retry = new LookupRetry();
            _lookupRetries.put(key, retry);
        }
        retry.failures++;
        retry.retryAt = lookupRetryAt(now, retry.failures);
        // keep the map bounded when a long tail of dead hashes is being asked about
        if (_lookupRetries.size() > LOOKUP_RETRY_MAP_MAX) {
            _lookupRetries.values().removeIf(r -> now >= r.retryAt);
        }
        if (_log.shouldInfo()) {
            _log.info("Metadata lookup timed out -> Trying this torrent again in "
                      + DataHelper.formatDuration(retry.retryAt - now)
                      + "\n* Infohash: " + SnarkLogFormatter.infoHash(infoHash)
                      + " * Failures: " + retry.failures);
        }
    }

    /**
     * <p>Self-contained DHT lookup for torrent name without persisting torrent data.
     * Creates a temporary magnet in a temp directory under the I2P temp dir,
     * waits for metadata via DHT, extracts the torrent name, then deletes the
     * magnet and temp directory. Does not store the .torrent file in the
     * snark data directory and does not persist magnet status.
     * If the infohash is already running as a user torrent, its name is returned
     * directly without creating a lookup torrent or deleting the existing one.
     *
     * <p>This is intended for lightweight trackers (e.g. zzzot) that need only the
     * torrent name for display (hashlist) and do not want to store metadata or
     * pre-allocate data files. The lookup torrent is stored in
     * {@code $I2P_TEMP/zzzot-lookup-<random>} and deleted when resolved or on timeout.
     *
     * @param infoHash 20-byte infohash
     * @param timeoutMs max time to wait for metadata (e.g. 60_000 for 1 min, 3_600_000 for 60 min)
     * @return torrent name ({@link org.klomp.snark.MetaInfo#getName}) or null if not found/timeout/interrupted
     * @since 0.9.71+
     */
    public String lookupTorrentName(byte[] infoHash, long timeoutMs) {
        if (infoHash == null || infoHash.length != 20)
            return null;
        // If already running as a user torrent, return its name directly (do not delete it)
        Snark existing = getTorrentByInfoHash(infoHash);
        if (existing != null) {
            String existingName = null;
            try { existingName = existing.getName(); } catch (Exception ignore) { /* getName() can fail while the torrent is mid-teardown; leave the name null and use the fallbacks below */ }
            boolean isOurLookup = existingName != null && (existingName.startsWith("Lookup [") || existingName.contains("zzzot-lookup"));
            // Also check storage base for temp dir
            try {
                Storage st = existing.getStorage();
                if (st != null) {
                    File base = st.getBase();
                    if (base != null && base.getPath().contains("zzzot-lookup"))
                        isOurLookup = true;
                }
            } catch (Exception ignore) { /* storage unreachable (already stopped); isOurLookup stays as decided from the name */ }
            if (!isOurLookup) {
                try {
                    MetaInfo meta = existing.getMetaInfo();
                    if (meta != null) {
                        String mn = meta.getName();
                        if (mn != null && !mn.isEmpty())
                            return mn;
                    }
                } catch (Exception ignore) { /* metainfo not loaded yet; fall back to the name-based return below */ }
                if (existingName != null && !existingName.isEmpty() && !existingName.startsWith("Lookup ["))
                    return existingName;
                // Fall through to wait for existing lookup-* to resolve
                if (!isOurLookup)
                    return existingName;
            }
            // isOurLookup == true: reuse existing lookup torrent, wait for its metadata below
        }
        // With zero timeout, don't create a magnet (addMagnet + startTorrent + deleteMagnet is expensive)
        if (timeoutMs <= 0)
            return null;
        // A hash that has timed out before is held off rather than re-spawned: every attempt
        // costs a destination, an announce loop, DHT rounds and a metadata-file rewrite.
        if (lookupDeferred(infoHash)) {
            return null;
        }
        File tmpBase = _context.getTempDir();
        File lookupDir = new File(tmpBase, "zzzot-lookup-" + _context.random().nextLong());
        // Ensure directory exists; SecureDirectory handles perms
        if (!lookupDir.mkdirs() && !lookupDir.isDirectory()) {
            if (_log.shouldWarn())
                _log.warn("Lookup by name -> Cannot create temp directory\n* Directory: " +
                          FileUtil.displayPath(lookupDir));
            return null;
        }
        String hex = I2PSnarkUtil.toHex(infoHash);
        String magnetName = "Lookup [" + hex.substring(0, 8) + "]";
        Snark snark = null;
        boolean created = false;
        // Deliberately not synchronized on _snarks here. addMagnet() creates the magnet
        // and then starts the torrent, and starting one opens an I2P tunnel, which parks
        // in I2PSessionImpl.connect for up to getTunnelBuildTimeout() minutes. Holding the
        // torrent-map monitor across that parked every thread that touches _snarks -
        // 126 zzzot lookup workers, the dir monitor, and both SimpleTimer workers. Losing
        // both timer workers stops every periodic event on the shared timer, including
        // the stats coalesce sweep, which is how a torrent lookup stalled all 25 graphs.
        // Duplicate suppression does not rely on this wrapper: addMagnet() re-checks for
        // an existing torrent under _snarks and returns null on a duplicate, publishing
        // atomically, and starts the torrent outside its own critical section. The check
        // below is only a fast path that avoids the call entirely.
        Snark dup = getTorrentByInfoHash(infoHash);
        if (dup != null) {
            // Another lookup raced us - reuse it, don't create duplicate
            snark = dup;
        } else {
            // Bound concurrent creations. Without this the herd would start one tunnel
            // build per thread now that creation no longer serialises; the permit is
            // held only across the create and released before the poll below acquires it
            // again, so it cannot deadlock against the polling permit.
            if (!_lookupSemaphore.tryAcquire()) {
                logLookupBusy("name", infoHash);
                try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup; a leftover dir is swept by scheduleStaleLookupCleanup() */ }
                return null;
            }
            try {
                // updateStatus=false (don't persist), autoStart=true (bypass startup delay)
                snark = addMagnet(magnetName, infoHash, null, false, true, lookupDir, this);
                created = (snark != null);
                if (created) {
                    _lookupCreationTimes.put(new SHA1Hash(infoHash), System.currentTimeMillis());
                    _util.setLookupPending(true);
                }
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Adding a lookup magnet failed -> Giving up on the name lookup" +
                              "\n* Infohash: " + SnarkLogFormatter.infoHash(infoHash) +
                              SnarkLogFormatter.error(e));
                FileUtil.rmdir(lookupDir, false);
                return null;
            } finally {
                _lookupSemaphore.release();
            }
            if (snark == null) {
                // addMagnet returned null (duplicate raced), try to get it
                snark = getTorrentByInfoHash(infoHash);
                if (snark == null) {
                    FileUtil.rmdir(lookupDir, false);
                    return null;
                }
            }
        }
        // Wait for metadata — bounded by semaphore to prevent thread explosion
        if (!_lookupSemaphore.tryAcquire()) {
            logLookupBusy("name", infoHash);
            // Still clean up the magnet we just created
            Snark toReject = getTorrentByInfoHash(infoHash);
            if (toReject != null && created) {
                try { deleteMagnet(toReject); } catch (Exception ignore) { /* best-effort cleanup of the magnet we just added; the lookup is rejected either way */ }
            }
            try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup; a leftover dir is swept by scheduleStaleLookupCleanup() */ }
            return null;
        }
        scheduleStaleLookupCleanup();
        long end = System.currentTimeMillis() + timeoutMs;
        String result = null;
        try {
            while (System.currentTimeMillis() < end) {
                try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                Snark cur = getTorrentByInfoHash(infoHash);
                if (cur == null)
                    break;
                try {
                    MetaInfo meta = cur.getMetaInfo();
                    if (meta != null) {
                        String n = meta.getName();
                        if (n != null && !n.isEmpty()) {
                            result = n;
                            break;
                        }
                    }
                } catch (Exception ignore) { /* metainfo unreadable on this tick; retry on the next poll */ }
                // Fallback: after promotion, getName() may be the .torrent path
                try {
                    String n = cur.getName();
                    if (n != null && !n.isEmpty() && !n.equals(magnetName) && !n.startsWith("Lookup [")) {
                        // n may be /path/to/file.torrent - extract basename without .torrent
                        if (n.endsWith(".torrent")) {
                            try { result = TORRENT_SUFFIX.matcher(new File(n).getName()).replaceFirst(""); }
                            catch (Exception ignore) { result = n; }
                        } else {
                            result = n;
                        }
                        break;
                    }
                } catch (Exception ignore) { /* getName() unreadable on this tick; retry until the timeout expires */ }
            }
        } finally {
            _lookupSemaphore.release();
            _lookupCreationTimes.remove(new SHA1Hash(infoHash));
            _util.setLookupPending(!_lookupCreationTimes.isEmpty());
            // Clean up lookup torrent if we created it or it is still a lookup-*
            Snark toDelete = getTorrentByInfoHash(infoHash);
            if (toDelete != null) {
                String toDeleteName = null;
                File storageBase = null;
                try { toDeleteName = toDelete.getName(); } catch (Exception ignore) { /* name unreadable during teardown; the storage-path check below still identifies our lookup */ }
                try {
                    Storage st = toDelete.getStorage();
                    if (st != null) storageBase = st.getBase();
                } catch (Exception ignore) { /* storage already gone; only the name check can identify a lookup torrent */ }
                boolean isLookup = false;
                if (toDeleteName != null && (toDeleteName.startsWith("Lookup [") || toDeleteName.contains("zzzot-lookup")))
                    isLookup = true;
                if (storageBase != null && storageBase.getPath().contains("zzzot-lookup"))
                    isLookup = true;
                // Also check lookupDir path we created
                if (lookupDir.getPath().contains("zzzot-lookup"))
                    isLookup = isLookup || created;
                if (isLookup) {
                    // Only delete lookup torrents, never user torrents
                    try {
                        deleteMagnet(toDelete);
                    } catch (Exception e) {
                        if (_log.shouldWarn())
                            _log.warn("Deleting a lookup magnet failed -> Continuing the cleanup" +
                                      "\n* Infohash: " + SnarkLogFormatter.infoHash(infoHash) +
                                      " * Lookup by name" +
                                      SnarkLogFormatter.error(e));
                    }
                    // Delete .torrent file if it was written to lookupDir (now possibly in default dir)
                    if (toDeleteName != null && toDeleteName.endsWith(".torrent")) {
                        try {
                            File tf = new File(toDeleteName);
                            if (tf.exists() && tf.getParentFile() != null && tf.getParentFile().getPath().contains("zzzot-lookup")) {
                                tf.delete();
                            }
                        } catch (Exception ignore) { /* best-effort removal of the temp .torrent file */ }
                    }
                }
            }
            // Always delete our tmp dir (contains pre-allocated data if any)
            try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup on every exit path */ }
        }
        recordLookupResult(infoHash, result != null);
        return result;
    }

    /**
     * <p>Hex string overload for convenience.
     *
     * @param hex 40-char hex infohash (case-insensitive)
     * @param timeoutMs max time to wait for metadata (e.g. 60_000 for 1 min, 3_600_000 for 60 min)
     * @return name or null
     * @since 0.9.71+
     */
    public String lookupTorrentName(String hex, long timeoutMs) {
        if (hex == null || hex.length() != 40)
            return null;
        byte[] ih = new byte[20];
        try {
            for (int i = 0; i < 20; i++) {
                ih[i] = (byte) ((Character.digit(hex.charAt(i * 2), 16) << 4) + Character.digit(hex.charAt(i * 2 + 1), 16));
            }
        } catch (Exception e) {
            return null;
        }
        return lookupTorrentName(ih, timeoutMs);
    }

    /**
     * <p>Self-contained DHT lookup for torrent name and size without persisting torrent data.
     * Same semantics as {@link #lookupTorrentName(byte[], long)} but also returns
     * the combined size of data files (excludes BEP47 padding) via
     * {@code MetaInfo.getDataLength()}. This is the value zzzot hashlist should
     * display alongside the name.
     *
     * @param infoHash 20-byte infohash
     * @param timeoutMs max wait as for {@code lookupTorrentName}
     * @return {@code TorrentInfo} with name and size, or null if not found/timeout
     * @since 0.9.71+
     */
    public TorrentInfo lookupTorrentInfo(byte[] infoHash, long timeoutMs) {
        if (infoHash == null || infoHash.length != 20)
            return null;
        Snark existing = getTorrentByInfoHash(infoHash);
        if (existing != null) {
            String existingName = null;
            try { existingName = existing.getName(); } catch (Exception ignore) { /* getName() can fail while the torrent is mid-teardown; leave the name null and use the fallbacks below */ }
            boolean isOurLookup = existingName != null && (existingName.startsWith("Lookup [") || existingName.contains("zzzot-lookup"));
            try {
                Storage st = existing.getStorage();
                if (st != null) {
                    File base = st.getBase();
                    if (base != null && base.getPath().contains("zzzot-lookup"))
                        isOurLookup = true;
                }
            } catch (Exception ignore) { /* storage unreachable (already stopped); isOurLookup stays as decided from the name */ }
            if (!isOurLookup) {
                try {
                    MetaInfo meta = existing.getMetaInfo();
                    if (meta != null) {
                        String mn = meta.getName();
                        if (mn != null && !mn.isEmpty())
                            return new TorrentInfo(mn, meta.getDataLength());
                    }
                } catch (Exception ignore) { /* metainfo not loaded yet; fall back to the name-based return below */ }
                // If no MetaInfo yet (magnet without metadata), don't return placeholder
                // — fall through to wait or return null
                if (existingName != null && !existingName.isEmpty() && !existingName.startsWith("Lookup [") && !existingName.startsWith("Magnet")) {
                    // Best-effort fallback when meta is null but we have a real name
                    return new TorrentInfo(existingName, 0);
                }
            }
        }
        // With zero timeout, don't create a magnet (addMagnet + startTorrent + deleteMagnet is expensive)
        if (timeoutMs <= 0)
            return null;
        // Reuse the name-only lookup then enrich with size from MetaInfo if available.
        // This keeps metadata-only semantics (Snark.gotMetaInfo skips Storage) and
        // avoids duplicating the full wait/cleanup logic here.
        // A hash that has timed out before is held off rather than re-spawned: every attempt
        // costs a destination, an announce loop, DHT rounds and a metadata-file rewrite.
        if (lookupDeferred(infoHash)) {
            return null;
        }
        File tmpBase = _context.getTempDir();
        File lookupDir = new File(tmpBase, "zzzot-lookup-" + _context.random().nextLong());
        if (!lookupDir.mkdirs() && !lookupDir.isDirectory()) {
            if (_log.shouldWarn())
                _log.warn("Lookup by info -> Cannot create temp directory\n* Directory: " +
                          FileUtil.displayPath(lookupDir));
            return null;
        }
        String hex = I2PSnarkUtil.toHex(infoHash);
        String magnetName = "Lookup [" + hex.substring(0, 8) + "]";
        boolean created = false;
        // See lookupTorrentName: no lock is held across addMagnet(), because starting a
        // torrent blocks on a tunnel build and the torrent-map monitor is contended by the
        // router's timer workers as well as by zzzot's own lookup threads.
        if (getTorrentByInfoHash(infoHash) == null) {
            // Bound concurrent creations; released before the poll below re-acquires.
            if (!_lookupSemaphore.tryAcquire()) {
                logLookupBusy("info", infoHash);
                try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup; a leftover dir is swept by scheduleStaleLookupCleanup() */ }
                return null;
            }
            try {
                Snark snark = addMagnet(magnetName, infoHash, null, false, true, lookupDir, this);
                created = (snark != null);
                if (created) {
                    _lookupCreationTimes.put(new SHA1Hash(infoHash), System.currentTimeMillis());
                    _util.setLookupPending(true);
                }
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Adding a lookup magnet failed -> Giving up on the info hash lookup" +
                              "\n* Infohash: " + SnarkLogFormatter.infoHash(infoHash) +
                              SnarkLogFormatter.error(e));
                FileUtil.rmdir(lookupDir, false);
                return null;
            } finally {
                _lookupSemaphore.release();
            }
        }
        long end = System.currentTimeMillis() + timeoutMs;
        if (!_lookupSemaphore.tryAcquire()) {
            logLookupBusy("info", infoHash);
            if (created) {
                Snark toReject = getTorrentByInfoHash(infoHash);
                if (toReject != null) try { deleteMagnet(toReject); } catch (Exception ignore) { /* best-effort cleanup of the magnet we just added; the lookup is rejected either way */ }
            }
            try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup; a leftover dir is swept by scheduleStaleLookupCleanup() */ }
            return null;
        }
        scheduleStaleLookupCleanup();
        TorrentInfo result = null;
        try {
            while (System.currentTimeMillis() < end) {
                try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                Snark cur = getTorrentByInfoHash(infoHash);
                if (cur == null)
                    break;
                try {
                    MetaInfo meta = cur.getMetaInfo();
                    if (meta != null) {
                        String n = meta.getName();
                        if (n != null && !n.isEmpty()) {
                            result = new TorrentInfo(n, meta.getDataLength());
                            break;
                        }
                    }
                } catch (Exception ignore) { /* metainfo unreadable on this tick; retry on the next poll */ }
                try {
                    String n = cur.getName();
                    if (n != null && !n.isEmpty() && !n.equals(magnetName) && !n.startsWith("Lookup [")) {
                        if (n.endsWith(".torrent")) {
                            try { n = TORRENT_SUFFIX.matcher(new File(n).getName()).replaceFirst(""); }
                            catch (Exception ignore) { /* basename extraction failed; the raw path is used as the name */ }
                        }
                        result = new TorrentInfo(n, 0);
                        break;
                    }
                } catch (Exception ignore) { /* getName() unreadable on this tick; retry until the timeout expires */ }
            }
        } finally {
            _lookupSemaphore.release();
            _lookupCreationTimes.remove(new SHA1Hash(infoHash));
            _util.setLookupPending(!_lookupCreationTimes.isEmpty());
            Snark toDelete = getTorrentByInfoHash(infoHash);
            if (toDelete != null) {
                String toDeleteName = null;
                File storageBase = null;
                try { toDeleteName = toDelete.getName(); } catch (Exception ignore) { /* name unreadable during teardown; the storage-path check below still identifies our lookup */ }
                try {
                    Storage st = toDelete.getStorage();
                    if (st != null) storageBase = st.getBase();
                } catch (Exception ignore) { /* storage already gone; only the name check can identify a lookup torrent */ }
                boolean isLookup = false;
                if (toDeleteName != null && (toDeleteName.startsWith("Lookup [") || toDeleteName.contains("zzzot-lookup")))
                    isLookup = true;
                if (storageBase != null && storageBase.getPath().contains("zzzot-lookup"))
                    isLookup = true;
                if (lookupDir.getPath().contains("zzzot-lookup"))
                    isLookup = isLookup || created;
                if (isLookup) {
                    try {
                        deleteMagnet(toDelete);
                    } catch (Exception e) {
                        if (_log.shouldWarn())
                            _log.warn("Deleting a lookup magnet failed -> Continuing the cleanup" +
                                      "\n* Infohash: " + SnarkLogFormatter.infoHash(infoHash) +
                                      " * Lookup by info hash" +
                                      SnarkLogFormatter.error(e));
                    }
                    if (toDeleteName != null && toDeleteName.endsWith(".torrent")) {
                        try {
                            File tf = new File(toDeleteName);
                            if (tf.exists() && tf.getParentFile() != null && tf.getParentFile().getPath().contains("zzzot-lookup"))
                                tf.delete();
                        } catch (Exception ignore) { /* best-effort removal of the temp .torrent file */ }
                    }
                }
            }
            try { FileUtil.rmdir(lookupDir, false); } catch (Exception ignore) { /* best-effort temp dir cleanup on every exit path */ }
        }
        recordLookupResult(infoHash, result != null);
        return result;
    }

    /**
     * <p>Hex overload for {@link #lookupTorrentInfo(byte[], long)}.
     *
     * @param hex 40-character hex infohash
     * @param timeoutMs max wait as for {@code lookupTorrentInfo}
     * @return {@code TorrentInfo} with name and size, or null if not found/timeout
     * @since 0.9.71+
     */
    public TorrentInfo lookupTorrentInfo(String hex, long timeoutMs) {
        if (hex == null || hex.length() != 40)
            return null;
        byte[] ih = new byte[20];
        try {
            for (int i = 0; i < 20; i++) {
                ih[i] = (byte) ((Character.digit(hex.charAt(i * 2), 16) << 4) + Character.digit(hex.charAt(i * 2 + 1), 16));
            }
        } catch (Exception e) {
            return null;
        }
        return lookupTorrentInfo(ih, timeoutMs);
    }

    /**
     * <p>Schedule a one-shot cleanup of stale lookup torrents (if not already scheduled).
     * Scans _snarks for lookup-* torrents that have been running longer than
     * {@link #LOOKUP_STALE_MS} and removes them. They will be resubmitted by
     * the caller (zzzot) on the next request.
     *
     * @since 0.9.71+
     */
    private void scheduleStaleLookupCleanup() {
        if (_staleLookupCleanupRunning) return;
        _staleLookupCleanupRunning = true;
        try {
            _snarkScheduler.schedule(() -> {
                        _staleLookupCleanupRunning = false;
                        if (!_running) return;
                        cleanupStaleLookupTorrents();
                    }, 60L * 1000, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ree) {
            // Already shut down, so there is nothing left to clean up after.
            _staleLookupCleanupRunning = false;
        }
    }

    /**
     * <p>Is this one of our own metadata-lookup torrents, as opposed to a user's?
     *
     * <p>Pure decision, separated from {@link #cleanupStaleLookupTorrents} so it can be
     * pinned by test: the sweep deletes torrents, and the only thing standing between a
     * user's download and that deletion is this identification.
     *
     * @param name display name, or null if it could not be read
     * @param basePath storage base path, or null if unknown or not yet resolved
     * @return true if this is a lookup torrent
     * @since 0.9.71+
     */
    static boolean isLookupTorrent(String name, String basePath) {
        if (name != null
                && (name.startsWith(LOOKUP_NAME_PREFIX) || name.contains(LOOKUP_PATH_MARKER))) {
            return true;
        }
        return basePath != null && basePath.contains(LOOKUP_PATH_MARKER);
    }

    /**
     * <p>Should this lookup torrent be swept now?
     *
     * @param name display name, or null if it could not be read
     * @param basePath storage base path, or null if unknown
     * @param createdAt when the lookup was created, in ms
     * @param now current wall-clock ms
     * @return true if it is one of ours and older than {@link #LOOKUP_STALE_MS}
     * @since 0.9.71+
     */
    static boolean isStaleLookup(String name, String basePath, long createdAt, long now) {
        return isLookupTorrent(name, basePath) && (now - createdAt) > LOOKUP_STALE_MS;
    }

    /**
     * <p>Should this torrent appear in the console at all?
     *
     * <p>A zzzot metadata lookup is a probe for a torrent's name and size, not
     * a download the user started, so with {@link #PROP_HIDE_LOOKUPS} on it is
     * left out of the list, the totals, and every status filter - "downloading"
     * above all, since nothing is being downloaded. Pure decision, applied by
     * I2PSnarkServlet to the list and to each status filter, and kept out of
     * the servlet so it can be pinned by test.
     *
     * @param isLookup true if the torrent is one of our zzzot lookups
     * @param hideLookups the {@link #PROP_HIDE_LOOKUPS} config value
     * @return true if the torrent is listed
     * @since 0.9.72+
     */
    public static boolean isListed(boolean isLookup, boolean hideLookups) {
        return !hideLookups || !isLookup;
    }

    /**
     * <p>Remove lookup torrents from _snarks that have been running longer than
     * {@link #LOOKUP_STALE_MS}. Called periodically after a lookup is submitted.
     *
     * @since 0.9.71+
     */
    private void cleanupStaleLookupTorrents() {
        long now = System.currentTimeMillis();
        // Snapshot the map under its monitor, then decide staleness with the monitor
        // released. Deciding walks every torrent and reaches into its storage, so holding
        // _snarks for it turned a periodic chore into something that could block every
        // other user of the map - including both SimpleTimer workers, whose loss stops
        // the router's stats coalesce sweep. Nothing here mutates the map, so the copy
        // is all the lock is needed for.
        List<Snark> candidates;
        synchronized (_snarks) {
            candidates = new ArrayList<>(_snarks.values());
        }
        List<Snark> stale = new ArrayList<>(0);
        for (Snark snark : candidates) {
            String name = null;
            try { name = snark.getName(); } catch (Exception ignore) { /* name unreadable; the storage-path check below can still identify our lookup */ }
            // Resolving storage touches the filesystem, so only do it when the name alone
            // has not already identified the torrent.
            String basePath = null;
            if (!isLookupTorrent(name, null)) {
                try {
                    Storage st = snark.getStorage();
                    if (st != null && st.getBase() != null)
                        basePath = st.getBase().getPath();
                } catch (Exception ignore) { /* storage unreachable; nothing to clean for this torrent */ }
            }
            Long created = _lookupCreationTimes.get(new SHA1Hash(snark.getInfoHash()));
            if (created != null && isStaleLookup(name, basePath, created, now)) {
                stale.add(snark);
            }
        }
        if (stale.isEmpty()) return;
        if (_log.shouldInfo()) {
            _log.info("Cleaning up stale lookups -> Older than "
                      + DataHelper.formatDuration(LOOKUP_STALE_MS)
                      + " * Torrents: " + stale.size());
        }
        for (Snark snark : stale) {
            byte[] ih = snark.getInfoHash();
            SHA1Hash ihHash = new SHA1Hash(ih);
            _lookupCreationTimes.remove(ihHash);
            _util.setLookupPending(!_lookupCreationTimes.isEmpty());
            try {
                deleteMagnet(snark);
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Deleting a stale lookup magnet failed -> Continuing the cleanup" +
                              "\n* Infohash: " + SnarkLogFormatter.infoHash(ih) +
                              SnarkLogFormatter.error(e));
            }
            // Clean up tmp dir
            try {
                Storage st = snark.getStorage();
                if (st != null) {
                    File base = st.getBase();
                    if (base != null && base.getPath().contains("zzzot-lookup"))
                        FileUtil.rmdir(base, false);
                }
            } catch (Exception ignore) { /* storage unreachable; the stale magnet itself was already removed above */ }
        }
    }

    /**
     * <p>Add and start a FetchAndAdd task. Remove it with {@link #deleteMagnet}.
     *
     * @param torrent must be instanceof FetchAndAdd
     * @throws RuntimeException if the downloader cannot reach I2P
     * @since 0.9.1
     */
    public void addDownloader(Snark torrent) {
        synchronized (_snarks) {
            Snark snark = getTorrentByInfoHash(torrent.getInfoHash());
            if (snark != null) {
                String msg = _t("Download already running: {0}", snark.getBaseName());
                addMessageAndPrint(msg);
                return;
            }
            String name = torrent.getName();
            _magnets.add(name); // Tell the dir monitor not to delete us
            putSnark(name, torrent);
        }
        torrent.startTorrent();
    }

    /**
     * <p>Add a torrent from a MetaInfo. Save the MetaInfo data to filename. Serialized on the add
     * lock to prevent interference from the DirMonitor. This verifies that a torrent with this
     * infohash is not already added. This may take a LONG time to create or check the storage, so
     * the global snarks lock is only held for the duplicate checks.
     *
     * <p>Called from servlet. This is only for the 'create torrent' form.
     *
     * @param metainfo the metainfo for the torrent
     * @param bitfield the current completion status of the torrent, or null
     * @param filename the absolute path to save the metainfo to, generally ending in ".torrent",
     *                 which is also the name of the torrent Must be a filesystem-safe name. If null, will
     *                 generate a name from the metainfo.
     * @param baseFile may be null, if so look in rootDataDir
     * @param dontAutoStart true to add the torrent without starting it
     * @return true if the torrent is now loaded, false if the metainfo could not be saved
     * @throws RuntimeException if the storage for the torrent cannot be created
     * @throws IOException declared for API compatibility; a write failure is reported
     *                     as a queued message and a false return
     * @since 0.8.4
     */
    public boolean addTorrent(
            MetaInfo metainfo,
            BitField bitfield,
            String filename,
            File baseFile,
            boolean dontAutoStart)
            throws IOException {
        // Serialize with the DirMonitor, which also takes this lock in addTorrent()
        synchronized (_addSnarkLock) { // Double-check
            synchronized (_snarks) {
                Snark snark = getTorrentByInfoHash(metainfo.getInfoHash());
                String msg;
                if (snark != null) {
                    msg =
                            _t(
                                    "Torrent with this info hash is already running: {0}",
                                    snark.getBaseName());
                    addMessageAndPrint(msg);
                    return false;
                }
                String filtered = Storage.filterName(metainfo.getName());
                snark = getTorrentByBaseName(filtered);
                if (snark != null) {
                    msg =
                            _t(
                                    "Torrent with the same data location is already running: {0}",
                                    snark.getBaseName());
                    addMessageAndPrint(msg);
                    return false;
                }
                if (filename == null) {
                    File f = new File(getTorrentDir(), filtered + ".torrent");
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    if (f.exists()) {
                        msg =
                                _t("Failed to copy torrent file to {0}", f.getAbsolutePath())
                                        + _t(" - torrent file already exists");
                        addMessageAndPrint(msg);
                        _log.error("[Snark] Torrent file already exists: " + f);
                    }
                    filename = f.getAbsolutePath();
                }
                if (bitfield != null) {
                    saveTorrentStatus(
                            metainfo,
                            bitfield,
                            null,
                            baseFile,
                            0,
                            0,
                            true,
                            (Boolean) null); // no file priorities
                }
            }
            try {
                locked_writeMetaInfo(
                        metainfo, filename, areFilesPublic());
                // Prevent addTorrent from rechecking
                // The long storage check runs without the global snarks lock;
                // addTorrent() re-verifies duplicates under this same add lock
                return addTorrent(filename, baseFile, dontAutoStart);
            } catch (IOException ioe) {
                String msg = _t("Failed to copy torrent file to {0}", filename);
                addMessageAndPrint(msg);
                _log.error("[Snark] Failed to write torrent file", ioe);
                return false;
            }
        }
    }

    /**
     * <p>
     * Add a torrent from a file not in the torrent directory. Copy the file to filename. Holds the
     * snarks lock to prevent interference from the DirMonitor. Caller must verify this torrent is
     * not already added. This may take a LONG time to create or check the storage.
     *
     * @param fromfile where the file is now, presumably in a temp directory somewhere
     * @param filename the absolute path to save the metainfo to, generally ending in ".torrent",
     * which is also the name of the torrent Must be a filesystem-safe name.
     * @param dataDir must exist, or null to default to snark data directory
     * @return true if the file was copied and the torrent added
     * @throws RuntimeException if the newly added torrent cannot be started;
     * {@link org.klomp.snark.Snark#fatal} logs the failure and reports it to
     * the CompleteListener before throwing
     * @throws IOException declared for API compatibility; a copy failure is reported
     * as a queued message and a false return
     * @since 0.8.4
     */
    public boolean copyAndAddTorrent(File fromfile, String filename, File dataDir)
            throws IOException {
        // prevent interference by DirMonitor
        synchronized (_snarks) {
            boolean success = FileUtil.copy(fromfile.getAbsolutePath(), filename, false);
            if (!success) {
                addMessage(_t("Failed to copy torrent file to {0}", filename));
                _log.error("Failed to write torrent file to " + filename);
                return false;
            }
            if (!areFilesPublic()) {
                SecureFileOutputStream.setPerms(new File(filename));
            }
            return addTorrent(filename, null, false, dataDir); // hold the lock for a long time
        }
    }

    /**
     * <p>Write the metainfo to the file, caller must hold the snarks lock to prevent
     * interference from the DirMonitor.
     *
     * @param metainfo The metainfo for the torrent
     * @param filename The absolute path to save the metainfo to, generally ending in
     *                 ".torrent". Must be a filesystem-safe name.
     * @param areFilesPublic true to write with the normal umask permissions, false
     *                       to restrict the file with SecureFileOutputStream
     * @throws IOException if the file already exists or the write fails
     * @since 0.8.4
     */
    private static void locked_writeMetaInfo(
            MetaInfo metainfo, String filename, boolean areFilesPublic) throws IOException {
        File file = new File(filename);
        if (file.exists()) {
            String msg = "Cannot overwrite an existing .torrent file: " + file.getPath();
            throw new IOException(msg);
        }
        try (OutputStream out = areFilesPublic ? new FileOutputStream(filename) : new SecureFileOutputStream(filename)) {
            out.write(metainfo.getTorrentData());
        } catch (IOException ioe) {
            file.delete(); // remove any partial
            throw ioe;
        }
    }

    /** <p>Timestamp for a torrent from the metadata file. A Snark.CompleteListener method. */
    @Override
    public long getSavedTorrentTime(Snark snark) {
        Properties config = getConfig(snark);
        String time = config.getProperty(PROP_META_STAMP);
        if (time == null) {
            return 0;
        }
        return I2PSnarkUtil.parseLong(time, 0);
    }

    /**
     * <p>Saved bitfield for a torrent from the metadata file. Convert "." to a full bitfield. A
     * Snark.CompleteListener method.
     *
     * @return the saved torrent bit field
     */
    @Override
    public BitField getSavedTorrentBitField(Snark snark) {
        MetaInfo metainfo = snark.getMetaInfo();
        if (metainfo == null) {
            return null;
        }
        Properties config = getConfig(snark);
        String bf = config.getProperty(PROP_META_BITFIELD);
        if (bf == null) {
            return null;
        }
        int len = metainfo.getPieces();
        if (bf.equals(".")) {
            BitField bitfield = new BitField(len);
            for (int i = 0; i < len; i++) {
                bitfield.set(i);
            }
            return bitfield;
        }
        byte[] bitfield = Base64.decode(bf);
        if (bitfield == null) {
            return null;
        }
        if (bitfield.length * 8 < len) {
            return null;
        }
        return new BitField(bitfield, len);
    }

    /**
     * <p>Saved priorities for a torrent from the metadata file.
     *
     * @param snark the torrent to load the per-file priorities into
     * @since 0.8.1
     */
    public void loadSavedFilePriorities(Snark snark) {
        MetaInfo metainfo = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (metainfo == null || storage == null) {
            return;
        }
        if (metainfo.getFiles() == null) {
            return;
        }
        Properties config = getConfig(snark);
        String pri = config.getProperty(PROP_META_PRIORITY);
        if (pri != null) {
            int filecount = metainfo.getFiles().size();
            int[] rv = new int[filecount];
            String[] arr = DataHelper.split(pri, ",");
            for (int i = 0; i < filecount && i < arr.length; i++) {
                if (!arr[i].isEmpty()) {
                    rv[i] = I2PSnarkUtil.parseInt(arr[i], 0);
                }
            }
            storage.setFilePriorities(rv);
        }
    }

    /**
     * <p>Base location for a torrent from the metadata file.
     *
     * @param ih the 20-byte infohash of the torrent
     * @return the saved base location, null if not stored, and it need not exist
     * @since 0.9.15
     */
    private File getSavedBaseFile(byte[] ih) {
        Properties config = getConfig(ih);
        String base = config.getProperty(PROP_META_BASE);
        if (base == null) {
            return null;
        }
        return new File(base);
    }

    /**
     * <p>Setting for a torrent from the metadata file.
     *
     * @param snark the torrent whose saved upload total is wanted
     * @return total bytes uploaded, 0 if not found
     * @since 0.9.15
     */
    @Override
    public long getSavedUploaded(Snark snark) {
        Properties config = getConfig(snark);
        if (config != null) {
            return I2PSnarkUtil.parseLong(config.getProperty(PROP_META_UPLOADED), 0);
        }
        return 0;
    }

    /**
     * <p>Setting for a torrent from the metadata file.
     *
     * @param snark the torrent to read the times of
     * @return non-null, rv[0] is added time or 0; rv[1] is completed time or 0
     * @since 0.9.23
     */
    public long[] getSavedAddedAndCompleted(Snark snark) {
        long[] rv = new long[2];
        Properties config = getConfig(snark);
        if (config != null) {
            rv[0] = I2PSnarkUtil.parseLong(config.getProperty(PROP_META_ADDED), 0);
            rv[1] = I2PSnarkUtil.parseLong(config.getProperty(PROP_META_COMPLETED), 0);
        }
        return rv;
    }

    /**
     * <p>Setting for comments enabled from the metadata file. Caller must first check global
     * {@link org.klomp.snark.I2PSnarkUtil#commentsEnabled} Default true.
     *
     * @param snark the torrent to read the setting of
     * @return the saved comments enabled
     * @since 0.9.31
     */
    public boolean getSavedCommentsEnabled(Snark snark) {
        boolean rv = true;
        Properties config = getConfig(snark);
        if (config != null) {
            String s = config.getProperty(PROP_META_COMMENTS);
            if (s != null) {
                rv = Boolean.parseBoolean(s);
            }
        }
        return rv;
    }

    /**
     * <p>Setting for comments enabled in the metadata file.
     *
     * @param snark the torrent to record the setting for
     * @param yes the setting to store
     * @since 0.9.31
     */
    public void setSavedCommentsEnabled(Snark snark, boolean yes) {
        saveTorrentStatus(snark, Boolean.valueOf(yes));
    }

    /**
     * <p>Save the completion status of a torrent and other data in the metadata file.
     * Does nothing for magnets.
     *
     * @param snark the torrent to record
     * @since 0.9.15
     */
    public void saveTorrentStatus(Snark snark) {
        saveTorrentStatus(snark, null);
    }

    /**
     * <p>Save the completion status of a torrent and other data in the metadata file.
     * Does nothing for magnets.
     *
     * @param snark the torrent to save; a magnet, with no metainfo or storage, is skipped
     * @param comments null for no change
     * @since 0.9.31
     */
    private void saveTorrentStatus(Snark snark, Boolean comments) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (meta == null || storage == null) {
            return;
        }
        saveTorrentStatus(
                meta,
                storage.getBitField(),
                storage.getFilePriorities(),
                storage.getBase(),
                snark.getUploaded(),
                storage.getActivity(),
                snark.isStopped(),
                comments);
    }

    /**
     * <p>Save the completion status of a torrent and the current time in the metadata file.
     * The time is a standard long converted to string. The status is either a bitfield
     * converted to Base64 or "." for a completed torrent to save space in the metadata file
     * and in memory.
     *
     * @param metainfo non-null
     * @param bitfield non-null
     * @param priorities may be null
     * @param base may be null
     * @param uploaded total bytes uploaded, stored as the torrent's upload total
     * @param activity last activity time in ms since the epoch, 0 leaves it unset
     * @param stopped true records the torrent as not running, so it is not restarted
     * @param comments null for no change
     * @since 0.9.31
     */
    private void saveTorrentStatus(
            MetaInfo metainfo,
            BitField bitfield,
            int[] priorities,
            File base,
            long uploaded,
            long activity,
            boolean stopped,
            Boolean comments) {
        synchronized (_configLock) {
            locked_saveTorrentStatus(
                    metainfo,
                    bitfield,
                    priorities,
                    base,
                    uploaded,
                    activity,
                    stopped,
                    comments);
        }
    }

    /**
     * <p>Writes one torrent's progress into its config.
     *
     * @param metainfo the torrent's metadata
     * @param bitfield the downloaded pieces
     * @param priorities the file priorities
     * @param base the torrent's data directory
     * @param uploaded the bytes uploaded
     * @param activity the last activity time
     * @param stopped true if the torrent is stopped
     * @param comments true if comments were fetched
     */
    private void locked_saveTorrentStatus(
            MetaInfo metainfo,
            BitField bitfield,
            int[] priorities,
            File base,
            long uploaded,
            long activity,
            boolean stopped,
            Boolean comments) {
        byte[] ih = metainfo.getInfoHash();
        Properties config = getConfig(ih);
        String now = Long.toString(System.currentTimeMillis());
        config.setProperty(PROP_META_STAMP, now);
        if (config.getProperty(PROP_META_ADDED) == null) {
            config.setProperty(PROP_META_ADDED, now);
        }
        String bfs;
        synchronized (bitfield) {
            if (bitfield.complete()) {
                bfs = ".";
                if (config.getProperty(PROP_META_COMPLETED) == null) {
                    config.setProperty(PROP_META_COMPLETED, now);
                }
            } else {
                byte[] bf = bitfield.getFieldBytes();
                bfs = Base64.encode(bf);
                config.remove(PROP_META_COMPLETED);
            }
        }
        config.setProperty(PROP_META_BITFIELD, bfs);
        config.setProperty(PROP_META_UPLOADED, Long.toString(uploaded));
        boolean running = !stopped;
        config.setProperty(PROP_META_RUNNING, Boolean.toString(running));
        if (base != null) {
            config.setProperty(PROP_META_BASE, base.getAbsolutePath());
        }
        if (comments != null) {
            config.setProperty(PROP_META_COMMENTS, comments.toString());
        }
        if (activity > 0) {
            config.setProperty(PROP_META_ACTIVITY, Long.toString(activity));
        }

        // now the file priorities
        if (priorities != null) {
            boolean nonzero = false;
            for (int i = 0; i < priorities.length; i++) {
                if (priorities[i] != 0) {
                    nonzero = true;
                    break;
                }
            }
            if (nonzero) {
                // generate string like -5,,4,3,,,,,,-2 where no number is zero.
                StringBuilder buf = new StringBuilder(2 * priorities.length);
                for (int i = 0; i < priorities.length; i++) {
                    // only output if non-zero
                    if (priorities[i] != 0) {
                        buf.append(Integer.toString(priorities[i]));
                    }
                    if (i != priorities.length - 1) {
                        buf.append(',');
                    }
                }
                config.setProperty(PROP_META_PRIORITY, buf.toString());
            } else {
                config.remove(PROP_META_PRIORITY);
            }
        } else {
            config.remove(PROP_META_PRIORITY);
        }
        // magnet properties, no longer apply, we have the metainfo
        config.remove(PROP_META_MAGNET);
        config.remove(PROP_META_MAGNET_DIR);
        config.remove(PROP_META_MAGNET_DN);
        config.remove(PROP_META_MAGNET_TR);

        // TODO save closest DHT nodes too
        locked_saveTorrentStatus(ih, config);
    }

    /**
     * <p>Save per-torrent config to the single metadata file.
     *
     * @param ih the 20-byte infohash whose metadata entries are replaced
     * @param config the properties to store, without the per-torrent prefix
     * @since 0.9.23
     */
    private void locked_saveTorrentStatus(byte[] ih, Properties config) {
        synchronized (_configLock) {
            String prefix = metaKey(ih, "");
            // Clear old entries for this infohash
            Set<String> toRemove = new HashSet<>(8);
            for (String key : _metadata.stringPropertyNames()) {
                if (key.startsWith(prefix)) {
                    toRemove.add(key);
                }
            }
            for (String key : toRemove) {
                _metadata.remove(key);
            }
            // Write new entries
            for (String key : config.stringPropertyNames()) {
                _metadata.setProperty(prefix + key, config.getProperty(key));
            }
            saveMetadata();
            _configCache.remove(new SHA1Hash(ih));
            if (_log.shouldDebug()) {
                _log.debug("Saved metadata for " + I2PSnarkUtil.toHex(ih));
            }
        }
    }

    /**
     * <p>Remove the status of a torrent from the metadata file.
     *
     * @param snark the torrent whose metadata entries and comment file are dropped
     * @since 0.9.20
     */
    private void removeTorrentStatus(Snark snark) {
        byte[] ih = snark.getInfoHash();
        SHA1Hash hash = new SHA1Hash(ih);
        File comm = commentFile(ih);
        synchronized (_configLock) {
            comm.delete();
            // Purge all metadata entries for this infohash
            String prefix = metaKey(ih, "");
            Set<String> toRemove = new HashSet<>(8);
            for (String key : _metadata.stringPropertyNames()) {
                if (key.startsWith(prefix)) {
                    toRemove.add(key);
                }
            }
            for (String key : toRemove) {
                _metadata.remove(key);
            }
            saveMetadata();
            _configCache.remove(hash);
            if (_log.shouldDebug()) {
                _log.debug("Purged metadata for " + SnarkLogFormatter.torrent(snark));
            }
        }
    }

    /**
     * <p>Remove metadata entries for torrents no longer loaded.
     * Run once at startup.
     *
     * @since 0.9.20
     */
    private void cleanupTorrentStatus() {
        Set<SHA1Hash> torrents = new HashSet<>(32);
        synchronized (_snarks) {
            for (Snark snark : _snarks.values()) {
                torrents.add(new SHA1Hash(snark.getInfoHash()));
            }
        }
        int totalDeleted = 0;
        synchronized (_configLock) {
            Set<String> toRemove = new HashSet<>(8);
            for (String key : _metadata.stringPropertyNames()) {
                if (key.startsWith(META_PREFIX)) {
                    // Extract infohash hex: zmeta.<hex>.prop -> <hex>
                    int dot = key.indexOf('.', META_PREFIX.length());
                    if (dot < 0) {
                        continue;
                    }
                    String hex = key.substring(META_PREFIX.length(), dot);
                    if (hex.length() != 40) {
                        continue;
                    }
                    byte[] ih = new byte[20];
                    try {
                        for (int j = 0; j < 20; j++) {
                            ih[j] = (byte) (Integer.parseInt(hex.substring(j * 2, (j * 2) + 2), 16) & 0xff);
                        }
                    } catch (NumberFormatException nfe) {
                        toRemove.add(key);
                        continue;
                    }
                    if (!torrents.contains(new SHA1Hash(ih))) {
                        toRemove.add(key);
                    }
                }
            }
            for (String key : toRemove) {
                _metadata.remove(key);
                totalDeleted++;
            }
            if (totalDeleted > 0) {
                saveMetadata();
            }
        }
        if (totalDeleted > 0) {
            String msg = "Metadata cleaner removed " + totalDeleted
                    + " orphaned torrent " + (totalDeleted > 1 ? "entries" : "entry");
            if (_log.shouldInfo()) {
                _log.info(msg);
            }
            if (!_context.isRouterContext()) {
                System.out.println(" • " + msg);
            }
        }
    }

    /**
     * <p>Just remember we have it. Stores the magnet info in the metadata file
     * so we can remember the directory, tracker, etc.
     *
     * @param ih the magnet's info hash, which keys the stored marker
     * @param dir may be null
     * @param trackerURL may be null
     * @param dn may be null
     * @since 0.8.4
     */
    public void saveMagnetStatus(byte[] ih, String dir, String trackerURL, String dn) {
        // i2psnark.config file
        String infohash = Base64.encode(ih);
        infohash = infohash.replace('=', '$');
        _config.setProperty(PROP_META_MAGNET_PREFIX + infohash, ".");
        // metadata file
        Properties config = new OrderedProperties();
        config.setProperty(PROP_META_MAGNET, "true");
        if (dir != null) {
            config.setProperty(PROP_META_MAGNET_DIR, dir);
        }
        if (trackerURL != null) {
            config.setProperty(PROP_META_MAGNET_TR, trackerURL);
        }
        if (dn != null) {
            config.setProperty(PROP_META_MAGNET_DN, dn);
        }
        String now = Long.toString(System.currentTimeMillis());
        config.setProperty(PROP_META_ADDED, now);
        config.setProperty(PROP_META_STAMP, now);
        config.setProperty(PROP_META_RUNNING, "true");
        // save
        synchronized (_configLock) {
            saveConfig();
            locked_saveTorrentStatus(ih, config);
        }
    }

    /**
     * <p>Remove the magnet marker from the config.
     *
     * @param ih the magnet's info hash, whose marker to remove
     * @since 0.8.4
     */
    public void removeMagnetStatus(byte[] ih) {
        String infohash = Base64.encode(ih);
        infohash = infohash.replace('=', '$');
        if (_config.remove(PROP_META_MAGNET_PREFIX + infohash) != null) {
            saveConfig();
        }
    }

    /**
     * <p>Count the files in a metainfo file list for the max files per torrent
     * check, excluding BEP 47 padding files (.pad) and parse-renamed padding
     * (_pad); a padded torrent must not be rejected because of its synthetic
     * zero files. Padding is only recognized at the top level, matching the
     * BEP 47 layout and Storage's create-side handling.
     *
     * @param files from {@link org.klomp.snark.MetaInfo#getFiles}, may be null
     * @return the number of non-padding files
     */
    static int countRealFiles(List<List<String>> files) {
        if (files == null) {
            return 0;
        }
        int count = files.size();
        for (List<String> f : files) {
            if (Storage.isPadDir(f.get(0))) {
                count--;
            }
        }
        return count;
    }

    /**
     * <p>Does not really delete on failure, that's the caller's responsibility. Warning - does not
     * validate announce URL - use {@link org.klomp.snark.TrackerClient#isValidAnnounce}.
     *
     * @param info the parsed metainfo to check against the configured limits
     * @return failure message or null on success
     */
    private String validateTorrent(MetaInfo info) {
        List<List<String>> files = info.getFiles();
        int fileCount = files != null ? countRealFiles(files) : 0;
        if (fileCount > _util.getMaxFilesPerTorrent()) {
            return _t("Too many files in \"{0}\" ({1})!", info.getName(), fileCount)
                    + " - limit is "
                    + _util.getMaxFilesPerTorrent()
                    + ", zip them or set "
                    + PROP_MAX_FILES_PER_TORRENT
                    + '='
                    + fileCount
                    + " in "
                    + _configFile.getAbsolutePath()
                    + " and restart";
        } else if ((files == null) && (info.getName().endsWith(".torrent"))) {
            return _t("Torrent file \"{0}\" cannot end in \".torrent\"!", info.getName());
        } else if (info.getPieces() <= 0) {
            return _t("No pieces in \"{0}\"!", info.getName());
        } else if (info.getPieces() > Storage.MAX_PIECES) {
            return _t(
                    "Too many pieces in \"{0}\", limit is {1}!",
                    info.getName(), Storage.MAX_PIECES);
        } else if (info.getPieceLength(0) > Storage.MAX_PIECE_SIZE) {
            // Not formatSize2(long): that emits an HTML thin-space entity, and
            // these strings are shown escaped, so the entity would be the text.
            return _t(
                    "Pieces are too large in \"{0}\" ({1}B)!",
                    info.getName(), DataHelper.formatSize2(info.getPieceLength(0), false))
                    + ' '
                    + _t("Limit is {0}B", DataHelper.formatSize2(Storage.MAX_PIECE_SIZE, false));
        } else if (info.getTotalLength() <= 0) {
            return _t("Torrent \"{0}\" has no data!", info.getName());
        } else if (info.getTotalLength() > Storage.MAX_TOTAL_SIZE) {
            // The limit as a size, not as a raw long: MessageFormat would group
            // the digits of a long argument into "1,073,741,824B".
            return _t(
                    "Torrents larger than {0}B are not supported yet \"{1}\"!",
                    DataHelper.formatSize2(Storage.MAX_TOTAL_SIZE, false), info.getName());
        } else {
            return null;
        } // ok
    }

    /**
     * <p>Stop the torrent, leaving it on the list of torrents unless told to remove it. If
     * shouldRemove is true, removes the torrent's metadata entries also.
     *
     * @param filename canonical .torrent filename of the torrent to stop
     * @param shouldRemove true to drop the torrent from the list and delete its metadata
     * @return the stopped torrent, or null if no torrent has that filename
     */
    public Snark stopTorrent(String filename, boolean shouldRemove) {
        File sfile = new File(filename);
        try {
            filename = sfile.getCanonicalPath();
        } catch (IOException ioe) {
            _log.error("Unable to remove the torrent " + filename, ioe);
            addMessage(
                    _t("Error: Could not remove the torrent {0}", filename)
                            + ": "
                            + ioe.getLocalizedMessage());
            return null;
        }
        Snark torrent = null;
        synchronized (_snarks) {
            if (shouldRemove) {
                torrent = removeSnark(filename);
            } else {
                torrent = _snarks.get(filename);
            }
        }
        if (torrent != null) {
            boolean wasStopped = torrent.isStopped();
            torrent.stopTorrent();
            if (shouldRemove) {
                removeTorrentStatus(torrent);
            }
            if (!wasStopped) {
                addMessageNoEscape(
                        _t("Torrent stopped: {0}", linkify(torrent).replace("Magnet ", "")));
            }
        }
        return torrent;
    }

    /**
     * <p>Stop the torrent, leaving it on the list of torrents unless told to remove it. If
     * shouldRemove is true, removes the torrent's metadata entries also.
     *
     * @param torrent the torrent to stop, may be null
     * @param shouldRemove true to drop the torrent from the list and delete its metadata
     * @since 0.8.4
     */
    public void stopTorrent(Snark torrent, boolean shouldRemove) {
        if (torrent != null) {
            if (shouldRemove) {
                synchronized (_snarks) {
                    removeSnark(torrent);
                }
            }
            boolean wasStopped = torrent.isStopped();
            if (!wasStopped) {
                torrent.stopTorrent();
            }
            if (shouldRemove) {
                removeTorrentStatus(torrent);
            }
        }
    }

    /**
     * <p>Stop the torrent only, leaving it on the list of torrents.
     *
     * @param torrent the torrent to stop, may be null
     * @since 0.9.67+
     */
    public void stopTorrent(Snark torrent) {
        if (torrent != null) {
            boolean wasStopped = torrent.isStopped();
            if (!wasStopped) {
                addMessageNoEscapeAndPrint(
                        _t("Torrent stopped: {0}", linkify(torrent).replace("Magnet ", "")),
                        _t("Torrent stopped: {0}", getSnarkName(torrent)));
                stopTorrent(torrent, false);
            }
        }
    }

    /**
     * <p>Stop the torrent and delete the torrent file itself, but leaving the data behind. Removes
     * saved metadata entries also. Holds the snarks lock to prevent interference from the DirMonitor.
     *
     * @param filename canonical .torrent filename of the torrent to remove
     */
    public void removeTorrent(String filename) {
        Snark torrent;
        // prevent interference by DirMonitor
        synchronized (_snarks) {
            torrent = stopTorrent(filename, true);
            if (torrent == null) {
                return;
            }
            File torrentFile = new File(filename);
            torrentFile.delete();
        }
        addMessageAndPrint(
                _t("Torrent removed: {0}", torrent.getBaseName()),
                _t("Torrent removed: {0}", getSnarkName(torrent)));
    }

    /**
     * <p>This calls {@link #monitorTorrents(File)} once a minute. It also gets the
     * bandwidth limits and loads magnets on first run. For standalone, it also
     * handles checking that the external router is there, and restarting
     * torrents once the router appears.
     */
    private class DirMonitor implements Runnable {
        /** <p>Watches the download directory for added files. */
        private DirMonitor() {}
        public void run() {
            File dataDir = getDataDir();
            File torrentDir = getTorrentDir();
            getStorageSpace(dataDir);
            long delay =
                    (60L * 1000)
                            * getStartupDelayMinutes(); // Don't bother delaying if auto start is
                                                        // false
            boolean autostart = shouldAutoStart();
            if (delay == 0) {
                delay = 30000;
            }
            if (delay > 30000 && autostart) {
                // Build the shared session's tunnels during the startup delay,
                // so the batch can start as soon as the delay elapses instead
                // of waiting on the lease set afterwards
                (new I2PAppThread(
                                new Runnable() {
                                    public void run() {
                                        _util.connect();
                                    }
                                },
                                "SnarkPreCon",
                                true))
                        .start();
                // Make torrents visible in the UI immediately; only their
                // auto-start waits out the configured delay (tunnels are
                // pre-built by SnarkPreConnect during this window). The
                // countdown is added after this pass so clearing it below
                // does not wipe the per-torrent "added" notifications.
                List<Snark> earlyAdded;
                try {
                    synchronized (_snarks) {
                        earlyAdded = monitorTorrents(torrentDir);
                    }
                } catch (RuntimeException e) {
                    _log.error("Scanning the torrent directory failed during the startup delay -> Retrying next pass", e);
                    earlyAdded = Collections.emptyList();
                }
                int id =
                        _messages.addMessageNoEscape(
                                getTime()
                                        + "&nbsp; "
                                        + _t(
                                                "Starting torrents in {0}" + "&hellip;",
                                                DataHelper.formatDuration2(delay)));
                sleep(delay);
                _messages.clearThrough(id); // Remove just the countdown
                if (!earlyAdded.isEmpty()) {
                    startBatch(previouslyRunning(earlyAdded));
                }
            } else if (_context.isRouterContext()) {
                // Wait for client manager to be up so we can get bandwidth limits
                sleep(3000);
            }
            // Immediate first add pass for the non-deferred paths; the loop's
            // first pass below then typically finds nothing new. Deferred mode
            // already added above so torrents are visible during the wait.
            if (!(delay > 30000 && autostart)) {
                List<Snark> earlyAdded;
                try {
                    synchronized (_snarks) {
                        earlyAdded = monitorTorrents(torrentDir);
                    }
                } catch (RuntimeException e) {
                    _log.error("Scanning the torrent directory failed before the loop -> Retrying next pass", e);
                    earlyAdded = Collections.emptyList();
                }
                if (autostart && !earlyAdded.isEmpty()) {
                    startBatch(earlyAdded);
                }
            }
            // Here because we need to delay until I2CP is up although the user will see the default
            // until then
            boolean routerOK = false;
            boolean doMagnets = true;

            String bwMsg =
                    _t("Down bandwidth limit is {0} KB/s", _bwManager.getDownBWLimit() / 1024)
                            + "; "
                            + _t("Up bandwidth limit is {0} KB/s", _util.getMaxUpBW());
            addMessageAndPrint(bwMsg);

            while (_running) {
                torrentDir = getTorrentDir();
                String i2cpConnectMsg =
                        " • "
                                + _t(
                                        "Connecting to I2CP port on I2P instance at {0}",
                                        _util.getI2CPHost() + ':' + _util.getI2CPPort() + "...");
                if (routerOK) {
                    if (_context.isRouterContext() || _util.connected() || _util.isConnecting()) {
                        autostart = shouldAutoStart();
                    }
                } else {
                    // Test if the router is there
                    // For standalone, this will probe the router every 60 seconds if not connected
                    boolean oldOK = routerOK;
                    // standalone, first time only
                    if (doMagnets && !_context.isRouterContext()) {
                        System.out.println(i2cpConnectMsg);
                    }
                    routerOK = getBWLimit();
                    if (routerOK) {
                        autostart = shouldAutoStart();
                        if (autostart && !oldOK && !doMagnets && !_snarks.isEmpty()) {
                            // Start previously added torrents; all of them are
                            // known here, so pool-mates can be started together
                            List<Snark> batch = new ArrayList<>(0);
                            for (Snark snark : _snarks.values()) {
                                Properties config = getConfig(snark);
                                String prop = config.getProperty(PROP_META_RUNNING);
                                if (prop == null || Boolean.parseBoolean(prop)) {
                                    batch.add(snark);
                                }
                            }
                            if (!startBatch(batch)) {
                                routerOK = false;
                                autostart = false;
                            }
                        }
                    } else {
                        autostart = false;
                    }
                }
                List<Snark> added;
                boolean ok = true;
                try {
                    // Don't let this interfere with .torrent files being added or deleted
                    synchronized (_snarks) {
                        added = monitorTorrents(torrentDir);
                    }
                } catch (RuntimeException e) {
                    _log.error("Scanning the torrent directory failed -> Retrying next pass", e);
                    added = Collections.emptyList();
                    ok = false;
                }
                if (_log.shouldDebug()) {
                    // one line per pass, after the scan, so it reports what the pass
                    // found instead of announcing that it is about to look
                    _log.debug("Directory monitor pass -> Scanned "
                               + torrentDir.getAbsolutePath()
                               + " * Torrents added: " + added.size());
                }
                if (autostart && !added.isEmpty()) {
                    // Start OUTSIDE the _snarks lock: startBatch staggers pool
                    // startups with multi-second sleeps that must never block
                    // torrent lookups, or the UI stalls for minutes.
                    // Only torrents that were running when last saved are
                    // restarted; user-stopped ones stay stopped.
                    startBatch(previouslyRunning(added));
                }
                if (doMagnets) {
                    // first run only
                    try {
                        addMagnets(autostart);
                        doMagnets = false;
                    } catch (RuntimeException e) {
                        _log.error("Adding the magnet links failed -> Retrying next pass", e);
                    }

                    if (routerOK && !_snarks.isEmpty()) {
                        addMessage(
                                _t(
                                        "Upload bandwidth limit is {0} KBps to a maximum of {1}"
                                            + " concurrent peers.",
                                        _util.getMaxUpBW(), _util.getMaxUploaders()));
                    }
                    /*
                     * To fix bug where files were left behind, but also good for when user removes snarks when i2p is not running
                     *
                     * Don't run if there was an error, as we would delete the torrent metadata and we don't want to do that.
                     * We'll do the cleanup the next time i2psnark starts. See ticket #1658.
                     */
                    if (ok) {
                        cleanupTorrentStatus();
                    }
                    if (!routerOK) {
                        if (_context.isRouterContext()) {
                            addMessage(_t("Unable to connect to I2P"));
                        } else {
                            String msg =
                                    _t("Error connecting to I2P - check your I2CP settings!")
                                            + ' '
                                            + _util.getI2CPHost()
                                            + ':'
                                            + _util.getI2CPPort();
                            addMessageAndPrint(msg);
                        }
                    }
                }
                // Polling period for scanning data dir for new content
                rereadConfig();
                sleep((long) 30 * 1000);
            }
        }
    }

    /**
     * <p>Logs the free space of a directory in human units.
     *
     * @param dir the directory to measure
     */
    private void getStorageSpace(File dir) {
        long freeSpace = dir.getUsableSpace();
        double freeSpaceGB = freeSpace / (1024.0 * 1024 * 1024);
        int freeSpaceMB = (int) (freeSpace / (1024 * 1024));

        DecimalFormat df = new DecimalFormat("#.#");
        String msg;
        if (freeSpaceMB > 1024) {
            msg =
                    _t(
                            "Storage: {0}GB currently available for downloads on configured data"
                                + " partition",
                            df.format(freeSpaceGB));
        } else {
            msg =
                    _t(
                            "Storage: {0}MB currently available for downloads on configured data"
                                + " partition",
                            freeSpaceMB);
        }

        if (freeSpaceMB < 100) {
            msg =
                    _t(
                            "Warning - Only {0}MB available for downloads on configured data"
                                + " partition",
                            freeSpaceMB);
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Partition containing data directory only has " + freeSpaceMB
                          + "MB free");
            }
        }

        addMessageAndPrint(msg);

        // Also report space on the staging partition when it differs from the data partition
        String tempDir = getTempDirProp();
        if (tempDir != null) {
            checkTempDirSpace(new File(tempDir));
        }
    }

    /**
     * <p>Checks free space on the partition containing the staging (temp)
     * directory and warns when it is low. Incomplete files are written there,
     * so a full temp partition stalls all downloads.
     *
     * @param dir the staging directory
     * @since 0.9.71+
     */
    private void checkTempDirSpace(File dir) {
        long freeSpace = dir.getUsableSpace();
        double freeSpaceGB = freeSpace / (1024.0 * 1024 * 1024);
        int freeSpaceMB = (int) (freeSpace / (1024 * 1024));

        DecimalFormat df = new DecimalFormat("#.#");
        String msg;
        if (freeSpaceMB > 1024) {
            msg =
                    _t(
                            "Temp storage: {0}GB currently available for downloads on configured"
                                + " temp partition",
                            df.format(freeSpaceGB));
        } else {
            msg =
                    _t(
                            "Temp storage: {0}MB currently available for downloads on configured"
                                + " temp partition",
                            freeSpaceMB);
        }

        if (freeSpaceMB < 100) {
            msg =
                    _t(
                            "Warning - Only {0}MB available for downloads on configured temp"
                                + " partition",
                            freeSpaceMB);
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Partition containing temp directory only has " + freeSpaceMB
                          + "MB free");
            }
        }

        addMessageAndPrint(msg);
    }


    /** <p>A Snark.CompleteListener method. */
    @Override
    public void torrentComplete(Snark snark) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        int pieces = snark.getPieces();
        boolean isComplete = pieces >= snark.getNeeded() && snark.getRemainingLength() == 0;
        if (meta == null || storage == null || snark == null || !isComplete) {
            return;
        }

        if (snark.isStorageCompleted() && isComplete && !snark.isNotificationSent()) {
            addMessageNoEscapeAndPrint(
                    _t("Download finished: {0}", linkify(snark)),
                    _t("Download finished: {0}", getSnarkName(snark)));
            snark.setNotificationSent(true);
            ClientAppManager cmgr = _context.clientAppManager();
            if (cmgr != null) {
                ClientApp app = cmgr.getRegisteredApp("desktopgui");
                if (app instanceof NotificationService) {
                    try {
                        ((NotificationService) app).notify(
                                "I2PSnark",
                                null,
                                Log.INFO,
                                _t("I2PSnark"),
                                _t("Download finished: {0}", snark.getName()),
                                getTorrentURL(snark));
                    } catch (RuntimeException e) {
                        // a desktop GUI that cannot notify must not take down the
                        // completion callback for the torrent. No trace: the frames are
                        // the notification call into the GUI, not our own code.
                        if (_log.shouldWarn())
                            _log.warn("Sending a desktop notification failed -> Skipping the notification" +
                                      "\n* Torrent: " + snark.getName() + SnarkLogFormatter.error(e));
                    }
                }
            }
            updateStatus(snark);
        }
    }

    /** <p>A Snark.CompleteListener method. */
    @Override
    public void updateStatus(Snark snark) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (meta != null && storage != null) {
            // Skip persistence for lookup torrents (zzzot name resolution)
            String name = snark.getName();
            if (name != null && (name.startsWith("Lookup [") || name.contains("zzzot-lookup")))
                return;
            try {
                File base = storage.getBase();
                if (base != null && base.getPath().contains("zzzot-lookup"))
                    return;
            } catch (Exception ignore) { /* storage base unavailable; the normal persistence and validation path runs instead */ }
            saveTorrentStatus(
                    meta,
                    storage.getBitField(),
                    storage.getFilePriorities(),
                    storage.getBase(),
                    snark.getUploaded(),
                    storage.getActivity(),
                    snark.isStopped(),
                    (Boolean) null);
        }
    }

    /**
     * <p>We transitioned from magnet mode, we have now initialized our metainfo and storage. The
     * listener should now call getMetaInfo() and save the data to disk. A Snark.CompleteListener
     * method.
     *
     * @return the new name for the torrent or null on error
     * @since 0.8.4
     */
    @Override
    public String gotMetaInfo(Snark snark) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (meta != null && storage != null) {
            // Skip persistence for lookup torrents (zzzot name resolution).
            // Lookup torrents are created with name "Lookup-*" in a temp dir "zzzot-lookup-*".
            // We must not write a .torrent file, save config, or re-register under a new name,
            // as the lookup's finally block will delete the snark. Without this check,
            // gotMetaInfo() would promote the snark into the main data dir and the cleanup
            // would fail to recognize it, leaving a persistent downloading torrent.
            // Return null so Snark.gotMetaInfo() keeps the "Lookup-*" name intact — if we
            // returned the real name, deleteMagnet() would fail to remove the snark from
            // _snarks (key mismatch) and leave a stale entry.
            String snarkName = snark.getName();
            if (snarkName != null && (snarkName.startsWith("Lookup [") || snarkName.contains("zzzot-lookup"))) {
                if (_log.shouldInfo()) {
                    _log.info("Skipping persistence for torrent lookup -> " +
                              "Lookup torrent is transient, deleted after resolving\n* " + snarkName);
                }
                return null;
            }
            try {
                File base = storage.getBase();
                if (base != null && base.getPath().contains("zzzot-lookup")) {
                    if (_log.shouldInfo()) {
                        _log.info("Skipping persistence for torrent lookup -> " +
                                  "Lookup storage is in a temp dir\n* " + snarkName);
                    }
                    return null;
                }
            } catch (Exception ignore) { /* storage base unavailable; fall through to the normal validation below */ }
            String rejectMessage = validateTorrent(meta);
            if (rejectMessage != null) {
                addMessage(rejectMessage);
                snark.stopTorrent();
                return null;
            }
            saveTorrentStatus(
                    meta,
                    storage.getBitField(),
                    null,
                    storage.getBase(),
                    0,
                    0,
                    snark.isStopped(),
                    (Boolean) null);
            // temp for addMessage() in case canonical throws
            String name = storage.getBaseName();
            try {
                // _snarks must use canonical
                name =
                        (new File(getTorrentDir(), storage.getBaseName() + ".torrent"))
                                .getCanonicalPath();
                File nameFile = new File(name);
                File parent = nameFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                // put the announce URL in the file
                String announce = snark.getTrackerURL();
                if (announce != null) {
                    meta = meta.reannounce(announce);
                }
                synchronized (_snarks) {
                    locked_writeMetaInfo(meta, name, areFilesPublic());
                    // put it in the list under the new name
                    removeSnark(snark);
                    putSnark(name, snark);
                }
                _magnets.remove(snark.getName());
                removeMagnetStatus(snark.getInfoHash());
                addMessageNoEscape(_t("Starting torrent: {0}", linkify(snark)));
                return name;
            } catch (IOException ioe) {
                addMessage(_t("Failed to copy torrent file to {0}", name));
                _log.error("Failed to write torrent file", ioe);
            }
        }
        return null;
    }

    /**
     * <p>A Snark.CompleteListener method.
     */
    @Override
    public void fatal(Snark snark, String error) {
        addMessage(error);
    }

    /**
     * <p>A Snark.CompleteListener method.
     *
     * @since 0.9.2
     */
    @Override
    public void addMessage(Snark snark, String message) {
        addMessage(message);
    }

    /**
     * <p>A Snark.CompleteListener method.
     *
     * @since 0.9.4
     */
    @Override
    public void gotPiece(Snark snark) { /* no-op */ }


    /**
     * <p>The path that browses a torrent's files in the webapp, percent-encoded so
     * every character a real file name can hold survives it: a space, '#', '%',
     * '&amp;', '[', and a name outside ASCII. Ends with a slash for a multi-file
     * torrent or one still downloading, where the path is a directory.
     *
     * @param snark the torrent to link to
     * @return the path, absolute from the webapp root, or the webapp root itself
     *         for a torrent without metainfo or storage
     * @since 0.9.72+
     */
    public String getTorrentURL(Snark snark) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (meta == null || storage == null) {
            return _contextPath.endsWith("/") ? _contextPath : _contextPath + '/';
        }
        StringBuilder buf = new StringBuilder(256);
        buf.append(_contextPath);
        // the default instance is deployed at the root, where the context path is
        // "/" and a second slash would make the link protocol-relative
        if (!_contextPath.endsWith("/")) {
            buf.append('/');
        }
        buf.append(URIUtil.encodePath(storage.getBaseName()));
        if (meta.getFiles() != null || !storage.complete()) {
            buf.append('/');
        }
        return buf.toString();
    }

    /**
     * <p>
     * An HTML link to the file if complete and a single file, to the directory if not complete or
     * not a single file, or simply the unlinkified name of the snark if a magnet.
     *
     * @param snark the torrent to link to
     * @return the HTML link, or the escaped base name alone for a magnet or a
     *         torrent without metainfo or storage
     * @since 0.9.23
     */
    private String linkify(Snark snark) {
        MetaInfo meta = snark.getMetaInfo();
        Storage storage = snark.getStorage();
        if (meta == null || storage == null) {
            return DataHelper.escapeHTML(snark.getBaseName().replace("%20", " "));
        }
        StringBuilder buf = new StringBuilder(256);
        buf.append("<a href=\"").append(getTorrentURL(snark)).append("\">")
                .append(DataHelper.escapeHTML(storage.getBaseName().replace("%20", " ")))
                .append("</a>");
        return buf.toString();
    }

    /**
     * <p>Returns the Snark name with URL-encoded spaces replaced by regular spaces. This method is
     * intended for use when sending the Snark name to a terminal log (standalone).
     *
     * @param snark The Snark object to retrieve the name from.
     * @return The Snark name suitable for display in a terminal log.
     */
    private String getSnarkName(Snark snark) {
        String baseName = snark.getBaseName();
        String snarkName = baseName.replace("%20", " ");
        return snarkName;
    }

    /**
     * <p>Add all magnets from the config file.
     *
     * @param autostart true to start each magnet as it is added, in randomized
     *                  pool order with start delays, false to only add them
     * @since 0.8.4
     */
    private void addMagnets(boolean autostart) {
        boolean changed = false;
        List<String> keys = new ArrayList<>(0);
        for (Iterator<?> iter = _config.keySet().iterator(); iter.hasNext(); ) {
            String k = (String) iter.next();
            if (k.startsWith(PROP_META_MAGNET_PREFIX)) {
                String b64 = k.substring(PROP_META_MAGNET_PREFIX.length());
                b64 = b64.replace('$', '=');
                byte[] ih = Base64.decode(b64);
                // ignore value - TODO put tracker URL in value
                if (ih != null && ih.length == 20) {
                    keys.add(k);
                } else {
                    iter.remove();
                    changed = true;
                }
            }
        }
        // Collect all the entries first, so none starts until the whole batch
        // is known; then randomize the pool start order so pool-mates start
        // together. In single-dest mode everything is in one pool, so this
        // randomizes the whole batch's start order
        List<String> ordered = keys;
        if (autostart) {
            Map<Integer, List<String>> byPool = new HashMap<>(keys.size() / 2);
            for (String k : keys) {
                String b64 = k.substring(PROP_META_MAGNET_PREFIX.length());
                b64 = b64.replace('$', '=');
                byte[] ih = Base64.decode(b64);
                int pool = _util.getPoolIndex(ih);
                List<String> members = byPool.get(pool);
                if (members == null) {
                    members = new ArrayList<>(0);
                    byPool.put(pool, members);
                }
                members.add(k);
            }
            List<List<String>> pools = new ArrayList<>(byPool.values());
            Collections.shuffle(pools, _context.random());
            ordered = new ArrayList<>(keys.size());
            for (List<String> members : pools) {
                Collections.shuffle(members, _context.random());
                ordered.addAll(members);
            }
        }
        int started = 0;
        Set<Integer> seenPools = new HashSet<>(0);
        for (String k : ordered) {
            String b64 = k.substring(PROP_META_MAGNET_PREFIX.length());
            b64 = b64.replace('$', '=');
            byte[] ih = Base64.decode(b64);
            Properties config = getConfig(ih);
            String name = config.getProperty(PROP_META_MAGNET_DN);
            if (name == null) {
                name = _t("Magnet") + ' ' + I2PSnarkUtil.toHex(ih);
            }
            String tracker = config.getProperty(PROP_META_MAGNET_TR);
            String dir = config.getProperty(PROP_META_MAGNET_DIR);
            File dirf = (dir != null) ? (new File(dir)) : null;
            if (autostart) {
                int pool = _util.getPoolIndex(ih);
                boolean newPool = (pool < 0) || seenPools.add(pool);
                if (started++ > 0 && newPool) {
                    multiDestStartDelay();
                }
            }
            addMagnet(name, ih, tracker, false, autostart, dirf, this);
        }
        if (changed) {
            saveConfig();
        }
    }

    /**
     * <p>Add torrents found in the given directory. Caller must synchronize on
     * _snarks, and must keep the critical section short - the returned batch
     * is started by the caller AFTER releasing the lock, since starting
     * staggers pools with long sleeps.
     *
     * @param dir the directory scanned for .torrent files
     * @return the newly added torrents, empty if none were added or a fatal error
     *         aborted the pass - never null, so a caller cannot trip over it
     */
    private List<Snark> monitorTorrents(File dir) {
        File[] files = dir.listFiles(new FileSuffixFilter(".torrent"));
        List<String> foundNames = new ArrayList<>(0);
        if (files != null) {
            for (int i = 0; i < files.length; i++) {
                try {
                    foundNames.add(files[i].getCanonicalPath());
                } catch (IOException ioe) {
                    _log.error("Error resolving '" + files[i] + "' in '" + dir, ioe);
                }
            }
            // sort so the initial startup goes in natural order, more or less
            Collections.sort(foundNames, Collator.getInstance());
        }

        Set<String> existingNames = listTorrentFiles();
        // let's find new ones first...
        // Add every new torrent without starting it: nothing may start until
        // the whole batch is known, so pool-mates can be started together
        List<Snark> added = new ArrayList<>(0);
        for (String name : foundNames) {
            if (existingNames.contains(name)) { /* ignored */ } // already known. noop
            else {
                boolean ok = false;
                try {
                    // don't let one bad torrent kill the whole loop
                    ok = addTorrent(name, null, true);
                    if (!ok) {
                        addMessage(_t("Error: Could not add torrent: {0}", name));
                        _log.error("Unable to add torrent: " + name);
                        disableTorrentFile(name);
                    }
                } catch (Snark.RouterException e) {
                    addMessage(
                            _t("Error: Could not add torrent: {0}", name) + ": " + e.getMessage());
                    _log.error(Log.packRow("Unable to add torrent -> Aborting the load pass",
                                           "Torrent: " + name,
                                           "Reason: " + DataHelper.messageOf(e)));
                    // fatal: abort the pass. Returning here skips the cleanup of
                    // torrents whose files are gone, and an empty list tells the
                    // caller to skip autostart for this cycle.
                    return Collections.emptyList();
                } catch (RuntimeException e) {
                    addMessage(
                            _t("Error: Could not add torrent: {0}", name) + ": " + e.getMessage());
                    _log.error(Log.packRow("Unable to add torrent -> Disabling the torrent file",
                                           "Torrent: " + name,
                                           "Reason: " + DataHelper.messageOf(e)));
                    disableTorrentFile(name);
                }
                if (ok) {
                    Snark snark = getTorrent(name);
                    if (snark != null) {
                        added.add(snark);
                    }
                }
            }
        }
        // Don't remove magnet torrents that don't have a torrent file yet
        existingNames.removeAll(_magnets);
        // now let's see which ones have been removed...
        for (String name : existingNames) {
            if (foundNames.contains(name)) { /* ignored */ } // known and still there.  noop
            else { // known, but removed.  drop it
                try {
                    // Snark.fatal() throws a RuntimeException
                    // don't let one bad torrent kill the whole loop
                    stopTorrent(name, true);
                } catch (RuntimeException e) { /* ignored */ } // don't bother with message
            }
        }
        return added;
    }

    /**
     * <p>Translate the given string.
     *
     * @param s the English text to look up in the I2PSnark bundle
     * @return the localized text from the bundle
     */
    private String _t(String s) {
        return _util.getString(s);
    }

    /**
     * <p>Translate the given string with one substitution.
     *
     * @param s the text to translate, containing a {0} placeholder; single quotes
     *          must be doubled
     * @param o the substitution for {0}, not itself translated
     * @return the localized text with {0} replaced by o
     */
    private String _t(String s, Object o) {
        return _util.getString(s, o);
    }

    /**
     * <p>Translate the given string with two substitutions.
     *
     * @param s the text to translate, containing {0} and {1} placeholders; single
     *          quotes must be doubled
     * @param o the substitution for {0}, not itself translated
     * @param o2 the substitution for {1}, not itself translated
     * @return the localized text with {0} and {1} replaced
     */
    private String _t(String s, Object o, Object o2) {
        return _util.getString(s, o, o2);
    }

    /**
     * <p>Unsorted map of name to Tracker object Modifiable, not a copy.
     *
     * @return the tracker map
     * @since 0.9.1
     */
    public Map<String, Tracker> getTrackerMap() {
        return _trackerMap;
    }

    /**
     * <p>Unsorted map of name to TorrentCreateFilter object Modifiable, not a copy.
     *
     * @return the torrent create filter map
     * @since 0.9.62+
     */
    public Map<String, TorrentCreateFilter> getTorrentCreateFilterMap() {
        return _torrentCreateFilterMap;
    }

    /**
     * <p>Returns the current number of configured file filters.
     *
     * @return the create filter count
     * @since 0.9.62+
     */
    public int getCreateFilterCount() {
        return _torrentCreateFilterMap.size();
    }

    /**
     * <p>Unsorted, do not modify.
     *
     * @return the configured trackers, a live view of the tracker map
     */
    public Collection<Tracker> getTrackers() {
        return _trackerMap.values();
    }

    /**
     * <p>Unsorted, do not modify.
     *
     * @return the torrent create filter strings
     * @since 0.9.62+
     */
    public Collection<TorrentCreateFilter> getTorrentCreateFilterStrings() {
        return _torrentCreateFilterMap.values();
    }

    /**
     * <p>Sorted copy.
     *
     * @return the sorted trackers
     * @since 0.9.1
     */
    public List<Tracker> getSortedTrackers() {
        List<Tracker> rv = new ArrayList<>(_trackerMap.values());
        if (!_util.udpEnabled()) {
            for (Iterator<Tracker> iter = rv.iterator(); iter.hasNext(); ) {
                Tracker tr = iter.next();
                if (tr.announceURL.startsWith("udp://")) {
                    iter.remove();
                }
            }
        }
        Collections.sort(rv, new IgnoreCaseComparator());
        return rv;
    }

    /**
     * <p>Sorted copy.
     *
     * @return the sorted torrent create filter strings
     * @since 0.9.62+
     */
    public List<TorrentCreateFilter> getSortedTorrentCreateFilterStrings() {
        List<TorrentCreateFilter> fv =
                new ArrayList<>(_torrentCreateFilterMap.values());
        Collections.sort(fv, new IgnoreCaseComparatorF());
        return fv;
    }

    /**
     * <p>Has the default tracker list been modified?
     *
     * @return whether modified trackers is present
     * @since 0.9.35
     */
    public boolean hasModifiedTrackers() {
        return _config.containsKey(PROP_TRACKERS);
    }

    /** <p>Builds the shared tracker map from the config. */
    private void initTrackerMap() {
        String trackers = _config.getProperty(PROP_TRACKERS);
        if ((trackers == null) || (trackers.trim().length() <= 0))
            trackers = _context.getProperty(PROP_TRACKERS);
        if ((trackers == null) || (trackers.trim().length() <= 0)) {
            setDefaultTrackerMap(true);
        } else {
            String[] toks = DataHelper.split(trackers, ",");
            for (int i = 0; i < toks.length; i += 2) {
                String name = toks[i].trim().replace("&#44;", ",");
                String url = toks[i + 1].trim().replace("&#44;", ",");
                if ((!name.isEmpty()) && (!url.isEmpty())) {
                    String[] urls = DataHelper.split(url, "=", 2);
                    String url2 = urls.length > 1 ? urls[1] : "";
                    _trackerMap.put(name, new Tracker(name, urls[0], url2));
                }
            }
        }
    }

    /**
     * <p>Convert old filter settings to the new config.
     *
     * @since 0.9.62+
     */
    private void convertFiltersToNewConfig() {
        String torrentCreateFilters = _config.getProperty(PROP_TORRENT_CREATE_FILTERS);
        if ((torrentCreateFilters == null) || (torrentCreateFilters.trim().length() <= 1)) {
            return;
        }
        String[] toks = DataHelper.split(torrentCreateFilters, ",");
        for (int i = 0; i < toks.length; i += 2) {
            String name = toks[i].trim().replace("&#44;", ",");
            String filterPattern = toks[i + 1].trim().replace("&#44;", ",");
            if ((!name.isEmpty()) && (!filterPattern.isEmpty())) {
                String[] data = DataHelper.split(filterPattern, "=", 2);
                boolean isDefault = data.length > 1;
                _torrentCreateFilterMap.put(
                        name, new TorrentCreateFilter(name, data[0], "contains", isDefault));
            }
        }
        saveTorrentCreateFilterMap();
    }

    /**
     * <p>Load the torrent-create filter map.
     *
     * @since 0.9.62+
     */
    private void initTorrentCreateFilterMap() {
        String torrentCreateFilters = _config.getProperty(PROP_TORRENT_CREATE_FILTERS);
        if (!((torrentCreateFilters == null) || (torrentCreateFilters.trim().length() <= 0))) {
            convertFiltersToNewConfig();
            _config.remove(PROP_TORRENT_CREATE_FILTERS);
            saveConfig();
            return;
        }

        File f = new File(_configDir + "/" + PROP_TORRENT_FILTERS_CONFIG);
        if (!f.exists()) {
            setDefaultTorrentCreateFilterMap(true);
            return;
        }

        try (FileInputStream file =
                    new FileInputStream(_configDir + "/" + PROP_TORRENT_FILTERS_CONFIG);
             BufferedInputStream buf = new BufferedInputStream(file);
             ObjectInputStream in = new ObjectInputStream(buf)) {
            @SuppressWarnings("unchecked")
            Map<String, TorrentCreateFilter> filterMap =
                    (Map<String, TorrentCreateFilter>) in.readObject();
            for (Map.Entry<String, TorrentCreateFilter> entry : filterMap.entrySet()) {
                _torrentCreateFilterMap.put(entry.getKey(), entry.getValue());
            }
        } catch (IOException ex) {
            String msg = _t("Unable to load torrent create file filter config: ");
            _log.error(msg + DataHelper.messageOf(ex));
            addMessageAndPrint(msg + ex.getMessage());
        } catch (ClassNotFoundException ex) {
            String msg = _t("Unable to load torrent create file filter config: ");
            _log.error(msg + DataHelper.messageOf(ex));
            addMessageAndPrint(msg + ex.getMessage());
        }
    }

    /**
     * <p>Replace the tracker map with the built-in defaults, clearing the config key.
     */
    public void setDefaultTrackerMap() {
        setDefaultTrackerMap(true);
    }

    /**
     * <p>Replace the torrent create filter map with the built-in defaults and persist it.
     *
     * @since 0.9.62+
     */
    public void setDefaultTorrentCreateFilterMap() {
        setDefaultTorrentCreateFilterMap(true);
    }

    /**
     * <p>Restore the default tracker map.
     *
     * @param save true to save the config, and only if a custom tracker list was set
     * @since 0.9.1
     */
    private void setDefaultTrackerMap(boolean save) {
        _trackerMap.clear();
        for (int i = 0; i < DEFAULT_TRACKERS.length - 1; i += 2) {
            String name = DEFAULT_TRACKERS[i];
            if (name.equals("TheBland") && !SigType.ECDSA_SHA256_P256.isAvailable()) {
                continue;
            }
            String[] urls = DataHelper.split(DEFAULT_TRACKERS[i + 1], "=", 2);
            String url2 = urls.length > 1 ? urls[1] : null;
            _trackerMap.put(name, new Tracker(name, urls[0], url2));
        }
        if (save && _config.remove(PROP_TRACKERS) != null) {
            saveConfig();
        }
    }

    /**
     * <p>Restore the default torrent-create filter map.
     *
     * @param save true to write the restored filters to the config
     * @since 0.9.62+
     */
    private void setDefaultTorrentCreateFilterMap(boolean save) {
        _torrentCreateFilterMap.clear();
        for (int i = 0; i < DEFAULT_TORRENT_CREATE_FILTERS.length - 2; i += 3) {
            String name = DEFAULT_TORRENT_CREATE_FILTERS[i];
            String filterPattern = DEFAULT_TORRENT_CREATE_FILTERS[i + 1];
            String filterType = DEFAULT_TORRENT_CREATE_FILTERS[i + 2];
            _torrentCreateFilterMap.put(
                    name, new TorrentCreateFilter(name, filterPattern, filterType, false));
        }
        if (save) {
            saveTorrentCreateFilterMap();
        }
    }

    /**
     * <p>Write the tracker map to the config and save it.
     */
    public void saveTrackerMap() {
        StringBuilder buf = new StringBuilder(2048);
        boolean comma = false;
        for (Map.Entry<String, Tracker> e : _trackerMap.entrySet()) {
            if (comma) {
                buf.append(',');
            } else {
                comma = true;
            }
            Tracker t = e.getValue();
            buf.append(e.getKey().replace(",", "&#44;"))
                    .append(',')
                    .append(t.announceURL.replace(",", "&#44;"));
            if (t.baseURL != null) {
                buf.append('=').append(t.baseURL);
            }
        }
        _config.setProperty(PROP_TRACKERS, buf.toString());
        saveConfig();
    }

    /**
     * <p>Serialize the torrent create filter map to its config file.
     *
     * @since 0.9.62+
     */
    public void saveTorrentCreateFilterMap() {
        try (FileOutputStream file =
                    new FileOutputStream(_configDir + "/" + PROP_TORRENT_FILTERS_CONFIG);
             BufferedOutputStream buf = new BufferedOutputStream(file);
             ObjectOutputStream out = new ObjectOutputStream(buf)) {
            out.writeObject(_torrentCreateFilterMap);
        } catch (IOException ex) {
            String msg = _t("Unable to save torrent create file filter config: ");
            _log.error("[Snark] " + msg + ex);
            addMessageAndPrint(msg + ex.getMessage());
        }
    }

    /**
     * <p>If not connected, thread it, otherwise inline.
     *
     * @param infoHash info hash of the torrent to start
     * @throws RuntimeException if the torrent cannot be started; {@link org.klomp.snark.Snark#fatal}
     * logs the failure and reports it to the
     * CompleteListener before throwing
     * @since 0.9.1
     */
    public void startTorrent(byte[] infoHash) {
        for (Snark snark : _snarks.values()) {
            if (DataHelper.eq(infoHash, snark.getInfoHash())) {
                startTorrent(snark);
                return;
            }
        }
        addMessage(_t("Torrent not found"));
    }

    /**
     * <p>If not connected, thread it, otherwise inline.
     *
     * @param snark the stopped torrent to start
     * @throws RuntimeException if the torrent cannot be started; {@link org.klomp.snark.Snark#fatal}
     * logs the failure and reports it to the
     * CompleteListener before throwing
     * @since 0.9.23
     */
    public void startTorrent(Snark snark) {
        if (snark.isStarting() || !snark.isStopped()) {
            addMessageNoEscapeAndPrint(
                    _t("Torrent already running: {0}", linkify(snark)),
                    _t("Torrent already running: {0}", getSnarkName(snark)));
            return;
        }
        boolean connected = _util.connected();
        if ((!connected) && !_util.isConnecting()) {
            addMessage(_t("Opening the I2P tunnel") + "...");
        }
        boolean isLookup = _magnets.contains(snark.getName())
                || snark.getName().startsWith("Lookup [");
        if (isLookup) {
            // Snark.startTorrent() logs the start with the destination it is
            // listening on, so the log does not need this line as well
            queueAndPrint(_t("Resolving torrent lookup: {0}", linkify(snark)).replace("Magnet ",
                                                                                      ""),
                          _t("Resolving torrent lookup: {0}", getSnarkName(snark))
                            .replace("Magnet ", ""));
        } else {
            queueAndPrint(_t("Starting torrent: {0}", linkify(snark)).replace("Magnet ", ""),
                          _t("Starting torrent: {0}", getSnarkName(snark)).replace("Magnet ", ""));
        }
        if (connected) {
            try {
                snark.startTorrent();
            } catch (RuntimeException re) { /* ignored */ } // Snark.fatal() will log and call fatal() here for user
                                                              // message before throwing
        } else {
            snark.setStarting(); // mark it for the UI
            (new I2PAppThread(new ThreadedStarter(snark), "TorrStarter", true)).start();
            sleep(200);
        }
    }

    /**
     * <p>Always thread it.
     *
     * @since 0.9.1
     */
    public void startAllTorrents() {
        if (!_util.connected()) {
            String msg = _t("Opening the I2P tunnel and starting all torrents.") + "..";
            addMessageAndPrint(msg);
            for (Snark snark : _snarks.values()) {
                snark.setStarting();
            } // mark it for the UI
            _stopping = false;
        }
        (new I2PAppThread(new ThreadedStarter(null), "TorrStAll", true)).start();
        sleep(200);
    }

    /**
     * <p>Start all currently-stopped torrents of the given batch in the
     * background using the same pool-aware staggering and parallel pool
     * startup as {@link #startBatch}. Returns immediately so the caller's request
     * thread is never blocked by tunnel builds.
     *
     * Torrents that are not stopped are ignored, so a repeated invocation
     * while a previous batch is still starting is naturally a no-op.
     *
     * @param batch the candidate torrents
     * @since 0.9.71+
     */
    public void startStoppedTorrents(List<Snark> batch) {
        if (batch == null || batch.isEmpty()) {return;}
        List<Snark> stopped = new ArrayList<>(batch.size());
        for (Snark snark : batch) {
            if (snark.isStopped()) {stopped.add(snark);}
        }
        if (stopped.isEmpty()) {return;}
        if ((!_util.connected()) && !_util.isConnecting()) {
            addMessage(_t("Opening the I2P tunnel") + "...");
            // mark it for the UI until the tunnel comes up
            for (Snark snark : stopped) {snark.setStarting();}
        }
        (new I2PAppThread(() -> startBatch(stopped), "TorrStBatch", true)).start();
    }

    /**
     * <p>Use null constructor param for all.
     *
     * @since 0.9.1
     */
    private class ThreadedStarter implements Runnable {
        /** <p>The torrent to start. */
        private final Snark snark;

        /**
         * <p>Starts one torrent on its own thread.
         *
         * @param s the torrent to start
         */
        public ThreadedStarter(Snark s) {
            snark = s;
        }

        public void run() {
            if (snark != null) {
                if (snark.isStopped()) {
                    try {
                        snark.startTorrent();
                    } catch (RuntimeException re) { /* ignored */ } // Snark.fatal() will log and call fatal() here for user message before
                      // throwing
                }
            } else {
                startAll();
            }
        }
    }

    /**
     * <p>Starts every stopped torrent, staggering the tunnel builds when pools share a destination.
     *
     * @since 0.9.1
     */
    private void startAll() {
        // Collect the stopped torrents first; when they exceed the destination
        // count, group them by pool and randomize the pool order so each pool's
        // tunnel builds are staggered, not the individual torrents'
        List<Snark> stopped = new ArrayList<>(0);
        for (Snark snark : _snarks.values()) {
            if (snark.isStopped()) {
                stopped.add(snark);
            }
        }
        if (_util.getMultiDest() && _randomizeStartupDelay && _util.getMaxDest() > 0 && stopped.size() > _util.getMaxDest()) {
            Map<Integer, List<Snark>> byPool = new HashMap<>(stopped.size() / 2);
            for (Snark snark : stopped) {
                int pool = _util.getPoolIndex(snark.getInfoHash());
                List<Snark> members = byPool.get(pool);
                if (members == null) {
                    members = new ArrayList<>(0);
                    byPool.put(pool, members);
                }
                members.add(snark);
            }
            // Randomize the pool start order
            List<List<Snark>> pools = new ArrayList<>(byPool.values());
            Collections.shuffle(pools, _context.random());
            stopped.clear();
            for (List<Snark> members : pools) {
                stopped.addAll(members);
            }
        }
        int count = 0;
        int started = 0;
        Set<Integer> seenPools = new HashSet<>(0);
        for (Snark snark : stopped) {
            if (_util.getMultiDest() && _randomizeStartupDelay) {
                // Stagger per-pool torrents: only a pool's first torrent builds its
                // tunnels, so wait before the first torrent of each new pool, and
                // start pool-mates together
                int pool = _util.getPoolIndex(snark.getInfoHash());
                if (started++ > 0 && (pool < 0 || seenPools.add(pool))) {
                    sleep(MULTI_DEST_STAGGER_MS);
                }
            }
            try {
                snark.startTorrent();
            } catch (RuntimeException re) { /* ignored */ } // Snark.fatal() will log and call fatal() here for user message before throwing
            if ((count++ & 0x0f) == 15) {
                // try to prevent OOMs
                sleep(250);
            }
        }
    }

    /**
     * <p>Filters a candidate start batch down to the torrents that were running
     * when last saved. A torrent whose per-torrent config has no
     * {@link #PROP_META_RUNNING} entry counts as previously running, matching
     * the auto-start default; one explicitly saved as stopped stays stopped.
     *
     * Used by the startup auto-start paths, where torrents are first loaded
     * without starting them (so pool-mates can batch together) and must then
     * be filtered by their persisted prior status before starting.
     *
     * @param batch candidate torrents, non-null
     * @return the subset that should be auto-started
     * @since 0.9.71+
     */
    private List<Snark> previouslyRunning(List<Snark> batch) {
        List<Snark> rv = new ArrayList<>(batch.size());
        for (Snark snark : batch) {
            Properties config = getConfig(snark);
            if (wasPreviouslyRunning(config)) {
                rv.add(snark);
            }
        }
        return rv;
    }

    /**
     * <p>Returns true if the torrent's persisted config indicates it was running
     * when last saved. A missing entry counts as previously running, matching
     * the auto-start default; an explicitly false entry means it was stopped.
     *
     * @param config the torrent's persisted properties
     * @return true if the torrent should be auto-started
     * @since 0.9.71+
     */
    static boolean wasPreviouslyRunning(Properties config) {
        String prop = config.getProperty(PROP_META_RUNNING);
        return prop == null || Boolean.parseBoolean(prop);
    }

    /**
     * <p>Start a batch of torrents, keeping pool-mates together. All torrents in
     * the batch are already known when this is called, so the destinations can
     * be computed up front: pool-mates are started back-to-back, and only the
     * first torrent of each subsequent pool waits, letting that destination's
     * tunnels build before the next pool's torrents start. The pool start order
     * is randomized so one destination doesn't grab all the early torrents. In
     * single-dest mode the batch order is randomized with no delay between
     * torrents.
     *
     * @param batch the torrents to start
     * @return false if the I2CP connection could not be established, so the
     * caller knows the batch was left for a later pass
     * @since 0.9.71+
     */
    private boolean startBatch(List<Snark> batch) {
        if (batch.isEmpty()) {
            return true;
        }
        // Mark scheduled torrents up front so the UI shows them as queued
        // for autostart from schedule time, not only once their pool begins
        for (Snark snark : batch) {
            if (snark.isStopped()) {snark.setStarting();}
        }
        // Group by pool; in single-dest mode this is one group of all torrents
        Map<Integer, List<Snark>> byPool = new HashMap<>(batch.size() / 2);
        for (Snark snark : batch) {
            int pool = _util.getPoolIndex(snark.getInfoHash());
            List<Snark> members = byPool.get(pool);
            if (members == null) {
                members = new ArrayList<>(0);
                byPool.put(pool, members);
            }
            members.add(snark);
        }
        // Randomize the pool start order, and the order within each pool
        List<List<Snark>> pools = new ArrayList<>(byPool.values());
        Collections.shuffle(pools, _context.random());
        for (List<Snark> members : pools) {
            Collections.shuffle(members, _context.random());
        }
        if (!_context.isRouterContext() && !_util.connected()) {
            // Standalone: connect to the external router inline so a failure is
            // reported back and the DirMonitor keeps probing; in-router, the
            // shared session was pre-connected during the startup delay
            String msg = _t("Connecting to I2P") + "...";
            addMessageAndPrint(
                    msg,
                    _t(
                            "Connecting to I2CP port on I2P instance at {0}",
                            _util.getI2CPHost() + ':' + _util.getI2CPPort() + "..."));
            // getBWLimit() was successful so this should work
            boolean ok = _util.connect();
            if (!ok) {
                msg =
                        _t("Error connecting to I2P - check your I2CP settings!")
                                + ' '
                                + _util.getI2CPHost()
                                + ':'
                                + _util.getI2CPPort();
                addMessageAndPrint(msg);
                // Leave the rest of the batch for a later pass
                return false;
            }
            msg = _t("Connected to I2P at") + ' ' + _util.getI2CPHost() + ':' + _util.getI2CPPort();
            System.out.println(" • " + msg);
        }
        int started = 0;
        for (List<Snark> members : pools) {
            if (started++ > 0) {
                // No-op in single-dest mode or when randomize startup delay is off
                multiDestStartDelay();
                if (!_running) {
                    break; // manager stopped during the delay
                }
            }
            // Start each pool on its own thread: a pool's session creation
            // blocks until its tunnels build, and one slow pool must not hold
            // up the rest of the batch
            (new I2PAppThread(new PoolStarter(members), "SnarkSPool", true)).start();
        }
        return true;
    }

    /**
     * <p>Start the torrents of one pool on its own thread, so each pool's session
     * and tunnel builds proceed in parallel with the other pools.
     *
     * @since 0.9.71+
     */
    private class PoolStarter implements Runnable {
        /** <p>The torrents to start in sequence. */
        private final List<Snark> _members;

        /**
         * <p>Starts a pool of torrents one at a time.
         *
         * @param members the torrents to start
         */
        public PoolStarter(List<Snark> members) {
            _members = members;
        }

        public void run() {
            for (Snark snark : _members) {
                if (!_util.connected()) {
                    String msg = _t("Connecting to I2P") + "...";
                    addMessageAndPrint(
                            msg,
                            _t(
                                    "Connecting to I2CP port on I2P instance at {0}",
                                    _util.getI2CPHost()
                                            + ':'
                                            + _util.getI2CPPort()
                                            + "..."));
                    boolean ok = _util.connect();
                    if (!ok) {
                        if (_context.isRouterContext()) {
                            addMessage(_t("Unable to connect to I2P"));
                        } else {
                            msg =
                                    _t("Error connecting to I2P - check your I2CP settings!")
                                            + ' '
                                            + _util.getI2CPHost()
                                            + ':'
                                            + _util.getI2CPPort();
                            addMessageAndPrint(msg);
                        }
                        // Leave the rest of the pool for a later pass
                        return;
                    } else if (!_context.isRouterContext()) {
                        msg =
                                _t("Connected to I2P at")
                                        + ' '
                                        + _util.getI2CPHost()
                                        + ':'
                                        + _util.getI2CPPort();
                        System.out.println(" • " + msg);
                    }
                }
                addMessageNoEscape(_t("Starting up torrent {0}", linkify(snark)));
                try {
                    snark.startTorrent();
                } catch (Snark.RouterException re) {
                    return;
                } // Snark.fatal() will log and call fatal() here for user
                  // message before throwing
                catch (RuntimeException re) { /* ignored */ } // Snark.fatal() will log and call fatal() here for user
                  // message before throwing
            }
        }
    }

    /**
     * <p>Stop one torrent, notifying trackers per finalShutdown, and adding the
     * "stopping all" message on the first stop.
     *
     * @param snark the torrent to stop
     * @param count number of torrents stopped so far
     * @param finalShutdown if true, notify trackers immediately
     * @return the incremented count
     * @since 0.9.71+
     */
    private int stopTorrent(Snark snark, int count, boolean finalShutdown) {
        if (count == 0) {
            String msg = _t("Stopping all torrents and closing the I2P tunnel.") + "..";
            addMessageAndPrint(msg);
        }
        count++;
        snark.stopTorrent(finalShutdown, true);
        return count;
    }

    /**
     * <p>Stop all running torrents, and close the tunnel after a delay to allow for announces. If
     * called at router shutdown via Jetty shutdown hook -&gt; webapp destroy() -&gt; {@link #stop()}, the
     * tunnel won't actually be closed as the SimpleTimer2 is already shutdown or will be soon, so
     * we delay a few seconds inline.
     *
     * @param finalShutdown if true, sleep at the end if any torrents were running
     * @since 0.9.1
     */
    public void stopAllTorrents(boolean finalShutdown) {
        _stopping = true;
        if (finalShutdown && _log.shouldInfo())
            _log.info("SnarkManager final shutdown");
        int count = 0;
        List<Snark> stopped = new ArrayList<Snark>();
        Collection<Snark> snarks = _snarks.values();
        /*
         * We do two passes so we shutdown the high-priority snarks first.
         * Pass 1: All running, incomplete torrents, to make sure the status
         * gets saved so there will be no recheck on restart.
         */
        for (Snark snark : snarks) {
            if (!snark.isStopped()) {
                Storage storage = snark.getStorage();
                if (storage != null && !storage.complete()) {
                    count = stopTorrent(snark, count, finalShutdown);
                    stopped.add(snark);
                }
            }
        }
        // Pass 2: All the rest of the torrents
        for (Snark snark : snarks) {
            if (!snark.isStopped()) {
                count = stopTorrent(snark, count, finalShutdown);
                stopped.add(snark);
            } else {
                CommentSet cs = snark.getComments();
                if (cs != null) {
                    synchronized (cs) {
                        if (cs.isModified()) {
                            locked_saveComments(snark, cs);
                        }
                    }
                }
            }
        }
        // Give the sessions one bounded window to dispatch their unannounces
        // before any teardown, then tear the stopped destinations down
        long deadline = System.currentTimeMillis() + TrackerClient.unannounceDispatchWait();
        for (Snark snark : stopped) {
            snark.awaitUnannounces(deadline - System.currentTimeMillis());
        }
        for (Snark snark : stopped) {
            snark.teardownSession();
        }
        if (_util.connected()) {
            if (count > 0) {
                DHT dht = _util.getDHT();
                if (dht != null) {
                    dht.stop();
                }
                String msg = _t("Closing I2P tunnel after notifying trackers.") + "..";
                addMessageAndPrint(msg);
                if (finalShutdown) {
                    long toWait = (long) 5 * 1000;
                    if (SystemVersion.isARM()) {
                        toWait *= 2;
                    }
                    sleep(toWait);
                    _util.disconnect();
                    _stopping = false;
                } else {
                    // Only schedule this if not a final shutdown
                    new Disconnector().schedule((long) 60 * 1000);
                }
            } else {
                _util.disconnect();
                _stopping = false;
                addMessage(_t("I2P tunnel closed."));
            }
        }
    }

    /**
     * <p>Disconnects the I2P tunnel when the router shuts down.
     *
     * @since 0.9.1
     */
    private class Disconnector extends SimpleTimer2.TimedEvent {
        /**
         * <p>Closes the I2P tunnel once the delay has passed. The pool is given
         * here because a TimedEvent with no pool is never queued at all - schedule()
         * warns and drops the event.
         */
        private Disconnector() {
            super(_context.simpleTimer2());
        }

        public void timeReached() {
            if (_util.connected()) {
                _util.disconnect();
                _stopping = false;
                addMessage(_t("I2P tunnel closed."));
            }
        }
    }

    /**
     * <p>Restart all running torrents on fresh destinations: stop them all, which
     * destroys their sessions and schedules the Disconnector to close the main
     * session too, then restart only the torrents that were running when the
     * cycle fired, once the old session is gone. Skipped while any torrent is
     * actively downloading, and when the router is already stopping.
     *
     * @since 0.9.71+
     */
    private void cycleDestinations() {
        if (_stopping || !shouldDestCycle()) {
            return;
        }
        List<Snark> running = new ArrayList<>(_snarks.size());
        int downloading = 0;
        for (Snark snark : _snarks.values()) {
            if (!snark.isStopped()) {
                Storage storage = snark.getStorage();
                if (storage != null && !storage.complete()) {
                    downloading++;
                } else {
                    running.add(snark);
                }
            }
        }
        if (downloading > 0) {
            String msg = downloading == 1
                    ? _t("Skipping destination cycle - {0} active download in progress", "1")
                    : _t("Skipping destination cycle - {0} active downloads in progress", String.valueOf(downloading));
            if (_log.shouldInfo()) {
                _log.info(msg);
            }
            if (!_context.isRouterContext()) {
                System.out.println(" • " + msg);
            }
            return; // active download; rotating now would disrupt it
        }
        if (running.isEmpty()) {
            if (_log.shouldInfo()) {
                _log.info("Skipping destination cycle - no running torrents");
            }
            return;
        }
        String msg = _t("No actively downloading torrents - cycling destinations") + "..";
        addMessageAndPrint(msg);
        stopAllTorrents(false);
        new DestCycleRestart(running).schedule(DEST_CYCLE_RESTART_DELAY);
    }

    /**
     * <p>Periodically cycle destinations: stop all running torrents and restart
     * them so their sessions - and with them their destinations - are recreated
     * fresh. Self-reschedules with a random jitter.
     *
     * @since 0.9.71+
     */
    private class DestCycle extends SimpleTimer2.TimedEvent {
        /**
         * <p>Rotates the destination used for announces. The pool is given here
         * because a TimedEvent with no pool is never queued at all - schedule()
         * warns and drops the event.
         */
        private DestCycle() {
            super(_context.simpleTimer2());
        }

        public void timeReached() {
            // stop() ends the chain; without this the self-reschedule keeps
            // the whole manager (and every Snark) reachable after shutdown
            if (_stopping) {
                return;
            }
            try {
                cycleDestinations();
            } finally {
                schedule(DEST_CYCLE_INTERVAL + _context.random().nextInt(DEST_CYCLE_JITTER));
            }
        }
    }

    /**
     * <p>Restart the torrents that were running when the cycle fired, once the
     * stop-all's Disconnector has closed the old session, so the new session -
     * and with it the new destinations - is created on start. Multi-dest pools
     * restart in random order with the startup stagger.
     *
     * @since 0.9.71+
     */
    private class DestCycleRestart extends SimpleTimer2.TimedEvent {
        /** <p>The torrents to restart. */
        private final List<Snark> _running;

        /**
         * <p>Restarts the torrents sharing a cycled destination. The pool is given
         * here because a TimedEvent with no pool is never queued at all - schedule()
         * warns and drops the event.
         *
         * @param running the torrents to restart
         */
        public DestCycleRestart(List<Snark> running) {
            super(_context.simpleTimer2());
            _running = running;
        }

        public void timeReached() {
            _stopping = false;
            Set<Integer> seenPools = new HashSet<>(_running.size() / 2);
            int started = 0;
            for (Snark snark : _running) {
                if (!snark.isStopped()) {
                    continue; // already running, or removed
                }
                if (_util.getMultiDest() && _util.getMaxDest() > 0) {
                    int pool = _util.getPoolIndex(snark.getInfoHash());
                    boolean newPool = (pool < 0) || seenPools.add(pool);
                    if (started++ > 0 && newPool) {
                        multiDestStartDelay();
                        // _running is shadowed by this class's list - check the manager's flag
                        if (!SnarkManager.this._running) {
                            break; // manager stopped during the delay
                        }
                    }
                }
                snark.setStarting();
                (new I2PAppThread(new ThreadedStarter(snark), "TorrStarter", true)).start();
            }
        }
    }

    /**
     * <p>Threaded. Torrent must be stopped.
     *
     * @param snark the stopped torrent to recheck
     * @since 0.9.23
     */
    public void recheckTorrent(Snark snark) {
        if (snark.isStarting() || !snark.isStopped()) {
            addMessage(
                    (_t("Cannot check {0}", snark.getBaseName())
                            + " -> "
                            + _t("Torrent already started")));
            return;
        }
        Storage storage = snark.getStorage();
        if (storage == null) {
            addMessage((_t("Cannot check {0}", snark.getBaseName()) + " -> " + _t("No storage")));
            return;
        }
        (new I2PAppThread(new ThreadedRechecker(snark), "TorrRecheck", true)).start();
        sleep(200);
    }

    /**
     * <p>Rechecks one torrent in a background thread.
     *
     * @since 0.9.23
     */
    private class ThreadedRechecker implements Runnable {
        /** <p>The torrent to recheck. */
        private final Snark snark;

        /**
         * <p>Must have non-null storage.
         *
         * @param s the torrent to recheck
         */
        public ThreadedRechecker(Snark s) {
            snark = s;
        }

        public void run() {
            try {
                if (_log.shouldInfo()) {
                    _log.info("Starting a recheck of " + SnarkLogFormatter.torrent(snark));
                }
                if (!_context.isRouterContext()) {
                    System.out.println(" • "
                                       + (_t("Starting recheck of {}", getSnarkName(snark)))
                                       + "...");
                }
                boolean changed = snark.getStorage().recheck();
                if (changed) {
                    updateStatus(snark);
                }
                if (_log.shouldInfo()) {
                    _log.info("Finished recheck of " + SnarkLogFormatter.torrent(snark) + " -> "
                              + (changed ? "File changes detected" : "Unchanged"));
                }
                String link = linkify(snark);
                if (changed) {
                    int pieces = snark.getPieces();
                    double completion = (pieces - snark.getNeeded()) / (double) pieces;
                    String complete = (new DecimalFormat("0.00%")).format(completion);
                    addMessageNoEscapeAndPrint(
                            _t(
                                    "Finished recheck of torrent {0}, now {1} complete",
                                    link, complete),
                            _t(
                                    "Finished recheck of torrent {0}, now {1} complete",
                                    getSnarkName(snark), complete));
                } else {
                    addMessageNoEscapeAndPrint(
                            _t("Finished recheck of torrent {0}, unchanged", link),
                            _t(
                                    "Finished recheck of torrent {0}, unchanged",
                                    getSnarkName(snark)));
                }
            } catch (IOException e) {
                _log.error("Error rechecking " + SnarkLogFormatter.torrent(snark), e);
                String msg =
                        _t("Error checking torrent {0}", snark.getBaseName())
                                + " -> "
                                + e.getMessage();
                addMessageAndPrint(
                        msg,
                        _t("Error checking torrent {0}", getSnarkName(snark))
                                + " -> "
                                + e.getMessage());
            }
        }
    }

    /**
     * <p>Compare ignoring case, current locale.
     */
    private static class IgnoreCaseComparator implements Comparator<Tracker>, Serializable {
        /** <p>Orders trackers by name, ignoring case. */
        private IgnoreCaseComparator() {}
        /** <p>Fixed id, the comparator is never serialized across versions. */
        private static final long serialVersionUID = 1L;
        /** <p>Orders torrent names by locale collation. */
        private final Collator coll = Collator.getInstance();

        public int compare(Tracker l, Tracker r) {
            return coll.compare(l.name, r.name);
        }
    }

    /**
     * <p>Compare ignoring case, current locale.
     *
     * @since 0.9.62+
     */
    private static class IgnoreCaseComparatorF
            implements Comparator<TorrentCreateFilter>, Serializable {
        /** <p>Orders trackers by name, ignoring case, newest first. */
        private IgnoreCaseComparatorF() {}
        /** <p>Fixed id, the comparator is never serialized across versions. */
        private static final long serialVersionUID = 1L;
        /** <p>Orders torrent names by locale collation. */
        private final Collator coll = Collator.getInstance();

        public int compare(TorrentCreateFilter l, TorrentCreateFilter r) {
            return coll.compare(l.name, r.name);
        }
    }

    /** <p>How long to cache the disk usage string, avoids a statfs per render. */
    private static final long DISK_USAGE_TTL = 30 * 1000;
    /** <p>Last time the disk usage string was computed. */
    private long _diskUsageCheckedAt;
    /** <p>Cached disk usage string. */
    private String _diskUsageCached;

    /**
     * <p>The cached disk usage string for display.
     *
     * @return the disk usage
     * @since 0.9.64+
     */
    public String getDiskUsage() {
        long now = System.currentTimeMillis();
        if (_diskUsageCached != null && now - _diskUsageCheckedAt < DISK_USAGE_TTL) {
            return _diskUsageCached;
        }
        try {
            File dir = getDataDir();
            if (dir == null || !dir.exists()) {
                String msg =
                        _t("Data directory does not exist")
                                + " -> "
                                + _t("Cannot create diskspace bar");
                if (_log.shouldError()) {
                    _log.error("[Snark] " + msg);
                }
                if (!_context.isRouterContext()) {
                    System.out.println(" • " + msg);
                }
                return "";
            }

            long freeSpace = dir.getUsableSpace();
            long totalSpace = dir.getTotalSpace();

            if (totalSpace <= 0) {
                return "";
            }

            double usagePercent = ((totalSpace - freeSpace) / (double) totalSpace) * 100;

            String freeSpaceStr;
            if (freeSpace >= (1024 * 1024 * 1024)) {
                freeSpaceStr = String.format("%.1f G", freeSpace / (double) (1024 * 1024 * 1024));
            } else {
                freeSpaceStr = String.format("%d M", freeSpace / (1024 * 1024));
            }

            String totalSpaceStr =
                    totalSpace >= (1024 * 1024 * 1024)
                            ? String.format("%.1f G", totalSpace / (double) (1024 * 1024 * 1024))
                            : String.format("%d M", totalSpace / (1024 * 1024));

            String title = _t("Data partition") + ": " + freeSpaceStr + " / " + totalSpaceStr;

            String bar =
                    "<span class=volatile id=diskSpace title=\""
                            + title
                            + "\">"
                            + "<span id=diskSpaceInner style='width:%d%%'></span></span>";
            bar = bar.replace(".0", "").replace(" G", "G").replace(" M", "M");

            int gCount = 0;
            int mCount = 0;
            int gIndex = -1;
            int mIndex = -1;

            for (int i = 0; i < bar.length(); i++) {
                char ch = bar.charAt(i);
                if (ch == 'G') {
                    gCount++;
                    if (gIndex == -1) {
                        gIndex = i;
                    }
                } else if (ch == 'M') {
                    mCount++;
                    if (mIndex == -1) {
                        mIndex = i;
                    }
                }
            }

            // remove first 'G' or 'M' if both values are same unit
            if (gCount > 1) {
                bar = bar.substring(0, gIndex) + bar.substring(gIndex + 1);
            } else if (mCount > 1) {
                bar = bar.substring(0, mIndex) + bar.substring(mIndex + 1);
            }
            String rv = String.format(bar, (int) usagePercent);
            _diskUsageCached = rv;
            _diskUsageCheckedAt = now;
            return rv;
        } catch (Exception e) {
            if (_log.shouldError()) {
                _log.error("[Snark] Error retrieving disk usage: " + DataHelper.messageOf(e));
            }
            return "";
        }
    }
}
