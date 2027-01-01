package net.i2p.router.tunnel.pool;


import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.router.Banlist;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.peermanager.FloodfillReliability;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.peermanager.TunnelHistory;
import net.i2p.router.util.MaskedIPSet;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.ArraySet;
import net.i2p.util.Log;

/**
 * <p>Pick peers randomly out of the fast pool, and put them into tunnels
 * ordered by XOR distance from a random key.
 */
class ClientPeerSelector extends TunnelPeerSelector {

    /** <p>Build success ratio entering severe attack mode. */
    private static final double SEVERE_ATTACK_THRESHOLD = 0.30;
    /** <p>Startup grace period: strict first-hop gates and soft fallbacks are relaxed for the first 15 minutes. */
    private static final long STARTUP_GRACE_MS = 15 * 60 * 1000L;
    /** <p>First-hop quality attempts before preferring connecting peers. */
    private static final int ESTABLISHED_PREF_ATTEMPTS = 3;
    /** <p>First-hop quality attempts before accepting any tier-passing peer. */
    private static final int CONNECTING_PREF_ATTEMPTS = 5;
    /**
     * <p>How many first-hop candidates to fetch at once.
     * <p>The quality loop can only iterate while it has a candidate to reject, so asking the
     * tiers for exactly one left it a single attempt per refill and the 16-attempt budget went
     * largely unspent. A small batch lets one tier scan serve several attempts. Only the
     * accepted peer is kept. See the trim after the loop — so the rest never reach the tunnel.
     *
     * @since 0.9.71+
     */
    private static final int FIRST_HOP_CANDIDATES = 4;
    /**
     * <p>Build success below which the first hop draws on both the Fast and HighCapacity tiers.
     * <p>The two tiers hold different peers: Fast is speed-ranked, HighCapacity is
     * proven-reliability. Below this the network is not delivering often enough for the
     * distinction to earn its cost, and taking from only one of them needlessly halves the
     * pool.
     *
     * @since 0.9.71+
     */
    static final double WIDEN_BUILD_SUCCESS = 0.50;
    /**
     * <p>Fast-tier size below which the first hop draws on both tiers regardless of build success.
     * <p>A small Fast tier cannot supply {@link #FIRST_HOP_CANDIDATES} candidates however
     * healthy the network looks, so the batch is worth completing from the other tier even when
     * success is high. The same 300 marks the point where cross-pool diversity engages, so both
     * decisions agree on what counts as a large enough Fast tier.
     *
     * @since 0.9.71+
     */
    static final int WIDEN_FAST_PEERS = 300;
    /**
     * <p>Build success below which the first-hop quality loop starts one tier lower, accepting
     * peers with only a connecting transport session rather than requiring an established one.
     * <p>Distinct from {@link #WIDEN_BUILD_SUCCESS}: this widens the <em>transport</em>
     * requirement, which costs build latency, so it waits until success is closer to healthy.
     *
     * @since 0.9.71+
     */
    static final double CONNECTING_PREF_BUILD_SUCCESS = 0.60;
    /**
     * <p>Every Nth first hop is spent on a peer we have no build record for, so the
     * records keep growing instead of freezing at whatever was learned in the
     * first hour of the session.
     * <p>Ranking first hops by their build record without this ossifies them onto
     * the handful of peers that answered early, and a peer that turns bad - or
     * turns good - is never rediscovered. Five is deliberately modest: measured
     * on 2026-12-05, 440 abandoned builds spread over 277 distinct hops, about
     * 1.6 asks each, so nearly every peer is a guess and the router is already
     * exploring far more than one build in five - by accident, with no ordering
     * and no accounting. This makes the exploration a budget instead of a defect.
     *
     * @since 0.9.72+
     */
    static final int FIRST_HOP_PROBE_EVERY = 5;
    /**
     * <p>Stat: the confidence-adjusted build record of the first hop we chose,
     * 0-100. Its mean over a session is the direct test of whether profiling
     * compounds - it should climb as records fill in.
     *
     * @since 0.9.72+
     */
    static final String STAT_FIRST_HOP_SCORE = "tunnel.firstHopAnswerScore";
    /**
     * <p>Stat: first hops taken deliberately to probe a peer with no build record.
     *
     * @since 0.9.72+
     */
    static final String STAT_FIRST_HOP_PROBE = "tunnel.firstHopProbe";
    /**
     * <p>First-hop selections since startup, to space the probe budget across every
     * client pool rather than once per pool.
     *
     * @since 0.9.72+
     */
    private static final AtomicInteger _firstHopSelections = new AtomicInteger();
    /** <p>How often the accepted-first-hop tier line may be written, per tier. @since 0.9.71+. */
    private static final long TIER_LOG_INTERVAL_MS = 60L * 1000;
    /** <p>Last write time per accepted tier key, for rate limiting. @since 0.9.71+. */
    private final Map<String, Long> _tierLogTime = new ConcurrentHashMap<>(8);
    /** <p>Accepts per tier since the last log line, so volume is visible. @since 0.9.71+. */
    private final Map<String, Long> _tierLogCount = new ConcurrentHashMap<>(8);
    /** <p>How often one first-hop rejection reason may be written at info. @since 0.9.72+. */
    static final long FIRST_HOP_LOG_INTERVAL_MS = 60L * 1000;
    /** <p>Last info write time per first-hop rejection reason, for rate limiting. @since 0.9.72+. */
    private final Map<String, Long> _firstHopLogTime = new ConcurrentHashMap<>(4);
    /** <p>How often one pool may warn that its first hop came from the fallback. @since 0.9.72+. */
    static final long NO_FIRST_HOP_WARN_INTERVAL_MS = 60L * 1000;
    /** <p>Silent in the first 3 minutes: peers are still being discovered. @since 0.9.72+. */
    static final long NO_FIRST_HOP_WARN_SILENCE_MS = 3L * 60 * 1000;
    /** <p>Last WARN time per pool for the no-first-hop line, for rate limiting. @since 0.9.72+. */
    private final Map<String, Long> _noFirstHopWarnTime = new ConcurrentHashMap<>(4);
    /** <p>Pre-connect cooldown: peers connected within this window don't need pre-connect again. */
    private static final long PRECONNECT_COOLDOWN_MS = 5 * 60 * 1000L;
    /**
     * <p>Soft ceiling on {@link #_lastPreConnect}. Once exceeded, entries past the
     * cooldown are swept, so the map cannot grow without bound across a long
     * uptime as the router pre-connects to ever more distinct peers.
     * @since 0.9.71+
     */
    static final int MAX_PRECONNECT_MAP_SIZE = 1024;
    /** <p>Property to enable/disable conditional pre-connect in selectFirstHop. */
    static final String PROP_PRECONNECT_OPTIMIZE = "i2p.tunnel.preConnect.optimize";
    /** <p>Default: true. */
    private static final boolean PROP_PRECONNECT_OPTIMIZE_DEFAULT = true;
    /**
     * <p>The default above as a String, so the per-candidate property read allocates
     * nothing when the property is unset (the common case).
     *
     * @since 0.9.72+
     */
    private static final String PROP_PRECONNECT_OPTIMIZE_DEFAULT_S = Boolean.toString(PROP_PRECONNECT_OPTIMIZE_DEFAULT);
    /** <p>Cross-pool diversity: when fast tier exceeds this count, exclude peers in ANY
     * active tunnel across ALL pools to force each pool to use different fast peers. */
    static final int CROSS_POOL_DIVERSITY_THRESHOLD = 300;
    /**
     * <p>Cross-pool diversity is only active when build success is above this threshold.
     * Higher than {@link TunnelPeerSelector#ATTACK_THRESHOLD} because cross-pool
     * exclusion is far more aggressive (excludes ALL active peers across ALL pools)
     * and can starve builds when most fast peers are in active tunnels.
     */
    static final double CROSS_POOL_BUILD_SUCCESS_MIN = 0.60;
    /**
     * <p>Cross-pool exclusion may not consume more than this fraction of the fast tier.
     * When most fast peers are in active tunnels, natural pool-local diversity
     * already provides enough variability — explicit exclusion risks starvation.
     */
    static final double CROSS_POOL_EXCLUSION_RATIO = 0.50;


    /**
     * <p>Returns the configured peer selection strategy.
     *
     * @return the strategy name
     */
    private String getStrategy() {
        return ctx.getProperty(PROP_STRATEGY, STRATEGY_DEFAULT);
    }


    /** <p>Config key for the legacy selection code. */
    private static final String PROP_LEGACY_SELECTION = "router.tunnel.useLegacyPeerSelection";

    /** <p>Config key naming the selection strategy. */
    private static final String PROP_STRATEGY = "i2p.tunnel.peerSelector.clientStrategy";

    /** <p>Strategy name of the default selection. */
    private static final String STRATEGY_DEFAULT = "default";
    /** <p>Strategy name of the reliability selection. */
    private static final String STRATEGY_RELIABILITY = "reliability";
    /** <p>Strategy name of the diversity selection. */
    private static final String STRATEGY_DIVERSITY = "diversity";

    /**
     * <p>Creates the selector over the given router context.
     *
     * @param context the router context
     */
    public ClientPeerSelector(RouterContext context) {
        super(context);
    }

    /**
     * <p>Returns ENDPOINT FIRST, GATEWAY LAST!!!!
     * In: us .. closest .. middle .. IBGW
     * Out: OBGW .. middle .. closest .. us.
     *
     * @return ordered list of Hash objects (one per peer) specifying what order
     * they should appear in a tunnel (ENDPOINT FIRST).  This includes
     * the local router in the list.  Never null; an empty list means
     * no peers could be selected.
     */
    public List<Hash> selectPeers(TunnelPoolSettings settings) {
        return selectPeers(settings, null);
    }

    /**
     * <p>Select peers for a new tunnel, excluding given peers from first-hop
     * selection.  Used by the build executor's dispatch loop to ensure
     * concurrent builds in the same batch target diverse first-hop peers —
     * stacking multiple build requests on one peer floods it and makes the
     * first build answer slower.
     * <p>
     * The first hop is the last element of the returned list (endpoint-first
     * order). The exclusion is applied inside first-hop selection, so the
     * candidate ladder skips those peers rather than re-rolling and hoping for
     * a different answer; the retry loop below only covers the case where the
     * exclusion set covers most of the tier and selection falls back to a
     * usable set anyway.
     *
     * @param settings the pool's settings, supplying tunnel length, variance,
     *                 depth, bandwidth and IP restriction for this selection
     * @param excludeFirstHops first-hop peers already targeted by concurrent
     *                         builds in the same dispatch batch, may be null
     * @return ordered hops, endpoint first; empty when nothing usable exists
     * @since 0.9.71+
     */
    public List<Hash> selectPeers(TunnelPoolSettings settings, Set<Hash> excludeFirstHops) {
        if (excludeFirstHops == null || excludeFirstHops.isEmpty()) {
            return selectPeersBase(settings, null);
        }
        List<Hash> rv = selectPeersBase(settings, excludeFirstHops);
        for (int retry = 0; retry < MAX_DIVERSITY_RETRIES && !rv.isEmpty(); retry++) {
            Hash firstHop = rv.get(rv.size() - 1);
            if (!excludeFirstHops.contains(firstHop)) {return rv;}
            rv = selectPeersBase(settings, excludeFirstHops);
        }
        return rv;
    }

    /**
     * <p>Maximum first-hop diversity retries when concurrent builds exclude
     * already-selected first hops.  Bounded so a near-total exclusion set
     * cannot turn selection into a long loop.
     * @since 0.9.71+
     */
    private static final int MAX_DIVERSITY_RETRIES = 3;

    /**
     * <p>One selection pass for a new tunnel. Delegates from
     * {@link #selectPeers(TunnelPoolSettings, Set)}; the busy first hops are
     * carried into {@link #buildExclusions} and enforced at the first hop, so a
     * peer at the gateway cap is never handed back as the gateway.
     *
     * @param settings the pool's settings, supplying tunnel length, variance,
     *                 depth, bandwidth and IP restriction for this selection
     * @param busyFirstHops first hops to keep out of gateway selection, may be
     *                      null
     * @return ordered hops, endpoint first; empty when nothing usable exists
     */
    private List<Hash> selectPeersBase(TunnelPoolSettings settings, Set<Hash> busyFirstHops) {
        int length = getLength(settings);
        if (length < 0 || ((length == 0) && (settings.getLength() + settings.getLengthVariance() > 0))) {
            if (log.shouldWarn()) {
                log.warn("Client pool selection aborted -> Invalid tunnel length"
                         + " * Length: " + length + " hops"
                         + "\n* Destination: " + settings.getDestinationNickname()
                         + " * " + (settings.isInbound() ? "Inbound" : "Outbound"));
            }
            return Collections.emptyList();
        }
        // Cold-start seeding: at startup the proven-responder map is empty,
        // so first-build selection has no proven preference.  Seed once with
        // random fast-tier peers.  The O(1) size check makes this a no-op
        // after the first seeding.  Called here (not prunePeerMaps) because
        // this path already expects PO access via selectFastPeers().
        if (_provenResponders.size() < MIN_PROVEN_RESPONDER_COUNT) {
            seedProvenResponders(ctx, ctx.clock().now());
        }
        List<Hash> rv;
        boolean isInbound = settings.isInbound();

        if (length > 0) {
            SelectionParams params = computeSelectionParams(settings, length, isInbound);
            if (shouldSelectExplicit(settings)) {return selectExplicit(settings, length);}
            SelectionExclusions ex = buildExclusions(settings, isInbound, params.buildSuccess,
                                                     length, busyFirstHops);
            // Filter ghosts and banlisted peers BEFORE the shortfall fallback so
            // replacements are drawn from usable candidates.  Previously the
            // filter ran in finalizeSelection() after the fallback, so an
            // all-ghost selection aborted the whole cycle with no replacement.
            rv = selectHopsWithRetry(settings, length, params, ex);
            if (rv.isEmpty()) {return Collections.emptyList();}
            if (log.shouldDebug()) {
                // The exclusion tally returns its own "\n* " continuation, so it
                // goes last - anything joined after a multi-line value lands on
                // that value's own last line.
                log.debug("Client pool " + settings.getDestinationNickname() +
                          " -> Selecting " + length +
                          (isInbound ? " inbound" : " outbound") + " hops" +
                          " * Cooldowns: " + ex.peerCooldownExcluded +
                          firstHopTag(ex.firstHopFailCount, ex.firstPeerExclusions) +
                          ex.excluder.getReasonsSummary());
            }
            if (rv.size() < length) {
                rv = applyShortfallFallbacks(settings, rv, length, params, ex);
                if (rv.isEmpty()) {return Collections.emptyList();}
            }
            // P7: finalizeSelection re-checks ghosts and banlist after the ladder has
            // approved a selection, so a peer that turned unusable mid-selection shrinks
            // it — and an all-ghost result empties it.  Emptied here there is no retry
            // left: the selection is discarded and the cycle builds nothing.  Redraw once
            // with the unusable peers excluded, which is what selectHopsWithRetry already
            // does for the pre-ladder case; without this the same ghost set costs a build
            // every cycle for as long as the mark lasts.
            List<Hash> preFinalize = rv;
            rv = finalizeSelection(settings, rv, isInbound);
            if (rv.isEmpty() && !preFinalize.isEmpty()) {
                List<Hash> unusable = new ArrayList<>(preFinalize);
                if (log.shouldDebug()) {
                    log.debug("Client pool selection emptied at finalize -> Redrawing with the " +
                              unusable.size() + " unusable peers excluded");
                }
                SelectionExclusions retry = buildExclusions(settings, isInbound,
                                                            params.buildSuccess, length,
                                                            busyFirstHops);
                retry.exclude.addAll(unusable);
                rv = selectHopsWithRetry(settings, length, params, retry);
                if (rv.size() < length) {
                    rv = applyShortfallFallbacks(settings, rv, length, params, retry);
                }
                if (!rv.isEmpty()) {
                    rv = finalizeSelection(settings, rv, isInbound);
                }
            }
        } else {
            rv = new ArrayList<>(1);
            rv = finalizeSelection(settings, rv, isInbound);
        }
        // finalizeSelection's own ghost/banned safety net runs after the
        // shortfall ladder, so it can shrink a size the ladder already
        // approved. Never emit a peer that turned unusable mid-selection:
        // finalizeSelection has already removed it, so the survivors are
        // clean and the selection is structurally sound.
        //
        // The ladder already treats a short tunnel as an acceptable outcome
        // (applyShortfallFallbacks exists for exactly that), so a minor
        // shortfall is not a reason to throw the whole selection away.
        // Discarding it is what used to starve pools: a starved pool requests
        // *minimum* length, which leaves zero slack, so a single peer turning
        // unreliable mid-selection discarded the endpoint and every valid hop
        // and forced a full redraw -- repeated on every attempt while churn
        // kept peers tripping the reliability gate. Only a structurally
        // unusable selection is discarded.
        int min = minRequestedLength(settings);
        // Pre-finalize size, for the debug line only; finalizeSelection may have redrawn.
        int approved = rv.size();
        if (shouldDiscardShortSelection(rv.size(), min)) {
            if (log.shouldWarn()) {
                log.warn("Client pool selection for " + settings.getDestinationNickname() +
                         " is unusable -> Discarding for a redraw"
                         + "\n* " + (isInbound ? "Inbound" : "Outbound")
                         + " * Hops: " + (rv.size() - 1) + " of " + min);
            }
            return Collections.emptyList();
        }
        if (log.shouldDebug() && rv.size() - 1 < min) {
            log.debug("Client pool selection for " + settings.getDestinationNickname() +
                      " accepted short -> " + (rv.size() - 1) + "/" + min + " hops, " +
                      approved + " approved (" + (isInbound ? "Inbound" : "Outbound") + ")");
        }
        return rv;
    }

