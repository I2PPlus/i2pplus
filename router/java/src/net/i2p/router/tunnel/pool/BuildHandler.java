package net.i2p.router.tunnel.pool;

import static net.i2p.router.tunnel.pool.BuildExecutor.Result.*;

import net.i2p.router.tunnel.pool.BuildExecutor.RemovalReason;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.crypto.EncType;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.DataHelper;
import net.i2p.data.EmptyProperties;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.BuildRequestRecord;
import net.i2p.data.i2np.BuildResponseRecord;
import net.i2p.data.i2np.EncryptedBuildRecord;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.ShortTunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessageBase;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.i2np.VariableTunnelBuildMessage;
import net.i2p.data.i2np.VariableTunnelBuildReplyMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.HandlerJobBuilder;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterThrottleImpl;
import net.i2p.router.networkdb.kademlia.MessageWrapper;
import net.i2p.router.peermanager.TunnelHistory;
import net.i2p.router.BanLogger;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.util.CDQEntry;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>Handle the received tunnel build message requests and replies,
 * including sending responses and updating tunnel lists.
 */
public class BuildHandler implements Runnable {
    /** <p>The router running these tunnels. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The tunnel pools the built tunnels join. */
    private final TunnelPoolManager _manager;
    /** <p>Executor running the build requests. */
    private final BuildExecutor _exec;
    /** <p>Job handling inbound build requests. */
    private final Job _buildMessageHandlerJob;
    /** <p>Job handling inbound build replies. */
    private final Job _buildReplyMessageHandlerJob;
    /** <p>Queue of received build messages. */
    private final BlockingQueue<BuildMessageState> _inboundBuildMessages;
    /** <p>Thread draining that queue. */
    private final BuildMessageProcessor _processor;
    /** <p>Throttles inbound build requests under load. */
    private final RequestThrottler _requestThrottler;
    /** <p>Throttles transit participation under load. */
    private final ParticipatingThrottler _throttler;
    /** <p>Matches build replies to the requests they answer. */
    private final BuildReplyHandler _buildReplyHandler;
    /** <p>Monitor expiring idle tunnels. */
    private final IdleTunnelMonitor _idleTunnelMonitor;
    /** <p>Logger for peers banned by build handling. */
    private final BanLogger _banLogger;
    /**
     * <p>Distinct next-hop keys currently being resolved, each carrying the
     * refcount of build requests waiting on it. Slots count KEYS, not
     * requests: N builds missing the same hop attach to one shared search,
     * because the netdb coalesces duplicate lookups into a single network
     * round trip.
     */
    private final ConcurrentHashMap<Hash, AtomicInteger> _lookupKeys = new ConcurrentHashMap<>(32);
    /**
     * <p>Next hops whose lookup just failed, each carrying when that failure
     * happened. See {@link #NEXT_HOP_FAIL_HOLD_MS} for why a recent failure is
     * kept at all, and {@link #LOOKUP_FAIL_MAX} for what bounds the map.
     */
    private final ConcurrentHashMap<Hash, Long> _lookupFailedAt = new ConcurrentHashMap<>(64);
    /** <p>FIFO of deferred lookups waiting for a concurrent-lookup slot. */
    private final ConcurrentLinkedDeque<PendingLookup> _pendingLookups = new ConcurrentLinkedDeque<>();
    /** <p>Lock serializing handler startup. */
    private final Object _startupLock = new Object();
    /** <p>Which exploratory tunnels exist, if any. */
    private ExplState _explState = ExplState.NONE; // NOSONAR S1170
    /** <p>Oldest peer version that honors capacity flags. */
    private final String _minVersionHonorCaps = "0.9.58";
    /** <p>Property turning the transit throttle on or off. */
    private static final String PROP_SHOULD_THROTTLE = "router.enableTransitThrottle";
    /** <p>Which of the exploratory tunnels are up. */
    private enum ExplState {
        /** <p>Neither exploratory tunnel is up. */
        NONE,
        /** <p>Only the inbound exploratory tunnel is up. */
        IB,
        /** <p>Only the outbound exploratory tunnel is up. */
        OB,
        /** <p>Both exploratory tunnels are up. */
        BOTH}
    /** <p>True on a machine too slow for the default queue size. */
    private static final boolean IS_SLOW = SystemVersion.isSlow();
    // TODO these may be too high, review and adjust
    /** <p>Most build messages queued before dropping. */
    private static volatile int _maxQueue = IS_SLOW ? 64 : 512;
    /** <p>Property overriding the build queue cap. */
    private static final String PROP_MAX_QUEUE = "router.buildHandlerMaxQueue";
    /** <p>Budget for a next-hop lookup, in ms. */
    private static final int NEXT_HOP_LOOKUP_TIMEOUT = 5*1000;
    /**
     * <p>Extra RI lookup attempts allowed after a next-hop lookup times out.
     * A timeout here is a local netdb miss (floodfills slow, RI just evicted),
     * not evidence the peer is bad — rejecting threw away builds the next
     * attempt would have completed.  One retry keeps the total inside the
     * originator's request budget ({@link BuildRequestor#getRequestTimeout},
     * gated by {@link #shouldRetryLookup}).
     * @since 0.9.71+
     */
    static final int MAX_NEXT_HOP_LOOKUP_RETRIES = 1;
    /** <p>Message priority for build replies. */
    private static final int PRIORITY = OutNetMessage.PRIORITY_BUILD_REPLY;
    /**
     * <p>Concurrent next-hop search ceiling. Deliberately NOT cores-scaled:
     * a lookup slot is an I/O-bound wait on floodfill replies, not CPU
     * work, so hardware size doesn't change how many can be in flight.
     * Network load is bounded downstream by per-key search coalescing,
     * IterativeSearchJob fan-out caps, and the recently-queried floodfill
     * cooldowns. Overridable via {@code i2p.tunnel.build.maxLookupLimit}.
     */
    private static final int MAX_LOOKUP_LIMIT = IS_SLOW ? 32 : 64;
    /** <p>{@code i2p.tunnel.build.maxPendingLookups} property; see {@link #getMaxPendingLookups}. */
    private static final String PROP_MAX_PENDING_LOOKUPS = "i2p.tunnel.build.maxPendingLookups";
    /**
     * <p>{@code i2p.tunnel.build.nextHopLookupBudgetPercent} property - the share of
     * the originator's build reply budget a next-hop lookup may spend.
     * See {@link #nextHopLookupBudgetMs(long, int)}.
     */
    private static final String PROP_LOOKUP_BUDGET_SHARE = "i2p.tunnel.build.nextHopLookupBudgetPercent";
    /**
     * <p>How long a failed next-hop lookup keeps that hop from being searched for
     * again, in ms.
     * <p>A next hop we could not resolve a moment ago is still almost always
     * unresolvable now: the requester picked it from a RouterInfo it holds and
     * we do not, which is what a dead or expired peer looks like from here. The
     * search is what costs - a full {@code nextHopLookupTimeout} of build
     * budget plus a fan-out of NetDb queries for a key nobody answers. Measured
     * live on 2026-12-07 over 162 minutes: 2,180 build requests were rejected by
     * a next-hop lookup that never resolved, {@code tunnel.buildLookupSuccess}
     * read 14.4% over 1,855 lookups in an hour, and the searches that failed
     * held a slot for the whole 8-16s grant while the ones that succeeded came
     * back in 145ms on average ({@code tunnel.nextHopLookupSuccessTime}).
     * <p>One minute, not longer: the hold is only a repeat-suppression, the
     * request is rejected either way, and a hop whose RouterInfo arrives by
     * flood in the meantime is taken by the local check ahead of the hold.
     *
     * @since 0.9.72+
     */
    static final long NEXT_HOP_FAIL_HOLD_MS = 60 * 1000L;
    /**
     * <p>Entries kept in {@link #_lookupFailedAt} before expired ones are pruned
     * and, if that is not enough, new ones are dropped. Sized to the observed
     * distinct-failure count (554 distinct next hops in 162 minutes) with room
     * to spare; the map is a suppression cache, so losing entries only lets a
     * few extra searches through.
     *
     * @since 0.9.72+
     */
    static final int LOOKUP_FAIL_MAX = 1024;

    /**
     * <p>The share of the originator's build reply budget a next-hop lookup may
     * spend, in percent.
     * <p>A failed lookup is bounded today by the whole reply budget
     * ({@link BuildRequestor#getRequestTimeout}), so a hop that never resolves
     * burns every second the build had left before the join is rejected - and
     * the hop that receives the reject has nothing left to retry with. Measured
     * live on 2026-12-07 over 27 minutes: 279 rejections read "Next-hop lookup
     * spent the build's whole budget" at 5-12s each, while
     * {@code tunnel.buildLookupSuccess} resolved 3 of 38 lookups (7.9%) and the
     * lookups that do resolve answer in about 145ms
     * ({@code tunnel.nextHopLookupSuccessTime}). Half the budget leaves the
     * caller a window to pick another hop inside its own deadline.
     * <p>Clamped to {@value #MIN_LOOKUP_BUDGET_SHARE_PERCENT}-100 - below the
     * floor no search can complete at all, and the search is what makes that
     * 7.9% worth waiting for.
     *
     * @since 0.9.72+
     */
    static final int DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT = 50;

    /**
     * <p>Lower clamp for the lookup budget share. A window shorter than this cannot
     * resolve a next hop even when its RouterInfo is already in the NetDb, so
     * the search stops being worth arming.
     *
     * @since 0.9.72+
     */
    static final int MIN_LOOKUP_BUDGET_SHARE_PERCENT = 10;

    /**
     * <p>Upper clamp for the lookup budget share. A lookup may never hold the whole
     * reply budget: that is the state being fixed, and it leaves the caller no
     * window in which to retry through another hop.
     *
     * @since 0.9.72+
     */
    static final int MAX_LOOKUP_BUDGET_SHARE_PERCENT = 100;

    /**
     * <p>How much of the originator's build reply budget a next-hop lookup may use.
     * <p>This is the one bound the join path, the retry gate and the pending
     * queue all share, so a lookup cannot be allowed more time in one place than
     * another place has already promised to give up at.
     *
     * @param requestTimeoutMs the originator's build reply timeout, in ms;
     *                         non-positive when it is not configured
     * @param sharePercent the share to apply, clamped to
     *                     {@value #MIN_LOOKUP_BUDGET_SHARE_PERCENT}-100
     * @return the lookup budget in ms, 0 when no reply budget is configured
     * @since 0.9.72+
     */
    static long nextHopLookupBudgetMs(long requestTimeoutMs, int sharePercent) {
        if (requestTimeoutMs <= 0) {return 0;}
        int share = Math.min(MAX_LOOKUP_BUDGET_SHARE_PERCENT,
                             Math.max(MIN_LOOKUP_BUDGET_SHARE_PERCENT, sharePercent));
        return requestTimeoutMs * share / 100;
    }

    /**
     * <p>Pure decision: when did a lookup of this next hop last fail, if a failure
     * is still inside the hold?
     *
     * @param failures when each next hop last failed a lookup, keyed by hop
     * @param nextPeer the hop a build request wants to join through
     * @param nowMs current wall-clock time, in ms since the epoch
     * @param holdMs how long a failure suppresses another search
     * @return the wall-clock time of the failure, or 0 when there is nothing
     *         recent to suppress
     * @since 0.9.72+
     */
    static long nextHopFailAt(Map<Hash, Long> failures, Hash nextPeer, long nowMs, long holdMs) {
        Long at = failures.get(nextPeer);
        if (at == null) {return 0;}
        return nowMs - at.longValue() < holdMs ? at.longValue() : 0;
    }

    /**
     * <p>Pure decision: the age to print for a held next hop, from the time its
     * failure was recorded.
     *
     * @param nowMs current wall-clock time, in ms since the epoch
     * @param failedAtMs when the lookup failed, in ms since the epoch
     * @return the age in ms, never negative
     * @since 0.9.72+
     */
    static long nextHopFailAge(long nowMs, long failedAtMs) {
        return Math.max(0, nowMs - failedAtMs);
    }

    /**
     * <p>Remember that a next-hop lookup failed, so the next build request naming
     * the same hop is rejected without searching for it again.
     *
     * @param nextPeer the hop that could not be resolved, non-null
     * @param nowMs current wall-clock time, in ms since the epoch
     */
    private void noteLookupFailure(Hash nextPeer, long nowMs) {
        if (_lookupFailedAt.size() >= LOOKUP_FAIL_MAX) {
            _lookupFailedAt.entrySet().removeIf(e -> nowMs - e.getValue().longValue() >= NEXT_HOP_FAIL_HOLD_MS);
            if (_lookupFailedAt.size() >= LOOKUP_FAIL_MAX) {return;}
        }
        _lookupFailedAt.put(nextPeer, Long.valueOf(nowMs));
    }

    /**
     * <p>Grace added to the lookup timeout for the independent slot-release
     * deadline, so the normal callbacks (which release earlier) win the race
     * in the common case and the deadline only catches leaks.
     */
    private static final long LOOKUP_DEADLINE_MARGIN_MS = 2 * 1000L;
    /**
     * <p>Cold-start window for next-hop lookup concurrency: until this long
     * after startup, the lookup limit uses its full configured ceiling,
     * because the netDb miss rate is high while {@code participating x pct}
     * would clamp concurrency to near the floor exactly when inbound builds
     * need it most.
     */
    private static final long STARTUP_LOOKUP_BOOST_MS = 30 * 60 * 1000L;

    /** <p>The context the cached config values belong to. */
    private static volatile RouterContext _cfgCtx;
    /** <p>Time the cached config values were last read. */
    private static volatile long _cfgRefreshed;
    /** <p>Cached next-hop lookup timeout, in ms. */
    private static volatile int _cachedNextHopLookupTimeout;
    /** <p>Cached floor for concurrent RI lookups. */
    private static volatile int _cachedMinLookupLimit;
    /** <p>Cached cap for concurrent RI lookups. */
    private static volatile int _cachedMaxLookupLimit;
    /** <p>Cached next-hop lookup share, in percent. */
    private static volatile int _cachedPercentLookupLimit;
    /** <p>Cached cap on pending next-hop lookups. */
    private static volatile int _cachedMaxPendingLookups;
    /** <p>Cached share of the reply budget a next-hop lookup may spend, in percent. */
    private static volatile int _cachedLookupBudgetShare = DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT;
    /** <p>Cached future clock skew a request may show, in ms. */
    private static volatile long _cachedMaxRequestFuture;
    /** <p>Cached oldest accepted build request age, in ms. */
    private static volatile long _cachedMaxRequestAge;
    /** <p>Same for ECIES-encrypted requests, in ms. */
    private static volatile long _cachedMaxRequestAgeEcies;
    /** <p>Cached job lag past which requests are dropped, in ms. */
    private static volatile long _cachedJobLagLimitTunnel;
    /** <p>Cached cap on tunnels offered for transit. */
    private static volatile int _cachedMaxParticipatingTunnels;
    /**
     * <p>Cached router.enableTransitThrottle. Read on every inbound build request,
     * and a property lookup is synchronized.
     *
     * @since 0.9.72+
     */
    private static volatile boolean _cachedShouldThrottle = true;
    /** <p>Age past which the cached config is re-read. */
    private static final long CONFIG_REFRESH_MS = 30 * 1000L;

    /**
     * <p>Tuned lookup-limit statics, -1 = use router config.
     * Set by the Tuner when autotuning the corresponding build params.
     * @since 0.9.71+
     */
    private static volatile int _tunedNextHopLookupTimeout = -1;
    /** <p>Tuner-set lookup cap, -1 when untuned. */
    private static volatile int _tunedMaxLookupLimit = -1;
    /** <p>Tuner-set lookup share, -1 when untuned. */
    private static volatile int _tunedPercentLookupLimit = -1;

    /**
     * <p>Set the next-hop lookup timeout (called by Tuner).
     * @param ms the per-lookup timeout in ms
     * @since 0.9.71+
     */
    public static void setNextHopLookupTimeout(int ms) { _tunedNextHopLookupTimeout = ms; }
    /**
     * <p>Set the max concurrent RI lookup limit (called by Tuner).
     * @param limit the max lookup limit
     * @since 0.9.71+
     */
    public static void setMaxLookupLimit(int limit) { _tunedMaxLookupLimit = limit; }
    /**
     * <p>Set the percent lookup limit (called by Tuner).
     * @param pct the lookup percent
     * @since 0.9.71+
     */
    public static void setPercentLookupLimit(int pct) { _tunedPercentLookupLimit = pct; }
    /**
     * <p>The next-hop lookup timeout in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the per-lookup timeout in ms
     * @since 0.9.71+
     */
    public static int getNextHopLookupTimeout(RouterContext ctx) {
        int t = _tunedNextHopLookupTimeout;
        if (t < 0) {
            refreshBuildConfig(ctx);
            t = _cachedNextHopLookupTimeout;
        }
        return nextHopLookupDeadline(t, BuildRequestor.getRequestTimeout(ctx));
    }

