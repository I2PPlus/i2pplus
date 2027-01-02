package net.i2p.router.tunnel.pool;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.Lease;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.stat.RateConstants;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.Tuner;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.peermanager.PeerTestJob;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.Rate;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>A group of tunnels for the router or a particular client, in a single direction.
 * Public only for TunnelRenderer in router console.
 */
public class TunnelPool {
    /** <p>Sorts tunnel infos by expiration, soonest first. */
    private static final Comparator<TunnelInfo> EXPIRATION_COMPARATOR =
            Comparator.comparingLong(TunnelInfo::getExpiration);
    /**
     * <p>Best tunnels first for LeaseSet publication: freshest (longest remaining
     * life) so the lease survives floodfill propagation, then lowest average
     * latency, then fewest consecutive failures.
     */
    static final Comparator<TunnelInfo> QUALITY_COMPARATOR =
            (a, b) -> {
                int cmp = Long.compare(b.getExpiration(), a.getExpiration());
                if (cmp != 0) {return cmp;}
                cmp = compareAvgLatency(a, b);
                if (cmp != 0) {return cmp;}
                return Integer.compare(a.getConsecutiveFailures(), b.getConsecutiveFailures());
            };

    /**
     * <p>Prune order for spare tunnels: the slowest goes first, so what a pool keeps is
     * what its own streams would rather ride. Round trip is the divisor on throughput,
     * and the excess being pruned here is capacity the pool does not need, so the
     * choice among it is free - the old order, soonest expiry first, threw away a 600ms
     * spare while keeping a 3s one because of when each happened to be built.
     * <p>A tunnel with no latency measurement is kept ahead of a measured-slow one: it
     * is a fresh build whose path has not been tested yet, and discarding it spends a
     * build to learn nothing. Ties, and the unmeasured, fall back to the old order -
     * soonest expiry first.
     *
     * @since 0.9.72+
     */
    static final Comparator<TunnelInfo> SLOWEST_FIRST_COMPARATOR =
            (a, b) -> {
                int la = getTunnelAvgLatency(a);
                int lb = getTunnelAvgLatency(b);
                boolean ua = la < 0;
                boolean ub = lb < 0;
                if (ua != ub) {return ua ? 1 : -1;}
                if (!ua && la != lb) {return Integer.compare(lb, la);}
                return Long.compare(a.getExpiration(), b.getExpiration());
            };

    /**
     * <p>Latency ascending, tunnels with no measurements sort last.
     *
     * @param a the tunnel to order first
     * @param b the tunnel to order against it
     * @return negative when a is faster, positive when b is faster, 0 when they
     *         are equally fast or neither has a measurement
     */
    private static int compareAvgLatency(TunnelInfo a, TunnelInfo b) {
        int la = getTunnelAvgLatency(a);
        int lb = getTunnelAvgLatency(b);
        if (la < 0 && lb < 0) {return 0;}
        if (la < 0) {return 1;}
        if (lb < 0) {return -1;}
        return Integer.compare(la, lb);
    }
    /** <p>Configs with builds in flight, guarded by the manager. */
    private final List<PooledTunnelCreatorConfig> _inProgress = new ArrayList<>();
            /** <p>The router context. */
    protected final RouterContext _context;
            /** <p>The log. */
    protected final Log _log;
    /** <p>The pool's current settings. */
    private TunnelPoolSettings _settings;
    /** <p>The pool's live tunnels. */
    private final List<TunnelInfo> _tunnels;
    /** <p>Lock guarding the tunnel list. */
    private final ReentrantLock _tunnelsLock = new ReentrantLock();
    /** <p>Selector choosing peers for this pool's tunnels. */
    private final TunnelPeerSelector _peerSelector;
    /** <p>The manager that owns this pool. */
    private final TunnelPoolManager _manager;
    /** <p>The opposite-direction pool for the same destination. */
    private TunnelPool _pairedPool;  // Inbound or outbound pool for same destination
            /** <p>Whether this pool is running. */
    protected volatile boolean _alive;
    /** <p>Total lifetime of tunnels this pool has used. */
    private long _lifetimeProcessed;
    /**
     * <p>Bytes received over the tunnels this pool has already replaced or rotated
     * out. A tunnel's own counters die with it, so without this roll-up a
     * destination's byte total is only what its current tunnels carried, and a pool
     * that replaces tunnels every ten minutes reports a fraction of its traffic.
     * Counted at every site that drops a tunnel from the pool, not only the one that
     * already rolls up the message count.
     *
     * @since 0.9.72+
     */
    private final LongAdder _lifetimeBytesIn = new LongAdder();
    /**
     * <p>Bytes we sent over the tunnels this pool has already replaced or rotated
     * out.
     *
     * @since 0.9.72+
     */
    private final LongAdder _lifetimeBytesOut = new LongAdder();
    /**
     * <p>Those two byte counters, sampled on the router's coalesce interval, so a
     * recent window of this pool's traffic can be measured instead of inferred
     * from a lifetime roll-up over an unrecorded span.
     *
     * @since 0.9.72+
     */
    private final ByteRateSampler _byteRates = new ByteRateSampler();
    /** <p>When the pool was started. */
    private long _started;
    /** <p>When the pool's bandwidth rate stat last got an event. */
    private long _lastRateUpdate;
    /** <p>The pool's own-direction byte counter at that event. */
    private long _lastRateBytes;
    /** <p>Stat name prefix for this pool's rates. */
    private final String _rateName;
    /** <p>When the pool was first installed. */
    private final long _firstInstalled;
    /** <p>Build timeouts in a row, for stress detection. */
    private final AtomicInteger _consecutiveBuildTimeouts = new AtomicInteger();
    /**
     * <p>Fixed (tumbling) window of build outcomes for the per-pool timeout
     * rate that scales the pre-build window — the counters reset to zero
     * whenever the window rotates, see {@link #timeoutRate(long, long)} and
     * {@link #computePreBuildWindowMs(double)}.
     * @since 0.9.71+
     */
    private static final long BUILD_RATE_WINDOW_MS = 10 * 60 * 1000L;
    /**
     * <p>Minimum gap between repeated "not enough leases" reports from one pool.
     *
     * @since 0.9.71+
     */
    private static final long SHORTFALL_LOG_INTERVAL_MS = 60 * 1000L;
    /**
     * <p>Rate stat recording how many tunnels {@link #getHealthyTunnelCount} dropped
     * for want of a transport session to their local hop.
     *
     * @since 0.9.71+
     */
    static final String ZOMBIE_STAT_HEALTHY = "tunnel.poolZombieLocalHopUnhealthy";
    /**
     * <p>Rate stat recording how many tunnels {@link #getUsableTunnelCount} dropped
     * for the same reason. Kept separate from {@link #ZOMBIE_STAT_HEALTHY} because
     * the two counts apply different filters, so their excluded figures are not
     * derivable from one another. Public because the Tuner's rotation-reserve
     * parameter reads this stat as its signal.
     *
     * @since 0.9.71+
     */
    public static final String ZOMBIE_STAT_USABLE = "tunnel.poolZombieLocalHopUnusable";
    /**
     * <p>Rate stat recording how many tunnels the health counts kept despite a local
     * transport session seen gone, because the loss is inside the reconnect grace of
     * {@link #LOST_SESSION_GRACE_MS}. Kept separate from the two exclusion stats so a
     * pool that is reconnecting reads differently from one that has lost the hop.
     *
     * @since 0.9.72+
     */
    static final String ZOMBIE_STAT_RECOVERING = "tunnel.poolZombieReconnecting";
    /**
     * <p>How long a local transport session may be seen gone before its tunnel is left
     * out of the health counts.
     * <p>A missing session is usually a reconnect in progress, not a lost hop: of the
     * session losses this router attributes, 74% are our own side closing a session
     * to a peer that would still answer, and NTCP2 and SSU2 re-establishment
     * completes in a couple of seconds. Excluding the tunnel on the first pass that
     * sees the gap makes every pool rebuild around a reconnect - 349 pool-minutes in
     * 67 minutes carried an excluded tunnel, and one client pool started 92
     * replacement builds in that window while its tunnels stayed GOOD. Counting the
     * tunnel through the grace costs the sends that fail while the session comes
     * back, and removes the storm.
     * <p>Shorter than {@link #LOST_SESSION_DROP_HYSTERESIS_MS}, which retires the
     * tunnel outright: the grace only decides whether the pool still counts it.
     *
     * @since 0.9.72+
     */
    static final long LOST_SESSION_GRACE_MS = 15 * 1000L;
    /**
     * <p>Minimum gap between repeated "health excludes N zombie tunnels" warnings from
     * one pool. These counts run on the ensure loop rather than once a second, so
     * without a throttle a persistently dead local hop would emit a warning per
     * pass. Zombies are a steady-state condition rather than an event, which is
     * also why this warns once a minute at most instead of on every change. The gap is
     * measured on the wall clock - see {@link #logClockMs()}.
     *
     * @since 0.9.71+
     */
    private static final long ZOMBIE_LOG_INTERVAL_MS = 60 * 1000L;
    /**
     * <p>When the last zombie-health row was written, on the wall clock; 0 before the
     * first one. See {@link #ZOMBIE_LOG_INTERVAL_MS} and {@link #logClockMs()}.
     */
    private long _lastZombieRowMs;

    /**
     * <p>Minimum gap between "cleaned up expired zombie tunnels" rows from one pool.
     * <p>The cleanup sweep runs every few seconds and a pool whose tunnels cycle
     * normally removes about one zombie almost every pass: measured on a live router,
     * 407 rows in 66 minutes, a third of every WARN row the router wrote, each naming a
     * count of one the reader could do nothing with. One row per pool per window,
     * carrying how many removals it stands for, keeps the finding - a pool shedding
     * dozens of zombies is churning - and drops the rest.
     * <p>Measured again after that first throttle: 1,067 rows in 159 minutes across 17
     * pools, 9.5% of everything the router logged, and 884 of them carried exactly one
     * removal. A one-minute window at that event rate is one event, so the row reported a
     * count of one and a pool quietly cycling its tunnels looked identical to one losing
     * ten a minute. Ten minutes collects the removals a pool makes in that time and the
     * row names the window it counted, so its number reads as a rate.
     * <p>The gap is measured on the wall clock - see {@link #logClockMs()}.
     *
     * @since 0.9.72+
     */
    static final long ZOMBIE_CLEANUP_LOG_INTERVAL_MS = 10 * 60 * 1000L;

    /** <p>Zombie tunnels removed since the last cleanup row was written. */
    private int _zombiesSinceCleanupLog;

    /**
     * <p>When the last zombie-cleanup row was written, on the wall clock; 0 before the
     * first one. See {@link #ZOMBIE_CLEANUP_LOG_INTERVAL_MS} and {@link #logClockMs()}.
     */
    private long _lastCleanupRowMs;

    /**
     * <p>Minimum gap between "accepted a build past the cap" rows from one pool.
     * <p>A pool at its ceiling with tunnels about to expire admits their replacements
     * past the cap on purpose, and does it several times a minute: measured on a live
     * router, 269 rows in 66 minutes across twenty pools, every one a routine
     * replacement build. One row per pool per window, counting the acceptances it stands
     * for, keeps the finding - a pool that never gets back under its cap - and drops the
     * chatter.
     * <p>The window has to be wider than the gap between the events it counts. Measured
     * again after that first fix: 9.1 rows per 10 minutes, and every row carried exactly
     * one acceptance - a 60s window at that rate is one event, so the row reported a
     * count of one and the reader could not tell a pool that grazes its cap from one
     * pinned at it. Five minutes collects the handful of replacement builds a pool admits
     * in that time and writes about one row per pool per 10 minutes.
     * <p>The gap is measured on the wall clock - see {@link #logClockMs()}. Measured again
     * after the widening: 17 rows in 13 minutes across eight pools, and one pool's four of
     * them sat 2m34s apart while each still claimed a five-minute window, because the
     * estimated clock the guard read had jumped forward.
     *
     * @since 0.9.72+
     */
    static final long PAST_CAP_LOG_INTERVAL_MS = 5 * 60 * 1000L;

    /** <p>Builds accepted past the cap since the last past-cap row was written. */
    private int _pastCapSinceLog;

    /**
     * <p>When the last past-cap row was written, on the wall clock, 0 before the first
     * one. The row prints how long the count it carries took to accumulate, so this also
     * carries the window - see {@link #logClockMs()} for why it is not the estimated clock.
     */
    private long _pastCapRowMs;

    /**
     * <p>Which peers this pool has already had a lost session credited for, mapped to
     * when that credit was written.
     * <p>The health counts run on the ensure loop, so one zombie tunnel is walked
     * many times while its session stays down - and twice per pass, once for the
     * healthy count and once for the usable one. Crediting the transport and
     * session-loss split on every walk measured how often the pool looked, not how
     * many sessions were lost: 376,323 unusable-zombie credits and 33,073 our-side
     * session losses in 50 minutes, against 3,287 build samples. Keyed by the local
     * hop rather than the tunnel, because the stat counts session losses and
     * several tunnels can be carried by the one session that just died.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _zombieLossCredited = new ConcurrentHashMap<>();

    /**
     * <p>How many peer credits the ledger holds before it is pruned. A pool has a
     * handful of local hops, so this is a guard against a leak, not a working size.
     *
     * @since 0.9.72+
     */
    static final int LOSS_CREDIT_MAX = 512;
    /** <p>Build attempts in the current stats window. */
    private final AtomicLong _windowAttempts = new AtomicLong();
    /** <p>Build timeouts in the current stats window. */
    private final AtomicLong _windowTimeouts = new AtomicLong();
    /** <p>When the current stats window began. */
    private volatile long _windowStartMs;
            /** <p>Guards the window rotation; one lock per build completion. */
    private final Object _rateWindowLock = new Object();
    /**
     * <p>Base pre-build window: start replacements this long before existing
     * tunnels expire so fresh builds (10-40s) complete before the old
     * tunnels die.
     * @since 0.9.71+
     */
    static final long PRE_BUILD_WINDOW_MS = 3L * 60 * 1000;
    /**
     * <p>Cap on the failure-scaled pre-build window — beyond this, starting
     * earlier would keep nearly the whole pool's lifetime in build mode.
     * <p>Not the whole story: the lease-aware widening is added after this cap
     * is applied, so the window a pool actually runs on is bounded by
     * {@link #preBuildWindowCapMs(long)} as well. Measured on a live router,
     * hosted pools ran 7m and 8m windows against an 11m tunnel lifetime — 64%
     * and 73% of every tunnel's life spent classified as expiring — and one
     * 4-tunnel pool issued 55 proactive build passes and 105 failed builds in
     * 75 seconds while 17 tunnels were created.
     * @since 0.9.71+
     */
    static final long MAX_PRE_BUILD_WINDOW_MS = 6L * 60 * 1000;
    /**
     * <p>How much of a tunnel's lifetime the effective pre-build window may
     * cover, lease-aware widening included.
     * <p>A window wider than this means most of the pool is in "needs a
     * replacement" state at all times, so the pool pays for a second copy of
     * itself in build attempts, and a build attempt that times out burns a
     * full reply budget (5-30s) of the shared build pass. Half the lifetime
     * still leaves the window several times the measured build time
     * (10-40s for a fresh tunnel), which is what the window is for.
     *
     * @since 0.9.72+
     */
    static final double PRE_BUILD_WINDOW_LIFETIME_FRACTION = 0.5D;
    /**
     * <p>How much further ahead one tunnel's replacement may start, on top of the
     * pool's pre-build window.
     * <p>A pool's tunnels are built in a batch, so they expire in a batch, so
     * their replacements are built in a batch - the pool stays phase-locked for
     * its whole life and spends part of every cycle with most of its tunnels
     * inside the pre-build window at once. Measured on a live router over 2h on
     * 2026-12-08: one client pool held 10 tunnels and reported 7 of them
     * expiring at once ({@code Safe: 3 * Expiring: 7}), against the 3 an even
     * spread would give with a 3-minute window on a 10-minute lifetime, and its
     * healthy count changed 110 times in those two hours while 947 replacement
     * rounds ran. The pool was not losing tunnels - it was losing service
     * agreement, and every dip bought more builds against a pass budget that
     * was already short.
     * <p>Each tunnel gets a stable extra lead time inside this range, derived
     * from its own expiry, so the replacements - and therefore the next
     * generation's expiries - spread out. The jitter only ever starts a
     * replacement <em>earlier</em>, never later, so no tunnel is ever left
     * without a replacement building against it.
     *
     * @since 0.9.72+
     */
    static final long REPLACEMENT_LEAD_JITTER_MS = 90 * 1000L;
    /**
     * <p>Minimum remaining life for a stale UNTESTED tunnel to be worth one
     * last-chance test before pruning: a test needs a minute of runway for
     * the request/reply round trip (plus the test itself) before the tunnel
     * expires anyway.  Below this the tunnel is pruned as before.
     * @since 0.9.71+
     */
    static final long LAST_CHANCE_MIN_LIFE_MS = 60 * 1000L;
    /**
     * <p>Cap on last-chance tests enqueued per sweep pass — the global test
     * caps still apply, but an explicit small bound keeps a fully-UNTESTED
     * pool from flooding the first-test buffer in one ensure cycle.
     * @since 0.9.71+
     */
    static final int MAX_LAST_CHANCE_PER_SWEEP = 2;
            /** <p>Cached rate-stat handles so per-build lookups skip the StatManager map. */
    private final RateStat[] _expireStatSlot = new RateStat[1];
    /** <p>Holds the rejected-build stat once registered. */
    private final RateStat[] _rejectStatSlot = new RateStat[1];
    /** <p>Holds the successful-build stat once registered. */
    private final RateStat[] _successStatSlot = new RateStat[1];
    /** <p>Holds the build success rate stat once registered. */
    private final RateStat[] _buildSuccessRateStatSlot = new RateStat[1];
    /** <p>Holds the average bandwidth stat once registered. */
    private final RateStat[] _avgBWStatSlot = new RateStat[1];
    /** <p>When the last no-tunnels warning was logged. */
    private long _lastNoTunnelsWarningTime;
    /** <p>When the last last-resort tunnel log was written. */
    private long _lastLastResortLogTime;
    /** <p>When the last selectPeers failure warning was logged. */
    private long _lastSelectPeersFailureWarnTime;
    /** <p>Rate-limit stamps for the data-phase failure / condemnation log lines. */
    private long _lastSendFailureLogTime;
    /** <p>When the last destination-attribution line was logged. */
    private long _lastAttributionLogTime;
    /** <p>When the last "tunnel kept because builds are failing" warning was logged. */
    private long _lastStressSpareWarnTime;
    /**
     * <p>The build-success percentage the last "tunnel kept because builds are
     * failing" warning reported, -1 before the first one. Together with
     * {@link #_lastStressSpareKept} this is the state that row prints, so it is
     * what decides whether the next one would say anything new.
     */
    private int _lastStressSpareSuccessPct = -1;
    /**
     * <p>How many tunnels the last "tunnel kept because builds are failing"
     * warning reported, -1 before the first one.
     * <p>The count of tunnels, not one tunnel's failure counter: the row is written
     * once per sweep for the whole pool, so the state it prints is how many
     * tunnels are being kept. Keying it on a single tunnel's counter made the
     * state change on every visit, because the visits alternate between tunnels
     * whose counters sit at different values - one pool wrote 11 rows in the same
     * millisecond carrying 8, 9, 10, 13, 21, 22, 23, 24, 26 and 32.
     */
    private int _lastStressSpareKept = -1;
    /** <p>Recent soft send failures per destination, so one dead peer cannot retire the pool. */
    private final SoftFailureAttribution _softAttribution = new SoftFailureAttribution();
    /** <p>When the last condemn warning was logged. */
    private long _lastCondemnWarnTime;
    /**
     * <p>Dynamic pool scaling: when a pool repeatedly collapses (EMERGENCY fires),
     * increase the effective tunnel count. More parallel tunnels = more
     * resilience against individual tunnel failures. LeaseSet publication
     * picks the best tunnels, so excess is fine.
     * <p>One writer at a time: {@code decayEmergencyCounter()} is the only site
     * that resets or decrements it, and it runs inside
     * {@code ensureSufficientTunnelsNow()}, entered only by the thread that wins
     * the {@code _ensuringTunnels} compare-and-set. The {@code volatile} is for
     * the readers that compute the effective target elsewhere.
     */
    private volatile int _consecutiveEmergencies = 0;
    /** <p>Most tunnels an emergency pass may add. */
    private static final int MAX_EMERGENCY_BOOST = 10;
    /**
     * <p>Hard cap on concurrent builds per pool direction in normal operation.
     * Prevents the buildComplete → ensureSufficientTunnels feedback loop
     * from flooding the BuildExecutor when every attempt fails.  Matches
     * BuildExecutor.MAX_PER_POOL_DIR.  Collapsed pools may raise the cap
     * via shouldSkipDueToInProgress / buildReplacementTunnels.
     * Raised from 2 so an incomplete LeaseSet / depleted pool can stage
     * replacements in parallel instead of serializing one build per throttle.
     * Raised from 4 to 8 because four failure-handling interventions did not
     * move the outbound test failure rate — the bottleneck is build throughput,
     * not failure handling.  8 parallel builds per pool direction is safe
     * because exploratory pools already run higher concurrency without collapse.
     * @since 0.9.71+
     */
    static final int MAX_BUILD_PER_POOL_DIR = 8;
    /**
     * <p>Higher removal bar for soft best-effort send timeouts (status 3).
     * Congestion / slow destinations must not mass-remove healthy tunnels
     * at the hard-failure bar (4), but a tunnel that times out dozens of
     * times with no successful tests still rotates out.
     * <p><b>Must stay strictly above {@link #SOFT_DEGRADED_FOR_ENSURE}.</b>
     * The gap between the two is the pre-emptive build window: at the
     * degraded count the ensure gate starts seeing a deficit and builds
     * replacements while the tunnel is still selectable, so a pool never
     * reaches zero usable tunnels. Equalising them collapses that window to
     * nothing — the ensure gate only reacts once the tunnel has already been
     * removed, which is total collapse rather than pre-emptive recovery, and
     * is what drove 38 EMERGENCY rebuilds and 128 all-backlogged events in one
     * short window. Lowering this to 5 (from 7) was a regression.
     *
     * @since 0.9.71+
     */
    static final int SOFT_REMOVAL_THRESHOLD = 7;
    /**
     * <p>Soft removal bar while recent tunnel builds are failing.
     * <p>Condemning a tunnel only helps if another one takes its place. On a
     * live router running 64% build success, the mark-and-cannot-replace loop
     * was self-defeating: 30 outbound tunnels were condemned as "failing after
     * N soft failures" in three hours, the pool fell to 2-3 of 8, congestion
     * concentrated on the survivors, and their sends timed out too. Doubling
     * the bar keeps the tunnel that demonstrably still gets some sends through
     * in service until a replacement actually exists.
     * <p>Stays below {@code TunnelCreatorConfig.MAX_SOFT_FAILURES} (32), the
     * point where the soft count saturates and stops being a measurement.
     *
     * @since 0.9.72+
     */
    static final int SOFT_REMOVAL_THRESHOLD_STRESSED = SOFT_REMOVAL_THRESHOLD * 2;
    /**
     * <p>Build-success ratio below which removing a tunnel makes the pool shorter
     * rather than healthier. Well under a healthy router's 85-95%, and above
     * the 64-70% measured on a router whose egress pools had drained to 2-3 of
     * 8. Higher than the 0.40 that switches off profile pre-qualification:
     * that gate protects peer selection, this one protects the pool's size.
     *
     * @since 0.9.72+
     */
    static final double BUILD_STRESS_RATIO = 0.75;
    /**
     * <p>Messages one soft send failure has to be spread over before the count
     * stops being evidence against the tunnel that carried it.
     * <p>A status-3 timeout is a destination event — the far end never ACKed —
     * and the count bar alone cannot tell a sick tunnel from a busy one. On a
     * live router on 2026-12-08, 16,719 status-3 reports were charged to tunnels
     * in 56 minutes and 1,160 outbound tunnels were condemned as "failing after
     * N soft failures", while the same router's build success was 0.125 — every
     * condemnation cost a replacement that did not land. The busiest tunnel in
     * that window absorbed 170 charged timeouts, and a tunnel in a working
     * client pool pumps thousands of messages an hour.
     * <p>Twenty to one, so a tunnel is condemned only while more than 5% of what
     * it carried timed out. Lower and a pool whose clients talk to many dead
     * destinations (a torrent announcing to its tracker peers, an IRC client
     * DCC-ing to strangers) spends its tunnels; higher and a tunnel really
     * dropping a third of its sends stays in service.
     *
     * @since 0.9.72+
     */
    static final int SOFT_FAILURE_MESSAGE_TOLERANCE = 20;
    /**
     * <p>Pre-emergency threshold: fraction of target below which builds start immediately.
     * <p>Half, not a quarter: at 0.25 a 4-tunnel pool only burst at zero healthy, so
     * the burst's exemption from the global build budget engaged only after the pool
     * had already collapsed, and recovery started from a hole while its non-exempt
     * replacements queued behind other pools' builds. Half engages the burst and its
     * exemption one healthy tunnel before the drain reaches zero. The threshold is
     * exactly the {@link #isMateriallyShort(int, int)} line, which made the separate
     * thin-pool fast-path below the pre-emergency branch unreachable; it was removed
     * and its warning folded into the branch.
     * @since 0.9.71+
     */
    static final double PRE_EMERGENCY_FRACTION = 0.5;

    /**
     * <p>Builds started in one pre-emergency burst. Named so it stays consistent
     * with {@link #PRE_EMERGENCY_FRACTION} rather than sitting as a bare
     * literal in the trigger.
     * @since 0.9.71+
     */
    static final int PRE_EMERGENCY_BURST = 4;

    /**
     * <p>Absolute ceiling on builds in flight per pool and direction, applied to
     * every build path including the pre-emergency burst.
     * <p>Bounds the damage from any single path bypassing the normal guards.
     * Without it a pool that stays below the emergency threshold starts a
     * burst on every cycle while its builds neither complete nor fail, and the
     * in-progress count climbs without limit. Observed at 99 concurrent
     * outbound builds in a 4-tunnel pool, which starves every other pool for
     * build capacity while fixing nothing.
     *
     * @since 0.9.71+
     */
    static final int MAX_INPROGRESS_PER_POOL_DIR = 16;

    /**
     * <p>Rolling average test duration for this pool, ms; 0 until the first
     * completion is recorded. Held here rather than on {@link TestJob}
     * because a TestJob is created per build-request batch and discarded, so
     * per-job state never accumulates far enough to adapt anything.
     * @since 0.9.71+
     */
    private volatile long _adaptiveAvgTestDuration;

    /**
     * <p>Test timeout multiplier for this pool, 1.0 until adapted.
     * @since 0.9.71+
     */
    private volatile double _adaptiveTestMultiplier = 1.0;

    /**
     * <p>Fold a completed test duration into the rolling average.
     * <p>Pure so the smoothing is testable without a router.
     *
     * @param avg  current average, 0 if none
     * @param sample the duration just observed, ms
     * @return the updated average
     * @since 0.9.71+
     */
    static long updatedAvgTestDuration(long avg, long sample) {
        if (avg <= 0) {return Math.max(0, sample);}
        return (long)(avg * DURATION_SMOOTHING + sample * (1 - DURATION_SMOOTHING));
    }

    /**
     * <p>Weight the previous average keeps when a new observation arrives, or when
     * a round produces no observation at all. Shared by
     * {@link #updatedAvgTestDuration(long, long)} and
     * {@link #decayedAvgTestDuration(long)} so the two move at the same rate.
     *
     * @since 0.9.72+
     */
    static final double DURATION_SMOOTHING = 0.9;

    /**
     * <p>Pull the rolling test-duration average one smoothing step toward zero,
     * for a round that produced no latency measurement at all.
     * <p>A round that never gets an answer is timed out at the window, so its
     * duration <em>is</em> the window, and feeding that back into the average
     * that widens the window is the same loop that pinned
     * {@link TestJob#computeTestPeriod} to its ceiling: the timeout quotes
     * itself and the window has no way back down. Only a round that actually
     * answered says anything about how long a live round needs, so a silent
     * round counts as evidence that the window was longer than it needed to be.
     *
     * @param avg current average, 0 if none
     * @return the average pulled toward zero, never negative
     * @since 0.9.72+
     */
    static long decayedAvgTestDuration(long avg) {
        return avg <= 0 ? 0 : (long)(avg * DURATION_SMOOTHING);
    }

    /**
     * <p>Next test timeout multiplier for a given rolling average.
     * <p>Pure. Rises when tests are consistently slow so a slow-but-alive
     * tunnel is not condemned for exceeding a window that was never long
     * enough for it, and falls back when they are not. Capped at
     * {@link #MAX_ADAPTIVE_TEST_MULTIPLIER} so a persistently slow path cannot
     * widen the window without bound and mask genuinely dead tunnels.
     *
     * @param mult     current multiplier, 1.0 up to
     *                 {@link #MAX_ADAPTIVE_TEST_MULTIPLIER}
     * @param avgMs    rolling average test duration, ms
     * @return the updated multiplier
     * @since 0.9.71+
     */
    static double updatedAdaptiveTestMultiplier(double mult, long avgMs) {
        if (avgMs > SLOW_TEST_AVG_MS) {
            return Math.min(mult * 1.25, MAX_ADAPTIVE_TEST_MULTIPLIER);
        }
        if (avgMs < FAST_TEST_AVG_MS) {
            return Math.max(mult * 0.95, 1.0);
        }
        return mult;
    }

    /**
     * <p>Rolling average test duration above which the test window is widened.
     * @since 0.9.71+
     */
    static final long SLOW_TEST_AVG_MS = 2000;

    /**
     * <p>Rolling average test duration below which the test window is narrowed.
     * @since 0.9.71+
     */
    static final long FAST_TEST_AVG_MS = 1000;

    /**
     * <p>Hard ceiling on the adaptive test timeout multiplier. A dead tunnel must
     * still be condemned, so the window cannot be widened without limit.
     * @since 0.9.71+
     */
    static final double MAX_ADAPTIVE_TEST_MULTIPLIER = 2.0;

    /**
     * <p>Record what a completed round says about latency, and adapt this pool's
     * test window.
     * <p>A round that answered carries a duration; a round that was timed out
     * carries the deadline it missed, which says nothing about how long a live
     * round needs. Only the first is fed to the average, and the second pulls
     * it down - see {@link #decayedAvgTestDuration(long)}.
     *
     * @param durationMs elapsed test time, ms
     * @param measured true when the round produced an answer, false when it was
     *                 timed out at the window
     * @since 0.9.71+
     */
    void updateAdaptiveTestDuration(long durationMs, boolean measured) {
        long avg = measured ? updatedAvgTestDuration(_adaptiveAvgTestDuration, durationMs)
                            : decayedAvgTestDuration(_adaptiveAvgTestDuration);
        _adaptiveAvgTestDuration = avg;
        _adaptiveTestMultiplier = updatedAdaptiveTestMultiplier(_adaptiveTestMultiplier, avg);
    }

    /**
     * <p>This pool's rolling average of completed test durations, used to adapt the
     * test timeout multiplier.
     *
     * @return this pool's rolling average test duration, 0 if none recorded
     * @since 0.9.71+
     */
    long getAdaptiveAvgTestDuration() { return _adaptiveAvgTestDuration; }

    /**
     * <p>Adapt a base test timeout to this pool's observed test speed.
     *
     * @param baseTimeout the configured timeout, ms
     * @return the adapted timeout, ms
     * @since 0.9.71+
     */
    long getAdaptiveTestTimeout(long baseTimeout) {
        return (long)(baseTimeout * _adaptiveTestMultiplier);
    }
    /**
     * <p>Soft-failure count at which a still-usable tunnel is treated as
     * degraded for ensure-throttle and deficit purposes.  Below the soft
     * removal bar so replacements start building before the tunnel is
     * rotated out. A pool of soft-degraded tunnels can pass tests yet
     * fail every data-phase send (status 3), leaving clients with
     * half-open connects while the ensure gate still sees a "full" pool.
     * Raised from 3 so transient congestion does not mark half the pool
     * degraded and trip collapse-sized rebuilds every few seconds.
     * @since 0.9.71+
     */
    static final int SOFT_DEGRADED_FOR_ENSURE = 5;
    /**
     * <p>Priority weight for service pool builds.  Service pools carry
     * user-facing traffic (eepsites, I2PSnark) and should get priority
     * when the build executor is saturated.
     * @since 0.9.71+
     */
    static final double SERVICE_POOL_PRIORITY = 0.6;
            /** <p>Last time buildFallback() logged its zero-hop-refusal warning, to rate-limit it. */
    private volatile long _lastFallbackWarnTime;
    /**
     * <p>Extra tunnels maintained while the pool is struggling, so LeaseSet
     * publication always has fresh candidates instead of re-signing the
     * same aging leases.
     */
    private static final int STRUGGLE_RESERVE = 2;
    /**
     * <p>Consecutive build timeouts at which the pool starts holding one
     * spare tunnel above target (see {@link #computeDifficultySpare}).
     * @since 0.9.71+
     */
    static final int SPARE_LOW_THRESHOLD = 2;
    /**
     * <p>Consecutive build timeouts at which the spare grows to two tunnels.
     * @since 0.9.71+
     */
    static final int SPARE_HIGH_THRESHOLD = 6;
    /**
     * <p>Default ceiling on the rotation reserve.
     * <p>A send whose path has stalled is moved to another outbound tunnel, and
     * that move needs a second tunnel to move to - see
     * {@code OutboundClientMessageOneShotJob.ROTATION_MIN_POOL_TUNNELS}. A pool
     * held exactly at target has nowhere to go the moment one of its tunnels
     * loses its session, which is the state a long-lived client stream cannot
     * survive. The reserve is the headroom kept for that move, and it is scaled
     * by how many of the pool's tunnels are failing, not only by whether builds
     * time out.
     *
     * @since 0.9.72+
     */
    public static final int ROTATION_RESERVE_CEILING_DEFAULT = 2;
    /**
     * <p>Highest reserve ceiling the Tuner may ask for.
     * <p>Three tunnels of headroom on a target of 3 doubles the pool's footprint
     * and every one of them is a transit slot this router offers the network, so
     * the ladder is bounded one step past the default rather than open-ended.
     *
     * @since 0.9.72+
     */
    public static final int ROTATION_RESERVE_CEILING_MAX = 3;
    /**
     * <p>Reserve ceiling in force, written by the Tuner and read by every pool.
     * <p>Static because the Tuner tunes one router-wide value and applies it to
     * every pool at once, the same way the pool failure threshold and backoff
     * are applied; a per-pool ceiling would be a different parameter per pool
     * with nothing measuring each one.
     *
     * @since 0.9.72+
     */
    private static volatile int _rotationReserveCeiling = ROTATION_RESERVE_CEILING_DEFAULT;
    /**
     * <p>A tunnel counts as in use when it has carried verified traffic within
     * this window.  Generous on purpose: streaming retransmit chains can
     * stall for tens of seconds (observed RTOs of 12-15s and one ACK after
     * 151s), and tearing down the tunnel under a live stream is what turns
     * a slow network into a dead download.
     */
    private static final long IN_USE_TRAFFIC_MS = 5 * 60 * 1000L;
    /**
     * <p>Minimum interval between pre-build triggers per pool.
     * {@link #pruneExcessTunnels()} fires this on every ~15s cycle for every IB pool
     * whose OB pair is depleted.  Without throttling, this generates ~32
     * unnecessary BuildExecutor wakeups per minute, each queuing builds into
     * an already-congested transport pipeline.  The build loop's
     * calculatePairedBuilds() already handles OB pool depletion, so
     * the pre-build trigger is redundant — throttle it to once per 60s.
     * @since 0.9.70
     */
    private long _lastPreBuildTime;

    /**
     * <p>True once this pool has ever reported a non-zero healthy count. Used to
     * distinguish a pool's initial fill (0 healthy, entirely normal) from a
     * pool that had tunnels and drained to zero (genuine degradation worth a
     * WARN). Set in {@link #ensureSufficientTunnels}.
     * @since 0.9.71+
     */
    private volatile boolean _everHadHealthyTunnel;
      /**
       * <p>Last healthy count emitted in a thin-pool warning, or -1 before any.
       * <p>The executor ticks far faster than the pool's health changes, so warning
       * per tick reprinted an unchanged 2/8 hundreds of times a minute. That is
       * worse than noisy: it buries the build failures it sits next to, and a
       * repeated identical value carries no more information than one line.
       *
       * @since 0.9.71+
       */
      private volatile int _lastThinPoolWarned = -1;
      /** <p>Pre-build passes are at least 1 minute apart. */
      private static final long PRE_BUILD_THROTTLE_MS = 60_000;
    /** <p>When the last emergency build pass ran. */
    private volatile long _lastEmergencyBuildTime;
    /** <p>An emergency build pass is followed by a 30 second wait. */
    private static final long EMERGENCY_COOLDOWN_MS = 30_000;
    /**
     * <p>Shorter cooldown during total collapse — when a pool has zero usable AND
     * zero untested tunnels, a 30s cooldown leaves the pool stranded for too
     * long.  The first EMERGENCY build takes ~20s to timeout; with a 30s
     * cooldown the next attempt is 50s later.  During this window all
     * connection attempts to the associated destination fail.
     */
    private static final long EMERGENCY_COLLAPSE_COOLDOWN_MS = 5_000;
    /** <p>Set when a lease set republish is queued. */
    private volatile boolean _leaseSetRepublishPending;
    /**
     * <p>Reentrancy guard for ensureSufficientTunnels().
     * {@link #pruneNonGoodTunnels()} calls removeTunnel() per-tunnel, and removeTunnel()
     * calls ensureSufficientTunnels() — creating recursive build storms that
     * inflate _inProgress and trigger 800+ "Cancelling excess" per session.
     */
    private final AtomicBoolean _ensuringTunnels = new AtomicBoolean(false);

    /**
     * <p>Last time ensureSufficientTunnels() started a batch of builds.
     * Prevents build storms when concurrent events (prune, expire, removal)
     * all trigger ensureSufficientTunnels() within milliseconds.  Builds take
     * 10-40s. Starting duplicate batches within 5s wastes capacity and fills
     * the pool with UNTESTED tunnels that block the addTunnel cap.
     */
    private volatile long _lastDeficitBuildTime;

    /**
     * <p>Lease-material target override, or 0 when none is active.
     * <p>A pool normally replenishes toward {@link #getEffectiveTarget}: enough
     * tunnels to serve traffic. That is the right target most of the time, but it
     * is blind to a second question. A pool can sit at full size while holding
     * nothing with enough life left to be advertised -- {@code pruneExcessTunnels}
     * only prunes once the pool exceeds target, and it skips anything recently
     * active, so a near-expiry tunnel is retained indefinitely and never counted
     * as fresh by {@code countForFreshBuild}. The result is an inbound pool that
     * looks healthy by count and cannot sign a LeaseSet worth publishing.
     * <p>This field bridges that gap, by way of pruning only.
     * {@code RepublishLeaseSetJob} raises it when a mint is imminent and the
     * pool cannot supply viable leases; {@link #pruneExcessTunnels} then offers
     * up tunnels that can no longer be advertised, dropping the pool below its
     * target and so provoking the rebuild. It is deliberately NOT a build
     * target: the required count is at most 2 and {@link #getActiveTarget} is at
     * least 2, so folding it into {@link #getEffectiveTarget} as a floor could
     * never move the number. Build pressure comes from the shortfall, not from
     * inflating the target.
     * <p>The alternative to pruning here is raising
     * {@link #LEASE_MIN_REMAINING_MS} permanently, which buys the same effect by
     * making every tunnel past a fixed age ineligible -- sustained extra build
     * load on a path that is already denied most of its demand.
     *
     * @since 0.9.71+
     */
    private volatile int _leaseSurgeNeed;
    /**
     * <p>Normal minimum interval between ensureSufficientTunnels() runs for a
     * healthy or partially-degraded pool (usable tunnels &gt; 1).
     * @since 0.9.71+
     */
    private static final long ENSURE_THROTTLE_MS = 15_000;
    /**
     * <p>Floor between ensureSufficientTunnels() runs when the pool is collapsed
     * (usable tunnels &lt;= 1).  The long gate is bypassed so recovery is not
     * delayed, but this short floor still spaces prune+sweep work when
     * buildComplete → ensure fires rapidly after fast-failing builds.
     * @since 0.9.71+
     */
    static final long ENSURE_COLLAPSED_MIN_MS = 2_000;
    /**
     * <p>Intermediate ensure gate while the published LeaseSet is incomplete
     * (missing required leases) but the pool is not fully collapsed.
     * Keeps JobQueue a breather without holding replacements for the full
     * healthy 15s window — a thin LeaseSet is a reachability outage.
     * @since 0.9.71+
     */
    private static final long ENSURE_DEGRADED_MS = 5_000;
    /**
     * <p>Last time a tunnel was removed from this pool.  A removal after the
     * last ensure run is a liveness signal: the pool just shrank, so the
     * next ensure should use the short {@link #ENSURE_COLLAPSED_MIN_MS}
     * floor instead of waiting out the healthy 15s gate.
     * @since 0.9.71+
     */
    private volatile long _lastRemovalTime;
    /**
     * <p>Minimum interval between deficit-build batches on a non-collapsed pool.
     * @since 0.9.71+
     */
    private static final long DEFICIT_THROTTLE_MS = 30_000;
    /**
     * <p>Shorter deficit-build spacing while collapsed (zero healthy-safe
     * tunnels, or &lt;= 1 with nothing in flight).  Not a full bypass:
     * fast-failing builds would otherwise re-enter selectSingleHop on
     * every completion and burn JobQueue CPU.  An empty pool uses this
     * cooldown even with builds in flight. Hung builds (17-30s timeouts)
     * must not pin recovery on the 30s healthy gate.  Matches
     * {@link #EMERGENCY_COLLAPSE_COOLDOWN_MS} so recovery stays prompt
     * without build-storming; concurrent builds stay capped by
     * {@link #shouldSkipDueToInProgress(int, int, int)}.
     * @since 0.9.71+
     */
    private static final long DEFICIT_COLLAPSE_COOLDOWN_MS = 5_000;
    /**
     * <p>Intermediate deficit-build spacing while the LeaseSet is incomplete
     * but the pool still has usable tunnels (not collapsed).  Between the
     * collapse cooldown and the healthy 30s gate so a thin LeaseSet refills
     * without hammering peer selection on every cycle.
     * @since 0.9.71+
     */
    private static final long DEFICIT_DEGRADED_MS = 10_000;
    /**
     * <p>Throttle for ensureSufficientTunnels hot path (per pool).  See
     * {@link #ENSURE_THROTTLE_MS} and {@link #ENSURE_COLLAPSED_MIN_MS}.
     * The pre-emergency burst claims its pass with a compare-and-set on this
     * value, so one shortfall dispatches one burst however many threads reach it.
     * @since 0.9.71+
     */
    private final AtomicLong _lastEnsureTime = new AtomicLong();

    /**
     * <p>Last time this pool dispatched a pre-emergency burst, or 0 if it never has.
     * <p>The executor reads this to decide which in-flight builds are governed by
     * this pool's own {@link #MAX_INPROGRESS_PER_POOL_DIR} cap rather than by the
     * global dispatch budget. Without that separation the global budget — derived
     * from outbound bandwidth and therefore deliberately low — subtracts the work
     * of a pool it does not know is in distress, and starves it.
     *
     * @since 0.9.71+
     */
    private volatile long _preEmergencyBurstAt;

    /**
     * <p>How long a pre-emergency burst keeps its in-flight builds exempt from the
     * global dispatch budget. Long enough to cover the replenishment the burst was
     * started for and the timeouts that follow it, short enough that a pool which
     * recovered stops being exempt.
     *
     * @since 0.9.71+
     */
    private static final long PRE_EMERGENCY_EXEMPT_WINDOW_MS = 90_000L;

    /**
     * <p>Whether this pool dispatched a pre-emergency burst recently enough that its
     * in-flight builds are governed by the per-pool cap instead of the global
     * budget. Pure decision helper for unit tests.
     *
     * @param burstAt last pre-emergency burst time in ms, or 0 if never
     * @param now current time in ms
     * @param window how long a burst keeps its builds exempt
     * @return true when in-flight builds of this pool bypass the global reduction
     * @since 0.9.71+
     */
    static boolean isPreEmergencyBurstLive(long burstAt, long now, long window) {
        if (burstAt <= 0) { return false; }
        if (window <= 0) { return false; }
        return now >= burstAt && now - burstAt < window;
    }

    /**
     * <p>Package-visible for the build executor: whether this pool's in-flight builds
     * should bypass the global dispatch budget.
     *
     * @param now current time in ms
     * @return true when a pre-emergency burst is still recent
     * @since 0.9.71+
     */
    boolean isPreEmergencyExempt(long now) {
        return isPreEmergencyBurstLive(_preEmergencyBurstAt, now, PRE_EMERGENCY_EXEMPT_WINDOW_MS);
    }

            /** <p>Default early expiration time for pruned tunnels (120 seconds). */
    static final long DEFAULT_PRUNE_EARLY_EXPIRY = 120L * 1000;
    /** <p>Config key for the early tunnel expiry margin. */
    private static final String PROP_PRUNE_EARLY_EXPIRY = "router.pruneEarlyExpiryDelay";
            /** <p>Legacy alias for {@link #PROP_PRUNE_EARLY_EXPIRY}, read only as a fallback. */
    private static final String LEGACY_PROP_PRUNE_EARLY_EXPIRY = "router.tunnel.pruneEarlyExpiryDelay";
            /** <p>Non-published tunnels with more remaining life than this are fresh — never pruned. */
    private static final long PRUNE_KEEP_IF_FRESH_MS = 9L * 60 * 1000;
            /** <p>Non-published tunnels with less remaining life than this are pruned at publication. */
    private static final long PRUNE_NEAR_EXPIRY_MS = 5L * 60 * 1000;
            /** <p>If less than one success in this many, reduce length (exploratory only). */
    private static final int BUILD_TRIES_LENGTH_OVERRIDE_1 = 10;
    /** <p>Build tries override for the second consecutive failure. */
    private static final int BUILD_TRIES_LENGTH_OVERRIDE_2 = 12;
    /** <p>Build tries override for a client pool's first failure. */
    private static final int BUILD_TRIES_LENGTH_OVERRIDE_CLIENT_1 = 4;
    /** <p>Build tries override for a client pool's second failure. */
    private static final int BUILD_TRIES_LENGTH_OVERRIDE_CLIENT_2 = 5;
    /**
     * <p>Lease end is set this long before the tunnel expires, so peers re-fetch
     * the new LeaseSet while the gateway still routes instead of racing
     * tunnel death.
     */
    private static final long LEASE_SAFETY_MARGIN = 60L * 1000;
    /**
     * <p>Hard ceiling on {@link #getTunnelLifetime}: the standard 10m lifetime plus
     * the 1m grace period other routers afford. The published lease is capped
     * separately at {@link #getLeaseMaxDuration} (10m), so the tunnel runs one
     * grace period past the lease it advertises — which is what keeps the
     * advertised value on the standard 10m. Exceeding 11m buys no overlap: the
     * lease cap binds first, so a longer tunnel is simply paid for during a
     * window no LeaseSet covers.
     * @since 0.9.71+
     */
    static final long MAX_TUNNEL_LIFETIME_MS = 11L * 60 * 1000;
    /**
     * <p>How long one peer's zombie-session credit suppresses the next credit for the
     * same peer. Set to the tunnel lifetime: a session lost, re-established and lost
     * again inside one tunnel lifetime is the same outage, and a loss older than that
     * belongs to a tunnel that is gone. See the {@code _zombieLossCredited} ledger.
     *
     * @since 0.9.72+
     */
    static final long LOSS_CREDIT_COOLDOWN_MS = MAX_TUNNEL_LIFETIME_MS;
    /**
     * <p>Tunnels must have at least this much remaining life to be published.
     * <p>The lease ends {@link #LEASE_SAFETY_MARGIN} before the tunnel expires
     * and the lease end is floored 60s out, so a tunnel closer to death than this
     * would produce a lease ending after the gateway stops routing.
     * <p>Raised from two minutes to three. This is the admission gate for
     * LeaseSet leases, and it is what pins published LeaseSets near the floor:
     * a LeaseSet's staleness is judged on its <em>latest</em> lease (see
     * {@code LeaseSet.isCurrent()}), so admitting near-dead tunnels let one
     * two-minute lease cap the advertised lifetime of the whole set. Client
     * destinations were publishing LeaseSets at 76-120s rather than the 600s the
     * {@code leaseMaxDuration} cap allows.
     * <p>Three minutes is the compromise that still admits tunnels: a tunnel
     * lives 11 minutes, so it is eligible for roughly the first 8. Ten minutes
     * would only be satisfiable in a tunnel's first minute and would starve the
     * pools. {@link #getLeaseViabilityWindow} is the matching window the
     * re-mint side already uses.
     * <p>Effect on pool size: the floor is also an eligibility gate, so a pool
     * short on fresh tunnels now publishes a <em>smaller</em> LeaseSet rather
     * than one full of short-lived leases.
     *
     * @since 0.9.71+
     */
    static final long LEASE_MIN_REMAINING_MS = 3L * 60 * 1000;

    /**
     * <p>How much life the cached LeaseSet must still carry for {@link
     * #isCachedLeaseSetValid} to reuse it, instead of re-minting.
     * <p>This is {@link #LEASE_MIN_REMAINING_MS} less {@link #LEASE_SAFETY_MARGIN}, and
     * it has to be: the mint admits a tunnel with exactly the floor's life left and then
     * dates its lease {@link #LEASE_SAFETY_MARGIN} earlier, so the shortest lease a mint
     * at the floor can produce ends 120 s out. Testing the cached copy against the floor
     * itself asked the mint for a lease life it is not allowed to write, so every copy
     * the pool had just built failed its own validity test and was thrown away and
     * re-minted. Measured on a live router: 146 {@code Rebuilding, cached LeaseSet
     * expires in} rows in 30 minutes, carrying 86-178 s, none of them ever reaching the
     * 180 s the test demanded - a re-mint per pool every couple of minutes, and each
     * re-mint is a fresh publication date for the floodfills to re-flood.
     * <p>Deriving it rather than picking a number keeps the two in step if either the
     * floor or the margin moves.
     *
     * @since 0.9.72+
     */
    static final long LEASE_CACHE_MIN_LIFE_MS = LEASE_MIN_REMAINING_MS - LEASE_SAFETY_MARGIN;

    /**
     * <p>Lease-eligibility floor for an emergency mint, when the pool holds nothing
     * that clears {@link #LEASE_MIN_REMAINING_MS} and the published copy is about
     * to lapse.
     * <p>The normal floor exists so a lease outlives floodfill propagation. A mint
     * inside the emergency window is not chasing propagation — it is keeping a
     * destination reachable at all, and for a destination this router hosts the
     * copy is read straight out of the local store, so there is nothing to
     * propagate. Measured on a live router, pools turned away tunnels they were
     * holding for want of three minutes' life — 16 shortfall rows in 48 minutes
     * named 20 tunnels rejected as "Expiring" while the pool counted 4 or 5
     * tunnels — and the copy then lapsed, which for a hosted destination is a
     * hard send failure: 679 lookups in 20 minutes answered "Locally hosted
     * LeaseSet not in this NetDb" and two sends died 24s later with nothing
     * stored.
     * <p>Sixty seconds is not a chosen interval — it is the floor
     * {@link #computeLeaseEndDate} already clamps every lease end to, so a mint at
     * this floor cannot advertise a lease shorter than the mint would advertise at
     * any other floor above it.
     *
     * @since 0.9.72+
     */
    public static final long EMERGENCY_LEASE_MIN_REMAINING_MS = 60L * 1000;

    /**
     * <p>How much life a lease must still have to be worth putting in a published
     * LeaseSet, measured from the mint.
     * <p>{@link #LEASE_MIN_REMAINING_MS} gates the <em>tunnel</em>'s remaining
     * life; this gates the <em>lease</em> that comes out of it, which is one
     * {@link #LEASE_SAFETY_MARGIN} shorter. A pool filling its lease target from a
     * churning tunnel set otherwise advertises the shortest lease it happens to
     * hold, and the publication cycle is driven off that date: measured on a live
     * router, a server pool holding 11 tunnels with 11m, 11m, 9m, 8m, 5m, 4m, 3m,
     * 2m and under of life published 7 leases, so the set's earliest lease ended
     * 142s out. The republish job read that as "expiring", re-minted every three
     * minutes, and each re-mint re-signed another copy advertising 2-3m while
     * {@code leaseMaxDuration} allows 10m.
     * <p>Six minutes sits outside the publication job's four-minute expiry window
     * with headroom, so a set minted at this floor is re-flooded on the normal
     * cycle instead of re-minted, and it is half the advertised maximum, so the
     * set still carries several leases when the pool is healthy. The trim never
     * takes the set below its lease target - see
     * {@link #advertisedLeaseMinimum(int)}, which records why a thin set that
     * advertises long leases turned out to be worse than a full set that does not.
     *
     * @since 0.9.72+
     */
    static final long LEASE_ADVERTISED_MIN_MS = 6L * 60 * 1000;

    /**
     * <p>How long after its last real byte a tunnel still counts as carrying data,
     * and therefore as a path no prune may cut.
     * <p>A streaming connection chooses its tunnel once, when the session is
     * built, and then pushes bytes through it for as long as the transfer runs
     * - minutes for a large download. The selection stamp
     * {@link PooledTunnelCreatorConfig#isRecentlyActive()} reads is written only
     * when a tunnel is <em>chosen</em>, so it goes stale half a minute into a
     * transfer that is still moving 300 KB/s, and every prune path that consults
     * it sees an idle tunnel and early-expires a live data path. This window
     * reads the stamp written where bytes actually arrive or are ACKed.
     * <p>Two minutes covers the gaps a healthy stream leaves - a window update,
     * a retransmit round, a slow peer - without holding a tunnel that has gone
     * quiet for longer than a lease's useful life.
     *
     * @since 0.9.72+
     */
    static final long TRAFFIC_HOLD_MS = 2L * 60 * 1000;

    /**
     * <p>Early expiry time for pruned tunnels.
     * Reads from {@code router.pruneEarlyExpiryDelay}, falling back to the legacy
     * {@code router.tunnel.pruneEarlyExpiryDelay} alias, then the default (120s).
     * @return early expiry time in milliseconds
     */
    long getPruneEarlyExpiry() {
        return getPruneEarlyExpiry(_context);
    }

    /**
     * <p>Early expiry time for pruned tunnels, shared by every prune path
     * (pool sweep and Remove Slow) so one pool's tunnels cannot be given a
     * different head start than another's for the same configuration.
     * Precedence: canonical {@link #PROP_PRUNE_EARLY_EXPIRY} first, then the
     * legacy {@link #LEGACY_PROP_PRUNE_EARLY_EXPIRY} alias kept for configs
     * and scripts that predate the canonical name, else
     * {@link #DEFAULT_PRUNE_EARLY_EXPIRY}.
     *
     * @param ctx the router context
     * @return early expiry time in milliseconds
     * @since 0.9.71+
     */
    static long getPruneEarlyExpiry(RouterContext ctx) {
        long canonical = ctx.getProperty(PROP_PRUNE_EARLY_EXPIRY, -1L);
        if (canonical >= 0) {return canonical;}
        long legacy = ctx.getProperty(LEGACY_PROP_PRUNE_EARLY_EXPIRY, -1L);
        if (legacy >= 0) {return legacy;}
        return DEFAULT_PRUNE_EARLY_EXPIRY;
    }

    /**
     * <p>Tunnel lifetime from config or default (11 minutes).
     * <p>The tunnel outlives its own published lease by
     * {@link #LEASE_SAFETY_MARGIN} (60s).  That difference is the grace
     * period, and it is what makes the advertised value land on the I2P
     * standard: the lease end is
     * {@code min(tunnel expiry, now + leaseMaxDuration) - 60s}, so with an 11m
     * tunnel and the 10m {@link #getLeaseMaxDuration} cap the cap binds and
     * peers see ~10m.  Shortening the tunnel below the cap would drag the
     * advertised lease down with it — a 10m tunnel advertises only 9m — so the
     * tunnel is deliberately held one grace period above the lease cap.
     * <p>Hard-capped at 11m: other routers afford a 1m grace period beyond the
     * standard 10m lifetime and no more, so a longer tunnel would be paid for
     * during a window no LeaseSet covers and would outlive what peers will
     * tolerate caching.
     * <p>Tunable via {@code i2p.tunnel.lifetime} (default: 660000, capped at 660000).
     *
     * @param ctx the router context
     * @return the tunnel lifetime in milliseconds, never above 11 minutes
     * @since 0.9.71+
     */
    public static int getTunnelLifetime(RouterContext ctx) {
        return (int) Math.min(MAX_TUNNEL_LIFETIME_MS,
                               ctx.getProperty("i2p.tunnel.lifetime", (int) MAX_TUNNEL_LIFETIME_MS));
    }

    /**
     * <p>A lease counts toward a re-mint while it has at least this much
     * remaining: three minutes covers the re-sign request, floodfill
     * propagation, and initial connection establishment, and a tunnel closer
     * to expiry than this is already inside the pool's proactive replacement
     * window (BuildExecutor starts replacing GOOD tunnels 330s out), so
     * counting it would overstate the pool's health.  Shrinks toward two
     * minutes for very short lifetimes so short-lifetime configs aren't
     * stuck deferring forever.
     *
     * @param ctx the router context
     * @return the lease viability window in ms
     */
    public static long getLeaseViabilityWindow(RouterContext ctx) {
        return Math.max(2L * 60 * 1000,
                        Math.min(3L * 60 * 1000,
                                 getTunnelLifetime(ctx) - 2L * 60 * 1000));
    }

    /**
     * <p>Max concurrent builds per direction from config or default (6).
     * Tunable via {@code i2p.tunnel.maxConcurrentBuildsPerDirection} (default: 6).
     *
     * @param ctx the router context
     * @return the max concurrent builds per direction
     */
    static int getMaxConcurrentBuildsPerDirection(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.maxConcurrentBuildsPerDirection", 6);
    }

    /**
     * <p>Startup suppression period from config or default (5 minutes).
     * Tunable via {@code i2p.tunnel.startupTime} (default: 300000).
     *
     * @param ctx the router context
     * @return the startup time in milliseconds
     */
    static long getStartupTime(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.startupTime", 5L * 60 * 1000);
    }

    /**
     * <p>Quantity override threshold from config or default (12).
     * If less than one success in this many, reduce quantity.
     * Tunable via {@code i2p.tunnel.buildTriesQuantityOverride} (default: 12).
     *
     * @param ctx the router context
     * @return the quantity override threshold
     */
    static int getBuildTriesQuantityOverride(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.buildTriesQuantityOverride", 12);
    }

    /**
     * <p>Refresh throttle interval from config or default (2 minutes).
     * Minimum interval between LeaseSet publishes, so a failed inbound
     * tunnel is dropped from the published LeaseSet promptly while staying
     * under the floodfill republish budget (~6 per destination per 10 min).
     * Tunable via {@code i2p.tunnel.refreshThrottle} (default: 120000).
     *
     * @param ctx the router context
     * @return the refresh throttle interval in milliseconds
     */
    static long getRefreshThrottle(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.refreshThrottle", 2L * 60 * 1000);
    }

    /**
     * <p>LeaseSet build minimum interval from config or default (2 minutes).
     * Minimum interval between LeaseSet object rebuilds, kept at or below the
     * refresh throttle so a republish always reflects the current tunnel set
     * (including newly built tunnels and excluding failed ones).
     * Tunable via {@code i2p.tunnel.leasesetBuildMinInterval} (default: 120000).
     *
     * @param ctx the router context
     * @return the LeaseSet build minimum interval in milliseconds
     */
    static long getLeaseSetBuildMinInterval(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.leasesetBuildMinInterval", 2L * 60 * 1000);
    }

    /**
     * <p>Maximum lease set lease duration from config or default (10 minutes).
     * Lease end dates in published LeaseSets are capped to this value from now,
     * so peers re-fetch our LeaseSet sooner than the 11-minute tunnel lifetime.
     * The tunnel itself continues to process messages; only the cached
     * LeaseSet on the requesting side expires earlier, triggering a re-fetch.
     * <p>
     * The 5-minute republish cycle re-floods (or re-mints) well before a lease
     * dies: the re-mint floor re-signs any stored copy under 10 minutes, and
     * the reschedule anchors each check inside the 5-minute expiry window.
     * Set &quot;{@code i2p.tunnel.leaseMaxDuration}&quot; explicitly to override.
     *
     * @param ctx the router context
     * @return the maximum lease duration in milliseconds
     */
    static long getLeaseMaxDuration(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.leaseMaxDuration", 10L * 60 * 1000);
    }

    /**
     * <p>Stat name prefix for a zombie tunnel - one whose local transport session
     * died after the build completed - suffixed with the {@link SessionLoss}
     * attribution. The suffix set is exactly the enum, so adding a cause without
     * registering it would put the write back into the silent-drop path.
     */
    static final String STAT_ZOMBIE_SESSION_LOSS = "tunnel.poolZombieSessionLoss.";

    /**
     * <p>Stat name for the tunnels dropped outright because their transport session
     * had already been gone for the hysteresis window.
     */
    static final String STAT_LOST_SESSION_DROPPED = "tunnel.poolLostSessionDropped";

    /**
     * <p>Stat name for asking the transport to put back a local-hop session this router
     * closed itself. The value is 1 when the probe left the router and 0 when it could
     * not be sent, so the counter reads as the repair's success rate rather than only
     * its frequency.
     *
     * @since 0.9.72+
     */
    static final String STAT_LOST_SESSION_PROBED = "tunnel.poolLostSessionProbed";

    /**
     * <p>Stat name prefix for a zombie exclusion, suffixed with the transport the
     * local hop used. The suffix set is {@link #TRANSPORT_BUCKETS}.
     */
    static final String STAT_ZOMBIE_TRANSPORT = "tunnel.poolZombieTransport.";

    /**
     * <p>Stat name prefix for every pool tunnel's local-hop transport - the base
     * rate the zombie split above is read against. Same suffix set, so the two
     * families stay comparable.
     */
    static final String STAT_LOCAL_HOP_TRANSPORT = "tunnel.poolLocalHopTransport.";

    /**
     * <p>Stat name for a pool rebuild declined because peer selection had no usable
     * peers; the value written is the fast-peer count at decline time.
     */
    static final String STAT_STARVATION_DECLINED = "tunnel.poolStarvationDeclined";

    /**
     * <p>Stat name for a LeaseSet rebuilt because a lease it advertised had no
     * transport session to its local hop; the value written is how many
     * advertised leases were dead at that moment.
     */
    static final String STAT_LEASESET_ZOMBIE_LEASE = "tunnel.poolLeaseSetZombieLease";

    /**
     * <p>Stat name for the state of an advertised LeaseSet on every dead-lease check;
     * the value written is how many of the advertised leases can deliver right now.
     * The zombie counter above only fires when at least one lease is dead, so its
     * average is taken over the bad checks and a pool advertising nothing usable read
     * healthy in between them.
     *
     * @since 0.9.72+
     */
    static final String STAT_LEASESET_LIVE_LEASES = "tunnel.poolLeaseSetLiveLeases";

    /**
     * <p>Stat name for a lease withheld from a new LeaseSet for want of a transport
     * session to its local hop.
     */
    static final String STAT_LEASESET_NO_SESSION = "tunnel.poolLeaseSetNoSession";

    /**
     * <p>Stat name for a published LeaseSet; the value written is how long the set
     * advertises itself for - the earliest lease end minus now.
     * <p>Every rule about lease lifetime is a rule about this number, and until
     * now the only record of it was a log row that rotates away in half an hour.
     * Measured from those rows: 111 publishes in 44 minutes advertised 136s to 3m
     * against a rebuild window of 3m to 4m, so the network was told to use routes
     * that were already inside the pool's own replacement window.
     */
    static final String STAT_LEASESET_ADVERTISED_MS = "tunnel.poolLeaseAdvertisedMs";

    /**
     * <p>Stat name for a published LeaseSet that advertises a route this pool cannot
     * keep: its advertised lifetime is shorter than the window in which the pool
     * replaces the tunnel behind its shortest lease, <b>and</b> the pool has no
     * build in progress to replace it. The value written is 1.
     * <p>The second half is what makes the counter mean something. A healthy pool's
     * oldest tunnel enters that window at the moment the pool replaces it, so the
     * first half alone flags an ordinary mid-life state - 39% of publishes on a
     * live router. See {@link #publishedSetNeedsRebuild(boolean, int)}.
     */
    static final String STAT_LEASESET_LAPSE = "tunnel.poolLeaseLapse";

    /**
     * <p>Stat name for a published LeaseSet whose advertised lifetime ends inside the
     * window in which this pool starts replacing the tunnel behind its shortest
     * lease, whether or not a replacement is building; the value written is 1.
     * <p>This is the raw half of {@link #STAT_LEASESET_LAPSE}, and the two are meant
     * to be read as a ratio. A short lease with a replacement building is a pool
     * healing on schedule; one without is a pool advertising a route that will die.
     * The first ratio says which of the two a short publish was, and it also shows
     * the yardstick moving: this count rises when the lead time grows with the
     * pool's build-timeout rate, even when nothing about the leases changed.
     */
    static final String STAT_LEASESET_LEAD_SHORT = "tunnel.poolLeaseLeadShort";

    /**
     * <p>Stat name for a pool escaping a short-lived published LeaseSet; the value
     * written is how long it spent advertising the short set before a publish
     * either carried a lease long enough to outlast the rebuild window or found a
     * replacement already building.
     * <p>Read it as a span between publishes, not as a build time: the clock is only
     * sampled where a LeaseSet is published, so one publish cycle is the floor, and
     * a pool that has a replacement under way has already escaped. Measured over
     * 8h45m on a live router: 130-167s average, 235s highest, 849 samples - two to
     * three publish cycles, not a build.
     */
    static final String STAT_LEASESET_RECOVERY_MS = "tunnel.poolLeaseRecoveryMs";

    /** <p>Transport bucket for a peer publishing no address we can read. */
    static final String BUCKET_UNKNOWN = "unknown";

    /** <p>Transport bucket for a peer whose local hop speaks NTCP. */
    static final String BUCKET_NTCP = "NTCP";

    /** <p>Transport bucket for a peer whose local hop speaks NTCP2. */
    static final String BUCKET_NTCP2 = "NTCP2";

    /** <p>Transport bucket for a peer whose local hop speaks SSU. */
    static final String BUCKET_SSU = "SSU";

    /** <p>Transport bucket for a peer whose local hop speaks SSU2. */
    static final String BUCKET_SSU2 = "SSU2";

    /**
     * <p>Every bucket {@link #zombieTransportBucket(String)} can fold a transport
     * style to, and therefore every suffix the two transport families use.
     * Registration walks this list, so a style folded to a bucket missing here
     * is the only way a transport counter can go unregistered.
     */
    static final String[] TRANSPORT_BUCKETS = {BUCKET_NTCP, BUCKET_NTCP2, BUCKET_SSU, BUCKET_SSU2,
                                               BUCKET_UNKNOWN};

    /**
     * <p>Register the pool-side counters written from the zombie, lost-session and
     * starvation paths. None of them had ever been created: {@link
     * StatManager#addRateData(String, long)} looks the name up and drops the
     * write when no such stat exists, so all five recorded nothing while looking
     * like working counters, and the console showed no row for them at all.
     *
     * <p>All of them are declared required - {@code createRateStat()} returns
     * without creating anything unless <code>stat.full</code> is set, and that
     * property defaults to false, so a plain declaration would have been the
     * same silence under another name. They sit in the "Tunnels" group beside
     * the pool's other counters, on the short-term periods those use.
     *
     * @param stats the context's stat manager
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        for (SessionLoss loss : SessionLoss.values()) {
            stats.createRequiredRateStat(STAT_ZOMBIE_SESSION_LOSS + loss.name(),
                                         "Zombie tunnel, local transport session lost (" + loss.name() +
                                         ")", "Tunnels", RateConstants.SHORT_TERM_RATES);
        }
        for (String bucket : TRANSPORT_BUCKETS) {
            stats.createRequiredRateStat(STAT_ZOMBIE_TRANSPORT + bucket,
                                         "Zombie tunnel excluded, local hop transport " + bucket,
                                         "Tunnels", RateConstants.SHORT_TERM_RATES);
            stats.createRequiredRateStat(STAT_LOCAL_HOP_TRANSPORT + bucket,
                                         "Pool tunnels, local hop transport " + bucket,
                                         "Tunnels", RateConstants.SHORT_TERM_RATES);
        }
        stats.createRequiredRateStat(STAT_LOST_SESSION_DROPPED,
                                     "Tunnels dropped, transport session gone over the hysteresis window",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LOST_SESSION_PROBED,
                                     "Lost local-hop session probed for reconnect (1 sent, 0 failed)",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_STARVATION_DECLINED,
                                     "Pool rebuild declined, fast peers (count)",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_ZOMBIE_LEASE,
                                     "Advertised leases with no session to their local hop",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_LIVE_LEASES,
                                     "Advertised leases that can deliver right now (count)",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_NO_SESSION,
                                     "Leases withheld from a LeaseSet, no session to the local hop",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_ADVERTISED_MS,
                                     "Published LeaseSet advertised lifetime (ms)",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_LAPSE,
                                     "LeaseSet advertises a short route, nothing building behind it",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_LEAD_SHORT,
                                     "LeaseSet life inside the pool's rebuild lead time",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(STAT_LEASESET_RECOVERY_MS,
                                     "Time advertising a short LeaseSet (ms)",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        // The exclusion tallies, beside the counts they are subtracted from.
        // They sat in TunnelPoolManager's constructor, where the third of the
        // three was left out - and a write to a name nobody created is dropped
        // without a trace, so reconnecting zombies recorded nothing.
        stats.createRequiredRateStat(ZOMBIE_STAT_HEALTHY,
                                     "Zombie tunnels excluded from the healthy count",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(ZOMBIE_STAT_USABLE,
                                     "Zombie tunnels excluded from the usable count",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
        stats.createRequiredRateStat(ZOMBIE_STAT_RECOVERING,
                                     "Zombie tunnels kept in the health counts, inside the reconnect grace",
                                     "Tunnels", RateConstants.SHORT_TERM_RATES);
    }

    /**
     * <p>Tunnel pool.
     *
     * @param ctx the router context
     * @param mgr the pool manager owning this pool
     * @param settings the pool's tunnel quantity, direction and exploratory flags
     * @param sel the peer selector used to choose tunnel build participants
     */
    TunnelPool(RouterContext ctx, TunnelPoolManager mgr, TunnelPoolSettings settings, TunnelPeerSelector sel) {
        _context = ctx;
        _log = ctx.logManager().getLog(TunnelPool.class);
        _manager = mgr;
        _settings = settings;
        _tunnels = new ArrayList<>(settings.getTotalQuantity());
        _peerSelector = sel;
        _started = System.currentTimeMillis();
        _lastRefreshTime = -getRefreshThrottle(ctx);
        _lastRateUpdate = _started;
        _firstInstalled = ctx.getProperty("router.firstInstalled", 0L) + 60L * 60 * 1000;
        String name;
        if (_settings.isExploratory()) {name = "Exploratory";}
        else {
            name = _settings.getDestinationNickname();
            // just strip HTML here rather than escape it everywhere in the console
            if (name != null) {name = DataHelper.stripHTML(name);}
            else {
                Hash d = _settings.getDestination();
                name = d != null ? "[" + d.toShortBase32() + "]" : "[null]";
            }
        }
        _rateName = "[" + name + "] " + (_settings.isInbound() ? "InBps" : "OutBps");
        refreshSettings();
        ctx.statManager().createRequiredRateStat("tunnel.matchLease", "How often our Outbound Endpoint matches their Inbound Gateway", "Tunnels",
                                         RateConstants.SHORT_TERM_RATES);
        registerStats(ctx.statManager());
    }

    /**
     * <p>Warning, this may be called more than once
     * (without an intervening shutdown()) if the
     * tunnel is stopped and then restarted by the client manager with the same
     * Destination (i.e. for servers or clients w/ persistent key,
     * or restarting close-on-idle clients).
     */
    synchronized void startup() {
        synchronized (_inProgress) {_inProgress.clear();}
        if (_log.shouldDebug()) {
            _log.debug(toString() + " -> Starting the pool * Was alive: " + _alive);
        }
        _alive = true;
        _started = System.currentTimeMillis();
        _lastRateUpdate = _started;
        // A restarted pool keeps the bytes its earlier tunnels carried, and the stat
        // created below starts empty - snapshot the counters rather than letting the
        // first event report the whole previous run.
        _lastRateBytes = _settings.isInbound() ? getLifetimeBytesIn() : getLifetimeBytesOut();
        _manager.tunnelFailed();
        publishInitialLeaseSet();
        createRateStatForName(computeStartupName());
    }

    /**
     * <p>Build and publish the first LeaseSet on startup for server pools so
     * clients can find the destination immediately.
     */
    private void publishInitialLeaseSet() {
        if (!isServerPool()) {return;}
        LeaseSet ls = null;
        _tunnelsLock.lock();
        try {ls = locked_buildNewLeaseSet();} finally {_tunnelsLock.unlock();}
        if (ls != null) {requestLeaseSet(ls, true);}
    }

    /**
     * <p>Display name for the rate stat: "Exploratory tunnels" for exploratory
     * pools, otherwise the destination nickname (HTML-stripped) or the
     * destination's base32 address.
     *
     * @return the label for this pool's rate stat, never null
     */
    private String computeStartupName() {
        if (_settings.isExploratory()) {return "Exploratory tunnels";}
        String name = _settings.getDestinationNickname();
        // just strip HTML here rather than escape it everywhere in the console
        if (name != null) {return DataHelper.stripHTML(name);}
        Hash d = _settings.getDestination();
        return d != null ? d.toBase32() : "[null]";
    }

    /**
     * <p>The rate buckets this pool's bandwidth stat carries.
     * <p>The one-minute bucket is what the stats page graphs; the five-minute one is
     * what {@link #getAvgBWPerTunnel()} reads, and a stat registered without it makes
     * that method answer 0 for every build forever - which is what it did, since
     * {@code BuildRequestor} only uses the answer to decide whether to widen a short
     * build message's bandwidth hint.
     */
    static final long[] BW_STAT_RATES = new long[] {RateConstants.ONE_MINUTE,
                                                    RateConstants.FIVE_MINUTES};

    /**
     * <p>Shortest gap between two events on this pool's bandwidth stat, in ms. It sits
     * just under the router's 50s coalesce interval so that pass always records an
     * event, and well above zero so a burst of tunnel removals cannot fill the
     * one-minute bucket with rates measured over a couple of seconds.
     *
     * @since 0.9.72+
     */
    static final long RATE_SAMPLE_MIN_MS = 45 * 1000L;

    /**
     * <p>Register the pool's bandwidth rate stat.
     *
     * @param name display name the stat is labelled with, from computeStartupName()
     */
    private void createRateStatForName(String name) {
        _context.statManager().createRequiredRateStat(_rateName, (_settings.isInbound() ? "In " : "Out ") +
                               "(B/s) for " + name, _settings.isExploratory() ? "Tunnels [Exploratory]" : "Tunnels [Services]",
                               BW_STAT_RATES);
    }

    /**
     * <p>Shut down the pool and clean up resources.
     */
    synchronized void shutdown() {
        if (_log.shouldInfo()) {_log.info(toString() + ": Shutdown called");}
        _alive = false;
        _context.statManager().removeRateStat(_rateName);
        synchronized (_inProgress) {_inProgress.clear();}
        _consecutiveBuildTimeouts.set(0);
        _cachedLeaseSet = null;
        _lastLeaseSetBuildTime = 0;

        // Clean up tunnels list to prevent memory leak - configs hold
        // references to HopConfig, peers, crypto material, etc.
        _tunnelsLock.lock();
        try {
            for (TunnelInfo info : _tunnels) {
                removeFromDispatcherAndExpiration(info);
            }
            _tunnels.clear();
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>RateStat name for the bandwidth graph.
     * @return non-null
     * @since 0.9.35
     */
    public String getRateName() {return _rateName;}

    /**
     * <p>TunnelPoolManager that owns this pool.
     * @return non-null
     * @since 0.9.69+
     */
    public TunnelPoolManager getTunnelPoolManager() {return _manager;}

    /**
     * <p>Get a rate stat, caching the handle so per-build lookups skip the
     * StatManager lookup.  Null results are not cached — the stat may be
     * registered after the first use.
     * @param slot the cached handle, null until first found
     * @param name the stat name
     * @return the stat, or null if not registered
     */
    private RateStat getRateStat(RateStat[] slot, String name) {
        RateStat rs = slot[0];
        if (rs == null) {
            rs = _context.statManager().getRate(name);
            slot[0] = rs;
        }
        return rs;
    }

    /**
     * <p>Average bandwidth per tunnel in the pool.
     * @return average bandwidth per configured tunnel in Bps
     * @since 0.9.66
     */
    public int getAvgBWPerTunnel() {
        RateStat stat = getRateStat(_avgBWStatSlot, _rateName);
        if (stat == null)
            return 0;
        Rate rate = stat.getRate(RateConstants.FIVE_MINUTES);
        if (rate == null)
            return 0;
        int count = _settings.isInbound() ? _settings.getQuantity() : _settings.getTotalQuantity();
        if (count <= 0)
            return 0;
        return (int) (((float) rate.getAvgOrLifetimeAvg()) / count);
    }

    /** <p>Re-reads the pool's settings from the config. */
    private void refreshSettings() {
        if (!_settings.isExploratory()) {return;} // don't override client specified settings
        Properties props = new Properties();
        props.putAll(_context.router().getConfigMap());
        if (_settings.isInbound()) {
            _settings.readFromProperties(TunnelPoolSettings.PREFIX_INBOUND_EXPLORATORY, props);
        } else {
            _settings.readFromProperties(TunnelPoolSettings.PREFIX_OUTBOUND_EXPLORATORY, props);
        }
    }

    /**
     * <p>Pull a random tunnel out of the pool.  If there are none available but
     * the pool is configured to allow 0hop tunnels, this builds a fake one
     * and returns it.
     *
     * @return null on failure, but it should always build and return a fallback
     */
    TunnelInfo selectTunnel() {return selectTunnel(true);}

    /**
     * <p>Select a tunnel for use, falling back to last-resort and degraded
     * tunnels, then to a fresh zero-hop build, then to a retry.
     *
     * @param allowRecurseOnFail true to retry once after building a fallback
     * @return null on failure, but it should always build and return a fallback
     */
    private TunnelInfo selectTunnel(boolean allowRecurseOnFail) {
        boolean avoidZeroHop = !_settings.getAllowZeroHop();
        long now = _context.clock().now();
        long uptime = _context.router().getUptime();

        TunnelInfo selected = selectFromPool(now, uptime, avoidZeroHop);
        if (selected != null) {return selected;}

        if (_alive) {buildFallback();}
        if (allowRecurseOnFail) {return selectTunnel(false);}
        return null;
    }

    /**
     * <p>One selection pass over the pool: normal scan (long tunnels only when
     * avoiding zero-hop), then backlogged/last-resort, then degraded.  Logs
     * the no-tunnels warning (rate-limited) when the pool is empty.
     *
     * @param now current time in ms
     * @param uptime router uptime in ms
     * @param avoidZeroHop true to skip zero-hop tunnels on the first pass
     * @return a usable tunnel, or null
     * @since 0.9.71+ (extracted from selectTunnel to reduce complexity)
     */
    private TunnelInfo selectFromPool(long now, long uptime, boolean avoidZeroHop) {
        boolean shouldWarn = false;
        _tunnelsLock.lock();
        try {
            if (_tunnels.isEmpty()) {
                shouldWarn = _log.shouldWarn() && uptime > getStartupTime(_context) && shouldLogNoTunnelsWarning();
            } else {
                // Random start index for statistical load balancing
                int startIdx = _context.random().nextInt(_tunnels.size());
                TunnelInfo lastResortTunnel = null;
                // Skip last resort tunnels on first pass - only use if no other option
                if (avoidZeroHop) {
                    ScanResult pass1 = scanPoolForTunnel(startIdx, now, true, null);
                    if (pass1.chosen != null) {return pass1.chosen;}
                    TunnelInfo backlogged = handleBacklogged(pass1);
                    if (backlogged != null) {return backlogged;}
                    lastResortTunnel = pass1.lastResort;
                }
                ScanResult pass2 = scanPoolForTunnel(startIdx, now, false, lastResortTunnel);
                if (pass2.chosen != null) {return pass2.chosen;}
                TunnelInfo selected = useLastResortOrBacklogged(pass2.lastResort, pass2.backlogged, uptime);
                if (selected != null) {return selected;}
                return pickDegradedTunnel(now);
            }
        } finally {_tunnelsLock.unlock();}
        // Only reached when the pool was empty
        if (shouldWarn) {
            logNoTunnelsWarning(PoolState.EMPTY);
        }
        return null;
    }

    /**
     * <p>Handle a pass whose chosen tunnel was null but which recorded a
     * backlogged candidate: warn and fall back to it.  Only the first pass
     * (avoidZeroHop) uses this, since the second pass already includes
     * last-resort tunnels.
     *
     * @param pass the scan result to take a backlogged candidate from
     * @return the backlogged tunnel, or null
     */
    private TunnelInfo handleBacklogged(ScanResult pass) {
        if (pass.backlogged != null) {
            // Per pass on the dispatch path, so it fires in bursts (1913 lines in
            // one minute). Naming the gateway we fell back to is the actionable part.
            _log.warnThrottled("pool-all-backlogged",
                               toString() + " -> Using a backlogged tunnel"
                               + " * Gateway: [" + pass.backlogged.getPeer(0).toShortBase64() + ']');
            recordPooledActivity(pass.backlogged);
            return pass.backlogged;
        }
        return null;
    }

    /**
     * <p>Prefer the recorded last-resort tunnel, then the backlogged fallback,
     * when a scan pass found nothing better.
     *
     * @param lastResort the tunnel kept as a fallback of last resort, or null
     * @param backlogged the tunnel whose local hop is backlogged, or null
     * @param uptime router uptime in ms, used to silence the warning while the
     *               router is still warming up
     * @return the tunnel to use, or null if neither exists
     */
    private TunnelInfo useLastResortOrBacklogged(TunnelInfo lastResort, TunnelInfo backlogged, long uptime) {
        if (lastResort != null) {
            if (_log.shouldWarn() && uptime > 120L * 1000 && shouldLogLastResortWarning()) {
                _log.warn(toString() + " -> Using last resort tunnel as only option");
            }
            recordPooledActivity(lastResort);
            return lastResort;
        }
        if (backlogged != null) {
            recordPooledActivity(backlogged);
            return backlogged;
        }
        return null;
    }

    /**
     * <p>Result of a pool scan: the chosen tunnel (or null), the backlogged
     * fallback candidate, and the recorded last-resort tunnel.
     */
    private static class ScanResult {
        /** <p>The tunnel selected for a lease. */
        final TunnelInfo chosen;
        /** <p>A tunnel held back for backlog, used if needed. */
        final TunnelInfo backlogged;
        /** <p>A tunnel used only when nothing better exists. */
        final TunnelInfo lastResort;
        /**
         * <p>Holds one pass over the tunnel list.
         *
         * @param chosen the tunnel selected
         * @param backlogged the tunnel held for backlog
         * @param lastResort the fallback tunnel
         */
        ScanResult(TunnelInfo chosen, TunnelInfo backlogged, TunnelInfo lastResort) {
            this.chosen = chosen;
            this.backlogged = backlogged;
            this.lastResort = lastResort;
        }
    }

    /**
     * <p>Select a tunnel to serve as a test round's partner, with no preference
     * for which gateway the round's far end can reach. See {@link
     * #selectTunnelForTest(Set)} for the preference and why a round wants one.
     *
     * @return the chosen tunnel, or null if none passes the scan gates
     * @since 0.9.71+
     */
    TunnelInfo selectTunnelForTest() {
        return selectTunnelForTest(null);
    }

    /**
     * <p>Select a tunnel to serve as a test round's partner, preferring partners
     * that have demonstrated they work, and among partners of equal quality one
     * whose gateway the round's far end can hand a reply to directly.
     * <p>Distinct from {@link #selectTunnel}, which serves the live data
     * path and must keep its uniform-random choice: changing that would alter
     * which tunnel carries real traffic, which is well outside what a
     * diagnosis warrants.  This is used only where a test round picks the leg
     * its reply comes back through.
     * <p>A test round is a composite of the tunnel under test and the partner
     * the reply arrives through, and a single pass/fail bit cannot separate
     * them.  Choosing partners uniformly at random therefore injects a source
     * of noise that looks exactly like a failing tunnel: a partner whose
     * gateway has gone quiet since the tunnel was built still satisfies every
     * status gate, because those gates inspect the tunnel and never its
     * peers.  Ranked preference costs nothing and cannot reject a working
     * partner, because every tier falls through to the existing behaviour.
     * <p>Preference order, best first:
     * <ol>
     * <li>tested GOOD <em>and</em> carrying recent real traffic — the only
     * tier that proves the tunnel works end to end, since receiving
     * data means its gateway is delivering</li>
     * <li>tested GOOD</li>
     * <li>carrying real traffic, status not yet known</li>
     * <li>anything passing the scan gates (the previous behaviour)</li>
     * </ol>
     * <p>Deliberately a preference and not a filter.  A transport-level
     * reachability probe on the gateway was considered and rejected: the
     * gateway is a peer we may hold no session with, or an established but
     * idle one, so treating "not established" as disqualifying would discard
     * good partners and could make the round trip worse.
     * <p>An outbound round's reply is injected into the partner tunnel by the far
     * end of the tunnel under test, at that partner's gateway - a router the far
     * end may hold no session with at all.  That hop is where the two directions
     * of the test cycle part company: measured on a live router on 2026-12-23,
     * inbound rounds, whose reply is delivered by our own gateway, answered 1,141
     * times against 59 failures, while outbound rounds answered 354 against 292,
     * with both of our own legs sound in 97% of the silent ones and no partner
     * carrying more than 6% of the failures.  Naming a partner whose gateway is
     * the far end itself, or the hop that carried the request to it a moment ago,
     * removes the hop - that router is already holding the session it needs.  It
     * was available for 11 of 57 outbound tunnels at the time, so this fires
     * sometimes rather than always, and when it cannot the choice is exactly what
     * it was before.
     *
     * @param adjacentHops routers that can hand this round's reply to us without
     *                     needing a session - the far end of the tunnel under
     *                     test and the hop that delivered the request to it; null
     *                     for no preference
     * @return the chosen tunnel, or null if none passes the scan gates
     * @since 0.9.72+
     */
    TunnelInfo selectTunnelForTest(Set<Hash> adjacentHops) {
        long now = _context.clock().now();
        boolean avoidZeroHop = !_settings.getAllowZeroHop();
        _tunnelsLock.lock();
        try {
            TunnelInfo best = null;
            int bestTier = Integer.MAX_VALUE;
            long bestTraffic = Long.MIN_VALUE;
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get((i + _context.random().nextInt(_tunnels.size())) % _tunnels.size());
                if (!passesScanGates(info, now, avoidZeroHop)) {continue;}
                if (info instanceof PooledTunnelCreatorConfig && ((PooledTunnelCreatorConfig) info).isLastResort()) {continue;}
                int tier = partnerPreferenceTier(info, adjacentHops);
                long traffic = info.getLastRealTraffic();
                // Strictly better tier wins; within a tier, more recent real
                // traffic wins.  Scanning in random order means no candidate
                // has a positional advantage.
                if (tier < bestTier || (tier == bestTier && traffic > bestTraffic)) {
                    best = info;
                    bestTier = tier;
                    bestTraffic = traffic;
                }
            }
            if (best != null) {
                recordPooledActivity(best);
                return best;
            }
        } finally {_tunnelsLock.unlock();}
        if (_alive) {buildFallback();}
        return selectTunnel();
    }

    /**
     * <p>Rank a candidate test partner; lower is better.  See
     * {@link #selectTunnelForTest()} for why this is a preference.
     *
     * @param info a tunnel that already passed the scan gates
     * @return the preference tier, 0 best
     * @since 0.9.71+
     */
    static int partnerPreferenceTier(TunnelInfo info) {
        return partnerPreferenceTier(info, null);
    }

    /** <p>Tested GOOD and carrying real traffic - the best test partner. */
    static final int TIER_GOOD_LIVE = 0;

    /** <p>Tested GOOD, no recent real traffic. */
    static final int TIER_GOOD = 1;

    /** <p>Carrying real traffic, test status not yet known. */
    static final int TIER_LIVE = 2;

    /** <p>Everything else that passed the scan gates. */
    static final int TIER_OTHER = 3;

    /**
     * <p>Tier discount for a partner whose gateway the round's far end can reach
     * without a new session.  Larger than the whole tier range, so it decides the
     * choice, but applied only to a partner already tested GOOD - an untested
     * partner is never preferred over a working one on adjacency alone.
     */
    static final int ADJACENT_GATEWAY_BONUS = 4;

    /**
     * <p>Rank a candidate test partner, discounting one whose gateway the round's
     * far end can hand the reply to directly.  See {@link
     * #selectTunnelForTest(Set)} for why that hop is worth skipping.
     *
     * @param info a tunnel that already passed the scan gates
     * @param adjacentHops routers holding a session the reply can travel on, null
     *                     for no preference
     * @return the preference tier, lower is better, possibly negative for an
     *         adjacent GOOD partner
     * @since 0.9.72+
     */
    static int partnerPreferenceTier(TunnelInfo info, Set<Hash> adjacentHops) {
        boolean good = info.getTestStatus() == TunnelTestStatus.GOOD;
        // Receiving real data proves the whole tunnel delivers, gateway
        // included, so it outranks a bare status.
        boolean live = info.getLastRealTraffic() > 0 || info.getVerifiedBytesTransferred() > 0;
        int tier;
        if (good && live) {tier = TIER_GOOD_LIVE;}
        else if (good) {tier = TIER_GOOD;}
        else if (live) {tier = TIER_LIVE;}
        else {tier = TIER_OTHER;}
        if (tier <= TIER_GOOD && adjacentHops != null && adjacentHops.contains(info.getPeer(0))) {
            tier -= ADJACENT_GATEWAY_BONUS;
        }
        return tier;
    }

    /**
     * <p>Scan the pool from a random start index for a usable tunnel.  Skips
     * last-resort tunnels (recording the first seen), failed tunnels, and
     * tunnels over the max consecutive-failure cap — test failures are
     * often reply-path problems, not tunnel quality, so let data prove the
     * tunnel works.  A candidate is accepted when it is non-expired and
     * its next peer is not backlogged (inbound pools skip the backlog
     * check, and short tunnels are exempt). The first pass additionally
     * requires length &gt; 1.  Backlogged candidates are recorded as a
     * fallback.
     *
     * @param startIdx where the scan starts, for a positionally unbiased pass
     * @param now current time in ms, for the expiry check
     * @param longTunnelsOnly first-pass mode (zero-hop-avoiding pools): long tunnels only
     * @param lastResortTunnel first-pass result, kept by the second pass if set
     * @return the scan result
     */
    private ScanResult scanPoolForTunnel(int startIdx, long now, boolean longTunnelsOnly, TunnelInfo lastResortTunnel) {
        TunnelInfo backloggedTunnel = null;
        // A tunnel with no transport session to our next hop cannot carry the send at
        // all, but it is still better than nothing - see preferSessionGone().
        TunnelInfo sessionGoneTunnel = null;
        for (int i = 0; i < _tunnels.size(); i++) {
            int idx = (startIdx + i) % _tunnels.size();
            TunnelInfo info = _tunnels.get(idx);
            if (info instanceof PooledTunnelCreatorConfig && ((PooledTunnelCreatorConfig) info).isLastResort()) {
                if (lastResortTunnel == null || longTunnelsOnly) {lastResortTunnel = info;}
                continue;
            }
            if (!passesScanGates(info, now, longTunnelsOnly)) {continue;}
            if (isLocalHopUnreachable(info)) {
                if (sessionGoneTunnel == null) {sessionGoneTunnel = info;}
                continue;
            }
            if (!_settings.isInbound() && info.getLength() > 1 &&
                _context.commSystem().isBacklogged(info.getPeer(1))) {
                backloggedTunnel = info;
                continue;
            }
            resetConsecutiveTimeoutsOnSuccess();
            recordPooledActivity(info);
            return new ScanResult(info, null, lastResortTunnel);
        }
        TunnelInfo fallback = preferSessionGone(backloggedTunnel, sessionGoneTunnel);
        if (fallback != null) {
            recordPooledActivity(fallback);
            return new ScanResult(fallback, null, lastResortTunnel);
        }
        return new ScanResult(null, backloggedTunnel, lastResortTunnel);
    }

    /**
     * <p>Pure decision: when a scan found no tunnel it liked, which of the two it held
     * aside does the send get.
     * <p>A tunnel whose local hop has no transport session cannot carry the send at all
     * - the bytes are handed to a session that is not there. A tunnel whose next-hop
     * peer is backlogged can carry it as soon as the backlog drains, and the backlog is
     * re-checked on every send, so the backlogged tunnel is the better draw and the
     * session-gone one is only used when the scan found nothing else. Holding the
     * session-gone tunnel aside rather than rejecting it keeps a pool whose every
     * tunnel lost its session behaving as it does today instead of reporting no
     * tunnels at all.
     *
     * @param backlogged a tunnel held aside because its next hop is backlogged, or null
     * @param sessionGone a tunnel held aside because its local hop has no session, or
     *                    null
     * @return the session-gone tunnel when nothing better was found, null otherwise
     * @since 0.9.72+
     */
    static TunnelInfo preferSessionGone(TunnelInfo backlogged, TunnelInfo sessionGone) {
        return backlogged == null && sessionGone != null ? sessionGone : null;
    }

    /**
     * <p>Whether a pooled tunnel passes the scan eligibility gates: not
     * failed, not over the consecutive-test-failure cap (test failures are
     * often reply-path problems, not tunnel quality), non-expired, and —
     * on the first pass. Longer than a single hop.  Pure decision. No
     * side effects.
     *
     * @param info the candidate tunnel
     * @param now current time in ms
     * @param longTunnelsOnly first-pass mode (zero-hop-avoiding pools): long tunnels only
     * @return whether the tunnel is a scan candidate
     * @since 0.9.71+
     */
    static boolean passesScanGates(TunnelInfo info, long now, boolean longTunnelsOnly) {
        if (info.getTunnelFailed()) {return false;}
        // A tunnel marked FAILING or FAILED via setTestFailing()/setTestFailed()
        // can have _failures == 0, so getTunnelFailed() alone does not exclude
        // it — ask the status itself.  Shares isUnusable() with the usable-count
        // helpers so scan eligibility and capacity counting cannot disagree.
        if (info.getTestStatus().isUnusable()) {return false;}
        if (info.getConsecutiveFailures() > TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES) {return false;}
        if (info.getExpiration() <= now) {return false;}
        if (longTunnelsOnly && info.getLength() <= 1) {return false;}
        return true;
    }

    /**
     * <p>Last-resort scan: accept any non-expired tunnel, even one over the
     * consecutive-failure cap.  Retained tunnels are kept deliberately and
     * are better than returning null (which causes "No tunnels available"
     * and lost build replies). Applies to ALL pools, even exploratory,
     * since a null return can disrupt exploration.
     *
     * @param now current time in ms, compared against each tunnel's expiration
     * @return a non-expired tunnel, or null
     */
    private TunnelInfo pickDegradedTunnel(long now) {
        for (int i = 0; i < _tunnels.size(); i++) {
            TunnelInfo info = _tunnels.get(i);
            if (info.getExpiration() > now) {
                if (_log.shouldWarn()) {
                    _log.warn(toString() + " -> Using degraded tunnel (" +
                              info.getConsecutiveFailures() + " failures) as last resort");
                }
                recordPooledActivity(info);
                return info;
            }
        }
        return null;
    }

    /**
     * <p>Why a pool could not supply a tunnel, as counts rather than prose.
     * <p>A bare "No tunnels available" cannot distinguish an empty pool from a
     * full one whose tunnels are all ineligible, and the two call for opposite
     * responses: the first is a build-supply problem, the second an eligibility
     * or backpressure problem. The two fallback buckets are reported because a
     * non-zero count there explains a null that the usable count alone would not.
     */
    static final class PoolState {
                        /** <p>All counts zero -- the pool really was empty. */
        static final PoolState EMPTY = new PoolState(0, 0, 0, 0);
        /**
         * <p>Tunnels counted in the pool, those passing the selection gates, those held
         * back for last-resort use, and those whose next peer is backlogged. All
         * four are counts, not flags: a bucket is zero or more.
         */
        final int pooled, usable, lastResort, backlogged;
        /**
         * <p>Records the four counts verbatim; the caller decides what each means.
         *
         * @param pooled tunnels in the pool at classification time
         * @param usable of those, the ones clearing the scan gates and not set aside
         * @param lastResort of those, the ones held back for last-resort use only
         * @param backlogged of those, the ones whose next peer is backlogged
         */
        PoolState(int pooled, int usable, int lastResort, int backlogged) {
            this.pooled = pooled;
            this.usable = usable;
            this.lastResort = lastResort;
            this.backlogged = backlogged;
        }
        @Override
        public String toString() {
            return "Pool: " + pooled + " * Usable: " + usable
                   + " * Last resort: " + lastResort + " * Backlogged: " + backlogged;
        }
    }

    /**
     * <p>Count the pool by selection outcome. Pure: no lock, no clock, no logging.
     * <p>A tunnel is counted as usable when it clears the same gates
     * {@link #passesScanGates} applies and is not set aside, so a pool reporting
     * {@code Usable: 0} against a non-zero pool count has tunnels it is refusing
     * to use -- which is the case worth investigating.
     *
     * @param tunnels the pool's tunnels, not necessarily locked
     * @param now current time in ms
     * @param backlogged tests whether a tunnel's next peer is backlogged
     * @return the classified counts
     * @since 0.9.71+
     */
    static PoolState classifyPoolState(List<TunnelInfo> tunnels, long now,
                                       Predicate<TunnelInfo> backlogged) {
        if (tunnels == null || tunnels.isEmpty()) {return PoolState.EMPTY;}
        int usable = 0, lastResort = 0, backed = 0;
        for (TunnelInfo info : tunnels) {
            if (info == null) {continue;}
            if (info instanceof PooledTunnelCreatorConfig
                && ((PooledTunnelCreatorConfig) info).isLastResort()) {
                lastResort++;
            } else if (passesScanGates(info, now, false)) {
                if (backlogged != null && backlogged.test(info)) {backed++;}
                else {usable++;}
            }
        }
        return new PoolState(tunnels.size(), usable, lastResort, backed);
    }

    /**
     * <p>Backlog predicate matching the one {@link #scanPoolForTunnel} applies.
     *
     * @return the predicate, or null for an inbound pool, whose tunnels have no
     *         next peer to be backlogged
     */
    private Predicate<TunnelInfo> backlogTest() {
        if (_settings.isInbound()) {return null;}
        return info -> info.getLength() > 1 && _context.commSystem().isBacklogged(info.getPeer(1));
    }

    /**
     * <p>Log the no-tunnels warning, distinguishing an unreachable destination
     * (no LeaseSet found) from a pool that holds nothing usable.
     *
     * @param state pool composition captured when the failure was detected
     */
    private void logNoTunnelsWarning(PoolState state) {
        String warning;
        if (!_settings.isExploratory()) {
            boolean destReachable = isDestinationReachable();
            if (!destReachable) {
                warning = toString() + " -> Destination not reachable (no LeaseSet found)";
            } else {
                warning = toString() + " -> No tunnels available\n* " + state;
            }
        } else {
            warning = toString() + " -> No tunnels available\n* " + state;
        }
        if (!warning.contains("Ping")) {
            if (_log.shouldWarn())
                _log.warn(warning);
        }
    }

    /**
     * <p>Record activity on a pooled tunnel (no-op for non-pooled).
     *
     * @param info the tunnel just used, only counted if it is a pooled one
     */
    private void recordPooledActivity(TunnelInfo info) {
        if (info instanceof PooledTunnelCreatorConfig) {
            ((PooledTunnelCreatorConfig) info).recordActivity();
        }
    }

    /**
     * <p>Suppress last-resort tunnel warning spam with rate limiting.
     * @return whether log last resort warning
     * @since 0.9.69+
     */
    private boolean shouldLogLastResortWarning() {
        long now = System.currentTimeMillis();
        if (now - _lastLastResortLogTime < 60L * 1000) {return false;}
        _lastLastResortLogTime = now;
        return true;
    }

    /**
     * <p>Return the tunnel from the pool that is XOR-closest to the target.
     * By using this instead of the random {@link #selectTunnel()},
     * we force some locality in OBEP-IBGW connections to minimize
     * those connections network-wide.
     * <p>
     * Does not check for backlogged next peer.
     * Does not return an expired tunnel.
     *
     * @param closestTo the hash to find the closest tunnel to
     * @return the tunnel closest to the target, or null on failure
     * @since 0.8.10
     */
    TunnelInfo selectTunnel(Hash closestTo) {
        boolean avoidZeroHop = !_settings.getAllowZeroHop();
        TunnelInfo rv = null;
        long now = _context.clock().now();
        long uptime = _context.router().getUptime();
        boolean shouldWarn = false;
        PoolState state = null;
        _tunnelsLock.lock();
        try {
            if (!_tunnels.isEmpty()) {
                rv = findClosestTunnel(closestTo, avoidZeroHop, now);
                // For non-exploratory pools: if nothing found, use any non-expired tunnel
                // even with high consecutive failures.
                if (rv == null && !_settings.isExploratory()) {
                    rv = pickAnyNonExpiredTunnel(now);
                }
            }
            if (rv == null && _log.shouldWarn() && uptime > getStartupTime(_context)) {
                shouldWarn = shouldLogNoTunnelsWarning();
                // Snapshot under the lock: the pool changes as we speak, so reading
                // these counts after unlocking would describe a pool we did not fail on.
                if (shouldWarn) {
                    state = classifyPoolState(_tunnels, now, backlogTest());
                }
            }
        } finally {_tunnelsLock.unlock();}
        if (rv != null) {
            _context.statManager().addRateData("tunnel.matchLease", closestTo.equals(rv.getFarEnd()) ? 1 : 0);
        } else if (shouldWarn) {
            logNoTunnelsWarning(state);
        }
        return rv;
    }

    /**
     * <p>Find the non-failed tunnel XOR-closest to the target, so OBEP-IBGW
     * connections keep some locality network-wide.  Tunnels over the max
     * consecutive-failure cap are skipped — test failures are often
     * reply-path problems, not tunnel quality.
     *
     * @param closestTo the hash the tunnel should be XOR-closest to
     * @param avoidZeroHop true to leave single-hop tunnels out of the running
     * @param now current time in ms, compared against each tunnel's expiration
     * @return the closest tunnel, or null
     */
    private TunnelInfo findClosestTunnel(Hash closestTo, boolean avoidZeroHop, long now) {
        TunnelInfo rv = null;
        TunnelInfoComparator comparator = new TunnelInfoComparator(closestTo, avoidZeroHop);
        for (TunnelInfo info : _tunnels) {
            // Skip completely failed tunnels
            if (info.getTunnelFailed()) {continue;}
            if (info.getConsecutiveFailures() > TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES) {continue;}
            if (info.getExpiration() > now) {
                if (rv == null || comparator.compare(info, rv) < 0) {rv = info;}
            }
        }
        return rv;
    }

    /**
     * <p>Pick any live tunnel from the pool, expired ones excluded.
     *
     * @param now current time in ms, compared against each tunnel's expiration
     * @return any non-expired tunnel, or null
     */
    private TunnelInfo pickAnyNonExpiredTunnel(long now) {
        for (TunnelInfo info : _tunnels) {
            if (info.getExpiration() > now) {return info;}
        }
        return null;
    }

    /**
     * <p>Tunnel by its gateway tunnel ID.
     * @param gatewayId for inbound, the GW rcv tunnel ID; for outbound, the GW send tunnel ID.
     * @return the tunnel with the matching gateway ID, or null if not found
     */
    public TunnelInfo getTunnel(TunnelId gatewayId) {
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (_settings.isInbound()) {
                    TunnelId recv = info.getReceiveTunnelId(0);
                    if (recv != null && recv.equals(gatewayId)) {return info;}
                } else {
                    TunnelId send = info.getSendTunnelId(0);
                    if (send != null && send.equals(gatewayId)) {return info;}
                }
            }
        } finally {_tunnelsLock.unlock();}
        return null;
    }

    /**
     * <p>List of tunnels currently in the pool.
     *
     * @return a copy of the list of TunnelInfo objects
     */
    public List<TunnelInfo> listTunnels() {
        _tunnelsLock.lock();
        try {return new ArrayList<>(_tunnels);} finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Do we really need more fallbacks?
     * Used to prevent a zillion of them.
     * Does not check config, only call if config allows zero hop.
     * @return true if more fallback tunnels are needed
     */
    boolean needFallback() {
        long exp = _context.clock().now() + 120L * 1000;
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (info.getLength() <= 1 && info.getExpiration() > exp) {return false;}
            }
        } finally {_tunnelsLock.unlock();}
        return true;
    }

    /**
     * <p>Whether any active tunnel in this pool is a zero-hop fallback while
     * the pool is configured for multi-hop. Such tunnels are bootstrap
     * placeholders: they provide no anonymity and must be replaced as fast
     * as possible, so the executor treats their presence as an emergency
     * that bypasses build budget caps.
     *
     * @return true if a length-1 tunnel exists in this pool
     * @since 0.9.71+
     */
    boolean hasZeroHopFallback() {
        if (_settings.isZeroHop()) {return false;}
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                if (_tunnels.get(i).getLength() <= 1) {return true;}
            }
        } finally {_tunnelsLock.unlock();}
        return false;
    }

    /**
     * <p>Count the zero-hop fallback tunnels in this pool.
     *
     * @return number of length-1 tunnels
     * @since 0.9.71+
     */
    int countZeroHopFallbacks() {
        _tunnelsLock.lock();
        try {
            int rv = 0;
            for (int i = 0; i < _tunnels.size(); i++) {
                if (_tunnels.get(i).getLength() <= 1) {rv++;}
            }
            return rv;
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Shorten the length when under extreme stress, else clear the override.
     * We only do this for exploratory tunnels, since we have to build a fallback
     * if we run out. It's much better to have a shorter tunnel than a fallback.
     *
     * @since 0.8.11
     */
    private void setLengthOverride() {
        int len = _settings.getLength();
        if (len > 1) {
            if (computeAndApplyLengthOverride(len)) {return;}
        }
        _settings.setLengthOverride(-1); // disable
    }

    /**
     * <p>Compute the ten-minute build success and shorten the override
     * length under stress, using the thresholds and rate stats for
     * this pool type.
     *
     * @param len the pool's configured tunnel length
     * @return true if an override was applied
     */
    private boolean computeAndApplyLengthOverride(int len) {
        if (_settings.isExploratory()) {
            return tryLengthOverride(len, 1,
                BUILD_TRIES_LENGTH_OVERRIDE_1, BUILD_TRIES_LENGTH_OVERRIDE_2,
                getRateStat(_expireStatSlot, "tunnel.buildExploratoryExpire"),
                getRateStat(_rejectStatSlot, "tunnel.buildExploratoryReject"),
                getRateStat(_successStatSlot, "tunnel.buildExploratorySuccess"));
        }
        return tryLengthOverride(len, 2,
            BUILD_TRIES_LENGTH_OVERRIDE_CLIENT_1, BUILD_TRIES_LENGTH_OVERRIDE_CLIENT_2,
            getRateStat(_expireStatSlot, "tunnel.buildClientExpire"),
            getRateStat(_rejectStatSlot, "tunnel.buildClientReject"),
            getRateStat(_successStatSlot, "tunnel.buildClientSuccess"));
    }

    /**
     * <p>Whether to shorten the length under extreme stress: enough build
     * tries in the last ten minutes, or the router just installed.
     *
     * @param len the pool's configured tunnel length
     * @param minLen the floor for the shortened length
     * @param th1 build tries needed in the window before the override is
     *            considered, and the 1-in-th1 success ratio that shortens the
     *            length by one hop
     * @param th2 the 1-in-th2 success ratio that shortens it by two hops
     * @param e expire rate stat for this pool type, or null
     * @param r reject rate stat for this pool type, or null
     * @param s success rate stat for this pool type, or null
     * @return true if the length override was applied
     */
    private boolean tryLengthOverride(int len, int minLen, int th1, int th2,
                                      RateStat e, RateStat r, RateStat s) {
        if (e != null && r != null && s != null) {
            Rate er = e.getRate(RateConstants.TEN_MINUTES);
            Rate rr = r.getRate(RateConstants.TEN_MINUTES);
            Rate sr = s.getRate(RateConstants.TEN_MINUTES);
            if (er != null && rr != null && sr != null) {
                RateAverages ra = RateAverages.getTemp();
                long ec = er.computeAverages(ra, false).getTotalEventCount();
                long rc = rr.computeAverages(ra, false).getTotalEventCount();
                long sc = sr.computeAverages(ra, false).getTotalEventCount();
                long tot = ec + rc + sc;
                if (tot >= th1 ||
                    _firstInstalled > _context.clock().now()) {
                    return applyLengthOverride(len, minLen, th1, th2, tot, sc);
                }
            }
        }
        return false;
    }

    /**
     * <p>Shorten the override length based on the ten-minute success rate.
     *
     * @param len the pool's configured tunnel length
     * @param minLen the floor for the shortened length
     * @param th1 the 1-in-th1 success ratio that shortens by one hop
     * @param th2 the 1-in-th2 success ratio that shortens by two hops
     * @param tot build tries in the window: expire plus reject plus success
     * @param sc successful builds out of tot
     * @return true if the override was applied
     */
    private boolean applyLengthOverride(int len, int minLen, int th1, int th2, long tot, long sc) {
        long succ = tot > 0 ? 1000 * sc / tot : 0;
        if (succ <=  1000 / th1) {
            if (len > 2 && succ <= 1000 / th2) {
                _settings.setLengthOverride(Math.max(minLen, len - 2));
            } else {
                _settings.setLengthOverride(Math.max(minLen, len - 1));
            }
            return true;
        }
        return false;
    }

    /**
     * <p>List of tunnelInfo instances of tunnels currently being built.
     * @return the list of tunnels currently being built
     */
    public List<PooledTunnelCreatorConfig> listPending() {synchronized (_inProgress) {return new ArrayList<>(_inProgress);}}

    /**
     * <p>Count tunnels that are usable for routing — not expired, not failed,
     * not marked FAILING.  Used by collapse detection and the EMERGENCY
     * balance check so zombie tunnels don't skew the comparison.
     * Does not exclude near-expiry tunnels; callers that care about lease
     * viability use their own windows.
     *
     * @return the number of usable tunnels
     * @since 0.9.69+
     */
    int getUsableTunnelCount() {
        long now = _context.clock().now();
        int count = 0;
        List<TunnelInfo> lost = null;
        int excluded = 0;
        int recovering = 0;
        List<TunnelInfo> considered = null;
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : _tunnels) {
                if (t.getExpiration() <= now) continue;
                if (!isUsableTunnel(t)) continue;
                // Denominator population: everything this walk could see. Collected
                // here only so the netdb read can happen after the lock is released.
                if (considered == null) {considered = new ArrayList<>(16);}
                considered.add(t);
                // Same zombie exclusion as getHealthyTunnelCount: without a session
                // to our next hop this tunnel cannot carry anything — unless the
                // session has only just been seen gone, which is a reconnect.
                if (isLocalHopUnreachable(t)) {
                    stampLostSession(t, now);
                    if (lost == null) {lost = new ArrayList<>(4);}
                    lost.add(t);
                    if (inLostSessionGrace(t.getLocalHopMissingSince(), now, LOST_SESSION_GRACE_MS)) {
                        recovering++;
                        count++;
                    } else {
                        excluded++;
                    }
                    continue;
                }
                clearLostSession(t);
                count++;
            }
        } finally {_tunnelsLock.unlock();}
        // Attributing the exclusions reads the netdb, so it is done outside the
        // pool lock: taking a netdb lock while holding this one is a lock-ordering
        // hazard, and the pool lock is held far more often than this is needed.
        countLocalHopTransports(considered);
        reportZombies(ZOMBIE_STAT_USABLE, count, lost, excluded, recovering);
        return count;
    }

    /**
     * <p>Usable tunnels that are not soft-degraded: same filters as
     * {@link #getUsableTunnelCount} plus a floor on
     * {@link TunnelInfo#getSoftFailures}.  Soft-degraded tunnels may
     * still pass tests while failing every data-phase send, so counting
     * them as healthy would hold the ensure gate at the long throttle
     * while the pool cannot carry traffic.
     * <p>Also excludes tunnels whose next hop is <b>backlogged</b>. A
     * backlogged peer is congested, not healthy: it can pass tests and still
     * time out every data-phase send, which is exactly the condition that
     * produced 128 consecutive "All tunnels are backlogged" events while the
     * pool reported itself full and the ensure gate therefore never built.
     *
     * @return the number of healthy (non soft-degraded, non backlogged) usable tunnels
     * @since 0.9.71+
     */
    int getHealthyTunnelCount() {
        long now = _context.clock().now();
        int count = 0;
        List<TunnelInfo> lost = null;
        int excluded = 0;
        int recovering = 0;
        List<TunnelInfo> considered = null;
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : _tunnels) {
                if (t.getExpiration() <= now) continue;
                if (!isUsableTunnel(t)) continue;
                if (t.getSoftFailures() >= SOFT_DEGRADED_FOR_ENSURE) continue;
                if (isBackloggedNextHop(t)) continue;
                // Denominator population for this walk: its own filters applied
                // first, so numerator and denominator describe the same set.
                // Collected here only so the netdb read happens after the lock.
                if (considered == null) {considered = new ArrayList<>(16);}
                considered.add(t);
                // No transport session to our next hop: the tunnel survives as a
                // zombie, so counting it here is what lets a pool report 8/8 healthy
                // while delivering nothing. A session seen gone for less than the
                // grace is a reconnect, and the tunnel still counts.
                if (isLocalHopUnreachable(t)) {
                    stampLostSession(t, now);
                    if (lost == null) {lost = new ArrayList<>(4);}
                    lost.add(t);
                    if (inLostSessionGrace(t.getLocalHopMissingSince(), now, LOST_SESSION_GRACE_MS)) {
                        recovering++;
                        count++;
                    } else {
                        excluded++;
                    }
                    continue;
                }
                clearLostSession(t);
                count++;
            }
        } finally {_tunnelsLock.unlock();}
        // This is the hot path - the pre-emergency and ensure gates read healthy
        // count far more often than usable - so excluding the transport attribution
        // here left the split blank on the very window that matters most.
        countLocalHopTransports(considered);
        reportZombies(ZOMBIE_STAT_HEALTHY, count, lost, excluded, recovering);
        return count;
    }

    /**
     * <p>Record how many tunnels the health counts left out for want of a local
     * transport session, alongside the count that survived the filter and the count
     * kept because the session has only just been seen gone.
     * <p>Without this the zombie exclusion is unobservable: the counts silently
     * changed what they report, and nothing in the log or the stats graph showed
     * how many tunnels the filter actually caught. A pool reporting 6 healthy of 8
     * because two are zombies is a very different situation from one reporting 6
     * healthy of 6, and only the excluded count tells them apart. The reconnecting
     * figure carries the other half of the distinction: it is the difference between
     * a pool losing hops and a pool re-establishing them, and it is the number the
     * grace window is sized against.
     * <p>Both figures are passed in rather than re-read from the sibling count,
     * because that count calls back into here: reading it here would recurse. The
     * two counts also filter differently (healthy additionally drops soft-degraded
     * and backlogged tunnels), so their totals are not derivable from each other.
     * <p>The stat is written on every pass, including zero, so the rate graph
     * shows the pool as healthy-or-zombie rather than simply going silent when
     * there are no zombies. The log line is rate-limited because these counts run
     * on the ensure loop, not once a second.
     *
     * @param stat which health count produced this pass, one of
     *             {@link #ZOMBIE_STAT_HEALTHY} or {@link #ZOMBIE_STAT_USABLE}
     * @param kept the number of tunnels this count is returning to its caller
     * @param lost every tunnel whose local transport session was seen gone, whether
     *             it was left out or kept through the grace, or null when there were
     *             none
     * @param excluded how many of those this count left out of its total
     * @param recovering how many it kept because the loss is inside
     *                   {@link #LOST_SESSION_GRACE_MS}
     * @since 0.9.71+ (the reconnecting split added in 0.9.72+)
     */
    private void reportZombies(String stat, int kept, List<TunnelInfo> lost, int excluded,
                               int recovering) {
        _context.statManager().addRateData(stat, excluded);
        if (recovering > 0) {
            _context.statManager().addRateData(ZOMBIE_STAT_RECOVERING, recovering);
        }
        if (lost == null) {return;}
        // Attribute every lost session to a transport and a cause. The warning below
        // is throttled to one per interval and names a single sample; the per-
        // exclusion rate stats carry the full picture.
        long walkTime = _context.clock().now();
        for (TunnelInfo t : lost) {
            Hash hop = localHop(t);
            // Attribution is a map lookup on the transport side, so it runs per
            // exclusion rather than being sampled: the split is only worth having
            // if it covers the exclusions rather than a fraction of them. It also
            // decides the repair below, which has to see every loss.
            SessionLoss cause = classifySessionLossCause(hop);
            // The counters are once per loss episode, not once per health walk - see
            // _zombieLossCredited. The warning below still reports each pass's
            // exclusions, because that figure is a snapshot of the pool.
            if (creditSessionLoss(hop, walkTime)) {
                countZombieTransport(t);
                countSessionLossCause(cause);
            }
            // The repair is deliberately outside that ledger. Its window is a whole
            // tunnel lifetime, while the hop has to be asked again inside the
            // lost-session drop bars - so the probe carries its own per-hop rate in
            // probeLostHop() and is not sampled down to one ask per tunnel lifetime.
            // A session this router closed itself is one it can ask back, and asking
            // costs one message against a replacement build.
            if (reconnectsLostHop(cause)) {probeLostHop(hop, walkTime);}
        }
        if (excluded == 0) {return;}
        long now = _context.clock().now();
        if (!_log.shouldInfo()) {return;}
        // The throttle is wall clock; the estimated reading above is what the tunnel ages
        // on this row are measured against - see logClockMs().
        long rowNow = logClockMs();
        if (!rowDue(_lastZombieRowMs, rowNow, ZOMBIE_LOG_INTERVAL_MS)) {return;}
        _lastZombieRowMs = rowNow;
        // The sample is one of the tunnels this count actually held out, so the hop,
        // the transport and the age on the last line describe the finding rather than
        // any tunnel that merely had a session go away.
        TunnelInfo sample = null;
        for (TunnelInfo t : lost) {
            if (!inLostSessionGrace(t.getLocalHopMissingSince(), now, LOST_SESSION_GRACE_MS)) {
                sample = t;
                break;
            }
        }
        if (sample == null) {sample = lost.get(0);}
        Hash sampleHop = localHop(sample);
        StringBuilder buf = new StringBuilder(toString());
        buf.append(' ').append(zombieCountLabel(stat)).append(" -> No session to the local hop ");
        // Nothing here removes a tunnel: the count stops reporting it, which is what
        // lets the pool decide to build a replacement. "Drops" claimed a removal that
        // never happened, and "excluded: 1 of 11" divided by a total that had already
        // dropped the failed, untested, soft-degraded and backlogged tunnels, so the
        // denominator was neither the pool nor the count.
        if (sampleHop != null) {
            buf.append('[').append(sampleHop.toBase64().substring(0, 6)).append(']');
        } else {
            buf.append("(not assigned)");
        }
        buf.append("\n* Transport: ").append(localHopTransportBucket(sample));
        buf.append(" * Tunnels held out: ").append(excluded)
           .append(" * Reconnecting: ").append(recovering)
           .append(" * Counted: ").append(kept);
        long missingSince = sample.getLocalHopMissingSince();
        if (missingSince > 0) {
            buf.append(" * Session gone: ").append(DataHelper.formatDuration(now - missingSince));
        }
        if (_log.shouldInfo())
            _log.info(buf.toString());
    }

    /**
     * <p>Which health count a zombie report came from, in the words a log reader can
     * grep.
     * <p>The two counts - {@link #getHealthyTunnelCount()} and
     * {@link #getUsableTunnelCount()} - filter differently and both report the same
     * exclusion, so a row that named neither was the same text for two different
     * findings, and the pair could not be told apart even though the stats behind them
     * are separate.
     *
     * @param stat one of {@link #ZOMBIE_STAT_HEALTHY} or {@link #ZOMBIE_STAT_USABLE}
     * @return "healthy count" or "usable count"; an unknown stat reads as "health
     *         count" rather than naming a filter it did not use
     * @since 0.9.72+
     */
    static String zombieCountLabel(String stat) {
        if (ZOMBIE_STAT_HEALTHY.equals(stat)) {
            return "healthy count";
        }
        if (ZOMBIE_STAT_USABLE.equals(stat)) {
            return "usable count";
        }
        return "health count";
    }

    /**
     * <p>Whether a lost session to this peer should be attributed to a transport and a
     * cause now, recording the credit when it should.
     * <p>One credit per peer per {@link #LOSS_CREDIT_COOLDOWN_MS}. The health counts
     * run on the ensure loop and each pass calls this twice, so crediting every walk
     * turned a per-session figure into a per-observation one. A peer with no hash -
     * a tunnel whose local hop was never assigned - is credited rather than skipped,
     * because dropping it would lose the attribution entirely.
     *
     * @param hop the zombie's local hop; may be null
     * @param now the current time in ms
     * @return true once per peer per cooldown
     * @since 0.9.72+
     */
    boolean creditSessionLoss(Hash hop, long now) {
        if (hop == null) {return true;}
        if (_zombieLossCredited.size() >= LOSS_CREDIT_MAX) {pruneZombieLosses(now);}
        Long previous = _zombieLossCredited.put(hop, now);
        return shouldCreditLoss(previous, now, LOSS_CREDIT_COOLDOWN_MS);
    }

    /**
     * <p>Pure decision: has this peer's last credit aged out?
     *
     * @param previousAt when this peer was last credited, null if never
     * @param now the current time in ms
     * @param cooldownMs how long one credit suppresses the next
     * @return true if this loss has not been credited inside the cooldown
     * @since 0.9.72+
     */
    static boolean shouldCreditLoss(Long previousAt, long now, long cooldownMs) {
        return previousAt == null || now - previousAt.longValue() >= cooldownMs;
    }

    /**
     * <p>Drops credits older than the cooldown - a peer whose entry that old can never
     * suppress anything again. If that still leaves the ledger full it is started
     * over rather than grown.
     *
     * @param now the current time in ms
     * @since 0.9.72+
     */
    private void pruneZombieLosses(long now) {
        long horizon = now - LOSS_CREDIT_COOLDOWN_MS;
        _zombieLossCredited.entrySet().removeIf(e -> e.getValue() < horizon);
        if (_zombieLossCredited.size() >= LOSS_CREDIT_MAX) {
            _zombieLossCredited.clear();
        }
    }

    /**
     * <p>The peer whose transport session this tunnel sends through, or null when there
     * is none. Direction-dependent, mirroring
     * {@code BuildRequestor.getBuildRequestPeer}.
     *
     * @param t the pool tunnel; may be null or zero-length
     * @return the local hop, or null
     * @since 0.9.71+
     */
    private Hash localHop(TunnelInfo t) {
        if (t == null || t.getLength() <= 1) {return null;}
        int idx = t.isInbound() ? 0 : 1;
        return idx < t.getLength() ? t.getPeer(idx) : null;
    }

    /**
     * <p>Attribute one zombie exclusion to this router or to the peer, and count it.
     *
     * <p>The transport records the idle closes it performs, so the question can be
     * answered from a fact rather than inferred reachability: a peer we closed an
     * idle session to is one this router declined to keep talking to. Everything
     * else - a peer that went away, a path that broke, a session closed for another
     * reason - is not attributable and stays UNKNOWN, which is the honest answer
     * when the evidence does not support one.
     *
     * @param hop the zombie's local hop; may be null
     * @return how the loss is attributed, so the caller can decide whether the
     *         session is one this router can put back
     * @since 0.9.71+ (the return value added in 0.9.72+)
     */
    private SessionLoss classifySessionLossCause(Hash hop) {
        if (hop == null) {return SessionLoss.UNKNOWN;}
        boolean established = _context.commSystem().isEstablished(hop);
        boolean failsafe = _context.commSystem().wasFailsafeClosed(hop, FAILSAFE_CLOSE_WINDOW_MS);
        return classifySessionLoss(true, established, failsafe);
    }

    /**
     * <p>Record one attributed session loss under its own cause counter.
     *
     * @param loss the attribution from {@link #classifySessionLossCause(Hash)}
     * @since 0.9.72+
     */
    private void countSessionLossCause(SessionLoss loss) {
        _context.statManager().addRateData(STAT_ZOMBIE_SESSION_LOSS + loss.name(), 1);
    }

    /**
     * <p>Pure decision: is this lost local-hop session one this router can repair, as
     * opposed to one it has to wait out?
     * <p>A session attributed to OURSIDE was closed by this router's own transport - it
     * idle-closed a peer that a live tunnel is still using. The peer is reachable and
     * would answer a handshake, so the tunnel is recoverable: what is missing is the
     * session, not the tunnel. A PEER_DEAD loss has no peer to ask, and an UNKNOWN one
     * has no evidence that asking would help, and for both the only honest action is
     * still the hysteresis window and a replacement build.
     * <p>Measured on a live router on 2026-12-22 over 35 minutes: 256 zombie tunnels
     * attributed to this router's own idle closes against 72 where the peer itself went
     * away, so the repairable case is the common one and it was being handled exactly
     * like the unrecoverable one.
     *
     * @param loss how the loss was attributed by
     *             {@link #classifySessionLoss(boolean, boolean, boolean)}
     * @return true to ask the transport to re-establish the session
     * @since 0.9.72+
     */
    static boolean reconnectsLostHop(SessionLoss loss) {
        return loss == SessionLoss.OURSIDE;
    }

    /**
     * <p>Pure decision: is this hop due for a reconnect probe?
     * <p>The probe is a message to the peer, so it needs a rate the same way any other
     * per-peer traffic does. One per hop per {@code cooldownMs} is enough to cover both
     * drop bars - an advertised tunnel is dropped at
     * {@link #ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS} and a spare at
     * {@link #LOST_SESSION_DROP_HYSTERESIS_MS} - so a hop that is still session-less
     * when its tunnel is dropped has been asked at least once, and a hop whose session
     * comes back is not asked again while it stays up.
     *
     * @param lastProbedAt when this hop was last probed, null if it never has been
     * @param now the current time in ms
     * @param cooldownMs how long one probe suppresses the next for the same hop
     * @return true to probe this hop now
     * @since 0.9.72+
     */
    static boolean shouldProbeLostHop(Long lastProbedAt, long now, long cooldownMs) {
        return lastProbedAt == null || now - lastProbedAt.longValue() >= cooldownMs;
    }

    /**
     * <p>Ask the transport to put back the session to a hop whose loss this router
     * caused, and count what happened.
     * <p>The pool has never had this option. A tunnel is a crypto path above the
     * transport, so an idle-closed session leaves the tunnel in the pool, counted,
     * unusable, and with no path back short of a replacement build - the pool's only
     * action used to be to exclude it from its health counts and wait for the
     * hysteresis window to expire. Sending the peer a lookup for its own RouterInfo
     * forces a full session handshake, which is the thing that went missing, and it
     * costs one message instead of a build.
     * <p>The probe is skipped while a session exists or is already being set up: the
     * health walk can observe the loss a moment before the transport finishes
     * re-establishing it, and a probe into that window would be a second handshake for
     * a session that is on its way back.
     *
     * @param hop the local hop whose session was lost, not null
     * @param now the walk's clock value, in ms
     * @return true if the probe was handed to a transport
     * @since 0.9.72+
     */
    private boolean probeLostHop(Hash hop, long now) {
        if (hop == null) {return false;}
        if (_lostHopProbes.size() >= LOST_HOP_PROBE_MAX) {pruneLostHopProbes(now);}
        Long last = _lostHopProbes.get(hop);
        if (!shouldProbeLostHop(last, now, LOST_HOP_PROBE_COOLDOWN_MS)) {return false;}
        CommSystemFacade comm = _context.commSystem();
        if (comm.isEstablished(hop) || comm.isConnecting(hop)) {return false;}
        // Record the ask before sending it: a probe that the transport rejects is still
        // an ask, and re-trying a peer that cannot be reached every walk would turn one
        // lost hop into a message per pass.
        _lostHopProbes.put(hop, now);
        boolean sent = TunnelPeerSelector.preConnectTo(_context, hop) ==
                       TunnelPeerSelector.PreConnectOutcome.SENT;
        _context.statManager().addRateData(STAT_LOST_SESSION_PROBED, sent ? 1 : 0);
        if (_log.shouldDebug()) {
            _log.debug(toString() + " -> Probed a lost local hop for reconnect" +
                       " * Local hop: [" + hop.toBase64().substring(0, 6) + "]" +
                       " * Sent: " + (sent ? "Yes" : "No"));
        }
        return sent;
    }

    /**
     * <p>Drops probe records older than the cooldown - an entry that old can never
     * suppress anything again - and starts the ledger over if that still leaves it at
     * its bound, so it cannot grow with every distinct hop the router loses a session to.
     *
     * @param now the current time in ms
     * @since 0.9.72+
     */
    private void pruneLostHopProbes(long now) {
        long horizon = now - LOST_HOP_PROBE_COOLDOWN_MS;
        _lostHopProbes.entrySet().removeIf(e -> e.getValue() < horizon);
        if (_lostHopProbes.size() >= LOST_HOP_PROBE_MAX) {
            _lostHopProbes.clear();
        }
    }

    /**
     * <p>How long one reconnect probe suppresses the next for the same hop. Two minutes
     * covers both lost-session drop bars, so a hop is asked at least once before any
     * tunnel riding it is dropped.
     *
     * @since 0.9.72+
     */
    static final long LOST_HOP_PROBE_COOLDOWN_MS = 2 * 60 * 1000L;

    /**
     * <p>Upper bound on hops remembered as recently probed, so the ledger cannot grow
     * without limit on a router that loses sessions to many distinct peers.
     *
     * @since 0.9.72+
     */
    static final int LOST_HOP_PROBE_MAX = 512;

    /**
     * <p>When each hop was last probed for a reconnect, keyed by the hop.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _lostHopProbes = new ConcurrentHashMap<>(64);

    /**
     * <p>How recently a transport must have closed an idle session for the loss to be
     * attributed to this router. Matches the memory the transport keeps.
     *
     * @since 0.9.71+
     */
    private static final long FAILSAFE_CLOSE_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * <p>Whether this tunnel's local path is unusable because we hold no transport
     * session to the peer we actually send through.
     * <p>A tunnel is a crypto path above the transport, and it resolves its hop
     * per message. So when a transport session dies the {@code TunnelInfo} and its
     * lease survive untouched: nothing marks the tunnel failed, and
     * {@link #getHealthyTunnelCount} -- which tests only expiration, test status,
     * soft failures and next-hop backlog -- keeps counting it. The result is a
     * zombie that occupies a pool slot and inflates every healthy/usable figure the
     * pool and its throttles are driven by, while carrying nothing.
     * <p>The peer index is direction-dependent, which is the trap here. Mirroring
     * {@code BuildRequestor.getBuildRequestPeer}: for an inbound tunnel
     * {@code getPeer(0)} is the peer we send to, but for outbound {@code getPeer(0)}
     * is the gateway we want to <em>reach</em> and {@code getPeer(1)} is our next
     * hop. Checking {@code getPeer(0)} unconditionally would query a session we
     * never had for every outbound tunnel and mark them all dead.
     * <p>Only the local hop can be checked. Hops beyond it are inside the network
     * and are reached <em>through</em> the tunnel, so we hold no session to them;
     * a failure there is indistinguishable from a far-end failure. That limit is
     * why this is a complement to the tester rather than a replacement for it.
     * <p>A tunnel is only excluded when its local session has been <em>lost</em>
     * since it was built, never merely absent. {@link TunnelInfo#hadLocalHopSession}
     * snapshots the state at {@link #addTunnel}, when the session must have existed
     * for the build to complete. Reading {@code isEstablished} on its own cannot
     * tell a genuine zombie from a session that is still coming up, and with the
     * observed exclusion rate near 20% of pool slots that distinction is the
     * difference between measuring real loss and measuring our own reconnects.
     *
     * @param t the pool tunnel; may be null or zero-length
     * @return true when the local path cannot carry anything
     * @since 0.9.71+
     */
    private boolean isLocalHopUnreachable(TunnelInfo t) {
        if (t == null) {return false;}
        // The peer index is direction-dependent: outbound getPeer(1) is our next hop,
        // inbound getPeer(0) is. A null peer means the slot was never assigned, which
        // the caller's own checks already treat as "not yet usable"; not our signal to
        // report.
        int idx = t.isInbound() ? 0 : 1;
        Hash nextHop = idx < t.getLength() ? t.getPeer(idx) : null;
        return localHopSessionGone(t.getLength(), t.hadLocalHopSession(), nextHop != null,
                                   nextHop != null && _context.commSystem().isEstablished(nextHop));
    }

    /**
     * <p>Pure form of the local-hop test, with the transport query already answered.
     * <p>Never excluded unless we are certain the session existed at build time and is
     * gone now: an unknown snapshot means we cannot attribute the loss, and wrongly
     * excluding a live tunnel is worse than missing a zombie. A one-hop tunnel has no
     * local hop of ours to lose, and an unassigned hop slot is not a lost session.
     *
     * @param length the tunnel's hop count
     * @param hadSession true when a session to the local hop was confirmed when the
     *                   tunnel was added
     * @param hopAssigned true when the next-hop slot holds a peer
     * @param established true when a transport session to that peer is up now
     * @return true when the tunnel's local path cannot carry anything
     * @since 0.9.72+
     */
    static boolean localHopSessionGone(int length, boolean hadSession, boolean hopAssigned,
                                       boolean established) {
        return length > 1 && hadSession && hopAssigned && !established;
    }

    /**
     * <p>Why a tunnel's local transport session was lost.
     *
     * @since 0.9.71+
     */
    enum SessionLoss {
        /** <p>The peer would still answer: this router closed the session. */
        OURSIDE,
        /** <p>The peer would not answer: the peer or the path to it is gone. */
        PEER_DEAD,
        /** <p>Not enough is known to attribute the loss. */
        UNKNOWN
    }

    /**
     * <p>Attribute a lost local transport session to our side or the peer's.
     *
     * <p>A zombie proves only that a session which existed at build time is gone
     * now. It does not say why, and the two causes point at completely different
     * fixes: our side closing idle sessions is a policy question, while a dead
     * peer is not. This separates them without the transport needing to know
     * anything about tunnels - the pool asks whether the peer would still answer
     * an establishment.
     *
     * <p>Returns UNKNOWN whenever the inputs cannot support a conclusion, because
     * attributing a loss wrongly sends the next investigation in the wrong
     * direction, which is worse than not classifying it.
     *
     * @param hadSessionAtBuild true when a session to the local hop existed when
     *                          the tunnel was built
     * @param establishedNow true when a session to that hop exists now
     * @param peerReachable true when the peer would still answer an establishment
     * @return the attribution, or UNKNOWN when it cannot be determined
     * @since 0.9.71+
     */
    static SessionLoss classifySessionLoss(boolean hadSessionAtBuild, boolean establishedNow,
                                           boolean peerReachable) {
        // A session we never observed existed cannot be attributed to either side.
        if (!hadSessionAtBuild) {return SessionLoss.UNKNOWN;}
        // The session is back: a re-connect, not a loss worth attributing.
        if (establishedNow) {return SessionLoss.UNKNOWN;}
        if (!peerReachable) {return SessionLoss.PEER_DEAD;}
        return SessionLoss.OURSIDE;
    }

    /**
     * <p>How long a local transport session must stay missing before the tunnel is
     * dropped rather than merely excluded from the health counts.
     * <p>The session can come back on its own, and rebuilding a tunnel that its
     * peer was about to re-establish anyway is pure churn. Waiting this long
     * costs a slot that is not carrying traffic either way, and is recovered the
     * moment the build lands.
     *
     * @since 0.9.71+
     */
    static final long LOST_SESSION_DROP_HYSTERESIS_MS = 120_000L;

    /**
     * <p>How long a local transport session must stay missing before a tunnel the
     * published LeaseSet names is dropped, shorter than the bar for a spare
     * tunnel.
     * <p>An advertised tunnel is a route the rest of the network is being told to
     * use, and from the moment its local hop's session dies it cannot carry an
     * inbound handshake. Holding it costs more than a spare: the pool counts it
     * against its target, so no replacement is requested, while the dead lease
     * stays published. Measured over 44 minutes on a live router, 21 passes found
     * a published lease riding a dead session and re-published the set, and the
     * same set of tunnels kept the pool at target for the full 120s.
     * <p>45s is a third of the spare-tunnel bar and well above the 15s
     * {@link #LOST_SESSION_GRACE_MS} the mint uses to call a lease dead, so the
     * two windows agree on when a lost session is real.
     *
     * @since 0.9.72+
     */
    static final long ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS = 45_000L;

    /**
     * <p>Whether a tunnel whose local session is gone should be dropped from the pool.
     *
     * <p>Excluding a zombie from the health counts is not enough: it stays in the
     * pool, occupying a slot that carries nothing, until the normal pruning walk
     * happens to remove it. Only tunnels never stamped with a first-seen-session
     * timestamp are kept, since there is no evidence of how long the session has
     * been missing and dropping them would be a guess.
     *
     * @param firstMissingAt when the session was first seen gone, in ms, or 0 if
     *                       never recorded
     * @param now current time in ms
     * @param hysteresis how long the session must stay missing before the drop
     * @return true when the tunnel should be removed
     * @since 0.9.71+
     */
    static boolean shouldDropForLostSession(long firstMissingAt, long now, long hysteresis) {
        if (firstMissingAt <= 0) {return false;}
        if (hysteresis <= 0) {return false;}
        return now >= firstMissingAt + hysteresis;
    }

    /**
     * <p>Whether a tunnel whose local session is gone still counts as healthy.
     *
     * <p>Pure and static so the boundary is testable without a pool. The stamp is
     * taken before this is asked, so a first sighting arrives as "missing since now"
     * and is inside the grace; the tunnel is only left out of the counts once the
     * session has been gone for the full window. A grace of 0 turns the tolerance off
     * and restores the old behaviour of excluding on the first pass that sees the gap.
     *
     * @param firstMissingAt when the session was first seen gone, in ms; 0 or
     *                       negative means this pass took the first stamp
     * @param now current time in ms
     * @param grace how long a missing session is tolerated, ms; 0 or less disables it
     * @return true while the tunnel still counts toward the pool's health
     * @since 0.9.72+
     */
    static boolean inLostSessionGrace(long firstMissingAt, long now, long grace) {
        if (grace <= 0) {return false;}
        if (firstMissingAt <= 0) {return true;}
        return now < firstMissingAt + grace;
    }

    /**
     * <p>Whether this tunnel cannot carry a LeaseSet lease, because its local
     * transport session has been gone longer than the health grace.
     * <p>A lease is an advertisement that a peer may send us bytes through, and
     * for an inbound tunnel the local hop is the peer that carries them: with no
     * session the peer's sends land nowhere, and the destination reads as alive
     * while answering nothing. The pool already excludes the same tunnel from its
     * health counts, so the LeaseSet and the counts agree about what is dead.
     * <p>This reads the stamp the health counts write rather than asking the
     * transport again, so the two cannot disagree about one tunnel, and it shares
     * their grace: a session that flapped for a few seconds costs nothing.
     *
     * @param tunnel the tunnel the LeaseSet would advertise
     * @param now current time in ms, from the router's clock
     * @param grace how long a missing session is tolerated, the window the health
     *              counts use, {@link #LOST_SESSION_GRACE_MS}
     * @return true when the tunnel holds a lease nothing can arrive through
     * @since 0.9.72+
     */
    static boolean leaseSessionLost(TunnelInfo tunnel, long now, long grace) {
        long missing = tunnel.getLocalHopMissingSince();
        return missing > 0 && !inLostSessionGrace(missing, now, grace);
    }

    /**
     * <p>The value to record for a tunnel whose local transport session has just been
     * observed missing. Pure decision helper for unit tests.
     *
     * <p>The existing timestamp survives every later pass. Resetting it would restart
     * the hysteresis clock each time a tunnel was looked at, so a session that never
     * came back would never accumulate enough duration to be dropped — the opposite
     * of what the drop exists to do.
     *
     * @param currentMissingAt the timestamp already recorded, or 0 when this is the
     *                         first pass to notice
     * @param now current time in ms
     * @return the timestamp to store
     * @since 0.9.71+
     */
    static long stampLostSession(long currentMissingAt, long now) {
        return currentMissingAt > 0 ? currentMissingAt : now;
    }

    /**
     * <p>Record that this tunnel's local transport session was seen missing, keeping
     * the first observation as the start of the duration.
     *
     * @param t the tunnel; must not be null
     * @param now current time in ms
     * @since 0.9.71+
     */
    private void stampLostSession(TunnelInfo t, long now) {
        t.setLocalHopMissingSince(stampLostSession(t.getLocalHopMissingSince(), now));
    }

    /**
     * <p>Clear the missing-session timestamp when the session is back, so a tunnel
     * that reconnects does not carry a duration towards its next loss.
     *
     * @param t the tunnel; must not be null
     * @since 0.9.71+
     */
    private void clearLostSession(TunnelInfo t) {
        if (t.getLocalHopMissingSince() != 0) {
            t.setLocalHopMissingSince(0);
        }
    }

    /**
     * <p>Remove tunnels whose local transport session has been gone long enough that
     * keeping them costs more than rebuilding.
     *
     * <p>A zombie occupies a slot that every health count has to exclude on its way
     * past, and it stays in the pool until the ordinary non-good prune removes it.
     * Dropping it after the hysteresis frees the slot for a build that can actually
     * carry traffic.
     *
     * <p>Two protections keep this from being aggressive, because a session loss is
     * often transient: the tunnel must have been without its session for the full
     * hysteresis, and it must be prunable — either by the same
     * {@link #isPrunableNonGood} test the ordinary prune applies, or by
     * {@link #canDropLostSessionTunnel(int, int)} below.
     *
     * <p>The non-good test alone never fired on a live router: over 219 minutes it
     * dropped 0 tunnels while the health counts excluded a lost session 236 times,
     * because a tunnel whose session died keeps the test status it earned while the
     * session was up — GOOD or UNTESTED — and {@link #isPrunableNonGood} protects
     * exactly those. The second path is what makes the exclusion actionable: the
     * pool stops holding a slot for a tunnel that cannot carry anything, and
     * {@link #addTunnel} stops counting it against the target so a replacement
     * builds.
     * <p>The floor of the second path is itself voided when the published LeaseSet
     * has no deliverable lease left — see
     * {@link #leaseSetUndeliverable(int, int)}. Without that, a pool in a full
     * transport outage keeps every dead tunnel until its own expiry, advertising a
     * reply path that cannot deliver the whole time, and the dead-lease republish
     * cannot help because it rebuilds the set from the same dead tunnels.
     * <p>Two drop bars, not one: a tunnel the published LeaseSet names is held for
     * {@link #ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS}, a spare tunnel for
     * {@link #LOST_SESSION_DROP_HYSTERESIS_MS}. One bar meant a pool kept a slot
     * open for a route the network was still being told to use, and counted it
     * against the target so no replacement built.
     *
     * @return the number of tunnels dropped
     * @since 0.9.71+
     */
    int dropLostSessionTunnels() {
        long now = _context.clock().now();
        List<TunnelInfo> toDrop = null;
        // One age per drop bar, not one age for the batch: an advertised tunnel is
        // dropped at ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS and a spare at
        // LOST_SESSION_DROP_HYSTERESIS_MS, and a single "Gone for" printed the oldest
        // of both. Measured over 113 rows on a live router that read as
        // "min 45s p50 120s max 142s" and could not be interpreted at all - it was
        // neither the advertised bar nor the spare bar, it was whichever tunnel in
        // that batch happened to have lost its session first.
        long advertisedOldest = 0;
        long spareOldest = 0;
        int advertisedDropped = 0;
        // Read once, outside the loop: the tally decides both the drop bar and
        // the reason printed with it, and both halves have to agree.
        LeaseSet published = _cachedLeaseSet;
        int advertised = published != null ? published.getLeaseCount() : 0;
        boolean undeliverable = false;
        _tunnelsLock.lock();
        try {
            int live = liveSessionTunnelCount(now);
            int wanted = Math.min(_settings.getQuantity(), LeaseSet.MAX_LEASES);
            int deadAdvertised = advertised > 0 ? advertisedDeadLeases(published, now) : 0;
            undeliverable = leaseSetUndeliverable(advertised, deadAdvertised);
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo t = _tunnels.get(i);
                long missingSince = t.getLocalHopMissingSince();
                if (missingSince <= 0) {continue;}
                // A tunnel the published LeaseSet names is a route the network is
                // using, so it is replaced on the shorter bar - see
                // ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS.
                boolean isAdvertised = isAdvertisedLease(t, published);
                long hysteresis = isAdvertised ? ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS
                                               : LOST_SESSION_DROP_HYSTERESIS_MS;
                if (!shouldDropForLostSession(missingSince, now, hysteresis)) {continue;}
                if (!isPrunableNonGood(t, isServerPool()) &&
                    !canDropLostSessionTunnel(live, wanted) &&
                    !undeliverable) {continue;}
                if (toDrop == null) {toDrop = new ArrayList<>(2);}
                toDrop.add(t);
                if (isAdvertised) {
                    advertisedDropped++;
                    if (advertisedOldest == 0 || missingSince < advertisedOldest) {
                        advertisedOldest = missingSince;
                    }
                } else if (spareOldest == 0 || missingSince < spareOldest) {
                    spareOldest = missingSince;
                }
            }
        } finally {_tunnelsLock.unlock();}
        if (toDrop == null) {return 0;}
        int dropped = 0;
        for (TunnelInfo t : toDrop) {
            removeTunnel(t);
            dropped++;
        }
        if (dropped > 0 && _log.shouldInfo()) {
            _log.info(toString() + " -> " +
                      lostSessionDropLine(dropped, advertisedDropped,
                                          advertisedOldest > 0 ? now - advertisedOldest : -1,
                                          spareOldest > 0 ? now - spareOldest : -1,
                                          undeliverable, advertised));
        }
        _context.statManager().addRateData(STAT_LOST_SESSION_DROPPED, dropped);
        return dropped;
    }

    /**
     * <p>The row reporting tunnels dropped for a lost session to their local hop.
     * <p>Each drop bar gets its own count and its own age. One shared "Gone for"
     * printed the oldest tunnel in the batch, which mixed the two bars: over 113 rows
     * on a live router it read as "min 45s p50 120s max 142s", a range that is neither
     * {@link #ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS} nor
     * {@link #LOST_SESSION_DROP_HYSTERESIS_MS}, so the row could not be used to tell
     * whether a pool was holding advertised leases too long or spares.
     * <p>Segments wrap onto a {@code \n* } line when the first would run past the
     * house limit.
     *
     * @param dropped total tunnels removed this pass, at least one
     * @param advertisedDropped how many of them the published LeaseSet named
     * @param advertisedGoneMs how long the oldest advertised tunnel in the batch
     *                         had been without a session, or -1 when none was dropped
     * @param spareGoneMs the same for the spare tunnels the LeaseSet does not name
     * @param undeliverable true when the published LeaseSet had no live lease left
     * @param advertisedLeases the leases the published LeaseSet named
     * @return the message that follows the pool's own name, never null
     * @since 0.9.72+
     */
    static String lostSessionDropLine(int dropped, int advertisedDropped, long advertisedGoneMs,
                                      long spareGoneMs, boolean undeliverable,
                                      int advertisedLeases) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("Dropping tunnels with no session to local hop")
          .append(" * Tunnels: ").append(dropped);
        List<String> segments = new ArrayList<String>(5);
        int spareDropped = dropped - advertisedDropped;
        if (advertisedDropped > 0) {segments.add("Advertised tunnels: " + advertisedDropped);}
        if (spareDropped > 0) {segments.add("Spare tunnels: " + spareDropped);}
        if (advertisedGoneMs >= 0) {
            segments.add("Advertised gone for: " + DataHelper.formatDuration(advertisedGoneMs));
        }
        if (spareGoneMs >= 0) {
            segments.add("Spare gone for: " + DataHelper.formatDuration(spareGoneMs));
        }
        if (undeliverable) {segments.add("Live leases: 0 of " + advertisedLeases);}
        // Length of the line being built, not of the whole entry, so a wrapped entry
        // packs its remaining segments onto the continuation line.
        int lineLen = sb.length();
        for (String seg : segments) {
            if (lineLen + 3 + seg.length() <= 100) {
                sb.append(" * ").append(seg);
                lineLen += 3 + seg.length();
            } else {
                sb.append("\n* ").append(seg);
                lineLen = 3 + seg.length();
            }
        }
        return sb.toString();
    }

    /**
     * <p>Tunnels in this pool that could still carry traffic right now: not expired,
     * not failed, not ruled unusable by a test, and with a transport session to
     * their local hop. The floor {@link #canDropLostSessionTunnel(int, int)} is
     * measured against this, so a tunnel already excluded from the health counts
     * for a lost session is not counted as cover for dropping another.
     * <p>Called with {@link #_tunnelsLock} held.
     *
     * @param now current time in ms
     * @return how many tunnels still have a session
     */
    private int liveSessionTunnelCount(long now) {
        int count = 0;
        for (TunnelInfo t : _tunnels) {
            if (t.getExpiration() <= now) {continue;}
            if (!isUsableTunnel(t)) {continue;}
            if (t.getLocalHopMissingSince() > 0) {continue;}
            count++;
        }
        return count;
    }

    /**
     * <p>Whether a tunnel whose session is gone may be dropped from the pool even
     * though its test status would otherwise protect it.
     * <p>The bar is the one the lease hold-back uses —
     * {@link #usableLeaseMinimum(int)} of the LeaseSet target — so the two
     * mechanisms agree on when a lost session stops mattering: once the live
     * tunnels alone carry a reachable LeaseSet, the dead one is advertised no
     * more, and removing it costs the network nothing it was still getting.
     * Below that floor the pool is in a transport outage rather than losing one
     * tunnel, rebuilding into it would only fail again, and the tunnels' own
     * expiry clears them — unless the published LeaseSet cannot deliver anything
     * at all, which {@link #leaseSetUndeliverable(int, int)} detects and
     * {@link #dropLostSessionTunnels()} treats as voiding this floor.
     *
     * @param liveTunnels tunnels that still have a session to their local hop
     * @param wantedLeases the LeaseSet target, the pool's configured quantity
     * @return true if a lost-session tunnel may be dropped regardless of its test
     *         status
     * @since 0.9.72+
     */
    static boolean canDropLostSessionTunnel(int liveTunnels, int wantedLeases) {
        return liveTunnels >= usableLeaseMinimum(wantedLeases);
    }

    /**
     * <p>Whether the live-session floor of {@link #canDropLostSessionTunnel(int, int)}
     * protects nothing, because the LeaseSet this pool advertises cannot deliver
     * anything either.
     * <p>The floor assumes the published LeaseSet still holds a live lease: with
     * too few live tunnels to carry a reachable set, dropping a lost-session
     * tunnel would leave the destination advertising less than it already has, and
     * rebuilding into a dead transport only fails again. That assumption fails in
     * a full outage of the pool's transport, where every advertised lease rides a
     * tunnel with no session. The destination is then already unreachable inbound
     * whatever the pool keeps, and the tunnels left behind do nothing but tell the
     * network to send into a dead tunnel — while the same destination's outbound
     * direction keeps working, so nothing else in the router notices.
     * <p>Measured on a live router: one client destination published a one-lease
     * LeaseSet whose single lease had no session to its local hop. Four
     * republishes in nine minutes changed nothing, because each rebuilt the set
     * from the same dead tunnel, and for eight minutes every connection into that
     * destination failed with the SYN reaching the peer and the reply never
     * coming back — the destination's server tunnel accepted 34 of our
     * connections and every SYN-ACK it sent went into that one dead lease, so
     * our client established none of them, and the retry loop rotated the
     * <em>outbound</em> tunnel 95 times against a failure in the reply leg.
     * Dropping the dead tunnels frees the slots for builds that complete in a
     * few hundred ms; holding them cost the tunnels' own expiry, up to ten
     * minutes.
     *
     * @param advertisedLeases leases in the LeaseSet this pool last published
     * @param deadAdvertisedLeases of those, the leases whose tunnels have no
     *                             session to their local hop
     * @return true when the pool advertises something and none of it can deliver
     * @since 0.9.72+
     */
    static boolean leaseSetUndeliverable(int advertisedLeases, int deadAdvertisedLeases) {
        return advertisedLeases > 0 && deadAdvertisedLeases >= advertisedLeases;
    }

    /**
     * <p>Minimum interval between LeaseSet republishes triggered by a dead local
     * hop session. The trigger fires on the ensure loop, which runs every few
     * seconds, while a session outage lasts minutes — without a gap of its own
     * the pool would publish a new LeaseSet on every pass until the tunnel was
     * replaced, and every publish is a NetDB publish plus a flood.
     *
     * @since 0.9.72+
     */
    static final long DEAD_LEASE_REPUBLISH_GAP_MS = 60 * 1000L;

    /** <p>Wall-clock guard for the dead-lease republish; see {@link #DEAD_LEASE_REPUBLISH_GAP_MS}. */
    private long _nextDeadLeaseRepublish;

    /**
     * <p>Minimum interval between the rows that report a republish with nothing to
     * swap in. The republish itself still runs on its own gap - a LeaseSet has to keep
     * being flooded to stay findable - but the row says the same thing every minute
     * while the pool waits for a replacement build, and six pools doing that is 26
     * rows in 22 minutes for one condition.
     *
     * @since 0.9.72+
     */
    static final long DEAD_LEASE_NOTHING_LOG_GAP_MS = 10 * 60 * 1000L;

    /** <p>Wall-clock guard for the nothing-to-swap-in row; see {@link #DEAD_LEASE_NOTHING_LOG_GAP_MS}. */
    private long _nextDeadLeaseNothingLog;

    /**
     * <p>When this pool last published a LeaseSet that lapses inside its own rebuild
     * window with nothing being built behind it, 0 when the published set outlasts
     * that window or a replacement is under way.
     * <p>The span between the two states is what {@link #STAT_LEASESET_RECOVERY_MS}
     * records: how long the network was told to use routes the pool could not
     * replace in time. Claimed with a compare-and-set so the first short publish
     * owns the clock, and cleared by the first publish that outlives the window or
     * finds a replacement building.
     *
     * @since 0.9.72+
     */
    private final AtomicLong _shortLeaseSince = new AtomicLong();

    /**
     * <p>The lifetime a published LeaseSet advertises: the earliest of its lease end
     * dates minus now.
     * <p>A peer holds one lease out of the set and sends to it, so the set is only
     * as reachable as its shortest lease - that date, not the set's average or its
     * longest lease, is what the publication cycle is driven off.
     *
     * @param published the set about to be published, may be null
     * @param now current time in ms
     * @return ms of advertised life, -1 when the set carries no usable lease date
     * @since 0.9.72+
     */
    static long advertisedLifetimeMs(LeaseSet published, long now) {
        if (published == null || published.getLeaseCount() <= 0) {return -1;}
        long earliest = published.getEarliestLeaseDate();
        // An unset lease date is 0, and 0 - now is a large negative: not a
        // lifetime, and recording it would read as a set that died long ago.
        return earliest > 0 ? earliest - now : -1;
    }

    /**
     * <p>What a publish owes {@link #STAT_LEASESET_RECOVERY_MS}, or -1 when it owes
     * nothing.
     * <p>Pure and static so the boundary is testable without a pool: the recovery
     * is only owed when the pool was short and this publish ends the state.
     *
     * @param shortSince when the pool became short, 0 when it was not
     * @param lifetimeMs the advertised lifetime of this publish, -1 for none
     * @param windowMs the rebuild window in effect, from
     *                 {@link #computePreBuildWindowMs(double)}
     * @param inProgressBuilds how many tunnels this pool is building right now
     * @param now current time in ms
     * @return ms the pool spent advertising a short set, -1 for no sample
     * @since 0.9.72+
     */
    static long leaseRecoveryMs(long shortSince, long lifetimeMs, long windowMs,
                                int inProgressBuilds, long now) {
        return shortSince > 0 && lifetimeMs >= 0 &&
               !publishedSetNeedsRebuild(publishedSetLapsesInsideRebuildWindow(now + lifetimeMs,
                                                                              now, windowMs),
                                         inProgressBuilds)
               ? now - shortSince : -1L;
    }

    /**
     * <p>Record what a publish advertises and how long the pool stayed short.
     * <p>Called on every publish, the one path every LeaseSet reaches, so the
     * counters describe what the network was told rather than what a mint pass
     * happened to assemble.
     *
     * @param ls the LeaseSet being published
     * @param now current time in ms
     */
    private void recordAdvertisedLifetime(LeaseSet ls, long now) {
        long lifetime = advertisedLifetimeMs(ls, now);
        if (lifetime < 0) {return;}
        long window = computePreBuildWindowMs(getBuildTimeoutRate());
        _context.statManager().addRateData(STAT_LEASESET_ADVERTISED_MS, lifetime);
        // Both halves are counted, because the ratio between them is the only way
        // to read the first: a pool whose short publishes all have replacements
        // building is healing, and one whose do not is advertising routes that die.
        boolean insideLeadTime = publishedSetLapsesInsideRebuildWindow(now + lifetime, now, window);
        if (insideLeadTime) {
            _context.statManager().addRateData(STAT_LEASESET_LEAD_SHORT, 1);
        }
        int building = getInProgressCount();
        long recovery = leaseRecoveryMs(_shortLeaseSince.get(), lifetime, window, building, now);
        if (recovery >= 0) {
            _context.statManager().addRateData(STAT_LEASESET_RECOVERY_MS, recovery);
        }
        if (publishedSetNeedsRebuild(insideLeadTime, building)) {
            _context.statManager().addRateData(STAT_LEASESET_LAPSE, 1);
            _shortLeaseSince.compareAndSet(0, now);
        } else {
            _shortLeaseSince.set(0);
        }
    }

    /**
     * <p>Republish the LeaseSet when a lease it advertises rides a tunnel with no
     * transport session to its local hop.
     * <p>An advertised lease is an instruction to the rest of the network: send
     * bytes to this gateway and tunnel id. When that hop's session dies, the
     * bytes stop arriving and nothing on our side notices — the peer's stream
     * simply goes quiet while the destination still looks reachable, because the
     * LeaseSet that named the dead lease is still the one everyone is holding.
     * The pool already stopped counting that tunnel as usable and started a
     * replacement, so the fix is to say so out loud: rebuild the set, which
     * withholds the dead lease while enough live ones remain
     * ({@link #collectLeaseTunnels}), and publish it.
     * <p>Measured on a live router over a 172-minute window: one client pool
     * advertised a lease with no session to its local hop for 59 of those
     * minutes, across 22 separate episodes, and the session behind its IRC
     * connection went silent for 39 gaps of a minute or more (longest 20m) while
     * its outbound direction kept working. Without this trigger the correction
     * waits for the tunnel's own expiry — up to ten minutes of silence.
     * <p>Server pools only: an exploratory or outbound pool advertises nothing.
     *
     * @param now current time in ms, from the router's clock
     * @since 0.9.72+
     */
    private void republishForDeadLeases(long now) {
        if (!isServerPool() || !_alive) {
            return;
        }
        LeaseSet published = _cachedLeaseSet;
        if (published == null) {
            return;
        }
        int dead = advertisedDeadLeases(published, now);
        int live = advertisedLiveLeases(published, now);
        // Reported on every check, not only on the ones that found a fault. What a
        // visitor to a hosted site meets is the advertised set, and the only number
        // ever published about it was the zombie count below - which stays silent
        // while every advertised lease is dead, so its average was taken over the
        // good checks and read 1.0 on a pool advertising nothing usable.
        _context.statManager().addRateData(STAT_LEASESET_LIVE_LEASES, live);
        if (dead == 0 || now < _nextDeadLeaseRepublish) {
            return;
        }
        _nextDeadLeaseRepublish = now + DEAD_LEASE_REPUBLISH_GAP_MS;
        _context.statManager().addRateData(STAT_LEASESET_ZOMBIE_LEASE, dead);
        // Two different states reach here and they need different rows. With a live
        // tunnel in the pool the republish is a correction: collectLeaseTunnels()
        // withholds the dead lease and the published set changes. With none, the same
        // dead leases go back into the set - withholdDeadLease() will not empty a set -
        // and the publish is a lifetime refresh that keeps the destination findable
        // until a replacement build lands. On a measured router 26 rows over 22
        // minutes across 6 pools read as 26 corrections; the pools were short of
        // tunnels, not short of publishing.
        if (_log.shouldInfo()) {
            if (republishHasReplacement(live)) {
                _log.info(deadLeaseRepublishLine(toString(), dead, published.getLeaseCount()));
            } else if (now >= _nextDeadLeaseNothingLog) {
                _nextDeadLeaseNothingLog = now + DEAD_LEASE_NOTHING_LOG_GAP_MS;
                _log.info(deadLeaseNothingRow(toString(), dead, published.getLeaseCount()));
            }
        }
        refreshLeaseSet(true);
    }

    /**
     * <p>The row reporting a republish triggered by advertised leases with no session
     * to their local hop.
     * <p>The denominator is the point. The row carried only the dead count, so
     * {@code Leases: 1} could not be read as either of the two states it fires on:
     * one dead lease among eight advertised, which the republish corrects by
     * withholding it, and one dead lease among one, which it cannot. Measured on a
     * live router on 2026-12-22, 18 of these rows fired in 14 minutes across the
     * pools hosting our own destinations, and the count alone never said whether the
     * pool had a live tunnel to publish instead - which is the question the row
     * exists to answer.
     *
     * @param pool the pool's own label, the subject of the row
     * @param dead advertised leases whose tunnel has no session to its local hop
     * @param advertised leases the published LeaseSet carries, at least one
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String deadLeaseRepublishLine(String pool, int dead, int advertised) {
        return Log.packRow(pool + " -> Republishing the LeaseSet, a lease has no session",
                           Collections.singletonList("Dead leases: " + dead + " of " + advertised));
    }

    /**
     * <p>The row for the other state the same check fires on: no advertised lease has
     * a session at all, so the republish cannot correct anything and only refreshes
     * lifetimes to keep the destination findable until a replacement build lands.
     * <p>It is throttled per pool because a pool short of tunnels republishes on every
     * cycle - 26 rows over 22 minutes across 6 pools on a measured router.
     *
     * @param pool the pool's own label, the subject of the row
     * @param dead advertised leases whose tunnel has no session to its local hop
     * @param advertised leases the published LeaseSet carries, at least one
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String deadLeaseNothingRow(String pool, int dead, int advertised) {
        List<String> segs = new ArrayList<>(2);
        segs.add("No advertised lease has a session");
        segs.add("Dead leases: " + dead + " of " + advertised);
        return Log.packRow(pool + " -> Republishing the LeaseSet to keep it flooded", segs);
    }

    /**
     * <p>Count the leases of a published LeaseSet whose tunnels have no transport
     * session to their local hop right now.
     * <p>Matched by gateway and receive tunnel id, the same identity a lease
     * carries, so a lease is only called dead while the tunnel it names is
     * still in the pool — a lease whose tunnel is already gone is being handled
     * by the removal path, not here.
     * <p>Package-visible, along with the pool's own tunnel list, so the count
     * that triggers a republish can be exercised without running a publish.
     *
     * @param published the LeaseSet this pool last published
     * @param now current time in ms, for the session-loss grace
     * @return how many advertised leases cannot deliver, 0 when all of them can
     * @since 0.9.72+
     */
    int advertisedDeadLeases(LeaseSet published, long now) {
        int count = published.getLeaseCount();
        if (count <= 0) {
            return 0;
        }
        int dead = 0;
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < count; i++) {
                Lease lease = published.getLease(i);
                TunnelId id = lease.getTunnelId();
                Hash gateway = lease.getGateway();
                if (id == null || gateway == null) {
                    continue;
                }
                for (TunnelInfo tunnel : _tunnels) {
                    if (sameLease(tunnel, id, gateway) &&
                        leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS)) {
                        dead++;
                        break;
                    }
                }
            }
        } finally {
            _tunnelsLock.unlock();
        }
        return dead;
    }

    /**
     * <p>Count the leases of a published LeaseSet that name a tunnel still in the
     * pool whose session to the local hop is still up.
     * <p>The other half of {@link #advertisedDeadLeases(LeaseSet, long)}, and the
     * number that decides what a republish can do: with one live tunnel the new set
     * differs from the published one, with none it is the same set republished to
     * stay in the floodfills. Counted the same way - matched by gateway and receive
     * tunnel id, a lease whose tunnel has already left the pool counted by neither
     * side - so the two counts cannot disagree about which leases they looked at.
     *
     * @param published the LeaseSet this pool last published
     * @param now current time in ms, for the session-loss grace
     * @return how many advertised leases can deliver right now, 0 when none can
     * @since 0.9.72+
     */
    int advertisedLiveLeases(LeaseSet published, long now) {
        int count = published.getLeaseCount();
        if (count <= 0) {
            return 0;
        }
        int live = 0;
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < count; i++) {
                Lease lease = published.getLease(i);
                TunnelId id = lease.getTunnelId();
                Hash gateway = lease.getGateway();
                if (id == null || gateway == null) {
                    continue;
                }
                for (TunnelInfo tunnel : _tunnels) {
                    if (sameLease(tunnel, id, gateway) &&
                        !leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS)) {
                        live++;
                        break;
                    }
                }
            }
        } finally {
            _tunnelsLock.unlock();
        }
        return live;
    }

    /**
     * <p>Whether this pool still holds the tunnel a lease names, and that tunnel has
     * not run out.
     * <p>A lease is an instruction to deliver at this gateway with this tunnel id, and
     * the pool's published set is only one of the copies the network is holding. A
     * sender working from a LeaseSet it cached seconds ago can name a tunnel this pool
     * has already replaced, and the bytes then die at a gateway that no longer has the
     * id - which is invisible to the sender, because the gateway answers nothing.
     * Measured on a live router on 2026-12-22: a self-connect to a destination this
     * router hosts re-sent its SYN ten times over eight legs and never completed the
     * handshake, while the same destination's inbound tunnels were timing out builds at
     * 45 in 19 minutes.
     * <p>Matched exactly as {@link #advertisedDeadLeases(LeaseSet, long)} matches -
     * gateway and receive tunnel id - so the two cannot disagree about which tunnel a
     * lease names.
     *
     * @param gateway the lease's inbound gateway, null never matches
     * @param id the receive tunnel id the lease carries, null never matches
     * @param now current time in ms, to exclude a tunnel already past its end
     * @return true if a live tunnel in this pool is the one the lease names
     * @since 0.9.72+
     */
    boolean holdsLeaseTunnel(Hash gateway, TunnelId id, long now) {
        if (gateway == null || id == null) {return false;}
        _tunnelsLock.lock();
        try {
            for (TunnelInfo tunnel : _tunnels) {
                if (tunnel.getExpiration() <= now) {continue;}
                if (sameLease(tunnel, id, gateway)) {return true;}
            }
        } finally {
            _tunnelsLock.unlock();
        }
        return false;
    }

    /**
     * <p>Whether a dead-lease republish can change the published set.
     * <p>The same bar {@link #withholdDeadLease(int)} applies from the other side: a
     * set is only worth rebuilding if there is a live lease to rebuild it out of,
     * because below that the collection pass puts the dead leases straight back in.
     * The publish still happens either way - a LeaseSet that stops being republished
     * stops being findable, and a hosted destination whose session is briefly down
     * should still be reachable when the session comes back.
     *
     * @param liveLeases advertised leases that can deliver right now
     * @return true when the rebuilt set differs from the published one
     * @since 0.9.72+
     */
    static boolean republishHasReplacement(int liveLeases) {
        return withholdDeadLease(liveLeases);
    }

    /**
     * <p>Whether this tunnel is the tunnel a published lease names.
     *
     * @param tunnel the pool tunnel to test
     * @param id the receive tunnel id the lease carries
     * @param gateway the lease's inbound gateway
     * @return true if the lease refers to this tunnel
     * @since 0.9.72+
     */
    private static boolean sameLease(TunnelInfo tunnel, TunnelId id, Hash gateway) {
        TunnelId mine = tunnel.getReceiveTunnelId(0);
        Hash peer = tunnel.getPeer(0);
        return mine != null && peer != null && mine.equals(id) && peer.equals(gateway);
    }

    /**
     * <p>Normalise a RouterInfo transport style into one of the known transports.
     *
     * <p>A zombie is a tunnel whose transport session died after the build
     * completed, so peer selection is not the cause and cannot fix it: the
     * candidate had a session when the build succeeded. What does point at the
     * cause is which transport lost that session, and RouterInfo carries the
     * style as a free-form string, so the values published into the netdb are
     * folded here before they are used as a stat name.
     *
     * @param style the style from the peer's RouterAddress, or null when the
     *              peer has no address we can read
     * @return NTCP, NTCP2, SSU, SSU2, or unknown
     * @since 0.9.71+
     */
    static String zombieTransportBucket(String style) {
        if (style == null) {return BUCKET_UNKNOWN;}
        if ("NTCP2".equals(style)) {return BUCKET_NTCP2;}
        if ("NTCP".equals(style)) {return BUCKET_NTCP;}
        if ("SSU2".equals(style)) {return BUCKET_SSU2;}
        if ("SSU".equals(style)) {return BUCKET_SSU;}
        return BUCKET_UNKNOWN;
    }

    /**
     * <p>Attribute one zombie exclusion to the transport its local hop used.
     *
     * <p>Counted per exclusion rather than per warning so the split survives the
     * warning's rate limit. The style is read from the peer's first published
     * address, which is an approximation: a peer publishing several transports
     * is counted under whichever appears first, so a skewed split towards one
     * transport should be read as a lead rather than a measurement.
     *
     * @param t the zombie tunnel whose local hop session was lost
     * @return the transport bucket the exclusion was counted under
     * @since 0.9.71+
     */
    private String countZombieTransport(TunnelInfo t) {
        String bucket = localHopTransportBucket(t);
        _context.statManager().addRateData(STAT_ZOMBIE_TRANSPORT + bucket, 1);
        return bucket;
    }

    /**
     * <p>The transport a tunnel's local hop uses, folded to one of the known names.
     * <p>Shared by the zombie split and the all-hops denominator so both read the
     * same address the same way. That matters more than it looks: the style is taken
     * from the peer's first published address, which is an arbitrary choice for a
     * peer advertising several transports. Applying the same arbitrary choice to both
     * sides means the bias cancels in the ratio instead of compounding.
     *
     * @param t the pool tunnel; may be null
     * @return one of NTCP, NTCP2, SSU, SSU2, or unknown
     * @since 0.9.71+
     */
    private String localHopTransportBucket(TunnelInfo t) {
        if (t == null) {return zombieTransportBucket(null);}
        int idx = t.isInbound() ? 0 : 1;
        String style = null;
        if (idx < t.getLength()) {
            Hash hop = t.getPeer(idx);
            if (hop != null) {
                DatabaseEntry de = _context.netDb().lookupLocallyWithoutValidation(hop);
                if (de instanceof RouterInfo) {
                    for (RouterAddress ra : ((RouterInfo) de).getAddresses()) {
                        style = ra.getTransportStyle();
                        break;
                    }
                }
            }
        }
        return zombieTransportBucket(style);
    }

    /**
     * <p>Count the local hop's transport for every tunnel in the walk.
     *
     * <p>This is the denominator the zombie split is read against. A proportion
     * without its base rate is unfalsifiable: 98% of zombies being NTCP2 means the
     * transport is implicated only if NTCP2 is *not* 98% of tunnels generally. Read
     * this count beside {@code tunnel.poolZombieTransport.*} over the same window.
     *
     * <p>The population is exactly the tunnels this health walk could see - unexpired
     * and not already failed or untestable - which is the population the zombie
     * exclusions are drawn from. Both walks count it over their own population, so
     * each contributes a consistent pair.
     *
     * @param tunnels the tunnels the walk considered; may be null
     * @since 0.9.71+
     */
    private void countLocalHopTransports(List<TunnelInfo> tunnels) {
        if (tunnels == null) {return;}
        for (TunnelInfo t : tunnels) {
            _context.statManager().addRateData(STAT_LOCAL_HOP_TRANSPORT +
                                              localHopTransportBucket(t), 1);
        }
    }

    /**
     * <p>Whether the tunnel's next hop is backlogged, meaning congested.
     * <p>Pure enough to be a named predicate: a length-1 tunnel has no next
     * hop to be congested, so it is never treated as backlogged. Extracted so
     * the ensure gate and any future caller agree on what "backlogged" means
     * for a pool tunnel.
     *
     * @param t the pool tunnel
     * @return true if the next hop exists and is currently backlogged
     * @since 0.9.71+
     */
    private boolean isBackloggedNextHop(TunnelInfo t) {
        if (t == null || t.getLength() <= 1) {return false;}
        Hash nextHop = t.getPeer(1);
        return nextHop != null && _context.commSystem().isBacklogged(nextHop);
    }

    /**
     * <p>Whether the tunnel is soft-degraded for ensure/deficit purposes:
     * still in the pool and not FAILING, but soft failures have reached
     * {@link #SOFT_DEGRADED_FOR_ENSURE}.
     *
     * @param t tunnel to classify; may be null (not degraded)
     * @return true when soft failures indicate the tunnel cannot be trusted
     *         to carry data even though tests may still pass
     * @since 0.9.71+
     */
    static boolean isSoftDegraded(TunnelInfo t) {
        return t != null && t.getSoftFailures() >= SOFT_DEGRADED_FOR_ENSURE;
    }

    /**
     * <p>Whether this is a short-lived ping pool.
     * Ping pools keep their configured quantity — the 2-tunnel floor
     * doesn't apply.
     *
     * @return true for a pool whose destination nickname marks it as a ping
     */
    private boolean isPingPool() {
        String nickname = _settings.getDestinationNickname();
        return nickname != null && (nickname.equals("I2Ping") ||
                                    (nickname.startsWith("Ping") && nickname.contains("[")));
    }

    /**
     * <p>Whether this is a server (inbound, non-exploratory) pool.
     *
     * @return true if the pool publishes a LeaseSet rather than serving a client
     */
    private boolean isServerPool() {
        return _settings.isInbound() && !_settings.isExploratory();
    }

    /**
     * <p>Note how many advertiseable tunnels the imminent mint needs, so
     * {@link #pruneExcessTunnels} can offer up the ones that are no longer
     * advertiseable until the pool has enough. Not a build target -- see
     * {@link #_leaseSurgeNeed}.
     * <p>Monotonic: a later request never lowers the requirement, so a second
     * mint asking for less cannot relax pruning that an earlier one still needs.
     *
     * @param count how many advertiseable tunnels the imminent mint needs
     * @since 0.9.71+
     */
    public void requestLeaseSurge(int count) {
        if (count > 0 && count > _leaseSurgeNeed) {
            _leaseSurgeNeed = count;
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Lease surge needs " + count);
            }
        }
    }

    /**
     * <p>Drop any lease-material prune override. Called once the mint is published
     * or its window passes, so the pool returns to plain active-count upkeep.
     *
     * @since 0.9.71+
     */
    public void clearLeaseSurge() {
        if (_leaseSurgeNeed != 0) {
            _leaseSurgeNeed = 0;
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Lease surge cleared");
            }
        }
    }

    /**
     * <p>The advertiseable count an in-force surge needs, or 0 when none is.
     * @return the number of additional tunnels the surge should build
     */
    int getLeaseSurgeNeed() {return _leaseSurgeNeed;}

    /**
     * <p>The tunnel count the pool builds and keeps: the ordinary active-count
     * target, unaffected by any lease surge. The surge influences supply through
     * pruning, not by moving this.
     *
     * @return the number of tunnels to build and keep
     * @since 0.9.71+
     */
    int getEffectiveTarget() {
        return getActiveTarget();
    }

    /**
     * <p>The tunnel count the pool maintains, never less than 2 per direction
     * regardless of the configured quantity, unless the pool is a ping pool
     * or expressly zero-hop.
     *
     * @return the number of tunnels to build and keep
     */
    private int getActiveTarget() {
        if (isPingPool() || _settings.isZeroHop()) {return _settings.getQuantity();}
        return Math.max(2, _settings.getQuantity());
    }

    /**
     * <p>Pool settings.
     * @return the settings for this pool
     */
    public TunnelPoolSettings getSettings() {return _settings;}

    /**
     * <p>Update the settings for this pool.
     * @param settings the new settings, may be null
     */
    void setSettings(TunnelPoolSettings settings) {
        if (settings != null && _settings != null) {
            if (!(settings.isExploratory() || _settings.isExploratory())) {
                settings.getAliases().addAll(_settings.getAliases());
                settings.setAliasOf(_settings.getAliasOf());
            }
        }
        TunnelPoolSettings prior = _settings;
        _settings = settings;
        if (_settings != null) {
            if (_log.shouldInfo()) {
                if (prior == null) {
                    _log.info(toString() + " -> Settings set" + settingsSummary(_settings));
                } else {
                    // A client re-sending its config is routine - snark does it on
                    // every torrent it starts - and most of those writes change
                    // nothing a build reads. Report the fields that moved, and keep
                    // the whole-config dump off the log: it is a dozen lines of I2CP
                    // options, including the destination's aliases, which for a
                    // torrent is its file list.
                    String changes = settingsChanges(prior, _settings);
                    if (changes.isEmpty()) {
                        if (_log.shouldDebug()) {
                            _log.debug(toString() + " -> Settings re-sent" +
                                       settingsSummary(_settings));
                        }
                    } else {
                        _log.info(toString() + " -> Settings updated" + changes);
                    }
                }
            }
            _manager.tunnelFailed(); // in case we need more
        }
    }

    /**
     * <p>The settings that decide what this pool builds, as one continuation bullet.
     * <p>Four values, not the property dump: quantity, length and its variance,
     * whether a zero-hop tunnel is allowed, and the priority the pool's messages
     * carry. Everything else in {@link TunnelPoolSettings} is either an I2CP
     * option the router does not act on, or identity the pool prefix already
     * carries - including the aliases, which for a torrent client are its file
     * names and put a dozen lines in a row that needs one.
     *
     * @param settings the settings to summarise, not null
     * @return a {@code "\n* "} bullet, never empty
     * @since 0.9.72+
     */
    static String settingsSummary(TunnelPoolSettings settings) {
        return "\n* Tunnels: " + settings.getQuantity() +
               " * Length: " + settings.getLength() + " +/- " + settings.getLengthVariance() +
               " * Zero hop: " + (settings.isZeroHop() ? "allowed" : "never") +
               " * Priority: " + settings.getPriority();
    }

    /**
     * <p>Pure decision: which of the build-deciding settings a write actually moved.
     * <p>Each changed field is reported as {@code key: old -> new}, so the row
     * says what the client asked for rather than what its whole config happens to
     * contain. A write that moves nothing returns an empty string, and the caller
     * keeps it off the INFO log.
     *
     * @param prior the settings in force before the write, not null
     * @param now the settings being put in force, not null
     * @return the changed fields as {@code " * key: old -> new"} segments opening
     *         on a {@code "\n* "} line, empty when nothing a build reads changed
     * @since 0.9.72+
     */
    static String settingsChanges(TunnelPoolSettings prior, TunnelPoolSettings now) {
        List<String> segs = new ArrayList<String>(5);
        if (prior.getQuantity() != now.getQuantity()) {
            segs.add("Tunnels: " + prior.getQuantity() + " -> " + now.getQuantity());
        }
        if (prior.getLength() != now.getLength() ||
            prior.getLengthVariance() != now.getLengthVariance()) {
            segs.add("Length: " + prior.getLength() + " +/- " + prior.getLengthVariance() +
                     " -> " + now.getLength() + " +/- " + now.getLengthVariance());
        }
        if (prior.isZeroHop() != now.isZeroHop()) {
            segs.add("Zero hop: " + (prior.isZeroHop() ? "allowed" : "never") + " -> " +
                     (now.isZeroHop() ? "allowed" : "never"));
        }
        if (prior.getPriority() != now.getPriority()) {
            segs.add("Priority: " + prior.getPriority() + " -> " + now.getPriority());
        }
        if (prior.isInbound() != now.isInbound()) {
            segs.add("Direction: " + (prior.isInbound() ? "inbound" : "outbound") + " -> " +
                     (now.isInbound() ? "inbound" : "outbound"));
        }
        // One row when they fit; every build-deciding setting moving at once is
        // genuinely several values, and that wraps rather than runs on. The
        // first segment opens its own line: the pool prefix is already the
        // longest thing on the head line.
        StringBuilder buf = new StringBuilder(96);
        int col = 0;
        for (String seg : segs) {
            if (buf.length() == 0) {
                buf.append("\n* ");
                col = 2;
            } else if (col + seg.length() + 3 > SETTINGS_ROW_WRAP_COL) {
                buf.append("\n* ");
                col = 2;
            } else {
                buf.append(" * ");
                col += 3;
            }
            buf.append(seg);
            col += seg.length();
        }
        return buf.toString();
    }

    /**
     * <p>Column a settings row wraps at, so no emitted line passes the house limit
     * when several settings moved together.
     */
    static final int SETTINGS_ROW_WRAP_COL = 90;

    /**
     * <p>Paired pool (inbound &lt;-&gt; outbound for same destination).
     * @param pool the paired pool
     */
    void setPairedPool(TunnelPool pool) {
        _pairedPool = pool;
    }

    /**
     * <p>Paired pool (inbound &lt;-&gt; outbound for same destination).
     * @return the paired pool, or null
     */
    TunnelPool getPairedPool() {
        return _pairedPool;
    }

    /**
     * <p>Is this pool running AND either exploratory, or tracked by the client manager?
     * A pool will be alive but not tracked after the client manager removes it
     * but before all the tunnels have expired.
     * @return true if the pool is alive and should be tracked
     */
    public boolean isAlive() {
        return _alive && (_settings.isExploratory() || _context.clientManager().isLocal(_settings.getDestination()));
    }

    /**
     * <p>Count every tunnel in the pool, including failed and expired ones awaiting
     * cleanup.
     *
     * @return the number of tunnels in the pool
     */
    public int size() {
        _tunnelsLock.lock();
        try {return _tunnels.size();} finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>When any tunnel in this pool last carried real (non-test) traffic, as a
     * wall-clock time, or 0 if none of them ever has.
     * <p>This is the pool-level view of
     * {@link net.i2p.router.TunnelInfo#getLastRealTraffic()}, and it is
     * what lets one direction of a client destination prove the other.  An
     * outbound tunnel's own stamp is set only when a guaranteed message is
     * ACKed, so a bulk streaming transfer through the pair leaves every outbound
     * stamp stale while the inbound half shows bytes arriving by the megabyte.
     * {@link TestJob} reads this to decide whether a test failure against one
     * direction is evidence about that direction at all.
     *
     * @return the newest real-traffic time in ms, or 0 when the pool has none
     * @since 0.9.72+
     */
    public long getNewestRealTraffic() {
        long newest = 0;
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                long when = _tunnels.get(i).getLastRealTraffic();
                if (when > newest) {
                    newest = when;
                }
            }
        } finally {
            _tunnelsLock.unlock();
        }
        return newest;
    }

    /**
     * <p>Count valid (non-failed, not expired) tunnels in the pool.
     * Includes untested and testing tunnels — suitable for exploratory pools
     * and build management.
     *
     * @return the number of valid tunnels
     * @since 0.9.68+
     */
    public int getValidTunnelCount() {
        int count = 0;
        long now = _context.clock().now();
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (info.getTunnelFailed() ||
                    info.getTestStatus() == TunnelTestStatus.FAILED) {
                    continue;
                }
                long timeLeft = info.getExpiration() - now;
                if (timeLeft <= 0) {
                    continue;
                }
                count++;
            }
        } finally {_tunnelsLock.unlock();}
        return count;
    }

    /**
     * <p>Count GOOD and TESTING (non-failed, not expired) tunnels in the pool.
     * Excludes untested, failing, and failed tunnels.  Includes TESTING
     * tunnels so the pool doesn't build unnecessarily while tunnels await
     * test results.  Suitable for LeaseSet publication and UI
     * &quot;ready&quot; indicators.
     *
     * @return the number of active tunnels
     * @since 0.9.69+
     */
    public int getActiveTunnelCount() {
        int count = 0;
        long now = _context.clock().now();
        // Ping tunnels don't publish LeaseSets and aren't tested — always count as active
        String nickname = _settings.getDestinationNickname();
        boolean isPingPool = nickname != null && (nickname.equals("I2Ping") ||
                                                  (nickname.startsWith("Ping") && nickname.contains("[")));
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (info.getTunnelFailed() ||
                    (!isPingPool && info.getTestStatus() != TunnelTestStatus.GOOD &&
                     info.getTestStatus() != TunnelTestStatus.TESTING) ||
                    info.getConsecutiveFailures() > 1) {
                    continue;
                }
                long timeLeft = info.getExpiration() - now;
                if (timeLeft <= 0) {
                    continue;
                }
                count++;
            }
        } finally {_tunnelsLock.unlock();}
        return count;
    }

    /**
     * <p>Count tunnels that have been built but not yet passed their first test.
     * Excludes previously-GOOD (FAILING), FAILED, and definitely-failed
     * tunnels.  These are treated as &quot;in progress&quot; for replacement accounting
     * and UI display.
     *
     * @return the number of testing tunnels
     * @since 0.9.69+
     */
    public int getTestingTunnelCount() {
        if (isPingPool()) {return 0;}
        int count = 0;
        long now = _context.clock().now();
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (info.getTunnelFailed() || info.getConsecutiveFailures() > 1) {continue;}
                TunnelTestStatus ts = info.getTestStatus();
                // Exclude GOOD (already proven), FAILED (dead), FAILING (previously GOOD, still works),
                // and UNTESTED (haven't started testing yet — don't count toward maintenance deficit)
                if (ts == TunnelTestStatus.GOOD ||
                    ts == TunnelTestStatus.FAILED ||
                    ts == TunnelTestStatus.FAILING ||
                    ts == TunnelTestStatus.UNTESTED) {continue;}
                long timeLeft = info.getExpiration() - now;
                if (timeLeft <= 0) {continue;}
                count++;
            }
        } finally {_tunnelsLock.unlock();}
        return count;
    }

    /**
     * <p>Count tunnels currently being built.
     *
     * @return the number of in-progress builds
     * @since 0.9.67
     */
    public int getInProgressCount() {
        synchronized (_inProgress) {return _inProgress.size();}
    }

    /**
     * <p>Remove a config that was never actually sent to the network (e.g. a
     * build skipped because the first-hop peer already had a build in flight).
     * Unlike buildComplete(), no result accounting, peer cooldowns, or
     * profile updates occur. The pool's deficit logic will simply request
     * the tunnel again later.
     *
     * @param cfg the config to remove from the in-progress list
     * @since 0.9.70
     */
    void removeInProgress(PooledTunnelCreatorConfig cfg) {
        synchronized (_inProgress) {
            _inProgress.remove(cfg);
        }
    }

    /**
     * <p>Cancel excess in-progress tunnel builds to stay within budget.
     * Cancels the newest builds first (less time invested).
     * @param maxAllowed the maximum number of in-progress builds allowed
     * @return list of cancelled tunnel configs (BuildExecutor should remove from _currentlyBuildingMap)
     * @since 0.9.68
     */
    public List<PooledTunnelCreatorConfig> cancelExcessInProgress(int maxAllowed) {
        List<PooledTunnelCreatorConfig> cancelled = new ArrayList<>();
        synchronized (_inProgress) {
            while (_inProgress.size() > maxAllowed && !_inProgress.isEmpty()) {
                PooledTunnelCreatorConfig cfg = _inProgress.remove(_inProgress.size() - 1);
                if (_log.shouldInfo()) {
                    _log.info("Cancelling excess tunnel build: " + cfg.toShortString());
                }
                cancelled.add(cfg);
            }
        }
        return cancelled;
    }

    /**
     * <p>Prune excess tunnels from the pool to stay within budget.
     * Uses {@link ExpireJob#scheduleExpiration} rather than direct removal.
     *
     * @return number of tunnels marked for removal
     * @since 0.9.69+
     */
    public int pruneExcessTunnels() {
        return pruneExcessTunnels(null);
    }

    /**
     * <p>Prune this pool down, collecting why each tunnel was taken out.
     *
     * <p>Three separate rules share this pass — the pool is over its tunnel budget,
     * a lease surge needs room for replacement builds, or a tunnel has failed its
     * tests and is being expired early. Reporting every one of them as "excess"
     * reads as the pool throwing away tunnels it needs, which is exactly how a
     * starving pool's prune looked in the logs while it was in fact expiring a
     * failed tunnel.
     *
     * @param reasons collects the counts by reason into {@code [0]} over budget,
     *                {@code [1]} lease surge, {@code [2]} failed tests; may be null
     * @return the tunnels marked for early expiry, 0 or more
     * @since 0.9.72+
     */
    int pruneExcessTunnels(int[] reasons) {
        if (!_alive || _tunnels.isEmpty()) {
            return 0;
        }

        maybePreBuildReplacement();

        long now = _context.clock().now();
        List<TunnelInfo> toRemove = new ArrayList<>();
        // Read once, outside the pool lock, and pass down: the paired
        // direction's stamp needs the other pool's lock.
        long pairTraffic = newestPairedRealTraffic();

        _tunnelsLock.lock();
        try {
            int poolSize = _tunnels.size();
            if (poolSize <= 1) {
                return 0;
            }
            if (isPairedPoolStrained()) {
                return 0;
            }
            // The count this pool builds and keeps - the same target addTunnel()
            // caps against - not quantity + backup quantity, which is a third
            // number nothing else in the pool uses.
            int target = getEffectiveTarget();
            int currentSize = _tunnels.size();
            // One build-success read for the whole pass, and the difficulty spare
            // read with it: the threshold has to be the capacity the add gate used.
            int pruneThreshold = computePruneThreshold(target, isServerPool(),
                                                       getBuildSuccessRate(),
                                                       getDifficultySpare());
            int before = toRemove.size();
            pruneOverBudget(toRemove, isServerPool(), now, currentSize, pruneThreshold, pairTraffic);
            int overBudget = toRemove.size() - before;
            // While a lease surge is in force the pool may be at, or under, its
            // active target yet still short of advertiseable tunnels. Prune the
            // soonest-expiring of those so the replacement builds have somewhere
            // to land and the pool does not sit full of leases it cannot publish.
            int leaseSurge = _leaseSurgeNeed;
            before = toRemove.size();
            if (leaseSurge > 0) {
                pruneForLeaseSurge(toRemove, leaseSurge, now, pairTraffic);
            }
            int surged = toRemove.size() - before;
            before = toRemove.size();
            markFailedTunnelsForEarlyExpiry(toRemove, target, now);
            int failed = toRemove.size() - before;
            if (reasons != null && reasons.length >= 3) {
                reasons[0] = overBudget;
                reasons[1] = surged;
                reasons[2] = failed;
            }
        } finally {_tunnelsLock.unlock();}

        // Notify manager to trigger tunnel rebuild for pruned tunnels.
        // ExpireJob will handle actual removal gracefully after the early expiry window.
        if (!toRemove.isEmpty()) {
            _manager.tunnelFailed();
        }

        return toRemove.size();
    }

    /**
     * <p>When the pool exceeds the prune threshold, mark excess tunnels for
     * early expiry, preferring GOOD tunnels for non-server pools.
     * Caller must hold _tunnelsLock.
     *
     * @param toRemove list the early-expired tunnels are added to
     * @param isServerPool true for a pool that publishes a LeaseSet
     * @param now current time in ms
     * @param currentSize tunnels currently in the pool
     * @param pruneThreshold size above which the excess is pruned
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     */
    private void pruneOverBudget(List<TunnelInfo> toRemove, boolean isServerPool, long now,
                                 int currentSize, int pruneThreshold, long pairTraffic) {
        if (currentSize <= pruneThreshold) {return;}
        int toPrune = markExcessTunnels(toRemove, isServerPool, _settings.getQuantity(), now,
                                        currentSize - pruneThreshold, pairTraffic);
        if (toPrune > 0 && !isServerPool) {
            pruneExcessGoodTunnels(toRemove, toPrune, now, pairTraffic);
        }
    }

    /**
     * <p>When the paired opposite-direction pool is nearly empty (usable &lt;= 1),
     * its tunnels are slow/failed and cleanup may not catch up — nudge the
     * manager to pre-build a replacement now, throttled.
     * <p>Both directions ask.  The guard used to be {@link #isServerPool()}, so
     * only the inbound half of a client destination could raise the alarm, and a
     * destination whose outbound half had decayed stayed that way: measured on a
     * live router, 11 of 11 hosted destinations sat at or above their inbound
     * target while their outbound half sat below it with nothing building
     * (update.skank 4/4 inbound against 1/4 outbound).  The reply leg of a
     * stream rides the destination's outbound tunnels, so the site stayed
     * reachable and answered nothing — 1,346 resends skank-to-proxy against 16
     * in the other direction, ending at the 60-send retransmit cap.
     */
    private void maybePreBuildReplacement() {
        if (_settings.isExploratory()) {return;}
        Hash dest = _settings.getDestination();
        TunnelPool oppositePool = _settings.isInbound() ? _manager.getOutboundPool(dest)
                                                       : _manager.getInboundPool(dest);
        if (oppositePool == null) {return;}
        // Use usable count (not size()) so a pool of FAILING/FAILED tunnels
        // doesn't block pre-build — raw size would hide an effectively dead pool.
        if (!shouldNudgePartnerBuild(size(), oppositePool.getUsableTunnelCount())) {return;}
        long nowMs = _context.clock().now();
        if (nowMs - _lastPreBuildTime < PRE_BUILD_THROTTLE_MS) {return;}
        _lastPreBuildTime = nowMs;
        if (_log.shouldWarn())
            _log.warn(toString() + " -> Building tunnel replacement before slow/failed cleanup");
        _manager.tunnelFailed();
    }

    /**
     * <p>Paired-pool gate: skip pruning entirely when this inbound pool's
     * opposite outbound pool is below its target.  Pruning IB tunnels when
     * OB has 0 active causes a synchronized collapse: all IB tunnels built
     * at boot expire together, all OB pools lose their paired IB tunnels
     * simultaneously, and 5+ EMERGENCY triggers fire at once.  Let tunnels
     * expire naturally (11 min) to stagger the removal.
     * <p>The hold is bounded by this pool being no larger than it was asked to
     * be — see {@link #shouldHoldInboundPruning(int, int, int, int)}.
     *
     * @return true to skip pruning
     */
    private boolean isPairedPoolStrained() {
        if (!isServerPool()) {return false;}
        Hash dest = _settings.getDestination();
        TunnelPool oppositePool = _manager.getOutboundPool(dest);
        if (oppositePool == null) {return false;}
        // Use usable count (not size()) so a pool of FAILING/FAILED tunnels
        // doesn't hide a synchronized-collapse risk behind raw capacity.
        int oppositeUsable = oppositePool.getUsableTunnelCount();
        int oppositeMin = oppositePool.getSettings().getQuantity();
        int configured = _settings.getTotalQuantity();
        int held = _tunnels.size();
        if (!shouldHoldInboundPruning(held, configured, oppositeUsable, oppositeMin)) {return false;}
        if (_log.shouldDebug()) {
            _log.debug(toString() + " -> Skipping tunnel cleanup" +
                       "\n* Paired outbound pool below target: " + oppositeUsable + "/" + oppositeMin +
                       " * Holding inbound: " + held + "/" + configured);
        }
        return true;
    }

    /**
     * <p>Whether an inbound (server) pool must hold off pruning while its paired
     * outbound pool is short.
     * <p>Holding inbound tunnels protects the destination only while the inbound
     * half is no larger than configured.  Once it is over configured the extra
     * tunnels are not reachability, they are slots the starved direction needs,
     * and an unbounded hold turns a transient partner shortage into a permanent
     * asymmetry: measured on a live router every hosted destination sat at or
     * above its inbound count (10/8, 9/8, 5/4) while its outbound half decayed
     * to 1/4 or 2/8 with nothing building.
     *
     * @param inboundCount tunnels this inbound pool currently holds
     * @param inboundConfigured the count this pool was configured to hold
     * @param partnerUsable usable tunnels in the paired outbound pool
     * @param partnerMin the count the paired outbound pool was configured to hold
     * @return true to skip this pool's pruning pass
     * @since 0.9.72+
     */
    static boolean shouldHoldInboundPruning(int inboundCount, int inboundConfigured,
                                            int partnerUsable, int partnerMin) {
        return partnerUsable < partnerMin && inboundCount <= inboundConfigured;
    }

    /**
     * <p>Whether a pool asks the executor to re-poll for replacements because its
     * paired opposite-direction pool is nearly empty.
     * <p>A partner holding one usable tunnel is the state where its tunnels are
     * slow or failed and its own cleanup may not notice in time, so the healthy
     * side raises the alarm rather than waiting for the partner to empty.  The
     * asking pool must itself have something to spare: a pool of one tunnel is
     * the collapse the nudge exists to prevent, and a pool of none has nothing
     * to protect.
     *
     * @param thisPoolSize tunnels this pool currently holds
     * @param partnerUsable usable tunnels in the paired opposite-direction pool
     * @return true to nudge the executor
     * @since 0.9.72+
     */
    static boolean shouldNudgePartnerBuild(int thisPoolSize, int partnerUsable) {
        return thisPoolSize > 1 && partnerUsable <= 1;
    }

    /**
     * <p>How many tunnels this pool may hold: its target, the replacement buffer
     * for the current build success, and any spare earned by sustained build
     * timeouts. This is the one definition of pool capacity - {@link
     * #addTunnel(TunnelInfo)} refuses a usable tunnel past it and {@link
     * #computePruneThreshold(int, boolean, double, int)} prunes only above it, so
     * the pass that trims a pool can never mark tunnels the pass that fills it
     * admitted.
     *
     * @param target the count the pool builds and keeps, from {@link
     *               #getEffectiveTarget()}
     * @param buildSuccess the global build success rate as a fraction [0.0, 1.0],
     *                     NaN when the rate is not yet available
     * @param difficultySpare spare slots earned by sustained build timeouts, from
     *                        {@link #getDifficultySpare()}, 0 or more
     * @return the maximum tunnels the pool holds, never below 2
     * @since 0.9.72+
     */
    static int maxPoolCapacity(int target, double buildSuccess, int difficultySpare) {
        return Math.max(target + getReplacementTunnelBuffer(buildSuccess) +
                        Math.max(0, difficultySpare), 2);
    }

    /**
     * <p>How many more usable tunnels the pool could keep, measured the same way
     * {@link #addTunnel(TunnelInfo)} refuses one: the capacity ceiling minus what it
     * already holds and what is already on its way.
     * <p>The deficit calculation and the add path must agree or the pool builds
     * tunnels it then throws away at the door - see
     * {@link #buildDeficitReplacements}. A build in flight counts against the room
     * because it will occupy a slot the moment it lands.
     *
     * @param usable tunnels that are neither FAILED nor FAILING, from
     *               {@link #countUsableTunnels()}
     * @param maxUsable the ceiling from {@link #maxPoolCapacity(int, double, int)}
     * @param inProgress builds currently in flight
     * @return slots still free, never negative
     * @since 0.9.72+
     */
    static int capacityRoom(int usable, int maxUsable, int inProgress) {
        return capacityRoom(usable, maxUsable, inProgress, 0);
    }

    /**
     * <p>Free slots at the capacity ceiling, with the pre-build window taken into
     * account: a build already in flight is replacing one of the tunnels that is
     * inside the window and about to free its slot, so counting both the dying
     * tunnel and its replacement against the ceiling charges the pool twice.
     * <p>Without that credit the window and the ceiling cancel each other out - the
     * deficit says the pool is empty because everything in it is ageing, the room
     * says it is full because nothing has left yet, and the pool stops building the
     * replacement the window exists to start. The credit is capped at the tunnels
     * actually inside the window, so a pool whose builds are replacing GOOD tunnels
     * still pays for them.
     *
     * @param usable tunnels that are neither FAILED nor FAILING, from
     *               {@link #countUsableTunnels()}
     * @param maxUsable the ceiling from {@link #maxPoolCapacity(int, double, int)}
     * @param inProgress builds currently in flight
     * @param nearExpiry tunnels inside the pre-build window, {@code stats.nearExpiry}
     * @return slots still free, never negative
     * @since 0.9.72+
     */
    static int capacityRoom(int usable, int maxUsable, int inProgress, int nearExpiry) {
        int covered = Math.min(Math.max(0, nearExpiry), Math.max(0, inProgress));
        return Math.max(0, maxUsable - usable - inProgress + covered);
    }

    /**
     * <p>How many tunnels a full pool would actually swap out for a completed build -
     * the set {@link #findReplacee()} accepts.
     * <p>A FAILED tunnel is swappable in every pool. A FAILING one is left alone in a
     * server pool, because taking a hosted destination's lease out of the published
     * LeaseSet to make room for an unproven tunnel is the worse bet. Everything else
     * keeps its slot, so for a pool of GOOD tunnels the answer is zero and the pool
     * should not have been building at all.
     *
     * @param failed tunnels marked FAILED, {@link TunnelStats#failedCount}
     * @param failing tunnels marked FAILED or FAILING, {@link TunnelStats#failingCount}
     * @param serverPool true for a pool that hosts a destination
     * @return tunnels a completed build could displace, never negative
     * @since 0.9.72+
     */
    static int replaceableTunnels(int failed, int failing, boolean serverPool) {
        return Math.max(0, serverPool ? failed : failing);
    }

    /**
     * <p>How many builds to start once the pool's own capacity ceiling is applied.
     * <p>Below the ceiling the free room is the limit. At the ceiling the limit is
     * what the add path would displace, so a pool holding dead tunnels still rebuilds
     * them and a pool of GOOD ones starts nothing. Leaving the deficit unbounded at
     * the ceiling spends the pool's whole build allowance on tunnels it throws away
     * at the door - each one paid for with a peer selection, the build crypto, a
     * request on the wire and a build slot held for the whole flight - while the
     * builds the pool genuinely needs go starved for want of that same slot.
     * <p>At the ceiling the builds already in flight are charged against that
     * displacement allowance as well. A pool with one dead tunnel and room for one
     * replacement used to answer "one" to every pass that asked, so five passes in a
     * row each started a build for the same slot and four of them were refused when
     * they landed - measured live on 2026-12-24 at 162 refused builds a minute. The
     * in-flight builds are the ones that will take the swappable slots, so they are
     * the allowance until they land.
     *
     * @param room free slots, from {@link #capacityRoom(int, int, int)}
     * @param replaceable tunnels the add path would swap out, from
     *                    {@link #replaceableTunnels(int, int, boolean)}
     * @param inProgress builds currently in flight, charged against the allowance
     *                   once the pool is at its ceiling
     * @param deficit the shortfall the pool asked for
     * @return builds to start, never negative and never more than the deficit
     * @since 0.9.72+
     */
    static int buildsAllowedAtCap(int room, int replaceable, int inProgress, int deficit) {
        if (deficit <= 0) {return 0;}
        if (room > 0) {return Math.min(deficit, room);}
        return Math.max(0, Math.min(deficit, replaceable - Math.max(0, inProgress)));
    }

    /**
     * <p>How far past its ceiling a pool may go while the tunnels that pushed it there
     * are still inside the pre-build window. Two - the same buffer {@link
     * #maxPoolCapacity(int, double, int)} grants a pool that lost a tunnel, so the
     * over-ceiling state cannot outlast the window that caused it.
     *
     * @see #admitsBuildForDyingTunnels(int, int, int)
     * @since 0.9.72+
     */
    static final int OVER_CAP_DYING_SLOTS = 2;

    /**
     * <p>Whether a finished build may enter a pool that is already at its ceiling,
     * because usable tunnels inside the pre-build window are about to free their slots.
     * <p>The two sides of a replacement disagree today. The build pass credits the room
     * a dying tunnel will free - {@link #capacityRoom(int, int, int, int)} subtracts
     * {@code nearExpiry} from the charge for builds in flight - so an ageing pool starts
     * the replacements the window exists to start; then {@link #addOrReplaceTunnel}
     * counts that same dying tunnel against the ceiling and {@link #findReplacee()}
     * will not swap out a GOOD one, and the build is refused at the door. Measured on a
     * live router across one 46 MB proxy fetch (4m 45s): 1,289 of 1,441 finished builds
     * were refused as "Pool at capacity, all tunnels GOOD" - 271 a minute - and 277 of
     * those refusals were pools sitting <b>above</b> the ceiling they had now. Each one
     * was still paid for with a peer selection, the build crypto, a request on the wire
     * and a build slot held for the whole flight.
     * <p>The tunnel is admitted rather than swapped in for a dying one. For a hosted
     * destination the dying tunnel still carries leases in the published LeaseSet, and
     * cutting a lease early to make room for an unproven tunnel is the worse bet - the
     * same reasoning {@link #replaceableTunnels(int, int, boolean)} applies to FAILING
     * tunnels in a server pool. The pool drops back to its ceiling when the window
     * closes and the dying tunnels expire on their own.
     *
     * @param usable usable tunnels in the pool before the add, from {@link
     *               #countUsableTunnels()}
     * @param maxUsable the ceiling, from {@link #maxPoolCapacity(int, double, int)}
     * @param dying usable tunnels expiring inside the pre-build window, from {@link
     *              #countDyingUsableTunnels(long, long)}
     * @return true to admit the tunnel until the dying ones leave
     * @since 0.9.72+
     */
    static boolean admitsBuildForDyingTunnels(int usable, int maxUsable, int dying) {
        if (dying <= 0) {return false;}
        int over = Math.max(0, usable) - Math.max(0, maxUsable);
        // A pool already past the ceiling for any other reason - a cap that moved
        // under it, tunnels the prune pass has not reached - is not owed more room.
        return over < OVER_CAP_DYING_SLOTS && Math.max(0, usable) - dying < Math.max(0, maxUsable);
    }

    /**
     * <p>Prune threshold: the tunnel count the pool is allowed to hold, relaxed
     * further when build success is poor - killing spare tunnels you cannot
     * rebuild just makes pool collapse more likely.  80%+ success prunes at the
     * pool's own capacity, 60% or below allows 1.5x target, and between the two
     * the multiplier interpolates linearly.
     * <p>The healthy figure is {@link #maxPoolCapacity(int, double, int) the pool's
     * own capacity}, and it has to be: the two gates used to disagree,
     * the add gate taking a tunnel up to target + 2 while this one pruned anything
     * above bare target, so
     * a healthy pool was permanently two tunnels over its own budget and the prune
     * pass marked for early expiry tunnels the pool had just been allowed to admit.
     * Each early expiry then asks for a replacement build, which arrives at a full
     * pool and replaces a non-GOOD tunnel instead - the loop is self-sustaining.
     * Measured on a live router: 130 tunnels pruned "Over budget" in three log
     * shards, every prune row carrying that reason alone, against rows reading
     * "Replaced a non-GOOD tunnel at the cap (usable 7, maximum 6, target 4)".
     * <p>Server pools are not exempt. They never prune a GOOD or FAILING tunnel
     * (see {@link #markExcessTunnels}), so relaxing their threshold only stops the
     * pass expiring dead and untested spares the add gate already allowed.
     * <p>Package-visible and static so the two gates can be pinned against each
     * other without a pool.
     *
     * @param target the count the pool builds and keeps, from
     *               {@link #getEffectiveTarget()}
     * @param isServerPool true for a pool that publishes a LeaseSet
     * @param buildSuccess the global build success rate as a fraction [0.0, 1.0],
     *                     NaN when the rate is not yet available
     * @param difficultySpare spare slots earned by sustained build timeouts, from
     *                        {@link #getDifficultySpare()}, 0 or more
     * @return the size above which excess tunnels are pruned, never below target
     * @since 0.9.72+
     */
    static int computePruneThreshold(int target, boolean isServerPool, double buildSuccess,
                                     int difficultySpare) {
        int capacity = maxPoolCapacity(target, buildSuccess, difficultySpare);
        if (isServerPool || Double.isNaN(buildSuccess) || buildSuccess >= 0.8) {
            return capacity;
        }
        // Poor build success keeps more than the pool's own capacity, never less
        if (buildSuccess <= 0.6) {
            return Math.max(capacity, Math.max(target + 4, (int)(target * 1.5)));
        }
        double factor = 1.5 - 0.5 * (buildSuccess - 0.6) / 0.2;
        return Math.max(capacity, Math.max(target + 2, (int)(target * factor)));
    }

    /**
     * <p>Mark excess tunnels for early expiry, down to the prune threshold.
     * Tunnels are sorted by prune rank then expiration: FAILED &gt;
     * FAILING/TOO_SLOW/OVER_BUDGET &gt; UNTESTED &gt; TESTING &gt; GOOD, soonest-
     * expiring first within a rank.  Server pools never prune GOOD or
     * FAILING tunnels — GOOD tunnels are published in the LeaseSet and
     * removing them breaks client connections, and FAILING tunnels were
     * recently GOOD, still referenced by the propagated LeaseSet; pruning
     * during the propagation window causes unreachable destinations.
     * Non-server pools keep at least quantity GOOD tunnels.
     * <p>Nothing in any rank is pruned while it is a live data path or an
     * advertised lease, unless it is genuinely out of service — see
     * {@link #inActiveUse}.
     *
     * @param toRemove list the early-expired tunnels are added to
     * @param isServerPool true for a pool that publishes a LeaseSet, which never
     *                     prunes GOOD or FAILING tunnels
     * @param goodTarget how many GOOD tunnels a non-server pool must keep
     * @param now current time in ms
     * @param toPrune how many tunnels still need pruning
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     * @return the remaining deficit not yet pruned
     */
    private int markExcessTunnels(List<TunnelInfo> toRemove, boolean isServerPool, int goodTarget,
                                  long now, int toPrune, long pairTraffic) {
        List<TunnelInfo> sortedTunnels = new ArrayList<>(_tunnels);
        sortedTunnels.sort(new Comparator<TunnelInfo>() {
                                    /** <p>Compare tunnels by prune rank, then expiration. */
            public int compare(TunnelInfo a, TunnelInfo b) {
                int pa = pruneRank(a.getTestStatus());
                int pb = pruneRank(b.getTestStatus());
                if (pa != pb) return pa - pb;
                return Long.compare(a.getExpiration(), b.getExpiration());
            }
        });
        int goodKept = 0;
        for (TunnelInfo info : sortedTunnels) {
            if (toPrune <= 0) break;
            if (info.getTestStatus() == TunnelTestStatus.GOOD && !isServerPool) {
                goodKept++;
                if (goodKept < goodTarget) {continue;}
            }
            if (isProtectedFromPruning(info, isServerPool, pairTraffic, now)) {continue;}
            PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
            TunnelId gwId = _settings.isInbound() ? cfg.getReceiveTunnelId(0) : cfg.getSendTunnelId(0);
            scheduleEarlyExpiry(cfg, now, 0, true);
            toRemove.add(info);
            toPrune--;
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Scheduling early expiry for an excess tunnel" +
                           " * Tunnel ID: " + gwId);
            }
        }
        return toPrune;
    }

    /**
     * <p>A tunnel is protected from pruning if it is a server-pool GOOD or
     * FAILING tunnel, is a live data path or an advertised lease
     * ({@link #inActiveUse}), is already inside the early-expiry window, is
     * not a pool config, or has no usable gateway tunnel ID.
     *
     * @param info the tunnel being considered for pruning
     * @param isServerPool true for a pool that publishes a LeaseSet
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     * @param now current time in ms
     * @return true if the tunnel must be left in the pool
     */
    private boolean isProtectedFromPruning(TunnelInfo info, boolean isServerPool,
                                           long pairTraffic, long now) {
        if (isServerPool && (info.getTestStatus() == TunnelTestStatus.GOOD ||
                             info.getTestStatus() == TunnelTestStatus.FAILING)) {return true;}
        if (inActiveUse(info, pairTraffic, now)) {return true;}
        if (info.getExpiration() < now + getPruneEarlyExpiry()) {return true;}
        if (!(info instanceof PooledTunnelCreatorConfig)) {return true;}
        PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
        TunnelId gwId = _settings.isInbound() ? cfg.getReceiveTunnelId(0) : cfg.getSendTunnelId(0);
        return gwId == null || gwId.getTunnelId() == 0;
    }

    /**
     * <p>Whether removing this tunnel from the pool would cut something that is
     * working: a path carrying client data, or a lease the network is still
     * advertising for this destination.
     * <p>Both halves of the test exist because pruning is a capacity decision
     * made by a sweep that has no idea a 190 MB transfer is three minutes into
     * crossing this pool. A lease lasts ten minutes and a tunnel that built
     * GOOD and has moved data keeps working for that whole life - measured on a
     * live router, the tunnels a pool early-expires mid-transfer are replaced by
     * tunnels that take another build round to prove themselves, and the stream
     * dies in the gap. Only a tunnel that is genuinely out of service is worth
     * removing while it is in use.
     * <p>Exploratory pools keep the old exemption from the traffic test: they
     * carry traffic by definition, so the test would disable pruning for the
     * pool that needs it most. They publish no LeaseSet, so the second test is
     * vacuous there.
     *
     * @param info the tunnel a prune wants to early-expire
     * @param pairTraffic when this destination last moved data in either
     *                    direction, 0 when it never has
     * @param now current time in ms
     * @return true while the tunnel must stay in the pool
     * @since 0.9.72+
     */
    private boolean inActiveUse(TunnelInfo info, long pairTraffic, long now) {
        if (trulyDead(info, now)) {return false;}
        if (!_settings.isExploratory() && carriesTraffic(info, pairTraffic, now)) {return true;}
        return isAdvertisedLease(info, _cachedLeaseSet);
    }

    /**
     * <p>Whether this tunnel is moving data for its destination right now.
     * <p>Its own stamp is the direct answer. When that is stale, the other half
     * of the same destination still answers: a bulk download stamps the inbound
     * tunnel with every received block, while the outbound half of the pair only
     * stamps when the far end ACKs a guaranteed message - a session pulling
     * megabytes sends little, so its outbound stamp goes stale while the pair is
     * plainly alive. Early-expiring that outbound half closes the reply leg under
     * the stream and the transfer stalls with its window full.
     * <p>The pair view only speaks for a tunnel that has itself carried verified
     * bytes, so a fresh tunnel that has never been used is still prunable.
     *
     * @param tunnel the tunnel to test
     * @param pairTraffic when this destination last moved data in either
     *                    direction, 0 when it never has
     * @param now current time in ms
     * @return true while the tunnel counts as carrying traffic
     * @since 0.9.72+
     */
    static boolean carriesTraffic(TunnelInfo tunnel, long pairTraffic, long now) {
        long own = tunnel.getLastRealTraffic();
        if (own > 0 && now - own < TRAFFIC_HOLD_MS) {return true;}
        return pairTraffic > 0 && now - pairTraffic < TRAFFIC_HOLD_MS &&
               tunnel.getVerifiedBytesTransferred() > 0;
    }

    /**
     * <p>Whether this tunnel is one of the leases this pool last published - the
     * tunnels the rest of the network is currently sending this destination's
     * traffic to.
     * <p>Matched by gateway and receive tunnel id, the identity a lease carries,
     * so a tunnel is only called advertised while it is the tunnel the lease
     * names.
     *
     * @param tunnel the tunnel to test
     * @param published the LeaseSet this pool last published, null for a pool
     *                  that publishes none
     * @return true while the network holds a lease naming this tunnel
     * @since 0.9.72+
     */
    static boolean isAdvertisedLease(TunnelInfo tunnel, LeaseSet published) {
        if (published == null) {return false;}
        TunnelId mine = tunnel.getReceiveTunnelId(0);
        Hash peer = tunnel.getPeer(0);
        if (mine == null || peer == null) {return false;}
        int count = published.getLeaseCount();
        for (int i = 0; i < count; i++) {
            Lease lease = published.getLease(i);
            if (lease == null) {continue;}
            if (mine.equals(lease.getTunnelId()) && peer.equals(lease.getGateway())) {return true;}
        }
        return false;
    }

    /**
     * <p>Whether this tunnel is out of service, and so worth removing even while
     * it looks busy.
     * <p>A failed config, a tunnel whose lease has run out, and a tunnel whose
     * local hop has no transport session to carry anything through are all
     * tunnels that cannot serve the destination whatever the traffic counters
     * say. Everything else - slow, over budget, failing, untested - is a tunnel
     * that is still delivering, and delivering is the only proof that matters
     * while a transfer is running.
     *
     * @param tunnel the tunnel to test
     * @param now current time in ms
     * @return true when nothing can be expected of this tunnel any more
     * @since 0.9.72+
     */
    static boolean trulyDead(TunnelInfo tunnel, long now) {
        if (tunnel.getTunnelFailed() ||
            tunnel.getTestStatus() == TunnelTestStatus.FAILED ||
            tunnel.getExpiration() <= now) {return true;}
        return leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS);
    }

    /**
     * <p>When this destination last carried real traffic through either direction's
     * pool, so a prune pass can tell a live pair from an idle one.
     * <p>Read before the pool lock is taken: the opposite pool's count needs its
     * own lock, and taking it while holding this pool's would order two pools
     * against each other.
     *
     * @return the newest real-traffic stamp for this destination, 0 when none
     * @since 0.9.72+
     */
    private long newestPairedRealTraffic() {
        long newest = getNewestRealTraffic();
        if (_settings.isExploratory()) {return newest;}
        Hash dest = _settings.getDestination();
        TunnelPool opposite = _settings.isInbound() ? _manager.getOutboundPool(dest)
                                                    : _manager.getInboundPool(dest);
        if (opposite != null) {
            newest = Math.max(newest, opposite.getNewestRealTraffic());
        }
        return newest;
    }

    /**
     * <p>Schedule an early expiry for a config; the caller records it in
     * its removal list.  ExpireJob removes the config after the window.
     *
     * @param cfg the tunnel config to expire early
     * @param now current time in ms, the base of the new expiration
     * @param staggerMs additional delay to stagger removals
     * @param overBudget mark over budget (true) or too slow (false)
     */
    private void scheduleEarlyExpiry(PooledTunnelCreatorConfig cfg, long now, long staggerMs, boolean overBudget) {
        if (overBudget) {
            cfg.setTestOverBudget();
        } else {
            cfg.setTestTooSlow();
        }
        cfg.setExpiration(now + getPruneEarlyExpiry() + staggerMs);
        ExpireJob.scheduleExpiration(_context, cfg);
    }

    /**
     * <p>Fallback prune for non-server pools: when only GOOD tunnels remain
     * to prune, mark the soonest-expiring GOOD tunnels for early expiry,
     * skipping tunnels that are carrying traffic or advertised.
     *
     * @param toRemove list the early-expired tunnels are added to
     * @param toPrune how many tunnels still need pruning
     * @param now current time in ms
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     */
    private void pruneExcessGoodTunnels(List<TunnelInfo> toRemove, int toPrune, long now,
                                        long pairTraffic) {
        List<TunnelInfo> goodTunnels = new ArrayList<>();
        for (TunnelInfo info : _tunnels) {
            if (!toRemove.contains(info) && info.getTestStatus() == TunnelTestStatus.GOOD &&
                info instanceof PooledTunnelCreatorConfig) {
                goodTunnels.add(info);
            }
        }
        goodTunnels.sort(SLOWEST_FIRST_COMPARATOR);
        for (TunnelInfo info : goodTunnels) {
            if (toPrune <= 0) break;
            // A tunnel moving data, or advertised to the network, stays put
            if (inActiveUse(info, pairTraffic, now)) {continue;}
            scheduleEarlyExpiry((PooledTunnelCreatorConfig) info, now, 0, true);
            toRemove.add(info);
            toPrune--;
        }
    }

    /**
     * <p>Schedule early expiry for the least lease-material GOOD tunnels while a
     * lease surge is active.
     * <p>Counts tunnels with at least {@link #LEASE_MIN_REMAINING_MS} of life
     * left -- the same bar {@link #leaseRejection(TunnelInfo, boolean, long)}
     * applies when the mint passes that floor as {@code expireAfter} -- and prunes
     * the soonest-expiring offenders until that many advertiseable tunnels remain,
     * or there is nothing left to give. A tunnel that is carrying client data, or
     * that the published LeaseSet still names, is never pruned unless it is
     * genuinely out of service: evicting one to gain a fresher replacement would
     * trade a live data path for LeaseSet lifetime, which is the worse failure.
     * <p>Deliberately one-sided. This only ever gives up tunnels that cannot be
     * advertised; it never raises the target itself, so a pool already stocked
     * with fresh tunnels is left alone.
     *
     * @param toRemove accumulates pruned tunnels, never null
     * @param leaseSurge how many advertiseable tunnels are needed
     * @param now current time in ms
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     * @since 0.9.71+
     */
    private void pruneForLeaseSurge(List<TunnelInfo> toRemove, int leaseSurge, long now,
                                    long pairTraffic) {
        List<TunnelInfo> candidates =
            leaseSurgeCandidates(_tunnels, toRemove, _cachedLeaseSet, pairTraffic, now);
        int advertiseable = countLeaseViableTunnels(_tunnels, toRemove, now);
        if (advertiseable >= leaseSurge || candidates.isEmpty()) {return;}
        // Soonest expiry first: the least useful tunnels are the ones closest to
        // death, and giving those up costs the least.
        Collections.sort(candidates, EXPIRATION_COMPARATOR);
        int wanted = leaseSurge - advertiseable;
        for (int i = 0; i < candidates.size() && wanted > 0; i++) {
            PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) candidates.get(i);
            scheduleEarlyExpiry(cfg, now, 0, true);
            toRemove.add(candidates.get(i));
            wanted--;
        }
    }

    /**
     * <p>Tunnels a lease surge may schedule for early expiry: GOOD, past the lease
     * admission floor (so they can no longer be advertised), not already being
     * pruned, and not a live data path or an advertised lease unless they are
     * genuinely out of service.
     * <p>Split out from {@link #pruneForLeaseSurge} as a pure function because
     * this is the decision that can remove a tunnel from the pool, and it needs
     * to be testable without standing up a populated pool. Soonest-expiry-first
     * is applied by the caller, not here.
     *
     * @param tunnels the pool's tunnels
     * @param toRemove already-scheduled prunes, excluded
     * @param published the LeaseSet this pool last published, null for a pool
     *                  that publishes none
     * @param pairTraffic when this destination last moved data in either
     *                    direction, 0 when it never has
     * @param now current time in ms
     * @return prunable tunnels, in pool order
     * @since 0.9.71+
     */
    static List<TunnelInfo> leaseSurgeCandidates(List<TunnelInfo> tunnels,
                                                  List<TunnelInfo> toRemove, LeaseSet published,
                                                  long pairTraffic, long now) {
        long viable = now + LEASE_MIN_REMAINING_MS;
        List<TunnelInfo> candidates = new ArrayList<>();
        if (tunnels == null) {return candidates;}
        for (TunnelInfo info : tunnels) {
            if (info == null || toRemove.contains(info)) {continue;}
            if (info.getTestStatus() != TunnelTestStatus.GOOD
                || !(info instanceof PooledTunnelCreatorConfig)) {continue;}
            if (info.getExpiration() >= viable) {continue;}
            if (!trulyDead(info, now) &&
                (carriesTraffic(info, pairTraffic, now) || isAdvertisedLease(info, published))) {
                continue;
            }
            candidates.add(info);
        }
        return candidates;
    }

    /**
     * <p>How many tunnels could still be advertised right now, on the same bar
     * {@link #leaseRejection(TunnelInfo, boolean, long)} applies, matching the
     * wording of the sibling prune path.
     *
     * @param tunnels the pool's tunnels
     * @param toRemove already-scheduled prunes, excluded
     * @param now current time in ms
     * @return number of tunnels with lease admission remaining
     * @since 0.9.71+
     */
    static int countLeaseViableTunnels(List<TunnelInfo> tunnels,
                                       List<TunnelInfo> toRemove, long now) {
        long viable = now + LEASE_MIN_REMAINING_MS;
        int count = 0;
        if (tunnels == null) {return 0;}
        for (TunnelInfo info : tunnels) {
            if (info == null || toRemove.contains(info)) {continue;}
            if (info.getExpiration() >= viable) {count++;}
        }
        return count;
    }

    /**
     * <p>Mark completely failed tunnels for early expiry (all pool types).
     * Capped so the pool keeps at least target tunnels, and staggered 15s
     * apart so one ExpireJob batch doesn't remove them all simultaneously.
     *
     * @param toRemove list the early-expired tunnels are added to
     * @param target the tunnel count the pool should be left with
     * @param now current time in ms
     */
    private void markFailedTunnelsForEarlyExpiry(List<TunnelInfo> toRemove, int target, long now) {
        int poolSizeAtEnd = _tunnels.size();
        int minAfterFailed = Math.max(target, 2);
        int alreadyMarked = toRemove.size();
        int maxFailedRemove = Math.max(0, poolSizeAtEnd - minAfterFailed - alreadyMarked);
        int failedRemoved = 0;
        for (TunnelInfo info : _tunnels) {
            if (failedRemoved >= maxFailedRemove) break;
            if (info instanceof PooledTunnelCreatorConfig && !toRemove.contains(info)) {
                PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
                if (cfg.getTunnelFailed()) {
                    long stagger = failedRemoved * 15000L; // 15s between each
                    scheduleEarlyExpiry(cfg, now, stagger, false);
                    toRemove.add(info);
                    failedRemoved++;
                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow(toString() +
                                               " -> Scheduling early expiry for a failed tunnel",
                                               "Tunnel ID: " + cfg.getReceiveTunnelId(0),
                                               "Stagger: " + DataHelper.formatDuration(stagger),
                                               "Remaining: " + (maxFailedRemove - failedRemoved)));
                    }
                }
            }
        }
    }

    /**
     * <p>Prune priority rank — lower prunes first.  UNTESTED ranked last so
     * they get tested first.
     *
     * @param s the tunnel's test status, or null
     * @return the rank: 0 for FAILED, 99 for UNTESTED, GOOD last of the rest
     */
    private static int pruneRank(TunnelTestStatus s) {
        if (s == null) return 0;
        switch (s) {
            case FAILED: return 0;
            case TOO_SLOW: return 1;
            case OVER_BUDGET: return 2;
            case FAILING: return 3;
            case UNTESTED: return 99; // Don't prune untested — let them be tested first
            case TESTING: return 5;
            default: return 6; // GOOD last
        }
    }

    /**
     * <p>Global tunnel build success rate as a fraction (0.0-1.0).
     * Reads the same StatManager rate the Tuner uses.
     * Returns NaN if no data yet (early startup).
     * @return the build success rate
     */
    private double getBuildSuccessRate() {
        RateStat rs = getRateStat(_buildSuccessRateStatSlot, "tunnel.buildSuccessRate");
        if (rs == null) {
            return Double.NaN;
        }
        Rate rate = rs.getRate(RateConstants.TEN_MINUTES);
        if (rate == null) {
            return Double.NaN;
        }
        double avg = rate.getAverageValue();
        if (Double.isNaN(avg)) {
            return Double.NaN;
        }
        return avg / 100.0;
    }

    /**
     * <p>How many usable tunnels above the target the pool may hold before a
     * further build must replace a non-GOOD tunnel instead of being added.
     * <p>A healthy pool keeps a 2-tunnel buffer (target + 2) so a tunnel lost
     * to expiry or test failure still leaves a full target's worth of usable
     * leases while replacements build.  Under tunnel stress (build success
     * below {@link ProfileOrganizer#ATTACK_THRESHOLD}) the buffer drops to 1
     * (target + 1): replacement builds trigger sooner, so the pool regains
     * coverage instead of hoarding near-dead tunnels, and the buffer restores
     * itself once build success recovers.
     * <p>A NaN rate (no data yet, e.g. early startup) is treated as healthy —
     * missing stats are not evidence of an attack, and the pool must not shrink
     * its buffer before it has any statistics to act on.
     *
     * @param buildSuccess the global build success rate as a fraction [0.0, 1.0];
     *                     NaN when the rate is not yet available
     * @return 2 when healthy, 1 when stressed
     * @since 0.9.71+
     */
    static int getReplacementTunnelBuffer(double buildSuccess) {
        if (Double.isNaN(buildSuccess) || buildSuccess >= ProfileOrganizer.ATTACK_THRESHOLD) {
            return 2;
        }
        return 1;
    }

    /**
     * <p>Track recently-added tunnel IDs to prevent duplicates.
     * Uses a simple sliding window based on add time.
     * Window is 60 seconds — long enough to catch duplicate
     * {@link #addTunnel(TunnelInfo)} calls for the same tunnel.
     */
    private static final long RECENTLY_ADDED_WINDOW = 60L * 1000;
    /**
     * <p>Throttle refresh — publish at most once per throttle window.
     * 2 min minimum (refresh throttle default) prevents storms;
     * with occasional emergency publishes the actual interval
     * averages ~10 min, driven by the lease duration cap.
     * Initialize to allow first request immediately.
     */
    private long _lastRefreshTime;
            /** <p>Track last proactive LeaseSet publish time for rate limiting. */
    private long _lastLeaseSetPublishTime;
    /**
     * <p>Minimum interval between LeaseSet builds (matches getRefreshThrottle(_context)).
     * Prevents rapid LeaseSet object churn on every tunnel add/remove.
     * Cached LeaseSet returned during rate-limit window.
     */
    private volatile LeaseSet _cachedLeaseSet;
    /**
     * <p>The LeaseSet this pool handed to the client layer last, kept whatever the
     * network still holds of it. {@link #_cachedLeaseSet} is dropped when tunnels
     * are removed; this is the record of what we advertised, and it is what a
     * connect walk to a destination we host falls back to while our own netdb holds
     * no copy of it - the window in which that destination looks unreachable to us.
     */
    private volatile LeaseSet _lastPublishedLeaseSet;
            /** <p>Timestamp of the last successful LeaseSet build. */
    private long _lastLeaseSetBuildTime;
            /** <p>True after first LeaseSet with at least one lease was built (not necessarily GOOD). */
    private boolean _hasGoodLeaseSet;
            /** <p>True when last built LeaseSet had fewer leases than wanted — bypass cache. */
    private boolean _hasIncompleteLeaseSet;
            /**
             * <p>True when the last LeaseSet this pool assembled carried fewer than half
             * the leases it wanted - the same bar the shortfall warning uses, so a row
             * saying "Have 3 of 8" and this flag cannot disagree
             *
             * @since 0.9.72+
             */
    private volatile boolean _replyPathShort;
            /**
             * <p>When this pool last reported a materially short LeaseSet
             *
             * @since 0.9.71+
             */
    private volatile long _lastShortfallLog;
    /**
     * <p>Whether this pool is struggling to meet its tunnel targets.
     * Returns true if this pool can't meet its published LeaseSet target
     * or has fewer active tunnels than the configured quantity.
     * Used by {@link ClientPeerSelector} to relax the cross-tunnel peer
     * diversity constraint when the pool is starved for build candidates.
     *
     * @return true if the pool is struggling
     * @since 0.9.70+
     */
    public boolean isStruggling() {
        return _hasIncompleteLeaseSet || getActiveTunnelCount() < getEffectiveTarget();
    }

    /**
     * <p>Whether this destination can still be reached: the last LeaseSet published
     * for it carried fewer than half the leases it wanted, so a peer picking one
     * lease at random has a coin-flip or worse chance of finding a route back to us.
     * <p>The consumer is the outbound tunnel rotation in
     * {@link net.i2p.router.message.OutboundClientMessageOneShotJob}. A stream that
     * stops making progress is sick either on the way out or on the way back, and
     * when our own advertised set is this short, moving the stream to a different
     * outbound tunnel cannot repair the way back - it only reorders the stream.
     * Measured on a live router fetching from an eepsite it serves itself: 209
     * connects gave up on an unacknowledged SYN to that destination while the pool
     * for the sending destination reported {@code Have 3 of 8, need 4} and
     * {@code No session to the local hop} in the same window.
     *
     * @return true if the published LeaseSet is materially short
     * @since 0.9.72+
     */
    public boolean isReplyPathShort() {return _replyPathShort;}

    /**
     * <p>Earliest lease end time of the last LeaseSet this pool assembled — the
     * shortest lease it advertised, not the longest.
     * <p>This is the value a floodfill compares when it decides whether an
     * incoming copy is newer:
     * {@link net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade#isNewer}
     * reads {@link LeaseSet#getEarliestLeaseDate()} for a legacy LeaseSet. So it is
     * the only date a republish can change to make the copy propagate, and the only
     * date worth comparing between two publications.
     * <p>Used to detect a same-lease stall: if the new copy leads with the same
     * earliest end time, the shortest-dated lease is rotated out so floodfill
     * peers see a newer entry.
     */
    private long _lastPublishedEarliestLeaseEnd;
            /** <p>Track if a deferred refresh is already scheduled. */
    private final AtomicBoolean _pendingRefreshScheduled = new AtomicBoolean();
    /** <p>Tunnels added recently, by id, for duplicate suppression. */
    private final Map<TunnelId, Long> _recentlyAddedTunnels = new ConcurrentHashMap<>();

    /**
     * <p>Add a tunnel to the pool.
     * @param info the tunnel to add
     */
    protected void addTunnel(TunnelInfo info) {
        if (info == null) {return;}
        long now = _context.clock().now();

        // Get the gateway tunnel ID for deduplication
        TunnelId gatewayId = getGatewayTunnelId(info);

        // Check for duplicates using recent additions tracking
        if (isRecentlyAddedDuplicate(info, gatewayId, now)) {return;}

        if (_log.shouldDebug()) {_log.debug(toString() + " -> Adding tunnel " + info);}
        // Reuse handover: a successor cloned from a reused expiring tunnel
        // replaces its predecessor immediately, so identical peer sets never
        // coexist in the pool during the overlap window.
        TunnelInfo reusedPredecessor = findReusedPredecessor(info);
        if (reusedPredecessor != null) {removeTunnel(reusedPredecessor);}
        // Exploratory upgrade: a newly built multi-hop tunnel supersedes any
        // zero-hop bootstrap fallback in this pool — expire the fallbacks
        // immediately so real coverage replaces them without waiting out
        // their full lifetime.
        if (info.getLength() > 1 && _settings.isExploratory()) {
            expireZeroHopFallbacks();
        }
        // Snapshot the local-hop session before the tunnel can join the pool. A
        // tunnel cannot complete a build without one, so this records the session we
        // are relying on; isEstablished() going false later then means the session was
        // lost rather than never there. Written here rather than at the two
        // _tunnels.add() sites so the two cannot drift apart, and before the
        // duplicate checks below so an early return cannot leave the map describing
        // a tunnel that never entered the pool.
        if (info.getLength() > 1) {
            int hop = info.isInbound() ? 0 : 1;
            Hash localHop = hop < info.getLength() ? info.getPeer(hop) : null;
            if (localHop != null) {
                info.setLocalHopSessionEstablished(_context.commSystem().isEstablished(localHop));
            }
        }
        LeaseSet ls = null;
        _tunnelsLock.lock();
        try {
            // Defense in depth: check for duplicates by identity AND by gateway ID.
            // Identity check catches re-adds of the same object (e.g. from buildComplete
            // called twice). Gateway ID check catches different objects with the same
            // tunnel ID (shouldn't happen but prevents pool corruption).
            if (isDuplicateInPool(info, gatewayId)) {return;}
            if (isLongEnoughLived(info, now)) {
                // Hard cap: never more than target + buffer usable tunnels per direction.
                // FAILED/FAILING tunnels are dead or dying and don't count — they must
                // not block replacement builds.
                int target = getEffectiveTarget();
                int usable = countUsableTunnels();
                // Capacity: target + 2 so a pool that lost a tunnel to expiry
                // or test failure still holds a full target's worth of usable
                // leases while replacements build.  The extra slot absorbs
                // churn without starving the LeaseSet.  Under stress (build
                // success < ATTACK_THRESHOLD) the buffer tightens to 1 so
                // replacement builds start sooner.  The difficulty spare is
                // added on top so a spare built during sustained build
                // timeouts is not dropped at the door when the stressed
                // buffer would only allow target + 1.
                int maxUsable = maxPoolCapacity(target, getBuildSuccessRate(),
                                                getDifficultySpare());
                if (!addOrReplaceTunnel(info, gatewayId, now, usable, maxUsable, target)) {
                    return;
                }
                // After adding a non-zero-hop tunnel, prune any bootstrap zero-hop tunnels
                if (!_settings.getAllowZeroHop() && info.getLength() > 1) {
                    pruneZeroHopTunnels();
                }
                if (isServerPool()) {ls = locked_buildNewLeaseSet();}
            }
        } finally {_tunnelsLock.unlock();}
        publishLeaseSetIfNeeded(info, ls, now);
    }

    /**
     * <p>The tunnel ID used to dedupe additions: receive side for inbound
     * pools, send side for outbound.
     *
     * @param info the tunnel just built
     * @return the gateway tunnel ID, or null if the tunnel has none
     */
    private TunnelId getGatewayTunnelId(TunnelInfo info) {
        return _settings.isInbound()
            ? info.getReceiveTunnelId(0)
            : info.getSendTunnelId(0);
    }

    /**
     * <p>Check the recent-additions map for a duplicate gateway ID, cleaning
     * stale entries so the map cannot grow unbounded.
     *
     * @param info the tunnel about to be added, named in the duplicate warning
     * @param gatewayId the gateway tunnel ID to look up
     * @param now current time in ms, used to age out stale entries
     * @return true if a duplicate addition was detected (and logged)
     */
    private boolean isRecentlyAddedDuplicate(TunnelInfo info, TunnelId gatewayId, long now) {
        Long addedTime = _recentlyAddedTunnels.get(gatewayId);
        if (addedTime != null && now - addedTime < RECENTLY_ADDED_WINDOW) {
            if (_log.shouldWarn()) {
                _log.warn(toString() + " -> Rejecting duplicate tunnel addition: " + info.getReceiveTunnelId(0));
            }
            return true;
        }
        // Cleanup old entries to prevent memory leak
        _recentlyAddedTunnels.entrySet().removeIf(entry -> now - entry.getValue() > RECENTLY_ADDED_WINDOW);
        return false;
    }

    /**
     * <p>Only keep tunnels that outlive the 60s add window.
     *
     * @param info the tunnel about to be added
     * @param now current time in ms
     * @return true if the tunnel expires more than 60 seconds from now
     */
    private boolean isLongEnoughLived(TunnelInfo info, long now) {
        return info.getExpiration() > now + 60L * 1000;
    }

    /**
     * <p>Add the tunnel unless the pool is at capacity; at capacity try replacing a
     * non-GOOD tunnel, then admit the build outright if usable tunnels inside the
     * pre-build window are about to free a slot - see {@link
     * #admitsBuildForDyingTunnels(int, int, int)}.
     *
     * @param info the tunnel just built
     * @param gatewayId its gateway tunnel ID, recorded as recently added
     * @param now current time in ms
     * @param usable usable tunnels in the pool before this add
     * @param maxUsable capacity ceiling above which the add is refused
     * @param target the ordinary active-count target, named in the at-capacity log
     * @return false if the tunnel was dropped (pool full of GOOD tunnels, none dying)
     */
    private boolean addOrReplaceTunnel(TunnelInfo info, TunnelId gatewayId, long now,
                                       int usable, int maxUsable, int target) {
        if (usable >= maxUsable) {
            if (!replaceNonGoodTunnel(info, gatewayId, now, usable, maxUsable, target)) {
                // The window this pool is building inside, without the lease-aware
                // widening: a narrower window only admits fewer builds past the cap.
                int dying = countDyingUsableTunnels(computePreBuildWindowMs(getBuildTimeoutRate()),
                                                    now);
                if (admitsBuildForDyingTunnels(usable, maxUsable, dying)) {
                    _tunnels.add(info);
                    _recentlyAddedTunnels.put(gatewayId, now);
                    _pastCapSinceLog++;
                    // Cadence on the wall clock, not the "now" this method carries: that
                    // reading is the router's estimated clock, what tunnel ages are
                    // measured against, and it moves in jumps - see logClockMs().
                    long rowNow = logClockMs();
                    if (rowDue(_pastCapRowMs, rowNow, PAST_CAP_LOG_INTERVAL_MS)) {
                        // The real gap since the last row, not the nominal window: rows
                        // are written when an acceptance arrives after the guard passes,
                        // so a pool that grazes its cap once a minute writes a row whose
                        // count covers more than the interval.
                        long window = rowWindowMs(_pastCapRowMs, rowNow,
                                                  PAST_CAP_LOG_INTERVAL_MS);
                        _pastCapRowMs = rowNow;
                        if (_log.shouldWarn())
                            _log.warn(pastCapLine(toString(), _pastCapSinceLog, window,
                                                  dying, usable, maxUsable));
                        _pastCapSinceLog = 0;
                    } else if (_log.shouldDebug()) {
                        _log.debug(toString() + " -> Accepted a build past the cap for " +
                                   "tunnels expiring soon" +
                                   "\n* Total since the last row: " + _pastCapSinceLog);
                    }
                    return true;
                }
                if (_log.shouldDebug()) {
                    // The builds still arriving behind this one. A pool at its ceiling
                    // with builds in flight is refusing the surplus it started while it
                    // had room - the only way to tell that waste from a pool that is
                    // simply being asked for more tunnels than it can hold.
                    _log.debug(capacityRow(toString(), usable, maxUsable, target, dying,
                                           getInProgressCount(), info));
                }
                return false;
            }
            return true;
        }
        _tunnels.add(info);
        _recentlyAddedTunnels.put(gatewayId, now);
        return true;
    }

    /**
     * <p>Usable tunnels whose remaining life ends inside the pre-build window - the
     * tunnels this pool is already replacing, and whose slots are about to be free.
     * <p>Counted at the door rather than read from the build pass's {@code
     * TunnelStats}, because the add happens on a build reply, up to a build flight
     * after that pass ran, and the pool may have lost or gained tunnels since.
     * <p>Caller must hold {@link #_tunnelsLock}.
     *
     * @param windowMs the pre-build window in ms, from {@link
     *                 #computePreBuildWindowMs(double)}
     * @param now current time in ms, from the router's clock
     * @return usable tunnels expiring inside the window, never negative
     * @since 0.9.72+
     */
    private int countDyingUsableTunnels(long windowMs, long now) {
        long until = now + Math.max(0, windowMs);
        int n = 0;
        for (TunnelInfo t : _tunnels) {
            long exp = t.getExpiration();
            if (exp > now && exp <= until && isUsableTunnel(t)) {
                n++;
            }
        }
        return n;
    }

    /**
     * <p>Reject re-adds of the same object (buildComplete called twice) and
     * different objects with the same gateway tunnel ID.
     *
     * @param info the tunnel about to be added
     * @param gatewayId its gateway tunnel ID, compared against the pool's
     * @return true if the tunnel is already in the pool
     */
    private boolean isDuplicateInPool(TunnelInfo info, TunnelId gatewayId) {
        if (_tunnels.contains(info)) {
            if (_log.shouldWarn()) {
                _log.warn(toString() + " -> Tunnel already in pool (identity), skipping add: " + info);
            }
            return true;
        }
        for (TunnelInfo existing : _tunnels) {
            TunnelId existingId = _settings.isInbound()
                ? existing.getReceiveTunnelId(0)
                : existing.getSendTunnelId(0);
            if (existingId.equals(gatewayId)) {
                if (_log.shouldWarn()) {
                    _log.warn(toString() + " -> Tunnel ID " + gatewayId + " already exists in pool, skipping add");
                }
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Count tunnels that are neither FAILED nor FAILING
     * (dead/dying must not block replacements).
     * <p>Package-visible so {@link TestJob} can ask the paired pool the same
     * question: a test round routed through a pool that has almost nothing to
     * route through is evidence about that pool, not about the tunnel under
     * test. Cheap enough for that - it walks one pool's tunnel set, at most
     * once per failed test round.
     *
     * @return how many pool tunnels could still carry traffic
     */
    int countUsableTunnels() {
        int usable = 0;
        for (TunnelInfo t : _tunnels) {
            if (isUsableTunnel(t)) {usable++;}
        }
        return usable;
    }

    /**
     * <p>Whether this tunnel still holds a slot the pool can put traffic on.
     * <p>One definition, used by every tally that decides how full a pool is: the
     * capacity ceiling the add path enforces, the deficit the build pass asks for,
     * and the urgency score that orders the build queue. They used to disagree -
     * the add path ignored {@link TunnelInfo#getTunnelFailed()} while the build
     * pass and the pool sweep both honoured it - so a tunnel the test rounds had
     * failed outright still filled a slot at the door: the build pass saw room,
     * started a build, and the add path refused the finished tunnel as "pool at
     * capacity, all tunnels GOOD". Measured live on 2026-12-24, 162 refused builds
     * a minute against 210 that reached the door at all.
     * <p>A FAILED or FAILING status and the outright-failed flag all mean the same
     * thing here: the tunnel is not carrying anything, and its slot is the one the
     * pool needs back. UNTESTED and TESTING tunnels do hold their slot - the test
     * round has to be able to score them - so they count as usable.
     * <p>Package-visible so {@link BuildExecutor} asks the same question with the
     * same answer.
     *
     * @param t the tunnel to classify, not null
     * @return true while the tunnel still holds a usable slot
     * @since 0.9.72+
     */
    static boolean isUsableTunnel(TunnelInfo t) {
        return !t.getTunnelFailed() && !t.getTestStatus().isUnusable();
    }

    /**
     * <p>The ceiling this pool enforces at its own door right now: how many usable
     * tunnels {@link #addTunnel(TunnelInfo)} will hold, from {@link
     * #maxPoolCapacity(int, double, int)} with this pool's current target, build
     * success and difficulty spare.
     * <p>Package-visible so {@link BuildExecutor}'s demand pass compares its own
     * count against the same number the add path will compare against. That pass
     * used to test the pool against its own target plus a hard-coded 2, a figure
     * that tracks neither the replacement buffer the build-success rate sets nor
     * the spare sustained timeouts earn, so the pass asked for builds the door then
     * refused.
     *
     * @return the pool's current capacity ceiling, never below 2
     * @since 0.9.72+
     */
    int getMaxUsableTunnels() {
        return maxPoolCapacity(getEffectiveTarget(), getBuildSuccessRate(), getDifficultySpare());
    }

    /**
     * <p>At capacity, swap the new tunnel in for the first replaceable one — a
     * tunnel the test rounds failed outright, a FAILED tunnel, or a FAILING one
     * in a non-server pool.  UNTESTED and TESTING tunnels keep their slot so
     * TestJob can score them. Replacing them before testing creates a
     * build→replace→build churn cycle where the pool never accumulates GOOD
     * tunnels.
     *
     * @param info the tunnel to swap in
     * @param gatewayId its gateway tunnel ID, recorded as recently added
     * @param now current time in ms
     * @param usable usable tunnels in the pool before the swap
     * @param maxUsable capacity ceiling that put the pool at capacity
     * @param target the ordinary active-count target, named in the replacement log
     * @return true if a tunnel was replaced, false if all tunnels are GOOD
     */
    private boolean replaceNonGoodTunnel(TunnelInfo info, TunnelId gatewayId, long now,
                                         int usable, int maxUsable, int target) {
        TunnelInfo replacee = findReplacee();
        if (replacee == null) {return false;}
        swapInReplacement(replacee, info, gatewayId, now);
        if (_log.shouldWarn()) {
            _log.warn(capReplacementRow(toString(), usable, maxUsable, target,
                                        replaceeReason(replacee),
                                        addedStatusSegment(info.getTestStatus())));
        }
        return true;
    }

    /**
     * <p>Find a tunnel that can be replaced: one the test rounds failed outright,
     * a FAILED tunnel, or a FAILING one in a non-server pool.  UNTESTED and
     * TESTING tunnels keep their slot so TestJob can score them; replacing them
     * before testing creates a build→replace→build churn cycle where the pool
     * never accumulates GOOD tunnels.
     * <p>The outright-failed flag is checked first and on its own. A tunnel can
     * carry a GOOD status from its last test round and still be flagged failed by
     * the accumulated round count, and every other tally in the pool already calls
     * that tunnel unusable - {@link #isUsableTunnel(TunnelInfo)} excludes it, so the pool
     * counts the slot as free and starts a replacement. If this walk then refused
     * it because its status read GOOD, the replacement would be built, reach the
     * door, and find nothing to displace.
     *
     * @return a tunnel that may be swapped out, or null if every tunnel is GOOD
     */
    private TunnelInfo findReplacee() {
        for (TunnelInfo t : _tunnels) {
            if (t.getTunnelFailed()) {return t;}
            TunnelTestStatus ts = t.getTestStatus();
            if (ts == TunnelTestStatus.GOOD) {continue;}
            if (isServerPool() && ts == TunnelTestStatus.FAILING) {continue;}
            if (ts == TunnelTestStatus.UNTESTED) {continue;}
            if (ts == TunnelTestStatus.TESTING) {continue;}
            return t;
        }
        return null;
    }

    /**
     * <p>Why a swapped-out tunnel was eligible, for the replacement row.
     * <p>The status alone is not enough: the flag that makes a GOOD-status tunnel
     * replaceable is not visible in it, and a row reading "Removed: Good" asks the
     * reader what was good about removing it.
     *
     * @param replacee the tunnel taken out of the pool
     * @return the reason, as prose with a capital first letter
     */
    static String replaceeReason(TunnelInfo replacee) {
        return replacee.getTunnelFailed() ? "Failed outright" : statusWords(replacee.getTestStatus());
    }

    /**
     * <p>A test status in words, for a row that names one.
     * <p>The enum's own name is a constant from the source, not a finding. The live
     * log wrote {@code Removed: TOO_SLOW * Added: UNTESTED} on 143 rows of one 7h
     * window, and an ALL-CAPS identifier makes the reader open the enum to learn
     * what the router decided. The words say it in the same number of columns.
     *
     * @param status the status to name, never null
     * @return the status in words, capitalized for a {@code key: value} segment,
     *         never null
     * @since 0.9.72+
     */
    static String statusWords(TunnelTestStatus status) {
        switch (status) {
            case UNTESTED:     return "Untested";
            case TESTING:      return "Still testing";
            case GOOD:         return "Good";
            case FAILING:      return "Failing its tests";
            case FAILED:       return "Failed its tests";
            case TOO_SLOW:     return "Too slow";
            case OVER_BUDGET:  return "Over the pool budget";
            default:           return status.toString();
        }
    }

    /**
     * <p>The replacement tunnel's status as a segment, or nothing at all.
     * <p>A tunnel swapped in at the cap has not been tested yet - that is the
     * normal state, and 164 of 164 live rows said so - so the segment repeated
     * the row's own subject, a replacement that has just happened. It is written
     * only when the replacement is in a state the reader would not expect.
     *
     * @param status the replacement tunnel's test status, never null
     * @return a {@code "Added: x"} segment, or null when there is nothing to add
     * @since 0.9.72+
     */
    static String addedStatusSegment(TunnelTestStatus status) {
        return status == TunnelTestStatus.UNTESTED ? null : "Added: " + statusWords(status);
    }

    /**
     * <p>The row for a replacement made at the pool's capacity ceiling.
     * <p>The three counts used to sit in one aside - usable 7, maximum 6, target 4 - a
     * parenthetical the reader has to unpack, written in the bracket form the console
     * linkifier reserves for hashes, and unlabelled enough that the pool's budget and the
     * number of tunnels in it could not be told apart. As segments they are the evidence for
     * the finding: usable equal to maximum is what "at the cap" means, and the target beside
     * them is what shows the pool is over its own budget rather than merely full - the case
     * the prune pass and this replacement keep producing together.
     *
     * @param pool the pool, as {@link #toString()} renders it
     * @param usable usable tunnels in the pool before the swap
     * @param maxUsable the capacity ceiling that put the pool at capacity
     * @param target the ordinary active-count target
     * @param removed why the swapped-out tunnel was eligible, from
     *                {@link #replaceeReason(TunnelInfo)}
     * @param addedSegment the replacement's status segment from
     *                     {@link #addedStatusSegment(TunnelTestStatus)}, null when
     *                     the replacement is in the expected untested state
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String capReplacementRow(String pool, int usable, int maxUsable, int target,
                                    String removed, String addedSegment) {
        return Log.packRow(pool + " -> Replaced a non-GOOD tunnel at the cap",
                           "Usable tunnels: " + usable,
                           "Maximum: " + maxUsable,
                           "Target: " + target,
                           "Removed: " + removed,
                           addedSegment);
    }

    /**
     * <p>Swap the replacement into the pool and record it as recently added.
     * Caller must hold _tunnelsLock.
     *
     * @param replacee the tunnel being swapped out
     * @param info the tunnel taking its slot
     * @param gatewayId info's gateway tunnel ID, recorded as recently added
     * @param now current time in ms
     */
    private void swapInReplacement(TunnelInfo replacee, TunnelInfo info, TunnelId gatewayId, long now) {
        _tunnels.remove(replacee);
        // The replacement path does not go through processRemovalStats(), so the
        // byte roll-up has to happen here or the replaced tunnel's traffic vanishes
        // from the pool's lifetime total.
        rollUpBytes(replacee);
        removeFromDispatcherAndExpiration(replacee);
        _tunnels.add(info);
        _recentlyAddedTunnels.put(gatewayId, now);
    }

    /**
     * <p>Credit a tunnel leaving the pool to the pool's lifetime byte totals.
     * <p>Call this exactly once per tunnel, after it has been taken out of
     * {@link #_tunnels}, so the live-tunnel sum in {@link #getLifetimeBytesIn()}
     * cannot count it a second time.
     *
     * @param info the tunnel leaving the pool
     */
    private void rollUpBytes(TunnelInfo info) {
        _lifetimeBytesIn.add(info.getProcessedBytesIn());
        _lifetimeBytesOut.add(info.getProcessedBytesOut());
    }

    /**
     * <p>Bytes received over this pool's tunnels since it started, including the
     * tunnels it has already replaced.
     *
     * @return the received bytes, never negative
     * @since 0.9.72+
     */
    public long getLifetimeBytesIn() {
        return _lifetimeBytesIn.sum() + liveBytes(true);
    }

    /**
     * <p>Bytes we sent over this pool's tunnels since it started, including the
     * tunnels it has already replaced.
     *
     * @return the sent bytes, never negative
     * @since 0.9.72+
     */
    public long getLifetimeBytesOut() {
        return _lifetimeBytesOut.sum() + liveBytes(false);
    }

    /**
     * <p>Record this pool's byte counters now, so the window between two of these
     * samples is a measured period rather than an assumed one. Called on the
     * router's coalesce interval by {@code CoalesceStatsEvent}, which is what makes
     * a rate available to a page that nobody had open beforehand - and what gives
     * this pool's own {@code [name] InBps}/{@code OutBps} stat its event, so a
     * destination's bandwidth shows up whether or not the pool happened to replace a
     * tunnel while nobody was looking.
     *
     * @since 0.9.72+
     */
    public void sampleByteRates() {
        long now = _context.clock().now();
        long in = getLifetimeBytesIn();
        long out = getLifetimeBytesOut();
        _byteRates.sample(now, in, out);
        // One walk of the tunnels feeds both: the ring for a page that asks later, and
        // the stat event for the graph that is drawn from it.
        recordByteRate(now, in, out);
    }

    /**
     * <p>What this pool moved per second over a recent window, measured between the
     * samples {@link #sampleByteRates()} left behind. The window is the requested
     * period where the samples cover it, and the span they do cover where they do
     * not, so a pool that just started reports its own short history rather than a
     * figure divided by time it did not exist for.
     *
     * @param inbound true for the bytes taken off the pool's tunnels, false for the
     *                bytes put onto them
     * @param period the window to measure over, in ms
     * @return the bytes per second, 0 while the pool has too few samples to measure
     *         or moved nothing inside the window
     * @since 0.9.72+
     */
    public long getBytesPerSecond(boolean inbound, long period) {
        return _byteRates.bytesPerSecond(inbound, period);
    }

    /**
     * <p>Sum one direction of the byte counters of the tunnels in the pool right
     * now.
     *
     * @param inbound true to sum received bytes, false to sum sent bytes
     * @return the bytes carried by the current tunnels
     */
    private long liveBytes(boolean inbound) {
        _tunnelsLock.lock();
        try {
            long rv = 0;
            for (TunnelInfo info : _tunnels) {
                rv += inbound ? info.getProcessedBytesIn() : info.getProcessedBytesOut();
            }
            return rv;
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Publish a freshly-built LeaseSet, bypassing the refresh throttle when
     * the pool is nearly empty AND the published LeaseSet is missing or
     * expiring soon. The first replacement tunnel must be published
     * immediately so clients can reconnect.  Never bypass on pool size
     * alone: with a current LeaseSet, requesting on every build would
     * create a requestLeaseSet storm.
     *
     * @param info the tunnel just added; a short-lived one is not published
     * @param ls the freshly built LeaseSet, or null if none was built
     * @param now current time in ms
     */
    private void publishLeaseSetIfNeeded(TunnelInfo info, LeaseSet ls, long now) {
        if (info.getExpiration() <= now + 60L * 1000 || ls == null) {return;}
        // Check if we already have a published LeaseSet in NetDB
        Hash destHash = _settings.getDestination();
        LeaseSet publishedLS = _context.netDb().lookupLeaseSetLocally(destHash);
        boolean hasPublishedLS = publishedLS != null;

        // NetDB null right after a publish is async store, not a missing LS —
        // re-requesting on every tunnel add storms the client.
        if (shouldSkipAsyncPublish(hasPublishedLS, _lastRefreshTime, now,
                                   getRefreshThrottle(_context))) {
            return;
        }

        boolean lsExpiringSoon = hasPublishedLS &&
                                 publishedLS.getEarliestLeaseDate() - now < getRefreshThrottle(_context);
        if (!hasPublishedLS || now - _lastRefreshTime >= getRefreshThrottle(_context) ||
            (getActiveTunnelCount() <= 1 && lsExpiringSoon)) {
            _lastRefreshTime = now;
            requestLeaseSet(ls);
            pruneNonPublishedTunnels(ls);
        }
    }


    /**
     * <p>Expire all zero-hop tunnels in this pool immediately. Called when a
     * multi-hop tunnel joins an exploratory pool: the zero-hop fallbacks
     * were bootstrap placeholders, and a real replacement supersedes them.
     * Setting expiration to now routes them through normal removal, which
     * keeps LeaseSet lifecycle (refresh + grace) intact.
     */
    private void expireZeroHopFallbacks() {
        _tunnelsLock.lock();
        try {
            boolean changed = false;
            for (TunnelInfo ti : _tunnels) {
                if (ti.getLength() <= 1) {
                    ti.setExpiration(_context.clock().now());
                    changed = true;
                }
            }
            if (changed && _log.shouldInfo()) {
                _log.info(toString() + " -> Zero-hop bootstrap fallbacks expired (replaced by multi-hop tunnel)");
            }
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Remove a tunnel from the pool.
     * @param info the tunnel to remove
     */
    void removeTunnel(TunnelInfo info) {
        _tunnelsLock.lock();
        try {
            boolean removed = _tunnels.remove(info);
            if (!removed) {return;}
        } finally {_tunnelsLock.unlock();}

        if (_log.shouldDebug()) {_log.debug(toString() + " -> Removing tunnel " + info);}

        // Stamp removal before ensure so the next throttle check sees a
        // liveness signal and uses the short floor instead of the 15s gate.
        _lastRemovalTime = _context.clock().now();

        // Do NOT cancel the ExpireJob here.  The 2-phase ExpireJob lifecycle
        // must complete: Phase 1 (pool removal + LS refresh) has already run
        // or will run, and Phase 2 (dispatcher removal) fires 10 min later
        // (LEASESET_GRACE_PERIOD).  Canceling the ExpireJob here would leave
        // the tunnel orphaned in the dispatcher without proper lifecycle
        // management, and would yank the tunnel from the LS before clients
        // with cached LSes have had time to transition.  The ExpireJob entry
        // is cleaned up naturally when Phase 2 fires.

        _manager.tunnelFailed();
        processRemovalStats(Collections.singletonList(info));
        if (_alive) {
            // Invalidate cached LeaseSet — it may reference the tunnel we just
            // removed.  Without this, refreshLeaseSet(true) returns the stale
            // cache for up to 5 minutes, publishing a LS with ghost tunnels.
            _cachedLeaseSet = null;
            // Proactively build replacements when valid tunnel count falls below target.
            // This catches all removal paths (expiry, failure, manual) and prevents
            // the pool from draining to zero.
            ensureSufficientTunnels();
            if (isServerPool()) {
                // Let the 5s throttle batch rapid removals rather than
                // publishing a new LeaseSet on every single removal.
                refreshLeaseSet(false);
            }
        }

        if (size() <= 0 && !isAlive()) {
            // this calls both our shutdown() and the other one (inbound/outbound)
            // This is racy - see TunnelPoolManager
            _manager.removeTunnels(_settings.getDestination());
        }
    }

    /**
     * <p>Synchronous tunnel removal for use during recovery or critical situations.
     * This removes the tunnel and ensures a new LeaseSet is published BEFORE returning,
     * preventing client connection failures during recovery.
     *
     * @param info tunnel to remove
     * @return true if removed and LeaseSet republished, false otherwise
     * @since 0.9.68+
     */
    boolean removeTunnelSynchronous(TunnelInfo info) {
        if (_log.shouldDebug()) {_log.debug(toString() + " -> Synchronous tunnel removal " + info);}

        LeaseSet ls = null;
        int remaining = 0;
        boolean removed = false;

        _tunnelsLock.lock();
        try {
            if (_tunnels.remove(info)) {
                removed = true;
            }
            remaining = _tunnels.size();

            ls = rebuildLeaseSetForServerPool();
        } finally {_tunnelsLock.unlock();}

        if (removed) {
            _lastRemovalTime = _context.clock().now();
            _manager.tunnelFailed();
            processRemovalStats(Collections.singletonList(info));
        }

        republishAfterSynchronousRemoval(ls, remaining);

        if (removed && _log.shouldDebug()) {
            _log.debug(toString() + " -> Synchronous tunnel removal complete, LeaseSet republished");
        }
        if (removed) {
            ensureSufficientTunnels();
        }

        return removed;
    }

    /**
     * <p>Build a fresh LeaseSet from the surviving tunnels after a removal.
     * Caller must hold _tunnelsLock.
     *
     * @return the rebuilt LeaseSet, or null when there are no leases
     */
    private LeaseSet rebuildLeaseSetForServerPool() {
        if (isServerPool()) {
            List<TunnelInfo> tunnelsCopy = new ArrayList<>(_tunnels);
            return buildNewLeaseSetFromTunnels(tunnelsCopy, true, false, null,
                                               LEASE_MIN_REMAINING_MS);
        }
        return null;
    }

    /**
     * <p>Republish the rebuilt LeaseSet, or fall back to a fresh build when no
     * LeaseSet could be built.
     *
     * @param ls the rebuilt LeaseSet, or null when none could be built
     * @param remaining tunnels left in the pool, named in the warning
     */
    private void republishAfterSynchronousRemoval(LeaseSet ls, int remaining) {
        if (_alive && isServerPool()) {
            if (ls != null) {
                requestLeaseSet(ls, true);
            } else {
                if (_log.shouldWarn()) {
                    _log.warn(toString() + " -> Unable to build LeaseSet on sync removal (" + remaining + " remaining)");
                }
                buildFallback();
            }
        }
    }

    /**
     * <p>Remove any zero-hop bootstrap tunnels from the pool.
     * Only removes tunnels with getLength() &lt;= 1 when the pool is configured
     * for &gt;0 hops.  Caller must hold _tunnelsLock.
     */
    private void pruneZeroHopTunnels() {
        Iterator<TunnelInfo> iter = _tunnels.iterator();
        while (iter.hasNext()) {
            TunnelInfo t = iter.next();
            if (t.getLength() <= 1) {
                if (_log.shouldInfo()) {
                    _log.info(toString() + " -> Removing bootstrap zero-hop tunnel " + t);
                }
                removeFromDispatcherAndExpiration(t);
                iter.remove();
            }
        }
    }

    /**
     * <p>Remove a tunnel config from the dispatcher and the expiration queue, in
     * that order. remove() owns the bandwidth accounting and ignores a config
     * that was never joined, so zero-hop tunnels are safe here. Cancelling only
     * the expiry job leaves the dispatcher holding the config, and with it the
     * whole hop object graph, for the life of the router.
     *
     * @param info the tunnel being dropped; anything not a pool config is ignored
     */
    private void removeFromDispatcherAndExpiration(TunnelInfo info) {
        if (info instanceof PooledTunnelCreatorConfig) {
            PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
            _context.tunnelDispatcher().remove(cfg);
            ExpireJob.removeFromExpiration(cfg);
        }
    }

    /**
     * <p>Build a LeaseSet from a list of tunnels.
     * <p>
     * This is the single canonical LeaseSet construction path for this pool;
     * all callers (periodic republish and synchronous tunnel removal) build
     * their LeaseSet here so the inclusion rules stay consistent.
     * <p>
     * Rules:
     * <ul>
     * <li>FAILED tunnels are never included.</li>
     * <li>GOOD tunnels are preferred; when the set comes out short it is topped
     *     up with untested tunnels, then with tunnels whose test round was
     *     excused without an answer — see {@link #topUpLeaseTunnels}.</li>
     * <li>Tunnels expiring within 2 minutes are excluded — the LeaseSet must
     *     propagate through the floodfill network before the lease expires.</li>
     * <li>Zero-hop tunnels (length &le; 1) are only included when the pool is
     *     expressly configured for zero hops (length 0).  Bootstrap and build
     * stress overrides must never expose the router directly in a LeaseSet.</li>
     * <li>When no GOOD tunnel has ever been published, publication is deferred
     *     rather than falling back to degraded tunnels.</li>
     * </ul>
     *
     * @param tunnels list of tunnels to build from; the caller must not modify it concurrently
     * @param isServerPool whether this is an inbound non-exploratory pool
     * @param rotateForPropagation if true, rotate out the oldest lease when its
     *                             end time matches the previous publication's earliest end time, so
     *                             floodfill peers see wasNew=true and re-flood the LeaseSet
     * @param rotatedOut if rotation removed a tunnel from the LeaseSet, filled
     *                   with that tunnel, otherwise empty; may be null when rotation is
     *                   not needed
     * @param leaseFloorMs how much life a tunnel must have left to be advertised;
     *                     {@link #LEASE_MIN_REMAINING_MS} on every normal path,
     *                     lowered to {@link #EMERGENCY_LEASE_MIN_REMAINING_MS} by an
     *                     emergency mint that would otherwise advertise nothing
     * @return LeaseSet or null if not enough tunnels
     */
    private LeaseSet buildNewLeaseSetFromTunnels(List<TunnelInfo> tunnels, boolean isServerPool,
                                                 boolean rotateForPropagation, List<TunnelInfo> rotatedOut,
                                                 long leaseFloorMs) {
        long now = _context.clock().now();
        int wanted = Math.min(_settings.getQuantity(), LeaseSet.MAX_LEASES);

        // Exclude tunnels expiring within the floor — gives the LeaseSet time to
        // propagate through the floodfill network before the lease expires.
        long expireAfter = now + leaseFloorMs;

        boolean hasGood = hasGoodTunnel(tunnels, expireAfter);
        LeaseTunnels selection = collectLeaseTunnels(tunnels, expireAfter, hasGood, now);

        // Sort by quality — freshest first, then lowest latency, then fewest
        // failures — so the LeaseSet holds the best tunnels available.
        Collections.sort(selection.good, QUALITY_COMPARATOR);
        List<TunnelInfo> goodTunnels = selection.good;
        int wantedLeases = wanted - (selection.zeroHop != null ? 1 : 0);
        if (goodTunnels.size() > wantedLeases) {
            // More GOOD tunnels than the set can advertise. Keep advertising the
            // leases a peer may already be routing to, and let a fresh build take
            // a place only when the tunnel behind an advertised lease is gone -
            // see preferAdvertisedTunnels().
            preferAdvertisedTunnels(goodTunnels, _cachedLeaseSet);
            goodTunnels = new ArrayList<>(goodTunnels.subList(0, wantedLeases));
        } else if (goodTunnels.size() < wantedLeases) {
            goodTunnels = topUpLeaseTunnels(goodTunnels, tunnels, expireAfter, wantedLeases,
                                            hasGood, selection.rejected);
        }

        TreeSet<Lease> leases = buildLeases(goodTunnels, selection.zeroHop);
        // A lease count below the tunnels that went in means the set threw one away, which is a
        // bug and not a supply problem. The shortfall below logs the two identically, so without
        // this a set that silently collapsed to one lease looked exactly like a pool starved of
        // tunnels - which is how a whole LeaseSet went out carrying one tunnel.
        int contributed = goodTunnels.size() + (selection.zeroHop != null ? 1 : 0);
        if (leases.size() < contributed && _log.shouldWarn()) {
            _log.warn(Log.packRow(toString() +
                                   " -> BUG: A lease was dropped during LeaseSet assembly",
                                   "Leases kept: " + leases.size() + " of " + contributed + " tunnels"));
        }
        if (!leases.isEmpty()) {
            _hasGoodLeaseSet = true;
        }

        if (leases.isEmpty()) {
            // If we've never published a LeaseSet with GOOD tunnels, don't
            // fall back to degraded tunnels — wait for a test cycle to complete.
            if (!_hasGoodLeaseSet) {
                if (_log.shouldInfo()) {
                    _log.info(toString() + " -> Deferring LeaseSet publication * Reason: No GOOD tunnels yet");
                }
                return null;
            }
            TunnelInfo fallback = addDegradedFallbackLease(leases, tunnels, isServerPool);
            if (fallback != null) {
                // Same correction as the top-up: the fallback tunnel is one the
                // collection pass turned away and counted under its reason.
                unrejectTunnel(selection.rejected, fallback, hasGood, expireAfter);
            }
        }
        // Rotate out the oldest lease if it matches the previous publish's
        // earliest end time.  This gives each republished LeaseSet a different
        // earliest lease end time, so floodfill peers see wasNew=true and
        // propagate the LS onward.  Without this, a stable tunnel set produces
        // the same earliest end time every build, and the floodfill never
        // re-floods the LS — it slowly fades from the network.
        if (rotateForPropagation) {
            rotateOldestLeaseForPropagation(leases, tunnels, rotatedOut, wanted);
            if (!rotatedOut.isEmpty()) {
                // Rotation is a reason the set came out short like any other, and
                // it is the one reason the pool chose for itself.
                selection.rejected.merge(LeaseRejection.ROTATED, rotatedOut.size(), Integer::sum);
            }
        }

        // A mint at the normal floor publishes leases, not tunnels, and the set's
        // advertised lifetime is the shortest lease inside it — the date the
        // publication cycle is driven off. Filling the target from a churning
        // tunnel set therefore advertises the pool's worst tunnel. An emergency
        // mint is exempt: it exists to keep a lapsing destination reachable at
        // all, and a short lease beats nothing. See LEASE_ADVERTISED_MIN_MS.
        if (leaseFloorMs >= LEASE_MIN_REMAINING_MS && !leases.isEmpty()) {
            int minimum = advertisedLeaseMinimum(wanted);
            long shortest = leases.last().getEndTime();
            int withheld = withholdShortLivedLeases(leases, now, LEASE_ADVERTISED_MIN_MS, minimum);
            if (withheld > 0) {
                selection.rejected.merge(LeaseRejection.SHORT_LIFE, withheld, Integer::sum);
                if (_log.shouldInfo()) {
                    _log.infoThrottled("pool-lease-trim-" + toString(),
                                       toString() + " -> Withholding short-lived leases,"
                                       + " publishing " + leases.size() + " of " + wanted +
                                       " leases" +
                                       "\n* Shortest lease withheld: " +
                                       DataHelper.formatDuration(Math.max(shortest - now, 0)) +
                                       " * Floor: " + DataHelper.formatDuration(LEASE_ADVERTISED_MIN_MS) +
                                       " * Minimum leases: " + minimum);
                }
            } else {
                // The window this pool is working to, not the base constant: a
                // pool whose builds are timing out starts replacements up to twice
                // as far ahead, and a lease inside that window has had a
                // replacement building against it for longer than the base window
                // suggests. The row printed 3m either way.
                long rebuildWindow = computePreBuildWindowMs(getBuildTimeoutRate());
                if (publishedSetNeedsRebuild(publishedSetLapsesInsideRebuildWindow(shortest, now,
                                                                                   rebuildWindow),
                                              getInProgressCount())) {
                    // Nothing could be withheld and nothing is being built - the pool
                    // is at its target, every lease is short, and the shortest dies
                    // with no replacement on the way. Say so: the pool, not the trim,
                    // is what is advertising the short lifetime. A short lease with a
                    // replacement building is the ordinary mid-life state, and stays
                    // unreported.
                    if (_log.shouldInfo()) {
                        _log.infoThrottled("pool-lease-short-" + toString(),
                                           toString() + " -> Published leases lapse before the pool" +
                                           " replaces them" +
                                           "\n* Shortest lease: " +
                                           DataHelper.formatDuration(Math.max(shortest - now, 0)) +
                                           " * Rebuild window: " +
                                           DataHelper.formatDuration(rebuildWindow) +
                                           " * Leases: " + leases.size());
                    }
                }
            }
        }

        return finalizeLeaseSet(leases, wanted, now, selection.rejected, tunnels.size());
    }

    /**
     * <p>Move the tunnels whose leases the last published LeaseSet already
     * advertises to the front of a quality-ordered candidate list, keeping the
     * quality order inside each group.
     * <p>{@link #QUALITY_COMPARATOR} puts the freshest tunnel first, so whenever a
     * pool holds more GOOD tunnels than its LeaseSet target, every successful build
     * evicts the oldest advertised lease and the mint advertises a set with one more
     * new lease in it than it needed to. A peer holding the previous copy is then
     * routing its replies to a tunnel this pool has stopped advertising, and a
     * handshake in flight loses its reply path. Measured on a live router over 15
     * minutes: 851 client-tunnel build timeouts pushed replacement builds into pools
     * already above target (7 tunnels against a target of 4), the advertised lease
     * set of one pool turned over seven times, 684 outbound messages carried a
     * LeaseSet its destination had never acknowledged, and 14 connects to one
     * destination failed with no SYN acknowledged.
     * <p>Upstream pays no such cost for the same ordering: its lease comparator also
     * keeps the latest-dated leases, but it retires a tunnel only at natural expiry,
     * so a lease is dropped exactly when the tunnel behind it dies. Continuity is
     * what makes ordering by freshness safe rather than self-inflicted churn.
     * <p>This does not freeze the set. The eligibility floor already drops a tunnel
     * inside {@link #LEASE_MIN_REMAINING_MS} of its expiry, so an advertised lease
     * still ages out on schedule and the earliest lease still advances - which is
     * what the republish schedule and the floodfill's "is this newer" test read.
     * Quality still decides among the tunnels that are not already advertised, and a
     * published tunnel that fails a gate anywhere else is still replaced.
     * <p>Package-visible and static so the rule can be pinned without a pool.
     *
     * @param ordered the quality-ordered GOOD candidates, reordered in place
     * @param advertised the LeaseSet this pool last built, or null when it has never
     *                   published one - no continuity preference then
     * @since 0.9.72+
     */
    static void preferAdvertisedTunnels(List<TunnelInfo> ordered, LeaseSet advertised) {
        if (ordered.size() < 2 || advertised == null) {return;}
        Set<TunnelId> live = advertisedTunnelIds(advertised);
        if (live.isEmpty()) {return;}
        // A stable sort keeps the relative order of elements the comparator calls
        // equal, so the quality order survives inside each of the two groups.
        Collections.sort(ordered, (a, b) -> Integer.compare(continuityRank(a, live),
                                                            continuityRank(b, live)));
    }

    /**
     * <p>The hop-0 receive tunnel ids the advertised LeaseSet routes replies to - the
     * identity a candidate tunnel must match to count as already advertised. Same
     * pair of fields {@link #buildLeaseFromTunnel(TunnelInfo)} writes a lease from.
     *
     * @param advertised the LeaseSet to read, non-null
     * @return the ids of its leases, never null and empty when no lease carries one
     * @since 0.9.72+
     */
    private static Set<TunnelId> advertisedTunnelIds(LeaseSet advertised) {
        int count = advertised.getLeaseCount();
        Set<TunnelId> ids = new HashSet<>(count * 2 + 1);
        for (int i = 0; i < count; i++) {
            Lease lease = advertised.getLease(i);
            if (lease != null && lease.getTunnelId() != null) {ids.add(lease.getTunnelId());}
        }
        return ids;
    }

    /**
     * <p>Continuity rank of a candidate for {@link #preferAdvertisedTunnels}: 0 when
     * the last published LeaseSet carries a lease for it, 1 when it does not.
     *
     * @param tunnel the candidate to rank
     * @param advertised the hop-0 receive ids of the last published set
     * @return 0 to keep this tunnel advertised, 1 to rank it behind the ones already
     *         advertised
     * @since 0.9.72+
     */
    private static int continuityRank(TunnelInfo tunnel, Set<TunnelId> advertised) {
        TunnelId id = tunnel.getReceiveTunnelId(0);
        return id != null && advertised.contains(id) ? 0 : 1;
    }

    /**
     * <p>Drop the shortest-dated leases from a set about to be published, so the
     * advertised lifetime of the set is not set by the pool's worst tunnel.
     * <p>The set is ordered longest-dated first, so the tail is the shortest
     * lease and each drop raises the set's advertised lifetime. Dropping stops at
     * the pool's lease target however short the remaining leases are - see
     * {@link #advertisedLeaseMinimum(int)} - because the leases a peer picks
     * between are the routes it has, and a thin set still answers a lookup while
     * an empty one answers nothing.
     *
     * @param leases the leases assembled for the set, trimmed in place
     * @param now the mint's time in ms
     * @param advertisedMinMs the least life a published lease may have
     * @param minimumLeases how many leases must survive the trim
     * @return how many leases were withheld
     * @since 0.9.72+
     */
    static int withholdShortLivedLeases(TreeSet<Lease> leases, long now, long advertisedMinMs,
                                        int minimumLeases) {
        int withheld = 0;
        while (!leases.isEmpty() &&
               shouldWithholdLease(leases.last().getEndTime(), now, advertisedMinMs,
                                   leases.size(), minimumLeases)) {
            leases.pollLast();
            withheld++;
        }
        return withheld;
    }

    /**
     * <p>Pure decision: is this lease short enough to withhold from the published set?
     *
     * @param leaseEndMs when the lease stops routing
     * @param now the mint's time in ms
     * @param advertisedMinMs the least life a published lease may have
     * @param leaseCount how many leases the set would publish without this trim
     * @param minimumLeases how many leases must survive the trim
     * @return true if the lease ends inside the floor and the set can spare it
     * @since 0.9.72+
     */
    static boolean shouldWithholdLease(long leaseEndMs, long now, long advertisedMinMs,
                                       int leaseCount, int minimumLeases) {
        return leaseCount > minimumLeases && leaseEndMs < now + advertisedMinMs;
    }

    /**
     * <p>Whether any tunnel in the list is GOOD and expiring after the
     * propagation deadline — gates the UNTESTED fallback.
     *
     * @param tunnels the candidate tunnels
     * @param expireAfter the earliest expiration a tunnel may have to count
     * @return true if at least one GOOD tunnel can still be advertised
     */
    private boolean hasGoodTunnel(List<TunnelInfo> tunnels, long expireAfter) {
        for (TunnelInfo t : tunnels) {
            if (!t.getTunnelFailed() && t.getTestStatus() == TunnelTestStatus.GOOD &&
                t.getExpiration() > expireAfter) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Selected tunnels for a LeaseSet build: the quality-sorted GOOD (or
     * fallback UNTESTED) tunnels and the single best zero-hop tunnel.
     */
    private static class LeaseTunnels {
        /** <p>The tunnels chosen for the lease set. */
        final List<TunnelInfo> good;
        /** <p>A zero-hop tunnel, used only if the good list is short. */
        final TunnelInfo zeroHop;
        /**
         * <p>How many tunnels each reason turned away, so a short LeaseSet can
         * say why it is short rather than only that it is.
         */
        final Map<LeaseRejection, Integer> rejected;
        /**
         * <p>Holds the tunnels picked for a lease set.
         *
         * @param good the chosen tunnels
         * @param zeroHop the fallback zero-hop tunnel
         * @param rejected how many tunnels each reason turned away, keyed by
         *                 reason and never null
         */
        LeaseTunnels(List<TunnelInfo> good, TunnelInfo zeroHop, Map<LeaseRejection, Integer> rejected) {
            this.good = good;
            this.zeroHop = zeroHop;
            this.rejected = rejected;
        }
    }

    /**
     * <p>Why a tunnel sitting in the pool was not offered as a LeaseSet lease.
     * <p>The shortfall warning used to report only how few leases the set
     * carried, so a pool holding eight sound tunnels and publishing three
     * read exactly like a pool holding three tunnels. Naming the reason is
     * what separates a supply problem — the pool cannot build enough tunnels —
     * from an eligibility problem — it has tunnels it cannot advertise. Those
     * two need opposite fixes, and the old line could not tell them apart.
     * @since 0.9.72+
     */
    enum LeaseRejection {
        /** <p>Marked failed, so it is published only as the emergency fallback lease. */
        FAILED("Failed"),
        /** <p>Test status is not GOOD, and a GOOD tunnel is available to publish instead. */
        NOT_GOOD("Not GOOD"),
        /** <p>No transport session to the local hop, so nothing can arrive through it. */
        NO_SESSION("No session"),
        /** <p>Expires inside the propagation deadline, so its lease would lapse first. */
        NEAR_EXPIRY("Expiring"),
        /**
         * <p>Built, but its lease would end inside {@link #LEASE_ADVERTISED_MIN_MS},
         * so publishing it would shorten the whole set's advertised lifetime.
         */
        SHORT_LIFE("Short life"),
        /** <p>Has no inbound gateway or receive tunnel id to advertise. */
        NO_GATEWAY("No gateway"),
        /** <p>Zero-hop, and the pool is not configured to expose the router directly. */
        ZERO_HOP("Zero-hop"),
        /** <p>Swapped out of the set so floodfill peers see a new earliest lease date. */
        ROTATED("Rotated");

        /** <p>The prose label the shortfall tally prints for this reason. */
        private final String _label;

        /**
         * <p>Binds this reason to the words the shortfall tally prints for it.
         *
         * @param label the prose label to print for this reason
         */
        LeaseRejection(String label) {
            _label = label;
        }

        /**
         * <p>The prose label for this reason, as the shortfall tally prints it —
         * words a reader at 3am can parse, not the enum name.
         *
         * @return the label to print
         */
        String label() {
            return _label;
        }
    }

    /**
     * <p>Select the tunnels that qualify for a LeaseSet: GOOD tunnels (or
     * UNTESTED fallback when no GOOD exists. Fully built and functional,
     * just not yet verified), expiring after the propagation deadline, with
     * the single best zero-hop tunnel kept separately.  Zero-hop tunnels
     * are only kept when the pool expressly allows them; bootstrap, build-
     * stress, and collapse overrides must never expose the router directly.
     * <p>A tunnel whose local transport session has been gone past the health
     * grace is held back last, not first: its lease is the one thing a peer can
     * still be sending into, and a peer chooses one lease at random, so a dead
     * lease in a set that has a live one costs connects rather than buying
     * redundancy. So the hold-back runs whenever the set already has a live
     * lease, and only a set with none advertises a session-lost tunnel at all.
     *
     * @param tunnels the pool's tunnels
     * @param expireAfter the earliest expiration a tunnel may have to be advertised
     * @param hasGoodTunnel whether the pool holds a GOOD tunnel, which decides
     *                      whether UNTESTED tunnels qualify
     * @param now current time in ms, for the session-loss grace
     * @return the tunnels to build the LeaseSet from, never null
     */
    private LeaseTunnels collectLeaseTunnels(List<TunnelInfo> tunnels, long expireAfter,
                                             boolean hasGoodTunnel, long now) {
        TunnelInfo zeroHopTunnel = null;
        List<TunnelInfo> goodTunnels = new ArrayList<>();
        List<TunnelInfo> sessionLost = new ArrayList<>();
        Map<LeaseRejection, Integer> rejected = new EnumMap<>(LeaseRejection.class);
        for (TunnelInfo tunnel : tunnels) {
            LeaseRejection why = leaseRejection(tunnel, hasGoodTunnel, expireAfter);
            if (why != null) {
                rejected.merge(why, 1, Integer::sum);
                continue;
            }
            if (tunnel.getLength() <= 1) {
                if (!_settings.getAllowZeroHop()) {
                    rejected.merge(LeaseRejection.ZERO_HOP, 1, Integer::sum);
                    continue;
                }
                // Being superseded by a later-expiring zero-hop tunnel is not a
                // rejection - the pool still advertises one of the pair.
                if (!replaceZeroHopCandidate(zeroHopTunnel, tunnel)) {continue;}
                zeroHopTunnel = tunnel;
                continue;
            }
            if (!hasInboundGateway(tunnel)) {
                rejected.merge(LeaseRejection.NO_GATEWAY, 1, Integer::sum);
                continue;
            }
            // Held aside rather than rejected: whether the lease is worth
            // withholding depends on how many live leases the set already has.
            // Two facts say a lease cannot carry a visitor's bytes, and the recorded
            // one alone is not enough - the stamp only exists once a health walk has
            // seen the session go, so a hop whose session died between walks, or a
            // tunnel that has never been walked, is published as if it worked.
            if (holdsLeaseForUnreachableGateway(leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS),
                                                leaseGatewayReachable(tunnel))) {
                sessionLost.add(tunnel);
                continue;
            }
            goodTunnels.add(tunnel);
        }
        if (!sessionLost.isEmpty()) {
            if (withholdDeadLease(goodTunnels.size())) {
                rejected.merge(LeaseRejection.NO_SESSION, sessionLost.size(), Integer::sum);
                _context.statManager().addRateData(STAT_LEASESET_NO_SESSION, sessionLost.size());
            } else {
                // Below the minimum the choice is between a lease that may not
                // deliver and a destination almost nobody can reach at all.
                goodTunnels.addAll(sessionLost);
            }
        }
        return new LeaseTunnels(goodTunnels, zeroHopTunnel, rejected);
    }

    /**
     * <p>Pure decision: hold this candidate lease aside because its gateway cannot
     * carry a visitor's bytes?
     * <p>Two independent facts say so and either is enough. The pool's recorded
     * session-loss stamp says a health walk saw the session go. The live check says
     * we hold no transport session to that gateway right now - which is the fact the
     * stamp is a lagging record of, and the only one available for a tunnel that has
     * never been walked or whose hop died between walks.
     * <p>Holding is not dropping. The caller withholds a lease only while the set has
     * at least one lease whose gateway is reachable, so a pool whose every hop is
     * session-less still advertises what it has - a destination that may be reachable
     * beats one that certainly is not.
     * <p>Measured on a live router on 2026-12-22 over 35 minutes: 51 published leases
     * named a gateway this router had no session to, and 10 rows in 14 minutes dropped
     * an already-advertised tunnel for exactly that reason - the pool found out after
     * the network had been told.
     *
     * @param recordedLost the pool's session-loss stamp for this tunnel has aged past
     *                     {@link #LOST_SESSION_GRACE_MS}
     * @param gatewayEstablished this router currently holds a transport session to the
     *                           lease's gateway
     * @return true to hold the lease aside while a reachable lease exists
     * @since 0.9.72+
     */
    static boolean holdsLeaseForUnreachableGateway(boolean recordedLost, boolean gatewayEstablished) {
        return recordedLost || !gatewayEstablished;
    }

    /**
     * <p>Why the tunnel may not be a LeaseSet lease, or null when it may: not
     * failed, GOOD (or UNTESTED when no GOOD exists), and expiring after the
     * propagation deadline.
     * <p>Split out of the boolean the collection path used to call so the
     * shortfall warning can count the reasons rather than only the result.
     * The checks run in the same order that boolean short-circuited in, so
     * the reason reported for a tunnel that fails several is the first one
     * that would have turned it away.
     *
     * @param tunnel the tunnel to test
     * @param hasGoodTunnel whether the pool holds a GOOD tunnel, which decides
     *                      whether an UNTESTED tunnel qualifies
     * @param expireAfter the earliest expiration the tunnel may have to qualify
     * @return the reason to withhold the tunnel, null to advertise it
     * @since 0.9.72+
     */
    static LeaseRejection leaseRejection(TunnelInfo tunnel, boolean hasGoodTunnel, long expireAfter) {
        if (tunnel.getTunnelFailed()) {return LeaseRejection.FAILED;}
        if (tunnel.getTestStatus() != TunnelTestStatus.GOOD &&
            (hasGoodTunnel || tunnel.getTestStatus() != TunnelTestStatus.UNTESTED)) {
            return LeaseRejection.NOT_GOOD;
        }
        if (tunnel.getExpiration() <= expireAfter) {return LeaseRejection.NEAR_EXPIRY;}
        return null;
    }

    /**
     * <p>Take a tunnel out of the rejection tally because the assembled LeaseSet
     * publishes it after all.
     * <p>The tally counts tunnels the pool turned away, and two paths publish a
     * tunnel the collection pass had already counted: the traffic-proven top-up,
     * and the emergency degraded fallback. Without this the shortfall line
     * reports the same tunnel twice - once inside "Have N" and once under the
     * reason that withheld it - and the arithmetic that lets a reader check the
     * tally stops adding up.
     *
     * @param rejected the tally to correct, keyed by reason
     * @param tunnel the tunnel the set published anyway
     * @param hasGoodTunnel whether the pool holds a GOOD tunnel, as the
     *                      collection pass saw it
     * @param expireAfter the propagation deadline, as the collection pass saw it
     * @since 0.9.72+
     */
    static void unrejectTunnel(Map<LeaseRejection, Integer> rejected, TunnelInfo tunnel,
                               boolean hasGoodTunnel, long expireAfter) {
        LeaseRejection why = leaseRejection(tunnel, hasGoodTunnel, expireAfter);
        if (why == null) {return;}
        Integer left = rejected.get(why);
        if (left == null) {return;}
        if (left > 1) {rejected.put(why, left - 1);}
        else {rejected.remove(why);}
    }

    /**
     * <p>Tunnels that have verified delivering real inbound data recently.
     * Inbound delivery through InboundEndpointProcessor is end-to-end proof the
     * tunnel works, so these are safe to publish as leases even though they never
     * passed an explicit TestJob.  They top up the configured LeaseSet target when
     * GOOD tunnels alone don't fill it, keeping a hosted destination reachable
     * instead of exposing a thin LeaseSet.  Inbound-only: dispatcing bytes outbound
     * proves only that the gateway accepted them, not delivery.
     * <p>A mid-test tunnel counts here too, because the proof is the delivery and
     * not the absence of a test: a round that started and then deferred for want of
     * a partner leg leaves the tunnel TESTING while it carries data, and ranking it
     * behind tunnels that have never carried a byte puts the weaker evidence first.
     *
     * @param tunnels candidate tunnels to inspect
     * @param expireAfter don't return tunnels that near their expiry so the
     *                    LeaseSet can propagate before the lease lapses
     * @return the traffic-proven inbound tunnels, quality-sorted
     * @since 0.9.71+
     */
    private List<TunnelInfo> collectTrafficProvenTunnels(List<TunnelInfo> tunnels, long expireAfter) {
        List<TunnelInfo> proven = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (TunnelInfo tunnel : tunnels) {
            if (!_settings.isInbound()) {continue;}
            if (isTrafficProvenTopUpCandidate(tunnel, expireAfter, now)) {
                proven.add(tunnel);
            }
        }
        Collections.sort(proven, QUALITY_COMPARATOR);
        return proven;
    }

    /**
     * <p>Whether an inbound tunnel has verified delivering real data recently
     * enough to be published as a lease.  Inbound delivery through
     * InboundEndpointProcessor is end-to-end proof the tunnel works, so it
     * is safe to publish even though it never passed an explicit TestJob.  The
     * traffic must be fresh (within {@link TestJob#TRAFFIC_PROOF_MS}) and
     * backed by verified bytes, not merely recent activity.
     * <p>UNTESTED or TESTING - a round in flight is not evidence against the
     * tunnel, and the delivery already answers the question the round would ask.
     * A recorded result (FAILING, TOO_SLOW, OVER_BUDGET) or a hard failure is a
     * result against it and stays out of this tier.
     *
     * @param tunnel the tunnel to inspect (must be inbound)
     * @param expireAfter don't accept tunnels that near expiry so the
     *                    LeaseSet can propagate before the lease lapses
     * @param now wall-clock timestamp for the freshness check
     * @return true if the tunnel is eligible to publish as a traffic-proven lease
     * @since 0.9.71+ widened to a mid-test tunnel
     */
    static boolean isTrafficProvenTopUpCandidate(TunnelInfo tunnel, long expireAfter, long now) {
        if (tunnel.getTunnelFailed()) {return false;}
        TunnelTestStatus status = tunnel.getTestStatus();
        if (status != TunnelTestStatus.UNTESTED && status != TunnelTestStatus.TESTING) {
            return false;
        }
        if (tunnel.getExpiration() <= expireAfter) {return false;}
        if (leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS)) {return false;}
        long lastTraffic = tunnel.getLastRealTraffic();
        if (lastTraffic <= 0 || now - lastTraffic >= TestJob.TRAFFIC_PROOF_MS) {return false;}
        if (tunnel.getVerifiedBytesTransferred() <= 0) {return false;}
        return true;
    }

    /**
     * <p>Fill a short LeaseSet from tunnels the pool holds but did not offer, best
     * evidence first.
     * <p>Tier one is the tunnels that have provably carried real inbound traffic
     * ({@link #collectTrafficProvenTunnels}) - arrival through the endpoint is
     * end-to-end proof the tunnel works. Tier two is tunnels that are fully built
     * and never tested at all ({@link #collectUntestedTunnels}), and tier three is
     * tunnels whose test round was started and then excused without an answer
     * ({@link #collectTestingTunnels}); both run only while the set is still short
     * of the target, never past it.
     * <p>Tier two exists because tier one cannot fire on a tunnel that has only
     * just been built: inbound traffic arrives through a published lease, so a
     * replacement sits idle until it is advertised and is not advertised until it
     * has carried traffic. Measured over one 216-minute window of a live router's
     * log, 143 LeaseSet shortfalls left 368 pool tunnels idle behind the leases
     * published, 296 of them withheld as {@code Not GOOD}, and 109 of the sets
     * went out with a single lease. A destination advertised by one tunnel is
     * reachable through exactly one tunnel: when that lease rotates or expires the
     * peer's sends land nowhere until the next publication propagates, which is
     * how a long-lived client session dies - an IRC tunnel's inbound direction
     * went silent for 4 to 20 minutes, repeatedly, while its outbound direction
     * kept working.
     * <p>An untested tunnel is a completed build over live hops, and the pool
     * already advertises these whenever it holds no GOOD tunnel at all
     * ({@link #leaseRejection}); this widens that same posture to a set that came
     * out short, and never past the configured target. A mid-test tunnel is the
     * same build with a round in flight against it, and it is admitted last, after
     * every untested candidate, because it is the only one of the three tiers the
     * pool cannot escape on its own - see {@link #collectTestingTunnels}.
     * <p>Package-visible, and it reads nothing but its arguments and the pool's
     * own settings, so the tiering is testable without running a publish cycle.
     *
     * @param goodTunnels the tunnels the collection pass offered, best first
     * @param tunnels every tunnel the pool holds, searched for the top-up
     * @param expireAfter the propagation deadline the collection pass applied
     * @param wantedLeases how many leases this set was assembled to carry
     * @param hasGood whether the pool holds a publishable GOOD tunnel, as the
     *                collection pass saw it
     * @param rejected the shortfall tally, corrected for anything published here
     * @return the tunnels to advertise, never fewer than were offered and never
     *         more than {@code wantedLeases}
     * @since 0.9.72+
     */
    List<TunnelInfo> topUpLeaseTunnels(List<TunnelInfo> goodTunnels, List<TunnelInfo> tunnels,
                                       long expireAfter, int wantedLeases, boolean hasGood,
                                       Map<LeaseRejection, Integer> rejected) {
        List<TunnelInfo> rv = new ArrayList<>(goodTunnels);
        // Dedupe against what the collection pass already offered: when the pool
        // has no GOOD tunnel at all, leaseRejection() admits UNTESTED tunnels, so
        // the collectors below re-list tunnels that are already selected. Adding
        // them again inflated the offered list, which the lease set then collapsed
        // back by identity - so the top-up filled nothing and the shortfall it
        // exists to close stayed open. Deduping also makes the arithmetic count
        // distinct tunnels, which is what wantedLeases means.
        Set<Long> selected = new HashSet<>();
        for (TunnelInfo tunnel : rv) {
            selected.add(leaseKeyOf(tunnel));
        }
        int room = wantedLeases - rv.size();
        int provenAdded = addTopUp(rv, selected, collectTrafficProvenTunnels(tunnels, expireAfter),
                                   room);
        int untestedAdded = 0;
        room -= provenAdded;
        if (room > 0) {
            untestedAdded = addTopUp(rv, selected, collectUntestedTunnels(tunnels, expireAfter),
                                     room);
            if (untestedAdded > 0 && _log.shouldInfo()) {
                _log.infoThrottled("pool-untested-lease-" + toString(),
                                   topUpRow(toString(), "untested tunnels",
                                            rv.size(), wantedLeases, untestedAdded));
            }
            room -= untestedAdded;
        }
        // Tier three, only while the set is still short: a test started and then
        // excused leaves the tunnel TESTING forever, and both tiers above refuse
        // that status, so the pool holds a working tunnel it cannot advertise.
        if (room > 0) {
            int testingAdded = addTopUp(rv, selected, collectTestingTunnels(tunnels, expireAfter),
                                        room);
            if (testingAdded > 0 && _log.shouldInfo()) {
                _log.infoThrottled("pool-testing-lease-" + toString(),
                                   topUpRow(toString(), "tunnels mid-test",
                                            rv.size(), wantedLeases, testingAdded));
            }
        }
        // The collection pass counted every one of these as a rejection, so
        // publishing them without taking them back out would report the same
        // tunnel twice on the shortfall line - once in "Have N" and once under
        // the reason that turned it away.
        for (int i = goodTunnels.size(); i < rv.size(); i++) {
            unrejectTunnel(rejected, rv.get(i), hasGood, expireAfter);
        }
        return rv;
    }

    /**
     * <p>The row for a LeaseSet filled out past its GOOD tunnels, naming the tier it
     * had to reach into and what the set looks like afterwards.
     * <p>Hand-joined the row ran 108 columns on a live router: the pool label, the
     * finding and the three counts in one unbreakable run, so the count that says how
     * far short the set still is sat past the page.
     *
     * @param pool the pool's own label, the subject of the row
     * @param tier the class of tunnel the set had to take, in words
     * @param leases leases the set now carries
     * @param wantedLeases leases the set was asked for
     * @param added tunnels this tier contributed
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String topUpRow(String pool, String tier, int leases, int wantedLeases, int added) {
        List<String> segs = new ArrayList<>(2);
        segs.add("Leases: " + leases + " of " + wantedLeases);
        segs.add("Added: " + added);
        return Log.packRow(pool + " -> LeaseSet topped up with " + tier, segs);
    }

    /**
     * <p>Take up to {@code room} tunnels from a top-up tier into the offered list,
     * skipping any whose lease is already represented.
     *
     * @param rv the offered list, extended in place
     * @param selected the lease keys already represented, updated in place
     * @param candidates this tier's tunnels, best first
     * @param room how many more leases the set can take
     * @return how many tunnels this tier contributed
     */
    private int addTopUp(List<TunnelInfo> rv, Set<Long> selected, List<TunnelInfo> candidates,
                         int room) {
        int added = 0;
        for (TunnelInfo tunnel : candidates) {
            if (added >= room) {break;}
            long key = leaseKeyOf(tunnel);
            if (selected.contains(key)) {continue;}
            selected.add(key);
            rv.add(tunnel);
            added++;
        }
        return added;
    }

    /**
     * <p>UNTESTED tunnels that could carry a lease - fully built, not failed, and
     * not expiring inside the propagation deadline, but with no traffic proof and
     * no test result yet. The second tier of {@link #topUpLeaseTunnels}, used only
     * while the set is short of its target. Inbound-only:
     * an outbound tunnel is never advertised at all.
     *
     * @param tunnels candidate tunnels to inspect
     * @param expireAfter skip tunnels near enough to expiry that the LeaseSet
     *                    could not propagate before the lease lapsed
     * @return the untested candidates, quality-sorted, never null
     * @since 0.9.72+
     */
    private List<TunnelInfo> collectUntestedTunnels(List<TunnelInfo> tunnels, long expireAfter) {
        List<TunnelInfo> rv = new ArrayList<>();
        // Tunnels whose lease gateway we hold no transport session to. A lease is
        // reached through that gateway, so advertising one of these publishes a path
        // we cannot use ourselves and cannot service: the visitor's packet is
        // dropped by a peer we have no session with, and the pool only notices when
        // the health walk stamps the loss, up to ADVERTISED_LOST_SESSION_DROP_
        // HYSTERESIS_MS later. Ordered last, not excluded - if every candidate is
        // unverified, advertising something still beats advertising nothing.
        List<TunnelInfo> unverified = new ArrayList<>();
        long now = _context.clock().now();
        for (TunnelInfo tunnel : tunnels) {
            if (!_settings.isInbound()) {continue;}
            if (!isUntestedTopUpCandidate(tunnel, expireAfter, now)) {continue;}
            if (leaseGatewayReachable(tunnel)) {rv.add(tunnel);} else {unverified.add(tunnel);}
        }
        Collections.sort(rv, QUALITY_COMPARATOR);
        Collections.sort(unverified, QUALITY_COMPARATOR);
        rv.addAll(unverified);
        return rv;
    }

    /**
     * <p>Whether we hold a live transport session to the peer a lease would be
     * published on - the inbound tunnel's first hop.
     * <p>Asked of the comm system directly rather than from the pool's recorded
     * session-loss timestamp, because the recorded stamp only exists once a health
     * walk has observed the loss. A tunnel that has never been walked, or whose
     * session died between walks, carries no stamp and would otherwise be advertised
     * as if it worked. Measured on a live router on 2026-12-22: 10 rows in 14 minutes
     * dropped an <em>advertised</em> tunnel for exactly this missing session, 29
     * topped the advertised set up with untested tunnels, and our own hosted site
     * took 66 connect failures at the SYN phase against 11 opens in the same window.
     *
     * @param tunnel the inbound tunnel a lease would name
     * @return true if its gateway peer is currently established with us
     * @since 0.9.72+
     */
    private boolean leaseGatewayReachable(TunnelInfo tunnel) {
        Hash hop = localHop(tunnel);
        return hop != null && _context.commSystem().isEstablished(hop);
    }

    /**
     * <p>Pure decision: is this tunnel fit to be advertised purely because the
     * LeaseSet needs leases?
     * <p>Not failed and still UNTESTED - a FAILING or TOO_SLOW status is a
     * negative result and stays withheld - and expiring late enough for the
     * LeaseSet to propagate before the lease lapses. No traffic and no test
     * result are required - that is the whole question - because the tunnel
     * that has never been advertised is the one that cannot have either.
     *
     * @param tunnel the tunnel to test
     * @param expireAfter the earliest expiration a tunnel may have to be advertised
     * @param now current time in ms, for the session-loss grace
     * @return true if the tunnel may carry a lease as last-resort reachability
     * @since 0.9.72+
     */
    static boolean isUntestedTopUpCandidate(TunnelInfo tunnel, long expireAfter, long now) {
        if (tunnel.getTunnelFailed()) {return false;}
        if (tunnel.getTestStatus() != TunnelTestStatus.UNTESTED) {return false;}
        if (leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS)) {return false;}
        return tunnel.getExpiration() > expireAfter;
    }

    /**
     * <p>TESTING tunnels that could carry a lease - a test was started and the
     * round was excused rather than answered, so the status never left TESTING.
     * The last tier of {@link #topUpLeaseTunnels}, used only while the set is
     * still short of its target, after every UNTESTED candidate has been used.
     * Inbound-only: an outbound tunnel is never advertised at all.
     * <p>Tier three exists because TESTING is a state a short pool cannot leave.
     * {@code TestJob} flips the status before it looks for the partner leg, and
     * when that leg is missing it defers the round without resetting the status,
     * so the tunnel sits mid-test until a partner frees. Meanwhile the collection
     * pass withholds TESTING whenever the pool holds one GOOD tunnel, and a
     * mid-test tunnel reaches the first tier only while it is carrying verified
     * data, so a short pool cannot test its tunnels and cannot advertise them.
     * Measured over 7 minutes of a live router's log, 10 rounds deferred on an
     * unusable partner leg and 5 first tests were denied by the pool budget,
     * while pools published sets short of their target holding {@code Not GOOD}
     * tunnels they never offered.
     *
     * @param tunnels candidate tunnels to inspect
     * @param expireAfter skip tunnels near enough to expiry that the LeaseSet
     *                    could not propagate before the lease lapsed
     * @return the mid-test candidates, quality-sorted, never null
     * @since 0.9.72+
     */
    private List<TunnelInfo> collectTestingTunnels(List<TunnelInfo> tunnels, long expireAfter) {
        List<TunnelInfo> rv = new ArrayList<>();
        // Same ordering as the untested tier: a lease is reached through its
        // gateway, so a tunnel we hold no session to is advertised last, never
        // excluded - something still beats nothing.
        List<TunnelInfo> unverified = new ArrayList<>();
        long now = _context.clock().now();
        for (TunnelInfo tunnel : tunnels) {
            if (!_settings.isInbound()) {continue;}
            if (!isTestingTopUpCandidate(tunnel, expireAfter, now)) {continue;}
            if (leaseGatewayReachable(tunnel)) {rv.add(tunnel);} else {unverified.add(tunnel);}
        }
        Collections.sort(rv, QUALITY_COMPARATOR);
        Collections.sort(unverified, QUALITY_COMPARATOR);
        rv.addAll(unverified);
        return rv;
    }

    /**
     * <p>Pure decision: is this mid-test tunnel fit to be advertised because the
     * LeaseSet needs leases?
     * <p>TESTING is not a result against the tunnel - it says a round is in
     * flight, or was excused without an answer - so it is admitted where a
     * FAILING, TOO_SLOW or OVER_BUDGET status is not. A hard failure is its own
     * status and stays out, as does a tunnel whose lease gateway we have lost a
     * session to, and one expiring inside the propagation deadline.
     *
     * @param tunnel the tunnel to test
     * @param expireAfter the earliest expiration a tunnel may have to be advertised
     * @param now current time in ms, for the session-loss grace
     * @return true if the tunnel may carry a lease to complete a short set
     * @since 0.9.72+
     */
    static boolean isTestingTopUpCandidate(TunnelInfo tunnel, long expireAfter, long now) {
        if (tunnel.getTunnelFailed()) {return false;}
        if (tunnel.getTestStatus() != TunnelTestStatus.TESTING) {return false;}
        if (leaseSessionLost(tunnel, now, LOST_SESSION_GRACE_MS)) {return false;}
        return tunnel.getExpiration() > expireAfter;
    }

    /**
     * <p>Whether the tunnel replaces the current zero-hop candidate: it expires
     * later.  More than one zero-hop tunnel in a lease is pointless and
     * increases the leaseset size needlessly.
     *
     * @param zeroHopTunnel the candidate in use, or null when none is
     * @param tunnel the candidate offered in its place
     * @return true if the offered tunnel should replace the current one
     */
    private boolean replaceZeroHopCandidate(TunnelInfo zeroHopTunnel, TunnelInfo tunnel) {
        return zeroHopTunnel == null || zeroHopTunnel.getExpiration() <= tunnel.getExpiration();
    }

    /**
     * <p>Whether the tunnel has the required inbound gateway and tunnel ID.
     *
     * @param tunnel the tunnel to check
     * @return true if both are present; false logs a broken-tunnel error and
     *         keeps the tunnel out of the lease set
     */
    private boolean hasInboundGateway(TunnelInfo tunnel) {
        if (tunnel.getReceiveTunnelId(0) == null || tunnel.getPeer(0) == null) {
            _log.error(Log.packRow(toString() + " -> Tunnel has no inbound gateway or tunnel ID",
                                   Collections.singletonList("Tunnel: " + tunnel)));
            return false;
        }
        return true;
    }

    /**
     * <p>The identity a lease for this tunnel is keyed on: its receive tunnel id.
     * <p>Two tunnels sharing a receive tunnel id are the same lease, so this is what decides
     * whether an offered tunnel adds anything.
     *
     * @param tunnel the tunnel to identify
     * @return the receive tunnel id, or -1 when the tunnel has none
     */
    private static long leaseKeyOf(TunnelInfo tunnel) {
        TunnelId inId = tunnel.getReceiveTunnelId(0);
        return inId == null ? -1L : inId.getTunnelId();
    }

    /**
     * <p>Assemble the Lease objects for the selected tunnels: the single zero-hop
     * lease (if any), then the quality-sorted GOOD tunnels.
     * <p>Package-visible so the assembly can be exercised directly: the guarantee that matters
     * here is that every tunnel offered yields a lease, and that is a property of this method
     * rather than of the tunnels the router happened to build when the test ran.
     *
     * @param goodTunnels the tunnels to advertise, best first
     * @param zeroHopTunnel the zero-hop tunnel if one is in use, else null
     * @return the leases, ordered by the pool's lease comparator
     */
    TreeSet<Lease> buildLeases(List<TunnelInfo> goodTunnels, TunnelInfo zeroHopTunnel) {
        TreeSet<Lease> leases = new TreeSet<>(new LeaseComparator());
        if (zeroHopTunnel != null) {
            Lease lease = buildLeaseFromTunnel(zeroHopTunnel);
            if (lease != null) {
                leases.add(lease);
            }
        }
        for (TunnelInfo tunnel : goodTunnels) {
            Lease lease = buildLeaseFromTunnel(tunnel);
            if (lease != null) {
                leases.add(lease);
            }
        }
        return leases;
    }

    /**
     * <p>Emergency fallback: when the LeaseSet has no leases but one has been
     * published before, add the best degraded tunnel so clients don't lose
     * the destination.
     *
     * @param leases the set to append the fallback lease to, modified in place
     * @param tunnels the pool's current tunnels, searched for a degraded one
     * @param isServerPool true for a server pool, which may still advertise a
     *                     tunnel that has failed or failed its test
     * @return the tunnel published as the fallback lease, null if none qualified
     */
    private TunnelInfo addDegradedFallbackLease(TreeSet<Lease> leases, List<TunnelInfo> tunnels,
                                                boolean isServerPool) {
        TunnelInfo fallback = findBestDegradedTunnel(tunnels, isServerPool);
        if (fallback != null) {
            TunnelId inId = fallback.getReceiveTunnelId(0);
            Hash gw = fallback.getPeer(0);
            if (inId != null && gw != null) {
                Lease lease = buildLeaseFromTunnel(fallback);
                leases.add(lease);
                if (_log.shouldWarn()) {
                    _log.warnThrottled("pool-degraded-lease",
                                       toString() + " -> Publishing a degraded tunnel as the emergency fallback, " +
                                       fallback.getConsecutiveFailures() + " failures");
                }
                return fallback;
            }
        }
        return null;
    }

    /**
     * <p>How recently a tunnel must have carried real traffic for the lease in front
     * of it to be worth protecting from rotation.
     * <p>Five minutes is the same order as the pool's own activity windows, and
     * well inside the lifetime of the lease being considered: the oldest lease is
     * the nearest one to expiring on its own, so withholding costs a propagation
     * event and buys a live connection.
     *
     * @since 0.9.72+
     */
    static final long LEASE_TRAFFIC_WINDOW_MS = 5 * 60 * 1000L;

    /**
     * <p>Consecutive rotations this pool may withhold because the oldest lease is
     * carrying traffic, before propagation wins.
     * <p>The bound is what keeps a busy router from never re-flooding its
     * LeaseSet: after this many passes the rotation happens whatever it costs.
     *
     * @since 0.9.72+
     */
    static final int ROTATION_WITHHOLD_MAX = 3;

    /**
     * <p>Rotations withheld in a row for want of an idle lease, reset by the
     * rotation that eventually goes ahead.
     *
     * @since 0.9.72+
     */
    private int _rotationWithholds;

    /**
     * <p>Whether to hold this rotation back because the lease it would drop sits
     * under a live connection.
     * <p>Rotation picks the oldest lease for a reason: the floodfill keys the
     * LeaseSet on its earliest end time, so dropping any other lease leaves that
     * date alone and the set never re-floods. That makes the oldest lease the
     * right one to drop and, when a stream is sitting on it, the expensive one -
     * a long-lived IRC or HTTP session loses its inbound path for a propagation
     * event. Holding the rotation costs nothing the lease is not already paying:
     * it is the nearest one to expiring.
     * <p>Pure decision - no context access, safe for unit tests.
     *
     * @param tunnel the tunnel behind the oldest lease, null if the pool no
     *               longer holds it
     * @param now current time from the router clock
     * @param window how recent real traffic has to be to count as live
     * @param withheld rotations already held back in a row
     * @return true to skip this rotation and leave the set as it is
     * @since 0.9.72+
     */
    static boolean shouldWithholdRotation(TunnelInfo tunnel, long now, long window, int withheld) {
        if (withheld >= ROTATION_WITHHOLD_MAX) {return false;}
        if (tunnel == null) {return false;}
        long last = tunnel.getLastRealTraffic();
        return last > 0 && now - last < window;
    }

    /**
     * <p>Whether dropping a lease is what makes this pool's LeaseSet new to the
     * floodfills. Only the legacy format is compared by earliest lease end, the
     * date a rotation moves:
     * {@link net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade#isNewer}
     * takes the publish stamp when both copies are LS2, and every LS2 publication
     * carries a strictly later stamp than the last —
     * {@code RequestLeaseSetMessageHandler} sets it at least a second past the
     * previous signing — so an LS2 destination is re-flooded whether or not any
     * lease date moved. Rotating for one spends a healthy tunnel to change a date
     * no floodfill reads.
     * <p>Pure decision - no context access, safe for unit tests.
     *
     * @param leaseSetType the format this destination is published in, a
     *                     {@link net.i2p.data.DatabaseEntry} key type
     * @return true when dropping a lease is what makes the copy new
     * @since 0.9.72+
     */
    static boolean rotatesLeasesForPropagation(int leaseSetType) {
        return leaseSetType == DatabaseEntry.KEY_TYPE_LEASESET;
    }

    /**
     * <p>Rotate out the shortest-dated lease when the assembled copy would lead with
     * the same earliest lease end as the previous publication, so floodfill peers
     * see a newer entry and propagate the LeaseSet onward.  Without this, a stable
     * tunnel set produces the same earliest end time every build and the floodfill
     * never re-floods the LS — it slowly fades from the network.
     * <p>The lease rotated out is the shortest-dated one because that date is what
     * a floodfill compares:
     * {@link net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade#isNewer}
     * reads {@link LeaseSet#getEarliestLeaseDate()} for a legacy LeaseSet. Dropping
     * a longer lease leaves that date untouched — the copy is refused as not newer
     * and the pool has spent a healthy tunnel for nothing.
     * <p>Gated by {@link #rotatesLeasesForPropagation(int)} — an LS2 pool does not
     * pay for a rotation at all.
     *
     * @param leases the assembled lease set, modified in place when a lease is
     *               rotated out
     * @param tunnels the pool's current tunnels, searched for the rotated lease's
     *                tunnel
     * @param rotatedOut collects the tunnel that was rotated out, or null to skip
     *                   the bookkeeping
     * @param wanted the LeaseSet target this pool was assembling for, used to
     *               decide whether the set can pay for the rotation
     */
    private void rotateOldestLeaseForPropagation(TreeSet<Lease> leases, List<TunnelInfo> tunnels,
                                                 List<TunnelInfo> rotatedOut, int wanted) {
        if (!rotatesLeasesForPropagation(_settings.getLeaseSetType())) {return;}
        if (leases.size() < 2) {return;}
        // The set is ordered newest-first, so the lease that decides whether the
        // copy is new — the shortest-dated one — sits at the end of it.
        Lease oldest = leases.last();
        long earliest = oldest.getEndTime();
        if (!shouldRotateLease(earliest)) {return;}
        // Rotation spends a lease that works, and the tunnel behind it is then
        // dropped from the pool, so a set already at the usable minimum ends the
        // pass thinner than it started. Measured over 37 minutes: 43 rotations
        // manufactured 41 of the 56 "not enough leases" warnings - a target-3
        // pool published "Have 1 of 3" with the whole reason being one rotation,
        // and target-8 pools with 7 or 8 tunnels advertised 3 because the fourth
        // was rotated out. Propagating a LeaseSet nobody can reach with one lease
        // is not worth the lease.
        if (!canAffordRotation(leases.size(), wanted)) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Withheld lease rotation to keep the set usable" +
                           " * Leases: " + leases.size() + " * Minimum: " + usableLeaseMinimum(wanted));
            }
            return;
        }
        TunnelInfo oldestTunnel = tunnelForLease(tunnels, oldest);
        long now = _context.clock().now();
        if (shouldWithholdRotation(oldestTunnel, now, LEASE_TRAFFIC_WINDOW_MS, _rotationWithholds)) {
            _rotationWithholds++;
            if (_log.shouldDebug()) {
                Hash gw = oldestTunnel.getPeer(0);
                _log.debug(toString() + " -> Withheld lease rotation for a live connection" +
                           "\n* Gateway: " + (gw != null ? "[" + gw.toShortBase64() + "]" : "Unknown") +
                           " * Last real data: " + DataHelper.formatDuration(now - oldestTunnel.getLastRealTraffic()) +
                           " ago * Withheld: " + _rotationWithholds);
            }
            return;
        }
        _rotationWithholds = 0;
        Lease rotated = leases.pollLast();
        if (_log.shouldInfo()) {
            long delta = earliest - _context.clock().now();
            _log.info(toString() + " -> Rotated out the shortest-dated lease ([" +
                      rotated.getGateway().toShortBase64() + "]/" +
                      rotated.getTunnelId() + ") for floodfill propagation" +
                      "\n* Lease ends " + (delta >= 0 ? "in " : "ended ") +
                      DataHelper.formatDuration(Math.abs(delta)) + (delta >= 0 ? "" : " ago"));
        }
        if (rotatedOut != null) {
            markRotatedOut(rotated, tunnels, rotatedOut);
        }
    }

    /**
     * <p>Whether the oldest lease should be rotated out: its end time is the same
     * one the previous publication led with (a stable tunnel set produces the
     * same earliest end time every build, which would otherwise never re-flood
     * the LeaseSet).
     * <p>Equality, not "at or before". Rotation exists only to make the wire copy
     * differ from the last one published, and a set whose earliest lease is
     * <em>shorter</em> than the previous one has already changed - the floodfill
     * sees a new entry and re-floods it without help. Rotating there spends a
     * working lease for no propagation gain, and it spends the shortest lease the
     * set has, which is the one a re-mint widened the eligibility floor to
     * include.
     * <p>Package-visible and static so the rule can be pinned without a pool.
     *
     * @param earliest end time of the shortest-dated lease in the assembled set,
     *                 in ms, 0 or less when no lease has a usable end time
     * @param lastPublished earliest lease end of the previously assembled set, in
     *                      ms, 0 or less when none was ever assembled
     * @param hasGoodLeaseSet true once a LeaseSet with GOOD tunnels has been built
     * @return true if this is a repeat of the previous publication and the oldest
     *         lease should be swapped out
     * @since 0.9.72+
     */
    static boolean shouldRotateLease(long earliest, long lastPublished, boolean hasGoodLeaseSet) {
        return hasGoodLeaseSet && lastPublished > 0 &&
               earliest > 0 && earliest == lastPublished;
    }

    /**
     * <p>Whether the oldest lease of this pool's assembled set should be rotated out.
     *
     * @param earliest end time of the oldest lease in the assembled set, in ms
     * @return true to swap the oldest lease out
     */
    private boolean shouldRotateLease(long earliest) {
        return shouldRotateLease(earliest, _lastPublishedEarliestLeaseEnd, _hasGoodLeaseSet);
    }

    /**
     * <p>Record the tunnel matching the rotated lease as rotated out so the
     * build path can exclude it from the next LeaseSet.
     *
     * @param rotated the lease that was dropped from the set
     * @param tunnels the pool's current tunnels, searched by tunnel id and gateway
     * @param rotatedOut collects the matching tunnel, modified in place
     */
    private void markRotatedOut(Lease rotated, List<TunnelInfo> tunnels, List<TunnelInfo> rotatedOut) {
        TunnelId rotatedTunnelId = rotated.getTunnelId();
        Hash rotatedGateway = rotated.getGateway();
        for (TunnelInfo tunnel : tunnels) {
            if (tunnel.getTunnelFailed()) continue;
            TunnelId inId = tunnel.getReceiveTunnelId(0);
            Hash gw = tunnel.getPeer(0);
            if (inId != null && gw != null &&
                inId.equals(rotatedTunnelId) && gw.equals(rotatedGateway)) {
                rotatedOut.add(tunnel);
                break;
            }
        }
    }

    /**
     * <p>How many leases of an already-published LeaseSet name a tunnel this pool
     * no longer holds.
     * <p>A published set is a snapshot of the pool at mint time.  When the pool
     * replaces a tunnel the stored copy keeps advertising the tunnel it was
     * built from, and a client that picks that lease reaches a gateway with
     * nothing behind it.  Measured on a live router, 5 of 46 published leases
     * named no live inbound tunnel, and one destination's set carried 2 of 2
     * dead — the destination resolved, connected, and never answered.
     * <p>The re-mint gate cannot see this case: it compares lease <em>dates</em>,
     * and a dead lease with a long date still looks better than a live one with
     * a shorter date, so the swap is refused and the dead copy stays published.
     *
     * @param published the LeaseSet currently stored for this destination, may be
     *                  null when nothing is published yet
     * @return leases with no matching tunnel in this pool, 0 if none or unknown
     * @since 0.9.72+
     */
    public int countLeasesWithoutTunnel(LeaseSet published) {
        if (published == null) {return 0;}
        int count = published.getLeaseCount();
        if (count <= 0) {return 0;}
        _tunnelsLock.lock();
        try {
            List<TunnelInfo> tunnels = new ArrayList<>(_tunnels);
            int unmatched = 0;
            for (int i = 0; i < count; i++) {
                if (!holdsTunnelFor(tunnels, published.getLease(i))) {unmatched++;}
            }
            return unmatched;
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>How many leases of an already-published LeaseSet cannot deliver an inbound
     * connect right now, whether the tunnel they name is gone from this pool or
     * still held with no transport session to its local hop.
     * <p>The two cases need separate tests and are counted together because the
     * caller's decision is one question: is the published copy wrong? A lease
     * whose tunnel is still in the pool is not a lease the pool is serving — the
     * health walk already excludes it and the drop path retires it after
     * {@link #ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS}, so for the length of
     * that window the network routes to a gateway that cannot answer. Measured
     * over 15 minutes on a live router, a pool asked for a republish because a
     * published lease had no session and the republish held the copy off as a
     * no-op, because the only staleness test it ran looked for tunnels the pool
     * no longer held.
     *
     * @param published the LeaseSet currently stored for this destination, may be
     *                  null when nothing is published yet
     * @param now current time in ms, for the session-loss grace
     * @return advertised leases that cannot deliver, 0 if none or unknown
     * @since 0.9.72+
     */
    public int countUndeliverableLeases(LeaseSet published, long now) {
        if (published == null) {return 0;}
        return countLeasesWithoutTunnel(published) + advertisedDeadLeases(published, now);
    }

    /**
     * <p>Whether the pool holds a tunnel matching one published lease.
     * <p>The identity is the (gateway, receive tunnel id) pair — the same key
     * {@link #markRotatedOut} uses to find the tunnel behind a rotated lease.
     * A lease's gateway alone is not enough: the same peer can gateway two
     * different tunnels, and only the id says which one a client will reach.
     *
     * @param tunnels the pool's current tunnels
     * @param lease the lease to look for, may be null
     * @return true if a tunnel in the list carries that lease
     * @since 0.9.72+
     */
    static boolean holdsTunnelFor(List<TunnelInfo> tunnels, Lease lease) {
        return tunnelForLease(tunnels, lease) != null;
    }

    /**
     * <p>The pool's tunnel behind one lease, matched by the same
     * (gateway, receive tunnel id) pair as {@link #holdsTunnelFor}.
     *
     * @param tunnels the pool's current tunnels
     * @param lease the lease to look for, may be null
     * @return the matching tunnel, or null if the pool holds none for that lease
     * @since 0.9.72+
     */
    static TunnelInfo tunnelForLease(List<TunnelInfo> tunnels, Lease lease) {
        if (lease == null || tunnels == null) {return null;}
        Hash gw = lease.getGateway();
        TunnelId id = lease.getTunnelId();
        if (gw == null || id == null) {return null;}
        for (TunnelInfo tunnel : tunnels) {
            if (id.equals(tunnel.getReceiveTunnelId(0)) && gw.equals(tunnel.getPeer(0))) {return tunnel;}
        }
        return null;
    }

    /**
     * <p>Whether a published LeaseSet is too small to count as a working set.
     * <p>Half the target is the same line as the pool's pre-emergency threshold
     * ({@link #PRE_EMERGENCY_FRACTION}), so the two signals agree on which tier
     * matters instead of one covering everything and the other covering half of it.
     *
     * @param leases number of leases actually assembled
     * @param wanted the target the pool was trying to reach
     * @return true if the set is below half of target
     * @since 0.9.71+
     */
    static boolean isMateriallyShort(int leases, int wanted) {
        return wanted > 0 && leases * 2 < wanted;
    }

    /**
     * <p>The smallest LeaseSet treated as usable for a given target.
     *
     * @param wanted the target the pool was trying to reach
     * @return the half-target floor, rounded up
     * @since 0.9.71+
     */
    static int usableLeaseMinimum(int wanted) {
        return (wanted + 1) / 2;
    }

    /**
     * <p>How many leases the advertised-lifetime trim must leave in the published set.
     * <p>Not {@link #usableLeaseMinimum(int)}. That floor answers "is this set still
     * worth looking up"; this one answers "how much redundancy may the trim cost",
     * and the two came apart in the field. Measured over 30 minutes on a live
     * router, the trim published 2 of 4 leases for the pool whose connects were
     * failing - {@code update.skank publishing 2 of 4}, thirteen times - while that
     * pool held 4/4 inbound tunnels, and the same run logged
     * {@code Connect to [nro2cwb7] failed -> Connection timed out: SYN not
     * acknowledged} with {@code SYN sends: 11}. A peer picks one lease at random,
     * so halving the published set halves the routes to a destination that is
     * perfectly healthy.
     * <p>So the trim may only drop the leases a pool holds <em>beyond</em> its
     * target. A pool that cannot fill its target with leases clearing the floor
     * publishes all of them and advertises the short lifetime: redundancy beats
     * advertised lifetime, because a lease that ends soon is re-looked-up while a
     * route that was never published is simply not there.
     *
     * @param wanted the lease count the pool was configured to reach
     * @return the count the trim may not go below, the target itself
     * @since 0.9.72+
     */
    static int advertisedLeaseMinimum(int wanted) {
        return wanted;
    }

    /**
     * <p>The lead-time half of {@link #publishedSetNeedsRebuild(boolean, int)}:
     * whether a published set's advertised lifetime is shorter than the window in
     * which the pool starts replacing the tunnel the shortest lease came from.
     * <p>This half alone is not a defect, and on its own it was not one. A healthy
     * pool's oldest tunnel is replaced exactly when it enters that window, so the
     * advertised life of a healthy pool sits just above the window by construction,
     * and the test flips on build jitter. Measured over 8h45m on a live router, 1,972
     * of 4,991 publishes (39%) failed this test while their advertised life, 267-290s,
     * sat beside a window of 236-254s - the same mid-life state the earlier 5-minute
     * sample had called noise, at four times the rate.
     *
     * @param shortestEndTime when the shortest lease in the set ends, in ms
     * @param now the mint's time in ms
     * @param rebuildWindowMs how far ahead of expiry this pool starts replacing
     *                        tunnels, the window in effect from
     *                        {@link #computePreBuildWindowMs(double)}, not the
     *                        base {@link #PRE_BUILD_WINDOW_MS}
     * @return true when the set's shortest lease ends inside the rebuild window
     * @since 0.9.72+
     */
    static boolean publishedSetLapsesInsideRebuildWindow(long shortestEndTime, long now,
                                                         long rebuildWindowMs) {
        return rebuildWindowMs > 0 && shortestEndTime < now + rebuildWindowMs;
    }

    /**
     * <p>Whether a published LeaseSet is short in the way that cannot heal itself: the
     * advertised life is inside the pool's replacement lead time <b>and</b> the pool
     * has no build in progress to replace the tunnel behind that lease.
     * <p>The lead time alone cannot tell those two states apart, and they are not the
     * same finding. A pool with a replacement building has already answered the short
     * lease - the network holds a route that will be superseded before it lapses. A
     * pool at its target with nothing building is the failure the counter exists for:
     * it re-signs the same short copy on every mint and the advertised route dies with
     * nothing behind it. That is the state measured on a live router before this test
     * existed, hosted pools at target, nothing building, every re-mint logging a stored
     * and a fresh expiry of the same 3m.
     * <p>The in-progress count is the pool's own record of a replacement under way
     * ({@link #getInProgressCount()}), so the test asks about work the pool has
     * committed to rather than about how the pool is feeling.
     *
     * @param insideLeadTime the lead-time half, from
     *                       {@link #publishedSetLapsesInsideRebuildWindow(long, long, long)}
     * @param inProgressBuilds how many tunnels this pool is building right now
     * @return true when the short lease has nothing being built behind it
     * @since 0.9.72+
     */
    static boolean publishedSetNeedsRebuild(boolean insideLeadTime, int inProgressBuilds) {
        return insideLeadTime && inProgressBuilds <= 0;
    }

    /**
     * <p>Whether a lease whose local hop session is gone may be left out of the
     * LeaseSet, given how many live leases the set already carries.
     * <p>A peer chooses one lease from the set at random, so every dead lease
     * added to a set that already has a live one is a connect flipped against
     * the destination: one live lease out of four answers a quarter of the
     * sends, while one live lease alone answers all of them. Padding below the
     * target therefore costs reachability rather than buying it, and the only
     * case where a dead lease is worth publishing is a set with no live lease
     * at all, where the choice is between a lease that may not deliver and a
     * destination nobody can reach. Measured on a live router: a proxy pool
     * published a set whose leases had no session to their local hop, and 34
     * SYNs reached the far end of the path with no SYN-ACK coming back for
     * eight minutes while the pool's own tunnels were rebuilt inside a minute.
     * <p>The pool's drop decision keeps the older, looser floor
     * ({@link #canDropLostSessionTunnel(int, int)}): holding a dead tunnel is
     * cheap insurance for pool capacity, while advertising it is a coin flip on
     * every inbound connect.
     *
     * @param liveLeases leases taken from tunnels that still have a session
     * @return true if the dead lease should be withheld from the set
     * @since 0.9.72+
     */
    static boolean withholdDeadLease(int liveLeases) {
        return liveLeases > 0;
    }

    /**
     * <p>Whether a LeaseSet can pay for a propagation rotation, which drops one
     * lease from the set and then removes that tunnel from the pool.
     * <p>The bar is the same usable minimum the shortfall warning uses
     * ({@link #usableLeaseMinimum(int)}), applied to the set as it would be
     * after the swap: a set that is only usable because of the lease about to be
     * rotated out is not a set worth rotating. Rotation exists to keep the
     * LeaseSet propagating through the floodfills, and a set thinned below the
     * minimum stops being reachable faster than it stops being flooded.
     *
     * @param leases leases in the assembled set
     * @param wanted the LeaseSet target the pool was assembling for
     * @return true if dropping the oldest lease still leaves a usable set
     * @since 0.9.72+
     */
    static boolean canAffordRotation(int leases, int wanted) {
        return leases >= 2 && !isMateriallyShort(leases - 1, wanted);
    }

    /**
     * <p>Whether this pool may report a materially short LeaseSet again.
     *
     * @param now current wall clock
     * @return true if the reporting interval has elapsed, and records the time
     * @since 0.9.71+
     */
    private boolean shouldLogShortfall(long now) {
        long last = _lastShortfallLog;
        if (now - last < SHORTFALL_LOG_INTERVAL_MS) {return false;}
        _lastShortfallLog = now;
        return true;
    }

    /**
     * <p>Why the pool came out short, as bare segments for {@link Log#packRow}: how many
     * leases it turned away in total, then the same total broken down by reason, then what
     * it was choosing from.
     * <p>The counts alone cannot be acted on: {@code (3/8)} is the same string whether the
     * pool holds three tunnels or eight tunnels it cannot advertise, and those two need
     * opposite fixes - build more tunnels, or stop disqualifying the ones that exist. The
     * tally says which, and it names each reason in prose rather than as an enum constant a
     * reader would have to look up.
     * <p>The segments are bare because the packer writes the separators: the form this
     * replaced joined them itself and put {@code "Not offered ->"} in the middle of an
     * already-full line, so the arrow pointed at a tally instead of at an outcome and 52 of
     * the rows ran to 110 characters.
     *
     * @param rejected tunnels turned away, by reason; empty when unknown
     * @param poolTunnels how many tunnels the pool was choosing from, negative when unknown
     * @return the segments, empty when there is nothing to say
     * @since 0.9.72+
     */
    static List<String> shortfallSegments(Map<LeaseRejection, Integer> rejected, int poolTunnels) {
        List<String> segs = new ArrayList<>(LeaseRejection.values().length + 2);
        int total = 0;
        for (LeaseRejection why : LeaseRejection.values()) {
            Integer count = rejected.get(why);
            if (count == null || count == 0) {continue;}
            total += count;
            segs.add(why.label() + ": " + count);
        }
        if (!segs.isEmpty()) {
            segs.add(0, "Not offered: " + total);
        }
        if (poolTunnels >= 0) {
            segs.add("Tunnels: " + poolTunnels);
        }
        return segs;
    }

    /**
     * <p>Builds the lease set from the chosen leases.
     * The returned LeaseSet is incomplete by contract: leases only, no
     * destination or signature, so callers must not ask it for its wire size.
     *
     * @param leases the leases to publish
     * @param wanted the number of leases wanted
     * @param now the current time
     * @param rejected how many tunnels each {@link LeaseRejection} reason turned
     *                 away while assembling the set, empty when unknown
     * @param poolTunnels how many tunnels the pool was choosing from, negative
     *                    when unknown
     * @return the lease set, or null if it could not be built
     * @since 0.9.72+ the two extra arguments carry the shortfall tally
     */
    LeaseSet finalizeLeaseSet(TreeSet<Lease> leases, int wanted, long now,
                              Map<LeaseRejection, Integer> rejected, int poolTunnels) {
        if (leases.size() < wanted) {
            // The incomplete-set handling below runs for any shortfall, which is correct:
            // even 7 of 8 is incomplete. Only the log is filtered, because it used to fire on
            // every shortfall, so a working 6/8 or 7/8 LeaseSet reported identically to a
            // crippled 1/8 one. Over a 14 minute window that made 56% of these lines
            // non-actionable and buried the half that matter, and a single stuck pool emitted
            // the identical line 44 times. Materially short pools now report at WARN, once a
            // minute, carrying the minimum a usable set needs.
            if (isMateriallyShort(leases.size(), wanted) && shouldLogShortfall(now)) {
                if (_log.shouldWarn()) {
                    List<String> segs = new ArrayList<>(8);
                    segs.addAll(shortfallSegments(rejected, poolTunnels));
                    // The counts ride the finding itself in one aside: the row is read for
                    // how short the pool is, and three labelled segments spent 46 columns
                    // saying what 14 columns next to the arrow already says.
                    _log.warn(Log.packRow(toString() + " -> Too few leases (" + leases.size() +
                                          '/' + wanted + ", need at least " +
                                          usableLeaseMinimum(wanted) + ')',
                                          segs.toArray(new String[segs.size()])));
                }
            }
            _hasIncompleteLeaseSet = true;
            // The same shortfall the warning above reports, kept as a flag: the
            // outbound rotation asks it before it blames a healthy tunnel.
            _replyPathShort = isMateriallyShort(leases.size(), wanted);
            // Tell the pool manager: a pool that cannot fill its LeaseSet is a
            // direct signal that first-hop supply is too narrow, and it relaxes
            // the per-peer participation share for a few minutes.
            _manager.noteIncompleteLeaseSet(_context.clock().now());
            if (leases.isEmpty()) {return null;}
        } else {
            _hasIncompleteLeaseSet = false;
            _replyPathShort = false;
        }

        LeaseSet ls = new LeaseSet();
        Iterator<Lease> iter = leases.iterator();
        int count = Math.min(leases.size(), wanted);
        for (int i = 0; i < count; i++) {ls.addLease(iter.next());}
        // ls.size() is the wire size and needs the destination and signing key,
        // which the caller sets later - count the leases we just added instead.
        if (_log.shouldDebug()) {_log.debug(toString() + " -> New LeaseSet built with " + count + " leases");}
        _cachedLeaseSet = ls;
        _lastLeaseSetBuildTime = now;
        // The date the floodfills compare, read off the copy we just built. The
        // set is ordered newest-first, so leases.first() is the longest-dated
        // lease and records the wrong end of it.
        _lastPublishedEarliestLeaseEnd = ls.getEarliestLeaseDate();
        return ls;
    }

    /**
     * <p>Process removal statistics for removed tunnels.
     * Profiling lifetime must match the tunnel lifetime used at build time
     * (getTunnelLifetime), or peers of tuned pools get skewed profile data.
     *
     * @param removed list of removed tunnels
     */
    private void processRemovalStats(List<TunnelInfo> removed) {
        for (TunnelInfo info : removed) {
            _lifetimeProcessed += info.getProcessedMessagesCount();
            rollUpBytes(info);
            long lifetimeConfirmed = info.getVerifiedBytesTransferred();
            long lifetime = getTunnelLifetime(_context);
            for (int i = 0; i < info.getLength(); i++) {
                _context.profileManager().tunnelLifetimePushed(info.getPeer(i), lifetime, lifetimeConfirmed);
            }
        }
        // The tunnels that just left were credited to the pool's byte totals above,
        // so this is the first moment their traffic is visible in the pool's counters.
        recordByteRate(_context.clock().now(), getLifetimeBytesIn(), getLifetimeBytesOut());
    }

    /**
     * <p>Remove tunnel and blame all peers (not necessarily equally).
     * This may be called multiple times from {@link TestJob}.
     * Enhanced with intelligent failure analysis and recovery.
     * @param cfg the tunnel that failed
     */
    void tunnelFailed(TunnelInfo cfg) {
        fail(cfg);
        // Enhanced failure analysis before blaming peers
        if (shouldAnalyzeFailure(cfg)) {
            analyzeFailurePattern(cfg);
        }
        tellProfileFailed(cfg);
    }

    /**
     * <p>Mark a tunnel failed without blaming any peer.
     * <p>
     * Called from {@code PooledTunnelCreatorConfig.tunnelFailedFirstHop()}
     * when a data-phase first-hop send-failure streak reaches the fatal
     * threshold.  The first-hop send-failure path records spaced, decayed
     * send failures that are overwhelmingly local congestion (expired-on-queue,
     * CoDel drops, no-bid replies), not a dead peer.  Blaming peers here
     * accumulates ~50 points per failure on each hop of a 3-hop tunnel —
     * 8 consecutive failures banlists the first hop, the tunnel is removed,
     * the pool collapses to zero usable, and the cycle repeats on the next
     * generation.  No peer is proven guilty by a send that never left us.
     *
     * @param cfg the tunnel that failed
     * @since 0.9.71+
     */
    void tunnelFailedWithoutBlame(TunnelInfo cfg) {
        fail(cfg);
    }

    /**
     * <p>Remove the tunnel and blame only one peer.
     * This may be called multiple times.
     * Data-phase first-hop send failures also feed the selection cooldown
     * and the tier-demotion strike tracker so a persistently failing first
     * hop is not re-selected on the next tunnel generation.
     *
     * @param cfg the tunnel that failed
     * @param blamePeer the peer to blame
     * @since 0.8.13
     */
    void tunnelFailed(TunnelInfo cfg, Hash blamePeer) {
        fail(cfg);
        // Single-peer blame: every caller passes the hop proven to be at
        // fault (the first hop we could not send to, or the banned hop), and
        // the message never left us, so proportional blame would penalise
        // hops that never saw it.
        blameSinglePeer(cfg, blamePeer);
    }

    /**
     * <p>Apply the whole failure penalty to one peer: profile failure, the
     * selection cooldown, tier demotion, and a priority retest so a
     * persistently failing hop is not re-selected on the next generation.
     *
     * @param cfg the tunnel that failed
     * @param blamePeer the single peer to blame, may be null
     * @since 0.9.71+
     */
    private void blameSinglePeer(TunnelInfo cfg, Hash blamePeer) {
        if (blamePeer == null) {return;}
        long startupTime = getStartupTime(_context);
        int consecutiveFailures = _consecutiveBuildTimeouts.get();
        logPeerBlame(blamePeer, 100, _context.router().getUptime(), startupTime, consecutiveFailures);
        _context.profileManager().tunnelFailed(blamePeer, 100);
        TunnelPeerSelector.recordFirstHopFail(_context, blamePeer);
        _context.profileOrganizer().demoteIfUnreachable(blamePeer);
        schedulePriorityPeerTests(
                collectPeerForPriorityTest(null, blamePeer, cfg.getLength(), startupTime));
    }

    /**
     * <p>Report a data-phase dispatch failure for a tunnel in this pool.
     * Called from the I2CP dispatch path (OutboundClientMessageOneShotJob)
     * for hard outbound-dispatch failures (status 7, 8, 9, 13) and soft
     * send timeouts (status 3).  Hard failures share the cumulative counter
     * with TestJob and are marked once it exceeds
     * {@link TunnelCreatorConfig#MAX_CONSECUTIVE_TEST_FAILURES}.
     * Soft timeouts increment only the soft counter so congestion cannot
     * trip getTunnelFailed()/passesScanGates at the hard bar; they are
     * marked only above {@link #SOFT_REMOVAL_THRESHOLD}.  Either way the
     * tunnel is retained in the pool rather than dropped — see
     * {@link #failWithCount(TunnelInfo, int)}.
     *
     * @param cfg the tunnel that carried the failed message
     * @param status the I2CP MessageStatusMessage failure code
     * @since 0.9.71+
     */
    void reportSendFailure(TunnelInfo cfg, int status) {
        reportSendFailure(cfg, status, null);
    }

    /**
     * <p>Report a data-phase dispatch failure, naming the destination the message
     * was addressed to so a soft timeout can be attributed.
     *
     * @param cfg the tunnel that carried the failed message
     * @param status the I2CP MessageStatusMessage failure code
     * @param dest the destination the message was sent to, or null if unknown
     * @since 0.9.72+
     */
    void reportSendFailure(TunnelInfo cfg, int status, Hash dest) {
        if (cfg == null || cfg.getTunnelFailed()) {return;}
        boolean soft = isSoftSendFailure(status);
        long now = _context.clock().now();
        Hash us = _context.routerHash();
        Hash hop = firstRemoteHop(cfg, us);
        // A status-3 timeout is only evidence against the tunnel if the
        // destination is not the common factor - and the hop is named so the
        // exemption cannot hide a hop that never delivers. See
        // SoftFailureAttribution.
        boolean chargeDest = soft && !_softAttribution.countsAgainstTunnel(dest, hop, now);
        if (soft) {
            if (chargeDest) {
                if (_log.shouldInfo() && shouldLogSendFailure(now, _lastAttributionLogTime)) {
                    _lastAttributionLogTime = now;
                    // The status says which failure the router reported, and the
                    // hops say which tunnel it happened on - without them every
                    // soft failure looks alike, and a stalled download cannot be
                    // told from a destination that simply stopped answering. The
                    // excused count is how many of this destination's timeouts
                    // this same hop has already been forgiven for, which is the
                    // number that turns the exemption back on the hop.
                    _log.info(toString() + " -> Soft send failure charged to the destination, "
                              + "not the tunnel"
                              + "\n* Status: " + MessageStatusMessage.getStatusString(status).toLowerCase(Locale.US) +
                              " (" + status + ')'
                              + " * Destination: [" + dest.toShortBase32() + ']'
                              + "\n* Timeouts / excused failures: " + _softAttribution.failuresFrom(dest, now)
                              + describeHops(cfg, us) + " / " + _softAttribution.exemptFailuresThrough(hop, now));
                }
            } else {
                cfg.incrementSoftFailures();
            }
        } else {
            cfg.incrementTestFailures();
        }
        int failures = soft ? cfg.getSoftFailures() : cfg.getConsecutiveFailures();
        // Both the per-failure INFO and the crossing WARN are rate-limited per
        // pool. A client racing several tunnels at once turns one congestion
        // event into a status-3 timeout on each of them, and the resulting
        // log flood costs more than the signal is worth: the counters and the
        // pool state already carry the story.
        if (_log.shouldInfo() && !chargeDest && shouldLogSendFailure(now, _lastSendFailureLogTime)) {
            _lastSendFailureLogTime = now;
            // The pool prefix is the destination, so the subject of the verb
            // after the arrow is the tunnel: naming the destination a second
            // time in the prefix is a wasted line, and for an unnamed
            // destination it is the same string twice.
            _log.info(toString() + " -> Data-phase failure on the " +
                      tunnelDirection() + "tunnel" +
                      "\n* Status: " + MessageStatusMessage.getStatusString(status) +
                      " (" + status + ')' +
                      " * Failures now: " + failures +
                      describeHops(cfg, us));
        }
        // Condemning a tunnel only helps if another one is coming. Cached by
        // ProfileOrganizer, so reading it per report is a map hit, not six
        // RateStat lookups.
        double buildSuccess = _context.profileOrganizer().getTunnelBuildSuccess();
        boolean buildStressed = isBuildStressed(buildSuccess);
        boolean overBar = soft
                ? softFailuresCondemn(failures, cfg.getProcessedMessagesCount(),
                                      cfg.getLastRealTraffic(), now,
                                      effectiveSoftRemovalBar(buildStressed))
                : exceedsRemovalThreshold(failures, false, buildStressed);
        if (overBar) {
            // Read the state before failWithCount() changes it. A tunnel that is
            // already condemned has been marked, taken out of selection,
            // replaced and had its hops blamed, so a later failure on its way
            // out is a consequence of that decision, not evidence: re-reporting
            // it put the same WARN pair out for every message the tunnel lost
            // and charged the same hops again for one death.
            if (chargesPeersOnReport(cfg.getTunnelFailed(), cfg.getTestStatus())) {
                if (_log.shouldWarn() && shouldLogSendFailure(now, _lastCondemnWarnTime)) {
                    _lastCondemnWarnTime = now;
                    _log.warn(condemnRow(toString(), tunnelDirection(), failures, soft,
                                         soft ? softCondemnSegments(failures,
                                                    cfg.getProcessedMessagesCount(),
                                                    cfg.getLastRealTraffic(), now)
                                              : Collections.<String>emptyList()));
                }
                failWithCount(cfg, failures);
                tellProfileFailed(cfg);
            }
        } else if (soft && buildStressed && failures > SOFT_REMOVAL_THRESHOLD) {
            // Past the bar we would normally use, held back because the pool
            // has no replacement coming. Say so: an operator looking at a short
            // pool needs to know the tunnels in it were not left there by
            // accident.
            // The WARN is the pool's, not this tunnel's, and it is written once per
            // ensure pass from logStressSpare() with the count of tunnels being
            // kept. This branch is entered once per soft failure per tunnel, so a
            // row here is a row per failure: one pool wrote 11 rows inside the same
            // millisecond, differing only in the failure count of whichever tunnel
            // was being visited. The per-tunnel detail stays at DEBUG.
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Kept a soft-failing tunnel in service" +
                           " * Soft failures: " + failures);
            }
        }
        // Data-phase failure is a liveness signal, but only the signals that
        // actually change pool composition bypass the ensure throttle: a hard
        // failure, the soft degraded-bar crossing, or the bar being crossed.
        // Routine soft timeouts below the bar run the throttled path, so a
        // status-3 flood cannot re-run the ensure body every few seconds while
        // soft-degraded tunnels still inflate getUsableTunnelCount().
        if (_alive && shouldBypassEnsureThrottle(soft, failures, overBar)) {
            ensureSufficientTunnelsNow(_context.clock().now());
        } else if (_alive) {
            ensureSufficientTunnels();
        }
    }

    /**
     * <p>Name the remote hops of a failed tunnel so a data-phase failure is
     * attributable.
     * <p>{@code TunnelInfo#toString()} identifies the tunnel only by nickname,
     * which for a client tunnel is the destination nickname — so every soft
     * failure in a pool looked identical and there was no way to tell whether
     * one peer was failing repeatedly or the failures were spread across the
     * pool. Our own hop is left out: it is the same value on every line, so it
     * reads as one peer being blamed for all of them, and a log line carrying
     * our own hash is an anonymity leak. A peer recurring at the first remote
     * hop across many failures is the one to penalise.
     *
     * @param cfg the tunnel that failed, may be null
     * @param us our own router hash, skipped where it is a hop, may be null
     * @return a {@code "\n* Hops: [a] -> [b]"} bullet, empty when no remote hop
     *         is known. It opens its own bullet - three hop hashes appended to
     *         an already full {@code " * "} line put it past the house limit.
     * @since 0.9.71+
     */
    private static String describeHops(TunnelInfo cfg, Hash us) {
        if (cfg == null) {return "";}
        StringBuilder rv = new StringBuilder(64);
        int len = cfg.getLength();
        for (int hop = 0; hop < len; hop++) {
            Hash peer = cfg.getPeer(hop);
            if (peer == null || peer.equals(us)) {continue;}
            if (rv.length() == 0) {rv.append(" * Hops: ");}
            else {rv.append(" -> ");}
            rv.append('[').append(peer.toShortBase64()).append(']');
        }
        return rv.toString();
    }

    /**
     * <p>The first hop of a tunnel that is not us, for the attribution's second
     * dimension.
     * <p>Once a destination is excused as the common factor, its further
     * timeouts cost the pool nothing, and nothing asks whether they all rode the
     * same peer. Naming one peer per failure is what lets
     * {@link SoftFailureAttribution} notice the pile-up. Our own hop is skipped:
     * it is the same value on every call, so it would collect every failure in
     * the pool and blame the router for its own destinations.
     *
     * @param cfg the tunnel that carried the failed message, may be null
     * @param us our own router hash, skipped where it is a hop, may be null
     * @return the peer to charge alongside the destination, null if the tunnel
     *         has no remote hop to name
     * @since 0.9.72+
     */
    private static Hash firstRemoteHop(TunnelInfo cfg, Hash us) {
        if (cfg == null) {return null;}
        int len = cfg.getLength();
        for (int hop = 0; hop < len; hop++) {
            Hash peer = cfg.getPeer(hop);
            if (peer == null || peer.equals(us)) {continue;}
            return peer;
        }
        return null;
    }

    /**
     * <p>Identify a tunnel by its owning destination's base32 prefix, for the
     * messages that have no pool prefix to carry the identity. Where a message
     * starts with {@link #toString()} the pool prefix is the destination, and
     * the subject after the arrow names the tunnel - the label there would
     * repeat it, and for an unnamed destination repeat it verbatim.
     *
     * @return "Tunnel [base32-8]" for client pools, "Tunnel" for exploratory
     * @since 0.9.71+
     */
    private String tunnelLabel() {
        Hash dest = _settings.getDestination();
        return dest != null ? "Tunnel [" + dest.toShortBase32() + "]" : "Tunnel";
    }

    /**
     * <p>Whether a data-phase failure signal is strong enough to run the
     * ensure body immediately instead of through the throttle gate.
     * Pure decision helper: hard failures and bar-crossing always change
     * pool composition — the tunnel is marked and a replacement starts
     * building. A soft timeout only does so at the degraded-bar crossing,
     * ahead of the marking bar.  Below that bar a status-3 flood is
     * congestion, not evidence that the pool needs rebuilding now.
     *
     * @param soft true when the reported status was a soft send timeout
     * @param failures the failure count just recorded
     * @param overBar true if this failure crossed the tunnel's removal bar
     * @return true to bypass the ensure throttle
     * @since 0.9.71+
     */
    static boolean shouldBypassEnsureThrottle(boolean soft, int failures, boolean overBar) {
        if (overBar) {
            return true;
        }
        if (!soft) {
            return true;
        }
        return failures == SOFT_DEGRADED_FOR_ENSURE;
    }

    /**
     * <p>Whether the status is a soft best-effort send timeout (3).
     * Mirrors OutboundClientMessageOneShotJob.isSoftSendFailure so the
     * pool can pick the higher removal bar without importing the job class.
     *
     * @param status the I2CP MessageStatusMessage failure code
     * @return true for soft send timeouts only
     * @since 0.9.71+
     */
    static boolean isSoftSendFailure(int status) {
        return status == MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE;
    }

    /**
     * <p>Whether cumulative data-phase and TestJob failures exceed the
     * removal threshold.  Hard failures remove when the count is strictly
     * greater than {@link TunnelCreatorConfig#MAX_CONSECUTIVE_TEST_FAILURES};
     * soft send timeouts remove only above {@link #SOFT_REMOVAL_THRESHOLD}.
     *
     * @param failures hard (test+data) or soft failure count
     * @return true if the tunnel should be removed from the pool
     * @since 0.9.71+
     */
    static boolean exceedsRemovalThreshold(int failures) {
        return exceedsRemovalThreshold(failures, false);
    }

    /**
     * <p>Whether the given failure class exceeds its marking bar.
     *
     * @param failures hard (test+data) or soft failure count
     * @param soft true when the reporting status was a soft send timeout
     * @return true if the tunnel should be marked and retained rather than
     *         left selectable
     * @since 0.9.71+
     */
    static boolean exceedsRemovalThreshold(int failures, boolean soft) {
        return exceedsRemovalThreshold(failures, soft, false);
    }

    /**
     * <p>Whether the given failure class exceeds its marking bar, with the soft bar
     * raised while the network is not replacing what this pool condemns.
     *
     * @param failures hard (test+data) or soft failure count
     * @param soft true when the reporting status was a soft send timeout
     * @param buildStressed true when recent builds fail often enough that a
     *                      removed tunnel has no replacement coming; see
     *                      {@link #isBuildStressed(double)}
     * @return true if the tunnel should be marked and retained rather than
     *         left selectable
     * @since 0.9.72+
     */
    static boolean exceedsRemovalThreshold(int failures, boolean soft, boolean buildStressed) {
        int bar = soft ? effectiveSoftRemovalBar(buildStressed)
                       : TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES;
        return failures > bar;
    }

    /**
     * <p>The soft marking bar in force: the normal one, or the doubled one while
     * builds are failing. Kept as a function of the stress flag so the two bars
     * cannot drift apart and the pre-emptive build window
     * ({@link #SOFT_DEGRADED_FOR_ENSURE} to the removal bar) stays visible.
     *
     * @param buildStressed true when recent builds fail often enough that a
     *                      removed tunnel has no replacement coming
     * @return the soft failure count at which a tunnel is marked
     */
    static int effectiveSoftRemovalBar(boolean buildStressed) {
        return buildStressed ? SOFT_REMOVAL_THRESHOLD_STRESSED : SOFT_REMOVAL_THRESHOLD;
    }

    /**
     * <p>Pure decision: does a soft-failure streak condemn the tunnel, given how
     * much traffic that same tunnel carried?
     * <p>The count bar is a share with the denominator left out. A status-3
     * timeout says the destination never ACKed, so a pool whose clients send to
     * many destinations that do not answer puts the same count on every tunnel
     * it owns, and the bar condemns all of them — measured on a live router on
     * 2026-12-08 as 1,160 condemnations in 56 minutes against a build success of
     * 0.125. Dividing the count by the messages pumped through the tunnel since
     * it was built is what separates a tunnel dropping its sends from a tunnel
     * carrying a lot of traffic to dead peers.
     * <p>The denominator is a lifetime count, so a tunnel that has gone quiet
     * keeps the traffic it earned while it was working; past
     * {@link SoftFailureAttribution#WINDOW_MS} without real traffic the count
     * stands on its own again. A tunnel that never carried traffic at all is
     * condemned on the count, which is the case the bar was written for.
     * <p>Only the condemnation is gated. The degraded count that starts a
     * replacement building ({@link #SOFT_DEGRADED_FOR_ENSURE}) still reads the raw
     * streak, so a busy tunnel that is failing is replaced without being pulled
     * out of service.
     *
     * @param softFailures the tunnel's soft-failure streak, already incremented
     * @param messages messages pumped through this tunnel since it was built,
     *                 from {@link TunnelInfo#getProcessedMessagesCount()}
     * @param lastRealTraffic when this tunnel last carried real traffic, in ms
     *                        since the epoch, or 0 if it never has
     * @param now current time in ms since the epoch
     * @param bar the count bar in force, from
     *            {@link #effectiveSoftRemovalBar(boolean)}
     * @return true to mark the tunnel failing
     * @since 0.9.72+
     */
    static boolean softFailuresCondemn(int softFailures, int messages, long lastRealTraffic,
                                       long now, int bar) {
        if (softFailures <= bar) {return false;}
        // Quiet for the whole soft-failure window: the lifetime denominator is
        // stale, and a tunnel nobody sent through has no traffic to weigh.
        if (lastRealTraffic <= 0 || now - lastRealTraffic >= SoftFailureAttribution.WINDOW_MS)
            {return true;}
        return (long) softFailures * SOFT_FAILURE_MESSAGE_TOLERANCE > messages;
    }

    /**
     * <p>The traffic the rate gate weighed, as the measurements beside the row that
     * condemns a tunnel on soft failures.
     * <p>The row otherwise reports a count and nothing else, and a count cannot
     * be read: 15 timeouts on a tunnel that carried 20 sends and 15 timeouts on
     * one that carried 3,000 are different findings, and the second is not a
     * finding about the tunnel at all. Printing the denominator the gate used is
     * also how the tolerance in {@link #SOFT_FAILURE_MESSAGE_TOLERANCE} gets
     * checked against live traffic after a deploy.
     * <p>The two traffic labels are deliberately different, because the two
     * counters are. The count is every message that passed through the tunnel,
     * a test round included; the age is {@link
     * net.i2p.router.tunnel.TunnelCreatorConfig#getLastRealTraffic()}, stamped
     * only where user data was delivered. A live router wrote "Carried: 352
     * messages * Last traffic: Never", which reads as a contradiction until the
     * reader knows the 352 were tests - so the age says what kind of traffic it
     * has never seen.
     *
     * @param softFailures the streak that crossed the bar
     * @param messages messages pumped through the tunnel since it was built
     * @param lastRealTraffic when it last carried real traffic, in ms since the
     *                        epoch, or 0 if it never has
     * @param now current time in ms since the epoch
     * @return the segments naming the traffic, the failing share and how long ago the
     *         tunnel last carried real data, in order
     * @since 0.9.72+
     */
    static List<String> softCondemnSegments(int softFailures, int messages, long lastRealTraffic,
                                            long now) {
        // A tenth of a percent, so a busy tunnel's 0.5% does not read as 0%, and
        // written without a decimal point only when there is nothing after it.
        long tenthPct = Math.min(1000, Math.round(1000d * softFailures / Math.max(1, messages)));
        String share = tenthPct % 10 == 0 ? Long.toString(tenthPct / 10)
                                          : tenthPct / 10 + "." + tenthPct % 10;
        List<String> segs = new ArrayList<>(3);
        segs.add("Carried: " + messages + " messages");
        segs.add("Share failed: " + share + '%');
        segs.add("Last real data: " +
                 (lastRealTraffic > 0 ? DataHelper.formatDuration(now - lastRealTraffic) : "Never"));
        return segs;
    }

    /**
     * <p>The row for a tunnel condemned past a failure bar, with the evidence beside
     * it.
     * <p>Hand-joined, the cumulative form ran 110 columns on a live router - pool
     * label, finding and explanation in one unbreakable run - and the soft form hung
     * its three measurements behind one continuation marker, where the packer could
     * not re-break them.
     *
     * @param pool the pool's own label, the subject of the row
     * @param direction {@link #tunnelDirection()}, empty for an exploratory pool
     * @param failures failures counted against the tunnel
     * @param soft true if the bar crossed was the soft-failure one
     * @param detail the traffic evidence, from {@link #softCondemnSegments}, empty for
     *               the cumulative bar
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String condemnRow(String pool, String direction, int failures, boolean soft,
                             List<String> detail) {
        List<String> segs = new ArrayList<>(4);
        if (!soft)
            segs.add("Counted: data phase + test");
        segs.addAll(detail);
        return Log.packRow(pool + " -> Marked " + direction + "tunnel failing after " +
                           failures + (soft ? " soft failures" : " cumulative failures"), segs);
    }

    /**
     * <p>Whether recent tunnel builds fail often enough that condemning a tunnel
     * makes the pool shorter rather than healthier.
     * <p>An unknown ratio (no builds settled in the window) is not stress: a
     * router that has not built anything yet has no evidence to act on, and
     * treating silence as failure would hold every pool at the raised bar.
     *
     * @param buildSuccess build-success ratio [0.0, 1.0], NaN when unknown
     * @return true if removal should be held back
     * @since 0.9.72+
     */
    static boolean isBuildStressed(double buildSuccess) {
        return !Double.isNaN(buildSuccess) &&
               buildSuccess > 0 &&
               buildSuccess < BUILD_STRESS_RATIO;
    }

    /**
     * <p>Whether a soft failure count crosses the soft marking bar. Exposed so a
     * test can assert that a saturated soft streak still condemns, without
     * duplicating the threshold.
     *
     * @param failures soft failure count
     * @return true if the tunnel should be marked and retained
     * @since 0.9.71+
     */
    public static boolean exceedsSoftRemovalThreshold(int failures) {
        return exceedsRemovalThreshold(failures, true);
    }

    /**
     * <p>The soft failure count that marks a tunnel for retention. Exposed so a
     * test can assert that the soft streak ceiling sits above the bar it exists
     * to cross.
     *
     * @return the soft removal bar
     * @since 0.9.71+
     */
    public static int softRemovalThreshold() {
        return SOFT_REMOVAL_THRESHOLD;
    }

    /**
     * <p>Does this pool publish a LeaseSet to the network?
     * Structural: inbound + non-exploratory. Additionally, for
     * I2CP pools, the session's {@code i2cp.dontPublishLeaseSet} option
     * can suppress publication.
     *
     * @return true if this pool's tunnels are published as a LeaseSet, which
     *         requires a server pool with a known destination whose session does
     *         not set {@code i2cp.dontPublishLeaseSet}
     */
    private boolean publishesLeaseSet() {
        if (!isServerPool()) {return false;}
        Hash dest = _settings.getDestination();
        if (dest == null) {return false;}
        return _context.clientManager().shouldPublishLeaseSet(dest);
    }

    /**
     * <p>Marks a tunnel as failed and schedules its replacement.
     *
     * @param cfg the failed tunnel
     */
    private void fail(TunnelInfo cfg) {
        failWithCount(cfg, cfg.getConsecutiveFailures());
    }

    /**
     * <p>Whether a failure report is a repeat of a condemnation already made.
     * <p>A condemned tunnel is retained until it expires and is replaced
     * immediately, so it keeps receiving work and keeps reporting failures for
     * its whole remaining lifetime. Re-processing those reports only re-logs,
     * asks the pool for a replacement it already has, and lets the failure
     * counter of a retained tunnel climb without bound.
     * <p>The test is "would {@code fail()} change anything", not "is this the
     * terminal state". A soft-only cascade marks the tunnel FAILING and leaves
     * it there; requiring the hard counter to be tripped as well meant a
     * retained-but-soft-failing tunnel was re-condemned on every subsequent
     * status-3 timeout, and the observed effect was one WARN per failure with
     * the count running past a thousand on a single tunnel inside an hour.
     * <p>The one case that must still proceed is the escalation from a
     * soft-only FAILING tunnel to a hard FAILED one, because that is the report
     * which actually removes the tunnel from selection.
     *
     * @param isDead whether the tunnel's hard failure counter is tripped
     * @param status the tunnel's current test status, may be null
     * @return true when this report adds nothing
     * @since 0.9.71+
     */
    static boolean alreadyCondemned(boolean isDead, TunnelTestStatus status) {
        if (status == TunnelTestStatus.FAILED)
            return true;
        // Soft-only condemnation: re-marking FAILING is a no-op. Escalate only
        // when the hard counter is tripped and FAILED is therefore the new state.
        return status == TunnelTestStatus.FAILING && !isDead;
    }

    /**
     * <p>Whether an over-bar send-failure report is new evidence: it condemns the
     * tunnel, warns once, and charges its hops. A tunnel that is already
     * condemned has been marked, excluded from selection, had a replacement
     * requested and had its hops blamed, so every later failure on its way out
     * is a consequence of that decision, not fresh evidence. Re-reporting it
     * put the same WARN pair out for every message that died on the tunnel and
     * charged the same hops again and again for one tunnel's known death, which
     * is what pulled a whole pool's peers down while it was collapsing.
     * <p>The escalation from a soft-only FAILING tunnel to a hard FAILED one is
     * new evidence and does charge the hops, because that is the report that
     * actually removes the tunnel from selection.
     *
     * @param isDead whether the tunnel's hard failure counter is tripped
     * @param status the tunnel's current test status, may be null
     * @return true when this report condemns the tunnel and charges its hops
     * @since 0.9.72+
     */
    static boolean chargesPeersOnReport(boolean isDead, TunnelTestStatus status) {
        return !alreadyCondemned(isDead, status);
    }

    /**
     * <p>Mark a failing tunnel for retention using the count that triggered the
     * decision.  Soft removals pass the soft counter while
     * getConsecutiveFailures() may still be 0. Fail() would no-op on the
     * hard counter alone.
     * <p>
     * The tunnel is marked, not dropped: {@link #passesScanGates(TunnelInfo,
     * long, boolean)} and the usable counts already exclude FAILING and
     * FAILED tunnels, so it stops receiving work and stops holding a good
     * slot, while {@link #addTunnel(TunnelInfo)} keeps building replacements
     * against the usable count rather than the raw pool size.  The tunnel
     * then either carries real traffic — {@link #clearFailingOnTraffic}
     * promotes it back to GOOD once the traffic marker is fresh — or ages
     * out with the rest of its generation.
     *
     * @param cfg the tunnel that failed
     * @param failures the count that exceeded the removal bar
     */
    private void failWithCount(TunnelInfo cfg, int failures) {
        if (failures <= 1) {return;}
        boolean isDead = cfg.getTunnelFailed();
        if (alreadyCondemned(isDead, cfg.getTestStatus())) {
            // Already condemned, already excluded from selection, and the
            // replacement was already requested the first time this happened.
            // Repeating it only re-logs, asks for a second replacement the
            // pool does not need, and lets a retained-but-dead tunnel's
            // failure count keep climbing. The escalation that matters — a
            // soft-only failure turning a FAILING tunnel into a FAILED one —
            // does not match this guard, because the status is not FAILED yet.
            return;
        }
        if (isDead) {
            // setTestFailed() derives FAILED from the hard counter, which is
            // the state that already excludes this tunnel from selection.
            cfg.setTestFailed();
        } else {
            // Soft-only failures leave the hard counter at 0, so setTestFailed()
            // would report GOOD and the tunnel would keep being selected.
            cfg.setTestFailing();
        }
        // This condemnation came from sends, not from a test, so the test is the
        // arbiter of whether the tunnel is really broken. Ask for it now: the
        // tunnel is out of selection either way, and a passing round is the only
        // thing that puts it back.
        if (cfg instanceof TunnelCreatorConfig) {
            ((TunnelCreatorConfig) cfg).requestExpeditedTest();
        }
        if (_log.shouldWarn()) {
            _log.warn(toString() + " -> Marked " + tunnelDirection() + "tunnel " +
                      (isDead ? "failed" : "failing") + ", retained until expiry"
                      + "\n* Failures: " + failures + " * Remaining tunnels: " + size());
        }
        // Retention is a liveness signal: capacity must recover immediately,
        // not on the throttled schedule removeTunnel() used to drive.
        if (_alive) {ensureSufficientTunnelsNow(_context.clock().now());}
    }

    /**
     * <p>Force a tunnel to fail immediately and trigger a replacement build.
     * Used when rotation is saturated and the pool has no viable
     * alternative tunnels. This bypasses the incremental failure counter
     * and marks the tunnel conclusively dead, so the pool builds a
     * replacement without waiting for multiple failure reports.
     *
     * @param cfg the tunnel to force-fail
     * @since 0.9.71+
     */
    public void forceTunnelFailure(TunnelInfo cfg) {
        if (cfg == null || cfg.getTunnelFailed()) {return;}
        // Mark as conclusively dead so fail() reports FAILED and the pool
        // stops selecting it
        ((TunnelCreatorConfig) cfg).tunnelFailedCompletely();
        fail(cfg);
    }

    /**
     * <p>Defer LeaseSet republish so rapid consecutive failures in server pools
     * are batched into a single LeaseSet update. Uses a boolean gate so that
     * multiple failures within the 10s debounce window only trigger one
     * republish.
     */
    private synchronized void scheduleDeferredLeaseSetRepublish() {
        if (_leaseSetRepublishPending) {
            // Already scheduled within the debounce window, no change
            return;
        }
        _leaseSetRepublishPending = true;
        _context.simpleTimer2().addEvent(new LeaseSetRepublishEvent(), 10000);
    }

    /** <p>Republishes the lease set after a delay. */
    private class LeaseSetRepublishEvent extends SimpleTimer2.TimedEvent {
        /** <p>Republishes the tunnel's lease set in time. */
        private LeaseSetRepublishEvent() {}

        /**
         * <p>Republish the LeaseSet and prune non-good tunnels.
         */
        public void timeReached() {
            _leaseSetRepublishPending = false;
            refreshLeaseSet(true);
            pruneNonGoodTunnels();
        }
    }

    /**
     * <p>Blame all peers in tunnel, with a probability
     * inversely related to tunnel length
     * Enhanced with intelligent blame distribution and recovery consideration.
     * Also schedules priority peer tests so failed peers are quickly
     * identified and evicted from fast/high capacity tiers.
     * @param cfg the failed tunnel
     */
    private void tellProfileFailed(TunnelInfo cfg) {
        int len = cfg.getLength();
        if (len < 2) {return;}
        int start = 0;
        int end = len;
        if (cfg.isInbound()) {end--;}
        else {start++;}

        long uptime = _context.router().getUptime();
        long startupTime = getStartupTime(_context);
        int consecutiveFailures = _consecutiveBuildTimeouts.get();

        List<Hash> peersToTest = null;
        for (int i = start; i < end; i++) {
            int pct = computeBlamePct(cfg, i, len, start, consecutiveFailures);
            Hash peer = cfg.getPeer(i);
            logPeerBlame(peer, pct, uptime, startupTime, consecutiveFailures);
            _context.profileManager().tunnelFailed(peer, pct);
            peersToTest = collectPeerForPriorityTest(peersToTest, peer, end - start, startupTime);
        }
        schedulePriorityPeerTests(peersToTest);
    }

    /**
     * <p>Compute the blame percentage for a peer in a failed tunnel.
     * Inbound peers in longer tunnels get doubled blame at the entry
     * peer and halved elsewhere; heavy failure streaks reduce the
     * blame by 25% with a 15% floor.
     *
     * @param cfg the failed tunnel being blamed
     * @param i the hop index of the peer to blame, 0-based
     * @param len the tunnel's hop count including this router, at least 2
     * @param start the first blamable hop index: 1 for an outbound tunnel, which
     *              skips our own gateway, 0 for an inbound one
     * @param consecutiveFailures the pool's consecutive build-timeout count, above
     *                            6 of which the blame is cut by 25%
     * @return the blame percentage handed to ProfileManager, 15-200
     */
    private int computeBlamePct(TunnelInfo cfg, int i, int len, int start, int consecutiveFailures) {
        int pct = 100/(len-1);

        // Standard blame logic - avoid over-complex reductions
        if (cfg.isInbound() && len > 2) {
            if (i == start) {pct *= 2;}
            else {pct /= 2;}
        }

        // Only moderate reduction for high failure scenarios
        if (consecutiveFailures > 6) {
            pct = Math.max(pct * 3 / 4, 15); // Reduce by 25%, minimum 15% blame
        }
        return pct;
    }

    /**
     * <p>Log the blame assignment for a peer, gated on startup being
     * complete, warn logging being enabled and an active failure streak.
     *
     * @param peer the peer being blamed, may be null for a short tunnel
     * @param pct the blame percentage from computeBlamePct
     * @param uptime the router's uptime in ms
     * @param startupTime the router's startup time in ms, ms since the epoch
     * @param consecutiveFailures the pool's consecutive build-timeout count; below
     *                            6 nothing is logged
     */
    private void logPeerBlame(Hash peer, int pct, long uptime, long startupTime, int consecutiveFailures) {
        if (peer != null && uptime > startupTime && _log.shouldWarn() && consecutiveFailures > 5) {
            // One entry per blamed peer, and this runs over every hop of the
            // tunnel, so a single failed build emits a line per hop. Throttled:
            // 954 lines in 22 minutes, 785 of them inside one minute.
            _log.warnThrottled("pool-peer-blame",
                               toString() + " -> Blaming the gateway for the failed tunnel"
                               + "\n* Penalty: " + pct + "% * Consecutive failures: " + consecutiveFailures
                               + " * Peer: [" + peer.toShortBase64() + "]");
        }
    }

    /**
     * <p>Collect a peer for priority testing, capped at 3 distinct peers.
     * The sooner bad peers are retested, the sooner they drop from
     * fast/high capacity tiers.
     * @param peersToTest the running list, or null before the first collect
     * @param peer the peer to queue, skipped when null
     * @param peersInTunnel the number of blamable peers in the tunnel, used only to
     *                      size the list
     * @param startupTime the router's startup time in ms; no peer is queued before
     *                    that moment has passed
     * @return the updated list, or null when nothing has been queued yet
     */
    private List<Hash> collectPeerForPriorityTest(List<Hash> peersToTest, Hash peer, int peersInTunnel, long startupTime) {
        if (peer != null && _context.clock().now() > startupTime) {
            if (peersToTest == null) {peersToTest = new ArrayList<>(Math.min(peersInTunnel, 3));}
            if (peersToTest.size() < 3 && !peersToTest.contains(peer)) {peersToTest.add(peer);}
        }
        return peersToTest;
    }

    /**
     * <p>Schedule the collected peers for priority testing if the peer
     * test job is available.
     *
     * @param peersToTest the peers to schedule, skipped when null or empty
     */
    private void schedulePriorityPeerTests(List<Hash> peersToTest) {
        if (peersToTest != null && !peersToTest.isEmpty()) {
            PeerTestJob testJob = _context.peerManager().getPeerTestJob();
            if (testJob != null) {
                testJob.schedulePriorityTests(peersToTest);
                if (_log.shouldInfo()) {
                    _log.info("Scheduled " + peersToTest.size() + " priority peer tests from " + toString() + " failure");
                }
            }
        }
    }

    /**
     * <p>Give this pool's bandwidth stat an event: what it moved per second in its own
     * direction since the last one.
     * <p>Measured from the pool's byte counters, which is what the stat is labelled
     * "(B/s)" with. The number written here used to be processed messages times 1024 -
     * an approximation from when a message was assumed to be a kilobyte - and it was
     * only written when a tunnel left the pool, so measured over one boot every hosted
     * destination's stat reported no events at all, including a pool that carried
     * 1.1&nbsp;GB, and {@link #getAvgBWPerTunnel()} had nothing to read.
     * <p>Sampled on the coalesce interval beside {@link #sampleByteRates()}, and again
     * when tunnels leave, so a pool reports on a schedule rather than only when it
     * happens to replace a tunnel.
     *
     * @param now the current time in ms, from the router's clock
     * @param bytesIn the pool's received-byte total now, as
     *                {@link #getLifetimeBytesIn()} returns it
     * @param bytesOut the pool's sent-byte total now, as
     *                 {@link #getLifetimeBytesOut()} returns it
     */
    private void recordByteRate(long now, long bytesIn, long bytesOut) {
        long et = now - _lastRateUpdate;
        if (et < RATE_SAMPLE_MIN_MS) {
            return;
        }
        long bytes = _settings.isInbound() ? bytesIn : bytesOut;
        _context.statManager().addRateData(_rateName,
                                          byteRatePerSecond(bytes, _lastRateBytes, et));
        _lastRateUpdate = now;
        _lastRateBytes = bytes;
    }

    /**
     * <p>Pure decision: the rate to record for one direction of one pool.
     *
     * @param bytesNow the direction's byte total at this sample
     * @param bytesAtEvent the same total at the previous stat event
     * @param elapsedMs ms between the two
     * @return bytes per second; 0 for an idle pool, a non-positive interval, or
     *         counters that went backwards on a pool rebuilt under them
     */
    static long byteRatePerSecond(long bytesNow, long bytesAtEvent, long elapsedMs) {
        long delta = bytesNow - bytesAtEvent;
        if (elapsedMs <= 0 || delta <= 0) {
            return 0;
        }
        return delta * 1000 / elapsedMs;
    }

            /** <p>No-op for outbound and exploratory pools. */
    void refreshLeaseSet() {
        refreshLeaseSet(false);
    }

    /**
     * <p>Proactively republish the LeaseSet when all tunnels are healthy (all &gt; 5 min expiry).
     * This ensures the LeaseSet always has fresh lifetime and prevents orphaned LeaseSets
     * where the LeaseSet is technically valid but all leases have expired.
     * <p>
     * Unlike {@link #refreshLeaseSet()} which republishes when tunnels are EXPIRING SOON,
     * this republishes when tunnels are ALL HEALTHY to reset the LeaseSet lifetime.
     * <p>
     * Called for every alive pool on every build loop iteration, so the cheap
     * checks (throttle timestamp, then usable count) run before anything that
     * takes the pool-wide tunnel lock.
     *
     * @since 0.9.71+
     */
    void proactiveRepublishIfHealthy() {
        if (!isServerPool() || !_alive) {
            return;
        }

        long now = _context.clock().now();
        long threeMinutes = 3L * 60 * 1000;

        // Rate limit first. This runs for every alive pool on every 15s build
        // loop iteration, and every check below it walks the tunnel list under
        // the pool-wide _tunnelsLock, so gating on the cheap timestamp here is
        // what keeps a republish cycle from costing a lock walk per pool every
        // 15 seconds. Checked before countAllHealthyTunnels() because that walk
        // has no side effect that the republish depends on - it only counts.
        long lastPublish = _lastLeaseSetPublishTime;
        if (lastPublish > 0 && now - lastPublish < threeMinutes) {
            return;
        }

        // A pool below its quantity has nothing healthy to advertise, and
        // refreshLeaseSet() owns the below-quantity case, so skip before
        // taking the lock again.
        if (getUsableTunnelCount() < _settings.getQuantity()) {
            return;
        }

        long expiryThreshold = now + threeMinutes;
        // Only republish if we have tunnels and they're all healthy
        int tunnelCount = countAllHealthyTunnels(now, expiryThreshold);
        if (tunnelCount <= 0) {
            return;
        }

        // Don't republish during attacks (low build success)
        double buildSuccess = _context.profileOrganizer().getTunnelBuildSuccess();
        if (buildSuccess < 0.40) {
            return;
        }

        LeaseSet ls;
        _tunnelsLock.lock();
        try {ls = locked_buildNewLeaseSet();} finally {_tunnelsLock.unlock();}
        if (ls != null && ls.getLeaseCount() >= _settings.getQuantity() / 2) {
            if (_log.shouldInfo()) {
                _log.info("Proactive republish: all " + tunnelCount + " tunnels healthy, refreshing LeaseSet lifetime");
            }
            _lastLeaseSetPublishTime = now;
            requestLeaseSet(ls);
        }
    }

    /**
     * <p>Count unexpired tunnels when all of them expire beyond the given
     * threshold.
     * <p>Applies the same zombie exclusion as {@link #getHealthyTunnelCount} and
     * {@link #getUsableTunnelCount}, but deliberately records no rate stat: this
     * is a yes/no probe for the lease republish decision, and it can return early
     * with 0 as soon as it meets a near-expiry tunnel, so its total is not a
     * settled count and a rate built from it would mix partial walks with complete
     * ones. The two settled counts above are where the zombie total belongs.
     *
     * @param now the current time in ms, from the router's clock
     * @param expiryThreshold ms since the epoch; a tunnel expiring before this
     *                        count makes the whole probe return 0
     * @return the number of unexpired tunnels, or 0 if any unexpired
     *         tunnel expires within the threshold
     */
    private int countAllHealthyTunnels(long now, long expiryThreshold) {
        int tunnelCount = 0;
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : _tunnels) {
                if (t.getExpiration() > now) {
                    // Zombie exclusion, consistent with the other two health counts.
                    if (!isLocalHopUnreachable(t)) {tunnelCount++;}
                    if (t.getExpiration() > expiryThreshold) {
                        continue;
                    }
                    // At least one tunnel expiring soon, let existing logic handle it
                    return 0;
                }
            }
        } finally {_tunnelsLock.unlock();}
        return tunnelCount;
    }

    /**
     * <p>Refresh the LeaseSet, throttled to prevent flooding but not on initial creation.
     * Public so the netdb facade can nudge local-dest refresh on accessLeaseSet.
     * @param force if true, bypass throttle (for critical refresh when below minimum or near expiry)
     */
    public void refreshLeaseSet(boolean force) {
        // Skip LeaseSet refresh for ping tunnels - they're short-lived and don't publish LeaseSets
        if (isPingPool()) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping LeaseSet refresh (ping tunnel)");
            }
            return;
        }

        if (isServerPool()) {
            long now = _context.clock().now();

            // Track first publication locally instead of checking NetDB —
            // LeaseSets are sent to the client asynchronously and may not
            // be stored in NetDB yet when this check runs, causing every
            // call to auto-force and bypass the throttle.
            Boolean effectiveForce = resolveRefreshForce(now, force);
            if (effectiveForce == null) {
                return;
            }
            _lastRefreshTime = now;
            if (_log.shouldDebug()) {
                _log.debug(refreshRow(toString(), effectiveForce, size()));
            }
            publishRefreshedLeaseSet(now);
            // On each publish cycle, clean out tunnels that haven't passed
            // testing so ensureSufficientTunnels() builds replacements.
            pruneNonGoodTunnels();
        }
    }

    /**
     * <p>Resolve whether this refresh must bypass the throttle, or defer it.
     * When the published LeaseSet is missing (already expired) or will
     * expire before the deferred refresh fires, throttling would leave the
     * network with a stale/expired LeaseSet for the rest of the throttle
     * window — force the refresh now instead so the new LeaseSet is pushed
     * to the republish queue immediately.  lookupLeaseSetLocally() returns
     * null once the published LeaseSet expires, so null means it is stale.
     * <p>
     * A set that is current by date but has lost a third of its tunnels to
     * this pool's churn is forced the same way, by {@link
     * #advertisedSetIsStale(long)} - see that method for why waiting for the
     * date leaves the destination unreachable through the propagation window.
     * <p>
     * Note: {@link #shouldDeferRefresh(long)} has the side effect of
     * scheduling a deferred refresh, so it must only run when throttled
     * and not already forced.
     *
     * @param now current time in ms
     * @param force caller-supplied force flag
     * @return null to defer this refresh, otherwise the effective force flag
     * @since 0.9.71+ (extracted from refreshLeaseSet to reduce complexity)
     */
    private Boolean resolveRefreshForce(long now, boolean force) {
        boolean hasPublishedBefore = _lastRefreshTime > 0;
        if (!force && !hasPublishedBefore) {
            force = true;
        }
        // A LeaseSet can be current by date and still advertise tunnels this pool
        // has dropped - pruned non-GOOD, expired zombies, scheduled early expiry.
        // Force past the throttle as soon as a third of the advertised leases are
        // gone, so the replacement is on the floodfills while the old set can
        // still carry a connection.
        if (!force && advertisedSetIsStale(now)) {
            force = true;
        }
        if (isRefreshThrottled(now) && !force) {
            if (shouldDeferRefresh(now)) {
                return null;
            }
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Forcing the LeaseSet refresh, published LeaseSet" +
                           " missing or expiring");
            }
            force = true;
        }
        return force;
    }

    /**
     * <p>Fraction of the advertised LeaseSet's leases that may name tunnels this
     * pool has already dropped before the pool republishes to replace it.
     * <p>Thirty percent, deliberately well short of "none of them left": a
     * published LeaseSet has to be re-flooded to the floodfills and re-fetched by
     * the peers that will carry a connection to us, and that propagation is only
     * covered while the old set still works. Republishing once the advertised set
     * has already lost every tunnel means the network routes to dead tunnels for
     * the whole propagation window - the hosted destination is unreachable, not
     * merely advertised late.
     *
     * @since 0.9.72+
     */
    static final double ADVERTISED_CHURN_FLOOR = 0.30D;

    /**
     * <p>Shortest wall time (ms) between two republishes forced by
     * {@link #advertisedSetIsStale(long)}. A server pool turns over roughly one
     * tunnel every couple of minutes, so without a floor the churn threshold
     * would be crossed again within a minute of each publish.
     *
     * @since 0.9.72+
     */
    static final long STALE_ADVERTISED_REPUBLISH_MS = 60 * 1000L;

    /**
     * <p>Pure decision: has this pool's churn taken the advertised LeaseSet past
     * {@link #ADVERTISED_CHURN_FLOOR}, and is the last publish old enough that
     * another one is not a storm?
     * <p>Counted per advertised lease, matched by the gateway <em>and</em> the tunnel
     * id it names - the identity {@link #holdsLeaseTunnel(Hash, TunnelId, long)} and
     * the send path use. Gateway identity alone is not enough: a pool that rebuilds
     * its tunnels keeps its gateways in the rotation, so a set whose every tunnel id
     * has been replaced still looks untouched when only the gateways are compared.
     * <p>A pool with no live tunnel is stale when it has published before - the
     * advertised set then names nothing we hold, and that is the case the throttle
     * is worst at, since the set stays current by date for minutes after the last
     * tunnel behind it dies. It is not stale while it has never published: the
     * below-quantity path owns that case, and publishing an empty LeaseSet would
     * make the destination unreachable rather than early.
     *
     * @param advertisedCount leases in the LeaseSet the network holds for us
     * @param liveCount advertised leases that still name a live tunnel of this pool
     * @param lastPublishMs when this pool last published, 0 when it never has
     * @param nowMs current time in ms
     * @param boundMs the floor between forced republishes, {@link
     *                #STALE_ADVERTISED_REPUBLISH_MS}
     * @return true to republish now rather than wait for the throttle
     * @since 0.9.72+
     */
    static boolean advertisedSetIsStale(int advertisedCount, int liveCount, long lastPublishMs,
                                        long nowMs, long boundMs) {
        if (advertisedCount <= 0) {return false;}
        if (liveCount <= 0 && lastPublishMs <= 0) {return false;}
        if (lastPublishMs > 0 && nowMs - lastPublishMs < boundMs) {return false;}
        int gone = advertisedCount - liveCount;
        return gone >= advertisedCount * ADVERTISED_CHURN_FLOOR;
    }

    /**
     * <p>Whether the LeaseSet the network holds for this destination has lost more
     * than {@link #ADVERTISED_CHURN_FLOOR} of its tunnels to this pool's churn.
     * <p>Nothing else notices this. The throttle forces on a LeaseSet that is
     * missing or expiring by <i>date</i>, and the prune keeps tunnels that are
     * published - so a set whose leases were pruned, zombied or scheduled for
     * early expiry stays "valid" for minutes after the tunnels behind it are gone.
     * Measured on a live router on 2026-12-23: one hosted pool published at
     * 14:11, 14:20, 14:21 and 14:33 while about ten of its tunnels were pruned or
     * cleaned up as expired zombies in the same window, nothing published for the
     * next 17 minutes, and 94 of 101 connects to that destination died with an
     * unanswered SYN.
     *
     * @param now current time in ms
     * @return true to force the refresh past the throttle
     * @since 0.9.72+
     */
    private boolean advertisedSetIsStale(long now) {
        Hash dest = _settings.getDestination();
        if (dest == null) {return false;}
        LeaseSet published = _context.netDb().lookupLeaseSetLocally(dest);
        // null means the set has already expired, and the expiring-set path
        // above forces for that; an absent set is not a churn signal.
        if (published == null) {return false;}
        int[] counts = advertisedCarryCounts(published, liveTunnelIds(now));
        int advertised = counts[0];
        if (advertised <= 0) {return false;}
        int still = counts[1];
        if (!advertisedSetIsStale(advertised, still, _lastLeaseSetPublishTime, now,
                                  STALE_ADVERTISED_REPUBLISH_MS)) {
            return false;
        }
        if (_log.shouldInfo()) {
            _log.info(toString() + " -> Advertised LeaseSet names tunnels we dropped, republishing"
                      + "\n* Advertised: " + advertised + " leases * Still carrying: " + still +
                      " * Same gateway: " + counts[2] + stalePublishAge(now));
        }
        return true;
    }

    /**
     * <p>Counts how much of the LeaseSet the network holds for us still names a
     * tunnel this pool holds. A lease is matched by its gateway <em>and</em> its
     * tunnel id, the pair {@link #holdsLeaseTunnel(Hash, TunnelId, long)} answers
     * with and the pair the send path asks about before it rides a lease, so the
     * pool cannot believe an advertisement is live that every sender it hands out
     * is about to find dead.
     *
     * @param published the LeaseSet the network holds for us, null when we have none
     * @param live this pool's live tunnel ids by gateway, from {@link
     *             #liveTunnelIds(long)}
     * @return three counts in an array: the advertised leases, those still carrying,
     *         and those at a gateway this pool still holds - a superset of the
     *         second, whose gap is the churn that gateway identity alone hides
     * @since 0.9.72+
     */
    static int[] advertisedCarryCounts(LeaseSet published, Map<Hash, Set<TunnelId>> live) {
        int advertised = published == null ? 0 : published.getLeaseCount();
        int still = 0;
        int atLiveGateway = 0;
        for (int i = 0; i < advertised; i++) {
            Lease lease = published.getLease(i);
            Set<TunnelId> ids = live.get(lease.getGateway());
            if (ids == null) {continue;}
            atLiveGateway++;
            if (ids.contains(lease.getTunnelId())) {still++;}
        }
        return new int[] {advertised, still, atLiveGateway};
    }

    /**
     * <p>The publish-age segment of the stale-advertised log row, omitted when
     * this pool has never published - an unpublished pool has no age to report
     * and a raw timestamp reads as nothing.
     *
     * @param now current time in ms
     * @return a {@code " * Since publish: 17m"} segment, or an empty string
     * @since 0.9.72+
     */
    private String stalePublishAge(long now) {
        if (_lastLeaseSetPublishTime <= 0) {return "";}
        return " * Since publish: " + DataHelper.formatDuration(now - _lastLeaseSetPublishTime);
    }

    /**
     * <p>This pool's tunnels that are still usable, keyed by gateway and holding the
     * tunnel ids they were built with. This is the set an advertised lease has to
     * match, gateway <em>and</em> id, to still carry a connection to us - the same
     * pair {@link #holdsLeaseTunnel(Hash, TunnelId, long)} answers with.
     *
     * @param now current time in ms
     * @return the live tunnel ids by gateway, empty when the pool holds no live tunnel
     * @since 0.9.72+
     */
    private Map<Hash, Set<TunnelId>> liveTunnelIds(long now) {
        Map<Hash, Set<TunnelId>> rv = new HashMap<>(4);
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : _tunnels) {
                if (t.getExpiration() <= now || t.getTunnelFailed()) {continue;}
                Hash gw = t.getPeer(0);
                TunnelId id = t.getReceiveTunnelId(0);
                if (gw == null || id == null) {continue;}
                Set<TunnelId> ids = rv.get(gw);
                if (ids == null) {
                    ids = new HashSet<>(2);
                    rv.put(gw, ids);
                }
                ids.add(id);
            }
        } finally {_tunnelsLock.unlock();}
        return rv;
    }

    /**
     * <p>Build the current LeaseSet from the pool and publish it, pruning
     * tunnels that were dropped from the LeaseSet.
     * @param now current time in ms
     * @since 0.9.71+ (extracted from refreshLeaseSet to reduce complexity)
     */
    private void publishRefreshedLeaseSet(long now) {
        LeaseSet ls;
        _tunnelsLock.lock();
        try {ls = locked_buildNewLeaseSet();} finally {_tunnelsLock.unlock();}
        if (ls != null) {
            requestLeaseSet(ls);
            _lastLeaseSetPublishTime = now;
            pruneNonPublishedTunnels(ls);
        }
    }

    /**
     * <p>Whether the refresh throttle window is still active.
     *
     * @param now the current time in ms, from the router's clock
     * @return true if the last refresh is younger than the throttle window, so a
     *         further refresh must not be started yet
     */
    private boolean isRefreshThrottled(long now) {
        return now - _lastRefreshTime < getRefreshThrottle(_context);
    }

    /**
     * <p>When throttled: defer the refresh if the currently published LeaseSet
     * is healthy and outlasts the defer window, or if NetDB has no local
     * copy yet because the last publish is still in flight. Otherwise the
     * caller should force the refresh now.
     * <p>
     * Keyed on the <b>earliest</b> lease end: latest may still be far out
     * while the first leases have already drained, which would hide a
     * capacity loss and skip pre-emptive re-mint.
     * <p>
     * NetDB null after a recent publish is the async-store case (see
     * refreshLeaseSet): forcing on null alone rebuilds every throttled call
     * and storms the client with requestLeaseSet.
     *
     * @param now the current time in ms, from the router's clock
     * @return true if the refresh was deferred (caller returns)
     */
    private boolean shouldDeferRefresh(long now) {
        LeaseSet published = _context.netDb().lookupLeaseSetLocally(_settings.getDestination());
        if (published != null) {
            if (shouldDeferPublishedRefresh(published.getEarliestLeaseDate(), now,
                                            getRefreshThrottle(_context))) {
                scheduleDeferredRefresh();
                return true;
            }
            return false;
        }
        if (shouldDeferMissingPublished(_lastRefreshTime, now, getRefreshThrottle(_context))) {
            scheduleDeferredRefresh();
            return true;
        }
        return false;
    }

    /**
     * <p>Pure defer decision when NetDB has no local LeaseSet: true when a
     * publish is still within the throttle window (async store pending),
     * so forcing would only re-request the same data.
     *
     * @param lastRefreshTime last local publish/refresh timestamp (ms)
     * @param now current router time (ms)
     * @param throttleMs refresh throttle window (ms)
     * @return true if the refresh should be deferred despite a null lookup
     * @since 0.9.71+
     */
    static boolean shouldDeferMissingPublished(long lastRefreshTime, long now, long throttleMs) {
        return lastRefreshTime > 0 && now - lastRefreshTime < throttleMs;
    }

    /**
     * <p>Pure skip decision for publishLeaseSetIfNeeded: NetDB still null but
     * we published within the throttle window — treat as in-flight rather
     * than missing, so tunnel-add does not re-request every build.
     *
     * @param hasPublishedLS whether lookupLeaseSetLocally returned a set
     * @param lastRefreshTime last local publish/refresh timestamp (ms)
     * @param now current router time (ms)
     * @param throttleMs refresh throttle window (ms)
     * @return true to skip the redundant requestLeaseSet
     * @since 0.9.71+
     */
    static boolean shouldSkipAsyncPublish(boolean hasPublishedLS, long lastRefreshTime,
                                          long now, long throttleMs) {
        if (hasPublishedLS) {return false;}
        return lastRefreshTime > 0 && now - lastRefreshTime < throttleMs;
    }

    /**
     * <p>Pure earliest-keyed defer decision: the published LeaseSet still has
     * full capacity (every remaining lease outlasts the throttle window),
     * so this refresh may be deferred without losing reachability.
     *
     * @param earliestLeaseDate earliest lease end of the published LeaseSet (ms)
     * @param now current router time (ms)
     * @param throttleMs refresh throttle window (ms)
     * @return true if the refresh may be deferred
     * @since 0.9.71+
     */
    static boolean shouldDeferPublishedRefresh(long earliestLeaseDate, long now, long throttleMs) {
        return earliestLeaseDate - now >= throttleMs;
    }

    /**
     * <p>Schedule a deferred LeaseSet refresh to fire after the throttle window expires.
     * Prevents dropping refresh requests during rapid tunnel changes.
     */
    private void scheduleDeferredRefresh() {
        if (!_pendingRefreshScheduled.compareAndSet(false, true)) {
            return;
        }
        long delay = getRefreshThrottle(_context) - (_context.clock().now() - _lastRefreshTime);
        if (delay <= 0) {
            delay = getRefreshThrottle(_context);
        }
        _context.simpleTimer2().addEvent(new DeferredRefreshEvent(), delay);
        if (_log.shouldDebug()) {
            _log.debug(toString() + " -> Scheduled a deferred LeaseSet refresh in " + DataHelper.formatDuration(delay));
        }
    }

    /**
     * <p>Event to perform deferred LeaseSet refresh after throttle window expires.
     */
    private class DeferredRefreshEvent extends SimpleTimer2.TimedEvent {
        /** <p>Rechecks tunnels whose LeaseSet refresh was deferred. */
        private DeferredRefreshEvent() {}
        public void timeReached() {
            _pendingRefreshScheduled.set(false);
            refreshLeaseSet(false);
        }
    }

    /**
     * <p>Check if the LeaseSet is expiring soon (within 1 minute).
     * @param now milliseconds since the epoch, from
     * {@link net.i2p.util.Clock#now}
     * @return true if refresh should be forced
     */
    boolean isExpiringSoon(long now) {
        _tunnelsLock.lock();
        try {
            LeaseSet ls = locked_buildNewLeaseSet();
            if (ls != null) {
                long earliestExpiry = ls.getEarliestLeaseDate();
                return earliestExpiry > 0 && earliestExpiry < now + 60L * 1000;
            }
        } finally {_tunnelsLock.unlock();}
        return false;
    }

    /**
     * <p>Build and return current LeaseSet from our tunnels.
     * Used by {@link TunnelPoolManager} to validate NetDB has current data and by
     * RepublishLeaseSetJob to re-mint local-only (unpublished) LeaseSets.
     * @return current LeaseSet or null
     */
    public LeaseSet getInboundTunnelsAsLeaseSet() {
        _tunnelsLock.lock();
        try {return locked_buildNewLeaseSet();} finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Build and return the current LeaseSet from our tunnels, advertising
     * tunnels that clear the given eligibility floor.
     * <p>The single-argument form exists for the mint that runs when the published
     * copy is about to lapse and the pool holds nothing clearing
     * {@link #LEASE_MIN_REMAINING_MS}. The normal floor is a propagation rule, and
     * a mint that is keeping a destination reachable rather than propagating it
     * gains nothing from waiting for a tunnel that will clear it — it publishes
     * nothing while the copy dies.
     *
     * @param leaseFloorMs how much life a tunnel must have left to be advertised;
     *                     pass {@link #EMERGENCY_LEASE_MIN_REMAINING_MS} for an
     *                     emergency mint
     * @return current LeaseSet or null
     * @since 0.9.72+
     */
    public LeaseSet getInboundTunnelsAsLeaseSet(long leaseFloorMs) {
        _tunnelsLock.lock();
        try {return locked_buildNewLeaseSet(leaseFloorMs);} finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Called by TestJob when a server pool tunnel fails a test but is retained.
     * Schedules a deferred republish to batch any additional failures within
     * the 10s debounce window rather than publishing an emergency LeaseSet
     * on every single failure.
     * @since 0.9.69+
     */
    void notifyServerPoolTestFailed() {
        if (!isServerPool() || !_alive)
            return;
        // Don't publish on every test failure — the deferred republish batches
        // rapid test failures and respects the refresh throttle (5 min min).
        scheduleDeferredLeaseSetRepublish();
    }

    /**
     * <p>Request lease set from client for the primary and all aliases.
     *
     * @param ls non-null
     * @since 0.9.49
     */
    private void requestLeaseSet(LeaseSet ls) {
        recordAdvertisedLifetime(ls, _context.clock().now());
        // Our own copy of the advertisement, kept past the point our netdb drops the
        // network's - see _lastPublishedLeaseSet.
        _lastPublishedLeaseSet = ls;
        // Always register the LS locally so ClientManager can serve it to
        // sidebar queries and local consumers. Network publication is
        // handled by ClientManager.shouldPublishLeaseSet() which checks
        // i2cp.dontPublishLeaseSet internally.
        _context.clientManager().requestLeaseSet(_settings.getDestination(), ls);
        Set<Hash> aliases = _settings.getAliases();
        if (aliases != null && !aliases.isEmpty()) {
            for (Hash h : aliases) {
                // don't corrupt other requests
                LeaseSet ls2 = new LeaseSet();
                for (int i = 0; i < ls.getLeaseCount(); i++) {ls2.addLease(ls.getLease(i));}
                _context.clientManager().requestLeaseSet(h, ls2);
            }
        }
    }

    /**
     * <p>The LeaseSet this pool published last, exactly as we sent it, or null if it
     * has never published. This is our own copy of the advertisement, good for the
     * window in which our netdb has dropped the network's copy and the replacement
     * has not come back - the window in which a destination we host answers its own
     * connects with nothing to route on.
     *
     * @return the last set handed to the client layer, null if this pool never
     *         published one
     * @since 0.9.72+
     */
    LeaseSet lastPublishedLeaseSet() {
        return _lastPublishedLeaseSet;
    }

    /**
     * <p>Request LeaseSet with optional force bypass of throttle.
     * @param ls non-null
     * @param force if true, bypass throttle
     */
    private void requestLeaseSet(LeaseSet ls, boolean force) {
        if (force) {
            _lastRefreshTime = _context.clock().now();
        }
        requestLeaseSet(ls);
    }

    /**
     * <p>This will build a fallback (zero-hop) tunnel ONLY if
     * this pool is exploratory, or the settings allow it.
     * Matches upstream: client pools with zero-hop disabled must
     * never fall back to 0-hop, since such a tunnel would be
     * selected for data and would fail every connection through it.
     *
     * @return true if a fallback tunnel is built, false otherwise
     */
    boolean buildFallback() {
        if (!_alive) {return false;}
        int usable = getValidTunnelCount();
        if (usable > 0) {return false;}
        if (!_settings.isExploratory() && !_settings.getAllowZeroHop()) {
            // Only warn when nothing is being built — if replacement builds are
            // in flight this is transient and would spam the log.  Rate-limit
            // to once per 30s regardless, since a collapsed pool that keeps
            // failing selection otherwise floods the log (observed 940 lines).
            if (_log.shouldInfo() && getInProgressCount() <= 0) {
                long now = _context.clock().now();
                if (now - _lastFallbackWarnTime > 30_000L) {
                    _lastFallbackWarnTime = now;
                    _log.info("Refusing fallback (zero-hop) tunnel for " +
                              toString() +
                              "\n* Non-exploratory pool, zero-hop disabled" +
                              " (usable: " + usable + ")");
                }
            }
            return false;
        }

        // Configure before reporting: the row and the return value both claim a
        // build was started, and peer selection can return nothing at all. Handing
        // that null straight to buildTunnel() dereferences it.
        PooledTunnelCreatorConfig cfg = configureNewTunnel(true);
        if (cfg == null) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> No fallback tunnel built," +
                           " peer selection returned nothing");
            }
            return false;
        }
        if (_log.shouldInfo()) {
            _log.info(toString() + " -> Building a fallback tunnel (usable: " + usable + ")");
        }
        // runs inline, since its 0hop
        _manager.getExecutor().buildTunnel(cfg);
        return true;
    }

    /**
     * <p>Build bootstrap tunnels for exploratory pools during cold start.
     * Unlike buildFallback(), this builds 2-hop tunnels (not zero-hop) to
     * provide usable reply paths for client tunnel builds.
     * Called by BootstrapPool during startup until the pool has sufficient tunnels.
     *
     * @return true if a bootstrap tunnel build was initiated, false otherwise
     * @since 0.9.71+
     */
    boolean buildBootstrapTunnels() {
        if (!_alive) {return false;}
        if (!_settings.isExploratory()) {return false;}
        int usable = getValidTunnelCount();
        // Continue bootstrap until we have at least 2 usable tunnels
        if (usable >= 2) {return false;}
        // Don't start new builds if we already have builds in progress
        if (getInProgressCount() >= 2) {return false;}

        if (_log.shouldInfo()) {
            _log.info(toString() + " -> Building bootstrap tunnel (usable: " + usable + ", in progress: " + getInProgressCount() + ")");
        }
        // Build a 2-hop tunnel (not zero-hop) to provide a reply path
        // forceZeroHop=false allows normal peer selection for 2-hop tunnel
        PooledTunnelCreatorConfig cfg = configureNewTunnel(false);
        if (cfg != null) {
            _manager.getExecutor().buildTunnel(cfg);
            return true;
        }
        return false;
    }

    /**
     * <p>Always build a LeaseSet with Leases in sorted order,
     * so that {@link net.i2p.data.LeaseSet#equals} and lease-by-lease equals() always work.
     * The sort method is arbitrary, as far as the equals() tests are concerned,
     * but we use latest expiration first, since we need to sort them by that anyway.
     *
     */
    static class LeaseComparator implements Comparator<Lease>, Serializable {
        /** <p>Fixed serial version for the outer class. */
        private static final long serialVersionUID = 1L;

        /**
         * <p>A stateless comparator: it reads nothing but the two leases, so a bare instance
         * behaves exactly like any other.
         */
        LeaseComparator() {}

        /**
         * <p>Order leases by end time, breaking ties on tunnel identity.
         * <p>Ordering by end time is the point of this comparator: a tunnel set that has not
         * changed has to serialise to the same LeaseSet, or the router republishes identical
         * leases and the floodfill does needless work.
         * <p>The tie-break is not cosmetic, it is the whole correctness of the LeaseSet.
         * A {@link TreeSet} discards any element its comparator calls equal, and end times
         * collide constantly: {@link #computeLeaseEndDate} clamps to {@code now + maxLeaseMs}
         * and floors at {@code now + 60s} from a single {@code now} taken for the whole build,
         * so every tunnel in a batch that outruns the lease cap lands on the very same instant.
         * Comparing end time alone therefore collapsed a pool of eight tunnels to a one-lease
         * LeaseSet, published as such, and a destination advertised through a single tunnel
         * reads as unreachable to everyone else. Breaking ties on tunnel id and gateway keeps
         * the ordering stable while making the comparator agree with {@link Lease#equals}, so
         * the set can no longer silently lose leases.
         */
        public int compare(Lease l, Lease r) {
            if (l == r) {return 0;}
            long lt = l.getEndTime();
            long rt = r.getEndTime();
            if (rt > lt) {return 1;}
            if (rt < lt) {return -1;}
            // Neither key is ever null on a lease that came out of buildLeaseFromTunnel, which
            // refuses to build one, but a comparator that throws while a LeaseSet is being
            // assembled would be a far worse failure than an arbitrary tie-break.
            TunnelId lid = l.getTunnelId(), rid = r.getTunnelId();
            int c = Long.compare(lid == null ? -1 : lid.getTunnelId(),
                                 rid == null ? -1 : rid.getTunnelId());
            if (c != 0) {return c;}
            Hash lgw = l.getGateway(), rgw = r.getGateway();
            return compareBytes(lgw == null ? null : lgw.getData(),
                                rgw == null ? null : rgw.getData());
        }

        /**
         * <p>Lexicographic byte comparison, so two distinct gateways always order.
         *
         * @param a first value, may be null
         * @param b second value, may be null
         * @return 0 only when the two values are equal, null included
         */
        private static int compareBytes(byte[] a, byte[] b) {
            if (a == b) {return 0;}
            if (a == null) {return -1;}
            if (b == null) {return 1;}
            int n = Math.min(a.length, b.length);
            for (int i = 0; i < n; i++) {
                int d = (a[i] & 0xff) - (b[i] & 0xff);
                if (d != 0) {return d;}
            }
            return a.length - b.length;
        }
    }

    /**
     * <p>Find the tunnel with the far-end that is XOR-closest to a given hash.
     * @since 0.8.10
     */
    static class TunnelInfoComparator implements Comparator<TunnelInfo>, Serializable {
        /** <p>Fixed serial version for the inner class. */
        private static final long serialVersionUID = 1L;
        /** <p>Destination prefix used to match peers. */
        private final byte[] _base;
        /** <p>Whether zero-hop tunnels are avoided. */
        private final boolean _avoidZero;

        /**
         * <p>The sort key and zero-hop handling for this comparator.
         *
         * @param target key to compare distances with
         * @param avoidZeroHop if true, zero-hop tunnels will be put last
         */
        public TunnelInfoComparator(Hash target, boolean avoidZeroHop) {
            _base = target.getData();
            _avoidZero = avoidZeroHop;
        }

        /**
         * <p>Compare tunnels by XOR distance to the target.
         */
        public int compare(TunnelInfo lhs, TunnelInfo rhs) {
            if (_avoidZero) {
                // put the zero-hops last
                int llen = lhs.getLength();
                int rlen = rhs.getLength();
                if (llen > 1 && rlen <= 1) {return -1;}
                if (rlen > 1 && llen <= 1) {return 1;}
            }
            // TODO don't prefer exact match for security?
            byte lhsb[] = lhs.getFarEnd().getData();
            byte rhsb[] = rhs.getFarEnd().getData();
            for (int i = 0; i < _base.length; i++) {
                int ld = (lhsb[i] ^ _base[i]) & 0xff;
                int rd = (rhsb[i] ^ _base[i]) & 0xff;
                if (ld < rd) {return -1;}
                if (ld > rd) {return 1;}
            }
            // latest-expiring first as a tie-breaker
            return compareExpiry(lhs.getExpiration(), rhs.getExpiration());
        }

        /**
         * <p>The tie-breaker for two tunnels equally distant from the target: the one
         * expiring later sorts first. Compared as longs, not as a cast difference —
         * these are epoch ms, and a difference wider than 24.8 days overflows an
         * int, flips sign and inverts the order. Package-visible for tests.
         *
         * @param lhsExpiration when the first tunnel expires, in ms
         * @param rhsExpiration when the second tunnel expires, in ms
         * @return negative if the first expires later, positive if the second does
         * @since 0.9.72+
         */
        static int compareExpiry(long lhsExpiration, long rhsExpiration) {
            return Long.compare(rhsExpiration, lhsExpiration);
        }
    }

    /**
     * <p>Build a leaseSet with the required tunnels that aren't about to expire.
     * Caller must hold _tunnelsLock.
     * The returned LeaseSet will be incomplete; it will not have the destination
     * set and will not be signed. Only the leases will be included.
     *
     * @return null on failure
     */
    protected LeaseSet locked_buildNewLeaseSet() {
        return locked_buildNewLeaseSet(LEASE_MIN_REMAINING_MS);
    }

    /**
     * <p>Build a LeaseSet from the pool's tunnels at a chosen eligibility floor.
     * <p>The cache is only consulted by the normal-floor call. A cached copy was
     * assembled under the normal floor, so it is exactly the copy an emergency
     * caller is asking to replace — returning it would make the lower floor
     * unreachable. An aliased pool overrides the no-arg form to copy its primary's
     * LeaseSet and inherits this one, which assembles from tunnels the alias does
     * not hold and answers null; the caller then keeps the primary's copy.
     *
     * @param leaseFloorMs how much life a tunnel must have left to be advertised
     * @return the LeaseSet, or null when no tunnel clears the floor
     */
    protected LeaseSet locked_buildNewLeaseSet(long leaseFloorMs) {
        if (!_alive) {return null;}

        long now = _context.clock().now();
        if (leaseFloorMs == LEASE_MIN_REMAINING_MS && isCachedLeaseSetValid(_cachedLeaseSet, now)) {
            return _cachedLeaseSet;
        }

        List<TunnelInfo> rotatedOut = new ArrayList<>(1);
        LeaseSet ls = buildNewLeaseSetFromTunnels(new ArrayList<>(_tunnels), isServerPool(),
                                                  true, rotatedOut, leaseFloorMs);
        if (ls != null && !rotatedOut.isEmpty()) {
            // The rotated-out tunnel is no longer in the LeaseSet — remove it
            // from the pool so ensureSufficientTunnels() builds a replacement.
            removeRotatedOutTunnel(rotatedOut.get(0));
        }
        return ls;
    }

    /**
     * <p>Whether the cached LeaseSet may be reused instead of re-minting one.
     * <p>Two gates. The copy must be older than the pool's minimum build interval
     * ({@link #getLeaseSetBuildMinInterval(RouterContext)}, 2 minutes) and the last
     * mint must have
     * filled its target, so a short set is re-minted promptly and new GOOD tunnels get
     * advertised. And its shortest lease must still carry {@link
     * #LEASE_CACHE_MIN_LIFE_MS} of life - the copy is what gets published, so one about
     * to lapse needs fresh lease dates rather than a recycled one, and the figure is
     * what the mint is actually able to write.
     * <p>Emergency callers (removeTunnelSynchronous) use buildNewLeaseSetFromTunnels
     * and bypass this cache entirely.
     *
     * @param cached the cached LeaseSet, or null
     * @param now the current time in ms, from the router's clock
     * @return true if the cached LeaseSet may be reused instead of rebuilding one
     */
    private boolean isCachedLeaseSetValid(LeaseSet cached, long now) {
        boolean cacheValid = cached != null &&
            now - _lastLeaseSetBuildTime < getLeaseSetBuildMinInterval(_context) &&
            !_hasIncompleteLeaseSet;
        if (cacheValid) {
            long earliestExpiry = cached.getEarliestLeaseDate();
            long minExpiry = now + LEASE_CACHE_MIN_LIFE_MS;
            if (earliestExpiry <= 0 || earliestExpiry < minExpiry) {
                if (_log.shouldInfo()) {
                    // Carry the life that triggered the rebuild: this is the only
                    // row that reports the published copy's remaining life from
                    // the pool side, and without it the decay has to be read out
                    // of the republish job's rows instead.
                    _log.info(toString() + " -> Rebuilding, cached LeaseSet expires in " +
                              DataHelper.formatDuration(Math.max(earliestExpiry - now, 0)));
                }
                cacheValid = false;
            }
        }
        return cacheValid;
    }

    /**
     * <p>Remove a rotated-out tunnel from the pool.
     * Do NOT removeFromExpiration() here: the ExpireJob Phase 2
     * (dispatcher cleanup) still needs to fire naturally to avoid
     * orphaning the tunnel in the dispatcher routing table.
     * @param rotated the tunnel rotated out of the LeaseSet
     */
    private void removeRotatedOutTunnel(TunnelInfo rotated) {
        TunnelId rotatedTunnelId = rotated.getReceiveTunnelId(0);
        Hash rotatedGateway = rotated.getPeer(0);
        for (int i = 0; i < _tunnels.size(); i++) {
            TunnelInfo t = _tunnels.get(i);
            if (t.getTunnelFailed()) continue;
            TunnelId inId = t.getReceiveTunnelId(0);
            Hash gw = t.getPeer(0);
            if (inId != null && gw != null &&
                inId.equals(rotatedTunnelId) && gw.equals(rotatedGateway)) {
                _tunnels.remove(i);
                // The rotated tunnel leaves the pool without going through
                // processRemovalStats(), so its bytes have to be credited here or
                // they vanish from the pool's lifetime total.
                rollUpBytes(t);
                if (_log.shouldInfo())
                    _log.info(toString() + " -> Removed rotated-out tunnel from pool");
                break;
            }
        }
    }

    /**
     * <p>Average test latency for a tunnel.
     *
     * @param t the tunnel to query
     * @return average test latency in ms for the tunnel, or -1 if unknown
     */
    static int getTunnelAvgLatency(TunnelInfo t) {
        if (t instanceof TunnelCreatorConfig) {
            return ((TunnelCreatorConfig) t).getAverageLatency();
        }
        return -1;
    }

    /**
     * <p>Most consecutive send failures a tunnel may carry and still be reserved
     * by the prune pass.  Past this it is a zombie: it has been failing sends
     * for several minutes and no retest will bring it back in the time it has
     * left.
     */
    private static final int MAX_RESERVE_FAILURES = 5;

    /**
     * <p>Retire the non-GOOD tunnels the pool cannot use, keeping a reserve when
     * the pool is short — see {@link #computeNonGoodReserve}.  Dead tunnels
     * must leave: they inflate {@link #size()}, and the addTunnel cap and the
     * at-cap replacement in {@link #findReplacee()} then refuse the fresh
     * builds the pool needs.
     *
     * <p>They are not what blocks replacement builds:
     * {@link #getActiveTunnelCount()} and the deficit sweep already exclude
     * FAILING and FAILED tunnels from the counts that gate a build, so a
     * tunnel that merely failed one or two test rounds can stay in the pool
     * and be retested instead of being traded for a coin-flip rebuild.
     */
    private void pruneNonGoodTunnels() {
        List<TunnelInfo> toRemove = new ArrayList<>();
        int goodCount = 0;
        _tunnelsLock.lock();
        try {
            // For server pools: never prune GOOD or FAILING tunnels.
            // GOOD tunnels are published in the LeaseSet and removing them
            // breaks client connections.  FAILING tunnels were recently GOOD
            // and the old LeaseSet (propagated to peers) still references
            // them — pruning during the propagation window causes unreachable
            // destinations.  Let them expire naturally (11 min).
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo t = _tunnels.get(i);
                if (isPrunableNonGood(t, isServerPool())) {
                    toRemove.add(t);
                } else {
                    goodCount++;
                }
            }
        } finally {_tunnelsLock.unlock();}
        if (toRemove.isEmpty()) {return;}
        pruneOverReserve(toRemove, goodCount);
    }

    /**
     * <p>Prune the non-GOOD tunnels down to the reserve named by
     * {@link #computeNonGoodReserve}, keeping the best of them, then refresh
     * the published LeaseSet.
     *
     * @param toRemove the prunable tunnels, non-empty
     * @param goodCount count of tunnels in the pool the prune pass leaves alone
     * @since 0.9.71+ (extracted from pruneNonGoodTunnels)
     */
    private void pruneOverReserve(List<TunnelInfo> toRemove, int goodCount) {
        // Prune the tunnels the pool cannot use down to the reserve.  Without
        // this, the pool fills with FAILED tunnels and the addTunnel cap
        // (totalNow >= target + 8) rejects new builds, locking the pool into a
        // permanently degraded state.
        int target = _settings.getQuantity();
        int reserve = computeNonGoodReserve(toRemove, goodCount, target, publishesLeaseSet());
        int toPrune = toRemove.size() - reserve;
        if (toPrune <= 0) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Keeping " + toRemove.size() +
                           " non-GOOD tunnels as " + reserveReason() +
                           "\n* Good tunnels: " + goodCount + " * Reserve: " + reserve);
            }
            return;
        }
        // Keep the best tunnels in the reserve, remove the rest
        if (toRemove.size() > toPrune) {toRemove = keepBestReserve(toRemove, toPrune);}
        if (_log.shouldInfo()) {
            _log.info(Log.packRow(toString() + " -> Pruning " + toRemove.size() +
                                   " non-GOOD tunnels",
                                   "Good tunnels: " + goodCount,
                                   "Kept as " + reserveReason() + ": " + reserve,
                                   "Tunnels left: " + (goodCount + reserve),
                                   _consecutiveEmergencies > 0
                                       ? "Dynamic target: " +
                                         Math.min(target + _consecutiveEmergencies,
                                                  target + MAX_EMERGENCY_BOOST)
                                       : null));
        }
        removeTunnelsBatch(toRemove);
        // Refresh LeaseSet after batch removal (normally done per-tunnel in removeTunnel).
        // Invalidate cache first so refreshLeaseSet() builds fresh.
        _cachedLeaseSet = null;
        if (_alive && isServerPool()) {
            refreshLeaseSet(false);
        }
    }

    /**
     * <p>True for tunnels that should be pruned: FAILED/TOO_SLOW/OVER_BUDGET,
     * unknown-status, or already marked failed.  Server pools keep GOOD and
     * FAILING — GOOD are in the published LeaseSet, FAILING were recently GOOD
     * and the old propagated LeaseSet still references them.
     *
     * <p>A TESTING tunnel is prunable in neither kind of pool: a test round is
     * on the wire, so removing it throws away a reply that is already coming
     * back, and both {@link #getActiveTunnelCount()} and
     * {@link #findReplacee()} keep TESTING in its slot.
     *
     * @param t the tunnel under consideration
     * @param isServerPool true for a pool that publishes a LeaseSet, which keeps
     *                     GOOD and FAILING tunnels
     * @return true if the tunnel should be pruned from the pool
     */
    static boolean isPrunableNonGood(TunnelInfo t, boolean isServerPool) {
        if (t.getTestStatus() == TunnelTestStatus.TESTING) {return false;}
        if (isServerPool && (t.getTestStatus() == TunnelTestStatus.GOOD ||
                             t.getTestStatus() == TunnelTestStatus.FAILING)) {
            return false;
        }
        return t.getTunnelFailed() ||
            (t.getTestStatus() != TunnelTestStatus.GOOD &&
             t.getTestStatus() != TunnelTestStatus.UNTESTED);
    }

    /**
     * <p>True for a non-GOOD tunnel a retest can put back in service: it failed
     * one or two test rounds — {@link TunnelTestStatus#FAILING}, which
     * {@link TunnelCreatorConfig#setTestFailed()} documents as still a valid
     * tunnel — but it is not dead, not retired by the early-expiry gate
     * (TOO_SLOW, OVER_BUDGET) and not a zombie.  Keeping one costs a pool slot
     * and buys a retest chance, and it carries traffic meanwhile because the
     * send path does not filter by test status.
     *
     * @param t the tunnel under consideration
     * @return true if the prune reserve may hold this tunnel for a retest
     * @since 0.9.72+
     */
    static boolean isRetestRecoverable(TunnelInfo t) {
        return t.getTestStatus() == TunnelTestStatus.FAILING && !t.getTunnelFailed() &&
               t.getConsecutiveFailures() <= MAX_RESERVE_FAILURES;
    }

    /**
     * <p>Non-GOOD tunnels to keep among the pruned candidates.  A publishing pool
     * keeps up to (target - good) low-failure tunnels so the LeaseSet never
     * goes empty.  A client pool keeps the same deficit, but only from tunnels
     * a retest can restore — see {@link #isRetestRecoverable} — because a
     * FAILING tunnel still carries traffic and trading it for a build that
     * lands barely over half the time on a struggling router is a worse bet
     * than retesting it.  Dead tunnels still go either way: they inflate
     * {@link #size()} and block addTunnel/replacement.  Use the base target,
     * NOT effectiveTarget — dynamic scaling must not inflate the reserve or
     * pools full of broken tunnels can never recover.  Never keep zombies
     * (&gt; {@link #MAX_RESERVE_FAILURES} consecutive failures) as fallback —
     * they're useless and block pool recovery.
     *
     * @param toRemove the non-GOOD candidates, scanned for reservable tunnels
     * @param goodCount the GOOD tunnels currently in the pool
     * @param target the pool's configured tunnel count
     * @param publishesLeaseSet true for a pool whose LeaseSet the reserve must
     *                          keep alive
     * @return how many of toRemove to keep, 0 if none may be reserved
     * @since 0.9.72+ (package-visible, and takes the pool's own inputs)
     */
    static int computeNonGoodReserve(List<TunnelInfo> toRemove, int goodCount, int target,
                                     boolean publishesLeaseSet) {
        int reserve = Math.max(target - goodCount, 0);
        int reservable = 0;
        if (publishesLeaseSet) {
            // With zero good tunnels, keep at least 2 non-GOOD tunnels as LeaseSet
            // fallback — a single tunnel is insufficient for LS viability and removal
            // leaves the destination unreachable until the next build completes.
            if (goodCount == 0) {
                reserve = Math.max(reserve, 2);
            }
            for (TunnelInfo t : toRemove) {
                if (t.getConsecutiveFailures() <= MAX_RESERVE_FAILURES) {
                    reservable++;
                }
            }
        } else {
            for (TunnelInfo t : toRemove) {
                if (isRetestRecoverable(t)) {
                    reservable++;
                }
            }
        }
        return Math.min(reserve, reservable);
    }

    /**
     * <p>Why the prune pass reserves non-GOOD tunnels, as it reads in the log
     * rows: a publishing pool keeps them so the published LeaseSet still has
     * leases to point at; a client pool keeps them so a retest can restore a
     * tunnel that is still carrying traffic.
     *
     * @return the reason phrase, lower-cased as it follows the log row's label
     */
    private String reserveReason() {
        return publishesLeaseSet() ? "LeaseSet fallback" : "retest candidates";
    }

    /**
     * <p>Keep the best tunnels in the reserve and drop the worst {@code toPrune}:
     * ordered by {@link #pruneRank}, so what the pool most wants to keep
     * (FAILING before TOO_SLOW before FAILED) sits at the end of the list, and
     * within one rank by fewest consecutive failures.  Ordering by consecutive
     * failures alone and then keeping the tail retires the healthiest
     * candidate and keeps the zombie, which is the opposite of a reserve.
     *
     * @param toRemove the candidates, sorted in place, most prunable first
     * @param toPrune how many of the most prunable candidates to drop
     * @return the tunnels left in the reserve, best last
     * @since 0.9.72+ (package-visible, and ordered by prune rank)
     */
    static List<TunnelInfo> keepBestReserve(List<TunnelInfo> toRemove, int toPrune) {
        toRemove.sort((a, b) -> {
            int byRank = Integer.compare(pruneRank(a.getTestStatus()),
                                         pruneRank(b.getTestStatus()));
            return byRank != 0 ? byRank :
                   Integer.compare(b.getConsecutiveFailures(), a.getConsecutiveFailures());
        });
        return new ArrayList<>(toRemove.subList(toPrune, toRemove.size()));
    }


    /**
     * <p>After publishing a LeaseSet, prune GOOD tunnels that weren't included
     * in the published LeaseSet.  These tunnels will just expire unused —
     * they consume slots and their IP-based LeaseSet presence can't be used
     * because the LeaseSet referencing them has already been published.
     * Only applies to inbound server pools that publish LeaseSets.
     *
     * @param publishedLS the LeaseSet that was just published, skipped when null
     */
    private void pruneNonPublishedTunnels(LeaseSet publishedLS) {
        if (publishedLS == null || !_alive || !isServerPool()) {
            return;
        }
        Set<Hash> publishedGateways = collectPublishedGateways(publishedLS);
        if (publishedGateways == null) {return;}
        long now = _context.clock().now();
        int latencyThreshold = _context.getProperty("router.latencyBuildThreshold", 1500);
        List<TunnelInfo> toRemove =
            collectNonPublishedTunnels(publishedGateways, latencyThreshold, now, newestPairedRealTraffic());
        if (toRemove.isEmpty()) {return;}
        // Collapse guard: never prune if it would leave the pool below target.
        // Non-published tunnels are valid backups — they carry data and can be
        // included in the next LeaseSet.  Pruning them creates churn: build 3
        // → publish 1 gateway → prune 2 → pool drops to 0-1 → EMERGENCY → repeat.
        // Use usable count (not size()) so FAILING/FAILED tunnels don't inflate
        // the collapse guard — pruning must not drop usable tunnels below target.
        int poolSize = getUsableTunnelCount();
        if (wouldDropBelowTarget(poolSize, toRemove.size())) {return;}
        if (_log.shouldInfo()) {
            _log.info(toString() + " -> Pruning " + toRemove.size() +
                      " non-published tunnels after LeaseSet publish" +
                      "\n* Published: " + publishedGateways.size() + " gateways" +
                      " * pool total: " + poolSize);
        }
        removeTunnelsBatch(toRemove);
        // Batch removal bypasses removeTunnel() which normally triggers
        // ensureSufficientTunnels().  Without this, the pool stays short
        // until the next periodic check cycle, extending the window
        // where the pool has fewer tunnels than needed.
        if (_alive) {
            _cachedLeaseSet = null;
            ensureSufficientTunnels();
        }
    }

    /**
     * <p>Gateway hashes already used by the published lease set.
     *
     * @param publishedLS the LeaseSet that was just published
     * @return the gateway hashes published in the LeaseSet, or null when it has no leases
     */
    private Set<Hash> collectPublishedGateways(LeaseSet publishedLS) {
        int numLeases = publishedLS.getLeaseCount();
        if (numLeases <= 0) {return null;}
        Set<Hash> publishedGateways = new HashSet<>(numLeases);
        for (int i = 0; i < numLeases; i++) {
            publishedGateways.add(publishedLS.getLease(i).getGateway());
        }
        return publishedGateways.isEmpty() ? null : publishedGateways;
    }

    /**
     * <p>Scan for GOOD tunnels not included in the published LeaseSet.  These
     * will just expire unused — they consume slots and their LeaseSet
     * presence can't be used because the referencing LeaseSet is already
     * published.  Freshly built tunnels stay as reserve whatever their
     * latency — measurements aren't stable yet and they're the best
     * candidates for the next LeaseSet.  Don't prune UNTESTED tunnels —
     * they were just built; pruning before testing creates a
     * build→prune→build churn cycle where the pool can never accumulate
     * enough GOOD tunnels.
     *
     * @param publishedGateways the gateways named by the published LeaseSet
     * @param latencyThreshold ms above which a non-published tunnel is too slow to
     *                         keep
     * @param now the current time in ms, from the router's clock
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     * @return the tunnels to prune, empty when every candidate is published or fresh
     */
    private List<TunnelInfo> collectNonPublishedTunnels(Set<Hash> publishedGateways, int latencyThreshold,
                                                        long now, long pairTraffic) {
        List<TunnelInfo> toRemove = new ArrayList<>();
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo t = _tunnels.get(i);
                if (isPruneCandidate(t, publishedGateways, now, latencyThreshold, pairTraffic)) {
                    toRemove.add(t);
                }
            }
        } finally {_tunnelsLock.unlock();}
        return toRemove;
    }

    /**
     * <p>Whether the tunnel should be pruned: near expiry or slower than the
     * latency threshold, not fresh, not UNTESTED, not carrying traffic, and not
     * published in the current LeaseSet.
     *
     * @param t the tunnel under consideration
     * @param publishedGateways the gateways named by the published LeaseSet
     * @param now the current time in ms, from the router's clock
     * @param latencyThreshold ms above which the tunnel counts as too slow to keep
     * @param pairTraffic when this destination last moved data in either
     *                    direction, from {@link #newestPairedRealTraffic()}
     * @return true if the tunnel should be pruned
     */
    private boolean isPruneCandidate(TunnelInfo t, Set<Hash> publishedGateways, long now,
                                     int latencyThreshold, long pairTraffic) {
        if (t.getTunnelFailed()) return false;
        if (t.getLength() <= 1) return false;
        long timeLeft = t.getExpiration() - now;
        if (timeLeft > PRUNE_KEEP_IF_FRESH_MS) {return false;}
        if (t.getTestStatus() == TunnelTestStatus.UNTESTED) {return false;}
        // Not published, but still the path a live session is using: this prune
        // removes tunnels outright, not early, so a busy one goes straight out
        // from under the transfer.
        if (carriesTraffic(t, pairTraffic, now)) {return false;}
        Hash gw = t.getPeer(0);
        if (gw == null) return false;
        if (publishedGateways.contains(gw)) {
            // Published in LeaseSet — keep
            return false;
        }
        // Non-published tunnels near expiry or slower than the latency
        // threshold will never be leased — remove them now so fresh
        // replacements build before the pool thins out.
        if (timeLeft <= PRUNE_NEAR_EXPIRY_MS) {return true;}
        int lat = getTunnelAvgLatency(t);
        return lat >= 0 && lat > latencyThreshold;
    }

    /**
     * <p>Collapse guard: skip the prune when it would drop the pool below its
     * effective target (base + emergency boost).
     *
     * @param currentSize the pool's usable tunnel count before the prune
     * @param removeCount how many tunnels the prune would remove
     * @return true to skip
     */
    private boolean wouldDropBelowTarget(int currentSize, int removeCount) {
        int target = getEffectiveTarget();
        // Dynamic scaling: keep extra tunnels when pool keeps collapsing
        int effectiveTarget = Math.min(target + _consecutiveEmergencies,
                                       target + MAX_EMERGENCY_BOOST);
        int afterPrune = currentSize - removeCount;
        if (afterPrune >= effectiveTarget) {return false;}
        if (_log.shouldInfo()) {
            _log.info(toString() + " -> Skipping non-published prune" +
                      " - would drop below target" +
                      "\n* Total: " + currentSize + " * candidates: " + removeCount +
                      " * target: " + effectiveTarget + " * after prune: " + afterPrune);
        }
        return true;
    }

    /**
     * <p>Remove tunnels from the pool in one batch under the lock, then update
     * stats outside the lock.  Batch removal avoids calling removeTunnel()
     * per tunnel, which would trigger ensureSufficientTunnels() for each
     * one and create recursive build storms.  ExpireJobs are NOT canceled —
     * the 2-phase lifecycle must complete so the tunnel stays in the
     * dispatcher for the full LEASESET_GRACE_PERIOD after pool removal,
     * giving clients with cached LeaseSets time to transition.
     *
     * @param toRemove the tunnels to take out of the pool, not modified
     */
    private void removeTunnelsBatch(List<TunnelInfo> toRemove) {
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : toRemove) {
                _tunnels.remove(t);
            }
        } finally {_tunnelsLock.unlock();}
        _manager.tunnelFailed();
        processRemovalStats(toRemove);
    }


    /**
     * <p>Compute the end date advertised for a lease, given the tunnel's own
     * expiration.  Pure so the lifetime/grace relationship is testable without
     * a live tunnel: the lease must end before the gateway stops routing, and
     * must never be advertised beyond the configured maximum.
     * <p>The three steps are, in order: subtract {@link #LEASE_SAFETY_MARGIN}
     * so peers re-fetch while the gateway still routes; clamp to
     * {@code now + maxLeaseMs} so nobody caches us for the full lifetime; and
     * clamp up to {@code now + 60s} so a nearly-dead tunnel still yields a
     * usable lease rather than one already expired.  That last floor is what
     * a thin pool hits, and it is why leases were observed living ~89s: the
     * pool had no fresher tunnel to offer, not because the lifetime was wrong.
     *
     * @param tunnelExpiration when the tunnel stops routing, ms
     * @param now current time in ms
     * @param maxLeaseMs maximum advertised lease duration from now, ms
     * @return the lease end date, always greater than {@code now}
     * @since 0.9.71+
     */
    static long computeLeaseEndDate(long tunnelExpiration, long now, long maxLeaseMs) {
        long end = tunnelExpiration - LEASE_SAFETY_MARGIN;
        long maxEnd = now + maxLeaseMs;
        if (end > maxEnd) {end = maxEnd;}
        long minEnd = now + 60L * 1000;
        if (end < minEnd) {end = minEnd;}
        return end;
    }

    /**
     * <p>Build a Lease from a single tunnel's gateway.  The lease ends
     * {@link #LEASE_SAFETY_MARGIN} before the tunnel expires so peers
     * re-fetch while the gateway still routes.
     * <p>
     * The end date is bounded by the shorter of the tunnel's overall
     * expiration (shortened when the tunnel is scheduled for early expiry,
     * e.g. pruned excess) and the gateway hop's original full lifetime.  A
     * tunnel scheduled for early expiry stops routing when the shortened
     * expiration fires, so a lease outliving that would leave the destination
     * unreachable until the LeaseSet is republished.  A hop whose expiration
     * was never set does not bound the lease — its unset value is a sentinel,
     * not a date in the past.
     *
     * @param cfg the tunnel to advertise
     * @return the lease for its inbound gateway, or null when the tunnel has no
     *         receive tunnel id or no gateway
     */
    private Lease buildLeaseFromTunnel(TunnelInfo cfg) {
        TunnelId inId = cfg.getReceiveTunnelId(0);
        Hash gw = cfg.getPeer(0);
        if (inId == null || gw == null) {return null;}
        Lease lease = new Lease();
        long expiration = computeLeaseEndDate(leaseExpiration(cfg), _context.clock().now(),
                                              getLeaseMaxDuration(_context));
        lease.setEndDate(expiration);
        lease.setTunnelId(inId);
        lease.setGateway(gw);
        return lease;
    }

    /**
     * <p>The expiration a lease for this tunnel is dated from: the inbound gateway hop's
     * own build-time expiration, falling back to the tunnel's only when that hop carries
     * no date.
     * <p>The tunnel's expiration is the wrong one, because it is revised in place.
     * {@link ExpireJob} writes the batch expiry into the config as the tunnel is
     * scheduled, and the prune and slow-tunnel passes write an early expiry, {@code now +
     * 120s} plus a stagger, so a re-mint published the very same tunnel id with an
     * <em>earlier</em> lease end date each time. A floodfill deciding whether to re-flood
     * compares lease dates - {@link
     * net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade#isNewer} reads
     * {@link LeaseSet#getEarliestLeaseDate()} for a legacy LeaseSet - so the newer
     * publication was refused as older, and the pool answered by minting again. Upstream
     * names this defect at its {@code locked_buildNewLeaseSet()}: ExpireJob reduces the
     * expiration, which causes a second LeaseSet with the same lease to have an earlier
     * expiration, so it is not stored. Upstream instead dates the lease from the hop
     * config, which is written once at build and never revised. This tree inverted that in
     * 653d0a55cc by taking the lesser of the tunnel's date and the hop's.
     * <p>Lengthening the lease this way is safe rather than optimistic: the mint admits a
     * tunnel only while its own expiration is {@link #LEASE_MIN_REMAINING_MS} away, and
     * the dispatcher keeps routing a retired tunnel for the ten minutes {@link ExpireJob}
     * holds it, so a lease that ends at the hop date still has a gateway behind it.
     * Measured on a live router, the advertised life was 230-292 s
     * against a path good for over 1,100 s - the shortening wasted a third of every lease
     * and drove 146 re-mints in 30 minutes.
     * <p>A hop config that was never given a date reports a sentinel, not a date in the
     * past, so it must not bound the lease.
     * <p>Package-visible and static so the rule can be pinned without a pool.
     *
     * @param cfg the tunnel to advertise, non-null
     * @return the expiration to date the lease from, in ms since the epoch
     * @since 0.9.72+
     */
    static long leaseExpiration(TunnelInfo cfg) {
        if (!(cfg instanceof TunnelCreatorConfig)) {return cfg.getExpiration();}
        long hopExpiration = ((TunnelCreatorConfig) cfg).getConfig(0).getExpiration();
        return hopExpiration > 0 ? hopExpiration : cfg.getExpiration();
    }

    /**
     * <p>Find the best degraded tunnel from a given list for emergency LS fallback.
     * Picks the tunnel with the fewest consecutive failures (excluding fully
     * dead tunnels).  If tied, picks the one with the latest expiration.
     * For server pools (inbound non-exploratory), tunnels retained with
     * getTunnelFailed() == true are still eligible — they're deliberately
     * kept to prevent pool collapse and must be available for LS fallback.
     * Zero-hop tunnels are never eligible unless the pool is expressly
     * configured for zero hops (length 0).
     * <p>
     * Only tunnels with at least {@link #LEASE_MIN_REMAINING_MS} remaining
     * are eligible: the lease ends {@link #LEASE_SAFETY_MARGIN} before the
     * tunnel expires and is floored 60s out, so a tunnel closer to death
     * would produce a lease ending after the gateway stops routing.
     *
     * @param tunnels list to search; the caller must not modify it concurrently
     * @param isServerPool if true, don't skip getTunnelFailed() tunnels
     * @return best candidate or null
     */
    private TunnelInfo findBestDegradedTunnel(List<TunnelInfo> tunnels, boolean isServerPool) {
        long now = _context.clock().now();
        TunnelInfo best = null;
        int bestFailures = Integer.MAX_VALUE;
        for (TunnelInfo t : tunnels) {
            if (!isEligibleDegradedCandidate(t, isServerPool, now)) {continue;}
            int failures = t.getConsecutiveFailures();
            if (isBetterDegradedCandidate(best, t, bestFailures, failures)) {
                best = t;
                bestFailures = failures;
            }
        }
        return best;
    }

    /**
     * <p>Whether the tunnel may be replaced as a degraded candidate.
     *
     * @param t the tunnel under consideration
     * @param isServerPool true for a server pool, which may still use a tunnel
     *                     marked failed
     * @param now the current time in ms, from the router's clock
     * @return true if the tunnel can serve as the emergency fallback lease
     */
    private boolean isEligibleDegradedCandidate(TunnelInfo t, boolean isServerPool, long now) {
        if (t.getLength() <= 1 && !_settings.getAllowZeroHop()) {return false;}
        if (!isServerPool && (t.getTunnelFailed() ||
            t.getTestStatus() == TunnelTestStatus.FAILED)) {
            return false;
        }
        if (t.getReceiveTunnelId(0) == null || t.getPeer(0) == null) {
            return false;
        }
        if (t.getExpiration() <= now + LEASE_MIN_REMAINING_MS) {return false;}
        return true;
    }

    /**
     * <p>Whether the tunnel beats the current best: fewer consecutive
     * failures, or equal failures with a later expiration.
     *
     * @param best the current best candidate, null on the first pass
     * @param t the tunnel compared against it
     * @param bestFailures the consecutive-failure count of the current best
     * @param failures the consecutive-failure count of t
     * @return true if t should take over as the best degraded candidate
     */
    private boolean isBetterDegradedCandidate(TunnelInfo best, TunnelInfo t, int bestFailures, int failures) {
        return best == null || failures < bestFailures ||
               (failures == bestFailures && t.getExpiration() > best.getExpiration());
    }

    /**
     * <p>Total lifetime processed bytes for this pool.
     * @return the total number of bytes processed through this pool
     * @since 0.9.53
     */
    public long getLifetimeProcessed() {return _lifetimeProcessed;}

    /**
     * <p>This only sets the peers and creation/expiration times in the configuration.
     * For the crypto, see {@link BuildRequestor} and BuildMessageGenerator.
     *
     * @return null on failure
     */
    PooledTunnelCreatorConfig configureNewTunnel() {return configureNewTunnel(false);}

            /** <p>Counts of tunnel states gathered in one sweep of the pool. */
    private static final class TunnelStats {
        /** <p>Holds one tunnel's counters. */
        private TunnelStats() {}
        /** <p>Tunnels with more than 3 minutes left. */
        private int safeActive;       // tunnels with > 3min remaining
        /** <p>Tunnels with 3 minutes or less left, not yet expired. */
        private int nearExpiry;       // tunnels with <= 3min remaining but not yet expired
        /** <p>Tunnels past expiration still sitting in the pool. */
        private int expiredZombies;   // tunnels past expiration still in pool
        /** <p>Tunnels in the pool that have never been tested. */
        private int untestedCount;    // tunnels awaiting first test — in pool, just unproven
        /** <p>Untested tunnels the test queue never reached. */
        private int staleUntestedCount;  // UNTESTED tunnels the test queue never reached
        /** <p>Tunnels that failed tests and are likely to be dropped. */
        private int failingCount;     // tunnels that have failed tests — likely to die soon
        /**
         * <p>Tunnels marked FAILED outright, a subset of {@link #failingCount}.
         * <p>The add path swaps a FAILED tunnel out of a full pool in every case and
         * a FAILING one only for a non-server pool, so the two have to be counted
         * apart or a hosted pool cannot tell a build it could keep from one it will
         * refuse at the door.
         *
         * @since 0.9.72+
         */
        private int failedCount;      // tunnels marked FAILED — always swappable by addTunnel()
        /** <p>Live tunnels whose soft failures reach the ensure threshold. */
        private int softDegraded;     // live tunnels with soft failures >= SOFT_DEGRADED_FOR_ENSURE
        /**
         * <p>Live tunnels with no transport session to their local hop.
         * <p>They still occupy a slot and still count as safe until the lost-session
         * drop takes them out, but they cannot carry a rotated send, so they are
         * not cover for the rotation reserve.
         *
         * @since 0.9.72+
         */
        private int lostSession;
        /**
         * <p>Live tunnels held past the ordinary soft removal bar because builds
         * are failing, counted for one summary row per sweep.
         *
         * @since 0.9.72+
         */
        private int stressKept;
                        /** <p>Lazily created: stale UNTESTED tunnels kept for one last-chance test. */
        private List<PooledTunnelCreatorConfig> lastChanceTests;
                        /** <p>Lazily created: stranded UNTESTED tunnels whose first test was never scheduled. */
        private List<PooledTunnelCreatorConfig> strandedTests;
    }

    /**
     * <p>Safe tunnels that can actually be used: not soft-degraded and with a
     * transport session to their local hop.  Soft-degraded tunnels are excluded
     * from the healthy count used for deficit throttle collapse detection so a
     * pool of test-passing but data-phase-failing tunnels uses the short
     * cooldown instead of the 30s healthy gate.  Lost-session tunnels are
     * excluded for the same reason seen from the other side: a tunnel whose
     * local hop is gone passes every test and carries nothing, and a pool that
     * counts it as cover stops building the replacement a stalled send would
     * rotate onto.
     *
     * @param stats sweep counters for one ensure pass
     * @return healthy (non soft-degraded, session-live) safe-active tunnel count
     * @since 0.9.71+, the lost-session exclusion added in 0.9.72+
     */
    private static int countHealthySafe(TunnelStats stats) {
        return stats.safeActive - stats.softDegraded - stats.lostSession;
    }

    /**
     * <p>Spare tunnels held above target while the pool is having difficulty
     * building.  Config-free replacement for a static backupQuantity:
     * difficulty is tracked with the existing consecutive build-timeout
     * counter (reset on any successful or answered build), so the reserve
     * grows only while builds are silently timing out and decays as soon
     * as builds complete again.
     *
     * @param consecutiveBuildTimeouts consecutive silent build timeouts
     *                                 since the last successful or answered build
     * @return 0 with no sustained difficulty, 1 after
     *         {@link #SPARE_LOW_THRESHOLD} timeouts, 2 after
     *         {@link #SPARE_HIGH_THRESHOLD}
     * @since 0.9.71+
     */
    static int computeDifficultySpare(int consecutiveBuildTimeouts) {
        if (consecutiveBuildTimeouts >= SPARE_HIGH_THRESHOLD) {
            return 2;
        }
        if (consecutiveBuildTimeouts >= SPARE_LOW_THRESHOLD) {
            return 1;
        }
        return 0;
    }

    /**
     * <p>Current difficulty spare for this pool.
     * @return spare tunnels to hold above target, 0-2
     * @since 0.9.71+
     */
    int getDifficultySpare() {
        return computeDifficultySpare(_consecutiveBuildTimeouts.get());
    }

    /**
     * <p>How many tunnels above target this pool holds as rotation headroom.
     * <p>The build-timeout signal alone is not enough for a long-lived client
     * stream. A pool can be building cleanly and still be losing tunnels: the
     * local hop of one of them drops its transport session, and the tunnel sits
     * in the pool, passing its tests, carrying nothing, until the lost-session
     * drop retires it. Measured on a live router, the pool behind an IRC client
     * proxy ran at {@code Safe: 2 (2 healthy) * Expiring: 3 * Deficit: 1} against
     * a target of 3 for most of a 70-minute window, so the outbound send that
     * stalled had no second tunnel to move to, and the server's next keepalive
     * arrived on a lease nobody could reach.
     * <p>One tunnel of headroom per failing tunnel, up to the ceiling in force. The
     * spare from sustained build timeouts is the floor of that, not an addition to
     * it - both signals describe the same "keep headroom" need, and stacking them
     * would double the pool every time both fire at once.
     *
     * @param difficultySpare spare demanded by sustained build timeouts, 0-2
     * @param lostSessionTunnels live tunnels with no session to their local hop
     * @param softDegradedTunnels live tunnels at or above the soft-degraded bar
     * @param ceiling the reserve ceiling in force, from
     *                {@link #getRotationReserveCeiling()}
     * @return tunnels to hold above target, 0 to {@code ceiling}
     * @since 0.9.72+
     */
    static int computeRotationReserve(int difficultySpare, int lostSessionTunnels,
                                      int softDegradedTunnels, int ceiling) {
        int need = Math.max(0, difficultySpare);
        int failing = Math.max(0, lostSessionTunnels) + Math.max(0, softDegradedTunnels);
        need = Math.max(need, Math.min(failing, Math.max(0, ceiling)));
        return Math.min(Math.max(0, ceiling), need);
    }

    /**
     * <p>Reserve ceiling the Tuner has in force for every pool.
     * @return the ceiling in tunnels, at least 0
     * @since 0.9.72+
     */
    public static int getRotationReserveCeiling() {
        return _rotationReserveCeiling;
    }

    /**
     * <p>Sets the reserve ceiling for every pool on this router.
     * <p>Clamped to {@code [0, ROTATION_RESERVE_CEILING_MAX]}: a ceiling below 0
     * would ask a pool to hold fewer tunnels than it is configured for, and one
     * above the maximum is a footprint no measurement on this router supports.
     *
     * @param ceiling the ceiling in tunnels
     * @since 0.9.72+
     */
    public static void setRotationReserveCeiling(int ceiling) {
        _rotationReserveCeiling = Math.min(ROTATION_RESERVE_CEILING_MAX, Math.max(0, ceiling));
    }

    /**
     * <p>Roll the build-rate window forward when it has expired.
     *
     * @param windowStart start of the current window (ms), 0 if none
     * @param now current router time (ms)
     * @param windowMs window length (ms)
     * @return start time to use for the next count — {@code now} when the
     *         window is missing or expired, otherwise unchanged
     * @since 0.9.71+
     */
    static long rotateWindowStart(long windowStart, long now, long windowMs) {
        if (windowStart <= 0 || now - windowStart >= windowMs) {
            return now;
        }
        return windowStart;
    }

    /**
     * <p>Fraction of counted build attempts that timed out.
     *
     * @param attempts build attempts in the window, may be 0
     * @param timeouts timed-out attempts in the window
     * @return rate clamped to [0.0, 1.0]; 0.0 when there were no attempts
     * @since 0.9.71+
     */
    static double timeoutRate(long attempts, long timeouts) {
        if (attempts <= 0) {
            return 0.0;
        }
        if (timeouts <= 0) {
            return 0.0;
        }
        if (timeouts >= attempts) {
            return 1.0;
        }
        return (double) timeouts / attempts;
    }

    /**
     * <p>How far ahead of expiry to start building replacements, scaled by how
     * badly this pool's builds are failing: a pool with a high build-timeout
     * rate needs more lead time because each attempt may burn a full timeout
     * (17-30s) before the next one starts.  Missing or invalid data (NaN)
     * keeps the base window. Absent statistics are not evidence of failure.
     *
     * @param rate build-timeout rate in [0.0, 1.0], NaN for no data
     * @return pre-build window in ms, in
     * [{@value #PRE_BUILD_WINDOW_MS}, {@value #MAX_PRE_BUILD_WINDOW_MS}]
     * @since 0.9.71+
     */
    static long computePreBuildWindowMs(double rate) {
        double clamped;
        if (Double.isNaN(rate) || rate < 0.0) {
            clamped = 0.0;
        } else if (rate > 1.0) {
            clamped = 1.0;
        } else {
            clamped = rate;
        }
        long scaled = (long) (PRE_BUILD_WINDOW_MS * (1.0 + clamped));
        return Math.min(Math.max(scaled, PRE_BUILD_WINDOW_MS), MAX_PRE_BUILD_WINDOW_MS);
    }

    /**
     * <p>Hard ceiling on the pre-build window a pool may run on, whatever raised
     * it. The failure-rate scaling is capped at
     * {@link #MAX_PRE_BUILD_WINDOW_MS} inside
     * {@link #computePreBuildWindowMs(double)}; the lease-aware widening is
     * added after that cap, so without a second bound a hosted pool's window
     * grows past the point where most of the pool counts as expiring.
     * <p>Measured on a live router: hosted pools ran 7m and 8m windows against
     * an 11m tunnel lifetime, and one 4-tunnel pool spent 55 proactive build
     * passes and 105 failed builds in 75s to create 17 tunnels — it was
     * spending its build budget on tunnels it already had. Half the lifetime
     * still leaves the window many times the measured build time of a fresh
     * tunnel, which is what the window is for.
     *
     * @param lifetimeMs the tunnel lifetime this pool builds to, in ms
     * @return the ceiling in ms, never below {@link #PRE_BUILD_WINDOW_MS}
     * @since 0.9.72+
     */
    static long preBuildWindowCapMs(long lifetimeMs) {
        if (lifetimeMs <= 0) {
            return PRE_BUILD_WINDOW_MS;
        }
        return Math.max(PRE_BUILD_WINDOW_MS,
                        (long) (lifetimeMs * PRE_BUILD_WINDOW_LIFETIME_FRACTION));
    }

    /**
     * <p>The window to use once {@link #needsLeaseAwarePreBuild} has asked for
     * the lease-floor widening: the widening is applied, then bounded by
     * {@link #preBuildWindowCapMs(long)}, and the bound never lowers the window
     * the pool already earned from its own build-timeout rate.
     *
     * @param preBuildWindowMs the window from {@link #computePreBuildWindowMs(double)}
     * @param leaseMinRemainingMs the lease floor to widen by
     * @param lifetimeMs the tunnel lifetime this pool builds to, in ms
     * @return the effective pre-build window in ms, never below
     *         <code>preBuildWindowMs</code>
     * @since 0.9.72+
     */
    static long widenForLeaseFloorMs(long preBuildWindowMs, long leaseMinRemainingMs,
                                     long lifetimeMs) {
        long widened = preBuildWindowMs + leaseMinRemainingMs;
        return Math.max(preBuildWindowMs, Math.min(widened, preBuildWindowCapMs(lifetimeMs)));
    }

    /**
     * <p>Whether a server pool must start replacing tunnels a lease-floor earlier,
     * because the LeaseSet it publishes has fallen to that floor.
     * <p>A pool at its target count is not the same thing as a pool that can
     * publish a healthy LeaseSet.  Every tunnel it holds may be older than the
     * expiry the published set already advertises, in which case the next mint
     * re-signs the same short copy and the advertised life cannot move.
     * Measured on a live router, hosted destinations published LeaseSets that
     * lived 3m - the {@link #LEASE_MIN_REMAINING_MS} floor - while their pools
     * sat at target with nothing building, and each re-mint logged a stored and
     * a fresh expiry of the same 3m.  A LeaseSet advertised for 3m has to be
     * re-looked-up by every client three times as often as one advertised for
     * the 10m the lease cap allows.
     * <p>Widening the window by the lease floor starts the replacement while the
     * oldest tunnel can still carry a full-length lease, and it disengages by
     * itself once the published set's life is back above the widened window, so
     * the extra builds are spent only while the supply is short.
     *
     * @param isServerPool true for an inbound pool that publishes a LeaseSet
     * @param publishedLeaseEnd end time of the earliest lease of the last LeaseSet
     *                          this pool published, 0 if none
     * @param now the current time in ms, from the router's clock
     * @param leaseMinRemainingMs the lease floor - the least life a tunnel may
     *                            have to contribute a lease
     * @param preBuildWindowMs the ordinary proactive replacement window for this pool
     * @return true to widen the replacement window by the lease floor
     * @since 0.9.72+
     */
    static boolean needsLeaseAwarePreBuild(boolean isServerPool, long publishedLeaseEnd, long now,
                                           long leaseMinRemainingMs, long preBuildWindowMs) {
        if (!isServerPool || publishedLeaseEnd <= 0) {return false;}
        return publishedLeaseEnd - now <= leaseMinRemainingMs + preBuildWindowMs;
    }

    /**
     * <p>Record one build outcome in the fixed-width rate window.  Only results
     * where a build actually went to the network count — local skips
     * (NO_TUNNELS, NO_NETDB, SKIPPED, OTHER_FAILURE) are not evidence of
     * peer timeout behavior.
     *
     * @param timedOut true if this attempt timed out
     * @param now current router time (ms)
     * @since 0.9.71+
     */
    private void recordBuildOutcome(boolean timedOut, long now) {
        synchronized (_rateWindowLock) {
            long start = rotateWindowStart(_windowStartMs, now, BUILD_RATE_WINDOW_MS);
            if (start != _windowStartMs) {
                _windowStartMs = start;
                _windowAttempts.set(0);
                _windowTimeouts.set(0);
            }
            _windowAttempts.incrementAndGet();
            if (timedOut) {
                _windowTimeouts.incrementAndGet();
            }
        }
    }

    /**
     * <p>This pool's build-timeout rate over the current window.
     *
     * @return rate in [0.0, 1.0]; 0.0 when the window is empty or stale
     *         (no builds within {@link #BUILD_RATE_WINDOW_MS})
     * @since 0.9.71+
     */
    private double getBuildTimeoutRate() {
        synchronized (_rateWindowLock) {
            long start = _windowStartMs;
            if (start <= 0 ||
                _context.clock().now() - start >= BUILD_RATE_WINDOW_MS) {
                return 0.0;
            }
            return timeoutRate(_windowAttempts.get(), _windowTimeouts.get());
        }
    }

    /**
     * <p>Write the pool's one "kept soft-failing tunnels in service" row for this
     * sweep.
     * <p>The condition is a standing one on a build-stressed router, and it belongs
     * to the pool, not to a tunnel: the tunnels are held past the soft removal bar
     * because no replacement is coming, and that is a property of how many tunnels
     * the pool can build. Written per soft failure it became the loudest WARN on the
     * router - one pool wrote 11 rows inside a millisecond and 8,741 over 5.7 hours,
     * each naming whichever tunnel was being visited. One row per sweep, restated
     * when the state moves or often enough that a quiet log cannot be read as the
     * condition having ended.
     *
     * @param stats sweep counters for this pass
     * @param now router time of this pass
     * @since 0.9.72+
     */
    private void logStressSpare(TunnelStats stats, long now) {
        if (stats.stressKept <= 0) {
            return;
        }
        double buildSuccess = _context.profileOrganizer().getTunnelBuildSuccess();
        if (!isBuildStressed(buildSuccess)) {
            return;
        }
        int successPct = (int) Math.round(buildSuccess * 100);
        boolean changed = stressSpareStateChanged(_lastStressSpareSuccessPct,
                                                  _lastStressSpareKept,
                                                  successPct, stats.stressKept);
        if (!shouldWarnStressSpare(changed, now, _lastStressSpareWarnTime)) {
            return;
        }
        _lastStressSpareWarnTime = now;
        _lastStressSpareSuccessPct = successPct;
        _lastStressSpareKept = stats.stressKept;
        if (_log.shouldWarn()) {
            _log.warn(stressSpareRow(toString(), stats.stressKept, successPct));
        }
    }

    /**
     * <p>Effective build target: base target plus the dynamic emergency boost,
     * the Tuner's failure buffer, and a reserve.  The reserve is the larger
     * of the struggle reserve (pool below target or thin LeaseSet) and the
     * failure-scaled rotation reserve - the two signals describe the same
     * "keep headroom" need, so they never stack.
     *
     * @param target the base tunnel count from the pool's configuration
     * @param stats sweep counters from this pass, for the failure evidence
     * @return how many tunnels the pool should try to hold: base target plus the
     *         emergency boost, the Tuner's failure buffer and a reserve
     */
    private int computeEffectiveTarget(int target, TunnelStats stats) {
        int failureBuffer = Tuner.getBuildFailureBuffer();
        int effectiveTarget = Math.min(target + _consecutiveEmergencies + failureBuffer,
                                       target + MAX_EMERGENCY_BOOST + failureBuffer);
        int ceiling = getRotationReserveCeiling();
        int reserve = computeRotationReserve(getDifficultySpare(), stats.lostSession,
                                             stats.softDegraded, ceiling);
        if (isStruggling()) {
            reserve = Math.max(reserve, Math.min(STRUGGLE_RESERVE, ceiling));
        }
        return effectiveTarget + reserve;
    }

    /**
     * <p>Live tunnels whose lease is inside the pre-build window, published by the
     * last sweep so {@link net.i2p.router.tunnel.pool.BuildExecutor}'s dispatch
     * ordering can read it without taking the pool lock.
     * <p>Published rather than computed on demand because the executor scores
     * every wanting pool on every dispatch cycle. Walking the pool's tunnels
     * per score would be O(tunnels x pools) per cycle, behind a lock the pool
     * needs for its own work. A count one sweep stale is the right trade: it
     * is refreshed on every sweep, and a pool that has just expired a tunnel
     * is already being told to build by the deficit term.
     *
     * @since 0.9.71+
     */
    private volatile int _nearExpiryCount;

    /**
     * <p>Tunnels in this pool whose lease falls inside the pre-build window.
     *
     * @return count of near-expiry live tunnels as of the last sweep
     * @since 0.9.71+
     */
    public int getNearExpiryCount() {return _nearExpiryCount;}

    /**
     * <p>Whether a pool entry past its expiration is an expired zombie - a tunnel the
     * expiry job should already have taken out of the pool.
     * <p>An UNTESTED tunnel is not one. ExpireJob extends an untested tunnel's expiry
     * up to MAX_UNTESTED_EXTENSIONS times, 30s each, to give the test pipeline one
     * more cycle, so an untested tunnel sitting past its expiration is exactly where
     * the expiry job left it, and the pool's own stale-untested path decides its fate:
     * in-use protection, a last-chance test, then the stale-untested prune. Reading the
     * expiration before the test status took every one of those out as a zombie about
     * two minutes before that budget ran out, defeating the extension and reporting a
     * leak that was not happening - 7,450 zombie rows in 13h30m on a live router,
     * against 58 rows from the path that handles them. Pure so the classification is
     * unit-testable without a pool.
     *
     * @param status the tunnel's test status, never null
     * @param expiration when the tunnel expires, in ms
     * @param now the current time, in ms
     * @return true if this is an expired zombie to remove and count as one
     * @since 0.9.72+
     */
    static boolean isExpiredZombie(TunnelTestStatus status, long expiration, long now) {
        return expiration <= now && status != TunnelTestStatus.UNTESTED;
    }

    /**
     * <p>Sweep the pool under lock: drop expired tunnels and count the rest.
     * An UNTESTED tunnel expiring within the pre-build window that recently
     * carried verified traffic is spared the prune — the data proves it works
     * (inbound tunnels are marked GOOD outright; outbound stay UNTESTED but
     * live). Only truly idle UNTESTED tunnels are pruned, so they cannot block
     * emergency builds (untestedCount &gt; 0) or cancel replacement builds
     * (deficit -= untestedCount), which would deadlock the pool at zero usable
     * tunnels until natural expiry.
     *
     * @param now the current time
     * @param preBuildThreshold cutoff for the pre-build decision
     * @return the counts for the pool's tunnels
     */
    private TunnelStats sweepExpiredAndCountTunnels(long now, long preBuildThreshold) {
        TunnelStats stats = new TunnelStats();
        _tunnelsLock.lock();
        try {
            // getLastTransferred() stores wall clock; read it once per sweep.
            long wallNow = System.currentTimeMillis();
            // Sweep zombie tunnels: tunnels past expiration still in the pool that
            // ExpireJob never took out - an entry that was never scheduled, or one
            // removed from the expiry map without removing the tunnel. These inflate
            // the pool count and block replacement builds. An UNTESTED tunnel past
            // its expiration is not one of these; see isExpiredZombie().
            Iterator<TunnelInfo> it = _tunnels.iterator();
            while (it.hasNext()) {
                TunnelInfo t = it.next();
                if (isExpiredZombie(t.getTestStatus(), t.getExpiration(), now)) {
                    removeTunnelFromPool(it, t);
                    stats.expiredZombies++;
                    continue;
                }
                // Count UNTESTED — they're in the pool awaiting test, including the
                // ones past their expiration that the expiry job extended on purpose.
                if (t.getTestStatus() == TunnelTestStatus.UNTESTED) {
                    handleStaleUntested(it, t, stats, now, wallNow, preBuildThreshold);
                    continue;
                }
                // Count FAILING/FAILED tunnels separately — they can't route traffic
                // but their slots need replacement builds. FAILED is tracked apart
                // from FAILING because addTunnel() will swap a FAILED tunnel out of a
                // full pool and a FAILING one only when the pool is not a server pool.
                if (t.getTunnelFailed()) {
                    stats.failedCount++;
                    stats.failingCount++;
                    continue;
                }
                if (t.getTestStatus() == TunnelTestStatus.FAILING) {stats.failingCount++; continue;}
                // A tunnel with no session to its local hop is a slot the network
                // is still being told to use and that we cannot use for a rotated
                // send. It stays in the pool until the lost-session drop retires it
                // (45s when a published lease names it), but it is not healthy
                // cover, so a pool of them builds its replacements now rather than
                // after the drop.
                if (t.getLocalHopMissingSince() > 0) {
                    countLiveTunnel(t, stats, preBuildThreshold);
                    if (t.getExpiration() > preBuildThreshold) {
                        stats.lostSession++;
                    }
                    continue;
                }
                // Soft-degraded tunnels may still pass tests but fail data-phase
                // sends; they occupy a safe slot until the soft removal bar
                // rotates them out.  Track separately so healthy-safe excludes
                // them for deficit/throttle decisions without double-counting
                // them as hard-failing (they are not FAILING).
                if (isSoftDegraded(t)) {
                    countLiveTunnel(t, stats, preBuildThreshold);
                    if (t.getExpiration() > preBuildThreshold) {
                        stats.softDegraded++;
                        if (t.getSoftFailures() > SOFT_REMOVAL_THRESHOLD) {
                            stats.stressKept++;
                        }
                    }
                    continue;
                }
                countLiveTunnel(t, stats, preBuildThreshold);
                // GOOD but never measured: promoted by traffic proof through
                // clearTestFailures() rather than by a test, so it has no
                // latency reading and no retest chain was ever created for
                // it.  Re-offer it as a first test so it gets measured before
                // already-tested tunnels are retested.
                if (t instanceof PooledTunnelCreatorConfig && t.getLastLatency() < 0) {
                    addStrandedTest(stats, (PooledTunnelCreatorConfig) t);
                }
            }
        } finally {
            _tunnelsLock.unlock();
            // Written outside the lock so a reader on the executor thread never
            // blocks on the pool's lock to read a hint. The release above orders
            // it after the sweep, so the counts appear together.
            _nearExpiryCount = stats.nearExpiry;
        }
        return stats;
    }

    /**
     * <p>Collect a tunnel for the stranded re-offer, bounded by
     * {@link TestJob#MAX_STRANDED_OFFERS_PER_SWEEP} per sweep.
     *
     * @param stats counters from the running sweep
     * @param cfg the tunnel to collect
     * @since 0.9.71+
     */
    private static void addStrandedTest(TunnelStats stats, PooledTunnelCreatorConfig cfg) {
        if (stats.strandedTests == null) {
            stats.strandedTests = new ArrayList<PooledTunnelCreatorConfig>(
                    TestJob.MAX_STRANDED_OFFERS_PER_SWEEP);
        }
        if (stats.strandedTests.size() < TestJob.MAX_STRANDED_OFFERS_PER_SWEEP) {
            stats.strandedTests.add(cfg);
        }
    }

    /**
     * <p>Remove a tunnel from the pool and, if it is a build config, from the
     * dispatcher and the expiry map as well. Cancelling only the expiry job
     * leaves the dispatcher holding the config, and with it the whole hop
     * object graph, for the life of the router.
     *
     * @param it the iterator over the pool's tunnel list, advanced past the tunnel
     * @param t the tunnel being removed
     */
    private void removeTunnelFromPool(Iterator<TunnelInfo> it, TunnelInfo t) {
        it.remove();
        removeFromDispatcherAndExpiration(t);
    }

    /**
     * <p>Handle an UNTESTED tunnel: a tunnel still UNTESTED within the
     * pre-build window (expiring in &lt; 3 min) is stuck — the test queue
     * never reached it (saturated) or it was abandoned after a pool
     * reset.  If it still has enough life for one test round trip, keep
     * it and queue that last-chance test (the sweep schedules it outside
     * the lock) instead of discarding an unproven lease; otherwise prune
     * it, unless it has recently carried verified traffic.  A kept tunnel
     * counts as near-expiring: it still triggers deficit replacements and
     * remains usable until it expires or the test resolves it.  A tunnel
     * with more than the pre-build window of life is also collected for
     * the stranded re-offer — it must not wait for expiry to get its
     * first test.
     *
     * @param it the iterator over the pool's tunnels, advanced past the tunnel when
     *           it is pruned
     * @param t the UNTESTED tunnel under consideration
     * @param stats the sweep's counters, updated with the outcome
     * @param now the current time in ms, from the router's clock
     * @param wallNow the current wall-clock time in ms, compared against the
     *                tunnel's last transfer timestamp
     * @param preBuildThreshold the ms timestamp ending the pre-build window: a tunnel
     *                          expiring before it needs a replacement build now
     */
    private void handleStaleUntested(Iterator<TunnelInfo> it, TunnelInfo t, TunnelStats stats,
                                     long now, long wallNow, long preBuildThreshold) {
        if (t.getExpiration() < preBuildThreshold) {
            // In-use protection: never tear down a tunnel that has
            // recently carried verified traffic.
            if (isProtectedInUse(t, wallNow)) {
                if (_settings.isInbound()) {
                    stats.nearExpiry++;
                } else {
                    stats.untestedCount++;
                }
                return;
            }
            if (t instanceof PooledTunnelCreatorConfig &&
                isLastChanceTestable(t.getExpiration(), now, LAST_CHANCE_MIN_LIFE_MS)) {
                if (stats.lastChanceTests == null) {
                    stats.lastChanceTests = new ArrayList<PooledTunnelCreatorConfig>(2);
                }
                stats.lastChanceTests.add((PooledTunnelCreatorConfig) t);
                stats.nearExpiry++;
                return;
            }
            removeTunnelFromPool(it, t);
            stats.staleUntestedCount++;
            return;
        }
        // Life beyond the pre-build window: still awaiting its first test.
        // The test queue never reached it (a drop under the queued cap, or a
        // build whose offer was denied) — collect it so the sweep re-offers
        // stranded tunnels to the batched pump instead of only counting them.
        if (t instanceof PooledTunnelCreatorConfig) {
            addStrandedTest(stats, (PooledTunnelCreatorConfig) t);
        }
        stats.untestedCount++;
    }

    /**
     * <p>Whether a tunnel expiring within the pre-build window still has
     * enough life left for a last-chance test to mean anything.
     *
     * @param expiration tunnel expiration (router clock, ms)
     * @param now current router time (ms)
     * @param minLifeMs minimum remaining life for the test to be worthwhile
     * @return true when at least {@code minLifeMs} of life remains
     * @since 0.9.71+
     */
    static boolean isLastChanceTestable(long expiration, long now, long minLifeMs) {
        return expiration - now >= minLifeMs;
    }

    /**
     * <p>Offer one last-chance test for each stale-but-testable UNTESTED
     * tunnel the sweep kept.  Called outside the pool lock; the candidates
     * go to the batched first-test pump ({@link TestJob#offerFirstTest}),
     * which dedupes by tunnel key and applies the in-flight gates at drain
     * time, so repeated ensure passes cannot double-queue and a denied
     * offer is retried on the next sweep.
     *
     * @param stats the sweep's counters, whose lastChanceTests list holds the
     *              candidates
     */
    private void scheduleLastChanceTests(TunnelStats stats) {
        List<PooledTunnelCreatorConfig> tests = stats.lastChanceTests;
        if (tests == null || tests.isEmpty()) {
            return;
        }
        if (_context.router().gracefulShutdownInProgress() || _manager.disableTunnelTesting()) {
            return;
        }
        int offered = 0;
        for (PooledTunnelCreatorConfig cfg : tests) {
            if (offered >= MAX_LAST_CHANCE_PER_SWEEP) {
                break;
            }
            if (TestJob.offerFirstTest(_context, cfg, this)) {
                // Record the admission so TestJob's early-expiry gate admits
                // the test that is already queued for this stale tunnel;
                // the deadline snapshots the current expiration, and the
                // test's own settlement (or expiry) revokes it.
                cfg.admitLastChance(_context.clock().now(),
                                    TunnelCreatorConfig.LastChanceReason.STALE_UNTESTED);
                offered++;
            }
        }
        if (offered > 0 && _log.shouldInfo()) {
            _log.info(toString() + " -> Offered " + offered +
                      " last-chance test(s) for stale UNTESTED tunnel(s)" +
                      "\n* Expiring within the pre-build window");
        }
    }

    /**
     * <p>Offer tunnels that have never produced a latency reading.
     * These are UNTESTED tunnels whose first test never got scheduled (the
     * queued cap dropped the build-time offer or the pool was saturated),
     * and tunnels promoted to GOOD by traffic proof alone, which have no
     * retest chain to inherit.
     * Called outside the pool lock; offer-time dedupe (buffer keys and the
     * running-test registry) makes repeated sweeps idempotent, and the
     * pump's in-flight gates bound how many dispatch per cycle.  Without
     * this, the sweep only counted them: stranded tunnels stayed UNTESTED
     * until expiry while their untestedCount held replacement builds back,
     * and traffic-promoted tunnels were never measured at all.
     *
     * @param stats counters from the sweep that collected the candidates
     * @since 0.9.71+
     */
    private void offerStrandedTests(TunnelStats stats) {
        List<PooledTunnelCreatorConfig> stranded = stats.strandedTests;
        if (stranded == null || stranded.isEmpty()) {
            return;
        }
        if (_context.router().gracefulShutdownInProgress() || _manager.disableTunnelTesting()) {
            return;
        }
        int offered = 0;
        for (PooledTunnelCreatorConfig cfg : stranded) {
            if (TestJob.offerFirstTest(_context, cfg, this)) {
                offered++;
            }
        }
        if (offered > 0 && _log.shouldInfo()) {
            _log.info(toString() + " -> Offered " + offered +
                      " unmeasured tunnel(s) for first-test dispatch");
        }
    }

    /**
     * <p>Whether an UNTESTED tunnel expiring within the pre-build window is
     * protected: it recently carried verified traffic.  Protection also
     * retires stale test bookkeeping — verified bytes are proof in either
     * direction, same as {@link #clearFailingOnTraffic}.
     *
     * @param t the UNTESTED tunnel under consideration
     * @param wallNow the current wall-clock time in ms, compared against the
     *                tunnel's last transfer timestamp
     * @return true if the tunnel is protected because it recently carried verified
     *         traffic, in which case its stale test bookkeeping is cleared
     */
    private boolean isProtectedInUse(TunnelInfo t, long wallNow) {
        if (t instanceof PooledTunnelCreatorConfig) {
            PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) t;
            if (cfg.getVerifiedBytesTransferred() > 0 &&
                wallNow - cfg.getLastTransferred() < IN_USE_TRAFFIC_MS &&
                cfg.getTestStatus() != TunnelTestStatus.FAILED) {
                cfg.clearTestFailures();
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Clear FAILING/FAILED flags on tunnels that have provably carried real
     * traffic recently.  Data that actually moved through the tunnel is
     * stronger evidence than a tunnel test, so the tunnel has not failed and
     * must stay selectable and in the pool.  A test failure on such a tunnel
     * is a reply-path false negative.
     * <p>
     * Proof is direction-neutral: InboundEndpointProcessor stamps only after
     * the tunnel's crypto verified, and OutboundClientMessageOneShotJob's
     * SendSuccessJob stamps only after the remote peer replied to the
     * message.  Neither dispatch nor a bare gateway accept reaches either
     * call site, so the old inbound-only restriction no longer describes
     * what the marker means.
     * <p>
     * FAILED (3+ consecutive failures) is dead and is NOT cleared here.  A
     * traffic stamp proves one packet got through, which is not evidence
     * against three consecutive failed tests; only a real passing test (or a
     * rebuild) returns a dead tunnel to service.  FAILING (1-2 failures) is
     * transient by definition and clears on a single proof.  A genuinely
     * dead tunnel stamps neither marker, so it stays FAILING/FAILED, is
     * excluded from {@link #getUsableTunnelCount} and
     * {@link #getHealthyTunnelCount} while marked, and ages out at natural
     * expiry — retention cannot strand it as usable.
     * <p>
     * UNTESTED tunnels that have delivered verified bytes are promoted to
     * GOOD outright as well.  A tunnel that received real end-to-end traffic
     * is proven to work — waiting for a TestJob that may never be scheduled
     * (the fresh tunnel can sit UNTESTED until expiry while the pool keeps
     * rebuilding replacements) means the published LeaseSet stays thin even
     * though usable tunnels are standing.  Promoting proof-of-traffic
     * UNTESTED tunnels lets LeaseSet building see them immediately.
     * Verified-bytes is required for UNTESTED (not just recency) because
     * such a tunnel has never passed an explicit test, so its only proof is
     * actual data arrival.
     * <p>
     * TESTING is promoted on the same proof, but only while no round is
     * outstanding for the tunnel.  A round that started and then deferred for
     * want of a usable partner leg leaves the tunnel TESTING having sent nothing,
     * which is the same evidentiary position as UNTESTED, and it is a position a
     * short pool cannot leave on its own - the test needs a partner from the
     * direction that is short.  A tunnel delivering verified bytes has already
     * answered the question that round was going to ask, so it is promoted and an
     * expedited round is requested.  A round that is actually in flight is a
     * different matter: promotion zeroes the consecutive-failure count and the
     * data-trust exemption budget, so the verdict the round is about to write
     * lands on a reset counter, the tunnel never reaches FAILED and is never
     * replaced, and this sweep and the round trade the standing back and forth
     * for the tunnel's whole life.  Verified-bytes is required for TESTING for the
     * same reason as for UNTESTED.
     * <p>
     * Called from the periodic pool maintenance sweep (once a minute).
     * @since 0.9.71+ widened to a mid-test tunnel
     */
    public void clearFailingOnTraffic() {
        long now = System.currentTimeMillis();
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (!(info instanceof PooledTunnelCreatorConfig)) {continue;}
                PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
                TunnelTestStatus ts = cfg.getTestStatus();
                if (!promotesOnTraffic(ts, cfg.getVerifiedBytesTransferred(),
                                       TestJob.hasRoundOutstanding(_context, cfg))) {continue;}
                long lastTraffic = cfg.getLastRealTraffic();
                if (lastTraffic <= 0 || now - lastTraffic >= TestJob.TRAFFIC_PROOF_MS) {continue;}
                long age = now - lastTraffic;
                cfg.clearTestFailures();
                // Traffic is an inference from data that arrived; the test is the
                // confirmation. Ask for it now: the tunnel is GOOD from here, so
                // the cadence would otherwise drop it to the healthy-tunnel delay
                // and the promotion would stand unconfirmed for its whole life.
                cfg.requestExpeditedTest();
                if (_log.shouldInfo()) {
                    _log.info(toString() + " -> Marked " + tunnelDirection() + "tunnel good on traffic" +
                              "\n* Promoted from " + ts.name().toLowerCase(Locale.ROOT) +
                              " * Verified bytes: " + cfg.getVerifiedBytesTransferred() +
                              " * Last real traffic: " + age + "ms ago");
                }
            }
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Pure decision: does a fresh proof of delivery clear this tunnel's test
     * standing and promote it to GOOD?
     * <p>A round in flight answers for the tunnel, so nothing here does while one
     * is outstanding. Promotion is not a no-op: {@code clearTestFailures()} zeroes
     * the consecutive-failure count and the bounded data-trust exemption budget,
     * and the sweep then asks for another round. Overwriting a verdict that is on
     * its way therefore lands that verdict on a reset counter, the tunnel never
     * reaches FAILED, never is replaced, and the sweep and the round take turns
     * changing its standing forever. Measured on a live router over 14 minutes:
     * 161 promotions, 76 of them one pool's outbound direction, one batch every
     * sweep, with every one of that pool's outbound tunnels still unverified.
     * <p>FAILING is transient by definition (1-2 failures) and one proof outweighs
     * it. UNTESTED and TESTING have no result recorded either way, so they are
     * promoted on the same terms and both need verified bytes, not a recent stamp -
     * a stamp alone says a packet was sent, verified bytes say data arrived and was
     * decrypted. A TESTING tunnel with no round outstanding is the one a round
     * deferred for want of a partner and never sent, which is why the standing
     * alone is not enough to decide. FAILED (3+ consecutive failures) is dead and
     * is never revived here: one packet through is no answer to three failed
     * rounds, and only a passing test or a rebuild returns it.
     *
     * @param status the tunnel's current test standing
     * @param verifiedBytes bytes the endpoint confirmed arriving, 0 when none
     * @param roundOutstanding true while a test round holds this tunnel and its
     *                         verdict has not been written yet
     * @return true if the traffic proof promotes the tunnel
     * @since 0.9.72+ takes whether a round is outstanding
     */
    static boolean promotesOnTraffic(TunnelTestStatus status, long verifiedBytes,
                                     boolean roundOutstanding) {
        if (roundOutstanding) {return false;}
        if (status == TunnelTestStatus.FAILING) {return true;}
        if (status != TunnelTestStatus.UNTESTED && status != TunnelTestStatus.TESTING) {
            return false;
        }
        return verifiedBytes > 0;
    }

    /**
     * <p>How long a TESTING standing may carry its round claim before the pool
     * treats that round as gone.
     * <p>A dispatched round is over inside the test period, which is clamped at
     * {@code i2p.tunnel.testJob.maxTestPeriod} (15s by default) and multiplied by at
     * most two by the adaptive ramp, so 30s is the longest one stays outstanding.
     * The rest of this window is margin for a round that is queued but not yet
     * dispatched: it holds the tunnel's claim without re-stamping, and the sweep
     * that uses this checks the claim directly, so the margin only has to cover
     * job-queue lag.
     */
    static final long TESTING_STALE_MS = 2 * 60 * 1000L;

    /**
     * <p>Pure decision: has this tunnel's round claim outlived any round that
     * could still be running?
     * <p>A claim of 0 means the tunnel was never tested at all, which is UNTESTED
     * standing and nothing to recover.
     *
     * @param testStartedAt the wall-clock ms of the tunnel's most recent round
     *                      claim, 0 when it was never claimed
     * @param now the current wall-clock ms
     * @return true if the claim is older than {@link #TESTING_STALE_MS}
     * @since 0.9.72+
     */
    static boolean isStaleTestStanding(long testStartedAt, long now) {
        return testStartedAt > 0 && now - testStartedAt >= TESTING_STALE_MS;
    }

    /**
     * <p>Put tunnels left mid-test with no round behind the standing back to
     * UNTESTED, so the pool asks for a verdict again instead of holding the
     * standing for the rest of the tunnel's life.
     * <p>TESTING means a round is in progress, and the pool acts on that: it
     * protects the tunnel from replacement, the LeaseSet top-up ranks it as
     * mid-test, and the traffic sweep leaves it alone while the verdict is on its
     * way. A standing that outlives its round keeps all of that protection with no
     * verdict coming. The deferral paths restore the standing now
     * ({@code TestJob.undoRoundStart()}), but a round can also end without one -
     * a job dropped on a shutdown path, a callback that never fires - and without
     * this backstop the tunnel is frozen mid-test until it expires. Measured on a
     * live router: 3-7 tunnels per pool parked in TESTING, none of them ever
     * verified, while the pools published LeaseSets short of their target.
     * <p>A tunnel whose round is still claimed is skipped however old its stamp
     * is: the claim, not the clock, is the authority on what is running.
     *
     * @return the number of tunnels returned to UNTESTED, 0 when none were stale
     * @since 0.9.72+
     */
    public int resetStaleTestStanding() {
        long now = System.currentTimeMillis();
        int reset = 0;
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo info = _tunnels.get(i);
                if (!(info instanceof PooledTunnelCreatorConfig)) {continue;}
                if (info.getTestStatus() != TunnelTestStatus.TESTING) {continue;}
                PooledTunnelCreatorConfig cfg = (PooledTunnelCreatorConfig) info;
                if (TestJob.hasRoundOutstanding(_context, cfg)) {continue;}
                if (!isStaleTestStanding(cfg.getTestStartedAt(), now)) {continue;}
                cfg.restoreTestStanding(TunnelTestStatus.UNTESTED);
                reset++;
            }
        } finally {_tunnelsLock.unlock();}
        if (reset > 0) {
            _context.statManager().addRateData("tunnel.testStaleTestingReset", reset);
        }
        return reset;
    }

    /**
     * <p>The extra lead time one tunnel's replacement gets, so a pool's replacement
     * builds do not all fall in the same pass.
     * <p>Derived from the tunnel's own expiry stamp, so it is stable across
     * sweeps: a value that moved between passes would flap the classification and
     * buy extra builds instead of spreading them out.
     * <p>The multiply by an odd constant is what does the work. Consecutive
     * expiries - the phase-locked case this exists for, tunnels built in one pass
     * expiring seconds apart - stay side by side under a plain modulo and would
     * all receive the same lead time.
     *
     * @param expirationMs the tunnel's expiry timestamp, in ms since the epoch
     * @return the extra lead time in ms, in
     *         [0, {@value #REPLACEMENT_LEAD_JITTER_MS})
     * @since 0.9.72+
     */
    static long replacementLeadJitterMs(long expirationMs) {
        long mixed = expirationMs * 0x9E3779B97F4A7C15L;
        mixed ^= mixed >>> 33;
        return Math.floorMod(mixed, REPLACEMENT_LEAD_JITTER_MS);
    }

    /**
     * <p>Count a live non-UNTESTED tunnel: safe when it outlives the
     * pre-build window, else near expiry.
     * <p>The window is this tunnel's own - the pool's window plus its stable
     * lead-time jitter - so a pool's replacement demand spreads across the
     * window instead of arriving as one burst. Only ever earlier than the pool's
     * window, never later, so a tunnel is never left without a replacement
     * building against it. The stale-UNTESTED prune deliberately keeps the
     * unjittered threshold: widening it there would tear down an untested tunnel
     * up to {@link #REPLACEMENT_LEAD_JITTER_MS} before its life ran out.
     *
     * @param t the tunnel to classify
     * @param stats the sweep's counters, incremented for the tunnel
     * @param preBuildThreshold the ms timestamp ending the pre-build window: a
     *                          tunnel expiring after it counts as safe
     */
    private void countLiveTunnel(TunnelInfo t, TunnelStats stats, long preBuildThreshold) {
        long ownWindow = preBuildThreshold + replacementLeadJitterMs(t.getExpiration());
        if (t.getExpiration() > ownWindow) {
            stats.safeActive++;
        } else {
            stats.nearExpiry++;
        }
    }

    /**
     * <p>Builds the row reporting zombie tunnels removed by a cleanup sweep.
     * <p>The window is part of the measurement: the sweep runs every few seconds and the
     * row is written once per window, so a bare count says nothing until the reader knows
     * how long it took to accumulate - a pool that removed one tunnel in ten minutes is
     * cycling normally, one that removed one a minute is churning.
     *
     * @param pool the pool's own label, the subject of the row
     * @param removed zombie tunnels removed since the last row was written
     * @param windowMs how long those removals took to accumulate, in ms
     * @return the row on one line, naming the count and the window it stands for
     * @since 0.9.72+
     */
    static String zombieCleanupLine(String pool, int removed, long windowMs) {
        // One line: the whole row is a subject, an outcome and two values, and a
        // continuation line for a pair of numbers spends the layout on nothing. No
        // "from pool": the pool is the subject of the row already.
        return pool + " -> Removed " + removed +
               (removed == 1 ? " expired zombie tunnel" : " expired zombie tunnels") +
               " in " + DataHelper.formatDuration(windowMs);
    }

    /**
     * <p>The row for a build pass that started replacements on its own initiative.
     * <p>The pool tally was one run of six values behind a {@code \n* } marker, so it
     * could not break and ran 106 columns on a live router - the deficit and the
     * builds already in flight, the two numbers that say whether the pool is
     * catching up, sat past the page.
     *
     * @param pool the pool's own label, the subject of the row
     * @param needed replacements this pass is starting
     * @param emergencies consecutive emergencies that raised the build target, 0 to
     *                    leave the boost off the row
     * @param safe tunnels usable now
     * @param healthySafe usable tunnels that are not soft-degraded
     * @param nearExpiry tunnels expiring inside the replacement window
     * @param failing tunnels failing their tests
     * @param deficit how far the pool is short of its target
     * @param inProgress builds already in flight
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String proactiveRow(String pool, int needed, int emergencies, int safe,
                               int healthySafe, int nearExpiry, int failing, int deficit,
                               int inProgress) {
        List<String> segs = new ArrayList<>(7);
        segs.add("Safe: " + safe + " (" + healthySafe + " healthy)");
        segs.add("Expiring: " + nearExpiry);
        segs.add("Failing: " + failing);
        segs.add("Deficit: " + deficit);
        segs.add("In progress: " + inProgress);
        if (emergencies > 0)
            segs.add("Boosted by: " + emergencies);
        return Log.packRow(pool + " -> Proactively building " + needed + " replacements",
                           segs);
    }

    /**
     * <p>The row for a pool that kept failing tunnels in service because replacing
     * them would leave it with nothing to use.
     * <p>Hand-joined the row measured 103 columns on a live router - the label, the
     * finding and the two measurements in one run - with the build-success ratio that
     * says why the pool is being lenient off the end.
     *
     * @param pool the pool's own label, the subject of the row
     * @param kept soft-failing tunnels left in service
     * @param successPct build success as a whole percentage
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String stressSpareRow(String pool, int kept, int successPct) {
        List<String> segs = new ArrayList<>(2);
        segs.add("Tunnels: " + kept);
        segs.add("Build success: " + successPct + '%');
        return Log.packRow(pool + " -> Kept soft-failing tunnels in service", segs);
    }

    /**
     * <p>The per-sweep row under the throttled zombie summary: what this sweep took
     * out, and how many the summary still owes.
     *
     * @param pool the pool's own label, the subject of the row
     * @param removed zombie tunnels this sweep removed
     * @param sinceRow zombie tunnels removed since the last summary row was written
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String zombieDebugRow(String pool, int removed, int sinceRow) {
        return Log.packRow(pool + " -> Cleaned up " + removed +
                           (removed == 1 ? " expired zombie tunnel" : " expired zombie tunnels"),
                           Collections.singletonList("Total since the last row: " + sinceRow));
    }

    /**
     * <p>The row for a deficit build, naming the bucket the deficit actually came
     * from - the row used to say "aging leases" for a pool whose tunnels had failed
     * or failed their last test, 151 rows of it, and at 100s of pool age the leases
     * could not have been aging.
     *
     * @param pool the pool's own label, the subject of the row
     * @param needed replacements this pass is starting
     * @param reason what the deficit came from, in words
     * @param fresh tunnels usable and not near expiry
     * @param target the pool's effective build target
     * @param failed tunnels failing their tests, 0 to leave the segment off
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String deficitBuildRow(String pool, int needed, String reason, int fresh, int target,
                                  int failed) {
        List<String> segs = new ArrayList<>(2);
        segs.add("Fresh: " + fresh + " / " + target);
        if (failed > 0)
            segs.add("Failed: " + failed);
        return Log.packRow(pool + " -> Building " + needed + " replacements for " + reason, segs);
    }

    /**
     * <p>The row for a fresh-build pass this pool cannot run, naming the gate that
     * refused it.
     * <p>The old rows dumped their state instead - {@code alive: true * Inbound: true
     * * Exploratory: false} at 106 columns, and {@code last deficit build 5000ms ago
     * (dedup)} - and never said which condition failed, so reading one meant knowing
     * the gate from the source.
     *
     * @param pool the pool's own label, the subject of the row
     * @param reason the gate that refused, in words
     * @return the row on one line, never null
     * @since 0.9.72+
     */
    static String freshSkipRow(String pool, String reason) {
        return Log.packRow(pool + " -> Skipping a fresh build",
                           Collections.singletonList("Reason: " + reason));
    }

    /**
     * <p>The row for a pool that has no room for the build that just arrived, with the
     * counts that say whether the surplus was wasted or the pool is simply full.
     * <p>The old row put the capacity comparison in a parenthetical and the rest on two
     * hand-broken continuation lines - three lines for one event - and the tunnel being
     * refused came last, where the reader had to scroll for it.
     *
     * @param pool the pool's own label, the subject of the row
     * @param usable usable tunnels in the pool before this add
     * @param maxUsable capacity ceiling above which the add is refused
     * @param target the ordinary active-count target
     * @param dying usable tunnels inside the pre-build window, about to free a slot
     * @param inProgress builds still in flight
     * @param tunnel the build being refused
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String capacityRow(String pool, int usable, int maxUsable, int target, int dying,
                              int inProgress, Object tunnel) {
        List<String> segs = new ArrayList<>(6);
        segs.add("Usable: " + usable);
        segs.add("Capacity: " + maxUsable);
        segs.add("Target: " + target);
        segs.add("Expiring: " + dying);
        segs.add("In flight: " + inProgress);
        segs.add("Refused: " + tunnel);
        return Log.packRow(pool + " -> Pool at capacity, all tunnels GOOD", segs);
    }

    /**
     * <p>The row for a LeaseSet publish, saying in its own words whether a gate forced
     * the publish or the pool is publishing on schedule.
     * <p>The old row led with the pool alone on its first line, then the event with a
     * {@code force: true} flag and a bare count in a parenthetical - two lines, and the
     * flag told a reader nothing who had not read the gate.
     *
     * @param pool the pool's own label, the subject of the row
     * @param forced the effective force flag, true if a gate made the publish urgent
     * @param tunnels tunnels the published LeaseSet will carry
     * @return the row on one line, never null
     * @since 0.9.72+
     */
    static String refreshRow(String pool, boolean forced, int tunnels) {
        return Log.packRow(pool + " -> " +
                           (forced ? "Forcing a LeaseSet publish" : "Publishing the LeaseSet"),
                           Collections.singletonList("Tunnels: " + tunnels));
    }

    /**
     * <p>The row for a build pass that started nothing because the pool already has
     * enough builds in flight.
     * <p>The old row broke the same four counts over three lines by hand, spending a
     * line on each pair, and spelled the pool's own state out in prose where a short
     * label does the job.
     *
     * @param pool the pool's own label, the subject of the row
     * @param inProgress builds already in flight
     * @param cap how many builds this pool may have in flight
     * @param target the pool's effective build target
     * @param safeActive tunnels usable and not near expiry
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String buildCapRow(String pool, int inProgress, int cap, int target, int safeActive) {
        List<String> segs = new ArrayList<>(4);
        segs.add("In flight: " + inProgress);
        segs.add("Build cap: " + cap);
        segs.add("Target: " + target);
        segs.add("Safe: " + safeActive);
        return Log.packRow(pool + " -> Skipping a build pass", segs);
    }

    /**
     * <p>The clock every throttled per-pool row is measured on: the wall clock.
     * <p>A row that reports "7 in 5m" makes a claim about real elapsed time, so its
     * throttle has to be measured in real time too. The router's estimated clock - what
     * tunnel ages, expiries and the pre-build window are all measured against - does not
     * track real time, it is revised in jumps as peers report their own clocks. Measured on
     * a live router whose peers logged 203s and 262s of clock skew inside one window, a
     * pool with a five-minute row floor wrote four of those rows 2m34s apart and the last
     * printed "in 6m": the estimate had advanced six minutes while the wall clock had
     * advanced two and a half. Reading the cadence off the estimate releases the throttle
     * early and prints a window that never elapsed.
     *
     * @return the current wall time in ms
     * @since 0.9.72+
     */
    static long logClockMs() {
        return System.currentTimeMillis();
    }

    /**
     * <p>Pure decision: is a throttled per-pool row due?
     * <p>A pool that has never written the row writes it on the first event rather than
     * waiting out the interval, so a {@code lastRowMs} of 0 is always due.
     *
     * @param lastRowMs when the previous row was written, in ms, 0 for none written yet
     * @param nowMs the current time on the same clock, in ms
     * @param intervalMs the minimum gap between rows, in ms
     * @return true to write the row
     * @since 0.9.72+
     */
    static boolean rowDue(long lastRowMs, long nowMs, long intervalMs) {
        return nowMs - lastRowMs >= intervalMs;
    }

    /**
     * <p>Pure decision: the window a throttled per-pool row may claim to cover.
     * <p>The first row has no predecessor to measure against, so it claims the interval it
     * was written on. Every later row claims the real gap since the last one, which is what
     * makes its count readable as a rate - and is the figure that read "in 6m" for two and
     * a half minutes of real time when the cadence was measured on the estimated clock.
     *
     * @param lastRowMs when the previous row was written, in ms, 0 for none written yet
     * @param nowMs the current time on the same clock, in ms
     * @param intervalMs the minimum gap between rows, in ms - the window the first row
     *                   claims
     * @return the window in ms, never below 1 once a row has been written
     * @since 0.9.72+
     */
    static long rowWindowMs(long lastRowMs, long nowMs, long intervalMs) {
        return lastRowMs <= 0 ? intervalMs : Math.max(1L, nowMs - lastRowMs);
    }

    /**
     * <p>Builds the row reporting builds a pool admitted past its tunnel cap to
     * replace tunnels about to expire.
     * <p>The window is part of the measurement: a bare count of acceptances says nothing
     * about whether the pool grazes its cap now or sits on it, and the row is written once
     * per window, so the reader needs to know how long the count took to accumulate.
     *
     * @param pool the pool's own label, the subject of the row
     * @param accepted builds admitted since the last row was written
     * @param windowMs how long those acceptances took to accumulate, in ms
     * @param dying tunnels expiring inside the pre-build window, the reason for the cap
     * @param usable tunnels a new build would have to fit under
     * @param maxUsable the cap on usable tunnels
     * @return the row, one continuation line carrying the counts
     * @since 0.9.72+
     */
    static String pastCapLine(String pool, int accepted, long windowMs, int dying,
                              int usable, int maxUsable) {
        return pool + " -> Accepted a build past the cap for tunnels expiring soon" +
               "\n* Accepted: " + accepted + " in " +
               DataHelper.formatDuration(windowMs) +
               " * Expiring: " + dying + " * Usable: " + usable +
               " * Maximum: " + maxUsable;
    }

    /**
     * <p>Report the tunnels a cleanup sweep removed, one row per pool per window.
     * <p>A sweep runs every few seconds, so a row per sweep is a row per second - see
     * {@link #ZOMBIE_CLEANUP_LOG_INTERVAL_MS}. The removals are carried across the
     * window so the row that is written says how much it stands for.
     *
     * @param stats the sweep's counters holding the cleanup tallies
     */
    private void logCleanupSummary(TunnelStats stats) {
        if (stats.expiredZombies > 0) {
            _zombiesSinceCleanupLog += stats.expiredZombies;
            long rowNow = logClockMs();
            if (rowDue(_lastCleanupRowMs, rowNow, ZOMBIE_CLEANUP_LOG_INTERVAL_MS)) {
                long windowMs = rowWindowMs(_lastCleanupRowMs, rowNow, ZOMBIE_CLEANUP_LOG_INTERVAL_MS);
                _lastCleanupRowMs = rowNow;
                if (_log.shouldWarn())
                    _log.warn(zombieCleanupLine(toString(), _zombiesSinceCleanupLog, windowMs));
                _zombiesSinceCleanupLog = 0;
            } else if (_log.shouldDebug()) {
                _log.debug(zombieDebugRow(toString(), stats.expiredZombies,
                                          _zombiesSinceCleanupLog));
            }
        }
        if (stats.staleUntestedCount > 0 && _log.shouldWarn()) {
            _log.warn(toString() + " -> Pruned " + stats.staleUntestedCount +
                      (stats.staleUntestedCount == 1 ? " stale untested tunnel" :
                       " stale untested tunnels") + " the test queue never reached");
        }
    }

    /**
     * <p>Decay the collapse counter: reset when stable or empty (a high counter
     * on an empty pool inflates the target and hoards broken tunnels), else
     * decrement by one per cycle once back at the base target.
     *
     * @param safeActive the count of safe, non soft-degraded tunnels this cycle
     * @param effectiveTarget the boosted target including the emergency counter
     * @param target the base tunnel count from the pool's configuration
     */
    private void decayEmergencyCounter(int safeActive, int effectiveTarget, int target) {
        if (safeActive >= effectiveTarget || safeActive == 0) {
            // Reset on stability or total collapse: a high counter on an empty
            // pool inflates the target and hoards broken tunnels instead of
            // recovering.
            _consecutiveEmergencies = 0;
        } else if (safeActive >= target && _consecutiveEmergencies > 0) {
            _consecutiveEmergencies--;
        }
    }

      /**
       * <p>Cap concurrent builds to prevent build storms: partial pools may run
       * up to 2x target (capped at 6) so timed-out constructions are replaced
       * without waiting for the slot. Healthy pools stay at target + 1.
       * Collapsed pools (zero safe tunnels) use {@code min(target+2, 8)} so
       * recovery is faster than the old hard cap of
       * {@link #MAX_BUILD_PER_POOL_DIR} while still bounding the
       * buildComplete → ensureSufficientTunnels feedback loop.
       *
       * @param safeActive the count of safe, non soft-degraded tunnels in the pool
       * @param target the base tunnel count from the pool's configuration
       * @param inProgress the builds currently in flight
       * @return true to skip the build cycle
       */
      private boolean shouldSkipDueToInProgress(int safeActive, int target, int inProgress) {
          return shouldSkipDueToInProgress(safeActive, target, inProgress,
                                           getBuildTimeoutRate());
      }

      /**
       * <p>Variant taking the build timeout rate, which the hot path already has.
       * <p>A thin pool's in-flight budget has to account for builds that will
       * never complete. Each failed attempt occupies a slot for the whole
       * timeout — 17 to 33 seconds. So at a 50% timeout rate a budget of six
       * yields roughly three landable tunnels per timeout rather than six, and
       * the pool replaces fewer tunnels per cycle than it loses while it still
       * drains. Measured on a live router at 47% build success with timeouts at
       * 51%: pre-emergency fired 10,620 times across five outbound pools while
       * several sat at zero outbound tunnels.
       * <p>Scaling the budget up as the timeout rate rises gives a failing pool
       * room for enough concurrent attempts to land a replacement inside a
       * single timeout window, which is the only way a pool with a high failure
       * rate can recover at all. It is bounded by
       * {@link #MAX_INPROGRESS_PER_POOL_DIR}, so the spend stays capped.
       *
       * @param safeActive the count of safe, non soft-degraded tunnels in the pool
       * @param target the base tunnel count from the pool's configuration
       * @param inProgress the builds currently in flight
       * @param timeoutRate fraction of builds timing out in [0.0, 1.0]
       * @return true if the in-flight budget is exhausted
       * @since 0.9.71+
       */
      private boolean shouldSkipDueToInProgress(int safeActive, int target, int inProgress,
                                                double timeoutRate) {
          int cap;
          if (safeActive > 0 && safeActive < target) {
              // A thin pool banks a budget for the attempts it expects to lose.
              // Six at a 0% timeout rate rising to the cap at 100%, so a pool
              // that is failing can still field enough attempts to recover.
              double lossFactor = 1.0 + Math.max(0.0, Math.min(1.0, timeoutRate));
              cap = Math.min(Math.max(target * 2, 4), 6);
              cap = (int) Math.min(Math.round(cap * lossFactor),
                                   MAX_INPROGRESS_PER_POOL_DIR);
          } else if (safeActive > 0) {
              cap = Math.max(target + 1, 2);
          } else {
              cap = Math.min(target + 2, 8);
          }
          // The absolute ceiling wins over the per-state heuristic, so a pool
          // that keeps missing its target cannot keep stacking builds.
          if (cap > MAX_INPROGRESS_PER_POOL_DIR) {
              cap = MAX_INPROGRESS_PER_POOL_DIR;
          }
          if (inProgress >= cap) {

            if (_log.shouldDebug()) {
                _log.debug(buildCapRow(toString(), inProgress, cap, target, safeActive));
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Dedup guard: skip the cycle when concurrent events (prune, expire,
     * removal) all trigger within 5s. Builds take 10-40s and duplicate
     * batches waste capacity.  Bypassed on total collapse (safeActive == 0),
     * where emergency builds must proceed immediately.
     *
     * @param inProgress the builds currently in flight
     * @param safeActive the count of safe tunnels, 0 during a total collapse
     * @param now the current time in ms, from the router's clock
     * @return true to skip the build cycle
     */
    private boolean shouldSkipDueToDedup(int inProgress, int safeActive, long now) {
        if (inProgress > 0 && safeActive > 0 && now - _lastDeficitBuildTime < 5000) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping build: last deficit build " +
                          (now - _lastDeficitBuildTime) + "ms ago, inProgress: " + inProgress);
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Proactive replacement: when safeActive is below effectiveTarget and
     * tunnels are expiring within the pre-build window (or the LeaseSet is
     * incomplete), build the deficit now so replacements are ready before
     * the old tunnels die — preventing synchronized expiry cascades.
     * Untested tunnels don't count as deficit unless the pool has zero GOOD
     * tunnels, so waiting for test results doesn't churn the test queue.
     * Failing tunnels count toward the deficit (capped at base target);
     * per-cycle builds are capped at base target and respect pool backoff
     * unless the pool is fully collapsed.
     *
     * @param stats the sweep's counters for this cycle
     * @param target the base tunnel count from the pool's configuration
     * @param effectiveTarget the boosted target including the emergency counter
     * @param now the current time in ms, from the router's clock
     */
    private void buildDeficitReplacements(TunnelStats stats, int target, int effectiveTarget, long now) {
        if (!isDeficitBuildNeeded(stats, effectiveTarget)) {
            return;
        }
        int currentInProgress = getInProgressCount();
        // Rate-limit deficit builds: 30s normally; 10s while the LeaseSet is
        // incomplete or the pool is soft-degraded-dominated; 5s only when
        // safeActive is truly empty (or <=1 with nothing in flight).  A pool
        // of soft-degraded tunnels still occupies safe slots — treating it as
        // collapsed (healthy-safe==0) rebuilt the full target every 5s and
        // thrashed against RemoveSlow/send-fail removals.
        int healthySafe = countHealthySafe(stats);
        boolean softDominated = healthySafe == 0 && stats.safeActive > 0;
        if (isDeficitThrottled(now, _lastDeficitBuildTime, healthySafe, stats.safeActive,
                               currentInProgress, _hasIncompleteLeaseSet || softDominated)) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping the deficit build, rate limited * Last build: " +
                           DataHelper.formatDuration(now - _lastDeficitBuildTime) +
                           "\n* In progress: " + currentInProgress + " * Safe: " + stats.safeActive +
                           " * Healthy: " + healthySafe);
            }
            return;
        }
        int deficit = computeDeficit(stats, target, effectiveTarget, currentInProgress);
        // Do not start a build the pool cannot keep. The deficit and the add path
        // count tunnels differently: the deficit excludes anything inside the
        // pre-build window, so a pool full of ageing-but-usable tunnels reads as
        // empty, while addTunnel() counts those same tunnels against
        // maxPoolCapacity() and refuses the addition as "Pool at capacity, all
        // tunnels GOOD". Left alone, the pool spends its whole build allowance on
        // tunnels it throws away at the door and starves the builds it needs. The
        // cap also moves (the replacement buffer and the difficulty spare both
        // change it), so a pool can sit above the cap it has now and keep asking.
        int maxUsable = getMaxUsableTunnels();
        int usable = countUsableTunnels();
        int room = capacityRoom(usable, maxUsable, currentInProgress, stats.nearExpiry);
        int replaceable = replaceableTunnels(stats.failedCount, stats.failingCount,
                                             isServerPool());
        int allowed = buildsAllowedAtCap(room, replaceable, currentInProgress, deficit);
        if (allowed == 0) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping the deficit build, pool at capacity" +
                           "\n* Usable: " + usable + " * Cap: " + maxUsable +
                           " * Replaceable: " + replaceable);
            }
            return;
        }
        deficit = allowed;
        if (deficit > 0) {
            // Cap per-cycle builds at base target — scale up gradually
            int needed = Math.min(deficit, target);
            // Respect pool backoff, unless the pool is collapsed or nearly so
            // (≤ 1 safe tunnel) — recovery must proceed before the last
            // tunnel dies and leaves the pool empty.
            boolean collapsed = stats.safeActive <= 1;
            if (shouldSkipDueToBackoff(needed, collapsed)) {
                return;
            }
            if (_log.shouldInfo()) {
                _log.infoThrottled("pool-proactive-" + toString(),
                                   proactiveRow(toString(), needed,
                                                _consecutiveEmergencies, stats.safeActive,
                                                countHealthySafe(stats), stats.nearExpiry,
                                                stats.failingCount, deficit, currentInProgress));
            }
            _lastDeficitBuildTime = now;
            // Collapsed pools (zero safe, tunnels expiring) are effectively
            // in emergency — bypass the per-peer in-flight guard so recovery
            // builds always go out.
            buildReplacementTunnels(needed, collapsed);
        }
    }

    /**
     * <p>Whether a deficit-build batch must wait.  Pure decision helper so
     * throttle policy is unit-testable without a router context.
     * <p>Policy: {@link #DEFICIT_THROTTLE_MS} (30s) when the pool still has
     * healthy usable tunnels. {@link #DEFICIT_DEGRADED_MS} (10s) while the
     * published LeaseSet is incomplete, or the pool is soft-degraded-
     * dominated (safeActive &gt; 0 but healthySafe == 0); {@link #DEFICIT_COLLAPSE_COOLDOWN_MS}
     * (5s) only when safeActive is truly empty, or &lt;= 1 with nothing in
     * flight — so recovery stays prompt but repeated fast failures cannot
     * hammer selectSingleHop.  An empty pool uses the short cooldown even
     * with builds in flight: hung builds (17-30s timeouts) must not pin an
     * empty pool on the 30s healthy gate.  Concurrent builds stay capped by
     * shouldSkipDueToInProgress().  A zero {@code lastBuild} (never built)
     * is never throttled.
     *
     * @param now current router time (ms)
     * @param lastBuild last deficit-build timestamp (ms), 0 if never
     * @param healthySafe healthy (non soft-degraded) safe tunnel count
     * @param safeActive all safe tunnels including soft-degraded
     * @param inProgress builds currently in flight
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * or is soft-degraded-dominated
     * @return true if the deficit build should be skipped this cycle
     * @since 0.9.71+
     */
    static boolean isDeficitThrottled(long now, long lastBuild, int healthySafe, int safeActive,
                                      int inProgress, boolean incompleteLeaseSet) {
        if (lastBuild <= 0)
            return false;
        // Collapse only when safeActive is empty (or <=1 with nothing in flight).
        // A soft-degraded-dominated pool still occupies safe slots — treating
        // healthySafe==0 as collapse rebuilt the full target every 5s.
        boolean collapsed = safeActive == 0 || (safeActive <= 1 && inProgress == 0);
        boolean softDominated = healthySafe == 0 && safeActive > 1;
        long cooldown;
        if (collapsed)
            cooldown = DEFICIT_COLLAPSE_COOLDOWN_MS;
        else if (incompleteLeaseSet || softDominated)
            cooldown = DEFICIT_DEGRADED_MS;
        else
            cooldown = DEFICIT_THROTTLE_MS;
        return now - lastBuild < cooldown;
    }

    /**
     * <p>Compatibility overload: callers that only have a single usable count
     * (no soft-degraded split) treat it as both healthy and safe.
     * @param now current router time (ms)
     * @param lastBuild last deficit-build timestamp (ms), 0 if never
     * @param safeActive all safe tunnels including soft-degraded
     * @param inProgress builds currently in flight
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * @return true if the deficit build should be skipped this cycle
     * @since 0.9.71+
     */
    static boolean isDeficitThrottled(long now, long lastBuild, int safeActive,
                                      int inProgress, boolean incompleteLeaseSet) {
        return isDeficitThrottled(now, lastBuild, safeActive, safeActive,
                                  inProgress, incompleteLeaseSet);
    }

    /**
     * <p>Whether ensureSufficientTunnels() must wait for this pool.  Pure
     * decision helper for unit tests.
     * <p>Policy: {@link #ENSURE_THROTTLE_MS} (15s) normally;
     * {@link #ENSURE_DEGRADED_MS} (5s) while the published LeaseSet is
     * incomplete (thin reachability), or when some usable tunnels are
     * soft-degraded but the pool still has healthy capacity;
     * {@link #ENSURE_COLLAPSED_MIN_MS} (2s) floor when the pool is collapsed
     * (usable tunnels &lt;= 1) <b>or</b> healthy (non soft-degraded)
     * tunnels &lt;= 1 — a pool of soft-degraded tunnels looks full to
     * getUsableTunnelCount() while failing every data-phase send, so the
     * long gate would starve replacements during a half-open outage.
     * <p>Compatibility overload: callers that only have a single usable count
     * treat it as both usable and healthy. See
     * {@link #isEnsureThrottled(long, long, int, int, boolean)} for the full
     * policy.
     *
     * @param now current router time (ms)
     * @param lastEnsure last ensure timestamp (ms), 0 if never
     * @param usableTunnelCount current usable tunnel count (includes soft-degraded)
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * @return true if ensureSufficientTunnels() should return early
     * @since 0.9.71+
     */
    static boolean isEnsureThrottled(long now, long lastEnsure, int usableTunnelCount,
                                     boolean incompleteLeaseSet) {
        return isEnsureThrottled(now, lastEnsure, usableTunnelCount, usableTunnelCount,
                                 incompleteLeaseSet);
    }

    /**
     * <p>Whether ensureSufficientTunnels() must wait for this pool, using
     * separate usable and healthy counts.  Pure decision helper.
     *
     * @param now current router time (ms)
     * @param lastEnsure last ensure timestamp (ms), 0 if never
     * @param usableTunnelCount current usable tunnel count (includes soft-degraded)
     * @param healthyCount usable tunnels below {@link #SOFT_DEGRADED_FOR_ENSURE}
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * @return true if ensureSufficientTunnels() should return early
     * @since 0.9.71+
     */
    static boolean isEnsureThrottled(long now, long lastEnsure, int usableTunnelCount,
                                     int healthyCount, boolean incompleteLeaseSet) {
        return isEnsureThrottled(now, lastEnsure, usableTunnelCount, healthyCount,
                                 incompleteLeaseSet, 0);
    }

    /**
     * <p>Whether ensureSufficientTunnels() must wait for this pool, using
     * separate usable and healthy counts and a removal-time signal.  Pure
     * decision helper.
     * <p>Policy: {@link #ENSURE_THROTTLE_MS} (15s) normally;
     * {@link #ENSURE_DEGRADED_MS} (5s) while the published LeaseSet is
     * incomplete (thin reachability), or when some usable tunnels are
     * soft-degraded but the pool still has healthy capacity;
     * {@link #ENSURE_COLLAPSED_MIN_MS} (2s) floor when the pool is collapsed
     * (usable tunnels &lt;= 1), healthy (non soft-degraded) tunnels &lt;= 1,
     * <b>or</b> a tunnel was removed since the last ensure run — a removal
     * is a liveness signal that must not wait behind the healthy gate.
     *
     * @param now current router time (ms)
     * @param lastEnsure last ensure timestamp (ms), 0 if never
     * @param usableTunnelCount current usable tunnel count (includes soft-degraded)
     * @param healthyCount usable tunnels below {@link #SOFT_DEGRADED_FOR_ENSURE}
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * @param lastRemoval last tunnel-removal timestamp (ms), 0 if never
     * @return true if ensureSufficientTunnels() should return early
     * @since 0.9.71+
     */
    static boolean isEnsureThrottled(long now, long lastEnsure, int usableTunnelCount,
                                     int healthyCount, boolean incompleteLeaseSet,
                                     long lastRemoval) {
        // Unknown in-progress count (legacy overload): no bypass.
        return isEnsureThrottled(now, lastEnsure, usableTunnelCount, healthyCount,
                                 incompleteLeaseSet, lastRemoval, -1);
    }

    /**
     * <p>Whether ensureSufficientTunnels() must wait for this pool, using
     * separate usable and healthy counts, a removal-time signal, and the
     * number of builds in flight.  Pure decision helper.
     * <p>Policy: {@link #ENSURE_THROTTLE_MS} (15s) normally;
     * {@link #ENSURE_DEGRADED_MS} (5s) while the published LeaseSet is
     * incomplete (thin reachability), or when some usable tunnels are
     * soft-degraded but the pool still has healthy capacity;
     * {@link #ENSURE_COLLAPSED_MIN_MS} (2s) floor when the pool is collapsed
     * (usable tunnels &lt;= 1), healthy (non soft-degraded) tunnels &lt;= 1,
     * <b>or</b> a tunnel was removed since the last ensure run — a removal
     * is a liveness signal that must not wait behind the healthy gate.
     * A fully empty pool with no builds in flight bypasses the gate
     * entirely: there is nothing to rate-limit (the deficit and emergency
     * throttles still pace the builds themselves), and waiting even 2s on
     * the way to an empty pool extends the outage for no benefit.
     *
     * @param now current router time (ms)
     * @param lastEnsure last ensure timestamp (ms), 0 if never
     * @param usableTunnelCount current usable tunnel count (includes soft-degraded)
     * @param healthyCount usable tunnels below {@link #SOFT_DEGRADED_FOR_ENSURE}
     * @param incompleteLeaseSet true when the pool cannot publish a full LeaseSet
     * @param lastRemoval last tunnel-removal timestamp (ms), 0 if never
     * @param inProgress builds currently in flight, or -1 when unknown
     * @return true if ensureSufficientTunnels() should return early
     * @since 0.9.71+
     */
    static boolean isEnsureThrottled(long now, long lastEnsure, int usableTunnelCount,
                                     int healthyCount, boolean incompleteLeaseSet,
                                     long lastRemoval, int inProgress) {
        if (lastEnsure <= 0)
            return false;
        if (usableTunnelCount == 0 && inProgress == 0)
            return false;
        long min;
        if (usableTunnelCount <= 1 || healthyCount <= 1 || lastRemoval > lastEnsure)
            min = ENSURE_COLLAPSED_MIN_MS;
        else if (incompleteLeaseSet || healthyCount < usableTunnelCount)
            min = ENSURE_DEGRADED_MS;
        else
            min = ENSURE_THROTTLE_MS;
        return now - lastEnsure < min;
    }

    /**
     * <p>Whether the pre-emergency burst must wait, given what the general gate
     * decided.  Pure decision helper.
     * <p>The gate waves itself through for a pool that is empty with nothing in
     * flight, and that bypass is wrong for the burst: one burst already covers
     * the shortfall, so a second burst a millisecond later doubles the builds
     * in flight against the same deficit. The collapsed floor therefore applies
     * to this path on its own, and a pool that has never run a pass waits for
     * nothing.
     *
     * @param now current router time (ms)
     * @param lastEnsure last burst or ensure timestamp (ms), 0 if never
     * @param throttled true when {@link #isEnsureThrottled} already said wait
     * @return true when the burst must not dispatch this pass
     * @since 0.9.72+
     */
    static boolean burstMustWait(long now, long lastEnsure, boolean throttled) {
        return throttled || (lastEnsure > 0 && now - lastEnsure < ENSURE_COLLAPSED_MIN_MS);
    }

    /**
     * <p>Whether a deficit build is warranted: some tunnels expiring soon,
     * none safe, soft-degraded presence below healthy capacity, or an
     * incomplete LeaseSet that needs more GOOD tunnels — but not when the
     * incomplete-LeaseSet trigger is already satisfied by the current
     * healthy good+untested count.  Soft-degraded presence also warrants
     * a deficit build even when safeActive looks full: those tunnels pass
     * tests yet fail data-phase sends, so replacements must stage before
     * the soft removal bar rotates them out.
     *
     * @param stats sweep counters for this ensure pass
     * @param effectiveTarget base target plus emergency/failure boost
     * @return true when a deficit replacement batch should be considered
     */
    private boolean isDeficitBuildNeeded(TunnelStats stats, int effectiveTarget) {
        // Incomplete-LS trigger is satisfied only by healthy capacity — a pool
        // of soft-degraded tunnels cannot publish a usable LeaseSet.
        boolean incompleteLSTrigger = _hasIncompleteLeaseSet &&
            (countHealthySafe(stats) + stats.untestedCount >= effectiveTarget);
        // Soft-degraded presence warrants a deficit build even when safeActive
        // looks full: those tunnels pass tests yet fail data-phase sends, so
        // replacements must stage before the soft removal bar rotates them out.
        boolean softDegradedTrigger = stats.softDegraded > 0 &&
            countHealthySafe(stats) < effectiveTarget;
        return (stats.safeActive < effectiveTarget || softDegradedTrigger) &&
            (stats.nearExpiry > 0 || stats.safeActive == 0 || softDegradedTrigger
             || _hasIncompleteLeaseSet) &&
            !incompleteLSTrigger;
    }

    /**
     * <p>Compute the build deficit.  Failing tunnels will likely die soon —
     * count them as deficit so replacements build before the pool drains.
     * Zero healthy-safe tunnels: soft-degraded tunnels still occupy safe
     * slots, so only the shortfall to effectiveTarget is built (not a full
     * empty-pool rebuild that overfills then thrash-trims).  When safeActive
     * is also empty, in-progress builds haven't produced usable tunnels yet
     * (~40s build+test) and expiring ones die first, so only build the gap —
     * bounded via Math.max so timeouts can't create a build → timeout →
     * build storm, and untested tunnels count against the deficit so builds
     * don't pile up faster than the test queue can process them.
     *
     * @param stats sweep counters for this ensure pass
     * @param target base effective tunnel count
     * @param effectiveTarget target plus emergency/failure boost
     * @param currentInProgress builds currently in flight
     * @return number of replacement tunnels to request this cycle
     * @since 0.9.71+
     */
    private int computeDeficit(TunnelStats stats, int target, int effectiveTarget, int currentInProgress) {
        return computeDeficit(countHealthySafe(stats), stats.safeActive, stats.softDegraded,
                              stats.failingCount, stats.untestedCount,
                              target, effectiveTarget, currentInProgress);
    }

    /**
     * <p>Pure deficit calculation so unit tests can pin the soft-degraded
     * occupancy rules without a router context.
     *
     * @param healthySafe non soft-degraded safe tunnels
     * @param safeActive all safe tunnels (includes soft-degraded)
     * @param softDegraded safe tunnels at or above {@link #SOFT_DEGRADED_FOR_ENSURE}
     * @param failingCount hard-failing tunnels (not in safeActive)
     * @param untestedCount untested tunnels counted against the deficit
     * @param target base effective tunnel count
     * @param effectiveTarget target plus emergency/failure boost
     * @param currentInProgress builds currently in flight
     * @return non-negative replacement count for this cycle
     * @since 0.9.71+
     */
    static int computeDeficit(int healthySafe, int safeActive, int softDegraded,
                              int failingCount, int untestedCount,
                              int target, int effectiveTarget, int currentInProgress) {
        // failingBoost covers hard-failing tunnels (not in safeActive) that
        // will die soon and need replacement slots.  Only applies when there
        // is still some healthy capacity to scale from; an empty pool builds
        // the full gap without double-counting failing slots.
        int failingBoost = healthySafe == 0 ? 0 : Math.min(failingCount, target);
        if (healthySafe == 0) {
            if (safeActive > 0) {
                // Soft-degraded occupy safe slots: stage only the shortfall,
                // never a full empty-pool rebuild on top of a full pool.
                int shortfall = effectiveTarget - safeActive - currentInProgress - untestedCount;
                if (shortfall > 0) {return shortfall;}
                // Threshold crossing: the pool is full by the shortfall math
                // but every safe tunnel is soft-degraded and nothing else is
                // pending (no build in flight, no untested waiting on the test
                // queue), so recovery would otherwise idle until the soft
                // removal bar rotates the whole pool out.  Stage exactly one;
                // the next cycle sees currentInProgress > 0, and the
                // target + 2 capacity guard keeps it from being wasted when
                // the pool already sits at addTunnel's cap.
                if (softDegraded > 0 && currentInProgress == 0 &&
                    untestedCount == 0 && safeActive <= effectiveTarget &&
                    safeActive < target + 2) {
                    return 1;
                }
                return 0;
            }
            return Math.max(0, effectiveTarget - currentInProgress - untestedCount) + failingBoost;
        }
        return effectiveTarget - healthySafe - currentInProgress - untestedCount + failingBoost;
    }

    /**
     * <p>Skip proactive builds while the pool's build executor is in backoff,
     * unless the pool is truly collapsed and recovery must proceed.
     *
     * @param needed how many tunnels the deficit calculation wants this cycle
     * @param collapsed true when the pool has no usable tunnels at all
     * @return true to skip the proactive builds while the executor is in backoff
     */
    private boolean shouldSkipDueToBackoff(int needed, boolean collapsed) {
        if (_manager.getExecutor().isPoolInBackoff(this) && !collapsed) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping " + needed +
                          " proactive builds, pool in backoff");
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Raise the peer-selection activity window to its ceiling because a pool
     * has no usable tunnels, and publish the new value.
     * <p>Deliberately not a reset: the multiplier only ever increases here, so
     * a transient collapse does not immediately withdraw the widened window
     * from pools that are still starved. Recovery is the Tuner's job, and its
     * decay is now asymmetric (three consecutive healthy cycles) precisely so
     * that a single recovered reading does not snap the window back.
     *
     * @param ctx supplies the peer profile organizer and the Tuner's peer
     *            supply count
     * @since 0.9.71+
     */
    private void relaxWindowForStarvation(RouterContext ctx) {
        int before = TunnelPeerSelector.getWindowMultiplier();
        // An empty pool is a symptom, not a cause. Admitting older peers only
        // helps when we are genuinely short of the peers selection would
        // otherwise use; with plenty of fast peers in hand it is pure quality
        // loss. So the bypass defers to the same peer-supply gate the Tuner
        // uses, and reports when it declines to widen.
        int allowed = TunnelPeerSelector.windowMultiplierFor(ctx);
        if (allowed <= before) {
            TunnelPeerSelector.publishWindowMultiplier(ctx);
            // Trended as well as logged. The one-shot warning answers the question
            // once; a rate stat whose value is the fast-peer count at decline time
            // answers it over a window, which is what decides whether the gate is
            // reading a real supply or a profile that selection cannot use.
            int fastPeers = ctx.profileOrganizer().countFastPeers();
            _context.statManager().addRateData(STAT_STARVATION_DECLINED, fastPeers);
            if (_log.shouldWarn()) {
                // One line, throttled. The threshold is a configured constant,
                // the same on every entry, so it is not a fact about this event;
                // the fast-peer count is. Throttle is a backstop - the suppressor
                // collapses only past 1000 events a minute, so this family
                // (573 in half an hour) passes through today.
                _log.warnThrottled("pool-starvation-declined",
                                   toString() + " -> Pool empty with " + fastPeers +
                                   " fast peers available\n* Not widening the peer activity window");
            }
            return;
        }
        if (before >= TunnelPeerSelector.getMaxWindowMultiplier()) {
            // Already at the ceiling; still publish so a fresh console shows it.
            TunnelPeerSelector.publishWindowMultiplier(ctx);
            return;
        }
        TunnelPeerSelector.setWindowMultiplier(allowed);
        TunnelPeerSelector.publishWindowMultiplier(ctx);
        if (_log.shouldWarn()) {
            _log.warn(toString() + " -> Zero usable tunnels" +
                      "\n* Widening the peer activity window" +
                      " * Multiplier: " + TunnelPeerSelector.getWindowMultiplier() +
                      " * Previous: " + before);
        }
    }

    /**
     * <p>EMERGENCY rebuild: fires only when zero usable tunnels remain (no
     * safe, none expiring, none untested). Never blocked by pool backoff,
     * spaced by a cooldown to prevent death spirals, boosted per collapse,
     * and gated against the paired pool so one direction can't hoard builds
     * (unless both are empty, or neither would recover).
     *
     * @param stats the sweep's counters for this cycle
     * @param target the base tunnel count from the pool's configuration
     */
    private void handleEmergencyIfNeeded(TunnelStats stats, int target) {
        if (!isEmergencySituation(stats)) {
            return;
        }
        // Starvation bypass: a pool with zero usable tunnels is the exact
        // condition the peer-selection activity window exists to relieve, and
        // waiting for a Tuner cycle to widen it can take minutes. Widen it now,
        // and publish the value so the effect is visible on /stats.
        //
        // This is a floor, not a ceiling: the multiplier is monotonic, so a
        // pool that recovers and stays healthy leaves it for the Tuner's
        // asymmetric decay to walk back down.
        relaxWindowForStarvation(_context);
        // EMERGENCY cooldown: prevent death spirals by spacing out
        // emergency builds.  Without this, EMERGENCY fires every 15s,
        // queues builds that timeout, triggering more EMERGENCYs.
        if (isEmergencyCooldownActive()) {
            return;
        }
        // Dynamic scaling: boost target on repeated collapses.
        int effectiveTarget = computeEmergencyBoost(target);
        int needed = Math.max(target, 2);
        // IB/OB balance: don't emergency-build if this direction already
        // has MORE usable tunnels than its paired direction.
        if (shouldSkipDueToPairedPool(stats)) {
            return;
        }
        if (_log.shouldWarn()) {
            // One flat segment per value - what this pass forces, what the pool is
            // configured for, what the boost raised that to, and how many collapses
            // in a row this is. No shout-case: the arrow carries the urgency.
            _log.warnThrottled("pool-emergency",
                               toString() + " -> Zero usable tunnels" +
                               "\n* Forcing " + needed + " replacement builds" +
                               " * Target: " + target + " * Boosted target: " + effectiveTarget +
                               "\n* Collapse streak: " + _consecutiveEmergencies);
        }
        buildReplacementTunnels(needed, true);
    }

    /**
     * <p>Whether the pool is in the emergency condition: zero safe, expiring
     * and untested tunnels, no still-valid (soft-degraded / FAILING) tunnels
     * left to ride out, and not a ping pool.  Soft-degraded tunnels remain
     * valid for {@link #getValidTunnelCount} — treating a soft-degraded
     * pool as fully dead forced a collapse rebuild every cycle while the
     * tunnels were still routing (or about to rotate out).
     *
     * @param stats sweep counters for this ensure pass
     * @return true when an emergency rebuild is warranted
     * @since 0.9.71+
     */
    private boolean isEmergencySituation(TunnelStats stats) {
        boolean isPing = _settings.getDestinationNickname() != null &&
                         _settings.getDestinationNickname().startsWith("Ping");
        if (isPing) {return false;}
        if (stats.safeActive > 0 || stats.nearExpiry > 0 || stats.untestedCount > 0) {return false;}
        return !hasValidTunnelsBlockingEmergency(getValidTunnelCount());
    }

    /**
     * <p>Emergency collapse is deferred while valid tunnels remain (soft-degraded
     * or FAILING-but-not-FAILED).  Pure helper for unit tests.
     *
     * @param validCount {@link #getValidTunnelCount} at decision time
     * @return true when valid tunnels are present, so do not fire EMERGENCY
     * @since 0.9.71+
     */
    static boolean hasValidTunnelsBlockingEmergency(int validCount) {
        return validCount > 0;
    }

    /**
     * <p>Snapshot of pool build state taken under a consistent lock order
     * (_tunnelsLock, then the _inProgress monitor).  No other path nests the
     * two locks, so taking them in this order cannot deadlock.
     *
     * @return long[] {usableTunnelCount, inProgressCount} as of the snapshot
     * @since 0.9.71+
     */
    private long[] snapshotPoolState() {
        long now = _context.clock().now();
        long[] state = new long[2];
        _tunnelsLock.lock();
        try {
            for (TunnelInfo t : _tunnels) {
                if (t.getExpiration() <= now) continue;
                if (t.getTunnelFailed() ||
                    t.getTestStatus() == TunnelTestStatus.FAILING) continue;
                state[0]++;
            }
            synchronized (_inProgress) {
                state[1] = _inProgress.size();
            }
        } finally {_tunnelsLock.unlock();}
        return state;
    }

    /**
     * <p>Whether the emergency-cooldown window has elapsed.  Uses a shorter
     * cooldown during total collapse: when a pool has zero usable tunnels and
     * nothing being built, the standard cooldown lefts it stranded (the first
     * EMERGENCY build takes ~20s to timeout, so with the standard 30s cooldown
     * the next attempt is 50s later, during which all connections fail).
     *
     * @param elapsedMs time since the last emergency build started, in ms
     * @param usableCount usable tunnel count at snapshot time
     * @param inProgressCount in-progress build count at snapshot time
     * @return true if the cooldown has NOT yet elapsed, so the next emergency
     *         build must wait
     * @since 0.9.71+
     */
    static boolean isEmergencyCooldownActive(long elapsedMs, long usableCount, long inProgressCount) {
        long cooldown = (usableCount == 0 && inProgressCount == 0) ?
            EMERGENCY_COLLAPSE_COOLDOWN_MS : EMERGENCY_COOLDOWN_MS;
        return elapsedMs < cooldown;
    }

    /**
     * <p>Whether an emergency build ran within the cooldown window.  When the
     * cooldown has elapsed, records the new emergency build time.
     *
     * @return true if an emergency build ran recently enough that this one must
     *         wait; false also stamps the new emergency build time
     */
    private boolean isEmergencyCooldownActive() {
        long nowMs = _context.clock().now();
        long elapsed = nowMs - _lastEmergencyBuildTime;
        // Snapshot both counts under one lock order so a mid-transition build
        // complete can't flip the decision between the two reads.
        long[] state = snapshotPoolState();
        if (isEmergencyCooldownActive(elapsed, state[0], state[1])) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping EMERGENCY: Cooldown (" +
                          elapsed + "ms)");
            }
            return true;
        }
        _lastEmergencyBuildTime = nowMs;
        return false;
    }

    /**
     * <p>Boost the build target on repeated collapses, capped at
     * MAX_EMERGENCY_BOOST.  Mutates _consecutiveEmergencies.
     *
     * @param target the base tunnel count from the pool's configuration
     * @return the boosted effective target, at most target + MAX_EMERGENCY_BOOST
     */
    private int computeEmergencyBoost(int target) {
        _consecutiveEmergencies = Math.min(_consecutiveEmergencies + 1,
                                           MAX_EMERGENCY_BOOST);
        return Math.min(target + _consecutiveEmergencies,
                        target + MAX_EMERGENCY_BOOST);
    }

    /**
     * <p>IB/OB balance: don't emergency-build if this direction already has
     * MORE usable tunnels than its paired direction.  When both pools are
     * at zero usable, both must build — skipping both would deadlock
     * recovery.  Uses getUsableTunnelCount() (not size()) so zombie tunnels
     * with hundreds of failures don't block recovery.
     *
     * @param stats the sweep's counters for this cycle
     * @return true to skip the emergency build because the paired direction is
     *         worse off
     */
    private boolean shouldSkipDueToPairedPool(TunnelStats stats) {
        TunnelPool paired = _pairedPool;
        if (paired != null) {
            int pairedUsable = paired.getUsableTunnelCount();
            int thisUsable = stats.safeActive + stats.nearExpiry;
            if (thisUsable > pairedUsable) {
                if (_log.shouldInfo()) {
                    _log.info(toString() + " -> Skipping EMERGENCY, letting the paired pool catch up" +
                              "\n* Usable here: " + thisUsable +
                              " * Usable in pair: " + pairedUsable);
                }
                return true;
            }
        }
        return false;
    }
    /**
     * <p>Ensure the pool has at least target valid tunnels, building replacements
     * proactively when the count drops below target. This prevents the pool
     * from silently draining to zero, avoiding tunnel collapse cascades.
     */
    void ensureSufficientTunnels() {
          // Pre-emergency: if pool is below 50% of target, start builds immediately
          int target = getEffectiveTarget();
          int healthy = getHealthyTunnelCount();
          if (target > 0 && healthy >= 0 && healthy < target * PRE_EMERGENCY_FRACTION) {
              // Warn on the thin state itself (deduplicated by count) before the
              // gates: a burst that the throttle or the in-progress cap withholds
              // is still a thin pool, and the old fast-path warned in exactly that
              // case.
              int lastWarned = _lastThinPoolWarned;
              if (ThinPoolLogState.shouldLog(lastWarned, healthy) &&
                  _log.shouldInfo()) {
                  _lastThinPoolWarned = healthy;
                  _log.info(ThinPoolLogState.formatThinPool(thinPoolSubject(), healthy, target));
              }
              // Pace the burst with the same collapsed-pool floor the deferred path
              // uses below. This branch used to run on every event that reached it,
              // so a batch of builds expiring together dispatched one burst per
              // timeout for a pool whose health had not changed between them - five
              // bursts inside 25ms was observed against a pool sitting at 1/8. The
              // floor applies to this path even where the gate waves through an
              // empty pool: the first burst already covers that shortfall.
              long nowPre = _context.clock().now();
              long lastPre = _lastEnsureTime.get();
              if (burstMustWait(nowPre, lastPre,
                                isEnsureThrottled(nowPre, lastPre, getUsableTunnelCount(),
                                                  healthy, _hasIncompleteLeaseSet,
                                                  _lastRemovalTime, getInProgressCount()))) {
                  if (_log.shouldDebug()) {
                       _log.debug(toString() + " -> Skipping the fast-path builds, throttled" +
                                  " * Last pass: " +
                                  DataHelper.formatDuration(nowPre - lastPre) + " ago");
                  }
                  return;
              }
              // This path bypasses the throttle, but it must not bypass the
              // in-progress caps: a burst started on every cycle with no ceiling
              // is what drove a pool to 99 concurrent builds.
              if (shouldSkipDueToInProgress(healthy, target, getInProgressCount())) {return;}
              // Claim the pass before dispatching. Several JobQueue threads reach
              // this branch over one shortfall, and a stamp written after the
              // dispatch loop let every one of them read the same old timestamp
              // and start its own burst - six bursts inside 46ms for one pool
              // sitting at 2 of 8. A pass that comes to nothing still costs the
              // floor, which is the cheaper error. The burst timestamp is also
              // what tells the executor these builds are governed by this pool's
              // own cap, not by the global bandwidth-derived budget.
              if (!_lastEnsureTime.compareAndSet(lastPre, nowPre)) {
                  if (_log.shouldDebug()) {
                      _log.debug(toString() + " -> Skipping the fast-path builds, claimed by another pass");
                  }
                  return;
              }
              _preEmergencyBurstAt = nowPre;
              if (healthy == 0) {_everHadHealthyTunnel = true;}
              // A pool's very first fill always reports 0 healthy, so warning on
              // it flagged the normal birth of every short-lived pool (I2PSnark
              // creates a fresh lookup pool per operation, and 99% of those
              // reached a full pool in under 400ms). Once a pool has actually
              // held a healthy tunnel, a drop to 0 is genuine degradation and
              // stays at WARN.
              boolean initialFill = healthy == 0 && !_everHadHealthyTunnel;
              if (initialFill) {
                  if (_log.shouldDebug())
                       // An initial fill has 0 healthy tunnels by definition, so
                       // there is nothing here worth measuring.
                       _log.debug(toString() + " -> No healthy tunnel yet, starting " +
                                  PRE_EMERGENCY_BURST + " builds");
              } else if (_log.shouldInfo()) {
                  _log.info(thinPoolSubject() + " -> Below half the target, starting " +
                            PRE_EMERGENCY_BURST + " builds * Healthy tunnels: " + healthy +
                            " / " + target);
              }
              int budget = Math.max(0, MAX_INPROGRESS_PER_POOL_DIR - getInProgressCount());
              int burst = Math.min(PRE_EMERGENCY_BURST, budget);
              // Same seeding as the deficit batch: a burst of builds that all pick
              // the same busy hop spends the pool's whole in-progress budget on
              // builds the dispatch guard then throws away.
              Set<Hash> busyHops = busyFirstHops();
              for (int i = 0; i < burst; i++) {
                  PooledTunnelCreatorConfig cfg = configureNewTunnel(false, busyHops, i, burst);
                  if (cfg != null) {
                      Hash hop = BuildRequestor.getBuildRequestPeer(cfg);
                      if (hop != null) {busyHops.add(hop);}
                      _manager.getExecutor().buildTunnel(cfg);
                  }
              }
              return;
          }

        // The old sub-50% fast-path sat below this branch, but with the threshold
        // at PRE_EMERGENCY_FRACTION = 0.5 its condition (isMateriallyShort) is
        // identical, so the pre-emergency branch above already owns that band and
        // returns in every case. The thin-pool warning it carried moved into the
        // branch. Below half, the burst path decides; above it, the throttled
        // ensure below runs.
        long nowEnsure = _context.clock().now();
        long lastEnsure = _lastEnsureTime.get();
        // Per-pool throttle: long gate when healthy, short floor when
        // collapsed (usable <= 1), soft-degraded-dominated (healthy <= 1),
        // or the LeaseSet is incomplete so recovery is prompt without
        // hammering prune+sweep on every buildComplete during fast-fail
        // loops.  An empty pool with nothing in flight bypasses the gate
        // entirely — pacing of the builds themselves is handled by the
        // deficit/emergency throttles.
        if (isEnsureThrottled(nowEnsure, lastEnsure, getUsableTunnelCount(),
                              getHealthyTunnelCount(), _hasIncompleteLeaseSet,
                              _lastRemovalTime, getInProgressCount())) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping the pool top-up, throttled" +
                          " * Last pass: " +
                          DataHelper.formatDuration(nowEnsure - lastEnsure) + " ago");
            }
            return;
        }
        ensureSufficientTunnelsNow(nowEnsure);
    }

    /**
     * <p>Run the ensure body without the throttle gate.  Callers that have a
     * liveness signal (data-phase failure, fresh build) bypass the gate so
     * replacements are not delayed behind a healthy-pool interval while
     * soft-degraded tunnels still inflate getUsableTunnelCount().
     *
     * @param nowEnsure router time to stamp as the last ensure run
     * @since 0.9.71+
     */
    private void ensureSufficientTunnelsNow(long nowEnsure) {
        if (!_alive || !_ensuringTunnels.compareAndSet(false, true)) {return;}
        try {
            _lastEnsureTime.set(nowEnsure);
            // Clear out dead tunnels before counting, so FAILING/FAILED tunnels
            // and long-zombie tunnels don't inflate the count and block replacement builds.
            pruneNonGoodTunnels();
            dropLostSessionTunnels();
            int target = getEffectiveTarget();
            long now = _context.clock().now();
            // A lease nobody can arrive through is a reachability lie, and the
            // pool has already started its replacement - say so before the
            // tunnel's own expiry gets there first.
            republishForDeadLeases(now);
            // Build replacements before the existing tunnels expire, so fresh
            // builds (10-40s) complete well before the old tunnels die and the
            // pool never holds a LeaseSet whose leases are about to expire.
            // Scale the window up when this pool's builds are timing out —
            // each failed attempt burns a full timeout (17-30s), so a
            // struggling pool must start its replacements earlier to land a
            // build in time (3min base, up to 6min at a 100% timeout rate).
            long preBuildWindow = computePreBuildWindowMs(getBuildTimeoutRate());
            if (needsLeaseAwarePreBuild(isServerPool(), _lastPublishedEarliestLeaseEnd, now,
                                        LEASE_MIN_REMAINING_MS, preBuildWindow)) {
                preBuildWindow = widenForLeaseFloorMs(preBuildWindow, LEASE_MIN_REMAINING_MS,
                                                      getTunnelLifetime(_context));
                if (_log.shouldDebug()) {
                    _log.debug(toString() + " -> Widening the build window" +
                               " * LeaseSet lives: " +
                               DataHelper.formatDuration(_lastPublishedEarliestLeaseEnd - now) +
                               " * Window: " + DataHelper.formatDuration(preBuildWindow));
                }
            }
            long preBuildThreshold = now + preBuildWindow;

            TunnelStats stats = sweepExpiredAndCountTunnels(now, preBuildThreshold);
            // Sized after the sweep on purpose: the reserve is scaled by what this
            // pass found - tunnels with no session to their local hop, tunnels
            // failing data-phase sends - not by a counter left over from the last one.
            int effectiveTarget = computeEffectiveTarget(target, stats);
            logStressSpare(stats, now);
            logCleanupSummary(stats);
            // Queue last-chance tests and stranded-UNTESTED re-offers outside
            // the pool lock; both feed the batched first-test pump, which
            // applies the in-flight gates when it drains.
            scheduleLastChanceTests(stats);
            offerStrandedTests(stats);

            int inProgress = getInProgressCount();
            decayEmergencyCounter(stats.safeActive, effectiveTarget, target);

            if (shouldSkipDueToInProgress(stats.safeActive, target, inProgress)) {return;}
            if (shouldSkipDueToDedup(inProgress, stats.safeActive, now)) {return;}

            buildDeficitReplacements(stats, target, effectiveTarget, now);
            handleEmergencyIfNeeded(stats, target);
        } finally { _ensuringTunnels.set(false); }
    }

    /**
     * <p>Request new inbound tunnels so the pool holds the target count with at
     * least {@link #getLeaseViabilityWindow(RouterContext)} remaining.
     * Called by
     * the LeaseSet republisher before a re-mint: the normal build logic
     * replaces tunnels only when below target or inside its proactive
     * replacement window (BuildExecutor starts 330s out), so a pool at
     * target with aging leases never rebuilds on its own, and a re-mint
     * would re-sign the same near-expired leases.
     * <p>
     * Skipped outright when the pool is below target: the normal build pass is
     * already filling it, and this one on top of that over-builds exactly when
     * builds are failing — 4 builds from the collapse pass plus 2 more here,
     * against a target of 3. Respects the in-progress cap, the per-period dedup
     * guard and pool backoff to avoid build storms.
     */
    public void requestFreshTunnelBuild() {
        if (!isFreshBuildEligible()) {
            return;
        }
        if (!_ensuringTunnels.compareAndSet(false, true)) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Skipping the fresh build, pool top-up already running");
            }
            return;
        }
        try {
            int target = getEffectiveTarget();
            long now = _context.clock().now();
            FreshBuildCounts counts = countForFreshBuild(now + getLeaseViabilityWindow(_context));
            if (counts.total < target) {
                // The pool is short of tunnels, not short of fresh ones, and the
                // ordinary build pass is already filling it to target. Starting
                // this pass on top of that stacked 2 more builds on the 4 a
                // collapse pass had just started, against a target of 3.
                if (_log.shouldDebug()) {
                    _log.debug(toString() + " -> Skipping the fresh build, below target" +
                               " * Tunnels: " + counts.total + " / " + target);
                }
                return;
            }
            int deficit = target - counts.fresh;
            if (deficit <= 0) {
                return;
            }
            int inProgress = getInProgressCount();
            int cap = computeFreshBuildCap(target);
            int room = Math.max(0, cap - inProgress);
            int needed = Math.min(deficit, room);
            if (needed <= 0) {
                if (_log.shouldInfo()) {
                    _log.info(toString() + " -> Skipping a new build, " + inProgress +
                              " in progress (cap: " + cap + ')');
                }
                return;
            }
            if (shouldDedupeFreshBuild(now)) {
                return;
            }
            if (isPoolInBackoff()) {
                return;
            }
            _lastDeficitBuildTime = now;
            if (_log.shouldInfo()) {
                // Name the bucket the deficit actually came from. The row used to
                // say "aging leases" for a pool whose tunnels had failed or
                // failed their last test - 151 rows, and at 100s of pool age the
                // leases could not have been aging.
                String reason = counts.aging > 0 ? "aging leases" : "failed tunnels";
                _log.info(deficitBuildRow(toString(), needed, reason, counts.fresh, target,
                                          counts.failed));
            }
            buildReplacementTunnels(needed, false);
        } finally { _ensuringTunnels.set(false); }
    }

    /**
     * <p>Fresh builds only apply to live, non-exploratory inbound pools.
     *
     * @return true if this pool may start fresh replacement builds for lease re-mint
     */
    private boolean isFreshBuildEligible() {
        if (!_alive || !isServerPool()) {
            if (_log.shouldDebug()) {
                _log.debug(freshSkipRow(toString(),
                                        _alive ? "Not an inbound server pool" : "Pool is stopped"));
            }
            return false;
        }
        return true;
    }

    /**
     * <p>Which bucket one tunnel falls in for the fresh-build pass.
     *
     * <p>A failed tunnel is counted as failed even when it is also short-lived:
     * the pool is losing it either way, and the row that reports the pass has to
     * say why the pool is short. Pure decision, so the boundary is unit-testable
     * without a pool or a clock.
     *
     * @param failed the tunnel is marked failed
     * @param testStatus the result of its last test round
     * @param expiration when the tunnel ends, in ms
     * @param freshUntil the expiry a tunnel must outlive to carry a full lease
     * @return the bucket this tunnel belongs in
     * @since 0.9.72+
     */
    static FreshBuildBucket freshBuildBucket(boolean failed, TunnelTestStatus testStatus,
                                             long expiration, long freshUntil) {
        if (failed || testStatus == TunnelTestStatus.FAILED) {return FreshBuildBucket.FAILED;}
        return expiration > freshUntil ? FreshBuildBucket.FRESH : FreshBuildBucket.AGING;
    }

    /**
     * <p>Which bucket a tunnel falls in for the fresh-build pass.
     * @see #freshBuildBucket
     * @since 0.9.72+
     */
    enum FreshBuildBucket {
        /** <p>Lives long enough to carry a full lease. */
        FRESH,
        /** <p>Expires inside the lease viability window. */
        AGING,
        /** <p>Marked failed, or failed its last test round. */
        FAILED
    }

    /** <p>What one sweep of the pool's tunnels found for the fresh-build pass. */
    private static final class FreshBuildCounts {
        /** <p>Tunnels in the pool, whatever their state. */
        private int total;
        /** <p>Tunnels that can still carry a full lease. */
        private int fresh;
        /** <p>Tunnels expiring inside the lease viability window. */
        private int aging;
        /** <p>Tunnels marked failed or failed by their last test round. */
        private int failed;

        /**
         * <p>A sweep that has looked at no tunnel yet.
         */
        private FreshBuildCounts() {
        }
    }

    /**
     * <p>Sweep the pool once and split it three ways for the fresh-build pass.
     * <p>The pass used to count all three buckets as "not fresh" and blame
     * aging in its row, which sent a reader after aging tunnels when the pool
     * was actually full of broken ones.
     *
     * @param freshUntil the expiry a tunnel must outlive to carry a full lease
     * @return the counts, gathered under the tunnels lock
     * @since 0.9.72+
     */
    private FreshBuildCounts countForFreshBuild(long freshUntil) {
        FreshBuildCounts counts = new FreshBuildCounts();
        _tunnelsLock.lock();
        try {
            for (int i = 0; i < _tunnels.size(); i++) {
                TunnelInfo t = _tunnels.get(i);
                counts.total++;
                switch (freshBuildBucket(t.getTunnelFailed(), t.getTestStatus(),
                                         t.getExpiration(), freshUntil)) {
                    case FRESH:
                        counts.fresh++;
                        break;
                    case AGING:
                        counts.aging++;
                        break;
                    case FAILED:
                        counts.failed++;
                        break;
                }
            }
        } finally {_tunnelsLock.unlock();}
        return counts;
    }

    /**
     * <p>Cap on concurrent builds for fresh replacement: at least 4, at most 6,
     * scaled up for high targets.
     *
     * @param target the base tunnel count from the pool's configuration
     * @return how many fresh replacements may be built at once, 4-6
     */
    private int computeFreshBuildCap(int target) {
        return Math.min(Math.max(target * 2, 4), 6);
    }

    /**
     * <p>Dedup: skip if a deficit build ran within the last 5 seconds.
     *
     * @param now the current time in ms, from the router's clock
     * @return true to skip this fresh build
     */
    private boolean shouldDedupeFreshBuild(long now) {
        if (now - _lastDeficitBuildTime < 5000) {
            if (_log.shouldDebug()) {
                _log.debug(freshSkipRow(toString(), "A deficit build started " +
                                        DataHelper.formatDuration(now - _lastDeficitBuildTime) + " ago"));
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Skip while the pool's build executor is in backoff.
     *
     * @return true if the executor is holding this pool in backoff
     */
    private boolean isPoolInBackoff() {
        if (_manager.getExecutor().isPoolInBackoff(this)) {
            if (_log.shouldDebug()) {
                _log.debug(freshSkipRow(toString(), "Pool in backoff"));
            }
            return true;
        }
        return false;
    }

    /**
     * <p>The first hops the build executor would hold a new build back for anyway:
     * peers already carrying their share of our builds, and idle peers sent a request
     * inside the dispatch spacing window. Seed a batch with this set and add each hop
     * the batch takes, so the first peer selection returns a free hop instead of one
     * the dispatch guard re-rolls after the selection has already been paid for.
     * See {@link BuildExecutor#busyFirstHops()}.
     *
     * @return a mutable set of hops to exclude, empty when no executor is reachable
     * @since 0.9.72+
     */
    private Set<Hash> busyFirstHops() {
        BuildExecutor exec = _manager != null ? _manager.getExecutor() : null;
        return exec != null ? exec.busyFirstHops() : new HashSet<Hash>(8);
    }

    /**
     * <p>Build the requested number of replacement tunnels, skipping any
     * configuration failures.  Capped at {@link #MAX_BUILD_PER_POOL_DIR}
     * in-flight builds to prevent the feedback loop where failed builds
     * re-trigger more builds without limit.
     *
     * @param needed how many replacement tunnels to start
     * @param bypassPacing if true, mark each build as emergency recovery so
     *                     it bypasses the executor's per-peer in-flight guard — used when the
     *                     pool has zero usable tunnels and every build must go out now
     */
    private void buildReplacementTunnels(int needed, boolean bypassPacing) {
        // Collapsed recovery (bypassPacing): allow up to `needed` in flight
        // (bounded by target / emergency boost by callers).  Normal operation
        // stays at MAX_BUILD_PER_POOL_DIR to prevent feedback storms.
        int target = getEffectiveTarget();
        int healthy = getHealthyTunnelCount();
        boolean isThin = target > 0 && healthy < target / 2;
        int cap = bypassPacing ? Math.max(MAX_BUILD_PER_POOL_DIR, needed) : MAX_BUILD_PER_POOL_DIR;
        if (isThin && cap < MAX_BUILD_PER_POOL_DIR * 2) {
            cap = MAX_BUILD_PER_POOL_DIR * 2;
        }
        // Service pools get priority: they carry user-facing traffic
        if (isServerPool() && _manager.getExecutor().isPoolInBackoff(this)) {
            if (_log.shouldDebug()) {
                _log.debug(toString() + " -> Service pool " + (isThin ? "(burst) " : "") +
                          "priority build under executor saturation");
            }
        }
        // Seed the batch with the hops the dispatch guard would hold back anyway, so
        // the first selection returns a free hop instead of one re-rolled after the
        // selection has been paid for. The dispatch pass seeds its own batch this way
        // (see BuildExecutor#collectBusyFirstHops); this one did not, and it is the
        // larger of the two. Measured live 2026-12-24: 387 first-hop re-picks a
        // minute and 156 builds dropped without reaching the network, 96% of the
        // gate hits reading "Busy hop".
        Set<Hash> busyHops = busyFirstHops();
        for (int i = 0; i < needed; i++) {
            int inProgress = getInProgressCount();
            if (inProgress >= cap) {
                if (_log.shouldDebug()) {
                    _log.debug(toString() + " -> Capping at " +
                               inProgress + " in-progress (limit " + cap + ")");
                }
                return;
            }
            PooledTunnelCreatorConfig cfg = configureNewTunnel(false, busyHops, i, needed);
            if (cfg != null) {
                // Keep the batch diverse: a hop this batch has just taken is not
                // available to the next build in it, whether or not the dispatch has
                // reached the building map yet.
                Hash hop = BuildRequestor.getBuildRequestPeer(cfg);
                if (hop != null) {busyHops.add(hop);}
                if (bypassPacing) {cfg.setBypassPacing();}
                _manager.getExecutor().buildTunnel(cfg);
            }
        }
    }

    /**
     * <p>This only sets the peers and creation/expiration times in the configuration.
     * For the crypto, see BuildRequestor and BuildMessageGenerator.
     *
     * @param forceZeroHop if true, force a zero-hop tunnel
     * @return the configured tunnel, or null on failure
     */
    private PooledTunnelCreatorConfig configureNewTunnel(boolean forceZeroHop) {
        return configureNewTunnel(forceZeroHop, Collections.emptySet());
    }

    /**
     * <p>Configure a new tunnel, optionally excluding peers from first-hop
     * selection.  The exclusion set is used by the build executor's dispatch
     * loop to ensure concurrent builds in the same batch target diverse
     * first-hop peers — stacking multiple build requests on one peer
     * floods it and makes the first build answer slower.  It is honoured by
     * both ways a new tunnel gets its peers: the selector, and the reuse scan
     * that 75% of client builds take.
     *
     * @param forceZeroHop true to force a zero-hop tunnel
     * @param excludeFirstHops first-hop peers already selected by concurrent
     *                         builds in the same dispatch batch
     * @return the tunnel config, or null if none could be configured
     * @since 0.9.71+
     */
    PooledTunnelCreatorConfig configureNewTunnel(boolean forceZeroHop, Set<Hash> excludeFirstHops) {
        return configureNewTunnel(forceZeroHop, excludeFirstHops, 0, 1);
    }

    /**
     * <p>Configure a new tunnel whose expiration is placed in the slot this pass
     * has for it, so a pass building several replacements at one instant does not
     * give them all the same birthday. See {@link #expirationSlotMs}.
     *
     * @param forceZeroHop true to force a zero-hop tunnel
     * @param excludeFirstHops first-hop peers already selected by concurrent
     *                         builds in the same dispatch batch
     * @param batchIndex 0-based position of this build in the pass building it
     * @param batchSize how many replacements that pass is building, at least 1
     * @return the tunnel config, or null if none could be configured
     * @since 0.9.72+
     */
    PooledTunnelCreatorConfig configureNewTunnel(boolean forceZeroHop, Set<Hash> excludeFirstHops,
                                                 int batchIndex, int batchSize) {
        TunnelPoolSettings settings = getSettings();
        // Peers for new tunnel, including us, ENDPOINT FIRST
        List<Hash> peers = null;
        long now = _context.clock().now();
        long expiration = expirationWithStagger(now, batchIndex, batchSize);

        if (!forceZeroHop) {
            int len = settings.getLengthOverride();
            if (len < 0) {len = settings.getLength();}
            if (len > 0 && (!settings.isExploratory()) && _context.random().nextInt(4) < 3) { // 75%
                // Look for a tunnel to reuse, if the right length and expiring soon.
                // Ignore variance for now.
                // Skip tunnels whose peers are on cooldown to ensure diversity.
                long cooldownCutoff = now - TunnelPeerSelector.PEER_SELECTION_COOLDOWN_MS;
                peers = findReusableTunnel(len + 1, now, cooldownCutoff, excludeFirstHops);
            }
            if (peers == null) {
                setLengthOverride();
                peers = _peerSelector.selectPeers(settings, excludeFirstHops);
            }

            if ((peers == null) || (peers.isEmpty())) {
                logSelectPeersFailure(settings);
                return null;
            }
            // Final gate before dispatch: a peer whose RouterInfo vanished
            // between selection and now would fail the build instantly.
            // Returning null re-queues the pool for the next build pass,
            // where selection will exclude the peer.
            if (!hasAllPeerRIs(peers)) {
                if (_log.shouldWarn()) {
                    _log.warn("Peer's RouterInfo missing after selection, deferring build for " +
                              toString());
                }
                return null;
            }
        } else {peers = Collections.singletonList(_context.routerHash());}

        PooledTunnelCreatorConfig cfg = createConfig(settings, peers, now, expiration);
        if (fastFailTbrTarget(settings, cfg)) {return null;}
        logConfigDebug(cfg, peers);
        synchronized (_inProgress) {_inProgress.add(cfg);}
        return cfg;
    }

    /**
     * <p>Expiration for a new tunnel, staggered so a pool's tunnels do not all
     * expire at once.  With an 11-min lifetime, un-staggered tunnels across
     * many pools all expire at ~11 min, causing ExpireJob.phase1 to remove
     * them all in one batch, mass EMERGENCY triggers, a build storm and a death
     * spiral.  A batch built in one pass is spread across slots rather than given
     * independent random staggers, because independent draws at the same instant
     * cluster - see {@link #expirationSlotMs}.
     * Lifetime plus stagger must stay under the NetDb's 15-minute future-
     * lease rejection boundary (MAX_LEASE_FUTURE); the cap leaves a 15s
     * margin below it and the stagger no-ops entirely when the configured
     * lifetime alone reaches the boundary.
     *
     * @param now the current time in ms, from the router's clock
     * @param batchIndex 0-based position of this build in the pass that is
     *                   building it, 0 for a one-off build
     * @param batchSize how many replacements that pass is building, at least 1
     * @return the tunnel's expiration in ms: nominal lifetime plus a slot offset
     *         and a jitter that stays inside that slot
     */
    private long expirationWithStagger(long now, int batchIndex, int batchSize) {
        long lifetime = getTunnelLifetime(_context);
        long expiration = now + lifetime;
        long band = maxExpirationLeadMs(lifetime) + maxExpirationStagger(lifetime);
        if (band <= 0) {return expiration;}
        long slot = band / Math.max(1, batchSize);
        // Jitter stays inside the slot, so the spread cannot be undone by two
        // builds drawing the same offset, and the last slot still ends before
        // the future-lease boundary.
        long jitter = slot > 1 ? _context.random().nextLong(slot) : 0;
        return expiration + expirationSlotMs(lifetime, batchIndex, batchSize) + jitter;
    }

    /**
     * <p>How far before its nominal lifetime a tunnel may be retired, at most a
     * quarter of that lifetime so a short-lifetime pool is not churned harder by
     * the spread than the spread helps it.
     */
    static final long EXPIRATION_LEAD_MS = 3 * 60 * 1000L;

    /**
     * <p>How far before the nominal lifetime the spread may start.
     *
     * @param lifetimeMs the configured tunnel lifetime in ms
     * @return the lead in ms, 0 when the lifetime is too short to spare a quarter
     *         of it
     * @since 0.9.72+
     */
    static long maxExpirationLeadMs(long lifetimeMs) {
        return Math.min(EXPIRATION_LEAD_MS, lifetimeMs / 4);
    }

    /**
     * <p>Start of the slot a build's expiration lands in, relative to the nominal
     * lifetime. A pass that builds several replacements at one instant gives them
     * one slot each across a band running from {@link #maxExpirationLeadMs} before
     * the lifetime to {@link #maxExpirationStagger} after it, so a pool's tunnels
     * reach their expiry one at a time instead of all together. Measured on a live
     * router on 2026-12-23: a pool's whole set sat inside the 3-minute near-expiry
     * window on 75% of the passes asking for replacements at target 2, 53% at 3
     * and 43% at 4, and one pool asked for 6 replacements in a single pass while
     * its healthy tunnels fell 5 to 1 in two and a half minutes. Random staggers
     * drawn at the same instant do not spread a batch - four draws across 225s are
     * 56s apart on average - so the spread is by construction and the caller's
     * jitter only breaks ties inside one slot.
     *
     * @param lifetimeMs the configured tunnel lifetime in ms
     * @param index 0-based position of this build in the batch
     * @param batchSize how many replacements the pass is building
     * @return the offset from the nominal lifetime in ms, never past
     *         {@link #maxExpirationStagger} and never earlier than the lead
     * @since 0.9.72+
     */
    static long expirationSlotMs(long lifetimeMs, int index, int batchSize) {
        long maxStagger = maxExpirationStagger(lifetimeMs);
        long lead = maxExpirationLeadMs(lifetimeMs);
        long band = lead + maxStagger;
        if (band <= 0) {return 0;}
        if (batchSize < 1) {batchSize = 1;}
        if (index < 0) {index = 0;}
        else if (index >= batchSize) {index = batchSize - 1;}
        long slot = band / batchSize;
        if (slot <= 0) {return -lead;}
        return -lead + index * slot;
    }

    /**
     * <p>Upper bound for the expiration stagger: keeps lifetime plus stagger
     * under the NetDb's 15-minute future-lease rejection boundary with a
     * 15-second margin, and never exceeds 4 minutes.
     *
     * @param lifetimeMs the configured tunnel lifetime in ms
     * @return the maximum stagger in ms, 0 when the lifetime alone reaches
     *         the boundary
     * @since 0.9.71+
     */
    static long maxExpirationStagger(long lifetimeMs) {
        long rv = (15L * 60 * 1000) - (15 * 1000) - lifetimeMs;
        if (rv <= 0) {return 0;}
        return Math.min(rv, 240 * 1000L);
    }

    /**
     * <p>Try to reuse an existing tunnel of the right length that is expiring
     * soon, so its peers carry into the new build.  Skip candidates whose
     * peers are on cooldown to ensure diversity, or whose build request would
     * land on a hop another build is already on, and record cooldown for
     * reused peers so selectPeers respects them.
     *
     * @param len desired length including us (endpoint first)
     * @param now the current time in ms, used to record cooldowns for reused peers
     * @param cooldownCutoff ms since the epoch: a peer whose cooldown ends after
     *                       this timestamp blocks the reuse
     * @param excludeFirstHops build-request hops already taken by concurrent
     *                         builds in the same dispatch batch, may be null
     * @return the peer list to reuse, or null to fall through to normal selection
     */
    private List<Hash> findReusableTunnel(int len, long now, long cooldownCutoff,
                                          Set<Hash> excludeFirstHops) {
        List<Hash> peers = null;
        int idx = 0;
        // Hold _tunnelsLock only for the scan itself; the cooldown
        // checks touch the concurrent _peerCooldowns map and don't
        // need the pool lock.
        while (peers == null) {
            TunnelInfo ti = findReusableCandidateLocked(len, now, idx);
            if (ti == null) {
                // no candidate found; fall through to normal selection
                break;
            }
            idx++;
            // Skip reuse onto a first hop the executor has already put a build
            // on. The reuse scan runs before the selector, so without this the
            // 75% reuse path hands back the hop the dispatch gate is about to
            // reject, and the build is only kept by re-selecting the whole
            // three-hop path from scratch.
            if (reusesExcludedFirstHop(ti, getSettings().isInbound(), excludeFirstHops)) {
                continue; // try the next tunnel
            }
            List<Hash> candidate = peersEndpointFirst(ti);
            // Skip reuse if any non-self peer is on cooldown
            if (hasPeerOnCooldown(candidate, cooldownCutoff)) {
                continue; // try the next tunnel
            }
            // Skip reuse if any peer's RouterInfo has dropped out of our
            // local netdb since the tunnel was built; building through it
            // would fail fast at dispatch.
            if (!hasAllPeerRIs(candidate)) {
                continue; // try the next tunnel
            }
            // Retire the tunnel only once its reuse has actually gone ahead.
            // Marking it during the scan left every rejected candidate out of
            // reuse for the rest of its life.
            ti.setReused();
            // Record cooldown for reused peers so selectPeers respects them
            recordPeerCooldowns(candidate, now);
            peers = candidate;
        }
        return peers;
    }

    /**
     * <p>{@link #findReusableCandidate} with the pool lock held, so the scan sees a
     * stable tunnel list.
     *
     * @param len desired length including us (endpoint first)
     * @param now the current time in ms, from the router's clock
     * @param idx how many earlier candidates to skip, 0 on the first try
     * @return the candidate tunnel to reuse, or null when none is eligible
     */
    private TunnelInfo findReusableCandidateLocked(int len, long now, int idx) {
        _tunnelsLock.lock();
        try {
            return findReusableCandidate(_tunnels, len, now, idx);
        } finally {_tunnelsLock.unlock();}
    }

    /**
     * <p>Whether every non-self peer in the list still has a RouterInfo cached
     * locally. Presence-only: uses the unvalidated lookup so a background
     * revalidation does not fail the check, matching the build requestor's
     * acceptance of unvalidated entries.
     *
     * @param peers peer list to check, endpoint first, may include ourselves
     * @return true if all non-self peers have a cached RouterInfo
     * @since 0.9.71+
     */
    private boolean hasAllPeerRIs(List<Hash> peers) {
        for (Hash p : peers) {
            if (p.equals(_context.routerHash())) {continue;}
            if (_context.netDb().lookupLocallyWithoutValidation(p) == null) {return false;}
        }
        return true;
    }

    /**
     * <p>The active tunnel whose peer set matches the given newly built
     * tunnel (matched by exact gateway-first peer-list equality), or null.
     * Callers retire it on the successor's successful build so identical
     * peer sets never coexist in the pool.
     *
     * @param successor the tunnel just added to the pool, non-null
     * @return the predecessor tunnel info, or null
     * @since 0.9.71+
     */
    private TunnelInfo findReusedPredecessor(TunnelInfo successor) {
        _tunnelsLock.lock();
        try {
            for (TunnelInfo ti : _tunnels) {
                if (!ti.wasReused() || ti.getLength() != successor.getLength()) {continue;}
                boolean same = true;
                for (int i = 0; i < ti.getLength(); i++) {
                    if (!DataHelper.eq(ti.getPeer(i), successor.getPeer(i))) {same = false; break;}
                }
                if (same) {return ti;}
            }
        } finally {_tunnelsLock.unlock();}
        return null;
    }

    /**
     * <p>Scan the tunnel list from the given index for a reusable tunnel.
     * <p>
     * Does not mark the tunnel reused. The caller rejects some candidates after
     * the scan - peers on cooldown, or RouterInfos that have left the local
     * netdb - and marking during the scan left every rejected candidate
     * permanently excluded from reuse, and invisible to
     * {@link #findReusedPredecessor}, which only matches reused tunnels.
     *
     * @param tunnels the pool's current tunnels, gateway first
     * @param len minimum acceptable length, including ourselves
     * @param now current time, for the expiry window
     * @param idx index to start scanning at
     * @return the first eligible tunnel, or null if none remains
     * @since 0.9.72+
     */
    static TunnelInfo findReusableCandidate(List<TunnelInfo> tunnels, int len, long now, int idx) {
        for (; idx < tunnels.size(); idx++) {
            TunnelInfo ti = tunnels.get(idx);
            if (ti.getLength() >= len && ti.getExpiration() < now + 3L * 60 * 1000 &&
                !ti.wasReused())
                return ti;
        }
        return null;
    }

    /**
     * <p>Whether reusing this tunnel would put a build request on a first hop that
     * is already spoken for. Pure decision helper.
     * <p>The "first hop" is the peer the build request is dispatched to, exactly
     * as {@link BuildRequestor#getBuildRequestPeer(PooledTunnelCreatorConfig)}
     * defines it, and it is a different hop per direction: an outbound build
     * starts at hop 1, one hop in from our gateway, while an inbound build is
     * dispatched from the far end and starts at the gateway itself, hop 0.
     * {@link TunnelInfo} numbers hops the same way a config does - gateway is
     * hop 0 - so the two agree without translating the list.
     * <p>Only that one hop counts. The dispatch gate holds a second build off a
     * peer that is already carrying a request; a busy middle or far hop is not
     * what it rejects, and abandoning the reuse for one would give up a tunnel
     * the router can still use.
     * <p>Measured live on 2026-11-27: the gate turned away 2,745 builds in 28
     * minutes and the executor kept them alive by re-selecting 7,121 times,
     * roughly three config rebuilds per network build attempt. 75% of client
     * builds take this reuse path, and the exclusions the executor already
     * passes in were honoured by the selector and then ignored here.
     *
     * @param ti the reuse candidate, hops numbered gateway first
     * @param inbound whether this pool builds inbound tunnels, which decides
     *                which hop the build request goes to
     * @param excludeFirstHops first hops not to build on, may be null or empty
     * @return true if the candidate's build request would land on an excluded
     *         hop and the reuse must be skipped
     * @since 0.9.72+
     */
    static boolean reusesExcludedFirstHop(TunnelInfo ti, boolean inbound, Set<Hash> excludeFirstHops) {
        if (ti == null || excludeFirstHops == null || excludeFirstHops.isEmpty()) {return false;}
        Hash target = inbound ? ti.getPeer(0)
                               : ti.getLength() > 1 ? ti.getPeer(1) : null;
        return target != null && excludeFirstHops.contains(target);
    }

    /**
     * <p>The tunnel's peers, endpoint first, the order selectPeers() returns them in.
     *
     * @param ti the tunnel whose peers are wanted
     * @return a new list of the tunnel's peers, endpoint first, this router included
     */
    private static List<Hash> peersEndpointFirst(TunnelInfo ti) {
        int len = ti.getLength();
        List<Hash> peers = new ArrayList<>(len);
        // Peers list is ordered endpoint first, but cfg.getPeer() is ordered gateway first
        for (int i = len - 1; i >= 0; i--) {peers.add(ti.getPeer(i));}
        return peers;
    }

    /**
     * <p>Whether any non-self peer in the list is on cooldown.
     *
     * @param peers the candidate peer list, endpoint first
     * @param cooldownCutoff ms since the epoch: a peer selected after this
     *                       timestamp counts as still cooling down
     * @return true if any peer other than this router is still on cooldown
     */
    private boolean hasPeerOnCooldown(List<Hash> peers, long cooldownCutoff) {
        boolean anyInCooldown = false;
        for (Hash p : peers) {
            if (p.equals(_context.routerHash())) continue;
            Long lastSel = TunnelPeerSelector._peerCooldowns.get(p);
            if (lastSel != null && lastSel > cooldownCutoff) {
                anyInCooldown = true;
                break;
            }
        }
        return anyInCooldown;
    }

    /**
     * <p>Record a diversity cooldown for every reused peer so selectPeers
     * respects them on the next selection.  Healthy reused peers are cooled
     * down too. The point is to spread reuse across the pool, and peers
     * still inside their first-hop failure window are excluded anyway.
     *
     * @param peers the reused peers, endpoint first, this router skipped
     * @param now the current time in ms, recorded as each peer's selection time
     */
    private void recordPeerCooldowns(List<Hash> peers, long now) {
        for (Hash p : peers) {
            if (!p.equals(_context.routerHash())) {
                TunnelPeerSelector._peerCooldowns.put(p, now);
            }
        }
    }

    /**
     * <p>Warn when the peer selector found nothing for a new tunnel, naming the
     * destination. Rate-limited: every event is logged at debug, one WARN at
     * most per interval per pool, silent in the first 3 minutes of uptime
     * while peers are still being discovered.
     *
     * @param settings the settings of the pool that could not select peers, used for
     *                 the destination name in the message
     */
    private void logSelectPeersFailure(TunnelPoolSettings settings) {
        long uptime = _context.router().getUptime();
        if (_log.shouldDebug() || _log.shouldWarn()) {
            String nick = settings.getDestinationNickname();
            Hash dest = settings.getDestination();
            String destName;
            if (nick != null) {
                destName = nick;
            } else if (dest != null) {
                destName = '[' + dest.toShortBase32() + ']';
            } else {
                destName = "an unnamed client pool";
            }
            String where = noPeersSelectedLine(destName, settings.isInbound());
            if (_log.shouldDebug()) {
                _log.debug(where);
            }
            long now = _context.clock().now();
            if (_log.shouldWarn() && shouldWarnSelectPeersFailure(uptime, now, _lastSelectPeersFailureWarnTime)) {
                _lastSelectPeersFailureWarnTime = now;
                _log.warn(where);
            }
        }
    }

    /**
     * <p>The entry naming the pool whose peer selection came up empty, so the
     * reason a new tunnel could not be built is visible without a debug log.
     *
     * @param destName the destination nickname, or the bracketed hash truncation
     * @param inbound true to name an inbound pool, false for an outbound one
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String noPeersSelectedLine(String destName, boolean inbound) {
        return "No peers selected for " + destName + " (" +
               (inbound ? "inbound" : "outbound") + " pool) -> Cannot build a new tunnel";
    }

    /**
     * <p>The selectPeers-failure WARN is rate-limited: never before
     * {@link #SELECT_PEERS_FAILURE_SILENCE_MS} of uptime, then at most
     * once per {@link #SELECT_PEERS_FAILURE_WARN_INTERVAL_MS} per pool.
     *
     * @param uptime the router uptime in ms
     * @param now the current time in ms
     * @param lastWarnTime the last WARN time in ms
     * @return true if the WARN should fire
     * @since 0.9.71+
     */
    static boolean shouldWarnSelectPeersFailure(long uptime, long now, long lastWarnTime) {
        return uptime > SELECT_PEERS_FAILURE_SILENCE_MS &&
               now - lastWarnTime >= SELECT_PEERS_FAILURE_WARN_INTERVAL_MS;
    }

    /**
     * <p>Whether a data-phase failure or condemnation line should be logged now.
     * Rate-limited per pool to one line per
     * {@link #SEND_FAILURE_LOG_INTERVAL_MS}. State changes are never rate
     * limited: {@link #failWithCount(TunnelInfo, int)} and
     * {@link #tellProfileFailed(TunnelInfo)} still run on every report, only
     * the log line is suppressed.
     *
     * @param now the current time in ms
     * @param lastLogTime the last log time for this stream, ms
     * @return true if the line should be logged
     * @since 0.9.71+
     */
    static boolean shouldLogSendFailure(long now, long lastLogTime) {
        return now - lastLogTime >= SEND_FAILURE_LOG_INTERVAL_MS;
    }

            /** <p>Minimum gap between data-phase failure log lines, per pool. */
    private static final long SEND_FAILURE_LOG_INTERVAL_MS = 10_000L;

    /**
     * <p>How long an unchanged "kept soft-failing tunnels in service" state goes
     * before it is restated, even though nothing about it has moved. The condition is
     * a standing one on a build-stressed router, and a log that stops mentioning it
     * cannot be told from one where it ended, so the state is repeated on this gap.
     */
    private static final long STRESS_SPARE_RESTATE_MS = 5L * 60 * 1000;

    /**
     * <p>Whether to report that a soft-failing tunnel is being kept in service
     * because no replacement is coming.
     * <p>This is a state report rather than an event, so it is gated on the state
     * changing, not on a fixed interval. A timer alone reprints the same numbers: a
     * live router produced 111 identical rows for one pool in 21 minutes, every one of
     * them {@code Build success: 65% * Soft failures: 32}, because the pool re-enters
     * the branch on every soft failure while the printed values sit still.
     *
     * @param stateChanged true when the reported state has moved materially, as
     *                     decided by {@link #stressSpareStateChanged(int, int, int, int)}
     * @param now the current time in ms
     * @param lastWarnTime the last row's time in ms, 0 before the first
     * @return true if the row should be written
     * @since 0.9.72+
     */
    static boolean shouldWarnStressSpare(boolean stateChanged, long now, long lastWarnTime) {
        return stateChanged || now - lastWarnTime >= STRESS_SPARE_RESTATE_MS;
    }

    /**
     * <p>Build-success movement, in percentage points, that counts as a state change
     * for the kept-tunnel row. The figure is a moving average over recent build
     * attempts, so it differs from the last row on nearly every visit: gating on any
     * difference at all left one pool writing 8,741 rows over 5.7 hours.
     *
     * @since 0.9.72+
     */
    private static final int STRESS_SPARE_SUCCESS_BAND_PCT = 5;

    /**
     * <p>Change in the number of kept tunnels that counts as a state change for the
     * kept-tunnel row. The figure is a count of tunnels, not a counter that climbs:
     * one tunnel appearing or leaving the kept set is a real change, while the
     * ±1 jitter of a tunnel crossing the bar and back on consecutive sweeps is not
     * worth another WARN.
     *
     * @since 0.9.72+
     */
    private static final int STRESS_SPARE_KEPT_BAND = 2;

    /**
     * <p>Whether the kept-tunnel state has moved enough to earn another row.
     * <p>The build-success figure is a moving average that drifts continuously while
     * the condition holds, so "differs from the last row" is not a state change - it
     * is the same state reprinted. Only a move across a band counts; the restate
     * interval covers the case where the state stands still and the log must not go
     * silent on it.
     *
     * @param lastSuccessPct build-success percentage of the last row, -1 before the first
     * @param lastKept number of kept tunnels of the last row, -1 before the first
     * @param successPct current build-success percentage, 0-100
     * @param kept number of tunnels currently kept past the soft removal bar
     * @return true if the values have moved enough to report again
     * @since 0.9.72+
     */
    static boolean stressSpareStateChanged(int lastSuccessPct, int lastKept,
                                           int successPct, int kept) {
        if (lastSuccessPct < 0 || lastKept < 0)
            return true;
        return Math.abs(successPct - lastSuccessPct) >= STRESS_SPARE_SUCCESS_BAND_PCT ||
               Math.abs(kept - lastKept) >= STRESS_SPARE_KEPT_BAND;
    }

            /** <p>Silent in the first 3 minutes of uptime: peers are still being discovered. */
    private static final long SELECT_PEERS_FAILURE_SILENCE_MS = 3L * 60 * 1000;
            /** <p>At most one selectPeers-failure WARN per interval per pool. */
    private static final long SELECT_PEERS_FAILURE_WARN_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>Build the config with the given peers, endpoint first.  cfg.getPeer()
     * is ordered gateway first, so peers are reversed into the config slots.
     *
     * @param settings the pool's settings, for the inbound flag, destination and
     *                 priority
     * @param peers the selected peers, endpoint first
     * @param now the current time in ms, written into each hop's creation time
     * @param expiration the expiration in ms written into every hop and the config
     * @return the new tunnel configuration
     */
    private PooledTunnelCreatorConfig createConfig(TunnelPoolSettings settings, List<Hash> peers,
                                                   long now, long expiration) {
        PooledTunnelCreatorConfig cfg = new PooledTunnelCreatorConfig(_context, peers.size(),
                                                settings.isInbound(), settings.getDestination(),
                                                this);
        for (int i = 0; i < peers.size(); i++) {
            int j = peers.size() - 1 - i;
            cfg.setPeer(j, peers.get(i));
            HopConfig hop = cfg.getConfig(j);
            hop.setCreation(now);
            hop.setExpiration(expiration);
            // IV and Layer key now set in BuildRequestor.createTunnelBuildMessage() tunnelIds will be
            // updated during building, and as the creator, we don't need to worry about prev/next hop
        }
        // Note that this will be adjusted by expire job
        cfg.setExpiration(expiration);
        if (!settings.isInbound()) {cfg.setPriority(settings.getPriority());}
        return cfg;
    }

    /**
     * <p>Fast-fail for outbound tunnels: skip this build cycle when the build
     * request target (cfg.getPeer(1)) is not connected and not connecting — the
     * build request is sent directly to this peer via transport.  Pre-connect so
     * the transport has time to establish before the next attempt;
     * handleOutboundBuild() gives connecting peers a 12s timeout, which
     * covers the typical ~8.5s SSU2 handshake.
     *
     * @param settings the pool's settings, an inbound pool returns false immediately
     * @param cfg the outbound config about to be dispatched, peer 1 is the build request target
     * @return true when the build should be skipped (pre-connect issued)
     */
    private boolean fastFailTbrTarget(TunnelPoolSettings settings, PooledTunnelCreatorConfig cfg) {
        if (settings.isInbound() || cfg.getLength() <= 1) {return false;}
        Hash tbrTarget = cfg.getPeer(1);
        if (tbrTarget == null || tbrTarget.equals(_context.routerHash()) ||
            _context.commSystem().isEstablished(tbrTarget) ||
            _context.commSystem().isConnecting(tbrTarget)) {return false;}
        if (_log.shouldInfo()) {
            _log.info("Build request peer [" + tbrTarget.toShortBase64() +
                      "] of " + tunnelLabel() + " is not connected" +
                      " -> Pre-connecting for the next attempt");
        }
        TunnelPeerSelector.preConnectTo(_context, tbrTarget);
        return true;
    }

    /**
     * <p>Logs a new tunnel's config and peers at debug level.
     *
     * @param cfg the tunnel's config
     * @param peers the chosen peers
     */
    private void logConfigDebug(PooledTunnelCreatorConfig cfg, List<Hash> peers) {
        if (_log.shouldDebug()) {
            StringBuilder sb = new StringBuilder("Tunnel created for pool: " + cfg);
            if (peers != null) {
                sb.append("\n* Peers: ");
                Hash us = _context.routerHash();
                for (int i = 0; i < peers.size(); i++) {
                    Hash peer = peers.get(i);
                    // Our own hop is not a peer to name here, and it is not at a
                    // fixed position - index 0 on one role, the last hop on the
                    // other - so test the hash rather than the index.
                    if (i > 0 && peer != null && !peer.equals(us)) {
                        sb.append('[').append(peer.toShortBase64()).append("] ");
                    }
                }
            }
            _log.debug(sb.toString());
        }
    }


    /**
     * <p>Remove from the _inprogress list and call addTunnel() if result is SUCCESS.
     * Updates consecutive build timeout count.
     *
     * @param cfg the completed tunnel configuration
     * @param result the build result
     * @since 0.9.53 added result parameter
     */
    void buildComplete(PooledTunnelCreatorConfig cfg, BuildExecutor.Result result) {
        if (cfg.getTunnelPool() != this) {
            _log.error("Tunnel created for wrong pool: " + cfg.toShortString() + " -> Should have been for: " + toString());
            return;
        }

        synchronized (_inProgress) {_inProgress.remove(cfg);}

        // Record peer cooldown on build failure so bad OBEPs/IBGWs aren't retried.
        recordPeerCooldownOnReject(cfg, result);
        handleBuildResult(cfg, result);
    }

    /**
     * <p>Record peer cooldown on build failure so bad OBEPs/IBGWs aren't retried.
     * Only REJECT/BAD_RESPONSE prove the far end was at fault — it answered
     * and refused or broke the build.  TIMEOUT and DUP_ID are ambiguous:
     * no peer can be blamed.  Cooldowning on them punishes healthy peers
     * for network-wide problems and lets a mild timeout rate saturate the
     * cooldown maps, starving peer selection (observed 247/247 client hops
     * in cooldown on a single-destination router).
     *
     * @param cfg the failed build config, its far end is the peer to blame
     * @param result the build outcome, only REJECT and BAD_RESPONSE record a cooldown
     */
    private void recordPeerCooldownOnReject(PooledTunnelCreatorConfig cfg, BuildExecutor.Result result) {
        if ((result == BuildExecutor.Result.REJECT || result == BuildExecutor.Result.BAD_RESPONSE) &&
            cfg.getLength() > 1) {
            Hash farEnd = cfg.getFarEnd();
            if (farEnd != null && !farEnd.equals(_context.routerHash()) &&
                !TunnelPeerSelector.hasRecoveredFromFailure(_context, farEnd)) {
                TunnelPeerSelector._peerCooldowns.put(farEnd, _context.clock().now());
            }
        }
    }

    /**
     * <p>Handle the build result: update the consecutive timeout counter and
     * the paired tunnel profile per outcome.
     *
     * @param cfg the build config being reported
     * @param result the outcome from the pool's build executor
     */
    private void handleBuildResult(PooledTunnelCreatorConfig cfg, BuildExecutor.Result result) {
        switch (result) {
            case SUCCESS:
                // Add before resetting the timeout counter so the capacity
                // cap still sees the difficulty spare that justified this
                // build — a pool recovering from a timeout streak keeps the
                // headroom it just rebuilt instead of dropping it at the door.
                addTunnel(cfg);
                _consecutiveBuildTimeouts.set(0);
                recordBuildOutcome(false, _context.clock().now());
                updatePairedProfile(cfg, true);
                break;

            case REJECT:
            case BAD_RESPONSE:
            case DUP_ID:
                // Peer responded but couldn't build tunnel — reset timeout counter
                _consecutiveBuildTimeouts.set(0);
                recordBuildOutcome(false, _context.clock().now());
                updatePairedProfile(cfg, true);
                logBuildFailure(result, "");
                break;

            case TIMEOUT:
                _consecutiveBuildTimeouts.incrementAndGet();
                recordBuildOutcome(true, _context.clock().now());
                updatePairedProfile(cfg, false);
                logBuildFailure(result, " * Consecutive timeouts: " + _consecutiveBuildTimeouts.get());
                ensureSufficientTunnels();
                break;

            case OTHER_FAILURE:
                // Not a real failure (e.g., fallback skipping) — don't penalize
                updatePairedProfile(cfg, false);
                logBuildFailure(result, "");
                ensureSufficientTunnels();
                break;

            default:
                break;
        }
    }

    /**
     * <p>Report a build attempt that failed: one row per outcome per pool per
     * minute, not one per attempt. A pool whose builds never succeeded wrote
     * 4,260 of these in 79 minutes - one finding, repeated per attempt - while
     * the per-attempt fact that matters, which peer ignored the request, is a
     * row of its own. The outcome stays in the throttle key so a timeout streak
     * and a rejection streak remain two findings, and the row carries how many
     * attempts it stands in for.
     *
     * @param result the outcome to report
     * @param detail extra segments for this outcome, "" when there are none
     * @since 0.9.72+
     */
    private void logBuildFailure(BuildExecutor.Result result, String detail) {
        if (_log.shouldInfo()) {
            _log.infoThrottled("pool-build-failure-" + toString() + '-' + result,
                               "Build failed for " + toString() + " -> " + result + detail);
        }
    }

    /**
     * <p>Count of consecutive tunnel build timeouts.
     * @return the number of consecutive build timeouts
     * @since 0.9.53
     */
    int getConsecutiveBuildTimeouts() {return _consecutiveBuildTimeouts.get();}

    /**
     * <p>Increment consecutive build timeout counter.
     * Called by {@link BuildExecutor} for first-hop failures (OTHER_FAILURE with buildTime &gt;= 1000ms)
     * so the pool's build-health checks can respond to sustained first-hop failures.
     * @since 0.9.68
     */
    void incrementBuildTimeout() {_consecutiveBuildTimeouts.incrementAndGet();}

    /**
     * <p>Reset consecutive timeout counter when tunnels are working properly.
     * This prevents excessive backoff on firewalled routers after recovery.
     * Only resets if we have a significant number of consecutive timeouts
     * to avoid flapping during normal operation.
     * @since 0.9.53
     */
    private void resetConsecutiveTimeoutsOnSuccess() {
        int current = _consecutiveBuildTimeouts.get();
        // Only reset if we have accumulated significant timeouts (>= 8)
        // to avoid counter resets during normal operation
        if (current >= 8) {
            _consecutiveBuildTimeouts.set(0);
            if (_log.shouldInfo()) {
                _log.info(this + " -> Reset the timeout counter, selection succeeded"
                          + " * Prior count: " + current);
            }
        }
    }

    /**
     * <p>Update the paired tunnel profiles by treating the build as a tunnel test.
     *
     * @param cfg the build for this tunnel, to lookup the paired tunnel
     * @param success did the paired tunnel pass the message through
     * @since 0.9.53
     */
    private void updatePairedProfile(PooledTunnelCreatorConfig cfg, boolean success) {
        // Will be null if paired tunnel is 0-hop
        TunnelId pairedGW = cfg.getPairedGW();
        if (pairedGW == null) {return;}
        if (!shouldBlamePaired(success)) {return;}
        TunnelPool pool;
        PooledTunnelCreatorConfig paired = null;
        if (!_settings.isExploratory()) {
            Hash dest = _settings.getDestination();
            if (_settings.isInbound()) {pool = _manager.getOutboundPool(dest);}
            else {pool = _manager.getInboundPool(dest);}
            paired = findPairedInPool(pool, pairedGW);
        }
        if (paired == null) { // Not found or exploratory
            if (_settings.isInbound()) {pool = _manager.getOutboundExploratoryPool();}
            else {pool = _manager.getInboundExploratoryPool();}
            paired = findPairedInPool(pool, pairedGW);
        }
        if (paired != null && paired.getLength() > 1) {
            if (success) {
                // Seed UNTESTED paired tunnels as GOOD on build success so
                // the pool has at least one usable tunnel. Once tested
                // (GOOD/FAILING), build RTT doesn't overwrite real results.
                seedPairedTunnelIfUntested(cfg, paired);
            }
            // On failure: don't touch the paired tunnel's test status.
            // A build failure in this direction doesn't indicate the paired
            // tunnel is broken — the failure was in the new tunnel's path.
        }
    }

    /**
     * <p>Whether the paired tunnel should be blamed for this build result.
     *
     * @param success true when this direction's build succeeded
     * @return false when the build failed and the pool is exploratory or
     *         suffering sustained first-hop timeouts
     */
    private boolean shouldBlamePaired(boolean success) {
        if (!success) {
            // Don't blame the paired tunnel for exploratory build failures
            if (_settings.isExploratory()) {return false;}
            // Don't blame the paired tunnel if there might be some other problem
            if (getConsecutiveBuildTimeouts() > 3) {return false;}
        }
        return true;
    }

    /**
     * <p>Look up the paired tunnel in the given pool.
     *
     * @param pool the paired pool, may be null
     * @param pairedGW the paired tunnel's id, recorded when the build started
     * @return the paired config, or null when the pool or the tunnel is gone
     */
    private PooledTunnelCreatorConfig findPairedInPool(TunnelPool pool, TunnelId pairedGW) {
        if (pool != null) {return (PooledTunnelCreatorConfig) pool.getTunnel(pairedGW);}
        return null;
    }

    /**
     * <p>Seed an UNTESTED paired tunnel as GOOD on build success so the pool
     * has at least one usable tunnel.  Once tested (GOOD/FAILING), build
     * RTT doesn't overwrite real results.
     *
     * @param cfg the config that just built successfully, its build time gives the RTT
     * @param paired the paired tunnel in the other direction, seeded only while UNTESTED
     */
    private void seedPairedTunnelIfUntested(PooledTunnelCreatorConfig cfg, PooledTunnelCreatorConfig paired) {
        if (paired.getTestStatus() == TunnelTestStatus.UNTESTED) {
            long requestedOn = cfg.getExpiration() - getTunnelLifetime(_context);
            int rtt = (int) (_context.clock().now() - requestedOn);
            if (rtt > 0) {
                paired.testSuccessful(rtt);
            }
        }
    }


    /**
     * <p>Check if the destination is reachable by looking up its LeaseSet.
     * @return whether destination reachable
     */
    private boolean isDestinationReachable() {
        if (_settings.isExploratory()) {
            return true;
        }

        // For inbound server pools: the pool IS the source of the LeaseSet.
        // If we're alive and have tunnels (or builds in progress), the destination
        // is reachable even if the signed LS hasn't propagated to the local netDB
        // yet (the client app signs it asynchronously). Don't check netDB — that
        // would create a window where the destination appears unreachable between
        // LS build and client signing. Also count in-progress builds so the
        // destination never appears unreachable during the brief gap between
        // natural tunnel expiry and replacement build completion.
        if (_settings.isInbound()) {
            return _alive && (size() > 0 || getInProgressCount() > 0);
        }

        // For outbound pools to local destinations: the LS is published by our
        // own inbound pool. Same async signing issue applies. If the destination
        // runs on this router, it's reachable.
        if (_context.clientManager().isLocal(_settings.getDestination())) {
            return true;
        }

        Hash destHash = _settings.getDestination().calculateHash();
        boolean hasLeaseSet = _context.netDb().lookupLeaseSetLocally(destHash) != null;

        if (!hasLeaseSet && _log.shouldDebug()) {
            _log.debug("Destination " + toString() + " has no LeaseSet in local network DB");
        }

        return hasLeaseSet;
    }

    /**
     * <p>Suppress "no tunnels available" warning spam with rate limiting
     * Uses adaptive suppression between 5 and 10 minutes based on failures.
     * @return whether log no tunnels warning
     */
    private boolean shouldLogNoTunnelsWarning() {
        long uptime = _context.router().getUptime();
        if (uptime < getStartupTime(_context)) {
            return false;
        }

        long now = System.currentTimeMillis();
        int failures = _consecutiveBuildTimeouts.get();
        long suppressionPeriod = Math.min(5L * 60 * 1000 + (failures * 30L * 1000), 10L * 60 * 1000);

        if (now - _lastNoTunnelsWarningTime < suppressionPeriod) {
            return false;
        }

        _lastNoTunnelsWarningTime = now;
        return true;
    }

    /**
     * <p>Determine if we should perform detailed failure analysis
     * Only analyze every Nth failure to avoid excessive processing.
     *
     * @param cfg the config whose build failed, not consulted: the decision reads
     *            the pool's consecutive-timeout counter
     * @return true to run the detailed analysis on this failure
     */
    private boolean shouldAnalyzeFailure(TunnelInfo cfg) {
        int failures = _consecutiveBuildTimeouts.get();
        // Analyze every 3rd failure, or always for high failure counts
        return (failures % 3 == 0) || (failures > 10);
    }

    /**
     * <p>Analyze tunnel failure patterns to identify root causes
     * and suggest recovery strategies.
     *
     * @param cfg the failed tunnel config, its peers are checked for repeat offenders
     */
    private void analyzeFailurePattern(TunnelInfo cfg) {
        if (!_log.shouldInfo()) return;

        int failures = _consecutiveBuildTimeouts.get();
        long uptime = _context.router().getUptime();

        // Check for common failure patterns
        if (failures > 8 && uptime > 10L * 60 * 1000) {
            if (_log.shouldInfo())
                _log.info("High tunnel failure rate detected for " + toString() +
                          ": " + failures + " consecutive failures" +
                          "\n* Consider checking network connectivity and peer selection");

            // Suggest configuration adjustments
            if (getSettings().getLength() > 3) {
                if (_log.shouldInfo())
                    _log.info("Consider reducing tunnel length for " + toString() +
                              " from " + getSettings().getLength() + " to improve reliability.");
            }
        }

        // Check for specific peer issues
        Set<Hash> failedPeers = new HashSet<>();
        for (int i = 0; i < cfg.getLength(); i++) {
            failedPeers.add(cfg.getPeer(i));
        }

        // Check if same peers appear in multiple failures
        if (failedPeers.size() < cfg.getLength() / 2) {
            if (_log.shouldInfo())
                _log.info("Repeated peer failures detected in " + toString() +
                          ". Consider reviewing peer selection criteria.");
        }
    }

    /**
     * <p>Description of the pool and its settings.
     * <p>
     * A client pool is named by its type and its destination: the direction of
     * a client pool is the direction of its tunnels, so the messages that act
     * on a tunnel say it there ({@link #tunnelDirection()}) and the prefix does not
     * repeat it. A message about the pool itself being short of tunnels names the
     * direction in its subject ({@link #thinPoolSubject()}) - there is no tunnel to
     * say it on. An exploratory pool has no destination to name, so its
     * direction is the only thing that tells its two pools apart, and it stays
     * in the prefix.
     *
     * @return the prefix every message about this pool leads with, never null
     * @since 0.9.72+ the nickname is no longer bracketed
     */
    @Override
    public String toString() {
        if (_settings.isExploratory()) {
            if (_settings.isInbound()) {return "Inbound exploratory pool";}
            else {return "Outbound exploratory pool";}
        } else {
            return poolPrefix(_settings.getDestinationNickname(), _settings.getDestination());
        }
    }

    /**
     * <p>The log prefix for a client pool: its destination nickname when it has
     * one, its destination hash otherwise.
     * <p>The nickname is deliberately not bracketed. Brackets in a log line are
     * reserved for hashes, and the console linkifier reads any bracketed
     * 8-character token as a lease set, so a nickname like {@code ZzzOTtra}
     * becomes a link to a destination that does not exist. The hash form is
     * bracketed because there the link is the right one.
     * <p>A nickname longer than what {@link PeerLogFormatter#nickname} allows is
     * cut, so a torrent client that names its pool after the torrent cannot
     * leave the sentence it is the subject of off the end of the line.
     *
     * @param nickname the client's destination nickname, or null
     * @param dest the client's destination hash, or null before it is known
     * @return the prefix, never null; "unknown destination" when neither name
     *         is known
     * @since 0.9.72+
     */
    static String poolPrefix(String nickname, Hash dest) {
        StringBuilder rv = new StringBuilder(32);
        rv.append("Client pool ");
        String nick = PeerLogFormatter.nickname(nickname);
        if (nick != null) {
            rv.append(fitNickname(nick));
        } else if (dest != null) {
            rv.append('[').append(dest.toShortBase32()).append(']');
        } else {
            rv.append("unknown destination");
        }
        return rv.toString();
    }

    /**
     * <p>Characters the pool prefix may hold - the log page, less the arrow and the
     * longest finding written after it with its measurements. The head is one
     * indivisible run: the packer moves a row's measurements onto continuation
     * lines but cannot break the subject, so a long nickname spends columns no
     * later row can get back.
     * <p>A nickname is free text the operator chose - a torrent client names its
     * pool after the torrent - and {@link PeerLogFormatter#nickname} allows 32
     * characters of it, which with the words that name the label is 44 columns of
     * subject on a 100-column page before a single word of the finding. The budget
     * leaves the widest finding this class writes its columns: {@code Pruned 9999
     * stale untested tunnels the test queue never reached} is 63, and the row's
     * measurements then pack beside or below it.
     */
    static final int POOL_LABEL_LIMIT = 100 - " -> ".length() - 63;

    /**
     * <p>What a cut nickname ends with, so a reader sees the name was shortened. It is
     * counted inside the nickname budget, not added to it.
     */
    private static final String TRUNCATION = "...";

    /**
     * <p>Characters the nickname part gets - the label budget less the words that
     * say what the label is.
     */
    static final int NICKNAME_LIMIT = POOL_LABEL_LIMIT - "Client pool ".length();

    /**
     * <p>A nickname over {@link #NICKNAME_LIMIT}, cut on the budget with
     * {@link #TRUNCATION} counted inside it.
     *
     * @param nick the nickname as the formatter returned it, never null
     * @return the nickname whole, or cut to the budget
     */
    static String fitNickname(String nick) {
        if (nick.length() <= NICKNAME_LIMIT) {return nick;}
        return nick.substring(0, NICKNAME_LIMIT - TRUNCATION.length()) + TRUNCATION;
    }

    /**
     * <p>The direction of this pool's tunnels, lower case, for the verb phrase of
     * a message whose prefix is {@link #toString()}. Empty for an exploratory
     * pool, whose prefix already carries it.
     *
     * @return "inbound " or "outbound ", or "" for an exploratory pool
     * @since 0.9.72+
     */
    String tunnelDirection() {
        return _settings.isExploratory() ? "" : (_settings.isInbound() ? "inbound " : "outbound ");
    }

    /**
     * <p>This pool named for the rows that report the pool itself short of tunnels,
     * with its direction when {@link #toString()} does not carry one.
     * <p>{@link #toString()} leaves the direction out of a client pool's name because
     * the messages that act on one of its tunnels name it there. That is the wrong
     * place for these rows: the shortfall belongs to one of the tunnel's two pools,
     * not to a tunnel, and the two pools go short for unrelated reasons - a LeaseSet
     * that will not publish empties the inbound pool while the outbound one stays
     * full. See {@link ThinPoolLogState#withDirection}.
     *
     * @return the pool name with {@code " inbound"} or {@code " outbound"} appended
     *         for a client pool, unchanged for an exploratory pool
     * @since 0.9.72+
     */
    private String thinPoolSubject() {
        return ThinPoolLogState.withDirection(toString(), !_settings.isExploratory(),
                                              _settings.isInbound());
    }

    /**
     * <p>Format a pool identity for log messages, combining nickname and truncated hash.
     * Format: "nickname/hash" if nickname set, or just "hash" if not.
     * Globally available helper for consistent log formatting across all tunnel pool code.
     *
     * @param settings the pool settings, for the nickname and destination hash
     * @return the nickname and truncated base32 hash, or the hash alone when unnamed
     * @since 0.9.70+
     */
    public static String formatPoolIdentity(TunnelPoolSettings settings) {
        String nickname = settings.getDestinationNickname();
        Hash dest = settings.getDestination();
        if (nickname != null) {
            return nickname + " / " + dest.toShortBase32();
        }
        return dest.toShortBase32();
    }

}
