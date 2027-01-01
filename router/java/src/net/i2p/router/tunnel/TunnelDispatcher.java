package net.i2p.router.tunnel;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterThrottleImpl;
import net.i2p.router.Service;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SyntheticREDQueue;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Handle the actual processing and forwarding of messages through the various tunnels.
 * Each tunnel role has its own <code>join</code> method, and that method wires up
 * one gateway, endpoint or hop and the chain of handlers that moves its messages.
 * The tables below are that mapping, one row per role, with each chain reading
 * left to right from where the message arrives to the pool it is handed to.
 * <table class="doc-table">
 * <caption>Tunnels this router builds</caption>
 * <thead>
 * <tr><th scope="col">Tunnel role</th><th scope="col">Built by</th><th scope="col">Gateway or endpoint</th><th scope="col">Handler chain</th></tr>
 * </thead>
 * <tbody>
 * <tr><td>Outbound gateway, more than zero hops</td><td>{@link #joinOutbound(TunnelCreatorConfig)}</td>
 * <td>{@link PumpedTunnelGateway}</td>
 * <td>{@link BatchedRouterPreprocessor} → {@link OutboundSender} →
 * {@link OutboundReceiver} → OutNetMessagePool</td></tr>
 * <tr><td>Outbound zero-hop gateway and endpoint</td><td>{@link #joinOutbound(TunnelCreatorConfig)}</td>
 * <td>{@link TunnelGatewayZeroHop}</td>
 * <td>{@link OutboundMessageDistributor} → OutNetMessagePool</td></tr>
 * <tr><td>Inbound endpoint, more than zero hops</td><td>{@link #joinInbound(TunnelCreatorConfig)}</td>
 * <td>{@link TunnelParticipant}</td>
 * <td>{@link FragmentHandler} → {@link InboundEndpointProcessor} →
 * {@link InboundMessageDistributor} → InNetMessagePool</td></tr>
 * <tr><td>Inbound zero-hop gateway and endpoint</td><td>{@link #joinInbound(TunnelCreatorConfig)}</td>
 * <td>{@link TunnelGatewayZeroHop}</td>
 * <td>{@link InboundMessageDistributor} → InNetMessagePool</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Tunnels this router only takes a hop in</caption>
 * <thead>
 * <tr><th scope="col">Tunnel role</th><th scope="col">Built by</th><th scope="col">Hop handler</th><th scope="col">Handler chain</th></tr>
 * </thead>
 * <tbody>
 * <tr><td>Participant, neither gateway nor endpoint</td><td>{@link #joinParticipant(HopConfig)}</td>
 * <td>{@link TunnelParticipant}</td>
 * <td>{@link HopProcessor} → OutNetMessagePool</td></tr>
 * <tr><td>Outbound endpoint, more than zero hops</td><td>{@link #joinOutboundEndpoint(HopConfig)}</td>
 * <td>{@link OutboundTunnelEndpoint}</td>
 * <td>{@link FragmentHandler} → {@link HopProcessor} →
 * {@link OutboundMessageDistributor} → OutNetMessagePool</td></tr>
 * <tr><td>Inbound gateway, more than zero hops</td><td>{@link #joinInboundGateway(HopConfig)}</td>
 * <td>{@link ThrottledPumpedTunnelGateway}</td>
 * <td>{@link BatchedRouterPreprocessor} → {@link InboundSender} →
 * {@link InboundGatewayReceiver} → OutNetMessagePool</td></tr>
 * </tbody>
 * </table>
 */
public class TunnelDispatcher implements Service {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the tunnel dispatcher. */
    private final Log _log;

    /** <p>Map of outbound gateways we created. */
    private final ConcurrentHashMap<TunnelId, TunnelGateway> _outboundGateways = new ConcurrentHashMap<>();

/**
 * <p>Whether an outbound gateway exists for the given TunnelId.
 * Lets callers avoid dispatching to a tunnel that is not ready yet.
 *
 * @param tid the tunnel ID
 * @return true if we currently have an outbound gateway for the given TunnelId.
 * @since 0.9.71+
 */
    public boolean hasOutboundGateway(TunnelId tid) {
        return _outboundGateways.containsKey(tid);
    }

    /** <p>Map of outbound endpoints we joined. */
    private final ConcurrentHashMap<TunnelId, OutboundTunnelEndpoint> _outboundEndpoints = new ConcurrentHashMap<>();

    /** <p>Map of tunnel participants (either IBEP or middle hop). */
    private final ConcurrentHashMap<TunnelId, TunnelParticipant> _participants = new ConcurrentHashMap<>();

    /** <p>Map of inbound gateways (IBGW or zero-hop tunnels). */
    private final ConcurrentHashMap<TunnelId, TunnelGateway> _inboundGateways = new ConcurrentHashMap<>();

    /** <p>Configurations for tunnels we are participating in but not creating. */
    private final ConcurrentHashMap<TunnelId, HopConfig> _participatingConfig = new ConcurrentHashMap<>();

    /** <p>Timestamp of the last expiration of a participating tunnel. */
    private volatile long _lastParticipatingExpiration;

/**
 * <p>Cached transit throttle factors, refreshed by
 * {@link #updateThrottleFactors} on the cleanup timer.
 *
 * @since 0.9.70+
 */
    private volatile float _transitThrottleFactor = 0.95f;
    /** <p>Throttle applied to inbound transit bandwidth. */
    private volatile float _inboundTransitThrottleFactor = 0.0f;

    /**
     * <p>Tuned transit throttle factor, -1.0 = use router config.
     * Set by the Tuner when autotuning {@code router.transitThrottleFactor}.
     * @since 0.9.71+
     */
    private static volatile float _tunedTransitThrottleFactor = -1.0f;

    /**
     * <p>Set the transit throttle factor (called by Tuner).
     * @param f the transit throttle factor
     * @since 0.9.71+
     */
    public static void setTransitThrottleFactor(float f) { _tunedTransitThrottleFactor = f; }

    /**
     * <p>The transit throttle factor in effect, tuned value if set else config.
     * @param ctx the router context
     * @param def fallback when neither tuned nor configured (0.95f outbound, 0.0f inbound)
     * @return the transit throttle factor
     * @since 0.9.71+
     */
    public static float getTransitThrottleFactor(RouterContext ctx, float def) {
        float t = _tunedTransitThrottleFactor;
        if (t >= 0.0f) return t;
        String p = ctx.getProperty("router.transitThrottleFactor");
        if (p != null) {
            try { return Float.parseFloat(p); } catch (NumberFormatException nfe) { /* use default */ }
        }
        return def;
    }

    /** <p>Tuner override for the per tunnel bandwidth divisor. */
    private static volatile int _tunedPerTunnelBweDivisor = -1;

    /**
     * <p>Set the per-tunnel bandwidth divisor (called by Tuner).
     * @param div the per-tunnel bandwidth divisor
     * @since 0.9.71+
     */
    public static void setPerTunnelBweDivisor(int div) { _tunedPerTunnelBweDivisor = div; }

    /**
     * <p>The per-tunnel bandwidth divisor in effect, tuned value if set else
     * {@code router.tunnel.perTunnelBweDivisor} config, else the derived
     * default of min(max tunnels, 100).
     * @param ctx the router context
     * @return the per-tunnel bandwidth divisor
     * @since 0.9.71+
     */
    public static int getPerTunnelBweDivisor(RouterContext ctx) {
        int tuned = _tunedPerTunnelBweDivisor;
        if (tuned > 0) return tuned;
        int configured = ctx.getProperty("router.tunnel.perTunnelBweDivisor", 0);
        if (configured > 0) return configured;
        int maxTunnels = ctx.getProperty(RouterThrottleImpl.PROP_MAX_TUNNELS,
                                        RouterThrottleImpl.defaultMaxTunnels);
        return Math.min(maxTunnels, 100);
    }

    /** <p>Validator used for tunnel IVs. */
    private BloomFilterIVValidator _validator;

/**
 * <p>Cached handles for the three per-transit-message counters reported by
 * {@link #dispatch(TunnelDataMessage, Hash)} and
 * {@link #dispatch(TunnelGatewayMessage)}.
 * <p>These cannot be batched: N calls of {@code addRateData(name, 1)} give a
 * period total of N <em>and</em> an event count of N, and both are read —
 * {@code GraphListener} stores the count when total equals count, and the
 * Tuner reads {@code Rate.getLastEventCount()} directly. Batching would keep
 * the plotted value right and drop the count to one per flush.
 * <p>What they do not need is the string-keyed map lookup and log-level check
 * on every call. Resolved after {@link #initializeStats} so the handles can
 * only ever alias an already-registered stat.
 *
 * @since 0.9.71+
 */
    private final RateStat _dispatchParticipantStat;
    /**
     * <p>Stat for messages we process as a tunnel participant.
     *
     * @see #_dispatchParticipantStat
     */
    private final RateStat _dispatchEndpointStat;
    /**
     * <p>Stat for messages we process as a tunnel endpoint.
     *
     * @see #_dispatchParticipantStat
     */
    private final RateStat _dispatchInboundStat;

    /**
     * <p>The tunnel IV validator, so the Tuner can retune its size. Null before
     * setup and after shutdown.
     *
     * @return the validator, or null
     * @since 0.9.71+
     */
    public BloomFilterIVValidator getIVValidator() { return _validator; }

    /** <p>Job to expire tunnels we are participating in. */
    private final LeaveTunnel _leaveJob;

    /** <p>Pumper used to drive tunnel message processing. */
    private final TunnelGatewayPumper _pumper;

    /** <p>Recently expired tunnel IDs to suppress warnings. */
    private final ConcurrentHashMap<TunnelId, Long> _recentlyExpired = new ConcurrentHashMap<>();

    /** <p>Time window (in ms) for suppressing warnings on recently expired tunnels. */
    private static final long RECENT_EXPIRY_WINDOW_MS = 5_000;

    /** <p>Base interval for periodic cleanup of expired tunnels. */
    private static final long CLEANUP_INTERVAL_MIN = 5 * 60 * 1000L;

    /** <p>Max interval for cleanup when few tunnels. */
    private static final long CLEANUP_INTERVAL_MAX = 10 * 60 * 1000L;

    /** <p>Tunnel count thresholds for scaling cleanup interval. */
    private static final int CLEANUP_THRESHOLD_HIGH = 2000;
    /** <p>Job queue depth treated as medium stress. */
    private static final int CLEANUP_THRESHOLD_MED = 1000;

    /** <p>Fudge factor for tunnel expiration check - simplifies complex calculation. */
    private static final long TUNNEL_EXPIRY_FUDGE = (3 * Router.CLOCK_FUDGE_FACTOR / 2) + 1000;

    /** <p>Configs currently being removed - prevents duplicate removal calls. */
    private final Set<HopConfig> _configsBeingRemoved = ConcurrentHashMap.newKeySet();

    /**
     * <p>Location in the tunnel for RED (Random Early Discard) logic.
     * Determines which throttle factor and bandwidth estimator to apply.
     */
    public enum Location {
        /** <p>Outbound endpoint. */
        OBEP,
        /** <p>Transit (middle) hop. */
        PARTICIPANT,
        /** <p>Inbound gateway. */
        IBGW;

        /**
         * <p>The role in words, for a log reader with no source open. The enum
         * names are shorthand that reads as jargon mid-sentence.
         *
         * @return "outbound endpoint", "transit hop" or "inbound gateway"
         * @since 0.9.72+
         */
        String describe() {
            switch (this) {
                case OBEP: return "outbound endpoint";
                case IBGW: return "inbound gateway";
                default: return "transit hop";
            }
        }
    }

    /** <p>Rate stat periods for the tunnel statistics. */
    private static final long[] RATES = { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /** <p>Lock used when joining tunnels as participant, endpoint, or gateway. */
    private final Object _joinParticipantLock = new Object();

    /** <p>Total bandwidth allocated for participating tunnels. */
    private final AtomicInteger _allocatedBW = new AtomicInteger();

    /** <p>High for now, just to prevent long-lived-message attacks. */
    private static final long MAX_FUTURE_EXPIRATION = 3 * 60 * 1000L + Router.CLOCK_FUDGE_FACTOR;

    /**
     * <p>Creates a new instance of TunnelDispatcher.
     *
     * @param ctx the router context
     */
    public TunnelDispatcher(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(TunnelDispatcher.class);
        _pumper = new TunnelGatewayPumper(ctx);
        _leaveJob = new LeaveTunnel(ctx);

        // Cache throttle factors from properties
        updateThrottleFactors();

        // Initialize stats
        initializeStats();

        // Hot-path handles, resolved once the stats above exist
        StatManager sm = ctx.statManager();
        _dispatchParticipantStat = sm.getOrCreateRateStat("tunnel.dispatchParticipant",
                "Messages we sent through a tunnel we are participating in",
                "Tunnels [Participating]", RATES);
        _dispatchEndpointStat = sm.getOrCreateRateStat("tunnel.dispatchEndpoint",
                "Messages received as Outbound Endpoint of a tunnel",
                "Tunnels [Participating]", RATES);
        _dispatchInboundStat = sm.getOrCreateRateStat("tunnel.dispatchInbound",
                "Messages we sent through our Tunnel Gateway",
                "Tunnels [Participating]", RATES);

        // Schedule periodic cleanup for expired tunnels
        new PeriodicCleanup().schedule(getCleanupInterval());
    }

    /**
     * <p>The cleanup interval scaled to the tunnel count.
     * More tunnels = more frequent cleanup.
     *
     * @return cleanup interval in milliseconds
     */
    private long getCleanupInterval() {
        int count = getParticipatingCount();
        if (count > CLEANUP_THRESHOLD_HIGH) {return CLEANUP_INTERVAL_MIN;}           // 2000+: 5 min
        else if (count > CLEANUP_THRESHOLD_MED) {return CLEANUP_INTERVAL_MIN * 2;}  // 1000-2000: 10 min
        else {return CLEANUP_INTERVAL_MAX;}                                          // <1000: 10 min
    }

    /**
     * <p>Periodic cleanup task to remove expired tunnels from all maps.
     * This is a safety net in case LeaveTunnel job fails to remove them.
     */
    private class PeriodicCleanup extends SimpleTimer2.TimedEvent {
        /** <p>Schedule the first cleanup pass. */
        public PeriodicCleanup() { super(_context.simpleTimer2()); }
        /** <p>Run cleanup and reschedule. */
        public void timeReached() {
            updateThrottleFactors();
            cleanupExpiredTunnels();
            logTransitSummary();
            schedule(getCleanupInterval());
        }
    }

    /** <p>Tunnel joins since the last stats log, a transit pool trend counter. */
    private final AtomicLong _joinsSinceLast = new AtomicLong();
    /** <p>Tunnel expirations since the last stats log. */
    private final AtomicLong _expiresSinceLast = new AtomicLong();

/**
 * <p>Per-minute transit pool summary, so a transition from growth to decline
 * is visible in the log trace without the stats graphing framework.
 */
    private void logTransitSummary() {
        long joins = _joinsSinceLast.getAndSet(0);
        long expires = _expiresSinceLast.getAndSet(0);
        int count = getParticipatingCount();
        if (_log.shouldInfo()) {
            _log.info("[transit] Pool summary -> " + (joins < expires ? "Declining" : "Growing")
                      + "\n* Tunnels: " + count + " * Joins: " + joins + " * Expires: " + expires);
        }
    }

    /**
     * <p>Clean up expired tunnels from all dispatcher maps.
     * This is a defensive measure to remove tunnels that may have been orphaned
     * due to race conditions or missed expirations.
     * <p>
     * Package-visible for tests, so the sweep can be driven without waiting on
     * the periodic timer.
     * @return number of tunnels cleaned up
     */
    int cleanupExpiredTunnels() {
        int cleaned = 0;
        long now = _context.clock().now();
        // Remove tunnels that have passed expiration + fudge
        long cutoff = now;

        // Clean up _participatingConfig - remove tunnels that have expired
        Iterator<Map.Entry<TunnelId, HopConfig>> pcit = _participatingConfig.entrySet().iterator();
        while (pcit.hasNext()) {
            Map.Entry<TunnelId, HopConfig> entry = pcit.next();
            HopConfig cfg = entry.getValue();
            if (cfg != null) {
                // Remove if expiration + fudge has passed
                if (cfg.getExpiration() + TUNNEL_EXPIRY_FUDGE < cutoff) {
                    // Go through remove(), the single owner of the allocated
                    // bandwidth accounting and of the duplicate-removal guard.
                    // Dropping the map entries by hand here left the tunnel's
                    // bandwidth counted as allocated for the rest of the run,
                    // and left _lastParticipatingExpiration pointing at a tunnel
                    // that no longer exists.
                    remove(cfg);
                    cleaned++;
                    if (_log.shouldDebug()) {
                        _log.debug("Periodic cleanup removed expired participating tunnel: " + entry.getKey());
                    }
                }
            }
        }

        // Clean up _outboundEndpoints - remove expired endpoints
        Iterator<Map.Entry<TunnelId, OutboundTunnelEndpoint>> oeit = _outboundEndpoints.entrySet().iterator();
        while (oeit.hasNext()) {
            Map.Entry<TunnelId, OutboundTunnelEndpoint> entry = oeit.next();
            HopConfig hopCfg = _participatingConfig.get(entry.getKey());
            if (hopCfg == null || hopCfg.getExpiration() < cutoff) {
                oeit.remove();
                cleaned++;
            }
        }

        // Clean up _inboundGateways - remove expired or orphaned gateways
        Iterator<Map.Entry<TunnelId, TunnelGateway>> ibit = _inboundGateways.entrySet().iterator();
        while (ibit.hasNext()) {
            Map.Entry<TunnelId, TunnelGateway> entry = ibit.next();
            HopConfig hopCfg = _participatingConfig.get(entry.getKey());
            boolean shouldRemove = false;
            if (hopCfg == null) {
                shouldRemove = true;  // Orphaned - no config
            } else if (hopCfg.getExpiration() < cutoff) {
                shouldRemove = true;  // Expired
            }
            if (shouldRemove) {
                ibit.remove();
                cleaned++;
            }
        }

        // Clean up _participants - remove participants with expired tunnels.
        // Middle participants are in both _participants and _participatingConfig.
        // IB endpoints (joinInbound) are only in _participants — check via
        // TunnelParticipant.getExpiration() to avoid leaking them on expiry.
        Iterator<Map.Entry<TunnelId, TunnelParticipant>> partit = _participants.entrySet().iterator();
        while (partit.hasNext()) {
            Map.Entry<TunnelId, TunnelParticipant> entry = partit.next();
            HopConfig hopCfg = _participatingConfig.get(entry.getKey());
            if (hopCfg != null) {
                if (hopCfg.getExpiration() < cutoff) {
                    partit.remove();
                    cleaned++;
                }
            } else {
                TunnelParticipant tp = entry.getValue();
                long tpExp = tp.getExpiration();
                if (tpExp >= 0 && tpExp + TUNNEL_EXPIRY_FUDGE < cutoff) {
                    partit.remove();
                    cleaned++;
                }
            }
        }

        // Clean up _recentlyExpired - remove old entries
        int prevSize = _recentlyExpired.size();
        _recentlyExpired.entrySet().removeIf(e -> e.getValue() < now - RECENT_EXPIRY_WINDOW_MS);
        int cleanedRecently = prevSize - _recentlyExpired.size();
        cleaned += cleanedRecently;

        // Recompute the expiration max and prune orphans in the same walk
        pruneExpirationQueue();

        if (cleaned > 0 && _log.shouldInfo()) {
            _log.info("Periodic cleanup removed " + cleaned + " tunnels (recentlyExpired: " + cleanedRecently + ")");
        }
        // Record net churn: +joined (recorded at join time) minus -expired here.
        if (cleaned > 0) {
            _context.statManager().addRateData("tunnel.participatingTunnelChurn", -cleaned);
            _expiresSinceLast.addAndGet(cleaned);
        }
        return cleaned;
    }

/**
 * <p>Single pass over the expiration queue that both recomputes
 * {@link #_lastParticipatingExpiration} and drops entries the maps no
 * longer hold.
 * <p>Ordering is deliberate: the running maximum is folded in <em>before</em>
 * the orphan test, so a pruned entry still contributes to the maximum and
 * {@link #remove(HopConfig)} still compares against the same value it always
 * did.
 *
 * @return number of orphaned entries pruned
 * @since 0.9.71+
 */
    private int pruneExpirationQueue() {
        int fixed = 0;
        long maxExp = -1;

        Iterator<HopConfig> qit = _leaveJob.getConfigs().iterator();
        while (qit.hasNext()) {
            HopConfig cfg = qit.next();
            long exp = cfg.getExpiration();
            if (exp > maxExp) {
                maxExp = exp;
            }
            TunnelId recvId = cfg.getReceiveTunnel();
            if (recvId == null || _participatingConfig.get(recvId) == null) {
                // Tunnel in queue but not in maps - remove from queue
                qit.remove();
                fixed++;
                if (_log.shouldDebug()) {
                    _log.debug("Removed orphaned tunnel from expiration queue: " + recvId);
                }
            }
        }
        _lastParticipatingExpiration = maxExp;

        if (fixed > 0 && _log.shouldInfo()) {
            _log.info("Queue/map consistency check fixed " + fixed + " inconsistencies");
        }
        return fixed;
    }

    /**
     * <p>Initializes all stats tracked by this class.
     */
    private void initializeStats() {
        _context.statManager().createRequiredRateStat("tunnel.participatingTunnels", "Tunnels routed for others", "Tunnels [Participating]", RATES);
        // Net churn of participating (transit) tunnels: +1 when a transit tunnel is
        // joined, -1 when one expires/is removed. A sustained negative rate signals
        // tunnels expiring faster than they are rebuilt (collapse), distinct from
        // load-driven rejection.
        _context.statManager().createRequiredRateStat("tunnel.participatingTunnelChurn", "Net churn of transit tunnels (join-expire)", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.dispatchOutboundPeer", "Outbound messages targeting a peer", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.dispatchOutboundTunnel", "Outbound messages targeting a tunnel", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.dispatchInbound", "Messages we sent through our Tunnel Gateway", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.dispatchParticipant", "Messages we sent through a tunnel we are participating in", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.dispatchEndpoint", "Messages received as Outbound Endpoint of a tunnel", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinOutboundGateway", "Tunnels joined as Outbound Gateway", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.cache.outboundGateways", "Outbound gateway cache size", "Tunnels [Memory]", RATES);
        _context.statManager().createRateStat("tunnel.cache.outboundEndpoints", "Outbound endpoint cache size", "Tunnels [Memory]", RATES);
        _context.statManager().createRateStat("tunnel.cache.participants", "Participant cache size", "Tunnels [Memory]", RATES);
        _context.statManager().createRateStat("tunnel.cache.inboundGateways", "Inbound gateway cache size", "Tunnels [Memory]", RATES);
        _context.statManager().createRateStat("tunnel.cache.participatingConfig", "Participating config cache size", "Tunnels [Memory]", RATES);
        _context.statManager().createRateStat("tunnel.joinOutboundGatewayZeroHop", "Zero hop tunnels joined as Outbound Gateway", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinInboundEndpoint", "Tunnels joined as Inbound Endpoint", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinInboundEndpointZeroHop", "Zero hop tunnels joined as Inbound Endpoint", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinParticipant", "Tunnels joined as participant", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinOutboundEndpoint", "Tunnels joined as Outbound Endpoint", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.joinInboundGateway", "Tunnels joined as Inbound Gateway", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participating InBps", "In (B/s) for Participating tunnels", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participating OutBps", "Out (B/s) for Participating tunnels", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participatingMessageDropped", "Dropped participating messages (share limit exceeded)", "Tunnels [Participating]", RATES);
        _context.statManager().createRateStat("tunnel.participatingInboundMessageDropped", "Dropped inbound participating messages (share limit exceeded)", "Tunnels [Participating]", RATES);
        // The same two drops in bytes. The counts cannot price a drop: the share
        // limiter decides on the message's length, so what it gives up is a number
        // of bytes, and the bandwidth page reports that as transit traffic we were
        // asked to carry and declined.
        _context.statManager().createRequiredRateStat("tunnel.participatingBytesDropped", "Bytes of dropped participating messages (share limit exceeded)", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participatingInboundBytesDropped", "Bytes of dropped inbound participating messages (share limit exceeded)", "Tunnels [Participating]", RATES);
        // Measured transit bytes, in and out, counted at the hop that handled them.
        // The two "InBps"/"OutBps" stats above are synthesised from message counts
        // times 1024 and have been since 0.9.12; these are the real sizes, and the
        // console has offered graph metadata for these two names for longer than
        // they have had a producer.
        _context.statManager().createRequiredRateStat("tunnel.participatingBytesIn", "Bytes received on participating tunnels (bytes)", "Tunnels [Participating]", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participatingBytesOut", "Bytes sent on participating tunnels (bytes)", "Tunnels [Participating]", RATES);
        // emitted by InboundMessageDistributor when a peer nests garlic past MAX_CLOVE_DEPTH
        _context.statManager().createRateStat("tunnel.dropDeepGarlicClove", "Garlic cloves dropped for nesting depth", "Tunnels", RATES);
        _context.statManager().createRequiredRateStat("tunnel.participatingMessageCount", "Total 1KB participating messages", "Tunnels [Participating]", RATES);
        // 10m period used for tunnel capacity planning (smoother average than 1m)
        _context.statManager().createRequiredRateStat("tunnel.participatingMessageCountAvgPerTunnel", "Estimated participating messages per tunnel lifetime", "Tunnels [Participating]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES });
        _context.statManager().createRateStat("tunnel.ownedMessageCount", "Messages sent through a tunnel we created", "Tunnels", RATES);
        // Both failure counters are required, not plain: createRateStat() is a
        // no-op unless stat.full is set and its default is false, so on a stock
        // router a tunnel that lost messages would report nothing at all.
        _context.statManager().createRequiredRateStat("tunnel.failedCompletelyMessages", "Messages sent through a prematurely failed tunnel", "Tunnels", RATES);
        // Removed: tunnel.failedPartially (no emission). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
        // The name remove() actually emits is tunnel.failedPartiallyMessages, and
        // it was written without ever being declared, so the same silence carried
        // over under the new name: a tunnel we created that lost messages without
        // failing outright counted nothing.
        _context.statManager().createRequiredRateStat("tunnel.failedPartiallyMessages",
                "Messages sent through a tunnel we created that lost messages without failing (messages)",
                "Tunnels", RATES);
        _context.statManager().createRequiredRateStat("tunnel.firstHopSendFailure",
                "Spaced send failures to the first hop of an outbound tunnel", "Tunnels", RATES);
        BatchedPreprocessor.registerStats(_context.statManager(), RATES);
        registerDistributorStats(_context.statManager(), RATES);
        registerFragmentStats(_context.statManager());
    }

/**
 * <p>Declare the counters written by the message distributors and receivers -
 * {@link InboundGatewayReceiver}, {@link OutboundReceiver},
 * {@link TunnelParticipant}, {@link OutboundMessageDistributor},
 * {@link InboundMessageDistributor} and {@link OutboundTunnelEndpoint}. Each of
 * those classes carries a comment saying its stat declarations live here, and
 * until now none of them were here, so every one of those writes went to a name
 * StatManager had never created and was discarded.
 * <p>
 * The four <code>LookupSuccess</code> counters are outcome markers, not counts:
 * a 1 means the next-hop RouterInfo was found and the message was sent, a 0
 * means it was not, so the stat's average is the hit ratio of that path and a
 * falling one is a NetDb problem behind a tunnel that looks healthy. The rest
 * count messages dropped or forwarded.
 * <p>
 * Declared as required, like the fragment counters: {@code createRateStat()} is
 * a no-op unless <code>stat.full</code> is set and its default is false, so a
 * plain declaration would leave these dark on a stock router.
 * <p>
 * Package-visible and static so a unit test can assert the registration without
 * standing up a whole router.
 *
 * @param sm the stat manager to declare into
 * @param periods the rate periods to record on
 * @since 0.9.72+
 */
static void registerDistributorStats(StatManager sm, long[] periods) {
    sm.createRequiredRateStat("tunnel.inboundLookupSuccess",
            "Inbound gateway next-hop lookup (1 found, 0 missing)", "Tunnels", periods);
    sm.createRequiredRateStat("tunnel.outboundLookupSuccess",
            "Outbound gateway first-hop lookup (1 found, 0 missing)", "Tunnels", periods);
    sm.createRequiredRateStat("tunnel.participantLookupSuccess",
            "Transit tunnel next-hop lookup (1 found, 0 missing)", "Tunnels", periods);
    sm.createRequiredRateStat("tunnel.distributeLookupSuccess",
            "RouterInfo lookup behind an I2NP dispatch (1 found, 0 missing)", "Tunnels", periods);
    // emitted by OutboundMessageDistributor when the new-connection throttle refuses a target
    sm.createRequiredRateStat("tunnel.dropAtOBEP",
            "I2NP messages dropped at the outbound endpoint (messages)", "Tunnels", periods);
    // emitted by InboundMessageDistributor for a DatabaseStore reply token arriving down a
    // tunnel that cannot carry the answer back; the event duration is the message type
    sm.createRequiredRateStat("tunnel.dropDangerousClientTunnelMessage",
            "Messages dropped down a client tunnel for a reply token they cannot answer (messages)",
            "Tunnels", periods);
    sm.createRequiredRateStat("tunnel.dropDangerousExplTunnelMessage",
            "Messages dropped down an exploratory tunnel for a reply token they cannot answer (messages)",
            "Tunnels", periods);
    // emitted by InboundMessageDistributor for the data message a load test is carried in
    sm.createRequiredRateStat("tunnel.handleLoadClove",
            "Load-test data messages received as cloves (messages)", "Tunnels", periods);
    // emitted by OutboundTunnelEndpoint when it forwards a RouterInfo store it was asked to relay
    sm.createRequiredRateStat("tunnel.outboundTunnelEndpointFwdRIDSM",
            "RouterInfo store messages forwarded by an outbound endpoint (messages)", "Tunnels", periods);
}

/**
 * <p>Declare the rate stats emitted by {@link FragmentHandler} on the endpoint
 * side. They must be declared as <em>required</em>: {@code createRateStat} is
 * a no-op unless {@code stat.full} is set, and StatManager discards
 * {@code addRateData} for an unregistered stat, so these failure and abuse
 * signals would silently never appear in the default configuration.
 * <p>Package-visible and static so a unit test can assert the registration
 * without standing up a whole router.
 *
 * @param sm the stat manager to declare into
 * @since 0.9.71+
 */
    static void registerFragmentStats(StatManager sm) {
        sm.createRequiredRateStat("tunnel.corruptMessage", "Corrupt or unverifiable I2NP messages", "Tunnels", RATES);
        sm.createRequiredRateStat("tunnel.smallFragments", "Excess padding bytes seen in small fragments", "Tunnels", RATES);
        sm.createRequiredRateStat("tunnel.fullFragments", "Maximum-size fragments received", "Tunnels", RATES);
        sm.createRequiredRateStat("tunnel.fragmentedComplete", "Fragmented messages successfully reassembled", "Tunnels", RATES);
        sm.createRequiredRateStat("tunnel.fragmentedDropped", "Incomplete fragmented messages dropped", "Tunnels", RATES);
        // Reassembly is capped, so a nonzero rate here is the signal that the
        // cap is being hit: either fragmentation churn or a flood of
        // never-completed messages holding map slots.
        sm.createRequiredRateStat("tunnel.fragmentMapFull", "New fragmented messages dropped (reassembly map at cap)", "Tunnels", RATES);
    }

    /**
     * <p>Create a preprocessor for an inbound tunnel gateway.
     *
     * @param cfg the hop configuration for the inbound gateway
     * @return a preprocessor batching the gateway's outbound sends
     */
    private TunnelGateway.QueuePreprocessor createPreprocessor(HopConfig cfg) {
        return new BatchedRouterPreprocessor(_context, cfg);
    }

    /**
     * <p>Create a preprocessor for an outbound tunnel gateway.
     *
     * @param cfg the tunnel creator configuration for the outbound gateway
     * @return a preprocessor batching the gateway's outbound sends
     */
    private TunnelGateway.QueuePreprocessor createPreprocessor(TunnelCreatorConfig cfg) {
        return new BatchedRouterPreprocessor(_context, cfg);
    }

    /**
     * <p>Returns the timestamp of the last participating tunnel expiration.
     *
     * @return last expiration in milliseconds since epoch, or -1 if none
     */
    public long getLastParticipatingExpiration() {
        return _lastParticipatingExpiration;
    }

    /**
     * <p>Update the last participating expiration to reflect the maximum
     * expiration of all tunnels in the queue.
     */
    private void updateLastParticipatingExpiration() {
        long maxExp = -1;
        for (HopConfig cfg : _leaveJob.getConfigs()) {
            long exp = cfg.getExpiration();
            if (exp > maxExp) {
                maxExp = exp;
            }
        }
        _lastParticipatingExpiration = maxExp;
    }

    /**
     * <p>We are the outbound gateway - we created this tunnel.
     *
     * @param cfg config for the outbound tunnel we created
     * @return true if successful, false if tunnel ID is a duplicate
     */
    public boolean joinOutbound(TunnelCreatorConfig cfg) {
        if (_log.shouldInfo())
            _log.info("Outbound gateway built successfully: " + cfg.toShortString());

        TunnelGateway gw;
        if (cfg.getLength() > 1) {
            TunnelGateway.QueuePreprocessor preproc = createPreprocessor(cfg);
            TunnelGateway.Sender sender = new OutboundSender(_context, cfg);
            TunnelGateway.Receiver receiver = new OutboundReceiver(_context, cfg);
            gw = new PumpedTunnelGateway(_context, preproc, sender, receiver, _pumper);
        } else {
            gw = new TunnelGatewayZeroHop(_context, cfg);
        }

        TunnelId outId = cfg.getConfig(0).getSendTunnel();
        if (_outboundGateways.putIfAbsent(outId, gw) != null)
            return false;

        if (cfg.getLength() > 1) {
            _context.statManager().addRateData("tunnel.joinOutboundGateway", 1);
            _context.messageHistory().tunnelJoined("outbound", cfg);
        } else {
            _context.statManager().addRateData("tunnel.joinOutboundGatewayZeroHop", 1);
            _context.messageHistory().tunnelJoined("outboundZeroHop", cfg);
        }

        return true;
    }

    /**
     * <p>We are the inbound endpoint - we created this tunnel.
     *
     * @param cfg config for the inbound tunnel we created
     * @return true if successful, false if tunnel ID is a duplicate
     */
    public synchronized boolean joinInbound(TunnelCreatorConfig cfg) {
        if (_log.shouldInfo())
            _log.info("Inbound endpoint built successfully " + cfg.toShortString());

        if (cfg.getLength() > 1) {
            TunnelParticipant participant = new TunnelParticipant(_context, new InboundEndpointProcessor(_context, cfg, _validator));
            TunnelId recvId = cfg.getConfig(cfg.getLength() - 1).getReceiveTunnel();
            if (_participants.putIfAbsent(recvId, participant) != null)
                return false;
            _context.statManager().addRateData("tunnel.joinInboundEndpoint", 1);
            _context.messageHistory().tunnelJoined("inboundEndpoint", cfg);
        } else {
            TunnelGatewayZeroHop gw = new TunnelGatewayZeroHop(_context, cfg);
            TunnelId recvId = cfg.getConfig(0).getReceiveTunnel();
            if (_inboundGateways.putIfAbsent(recvId, gw) != null)
                return false;
            _context.statManager().addRateData("tunnel.joinInboundEndpointZeroHop", 1);
            _context.messageHistory().tunnelJoined("inboundEndpointZeroHop", cfg);
        }
        return true;
    }

    /**
     * <p>We are a participant in this tunnel, but not as the endpoint or gateway.
     *
     * @param cfg config for the tunnel we're joining as participant
     * @return true if successful, false if tunnel ID is a duplicate
     */
    public boolean joinParticipant(HopConfig cfg) {
        if (_log.shouldInfo()) {
            _log.info("Joining tunnel as participant " + cfg.toShortString());
        }
        TunnelId recvId = cfg.getReceiveTunnel();
        TunnelParticipant participant = new TunnelParticipant(_context, cfg, new HopProcessor(_context, cfg, _validator));

        synchronized (_joinParticipantLock) {
            if (_participatingConfig.putIfAbsent(recvId, cfg) != null)
                return false;
            if (_participants.putIfAbsent(recvId, participant) != null) {
                _participatingConfig.remove(recvId);
                return false;
            }
        }

        _context.messageHistory().tunnelJoined("participant", cfg);
        _context.statManager().addRateData("tunnel.joinParticipant", 1);
        _context.statManager().addRateData("tunnel.participatingTunnelChurn", 1);
        _joinsSinceLast.incrementAndGet();

        if (cfg.getExpiration() > _lastParticipatingExpiration)
            _lastParticipatingExpiration = cfg.getExpiration();

        _leaveJob.add(cfg);
        _allocatedBW.addAndGet(cfg.getAllocatedBW());

        return true;
    }

    /**
     * <p>We are the outbound endpoint in this tunnel, and did not create it.
     *
     * @param cfg config for the tunnel we're joining as outbound endpoint
     * @return true if successful, false if tunnel ID is a duplicate
     */
    public boolean joinOutboundEndpoint(HopConfig cfg) {
        if (_log.shouldInfo())
            _log.info("Joining tunnel as outbound endpoint " + cfg.toShortString());
        TunnelId recvId = cfg.getReceiveTunnel();
        OutboundTunnelEndpoint endpoint = new OutboundTunnelEndpoint(_context, cfg, new HopProcessor(_context, cfg, _validator));

        synchronized (_joinParticipantLock) {
            if (_participatingConfig.putIfAbsent(recvId, cfg) != null)
                return false;
            if (_outboundEndpoints.putIfAbsent(recvId, endpoint) != null) {
                _participatingConfig.remove(recvId);
                return false;
            }
        }

        _context.messageHistory().tunnelJoined("outboundEndpoint", cfg);
        _context.statManager().addRateData("tunnel.joinOutboundEndpoint", 1);

        if (cfg.getExpiration() > _lastParticipatingExpiration)
            _lastParticipatingExpiration = cfg.getExpiration();

        _leaveJob.add(cfg);
        _allocatedBW.addAndGet(cfg.getAllocatedBW());

        return true;
    }

    /**
     * <p>We are the inbound gateway in this tunnel, and did not create it.
     *
     * @param cfg config for the tunnel we're joining as inbound gateway
     * @return true if successful, false if tunnel ID is a duplicate
     */
    public boolean joinInboundGateway(HopConfig cfg) {
        if (_log.shouldInfo())
            _log.info("Joining tunnel as inbound gateway " + cfg.toShortString());
        TunnelGateway.QueuePreprocessor preproc = createPreprocessor(cfg);
        TunnelGateway.Sender sender = new InboundSender(_context, cfg);
        TunnelGateway.Receiver receiver = new InboundGatewayReceiver(_context, cfg);
        TunnelGateway gw = new ThrottledPumpedTunnelGateway(_context, preproc, sender, receiver, _pumper, cfg);
        TunnelId recvId = cfg.getReceiveTunnel();

        synchronized (_joinParticipantLock) {
            if (_participatingConfig.putIfAbsent(recvId, cfg) != null)
                return false;
            if (_inboundGateways.putIfAbsent(recvId, gw) != null) {
                _participatingConfig.remove(recvId);
                return false;
            }
        }

        _context.messageHistory().tunnelJoined("inboundGateway", cfg);
        _context.statManager().addRateData("tunnel.joinInboundGateway", 1);

        if (cfg.getExpiration() > _lastParticipatingExpiration)
            _lastParticipatingExpiration = cfg.getExpiration();

        _leaveJob.add(cfg);
        _allocatedBW.addAndGet(cfg.getAllocatedBW());

        return true;
    }

    /**
     * <p>The total bandwidth allocated for participating tunnels.
     * @return the allocated b w
     */
    public int getAllocatedBW() {
        return _allocatedBW.get();
    }

    /**
     * <p>The number of participating tunnels.
     * @return the participating count
     */
    public int getParticipatingCount() {
        return _participatingConfig.size();
    }

    /**
     * <p>A random send tunnel ID that isn't a duplicate.
     * @return the new o b g w i d
     */
    public TunnelId getNewOBGWID() {
        long id;
        TunnelId rv;
        do {
            id = 1 + _context.random().nextLong(TunnelId.MAX_ID_VALUE);
            rv = new TunnelId(id);
        } while (_outboundGateways.containsKey(rv));
        return rv;
    }

    /**
     * <p>A random receive tunnel ID that isn't a duplicate.
     * @return the new i b e p i d
     */
    public TunnelId getNewIBEPID() {
        long id;
        TunnelId rv;
        do {
            id = 1 + _context.random().nextLong(TunnelId.MAX_ID_VALUE);
            rv = new TunnelId(id);
        } while (_participants.containsKey(rv));
        return rv;
    }

    /**
     * <p>A random receive tunnel ID that isn't a duplicate (zero hop).
     * @return the new i b zero hop i d
     */
    public TunnelId getNewIBZeroHopID() {
        long id;
        TunnelId rv;
        do {
            id = 1 + _context.random().nextLong(TunnelId.MAX_ID_VALUE);
            rv = new TunnelId(id);
        } while (_inboundGateways.containsKey(rv));
        return rv;
    }

    /**
     * <p>Remove a tunnel we created.
     *
     * @param cfg the tunnel being dropped, whose direction picks the outbound
     * gateway or inbound participant map it is removed from, and
     * whose message and failure counts are recorded in the stats
     */
    public void remove(TunnelCreatorConfig cfg) {
        if (cfg.isInbound()) {
            TunnelId recvId = cfg.getConfig(cfg.getLength() - 1).getReceiveTunnel();
            if (_log.shouldInfo())
                _log.info("Removing our own inbound tunnel: " + cfg.toShortString());
            TunnelParticipant participant = _participants.remove(recvId);
            if (participant == null) {
                _inboundGateways.remove(recvId);
            } else {
                for (int i = 0; i < cfg.getLength() - 1; i++) {
                    Hash peer = cfg.getPeer(i);
                    PeerProfile profile = _context.profileOrganizer().getProfile(peer);
                    if (profile != null) {
                        int ok = participant.getCompleteCount();
                        int fail = participant.getFailedCount();
                        profile.getTunnelHistory().incrementProcessed(ok, fail);
                    }
                }
            }
        } else {
            if (_log.shouldInfo())
                _log.info("Removing our own outbound tunnel: " + cfg.toShortString());
            TunnelId outId = cfg.getConfig(0).getSendTunnel();
            _outboundGateways.remove(outId);
        }

        long msgs = cfg.getProcessedMessagesCount();
        int failures = cfg.getTunnelFailures();
        boolean failed = cfg.getTunnelFailed();
        _context.statManager().addRateData("tunnel.ownedMessageCount", msgs, failures);
        if (failed) {
            _context.statManager().addRateData("tunnel.failedCompletelyMessages", msgs, failures);
        } else if (failures > 0) {
            _context.statManager().addRateData("tunnel.failedPartiallyMessages", msgs, failures);
        }
    }

    /**
     * <p>Remove a tunnel we're participating in.
     *
     * @param cfg the tunnel being dropped, identified by its receive tunnel;
     * releases its allocated bandwidth, null is ignored, and a
     * second removal of the same config is a no-op
     */
    public void remove(HopConfig cfg) {
        if (cfg == null) return;

        // Check if already being removed - prevent duplicate calls
        if (_configsBeingRemoved.contains(cfg)) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping duplicate remove for config: " + cfg);
            }
            return;
        }
        _configsBeingRemoved.add(cfg);

        try {
            TunnelId recvId = cfg.getReceiveTunnel();

            // Remove from ALL maps unconditionally to prevent leaks.
            // All three joins write _participatingConfig, so a null there means
            // this config was never joined, or was already removed - and in
            // either case the bandwidth must not be given back again.
            boolean wasJoined = _participatingConfig.remove(recvId) != null;
            TunnelParticipant participant = _participants.remove(recvId);
            _inboundGateways.remove(recvId);
            _outboundEndpoints.remove(recvId);
            if (!wasJoined) {
                if (_log.shouldDebug())
                    _log.debug("Skipping remove -> not registered: " + recvId);
                return;
            }

            // Decrement allocated bandwidth (single owner of this accounting).
            // remove() returns early for a config that was never joined, so this
            // runs at most once per join.
            freeBandwidth(cfg.getAllocatedBW());

            if (_leaveJob != null) {
                _leaveJob.remove(cfg);
            }
            // Only recompute if the removed tunnel had the max expiration
            if (cfg.getExpiration() >= _lastParticipatingExpiration) {
                updateLastParticipatingExpiration();
            }
            addRecentlyExpired(recvId);

            if (_log.shouldDebug()) {
                _log.debug("Removed participating tunnel: " + recvId);
            }
        } finally {
            _configsBeingRemoved.remove(cfg);
        }
    }

    /**
     * <p>Records a tunnel id as recently expired.
     *
     * @param id the tunnel that expired
     */
    private void addRecentlyExpired(TunnelId id) {
        _recentlyExpired.put(id, _context.clock().now());
    }

    /**
     * <p>Free allocated bandwidth for a tunnel.
     * <p>
     * Only remove() may decrement this counter. A second decrement path let
     * IdleTunnelMonitor double-free and drift the transit total negative.
     *
     * @param bw the bandwidth in bytes to release; zero or negative is ignored
     */
    private void freeBandwidth(int bw) {
        if (bw > 0) {
            _allocatedBW.addAndGet(-bw);
        }
    }

    /**
     * <p>Dispatch a TunnelDataMessage to the appropriate participant or endpoint.
     *
     * @param msg transit message to deliver, routed by its tunnel ID
     * @param recvFrom hash of the peer that sent it, recorded in the dispatch
     * log and passed on for profile accounting
     */
    public void dispatch(TunnelDataMessage msg, Hash recvFrom) {
        byte[] data = msg.getData();
        if (data != null && shouldDropParticipatingInboundMessage(Location.PARTICIPANT, TunnelDataMessage.MESSAGE_TYPE, data.length, null)) {
            // The registered drop counter (tunnel.participatingInboundMessageDropped)
            // is incremented inside shouldDropParticipatingInboundMessage().
            return;
        }
        TunnelParticipant participant = _participants.get(msg.getTunnelIdObj());
        if (participant != null) {
            if (_log.shouldDebug())
                _log.debug("Dispatching to a tunnel participant -> Handing over the message" +
                           "\n* " + participant + " * MsgID: " + msg.getUniqueId() +
                           " * From: [" + recvFrom.toShortBase64() + ']');
            _context.messageHistory().tunnelDispatched(msg.getUniqueId(), msg.getTunnelId(), "participant");
            participant.dispatch(msg, recvFrom);
            _dispatchParticipantStat.addData(1);
        } else {
            OutboundTunnelEndpoint endpoint = _outboundEndpoints.get(msg.getTunnelIdObj());
            if (endpoint != null) {
                if (_log.shouldDebug())
                    _log.debug("Dispatching as the outbound endpoint -> Handing over the message" +
                               "\n* " + endpoint + " * MsgID: " + msg.getUniqueId() +
                               " * From: [" + recvFrom.toShortBase64() + ']');
                _context.messageHistory().tunnelDispatched(msg.getUniqueId(), msg.getTunnelId(), "outbound endpoint");
                endpoint.dispatch(msg, recvFrom);
                _dispatchEndpointStat.addData(1);
            } else {
                _context.messageHistory().droppedTunnelDataMessageUnknown(msg.getUniqueId(), msg.getTunnelId());
                if (_log.shouldInfo())
                    _log.info("No matching participant or outbound endpoint -> Dropping the transit message" +
                              "\n* TunnelID: " + msg.getTunnelId() + " * Message " +
                              expirationDelta(msg.getMessageExpiration(), _context.clock().now()) +
                              "\n* Current participants: " + _participants.size() +
                              " * Outbound endpoints: " + _outboundEndpoints.size());
            }
        }
    }

    /**
     * <p>Dispatch a TunnelGatewayMessage to the appropriate gateway.
     *
     * @param msg gateway message wrapping the I2NP message to forward; both its
     * own and the wrapped expiration must fall within
     * -CLOCK_FUDGE_FACTOR and +MAX_FUTURE_EXPIRATION of now
     */
    public void dispatch(TunnelGatewayMessage msg) {
        TunnelId id = msg.getTunnelId();
        Long added = _recentlyExpired.get(id);
        if (added != null && _context.clock().now() - added < RECENT_EXPIRY_WINDOW_MS) {
            _context.messageHistory().droppedTunnelDataMessageUnknown(msg.getUniqueId(), id.getTunnelId());
            return;
        }

        long before = _context.clock().now();
        TunnelGateway gw = _inboundGateways.get(id);
        I2NPMessage submsg = msg.getMessage();
        if (submsg == null)
            throw new IllegalArgumentException("TunnelGatewayMessage is null");
        long exp = msg.getMessageExpiration();
        long subexp = submsg.getMessageExpiration();

        if (gw != null) {
            if (_log.shouldDebug())
                _log.debug("Dispatch where we are the inbound gateway -> " +
                          "TunnelID: " + id.getTunnelId() + msg);

            long minTime = before - Router.CLOCK_FUDGE_FACTOR;
            long maxTime = before + MAX_FUTURE_EXPIRATION;

            if (exp < minTime || subexp < minTime || exp > maxTime || subexp > maxTime) {
                if (_log.shouldInfo())
                    _log.infoThrottled("td-gw-expiration-out-of-range",
                                       "Not dispatching a GatewayMessage -> Expiration out of range" +
                                       "\n* TunnelID: " + id.getTunnelId() + " * Wrapper " + expirationDelta(exp, before) +
                                       " * Content " + expirationDelta(subexp, before) +
                                       "\n* Type: " + I2NPMessage.typeName(submsg.getType()) + " (" + submsg.getType() + ")" +
                                       " * MsgID: " + submsg.getUniqueId());
                return;
            }

            _context.messageHistory().tunnelDispatched(msg.getUniqueId(), submsg.getUniqueId(), id.getTunnelId(), "Inbound gateway");
            gw.add(msg);
            _dispatchInboundStat.addData(1);
        } else {
            _context.messageHistory().droppedTunnelGatewayMessageUnknown(msg.getUniqueId(), id.getTunnelId());
            if (_log.shouldInfo())
                _log.infoThrottled("td-gw-no-matching-tunnel",
                                   "No matching inbound gateway -> Dropping the gateway message" +
                                   "\n* TunnelID: " + id.getTunnelId() + " * Wrapper " + expirationDelta(exp, before) +
                                   " * Content " + expirationDelta(subexp, before) +
                                   "\n* Type: " + I2NPMessage.typeName(submsg.getType()) + " (" + submsg.getType() + ")" +
                                   " * MsgID: " + submsg.getUniqueId());
        }
    }

    /**
     * <p>A message's expiration as prose - when it is still coming up, or how long
     * ago it passed. Every site that prints an expiration is printing it because
     * the expiration is wrong, so the raw difference is usually negative, and
     * "expires in -45s" says nothing to a reader.
     *
     * @param expiration the message's expiration, in ms since the epoch
     * @param now the point in time to measure it from, in ms since the epoch
     * @return "expires in 45s" or "expired 45s ago", units from
     *         {@link DataHelper#formatDuration}
     * @since 0.9.72+
     */
    static String expirationDelta(long expiration, long now) {
        long delta = expiration - now;
        if (delta >= 0)
            return "expires in " + DataHelper.formatDuration(delta);
        return "expired " + DataHelper.formatDuration(-delta) + " ago";
    }

    /**
     * <p>Dispatch an outbound message through a tunnel.
     *
     * @param msg message to send; one expired over the 60s clock fudge is
     *            dropped; a shorter expiration is raised to 20s for transit
     * @param outboundTunnel send tunnel to hand the message to, which must
     *                       exist or the message is dropped
     * @param targetPeer hash of the eventual destination, passed to the gateway
     *                   for per-peer limits and message history
     * @return true if the message was accepted by the tunnel gateway, false if dropped
     */
    public boolean dispatchOutbound(I2NPMessage msg, TunnelId outboundTunnel, Hash targetPeer) {
        return dispatchOutbound(msg, outboundTunnel, null, targetPeer);
    }

    /**
     * <p>Dispatch an outbound message through a tunnel.
     *
     * @param msg message to send; one expired over the 60s clock fudge is
     *            dropped; a shorter expiration is raised to 20s for transit
     * @param outboundTunnel send tunnel to hand the message to, which must
     *                       exist or the message is dropped
     * @param targetTunnel tunnel of a target that is itself reachable, or null
     *                     for an ordinary peer destination; a non-null value
     *                     also marks the dispatch as tunnel-targeted in the stats
     * @param targetPeer hash of the eventual destination, passed to the gateway
     *                   for per-peer limits and message history
     * @return true if the message was accepted by the tunnel gateway, false if dropped
     */
    public boolean dispatchOutbound(I2NPMessage msg, TunnelId outboundTunnel, TunnelId targetTunnel, Hash targetPeer) {
        if (outboundTunnel == null) throw new IllegalArgumentException("null outbound tunnel?");
        long now = _context.clock().now();
        long exp = msg.getMessageExpiration();
        TunnelGateway gw = _outboundGateways.get(outboundTunnel);

        if (gw != null) {
            if (_log.shouldDebug()) {
                _log.debug("Dispatching Outbound through " + outboundTunnel.getTunnelId() + msg);
            }

            if (exp < now - Router.CLOCK_FUDGE_FACTOR) {
                if (_log.shouldInfo()) {
                    _log.info("Dropping a tunnel message that expired " +
                               DataHelper.formatDuration(now - exp) + " ago -> " + msg);
                }
                return false;
            } else if (exp < now) {
                if (_log.shouldInfo()) {
                    // Not dropped: the fudge window keeps it, and the
                    // expiration below is extended to the transit minimum
                    _log.info("Keeping a stale tunnel message that expired " +
                               DataHelper.formatDuration(now - exp) + " ago (fudge: " +
                               DataHelper.formatDuration(Router.CLOCK_FUDGE_FACTOR) + ") " + msg);
                }
            } else if (exp > now + MAX_FUTURE_EXPIRATION) {
                if (_log.shouldWarn()) {
                    _log.warn("Dropping a tunnel message that expires " +
                               DataHelper.formatDuration(exp - now) + " from now (cutoff: " +
                               DataHelper.formatDuration(MAX_FUTURE_EXPIRATION) + ") " + msg);
                }
                return false;
            }

            // Ensure at least 20s expiration for tunnel transit, but don't
            // shorten a longer expiration set by the caller (e.g. TestJob
            // sets testExpiration = now + testPeriod, which may be > 20s).
            // Shortening it causes the ReplySelector to expire before the
            // message arrives, resulting in 100% test failure.
            if (exp < now + 20_000) {
                msg.setMessageExpiration(now + 20_000);
            }
            long tid1 = outboundTunnel.getTunnelId();
            long tid2 = (targetTunnel != null ? targetTunnel.getTunnelId() : -1);
            _context.messageHistory().tunnelDispatched(msg.getUniqueId(), tid1, tid2, targetPeer, "Outbound gateway");
            boolean accepted = gw.add(msg, targetPeer, targetTunnel);

            if (!accepted) {
                if (_log.shouldInfo()) {
                    _log.info(gatewayRejectedLine(outboundTunnel.getTunnelId()));
                }
                return false;
            }

            if (targetTunnel == null) {
                _context.statManager().addRateData("tunnel.dispatchOutboundPeer", 1);
            } else {
                _context.statManager().addRateData("tunnel.dispatchOutboundTunnel", 1);
            }
            return true;
        } else {
            _context.messageHistory().droppedTunnelGatewayMessageUnknown(msg.getUniqueId(), outboundTunnel.getTunnelId());
            if (_log.shouldWarn()) {
                _log.warn(noMatchingGatewayLine(outboundTunnel.getTunnelId(), _outboundGateways.size(),
                                                _log.shouldDebug() ? _outboundGateways.keySet() : null));
            }
            return false;
        }
    }

    /**
     * <p>The line for an outbound gateway that refused a message. The refusal
     * reason moves from a parenthetical to the arrow, where the reader finds it,
     * and the tunnel id becomes a bare segment: the old line wrapped it in square
     * brackets, the one form the console log viewer parses as a hash.
     *
     * @param tunnelId the tunnel the message was addressed to
     * @return the line to log, on one line, never null
     * @since 0.9.72+
     */
    static String gatewayRejectedLine(long tunnelId) {
        return "Outbound gateway refused the message -> Queue full or throttled * Tunnel: " + tunnelId;
    }

    /**
     * <p>The line for a TunnelGatewayMessage no outbound gateway will take: the
     * tunnel it asked for, how many gateways are registered, and at debug the ids
     * those gateways hold, which is what tells a reader whether the tunnel
     * expired or never existed.
     * <p>
     * Same reason as {@link #gatewayRejectedLine(long)} for the brackets, and the
     * gateway count moves out of prose into a segment so it can be scanned for.
     *
     * @param tunnelId the tunnel the message was addressed to
     * @param gatewayCount how many outbound gateways are registered
     * @param available the ids those gateways hold, or null to leave them out
     * @return the line to log, on two or three lines, never null
     * @since 0.9.72+
     */
    static String noMatchingGatewayLine(long tunnelId, int gatewayCount, Iterable<TunnelId> available) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("No matching outbound tunnel -> Dropping the message").
          append("\n* Tunnel: ").append(tunnelId).
          append(" * Gateways: ").append(gatewayCount);
        if (available != null) {
            sb.append("\n* Registered:");
            for (TunnelId tid : available) {
                sb.append(' ').append(tid.getTunnelId());
            }
        }
        return sb.toString();
    }

    /**
     * <p>The participating tunnels for console display.
     * Filters out tunnels that are &gt; 30 seconds past expiration.
     *
     * @return snapshot list of the participating tunnel configs still within
     *         30s of their expiration
     */
    public List<HopConfig> listParticipatingTunnels() {
        List<HopConfig> tunnels = new ArrayList<>();
        long now = _context.clock().now();
        long staleCutoff = now - 30 * 1000L;
        for (HopConfig cfg : _participatingConfig.values()) {
            // Only include tunnels that haven't expired + 30s
            if (cfg.getExpiration() > staleCutoff) {
                tunnels.add(cfg);
            }
        }
        return tunnels;
    }

    /**
     * <p>Update stats for participating tunnels.
     *
     * @param ms length in ms of the coalescing interval the counters cover;
     * also the averaging period applied to the message rates, so the
     * per-tunnel average is scaled to a 10 minute figure
     */
    public void updateParticipatingStats(int ms) {
        int partCount = _context.tunnelManager().getParticipatingCount();
        long count = 0;
        long bw = 0;
        long tcount = 0;
        long bytesIn = 0;
        long bytesOut = 0;
        long now = _context.clock().now();
        long tooYoung = now - 60 * 1000L;
        long tooOld = tooYoung - 9 * 60 * 1000L;

        for (HopConfig cfg : _participatingConfig.values()) {
            long c = cfg.getAndResetRecentMessagesCount();
            bw += c;
            long[] bytes = cfg.getAndResetRecentBytesCount();
            bytesIn += bytes[0];
            bytesOut += bytes[1];
            long created = cfg.getCreation();
            if (created > tooYoung || created < tooOld)
                continue;
            tcount++;
            count += c;
        }

        if (tcount > 0)
            count = count * (10 * 60 * 1000L / ms) / tcount;

        _context.statManager().addRateData("tunnel.participatingMessageCountAvgPerTunnel", count, ms);
        _context.statManager().addRateData("tunnel.participatingMessageCount", bw, ms);
        _context.statManager().addRateData("tunnel.participating InBps", bw * 1024 / (ms / 1000), ms);
        // The measured bytes, next to the estimate the router has always published,
        // so a reader can see how far off messages-times-1024 is. Both are per
        // coalesce window, and the rate machinery turns the value into B/s the same
        // way for both.
        _context.statManager().addRateData("tunnel.participatingBytesIn", bytesIn, ms);
        _context.statManager().addRateData("tunnel.participatingBytesOut", bytesOut, ms);
        _context.statManager().addRateData("tunnel.participatingTunnels", partCount);
        // Cache sizes per role — the actual memory footprint of transit tunnels.
        // Recorded each coalesce (50s); rates aggregate over 1m/10m/1h windows.
        _context.statManager().addRateData("tunnel.cache.outboundGateways", _outboundGateways.size());
        _context.statManager().addRateData("tunnel.cache.outboundEndpoints", _outboundEndpoints.size());
        _context.statManager().addRateData("tunnel.cache.participants", _participants.size());
        _context.statManager().addRateData("tunnel.cache.inboundGateways", _inboundGateways.size());
        _context.statManager().addRateData("tunnel.cache.participatingConfig", _participatingConfig.size());
    }

/**
 * <p>Update cached transit throttle factors from router properties.
 *
 * @since 0.9.70+
 */
    void updateThrottleFactors() {
        _transitThrottleFactor = getTransitThrottleFactor(_context, 0.95f);
        _inboundTransitThrottleFactor = getTransitThrottleFactor(_context, 0.0f);
    }

    /**
     * <p>Implement RED (Random Early Discard) to enforce bandwidth limits.
     * Only active when queue size &gt; minThreshold (congestion).
     * When queue &gt; maxThreshold, ALL messages are dropped - but the whole
     * drop path is skipped when the factor is 0, so a 0 factor disables the
     * hard over-max drop as well as the probabilistic one.
     *
     * @param loc role of the sender in the tunnel, used for logging only
     * @param type message type, used for logging only
     * @param length message size in bytes; 0 or less is never dropped
     * @param bwe per-tunnel estimator consulted before the global limit, may be
     *            null to skip the per-tunnel check
     * @return true to drop, false to accept
     */
    boolean shouldDropParticipatingMessage(Location loc, int type, int length, SyntheticREDQueue bwe) {
        if (length <= 0) return false;

        // Use cached factor instead of property lookup per message
        float factor = _transitThrottleFactor;

        if (bwe != null && !bwe.offer(length, factor)) {
            if (_log.shouldInfo()) {
                // SyntheticREDQueue.toString() supplies its own leading "\n* ",
                // so it goes last
                _log.info("Dropping a transit tunnel message -> Per-tunnel bandwidth limit" +
                          dropSegments(loc, type, length, factor) + bwe);
            }
            return true;
        }

        boolean reject = !_context.bandwidthLimiter().sentParticipatingMessage(length, factor);
        if (reject) {
            if (_log.shouldInfo()) {
                _log.info("Dropping a transit tunnel message -> Global bandwidth limit" +
                          dropSegments(loc, type, length, factor));
            }
            _context.statManager().addRateData("tunnel.participatingMessageDropped", 1);
            _context.statManager().addRateData("tunnel.participatingBytesDropped", length);
        }
        return reject;
    }

    /**
     * <p>What was dropped, and where we stand in the tunnel, as log segments, so
     * all four drop paths report the same facts in the same order.
     * <p>
     * The role used to print as the enum name (IBGW or OBEP) and the type as a
     * bare number, and neither is readable by someone with no source open.
     *
     * @param loc role in the tunnel - inbound gateway, transit hop or outbound
     *            endpoint
     * @param type I2NP message type, named as well as numbered
     * @param length message size in bytes
     * @param factor transit throttle factor in effect, see
     *               {@link #throttleFactorSegment(float)}
     * @return four segments, opening with a line break
     * @since 0.9.72+
     */
    static String dropSegments(Location loc, int type, int length, float factor) {
        return "\n* Role: " + loc.describe() + " * Type: " + I2NPMessage.typeName(type) + " (" + type + ")" +
               " * Length: " + length + " bytes" + throttleFactorSegment(factor);
    }

    /**
     * <p>The transit throttle factor as a log segment, in the percent form the
     * Tuner sets it in.
     * <p>
     * The factor scales the RED drop probability - 100% is the standard
     * probability, 0% disables dropping - it is not itself a drop rate. Both
     * drop paths used to print a drop rate anyway, and they disagreed: the
     * outbound path printed 100% minus the factor, so the 0.95 default read as
     * "Approx drop: 5%", while the inbound path printed the factor itself and
     * read as 95%. Neither is the probability, which also depends on the queue
     * occupancy and the message size.
     *
     * @param factor the factor handed to the RED queue and the bandwidth
     *               limiter, 1.0 for the standard probability
     * @return a segment naming the factor as a percentage
     * @since 0.9.72+
     */
    static String throttleFactorSegment(float factor) {
        return " * Throttle factor: " + Math.round(factor * 100f) + "%";
    }

    /**
     * <p>Check if we should drop an inbound participating tunnel message.
     * Symmetric with {@link #shouldDropParticipatingMessage(Location, int, int, SyntheticREDQueue)}:
     * both read the one {@code router.transitThrottleFactor} knob, so throttling
     * inbound and outbound transit equally is what happens whenever that knob
     * is set. Left alone, the two defaults differ - 0.95 outbound, 0 inbound -
     * and inbound transit is not RED-dropped at all.
     *
     * @param loc role in the tunnel - inbound gateway, transit hop or outbound
     *            endpoint
     * @param type I2NP message type, reported in the drop log only
     * @param length message size in bytes
     * @param bwe per-tunnel bandwidth estimator (may be null)
     * @return true to drop, false to accept
     */
    boolean shouldDropParticipatingInboundMessage(Location loc, int type, int length, SyntheticREDQueue bwe) {
        if (length <= 0) return false;

        // Use cached factor instead of property lookup per message
        float factor = _inboundTransitThrottleFactor;

        if (bwe != null && !bwe.offer(length, factor)) {
            if (_log.shouldInfo()) {
                // SyntheticREDQueue.toString() supplies its own leading "\n* ",
                // so it goes last
                _log.info("Dropping an inbound transit tunnel message -> Per-tunnel bandwidth limit" +
                          dropSegments(loc, type, length, factor) + bwe);
            }
            return true;
        }

        boolean reject = !_context.bandwidthLimiter().receivedParticipatingMessage(length, factor);
        if (reject) {
            if (_log.shouldInfo()) {
                _log.info("Dropping an inbound transit tunnel message -> Global bandwidth limit" +
                          dropSegments(loc, type, length, factor));
            }
            _context.statManager().addRateData("tunnel.participatingInboundMessageDropped", 1);
            _context.statManager().addRateData("tunnel.participatingInboundBytesDropped", length);
        }
        return reject;
    }

    /**
     * <p>The max bandwidth per transit tunnel.
     * Scales with allocation: higher share = higher per-tunnel cap.
     * Uses outbound bandwidth only. On floodfill routers inbound is far
     * smaller than outbound and would create an artificial bottleneck.
     *
     * @param loc role in the tunnel, currently unused; the cap depends only on
     * the outbound rate and our share percentage
     * @return cap in bytes per second, floored at 10KB once the computed value
     *         exceeds 256KB, or at 30KB or 50KB for the larger allocation tiers
     */
    int getMaxPerTunnelBandwidth(Location loc) {
        int outKBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond();
        double share = _context.router().getSharePercentage();
        int max = (int)(outKBps * share * 1024L);
            int divisor = Math.max(1, getPerTunnelBweDivisor(_context));
            int calculated = max / divisor;
            if (max > 256 * 1024L) {
                int floor = 10 * 1024;
                if (max > 10 * 1024 * 1024) floor = 50 * 1024;
                else if (max > 1024 * 1024) floor = 30 * 1024;
                return Math.max(calculated, floor);
            }
            return calculated;
        }

    /**
     * <p>Start up the TunnelDispatcher.
     */
    public synchronized void startup() {
        _validator = new BloomFilterIVValidator(_context, getShareBandwidth(_context));
    }

    /**
     * <p>Shut down TunnelDispatcher.
     */
    public synchronized void shutdown() {
        if (_validator != null) {
            _validator.destroy();
            _validator = null;
        }
        _pumper.stopPumping();
        _context.statManager().addRateData("tunnel.cache.outboundGateways", _outboundGateways.size());
        _context.statManager().addRateData("tunnel.cache.outboundEndpoints", _outboundEndpoints.size());
        _context.statManager().addRateData("tunnel.cache.participants", _participants.size());
        _context.statManager().addRateData("tunnel.cache.inboundGateways", _inboundGateways.size());
        _context.statManager().addRateData("tunnel.cache.participatingConfig", _participatingConfig.size());
        _outboundGateways.clear();
        _outboundEndpoints.clear();
        _participants.clear();
        _inboundGateways.clear();
        _participatingConfig.clear();
        _leaveJob.clear();
    }

    /**
     * <p>Restart the TunnelDispatcher.
     */
    public void restart() {
        shutdown();
        startup();
    }

    /**
     * <p>Required by {@link Service}; status rendering moved to routerconsole.
     */
    public void renderStatusHTML(Writer out) throws IOException {
        // Deprecated - moved to routerconsole
    }

    /**
     * <p>The current bandwidth share in KBps.
     *
     * @param ctx router context whose bandwidth limiter and share percentage
     *            are read
     * @return the share bandwidth
     */
    public static int getShareBandwidth(RouterContext ctx) {
        int irateKBps = ctx.bandwidthLimiter().getInboundKBytesPerSecond();
        int orateKBps = ctx.bandwidthLimiter().getOutboundKBytesPerSecond();
        double pct = ctx.router().getSharePercentage();
        return (int) (pct * Math.min(irateKBps, orateKBps));
    }

    /**
     * <p>The queued configs whose expiration, plus the expiry fudge, has already
     * passed.
     * <p>
     * The whole queue is scanned. The entries are not held in expiration order,
     * so an entry that is still live can sit in front of entries that expired
     * long ago; stopping at the first live entry left those behind, holding a
     * tunnel ID and transit bandwidth until the head itself expired.
     *
     * @param configs the queued participating tunnels
     * @param now current time, already allowing for the clock fudge
     * @return the expired configs, in iteration order; an empty list if none
     * @since 0.9.72+
     */
    static List<HopConfig> expiredConfigs(Collection<HopConfig> configs, long now) {
        List<HopConfig> rv = new ArrayList<>(8);
        for (HopConfig cfg : configs) {
            if (cfg.getExpiration() + TUNNEL_EXPIRY_FUDGE < now)
                rv.add(cfg);
        }
        return rv;
    }

    /** <p>Job removing hops from a tunnel. */
    private class LeaveTunnel extends JobImpl {
        /**
         * <p>The hop configs to remove. A set, not a queue: nothing here reads the
         * configs in join order - the expiry pass walks every entry precisely
         * because join order is not expiration order - and each config is queued
         * exactly once, by the join that created it. A linked queue made that
         * quadratic: {@code remove(cfg)} walks the whole list to find one entry,
         * and the expiry pass removes one entry per expired tunnel, so a pass
         * over n tunnels with e of them expired cost n&times;e node traversals,
         * and {@code size()} walked the list too. HopConfig does not override
         * equals, so the set keys on identity, the same test the queue used.
         */
        private final Set<HopConfig> _configs = ConcurrentHashMap.newKeySet();

        /**
         * <p>Builds the leave tunnel job.
         *
         * @param ctx the router context
         */
        public LeaveTunnel(RouterContext ctx) {
            super(ctx);
            getTiming().setStartAfter(ctx.clock().now() + 10 * 60 * 1000L);
            ctx.jobQueue().addJob(this);
        }

        /**
         * <p>Queues one hop to remove.
         *
         * @param cfg the hop config to remove
         */
        public void add(HopConfig cfg) {
            _configs.add(cfg);
        }

        /** <p>Drops all queued hop configs. */
        public void clear() {
            _configs.clear();
        }

        /**
         * <p>Dequeues one hop config.
         *
         * @param cfg the hop config to drop
         */
        public void remove(HopConfig cfg) {
            _configs.remove(cfg);
        }

        /**
         * <p>Returns the queued hop configs.
         *
         * @return the hops waiting to be removed
         */
        public Collection<HopConfig> getConfigs() {
            return _configs;
        }

        public String getName() {
            return "Expire Participating Tunnels";
        }

        public void runJob() {
            long now = getContext().clock().now() + 1000;
            long nextTime;
            // Scale expiration more gradually with tunnel count to reduce churn
            // High tunnel counts expire faster to maintain pool health
            int count = getParticipatingCount();
            if (count > 4000) {nextTime = now + 60 * 1000L;}          // 4000+: 1 min
            else if (count > 2500) {nextTime = now + 90 * 1000L;}     // 2500-4000: 1.5 min
            else if (count > 1500) {nextTime = now + 120 * 1000L;}    // 1500-2500: 2 min
            else if (count > 1000) {nextTime = now + 180 * 1000L;}    // 1000-1500: 3 min
            else if (count > 750) {nextTime = now + 240 * 1000L;}     // 750-1000: 4 min
            else if (count > 500) {nextTime = now + 300 * 1000L;}     // 500-750: 5 min
            else {nextTime = now + 600 * 1000L;}                      // 0-500: 10 min

            // Process every queued config. _configs is not held in expiration
            // order, so stopping at the first not-yet-expired entry left every
            // expired entry behind it waiting for the head's own expiration -
            // up to a full tunnel lifetime of holding transit bandwidth and a
            // tunnel ID.
            int expired = 0;
            for (HopConfig cur : expiredConfigs(_configs, now)) {
                // Tunnel expired - remove from queue and maps
                _configs.remove(cur);
                expired++;
                if (_log.shouldInfo())
                    _log.infoThrottled("td-expiring-participating",
                                       "Expiring a participating tunnel " + cur +
                                       " -> Removed from the dispatcher");
                TunnelDispatcher.this.remove(cur);
            }
            // Wake up again when the earliest survivor expires.
            for (HopConfig cur : _configs) {
                long exp = cur.getExpiration() + TUNNEL_EXPIRY_FUDGE;
                if (exp < nextTime) nextTime = exp;
            }

            if (_log.shouldInfo() && expired > 0) {
                _log.info("Expiring participating tunnels -> " + expired + " removed * " +
                          _configs.size() + " remaining * next check in " +
                          (nextTime - now) + "ms");
            }

            long expiryCutoff = now - RECENT_EXPIRY_WINDOW_MS;
            _recentlyExpired.entrySet().removeIf(e -> e.getValue() < expiryCutoff);

            getTiming().setStartAfter(nextTime);
            getContext().jobQueue().addJob(this);
        }
    }


    /**
     * <p>The delay before an idle gateway pumper is requeued.
     *
     * @return the requeue delay in ms
     * @since 0.9.70+
     */
    public static long getRequeueTime() { return TunnelGatewayPumper.getRequeueTime(); }

    /**
     * <p>The delay before an idle gateway pumper is requeued.
     *
     * @param ms delay in ms, clamped to [10, 200]
     * @since 0.9.70+
     */
    public static void setRequeueTime(long ms) { TunnelGatewayPumper.setRequeueTime(ms); }

    /**
     * <p>The cap on messages a single outbound pump pass may handle.
     *
     * @return the max outbound messages per pump
     * @since 0.9.70+
     */
    public static int getMaxObMsgsPerPump() { return PumpedTunnelGateway.getMaxObMsgsPerPump(); }

    /**
     * <p>The capacity given to each gateway pumper's queue.
     *
     * @return the per-pumper queue capacity
     * @since 0.9.70+
     */
    public static int getPumperQueueCapacity() { return TunnelGatewayPumper.getQueueCapacity(); }

    /**
     * <p>The capacity given to each gateway pumper's queue.
     *
     * @param value capacity, clamped to [64, 4096]; takes effect on the next
     *              pumper, existing queues are untouched
     * @since 0.9.70+
     */
    public static void setPumperQueueCapacity(int value) { TunnelGatewayPumper.setQueueCapacity(value); }

    /**
     * <p>Apply a new capacity to the running pumper instance's queue.
     *
     * @param value capacity to resize to
     * @since 0.9.70+
     */
    public static void resizePumperQueue(int value) { TunnelGatewayPumper.resizeRunningQueue(value); }

    /**
     * <p>The cap on how many gateway pumper threads may run.
     *
     * @return the max pumper threads
     * @since 0.9.70+
     */
    public static int getPumperMaxThreads() { return TunnelGatewayPumper.getMaxPumpers(); }

    /**
     * <p>The pumper pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return the pumper utilization
     * @since 0.9.70+
     */
    public static double getPumperUtilization() { return TunnelGatewayPumper.getUtilization(); }

    /**
     * <p>The cap on how many gateway pumper threads may run.
     *
     * @param value thread count, clamped to [2, 16]
     * @since 0.9.70+
     */
    public static void setPumperMaxThreads(int value) { TunnelGatewayPumper.setMaxPumpers(value); }

    /**
     * <p>Change the thread count of the running pumper instance.
     *
     * @param value desired thread count, applied to the live instance
     * @since 0.9.70+
     */
    public static void adjustPumperThreads(int value) { TunnelGatewayPumper.adjustRunningThreads(value); }

    /**
     * <p>The cap on messages a single outbound pump pass may handle.
     *
     * @param val messages per pump, clamped to [8, 1024]
     * @since 0.9.70+
     */
    public static void setMaxObMsgsPerPump(int val) { PumpedTunnelGateway.setMaxObMsgsPerPump(val); }

    /**
     * <p>The cap on messages a single inbound pump pass may handle.
     *
     * @return the max inbound messages per pump
     * @since 0.9.70+
     */
    public static int getMaxIbMsgsPerPump() { return PumpedTunnelGateway.getMaxIbMsgsPerPump(); }

    /**
     * <p>The cap on messages a single inbound pump pass may handle.
     *
     * @param val messages per pump, clamped to [8, 1024]
     * @since 0.9.70+
     */
    public static void setMaxIbMsgsPerPump(int val) { PumpedTunnelGateway.setMaxIbMsgsPerPump(val); }
}