    /**
     * <p>Pure decision: the next-hop deadline the build path may actually be given.
     * <p>A lookup budget larger than the reply budget the build is held inside is
     * wasted work: the originator gives up first, so the search answers a tunnel
     * nobody is building and the NetDb traffic it spent is already gone. The
     * search's deadline and the build's patience are tuned from different signals,
     * so the build path is capped here, where both are readable. Measured live,
     * the lookup cap was 8,000ms while the reply budget was 5,331ms - the search
     * held one and a half times the budget of the thing it serves.
     *
     * @param lookupTimeoutMs the deadline the search itself runs under, ms
     * @param requestTimeoutMs the build reply budget in effect, ms; non-positive
     *                         when no budget is configured
     * @return the deadline for the build path, never above the reply budget when
     *         one is configured
     * @since 0.9.72+
     */
    static int nextHopLookupDeadline(int lookupTimeoutMs, int requestTimeoutMs) {
        return requestTimeoutMs > 0 ? Math.min(lookupTimeoutMs, requestTimeoutMs)
                                    : lookupTimeoutMs;
    }
    /**
     * <p>The max concurrent RI lookup limit in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the max lookup limit
     * @since 0.9.71+
     */
    public static int getMaxLookupLimit(RouterContext ctx) {
        int t = _tunedMaxLookupLimit;
        if (t >= 0) return t;
        refreshBuildConfig(ctx);
        return _cachedMaxLookupLimit;
    }
    /**
     * <p>The percent lookup limit in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the lookup percent
     * @since 0.9.71+
     */
    public static int getPercentLookupLimit(RouterContext ctx) {
        int t = _tunedPercentLookupLimit;
        if (t >= 0) return t;
        refreshBuildConfig(ctx);
        return _cachedPercentLookupLimit;
    }

