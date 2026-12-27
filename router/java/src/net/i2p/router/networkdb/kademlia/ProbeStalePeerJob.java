package net.i2p.router.networkdb.kademlia;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.transport.Transport;
import net.i2p.util.Log;


/**
 * <p>Probes peers to verify they are still alive, using {@link DirectLookupJob} to ask
 * for their RouterInfo.  If they respond, lastHeardFrom/lastHeardAbout are
 * updated, making them pass the proof-of-life check in
 * {@link net.i2p.router.peermanager.ProfileOrganizer#isSelectable}.
 * <p>
 * During startup, probes ALL peers aggressively to quickly identify which
 * cached routers are still online.  After startup, falls back to probing
 * only stale peers (old RouterInfo, no recent proof of life).
 * <p>
 * Also serves the routing-table verify-before-add queue: peers named only
 * in someone else's search reply wait in the facade's pending set until a
 * probe here earns direct-contact evidence, and each cycle promotes the
 * pending peers that have since proved themselves into the k-buckets.
 *
 * @since 0.9.70
 */
class ProbeStalePeerJob extends JobImpl {
    /** <p>The log for the probe job. */
    private final Log _log;
    /** <p>The floodfill facade being probed. */
    private final FloodfillNetworkDatabaseFacade _facade;
    /** <p>When each peer was last probed. */
    private final Map<Hash, Long> _lastProbed;
    /**
     * <p>Probe scores for the current cycle's candidates, keyed by hash. Filled as
     * candidates are collected and cleared each cycle, so the sort comparator
     * is a pure map read instead of a netDb lookup. Bounded by
     * {@code STARTUP_MAX_PROBES_PER_CYCLE * 2}.
     */
    private final Map<Hash, Integer> _scores = new ConcurrentHashMap<>();
    /** <p>Times the job has run. */
    private int _runCount;

    /** <p>Interval between the probe cycles. */
    private static final long CYCLE_INTERVAL = 60L * 1000;
    /** <p>Most probes in one cycle. */
    private static final int MAX_PROBES_PER_CYCLE = 50;
    /** <p>More aggressive during startup to establish transport connections faster. */
    private static final int STARTUP_MAX_PROBES_PER_CYCLE = 100;
    /** <p>Time before probing a peer again. */
    private static final long PROBE_COOLDOWN = 10L * 60 * 1000;
    /** <p>Time a peer counts as recently alive. */
    private static final long PROOF_OF_LIFE_WINDOW_MS = 60L * 60 * 1000;
    /** <p>Interval of the startup burst cycles. */
    private static final long STARTUP_BURST_PERIOD = 5L * 60 * 1000;
    /** <p>Number of startup burst cycles. */
    private static final int STARTUP_BURST_CYCLES = 3;