    /**
     * <p>Minimum non-self hops a selection needs to be buildable at all: the peer
     * adjacent to us (IBGW for inbound, our first hop for outbound) and the far
     * endpoint. Matches the {@code keepAtLeast} floor
     * {@link #dropUnreliable} already uses.
     *
     * @since 0.9.71+
     */
    static final int MIN_STRUCTURAL_NON_SELF_HOPS = 2;

    /**
     * <p>Whether a post-finalize selection is too short to build and must be
     * discarded for a redraw.
     * <p>Pure decision helper for the shortfall guard in {@code selectPeers()},
     * extracted for unit testing. A selection is discarded only when it holds
     * fewer than {@link #MIN_STRUCTURAL_NON_SELF_HOPS} non-self hops — that is,
     * when it cannot form a tunnel regardless of what was requested. Anything
     * longer is returned as a short tunnel, which the shortfall ladder already
     * produces deliberately; discarding those to force a redraw converts a
     * one-hop shortfall into a whole lost build cycle, and at minimum length
     * (what a starved pool asks for) there is no slack to absorb it.
     *
     * @param rvSize selection size after {@code finalizeSelection}, including self
     * @param min minimum requested tunnel length, from {@link #minRequestedLength}
     * @return true if the selection must be discarded for a redraw
     * @since 0.9.71+
     */
    static boolean shouldDiscardShortSelection(int rvSize, int min) {
        int nonSelf = rvSize - 1;
        if (nonSelf >= MIN_STRUCTURAL_NON_SELF_HOPS)
            return false;   // structurally sound; a short tunnel is acceptable
        return nonSelf < min;
    }

    /**
     * <p>Draws every hop, drops unsuitable peers (ghost and banlisted), and
     * redraws once from a fresh exclusion set when filtering emptied the
     * selection.  The retry is what turns "all chosen peers were unusable"
     * from a wasted build cycle into a usable tunnel.
     *
     * @param settings the pool's settings, supplying tunnel length, variance,
     *                 depth, bandwidth and IP restriction for this selection
     * @param length tunnel length being built
     * @param params shared selection parameters
     * @param ex live exclusions, mutated so a retry cannot re-pick rejects
     * @return ordered hops, endpoint first; empty when nothing usable exists
     * @since 0.9.71+
     */
    private List<Hash> selectHopsWithRetry(TunnelPoolSettings settings, int length, SelectionParams params,
                                           SelectionExclusions ex) {
        List<Hash> rv = selectHops(settings, length, params, ex);
        if (rv.isEmpty()) {return rv;}
        List<Hash> before = new ArrayList<>(rv);
        rv = filterBannedPeers(filterGhostPeers(rv));
        if (!rv.isEmpty()) {return rv;}
        // Every selected peer was unsuitable — exclude them so the redraw
        // cannot pick them again, then try once more.
        ex.exclude.addAll(before);
        rv = selectHops(settings, length, params, ex);
        if (rv.isEmpty()) {return rv;}
        before = new ArrayList<>(rv);
        rv = filterBannedPeers(filterGhostPeers(rv));
        if (rv.isEmpty()) {ex.exclude.addAll(before);}
        return rv;
    }

    /**
     * <p>Single-hop or multi-hop selection for one tunnel length. Never null.
     *
     * @param settings the pool's settings, deciding the single- or multi-hop path
     * @param length tunnel length being built; 1 selects a single hop
     * @param params shared selection parameters for this attempt
     * @param ex live exclusions, mutated by whichever path runs
     * @return ordered hops with the endpoint first, empty if nothing usable was found
     */
    private List<Hash> selectHops(TunnelPoolSettings settings, int length, SelectionParams params,
                                  SelectionExclusions ex) {
        // Room for the hops plus the first-hop candidate batch. ArraySet is fixed-capacity
        // and throws SetFullException on overflow, so the batch size has to be
        // accounted for here or a short tunnel overflows on the first hop fetch.
        ArraySet<Hash> matches = new ArraySet<>(length + FIRST_HOP_CANDIDATES);
        if (length == 1) {return selectSingleHop(settings, length, params, ex, matches);}
        return selectMultiHop(settings, length, params, ex, matches);
    }

    /**
     * <p>Compute the shared selection parameters: tier priority, closest-hop checks,
     * hidden flags and the IP restriction.
     *
     * @param settings the pool's settings, source of the configured IP restriction
     * @param length tunnel length being built; a length of 1 or less clears the IP
     *               restriction outright
     * @param isInbound true for an inbound tunnel, which decides which of the two
     *                  hidden flags is set
     * @return the parameters shared by every hop selection of this attempt
     */
    private SelectionParams computeSelectionParams(TunnelPoolSettings settings, int length, boolean isInbound) {
        // Cache buildSuccess to avoid repeated expensive calls
        double buildSuccess = ctx.profileOrganizer().getTunnelBuildSuccess();
        // Three separate build-success decisions, deliberately at different thresholds:
        //   useHighCapPrimary (< 40%) — which tier LEADS the first-hop batch, and which
        //     one the stress fallbacks trust. Speed-ranked peers overload and reject
        //     while HighCapacity peers have completed tunnels, so below this the proven
        //     ranking leads.
        //   shouldWidenBothTiers (< 50%, or Fast < 300) — whether the batch is completed
        //     from BOTH tiers instead of one. See selectFirstHop.
        //   CONNECTING_PREF_BUILD_SUCCESS (< 60%) — whether the quality loop may accept a
        //     merely connecting peer on its first attempts.
        // Ordered most-degraded first, so recovery unwinds them in reverse: HighCapacity
        // leads, then the batch widens to both tiers, and only then is the transport bar
        // relaxed. A router must never narrow its peer pool while simultaneously asking
        // more of each peer.
        boolean useHighCapPrimary = buildSuccess < ATTACK_THRESHOLD;
        String strat = getStrategy();
        if (STRATEGY_RELIABILITY.equals(strat)) {
            useHighCapPrimary = true;
        } else if (STRATEGY_DIVERSITY.equals(strat)) {
            useHighCapPrimary = buildSuccess < SEVERE_ATTACK_THRESHOLD;
        }

        // special cases
        boolean v6Only = isIPv6Only();
        boolean ntcpDisabled = isNTCPDisabled();
        boolean ssuDisabled = isSSUDisabled();
        // for these cases, check the closest hop up front,
        // otherwise, will be done in checkTunnel() at the end
        boolean checkClosestHop = v6Only || ntcpDisabled || ssuDisabled;
        boolean hidden = inboundHopMustBeConnected();
        boolean hiddenInbound = hidden && isInbound;
        boolean hiddenOutbound = hidden && !isInbound;
        int ipRestriction = ipRestrictionFor(settings, length, buildSuccess,
                                             ctx.getBooleanProperty("i2np.allowLocal"));
        MaskedIPSet ipSet = ipRestriction > 0 ? new MaskedIPSet(16) : null;
        return new SelectionParams(isInbound, buildSuccess, useHighCapPrimary, checkClosestHop,
                                   hidden, hiddenInbound, hiddenOutbound, ipRestriction, ipSet);
    }

    /**
     * <p>The subnet-diversity mask in force for one tunnel build: the number of
     * leading address bytes compared when rejecting a peer that shares a subnet,
     * port or family with a hop already chosen. 0 disables the gate.
     * <p>
     * While build success is in attack territory the gate is loosened by matching
     * a <em>finer</em> prefix, not a coarser one: 2 rejects a peer sharing a /16
     * with a hop, 3 only one sharing a /24. Subtracting instead — which this used
     * to do, on a comment about improving diversity — compared /8s and rejected
     * strictly more peers, the opposite of what a collapsing pool needs. Capped at
     * 4, an exact-address match.
     * <p>Pure decision — no context access, safe for unit tests.
     *
     * @param settings the pool's settings, source of the configured restriction
     * @param length tunnel length being built; a single hop has no second peer to
     *               be diverse from, so the gate is off
     * @param buildSuccess the tunnel build success ratio, fetched once per selection
     * @param allowLocal the {@code i2np.allowLocal} property, which turns the gate
     *                   off entirely so local peers may share an address
     * @return the mask to use, 0-4; 0 means no restriction
     * @since 0.9.72+
     */
    static int ipRestrictionFor(TunnelPoolSettings settings, int length, double buildSuccess, boolean allowLocal) {
        if (allowLocal || length <= 1)
            return 0;
        int ipRestriction = settings.getIPRestriction();
        if (ipRestriction > 0 && buildSuccess < ATTACK_THRESHOLD)
            ipRestriction = Math.min(4, ipRestriction + 1);
        return ipRestriction;
    }

    /**
     * <p>Build the lazy Excluder with client/shared cooldowns, first/last peer and pool
     * diversity exclusions.
     *
     * @param settings the pool's settings, source of the destination and of the
     *                 first/last peer exclusions
     * @param isInbound true to use the inbound pool and its cooldown bookkeeping
     * @param buildSuccess the tunnel build success ratio in [0.0, 1.0], fetched once
     *                     per selection
     * @param length tunnel length being built, used to decide whether first-hop
     *               cooldowns may be relaxed
     * @param busyFirstHops first hops the executor would hold a build back from,
     *                      kept out of gateway selection only, may be null
     * @return the exclusions to apply while selecting this tunnel's hops
     */
    private SelectionExclusions buildExclusions(TunnelPoolSettings settings, boolean isInbound,
                                                double buildSuccess, int length,
                                                Set<Hash> busyFirstHops) {
        // Excluder is lazy — contains() auto-classifies and tracks reasons.
        // Don't copy to HashSet or reason tracking is lost.
        Excluder excluder = new Excluder(isInbound, false, buildSuccess);
        Set<Hash> exclude = excluder;

        // This pool, fetched once: feeds both the cooldown-relax decision
        // and the per-pool diversity pass below.
        Hash dest = settings.getDestination();
        TunnelPool pool = null;
        if (dest != null) {
            TunnelManagerFacade tmf = ctx.tunnelManager();
            pool = isInbound ? tmf.getInboundPool(dest)
                             : tmf.getOutboundPool(dest);
        }

        // Check shared peer cooldowns (from checkTunnel failures across ALL pools).
        // Filter expired entries at read time instead of mutating the shared map
        // on every selection: the exclusion window is identical and concurrent
        // selections no longer sweep the map (which is iterated by other
        // selectors too). Bulk hygiene is handled by prunePeerMaps() when a
        // map exceeds its size cap.
        long nowCooldown = ctx.clock().now();
        long sharedCooldownCutoff = nowCooldown - PEER_SELECTION_COOLDOWN_MS;
        int peerCooldownExcluded;
        Set<Hash> firstHopCooldowns = null;
        // The map is shared across every pool, so collect the fresh entries once
        // and then decide where they apply: another pool's failed tunnel tests
        // can cool enough peers to empty this pool's candidate tier.
        Set<Hash> cooledPeers = new HashSet<Hash>(8);
        peerCooldownExcluded = addFreshCooldownExclusions(_peerCooldowns, sharedCooldownCutoff, cooledPeers);
        int fastCount = ctx.profileOrganizer().getFastPeerCount();
        if (peerCooldownExcluded > 0) {
            if (shouldRelaxCooldownToFirstHop(pool != null ? pool.getUsableTunnelCount() : -1,
                                              pool != null ? pool.getEffectiveTarget() : -1,
                                              length) ||
                exclusionConsumesTier(peerCooldownExcluded, fastCount)) {
                // Short pool: keep shared cooldowns out of the base
                // exclude set — a pool that cannot fill half its target has cooled
                // peers able to fill every middle/last slot, and freezing all hops
                // on one checkTunnel cooldown starves selection outright.
                // The cooled peers are filtered at first-hop selection instead, where
                // the build actually talks to them.
                firstHopCooldowns = cooledPeers;
            } else {
                exclude.addAll(cooledPeers);
            }
        }
        // firstHopFails entries expire lazily in isFirstHopFailing() /
        // hasRecoveredFromFailure() and are bulk-pruned by prunePeerMaps();
        // no per-selection sweep needed. They filter first-hop selection only.
        int firstHopFailCount = _firstHopFails.size();

        // Add first peer exclusions for diversity
        Set<Hash> firstPeerExclusions = settings.getFirstPeerExclusions();
        if (firstPeerExclusions != null && !firstPeerExclusions.isEmpty()) {
            exclude.addAll(firstPeerExclusions);
        }
        // Add last peer exclusions for diversity - prevent same peer as first and last hop
        Set<Hash> lastPeerExclusions = settings.getLastPeerExclusions();
        if (lastPeerExclusions != null && !lastPeerExclusions.isEmpty()) {
            exclude.addAll(lastPeerExclusions);
        }
        // Per-pool diversity: exclude peers already in an active tunnel of this pool.
        // No peer should appear in more than 1 tunnel of the same pool.
        // Always enforce peer diversity (prevents pool-local circular dependency);
        // relax only IP restriction via getIPRestriction() under attack, not
        // peer identity — relaxing identity causes pool-local correlated failures.
        if (pool != null) {
            Set<Hash> poolPeers = getPeersInPool(ctx, pool);
            exclude.addAll(poolPeers);
        }
        // Cross-pool diversity: when the fast tier is large enough (> 300),
        // exclude peers in ANY active tunnel across ALL pools. This forces
        // each pool to use different fast peers, driving peer variability
        // and ensuring fast peers accumulate tunnel history for proper
        // retention/demotion evaluation. Below the threshold, only per-pool
        // diversity is enforced to avoid starving pools.
        // Under stress (< 60% build success), skip cross-pool exclusion —
        // availability matters more than diversity when builds are degrading.
        // Also skip when cross-pool exclusion would consume most of the fast
        // tier: natural pool-local diversity already provides variability when
        // most fast peers are in active tunnels.
        if (fastCount > CROSS_POOL_DIVERSITY_THRESHOLD
            && buildSuccess >= CROSS_POOL_BUILD_SUCCESS_MIN) {
            Set<Hash> allActive = getPeersInAllPools(ctx);
            if (!exclusionConsumesTier(allActive.size(), fastCount)) {
                exclude.addAll(allActive);
            } else if (log.shouldDebug()) {
                log.debug("Cross-pool exclusion skipped: " + allActive.size() + " of " + fastCount +
                          " fast peers in active tunnels (ratio exceeds " + CROSS_POOL_EXCLUSION_RATIO + ")");
            }
        }
        return new SelectionExclusions(excluder, exclude,
                                       peerCooldownExcluded, firstHopFailCount, firstPeerExclusions,
                                       firstHopCooldowns, busyFirstHops);
    }

