package net.i2p.router.tunnel.pool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.Hash;
import net.i2p.router.Banlist;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.util.MaskedIPSet;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.ArraySet;
import net.i2p.util.SystemVersion;

/**
 * <p>Pick peers randomly out of the not-failing pool, and put them into a tunnel
 * ordered by XOR distance from a random key.
 */
    class ExploratoryPeerSelector extends TunnelPeerSelector {

        /**
         * <p>Counts selections discarded because every candidate was banlisted.
         * <p>Exists to keep the discard branch above honest. The change that
         * replaced restoring the banned selection with discarding it was
         * originally justified by a build-capacity figure that no measurement
         * supported, and the branch then recorded 0 occurrences over roughly
         * two hours. Rather than re-assert a benefit, this counter makes the
         * frequency observable so the branch can be re-evaluated on evidence.
         * <p>Must be created before use: {@code StatManager.addRateData} on an
         * unregistered name silently drops the sample.
         *
         * @since 0.9.71+
         */
        static final String EPS_ALL_BANNED_STAT = "tunnel.peerSelection.epsAllBannedDiscarded";
        /** <p>Rate windows kept for the selector's stats. */
        private static final long[] EPS_STAT_RATES = {
            RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR
        };

        /**
         * <p>Record a discarded selection, creating the stat on first use.
         * <p>{@code StatManager.addRateData} silently drops samples for an
         * unregistered name, so creation is not optional here. No "already
         * created" guard is needed because {@code createRequiredRateStat} is
         * itself idempotent.
         *
         * @param ctx router context; null is ignored
         * @since 0.9.71+
         */
        private static void noteAllBannedDiscard(RouterContext ctx) {
            if (ctx == null || ctx.statManager() == null) {return;}
            ctx.statManager().createRequiredRateStat(
                EPS_ALL_BANNED_STAT,
                "Exploratory selections discarded because every peer was banlisted",
                "Tunnels", EPS_STAT_RATES);
            ctx.statManager().addRateData(EPS_ALL_BANNED_STAT, 1);
        }

        /**
         * <p>How many of the hops next to us may be peers we have never asked to
         * build.
         * <p>Zero. That hop carries every build request and RouterInfo lookup
         * we send, so it is picked for the evidence we hold about it, not for the
         * evidence we lack: 45% of the gateways of expired exploratory builds had
         * never answered a build at all, against 4% of the gateways of builds
         * that succeeded. Middle hops still take unknowns, so new peers are
         * still profiled - see {@link #getMaxUnprovenHops}.
         *
         * @since 0.9.72+
         */
        static final int MAX_UNPROVEN_CLOSEST_HOP = 0;

    /**
     * <p>Cooldown entries for exploratory selections, recorded when checkTunnel
     * fails.  Separate from the shared {@link #_peerCooldowns} so exploratory
     * builds cannot pollute the set used by client pools.  Only failures are
     * recorded — healthy selections never cooldown peers.
     * @since 0.9.71+
     */
    private final Map<Hash, Long> _exploratoryCooldowns = new ConcurrentHashMap<>();

    /**
     * <p>Below this many profiled peers the silent-first-hop exclusion is not
     * applied to exploratory selection. A small pool cannot afford to lose a
     * quarter of it to a penalty, and a router with few peers has few alternatives
     * to a silent one.
     *
     * @since 0.9.72+
     */
    static final int SILENT_FIRST_HOP_MIN_PROFILES = 100;

    /**
     * <p>Largest share of the profiled peer pool the silent-first-hop exclusion may
     * remove. Above that share the penalty costs more candidates than it saves
     * builds, and the pool is better off spending a build to find out.
     *
     * @since 0.9.72+
     */
    static final int SILENT_FIRST_HOP_MAX_SHARE_PERCENT = 25;

    /**
     * <p>Whether peers that recently failed to carry a build request may be kept out
     * of exploratory selection.
     * <p>The exploratory pool is the one that carries our build requests and
     * RouterInfo lookups, so a peer that did not answer us a few minutes ago is of
     * no use in any slot of it. Measured on a live router over 62 minutes: 53% of
     * the build requests sent to a peer asked once went unanswered, against 26% for
     * peers asked five to nine times - the pool is wide and most of its edge does
     * not answer.
     * <p>The penalty is skipped when the pool cannot absorb it, so a router short
     * of peers keeps its options rather than refusing to build.
     *
     * @param profileCount how many peers the router holds profiles for
     * @param firstHopFailCount how many peers are currently in the first-hop
     *                          failure map
     * @return true if the silent first hops may be excluded from the selection
     * @since 0.9.72+
     */
    static boolean mayExcludeSilentFirstHops(int profileCount, int firstHopFailCount) {
        return profileCount >= SILENT_FIRST_HOP_MIN_PROFILES &&
               firstHopFailCount * 100L <= (long) profileCount * SILENT_FIRST_HOP_MAX_SHARE_PERCENT;
    }

    /**
     * <p>Peers from the last selection that were all ghosts, handed to the redraw in
     * {@link #selectPeers(TunnelPoolSettings)}.
     * <p>A field rather than a return value because the ghost filter sits deep inside
     * {@link #selectPeersInternal} and the retry belongs beside the existing cooldown
     * retry, in the one method that already sequences attempts. Per-thread: two selections
     * in flight must not exchange the set they were told to avoid.
     */
    private final ThreadLocal<Set<Hash>> _lastAllGhostSelection = new ThreadLocal<Set<Hash>>();

    /**
     * <p>Creates the selector over the given router context.
     *
     * @param context the router context supplying peers and network state
     */
    public ExploratoryPeerSelector(RouterContext context) {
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
    @Override
    public List<Hash> selectPeers(TunnelPoolSettings settings) {
        return selectPeersBase(settings, null);
    }

    /**
     * <p>Select the exploratory tunnel's peers, keeping the peers this batch is
     * already building to out of the tunnel it is choosing.
     * <p>One of the chosen peers receives our build request, and the inherited
     * implementation ignored the set: the executor asked for a different gateway
     * and the exploratory pool answered with the same one. Exploratory builds
     * are the worst performer, 22% success against 58% for client builds, and
     * every build request and RouterInfo lookup we send rides through one.
     *
     * @param settings the tunnel pool settings
     * @param busyFirstHops peers the executor would hold a build back from, kept
     *                      out of this tunnel's selection, may be null
     * @return ordered list of Hash objects (ENDPOINT FIRST), including this
     *         router; never null, an empty list means no peers could be selected
     * @since 0.9.72+
     */
    @Override
    public List<Hash> selectPeers(TunnelPoolSettings settings, Set<Hash> busyFirstHops) {
        return selectPeersBase(settings, busyFirstHops);
    }

    /**
     * <p>The selection behind both {@code selectPeers} entry points.
     *
     * @param settings the tunnel pool settings
     * @param busyFirstHops peers to keep out of the hop next to us, may be null
     * @return ordered list of Hash objects (ENDPOINT FIRST), including this
     *         router; never null
     */
    private List<Hash> selectPeersBase(TunnelPoolSettings settings, Set<Hash> busyFirstHops) {
        int length = getLength(settings);
        if (length < 0) {
            if (log.shouldDebug())
                log.debug("Tunnel length requested is zero: " + settings);
            return Collections.emptyList();
        }

        // Tracked so the ghost retry below reuses the same cooldown decision rather than
        // silently re-enabling cooldowns on the redraw.
        boolean includeCooldownsPass = true;
        List<Hash> rv = selectPeersInternal(settings, length, includeCooldownsPass, null, busyFirstHops);
        if (rv != null && rv.size() == 1 && length > 0) {
            // All candidates were excluded by selection cooldowns.
            // Retry once without cooldowns rather than starving the pool.
            if (log.shouldDebug())
                log.debug("Every exploratory candidate is on cooldown -> Retrying the selection without cooldowns");
            includeCooldownsPass = false;
            rv = selectPeersInternal(settings, length, includeCooldownsPass, null, busyFirstHops);
        }
        // Ghost retry: if every peer drawn was a ghost, draw again with those peers
        // excluded rather than restoring them. Restoring dispatched the build through
        // peers just measured as failing, and did so deterministically, so the next
        // cycle drew the same ghosts and burned another attempt.
        Set<Hash> ghosted = _lastAllGhostSelection.get();
        _lastAllGhostSelection.remove();
        if (ghosted != null && rv != null && rv.isEmpty()) {
            if (log.shouldDebug()) {
                log.debug("Every exploratory peer drawn was a ghost -> Retrying without them" +
                          "\n* Ghosts retried: " + ghosted.size());
            }
            rv = selectPeersInternal(settings, length, includeCooldownsPass, ghosted, busyFirstHops);
            if (rv == null) {
                return Collections.emptyList();
            }
        }
        if (rv == null) {
            // checkTunnel() rejected the selection — honor the never-null
            // contract so callers can rely on isEmpty() without null checks.
            if (log.shouldDebug())
                log.debug("Exploratory tunnel check failed -> Returning an empty selection");
            return Collections.emptyList();
        }
        return rv;
    }

    /**
     * <p>The actual peer selection, shared by the normal path and the
     * cooldown-bypass and ghost redraws in {@link #selectPeersBase}.
     *
     * @param settings the tunnel pool settings
     * @param length the desired tunnel length
     * @param includeCooldowns whether to exclude peers on selection cooldown
     * @param alsoExclude peers to exclude on top of the usual set, or null.
     *                    Used for the ghost redraw: the client pools exclude
     *                    peers that turned out to be ghosts and draw again, so
     *                    exploratory has to be able to do the same rather than
     *                    restore a selection the peer measurements just rejected
     * @param busyFirstHops peers to keep out of the selection because they
     *                      already carry a build in this batch, or null
     * @return ordered list of Hash objects (ENDPOINT FIRST), or null if no
     *         peers are available or checkTunnel fails
     * @since 0.9.71+
     */
    private List<Hash> selectPeersInternal(TunnelPoolSettings settings, int length,
                                          boolean includeCooldowns, Set<Hash> alsoExclude,
                                          Set<Hash> busyFirstHops) {
        boolean isInbound = settings.isInbound();
        long now = ctx.clock().now();
        Set<Hash> exclude = getExclude(isInbound, true);
        exclude.add(ctx.routerHash());
        if (alsoExclude != null) {
            exclude.addAll(alsoExclude);
        }
        if (busyFirstHops != null && !busyFirstHops.isEmpty()) {
            // The peer that receives this tunnel's build request is one of the
            // peers chosen here - the IBGW for inbound, the hop next to us for
            // outbound - and the executor will not stack two requests on it.
            // Excluding them from the whole selection is the only way to reach
            // the inbound gateway, whose slot is not decided until the ordering
            // below; the set is a handful of peers, so what that costs the
            // middle slots is small.
            exclude.addAll(busyFirstHops);
        }
        // Exclude peers on selection cooldown to ensure diversity.
        // Own map: peers that failed checkTunnel here.  Shared map: peers
        // failed by client pools or rejected at tunnel reuse.
        // Read-time filtering: expired entries are ignored, never swept.
        // Sweeping the shared map on every selection races the other
        // selectors (see ClientPeerSelector.buildExclusions); bulk hygiene
        // is done by prunePeerMaps() for the shared map and on record for
        // the own map (see the checkTunnel failure path below).
        if (includeCooldowns) {
            long cooldownCutoff = now - PEER_SELECTION_COOLDOWN_MS;
            int cooldownExcluded = addFreshCooldownExclusions(_exploratoryCooldowns, cooldownCutoff, exclude);
            cooldownExcluded += addFreshCooldownExclusions(_peerCooldowns, cooldownCutoff, exclude);
            if (log.shouldDebug())
                log.debug("Exploratory selection cooldowns -> Ours: " + _exploratoryCooldowns.size() +
                          " * Shared: " + _peerCooldowns.size()
                          + "\n* Excluded: " + cooldownExcluded +
                          " * Thread: " + Thread.currentThread().getName());
        }

        // Peers that recently failed to carry a build request for us are kept out
        // of the whole exploratory selection, not just the slot next to us: the
        // inbound gateway's slot is not decided until the ordering below, and a
        // peer that will not answer us is no use in any slot of the pool that
        // carries our build requests. Read-time filtering, never a sweep.
        if (mayExcludeSilentFirstHops(ctx.profileOrganizer().getProfileCount(), _firstHopFails.size())) {
            int silent = addFreshCooldownExclusions(_firstHopFails,
                                                    now - getEffectiveFirstHopCooldown(ctx), exclude);
            if (log.shouldDebug() && silent > 0)
                log.debug("Exploratory selection -> Skipping peers that recently ignored a build request"
                          + " * Peers: " + silent);
        }

        // Per-pool diversity: exclude peers already in an active tunnel of this pool.
        // No peer should appear in more than 1 tunnel of the same pool.
        TunnelPool pool = isInbound ? ctx.tunnelManager().getInboundExploratoryPool()
                                    : ctx.tunnelManager().getOutboundExploratoryPool();
        Set<Hash> poolPeers = getPeersInPool(ctx, pool);
        exclude.addAll(poolPeers);
        if (log.shouldInfo() && !poolPeers.isEmpty())
            log.info("Exploratory per-pool exclusion -> Excluding " + poolPeers.size() +
                     " peers in active tunnels * Thread: " + Thread.currentThread().getName());
        // Cross-pool diversity: when the fast tier is large enough, exclude peers
        // in ANY active tunnel across ALL pools. Forces exploratory builds to use
        // different fast peers than client pools, driving variability and ensuring
        // fast peers accumulate tunnel history.
        // Under stress (< 60% build success), skip cross-pool exclusion —
        // availability matters more than diversity when builds are degrading.
        // Also skip when cross-pool exclusion would consume most of the fast
        // tier: natural pool-local diversity already provides variability when
        // most fast peers are in active tunnels.
        double buildSuccess = ctx.profileOrganizer().getTunnelBuildSuccess();
        int fastCount = ctx.profileOrganizer().getFastPeerCount();
        if (fastCount > ClientPeerSelector.CROSS_POOL_DIVERSITY_THRESHOLD
            && buildSuccess >= ClientPeerSelector.CROSS_POOL_BUILD_SUCCESS_MIN) {
            Set<Hash> allActive = getPeersInAllPools(ctx);
            if (allActive.size() < fastCount * ClientPeerSelector.CROSS_POOL_EXCLUSION_RATIO) {
                exclude.addAll(allActive);
                if (log.shouldInfo())
                    log.info("Exploratory cross-pool exclusion -> Excluding " + allActive.size() +
                             " peers in any active tunnel * Thread: " + Thread.currentThread().getName());
            } else if (log.shouldDebug()) {
                log.debug("Exploratory cross-pool exclusion skipped -> Active tunnels cover most of the fast tier" +
                          "\n* In active tunnels: " + allActive.size() +
                          " * Fast peers: " + fastCount +
                          " * Ratio limit: " + ClientPeerSelector.CROSS_POOL_EXCLUSION_RATIO);
            }
        }

        // Special cases
        boolean nonzero = length > 0;
        boolean exploreHighCap = nonzero && shouldPickHighCap();
        boolean v6Only = nonzero && isIPv6Only();
        boolean ntcpDisabled = nonzero && isNTCPDisabled();
        boolean ssuDisabled = nonzero && isSSUDisabled();
        // for these cases, check the closest hop up front,
        // otherwise, will be done in checkTunnel() at the end
        boolean checkClosestHop = v6Only || ntcpDisabled || ssuDisabled;
        boolean hidden = nonzero && inboundHopMustBeConnected();
        boolean hiddenInbound = hidden && isInbound;
        boolean hiddenOutbound = hidden && !isInbound;
        boolean lowOutbound = nonzero && !isInbound && !ctx.commSystem().haveHighOutboundCapacity();
        int ipRestriction =  (ctx.getBooleanProperty("i2np.allowLocal") || length <= 1) ? 0 : settings.getIPRestriction();
        MaskedIPSet ipSet = ipRestriction > 0 ? new MaskedIPSet(16) : null;

        ArrayList<Hash> rv = new ArrayList<>(length + 3);

        // closest-hop restrictions
        // Since we're applying orderPeers() later, we don't know
        // which will be the closest hop, so select the closest one here if necessary.

        Hash closestHop = null;
        if (v6Only || hiddenInbound || lowOutbound) {
            Set<Hash> closestExclude;
            if (checkClosestHop) {
                closestExclude = getClosestHopExclude(isInbound, exclude);
            } else {
                closestExclude = exclude;
            }

            ArraySet<Hash> closest = new ArraySet<>(1);
            if (hiddenInbound || lowOutbound) {
                // If hidden and inbound, use connected peers to guarantee
                // that the adjacent hop can connect to us.
                if (log.shouldInfo()) {
                    log.info("Exploratory closest hop " + (isInbound ? "inbound" : "outbound") +
                             " -> Selecting an active not-failing peer" +
                             formatExcludedPeers(closestExclude));
                }
                ctx.profileOrganizer().selectActiveNotFailingPeers(1, closestExclude, closest, ipRestriction, ipSet);
                if (closest.isEmpty()) {
                    // select from all active peers without restriction
                    ctx.profileOrganizer().selectActiveNotFailingPeers(1, closestExclude, closest, 0, null);
                }

                if (closest.isEmpty() && ctx.commSystem().getEstablished().isEmpty()) {
                    if (log.shouldWarn()) {
                        log.warn("Firewalled router with no established connections -> Allowing 0-hop exploratory tunnel");
                    }
                    return new ArrayList<>(1); // Empty list = 0-hop tunnel
                }
            } else if (exploreHighCap) {
                if (log.shouldInfo())
                    log.info("Exploratory closest hop " + (isInbound ? "inbound" : "outbound") +
                             " -> Selecting a high-capacity peer" +
                             formatExcludedPeers(closestExclude));
                ctx.profileOrganizer().selectHighCapacityPeers(1, closestExclude, closest, ipRestriction, ipSet);
            } else {
                if (log.shouldInfo())
                    log.info("Exploratory closest hop " + (isInbound ? "inbound" : "outbound") +
                             " -> Selecting a not-failing peer" +
                             formatExcludedPeers(closestExclude));
                ctx.profileOrganizer().selectNotFailingPeers(1, closestExclude, closest, false,
                                                             ipRestriction, ipSet, MAX_UNPROVEN_CLOSEST_HOP);
            }
            // D1: Post-selection first-hop quality check for closest hop
            if (!closest.isEmpty() && !isInbound) {
                Hash peer = closest.iterator().next();
                if (isFirstHopFailing(ctx, peer)) {
                    if (log.shouldInfo())
                        log.info("Exploratory closest hop [" + peer.toShortBase64() +
                                 "] previously failed as first hop -> Selecting a replacement");
                    closestExclude.add(peer);
                    closest.clear();
                    ctx.profileOrganizer().selectNotFailingPeers(1, closestExclude, closest, false,
                                                                 ipRestriction, ipSet, MAX_UNPROVEN_CLOSEST_HOP);
                    if (closest.isEmpty()) {
                        ctx.profileOrganizer().selectFastPeers(1, closestExclude, closest, ipRestriction, ipSet);
                    }
                } else if (!ctx.commSystem().isEstablished(peer)) {
                    if (ctx.commSystem().wasUnreachable(peer)) {
                        if (log.shouldInfo())
                            log.info("Exploratory closest hop [" + peer.toShortBase64() +
                                     "] is unreachable -> Retrying the selection");
                        closestExclude.add(peer);
                        closest.clear();
                        ctx.profileOrganizer().selectNotFailingPeers(1, closestExclude, closest, false,
                                                                     ipRestriction, ipSet, MAX_UNPROVEN_CLOSEST_HOP);
                        if (closest.isEmpty()) {
                            ctx.profileOrganizer().selectFastPeers(1, closestExclude, closest, ipRestriction, ipSet);
                        }
                    } else if (!ctx.commSystem().isConnecting(peer)) {
                        if (log.shouldInfo())
                            log.info("Pre-connecting to the exploratory closest hop [" +
                                     peer.toShortBase64() + "] -> For the next tunnel build");
                        preConnectTo(ctx, peer);
                    }
                }
            }
            if (!closest.isEmpty()) {
                closestHop = closest.get(0);
                exclude.add(closestHop);
                length--;
            }
        }

        // furthest-hop restrictions
        // Since we're applying orderPeers() later, we don't know
        // which will be the furthest hop, so select the furthest one here if necessary.

        Hash furthestHop = null;
        if (hiddenOutbound && length > 0) {
            // OBEP
            // check for hidden and outbound, and the paired (inbound) tunnel is zero-hop
            // if so, we need the OBEP to be connected to us, so we get the build reply back
            // This should be rare except at startup
            TunnelManagerFacade tmf = ctx.tunnelManager();
            TunnelPool tp = tmf.getInboundExploratoryPool();
            TunnelPoolSettings tps = tp.getSettings();
            boolean pickFurthest = isZeroHopSettings(tps) || !hasTunnelLongerThanOne(tp);
            if (pickFurthest) {
                ArraySet<Hash> furthest = new ArraySet<>(1);
                if (log.shouldInfo())
                    log.info("Exploratory outbound endpoint needs a connected last hop -> Selecting the furthest hop" +
                             formatExcludedPeers(exclude));
                ctx.profileOrganizer().selectActiveNotFailingPeers(1, exclude, furthest, ipRestriction, ipSet);
                if (furthest.isEmpty()) {
                    // ANFP does not fall back to non-connected
                    if (log.shouldInfo())
                        log.info("No connected peer for the exploratory furthest hop -> Retrying with fast peers" +
                                 formatExcludedPeers(exclude));
                    ctx.profileOrganizer().selectFastPeers(1, exclude, furthest, ipRestriction, ipSet);
                }
                // D1: Post-selection first-hop quality check for furthest hop
                if (!furthest.isEmpty()) {
                    Hash peer = furthest.iterator().next();
                    if (isFirstHopFailing(ctx, peer)) {
                        if (log.shouldInfo())
                            log.info("Exploratory furthest hop [" + peer.toShortBase64() +
                                     "] previously failed as first hop -> Selecting a replacement");
                        exclude.add(peer);
                        furthest.clear();
                        ctx.profileOrganizer().selectFastPeers(1, exclude, furthest, ipRestriction, ipSet);
                    } else if (!ctx.commSystem().isEstablished(peer)) {
                        if (ctx.commSystem().wasUnreachable(peer)) {
                            if (log.shouldInfo())
                                log.info("Exploratory furthest hop [" + peer.toShortBase64() +
                                         "] is unreachable -> Retrying the selection");
                            exclude.add(peer);
                            furthest.clear();
                            ctx.profileOrganizer().selectFastPeers(1, exclude, furthest, ipRestriction, ipSet);
                        } else if (!ctx.commSystem().isConnecting(peer)) {
                            if (log.shouldInfo())
                                log.info("Pre-connecting to the exploratory furthest hop [" +
                                         peer.toShortBase64() + "] -> For the next tunnel build");
                            preConnectTo(ctx, peer);
                        }
                    }
                }
                if (!furthest.isEmpty()) {
                    furthestHop = furthest.get(0);
                    exclude.add(furthestHop);
                    ctx.commSystem().exemptIncoming(furthestHop);
                    length--;
                }
            }
        }

        if (length > 0) {
            Set<Hash> matches = new ArraySet<>(length);
            if (exploreHighCap) {
                if (log.shouldInfo())
                    log.info("Exploratory peer selection " + length + " hops " + (isInbound ? "inbound" : "outbound") +
                             " -> Drawing from the high-capacity tier" + formatExcludedPeers(exclude));
                ctx.profileOrganizer().selectHighCapacityPeers(length, exclude, matches, ipRestriction, ipSet);
                // Same widening rule as the client pools: when the network is struggling
                // or the Fast tier is small, complete the draw from Fast rather than
                // returning a short selection built from one tier. Shares
                // shouldWidenBothTiers with ClientPeerSelector so the two cannot disagree.
                if (matches.size() < length && ClientPeerSelector.shouldWidenBothTiers(
                        ctx.profileOrganizer().getTunnelBuildSuccess(),
                        ctx.profileOrganizer().getFastPeerCount())) {
                    ctx.profileOrganizer().selectFastPeers(length, exclude,
                                                          matches, ipRestriction, ipSet);
                }
            } else {
                // As of 0.9.23, we include a max of 2 not failing peers,
                // to improve build success on 3-hop tunnels.
                // Peer org credits existing items in matches
                if (length > 2)
                    ctx.profileOrganizer().selectHighCapacityPeers(length - 2, exclude, matches);
                // select will check both matches and exclude, no need to add matches to exclude here
                if (log.shouldInfo())
                    log.info("Exploratory peer selection " + length + " hops " + (isInbound ? "inbound" : "outbound") +
                             " -> Drawing from the not-failing tier" + formatExcludedPeers(exclude));
                ctx.profileOrganizer().selectNotFailingPeers(length, exclude, matches, false, ipRestriction, ipSet,
                                                             unprovenHops(getMaxUnprovenHops(ctx), buildSuccess));
                if (matches.isEmpty()) {
                    // Fallback: try fast peers if not-failing is empty
                    ctx.profileOrganizer().selectFastPeers(length, exclude, matches, ipRestriction, ipSet);
                }
            }
            matches.remove(ctx.routerHash());
            rv.addAll(matches);
        }
        if (log.shouldInfo())
            log.info("Exploratory peer selection " + length + " hops " + (isInbound ? "inbound" : "outbound") +
                     " -> Final selection" + formatExcludedPeers(exclude));

        if (closestHop != null) {
            if (isInbound)
                rv.add(0, closestHop);
            else
                rv.add(closestHop);
        }
        if (furthestHop != null) {
            // always OBEP for now, nothing special for IBGW
            if (isInbound)
                rv.add(furthestHop);
            else
                rv.add(0, furthestHop);
        }
        if (rv.size() > 1)
            orderPeers(rv, settings.getRandomKey());
        // Ghost-peer filtering: peers with consistent tunnel build timeouts
        // waste build attempts and test cycles.  Client pools already filter
        // these (ClientPeerSelector.filterGhostPeers); apply the same here so
        // exploratory builds do not keep hammering the same failing peers.
        //
        // When every peer is a ghost this now excludes them and redraws, which is
        // what the client pools do.  It used to restore the original selection, on
        // the reasoning that "never fail the build entirely" was the worse outcome —
        // but that dispatches the build through the very peers just measured as
        // failing, and it did so deterministically, so the next cycle drew the same
        // ghosts and burned another attempt.  A redraw can also fail; it simply does
        // not do so for a reason we already know.
        TunnelManagerFacade tmf = ctx.tunnelManager();
        GhostPeerManager ghostManager = tmf.getGhostPeerManager();
        if (ghostManager != null && rv.size() > 1) {
            List<Hash> before = new ArrayList<>(rv);
            rv.removeIf(peer -> ghostManager.isGhost(peer));
            if (rv.isEmpty()) {
                // Recorded rather than restored: selectPeers() retries from these.
                _lastAllGhostSelection.set(new HashSet<>(before));
            } else if (rv.size() != before.size() && log.shouldDebug()) {
                log.debug("Exploratory selection dropped " + (before.size() - rv.size()) + " ghost peers");
            }
        }
        // Banlist filter: drop banlisted peers so builds do not dispatch
        // requests that BuildHandler will reject with "Next peer is banned".
        // Mirrors ClientPeerSelector.filterBannedPeers.
        //
        // When every candidate is banlisted the selection is DISCARDED rather
        // than restored: a restored selection dispatches a build the handler is
        // guaranteed to drop, spending a build slot on a peer already known
        // unusable, and the next cycle draws the same banned peers again.
        //
        // Measured reachability: the branch recorded 0 occurrences over roughly
        // two hours of operation, because the candidate pool is never entirely
        // banlisted in practice. It is kept as a cheap guard for the case where
        // the banlist does grow to cover every candidate — an earlier comment
        // here claimed a measured build-capacity saving, which no measurement
        // supported. tunnel.peerSelection.epsAllBannedDiscarded records the
        // frequency so the claim can be re-tested rather than assumed.
        Banlist banlist = ctx != null ? ctx.banlist() : null;
        if (banlist != null && rv.size() > 1) {
            List<Hash> before = new ArrayList<>(rv);
            rv.removeIf(peer -> peer != null && banlist.isBanlisted(peer));
            if (rv.isEmpty()) {
                if (log.shouldWarn()) {
                    log.warn("Every selected exploratory peer is banlisted"
                             + " -> Discarding the selection for a redraw");
                }
                if (ctx != null && ctx.statManager() != null) {
                    noteAllBannedDiscard(ctx);
                }
                rv.clear();
            } else if (rv.size() != before.size() && log.shouldDebug()) {
                log.debug("Exploratory selection dropped " + (before.size() - rv.size()) + " banlisted peers");
            }
        }
        // The same quality pre-filter the client pools run: swap hops carrying no
        // fresh build proof for proven responders, then drop the unreliable ones
        // while surplus hops remain. The exploratory pools never ran it, and
        // measured live on 2026-12-03 they built at 37% against the client pools'
        // 59% while those swapped 3272 hops over 2763 passes.
        //
        // Every slot is replaceable here, unlike a client pool: orderPeers() has
        // sorted this list by hash, so no slot holds a role the selection vetted
        // through its own gateway or endpoint checks, and a swap candidate is
        // already filtered for eligibility, banlist and cooldown. The exclusion
        // set keeps out peers already active in the exploratory pools, so a swap
        // cannot create a per-pool duplicate.
        qualityPreFilter(log, ctx, rv, 0, rv.size(), null, exclude, "Exploratory", isInbound);
        if (isInbound)
            rv.add(0, ctx.routerHash());
        else
            rv.add(ctx.routerHash());

        if (rv.size() > 1) {
            if (!checkTunnel(isInbound, true, rv)) {
                // Record only the peer adjacent to us (IBGW for inbound, OBEP
                // for outbound) in the exploratory cooldown so the next
                // selection avoids it.  An address-family mismatch with us is
                // fundamental and won't change between retries, while innocent
                // middle hops must not be penalized for a failure elsewhere in
                // the chain — blanket-cooldown collapses the pool during
                // cascades (mirrors ClientPeerSelector rationale).
                // Only failures are recorded — successful selections never
                // cooldown peers.
                long failNow = ctx.clock().now();
                int adjIdx = isInbound ? 1 : rv.size() - 2;
                int recorded = 0;
                if (adjIdx >= 0 && adjIdx < rv.size()) {
                    Hash adjPeer = rv.get(adjIdx);
                    if (!adjPeer.equals(ctx.routerHash())) {
                        _exploratoryCooldowns.put(adjPeer, failNow);
                        recorded++;
                    }
                }
                if (log.shouldDebug())
                    log.debug("Exploratory selection cooldown recorded for " + recorded + " adjacent peers"
                              + " -> Selection size: " + rv.size() + "\n* Thread: " + Thread.currentThread().getName());
                // Bound the own map: entries expire on read, but sweep only
                // when the map is large (mirrors prunePeerMaps()).
                if (_exploratoryCooldowns.size() > FAILURE_MAP_MAX_SIZE) {
                    long cutoff = failNow - PEER_SELECTION_COOLDOWN_MS;
                    _exploratoryCooldowns.entrySet().removeIf(e -> e.getValue() < cutoff);
                }
                rv = null;
            }
        }
        if (isInbound && rv != null && rv.size() > 1)
            ctx.commSystem().exemptIncoming(rv.get(1));
        return rv;
    }

    /**
     * <p>Minimum share of pools that must be building.
     *
     * @param ctx the router's context
     * @return the percentage, from the config
     */
    private static int getMinNonfailingPct(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.exploratoryPeer.minNonfailingPct", 15);
    }
    /**
     * <p>How many of the hops drawn from the not-failing pool may be peers we have
     * never asked to build.
     * <p>One of them, not all of them. That pool is where exploratory builds
     * profile new peers, and it is also where their builds fail: once the
     * startup gate lifts, 96% of exploratory selections drew from it, and those
     * builds answered at 31% against 58% for the tiered draws the client pools
     * make. An uncapped draw put a never-asked peer in every middle hop of a
     * 3-hop tunnel, so the build paid two unknowns' failure rate at once. One
     * unknown per draw still profiles a new peer on every build.
     *
     * @param ctx the router's context
     * @return the count, from the config; 0 stops profiling peers this way
     * @since 0.9.72+
     */
    static int getMaxUnprovenHops(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.exploratoryPeer.maxUnprovenHops", 1);
    }
    /**
     * <p>How many never-asked peers this draw may take, given how the network is
     * answering builds.
     * <p>Profiling new peers is worth paying for while builds are landing and
     * not while they are not. That pool answered 31% of its builds against 58%
     * for the tiered draws the client pools make, so below the stress floor
     * every unknown hop is a bet on a network already losing them, and the draw
     * takes only peers we have asked before. The floor is the same one this
     * selection already applies to cross-pool diversity.
     *
     * @param configured the tuned budget, from {@link #getMaxUnprovenHops}
     * @param buildSuccess the build success ratio, fetched once per selection
     * @return the budget for this draw, 0 while the network is struggling
     * @since 0.9.72+
     */
    static int unprovenHops(int configured, double buildSuccess) {
        return buildSuccess < ClientPeerSelector.CROSS_POOL_BUILD_SUCCESS_MIN ? 0 : configured;
    }
    /**
     * <p>Most share of selections that may fall back to the high-capacity tier for
     * a router that is well connected or runs a floodfill.
     * <p>The wider not-failing pool is where we learn about new peers, and a
     * well-connected router should keep learning - but the fallback used to be
     * switched off entirely on that condition, which left a router watching a
     * 69% exploratory failure rate with no way to act on it. This is the knob
     * for how much of that failure rate gets relieved: a third of selections
     * still draw from the wider pool's unknowns often enough to keep profiling.
     *
     * @param ctx the router's context
     * @return the percentage, from the config
     * @since 0.9.72+
     */
    private static int getWellConnectedHighCapPct(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.exploratoryPeer.wellConnectedHighCapPct", 35);
    }
    /**
     * <p>Clamp the high-capacity fallback to the ceilings that apply to it.
     * <p>Two ceilings, and both used to be applied in the wrong order or not at
     * all: the general one keeps a minimum share of selections on the wider
     * not-failing pool so profiling continues, and the well-connected one limits
     * how far a router with plenty of connections leans on its top tier. The
     * well-connected ceiling is skipped for a router that is not well
     * connected - that is the case where leaning hard on the tiers is the right
     * answer to a collapsing build rate.
     * <p>Pure decision. No context access, safe for unit tests.
     *
     * @param failPct the fallback share the exploratory and client fail rates imply
     * @param minNonfailingPct least share that must stay on the not-failing pool
     * @param wellConnectedCap fallback ceiling for a well-connected router
     * @param wellConnected whether the router has many connections or a floodfill
     * @return the fallback percentage to use, 0-100
     * @since 0.9.72+
     */
    static int highCapFailPct(int failPct, int minNonfailingPct, int wellConnectedCap, boolean wellConnected) {
        // always try a little, this helps keep the failPct stat accurate too
        int pct = Math.min(failPct, 100 - minNonfailingPct);
        if (wellConnected)
            pct = Math.min(pct, wellConnectedCap);
        return pct;
    }
    /**
     * <p>Minimum active peers before the startup gate lifts.
     *
     * @param ctx the router's context
     * @return the count, from the config
     */
    private static int getMinActivePeersStartup(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.exploratoryPeer.minActivePeersStartup", 6);
    }
    /**
     * <p>Minimum active peers for a normal selection.
     *
     * @param ctx the router's context
     * @return the count, from the config
     */
    private static int getMinActivePeers(RouterContext ctx) {
        return ctx.getProperty("i2p.tunnel.exploratoryPeer.minActivePeers", 12);
    }

    /**
     * <p>Should we pick from the high cap pool instead of the larger not failing pool?
     * This should return false most of the time, but if the not-failing pool's
     * build success rate is much worse, return true so that reliability
     * is maintained.
     * @return whether pick high cap
     */
    private boolean shouldPickHighCap() {
        if (ctx.getBooleanProperty("router.exploreHighCapacity"))
            return true;

        // If we don't have enough connected peers, use exploratory
        // tunnel building to get us better-connected.
        // This is a tradeoff, we could easily lose our exploratory tunnels,
        // but with so few connected peers, anonymity suffers and reliability
        // will decline also, as we repeatedly try to build tunnels
        // through the same few peers.
        int active = ctx.commSystem().countActivePeers();
        if (active < getMinActivePeersStartup(ctx))
            return false;

        // no need to explore too wildly at first (if we have enough connected peers)
        long uptime = ctx.router().getUptime();
        if (uptime <= (SystemVersion.isAndroid() ? 15*60*1000L : 5*60*1000L))
            return true;
        // wait for first expiration of old RIs, if we had a long downtime
        if (uptime <= 61*60*1000L && ctx.router().getEstimatedDowntime() > 3*24*60*60*1000L)
            return true;
        // or at the end
        if (ctx.router().gracefulShutdownInProgress())
            return true;

        // see above
        if (active < getMinActivePeers(ctx))
            return false;

        // ok, if we aren't explicitly asking for it, we should try to pick peers
        // randomly from the 'not failing' pool.  However, if we are having a
        // hard time building exploratory tunnels, lets fall back again on the
        // high capacity peers, at least for a little bit.
        int failPct;
        // getEvents() will be 0 for first 10 minutes
        if (uptime <= 11*60*1000L) {
            failPct = 100 - getMinNonfailingPct(ctx);
        } else {
            // If well connected or ff, keep most draws on the wider pool -
            // congestion starts from the top - but do not leave this method on
            // that condition. Returning here also skipped the exploratory fail
            // rate the fallback is built on, so a well-connected router never
            // consulted its own answer: measured live with 3,262 established
            // peers, 96% of exploratory selections drew from the not-failing
            // pool and answered 31% of them, while the fallback meant to catch
            // that was unreachable. Cap the fallback instead of deleting it.
            boolean wellConnected = active > 500 || ctx.netDb().floodfillEnabled();
            failPct = highCapFailPct(getExploratoryFailPercentage(), getMinNonfailingPct(ctx),
                                     getWellConnectedHighCapPct(ctx), wellConnected);
        }
        return (failPct >= ctx.random().nextInt(100));
    }

    /**
     * <p>We should really use the difference between the exploratory fail rate
     * and the high capacity fail rate - but we don't have a stat for high cap,
     * so use the fast (== client) fail rate, it should be close
     * if the expl. and client tunnel lengths aren't too different.
     * So calculate the difference between the exploratory fail rate
     * and the client fail rate, normalized to 100:
     * 100 * ((Efail - Cfail) / (100 - Cfail))
     * Even this isn't the "true" rate for the NonFailingPeers pool, since we
     * are often building exploratory tunnels using the HighCapacity pool.
     * @return the exploratory fail percentage
     */
    private int getExploratoryFailPercentage() {
        int c = getFailPercentage("Client");
        int e = getFailPercentage("Exploratory");
        if (e <= c || e <= 25) // doing very well (unlikely)
            return 0;
        // Doing very badly? This is important to prevent network congestion collapse
        if (c >= 70 || e >= 75)
            return 100 - getMinNonfailingPct(ctx);
        return (100 * (e-c)) / (100-c);
    }

    /**
     * <p>Failure rate of one tunnel type.
     *
     * @param t the tunnel type's name
     * @return the failure percentage
     */
    private int getFailPercentage(String t) {
        String pfx = "tunnel.build" + t;
        int timeout = getEvents(pfx + "Expire", 10*60*1000L);
        int reject = getEvents(pfx + "Reject", 10*60*1000L);
        int accept = getEvents(pfx + "Success", 10*60*1000L);
        if (accept + reject + timeout <= 0)
            return 0;
        double pct = (double)(reject + timeout) / (accept + reject + timeout);
        return (int)(100 * pct);
    }

    /**
     * <p>Use current + last to get more recent and smoother data.
     *
     * @param stat the full stat name, e.g. {@code tunnel.buildExpire}
     * @param period the rate period in milliseconds
     * @return the event count for that period, 0 if the stat or rate is unknown
     */
    private int getEvents(String stat, long period) {
        RateStat rs = ctx.statManager().getRate(stat);
        if (rs == null)
            return 0;
        Rate r = rs.getRate(period);
        if (r == null)
            return 0;
        return (int) (r.computeAverages().getTotalEventCount());
    }
}