    /**
     * <p>Stores the facade and logger, and empties the per-peer probe cooldown map.
     * @param ctx the router context
     * @param facade the floodfill network database facade
     */
    public ProbeStalePeerJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade) {
        super(ctx);
        _log = ctx.logManager().getLog(ProbeStalePeerJob.class);
        _facade = facade;
        _lastProbed = new ConcurrentHashMap<>();
        _runCount = 0;
    }

    public String getName() { return "Probe Stale Peers"; }

    @Override
    public void runJob() {
        RouterContext ctx = getContext();
        long uptime = ctx.router().getUptime();
        long now = ctx.clock().now();

        List<Hash> candidates = new ArrayList<>();
        _scores.clear();
        // Move pending peers that earned direct-contact evidence since the
        // last cycle into the routing buckets (verify-before-add drain).
        _facade.promoteUnverifiedPeers();
        long maxAge = ctx.getProperty(
            "profileOrganizer.maxRouterInfoAgeHours", 2) * 3600_000L;
        boolean isStartupBurst = (_runCount < STARTUP_BURST_CYCLES) ||
                                 (uptime > 0 && uptime < STARTUP_BURST_PERIOD);
        _runCount++;

        int maxCandidates = isStartupBurst ? STARTUP_MAX_PROBES_PER_CYCLE * 2 : MAX_PROBES_PER_CYCLE * 2;
        final Map<Hash, Integer> scores = _scores;

        // Pending unverified peers first — they need a probe to earn bucket
        // entry regardless of RouterInfo age, unlike the stale-RI sweep below.
        for (Hash peer : _facade.getUnverifiedPeersSnapshot()) {
            if (candidates.size() >= maxCandidates) break;
            Long last = _lastProbed.get(peer);
            if (last != null && now - last < PROBE_COOLDOWN) continue;
            if (ctx.commSystem().isEstablished(peer)) continue;
            RouterInfo ri = _facade.lookupRIUnvalidated(peer);
            if (ri == null || ri.isHidden()) continue;
            scores.put(peer, Integer.valueOf(score(ri)));
            candidates.add(peer);
        }

        for (Hash peer : ctx.profileOrganizer().selectAllPeers()) {
            if (candidates.size() >= maxCandidates) break;

            Long last = _lastProbed.get(peer);
            if (last != null && now - last < PROBE_COOLDOWN) continue;
            if (ctx.commSystem().isEstablished(peer)) continue;

            // Unvalidated on purpose: this sweep only needs presence and a
            // staleness score, and a validating lookup runs the whole
            // KademliaNetworkDatabaseFacade.validate() ban cascade once per
            // candidate (twice per candidate at 15s startup cadence). Expiry
            // eviction is ExpireRoutersJob's job, not a side effect of this one.
            RouterInfo ri = _facade.lookupRIUnvalidated(peer);
            if (ri == null || ri.isHidden()) continue;

            if (isStartupBurst) {
                // During startup: probe all peers regardless of RouterInfo age.
                // Stale-only filtering would miss offline peers with fresh caches.
                PeerProfile prof = ctx.profileOrganizer().getProfile(peer);
                if (prof != null && prof.getPeerTestTimeAverage() > 0) {
                    // Already ping-tested in this session — skip
                    continue;
                }
                scores.put(peer, Integer.valueOf(score(ri)));
                candidates.add(peer);
            } else {
                // Normal operation: probe peers with stale RouterInfo
                // and no recent proof of life.
                PeerProfile prof = ctx.profileOrganizer().getProfile(peer);
                boolean alive = prof != null &&
                                (prof.getLastSendSuccessful() > now - PROOF_OF_LIFE_WINDOW_MS ||
                                 prof.getLastHeardFrom() > now - PROOF_OF_LIFE_WINDOW_MS ||
                                 prof.getLastHeardAbout() > now - PROOF_OF_LIFE_WINDOW_MS);
                if (alive) continue;

                // Use shorter maxAge (1/3 of default, minimum 1h) for high-value peers
                // so their RIs are refreshed more aggressively for tunnel building.
                int score = score(ri);
                long tierMaxAge = (score >= 10) ? Math.max(maxAge / 3, 3600_000L) : maxAge;
                if (ri.getPublished() > now - tierMaxAge) continue;
                scores.put(peer, Integer.valueOf(score));
                candidates.add(peer);
            }
        }

        // Prioritize high-bandwidth reachable peers first. The score depends
        // only on the RouterInfo, so it is computed once per candidate above
        // and read back here — a comparator calling score() would re-look-up
        // (and, before this change, re-validate) the RouterInfo on every one of
        // the ~n*log(n) comparisons. Same pattern as RefreshRoutersJob.
        if (candidates.size() > 1) {
            Collections.sort(candidates, (a, b) -> Integer.compare(scores.getOrDefault(b, Integer.valueOf(0)),
                                                                  scores.getOrDefault(a, Integer.valueOf(0))));
        }

        int maxProbes = isStartupBurst ? STARTUP_MAX_PROBES_PER_CYCLE : MAX_PROBES_PER_CYCLE;
        int probed = 0;
        for (Hash peer : candidates) {
            if (probed >= maxProbes) break;

            _lastProbed.put(peer, now);
            probed++;

            RouterInfo ri = _facade.lookupRIUnvalidated(peer);
            if (ri != null && _log.shouldInfo()) {
                _log.info("Pinging " + (isStartupBurst ? "startup" : "stale") +
                          " peer [" + peer.toShortBase64() + "]" +
                          " -> Router info published " +
                          DataHelper.formatDuration(now - ri.getPublished()) + " ago");
            }

            ctx.profileOrganizer().demoteIfStale(peer);
            _facade.probeStalePeer(peer, ri);

            // During startup burst, explicitly trigger transport session
            // establishment to this peer. The NetDB probe (above) only sends
            // a DatabaseLookup to a floodfill — this ensures the probed peer
            // itself gets a transport connection for tunnel building.
            // Prefer NTCP when available since SSU establishment is timing out.
            if (isStartupBurst && ri != null) {
                DatabaseStoreMessage warm = new DatabaseStoreMessage(ctx);
                warm.setEntry(ri);
                warm.setMessageExpiration(ctx.clock().now() + 30L * 1000);
                OutNetMessage onm = new OutNetMessage(ctx, warm,
                    ctx.clock().now() + 30L * 1000,
                    OutNetMessage.PRIORITY_MY_NETDB_STORE, ri);
                // Check if peer supports NTCP — if so, send directly through NTCP
                // to bypass the transport selector that always prefers SSU.
                if (!ri.getTargetAddresses("NTCP", "NTCP2").isEmpty()) {
                    Transport ntcp = ctx.commSystem().getTransports().get("NTCP");
                    if (ntcp != null) {
                        ntcp.send(onm);
                    } else {
                        ctx.outNetMessagePool().add(onm);
                    }
                } else {
                    ctx.outNetMessagePool().add(onm);
                }
            }
        }

        if (_log.shouldInfo() && probed > 0) {
            _log.info("Pinged " + probed + " " +
                      (isStartupBurst ? "startup" : "stale") + " peers" +
                      (!isStartupBurst ? "" : " (" + candidates.size() + " candidates remaining)"));
        }

        long interval = isStartupBurst ? 15 * 1000 : CYCLE_INTERVAL;
        requeue(interval);
    }

    /**
     * <p>Score a peer for startup probing priority.
     * Higher score = probe sooner.
     * <p>Pure function of the RouterInfo: no context access, so it is directly
     * unit-testable and can be computed once per candidate instead of once per
     * comparison.
     *
     * @param ri the peer's RouterInfo (non-null)
     * @return the probe priority score; higher is probed sooner
     * @since 0.9.71+
     */
    static int score(RouterInfo ri) {
        int score = 0;
        String cap = ri.getCapabilities();
        if (cap != null) {
            if (cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0) score += 10;
            if (cap.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0) score += 5;
        }

        String bw = ri.getBandwidthTier();
        if (bw != null) {
            if (bw.equals("X")) score += 8;
            else if (bw.equals("P")) score += 6;
            else if (bw.equals("O")) score += 4;
        }

        return score;
    }
}