    /**
     * <p>Whether an exclusion set takes too much of a peer tier to be worth applying.
     * <p>The exclusions are built from state shared across every pool: one pool's
     * failed tunnel test cools a peer for all of them, and every pool's active
     * tunnels are candidates for a diversity exclusion. A set that removes half
     * the tier leaves the quality ladder choosing from the remainder, and a
     * first hop drawn from a fraction of a tier is how a healthy network starts
     * reporting no first hop at all.
     *
     * @param count peers the exclusion would remove
     * @param tierSize peers the tier holds
     * @return true when the exclusion takes {@link #CROSS_POOL_EXCLUSION_RATIO}
     *         or more of the tier
     * @since 0.9.72+
     */
    static boolean exclusionConsumesTier(int count, int tierSize) {
        return tierSize > 0 && count >= tierSize * CROSS_POOL_EXCLUSION_RATIO;
    }

    /**
     * <p>Whether shared peer cooldowns should be relaxed to a first-hop-only
     * filter: when the pool cannot fill half its target, excluding
     * checkTunnel-cooled peers from every hop can leave no selectable path at
     * all.  The cooled peers stay filtered at first-hop selection
     * (where the build actually contacts them). Middle and last hops may use
     * them. Single-hop tunnels (no multi-hop quality loop) and unknown pools
     * (negative count) never relax. The half-target test is the same short-pool
     * threshold the pool itself uses to widen its build cap.
     *
     * @param usableTunnels usable tunnels in this pool, or -1 when the pool
     *                      is unknown
     * @param target the pool's tunnel target, or -1 when unknown
     * @param length tunnel length being selected for
     * @return true when cooldowns should apply to the first hop only
     * @since 0.9.71+
     */
    static boolean shouldRelaxCooldownToFirstHop(int usableTunnels, int target, int length) {
        return length > 1 && usableTunnels >= 0 &&
               (usableTunnels <= 1 || (target > 0 && usableTunnels < target / 2));
    }