    /**
     * <p>Refresh the cached build configuration from properties at most once
     * per CONFIG_REFRESH_MS, or immediately when the context changes.
     * Benign race: duplicate refreshes are idempotent writes.
     *
     * @param ctx the router context supplying the clock and properties
     */
    private static void refreshBuildConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (_cfgCtx == ctx && now - _cfgRefreshed < CONFIG_REFRESH_MS)
            return;
        _cachedNextHopLookupTimeout = ctx.getProperty("i2p.tunnel.build.nextHopLookupTimeout", NEXT_HOP_LOOKUP_TIMEOUT);
        _cachedMinLookupLimit = ctx.getProperty("i2p.tunnel.build.minLookupLimit", SystemVersion.isSlow() ? 4 : 10);
        _cachedMaxLookupLimit = ctx.getProperty("i2p.tunnel.build.maxLookupLimit", MAX_LOOKUP_LIMIT);
        _cachedPercentLookupLimit = ctx.getProperty("i2p.tunnel.build.percentLookupLimit", SystemVersion.isSlow() ? 15 : 40);
        _cachedMaxPendingLookups = ctx.getProperty(PROP_MAX_PENDING_LOOKUPS, 256);
        _cachedLookupBudgetShare = ctx.getProperty(PROP_LOOKUP_BUDGET_SHARE,
                                                   DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT);
        _cachedMaxRequestFuture = ctx.getProperty("i2p.tunnel.build.maxRequestFuture", 5*60*1000L);
        _cachedMaxRequestAge = ctx.getProperty("i2p.tunnel.build.maxRequestAge", 65*60*1000L);
        _cachedMaxRequestAgeEcies = ctx.getProperty("i2p.tunnel.build.maxRequestAgeEcies", 8*60*1000L);
        _cachedJobLagLimitTunnel = ctx.getProperty("i2p.tunnel.build.jobLagLimitTunnel", SystemVersion.isSlow() ? 800 : 500);
        _cachedMaxParticipatingTunnels = ctx.getProperty("router.maxParticipatingTunnels", IS_SLOW ? 4000 : 10000);
        _cachedShouldThrottle = ctx.getBooleanPropertyDefaultTrue(PROP_SHOULD_THROTTLE);
        _cfgCtx = ctx;
        _cfgRefreshed = now;
    }

    /**
     * <p>Gives the floor for concurrent RI lookups.
     *
     * @param ctx the router being configured
     * @return the floor for concurrent RouterInfo lookups
     */
    private static int getMinLookupLimit(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMinLookupLimit;
    }

    /**
     * <p>Pending next-hop lookups allowed to wait for a free slot while their
     * build request is still inside the originator's budget. Sized near the
     * useful maximum - a full queue drains inside the staleness window
     * (drain rate x window is roughly 200) - so bursts absorb instead of
     * dying. Entries past the originator's budget are discarded by the
     * staleness check either way.
     *
     * @param ctx router context, for config lookup
     * @return the queue depth cap
     */
    private static int getMaxPendingLookups(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMaxPendingLookups;
    }

    /**
     * <p>The share of the originator's build reply budget a next-hop lookup may
     * spend, in percent. Clamped where it is applied, in
     * {@link #nextHopLookupBudgetMs(long, int)}, so a config value
     * outside the usable range cannot arm a search that has no chance of
     * answering, or spend a budget the caller still needs.
     *
     * @param ctx the router being configured
     * @return the lookup budget share in percent
     * @since 0.9.72+
     */
    private static int getLookupBudgetShare(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedLookupBudgetShare;
    }

    /**
     * <p>Concurrent next-hop lookup limit for the current request.
     * <p>
     * Within {@link #STARTUP_LOOKUP_BOOST_MS} of startup the full ceiling
     * applies regardless of participating count: the netDb is still filling,
     * so cache misses dominate and the proportional formula would clamp
     * concurrency to near its floor exactly when inbound builds queue up.
     * Afterward, scale with transit population as before, floored at
     * minLimit so a drained pool can't zero out lookups.
     * <p>
     * Pure decision — safe for unit tests.
     *
     * @param numTunnels current participating (transit) tunnel count
     * @param minLimit configured floor for the proportional formula
     * @param maxLimit configured ceiling for the proportional formula
     * @param percentLimit percent of participating count usable as slots
     * @param uptimeMs router uptime in ms
     * @return the concurrent lookup limit, never below minLimit
     * @since 0.9.71+
     */
    static int lookupLimit(int numTunnels, int minLimit, int maxLimit, int percentLimit, long uptimeMs) {
        if (uptimeMs < STARTUP_LOOKUP_BOOST_MS) {return maxLimit;}
        return Math.max(minLimit, Math.min(maxLimit, numTunnels * percentLimit / 100));
    }

    /**
     * <p>Attach a build request's next hop to the in-flight lookup set.
     * Capacity counts DISTINCT keys: requests joining an already-attached
     * key consume no extra slot, because the netdb coalesces duplicate
     * lookups for one key into a single network round trip. Without this,
     * N builds missing the same popular hop would burn N slots to run one
     * search and starve unrelated keys.
     * <p>
     * The limit is soft: racing handler threads may transiently overshoot
     * by at most the thread count, which is harmless.
     * <p>
     * Pure decision on its map argument — safe for unit tests.
     *
     * @param inFlight distinct next-hop keys currently being resolved
     * @param key next hop of this request
     * @param limit concurrent distinct-key ceiling
     * @return true if attached and a lookup should be issued; false when
     *         the ceiling is reached and the request must queue
     * @since 0.9.71+
     */
    static boolean attachLookupKey(ConcurrentHashMap<Hash, AtomicInteger> inFlight, Hash key, int limit) {
        AtomicInteger counter = inFlight.get(key);
        if (counter != null) {
            // joining an in-flight search: no additional slot consumed
            counter.incrementAndGet();
            return true;
        }
        if (inFlight.size() >= limit) {return false;}
        AtomicInteger created = new AtomicInteger(1);
        AtomicInteger prev = inFlight.putIfAbsent(key, created);
        if (prev != null) {
            // lost the race; join the winner's refcount
            prev.incrementAndGet();
        }
        return true;
    }

    /**
     * <p>Release one build request's attachment to an in-flight lookup key,
     * dropping the key entry once its last waiting request completes so
     * released slots become visible to new arrivals.
     * <p>
     * Pure decision on its map argument. Safe for unit tests.
     *
     * @param inFlight distinct next-hop keys currently being resolved
     * @param key next hop being released by one request
     * @since 0.9.71+
     */
    static void releaseLookupKey(ConcurrentHashMap<Hash, AtomicInteger> inFlight, Hash key) {
        AtomicInteger counter = inFlight.get(key);
        if (counter != null && counter.decrementAndGet() <= 0) {
            inFlight.remove(key, counter);
        }
    }

    /**
     * <p>Schedule an independent deadline that releases this request's lookup
     * attachment if neither callback has done so by then.
     * <p>
     * Slot release must never depend solely on the netdb callbacks: any
     * silent path between attach and callback registration (a dropped job,
     * a search that never schedules, a constructor failure) would leak the
     * key forever, pinning the distinct-key set at its ceiling and - since
     * the pending queue drains only from release callbacks - freezing the
     * queue full until restart. Observed live as exactly that deadlock.
     * With this deadline, every attachment is guaranteed to release within
     * attempts × lookupTimeout + margin, so leaks self-heal and the queue
     * always has a drain trigger.  The attempt count covers the bounded
     * retry chain ({@link #MAX_NEXT_HOP_LOOKUP_RETRIES}) so the deadline
     * cannot reclaim the slot while a retry attempt is still in flight.
     *
     * @param state the build request state carrying the per-request
     *              released flag shared with the callbacks
     * @param nextPeer the attached next hop
     * @param decremented exactly-once flag shared with HandleReq/TimeoutReq
     * @param attempts total lookup attempts covered (initial + retries)
     */
    private void scheduleLookupDeadline(BuildMessageState state, Hash nextPeer,
                                        AtomicBoolean decremented, int attempts) {
        JobImpl deadline = new JobImpl(_context) {
            @Override
            public String getName() { return "Next-hop lookup slot deadline"; }
            @Override
            public void runJob() {
                if (!decremented.getAndSet(true)) {
                    // callbacks never fired (or fired without releasing) -
                    // reclaim the slot on deadline and wake the queue
                    releaseLookupKey(_lookupKeys, nextPeer);
                    drainPendingLookups();
                    if (_log.shouldInfo()) {
                        _log.info("Lookup slot reclaimed at deadline for [" +
                                  nextPeer.toShortBase64() + "]");
                    }
                }
            }
        };
        deadline.getTiming().setStartAfter(_context.clock().now() +
                                           (long) getNextHopLookupTimeout(_context) * Math.max(1, attempts) +
                                           LOOKUP_DEADLINE_MARGIN_MS);
        _context.jobQueue().addJob(deadline);
    }

    /**
     * <p>Pure decision: when this hop must stop waiting for a next-hop lookup.
     * <p>The lookup is granted {@code lookupTimeoutMs} per attempt, but that is a
     * request to the netdb, not a bound: the search job runs to its own adaptive
     * RouterInfo cap and can requeue, so the callback that ends the wait can land
     * long after the grant. Measured live on 2026-12-04 over 896 rejected builds:
     * the hop waited a median 6000ms, p90 12734ms and a maximum 17463ms, while the
     * Tuner holds the originator's build reply timeout at 5000ms - so 568 of those
     * 896 rejections (63%) happened after the originator had already given up on the
     * build, and 172 of them more than 10s after. Each one held a build-handler
     * queue entry and one of the 64 next-hop lookup slots for a tunnel nobody was
     * waiting for any more.
     * <p>The chain is therefore bounded by a share of the budget the originator
     * itself publishes ({@link BuildRequestor#getRequestTimeout}) - the same
     * bound {@link #shouldRetryLookup(int, long, long, int, int, int)} and
     * {@link #pendingLookupMaxAge(long, long, int)} already apply to the retry and
     * to the pending queue. Nothing here changes how long a lookup that succeeds
     * is allowed to take - successful next-hop lookups complete in about 30ms
     * ({@code tunnel.nextHopLookupSuccessTime}) - only how long a failed one may
     * hold a request that is already dead.
     * <p>It is a share, not the whole, because the reject is not the end of the
     * build: the hop that receives it reselects and tries again. Spending the
     * entire reply timeout on one hop's lookup means the retry starts already
     * expired. See {@link #DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT}.
     *
     * @param startedMs wall-clock time the lookup chain began, in ms since the epoch
     * @param lookupTimeoutMs per-attempt lookup grant, in ms
     * @param attempts total lookup attempts allowed (initial plus retries)
     * @param requestTimeoutMs the originator's build reply timeout, in ms;
     *                         non-positive when it is not configured
     * @param sharePercent the share of that reply timeout the lookup may take,
     *                     clamped in {@link #nextHopLookupBudgetMs(long, int)}
     * @param marginMs grace so a callback already in flight wins the race
     * @return the wall-clock time to reject the join at, in ms since the epoch
     * @since 0.9.72+
     */
    static long nextHopLookupDeadline(long startedMs, int lookupTimeoutMs, int attempts,
                                      int requestTimeoutMs, int sharePercent, long marginMs) {
        long chain = (long) Math.max(1, attempts) * Math.max(0, lookupTimeoutMs);
        long share = nextHopLookupBudgetMs(requestTimeoutMs, sharePercent);
        long budget = share > 0 ? Math.min(chain, share) : chain;
        return startedMs + budget + marginMs;
    }

    /**
     * <p>Arm the point past which this hop stops waiting for the next-hop lookup.
     * <p>{@link #scheduleLookupDeadline} reclaims the concurrency slot at the end of
     * the whole attempt chain; that is a leak guard, not a bound on the request, and
     * with the reply timeout at 5s the chain-length deadline is twice the budget the
     * request has left. This one rejects the join and releases the slot as soon as
     * the lookup's share of the originator's budget is spent, which frees the slot
     * for the queued lookups that still have a build behind them.
     *
     * @param state the build request state being waited on
     * @param req the record of the request being joined
     * @param nextPeer the next hop being looked up
     * @param decremented exactly-once slot-release flag shared with the callbacks
     * @param deadlineMs wall-clock time to fire at, in ms since the epoch
     */
    private void scheduleLookupBudgetDeadline(BuildMessageState state, BuildRequestRecord req,
                                              Hash nextPeer, AtomicBoolean decremented,
                                              long deadlineMs) {
        JobImpl deadline = new JobImpl(_context) {
            @Override
            public String getName() {return "Next-hop lookup budget deadline";}
            @Override
            public void runJob() {
                if (!decremented.getAndSet(true)) {
                    releaseLookupKey(_lookupKeys, nextPeer);
                    drainPendingLookups();
                }
                if (state.claimHandled()) {
                    rejectUnresolvedJoin(state, req, nextPeer,
                                         "Next-hop lookup spent its budget share");
                }
            }
        };
        deadline.getTiming().setStartAfter(deadlineMs);
        _context.jobQueue().addJob(deadline);
    }

    /**
     * <p>Reject a build request whose next hop never resolved, and say why. Shared by
     * the lookup timeout and the budget deadline so both leave the same history
     * entry, the same stats and the same shape of log line.
     *
     * @param state the build request being rejected
     * @param req the record of the request
     * @param nextPeer the next hop that was never resolved
     * @param outcome what ended the wait, used as the first half of the log line
     */
    private void rejectUnresolvedJoin(BuildMessageState state, BuildRequestRecord req,
                                      Hash nextPeer, String outcome) {
        _context.statManager().addRateData("tunnel.rejectTimeout", 1);
        _context.statManager().addRateData("tunnel.buildLookupSuccess", 0);
        long now = System.currentTimeMillis();
        noteLookupFailure(nextPeer, now);
        Hash from = state.fromHash;
        if (_log.shouldInfo()) {
            if (from == null && state.from != null) {from = state.from.calculateHash();}
            // The hop is the subject of the row and was never named: the only
            // destination printed is the requester's, so the 2,180 rejects of a
            // 162-minute window could not be grouped by the peer they were about.
            // Both hashes go through the formatter: brackets are reserved for
            // hashes, so an unknown requester is the word none, unbracketed, and
            // our own hash is never printed.
            _log.info(outcome + " -> Rejecting the build" +
                      lookupWaitSegment(state.getLookupStartTime(), now) +
                      "\n* From: " + PeerLogFormatter.routerHashTag(from, _context.routerHash()) +
                      " * Next hop: " + PeerLogFormatter.routerHashTag(nextPeer, _context.routerHash()) +
                      req);
        }
        _context.messageHistory().tunnelRejected(state.fromHash,
                                                 new TunnelId(req.readReceiveTunnelId()),
                                                 nextPeer, "lookup fail");
    }

    /**
     * <p>The wait to report on a rejected-join log line, or nothing when there is
     * no wait to report.
     * <p>The failed-lookup hold rejects a request without arming a search, so
     * the lookup start time is unset on that path. Printing the lookup grant as
     * the wait there claimed 8s of searching that never ran, and it made the
     * held rejects of a 162-minute window indistinguishable from the ones that
     * really spent a grant.
     *
     * @param lookupStartedMs wall-clock time the lookup was armed, 0 if never
     * @param nowMs current wall-clock time
     * @return the log segment, opening with its own separator, or an empty
     *         string when no lookup was started
     * @since 0.9.72+
     */
    static String lookupWaitSegment(long lookupStartedMs, long nowMs) {
        if (lookupStartedMs <= 0 || nowMs < lookupStartedMs) {return "";}
        return " * Waited: " + DataHelper.formatDuration(nowMs - lookupStartedMs);
    }

    /**
     * <p>Whether a timed-out next-hop lookup deserves one more attempt.
     * Retry only when a full extra lookup still fits inside the share of the
     * originator's build-request budget this hop is allowed to spend. Past that,
     * the originator has given up and completing the join is wasted work
     * (same reasoning as {@link #pendingLookupMaxAge(long, long, int)}).
     *
     * @param retriesLeft remaining retries for this request
     * @param lookupStartedMs wall-clock time the first lookup started, 0 if unknown
     * @param nowMs current wall-clock time
     * @param lookupTimeoutMs per-lookup timeout (ms)
     * @param requestTimeoutMs originator's build request timeout (ms)
     * @param sharePercent the share of that timeout a lookup may take
     * @return true when another full attempt fits in the remaining budget
     * @since 0.9.71+
     */
    static boolean shouldRetryLookup(int retriesLeft, long lookupStartedMs, long nowMs,
                                     int lookupTimeoutMs, int requestTimeoutMs, int sharePercent) {
        long budget = nextHopLookupBudgetMs(requestTimeoutMs, sharePercent);
        if (retriesLeft <= 0 || lookupStartedMs <= 0 ||
            lookupTimeoutMs <= 0 || budget <= 0) {
            return false;
        }
        long elapsed = nowMs - lookupStartedMs;
        if (elapsed < 0) {
            return false;
        }
        return elapsed + (long) lookupTimeoutMs < budget;
    }

    /**
     * <p>How long a queued next-hop lookup may wait before it is discarded as
     * stale. Capped by the share of the originator's build request timeout a
     * lookup may spend, less the lookup timeout: past that budget the originator
     * has given up, so completing the join is wasted work, while discarding
     * earlier abandons builds that could still have succeeded within the
     * originator's budget.
     *
     * @param requestTimeoutMs the originator's build request timeout in ms
     * @param nextHopLookupTimeoutMs the per-lookup timeout in ms
     * @param sharePercent the share of that timeout a lookup may take
     * @return the pending entry max age in ms, always positive
     */
    static long pendingLookupMaxAge(long requestTimeoutMs, long nextHopLookupTimeoutMs,
                                    int sharePercent) {
        if (requestTimeoutMs <= 0 || nextHopLookupTimeoutMs <= 0) {
            return Math.max(2 * nextHopLookupTimeoutMs, 1);
        }
        long rv = nextHopLookupBudgetMs(requestTimeoutMs, sharePercent) - nextHopLookupTimeoutMs;
        return rv > 0 ? rv : Math.max(2 * nextHopLookupTimeoutMs, 1);
    }
    /**
     * <p>Gives the future clock skew a request may show.
     *
     * @param ctx the router being configured
     * @return the skew, in ms
     */
    private static long getMaxRequestFuture(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMaxRequestFuture;
    }
    /**
     * <p>Gives the oldest accepted build request age.
     *
     * @param ctx the router being configured
     * @return the age, in ms
     */
    private static long getMaxRequestAge(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMaxRequestAge;
    }
    /**
     * <p>Same age limit for ECIES-encrypted requests.
     *
     * @param ctx the router being configured
     * @return the age, in ms
     */
    private static long getMaxRequestAgeEcies(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMaxRequestAgeEcies;
    }

    /**
     * <p>Gives the job lag past which tunnel requests are dropped.
     *
     * @param ctx the router being configured
     * @return the lag, in ms
     */
    private static long getJobLagLimitTunnel(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedJobLagLimitTunnel;
    }

    /**
     * <p>Upper bound on participating tunnels before the router drops
     * incoming build requests, tunable via {@code router.maxParticipatingTunnels}.
     *
     * @param ctx the router context whose properties are cached
     * @return the cached limit on participating tunnels
     */
    private static int getMaxParticipatingTunnels(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedMaxParticipatingTunnels;
    }

    /**
     * <p>{@code router.enableTransitThrottle}, from the shared 30s config cache.
     * Both BuildHandler.handleReq() and ParticipatingThrottler.shouldThrottle()
     * read it, the latter twice per inbound build request.
     *
     * @param ctx the router context whose properties are cached
     * @return whether transit throttling is enabled
     * @since 0.9.72+
     */
    static boolean getShouldThrottle(RouterContext ctx) {
        refreshBuildConfig(ctx);
        return _cachedShouldThrottle;
    }
    /** <p>Rate periods shown in the throttle stats. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Stat name for a build request dropped because our own capability flags say
     * we will not participate in tunnels - the reason is local congestion, not
     * anything the requester did wrong, and this counter is the only record that
     * the flag cost us a request.
     */
    static final String STAT_CONGESTION_DROP = "tunnel.dropTunnelFromCongestionCapability";

    /**
     * <p>Stat name for the subset of those drops where the requester runs a version
     * new enough to read our capability flags, so it should not have sent the
     * request at all. Written instead of a name carrying the requester's hash or
     * version: those names are unbounded, one per requester, and an unbounded
     * name can never be registered, so the write would be dropped for ever.
     */
    static final String STAT_CONGESTION_DROP_RECENT_VERSION = "tunnel.dropTunnelFromCongestionCapabilityRecentVersion";

    /**
     * <p>Stat name for a build request we dropped without offering the transport the
     * chance to end its session to the requester, because that peer carries one of
     * our own tunnels. Without this counter the withholding is invisible: the drops
     * it sits inside are already counted, and the sessions it saves never show up -
     * only the tunnels that would have died with them would have.
     *
     * @since 0.9.72+
     */
    static final String STAT_MAY_DISCONNECT_HELD = "tunnel.buildMayDisconnectHeld";

    /**
     * <p>Formats a tunnel's allocated bandwidth for the join log line. The decimal
     * separator is ROOT's, not the JVM default locale's - a comma would break
     * the {@code key: value} form of the line the log is written in.
     * Package-visible so the separator can be pinned by test.
     *
     * @param bps the rate, in bytes per second
     * @return the value with a B/s, KB/s, MB/s or GB/s unit chosen by magnitude
     */
    static String formatBandwidth(int bps) {
        if (bps >= 1000000000) {
            return String.format(Locale.ROOT, "%.2fGB/s", bps / 1000000000.0);
        } else if (bps >= 1000000) {
            return String.format(Locale.ROOT, "%.2fMB/s", bps / 1000000.0);
        } else if (bps >= 1000) {
            return String.format(Locale.ROOT, "%.2fKB/s", bps / 1000.0);
        } else {
            return bps + "B/s";
        }
    }

    /**
     * <p>Gets the current cap on the build message queue.
     * @return the cap on queued build messages
     * @since 0.9.70+
     */
    public static int getMaxQueue() { return _maxQueue; }
    /**
     * <p>Sets the cap on the build message queue.
     * @param val the requested cap, clamped to the range 16 to 2048
     * @since 0.9.70+
     */
    public static void setMaxQueue(int val) { _maxQueue = Math.max(16, Math.min(2048, val)); }

    /**
     * <p>Create the counters this handler writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The congestion-capability drop was in that state: every build request
     * turned away because our own capability flags said "no tunnels" was counted,
     * and the sample was thrown away, while the drop and reject counters for
     * every other reason reported normally. The names are constants shared by the
     * write sites and this registration so the two cannot drift apart.
     * <p>
     * All of them are required, not plain: {@code createRateStat()} is a no-op
     * unless <code>stat.full</code> is set, and its default is false.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRequiredRateStat("tunnel.buildLookupSuccess", "Confirmation of successful deferred lookup", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildLookupRetry", "Next-hop lookup retried after timeout", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.buildReplyTooSlow", "Received a tunnel build reply after timeout", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.corruptBuildReply", "Corrupt tunnel build replies received", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.dropConnLimits", "Dropped not rejected tunnel build (connection limits)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropDecryptFail", "Dropped tunnel build (decryption failed)", "Tunnels [Participating]", RATES);
        // Dropped because our own capability flags say "no tunnels" - the reason is
        // local congestion, not anything the requester did wrong. The two writes
        // that used to append the peer hash and the peer version to this name could
        // never be registered, one name per peer, so they recorded nothing at all;
        // the cap-aware case below is the bounded form of what they were reaching
        // for, and the peer hash is in the WARN line beside it.
        stats.createRequiredRateStat(STAT_CONGESTION_DROP, "Dropped tunnel build (local congestion capability)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat(STAT_CONGESTION_DROP_RECENT_VERSION, "Congestion drop, requester was 0.9.58+ (should honour the cap)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat(STAT_MAY_DISCONNECT_HELD,
                                     "Dropped build kept its session - the peer carries one of our tunnels",
                                     "Tunnels [Participating]", RATES);
        // The same guard on the forced side: the throttlers drop the session to a
        // peer they have just banned or throttled, and a peer carrying one of our
        // tunnels is kept. Without this row the sessions that survived are invisible
        // - only the tunnels that would have died with them would have shown up.
        stats.createRequiredRateStat(TunnelPoolManager.STAT_FORCE_DISCONNECT_HELD,
                                     "Forced disconnect kept its session - the peer carries one of our tunnels",
                                     "Tunnels [Participating]", RATES);
        // Removed: tunnel.handleRemaining (the loop it described is gone). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here ever measured.
        stats.createRequiredRateStat("tunnel.nextHopLookupTimeout", "Timeout for next hop lookup (ms)", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.receiveRejectionBandwidth", "Received tunnel build rejection (bandwidth overload)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.receiveRejectionCritical", "Received tunnel build rejection (critical failure)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.receiveRejectionProbabalistic", "Received tunnel build rejection probabalistically", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.receiveRejectionTransient", "Received tunnel build rejection (transient overload)", "Tunnels [Participating]", RATES);
        // receiveRejection* above count rejections of our own builds; the reject*
        // stats below are the ones we send back.
        stats.createRequiredRateStat("tunnel.rejectConnLimits", "Rejected tunnel build (connection limits)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectFuture", "Rejected tunnel build (time in future)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectTimeout2", "Rejected tunnel build (can't contact next hop)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectTimeout", "Rejected tunnel build (unknown next hop)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.preConnectFail", "Pre-connect probe failed", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.firstHopRtt",
                                               "First hop round trip time (ms)",
                                               "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropLookupStale", "Dropped deferred next-hop lookup (expired in queue)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectTooOld", "Rejected tunnel build (too old)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.buildHandler.queueSize", "Build handler inbound queue depth", "Tunnels", RATES);
        stats.createRequiredRateStat("tunnel.acceptLoad", "Delay processing accepted request (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.decryptRequestTime", "Time to decrypt a build request (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropLoadBacklog", "Pending request count when dropped", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropLoad", "Delay before dropping request (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropLoadDelay", "Delay before abandoning request (ms)", "Tunnels [Participating]", RATES);
        // Removed: tunnel.dropLoadProactiveAbort (name and description do not match each other). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here ever measured.
        stats.createRequiredRateStat("tunnel.dropLoadProactive", "Delay estimate when dropped (ms)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropLookupThrottle", "Dropped tunnel build (hop lookup limit)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.pendingLookupQueue", "Pending lookup queue size", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.dropReqThrottle", "Dropped tunnel build (request limit)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.nextHopLookupSuccessTime", "Time taken for successful remote next hop lookup (ms)", "Tunnels", RATES);
        // Read beside tunnel.buildLookupSuccess: the lookups this suppresses never
        // reach the netdb, so the success stat's denominator shrinks by exactly
        // this count and says what the suppression saved.
        stats.createRequiredRateStat("tunnel.nextHopFailHeld", "Rejected tunnel build (next hop failed lookup just before)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.buildBanHit", "Build request next-hop is banned", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectHopThrottle", "Rejected tunnel build (per-hop limit)", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectHostile", "Rejected malicious tunnel build", "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat("tunnel.rejectOverloaded", "Delay processing rejected request (ms)", "Tunnels [Participating]", RATES);
        // The three reasons handleReq() can answer a request with: the two it
        // picks itself, and the throttler's probabilistic reject from
        // acceptTunnelRequest(). Registered here so the per-reason counts exist
        // - see rejectStatName().
        createRejectStats(stats, RATES);
    }

    /**
     * <p>Wires up the pool manager, executor and ban logger, and registers the
     * tunnel build rate stats.
     * @param ctx the router context supplying properties, logging and statistics
     * @param manager the pool manager this handler reports build failures and successes to
     * @param exec the executor that runs the build passes this handler queues work for
     */
    public BuildHandler(RouterContext ctx, TunnelPoolManager manager, BuildExecutor exec) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _manager = manager;
        _exec = exec;
        _banLogger = BanLogger.get(ctx);
        // Queue size = 12 * share BW / 48K
        int sz = ctx.getProperty(PROP_MAX_QUEUE, _maxQueue);
        _inboundBuildMessages = new LinkedBlockingQueue<>(sz);
        registerStats(ctx.statManager());
        _processor = new BuildMessageProcessor(ctx);
        boolean testMode = ctx.getBooleanProperty("i2np.allowLocal"); // previous hop, all requests
        boolean shouldThrottle = getShouldThrottle(_context);
        _requestThrottler = testMode || !shouldThrottle ? null : new RequestThrottler(ctx);
        _throttler = testMode || !shouldThrottle ? null : new ParticipatingThrottler(ctx); // previous and next hops, successful builds only
        // Start idle tunnel monitor to detect and drop abusive idle tunnels
        _idleTunnelMonitor = shouldThrottle ? new IdleTunnelMonitor(ctx) : null;
        _buildReplyHandler = new BuildReplyHandler(ctx);
        _buildMessageHandlerJob = new TunnelBuildMessageHandlerJob(ctx);
        _buildReplyMessageHandlerJob = new TunnelBuildReplyMessageHandlerJob(ctx);
        TunnelBuildMessageHandlerJobBuilder tbmhjb = new TunnelBuildMessageHandlerJobBuilder();
        TunnelBuildReplyMessageHandlerJobBuilder tbrmhjb = new TunnelBuildReplyMessageHandlerJobBuilder();
        ctx.inNetMessagePool().registerHandlerJobBuilder(TunnelBuildMessage.MESSAGE_TYPE, tbmhjb);
        ctx.inNetMessagePool().registerHandlerJobBuilder(TunnelBuildReplyMessage.MESSAGE_TYPE, tbrmhjb);
        ctx.inNetMessagePool().registerHandlerJobBuilder(VariableTunnelBuildMessage.MESSAGE_TYPE, tbmhjb);
        ctx.inNetMessagePool().registerHandlerJobBuilder(VariableTunnelBuildReplyMessage.MESSAGE_TYPE, tbrmhjb);
        ctx.inNetMessagePool().registerHandlerJobBuilder(ShortTunnelBuildMessage.MESSAGE_TYPE, tbmhjb);
        ctx.inNetMessagePool().registerHandlerJobBuilder(OutboundTunnelBuildReplyMessage.MESSAGE_TYPE, tbrmhjb);
    }

    /**
     * <p>Call the same time you start the threads.
     *
     * @since 0.9.18
     */
    void init() {
        if (_context.commSystem().isDummy()) {
            _explState = ExplState.BOTH;
            _context.router().setExplTunnelsReady();
            return;
        }
        // fixup startup state if 0-hop exploratory is allowed in either direction
        int ibl = _manager.getInboundSettings().getLength();
        int ibv = _manager.getInboundSettings().getLengthVariance();
        int obl = _manager.getOutboundSettings().getLength();
        int obv = _manager.getOutboundSettings().getLengthVariance();
        boolean ibz = ibl <= 0 || ibl + ibv <= 0;
        boolean obz = obl <= 0 || obl + obv <= 0;
        if (ibz && obz) {
            _explState = ExplState.BOTH;
            _context.router().setExplTunnelsReady();
        } else if (ibz) {_explState = ExplState.IB;}
        else if (obz) {_explState = ExplState.OB;}
        if (_log.shouldInfo()) {
            _log.info("Next-hop lookup timeout set -> Timeout: " +
                      DataHelper.formatDuration(getNextHopLookupTimeout(_context)));
        }
    }

    /** <p>Drops any queued inbound build messages left over from before the restart. */
    public void restart() {_inboundBuildMessages.clear();}

    /**
     * <p>Cannot be restarted.
     * @param numThreads the number of threads to be shut down
     */
    public synchronized void shutdown(int numThreads) {
        _inboundBuildMessages.clear();
        BuildMessageState poison = new BuildMessageState(_context, null, null, null);
        for (int i = 0; i < numThreads; i++) {_inboundBuildMessages.offer(poison);}
        if (_idleTunnelMonitor != null) {
            _idleTunnelMonitor.shutdown();
        }
    }

    /**
     * <p>Thread to handle inbound requests.
     * @since 0.8.11
     */
    @Override
    public void run() {
        while (!_manager.isShutdown() && !Thread.currentThread().isInterrupted()) {
            try {handleInboundRequest();}
            catch (RuntimeException e) {_log.log(Log.CRIT, "Catastrophic tunnel build " +
                                                      "failure -> " + DataHelper.messageOf(e));}
        }
        if (_log.shouldDebug()) {_log.debug("Completed handling Inbound build requests");}
    }

    /**
     * <p>Age below which a ban is treated as having landed during the build.
     * <p>A tunnel build takes tens of seconds, so a ban recorded seconds ago
     * cannot have been visible to the peer selector that dispatched this
     * request. Longer than that, the ban predates the request and selection
     * handed out a peer the banlist already held.
     *
     * @since 0.9.71+
     */
    static final long BAN_INFLIGHT_THRESHOLD_MS = 60_000L;

    /**
     * <p>Minimum gap between banned-next-hop rejection warnings, and the number
     * suppressed in between.
     * <p>One line per rejection buried the real warnings: a starved pool can
     * reject hundreds of builds a minute, all identical, which is exactly when
     * the log is needed for something else.
     */
    private static final long BAN_DROP_WARN_INTERVAL_MS = 60_000L;
    /**
     * <p>Time of the last ban-on-drop warning, in ms. Atomic alongside
     * {@link #_banDropsSinceWarn} — build replies are handled on several message
     * threads at once, and two of them that both find the interval elapsed both
     * log, each reporting the same folded count.
     */
    private final AtomicLong _lastBanDropWarn = new AtomicLong();
    /**
     * <p>Rejections counted since that warning. Atomic because the same threads
     * fold into it concurrently, and a lost increment is a rejection the line
     * then fails to mention.
     */
    private final AtomicInteger _banDropsSinceWarn = new AtomicInteger();

    /**
     * <p>Fold one banlisted-next-peer rejection into the rate-limited warning, and
     * say whether this rejection is the one that opens a new line.
     * <p>
     * The claim on the interval is a compare-and-set, not a read followed by a
     * write: {@link #handleRequest} runs on the router's message threads, so a
     * plain read lets two threads see the interval elapsed at the same moment
     * and emit the same line twice. Kept free of router state so the rate limit
     * is testable on its own.
     *
     * @param since rejections counted since the last line was logged
     * @param last when the last line was logged, in ms
     * @param now the current time, in ms
     * @param interval how long rejections are folded into one line, in ms
     * @return the rejections to report on a new line, or 0 if this one is only counted
     * @since 0.9.72+
     */
    static int noteBanDrop(AtomicInteger since, AtomicLong last, long now, long interval) {
        since.incrementAndGet();
        long prev = last.get();
        if (now - prev >= interval && last.compareAndSet(prev, now))
            // Take the whole tally, not a snapshot taken before the claim: a
            // rejection counted while another thread was still deciding belongs
            // on this line rather than being dropped from the count.
            return since.getAndSet(0);
        return 0;
    }

    /**
     * <p>The words for how a standing ban relates to the build that hit it, for
     * the rejection log.
     * <p>Pure and static so the classification is testable without a banlist.
     * Keyed on how long the banlist has held the peer
     * ({@code Banlist.getBanAge}), not on the ban's duration class: a peer
     * permanently banned mid-flight and one banned last week both report as
     * "permanent", so the duration class cannot distinguish the case that
     * points at peer selection from the case that points at a selection-time
     * cooldown. The age is deliberately not printed: the ban is live either
     * way, and its age adds nothing the direction does not already say.
     *
     * @param banAgeMs age of the standing ban, ms; negative when unknown
     * @return the phrase for the log line, never null
     * @since 0.9.71+
     */
    static String banDropWords(long banAgeMs) {
        if (banAgeMs < 0) {return "Ban age unknown";}
        if (banAgeMs < BAN_INFLIGHT_THRESHOLD_MS) {return "Ban landed during the build";}
        return "Ban predates the build, selection kept it";
    }

    /**
     * <p>Blocking call to handle a single inbound request.
     */
    private void handleInboundRequest() {
        BuildMessageState state = null;
        try {state = _inboundBuildMessages.take();}
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
        // check for poison
        if (state.msg == null) {Thread.currentThread().interrupt(); return;}
        long now = System.currentTimeMillis();
        long uptime = _context.router().getUptime();
        // Half the originator's adaptive budget: a request older than this can
        // no longer reliably reach its originator before they give up, but
        // dropping earlier abandons builds that would still have succeeded.
        long dropBefore = now - (BuildRequestor.getRequestTimeout(_context) / 2);
        int maxTunnels = getMaxParticipatingTunnels(_context);
        long lag = _context.jobQueue().getMaxLag();
        boolean isLagged = lag > getJobLagLimitTunnel(_context) && maxTunnels > 0 && uptime > 5*60*1000L;
        boolean highLoad = SystemVersion.getCPULoadAvg() > 98 && isLagged;
        if (state.recvTime <= dropBefore) {
            if (_log.shouldWarn()) {
                _log.warn("Not processing a stale tunnel build request -> Received " +
                          DataHelper.formatDuration(now - state.recvTime) + " ago" +
                          " * MsgID: " + state.msg.getUniqueId());
            }
            _context.statManager().addRateData("tunnel.dropLoadDelay", now - state.recvTime);
            if (maxTunnels > 0) {
                _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: Too slow")
                                   .replace("tunnel requests:", "requests:"));
            }
            return;
        }
        if (isLagged) { // TODO reject instead of drop also for a lower limit? see throttle
            if (_log.shouldWarn()) {
                _log.warn("Dropping Tunnel Request -> Job queue lagged * Job lag: " + lag + "ms");
                _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: High job lag")
                                   .replace("requests: ", "requests:<br>"));
            }
            return;
        }
        if (highLoad && maxTunnels > 0) {
            if (_log.shouldWarn()) {
                _log.warn("Dropping Tunnel Request -> System under load");
                _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests:<br>High CPU load"));
            }
            return;
        }
        handleRequest(state, now);
    }

    /**
     * <p>Blocking call to handle a single inbound reply.
     *
     * @param state the received reply message with its receive time
     */
    private void handleReply(BuildReplyMessageState state) {
        // search through the tunnels for a reply
        long replyMessageId = state.msg.getUniqueId();
        PooledTunnelCreatorConfig cfg = _exec.removeFromBuilding(replyMessageId, RemovalReason.REPLY);
        if (cfg == null) { // cannot handle - not pending... took too long?
            if (_log.shouldWarn()) {
                _log.warn("Reply did not match any pending tunnels -> Dropping it * MsgID: " + replyMessageId);
            }
            _context.statManager().addRateData("tunnel.buildReplyTooSlow", 1);
        } else {handleReply(state.msg, cfg, System.currentTimeMillis() - state.recvTime);}
    }

    /**
     * <p>Blocking call to handle a single inbound reply.
     *
     * @param msg the reply message whose records report each hop's result
     * @param cfg the building tunnel config this reply was matched to
     * @param delay ms this reply waited in the queue before being handled, 0 or more
     */
    private void handleReply(TunnelBuildReplyMessage msg, PooledTunnelCreatorConfig cfg, long delay) {
        // From the config's own creation time, not from its expiry minus ten minutes. The expiry
        // carries the tunnel stagger - BuildExecutor's own note in its expiry bookkeeping says
        // so, and that code uses creation time for exactly this reason. Subtracting a flat ten
        // minutes therefore yielded dispatch + stagger, under-reporting every build by the whole
        // stagger - up to 300 seconds - and clamping to zero as soon as the stagger exceeded the
        // real duration. Measured across 1809 replies that was not a rare tail: the stat recorded
        // zero for every one, so "Response time for a successful client tunnel build" carried no
        // information at all, and the slow-build marker derived from it could never fire.
        // getCreationTime() is stamped when the config is built, immediately before dispatch.
        long requestedOn = cfg.getCreationTime();
        long rtt = System.currentTimeMillis() - requestedOn;
        if (rtt < 0) {rtt = 0;}
        // One row per build reply is routine bookkeeping - 371 in one 10-minute
        // window - and the build's own outcome is reported elsewhere, so only the
        // late-config case, where the reply arrived before the build was recorded,
        // stays on INFO. The routine row is collapsed under one key: it names no
        // destination, so a per-destination key would not help.
        if (delay > 0) {
            if (_log.shouldInfo()) {
                _log.info(handledReplyRow(rtt, msg.getUniqueId(), delay, cfg.toString()));
            }
        } else {
            _log.debugThrottled("build-reply-handled",
                                handledReplyRow(rtt, msg.getUniqueId(), 0, cfg.toString()));
        }
        List<Integer> order = cfg.getReplyOrder();
        BuildReplyHandler.Result statuses[];
        try {
            statuses = _buildReplyHandler.decrypt(msg, cfg, order);
        } catch (RuntimeException re) {
            // A hop answered with a record this build's keys cannot open - a reply
            // of the other type, or a record of the other length - which reaches
            // here as an unchecked array or null dereference inside the decrypt.
            // Complete the build on the spot: nothing below can be salvaged, and a
            // config left out of the building map holds one of the pool's build
            // slots until the build times out.
            if (_log.shouldWarn()) {
                _log.warn(buildReplyRow("Cannot decrypt a build reply -> Failing the build",
                                        cfg.toShortString(), msg.getUniqueId(),
                                        Log.errorSegment(re)));
            }
            _exec.buildComplete(cfg, BAD_RESPONSE);
            return;
        }
        if (statuses != null) {
            boolean allAgree = true;
            for (int i = 0; i < cfg.getLength(); i++) { // For each peer in the tunnel
                Hash peer = cfg.getPeer(i);
                // If this tunnel member is us, skip this record, don't update profile or stats
                // for ourselves, we always agree - why must we save a slot for ourselves anyway?
                if (peer.equals(_context.routerHash())) {continue;}
                int record = order.indexOf(Integer.valueOf(i));
                if (record < 0) {
                    _log.error("Build reply reported a status for no hop -> Failing the build" +
                               "\n* Status index: " + i);
                    _exec.buildComplete(cfg, BAD_RESPONSE); // don't leak
                    return;
                }
                int howBad = statuses[record].code;
                // Label-only lookup: use the cached entry without triggering
                // validation or network lookups while processing replies.
                RouterInfo ri = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
                String bwTier = "Unknown";
                if (ri != null) {
                    bwTier = ri.getBandwidthTier();
                } else if (_log.shouldLog(Log.WARN)) {
                    _log.warn("No RouterInfo for a build reply -> Bandwidth tier unknown\n* Peer: [" +
                    peer.toShortBase64() + "]");
                }
                if (howBad == 0) {
                    // Record that a peer of the given tier agreed or rejected
                    _context.statManager().addRateData("tunnel.tierAgree" + bwTier, 1);
                    _context.profileManager().tunnelJoined(peer, rtt);
                    // Proven-responder proof: this hop just carried a build to
                    // completion, so prefer it in future selections
                    TunnelPeerSelector._provenResponders.put(peer, _context.clock().now());
                    Properties props = statuses[record].props;
                    if (props != null) {
                        String avail = props.getProperty(BuildRequestor.PROP_AVAIL_BW);
                        if (avail != null && _log.shouldInfo()) {
                            // The hop's own report of what it has spare, named as a
                            // measurement rather than a bare MsgID leading the row.
                            // INFO: a build reply that carries the hop's spare-bandwidth
                            // claim is a normal successful build, not a finding.
                            _log.info("Build reply hop reported spare bandwidth -> Available: " + avail +
                                      "KBps * Peer: [" + peer.toShortBase64() + "]");
                        }
                    }
                } else {
                    _context.statManager().addRateData("tunnel.tierReject" + bwTier, 1);
                    allAgree = false;
                    String reason;
                    switch (howBad) {
                        case TunnelHistory.TUNNEL_REJECT_BANDWIDTH:
                            _context.statManager().addRateData("tunnel.receiveRejectionBandwidth", 1);
                            reason = "Bandwidth limits reached";
                            break;
                        case TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD:
                            _context.statManager().addRateData("tunnel.receiveRejectionTransient", 1);
                            reason = "Temporarily overloaded";
                            break;
                        case TunnelHistory.TUNNEL_REJECT_PROBABALISTIC_REJECT:
                            _context.statManager().addRateData("tunnel.receiveRejectionProbabalistic", 1);
                            reason = "Near bandwidth limits";
                            break;
                        case TunnelHistory.TUNNEL_REJECT_CRIT:
                        default:
                            _context.statManager().addRateData("tunnel.receiveRejectionCritical", 1);
                            reason = "Critical state";
                    }
                    // penalize peer based on their reported error level
                    _context.profileManager().tunnelRejected(peer, rtt, howBad);
                    // and keep them out of the immediate retry selection: we
                    // know exactly who said no
                    TunnelPeerSelector._peerCooldowns.put(peer, _context.clock().now());
                    _context.messageHistory().tunnelParticipantRejected(peer, "peer rejected after " + rtt + " with " + howBad + ": " + cfg.toString());
                    if (_log.shouldInfo()) {
                        // The reason is the finding, so it leads; the message ID
                        // is a 10-digit correlation handle and it pushed the
                        // reason past the end of the line.
                        _log.info("Received reply from [" + peer.toShortBase64() + "] -> Request rejected" +
                                  " * Reason: " + reason + "\n* MsgID: " + msg.getUniqueId());
                    }
                }
            }
            if (allAgree) {
                boolean success; // wicked, build completed
                if (cfg.isInbound()) {success = _context.tunnelDispatcher().joinInbound(cfg);}
                else {success = _context.tunnelDispatcher().joinOutbound(cfg);}
                if (!success) {
                    _exec.buildComplete(cfg, DUP_ID);
                    if (_log.shouldWarn()) {_log.warn("Duplicate ID for our own tunnel " + cfg.toShortString());}
                    return;
                }
                _exec.buildComplete(cfg, SUCCESS);
                if (cfg.getTunnelPool().getSettings().isExploratory()) {
                    // Notify router that exploratory tunnels are ready
                    boolean isIn = cfg.isInbound();
                    synchronized(_startupLock) {
                        switch (_explState) {
                            case NONE:
                                if (isIn) {_explState = ExplState.IB;}
                                else {_explState = ExplState.OB;}
                                break;
                            case IB:
                                if (!isIn) {
                                    _explState = ExplState.BOTH;
                                    _context.router().setExplTunnelsReady();
                                }
                                break;
                            case OB:
                                if (isIn) {
                                    _explState = ExplState.BOTH;
                                    _context.router().setExplTunnelsReady();
                                }
                                break;
                            case BOTH:
                                break;
                        }
                    }
                }
                long posRtt = Math.max(0, rtt);
                if (cfg.getDestination() == null) {
                    _context.statManager().addRateData("tunnel.buildExploratorySuccess", posRtt);
                    if (posRtt >= BuildExecutor.SLOW_BUILD_MS) {
                        _context.statManager().addRateData("tunnel.buildExploratorySlow", posRtt);
                    }
                } else {
                    _context.statManager().addRateData("tunnel.buildClientSuccess", posRtt);
                    if (posRtt >= BuildExecutor.SLOW_BUILD_MS) {
                        _context.statManager().addRateData("tunnel.buildClientSlow", posRtt);
                    }
                }
            } else {
                // someone is no fun
                _exec.buildComplete(cfg, REJECT);
                long posRtt = Math.max(0, rtt);
                if (cfg.getDestination() == null) {_context.statManager().addRateData("tunnel.buildExploratoryReject", posRtt);}
                else {_context.statManager().addRateData("tunnel.buildClientReject", posRtt);}
            }
        } else {
            if (_log.shouldWarn()) {
                _log.warn(buildReplyRow("Tunnel reply could not be decrypted -> Bad response",
                                        cfg.toShortString(), msg.getUniqueId(), null));
            }
            _context.statManager().addRateData("tunnel.corruptBuildReply", 1);
            _exec.buildComplete(cfg, BAD_RESPONSE); // don't leak
            // The corrupt record is unattributable, so cool down every hop of
            // the failed build out of the immediate retry selection.
            _exec.cooldownFailedPeers(cfg);
        }
    }

    /**
     * <p>The row for one inbound build reply - how long the build took, which reply it
     * was, and the tunnel it belongs to. Both branches used to join the same parts by
     * hand with different wordings, and the late-config case spent a whole line on the
     * tunnel with a hand-written marker. The packer places the tunnel now, so the two
     * rows cannot drift apart and the tunnel moves down only when it will not fit.
     *
     * @param rtt ms from dispatching the build to handling its reply
     * @param msgId the id of the reply message
     * @param delay ms the reply waited in the queue before being handled, 0 for none
     * @param tunnel the building tunnel, as the config renders it
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String handledReplyRow(long rtt, long msgId, long delay, String tunnel) {
        String head = "Handled reply in " + rtt + "ms";
        if (delay > 0) {
            head += " -> Waited " + delay + "ms for config";
        }
        return Log.packRow(head, "MsgID: " + msgId, tunnel);
    }

    /**
     * <p>A build reply this router could not use: the finding, then the tunnel it was
     * for, the message it answers, and the failure behind it, packed onto as few lines
     * as the column takes.
     * <p>Both rows were joined by hand and both ran off the page - 128 and 126 columns
     * for a finding of 48 and 51 - so the reader lost the tail of every one of them:
     * the message id, which is the handle for the build it answers, and for the first
     * row the exception's words as well. The tunnel is a segment with no label,
     * because {@link net.i2p.router.tunnel.TunnelCreatorConfig#toShortString()} opens
     * with the role and says what kind of tunnel it is; a {@code "Tunnel: "} in front
     * of it repeats the word it already carries.
     *
     * @param head the finding, up to its first segment, never null
     * @param tunnel the build the reply was for, from {@code toShortString()}, never null
     * @param msgId the reply's unique id, the handle a later row can search for
     * @param error the failure as {@link Log#errorSegment(Throwable)}, null when the row
     *              has no exception to name
     * @return the row, on two lines for the tunnel names a live router writes, never null
     * @since 0.9.72+
     */
    static String buildReplyRow(String head, String tunnel, long msgId, String error) {
        return Log.packRow(head, tunnel, "MsgID: " + msgId, error);
    }

    /**
     * <p>Offer the transport the chance to end its session to this peer, unless the peer
     * carries one of our own tunnels.
     * <p>Every call site below is a build request we are dropping, so the build
     * handshake no longer needs the session. It does not follow that the session is
     * worth shedding: the same peer very often also carries one of our tunnels, and for
     * a session that has carried two messages or fewer the transport acts on this advice
     * inside ten seconds. The tunnel then has no session to a hop, and its pool can
     * neither use it nor put the session back - it can only wait the tunnel out and pay
     * for a replacement build. See {@link TunnelPoolManager#isOurTunnelHop}, which holds
     * the peer set this withholds against.
     *
     * <p>The guard covers the hostile-request sites too, where the peer is banned in the
     * same breath. The ban is what keeps that peer out; a banlist entry does not depend
     * on the session ending, and a peer carrying one of our tunnels is not worth losing
     * the tunnel for.
     *
     * @param from the peer that sent the request or reply we dropped, null ignored
     * @since 0.9.72+
     */
    private void mayDisconnectUnlessOurHop(Hash from) {
        if (from == null) {return;}
        if (_manager.isOurTunnelHop(from)) {
            _context.statManager().addRateData(STAT_MAY_DISCONNECT_HELD, 1);
            if (_log.shouldDebug()) {
                _log.debug("Dropped the build request but kept the session to [" + from.toShortBase64() +
                           "] -> A hop in one of our tunnels");
            }
            return;
        }
        _context.commSystem().mayDisconnect(from);
    }

    /**
     * <p>The key the collapsed row for a banned sender is tracked under.
     * <p>One key per peer and nothing that varies per request: the suppressor writes the
     * first occurrence and then one per window, so a key carrying the request id or the
     * clock would let every occurrence through under its own name and collapse nothing.
     *
     * @param peer the peer that sent the build request, not null
     * @return the suppression key, stable for one peer
     * @since 0.9.72+
     */
    static String bannedSenderKey(Hash peer) {
        return "build-req-sender-banned-" + peer.toShortBase64();
    }

    /**
     * <p>The row for a build request dropped because the peer that sent it is banned.
     * <p>The peer is named by the six-character base64 the log viewer links as a router,
     * and the ban is the outcome the reader acts on - the request itself is one of many
     * the same banned peer keeps sending. The head is the throttled row's sentence with only
     * the reason changed: the two refusals are the same event at two gates, and a reader
     * comparing a burst of one with a burst of the other should not have to notice that one
     * writes "Tunnel Request" and the other "tunnel request", or that "previous peer" and
     * "previous hop" name the same router.
     *
     * @param peer the banned peer that sent the request, not null
     * @param reqId the request's id as the originator knows it, or a negative value when the
     *              message is already gone and there is no id to name
     * @return the row, never null
     * @since 0.9.72+
     */
    static String bannedSenderRow(Hash peer, long reqId) {
        String head = "Dropping Tunnel Request -> Previous hop [" + peer.toShortBase64() +
                      "] is banned";
        return reqId >= 0 ? Log.packRow(head, "Request ID: " + reqId) : head;
    }

    /**
     * <p>The key the collapsed row for a throttled previous hop is tracked under. See
     * {@link #bannedSenderKey(Hash)} for why it names the peer and nothing else.
     *
     * @param peer the peer that sent the build request, not null
     * @return the suppression key, stable for one peer
     * @since 0.9.72+
     */
    static String throttledHopKey(Hash peer) {
        return "build-req-hop-throttled-" + peer.toShortBase64();
    }

    /**
     * <p>The row for a build request dropped because its previous hop is over the
     * per-peer request limit.
     * <p>The request id stays on the row: it is the one value that ties this refusal to
     * the originator's own build log, and the collapsed repeats still name the peer and
     * the limit they ran into.
     *
     * @param peer the throttled peer that sent the request, not null
     * @param reqId the request's id, as the originator knows it
     * @return the row, with the id moved to a continuation line only when the row would
     *         otherwise run past the column
     * @since 0.9.72+
     */
    static String throttledHopRow(Hash peer, long reqId) {
        return Log.packRow("Dropping Tunnel Request -> Previous hop [" +
                           peer.toShortBase64() + "] is being throttled",
                           "Request ID: " + reqId);
    }

    /**
     * <p>Decrypt the request, lookup the RI locally,
     * and call {@link #handleReq(RouterInfo, BuildMessageState, BuildRequestRecord, Hash)} if found or queue a lookup job.
     *
     * @param state the received build message with sender and receive time
     * @param now the current time in ms, compared against the receive time
     * @return handle time or -1 if it wasn't completely handled
     */
    private long handleRequest(BuildMessageState state, long now) {
        long timeSinceReceived = now - state.recvTime;
        Hash from = state.fromHash;

        if (from == null && state.from != null) {from = state.from.calculateHash();}
        if (from != null && _context.banlist().isBanlisted(from)) {
            // Usually won't have connected, but may have been banlisted after connect.
            // Collapsed per peer: one banned peer keeps sending build requests, and a
            // live router wrote 61 of these from 3 peers in 10 minutes - the ban is the
            // finding, not each request that ran into it.
            // The id is the one value tying this refusal to the originator's own build log,
            // the same reason the throttled row carries it. The message can be gone by here.
            long reqId = state.msg != null ? state.msg.getUniqueId() : -1;
            _log.warnThrottled(bannedSenderKey(from), bannedSenderRow(from, reqId));
            mayDisconnectUnlessOurHop(from);
            return -1;
        }
        // get our own RouterInfo
        RouterInfo myRI = _context.router().getRouterInfo();
        if (myRI != null) {
            String caps = myRI.getCapabilities();
            if (caps != null && caps.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0) {
                    _context.statManager().addRateData(STAT_CONGESTION_DROP, 1);
                    if (_log.shouldWarn() && from != null) {
                        _log.warn("Dropped request from [" + from.toShortBase64() + "] -> Local congestion");
                    }
                    // Presence-only check: this is a hot path, unvalidated lookup is sufficient
                    DatabaseEntry de = _context.netDb().lookupLocallyWithoutValidation(from);
                    if (de != null && de.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                        RouterInfo fromRI = (RouterInfo) de;
                        String fromVersion = fromRI.getVersion();
                        // Count it when the requester is new enough to read our
                        // capability flags, so it should not have sent the request
                        // at all. Nothing is done to the requester beyond this count.
                        if (fromVersion != null && VersionComparator.comp(fromVersion, _minVersionHonorCaps) >= 0) {
                            _context.statManager().addRateData(STAT_CONGESTION_DROP_RECENT_VERSION, 1);
                        }
                    }
                    return -1;
            }
        }
        if (timeSinceReceived > (BuildRequestor.getRequestTimeout(_context)*3)) {
            // don't even bother, since we are so overloaded locally
            _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: Overloaded"));
            if (_log.shouldWarn()) {
                _log.warn("Refusing a stale tunnel request -> Too busy to decrypt it" +
                          " * Age: " + DataHelper.formatDuration(timeSinceReceived) +
                          " * MsgID: " + (state.msg != null ? String.valueOf(state.msg.getUniqueId()) : "unknown"));
            }
            _context.statManager().addRateData("tunnel.dropLoadDelay", timeSinceReceived);
            mayDisconnectUnlessOurHop(from);
            return -1;
        }
        // ok, this is not our own tunnel, so we need to do some heavy lifting
        // this not only decrypts the current hop's record, but encrypts the other records
        // with the enclosed reply key
        long beforeDecrypt = System.currentTimeMillis();
        BuildRequestRecord req = _processor.decrypt(state.msg, _context.routerHash(), _context.keyManager().getPrivateKey());
        long decryptTime = System.currentTimeMillis() - beforeDecrypt;
        _context.statManager().addRateData("tunnel.decryptRequestTime", decryptTime);
        if (decryptTime > 500 && _log.shouldWarn()) {
            _log.warn("Decrypting the tunnel request was slow -> Decrypt time: " +
                      DataHelper.formatDuration(decryptTime) +
                      " * MsgID: " + (state.msg != null ? String.valueOf(state.msg.getUniqueId()) : "unknown") +
                      " * Age: " + DataHelper.formatDuration(timeSinceReceived + decryptTime));
        }
        if (req == null) {
            _context.statManager().addRateData("tunnel.dropDecryptFail", 1);
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                // no records matched, or the decryption failed. bah
                if (_log.shouldInfo()) {
                    _log.info("Request could not be decrypted -> Dropping the build" +
                              " * From: [" + from.toShortBase64() + "]" +
                              " * MsgID: " + (state.msg != null ? String.valueOf(state.msg.getUniqueId()) : "unknown"));
                }
            }
            return -1;
        }

        Hash nextPeer = req.readNextIdentity();
        if (nextPeer == null) {
            mayDisconnectUnlessOurHop(from);
            return -1;
        }
        if (_context.banlist().isBanlisted(nextPeer)) {
            _context.statManager().addRateData("tunnel.buildBanHit", 1);
            if (_log.shouldInfo()) {
                // Report how long the banlist has held the peer. Old means the
                // ban predates this request and peer selection handed out a peer
                // the banlist already held; young means the ban landed during the
                // build and the selection was correct. Those need different
                // fixes, and the ban's duration class cannot tell them apart.
                // The cause says which subsystem banned the peer, and the count
                // says how many rejections were folded into this line.
                long dropNow = _context.clock().now();
                int suppressed = noteBanDrop(_banDropsSinceWarn, _lastBanDropWarn,
                                             dropNow, BAN_DROP_WARN_INTERVAL_MS);
                if (suppressed > 0) {
                    String cause = _context.banlist().getBanCause(nextPeer);
                    StringBuilder line = new StringBuilder(96);
                    line.append("Dropping tunnel request -> ")
                        .append(banDropWords(_context.banlist().getBanAge(nextPeer)))
                        .append(" * Next peer [").append(nextPeer.toShortBase64()).append(']');
                    if (cause != null) {line.append("\n* Cause: ").append(cause);}
                    // One tally form everywhere: the shorthand rides the line it
                    // counts, and the line it rides is re-wrapped at its last
                    // segment boundary when the tally would push it over the column.
                    // suppressed includes the rejection being reported, so the hidden
                    // repeats are one fewer.
                    _log.info(Log.placeTally(line.toString(), Log.suppressedTally(suppressed - 1)));
                }
            }
            countNextHopOutcome(NEXT_HOP_DROPPED, _log, _context.clock().now());
            mayDisconnectUnlessOurHop(from);
            return -1;
        }

        RouterInfo nextPeerInfo = _context.netDb().lookupRouterInfoLocally(nextPeer);
        if (nextPeerInfo == null) {
            long failNow = System.currentTimeMillis();
            long failedAt = nextHopFailAt(_lookupFailedAt, nextPeer, failNow, NEXT_HOP_FAIL_HOLD_MS);
            if (failedAt > 0) {
                // Still absent from the NetDb and already searched for inside the
                // hold: reject now instead of spending another full lookup grant
                // and a fan-out of NetDb queries on a key nobody answers.
                _context.statManager().addRateData("tunnel.nextHopFailHeld", 1);
                rejectUnresolvedJoin(state, req, nextPeer,
                                     "Next hop failed lookup " +
                                     DataHelper.formatDuration(nextHopFailAge(failNow, failedAt)) + " ago");
                return -1;
            }
            long lookupStartTime = System.currentTimeMillis();
            state.setLookupStartTime(lookupStartTime);
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int limit = lookupLimit(numTunnels, getMinLookupLimit(_context), getMaxLookupLimit(_context),
                                    getPercentLookupLimit(_context), _context.router().getUptime());
            if (attachLookupKey(_lookupKeys, nextPeer, limit)) {
                AtomicBoolean decremented = new AtomicBoolean(false);
                // Routine: 639 rows in 28 minutes, one per next hop that was not
                // in the NetDb. tunnel.buildLookupSuccess carries the outcome of
                // every one, so the row is detail, not a finding.
                _log.debugThrottled("build-nexthop-lookup-" + nextPeer.toShortBase64(),
                                    "Looking up next hop [" + nextPeer.toShortBase64() +
                                    "] -> Distinct lookups: " + _lookupKeys.size() + " / " + limit + req);
                _context.netDb().lookupRouterInfo(nextPeer, new HandleReq(_context, state, req, nextPeer, decremented),
                                                  new TimeoutReq(_context, state, req, nextPeer, decremented,
                                                                 MAX_NEXT_HOP_LOOKUP_RETRIES), getNextHopLookupTimeout(_context));
                scheduleLookupDeadline(state, nextPeer, decremented,
                                       MAX_NEXT_HOP_LOOKUP_RETRIES + 1);
                scheduleLookupBudgetDeadline(state, req, nextPeer, decremented,
                                             nextHopLookupDeadline(lookupStartTime,
                                                                   getNextHopLookupTimeout(_context),
                                                                   MAX_NEXT_HOP_LOOKUP_RETRIES + 1,
                                                                   BuildRequestor.getRequestTimeout(_context),
                                                                   getLookupBudgetShare(_context),
                                                                   LOOKUP_DEADLINE_MARGIN_MS));
            } else {
                int maxPending = getMaxPendingLookups(_context);
                if (_pendingLookups.size() < maxPending) {
                    _pendingLookups.offer(new PendingLookup(state, req, nextPeer));
                    _context.statManager().addRateData("tunnel.pendingLookupQueue", _pendingLookups.size());
                    if (_log.shouldInfo()) {
                        _log.info("Queuing pending lookup for [" + nextPeer.toShortBase64() +
                                  "] -> Queue size: " + _pendingLookups.size() + " / Lookups: " + _lookupKeys.size() + " / " + limit + req);
                    }
                } else {
                    // No explicit reject is possible here: the build reply can
                    // only travel back through the next hop we failed to
                    // resolve, so the originator sees a timeout. The pending
                    // queue and its stale window keep these drops rare.
                    _context.statManager().addRateData("tunnel.dropLookupThrottle", 1);
                    if (_log.shouldInfo()) {
                        _log.info("Dropping tunnel build -> Lookup queue full" +
                                  " * MsgID: " + (state.msg != null ? String.valueOf(state.msg.getUniqueId()) : "unknown") +
                                  " * Lookups queued: " + _pendingLookups.size());
                    }
                }
                return -1;
            }
            return -1;
        } else {
            long beforeHandle = System.currentTimeMillis();
            handleReq(nextPeerInfo, state, req, nextPeer);
            long handleTime = System.currentTimeMillis() - beforeHandle;
            long msgId = 0;
            if (state.msg != null) {msgId = state.msg.getUniqueId();}
            if (_log.shouldDebug()) {
                String nextHop = (nextPeer != null) ? "and next hop [" + nextPeer.toShortBase64() + "] is known" : "";
                String fromHash = from != null ? from.toString() : "Unknown";
                if (handleTime > 0) {
                    _log.debug(String.format(
                        "Build tunnel request (MsgID %s) handled in %s %s -> Decrypted in: %s" +
                        " * Elapsed since received: %s" +
                        (from != null ? "\n* From: %s" : "") +
                        "\n* %s",
                        msgId, DataHelper.formatDuration(handleTime), nextHop,
                        DataHelper.formatDuration(decryptTime), DataHelper.formatDuration(timeSinceReceived),
                        fromHash, req));
                } else {
                    _log.debug(String.format(
                        "Build tunnel request (MsgID %s) handled %s" +
                        (from != null ? "\n* From: %s" : "") +
                        "\n* %s",
                        msgId, nextHop, fromHash, req));

                }
            }
            return handleTime;
        }
    }

    /**
     * <p>This request is actually a reply, process it as such.
     *
     * @param state the received end message holding the reply records
     */
    private void handleRequestAsInboundEndpoint(BuildEndMessageState state) {
        int records = state.msg.getRecordCount();
        TunnelBuildReplyMessage msg;
        if (state.msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE) {msg = new ShortTunnelBuildReplyMessage(_context, records);}
        else if (records == TunnelBuildMessageBase.MAX_RECORD_COUNT) {msg = new TunnelBuildReplyMessage(_context);}
        else {msg = new VariableTunnelBuildReplyMessage(_context, records);}
        for (int i = 0; i < records; i++) {msg.setRecord(i, state.msg.getRecord(i));}
        msg.setUniqueId(state.msg.getUniqueId());
        handleReply(msg, state.cfg, System.currentTimeMillis() - state.recvTime);
    }

    /** <p>Job that forwards one build request after its lookup. */
    private class HandleReq extends JobImpl {
        /** <p>The build message being handled. */
        private final BuildMessageState _state;
        /** <p>The record of the request being answered. */
        private final BuildRequestRecord _req;
        /** <p>The next hop the lookup found. */
        private final Hash _nextPeer;
        /** <p>Guard so the pending count drops only once. */
        private final AtomicBoolean _decremented;
        /** <p>Time the next-hop lookup began. */
        private final long lookupStartTime;

        /**
         * <p>Prepares to forward one build request.
         *
         * @param ctx the router doing the forwarding
         * @param state the build message to handle
         * @param req the record of the request
         * @param nextPeer the next hop found
         * @param decremented guard so the pending count drops once
         */
        HandleReq(RouterContext ctx, BuildMessageState state, BuildRequestRecord req, Hash nextPeer, AtomicBoolean decremented) {
            super(ctx);
            _state = state;
            _req = req;
            _nextPeer = nextPeer;
            _decremented = decremented;
            this.lookupStartTime = _state.getLookupStartTime();
        }

        /**
         * <p>The name of this job.
         *
         * @return the job name used for logging and identification
         */
        @Override
        public String getName() {return "Defer Tunnel Join Processing";}

        /**
         * <p>Complete the join request once the next hop is found.
         */
        @Override
        public void runJob() {
            long now = System.currentTimeMillis();

            if (_log.shouldDebug()) {
                _log.debug("Request " + _state.msg.getUniqueId() + " handled with a successful deferred lookup: " + _req);
            }
            RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(_nextPeer);
            if (ri != null && _state.claimHandled()) {
                long lookupTime = now - lookupStartTime;
                handleReq(ri, _state, _req, _nextPeer);
                getContext().statManager().addRateData("tunnel.buildLookupSuccess", 1);
                if (lookupTime > 0) {
                    getContext().statManager().addRateData("tunnel.nextHopLookupSuccessTime", lookupTime);
                }
                if (_log.shouldInfo()) {
                    _log.info("Deferred lookup succeeded for [" +
                              _nextPeer.toShortBase64() +
                              "] -> Took: " + DataHelper.formatDuration(lookupTime));
                }
            } else if (ri == null) {
                // Routine: 263 rows in 28 minutes. The request stays pending and
                // the next build pass retries it, and tunnel.buildLookupSuccess
                // already counts every miss.
                _log.debugThrottled("build-deferred-lookup-miss-" + _nextPeer.toShortBase64(),
                                    "Deferred lookup found no RouterInfo for [" +
                                    _nextPeer.toShortBase64() + "] -> Request left pending");
                if (_log.shouldDebug()) {
                    _log.debug("Request " + _state.msg.getUniqueId() +
                               " left pending after the deferred lookup" + _req);
                }
                getContext().statManager().addRateData("tunnel.buildLookupSuccess", 0);
            }
            if (!_decremented.getAndSet(true)) {
                releaseLookupKey(_lookupKeys, _nextPeer);
                drainPendingLookups();
            }
        }
    }

    /** <p>Job that times out one unanswered build request. */
    private class TimeoutReq extends JobImpl {
        /** <p>The build message being timed out. */
        private final BuildMessageState _state;
        /** <p>The record of the request being timed out. */
        private final BuildRequestRecord _req;
        /** <p>The next hop that never answered. */
        private final Hash _nextPeer;
        /** <p>Guard so the pending count drops only once. */
        private final AtomicBoolean _decremented;
        /** <p>Retries still allowed for this request. */
        private final int _retriesLeft;

        /**
         * <p>Prepares to time out one build request.
         *
         * @param ctx the router doing the timing out
         * @param state the build message to time out
         * @param req the record of the request
         * @param nextPeer the next hop that never answered
         * @param decremented guard so the pending count drops once
         * @param retriesLeft retries still allowed
         */
        TimeoutReq(RouterContext ctx, BuildMessageState state, BuildRequestRecord req, Hash nextPeer,
                   AtomicBoolean decremented, int retriesLeft) {
            super(ctx);
            _state = state;
            _req = req;
            _nextPeer = nextPeer;
            _decremented = decremented;
            _retriesLeft = retriesLeft;
        }

        /**
         * <p>The name of this job.
         *
         * @return the job name used for logging and identification
         */
        @Override
        public String getName() {return "Timeout Locating Peer for Tunnel Join";}

        /**
         * <p>The next-hop lookup ran out of time.  First re-check the local
         * netdb — the RI may have landed just as the timeout fired, which
         * turns the common race into a success.  If it really is a local
         * miss, retry the lookup once while the originator's budget still
         * allows a full second attempt: the timeout is not evidence against
         * the peer, and rejecting threw away builds a retry completes.
         * Only when the budget is exhausted (or retries are used up) is the
         * request rejected.  The reject leaves the peer's profile untouched
         * and any established connection kept: blaming healthy peers here
         * degraded selection quality over time, and mayDisconnect() shed
         * connections that later builds could have used.
         */
        @Override
        public void runJob() {
            RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(_nextPeer);
            if (ri != null) {
                if (_state.claimHandled()) {
                    long started = _state.getLookupStartTime();
                    long lookupTime = started > 0 ? System.currentTimeMillis() - started : 0;
                    getContext().statManager().addRateData("tunnel.buildLookupSuccess", 1);
                    if (lookupTime > 0) {
                        getContext().statManager().addRateData("tunnel.nextHopLookupSuccessTime", lookupTime);
                    }
                    if (_log.shouldInfo()) {
                        _log.info("Lookup for next hop completed at timeout boundary after " +
                                  lookupTime + "ms, handling " + _req);
                    }
                    handleReq(ri, _state, _req, _nextPeer);
                } else if (_log.shouldInfo()) {
                    _log.info("Lookup for [" + _nextPeer.toShortBase64() + "] completed after the timeout fired" +
                              " -> Ignoring the reply * MsgID: " + _state.msg.getUniqueId());
                }
            } else if (shouldRetryLookup(_retriesLeft, _state.getLookupStartTime(),
                                         System.currentTimeMillis(),
                                         getNextHopLookupTimeout(_context),
                                         BuildRequestor.getRequestTimeout(_context),
                                         getLookupBudgetShare(_context))) {
                getContext().statManager().addRateData("tunnel.buildLookupRetry", 1);
                if (_log.shouldInfo()) {
                    _log.info("Retrying lookup for next hop [" + _nextPeer.toShortBase64() +
                              "] -> " + (_retriesLeft - 1) + " attempts left * MsgID: " + _state.msg.getUniqueId());
                }
                // State stays unclaimed and the lookup key held — the shared
                // deadline was scheduled for the full attempt chain.
                getContext().netDb().lookupRouterInfo(_nextPeer,
                        new HandleReq(_context, _state, _req, _nextPeer, _decremented),
                        new TimeoutReq(_context, _state, _req, _nextPeer, _decremented, _retriesLeft - 1),
                        getNextHopLookupTimeout(_context));
                return;
            } else if (_state.claimHandled()) {
                rejectUnresolvedJoin(_state, _req, _nextPeer, "Lookup for next hop failed");
            } else if (_log.shouldInfo()) {
                _log.info("Lookup for [" + _nextPeer.toShortBase64() + "] completed after the timeout fired" +
                          " -> Ignoring the reply * MsgID: " + _state.msg.getUniqueId());
            }

            if (!_decremented.getAndSet(true)) {
                releaseLookupKey(_lookupKeys, _nextPeer);
                drainPendingLookups();
            }
        }
    }

    /**
     * <p>A pending lookup request waiting for a concurrent lookup slot.
     *
     * @since 0.9.70+
     */
    private static class PendingLookup {
        /** <p>The message waiting on a next-hop lookup. */
        final BuildMessageState state;
        /** <p>The record of the waiting request. */
        final BuildRequestRecord req;
        /** <p>The next hop found for it. */
        final Hash nextPeer;
        /** <p>Time the lookup was queued. */
        final long queuedTime;

        /**
         * <p>Records a request waiting on a next-hop lookup.
         *
         * @param state the waiting message
         * @param req the record of the request
         * @param nextPeer the hop found
         */
        PendingLookup(BuildMessageState state, BuildRequestRecord req, Hash nextPeer) {
            this.state = state;
            this.req = req;
            this.nextPeer = nextPeer;
            this.queuedTime = System.currentTimeMillis();
        }
    }

    /**
     * <p>Drain the pending lookup queue, starting lookups for entries
     * while we have capacity. Discard stale entries.
     *
     * @since 0.9.70+
     */
    private void drainPendingLookups() {
        int numTunnels = _context.tunnelManager().getParticipatingCount();
        int limit = lookupLimit(numTunnels, getMinLookupLimit(_context), getMaxLookupLimit(_context),
                                getPercentLookupLimit(_context), _context.router().getUptime());
        long maxAge = pendingLookupMaxAge(BuildRequestor.getRequestTimeout(_context),
                                          getNextHopLookupTimeout(_context),
                                          getLookupBudgetShare(_context));

        PendingLookup pending;
        while ((pending = _pendingLookups.pollFirst()) != null) {
            long age = System.currentTimeMillis() - pending.queuedTime;
            if (age > maxAge) {
                if (_log.shouldInfo()) {
                    _log.info("Discarding stale pending lookup for [" + pending.nextPeer.toShortBase64() + "] after " + age + "ms");
                }
                _context.statManager().addRateData("tunnel.dropLookupStale", 1);
                continue;
            }
            // Presence-only check: this is a hot path, unvalidated lookup is sufficient
            DatabaseEntry de = _context.netDb().lookupLocallyWithoutValidation(pending.nextPeer);
            if (de != null && de.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                RouterInfo ri = (RouterInfo) de;
                handleReq(ri, pending.state, pending.req, pending.nextPeer);
                continue;
            }
            if (!attachLookupKey(_lookupKeys, pending.nextPeer, limit)) {
                // Re-insert at the head so FIFO order is preserved for the
                // next drain once a lookup slot frees up.
                _pendingLookups.addFirst(pending);
                break;
            }
            AtomicBoolean decremented = new AtomicBoolean(false);
            if (_log.shouldInfo()) {
                _log.info("Draining pending lookup for [" + pending.nextPeer.toShortBase64() +
                          "] -> Distinct lookups: " + _lookupKeys.size() + " / " + limit);
            }
            _context.netDb().lookupRouterInfo(pending.nextPeer,
                new HandleReq(_context, pending.state, pending.req, pending.nextPeer, decremented),
                new TimeoutReq(_context, pending.state, pending.req, pending.nextPeer, decremented,
                               MAX_NEXT_HOP_LOOKUP_RETRIES),
                getNextHopLookupTimeout(_context));
            scheduleLookupDeadline(pending.state, pending.nextPeer, decremented,
                                   MAX_NEXT_HOP_LOOKUP_RETRIES + 1);
        }
    }

    /**
     * <p>Register the per-reason counters for build rejections we send back.
     * <p>
     * Split out from the constructor so a test can prove that every name
     * rejectStatName() hands to addRateData() is registered here. An unregistered
     * name is dropped silently by StatManager.addRateData(), which is how the
     * earlier "tunnel.reject." + response form measured nothing for its whole life.
     *
     * @param mgr the stat manager to register the counters with
     * @param periods the rate periods, normally RateConstants.SHORT_TERM_RATES
     * @since 0.9.72+
     */
    static void createRejectStats(StatManager mgr, long[] periods) {
        mgr.createRequiredRateStat("tunnel.rejectBandwidth",
                                   "Rejected tunnel build (bandwidth)",
                                   "Tunnels [Participating]", periods);
        mgr.createRequiredRateStat("tunnel.rejectTransient",
                                   "Rejected tunnel build (transient overload)",
                                   "Tunnels [Participating]", periods);
        mgr.createRequiredRateStat("tunnel.rejectProbabilistic",
                                   "Rejected tunnel build (probabilistic throttle)",
                                   "Tunnels [Participating]", periods);
    }

    /**
     * <p>Stat name for the rejection reason we answer a build request with, or null
     * if that reason has no stat.
     * <p>
     * A table rather than "tunnel.reject." + response: the concatenated names were
     * never registered, so StatManager.addRateData() dropped every write and the
     * router had no count of why it was rejecting builds, while the concatenation
     * allocated a string per rejection on a path a remote peer can inflate.
     *
     * @param response the TunnelHistory reject code
     * @return the registered stat name, or null if the code has none
     * @since 0.9.72+
     */
    static String rejectStatName(int response) {
        switch (response) {
            case TunnelHistory.TUNNEL_REJECT_BANDWIDTH:
                return "tunnel.rejectBandwidth";
            case TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD:
                return "tunnel.rejectTransient";
            case TunnelHistory.TUNNEL_REJECT_PROBABALISTIC_REJECT:
                return "tunnel.rejectProbabilistic";
            default:
                return null;
        }
    }

    /**
     * <p>Actually process the request and send the reply.
     * <p>
     * Todo: Replies are not subject to RED for bandwidth reasons,
     * and the bandwidth is not credited to any tunnel.
     * If we did credit the reply to the tunnel, it would
     * prevent the classification of the tunnel as 'inactive' on tunnels.jsp.
     *
     * @param nextPeerInfo the local RouterInfo of the next hop to forward toward
     * @param state the received build message with sender hash and receive time
     * @param req the decrypted request record to act on
     * @param nextPeer hash of the next hop this request is addressed to
     */
    private void handleReq(RouterInfo nextPeerInfo, BuildMessageState state, BuildRequestRecord req, Hash nextPeer) {
        long ourId = req.readReceiveTunnelId();
        long nextId = req.readNextTunnelId();
        boolean isInGW = req.readIsInboundGateway();
        boolean isOutEnd = req.readIsOutboundEndpoint();
        int bantime = 10*60*1000;
        int period = bantime / 60 / 1000;
        Hash from = state.fromHash;
        if (from == null && state.from != null) {from = state.from.calculateHash();}
        final boolean shouldThrottle = getShouldThrottle(_context);
        final boolean shouldLog = _log.shouldWarn();
        String fromPeer = (shouldLog && from != null ? from.toShortBase64() : "");
        String nextHop = (shouldLog && nextPeer != null ? nextPeer.toShortBase64() : "");
        // Warning! from could be null, but should only happen if we will be IBGW and it came from us as OBEP
        if (isInGW && isOutEnd) {
            _context.statManager().addRateData("tunnel.rejectHostile", 1);
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (Inbound Gateway & Outbound Endpoint)", bantime);
                _context.banlist().banlistRouter(from, "Hostile Tunnel Request (Inbound Gateway & Outbound Endpoint)", null, null, System.currentTimeMillis() + bantime);
                if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period + "m -> Hostile Tunnel Request (Inbound Gateway & Outbound Endpoint)");}
            } else if (shouldLog) {_log.warn("Dropping hostile tunnel request from unknown router -> Inbound Gateway & Outbound Endpoint");}
            return;
        }
        if (ourId <= 0 || ourId > TunnelId.MAX_ID_VALUE || nextId <= 0 || nextId > TunnelId.MAX_ID_VALUE) {
            _context.statManager().addRateData("tunnel.rejectHostile", 1);
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (BAD Tunnel ID)", bantime);
                _context.banlist().banlistRouter(from, "Hostile Tunnel Request (BAD Tunnel ID)", null, null, System.currentTimeMillis() + bantime);
                if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period + "m -> Hostile Tunnel Request (BAD TunnelID)");}
            } else if (shouldLog) {_log.warn("Dropping HOSTILE Tunnel Request from UNKNOWN -> BAD Tunnel ID");}
            return;
        }
        // Loop checks
        if ((!isOutEnd) && _context.routerHash().equals(nextPeer)) {
            _context.statManager().addRateData("tunnel.rejectHostile", 1);
            // We are 2 hops in a row? Drop it without a reply.
            // No way to recognize if we are every other hop, but see below
            // old i2pd
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (double hop)", bantime);
                _context.banlist().banlistRouter(from, "Hostile Tunnel Request (double hop)", null, null, System.currentTimeMillis() + bantime);
                if (_log.shouldWarn())
                    _log.warn("Banning [" + fromPeer + "] for " + period +
                          "m -> Hostile Tunnel Request, we are 2 hops in a row");
            } else if (shouldLog) {_log.warn("Dropping HOSTILE Tunnel Request from UNKNOWN -> We are the next hop");}
            return;
        }
        if (!isInGW) {
            // if from is null, it came via OutboundMessageDistributor.distribute(),
            // i.e. we were the OBEP, which is fine if we're going to be an IBGW
            // but if not, something is seriously wrong here.
            if (from == null || _context.routerHash().equals(from)) {
                _context.statManager().addRateData("tunnel.rejectHostile", 1);
                if (from != null) {
                    mayDisconnectUnlessOurHop(from);
                    _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (previous hop)", bantime);
                    _context.banlist().banlistRouter(from, "Hostile Tunnel Request (previous hop)", null, null, System.currentTimeMillis() + bantime);
                    if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period +
                                   "m -> Hostile Tunnel Request, we are the previous hop");}
                } else if (shouldLog) {_log.warn("Dropping HOSTILE Tunnel Request from UNKNOWN -> We are the previous hop");}
                return;
            }
        }
        if ((!isOutEnd) && (!isInGW)) {
            // Previous and next hop the same? Don't help somebody be evil. Drop it without a reply.
            // A-B-C-A is not preventable
            if (nextPeer != null && nextPeer.equals(from)) {
                // i2pd does this
                _context.statManager().addRateData("tunnel.rejectHostile", 1);
                if (from != null) {
                    mayDisconnectUnlessOurHop(from);
                    _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (duplicate hops)", bantime);
                    _context.banlist().banlistRouter(from, "Hostile Tunnel Request (duplicate hops)", null, null, System.currentTimeMillis() + bantime);
                    if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period + "m -> Hostile Tunnel Request (duplicate hops in chain)");}
                } else if (shouldLog) {_log.warn("Dropping HOSTILE Tunnel Request from UNKNOWN -> Previous and next hop are the same");}
                return;
            }
        }
        long time = req.readRequestTime();
        long now = System.currentTimeMillis();
        boolean isEC = _context.keyManager().getPrivateKey().getType() == EncType.ECIES_X25519;
        long timeDiff;
        long maxAge;
        if (isEC) {
            // time is in minutes, rounded down.
            long roundedNow = (now / (60*1000L)) * (60*1000L);
            timeDiff = roundedNow - time;
            maxAge = getMaxRequestAgeEcies(_context);
        } else {
            // time is in hours, rounded down.
            // tunnel-alt-creation.html specifies that this is enforced +/- 1 hour but it was not.
            // As of 0.9.16, allow + 5 minutes to - 65 minutes.
            long roundedNow = (now / (60*60*1000L)) * (60*60*1000L);
            timeDiff = roundedNow - time;
            maxAge = getMaxRequestAge(_context);
        }
        if (timeDiff > maxAge) {
            _context.statManager().addRateData("tunnel.rejectTooOld", 1);
            if (_log.shouldWarn()) {
                _log.warn("Dropping HOSTILE Tunnel Request -> Too old, a possible replay attack * Age: " + DataHelper.formatDuration(timeDiff) + req);
            }
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (possible replay attack)", bantime);
                _context.banlist().banlistRouter(from, "Hostile Tunnel Request (possible replay attack)", null, null, System.currentTimeMillis() + bantime);
                if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period + "m -> Hostile Tunnel Request (too old, a possible replay attack)");}
            }
            return;
        }
        if (timeDiff < 0 - getMaxRequestFuture(_context)) {
            _context.statManager().addRateData("tunnel.rejectFuture", 1);
            if (_log.shouldWarn()) {
                _log.warn("Dropping HOSTILE Tunnel Request -> Too far in future " + DataHelper.formatDuration(0 - timeDiff) + req);
            }
            if (from != null) {
                mayDisconnectUnlessOurHop(from);
                _banLogger.logBan(from, getIPPortFromHash(from), "Hostile Tunnel Request (too far in future)", bantime);
                _context.banlist().banlistRouter(from, "Hostile Tunnel Request (too far in future)", null, null, System.currentTimeMillis() + bantime);
                if (shouldLog) {_log.warn("Banning [" + fromPeer + "] for " + period + "m -> Hostile Tunnel Request (too far in future)");}
            }
            return;
        }
        int response;
        if (_context.router().isHidden()) {
            _context.throttle().setTunnelStatus("[hidden]" + _x("Declining requests" + ":" + _x("Hidden Mode")));
            response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
        } else {response = _context.throttle().acceptTunnelRequest();}
        if (response == 0) {
            int type = req.readLayerEncryptionType(); // only in short build request, otherwise 0
            if (type != 0) {
                if (shouldLog) {_log.warn("Unsupported layer encryption type: " + type);}
                response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
            }
        }
        long recvDelay = now - state.recvTime;
        if (response == 0) {
            float pDrop = ((float) recvDelay) / (float) (BuildRequestor.getRequestTimeout(_context)*3);
            pDrop = (float)Math.pow(pDrop, 16);
            if (_context.random().nextFloat() < pDrop) {
                _context.statManager().addRateData("tunnel.rejectOverloaded", recvDelay);
                _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Declining Tunnel Requests" + ":<br>" + _x("Request overload")));
                response = TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD;
            } else {
                _context.statManager().addRateData("tunnel.acceptLoad", recvDelay);
            }
        }
        /*
         * Being a IBGW or OBEP generally leads to more connections, so if we are
         * approaching our connection limit (i.e. !haveCapacity()),
         * reject this request.
         *
         * Don't do this for class N or O, under the assumption that they are already talking
         * to most of the routers, so there's no reason to reject. This may drive them
         * to their conn. limits, but it's hopefully a temporary solution to the
         * tunnel build congestion. As the net grows this will have to be revisited.
         */
        RouterInfo ri = _context.router().getRouterInfo();
        if (response == 0) {
            if (ri == null) {response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;} // ?? We should always have a RI
            else {
                char bw = ri.getBandwidthTier().charAt(0);
                if (bw != 'N' && bw != 'O' && bw != 'P' && bw != 'X' &&
                    ((isInGW && !_context.commSystem().haveInboundCapacity(93)) ||
                    (isOutEnd && !_context.commSystem().haveOutboundCapacity(97)))) {
                    _context.statManager().addRateData("tunnel.rejectConnLimits", 1);
                    _context.throttle().setTunnelStatus("[rejecting/max]" + _x("Declining Tunnel Requests" + ":<br>" + _x("Connection limit reached")));
                    response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
                }
            }
        }
        // Check participating throttle counters for previous and next hops
        // This is at the end as it compares to a percentage of created tunnels.
        // We may need another counter above for requests.
        if (response == 0 && !isInGW && _throttler != null && from != null && shouldThrottle) {
            ParticipatingThrottler.Result result = _throttler.shouldThrottle(from);
            if (result == ParticipatingThrottler.Result.DROP) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping Tunnel Request at previous hop (throttled) -> [" + fromPeer + "]" + req);
                }
                _context.statManager().addRateData("tunnel.rejectHopThrottle", 1);
                _context.throttle().setTunnelStatus("[rejecting/transit]" + _x("Transit throttle drop"));
                return;
            }
            if (result == ParticipatingThrottler.Result.REJECT) {
                if (_log.shouldInfo()) {
                    _log.info("Rejecting Tunnel Request at previous hop (throttled) -> [" + fromPeer + "]" + req);
                }
                _context.statManager().addRateData("tunnel.rejectHopThrottle", 1);
                _context.throttle().setTunnelStatus("[rejecting/transit]" + _x("Transit throttle reject"));
                response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
            }
        }
        if (response == 0 && (!isOutEnd) && _throttler != null && shouldThrottle) {
            // Consult-only for the next hop: this request did not advance its
            // counter, so it must not DROP or ban on it.
            ParticipatingThrottler.Result result = _throttler.shouldThrottle(nextPeer, false);
            if (result == ParticipatingThrottler.Result.DROP) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping Tunnel Request at next hop (throttled) -> [" + nextHop + "]" + req);
                }
                _context.statManager().addRateData("tunnel.rejectHopThrottle", 1);
                _context.throttle().setTunnelStatus("[rejecting/transit]" + _x("Transit throttle drop"));
            }
            if (result == ParticipatingThrottler.Result.REJECT) {
                if (_log.shouldInfo()) {
                    _log.info("Rejecting Tunnel Request at next hop (throttled) -> [" + nextHop + "]" + req);
                }
                _context.statManager().addRateData("tunnel.rejectHopThrottle", 1);
                _context.throttle().setTunnelStatus("[rejecting/transit]" + _x("Transit throttle reject"));
                response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
            }
        }
        // BW params - validate the requester's proposal; a malformed or out-of-range
        // value rejects the build. The proposal itself does not size the tunnel.
        if (response == 0) {
            Properties props = req.readOptions();
            if (props != null && !props.isEmpty()) {
                if (!validBandwidthOption(props.getProperty(BuildRequestor.PROP_MIN_BW)) ||
                    !validBandwidthOption(props.getProperty(BuildRequestor.PROP_REQ_BW)))
                    response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
                else if (isInGW &&
                         !validBandwidthOption(props.getProperty(BuildRequestor.PROP_MAX_BW)))
                    response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
            }
        }
        HopConfig cfg = null;
        if (response == 0) {
            cfg = new HopConfig();
            cfg.setCreation(now);
            cfg.setExpiration(now + 10*60*1000L);
            cfg.setIVKey(req.readIVKey());
            cfg.setLayerKey(req.readLayerKey());
            if (isInGW) {
                // default
            } else {
                if (from != null) {cfg.setReceiveFrom(from);}
                else {return;} // b0rk
            }
            cfg.setReceiveTunnelId(ourId);
            if (isOutEnd) {
                // default
                //cfg.setSendTunnelId(null);
            } else {
                cfg.setSendTo(nextPeer);
                cfg.setSendTunnelId(nextId);
            }
            cfg.setAllocatedBW(RouterThrottleImpl.getMinBandwidthFloorPerTunnel(_context));
            if (_log.shouldDebug())
                _log.debug("Tunnel join - Allocated: " + formatBandwidth(cfg.getAllocatedBW()));
            // now "actually" join
            boolean success;
            if (isOutEnd) {success = _context.tunnelDispatcher().joinOutboundEndpoint(cfg);}
            else if (isInGW) {success = _context.tunnelDispatcher().joinInboundGateway(cfg);}
            else {success = _context.tunnelDispatcher().joinParticipant(cfg);}
            if (!success) {
                // Dup Tunnel ID. This can definitely happen (birthday paradox).
                // Probability in 11 minutes (per hop type):
                // 0.1% for 2900 tunnels; 1% for 9300 tunnels
                response = TunnelHistory.TUNNEL_REJECT_BANDWIDTH;
                if (shouldLog) {_log.warn("Duplicate TunnelID failure" + req);}
            }
        }
        // determination of response is now complete
        if (response != 0) {
            String rejectStat = rejectStatName(response);
            if (rejectStat != null)
                _context.statManager().addRateData(rejectStat, 1);
            _context.messageHistory().tunnelRejected(from, new TunnelId(ourId), nextPeer, Integer.toString(response));
            mayDisconnectUnlessOurHop(from);
            // Connection congestion control:
            // If we rejected the request, are near our conn limits, and aren't connected to the next hop,
            // just drop it.
            // 96% = between control measures in Transports and 97% rejection above
            if ((!_context.routerHash().equals(nextPeer)) &&
                (!_context.commSystem().haveOutboundCapacity(96)) &&
                (!_context.commSystem().isEstablished(nextPeer))) {
                _context.statManager().addRateData("tunnel.dropConnLimits", 1);
                countNextHopOutcome(NEXT_HOP_DROPPED, _log, _context.clock().now());
                if (shouldLog) {_log.warn("Dropping Tunnel Request -> Congestion control enabled (close to our limit)" + req);}
                return;
            }
        } else if (isInGW && from != null) {mayDisconnectUnlessOurHop(from);} // we're the start of the tunnel, no use staying connected
        if (_log.shouldDebug()) {
            _log.debug("Responding to MsgID " + state.msg.getUniqueId() +
                       (recvDelay >= 1 ? " after " + recvDelay + "ms" : "") +
                       " with response #" + response + " from " +
                       (from != null ? "[" + fromPeer + "]" : "tunnel") + req);
        }
        countNextHopOutcome(NEXT_HOP_REPLIED, _log, _context.clock().now());
        int records = state.msg.getRecordCount();
        int ourSlot = -1;
        for (int j = 0; j < records; j++) {
            if (state.msg.getRecord(j) == null) {
                ourSlot = j;
                break;
            }
        }
        EncryptedBuildRecord reply;
        if (isEC) {
            // We never report available bandwidth, so the EC reply carries no options
            Properties props = EmptyProperties.INSTANCE;
            if (state.msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE) {
                reply = BuildResponseRecord.createShort(_context, response, req.getChaChaReplyKey(), req.getChaChaReplyAD(), props, ourSlot);
            } else {
                reply = BuildResponseRecord.create(_context, response, req.getChaChaReplyKey(), req.getChaChaReplyAD(), props);
            }
        } else {
            reply = BuildResponseRecord.create(_context, response, req.readReplyKey(), req.readReplyIV(), state.msg.getUniqueId());
        }
        state.msg.setRecord(ourSlot, reply);
        if (_log.shouldDebug()) {
            _log.debug("Read slot #" + ourSlot + " holding reply MsgID " + req.readReplyMessageId() + " -> " +
                       (response == 0 ? "Rejected" : "Accepted") +
                       (recvDelay >= 1 ? " in " + recvDelay + "ms" : "") + req);
        }
        // now actually send the response
        long expires = now + getNextHopLookupTimeout(_context);
        if (!isOutEnd) {
            TunnelBuildMessage nextMessage = state.msg;
            nextMessage.setUniqueId(req.readReplyMessageId());
            nextMessage.setMessageExpiration(expires);
            OutNetMessage msg = new OutNetMessage(_context, nextMessage, expires, PRIORITY, nextPeerInfo);
            if (response == 0) {msg.setOnFailedSendJob(new TunnelBuildNextHopFailJob(_context, cfg));}
            _context.outNetMessagePool().add(msg);
        } else {
            // We are the OBEP.
            // send it to the reply tunnel on the reply peer within a new TunnelBuildReplyMessage
            // (enough layers jrandom?)
            TunnelBuildReplyMessage replyMsg;
            if (state.msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE) {
                OutboundTunnelBuildReplyMessage otbrm  = new OutboundTunnelBuildReplyMessage(_context, records);
                replyMsg = otbrm;
            } else if (records == TunnelBuildMessageBase.MAX_RECORD_COUNT) {replyMsg = new TunnelBuildReplyMessage(_context);}
            else {replyMsg = new VariableTunnelBuildReplyMessage(_context, records);}
            for (int i = 0; i < records; i++) {replyMsg.setRecord(i, state.msg.getRecord(i));}
            replyMsg.setUniqueId(req.readReplyMessageId());
            replyMsg.setMessageExpiration(expires);
            boolean replyGwIsUs = _context.routerHash().equals(nextPeer);
            I2NPMessage outMessage;
            if (!replyGwIsUs && state.msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE) {
                outMessage = MessageWrapper.wrap(_context, replyMsg, req.readGarlicKeys()); // garlic encrypt
                if (outMessage == null) {
                    if (shouldLog) {_log.warn("OutboundTunnelBuildReplyMessage encryption failure");}
                    return;
                }
            } else {outMessage = replyMsg;}
            TunnelGatewayMessage m = new TunnelGatewayMessage(_context);
            m.setMessage(outMessage);
            m.setMessageExpiration(expires);
            m.setTunnelId(new TunnelId(nextId));
            if (replyGwIsUs) {
                // ok, we are the gateway, so inject it
                _context.tunnelDispatcher().dispatch(m);
                if (_log.shouldDebug()) {
                    _log.debug("We are the reply gateway for " + nextId + " when replying to ReplyMessage " + req);
                }
            } else {
                // ok, the gateway is some other peer, shove 'er across
                OutNetMessage outMsg = new OutNetMessage(_context, m, expires, PRIORITY, nextPeerInfo);
                if (response == 0) {outMsg.setOnFailedSendJob(new TunnelBuildNextHopFailJob(_context, cfg));}
                _context.outNetMessagePool().add(outMsg);
            }
        }
    }

    /**
     * <p>Is this a bandwidth a requester may propose in a build request?
     * <p>The m, r and l build options are kilobytes per second, and this hop only
     * decides whether the proposal is well-formed - it does not size the tunnel
     * from it. A negative floor, or a figure too large to survive conversion to
     * bytes per second, is not a proposal at all: a stock peer rejects both, so
     * agreeing to one here only builds a tunnel whose other end keeps rejecting
     * its own numbers.
     *
     * @param value the option's value in KBps, or null when the requester did not
     *              send the option
     * @return false only if the value is present and is not a KBps figure that
     *         still fits an int when multiplied by 1000
     * @since 0.9.72+
     */
    static boolean validBandwidthOption(String value) {
        if (value == null)
            return true;
        int kbps;
        try {
            kbps = Integer.parseInt(value);
        } catch (NumberFormatException nfe) {
            return false;
        }
        return kbps >= 0 && kbps <= Integer.MAX_VALUE / 1000;
    }

    /**
     * <p>The number of inbound build messages queued.
     *
     * @return the inbound build queue size
     */
    public int getInboundBuildQueueSize() {return _inboundBuildMessages.size();}

    /**
     * <p>Handle incoming Tunnel Build Messages, which are generally requests to us,
     * but could also be the reply where we are the IBEP.
     */
    private class TunnelBuildMessageHandlerJobBuilder implements HandlerJobBuilder {
        /** <p>Builds the job that handles a build request. */
        private TunnelBuildMessageHandlerJobBuilder() {}

        /**
         * <p>Either from or fromHash may be null, but both should be null only if
         * we're to be a IBGW and it came from us as a OBEP.
         */
        @Override
        public Job createJob(I2NPMessage receivedMessage, RouterIdentity from, Hash fromHash) {
            // need to figure out if this is a reply to an inbound Tunnel Request (where we are the
            // endpoint, receiving the request at the last hop)
            long reqId = receivedMessage.getUniqueId();
            PooledTunnelCreatorConfig cfg = _exec.removeFromBuilding(reqId, RemovalReason.ENDPOINT_REQUEST);
            boolean shouldThrottle = getShouldThrottle(_context);
            if (cfg != null) {
                if (!cfg.isInbound()) { // shouldnt happen - should we put it back?
                    _log.error("Received TunnelBuildMessage for an outbound tunnel configuration: " + cfg.toShortString());
                }
                BuildEndMessageState state = new BuildEndMessageState(cfg, receivedMessage);
                handleRequestAsInboundEndpoint(state);
            } else {
                if (_exec.wasRecentlyBuilding(reqId)) {
                    // we are the IBEP but we already gave up?
                    if (_log.shouldWarn()) {
                        _log.warn("Dropping a build reply -> Previously abandoned" +
                                  " * Request ID: " + reqId);
                    }
                    _context.statManager().addRateData("tunnel.buildReplyTooSlow", 1);
                } else {
                    int sz = _inboundBuildMessages.size();
                    // Can probably remove this check, since CoDel is in use
                    BuildMessageState cur = _inboundBuildMessages.peek();
                    boolean accept = true;
                    if (cur != null) {
                        long age = System.currentTimeMillis() - cur.recvTime;
                        // Half the originator's budget: see handleInboundRequest()
                        if (age >= BuildRequestor.getRequestTimeout(_context)/2) {
                            _context.statManager().addRateData("tunnel.dropLoad", age, sz);
                            _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: High load"));
                            // if the queue is backlogged, stop adding new messages
                            accept = false;
                        }
                    }
                    if (accept && _requestThrottler != null  && shouldThrottle) {
                        // early request throttle check, before queueing and decryption
                        Hash fh = fromHash;
                        if (fh == null && from != null) {fh = from.calculateHash();}
                        if (fh != null && _requestThrottler.shouldThrottle(fh)) {
                            // Collapsed per peer, for the same reason as the banned
                            // sender above: the throttle, not the request, is the
                            // finding, and one peer's requests arrive in a burst.
                            _log.warnThrottled(throttledHopKey(fh), throttledHopRow(fh, reqId));
                            _context.statManager().addRateData("tunnel.dropReqThrottle", 1);
                            _context.throttle().setTunnelStatus("[rejecting/transit]" + _x("Transit request throttle"));
                            accept = false;
                        }
                    }
                    if (accept) {
                        accept = _inboundBuildMessages.offer(new BuildMessageState(_context, receivedMessage, from, fromHash));
                        if (accept) {
                            _exec.repoll(); // wake up the Executor to call handleInboundRequests()
                            _context.statManager().addRateData("tunnel.buildHandler.queueSize", _inboundBuildMessages.size());
                        } else {
                            _context.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: High load"));
                            _context.statManager().addRateData("tunnel.dropLoadBacklog", sz);
                        }
                    }
                }
            }
            return _buildMessageHandlerJob;
        }
    }

    /** <p>Builds the job that handles one inbound build reply. */
    private class TunnelBuildReplyMessageHandlerJobBuilder implements HandlerJobBuilder {
        /** <p>Builds the job that handles a build reply. */
        private TunnelBuildReplyMessageHandlerJobBuilder() {}

        /*
         * Queue the reply message state and return the handler job.
         */
        @Override
        public Job createJob(I2NPMessage receivedMessage, RouterIdentity from, Hash fromHash) {
            if (_log.shouldDebug()) {
                String fromName;
                if (fromHash != null) {
                    fromName = fromHash.toString();
                } else if (from != null) {
                    fromName = from.calculateHash().toString();
                } else {
                    fromName = "a tunnel";
                }
                _log.debug("Received TunnelBuildReplyMessage " + receivedMessage.getUniqueId() + " from " +
                           fromName);
            }
            handleReply(new BuildReplyMessageState(receivedMessage));
            return _buildReplyMessageHandlerJob;
        }
    }

    /** <p>Normal inbound requests from other people. */
    private static class BuildMessageState implements CDQEntry {
        /** <p>The router receiving the message. */
        private final RouterContext _ctx;
        /** <p>The received build message. */
        final TunnelBuildMessage msg;
        /** <p>The sender's identity. */
        final RouterIdentity from;
        /** <p>The sender's hash. */
        final Hash fromHash;
        /** <p>Time the message arrived. */
        final long recvTime;
        /** <p>Time the next-hop lookup began, -1 until it does. */
        private long lookupStartTime = -1;
        /** <p>Guards against a deferred lookup completing after its timeout fired, or vice versa. */
        private final AtomicBoolean _handled = new AtomicBoolean(false);

        /**
         * <p>
         * Either f or h may be null, but both should be null only if we're to be a IBGW and it came from us as a OBEP.
         *
         * @param ctx the router context
         * @param m the received message, cast to a tunnel build message
         * @param f the sender's RouterIdentity, may be null
         * @param h the sender's hash, may be null
         */
        public BuildMessageState(RouterContext ctx, I2NPMessage m, RouterIdentity f, Hash h) {
            _ctx = ctx;
            msg = (TunnelBuildMessage)m;
            from = f;
            fromHash = h;
            recvTime = System.currentTimeMillis();
        }
        /**
         * <p>No-op; the enqueue time is fixed at construction.
         *
         * @param time ignored, accepted only to satisfy the interface
         */
        @Override
        public void setEnqueueTime(long time) {
            // intentionally empty - enqueue time is set at construction, no need to update
        }
        /**
         * <p>The time the message was received.
         *
         * @return the enqueue time
         */
        @Override
        public long getEnqueueTime() {return recvTime;}
        /**
         * <p>The time the next hop lookup started.
         *
         * @param time the lookup start stamp in ms
         */
        public void setLookupStartTime(long time) {this.lookupStartTime = time;}
        /**
         * <p>The time the next hop lookup started.
         *
         * @return the lookup start time
         */
        public long getLookupStartTime() {return lookupStartTime;}
        /**
         * <p>Claim exclusive handling of this request: exactly one of the
         * deferred-lookup success job and its timeout job may act.
         *
         * @return true if this caller won and should process the request
         */
        boolean claimHandled() {return _handled.compareAndSet(false, true);}
        /**
         * <p>Mark the request as dropped due to queue overload.
         */
        @Override
        public void drop() {
            _ctx.throttle().setTunnelStatus("[rejecting/overload]" + _x("Dropping Tunnel Requests: Queue time"));
            _ctx.statManager().addRateData("tunnel.dropLoadProactive", System.currentTimeMillis() - recvTime);
        }
    }

    /** <p>Replies for outbound tunnels that we have created. */
    private static class BuildReplyMessageState {
        /** <p>The reply being handled. */
        final TunnelBuildReplyMessage msg;
        /** <p>Time the reply arrived. */
        final long recvTime;
        /**
         * <p>The reply message and the time it was received.
         *
         * @param m the received message, cast to a tunnel build reply message
         */
        public BuildReplyMessageState(I2NPMessage m) {
            msg = (TunnelBuildReplyMessage)m;
            recvTime = System.currentTimeMillis();
        }
    }

    /** <p>Replies for inbound tunnels we have created. */
    private static class BuildEndMessageState {
        /** <p>The build message to answer. */
        final TunnelBuildMessage msg;
        /** <p>The tunnel being built. */
        final PooledTunnelCreatorConfig cfg;
        /** <p>Time the message arrived. */
        final long recvTime;
        /**
         * <p>The tunnel config, message, and receive time of a build end reply.
         *
         * @param c the config of the tunnel whose end reply arrived
         * @param m the received message, cast to a tunnel build message
         */
        public BuildEndMessageState(PooledTunnelCreatorConfig c, I2NPMessage m) {
            cfg = c;
            msg = (TunnelBuildMessage)m;
            recvTime = System.currentTimeMillis();
        }
    }

    /** <p>No-op job returned once a tunnel build message is handled. */
    private static class TunnelBuildMessageHandlerJob extends JobImpl {
        /**
         * <p>Creates the job for one build message.
         *
         * @param ctx the router handling it
         */
        private TunnelBuildMessageHandlerJob(RouterContext ctx) {super(ctx);}
        /**
         * <p>No-op; the message was already handled.
         */
        @Override
        public void runJob() {
            // No-op - intentionally empty
        }
        /**
         * <p>The name of this job.
         *
         * @return the job name used for logging and identification
         */
        @Override
        public String getName() {return "Receive Tunnel Build Message";}
    }

    /** <p>No-op job returned once a tunnel build reply message is handled. */
    private static class TunnelBuildReplyMessageHandlerJob extends JobImpl {
        /**
         * <p>Creates the job for one build reply.
         *
         * @param ctx the router handling it
         */
        private TunnelBuildReplyMessageHandlerJob(RouterContext ctx) {super(ctx);}
        /**
         * <p>No-op; the message was already handled.
         */
        @Override
        public void runJob() {
            // No-op - intentionally empty
        }
        /**
         * <p>The name of this job.
         *
         * @return the job name used for logging and identification
         */
        @Override
        public String getName() {return "Receive Tunnel Build Reply Message";}
    }

    /**
     * <p>Remove the participating tunnel if we can't contact the next hop
     * Not strictly necessary, as the entry doesn't use that much space,
     * but it affects capacity calculations.
     */
    private static class TunnelBuildNextHopFailJob extends JobImpl {
        /** <p>The hop whose build failed. */
        private final HopConfig _cfg;
        /**
         * <p>Creates the job reporting a next-hop failure.
         *
         * @param ctx the router reporting it
         * @param cfg the hop that failed
         */
        private TunnelBuildNextHopFailJob(RouterContext ctx, HopConfig cfg) {
            super(ctx);
            _cfg = cfg;
        }
        /**
         * <p>The name of this job.
         *
         * @return the job name used for logging and identification
         */
        @Override
        public String getName() {return "Build Request Send Failed";}
        /**
         * <p>Remove the participating tunnel when the next hop cannot be contacted.
         */
        @Override
        public void runJob() {
            Log log = getContext().logManager().getLog(BuildHandler.class);

            // Attempt to remove the participating tunnel entry to avoid leaving
            // stale in-progress state that can starve new builds. If removal fails,
            // log and continue; later cleanup will still prune stale entries.
            try {
                getContext().tunnelDispatcher().remove(_cfg);
            } catch (RuntimeException ex) {
                if (log.shouldWarn()) {
                    log.warn("Removing timed-out build config failed -> Later cleanup prunes it" +
                             " * Tunnel: " + _cfg.toShortString() + Log.errorWords(ex));
                }
            }
            getContext().statManager().addRateData("tunnel.rejectTimeout2", 1);
            getContext().statManager().addRateData("tunnel.nextHopLookupTimeout", getNextHopLookupTimeout(getContext()));
            if (log.shouldDebug()) {
                log.debug("Failed to send build request to next hop (transport gave up): " + _cfg);
            }
            countNextHopOutcome(NEXT_HOP_TIMEOUT, log, getContext().clock().now());
        }

        /**
         * <p>Record a successful reply to an inbound build request we handled.
         * Pairs with {@link #countNextHopOutcome} so the hop-contact failure
         * rate is visible without grepping DEBUG.
         * @since 0.9.71+
         */
        void countReplied() {
            Log log = getContext().logManager().getLog(BuildHandler.class);
            countNextHopOutcome(NEXT_HOP_REPLIED, log, getContext().clock().now());
        }
    }

    /**
     * <p>Outcome of one next-hop contact, for the rate-limited WARN summary.
     * @since 0.9.71+
     */
    static final int NEXT_HOP_REPLIED = 0;
    /**
     * <p>Next hop did not answer within the hop-contact window.
     *
     * @since 0.9.71+
     */
    static final int NEXT_HOP_TIMEOUT = 1;
    /**
     * <p>We declined the inbound build request.
     *
     * @since 0.9.71+
     */
    static final int NEXT_HOP_DROPPED = 2;
    /** <p>Number of next-hop outcome counters. */
    private static final int NEXT_HOP_OUTCOMES = 3;

    /**
     * <p>How often the next-hop summary may be logged, ms. The individual events
     * fire hundreds of times a minute at this rate, so they stay at DEBUG and
     * only the rolled-up ratio is worth a WARN.
     * @since 0.9.71+
     */
    static final long NEXT_HOP_SUMMARY_INTERVAL_MS = 5 * 60 * 1000;

    /** <p>Counters for each next-hop lookup outcome, since startup. */
    private static final AtomicLong[] _nextHopOutcomes = new AtomicLong[NEXT_HOP_OUTCOMES];
    /**
     * <p>Counts already written by a summary, per outcome. The summary reports
     * what happened since the previous one, so it subtracts this baseline from
     * the lifetime counters; without it a line labelled "in 5m" printed the
     * router's lifetime totals and the percentage was a running average that
     * could never fall back down.
     */
    private static final AtomicLong[] _nextHopReported = new AtomicLong[NEXT_HOP_OUTCOMES];
    /** <p>Time of the next next-hop summary log line. */
    private static final AtomicLong _nextHopSummaryLog = new AtomicLong();

    static {
        for (int i = 0; i < NEXT_HOP_OUTCOMES; i++) {
            _nextHopOutcomes[i] = new AtomicLong();
            _nextHopReported[i] = new AtomicLong();
        }
    }

    /**
     * <p>Count one next-hop outcome and, at most once per
     * {@link #NEXT_HOP_SUMMARY_INTERVAL_MS}, log the ratio at WARN.
     * <p>This exists because the failure was invisible: 42% of handled inbound
     * builds hit the hop-contact timeout, but the only record was one DEBUG
     * line per event, so an eepsite silently stopped serving and nothing at
     * WARN reflected it.  The rate is the diagnostic signal, not any single
     * event — one slow peer is noise, a sustained third of builds unanswered is
     * a reachability problem.
     *
     * @param outcome one of {@link #NEXT_HOP_REPLIED}, {@link #NEXT_HOP_TIMEOUT},
     *                {@link #NEXT_HOP_DROPPED}
     * @param log the log to write to, may be null
     * @param now current time in ms
     * @return true if a summary was logged
     * @since 0.9.71+
     */
    static boolean countNextHopOutcome(int outcome, Log log, long now) {
        if (outcome < 0 || outcome >= NEXT_HOP_OUTCOMES) {return false;}
        _nextHopOutcomes[outcome].incrementAndGet();
        // Seed the window start on the first outcome so the first summary
        // measures a real window; with the counter left at zero the window
        // was the epoch and the line read "handled in 1792120172s".
        _nextHopSummaryLog.compareAndSet(0, now);
        if (log == null || !log.shouldWarn()) {return false;}
        long last = _nextHopSummaryLog.get();
        if (now - last < NEXT_HOP_SUMMARY_INTERVAL_MS) {return false;}
        if (!_nextHopSummaryLog.compareAndSet(last, now)) {return false;}
        if (log.shouldWarn())
            log.warn(nextHopSummaryText(takeNextHopWindow(), now - last));
        return true;
    }

    /**
     * <p>Current next-hop outcome counts, since startup.
     * @return [replied, timedOut, dropped]
     * @since 0.9.71+
     */
    static long[] snapshotNextHopOutcomes() {
        return new long[] {
            _nextHopOutcomes[NEXT_HOP_REPLIED].get(),
            _nextHopOutcomes[NEXT_HOP_TIMEOUT].get(),
            _nextHopOutcomes[NEXT_HOP_DROPPED].get()
        };
    }

    /**
     * <p>Next-hop outcome counts since the previous summary, advancing the
     * baseline so the next call reports only what came after it.
     * <p>The summary line names a window ("handled in 5m"), so its counts have
     * to cover that window and nothing else. Lifetime totals under a 5-minute
     * label read as a rate that cannot move: a router that recovered kept
     * printing the same percentage, and one that broke kept printing a
     * percentage diluted by every hour that had worked.
     * <p>Called only by the one thread that won the compare-and-set on the
     * summary timestamp in {@link #countNextHopOutcome}, so the baseline cannot
     * be advanced twice for one window. Events counted between the read and
     * the write are charged to this window rather than the next one - never to
     * both.
     *
     * @return [replied, timedOut, dropped] since the last summary, never null
     * @since 0.9.72+
     */
    static long[] takeNextHopWindow() {
        long[] rv = new long[NEXT_HOP_OUTCOMES];
        for (int i = 0; i < NEXT_HOP_OUTCOMES; i++) {
            long total = _nextHopOutcomes[i].get();
            rv[i] = total - _nextHopReported[i].get();
            _nextHopReported[i].set(total);
        }
        return rv;
    }

    /**
     * <p>Reset the counters and the summary baseline, for tests.
     * @since 0.9.71+
     */
    static void resetNextHopOutcomes() {
        for (AtomicLong c : _nextHopOutcomes) {c.set(0);}
        for (AtomicLong c : _nextHopReported) {c.set(0);}
        _nextHopSummaryLog.set(0);
    }

    /**
     * <p>Format the next-hop summary line.  Pure so the wording and the division
     * are testable without a live router, and so the denominator is explicit:
     * the timeout percentage is of handled requests, not of all outcomes.
     *
     * @param counts [replied, timedOut, dropped] counted in the window being
     *               reported, not lifetime totals
     * @param windowMs window the counts cover
     * @return a WARN summary on two lines, plus a third naming the suspect
     *         when the unanswered rate reaches the flag threshold
     * @since 0.9.71+
     */
    static String nextHopSummaryText(long[] counts, long windowMs) {
        long replied = counts[0];
        long timedOut = counts[1];
        long dropped = counts[2];
        long handled = replied + timedOut;
        int pct = handled > 0 ? (int) Math.round((double) timedOut * 100d / handled) : 0;
        return "Next-hop contact -> " + handled + " handled in " + DataHelper.formatDuration(windowMs) +
               " * Replied: " + replied + " * Timed out: " + timedOut + " (" + pct + "%)" +
               " * Dropped: " + dropped +
               (pct >= 20 ? "\n* High unanswered rate, suspect unreachable or firewalled peers" : "");
    }

    /**
     * <p>Extract IP:port from {@link RouterInfo} for a peer hash.
     *
     * @param h the peer hash to look up locally, unvalidated
     * @return host:port of the first usable address, an IPv6 literal in brackets,
     *         or "UNKNOWN" if the RouterInfo is not stored locally
     */
    private String getIPPortFromHash(Hash h) {
        try {
            // Presence-only check: this is for logging only, unvalidated lookup is sufficient
            DatabaseEntry de = _context.netDb().lookupLocallyWithoutValidation(h);
            if (de != null && de.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)
                return TransportImpl.getRouterIPPort((RouterInfo) de);
        } catch (Exception e) { /* ignored */ }
        return "UNKNOWN";
    }

    /**
     * <p>Mark a string for extraction by xgettext and translation.
     * Use this only in static initializers.
     * It does not translate!
     *
     * @param s the string to mark for extraction
     * @return s unchanged; marking happens by side effect only
     */
    private static final String _x(String s) {return s;}
}
