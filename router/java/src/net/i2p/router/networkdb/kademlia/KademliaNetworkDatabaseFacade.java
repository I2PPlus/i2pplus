package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.i2p.crypto.SigAlgo;
import net.i2p.crypto.SigType;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.Certificate;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.KeyCertificate;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.kademlia.KBucketSet;
import net.i2p.router.BanLogger;
import net.i2p.router.Banlist;

import net.i2p.client.naming.NamingService;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.FamilyKeyCrypto;
import net.i2p.router.networkdb.reseed.ReseedChecker;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Log;
import net.i2p.util.Translate;
import net.i2p.util.VersionComparator;

/**
 * <p>Kademlia based version of network database.
 * <p>
 * Provides core network database functionality using Kademlia DHT for peer discovery,
 * routing table management, and data storage/lookup operations.
 * Never instantiated directly; see {@link FloodfillNetworkDatabaseFacade}.
 */
public abstract class KademliaNetworkDatabaseFacade extends NetworkDatabaseFacade {
    /** <p>Pattern.compile. */
    private static final Pattern COMMA_SPLIT = Pattern.compile("\\s*,\\s*");
    /** <p>Class logger. */
    protected final Log _log;
    /** <p>Ban logger. */
    private BanLogger _banLogger;
    /** <p>Kbucket set. */
    private KBucketSet<Hash> _kb; // peer hashes sorted into kbuckets, but within kbuckets, unsorted
    /** <p>Data store. */
    private DataStore _ds; // hash to DataStructure mapping, persisted when necessary
    /** <p>Where the data store is pushing the data. */
    private String _dbDir;
    /** <p>Hash objects that we should search on (to fill up a bucket, not to get data). */
    private final Set<Hash> _exploreKeys;
    /** <p>Max peers held awaiting direct-contact verification. @since 0.9.71+. */
    static final int UNVERIFIED_MAX = 1024;
    /**
     * <p>Drop a pending peer from the verification queue after this long; it is
     * still in the netdb, it just stops being a bucket candidate until it
     * proves itself. @since 0.9.71+.
     */
    static final long UNVERIFIED_MAX_AGE = 2 * 60 * 60 * 1000L;
    /**
     * <p>Max bucket entries sharing one IP group — eclipse/Sybil resistance,
     * mirrors kubo's table.go limits. @since 0.9.71+.
     */
    static final int IP_GROUP_BUCKET_LIMIT = 2;
    /**
     * <p>Max entries across all buckets sharing one IP group. @since 0.9.71+.
     */
    static final int IP_GROUP_GLOBAL_LIMIT = 3;
    /**
     * <p>Peers stored in the netdb but not yet in the routing buckets, awaiting
     * direct-contact evidence before insertion (verify-before-add). Filled by
     * {@link #addContact}, drained by {@link #promoteUnverifiedPeers} and
     * the probe cycle. Capped at {@link #UNVERIFIED_MAX}, entries older than
     * {@link #UNVERIFIED_MAX_AGE} are dropped. Hash -&gt; time queued.
     *
     * @since 0.9.71+
     */
    private final Map<Hash, Long> _unverifiedPeers = new ConcurrentHashMap<>(64);
    /** <p>Initialized flag. */
    private boolean _initialized;
    /** <p>Clock independent time of when we started up. */
    private StartExplorersJob _exploreJob;
    /** <p>When was the last time an exploration found something new? */
    private long _lastExploreNew;
    /** <p>_peerSelector. */
    protected final PeerSelector _peerSelector;
    /** <p>_context. */
    protected final RouterContext _context;
    /** <p>Reseed checker. */
    private final ReseedChecker _reseedChecker;
    /** <p>Last RI publish time. */
    private volatile long _lastRIPublishTime;
    /** <p>Negative cache. */
    private NegativeLookupCache _negativeCache;
    /** <p>Network identifier. */
    protected final int _networkID;
    /** <p>Blind cache. */
    private final BlindCache _blindCache;
    /** <p>DB ID. */
    private final Hash _dbid;
    /** <p>Expire leases job. */
    private final Job _elj;
    /** <p>Expire routers job. */
    private final Job _erj;
    /** <p>Property: minimum router version for exploration. */
    static final String PROP_MIN_ROUTER_VERSION = "router.minVersionAllowed";
    /** <p>Config property for blocking own-country peers. */
    public static final String PROP_BLOCK_MY_COUNTRY = "i2np.blockMyCountry";
    /** <p>Config property for IP country override. */
    public static final String PROP_IP_COUNTRY = "i2np.lastCountry";
    /** <p>Config property to block countries by IP. */
    private static final String PROP_BLOCK_COUNTRIES = "router.blockCountries";
    /** <p>Default comma-separated list of blocked countries. */
    private static final String DEFAULT_BLOCK_COUNTRIES = "";
    /** <p>Lowest peer version that may be selected for a KBucket probe. */
    public static final String MIN_ROUTER_VERSION = "0.9.20";
    /** <p>Lowest peer version whose LeaseSets we will store and serve. */
    public static final String MIN_VERSION = "0.9.66";
    /**
     * <p>Introducer slots per transport address. Mirrors UDPAddress.MAX_INTRODUCERS,
     * which is package-private in the transport package - the same deliberate
     * duplication IntroducerLookupJob already carries.
     */
    static final int MAX_INTRO_SLOTS = 5;
    /** <p>Introducer relay tag option prefix ("itag0".."itag4"); required in every slot. */
    private static final String PROP_INTRO_TAG_PREFIX = "itag";
    /** <p>Current minor version identifier for net DB format. */
    public static String CURRENT_VERSION = "0.9.67";
    /** <p>Lock object for netdb access. */
    private final Object kbInitLock = new Object();
    /** <p>Counter for lookups. */
    private final AtomicInteger knownLeaseSetsCount = new AtomicInteger(0);

    /**
     * <p>Map of Hash to RepublishLeaseSetJob for leases we're already managing.
     * Multiple jobs may be queued per destination; new jobs replace old ones.
     */
    private final ConcurrentMap<Hash, Set<RepublishLeaseSetJob>> _publishingLeaseSets =
        new ConcurrentHashMap<>(8);

    /**
     * <p>Queue for batching LeaseSet republishes within a 15-second window.
     * This reduces job queue pressure by consolidating multiple republish jobs into one.
     */
    private final ConcurrentLinkedQueue<Hash> _batchRepublishQueue = new ConcurrentLinkedQueue<>();

    /**
     * <p>Pending set for batch deduplication — a hash is in this set iff it is in the
     * batch queue or being processed. Prevents duplicate entries under rapid
     * {@link #publish(LeaseSet)} calls.
     */
    private final Set<Hash> _batchRepublishPending = ConcurrentHashMap.newKeySet(16);

    /** <p>Track last batch processing time to ensure 15-second window. */
    private volatile long _lastBatchProcessTime = 0;

    /** <p>Batched LeaseSet republishing constants. */
    private static final long BATCH_WINDOW_MS = 15 * 1000L;
    /** <p>Delay in ms between processing batches of netdb entries. */
    private static final long BATCH_PROCESS_DELAY = 5 * 1000L;
    /** <p>Maximum number of entries per batch. */
    private static final int MAX_BATCH_SIZE = 1024;

    /**
     * <p>Interval between client LeaseSet refresh passes. Package-visible so a test
     * can pin the proactive window against it - see {@link #PROACTIVE_REFRESH_THRESHOLD}.
     */
    static final long LOCAL_LEASESET_REFRESH_INTERVAL = 150*1000L;  // 2.5 minutes

    /**
     * <p>How many destinations the client LeaseSet refresh pass names on its one row.
     * A pass that drops a dozen tracked destinations still fits on a second line; the
     * row counts the rest rather than naming them all.
     */
    private static final int MAX_LOGGED_DROPPED = 6;

    /** <p>Singleton job to refresh client LeaseSets - only one instance exists. */
    private volatile RefreshClientLeaseSetsJob _refreshClientLeaseSetsJob; // NOSONAR S1450: created and queued in startup()

    /**
     * <p>Map of remote destination Hash to last access time for LeaseSets we're using as a client.
     * Used to refresh remote LeaseSets we're actively accessing and remove after 150s inactivity.
     */
    private final ConcurrentHashMap<Hash, Long> _clientLeaseSetAccessTime = new ConcurrentHashMap<>(32);

    /**
     * <p>Count of active outbound iterative-search queries per floodfill peer;
     * incremented when a query is dispatched, decremented when it completes or fails.
     */
    private final ConcurrentHashMap<Hash, AtomicInteger> _activeFloodfillQueries = new ConcurrentHashMap<>(1024);

    /**
     * <p>Tracks recently-queried floodfill peers across all concurrent searches to
     * avoid hammering the same floodfill. Entries expire after 60s.
     */
    private final ConcurrentHashMap<Hash, Long> _recentlyQueriedFloodfills = new ConcurrentHashMap<>(1024);

    /**
     * <p>Ceiling on how long a floodfill stays rotated out, in ms. The cooldown in
     * use is the smaller of this and the search window - see
     * {@link #queryCooldownMs(long)}.
     */
    private static final long RECENTLY_QUERIED_MAX_COOLDOWN = 60*1000L;

    /**
     * <p>Floor on the rotation, in ms, so a Tuner that drives the search window to
     * its minimum cannot switch the load-spreading off entirely.
     */
    private static final long RECENTLY_QUERIED_MIN_COOLDOWN = 1000L;

    /**
     * <p>Pure decision: how long a floodfill stays rotated out after a search asks
     * it. Bounded by the search window, because the rotation only pays for
     * itself while a search could still be asking that peer - a peer held out
     * for longer than any search can run is held out past the point where the
     * rotation protects anything. A flat minute did exactly that at a live
     * router's lookup rate of several LeaseSet searches a second: it took the
     * nearest floodfills, the only ones holding a destination's LeaseSet, out of
     * every search that followed the first, and 5,192 searches in 40 minutes
     * ended with no floodfill left to ask at all.
     *
     * @param maxSearchTimeMs the longest an iterative search may run, in ms,
     *                        normally {@link IterativeSearchJob#getMaxSearchTime()};
     *                        0 or less means the window is unknown
     * @return the cooldown to apply, in ms, between
     *         {@link #RECENTLY_QUERIED_MIN_COOLDOWN} and
     *         {@link #RECENTLY_QUERIED_MAX_COOLDOWN}
     * @since 0.9.72+
     */
    static long queryCooldownMs(long maxSearchTimeMs) {
        if (maxSearchTimeMs <= 0)
            return RECENTLY_QUERIED_MAX_COOLDOWN;
        return Math.max(RECENTLY_QUERIED_MIN_COOLDOWN,
                        Math.min(RECENTLY_QUERIED_MAX_COOLDOWN, maxSearchTimeMs));
    }

    /**
     * <p>Keys whose LeaseSet was just rejected by store validation, mapped to when
     * the rejection lapses, in ms since the epoch.
     * <p>A rejected store leaves the NetDb empty, so the next send to that
     * destination re-probes and usually gets the same bad entry back: one live
     * router re-fetched one destination 1,639 times in 133 minutes. The window
     * is long enough to stop that loop and short enough that a destination which
     * republishes cleanly is reachable again well inside its own LeaseSet
     * lifetime. Swept when full, like {@link #_unverifiedPeers}.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _storeRejectedUntil = new ConcurrentHashMap<>(64);

    /** <p>How long a key stays rejected after a failed store validation, in ms. */
    static final long STORE_REJECT_MS = 30 * 60 * 1000L;

    /** <p>Cap on {@link #_storeRejectedUntil}; the map is swept when it is reached. */
    private static final int STORE_REJECT_MAX = 512;

    /**
     * <p>Epoch ms of the first failed search in the current failing run for a
     * destination, keyed by that destination.
     * <p>A destination that has been unreachable for hours ends its outage silently:
     * measured live, a LeaseSet for a destination we had been failing to find for
     * over two hours arrived between two rows 76 seconds apart, with no successful
     * search row and no store row for it anywhere in the logs. The run's start is
     * what makes that arrival a finding, and one row per run is what keeps it from
     * becoming noise. Swept when full, like {@link #_storeRejectedUntil}.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _searchFailingSince = new ConcurrentHashMap<>(64);

    /** <p>Cap on {@link #_searchFailingSince}; the map is swept when it is reached. */
    static final int SEARCH_FAIL_TRACK_MAX = 512;

    /** <p>A failing run older than this is dropped untracked, in ms. */
    static final long SEARCH_FAIL_TRACK_MS = 24 * 60 * 60 * 1000L;

    /**
     * <p>A failing search run shorter than this is ordinary churn - a tunnel
     * blip, one dead floodfill - and its end is not worth a row, in ms.
     * <p>Two minutes is four of the negative cache's own first-trip holds, so a
     * run this long has already refused several lookups.
     */
    static final long SEARCH_RECOVERY_MIN_RUN_MS = 2 * 60 * 1000L;

    /**
     * <p>Epoch ms of the last search that reached the network under this key and
     * brought an entry back, keyed by that key.
     * <p>An entry we fetched seconds ago is what the network holds now - leases run
     * for minutes - so a second search for the same key inside the search's own
     * window returns the same bytes at the cost of another fanout. Measured live on
     * one client's own destination: 243 searches in 85 minutes, 217 of them
     * successful, 3,587 queries sent, in bursts of nine searches inside ten seconds,
     * because the copy each search brought back held no live lease and the next send
     * therefore read the key as missing. Swept when full, like
     * {@link #_searchFailingSince}.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _lsFetchedAt = new ConcurrentHashMap<>(64);

    /** <p>Cap on {@link #_lsFetchedAt}; the map is swept when it is reached. */
    static final int LS_FETCHED_TRACK_MAX = 512;

    /** <p>A fetch stamp older than this is dropped untracked, in ms. */
    static final long LS_FETCHED_TRACK_MS = 10 * 60 * 1000L;

    /**
     * <p>How long one successful fetch of a key answers for it: the shortest gap
     * allowed between two searches for the same key, in ms.
     * <p>Set to the LeaseSet search's own deadline: 15s on the measured router, the
     * Tuner's netdb.maxSearchTime. The gate therefore never delays a re-fetch the
     * search path would have started itself, and one fetch per window per key is the
     * same cadence the background refresh already keeps. Leases run for minutes, so
     * nothing the network can answer about a key changes inside the window.
     *
     * @since 0.9.72+
     */
    static final long RECENT_FETCH_WINDOW_MS = 15 * 1000L;

    /** <p>Cached set of blocked countries - lazily initialized. */
    private volatile Set<String> _blockedCountries;

    /**
     * <p>The search for the given key is no longer active.
     * @param key the key whose search is complete
     */
    void searchComplete(Hash key) {
        if (_log.shouldDebug()) {_log.debug("Search for key [" + key.toShortBase64() + "] finished");}
    }

    /**
     * <p>For 15 minutes after startup, don't fail db entries so that if we were
     * offline for a while, we'll have a chance of finding some live peers with the
     * previous references.
     */
    public static long DONT_FAIL_PERIOD = 15*60*1000L;

    /** <p>Don't probe or broadcast data, just respond and search when explicitly needed. */
    private static final boolean QUIET = false;

    /** <p>Config property for database directory. */
    public static final String PROP_DB_DIR = "router.networkDatabase.dbDir";
    /** <p>Default database directory name. */
    public static final String DEFAULT_DB_DIR = "netDb";

    /** <p>Reseed if below this. */
    static final int MIN_RESEED = ReseedChecker.MINIMUM;

    /**
     * <p>If we have less than this many routers left, don't drop any more,
     * even if they're failing or doing bad stuff.
     * As of 0.9.4, this equals the min for reseeding, so dropping stops
     * at the point where a reseed is forced.
     */
    protected static final int MIN_REMAINING_ROUTERS = MIN_RESEED;

    /**
     * <p>Limits for accepting a dbStore of a router, unless we don't know anyone
     * or just started up -- see {@link #validate(RouterInfo)} below.
     */
    private static final long ROUTER_INFO_EXPIRATION = 36*60*60*1000L;
    /** <p>Minimum RouterInfo expiration time in ms. */
    private static final long ROUTER_INFO_EXPIRATION_MIN = 8*60*60*1000L;
    /** <p>Short RouterInfo expiration time in ms for non-floodfill. */
    private static final long ROUTER_INFO_EXPIRATION_SHORT = 15*60*1000L;
    /** <p>RouterInfo expiration time in ms for floodfill peers. */
    private static final long ROUTER_INFO_EXPIRATION_FLOODFILL = 16*60*60*1000L;

    /** <p>The context of the cached settings. */
    private static volatile RouterContext _cfgCtx;
    /** <p>When the cached settings were refreshed. */
    private static volatile long _cfgRefreshed;
    /** <p>The cached republish threshold. */
    private static volatile long _cachedProactiveRepublishThreshold;
    /** <p>The cached block-my-country flag. */
    private static volatile boolean _cachedBlockMyCountry;
    /** <p>The cached own country. */
    private static volatile String _cachedMyCountry;
    /** <p>The cached minimum allowed version. */
    private static volatile String _cachedMinVersionAllowed;
    /** <p>Interval for refreshing the cached settings. */
    private static final long CONFIG_REFRESH_MS = 30 * 1000L;

