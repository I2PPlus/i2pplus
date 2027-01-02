package net.i2p.router.tunnel.pool;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.ClientTunnelSettings;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.PeerTestJob;
import net.i2p.router.peermanager.PeerManagerFacadeImpl;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.stat.RateConstants;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounterUnsafe;
import net.i2p.util.SystemVersion;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.ThreadNames;

/**
 * <p>Manage all the exploratory and client tunnel pools.
 * Run the tunnel builder and handler threads.
 */
public class TunnelPoolManager implements TunnelManagerFacade {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for pool management. */
    private final Log _log;
    /** <p>Hash (destination) to TunnelPool. */
    private final Map<Hash, TunnelPool> _clientInboundPools;
    /** <p>Hash (destination) to TunnelPool. */
    private final Map<Hash, TunnelPool> _clientOutboundPools;
    /** <p>The router's inbound exploratory pool. */
    private final TunnelPool _inboundExploratory;
    /** <p>The router's outbound exploratory pool. */
    private final TunnelPool _outboundExploratory;
    /** <p>Runs the tunnel build requests. */
    private final BuildExecutor _executor;
    /** <p>Matches build replies to the requests. */
    private final BuildHandler _handler;
    /** <p>Peer selector shared by the client pools. */
    private final TunnelPeerSelector _clientPeerSelector;
    /** <p>Tracks peers that keep failing builds. */
    private final GhostPeerManager _ghostPeerManager;
    /** <p>True once the manager has shut down. */
    private volatile boolean _isShutdown;
    /** <p>Threads running the build handler. */
    private static volatile int _numHandlerThreads = 4;
    /** <p>Numbers for the handler threads, harvested back when a handler is retired. */
    private static final ThreadNames.Pool _handlerThreadNames = new ThreadNames.Pool();
    /** <p>The running handler threads. */
    private final CopyOnWriteArrayList<I2PThread> _handlerThreads;
    /** <p>Steady-state share of tunnels allowed to clients. */
    private final int _defaultMaxPctTunnels;
    /** <p>Larger share allowed while the router starts up. */
    private final int _startupMaxPctTunnels;
    /**
     * <p>Wall-clock ms at which some pool last published an incomplete LeaseSet,
     * or 0 if never. Used as a decaying signal rather than a live counter so a
     * pool destroyed while incomplete cannot leave the relief stuck on.
     */
    private volatile long _lastIncompleteLeaseSet;
    /** <p>Wall-clock ms of the last participation-share log, for rate limiting. */
    private volatile long _lastShareLimitLog;

    /**
     * <p>Peers credited with a tunnel test round that failed, since the last tally
     * row, keyed by the hop the round was physically handed to.
     * <p>The build path already tallies its silent peers; the test path charged a
     * peer's profile and exported nothing, so "our selection is picking peers that
     * eat our test rounds" was a claim with no reading. Measured on a live router
     * on 2026-12-23, 197 outbound test rounds failed against 209 that passed while
     * the far endpoint of every probed failure was an established session - the
     * population this tally names by peer.
     */
    private final ConcurrentHashMap<Hash, AtomicInteger> _testFailedHops =
        new ConcurrentHashMap<>();

    /** <p>Total credits in {@link #_testFailedHops} since the last tally row. */
    private final AtomicInteger _testFailedHopCredits = new AtomicInteger();

    /** <p>Credits to gather before writing the tally row. */
    static final int TEST_FAILED_HOP_TALLY = 40;

    /** <p>How many peers one tally row names, largest first. */
    static final int TEST_FAILED_HOP_TOP_PEERS = 5;

    /**
     * <p>Pools credited with a failed tunnel test round, since the last tally row,
     * keyed by direction and the pool's own name.
     * <p>The per-hop tally cannot answer "is a handful of pools failing": every
     * round blames its own tunnel's second hop, and a router with ten pools uses
     * thirty gateways, so blame spreads by construction. Read live on a router on
     * 2026-12-23, the first such tally spread 40 rounds over 29 peers with the
     * worst carrying 3 - no peer concentration at all - which moved the question
     * from which peers we select to which pools cannot get a round answered.
     * <p>Pool names are the operator's own nicknames, never a hash, so the row
     * carries no identifier of ours.
     */
    private final ConcurrentHashMap<String, AtomicInteger> _testFailedPools =
        new ConcurrentHashMap<>();

    /** <p>Total credits in {@link #_testFailedPools} since the last tally row. */
    private final AtomicInteger _testFailedPoolCredits = new AtomicInteger();

    /** <p>Credits to gather before writing the pool tally row. */
    static final int TEST_FAILED_POOL_TALLY = 40;

    /** <p>How many pools one tally row names, largest first. */
    static final int TEST_FAILED_POOL_TOP_POOLS = 6;

    /**
     * <p>How long a {@link #selectPeersInTooManyTunnels()} snapshot is reused, in
     * ms.
     * <p>A TTL rather than an add/remove hook: tunnels also go away through the
     * batch paths in {@code TunnelPool} that bypass {@code removeTunnel()}, so
     * event invalidation would ship a silent miss. The inputs - which tunnels
     * exist, build success, the uptime band - all move on a seconds-to-minutes
     * scale, so one snapshot covers every selector construction in a build
     * pass, which is the duplication this removes.
     */
    static final long TOO_MANY_TUNNELS_TTL_MS = 10 * 1000L;
    /**
     * <p>The last {@link #selectPeersInTooManyTunnels()} snapshot, or null if none
     * yet. Package-visible, not private, so the caching wiring - what gets
     * served, and with which expiry - is testable without a controllable clock.
     */
    volatile TooManyTunnelsCache _tooManyTunnelsCache;
    /** <p>Build success at or above which no build-success relief is applied. */
    static final double SHARE_RELIEF_TOP = 0.60;
    /** <p>Build success at or below which relief reaches its full factor of 2. */
    static final double SHARE_RELIEF_BOTTOM = 0.40;
    /** <p>Relief factor applied while any pool has published an incomplete LeaseSet. */
    static final double INCOMPLETE_LEASESET_RELIEF = 2.0;
    /** <p>How long an incomplete-LeaseSet observation keeps relief active, in ms. */
    static final long INCOMPLETE_LEASESET_WINDOW_MS = 5L * 60 * 1000;
    /** <p>Minimum ms between participation-share limit log lines. */
    private static final long SHARE_LIMIT_LOG_INTERVAL_MS = 60L * 1000;
    /** <p>Config key turning tunnel testing off. */
    private static final String PROP_DISABLE_TUNNEL_TESTING = "router.disableTunnelTesting";
    /** <p>Config key for the slow tunnel latency threshold. */
    private static final String PROP_SLOW_TUNNEL_THRESHOLD = "router.tunnel.slowThreshold";
    /** <p>Config key for the minimum tunnels a pool keeps when the slow pass removes. */
    private static final String PROP_SLOW_TUNNEL_MIN = "router.tunnel.slowThresholdMin";
    /** <p>Config key for how often slow tunnels are checked. */
    private static final String PROP_SLOW_TUNNEL_INTERVAL = "router.tunnel.slowTunnelInterval";
    /** <p>Zero means derive the threshold from average latency. */
    private static final int DEFAULT_SLOW_THRESHOLD_MS = 0; // 0 means use avg latency with min
    /**
     * <p>The derived threshold never falls below this, in ms. Below it the difference
     * between two tunnels is jitter in the latency test, not a slower path, and
     * replacing on it is pool churn bought for nothing.
     * <p>It is the same number the non-published prune already calls too slow -
     * {@code router.latencyBuildThreshold}, 1,500ms - because one router cannot hold
     * two answers to "is this tunnel slow". The 2,500ms this carried before sat above
     * every tunnel on a router whose fastest measured 145-186ms, so a 2.2s tunnel was
     * never slow while the streams riding it paid that round trip.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_FLOOR_MS = 1500;
    /**
     * <p>How much slower than the fastest tunnel in a pool makes a tunnel slow, in ms,
     * when that pool's fastest tunnel is fast. This is the term that works when every
     * tunnel is not slow but some are: a pool with a 145ms tunnel and a 2.2s one has a
     * slower path in it, whatever its average says.
     * <p>The spread is a floor, not the whole rule - see
     * {@link #SLOW_THRESHOLD_SPREAD_MULTIPLIER} for why it also grows with the pool.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_SPREAD_MIN_MS = 800;
    /**
     * <p>Ceiling on that spread, in ms. Past it a pool whose fastest tunnel is itself
     * slow is being asked to replace tunnels that a replacement is unlikely to beat.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_SPREAD_MAX_MS = 3000;
    /**
     * <p>The spread grows to this multiple of the pool's fastest tunnel, between the
     * two spread bounds. A fixed spread is wrong at both ends: 3s above a 145ms tunnel
     * calls a 2.2s tunnel normal, while 800ms above a 2s tunnel replaces a tunnel that
     * is within the jitter of the path the whole pool is on.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_SPREAD_MULTIPLIER = 2;
    /**
     * <p>Multiple of the average latency at which a tunnel counts as slow.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_AVG_MULTIPLIER = 2;
    /**
     * <p>Measured tunnels a pool needs before its own latency may set its threshold.
     * Below this the pool's average and minimum are one or two test results, and the
     * pass falls back to the figure measured across every pool it may modify.
     *
     * @since 0.9.72+
     */
    static final int SLOW_THRESHOLD_POOL_SAMPLES = 3;
    /** <p>Slow tunnels are checked every 60 seconds. */
    private static final int DEFAULT_RUN_INTERVAL_MS = (int) ((long) 60 * 1000); // 60s — throttled to reduce RemoveSlowTunnelsJob CPU (was 15s, burned 97% on ArraySet.remove)
    /** <p>Replacement tunnels get 15 seconds to build before a refresh. */
    private static final long REFRESH_DELAY_AFTER_REMOVAL = 15*1000L; // wait for new tunnels to build
    /** <p>Largest client share ratio accepted. */
    private static final double MAX_SHARE_RATIO = 100000d;

    /**
     * <p>How long the cached set of our own tunnels' hop peers stays usable. The set is
     * consulted for every build request we drop, and rebuilt only when it ages out, so
     * the walk over the pools costs one pass per interval rather than one per request.
     * A peer that stops being a hop stays protected for at most this long, which costs
     * nothing: the advice being withheld is advisory, it only shortens an idle timeout.
     *
     * @since 0.9.72+
     */
    static final long OUR_HOPS_CACHE_MS = 5 * 1000L;

    /**
     * <p>The hop peers of our own tunnels, as of the last rebuild. Replaced wholesale
     * rather than mutated, so a reader never sees a half-built set.
     *
     * @since 0.9.72+
     */
    private volatile Set<Hash> _ourHops = Collections.emptySet();

    /** <p>When {@link #_ourHops} was last built, in ms since the epoch. */
    private volatile long _ourHopsBuilt;

    /**
     * <p>Delay before removing pools after client disconnect.
     * Allows tunnels to naturally expire rather than collapsing.
     * @since 0.9.69+
     */
    private static final long POOL_CLEANUP_DELAY_MS = 30 * 1000L; // 30 seconds

    /**
     * <p>Pending delayed cleanups for pool removal.
     * Key: destination hash, Value: cleanup task.
     * @since 0.9.69+
     */
    private final Map<Hash, DelayedPoolCleanup> _pendingCleanups;

    /**
     * <p>Pending delayed outbound pool startups, keyed by destination hash.
     * Cancelled when the pool is actually removed.
     * @since 0.9.70+
     */
    private final Map<Hash, ConditionalOutboundStartup> _pendingOutboundStartups;

