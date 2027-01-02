package net.i2p.router.tunnel.pool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.stat.RateConstants;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Banlist;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Single threaded controller of the tunnel creation process, spanning all tunnel pools.
 * Essentially, this loops across the pools, sees which want to build tunnels, and fires
 * off the necessary activities if the load allows.  If nothing wants to build any tunnels,
 * it waits for a short period before looping again (or until it is told that something
 * changed, such as a tunnel failed, new client started up, or tunnel creation was aborted).
 * <p>
 * Note that the default 11 minute tunnel expiration is assumed in here.
 * <p>
 * As of 0.8.11, inbound request handling is done in a separate thread.
 */
public class BuildExecutor implements Runnable {
    /**
     * <p>Returns the configured minimum tunnel target.
     *
     * @param ctx the router context
     * @return the minimum target count
     */
    private static int getTunnelTargetMin(RouterContext ctx) {
        return ctx != null ? ctx.getProperty("i2p.tunnel.build.targetMin", 2) : 2;
    }

    /**
     * <p>Priority score for build urgency.
     * Higher = build sooner. Must be a pure function of pool state so the
     * snapshot comparator remains a consistent total order.
     * Zero-hop emergency pools are not ranked here. They are ordered by
     * {@link #DISPATCH_COMPARATOR} ahead of every scored pool, so this
     * score only arbitrates among ordinary demand.
     *
     * @param p the pool to score
     * @return the priority score, higher builds sooner
     */
    private static int score(TunnelPool p) {
        int active = p.getUsableTunnelCount();
        int target = Math.max(2, p.getSettings().getTotalQuantity());
        TunnelPool paired = p.getPairedPool();
        int pairActive = (paired != null) ? paired.getActiveTunnelCount() : active;
        // nearExpiry comes from a published counter, so scoring stays O(1) per
        // pool and never blocks on the pool lock.
        return score(active, target, pairActive, p.getNearExpiryCount());
    }

    /**
     * <p>Counts wanting pools whose charge is expiry urgency rather than deficit.
     *
     * @param pools the pools wanting a build this cycle
     * @return how many hold a lease inside the pre-build window
     * @since 0.9.71+
     */
    private static int countExpiryUrgent(List<TunnelPool> pools) {
        int urgent = 0;
        for (TunnelPool p : pools) {
            if (p.getNearExpiryCount() > 0) {urgent++;}
        }
        return urgent;
    }

    /**
     * <p>Elevated ceiling when urgent demand cannot be served at the current one.
     * Pure, so the rule is testable without a router.
     * <p>Elevates only for the urgent pool's own build plus headroom, bounded by
     * the ceiling's own maximum, and only when there is not already room under
     * it. An ordinary deficit does not elevate: that demand is served a pool
     * per cycle in score order, which is what keeps a busy router from
     * permanently raising its ceiling to service pools that are merely below
     * target.
     *
     * @param base the ceiling now in force
     * @param urgent pools holding leases about to expire
     * @param inProgress builds already in flight
     * @return the ceiling to use, which may equal {@code base}
     * @since 0.9.71+
     */
    static int elevateForUrgent(int base, int urgent, int inProgress) {
        if (urgent <= 0) {return base;}
        int need = inProgress + urgent;
        if (need <= base) {return base;}
        return Math.min(need, MAX_BUILD_CONCURRENCY);
    }

    /**
     * <p>Absolute ceiling on concurrent builds. Bounds elevation.
     */
    private static final int MAX_BUILD_CONCURRENCY = 96;

    /**
     * <p>Recomputes the concurrency ceiling for the dispatch pass about to run, from
     * the pools it wants to build, and records it on this instance.
     * <p>
     * Recomputed every pass rather than latched: an earlier version wrote the
     * elevated value into the static configured ceiling, so the lift survived
     * the urgency that caused it and the router never came back down.
     *
     * @param wanted the pools this pass wants to build
     * @return the ceiling for this pass, which may equal the adaptive one
     * @since 0.9.72+
     */
    int refreshUrgentCeiling(List<TunnelPool> wanted) {
        int urgentCount = countExpiryUrgent(wanted);
        int ceiling = elevateForUrgent(getAdaptiveMaxConcurrentBuilds(),
                                       urgentCount, _currentlyBuildingMap.size());
        _urgentMaxConcurrentBuilds = ceiling;
        if (ceiling > getAdaptiveMaxConcurrentBuilds() && _log.shouldInfo()) {
            // Throttled: the ceiling sits at its maximum for minutes at a time
            // while the build pass runs every couple of seconds, so 751 rows in
            // 33 minutes said the same thing. One row a minute, with the count
            // that is actually moving.
            _log.infoThrottled("urgent-ceiling", "Elevating build concurrency to " + ceiling +
                                     " -> " + urgentCount + " pools near tunnel expiry");
        }
        return ceiling;
    }

    /**
     * <p>How many pools the global dispatch budget must be able to serve at the same
     * time. Two pools can both reach their {@code MAX_INPROGRESS_PER_POOL_DIR} cap
     * at once, and the budget must not be below what that costs.
     *
     * @since 0.9.71+
     */
    private static final int SIMULTANEOUS_COLLAPSED_POOLS = 2;

    /**
     * <p>Pure form of the dispatch score, so the ordering can be pinned without
     * building pools.
     * <p>Tiers, highest first:
     * <ol>
     * <li>collapsed (no usable tunnel) — a pool with no service at all;</li>
     * <li>near-collapse (1-2 usable);</li>
     * <li>leases about to expire;</li>
     * <li>deficit against target;</li>
     * <li>paired balance — the direction behind its pair.</li>
     * </ol>
     * <p>Expiry sits above deficit and below near-collapse deliberately. A pool
     * holding fewer tunnels than target but with hours on its leases can wait a
     * cycle; a pool whose leases lapse in the pre-build window is losing its
     * service in minutes and the replacement needs that same window to build.
     * It stays below near-collapse so a genuinely thin pool is never starved by
     * a merely time-urgent one.
     * <p>The expiry bonus is capped at {@link #MAX_EXPIRY_BONUS} tunnels, so a
     * pool that keeps producing near-expiry tunnels cannot accumulate unbounded
     * priority — the urgency is consumed when the lease lapses.
     *
     * @param active usable tunnels in the pool
     * @param target the pool's target quantity, already floored at 2
     * @param pairedActive usable tunnels in the paired pool, for balance
     * @param nearExpiry live tunnels inside the pre-build window
     * @return the score, higher builds sooner
     * @since 0.9.71+
     */
    static int score(int active, int target, int pairedActive, int nearExpiry) {
        // Tier 1: collapsed (0 usable) outranks everything.
        if (active <= 0) {return 1 << 20;}
        int s = 0;
        // Tier 2: near-collapse (1-2 active) gets a large boost.
        if (active <= 2) {s += 1 << 16;}
        // Tier 3: leases about to expire. Capped, and additive rather than a
        // tier of its own, so priority tracks how much is expiring rather than
        // becoming a fixed boost once any lease is close.
        if (nearExpiry > 0) {s += Math.min(nearExpiry, MAX_EXPIRY_BONUS) * EXPIRY_BONUS_PER_TUNNEL;}
        // Tier 4: larger deficit builds sooner.
        s += Math.max(0, target - active) * 100;
        // Tier 5: paired balance - if this pool's pair is ahead, boost it.
        int behind = pairedActive - active;
        if (behind > 0) {s += behind * 10;}
        return s;
    }

    /**
     * <p>Tunnels near expiry at which the urgency bonus saturates. Beyond this,
     * counting more tunnels adds no priority, so one pool with a whole tier
     * about to lapse cannot outrank every other pool indefinitely.
     */
    private static final int MAX_EXPIRY_BONUS = 4;

    /**
     * <p>Score per near-expiry tunnel. Below a near-collapsed pool's boost and
     * above the largest ordinary deficit for a small pool, so expiry lifts a
     * nearly-full pool above a thinly-covered one without inverting the two.
     */
    private static final int EXPIRY_BONUS_PER_TUNNEL = 5000;

    /**
     * <p>Comparator for snapshotted {@code Object[2]} rows where
     * {@code row[0]} is the score (Integer) and {@code row[1]} is the
     * pool.  Higher score first, then stable tiebreaker.
     * Must never be called with rows from different array instances
     * (identityHashCode is only unique within one snapshot).
     */
    private static final Comparator<Object[]> SCORE_COMPARATOR =
            (a, b) -> {
                int cmp = Integer.compare((int) b[0], (int) a[0]);
                if (cmp != 0) return cmp;
                return Integer.compare(System.identityHashCode(a[1]), System.identityHashCode(b[1]));
            };

    /**
     * <p>Dispatch comparator for snapshotted {@code Object[3]} rows where
     * {@code row[0]} is the score (Integer), {@code row[1]} the pool and
     * {@code row[2]} the zero-hop emergency flag (Boolean): emergency
     * replacements go first regardless of deficit, then higher score
     * first.  Deliberately no identity-hash tiebreaker — Arrays.sort is
     * stable, so full ties keep their allocation order from
     * calculatePairedBuilds() instead of an arbitrary per-session order
     * that could starve one of two equally-ranked pools indefinitely.
     *
     * @since 0.9.71+
     */
    static final Comparator<Object[]> DISPATCH_COMPARATOR =
            (a, b) -> {
                int cmp = Boolean.compare((Boolean) b[2], (Boolean) a[2]);
                if (cmp != 0) {return cmp;}
                return Integer.compare((int) b[0], (int) a[0]);
            };

    /**
     * <p>Whether this pass should treat the pool as a zero-hop emergency:
     * a multi-hop-configured, non-ping pool currently serving traffic
     * through a length-1 bootstrap fallback.  Such tunnels provide no
     * anonymity, so their replacement gets an unconditional build floor
     * in calculatePairedBuilds() and first claim on dispatch slots in
     * {@link #run2()}.  Single shared definition so the allocation stage and the
     * dispatch stage can never disagree about which pools are urgent.
     *
     * @param pool candidate pool, non-null
     * @return true if the pool carries a zero-hop fallback it did not ask for
     * @since 0.9.71+
     */
    static boolean isZeroHopEmergency(TunnelPool pool) {
        String nick = pool.getSettings().getDestinationNickname();
        boolean isPing = nick != null && nick.startsWith("Ping");
        return !isPing && !pool.getSettings().isZeroHop()
               && pool.hasZeroHopFallback();
    }

    /**
     * <p>Effective tunnel-count target a pool builds toward.  Pools flagged
     * keepConfiguredQty (ping pools, and pools expressly configured for
     * zero hops where a length-1 tunnel IS the product) keep their
     * configured quantity; all others hold at least targetMin tunnels
     * per direction so a single failure can't empty the pool or starve
     * the LeaseSet.
     *
     * @param ctx router context, for the configurable floor and tuner buffer
     * @param s settings of the pool in question
     * @param keepConfiguredQuantity true to return the configured quantity verbatim
     * @return the effective target: the configured quantity when flagged,
     *         else at least 2
     * @since 0.9.71+
     */
    static int effectiveTarget(RouterContext ctx, TunnelPoolSettings s, boolean keepConfiguredQuantity) {
        int wantedCount = s.getTotalQuantity();
        if (keepConfiguredQuantity) {return wantedCount;}
        return Math.max(2, Math.max(getTunnelTargetMin(ctx),
                                    wantedCount + getTunnelTargetBuffer(ctx)));
    }

    /** <p>Build ids recently sent, for duplicate replies. */
    private final Set<Long> _recentBuildIds = new LinkedHashSet<>(129);
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for tunnel builds. */
    private final Log _log;
    /** <p>The tunnel pool manager we build for. */
    private final TunnelPoolManager _manager;
    /** <p>Tracks peers whose builds keep failing. */
    private final GhostPeerManager _ghostPeerManager;
    /** <p>Notify lock for the building map. */
    private final Object _currentlyBuilding; // Notify lock
    /** <p>Tunnels currently being built, by reply id. */
    private final ConcurrentHashMap<Long, PooledTunnelCreatorConfig> _currentlyBuildingMap; // indexed by ptcc.getReplyMessageId()
    /** <p>Recently finished builds, by reply id. */
    private final ConcurrentHashMap<Long, PooledTunnelCreatorConfig> _recentlyBuildingMap; // indexed by ptcc.getReplyMessageId()
    /** <p>True while the executor thread runs. */
    private volatile boolean _isRunning;
    /**
     * <p>True to force another build pass. run2() reads it under
     * {@link #_currentlyBuilding}, so every writer must hold that monitor too:
     * a write outside it can be reset by the pass before the pass ever sees it,
     * and the wakeup is then lost for the full {@link #LOOP_TIME}.
     */
    private boolean _repoll;
    /** <p>When the last build pass started. */
    private long _lastBuildPassTime;
    /** <p>Successful builds counted in the window. */
    private final AtomicInteger _buildSuccessCount = new AtomicInteger();
    /** <p>Failed builds counted in the window. */
    private final AtomicInteger _buildFailureCount = new AtomicInteger();
    /** <p>When each pool last rebuilt its tunnels. */
    private final ConcurrentHashMap<TunnelPool, Long> _lastRebuildTime = new ConcurrentHashMap<>(64);
    /**
     * <p>Throttle for peer-selection hot path: BldExecutor was pegging at 98%
     * in {@link ClientPeerSelector}.selectSingleHop → IBGWExcluder.contains
     * even after endpoint caching, because the tight loop called
     * pool.configureNewTunnel() for every wanted pool without per-pool
     * spacing.  Skip the heavy peer selection if this pool built within
     * the throttle window and still has builds in flight.  Entries are
     * dropped in {@link #shutdown()}/removePoolState() so the map cannot leak.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<TunnelPool, Long> _lastConfigureTime = new ConcurrentHashMap<>(16);
    /**
     * <p>Minimum interval between pool reconfigures. It is five dispatch passes
     * wide ({@link #MIN_BUILD_SPACING_MS}), so a pool that is throttled stays
     * throttled across several passes and every one of its queued entries in
     * those passes is decided by {@link #configureThrottled}.
     *
     * @since 0.9.72+ (package-visible for the cadence test)
     */
    static final long CONFIGURE_THROTTLE_MS = 10000L;

    /**
     * <p>Pure decision: is this pool held off from another reconfigure?
     * <p>The throttle protects the peer-selection hot path, and it is a rule
     * about a pool, not about one of its queued requests: once a pass has
     * configured a pool, the rest of that pool's entries in the wanted list
     * cannot be configured either. {@link #calculatePairedBuilds} adds a pool
     * once per build it wants, so a pool six builds short contributes twelve
     * entries and eleven of them are decided by this predicate.
     *
     * @param lastConfigureMs when the pool was last configured, null if never
     * @param now current time in ms, on the same clock as {@code lastConfigureMs}
     * @param throttleMs the minimum interval between reconfigures, ms
     * @param inProgress builds this pool already has in flight
     * @return true when a reconfigure of this pool would be skipped
     * @since 0.9.72+
     */
    static boolean configureThrottled(Long lastConfigureMs, long now, long throttleMs, int inProgress) {
        if (lastConfigureMs == null) {
            return false;
        }
        // A stamp in the future is a clock correction, not a configure that has
        // not happened yet: its age is negative, and holding the pool off for
        // the window plus the skew would punish it for NTP.
        long age = now - lastConfigureMs.longValue();
        return age >= 0 && age < throttleMs && inProgress >= 2;
    }
    /** <p>Timed-out builds counted in the window. */
    private final AtomicInteger _buildTimeoutCount = new AtomicInteger();
    /**
     * <p>Credits of "open session, no answer" per peer at the hop the request was
     * dispatched to, since the last tally row. The classification is the dominant
     * build failure on a live router - 8,367 of 10,492 client expiries in seven
     * hours on 2026-12-07 - and it is deliberately not punished on a single event
     * ({@link #shouldChargeGhostMark}), so nothing in the tree could say whether
     * those failures sit on many peers or on a few. This map is the measurement
     * that has to exist before any penalty is justified, and it is cleared with
     * each row, so it cannot grow.
     *
     * @see #silentHopTallyLine
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, AtomicInteger> _silentHopPeers = new ConcurrentHashMap<>();
    /** <p>Total credits in {@link #_silentHopPeers} since the last tally row. */
    private final AtomicInteger _silentHopCredits = new AtomicInteger();
    /**
     * <p>Credits to collect before one tally row. At the measured rate of about 20 a
     * minute this is one row every ten minutes - enough to name the peers without
     * one INFO line per expiry, which is the 110-a-minute mistake the LeaseSet
     * drop row just made.
     *
     * @since 0.9.72+
     */
    static final int SILENT_HOP_TALLY = 200;
    /**
     * <p>Peers named in one tally row.
     *
     * @since 0.9.72+
     */
    static final int SILENT_HOP_TOP_PEERS = 5;
    /**
     * <p>Sliding window of recent first-hop outcomes, the same shape as
     * {@link #_buildResults} but with its own membership, since the first-hop
     * timeout counts a different set of results than the build timeout does.
     * Replaces two lifetime counters that were never reset: their ratio
     * converged on the router's whole-uptime average, so the "adaptive"
     * first-hop timeout stopped responding to anything happening now.
     * @see #recordFirstHopOutcome
     * @since 0.9.72+
     */
    private final byte[] _firstHopResults = new byte[WINDOW_SIZE];
    /** <p>Write index into the first hop window. */
    private final AtomicInteger _firstHopWriteIndex = new AtomicInteger();
    /** <p>{@link #_firstHopResults} entry for a first hop that replied. */
    private static final byte FIRST_HOP_SUCCESS = 1;
    /** <p>{@link #_firstHopResults} entry for a first hop that did not. */
    private static final byte FIRST_HOP_FAILURE = 0;
    /**
     * <p>Sliding window of recent build results for smooth rate calculation.
     * Replaces the old counter-halving approach which caused sawtooth
     * oscillation in the timeout rate.  Each entry is a Result ordinal:
     * SUCCESS(0), BAD_RESPONSE(1), ..., TIMEOUT(10), etc.  The window
     * is indexed by a monotonically increasing counter modulo WINDOW_SIZE.
     *
     * @since 0.9.71+
     */
    static final int WINDOW_SIZE = 100;
    /** <p>Ring of recent build results. */
    private final byte[] _buildResults = new byte[WINDOW_SIZE];
    /**
     * <p>Ring of how long each of those builds took, in ms, parallel to
     * {@link #_buildResults} and written by the same index. A build that did not
     * succeed records 0: a timed-out build has no completion time, only the
     * deadline we gave up at, and recording that as a latency would make the
     * measurement of the network restate the timeout it is meant to check.
     *
     * @since 0.9.72+
     */
    private final long[] _buildLatencies = new long[WINDOW_SIZE];
    /** <p>Write index into the result and latency rings. */
    private final AtomicInteger _windowWriteIndex = new AtomicInteger();
    /**
     * <p>Entries in the reply-latency rings, deliberately larger than {@link #WINDOW_SIZE}.
     * <p>A rate needs only a handful of builds to be stable; a percentile has to reach a
     * fixed rank into its own sample, and at the 95th percentile that rank is the
     * 5th-slowest sample of the direction. On a 100-entry ring shared by both directions
     * that is the 5th-slowest of roughly 58 outbound replies - a slice about 16s wide on a
     * router resolving 368 builds a minute - so a single late reply moves the budget by a
     * seventeenth of its rank, and the budget answers individual replies rather than the
     * distribution. Measured live over 62 minutes: the outbound budget swung between its
     * 5,000ms floor and 18,000ms inside one run, and 103 of the 204 outbound builds that
     * were answered after their deadline were answered after a budget sitting on that
     * floor.
     * <p>1,024 entries is about three minutes of replies at that rate, so the percentile
     * is decided by ~600 samples of the fast direction and ~400 of the slow one, and a
     * burst of a few late replies cannot flip it while a sustained tail still can. Cost is
     * 9 KB and one allocation per recalculation; the write path is unchanged.
     *
     * @since 0.9.72+
     */
    static final int REPLY_RING_SIZE = 1024;
    /**
     * <p>Ring of how long every build reply we have ever seen took to arrive, in ms,
     * whether or not the build was still waiting for it. {@link #_replyDirections}
     * records which direction each sample belongs to.
     * <p>This, not {@link #_buildLatencies}, is what the reply budget is sized
     * from. A percentile taken only from builds that answered inside their
     * deadline cannot see a reply that arrived after it, so the budget truncates
     * the distribution it is meant to cover and then sizes itself from the
     * truncation. Measured on a live router over 1,723 inbound replies in 62
     * minutes: the answered-only 95th percentile was 18.2s against a 20s deadline,
     * while the 95th percentile including the 109 replies that arrived too late
     * was 28.4s. Those late replies are counted as failures and then adopted, so
     * the same tunnel was rebuilt and kept at once.
     *
     * @see #REPLY_RING_SIZE
     * @see #recordReplyLatency
     * @since 0.9.72+
     */
    private final long[] _replyLatencies = new long[REPLY_RING_SIZE];
    /** <p>{@link #_replyDirections} entry for a reply to an inbound build. */
    static final byte REPLY_INBOUND = 1;
    /** <p>{@link #_replyDirections} entry for a reply to an outbound build. */
    static final byte REPLY_OUTBOUND = 0;
    /** <p>Direction of each {@link #_replyLatencies} sample. */
    private final byte[] _replyDirections = new byte[REPLY_RING_SIZE];
    /** <p>Write index into the reply-latency rings. */
    private final AtomicInteger _replyWriteIndex = new AtomicInteger();
    /**
     * <p>How many recorded builds pass before the adaptive timeout is recalculated
     * from the window. Package-visible so the trigger can be tested without a
     * running router.
     *
     * @since 0.9.72+
     */
    static final int ADAPTIVE_TIMEOUT_RECALC_BUILDS = 50;
    /**
     * <p>Adaptive concurrency throttle: tracks the timeout rate and adjusts
     * maxConcurrentBuilds dynamically.  When timeout rate exceeds 30%,
     * builds are throttled to prevent overwhelming the IB reply path.
     * When timeout rate drops below 15% and success exceeds 80%,
     * concurrency is gradually restored.
     *
     * @since 0.9.71+
     */
    private volatile double _timeoutRate;
    /** <p>Current limit on concurrent builds. */
    private volatile int _adaptiveMaxConcurrentBuilds;
    /**
     * <p>Concurrency ceiling for the current dispatch pass: the adaptive ceiling,
     * lifted when expiry-urgent pools cannot be served at it. Recomputed at the
     * top of every pass, so the lift goes away as soon as the urgency does.
     * Elevation used to be written into the static configured ceiling instead,
     * which nothing ever lowered again - a single urgent burst left the router
     * permanently above its Tuner setting, and the throttle's restore step then
     * ramped back up to the elevated value rather than to the configured one.
     *
     * @see #refreshUrgentCeiling
     * @since 0.9.72+
     */
    private volatile int _urgentMaxConcurrentBuilds;
    /**
     * <p>First-hop failure history: tracks recent first-hop failures to avoid
     * repeatedly selecting peers that have recently failed as first hops.
     * Maps: Hash -&gt; [failureCount, lastFailureTimeMs].
     *
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, long[]> _firstHopFailureHistory = new ConcurrentHashMap<>(64);

    /**
     * <p>Bound on the first-hop failure history before expired entries are pruned.
     * Well above the number of peers any pool uses as first hops at one time,
     * so the prune only ever reclaims peers that have gone away.
     *
     * @since 0.9.72+
     */
    private static final int FIRST_HOP_HISTORY_MAX = 512;

    /**
     * <p>Last dispatch time per first-hop peer, for staggering builds.
     * Maps: Hash -&gt; dispatch timestamp in ms.
     *
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, Long> _lastDispatchTime = new ConcurrentHashMap<>(64);

    /**
     * <p>Bound on the first-hop stagger map before dead entries are pruned.
     * @since 0.9.71+
     */
    private static final int STAGGER_TRACK_MAX = 256;

    /**
     * <p>Maximum age (ms) for first-hop failure history entries.
     * Entries older than this are ignored during lookup.
     * Tunable via {@link net.i2p.router.Tuner}.
     *
     * @since 0.9.71+
     */
    private static volatile long _firstHopCooldownMs = 2 * 60 * 1000L;

    /**
     * <p>Number of failures within {@link #_firstHopCooldownMs}
     * required to skip a peer as first hop.  A single transient failure
     * should not permanently exclude a peer; repeated failures indicate
     * a persistent issue.
     *
     * @since 0.9.71+
     */
    private static volatile int _firstHopFailureThreshold = 3;

    /**
     * <p>The first-hop failure cooldown in milliseconds.
     * @return the cooldown in ms
     * @since 0.9.71+
     */
    public static long getFirstHopFailureCooldownMs() { return _firstHopCooldownMs; }
    /**
     * <p>Set the first-hop failure cooldown (called by Tuner).
     * @param ms cooldown in ms (60000-600000)
     * @since 0.9.71+
     */
    public static void setFirstHopFailureCooldownMs(long ms) { _firstHopCooldownMs = Math.max(60_000, Math.min(600_000, ms)); }
    /**
     * <p>The first-hop failure threshold count.
     * @return the failure count, 1-10, that triggers a first-hop cooldown
     * @since 0.9.71+
     */
    public static int getFirstHopFailureThreshold() { return _firstHopFailureThreshold; }
    /**
     * <p>Set the first-hop failure threshold (called by Tuner).
     * @param count threshold count (1-10)
     * @since 0.9.71+
     */
    public static void setFirstHopFailureThreshold(int count) { _firstHopFailureThreshold = Math.max(1, Math.min(10, count)); }
    /**
     * <p>Stale build pruning threshold fraction.  When the time elapsed
     * since a build was configured exceeds this fraction of the adaptive
     * timeout budget, the build is skipped (it would timeout anyway).
     * Expressed as percentage (e.g. 40 means 40%).  Tunable via {@link net.i2p.router.Tuner}.
     *
     * @since 0.9.71+
     */
    private static volatile int _staleBuildThresholdPct = 40;

    /**
     * <p>Maximum concurrent in-flight builds per pool per direction (inbound
     * or outbound).  Enforces fair build distribution across pools so no
     * single pool monopolizes build slots.  Each pool's inbound and
     * outbound directions are tracked independently, so a pool with
     * target 3/2 can have 2 in-flight inbound and 2 in-flight outbound
     * simultaneously.
     * Raised from 2 so incomplete-LeaseSet / depleted pools can stage
     * replacements in parallel without serializing on the configure throttle.
     *
     * @since 0.9.71+
     */
    private static final int MAX_PER_POOL_DIR = 4;

    /**
     * <p>The stale build pruning threshold percentage.
     * @return the threshold percentage (30-80)
     * @since 0.9.71+
     */
    public static int getStaleBuildThresholdPct() { return _staleBuildThresholdPct; }
    /**
     * <p>Set the stale build pruning threshold (called by Tuner).
     * @param val the threshold percentage (30-80)
     * @since 0.9.71+
     */
    public static void setStaleBuildThresholdPct(int val) { _staleBuildThresholdPct = Math.max(30, Math.min(80, val)); }
    /**
     * <p>Per-pool consecutive build failure tracking for backoff.
     * When a pool exceeds _consecutiveFailureThreshold, builds are
     * paused for _poolBackoffMs to prevent build storms.
     * Maps: TunnelPool -&gt; [consecutiveFailures, backoffUntilMs]
     * <p>
     * Threshold of 5 allows transient failures (network hiccups, slow peers)
     * without triggering premature backoff.  Previous threshold of 3 caused
     * cascading pool collapses: 3 failures → backoff → tunnels expire →
     * EMERGENCY → more failures → higher backoff counter → death spiral.
     * <p>
     * Backoff of 12s is long enough to avoid build storms but short enough
     * that tunnels expiring during backoff can be rebuilt before the pool
     * fully collapses.  Previous 8s was too short to prevent repeated storms
     * when the underlying issue was transient.
     */
    private static volatile int _consecutiveFailureThreshold = 5;
    /** <p>Current backoff between pool build passes. */
    private static volatile long _poolBackoffMs = 12 * 1000L;

    /**
     * <p>Jittered backoff: randomize within ±33% of {@link #_poolBackoffMs}
     * to prevent synchronized backoff where all pools are skipped in the
     * same cycle.  With a 12s base, the effective range is 8-16s.
     *
     * @return a jittered backoff duration in ms
     * @since 0.9.71+
     */
    private long jitteredBackoff() {
        long jitter = _poolBackoffMs / 3;
        return _poolBackoffMs - jitter + _context.random().nextLong(2 * jitter + 1);
    }

    /**
     * <p>The pool failure threshold.
     * @return the consecutive failure count, 1-20, that triggers pool backoff
     * @since 0.9.70+
     */
    public static int getPoolFailureThreshold() { return _consecutiveFailureThreshold; }
    /**
     * <p>The pool failure threshold.
     * @param val the threshold value (1-20)
     * @since 0.9.70+
     */
    public static void setPoolFailureThreshold(int val) { _consecutiveFailureThreshold = Math.max(1, Math.min(20, val)); }
    /**
     * <p>The pool backoff time in milliseconds.
     * @return the backoff in ms
     * @since 0.9.70+
     */
    public static long getPoolBackoffMs() { return _poolBackoffMs; }
    /**
     * <p>The pool backoff time in milliseconds.
     * @param val the backoff in ms (1000-60000)
     * @since 0.9.70+
     */
    public static void setPoolBackoffMs(long val) { _poolBackoffMs = Math.max(1000, Math.min(60000, val)); }
    /** <p>Per-pool failure tracking state. */
    private final ConcurrentHashMap<TunnelPool, long[]> _poolFailureState = new ConcurrentHashMap<>(64);
    /** <p>When the keepalive pass last ran. */
    private long _lastKeepAliveTime;
    /**
     * <p>Reply budget for an inbound build, sized from inbound builds' own measured
     * latency. Kept apart from the outbound budget because the two directions do
     * not answer on the same clock - see {@link #deadlineFor(boolean)}.
     */
    private volatile long _adaptiveDeadlineInbound;
    /** <p>Reply budget for an outbound build, sized from outbound builds' own latency. */
    private volatile long _adaptiveDeadlineOutbound;

    /**
     * <p>The reply budget for one build direction.
     * <p>Direction is split because the two directions are not comparable
     * measurements. Over 1,392 answered builds on a live router, an outbound
     * client build was answered at the 95th percentile in 1.5s while an inbound
     * client build took 32s, and inbound builds timed out at roughly twice the
     * outbound rate. One shared budget sized by the slower direction held every
     * failed outbound build for a median 34s to learn what a 1.5s answer already
     * said; one sized by the faster direction discarded inbound builds whose
     * reply was still on its way.
     *
     * @param inbound true for an inbound (IB) build, false for an outbound one
     * @return the per-build reply budget in ms, before the length, load and RTT
     *         adjustments applied by {@link #computeAdaptiveTimeout}
     * @since 0.9.72+
     */
    long deadlineFor(boolean inbound) {
        return inbound ? _adaptiveDeadlineInbound : _adaptiveDeadlineOutbound;
    }
    /** <p>Current adaptive first hop timeout. */
    private volatile long _adaptiveFirstHopTimeout;

    /**
     * <p>The tunnel lifetime from config, delegated to TunnelPool.
     *
     * @param ctx the router context
     * @return the tunnel lifetime in milliseconds
     */
    static int getTunnelLifetime(RouterContext ctx) {
        return TunnelPool.getTunnelLifetime(ctx);
    }

    /**
     * <p>The target build buffer from config or default (0).
     * Extra tunnels to maintain beyond the configured quantity.
     * Tunable via {@code i2p.tunnel.targetBuffer} (default: 0).
     * Tuned value overrides config, when set by the Tuner.
     * @since 0.9.71+
     */
    private static volatile int _tunedTargetBuffer = -1;

    /**
     * <p>The target build buffer from config or default (0).
     * Extra tunnels to maintain beyond the configured quantity.
     * Tunable via {@code i2p.tunnel.targetBuffer} (default: 0).
     *
     * @param ctx the router context
     * @return the target buffer count
     */
    public static int getTunnelTargetBuffer(RouterContext ctx) {
        int tuned = _tunedTargetBuffer;
        if (tuned >= 0) return tuned;
        return ctx != null ? ctx.getProperty("i2p.tunnel.targetBuffer", 0) : 0;
    }

    /**
     * <p>Set the target build buffer (called by Tuner).
     *
     * @param count the target buffer count
     * @since 0.9.71+
     */
    public static void setTunnelTargetBuffer(int count) { _tunedTargetBuffer = count; }

    /**
     * <p>The GOOD deficit throttle interval from config or default (30s).
     * Minimum time between GOOD-tunnel deficit rebuilds for non-critical pools.
     * Tunable via {@code i2p.tunnel.goodDeficitThrottle} (default: 30000).
     * Tuned value overrides config, when set by the Tuner.
     * @since 0.9.71+
     */
    private static volatile long _tunedGoodDeficitThrottle = -1;

    /**
     * <p>The GOOD deficit throttle interval from config or default (30s).
     * Minimum time between GOOD-tunnel deficit rebuilds for non-critical pools.
     * Tunable via {@code i2p.tunnel.goodDeficitThrottle} (default: 30000).
     *
     * @param ctx the router context
     * @return the throttle interval in milliseconds
     */
    public static long getGoodDeficitThrottle(RouterContext ctx) {
        long tuned = _tunedGoodDeficitThrottle;
        if (tuned >= 0) return tuned;
        return ctx.getProperty("i2p.tunnel.goodDeficitThrottle", 30000);
    }

    /**
     * <p>Set the GOOD deficit throttle interval (called by Tuner).
     *
     * @param ms the throttle interval in milliseconds
     * @since 0.9.71+
     */
    public static void setGoodDeficitThrottle(long ms) { _tunedGoodDeficitThrottle = ms; }
    /**
     * <p>The maximum number of concurrent tunnel builds allowed.
     * Calculated based on CPU cores and configurable multiplier.
     *
     * @since 0.9.70+ configurable via setter
     */
    private static volatile int _maxConcurrentBuilds = Math.max(SystemVersion.getCores() * 4, 32);

    /**
     * <p>The maximum number of concurrent builds allowed.
     * @return maximum concurrent builds
     * @since 0.9.70+
     */
    public static int getMaxConcurrentBuilds() { return _maxConcurrentBuilds; }

    /**
     * <p>The adaptive maximum concurrent builds, adjusted based on the
     * current timeout rate.  Returns the throttled value when the
     * timeout rate exceeds {@link #_concurrencyThrottleThreshold},
     * otherwise returns the configured maximum.
     *
     * @return adaptive maximum concurrent builds
     * @since 0.9.71+
     */
    int getAdaptiveMaxConcurrentBuilds() { return _adaptiveMaxConcurrentBuilds; }

    /**
     * <p>The concurrency ceiling in force for the current dispatch pass, the adaptive
     * one lifted for expiry-urgent pools.
     *
     * @return the ceiling this pass builds under
     * @since 0.9.72+
     */
    int getUrgentMaxConcurrentBuilds() { return _urgentMaxConcurrentBuilds; }

    /**
     * <p>The current timeout rate (0.0-1.0) for adaptive throttling.
     *
     * @return the timeout rate
     * @since 0.9.71+
     */
    double getTimeoutRate() { return _timeoutRate; }

    /**
     * <p>Package-visible for tests: returns how many results are in the window.
     * @return number of results recorded so far, saturating at the 100-slot window
     * @since 0.9.71+
     */
    int getWindowCount() { return Math.min(_windowWriteIndex.get(), WINDOW_SIZE); }

    /**
     * <p>Package-visible for tests: returns how many first-hop outcomes are in the
     * window. Saturates at the window size, which is the point - the lifetime
     * counters this replaced kept growing, so the first-hop success rate was
     * diluted by history the window no longer held.
     * @return number of outcomes recorded so far, saturating at the 100-slot window
     * @since 0.9.72+
     */
    int getFirstHopWindowCount() { return firstHopWindowCount(_firstHopWriteIndex.get()); }

    /**
     * <p>Package-visible for tests: returns the successes among the first-hop
     * outcomes currently in the window.
     * @return number of successes in the window
     * @since 0.9.72+
     */
    int getFirstHopSuccessCount() {
        return firstHopSuccessCount(_firstHopResults, getFirstHopWindowCount());
    }

    /**
     * <p>The maximum number of concurrent builds allowed.
     * @param val the maximum concurrent builds
     * @since 0.9.70+
     */
    public static void setMaxConcurrentBuilds(int val) { _maxConcurrentBuilds = Math.max(8, Math.min(256, val)); }

    /** <p>Interval between executor passes. */
    private static final int LOOP_TIME = 15000;

    /**
     * <p>Minimum time between consecutive build passes.  Fast build completions
     * wake the loop (buildComplete notifyAll), so without a floor the loop
     * re-passes near-continuously during a cascade (~180 builds/min observed)
     * instead of building in fewer, higher-quality bursts. The same window is
     * the per-first-hop dispatch spacing guard in buildTunnel().
     * @since 0.9.71+
     */
    static final int MIN_BUILD_SPACING_MS = 2000;

    /**
     * <p>How many builds may be in flight to the same first hop at once.
     * <p>One was the original rule, and it is what the build pipeline spends itself
     * on: the candidate ordering prefers the peers with the best build record, and
     * those are the peers we are constantly building to, so a batch of candidates
     * came back full of hops the quality loop then rejected. Measured live over six
     * minutes: 8,003 first-hop rejections reading "It already carries another
     * build", 283 selections that spent all sixteen attempts and accepted nobody,
     * and every client pool falling back to a leftover hop. Of the builds the
     * dispatch gate held back, 87% were held against a hop carrying exactly one
     * build - one, not a pile.
     * <p>Two bounds the cost rather than removing it. A peer never has more than two
     * build requests of ours outstanding, so we cannot hammer it, and no single
     * gateway can end up first hop to a large share of our client pools, so the
     * correlation a shared gateway buys an observer stays bounded. The per-hop
     * dispatch spacing in {@link #MIN_BUILD_SPACING_MS} still applies to a hop that
     * is idle, so reusing a hop that just finished a build is still paced.
     *
     * @since 0.9.72+
     */
    static final int MAX_BUILDS_PER_FIRST_HOP = 2;

    /**
     * <p>Fastest completed build that still wakes the build loop. Anything quicker
     * is the no-network shape - the first-hop fail job fires one per outstanding
     * request - and waking the loop for each of them burns CPU instead of
     * waiting for the next pass.
     * @since 0.9.72+
     */
    private static final int MIN_REPOLL_BUILD_TIME_MS = 250;

    /**
     * <p>Pool-backoff counting excludes results that are not peer failures:
     * SUCCESS, DUP_ID (already handled), REJECT (peer said no),
     * NO_TUNNELS (local resource condition), NO_NETDB (local netdb miss),
     * and SKIPPED (local policy, no build dispatched).
     *
     * @param result the build result
     * @return true if the result increments the pool consecutive-failure counter
     * @since 0.9.71+
     */
    static boolean countsAsPoolFailure(Result result) {
        return result != Result.SUCCESS && result != Result.DUP_ID &&
               result != Result.REJECT && result != Result.NO_TUNNELS &&
               result != Result.NO_NETDB && result != Result.SKIPPED;
    }

    /**
     * <p>Pure decision: did this build get an answer, so the time it waited is a
     * reply time rather than a timeout budget?
     * <p>{@code TIMEOUT} is a deadline expiring. Publishing it would put the deadline
     * itself into the distribution of reply times - the same number the deadline is
     * derived from, read back as evidence about replies, which is the circularity
     * this partition exists to prevent. {@code NO_TUNNELS}, {@code NO_NETDB} and
     * {@code SKIPPED} never left this router, so there was no reply to wait for.
     * {@code LATE_ANSWER} is an answer and belongs in the distribution more than
     * anywhere else - it is the half the timeout charged first.
     * <p>Independent of {@link #countsAsPoolFailure(Result)}: a REJECT is an answer
     * and is not a pool failure, and a TIMEOUT is neither.
     *
     * @param result how the build finished
     * @return true when a peer answered this build
     * @since 0.9.72+
     */
    static boolean answersABuild(Result result) {
        return result == Result.SUCCESS || result == Result.REJECT ||
               result == Result.BAD_RESPONSE || result == Result.DUP_ID ||
               result == Result.LATE_ANSWER;
    }

    /**
     * <p>Remaining build-pass spacing in ms: 0 when the spacing floor since the
     * last pass is satisfied, otherwise the time still left to wait.
     *
     * @param lastPassTime the end of the last build pass in ms
     * @param now the current time in ms
     * @return ms still to wait, 0 if the floor is met
     * @since 0.9.71+
     */
    static long spacingDelay(long lastPassTime, long now) {
        return Math.max(0, MIN_BUILD_SPACING_MS - (now - lastPassTime));
    }

    /**
     * <p>How much of the dispatch-spacing window a first hop is still inside, i.e.
     * how long a build to it would have to wait. Pure decision helper.
     * <p>Unlike {@link #spacingDelay(long, long)}, which paces whole build
     * passes, this guards one peer: two builds dispatched to the same first hop
     * inside the window are the second one being spent on a peer that is already
     * carrying a build. The caller holds the build off that hop and asks the pool
     * for another one, so the window is the only thing keeping a peer from
     * receiving two requests inside two seconds, and a hop never dispatched to
     * is never held.
     *
     * @param lastDispatch when that hop last had a build dispatched to it, in ms,
     *                     or 0 when it never has
     * @param now the current time in ms
     * @param window the dispatch-spacing window in ms
     * @return ms still inside the window, 0 if the hop is clear to dispatch to; a
     *         dispatch stamped ahead of now holds the hop for exactly the window
     * @since 0.9.72+
     */
    static long staggerHoldMs(long lastDispatch, long now, int window) {
        if (lastDispatch <= 0) {return 0;}
        // Clamped at zero elapsed: a dispatch stamped ahead of us - a clock step
        // backwards - holds the hop for the window, not for the window plus the
        // skew, which is how a single NTP jump could park a first hop for minutes.
        long elapsed = Math.max(0L, now - lastDispatch);
        return Math.max(0, window - elapsed);
    }

    /** <p>Pools considered per build pass. */
    private static final int TUNNEL_POOLS = 8;
    /** <p>keepAlive() cadence in the executor loop (see run2()). */
    private static final long KEEPALIVE_INTERVAL_MS = 30 * 1000L;

    /**
     * <p>Returns the startup grace period for builds.
     *
     * @param ctx the router context
     * @return the grace period, in ms
     */
    private static long getGracePeriod(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.build.gracePeriod", 60*1000);
    }
    /** <p>Rate stat periods for the build statistics. */
    private static final long[] RATES = { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Stat name for a build added to the building map whose first hop carried no
     * creation timestamp, so the expiry scan's age would have been meaningless
     * and the build would have held its slot for the life of the router. Each
     * write means the timestamp was backfilled with the current time.
     */
    static final String STAT_BACKFILLED_CREATION = "tunnel.buildConfig.backfilledCreation";

    /**
     * <p>Stat name for an expired build attributed to a first hop with no creation
     * timestamp - the one expiry reason the eviction cannot be blamed on a peer,
     * so it says the build was recorded wrong rather than answered late.
     */
    static final String STAT_EXPIRE_NO_CREATION = "tunnel.buildExpire.noCreation";

    /**
     * <p>Stat name for an expired build whose reply message id was already in the
     * recently-building map - the reply thread and the expiry scan both reached
     * for the same id, so the build was already accounted for elsewhere.
     */
    static final String STAT_EXPIRE_ID_COLLISION = "tunnel.buildExpire.idCollision";

    /**
     * <p>Stat name for a client build whose reply arrived after the build had already
     * been expired from the building map. The value is the reply's round trip, so
     * the rate's mean is the late tail's duration and its count is how many builds
     * the budget missed but the network still delivered.
     *
     * @since 0.9.72+
     */
    static final String STAT_LATE_CLIENT = "tunnel.buildClientLate";

    /**
     * <p>Stat name for a tuning window in which the reply budget the measured build
     * latencies asked for was cut off by the headroom bound over the operator's base.
     * The value is how much more the measurement wanted, in ms, so the rate's mean is
     * how far the bound sits under the network's own evidence and its count is how
     * many windows the bound, not the network, set the budget.
     *
     * @since 0.9.72+
     */
    static final String STAT_DEADLINE_CLAMPED = "tunnel.buildDeadlineClamped";

    /**
     * <p>Stat name for an exploratory build answered after its deadline, for the same
     * reason as {@link #STAT_LATE_CLIENT} and kept apart because the two directions
     * are budgeted and diagnosed separately.
     *
     * @since 0.9.72+
     */
    static final String STAT_LATE_EXPLORATORY = "tunnel.buildExploratoryLate";

    /**
     * <p>Stat name for the build slots one dispatch pass was allowed to spend, after
     * the concurrency ceiling, the per-iteration cap and the transport backpressure
     * have all had their say. The mean is the cap actually in force: the configured
     * ceiling of 96 says nothing when every pass runs at 3.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_SLOTS = "tunnel.buildPassSlots";

    /**
     * <p>Stat name for the build requests one dispatch pass actually dispatched.
     * <p>{@link #STAT_PASS_SLOTS} is what the pass was <i>allowed</i> to spend, and a
     * budget cannot be judged against it: the Tuner's per-pass build budgets are tuned
     * from starvation, and a pass that starves builds while dispatching far less than it
     * was allowed is bounded by the concurrency ceiling, by the configure throttle or by
     * plain lack of demand - not by the budget. Measured live over 62 minutes: 30.4 slots
     * a pass against 12.6 builds actually dispatched, with the Tuner still walking its
     * urgent allowance up to the 32 ceiling of its band because builds were going unserved.
     * Without this counter, an allowance that is not the constraint and an allowance that
     * is read identically.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_STARTED = "tunnel.buildPassStarted";

    /**
     * <p>Stat name for the build requests a dispatch pass queued and then left with
     * no slot.
     * <p>Requests, not pools: {@link #calculatePairedBuilds} adds a pool to the
     * wanted list once per build it wants, so one pool short of six tunnels in both
     * directions is twelve entries. Measured live over 74 min on 2026-12-08 the
     * pass queued 272 entries per pass against 3 slots while holding 20 pools -
     * read as pools, that number says 272 pools want a build and sends the reader
     * after a pool-count bug that does not exist. The pool count is a separate
     * number, printed beside it in the DEBUG row.
     * <p>Named {@code buildPassStarvedPools} until this measurement; the name was
     * the error, not the count.
     * <p>A starved entry is not a build that failed. The pool re-queues it and the
     * next pass runs about two seconds later, so this is queue depth, not tunnels
     * that went unbuilt: measured live over 27 min it read 18.5 to 22.7 entries a
     * pass on a router that built 59-72% of its client tunnels, and the pass
     * dispatched 9.5 to 12.6 of the 16 slots it was given. Reading it as starvation
     * is what walked the urgent allowance to the 32 ceiling of its band on an
     * allowance no pass ever spent.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_STARVED = "tunnel.buildPassStarvedBuilds";

    /**
     * <p>Stat name for how many of a pass's queued build requests belonged to a pool
     * that cannot wait - one collapsed, or one holding leases about to lapse.
     * <p>The per-iteration cap already spends its allowance on these first, never below
     * {@link #MAX_URGENT_PASS_BUILDS} per pass, and the other two pass counters
     * cannot show whether that allowance was the binding constraint: 8 slots against
     * 260 queued builds reads the same whether 8 of them were urgent or none were.
     * Measured live over 8h45m the cap sat at 8.0 with 248.7 builds starved per pass,
     * and nothing recorded how much of the 8 that urgency had already claimed.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_URGENT = "tunnel.buildPassUrgentWanted";

    /**
     * <p>Tally index: build requests queued because a pool holds no active tunnel.
     *
     * @since 0.9.72+
     */
    static final int DEMAND_COLLAPSED = 0;

    /**
     * <p>Tally index: build requests queued because the only tunnel standing for a
     * pool is a zero-hop fallback, which carries no anonymity.
     *
     * @since 0.9.72+
     */
    static final int DEMAND_ZERO_HOP = 1;

    /**
     * <p>Tally index: build requests queued to fill a pool below its target.
     *
     * @since 0.9.72+
     */
    static final int DEMAND_SHORTFALL = 2;

    /**
     * <p>Tally index: build requests queued to replace tunnels that are still good and
     * merely approaching expiry, including the latency-motivated replacements.
     *
     * @since 0.9.72+
     */
    static final int DEMAND_EXPIRY = 3;

    /** <p>How many reasons the per-pass demand tally separates.</p> */
    static final int DEMAND_REASONS = 4;

    /**
     * <p>Stat name for each entry of the per-pass demand tally, in tally order.
     * <p>The pass counters say how many builds were queued and how many slots existed
     * - 27.8 urgent requests a pass against 8.4 slots - and nothing said what the
     * requests were for, so the 3.4x oversubscription could only be argued about. A
     * pool replacing tunnels that expire on schedule wants something different from a
     * pool that has lost every tunnel, and the rationing policy cannot tell them apart
     * until they are counted apart.
     *
     * @since 0.9.72+
     */
    static final String[] DEMAND_STATS = {
        "tunnel.buildDemandCollapsed", "tunnel.buildDemandZeroHop",
        "tunnel.buildDemandShortfall", "tunnel.buildDemandExpiry"
    };

    /**
     * <p>Console description for each entry of the per-pass demand tally, in the same
     * order as {@link #DEMAND_STATS}, so a new reason cannot be registered without a
     * description and the two arrays stay the same length.
     *
     * @since 0.9.72+
     */
    static final String[] DEMAND_DESCRIPTIONS = {
        "Builds queued for a pool with no active tunnel",
        "Builds queued for a pool left on a zero-hop tunnel",
        "Builds queued to fill a pool below its target",
        "Builds queued to replace tunnels before they expire"
    };

    /**
     * <p>What the deadline of an unanswered build says about how the request left.
     * <p>Measured live on 2026-12-22 over 19 minutes: 1,207 builds expired with no
     * reply, every one of them had a {@code Request sent to:} row, they spread over
     * 321 distinct peers with no peer asked more than four times, and the replies that
     * did arrive took 2.6s on average. That rules out slow peers and a few bad
     * gateways, and leaves a question about the path at the moment of the send that
     * nothing in the router recorded - by the deadline, the session state has moved.
     * These verdicts are that record: how the request left, plus whether the session
     * that carried it is still up when the deadline passes.
     *
     * @since 0.9.72+
     */
    enum PathVerdict {
        /** <p>Sent over a live session, now gone - the reply most likely died with it. */
        SESSION_DROPPED,
        /** <p>Sent over a live session that is still up - the hop answered nothing on a working path. */
        SESSION_HELD,
        /** <p>Sent while the session to the hop was still being established. */
        DURING_HANDSHAKE,
        /** <p>Carried by one of our own tunnels, an exploratory one or the paired one. */
        VIA_TUNNEL,
        /** <p>No send was recorded, so the deadline says nothing about any path. */
        UNKNOWN
    }

    /**
     * <p>Stat name for each {@link PathVerdict} worth a counter, in the enum's own
     * order, so a verdict added to the enum cannot skip its counter.
     * <p>Named for the unanswered build, not for the timeout: the console's
     * Prometheus exporter names a metric family after a unit token in the stat name,
     * so a count whose name holds "Timeout" is exported as a duration. These four
     * were first exported that way on 2026-12-23, one day after they landed, while
     * /stats showed them as event counts.
     *
     * @since 0.9.72+
     */
    static final String[] PATH_VERDICT_STATS = {
        "tunnel.buildUnansweredSessionDropped", "tunnel.buildUnansweredSessionHeld",
        "tunnel.buildUnansweredDuringHandshake", "tunnel.buildUnansweredViaTunnel"
    };

    /**
     * <p>Console description for each entry of {@link #PATH_VERDICT_STATS}, in the
     * same order.
     *
     * @since 0.9.72+
     */
    static final String[] PATH_VERDICT_DESCRIPTIONS = {
        "Unanswered builds whose peer session dropped before the deadline",
        "Unanswered builds whose peer session stayed up",
        "Unanswered builds sent while the peer session was still opening",
        "Unanswered builds sent through one of our own tunnels"
    };

    /**
     * <p>Stat name for the unanswered builds whose carrier tunnel had reached its own
     * end by the reply deadline.
     * <p>{@link #PATH_VERDICT_STATS} says a request rode one of our tunnels; this pair
     * says whether that tunnel was still there when the reply was due, which is the
     * half that decides the fix. A carrier that dies inside the reply window is a
     * carrier to re-pick at dispatch; a carrier that was live is a hop that answered
     * nothing. On a live router on 2026-12-23, 402 of 646 unanswered builds rode one of
     * our tunnels and neither half could be told from the other.
     *
     * @since 0.9.72+
     */
    static final String STAT_UNANSWERED_CARRIER_GONE = "tunnel.buildUnansweredCarrierGone";

    /**
     * <p>Stat name for the unanswered builds whose carrier tunnel was still within its
     * lifetime at the reply deadline - the companion of
     * {@link #STAT_UNANSWERED_CARRIER_GONE}, and the one that says the carrier was not
     * the fault.
     *
     * @since 0.9.72+
     */
    static final String STAT_UNANSWERED_CARRIER_LIVE = "tunnel.buildUnansweredCarrierLive";

    /**
     * <p>Stat name for an unanswered inbound build whose carrier tunnel's own endpoint
     * was the gateway being asked, so the peer that failed to answer was the far end of
     * a tunnel we already hold.
     * <p>Read beside {@link BuildRequestor#STAT_INBOUND_DISPATCH_ENDPOINT}: the pair
     * says whether inbound builds fail in the case where the carrier answers directly
     * or in the case where it must hand the request to a peer outside the tunnel. The
     * first hop is the one to penalise in the first case; the second is a delivery
     * problem no hop penalty reaches.
     *
     * @since 0.9.72+
     */
    static final String STAT_UNANSWERED_CARRIER_ENDPOINT = "tunnel.buildUnansweredCarrierEndpoint";

    /**
     * <p>Stat name for an unanswered inbound build the carrier tunnel had to forward on
     * to a peer outside it - the companion of
     * {@link #STAT_UNANSWERED_CARRIER_ENDPOINT}.
     *
     * @since 0.9.72+
     */
    static final String STAT_UNANSWERED_CARRIER_FORWARD = "tunnel.buildUnansweredCarrierForward";

    /**
     * <p>Stat name for the queued build requests this pass set aside because their
     * pool is inside the configure throttle and could not have been configured
     * by this pass at all.
     * <p>The pass counts what it spent, and until now a deferral counted as
     * spent: the loop stamps the configure time on a pool's first entry, so
     * every later entry that pool holds in the same list was deferred, and each
     * deferral still took one of the pass's slots. Measured live on 2026-12-09
     * over 38 passes: 16 slots a pass, 14.6 of them spent on a deferral, and
     * 1.4 builds started. The count is what shows whether that is fixed.
     * <p>Named for the requests, not the pools: a pool wanting four builds is one
     * pool and four entries, and the value has always been the entries. On a live
     * router on 2026-12-23 the two read 51.8 and 14.7 per pass a minute apart, so
     * a reader who took the name literally could not tell a throttle holding off
     * fifty pools from one holding four pools four times each - which is the
     * distinction the throttle's own window turns on.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_THROTTLED_BUILDS = "tunnel.buildPassThrottledBuilds";

    /**
     * <p>Stat name for the distinct pools this pass set aside behind the configure
     * throttle, the companion of {@link #STAT_PASS_THROTTLED_BUILDS}.
     * <p>The pair is what makes the throttle measurable: entries say what the pass
     * gave back, pools say how many destinations are waiting on a 10s window. A
     * pass that starts 7 builds while holding 15 pools off is a different fault
     * from one that starts 7 while holding 2 pools off, and only the second count
     * can tell them apart.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_THROTTLED_POOLS = "tunnel.buildPassThrottledPools";

    /**
     * <p>Stat name for the build slots a dispatch pass spent without configuring a
     * tunnel for them - entries taken off the queue, a slot charged for each, and no
     * build handed to {@link #buildTunnel}.
     * <p>This is the term that made the slot budget unreadable. On a live router on
     * 2026-12-23 a pass was allowed 12.88 slots and dispatched 6.56 builds, and the
     * 6.32 difference looked like rationing: the configure throttle was being read as
     * holding pools off while slots sat idle. It was not - a throttled entry is set
     * aside before the loop or refunded inside it, so it never costs a slot. The gap is
     * entries whose {@code configureNewTunnel()} came back null: no selectable peers, a
     * peer's RouterInfo gone after selection, or a target still pre-connecting. Nothing
     * counted them, so the only way to see them was to subtract two other counters.
     * <p>Counted per pass, only when non-zero, so the average is "how many when it
     * happens" rather than a mean diluted by the passes that configured everything.
     *
     * @since 0.9.72+
     */
    static final String STAT_PASS_NO_CONFIG = "tunnel.buildPassNoConfig";

    /**
     * <p>Check if full statistics are enabled.
     * @return true if full statistics are enabled
     */
    public boolean fullStats() {return _context.getBooleanProperty("stat.full");}

    /** <p>Build result enumeration. @since 0.9.53. */
    enum Result {
        /** <p>Build succeeded. */
        SUCCESS,
        /** <p>Build was rejected. */
        REJECT,
        /** <p>Build timed out. */
        TIMEOUT,
        /** <p>Bad response received. */
        BAD_RESPONSE,
        /** <p>Duplicate build ID. */
        DUP_ID,
        /** <p>No paired or exploratory tunnel was available to send the build. */
        NO_TUNNELS,
        /** <p>A hop's RouterInfo was not available in the local netdb. */
        NO_NETDB,
        /** <p>Build configuration skipped by local policy before dispatch. */
        SKIPPED,
        /** <p>Other failure. */
        OTHER_FAILURE,
        /**
         * <p>A build the expiry scan had already charged as a timeout was answered
         * afterwards. Recorded in the outcome window beside that timeout, not in place of
         * it, so the window keeps one entry per build attempt and the rate the concurrency
         * throttle and the pass-cap ladder are decided from can take the answered half back
         * out. See {@link #updateBuildStats}.
         */
        LATE_ANSWER
    }

    /**
     * <p>Create the counters the build path writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The three build-bookkeeping counters at the end of this list were in that
     * state: each one records why a build slot was held, reclaimed or attributed
     * the way it was, and every sample was thrown away while the outcome counters
     * beside them reported normally. The names are constants shared by the write
     * sites and this registration so the two cannot drift apart.
     * <p>
     * All of them are required, not plain: {@code createRateStat()} is a no-op
     * unless <code>stat.full</code> is set, and its default is false.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRequiredRateStat("tunnel.buildFailFirstHop", "OB tunnel build failures (can't contact 1st hop)", "Tunnels", RATES);
        // P-9's open question: is an unanswered build a hop that ignored us, or a
        // request that never left our queue because a transport handshake to that
        // hop was running? preConnectTo() starts that handshake, and the 60s
        // outbound-message expiry can outlast a 10-28s build deadline, so the
        // build would be abandoned while its request sat behind the handshake.
        // Counted at dispatch, direct sends only - a request routed through an
        // exploratory tunnel never waits on a handshake and is not counted. Read
        // beside tunnel.buildRequestTime (4,700 builds an hour, 63% answered), it
        // is the share of builds handed to the transport with no session running.
        stats.createRequiredRateStat("tunnel.buildDispatchNoSession",
                                     "Build requests sent direct with no session to the contacted hop",
                                     "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildClientExpire", "No response to a client tunnel build request", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.buildClientReject", "Response time for a client tunnel build rejection (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.buildClientSuccess", "Response time for a successful client tunnel build (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.buildClientSlow", "Client builds that took over 5s (the tail, not the mean)", "Tunnels [Participating]", RATES);
        // A reply that arrived after its build was expired: the count is how many
        // deadlines were missed, the value is how late. This is the only signal that
        // separates a network answering slowly from peers that never answer, and the
        // reply budget is sized from it.
        stats.createRequiredRateStat(STAT_LATE_CLIENT,
                                     "Client build reply arrived after the build expired (ms)",
                                     "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat(STAT_LATE_EXPLORATORY,
                                     "Exploratory reply arrived after the build expired (ms)",
                                     "Tunnels [Exploratory]", RATES);
        // The reply budget's headroom bound, in action: the count is how many tuning
        // windows the bound set the budget rather than the measured latencies, the
        // value is the ms of budget it cut off. A budget pinned at its ceiling and a
        // budget the network asked for look identical in the DEBUG row unless this
        // says which is which.
        stats.createRequiredRateStat(STAT_DEADLINE_CLAMPED,
                                     "Build budget cut off by its ceiling (ms)",
                                     "Tunnels", RATES);
        // The expiry scan charges an unanswered build's contacted hop a first-hop
        // strike; a reply that lands later contradicts that charge, and the strike
        // is what keeps the peer out of selection afterwards. Counting the clears
        // beside tunnel.buildClientExpire is the share of "no response" charges a
        // reply later contradicted.
        stats.createRequiredRateStat("tunnel.buildLateStrikeCleared",
                                     "First-hop strikes cleared by a build reply that arrived late",
                                     "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildExploratoryExpire", "No response to an exploratory tunnel build request", "Tunnels [Exploratory]", RATES);
        stats.createRequiredRateStat("tunnel.buildExploratoryReject", "Response time for an exploratory tunnel build rejection (ms)", "Tunnels [Exploratory]", RATES);
        // Per-hop expiry attribution: which position failed to answer, split by the
        // state it was in. Registered up front because addRateData drops names that
        // were never created, so the name generator in BuildHopAttribution would
        // otherwise record nothing at all.
        for (int hop : BuildHopAttribution.registeredHopIndexes()) {
            for (String classification : BuildHopAttribution.registeredClassifications()) {
                stats.createRequiredRateStat(
                    BuildHopAttribution.statName(hop, classification),
                    "Expired builds: hop " + hop + " was " + classification,
                    "Tunnels [Participating]", RATES);
            }
        }
        stats.createRequiredRateStat("tunnel.buildExploratorySuccess", "Response time for a successful exploratory tunnel build (ms)", "Tunnels [Exploratory]", RATES);
        stats.createRequiredRateStat("tunnel.buildExploratorySlow", "Exploratory builds that took over 5s (the tail, not the mean)", "Tunnels [Exploratory]", RATES);
        stats.createRequiredRateStat("tunnel.buildRequestTime", "Time to build a tunnel request (ms)", "Tunnels [Participating]", RATES);
        // How long a build that was answered actually waited. The log complains about
        // builds answered after their deadline - 96 of them in a measured 22-minute
        // ring, 20 to 57 seconds against 15 to 30 second deadlines - but no stat
        // carried the wait, so the deadline could not be compared with the replies it
        // gates. tunnel.buildRequestTime is the dispatch cost (0.559 ms live), not
        // this, and the two must not be confused.
        stats.createRequiredRateStat("tunnel.buildReplyTime", "Time from creating a build to its answer arriving (ms)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.concurrentBuilds", "How many builds are going at once", "Tunnels", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("tunnel.buildSuccessRate", "Tunnel build success rate (0-100)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildFailureRate", "Tunnel build failure rate (0-100)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildTimeoutRate", "Tunnel build timeout rate (0-100)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildPacedOut", "Tunnel build skipped (1st hop busy)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildPacedReselect", "Tunnel build kept by re-picking the 1st hop", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildStaggeredOut", "Tunnel build dropped (1st hop dispatched too recently)", "Tunnels", RATES);
        // Our own builds sharing one first hop, sampled as each one is dispatched.
        // The cap of MAX_BUILDS_PER_FIRST_HOP is an anonymity claim about this
        // router's hop spread, and until now nothing on the router measured it, so
        // the claim could not be confirmed or refuted from a running router.
        stats.createRequiredRateStat("tunnel.buildFirstHopSharing", "Our builds in flight to the same first hop (incl. this one)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildStalePruned", "Builds pruned due to stale queue", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildNoSession", "Build abandoned (first hop has no session)", "Tunnels", RATES);
        // The first-hop selector ranks candidates by their build record; these two
        // say whether that record is worth anything. Registered here because this is
        // where the tunnel.* table is declared, and addRateData() drops a sample whose
        // name was never created - see ClientPeerSelector.registerFirstHopStats.
        ClientPeerSelector.registerFirstHopStats(stats);
        stats.createRequiredRateStat("tunnel.buildBanFiltered", "Tunnel build dropped (banlisted hop)", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(true, "Attempted"), "Inbound builds", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(false, "Attempted"), "Outbound builds", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(true, "Succeeded"), "Inbound builds OK", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(false, "Succeeded"), "Outbound builds OK", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(true, "Failed"), "Inbound builds failed", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(false, "Failed"), "Outbound builds failed", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(true, "Unanswered"), "Inbound builds unanswered", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(false, "Unanswered"), "Outbound builds unanswered", "Tunnels", RATES);
        // Per-direction success rates, computed from the same sliding window as
        // tunnel.buildSuccessRate so all three carry identical smoothing and the
        // two directions reconcile with the aggregate. The aggregate alone cannot
        // answer whether inbound or outbound is the failing direction, and the two
        // do not fail for the same reasons; see buildDirectionStat.
        stats.createRequiredRateStat(buildDirectionStat(true, "SuccessRate"), "Inbound build success rate (%)", "Tunnels", RATES);
        stats.createRequiredRateStat(buildDirectionStat(false, "SuccessRate"), "Outbound build success rate (%)", "Tunnels", RATES);
        // Same window, split by pool instead of by direction. Exploratory and
        // client builds are picked by different selectors under different peer
        // rules, and the aggregate hides which pool is failing: a live router
        // measured 31% exploratory against 58% client, and the single number it
        // blended, 47%, named neither. See buildPoolStat.
        stats.createRequiredRateStat(buildPoolStat(true, "SuccessRate"), "Exploratory build success rate (%)", "Tunnels", RATES);
        stats.createRequiredRateStat(buildPoolStat(false, "SuccessRate"), "Client build success rate (%)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildTimeout", "Build timed out (count)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildReject", "Build rejected (count)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildNoTunnels", "Build returned NO_TUNNELS (count)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildDupId", "Build duplicate ID (count)", "Tunnels", RATES);
        // The build bookkeeping counters: a creation timestamp we had to backfill,
        // and the two things the expiry scan attributes. Written for years with no
        // registration at all, so addRateData() dropped every sample.
        stats.createRequiredRateStat(STAT_BACKFILLED_CREATION, "Builds whose first hop had no creation time (stamped on add)", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_EXPIRE_NO_CREATION, "Expired builds attributed to a first hop with no creation time", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_EXPIRE_ID_COLLISION, "Expired builds whose reply id was already recently building", "Tunnels", RATES);
        // What one dispatch pass could spend, and what asked for it. The cap is the
        // throughput ceiling for the whole tunnel subsystem, and nothing recorded
        // the demand beside it: the row carrying both is DEBUG-only here.
        stats.createRequiredRateStat(STAT_PASS_SLOTS, "Build slots one dispatch pass could spend", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_PASS_STARTED, "Build requests one dispatch pass actually dispatched", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_PASS_STARVED, "Build requests queued by a dispatch pass that got no slot", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_PASS_URGENT, "Queued builds that cannot wait, per dispatch pass", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_PASS_THROTTLED_BUILDS, "Queued builds set aside (pool configure-throttled)", "Tunnels", RATES);
        stats.createRequiredRateStat(STAT_PASS_THROTTLED_POOLS, "Pools set aside (pool configure-throttled)", "Pools", RATES);
        stats.createRequiredRateStat(STAT_PASS_NO_CONFIG, "Build slots spent with no tunnel configured", "Tunnels", RATES);
        // What the queued builds were for. The pass counters above say a pass wanted
        // 27.8 builds against 8.4 slots and nothing said why, so the oversubscription
        // could not be rationed: a pool replacing tunnels that expire on schedule and a
        // pool that has lost every tunnel both look like one entry in the wanted list.
        for (int i = 0; i < Math.min(DEMAND_STATS.length, DEMAND_DESCRIPTIONS.length); i++) {
            stats.createRequiredRateStat(DEMAND_STATS[i], DEMAND_DESCRIPTIONS[i], "Tunnels", RATES);
        }
        // Why a build nobody answered never got an answer. The timeout counters say how
        // often this happens and the log row says who was asked; neither says whether
        // the path was still there to answer with, which is the difference between a
        // hop to penalise and a reply path to fix.
        for (int i = 0; i < Math.min(PATH_VERDICT_STATS.length, PATH_VERDICT_DESCRIPTIONS.length); i++) {
            stats.createRequiredRateStat(PATH_VERDICT_STATS[i], PATH_VERDICT_DESCRIPTIONS[i], "Builds", RATES);
        }
        // What became of the tunnel that carried an unanswered request. The verdict
        // above says the request rode one of our tunnels; only this pair says whether
        // that tunnel was still there when the reply was due, which is the half that
        // decides between re-picking the carrier and penalising the hop.
        stats.createRequiredRateStat(STAT_UNANSWERED_CARRIER_GONE,
                        "Unanswered builds whose carrier tunnel ended before the deadline", "Builds", RATES);
        stats.createRequiredRateStat(STAT_UNANSWERED_CARRIER_LIVE,
                        "Unanswered builds whose carrier tunnel was still live at the deadline", "Builds", RATES);
        // Which of the two inbound delivery shapes failed. The dispatch side is counted
        // in BuildRequestor as the denominator; this is the failure side.
        stats.createRequiredRateStat(STAT_UNANSWERED_CARRIER_ENDPOINT,
                        "Unanswered inbound builds whose carrier endpoint was the gateway asked", "Builds", RATES);
        stats.createRequiredRateStat(STAT_UNANSWERED_CARRIER_FORWARD,
                        "Unanswered inbound builds the carrier had to forward outside the tunnel", "Builds", RATES);
        stats.createRequiredRateStat(BuildRequestor.STAT_INBOUND_DISPATCH_ENDPOINT,
                        "Inbound build requests a carrier tunnel could answer itself", "Builds", RATES);
        stats.createRequiredRateStat(BuildRequestor.STAT_INBOUND_DISPATCH_FORWARD,
                        "Inbound build requests the carrier had to forward outside the tunnel", "Builds", RATES);

        // One counter per recognised bandwidth tier, for the join tally by tier.
        String bwTiers = RouterInfo.BW_CAPABILITY_CHARS; // For each bandwidth tier, create tunnel build agree/reject/expire stats
        for (int i = 0; i < bwTiers.length(); i++) {
            String bwTier = String.valueOf(bwTiers.charAt(i));
            stats.createRequiredRateStat("tunnel.tierAgree" + bwTier, "Agreed joins from bandwidth tier " + bwTier, "Tunnels [Participating]", RATES);
            stats.createRequiredRateStat("tunnel.tierReject" + bwTier, "Rejected joins from bandwidth tier " + bwTier, "Tunnels [Participating]", RATES);
            stats.createRequiredRateStat("tunnel.tierExpire" + bwTier, "Expired joins from bandwidth tier " + bwTier, "Tunnels [Participating]", RATES);
        }
        // tunnel.firstHopUnreachableDemoted is registered and emitted by
        // ProfileOrganizer, where the eviction happens, and is now retired: the
        // build-timeout path and the pre-connect probe sweep both used to reach an
        // eviction on a single event, and neither does any more.
    }

    /**
     * <p>Record what one dispatch pass could spend and how much asked for it.
     * <p>The cap is written after every reduction - the concurrency ceiling, the
     * per-iteration cap and the transport backpressure each take a cut - so the
     * sample is the number the pass actually had, not the configured ceiling.
     * Starvation is the difference, floored at zero because a pass with more slots
     * than demand spent nothing on rationing.
     * <p>Written per pass so the cap can be judged against the demand it rationed:
     * 3 slots against 272 queued builds is a different decision from 3 against 4,
     * and the only row carrying both is DEBUG-only on this router.
     *
     * @param ctx the router context
     * @param slots build slots the pass was allowed to spend, 0 or more
     * @param demand build requests queued when the pass began its allocation -
     *               one entry per build wanted, not one per pool
     * @param urgentWanted how many of those requests belong to a pool that cannot
     *                     wait, the same count the per-iteration cap spent its
     *                     urgency allowance on
     * @since 0.9.72+
     */
    static void notePassBudget(RouterContext ctx, int slots, int demand, int urgentWanted) {
        int spend = Math.max(0, slots);
        ctx.statManager().addRateData(STAT_PASS_SLOTS, spend);
        ctx.statManager().addRateData(STAT_PASS_STARVED, Math.max(0, demand - spend));
        ctx.statManager().addRateData(STAT_PASS_URGENT, Math.max(0, urgentWanted));
    }

    /**
     * <p>Record how many build requests one dispatch pass actually dispatched.
     * <p>Written after the dispatch loop because it is a count of what happened, not a
     * budget decided before it. A pass is rationed by several ceilings at once - the
     * concurrency ceiling, the per-iteration cap, the configure throttle and, most often,
     * simply having nothing queued - and only this counter says which of them the pass
     * actually reached. {@link #STAT_PASS_SLOTS} on its own reads the same whether the
     * pass spent its allowance or never needed it.
     *
     * @param ctx the router context
     * @param dispatched build requests handed to {@link #buildTunnel} by this pass, 0 or
     *                   more; a negative count is recorded as 0
     * @since 0.9.72+
     */
    static void notePassDispatched(RouterContext ctx, int dispatched) {
        ctx.statManager().addRateData(STAT_PASS_STARTED, Math.max(0, dispatched));
    }

    /**
     * <p>The row for a dispatch pass that was charged build slots it configured no
     * tunnel for.
     * <p>The pass reports its allowance and its builds, and the entries in between are
     * what this row exists to name: a reader comparing {@code tunnel.buildPassSlots}
     * with {@code tunnel.buildPassStarted} sees a gap and needs to know whether the
     * pass was rationed or whether the pools it served could not be configured. The
     * three values answer that in one line - rationing shows as a small allowance,
     * unconfigurable pools as a large entry count against a full one.
     *
     * @param noConfig entries charged a slot whose {@code configureNewTunnel()}
     *                 returned null, 1 or more (the caller does not log a zero)
     * @param slotsAllowed build slots the pass was allowed to spend, after every
     *                     ceiling reduced it
     * @param dispatched build requests the pass handed to {@link #buildTunnel}
     * @return the row, on one line, with the values after the arrow
     * @since 0.9.72+
     */
    static String passSlotLine(int noConfig, int slotsAllowed, int dispatched) {
        return "Build slots spent with no tunnel configured -> Entries: " + noConfig +
               " * Slots allowed: " + slotsAllowed + " * Builds: " + dispatched;
    }

    /**
     * <p>Add one pool's build requests to the pass's demand tally, under the one reason
     * that put them there.
     * <p>The reasons are checked in the order the router would act on them: a pool whose
     * only standing tunnel is a zero-hop fallback is an anonymity emergency whatever its
     * count, a pool with nothing usable is next, and a pool that is merely at capacity
     * and replacing tunnels on schedule is last. A pool is counted once per pass under
     * one reason, so the tally adds up to the queue the pass built rather than
     * triple-counting the same request.
     *
     * @param tally the pass's tally, indexed by the {@code DEMAND_*} constants
     * @param collapsed true if the pool holds no active tunnel
     * @param zeroHopFallback true if the pool's only standing tunnel is a zero-hop
     *                        fallback
     * @param shortfall true if the pool is below its target count
     * @param builds how many requests this pool queued on this pass
     * @since 0.9.72+
     */
    static void noteBuildDemand(int[] tally, boolean collapsed, boolean zeroHopFallback,
                                boolean shortfall, int builds) {
        if (tally == null || tally.length < DEMAND_REASONS || builds <= 0) {return;}
        int why;
        if (zeroHopFallback) {
            why = DEMAND_ZERO_HOP;
        } else if (collapsed) {
            why = DEMAND_COLLAPSED;
        } else if (shortfall) {
            why = DEMAND_SHORTFALL;
        } else {
            why = DEMAND_EXPIRY;
        }
        tally[why] += builds;
    }

    /**
     * <p>Record the pass's demand tally, one sample per reason.
     * <p>A pass that queued nothing records zeros: the absence of demand is the fact a
     * reader needs to see beside a later pass that queued thirty.
     *
     * @param ctx the router context whose stat manager records the samples
     * @param tally the tally from {@link #noteBuildDemand}
     * @since 0.9.72+
     */
    static void noteBuildDemandStats(RouterContext ctx, int[] tally) {
        if (ctx == null || tally == null || tally.length < DEMAND_REASONS) {return;}
        StatManager sm = ctx.statManager();
        for (int i = 0; i < DEMAND_REASONS; i++) {
            sm.addRateData(DEMAND_STATS[i], Math.max(0, tally[i]));
        }
    }

    /**
     * <p>How many pools are behind a wanted-build list.
     * <p>{@link #calculatePairedBuilds} adds a pool once per build it wants, so the
     * list's size is a build count and the pool count has to be taken separately -
     * which is what the DEBUG dispatch row prints beside it, so a reader can tell
     * "20 pools each short of 13 tunnels" from "272 pools each short of one".
     *
     * @param wanted the pools wanting builds, one entry per build wanted, may be
     *               empty, never null
     * @return the number of distinct pools named, 0 for an empty list
     * @since 0.9.72+
     */
    static int distinctPools(List<?> wanted) {
        return (int) wanted.stream().distinct().count();
    }

    /**
     * <p>Removes the queued requests whose pool cannot be reconfigured by this pass.
     * <p>{@link #calculatePairedBuilds} adds a pool once per build it wants, and
     * the configure throttle is a rule about the pool, so all of a throttled
     * pool's entries are decided before the pass looks at them. Leaving them in
     * the list made the pass pay for them: each one took a slot, ran no peer
     * selection, and left the pool as short as it was. Removing them first sends
     * the slot to a pool that can spend it.
     * <p>Nothing is cancelled - the pool is re-added by the next pass, two
     * seconds later, and by then the throttle may have expired.
     *
     * @param wanted the pools wanting builds, one entry per build wanted, mutated
     *               in place, never null
     * @param now current time in ms, on the same clock as {@link #_lastConfigureTime}
     * @return two counts, the entries set aside then the distinct pools they belong
     *         to, both 0 if none
     * @since 0.9.72+
     */
    private int[] dropThrottledPools(List<TunnelPool> wanted, long now) {
        if (_lastConfigureTime.isEmpty()) {
            return new int[] {0, 0};
        }
        return setAsideThrottled(wanted, pool -> configureThrottled(_lastConfigureTime.get(pool),
                                                                   now, CONFIGURE_THROTTLE_MS,
                                                                   pool.getInProgressCount()));
    }

    /**
     * <p>Removes the entries a predicate says are set aside, and counts what it removed
     * two ways: entries first, distinct pools second.
     * <p>Pure decision - no context access, safe for unit tests.
     * <p>A pool wanting four builds is one pool and four entries. Only the pair makes
     * the configure throttle readable: 51.8 entries a pass against 14.7 pools a pass a
     * minute later is the same throttle holding a different number of builds per pool,
     * and a reader given one of the two under the name "pools" cannot tell those apart.
     *
     * @param wanted the entries to filter, mutated in place, never null
     * @param throttled true for an entry whose pool cannot be configured by this pass
     * @return two counts, the entries removed then the distinct pools they belong to
     * @since 0.9.72+
     */
    static int[] setAsideThrottled(List<TunnelPool> wanted, Predicate<TunnelPool> throttled) {
        int entries = 0;
        Set<TunnelPool> pools = new HashSet<>(8);
        Iterator<TunnelPool> it = wanted.iterator();
        while (it.hasNext()) {
            TunnelPool pool = it.next();
            if (throttled.test(pool)) {
                it.remove();
                entries++;
                pools.add(pool);
            }
        }
        return new int[] {entries, pools.size()};
    }

    /**
     * <p>Create a new BuildExecutor.
     *
     * @param ctx the router context
     * @param mgr the tunnel pool manager
     * @param ghostMgr the ghost peer manager for tracking timeouts
     */
    public BuildExecutor(RouterContext ctx, TunnelPoolManager mgr, GhostPeerManager ghostMgr) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _manager = mgr;
        _ghostPeerManager = ghostMgr;
        _adaptiveDeadlineInbound = BuildRequestor.getRequestTimeout(ctx);
        _adaptiveDeadlineOutbound = BuildRequestor.getRequestTimeout(ctx);
        _adaptiveFirstHopTimeout = BuildRequestor.getFirstHopTimeout(ctx);
        _adaptiveMaxConcurrentBuilds = getMaxConcurrentBuilds();
        _urgentMaxConcurrentBuilds = _adaptiveMaxConcurrentBuilds;
        _timeoutRate = 0.0;
        _currentlyBuilding = new Object();
        int maxConcurrentBuilds = getMaxConcurrentBuilds();
        _currentlyBuildingMap = new ConcurrentHashMap<>(maxConcurrentBuilds);
        _recentlyBuildingMap = new ConcurrentHashMap<>(4 * maxConcurrentBuilds);
        registerStats(_context.statManager());
    }

    /**
     * <p>Restart the build executor, clearing recent build state.
     * @since 0.9
     */
    public synchronized void restart() {
        synchronized (_recentBuildIds) {_recentBuildIds.clear();}
        // Both maps under the monitor the building and expiry paths use, so a
        // restart cannot interleave with a claim and leave a build in the
        // recently-building map that this restart meant to forget.
        synchronized (_currentlyBuilding) {
            _currentlyBuildingMap.clear();
            _recentlyBuildingMap.clear();
        }
    }

    /**
     * <p>Cannot be restarted.
     * @since 0.9
     */
    public synchronized void shutdown() {
        _isRunning = false;
        _poolFailureState.clear();
        _lastRebuildTime.clear();
        _lastConfigureTime.clear();
        restart();
        // Take the loop out of its park as well as stopping it, or shutdown
        // waits out the LOOP_TIME timeout; run2() re-tests _isRunning and exits
        repoll();
    }

    /**
     * <p>Remove failure state for a pool that is being removed.
     * Prevents unbounded growth of _poolFailureState, _lastRebuildTime,
     * and _lastConfigureTime across pool lifecycles.
     * @param pool the pool to remove state for
     * @since 0.9.70
     */
    void removePoolState(TunnelPool pool) {
        _poolFailureState.remove(pool);
        _lastRebuildTime.remove(pool);
        _lastConfigureTime.remove(pool);
    }

    /**
     * <p>Failure tracking state for a pool, created if absent.
     * Uses get()+putIfAbsent() instead of computeIfAbsent() to avoid
     * per-call allocation of the fallback array and reduce lock contention.
     * @param pool the pool whose failure tracking state is wanted
     * @return existing or newly-created long[2]
     * @since 0.9.70+
     */
    private long[] getOrCreatePoolState(TunnelPool pool) {
        long[] state = _poolFailureState.get(pool);
        if (state == null) {
            state = new long[]{0, 0};
            long[] existing = _poolFailureState.putIfAbsent(pool, state);
            if (existing != null)
                state = existing;
        }
        return state;
    }

    /**
     * <p>Name of a per-direction build outcome stat, so build success can be
     * compared inbound against outbound.  The aggregate
     * {@code tunnel.buildSuccessRate} cannot answer that: it mixes both
     * directions, and they do not fail for the same reasons.
     *
     * @param inbound true for an inbound tunnel build
     * @param event Attempted, Succeeded, Failed, Unanswered or SuccessRate
     * @return the stat name
     * @since 0.9.71+
     */
    static String buildDirectionStat(boolean inbound, String event) {
        return "tunnel.build" + (inbound ? "Inbound" : "Outbound") + event;
    }

    /**
     * <p>Name of a per-pool build outcome stat, so exploratory and client build
     * success can be compared. The aggregate {@code tunnel.buildSuccessRate}
     * cannot answer that: the two pools are selected by different code under
     * different rules, and one number blends a pool that is answering with one
     * that is not.
     *
     * @param exploratory true for an exploratory tunnel build
     * @param event SuccessRate, or another outcome suffix
     * @return the stat name
     * @since 0.9.72+
     */
    static String buildPoolStat(boolean exploratory, String event) {
        return "tunnel.build" + (exploratory ? "Exploratory" : "Client") + event;
    }

    /**
     * <p>Whether a build was for an exploratory tunnel. Exploratory builds carry no
     * destination - nobody is waiting on the far end of one - which is how the
     * build path already tells the two pools apart.
     *
     * @param cfg the tunnel that was being built, may be null
     * @return true for an exploratory build, false for a client build or a null config
     * @since 0.9.72+
     */
    static boolean isExploratoryBuild(PooledTunnelCreatorConfig cfg) {
        return cfg != null && cfg.getDestination() == null;
    }

    /**
     * <p>The hop list of a build being dispatched, in path order, as a log segment.
     * <p>Selection names the peers a build will ride and the outcome rows name
     * only the hop we contacted, so nothing in the log said which peers a build
     * was actually sent through. This row is what makes a per-peer ask countable:
     * the asks come from it and the answers from the reply rows. Without it, a
     * pool of peers that never answer can be measured as a rate but never
     * attributed to the peers producing it.
     * <p>Our own hop is shown as {@code [Us]} rather than dropped, because its
     * position carries the information: it is the near end of an outbound tunnel
     * and the far end of an inbound one, and a list missing it reads as a tunnel
     * starting at the second hop.
     * <p>Pure decision - no state, safe for unit tests.
     *
     * @param cfg the build being dispatched, may be null
     * @param us our own router hash, shown as {@code [Us]}, may be null
     * @return a {@code " * Hops: [a] -> [Us]"} segment, empty when there is no
     *         multi-hop path to name
     * @since 0.9.72+
     */
    static String buildHopList(PooledTunnelCreatorConfig cfg, Hash us) {
        if (cfg == null) {return "";}
        int len = cfg.getLength();
        if (len <= 1) {return "";}
        StringBuilder rv = new StringBuilder(len * 12 + 16);
        rv.append(" * Hops: ");
        for (int i = 0; i < len; i++) {
            if (i > 0) {rv.append(" -> ");}
            rv.append(PeerLogFormatter.routerHashTag(cfg.getPeer(i), us));
        }
        return rv.toString();
    }

    /**
     * <p>Record one build outcome against the direction being built.  Called for
     * every completed build, including the ones excluded from the adaptive
     * timeout statistics, so the counts are a true per-direction sample.
     *
     * @param cfg the tunnel that was being built, may be null
     * @param result the outcome, bucketed by {@link #buildOutcomeEvent(Result)}
     * @since 0.9.71+
     */
    private void recordBuildDirection(PooledTunnelCreatorConfig cfg, Result result) {
        if (cfg == null) {return;}
        StatManager sm = _context.statManager();
        boolean in = cfg.isInbound();
        sm.addRateData(buildDirectionStat(in, "Attempted"), 1);
        sm.addRateData(buildDirectionStat(in, buildOutcomeEvent(result)), 1);
    }

    /**
     * <p>Which outcome bucket a build result belongs to.  Everything that is not
     * a success or a timeout counts as failed, so a newly added
     * {@link Result} is reported rather than silently dropped.
     * <p>The timeout bucket is named for the unanswered build, not for the
     * timeout: the console's Prometheus exporter names a metric family after a
     * unit token in the stat name, so {@code buildInboundTimedOut} was exported
     * as <code>..._60s_seconds</code> with no <code>_count_total</code> at all,
     * while {@code /stats} showed it as an event count. The two directions'
     * timeout totals are the one number that says how much of the build loss is
     * silence rather than refusal, and without a counter it cannot be read over
     * a window - see {@link #PATH_VERDICT_STATS}, renamed for the same reason.
     *
     * @param result the build outcome
     * @return the event suffix, e.g. Succeeded
     * @since 0.9.72+ names the timeout bucket for what it counts
     */
    static String buildOutcomeEvent(Result result) {
        if (result == Result.SUCCESS) {return "Succeeded";}
        if (result == Result.TIMEOUT) {return "Unanswered";}
        return "Failed";
    }

    /**
     * <p>Bit marking a window entry as an inbound build.
     * <p>Packed into the same byte as the result ordinal so one write records both
     * and a concurrent reader can never see a result attributed to the wrong
     * direction. {@link Result} has nine values, so ordinals 0-8 leave the top
     * bit free.
     */
    private static final int INBOUND_BIT = 0x80;

    /**
     * <p>Bit marking a window entry as an exploratory build rather than a client
     * one. The two pools are built by different selectors under different rules,
     * and the combined success rate hides which of them is failing, so the pool
     * has to be recorded with the outcome to be reported separately.
     */
    private static final int EXPLORATORY_BIT = 0x40;

    /**
     * <p>Mask selecting the result ordinal out of a packed entry.
     * <p>An explicit mask rather than {@code ~INBOUND_BIT}: the complement of
     * {@code 0x80} keeps every high bit set, and applying it to the sign-extended
     * {@code byte} leaves bit 7 in place, so an inbound entry indexed
     * {@link Result#values} at a negative ordinal and threw
     * {@link ArrayIndexOutOfBoundsException} on the build path. Wide enough to
     * clear {@link #EXPLORATORY_BIT} as well, for the same reason.
     */
    private static final int RESULT_MASK = 0x3F;

    /**
     * <p>Pack a build outcome, its direction and the pool it was built for into one
     * window entry.
     * <p>Pure decision — no state, safe for unit tests.
     *
     * @param result the build outcome
     * @param inbound whether the build was inbound
     * @param exploratory whether the build was for an exploratory tunnel
     * @return the packed window entry
     * @since 0.9.72+ (the exploratory argument added in 0.9.72+)
     */
    static byte windowEntry(Result result, boolean inbound, boolean exploratory) {
        return (byte)(result.ordinal() | (inbound ? INBOUND_BIT : 0) |
                      (exploratory ? EXPLORATORY_BIT : 0));
    }

    /**
     * <p>The outcome recorded in a window entry.
     *
     * @param entry a packed entry from {@link #windowEntry}
     * @return the build outcome
     * @since 0.9.71+
     */
    static Result windowResult(byte entry) {
        return Result.values()[entry & RESULT_MASK];
    }

    /**
     * <p>Whether a window entry is an inbound build.
     *
     * @param entry a packed entry from {@link #windowEntry}
     * @return true if the build was inbound
     * @since 0.9.71+
     */
    static boolean windowInbound(byte entry) {
        return (entry & INBOUND_BIT) != 0;
    }

    /**
     * <p>Whether a window entry records an exploratory build.
     *
     * @param entry a packed entry from {@link #windowEntry}
     * @return true if the build was for an exploratory tunnel, false for a client
     *         tunnel
     * @since 0.9.72+
     */
    static boolean windowExploratory(byte entry) {
        return (entry & EXPLORATORY_BIT) != 0;
    }

    /**
     * <p>How often builds of one pool succeeded over the first {@code count} window
     * entries.
     * <p>Exploratory and client builds are chosen by different selectors under
     * different peer rules, so the combined rate is a policy artifact: a live
     * router measured 31% for one pool and 58% for the other, and the single
     * number it blended, 47%, named neither. Reporting them apart is what makes
     * a selector change measurable against the pool it acts on.
     * <p>Pure decision — no state, safe for unit tests.
     *
     * @param window the packed window entries
     * @param count how many entries to read, at most {@link #WINDOW_SIZE}
     * @param exploratory which pool to measure
     * @return the success percentage 0-100, or -1 when the window holds no
     *         builds of that pool - a real 0% and "nothing to measure" are
     *         different facts and only the caller can tell them apart
     * @since 0.9.72+
     */
    static int poolSuccessRate(byte[] window, int count, boolean exploratory) {
        int total = 0;
        int successes = 0;
        for (int i = 0; i < count; i++) {
            byte entry = window[i];
            if (windowExploratory(entry) != exploratory) {continue;}
            // A late answer restates a build already counted here as a timeout; counting it
            // a second time would hold the pool's rate down for an answer that did arrive.
            if (windowResult(entry) == Result.LATE_ANSWER) {continue;}
            total++;
            if (windowResult(entry) == Result.SUCCESS) {successes++;}
        }
        return total > 0 ? (successes * 100) / total : -1;
    }

    /**
     * <p>How many of the first {@code count} window entries recorded {@code want} as
     * their outcome.
     * <p>
     * A window entry packs the inbound flag into its top bit, so the outcome has to
     * be masked out before it is compared. Comparing the raw byte instead matches
     * nothing for an inbound build, and that is how the adaptive timeout and the
     * concurrency throttle came to be decided on outbound-only evidence while
     * claiming the whole window.
     *
     * @param results the window array, oldest entry first
     * @param count how many leading entries to examine; entries past the array end
     *              are ignored, so a count larger than the array is safe
     * @param want the outcome to count
     * @return the number of entries whose outcome is {@code want}
     * @since 0.9.72+
     */
    static int windowResultCount(byte[] results, int count, Result want) {
        int n = 0;
        int max = Math.min(count, results.length);
        for (int i = 0; i < max; i++) {
            if (windowResult(results[i]) == want)
                n++;
        }
        return n;
    }

    /**
     * <p>Builds in the window the fabric did not answer, with the ones answered after their
     * deadline taken back out.
     * <p>A {@link Result#LATE_ANSWER} entry restates a build that is already in the window as
     * a {@link Result#TIMEOUT}, so each one cancels one timeout rather than adding a failure.
     * This is the numerator of the timeout rate the concurrency throttle, the deadline ladder
     * and the per-pass build budget are all decided from, and the difference matters: a
     * deadline the network went on to answer is not congestion on the reply path. Measured
     * live on 2026-12-20 over 13h40m, 6,446 of the 84,291 builds whose budget ran out were
     * answered anyway.
     * <p>Floored at zero because the two populations are sampled at different instants - the
     * timeout is recorded when the scan claims the build, the answer when the reply lands -
     * so a burst of late answers can briefly outnumber the timeouts still in the window.
     *
     * @param results the outcome window, packed as by {@link #windowEntry}
     * @param count entries to read, at most {@code results.length}
     * @return the unanswered build count, never negative
     * @since 0.9.72+
     */
    static int unansweredTimeouts(byte[] results, int count) {
        int timeouts = windowResultCount(results, count, Result.TIMEOUT);
        int answered = windowResultCount(results, count, Result.LATE_ANSWER);
        return Math.max(0, timeouts - answered);
    }

    /**
     * <p>Builds the window's rates are taken from.
     * <p>One entry per build attempt: a {@link Result#LATE_ANSWER} entry describes a build
     * already counted once as a timeout, so leaving it in the denominator would divide by a
     * population that contains the same build twice and understate every rate beside it.
     *
     * @param results the outcome window, packed as by {@link #windowEntry}
     * @param count entries to read, at most {@code results.length}
     * @return the number of distinct builds represented in the window
     * @since 0.9.72+
     */
    static int measuredBuilds(byte[] results, int count) {
        int max = Math.min(count, results.length);
        return max - windowResultCount(results, max, Result.LATE_ANSWER);
    }

    /**
     * <p>Records whether the first hop of a build replied, in the window the adaptive
     * first-hop timeout is computed from. Package-visible for tests.
     *
     * @param success true if the first hop accepted the build
     * @since 0.9.72+
     */
    void recordFirstHopOutcome(boolean success) {
        int idx = _firstHopWriteIndex.getAndIncrement() % WINDOW_SIZE;
        _firstHopResults[idx] = success ? FIRST_HOP_SUCCESS : FIRST_HOP_FAILURE;
    }

    /**
     * <p>How many first-hop outcomes the window holds for a given write index.
     * Saturates at the window size: the array is a ring, so outcomes older than
     * WINDOW_SIZE have been overwritten and must not stay in the denominator.
     *
     * @param writeIndex the window's write index, one past the last entry written
     * @return the number of entries to read back, never more than WINDOW_SIZE
     * @since 0.9.72+
     */
    static int firstHopWindowCount(long writeIndex) {
        return (int) Math.min(writeIndex, WINDOW_SIZE);
    }

    /**
     * <p>How many of the first {@code count} first-hop window entries were successes.
     * Pure and static so the input to the adaptive first-hop timeout can be tested
     * without a running build executor.
     *
     * @param results the window array, oldest entry first
     * @param count how many leading entries to examine; entries past the array end
     *              are ignored, so a count larger than the array is safe
     * @return the number of successes among the entries examined
     * @since 0.9.72+
     */
    static int firstHopSuccessCount(byte[] results, int count) {
        int n = 0;
        int max = Math.min(count, results.length);
        for (int i = 0; i < max; i++) {
            if (results[i] == FIRST_HOP_SUCCESS)
                n++;
        }
        return n;
    }

    /**
     * <p>Update success/failure/timeout counters and calculate adaptive timeout.
     * <p>The per-direction and per-pool success rates and the aggregate are all
     * computed from this one window in this one pass. That is deliberate:
     * smoothing computed separately would give each rate its own sampling noise,
     * and a rate that does not reconcile with the aggregate it is meant to be
     * compared against cannot be compared at all. Sharing the window also makes
     * the per-direction rates sum to the aggregate by construction.
     * <p>{@link Result#LATE_ANSWER} is written here by a reply that arrived after its
     * build had been charged as a timeout. It is not a third outcome for that build: it
     * takes one timeout out of the window's timeout tally and one entry out of the sample
     * the rates are divided by, so the timeout share the concurrency throttle and the
     * per-pass build budget are decided from reports builds the fabric never answered,
     * not builds whose answer arrived after we stopped waiting.
     *
     * @param result the build outcome
     * @param inbound whether the build was inbound
     * @param latencyMs how long the build took, in ms; recorded only for a
     *                  success, see {@link #_buildLatencies}
     * @param exploratory whether the build was for an exploratory tunnel, so the
     *                    pool split can be reported from the same sample
     * @since 0.9.72+ (the latency and exploratory arguments added in 0.9.72+)
     */
    private void updateBuildStats(Result result, boolean inbound, long latencyMs, boolean exploratory) {
        StatManager sm = _context.statManager();
        // Record result and direction together in the sliding window. Keep the
        // sequence number, not just the slot - the recalc trigger below is decided
        // from it.
        int seq = _windowWriteIndex.getAndIncrement();
        int idx = seq % WINDOW_SIZE;
        _buildResults[idx] = windowEntry(result, inbound, exploratory);
        // Same index, so the two rings stay aligned lap by lap: every write sets
        // both, and a slot's latency is never left over from a previous lap.
        _buildLatencies[idx] = (result == Result.SUCCESS && latencyMs > 0) ? latencyMs : 0;
        // Also track legacy counters for backward-compatible stat emission
        if (result == Result.SUCCESS) {
            _buildSuccessCount.incrementAndGet();
        } else if (result == Result.TIMEOUT) {
            _buildTimeoutCount.incrementAndGet();
        } else if (result == Result.LATE_ANSWER) {
            // Not an outcome of its own: the build it belongs to is already counted once,
            // as a timeout, so a third tally would report a build that never happened.
        } else {
            _buildFailureCount.incrementAndGet();
        }
        // Compute rates from sliding window (smooth, no sawtooth artifact)
        int count = Math.min(_windowWriteIndex.get(), WINDOW_SIZE);
        if (count > 0) {
            int successes = 0, timeouts = 0, failures = 0;
            int inTotal = 0, inSuccess = 0, outTotal = 0, outSuccess = 0;
            for (int i = 0; i < count; i++) {
                byte entry = _buildResults[i];
                Result r = windowResult(entry);
                // A late answer is a second observation of a build already in this window
                // as a timeout, so it is left out of every sample size and takes one
                // timeout back out at the end.
                if (r == Result.LATE_ANSWER) {
                    continue;
                }
                if (windowInbound(entry)) {
                    inTotal++;
                    if (r == Result.SUCCESS) { inSuccess++; }
                } else {
                    outTotal++;
                    if (r == Result.SUCCESS) { outSuccess++; }
                }
                if (r == Result.SUCCESS) successes++;
                else if (r == Result.TIMEOUT) timeouts++;
                else failures++;
            }
            timeouts = unansweredTimeouts(_buildResults, count);
            // The sample the rates are taken from is the builds, not the entries, so the
            // late answers come out of the denominator as well.
            int measured = measuredBuilds(_buildResults, count);
            if (measured > 0) {
                sm.addRateData("tunnel.buildSuccessRate", (successes * 100) / measured, 0);
                sm.addRateData("tunnel.buildFailureRate", ((long) failures * 100) / measured, 0);
                sm.addRateData("tunnel.buildTimeoutRate", ((long) timeouts * 100) / measured, 0);
            }
            // Emitted only once the window holds builds of that direction. A zero
            // would read as "0% successful" rather than "nothing to measure yet",
            // which are very different facts and only the second one is true of a
            // router that has built in one direction only so far.
            if (inTotal > 0) {
                sm.addRateData(buildDirectionStat(true, "SuccessRate"),
                               (inSuccess * 100) / inTotal, 0);
            }
            if (outTotal > 0) {
                sm.addRateData(buildDirectionStat(false, "SuccessRate"),
                               (outSuccess * 100) / outTotal, 0);
            }
            // Same rule for the pool split: emit only once the window holds builds
            // of that pool, so a router building for one pool only does not report
            // the other as 0% successful. See poolSuccessRate.
            int explRate = poolSuccessRate(_buildResults, count, true);
            if (explRate >= 0) {
                sm.addRateData(buildPoolStat(true, "SuccessRate"), explRate, 0);
            }
            int clientRate = poolSuccessRate(_buildResults, count, false);
            if (clientRate >= 0) {
                sm.addRateData(buildPoolStat(false, "SuccessRate"), clientRate, 0);
            }
        }
        // Recalculate adaptive timeout every 50 builds (smooth window, no counter reset)
        if (recalcAdaptiveTimeout(seq)) {
            calculateAdaptiveTimeoutFromSuccess();
        }
    }


    /**
     * <p>Whether the build numbered seq should recalculate the adaptive timeout.
     * <p>
     * Decided from the caller's own sequence number, never from a fresh read of
     * the counter: builds are recorded concurrently, and a counter read here can
     * land past the boundary that no thread acted on, silently skipping a
     * recalculation for as much as a full period.
     *
     * @param seq the zero-based number of this build, as returned by the
     *            increment that recorded it
     * @return true if this build completes a period of
     *         {@code ADAPTIVE_TIMEOUT_RECALC_BUILDS} builds
     * @since 0.9.72+
     */
    static boolean recalcAdaptiveTimeout(int seq) {
        return seq % ADAPTIVE_TIMEOUT_RECALC_BUILDS == ADAPTIVE_TIMEOUT_RECALC_BUILDS - 1;
    }

    /**
     * <p>Adaptive concurrency throttle thresholds.
     * When timeout rate exceeds {@code THROTTLE_THRESHOLD}, concurrent
     * builds are reduced to prevent overwhelming the IB reply path.
     * When it drops below {@code RESTORE_THRESHOLD}, concurrency is restored.
     * Both gates read the same quantity, so the ceiling can walk back up; see
     * {@link #shouldRestoreConcurrency(double)} for why the success rate is not
     * one of them.
     *
     * @since 0.9.71+
     */
    private static double _concurrencyThrottleThreshold = 0.30;
    /** <p>Timeout rate below which the concurrency ceiling starts climbing back. */
    private static double _concurrencyRestoreThreshold = 0.15;

    /**
     * <p>The concurrency throttle threshold as a percentage (0-100).
     * @return the threshold percentage
     * @since 0.9.71+
     */
    public static int getConcurrencyThrottleThresholdPct() { return (int) (_concurrencyThrottleThreshold * 100); }
    /**
     * <p>Set the concurrency throttle threshold (called by Tuner).
     * @param pct the threshold percentage (15-50)
     * @since 0.9.71+
     */
    public static void setConcurrencyThrottleThresholdPct(int pct) {
        _concurrencyThrottleThreshold = Math.max(0.15, Math.min(0.50, pct / 100.0));
    }
    /**
     * <p>The concurrency restore threshold as a percentage (0-100).
     * @return the restore threshold percentage
     * @since 0.9.71+
     */
    public static int getConcurrencyRestoreThresholdPct() { return (int) (_concurrencyRestoreThreshold * 100); }

    /**
     * <p>Set the concurrency restore threshold (called by Tuner).
     * <p>Clamped below the throttle threshold as well as to its own range. The two
     * are a hysteresis pair - the ceiling is cut above one and climbs back below the
     * other - and a restore threshold at or above the throttle threshold would let a
     * single reading both cut the ceiling and restore it. Measured live the throttle
     * threshold sat at its 50% ceiling for the whole 8h45m while the restore
     * threshold stayed at its 15% default, so the band was 35 points wide and only
     * one of its edges could be moved at all.
     * <p>The clamp is against the throttle threshold in effect when this runs, so the
     * throttle param is applied first each tuning cycle.
     *
     * @param pct the threshold percentage (5-45)
     * @since 0.9.72+
     */
    public static void setConcurrencyRestoreThresholdPct(int pct) {
        double v = Math.max(0.05d, Math.min(0.45d, pct / 100d));
        _concurrencyRestoreThreshold = Math.min(v, _concurrencyThrottleThreshold - 0.05d);
    }

    /**
     * <p>Whether the concurrency ceiling should be cut for this window.
     *
     * @param timeoutRate the share of recent builds that went unanswered (0.0-1.0)
     * @return true to step the ceiling down
     * @since 0.9.72+
     */
    static boolean shouldThrottleConcurrency(double timeoutRate) {
        return timeoutRate > _concurrencyThrottleThreshold;
    }

    /**
     * <p>Whether the concurrency ceiling should climb back toward its configured value.
     * <p>The gate is the throttle's own metric, read on the other side of the
     * hysteresis band: the ceiling is cut above {@code _concurrencyThrottleThreshold}
     * and recovers below {@code _concurrencyRestoreThreshold}. It used to ask for a
     * success rate above 80% as well, and a ceiling once cut could only be cut
     * again - measured live on 2026-12-03 the success rate sat at 46-56% for the
     * whole run, so the restore branch never ran and the ceiling ratcheted down to
     * its floor with no way back.
     * <p>Success rate is the wrong quantity to gate on: the throttle exists for
     * unanswered builds congesting the inbound reply path, and a rejected build is
     * not congestion. A window can be full of rejections and still have an idle
     * reply path, and holding the ceiling down for it costs build capacity for no
     * reason the throttle was ever serving.
     *
     * @param timeoutRate the share of recent builds that went unanswered (0.0-1.0)
     * @return true to step the ceiling back up
     * @since 0.9.72+
     */
    static boolean shouldRestoreConcurrency(double timeoutRate) {
        return timeoutRate < _concurrencyRestoreThreshold;
    }

    /**
     * <p>Calculate the per-iteration build cap from the current timeout rate.
     * Proportional scaling (1-4) avoids the binary oscillation that the
     * old 2-vs-4 threshold caused around the 30% boundary.
     *
     * @param timeoutRate the current timeout rate (0.0-1.0)
     * @return cap between 1 and 4
     * @since 0.9.71+
     */
    static int calculatePerIterationCap(double timeoutRate) {
        if (timeoutRate <= _concurrencyRestoreThreshold) return 4;
        if (timeoutRate <= _concurrencyThrottleThreshold) return 3;
        if (timeoutRate <= 0.50) return 2;
        return 1;
    }

    /**
     * <p>How many builds one pass must be able to start for pools that cannot wait
     * for the next one.
     * <p>The congestion ladder on its own is blind to what is waiting: measured
     * over 74 min the pass ran every 2.05s with a cap of 3 against 272 queued
     * builds, so a pool holding no usable tunnel waited nine passes - 18s - for
     * its first replacement, and a pool whose leases lapse loses its service in
     * minutes. {@link #refreshUrgentCeiling} lifts the concurrency ceiling for
     * exactly those pools and this cap then threw the lift away.
     * <p>This is the floor of the urgent allowance, not its ceiling: a pass may
     * spend up to the concurrency the ceiling leaves free, and {@link
     * #setUrgentPassBuilds(int)} can raise the floor. Held flat at 8, it cost the
     * router that lift twice - measured live over 74 min on 2026-12-20 the pass
     * started 10.3 builds against 41.1 urgent wants, leaving 31.3 starved and 17.5
     * pools throttled, while the concurrency ceiling sat elevated to 63-96 with only
     * 35.2 of it in flight.
     *
     * @since 0.9.72+
     */
    public static final int MAX_URGENT_PASS_BUILDS = 8;

    /**
     * <p>How many passes a healthy network should drain its queued builds in.
     * <p>Below the congestion threshold there is no reason to ration: the demand
     * is the pools' own deficit, and draining it in four passes rather than
     * ninety-one is what keeps a pool at its target instead of at 2 of 8.
     *
     * @since 0.9.72+
     */
    static final int DEMAND_DRAIN_PASSES = 4;

    /**
     * <p>Default hard ceiling on one pass, however large the demand.
     * <p>Bound by the concurrency ceiling in practice - {@link #allowed()} has
     * already subtracted what is in flight, so this only stops a demand spike
     * from turning one pass into a flood. It is the value a router runs at with no
     * Tuner; {@link #setPerIterationCap(int)} moves it.
     *
     * @since 0.9.72+
     */
    public static final int MAX_PER_ITERATION_CAP = 16;

    /**
     * <p>Urgent builds one dispatch pass is allowed to start, never below {@link
     * #MAX_URGENT_PASS_BUILDS}. Tuner-managed through {@link #setUrgentPassBuilds(int)};
     * the constant is what a router with no Tuner runs at.
     */
    private static volatile int _urgentPassBuilds = MAX_URGENT_PASS_BUILDS;

    /**
     * <p>Hard ceiling on builds one dispatch pass may start. Tuner-managed through
     * {@link #setPerIterationCap(int)}; the constant is what a router with no Tuner runs at.
     */
    private static volatile int _perIterationCap = MAX_PER_ITERATION_CAP;

    /**
     * <p>How many urgent builds one pass may start.
     *
     * @return the urgent allowance floor, at least {@link #MAX_URGENT_PASS_BUILDS}
     * @since 0.9.72+
     */
    public static int getUrgentPassBuilds() {
        return Math.max(MAX_URGENT_PASS_BUILDS, _urgentPassBuilds);
    }

    /**
     * <p>Set how many urgent builds one pass may start.
     * <p>Clamped to 1-64. The floor of the result is {@link #MAX_URGENT_PASS_BUILDS}: a
     * value below it would ration a collapsed pool below what the constant was measured for,
     * and the ceiling is raised to meet it rather than the allowance cut to fit the ceiling.
     *
     * @param builds urgent builds per pass, clamped
     * @since 0.9.72+
     */
    public static void setUrgentPassBuilds(int builds) {
        _urgentPassBuilds = Math.max(1, Math.min(64, builds));
    }

    /**
     * <p>Hard ceiling on builds one pass may start.
     *
     * @return the per-pass ceiling, never below the urgent allowance
     * @since 0.9.72+
     */
    public static int getPerIterationCap() {
        return Math.max(_perIterationCap, getUrgentPassBuilds());
    }

    /**
     * <p>Set the hard ceiling on builds one pass may start.
     * <p>Clamped to 4-128. The concurrency ceiling, not this, is the real bound on how many
     * builds are in flight: {@link #allowed()} has already subtracted them, so widening this
     * only lets a pass spend the headroom that ceiling leaves.
     *
     * @param cap builds per pass, clamped
     * @since 0.9.72+
     */
    public static void setPerIterationCap(int cap) {
        _perIterationCap = Math.max(4, Math.min(128, cap));
    }

    /**
     * <p>Credits per peer at or below which the unanswered builds are not a flooding
     * problem this pass can ration away.
     * <p>The tally this comes from counts one credit per expired build against the
     * peer the request was sent to, over a rolling 200-credit window. Measured over
     * 8h45m on a live router, two windows of 200 credits spread across 118 and 180
     * distinct peers - 1.1 and 1.7 credits each, top peer 6. A router hammering a
     * handful of first hops reads the other way, tens of credits per peer. The two
     * states call for opposite responses: concentrated timeouts are relieved by
     * sending fewer requests to those peers, spread timeouts are not relieved by
     * anything the pass can do, and rationing them only starves the pools.
     *
     * @since 0.9.72+
     */
    static final double SILENT_HOP_SPREAD_MAX = 3d;

    /**
     * <p>Whether this router's unanswered builds are spread across enough peers that
     * rationing a pass cannot be what relieves them.
     * <p>No data is not spread: a pass with no credits yet keeps the behaviour the
     * congestion ladder asks for, rather than concluding the fabric is fine from
     * having seen nothing.
     *
     * @param creditsPerPeer credits per peer from {@link #silentHopSpread()}, NaN
     *                       when the window holds no credits
     * @return true when the timeouts are too spread for the cap to be relieving them
     * @since 0.9.72+
     */
    static boolean timeoutsAreSpread(double creditsPerPeer) {
        return !Double.isNaN(creditsPerPeer) && creditsPerPeer <= SILENT_HOP_SPREAD_MAX;
    }

    /**
     * <p>Credits per peer in the current "open session, no answer" window.
     * <p>The window is partial between tallies - it is cleared every
     * {@link #SILENT_HOP_TALLY} credits - so this reads the spread as it is known
     * right now rather than waiting for a full window to close.
     *
     * @return credits per peer, NaN when no credit has been recorded yet
     * @since 0.9.72+
     */
    double silentHopSpread() {
        int peers = _silentHopPeers.size();
        int credits = _silentHopCredits.get();
        return peers <= 0 || credits <= 0 ? Double.NaN : (double) credits / peers;
    }

    /**
     * <p>Size one pass's build budget, with no spread measurement to act on.
     *
     * @param timeoutRate the current timeout rate (0.0-1.0)
     * @param wanted build requests queued by this pass, one per build wanted
     * @param urgentWanted how many of those belong to a collapsed pool or one
     *                     holding leases about to expire
     * @return the cap, at least 1 and at most {@link #getPerIterationCap()}
     * @since 0.9.72+
     */
    static int calculatePerIterationCap(double timeoutRate, int wanted, int urgentWanted) {
        return calculatePerIterationCap(timeoutRate, wanted, urgentWanted, Double.NaN);
    }

    /**
     * <p>Size one pass's build budget from the congestion the network shows and the
     * demand sitting in front of it. The concurrency the ceiling leaves free is taken as
     * unlimited here; {@link #calculatePerIterationCap(double, int, int, double, int)} is
     * the form the dispatch pass calls, and it prices the urgent half against that headroom.
     * <p>The congestion ladder is kept as the floor of the decision: a pass runs
     * at 1-4 builds when a third of recent builds go unanswered, because those
     * unanswered builds hold their slots for the whole reply budget and a pass
     * that starts more of them holds more slots. On top of it:
     * <ul>
     * <li>demand that belongs to a pool which cannot wait - collapsed, or holding
     * leases about to lapse - is served in this pass, up to {@link
     * #getUrgentPassBuilds()};</li>
     * <li>when the timeout rate is below the restore threshold, <b>or</b> the
     * timeouts are spread across the peer set rather than concentrated on a few
     * first hops, the cap scales to drain the queue in
     * {@link #DEMAND_DRAIN_PASSES} passes, up to {@link #getPerIterationCap()}.</li>
     * </ul>
     * <p>The spread half is what the rate alone cannot see. A 31-41% timeout rate
     * pinned this cap at 8.0 against 248.7 starved builds per pass for 8h45m while
     * those timeouts were spread over 118-180 peers per 200 credits - rationing was
     * starving every pool and relieving nobody. Draining anyway is bounded, and not
     * by this method: {@link #allowed()} has already subtracted what is in flight
     * from the concurrency ceiling, so a pass can only spend the headroom the
     * ceiling leaves, and the ceiling stays the congestion control.
     *
     * @param timeoutRate the current timeout rate (0.0-1.0)
     * @param wanted build requests queued by this pass, one per build wanted
     * @param urgentWanted how many of those belong to a collapsed pool or one
     *                     holding leases about to expire
     * @param creditsPerPeer how thinly the unanswered builds are spread, from
     *                       {@link #silentHopSpread()}, NaN for no data
     * @return the cap, at least 1 and at most {@link #getPerIterationCap()}
     * @since 0.9.72+
     */
    static int calculatePerIterationCap(double timeoutRate, int wanted, int urgentWanted,
                                        double creditsPerPeer) {
        return calculatePerIterationCap(timeoutRate, wanted, urgentWanted, creditsPerPeer, 0);
    }

    /**
     * <p>Size one pass's build budget knowing how much of the concurrency ceiling the pass is
     * free to spend.
     * <p>The urgent allowance is the part that needs the headroom. {@link
     * #refreshUrgentCeiling} raises the concurrency ceiling precisely because pools are
     * collapsed or their leases are lapsing, and a flat 8-build urgent allowance then throws
     * that raise away: measured live over 74 min on 2026-12-20 the ceiling sat elevated to
     * 63-96 with 35.2 builds in flight, while the pass spent 10.3 of its slots against 41.1
     * urgent wants and left 31.3 builds starved and 17.5 pools throttled. Serving urgent
     * demand up to the free concurrency costs nothing that the ceiling was not already
     * charging - the ceiling is the congestion control, and it is applied before this method
     * is called.
     *
     * @param timeoutRate the current timeout rate (0.0-1.0)
     * @param wanted build requests queued by this pass, one per build wanted
     * @param urgentWanted how many of those belong to a collapsed pool or one
     *                     holding leases about to expire
     * @param creditsPerPeer how thinly the unanswered builds are spread, from
     *                       {@link #silentHopSpread()}, NaN for no data
     * @param concurrencyHeadroom builds this pass may start before the concurrency ceiling is
     *                            reached, from {@link #allowed()}, 0 or more
     * @return the cap, at least 1 and at most {@link #getPerIterationCap()}
     * @since 0.9.72+
     */
    static int calculatePerIterationCap(double timeoutRate, int wanted, int urgentWanted,
                                        double creditsPerPeer, int concurrencyHeadroom) {
        int ceiling = getPerIterationCap();
        int cap = calculatePerIterationCap(timeoutRate);
        if (urgentWanted > 0) {
            int allowance = Math.max(getUrgentPassBuilds(),
                                     Math.min(urgentWanted, Math.max(0, concurrencyHeadroom)));
            cap = Math.max(cap, Math.min(urgentWanted, allowance));
        }
        if (wanted > cap && (timeoutRate < _concurrencyRestoreThreshold ||
                             timeoutsAreSpread(creditsPerPeer))) {
            cap = Math.max(cap, Math.min(wanted / DEMAND_DRAIN_PASSES, ceiling));
        }
        return Math.min(cap, ceiling);
    }

    /**
     * <p>How many of this pass's wanted builds belong to a pool that cannot wait for
     * the next pass - one with no usable tunnel, or one holding leases inside the
     * pre-build window.
     * <p>Counted per wanted entry, because the wanted list carries one entry per
     * build, and the cap is a build budget.
     *
     * @param wanted the pools wanting builds, one entry per build wanted, may be
     *               empty, never null
     * @return the number of wanted builds that are time-critical
     * @since 0.9.72+
     */
    static int countUrgentWanted(List<TunnelPool> wanted) {
        int urgent = 0;
        for (TunnelPool pool : wanted) {
            if (pool.getNearExpiryCount() > 0 || pool.getUsableTunnelCount() <= 0) {
                urgent++;
            }
        }
        return urgent;
    }

    /**
     * <p>Calculate adaptive timeouts based on recorded build outcomes.
     * Starts from mainline's base values (13s/10s) and adjusts
     * marginally in either direction based on success rate.
     * <p>
     * Adaptive ranges:
     * REQUEST_TIMEOUT:   13s base, 10-18s range
     * FIRST_HOP_TIMEOUT: 10s base, 8-15s range
     * <p>
     * Also adjusts concurrent build capacity based on timeout rate
     * to prevent overwhelming the IB reply path.
     *
     * @since 0.9.71+ adaptive concurrency throttle added
     */
    private void calculateAdaptiveTimeoutFromSuccess() {
        int count = Math.min(_windowWriteIndex.get(), WINDOW_SIZE);
        if (count < 10) { return; }

        int successes = windowResultCount(_buildResults, count, Result.SUCCESS);
        // The answered half of the expiries comes back out of the timeout count, and out of
        // the sample it is divided by. A build the network answered after we stopped waiting
        // for it is not congestion on the reply path, and this is the number that decides
        // whether the concurrency ceiling is cut and how many builds the next pass may
        // start. Measured live on 2026-12-20 over 13h40m: 6,446 of the 84,291 builds whose
        // budget ran out were answered anyway, and the rate the throttle was acting on read
        // 40.5%, above its 50% trip only because the Tuner had already raised that trip.
        int timeouts = unansweredTimeouts(_buildResults, count);
        int measured = measuredBuilds(_buildResults, count);
        if (measured < 10) { return; }
        double successRate = (double) successes / measured;
        double timeoutRate = (double) timeouts / measured;
        _timeoutRate = timeoutRate;

        // Base timeout from mainline (13s normal, 15s slow)
        long baseTimeout = BuildRequestor.getRequestTimeout(_context);

        // Start at base, then adjust from the success rate. The timeout rate drives the
        // concurrency throttle further down rather than the deadline - see
        // adaptiveTimeoutDelta() for the measurement behind that. Unclamped on purpose;
        // see combineAdaptiveTimeout() for why the base and the final budget are bounded
        // elsewhere, and clamping here collapsed every branch onto the base.
        long ladder = combineAdaptiveTimeout(baseTimeout, successRate);

        // Then let the network set it. The ladder only knows how many builds failed,
        // never how long the ones that succeeded took, so on a router whose builds
        // answer in under a second it still handed every unanswered build a 12s slot.
        // The measured percentile sizes the budget in both directions, and the
        // headroom bound is what stops a slow peer from being chased.
        // Measured per direction, because one percentile cannot serve both: over
        // 1,392 answered builds the outbound client 95th percentile was 1.5s and the
        // inbound client one 32s. A single budget was therefore set by inbound and
        // held every failed outbound build for a median 34s to learn what a 1.5s
        // answer had already said.
        // Sized from every reply we have ever seen, not from the builds that
        // answered in time. The answered-only view is truncated at the deadline it
        // is meant to set: over 1,723 inbound replies the answered 95th percentile
        // read 18.2s under a 20s deadline, while the same percentile including the
        // 109 replies that arrived too late read 28.4s. A budget that cannot see a
        // late reply keeps cutting the tail that produced it, and the tunnel is
        // counted as failed and then adopted anyway.
        // Read over the whole reply ring, not the outcome window: see
        // REPLY_RING_SIZE for why a percentile and a rate need different sample sizes.
        // Read at the tail rank too: see REPLY_LATENCY_PERCENTILE for why the 95th
        // cannot see a tail of 1.3% of replies no matter how wide the ring is.
        int replyCount = Math.min(_replyWriteIndex.get(), REPLY_RING_SIZE);
        long inboundPct = replyLatencyPercentile(_replyLatencies, _replyDirections, replyCount,
                                                 REPLY_LATENCY_PERCENTILE, true);
        long outboundPct = replyLatencyPercentile(_replyLatencies, _replyDirections, replyCount,
                                                  REPLY_LATENCY_PERCENTILE, false);
        // Which sample each direction's number came from, so the DEBUG row can say what
        // its percentile is a percentile of.
        boolean inboundFromRing = inboundPct > 0;
        boolean outboundFromRing = outboundPct > 0;
        // A direction with too few replies recorded falls back to the answered-build
        // window - a truncated estimate beats no estimate, and the ring fills within
        // a few dozen builds.
        if (inboundPct <= 0) {
            inboundPct = latencyPercentile(_buildLatencies, _buildResults, count,
                                           BUILD_LATENCY_PERCENTILE, Boolean.TRUE);
            inboundFromRing = false;
        }
        if (outboundPct <= 0) {
            outboundPct = latencyPercentile(_buildLatencies, _buildResults, count,
                                            BUILD_LATENCY_PERCENTILE, Boolean.FALSE);
            outboundFromRing = false;
        }
        // The ceiling is per direction too. The bound exists to stop one direction's slow
        // tail dragging the other's budget, and one shared ceiling re-couples them at
        // exactly the point where their measured latencies are furthest apart.
        long maxInbound = deadlineCeilingMs(baseTimeout, inboundPct);
        long maxOutbound = deadlineCeilingMs(baseTimeout, outboundPct);
        _adaptiveDeadlineInbound = buildDeadlineFromLatency(ladder, inboundPct,
                                                            MIN_BUILD_DEADLINE_MS, maxInbound);
        _adaptiveDeadlineOutbound = buildDeadlineFromLatency(ladder, outboundPct,
                                                             MIN_BUILD_DEADLINE_MS, maxOutbound);
        // Count the windows in which the absolute cap, not the network, set the budget, and
        // by how much it fell short of what the latencies asked for. The cap is deliberate -
        // see deadlineCeilingMs(long, long) - so this records the cost of it rather than
        // quietly moving it.
        long clampIn = deadlineClampMs(inboundPct, maxInbound);
        long clampOut = deadlineClampMs(outboundPct, maxOutbound);
        if (clampIn > 0) {
            _context.statManager().addRateData(STAT_DEADLINE_CLAMPED, clampIn);
        }
        if (clampOut > 0) {
            _context.statManager().addRateData(STAT_DEADLINE_CLAMPED, clampOut);
        }

        // Adaptive concurrency throttle: reduce max concurrent builds when
        // timeout rate is high to prevent overwhelming the IB reply path.
        // The root cause of high timeout rates is IB tunnel congestion from
        // too many concurrent build replies.  Reducing concurrency improves
        // per-build success rate at the cost of slower aggregate build speed.
        int baseMax = getMaxConcurrentBuilds();
        if (shouldThrottleConcurrency(timeoutRate)) {
            // Throttle: cut the CURRENT value by 20%, floored at 60% of base, so
            // a sustained timeout storm walks concurrency down to the floor
            // instead of pinning at a single shallow step.
            int throttled = throttledConcurrency(_adaptiveMaxConcurrentBuilds, baseMax);
            if (_adaptiveMaxConcurrentBuilds > throttled) {
                _adaptiveMaxConcurrentBuilds = throttled;
            }
        } else if (shouldRestoreConcurrency(timeoutRate)) {
            // Restore: a small step toward base, so recovery ramps instead of
            // snapping back to full concurrency and re-triggering the throttle.
            _adaptiveMaxConcurrentBuilds = restoredConcurrency(_adaptiveMaxConcurrentBuilds, baseMax);
        }
        // Put the ceiling back inside the range the throttle chooses within.
        // Both steps above only ever move it down from wherever it sits, so a base
        // that has since grown leaves the ceiling below the floor that base
        // defines, and nothing in either branch can lift it: measured live on
        // 2026-12-03 the ceiling held at 9 in all 60 windows while the base was
        // 48 and that base's floor was 28, because the ceiling had been walked
        // down during an earlier, smaller base and the restore gate never opened.
        _adaptiveMaxConcurrentBuilds = clampConcurrencyCeiling(_adaptiveMaxConcurrentBuilds, baseMax);

        // Also calculate adaptive first-hop timeout based on first-hop success rate
        int firstHopTotal = firstHopWindowCount(_firstHopWriteIndex.get());
        if (firstHopTotal >= 10) {
            int firstHopSuccesses = firstHopSuccessCount(_firstHopResults, firstHopTotal);
            double firstHopSuccessRate = (double) firstHopSuccesses / firstHopTotal;

            // Base first-hop timeout from mainline (10s). Published as a single
            // write: this method runs on the executor thread and, through
            // buildComplete(), on the build-reply message thread and the reply
            // timeout job, and the base is routinely outside the 8-15s window
            // (this router runs it at 20s), so stepping the field in place let a
            // concurrent dispatch read an unclamped value.
            long baseFirstHop = BuildRequestor.getFirstHopTimeout(_context);
            long adaptiveFirstHop = nextFirstHopTimeout(baseFirstHop, firstHopSuccessRate);
            _adaptiveFirstHopTimeout = adaptiveFirstHop;

            if (_log.shouldDebug()) {
                _log.debug("Adaptive first-hop timeout: " + (adaptiveFirstHop / 1000) +
                           "s (success: " + (int)(firstHopSuccessRate * 100) +
                           "%, failures: " + (firstHopTotal - firstHopSuccesses) +
                           "/" + firstHopTotal + ")");
            }
        }

        if (_log.shouldDebug()) {
            _log.debug("Adaptive build timeout -> Inbound: " +
                       DataHelper.formatDuration(_adaptiveDeadlineInbound) +
                       " * Outbound: " + DataHelper.formatDuration(_adaptiveDeadlineOutbound) +
                       "\n* Success: " + (int)(successRate * 100) + "%" +
                       " * Timed out: " + (int)(timeoutRate * 100) + "%" +
                       " * Concurrency: " + _adaptiveMaxConcurrentBuilds + " of " + baseMax + " builds" +
                       "\n* Slowest builds: " + latencySampleValue(inboundPct, inboundFromRing, true) +
                       " * " + latencySampleValue(outboundPct, outboundFromRing, false) +
                       " * Base: " + DataHelper.formatDuration(baseTimeout) +
                       "\n* Budget ceiling: " + DataHelper.formatDuration(maxInbound) +
                       " inbound * " + DataHelper.formatDuration(maxOutbound) + " outbound" +
                       (clampIn + clampOut > 0
                        ? " -> the cap cut the measured latencies " +
                          DataHelper.formatDuration(Math.max(clampIn, clampOut)) + " short"
                        : " -> the measured latencies set the budget"));
        }
    }

    /**
     * <p>Safety ceiling for any computed adaptive build timeout, regardless of
     * tunnel length, direction, system load, or measured RTT.
     *
     * @since 0.9.71+
     */
    private static final long MAX_ADAPTIVE_TIMEOUT_MS = 45 * 1000L;
    /**  <p>Ms added per extra hop beyond the 3-hop baseline  @since 0.9.71+. */
    private static final long LENGTH_STEP_MS = 5 * 1000L;
    /**  <p>Hop count at or below which no length adjustment applies  @since 0.9.71+. */
    private static final int LENGTH_BASELINE = 3;
    /**
     * <p>Build completion time above which a build counts as slow.
     * <p>Half the floor the build reply deadline is clamped to in
     * {@link #calculateAdaptiveTimeoutFromSuccess}. Half rather than the deadline itself, so the
     * count stays selective:
     * anything it records is a build that would have been at risk of expiring had the budget
     * been at its floor. If nearly every build were counted the stat would just mirror
     * {@code tunnel.buildClientSuccess} and say nothing new, and if none were it would be dead.
     * <p>This exists for the same reason as {@code udp.*EstablishSlow}. The success stats
     * record a duration but expose only a mean, and build latency is right-skewed, so the mean
     * says little about the builds that nearly timed out - which are exactly the ones a reply
     * budget has to cover.
     *
     * @since 0.9.71+
     */
    static final long SLOW_BUILD_MS = 5 * 1000L;
    /** <p>CPU load percentage above which the +2s load term applies.  @since 0.9.71+. */
    private static final int CPU_LOAD_HIGH = 80;
    /** <p>CPU load percentage above which the +3s load term applies.  @since 0.9.71+. */
    private static final int CPU_LOAD_CRITICAL = 90;

    /**  <p>Success rate above which the network is answering fast enough to shave time off  @since 0.9.71+. */
    private static final double SUCCESS_FAST = 0.85;
    /**  <p>Success rate above which the base timeout is left alone  @since 0.9.71+. */
    private static final double SUCCESS_GOOD = 0.70;
    /**  <p>Success rate above which a modest timeout increase applies  @since 0.9.71+. */
    private static final double SUCCESS_MODERATE = 0.50;
    /**  <p>Reduction applied when the network is fast  @since 0.9.71+. */
    private static final long FAST_NETWORK_REDUCTION_MS = -3 * 1000L;
    /**  <p>Increase applied at moderate success  @since 0.9.71+. */
    private static final long MODERATE_RECOVERY_MS = 2 * 1000L;
    /**  <p>Increase applied at low success driven by rejects rather than timeouts  @since 0.9.71+. */
    private static final long LOW_SUCCESS_RECOVERY_MS = 5 * 1000L;
    /**  <p>Fraction of the current concurrency removed on each throttle crossing  @since 0.9.71+. */
    private static final double THROTTLE_FACTOR = 0.80;
    /**  <p>Fraction of base concurrency the throttle may not go below  @since 0.9.71+. */
    private static final double THROTTLE_FLOOR_RATIO = 0.60;
    /**  <p>Base concurrency is restored in 1/THROTTLE_RESTORE_DIVISOR steps  @since 0.9.71+. */
    private static final int THROTTLE_RESTORE_DIVISOR = 16;
    /**
     * <p>Lower bound on the adaptive first-hop timeout, in milliseconds. Taken from
     * the band {@link BuildRequestor} enforces, so the Tuner, this adaptive step
     * and the value actually used by a dispatch cannot drift apart.
     * @since 0.9.72+
     */
    static final long MIN_ADAPTIVE_FIRST_HOP_MS = BuildRequestor.MIN_FIRST_HOP_TIMEOUT_MS;
    /** <p>Upper bound on the adaptive first-hop timeout, see {@link #MIN_ADAPTIVE_FIRST_HOP_MS}. @since 0.9.72+ */
    static final long MAX_ADAPTIVE_FIRST_HOP_MS = BuildRequestor.MAX_FIRST_HOP_TIMEOUT_MS;

    /**
     * <p>Calculate adaptive timeout based on tunnel characteristics and network conditions.
     * <p>
     * Convenience wrapper for single-config callers. Scans that evaluate many
     * configs in one pass should fetch the two invariant inputs once and call
     * {@link #calculateAdaptiveTimeout(PooledTunnelCreatorConfig, int, long)}.
     *
     * @param cfg the tunnel configuration
     * @return adaptive timeout in milliseconds
     * @since 0.9.71+
     */
    private long calculateAdaptiveTimeout(PooledTunnelCreatorConfig cfg) {
        return calculateAdaptiveTimeout(cfg, SystemVersion.getCPULoadAvg(), getRttTimeoutFloor());
    }

    /**
     * <p>Cached-variant of {@link #calculateAdaptiveTimeout(PooledTunnelCreatorConfig)}.
     * <p>
     * The CPU load and RTT floor do not vary per config, only the tunnel length
     * and direction do, so a scan over many in-flight builds fetches them once
     * and passes them in.  {@link SystemVersion#getCPULoadAvg} is already
     * cached for one second and {@link #getRttTimeoutFloor} reads a rate
     * statistic, so both are stable across a single scan.
     *
     * @param cfg the tunnel configuration
     * @param cpuLoad cached value of {@link SystemVersion#getCPULoadAvg}
     * @param rttFloor cached value of {@link #getRttTimeoutFloor}
     * @return adaptive timeout in milliseconds
     * @since 0.9.71+
     */
    private long calculateAdaptiveTimeout(PooledTunnelCreatorConfig cfg, int cpuLoad, long rttFloor) {
        return computeAdaptiveTimeout(deadlineFor(cfg.isInbound()), cfg.getLength(), cpuLoad, rttFloor);
    }

    /**
     * <p>The adjustment to add to the base build timeout, from the success rate alone.
     * <p>The timeout rate is deliberately not an input. It used to be, and reaching that
     * branch was itself a bug worth recording: the test sat after {@code successRate > 0.50},
     * so the intended +7s was unreachable for every success rate above half - exactly the band
     * where a high timeout rate is most expensive, a timeout burning a whole build slot where
     * a reject costs a round trip. Reordering fixed the reachability and the +7s then did
     * what it said.
     * <p>It no longer belongs here. The +7s was justified while an outbound session
     * establishment was abandoning ~117 handshakes a minute at 2250ms: a build waiting on
     * one of those genuinely needed more time. That deadline is now floored at 4000ms and
     * the abandonments are gone, so the timeouts that remain are not premature ones, and
     * buying them 7 extra seconds only holds a build slot longer. Measured across an
     * 11.8 minute window either side of that change, build success fell from 64.5% to
     * 56.0% (-8.5pp, 4.2 sigma) and throughput 12%, with the timeout-to-reject ratio
     * worsening from 1.55:1 to 3.2:1 - the signature of builds waiting rather than failing.
     * <p>The timeout rate still drives the concurrency throttle below, which is the lever
     * that reduces occupancy. One signal, one lever: timeouts should shrink the amount of
     * work in flight, not inflate how long each item may hold a slot.
     *
     * @param successRate fraction of recent builds that succeeded, 0..1
     * @return milliseconds to add to the base timeout; may be negative
     * @since 0.9.71+
     */
    static long adaptiveTimeoutDelta(double successRate) {
        if (successRate > SUCCESS_FAST) {
            return FAST_NETWORK_REDUCTION_MS;
        }
        if (successRate > SUCCESS_GOOD) {
            return 0;
        }
        if (successRate > SUCCESS_MODERATE) {
            return MODERATE_RECOVERY_MS;
        }
        return LOW_SUCCESS_RECOVERY_MS;
    }

    /**
     * <p>Combine the Tuner's base timeout with the success-rate adjustment.
     * <p>Pure, and deliberately unclamped. The base is already bounded by the
     * Tuner's own range, and the final budget is bounded by
     * {@link #computeAdaptiveTimeout} through {@code MAX_ADAPTIVE_TIMEOUT_MS}, so
     * clamping here to the same endpoints as the base only destroyed information:
     * with the base at 30s the GOOD (+0), MODERATE (+2s) and LOW (+5s) branches all
     * collapsed onto 30s, and with the base at 10s the FAST (-3s) branch collapsed up
     * to 10s. Logged samples sat pinned at the 30s ceiling 75% of the time, which is
     * what a degenerate ladder looks like from outside.
     * <p>Extracted from the adaptive-timeout update so that reachability of every
     * branch across the base range is unit-testable without a router. While the
     * arithmetic lived only inside the instance method, the sole way to test it was
     * to reimplement it in the test -- which passes whether or not the real code
     * clamps, so it proved nothing.
     *
     * @param baseTimeout the Tuner's current build request timeout in ms
     * @param successRate fraction of recent builds that succeeded, 0..1
     * @return the base adjusted for success rate, in ms; not clamped
     * @since 0.9.71+
     */
    static long combineAdaptiveTimeout(long baseTimeout, double successRate) {
        return baseTimeout + adaptiveTimeoutDelta(successRate);
    }

    /**
     * <p>Percentile of the successful-build latency ring used as the fallback reply
     * budget. 95 rather than the mean: build latency is right-skewed, and the
     * budget has to cover the builds that nearly missed it, which are exactly the
     * ones a mean hides.
     * <p>This is the fallback rank only. The answered-build ring holds a few dozen
     * samples per direction, and a rank past the 95th of a sample that small is one
     * or two replies, which is noise rather than a distribution - so the fallback
     * stays here while the reply ring, which holds a thousand, is read at {@link
     * #REPLY_LATENCY_PERCENTILE}.
     *
     * @since 0.9.72+
     */
    static final int BUILD_LATENCY_PERCENTILE = 95;

    /**
     * <p>Percentile of the reply-latency ring that sizes the reply budget.
     * <p>The rank has to sit above the share of replies that arrive after their own
     * deadline, or the budget is blind to them by construction: it is taken from a
     * sample whose tail it then throws away. Measured live over 9.5 min on a
     * floodfill with the ring already widened to {@link #REPLY_RING_SIZE}: 17
     * outbound replies landed after their deadline against roughly 143 outbound
     * builds a minute - 1.3% of that direction's replies - and 35 inbound, 2.6%. At
     * the 95th percentile of the ~500 replies a direction holds in the ring the
     * sizing value is the 25th-slowest, so a tail of five replies in the ring cannot
     * reach it no matter how late it is: the outbound budget held at a median 11s
     * while those replies answered at a median 25s, and 33 outbound builds a minute
     * were thrown away and rebuilt.
     * <p>99 puts the sizing value at the 5th-slowest reply of the direction, which is
     * where that tail actually sits. What it may cost is bounded twice over: {@link
     * #deadlineCeilingMs(long, long)} keeps it near the Tuner's base, and {@link
     * #MAX_ADAPTIVE_TIMEOUT_MS} is the absolute cap, whose shortfall {@link
     * #deadlineClampMs(long, long)} still reports.
     *
     * @since 0.9.72+
     */
    static final int REPLY_LATENCY_PERCENTILE = 99;

    /**
     * <p>Name the sample a measured build latency was taken from, for the row that
     * prints it.
     * <p>A percentile means nothing without the sample behind it, and the two samples
     * read here are sized and ranked differently on purpose: the reply ring is read at
     * {@link #REPLY_LATENCY_PERCENTILE} because it holds a thousand replies and has to
     * reach a tail of about one in a hundred, the answered-build window at {@link
     * #BUILD_LATENCY_PERCENTILE} because it holds a few dozen and a deeper rank there
     * is one or two replies. The row labelled both of them "95th percentile", which
     * made the ring's number read like the fallback's.
     *
     * @param fromReplyRing true if the value came from the reply ring, false if the
     *                      answered-build window produced it because the ring held too
     *                      few measurable replies of that direction
     * @return the sample and the rank read from it, as {@code "reply-ring rank 99"} or
     *         {@code "answered-build rank 95"}
     * @since 0.9.72+
     */
    static String latencySampleSource(boolean fromReplyRing) {
        return fromReplyRing ? "reply-ring rank " + REPLY_LATENCY_PERCENTILE
                             : "answered-build rank " + BUILD_LATENCY_PERCENTILE;
    }

    /**
     * <p>One direction's measured latency for that row, labelled with the sample it came
     * from, or the words saying there was no measurement to label.
     *
     * @param pctMs the measured percentile in ms, or 0 when too few replies of that
     *              direction were measurable
     * @param fromRing true if the value came from the reply ring, false if the
     *                 answered-build window produced it
     * @param inbound true to label the inbound direction, false for the outbound one
     * @return the value beside its sample, as {@code "Inbound 25s at reply-ring rank
     *         99"}, or the words saying so when nothing was measured
     * @since 0.9.72+
     */
    static String latencySampleValue(long pctMs, boolean fromRing, boolean inbound) {
        String dir = inbound ? "Inbound" : "Outbound";
        if (pctMs <= 0) {
            return dir + " too few replies to measure";
        }
        return dir + ' ' + DataHelper.formatDuration(pctMs) + " at " + latencySampleSource(fromRing);
    }

    /**
     * <p>Successful builds the latency ring must hold before its percentile is used.
     * Below this the sample is startup noise, and a deadline taken from a handful
     * of builds moves the whole router's build behaviour on evidence that will not
     * survive the next minute.
     *
     * @since 0.9.72+
     */
    static final int MIN_LATENCY_SAMPLES = 20;

    /**
     * <p>Added to the measured percentile to get the reply budget, so the budget
     * covers the part of the tail past the percentile rather than sitting at it.
     *
     * @since 0.9.72+
     */
    static final long LATENCY_MARGIN_MS = 3 * 1000L;

    /**
     * <p>How far the measured latency may lift the budget above the operator's base.
     * <p>This is the flexibility half of the rule, and the bound is the point of
     * it. A percentile far above the base says the peers being picked are slow, and
     * the answer to a slow peer is to stop picking it, not to wait for it: waiting
     * holds a build slot, and a slot held by a build that never lands is a slot not
     * spent on a peer that would.
     * <p>The bound also caps the deadline the network can reach, so the Tuner sizes
     * its base against it - see {@code Tuner.buildBudgetFloorMs()} - and the claim
     * that waiting buys nothing has to hold up against the replies that did arrive
     * late. Measured over 2h here: 2,427 client builds expired unanswered and 230
     * of them (9.5%) were answered afterwards at 23-64s, so a share of the builds
     * the budget gave up were ones the network had already answered.
     *
     * @since 0.9.72+
     */
    public static final long LATENCY_HEADROOM_MS = 15 * 1000L;

    /**
     * <p>Lower bound on the reply budget however fast the network answers.
     * <p>A build is three hops of crypto plus a reply back through the network, so
     * an honest build on a healthy path still costs seconds even when the median is
     * under one. Measured here: successful client builds average 3.4s with 93% under
     * 5s, so a floor of 5s sits below the honest tail and above the median, and it
     * is the floor the Tuner's own range reaches.
     *
     * @since 0.9.72+
     */
    static final long MIN_BUILD_DEADLINE_MS = 5 * 1000L;

    /**
     * <p>Record how long one build reply took to reach us, in the ring the reply
     * budget is sized from.
     * <p>Called for a reply that arrived while its build was still waiting and for
     * one that arrived after that build had been given up on. The second kind is
     * the point of the ring: a budget sized only from the first kind is sized from
     * what its own deadline let through, and can never grow to cover the replies
     * the deadline cut off.
     * <p>A reply with no creation time recorded still takes a slot and writes 0,
     * so the two rings stay aligned entry by entry and a stale latency is never
     * read as belonging to a later reply.
     *
     * @param latencies the reply-latency ring, in ms
     * @param directions the ring recording each sample's direction, the same
     *                   length as {@code latencies}
     * @param writeIndex monotonically increasing write counter, wrapped modulo
     *                   {@code latencies.length}
     * @param inbound whether the build this reply answers was inbound
     * @param latencyMs how long the request waited, in ms, or 0 when no creation
     *                  time was ever stamped
     * @since 0.9.72+
     */
    static void recordReplyLatency(long[] latencies, byte[] directions, AtomicInteger writeIndex,
                                   boolean inbound, long latencyMs) {
        int idx = writeIndex.getAndIncrement() % latencies.length;
        latencies[idx] = latencyMs > 0 ? latencyMs : 0;
        directions[idx] = inbound ? REPLY_INBOUND : REPLY_OUTBOUND;
    }

    /**
     * <p>Percentile of the reply latencies recorded for one direction, late replies
     * included.
     * <p>This is the uncensored view of how long a reply takes: every reply that
     * ever reached us is in it, not only the ones that arrived before their build
     * was given up on. Compare {@link #latencyPercentile}, which sees only builds
     * that succeeded and therefore reports a tail truncated at the deadline that
     * is being sized.
     *
     * @param latencies the reply-latency ring, in ms
     * @param directions the ring recording each sample's direction
     * @param count how many leading entries to examine; a count past the array end
     *              is ignored, so a count larger than the array is safe
     * @param pct the percentile to return, 1-100
     * @param inbound true for replies to inbound builds, false for outbound
     * @return the percentile in ms, or 0 when too few samples of that direction
     *         were recorded to measure anything
     * @since 0.9.72+
     */
    static long replyLatencyPercentile(long[] latencies, byte[] directions, int count, int pct,
                                       boolean inbound) {
        int max = Math.min(Math.min(count, latencies.length), directions.length);
        long[] samples = new long[max];
        int n = 0;
        byte want = inbound ? REPLY_INBOUND : REPLY_OUTBOUND;
        for (int i = 0; i < max; i++) {
            if (latencies[i] <= 0 || directions[i] != want) {continue;}
            samples[n++] = latencies[i];
        }
        if (n < MIN_LATENCY_SAMPLES) {return 0;}
        Arrays.sort(samples, 0, n);
        // Same rounding as latencyPercentile(): a small sample is never read as
        // more optimistic than it is.
        int idx = (int) Math.ceil(n * (pct / 100.0)) - 1;
        if (idx < 0) {idx = 0;}
        if (idx >= n) {idx = n - 1;}
        return samples[idx];
    }

    /**
     * <p>Percentile of the latencies recorded for successful builds of one direction.
     * <p>Pure and static so the deadline can be pinned by unit tests without a
     * router. The two rings are read at the same indices and must be the same
     * length; a latency is only counted when its own entry recorded a success, so a
     * slot left over from an earlier lap of the ring cannot be read as a latency of
     * a build that failed.
     * <p>Direction is separable because the two directions do not answer on the
     * same clock, and a shared percentile is therefore set by whichever is slower.
     * Measured over 1,392 answered builds: the outbound client 95th percentile was
     * 1.5s (p50 327ms) while the inbound client one was 32s, and 19.5% of inbound
     * builds took over 10s. One number for both was 26s, so every failed outbound
     * build - 98.8% of which had already failed to answer by then - held its
     * pool's build slot for the inbound tail.
     * <p>Each direction is measured against its own successes, so a direction with
     * too few of them returns 0 and its caller falls back to the success-rate
     * ladder rather than borrowing the other direction's number.
     *
     * @param latencies the latency ring, parallel to {@code results}
     * @param results the packed result ring from {@link #windowEntry}
     * @param count how many leading entries to examine; a count past the array end
     *              is ignored, so a count larger than the array is safe
     * @param pct the percentile to return, 1-100
     * @param inbound null to take both directions, true for inbound builds only,
     *                false for outbound builds only
     * @return the percentile in ms, or 0 when too few successes were recorded to
     *         measure anything
     * @since 0.9.72+
     */
    static long latencyPercentile(long[] latencies, byte[] results, int count, int pct,
                                  Boolean inbound) {
        int max = Math.min(Math.min(count, results.length), latencies.length);
        long[] samples = new long[max];
        int n = 0;
        for (int i = 0; i < max; i++) {
            if (windowResult(results[i]) != Result.SUCCESS) {continue;}
            if (inbound != null && windowInbound(results[i]) != inbound.booleanValue()) {continue;}
            long ms = latencies[i];
            if (ms > 0) {samples[n++] = ms;}
        }
        if (n < MIN_LATENCY_SAMPLES) {return 0;}
        Arrays.sort(samples, 0, n);
        // Round up to the next sample: of 21 samples the 95th percentile is the 20th,
        // not the 19th, so a small sample is never read as more optimistic than it is.
        int idx = (int) Math.ceil(n * (pct / 100.0)) - 1;
        if (idx < 0) {idx = 0;}
        if (idx >= n) {idx = n - 1;}
        return samples[idx];
    }

    /**
     * <p>Size the build reply budget from what successful builds actually took.
     *
     * <p>The Tuner's base is a configuration constant, and until now it was the only
     * input to the budget: this router ran it at its floor of 10s while 93% of its
     * successful builds finished inside 5s, so every build that was not going to be
     * answered held its slot for twice as long as an answered one needed. Feeding the
     * measured percentile in both directions is what makes the budget a measurement:
     * a network that answers in 2s gets a short budget and frees slots from dead
     * peers sooner, and a network that answers in 20s gets a long one without waiting
     * for the operator to notice.
     * <p>{@code maxMs} is where the headroom bound lands, and it is what keeps this
     * from chasing a slow network: past it the diagnosis is slow peers, and the fix is
     * peer selection, not a longer wait.
     *
     * @param fallback the budget from the operator's base and the success-rate
     *                 ladder, used while nothing has been measured
     * @param measuredPct the percentile of successful build latencies in ms, or 0
     *                    when too few successes were recorded
     * @param minMs the lower bound on the budget, see {@link #MIN_BUILD_DEADLINE_MS}
     * @param maxMs the upper bound the measurement may reach
     * @return the budget in ms
     * @since 0.9.72+
     */
    static long buildDeadlineFromLatency(long fallback, long measuredPct, long minMs, long maxMs) {
        if (measuredPct <= 0) {return fallback;}
        long need = measuredPct + LATENCY_MARGIN_MS;
        if (need < minMs) {return minMs;}
        return Math.min(need, maxMs);
    }

    /**
     * <p>Highest reply budget this base may produce, whatever the latencies measure.
     * <p>The base plus {@link #LATENCY_HEADROOM_MS}, capped at {@link
     * #MAX_ADAPTIVE_TIMEOUT_MS}: the bound with nothing measured yet, and the floor of the
     * one {@link #deadlineCeilingMs(long, long)} actually uses once a direction's latencies
     * are known.
     *
     * @param baseTimeoutMs the configured build request timeout in ms
     * @return the ceiling the latency-derived budget may reach, in ms
     * @since 0.9.72+
     */
    static long deadlineCeilingMs(long baseTimeoutMs) {
        return deadlineCeilingMs(baseTimeoutMs, 0);
    }

    /**
     * <p>Highest reply budget this base may produce for a direction whose measured reply
     * latency is {@code measuredPctMs}.
     * <p>The base plus {@link #LATENCY_HEADROOM_MS} is the floor of the bound, and the
     * direction's own percentile plus {@link #LATENCY_MARGIN_MS} may raise it, up to {@link
     * #MAX_ADAPTIVE_TIMEOUT_MS}. A bound that cannot reach the latency it is meant to cover
     * does not stop the budget chasing a slow network - it manufactures the failure it was
     * set up to avoid. Measured live over 74 min on 2026-12-20 with the base at its 5,000ms
     * floor: the bound held the inbound budget at 20s while the builds that did succeed
     * answered at a median 25s and a 90th percentile of 39s, and {@code
     * tunnel.buildDeadlineClamped} recorded 2,560 windows averaging 7,929ms of budget cut
     * off. Each of those is a build abandoned, its reply arriving to nothing, and then
     * rebuilt from the start - the wait paid twice for one tunnel.
     * <p>{@link #MAX_ADAPTIVE_TIMEOUT_MS} stays the hard top, and the bound stays per
     * direction: past the cap the diagnosis is slow peers and the fix is peer selection,
     * not a longer wait, and a ceiling shared between directions lets a thin outbound tail
     * be priced at the inbound one.
     *
     * @param baseTimeoutMs the configured build request timeout in ms
     * @param measuredPctMs that direction's measured reply latency percentile in ms, 0 or
     *                      less when too few replies were recorded to measure
     * @return the ceiling the latency-derived budget may reach, in ms
     * @since 0.9.72+
     */
    static long deadlineCeilingMs(long baseTimeoutMs, long measuredPctMs) {
        long measured = measuredPctMs > 0 ? measuredPctMs + LATENCY_MARGIN_MS : 0;
        return Math.min(Math.max(baseTimeoutMs + LATENCY_HEADROOM_MS, measured),
                        MAX_ADAPTIVE_TIMEOUT_MS);
    }

    /**
     * <p>How much reply budget the measured latencies asked for beyond the ceiling.
     * <p>Zero means the network set the budget; anything else means the absolute cap did,
     * and by how much it fell short. Measured live over 115 minutes on a floodfill running
     * this parameter at 8s: the ceiling held the inbound budget at 23s while the 95th
     * percentile of inbound build replies measured 19-69s, and 918 replies arrived after
     * their deadline at a median 27s. Whether the cap should move is a decision; this is the
     * measurement that makes it an informed one.
     *
     * @param measuredPct the percentile of measured build reply latencies in ms, or
     *                    0 when too few were recorded to measure
     * @param ceilingMs the ceiling from {@link #deadlineCeilingMs(long, long)}
     * @return the ms of budget the bound cut off, 0 when the measurement fit under it
     * @since 0.9.72+
     */
    static long deadlineClampMs(long measuredPct, long ceilingMs) {
        if (measuredPct <= 0) {return 0;}
        long need = measuredPct + LATENCY_MARGIN_MS;
        return need > ceilingMs ? need - ceilingMs : 0;
    }

    /**
     * <p>Decide whether a build sitting in the building map has escaped its deadline.
     *
     * <p>An entry with no usable creation timestamp is expired rather than kept:
     * there is nothing to age it against, so keeping it means it occupies a dispatch
     * slot indefinitely. This is the predicate the expiry scan uses in place of the
     * old inline test, which required a positive timestamp and therefore never
     * expired such a build.
     *
     * @param created the first hop's creation time in ms, or a non-positive value
     *                when no caller ever stamped it
     * @param now current time in ms
     * @param adaptiveTimeout the deadline in ms this build was allowed; a
     *                        non-positive value disables expiry rather than
     *                        expiring everything at once
     * @return true when the build must be evicted from the building map
     * @since 0.9.71+
     */
    static boolean isBuildExpired(long created, long now, long adaptiveTimeout) {
        if (adaptiveTimeout <= 0) { return false; }
        if (created > 0) {
            // A creation in the future (clock skew) ages to zero, never negative-
            // expired, so it expires only once the deadline has genuinely passed.
            return now >= created + adaptiveTimeout;
        }
        return true;
    }

    /**
     * <p>Decide whether a build reply reached us after the deadline its build was
     * expired at.
     * <p>The same deadline the expiry scan applies, {@link #isBuildExpired}, decides
     * this, so a reply called late here is exactly one that scan has already charged
     * a timeout for. A non-positive deadline turns the deadline off, so nothing can
     * miss it.
     *
     * @param buildTimeMs how long the build waited for its reply, in ms
     * @param deadlineMs the deadline that build was allowed, in ms
     * @return true when the reply landed after the deadline had passed
     * @since 0.9.72+
     */
    static boolean replyArrivedLate(long buildTimeMs, long deadlineMs) {
        return deadlineMs > 0 && buildTimeMs > deadlineMs;
    }

    /**
     * <p>Subtract the builds still holding a slot from the dispatch budget.
     *
     * <p>Never returns a negative value: a caller that treated the result as a
     * build count would dispatch none at all, and the pre-emergency path would
     * then spin against a budget that can only recover by builds timing out.
     *
     * @param allowed the budget before this reduction, non-negative in practice
     * @param concurrent builds still in the building map after expiry
     * @return the remaining budget, at least zero
     * @since 0.9.71+
     */
    static int applyConcurrentReduction(int allowed, int concurrent) {
        int remaining = concurrent > 0 ? allowed - concurrent : allowed;
        return remaining > 0 ? remaining : 0;
    }

    /**
     * <p>Record why an expiring build had previously been refused expiry.
     *
     * <p>The two reasons the old scan could veto were a first hop with no creation
     * timestamp and a reply id already present in the recently-building map. Both
     * vetoes are gone, so these counts are attribution only: a non-zero value in
     * the next window says which one had been starving the budget.
     *
     * @param cfg the build being evicted
     * @since 0.9.71+
     */
    private void countExpiryVeto(PooledTunnelCreatorConfig cfg) {
        if (cfg.getConfig(0).getCreation() <= 0) {
            _context.statManager().addRateData(STAT_EXPIRE_NO_CREATION, 1);
        }
    }

    /**
     * <p>The concurrency ceiling for one throttle crossing: 20% off the current value,
     * never below 60% of base.
     * <p>Scaling the current value rather than the base is what makes this a ramp. The
     * previous form took 80% of base and clamped with 60% of base, and since 0.8x is
     * always greater than 0.6x the clamp could never bind: the value was pinned at a
     * single shallow step and the documented floor was unreachable. Repeated crossings
     * now walk 96 to 76 to 60 to 57 and stop.
     *
     * @param current current adaptive concurrency ceiling
     * @param base the unthrottled configured ceiling
     * @return the reduced ceiling, never above {@code current}
     * @since 0.9.71+
     */
    static int throttledConcurrency(int current, int base) {
        int next = (int) (current * THROTTLE_FACTOR);
        int floor = (int) (base * THROTTLE_FLOOR_RATIO);
        // min() with current as well as the floor: when current already sits below the
        // floor the floor must not hand back a value above it. The caller only ever
        // lowers the ceiling, so this is unreachable today, but the seam is documented
        // as never exceeding its input and should hold to that on its own.
        return Math.min(current, Math.max(next, floor));
    }

    /**
     * <p>The concurrency ceiling for one restore step: a small step toward base.
     * <p>Stepping by a sixteenth rather than a quarter keeps recovery slower than the
     * 20% the throttle removes, so a transient spike does not put the router back at
     * full concurrency and straight into another throttle crossing. The previous
     * quarter-step reached base from a single 20% cut in one window, which made the
     * throttle and the restore symmetric and the control oscillatory.
     *
     * @param current current adaptive concurrency ceiling
     * @param base the unthrottled configured ceiling
     * @return the increased ceiling, never above {@code base}
     * @since 0.9.71+
     */
    static int restoredConcurrency(int current, int base) {
        int step = Math.max(1, base / THROTTLE_RESTORE_DIVISOR);
        return Math.min(current + step, base);
    }

    /**
     * <p>Put the concurrency ceiling back inside the range the throttle works in:
     * never above the configured base, never below the base's own floor.
     * <p>The throttle step deliberately never raises the ceiling and the restore
     * step only runs on a quiet reply path, so without this clamp the ceiling is
     * a ratchet: whatever the deepest cut reached stays the ceiling for the life
     * of the process, even after the base it was computed from has changed. The
     * floor is the throttle's own stated limit - 60% of base - so a ceiling below
     * it is not a decision the throttle made under the current base, and holding
     * it there costs build capacity that was never deliberately given up.
     *
     * @param current the ceiling in force, 0 or more
     * @param base the configured concurrency ceiling, 1 or more
     * @return the ceiling clamped into {@code [60% of base, base]}
     * @since 0.9.72+
     */
    static int clampConcurrencyCeiling(int current, int base) {
        if (base <= 0) {return current;}
        int floor = (int) (base * THROTTLE_FLOOR_RATIO);
        return Math.min(base, Math.max(current, floor));
    }

    /**
     * <p>The first-hop timeout for the next build, from how often the first hop has
     * been answering in the recent window.
     * <p>A first hop that answers keeps its tunnels, so a high success rate shortens
     * the wait for a reply and a low one lengthens it. The result is always inside
     * {@link #MIN_ADAPTIVE_FIRST_HOP_MS} and {@link #MAX_ADAPTIVE_FIRST_HOP_MS}:
     * the configured base is not, and on a router running
     * {@code i2p.tunnel.build.firstHopTimeout} at 20s the unclamped base is 5s
     * above the ceiling, so a step applied to the field itself hands a dispatch a
     * timeout outside the range the controller is meant to enforce.
     *
     * @param baseFirstHop the configured first-hop timeout, in milliseconds
     * @param firstHopSuccessRate fraction of recent first hops that answered, 0.0-1.0
     * @return the timeout to use, in milliseconds, never outside 8s-15s
     * @since 0.9.72+
     */
    static long nextFirstHopTimeout(long baseFirstHop, double firstHopSuccessRate) {
        long step;
        if (firstHopSuccessRate > 0.85)
            step = -2 * 1000L;
        else if (firstHopSuccessRate > 0.70)
            step = 0;
        else if (firstHopSuccessRate > 0.50)
            step = 2 * 1000L;
        else
            step = 3 * 1000L;
        long timeout = baseFirstHop + step;
        return Math.min(Math.max(timeout, MIN_ADAPTIVE_FIRST_HOP_MS), MAX_ADAPTIVE_FIRST_HOP_MS);
    }

    /**
     * <p>Scale a base build timeout for hop count, system load and the measured RTT.
     * <p>The length and load terms are added to the base, then the measured RTT
     * floor replaces the sum if it is larger, so a peer that cannot answer within
     * its own round trip still gets its chance. The base is already the direction's
     * own budget - see {@link #deadlineFor(boolean)}.
     * <p>There was a fixed +8s here for outbound builds, justified by an outbound
     * reply returning through an IB exploratory tunnel and OB builds timing out at
     * twice the IB rate. Measured over 1,392 answered builds that is the wrong way
     * round: the outbound client 95th percentile was 1.5s against an inbound client
     * 32s, and inbound builds timed out at about twice the outbound rate. Direction
     * is carried by the measured percentile now, so a network that does answer
     * outbound slowly buys a longer outbound budget without a code change.
     *
     * @param baseTimeout  the direction's own budget in milliseconds
     * @param length  tunnel hop count; each hop past the 3-hop baseline adds 5s
     * @param cpuLoad  system load as a percentage; over 80 adds 2s, over 90 adds 3s
     * @param rttFloor  measured RTT floor in milliseconds, overriding the sum when larger
     * @return the adjusted timeout in milliseconds, capped at 45s
     * @since 0.9.71+
     */
    static long computeAdaptiveTimeout(long baseTimeout, int length,
                                       int cpuLoad, long rttFloor) {
        long result = baseTimeout;

        if (length > LENGTH_BASELINE) {
            result += (long) (length - LENGTH_BASELINE) * LENGTH_STEP_MS;
        }

        if (cpuLoad > CPU_LOAD_CRITICAL) {
            result += 3 * 1000L;
        } else if (cpuLoad > CPU_LOAD_HIGH) {
            result += 2 * 1000L;
        }

        if (rttFloor > result) {
            result = rttFloor;
        }

        return Math.min(result, MAX_ADAPTIVE_TIMEOUT_MS);
    }

    /** <p>Interval between emitted build-expiry reports. */
    private static final long BUILD_EXPIRY_LOG_INTERVAL_MS = 60 * 1000L;
    /** <p>Interval between build budget log lines. */
    private static final long BUDGET_EXHAUSTED_LOG_INTERVAL_MS = 60 * 1000L;
    /** <p>When build expiry was last logged. */
    private static final AtomicLong _lastBuildExpiryLog = new AtomicLong();
    /** <p>When budget exhaustion was last logged. */
    private static final AtomicLong _lastBudgetExhaustedLog = new AtomicLong();

    /**
     * <p>Hop was never assigned a peer.
     *
     * @since 0.9.71+
     */
    static final String HOP_NEVER_ASSIGNED = "never assigned";

    /**
     * <p>This router sits at the gateway index it is expected to occupy.
     *
     * @since 0.9.71+
     */
    static final String HOP_SELF_EXPECTED = "this router (expected)";

    /**
     * <p>This router sits at a hop index other than the gateway slot - never legitimate.
     *
     * @since 0.9.71+
     */
    static final String HOP_SELF_UNEXPECTED = "this router (UNEXPECTED)";

    /**
     * <p>The peer is on record as unreachable: selection admitted a peer we had already
     * written off, so the eligibility filter failed to fire.
     *
     * @since 0.9.71+
     */
    static final String HOP_UNREACHABLE = "unreachable";

    /**
     * <p>The peer holds an established connection but did not answer the build request.
     * <p>This is the signature that recency and reachability filtering cannot address: the
     * peer accepts the connection and then ignores build requests, so it looks healthy to
     * every filter that exists and still consumes a share of the timeout budget.
     *
     * @since 0.9.71+
     */
    static final String HOP_ESTABLISHED_SILENT = "established, silent";

    /**
     * <p>The peer never finished a handshake, so it never had a session to answer over.
     *
     * @since 0.9.71+
     */
    static final String HOP_HANDSHAKE_UNFINISHED = "handshake unfinished";

    /**
     * <p>The peer is reachable and has been heard from; nothing distinguishes it.
     *
     * @since 0.9.71+
     */
    static final String HOP_REACHABLE = "reachable";

    /**
     * <p>No build request was ever sent to this hop, so our own transport state to it
     * says nothing about why the build went unanswered.
     * <p>Only one hop of a build is contacted - the gateway for an inbound tunnel,
     * our next hop for an outbound one, per
     * {@link BuildRequestor#getBuildRequestPeer(PooledTunnelCreatorConfig)}. The
     * others may never have received the request, and we hold no session to most of
     * them by design, so classifying a middle hop by {@code isEstablished()} reads a
     * hop we never asked as though it had ignored us. Measured live on 2026-12-03:
     * 2034 "established, silent" and 902 "reachable" attributions landed on Hop2, a
     * position that is never contacted at all.
     *
     * @since 0.9.72+
     */
    static final String HOP_NOT_CONTACTED = "not contacted";

    /**
     * <p>Reduce one hop of an expired build to a single classification token.
     * <p>Order matters: an unreachable peer is reported as such even if a connection
     * flag is also set, because "we already know this peer is dead" is the more
     * actionable fact and the one that indicts selection rather than the peer. A hop
     * we never sent the request to is then reported as such, ahead of the connection
     * states, because those describe our transport to it and not its behaviour in
     * this build.
     *
     * @param assigned whether a peer was assigned to this hop
     * @param isUs whether the assigned peer is this router
     * @param isGateway whether this hop is the one where we are the gateway
     * @param contacted whether the build request was dispatched to this hop
     * @param unreachable whether the peer is on record as unreachable
     * @param established whether the peer holds an established connection
     * @param connecting whether the peer is still handshaking
     * @return one of the {@code HOP_*} constants, never null
     * @since 0.9.71+
     */
    static String classifyExpiredHop(boolean assigned, boolean isUs, boolean isGateway,
                                     boolean contacted, boolean unreachable,
                                     boolean established, boolean connecting) {
        if (!assigned) { return HOP_NEVER_ASSIGNED; }
        if (isUs) { return isGateway ? HOP_SELF_EXPECTED : HOP_SELF_UNEXPECTED; }
        if (unreachable) { return HOP_UNREACHABLE; }
        if (!contacted) { return HOP_NOT_CONTACTED; }
        if (established) { return HOP_ESTABLISHED_SILENT; }
        if (connecting) { return HOP_HANDSHAKE_UNFINISHED; }
        return HOP_REACHABLE;
    }

    /**
     * <p>Whether a classification describes a hop whose state explains, or at least indicts,
     * the expiry - as opposed to a hop that was simply the gateway slot or an ordinary peer.
     *
     * @param classification a token returned by {@link #classifyExpiredHop}
     * @return true when the classification is actionable for diagnosis
     * @since 0.9.71+
     */
    static boolean isActionableHop(String classification) {
        return HOP_UNREACHABLE.equals(classification)
            || HOP_ESTABLISHED_SILENT.equals(classification)
            || HOP_HANDSHAKE_UNFINISHED.equals(classification)
            || HOP_NEVER_ASSIGNED.equals(classification)
            || HOP_SELF_UNEXPECTED.equals(classification);
    }

    /**
     * <p>Rate-limit the per-expiry report.
     * <p>Expired builds arrive at roughly twenty a minute on a degraded router, which is far
     * too often to read individually but not often enough to summarise losslessly. One
     * representative report a minute is enough to identify which pattern dominates;
     * the {@code tunnel.buildTimeout} stat counts every expiry.
     *
     * @param now current time in milliseconds
     * @return true when this expiry should be reported
     * @since 0.9.71+
     */
    private boolean shouldLogBuildExpiry(long now) {
        long last = _lastBuildExpiryLog.get();
        if (now - last < BUILD_EXPIRY_LOG_INTERVAL_MS) {
            return false;
        }
        _lastBuildExpiryLog.set(now);
        return true;
    }

    /**
     * <p>Rate-limit the exhausted-budget report.
     *
     * <p>The condition holds on every pass while the building map is full, so an
     * unthrottled line would emit one every dispatch tick. The state is sticky
     * enough that once a minute is more than enough to notice it, and the pass
     * itself already logs the map size and oldest build age for context.
     *
     * @param now current time in milliseconds
     * @return true when the exhausted budget should be reported
     * @since 0.9.71+
     */
    private boolean shouldLogBudgetExhausted(long now) {
        long last = _lastBudgetExhaustedLog.get();
        if (now - last < BUDGET_EXHAUSTED_LOG_INTERVAL_MS) {
            return false;
        }
        _lastBudgetExhaustedLog.set(now);
        return true;
    }

    /**
     * <p>How many in-flight builds belong to a pool that dispatched a pre-emergency
     * burst recently. Those builds are governed by the pool's own
     * {@code MAX_INPROGRESS_PER_POOL_DIR} cap, so the global budget must not charge
     * itself for them.
     *
     * @return the number of exempt builds, never negative
     * @since 0.9.71+
     */
    private int countPreEmergencyExempt() {
        int exempt = 0;
        long now = _context.clock().now();
        for (PooledTunnelCreatorConfig cfg : _currentlyBuildingMap.values()) {
            TunnelPool pool = cfg.getTunnelPool();
            if (pool != null && pool.isPreEmergencyExempt(now)) {
                exempt++;
            }
        }
        return exempt;
    }

    /**
     * <p>Report a dispatch budget that nothing may start against, or note at DEBUG
     * that builds are simply waiting on in-flight work.
     *
     * <p>Two quite different situations produce a zero budget. In-flight above what
     * the per-pool caps legitimately allow is abnormal and worth a warning. In-flight
     * within the caps is correct pacing — the pools self-limit — so it is logged at
     * DEBUG, because a WARN there reads as a fault while describing intended
     * behaviour.
     *
     * @param allowed the budget after the in-flight reduction
     * @param concurrent builds still in the map
     * @param exemptInFlight builds governed by a pool's own cap
     * @param maxKBps the outbound bandwidth the budget was derived from
     * @since 0.9.71+
     */
    private void reportExhaustedBudget(int allowed, int concurrent, int exemptInFlight,
                                       int maxKBps) {
        if (allowed > 0 || concurrent <= 0) { return; }
        int legitimate = exemptInFlight + buildDemandFloor();
        if (concurrent <= legitimate) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Waiting on in-flight builds. In flight: " + concurrent +
                           "; exempt: " + exemptInFlight);
            }
            return;
        }
        if (!shouldLogBudgetExhausted(_context.clock().now())) { return; }
        if (_log.shouldWarn())
            _log.warn("Outbound-bandwidth build budget exhausted -> No build may start" +
                      "\n* In flight: " + concurrent + " * outbound: " + maxKBps + " KBps" +
                      " * per-pool ceiling: " + legitimate);
    }

    /**
     * <p>The smallest global dispatch budget that cannot starve the per-pool caps.
     *
     * <p>The bandwidth formula below starts from outbound KB/s and deliberately
     * allows only ~10 concurrent builds, which was tuned to stop flooding peers. It
     * can also land below what two pools in pre-emergency may each legitimately hold
     * ({@code MAX_INPROGRESS_PER_POOL_DIR} per direction), which is what starved them:
     * three events were recorded at 31-34 in flight against a budget of 18. Since the
     * per-pool cap is already the fine-grained governor, the global budget never
     * needs to sit below it.
     *
     * @return the minimum global dispatch budget in builds
     * @since 0.9.71+
     */
    private int buildDemandFloor() {
        return TunnelPool.MAX_INPROGRESS_PER_POOL_DIR * SIMULTANEOUS_COLLAPSED_POOLS;
    }
    /**
     * <p>Build timeouts are the largest unexplained loss on this router,
     * roughly twice the rejection rate. This WARN reporter is throttled and
     * carries only the identifying facts: tunnel, length, gateway role,
     * request ID. Full per-hop attribution is available at DEBUG via
     * {@link #logExpiredPeers}.
     *
     * @param cfg the expired build's config
     * @since 0.9.71+
     */
    private void logExpiredBuildWarn(TunnelCreatorConfig cfg) {
        int length = cfg.getLength();
        if (_log.shouldWarn())
            _log.warn(expiredBuildRow(cfg.isInbound(), cfg.getDestinationNickname(), length,
                                      gatewayRole(cfg, length), contactedHop(cfg),
                                      requestMsgIdSegment(cfg)));
    }

    /**
     * <p>Characters of pool nickname the expiry row's first line has room for: the column an
     * emitted message has, less the longest head that line can open with.
     * <p>The head is one indivisible run - finding, arrow and pool label - so the packer can
     * move the segments off it but cannot shorten it. Naming the budget here is what lets a
     * test pin the row at the longest nickname rather than at a convenient one.
     */
    static final int POOL_NAME_LIMIT = 100 - "Outbound build expired unanswered -> Pool: ".length();

    /**
     * <p>Marker on a pool nickname cut to {@link #POOL_NAME_LIMIT}. It is counted inside
     * that budget, not added to it, so a cut name is no wider than a name that fits.
     */
    private static final String TRUNCATION = "...";

    /**
     * <p>The WARN row for a build that got no reply, laid out by the shared packer.
     * <p>The row was joined by hand, and the one part of it the operator chose is the
     * longest: a pool nickname is free text. "Inbound build expired unanswered -&gt; Pool:
     * I2P INTERNAL PROXY 6 * Tunnel length: 4 hops * Gateway: The remote peer" ran 113
     * columns on 73 rows of one 78-minute window, before the asked peer was even reached.
     * Hand-joining assumes the parts are short; the packer breaks between segments and never
     * inside a value, so the row keeps its shape at any nickname.
     *
     * @param inbound true for a build of one of our own inbound tunnels
     * @param nickname the pool's nickname, null for an exploratory build
     * @param length the configured tunnel length including this router, 0 or less when
     *               unknown
     * @param gateway who had to relay the request, from {@link #gatewayRole}
     * @param asked the peer the request was dispatched to, null when there was none
     * @param msgIdSegment the request's I2NP message ID segment, null when unset
     * @return the row, every line inside the log page
     * @since 0.9.72+
     */
    static String expiredBuildRow(boolean inbound, String nickname, int length,
                                  String gateway, Hash asked, String msgIdSegment) {
        return Log.packRow((inbound ? "Inbound" : "Outbound") +
                           " build expired unanswered -> " + poolSegment(nickname),
                           hopSegment(length),
                           "Gateway: " + gateway,
                           askedPeerSegment(asked),
                           msgIdSegment);
    }

    /**
     * <p>Which pool the expired build belonged to, as a labelled segment.
     * <p>The pool used to sit unlabelled on the far side of the arrow - "Inbound build
     * expired unanswered -&gt; ZzzOT" - so the arrow pointed at a name instead of at what
     * happened, and the reader had to guess that the name was a pool rather than the peer
     * that failed to answer. An exploratory build has no nickname: it is named for what it
     * is, not left blank.
     * <p>The nickname is cut to {@link #POOL_NAME_LIMIT} because it rides the head's line
     * and the head cannot be broken: the longest one in a live ring was 77 characters of
     * free text the operator chose, which put the row's first line at 121 columns and left
     * the tunnel length, the gateway and the peer we asked off the page.
     *
     * @param nickname the pool's nickname, null for an exploratory build
     * @return the {@code "Pool: x"} segment, never null
     * @since 0.9.72+
     */
    static String poolSegment(String nickname) {
        if (nickname == null) {
            return "Pool: Exploratory";
        }
        if (nickname.length() <= POOL_NAME_LIMIT) {
            return "Pool: " + nickname;
        }
        return "Pool: " + nickname.substring(0, POOL_NAME_LIMIT - TRUNCATION.length()) + TRUNCATION;
    }

    /**
     * <p>The tunnel's length, as a labelled segment, singular or plural.
     * <p>The bare " * 4 hops" beside the arrow read as the number of remote hops the
     * request had to cross. It is the configured tunnel length, and that length includes
     * our own hop: {@link ClientPeerSelector#finalizeSelection} picks the peers and then
     * inserts this router into the list, and the shortfall guard compares that whole list -
     * self included - against the requested length. Labelling it says which of the two the
     * number is.
     *
     * @param length the configured tunnel length including this router, 0 or less when
     *               unknown
     * @return the bare segment, with no leading separator, never null
     * @since 0.9.72+
     */
    static String hopSegment(int length) {
        if (length <= 0) {return "Tunnel length: unknown";}
        return "Tunnel length: " + length + (length == 1 ? " hop" : " hops");
    }

    /**
     * <p>The peer a build request was dispatched to, or null when the config names no
     * contacted hop.
     *
     * @param cfg the expired build's config
     * @return the peer that had to answer, or null
     * @since 0.9.72+
     */
    private Hash contactedHop(TunnelCreatorConfig cfg) {
        Hash asked = BuildRequestor.getBuildRequestPeer(cfg);
        // Never our own hash: it is a permanent identifier and the log is readable
        // by anyone with console access. It can only be asked for a malformed
        // config, where naming the peer would be wrong anyway.
        return asked != null && asked.equals(_context.routerHash()) ? null : asked;
    }

    /**
     * <p>The peer that was asked, as a labelled segment.
     * <p>Every other fact on the expiry report describes the build; this one names
     * the router that took the request and never answered it, which is the fact a
     * reader needs in order to do anything about it. It was available only on the
     * {@code Sending build request} line, at INFO, and the ring keeps INFO for
     * minutes - a build expires 15s after that send, so the two lines never meet in
     * a log anyone can read. It used to force its own continuation line because the
     * first was assumed to be full; the packer now decides where the break falls, so
     * a short pool name keeps the peer on the head's line and a long one does not
     * push it off the page.
     * <p>
     * Pure decision: no context access, safe for unit tests.
     *
     * @param asked the peer that had to answer, or null when there was none
     * @return the bare segment, with no leading separator, or an empty string when
     *         there is no peer to name
     * @since 0.9.72+
     */
    static String askedPeerSegment(Hash asked) {
        if (asked == null) {return "";}
        return "Asked: [" + asked.toShortBase64() + ']';
    }

    /**
     * <p>Who the gateway of an expired build is, in words.
     * <p>The hop index this replaces was always derivable from the direction and
     * the length printed beside it - {@code 0} for outbound, {@code length - 1}
     * for inbound - so it carried no fact, and for an outbound tunnel it named
     * our own hop, since we are the gateway of our own client tunnels. Naming
     * the role instead says who had to relay the request, and keeps our own
     * position out of the log.
     *
     * @param cfg the expired build's config
     * @param length the tunnel length, 0 or less when unknown
     * @return a capitalized value for a {@code Gateway: } segment, never null
     * @since 0.9.72+
     */
    static String gatewayRole(TunnelCreatorConfig cfg, int length) {
        if (length <= 0) {return "Unknown";}
        return cfg.isInbound() ? "The remote peer" : "Us";
    }

    /**
     * <p>The build request's I2NP message ID, as a labelled segment, or null when there
     * is no ID to name.
     * <p>This is the join key to the {@code (MsgID ...)} emitted by
     * {@code BuildRequestor} on send. With it, an expiring build can be traced
     * to a specific send and the "hop never answered" and "reply lost" cases
     * become separable; without it both look identical as {@code established,
     * silent}. Omitted entirely when unset rather than printed as 0, so a zero
     * is never mistaken for a real message ID.
     *
     * @param cfg the expired build's config
     * @return the bare segment, with no leading separator, or null when the ID is unset
     * @since 0.9.71+
     */
    static String requestMsgIdSegment(TunnelCreatorConfig cfg) {
        if (!(cfg instanceof PooledTunnelCreatorConfig)) {return null;}
        long msgId = ((PooledTunnelCreatorConfig)cfg).getLastRequestMsgId();
        // Labelled "Request MsgID", not replyId: replyId is already this class's
        // duplicate-detection key (set in buildTunnel(), read by
        // wasRecentlyBuilding()), a different value from the I2NP message ID.
        // Reusing that token for a second ID would make the two ambiguous in
        // the same log stream.
        return msgId != 0 ? "Request MsgID: " + msgId : null;
    }

    /**
     * <p>Record which hop position failed to answer, for every expired build.
     * <p>Counts one rate stat per (position, classification) pair, skipping
     * ourselves, the hops that were never sent the request, and the states that are
     * expected rather than failures, so the resulting distribution answers "where do
     * builds die?" without relying on the rate-limited log reporter. The contacted
     * hop is the only position whose transport state we can observe meaningfully:
     * for an inbound tunnel that is Hop0, the remote gateway, and for an outbound one
     * Hop1, our next hop - so both positions are registered.
     *
     * @param cfg the expired build's config
     * @since 0.9.71+
     */
    private void noteExpiredHopAttribution(TunnelCreatorConfig cfg) {
        int length = cfg.getLength();
        Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        for (int hop = 0; hop < length; hop++) {
            String classification = classifyHopAt(cfg, hop);
            if (!BuildHopAttribution.isPeerFailure(hop, classification)) {continue;}
            _context.statManager().addRateData(
                BuildHopAttribution.statName(hop, classification), 1);
            if (countsTowardSilentHopTally(contacted != null && contacted.equals(cfg.getPeer(hop)),
                                           classification)) {
                creditSilentHopPeer(contacted);
            }
        }
    }

    /**
     * <p>Pure decision: does this expired hop credit the peer it was dispatched to in
     * the silence tally?
     * <p>Only the contacted hop is credited: no other hop may have seen the request,
     * and only the classification {@link #HOP_ESTABLISHED_SILENT established, silent}
     * is the ambiguous, dominant class the tally exists to characterise - the other
     * classifications already carry their own consequence.
     *
     * @param contactedHop true when this hop is the one the request was sent to
     * @param classification the hop's classification from {@link #classifyExpiredHop}
     * @return true to credit the peer
     * @since 0.9.72+
     */
    static boolean countsTowardSilentHopTally(boolean contactedHop, String classification) {
        return contactedHop && BuildHopAttribution.isEstablishedSilent(classification);
    }

    /**
     * <p>Credit one "open session, no answer" expiry to the peer it was sent to, and
     * write the tally row once enough credits have accumulated.
     *
     * @param peer the contacted hop, non-null and not us
     * @since 0.9.72+
     */
    private void creditSilentHopPeer(Hash peer) {
        _silentHopPeers.computeIfAbsent(peer, k -> new AtomicInteger()).incrementAndGet();
        if (_silentHopCredits.incrementAndGet() < SILENT_HOP_TALLY) {return;}
        Map<Hash, Integer> snapshot = new HashMap<Hash, Integer>(_silentHopPeers.size());
        for (Map.Entry<Hash, AtomicInteger> e : _silentHopPeers.entrySet()) {
            snapshot.put(e.getKey(), Integer.valueOf(e.getValue().get()));
        }
        // Cleared before the row is written: the credits are a window, and a row
        // that takes the log lock must not hold the window open behind it.
        _silentHopPeers.clear();
        _silentHopCredits.set(0);
        if (_log.shouldInfo()) {
            _log.info(silentHopTallyLine(snapshot));
        }
    }

    /**
     * <p>Pure decision: the tally row for one window of "open session, no answer"
     * expiries - the total, how many peers it spread across, and the peers that
     * absorbed the most of it.
     * <p>Named rather than merely counted because the total alone cannot answer the
     * only question that matters: a failure spread over a thousand peers is the
     * fabric, and a failure concentrated on five is a selection problem we can act
     * on. Ordered by credits, ties broken by hash so the row is deterministic.
     *
     * @param credits peer to credits, non-null, may be empty
     * @return the row, with the named peers on continuation lines when needed
     * @since 0.9.72+
     */
    static String silentHopTallyLine(Map<Hash, Integer> credits) {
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
        buf.append("Builds expired with an open session and no answer -> ")
           .append(total).append(" credits across ").append(entries.size()).append(" peers");
        // Length of the line being built, not of the whole entry, so the peers pack
        // onto one continuation line rather than spending a line each.
        int lineLen = buf.length();
        int named = Math.min(SILENT_HOP_TOP_PEERS, entries.size());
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
        return buf.toString();
    }

    /**
     * <p>Classify one hop of an expired build, from that hop's current transport
     * state.  Shared by the per-hop stat in {@link
     * #noteExpiredHopAttribution(TunnelCreatorConfig)} and by the ghost-charge
     * decision in {@link #shouldChargeGhostMark(PooledTunnelCreatorConfig, Hash)}
     * so the two can never disagree about which builds are attributable.
     *
     * @param cfg the expired build config
     * @param hop zero-based hop position
     * @return one of the {@code HOP_*} constants, never null
     * @since 0.9.71+
     */
    private String classifyHopAt(TunnelCreatorConfig cfg, int hop) {
        CommSystemFacade commSystem = _context.commSystem();
        Hash us = _context.routerHash();
        Hash peer = cfg.getPeer(hop);
        boolean assigned = (peer != null);
        boolean isUs = assigned && us != null && us.equals(peer);
        boolean remote = assigned && !isUs;
        // The one hop the request was actually sent to. Every other hop may never
        // have seen the request, and we hold no session to most of them by design.
        Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        return classifyExpiredHop(assigned, isUs, hop == gatewayHopIndex(cfg, cfg.getLength()),
            remote && contacted != null && contacted.equals(peer),
            remote && commSystem.wasUnreachable(peer),
            remote && commSystem.isEstablished(peer),
            remote && commSystem.isConnecting(peer));
    }

    /**
     * <p>Pure formatting: the first line of the per-hop expiry report, naming the
     * build that died.
     * <p>The pool is named in prose, not in brackets. Brackets in a log line are
     * reserved for a truncated hash - the console linkifier parses
     * <code>[6 chars]</code> as a router and <code>[8 chars]</code> as a lease set -
     * so <code>[skank.i2p]</code> and <code>[I2PSnark - Pool 2]</code> rendered as
     * dead links, and a pool name is not an addressable object anyway. The hop count
     * becomes a <code> * </code> segment beside the request ID rather than prose
     * glued to the name.
     *
     * @param inbound true for a build of one of our own inbound tunnels
     * @param destination the pool's nickname, null for an exploratory build
     * @param length hops in the expired tunnel, &gt;= 1
     * @return the header line, with no trailing separator
     * @since 0.9.72+
     */
    static String expiredBuildHeader(boolean inbound, String destination, int length) {
        StringBuilder buf = new StringBuilder(96);
        buf.append("Build expired unanswered: ");
        buf.append(inbound ? "inbound" : "outbound");
        buf.append(destination != null ? " pool " + destination : " exploratory");
        buf.append(" * Hops: ").append(length);
        return buf.toString();
    }

    /**
     * <p>Emit the detailed per-hop expiry report at DEBUG level.
     *
     * @param cfg the expired build's config
     * @since 0.9.71+
     */
    private void logExpiredPeers(TunnelCreatorConfig cfg) {
        CommSystemFacade commSystem = _context.commSystem();
        long now = _context.clock().now();
        int length = cfg.getLength();
        Hash us = _context.routerHash();
        int gatewayHop = gatewayHopIndex(cfg, length);
        // The one hop the request was actually sent to, resolved once for the dump.
        Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        String destination = cfg.getDestinationNickname();
        StringBuilder buf = new StringBuilder(192);
        buf.append(expiredBuildHeader(cfg.isInbound(), destination, length));
        String msgId = requestMsgIdSegment(cfg);
        if (msgId != null) {buf.append(" * ").append(msgId);}
        for (int hop = 0; hop < length; hop++) {
            Hash peer = cfg.getPeer(hop);
            buf.append("\n* Hop ").append(hop);
            if (hop == gatewayHop) {
                buf.append(" (gateway)");
            }
            buf.append(' ');
            if (peer == null) {
                buf.append("was never assigned");
                continue;
            }
            if (us != null && us.equals(peer)) {
                // We are meant to be the gateway of our own tunnel. Say so
                // plainly rather than describing ourselves as a silent,
                // never-heard-from peer, which is a true statement about the
                // wrong thing and reads as a fault.
                buf.append(hop == gatewayHop ? "this router (expected)" : "this router (UNEXPECTED)");
                continue;
            }
            PeerProfile profile = _context.profileOrganizer().getProfileNonblocking(peer);
            long lastHeardFrom = (profile != null) ? profile.getLastHeardFrom() : 0;
            buf.append('[').append(peer.toShortBase64()).append(']');
            // Only one hop of a build ever receives the request. Without saying
            // which one, the connection flags below read as that hop ignoring us,
            // and the middle hops of every expired build look like silent peers.
            buf.append(", asked: ").append(contacted != null && contacted.equals(peer));
            buf.append(", unreachable: ").append(commSystem.wasUnreachable(peer));
            buf.append(", established: ").append(commSystem.isEstablished(peer));
            buf.append(", connecting: ").append(commSystem.isConnecting(peer));
            buf.append(", last heard from ");
            if (lastHeardFrom > 0) {
                buf.append(describeAge(now - lastHeardFrom)).append(" ago");
            } else {
                buf.append("never");
            }
        }
        if (_log.shouldDebug())
            _log.debug(buf.toString());
    }

    /**
     * <p>Config index at which the local router sits as this tunnel's gateway.
     * <p>{@code TunnelPool.createConfig} reverses the selected peer list into
     * the config, so config index 0 is the last selected peer.
     * {@code ClientPeerSelector.finalizeSelection} inserts the local router at
     * the front for inbound tunnels and at the end for outbound, which puts
     * us at the highest config index inbound and at index 0 outbound.
     * {@code ExploratoryPeerSelector} never selects us at all, so for an
     * exploratory build no index is ours; the returned index is still used
     * only for labelling and any match is reported as unexpected.
     *
     * @param cfg the build's config
     * @param length the hop count
     * @return the config index expected to hold the local router
     * @since 0.9.71+
     */
    private static int gatewayHopIndex(TunnelCreatorConfig cfg, int length) {
        if (length <= 0) {return -1;}
        return cfg.isInbound() ? length - 1 : 0;
    }

    /**
     * <p>Human-readable elapsed time for diagnostic log output.
     *
     * @param ms elapsed milliseconds, truncated to whole seconds or minutes
     * @return a compact duration such as "412s", "8m" or "2h"
     * @since 0.9.71+
     */
    private static String describeAge(long ms) {
        if (ms < 60 * 1000L) {return (ms / 1000L) + "s";}
        if (ms < 60 * 60 * 1000L) {return (ms / (60 * 1000L)) + "m";}
        return (ms / (60 * 60 * 1000L)) + "h";
    }

    /**
     * <p>Feedforward timeout floor derived from the network's recent baseline RTT
     * ({@code udp.sendConfirmTime}, the time to send a message and receive its ACK).
     * Returns a timeout floor of recent RTT plus a fixed margin, so a latency spike
     * on the local transport raises the build budget before the build statistics
     * have any samples to show it.
     * <p>The margin is 3s, not the 10s it was. This is a single-hop send-to-ACK
     * average - 67ms here - and a 10s margin on top of it made the floor a constant
     * 10s rather than a measurement, sitting above the budget the builds themselves
     * justified and hiding them. The successful-build percentile in
     * {@link #calculateAdaptiveTimeoutFromSuccess()} is the measurement of what a
     * build costs, three hops and a reply path included; this stays as the
     * feedforward for the window in which that has nothing to measure yet.
     *
     * @return timeout floor in ms, or 0 when nothing has been measured
     * @since 0.9.70+
     */
    private long getRttTimeoutFloor() {
        long margin = 3 * 1000L;
        RateStat rtt = _context.statManager().getRate("udp.sendConfirmTime");
        if (rtt != null) {
            Rate r = rtt.getRate(60*1000L);
            if (r != null && r.getLastEventCount() > 0) {
                // Use the average RTT as a conservative baseline (the p95 is not
                // directly exposed; the average already captures sustained spikes).
                long baseline = (long) r.getAverageValue();
                if (baseline > 0) {
                    return baseline + margin;
                }
            }
        }
        return 0;
    }

    /**
     * <p>Determines allowed number of concurrent tunnel builds based on system status,
     * bandwidth limits, build times, system resources, and current tunnel build activity.
     * Also handles expiration and cleanup of old build requests.
     *
     * @return allowed number of concurrent tunnel builds
     */
    private int allowed() {
        final CommSystemFacade csf = _context.commSystem();
        if (csf.getStatus() == Status.DISCONNECTED) {
            if (_log.shouldInfo()) {
                _log.info("Builds not allowed -> DISCONNECTED status, building: " + _currentlyBuildingMap.size());
            }
            return 0;
        }
        if (csf.isDummy() && csf.countActivePeers() <= 0) {
            if (_log.shouldInfo()) {
                _log.info("Builds not allowed -> Dummy status with 0 active peers, building: " + _currentlyBuildingMap.size());
            }
            return 0;
        }

        // Cache repeated system version calls and constants
        final boolean isSlow = SystemVersion.isSlow();
        final long now = _context.clock().now();

        final int maxKBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond();
        // Conservative build concurrency: builds are bandwidth-intensive and
        // each build sends through 2-3 hops.  Old formula (maxKBps / 2) allowed
        // 41 concurrent builds for 83KBps — overwhelming peers and causing 33%
        // build expires.  New formula limits to ~10 concurrent builds, forcing
        // higher quality per build instead of flooding the network.
        int allowed = Math.max(maxKBps / 8, 6);

        final RateStat rs = _context.statManager().getRate("tunnel.buildRequestTime");
        double avg = -1;
        if (rs != null) {
            Rate r = rs.getRate(RateConstants.ONE_MINUTE);
            if (r != null) {
                avg = r.getAverageValue();
            } else if (rs.getLifetimeAverageValue() > 0) {
                avg = rs.getLifetimeAverageValue();
            }
        }

        // The pass ceiling rather than the adaptive one - it carries this pass's
        // urgency lift, recomputed just before allowed() runs.
        int maxConcurrentBuilds = getUrgentMaxConcurrentBuilds();
        // Use base (unthrottled) max for the throughput calculation so the
        // adaptive throttle doesn't compound with the bandwidth constraint.
        // Without this, throttling adaptiveMax from 32→25 also reduces
        // throughput, creating AND-stacking: bandwidth(10) AND adaptive(25).
        int baseMax = getMaxConcurrentBuilds();

        if (avg > 0) {
            int throttleFactor = isSlow ? 100 : 160;
            int throughput = (int)(throttleFactor * baseMax / avg);
            // Don't let throughput boost override the conservative base by more than 2x
            if (throughput > allowed * 2) {
                throughput = allowed * 2;
            }
            if (throughput > allowed) {
                allowed = throughput; // Modest boost when builds are fast
            } else if (throughput < allowed) {
                allowed = throughput; // Throttle when builds are slow
            }
        }

        // Cap: never exceed maxConcurrentBuilds
        if (allowed > maxConcurrentBuilds) {
            allowed = maxConcurrentBuilds;
        }

        // Allow override through property
        allowed = _context.getProperty("router.tunnelConcurrentBuilds", allowed);

        // Constants for expiration calculations
        final long TEN_MINUTES_MS = 10 * 60 * 1000L;
        final long expireRecentlyBefore = now + TEN_MINUTES_MS - BuildRequestor.getRequestTimeout(_context) + getGracePeriod(_context);

        // Expire really old build requests from recentlyBuilding map
        for (Iterator<PooledTunnelCreatorConfig> iter = _recentlyBuildingMap.values().iterator(); iter.hasNext(); ) {
            PooledTunnelCreatorConfig cfg = iter.next();
            if (cfg.getExpiration() <= expireRecentlyBefore) {
                iter.remove();
            }
        }

        List<PooledTunnelCreatorConfig> expired = null;
        Map<Long, Long> expiredTimeouts = null;

        /* Expire old build requests from currentlyBuilding map, move them to recentlyBuilding
         NOTE: cfg.getExpiration() includes TUNNEL stagger (0-300s), so comparing against it
         directly would make timeouts take 20-320s.
         Use creation time + adaptiveTimeout for consistent timeout regardless of stagger.

         Every entry that passes isBuildExpired() is evicted. Expiry used to be
         conditional on two vetoes that could refuse it forever: a config whose
         first hop had no creation timestamp, and a reply id already present in
         _recentlyBuildingMap. A build held past its deadline subtracts from the
         dispatch budget on every pass, so the vetoes walked the budget to zero
         and starved every pool. Neither reason can refuse the eviction now; both
         are counted so a later window can say which one was firing. What the
         eviction does have to survive is the race with the reply thread: the
         entry is claimed, not assumed, so a build whose reply arrived while this
         iterator was in flight is not also charged a timeout.
         */
        // Invariant across the scan below: only length and direction vary per config
        final int cpuLoad = SystemVersion.getCPULoadAvg();
        final long rttFloor = getRttTimeoutFloor();
        for (Iterator<PooledTunnelCreatorConfig> iter = _currentlyBuildingMap.values().iterator(); iter.hasNext(); ) {
            PooledTunnelCreatorConfig cfg = iter.next();
            long adaptiveTimeout = calculateAdaptiveTimeout(cfg, cpuLoad, rttFloor);
            if (!isBuildExpired(cfg.getConfig(0).getCreation(), now, adaptiveTimeout)) {
                continue;
            }
            countExpiryVeto(cfg);
            Long key = Long.valueOf(cfg.getReplyMessageId());
            if (!claimExpiredBuild(key, cfg)) {
                // The reply thread took this exact build out of the building map
                // between this iterator reading it and the claim above: it joined,
                // so it is not a timeout and it must not be put back.
                continue;
            }
            if (expired == null) {
                expired = new ArrayList<>();
            }
            if (expiredTimeouts == null) {
                expiredTimeouts = new HashMap<>(8);
            }
            expired.add(cfg);
            // Remember the timeout actually used: with the load and RTT floor
            // hoisted, calculateAdaptiveTimeout() varies per config only by
            // length and outbound direction.
            expiredTimeouts.put(key, adaptiveTimeout);
        }

        // DIAGNOSTIC: report what allowed() found in the building map.
        // Counted after the expiry scan so `concurrent` is the number still holding
        // a slot; snapshotting it before subtracted the entries being evicted here.
        int concurrent = _currentlyBuildingMap.size();
        if (_log.shouldInfo() && concurrent > 0) {
            // Report against the same `now` the expiry scan above used. Reading the
            // clock a second time here made a build sitting exactly on its deadline
            // read as overdue while the scan had correctly kept it: one such pass was
            // logged in 3290, and that was the probe disagreeing with itself rather
            // than the router retaining a build.
            int expiredCount = expired != null ? expired.size() : 0;
            // Reported against the deadline the expiry scan applied to this build,
            // not the base timeout, so `overdue` means exactly "past its own deadline
            // and still in the map" - the invariant that used to be unmeasurable
            // because the base understates the per-config deadline.
            PooledTunnelCreatorConfig oldest = getOldestBuildingConfiguration();
            long oldestAge = 0, oldestDeadline = 0;
            boolean overdue = false;
            if (oldest != null) {
                oldestAge = now - oldest.getConfig(0).getCreation();
                oldestDeadline = calculateAdaptiveTimeout(oldest, cpuLoad, rttFloor);
                overdue = oldestDeadline > 0 && oldestAge >= oldestDeadline;
            }
            // One row a minute, not one per pass: this is a snapshot of the
            // map, not an event, and with builds in flight it fired every two
            // seconds - 2,213 rows in 75 minutes. An overdue build is the one
            // snapshot a reader needs, so it collapses on its own key and can
            // never be swallowed by the routine ones.
            _log.infoThrottled(buildMapThrottleKey(overdue),
                               "Building map -> Active: " + concurrent + " * Expired: " + expiredCount +
                               " * Oldest age: " + oldestAge + "ms * Oldest deadline: " + oldestDeadline + "ms" +
                               "\n* Reply budget: " + _adaptiveDeadlineInbound + "ms inbound * " +
                               _adaptiveDeadlineOutbound + "ms outbound" + " * Overdue: " + overdue);
        }
        // In-flight builds belonging to a pool that dispatched a pre-emergency burst
        // are governed by that pool's own cap, not by this global budget, so they are
        // not subtracted here. Without this the bandwidth-derived budget — deliberately
        // low to avoid flooding peers — charged the router for the work of a pool it
        // does not know is in distress, and starved it at 31-34 in flight.
        int exemptInFlight = countPreEmergencyExempt();
        allowed = applyConcurrentReduction(allowed, concurrent - exemptInFlight);
        reportExhaustedBudget(allowed, concurrent, exemptInFlight, maxKBps);

        if (expired != null) {
            for (PooledTunnelCreatorConfig cfg : expired) {
                handleExpiredBuild(cfg, expiredTimeouts);
            }
        }

        _context.statManager().addRateData("tunnel.concurrentBuilds", concurrent);

        return allowed;
    }

    /**
     * <p>The oldest build in the building map, by the creation time of its first hop.
     * Used for diagnostic logging only.
     *
     * <p>Returns the config rather than its creation time so callers can apply
     * that build's own deadline to it. Reporting the shared base timeout beside
     * an age is misleading: the expiry scan decides per config, adding tunnel
     * length, outbound direction, CPU load and the RTT floor, so the deadline
     * in force for the oldest build is routinely well above the base.
     *
     * @return the oldest config, or null when the map is empty
     * @since 0.9.71+
     */
    private PooledTunnelCreatorConfig getOldestBuildingConfiguration() {
        PooledTunnelCreatorConfig oldestCfg = null;
        long oldest = Long.MAX_VALUE;
        for (PooledTunnelCreatorConfig cfg : _currentlyBuildingMap.values()) {
            long c = cfg.getConfig(0).getCreation();
            if (c > 0 && c < oldest) {
                oldest = c;
                oldestCfg = cfg;
            }
        }
        return oldestCfg;
    }

    /**
     * <p>The throttle key for one building-map snapshot, so a snapshot in which a
     * build is past its own deadline collapses separately from the routine
     * ones.
     * <p>The snapshot is state, not an event: with builds in flight it used to
     * be written once per build pass, every two seconds, and 2,213 rows in a
     * 75-minute window said the same thing about the same map. Collapsing it to
     * one row a minute is only safe if the one state a reader acts on - an
     * overdue build - cannot be hidden behind a minute of routine rows.
     *
     * @param overdue whether the oldest build in the map is past its own deadline
     * @return a stable throttle key, non-null
     * @since 0.9.72+
     */
    static String buildMapThrottleKey(boolean overdue) {
        return overdue ? "build-map-overdue" : "build-map";
    }

    /**
     * <p>The counter a build outcome is charged to, or null when the outcome has no
     * counter of its own.
     * <p>One mapping for both paths that end a build: {@link #buildComplete} runs
     * when something replied, {@link #handleExpiredBuild} runs when nothing did,
     * and only the first of them consulted this chain. A timeout therefore never
     * reached it - measured live, {@code tunnel.buildTimeout} reported "No
     * lifetime events" on a router where 40.5% of builds were expiring, while the
     * rate stat beside it counted 355 timeouts a minute.
     *
     * @param result the build outcome
     * @return the registered stat name, or null for an outcome that is not a
     *         counted failure
     * @since 0.9.72+
     */
    static String failureStatName(Result result) {
        switch (result) {
            case TIMEOUT:    return "tunnel.buildTimeout";
            case REJECT:     return "tunnel.buildReject";
            case NO_TUNNELS: return "tunnel.buildNoTunnels";
            case DUP_ID:     return "tunnel.buildDupId";
            default:         return null;
        }
    }

    /**
     * <p>Pure decision: what an unanswered build's deadline says about its send.
     * <p>The session state is a parameter, so the four verdicts are unit-testable
     * without a transport, and the caller decides whether to ask for it at all - only
     * a request that left over a session has a session to check.
     *
     * @param requestPath how the request left, a {@code REQUEST_PATH_*} constant from
     *                    {@link PooledTunnelCreatorConfig}, 0 when none was recorded
     * @param sessionUp the session to that hop is established at the deadline, only
     *                  read for a request that left over a session
     * @return the verdict, never null
     * @since 0.9.72+
     */
    static PathVerdict classifyUnansweredBuild(int requestPath, boolean sessionUp) {
        switch (requestPath) {
            case PooledTunnelCreatorConfig.REQUEST_PATH_SESSION:
                return sessionUp ? PathVerdict.SESSION_HELD : PathVerdict.SESSION_DROPPED;
            case PooledTunnelCreatorConfig.REQUEST_PATH_HANDSHAKE:
                return PathVerdict.DURING_HANDSHAKE;
            case PooledTunnelCreatorConfig.REQUEST_PATH_TUNNEL:
                return PathVerdict.VIA_TUNNEL;
            default:
                return PathVerdict.UNKNOWN;
        }
    }

    /**
     * <p>The words for a verdict, as the log row carries them.
     * <p>Capitalised because the row puts them in a {@code * }-separated segment, where
     * the house style capitalises each segment.
     *
     * @param verdict the verdict to render, null renders as nothing
     * @return the words, or null when the row should say nothing
     * @since 0.9.72+
     */
    static String pathVerdictWords(PathVerdict verdict) {
        if (verdict == null) {return null;}
        switch (verdict) {
            case SESSION_DROPPED:  return "Dropped mid-flight";
            case SESSION_HELD:     return "Still up";
            case DURING_HANDSHAKE: return "Still opening at send";
            case VIA_TUNNEL:       return "Carried by our tunnel";
            default:               return null;
        }
    }

    /**
     * <p>Pure decision: whether the tunnel that carried a build request was still
     * within its own lifetime when the reply was due.
     * <p>A request routed through one of our tunnels is delivered by that tunnel or not
     * at all, so a carrier that reaches its end inside the reply window explains the
     * silence without any hop being at fault. On a live router on 2026-12-23, 402 of
     * 646 unanswered builds rode one of our tunnels and the row could not say which
     * side of that line each one fell on.
     *
     * @param carrier the tunnel the request was dispatched into, null when the request
     *                did not ride one
     * @param nowMs the moment the deadline is evaluated, on the router's clock
     * @return true when the carrier's end came at or before {@code nowMs}; false when
     *         it was still live, and false for no carrier at all, which is not a
     *         finding about a carrier
     * @since 0.9.72+
     */
    static boolean carrierGone(TunnelInfo carrier, long nowMs) {
        return carrier != null && carrier.getExpiration() <= nowMs;
    }

    /**
     * <p>The words for what became of the carrier tunnel, as the log row carries them.
     * <p>The margin is printed rather than the end time: an epoch value reads as
     * nothing at 3am, and the age is the fact - how long before the reply was due the
     * path went away, or how much of its life the carrier still had.
     *
     * @param carrier the tunnel the request was dispatched into, null when it did not
     *                ride one
     * @param nowMs the moment the deadline is evaluated, on the router's clock
     * @return the words, or null when the row should say nothing about a carrier
     * @since 0.9.72+
     */
    static String carrierVerdictWords(TunnelInfo carrier, long nowMs) {
        if (carrier == null) {return null;}
        long margin = nowMs - carrier.getExpiration();
        if (margin <= 0) {
            return "Still live at the deadline";
        }
        return "Ended " + DataHelper.formatDuration(margin) + " before the deadline";
    }

    /**
     * <p>Record one unanswered build by what became of the tunnel that carried it.
     * <p>Only a build that rode one of our tunnels is counted: for the rest the carrier
     * question has no subject, and a sample for it would dilute the ratio the pair
     * exists to give.
     *
     * @param carrier the tunnel the request was dispatched into, null when it did not
     *                ride one
     * @param nowMs the moment the deadline is evaluated, on the router's clock
     * @since 0.9.72+
     */
    private void recordCarrierVerdict(TunnelInfo carrier, long nowMs) {
        if (carrier == null) {return;}
        _context.statManager().addRateData(carrierGone(carrier, nowMs) ? STAT_UNANSWERED_CARRIER_GONE
                                                                      : STAT_UNANSWERED_CARRIER_LIVE, 1);
    }

    /**
     * <p>Record which of the two inbound delivery shapes an unanswered build died in.
     * <p>Only an inbound build riding one of our tunnels is counted. An outbound build
     * routed through an exploratory tunnel is always a forward case - its endpoint
     * unwraps and forwards by design - so counting it here would put two different
     * meanings in one counter, and the outbound shape is already visible in
     * {@link PathVerdict#VIA_TUNNEL}.
     *
     * @param cfg the expired build's config, non-null
     * @param asked the peer the request was addressed to, null when none was recorded
     * @param carrier the tunnel the request was dispatched into, null when it did not
     *                ride one
     * @since 0.9.72+
     */
    private void recordCarrierDelivery(PooledTunnelCreatorConfig cfg, Hash asked, TunnelInfo carrier) {
        if (carrier == null || !cfg.isInbound()) {return;}
        _context.statManager().addRateData(BuildRequestor.carrierAnswersDirectly(asked, carrier)
                                          ? STAT_UNANSWERED_CARRIER_ENDPOINT
                                          : STAT_UNANSWERED_CARRIER_FORWARD, 1);
    }

    /**
     * <p>Record one unanswered build under its path verdict.
     * <p>{@link PathVerdict#UNKNOWN} is deliberately not counted: a build that never
     * recorded a send has no path to report, and a counter for it would be a counter
     * for the recorder, not for the network.
     *
     * @param verdict the verdict to record, null records nothing
     * @since 0.9.72+
     */
    private void recordPathVerdict(PathVerdict verdict) {
        if (verdict == null || verdict.ordinal() >= PATH_VERDICT_STATS.length) {return;}
        _context.statManager().addRateData(PATH_VERDICT_STATS[verdict.ordinal()], 1);
    }

    /**
     * <p>Ask the transports the question {@link #classifyUnansweredBuild(int, boolean)}
     * answers, and ask it only when the answer can mean something.
     * <p>A request that left through one of our tunnels, or while the session was
     * still opening, has no session whose survival the deadline can speak to, so the
     * lookup is skipped for it: this runs for every unanswered build, and 1,207 of
     * them in 19 minutes is a hot enough path that a transport query per build which
     * reports nothing is a cost bought for nothing.
     *
     * @param cfg the expired build's config, non-null
     * @param asked the peer the request was sent to, null when none was recorded
     * @return the verdict, never null
     * @since 0.9.72+
     */
    private PathVerdict verdictForUnansweredBuild(PooledTunnelCreatorConfig cfg, Hash asked) {
        int path = cfg.getRequestPath();
        boolean up = path == PooledTunnelCreatorConfig.REQUEST_PATH_SESSION && asked != null &&
                     _context.commSystem().isEstablished(asked);
        return classifyUnansweredBuild(path, up);
    }

    /**
     * <p>The row reporting a build that expired with no reply.
     * <p>It names the peer the build request was sent to. That peer is what the
     * penalty below charges, and what a selection fix would have to exclude, but the
     * row never carried it: a live router wrote 1,709 of these rows in 22 minutes
     * across every client pool, and not one of them said who failed to answer, so the
     * timeout storm could not be attributed to a gateway at all - only to the pool
     * whose build it was. The hash is the house 6-character bracketed router-info
     * form, so the console linkifier resolves it.
     * <p>It also says what happened to the path the request left on. Naming the peer
     * was not enough: 1,207 of these rows in 19 minutes named 321 different peers and
     * still could not say whether the session carrying the request survived the wait,
     * so a hop that went silent and a reply path that vanished looked identical.
     *
     * @param timeoutMs the reply deadline the build was held to, in ms
     * @param dest the build's own short description, from its config
     * @param asked the peer the build request was sent to, null when the request
     *              never reached one, in which case the segment is left off
     * @param verdict how the request left and what became of that path, null or
     *                {@link PathVerdict#UNKNOWN} leaves the segment off
     * @return the row to log, never null
     * @since 0.9.72+
     */
    static String buildTimeoutLine(long timeoutMs, String dest, Hash asked, PathVerdict verdict) {
        return buildTimeoutLine(timeoutMs, dest, asked, verdict, null);
    }

    /**
     * <p>The same row with what became of the carrier tunnel.
     *
     * @param timeoutMs the reply deadline the build was held to, in ms
     * @param dest the build's own short description, from its config
     * @param asked the peer the build request was sent to, null when the request
     *              never reached one
     * @param verdict how the request left and what became of that path, null or
     *                {@link PathVerdict#UNKNOWN} leaves the segment off
     * @param carrierSegment what became of the tunnel that carried the request, from
     *                       {@link #carrierVerdictWords(TunnelInfo, long)}; null or
     *                       empty leaves it off, which is the case for every request
     *                       that did not ride one of our tunnels
     * @return the row to log, never null
     * @since 0.9.72+
     */
    static String buildTimeoutLine(long timeoutMs, String dest, Hash asked, PathVerdict verdict,
                                   String carrierSegment) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("Timeout (").append(timeoutMs / 1000)
          .append("s) waiting for tunnel build reply -> ").append(dest);
        String words = pathVerdictWords(verdict);
        // Length of the rendered line the segments join, so a long carrier verdict
        // starts its own continuation line rather than pushing the entry past the
        // house limit.
        int lineLen = 0;
        if (asked != null) {
            sb.append("\n* Request sent to: [").append(asked.toBase64().substring(0, 6)).append(']');
            lineLen = "* Request sent to: [xxxxxx]".length();
            if (words != null) {
                sb.append(" * Session: ").append(words);
                lineLen += " * Session: ".length() + words.length();
            }
        } else if (words != null) {
            sb.append("\n* Session: ").append(words);
            lineLen = "* Session: ".length() + words.length();
        }
        if (carrierSegment != null && !carrierSegment.isEmpty()) {
            String seg = "* Carrier: " + carrierSegment;
            sb.append(lineLen + 1 + seg.length() > 100 ? "\n " : " ").append(seg);
        }
        return sb.toString();
    }

    /**
     * <p>Handle one build that expired with no reply: penalise the peers, tell the
     * pool, and count where the build died.
     * <p>This sweep is the only path that ever sees a build nobody answered -
     * {@link #buildComplete(PooledTunnelCreatorConfig, Result, String)} runs only
     * when something replied - so whatever the reply path records for a failure
     * has to be recorded here too, or that failure is invisible to it. It was
     * not: the first-hop failure history, the record the recently-failed-first-
     * hop gate reads, was written only from {@link #buildComplete}, so an
     * unanswered build never charged its first hop and the gate never fired.
     * Measured live on 2026-11-27 over 15 minutes: 1,263 expiries attributed to
     * a peer whose transport was up and that answered nothing, and no gate
     * logged a failing hop even once.
     *
     * @param cfg the expired build's config, non-null
     * @param expiredTimeouts the adaptive timeout each expired build was held
     *                        to, keyed by reply message id, may be null
     * @since 0.9.72+
     */
    void handleExpiredBuild(PooledTunnelCreatorConfig cfg, Map<Long, Long> expiredTimeouts) {
        Hash asked = BuildRequestor.getBuildRequestPeer(cfg);
        PathVerdict verdict = verdictForUnansweredBuild(cfg, asked);
        recordPathVerdict(verdict);
        // What became of the tunnel that carried the request, when it rode one of ours.
        long nowMs = _context.clock().now();
        TunnelInfo carrier = cfg.getRequestCarrier();
        recordCarrierVerdict(carrier, nowMs);
        recordCarrierDelivery(cfg, asked, carrier);
        if (_log.shouldInfo()) {
            Long used = expiredTimeouts != null ? expiredTimeouts.get(cfg.getReplyMessageId()) : null;
            long secs = used != null ? used / 1000 : deadlineFor(cfg.isInbound()) / 1000;
            _log.info(buildTimeoutLine(secs * 1000, cfg.toShortString(), asked, verdict,
                                       carrierVerdictWords(carrier, nowMs)));
        }

        penalizeTimeout(cfg);

        TunnelPool pool = cfg.getTunnelPool();
        if (pool != null) {
            pool.buildComplete(cfg, Result.TIMEOUT);
        }
        // Update per-pool failure tracking so pool backoff engages on
        // consecutive timeouts (same as BuildExecutor.buildComplete()
        // does for BAD_RESPONSE/OTHER_FAILURE).
        if (pool != null) {
            long[] state = getOrCreatePoolState(pool);
            synchronized (state) {
                if (state[0] < _consecutiveFailureThreshold) {
                    state[0]++;
                }
                if (state[0] >= _consecutiveFailureThreshold) {
                    state[1] = _context.clock().now() + jitteredBackoff();
                }
            }
        }
        // Charge the hop the request was dispatched to, the same charge
        // buildComplete() makes for a build that was answered badly. Without it
        // the only builds that ever reach the first-hop history are the ones that
        // got a reply, which is the minority of what goes wrong.
        recordFirstHopFailure(BuildRequestor.getBuildRequestPeer(cfg));
        // No latency: this build was never answered, so the only duration available
        // is the deadline it was expired at, and that is the thing being measured.
        updateBuildStats(Result.TIMEOUT, cfg.isInbound(), 0, isExploratoryBuild(cfg));
        // The outcome counter lives in buildComplete(), which never runs for a
        // build nobody answered, so the expiry path has to charge it here.
        _context.statManager().addRateData(failureStatName(Result.TIMEOUT), 1);
        recordBuildDirection(cfg, Result.TIMEOUT);
        if (isExploratoryBuild(cfg)) {
            _context.statManager().addRateData("tunnel.buildExploratoryExpire", 1);
        } else {
            _context.statManager().addRateData("tunnel.buildClientExpire", 1);
        }
        // Per-hop attribution on every expiry. The WARN reporter below is
        // throttled to one per minute globally (~1 in 19000 observed), so it
        // cannot show which hop position fails; these stats can.
        noteExpiredHopAttribution(cfg);
        if (_log.shouldWarn() && shouldLogBuildExpiry(_context.clock().now()))
            logExpiredBuildWarn(cfg);
        if (_log.shouldDebug())
            logExpiredPeers(cfg);
    }

    /**
     * <p>Penalize the peers of an expired build.  Only the hop the build
     * request was dispatched to — the gateway (peer 0) for inbound, the
     * next hop (peer 1) for outbound, per
     * {@link BuildRequestor#getBuildRequestPeer(PooledTunnelCreatorConfig)} —
     * failed to deliver a reply; the other hops may never have received
     * the request, or may be waiting downstream of a silent peer.  Blaming
     * them all shrinks the pool on innocent peers during network-wide
     * no-reply events, so the profile penalty, the ghost mark and the
     * retry cooldown all go to the contacted hop only.  The per-tier
     * expire stat and the didNotReply debug log stay per-hop for
     * accounting and triage.
     *
     * @param cfg the expired build config, non-null
     * @since 0.9.71+
     */
    void penalizeTimeout(PooledTunnelCreatorConfig cfg) {
        if (cfg.getLength() <= 1) {return;}
        cooldownFailedPeers(cfg);
        final int length = cfg.getLength();
        final Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        for (int iPeer = 0; iPeer < length; iPeer++) {
            Hash peer = cfg.getPeer(iPeer);
            if (peer.equals(_context.routerHash())) {
                continue; // Skip self
            }
            // Presence-only check: this is for blame logging, unvalidated lookup is sufficient
            DatabaseEntry de = _context.netDb().lookupLocallyWithoutValidation(peer);
            String bwTier = "Unknown";
            if (de != null && de.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                RouterInfo ri = (RouterInfo) de;
                bwTier = ri.getBandwidthTier();
            }
            _context.statManager().addRateData("tunnel.tierExpire" + bwTier, 1);
            // Every hop of an expired build was asked, including the ones this
            // failure cannot be attributed to. The marker carries no blame - no
            // rate stat, no strike, no demotion - and does one thing: it stops
            // selection reading the peer as a never-asked unknown, which is how
            // the same silent middle hops got picked pass after pass.
            _context.profileManager().tunnelAsked(peer);
            if (peer.equals(contacted)) {
                didNotReply(cfg, peer);
                _context.profileManager().tunnelTimedOut(peer);
                // One verdict, two penalties. A ghost mark and an immediate tier
                // eviction are the same accusation at two severities, so they must
                // rest on the same evidence: charging a peer that
                // shouldChargeGhostMark clears, while evicting it from the tiers
                // anyway, penalises it twice for a failure the code has already
                // judged unverified — and the eviction is the heavier of the two.
                // Established-but-silent was measured at ~27.7/min against
                // ~4.3/min unreachable, so that inversion was the common case, not
                // the exception: it produced 19,124 of the 19,241 tier demotions in
                // a 5.5 h run, turning the fast tier over roughly twice an hour
                // while quality peers fell 69%.
                boolean indicting = shouldChargeGhostMark(cfg, contacted);
                if (_ghostPeerManager != null) {
                    if (indicting) {
                        _ghostPeerManager.recordTimeout(peer);
                    } else {
                        // Cleared of the heavy charge, not dropped. A silent hop is
                        // still a fact about that peer, and a peer that never
                        // answers is worth excluding - what is not worth excluding
                        // on is one such event. The ambiguous path counts it at a
                        // higher threshold, so the exclusion rests on a track
                        // record instead of a single ambiguous packet.
                        _ghostPeerManager.recordAmbiguousTimeout(peer);
                    }
                }
                // Tier eviction goes through the strike accounting, not around it.
                // The contacted hop is the gateway, so a verified failure does
                // indict it — but a build timeout on a router whose build success
                // is 52% is the commonest transient outcome of asking anybody
                // anything, and one event used to empty both tiers at once. The
                // ghost mark (above) already keeps the peer out of selection for
                // its cooldown; eviction now needs
                // {@code DEMOTE_STRIKE_THRESHOLD} first-hop non-replies inside
                // {@code DEMOTE_STRIKE_DECAY_MS}, which is the same evidence the
                // unverified path has always needed.
                _context.profileOrganizer().demoteIfUnreachable(peer);
            }
        }
    }

    /**
     * <p>Whether an expired build's contacted hop should be charged a ghost mark.
     * <p>A ghost mark is a peer exclusion, so it should rest on evidence that
     * indicts the peer.  When the contacted hop is
     * {@link #HOP_ESTABLISHED_SILENT established but silent} it is not: the
     * hop accepted the connection, so the peer was reachable, and the missing
     * reply is equally consistent with the request being dropped inside the
     * peer, the reply being lost on the return path, or our own path being the
     * problem.  Charging that case excludes peers for a fault they may not own.
     * <p>It is also the dominant bucket.  On a live router under stress the
     * contacted-hop expiries split roughly 27.7/min established-silent against
     * 4.3/min unreachable and 4.7/min merely reachable, so this single decision
     * governed the majority of all ghost marks taken.  Suppressing it stops
     * the exclusion set growing faster than {@code ghostMarksCleared} can
     * retire it — the observed 82/min in against 15/min out — which was
     * steadily shrinking the pool selection draws from.
     * <p>Every other classification still charges: unreachable, handshake
     * unfinished and plain reachable all leave the peer as the best available
     * explanation for the expiry.  The selection-scope cooldown from
     * {@link #cooldownFailedPeers(PooledTunnelCreatorConfig)} still applies
     * either way, so an ambiguous peer is not retried immediately, and a cleared
     * hop is still counted through
     * {@link GhostPeerManager#recordAmbiguousTimeout(Hash)} - it is excluded once
     * the same silence repeats, not on one event.
     *
     * @param cfg the expired build config
     * @param contacted the hop the request was dispatched to
     * @return true if the contacted hop should be charged a ghost mark
     * @since 0.9.71+
     */
    boolean shouldChargeGhostMark(PooledTunnelCreatorConfig cfg, Hash contacted) {
        if (cfg == null || contacted == null) {return false;}
        int hopIndex = indexOfPeer(cfg, contacted);
        if (hopIndex < 0) {return true;}
        String classification = classifyHopAt(cfg, hopIndex);
        return !BuildHopAttribution.isEstablishedSilent(classification);
    }

    /**
     * <p>Zero-based position of {@code peer} in the build path, or -1 when absent.
     *
     * @param cfg the build config
     * @param peer the hash to locate
     * @return the hop index, or -1
     * @since 0.9.71+
     */
    private static int indexOfPeer(PooledTunnelCreatorConfig cfg, Hash peer) {
        int length = cfg.getLength();
        for (int i = 0; i < length; i++) {
            if (peer.equals(cfg.getPeer(i))) {return i;}
        }
        return -1;
    }

    /**
     * <p>Cool down the contacted hop of a failed build so the immediate retry
     * selects a different peer.  Only the hop the build request was dispatched
     * to (the gateway for inbound, the next hop for outbound) is responsible
     * for delivering the reply — cooling the other hops punishes innocent peers
     * and saturates the cooldown map during network-wide no-reply events
     * (observed 247/247 client hops in cooldown on a single-destination router).
     * Selection-scope only. Entries live for
     * {@link TunnelPeerSelector#PEER_SELECTION_COOLDOWN_MS} and both peer
     * selectors consult this map; profile penalties are separate and go to
     * the contacted hop only via
     * {@link #penalizeTimeout(PooledTunnelCreatorConfig)}.
     *
     * @param cfg the failed build config
     * @since 0.9.71+
     */
    void cooldownFailedPeers(PooledTunnelCreatorConfig cfg) {
        if (cfg == null || cfg.getLength() <= 1) {return;}
        Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        if (contacted != null && !contacted.equals(_context.routerHash())) {
            TunnelPeerSelector._peerCooldowns.put(contacted, _context.clock().now());
        }
    }

    /**
     * <p>Starts the tunnel building process in a loop and takes care of error handling.
     * Catches a specific fatal error related to Java versioning and ensures the
     * running state is properly reset on exit.
     */
    public void run() {
        _isRunning = true;
        try {
            run2();
        } catch (NoSuchMethodError nsme) {
            // Known fatal error scenario with Java 8 compiler and bootclasspath
            String s = "Fatal error:" +
                       "\nJava 8 compiler used with JRE version " + System.getProperty("java.version") +
                       " and no bootclasspath specified." +
                       "\nUpdate to Java 8 or contact packager." +
                       "\nStop I2P+ now, it will not build tunnels!";
            _log.log(Log.CRIT, s, nsme);
            throw nsme;
        } finally {
            _isRunning = false;
        }
    }

    /**
     * <p>Main loop that manages tunnel pools and schedules tunnel builds depending on
     * system resource availability, load, and tunnel states. Handles expiration
     * and waiting for new build opportunities with appropriate backoff.
     */
    private void run2() {
        int maxConcurrentBuilds = getMaxConcurrentBuilds();
        List<TunnelPool> wanted = new ArrayList<>(maxConcurrentBuilds);
        List<TunnelPool> pools = new ArrayList<>(TUNNEL_POOLS);

        while (_isRunning && !_manager.isShutdown()) {
            try {
                // Under the monitor, or a repoll() that lands between the last
                // pass's wait() and this line is erased before the pass sees it
                synchronized (_currentlyBuilding) {_repoll = false;}
                _manager.listPools(pools);

                // DIAGNOSTIC: confirm BldExecutor thread is alive each iteration
                if (_log.shouldDebug()) {
                    int building = _currentlyBuildingMap.size();
                    int recently = _recentlyBuildingMap.size();
                    PooledTunnelCreatorConfig oldestCfg = getOldestBuildingConfiguration();
                    long buildingAge = (building > 0 && oldestCfg != null)
                        ? _context.clock().now() - oldestCfg.getConfig(0).getCreation()
                        : 0;
                    _log.debug("BuildExecutor loop tick -> Building: " + building +
                              " recently: " + recently +
                              " * Oldest: " + buildingAge + "ms" +
                              " * Pools: " + pools.size());
                }

                // Proactive republish LeaseSets when all tunnels are healthy
                for (TunnelPool pool : pools) {
                    if (pool.isAlive()) {
                        try {
                            pool.proactiveRepublishIfHealthy();
                        } catch (RuntimeException e) {
                            _log.log(Log.WARN, "Error in proactiveRepublishIfHealthy for " + pool, e);
                        }
                    }
                }

                /* Periodic keepalive to maintain transport sessions with top-tier peers.
                 Runs every ~30s (time-based; the loop itself runs every 15s, so a
                 counter-based cadence would only fire every ~7.5 min).
                 Always pre-connects to non-established eligible peers to warm
                 connections before builds need them.
                 */
                long keepAliveNow = _context.clock().now();
                if (keepAliveNow - _lastKeepAliveTime >= KEEPALIVE_INTERVAL_MS) {
                    _lastKeepAliveTime = keepAliveNow;
                    TunnelPeerSelector.keepAlive(_context, true);
                }

                // Housekeeping for the first-hop failure history. It is written
                // when a build fails, but its only removal is inside the lookup
                // that consults it, so a peer that fails once and then leaves is
                // never read again and its entry stays forever.
                int pruned = pruneFirstHopFailures(_firstHopFailureHistory, _context.clock().now(),
                                                   _firstHopCooldownMs, FIRST_HOP_HISTORY_MAX);
                if (pruned > 0 && _log.shouldDebug()) {
                    _log.debug("Pruned expired first-hop failure entries: " + pruned);
                }

                // Simplified paired replenishment algorithm
                // Target: max(4, wanted + 2) tunnels per direction with > 5 min expiry
                wanted.clear();
                int[] demandReasons = new int[DEMAND_REASONS];
                calculatePairedBuilds(pools, wanted, demandReasons);
                noteBuildDemandStats(_context, demandReasons);

                // Lift the concurrency ceiling for expiry-urgent pools before
                // allowed() reads it, so this pass can act on the urgency it just
                // found. A pool whose leases lapse is losing service in minutes and
                // its replacement needs that same window to build.
                refreshUrgentCeiling(wanted);

                // Determine how many tunnels are allowed to build concurrently
                int allowed = allowed(); // also expires timed out requests
                allowed = buildZeroHopTunnels(wanted, allowed); // zero-hop tunnels build inline
                // Cap per-iteration builds to prevent flooding the network.
                // Demand and urgency ride along: the ladder alone rationed 272
                // queued builds down to 3 a pass and left a collapsed pool
                // waiting nine passes for its first replacement.
                int urgentWanted = countUrgentWanted(wanted);
                int perIterationCap = calculatePerIterationCap(_timeoutRate, wanted.size(),
                                                               urgentWanted, silentHopSpread(),
                                                               allowed);
                if (allowed > perIterationCap) allowed = perIterationCap;

                // Transport congestion backpressure: when the send pipeline is
                // backed up (>2s processing time), reduce builds so data messages
                // aren't queued behind build messages.  Without this, our own
                // tunnel builds flood the transport while RouterThrottleImpl only
                // blocks participating requests from OTHER routers.
                RateStat sendRS = _context.statManager().getRate("transport.sendProcessingTime");
                if (sendRS != null) {
                    Rate sendRate = sendRS.getRate(RateConstants.ONE_MINUTE);
                    if (sendRate != null && sendRate.getAverageValue() > 2000) {
                        allowed = Math.min(allowed, 2);
                    }
                }

                TunnelManagerFacade mgr = _context.tunnelManager();

                int freeTunnelCount = mgr != null ? mgr.getFreeTunnelCount() : 0;
                int outboundTunnelCount = mgr != null ? mgr.getOutboundTunnelCount() : 0;
                boolean noInboundOrOutbound = (mgr == null) || (freeTunnelCount <= 0 && outboundTunnelCount <= 0);

                if (noInboundOrOutbound) {
                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow("No inbound or outbound tunnels" +
                                               " -> Reporting what the pool has",
                                               "Free tunnels: " + freeTunnelCount,
                                               "Outbound tunnels: " + outboundTunnelCount,
                                               "Manager: " + (mgr != null ? "present" : "absent"),
                                               "Building map: " + _currentlyBuildingMap.size() + " entries",
                                               "Allowed: " + allowed,
                                               "Wanted: " + wanted.size()));
                    }
                    // Kickstart inbound/outbound tunnels if missing to avoid stall
                    if (mgr != null) {
                        if (mgr.getFreeTunnelCount() <= 0) {
                            mgr.selectInboundTunnel();
                        }
                        if (mgr.getOutboundTunnelCount() <= 0) {
                            mgr.selectOutboundTunnel();
                        }
                    }
                    synchronized (_currentlyBuilding) {
                        if (!_repoll) {
                            if (_log.shouldDebug()) {
                                _log.debug("No tunnel to build with -> Waiting for a moment" +
                                           " * Allowed: " + allowed +
                                           " * Requested: " + wanted.size() + " builds");
                            }
                            try {
                                int noTunnelWait = 250 + _context.random().nextInt(250);
                                _currentlyBuilding.wait(noTunnelWait);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                } else {
                    if (_log.shouldDebug()) {
                        _log.debug("DISPATCH branch -> Allowed: " + allowed + " * Wanted: " + wanted.size() +
                                   " build requests\n* Pools: " + distinctPools(wanted) +
                                   " * Building map: " + _currentlyBuildingMap.size() + " entries");
                    }
                    notePassBudget(_context, allowed, wanted.size(), urgentWanted);
                    if (allowed > 0 && !wanted.isEmpty()) {
                        // Snapshot scores before sorting to avoid TimSort crash from
                        // concurrent tunnel state changes during comparison (activeTunnelCount
                        // can change as TestJobs complete or tunnels expire mid-sort).
                        // Sort by dispatch priority: zero-hop emergency replacements first
                        // (they provide no anonymity and must cycle out ahead of ordinary
                        // demand), then collapsed pools, then near-collapse, then by deficit
                        // (largest first).  Ties are left to the stable sort so equal-priority
                        // pools keep their allocation order from calculatePairedBuilds()
                        // instead of an arbitrary identity-hash order.
                        // For paired destinations, prioritize the direction further behind its pair
                        int sz = wanted.size();
                        Object[][] scored = new Object[sz][3];
                        for (int si = 0; si < sz; si++) {
                            TunnelPool p = wanted.get(si);
                            scored[si][0] = score(p);
                            scored[si][1] = p;
                            scored[si][2] = isZeroHopEmergency(p);
                        }
                        Arrays.sort(scored, DISPATCH_COMPARATOR);
                        for (int si = 0; si < sz; si++) {
                            wanted.set(si, (TunnelPool) scored[si][1]);
                        }

                        // Per-pool, per-direction in-flight cap: removes pools
                        // that already have MAX_PER_POOL_DIR builds in flight
                        // for a given direction (inbound or outbound).  Derived
                        // from _currentlyBuildingMap so there's no second map to
                        // keep in sync across all completion paths.
                        if (!_currentlyBuildingMap.isEmpty()) {
                            Map<TunnelPool, int[]> inflight = null;
                            for (PooledTunnelCreatorConfig bld : _currentlyBuildingMap.values()) {
                                TunnelPool p = bld.getTunnelPool();
                                if (p == null) continue;
                                if (inflight == null) inflight = new HashMap<>(4);
                                boolean in = p.getSettings().isInbound();
                                int[] dir = inflight.computeIfAbsent(p, k -> new int[2]);
                                dir[in ? 0 : 1]++;
                            }
                            if (inflight != null) {
                                Iterator<TunnelPool> wit = wanted.iterator();
                                while (wit.hasNext()) {
                                    TunnelPool pool = wit.next();
                                    int[] dir = inflight.get(pool);
                                    if (dir != null) {
                                        boolean in = pool.getSettings().isInbound();
                                        if ((in ? dir[0] : dir[1]) >= MAX_PER_POOL_DIR) {
                                            wit.remove();
                                        }
                                    }
                                }
                            }
                        }

                        // Set aside the pools the configure throttle would skip
                        // anyway, before they cost the pass a slot each. The loop
                        // stamps the configure time on a pool's first entry, so
                        // every later entry for that pool is a deferral, and a
                        // deferral used to be charged as a spent slot: measured
                        // live over 38 passes, 16 slots a pass, 14.6 of them
                        // spent on a deferral, 1.4 builds started.
                        int[] throttled = dropThrottledPools(wanted, System.currentTimeMillis());
                        if (throttled[0] > 0) {
                            _context.statManager().addRateData(STAT_PASS_THROTTLED_BUILDS, throttled[0]);
                            _context.statManager().addRateData(STAT_PASS_THROTTLED_POOLS, throttled[1]);
                        }
                        // Entries the pre-filter could not see: a pool that was
                        // not throttled when the pass started and became
                        // throttled by this pass's own configure.
                        int deferred = 0;
                        // Build requests this pass actually handed to buildTunnel(), as
                        // opposed to the slots it was allowed to spend - see
                        // notePassDispatched().
                        int dispatched = 0;
                        // Slots charged for an entry that configured no tunnel at all -
                        // the term STAT_PASS_SLOTS minus STAT_PASS_STARTED that nothing
                        // else names.
                        int noConfig = 0;

                        // Seed the batch exclusions with the hops the dispatch guard
                        // would hold back anyway, so the first selection for each
                        // pool picks a free hop instead of one that gets re-rolled
                        // after the selection has been paid for.
                        Set<Hash> batchFirstHops = new HashSet<>(MAX_PER_POOL_DIR * 2);
                        collectBusyFirstHops(batchFirstHops, _currentlyBuildingMap.values(),
                                             _lastDispatchTime, System.currentTimeMillis());
                        for (int i = 0; i < allowed && !wanted.isEmpty(); i++) {
                            TunnelPool pool = wanted.remove(0);
                            // Throttle peer-selection hot path (see _lastConfigureTime).
                            // Only when at least 2 builds are already in flight for
                            // this pool: one pending build must not block the next
                            // configure for an incomplete-LeaseSet pool.
                            long nowCfg = System.currentTimeMillis();
                            Long lastCfg = _lastConfigureTime.get(pool);
                            if (configureThrottled(lastCfg, nowCfg, CONFIGURE_THROTTLE_MS,
                                                   pool.getInProgressCount())) {
                                // One tally for the pass, not one row per entry:
                                // a pool that wants six builds has six entries and
                                // all six rows said the same thing, eight times
                                // over, in the same millisecond.
                                deferred++;
                                // A skipped reconfigure did not use the slot, and
                                // the pools behind it in the queue may still use
                                // it. Charging it here is what left 14.6 of 16
                                // slots spent and 1.4 builds started.
                                i--;
                                continue;
                            }
                            _lastConfigureTime.put(pool, nowCfg);

                            PooledTunnelCreatorConfig cfg = pool.configureNewTunnel(false, batchFirstHops);
                            if (cfg != null) {
                                if (cfg.getLength() <= 1 && !pool.needFallback()) {
                                    if (_log.shouldDebug()) {
                                        _log.debug("No more fallbacks needed for " + pool);
                                    }
                                    i--;
                                    // Local policy skip, not a build failure:
                                    // must not feed the pool-backoff counter.
                                    pool.buildComplete(cfg, Result.SKIPPED);
                                    continue;
                                }
                                Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
                                if (firstHop != null) {
                                    batchFirstHops.add(firstHop);
                                }
                                if (_log.shouldDebug()) {
                                    _log.debug("Configuring new tunnel number " + i + " for " + pool);
                                }
                                buildTunnel(cfg);
                                dispatched++;
                            } else {
                                noConfig++;
                            }
                            // When cfg is null (fastFailTbrTarget pre-connecting),
                            // don't decrement i — the pool was removed from wanted
                            // and will be retried on the next 15s cycle.
                        }
                        // What the pass spent, as opposed to what it was allowed to
                        // spend - see notePassDispatched().
                        notePassDispatched(_context, dispatched);
                        // The gap between the allowance above and the builds below,
                        // named: a slot charged for an entry that configured nothing is
                        // neither rationing nor a build failure - see STAT_PASS_NO_CONFIG.
                        if (noConfig > 0) {
                            _context.statManager().addRateData(STAT_PASS_NO_CONFIG, noConfig);
                            if (_log.shouldDebug()) {
                                _log.debug(passSlotLine(noConfig, allowed, dispatched));
                            }
                        }
                        // One row for the pass, naming both kinds of entry that
                        // went unserved and what the pass had to spend them on.
                        if (_log.shouldDebug() && (throttled[0] > 0 || deferred > 0)) {
                            // Slots are on the dispatch row for the same pass. The two
                            // kinds of entry are one continuation line and the two pool
                            // counts another, so no emitted line runs past the limit.
                            _log.debug("Held pools off a reconfigure -> Entries: " +
                                       (throttled[0] + deferred) +
                                       "\n* Before the pass: " + throttled[0] +
                                       " * Inside the pass: " + deferred +
                                       "\n* Pools held: " + throttled[1] +
                                       " * Pools wanting a build: " + distinctPools(wanted));
                        }

                        /* Cancel excess in-progress builds to stay within budget.
                         Only count building (in-progress) tunnels, not testing tunnels —
                         they're different pipeline stages. Testing tunnels are built and
                         being evaluated; building tunnels are still in construction.
                         Uses the effective target (wantedCount + Tuner's targetBuffer)
                         so cancellation doesn't override quality-driven build demand.
                         When the Tuner raises targetBuffer to compensate for poor quality,
                         the cancellation threshold rises accordingly — matching what
                         calculatePairedBuilds() uses.
                         */
                        for (TunnelPool pool : pools) {
                            if (!pool.isAlive()) {
                                continue;
                            }
                            int buildingCount = pool.getInProgressCount();
                            // Zero-hop pools keep their configured quantity; the
                            // 2-tunnel floor ensures a single failure can't
                            // starve the pool.
                            int target = effectiveTarget(_context, pool.getSettings(),
                                                         pool.getSettings().isZeroHop());
                            int maxBuilding = Math.max(4, target * 2);
                            if (buildingCount > maxBuilding) {
                                for (PooledTunnelCreatorConfig cfg : pool.cancelExcessInProgress(maxBuilding)) {
                                    removeFromBuilding(cfg.getReplyMessageId(),
                                                       RemovalReason.CANCELLED);
                                }
                            }
                        }
                    }

                    synchronized (_currentlyBuilding) {
                        if (!_repoll) {
                            int delay = LOOP_TIME;
                            try {
                                _currentlyBuilding.wait(delay);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }

                    /* Build-pass spacing: cap how often the loop re-passes.
                     buildComplete notifyAll's the loop on every completion
                     (buildTime > 250ms), so without this floor a cascade
                     cycles near-continuously instead of batching builds.
                     The floor applies even when repolled (tunnel failed):
                     state changes still gate, just not faster than the
                     spacing allows.  Sleep outside the monitor.
                     */
                    long spacingLeft = spacingDelay(_lastBuildPassTime, System.currentTimeMillis());
                    if (spacingLeft > 0) {
                        try {
                            Thread.sleep(spacingLeft);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    _lastBuildPassTime = System.currentTimeMillis();
                }
            } catch (RuntimeException e) {
                _log.log(Log.CRIT, "Catastrophic Tunnel Manager failure", e);
                try {
                    Thread.sleep(LOOP_TIME);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            wanted.clear();
            pools.clear();
        }

        if (_log.shouldInfo()) {
            _log.info("Done building");
        }
    }

    /**
     * <p>Iterate over the 0hop tunnels, running them all inline regardless of how many are allowed.
     *
     * @param wanted the pools wanting builds; zero-hop pools are removed once processed
     * @param allowed the number of builds still permitted this cycle
     * @return number of tunnels allowed after processing these zero hop tunnels (almost always the same as before)
     */
    private int buildZeroHopTunnels(List<TunnelPool> wanted, int allowed) {
        for (Iterator<TunnelPool> iter = wanted.iterator(); iter.hasNext(); ) {
            TunnelPool pool = iter.next();
            if (pool.getSettings().getLength() == 0) {
                PooledTunnelCreatorConfig cfg = pool.configureNewTunnel();
                if (cfg != null) {
                    if (_log.shouldDebug()) {
                        _log.debug("Configuring short tunnel for " + pool + " -> " + cfg);
                    }
                    buildTunnel(cfg);
                    if (cfg.getLength() > 1) {allowed--;} // oops... shouldn't have done that, but hey, it's not that bad...
                    iter.remove();
                } else {
                    if (_log.shouldDebug()) {_log.debug("Configured a NULL tunnel -> Skipping it");}
                }
            }
        }
        return allowed;
    }

    /**
     * <p>Check if the executor is currently running.
     *
     * @return true if running, false otherwise
     */
    public boolean isRunning() {return _isRunning;}

    /**
     * <p>Check if a pool is in backoff due to consecutive build failures.
     * Uses a jittered backoff window (8-16s, centered on {@link #_poolBackoffMs})
     * to prevent synchronized backoff where all pools are skipped in the same
     * cycle.  During collapse (0 usable tunnels), backoff is skipped entirely
     * so collapsed pools get rebuilt immediately instead of waiting.
     * On backoff expiry, resets the failure counter so the pool gets a
     * fresh window of attempts.
     *
     * @param pool the tunnel pool to check
     * @return true if the pool is in backoff
     */
    boolean isPoolInBackoff(TunnelPool pool) {
        long[] state = _poolFailureState.get(pool);
        if (state == null) return false;
        long backoffUntil = state[1];
        if (backoffUntil > 0 && _context.clock().now() < backoffUntil) {
            // During collapse (0 usable tunnels), skip backoff entirely
            // so collapsed pools get rebuilt immediately.  Without this,
            // all pools enter backoff simultaneously after a cascade,
            // causing synchronized starvation.
            if (pool.getUsableTunnelCount() == 0) {
                synchronized (state) {
                    state[0] = 0;
                    state[1] = 0;
                }
                return false;
            }
            return true;
        }
        // Backoff period expired — reset the counter so the pool gets a fresh
        // window of attempts.  Without this, the counter grows unboundedly
        // (timeout handler increments but success never resets because
        // pool.buildComplete(TIMEOUT) already removed the build config,
        // so BuildExecutor.buildComplete(SUCCESS) is never called).
        // synchronized(state) ensures the check-and-reset is atomic —
        // another thread cannot increment state[0] between the outer
        // backoffUntil > 0 read and the reset.
        synchronized (state) {
            if (state[1] > 0) {
                state[0] = 0;
                state[1] = 0;
            }
        }
        return false;
    }

    /**
     * <p>Build a tunnel with the given configuration.
     * Burst builds to different peers freely, but never start a second
     * build request to a first-hop peer that already has a build in flight —
     * stacking requests on one peer floods it and makes the first build
     * answer slower.  Zero-hop tunnels build inline, unguarded.
     * <p>
     * The same guard holds a hop that was sent a request inside {@link
     * #MIN_BUILD_SPACING_MS}. Either way the build is not lost: the pool is
     * asked for the same tunnel behind a different first hop, up to {@link
     * #FIRST_HOP_RESELECT_LIMIT} times, and the build is dropped only when the
     * pool has no other hop to offer. Emergency builds (setBypassPacing) skip
     * the guard, but their dispatch is still recorded against the spacing
     * window.
     * <p>
     * Early ban filtering: checks if the first-hop is banned before
     * dispatching the build, preventing wasted build slots on peers
     * that will reject the request.  Saves 12-18 build slots per minute.
     * <p>
     * Stale build pruning: skips builds that would timeout before being
     * dispatched (queue wait + expected build time &gt; timeout budget),
     * reducing wasted builds that would timeout anyway.
     *
     * @param cfg the tunnel configuration to build
     */
    void buildTunnel(PooledTunnelCreatorConfig cfg) {
        if (_log.shouldDebug()) {
            _log.debug("Build requested: " + cfg + ", building map size: " + _currentlyBuildingMap.size());
        }
        if (cfg.getLength() > 1 && !cfg.isBypassPacing()) {
            // A gated first hop is not a reason to lose the build. The guard says
            // one thing about one peer - it already carries the builds it can take,
            // or it has been failing - and says nothing about the demand behind this
            // config, so ask the pool for the same tunnel over a different first hop. Measured live
            // on 2026-11-25 the guard turned away 86 builds a minute while 61 were
            // attempted, and only 34 of those answered: over half of the router's
            // build demand was discarded for want of a free first hop, out of 2,350
            // eligible peers.
            Set<Hash> gatedHops = null;
            TunnelPool pool = cfg.getTunnelPool();
            for (int attempt = 0;; attempt++) {
                FirstHopGate gate = firstHopGate(cfg, gatedHops);
                GateAction action = gateAction(gate, pool, attempt, FIRST_HOP_RESELECT_LIMIT);
                if (action == GateAction.DISPATCH) {break;}
                if (action == GateAction.DROP) {
                    dropGatedBuild(pool, cfg, gate, gatedHops);
                    return;
                }
                if (gatedHops == null) {
                    gatedHops = new HashSet<>(FIRST_HOP_RESELECT_LIMIT + 1);
                }
                Hash gated = BuildRequestor.getBuildRequestPeer(cfg);
                gatedHops.add(gated);
                // Ask first, then remove: the replacement takes this config's slot
                // in the pool's in-progress list, so the count is net-neutral and no
                // cap-guard that gates on in-progress builds sees a dip or a spike.
                PooledTunnelCreatorConfig retry = pool.configureNewTunnel(false, gatedHops);
                if (retry == null) {
                    // Nothing selectable with those hops excluded - give up on the
                    // build, not just the hop.
                    dropGatedBuild(pool, cfg, gate, gatedHops);
                    return;
                }
                pool.removeInProgress(cfg);
                _context.statManager().addRateData("tunnel.buildPacedReselect", 1);
                if (_log.shouldDebug()) {
                    Hash fresh = BuildRequestor.getBuildRequestPeer(retry);
                    _log.debug("Re-picking a gated first hop -> " + gateReason(gate) +
                               ": [" + gated.toShortBase64() + "] * New hop: " +
                               (fresh != null ? "[" + fresh.toShortBase64() + ']' : "None") +
                               " * Attempts: " + (attempt + 1));
                }
                cfg = retry;
            }
        }

        // Record where the request went, so the next build to this peer inside
        // the spacing window is held by the gate above instead of stacked on top
        // of this one. Emergency builds skip the guard but are still recorded:
        // they are the dispatch a normal build has to space itself against.
        Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
        if (firstHop != null) {
            long now = System.currentTimeMillis();
            _lastDispatchTime.put(firstHop, now);
            // The cap of MAX_BUILDS_PER_FIRST_HOP is an anonymity argument, and an
            // argument that is never measured cannot be checked: nothing on the
            // router said how many of our own builds share one first hop, so a
            // change that quietly raised the sharing would have been invisible.
            // Sampled at the one point that knows the build was really dispatched.
            _context.statManager().addRateData(
                "tunnel.buildFirstHopSharing",
                firstHopSharing(_currentlyBuildingMap.values(), firstHop, cfg));
            if (_lastDispatchTime.size() > STAGGER_TRACK_MAX) {
                // Drop only entries that can no longer suppress anything. The
                // stagger window is milliseconds long, so anything older is
                // dead weight; clearing the whole map instead would silently
                // disable the guard for every hop, including live ones.
                long cutoff = now - MIN_BUILD_SPACING_MS;
                _lastDispatchTime.entrySet().removeIf(e -> e.getValue() < cutoff);
            }
        }

        // Early ban filtering: check if any hop is banned before dispatching.
        // BuildHandler emits buildBanHit when it receives a request for a banned
        // peer, but by then the build slot is wasted.  Checking all hops here
        // (not just the first) saves the slot for a build that could succeed —
        // a banned middle hop causes "Next peer is banned" drops at request time.
        if (cfg.getLength() > 1) {
            Banlist banlist = _context.banlist();
            for (int hop = 0; banlist != null && hop < cfg.getLength(); hop++) {
                Hash peer = cfg.getPeer(hop);
                if (peer != null && banlist.isBanlisted(peer)) {
                    if (_log.shouldDebug()) {
                        _log.debug("Build gated (ban): hop " + hop +
                                   " [" + peer.toShortBase64() +
                                   "] is banned for " + cfg);
                    }
                    _context.statManager().addRateData("tunnel.buildBanFiltered", 1);
                    cfg.getTunnelPool().removeInProgress(cfg);
                    return;
                }
            }
        }

        // Stale build pruning: skip builds that would timeout before being
        // dispatched.  The build's timeout budget is the adaptive timeout;
        // if the build has already consumed more than half of that budget
        // sitting in the queue, it will almost certainly timeout on the wire.
        if (cfg.getLength() > 1) {
            long created = cfg.getConfig(0).getCreation();
            if (created > 0) {
                long elapsed = _context.clock().now() - created;
                long timeoutBudget = calculateAdaptiveTimeout(cfg);
                // Prune if we've used >threshold% of the timeout budget before dispatch
                if (elapsed > (timeoutBudget * _staleBuildThresholdPct / 100)) {
                    if (_log.shouldDebug()) {
                        _log.debug("Build gated (stale) -> Elapsed " + DataHelper.formatDuration(elapsed) + " of the " +
                                  DataHelper.formatDuration(timeoutBudget) + " budget for " + cfg);
                    }
                    _context.statManager().addRateData("tunnel.buildStalePruned", 1);
                    cfg.getTunnelPool().removeInProgress(cfg);
                    return;
                }
            }
        }

        // Fail fast when the first hop has no session. The peer passed selection
        // with a session, but 27% of inbound first hops have lost it by the time
        // the build is dispatched -- and they are not dead: those peers were heard
        // from a median of 10s before expiry, statistically identical to the hops
        // that kept their session. Queuing the request to a peer with no session
        // burns the entire reply budget (15-22s) before it expires, while holding
        // one of only ~3 permitted build slots. Abandoning it frees the slot at
        // once and lets the pool try another candidate.
        if (cfg.getLength() > 1) {
            Hash buildPeer = BuildRequestor.getBuildRequestPeer(cfg);
            if (buildPeer != null && !_context.commSystem().isEstablished(buildPeer)) {
                _context.statManager().addRateData("tunnel.buildNoSession", 1);
                if (_log.shouldDebug()) {
                    _log.debug("Build gated (no session) -> First hop [" +
                               buildPeer.toShortBase64() + "] has no session\n* " + cfg);
                }
                cfg.getTunnelPool().removeInProgress(cfg);
                return;
            }
        }
        long beforeBuild = System.currentTimeMillis();
        if (cfg.getLength() > 1) {
            do {cfg.setReplyMessageId(_context.random().nextLong(I2NPMessage.MAX_ID_VALUE));} // should we allow an ID of 0?
            while (addToBuilding(cfg)); // if a dup, go araound again
            if (_log.shouldDebug()) {
                _log.debug("Build dispatched -> " + cfg.toShortString() +
                           " added to the building map\n* Reply ID: " + cfg.getReplyMessageId() +
                           buildHopList(cfg, _context.routerHash()));
            }
        }
        boolean ok = BuildRequestor.request(_context, cfg, this, _adaptiveFirstHopTimeout);
        if (!ok) {
            if (_log.shouldDebug()) {
                _log.debug("Build dispatch failed -> No request sent for " + cfg.toShortString());
            }
            return;
        }
        if (cfg.getLength() > 1) {
            long buildTime = System.currentTimeMillis() - beforeBuild;
            _context.statManager().addRateData("tunnel.buildRequestTime", buildTime);
        }
        long id = cfg.getReplyMessageId();
        if (id > 0) {
            synchronized (_recentBuildIds) {
                _recentBuildIds.add(id);
                // LinkedHashSet keeps insertion order: trim the oldest, not
                // everything, so wasRecentlyBuilding() still detects late
                // duplicate replies.
                trimFifo(_recentBuildIds, 128);
            }
        }
    }

    /**
     * <p>Why a build was held back because of its first hop, or not held back.
     * <p>The two reasons share a stat counter and used to share one log line, so
     * a peer turned away for repeated failures was reported as "already in
     * flight" — the one measurement that would say whether the pacing guard is
     * too strict or the pool simply has too few usable first hops read as a
     * single undifferentiated 78% gate rate on inbound exploratory pools.
     *
     * @since 0.9.72+
     */
    enum FirstHopGate {
        /** <p>Dispatch normally. */
        NONE,
        /** <p>Another build is already riding this same first hop. */
        IN_FLIGHT,
        /** <p>This peer has failed as a first hop too often recently to try again. */
        RECENT_FAILURE,
        /**
         * <p>A request went to this peer so recently that a second one would
         * stack on top of the first.
         */
        STAGGERED
    }

    /**
     * <p>What to do with a build the first-hop guard held back: try it over
     * another peer, or give up on it.
     *
     * @since 0.9.72+
     */
    enum GateAction {
        /** <p>The hop is clear, send the request. */
        DISPATCH,
        /** <p>Ask the pool for the same tunnel behind a different first hop. */
        RESELECT,
        /** <p>Out of retries, drop the build. */
        DROP
    }

    /**
     * <p>How many times one build may be re-configured over a fresh first hop
     * before it is dropped. Each pass costs a {@code selectPeers()} call and
     * nothing on the network, and every pass excludes the hops it already
     * gated, so the ceiling only stops a pool whose whole candidate set is
     * busy. Measured live on 2026-11-25 the guard fired 45 times a minute
     * against a pool of 2,350 eligible peers, so two passes is ample.
     */
    static final int FIRST_HOP_RESELECT_LIMIT = 2;

    /**
     * <p>Decide what to do with a build whose first hop is gated. A gated hop
     * says one thing about one peer - it is busy or it has been failing - and
     * says nothing about the pool's demand, so the default is to ask for the
     * same tunnel over a different hop. Only a build that has used up its
     * re-selects, or that has no pool to re-select through, is dropped.
     *
     * @param gate why the hop is held back, {@link FirstHopGate#NONE} if it is clear
     * @param pool the pool to re-select through, null if the build has none
     * @param attempt which pass this is, counting from 0
     * @param limit how many re-selections are allowed
     * @return what to do with the build
     */
    static GateAction gateAction(FirstHopGate gate, TunnelPool pool, int attempt, int limit) {
        if (gate == FirstHopGate.NONE) {return GateAction.DISPATCH;}
        return pool != null && attempt < limit ? GateAction.RESELECT : GateAction.DROP;
    }

    /**
     * <p>Give up on a build the first-hop guard would not let through: count it,
     * say why, and take it out of the pool's in-progress list. It never reached
     * the network, so no build timeout will ever fire for it and nothing else
     * will remove it - leaving it there inflates the pool's in-progress count
     * forever and starves every cap-guard that gates on that count.
     *
     * @param pool the build's pool, may be null
     * @param cfg the build being given up on
     * @param gate why its first hop was held back
     * @param gatedHops the hops already tried for this build, may be null
     */
    private void dropGatedBuild(TunnelPool pool, PooledTunnelCreatorConfig cfg,
                                FirstHopGate gate, Set<Hash> gatedHops) {
        // Counted by reason: a build lost to a hop that is busy and one lost to
        // a hop that is silent are different findings, and the pool's own refill
        // rate cannot tell them apart. Measured live on 2026-11-27 the spacing
        // guard alone discarded about 2,500 builds an hour against 4,477
        // dispatched, and none of them were counted at all.
        _context.statManager().addRateData(
            gate == FirstHopGate.STAGGERED ? "tunnel.buildStaggeredOut" : "tunnel.buildPacedOut", 1);
        if (_log.shouldDebug()) {
            logFirstHopGate(gate, cfg, gatedHops != null ? gatedHops.size() : 0);
        }
        if (pool != null) {
            pool.removeInProgress(cfg);
        }
    }

    /**
     * <p>Whether another build request is already in flight whose first hop
     * (the peer the request is dispatched to) matches this config's.
     * Prevents stacking multiple build requests onto a single peer while
     * allowing bursts to different peers.  Emergency builds bypass this via
     * {@link PooledTunnelCreatorConfig#isBypassPacing}.
     * <p>
     * Also skips peers that have recently failed as first hops more than
     * {@link #_firstHopFailureThreshold} times within the cooldown window.
     *
     * @param cfg the prospective build
     * @return true if a build to the same first hop is already in flight
     * or the peer has recently failed repeatedly as first hop
     */
    private boolean hasBuildInFlightToFirstHop(PooledTunnelCreatorConfig cfg) {
        return firstHopGate(cfg) != FirstHopGate.NONE;
    }

    /**
     * <p>Why this build's first hop holds it back.
     *
     * @param cfg the prospective build
     * @return the reason to hold the build, {@link FirstHopGate#NONE} to dispatch it
     * @since 0.9.72+
     */
    private FirstHopGate firstHopGate(PooledTunnelCreatorConfig cfg) {
        return firstHopGate(cfg, null);
    }

    /**
     * <p>Why this build's first hop holds it back, reading the live building map and
     * the dispatch stamps for this config's request target. The rule itself is in
     * {@link #firstHopGateReason(boolean, boolean, int, long, long)}.
     * <p>The hops this build has already been re-selected away from count as busy.
     * Without that, a pool that reuses a recent tunnel's peer sequence - 75% of
     * client builds do - can hand back the hop we just gated, and the walk would
     * dispatch onto it.
     *
     * @param cfg the prospective build
     * @param alreadyTried hops this build has already given up on, may be null
     * @return the reason to hold the build, {@link FirstHopGate#NONE} to dispatch it
     * @since 0.9.72+
     */
    private FirstHopGate firstHopGate(PooledTunnelCreatorConfig cfg, Set<Hash> alreadyTried) {
        Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
        if (firstHop == null) {return FirstHopGate.NONE;}
        return firstHopGateReason(alreadyTried != null && alreadyTried.contains(firstHop),
                                  hasRecentlyFailedAsFirstHop(firstHop),
                                  countBuildsToFirstHop(_currentlyBuildingMap.values(), firstHop, cfg),
                                  lastDispatchTo(firstHop), System.currentTimeMillis());
    }

    /**
     * <p>The pure decision behind {@link #firstHopGate(PooledTunnelCreatorConfig, Set)}:
     * given what is known about one candidate first hop, why a build through it is
     * held back. Package-visible and argument-only so the cap and the spacing
     * window can be pinned without an executor, a building map or a router.
     * <p>A hop already carrying {@link #MAX_BUILDS_PER_FIRST_HOP} builds of ours is
     * held, and a hop that is idle but was sent a request inside {@link
     * #MIN_BUILD_SPACING_MS} is held by the dispatch spacing guard. A hop carrying
     * one build is held by neither - that request is the second the cap allows, and
     * holding it was the pipeline's dominant cost: 87% of the builds this gate held
     * back were held against a hop carrying exactly one build, 506 of them in six
     * minutes while every pool on the router sat in deficit.
     *
     * @param alreadyTried true if this build has already been re-selected away from
     *                     this hop, which means the pool handed it back again
     * @param recentlyFailed true if this hop has failed as a first hop often enough
     *                       recently to be cooling down
     * @param shared builds of ours already in flight to this hop, excluding this one
     * @param lastDispatch ms since the epoch of the last request sent to this hop,
     *                     0 if none
     * @param now the current time in ms
     * @return the reason to hold the build, {@link FirstHopGate#NONE} to dispatch it
     * @since 0.9.72+
     */
    static FirstHopGate firstHopGateReason(boolean alreadyTried, boolean recentlyFailed,
                                           int shared, long lastDispatch, long now) {
        if (alreadyTried) {return FirstHopGate.IN_FLIGHT;}
        if (recentlyFailed) {return FirstHopGate.RECENT_FAILURE;}
        if (shared >= MAX_BUILDS_PER_FIRST_HOP) {return FirstHopGate.IN_FLIGHT;}
        // The spacing guard is about re-hitting a hop whose build just finished. A
        // hop already carrying one build is not idle, and the request that would
        // land on it is the second the cap allows, so spacing does not apply to it.
        if (shared == 0 && staggerHoldMs(lastDispatch, now, MIN_BUILD_SPACING_MS) > 0) {
            return FirstHopGate.STAGGERED;
        }
        return FirstHopGate.NONE;
    }

    /**
     * <p>When a build request was last dispatched to this peer, the timestamp the
     * dispatch spacing guard is measured against.
     *
     * @param firstHop the peer the prospective build would be sent to, not null
     * @return ms since the epoch of that peer's last dispatch, 0 if it never had
     *         one
     * @since 0.9.72+
     */
    private long lastDispatchTo(Hash firstHop) {
        if (firstHop == null) {return 0L;}
        Long last = _lastDispatchTime.get(firstHop);
        return last != null ? last.longValue() : 0L;
    }

    /**
     * <p>Add to {@code into} the first hops a new selection should not choose: every
     * peer already carrying {@link #MAX_BUILDS_PER_FIRST_HOP} builds in flight, and
     * every idle peer sent a build request inside {@link #MIN_BUILD_SPACING_MS}.
     * <p>These are the two reasons {@link #firstHopGate} holds a build back that the
     * pool could have avoided by picking a different hop, and the guard runs after
     * the selection has already been paid for - paid for repeatedly, since the guard
     * fired often enough that the router re-selected more tunnels than it built:
     * 42,521 re-picks against 17,922 recorded build outcomes, counted over the
     * lifetime of the run on 2026-12-03. Asking for those hops up front costs one
     * pass over two small maps and lets the first selection return a free hop.
     * <p>A peer carrying one build is deliberately <b>not</b> in the set, and a peer
     * that carries a build is not held for spacing either - both are cases the guard
     * dispatches, and seeding them kept the pipeline's best-evidenced gateways out
     * of every candidate batch: 8,003 first-hop rejections reading "It already
     * carries another build" in six minutes on a live router.
     * <p>The dispatch guard stays where it is: a hop can gain a build or lose its
     * session between selection and dispatch, and the other {@code
     * configureNewTunnel()} callers - the emergency build, the test job, the
     * replacement path - pass no exclusions at all.
     *
     * @param into the set to add to, the caller's per-batch first-hop exclusions
     * @param inFlight the configs currently awaiting a reply, may be null
     * @param lastDispatch last build-request dispatch per first hop, ms since the
     *                     epoch, may be null
     * @param now the current time in ms
     * @since 0.9.72+
     */
    static void collectBusyFirstHops(Set<Hash> into, Iterable<PooledTunnelCreatorConfig> inFlight,
                                     Map<Hash, Long> lastDispatch, long now) {
        Map<Hash, Integer> inFlightPerHop = new HashMap<>(64);
        if (inFlight != null) {
            for (PooledTunnelCreatorConfig cfg : inFlight) {
                Hash hop = BuildRequestor.getBuildRequestPeer(cfg);
                if (hop != null) {
                    inFlightPerHop.merge(hop, 1, Integer::sum);
                }
            }
        }
        for (Map.Entry<Hash, Integer> entry : inFlightPerHop.entrySet()) {
            if (entry.getValue().intValue() >= MAX_BUILDS_PER_FIRST_HOP) {
                into.add(entry.getKey());
            }
        }
        if (lastDispatch != null) {
            for (Map.Entry<Hash, Long> entry : lastDispatch.entrySet()) {
                Long last = entry.getValue();
                if (last != null &&
                    staggerHoldMs(last.longValue(), now, MIN_BUILD_SPACING_MS) > 0 &&
                    !inFlightPerHop.containsKey(entry.getKey())) {
                    into.add(entry.getKey());
                }
            }
        }
    }

    /**
     * <p>A fresh set of the first hops a new build should not target right now,
     * seeded from the live building map and the dispatch stamps.
     * <p>The dispatch pass seeds its own batch this way; the pool-initiated batches -
     * the deficit pass, the pre-emergency burst - did not, so those builds paid for a
     * peer selection, then hit the dispatch guard and were re-rolled or thrown away.
     * Measured live on 2026-12-24: 387 first-hop re-picks a minute and 156 builds
     * dropped without ever reaching the network, against 253 builds actually sent,
     * and 96% of the gate hits read "Busy hop" - a hop already carrying
     * {@link #MAX_BUILDS_PER_FIRST_HOP} of our builds. Seeding costs one pass over
     * two small maps and lets the first selection return a free hop.
     *
     * @return the hops at the sharing cap or inside the dispatch spacing window,
     *         never null, safe for the caller to add to as its batch chooses hops
     * @since 0.9.72+
     */
    Set<Hash> busyFirstHops() {
        Set<Hash> hops = new HashSet<>(128);
        collectBusyFirstHops(hops, _currentlyBuildingMap.values(), _lastDispatchTime,
                             System.currentTimeMillis());
        return hops;
    }

    /**
     * <p>How many of the builds in flight are riding the same first hop, excluding
     * the build being decided on.
     *
     * @param inFlight the configs currently awaiting a reply
     * @param firstHop the peer the prospective build would be sent to, not null
     * @param self the prospective build, skipped; may be null to count all
     * @return the number of other builds sharing that first hop, 0 if none
     * @since 0.9.72+
     */
    static int countBuildsToFirstHop(Iterable<PooledTunnelCreatorConfig> inFlight, Hash firstHop,
                                     PooledTunnelCreatorConfig self) {
        if (inFlight == null || firstHop == null) {return 0;}
        int count = 0;
        for (PooledTunnelCreatorConfig other : inFlight) {
            if (other == self) {continue;}
            if (firstHop.equals(BuildRequestor.getBuildRequestPeer(other))) {count++;}
        }
        return count;
    }

    /**
     * <p>How many of our own builds ride on one first hop once this build is
     * dispatched - the ones already in flight to it, plus this one.
     * <p>Pure decision, split out of the dispatch path so the bound the first-hop cap
     * exists to hold can be pinned without an executor, a building map or a router.
     *
     * @param inFlight the building map's values, may be null
     * @param firstHop the hop being counted, may be null
     * @param self the build being dispatched: excluded from {@code inFlight} by the
     *             count and added back here
     * @return the builds of ours on that hop including this one, never below 1
     * @since 0.9.72+
     */
    static int firstHopSharing(Iterable<PooledTunnelCreatorConfig> inFlight, Hash firstHop,
                               PooledTunnelCreatorConfig self) {
        return countBuildsToFirstHop(inFlight, firstHop, self) + 1;
    }

    /**
     * <p>Report why a build was held back, naming the first hop and what it already
     * carries, so the gate rate can be attributed to a reason instead of counted
     * as one number.
     * <p>The build is named by its own config, with no label in front of it: that
     * rendering already says "tunnel", and the label spent a line restating the
     * value it introduced - 5,997 of those lines in one 6.85-hour ring window.
     *
     * @param gate the reason returned by {@link #firstHopGate}
     * @param cfg the build that was held back
     * @param hopsTried how many first hops this build was already re-selected
     *                  away from, 0 if it was gated on its first one
     * @since 0.9.72+
     */
    private void logFirstHopGate(FirstHopGate gate, PooledTunnelCreatorConfig cfg, int hopsTried) {
        Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
        String hop = firstHop != null ? "[" + firstHop.toShortBase64() + "]" : "the first hop";
        String tried = hopsTried > 0 ? " * Hops tried: " + hopsTried : "";
        if (gate == FirstHopGate.RECENT_FAILURE) {
            if (_log.shouldDebug())
                _log.debug("Build gated (first hop failures) -> " + hop + " has " +
                           getFirstHopFailureCount(firstHop) + " recent failures" + tried +
                           "\n* " + cfg);
        } else if (gate == FirstHopGate.STAGGERED) {
            long held = staggerHoldMs(lastDispatchTo(firstHop), System.currentTimeMillis(),
                                      MIN_BUILD_SPACING_MS);
            if (_log.shouldDebug())
                _log.debug("Build gated (dispatch spacing) -> A request went to " + hop + " " +
                           DataHelper.formatDuration(MIN_BUILD_SPACING_MS - held) + " ago" + tried +
                           "\n* " + cfg);
        } else {
            int shared = countBuildsToFirstHop(_currentlyBuildingMap.values(), firstHop, cfg);
            if (_log.shouldDebug())
                _log.debug("Build gated (pacing) -> First hop " + hop + " already has a build in flight" +
                           tried + "\n* Builds to it: " + shared + " * " + cfg);
        }
    }

    /**
     * <p>The words for why a first hop held a build, shared by the gate's two log
     * lines so a re-pick and a drop name the same reason.
     *
     * @param gate why the build was held
     * @return a short label for the reason, never null
     * @since 0.9.72+
     */
    private static String gateReason(FirstHopGate gate) {
        switch (gate) {
            case RECENT_FAILURE: return "Failing hop";
            case STAGGERED:      return "Recent dispatch";
            default:             return "Busy hop";
        }
    }

    /**
     * <p>Get the recent first-hop failure count for a peer (for logging).
     *
     * @param hash the peer hash
     * @return the failure count, or 0 if no history
     * @since 0.9.71+
     */
    private int getFirstHopFailureCount(Hash hash) {
        long[] state = _firstHopFailureHistory.get(hash);
        if (state == null) {return 0;}
        synchronized (state) {
            return (int) state[0];
        }
    }

    /**
     * <p>Record a first-hop failure for a given peer hash.  Called from
     * {@link #buildComplete} when a build came back bad and from
     * {@link #handleExpiredBuild} when nobody answered at all - the second is
     * the common case, and the only one the reply path never sees.
     * Uses exponential decay: old failure counts decay over time, so a
     * peer that failed once 10 minutes ago but succeeded since is not
     * penalized.
     *
     * @param hash the first-hop peer identity
     * @since 0.9.71+
     */
    private void recordFirstHopFailure(Hash hash) {
        if (hash == null) {return;}
        long now = _context.clock().now();
        long[] state = _firstHopFailureHistory.computeIfAbsent(hash, k -> new long[2]);
        synchronized (state) {
            // Decay: if last failure was more than cooldown ago, reset count
            if (state[1] > 0 && (now - state[1]) > _firstHopCooldownMs) {
                state[0] = 0;
            }
            state[0]++;
            state[1] = now;
        }
    }

    /**
     * <p>Drop a peer's first-hop failure strikes, because a build through it answered.
     * <p>The expiry scan strikes the hop an unanswered build was dispatched to, and
     * a reply that arrives after that scan contradicts the charge. The ghost mark
     * and the pool backoff are already reversed on the late success; the strike is
     * not, and it is the charge that keeps the peer out of selection afterwards.
     * Measured over 611 minutes: 1,604 replies landed at 24-36s against a 5-20s
     * deadline, each one leaving a strike against a hop that had built the tunnel.
     *
     * @param hash the first-hop peer identity, null clears nothing
     * @return true if a strike record was present and cleared
     * @since 0.9.72+
     */
    boolean clearFirstHopFailure(Hash hash) {
        if (hash == null) {return false;}
        long[] state = _firstHopFailureHistory.get(hash);
        if (state == null) {return false;}
        synchronized (state) {
            if (state[0] <= 0) {return false;}
            state[0] = 0;
            state[1] = _context.clock().now();
            return true;
        }
    }

    /**
     * <p>Undo the first-hop charge a late reply contradicts, and say so.
     * <p>Runs on a successful build whose reply landed after the deadline the
     * expiry scan expired it at. That scan already penalized the contacted hop and
     * counted the build as a timeout; the ghost mark and the pool backoff are
     * reversed by the success path, the strike is not, and the strike is what keeps
     * the hop out of selection afterwards.
     *
     * @param cfg the build that succeeded, its contacted hop is the one to clear
     * @param buildTimeMs how long that build waited for its reply, in ms
     * @since 0.9.72+
     */
    private void clearLateReplyStrike(PooledTunnelCreatorConfig cfg, long buildTimeMs) {
        long deadline = calculateAdaptiveTimeout(cfg, SystemVersion.getCPULoadAvg(), getRttTimeoutFloor());
        if (!replyArrivedLate(buildTimeMs, deadline)) {return;}
        Hash contacted = BuildRequestor.getBuildRequestPeer(cfg);
        if (!clearFirstHopFailure(contacted)) {return;}
        _context.statManager().addRateData("tunnel.buildLateStrikeCleared", 1);
        if (_log.shouldInfo()) {
            _log.info(lateStrikeRow("[" + contacted.toBase64().substring(0, 6) + "]",
                                    cfg.toShortString(), buildTimeMs, deadline));
        }
    }

    /**
     * <p>The row for one strike undone by the reply that contradicted it.
     * <p>The hop is named because the strike is per hop, and the row is the only
     * place the cleared peer appears. The tunnel follows on the continuation line
     * without a "Tunnel:" label - {@code toShortString()} already ends in the word
     * Tunnel, so the label restated the value it introduced.
     * <p>The build's own wait is labelled for what it is. It used to be printed as
     * {@code RTT}, beside the deadline, and both rendered as the same number: the
     * formatter rounds to seconds, and a reply that lands just past its deadline is
     * the common case - 1,604 of them over 611 minutes.
     *
     * @param hop the contacted first hop, in its bracketed six-character form
     * @param tunnel the build that succeeded, from {@code toShortString()}
     * @param buildTimeMs how long the build waited for its reply, in ms
     * @param deadlineMs the deadline that reply arrived after, in ms
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String lateStrikeRow(String hop, String tunnel, long buildTimeMs, long deadlineMs) {
        return "Build answered after its deadline -> Strike cleared on hop " + hop +
               "\n* " + tunnel + " * Answered after: " + DataHelper.formatDuration(buildTimeMs) +
               " * Deadline: " + DataHelper.formatDuration(deadlineMs);
    }

    /**
     * <p>Check whether a peer has recently failed as a first hop as often as its
     * record allows - {@link #_firstHopFailureThreshold} for a peer we know
     * nothing about, fewer for one whose build record already says it does not
     * answer, more for one that does. See {@link #firstHopStrikeThreshold}.
     *
     * @param hash the first-hop peer identity
     * @return true if the peer has exceeded its failure threshold
     * @since 0.9.71+
     */
    boolean hasRecentlyFailedAsFirstHop(Hash hash) {
        if (hash == null) {return false;}
        long[] state = _firstHopFailureHistory.get(hash);
        if (state == null) {return false;}
        // Read the record outside the state lock: it is a different object and the
        // lookup is a map read, not something to hold a lock across.
        ProfileOrganizer po = _context.profileOrganizer();
        PeerProfile prof = po != null ? po.getProfile(hash) : null;
        double score = prof != null ? prof.getBuildAnswerScore() : 0d;
        int samples = prof != null ? prof.getBuildSampleCount() : 0;
        synchronized (state) {
            if (state[1] == 0) {return false;}
            long now = _context.clock().now();
            if ((now - state[1]) > _firstHopCooldownMs) {
                // Expired: prune entry to prevent memory leak
                _firstHopFailureHistory.remove(hash);
                return false;
            }
            return state[0] >= firstHopStrikeThreshold(score, samples, _firstHopFailureThreshold);
        }
    }

    /**
     * <p>Strikes a peer whose build record says it does not answer builds may take
     * as first hop before the gate holds a build back.
     *
     * @since 0.9.72+
     */
    static final int POOR_RECORD_FIRST_HOP_STRIKES = 2;

    /**
     * <p>Extra strikes given to a peer whose build record proves it answers builds.
     *
     * @since 0.9.72+
     */
    static final int PROVEN_RECORD_EXTRA_STRIKES = 3;

    /**
     * <p>How many first-hop failures set a peer aside, scaled by what its build
     * record already says about it.
     * <p>The Tuner's threshold is one number for every peer, so the router proves
     * the same lesson about a peer over and over: 24.6 builds a minute were held
     * by "Failing hop" on 2026-12-05, each one re-learning from zero what the
     * lifetime record in the profile already says.
     * <p>A peer whose record proves it answers builds gets more rope - a bad
     * minute against a hundred good asks is the network, not the peer. A peer
     * whose record says it does not answer needs two strikes, not seven. A peer
     * with no record keeps the configured number: nothing is known against it,
     * and the strikes are how it gets known.
     * <p>Pure decision - no context access, safe for unit tests.
     *
     * @param answerScore confidence-adjusted share of build requests the peer
     *                    answered, see {@code TunnelHistory.getAnswerScore()}
     * @param samples build outcomes on record, 0 when the peer is unknown
     * @param configured the Tuner's threshold, the baseline for an unknown peer
     * @return the strike count that sets the peer aside, at least 1
     * @since 0.9.72+
     */
    static int firstHopStrikeThreshold(double answerScore, int samples, int configured) {
        if (samples <= 0) {return Math.max(1, configured);}
        if (answerScore < TunnelPeerSelector.PROVEN_ANSWER_SCORE_FLOOR) {
            return Math.max(1, Math.min(POOR_RECORD_FIRST_HOP_STRIKES, configured));
        }
        return configured + PROVEN_RECORD_EXTRA_STRIKES;
    }

    /**
     * <p>Prune the first-hop failure history once it has outgrown its cap.
     * An entry older than the cooldown is already ignored by
     * hasRecentlyFailedAsFirstHop(), and the only place it is ever removed is
     * that lookup - so a peer that fails once and then leaves the network is
     * never consulted again and its entry stays for the router's uptime.
     * Within the cap the stale entries are cheap to carry, so nothing is
     * touched and no sweep runs on every pass.
     *
     * @param history the map to prune in place
     * @param now current time in ms
     * @param cooldown the first-hop failure cooldown in ms; an entry last
     *                 written more than this long ago carries nothing usable
     * @param cap the size above which the sweep runs
     * @return the number of entries removed, 0 if the map was within the cap
     * @since 0.9.72+
     */
    static int pruneFirstHopFailures(Map<Hash, long[]> history, long now, long cooldown, int cap) {
        if (history.size() <= cap) {
            return 0;
        }
        int before = history.size();
        history.entrySet().removeIf(e -> {
            long[] state = e.getValue();
            synchronized (state) {
                return now - state[1] > cooldown;
            }
        });
        return before - history.size();
    }

    /**
     * <p>Whether a completed build is worth waking the build loop for. A build that
     * ended faster than {@link #MIN_REPOLL_BUILD_TIME_MS} is the no-network
     * shape - the first-hop fail job fires one of those per request - and waking
     * the loop for each of them burns CPU instead of backing off until the next
     * pass.
     *
     * @param buildTime how long the build took, in milliseconds
     * @return true to remember the completion and wake the build loop
     * @since 0.9.72+
     */
    static boolean shouldRepoll(long buildTime) { return buildTime > MIN_REPOLL_BUILD_TIME_MS; }

    /**
     * <p>Handle a completed tunnel build.
     *
     * @param cfg the tunnel configuration to build
     * @param result the build result (success, failure, etc.)
     * @since 0.9.53 added result parameter
     */
    public void buildComplete(PooledTunnelCreatorConfig cfg, Result result) {
        buildComplete(cfg, result, null);
    }

    /**
     * <p>Handle a completed tunnel build with additional detail.
     *
     * @param cfg the tunnel configuration that completed
     * @param result the build result (success, failure, etc.)
     * @param detail additional detail on the result
     * @since 0.9.53
     */
    public void buildComplete(PooledTunnelCreatorConfig cfg, Result result, String detail) {
        recordBuildDirection(cfg, result);
        // One INFO row per completed build, from whichever class knows most about
        // it. A success is BuildHandler's reply row, which carries the round trip
        // and the message id; a REJECT, BAD_RESPONSE, DUP_ID or TIMEOUT is the
        // pool's throttled row, which counts the repeats; only the results the
        // pool cannot describe - the ones with a reason from the build requestor -
        // are worth a row of their own here. This method used to write two rows
        // for one failed build, and 1,901 success rows repeated the reply row.
        if (detail != null && (result == Result.OTHER_FAILURE || result == Result.NO_TUNNELS ||
                               result == Result.NO_NETDB)) {
            if (_log.shouldInfo()) {
                _log.info("Build failed for " + cfg.toShortString() + " -> " + detail);
            }
        } else if (_log.shouldDebug()) {
            _log.debug("Build " + (result == Result.SUCCESS ? "complete" : "failed") +
                       " for " + cfg.toShortString() + " -> " + result);
        }
        String failureStat = failureStatName(result);
        if (failureStat != null) {
            _context.statManager().addRateData(failureStat, 1);
        }
        cfg.getTunnelPool().buildComplete(cfg, result);
        if (cfg.getLength() > 1) {
            removeFromBuilding(cfg.getReplyMessageId(), RemovalReason.COMPLETED);
        }
        long now = _context.clock().now();
        long buildTime = now - cfg.getConfig(0).getCreation();
        // The wait, for the builds that were actually answered. A timeout's wait is
        // the deadline itself, and a distribution of reply times that contains the
        // deadline cannot be used to test whether the deadline is right - see
        // answersABuild().
        if (answersABuild(result)) {
            _context.statManager().addRateData("tunnel.buildReplyTime", buildTime);
        }
        TunnelPool pool = cfg.getTunnelPool();

        /* Per-pool consecutive failure tracking for backoff.
         On SUCCESS: reset the counter so future failures start fresh.
         On failure: increment counter; if threshold exceeded, set backoff
         timestamp so calculatePairedBuilds() skips this pool temporarily.
         REJECT is excluded — a peer that responds "no" (overloaded, no
         capacity) is fundamentally different from a peer that doesn't
         respond at all (TIMEOUT).  Backoff doesn't fix capacity issues
         and prevents builds for pools that could succeed with a different
         peer selection.
         NO_TUNNELS is excluded too — no paired tunnel is a local resource
         condition, not a peer failure; counting it would push healthy
         pools into backoff during cascades.
         */
        if (result == Result.SUCCESS) {
            _poolFailureState.remove(pool);
            clearLateReplyStrike(cfg, buildTime);
        } else if (countsAsPoolFailure(result)) {
            long[] state = getOrCreatePoolState(pool);
            synchronized (state) {
                if (state[0] < _consecutiveFailureThreshold) {
                    state[0]++;
                }
                if (state[0] >= _consecutiveFailureThreshold) {
                    state[1] = _context.clock().now() + jitteredBackoff();
                    if (_log.shouldDebug()) {
                        _log.debug("Pool backoff engaged after " + (int) state[0] +
                                   " consecutive failures for " + pool);
                    }
                }
            }
        }

        /* Track first-hop success/failure.
         OTHER_FAILURE with buildTime >= 1000 means the build message couldn't
         be delivered to the first hop (TunnelBuildFirstHopFailJob fires after
         ~10s).  Count these as first-hop failures so the adaptive first-hop
         timeout and pool quantity reduction can respond.
         */
        boolean firstHopFailure = (result == Result.OTHER_FAILURE && buildTime >= 1000);
        if (firstHopFailure) {
            if (pool != null)
                pool.incrementBuildTimeout();
            // Record first-hop failure for skip-if-recently-failed logic
            Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
            recordFirstHopFailure(firstHop);
        }
        // Also record TIMEOUT and BAD_RESPONSE as first-hop failures
        // since they indicate the selected first hop could not deliver
        if (result == Result.TIMEOUT || result == Result.BAD_RESPONSE) {
            Hash firstHop = BuildRequestor.getBuildRequestPeer(cfg);
            recordFirstHopFailure(firstHop);
        }

        /* Exclude non-latency failures from adaptive timeout stats.
         - Immediate OTHER_FAILURE (< 50ms): no-paired-tunnel or send errors
         - First-hop failures (OTHER_FAILURE, buildTime >= 1000): unreachable peers
         *   via TunnelBuildFirstHopFailJob
         - TIMEOUT results: the build waited the full adaptive timeout with no
         *   reply.  Including TIMEOUTs in the adaptive calculation ensures
         *   the timeout doesn't decrease below what the network can actually
         *   support.  Excluding them inflates the apparent success rate,
         *   driving the timeout DOWN and causing MORE timeouts (positive
         *   feedback loop).  The adaptive clamp (10-25s) prevents TIMEOUTs
         *   from inflating the timeout beyond reason.
         */
        if (result == Result.SUCCESS ||
            (buildTime >= 50 && !firstHopFailure)) {
            // The latency travels with the success. A reply that arrived after the
            // build was expired still lands here, so the ring sees the true cost of
            // a slow path, not the deadline it missed.
            updateBuildStats(result, cfg.isInbound(), buildTime > 0 ? buildTime : 0,
                             isExploratoryBuild(cfg));
        }
        if (result == Result.SUCCESS) {
            recordFirstHopOutcome(true);
        } else if (result == Result.TIMEOUT || result == Result.BAD_RESPONSE || firstHopFailure) {
            recordFirstHopOutcome(false);
        }

        /* Only wake up the build thread if it took a reasonable amount of time -
         this prevents high CPU usage when there is no network connection
         (via BuildRequestor.TunnelBuildFirstHopFailJob).
         repoll() remembers the completion as well as notifying, because a
         completion that arrives while run2() is in the pass body is not parked
         in wait() to receive it, and the loop would then sit out the full
         LOOP_TIME before it saw that a slot had freed up.
         */
        if (shouldRepoll(buildTime)) {
            repoll();
        } else if (cfg.getLength() > 1 && _log.shouldInfo() && buildTime < 50) {
            _log.info("Build completed fast (" + buildTime + "ms) -> " + cfg.toShortString());
        }
        long expireBefore = now + 10*60*1000L - BuildRequestor.getRequestTimeout(_context);
        if (cfg.getExpiration() <= expireBefore && _log.shouldDebug()) {
            _log.debug("Build completed for expired tunnel -> " + cfg);
        }
        if (result == Result.SUCCESS) {
            _manager.buildComplete(cfg);
            ExpireJob.scheduleExpiration(_context, cfg);

            /* The low-latency flag is no longer written from build time.
             buildTime is the whole build across every hop, and this loop stamped
             it onto every peer in the tunnel, so a fast set of hops marked a
             slow first hop as low latency -- and wrote that to disk. Latency is
             now judged per peer, from the transport's own direct-link RTT,
             recorded by the reachability probe in ProfileOrganizer.noteFirstHopRtt.
             */

            // Record successful tunnel participation for ghost peer detection
            if (_ghostPeerManager != null) {
                Hash selfHash = _context.routerHash();
                for (int i = 0; i < cfg.getLength(); i++) {
                    Hash peer = cfg.getPeer(i);
                    if (peer != null && !peer.equals(selfHash)) {
                        _ghostPeerManager.recordSuccess(peer);
                    }
                }
            }
        }
    }

    /**
     * <p>Check if a tunnel build was recently attempted.
     *
     * @param replyId the reply message ID to check
     * @return true if the build was recently attempted, false otherwise
     */
    public boolean wasRecentlyBuilding(long replyId) {
        synchronized (_recentBuildIds) {
            return _recentBuildIds.contains(replyId);
        }
    }

    /**
     * <p>Trim a FIFO id set to at most {@code max} entries, dropping the oldest
     * (head) entries first.  Insertion order is preserved by the caller.
     *
     * @param ids the id set, held by the caller's monitor
     * @param max the maximum size to keep
     * @since 0.9.71+
     */
    static void trimFifo(Set<Long> ids, int max) {
        while (ids.size() > max) {
            Long oldest = ids.iterator().next();
            ids.remove(oldest);
        }
    }

    /**
     * <p>Signal the executor to repoll for tunnel building opportunities.
     */
    public void repoll() {
        synchronized (_currentlyBuilding) {
            _repoll = true;
            _currentlyBuilding.notifyAll();
        }
    }

    /**
     * <p>Log that a peer did not reply to a tunnel build request.
     *
     * @param cfg  the expired build's config
     * @param peer  hop that was contacted and stayed silent
     */
    private void didNotReply(PooledTunnelCreatorConfig cfg, Hash peer) {
        if (_log.shouldDebug()) {
            _log.debug(unansweredBuildRow(cfg, peer, _context.routerHash()));
        }
    }

    /**
     * <p>The row for a build request that was never answered.
     * <p>
     * The dispatch row names every hop the build was sent through and the reply id
     * it is waiting on; this row names the one hop that stayed silent. Carrying the
     * same two fields here is what joins the two rows: without the reply id and the
     * hop list, an unanswered build could be counted but never traced back to the
     * path it died on, and the only per-path record was the once-a-minute expiry
     * report.
     * <p>The config names the tunnel with no label in front of it - its own
     * rendering ends in the word Tunnel, so a label restated the value.
     *
     * @param cfg the expired build's config, non-null
     * @param peer the hop that was contacted and stayed silent, null when the build
     *             never reached one
     * @param us this router's hash, rendered as {@code [Us]} in the hop list
     * @return the row, with the tunnel and its hops on continuation lines
     * @since 0.9.72+
     */
    static String unansweredBuildRow(PooledTunnelCreatorConfig cfg, Hash peer, Hash us) {
        StringBuilder buf = new StringBuilder(160);
        // A build that never reached a hop has no hop to name, and "No reply from
        // none" reads as a formatting glitch instead of the fact that nothing was
        // contacted at all.
        buf.append("Build request unanswered -> ")
           .append(peer != null ? "No reply from " + PeerLogFormatter.routerHashTag(peer, us)
                                : "No hop was contacted")
           .append("\n* ").append(cfg.toShortString())
           .append(" * Reply ID: ").append(cfg.getReplyMessageId());
        buf.append(buildHopList(cfg, us));
        return buf.toString();
    }

    /**
     * <p>Only do this for non-fallback tunnels.
     * @param cfg the new tunnel configuration to reserve a building slot for
     * @return true if refused because of a duplicate key
     * @since 0.7.12
     */
    private boolean addToBuilding(PooledTunnelCreatorConfig cfg) {
        boolean refused = _currentlyBuildingMap.putIfAbsent(Long.valueOf(cfg.getReplyMessageId()), cfg) != null;
        if (!refused) {
            // Backfill the age the expiry scan depends on. A HopConfig that no
            // caller stamped with setCreation() keeps the -1 its constructor gave
            // it, and the old scan's `created > 0` guard then refused to expire the
            // build at all, so it held a slot for the life of the router.
            HopConfig first = cfg.getConfig(0);
            if (first.getCreation() <= 0) {
                first.setCreation(_context.clock().now());
                _context.statManager().addRateData(STAT_BACKFILLED_CREATION, 1);
            }
        }
        return refused;
    }

    /**
     * <p>Why a build entry is being taken out of the building maps.
     * <p>An entry leaves on four paths, and only one of them is a reply. The rows
     * used to describe every removal that found the entry already claimed by the
     * expiry scan as a "Late build reply", and every on-time removal as "Reply
     * received" - measured live, 68 of those rows in ten minutes against the 13
     * late replies the reply-latency stat counted, because a cancelled build, a
     * build finishing after it was timed out, and our own request reaching us as
     * the endpoint all read the same way.
     *
     * @since 0.9.72+
     */
    enum RemovalReason {
        /** <p>A build reply for this id has just arrived. */
        REPLY,
        /** <p>An inbound build we dispatched reached us as its own endpoint. */
        ENDPOINT_REQUEST,
        /** <p>The build pass cancelled an in-flight build the pool no longer needs. */
        CANCELLED,
        /** <p>{@link #buildComplete} is clearing the entry of a finished build. */
        COMPLETED
    }

    /**
     * <p>This returns the PTCC up to a minute after it 'expired', thus allowing us to
     * still use a tunnel if it was accepted, and to update peer stats.
     * This means that manager.{@link #buildComplete} could be called more than once, and
     * a build can be failed or successful after it was timed out,
     * which will affect the stats and profiles.
     * But that's ok. A peer that rejects slowly gets penalized twice, for example.
     *
     * @param id the build message ID
     * @param reason which of the four paths is removing the entry, so its row can
     *               say what actually happened to it
     * @return ptcc or null
     * @since 0.7.12, the reason parameter added in 0.9.72+
     */
    PooledTunnelCreatorConfig removeFromBuilding(long id, RemovalReason reason) {
        Long key = Long.valueOf(id);
        PooledTunnelCreatorConfig rv;
        boolean late;
        // The same monitor the expiry scan claims under, so one build cannot be
        // claimed as timed out and taken out as answered at the same time.
        synchronized (_currentlyBuilding) {
            rv = _currentlyBuildingMap.remove(key);
            late = rv == null;
            if (late)
                rv = _recentlyBuildingMap.remove(key);
        }
        if (rv != null) {
            long creation = rv.getConfig(0).getCreation();
            // Every reply we see is a sample of how long a reply takes, including
            // one that arrived after its build was given up on - those are the only
            // samples that can show the budget was too short.
            if (reason == RemovalReason.REPLY) {
                recordReplyLatency(_replyLatencies, _replyDirections, _replyWriteIndex,
                                   rv.isInbound(),
                                   creation > 0 ? Math.max(0L, _context.clock().now() - creation) : 0L);
            }
            // Count the late reply whether or not the row is printed: this is the
            // only direct evidence of how long a slow path really takes. A success
            // stat cannot tell a 2s build from a 22s one that missed its deadline
            // and was picked up anyway, and the deadline has to be sized against
            // the second kind. Only a reply is a late reply - the other paths left
            // a build the scan had already charged as a timeout, and counting those
            // would size the reply budget against builds that never answered at all.
            // Skipped when no creation time was ever stamped, since there is nothing
            // to age the reply against.
            if (late && reason == RemovalReason.REPLY && creation > 0) {
                long replyMs = Math.max(0L, _context.clock().now() - creation);
                _context.statManager().addRateData(lateStat(rv), replyMs);
                // Record it in the outcome window as well, as a correction to the timeout
                // this same build already contributed there. The concurrency throttle and
                // the per-pass build budget are both decided from the timeout share of that
                // window, and leaving an answered build in it as a plain timeout makes a
                // deadline miss look like a fabric that is not answering at all.
                updateBuildStats(Result.LATE_ANSWER, rv.isInbound(), 0, isExploratoryBuild(rv));
            }
            // The map holds one entry per build in flight, not a byte count, and it
            // is read after the remove, so it is what is still outstanding once this
            // build has been taken out.
            logRemoval(reason, late, creation, _currentlyBuildingMap.size(), rv);
        }
        return rv;
    }

    /**
     * <p>Writes the row for one removal from the building maps, at the level its
     * {@link #removalLabel} outcome calls for.
     *
     * @param reason which path is removing the entry
     * @param late true when the expiry scan had already given the build up on
     * @param creation when the build was dispatched, or 0 when it never was
     * @param inFlight builds still in the building map, read after the remove
     * @param cfg the build being removed
     * @since 0.9.72+
     */
    private void logRemoval(RemovalReason reason, boolean late, long creation, int inFlight,
                            PooledTunnelCreatorConfig cfg) {
        boolean info = removalIsInfo(reason, late);
        if ((info && !_log.shouldInfo()) || (!info && !_log.shouldDebug())) {
            return;
        }
        long age = creation > 0 ? Math.max(0L, _context.clock().now() - creation) : -1;
        String row = removalRow(reason, late, age, inFlight, cfg);
        if (row == null) {
            return;
        }
        if (info) {
            if (_log.shouldInfo())
                _log.info(row);
        } else {
            if (_log.shouldDebug())
                _log.debug(row);
        }
    }

    /**
     * <p>The event half of the row for one removal - what happened to the build -
     * or null when the removal writes no row at all.
     * <p>A build that leaves the map after the expiry scan gave up on it is the
     * case worth an INFO row, and the words have to say which kind it is: only
     * {@link RemovalReason#REPLY} is a late reply. A build that leaves on time is
     * routine, so it gets a DEBUG row naming what removed it, except on the
     * completion path: {@link #buildComplete} has already written that build's own
     * row, and a second one for the same event is the duplication this method's
     * caller used to produce.
     * <p>These are the event only, with no arrow and no outcome after it. The
     * tunnel the build was for is the outcome, and {@link #removalRow} puts it
     * after the arrow: an "X -> X happened" pair - "Late build reply -> Reply
     * arrived after its deadline" - spends a clause restating the label and pushes
     * the tunnel onto a continuation line of its own.
     *
     * @param reason which path is removing the entry
     * @param late true when the expiry scan had already given the build up on
     * @return the words, ending before the arrow, or null for no row
     * @since 0.9.72+
     */
    static String removalLabel(RemovalReason reason, boolean late) {
        switch (reason) {
            case REPLY:
                return late ? "Late build reply" : "Build reply received";
            case ENDPOINT_REQUEST:
                // "us" is this router, the endpoint of the inbound build it
                // dispatched itself - the one build that answers with its own request.
                return late ? "Request arrived late" : "Request reached us";
            case CANCELLED:
                // The pool only cancels builds it no longer needs once it is over
                // its cap, so "extra" carries the reason and the cap does not
                // need a segment of its own.
                return late ? "Cancelled after its deadline" : "Cancelled extra build";
            default:
                // COMPLETED. On time, buildComplete() wrote the row. Late, the build
                // finished after being counted as a timeout, which that row does not
                // say, so this one does.
                return late ? "Build finished after its deadline" : null;
        }
    }

    /**
     * <p>Whether one removal's row is an INFO row. A removal that is not the
     * expected outcome of its own path - anything the expiry scan got to first,
     * and a cancellation, which is the router deciding to drop a build it already
     * paid for - is worth the console. The rest are routine and stay at DEBUG.
     *
     * @param reason which path is removing the entry
     * @param late true when the expiry scan had already given the build up on
     * @return true for the INFO level, false for DEBUG
     * @since 0.9.72+
     */
    static boolean removalIsInfo(RemovalReason reason, boolean late) {
        return late || reason == RemovalReason.CANCELLED;
    }

    /**
     * <p>The whole row for one removal, on one line, or null when it writes none.
     * <p>The tunnel the build was for goes straight after the arrow, in the short
     * form {@link net.i2p.router.tunnel.TunnelCreatorConfig#toShortString()} gives:
     * the full {@link Object#toString()} adds a gateway and hop list of its own at
     * INFO level, and a row that names the tunnel twice is the duplication this
     * method's caller used to write on a second line.
     * <p>The measurement is the build's age at removal: a round trip for a reply,
     * and how long the build had been in flight for the paths that are not replies,
     * where calling it an RTT would claim a reply that never came. Omitted when the
     * build was never dispatched, since there is nothing to age it against.
     *
     * @param reason which path is removing the entry
     * @param late true when the expiry scan had already given the build up on
     * @param age ms the build had been in flight, or -1 when it was never dispatched
     * @param inFlight builds still in the building map
     * @param cfg the build being removed
     * @return the row text, on one line, or null for no row
     * @since 0.9.72+
     */
    static String removalRow(RemovalReason reason, boolean late, long age, int inFlight,
                             PooledTunnelCreatorConfig cfg) {
        String label = removalLabel(reason, late);
        if (label == null) {
            return null;
        }
        StringBuilder buf = new StringBuilder(label.length() + 72);
        buf.append(label).append(" -> ").append(cfg.toShortString());
        if (age >= 0) {
            buf.append(" * ").append(reason == RemovalReason.REPLY ? "RTT" : "Age")
               .append(": ").append(DataHelper.formatDuration(age));
        }
        if (!late) {
            buf.append(" * Builds in flight: ").append(inFlight);
        }
        return buf.toString();
    }

    /**
     * <p>The late-reply stat for this build's direction. Exploratory and client builds
     * are diagnosed separately and their budgets differ by the outbound reply-path
     * surcharge, so one combined late count would hide which of the two paths is
     * answering after its deadline.
     *
     * @param cfg the build whose reply arrived after it was expired
     * @return {@link #STAT_LATE_EXPLORATORY} for an exploratory build,
     *         {@link #STAT_LATE_CLIENT} for a client build
     * @since 0.9.72+
     */
    static String lateStat(PooledTunnelCreatorConfig cfg) {
        return isExploratoryBuild(cfg) ? STAT_LATE_EXPLORATORY : STAT_LATE_CLIENT;
    }

    /**
     * <p>Claim one expired build: take this exact entry out of the building map and
     * park it in the recently-building map, as one step.
     * <p>
     * The reply thread removes the same entry from the other direction, and the
     * expiry scan reaches a config through a weakly consistent iterator, so the
     * entry can be gone by the time the scan gets to it. Claiming rather than
     * assuming is what keeps the two from both winning: a build that joined must
     * not also pay a timeout - the contacted hop cooled down and penalized for a
     * tunnel that actually built - and the scan's put must not resurrect an entry
     * the reply thread had already taken out of both maps, where it then sat until
     * the ten-minute sweep and made wasRecentlyBuilding() answer for a success.
     * <p>
     * A reply id already in the recently-building map is counted, not a veto: the
     * eviction still happens.
     *
     * @param key the build's reply message id
     * @param cfg the config the scan found past its deadline
     * @return true if this exact entry was still in the building map and is now in
     *         the recently-building map; false if the reply thread got there first
     * @since 0.9.72+
     */
    boolean claimExpiredBuild(Long key, PooledTunnelCreatorConfig cfg) {
        synchronized (_currentlyBuilding) {
            if (!_currentlyBuildingMap.remove(key, cfg))
                return false;
            if (_recentlyBuildingMap.putIfAbsent(key, cfg) != null)
                _context.statManager().addRateData(STAT_EXPIRE_ID_COLLISION, 1);
            return true;
        }
    }

    /**
     * <p>Work out which pools want a build this pass and queue one entry per build they
     * want.
     * <p>Pools are visited in urgency order - collapsed first, then near-collapse - so
     * a healthy pool early in the list cannot take the slots a collapsed pool needs.
     * Each pool's request is capped by its own target, by the test queue's free slots,
     * and by its direction's proportional share of its destination's budget.
     * <p>The tally is a side output because the reasons only exist here: by the time the
     * dispatch loop reads the wanted list, every entry looks the same and a pool
     * replacing tunnels that expire on schedule is indistinguishable from one that has
     * lost all of them - which is the distinction the pass's 3.4x oversubscription
     * turns on.
     *
     * @param pools every live pool, in any order
     * @param wanted cleared and refilled by this call, one entry per build wanted
     * @param demand cleared and refilled with why those builds were wanted, indexed by
     *               the {@code DEMAND_*} constants
     */
    private void calculatePairedBuilds(List<TunnelPool> pools, List<TunnelPool> wanted,
                                       int[] demand) {
        long now = _context.clock().now();
        if (demand != null) {Arrays.fill(demand, 0);}

        /* Pre-collect per-direction targets for paired destinations.
         Used for proportional build allocation so one direction of a pair
         can't cannibalize the other's share of the build pool.
         */
        Map<Hash, int[]> pairTargets = collectPairTargets(pools);

        // Track per-direction builds requested in this iteration for capping
        Map<Hash, int[]> pairRequested = new HashMap<>(pools.size());

        // Sort pools by urgency: collapsed (0 usable) first, then near-collapse
        // (1-2 usable), then the rest.  Without this, a healthy pool early in the
        // list consumes build slots (or triggers the proportional cap) before a
        // collapsed pool later in the list gets any.
        // Snapshot scores before sorting to avoid TimSort crash from concurrent
        // state changes (usableTunnelCount can change mid-sort).
        List<TunnelPool> sorted = new ArrayList<>(pools);
        int ss = sorted.size();
        Object[][] scored2 = new Object[ss][2];
        for (int si = 0; si < ss; si++) {
            TunnelPool p = sorted.get(si);
            scored2[si][0] = computeUrgencyScore(p.getUsableTunnelCount(),
                                                 Math.max(2, p.getSettings().getTotalQuantity()));
            scored2[si][1] = p;
        }
        Arrays.sort(scored2, SCORE_COMPARATOR);
        for (int si = 0; si < ss; si++) {
            sorted.set(si, (TunnelPool) scored2[si][1]);
        }

        for (TunnelPool pool : sorted) {
            if (!pool.isAlive()) {continue;}

            String nickname = pool.getSettings().getDestinationNickname();
            boolean isPing = nickname != null && nickname.startsWith("Ping");

            // Ping and zero-hop pools keep their configured quantity; all
            // others hold at least 2 tunnels per direction so a single
            // failure can't empty the pool or starve the LeaseSet.
            int target = effectiveTarget(_context, pool.getSettings(),
                                         isPing || pool.getSettings().isZeroHop());

            List<TunnelInfo> tunnels = pool.listTunnels();

            ExpiryBuckets buckets = countExpiryBuckets(tunnels, now);

            int inProgress = pool.getInProgressCount();
            int remainingWanted = target - buckets.expireLater;
            // Zero-hop tunnels never satisfy demand in multi-hop pools: they
            // stay in fallbackCount so replacement builds are prioritized.
            // Only pools explicitly configured as zero-hop credit their
            // fallbacks, since there a length-1 tunnel IS the product.
            if (pool.getSettings().isZeroHop()) remainingWanted -= buckets.fallbackCount;

            /* Walk through urgency windows, counting what's covered by later-expiring tunnels.
             This uses ALL tunnels (including FAILING) so retained tunnels fill the deficit
             and prevent unnecessary builds.
             */
            for (int i = 0; i < buckets.expire330s && remainingWanted > 0; i++) remainingWanted--;
            for (int i = 0; i < buckets.expire270s && remainingWanted > 0; i++) remainingWanted--;
            for (int i = 0; i < buckets.expire210s && remainingWanted > 0; i++) remainingWanted--;
            for (int i = 0; i < buckets.expire150s && remainingWanted > 0; i++) remainingWanted--;
            for (int i = 0; i < buckets.expire90s && remainingWanted > 0; i++) remainingWanted--;
            for (int i = 0; i < buckets.expire30s && remainingWanted > 0; i++) remainingWanted--;

            int builds;
            /* Check if pool is critically low on GOOD tunnels before entering
             build calculation. Critical pools bypass the GOOD_DEFICIT_THROTTLE_MS
             and test queue cap so replacement builds don't lag behind expiry.
             */
            int activeCount = pool.getActiveTunnelCount();
            boolean isCritical = !isPing && (activeCount == 0 || (activeCount < target && activeCount <= 2));
            // A zero-hop fallback in a multi-hop-configured pool is an
            // emergency: it provides no anonymity and must be replaced as
            // fast as possible, bypassing budget/cap gating like a critical
            // pool. Replacement demand for it is added after the normal
            // build calculation below.
            boolean zeroEmergency = isZeroHopEmergency(pool);
            /* Don't overbuild when we already have untested tunnels queued for testing.
             If enough pending tunnels are waiting for test results to cover the target,
             let those complete before building more. Otherwise we pile up untested tunnels
             faster than the test queue can process them (25/2, 40/2).
             */
            if (isCritical) {
                int needed = target - activeCount;
                /* When there are zero GOOD tunnels, always treat as critical
                 regardless of testing count. Testing tunnels are UNTESTED
                 and may never complete if the TestJob queue is saturated —
                 waiting for them allows the pool to drain to zero.
                 */
                if (activeCount > 0 && pool.getTestingTunnelCount() >= needed) {
                    isCritical = false;
                }
            }
            // Count usable tunnels the same way the add path enforces its cap, so
            // this pass cannot ask for a build the door will refuse.
            int usableCount = 0;
            for (TunnelInfo ti : tunnels) {
                if (TunnelPool.isUsableTunnel(ti)) {usableCount++;}
            }

            if (remainingWanted > 0) {
                /* Deficit — build just enough to fill the gap; the
                 60s loop catches subsequent needs and ensureSufficientTunnels
                 covers event-driven fills between loops.
                 */
                builds = buckets.expire330s + buckets.expire270s + buckets.expire210s + buckets.expire150s + buckets.expire90s + buckets.expire30s + remainingWanted;
            } else {
                /* At capacity — skip proactive building, addTunnel() would reject.
                 Only deficit builds (above) bypass this check since they fill
                 an actual shortage and the cap handles overflow.
                 The ceiling is the pool's own, not this pass's target plus a
                 hard-coded 2: the pass's target carries a Tuner-set buffer of its
                 own, while the door's ceiling moves with the replacement buffer the
                 build success rate sets and the spare sustained timeouts earn. A
                 pool the pass thought had room filled up and refused what landed.
                 */
                if (usableCount >= pool.getMaxUsableTunnels()) {
                    continue;
                }
                /* Sufficient count — proactively replace GOOD tunnels approaching expiry.
                 Start at 330s (5.5 min) so replacements have time to build before originals
                 expire at 660s (11 min). FAILING tunnels are NOT proactively replaced —
                 they stay until near-expiry (handled by ensureSufficientTunnels) or
                 natural expiry. This prevents build-spam when all tunnels are FAILING.
                 BUT: if there aren't enough GOOD tunnels to meet the target, build replacements
                 so the pool doesn't get stuck with 0 GOOD tunnels.
                 Without this, when all tunnels are FAILING the pool has zero viable tunnels but
                 doesn't trigger builds (numerical deficit is satisfied by FAILING tunnels).
                 */
                builds = Math.min(buckets.goodExpire330s + buckets.goodExpire270s + buckets.goodExpire210s, target);
                int goodDeficit = target - buckets.goodExpireLater;
                if (goodDeficit > 0) {
                    /* Don't build when untested tunnels can cover the deficit.
                     UNTESTED tunnels are recently built and awaiting testing —
                     building more just piles up untested tunnels faster than
                     the test queue can process them.
                     */
                    int untestedCount = 0;
                    for (TunnelInfo ti : tunnels) {
                        if (ti.getTestStatus() == TunnelTestStatus.UNTESTED) {
                            untestedCount++;
                        }
                    }
                    if (untestedCount < goodDeficit) {
                        if (isCritical) {
                            builds += goodDeficit;
                        } else {
                            long nowMs = System.currentTimeMillis();
                            Long lastRebuild = _lastRebuildTime.get(pool);
                            if (lastRebuild == null || nowMs - lastRebuild >= getGoodDeficitThrottle(_context)) {
                                builds += goodDeficit;
                                _lastRebuildTime.put(pool, nowMs);
                            }
                        }
                    }
                }
            }

            /* Proactive latency improvement: when GOOD tunnels have high average
             latency, build replacements to get lower-latency candidates for
             the next LeaseSet publication.  Only when the pool isn't critical
             (has at least some GOOD tunnels) — capacity takes priority.
             */
            if (buckets.goodCount > 0 && !isCritical) {
                long avgLatency = buckets.totalLatency / buckets.goodCount;
                int latencyThreshold = _context.getProperty("router.latencyBuildThreshold", 1500);
                if (avgLatency > latencyThreshold) {
                    int excess = (int)((avgLatency - latencyThreshold) / 500);
                    int latencyBuilds = Math.min(excess, target);
                    if (latencyBuilds > 0) {
                        builds += latencyBuilds;
                    }
                }
            }

            /* Always subtract inProgress to prevent overbuilding.
             Critical pools (0 active) get a minimum of 1 build via the
             EMERGENCY path in ensureSufficientTunnels(), so they don't need
             the bypass here.  The old bypass caused 300+ excess cancellations
             per session: calculatePairedBuilds would fire builds ignoring
             in-flight count, then cancelExcessInProgress would immediately
             trim them, wasting build slots.
             */
            builds -= inProgress;
            // Zero-hop emergency floor: one replacement build per fallback
            // tunnel per pass, ahead of any cap or budget arithmetic — the
            // placeholders must cycle out as fast as selection allows.
            if (zeroEmergency) {
                builds = Math.max(builds, pool.countZeroHopFallbacks());
            }
            if (builds <= 0) continue;

            /* Cap at 2x target to prevent overbuilding.
             When test queue is saturated (>80% full), also cap builds per pool
             so we don't pile up untested tunnels faster than they can be tested.
             Each free test slot supports ~2 concurrent builds.
             Critical pools (low GOOD count) bypass the test queue cap — they need
             builds regardless. Emergency test priority in TestJob.shouldSchedule()
             ensures new tunnels get tested ASAP.
             */
            int maxBuilds = Math.max(target * 2, 2);
            if (builds > maxBuilds) builds = maxBuilds;
            if (!isCritical && !zeroEmergency) {
                int testJobs = TestJob.getCurrentTestJobCount();
                int maxTestJobs = TestJob.getMaxTestJobs();
                if (testJobs > maxTestJobs * 4 / 5) {
                    int free = Math.max(maxTestJobs - testJobs, 0);
                    int maxByTestCap = Math.max(free * 2, 1);
                    if (builds > maxByTestCap) builds = maxByTestCap;
                }
            }

            /* Proportional per-direction cap for paired pools.
             When both directions of a pair are building, the pair's combined
             per-iteration budget is maxBuilds (the per-pool cap). Each direction
             gets its proportional share by target ratio, preventing one direction
             from cannibalizing the build pool and starving the other.
             Exception: collapsed pools (0 active) bypass the cap — a dead pool
             needs all the builds it can get regardless of what the healthy
             direction has.
             */
            Hash dest = pool.getSettings().getDestination();
            if (dest != null && activeCount > 0 && !zeroEmergency) {
                int[] pt = pairTargets.get(dest);
                if (pt != null && pt[0] > 0 && pt[1] > 0) {
                    int totalTarget = pt[0] + pt[1];
                    int myQty = pool.getSettings().isInbound() ? pt[0] : pt[1];
                    // Pair budget = max of both directions' per-pool maxBuilds
                    int pairBudget = Math.max(maxBuilds, Math.max(pt[0], pt[1]) * 2);
                    int dirCap = Math.max(1, pairBudget * myQty / totalTarget);
                    int[] pr = pairRequested.get(dest);
                    if (pr == null) {
                        pr = new int[2]; // [inboundUsed, outboundUsed]
                        pairRequested.put(dest, pr);
                    }
                    int dirUsed = pool.getSettings().isInbound() ? pr[0] : pr[1];
                    int remaining = dirCap - dirUsed;
                    if (builds > remaining) {
                        builds = Math.max(remaining, 0);
                    }
                    if (pool.getSettings().isInbound()) {
                        pr[0] += builds;
                    } else {
                        pr[1] += builds;
                    }
                }
            }

            for (int i = 0; i < builds; i++) {
                wanted.add(pool);
            }
            noteBuildDemand(demand, activeCount == 0, zeroEmergency, remainingWanted > 0, builds);
        }
    }

    /**
     * <p>Collect per-direction build quantity targets for paired destinations,
     * used by the proportional per-direction cap in calculatePairedBuilds().
     * For each destination the inbound and outbound quantities are the maxima
     * of the quantities configured on the pools for that direction, so a pair
     * with asymmetric quantities (e.g. 4 inbound / 2 outbound) splits the
     * build budget proportionally instead of 50/50.
     *
     * @param pools pools to scan; dead pools and pools without a destination
     *              are skipped
     * @return destination -&gt; int[2] {inboundQty, outboundQty}, never null
     * @since 0.9.71+
     */
    static Map<Hash, int[]> collectPairTargets(List<TunnelPool> pools) {
        Map<Hash, int[]> pairTargets = new HashMap<>(pools.size());
        for (TunnelPool p : pools) {
            if (!p.isAlive()) continue;
            Hash dest = p.getSettings().getDestination();
            if (dest == null) continue;
            int qty = p.getSettings().getTotalQuantity();
            int[] dirs = pairTargets.get(dest);
            if (dirs == null) {
                dirs = new int[2]; // [inboundQty, outboundQty]
                pairTargets.put(dest, dirs);
            }
            if (p.getSettings().isInbound()) {
                if (dirs[0] == 0 || qty > dirs[0]) dirs[0] = qty;
            } else {
                if (dirs[1] == 0 || qty > dirs[1]) dirs[1] = qty;
            }
        }
        return pairTargets;
    }

    /**
     * <p>Urgency score used to sort pools before build allocation, so a
     * collapsed or near-collapse pool earlier in the list cannot consume
     * build slots (or trigger the proportional cap) before an urgent pool
     * later in the list gets any.  Scores are tiered far apart on purpose:
     * 0 usable tunnels (1 &lt;&lt; 20) outrank 1-2 usable (1 &lt;&lt; 16) which outrank
     * any numerical deficit, so the sort order is stable regardless of
     * configured quantities.
     *
     * @param usableCount current usable tunnel count of the pool
     * @param target minimum desired tunnel count (already clamped to &gt;= 2)
     * @return urgency score; larger sorts earlier
     * @since 0.9.71+
     */
    static int computeUrgencyScore(int usableCount, int target) {
        if (usableCount == 0) {return 1 << 20;}
        else if (usableCount <= 2) {return 1 << 16;}
        else {return Math.max(0, target - usableCount);}
    }

    /**
     * <p>Count a pool's tunnels into cumulative expiry-window buckets.
     * Tunnels at or below one window boundary fall into that window (and no
     * later one), so expire30s is "expires within 30s", expire90s is
     * "within 90s but not 30s", and so on. ExpireLater covers everything
     * beyond 330s.  Each bucket has a GOOD-only twin (good status and at
     * most 1 consecutive failure) used for proactive replacement, plus
     * aggregates: zero-hop fallback count, GOOD count and their total
     * latency.
     * <p>
     * Length-1 tunnels always land in fallbackCount and never fill the
     * expiry buckets, so pools that don't explicitly request zero-hop
     * tunnels keep building replacements until the fallback is gone.
     *
     * @param tunnels tunnels of one pool, never null
     * @param now current time, used to compute time-to-expiry
     * @return bucket counts, never null
     * @since 0.9.71+
     */
    static ExpiryBuckets countExpiryBuckets(List<TunnelInfo> tunnels, long now) {
        int fallbackCount = 0;
        int expire30s = 0;
        int expire90s = 0;
        int expire150s = 0;
        int expire210s = 0;
        int expire270s = 0;
        int expire330s = 0;
        int expireLater = 0;
        int goodExpire30s = 0;
        int goodExpire90s = 0;
        int goodExpire150s = 0;
        int goodExpire210s = 0;
        int goodExpire270s = 0;
        int goodExpire330s = 0;
        int goodExpireLater = 0;
        int goodCount = 0;
        long totalLatency = 0;

        for (TunnelInfo info : tunnels) {
            // Length-1 tunnels are fallbacks, never demand-satisfiers: route
            // them to fallbackCount regardless of pool settings so pools that
            // don't explicitly request zero-hop keep replacing them
            if (info.getLength() <= 1) {
                fallbackCount++;
                continue;
            }

            /* Skip completely dead tunnels — they'll be removed by ExpireJob
             and must NOT fill the deficit or they'll block replacement builds.
             */
            if (info.getTunnelFailed() || info.getConsecutiveFailures() > 3) {continue;}
            boolean isGood = info.getTestStatus() == TunnelTestStatus.GOOD &&
                             info.getConsecutiveFailures() <= 1;
            if (isGood) {
                goodCount++;
                int lat = TunnelPool.getTunnelAvgLatency(info);
                if (lat > 0) totalLatency += lat;
            }
            long timeToExpire = info.getExpiration() - now;
            if (timeToExpire <= 0) {
                expire30s++;
                if (isGood) goodExpire30s++;
            } else if (timeToExpire <= 30*1000) {
                expire30s++;
                if (isGood) goodExpire30s++;
            } else if (timeToExpire <= 90*1000) {
                expire90s++;
                if (isGood) goodExpire90s++;
            } else if (timeToExpire <= 150*1000) {
                expire150s++;
                if (isGood) goodExpire150s++;
            } else if (timeToExpire <= 210*1000) {
                expire210s++;
                if (isGood) goodExpire210s++;
            } else if (timeToExpire <= 270*1000) {
                expire270s++;
                if (isGood) goodExpire270s++;
            } else if (timeToExpire <= 330*1000) {
                expire330s++;
                if (isGood) goodExpire330s++;
            } else {
                expireLater++;
                if (isGood) goodExpireLater++;
            }
        }
        return new ExpiryBuckets(fallbackCount, expire30s, expire90s, expire150s, expire210s, expire270s,
                                 expire330s, expireLater, goodExpire30s, goodExpire90s, goodExpire150s,
                                 goodExpire210s, goodExpire270s, goodExpire330s, goodExpireLater,
                                 goodCount, totalLatency);
    }

    /**
     * <p>Immutable result of {@link BuildExecutor#countExpiryBuckets(List, long)}.
     */
    static class ExpiryBuckets {
        /** <p>Zero-hop fallback tunnels, which never fill a deficit. */
        public final int fallbackCount;
        /**
         * <p>Tunnels per expiry window, cumulative: {@code expire30s} covers the
         * already-expired through 30s out, each later field the band above the
         * previous one, and {@code expireLater} everything beyond 330s.
         */
        public final int expire30s, expire90s, expire150s, expire210s, expire270s, expire330s, expireLater;
        /**
         * <p>GOOD-status subsets of the matching expiry window above, in the same
         * order, for proactive replacement.
         */
        public final int goodExpire30s, goodExpire90s, goodExpire150s, goodExpire210s, goodExpire270s,
                         goodExpire330s, goodExpireLater;
        /**  <p>GOOD-status tunnels across every expiry window, fallbacks excluded.  */
        public final int goodCount;
        /**  <p>Summed average latency of the GOOD tunnels, in milliseconds.  */
        public final long totalLatency;

        /**
         * <p>Assign the bucket counts; see {@link #countExpiryBuckets} for how they are derived.
         * @param fallbackCount  zero-hop fallback tunnels, which never fill a deficit
         * @param expire30s  tunnels already expired or expiring within 30s of now
         * @param expire90s  tunnels expiring after 30s but within 90s
         * @param expire150s  tunnels expiring after 90s but within 150s
         * @param expire210s  tunnels expiring after 150s but within 210s
         * @param expire270s  tunnels expiring after 210s but within 270s
         * @param expire330s  tunnels expiring after 270s but within 330s
         * @param expireLater  tunnels expiring more than 330s out
         * @param goodExpire30s  GOOD-status tunnels within 30s of expiry
         * @param goodExpire90s  GOOD-status tunnels expiring after 30s but within 90s
         * @param goodExpire150s  GOOD-status tunnels expiring after 90s but within 150s
         * @param goodExpire210s  GOOD-status tunnels expiring after 150s but within 210s
         * @param goodExpire270s  GOOD-status tunnels expiring after 210s but within 270s
         * @param goodExpire330s  GOOD-status tunnels expiring after 270s but within 330s
         * @param goodExpireLater  GOOD-status tunnels expiring more than 330s out
         * @param goodCount  GOOD-status tunnels across every expiry window
         * @param totalLatency  summed average latency of the GOOD tunnels, in milliseconds
         */
        ExpiryBuckets(int fallbackCount, int expire30s, int expire90s, int expire150s, int expire210s,
                      int expire270s, int expire330s, int expireLater, int goodExpire30s, int goodExpire90s,
                      int goodExpire150s, int goodExpire210s, int goodExpire270s, int goodExpire330s,
                      int goodExpireLater, int goodCount, long totalLatency) {
            this.fallbackCount = fallbackCount;
            this.expire30s = expire30s;
            this.expire90s = expire90s;
            this.expire150s = expire150s;
            this.expire210s = expire210s;
            this.expire270s = expire270s;
            this.expire330s = expire330s;
            this.expireLater = expireLater;
            this.goodExpire30s = goodExpire30s;
            this.goodExpire90s = goodExpire90s;
            this.goodExpire150s = goodExpire150s;
            this.goodExpire210s = goodExpire210s;
            this.goodExpire270s = goodExpire270s;
            this.goodExpire330s = goodExpire330s;
            this.goodExpireLater = goodExpireLater;
            this.goodCount = goodCount;
            this.totalLatency = totalLatency;
        }
    }

}