    /**
     * <p>Refresh the cached configuration from properties at most once per
     * CONFIG_REFRESH_MS, or immediately when the context changes.
     * Benign race: duplicate refreshes are idempotent writes.
     *
     * @param ctx router context whose properties are read into the cache
     */
    private static void refreshConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (_cfgCtx == ctx && now - _cfgRefreshed < CONFIG_REFRESH_MS)
            return;
        _cachedProactiveRepublishThreshold = ctx.getProperty("i2p.netdb.proactiveRepublishThreshold", 3*60*1000);
        _cachedBlockMyCountry = ctx.getBooleanProperty(PROP_BLOCK_MY_COUNTRY);
        _cachedMyCountry = ctx.getProperty(PROP_IP_COUNTRY);
        _cachedMinVersionAllowed = ctx.getProperty(PROP_MIN_ROUTER_VERSION);
        _cfgCtx = ctx;
        _cfgRefreshed = now;
    }
    /** <p>RouterInfo expiration time in ms for introduced peers. */
    private static final long ROUTER_INFO_EXPIRATION_INTRODUCED = 54*60*1000L;
    /** <p>Property: adjusted RouterInfo expiration time in ms. */
    static final String PROP_ROUTER_INFO_EXPIRATION_ADJUSTED = "router.expireRouterInfo";
    /** <p>Property: delay before validating routers in ms. */
    static final String PROP_VALIDATE_ROUTERS_AFTER = "router.validateRoutersAfter";
    /** <p>Delay in ms before starting explore jobs. */
    private static final long EXPLORE_JOB_DELAY = 5*60*1000L;

    /** <p>Don't let leaseSets go too far into the future. */
    private static final long MAX_LEASE_FUTURE = 15*60*1000L;
    /** <p>Maximum future time in ms for meta leases. */
    private static final long MAX_META_LEASE_FUTURE = 65535*1000L;

    /**
     * <p>Long enough to give us time to start up, but less than 20m, when we
     * start accepting tunnels and could be an IBGW. Actually, we need this
     * soon if we are a new router or other routers have forgotten about us,
     * else we can't build IB exploratory tunnels.
     * Unused.
     */
    protected static final long PUBLISH_JOB_DELAY = 15*1000L;

    /** <p>Maximum number of peers to place in the queue to explore. */
    static final int MAX_EXPLORE_QUEUE = 64;

    /**
     * <p>Kad K — routers kept per distance class. With 256 single-bit leaf
     * buckets this caps routing knowledge at 256 x 64 = 16,384 routers.
     * Was 500 in the old implementation, but that was with B ~= -8.
     */
    private static final int BUCKET_SIZE_DEFAULT = 64;
    /** <p>Property: Kademlia bucket size (K), read once at startup. */
    static final String PROP_BUCKET_SIZE = "router.exploreBucketSize";
    /** <p>Kademlia top-level split factor (B). */
    private static final int KAD_B = 4;

    /**
     * <p>Bucket size (K) from the property, clamped to what KBucketSet accepts.
     *
     * @param context the router context to read the property from
     * @return the bucket size, at least 5
     */
    static int bucketSize(RouterContext context) {
        return (int) Math.max(5, context.getProperty(PROP_BUCKET_SIZE, (long) BUCKET_SIZE_DEFAULT));
    }

    /** <p>Rate limits for netdb operations. */
    private static final long[] RATES = {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Name of the counter for LeaseSets dropped when their leases expired or a
     * lookup failed. The LeaseSet half of {@code netDb.dropAfterLookupFailed},
     * which counts the same event for RouterInfos.
     *
     * @since 0.9.72+
     */
    static final String STAT_LEASESET_DROPPED = "netDb.leaseSetDropped";

    /**
     * <p>Counts stores whose LeaseSet belongs to a different destination than the
     * key it arrived under - a sender that paired the two wrong, which we refuse
     * and do not re-flood. It is the only trace of that class that does not need
     * the floodfill store job at DEBUG: one key carried another destination's
     * LeaseSet 8,582 times in 14 minutes of a live router on 2026-12-16.
     *
     * @since 0.9.72+
     */
    static final String STAT_STORE_KEY_MISMATCH = "netDb.storeKeyMismatch";

    /**
     * <p>The prefix of the stats that count stores a LeaseSet validation refused, one stat
     * per cause, the cause appended. The key-mismatch counter above covers one cause only;
     * the rest - an expired LeaseSet, a bad signature, a future expiry, a clock-skewed
     * publish - were visible only as log rows, so the mix of refusals could not be added up
     * or graphed at all. The cause is part of the name, so the stat list reads as a list of
     * causes and each name is one a log grep can be checked against.
     * <p>This is a prefix and not a stat name: registering it on its own adds a counter
     * named {@code netDb.storeRefused.} with no cause and nothing ever written to it, and
     * the live stats dump showed exactly that empty row. See
     * {@link #addRefusedStat(StatManager, String)}, which creates each cause's stat the
     * first time that cause is refused. Each cause is a {@code [a-z0-9_]+} token, so the
     * whole name survives the Prometheus exporter as well as the console stats page - see
     * {@link #refusalCause(String)}.
     *
     * @since 0.9.72+
     */
    static final String STAT_STORE_REFUSED_PREFIX = "netDb.storeRefused.";

    /**
     * <p>Initializes the Kademlia-based network database facade.
     *
     * @param context the router context
     * @param dbid the unique identifier for this network database
     */
    public KademliaNetworkDatabaseFacade(RouterContext context, Hash dbid) {
        _context = context;
        _dbid = dbid;
        _log = _context.logManager().getLog(getClass());
        _networkID = context.router().getNetworkID();

        if (isClientDb()) {
            _reseedChecker = null;
            _blindCache = null;
            _exploreKeys = null;
            _erj = null;
            _peerSelector = ((KademliaNetworkDatabaseFacade) context.netDb()).getPeerSelector();
        } else {
            _reseedChecker = new ReseedChecker(context);
            _blindCache = new BlindCache(context);
            _exploreKeys = new ConcurrentHashSet<>(64);
            // We don't have a comm system here to check for ctx.commSystem().isDummy()
            // we'll check before starting in startup()
            _erj = new ExpireRoutersJob(_context, this);
            _peerSelector = createPeerSelector();
        }

        _elj = new ExpireLeasesJob(_context, this);
        _banLogger = BanLogger.get(context);
        if (isClientDb() && _log.shouldDebug()) {
            _log.debug("Created the NetDb facade for a client database" +
                       " -> Destination: [" + _dbid.toShortBase32() + "]");
        }

        /* stats */
        context.statManager().createRateStat("netDb.exploreKeySet", "NetDb keys queued for exploration", "NetworkDatabase", RATES);
        context.statManager().createRequiredRateStat("netDb.lookupDeferred", "Deferred NetDb lookups", "NetworkDatabase", RATES);
        // How often an iterative search had candidates left to ask but was held at
        // its concurrent-query cap. This is the only measurement of that cap
        // binding, and the Tuner sizes the cap from it.
        context.statManager().createRequiredRateStat("netDb.searchFanoutCapped",
            "Iterative searches held at the concurrent-query cap", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.negativeCache", "Aborted NetDb lookups (already cached)", "NetworkDatabase", RATES);
        // A drop after a failed lookup fires tens of times a minute on a loaded
        // floodfill, so the count is the visible half and the DEBUG row is one tally
        // per minute, per reason - see dropAfterLookupFailed().
        context.statManager().createRateStat("netDb.dropAfterLookupFailed",
            "RouterInfos dropped from the NetDb after a failed lookup", "NetworkDatabase", RATES);

        /* the following are for StoreJob */
        context.statManager().createRequiredRateStat("netDb.ackTime", "Time peer takes to ACK a DbStore", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.DLMAllZeros", "Message lookups in NetDb with zero key ", "NetworkDatabase", RATES); // HandleDatabaseLookupMessageJob
        context.statManager().createRateStat("netDb.DSMAllZeros", "Messages stored in NetDb with zero key", "NetworkDatabase", RATES); // DatabaseStoreMessage
        context.statManager().createRequiredRateStat("netDb.replyTimeout", "Timeout expiry after a NetDb send (peer fails to reply in time)", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.republishLeaseSetCount", "How often we republish a LeaseSet", "NetworkDatabase", RATES); // RepublishLeaseSetJob
        context.statManager().createRateStat("netDb.republishLeaseSetRemint",
            "How often a republish cycle re-minted a LeaseSet instead of re-flooding it",
            "NetworkDatabase", RATES); // RepublishLeaseSetJob
        // The denominator for the line above: how many cycles wanted a re-mint and
        // were refused for want of an extension. Required, not optional, because
        // the alternative signal is a log row and the ring holds half an hour.
        context.statManager().createRequiredRateStat(RepublishLeaseSetJob.STAT_REMINT_DEFERRED,
            "Re-mints the extension gate refused", "NetworkDatabase", RATES); // RepublishLeaseSetJob
        context.statManager().createRateStat("netDb.republishLeaseSetFail", "How often we fail to republish a LeaseSet", "NetworkDatabase", RATES); // RepublishLeaseSetJob
        context.statManager().createRateStat(RepublishLeaseSetJob.STAT_PUBLISH_UNCONFIRMED,
            "Publications a floodfill did not hold when we checked after its store ack",
            "NetworkDatabase", RATES); // RepublishLeaseSetJob
        // The pair of the counter above. A zero unconfirmed count cannot tell a
        // publication that was checked and found from one that was never checked,
        // and the check now runs on every publish - this is the half that says the
        // check ran and the floodfill held our copy.
        context.statManager().createRateStat(RepublishLeaseSetJob.STAT_PUBLISH_VERIFIED,
            "Routine checks after a store ack that found the floodfill holding our copy",
            "NetworkDatabase", RATES); // RepublishLeaseSetJob
        // The LeaseSet half of the drop counter above, and the reason fail() does
        // not log each one: a floodfill dropped 6,144 LeaseSets in 56 minutes on a
        // live router on 2026-12-07 - about 110 a minute, almost all of them
        // ordinary lease expiry from ExpireLeasesJob - while the RouterInfo half of
        // the same drop ran 139,062 times in seven hours at DEBUG.
        context.statManager().createRateStat(STAT_LEASESET_DROPPED,
            "LeaseSets dropped when their leases expired or a lookup failed",
            "NetworkDatabase", RATES); // KademliaNetworkDatabaseFacade.fail()
        // The stores a sender wrote under the wrong key: refused, not re-flooded,
        // and invisible unless something adds them up. See implicatesKey().
        context.statManager().createRateStat(STAT_STORE_KEY_MISMATCH,
            "Stores whose LeaseSet belongs to another destination than the key",
            "NetworkDatabase", RATES); // KademliaNetworkDatabaseFacade.store()
        // The per-cause refusal counters are created on first use, not here: the causes are
        // the validators' sentences and cannot be enumerated at startup. Registering the
        // prefix itself would add a cause-less counter that stays at zero forever.
        context.statManager().createRateStat("netDb.storeNoTunnel", "Store attempts that found no tunnel to send on", "NetworkDatabase", RATES); // StoreJob
        context.statManager().createRateStat("netDb.storeFailedPeers", "Peers each NetDb must be sent to before failing completely", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.storeLeaseSetSent", "Sent LeaseSet store messages", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.storePeers", "Peers each NetDb must be sent to before success", "NetworkDatabase", RATES);
        context.statManager().createRateStat("netDb.storeRouterInfoSent", "Sent RouterInfo store messages", "NetworkDatabase", RATES);
    }

    /**
     * <p>Checks whether the network database has been fully initialized.
     *
     * @return true if the database is initialized and ready for use, false otherwise
     */
    @Override
    public boolean isInitialized() {return _initialized && _ds != null && _ds.isInitialized();}

    /**
     * <p>Creates a peer selector for the network database. Only applicable for the main database.
     *
     * @return a new PeerSelector instance
     * @throws IllegalStateException if called on a client database
     */
    protected PeerSelector createPeerSelector() {
        if (isClientDb()) {throw new IllegalStateException();}
        return new FloodfillPeerSelector(_context, this);
    }

    /**
     * <p>Returns the main database's peer selector.
     *
     * @return the PeerSelector instance, or null if this is a client database
     */
    public PeerSelector getPeerSelector() {return _peerSelector;}

    /**
     * <p>Reseed checker, or null for a client DB.
     *
     * @return the reseed checker
     */
    @Override
    public ReseedChecker reseedChecker() {
        if (isClientDb()) {return null;}
        return _reseedChecker;
    }

    /**
     * <p>Returns the blind data cache used by this database.
     * <p>
     * We still always use a single blind cache in the main Db(for now),
     * see issue #421 on i2pgit.org/i2p-hackers/i2p.i2p for details.
     * This checks if we're the main DB already and returns our blind
     * cache if we are. If not, it looks up the main Db and gets it.
     *
     * @return the BlindCache instance, never null
     */
    protected BlindCache blindCache() {
        if (!isClientDb()) {return _blindCache;}
        return ((FloodfillNetworkDatabaseFacade) _context.netDb()).blindCache();
    }

    /**
     * <p>KBucketSet for the main DB.
     * @return the main DB's KBucketSet. Client DBs do not have their own.
     */
    KBucketSet<Hash> getKBuckets() {return _kb;}
    /**
     * <p>The data store.
     *
     * @return the backing store used to look up and store kademlia data
     */
    DataStore getDataStore() {return _ds;}

    /**
     * <p>Time of the last explore run.
     *
     * @return the last explore new date
     */
    long getLastExploreNewDate() {return _lastExploreNew;}
    /**
     * <p>Time of the last explore run.
     *
     * @param when the new date
     */
    void setLastExploreNewDate(long when) {_lastExploreNew = when;}

    /**
     * <p>Keys to explore.
     *
     * @return an unmodifiable set, empty until the database is initialized
     */
    public Set<Hash> getExploreKeys() {
        if (!_initialized || isClientDb()) {return Collections.emptySet();}
        return Collections.unmodifiableSet(_exploreKeys);
    }

    /**
     * <p>Remove keys from the exploration set.
     *
     * @param toRemove keys to remove
     */
    public void removeFromExploreKeys(Collection<Hash> toRemove) {
        if (!_initialized || isClientDb()) {return;}
        _exploreKeys.removeAll(toRemove);
        _context.statManager().addRateData("netDb.exploreKeySet", _exploreKeys.size());
    }

    /**
     * <p>Queue keys for exploration.
     *
     * @param keys keys to queue
     */
    public void queueForExploration(Collection<Hash> keys) {
        if (!_initialized || isClientDb()) {
            if (_log.shouldInfo() && !_initialized) {_log.info("Datastore not initialized -> Cannot queue keys for exploration");}
            return;
        }
        // MAX_EXPLORE_QUEUE enforced in loop below
        for (Iterator<Hash> iter = keys.iterator(); iter.hasNext() && _exploreKeys.size() < MAX_EXPLORE_QUEUE;) {
            _exploreKeys.add(iter.next());
        }
        _context.statManager().addRateData("netDb.exploreKeySet", _exploreKeys.size());
    }

    /** <p>Shut down the NetDB and all its jobs. */
    @Override
    public synchronized void shutdown() {
        _initialized = false;
        if (!_context.commSystem().isDummy() && !isClientDb() &&
            _context.router().getUptime() > ROUTER_INFO_EXPIRATION_FLOODFILL + 11*60*1000) {
            Job erj = new ExpireRoutersJob(_context, this); // expire inline before saving RIs in _ds.stop()
            erj.runJob();
        }
        _context.jobQueue().removeJob(_elj);
        if (_erj != null) {_context.jobQueue().removeJob(_erj);}
        if (_kb != null && !isClientDb()) {_kb.clear();}
        if (_ds != null) {_ds.stop();}
        if (_exploreKeys != null) {_exploreKeys.clear();}
        _unverifiedPeers.clear();
        if (_negativeCache != null) {_negativeCache.stop();}
        if (!isClientDb()) {
            BlindCache bc = blindCache();
            if (bc != null) {bc.shutdown();}
        }
    }

    /**
     * <p>Unsupported, do not use.
     *
     * @deprecated Not supported, use the standard restart mechanism instead.
     */
    @Deprecated
    @Override
    public synchronized void restart() {throw new UnsupportedOperationException();}

    /** <p>Rescan the netdb directory for new RouterInfo files. */
    @Override
    public synchronized void rescan() {
        if (isInitialized()) {
            _ds.rescan();
            knownLeaseSetsCount.set(0);
            for (DatabaseEntry entry : _ds.getEntries()) {
                if (entry.isLeaseSet()) {knownLeaseSetsCount.incrementAndGet();}
            }
        }
    }

    /**
     * <p>For the main DB only.
     * Sub DBs are not persisted and must not access this directory.
     *
     * @return null before {@link #startup()} is called; non-null thereafter, even for subdbs.
     */
    String getDbDir() {return _dbDir;}

    /**
     * <p>Check if the database is a client DB.
     *
     * @return true if the database is a client DB, false otherwise
     */
    public boolean isClientDb() {
        // This is a null check in disguise, don't use .equals() here.
        // FNDS.MAIN_DBID is always null. and if _dbid is also null it is not a client Db
        return _dbid != FloodfillNetworkDatabaseSegmentor.MAIN_DBID;
    }

    /**
     * <p>This database's identifier: null for the main NetDB, otherwise the hash
     * of the local destination whose client sub-NetDB this is. Package-visible so
     * the recurring jobs in this package can start a search on the right facade -
     * see {@link ExpireLeasesJob#refreshAboutToExpire}.
     *
     * @return the local destination's hash for a client sub-NetDB, null for the main NetDB
     * @since 0.9.72+
     */
    Hash getDbid() { return _dbid; }

    /**
     * <p>Open the backing store, build the KBuckets, and prime the negative cache
     * and the recurring expiry, refresh, and exploration jobs. Called once by
     * the router at startup.
     *
     * @throws RuntimeException if the on-disk store cannot be opened
     */
    @Override
    public void startup() {
        RouterInfo ri = _context.router().getRouterInfo();
        String dbDir = _context.getProperty(PROP_DB_DIR, DEFAULT_DB_DIR);
        if (isClientDb()) {_kb = ((FloodfillNetworkDatabaseFacade) _context.netDb()).getKBuckets();}
        else {
            synchronized (kbInitLock) {
                _kb = new KBucketSet<>(_context, ri.getIdentity().getHash(),
                                           bucketSize(_context), KAD_B, new StaleContactTrimmer(_context));
            }
        }

        try {
            if (!isClientDb()) {_ds = new PersistentDataStore(_context, dbDir, this);}
            else {_ds = new TransientDataStore(_context);}
        } catch (IOException ioe) {throw new RuntimeException("Unable to initialize NetDb storage", ioe);}

        for (DatabaseEntry entry : _ds.getEntries()) {
            if (entry.isLeaseSet()) {knownLeaseSetsCount.incrementAndGet();}
        }

        _dbDir = dbDir;
        _negativeCache = new NegativeLookupCache(_context);
        if (!isClientDb()) {blindCache().startup();}
        createHandlers();
        _initialized = true;
        long now = _context.clock().now();
        _elj.getTiming().setStartAfter(now + 30*1000);
        _context.jobQueue().addJob(_elj); // expire old leases

        // Periodically refresh client LeaseSets we're using and remove stale ones
        // Use singleton pattern to prevent duplicate jobs in queue
        if (isClientDb()) {
            _refreshClientLeaseSetsJob = new RefreshClientLeaseSetsJob(_context, this);
            _refreshClientLeaseSetsJob.getTiming().setStartAfter(now + LOCAL_LEASESET_REFRESH_INTERVAL);
            _context.jobQueue().addJob(_refreshClientLeaseSetsJob);
        }

        // expire some routers
        // Don't run until after RefreshRoutersJob has run, and after validate() will return invalid for old routers.
        if (!isClientDb() && !_context.commSystem().isDummy()) {
            long down = _context.router().getEstimatedDowntime();
            long delay = 20*60*1000L;
            if (down > 24L*60*60*1000) {delay = 60L*60*1000;}
            _erj.getTiming().setStartAfter(now + delay);
            _context.jobQueue().addJob(_erj);
        }

        if (!QUIET && !isClientDb()) {
            /**
             * <p>Fill the search queue with random keys in buckets that are too small
             * Disabled since {@link net.i2p.kademlia.KBucketImpl#generateRandomKey} is b0rked,
             * and anyway, we want to search for a completely random key,
             * not a random key for a particular kbucket.
             */
            if (_exploreJob == null) {_exploreJob = new StartExplorersJob(_context, this);}

            /**
             * <p>Fire off a group of searches from the explore pool.
             * Don't start it right away, so we don't send searches for random keys out our 0-hop exploratory
             * tunnels (generating direct connections to one or more floodfill peers within seconds of startup).
             * We're trying to minimize the ff connections to lessen the load on the floodfills, and in any case,
             * let's try to build some real expl. tunnels first. No rush, it only runs every 30m.
             */
            _exploreJob.getTiming().setStartAfter(now + EXPLORE_JOB_DELAY);
            _context.jobQueue().addJob(_exploreJob);
        } else if (QUIET) {
            if (_log.shouldWarn())
                _log.warn("NetDb quiet mode enabled -> Exploring and pushing only reactively, " +
                          "not intended for production");
        }
        // PublishLocalRouterInfoJob is now started from Router.setNetDbReady()
    }

    /** <p>Unused, see override. */
    protected void createHandlers() {}

    /**
     * <p>The routers closest to that key in response to a remote lookup.
     * Only used by ../HDLMJ
     * Set MAY INCLUDE our own router - add to peersToIgnore if you don't want.
     *
     * @param key the real key, NOT the routing key
     * @param peersToIgnore can be null
     */
    @Override
    public Set<Hash> findNearestRouters(Hash key, int maxNumRouters, Set<Hash> peersToIgnore) {
        if (!_initialized) {return Collections.emptySet();}
        return new HashSet<>(_peerSelector.selectNearest(key, maxNumRouters, peersToIgnore, _kb));
    }

    /**
     * <p>Check if a floodfill peer is still rotated out of a selection because a
     * search asked it recently.
     *
     * @param peer the floodfill peer
     * @return true if the peer was queried inside the current cooldown, whose
     *         length comes from {@link #queryCooldownMs(long)}
     */
    boolean isRecentlyQueried(Hash peer) {
        Long expiration = _recentlyQueriedFloodfills.get(peer);
        if (expiration == null)
            return false;
        if (expiration > System.currentTimeMillis())
            return true;
        _recentlyQueriedFloodfills.remove(peer, expiration);
        return false;
    }

    /**
     * <p>When a peer stops being "recently queried", so that a caller can rank
     * rotated-out peers by how long ago it last asked them instead of treating
     * every one of them as equally off-limits.
     *
     * @param peer the floodfill peer
     * @return the cooldown end in ms since the epoch, or 0 if the peer is not in
     *         the cooldown right now
     * @since 0.9.72+
     */
    long getQueryCooldownEnd(Hash peer) {
        Long expiration = _recentlyQueriedFloodfills.get(peer);
        return expiration != null && expiration > System.currentTimeMillis() ? expiration : 0L;
    }

    /**
     * <p>Mark a floodfill peer as recently queried. Other searches will avoid
     * this peer for the cooldown period.
     *
     * @param peer the floodfill peer
     */
    void markQueried(Hash peer) {
        long cooldown = queryCooldownMs(IterativeSearchJob.getMaxSearchTime());
        _recentlyQueriedFloodfills.put(peer, System.currentTimeMillis() + cooldown);
    }

    /**
     * <p>Max concurrent outbound IterativeSearch queries per floodfill peer.
     * Above this we'll pick a different floodfill to distribute load.
     */
    private static final int MAX_CONCURRENT_PER_FLOODFILL = 5;

    /**
     * <p>Increment the active outbound query count for a floodfill peer.
     * Call when sendQuery() dispatches a DatabaseLookupMessage to this peer.
     *
     * @param floodfill the floodfill peer
     * @return the new count
     */
    int incrementActiveFloodfillQuery(Hash floodfill) {
        AtomicInteger count = _activeFloodfillQueries.get(floodfill);
        if (count == null) {
            AtomicInteger created = new AtomicInteger(0);
            AtomicInteger raced = _activeFloodfillQueries.putIfAbsent(floodfill, created);
            count = raced != null ? raced : created;
        }
        return count.incrementAndGet();
    }

    /**
     * <p>Decrement the active outbound query count for a floodfill peer.
     * Call when the search for this peer completes, fails, or times out.
     *
     * @param floodfill the floodfill peer
     */
    void decrementActiveFloodfillQuery(Hash floodfill) {
        _activeFloodfillQueries.compute(floodfill, (k, v) -> {
            if (v == null || v.get() <= 1) return null;
            return new AtomicInteger(v.get() - 1);
        });
    }

    /**
     * <p>Check if a floodfill peer already has too many active outbound queries
     * from this router. Spreads the load across available floodfills so no
     * single peer is saturated.
     *
     * @param floodfill the floodfill peer
     * @return true if the peer should be skipped for now
     */
    boolean isFloodfillOverloaded(Hash floodfill) {
        AtomicInteger count = _activeFloodfillQueries.get(floodfill);
        return count != null && count.get() >= MAX_CONCURRENT_PER_FLOODFILL;
    }

    /** <p>Hashes for all known routers. */
    @Override
    public Set<Hash> getAllRouters() {
        if (isClientDb() || !_initialized) {return Collections.emptySet();}
        Set<Hash> result = new HashSet<>();
        for (DatabaseEntry entry : _ds.getEntries()) {
            if (entry.isRouterInfo()) {result.add(entry.getHash());}
        }
        return result;
    }

    /**
     * <p>This used to return the number of routers that were in both the kbuckets
     * AND the data store, which was fine when the kbuckets held everything.
     * But now that is probably not what you want.
     * Just return the count in the data store.
     *
     * @return 0 if this is a client DB
     */
    @Override
    public int getKnownRouters() {
        if (isClientDb() || _ds == null) {return 0;}
        int rv = 0;
        for (DatabaseEntry ds : _ds.getEntries()) {
            if (ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {rv++;}
        }
        return rv;
    }

    /**
     * <p>This is only used by StatisticsManager to publish the count if we are floodfill.
     * So to hide a clue that a popular eepsite is hosted on a floodfill router,
     * only count leasesets that are "received as published", as of 0.7.14.
     * @return the known lease sets
     */
    @Override
    public int getKnownLeaseSets() {
        return isClientDb() ? 0 : knownLeaseSetsCount.get();
    }

    /**
     * <p>Size of the KBucketSet. The KBucketSet contains RIs only.
     *
     * @return the number of RIs in the KBucketSet, or 0 before it is built
     */
    protected int getKBucketSetSize() {
        return _kb == null ? 0 : _kb.size();
    }

    /**
     * <p>BlindData for the given key.
     *
     * @param spk unblinded key
     * @return BlindData or null
     */
    @Override
    public BlindData getBlindData(SigningPublicKey spk) {
        return blindCache().getData(spk);
    }

    /**
     * <p>BlindData to put in the cache.
     *
     * @param bd new BlindData to put in the cache
     */
    @Override
    public void setBlindData(BlindData bd) {
        if (_log.shouldWarn()) {_log.warn("Adding to blind cache: " + bd);}
        blindCache().addToCache(bd);
    }

    /**
     * <p>All cached BlindData.
     *
     * @return every BlindData held in the blind cache
     */
    @Override
    public List<BlindData> getBlindData() {
        return blindCache().getData();
    }

    /**
     * <p>For console ConfigKeyringHelper.
     * @param spk the unblinded public key
     * @return true if removed
     */
    @Override
    public boolean removeBlindData(SigningPublicKey spk) {
        return blindCache().removeBlindData(spk);
    }

    /** <p>Notify the netDB that the routing key changed at midnight UTC. */
    @Override
    public void routingKeyChanged() {
        blindCache().rollover();
        if (_log.shouldInfo()) {_log.info("UTC rollover -> Blind cache updated");}
    }

    /**
     * <p>Validated entry stored locally.
     *
     * @return RouterInfo, LeaseSet, or null, validated
     */
    @Override
    public DatabaseEntry lookupLocally(Hash key) {
        if (!_initialized) {return null;}
        DatabaseEntry rv = _ds.get(key);
        if (rv == null) {return null;}
        int type = rv.getType();
        if (DatabaseEntry.isLeaseSet(type)) {
            LeaseSet ls = (LeaseSet)rv;
            if (ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {return rv;}
            else {
                key = blindCache().getHash(key);
                fail(key);
            }
        } else if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            try {
                if (validate((RouterInfo)rv) == null) {return rv;}
            } catch (IllegalArgumentException iae) { /* ignored */ }
            fail(key);
        }
        return null;
    }

    /**
     * <p>Not for use without validation.
     *
     * @return RouterInfo, LeaseSet, or null, NOT validated
     */
    @Override
    public DatabaseEntry lookupLocallyWithoutValidation(Hash key) {
        if (!_initialized) {return null;}
        return _ds.get(key);
    }

    /**
     * <p>Look up a LeaseSet, locally first.
     * <p>Searches remotely if the LeaseSet is not held locally, is not
     * negative-cached, and is not a local destination this router hosts.
     *
     * @param key the LeaseSet key
     * @param onFindJob run if the LeaseSet is found locally or in the search, may be null
     * @param onFailedLookupJob run if the lookup cannot be attempted or fails, may be null
     * @param timeoutMs how long to wait for the search before failing
     */
    @Override
    public void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs) {
        lookupLeaseSet(key, onFindJob, onFailedLookupJob, timeoutMs, null);
    }

    /**
     * <p>Lookup using the client's tunnels
     * Use {@link #lookupDestination} if you don't need the LS or don't need it validated.
     * <p>A negative-cached key is not searched again: the failure job is run
     * instead. A client sub-NetDb local miss for a destination this router
     * hosts also fails without a search, since only the main NetDb holds such
     * a LeaseSet. A main-NetDb miss for the same key fails without a search too:
     * we publish that LeaseSet, so the network holds no copy our own store has
     * not already outlived.
     *
     * @param key the LeaseSet key
     * @param onFindJob run if the LeaseSet is found locally or in the search, may be null
     * @param onFailedLookupJob run if the router is uninitialized, the key is
     *                          negative-cached, or the search fails, may be null
     * @param timeoutMs how long to wait for the search before failing
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     */
    @Override
    public void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob,
                               long timeoutMs, Hash fromLocalDest) {
        if (!_initialized) {
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return;
        }
        LeaseSet ls = lookupLeaseSetLocally(key);
        if (ls != null) {
            if (onFindJob != null) {_context.jobQueue().addJob(onFindJob);}
            return;
        }
        boolean isClientDb = isClientDb();
        boolean isLocalDest = isLocalDestination(key);
        // The negative cache is only consulted when no earlier gate applies, so
        // the netDb.negativeCache abort stat counts what it always counted - and a
        // key we host never reaches it, because the hosted gate answers it first.
        boolean negativeCached = !isLocalDest && isNegativeCached(key);
        int fastFail = lookupFastFail(isClientDb, isLocalDest, negativeCached);
        if (fastFail == LOOKUP_SEARCH_STARTED) {
            key = blindCache().getHash(key);
            search(key, onFindJob, onFailedLookupJob, timeoutMs, true, fromLocalDest);
        } else {
            if (_log.shouldInfo()) {
                // No search is started on any of these paths, whatever the older
                // wording said: the failure callback runs in this same millisecond.
                _log.info("LeaseSet [" + key.toShortBase32() +
                          "] not in local store -> " + lookupFastFailText(fastFail));
            }
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
        }
    }

    /**
     * <p>Why a LeaseSet lookup for this key would end without searching the
     * network, as one of the {@code LOOKUP_*} codes in
     * {@link net.i2p.router.NetworkDatabaseFacade}, or
     * {@code LOOKUP_SEARCH_STARTED} when a search would run.
     *
     * <p>A caller that reports the failure afterwards cannot tell the fast paths
     * from a real search by timing alone: a negative-cache abort returns in
     * milliseconds and a search that runs to its deadline returns in seconds,
     * but both arrive through the same failure callback. This asks the same
     * gates {@link #lookupLeaseSet(Hash, Job, Job, long, Hash)} is about to ask,
     * before it runs, so the reason is recorded while it is still true - the
     * negative cache is populated by a failed search, so reading it afterwards
     * would blame the cache for every timeout.
     *
     * <p>Records no abort stat, unlike the lookup itself. A LeaseSet found in
     * the local store never fails, so a code naming a fast path is only read by
     * a caller that did fail.
     *
     * @param key the LeaseSet key, null returns {@code LOOKUP_SEARCH_STARTED}
     * @return the code for the gate that stops the lookup, or
     *         {@code LOOKUP_SEARCH_STARTED}
     * @since 0.9.72+
     */
    public int leaseSetLookupFastFail(Hash key) {
        if (!isInitialized()) {return LOOKUP_FAILED_NOT_INITIALIZED;}
        boolean isClientDb = isClientDb();
        boolean isLocalDest = isLocalDestination(key);
        if (shouldFailLocalWithoutRemoteSearch(isClientDb, isLocalDest)) {
            return LOOKUP_FAILED_LOCAL_NOT_STORED;
        }
        if (isLocalDest) {return LOOKUP_FAILED_HOSTED_NOT_PUBLISHED;}
        if (peekNegativeCached(key)) {return LOOKUP_FAILED_NEGATIVE_CACHE;}
        if (redundantLeaseSetSearch(key)) {return LOOKUP_FAILED_RECENTLY_FETCHED;}
        return LOOKUP_SEARCH_STARTED;
    }

    /**
     * <p>Whether a LeaseSet search under this key would repeat a fetch that finished
     * inside {@link #RECENT_FETCH_WINDOW_MS} and brought back an entry with no live
     * lease. Read by the gate that refuses the search and by the wording that
     * explains the refusal, so the two cannot disagree about which gate fired.
     *
     * @param key the key the search would run under
     * @return true to skip the search
     * @since 0.9.72+
     */
    boolean redundantLeaseSetSearch(Hash key) {
        return searchIsRedundant(_lsFetchedAt.get(key), heldLeaseSetHasNoLiveLease(key),
                                 _context.clock().now(), RECENT_FETCH_WINDOW_MS);
    }

    /**
     * <p>The fast-fail decision, with the gates already read, so
     * {@link #lookupLeaseSet(Hash, Job, Job, long, Hash)} and
     * {@link #leaseSetLookupFastFail(Hash)} cannot drift apart.
     *
     * <p>A destination this router hosts is never searched for on any facade. On a
     * client sub-NetDb the answer is in the main NetDb, where publish() mirrors it.
     * On the main NetDb we are the only publisher, so the network can hold nothing
     * but a copy we published, and a copy that outlived our own store names
     * tunnels this router no longer has - the search would hand the caller a
     * LeaseSet whose leases are already gone. Measured on a live router on
     * 2026-12-23: 27 searches over the day's logs asked the network for a LeaseSet
     * of a destination this router hosts, and every one of them failed.
     *
     * <p>The hosted check runs before the negative cache, so a key we host is
     * reported as what we hold rather than as a search the NetDb gave up on.
     *
     * @param isClientDb true when this facade is a client sub-NetDb
     * @param isLocalDest true when the key is a destination hosted on this router
     * @param negativeCached true when the key is in the NetDb negative cache
     * @return the code for the first gate that stops the lookup, or
     *         {@code LOOKUP_SEARCH_STARTED}
     * @since 0.9.72+
     */
    static int lookupFastFail(boolean isClientDb, boolean isLocalDest, boolean negativeCached) {
        if (shouldFailLocalWithoutRemoteSearch(isClientDb, isLocalDest)) {
            return LOOKUP_FAILED_LOCAL_NOT_STORED;
        }
        if (isLocalDest) {return LOOKUP_FAILED_HOSTED_NOT_PUBLISHED;}
        if (negativeCached) {return LOOKUP_FAILED_NEGATIVE_CACHE;}
        return LOOKUP_SEARCH_STARTED;
    }

    /**
     * <p>Whether a client sub-NetDb local miss for a destination this router
     * hosts must fail immediately instead of starting a network search.
     * Locally-published LeaseSets live in the main NetDb (mirrored on publish);
     * querying floodfills for our own key is always wasted work and the client
     * sub-Db path has no reply routing for that search.
     *
     * @param isClientDb true when this facade is a client sub-NetDb
     * @param isLocalDest true when the key is a destination hosted on this router
     * @return true to fail without a remote search
     * @since 0.9.71+
     */
    static boolean shouldFailLocalWithoutRemoteSearch(boolean isClientDb, boolean isLocalDest) {
        return isClientDb && isLocalDest;
    }

    /**
     * <p>Whether a client sub-NetDb local miss should be re-checked in the
     * main NetDb. Only for destinations we host; remote keys must stay
     * isolated in the caller's sub-NetDb.
     *
     * @param isClientDb true when this facade is a client sub-NetDb
     * @param isLocalDest true when the key is a destination hosted on this router
     * @param foundLocally true when this facade already held a current LeaseSet
     * @return true to consult the main NetDb
     * @since 0.9.71+
     */
    static boolean shouldFallbackLocalLookupToMain(boolean isClientDb, boolean isLocalDest, boolean foundLocally) {
        return isClientDb && isLocalDest && !foundLocally;
    }

    /**
     * <p>Whether the key is one of our own destinations.
     * <p>Also used by the floodfill facade to decide how widely to store an
     * entry: only a LeaseSet we are authoritative for is worth placing on
     * several floodfills at once.
     *
     * @param key destination hash to test, null returns false
     * @return true if the key is a destination currently registered locally
     */
    protected boolean isLocalDestination(Hash key) {
        return key != null && _context.clientManager() != null && _context.clientManager().isLocal(key);
    }

    /**
     * <p>Main (router) NetDb facade, or null if unavailable.
     *
     * @return the main facade, or null
     */
    private KademliaNetworkDatabaseFacade getMainFacade() {
        NetworkDatabaseFacade ndb = _context.netDb();
        if (ndb instanceof KademliaNetworkDatabaseFacade) {return (KademliaNetworkDatabaseFacade) ndb;}
        return null;
    }

    /**
     * <p>Unconditionally lookup using the client's tunnels, with no jobs.
     * No local lookup and no LeaseSet validation. Use this to refresh a
     * LeaseSet before expiration.
     * <p>The one check that does apply is the negative cache: a
     * negative-cached key returns without searching, since a recent search
     * already established that the key is unresolvable. Nothing is sent to the
     * caller if the router is uninitialized.
     *
     * @param key the LeaseSet key
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     */
    @Override
    public void lookupLeaseSetRemotely(Hash key, Hash fromLocalDest) {
        if (!_initialized) return;
        key = blindCache().getHash(key);
        if (isNegativeCached(key)) {return;}
        search(key, null, null, 30L*1000, true, fromLocalDest);
    }

    /**
     * <p>Unconditionally lookup using the client's tunnels.
     * <p>Same negative-cache suppression as the two-argument overload: a
     * negative-cached key is not searched again and the failure job is run
     * instead. Nothing is searched if the router is uninitialized.
     *
     * @param key the LeaseSet key
     * @param onFindJob run if the LeaseSet is found, may be null
     * @param onFailedLookupJob run if the router is uninitialized, the key is
     *                          negative-cached, or the search fails, may be null
     * @param timeoutMs how long to wait for the search before failing
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     */
    @Override
    public void lookupLeaseSetRemotely(Hash key, Job onFindJob, Job onFailedLookupJob,
                                       long timeoutMs, Hash fromLocalDest) {
        if (!_initialized) {
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return;
        }
        key = blindCache().getHash(key);
        if (isNegativeCached(key)) {
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return;
        }
        search(key, onFindJob, onFailedLookupJob, timeoutMs, true, fromLocalDest);
    }

    /**
     * <p>LeaseSet stored locally.
     *
     * @return the LeaseSet or null
     */
    @Override
    public LeaseSet lookupLeaseSetLocally(Hash key) {
        if (!_initialized) {return null;}
        // Track every remote LeaseSet we look up, current or not, so the refresh
        // loop keeps it current. This used to sit below the currency check, so the
        // moment an entry's leases all passed their end date getLocalLeaseSet()
        // returned null, the lookup never recorded the destination, the loop dropped
        // it after 150s of silence, and nothing refreshed the expired entry again:
        // a live router held postman's LeaseSet expired with 3 dead leases in it,
        // failed 524 sends to it with status 20, and re-fetched it only reactively
        // when a send could wait for a search. An IRC session to that destination
        // then died and reconnected every few minutes.
        if (tracksLeaseSetLookup(isClientDb(), isLocalDestination(key))) {
            _clientLeaseSetAccessTime.put(key, _context.clock().now());
        }
        LeaseSet ls = getLocalLeaseSet(key);
        if (ls == null && shouldFallbackLocalLookupToMain(isClientDb(), isLocalDestination(key), false)) {
            // publish() mirrors locally-hosted LeaseSets into the main NetDb
            // only, never into other clients' sub-NetDbs. Without this
            // fallback, the HTTP proxy launches a remote search for a key
            // the router already holds and every send dies on cooldown.
            KademliaNetworkDatabaseFacade main = getMainFacade();
            if (main != null && main != this) {ls = main.getLocalLeaseSet(key);}
        }
        if (ls == null) {
            Hash explore = blindCache().getHash(key);
            // Interesting key, so either refetch it or simply explore with it
            if (_exploreKeys != null) {_exploreKeys.add(explore);}
            return null;
        }
        return ls;
    }

    /**
     * <p>Read a current LeaseSet from this facade's store only.
     * Returns null if missing, not a LeaseSet, or not current.
     *
     * @param key destination or blinded key
     * @return the LeaseSet or null
     */
    private LeaseSet getLocalLeaseSet(Hash key) {
        if (key == null || _ds == null) {return null;}
        DatabaseEntry ds = _ds.get(key);
        if (ds == null || !ds.isLeaseSet()) {return null;}
        LeaseSet ls = (LeaseSet) ds;
        if (ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {return ls;}
        return null;
    }

    /**
     * <p>Record access to a LeaseSet for refresh tracking.
     * Call this when actively using a LeaseSet (tunnel build, outbound message).
     * Tracks all remote destinations, hostname or not, tunnel pool or not -
     * b32/hash-only services (SAM, BOB, anonymous browsing) need refreshing too,
     * and getOutboundPool() is keyed by local client hash, so it can never be
     * used to gate remote destinations.
     * Do NOT call for HostChecker lookups.
     */
    @Override
    public void accessLeaseSet(Hash key) {
        if (!isClientDb() || key == null) return;
        long now = _context.clock().now();
        if (_context.clientManager().isLocal(key)) {
            // In-use own destination: pre-emptively refresh the published
            // LeaseSet when the earliest lease is near expiry so the re-mint
            // and floodfill complete before capacity starts draining.
            refreshLocalLeaseSetIfExpiring(key, now);
            return;
        }
        // Use compute for atomic check-and-update
        _clientLeaseSetAccessTime.compute(key, (k, lastUpdate) -> {
            if (lastUpdate == null || now - lastUpdate > LOCAL_LEASESET_REFRESH_INTERVAL) {
                return now;
            }
            return lastUpdate;
        });
    }

    /**
     * <p>Nudge the inbound pool to re-publish our own LeaseSet when a client
     * is actively using it and the earliest lease is inside the proactive
     * window.  No-op without a stored LeaseSet or when the earliest lease
     * still has ample remaining life.
     *
     * @param key local destination hash
     * @param now current router time (ms)
     * @since 0.9.71+
     */
    private void refreshLocalLeaseSetIfExpiring(Hash key, long now) {
        // lookupLeaseSetLocally falls back to the main NetDb for local dests
        // when this is a client sub-NetDb without a mirrored copy.
        LeaseSet ls = lookupLeaseSetLocally(key);
        if (ls == null) return;
        long earliest = ls.getEarliestLeaseDate();
        if (earliest <= 0 || earliest - now > getProactiveRepublishThreshold()) return;
        TunnelPool pool = _context.tunnelManager().getInboundPool(key);
        if (pool != null) {
            // force=false: resolveRefreshForce still forces when the earliest
            // lease is inside the refresh throttle, but a still-healthy
            // earliest (throttle window not yet critical) only schedules a
            // deferred refresh — repeated access must not republish-storm.
            pool.refreshLeaseSet(false);
        }
    }

    /** <p>Remove a LeaseSet from refresh tracking. Call this after HostChecker completes to avoid unnecessary refreshes. */
    @Override
    public void removeLeaseSetFromTracking(Hash key) {
        if (key == null) return;
        _clientLeaseSetAccessTime.remove(key);
    }

    /**
     * <p>Lookup using the client's tunnels
     * Succeeds even if LS validation and store fails due to unsupported sig type, expired, etc.
     * <p>
     * Note that there are not separate success and fail jobs. Caller must call
     * {@link #lookupDestinationLocally} in the job to determine success.
     * <p>The finished job is also run, without any search, if the router is
     * uninitialized or the key is negative-cached.
     *
     * @param key the destination key
     * @param onFinishedJob run when the lookup finishes, may not be null
     * @param timeoutMs how long to wait for the search before finishing
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     */
    @Override
    public void lookupDestination(Hash key, Job onFinishedJob, long timeoutMs, Hash fromLocalDest) {
        if (!_initialized) {
            if (onFinishedJob != null) {_context.jobQueue().addJob(onFinishedJob);}
            return;
        }
        Destination d = lookupDestinationLocally(key);
        if (d != null) {_context.jobQueue().addJob(onFinishedJob);}
        else if (isNegativeCached(key)) {
            if (_log.shouldInfo()) {
                _log.info("Destination [" + key.toShortBase32() + "] is negatively cached -> Aborting lookup");
            }
            _context.jobQueue().addJob(onFinishedJob);
        } else {
            key = blindCache().getHash(key);
            search(key, onFinishedJob, onFinishedJob, timeoutMs, true, fromLocalDest);
        }
    }

    /**
     * <p>Destination stored locally, or null.
     *
     * @return the Destination or null
     */
    @Override
    public Destination lookupDestinationLocally(Hash key) {
        if (!_initialized) {return null;}
        DatabaseEntry ds = _ds.get(key);
        if (ds != null) {
            if (ds.isLeaseSet()) {
                LeaseSet ls = (LeaseSet)ds;
                return ls.getDestination();
            }
        } else {return _negativeCache.getBadDest(key);}
        return null;
    }

    /**
     * <p>Whether the router advertises the given capability.
     *
     * @param ri router whose capability string is examined
     * @param capability one of the Router.CAPABILITY_* characters, e.g. 'G'
     * @return true if that character appears in the capability string
     */
    private boolean containsCapability(RouterInfo ri, char capability) {
        String caps = ri.getCapabilities();
        return caps != null && caps.indexOf(capability) >= 0;
    }

    /**
     * <p>Look up a RouterInfo, resolving over the network when not cached locally.
     * <p>
     * Screening (country/capability bans, blocklists) applies only to an
     * entry we actually hold; a screened-out entry fails the callback
     * instead of succeeding. A cache miss always starts a real search:
     * data-plane callers depend on this actually finding the peer -
     * transit next-hop resolution in BuildHandler and TunnelParticipant,
     * tunnel receivers, message distributors - and an instant fail here
     * turns every next-hop miss into a rejected join or a silently dropped
     * message.
     * Negatively-cached keys short-circuit inside IterativeSearchJob, so
     * repeated searches for known-dead peers stay cheap.
     */
    @Override
    public void lookupRouterInfo(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs) {
        if (!_initialized || key == null) {
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return;
        }
        RouterInfo ri = lookupRouterInfoLocally(key);
        if (ri == null) {
            search(key, onFindJob, onFailedLookupJob, timeoutMs, false);
            return;
        }
        // Policy bans (country/XG/LU/capability) apply to peers we hold RIs
        // for; with next-hop banning disabled they are limited to peers we
        // are directly connected to. Security screening below (permanent and
        // hostile blocklists) is unconditional.
        boolean policyBanAllowed = allowPolicyBan(key);
        if (policyBanAllowed && shouldBanlistBasedOnCountry(ri, key)) {
            // Two different rules share that test: the peer is in one of the strict
            // countries, or i2np.blockMyCountry is set. Say which one fired.
            boolean strict = _context.commSystem().isInStrictCountry(key);
            handleBanlistAndRemove(ri, key, strict ? "Strict country" : "Own country",
                                   strict ? "Published an address in a strict country"
                                          : "i2np.blockMyCountry is set", onFailedLookupJob);
        }
        else if (policyBanAllowed && shouldBanlistXG(ri)) {
            handleBanlistAndRemove(ri, key, "XG Router", "Unlimited bandwidth and no transit tunnels", onFailedLookupJob);
        }
        else if (policyBanAllowed && shouldBanlistLU(ri)) {
            handleBanlistAndRemove(ri, key, "LU Router", "Low bandwidth tier and unreachable", onFailedLookupJob);
        }
        else if (policyBanAllowed && shouldBanlistByCapability(ri)) {handleCustomCapabilityBan(ri, key, onFailedLookupJob);}
        else if (policyBanAllowed && shouldBanlistIntroducers(ri)) {handleIntroducerBan(ri, key, onFailedLookupJob);}
        else if (isPermanentlyBlocklisted(key)) {handlePermanentBlocklist(ri, key, onFailedLookupJob);}
        else if (isHostileBlocklisted(key)) {handleHostileBlocklist(ri, key, onFailedLookupJob);}
        else if (onFindJob != null) {_context.jobQueue().addJob(onFindJob);}
    }

    /**
     * <p>Look up a RouterInfo by hash, performing a network search if not locally cached.
     * Unlike {@link #lookupRouterInfo} which calls onFailedLookupJob immediately for unknown
     * routers, this method schedules an IterativeSearchJob when the RI is absent from
     * the local netdb. The caller should provide a timeoutMs shorter than the acceptable
     * delay (typical: 8-15 seconds).
     * <p>
     * The onFindJob fires when the RI is available locally, either because it
     * was already present or because the search completed.
     * The onFailedLookupJob fires on search timeout or failure.
     * <p>
     * Caller must clean up via {@link #removeRouterInfo} after extracting the needed data.
     *
     * @param key the Router hash to look up
     * @param onFindJob run when RI is local (may be null)
     * @param onFailedLookupJob run on lookup failure (may be null)
     * @param timeoutMs max wait in ms (bounded internally by the adaptive lookup cap)
     * @since 0.9.70+
     */
    public void lookupRouterInfoRemote(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs) {
        if (!_initialized || key == null) {
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return;
        }
        RouterInfo ri = lookupRouterInfoLocally(key);
        if (ri != null) {
            if (onFindJob != null) {_context.jobQueue().addJob(onFindJob);}
            return;
        }
        // Not local — schedule a network search. The IterativeSearchJob caps
        // the actual deadline at its adaptive _maxRouterInfoLookupTime.
        search(key, onFindJob, onFailedLookupJob, Math.min(timeoutMs, 15L * 1000), false);
    }

    /**
     * <p>Start a network search for a RouterInfo we already hold.
     * <p>Both lookup entry points short-circuit on a local hit —
     * {@link #lookupRouterInfo} returns the entry after running the ban checks,
     * {@link #lookupRouterInfoRemote} returns it immediately — so a router that
     * holds a RouterInfo past the peer's hourly republish has no way to renew it:
     * every lookup answers from the copy that is stale. This is that way. The
     * search is the ordinary iterative one, and a newer RouterInfo arriving by
     * reply, flood or publish is merged into the database by the existing path.
     * <p>No jobs are attached: the caller wants the entry renewed in the database,
     * not a callback, and the netdb negatively caches known-dead keys, so a peer
     * that never comes back costs a short search per refresh.
     *
     * @param key the router hash to refresh, ignored if null
     * @param timeoutMs how long the search may run, in ms, capped as the other
     *                  remote lookups are
     * @since 0.9.72+
     */
    @Override
    public void refreshRouterInfo(Hash key, long timeoutMs) {
        if (!_initialized || key == null) {return;}
        search(key, null, null, Math.min(timeoutMs, 15L * 1000), false);
    }

    /**
     * <p>Should we banlist this router based on country restrictions?
     * Checks if:
     * - we are in strict country mode and router is in same country
     * - blockMyCountry is enabled
     * - router is in our country (strict country mode).
     *
     * @param _ri router info under consideration, not consulted by the test
     * @param key router hash, used to look up strict-country membership
     * @return true if the peer's country makes it banlistable
     */
    private boolean shouldBanlistBasedOnCountry(RouterInfo _ri, Hash key) {
        refreshConfig(_context);
        boolean isStrict = _context.commSystem().isInStrictCountry(key);
        return isStrict || _cachedBlockMyCountry;
    }

    /**
     * <p>Determine whether the given router should be banlisted due to being an XG router
     * that is neither reachable nor unreachable and the XG banlist option is enabled.
     *
     * @param ri the router info to evaluate
     * @return true if the router matches the XG banlist criteria
     * @since 0.9.72+
     */
    private boolean shouldBanlistXG(RouterInfo ri) {
        if (!_context.banlist().isXgBanEnabled()) return false;
        boolean isG = containsCapability(ri, Router.CAPABILITY_NO_TUNNELS);
        boolean isXTier = containsCapability(ri, Router.CAPABILITY_BW_UNLIMITED);
        boolean isUs = _context.routerHash().equals(ri.getIdentity().getHash());

        return !isUs && isG && isXTier;
    }

    /**
     * <p>Determine whether the given router should be banlisted for being an
     * unreachable low-tier peer - the LU condition, see
     * {@link Banlist#isLowTierUnreachable(String)} - while the LU ban is
     * enabled.
     * <p>
     * This is typically used to filter out low-performing routers.
     *
     * @param ri the router info to evaluate
     * @return true if the router matches the LU banlist criteria
     * @since 0.9.72+
     */
    private boolean shouldBanlistLU(RouterInfo ri) {
        if (!_context.banlist().isLuBanEnabled()) return false;
        boolean isUs = _context.routerHash().equals(ri.getIdentity().getHash());
        return !isUs && Banlist.isLowTierUnreachable(ri.getCapabilities());
    }

    /**
     * <p>Whether any single transport address advertises more introducers than the
     * SSU2 spec allows. Every introducer slot carries a relay tag, so a tag at
     * or beyond the cap means the peer wrote more slots than it may. Checked
     * per address, not in total: a dual-stack router may legitimately carry the
     * cap once on v4 and again on v6, and the console flattens both lists.
     *
     * @param addrs the router's transport addresses, may be null or empty
     * @return true if one address declares more than {@link #MAX_INTRO_SLOTS} introducers
     * @since 0.9.72+
     */
    static boolean tooManyIntroducers(Collection<RouterAddress> addrs) {
        if (addrs == null) {return false;}
        String overCapTag = PROP_INTRO_TAG_PREFIX + MAX_INTRO_SLOTS;
        for (RouterAddress addr : addrs) {
            if (addr.getOption(overCapTag) != null) {return true;}
        }
        return false;
    }

    /**
     * <p>Determine whether the given router should be banlisted for advertising
     * more introducers on one transport address than the SSU2 spec allows.
     * Out-of-spec introducer counts are used by scanners to inflate netdb
     * storage and by modified clients to hide behind relay churn.
     *
     * @param ri the router info to evaluate
     * @return true if the router matches the introducer-cap ban criteria
     * @since 0.9.72+
     */
    private boolean shouldBanlistIntroducers(RouterInfo ri) {
        if (!_context.banlist().isIntroducerBanEnabled()) return false;
        boolean isUs = _context.routerHash().equals(ri.getIdentity().getHash());
        return !isUs && tooManyIntroducers(ri.getAddresses());
    }

    /**
     * <p>The ban reason if this RouterInfo fails one of the RouterInfo validation
     * rules - a version above every released version, an impossible publication
     * date, or both the reachable and the unreachable flag at once - or null if
     * it passes. Each rule has its own toggle on /configban. The reason strings
     * match what the transport handshakes record, so a peer is penalised
     * identically however we learn of it.
     *
     * @param ri the router info to evaluate
     * @return the ban reason for the first rule it breaks, or null if it breaks none
     * @since 0.9.72+
     */
    String invalidRouterInfoBanReason(RouterInfo ri) {
        if (_context.routerHash().equals(ri.getIdentity().getHash())) {return null;}
        Banlist bans = _context.banlist();
        return invalidRouterInfoBanReason(ri, bans.isInvalidVersionBanEnabled(),
                                          bans.isPubDateBanEnabled(), bans.isRUCapsBanEnabled());
    }

    /**
     * <p>The validation rule a RouterInfo breaks, given which of the three rules
     * are switched on. The self-router check and the toggle reads stay with the
     * caller; this is the pure part, so the rule ordering and the reason
     * strings can be tested without a router context.
     *
     * @param ri the router info to evaluate, may be null
     * @param banVersion whether the fabricated-version rule is enabled
     * @param banPubDate whether the impossible-publication-date rule is enabled
     * @param banCaps whether the contradictory-reachability rule is enabled
     * @return the reason for the first rule broken, or null if none
     * @since 0.9.72+
     */
    static String invalidRouterInfoBanReason(RouterInfo ri, boolean banVersion, boolean banPubDate, boolean banCaps) {
        if (ri == null) {return null;}
        if (banVersion && Banlist.isInvalidVersion(ri.getVersion())) {
            return "Invalid Router version (" + ri.getVersion() + ")";
        }
        if (banPubDate && ri.getPublished() < 0) {
            return "Invalid publication date";
        }
        if (banCaps && Banlist.publishesContradictoryCaps(ri.getCapabilities())) {
            return "Invalid published capabilities (RU)";
        }
        return null;
    }

    /**
     * <p>Determine whether the given router should be banlisted based on
     * custom capability patterns configured by the user.
     *
     * @param ri the router info to evaluate
     * @return true if the router matches any custom capability ban pattern
     */
    private boolean shouldBanlistByCapability(RouterInfo ri) {
        String caps = ri.getCapabilities();
        if (caps == null || caps.isEmpty()) return false;
        return _context.banlist().shouldBanlistByCapability(caps) != null;
    }

    /**
     * <p>Whether policy bans (country/XG/LU/capability) may be applied to this
     * router during resolution. Controlled by {@code router.banlist.banNextHop}:
     * when false, peers we are not directly connected to - transit next-hop
     * candidates and client tunnel endpoints heard from the network - are
     * exempt, so transit and client traffic never banlist a peer merely
     * because it appeared as a resolution target. Security screening
     * (permanent/hostile blocklists) is unaffected.
     *
     * @param key the router being resolved
     * @return true if policy bans may fire for this lookup
     */
    private boolean allowPolicyBan(Hash key) {
        if ("true".equals(_context.getProperty("router.banlist.banNextHop", "true"))) {return true;}
        return _context.commSystem().getEstablished().contains(key);
    }

    /**
     * <p>Handle banning a router that matches custom capability ban patterns,
     * for four hours.
     *
     * @param ri router info to ban, source of the IP:port in the ban log
     * @param key router hash to banlist and drop from the netdb
     * @param onFailedLookupJob queued to fail the pending lookup, or null
     */
    private void handleCustomCapabilityBan(RouterInfo ri, Hash key, Job onFailedLookupJob) {        String caps = ri.getCapabilities();
        String routerId = key.toShortBase64();
        long banDuration = 4*60*60*1000;
        String matchedCap = _context.banlist().shouldBanlistByCapability(caps);
        String reason = "Custom ban: " + matchedCap + " Router";
        // A ban already standing on this peer is not re-minted and the peer is
        // ignored - same guard handleBanlistAndRemove() uses. The network keeps
        // handing us the same RouterInfo, so without it one finding is printed once
        // per encounter.
        boolean already = _context.banlist().isBanlisted(key);
        if (!already && _log.shouldWarn()) {
            _log.warn("Banning by custom capability: " + caps + " [" + routerId + "] for " + DataHelper.formatDuration(banDuration));
        }
        if (!already) {
            _context.banlist().banlistRouter(key, reason, null, null,
                                             _context.clock().now() + banDuration);
            String ipPort = TransportImpl.getRouterIPPort(ri);
            _banLogger.logBan(key, ipPort, reason, banDuration, ri);
        }
        removeFromNetDb(key);
        if (onFailedLookupJob != null) {
            _context.jobQueue().addJob(onFailedLookupJob);
        }
    }

    /**
     * <p>Handle banning a router that advertises more introducers on one address
     * than the SSU2 spec allows. Same four-hour term the SSU2 handshake ban
     * uses, so a peer is penalised identically however we learn of it.
     * <p>A router already under a ban is dropped from the netdb but not re-banned
     * and not reported again - the network republishes the same RouterInfo, and the
     * finding is one decision, not one per encounter.
     *
     * @param ri router info to ban, source of the IP:port in the ban log
     * @param key router hash to banlist and drop from the netdb
     * @param onFailedLookupJob job to requeue if the lookup is abandoned, or null
     */
    private void handleIntroducerBan(RouterInfo ri, Hash key, Job onFailedLookupJob) {
        long banDuration = 4*60*60*1000;
        String reason = "Too many introducers";
        // A ban already standing on this peer is not re-minted and the peer is
        // ignored - same guard handleBanlistAndRemove() uses. A floodfill sends us
        // the same RouterInfo on the next lookup, so without it one finding is
        // printed once per encounter: 1,414 of these rows in 13h30m on a live router
        // named 551 routers, one of them 54 times, every 15 minutes inside its own
        // four-hour term.
        boolean already = _context.banlist().isBanlisted(key);
        if (!already && _log.shouldWarn()) {
            // One row per minute, not per newly banned router: 283 of these in a 3h19m
            // window on a live router, naming 551 routers over 13h30m, and every banned
            // router is already in the ban log file with its hash, IP:port and the
            // term. The guard above stops one finding being printed once per
            // encounter; it cannot stop a new finding every time a term expires.
            _log.warnThrottled("netdb-introducer-ban",
                               introducerBanRow(key.toShortBase64(), banDuration));
        }
        if (!already) {
            _context.banlist().banlistRouter(key, reason, null, null,
                                             _context.clock().now() + banDuration);
            String ipPort = TransportImpl.getRouterIPPort(ri);
            _banLogger.logBan(key, ipPort, reason, banDuration, ri);
        }
        removeFromNetDb(key);
        if (onFailedLookupJob != null) {
            _context.jobQueue().addJob(onFailedLookupJob);
        }
    }

    /**
     * <p>The row for a router the netdb bans over an address advertising more introducers than
     * the spec allows.
     * <p>The term used to be a literal - {@code "Banning for 4h"} beside a {@code banDuration}
     * handed to the ban list three statements later - so retuning the term left the log
     * claiming a duration the ban list had never granted. It comes from that value now, and
     * {@link DataHelper#formatDuration} picks the unit.
     *
     * @param shortHash the router's 6-character base64 hash, as the row names it
     * @param duration how long the ban runs, in ms, the same value handed to the ban list
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String introducerBanRow(String shortHash, long duration) {
        return "Banning for " + DataHelper.formatDuration(duration) +
               " and removing Router [" + shortHash + "] -> More than " + MAX_INTRO_SLOTS +
               " introducers on one address";
    }

    /**
     * <p>Handle banning a RouterInfo that breaks one of the RouterInfo validation
     * rules - fabricated version, impossible publication date, or contradictory
     * reachability flags. Same 24-hour term the transport handshakes use for the
     * same rule, so a peer is penalised identically however we learn of it.
     *
     * @param ri the offending router info
     * @param key the router hash
     * @param reason the rule it broke, from {@link #invalidRouterInfoBanReason}
     * @param onFailedLookupJob job to requeue a lookup that resolved to this router, or null
     * @since 0.9.72+
     */
    private void handleInvalidRouterInfoBan(RouterInfo ri, Hash key, String reason, Job onFailedLookupJob) {
        long banDuration = 24*60*60*1000;
        // A ban already standing on this peer is not re-minted and the peer is
        // ignored - same guard handleBanlistAndRemove() uses.
        boolean already = _context.banlist().isBanlisted(key);
        if (!already && _log.shouldWarn()) {
            _log.warn("Banning for 24h and removing Router [" + key.toShortBase64() + "] -> " + reason);
        }
        if (!already) {
            _context.banlist().banlistRouter(key, reason, null, null,
                                             _context.clock().now() + banDuration);
            String ipPort = TransportImpl.getRouterIPPort(ri);
            _banLogger.logBan(key, ipPort, reason, banDuration, ri);
        }
        removeFromNetDb(key);
        if (onFailedLookupJob != null) {
            _context.jobQueue().addJob(onFailedLookupJob);
        }
    }

    /**
     * <p>Remove a RouterInfo from the local netdb.
     * No-op if the key is not present or is not a RouterInfo.
     * Safe to call on any hash — non-RouterInfo entries are left untouched.
     *
     * @param key the Router hash to remove
     * @since 0.9.70+
     */
    public void removeRouterInfo(Hash key) {
        if (!_initialized || key == null) return;
        DatabaseEntry data = _ds.get(key);
        if (data != null && data.isRouterInfo()) {
            _ds.remove(key);
            if (_log.shouldDebug()) {
                _log.debug("Removed RouterInfo from NetDb: [" +
                           key.toShortBase64() + "]");
            }
        }
    }

    /**
     * <p>Remove a router from the NetDb without banning it. Used internally by
     * the purge sweep and handleBanlistAndRemove.
     *
     * @param key router hash to drop, null is a no-op
     */
    private void removeFromNetDb(Hash key) {
        if (!_initialized || key == null) return;
        DatabaseEntry data = _ds.get(key);
        if (data != null && data.isRouterInfo()) {
            _ds.remove(key);
            if (_log.shouldDebug()) {
                _log.debug("Removed from NetDb: [" + key.toShortBase64() + "]");
            }
        }
    }

    /**
     * <p>Trigger a retroactive purge sweep of the NetDb.
     * Bans and removes all routers matching enabled LU/XG/custom-cap bans.
     * Only call this on config change, not on startup or disable.
     */
    public void purgeMatchingRouters() {
        if (!_initialized) return;
        _context.jobQueue().addJob(new PurgeMatchingRoutersJob());
    }

    /** <p>Job to asynchronously purge all routers from NetDb matching enabled ban rules. */
    private class PurgeMatchingRoutersJob extends JobImpl {
        /** <p>To check set. */
        private final Set<Hash> _toCheck;
        /** <p>Iterator over peer hashes during search. */
        private final Iterator<Hash> _iter;
        /** <p>Purged count. */
        private int _purged;

        /** <p>Job to remove stale router entries. */
        public PurgeMatchingRoutersJob() {
            super(KademliaNetworkDatabaseFacade.this._context);
            _toCheck = getAllRouters();
            _iter = _toCheck.iterator();
            _purged = 0;
        }

        /**
         * <p>Job name.
         *
         * @return the name shown for this job in the job queue and in logs
         */
        @Override
        public String getName() { return "NetDb capability purge"; }

        /**
         * <p>Purge every RouterInfo whose capabilities no longer qualify.
         */
        @Override
        public void runJob() {
            if (!_initialized) return;
            while (_iter.hasNext()) {
                Hash key = _iter.next();
                if (key.equals(_context.routerHash())) continue;
                if (_context.banlist().isBanlisted(key)) continue;
                DatabaseEntry data = _ds.get(key);
                if (data == null || !data.isRouterInfo()) continue;
                RouterInfo ri = (RouterInfo) data;
                String invalidReason = invalidRouterInfoBanReason(ri);
                if (invalidReason != null) {
                    handleInvalidRouterInfoBan(ri, key, invalidReason, null);
                    _purged++;
                } else if (shouldBanlistIntroducers(ri)) {
                    handleIntroducerBan(ri, key, null);
                    _purged++;
                } else if (shouldBanlistLU(ri)) {
                    handleBanlistAndRemove(ri, key, "LU Router", "Low bandwidth tier and unreachable", null);
                    _purged++;
                } else if (shouldBanlistXG(ri)) {
                    handleBanlistAndRemove(ri, key, "XG Router", "Unlimited bandwidth and no transit tunnels", null);
                    _purged++;
                } else if (shouldBanlistByCapability(ri)) {
                    String cap = _context.banlist().shouldBanlistByCapability(ri.getCapabilities());
                    handleBanlistAndRemove(ri, key, "Custom ban: " + cap + " Router",
                                           "Advertises the banned capability " + cap, null);
                    _purged++;
                }
            }
            if (_purged > 0 && _log.shouldWarn())
                _log.warn("NetDb purge complete: purged " + _purged + " routers");
        }
    }

    /**
     * <p>Whether the router is on the permanent blocklist.
     *
     * @param key router hash to look for in the Banlist
     * @return true if the Banlist holds the key with no expiry
     */
    private boolean isPermanentlyBlocklisted(Hash key) {
        return _context.banlist().isBanlistedForever(key);
    }

    /**
     * <p>Whether the router is on the hostile blocklist.
     *
     * @param key router hash to look for in the Banlist
     * @return true if the Banlist holds the key as hostile
     */
    private boolean isHostileBlocklisted(Hash key) {
        return _context.banlist().isBanlistedHostile(key);
    }

    /**
     * <p>Banlist a router for one hour for one of the policy rules - a peer in our own
     * country, the unlimited-bandwidth / no-transit pair, or the low-tier
     * unreachable condition - then drop it from the data store, the routing buckets
     * and the unverified queue.
     *
     * @param ri router info being banned, source of the IP:port in the log
     * @param key router hash to banlist and drop from the netdb
     * @param cause the rule that fired, stored with the ban entry and named by the ban tally
     * @param finding what that rule found, in words, for the log line
     * @param onFailedLookupJob requeued as the lookup's failure, or null
     */
    private void handleBanlistAndRemove(RouterInfo ri, Hash key, String cause, String finding,
                                        Job onFailedLookupJob) {
        String caps = ri.getCapabilities();
        String routerId = key.toShortBase64();
        boolean isFF = caps.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0;
        // A ban already standing on this peer is not re-minted and the peer is
        // ignored: without this test the lookup path re-printed the same finding
        // for the same peer on every encounter - one rule filled 148 collapsed
        // rows in 15 minutes - and rewrote an entry that could not change.
        boolean already = _context.banlist().isBanlisted(key);

        if (!already && _log.shouldWarn()) {
            _log.warn("Banning " + (caps.isEmpty() ? "" : caps + ' ') + (isFF ? "Floodfill" : "Router") +
                      " [" + routerId + "] for 1h -> " + finding);
        }

        if (!already) {
            _context.banlist().banlistRouter(key, cause, null, null,
                                             _context.clock().now() + 60 * 60 * 1000);
            // Log to sessionbans.txt with IP address
            String ipPort = TransportImpl.getRouterIPPort(ri);
            _banLogger.logBan(key, ipPort, cause, 60 * 60 * 1000L, ri);
        }

        _ds.remove(key);
        _kb.remove(key);
        _unverifiedPeers.remove(key);

        if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
    }

    /**
     * <p>Drop the RouterInfo of a router already on the permanent blocklist;
     * no new ban entry is written, the existing one stands.
     *
     * @param _ri router info being dropped, not consulted
     * @param key router hash removed from the netdb and the routing tables
     * @param onFailedLookupJob requeued as the lookup's failure, or null
     */
    private void handlePermanentBlocklist(RouterInfo _ri, Hash key, Job onFailedLookupJob) {
        if (_log.shouldInfo()) {
            _log.info("Dropping RouterInfo [" + key.toShortBase64() + "] -> Permanently blocklisted");
        }
        _ds.remove(key);
        _kb.remove(key);
        _unverifiedPeers.remove(key);

        if (onFailedLookupJob != null) {
            _context.jobQueue().addJob(onFailedLookupJob);
        }
    }

    /**
     * <p>Drop the RouterInfo of a router tagged hostile on the Banlist, without
     * extending or adding a ban.
     *
     * @param _ri router info being dropped, not consulted
     * @param key router hash removed from the netdb and the routing tables
     * @param onFailedLookupJob queued to fail the pending lookup, or null
     */
    private void handleHostileBlocklist(RouterInfo _ri, Hash key, Job onFailedLookupJob) {
        if (_log.shouldInfo()) {
            _log.info("Dropping RouterInfo [" + key.toShortBase64() + "] -> Blocklisted (tagged as hostile)");
        }

        // Remove from data store and KBucket
        _ds.remove(key);
        _kb.remove(key);
        _unverifiedPeers.remove(key);

        // Trigger the failed job callback if present
        if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
    }

    /**
     * <p>This will return immediately with the result or null.
     * However, this may still fire off a lookup if the RI is present but expired (and will return null).
     * This may result in deadlocks.
     * For true local only, use {@link #lookupLocallyWithoutValidation}.
     *
     * @return null always for client dbs
     */
    @Override
    public RouterInfo lookupRouterInfoLocally(Hash key) {
        if (!_initialized || isClientDb()) {return null;}
        DatabaseEntry ds = _ds.get(key);
        if (ds == null || ds.getType() != DatabaseEntry.KEY_TYPE_ROUTERINFO) {return null;}
        RouterInfo ri = (RouterInfo) ds;
        boolean valid = true;
        try {valid = (null == validate(ri));}
        catch (IllegalArgumentException iae) {valid = false;}
        if (!valid) {fail(key); return null;}
        return ri;
    }

    /** <p>Delay in ms before publishing. */
    private static final long PUBLISH_DELAY = 1000;

    /**
     * <p>Proactive republish threshold from config or default (3 minutes).
     * If a lease is expiring within this threshold, it gets republished immediately.
     * Tunable via {@code i2p.netdb.proactiveRepublishThreshold} (default: 180000).
     * @return the proactive republish threshold
     */
    private long getProactiveRepublishThreshold() {
        refreshConfig(_context);
        return _cachedProactiveRepublishThreshold;
    }

    /**
     * <p>Publishes a local LeaseSet to the network: stores it in this facade and,
     * for a client facade, also in the main (floodfill) facade, then schedules
     * republishing.  The mirror to the main facade happens whether or not the
     * destination is published to the network - see
     * {@link #shouldMirrorLocalLeaseSet(boolean, boolean)}.  LeaseSet expiry dates
     * are validated first, so an expired LeaseSet is never published.
     *
     * @param localLeaseSet the LeaseSet to publish
     * @throws IllegalArgumentException if the LeaseSet is invalid or expired
     */
    @Override
    public void publish(LeaseSet localLeaseSet) throws IllegalArgumentException {
        if (!_initialized) {
            if (_log.shouldWarn()) {
                _log.warn("Attempted to publish the LOCAL LeaseSet -> Dropping it, the router is not fully initialized");
            }
            return;
        }

        // Validate LeaseSet expiry before storing
        validateLeaseSetExpiry(localLeaseSet);

        Hash hash = localLeaseSet.getHash();
        boolean publishToNetwork = _context.clientManager().shouldPublishLeaseSet(hash);
        storeLocalLeaseSetCopy(localLeaseSet);

        // Mirror into the main NetDb before either gate below. A destination we
        // host is resolved from the main NetDb by everything else on this router -
        // another local destination replying over a tunnel, the message router
        // picking a path - and a copy held only in the publishing client's
        // sub-NetDb is invisible there. Skipping this for a client that asks not
        // to be published (i2cp.dontPublishLeaseSet, the HTTP proxy) left its
        // LeaseSet unresolvable on the router that owns it: 52 lookups of the
        // proxy's own key in 2m40s all answered "Locally hosted LeaseSet not in
        // this NetDb", and the reply path died with it - one packet to that
        // destination was re-sent 130 times, and a fetch through the proxy never
        // got its SYN-ACK back.
        if (shouldMirrorLocalLeaseSet(isClientDb(), publishToNetwork)) {
            mirrorToMainFacade(localLeaseSet);
        }

        // Skip publishing if client manager advises against it
        if (!publishToNetwork) {
            handleNonPublishedLeaseSet(hash);
            return;
        }

        if (isGracefulExitShutdown()) {
            return;
        }

        scheduleRepublish(hash);
    }

    /**
     * <p>Whether a LeaseSet we just published is also stored in the router's main
     * NetDb. Only a client sub-NetDb needs the copy - the main facade is already
     * the store - and it is needed whether or not the destination is published to
     * the network: hiding a destination from floodfills does not hide it from the
     * router that hosts it.
     *
     * @param isClientDb true when the publishing facade is a client sub-NetDb
     * @param publishedToNetwork true when the client allows network publication;
     *                           does not change the answer, and is taken only so
     *                           a caller cannot re-gate the mirror on it
     * @return true to mirror the copy into the main NetDb
     * @since 0.9.72+
     */
    static boolean shouldMirrorLocalLeaseSet(boolean isClientDb, boolean publishedToNetwork) {
        return isClientDb;
    }

    /**
     * <p>Store the local copy, forcing overwrite; propagate IAE to the caller.
     *
     * @param localLeaseSet the LeaseSet a local client just published
     * @throws IllegalArgumentException if storing it fails validation
     */
    private void storeLocalLeaseSetCopy(LeaseSet localLeaseSet) {
        try {
            store(localLeaseSet.getHash(), localLeaseSet, true); // force overwrite
        } catch (IllegalArgumentException iae) {
            _log.error("Locally published LeaseSet is not valid", iae);
            throw iae;
        }
    }

    /**
     * <p>A local client whose LS is not published to the network
     * ({@code i2cp.dontPublishLeaseSet}, e.g. HTTP proxy) still needs the local
     * copy re-minted while it is active.  Client leases last ~6 min but
     * tunnels rotate on a ~10-min cycle, so without a republish schedule
     * the local LeaseSet shows expired in the netdb for minutes at a time.
     *
     * @param hash destination hash of a client we host but do not publish
     */
    private void handleNonPublishedLeaseSet(Hash hash) {
        if (_context.clientManager().isLocal(hash) &&
            !_context.router().gracefulShutdownInProgress()) {
            scheduleRepublish(hash);
        }
    }

    /**
     * <p>Whether the router is shutting down gracefully.
     *
     * @return true if a graceful shutdown with defined exit codes is in progress
     */
    private boolean isGracefulExitShutdown() {
        if (!_context.router().gracefulShutdownInProgress()) {return false;}
        int code = _context.router().scheduledGracefulExitCode();
        return code == Router.EXIT_GRACEFUL || code == Router.EXIT_HARD;
    }

    /**
     * <p>A locally-published LeaseSet legitimately occupies both the client
     * facade, where the client pushed it, and the floodfill facade, where the
     * router console and the network look it up.  Storing the copy
     * into the floodfill facade here makes hosted services retrievable
     * immediately, without waiting for the network to flood the LeaseSet
     * back to us.  The NetDbRenderer dedups the two facades' entries on
     * the netdb page.
     *
     * @param localLeaseSet copy to place in the main (floodfill) facade
     */
    private void mirrorToMainFacade(LeaseSet localLeaseSet) {
        if (!isClientDb()) {return;}
        KademliaNetworkDatabaseFacade main = (KademliaNetworkDatabaseFacade) _context.netDb();
        if (main != null && main != this) {
            try {
                main.store(localLeaseSet.getHash(), localLeaseSet, true);
                if (localLeaseSet instanceof EncryptedLeaseSet) {
                    // LS2s are keyed in the netDb by their hash; store the
                    // decrypted copy under the destination hash too, so
                    // lookups by destination resolve hosted services
                    EncryptedLeaseSet encls = (EncryptedLeaseSet) localLeaseSet;
                    Destination dest = encls.getDestination();
                    if (dest != null) {
                        main.store(dest.getHash(), encls.getDecryptedLeaseSet(), true);
                    }
                }
            } catch (IllegalArgumentException iae) {
                _log.error("Error storing LeaseSet into floodfill facade", iae);
            }
        }
    }

    /**
     * <p>Grace period, in ms, a locally-published LeaseSet's lease dates may
     * already be past before validateLeaseSetExpiry() rejects it.
     */
    private static final long EXPIRY_GRACE_PERIOD = 90*1000L;

    /**
     * <p>Reject a LeaseSet whose leases are already in the past, allowing
     * {@link #EXPIRY_GRACE_PERIOD} of slack for clock skew.
     *
     * @param leaseSet the locally-published LeaseSet about to be stored
     * @throws IllegalArgumentException if either lease date is more than
     *                                  the grace period in the past
     */
    private void validateLeaseSetExpiry(LeaseSet leaseSet) {
        long now = _context.clock().now();
        long earliest = leaseSet.getEarliestLeaseDate();
        long latest = leaseSet.getLatestLeaseDate();

        if (earliest < now - EXPIRY_GRACE_PERIOD || latest < now - EXPIRY_GRACE_PERIOD) {
            throw new IllegalArgumentException("Cannot publish LeaseSet with expiry date in the past. "
                    + "Earliest: " + new Date(earliest) + ", Latest: " + new Date(latest)
                    + ", Now: " + new Date(now));
        }
    }

    /**
     * <p>Queues the LeaseSet for future republishing. First publications are queued
     * immediately; subsequent republishes are batched within a 15-second window
     * to reduce job queue pressure.
     * <p>Proactively starts republishing 3 minutes before lease expiration to ensure
     * network propagation has ample time before the lease expires.</p>
     *
     * @param hash destination hash of the LeaseSet to republish
     */
    private void scheduleRepublish(Hash hash) {
        // Cancel any existing queued job so a fresh one picks up the latest LeaseSet.
        // Without this, publish() calls that arrive while a job is queued (e.g. from new
        // tunnel builds) are silently dropped, leaving the network with stale lease info
        // for up to 7 minutes.
        boolean hadExistingJob = cancelActiveRepublishJob(hash);

        long now = _context.clock().now();
        LeaseSet ls = lookupLeaseSetLocally(hash);

        // First publication or lease expiring soon — queue immediately, don't batch
        if (!hadExistingJob || (ls != null && ls.getEarliestLeaseDate() - now < getProactiveRepublishThreshold())) {
            RepublishLeaseSetJob job = new RepublishLeaseSetJob(_context, this, hash);
            if (!job.registerSelf()) {
                if (_log.shouldDebug()) {
                    _log.debug("Skipping immediate republish for [" + hash.toShortBase32() +
                               "] -> Registration failed (job already active)");
                }
                return;
            }
            job.getTiming().setStartAfter(now + PUBLISH_DELAY);
            job.madeReady(now);
            _context.jobQueue().addJobToTop(job);
            return;
        }

        // Add to batch queue for non-urgent subsequent republishes
        if (_batchRepublishPending.add(hash)) {
            _batchRepublishQueue.offer(hash);
        }

        // Check if we need to schedule batch processor
        if (now - _lastBatchProcessTime >= BATCH_WINDOW_MS) {
            _lastBatchProcessTime = now;
            BatchRepublishJob batchJob = new BatchRepublishJob(_context);
            batchJob.getTiming().setStartAfter(now + BATCH_PROCESS_DELAY);
            _context.jobQueue().addJob(batchJob);
            if (_log.shouldDebug()) {
                _log.debug("Scheduled batch republish job for " + _batchRepublishPending.size() + " LeaseSets");
            }
        }
    }

    /**
     * <p>Cancel any queued RepublishLeaseSetJob for the given hash.
     * This ensures that the next fresh run picks up the latest LeaseSet
     * rather than using one that was stale when the job was queued.
     *
     * @param hash destination hash whose queued republish job is withdrawn
     * @return true if a job was cancelled, false if none existed
     */
    private boolean cancelActiveRepublishJob(Hash hash) {
        Set<RepublishLeaseSetJob> jobs = _publishingLeaseSets.get(hash);
        if (jobs == null) {return false;}
        synchronized (jobs) {
            if (jobs.isEmpty()) {return false;}
            for (RepublishLeaseSetJob job : jobs) {
                _context.jobQueue().removeJob(job);
                if (_log.shouldDebug()) {
                    _log.debug("Cancelled queued republish job for [" + hash.toShortBase32() +
                               "] -> Will reschedule with latest LeaseSet");
                }
            }
            jobs.clear();
            _publishingLeaseSets.remove(hash);
            return true;
        }
    }

    /**
     * <p>Job to process batched LeaseSet republishes.
     * Drains the batch queue and creates individual republish jobs for each LeaseSet.
     */
    private class BatchRepublishJob extends JobImpl {
        /**
         * <p>Republishes client lease sets in batches.
         *
         * @param ctx the router context
         */
        public BatchRepublishJob(RouterContext ctx) {
            super(ctx);
        }

        /**
         * <p>Job name.
         *
         * @return the name shown for this job in the job queue and in logs
         */
        @Override
        public String getName() { return "Republish LeaseSets (batch)"; }

        /**
         * <p>Drain the batch queue, creating one republish job per LeaseSet.
         */
        @Override
        public void runJob() {
            int count = 0;
            Hash hash;
            while ((hash = _batchRepublishQueue.poll()) != null) {
                _batchRepublishPending.remove(hash);
                if (count >= MAX_BATCH_SIZE) {
                    if (_log.shouldWarn()) {
                        _log.warn("Batch republish queue exceeded " + MAX_BATCH_SIZE +
                                  " entries -> Dropping excess LeaseSet [" + hash.toShortBase32() + "]");
                    }
                    continue;
                }
                if (!hasActiveRepublishJob(hash)) {
                    RepublishLeaseSetJob job = new RepublishLeaseSetJob(getContext(),
                            KademliaNetworkDatabaseFacade.this, hash);
                    if (!job.registerSelf()) {
                        if (_log.shouldDebug()) {
                            _log.debug("Skipping batch republish for [" + hash.toShortBase32() +
                                       "] -> Registration failed (job already active)");
                        }
                        continue;
                    }
                    long now = getContext().clock().now();
                    job.getTiming().setStartAfter(now + ((long) count * 100));
                    getContext().jobQueue().addJob(job);
                    count++;
                }
            }
            if (_log.shouldInfo() && count > 0) {
                // Queued, not done - the jobs run behind a staggered start. One
                // row a minute: this pass runs every 10s and wrote 561 rows in
                // 92 minutes, and netDb.republishLeaseSetCount carries the total.
                _log.infoThrottled("republish-batch", "Queued " + count + " LeaseSet republishes");
            }
        }
    }

    /**
     * <p>Remove a specific job from the tracking set.
     * @param hash the destination hash
     * @param job the job to remove
     */
    void removePublishingJob(Hash hash, RepublishLeaseSetJob job) {
        Set<RepublishLeaseSetJob> jobs = _publishingLeaseSets.get(hash);
        if (jobs != null) {
            synchronized (jobs) {
                jobs.remove(job);
                if (jobs.isEmpty()) {
                    _publishingLeaseSets.remove(hash);
                }
            }
        }
    }

    /**
     * <p>Check if an active republish job exists for the given destination.
     *
     * @param hash the destination hash
     * @return true if active
     */
    boolean hasActiveRepublishJob(Hash hash) {
        Set<RepublishLeaseSetJob> jobs = _publishingLeaseSets.get(hash);
        return jobs != null && !jobs.isEmpty();
    }

    /**
     * <p>Register a new job for tracking. Skips registration if a job is already active.
     *
     * @param job the job to register
     * @return true if job was registered, false if one was already active
     */
    boolean registerPublishingJob(RepublishLeaseSetJob job) {
        Hash hash = job.getDestHash();
        Set<RepublishLeaseSetJob> jobs = _publishingLeaseSets.computeIfAbsent(hash,
            key -> Collections.newSetFromMap(new ConcurrentHashMap<>()));

        synchronized (jobs) {
            if (!jobs.isEmpty()) {
                if (_log.shouldDebug()) {
                    _log.debug("Skipping duplicate republish job for [" + hash.toShortBase32() + "]");
                }
                return false;
            }
            jobs.add(job);
            return true;
        }
    }

    /**
     * <p>Stops publishing the given LeaseSet.
     *
     * @param target hash to stop publishing
     */
    void stopPublishing(Hash target) {
        Set<RepublishLeaseSetJob> jobs = _publishingLeaseSets.remove(target);
        if (jobs != null) {
            synchronized (jobs) {
                for (RepublishLeaseSetJob job : jobs) {
                    _context.jobQueue().removeJob(job);
                }
            }
        }
    }

    /**
     * <p>Stores to local db only.
     * Overridden in FNDF to actually send to the floodfills.
     * @throws IllegalArgumentException if the local router info is invalid
     *                                  or if this is a client DB
     */
    @Override
    public void publish(RouterInfo localRouterInfo) throws IllegalArgumentException {
        if (!_initialized) {return;}
        if (_context.router().gracefulShutdownInProgress()) {return;}
        if (_context.router().isHidden()) {return;} // don't store RouterInfos with hidden cap
        Hash h = localRouterInfo.getIdentity().getHash();
        store(h, localRouterInfo);
    }

    /** <p>Record the current time as the last successful RI publication. */
    void routerInfoPublishSuccessful() {_lastRIPublishTime = _context.clock().now();}

    /**
     * <p>Time of the last successful RI publication.
     *
     * @return ms since the epoch of the last successful publication, 0 if never
     */
    @Override
    public long getLastRouterInfoPublishTime() {return _lastRIPublishTime;}

    /**
     * <p>
     * Validates whether the given LeaseSet is acceptable as valid and current based on current known parameters.
     * <p>This method performs several checks including:</p>
     * <ul>
     * <li>Verifying the key matches the LeaseSet destination.</li>
     * <li>Validating the LeaseSet's cryptographic signature.</li>
     * <li>Checking if the LeaseSet is too old (expired).</li>
     * <li>Checking if the LeaseSet expires too far in the future.</li>
     * </ul>
     * <p>Note: Unlike RouterInfos, this validation is only done once at storage time.
     * Afterward, {@code LeaseSet.isCurrent()} should be used to check currency.</p>
     *
     * @param key the expected key (destination hash) for this LeaseSet
     * @param leaseSet the LeaseSet instance to validate
     * @return a descriptive reason why the LeaseSet is invalid or expired, or {@code null} if the LeaseSet is valid
     * @throws UnsupportedCryptoException if the LeaseSet uses an unsupported cryptographic type/signature
     */
    public String validate(Hash key, LeaseSet leaseSet) throws UnsupportedCryptoException {
        // Check that the key matches the LeaseSet hash
        String err = validateKeyMatch(key, leaseSet);
        if (err != null) {return err;}

        // Verify the LeaseSet's cryptographic signature validity
        err = validateSignature(key, leaseSet);
        if (err != null) {return err;}

        // Determine LeaseSet date boundaries based on LeaseSet type
        long earliest;
        long latest;
        int type = leaseSet.getType();
        if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            // For encrypted LeaseSet2, use published and expires times directly
            LeaseSet2 ls2 = (LeaseSet2) leaseSet;
            earliest = ls2.getPublished();
            latest = ls2.getExpires();
        } else if (type == DatabaseEntry.KEY_TYPE_META_LS2) {
            // For meta LeaseSet2, use minimum of lease and publish dates for earliest/latest
            LeaseSet2 ls2 = (LeaseSet2) leaseSet;
            earliest = Math.min(ls2.getEarliestLeaseDate(), ls2.getPublished());
            latest = Math.min(ls2.getLatestLeaseDate(), ls2.getExpires());
        } else {
            // For legacy LeaseSet, directly query earliest and latest lease dates
            earliest = leaseSet.getEarliestLeaseDate();
            latest = leaseSet.getLatestLeaseDate();
        }

        long now = _context.clock().now();

        // Reject old (expired) LeaseSets
        err = checkExpiredLeaseSet(key, leaseSet, earliest, latest, now);
        if (err != null) {return err;}

        // If the LeaseSet expires too far into the future, reject it (to handle clock skew issues)
        err = checkFutureExpiration(type, latest, now);
        if (err != null) {return err;}

        // Passed all validation checks - LeaseSet is valid and current
        return null;
    }

    /**
     * <p>Start of the reason {@link #validateKeyMatch(Hash, LeaseSet)} gives when
     * the payload is a well-formed LeaseSet that belongs to another destination.
     * The store path reads this prefix to decide whether a refusal says anything
     * about the key it was written under - see {@link #implicatesKey(String)}.
     */
    static final String KEY_MISMATCH_PREFIX = "Key does not match the LeaseSet destination [";

    /**
     * <p>Check that the key matches the LeaseSet hash.
     * <p>
     * The validators return the reason and log nothing: the caller of
     * {@link #validate(Hash, LeaseSet)} is the one site that has the key, the
     * LeaseSet's shape and its dates together, and it writes them as one entry.
     * A validator that both logs and returns writes the same event twice - the
     * live log showed 45,419 "Invalid NetDbStore attempt!" lines beside 45,423
     * "Store validation failed" lines for the same 45.4k stores.
     *
     * @param key the expected key (destination hash) for this LeaseSet
     * @param leaseSet the LeaseSet instance to validate
     * @return a descriptive reason why the key does not match, or why the entry
     *         has no destination to match it against, or null
     * @since 0.9.72+ (package-visible and static so the reason is testable)
     */
    static String validateKeyMatch(Hash key, LeaseSet leaseSet) {
        // Read the entry's hash once. The reason has to describe the value that
        // was compared, and getHash() is a live computation over the entry's
        // published identity, not a stored field.
        Hash lsHash = leaseSet.getHash();
        if (lsHash == null) {
            // No published identity to compare against - a different fact from a
            // mismatch, and there is no hash to put in brackets beside it.
            return "The LeaseSet publishes no destination to compare the key against";
        }
        if (key.equals(lsHash)) {return null;}
        // What the caller cannot supply on its own: the destination this
        // LeaseSet really belongs to, beside the key it was stored under. The
        // form is rendered from the current bytes, because a cached form can
        // describe bytes that were rewritten after it was made - and the caller
        // prints the key beside this, so two renderings from different moments
        // read as one destination that is not itself.
        return KEY_MISMATCH_PREFIX + liveShortBase32(lsHash) + ']';
    }

    /**
     * <p>Does this store refusal say the key has no usable entry, as opposed to
     * saying the sender paired a key and an entry that do not belong together?
     * <p>A key mismatch is the sender's error and says nothing about the key: the
     * entry we hold under it is untouched, and the payload is a valid LeaseSet
     * for a destination that has its own key. Holding such a key rejected charges
     * a definitive lookup failure to an innocent destination and stops us
     * re-probing it for {@link #STORE_REJECT_MS}. Measured live on 2026-12-16, one
     * key carried another destination's LeaseSet 8,582 times in 14 minutes, and
     * every copy fed that key's negative-cache streak.
     *
     * @param err the reason from {@link #validate(Hash, LeaseSet)}
     * @return true when the refusal is about this key and its entry, so the key
     *         should be held rejected and counted as a lookup failure
     * @since 0.9.72+
     */
    static boolean implicatesKey(String err) {
        return err != null && !err.startsWith(KEY_MISMATCH_PREFIX);
    }

    /**
     * <p>The eight-character base32 form of a hash's bytes as they are right now.
     * <p>{@link Hash} caches its base32 form on first request and hands out its
     * backing array, so a hash whose array went back to
     * {@link net.i2p.util.SimpleByteCache} keeps describing bytes it no longer
     * holds. A log line that compares two hashes has to compare their current
     * forms, or it reports a destination as not itself.
     *
     * @param hash the hash to render, may be null
     * @return the live short form, or {@code unknown} for a null hash
     * @since 0.9.72+
     */
    static String liveShortBase32(Hash hash) {
        if (hash == null) {return "unknown";}
        byte[] data = hash.toByteArray();
        if (data == null) {return hash.toShortBase32();}
        String s = Base32.encode(data);
        return s.length() >= 8 ? s.substring(0, 8) : s;
    }

    /**
     * <p>Verify the LeaseSet's cryptographic signature validity.
     *
     * @param key the expected key (destination hash) for this LeaseSet
     * @param leaseSet the LeaseSet instance to validate
     * @return a descriptive reason why the signature is invalid, or null
     * @throws UnsupportedCryptoException if the signature type is unsupported
     */
    private String validateSignature(Hash key, LeaseSet leaseSet) throws UnsupportedCryptoException {
        if (leaseSet.verifySignature()) {return null;}
        processStoreFailure(key, leaseSet); // This may throw UnsupportedCryptoException if signature type is unsupported
        // The caller names the key, and at this point the key is the LeaseSet's
        // own hash, so the reason adds only what failed.
        return "Invalid LeaseSet signature";
    }

    /**
     * <p>Reject a LeaseSet whose timestamps are outdated (stale).
     *
     * @param key the expected key (destination hash) for this LeaseSet
     * @param leaseSet the LeaseSet instance to validate
     * @param earliest earliest relevant date
     * @param latest latest relevant date
     * @param now current time in ms, from the router clock
     * @return a descriptive reason why the LeaseSet is expired, or null
     */
    private String checkExpiredLeaseSet(Hash key, LeaseSet leaseSet, long earliest, long latest, long now) {
        final long TEN_MINUTES_MS = 10 * 60 * 1000L;  // 10 minutes in milliseconds
        // Determine if LeaseSet timestamps are outdated (stale)
        boolean isEarliestStale = earliest <= now - TEN_MINUTES_MS;
        // The dates in a stored LeaseSet are the destination's own clock, so how
        // long past its last lease we still accept a store is clock tolerance, not
        // a lease margin - the future-expiration check below uses the same window.
        boolean isLatestStale = latest <= now - Router.CLOCK_FUDGE_FACTOR;
        if (!isEarliestStale && !isLatestStale) {return null;}
        long age = now - earliest;
        // If there are no leases, aggressively mark lookups as failed to reduce retries
        if (leaseSet.getLeaseCount() == 0) {
            for (int i = 0; i < NegativeLookupCache.MAX_FAILS; i++) {
                lookupFailed(key);
            }
        }
        // The caller's one entry carries the lease count and both lease dates as
        // ages, which is what the log line this replaces used to say.
        return "LeaseSet expired " + DataHelper.formatDuration(age) + " ago";
    }

    /**
     * <p>Reject a LeaseSet that expires too far into the future, to handle
     * clock skew issues.
     *
     * @param type the LeaseSet type, to pick the window a meta LeaseSet gets
     * @param latest latest relevant date
     * @param now current time in ms, from the router clock
     * @return a descriptive reason why the LeaseSet is rejected, or null
     * @since 0.9.72+ (package-visible and static so the reason is testable)
     */
    static String checkFutureExpiration(int type, long latest, long now) {
        // Determine limits for future expiration timestamps
        long futureLimit = Router.CLOCK_FUDGE_FACTOR + MAX_LEASE_FUTURE;
        long metaFutureLimit = Router.CLOCK_FUDGE_FACTOR + MAX_META_LEASE_FUTURE;

        boolean isFutureTooFar =
            latest > now + futureLimit &&
            (type != DatabaseEntry.KEY_TYPE_META_LS2 || latest > now + metaFutureLimit);
        if (!isFutureTooFar) {return null;}
        long age = latest - now;
        long limit = type == DatabaseEntry.KEY_TYPE_META_LS2 ? metaFutureLimit : futureLimit;
        return "LeaseSet expires " + DataHelper.formatDuration(age) + " in the future, beyond the "
               + DataHelper.formatDuration(limit) + " clock-skew limit";
    }

    /**
     * <p>Store the LeaseSet without persisting it to disk.
     *
     * @param key the LeaseSet key
     * @param leaseSet the LeaseSet to store
     * @return the previous entry for the key, or null
     * @throws IllegalArgumentException if the LeaseSet is not valid
     */
    @Override
    public LeaseSet store(Hash key, LeaseSet leaseSet) throws IllegalArgumentException {
        return store(key, leaseSet, false);
    }

    /**
     * <p>Store the leaseSet.
     * <p>
     * If the store fails due to unsupported crypto, it will negative cache
     * the hash until restart.
     *
     * @param key the hash key
     * @param leaseSet the leaseSet to store
     * @param force always store even if not newer
     * @return previous entry or null
     * @throws IllegalArgumentException if the leaseSet is not valid
     * @throws UnsupportedCryptoException if that's why it failed.
     */
    public LeaseSet store(Hash key, LeaseSet leaseSet, boolean force) throws IllegalArgumentException {
        if (!_initialized) {return null;}

        LeaseSet rv;
        try {
            rv = (LeaseSet)_ds.get(key);
            if (rv != null && !force && !shouldAcceptLeaseSet(rv, leaseSet, _context.clock().now())) {
                if (_log.shouldDebug()) {
                    // Collapsed per key and per NetDb, because the condition belongs to the key
                    // and the generation, not to the delivery: every floodfill closest to a key
                    // forwards the same generation, so the second and later copies reach us as
                    // duplicates. The NetDb is in the key because the suppressor is shared by
                    // every sub-NetDb — measured live on 2026-12-16, one destination was refused
                    // 18,394 times in one minute, 80% of a 103,034-row ring, and the same key is
                    // refused in several of the 16 client sub-NetDbs here.
                    _log.debugThrottled("ls-store-dup " + this + ' ' + key.toShortBase32(),
                                        duplicateStoreRow(key, rv, leaseSet, _context.clock().now(),
                                                          toString()));
                }
                // Copy over relevant metadata flags without re-storing
                copyStoreMetadata(rv, leaseSet);
                return rv;
            }
        } catch (ClassCastException cce) {
            throw new IllegalArgumentException("Attempt to replace RouterInfo with LeaseSet: " + leaseSet, cce);
        }

        // spoof / hash collision detection
        // todo allow non-exp to overwrite exp
        checkForHashCollision(rv, leaseSet, force);

        EncryptedLeaseSet encls = null;
        int type = leaseSet.getType();
        if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            // set dest or key before validate() calls verifySignature() which
            // will do the decryption
            encls = (EncryptedLeaseSet) leaseSet;
            resolveBlindData(encls, leaseSet, key);
        }

        String err = validate(key, leaseSet);
        if (err != null) {
            long now = _context.clock().now();
            // Counted before anything else decides what to do with it: the refusal mix
            // is otherwise only in the log, and the log is throttled per key.
            addRefusedStat(_context.statManager(), refusalCause(err));
            // A LeaseSet that fails validation under this key does not become
            // valid by being fetched again. The store leaves the NetDb empty,
            // so the next send re-probes and the same bad entry comes back:
            // 1,639 re-fetches of one destination in 133 minutes of one live
            // router. Hold the key rejected for a bounded window and count one
            // definitive lookup failure against it.
            if (implicatesKey(err)) {
                rejectStore(key, now);
            } else {
                // The payload belongs to another destination, so the key is not
                // the suspect part of this store and its lookup record stays
                // clean. Count it instead: the condition belongs to the sender,
                // and it is only visible at all if something adds it up.
                _context.statManager().addRateData(STAT_STORE_KEY_MISMATCH, 1);
            }
            if (_log.shouldWarn()) {
                // The reason is the fact, and it was only in the exception. The
                // dates are relative to now, because the log line's own timestamp
                // is the reference and a 13-digit epoch value makes the reader do
                // arithmetic. The shape and the dates belong together on the
                // second line, and the packer is what keeps them there: the lease
                // window reads differently in each of its three states, and a line
                // joined by hand is over the column for the longest of them.
                // The lease window is only
                // worth naming when the leases have dates - with none, both
                // bounds are unset and saying so twice says nothing - and the
                // expiry is only named when it is not that range's end under a
                // second label, see reportsExpiry().
                // Collapsed per key: the condition belongs to the destination,
                // and an application that keeps sending at it writes one line
                // per attempt.
                StringBuilder sb = new StringBuilder(128);
                sb.append("Store validation failed [").append(liveShortBase32(key)).append("] -> ").append(err);
                long earliest = leaseSet.getEarliestLeaseDate();
                long latest = leaseSet.getLatestLeaseDate();
                sb.append('\n');
                sb.append(Log.packRow("* " + leaseSetName(leaseSet.getType()) +
                                      " * Leases: " + leaseSet.getLeaseCount(),
                                      leaseWindow(earliest, latest, now),
                                      ls2Published(leaseSet, now),
                                      ls2Expiry(leaseSet, latest, now)));
                sb.append(hashMismatchClause(key, leaseSet.getHash(),
                                             !key.equals(leaseSet.getHash())));
                _log.warnThrottled(storeRejectKey(key), sb.toString());
            }
            throw new IllegalArgumentException("Invalid NetDbStore attempt -> " + err);
        }

        if (force) {_ds.forcePut(key, leaseSet);}
        else {_ds.put(key, leaseSet);}

        if (rv == null) {knownLeaseSetsCount.incrementAndGet();}

        // A LeaseSet landing for a destination we had been failing to find ends an
        // outage, and nothing else says so: a search that never ran reports no
        // success, and the store stats count messages, not destinations. Measured
        // live, a destination's LeaseSet arrived 76 seconds after the last failed
        // lookup in a run that had gone on over two hours, and the logs held no row
        // for the arrival at all.
        Long failingSince = _searchFailingSince.remove(key);
        long storedAt = _context.clock().now();
        if (reportsSearchRecovery(failingSince, storedAt) && _log.shouldInfo()) {
            _log.info(searchRecoveryRow(key, failingSince.longValue(), storedAt));
        }

        handleBlindStore(encls, leaseSet);
        return rv;
    }

    /**
     * <p>Copy the received-by / received-as-reply / received-as-published
     * metadata flags from the incoming LeaseSet onto the stored copy,
     * without re-storing the entry.
     * <p>Only when the incoming payload is the same destination we hold. A store
     * refused as a duplicate has not been validated yet, so a payload that belongs
     * under another key gets here, and its flags describe another destination's
     * delivery: copying them marks our held entry as replied-to or published
     * because of a message about somebody else. The key-mismatch counter exists
     * because peers do send exactly that.
     *
     * @param rv the stored copy, non-null
     * @param leaseSet the incoming LeaseSet
     */
    static void copyStoreMetadata(LeaseSet rv, LeaseSet leaseSet) {
        Destination mine = rv.getDestination();
        Destination theirs = leaseSet.getDestination();
        if (mine == null || theirs == null || !mine.equals(theirs)) {return;}
        Hash to = leaseSet.getReceivedBy();
        if (to != null) {rv.setReceivedBy(to);}
        else if (leaseSet.getReceivedAsReply()) {rv.setReceivedAsReply();}
        if (leaseSet.getReceivedAsPublished()) {rv.setReceivedAsPublished();}
    }

    /**
     * <p>Reject a store whose LeaseSet hash collides with an existing
     * LeaseSet for a different destination.
     *
     * @param rv the stored copy, or null
     * @param leaseSet the incoming LeaseSet
     * @param force if true, skip the collision check
     * @throws IllegalArgumentException on a hash collision
     */
    private void checkForHashCollision(LeaseSet rv, LeaseSet leaseSet, boolean force) {
        if (rv != null && !force) {
            Destination d1 = leaseSet.getDestination();
            Destination d2 = rv.getDestination();
            if (d1 != null && d2 != null && !d1.equals(d2)) {
                throw new IllegalArgumentException("LeaseSet Hash collision");
            }
        }
    }

    /**
     * <p>Resolve blind data for an encrypted LeaseSet so validate() can
     * verify the signature, setting the secret before the destination.
     *
     * @param encls the encrypted LeaseSet
     * @param leaseSet the incoming LeaseSet, for the signing key
     * @param key the hash this LeaseSet is being stored under, for the log rows
     */
    private void resolveBlindData(EncryptedLeaseSet encls, LeaseSet leaseSet, Hash key) {
        BlindData bd = blindCache().getReverseData(leaseSet.getSigningKey());
        if (bd != null) {
            if (_log.shouldInfo()) {
                // One row, not the BlindData dump: its twelve tab-aligned lines
                // bury the two facts that matter, which key opened it and whether
                // a secret came with it.
                _log.info("Found blind data for an encrypted LeaseSet -> Decrypting it"
                          + " * LeaseSet: [" + key.toShortBase32() + "]"
                          + " * Secret: " + (bd.getSecret() != null ? "Held" : "None"));
            }
            // secret must be set before destination
            String secret = bd.getSecret();
            if (secret != null) {encls.setSecret(secret);}
            Destination dest = bd.getDestination();
            if (dest != null) {encls.setDestination(dest);}
            else {encls.setSigningKey(bd.getUnblindedPubKey());}
            // per-client auth
            if (bd.getAuthType() != BlindData.AUTH_NONE) {
                encls.setClientPrivateKey(bd.getAuthPrivKey());
            }
        } else {
            // if we created it, there's no blind data, but it's still decrypted
            if (encls.getDecryptedLeaseSet() == null && _log.shouldDebug()) {
                // Normal for a blinded destination we are not the client of - we
                // have no key to open it, so only the outer signature can be
                // checked. INFO read as a fault 82 times in one log window for a
                // condition that is not one, and named no LeaseSet to read it
                // against: the destination is null until the blind data resolves
                // it, so the hash of the entry as published is the identifier.
                _log.debug("Encrypted LeaseSet [" + key.toShortBase32() +
                           "] has no blind data -> Verifying outer signature only");
            }
        }
    }

    /**
     * <p>After storing, handle the blind data bookkeeping: an encrypted
     * LeaseSet we have now decrypted is stored under its own key, and a
     * blinded-when-published LeaseSet marks its destination as blinded.
     *
     * @param encls the encrypted LeaseSet, or null
     * @param leaseSet the stored LeaseSet
     */
    private void handleBlindStore(EncryptedLeaseSet encls, LeaseSet leaseSet) {
        if (encls != null) {
            // we now have decrypted it, store it as well
            LeaseSet decls = encls.getDecryptedLeaseSet();
            if (decls != null) {
                if (_log.shouldWarn()) {
                    _log.warn("Successfully decrypted encrypted LeaseSet: " + decls);
                }
                // recursion
                Destination dest = decls.getDestination();
                store(dest.getHash(), decls);
                blindCache().setBlinded(dest);
            }
        } else if (leaseSet.getType() == DatabaseEntry.KEY_TYPE_LS2 || leaseSet.getType() == DatabaseEntry.KEY_TYPE_META_LS2) {
            // if it came in via garlic
            LeaseSet2 ls2 = (LeaseSet2) leaseSet;
            if (ls2.isBlindedWhenPublished()) {
                Destination dest = leaseSet.getDestination();
                if (dest != null) {blindCache().setBlinded(dest, null, null);}
            }
        }
    }

    /**
     * <p>Utility to determine if a is newer than b.
     * Uses publish date if a and b are both LS2, else earliest lease date.
     *
     * @param a non-null
     * @param b non-null
     * @return if a is newer than b
     */
    public static boolean isNewer(LeaseSet a, LeaseSet b) {
        boolean aIsLS2 = a.getType() != DatabaseEntry.KEY_TYPE_LEASESET;
        boolean bIsLS2 = b.getType() != DatabaseEntry.KEY_TYPE_LEASESET;
        if (aIsLS2 && bIsLS2) {
            return ((LeaseSet2) a).getPublished() > ((LeaseSet2) b).getPublished();
        } else if (aIsLS2) {
            return ((LeaseSet2) a).getPublished() > b.getEarliestLeaseDate();
        } else if (bIsLS2) {
            return a.getEarliestLeaseDate() > ((LeaseSet2) b).getPublished();
        }
        return a.getEarliestLeaseDate() > b.getEarliestLeaseDate();
    }

    /**
     * <p>The date {@link #isNewer} compares for one LeaseSet: the publish date for an
     * LS2 of any flavour, the earliest lease date for a v1 LeaseSet.
     * <p>A rejected store is unreadable without it - "the same or newer" is a claim
     * about one number, and printing that number for both copies is what separates a
     * peer echoing a generation we already hold from a peer holding a stale one.
     *
     * @param ls non-null
     * @return the date the anti-clobber rule compared, in ms since the epoch, or 0 if
     *         the entry carries none
     * @since 0.9.72+
     */
    static long comparedDate(LeaseSet ls) {
        return ls.getType() != DatabaseEntry.KEY_TYPE_LEASESET ?
               ((LeaseSet2) ls).getPublished() : ls.getEarliestLeaseDate();
    }

    /**
     * <p>Determine whether an incoming LeaseSet may replace the currently stored copy.
     * <p>
     * The anti-clobber rule: a strictly-newer incoming copy always replaces the
     * stored copy; an equal- or older-dated incoming copy is rejected so a late
     * echo or duplicate cannot clobber fresher data (see {@link #isNewer}).
     * <p>
     * Exception: when the stored copy has lapsed - its latest lease ends within
     * {@link net.i2p.router.Router#LEASE_FUDGE_FACTOR} of {@code now} - the stored copy
     * carries no reachability value, so any incoming copy is accepted to restore
     * service, still validated by the caller before {@link #store}.  Without
     * this, a hidden service that re-publishes the same LeaseSet2 generation,
     * with an unchanged publish date, can never refresh a lapsed local copy,
     * leaving the destination unreachable until the service happens to generate
     * a brand-new LeaseSet2.
     *
     * @param stored the currently stored copy, non-null
     * @param incoming the incoming copy, non-null
     * @param now the current time in ms
     * @return true if the incoming copy should replace the stored copy
     * @since 0.9.71+
     */
    static boolean shouldAcceptLeaseSet(LeaseSet stored, LeaseSet incoming, long now) {
        if (isNewer(incoming, stored)) {return true;}
        return stored.getLatestLeaseDate() <= now - Router.LEASE_FUDGE_FACTOR;
    }


    /**
     * <p>Determine whether this routerInfo will be accepted as valid and
     * current given what we know now. Call this only on first store, to
     * check the key and signature once.
     * <p>
     * If the store fails due to unsupported crypto, it will banlist the
     * router hash until restart and then throw UnsupportedCryptoException.
     *
     * @param key hash the entry is stored under, compared against the
     *            RouterInfo's own identity hash
     * @param routerInfo the RouterInfo about to be stored
     * @return reason why the entry is not valid, or null if it is valid
     * @throws UnsupportedCryptoException if that's why it failed.
     */
    private String validate(Hash key, RouterInfo routerInfo) throws IllegalArgumentException {
        if (!key.equals(routerInfo.getIdentity().getHash())) {
            if (_log.shouldWarn()) {
                _log.warn("NetDb store refused -> Key [" + key.toShortBase64() +
                          "] does not match the RouterInfo identity [" +
                          routerInfo.getIdentity().getHash().toShortBase64() + "]");
            }
            return "Key does not match routerInfo.identity";
        }
        // todo experimental sig types
        if (!routerInfo.isValid()) {
            processStoreFailure(key, routerInfo); // throws UnsupportedCryptoException
            if (_log.shouldWarn()) {
                _log.warn("Invalid RouterInfo signature detected for [" + routerInfo.getIdentity().getHash().toShortBase64() + "]");
            }
            return "Invalid RouterInfo signature";
        }
        int id = routerInfo.getNetworkId();
        if (id != _networkID) {
            String ipPort = TransportImpl.getRouterIPPort(routerInfo);
            if (id == -1) {
                // old i2pd bug, possibly at startup, don't ban forever
                _banLogger.logBan(key, ipPort, "No Network specified", Banlist.BANLIST_DURATION_NO_NETWORK, routerInfo);
                _context.banlist().banlistRouter(key, "No Network specified", null, null,
                                                 _context.clock().now() + Banlist.BANLIST_DURATION_NO_NETWORK);
            } else {
                _banLogger.logBanForever(key, ipPort, "Not in our Network: " + id, routerInfo);
                _context.banlist().banlistRouterForever(key, "" + "Not in our Network: " + id);
            }
            if (_log.shouldWarn()) {
                _log.warn("BAD Network detected for [" + routerInfo.getIdentity().getHash().toShortBase64() + "]");
            }
            return "Not in our network";
        }
        FamilyKeyCrypto fkc = _context.router().getFamilyKeyCrypto();
        if (fkc != null) {
            FamilyKeyCrypto.Result r = fkc.verify(routerInfo);
            switch (r) {
                case BAD_KEY:
                case INVALID_SIG:
                    Hash h = routerInfo.getHash();
                    // never fail our own router, that would cause a restart and rekey
                    if (h.equals(_context.routerHash())) {break;}
                    return "BAD Family " + r + ' ' + h;

                case NO_SIG:
                    // Routers older than 0.9.54 that added a family and haven't restarted
                    break;

                case BAD_SIG:
                    // To be investigated
                    break;

                default:
                    break;
            }
        }
        return validate(routerInfo);
    }

    /**
     * <p>Determine whether this routerInfo will be accepted as valid and current
     * given what we know now.
     * <p>
     * Call this before each use, to check expiration.
     *
     * @param routerInfo the router info to validate
     * @return reason why the entry is not valid, or null if it is valid
     */
    String validate(RouterInfo routerInfo) throws IllegalArgumentException {
        if (shouldSkipValidation() || routerInfo == null) {return null;}

        long now = _context.clock().now();
        String routerId = getRouterId(routerInfo);
        String caps = capsAsWritten(routerInfo);
        Hash h = routerInfo.getIdentity().getHash();
        if (h == null) {_context.banlist().banlistRouterForever(Hash.FAKE_HASH, "Null RouterInfo hash"); return "Null RouterInfo hash";}
        boolean isUs = h.equals(_context.routerHash());
        int existing = getStoredRouterInfoCount();

        if (banInvalidNTCPAddresses(routerInfo, now, caps, routerId)) {return "Invalid NTCP address";}
        if (_context.banlist().isBanlisted(h)) {return "Router is banlisted";}
        if (checkXG(routerInfo, caps, routerId, h)) {return "XG Router";}
        if (checkLU(routerInfo, caps, routerId, h)) {return "LU Router";}

        long uptime = _context.router().getUptime();
        boolean upLongEnough = isUptimeLongEnough(uptime);
        long adjustedExpiration = computeAdjustedExpiration(existing);
        boolean dontFail = uptime < DONT_FAIL_PERIOD;

        if (checkCountryBlocking(routerInfo, caps, routerId, h)) {return "Country blocked";}

        String futureBanReason = checkFutureRouterInfo(routerInfo, now, caps, routerId, h, isUs);
        if (futureBanReason != null) {return futureBanReason;}

        String oldVersionBan = checkRouterVersion(routerInfo, caps, routerId, h);
        if (oldVersionBan != null) {return oldVersionBan;}

        String slowDrop = dropSlowRouter(routerInfo, now, existing, caps, routerId);
        if (slowDrop != null) {return slowDrop;}

        String addrCheckDrop = checkAddressesAndIntroducers(routerInfo, caps, routerId, isUs, dontFail);
        if (addrCheckDrop != null) {return addrCheckDrop;}

        String expirationDrop = checkExpirationBasedDrop(routerInfo, upLongEnough, adjustedExpiration, now, caps, routerId, isUs);
        if (expirationDrop != null) {return expirationDrop;}

        String shortExpireDrop = checkShortExpiration(routerInfo, caps, routerId, isUs);
        if (shortExpireDrop != null) {return shortExpireDrop;}

        String staleDropReason = checkStaleRouterInfo(routerInfo, upLongEnough, existing, routerId, isUs);
        if (staleDropReason != null) {return staleDropReason;}

        return null;
    }

    /**
     * <p>
     * Determines whether validation should be skipped based on initialization status or dummy communication system.
     *
     * @return true if validation should be skipped, false otherwise
     */
    private boolean shouldSkipValidation() {
        return !isInitialized() || _context.commSystem().isDummy();
    }

    /**
     * <p>Generates a short identifier for a router based on its hash.
     *
     * @param routerInfo the RouterInfo to extract the ID from
     * @return the first 6 characters of the base64-encoded router hash
     */
    private String getRouterId(RouterInfo routerInfo) {
        return routerInfo.getIdentity().getHash().toShortBase64();
    }

    /**
     * <p>The capabilities of a router as the NetDb checks read them: exactly as the
     * peer wrote them.
     * <p>
     * A capability letter is case-significant - the floodfill flag is the
     * lower-case 'f' {@link FloodfillNetworkDatabaseFacade#CAPABILITY_FLOODFILL}
     * and every other capability the router reads is written upper case, so an
     * upper-case 'F' names nothing. Folding the string, as this method used to,
     * therefore left no floodfill in it, and a floodfill reached the ban log and
     * the ban's own cause as an ordinary router.
     *
     * @param routerInfo the router being validated, null yields nothing
     * @return the capability string, empty when the peer declared none
     * @since 0.9.72+
     */
    static String capsAsWritten(RouterInfo routerInfo) {
        String caps = routerInfo != null ? routerInfo.getCapabilities() : null;
        return caps != null ? caps : "";
    }

    /**
     * <p>Does this capability string declare a floodfill? The flag is lower-case,
     * so the string has to be the peer's own - see {@link #capsAsWritten}.
     *
     * @param caps the capability string as the peer wrote it, null is not a floodfill
     * @return true if the peer declared the floodfill capability
     * @since 0.9.72+
     */
    static boolean isFloodfillCaps(String caps) {
        return caps != null && caps.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0;
    }

    /**
     * <p>
     * Checks for invalid NTCP2 addresses in the given RouterInfo and bans the router if any are found.
     *
     * @param routerInfo the RouterInfo to validate
     * @param now current timestamp in milliseconds
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @return true if the router has invalid NTCP addresses and was banned, false otherwise
     */
    private boolean banInvalidNTCPAddresses(RouterInfo routerInfo, long now, String caps, String routerId) {
        for (RouterAddress ra : routerInfo.getTargetAddresses("NTCP2")) {
            String i = ra.getOption("i");
            if (i != null && i.length() != 24) {
                Hash h = routerInfo.getIdentity().calculateHash();
                String ipPort = TransportImpl.getRouterIPPort(routerInfo);
                _banLogger.logBan(h, ipPort, "Invalid NTCP address", 24*60*60*1000L, routerInfo);
                _context.banlist().banlistRouter(h, "Invalid NTCP address", null, null, now + 24*60*60*1000L);
                if (_log.shouldWarn()) {
                    _log.warn("Banning " + (caps.isEmpty() ? "" : caps + " ") + "Router [" + routerId + "] for 24h -> Invalid NTCP address");
                }
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Checks if the router's uptime is long enough to begin validating other routers.
     * <p>
     * The minimum uptime is determined by the property "{@code router.validateRoutersAfter}" (in minutes),
     * or defaults to 20 minutes.
     *
     * @param uptime how long the router has been up, in milliseconds
     * @return true if the uptime is sufficient, false otherwise
     */
    private boolean isUptimeLongEnough(long uptime) {
        String validateUptime = _context.getProperty("router.validateRoutersAfter");
        if (validateUptime != null) {
            try {
                int mins = Integer.parseInt(validateUptime);
                return uptime > mins*60L*1000;
            } catch (NumberFormatException ignored) { /* ignored */ }
        }
        return uptime > 20L*60*1000;
    }

    /**
     * <p>Computes the expiration time for a RouterInfo based on current network conditions.
     * <p>
     * The expiration time can be customized via the "{@code router.expireRouterInfo}" property (in hours),
     * or defaults based on the number of existing routers or whether this is a floodfill.
     *
     * @param existingRouters the number of routers currently stored on disk
     * @return the adjusted expiration time in milliseconds
     */
    private long computeAdjustedExpiration(int existingRouters) {
        String expireRI = _context.getProperty("router.expireRouterInfo");
        boolean shouldBoost = _context.router().isHidden() ||
                              _context.router().getCapabilities().indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
        if (expireRI != null) {
            try {return (long) Integer.parseInt(expireRI) * 60 * 60 * 1000L;}
            catch (NumberFormatException ignored) { /* ignored */ }
        }
        long calculatedExpiry;
        if (floodfillEnabled() && existingRouters > 3000) {calculatedExpiry = ROUTER_INFO_EXPIRATION_FLOODFILL / 3 * 2;}
        else if (floodfillEnabled() && existingRouters > 2000) {calculatedExpiry = ROUTER_INFO_EXPIRATION_FLOODFILL;}
        else if (floodfillEnabled()) {calculatedExpiry = ROUTER_INFO_EXPIRATION_FLOODFILL * 3 / 2;}
        else if (existingRouters < 1000) {calculatedExpiry = ROUTER_INFO_EXPIRATION * 2;}
        else if (existingRouters < 2000) {calculatedExpiry = ROUTER_INFO_EXPIRATION * 3 / 2;}
        else {calculatedExpiry = ROUTER_INFO_EXPIRATION;}
        if (shouldBoost) {calculatedExpiry *= 2;}
        return calculatedExpiry;
    }

    /**
     * <p>Checks if the given router should be blocked due to country restrictions.
     * <p>
     * This includes:
     * - Strict country mode
     * - Hidden mode
     * - Configuration-based country bans
     * - XG router bans.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @param h the Hash of the router
     * @return true if the router should be blocked, false otherwise
     */
    private boolean checkCountryBlocking(RouterInfo routerInfo, String caps, String routerId, Hash h) {
        if (!_context.banlist().isCountryBanEnabled()) return false;
        refreshConfig(_context);
        String country = _context.commSystem().getCountry(h);
        if (country == null) country = "unknown";
        boolean isFF = isFloodfillCaps(caps);
        boolean isStrict = _context.commSystem().isInStrictCountry();
        boolean isHidden = _context.router().isHidden();
        boolean blockMyCountry = _cachedBlockMyCountry;
        Set<String> blockedCountries = getBlockedCountries();
        String myCountry = _cachedMyCountry;
        boolean isBanned = _context.banlist().isBanlisted(h);

        if ((isStrict || isHidden || blockMyCountry) && myCountry != null && myCountry.equals(country) && !isBanned) {
            String ipPort = TransportImpl.getRouterIPPort(routerInfo);
            if (_log.shouldWarn()) {
                String reason = isHidden ? "Hidden mode active and router is in same country" :
                                isStrict ? "We are in a strict country and so is this router" :
                                "i2np.hideMyCountry=true";
                _log.warn("Dropping RouterInfo [" + getRouterId(routerInfo) + "] -> " + reason);
                _log.warn("Banning " + (caps.isEmpty() ? "" : caps + " ") + (isFF ? "Floodfill" : "Router") +
                          " [" + routerId + "] for duration of session -> Router is in our country");
            }
            if (blockMyCountry) {
                _banLogger.logBanForever(h, ipPort, "In our country (banned via config)", routerInfo);
                _context.banlist().banlistRouterForever(h, "In our country (banned via config)");
            } else if (isHidden) {
                _banLogger.logBanForever(h, ipPort, "In our country (we are in Hidden mode)", routerInfo);
                _context.banlist().banlistRouterForever(h, "In our country (we are in Hidden mode)");
            } else {
                _banLogger.logBanForever(h, ipPort, "In our country (we are in a strict country)", routerInfo);
                _context.banlist().banlistRouterForever(h, "In our country (we are in a strict country)");
            }
            return true;
        }
if (blockedCountries.contains(country) && !isBanned) {
            String ipPort = TransportImpl.getRouterIPPort(routerInfo);
            if (_log.shouldWarn()) {
                _log.warn("Banning [" + routerId + "] -> Blocked country: " + country);
            }
            _banLogger.logBan(h, ipPort, "Blocked country: " + country, 8*60*60*1000L, routerInfo);
            _context.banlist().banlistRouter(h, "Blocked country: " + country, null, null, _context.clock().now() + 8*60*60*1000);
            _context.commSystem().forceDisconnect(h, "Blocked country: " + country);
            return true;
        }
return false;
    }

    /**
     * <p>Whether the router should be XG-banned: an X-tier (unlimited bandwidth)
     * router advertising the G (no tunnels) capability. The ban is one hour.
     *
     * @param routerInfo router under validation, source of the IP:port logged
     * @param caps capability string, checked for 'f' to label the ban log
     * @param routerId truncated base64 hash, used only in the log line
     * @param h router hash the ban is written against
     * @return true if the router is an XG router, banlisted here or already
     */
    private boolean checkXG(RouterInfo routerInfo, String caps, String routerId, Hash h) {
        if (!_context.banlist().isXgBanEnabled()) return false;
        if (isRouterXG(routerInfo, h.equals(_context.routerHash()))) {
            if (!_context.banlist().isBanlisted(h)) {
                boolean isFF = isFloodfillCaps(caps);
                String ipPort = TransportImpl.getRouterIPPort(routerInfo);
                // One line per ban put 284 rows in a 28-minute window. The full
                // record - hash, IP:port, caps, country - is in the ban log
                // file already, so the console gets one ban a minute and the
                // file keeps all of them.
                _log.warnThrottled("xg-ban", "Banning " + (isFF ? "Floodfill" : "Router") +
                                             " [" + routerId + "] -> Unlimited bandwidth, no tunnels"
                                             + "\n* Assessment: Probable botnet participant");
                _banLogger.logBan(h, ipPort, "XG " + (isFF ? "Floodfill" : "Router") + " (probable botnet participant)", 60*60*1000L, routerInfo);
                _context.banlist().banlistRouter(h, "XG " + (isFF ? "Floodfill" : "Router"), null, null, _context.clock().now() + 60*60*1000);
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Ban LU (low bandwidth) routers unconditionally for 1 hour.
     * These routers flood the network with no meaningful bandwidth contribution.
     *
     * @param routerInfo router under validation, source of the IP:port logged
     * @param caps capability string, null means no ban is possible
     * @param routerId truncated base64 hash, used only in the log line
     * @param h router hash the ban is written against
     * @return true if the router is a low-tier unreachable peer
     */
    private boolean checkLU(RouterInfo routerInfo, String caps, String routerId, Hash h) {
        if (!_context.banlist().isLuBanEnabled()) return false;
        if (Banlist.isLowTierUnreachable(caps)) {
            if (!_context.banlist().isBanlisted(h)) {
                String ipPort = TransportImpl.getRouterIPPort(routerInfo);
                String version = routerInfo.getVersion();
                String reason = version != null ? "LU Router (" + version + ")" : "LU Router";
                // One line per ban put 3,467 warnings in a 24-minute window. The
                // full record - hash, IP:port, caps, version, country - is in the
                // ban log file already, so the console gets one ban a minute and
                // the file keeps all of them.
                _log.warnThrottled("lu-ban", "Banning Router [" + routerId +
                                             "] -> Low bandwidth tier and unreachable" +
                                             (version != null ? " * Version: " + version : ""));
                _banLogger.logBan(h, ipPort, reason, 60*60*1000L, routerInfo);
                _context.banlist().banlistRouter(h, reason, null, null, _context.clock().now() + 60*60*1000);
            }
            return true;
        }
        return false;
    }

     /**
      * <p>Determines whether the given router qualifies as an XG router that should be blocked.
      * <p>
      * An XG router is defined as:
      * - Has the G capability (no tunnels)
      * - Has the X (unlimited bandwidth) capability.
      *
      * @param routerInfo the RouterInfo to evaluate
      * @param isUs true if the router is the local router
      * @return true if the router is an XG router and should be blocked
      */
    private boolean isRouterXG(RouterInfo routerInfo, boolean isUs) {
        String caps = routerInfo.getCapabilities();

        return !isUs && caps.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0 &&
               caps.indexOf(Router.CAPABILITY_BW_UNLIMITED) >= 0;
    }

    /**
     * <p>A lease-set key type named in words, for a log line. The type is one of
     * the {@link DatabaseEntry} KEY_TYPE_ constants, and a bare number makes the
     * reader look it up - and a "LeaseSet 2" sitting beside a "Leases: 3" on the
     * next segment reads as two lease sets, not the second version.
     *
     * @param type the lease-set key type
     * @return the name with its version spelled out, or "LeaseSet version N" for a
     *         type this version does not know
     * @since 0.9.72+
     */
    private static String leaseSetName(int type) {
        switch (type) {
            case DatabaseEntry.KEY_TYPE_LEASESET: return "LeaseSet version 1";
            case DatabaseEntry.KEY_TYPE_LS2: return "LeaseSet version 2";
            case DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2: return "Encrypted LeaseSet version 2";
            case DatabaseEntry.KEY_TYPE_META_LS2: return "Meta LeaseSet version 2";
            default: return "LeaseSet version " + type;
        }
    }

    /**
     * <p>A lease-set date relative to now, for a log line. The log line's own
     * timestamp is the reference, so an absolute epoch-millisecond value makes
     * the reader do arithmetic on a 13-digit number; the offset is the fact.
     *
     * @param date the epoch-millisecond date, zero or negative when unset
     * @param now current timestamp in milliseconds
     * @return "N ago", "in N", or "unset"
     * @since 0.9.72+
     */
    static String leaseDate(long date, long now) {
        if (date <= 0) {return "unset";}
        long d = date - now;
        return d >= 0 ? "in " + DataHelper.formatDuration(d) : DataHelper.formatDuration(-d) + " ago";
    }

    /**
     * <p>A lease-set date still ahead of now, as a bare duration, for a key that
     * already carries the preposition.
     * <p>{@code * Expiry: in 5m} and {@code * Valid until: in 9m} put a lowercase
     * preposition where a value belongs - 846 of these rows on a live router in 9h52m -
     * and the preposition belongs on the key, which is what says which way the offset
     * runs: {@code * Expires in: 5m}, {@code * Usable in: 3m}. A date already behind us
     * keeps its "ago" form from {@link #leaseDate}, since no "in" key reads correctly
     * over a past date.
     *
     * @param date the epoch-millisecond date, zero or negative when unset
     * @param now current timestamp in milliseconds
     * @return the duration from now to the date, {@code "unset"} when the date is not
     *         set
     * @since 0.9.72+
     */
    static String leaseOffset(long date, long now) {
        if (date <= 0) {return "unset";}
        return DataHelper.formatDuration(Math.abs(date - now));
    }

    /**
     * <p>The lease-set validity window as one log segment, in the words the reader
     * needs for the state the LeaseSet is actually in.
     * <p>The row used to print both bounds as a range built from the same relative-date
     * helper, and that reads as a broken sentence once the bounds are in the future:
     * {@code Valid: in 165.6s to in 9m} says nothing about whether the entry is usable
     * now, and 40 of these rows in a 30-minute live window were all leases that had not
     * started yet. Naming the state - expired, not yet valid, valid until - is the fact
     * the reader is asking about, and it drops the doubled "in ... to in ...". The start
     * bound is only named when it is the reason the entry is unusable, and both bounds
     * stay offsets so the segment still fits the column.
     * <p>The key names what expires. A refused LS2 row carries the entry's own expiry
     * beside this window, and one key with two numbers reads as a row that disagrees
     * with itself.
     *
     * @param earliest the start of the first lease in epoch ms, zero or negative when
     *                 unset
     * @param latest the end of the last lease in epoch ms, zero or negative when unset
     * @param now current timestamp in milliseconds
     * @return the segment, without its leading "* ", or null when there is no end
     *         bound to report
     * @since 0.9.72+
     */
    static String leaseWindow(long earliest, long latest, long now) {
        if (latest <= 0) {return null;}
        if (latest <= now) {return "Leases expired: " + leaseDate(latest, now);}
        if (earliest > now) {
            return "Usable in: " + leaseOffset(earliest, now) +
                   " * Leases expire in: " + leaseOffset(latest, now);
        }
        return "Leases expire in: " + leaseOffset(latest, now);
    }

    /**
     * <p>The LeaseSet's own publication offset as a log segment, or null when the entry
     * is not an LS2 and carries no publication date.
     *
     * @param leaseSet the entry being refused
     * @param now current timestamp in milliseconds
     * @return the segment, without its leading "* ", or null
     * @since 0.9.72+
     */
    static String ls2Published(LeaseSet leaseSet, long now) {
        if (!(leaseSet instanceof LeaseSet2)) {return null;}
        return "Published: " + leaseDate(((LeaseSet2) leaseSet).getPublished(), now);
    }

    /**
     * <p>The LS2 expiry as a log segment, or null when the entry is not an LS2 or the
     * expiry repeats the lease window the row has already printed - see
     * {@link #reportsExpiry(long, long, long)}.
     * <p>The key names the entry rather than its leases, so a row that carries
     * {@link #leaseWindow} beside this holds two dates and not one date twice.
     *
     * @param leaseSet the entry being refused
     * @param latest the end of the last lease in epoch ms, as the row printed it
     * @param now current timestamp in milliseconds
     * @return the segment, without its leading "* ", or null
     * @since 0.9.72+
     */
    static String ls2Expiry(LeaseSet leaseSet, long latest, long now) {
        if (!(leaseSet instanceof LeaseSet2)) {return null;}
        long expires = ((LeaseSet2) leaseSet).getExpires();
        if (!reportsExpiry(expires, latest, now)) {return null;}
        return expires >= now ? "LeaseSet expires in: " + leaseOffset(expires, now)
                              : "LeaseSet expired: " + leaseDate(expires, now);
    }

    /**
     * <p>Counts one refused store against the stat for its cause, creating that stat the
     * first time the cause is seen.
     * <p>The causes cannot be enumerated at startup: they are the sentences the validators
     * return, and a refusal reason added next release must still be counted rather than
     * land in a catch-all that hides it. A stat created on first use is how the rest of the
     * router's counters work. The read of {@link StatManager#getRate} only skips the
     * registration work - {@link StatManager#createRateStat} is itself atomic, so two
     * threads meeting a new cause for the first time cannot both replace the stat.
     *
     * @param stats the manager to count against
     * @param cause the label from {@link #refusalCause(String)}, never empty
     * @since 0.9.72+
     */
    static void addRefusedStat(StatManager stats, String cause) {
        String name = STAT_STORE_REFUSED_PREFIX + cause;
        if (stats.getRate(name) == null) {
            stats.createRateStat(name,
                "Stores refused by LeaseSet validation: " + cause,
                "NetworkDatabase", RATES); // KademliaNetworkDatabaseFacade.store()
        }
        stats.addRateData(name, 1);
    }

    /**
     * <p>The cause label for a refused store, appended to {@link #STAT_STORE_REFUSED_PREFIX}
     * to name the counter it is counted against.
     * <p>A refusal reason is a sentence, and several of them carry a duration or a hash in
     * the middle - "LeaseSet expired 4m ago", "Key does not match the LeaseSet destination
     * [xxxxxxxx]" - so the whole string cannot be a stat key. The leading words up to the
     * first variable part are what identifies the cause, and they are stable across every
     * occurrence of the same refusal. Unknown causes fall back to the first word rather
     * than to a bucket that would hide a new cause inside an old one.
     * <p>The words are joined with {@code _}, not a space and not a hyphen. A stat name is
     * one token everywhere the dump is read - a graph legend, a grep, a dashboard key - and
     * the Prometheus exporter of a live router dropped both store-refusal counters outright,
     * present on the stats page with data behind them and absent from the metrics dump,
     * because a metric name there is {@code [a-zA-Z0-9_:]} and the labels were joined with a
     * hyphen. No other stat name in this tree carries one.
     *
     * @param err the reason from {@link #validate(Hash, LeaseSet)}, non-null
     * @return the cause label, a {@code [a-z0-9_]+} token, never null or empty
     * @since 0.9.72+
     */
    static String refusalCause(String err) {
        if (err.startsWith(KEY_MISMATCH_PREFIX)) {return "key_mismatch";}
        // The variable part of each reason starts at a digit, a bracket, or a
        // parenthetical aside: the duration in an expiry reason, the hash in a family or
        // RouterInfo reason, the explanation a stale-form reason appends. Cut there.
        int cut = err.length();
        for (int i = 0; i < err.length(); i++) {
            char c = err.charAt(i);
            if (c >= '0' && c <= '9' || c == '[' || c == '(') {cut = i; break;}
        }
        String cause = err.substring(0, cut).trim().toLowerCase(Locale.ROOT);
        // A stat name is one token everywhere the dump is read - a graph legend, a grep, a
        // dashboard key - so the words of the reason are joined, not left as a sentence.
        cause = cause.replaceAll("[ ,.;:]+", "_");
        while (cause.endsWith("_")) {
            cause = cause.substring(0, cause.length() - 1);
        }
        return cause.isEmpty() ? "unknown" : cause;
    }

    /**
     * <p>Whether a store-refusal row should name the LeaseSet's own expiry.
     * <p>The row already carries the end of the last lease - as {@code Valid until:} or
     * as the end of {@code Not valid yet:} - and an LS2's expiry is normally that same
     * instant: the live row read {@code Valid: in 3m to in 9m * Expires: in 9m}, one
     * value written twice, and the second copy pushed the segments line past what the
     * console fits on one line. Compare the rendered forms rather than the epoch values
     * - the row prints a coarse offset, so two dates a few seconds apart are one fact.
     *
     * @param expires the LS2 expiry in epoch ms, zero or negative when unset
     * @param latest the end of the last lease in epoch ms, zero or negative when unset
     * @param now current timestamp in milliseconds
     * @return true when the expiry says something the lease range does not already
     * @since 0.9.72+
     */
    static boolean reportsExpiry(long expires, long latest, long now) {
        if (expires <= 0) {return false;}
        return latest <= 0 || !leaseDate(expires, now).equals(leaseDate(latest, now));
    }

    /**
     * <p>When a LeaseSet stops being usable - the end of its last lease, not the date
     * it was published.
     * <p>The publish date says which copy is the newer generation; this says which copy
     * keeps the destination reachable longer, and the two are not the same number. An
     * LS2 carries an explicit expiry; a v1 LeaseSet has none, so its latest lease end
     * date is used, which is what {@link LeaseSet#isCurrent} tests.
     *
     * @param ls non-null
     * @return the expiry in ms since the epoch, or 0 if the entry carries none
     * @since 0.9.72+
     */
    static long expiryDate(LeaseSet ls) {
        return ls.getType() != DatabaseEntry.KEY_TYPE_LEASESET ?
               ((LeaseSet2) ls).getExpires() : ls.getLatestLeaseDate();
    }

    /**
     * <p>The adjective for a copy refused because we already hold the entry, for the
     * subject of the refusal row.
     * <p>Only two answers exist once the caller has refused: the copy carries the date of
     * the generation we hold, or an earlier one. Naming the comparison instead - "local
     * copy is the same or newer" - makes the reader do the arithmetic the code just did,
     * and hedging between the two answers hid which one dominates. The duplicate is 93.7%
     * of the dated refusals measured live on 2026-12-16, the floodfill echo, and the stale
     * copy is the one worth repairing.
     *
     * @param heldDate the compared date of the copy we hold
     * @param incomingDate the compared date of the copy that was refused
     * @return {@code "stale"} when ours is newer, {@code "duplicate"} when they match
     * @since 0.9.72+
     */
    static String refusalKind(long heldDate, long incomingDate) {
        return heldDate > incomingDate ? "stale" : "duplicate";
    }

    /**
     * <p>The dates that decided a refusal, after the row's arrow.
     * <p>Two copies of one generation carry one date, and that is the case 93.7% of the
     * time, so it is printed once, as the publish date of that generation: the same value
     * under two labels makes the reader diff two strings to learn they match. Only when
     * ours is newer are there two dates, and that pairing is the finding - it identifies a
     * peer holding a stale copy rather than an echo.
     * <p>The date is the one {@link #comparedDate} and the RouterInfo check read: an LS2
     * publish date, a v1 lease set's earliest lease start, a router's publish date.
     *
     * @param heldDate the compared date of the copy we hold
     * @param incomingDate the compared date of the copy that was refused
     * @param now the current time, in ms since the epoch
     * @return {@code Published: <age>} when the dates match, or {@code Ours: <age> *
     *         Theirs: <age>} when they differ
     * @since 0.9.72+
     */
    static String refusalDates(long heldDate, long incomingDate, long now) {
        if (heldDate == incomingDate) {
            return "Published: " + leaseDate(heldDate, now);
        }
        return "Ours: " + leaseDate(heldDate, now) + " * Theirs: " + leaseDate(incomingDate, now);
    }

    /**
     * <p>The row for a LeaseSet store refused because the copy we hold is not older
     * than the incoming one.
     * <p>"Local copy is newer" was wrong, and wrong in the direction that hid the
     * finding: {@link #shouldAcceptLeaseSet} refuses an incoming copy that is
     * <em>equal</em> as well as older, and equal is the common case, because every
     * floodfill closest to a key forwards the same generation. The row now calls the copy
     * a duplicate or a stale one, and carries the date that decided which, because that
     * is the whole difference between a duplicate echo and a peer holding stale data.
     *
     * @param key the key the store was attempted under
     * @param held the copy we already hold, non-null
     * @param incoming the copy that was refused, non-null
     * @param now the current time, in ms since the epoch
     * @return the log message, on one line, with the dates relative to {@code now}
     * @since 0.9.72+
     */
    static String duplicateStoreRow(Hash key, LeaseSet held, LeaseSet incoming, long now) {
        return duplicateStoreRow(key, held, incoming, now, null);
    }

    /**
     * <p>The same row, naming the NetDb that refused it, after the hash and before the dates.
     * <p>Sixteen client sub-NetDbs live on this router and one key is refused in several of
     * them, so a refusal that does not say which one cannot be read against the receipt row
     * that pairs with it. No sender is named here, unlike the RouterInfo row: measured over
     * 93,423 LeaseSet refusals in a 217-minute ring, 98.1% carried no sender at all and the
     * 1.9% that did named a floodfill the receipt row for the same key already names, and
     * putting both on one row pushed the stale case to 105 characters, past the limit.
     *
     * @param key the key the store was attempted under
     * @param held the copy we already hold, non-null
     * @param incoming the copy that was refused, non-null
     * @param now the current time, in ms since the epoch
     * @param dbLabel the NetDb that refused it, from {@link #toString()}, or null to leave
     *                it off the row
     * @return the log message, on one line, with the dates relative to {@code now}
     * @since 0.9.72+
     */
    static String duplicateStoreRow(Hash key, LeaseSet held, LeaseSet incoming, long now, String dbLabel) {
        long heldDate = comparedDate(held);
        long incomingDate = comparedDate(incoming);
        return "Not storing " + refusalKind(heldDate, incomingDate) + " LeaseSet [" +
               liveShortBase32(key) + "]" + (dbLabel == null ? "" : " to " + dbLabel) + " -> " +
               refusalDates(heldDate, incomingDate, now);
    }

    /**
     * <p>The row for a RouterInfo store refused because the copy we hold is not older
     * than the incoming one.
     * <p>The same defect the LeaseSet row had: the check is
     * {@code held.getPublished() >= incoming.getPublished()}, so an equal publish date
     * is refused as well. The row calls the copy a duplicate or a stale one and carries
     * the date that decided which, which is what separates a peer echoing a generation
     * from a peer holding a stale one.
     *
     * @param key the router the store was attempted for
     * @param held the copy we already hold, non-null
     * @param incoming the copy that was refused, non-null
     * @param now the current time, in ms since the epoch
     * @return the log message, on one line, with the dates relative to {@code now}
     * @since 0.9.72+
     */
    static String duplicateRouterInfoRow(Hash key, RouterInfo held, RouterInfo incoming, long now) {
        return duplicateRouterInfoRow(key, held, incoming, now, null);
    }

    /**
     * <p>The same row, with the router that delivered the refused copy named on it.
     * <p>No NetDb is named here: a RouterInfo lives only in the main NetDb, so that fact
     * discriminates on a LeaseSet row and never on this one. The sender is named even when
     * it is the router the entry names, because a router re-publishing a generation we
     * already hold is the 19% exception, not the rule — unlike a receipt, where that same
     * sender is 70.9% of the rows and is left off.
     *
     * @param key the router the store was attempted for
     * @param held the copy we already hold, non-null
     * @param incoming the copy that was refused, non-null
     * @param now the current time, in ms since the epoch
     * @param senderLabel the words naming the deliverer, or null to leave it off the row
     * @return the log message, on one line, with the dates relative to {@code now}
     * @since 0.9.72+
     */
    static String duplicateRouterInfoRow(Hash key, RouterInfo held, RouterInfo incoming, long now,
                                         String senderLabel) {
        long heldDate = held.getPublished();
        long incomingDate = incoming.getPublished();
        return "Not storing " + refusalKind(heldDate, incomingDate) + " RouterInfo [" +
               key.toShortBase64() + "]" + refusalSender(senderLabel) + " -> " +
               refusalDates(heldDate, incomingDate, now);
    }

    /**
     * <p>The {@code from} clause of a refusal row, written before the arrow with the rest of
     * the delivery facts, or nothing.
     * <p>A refusal is one row, so the caller that knows the delivery hands the name to the
     * caller that decides the refusal rather than writing a second row beside it. A caller
     * with no delivery to report — a store we asked for, a store from a handshake — passes
     * null and the row reads exactly as it did before.
     *
     * @param senderLabel the words naming the deliverer, or null
     * @return {@code " from <label>"}, or an empty string
     * @since 0.9.72+
     */
    static String refusalSender(String senderLabel) {
        return senderLabel == null ? "" : " from " + senderLabel;
    }

    /**
     * <p>Checks if the given router info was published in the future and bans it if so.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param now current timestamp in milliseconds
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @param h the Hash of the router
     * @param isUs true if the router is the local router
     * @return a descriptive string if the router is from the future, null otherwise
     */
    private String checkFutureRouterInfo(RouterInfo routerInfo, long now, String caps, String routerId, Hash h, boolean isUs) {
        if (routerInfo.getPublished() > now + 2*Router.CLOCK_FUDGE_FACTOR && !isUs) {
            long age = routerInfo.getPublished() - now;
            if (!_context.banlist().isBanlisted(h) && _log.shouldWarn()) {
                // The log line's own timestamp is the reference, so an absolute
                // Published date makes the reader subtract; the offset is the fact
                // that triggered the ban. Same form as the return below.
                _log.warn("Banning [" + routerId + "] for 4h -> RouterInfo published " +
                          DataHelper.formatDuration(age) + " in the future");
                String ipPort = TransportImpl.getRouterIPPort(routerInfo);
                _banLogger.logBan(h, ipPort, "RouterInfo from the future (" + new Date(routerInfo.getPublished()) + ")", 4*60*60*1000L, routerInfo);
                _context.banlist().banlistRouter(h, "RouterInfo from the future (" + new Date(routerInfo.getPublished()) + ")", null, null, 4L*60*60*1000);
            }
            return caps + " Router [" + routerId + "] -> Published " + DataHelper.formatDuration(age) + " in the future";
        }
        return null;
    }

    /**
     * <p>Checks if the given router is running a version older than the minimum allowed.
     * <p>
     * If so, it bans the router until restart.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @param h the Hash of the router
     * @return a descriptive string if the router is too old, null otherwise
     */
    private String checkRouterVersion(RouterInfo routerInfo, String caps, String routerId, Hash h) {
        if (routerInfo == null) {return null;}
        String v = routerInfo.getVersion();
        refreshConfig(_context);
        String minVersionAllowed = _cachedMinVersionAllowed;
        String tooOld;
        if (minVersionAllowed != null) {
            if (VersionComparator.comp(v, minVersionAllowed) >= 0) {return null;}
            tooOld = "Router too old (" + v + ")";
        } else {
            if (VersionComparator.comp(v, MIN_ROUTER_VERSION) >= 0) {return null;}
            tooOld = "Router too old (" + v + ")";
        }
        // Resolved only on the ban path: getRouterIPPort() takes a lock on a
        // process-wide map and walks the addresses, and validate() runs this for
        // every RouterInfo read, so paying for it on the common accept path
        // serialized all netDb reads behind one global monitor.
        String ipPort = TransportImpl.getRouterIPPort(routerInfo);
        _banLogger.logBanForever(h, ipPort, tooOld, routerInfo);
        _context.banlist().banlistRouterForever(h, tooOld);
        return caps + " Router [" + routerId + "] -> Too old (" + v + ") - banned until restart";
    }

    /**
     * <p>
     * Checks if the given router should be dropped due to being a slow tier (K, L, or M) and outdated.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param now current timestamp in milliseconds
     * @param existing number of routers currently stored on disk
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @return a descriptive string if the router should be dropped, null otherwise
     */
    private String dropSlowRouter(RouterInfo routerInfo, long now, int existing, String caps, String routerId) {
        if (routerInfo == null) {return null;}
        long uptime = _context.router().getUptime();
        boolean isUs = routerInfo.getIdentity().getHash().equals(_context.routerHash());
        String capsStr = routerInfo.getCapabilities() != null ? routerInfo.getCapabilities() : "";
        boolean isSlow = (capsStr.indexOf(Router.CAPABILITY_BW12) >= 0 ||
                          capsStr.indexOf(Router.CAPABILITY_BW32) >= 0 ||
                          capsStr.indexOf(Router.CAPABILITY_BW64) >= 0) && !isUs;

        if (uptime > 10*60*1000 && existing > 500 && isSlow && routerInfo.getPublished() < now - (ROUTER_INFO_EXPIRATION_MIN / 8)) {
            if (_log.shouldDebug()) {
                // DEBUG and collapsed per router: 7,707 rows in 53 minutes at INFO, one per
                // slow-tier RouterInfo we refuse while we hold a full NetDb. The decision is
                // a standing policy, not an event, and the drop counter is a stat.
                _log.debugThrottled("drop-slow-1h " + routerId,
                                    "Dropping RouterInfo [" + routerId +
                                    "] -> Slow bandwidth tier and published over 1h ago");
            }
            return caps + " Router [" + routerId + "] -> Slow and published over 1h ago";
        }
        if (isSlow && routerInfo.getPublished() < now - (ROUTER_INFO_EXPIRATION_MIN / 4)) {
            if (_log.shouldDebug()) {
                // DEBUG and collapsed per router, as the 1h branch above.
                _log.debugThrottled("drop-slow-2h " + routerId,
                                    "Dropping RouterInfo [" + routerId +
                                    "] -> Slow bandwidth tier and published over 2h ago");
            }
            return caps + " Router [" + routerId + "] -> Slow and published over 2h ago";
        }
        return null;
    }

    /**
     * <p>Look up a peer's RouterInfo without running the full
     * {@link #validate(RouterInfo)} ban cascade.
     * <p>{@link #lookupLocallyWithoutValidation(Hash)} returns any database
     * entry, so the entry type is checked here; {@link #lookupRouterInfoLocally(Hash)}
     * would have done that plus the validation. Callers must only use the result
     * where a validating lookup would answer the same question — presence, or a
     * predicate over the peer's own immutable RouterInfo fields.
     *
     * @param key the peer hash
     * @return the RouterInfo, or null if this peer is not held as a RouterInfo
     * @since 0.9.71+
     */
    RouterInfo lookupRIUnvalidated(Hash key) {
        DatabaseEntry ds = lookupLocallyWithoutValidation(key);
        if (ds != null && ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)
            return (RouterInfo) ds;
        return null;
    }

    /**
     * <p>
     * Checks if the router has no valid addresses or introducers and has been published too long ago.
     * <p>Only applies once the router is past the 54 minute "introduced" window
     * and while still inside the startup grace period ({@code dontFail}) is
     * skipped, so a fresh router is never dropped on this check.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @param isUs true if the router is the local router
     * @param dontFail whether to skip failure checks
     * @return a descriptive string if the router should be dropped, null otherwise
     */
    private String checkAddressesAndIntroducers(RouterInfo routerInfo, String caps, String routerId, boolean isUs, boolean dontFail) {
        if (routerInfo == null) {return null;}
        if (!dontFail && !routerInfo.isCurrent(ROUTER_INFO_EXPIRATION_INTRODUCED) && !isUs) {
            if (routerInfo.getAddresses().isEmpty()) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping RouterInfo [" + routerId + "] -> No addresses and published over 54m ago");
                }
                return caps + " Router [" + routerId + "] -> No addresses and published over 54m ago";
            }
            boolean unreachable = routerInfo.getCapabilities().indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
            if (unreachable || routerInfo.getAddresses().isEmpty()) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping RouterInfo [" + routerId + "] -> Unreachable and published over 54m ago");
                }
                return caps + " Router [" + routerId + "] -> Unreachable and published over 54m ago";
            }
            for (RouterAddress ra : routerInfo.getAddresses()) {
                if (ra.getOption("itag0") != null) {
                    if (_log.shouldInfo()) {
                        _log.info("Dropping RouterInfo [" + routerId + "] -> SSU Introducers and published over 54m ago");
                    }
                    return caps + " Router [" + routerId + "] -> SSU Introducers and published over 54m ago";
                }
            }
        }
        return null;
    }

    /**
     * <p>Checks if the router has expired based on configured expiration time.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param upLongEnough true if the local router has been up long enough
     * @param adjustedExpiration the computed expiration time in milliseconds
     * @param now current timestamp in milliseconds
     * @param caps the capabilities string of the router
     * @param routerId the short ID of the router
     * @param isUs true if the router is the local router
     * @return a descriptive string if the router should be dropped, null otherwise
     */
    private String checkExpirationBasedDrop(RouterInfo routerInfo, boolean upLongEnough, long adjustedExpiration, long now, String caps, String routerId, boolean isUs) {
        if (routerInfo == null) {return null;}
        String expireRI = _context.getProperty("router.expireRouterInfo");
        if (expireRI != null && !isUs) {
            try {
                long expireRI_ms = Long.parseLong(expireRI)*60*60*1000L;
                if (upLongEnough && routerInfo.getPublished() < now - expireRI_ms) {
                    long age = now - routerInfo.getPublished();
                    return caps + " Router [" + routerId + "] -> Published " + DataHelper.formatDuration(age) + " ago";
                }
            } catch (NumberFormatException ignored) { /* ignored */ }
        } else {
            if (upLongEnough && routerInfo.getPublished() < now - adjustedExpiration && !isUs) {
                long age = now - routerInfo.getPublished();
                return caps + " Router [" + routerId + "] -> Published " + DataHelper.formatDuration(age) + " ago";
            }
        }
        return null;
    }

    /**
     * <p>Why the router's short expiration is disqualifying, or null. Once a
     * RouterInfo is older than {@link #ROUTER_INFO_EXPIRATION_SHORT}, an
     * SSU-only peer with no introducers, or one unreachable on every
     * transport, is dropped.
     *
     * @param routerInfo router to check, null returns null
     * @param caps capability string, used only to build the reason text
     * @param routerId truncated base64 hash, used only in the reason text
     * @param isUs true to exempt our own RouterInfo from being dropped
     * @return reason to drop the entry, or null to keep it
     */
    private String checkShortExpiration(RouterInfo routerInfo, String caps, String routerId, boolean isUs) {
        if (routerInfo == null) {return null;}
        if (!routerInfo.isCurrent(ROUTER_INFO_EXPIRATION_SHORT)) {
            for (RouterAddress ra : routerInfo.getAddresses()) {
                if (routerInfo.getTargetAddresses("NTCP", "NTCP2").isEmpty() && ra.getOption("itag0") == null && !isUs) {
                    return caps + " Router [" + routerId +
                           "]\n* SSU only without Introducers * Published over 15m ago";
                } else {
                    boolean isUnreachable = routerInfo.getCapabilities().indexOf(Router.CAPABILITY_REACHABLE) < 0;
                    if (isUnreachable && !isUs) {
                        return caps + " Router [" + routerId +
                               "]\n* Unreachable on any transport * Published over 15m ago";
                    }
                }
            }
        }
        return null;
    }

    /**
     * <p>Whether an otherwise-acceptable RouterInfo has aged past
     * {@link #computeAdjustedExpiration(int)} and should now be dropped.
     * <p>This is the last-resort stale-entry policy, applied after the address,
     * introducer, expiration-property, and short-expiration checks. It only
     * runs once the local router has been up long enough
     * ({@link #isUptimeLongEnough(long)}) and never for the local router, and it
     * is suppressed while fewer than
     * {@link #MIN_REMAINING_ROUTERS} routers are stored on disk, so a thinning network does not
     * drop down to nothing. Capabilities are not consulted here;
     * {@link #checkAddressesAndIntroducers} is the check for missing transports.
     *
     * @param routerInfo the RouterInfo to evaluate
     * @param upLongEnough true if the local router has been up long enough
     * @param existing the number of routers currently stored on disk
     * @param routerId the short ID of the router
     * @param isUs true if the router is the local router
     * @return a descriptive string if the router should be dropped, null otherwise
     */
    private String checkStaleRouterInfo(RouterInfo routerInfo, boolean upLongEnough, int existing, String routerId, boolean isUs) {
        if (routerInfo == null) {return null;}
        if (upLongEnough && !isUs && !routerInfo.isCurrent(computeAdjustedExpiration(existing))) {
            long age = _context.clock().now() - routerInfo.getPublished();
            if (existing >= MIN_REMAINING_ROUTERS) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping RouterInfo [" + routerId + "] -> Published " + DataHelper.formatDuration(age) + " ago");
                }
                return "Published " + DataHelper.formatDuration(age) + " ago";
            }
            if (_log.shouldWarn()) {
                _log.warn("Even though RouterInfo [" + routerId + "] is STALE, we have only " + existing + " peers left - not dropping");
            }
        }
        return null;
    }

    /**
     * <p>Store the routerInfo.
     * <p>
     * If the store fails due to unsupported crypto, it will banlist
     * the router hash until restart and then throw UnsupportedCrytpoException.
     *
     * @param key the hash key
     * @param routerInfo the router info to store
     * @return previous entry or null
     * @throws IllegalArgumentException if the routerInfo is not valid
     * @throws UnsupportedCryptoException if that's why it failed.
     */
    @Override
    public RouterInfo store(Hash key, RouterInfo routerInfo) throws IllegalArgumentException {
        return store(key, routerInfo, true);
    }

    /**
     * <p>Store the routerInfo.
     * <p>
     * If the store fails due to unsupported crypto, it will banlist
     * the router hash until restart and then throw UnsupportedCrytpoException.
     *
     * @param key the hash key
     * @param routerInfo the router info to store
     * @param persist whether to persist to disk
     * @return previous entry or null
     * @throws IllegalArgumentException if the routerInfo is not valid
     * @throws UnsupportedCryptoException if that's why it failed.
     */
    RouterInfo store(Hash key, RouterInfo routerInfo, boolean persist) throws IllegalArgumentException {
        return store(key, routerInfo, persist, null);
    }

    /**
     * <p>Store the routerInfo, naming the router that delivered it on the refusal row.
     * <p>The same single-row rule as the LeaseSet store: the refusal is decided here, and
     * only the caller knows who pushed the copy at us. Measured live on 2026-12-16, a
     * floodfill refused 41,533 RouterInfo stores over 5,699 routers in one ring, and the
     * row could not say whether the router published its own stale copy or a neighbour
     * flooded one at us.
     *
     * @param key the hash key
     * @param routerInfo the router info to store
     * @param persist whether to persist to disk
     * @param senderLabel the words naming the deliverer, from
     *                    {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel}, or null to
     *                    leave the sender off the row
     * @return previous entry or null
     * @throws IllegalArgumentException if the routerInfo is not valid
     * @throws UnsupportedCryptoException if that's why it failed.
     * @since 0.9.72+
     */
    RouterInfo store(Hash key, RouterInfo routerInfo, boolean persist, String senderLabel)
                                                                                          throws IllegalArgumentException {
        if (!_initialized || key == null || routerInfo == null) {return null;}
        if (isClientDb()) {throw new IllegalArgumentException("RouterInfo store to client DB");}

        RouterInfo rv;
        try {
            rv = (RouterInfo)_ds.get(key, persist);
            if (rv != null && rv.getPublished() >= routerInfo.getPublished()) {
                if (_log.shouldDebug()) {
                    // Throttled for the whole family, not per router: an RI is pushed
                    // by every floodfill in the key's candidate set, so one publish is
                    // refused once per edge - 217,544 rows in a 264-minute ring, over
                    // 14,239 distinct routers, an average of 15 refusals per router
                    // spread wider than the suppressor's 60s window. A per-key key
                    // collapsed 1.2x and cost a map entry per router; one key per
                    // family collapses to a row a minute and the count rides on it.
                    _log.debugThrottled("ri-store-dup",
                                        duplicateRouterInfoRow(key, rv, routerInfo, _context.clock().now(),
                                                               senderLabel));
                }
                return rv; // quick check without calling validate()
            }
        } catch (ClassCastException cce) {
            throw new IllegalArgumentException("Attempt to replace LeaseSet with " + routerInfo);
        }

        // spoof / hash collision detection
        // todo allow non-exp to overwrite exp
        if (rv != null && !routerInfo.getIdentity().equals(rv.getIdentity())) {
            throw new IllegalArgumentException("RouterInfo Hash collision");
        }

        String err = validate(key, routerInfo);
        if (err != null) {
            // Two different findings come out of validate(), and a caller that
            // decides whether to blame the peer has to tell them apart. The four
            // reasons named in isWireFault() are defects in the entry the peer
            // sent us; every other reason is this router's own policy about an
            // entry that verified cleanly, and the peer that sent it broke no
            // rule. Say which one it was, by type, instead of leaving the caller
            // to match the wording.
            if (isWireFault(err)) {
                throw new IllegalArgumentException("Invalid NetDbStore attempt - " + err);
            }
            throw new RouterInfoPolicyException("Invalid NetDbStore attempt - " + err);
        }
        if (shouldBanlistByCapability(routerInfo)) {
            handleCustomCapabilityBan(routerInfo, key, null);
            return null;
        }
        if (shouldBanlistIntroducers(routerInfo)) {
            handleIntroducerBan(routerInfo, key, null);
            return null;
        }
        _context.peerManager().setCapabilities(key, routerInfo.getCapabilities());
        _ds.put(key, routerInfo, persist);
        if (rv == null) {addContact(key, routerInfo);}
        return rv;
    }

    /**
     * <p>Does this rejection reason describe a defect in the RouterInfo itself,
     * rather than a decision this router's policy made about an entry that
     * verified cleanly?
     * <p>
     * These are the complete set of reasons {@link #validate(Hash, RouterInfo)}
     * raises about the entry as sent: the key does not match the identity it
     * carries, the signature does not verify, the network ID is not ours, or a
     * family signature is bad. Everything {@code validate()} can return after
     * them comes from {@link #validate(RouterInfo)} and is local policy - the
     * peer is banlisted, its capability mix is one we ban, it is stale, slow,
     * unreachable, published in the future, below the version floor or in a
     * blocked country.
     * <p>
     * Kept here, beside the code that writes the strings, so a caller classifies
     * by type at one remove instead of matching wording in its own package.
     * A reason added to {@code validate()} reads as policy, which is the
     * direction that cannot get an innocent peer banned.
     * <p>
     * Pure decision - no state, safe for unit tests.
     *
     * @param reason the reason {@code validate()} returned, non-null
     * @return true if the peer's own RouterInfo is what is wrong with it
     * @since 0.9.72+
     */
    static boolean isWireFault(String reason) {
        return "Key does not match routerInfo.identity".equals(reason) ||
               "Invalid RouterInfo signature".equals(reason) ||
               "Not in our network".equals(reason) ||
               reason.startsWith("BAD Family ");
    }

    /**
     * <p>Whether a store or lookup rejection is one of the stale-RouterInfo drops -
     * the entry is older than the policy window, so refusing it is local policy and
     * not a packet the peer sent wrong.
     * <p>The store and search callers ask so such an entry stays out of the peer's
     * bad-reply count: the facade already wrote the one row naming the sender and the
     * deciding date, and a second row plus a second penalty reports the same event
     * twice - 4,630 of those second rows in 64 minutes on a live router.
     * <p>Matched on the publish-date clause every one of these reasons carries, in
     * either case, so re-wording the first half of a reason cannot quietly move a
     * stale entry into the blame-the-peer branch.
     *
     * @param reason the reason {@code validate()} returned, null returns false
     * @return true if the entry was refused for being stale
     * @since 0.9.72+
     */
    static boolean isStaleRouterInfo(String reason) {
        return reason != null &&
               reason.toLowerCase(Locale.ROOT).contains("published over");
    }

    /**
     * <p>Strip the "Invalid NetDbStore attempt" wrapper from a store rejection
     * message, keeping the capability flags and the Router [id] the console
     * renders as a link.
     *
     * @param message the rejection message, may be null
     * @return the bare rejection detail, for log output
     * @since 0.9.71+
     */
    public static String stripStoreWrapper(String message) {
        if (message == null)
            return "Unknown";
        String prefix = "Invalid NetDbStore attempt - ";
        if (message.startsWith(prefix))
            return message.substring(prefix.length());
        String prefix2 = "Invalid NetDbStore attempt -> ";
        if (message.startsWith(prefix2))
            return message.substring(prefix2.length());
        return message;
    }

    /**
     * <p>The bracketed tag for a NetDb entry's key, in the form the console log viewer
     * links.
     * <p>A router info hash and a destination hash are different objects to the linkifier:
     * it parses a 6-character base64 tag as a router and an 8-character base32 tag as a
     * lease set, so a RouterInfo key rendered in the lease-set form links to an entry that
     * does not exist, and the row looks like it names something when it links to nothing.
     * Rows that hold an entry in hand must choose by the entry's type rather than defaulting
     * to one form - the flood row did exactly that and named every entry, router infos
     * included, in the lease-set form.
     *
     * @param key the entry's key, null when the message carried none
     * @param isRouterInfo whether the entry is a RouterInfo rather than a LeaseSet
     * @return the tag without brackets, never null
     * @since 0.9.72+
     */
    static String entryTag(Hash key, boolean isRouterInfo) {
        if (key == null) {return "unknown";}
        return isRouterInfo ? key.toShortBase64() : key.toShortBase32();
    }

    /**
     * <p>The bracketed tag for an entry's key, choosing the form from the entry itself.
     * See {@link #entryTag(Hash, boolean)} for why the form matters.
     *
     * @param key the entry's key, null when the message carried none
     * @param entry the entry the key was written under, null when it was not parsed
     * @return the tag without brackets, never null
     * @since 0.9.72+
     */
    static String entryTag(Hash key, DatabaseEntry entry) {
        return entryTag(key, entry instanceof RouterInfo);
    }

    /**
     * <p>Insert a newly-stored peer into the routing buckets, gated on two
     * local-only checks (no wire-format change):
     * <ol>
     * <li>verify-before-add — a peer merely named in someone else's
     * DatabaseSearchReply has never answered us, so it waits in
     * {@link #_unverifiedPeers} until direct-contact evidence arrives
     * (a reply, a successful send, or an established session). This is the
     * main dead-peer contamination vector for the routing table.</li>
     * <li>IP diversity — cap how many entries of one IP group, a /16 for
     * IPv4 or a /48 for IPv6, one bucket and the whole table will hold, so a
     * single entity cannot eclipse our routing table.</li>
     * </ol>
     *
     * @param key the peer hash
     * @param routerInfo the peer's RouterInfo (for its addresses)
     * @since 0.9.71+
     */
    private void addContact(Hash key, RouterInfo routerInfo) {
        if (key.equals(_context.routerHash())) {return;}
        if (!hasDirectContact(key)) {
            queueUnverified(key);
            return;
        }
        if (!ipDiversityAllows(key, routerInfo)) {
            if (_log.shouldDebug()) {
                _log.debug("Not adding Router [" + key.toShortBase64() +
                           "] to bucket -> IP group limit reached");
            }
            return;
        }
        _kb.add(key);
    }

    /**
     * <p>Policy entry point for peers learned from search replies, where no
     * RouterInfo is in hand yet: direct-contact gate only. The diversity
     * check runs when the RI lands via {@link #store}. Rejected peers are queued
     * and probed/promoted by the ProbeStalePeerJob cycle.
     *
     * @param key the peer hash
     * @return true if the peer was inserted into its bucket now
     * @since 0.9.71+
     */
    boolean addContact(Hash key) {
        if (_kb == null || key.equals(_context.routerHash())) {return false;}
        if (!hasDirectContact(key)) {
            queueUnverified(key);
            return false;
        }
        return _kb.add(key);
    }

    /**
     * <p>Queue a peer for later bucket promotion once it proves itself,
     * sweeping expired entries when the queue is full.
     *
     * @param key peer hash to hold pending direct-contact evidence
     */
    private void queueUnverified(Hash key) {
        long now = _context.clock().now();
        if (_unverifiedPeers.size() >= UNVERIFIED_MAX) {
            _unverifiedPeers.entrySet().removeIf(e -> e.getValue().longValue() < now - UNVERIFIED_MAX_AGE);
            if (_unverifiedPeers.size() >= UNVERIFIED_MAX) {return;}
        }
        _unverifiedPeers.put(key, Long.valueOf(now));
    }

    /**
     * <p>Have we ever heard from this peer directly, as opposed to merely being
     * told about it? An established session or a profile with a received
     * message or successful send counts.
     *
     * @param peer the peer hash, non-null
     * @return true if the peer has answered us at some point
     * @since 0.9.71+
     */
    boolean hasDirectContact(Hash peer) {
        if (_context.commSystem().isEstablished(peer)) {return true;}
        return hasDirectContact(_context.profileOrganizer().getProfileNonblocking(peer));
    }

    /**
     * <p>Direct-contact test on profile evidence only: heard-from or
     * successful-send, never merely heard-about, which only means someone
     * mentioned them. Null-safe.
     *
     * @param prof the peer's profile or null
     * @return true if the profile shows direct contact
     * @since 0.9.71+
     */
    static boolean hasDirectContact(PeerProfile prof) {
        return prof != null && (prof.getLastHeardFrom() > 0 || prof.getLastSendSuccessful() > 0);
    }

    /**
     * <p>Move pending peers that have earned direct-contact evidence into the
     * routing buckets, and drop those that waited too long. Called by
     * {@link ProbeStalePeerJob} each cycle, which also probes the pending
     * peers so live ones earn evidence quickly.
     *
     * @return number promoted into buckets
     * @since 0.9.71+
     */
    int promoteUnverifiedPeers() {
        if (_kb == null || isClientDb() || _unverifiedPeers.isEmpty()) {return 0;}
        long now = _context.clock().now();
        int promoted = 0;
        // CHM entrySet is weakly consistent — safe to iterate and remove
        for (Map.Entry<Hash, Long> e : _unverifiedPeers.entrySet()) {
            Hash peer = e.getKey();
            if (e.getValue().longValue() < now - UNVERIFIED_MAX_AGE) {
                _unverifiedPeers.remove(peer);
                continue;
            }
            if (!hasDirectContact(peer)) {continue;}
            DatabaseEntry de = lookupLocallyWithoutValidation(peer);
            _unverifiedPeers.remove(peer);
            if (de instanceof RouterInfo && ipDiversityAllows(peer, (RouterInfo) de)) {
                if (_kb.add(peer)) {promoted++;}
            }
        }
        if (promoted > 0 && _log.shouldInfo()) {
            _log.info("Promoted " + promoted + " verified peer(s) into routing buckets");
        }
        return promoted;
    }

    /**
     * <p>The pending-verification queue size, for tests and the debug console.
     *
     * @return zero or more
     * @since 0.9.71+
     */
    int getUnverifiedPeerCount() {return _unverifiedPeers.size();}

    /**
     * <p>Snapshot of the pending-verification queue, for the probe cycle to
     * target. The queue itself stays internal.
     *
     * @return non-null copy of the pending peer hashes
     * @since 0.9.71+
     */
    Set<Hash> getUnverifiedPeersSnapshot() {
        return new HashSet<>(_unverifiedPeers.keySet());
    }

    /**
     * <p>Would adding this peer to its bucket exceed the per-bucket or global
     * IP-group caps? Peers with no literal-IP address are unconstrained.
     *
     * @param key the peer hash
     * @param routerInfo the peer's RouterInfo
     * @return true if the diversity policy allows the add
     * @since 0.9.71+
     */
    boolean ipDiversityAllows(Hash key, RouterInfo routerInfo) {
        Set<Long> groups = ipGroups(routerInfo);
        if (groups.isEmpty()) {return true;}
        // per-bucket cap
        int bucketCount = 0;
        for (Hash h : _kb.getBucketEntries(key)) {
            if (sharesIPGroup(groups, h)) {
                if (++bucketCount >= IP_GROUP_BUCKET_LIMIT) {return false;}
            }
        }
        // global cap, cheap first pass over the bucket set
        int globalCount = 0;
        for (Hash h : _kb.getAll()) {
            if (sharesIPGroup(groups, h)) {
                if (++globalCount >= IP_GROUP_GLOBAL_LIMIT) {return false;}
            }
        }
        return true;
    }

    /**
     * <p>Does this bucket entry share an IP group with any of the given groups?
     *
     * @param groups IP group keys to test against
     * @param peer bucket entry whose RouterInfo supplies the groups
     * @return true if the entry is a known RouterInfo matching one of them
     */
    private boolean sharesIPGroup(Set<Long> groups, Hash peer) {
        DatabaseEntry de = lookupLocallyWithoutValidation(peer);
        if (!(de instanceof RouterInfo)) {return false;}
        for (Long g : ipGroups((RouterInfo) de)) {
            if (groups.contains(g)) {return true;}
        }
        return false;
    }

    /**
     * <p>The distinct IP groups of a router's literal-IP addresses.
     * Package private for testing.
     *
     * @param ri router whose literal-IP addresses are grouped
     * @return non-null set of group keys, empty if no literal IPs
     */
    static Set<Long> ipGroups(RouterInfo ri) {
        Set<Long> rv = new HashSet<>(4);
        for (RouterAddress ra : ri.getAddresses()) {
            Long g = ipGroup(ra.getIP());
            if (g != null) {rv.add(g);}
        }
        return rv;
    }

    /**
     * <p>IP group key: /16 for IPv4, /48 for IPv6, packed into a long with a
     * family marker bit so the two families never collide. Hostnames
     * (getIP() null) have no group.
     *
     * @param ip 4- or 16-byte address, or null
     * @return the group key, or null if not a literal IP
     */
    static Long ipGroup(byte[] ip) {
        if (ip == null) {return null;}
        if (ip.length == 4) {
            // v4 marker bit at 17, then the top two octets
            return Long.valueOf(0x1_0000L | ((ip[0] & 0xffL) << 8) | (ip[1] & 0xffL));
        }
        if (ip.length == 16) {
            long v = 0;
            for (int i = 0; i < 6; i++) {v = (v << 8) | (ip[i] & 0xffL);}
            return Long.valueOf(v);
        }
        return null;
    }

    /**
     * <p>If the validate fails, call this
     * to determine if it was because of unsupported crypto.
     * <p>
     * If so, this will banlist-forever the router hash or permanently negative cache the dest hash,
     * and then throw the exception. Otherwise it does nothing.
     *
     * @param h hash the failed store was attempted under
     * @param entry the entry that failed validation, RouterInfo or LeaseSet
     * @throws UnsupportedCryptoException if that's why it failed.
     */
    private void processStoreFailure(Hash h, DatabaseEntry entry) throws UnsupportedCryptoException {
        if (h != null && entry.getHash().equals(h)) {
            int etype = entry.getType();
            if (DatabaseEntry.isLeaseSet(etype)) {
                checkLeaseSetSigType(h, (LeaseSet) entry);
            } else if (etype == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                checkRouterInfoSigType(h, (RouterInfo) entry);
            }
        }
        if (_log.shouldWarn()) {
            _log.warn("RouterInfo verification failure (unknown cause) [" + h.toShortBase64() + ']');
        }
    }

    /**
     * <p>Reject LeaseSets with unsupported signature types; negative-cache the
     * destination permanently.
     *
     * @param h destination hash the store was attempted under, log-only
     * @param ls LeaseSet whose key certificate names the signature type
     * @throws UnsupportedCryptoException if the sig type is unavailable or RSA
     */
    private void checkLeaseSetSigType(Hash h, LeaseSet ls) throws UnsupportedCryptoException {
        Destination d = ls.getDestination();
        // will be null for encrypted LS
        if (d != null) {
            Certificate c = d.getCertificate();
            if (c.getCertificateType() == Certificate.CERTIFICATE_TYPE_KEY) {
                try {
                    KeyCertificate kc = c.toKeyCertificate();
                    SigType type = kc.getSigType();
                    if (type == null || !type.isAvailable() || type.getBaseAlgorithm() == SigAlgo.RSA) {
                        failPermanently(d);
                        String stype = sigTypeDescription(kc, type);
                        if (_log.shouldWarn()) {
                            _log.warn("Unsupported Signature type " + stype + " for destination " + h);
                        }
                        throw new UnsupportedCryptoException("Sig type " + stype);
                    }
                } catch (DataFormatException dfe) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Reject RouterInfos with unsupported signature types; ban until restart.
     *
     * @param h router hash the permanent ban is written against
     * @param ri RouterInfo that failed signature validation
     * @throws UnsupportedCryptoException if the sig type is unavailable
     */
    private void checkRouterInfoSigType(Hash h, RouterInfo ri) throws UnsupportedCryptoException {
        RouterIdentity id = ri.getIdentity();
        Certificate c = id.getCertificate();
        if (c.getCertificateType() == Certificate.CERTIFICATE_TYPE_KEY) {
            try {
                KeyCertificate kc = c.toKeyCertificate();
                SigType type = kc.getSigType();
                if (type == null || !type.isAvailable()) {
                    String stype = sigTypeDescription(kc, type);
                    String ipPort = TransportImpl.getRouterIPPort(ri);
                    _banLogger.logBanForever(h, ipPort, "Unsupported Signature type " + stype, ri);
                    _context.banlist().banlistRouterForever(h, "" + "Unsupported Signature type " + stype);
                    if (_log.shouldWarn()) {
                        _log.warn("Unsupported Signature type " + stype + " for [" +
                                  h.toShortBase64() + "] - banned until restart");
                    }
                    throw new UnsupportedCryptoException("Sig type " + stype);
                }
            } catch (DataFormatException dfe) { /* ignored */ }
        }
    }

    /**
     * <p>Human-readable signature type for log messages.
     *
     * @param kc key certificate whose sig type code is the fallback text
     * @param type resolved signature type, null when it is not recognized
     * @return the sig type name, or the raw type code when unnamed
     */
    private static String sigTypeDescription(KeyCertificate kc, SigType type) {
        return (type != null) ? type.toString() : Integer.toString(kc.getSigTypeCode());
    }

    /** <p>Final remove for a leaseset.  For a router info, will look up in the network before dropping. */
    @Override
    public void fail(Hash dbEntry) {
        if (!_initialized) {return;}
        DatabaseEntry o = _ds.get(dbEntry);
        if (o == null) {
            if (_kb != null) {_kb.remove(dbEntry);} // if we don't know the key, let's make sure it isn't a now-dead peer
            _unverifiedPeers.remove(dbEntry);
            _context.peerManager().removeCapabilities(dbEntry);
            return;
        }

        if (o.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            lookupBeforeDropping(dbEntry, (RouterInfo) o);
            return;
        }

        /*
         * We always drop failed leaseSets (timed out), regardless of how many routers we have.
         * This is called on a lease if it has expired *or* its tunnels are failing and we want
          * to see if there are any updates.
         */
        // Counted, not logged one by one. A loaded floodfill dropped 6,144
        // LeaseSets in 56 minutes on 2026-12-07, about 110 a minute, and almost
        // all of them are ordinary expiry from ExpireLeasesJob - whose own batch
        // row says how many it dropped. The cause printed here used to be "Lookup
        // / tunnel failure", which is only one of the two paths that reach this
        // method. The RouterInfo half of the same drop is DEBUG plus a counter
        // ({@code netDb.dropAfterLookupFailed}) for exactly this reason.
        _context.statManager().addRateData(STAT_LEASESET_DROPPED, 1);
        if (_log.shouldDebug()) {
            _log.debug("Dropping LeaseSet [" + dbEntry.toShortBase32() +
                       "] -> Its leases expired or a lookup failed");
        }

        int oldCount = knownLeaseSetsCount.updateAndGet(v -> Math.max(0, v - 1));
        if (oldCount == 0 && _log.shouldWarn()) {
            // knownLeaseSetsCount is how many LeaseSets we store; reaching the
            // drop of one with the counter already at zero means it under-counts
            // the store, and the clamp leaves it at zero rather than going negative.
            _log.warn("Dropping LeaseSet [" + dbEntry.toShortBase32() +
                      "] with the stored-LeaseSet count already at 0 -> Leaving it at zero");
        }

        if (!isClientDb()) {_ds.remove(dbEntry, false);}
        /* If this happens, it's because we're a TransientDataStore instead,
         * so just call remove without the persist option.
         */
        else {_ds.remove(dbEntry);}
    }

    /**
     * <p>Don't use directly - see F.N.D.F. override.
     *
     * @param peer the router hash to drop after the lookup failure
     * @param info the router info
     */
    protected void lookupBeforeDropping(Hash peer, RouterInfo info) {dropAfterLookupFailed(peer, DROP_LOOKUP_FAILED);} // bah, humbug.

    /**
     * <p>Final remove for a router info.  Do NOT use for leasesets.
     * <p>
     * Returns nothing.  Two callers used to re-run the whole removal when the
     * old boolean return said the drop had not been logged, so at the default
     * log level every one of these drops took the peer out of the routing
     * tables, the negative cache and the data store twice, chasing a line that
     * was never going to appear.  The count is a stat now and the line is
     * DEBUG, so nothing is left to branch on.
     * <p>
     * {@code reason} is what the caller knows and the removal does not: this one
     * method serves the lookup failure, the ban-list skip and the expiry trim, and
     * the row used to say "Lookup failure" for all three. Measured over 264 minutes
     * on a live floodfill, 44,663 rows at 170 a minute named one router each and
     * matched {@code netDb.dropAfterLookupFailed} one for one, so the row is now one
     * tally per {@link #DROP_ROW_INTERVAL_MS} and the LeaseSet half of the same
     * removal already works that way.
     *
     * @param peer the peer hash
     * @param reason why it is being dropped, one of the {@code DROP_*} names
     */
    void dropAfterLookupFailed(Hash peer, String reason) {
        if (isClientDb()) {return;}
        _context.peerManager().removeCapabilities(peer);
        _negativeCache.cache(peer);
        _kb.remove(peer);
        _unverifiedPeers.remove(peer);
        _ds.remove(peer);
        _context.statManager().addRateData("netDb.dropAfterLookupFailed", 1);
        if (_log.shouldDebug()) {
            tallyRouterDrop(reason, _context.clock().now());
        }
    }

    /** <p>Why a RouterInfo was dropped - the network had nothing newer than what we hold. */
    static final String DROP_LOOKUP_FAILED = "Lookup failed";

    /** <p>Why a RouterInfo was dropped - it is banlisted, so no lookup was tried. */
    static final String DROP_BANLISTED = "Banlisted";

    /** <p>Why a RouterInfo was dropped - a low-capacity peer marked unreachable, so no lookup was tried. */
    static final String DROP_UNREACHABLE = "Unreachable and low capacity";

    /** <p>Why a RouterInfo was dropped - expiry, a space trim, or an entry that failed validation. */
    static final String DROP_EXPIRED = "Expired or trimmed";

    /** <p>How long between RouterInfo-drop rows, however many routers were dropped in it. */
    static final long DROP_ROW_INTERVAL_MS = 60 * 1000;

    /** <p>The longest a RouterInfo-drop row may render before the tally wraps onto another line. */
    static final int DROP_ROW_LINE_MAX = 90;

    /**
     * <p>Drops counted since the last drop row was written, under each {@code DROP_*}
     * reason. Bounded at three keys, written by the drop path and drained by the row.
     */
    private final ConcurrentMap<String, AtomicLong> _routerDrops = new ConcurrentHashMap<>();

    /** <p>When the last RouterInfo-drop row was written, in ms since the epoch. */
    private final AtomicLong _dropRowWritten = new AtomicLong();

    /**
     * <p>Counts one drop and writes the tally row once the interval has passed. The
     * interval is claimed with a compare-and-set so concurrent drops write one row,
     * not one each; a drop that lands between the claim and the drain is counted
     * into the next row rather than lost or double-counted.
     *
     * @param reason the {@code DROP_*} name the caller dropped under
     * @param now the current time, in ms since the epoch
     */
    private void tallyRouterDrop(String reason, long now) {
        _routerDrops.computeIfAbsent(reason, k -> new AtomicLong()).incrementAndGet();
        long last = _dropRowWritten.get();
        if (!dropRowDue(now, last, DROP_ROW_INTERVAL_MS) || !_dropRowWritten.compareAndSet(last, now)) {
            return;
        }
        Map<String, Long> counts = new TreeMap<>();
        for (Map.Entry<String, AtomicLong> e : _routerDrops.entrySet()) {
            long n = e.getValue().getAndSet(0);
            if (n > 0) {counts.put(e.getKey(), n);}
        }
        if (!counts.isEmpty() && _log.shouldDebug())
            _log.debug(routerDropRow(counts));
    }

    /**
     * <p>Whether a drop row is due: the first one is always due, and after that one
     * per {@code intervalMs}.
     *
     * @param now the current time, in ms since the epoch
     * @param last when the last row was written, 0 if none has been
     * @param intervalMs the spacing between rows
     * @return true if a row should be written now
     */
    static boolean dropRowDue(long now, long last, long intervalMs) {
        return last == 0 || now - last > intervalMs;
    }

    /**
     * <p>The one row a run of RouterInfo drops writes: the reasons at the same level,
     * each with how many drops it accounts for, wrapped onto a continuation line when
     * the tally will not fit on one. No router hash is named - over 264 minutes the
     * per-drop rows named 44,663 of them and none was acted on, while the count that
     * mattered was only visible by adding the rows up.
     *
     * @param counts drops per reason, in the order they are to be written, non-empty
     * @return the row, no rendered line longer than {@link #DROP_ROW_LINE_MAX}
     */
    static String routerDropRow(Map<String, Long> counts) {
        StringBuilder buf = new StringBuilder(128);
        buf.append("Dropping RouterInfos -> ");
        int line = buf.length();
        boolean first = true;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            String seg = e.getKey() + ": " + e.getValue();
            if (!first) {
                if (line + seg.length() + 3 > DROP_ROW_LINE_MAX) {
                    buf.append("\n* ");
                    line = 2;
                } else {
                    buf.append(" * ");
                    line += 3;
                }
            }
            buf.append(seg);
            line += seg.length();
            first = false;
        }
        return buf.toString();
    }

    @Override
    public void unpublish(LeaseSet localLeaseSet) {
        if (!_initialized) return;
        Hash h = localLeaseSet.getHash();
        DatabaseEntry data = _ds.remove(h);

        if (data == null) {
            int old = knownLeaseSetsCount.updateAndGet(v -> Math.max(0, v - 1));
            if (old == 0 && _log.shouldWarn()) {
                // The store never held this local LeaseSet, so there is nothing to
                // decrement and the count stays at zero. One line, not two: the
                // second warn here fired on the same condition as the first.
                _log.warn("Unpublishing a local LeaseSet we never stored [" +
                          h.toShortBase32() + "] -> Keeping the LeaseSet count at zero");
            }
        } else {
            if (_log.shouldInfo()) {
                _log.info("Unpublishing LOCAL LeaseSet [" + h.toShortBase32() + "]");
            }
        }
    }

    /**
     * <p>Begin a kademlia-style iterative search for the key, which can take up
     * to timeoutMs and will fire the appropriate jobs on success or timeout
     * (or if the search completes without any match).
     * <p>
     * Abstract because only a concrete facade knows how to reach floodfills;
     * {@link FloodfillNetworkDatabaseFacade} implements this with
     * IterativeSearchJob. Data-plane callers such as {@link #lookupRouterInfo}
     * route transit traffic through here, so there is deliberately no base
     * fallback: a facade that cannot search must say so at compile time.
     *
     * @param key the hash to search for
     * @param onFindJob job on find
     * @param onFailedLookupJob job on failure
     * @param timeoutMs timeout in ms
     * @param isLease whether searching for lease
     * @return implementation-defined; results are delivered via the callbacks
     */
    abstract SearchJob search(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, boolean isLease);

    /**
     * <p>Search using the client's tunnels; see
     * {@link #search(Hash, Job, Job, long, boolean)}.
     *
     * @param key the hash to search for
     * @param onFindJob job on find
     * @param onFailedLookupJob job on failure
     * @param timeoutMs timeout in ms
     * @param isLease whether searching for lease
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @return implementation-defined; results are delivered via the callbacks
     */
    abstract SearchJob search(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, boolean isLease,
                              Hash fromLocalDest);

    @Override
    public Set<LeaseSet> getLeases() {
        if (!_initialized) {return null;}
        Set<LeaseSet> leases = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isLeaseSet()) {leases.add((LeaseSet)o);}
        }
        return leases;
    }

    /**
     * <p>LeaseSets published by this router's clients.
     *
     * @return the local LeaseSets, or null before the database is initialized
     * @since 0.9.64+
     */
    @Override
    public Set<LeaseSet> getClientLeases() {
        if (!_initialized) {return null;}
        Set<LeaseSet> leases = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isLeaseSet()) {
                boolean isLocal = !o.getReceivedAsPublished() && !o.getReceivedAsReply();
                if (isLocal) {leases.add((LeaseSet)o);}
            }
        }
        return leases;
    }

    /**
     * <p>LeaseSets published to the network.
     *
     * @return the local LeaseSets that shouldPublishLeaseSet approves, or null
     *         before the database is initialized
     * @since 0.9.64+
     */
    @Override
    public Set<LeaseSet> getPublishedLeases() {
        if (!_initialized) {return null;}
        Set<LeaseSet> leases = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isLeaseSet()) {
                Hash key = o.getHash();
                boolean isLocal = !o.getReceivedAsPublished() && !o.getReceivedAsReply();
                boolean published = _context.clientManager().shouldPublishLeaseSet(key);
                if (published && isLocal) {leases.add((LeaseSet)o);} // include i2cp/sam clients like snark etc
            }
        }
        return leases;
    }

    /**
     * <p>LeaseSets not published to the network.
     *
     * @return the local LeaseSets that shouldPublishLeaseSet rejects, or null
     *         before the database is initialized
     * @since 0.9.64+
     */
    @Override
    public Set<LeaseSet> getUnpublishedLeases() {
        if (!_initialized) {return null;}
        Set<LeaseSet> leases = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isLeaseSet()) {
                Hash key = o.getHash();
                boolean published = _context.clientManager().shouldPublishLeaseSet(key);
                boolean isLocal = !o.getReceivedAsPublished() && !o.getReceivedAsReply();
                if (!published && isLocal) {leases.add((LeaseSet)o);}
            }
        }
        return leases;
    }

    /**
     * <p>LeaseSets stored in the floodfill database.
     *
     * @return the stored LeaseSets, or null before the database is initialized
     */
    @Override
    public Set<LeaseSet> getFloodfillLeases() {
        if (!_initialized) {return null;}
        Set<LeaseSet> leases = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isLeaseSet() && !isClientDb()) {leases.add((LeaseSet)o);}
        }
        return leases;
    }

    /**
     * <p>RouterInfos stored in the database.
     *
     * @return the stored RouterInfos, empty in client mode, or null before
     *         the database is initialized
     */
    @Override
    public Set<RouterInfo> getRouters() {
        if (isClientDb()) {return Collections.emptySet();}
        if (!_initialized) {return null;}
        Set<RouterInfo> routers = new ConcurrentHashSet<>();
        for (DatabaseEntry o : getDataStore().getEntries()) {
            if (o.isRouterInfo()) {routers.add((RouterInfo)o);}
        }
        return routers;
    }

    /** <p>Smallest allowed period. */
    private static final int MIN_PER_PEER_TIMEOUT = 2500;
    /**
     * <p>We want FNDF.PUBLISH_TIMEOUT and RepublishLeaseSetJob.REPUBLISH_LEASESET_TIMEOUT
     * to be greater than MAX_PER_PEER_TIMEOUT * TIMEOUT_MULTIPLIER by a factor of at least
     * 3 or 4, to allow at least that many peers to be attempted for a store.
     */
    private static final int MAX_PER_PEER_TIMEOUT = 15*1000;
    /** <p>Multiplier for Kademlia RPC timeout calculation. */
    private static final int TIMEOUT_MULTIPLIER = 3;

    /**
     * <p>How long to wait for one peer's reply, scaled from its profile.
     *
     * @param peer the router hash whose profile sets the timeout; must not be null
     * @return the timeout in ms, 7500-45000; 45000 when there is no profile data
     */
    public int getPeerTimeout(Hash peer) {
        if (peer == null) {throw new IllegalArgumentException("Peer cannot be null");}
        PeerProfile prof = _context.profileOrganizer().getProfile(peer);
        if (prof == null) {return TIMEOUT_MULTIPLIER * MAX_PER_PEER_TIMEOUT;}
        // One read of the stat, not three: getDbResponseTime() is synchronized
        // and re-checks the lazy DB-profile expansion on every call, and the
        // one-hour rate is looked up twice in the old condition.
        RateStat stat = prof.getDbResponseTime();
        Rate rate = stat != null ? stat.getRate(RateConstants.ONE_HOUR) : null;
        double responseTime = rate != null ? rate.getAvgOrLifetimeAvg() : 0;
        if (responseTime <= 0) {responseTime = MAX_PER_PEER_TIMEOUT;}
        else if (responseTime > MAX_PER_PEER_TIMEOUT) {responseTime = MAX_PER_PEER_TIMEOUT;}
        else if (responseTime < MIN_PER_PEER_TIMEOUT) {responseTime = MIN_PER_PEER_TIMEOUT;}
        return TIMEOUT_MULTIPLIER * (int)responseTime;
    }

    /**
     * <p>See implementation in FNDF.
     *
     * @param key the DatabaseEntry hash
     * @param ds the database entry
     * @param onSuccess may be null; called on reply-based store success (not used for wide-flood-only RI path)
     * @param onFailure may be null; called when no floodfill peers are available or reply-based store fails
     * @param sendTimeout timeout in ms for the reply-based FloodfillStoreJob path
     * @param toIgnore may be null, if non-null, all attempted and skipped targets will be added as of 0.9.53;
     * passed through to FloodfillStoreJob (unused for wide-flood-only RI path)
     */
    abstract void sendStore(Hash key, DatabaseEntry ds, Job onSuccess, Job onFailure, long sendTimeout, Set<Hash> toIgnore);

    /**
     * <p>Increment in the negative lookup cache.
     *
     * @param key for Destinations or RouterIdentities
     */
    void lookupFailed(Hash key) {_negativeCache.lookupFailed(key);}

    /**
     * <p>Pure-timeout search failure (no peer replied).
     * Higher negative-cache threshold than {@link #lookupFailed(Hash)}.
     *
     * @param key the key that timed out
     * @since 0.9.71+
     */
    void lookupTimeout(Hash key) {_negativeCache.lookupTimeout(key);}

    /**
     * <p>Open or extend the failing-search run for a destination whose LeaseSet
     * search just failed, so the run's length can be reported when the LeaseSet
     * finally arrives - see {@link #noteFailingRun}.
     *
     * @param key the destination the search failed for
     */
    void noteLeaseSetSearchFailed(Hash key) {
        noteFailingRun(_searchFailingSince, key, _context.clock().now());
    }

    /**
     * <p>Open or extend the failing-search run for {@code key} in {@code runs}.
     * <p>The first failure of a run carries its start; later failures leave it
     * alone, so the reported length is the outage, not the gap between the last
     * two probes. The map is bounded: when it is full, runs older than
     * {@link #SEARCH_FAIL_TRACK_MS} are dropped first, and if it is still full the
     * new run is not tracked at all rather than evicting a live one.
     *
     * @param runs the runs being tracked, keyed by destination
     * @param key the destination whose search just failed
     * @param now the current time, in ms since the epoch
     * @since 0.9.72+
     */
    static void noteFailingRun(ConcurrentHashMap<Hash, Long> runs, Hash key, long now) {
        if (runs.containsKey(key)) {return;}
        if (runs.size() >= SEARCH_FAIL_TRACK_MAX) {
            runs.entrySet().removeIf(e -> e.getValue().longValue() < now - SEARCH_FAIL_TRACK_MS);
            if (runs.size() >= SEARCH_FAIL_TRACK_MAX) {return;}
        }
        runs.put(key, Long.valueOf(now));
    }

    /**
     * <p>Record that a search under this key reached the network and brought an entry
     * back, so the next search for the same key inside the search's own window is
     * recognised as the repeat it is - see {@link #searchIsRedundant}.
     * <p>The map is bounded: when it is full, stamps older than
     * {@link #LS_FETCHED_TRACK_MS} are dropped first, and if it is still full the new
     * fetch is not tracked at all rather than evicting one whose window is running.
     *
     * @param key the key the entry was fetched under
     * @since 0.9.72+
     */
    void noteLeaseSetFetched(Hash key) {
        long now = _context.clock().now();
        if (_lsFetchedAt.size() >= LS_FETCHED_TRACK_MAX) {
            _lsFetchedAt.entrySet().removeIf(e -> e.getValue().longValue() < now - LS_FETCHED_TRACK_MS);
            if (_lsFetchedAt.size() >= LS_FETCHED_TRACK_MAX) {return;}
        }
        _lsFetchedAt.put(key, Long.valueOf(now));
    }

    /**
     * <p>Drop the fetch stamp for a key whose search just failed, so a destination
     * that becomes unreachable is probed again on the next send instead of being held
     * off by the window of a fetch that succeeded before the outage.
     *
     * @param key the key whose search failed
     * @since 0.9.72+
     */
    void forgetLeaseSetFetched(Hash key) {_lsFetchedAt.remove(key);}

    /**
     * <p>Pure decision: would a search under this key repeat work that finished
     * moments ago?
     * <p>True only when an entry fetched inside {@code windowMs} is held under the
     * key and that entry has no live lease in it. A held entry with a live lease is
     * never re-searched at all - the local lookup answers it - and a key with nothing
     * held is searched whatever the stamp, so a destination that republished while we
     * were not looking is fetched on the next send.
     *
     * @param fetchedAt when the last successful fetch under this key finished, or null
     *                  if none did
     * @param heldWithoutLiveLease true when the store holds an entry under the key and
     *                             none of its leases is live
     * @param now the current time, in ms since the epoch
     * @param windowMs the search's own timeout, the longest gap allowed between two
     *                 fetches of one key
     * @return true to skip the search and run the failure callback
     * @since 0.9.72+
     */
    static boolean searchIsRedundant(Long fetchedAt, boolean heldWithoutLiveLease, long now, long windowMs) {
        return fetchedAt != null && heldWithoutLiveLease && windowMs > 0 &&
               now - fetchedAt.longValue() < windowMs;
    }

    /**
     * <p>Whether the store holds an entry under {@code key} whose leases are all dead
     * - the second half of {@link #searchIsRedundant}, and the half that keeps a
     * refresh of a still-live LeaseSet running: an entry that is current is never
     * held off by the window, only one that cannot carry a message.
     * <p>Reads the store without the currency filter {@link #getLocalLeaseSet} applies,
     * and falls back to the main NetDb for a destination this router hosts, as
     * {@link #lookupLeaseSetLocally} does.
     *
     * @param key the key being searched for
     * @return true when an entry is held under the key and none of its leases is live
     * @since 0.9.72+
     */
    boolean heldLeaseSetHasNoLiveLease(Hash key) {
        LeaseSet ls = storedLeaseSet(key);
        if (ls == null && shouldFallbackLocalLookupToMain(isClientDb(), isLocalDestination(key), false)) {
            KademliaNetworkDatabaseFacade main = getMainFacade();
            if (main != null && main != this) {ls = main.storedLeaseSet(key);}
        }
        return ls != null && !ls.isCurrent(Router.LEASE_FUDGE_FACTOR);
    }

    /**
     * <p>The LeaseSet held under {@code key} in this database, whether or not its
     * leases are live, or null if no LeaseSet is held.
     *
     * @param key the key to read
     * @return the stored LeaseSet, or null
     */
    private LeaseSet storedLeaseSet(Hash key) {
        if (key == null || _ds == null) {return null;}
        DatabaseEntry rv = _ds.get(key);
        if (rv == null || !rv.isLeaseSet()) {return null;}
        return (LeaseSet) rv;
    }

    /**
     * <p>Is a LeaseSet arriving for a key that had been failing worth a row?
     * <p>A run shorter than {@link #SEARCH_RECOVERY_MIN_RUN_MS} is a tunnel blip
     * that the next attempt already fixed, and one row per run is what keeps the
     * long ones readable.
     *
     * @param failingSince when the run started, or null if the key was not failing
     * @param now the current time, in ms since the epoch
     * @return true to report the arrival
     * @since 0.9.72+
     */
    static boolean reportsSearchRecovery(Long failingSince, long now) {
        return failingSince != null &&
               now - failingSince.longValue() >= SEARCH_RECOVERY_MIN_RUN_MS;
    }

    /**
     * <p>The row reporting that a LeaseSet landed for a destination whose searches
     * had been failing, and for how long they had been.
     *
     * @param key the destination the LeaseSet landed for
     * @param failingSince when the failing run started, in ms since the epoch
     * @param now the current time, in ms since the epoch
     * @return the log message, with the duration formatted by
     *         {@link DataHelper#formatDuration}
     * @since 0.9.72+
     */
    static String searchRecoveryRow(Hash key, long failingSince, long now) {
        return "LeaseSet for [" + liveShortBase32(key) + "] stored -> Searches for it " +
               "had been failing for " + DataHelper.formatDuration(now - failingSince);
    }

    /**
     * <p>Is the key in the negative lookup cache?
     *
     * @param key for Destinations or RouterIdentities
     * @return true if cached
     */
    boolean isNegativeCached(Hash key) {
        boolean rv = _negativeCache.isCached(key);
        if (rv) {_context.statManager().addRateData("netDb.negativeCache", 1);}
        return rv;
    }

    /**
     * <p>Negative-cache check without recording an abort stat. Used by callers
     * that need to branch on cache state before deciding cooldown/stats, so
     * a single send path does not double-count {@code netDb.negativeCache}.
     *
     * @param key the key to check
     * @return true if the key is negatively cached (transient or permanent)
     * @since 0.9.71+
     */
    public boolean peekNegativeCached(Hash key) {
        return key != null && _negativeCache.isCached(key);
    }

    /**
     * <p>Hold a key as rejected because its LeaseSet failed store validation, and
     * count one definitive lookup failure against it.
     * <p>The failed store leaves the NetDb empty, so the next send re-probes and
     * the same bad entry usually comes back. The window is what breaks that
     * loop; {@link #storeRejectedRecently(Hash)} reads it.
     *
     * @param key the key the LeaseSet was rejected under
     * @param now the current time, in ms since the epoch
     */
    private void rejectStore(Hash key, long now) {
        if (_storeRejectedUntil.size() >= STORE_REJECT_MAX) {
            _storeRejectedUntil.entrySet().removeIf(e -> e.getValue().longValue() < now);
            if (_storeRejectedUntil.size() >= STORE_REJECT_MAX) {return;}
        }
        _storeRejectedUntil.put(key, Long.valueOf(now + STORE_REJECT_MS));
        _negativeCache.lookupFailed(key);
    }

    /**
     * <p>Is this key still held rejected from a LeaseSet that failed store
     * validation? A caller that is about to re-probe such a key should not: the
     * entry it fetches is the one that was just refused.
     *
     * @param key the destination hash, may be null
     * @return true while the rejection window is open
     * @since 0.9.72+
     */
    public boolean storeRejectedRecently(Hash key) {
        if (key == null) {return false;}
        long now = _context.clock().now();
        Long until = _storeRejectedUntil.get(key);
        if (storeRejected(until, now)) {return true;}
        if (until != null) {_storeRejectedUntil.remove(key, until);}
        return false;
    }

    /**
     * <p>Pure decision: is the rejection window for a key still open?
     *
     * @param until when the window lapses, in ms since the epoch, or null if the
     *              key was never rejected
     * @param now the current time, in ms since the epoch
     * @return true while the key is held rejected
     * @since 0.9.72+
     */
    static boolean storeRejected(Long until, long now) {
        return until != null && until.longValue() > now;
    }

    /**
     * <p>The suppressor key for one destination's store rejections: the rejection
     * belongs to the destination, so one destination's bad LeaseSet never hides
     * behind another's counter.
     *
     * @param key the key the LeaseSet was rejected under
     * @return the throttler key, never null
     * @since 0.9.72+
     */
    static String storeRejectKey(Hash key) {
        return "netdb-store-reject-" + key.toShortBase32();
    }

    /**
     * <p>What a refused store adds when the key check is what failed - and nothing
     * otherwise.
     * <p>A line reading "failed [i5dnly7y] -&gt; Key does not match the LeaseSet
     * destination [i5dnly7y]" contradicts itself to anyone who cannot see the
     * rest of the hash; the measured case printed the same 8 characters on both
     * sides 1,639 times. Both sides of the line are now rendered from the bytes
     * each hash holds at that moment, so an eight-character clash is a real
     * clash, and what is left to say is where the two part company and what a
     * hash whose bytes were rewritten was rendered as beforehand. That form is
     * what the router keyed on and what the payload really carries, so naming it
     * is the only way the row can say who the LeaseSet belongs to. Every other
     * rejection - an expired LeaseSet, a bad signature - needs nothing beyond the
     * reason the first line already carries.
     *
     * @param key the key the LeaseSet was stored under
     * @param lsHash the hash the LeaseSet itself carries, may be null
     * @param keyMismatch true when the rejection was the key check; a rejection
     *                    for any other reason prints nothing extra
     * @return {@code "\n* "} continuation lines, or an empty string when the
     *         first line already tells the story. None of them carries an arrow:
     *         the rejection's own spine is on the first line, and a second arrow
     *         below it reads as a second event. An aside goes in parentheses.
     * @since 0.9.72+
     */
    static String hashMismatchClause(Hash key, Hash lsHash, boolean keyMismatch) {
        if (key == null || lsHash == null || !keyMismatch) {return "";}
        byte[] a = key.toByteArray();
        byte[] b = lsHash.toByteArray();
        if (a == null || b == null) {return "";}
        int len = Math.min(a.length, b.length);
        int i = 0;
        while (i < len && a[i] == b[i]) {i++;}
        if (i >= a.length && i >= b.length) {
            return "\n* The two hashes are byte-identical (the key check disagrees with the entry)";
        }
        StringBuilder sb = new StringBuilder(96);
        // Eight characters of each are on the first line. When those agree and
        // the bytes do not, the reader needs to know the match is a coincidence
        // of truncation, not the line being wrong.
        if (liveShortBase32(key).equals(liveShortBase32(lsHash))) {
            sb.append("\n* Differ at byte ").append(i).append(" of ").append(a.length)
              .append(" (the first 8 characters match)");
        }
        // A cached form that no longer describes its bytes is the one finding
        // worth a row of its own, and the rendered form is what makes it worth
        // reading: the head names the hash by what its bytes say now, which after
        // a rewrite is whatever the byte cache wrote there. On one live router 78
        // of 84 key-mismatch refusals carried this segment and named a destination
        // that appeared nowhere else in 3h19m, while the key beside it appeared in
        // 35 other rows - the destination on the head was the recycled bytes, and
        // the row asserted the rewrite without giving the form it replaced.
        // Each side is named by its role, and the stale form is given as a bracketed
        // short hash. That form is usually the hash the head already shows for the
        // other side, and namedAs says so - a bare bracketed repeat of the head reads
        // as clutter instead of as the byte cache handing back the same array.
        String keyWas = renderedFormTag(key);
        String lsWas = renderedFormTag(lsHash);
        if (keyWas != null && lsWas != null) {
            sb.append("\n* Key rendered as ").append(keyWas)
              .append(" and LeaseSet as ").append(lsWas)
              .append(" before their bytes were rewritten");
        } else if (keyWas != null) {
            sb.append("\n* Key rendered as ").append(namedAs(keyWas, liveShortBase32(lsHash), "LeaseSet"))
              .append(" before its bytes were rewritten");
        } else if (lsWas != null) {
            sb.append("\n* LeaseSet rendered as ").append(namedAs(lsWas, liveShortBase32(key), "key"))
              .append(" before its bytes were rewritten");
        }
        return sb.toString();
    }

    /**
     * <p>A stale rendered form, with the other side's name in front of it when the two
     * are the same hash.
     * <p>The stale form is usually the form the head is already showing for the other
     * side - the rewritten hash is holding bytes that used to belong to its partner -
     * and a bracketed value repeated from the line above reads as clutter, not as the
     * coincidence it is. Naming the other side turns the repeat into the finding.
     *
     * @param rendered the stale form as {@link #renderedFormTag(Hash)} wrote it
     * @param otherLive the 8-character short form of the hash on the other side of the
     *                  mismatch, rendered from its live bytes
     * @param otherName what to call that other side in prose
     * @return {@code rendered} unchanged, or {@code "the <otherName> <rendered>"} when
     *         the two forms are the same
     * @since 0.9.72+
     */
    static String namedAs(String rendered, String otherLive, String otherName) {
        return ("[" + otherLive + "]").equals(rendered) ? "the " + otherName + ' ' + rendered : rendered;
    }

    /**
     * <p>The form a hash was rendered with, as a bracketed short form, but only
     * when its bytes no longer say that.
     * <p>{@link Hash} caches its base32 form the first time it is asked for, and
     * its backing array is handed out by {@link Hash#toByteArray()}, so an array
     * that goes back to the byte cache while a live hash still holds it is
     * rewritten in place and the cached form silently becomes a description of
     * the past. Comparing the two is what turns a self-contradictory failure
     * line into a finding about the array, and the cached form is the half the
     * row has to print: it is the identity the hash was stored and looked up
     * under, while the live bytes are whatever the next owner of the array wrote.
     *
     * @param hash the hash to compare its rendering against its bytes
     * @return {@code "[xxxxxxxx]"} - the 8-character base32 form it was rendered
     *         as - or null when the bytes still match that form
     * @since 0.9.72+
     */
    static String renderedFormTag(Hash hash) {
        byte[] data = hash.toByteArray();
        if (data == null) {return null;}
        String rendered = hash.toBase32();
        if (rendered == null || (Base32.encode(data) + ".b32.i2p").equals(rendered)) {return null;}
        return "[" + rendered.substring(0, 8) + "]";
    }

    /**
     * <p>Clear any transient (non-permanent) negative-cache entry for the given
     * key so the next {@link #lookupLeaseSet} performs a real search instead of
     * aborting instantly. Permanent negatives ({@link #failPermanently}) are
     * left intact. Used by the outbound client message path to re-probe a
     * destination whose LeaseSet was valid recently but is undergoing a
     * transient gap.
     *
     * @param key the destination hash
     * @since 0.9.71+
     */
    public void clearNegativeCache(Hash key) {
        _negativeCache.clear(key);
    }

    /**
     * <p>Negative cache until restart.
     *
     * @param dest the Destination to remember as unreachable until restart
     */
    void failPermanently(Destination dest) {_negativeCache.failPermanently(dest);}

    /**
     * <p>Is it permanently negative cached?
     *
     * @param key only for Destinations; for RouterIdentities, see Banlist
     * @return whether negative cached forever
     */
    @Override
    public boolean isNegativeCachedForever(Hash key) {return key != null && _negativeCache.getBadDest(key) != null;}

    /**
     * <p>Render the KBucket summary and a per-bucket table.
     * Writes nothing before startup(). The individual keys are not listed;
     * they carry no diagnostic value and made the page unreadable.
     *
     * @param out where to write the HTML
     * @throws IOException on write errors
     */
    @Override
    public void renderStatusHTML(Writer out) throws IOException {
        KBucketSet<Hash> kb = _kb;
        if (kb == null) {return;}
        List<String[]> rows = kb.getDebugBucketRows();
        StringBuilder buf = new StringBuilder(rows.size() * 64 + 256);
        String root = kb.getRoot().toString();
        String shown = root.length() > 12 ? root.substring(0, 8) + "…" : root;
        buf.append("<p id=bucketSet class=infohelp><b>").append(_t("Bucket Set rooted on:")).append("</b> <code title=\"").append(root).
            append("\">").append(shown).
            append("</code> (").append(_t("our router hash")).append(") <br><b>").append(_t("Totals:")).append("</b> ").append(kb.size()).
            append(" ").append(_t("keys in")).append(" ").append(rows.size()).
            append(" ").append(_t("buckets")).append(" &nbsp;<b>").append(_t("Max bucket size:")).append("</b> ").append(kb.getBucketCapacity()).
            append(" ").append(_t("entries")).append(" &nbsp;<b>").append(_t("B value:")).append("</b> ").append(kb.getBucketBValue()).append("</p>\n");
        buf.append(buildBucketTable(rows, kb.getBucketCapacity(), peerRenderer(), this::_t));
        buf.append('\n');
        out.write(buf.toString());
    }

    /**
     * <p>Turns a base64 hash into the standard router-info reference, with the
     * flag, netdb link and bandwidth, for the bucket entry lists.
     *
     * @return a function mapping a base64 hash to html
     */
    private Function<String, String> peerRenderer() {
        return k -> {
            byte[] data = Base64.decode(k);
            if (data == null || data.length != Hash.HASH_LENGTH) {return k;}
            return _context.commSystem().renderPeerHTML(new Hash(data), true);
        };
    }

    /**
     * <p>Console translation for the debug page strings.
     *
     * @param s English string to look up
     * @return the localized text, or s itself when no translation exists
     */
    private String _t(String s) {
        return Translate.getString(s, _context, "net.i2p.router.web.messages");
    }

    /**
     * <p>Build the bucket table from the rows of
     * {@link KBucketSet#getDebugBucketRows}: bucket index, XOR-distance bit
     * range, entry count as a details/summary disclosure whose expanded
     * content is the entry hashes rendered by the given function, and fill as
     * a percentage of capacity.
     * Package-visible for testing.
     *
     * @param rows the bucket rows
     * @param capacity the per-bucket capacity, greater than zero
     * @param entryRenderer renders each entry hash as html
     * @param tr translates a label, identity in tests
     * @return the table html, never null
     */
    static String buildBucketTable(List<String[]> rows, int capacity,
                                   Function<String, String> entryRenderer, Function<String, String> tr) {
        StringBuilder buf = new StringBuilder(rows.size() * 128 + 128);
        buf.append("<table id=dhtbuckets><thead><tr><th>").append(tr.apply("Bucket")).
            append("</th><th>").append(tr.apply("Key range")).
            append("</th><th>").append(tr.apply("Entries")).append("</th><th>").append(tr.apply("Fill")).
            append("</th></tr></thead>\n<tbody>\n");
        int last = rows.size() - 1;
        for (int i = 0; i <= last; i++) {
            String[] r = rows.get(i);
            int count = Integer.parseInt(r[4]);
            int pct = Math.round(100.0f * count / capacity);
            String end = i == 0 && last > 0 ? " (" + tr.apply("closest") + ")" :
                         i == last && last > 0 ? " (" + tr.apply("furthest") + ")" : "";
            buf.append("<tr><td>").append(r[0]).
                append("</td><td title=\"").append(tr.apply("XOR distance from us, bits")).append(' ').append(r[2]).append('-').append(r[3]).append(end).
                append("\">").append(r[2]).append('-').append(r[3]).
                append("</td><td>");
            if (count > 0) {
                buf.append("<details><summary>").append(r[4]).append("</summary>").append(entryLinks(r[5], entryRenderer)).append("</details>");
            } else {
                buf.append('0');
            }
            buf.append("</td><td class=bar><span class=percentBarOuter><span class=percentBarInner style=\"width:").
                append(Math.min(100, pct)).append("%\"><span class=percentBarText>").append(pct).
                append("%</span></span></span></td></tr>\n");
        }
        buf.append("</tbody></table>");
        return buf.toString();
    }

    /**
     * <p>Entry hashes rendered through the given function, sorted for stable
     * display.
     *
     * @param keys comma-separated base64 hashes, may be empty
     * @param entryRenderer renders each hash as html
     * @return the entries html, or an em-dash if there are no keys
     */
    static String entryLinks(String keys, Function<String, String> entryRenderer) {
        if (keys == null || keys.isEmpty()) return "—";
        List<String> list = new ArrayList<String>(Arrays.asList(keys.split(",")));
        Collections.sort(list);
        StringBuilder buf = new StringBuilder(keys.length() + list.size() * 48);
        for (String k : list) {
            if (buf.length() > 0) buf.append(' ');
            buf.append(entryRenderer.apply(k));
        }
        return buf.toString();
    }

    /**
     * <p>{@inheritDoc}
     *
     * Reads the live bucket set under its read lock.
     */
    @Override
    public long[] getDebugStats() {
        KBucketSet<Hash> kb = _kb;
        if (kb == null) {return null;}
        return new long[] {kb.size(), kb.getBucketCount(), kb.getBucketCapacity(), kb.getFullestBucketSize()};
    }

    /**
     * <p>Name this netdb for use in log messages.
     *
     * @return "MainNetDb" for the main netdb, or "ClientNetDb [xxxxxxxx]" with
     *         the first 8 base32 characters of the netdb id for a client netdb
     */
    @Override
    public String toString() {
        if (!isClientDb()) {return "MainNetDb";}
        return "ClientNetDb [" + _dbid.toShortBase32() + "]";
    }

    /**
     * <p>Blocked countries, parsed once from the property and cached.
     *
     * @return lower-case country codes from router.blockCountries, empty if
     *         none are configured
     */
    private synchronized Set<String> getBlockedCountries() {
        Set<String> cached = _blockedCountries;
        if (cached != null) return cached;
        cached = parseCountryList(_context.getProperty(PROP_BLOCK_COUNTRIES, DEFAULT_BLOCK_COUNTRIES));
        _blockedCountries = cached;
        return cached;
    }

    /**
     * <p>The country codes of router.blockCountries, in the form the blocking check
     * looks them up in: split on the separators, folded to lower case ASCII, and
     * the empty fields dropped.
     * <p>
     * The GeoIP answer the set is tested against is lower case already, so a
     * fold that follows the machine's locale breaks only this side of the
     * comparison - under a Turkish default locale an operator's "IL" becomes a
     * dotless ı, and the ban for Israel then matches nothing while reading as if
     * it were in force.
     * <p>
     * Pure, so the parsing can be unit tested without a router.
     *
     * @param blockCountries the property as configured, may be null or empty
     * @return the codes to block, never null
     * @since 0.9.72+
     */
    static Set<String> parseCountryList(String blockCountries) {
        if (blockCountries == null || blockCountries.isEmpty()) {return Collections.emptySet();}
        return Arrays.stream(COMMA_SPLIT.split(blockCountries.trim().toLowerCase(Locale.US)))
                     .filter(s -> !s.isEmpty())
                     .collect(Collectors.toSet());
    }

    /**
     * <p>Number of RouterInfo files stored on disk, if using {@link PersistentDataStore}.
     *
     * @return number of RIs on disk, or 0 if not using persistent storage
     */
    public int getStoredRouterInfoCount() {
        DataStore ds = getDataStore();
        if (ds instanceof PersistentDataStore) {
            return ((PersistentDataStore) ds).countStoredRIs();
        }
        return 0;
    }

    /**
     * <p>Time to lease expiry, in ms, below which a tracked client LeaseSet is
     * refreshed proactively instead of waiting for the next access. Only
     * applies to the client NetDB, not the main NetDB. Each refresh cycle
     * removes LeaseSets not accessed in 150s, re-fetches every tracked
     * LeaseSet, and refreshes early when expiry is nearer than this value.
     * <p>It has to exceed {@link #LOCAL_LEASESET_REFRESH_INTERVAL}: the pass is the
     * only thing that reads this window, so a window narrower than the pass spacing
     * is one a LeaseSet can cross entirely between two passes. At the 90s this held
     * against a 150s pass, a LeaseSet 120s from expiry was inside the window at one
     * pass and past expiry at the next, and the live router then held postman's
     * LeaseSet expired for minutes while 524 sends to it failed with status 20.
     */
    static final long PROACTIVE_REFRESH_THRESHOLD = 4 * 60 * 1000L;  // Refresh if < 4m to expiry

    /**
     * <p>Pure decision: is a tracked LeaseSet close enough to expiry to be re-fetched
     * now rather than on the next access?
     * <p>An entry already past its earliest lease ({@code timeToExpiryMs <= 0}) is
     * not this branch's case - the pass re-fetches every tracked LeaseSet whatever
     * its date, and what kept an expired one out of the tracked set at all is fixed
     * in {@link #lookupLeaseSetLocally}.
     *
     * @param timeToExpiryMs ms until the earliest lease in the LeaseSet expires,
     *                       {@code <= 0} once it has expired
     * @param proactiveThresholdMs the window in ms, see {@link #PROACTIVE_REFRESH_THRESHOLD}
     * @return true to start the re-fetch on this pass
     * @since 0.9.72+
     */
    static boolean leaseSetExpiresTooSoon(long timeToExpiryMs, long proactiveThresholdMs) {
        return timeToExpiryMs > 0 && timeToExpiryMs < proactiveThresholdMs;
    }

    /**
     * <p>Pure decision: is a local LeaseSet lookup one to record for the refresh
     * loop? Only the client NetDB holds LeaseSets the loop owns, and a LeaseSet we
     * publish ourselves is refreshed by the republish job, not by a lookup.
     *
     * @param isClientDb true for a client sub-NetDb, false for the main NetDB
     * @param isLocalDestination true when the key is a destination we host
     * @return true to record the access so the loop keeps the entry current
     * @since 0.9.72+
     */
    static boolean tracksLeaseSetLookup(boolean isClientDb, boolean isLocalDestination) {
        return isClientDb && !isLocalDestination;
    }

    /** <p>Refresh client lease sets. */
    private void refreshClientLeaseSets() {
        long now = _context.clock().now();
        long inactiveThreshold = now - LOCAL_LEASESET_REFRESH_INTERVAL;          // 150s

        // No pool gate: refresh even with 0 active tunnels — the tunnel bind
        // reader may not have built one yet, and stale LeaseSets freeze the
        // pool out (no LS → no build → no LS, circular).  getOutboundPool()
        // is keyed by local client hash, so it is null for many client
        // facades, and a failed remote lookup costs nothing anyway.

        pruneLeaseSetTracking();

        NamingService ns = _context.namingService(); // log names only - never gates refresh

        Iterator<Map.Entry<Hash, Long>> iter = _clientLeaseSetAccessTime.entrySet().iterator();
        int processed = 0;
        int removed = 0;
        // Named on the one row the pass writes, below, instead of one row each: this
        // loop dropped 3,185 destinations in 64 minutes, one DEBUG line per drop.
        List<String> dropped = new ArrayList<>(4);
        while (iter.hasNext()) {
            Map.Entry<Hash, Long> entry = iter.next();
            Hash key = entry.getKey();
            Long lastAccess = entry.getValue();
            if (lastAccess == null) {
                iter.remove();
                removed++;
                if (dropped.size() < MAX_LOGGED_DROPPED) {dropped.add(logName(ns, key));}
                continue;
            }

            // Skip LeaseSets we publish (our own local destinations or floodfill)
            // We shouldn't refresh our own LeaseSets - that would be redundant
            if (_context.clientManager().isLocal(key)) {
                iter.remove();
                removed++;
                if (dropped.size() < MAX_LOGGED_DROPPED) {dropped.add(logName(ns, key));}
                continue;
            }

            if (proactivelyRefreshIfExpiring(key, now, ns)) {
                processed++;
                continue;
            }

            if (lastAccess < inactiveThreshold) {
                iter.remove();
                removed++;
                if (dropped.size() < MAX_LOGGED_DROPPED) {dropped.add(logName(ns, key));}
            } else {
                // Refresh every cycle while tracked — the server may have
                // published new tunnel endpoints.  Do not gate on access
                // recency; stale LS data causes connection failures.  Do NOT
                // re-arm the access time here — only real access keeps an
                // entry alive, so one-shot destinations drop out after the
                // inactive window instead of being refreshed forever.
                lookupLeaseSetRemotely(key, _dbid);
                processed++;
            }
        }
        // One line for the pass, with the totals the per-entry DEBUG lines
        // add up to: a tracked destination is refreshed every cycle, so one
        // row each is tens of rows an hour saying nothing new. The pass itself
        // runs every 12s, which wrote 443 rows in 92 minutes - the throttle
        // keeps one a minute. The destinations dropped out of tracking are
        // named here, on the row that already counts them.
        if (_log.shouldInfo() && (removed > 0 || processed > 0)) {
            _log.infoThrottled("lease-set-refresh",
                               "Client LeaseSet refresh -> Refreshed " + processed +
                               " * Removed " + removed + " * Tracked " + _clientLeaseSetAccessTime.size() +
                               droppedNames(dropped, removed));
        }
    }

    /**
     * <p>The destinations dropped out of the client LeaseSet refresh loop, for the
     * one row the pass writes.
     *
     * @param dropped the names collected during the pass, at most six of them
     * @param removed how many were dropped in total, so the row can say how many it
     *                left out
     * @return a continuation line naming them, or an empty string when none were dropped
     * @since 0.9.72+
     */
    static String droppedNames(List<String> dropped, int removed) {
        if (dropped.isEmpty()) {return "";}
        StringBuilder buf = new StringBuilder("\n* Dropped ").append(String.join(" ", dropped));
        int left = removed - dropped.size();
        if (left > 0) {buf.append(" + ").append(left).append(" more");}
        return buf.toString();
    }

    /** <p>Evict oldest tracked entries to cap map size. */
    private void pruneLeaseSetTracking() {
        final int MAX_ENTRIES = 1024;
        if (_clientLeaseSetAccessTime.size() > MAX_ENTRIES) {
            int toRemove = MAX_ENTRIES / 4;
            // O(N) eviction - reduce map size to prevent unbounded growth
            Iterator<Map.Entry<Hash, Long>> evictIter = _clientLeaseSetAccessTime.entrySet().iterator();
            int evicted = 0;
            while (evictIter.hasNext() && evicted < toRemove) {
                evictIter.next();
                evictIter.remove();
                evicted++;
            }
            if (_log.shouldWarn()) {
                _log.warn("Pruned " + evicted + " stale entries from client LeaseSet tracking, " +
                          "current size: " + _clientLeaseSetAccessTime.size());
            }
        }
    }

    /**
     * <p>Refresh a tracked LeaseSet early when it is about to expire.  Always
     * uses client tunnels for client subDb refresh.
     *
     * @param key destination hash of the tracked LeaseSet
     * @param now current router time in ms, compared with the lease expiry
     * @param ns naming service used only to name the entry in the log
     * @return true if the proactive refresh was triggered
     */
    private boolean proactivelyRefreshIfExpiring(Hash key, long now, NamingService ns) {
        // Use raw lookup to get LeaseSet even if expired
        DatabaseEntry ds = _ds.get(key);
        if (ds != null && ds.isLeaseSet()) {
            LeaseSet ls = (LeaseSet) ds;
            // Earliest lease: refresh before the first lease dies so capacity
            // stays full and floodfill propagation can complete in time.
            long expires = ls.getEarliestLeaseDate();
            long timeToExpiry = expires - now;
            if (leaseSetExpiresTooSoon(timeToExpiry, PROACTIVE_REFRESH_THRESHOLD)) {
                _clientLeaseSetAccessTime.put(key, now);
                lookupLeaseSetRemotely(key, _dbid);
                if (_log.shouldDebug()) {
                    // Collapsed per key: 8,081 rows in 53 minutes, one per access to a
                    // lease set whose leases are about to die, and a live destination is
                    // accessed constantly.
                    _log.debugThrottled("proactive " + key.toShortBase32(),
                                        "Proactive refresh for " + logName(ns, key) +
                                        " -> Expires in " + DataHelper.formatDuration(timeToExpiry));
                }
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Best-effort display name for a tracked LeaseSet in logs: the registered
     * hostname when available, otherwise a truncated base32. Never gates
     * refresh.
     *
     * @param ns naming service to reverse-lookup, may be null
     * @param key LeaseSet hash to name, used for the base32 fallback
     * @return the registered hostname, or the hash as [8 base32 chars]
     * @since 0.9.71+
     */
    private static String logName(NamingService ns, Hash key) {
        if (ns != null) {
            String hostname = ns.reverseLookup(key);
            if (hostname != null) {return hostname;}
        }
        return "[" + key.toShortBase32() + "]";
    }

    /** <p>Job to refresh client LeaseSets periodically. Only for client NetDB - refreshes LeaseSets we're actively using. */
    private static class RefreshClientLeaseSetsJob extends JobImpl {
        /** <p>Reference to the Kademlia facade. */
        private final KademliaNetworkDatabaseFacade _facade;

        /**
         * <p>Refreshes the client lease sets periodically.
         *
         * @param ctx the router context
         * @param facade the facade whose lease sets to refresh
         */
        public RefreshClientLeaseSetsJob(RouterContext ctx, KademliaNetworkDatabaseFacade facade) {
            super(ctx);
            _facade = facade;
        }

        /**
         * <p>Job name.
         *
         * @return the fixed label "Refresh client LeaseSets", used to identify
         *         this job in logs and job statistics
         */
        @Override
        public String getName() { return "Refresh client LeaseSets"; }

        /**
         * <p>Refresh the client LeaseSets we are tracking, then reschedule.
         */
        @Override
        public void runJob() {
            _facade.refreshClientLeaseSets();
            requeue(LOCAL_LEASESET_REFRESH_INTERVAL);
        }
    }

}