    /**
     * <p>Manage tunnel pools for the given router context.
     *
     * @param ctx the router context
     */
    public TunnelPoolManager(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(TunnelPoolManager.class);
        _clientInboundPools = new ConcurrentHashMap<>(32);
        _clientOutboundPools = new ConcurrentHashMap<>(32);
        _pendingCleanups = new ConcurrentHashMap<>(32);
        _pendingOutboundStartups = new ConcurrentHashMap<>(32);
        _clientPeerSelector = new ClientPeerSelector(ctx);
        _ghostPeerManager = new GhostPeerManager(ctx);
        ExploratoryPeerSelector selector = new ExploratoryPeerSelector(_context);
        TunnelPoolSettings inboundSettings = new TunnelPoolSettings(true);
        _inboundExploratory = new TunnelPool(_context, this, inboundSettings, selector);
        TunnelPoolSettings outboundSettings = new TunnelPoolSettings(false);
        _outboundExploratory = new TunnelPool(_context, this, outboundSettings, selector);
        // Set paired pools for exploratory tunnels
        _inboundExploratory.setPairedPool(_outboundExploratory);
        _outboundExploratory.setPairedPool(_inboundExploratory);

        // threads will be started in startup()
        _executor = new BuildExecutor(ctx, this, _ghostPeerManager);
        _handler = new BuildHandler(ctx, this, _executor);
        _handlerThreads = new CopyOnWriteArrayList<>();
        boolean isSlow = SystemVersion.isSlow();
        int numHandlerThreads = ctx.getProperty("router.buildHandlerThreads", isSlow ? 2 : 4);
        setBuildHandlerThreads(numHandlerThreads);

        if (isFirewalled()) {
            _defaultMaxPctTunnels = 30;
            _startupMaxPctTunnels = 50;
        } else {
            _defaultMaxPctTunnels = 10;
            _startupMaxPctTunnels = 30;
        }

        // The following are for TestJob
        long[] RATES = RateConstants.SHORT_TERM_RATES;
        long[] TEST_RATES = RateConstants.TUNNEL_TEST_RATES;
        ctx.statManager().createRequiredRateStat("tunnel.fastTierProbe", "Fast tier peers probed", "Tunnels [Participating]", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testFailedTime", "Time for tunnel test failure (ms)", "Tunnels", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testExploratoryFailedTime", "Time to fail exploratory tunnel test (max 60s)", "Tunnels [Exploratory]", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testFailedCompletelyTime", "Time to complete fail for tunnel test (max 60s)", "Tunnels", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testExploratoryFailedCompletelyTime", "Time to complete fail for exploratory tunnel test (max 60s)", "Tunnels [Exploratory]", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testSuccessLength", "Length (hops) of tunnels passing test", "Tunnels", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testSuccessTime", "Time for tunnel test success (ms)", "Tunnels", TEST_RATES);
        ctx.statManager().createRequiredRateStat("tunnel.testPeriod", "Tunnel test failure window (ms)", "Tunnels", RATES);
        // What the slow-tunnel pass actually saw. The pass derives its threshold from
        // the average latency across every pool and logged it, and nothing else
        // recorded it: a router whose service pools ran 4.5 to 7.5 s tunnels could
        // only be read off a log ring that rotates every few minutes, and the average
        // spans pools with different jobs. The second counter is what the pass did
        // about it - tunnels scheduled for early expiry - so the rate of replacement
        // can be compared with the latency that caused it.
        ctx.statManager().createRequiredRateStat("tunnel.slowTunnelAvgLatency", "Average latency of the tunnels the slow-tunnel pass may replace (ms)", "Tunnels", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.slowTunnelsReplaced", "Tunnels the slow-tunnel pass scheduled for early expiry (count)", "Tunnels", RATES);
        ctx.statManager().createRequiredRateStat("tunnel.slowTunnelsInUseKept", "Tunnels the slow-tunnel pass found slow and left in place for a transfer (count)", "Tunnels", RATES);
        // The batch-dispatch counters TestJob writes, registered alongside the
        // rest so addRateData() records them instead of reporting invalid names.
        TestJob.registerBatchStats(ctx.statManager(), RATES);
        // The two samples that say what a failed round measured, as opposed to
        // what the window it ran under was.
        TestJob.registerFailureAttributionStats(ctx.statManager(), RATES);
        // Per-direction test outcomes: successful tests emit no log line, so
        // these are the only visibility into outbound test health.
        TestJob.registerDirectionStats(ctx.statManager(), RATES);
        TestJob.registerOfferReasonStats(ctx.statManager(), RATES);
        // Zombie-tunnel exclusions are registered by TunnelPool.registerStats(),
        // beside the counts they are subtracted from, so the whole family is
        // created in one place and addRateData() in TunnelPool's health counts
        // records them instead of reporting invalid names.
    }

    /**
     * <p>Pick a random inbound exploratory tunnel.
     * Warning - selectInboundExploratoryTunnel(Hash) is preferred.
     *
     * @return null if none
     */
    public TunnelInfo selectInboundTunnel() {
        TunnelInfo info = _inboundExploratory.selectTunnel();
        if (info == null) {
            _inboundExploratory.buildFallback();
            info = _inboundExploratory.selectTunnel(); // still can be null, but probably not
        }
        return info;
    }

    /**
     * <p>Pick a random inbound tunnel from the given destination's pool.
     * Warning - selectInboundTunnel(Hash, Hash) is preferred.
     *
     * @param destination if null, returns inbound exploratory tunnel
     * @return null if none
     */
    public TunnelInfo selectInboundTunnel(Hash destination) {
        if (destination == null) return selectInboundTunnel();
        TunnelPool pool = _clientInboundPools.get(destination);
        if (pool != null) {return pool.selectTunnel();}
        if (_log.shouldInfo()) {_log.info(noPoolLine(true, destination));}
        return null;
    }

    /**
     * <p>Pick a random outbound exploratory tunnel.
     * Warning - selectOutboundExploratoryTunnel(Hash) is preferred.
     *
     * @return null if none
     */
    public TunnelInfo selectOutboundTunnel() {
        TunnelInfo info = _outboundExploratory.selectTunnel();
        if (info == null) {
            _outboundExploratory.buildFallback();
            info = _outboundExploratory.selectTunnel(); // still can be null, but probably not
        }
        return info;
    }

    /**
     * <p>Pick a tunnel from a destination's inbound pool to carry a test round's
     * reply, preferring partners that have demonstrated they work.  Used only
     * by the test cycle; the live data path keeps using the uniform-random
     * {@link #selectInboundTunnel(Hash)}.
     *
     * @param destination if null, an exploratory tunnel is used
     * @return null if none
     * @since 0.9.71+
     */
    public TunnelInfo selectInboundTunnelForTest(Hash destination) {
        return selectInboundTunnelForTest(destination, null);
    }

    /**
     * <p>Pick a tunnel from a destination's inbound pool to receive a test
     * round's reply, preferring one whose gateway the round's far end can reach
     * without a new session. Test cycle only; see {@link
     * TunnelPool#selectTunnelForTest(Set)} for why that hop matters.
     *
     * @param destination if null, an exploratory tunnel is used
     * @param adjacentHops routers holding a session the reply can travel on, null
     *                     for no preference
     * @return null if none
     * @since 0.9.72+
     */
    public TunnelInfo selectInboundTunnelForTest(Hash destination, Set<Hash> adjacentHops) {
        if (destination == null) {return selectInboundTunnel();}
        TunnelPool pool = _clientInboundPools.get(destination);
        if (pool != null) {return pool.selectTunnelForTest(adjacentHops);}
        if (_log.shouldInfo()) {_log.info(noPoolLine(true, destination));}
        return null;
    }

    /**
     * <p>Pick a tunnel from a destination's outbound pool to carry a test
     * round's outbound leg, preferring partners that have demonstrated they
     * work.  Test cycle only.
     *
     * @param destination if null, an exploratory tunnel is used
     * @return null if none
     * @since 0.9.71+
     */
    public TunnelInfo selectOutboundTunnelForTest(Hash destination) {
        if (destination == null) {return selectOutboundTunnel();}
        TunnelPool pool = _clientOutboundPools.get(destination);
        if (pool != null) {return pool.selectTunnelForTest();}
        if (_log.shouldInfo()) {_log.info(noPoolLine(false, destination));}
        return null;
    }

    /**
     * <p>Pick a random outbound tunnel from the given destination's pool.
     * Warning - selectOutboundTunnel(Hash, Hash) is preferred.
     *
     * @param destination if null, returns outbound exploratory tunnel
     * @return null if none
     */
    public TunnelInfo selectOutboundTunnel(Hash destination)  {
        if (destination == null) return selectOutboundTunnel();
        TunnelPool pool = _clientOutboundPools.get(destination);
        if (pool != null) {return pool.selectTunnel();}
        if (_log.shouldInfo()) {_log.info(noPoolLine(false, destination));}
        return null;
    }

    /**
     * <p>Pick a random outbound tunnel from any pool — client pools first,
     * then exploratory.  Used by {@link BuildRequestor} for cross-pool build
     * replies when the requesting pool's own tunnels are unavailable.
     * Client tunnels provide a lower-latency reply path than exploratory.
     *
     * @return null if none
     */
    public TunnelInfo selectAnyOutboundTunnel() {
        List<TunnelPool> pools = new ArrayList<>(_clientOutboundPools.values());
        int size = pools.size();
        if (size > 0) {
            int start = _context.random().nextInt(size);
            for (int i = 0; i < size; i++) {
                TunnelInfo info = pools.get((start + i) % size).selectTunnel();
                if (info != null) return info;
            }
        }
        return selectOutboundTunnel();
    }

    /**
     * <p>Pick a random inbound tunnel from any pool — client pools first,
     * then exploratory.  Used by BuildRequestor for cross-pool build
     * replies when the requesting pool's own tunnels are unavailable.
     *
     * @return null if none
     */
    public TunnelInfo selectAnyInboundTunnel() {
        List<TunnelPool> pools = new ArrayList<>(_clientInboundPools.values());
        int size = pools.size();
        if (size > 0) {
            int start = _context.random().nextInt(size);
            for (int i = 0; i < size; i++) {
                TunnelInfo info = pools.get((start + i) % size).selectTunnel();
                if (info != null) return info;
            }
        }
        return selectInboundTunnel();
    }

    /**
     * <p>Pick the inbound exploratory tunnel with the gateway closest to the given hash.
     * By using this instead of the random selectTunnel(),
     * we force some locality in OBEP-IBGW connections to minimize
     * those connections network-wide.
     *
     * @param closestTo the hash whose closest gateway the returned tunnel should reach
     * @return null if none
     * @since 0.8.10
     */
    public TunnelInfo selectInboundExploratoryTunnel(Hash closestTo) {
        TunnelInfo info = _inboundExploratory.selectTunnel(closestTo);
        if (info == null) {
            _inboundExploratory.buildFallback();
            info = _inboundExploratory.selectTunnel(); // still can be null, but probably not
        }
        return info;
    }

    /**
     * <p>Pick the inbound tunnel with the gateway closest to the given hash
     * from the given destination's pool.
     * By using this instead of the random selectTunnel(),
     * we force some locality in OBEP-IBGW connections to minimize
     * those connections network-wide.
     *
     * @param destination if null, returns inbound exploratory tunnel
     * @param closestTo the hash whose closest gateway the returned tunnel should reach
     * @return null if none
     * @since 0.8.10
     */
    public TunnelInfo selectInboundTunnel(Hash destination, Hash closestTo) {
        if (destination == null) return selectInboundExploratoryTunnel(closestTo);
        TunnelPool pool = _clientInboundPools.get(destination);
        if (pool != null) {
            return pool.selectTunnel(closestTo);
        }
        if (_log.shouldInfo()) {_log.info(noPoolLine(true, destination));}
        return null;
    }

    /**
     * <p>Pick the outbound exploratory tunnel with the endpoint closest to the given hash.
     * By using this instead of the random selectTunnel(),
     * we force some locality in OBEP-IBGW connections to minimize
     * those connections network-wide.
     *
     * @param closestTo the hash whose closest gateway the returned tunnel should reach
     * @return null if none
     * @since 0.8.10
     */
    public TunnelInfo selectOutboundExploratoryTunnel(Hash closestTo) {
        TunnelInfo info = _outboundExploratory.selectTunnel(closestTo);
        if (info == null) {
            _outboundExploratory.buildFallback();
            info = _outboundExploratory.selectTunnel(); // still can be null, but probably not
        }
        return info;
    }

    /**
     * <p>Pick the outbound tunnel with the endpoint closest to the given hash
     * from the given destination's pool.
     * By using this instead of the random selectTunnel(),
     * we force some locality in OBEP-IBGW connections to minimize
     * those connections network-wide.
     *
     * @param destination if null, returns outbound exploratory tunnel
     * @param closestTo the hash whose closest gateway the returned tunnel should reach
     * @return null if none
     * @since 0.8.10
     */
    public TunnelInfo selectOutboundTunnel(Hash destination, Hash closestTo) {
        if (destination == null) return selectOutboundExploratoryTunnel(closestTo);
        TunnelPool pool = _clientOutboundPools.get(destination);
        if (pool != null) {
            return pool.selectTunnel(closestTo);
        }
        return null;
    }

    /**
     * <p>Number of valid (non-failed, non-expired) inbound exploratory tunnels.
     * @return the count of usable inbound exploratory tunnels
     */
    public int getFreeTunnelCount() {return _inboundExploratory.getValidTunnelCount();}

    /**
     * <p>Number of valid (non-failed, non-expired) outbound exploratory tunnels.
     * @return the count of usable outbound exploratory tunnels
     */
    public int getOutboundTunnelCount() {return _outboundExploratory.getValidTunnelCount();}

    /**
     * <p>
     * Number of GOOD (tested+passed, non-failed, non-expired) inbound client tunnels across all destinations.
     * @return the count of good inbound client tunnels over all clients
     */
    public int getInboundClientTunnelCount() {
        int count = 0;
        for (TunnelPool pool : _clientInboundPools.values()) {
            count += pool.getActiveTunnelCount();
        }
        return count;
    }

    /**
     * <p>
     * Number of GOOD (tested+passed, non-failed, non-expired) outbound client tunnels across all destinations.
     * @return the count of good outbound client tunnels over all clients
     */
    public int getOutboundClientTunnelCount() {
        int count = 0;
        for (TunnelPool pool : _clientOutboundPools.values()) {
            count += pool.getActiveTunnelCount();
        }
        return count;
    }

    /**
     * <p>Use to verify a tunnel pool is alive.
     * During bootstrap (no GOOD tunnels yet), counts any valid tunnel
     * (including UNTESTED) so the sidebar shows ok immediately after
     * the first build.  Once the pool has established GOOD tunnels,
     * enforces a strict GOOD-only count — UNTESTED tunnels alone
     * don't keep the indicator green.
     * @return number of outbound client tunnels for the given destination
     * @since 0.7.11
     */
    public int getOutboundClientTunnelCount(Hash destination)  {
        TunnelPool pool = _clientOutboundPools.get(destination);
        if (pool != null) {
            int good = pool.getActiveTunnelCount();
            if (good > 0) {return good;}
            return pool.getValidTunnelCount();
        }
        return 0;
    }

    /**
     * <p>Use to verify a tunnel pool is alive.
     * During bootstrap (no GOOD tunnels yet), counts any valid tunnel
     * (including UNTESTED) so the sidebar shows ok immediately after
     * the first build.  Once the pool has established GOOD tunnels,
     * enforces a strict GOOD-only count.
     * @return number of inbound client tunnels for the given destination
     * @since 0.9.68+
     */
    public int getInboundClientTunnelCount(Hash destination)  {
        TunnelPool pool = _clientInboundPools.get(destination);
        if (pool != null) {
            int good = pool.getActiveTunnelCount();
            if (good > 0) {return good;}
            return pool.getValidTunnelCount();
        }
        return 0;
    }

    /**
     * <p>Get USABLE inbound client tunnel count for a specific destination.
     * @param destination the client hash
     * @return number of GOOD (tested+passed, non-failed, non-expired) tunnels
     * @since 0.9.69+
     */
    public int getUsableInboundClientTunnelCount(Hash destination)  {
        TunnelPool pool = _clientInboundPools.get(destination);
        if (pool != null) {return pool.getActiveTunnelCount();}
        return 0;
    }

    /**
     * <p>Get USABLE outbound client tunnel count for a specific destination.
     * @param destination the client hash
     * @return number of GOOD (tested+passed, non-failed, non-expired) tunnels
     * @since 0.9.69+
     */
    public int getUsableOutboundClientTunnelCount(Hash destination)  {
        TunnelPool pool = _clientOutboundPools.get(destination);
        if (pool != null) {return pool.getActiveTunnelCount();}
        return 0;
    }

    /** <p>The number of tunnels we're participating in as a gateway or endpoint. */
    public int getParticipatingCount() { return _context.tunnelDispatcher().getParticipatingCount(); }

    /** <p>The expiration time of the last participating tunnel. */
    public long getLastParticipatingExpiration() { return _context.tunnelDispatcher().getLastParticipatingExpiration(); }

    /**
     * <p>Get the share ratio of participating tunnels.
     * @return (number of part. tunnels) / (estimated total number of hops in our expl.+client tunnels)
     *         We just use length setting, not variance, for speed
     * @since 0.7.10
     */
    public double getShareRatio() {
        int part = getParticipatingCount();
        if (part <= 0) {return 0d;}
        List<TunnelPool> pools = new ArrayList<>();
        listPools(pools);
        int count = 0;
        for (int i = 0; i < pools.size(); i++) {
            TunnelPool pool = pools.get(i);
            count += pool.size() * pool.getSettings().getLength();
        }
        if (count <= 0) {return MAX_SHARE_RATIO;}
        return Math.min(part / (double) count, MAX_SHARE_RATIO);
    }

    /**
     * <p>Check if a tunnel is valid and belongs to the client's pool.
     * @param client the destination hash identifying the client's pool
     * @param tunnel tunnel to validate
     * @return true if the tunnel is valid and belongs to the client's pool
     */
    public boolean isValidTunnel(Hash client, TunnelInfo tunnel) {
        if (tunnel.getTunnelFailed()) {return false;}
        if (tunnel.getExpiration() < _context.clock().now()) {return false;}
        TunnelPool pool;
        if (tunnel.isInbound()) {pool = _clientInboundPools.get(client);}
        else {pool = _clientOutboundPools.get(client);}
        if (pool == null) {return false;}
        return pool.listTunnels().contains(tunnel);
    }

    /** <p>The inbound exploratory tunnel pool settings. */
    public TunnelPoolSettings getInboundSettings() { return _inboundExploratory.getSettings(); }

    /** <p>The outbound exploratory tunnel pool settings. */
    public TunnelPoolSettings getOutboundSettings() { return _outboundExploratory.getSettings(); }

    /** <p>The inbound exploratory tunnel pool settings. */
    public void setInboundSettings(TunnelPoolSettings settings) { _inboundExploratory.setSettings(settings); }

    /** <p>The outbound exploratory tunnel pool settings. */
    public void setOutboundSettings(TunnelPoolSettings settings) { _outboundExploratory.setSettings(settings); }

    /**
     * <p>Get settings for a client's inbound tunnel pool.
     * @param client the destination hash identifying the client's pool
     * @return settings or null if not found
     */
    public TunnelPoolSettings getInboundSettings(Hash client) {
        TunnelPool pool = _clientInboundPools.get(client);
        if (pool != null) {return pool.getSettings();}
        else {return null;}
    }

    /**
     * <p>Get settings for a client's outbound tunnel pool.
     * @param client the destination hash identifying the client's pool
     * @return settings or null if not found
     */
    public TunnelPoolSettings getOutboundSettings(Hash client) {
        TunnelPool pool = _clientOutboundPools.get(client);
        if (pool != null) {return pool.getSettings();}
        else {return null;}
    }

    /**
     * <p>Set settings for a client's inbound tunnel pool.
     * @param client the destination hash identifying the client's pool
     */
    public void setInboundSettings(Hash client, TunnelPoolSettings settings) {
        setSettings(_clientInboundPools, client, settings);
    }

    /**
     * <p>Set settings for a client's outbound tunnel pool.
     * @param client the destination hash identifying the client's pool
     */
    public void setOutboundSettings(Hash client, TunnelPoolSettings settings) {
        setSettings(_clientOutboundPools, client, settings);
    }

    /**
     * <p>Applies settings to one client's pools.
     *
     * @param pools the client pools by destination
     * @param client the client's destination
     * @param settings the settings to apply
     */
    private static void setSettings(Map<Hash, TunnelPool> pools, Hash client, TunnelPoolSettings settings) {
        TunnelPool pool = pools.get(client);
        if (pool != null) {pool.setSettings(settings);}
    }

    /** <p>Restart all tunnel handlers and rebuild all tunnels. */
    public synchronized void restart() {
        // Quiesce the batch-test subsystem first: the restart replaces the
        // pools and tunnels its buffer, permits, and running map describe,
        // and draining the old state must happen before new offers arrive.
        TestJob.beginBatchReset(_context);
        try {
            _handler.restart();
            _executor.restart();
            shutdownExploratory();
            startup();
        } finally {
            TestJob.endBatchReset(_context);
        }
    }

    /**
     * <p>Used only at session startup.
     * Do not use to change settings.
     * Do not use for aliased destinations; use {@link #addAlias}.
     */
    public void buildTunnels(Destination client, ClientTunnelSettings settings) {
        Hash dest = client.calculateHash();
        if (_log.shouldDebug()) {
            _log.debug("Building tunnels for client [" + dest.toShortBase32() + "]: " + settings);
        }
        TunnelPool inbound = null;
        TunnelPool outbound = null;

        boolean delayOutbound = false;
        // synch with removeTunnels() below
        synchronized (this) {
            inbound = _clientInboundPools.get(dest);
            if (inbound == null) {
                inbound = new TunnelPool(_context, this, settings.getInboundSettings(),
                                         _clientPeerSelector);
                _clientInboundPools.put(dest, inbound);
            } else {inbound.setSettings(settings.getInboundSettings());}
            outbound = _clientOutboundPools.get(dest);
            if (outbound == null) {
                outbound = new TunnelPool(_context, this, settings.getOutboundSettings(),
                                          _clientPeerSelector);
                _clientOutboundPools.put(dest, outbound);
                delayOutbound = true;
            } else {outbound.setSettings(settings.getOutboundSettings());}
            // Set paired pools for client tunnels
            inbound.setPairedPool(outbound);
            outbound.setPairedPool(inbound);
        }
        inbound.startup();
        // Don't delay the outbound if it already exists, as this opens up a large
        // race window with removeTunnels() below
        if (delayOutbound) {
            ConditionalOutboundStartup startEvt = new ConditionalOutboundStartup(outbound, inbound, this, _context, dest);
            _pendingOutboundStartups.put(dest, startEvt);
            _context.simpleTimer2().addEvent(startEvt, 2000);
        } else {outbound.startup();}
    }

    /**
     * <p>Add another destination to the same tunnels.
     * Must have same encryption key and a different signing key.
     * @return true if the destination was added, false if it already had a pool
     * @throws IllegalArgumentException if the signing keys match or the encryption keys differ
     * @since 0.9.21
     */
    public boolean addAlias(Destination dest, ClientTunnelSettings settings, Destination existingClient) {
        if (dest.getSigningPublicKey().equals(existingClient.getSigningPublicKey())) {
            throw new IllegalArgumentException("Signing key must differ");
        }
        if (!dest.getPublicKey().equals(existingClient.getPublicKey())) {
            throw new IllegalArgumentException("Encryption key mismatch");
        }
        Hash h = dest.calculateHash();
        Hash e = existingClient.calculateHash();
        synchronized(this) {
            TunnelPool inbound = _clientInboundPools.get(h);
            TunnelPool outbound = _clientOutboundPools.get(h);
            if (inbound != null || outbound != null) {
                if (_log.shouldWarn()) {_log.warn("Already have alias [" + h.toShortBase32() + "]");}
                return false;
            }
            TunnelPool eInbound = _clientInboundPools.get(e);
            TunnelPool eOutbound = _clientOutboundPools.get(e);
            if (eInbound == null || eOutbound == null) {
                if (_log.shouldWarn()) {_log.warn("Primary not found " + existingClient);}
                return false;
            }
            eInbound.getSettings().getAliases().add(h);
            eOutbound.getSettings().getAliases().add(h);
            TunnelPoolSettings newIn = settings.getInboundSettings();
            TunnelPoolSettings newOut = settings.getOutboundSettings();
            newIn.setAliasOf(e);
            newOut.setAliasOf(e);
            inbound = new AliasedTunnelPool(_context, this, newIn, eInbound);
            outbound = new AliasedTunnelPool(_context, this, newOut, eOutbound);
            _clientInboundPools.put(h, inbound);
            _clientOutboundPools.put(h, outbound);
            inbound.startup();
            outbound.startup();
        }
        if (_log.shouldInfo()) {
            _log.info("Added [" + h.toShortBase32() + "] as alias for [" + e.toShortBase32() + "]");
        }
        return true;
    }

    /**
     * <p>Remove a destination for the same tunnels as another.
     * @since 0.9.21
     */
    public void removeAlias(Destination dest) {
        Hash h = dest.calculateHash();
        synchronized(this) {
            TunnelPool inbound = _clientInboundPools.remove(h);
            if (inbound != null) {
                Hash p = inbound.getSettings().getAliasOf();
                if (p != null) {
                    TunnelPool pri = _clientInboundPools.get(p);
                    if (pri != null) {
                        Set<Hash> aliases = pri.getSettings().getAliases();
                        if (aliases != null) {aliases.remove(h);}
                    }
                }
            }
            TunnelPool outbound = _clientOutboundPools.remove(h);
            if (outbound != null) {
                Hash p = outbound.getSettings().getAliasOf();
                if (p != null) {
                    TunnelPool pri = _clientOutboundPools.get(p);
                    if (pri != null) {
                        Set<Hash> aliases = pri.getSettings().getAliases();
                        if (aliases != null) {aliases.remove(h);}
                    }
                }
            }
        // TODO if primary already vanished...
        }
    }

    /** <p>Property: outbound tunnel startup retries. */
    static final String PROP_OUTBOUND_STARTUP_RETRIES = "router.tunnel.outboundStartupRetries";
    /** <p>Tries to bring up the outbound pool at startup. */
    private static final int DEFAULT_OUTBOUND_STARTUP_RETRIES = 5;

    /**
     * <p>Conditionally start the outbound pool after the inbound pool has at least one tunnel.
     * Retries every 2s; after max attempts, starts unconditionally.
     * This prevents "Destination not reachable (no LeaseSet found)" at startup.
     */
    private static class ConditionalOutboundStartup extends SimpleTimer2.TimedEvent {
        /** <p>The outbound pool being waited on. */
        private final TunnelPool outbound;
        /** <p>The inbound pool paired with it. */
        private final TunnelPool inbound;
        /** <p>The manager owning the pools. */
        private final TunnelPoolManager _mgr;
        /** <p>The client's destination. */
        private final Hash _dest;
        /** <p>Tries allowed before giving up. */
        private final int maxAttempts;
        /** <p>Set to stop waiting early. */
        private volatile boolean _cancelled;
        /** <p>Tries made so far. */
        private int attempts;

        /**
         * <p>Schedule a startup that is abandoned unless the pools are ready in time.
         *
         * @param out the outbound pool to start
         * @param in the inbound pool to wait for
         * @param mgr the pool manager
         * @param context the router context
         * @param dest the client's destination hash
         */
        public ConditionalOutboundStartup(TunnelPool out, TunnelPool in, TunnelPoolManager mgr,
                                          RouterContext context, Hash dest) {
            super(context.simpleTimer2());
            this.outbound = out;
            this.inbound = in;
            this._mgr = mgr;
            this._dest = dest;
            this.maxAttempts = context.getProperty(PROP_OUTBOUND_STARTUP_RETRIES, DEFAULT_OUTBOUND_STARTUP_RETRIES);
        }

        /**
         * <p>Cancel this pending startup, if it hasn't fired yet.
         */
        public void cancelStartup() {
            _cancelled = true;
            cancel();
        }

        /**
         * <p>Start the outbound pool when inbound has tunnels or attempts are exhausted.
         */
        public void timeReached() {
            if (_cancelled) {return;}
            // Synchronize with doRemoveTunnels()/shutdown() so a pool being removed
            // can't be started in the same window it is shut down
            synchronized (_mgr) {
                // The pool may have been removed (and possibly recreated) since this was scheduled
                if (_mgr._clientOutboundPools.get(_dest) != outbound) {return;}
                if (inbound.size() > 0 || ++attempts >= maxAttempts) {
                    _mgr._pendingOutboundStartups.remove(_dest, this);
                    outbound.startup();
                } else {
                    schedule(2000);
                }
            }
        }
    }

    /**
     * <p>Must be called AFTER deregistration by the client manager.
     *
     * @since 0.9.48
     */
    public void removeTunnels(Destination dest) {
        removeTunnels(dest.calculateHash());
    }

    /**
     * <p>This will be called twice, once by the inbound and once by the outbound pool.
     * Synched with {@link #buildTunnels} above.
     * <p>
     * Must be called AFTER deregistration by the client manager.
     * <p>
     * Uses delayed cleanup to allow tunnels to continue operating
     * until they naturally expire. Prevents pool collapse when client disconnects.
     * @param destination the hash of the client whose pools are scheduled for removal; a
     *                    {@code null} hash is ignored
     */
    public synchronized void removeTunnels(Hash destination) {
        if (destination == null) return;
        if (_log.shouldDebug()) {
            _log.debug("Scheduling tunnel pool removal for client [" + destination.toShortBase32() + "]");
        }
        if (_context.clientManager().isLocal(destination)) {
            // race with buildTunnels() on restart of a client
            if (_log.shouldWarn()) {
                _log.warn("Not removing the pool for [" + destination.toShortBase32() + "] -> Client still registered");
            }
            return;
        }

        // Cancel any existing cleanup for this destination
        DelayedPoolCleanup existingCleanup = _pendingCleanups.remove(destination);
        if (existingCleanup != null) {
            existingCleanup.cancelCleanup();
        }

        // Schedule delayed cleanup to allow graceful tunnel expiration
        DelayedPoolCleanup cleanup = new DelayedPoolCleanup(destination);
        _pendingCleanups.put(destination, cleanup);
        _context.simpleTimer2().addEvent(cleanup, POOL_CLEANUP_DELAY_MS);

        if (_log.shouldInfo()) {
            TunnelPool inbound = _clientInboundPools.get(destination);
            TunnelPool outbound = _clientOutboundPools.get(destination);
            int tunnelCount = 0;
            if (inbound != null) tunnelCount += inbound.size();
            if (outbound != null) tunnelCount += outbound.size();
            _log.info("Delayed pool removal for [" + destination.toShortBase32() +
                      "] -> " + tunnelCount + " tunnels expire naturally");
        }
    }

    /**
     * <p>Force immediate removal of a pool - used for router shutdown.
     * @param destination the hash of the client whose pools are dropped immediately; a
     *                    {@code null} hash is ignored
     * @since 0.9.69+
     */
    public synchronized void forceRemoveTunnels(Hash destination) {
        if (destination == null) return;
        // Cancel any pending delayed cleanup
        DelayedPoolCleanup cleanup = _pendingCleanups.remove(destination);
        if (cleanup != null) {cleanup.cancelCleanup();}
        doRemoveTunnels(destination);
    }

    /**
     * <p>Actually perform pool removal.
     * @param destination the hash of the client whose inbound and outbound pools are shut down here
     */
    private synchronized void doRemoveTunnels(Hash destination) {
        if (_log.shouldDebug()) {
            _log.debug("Removing tunnel pool for client [" + destination.toShortBase32() + "]");
        }
        cancelPendingOutboundStartup(destination);
        TunnelPool inbound = _clientInboundPools.remove(destination);
        TunnelPool outbound = _clientOutboundPools.remove(destination);
        if (inbound != null) {
            inbound.shutdown();
            _executor.removePoolState(inbound);
        }
        if (outbound != null) {
            outbound.shutdown();
            _executor.removePoolState(outbound);
        }
        if (_log.shouldInfo()) {
            _log.info("Tunnel pools removed for [" + destination.toShortBase32() + "]");
        }
    }

    /**
     * <p>Delayed cleanup task for pool removal.
     * Allows tunnels to continue operating until they naturally expire.
     * @since 0.9.69+
     */
    private class DelayedPoolCleanup extends SimpleTimer2.TimedEvent {
        /** <p>The client whose pools are being cleaned up. */
        private final Hash _destination;
        /** <p>Set to skip the cleanup. */
        private volatile boolean _cancelled = false;

        /**
         * <p>Remove an unused client pool after the re-registration window expires.
         *
         * @param dest the destination of the pool to remove
         */
        public DelayedPoolCleanup(Hash dest) {super(_context.simpleTimer2()); _destination = dest;}

        /**
         * <p>Mark this cleanup as cancelled.
         */
        public void cancelCleanup() {_cancelled = true;}

        /**
         * <p>Remove the pool if the client did not re-register.
         */
        public void timeReached() {
            if (_cancelled) return;
            _pendingCleanups.remove(_destination);
            // Synchronize with buildTunnels()/removeTunnels() so a client that
            // re-registered during the delay isn't left without pools
            synchronized (TunnelPoolManager.this) {
                // Check if client re-registered during delay
                if (_context.clientManager().isLocal(_destination)) {
                    if (_log.shouldInfo()) {
                        _log.info("Cancelling delayed pool removal -> Client re-registered [" +
                                  _destination.toShortBase32() + "]");
                    }
                    return;
                }
                doRemoveTunnels(_destination);
            }
        }
    }

    /**
     * <p>Queue a recurring test job if appropriate.
     *
     * @param cfg the configuration of the tunnel that just built, whose pool the
     *            test job queues against
     */
    void buildComplete(PooledTunnelCreatorConfig cfg) {
        if (cfg.getLength() > 1 &&
            !_context.router().gracefulShutdownInProgress() &&
            (!disableTunnelTesting() || _context.router().isHidden() ||
             _context.router().getRouterInfo().getAddressCount() <= 0)) {
            // Offer to the batched first-test pump: the buffer absorbs build
            // bursts and one pump job drains them under the in-flight gates,
            // instead of one queue entry (and one drop under the queued cap)
            // per tunnel.
            TestJob.offerFirstTest(_context, cfg, cfg.getTunnelPool());
        }
    }

    /**
     * <p>Report whether periodic tunnel testing is switched off.
     * @return true if tunnel testing is disabled by property, false if it is enabled
     */
    public boolean disableTunnelTesting() {
        if (_context.getProperty(PROP_DISABLE_TUNNEL_TESTING) == null) {return false;}
        else {return _context.getBooleanProperty(PROP_DISABLE_TUNNEL_TESTING);}
    }

    /** <p>Start the tunnel pool manager and build initial tunnels. */
    public synchronized void startup() {
        _isShutdown = false;
        RemoveSlowTunnelsJob._runCount.set(0);
        if (!_executor.isRunning()) {
            I2PThread t = new I2PThread(_executor, "BldExecutor", true);
            t.start();
            _handler.init();
            for (int i = 1; i <= _numHandlerThreads; i++) {
                I2PThread hThread = _handlerThreadNames.i2pThread(_handler, "BldHdlr");
                hThread.start();
                _handlerThreads.add(hThread);
            }
        }

        // Start INBOUND exploratory FIRST - outbound build replies need inbound tunnels
        // to receive the reply message. Starting outbound before inbound guarantees
        // initial outbound builds will fail (no reply path exists yet).
        _inboundExploratory.startup();
        new SimpleTimer2.TimedEvent(_context.simpleTimer2(), 2*1000L) {
            /**
             * <p>Start the outbound exploratory pool.
             */
            @Override
            public void timeReached() {
                _outboundExploratory.startup();
            }
        };

        // try to build up longer tunnels
        _context.jobQueue().addJob(new BootstrapPool(_context, this, _outboundExploratory));
        _context.jobQueue().addJob(new BootstrapPool(_context, this, _inboundExploratory));
        if (!_context.getBooleanProperty("router.tunnel.disableSlowTunnelRemoval")) {
            _context.jobQueue().addJob(new RemoveSlowTunnelsJob(_context, this));
        }
        _context.jobQueue().addJob(new FastTierProbeJob(_context, this));
    }

    /**
     * <p>Background reachability probe over the peers a client pool would
     * provisionally use as a first hop.
     * <p>Selection samples a bounded slice of the high-capacity tier
     * ({@link net.i2p.router.peermanager.ProfileOrganizer#maxCandidateSample}),
     * so an unconnectable peer can sit in that tier indefinitely and be drawn
     * into builds that fail at the first hop. Nothing else records
     * reachability cheaply: send-failure strikes only accumulate on tunnels
     * already in use, and a peer that never answers produces no reply to
     * blame. This job supplies that missing signal by pre-connecting to a
     * bounded slice and letting
     * {@code TunnelPeerSelector.PreConnectFailJob} record whatever fails as a
     * failed first hop. It does not evict: a probe is a measurement we asked
     * for, not a build the peer was asked to join.
     * <p>Sweep, pause, sweep: each pass probes at most
     * {@link #PROBE_BATCH} peers and then waits {@link #PROBE_INTERVAL}, so the
     * whole tier is covered over several passes without a burst of outbound
     * traffic. Only peers we are not already talking to are probed — a peer
     * with recent successful traffic has fresh evidence already, and probing
     * it would spend the budget re-confirming what we know.
     *
     * @since 0.9.71+
     */
    static class FastTierProbeJob extends JobImpl {
        /** <p>The manager whose pools are tested. */
        private final TunnelPoolManager _mgr;
        /** <p>Peers probed per pass. Bounds the burst so a pass is not a flood. */
        static final int PROBE_BATCH = 128;
        /** <p>Delay between passes, giving the probed slice time to be used or fail. */
        static final long PROBE_INTERVAL = 10 * 60 * 1000L;
        /** <p>Wait before the first pass, so startup builds are not competing with it. */
        private static final long STARTUP_DELAY = 5 * 60 * 1000L;
        /**
         * <p>A peer we have built through this recently needs no probe.
         * <p>Deliberately generous, and comfortably wider than one build cycle:
         * a peer we are already successfully sending through is confirmed for
         * as long as that keeps being true, so the only peers worth spending
         * budget on are the idle ones the sweep exists to find. A narrow window
         * would re-probe the peers working hardest, which is where the budget
         * is least useful.
         * <p>Widening this constant reduces coverage. It widens the skip set,
         * not the probe set — so it is only safe because the test below keys on
         * our own send successes rather than on incidental inbound traffic.
         */
        static final long RECENTLY_ACTIVE_MS = 10 * 60 * 1000L;

        /** <p>Uptime before which the sweep runs at its faster cadence. */
        static final long FAST_WINDOW_MS = 4 * 60 * 60 * 1000L;
        /** <p>Peers per pass while young, when nothing has been measured yet. */
        static final int PROBE_BATCH_FAST = 256;
        /** <p>Peers per pass once the fast window has passed. */
        static final int PROBE_BATCH_STEADY = 128;
        /**
         * <p>Wall clock wanted for one pass over the whole tier, while young.
         * <p>A young router has measured nothing, so the tier is unpopulated
         * with first-hop latency and nothing can be judged until it is covered.
         * Twenty minutes reaches a full sweep quickly without turning the probe
         * into a sustained flood: probes carry establishment cost and the
         * failures that come with it, and those failures are what demote peers.
         */
        static final long FAST_PASS_TARGET_MS = 20 * 60 * 1000L;
        /** <p>Wall clock wanted for one pass once steady. Matches the original cadence. */
        static final long STEADY_PASS_TARGET_MS = 75 * 60 * 1000L;
        /** <p>Floor on the gap between passes regardless of band size. */
        static final long MIN_PROBE_INTERVAL_MS = 60 * 1000L;
        /** <p>Ceiling on the gap between passes, so coverage never stops refreshing. */
        static final long MAX_PROBE_INTERVAL_MS = 15 * 60 * 1000L;

        /**
         * <p>Peers to probe per pass, based on how much of the profile is still
         * unmeasured.
         *
         * @param uptimeMs router uptime in ms
         * @return the batch size for the next pass
         * @since 0.9.71+
         */
        static int probeBatchFor(long uptimeMs) {
            return uptimeMs < FAST_WINDOW_MS ? PROBE_BATCH_FAST : PROBE_BATCH_STEADY;
        }

        /**
         * <p>Gap between passes, derived from the tier size so a full sweep takes a
         * predictable wall-clock time whatever the population.
         * <p>Computing the interval from {@code targetPass * batch / bandSize}
         * rather than fixing it means the same cadence holds at 200 peers or
         * 2000: a small tier is not over-probed and a large one is not starved.
         * Clamped so a very small or very large band cannot produce an absurd
         * interval.
         *
         * @param uptimeMs router uptime in ms
         * @param bandSize how many peers are selectable, non-negative
         * @param batch    peers per pass, must be positive
         * @return the delay until the next pass, in ms
         * @since 0.9.71+
         */
        static long probeIntervalFor(long uptimeMs, int bandSize, int batch) {
            long target = (uptimeMs < FAST_WINDOW_MS) ? FAST_PASS_TARGET_MS : STEADY_PASS_TARGET_MS;
            if (bandSize <= 0 || batch <= 0) {return MAX_PROBE_INTERVAL_MS;}
            long passes = (bandSize + batch - 1) / batch;
            long interval = target / Math.max(1L, passes);
            if (interval < MIN_PROBE_INTERVAL_MS) {return MIN_PROBE_INTERVAL_MS;}
            if (interval > MAX_PROBE_INTERVAL_MS) {return MAX_PROBE_INTERVAL_MS;}
            return interval;
        }

        /**
         * <p>Probe whether fast-tier peers are reachable, shortly after startup.
         *
         * @param ctx the router context
         * @param mgr the pool manager this job reports reachability to
         */
        FastTierProbeJob(RouterContext ctx, TunnelPoolManager mgr) {
            super(ctx);
            _mgr = mgr;
            getTiming().setStartAfter(ctx.clock().now() + STARTUP_DELAY);
        }

        @Override
        public String getName() {return "Fast Tier Reachability Probe";}

        @Override
        public void runJob() {
            if (_mgr.isShutdown()) {return;}
            // Enabled unless explicitly disabled: getBooleanProperty() is false
            // when unset, which would switch the sweep off by default.
            if (!Boolean.parseBoolean(getContext().getProperty("router.tunnel.probeFastTier", "true"))) {return;}
            if (!Boolean.parseBoolean(getContext().getProperty(ClientPeerSelector.PROP_PRECONNECT_OPTIMIZE, "true"))) {return;}
            long uptime = getContext().router().getUptime();
            int batch = probeBatchFor(uptime);
            int bandSize = getContext().profileOrganizer().getHighCapPeerCount();
            long interval = probeIntervalFor(uptime, bandSize, batch);
            try {
                int probed = probeBatch(batch);
                getContext().statManager().addRateData("tunnel.fastTierProbe", probed);
                if (_mgr._log.shouldDebug()) {
                    _mgr._log.debug("Fast tier probe pass: " + probed + " of " + batch +
                                    " slots used, band: " + bandSize + ", next in " +
                                    DataHelper.formatDuration(interval));
                }
            } catch (RuntimeException re) {
                _mgr._log.error("Fast tier probe pass failed", re);
            } finally {
                // Reschedule even after a failure, so one bad pass does not end
                // reachability monitoring for the life of the process.
                getTiming().setStartAfter(getContext().clock().now() + interval);
                getContext().jobQueue().addJob(this);
            }
        }

        /**
         * <p>Probe one bounded slice of the provisionally-selectable fast tier.
         * <p>Selection asks for {@code howMany} candidates through the same
         * {@code selectHighCapacityPeers} entry point, so the population here is
         * exactly the one a client pool would draw from — not the whole tier.
         * Asking for more than the batch size and then filtering by recent
         * activity is what makes the pass fill its budget instead of coming
         * back nearly empty once busy peers are excluded.
         *
         * @param batch the maximum number of peers to probe in this pass
         * @return how many peers were actually probed
         */
        private int probeBatch(int batch) {
            RouterContext ctx = getContext();
            Set<Hash> candidates = new HashSet<>(batch * 2);
            // Oversample so that filtering out recently-active peers still
            // leaves a full batch; the selector's own cap is what it is because
            // it is drawn once per build, not because the pool is this small.
            ctx.profileOrganizer().selectHighCapacityPeers(batch * 2, null, candidates);
            if (candidates.isEmpty()) {
                // No high-capacity peers yet (early startup); fall back to the
                // fast tier so the sweep still covers whatever is selectable.
                ctx.profileOrganizer().selectFastPeers(batch * 2, null, candidates);
            }
            if (candidates.isEmpty()) {return 0;}
            long now = ctx.clock().now();
            int probed = 0;
            for (Hash peer : candidates) {
                if (probed >= batch) {break;}
                if (isRecentlyActive(ctx, peer, now)) {continue;}
                TunnelPeerSelector.preConnectTo(ctx, peer);
                ClientPeerSelector.recordPreConnect(peer, now);
                probed++;
            }
            return probed;
        }

        /**
         * <p>Whether this peer has traffic recent enough that probing adds nothing.
         * <p>Only our own successful sends count. Inbound hearing is deliberately
         * ignored: {@link PeerProfile#getLastHeardFrom} advances on DHT replies,
         * explore traffic and transit acknowledgments, so it marks most of the
         * tier as recently active without ever showing the peer works as a first
         * hop. Keying on it made a 2 minute window behave like a much longer one
         * and left a pass probing 33 peers out of a 128 budget.
         *
         * @param ctx the router context
         * @param peer the peer to test
         * @param now current time in ms
         * @return true if recent traffic means we should skip probing
         */
        static boolean isRecentlyActive(RouterContext ctx, Hash peer, long now) {
            PeerProfile profile = ctx.profileOrganizer().getProfile(peer);
            if (profile == null) {return true;}
            long lastSuccess = profile.getLastSendSuccessful();
            return lastSuccess > 0 && now - lastSuccess < RECENTLY_ACTIVE_MS;
        }
    }

    /**
     * <p>Tuned by Tuner — min 2, max 8.
     * @return number of build handler threads
     */
    public static int getBuildHandlerThreads() { return _numHandlerThreads; }
    /**
     * <p>The number of build handler threads.
     * @param val thread count (clamped 2-8)
     */
    public static void setBuildHandlerThreads(int val) {
        _numHandlerThreads = Math.max(2, Math.min(8, val));
    }

    /**
     * <p>Actual number of running BuildHandler threads.
     * May differ from {@link #getBuildHandlerThreads} if threads
     * were interrupted or failed to start.
     * @return current build handler thread count
     * @since 0.9.70+
     */
    public int getBuildHandlerThreadCount() { return _handlerThreads.size(); }

    /**
     * <p>Dynamically adjust BuildHandler thread count to match target.
     * @param target desired thread count
     * @since 0.9.70+
     */
    public synchronized void adjustBuildHandlerThreads(int target) {
        if (_isShutdown || _handlerThreads == null)
            return;
        int current = _handlerThreads.size();
        if (target > current) {
            for (int i = current; i < target; i++) {
                I2PThread hThread = _handlerThreadNames.i2pThread(_handler, "BldHdlr");
                hThread.start();
                _handlerThreads.add(hThread);
            }
        } else if (target < current) {
            for (int i = current - 1; i >= target; i--) {
                I2PThread hThread = _handlerThreads.remove(i);
                hThread.interrupt();
            }
        }
        // Keep the tunable in sync with the actual thread count
        _numHandlerThreads = _handlerThreads.size();
    }

    /** <p>Builds tunnels for a pool that never came up. */
    private static class BootstrapPool extends JobImpl {
        /** <p>The manager owning the pool. */
        private final TunnelPoolManager _mgr;
        /** <p>The pool being bootstrapped. */
        private final TunnelPool _pool;
        /** <p>Bootstrap attempts are 10 seconds apart. */
        private static final long BOOTSTRAP_INTERVAL_MS = 10_000L; // 10s between bootstrap attempts
        /** <p>Tunnels that end the bootstrap pass. */
        private static final int MIN_BOOTSTRAP_TUNNELS = 2; // Minimum tunnels before stopping bootstrap

        /**
         * <p>Build bootstrap tunnels for exploratory pools after the startup delay.
         * For exploratory pools, builds 2-hop tunnels (not zero-hop) to provide
         * usable reply paths. Reschedules until pool has sufficient tunnels.
         *
         * @param ctx the router context
         * @param mgr the pool manager
         * @param pool the pool to bootstrap
         */
        public BootstrapPool(RouterContext ctx, TunnelPoolManager mgr, TunnelPool pool) {
            super(ctx);
            _mgr = mgr;
            _pool = pool;
            getTiming().setStartAfter(ctx.clock().now() + 5*1000);
        }
        /**
         * <p>The name of this job, as it appears in job statistics.
         * @return the job name
         */
        public String getName() { return "Bootstrap Tunnel Pool"; }
        /**
         * <p>Build bootstrap tunnels for the pool.
         * Reschedules if the pool still needs more tunnels.
         */
        public void runJob() {
            if (_mgr.isShutdown()) {
                return;
            }
            boolean built = false;
            if (_pool.getSettings().isExploratory()) {
                built = _pool.buildBootstrapTunnels();
            } else {
                built = _pool.buildFallback();
            }
            // Reschedule if we built something or if pool still needs tunnels
            int usable = _pool.getValidTunnelCount();
            RouterContext ctx = getContext();
            if (built || usable < MIN_BOOTSTRAP_TUNNELS) {
                getTiming().setStartAfter(ctx.clock().now() + BOOTSTRAP_INTERVAL_MS);
                ctx.jobQueue().addJob(this);
            } else {
                Log log = ctx.logManager().getLog(BootstrapPool.class);
                if (log.shouldInfo()) {
                    log.info("Bootstrap complete for " + _pool + " (usable: " + usable + ")");
                }
            }
        }
    }

    /** <p>Periodically drops tunnels that fail the latency test. */
    private static class RemoveSlowTunnelsJob extends JobImpl {
        /** <p>The manager whose pools are checked. */
        private final TunnelPoolManager _mgr;
        /** <p>The first pass runs 90 seconds after startup. */
        private static final long STARTUP_DELAY = 90*1000L; // 90s after startup
        /** <p>Passes run so far. */
        private static final AtomicInteger _runCount = new AtomicInteger(0);

        /**
         * <p>Remove slow tunnels periodically, starting after the startup delay.
         *
         * @param ctx the router context
         * @param mgr the pool manager
         */
        public RemoveSlowTunnelsJob(RouterContext ctx, TunnelPoolManager mgr) {
            super(ctx);
            _mgr = mgr;
            getTiming().setStartAfter(ctx.clock().now() + STARTUP_DELAY);
        }

        /**
         * <p>The name of this job, as it appears in job statistics.
         * @return the job name
         */
        public String getName() { return "Remove Slow Tunnels Job"; }

        /**
         * <p>Remove slow tunnels and reschedule.
         * Per-pool cost is bounded by {@link TunnelPool#ensureSufficientTunnels}
         * gates; this job itself runs on the configured interval (default 60s).
         * No global collapse bypass: recovery paths (ExpireJob, buildComplete,
         * emergency) already handle collapsed pools per-pool.
         */
        public void runJob() {
            if (_mgr.isShutdown()) {
                if (_mgr._log.shouldInfo())
                    _mgr._log.info("Remove Slow Tunnels Job: Manager is shutdown -> Job not rescheduled");
                return;
            }
            if (_mgr._context.getBooleanProperty("router.tunnel.disableSlowTunnelRemoval")) {
                if (_mgr._log.shouldInfo())
                    _mgr._log.info("Remove Slow Tunnels Job: Disabled via router.tunnel.disableSlowTunnelRemoval");
                return;
            }
            if (_mgr._log.shouldInfo())
                _mgr._log.info("Remove Slow Tunnels Job starting");

            long startTime = System.currentTimeMillis();
            boolean didRemove = false;
            try {
                // Prune excess tunnels to stay within budget (configuration quantity)
                // This ensures we don't accumulate way more tunnels than configured
                _mgr.pruneAllPools();
                didRemove = _mgr.replaceSlowTunnels();
                // Proactive tunnel prebuild: ensure each pool has sufficient tunnels
                // before current ones expire.  This runs every 30-120s.
                List<TunnelPool> pools = new ArrayList<>();
                _mgr.listPools(pools);
                for (TunnelPool pool : pools) {
                    if (pool != null && pool.isAlive()) {
                        pool.ensureSufficientTunnels();
                    }
                }
            } catch (Exception e) {
                if (_mgr._log.shouldWarn())
                    _mgr._log.warn("Replacing slow tunnels failed -> Trying again on next pass" +
                                  Log.errorWords(e));
            }
            long duration = System.currentTimeMillis() - startTime;

            if (_mgr.isShutdown()) {
                if (_mgr._log.shouldInfo())
                    _mgr._log.info("Remove Slow Tunnels Job: Manager shutdown after run -> Job not rescheduled");
                return;
            }

            // Schedule LeaseSet refresh after delay to allow new tunnels to build
            if (didRemove) {
                _mgr._context.jobQueue().addJob(new RefreshLeaseSetsJob(_mgr._context, _mgr));
            }

            // Diagnostic logging
            int runNum = _runCount.incrementAndGet();
            if (_mgr._log.shouldInfo())
                _mgr._log.info("RemoveSlowTunnelsJob run #" + runNum + " completed in " + duration + "ms");

            // Use configurable interval (default 60s), increase if queue is overloaded
            long interval = _mgr._context.getProperty(PROP_SLOW_TUNNEL_INTERVAL, DEFAULT_RUN_INTERVAL_MS);
            int maxWaiting = _mgr._context.getProperty("router.maxWaitingJobs", 750);
            int readyCount = _mgr._context.jobQueue().getReadyCount();
            long maxLag = _mgr._context.jobQueue().getMaxLag();
            long avgLag = _mgr._context.jobQueue().getAvgLag();
            // If queue overloaded, increase interval to reduce load.
            // getMaxLag()/getAvgLag() are in milliseconds (see JobQueue),
            // so use a >= 500ms threshold like the rest of the router
            if (readyCount > maxWaiting || maxLag >= 500 || avgLag >= 500) {
                interval = 2 * 60 * 1000L; // 2m
                if (_mgr._log.shouldWarn()) {
                    _mgr._log.warn("Job queue overloaded -> Increasing the interval to 2m"
                                   + "\n* Ready jobs: " + readyCount + " * Max lag: " + DataHelper.formatDuration(maxLag)
                                   + " * Average lag: " + DataHelper.formatDuration(avgLag));
                }
            }
            if (_mgr._log.shouldInfo())
                _mgr._log.info("Remove Slow Tunnels Job -> Requeueing in " + DataHelper.formatDuration(interval));
            long start = _mgr._context.clock().now();
            requeue(interval);
            long after = _mgr._context.clock().now();
            if (_mgr._log.shouldInfo())
                _mgr._log.info("Remove Slow Tunnels Job -> Requeue took " + DataHelper.formatDuration(after - start)
                               + " * Next run in " + DataHelper.formatDuration(interval));
        }
    }

    /**
     * <p>Job to refresh LeaseSets after slow tunnel removal.
     * Runs ~15s after RemoveSlowTunnelsJob to allow new tunnels to build.
     * Triggers client-side LeaseSet signing which flows through
     * RepublishLeaseSetJob for NetDB publication.
     */
    private static class RefreshLeaseSetsJob extends JobImpl {
        /** <p>The manager whose lease sets are refreshed. */
        private final TunnelPoolManager _mgr;

        /**
         * <p>Refresh the lease sets after slow tunnels are removed.
         *
         * @param ctx the router context
         * @param mgr the pool manager
         */
        public RefreshLeaseSetsJob(RouterContext ctx, TunnelPoolManager mgr) {
            super(ctx);
            _mgr = mgr;
            getTiming().setStartAfter(ctx.clock().now() + REFRESH_DELAY_AFTER_REMOVAL);
        }

        /**
         * <p>The name of this job, as it appears in job statistics.
         * @return the job name
         */
        public String getName() { return "Refresh LeaseSets Job"; }

        /**
         * <p>Refresh lease sets after slow tunnel removal.
         */
        public void runJob() {
            if (_mgr.isShutdown()) {
                return;
            }
            if (_mgr._log.shouldInfo()) {
                _mgr._log.info("Running Refresh LeaseSets Job");
            }
            List<TunnelPool> pools = new ArrayList<>();
            _mgr.listPools(pools);
            for (TunnelPool pool : pools) {
                if (_mgr.isShutdown()) {
                    return;
                }
                if (pool != null && pool.getSettings().isInbound() && !pool.getSettings().isExploratory()) {
                    pool.refreshLeaseSet();
                }
            }
        }
    }

    /**
     * <p>May the slow-tunnel pass touch a pool at all?
     * <p>Server (inbound client) pools are out: their latency does not affect our own
     * sends, and expiring one early costs a LeaseSet republish and a connectivity gap
     * on the hosted destination. Those tunnels are removed by {@link
     * TunnelPool#pruneExcessTunnels()} and by natural expiry instead. An inbound
     * <em>exploratory</em> pool is in - it carries our own lookups, so its latency is
     * ours - and every outbound pool is in.
     * <p>The predicate decides two things at once: which pools the threshold is
     * measured over, and which pools the removal pass visits. It used to be written
     * only at the second site, so the threshold was an average over a population that
     * included tunnels the pass would never compare it against.
     *
     * @param inbound true for a pool whose tunnels carry traffic to us
     * @param exploratory true for a pool built for our own lookups rather than for a
     *                    hosted destination
     * @return true when the pool's tunnels may be scheduled for early expiry
     * @since 0.9.72+
     */
    static boolean poolIsReplaceable(boolean inbound, boolean exploratory) {
        return !inbound || exploratory;
    }

    /**
     * <p>Pure decision: the latency threshold for a pass with no configured value.
     * <p>The old rule was {@code max(average, 10s)}, and the 10s floor decided every
     * case: measured over three log rotations the pass reported an average latency of
     * 1,161-1,500ms and replaced nothing, because nothing in the pool was anywhere
     * near 10s, while the streams on those tunnels were paying a 1.2-2.1s round trip
     * and a bulk transfer held 40 KB/s on a path that had carried 80 messages of
     * window. A fixed floor says what a slow tunnel is on a router built in 2011, not
     * on this path today.
     * <p>Derive it from the pool instead: a tunnel is slow when it is
     * {@link #SLOW_THRESHOLD_AVG_MULTIPLIER}x the average, or
     * {@link #slowTunnelSpreadMs(int)} slower than the fastest tunnel in the set. The
     * two are alternatives, so the threshold is the lower of them - taking the higher
     * made the spread test unreachable whenever the average was high, which is the
     * uniformly-slow case the spread exists to cover. Both are floored at
     * {@link #SLOW_THRESHOLD_FLOOR_MS}, under which the gap between two tunnels is
     * test jitter rather than a slower path and replacing is churn bought for nothing.
     *
     * @param avgLatencyMs average latency of the pools this pass may modify, ms, &gt; 0
     * @param minLatencyMs fastest tunnel latency in them, ms, 0 when unmeasured
     * @return the threshold in ms, never below {@link #SLOW_THRESHOLD_FLOOR_MS}
     * @since 0.9.72+
     */
    static long derivedSlowTunnelThresholdMs(double avgLatencyMs, int minLatencyMs) {
        long fromAvg = Math.round(Math.max(0, avgLatencyMs) * SLOW_THRESHOLD_AVG_MULTIPLIER);
        long fromSpread = slowTunnelSpreadMs(minLatencyMs);
        // An unmeasured minimum contributes no spread, and a threshold must not be
        // invented out of the zero that stands in for it.
        long either = fromSpread > 0 ? Math.min(fromAvg, fromSpread) : fromAvg;
        return Math.max(SLOW_THRESHOLD_FLOOR_MS, either);
    }

    /**
     * <p>Pure decision: the latency at which a tunnel counts as slow inside one pool,
     * measured against that pool's own fastest tunnel.
     * <p>The spread grows with the pool's fastest tunnel, between
     * {@link #SLOW_THRESHOLD_SPREAD_MIN_MS} and {@link #SLOW_THRESHOLD_SPREAD_MAX_MS}.
     * A fixed spread is wrong at both ends: 3s above a 145ms tunnel calls a 2.2s
     * tunnel normal, while a small spread above a 2s tunnel replaces tunnels that are
     * inside the jitter of a path the whole pool is on.
     *
     * @param minLatencyMs fastest tunnel latency in the set, ms, 0 or less when
     *                     nothing in it is measured
     * @return the absolute latency that counts as slow, 0 when there is no minimum to
     *         measure a spread from
     * @since 0.9.72+
     */
    static long slowTunnelSpreadMs(int minLatencyMs) {
        if (minLatencyMs <= 0) {
            return 0;
        }
        long spread = Math.max(SLOW_THRESHOLD_SPREAD_MIN_MS,
                               Math.min(SLOW_THRESHOLD_SPREAD_MAX_MS,
                                        (long) SLOW_THRESHOLD_SPREAD_MULTIPLIER * minLatencyMs));
        return minLatencyMs + spread;
    }

    /**
     * <p>Pure decision: the threshold one pool is judged against.
     * <p>The pass used to measure one average and one minimum across every pool it may
     * modify and apply the resulting number to every tunnel in every one of them. That
     * compares a candidate against tunnels it is not an alternative to: a pool whose
     * own fastest tunnel answers in 170ms carries a slower path at 2.2s even when
     * another pool, uniformly slow, drags the shared average up until the shared
     * threshold sits above it.
     * <p>So a pool is judged by whichever bar is lower, its own or the shared one. Its
     * own can only tighten the pass - a pool with nothing fast in it derives a
     * threshold at or above the shared one and keeps it - and a pool too thinly
     * measured to have an average of its own keeps the shared one rather than being
     * judged on one test result.
     *
     * @param globalThresholdMs the threshold measured across every pool, ms
     * @param poolAvgMs average latency of this pool's measured tunnels, ms, or -1 when
     *                  it has none
     * @param poolMinMs fastest measured tunnel in this pool, ms, 0 when unmeasured
     * @param measured how many of this pool's tunnels carry a latency measurement
     * @return the threshold for this pool, ms, never above the shared one
     * @since 0.9.72+
     */
    static long poolSlowTunnelThresholdMs(long globalThresholdMs, double poolAvgMs,
                                          int poolMinMs, int measured) {
        if (measured < SLOW_THRESHOLD_POOL_SAMPLES || poolAvgMs <= 0) {
            return globalThresholdMs;
        }
        return Math.min(globalThresholdMs, derivedSlowTunnelThresholdMs(poolAvgMs, poolMinMs));
    }

    /**
     * <p>Walk one pool's tunnels once and report what was measured: how many carry a
     * latency, their sum, and the fastest of them. The sum and the count are returned
     * apart from the average so the caller can add pools together instead of averaging
     * each pool's average, which weights a pool by nothing but its existence.
     *
     * @param pool the pool to measure
     * @return {@code {count, sum, fastest}}, with a count of 0 and a fastest of
     *         {@link Integer#MAX_VALUE} when nothing in the pool is measured
     */
    private static long[] latencyStats(TunnelPool pool) {
        long sum = 0;
        int count = 0;
        int fastest = Integer.MAX_VALUE;
        for (TunnelInfo info : pool.listTunnels()) {
            int lat = tunnelLatencyMs(info);
            if (lat > 0) {
                sum += lat;
                count++;
                if (lat < fastest) fastest = lat;
            }
        }
        return new long[] {count, sum, fastest};
    }

    /**
     * <p>A tunnel's latency as this pass judges it: the average of its tests once it
     * has enough of them, its most recent result before that. One test is all a
     * freshly built tunnel offers; the pass uses it only to ask for a faster test,
     * never to schedule an expiry.
     *
     * @param info the tunnel to read
     * @return the latency in ms, or -1 when unmeasured
     */
    private static int tunnelLatencyMs(TunnelInfo info) {
        if (info instanceof PooledTunnelCreatorConfig) {
            PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
            return cfg.hasEnoughLatencyTests() ? cfg.getAverageLatency() : cfg.getLastLatency();
        }
        return info.getLastLatency();
    }

    /**
     * <p>Whether a tunnel moved real traffic inside the window in which the slow-tunnel
     * pass is about to cut it off.
     * <p>A streaming connection is bound to one tunnel for its whole life: expiring that
     * tunnel does not hand the transfer to a faster one, it ends the transfer, and the
     * bytes in flight are retransmitted or lost. The window is the pass's own early
     * expiry delay, so the rule is self-consistent - a tunnel that has carried bytes
     * since the pass would have cut it is a tunnel still carrying them when the cut
     * lands. Measured on a live router during one 46 MB proxy fetch: 24 tunnels were
     * scheduled for early expiry while the fetch ran, 2 of them in the HTTP proxy's own
     * pool, and the same fetch retransmitted 46.7% of its bytes.
     * <p>This is the same proof the pool already accepts elsewhere - traffic that
     * actually moved is stronger evidence than a test round - as {@link
     * TunnelPool#clearFailingOnTraffic()} and the in-use protection in the prune sweep
     * both decide on.
     * <p>Measured on a live router: the pass scheduled 657 tunnels for early expiry in
     * 109 minutes, and one 46 MB proxy fetch retransmitted 46.7% of its bytes. Asked only
     * of a tunnel already judged slow, the rule kept 231 tunnels in 55 minutes while the
     * pass still cut 281 - and on 148 of the kept ones the last byte had moved less than
     * 10 seconds before the pass ran, so the cut would have landed mid-transfer.
     *
     * @param lastTrafficMs when the tunnel last carried verified traffic, 0 if never
     * @param now the current time in ms, from the router's clock
     * @param windowMs the early-expiry delay this pass schedules, in ms, from {@link
     *                 TunnelPool#getPruneEarlyExpiry(net.i2p.router.RouterContext)}
     * @return true to leave the tunnel in place for this pass
     * @since 0.9.72+
     */
    static boolean carriesTrafficInsideExpiryWindow(long lastTrafficMs, long now, long windowMs) {
        return lastTrafficMs > 0 && now - lastTrafficMs < Math.max(0, windowMs);
    }

    /**
     * <p>What the slow-tunnel pass does with one tunnel it is allowed to remove.
     *
     * @see #slowTunnelAction(PooledTunnelCreatorConfig, long, long, long)
     * @since 0.9.72+
     */
    enum SlowTunnelAction {
        /** <p>Slow, measured, idle - schedule the early expiry that replaces it. */
        REMOVE,
        /** <p>Slow, but a transfer is riding it - leave it in place this pass. */
        KEEP_IN_USE,
        /** <p>Too few latency tests to judge - ask for a faster test instead. */
        TEST_SOON,
        /** <p>Nothing this pass can do with this tunnel. */
        NONE
    }

    /**
     * <p>Decides one tunnel of the slow-tunnel pass: replace it, leave it alone because
     * a transfer is using it, ask for a latency test, or do nothing.
     * <p>The in-use question is asked only of a tunnel the pass has already decided to
     * replace. Asked earlier, as it was first, it fired for every busy tunnel in a pool
     * that happened to be over budget: measured over 55 minutes of a live router, 1,050
     * tunnels were reported as kept for a transfer when only 231 of them were slower than
     * the 1,500ms floor, 458 were faster than it, and 361 had never been tested at all.
     * Worse, it then skipped the expedited-test request those 361 were the candidates
     * for, so on a busy router a tunnel that carries traffic never becomes measurable and
     * the pass loses the ability to judge it. Asking for a test cannot harm a transfer,
     * so a busy tunnel is still owed one.
     *
     * @param cfg the tunnel being judged, with at least two hops
     * @param thresholdMs the latency above which this pool calls a tunnel slow, in ms
     * @param now the current time in ms, from the router's clock
     * @param windowMs the early-expiry delay this pass schedules, in ms
     * @return what to do with the tunnel, never null
     * @since 0.9.72+
     */
    static SlowTunnelAction slowTunnelAction(PooledTunnelCreatorConfig cfg, long thresholdMs,
                                             long now, long windowMs) {
        // Use average latency, require at least 3 tests before removal
        if (cfg.hasEnoughLatencyTests()) {
            if (cfg.getAverageLatency() <= thresholdMs) return SlowTunnelAction.NONE;
            // A stream is bound to one tunnel for its whole life, so cutting a tunnel
            // that is carrying bytes does not move that transfer to a faster tunnel -
            // it ends the transfer.
            return carriesTrafficInsideExpiryWindow(cfg.getLastRealTraffic(), now, windowMs)
                   ? SlowTunnelAction.KEEP_IN_USE : SlowTunnelAction.REMOVE;
        }
        // Only mark for expedited test if significantly over threshold AND no 3 tests yet
        return cfg.getLastLatency() > thresholdMs * 1.5d ? SlowTunnelAction.TEST_SOON
                                                        : SlowTunnelAction.NONE;
    }

    /**
     * <p>The tunnel ID at the gateway end of a pool's tunnel - the end that has one.
     * <p>An inbound tunnel starts at its gateway, so the receive ID of hop 0 names it. An
     * outbound tunnel ends at its gateway, and the ID that peer knows the tunnel by is the
     * send ID of hop 0; reading the receive ID there returns null, which is what every
     * client-pool row of the slow-tunnel pass printed. The prune sweep reads the pair of
     * IDs this way already.
     *
     * @param pool the pool the tunnel belongs to, for its direction
     * @param info the tunnel to name
     * @return the gateway's tunnel ID, or null if the tunnel has none
     * @since 0.9.72+
     */
    static TunnelId gatewayTunnelId(TunnelPool pool, TunnelInfo info) {
        return pool.getSettings().isInbound() ? info.getReceiveTunnelId(0) : info.getSendTunnelId(0);
    }

    /**
     * <p>Find and remove tunnels exceeding the latency threshold.
     * Does not blame peers for the removal.
     * Removes all such tunnels per pool if pool has more tunnels than configured quantity,
     * but won't go below the configured quantity.
     * The threshold is the configured property (in ms) when it is set, or the value
     * derived from the latency of the pools this pass may modify - see {@link
     * #derivedSlowTunnelThresholdMs(double, int)}.
     *
     * @return true if any tunnel was scheduled for early expiry - a candidate that was
     *         already on its way out is not a removal
     * @since 0.9.69+
     */
    public boolean replaceSlowTunnels() {
        List<TunnelPool> pools = new ArrayList<>();
        listPools(pools);
        boolean didRemove = false;
        // Tunnels this pass scheduled for early expiry, across every pool - the
        // other half of the measurement, beside the latency that caused it.
        int scheduled = 0;
        // Pools that newly scheduled something, and the tunnels an earlier pass had
        // already put on their way out. The pass reports one row for both, because
        // the same decision repeated across pools is one finding, not one per pool.
        int scheduledPools = 0;
        int alreadyExpiring = 0;
        // Tunnels this pass found slow and left alone because a transfer is riding
        // them, counted apart because it is the other decision the pass makes.
        int keptInUse = 0;
        // How far ahead this pass schedules an expiry. A tunnel that has moved bytes
        // inside that window is in the middle of a transfer, and cutting it is not a
        // reroute - see carriesTrafficInsideExpiryWindow().
        long pruneDelay = TunnelPool.getPruneEarlyExpiry(_context);

        // First pass: measure the latency of the pools this pass may modify - per pool
        // as well as across them. The shared figure is the backstop every pool is
        // capped by; the per-pool figure is the bar a candidate is actually compared
        // against, because a tunnel is only slow relative to what it could be.
        Map<TunnelPool, long[]> statsByPool = new IdentityHashMap<>(pools.size() * 2);
        long totalLatency = 0;
        int latencyCount = 0;
        int minLatency = Integer.MAX_VALUE;
        for (TunnelPool pool : pools) {
            if (pool == null) continue;
            // The threshold is a decision about the pools this pass may modify, so it
            // is measured over those pools alone. Server pools were in the average as
            // well, and their latency is not what the pass is comparing a candidate
            // against - see poolIsReplaceable().
            if (!poolIsReplaceable(pool.getSettings().isInbound(), pool.getSettings().isExploratory())) {
                continue;
            }
            try {
                long[] stats = latencyStats(pool);
                int count = (int) stats[0];
                if (count == 0) continue;
                statsByPool.put(pool, stats);
                totalLatency += stats[1];
                latencyCount += count;
                if (stats[2] < minLatency) minLatency = (int) stats[2];
            } catch (Exception e) {
                // Pool might have been shut down between listPools() and now
            }
        }

        double avg = latencyCount > 0 ? (double) totalLatency / latencyCount : -1;
        if (avg <= 0) {
            if (_log.shouldWarn())
                _log.warn("Replacing slow tunnels -> No latency data available");
            return false;
        }
        // The number the threshold is about to be derived from, recorded rather than
        // only logged - see the registrations.
        _context.statManager().addRateData("tunnel.slowTunnelAvgLatency", (long) avg);

        // Ensure we have a valid minimum
        if (minLatency == Integer.MAX_VALUE) minLatency = 0;

        int configuredThreshold = _context.getProperty(PROP_SLOW_TUNNEL_THRESHOLD, DEFAULT_SLOW_THRESHOLD_MS);
        long globalThreshold = configuredThreshold > 0
                               ? configuredThreshold
                               : derivedSlowTunnelThresholdMs(avg, minLatency);
        if (_log.shouldInfo()) {
            _log.info("Replacing slow tunnels -> Average latency: " + String.format(Locale.ROOT, "%.0f", avg) + "ms"
                      + " * Minimum latency: " + minLatency + "ms"
                      + "\n* Threshold: " + globalThreshold + "ms"
                      + (configuredThreshold > 0 ? " (configured)" : " (derived)"));
        }

        // Second pass: identify and remove slow tunnels
        // Uses two-phase approach to prevent deadlock:
        // Phase A: Identify candidates under pool lock
        // Phase B: Remove them OUTSIDE the lock to prevent ABBA deadlock
        int minOverride = _context.getProperty(PROP_SLOW_TUNNEL_MIN, 0);
        for (TunnelPool pool : pools) {
            // Read per pool, not once for the pass: phase B stamps the expiry from
            // this value, and a pass that walks twenty pools must not schedule an
            // expiry from a clock it read before the first one.
            long now = _context.clock().now();
            if (pool == null) continue;

            // Skip server (inbound client) pools — their latency doesn't affect our sends,
            // and removing them early causes LeaseSet churn and connectivity gaps.
            // Server tunnels are only removed by pruneExcessTunnels() and natural expiry.
            if (!poolIsReplaceable(pool.getSettings().isInbound(), pool.getSettings().isExploratory())) {
                continue;
            }

            // Judge this pool against its own tunnels when it has enough of them
            // measured, never against a bar looser than the one measured across every
            // pool - see poolSlowTunnelThresholdMs().
            long[] stats = statsByPool.get(pool);
            long poolThreshold = stats == null ? globalThreshold
                               : poolSlowTunnelThresholdMs(globalThreshold,
                                                           (double) stats[1] / stats[0],
                                                           (int) stats[2], (int) stats[0]);

            List<TunnelInfo> toRemove = new ArrayList<>();

            // PHASE A: Snapshot decision under lock
            synchronized (pool) {
                int currentCount = pool.size();
                int configuredQty = pool.getSettings().getQuantity();
                int minToKeep = Math.max(2, minOverride > 0 ? minOverride : configuredQty);

                if (currentCount <= minToKeep) continue;

                if (_log.shouldDebug()) {
                    _log.debug("Replacing slow tunnels -> Checking a pool for slow tunnels"
                               + "\n* Pool: " + pool + " * Tunnels: " + currentCount
                               + " * Keeping at least: " + minToKeep
                               + " * Threshold: " + poolThreshold + "ms");
                }

                // Create snapshot WHILE HOLDING THE LOCK
                List<TunnelInfo> tunnelSnapshot = new ArrayList<>(pool.listTunnels());
                int maxToRemove = currentCount - minToKeep;
                int found = 0;

                for (TunnelInfo info : tunnelSnapshot) {
                    if (found >= maxToRemove) break;
                    // Re-check validity inside lock
                    if (info.getTunnelFailed() || info.getExpiration() <= _context.clock().now()) {
                        // Remove failed tunnels if we're over budget
                        toRemove.add(info);
                        found++;
                        continue;
                    }
                    // Also remove zero-hop tunnels (length <= 1) if we're over budget
                    if (info.getLength() <= 1) {
                        toRemove.add(info);
                        found++;
                        continue;
                    }
                    if (!(info instanceof PooledTunnelCreatorConfig)) continue;
                    PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
                    switch (slowTunnelAction(cfg, poolThreshold, now, pruneDelay)) {
                        case REMOVE:
                            toRemove.add(info);
                            found++;
                            break;
                        case KEEP_IN_USE:
                            keptInUse++;
                            if (_log.shouldDebug()) {
                                _log.debug("Replacing slow tunnels -> Kept a slow tunnel in place for its transfer"
                                           + "\n* Pool: " + pool + " * Tunnel ID: " + gatewayTunnelId(pool, cfg)
                                           + "\n* Latency: " + cfg.getAverageLatency() + "ms * Threshold: " +
                                           poolThreshold + "ms * Last traffic: " +
                                           DataHelper.formatDuration(now - cfg.getLastRealTraffic()) + " ago");
                            }
                            break;
                        case TEST_SOON:
                            cfg.requestExpeditedTest();
                            break;
                        default:
                            break;
                    }
                }
            } // Lock released

            // PHASE B: Schedule early expiry for slow tunnels OUTSIDE the lock
            // Stagger expiry to prevent synchronized pool collapse — all slow
            // tunnels expiring at once drops the pool to 0, triggering EMERGENCY.
            // Kick ensure first when nothing is building so replacements have
            // a head start on the configured early-expiry delay (RemoveSlow +
            // send-fail race).
            if (!toRemove.isEmpty() && pool.getInProgressCount() <= 0) {
                pool.ensureSufficientTunnels();
            }
            now = _context.clock().now();
            int staggerIdx = 0;
            // Candidates found but not acted on, counted apart because they are two
            // different facts: gone means the tunnel is no longer in the pool, doomed
            // means an earlier pass already scheduled it for early expiry.
            int gone = 0;
            int doomed = 0;
            for (TunnelInfo info : toRemove) {
                // Re-verify tunnel is still valid (another thread may have removed it)
                if (info.getTunnelFailed() || info.getExpiration() <= now) {
                    gone++;
                    continue;
                }
                // Skip if already scheduled for early expiry
                if (info.getExpiration() < now + pruneDelay) {
                    doomed++;
                    continue;
                }
                // Use early expiry via ExpireJob for graceful removal
                if (info instanceof PooledTunnelCreatorConfig) {
                    PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
                    // Stagger: configured base delay + 10s per tunnel to spread removals
                    long staggeredDelay = pruneDelay + (staggerIdx * 10000L);
                    cfg.setExpiration(now + staggeredDelay);
                    cfg.setTestTooSlow();
                    ExpireJob.scheduleExpiration(_context, cfg);
                    staggerIdx++;
                    // Schedule all peers in this tunnel for priority testing
                    List<Hash> tunnelPeers = new ArrayList<>();
                    for (int i = 0; i < cfg.getLength(); i++) {
                        tunnelPeers.add(cfg.getPeer(i));
                    }
                    if (!tunnelPeers.isEmpty()) {
                        schedulePeerTests(tunnelPeers);
                    }
                    if (_log.shouldDebug()) {
                        _log.debug("Replacing slow tunnels -> Scheduling early expiry of a slow tunnel"
                                   + "\n* Pool: " + pool + " * Tunnel ID: " + gatewayTunnelId(pool, cfg));
                    }
                } else if (info instanceof TunnelCreatorConfig) {
                    // ExpireJob.scheduleExpiration requires PooledTunnelCreatorConfig,
                    // so fall back to direct removal for non-pooled tunnel configs
                    try {
                        pool.removeTunnel(info);
                    } catch (Exception e) {
                        if (_log.shouldWarn())
                            _log.warn("Removing slow tunnel failed -> Leaving it in pool" +
                                  " * Tunnel: " + info + Log.errorWords(e));
                    }
                }
            }

            scheduled += staggerIdx;
            if (!toRemove.isEmpty()) {
                alreadyExpiring += doomed + gone;
                if (staggerIdx > 0) {
                    scheduledPools++;
                }
            }

            // The row reports what the pass did, not what it found. Measured over three
            // log rotations: 38 rows claimed to have scheduled the early expiry of slow
            // tunnels while the counter for what was actually scheduled recorded one
            // event - 37 of those tunnels had been scheduled by an earlier pass and were
            // simply re-found every 60 seconds. The return value is the same measurement,
            // and it drives a LeaseSet refresh, so the overcount was republishing for a
            // decision that had already been made.
            if (!toRemove.isEmpty() && staggerIdx > 0) {
                didRemove = true;
                if (_log.shouldDebug()) {
                    // DEBUG: the pass writes one of these for every pool it touched, and
                    // the pool name is the only thing that differs between them.
                    _log.debug("Replacing slow tunnels -> Scheduled early expiry of " + staggerIdx +
                               " " + (staggerIdx == 1 ? "tunnel" : "tunnels") +
                               "\n* Already Expiring: " + (doomed + gone) + " * Pool: " + pool);
                }
            } else if (!toRemove.isEmpty() && _log.shouldDebug()) {
                // Nothing to do: the candidates are already on their way out. One row,
                // at the level of a pass that changed nothing.
                _log.debug("Replacing slow tunnels -> Found slow tunnels already on their way out"
                           + "\n* Scheduled Earlier: " + doomed + " * Gone: " + gone
                           + " * Pool: " + pool);
            }
        }
        if (scheduled > 0) {
            _context.statManager().addRateData("tunnel.slowTunnelsReplaced", scheduled);
            // One row for the pass, not one per pool: 81 rows in 11 minutes came from
            // every pool reporting the same decision separately. The count and the pool
            // tally are what a reader needs to tell one slow pool from a slow router.
            if (_log.shouldInfo()) {
                _log.info(slowTunnelsReplacedRow(scheduled, scheduledPools, alreadyExpiring));
            }
        }
        // Reported beside what the pass did cut, because the pass that cuts nothing is
        // the interesting one: it says the pool is slow and every slow tunnel in it is
        // busy, which is a transfer problem, not a tunnel problem.
        if (keptInUse > 0) {
            _context.statManager().addRateData("tunnel.slowTunnelsInUseKept", keptInUse);
            if (_log.shouldInfo()) {
                _log.info("Replacing slow tunnels -> Kept " + keptInUse + " slow " +
                          (keptInUse == 1 ? "tunnel" : "tunnels") + " in place for a transfer" +
                          "\n* Window: " + DataHelper.formatDuration(pruneDelay));
            }
        }
        return didRemove;
    }

    /**
     * <p>The one row a slow-tunnel pass writes for itself: what it scheduled, how many
     * pools it did it in, and how many candidates an earlier pass had already put on
     * their way out.
     * <p>Static and package-visible so the row can be tested without pools or a running
     * router. One row per pass rather than one per pool, because the pool name was the
     * only thing that differed between the 81 rows in 11 minutes this replaces.
     *
     * @param scheduled tunnels this pass scheduled for early expiry, more than zero
     * @param pools pools that had something newly scheduled
     * @param alreadyExpiring tunnels an earlier pass had already scheduled, or that went
     *                          away before this pass reached them
     * @return the row, event and outcome first, the tally on one continuation line
     * @since 0.9.72+
     */
    static String slowTunnelsReplacedRow(int scheduled, int pools, int alreadyExpiring) {
        return "Replacing slow tunnels -> Scheduled early expiry of " + scheduled +
               " " + (scheduled == 1 ? "tunnel" : "tunnels") +
               "\n* Pools: " + pools + " * Already Expiring: " + alreadyExpiring;
    }

    /**
     * <p>Prune excess tunnels from all pools to stay within budget.
     * Called periodically from RemoveSlowTunnelsJob to ensure we don't exceed
     * the configured tunnel quantity for any pool.
     * @since 0.9.69+
     */
    public void pruneAllPools() {
        List<TunnelPool> pools = new ArrayList<>();
        listPools(pools);
        for (TunnelPool pool : pools) {
            if (pool == null || !pool.isAlive()) continue;
            try {
                int[] reasons = new int[3];
                int pruned = pool.pruneExcessTunnels(reasons);
                if (pruned > 0 && _log.shouldInfo()) {
                    _log.info(pruneRow(pool.toString(), pruned, reasons));
                }
                // Clear FAILING/FAILED flags on tunnels provably carrying
                // real traffic — the traffic is end-to-end proof the tunnel
                // works, so it must not stay marked for failing tests.
                pool.clearFailingOnTraffic();
                // A TESTING standing with no round behind it keeps the pool's
                // protection from replacement with no verdict on its way.
                int stale = pool.resetStaleTestStanding();
                if (stale > 0 && _log.shouldInfo()) {
                    _log.info(staleTestStandingRow(stale, pool.toString()));
                }
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Pruning excess tunnels failed -> Trying again on next pass" +
                              " * Pool: " + pool + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>The row for one pool's prune pass.
     * <p>Nothing in this row has been removed yet - {@link ExpireJob} takes the
     * tunnels out once the early-expiry window closes - and they were not all over
     * budget: the same pass expires a failed tunnel early and makes room for a lease
     * surge's replacement builds. Calling all of them "excess" and saying "removed"
     * read as a starving pool throwing away tunnels it needed, which is how a prune
     * that had only expired one failed tunnel looked while its pool sat below half
     * its target.
     *
     * @param pool the pool pruned, as it renders itself
     * @param total tunnels marked for early expiry, 1 or more
     * @param reasons the counts by reason, from
     *                {@link TunnelPool#pruneExcessTunnels(int[])}
     * @return the message, with the reason tally on its own continuation line
     * @since 0.9.72+
     */
    static String pruneRow(String pool, int total, int[] reasons) {
        return "Pruning tunnels -> Scheduled " + total + " for early expiry in " + pool +
               "\n* Over budget: " + reasons[0] + " * Lease surge: " + reasons[1] +
               " * Failed tests: " + reasons[2];
    }

    /**
     * <p>The row for a pool that returned tunnels to UNTESTED because their
     * TESTING standing had outlived the round it described.
     * <p>The pool is named because the count alone cannot be acted on: a single
     * pool holding several mid-test tunnels is a partner shortage in that
     * destination's other direction, while one tunnel in each of many pools is the
     * test machinery itself.
     *
     * @param count tunnels returned to UNTESTED, 1 or more, since the caller does
     *              not log a zero
     * @param pool the pool's display name
     * @return the row, with the count after the arrow and the bound it was
     *         judged against on a continuation line
     * @since 0.9.72+
     */
    static String staleTestStandingRow(int count, String pool) {
        return "Resetting stale test standings -> Returned " + count +
               " tunnels to untested in " + pool +
               "\n* No round claimed * Claim older than: " +
               DataHelper.formatDuration(TunnelPool.TESTING_STALE_MS);
    }

    /**
     * <p>Shut the pool manager down. A shutdown manager cannot be restarted.
     */
    public synchronized void shutdown() {
        _handler.shutdown(_handlerThreads.size());
        // clear tracked threads
        _handlerThreads.clear();
        _executor.shutdown();

        // Cancel all pending delayed cleanups and force remove all client pools
        for (Iterator<Map.Entry<Hash, DelayedPoolCleanup>> iter = _pendingCleanups.entrySet().iterator(); iter.hasNext(); ) {
            Map.Entry<Hash, DelayedPoolCleanup> entry = iter.next();
            entry.getValue().cancel();
            iter.remove();
        }

        // Force remove all client pools immediately
        for (Iterator<Map.Entry<Hash, TunnelPool>> iter = _clientInboundPools.entrySet().iterator(); iter.hasNext(); ) {
            Map.Entry<Hash, TunnelPool> entry = iter.next();
            TunnelPool pool = entry.getValue();
            if (pool != null) {pool.shutdown();}
            iter.remove();
        }
        for (Iterator<Map.Entry<Hash, TunnelPool>> iter = _clientOutboundPools.entrySet().iterator(); iter.hasNext(); ) {
            Map.Entry<Hash, TunnelPool> entry = iter.next();
            TunnelPool pool = entry.getValue();
            if (pool != null) {pool.shutdown();}
            iter.remove();
        }

        shutdownExploratory();
        _isShutdown = true;

        if (_log.shouldInfo()) {
            _log.info("TunnelPoolManager shutdown complete");
        }
    }

    /**
     * <p>Schedule peers for priority testing.
     * @param peers list of peer hashes to test urgently
     * @since 0.9.69+
     */
    private void schedulePeerTests(List<Hash> peers) {
        if (peers == null || peers.isEmpty()) return;
        PeerTestJob peerTestJob = ((PeerManagerFacadeImpl) _context.peerManager()).getPeerTestJob();
        if (peerTestJob != null) {
            peerTestJob.schedulePriorityTests(peers);
        }
    }

    /**
     * <p>Cancel any pending outbound startup event for the destination.
     * Called when the pool is actually removed.
     * @param destination the destination hash
     * @since 0.9.70+
     */
    private void cancelPendingOutboundStartup(Hash destination) {
        ConditionalOutboundStartup evt = _pendingOutboundStartups.remove(destination);
        if (evt != null) {evt.cancelStartup();}
    }

    /** <p>Shuts down the two exploratory pools. */
    private void shutdownExploratory() {
        _inboundExploratory.shutdown();
        _outboundExploratory.shutdown();
    }

    /** <p>List of TunnelPool instances currently in play. */
    public void listPools(List<TunnelPool> out) {
        out.addAll(_clientInboundPools.values());
        out.addAll(_clientOutboundPools.values());
        out.add(_inboundExploratory);
        out.add(_outboundExploratory);
    }

    /**
     * <p>Whether this peer is a hop in one of our own tunnels right now.
     * <p>A build request we drop ends with advice to the transport that it may drop its
     * session to the peer that asked, and the transport acts on that advice within ten
     * seconds for a session that has carried two messages or fewer. When that peer also
     * carries one of our tunnels, the session we have just agreed to lose is the one we
     * need: measured on a live router over 92 min on 2026-12-08, 260 tunnels were
     * excluded from their pool's health counts because this router had closed the
     * session to the local hop, against 90 where the peer itself was gone, and the
     * transport closed 2,729 idle sessions in that window. A low-traffic client tunnel -
     * an IRC pool is the standing example - is the connection the transport closes
     * first, and the pool has no way to re-establish a session once it is gone, only to
     * wait the tunnel out and pay for a replacement build.
     *
     * @param peer the peer to test, null is never a hop
     * @return true if one of our own tunnels uses this peer as one of its hops
     * @since 0.9.72+
     */
    public boolean isOurTunnelHop(Hash peer) {
        if (peer == null) {return false;}
        long now = _context.clock().now();
        if (shouldRebuildHops(_ourHopsBuilt, now, OUR_HOPS_CACHE_MS)) {
            rebuildHopSet(now);
        }
        return _ourHops.contains(peer);
    }

    /**
     * <p>Whether any inbound pool on this router still holds the tunnel a lease names.
     * <p>A lease names an inbound tunnel - the gateway delivers at that id - so only
     * inbound pools can hold it. The question is asked for a destination this router
     * hosts itself: a self-connect's handshake leaves over one of our outbound tunnels
     * and comes back on the inbound tunnel the lease names, so a lease whose tunnel has
     * already been replaced loses the reply no matter how healthy the outbound leg is.
     * Measured on a live router on 2026-12-22: eight connect legs to a hosted
     * destination, ten re-sends of the same SYN, no handshake, while that destination's
     * inbound tunnels were timing out 45 builds in 19 minutes.
     * <p>Cost is bounded by the inbound pools this router runs and the tunnels in them,
     * and the caller asks once per candidate lease only for a destination it hosts.
     *
     * @param gateway the lease's inbound gateway, null never matches
     * @param id the receive tunnel id the lease carries, null never matches
     * @param now current time in ms, to exclude a tunnel already past its end
     * @return true if a live inbound tunnel on this router is the one the lease names
     * @since 0.9.72+
     */
    public boolean holdsAdvertisedTunnel(Hash gateway, TunnelId id, long now) {
        if (gateway == null || id == null) {return false;}
        for (TunnelPool pool : _clientInboundPools.values()) {
            if (pool.holdsLeaseTunnel(gateway, id, now)) {return true;}
        }
        return false;
    }

    /**
     * <p>Clock-skew allowance used when asking whether a hosted destination's advertised
     * lease is still live - the same quarter of {@link Router#LEASE_FUDGE_FACTOR} the
     * send path allows, so the two cannot disagree about which leases count.
     *
     * @since 0.9.72+
     */
    static final long LEASE_LIVE_FUDGE_MS = Router.LEASE_FUDGE_FACTOR / 4;

    /**
     * <p>How many of a destination hosted on this router's advertised leases this router
     * could actually deliver to right now.
     * <p>A connect walk needs this before it spends its budget. A self-connect delivers
     * through the hosted destination's own inbound tunnels, and the leases it publishes
     * are what name them: when every live lease names a gateway this router holds no
     * transport session to, or a tunnel the pool has already replaced, no leg of the walk
     * can land, and each one costs streaming's connect floor anyway. Measured on a live
     * router on 2026-12-23: 31 of 33 connects to a destination hosted here gave up with an
     * unanswered SYN, 22 of them after walking all eight configured legs, while the
     * published LeaseSet named gateways this router held no session to.
     * <p>The two counts are returned apart because they mean different things: zero live
     * leases is a destination that has published nothing, and the walk should keep trying
     * while the pool rebuilds; live leases with none carrying is the router itself being
     * unable to reach its own advertised gateways, which no amount of client failover
     * fixes.
     * <p>Cost is one netdb lookup plus a bounded inbound-pool scan per lease, and the
     * caller asks once per walk, at the first failure.
     * <p>When our netdb holds no copy of the set - it has aged out and the replacement
     * has not come back, which is exactly when a hosted destination fails to answer its
     * own connects - the pool's own copy of what it published is used instead. Reading
     * only the netdb makes the answer "cannot tell" in the one state the walk most needs
     * the number for, and the walk then spends its whole leg budget on a destination
     * whose advertisement is gone.
     *
     * @param dest the destination the caller is connecting to, null never matches
     * @return two counts, live leases then carrying leases; null when this router does not
     *         host the destination or has never published a LeaseSet for it, which the
     *         caller reads as "not ours, or cannot tell" rather than as zero
     * @since 0.9.72+
     */
    public int[] hostedLeaseCarryCounts(Hash dest) {
        if (dest == null) {return null;}
        TunnelPool pool = _clientInboundPools.get(dest);
        if (pool == null) {return null;}
        LeaseSet ls = advertisedSetFor(_context.netDb().lookupLeaseSetLocally(dest),
                                       pool.lastPublishedLeaseSet());
        if (ls == null) {return null;}
        long now = _context.clock().now();
        CommSystemFacade comm = _context.commSystem();
        return leaseCarryCounts(ls, now,
                                gw -> isOurTunnelHop(gw) && !comm.isEstablished(gw),
                                (gw, id) -> holdsAdvertisedTunnel(gw, id, now));
    }

    /**
     * <p>Which copy of a hosted destination's advertisement to judge by: the one our
     * netdb holds, or the one the pool published when our netdb holds none.
     *
     * @param fromNetDb the copy our netdb holds, null when it has aged out or never
     *                  came back
     * @param publishedByPool the copy the pool handed to the client layer last, null
     *                        when it has never published
     * @return the copy to read, null when neither exists
     * @since 0.9.72+
     */
    static LeaseSet advertisedSetFor(LeaseSet fromNetDb, LeaseSet publishedByPool) {
        return fromNetDb != null ? fromNetDb : publishedByPool;
    }

    /**
     * <p>Counts the live leases of an advertised set and how many of them this router
     * could deliver to right now. Split out of {@link #hostedLeaseCarryCounts(Hash)} so
     * the counting can be pinned without a router context.
     *
     * @param ls the advertised set, non-null
     * @param now current time in ms
     * @param gatewayHeldBack whether a lease's gateway is one of our own tunnel hops
     *                        we currently hold no transport session to, which is the
     *                        same question the send path asks before it rides a lease
     * @param holdsTunnel whether this router holds the tunnel a lease names, by
     *                    gateway and tunnel id - {@link #holdsAdvertisedTunnel} at the
     *                    call site
     * @return two counts, live leases then carrying leases
     * @since 0.9.72+
     */
    static int[] leaseCarryCounts(LeaseSet ls, long now, Predicate<Hash> gatewayHeldBack,
                                  BiPredicate<Hash, TunnelId> holdsTunnel) {
        int live = 0;
        int carrying = 0;
        for (int i = 0; i < ls.getLeaseCount(); i++) {
            Lease lease = ls.getLease(i);
            if (lease.getEndTime() + LEASE_LIVE_FUDGE_MS < now) {continue;}
            live++;
            // A gateway that is not one of our hops is reached through the destination's
            // own path, so we hold no evidence against it - the same rule the send path
            // applies, kept identical so the walk and the send cannot disagree.
            Hash gw = lease.getGateway();
            if (gatewayHeldBack.test(gw)) {continue;}
            if (holdsTunnel.test(gw, lease.getTunnelId())) {carrying++;}
        }
        return new int[] {live, carrying};
    }

    /**
     * <p>Counter for a forced disconnect this router withheld because the peer carries
     * one of its own tunnels. Without it the withholding is invisible: the caller has
     * already logged its ban or its throttle, and the session that survived shows up
     * nowhere - only the tunnels that would have died with it would have.
     *
     * @see #forceDisconnectUnlessOurHop
     * @since 0.9.72+
     */
    static final String STAT_FORCE_DISCONNECT_HELD = "tunnel.buildForceDisconnectHeld";

    /**
     * <p>Force the transports to drop their session to this peer, unless the peer
     * carries one of our own tunnels.
     * <p>Every caller here has decided something about the peer - it is old, it is
     * throttled, it sent a burst of transit requests - and each of them follows the
     * decision by offering up the session. The decision does not need the session
     * gone: the ban, the throttle and the offence tally all stand on their own. What
     * the session is carrying is one of our tunnels, and for a low-traffic client
     * tunnel that session is the next thing the transport closes: the pool can neither
     * use the tunnel nor put the session back, only wait it out and pay for a
     * replacement build. See {@link #isOurTunnelHop}, which holds the peer set, and
     * {@code BuildHandler.mayDisconnectUnlessOurHop()}, the same guard on the
     * advisory side of this decision.
     *
     * @param ctx the router context, used for the hop set, the counter and the drop
     * @param peer the peer whose session is being offered up, null ignored
     * @param reason why the caller wants the session gone, for the transport's log
     * @since 0.9.72+
     */
    static void forceDisconnectUnlessOurHop(RouterContext ctx, Hash peer, String reason) {
        if (peer == null)
            return;
        if (ctx.tunnelManager() instanceof TunnelPoolManager &&
            ((TunnelPoolManager) ctx.tunnelManager()).isOurTunnelHop(peer)) {
            ctx.statManager().addRateData(STAT_FORCE_DISCONNECT_HELD, 1);
            return;
        }
        ctx.commSystem().forceDisconnect(peer, reason);
    }

    /**
     * <p>Pure decision: has the cached hop set aged out?
     * <p>A step backwards in the clock rebuilds as well as a step forwards. Comparing
     * only elapsed time would keep a stale set in place until the clock caught up, and
     * the router adjusts its clock while it runs.
     *
     * @param builtAt when the set was last built, in ms since the epoch
     * @param now the current time in ms
     * @param ttlMs how long a built set stays usable, in ms
     * @return true if the set must be rebuilt before it is read
     * @since 0.9.72+
     */
    static boolean shouldRebuildHops(long builtAt, long now, long ttlMs) {
        return now < builtAt || now - builtAt >= ttlMs;
    }

    /**
     * <p>Rebuild the hop set from every pool's tunnels as they are right now.
     * <p>Two threads may rebuild at once and both results are valid, so no lock is
     * taken on a path that runs while build requests are being dropped. The set is
     * stored before the timestamp, so a reader that sees a fresh timestamp always sees
     * a fresh set.
     *
     * @param now the current time in ms, recorded as this build's time
     */
    private void rebuildHopSet(long now) {
        Set<Hash> hops = new HashSet<>(128);
        List<TunnelPool> pools = new ArrayList<>(8);
        listPools(pools);
        for (TunnelPool pool : pools) {
            addTunnelHops(hops, pool.listTunnels());
        }
        _ourHops = hops;
        _ourHopsBuilt = now;
    }

    /**
     * <p>Add every hop of every tunnel to the set.
     * <p>Every hop rather than only the one next to us: the transport closes a session
     * to any peer, and a tunnel is unusable once the session to any of its hops is gone.
     *
     * @param out the set to add to, left untouched for an empty list
     * @param tunnels the tunnels to walk, each one's hop count read from the tunnel
     * @since 0.9.72+
     */
    static void addTunnelHops(Set<Hash> out, List<TunnelInfo> tunnels) {
        for (TunnelInfo t : tunnels) {
            int len = t.getLength();
            for (int i = 0; i < len; i++) {
                Hash h = t.getPeer(i);
                if (h != null) {out.add(h);}
            }
        }
    }

    /**
     * <p>Poke the build executor to build more tunnels.
     */
    void tunnelFailed() { _executor.repoll(); }

    /**
     * <p>Report a data-phase send failure for a specific outbound tunnel.
     * Routes to the correct pool (client or exploratory) based on the
     * tunnel's destination, so the pool can increment the failure counter
     * and trigger replacement builds immediately.
     *
     * @param tunnel the outbound tunnel that carried the failed message
     * @param status the I2CP MessageStatusMessage failure code
     * @param dest the remote destination the message was addressed to, or null
     *             if unknown. This is not {@code tunnel.getDestination()},
     *             which names the pool's owner, not the peer we were trying
     *             to reach.
     * @since 0.9.71+
     */
    @Override
     public void reportSendFailure(TunnelInfo tunnel, int status, Hash dest) {
        if (tunnel == null) {return;}
        Hash owner = tunnel.getDestination();
        TunnelPool pool;
        if (owner != null) {
            pool = _clientOutboundPools.get(owner);
        } else {
            pool = _outboundExploratory;
        }
        if (pool != null) {
            pool.reportSendFailure(tunnel, status, dest);
        }
    }

    /**
     * <p>Force a tunnel to fail immediately and trigger a replacement build.
     * Used when rotation is saturated and the pool has no viable
     * alternative tunnels.
     *
     * @param tunnel the outbound tunnel to force-fail
     * @since 0.9.71+
     */
    public void forceTunnelFailure(TunnelInfo tunnel) {
        if (tunnel == null) {return;}
        Hash dest = tunnel.getDestination();
        TunnelPool pool;
        if (dest != null) {
            pool = _clientOutboundPools.get(dest);
        } else {
            pool = _outboundExploratory;
        }
        if (pool != null) {
            pool.forceTunnelFailure(tunnel);
        }
    }

    /**
     * <p>Return the shared thread pool that runs tunnel builds.
     * @return the build executor
     */
    BuildExecutor getExecutor() { return _executor; }

    /**
     * <p>Remove a tunnel from the expiration queue to prevent memory leak.
     *
     * @param cfg the tunnel configuration to drop from the expiration queue
     */
    void removeFromExpiration(PooledTunnelCreatorConfig cfg) {
        ExpireJob.removeFromExpiration(cfg);
    }

    /**
     * <p>The ghost peer manager for tracking unresponsive peers.
     * @return the manager of peers excluded after build failures
     * @since 0.9.69+
     */
    public GhostPeerManager getGhostPeerManager() { return _ghostPeerManager; }

    /**
     * <p>Whether the manager has been shut down.
     * @return true if the manager has been shut down
     */
    boolean isShutdown() { return _isShutdown; }

    /**
     * <p>Size of the inbound build queue.
     * @return current number of queued inbound builds
     */
    public int getInboundBuildQueueSize() { return _handler.getInboundBuildQueueSize(); }

    /**
     * <p>Required by {@link net.i2p.router.Service}; status rendering moved to routerconsole.
     */
    public void renderStatusHTML(Writer out) throws IOException {
        // Deprecated - moved to routerconsole
    }

    /**
     * <p>Count tunnels and peers separately for exploratory or client pools.
     * <p>
     * Package-visible so a test can count how often the sweep behind
     * {@link #selectPeersInTooManyTunnels()} actually runs.
     *
     * @param lc object counter to store peer counts
     * @param exploratory if true, count exploratory tunnels; if false, count client tunnels
     * @return total number of tunnels counted
     * @since 0.9.69+
     */
    int countTunnelsPerPeer(ObjectCounterUnsafe<Hash> lc, boolean exploratory) {
        List<TunnelPool> pools = new ArrayList<>();
        if (exploratory) {
            pools.add(_inboundExploratory);
            pools.add(_outboundExploratory);
        } else {
            pools.addAll(_clientInboundPools.values());
            pools.addAll(_clientOutboundPools.values());
        }
        int tunnelCount = 0;
        Hash routerHash = _context.routerHash();
        for (TunnelPool tp : pools) {
            for (TunnelInfo info : tp.listTunnels()) {
                if (info.getLength() > 1) {
                    tunnelCount++;
                    for (int j = 0; j < info.getLength(); j++) {
                        Hash peer = info.getPeer(j);
                        if (!routerHash.equals(peer)) {
                            lc.increment(peer);
                        }
                    }
                }
            }
        }
        return tunnelCount;
    }

    /**
     * <p>For reliability reasons, don't allow a peer in more than x% of
     * client and exploratory tunnels.
     * <p>
     * This also will prevent a single huge-capacity (or malicious) peer from
     * taking all the tunnels in the network (although it would be nice to limit
     * the % of total network tunnels to 10% or so, but that appears to be
     * too low to set as a default here... much lower than 33% will push client
     * tunnels out of the fast tier into high cap or beyond...)
     * <p>
     * Possible improvement - restrict based on count per IP, or IP block,
     * to slightly increase costs of collusion.
     * <p>
     * Cached for {@link #TOO_MANY_TUNNELS_TTL_MS}, so a peer that crossed the
     * share limit, or fell back below it, inside that window keeps the verdict
     * of the last sweep. The caller gets its own mutable set.
     *
     * @return Set of peers that should not be allowed in another tunnel
     */
    public Set<Hash> selectPeersInTooManyTunnels() {
        long now = _context.clock().now();
        TooManyTunnelsCache cached = _tooManyTunnelsCache;
        if (cached != null && cached.isValid(now)) {
            // The sweep below walks every tunnel of every pool twice; reuse
            // the last snapshot inside the TTL instead of repeating it per
            // selector construction. A fresh set is handed out so a caller
            // that mutates the result cannot corrupt the snapshot.
            return new HashSet<>(cached._peers);
        }
        Set<Hash> rv = new HashSet<>();
        long uptime = _context.router().getUptime();
        int basePct = uptime > 30*60*1000L ? _defaultMaxPctTunnels : _startupMaxPctTunnels;

        double buildSuccess = _context.profileOrganizer().getTunnelBuildSuccess();
        boolean firewalled = isFirewalled();
        boolean incompleteLeaseSet = hasRecentIncompleteLeaseSet(now);

        // Relief factor: the previous behaviour doubled the limit outright below
        // 0.40 build success, and never gave any relief between 0.40 and 1.0.
        // The graded scale keeps both endpoints identical and only fills that
        // gap, so a router sitting at 0.55 with thin pools stops being held to
        // the full open-port percentage. A pool that cannot fill its LeaseSet is
        // a stronger signal still, and takes precedence.
        double relief = participationRelief(firewalled, buildSuccess, incompleteLeaseSet);
        int max = participationShareLimit(basePct, relief);

        // Count exploratory and client tunnels separately
        ObjectCounterUnsafe<Hash> lcExp = new ObjectCounterUnsafe<>();
        int exploratoryCount = countTunnelsPerPeer(lcExp, true);

        ObjectCounterUnsafe<Hash> lcClient = new ObjectCounterUnsafe<>();
        int clientCount = countTunnelsPerPeer(lcClient, false);

        // Check percentage limits separately for each tunnel type
        for (Hash h : lcExp.objects()) {
            if (lcExp.count(h) > 0 && exploratoryCount > 0 &&
                exceedsShareLimit(lcExp.count(h), exploratoryCount, max)) {
                rv.add(h);
            }
        }

        for (Hash h : lcClient.objects()) {
            if (lcClient.count(h) > 0 && clientCount > 0 &&
                exceedsShareLimit(lcClient.count(h), clientCount, max)) {
                rv.add(h);
            }
        }

        logShareLimit(now, basePct, max, buildSuccess, firewalled, incompleteLeaseSet, rv.size());
        _tooManyTunnelsCache = new TooManyTunnelsCache(rv, now + TOO_MANY_TUNNELS_TTL_MS);
        // Copied for the same reason as the hit path: the snapshot outlives
        // this call, so the caller may not hold a view into it.
        return new HashSet<>(rv);
    }

    /**
     * <p>One {@link #selectPeersInTooManyTunnels()} result and the time it goes
     * stale. Held in one object and published through one volatile field, so a
     * reader can never pair the set of one sweep with the expiry of another.
     * <p>
     * Package-visible so the freshness rule can be tested without a router.
     *
     * @since 0.9.72+
     */
    static class TooManyTunnelsCache {

        /** <p>The excluded peers found. Not copied or mutated after construction. */
        final Set<Hash> _peers;

        /** <p>Wall-clock ms after which {@link #_peers} is too stale to reuse. */
        final long _expiry;

        /**
         * <p>Build one snapshot of an already-final peer set.
         *
         * @param peers the excluded peers found, not copied - the caller must
         *              stop mutating it
         * @param expiry wall-clock ms after which the snapshot is stale
         */
        TooManyTunnelsCache(Set<Hash> peers, long expiry) {
            _peers = peers;
            _expiry = expiry;
        }

        /**
         * <p>Is this snapshot still fresh enough to hand out?
         *
         * @param now the current wall-clock time in ms
         * @return true if the snapshot has not reached its expiry
         */
        boolean isValid(long now) {
            return now < _expiry;
        }
    }

    /**
     * <p>The relief factor actually applied to the participation share, combining
     * the three inputs. Pure, so the precedence between them is testable
     * without a router.
     * <p>Firewalled and incomplete-LeaseSet are both hard signals that the first
     * hop pool is too narrow, and either one takes full relief regardless of
     * what aggregate build success says. Build success is the weakest signal
     * and only applies when neither of the others fires.
     *
     * @param firewalled whether the router is firewalled
     * @param buildSuccess build success ratio, or 1.0 when unknown
     * @param incompleteLeaseSet whether a pool published an incomplete LeaseSet recently
     * @return the multiplier to apply
     * @since 0.9.71+
     */
    static double participationRelief(boolean firewalled, double buildSuccess,
                                      boolean incompleteLeaseSet) {
        if (firewalled) {return 2.0;}
        if (incompleteLeaseSet) {return INCOMPLETE_LEASESET_RELIEF;}
        return buildSuccessRelief(buildSuccess);
    }

    /**
     * <p>Graded relief factor for the per-peer participation share, from tunnel
     * build success. Pure: no state, no clock, no logging.
     * <p>Returns 1.0 (no relief) at or above {@link #SHARE_RELIEF_TOP} and 2.0
     * (the pre-existing full relief) at or below {@link #SHARE_RELIEF_BOTTOM},
     * interpolating linearly between. A build success of 1.0 is passed in when
     * no data exists yet, which yields no relief and so leaves the startup
     * thresholds to govern.
     *
     * @param buildSuccess build success ratio in [0,1], or 1.0 when unknown
     * @return the multiplier to apply to the participation share percentage
     * @since 0.9.71+
     */
    static double buildSuccessRelief(double buildSuccess) {
        if (buildSuccess >= SHARE_RELIEF_TOP) {return 1.0;}
        if (buildSuccess <= SHARE_RELIEF_BOTTOM) {return 2.0;}
        double span = SHARE_RELIEF_TOP - SHARE_RELIEF_BOTTOM;
        return 1.0 + (SHARE_RELIEF_TOP - buildSuccess) / span;
    }

    /**
     * <p>Apply a relief factor to a participation share percentage, never returning
     * less than the un-relieved base.
     *
     * @param basePct the un-relieved percentage
     * @param relief the multiplier from {@link #buildSuccessRelief}
     * @return the percentage to compare peer shares against
     * @since 0.9.71+
     */
    static int participationShareLimit(int basePct, double relief) {
        int scaled = (int) Math.round(basePct * relief);
        return Math.max(basePct, scaled);
    }

    /**
     * <p>Whether a peer's share of tunnel participation exceeds the limit. Pure.
     * <p>The {@code +1} on both numerator and denominator is the historical
     * form. It equals the unsmoothed integer share exactly whenever the total
     * is at least ten times the count, and inflates it for smaller pools (a
     * peer alone in a pool of two reads 66, not 50). It is reproduced here
     * rather than tidied because changing it would change which peers are
     * excluded. Integer division truncates, so the comparison is against the
     * truncated percentage -- callers relying on an exact boundary must
     * respect that.
     *
     * @param count tunnels this peer participates in
     * @param total tunnels across all peers in this class
     * @param maxPct the limit returned by {@link #participationShareLimit}
     * @return whether the peer should be excluded
     * @since 0.9.71+
     */
    static boolean exceedsShareLimit(int count, int total, int maxPct) {
        return (count + 1) * 100 / (total + 1) > maxPct;
    }

    /**
     * <p>Note that some pool published an incomplete LeaseSet, which is a direct
     * signal that first-hop supply is too narrow to fill one.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    void noteIncompleteLeaseSet(long now) {
        _lastIncompleteLeaseSet = now;
    }

    /**
     * <p>Whether an incomplete-LeaseSet observation is recent enough to still
     * justify relaxing the participation share. Decays on its own, so it cannot
     * be left stuck on by a pool that was destroyed mid-renewal.
     *
     * @param now current time in ms
     * @return whether relief applies
     * @since 0.9.71+
     */
    boolean hasRecentIncompleteLeaseSet(long now) {
        long seen = _lastIncompleteLeaseSet;
        return seen > 0 && now - seen < INCOMPLETE_LEASESET_WINDOW_MS;
    }

    /**
     * <p>Rate-limited log of the participation share limit actually in force, so a
     * surprising exclusion count can be read against the reason for it instead
     * of guessed at. Nothing is logged when the adjustments leave the share at its
     * base: a row that reports the same percentage on both sides of the arrow is
     * noise, and on a live router two of five rows read that way.
     *
     * @param now the current time in ms, for the log rate limit
     * @param basePct the base participation share, percent
     * @param max the effective share limit after adjustments, percent
     * @param buildSuccess the tunnel build success fraction, 0 to 1
     * @param firewalled whether the router is firewalled
     * @param incompleteLeaseSet whether a recent incomplete lease set relaxed
     *                           the share
     * @param excluded the number of peers excluded from selection
     */
    private void logShareLimit(long now, int basePct, int max, double buildSuccess,
                               boolean firewalled, boolean incompleteLeaseSet, int excluded) {
        if (!_log.shouldInfo() || max <= basePct) {return;}
        long last = _lastShareLimitLog;
        if (now - last < SHARE_LIMIT_LOG_INTERVAL_MS) {return;}
        _lastShareLimitLog = now;
        if (_log.shouldInfo())
            _log.info("Participation share limit raised -> From " + basePct + "% to " + max + "%"
                      + " * Excluded peers: " + excluded
                      + "\n* Build success: " + Math.round(buildSuccess * 100) + "%"
                      + " * Firewalled: " + firewalled
                      + " * Incomplete LeaseSet: " + incompleteLeaseSet);
    }

    /**
     * <p>Credit one failed tunnel test round to the hop it was handed to, and write
     * the tally row once enough credits have gathered.
     * <p>Package-visible: {@link TestJob} calls it on the failure path only, after
     * it has already decided the round is a real failure rather than a grace or a
     * partner fault, so the tally describes the failure population and nothing else.
     *
     * @param peer the hop the round was sent to, null when the tunnel has no remote
     *             hop to blame
     * @since 0.9.72+
     */
    void creditTestFailedHop(Hash peer) {
        if (peer == null) {return;}
        // A self-connect puts one of our own hops on this path, and our own hash in
        // a shared log is a permanent identifier that names nothing to the reader -
        // the tally only ever names peers we could act on.
        Hash us = _context.routerHash();
        if (us != null && us.equals(peer)) {return;}
        _testFailedHops.computeIfAbsent(peer, k -> new AtomicInteger()).incrementAndGet();
        if (_testFailedHopCredits.incrementAndGet() < TEST_FAILED_HOP_TALLY) {return;}
        Map<Hash, Integer> snapshot = new HashMap<Hash, Integer>(_testFailedHops.size());
        for (Map.Entry<Hash, AtomicInteger> e : _testFailedHops.entrySet()) {
            snapshot.put(e.getKey(), Integer.valueOf(e.getValue().get()));
        }
        _testFailedHops.clear();
        _testFailedHopCredits.set(0);
        if (_log.shouldInfo()) {
            _log.info(testFailedHopTallyLine(snapshot));
        }
    }

    /**
     * <p>Render the per-hop test failure tally: a total, then the peers carrying the
     * most of it.
     * <p>Package-visible and pure so a unit test can pin the ordering. Peers are
     * ordered by rounds charged, ties broken by hash, so the row is stable and a
     * peer cannot drift between positions from one row to the next. The total is the
     * denominator for concentration - 40 rounds spread over 40 peers is a network,
     * 40 rounds over 3 peers is our peer selection.
     *
     * @param credits rounds charged per peer, non-null and non-empty
     * @return the log entry, with the peers packed onto continuation lines
     * @since 0.9.72+
     */
    static String testFailedHopTallyLine(Map<Hash, Integer> credits) {
        int total = 0;
        for (Integer c : credits.values()) {total += c.intValue();}
        List<Map.Entry<Hash, Integer>> entries =
            new ArrayList<Map.Entry<Hash, Integer>>(credits.entrySet());
        entries.sort(new Comparator<Map.Entry<Hash, Integer>>() {
            public int compare(Map.Entry<Hash, Integer> a, Map.Entry<Hash, Integer> b) {
                int d = Integer.compare(b.getValue().intValue(), a.getValue().intValue());
                return d != 0 ? d : a.getKey().toBase64().compareTo(b.getKey().toBase64());
            }
        });
        StringBuilder buf = new StringBuilder(160);
        buf.append("Tunnel test failures by hop -> ").append(total)
           .append(" rounds across ").append(entries.size())
           .append(entries.size() == 1 ? " peer" : " peers");
        // Length of the line being built, not of the whole entry, so the peers pack
        // onto one continuation line rather than spending a line each.
        int lineLen = buf.length();
        int named = Math.min(TEST_FAILED_HOP_TOP_PEERS, entries.size());
        for (int i = 0; i < named; i++) {
            String seg = "[" + entries.get(i).getKey().toBase64().substring(0, 6) + "]: " +
                         entries.get(i).getValue().intValue();
            if (lineLen + 3 + seg.length() <= 100) {
                buf.append(" * ").append(seg);
                lineLen += 3 + seg.length();
            } else {
                buf.append("\n* ").append(seg);
                lineLen = 3 + seg.length();
            }
        }
        if (entries.size() > named) {
            buf.append("\n* Peers not named: ").append(entries.size() - named);
        }
        return buf.toString();
    }

    /**
     * <p>Credit one failed tunnel test round to the pool that owns the tunnel under
     * test, and write the tally row once enough credits have gathered.
     * <p>Package-visible, called from {@link TestJob} on the failure path only, so
     * the tally describes charged failures. The direction is part of the key because
     * the two directions fail at wildly different rates - measured on a live router
     * on 2026-12-23, 151 of 206 outbound rounds went unanswered against 56 of 205
     * inbound - and a tally that merged them would hide which side is broken.
     *
     * @param poolKey the direction and pool name, non-null
     * @since 0.9.72+
     */
    void creditTestFailedPool(String poolKey) {
        if (poolKey == null) {return;}
        _testFailedPools.computeIfAbsent(poolKey, k -> new AtomicInteger()).incrementAndGet();
        if (_testFailedPoolCredits.incrementAndGet() < TEST_FAILED_POOL_TALLY) {return;}
        Map<String, Integer> snapshot = new HashMap<String, Integer>(_testFailedPools.size());
        for (Map.Entry<String, AtomicInteger> e : _testFailedPools.entrySet()) {
            snapshot.put(e.getKey(), Integer.valueOf(e.getValue().get()));
        }
        _testFailedPools.clear();
        _testFailedPoolCredits.set(0);
        if (_log.shouldInfo()) {
            _log.info(testFailedPoolTallyLine(snapshot));
        }
    }

    /**
     * <p>Render the per-pool test failure tally: a total, then the pools carrying the
     * most of it.
     * <p>Package-visible and pure so a unit test can pin the ordering. Pools are
     * ordered by rounds charged, ties broken by name, so the row is stable from one
     * window to the next. This is the row that says whether the failures are one
     * pool's problem or every pool's.
     *
     * @param credits rounds charged per direction-and-pool key, non-null and non-empty
     * @return the log entry, with the pools packed onto continuation lines
     * @since 0.9.72+
     */
    static String testFailedPoolTallyLine(Map<String, Integer> credits) {
        int total = 0;
        for (Integer c : credits.values()) {total += c.intValue();}
        List<Map.Entry<String, Integer>> entries =
            new ArrayList<Map.Entry<String, Integer>>(credits.entrySet());
        entries.sort(new Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                int d = Integer.compare(b.getValue().intValue(), a.getValue().intValue());
                return d != 0 ? d : a.getKey().compareTo(b.getKey());
            }
        });
        StringBuilder buf = new StringBuilder(160);
        buf.append("Tunnel test failures by pool -> ").append(total)
           .append(" rounds across ").append(entries.size())
           .append(entries.size() == 1 ? " pool" : " pools");
        // Length of the line being built, not of the whole entry, so the pools pack
        // onto one continuation line rather than spending a line each.
        int lineLen = buf.length();
        int named = Math.min(TEST_FAILED_POOL_TOP_POOLS, entries.size());
        for (int i = 0; i < named; i++) {
            String seg = entries.get(i).getKey() + ": " + entries.get(i).getValue().intValue();
            if (lineLen + 3 + seg.length() <= 100) {
                buf.append(" * ").append(seg);
                lineLen += 3 + seg.length();
            } else {
                buf.append("\n* ").append(seg);
                lineLen = 3 + seg.length();
            }
        }
        if (entries.size() > named) {
            buf.append("\n* Pools not named: ").append(entries.size() - named);
        }
        return buf.toString();
    }

    /**
     * <p>Report whether the router is firewalled on either address family.
     * @return true if the router is firewalled
     */
    public boolean isFirewalled() {
        net.i2p.router.CommSystemFacade.Status status = _context.commSystem().getStatus();
        return status == net.i2p.router.CommSystemFacade.Status.REJECT_UNSOLICITED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_FIREWALLED_IPV6_OK ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_FIREWALLED_IPV6_UNKNOWN ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_OK_IPV6_FIREWALLED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_UNKNOWN_IPV6_FIREWALLED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_DISABLED_IPV6_FIREWALLED;
    }

    /** <p>For TunnelRenderer in router console. */
    public Map<Hash, TunnelPool> getInboundClientPools() {
        return new HashMap<>(_clientInboundPools);
    }

    /** <p>For TunnelRenderer in router console. */
    public Map<Hash, TunnelPool> getOutboundClientPools() {
        return new HashMap<>(_clientOutboundPools);
    }

    /**
     * <p>For TunnelRenderer in router console.
     * @return the inbound exploratory pool, never null
     */
    public TunnelPool getInboundExploratoryPool() {
        return _inboundExploratory;
    }

    /**
     * <p>For TunnelRenderer in router console.
     * @return the outbound exploratory pool, never null
     */
    public TunnelPool getOutboundExploratoryPool() {
        return _outboundExploratory;
    }

    /**
     * <p>The client's inbound pool, creating it if needed.
     *
     * @return pool or null
     * @since 0.9.34
     */
    public TunnelPool getInboundPool(Hash client) {
        return _clientInboundPools.get(client);
    }

    /**
     * <p>The client's outbound pool, creating it if needed.
     *
     * @return pool or null
     * @since 0.9.34
     */
    public TunnelPool getOutboundPool(Hash client) {
        return _clientOutboundPools.get(client);
    }

    /**
     * <p>Nudge both of a local client's pools to run their ensure logic.
     * Throttled inside each pool, so failure floods stay cheap.
     *
     * @param client the LOCAL client hash (the pool-map key)
     * @return how many pools were nudged; 0 when none are registered
     * @since 0.9.71+
     */
    @Override
    public int ensurePoolsFor(Hash client) {
        int nudged = 0;
        TunnelPool out = _clientOutboundPools.get(client);
        if (out != null) {
            out.ensureSufficientTunnels();
            nudged++;
        }
        TunnelPool in = _clientInboundPools.get(client);
        if (in != null) {
            in.ensureSufficientTunnels();
            nudged++;
        }
        if (nudged == 0 && _log.shouldDebug()) {
            _log.debug("Starvation nudge found no pools -> Client: [" +
                          client.toShortBase32() + "]");
        }
        return nudged;
    }

    /**
     * <p>Emergency pool recovery: Check all registered clients have valid tunnel pools.
     * Recreates missing pools to prevent service interruption.
     * Called periodically by {@link BuildExecutor}.
     * @return number of pools recovered
     * @since 0.9.69+
     */
    public int checkAndRecoverPools() {
        if (_isShutdown) {return 0;}
        int recovered = 0;
        Set<Destination> clients = _context.clientManager().listClients();
        for (Destination dest : clients) {
            Hash h = dest.calculateHash();
            boolean hasInbound = _clientInboundPools.containsKey(h);
            boolean hasOutbound = _clientOutboundPools.containsKey(h);

            if (!hasInbound || !hasOutbound) {
                if (_log.shouldWarn()) {
                    _log.warn("Detected missing pool for registered client: [" +
                              h.toShortBase32() +
                              "] (inbound: " + hasInbound + ", outbound: " + hasOutbound + ")");
                }

                // Cancel any pending cleanup for this destination
                DelayedPoolCleanup cleanup = _pendingCleanups.remove(h);
                if (cleanup != null) {
                    cleanup.cancelCleanup();
                    if (_log.shouldInfo()) {
                        _log.info("Cancelled delayed cleanup for re-registered client: [" +
                                  h.toShortBase32() + "]");
                    }
                }

                try {
                    // Prior settings were lost with the removed pool; rebuild with defaults
                    ClientTunnelSettings settings = new ClientTunnelSettings(h);
                    buildTunnels(dest, settings);
                    recovered++;
                    if (_log.shouldWarn()) {
                        _log.warn("Recovery: created new tunnel pools for client: [" +
                                  h.toShortBase32() + "]");
                    }
                } catch (Exception e) {
                    if (_log.shouldError()) {
                        _log.error("Failed to recover pools for client: [" +
                                   h.toShortBase32() + "]", e);
                    }
                }
            }
        }

        int inboundPools = _clientInboundPools.size();
        int outboundPools = _clientOutboundPools.size();
        int registeredClients = clients.size();

        if (inboundPools != registeredClients || outboundPools != registeredClients) {
            if (_log.shouldWarn()) {
                _log.warn("Pool health check: " + registeredClients + " registered clients, " +
                          inboundPools + " inbound pools, " + outboundPools + " outbound pools");
            }
        } else if (recovered > 0 && _log.shouldInfo()) {
            _log.info("Pool health check: All " + registeredClients + " clients have pools");
        }

        return recovered;
    }

    /**
     * <p>Log pool health summary for monitoring.
     * @since 0.9.69+
     */
    public void logPoolHealth() {
        int inboundPools = _clientInboundPools.size();
        int outboundPools = _clientOutboundPools.size();
        int registeredClients = _context.clientManager().listClients().size();
        int pendingCleanups = _pendingCleanups.size();

        if (inboundPools != registeredClients || outboundPools != registeredClients) {
            if (_log.shouldWarn())
                _log.warn("Pool count mismatch -> " + registeredClients + " clients, " +
                          inboundPools + " inbound pools, " + outboundPools + " outbound pools"
                          + "\n* Pending cleanups: " + pendingCleanups);
        } else if (_log.shouldInfo()) {
            _log.info("Pool health -> Clients: " + registeredClients + " * Inbound pools: " + inboundPools
                      + "\n* Outbound pools: " + outboundPools
                      + " * Pending cleanups: " + pendingCleanups);
        }
    }

    /**
     * <p>Fail all outbound tunnels with this peer as first hop,
     * and all inbound tunnels with this peer as the last hop,
     * because we can't contact it any more.
     * This is most likely to be triggered by an outbound tunnel.
     *
     * @since 0.8.13
     */
    public void fail(Hash peer) {
        failTunnelsWithFirstHop(_outboundExploratory, peer);
        for (TunnelPool pool : _clientOutboundPools.values()) {
            failTunnelsWithFirstHop(pool, peer);
        }
        failTunnelsWithLastHop(_inboundExploratory, peer);
        for (TunnelPool pool : _clientInboundPools.values()) {
            failTunnelsWithLastHop(pool, peer);
        }
    }

    /**
     * <p>Fail all (outbound) tunnels with this peer as first hop (not counting us).
     *
     * @param pool the pool whose tunnels are scanned
     * @param peer the banlisted peer looked for at the first hop
     * @since 0.8.13
     */
    private void failTunnelsWithFirstHop(TunnelPool pool, Hash peer) {
        List<TunnelInfo> toFail = new ArrayList<>();
        for (TunnelInfo tun : pool.listTunnels()) {
            int len = tun.getLength();
            if (len > 1 && tun.getPeer(1).equals(peer)) {
                toFail.add(tun);
            }
        }
        for (TunnelInfo tun : toFail) {
            if (_log.shouldWarn()) {
                _log.warn("Removing " + tun + " -> First hop [" + peer.toShortBase64() + "] is banlisted");
            }
            pool.tunnelFailed(tun, peer);
        }
    }

    /**
     * <p>Fail all (inbound) tunnels with this peer as last hop (not counting us).
     *
     * @param pool the pool whose tunnels are scanned
     * @param peer the banlisted peer looked for at the last hop
     * @since 0.8.13
     */
    private void failTunnelsWithLastHop(TunnelPool pool, Hash peer) {
        List<TunnelInfo> toFail = new ArrayList<>();
        for (TunnelInfo tun : pool.listTunnels()) {
            int len = tun.getLength();
            if (len > 1 && tun.getPeer(len - 2).equals(peer)) {
                toFail.add(tun);
            }
        }
        for (TunnelInfo tun : toFail) {
            if (_log.shouldWarn()) {
                _log.warn("Removing " + tun + " -> Previous hop [" + peer.toShortBase64() + "] is banlisted");
            }
            pool.tunnelFailed(tun, peer);
        }
    }

    /**
     * <p>The entry for a destination with no client pool of the given direction,
     * so a null return from the selector carries a reason in the log.
     *
     * @param inbound true to name an inbound pool, false for an outbound one
     * @param destination the destination whose pool is missing
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String noPoolLine(boolean inbound, Hash destination) {
        return "No " + (inbound ? "inbound" : "outbound") + " client pool for [" +
               destination.toShortBase32() + "] -> No tunnel selected";
    }

}