    /**
     * <p>Select the single hop of a 1-hop tunnel (with hidden-inbound special case).
     *
     * @param settings the pool's settings; not consulted on this path
     * @param length tunnel length, used as the draw size for the fallback tiers
     * @param params shared selection parameters, deciding the hidden and closest-hop
     *               paths
     * @param ex live exclusions; the wrapped exclude set is written back for the
     *           shortfall fallback
     * @param matches the pre-sized accumulator the tier draws fill
     * @return the hop in a list, empty when no tier could supply a peer
     */
    private List<Hash> selectSingleHop(TunnelPoolSettings settings, int length, SelectionParams params,
                                       SelectionExclusions ex, ArraySet<Hash> matches) {
        Set<Hash> exclude = ex.exclude;
        // closest-hop restrictions
        if (params.checkClosestHop) {exclude = getClosestHopExclude(params.isInbound, exclude);}
        if (params.isInbound) {exclude = new IBGWExcluder(exclude);}
        else {exclude = new OBEPExcluder(exclude);}
        // 1-hop, IP restrictions not required here
        if (params.hiddenInbound) {
            if (ctx.getBooleanProperty(PROP_LEGACY_SELECTION)) {
                ctx.profileOrganizer().selectActiveNotFailingPeers(1, exclude, matches);
            } else {
                // Priority: HighCap > Fast > Active > NotFailing
                ctx.profileOrganizer().selectHighCapacityPeers(1, exclude, matches);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectFastPeers(1, exclude, matches);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectActiveNotFailingPeers(1, exclude, matches);
                }
            }
        }
        if (matches.isEmpty()) {
            if (ctx.getBooleanProperty(PROP_LEGACY_SELECTION)) {
                ctx.profileOrganizer().selectFastPeers(length, exclude, matches);
            } else {
                // Fallback tiers: HighCap > Fast > Active > NotFailing > All
                ctx.profileOrganizer().selectHighCapacityPeers(length, exclude, matches);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectFastPeers(length, exclude, matches);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectActiveNotFailingPeers(length, exclude, matches);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectNotFailingPeers(length, exclude, matches, false, 0, null);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectAllNotFailingPeers(length, exclude, matches, false);
                }
            }
            // Filter: remove peers that are in the exclude set
            // For outbound single-hop, prefer peers with transport connections
            matches.removeAll(exclude);
        }
        matches.remove(ctx.routerHash());
        // Shortfall fallback below reuses the (wrapped) exclude
        ex.exclude = exclude;
        return new ArrayList<>(matches);
    }

    /**
     * <p>Select all hops of a multi-hop tunnel: last hop, middle hops, then first
     * hop.  rv ends up [endpoint .. first hop]. The vetted first hop is recorded
     * on {@code ex} so a shortfall fill inserts middles before it instead of
     * shifting roles.  A missing first hop is logged and left for that fill —
     * discarding the whole selection would waste a usable endpoint and middles.
     *
     * @param settings the pool's settings, source of the random key and the destination
     *                 used for sub-tier placement
     * @param length tunnel length being built, two or more
     * @param params shared selection parameters for this attempt
     * @param ex live exclusions; the vetted first hop is recorded on it
     * @param matches scratch accumulator, cleared and reused for each hop group
     * @return the hops ordered endpoint first, empty if no last hop was found
     */
    private List<Hash> selectMultiHop(TunnelPoolSettings settings, int length, SelectionParams params,
                                      SelectionExclusions ex, ArraySet<Hash> matches) {
        // build a tunnel using 4 subtiers.
        // For a 2-hop tunnel, the first hop comes from subtiers 0-1 and the last from subtiers 2-3.
        // For a longer tunnels, the first hop comes from subtier 0, the middle from subtiers 2-3, and the last from subtier 1.
        List<Hash> rv = new ArrayList<>(length + 1);
        SessionKey randomKey = settings.getRandomKey();
        ex.firstHop = null;
        // OBEP or IB last hop
        // group 0 or 1 if two hops, otherwise group 0
        Set<Hash> lastHopExclude = buildLastHopExclude(params, ex.exclude);
        if (!selectLastHop(settings, length, params, randomKey, lastHopExclude, ex.exclude, matches)) {
            // selectLastHop already logged the reason
            return Collections.emptyList();
        }
        matches.remove(ctx.routerHash());
        ex.exclude.addAll(matches);
        rv.addAll(matches);
        matches.clear();
        if (length > 2) {
            selectMiddleHops(length, params, randomKey, ex, matches, rv);
        }
        selectFirstHop(length, params, randomKey, ex, matches);
        matches.remove(ctx.routerHash());
        if (!matches.isEmpty()) {
            ex.firstHop = matches.get(0);
            rv.addAll(matches);
        } else if (log.shouldWarn() &&
                   shouldWarnNoFirstHop(ctx.router() != null ? ctx.router().getUptime() : 0L,
                                        _noFirstHopWarnTime,
                                        settings.getDestinationNickname() +
                                        (params.isInbound ? " inbound" : " outbound"),
                                        ctx.clock().now())) {
            log.warn(firstHopFallbackRow(settings.getDestinationNickname(),
                                         params.isInbound, length));
        }
        return rv;
    }

    /**
     * <p>Build the last-hop exclusion set: closest-hop wrapped for inbound, OBEP
     * wrapped for outbound.
     *
     * @param params shared selection parameters, deciding the wrapper and whether the
     *               closest-hop check applies
     * @param exclude the live exclusion set to wrap
     * @return the wrapped exclusions used when picking the last hop
     */
    private Set<Hash> buildLastHopExclude(SelectionParams params, Set<Hash> exclude) {
        Set<Hash> lastHopExclude;
        if (params.isInbound) {
            if (params.checkClosestHop && !params.hidden) {
                // exclude existing OBEPs to get some diversity ?
                // closest-hop restrictions
                lastHopExclude = getClosestHopExclude(true, exclude);
            } else {lastHopExclude = exclude;}
            if (log.shouldInfo()) {
                log.info(selectingLine("the closest hop of an inbound tunnel", "a fast peer",
                                       lastHopExclude));
            }
        } else {
            lastHopExclude = new OBEPExcluder(exclude);
            if (log.shouldInfo()) {
                log.info(selectingLine("the outbound endpoint", "a fast peer", lastHopExclude));
            }
        }
        return lastHopExclude;
    }

    /**
     * <p>Select the last hop (hidden-inbound closest hop, hidden-outbound OBEP, or
     * normal OBEP).
     *
     * @param settings the pool's settings, source of the destination whose inbound pool
     *                 is consulted
     * @param length tunnel length being built, used for the two-hop sub-tier split
     * @param params shared selection parameters, deciding which last-hop role applies
     * @param randomKey the tunnel's random key for sub-tier placement, not consulted
     *                  here
     * @param lastHopExclude wrapped exclusions (closest-hop / OBEP role checks)
     * @param rawExclude the unwrapped exclusion set, used only for the final
     *                   recovery pass when the wrapper excluded every candidate
     * @param matches accumulator filled with the chosen last hop
     * @return false to abort the selection
     */
    private boolean selectLastHop(TunnelPoolSettings settings, int length, SelectionParams params,
                                  SessionKey randomKey, Set<Hash> lastHopExclude, Set<Hash> rawExclude,
                                  ArraySet<Hash> matches) {
        if (params.hiddenInbound) {
            // IB closest hop
            if (log.shouldInfo()) {
                log.info(selectingLine("the hidden inbound tunnel's closest hop",
                                       "a fast, non-failing peer", lastHopExclude));
            }
            if (ctx.getBooleanProperty(PROP_LEGACY_SELECTION)) {
                ctx.profileOrganizer().selectActiveNotFailingPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                }
            } else {
                // Priority: HighCap > Fast > Active > NotFailing
                ctx.profileOrganizer().selectHighCapacityPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectActiveNotFailingPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                }
                if (matches.isEmpty()) {
                    // Fallback to any not-failing peer if active not available
                    if (log.shouldDebug()) {
                        log.debug("No active peers found, falling back to any non-failing peers");
                    }
                    ctx.profileOrganizer().selectNotFailingPeers(1, lastHopExclude, matches, false, params.ipRestriction, params.ipSet);
                }
                if (matches.isEmpty()) {
                    // Fallback to all peers as last resort
                    if (log.shouldDebug()) {
                        log.debug("No non-failing peers found, falling back to all peers");
                    }
                    ctx.profileOrganizer().selectAllNotFailingPeers(1, lastHopExclude, matches, false);
                }
            }
            if (matches.isEmpty()) {
                // Emergency: try all-not-failing before giving up
                if (log.shouldDebug()) {
                    log.debug("No peers found after standard fallbacks -> Attempting emergency all-peers fallback");
                }
                ctx.profileOrganizer().selectAllNotFailingPeers(1, lastHopExclude, matches, false);
            }
            // Falling through to the shared raw-exclusion recovery below.
        } else if (params.hiddenOutbound) {
            // OBEP
            // check for hidden and outbound, and the paired (inbound) tunnel is zero-hop
            // if so, we need the OBEP to be connected to us, so we get the build reply back
            // This should be rare except at startup
            TunnelManagerFacade tmf = ctx.tunnelManager();
            TunnelPool tp = tmf.getInboundPool(settings.getDestination());
            boolean pickFurthest;
            if (tp != null) {
                pickFurthest = true;
                TunnelPoolSettings tps = tp.getSettings();
                if (!isZeroHopSettings(tps)) {
                    List<TunnelInfo> tunnels = tp.listTunnels();
                    if (!tunnels.isEmpty()) {
                        pickFurthest = !hasTunnelLongerThanOne(tp);
                    } else {
                        // no tunnels in the paired tunnel pool
                        // BuildRequester will be using exploratory
                        tp = tmf.getInboundExploratoryPool();
                        tps = tp.getSettings();
                        pickFurthest = isZeroHopSettings(tps) || !hasTunnelLongerThanOne(tp);
                    }
                }
            } else {pickFurthest = false;} // shouldn't happen
            if (pickFurthest) {
                if (log.shouldInfo()) {
                    log.info(selectingLine("the hidden outbound tunnel's endpoint",
                                           "a non-failing peer", lastHopExclude));
                }
                if (ctx.getBooleanProperty(PROP_LEGACY_SELECTION)) {
                    ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                } else {
                    // Priority: HighCap > Fast > Active > NotFailing
                    ctx.profileOrganizer().selectHighCapacityPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                    if (matches.isEmpty()) {
                        ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                    }
                    if (matches.isEmpty()) {
                        ctx.profileOrganizer().selectActiveNotFailingPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                    }
                    if (matches.isEmpty()) {
                        // Fallback to non-failing peers
                        ctx.profileOrganizer().selectNotFailingPeers(1, lastHopExclude, matches, false, params.ipRestriction, params.ipSet);
                        if (matches.isEmpty() && log.shouldDebug()) {
                            log.debug("No active peers found for OutboundEndpoint, falling back to all peers");
                        }
                    }
                    if (matches.isEmpty()) {
                        // Final fallback to all peers
                        ctx.profileOrganizer().selectAllNotFailingPeers(1, lastHopExclude, matches, false);
                    }
                }
                if (!matches.isEmpty()) {
                    ctx.commSystem().exemptIncoming(matches.get(0));
                }
            } else {
                // Same tier ladder as the pickFurthest path; a single Fast pass
                // left hidden-outbound endpoint selection with no recovery at all.
                ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectHighCapacityPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectActiveNotFailingPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectAllNotFailingPeers(1, lastHopExclude, matches, false);
                }
            }
        } else {
            // OBEP: prefer HighCapacity (includes floodfill/capable peers) for
            // reliable last-hop message delivery.  Floodfill peers have proven
            // NetDB lookup ability and high bandwidth, giving the best chance
            // that the tunnel's last hop can deliver the SYN to the destination's
            // inbound gateway.  HighCapacity already excludes slow L/M tiers
            // which is where BAD floodfills cluster, so we get GOOD/OK floodfills
            // without duplicating FloodfillPeerSelector's full classification.
            // Fall back to connected peers for fast build latency, then standard tiers.
            ctx.profileOrganizer().selectHighCapacityPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectActiveNotFailingPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
            }
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectFastPeers(1, lastHopExclude, matches, params.ipRestriction, params.ipSet);
            }
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectNotFailingPeers(1, lastHopExclude, matches, false, 0, null);
            }
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectAllNotFailingPeers(1, lastHopExclude, matches, false);
            }
        }
        if (matches.isEmpty()) {
            // The closest-hop / OBEP wrapper may have excluded every candidate
            // (a busy router excludes most of the fast tier).  Retry against the
            // raw set before giving up: an endpoint-less tunnel cannot build at
            // all, so role exclusions are worth relaxing here alone.
            //
            // Only the role wrapper is relaxed. The IP restriction and set are
            // still honoured, because they express a hard network policy
            // (no US peers, say) rather than a preference about this hop's role.
            if (log.shouldWarn()) {
                log.warn("No client pool endpoint peer under role exclusions"
                         + " -> Retrying against raw exclusions");
            }
            ctx.profileOrganizer().selectAllNotFailingPeers(1, rawExclude, matches, false,
                    params.ipRestriction, params.ipSet);
        }
        if (matches.isEmpty()) {
            if (log.shouldWarn()) {
                log.warn("No client pool endpoint peer after all fallbacks -> Aborting the selection");
            }
            return false;
        }
        return true;
    }

    /**
     * <p>Select the middle hop(s) of a tunnel longer than 2 hops, subtiers 2-3,
     * quality-ordered.
     *
     * @param length tunnel length; the middle count is length minus two
     * @param params shared selection parameters, deciding which tier leads the draw
     * @param randomKey key used to order the chosen middles, so their sequence is
     *                  specific to this tunnel
     * @param ex live exclusions, extended with the peers chosen here
     * @param matches accumulator for the middle draws, cleared on the way out
     * @param rv the hop list built so far; the ordered middles are appended to it
     */
    private void selectMiddleHops(int length, SelectionParams params, SessionKey randomKey,
                                  SelectionExclusions ex, ArraySet<Hash> matches, List<Hash> rv) {
        // middle hop(s)
        // group 2 or 3
        if (log.shouldInfo()) {
            log.info(selectingLine("the middle hops of a client tunnel", null, ex.exclude));
        }
        int middleCount = length - 2;

        if (params.useHighCapPrimary) {
            ctx.profileOrganizer().selectHighCapacityPeers(middleCount, ex.exclude, matches, params.ipRestriction, params.ipSet);
            if (matches.size() < middleCount) {
                ctx.profileOrganizer().selectFastPeers(middleCount, ex.exclude, matches, params.ipRestriction, params.ipSet);
            }
            if (matches.size() < middleCount) {
                ctx.profileOrganizer().selectFastPeers(middleCount, ex.exclude, matches, 0, null);
            }
        } else {
            ctx.profileOrganizer().selectFastPeers(middleCount, ex.exclude, matches, params.ipRestriction, params.ipSet);
            // IP-restricted pass may not find enough; escalate to
            // unrestricted pass below.
            if (matches.size() < middleCount) {
                ctx.profileOrganizer().selectFastPeers(middleCount, ex.exclude, matches, 0, null);
            }
            if (matches.size() < middleCount) {
                ctx.profileOrganizer().selectNotFailingPeers(middleCount, ex.exclude, matches, false, 0, null);
            }
        }
        if (matches.size() < middleCount) {
            ctx.profileOrganizer().selectHighBandwidthPeers(middleCount, ex.exclude, matches, false, 0, null);
        }
        if (matches.size() < middleCount && ctx.getBooleanProperty(PROP_LEGACY_SELECTION)) {
            ctx.profileOrganizer().selectFastPeers(middleCount, ex.exclude, matches, 0, null);
        } else if (matches.size() < middleCount) {
            // Priority: HighCap > Active > NotFailing > AllNotFailing
            int needed = middleCount - matches.size();
            ArraySet<Hash> fallback = new ArraySet<>(needed);
            ctx.profileOrganizer().selectHighCapacityPeers(needed, ex.exclude, fallback, 0, null);
            fallback.remove(ctx.routerHash());
            if (!fallback.isEmpty()) {
                matches.addAll(fallback);
            }
        }
        if (matches.size() < middleCount) {
            int needed = middleCount - matches.size();
            ArraySet<Hash> fallback = new ArraySet<>(needed);
            ctx.profileOrganizer().selectActiveNotFailingPeers(needed, ex.exclude, fallback, 0, null);
            fallback.remove(ctx.routerHash());
            if (!fallback.isEmpty()) {
                matches.addAll(fallback);
            }
        }
        if (matches.size() < middleCount) {
            int needed = middleCount - matches.size();
            ArraySet<Hash> fallback = new ArraySet<>(needed);
            ctx.profileOrganizer().selectNotFailingPeers(needed, ex.exclude, fallback, false, 0, null);
            fallback.remove(ctx.routerHash());
            if (!fallback.isEmpty()) {
                matches.addAll(fallback);
            }
        }
        if (matches.size() < middleCount) {
            int needed = middleCount - matches.size();
            ArraySet<Hash> fallback = new ArraySet<>(needed);
            ctx.profileOrganizer().selectAllNotFailingPeers(needed, ex.exclude, fallback, false);
            fallback.remove(ctx.routerHash());
            if (!fallback.isEmpty()) {
                matches.addAll(fallback);
            }
        }
        matches.remove(ctx.routerHash());
        if (matches.size() > 1) {
            List<Hash> ordered = new ArrayList<>(matches);
            orderPeers(ordered, randomKey);
            rv.addAll(ordered);
        } else {
            rv.addAll(matches);
        }
        ex.exclude.addAll(matches);
        matches.clear();
    }

    /**
     * <p>Whether this candidate is a first hop the executor would hold a new build
     * back from: one already carrying {@link BuildExecutor#MAX_BUILDS_PER_FIRST_HOP}
     * builds of ours, or one this pass has already picked a gateway for.
     * <p>Kept out of gateway selection only: the guard exists so build requests do
     * not stack on one peer and slow each other down, so the same peer stays
     * eligible for the middle and last slots of the tunnel. Pure and static so the
     * rule can be pinned without a router.
     *
     * @param busyFirstHops the first hops held out of gateway selection, null when
     *                      the caller has none to report
     * @param candidate the peer being considered for the first hop
     * @return true to reject this candidate as a first hop
     * @since 0.9.72+
     */
    static boolean isBusyFirstHop(Set<Hash> busyFirstHops, Hash candidate) {
        return busyFirstHops != null && busyFirstHops.contains(candidate);
    }

    /**
     * <p>The exclusion set a first-hop candidate query should use: the caller's
     * exclusions plus the first hops the executor would hold a build back from.
     * <p>Holding those hops out of the query, rather than testing them after the
     * batch arrives, is what makes the quality loop's budget buy anything. The
     * ordering takes the best build record first, and the peers with the best record
     * are the ones we are constantly building to, so a batch of four drawn without
     * this filter came back full of hops the loop then rejected: 8,003 rejections
     * reading "It already carries another build" in six minutes on a live router,
     * 283 selections that spent all sixteen attempts and accepted nobody, and every
     * client pool falling back to a leftover hop.
     *
     * @param exclude the caller's exclusions, never null
     * @param busyFirstHops first hops held out of gateway selection, may be null or
     *                      empty
     * @return the combined exclusions, or {@code exclude} itself when there is
     *         nothing to add
     * @since 0.9.72+
     */
    static Set<Hash> firstHopCandidateExclusions(Set<Hash> exclude, Set<Hash> busyFirstHops) {
        if (busyFirstHops == null || busyFirstHops.isEmpty())
            return exclude;
        Set<Hash> rv = new HashSet<>(exclude.size() + busyFirstHops.size() + 1);
        rv.addAll(exclude);
        rv.addAll(busyFirstHops);
        return rv;
    }

    /**
     * <p>Select the first hop, IBGW for inbound and the closest outbound peer otherwise,
     * with a quality loop and pre-connect.
     *
     * @param length tunnel length, not consulted on this path
     * @param params shared selection parameters: tier priority, hidden flags and the IP
     *               restriction
     * @param randomKey the tunnel's random key, used when refilling a rejected first hop
     * @param ex live exclusions; first-hop cooldowns are read from it and rejections are
     *           added back to it
     * @param matches accumulator filled with the chosen first hop, left empty if none
     *                passed the quality loop
     */
    private void selectFirstHop(int length, SelectionParams params, SessionKey randomKey,
                                SelectionExclusions ex, ArraySet<Hash> matches) {
        // IBGW or OB first hop. One record per pass: the old code wrote a second
        // "Selecting first hop for Inbound..." line beside the role line, so every
        // pass paid two INFO records to say the same thing.
        Set<Hash> exclude = ex.exclude;
        if (params.isInbound) {
            exclude = new IBGWExcluder(exclude);
            if (log.shouldInfo())
                log.info(selectingLine("the inbound gateway", null, exclude));
        } else {
            if (params.checkClosestHop) {
                exclude = getClosestHopExclude(false, exclude);
                if (log.shouldInfo())
                    log.info(selectingLine("the outbound gateway", "the peer closest to us", exclude));
            } else if (log.shouldInfo()) {
                log.info(selectingLine("the outbound gateway", null, exclude));
            }
        }
        // Prefer vetted HighCap/Fast peers first — they've been tested
        // and are more reliable for tunnel builds than random connected peers.
        //
        // A batch rather than one peer: the quality loop below can only iterate
        // while `matches` is non-empty, so fetching exactly one candidate means
        // one attempt per refill and the 16-attempt budget goes largely unspent.
        // One tier scan then serves several attempts. Only the accepted peer
        // survives — see trimToAcceptedFirstHop — so the extra candidates never
        // reach the tunnel.
        //
        // When shouldWidenBothTiers says so, the batch is completed from the
        // other tier rather than left short: Fast is speed-ranked and
        // HighCapacity is proven-reliability, and neither ranking is trustworthy
        // enough when success is low or the Fast tier is small to justify
        // choosing between them.
        // Keep the hops this pass is already building to out of the batch. They
        // were only tested inside the quality loop below, so the best-evidenced
        // peers - which the ordering hands back first, every pass - were drawn,
        // rejected and drawn again. See firstHopCandidateExclusions().
        Set<Hash> candidateExclude = firstHopCandidateExclusions(exclude, ex.busyFirstHops);
        if (matches.isEmpty()) {
            boolean widen = shouldWidenBothTiers(params.buildSuccess,
                                              ctx.profileOrganizer().getFastPeerCount());
            if (params.useHighCapPrimary) {
                ctx.profileOrganizer().selectHighCapacityPeers(FIRST_HOP_CANDIDATES,
                                                                candidateExclude, matches,
                                                                params.ipRestriction, params.ipSet);
                if (widen) {
                    topUpFromFastTier(params, candidateExclude, matches);
                }
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectNotFailingPeers(FIRST_HOP_CANDIDATES, candidateExclude, matches, false, 0, null);
                }
            } else {
                ctx.profileOrganizer().selectFastPeers(FIRST_HOP_CANDIDATES, candidateExclude, matches, params.ipRestriction, params.ipSet);
                if (widen) {
                    topUpFromHighCapacityTier(params, candidateExclude, matches);
                }
            }
            // Fallback to connected peers. KeepAlive job maintains active peer count
            // at all uptimes, so no startup leniency needed.
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectActiveNotFailingPeers(FIRST_HOP_CANDIDATES, candidateExclude, matches, 0, null);
            }
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectNotFailingPeers(FIRST_HOP_CANDIDATES, candidateExclude, matches, false, 0, null);
            }
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectAllNotFailingPeers(1, candidateExclude, matches, false);
            }
            // Last resort, without the in-flight hops held out: every tier above came
            // back empty once they were, so the only candidates left are busy ones,
            // and a hop that already carries a build still beats no build at all -
            // the dispatch guard re-rolls it, which is what the leftover path below
            // ends up doing today anyway.
            if (matches.isEmpty() && candidateExclude != exclude) {
                ctx.profileOrganizer().selectAllNotFailingPeers(1, exclude, matches, false);
            }
        }
        // Soft fallback: when all standard tiers fail, try peers that were
        // excluded ONLY for "no-signal" but have proven track records
        // (acceptance ratio > 50%, have been tested before).  These peers
        // are capable but simply haven't been contacted recently — better
        // than failing the build entirely.
        boolean softInStartup = isStartupGracePeriod(ctx);
        if (matches.isEmpty() && !softInStartup) {
            Set<Hash> softExclude = buildSoftFallbackExclude(candidateExclude, ex);
            if (softExclude.size() < candidateExclude.size()) {
                ctx.profileOrganizer().selectNotFailingPeers(1, softExclude, matches, false, 0, null);
                if (matches.isEmpty()) {
                    ctx.profileOrganizer().selectAllNotFailingPeers(1, softExclude, matches, false);
                }
                if (!matches.isEmpty() && log.shouldInfo()) {
                    log.info("Soft fallback: found peer bypassing no-signal exclusion: [" +
                             matches.get(0).toShortBase64() + "]");
                }
            }
        }
        // First-hop quality-loop bookkeeping, hoisted so the trim below can see the
        // outcome whether or not the loop ran. qualityAttempts counts the loop's
        // attempts across both the batch and any refills.
        int qualityAttempts = 0;
        Hash acceptedFirstHop = null;
        int acceptedTier = -1;
        int acceptedAttempt = -1;
        // Post-selection first-hop quality check.
        // Hard-fail gates: first-hop-failing peers, stale peers —
        // always reject regardless of startup state. Peers that
        // recently failed as first-hops are unlikely to succeed
        // again, and stale peers (no contact for hours) are likely
        // offline. During startup, still prefer established/connecting
        // peers first to avoid wasting build attempts on peers with
        // no transport session; only fall back to any selectable peer
        // when connected candidates are exhausted.
        if (!matches.isEmpty()) {
            // First-hop quality: prefer connected/established peers. Without this the
            // selector picks peers that look fast on paper but cannot actually receive
            // the build, and each rejection burns an attempt. Sixteen attempts, since a
            // single bad candidate otherwise costs the whole slot.
            int refills = 0;
            boolean inStartup = isStartupGracePeriod(ctx);
            // Computed once for the whole quality loop; isStalePeer() per
            // attempt would otherwise re-size the window by walking the
            // transports' connection counts again.
            long activityWindow = getActivityWindow(ctx);
            // When very few candidates remain, or build success is below
            // CONNECTING_PREF_BUILD_SUCCESS (60%), the ladder starts one rung higher, at
            // tier 1 rather than tier 0. The two rungs apply the same bar - a candidate
            // must be established or connecting until attempt 6 lifts it - so the starting
            // rung decides only which rung the accept is tallied against, not what is
            // accepted.
            int tier = (matches.size() < 3
                      || params.buildSuccess < CONNECTING_PREF_BUILD_SUCCESS) ? 1 : 0;
            // One selection in FIRST_HOP_PROBE_EVERY orders the batch unknown-first,
            // so the build records keep filling in instead of freezing at what the
            // first hour of the session happened to learn.
            boolean probe = shouldProbeFirstHop(_firstHopSelections.incrementAndGet(),
                                                params.buildSuccess, matches.size());
            while (qualityAttempts < 16 && !matches.isEmpty()) {
                qualityAttempts++;
                tier = firstHopQualityTier(qualityAttempts, inStartup, tier);
                // Best record first, not whichever peer the tier handed back first:
                // the profiles get more accurate across a session and taking the head
                // of the batch discarded that accuracy on every pass.
                Map<Hash, TunnelHistory> histories = firstHopHistories(matches);
                Hash firstHop = nextFirstHopCandidate(matches, histories, probe);
                // A first hop the executor is already building to is rejected
                // here, not merely tested for after selection: re-rolling the
                // whole selection and hoping for a different gateway returned
                // the same peer 804 times in a 12-minute window, and each
                // repeat costs a full pass and ends with the build dropped.
                if (isBusyFirstHop(ex.busyFirstHops, firstHop)) {
                    logFirstHopRejected(ctx, firstHop, "It already carries another build");
                    matches.remove(firstHop);
                    if (refills < 3 && matches.isEmpty()) {
                        ex.exclude.add(firstHop);
                        refillFirstHop(params, randomKey, ex, matches, inStartup);
                        refills++;
                    }
                    continue;
                }
                // Always exclude peers that recently failed as first hop.
                // The 5-min cooldown in TunnelPeerSelector already handles
                // transient failures; this avoids permanently re-selecting
                // peers with persistent problems.
                if (isFirstHopFailing(ctx, firstHop)) {
                    logFirstHopRejected(ctx, firstHop, "It failed as a first hop before");
                    matches.remove(firstHop);
                    // Refill: re-select a replacement so the slot isn't wasted
                    if (refills < 3 && matches.isEmpty()) {
                        ex.exclude.add(firstHop);
                        refillFirstHop(params, randomKey, ex, matches, inStartup);
                        refills++;
                    }
                    continue;
                }
                // Near-collapsed pools keep shared cooldowns out of the base
                // exclude set (see buildExclusions) — enforce them here,
                // first hop only, so middle/last hops can still be filled.
                if (ex.firstHopCooldowns != null && ex.firstHopCooldowns.contains(firstHop)) {
                    logFirstHopRejected(ctx, firstHop, "It is on shared selection cooldown");
                    matches.remove(firstHop);
                    if (refills < 3 && matches.isEmpty()) {
                        ex.exclude.add(firstHop);
                        refillFirstHop(params, randomKey, ex, matches, inStartup);
                        refills++;
                    }
                    continue;
                }
                if (isStalePeer(ctx, firstHop, activityWindow)) {
                    logFirstHopRejected(ctx, firstHop,
                                        "No contact in the last " + DataHelper.formatDuration(activityWindow));
                    matches.remove(firstHop);
                    if (refills < 3 && matches.isEmpty()) {
                        ex.exclude.add(firstHop);
                        refillFirstHop(params, randomKey, ex, matches, inStartup);
                        refills++;
                    }
                    continue;
                }
                if (tier <= 1 && !ctx.commSystem().isEstablished(firstHop) &&
                    !ctx.commSystem().isConnecting(firstHop)) {
                    matches.remove(firstHop);
                    if (refills < 3 && matches.isEmpty()) {
                        ex.exclude.add(firstHop);
                        refillFirstHop(params, randomKey, ex, matches, inStartup);
                        refills++;
                    }
                    continue;
                }
                // Accepted: this candidate cleared every gate at the current
                // tier.  Recorded so the tier that actually produced a gateway is
                // observable — a tier-2 accept has no transport-session
                // requirement, so an unreachable gateway is only explicable
                // after the fact, and the ladder walked to tier 2 on its own.
                acceptedFirstHop = firstHop;
                acceptedTier = tier;
                acceptedAttempt = qualityAttempts;
                recordFirstHopEvidence(ctx, histories.get(firstHop), probe);
                break;
            }
            logAcceptedFirstHopTier(ctx, acceptedFirstHop, acceptedTier, acceptedAttempt,
                                    qualityAttempts, matches.size(), params.buildSuccess);
        }
        // Nothing cleared every gate. Spend the build on the leftover with the best
        // build record rather than on whichever peer the tier happened to hand back
        // first - the same ordering the loop used, applied to what it left behind.
        if (acceptedFirstHop == null && matches.size() > 1) {
            acceptedFirstHop = nextFirstHopCandidate(matches, firstHopHistories(matches), false);
        }
        // Keep only the accepted candidate. The batch is an input to the quality loop, not a
        // set of hops: every caller does rv.addAll(matches), so leaving the rejects in place
        // would splice 2-3 unvetted peers into the tunnel path. The accepted peer is kept by
        // identity, not by position - the loop tries the best-evidenced candidate first, not
        // the head of the batch.
        trimToAcceptedFirstHop(matches, acceptedFirstHop);
        // Fallback: if the quality loop exhausted every candidate without finding a suitable
        // peer, accept whatever remains rather than returning empty — one attempt with a
        // mediocre peer beats zero build attempts per cycle.
        if (matches.isEmpty() && qualityAttempts >= 16) {
            if (log.shouldDebug()) {
                log.debug("First-hop quality loop exhausted " + qualityAttempts +
                          " candidates without a match" +
                          "\n* Build will be attempted with a degraded candidate if available");
            }
        }
        // preConnectTo: warm up the transport session so the TBR delivery
        // has a better chance of reaching the first hop.  Only call
        // preConnectTo() when the build timeout is too short to survive
        // the ~8.5s SSU2 handshake, the peer hasn't been connected
        // recently, and the pre-connect feature is enabled.
        // This eliminates ~8.5s of avoidable latency when the
        // adaptive timeout is sufficient for delivery.
        if (!matches.isEmpty()) {
            Hash candidate = matches.iterator().next();
            if (shouldPreConnect(ctx, candidate)) {
                preConnectTo(ctx, candidate);
                _lastPreConnect.put(candidate, ctx.clock().now());
                // Size-gated sweep: entries past the cooldown can never be read
                // as "recently connected", so drop them to bound the map. Gated
                // on size so the common (small-map) case pays nothing.
                if (_lastPreConnect.size() > MAX_PRECONNECT_MAP_SIZE) {
                    pruneStalePreConnect(_lastPreConnect, ctx.clock().now());
                }
            }
        }
        // Shortfall fallback below reuses the (wrapped) exclude
        ex.exclude = exclude;
    }

    /**
     * <p>Reduce a first-hop candidate batch to the single peer the quality loop accepted.
     * <p>When the loop accepted a candidate it is the one to keep, identified by
     * value - the loop tries candidates in build-record order, so it is not the
     * head of the set. When nothing was accepted the loop has already ejected
     * everything it vetted and rejected, so whatever remains was never
     * cleared — kept deliberately rather than discarded, since returning empty
     * costs the cycle a build outright.
     * <p>No side effects beyond the set, so unit tests exercise it directly.
     *
     * @param matches the candidate batch, modified to hold at most the accepted peer
     * @param accepted the peer the quality loop accepted, or null if none was
     * @since 0.9.71+
     */
    static void trimToAcceptedFirstHop(ArraySet<Hash> matches, Hash accepted) {
        if (matches.size() <= 1) {
            return;
        }
        Hash keep = accepted;
        if (keep == null && !matches.isEmpty()) {
            keep = matches.get(0);
        }
        for (Hash candidate : new ArrayList<>(matches)) {
            if (!candidate.equals(keep)) {
                matches.remove(candidate);
            }
        }
    }

    /**
     * <p>Whether the first hop should draw candidates from both the Fast and HighCapacity tiers.
     * <p>True when the network is struggling, or when the Fast tier is too small to fill the
     * candidate batch on its own. Either way, taking from one tier alone needlessly shrinks the
     * pool the quality loop chooses from.
     * <p>Pure decision — no context access, safe for unit tests.
     *
     * @param buildSuccess the build success ratio in [0.0, 1.0]
     * @param fastPeers the current Fast-tier size
     * @return whether to take candidates from both tiers
     * @since 0.9.71+
     */
    static boolean shouldWidenBothTiers(double buildSuccess, int fastPeers) {
        // NaN means no data yet, which is the startup case: treat it as struggling, matching
        // how every other gate here reads an unknown ratio.
        if (Double.isNaN(buildSuccess) || buildSuccess < WIDEN_BUILD_SUCCESS) {
            return true;
        }
        return fastPeers < WIDEN_FAST_PEERS;
    }

    /**
     * <p>Add Fast-tier candidates until the batch is full, used when the first hop is widening
     * past the HighCapacity tier it started from.
     * <p>Passes the batch's full size and lets the selector compute the shortfall — the
     * same accounting {@link ProfileOrganizer#remainingToSelect} does for every other
     * caller, so the top-up cannot drift from the tiers beneath it.
     *
     * @param params shared selection parameters, source of the IP restriction and the
     *               subnet accumulator the draw must respect
     * @param exclude peers the batch draw must skip
     * @param matches the first-hop batch, topped up to FIRST_HOP_CANDIDATES entries
     */
    private void topUpFromFastTier(SelectionParams params, Set<Hash> exclude, ArraySet<Hash> matches) {
        ctx.profileOrganizer().selectFastPeers(FIRST_HOP_CANDIDATES, exclude, matches, params.ipRestriction, params.ipSet);
    }

    /**
     * <p>Add HighCapacity-tier candidates until the batch is full.
     * See {@link #topUpFromFastTier}.
     *
     * @param params shared selection parameters, source of the IP restriction and set
     * @param exclude peers the batch draw must skip
     * @param matches the first-hop batch being filled
     */
    private void topUpFromHighCapacityTier(SelectionParams params, Set<Hash> exclude, ArraySet<Hash> matches) {
        ctx.profileOrganizer().selectHighCapacityPeers(FIRST_HOP_CANDIDATES, exclude, matches, params.ipRestriction, params.ipSet);
    }

    /**
     * <p>Refill the first-hop candidate batch after a quality-loop ejection.
     * Tries the same tier cascade as selectFirstHop (HighCap → Fast →
     * Active → NotFailing) with the ejected peer excluded, so the slot
     * isn't wasted.  At most 3 refills per build cycle.
     * <p>Refills the whole {@link #FIRST_HOP_CANDIDATES} batch rather than a
     * single peer. The quality loop is budgeted for 16 attempts, and a batch
     * that shrinks by one per ejection reaches that budget by draining rather
     * than by exhausting it: with a batch of 4 and three refills of one, only
     * seven candidates are ever examined and the remaining nine attempts —
     * plus the degraded-candidate fallback behind them — never run.
     *
     * @param params the tier cascade flags, held constant across every refill
     * @param randomKey random key for Fast tier sub-tiering
     * @param ex exclusion set (ejected peer added by caller)
     * @param matches empty set to populate with a fresh batch
     * @param inStartup true if still in startup grace period
     * @since 0.9.71+
     */
    private void refillFirstHop(SelectionParams params, SessionKey randomKey,
                                SelectionExclusions ex, ArraySet<Hash> matches,
                                boolean inStartup) {
        if (!matches.isEmpty()) { return; }
        // Same filter as the first batch: a refill that hands back the hops we are
        // already building to spends the remaining attempts on rejections.
        Set<Hash> exclude = firstHopCandidateExclusions(ex.exclude, ex.busyFirstHops);
        if (params.useHighCapPrimary) {
            ctx.profileOrganizer().selectHighCapacityPeers(FIRST_HOP_CANDIDATES, exclude, matches,
                                                           params.ipRestriction, params.ipSet);
            if (matches.isEmpty()) {
                ctx.profileOrganizer().selectNotFailingPeers(FIRST_HOP_CANDIDATES, exclude, matches,
                                                             false, 0, null);
            }
        } else {
            ctx.profileOrganizer().selectFastPeers(FIRST_HOP_CANDIDATES, exclude, matches,
                                                   params.ipRestriction, params.ipSet);
        }
        if (matches.isEmpty()) {
            ctx.profileOrganizer().selectActiveNotFailingPeers(FIRST_HOP_CANDIDATES, exclude, matches, 0, null);
        }
        if (matches.isEmpty()) {
            ctx.profileOrganizer().selectNotFailingPeers(FIRST_HOP_CANDIDATES, exclude, matches, false, 0, null);
        }
        if (matches.isEmpty() && exclude != ex.exclude) {
            // Last resort, in-flight hops included - see selectFirstHop().
            ctx.profileOrganizer().selectAllNotFailingPeers(1, ex.exclude, matches, false);
        }
    }

    /**
     * <p>Whether the router is still in the startup grace period (first
     * {@code STARTUP_GRACE_MS} ms of uptime). The startup grace
     * relaxes the number of quality attempts (fewer candidates
     * early on) but does not skip hard-fail gates: first-hop-failing
     * peers, stale peers, and the established/connecting preference
     * are still enforced to avoid selecting unreliable tunnel targets.
     * <p>
     * Pure decision — no side effects.
     *
     * @param ctx the router context
     * @return whether the router is within the startup grace period
     * @since 0.9.71+
     */
    static boolean isStartupGracePeriod(RouterContext ctx) {
        return ctx.router() != null && ctx.router().getUptime() < STARTUP_GRACE_MS;
    }

    /**
     * <p>Determines whether preConnectTo() should be called for a first-hop
     * candidate.  Returns false (skip pre-connect) when the build timeout
     * is sufficient to survive the ~8.5s SSU2 handshake, the peer was
     * recently connected, or the feature is disabled.  Returns true when
     * pre-connect is needed to ensure reliable tunnel delivery.
     * <p>
     * Approach 1: If the request timeout exceeds {@code 15s}, the
     * message survives the handshake, so skip pre-connect.
     * Approach 3: Property toggle allows runtime disabling.
     * Approach 4: Recently connected peers don't need pre-connect again.
     * <p>
     * The timeout is read through {@link BuildRequestor#getRequestTimeout} so it
     * reflects the budget the builder actually runs with, including runtime
     * tuning.  Reading {@code ctx.getProperty} here instead saw neither the tuned
     * value nor a configured one: with the property unset its own default equalled
     * the threshold, so the comparison was always true and first-hop pre-connect
     * never ran on a default install.
     * <p>
     * Pure decision — no side effects.
     *
     * @param ctx the router context
     * @param peer the first-hop candidate
     * @return whether preConnectTo() should be called for this peer
     * @since 0.9.71+
     */
    static boolean shouldPreConnect(RouterContext ctx, Hash peer) {
        // Approach 3: property toggle. Reading the raw string avoids allocating
        // Boolean.toString(default) and re-parsing it on every first-hop candidate.
        String prec = ctx.getProperty(PROP_PRECONNECT_OPTIMIZE, PROP_PRECONNECT_OPTIMIZE_DEFAULT_S);
        if (!Boolean.parseBoolean(prec)) return false;
        // Approach 4: recently connected peers don't need pre-connect
        if (wasRecentlyConnected(ctx, peer)) return false;
        // The condition that actually matters: do we have a session with this
        // peer?  Without one the build request cannot leave until a handshake
        // completes, so the build's whole reply budget is spent waiting.
        //
        // This deliberately replaces a timeout test.  The old rule inferred
        // "the handshake will fit" from requestTimeout > 15s, on the assumption
        // that a ~8.5s SSU2 handshake always completes inside a larger budget.
        // That assumption does not hold: with adaptive timeouts tuned to 17s and
        // 22s, 71% of builds skipped pre-connect entirely, and the builds that
        // then expired had a first hop with no session 22-33% of the time.  A
        // timeout is a proxy for a fact we can read directly, and reading the
        // fact is what fixes it.
        CommSystemFacade commSystem = ctx.commSystem();
        if (commSystem.isEstablished(peer) || commSystem.isConnecting(peer)) return false;
        return true;
    }

    /**
     * <p>Check whether the peer was connected within the cooldown window.
     *
     * @param ctx the router context
     * @param peer the peer to check
     * @return true if the peer was established or connecting recently
     * @since 0.9.71+
     */
    private static boolean wasRecentlyConnected(RouterContext ctx, Hash peer) {
        Long lastConnected = _lastPreConnect.get(peer);
        if (lastConnected == null) return false;
        return ctx.clock().now() - lastConnected < PRECONNECT_COOLDOWN_MS;
    }

    /**
     * <p>Records that preConnectTo was called for the peer at the given time.
     * @param peer the peer that was pre-connected
     * @param time the router clock value to store as the peer's last pre-connect
     */
    static void recordPreConnect(Hash peer, long time) {
        _lastPreConnect.put(peer, time);
    }

    /** <p>Clears the pre-connect history (for testing). */
    static void clearPreConnectHistory() {
        _lastPreConnect.clear();
    }

    /** <p>Tracks the last time preConnectTo was successfully called per peer. */
    private static final ConcurrentHashMap<Hash, Long> _lastPreConnect = new ConcurrentHashMap<>();

    /**
     * <p>Drop pre-connect records older than the cooldown window. An entry is only
     * ever read as "connected within the last {@link #PRECONNECT_COOLDOWN_MS}"
     * (see {@link #wasRecentlyConnected}), so once it ages past that window it
     * can never change a decision again — it is dead weight. Without this sweep
     * the map grows with every distinct peer the router pre-connects to over its
     * lifetime. Weakly-consistent iteration, so it never blocks a concurrent
     * {@link #recordPreConnect}.
     *
     * @param map the pre-connect history to prune in place
     * @param now the router clock value to age entries against
     * @return the number of entries removed
     * @since 0.9.71+
     */
    static int pruneStalePreConnect(ConcurrentHashMap<Hash, Long> map, long now) {
        int before = map.size();
        map.entrySet().removeIf(e -> now - e.getValue() >= PRECONNECT_COOLDOWN_MS);
        return before - map.size();
    }

    /**
     * <p>The record for a first-hop candidate the quality loop threw away: the peer,
     * why, and what we do next. All three rejections do the same thing - drop the
     * candidate and re-select - so the outcome is stated once, in the same words,
     * and only the reason varies. The peer hash keeps its brackets because it is
     * the one value the console log viewer resolves.
     *
     * @param peer the candidate that was dropped
     * @param reason why it was dropped, in words, with any window it was judged
     *               against already formatted by the caller
     * @return the line to log, on one line, never null
     * @since 0.9.72+
     */
    static String firstHopRejectedLine(Hash peer, String reason) {
        return "First hop [" + peer.toShortBase64() + "] rejected -> " + reason +
               " * Selecting a replacement";
    }

    /**
     * <p>The progress record for one pass of peer selection: which hop the pass is
     * filling, what it prefers, and the peers already excluded, on continuation
     * lines. The role names are here in one place because the same roles appear in
     * every selection record; the forms they replace were camel-cased compounds
     * ({@code InboundGateway}), a noun cut short ({@code the closest Inbound}), a
     * parenthetical ({@code (hidden)}) and slash jargon ({@code fast/non-failing}).
     * <p>No arrow: the exclusion list is a breakdown of the pass the subject names,
     * not a second finding, and the formatter puts it on its own {@code * } lines.
     *
     * @param role the hop being filled, in words, e.g. "the inbound gateway"
     * @param preference what the pass prefers, in words, or null for a pass that
     *                   states no preference
     * @param exclude the exclusions in force for this pass
     * @return the line to log, with the exclusions below it, never null
     * @since 0.9.72+
     */
    static String selectingLine(String role, String preference, Set<Hash> exclude) {
        return "Selecting " + role +
               (preference == null ? "" : ", preferring " + preference) +
               formatExcludedPeers(exclude);
    }

    /**
     * <p>Writes one first-hop rejection record. Every rejection is written at debug;
     * the info tier sees at most one line per reason per
     * {@link #FIRST_HOP_LOG_INTERVAL_MS}, because one pass of the quality loop can
     * reject a dozen candidates and the same reason repeats across passes - the
     * last build logged 2,226 stale-candidate rejections in eleven minutes, each
     * one naming a four-hour window the code does not use.
     *
     * @param ctx the router context, for the clock the limiter ages against
     * @param peer the candidate that was dropped
     * @param reason why it was dropped, in words, and the limiter key
     * @since 0.9.72+
     */
    private void logFirstHopRejected(RouterContext ctx, Hash peer, String reason) {
        if (log.shouldDebug())
            log.debug(firstHopRejectedLine(peer, reason));
        if (log.shouldInfo() && shouldLogFirstHopRejection(_firstHopLogTime, reason, ctx.clock().now()))
            log.info(firstHopRejectedLine(peer, reason));
    }

    /**
     * <p>Whether the info tier should see this first-hop rejection reason now, and
     * when it last did. Package-visible and map-taking so the limiter is testable
     * without a selector, a pool or a router.
     * <p>Uses {@code compute} rather than {@code replace(k, old, new)}:
     * {@code replace} is a no-op returning false when the key is absent, so the
     * first line for a reason would never be written and the key never inserted.
     *
     * @param lastTimes when each reason was last written at info, updated in place
     * @param reason the rejection reason, used as the limiter key
     * @param now the router clock value to age the interval against
     * @return true to write the line now
     * @since 0.9.72+
     */
    static boolean shouldLogFirstHopRejection(Map<String, Long> lastTimes, String reason, long now) {
        return shouldLogWithinInterval(lastTimes, reason, now, FIRST_HOP_LOG_INTERVAL_MS);
    }

    /**
     * <p>Whether to write a rate-limited line for one key now, and when it was last
     * written. Package-visible and map-taking so the limiter is testable without
     * a selector, a pool or a router.
     * <p>Uses {@code compute} rather than {@code replace(k, old, new)}:
     * {@code replace} is a no-op returning false when the key is absent, so the
     * first line would never be written and the key never inserted.
     *
     * @param lastTimes when each key was last written, updated in place
     * @param key the limiter key
     * @param now the router clock value to age the interval against
     * @param intervalMs minimum gap between lines for one key
     * @return true to write the line now
     * @since 0.9.72+
     */
    static boolean shouldLogWithinInterval(Map<String, Long> lastTimes, String key, long now, long intervalMs) {
        long[] logged = new long[1];
        lastTimes.compute(key, (k, last) -> {
            long prev = last == null ? 0L : last;
            if (now - prev < intervalMs) {return prev;}
            logged[0] = 1L;
            return now;
        });
        return logged[0] == 1L;
    }

    /**
     * <p>Whether the no-first-hop WARN may be written for this pool now, and when
     * it last was. Package-visible and map-taking so the limiter is testable
     * without a selector, a pool or a router.
     * <p>The line is written on every selection that falls back to the
     * shortfall path, so a pool that is chronically short of first hops owns
     * the log: 3,012 lines in two hours for one client pool, some 24,000 across
     * the pools, about a tenth of the log ring. The shortfall is a pool-level
     * condition, so one line per pool per interval carries it.
     *
     * @param uptime router uptime in ms, silent below
     *               {@link #NO_FIRST_HOP_WARN_SILENCE_MS}
     * @param lastTimes when each pool last wrote the line, updated in place
     * @param poolKey the pool this selection belongs to
     * @param now the router clock value to age the interval against
     * @return true to write the line now
     * @since 0.9.72+
     */
    static boolean shouldWarnNoFirstHop(long uptime, Map<String, Long> lastTimes, String poolKey, long now) {
        return uptime > NO_FIRST_HOP_WARN_SILENCE_MS &&
               shouldLogWithinInterval(lastTimes, poolKey, now, NO_FIRST_HOP_WARN_INTERVAL_MS);
    }

    /**
     * <p>The row for a client pool whose first hop could not be chosen, so the shortfall
     * fallback is filling it.
     * <p>The pool and the shape of the tunnel are segments, not the middle of the sentence. A
     * destination nickname is whatever the operator typed - 32 characters in the live rows -
     * and 20 of these rows reached 119 columns, past the log page, with the tunnel shape that
     * tells the reader which end was filled falling off the end.
     *
     * @param nickname the pool's destination nickname, null or empty when it has none
     * @param inbound true when the pool is inbound, which decides which end the fallback fills
     * @param length hops in the tunnel being built, 2 or more
     * @return the row, every emitted line inside the log page
     * @since 0.9.72+
     */
    static String firstHopFallbackRow(String nickname, boolean inbound, int length) {
        return Log.packRow("No first hop for the client pool -> The shortfall fallback fills it",
                           nickname != null && !nickname.isEmpty()
                               ? "Pool: '" + nickname + '\'' : "Pool: not named",
                           "Direction: " + (inbound ? "Inbound" : "Outbound"),
                           "Hops: " + length);
    }


    /**
     * <p>Log the quality tier that actually produced this build's first hop.
     * <p>The first-hop quality ladder relaxes its reachability requirement as
     * attempts accumulate: tiers 0 and 1 require the peer to be established or
     * connecting, tier 2 requires neither.  A gateway taken at tier 2 is
     * therefore one we have no transport session with, and cannot receive a
     * build request — which is indistinguishable, from the outside, from a
     * peer that went silent.  This line is the only way to tell those apart
     * after the fact.
     * <p>Rate limited to one line per {@link #TIER_LOG_INTERVAL_MS} per tier so
     * a busy build loop cannot turn the diagnosis into the noise it is meant
     * to explain; the counters accumulate regardless and are reported in the
     * same line.  The limiter uses {@code compute} rather than
     * {@code replace(k, old, new)}: {@code replace} is a no-op returning false
     * when the key is absent, so the first log for each tier would never
     * happen and the key would never be inserted.
     *
     * @param ctx the router context
     * @param firstHop the accepted gateway, or null if none was accepted
     * @param tier the tier it was accepted at, or -1
     * @param attempt the attempt number it was accepted on, or -1
     * @param attempts total quality attempts made
     * @param remaining candidates left in the set
     * @param buildSuccess the tunnel build success ratio, reported in the log line
     * @since 0.9.71+
     */
    private void logAcceptedFirstHopTier(RouterContext ctx, Hash firstHop, int tier,
                                         int attempt, int attempts, int remaining,
                                         double buildSuccess) {
        if (tier < 0) {return;}
        String key = "tier" + tier;
        _tierLogCount.merge(key, 1L, Long::sum);
        long now = ctx.clock().now();
        long[] logged = new long[1];
        _tierLogTime.compute(key, (k, last) -> {
            long prev = last == null ? 0L : last;
            if (now - prev < TIER_LOG_INTERVAL_MS) {return prev;}
            logged[0] = 1L;
            return now;
        });
        if (logged[0] == 0L) {return;}
        if (log.shouldInfo()) {
            boolean established = ctx.commSystem().isEstablished(firstHop);
            boolean connecting = ctx.commSystem().isConnecting(firstHop);
            // Atomic read-and-reset: a plain get then put can drop an accept that
            // lands in between, and this tally is the reader's only view of the
            // volume the rate limit is hiding.
            long[] counted = new long[1];
            _tierLogCount.compute(key, (k, v) -> {
                counted[0] = v == null ? 0L : v;
                return 0L;
            });
            log.info(acceptedFirstHopLine(PeerLogFormatter.routerHashTag(firstHop, ctx.routerHash()),
                                          established, connecting, attempt, attempts,
                                          remaining, buildSuccess, counted[0]));
        }
    }

    /**
     * <p>The record for the first hop a build actually took, and how many accepts this
     * rung has had since the row was last written. The count is what makes the rate limit
     * honest: a row that appears once a minute reads as one accept a minute, when the
     * quality loop may have accepted forty.
     * <p>The row says what the reader needs in plain words - whether we are connected to
     * the gateway, connecting to it, or connected to it at all - and not the number of the
     * rung it was accepted on. The rung number is jargon, and two of its three values mean
     * the same thing to the reader anyway: the bar only changes at the last rung.
     * <p>The measurements are handed to the packer, which puts as many of them on the
     * finding's line as the log page takes and moves the rest down.
     *
     * @param gatewayTag the gateway's log tag, from {@link PeerLogFormatter#routerHashTag}
     * @param established whether a transport session with it is established
     * @param connecting whether one is being built
     * @param attempt the attempt number it was accepted on
     * @param attempts total quality attempts made
     * @param remaining candidates left in the set when it was taken
     * @param buildSuccess the tunnel build success ratio, 0 to 1
     * @param accepts accepts at this rung since this row was last written
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String acceptedFirstHopLine(String gatewayTag, boolean established, boolean connecting,
                                       int attempt, int attempts, int remaining,
                                       double buildSuccess, long accepts) {
        String connection;
        if (established) {
            connection = "Accepted a first hop we are already connected to";
        } else if (connecting) {
            connection = "Accepted a first hop we are connecting to";
        } else {
            connection = "Accepted a first hop we are not connected to";
        }
        List<String> segments = new ArrayList<String>(4);
        segments.add("Attempts: " + attempt + " of " + attempts);
        segments.add("Candidates: " + remaining);
        segments.add("Build success: " + String.format(Locale.ROOT, "%.2f", buildSuccess));
        segments.add("Accepts since last row: " + accepts);
        return Log.packRow(connection + " -> Gateway " + gatewayTag, segments);
    }

    /**
     * <p>Build first-hop quality tier.  Pure so the ladder is testable.
     * <p>Tier 0 and 1 require an established or connecting peer; tier 2
     * requires neither.  The ladder reaches tier 2 after
     * {@link #CONNECTING_PREF_ATTEMPTS} rejections, which is the point where
     * an unreachable gateway stops being filtered out.  The two attempts
     * before that return tier 1 whatever was passed in, so a tier-2 selection
     * steps back down to 1 mid-loop rather than staying relaxed.
     *
     * @param attempts 1-based quality attempt count
     * @param inStartup whether the router is inside its startup grace period
     * @param currentTier the tier to start from
     * @return the tier to apply for this attempt
     * @since 0.9.71+
     */
    static int firstHopQualityTier(int attempts, boolean inStartup, int currentTier) {
        if (inStartup) return currentTier;
        if (attempts > CONNECTING_PREF_ATTEMPTS) return 2;
        if (attempts > ESTABLISHED_PREF_ATTEMPTS) return 1;
        return currentTier;
    }

    /**
     * <p>Pick which candidate the first-hop quality loop tries next.
     * <p>The tiers hand back their batch in their own order, and the loop used to
     * take the head of it, so a peer's build record decided nothing: one that has
     * answered forty builds and one we have never asked were the same candidate
     * until a gate happened to notice. Ordering the batch by
     * {@code TunnelHistory.getAnswerScore()} makes the record decide instead,
     * and it is the only way the profiling the router already does can pay off -
     * the record gets more accurate across a session, and taking the head of the
     * batch throws that accuracy away on every pass.
     * <p>On a probe pass the order is reversed for the unknowns: a peer with no
     * build record at all goes first, because that is the ask that buys the most
     * information. A peer with a record that says it does not answer keeps its
     * low score there too, so a probe never turns into a lottery.
     * <p>Ties keep the batch's own order, so the choice stays varied rather than
     * pinned to one peer.
     * <p>Pure decision - the records are fetched by the caller, so unit tests
     * exercise the ordering without a context.
     *
     * @param matches the candidate batch, in tier order
     * @param histories build record per candidate; a candidate missing from the
     *                  map has no record and ranks as unknown
     * @param probe true to spend this selection probing an unknown peer
     * @return the candidate to try, or null if the batch is empty
     * @since 0.9.72+
     */
    static Hash nextFirstHopCandidate(Iterable<Hash> matches, Map<Hash, TunnelHistory> histories,
                                      boolean probe) {
        Hash pick = null;
        double pickScore = -1;
        for (Hash h : matches) {
            TunnelHistory th = histories.get(h);
            if (probe && (th == null || th.getBuildSampleCount() == 0)) {
                return h;
            }
            double score = th != null ? th.getAnswerScore() : 0d;
            if (score > pickScore) {
                pickScore = score;
                pick = h;
            }
        }
        return pick;
    }

    /**
     * <p>Fetch the build records for a first-hop candidate batch. Called once per
     * quality-loop attempt so a refill's new candidates are covered; the batch is
     * at most {@link #FIRST_HOP_CANDIDATES} entries, and a profile lookup is a
     * map read.
     *
     * @param matches the candidate batch
     * @return peer to build record, never null, empty if no candidate has a profile
     * @since 0.9.72+
     */
    private Map<Hash, TunnelHistory> firstHopHistories(Iterable<Hash> matches) {
        Map<Hash, TunnelHistory> rv = new HashMap<>(FIRST_HOP_CANDIDATES * 2);
        for (Hash h : matches) {
            PeerProfile prof = ctx.profileOrganizer().getProfile(h);
            if (prof != null) {
                TunnelHistory th = prof.getTunnelHistory();
                if (th != null) {rv.put(h, th);}
            }
        }
        return rv;
    }

    /**
     * <p>Whether this selection should spend its first hop probing a peer we have
     * no build record for.
     * <p>Only when the network is building well enough to afford the ask: under
     * stress the marginal build is worth more to the pool than it is worth to the
     * records, and a probe is the one kind of build that is expected to fail.
     * <p>Pure decision - no context access, safe for unit tests.
     *
     * @param selection the selection number, counting up from one
     * @param buildSuccess the build success ratio, NaN when there is no data yet
     * @param candidates how many candidates the batch holds
     * @return true to order the batch by unknown-first
     * @since 0.9.72+
     */
    static boolean shouldProbeFirstHop(int selection, double buildSuccess, int candidates) {
        // no data yet is startup: the tiers are thin and every peer is unknown
        // anyway, so spend the asks on the peers the tiers rank best
        if (Double.isNaN(buildSuccess) || buildSuccess <= ATTACK_THRESHOLD) {return false;}
        // nothing to choose between
        return candidates > 1 && selection % FIRST_HOP_PROBE_EVERY == 0;
    }

    /**
     * <p>Record how much evidence stood behind the first hop we settled on.
     * <p>The mean of {@link #STAT_FIRST_HOP_SCORE} is the only way to see whether
     * ranking by build record is doing anything: it should climb across a session
     * as records fill in, and sit flat if the tiers keep handing back peers nobody
     * has asked. A hop with no record contributes 0, so the mean also reports how
     * often we build on a guess.
     *
     * @param ctx the router context
     * @param history the chosen peer's build record, null if it has none
     * @param probe whether this hop was chosen as a probe
     * @since 0.9.72+
     */
    static void recordFirstHopEvidence(RouterContext ctx, TunnelHistory history, boolean probe) {
        StatManager stats = ctx.statManager();
        // no stat manager is the bare-test-context case, never a running router's
        if (stats == null) {return;}
        double score = history != null ? history.getAnswerScore() : 0d;
        stats.addRateData(STAT_FIRST_HOP_SCORE, (long) (100 * score));
        if (probe) {
            stats.addRateData(STAT_FIRST_HOP_PROBE, 1);
        }
    }

    /**
     * <p>Register the first-hop evidence stats.
     * <p>{@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up in the stat table and drops the sample when the name was never created,
     * so a stat that is written but not registered answers no question at all.
     * Called from {@link BuildExecutor}, which owns the {@code tunnel.*} table.
     *
     * @param stats the router's stat manager
     * @since 0.9.72+
     */
    static void registerFirstHopStats(StatManager stats) {
        long[] rates = {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR};
        stats.createRequiredRateStat(STAT_FIRST_HOP_SCORE,
                                     "Build record of the chosen first hop (0-100)", "Tunnels", rates);
        stats.createRequiredRateStat(STAT_FIRST_HOP_PROBE,
                                     "First hops chosen to probe an unknown peer", "Tunnels", rates);
    }

    /**
     * <p>Builds the soft-fallback exclusion set: a copy of the first-hop
     * exclusion set without no-signal-excluded peers whose build record proves
     * they answer build requests and that have at least one successful test,
     * giving them a chance when all standard tiers fail.  No side effects.
     *
     * @param exclude the current first-hop exclusion set
     * @param ex the selection exclusions with the per-peer reason map
     * @return the reduced exclusion set
     * @since 0.9.71+
     */
    private Set<Hash> buildSoftFallbackExclude(Set<Hash> exclude, SelectionExclusions ex) {
        Set<Hash> softExclude = new HashSet<>(exclude);
        // Remove no-signal peers from the exclusion set to give them
        // a chance, but only if they have good historical metrics
        for (Hash h : new ArrayList<>(softExclude)) {
            String reason = ex.excluder._reasons.get(h);
            if ("no-signal".equals(reason)) {
                PeerProfile prof = ctx.profileOrganizer().getProfile(h);
                if (prof != null && prof.getTunnelHistory().getLastTestedSuccessfully() > 0 &&
                    isProvenByBuildRecord(prof)) {
                    softExclude.remove(h);
                }
            }
        }
        return softExclude;
    }

    /**
     * <p>Whether the selection may use the progressive stress fallbacks and
     * the shortened-tunnel allowance: network stress (build success below
     * the attack threshold) or HighCap-primary mode, with at least one peer
     * already selected.  Pure decision — no side effects.
     *
     * @param buildSuccess current tunnel build success rate
     * @param useHighCapPrimary whether the selection prefers high-capacity peers
     * @param rvSize current number of selected peers
     * @return whether stress fallbacks may be attempted
     * @since 0.9.71+
     */
    static boolean canUseStressFallback(double buildSuccess, boolean useHighCapPrimary, int rvSize) {
        return (buildSuccess < ATTACK_THRESHOLD || useHighCapPrimary) && rvSize > 0;
    }

    /**
     * <p>Progressive fallbacks when the selected peers are short of the requested length.
     *
     * @param settings the pool's settings, source of the minimum acceptable length
     * @param rv the hops chosen so far, ordered endpoint first
     * @param length the tunnel length that was requested
     * @param params shared selection parameters, deciding which stress fallbacks are
     *               allowed
     * @param ex live exclusions and the vetted first hop the fills are ordered around
     * @return the extended hop list, or an empty list when the shortfall cannot be
     *         filled
     */
    private List<Hash> applyShortfallFallbacks(TunnelPoolSettings settings, List<Hash> rv, int length,
                                               SelectionParams params, SelectionExclusions ex) {
        // not enough peers to build the requested size
        // client tunnels do not use overrides
        // Suppress warnings during startup
        long uptime = ctx.router() != null ? ctx.router().getUptime() : 0;
        if (log.shouldDebug() && uptime > STARTUP_WARNING_SUPPRESS_MS) {
            log.debug("Not enough peers to build requested " + length + " hop tunnel (" + rv.size() + " available)");
        }
        int min = minRequestedLength(settings);
        if (rv.size() >= min)
            return rv;
        if (rv.isEmpty()) {
            if (log.shouldWarn()) {
                log.warn("No peers at all for the " + settings.getDestinationNickname() +
                         " client pool (" + (settings.isInbound() ? "Inbound" : "Outbound") +
                         ", " + length + " hops)");
            }
            return Collections.emptyList();
        }

        // Fill the missing first-hop slot first.  It is the peer the build
        // request is sent to, so it must come from selectFirstHop() with its
        // role checks, not from a generic tier.  It sits at the end of rv, so
        // filling it before the middle hops preserves [endpoint .. first hop].
        if (ex.firstHop == null) {
            // selectFirstHop fills a candidate batch, so this cannot be capacity 1:
            // ArraySet is fixed-capacity and overflow throws. Trimmed to one by
            // selectFirstHop before it is used as a hop.
            ArraySet<Hash> matches = new ArraySet<Hash>(FIRST_HOP_CANDIDATES);
            selectFirstHop(length, params, settings.getRandomKey(), ex, matches);
            matches.remove(ctx.routerHash());
            if (!matches.isEmpty()) {
                ex.firstHop = matches.get(0);
                rv.add(ex.firstHop);
                ex.exclude.add(ex.firstHop);
            }
        }
        if (rv.size() < min)
            fillRemainingHops(rv, min, params, ex);

        // Still short: a shorter tunnel is acceptable when firewalled or under
        // stress; otherwise hold the configured minimum rather than silently
        // reduce anonymity on a healthy network.
        if (rv.size() < min) {
            if (params.hidden || canUseStressFallback(params.buildSuccess, params.useHighCapPrimary, rv.size())) {
                if (log.shouldDebug()) {
                    log.debug("Allowing shorter tunnel (" + rv.size() + " hops) instead of " + min + " minimum");
                }
            } else {
                if (log.shouldWarn()) {
                    String dest = settings.getDestinationNickname() != null
                                  ? settings.getDestinationNickname()
                                  : settings.getDestination().toShortBase32();
                    log.warn("Not enough peers for the " + (settings.isInbound() ? "inbound" : "outbound") +
                             " client pool -> Returning empty"
                             + "\n* Destination: [" + dest + "]"
                             + " * Selected: " + rv.size() + " of " + min + " hops");
                }
                return Collections.emptyList();
            }
        }
        return rv;
    }

    /**
     * <p>Tops {@code rv} up to {@code min} hops from the tier ladder, inserting
     * new middle hops before the vetted first hop so rv keeps its
     * [endpoint .. first hop] order.
     * <p>The ladder only ever widens on genuine scarcity: banlisted, ghost,
     * first-hop-failing and chronically failing peers are rejected by the tier
     * gates before a candidate is ever collected, so a wider tier is more
     * peers, not lower quality.  Unsuitable peers are therefore excluded from
     * selection rather than discovered afterwards.
     *
     * @param rv the partial selection, endpoint first and non-empty
     * @param min the minimum hop count to reach
     * @param params selection parameters (tier priority, stress level)
     * @param ex live exclusions and the vetted first hop
     * @return number of hops added
     * @since 0.9.71+
     */
    private int fillRemainingHops(List<Hash> rv, int min, SelectionParams params, SelectionExclusions ex) {
        int added = collectFromTier(rv, min, params, ex);
        if (rv.size() < min)
            added += collectActive(rv, min, ex);
        // Untested peers (no-signal) are not proven bad — they simply lack
        // connectivity evidence.  When proven peers run dry, relax and retry.
        if (rv.size() < min) {
            int unblocked = ex.excluder.relaxNoSignalExclusions();
            if (unblocked > 0 && log.shouldInfo()) {
                log.info("Relaxing no-signal exclusion: " + unblocked +
                         " untested peers now available -> Retrying fallback selection");
            }
            added += collectFromTier(rv, min, params, ex);
            if (rv.size() < min)
                added += collectActive(rv, min, ex);
        }
        if (added > 0 && log.shouldDebug()) {
            log.debug("Shortfall ladder added " + added + " hops -> " + rv.size() + "/" + min);
        }
        return added;
    }

    /**
     * <p>One cascading tier selection.  The ProfileOrganizer tiers fall through to wider
     * tiers internally (Fast -&gt; HighCap -&gt; NotFailing -&gt; all peers), so a
     * single call with the right entry tier covers the whole ladder.
     *
     * @param rv the hop list to extend; new peers go in before the vetted first hop
     * @param min total hops the selection needs, counted against rv's current size
     * @param params shared selection parameters, deciding whether HighCap or Fast leads
     * @param ex live exclusions, extended with the peers taken here
     * @return number of hops added
     */
    private int collectFromTier(List<Hash> rv, int min, SelectionParams params, SelectionExclusions ex) {
        int need = min - rv.size();
        if (need <= 0)
            return 0;
        ArraySet<Hash> picked = new ArraySet<Hash>(need);
        boolean legacy = ctx.getBooleanProperty(PROP_LEGACY_SELECTION);
        // HighCap leads under stress or when the selection already prefers
        // high-capacity peers; Fast leads otherwise, as it does in selectPeers.
        if (!legacy && params.useHighCapPrimary)
            ctx.profileOrganizer().selectHighCapacityPeers(need, ex.exclude, picked, 0, null);
        else
            ctx.profileOrganizer().selectFastPeers(need, ex.exclude, picked, 0, null);
        picked.remove(ctx.routerHash());
        int at = firstHopIndex(rv, ex.firstHop);
        int added = insertNewPeers(rv, at, picked, need);
        if (added > 0)
            ex.exclude.addAll(rv.subList(at, at + added));
        return added;
    }

    /**
     * <p>Pulls connected peers, which are not reachable through the profile tier
     * cascade at all: a peer with an established transport session but no
     * usable profile still builds fast.
     *
     * @param rv the hop list to extend
     * @param min total hops the selection needs, counted against rv's current size
     * @param ex live exclusions the draw must skip
     * @return number of hops added
     */
    private int collectActive(List<Hash> rv, int min, SelectionExclusions ex) {
        int need = min - rv.size();
        if (need <= 0)
            return 0;
        ArraySet<Hash> picked = new ArraySet<Hash>(need);
        ctx.profileOrganizer().selectActiveNotFailingPeers(need, ex.exclude, picked, 0, null);
        picked.remove(ctx.routerHash());
        int at = firstHopIndex(rv, ex.firstHop);
        int added = insertNewPeers(rv, at, picked, need);
        if (added > 0)
            ex.exclude.addAll(rv.subList(at, at + added));
        return added;
    }

    /**
     * <p>Index at which a missing middle hop must be inserted: just before the
     * vetted first hop, or at the end when there is none yet.
     *
     * @param rv the hop list being filled
     * @param firstHop the vetted first hop, or null when none was selected
     * @return the index of firstHop in rv, or rv.size() when it is absent
     */
    private static int firstHopIndex(List<Hash> rv, Hash firstHop) {
        if (firstHop == null)
            return rv.size();
        int i = rv.indexOf(firstHop);
        return i >= 0 ? i : rv.size();
    }

    /**
     * <p>Adds up to {@code need} peers from {@code picked} that are not already in
     * {@code rv}, inserting them at {@code index} so the surrounding order is
     * untouched.  Mutates only {@code rv}.
     *
     * @param rv the selection to extend
     * @param index insert position, clamped to the list bounds
     * @param picked candidate peers, order preserved
     * @param need maximum number to insert
     * @return number of peers inserted
     * @since 0.9.71+
     */
    static int insertNewPeers(List<Hash> rv, int index, Collection<Hash> picked, int need) {
        if (picked == null || picked.isEmpty() || need <= 0)
            return 0;
        List<Hash> fresh = new ArrayList<Hash>(need);
        for (Hash h : picked) {
            if (fresh.size() >= need)
                break;
            if (h == null || rv.contains(h) || fresh.contains(h))
                continue;
            fresh.add(h);
        }
        if (fresh.isEmpty())
            return 0;
        int at = index < 0 ? 0 : index > rv.size() ? rv.size() : index;
        rv.addAll(at, fresh);
        return fresh.size();
    }

    /**
     * <p>Smallest tunnel the pool will accept: the configured length minus any
     * negative variance, never below zero.  Pure decision — no side effects.
     *
     * @param settings the pool's settings, supplying tunnel length, variance,
     *                 depth, bandwidth and IP restriction for this selection
     * @return minimum hop count for this pool
     * @since 0.9.71+
     */
    static int minRequestedLength(TunnelPoolSettings settings) {
        int min = settings.getLength();
        int skew = settings.getLengthVariance();
        if (skew < 0) {min += skew;}
        return min > 0 ? min : 0;
    }

    /**
     * <p>Insert self, ghost-filter, strategy post-processing, duplicate re-check,
     * and cooldowns.  The keyed order the selection built is preserved: the
     * first hop is the last element of {@code rv} and it was chosen with its
     * own role and quality checks, so nothing here re-sorts the hops.
     *
     * @param settings the pool settings for the tunnel being built
     * @param rv the selected peers, reordered and filtered in place
     * @param isInbound true for a client pool tunnel, false for the exploratory pool
     * @return the finalized peer list with this router inserted at the inbound or
     *         outbound end, or an empty list if the tunnel check failed
     */
    List<Hash> finalizeSelection(TunnelPoolSettings settings, List<Hash> rv, boolean isInbound) {
        if (isInbound) {rv.add(0, ctx.routerHash());}
        else {rv.add(ctx.routerHash());}

        // Same quality pre-filtering both directions and both selectors: swap
        // poorly performing hops for proven responders, then drop anything still
        // unreliable when surplus hops remain. The swap replaces hops in place
        // rather than reordering the list, so the vetted first hop keeps its slot
        // at the end of rv in both directions.
        List<Hash> nonSelf = new ArrayList<>(rv);
        nonSelf.remove(ctx.routerHash());
        if (!nonSelf.isEmpty()) {
            // Peers already active in this destination's pools: excluded from
            // swap candidates (a swap must not create a per-pool duplicate)
            Hash dest = settings.getDestination();
            Set<Hash> poolActive = new HashSet<>();
            if (dest != null) {
                TunnelManagerFacade tmf = ctx.tunnelManager();
                TunnelPool ibp = tmf.getInboundPool(dest);
                if (ibp != null) {poolActive.addAll(getPeersInPool(ctx, ibp));}
                TunnelPool obp = tmf.getOutboundPool(dest);
                if (obp != null) {poolActive.addAll(getPeersInPool(ctx, obp));}
            }
            // Outbound protects both endpoint slots: slot 0 is the vetted
            // transport send target, the OBEP slot the far-end delivery exit.
            // Inbound protects the last slot for the same reason: it is the
            // first hop we send the build request to and the tunnel's inbound
            // gateway, filled by selectFirstHop() through the IBGW role checks,
            // and checkTunnel() does not re-check those roles for client
            // tunnels.  A proven candidate never went through them.
            int from = isInbound ? 0 : 1;
            int to = nonSelf.size() - 1;
            if (qualityPreFilter(log, ctx, nonSelf, from, to, dest, poolActive,
                                 settings.getDestinationNickname(), isInbound)) {
                rv.clear();
                if (isInbound) {
                    rv.add(ctx.routerHash());
                    rv.addAll(nonSelf);
                } else {
                    rv.addAll(nonSelf);
                    rv.add(ctx.routerHash());
                }
            }
        }

        // Filter out ghost peers and banned peers before returning
        rv = filterGhostPeers(rv);
        rv = filterBannedPeers(rv);

        // Strategy-specific post-processing
        if (rv.size() > 2) {
            String strategy = getStrategy();
            if (STRATEGY_RELIABILITY.equals(strategy)) {
                // Apply reliability filter on non-self peers
                List<Hash> filtered = new ArrayList<>(rv);
                filtered.remove(ctx.routerHash());
                Set<Hash> nonSelfSet = new HashSet<>(filtered);
                List<Hash> reliable = filterByReliability(nonSelfSet, null);
                if (!reliable.isEmpty()) {
                    rv.clear();
                    if (isInbound) {
                        rv.add(ctx.routerHash());
                        rv.addAll(reliable);
                    } else {
                        rv.addAll(reliable);
                        rv.add(ctx.routerHash());
                    }
                }
            } else if (STRATEGY_DIVERSITY.equals(strategy)) {
                // Diversity: skip ghost re-check (already filtered above)
            }
        }

        // Check for duplicate sequence and regenerate if needed
        if (rv.size() > 2) {
            int attempts = 0;
            int maxAttempts = 3;
            while (attempts < maxAttempts) {
                List<Hash> existing = new ArrayList<>(rv);
                existing.remove(ctx.routerHash());
                if (!isDuplicateSequence(settings, existing)) {break;}
                List<Hash> regenerated = regeneratePeers(settings, existing, attempts + 1);
                if (regenerated == null || regenerated.equals(existing)) {break;}
                // Rebuild with self in correct position
                rv.clear();
                if (isInbound) {
                    rv.add(ctx.routerHash());
                    rv.addAll(regenerated);
                } else {
                    rv.addAll(regenerated);
                    rv.add(ctx.routerHash());
                }
                attempts++;
            }
        }

        if (rv.size() > 1) {
            if (!checkTunnel(isInbound, false, rv)) {
                if (log.shouldWarn()) {
                    String nickname = settings.getDestinationNickname();
                    log.warn("Client peer selection connectivity check failed for " +
                             (nickname != null ? nickname : "the destination") +
                             " (" + (settings.isInbound() ? "inbound" : "outbound") + ")" +
                             PeerLogFormatter.peerListOrdered(rv, "Selected", rv.size()));
                }
                // No blanket client cooldown here: checkTunnel already blames
                // the specific peers of the failing edge via tunnelTimedOut(),
                // and penalizing every selected peer collapses the pool to
                // degraded tier choices on each retry. Only the peer adjacent
                // to us (IBGW for inbound, OBEP for outbound) gets shared
                // cooldown (60s) across ALL pools, since an address-family
                // mismatch with us is fundamental and won't change between
                // retries.
                long now = ctx.clock().now();
                int adjIdx = isInbound ? 1 : rv.size() - 2;
                if (adjIdx >= 0 && adjIdx < rv.size()) {
                    Hash adjPeer = rv.get(adjIdx);
                    if (!adjPeer.equals(ctx.routerHash())) {
                        TunnelPeerSelector._peerCooldowns.put(adjPeer, now);
                    }
                }
                rv = Collections.emptyList();
            }
        }
        if (isInbound && rv.size() > 1) {ctx.commSystem().exemptIncoming(rv.get(1));}
        return rv;
    }

    /**
     * <p>Immutable selection parameters computed once per
     * {@link #selectPeers(TunnelPoolSettings)} call.
     */
    private static final class SelectionParams {
        /** <p>True when selecting for an inbound pool. */
        final boolean isInbound;
        /** <p>Build success ratio cached for this pass. */
        final double buildSuccess;
        /** <p>True to prefer high capacity peers. */
        final boolean useHighCapPrimary;
        /** <p>True to check the closest hop constraint. */
        final boolean checkClosestHop;
        /** <p>True in hidden mode. */
        final boolean hidden;
        /** <p>True for hidden inbound tunnels only. */
        final boolean hiddenInbound;
        /** <p>True for hidden outbound tunnels only. */
        final boolean hiddenOutbound;
        /** <p>IP restriction level of the pool. */
        final int ipRestriction;
        /** <p>Masked IPs allowed by the restriction. */
        final MaskedIPSet ipSet;
        /**
         * <p>Records the selection settings shared by one pass.
         *
         * @param isInbound true when selecting for an inbound pool
         * @param buildSuccess the build success ratio for this pass
         * @param useHighCapPrimary true to prefer high capacity peers
         * @param checkClosestHop true to check the closest hop constraint
         * @param hidden true in hidden mode
         * @param hiddenInbound true for hidden inbound tunnels only
         * @param hiddenOutbound true for hidden outbound tunnels only
         * @param ipRestriction the IP restriction level
         * @param ipSet the masked IPs allowed by the restriction
         */
        SelectionParams(boolean isInbound, double buildSuccess, boolean useHighCapPrimary, boolean checkClosestHop,
                        boolean hidden, boolean hiddenInbound, boolean hiddenOutbound, int ipRestriction, MaskedIPSet ipSet) {
            this.isInbound = isInbound;
            this.buildSuccess = buildSuccess;
            this.useHighCapPrimary = useHighCapPrimary;
            this.checkClosestHop = checkClosestHop;
            this.hidden = hidden;
            this.hiddenInbound = hiddenInbound;
            this.hiddenOutbound = hiddenOutbound;
            this.ipRestriction = ipRestriction;
            this.ipSet = ipSet;
        }
    }

    /**
     * <p>The first-hop segment of the selection's debug record - how the first-hop
     * guards shaped this pass. The fails count is the recent first-hop failures
     * still being held against peers; the skipped count is how many candidates
     * were held back from the first hop only, so a second build request is not
     * stacked on a peer a pass already in flight is building to. Those peers
     * stay eligible for the middle and last slots, so the number says how much
     * of the first-hop pool was off limits this pass, not how many peers were
     * unusable.
     *
     * @param fails recent first-hop failures counted against peers
     * @param skipped peers held back from the first hop, null when the pass had
     *                no first-hop-only filter
     * @return " * First-hop: N fails, M skipped", or "" when neither guard did
     *         anything - the common case, and an empty segment pads every record
     * @since 0.9.72+
     */
    static String firstHopTag(int fails, Set<Hash> skipped) {
        int skips = skipped == null ? 0 : skipped.size();
        if (fails == 0 && skips == 0) {
            return "";
        }
        return " * First-hop: " + fails + " fails, " + skips + " skipped";
    }

    /** <p>Excluder + exclusion counts gathered once per selectPeers() call; exclude is wrapped by the hop helpers. */
    private static final class SelectionExclusions {
        /** <p>Excluder of pool and session peers. */
        final Excluder excluder;
        /** <p>Peers explicitly excluded from the selection. */
        Set<Hash> exclude;
        /** <p>The vetted first hop already in rv, or null when the slot is empty. */
        Hash firstHop;
        /** <p>Peers skipped for a fresh cooldown. */
        final int peerCooldownExcluded;
        /** <p>Recent first-hop failures counted. */
        final int firstHopFailCount;
        /** <p>Peers to skip at the first hop. */
        final Set<Hash> firstPeerExclusions;
        /** <p>Fresh shared-cooldown peers, first-hop-only filter (null when cooldowns are in the base exclude set). */
        final Set<Hash> firstHopCooldowns;
        /**
         * <p>First hops the executor is already building to, a first-hop-only
         * filter. They stay eligible for the middle and last slots - the guard
         * is about not stacking a second build request on one peer, not about
         * the peer being unusable.
         */
        final Set<Hash> busyFirstHops;
        /**
         * <p>Records what must not be selected in one pass.
         *
         * @param excluder the excluder of pool and session peers
         * @param exclude the peers explicitly excluded
         * @param peerCooldownExcluded the peers skipped for a fresh cooldown
         * @param firstHopFailCount the recent first-hop failure count
         * @param firstPeerExclusions the peers to skip at the first hop
         * @param firstHopCooldowns the first hop peers still cooling down
         * @param busyFirstHops the first hops held out of gateway selection, may
         *                      be null
         */
        SelectionExclusions(Excluder excluder, Set<Hash> exclude,
                            int peerCooldownExcluded, int firstHopFailCount, Set<Hash> firstPeerExclusions,
                            Set<Hash> firstHopCooldowns, Set<Hash> busyFirstHops) {
            this.excluder = excluder;
            this.exclude = exclude;
            this.peerCooldownExcluded = peerCooldownExcluded;
            this.firstHopFailCount = firstHopFailCount;
            this.firstPeerExclusions = firstPeerExclusions;
            this.firstHopCooldowns = firstHopCooldowns;
            this.busyFirstHops = busyFirstHops;
        }
    }
    /**
     * <p>Filter candidates through the reliability gate: a peer must have an
     * adequate acceptance ratio and at least one recent activity or
     * connection signal to remain. The input order is preserved. This is a
     * gate only, it never ranks, so each reliability signal plays a single
     * role: quality already entered when the tier drew the peer.
     *
     * @param candidates peers to filter
     * @param exclude peers to exclude
     * @return list of peers passing the reliability gate, in input order
     */
    List<Hash> filterByReliability(Set<Hash> candidates, Set<Hash> exclude) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        List<Hash> result = new ArrayList<>();
        long now = ctx.clock().now();
        long tenMinutes = 10 * 60 * 1000L;
        long thirtyMinutes = 30 * 60 * 1000L;

        for (Hash peer : candidates) {
            if (exclude != null && exclude.contains(peer)) {
                continue;
            }
            PeerProfile profile = ctx.profileOrganizer().getProfile(peer);
            if (profile != null && TunnelPeerSelector.isReliable(ctx, profile, now,
                                                                 tenMinutes, thirtyMinutes)) {
                result.add(peer);
            }
        }
        return result;
    }

    /**
     * <p>Filter out ghost peers from the selected peer list.
     * Ghost peers are those with consistent tunnel build timeouts.
     *
     * @param peers the list of selected peers (excluding self)
     * @return filtered list without ghost peers; never null
     */
    List<Hash> filterGhostPeers(List<Hash> peers) {
        if (peers == null || peers.isEmpty()) {return peers;}

        TunnelManagerFacade tmf = ctx.tunnelManager();
        GhostPeerManager ghostManager = tmf.getGhostPeerManager();
        if (ghostManager == null) {return peers;}

        List<Hash> filtered = new ArrayList<>(peers.size());
        for (Hash peer : peers) {
            if (ghostManager.isGhost(peer)) {
                if (log.shouldDebug()) {
                    log.debug("Skipping ghost peer [" + peer.toShortBase64() +"]");
                }
            } else {
                filtered.add(peer);
            }
        }

        if (filtered.isEmpty() && !peers.isEmpty()) {
            if (log.shouldWarn()) {
                log.warn("All selected peers were ghosts -> Returning empty to allow fallback selection");
            }
            return new ArrayList<Hash>(0);
        }

        return filtered;
    }

    /**
     * <p>Drop banlisted peers from a selection so builds do not dispatch
     * requests that BuildHandler will reject with "Next peer is banned".
     * Mirrors {@link #filterGhostPeers}: an all-banned selection returns
     * empty so the caller can redraw from usable candidates instead of
     * dispatching a build that cannot succeed.
     *
     * @param peers the list of selected peers (excluding self)
     * @return filtered list without banlisted peers; empty when all were banned
     * @since 0.9.71+
     */
    List<Hash> filterBannedPeers(List<Hash> peers) {
        if (peers == null || peers.isEmpty()) {return peers;}

        Banlist banlist = ctx != null ? ctx.banlist() : null;
        if (banlist == null) {return peers;}

        List<Hash> filtered = new ArrayList<>(peers.size());
        for (Hash peer : peers) {
            if (peer != null && banlist.isBanlisted(peer)) {
                if (log.shouldDebug()) {
                    log.debug("Skipping banlisted peer [" + peer.toShortBase64() + "]");
                }
            } else {
                filtered.add(peer);
            }
        }

        if (filtered.isEmpty() && !peers.isEmpty() && log.shouldWarn()) {
            log.warn("All selected peers were banlisted -> Discarding selection for redraw");
        }

        return filtered;
    }

    /**
     * <p>A Set of Hashes that automatically adds to the
     * Set in the {@link #contains(Object)} check.
     * <p>
     * So we don't need to generate the exclude set up front.
     *
     * @since 0.9.58
     */
    private class IBGWExcluder extends ExcluderBase {

        /**
         * <p>Local cache of peers that passed the IBGW check.  These are NOT
         * added to the exclusion set {@code s} (they are allowed), but
         * caching them here avoids re-calling allowAsIBGW on every
         * contains() check.  The check is delegated to TunnelPeerSelector's
         * endpoint cache (300s TTL, banlist always live) on miss, so
         * entries here are valid for the lifetime of this excluder
         * instance (one selectSingleHop call).
         * @since 0.9.71+
         */
        private final Set<Hash> _allowed = new HashSet<>();

        /**
         * <p>Automatically check if peer is connected
         * and add the Hash to the set if not.
         *
         * @param set not copied, contents will be modified by all methods
         */
        public IBGWExcluder(Set<Hash> set) {super(set);}

        /**
         * <p>Automatically check if peer is connected
         * and add the Hash to the set if not.
         * Passing peers are cached in {@code _allowed} so subsequent
         * contains() calls for the same Hash skip the global cache lookup.
         *
         * @param o the candidate peer hash, as passed by {@link java.util.Set#contains}
         * @return true if peer should be excluded
         */
        public boolean contains(Object o) {
            if (s.contains(o)) {return true;}
            if (_allowed.contains(o)) {return false;}
            Hash h = (Hash) o;
            boolean rv = !allowAsIBGW(h);
            if (rv) {
                s.add(h);
                recordExclusion(h, "not-ibgw");
                if (log.shouldDebug()) {
                    log.debug("InboundGateway exclude [" + h.toShortBase64() + "]");
                }
            } else {
                _allowed.add(h);
            }
            return rv;
        }
    }

    /**
     * <p>A Set of Hashes that automatically adds to the
     * Set in the contains() check.
     * <p>
     * So we don't need to generate the exclude set up front.
     *
     * @since 0.9.58
     */
    private class OBEPExcluder extends ExcluderBase {

        /**
         * <p>Local cache of peers that passed the OBEP check — same lifecycle
         * and rationale as {@link IBGWExcluder#_allowed}.
         * @since 0.9.71+
         */
        private final Set<Hash> _allowed = new HashSet<>();

        /**
         * <p>Automatically check if peer is connected
         * and add the Hash to the set if not.
         *
         * @param set not copied, contents will be modified by all methods
         */
        public OBEPExcluder(Set<Hash> set) {super(set);}

        /**
         * <p>Automatically check if peer is connected
         * and add the Hash to the set if not.
         * Passing peers are cached in {@code _allowed} so subsequent
         * contains() calls for the same Hash skip the global cache lookup.
         *
         * @param o the candidate peer hash, as passed by {@link java.util.Set#contains}
         * @return true if peer should be excluded
         */
        public boolean contains(Object o) {
            if (s.contains(o)) {return true;}
            if (_allowed.contains(o)) {return false;}
            Hash h = (Hash) o;
            boolean rv = !allowAsOBEP(h);
            if (rv) {
                s.add(h);
                recordExclusion(h, "not-obep");
                if (log.shouldDebug()) {
                    log.debug("OutboundEndpoint exclude [" + h.toShortBase64() + "]");
                }
            } else {
                _allowed.add(h);
            }
            return rv;
        }
    }

}
