package net.i2p.router.peermanager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.MessageSelector;
import net.i2p.router.ReplyJob;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>
 * Periodically tests selected peers to gather real-time performance data and update peer profiles.
 * <p>This job runs continuously when enabled, selecting peers based on bandwidth tier, reachability,
 * and version compatibility. Tests are performed by sending a DatabaseStoreMessage containing the
 * peer's own RouterInfo back to itself through the tunnel system, measuring response times and
 * connectivity.</p>
 * <p><b>Peer Selection Criteria:</b></p>
 * <ul>
 * <li>High-bandwidth tiers (O, P, X) with reachability capability</li>
 * <li>Version 0.9.57+ for compatibility</li>
 * <li>Configurable concurrency based on system resources</li>
 * </ul>
 * <p><b>Performance Impact:</b></p>
 * <ul>
 * <li>Adaptive delays based on system load and uptime</li>
 * <li>CPU throttling when load exceeds 80%</li>
 * <li>Automatic timeout adjustment based on historical test times</li>
 * </ul>
 * <p><b>Future Considerations:</b></p>
 * <ul>
 * <li>Evaluate necessity of peer testing in current network conditions</li>
 * <li>Consider alternative test methods beyond RI self-messaging</li>
 * <li>Integration with {@link net.i2p.router.peermanager.PeerManager#selectPeers} optimization</li>
 * </ul>
 */
public class PeerTestJob extends JobImpl {
    /** <p>Logger for peer tests. */
    private final Log _log;
    /** <p>The peer manager we report results to. */
    private PeerManager _manager;
    /** <p>Whether to continue testing. */
    private boolean _keepTesting;
    /**
     * <p>The delay the last requeue row actually reported, or -1 before the first
     * one. The job requeues every round and the delay is the same value round
     * after round, so an unconditional row printed some 1,200 identical lines in
     * the first four hours of a run.
     */
    private long _lastLoggedDelayMs = -1;
    /** <p>Peers tested before the random ones. */
    private final List<Hash> _priorityPeers = new ArrayList<>();
    /** <p>Default delay between peer tests. */
    private static final long DEFAULT_PEER_TEST_DELAY = 5*60*1000L;
    /**
     * <p>Property key setting the pause before a peer test starts.
     */
    public static final String PROP_PEER_TEST_DELAY = "router.peerTestDelay";
    /** <p>Default number of peers to test concurrently. */
    private static final int DEFAULT_PEER_TEST_CONCURRENCY = 1;
    /**
     * <p>Property key setting how many peers are tested at once.
     */
    public static final String PROP_PEER_TEST_CONCURRENCY = "router.peerTestConcurrency";
    /** <p>Default timeout in milliseconds. */
    private static final int DEFAULT_PEER_TEST_TIMEOUT = 10000;
    /**
     * <p>Property key setting how long a peer test may take, in milliseconds.
     */
    public static final String PROP_PEER_TEST_TIMEOUT = "router.peerTestTimeout";

    /**
     * <p>Creates a new PeerTestJob instance and initializes required statistics.
     *
     * @param context the router context for accessing services like logging and statistics
     */
    public PeerTestJob(RouterContext context) {
        super(context);
        _log = context.logManager().getLog(PeerTestJob.class);
        _keepTesting = false;
        getContext().statManager().createRequiredRateStat("peer.testOK", "Time a successful test takes (ms)", "Peers", RateConstants.TUNNEL_RATES);
        getContext().statManager().createRequiredRateStat("peer.testTooSlow", "Excess time taken by too slow test (ms)", "Peers", RateConstants.TUNNEL_RATES);
        getContext().statManager().createRequiredRateStat("peer.testTimeout", "Number of test timeouts (no reply)", "Peers", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
    }

    /**
     * <p>Average successful peer test time over the last minute.
     *
     * @return average test time in milliseconds, or 0 if no context available
     */
    public int getAvgPeerTestTime() {
        if (getContext() == null)
            return 0;
        RateStat rs = getContext().statManager().getRate("peer.testOK");
        Rate r = rs.getRate(RateConstants.ONE_MINUTE);
        return (int) r.getLifetimeAverageValue();
    }

    /**
     * <p>Total average peer test time over the last hour, including slow tests.
     *
     * @return total average test time in milliseconds, or 0 if no context available
     * @since 0.9.49+
     */
    public int getTotalAvgPeerTestTime() {
        if (getContext() == null)
            return 0;
        RateStat ok = getContext().statManager().getRate("peer.testOK");
        Rate rok = ok.getRate(RateConstants.ONE_HOUR);
        RateStat tooslow = getContext().statManager().getRate("peer.testTooSlow");
        Rate rtooslow = tooslow.getRate(RateConstants.ONE_HOUR);
        return (int) rok.getLifetimeAverageValue() + (int) rtooslow.getLifetimeAverageValue();
    }

    /** <p>Uptime threshold for the aggressive startup profiling phase (4 hours). */
    private static final long STARTUP_PHASE_MS = 4 * 60 * 60 * 1000L;
    /** <p>Uptime threshold for the warm-up decay phase (12 hours). */
    private static final long WARMUP_PHASE_MS = 12 * 60 * 60 * 1000L;
    /** <p>Delay during the aggressive startup phase. */
    private static final long STARTUP_DELAY_MS = 3 * 1000L;
    /** <p>Delay during the warm-up decay phase. */
    private static final long WARMUP_DELAY_MS = 5 * 1000L;
    /** <p>Delay during steady state. */
    private static final long STEADY_DELAY_MS = 8 * 1000L;

    /**
     * <p>Calculates the delay before starting the next round of peer tests.
     * <p>Three-phase decay based on uptime:</p>
     * <ul>
     * <li>0–4 hours (startup): 3s — aggressively profile all fast peers</li>
     * <li>4–12 hours (warm-up): 5s — ramp down while keeping data fresh</li>
     * <li>12+ hours (steady): 8s — maintenance cadence</li>
     * </ul>
     * <p>User override via {@link #PROP_PEER_TEST_DELAY} is respected for the steady-state
     * value only; startup and warm-up phases use hardcoded values.</p>
     *
     * @return delay in milliseconds before next test round
     */
    private long getPeerTestDelay() {
        long uptime = getContext().router().getUptime();
        if (uptime < STARTUP_PHASE_MS) {
            return STARTUP_DELAY_MS;
        } else if (uptime < WARMUP_PHASE_MS) {
            return WARMUP_DELAY_MS;
        } else {
            long configured = getContext().getProperty(PROP_PEER_TEST_DELAY, DEFAULT_PEER_TEST_DELAY);
            return Math.max(configured, STEADY_DELAY_MS);
        }
    }

    /**
     * <p>Determines the timeout for individual peer tests with automatic adjustment.
     * <p>Ensures timeout is never set below the average successful test time
     * to avoid false timeouts during normal operation.</p>
     *
     * @return timeout in milliseconds, adjusted if necessary
     */
    private int getTestTimeout() {
        int testTimeout = getContext().getProperty(PROP_PEER_TEST_TIMEOUT, DEFAULT_PEER_TEST_TIMEOUT);
        int avgTestTime = getAvgPeerTestTime();
        // Never reduce below the configured default — only auto-increase
        // if the average successful test time exceeds it
        if (avgTestTime > testTimeout)
            return avgTestTime + 5000;
        return testTimeout;
    }

    /**
     * <p>Determines the number of peers to test concurrently based on router uptime.
     * <p>Three-phase decay:</p>
     * <ul>
     * <li>0–4 hours (startup): 4 — profile all fast peers quickly</li>
     * <li>4–12 hours (warm-up): 3 — ramp down</li>
     * <li>12+ hours (steady): 1 — maintenance cadence</li>
     * </ul>
     * <p>Concurrency is limited to 1 when CPU load exceeds 95% to prevent system overload.</p>
     *
     * @return number of peers to test in parallel
     */
    private int getTestConcurrency() {
        if (SystemVersion.getCPULoadAvg() > 95) {return 1;}
        long uptime = getContext().router().getUptime();
        if (uptime < STARTUP_PHASE_MS) {
            return 4;
        } else if (uptime < WARMUP_PHASE_MS) {
            return 3;
        } else {
            return getContext().getProperty(PROP_PEER_TEST_CONCURRENCY, DEFAULT_PEER_TEST_CONCURRENCY);
        }
    }

    /**
     * <p>Starts the peer testing process.
     * <p>Schedules the first test run with the configured delay. If uptime is
     * under 3 minutes, the log notes that testing will commence shortly.</p>
     *
     * @param manager the peer manager to use for peer selection
     */
    public synchronized void startTesting(PeerManager manager) {
        _manager = manager;
        _keepTesting = true;
        // Schedule initial test with adaptive delay
        long startDelay = getPeerTestDelay();
        this.getTiming().setStartAfter(getContext().clock().now() + startDelay);
        getContext().jobQueue().addJob(this);
        long uptime = getContext().router().getUptime();
        if (uptime < 3*60*1000L) {
            if (_log.shouldInfo()) {_log.info("Peer testing will commence in " + DataHelper.formatDuration(startDelay));}
        } else if (_log.shouldInfo()) {
            _log.info("Initialising peer tests -> Timeout: " + DataHelper.formatDuration(getTestTimeout()) + " per peer");
        }
    }

    /**
     * <p>Stops the peer testing process gracefully.
     * <p>The current test round will complete, but no new rounds will be scheduled.</p>
     */
    public synchronized void stopTesting() {
        _keepTesting = false;
        if (_log.shouldInfo()) {_log.info("Ending peer tests");}
    }

    /**
     * <p>Schedule peers for priority testing (e.g., from slow tunnels).
     * These peers will be tested on the next test cycle before other peers.
     *
     * @param peers list of peer hashes to test urgently
     * @since 0.9.69+
     */
    public synchronized void schedulePriorityTests(List<Hash> peers) {
        if (peers == null || peers.isEmpty()) return;
        synchronized (_priorityPeers) {
            for (Hash peer : peers) {
                if (!_priorityPeers.contains(peer)) {
                    _priorityPeers.add(peer);
                }
            }
        }
        if (_log.shouldInfo()) {
            _log.info("Scheduled " + peers.size() + " priority peer tests");
        }
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue and the logs,
     *         "Test Peers"
     */
    public String getName() { return "Test Peers"; }

    /**
     * <p>Main job execution loop that performs peer testing with adaptive scheduling.
     * <p>
     * Process flow:
     * <ol>
     * <li>Check if testing should continue</li>
     * <li>Select peers for testing based on criteria</li>
     * <li>Test each selected peer</li>
     * <li>Adapt next run delay based on system conditions</li>
     * </ol>
     * <p><b>Adaptive Behavior:</b></p>
     * <ul>
     * <li>Skip the round and multiply delay by 5 if job lag &gt; 2000ms</li>
     * <li>Scale delay proportionally to lag (1 + lag/500, capped at 5 min) if
     *     job lag &gt; 300ms or CPU load &gt; 80%</li>
     * <li>Normal delay otherwise</li>
     * </ul>
     */
    public void runJob() {
        long lag = getContext().jobQueue().getMaxLag();
        boolean keepTesting;
        synchronized(this) {
            keepTesting = _keepTesting;
        }
        if (!keepTesting) return;

        try {
            // Select and test peers for this round
            Set<RouterInfo> peers;
            try {
                peers = selectPeersToTest();
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Selecting peers to test failed -> Testing no peers this round" +
                              Log.errorWords(e));
                peers = Collections.emptySet();
            }
            for (RouterInfo peer : peers) {
                testPeer(peer);
            }
        } finally {
            // Always requeue — even on exception — so the job never dies.
            // A dead peer test job means startup profiling stalls permanently.
            long baseDelay = getPeerTestDelay();
            long delay;
            if (lag > 2000) {
                // System under heavy load — skip this round entirely
                if (_log.shouldWarn()) {
                    _log.warn("Extreme Job lag (" + lag + "ms) -> Skipping peer test round");
                }
                delay = baseDelay * 5;
            } else if (lag > 300 || SystemVersion.getCPULoadAvg() > 80) {
                // Scale delay proportionally: 500ms lag → 2×, 1000ms lag → 3×
                double multiplier = 1.0 + (lag / 500.0);
                delay = Math.min((long)(baseDelay * multiplier), 5 * 60 * 1000L);
                if (_log.shouldInfo()) {
                    _log.info("High Job lag (" + lag + "ms) -> Scaling delay to " + delay + "ms (base: " + baseDelay + "ms)");
                    // this row already carries the delay, so the requeue row
                    // below would print the same number twice in one round
                    _lastLoggedDelayMs = delay;
                }
            } else {
                delay = baseDelay;
            }
            requeue(delay);
            if (_log.shouldInfo()) {
                String delayRow = nextDelayRow(delay, _lastLoggedDelayMs);
                if (delayRow != null) {
                    _lastLoggedDelayMs = delay;
                    _log.info(delayRow);
                }
            }
        }
    }

    /**
     * <p>Builds the row reporting when the next peer test round runs, or returns
     * null when the delay is the one the last row already reported. The delay
     * only moves when job lag or the CPU load changes it, so a row every round
     * repeats a number the reader has just seen.
     *
     * @param delay how long until the next round, in ms
     * @param lastLogged the delay the previous row named, or -1 for the first
     *                   round of this run
     * @return the log row, with the delay in the unit that fits it, or null when
     *         there is nothing new to report
     * @since 0.9.72+
     */
    static String nextDelayRow(long delay, long lastLogged) {
        if (delay == lastLogged)
            return null;
        return "Next peer test run in " + DataHelper.formatDuration(delay);
    }

    /**
     * <p>Selects peers for testing based on performance and capability criteria.
     * <p><b>Selection Criteria:</b></p>
     * <ul>
     * <li><b>Priority:</b> peers recorded from slow tunnels, tested first</li>
     * <li><b>Regular:</b> all profiled peers with a RouterInfo and version
     *     0.9.57+, sorted by tier priority then staleness</li>
     * <li><b>Excluded:</b> Missing local RouterInfo or profile, or a version
     *     older than 0.9.57</li>
     * </ul>
     * <p><b>Performance Impact:</b></p>
     * <ul>
     * <li>Uses cached lookups to minimize database queries</li>
     * <li>Pre-parses capabilities to avoid repeated string operations</li>
     * <li>Logs skipped peers with specific reasons for debugging</li>
     * </ul>
     *
     * @return set of RouterInfo structures for testing (excluding self)
     */
    private Set<RouterInfo> selectPeersToTest() {
        PeerManager manager;
        synchronized(this) {
            manager = _manager;
        }
        ProfileOrganizer organizer = getContext().profileOrganizer();
        Set<RouterInfo> peers = new HashSet<>();

        // First, test priority peers (from slow tunnels)
        List<Hash> priorityPeers;
        synchronized (_priorityPeers) {
            priorityPeers = new ArrayList<>(_priorityPeers);
            _priorityPeers.clear();
        }
        if (!priorityPeers.isEmpty()) {
            for (Hash peer : priorityPeers) {
                PeerData data = new PeerData(getContext(), peer);
                if (data.routerInfo != null) {
                    peers.add(data.routerInfo);
                    if (_log.shouldDebug()) {
                        _log.debug("Testing priority peer: [" + peer.toShortBase64() + "]");
                    }
                }
            }
        }

        // Now get regular peers, prioritizing by tier: fast > high-cap > all.
        // All profiled peers with a RouterInfo are eligible; we sort by tier
        // priority then by staleness so the most important and most stale
        // peers are tested first.
        // Fetched once: getTestConcurrency() reads a property and calls
        // SystemVersion.getCPULoadAvg() (a /proc read on Linux), and the value
        // cannot change within one round — the two later uses in this method are
        // the same round as this one.
        int concurrency = getTestConcurrency();
        int needed = concurrency - peers.size();
        if (needed > 0) {
            // Use non-blocking selection to avoid stalling on reorganize()'s
            // write lock.  If the lock is held, skip this round and requeue.
            List<Hash> peerHashes = manager.selectTestPeersNonBlocking(needed * 4);
            if (peerHashes == null) {
                _log.infoThrottled("peer-test-skipped",
                        "Peer test round skipped -> Reorganize holds the profile write lock");
                return peers;
            }

            List<PeerData> validCandidates = new ArrayList<>();
            for (Hash peer : peerHashes) {
                PeerData data = new PeerData(getContext(), peer);

                // Skip if already testing as priority
                if (priorityPeers.contains(peer)) continue;
                // Need RouterInfo and profile to test
                if (data.routerInfo == null || data.profile == null) continue;
                // Skip incompatible versions
                if (VersionComparator.comp(data.routerInfo.getVersion(), "0.9.57") < 0) continue;

                validCandidates.add(data);
            }

            // Sort: tier priority (fast=0, high-cap=1, other=2),
            // then by tunnelTestTimeAvgLastUpdate ascending (never tested first).
            // Uses persisted EWMA timestamp so untested peers are prioritized after restart.
            // Tier rank is resolved once per candidate, not once per comparison.
            // isFast()/isHighCapacity() each take the reorganize read lock
            // (ProfileOrganizer.isX), so computing them inside the comparator
            // cost 4 read-lock acquisitions per comparison, O(n log n) times —
            // the only reason this block is not purely arithmetic.
            for (PeerData data : validCandidates) {
                data.tierRank = tierRank(organizer, data.profile.getPeer());
            }
            validCandidates.sort(PeerData::compareByTierThenStaleness);

            // Add top candidates up to concurrency limit
            for (PeerData data : validCandidates) {
                if (peers.size() >= concurrency) break;
                peers.add(data.routerInfo);
            }
        }

        if (concurrency != 1 && !peers.isEmpty() && _log.shouldInfo())
            _log.info("Running " + peers.size() + " concurrent peer tests (" + priorityPeers.size() + " priority)");
        return peers;
    }

    /**
     * <p>The row for a peer test that cannot start because the NetDB holds no RouterInfo
     * for the gateway of our inbound tunnel.
     * <p>The gateway is named because it is the one thing this branch knows and the only
     * thing a reader can check: the old row said "Probably a dead tunnel" and named
     * neither the tunnel nor its gateway, so 36 rows in 73 minutes on a live router could
     * not be lined up with the tunnel that had just died. Naming the gateway also splits
     * the two causes the hedge covered - a gateway whose RouterInfo expired is a dead
     * tunnel, one the NetDB never held is a lookup gap.
     *
     * @param gateway the gateway's hash, from the inbound tunnel's hop list
     * @param tunnelId our inbound tunnel's receive ID
     * @return the row on one line - the finding, the gateway and the tunnel
     * @since 0.9.72+
     */
    static String noGatewayRow(Hash gateway, TunnelId tunnelId) {
        return "Cannot start a peer test -> No RouterInfo for our inbound gateway [" +
               gateway.toShortBase64() + "] * Tunnel ID: " + tunnelId;
    }

    /**
     * <p>Fire off the necessary jobs and messages to test the given peer
     * The message is a store of the peer's RI to itself,
     * with a reply token.
     *
     * @param peer the peer to test
     */
    private void testPeer(RouterInfo peer) {
        TunnelInfo inTunnel = getInboundTunnelId();
        if (inTunnel == null) {
            if (_log.shouldWarn())
                _log.warn("Cannot start a peer test -> No inbound tunnel to receive the reply");
            return;
        }
        TunnelId inTunnelId = inTunnel.getReceiveTunnelId(0);

        RouterInfo inGateway = getContext().netDb().lookupRouterInfoLocally(inTunnel.getPeer(0));
        if (inGateway == null) {
            if (_log.shouldWarn())
                _log.warn(noGatewayRow(inTunnel.getPeer(0), inTunnelId));
            return;
        }

        int timeoutMs = getTestTimeout();
        long expiration = getContext().clock().now() + timeoutMs;

        long nonce = 1 + getContext().random().nextLong(I2NPMessage.MAX_ID_VALUE - 1);
        DatabaseStoreMessage msg = buildMessage(peer, inTunnelId, inGateway.getIdentity().getHash(), nonce, expiration);

        TunnelInfo outTunnel = getOutboundTunnelId();
        if (outTunnel == null) {
            if (_log.shouldWarn())
                _log.warn("Cannot start a peer test -> No outbound tunnel to send the test through");
            return;
        }

        TunnelId outTunnelId = outTunnel.getSendTunnelId(0);

        String shortHash = peer.getIdentity().getHash().toShortBase64();
        PeerProfile prof = getContext().profileOrganizer().getProfile(peer.getIdentity().getHash());
        if (prof != null) {
            prof.setLastTestStarted(getContext().clock().now());
        }
        if (_log.shouldDebug()) {
            _log.debug("Initiating peer test of [" + shortHash + "] \n* Outbound: " + outTunnel + "\n* Inbound: " + inTunnel);
        } else if (_log.shouldInfo()) {
            _log.info("Initiating peer test of [" + shortHash + "]");
        }

        ReplySelector sel = new ReplySelector(peer.getIdentity().getHash(), nonce, expiration);
        PeerReplyFoundJob reply = new PeerReplyFoundJob(getContext(), peer, inTunnel, outTunnel);
        PeerReplyTimeoutJob timeoutJob = new PeerReplyTimeoutJob(getContext(), peer, inTunnel, outTunnel, sel);

        getContext().messageRegistry().registerPending(sel, reply, timeoutJob);
        getContext().tunnelDispatcher().dispatchOutbound(msg, outTunnelId, null, peer.getIdentity().getHash());
    }

    /**
     * <p>What tunnel will we send the test out through?
     *
     * @return tunnel id (or null if none are found)
     */
    private TunnelInfo getOutboundTunnelId() {
        return getContext().tunnelManager().selectOutboundTunnel();
    }

    /**
     * <p>What tunnel will we get replies through?
     *
     * @return tunnel id (or null if none are found)
     */
    private TunnelInfo getInboundTunnelId() {
        return getContext().tunnelManager().selectInboundTunnel();
    }

    /**
     * <p>Build a message to test the peer with.
     * The message is a store of the peer's RI to itself,
     * with a reply token.
     *
     * @param peer the peer whose own RouterInfo is stored back to it
     * @param replyTunnel the id of our inbound tunnel the reply must return through
     * @param replyGateway the hash of that tunnel's gateway, asked to forward the reply
     * @param nonce the reply token echoed in the response so we can match it to this test
     * @param expiration the message expiration time in ms since epoch
     * @return the assembled DatabaseStoreMessage carrying the reply token
     */
    private DatabaseStoreMessage buildMessage(RouterInfo peer, TunnelId replyTunnel, Hash replyGateway, long nonce, long expiration) {
        DatabaseStoreMessage msg = new DatabaseStoreMessage(getContext());
        msg.setEntry(peer);
        msg.setReplyGateway(replyGateway);
        msg.setReplyTunnel(replyTunnel);
        msg.setReplyToken(nonce);
        msg.setMessageExpiration(expiration);
        return msg;
    }

    /**
     * <p>Selection priority for a test candidate: tier first (fast 0, high-cap 1,
     * other 2), then staleness of the persisted tunnel-test EWMA so never-tested
     * peers go first.
     * <p>
     * Precomputed by {@link PeerTestJob#tierRank} rather than derived from
     * {@code ProfileOrganizer.isFast}/{@code isHighCapacity} inside the
     * comparator: those take the reorganize read lock, and calling them per
     * comparison meant 4 lock acquisitions per comparison across an
     * {@code O(n log n)} sort.
     *
     * @param organizer the profile organizer holding the fast and high-capacity sets
     * @param peer the test candidate whose tier is ranked
     * @return 0 for fast, 1 for high capacity, 2 for everything else
     * @since 0.9.71+
     */
    private static int tierRank(ProfileOrganizer organizer, Hash peer) {
        if (organizer.isFast(peer)) return 0;
        if (organizer.isHighCapacity(peer)) return 1;
        return 2;
    }

    /**
     * <p>Cached peer data to eliminate repeated lookups and string parsing.
     * <p>This class consolidates all frequently accessed peer information into a single
     * object, reducing database queries and improving performance during peer testing.
     * All data is immutable once created, making it thread-safe for concurrent testing.</p>
     * <p><b>Performance Benefits:</b></p>
     * <ul>
     * <li>Single netDb lookup instead of multiple calls</li>
     * <li>Pre-parsed capability flags (no repeated string operations)</li>
     * <li>Cached short hash for logging (avoids repeated base64 encoding)</li>
     * <li>Tier rank resolved once per candidate instead of per sort comparison</li>
     * </ul>
     */
    private static class PeerData {
        /**
         * <p>Precomputed tier priority, 0 (fast) to 2 (other). Assigned before
         * sorting; see {@link PeerTestJob#tierRank}.
         * @since 0.9.71+
         */
        int tierRank;
        /** <p>The peer's RouterInfo from the network database (null if not found locally). */
        final RouterInfo routerInfo;
        /** <p>The peer's performance profile (null if no profile exists). */
        final PeerProfile profile;
        /** <p>Shortened hash identifier for logging (first 6 chars of base64). */
        final String shortHash;
        /** <p>Whether the peer has the reachable capability flag. */
        final boolean isReachable;
        /** <p>The peer's bandwidth tier (O, P, X, K, L, M, N) or empty string. */
        final String bandwidthTier;
        /** <p>Raw capabilities string from {@link RouterInfo} (may be null). */
        final String capabilities;

        /**
         * <p>Creates a new PeerData instance by looking up all necessary information.
         *
         * @param ctx the router context for accessing network database and profiles
         * @param peerHash the hash of the peer to gather data for
         */
        PeerData(RouterContext ctx, Hash peerHash) {
            // Generate short hash once for all logging operations
            this.shortHash = peerHash.toShortBase64();

            // Single database lookup to avoid repeated calls
            this.routerInfo = ctx.netDb().lookupRouterInfoLocally(peerHash);
            this.profile = ctx.profileOrganizer().getProfile(peerHash);

            if (routerInfo != null) {
                this.bandwidthTier = routerInfo.getBandwidthTier();
                this.capabilities = routerInfo.getCapabilities();
                // Pre-parse reachability to avoid repeated string operations
                this.isReachable = capabilities != null &&
                                 capabilities.indexOf(Router.CAPABILITY_REACHABLE) >= 0;
            } else {
                // Safe defaults for missing RouterInfo
                this.bandwidthTier = "";
                this.capabilities = "";
                this.isReachable = false;
            }
        }

        /**
         * <p>Order candidates by tier, then by staleness of the persisted
         * tunnel-test EWMA (never tested first).
         * <p>
         * Reads only precomputed fields, so the sort performs no lock
         * acquisition at all.
         *
         * @param a the candidate on the left of the comparison
         * @param b the candidate on the right of the comparison
         * @return negative if a sorts first
         * @since 0.9.71+
         */
        static int compareByTierThenStaleness(PeerData a, PeerData b) {
            int tierCmp = a.tierRank - b.tierRank;
            if (tierCmp != 0) return tierCmp;
            return Long.compare(a.profile.getTunnelTestTimeAvgLastUpdate(),
                                b.profile.getTunnelTestTimeAvgLastUpdate());
        }
    }

    /**
     * <p>Simple selector looking for a dbStore of the peer specified.
     */
    private class ReplySelector implements MessageSelector {
        /** <p>When the selector stops matching. */
        private final long _expiration;
        /** <p>The nonce the reply must carry. */
        private final long _nonce;
        /** <p>The peer being tested. */
        private final Hash _peer;
        /** <p>Base64 prefix of the peer, for the logs. */
        private final String _shortHash;
        /** <p>True once the reply matched. */
        private boolean _matchFound;

        /**
         * <p>Records the peer, nonce and expiry this outstanding test expects.
         *
         * @param peer the peer being tested
         * @param nonce the nonce the reply must carry
         * @param expiration when the selector stops matching
         */
        public ReplySelector(Hash peer, long nonce, long expiration) {
            _nonce = nonce;
            _expiration = expiration;
            _peer = peer;
            _shortHash = peer.toShortBase64();
            _matchFound = false;
        }
        /**
         * <p>Whether to keep matching replies for this test.
         */
        public boolean continueMatching() { return false; }
        /**
         * <p>Expiration time of this reply match.
         *
         * @return the time in milliseconds after which this selector stops
         *         matching replies to the outstanding test
         */
        public long getExpiration() { return _expiration; }
        /**
         * <p>Whether the message matches this test.
         *
         * @return true only for a DeliveryStatusMessage whose message ID equals
         *         the nonce this test is waiting on
         */
        public boolean isMatch(I2NPMessage message) {
            if (message.getType() != DeliveryStatusMessage.MESSAGE_TYPE) {
                return false;
            }

            DeliveryStatusMessage msg = (DeliveryStatusMessage)message;
            if (_nonce != msg.getMessageId()) {
                return false;
            }

            PeerData data = new PeerData(getContext(), _peer);
            if (data.routerInfo == null || data.profile == null) {
                return false;
            }

            long timeLeft = _expiration - getContext().clock().now();
            int timeout = getTestTimeout();
            float testAvg = data.profile.getPeerTestTimeAverage();

            if (isSlowTier(data)) {
                handleSlowTier(data.profile);
            } else if (timeLeft < 0) {
                handleTimeout(data, timeLeft);
            } else {
                return handleSuccessfulTest(data, timeout, testAvg, timeLeft);
            }

            return false;
        }

        /**
         * <p>Checks whether the peer is in the slow tier.
         *
         * @param data the peer's test data
         * @return true if the peer is slow
         */
        private boolean isSlowTier(PeerData data) {
            return data.bandwidthTier.equals("L") || data.bandwidthTier.equals("M") ||
                   data.bandwidthTier.equals("N") || !data.isReachable;
        }

        /**
         * <p>Handles a successful test of a slow-tier peer.
         *
         * @param prof the peer's profile
         */
        private void handleSlowTier(PeerProfile prof) {
            try {
                getContext().profileOrganizer().demoteIfHighLatency(_peer);
                if (_log.shouldInfo())
                    _log.info("Demoting [" + _shortHash + "] -> L, M, N or unreachable");
            } catch (NumberFormatException nfe) { /* ignored */ }
        }

        /**
         * <p>Handles a peer test timeout.
         *
         * @param data the peer's test data
         * @param timeLeft time left in the job
         */
        private void handleTimeout(PeerData data, long timeLeft) {
            if (_log.shouldInfo())
                _log.info("[" + _shortHash + "] -> Test reply took too long: " + DataHelper.formatDuration(0 - timeLeft) + " over budget");

            getContext().statManager().addRateData("peer.testTooSlow", 0 - timeLeft);

            if (isHighBandwidthTier(data)) {
                try {
                    getContext().profileOrganizer().demoteIfNotLowLatency(_peer);
                    if (_log.shouldInfo())
                        _log.info("Demoting [" + _shortHash + "] -> Test timeout");
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        }

        /**
         * <p>Checks whether the peer is in the high bandwidth tier.
         *
         * @param data the peer's test data
         * @return true if the peer is high bandwidth
         */
        private boolean isHighBandwidthTier(PeerData data) {
            return data.bandwidthTier.equals("N") || data.bandwidthTier.equals("O") ||
                   data.bandwidthTier.equals("P") || data.bandwidthTier.equals("X");
        }

        /**
         * <p>Records a successful test and updates the profile.
         *
         * @param data the peer's test data
         * @param timeout the test timeout used
         * @param testAvg the peer's average test time
         * @param timeLeft time left in the job
         * @return true if the peer should be failed
         */
        private boolean handleSuccessfulTest(PeerData data, int timeout, float testAvg, long timeLeft) {
            getContext().statManager().addRateData("peer.testOK", getTestTimeout() - timeLeft);

            // Record ping response time so peer pre-qualification can confirm this peer has been tested
            float responseMs = getTestTimeout() - timeLeft;
            data.profile.updatePeerTestTimeAverage(responseMs);

            if (testAvg > (timeout * 2L) && isHighBandwidthTier(data)) {
                try {
                    getContext().profileOrganizer().demoteIfNotLowLatency(_peer);
                    if (_log.shouldInfo())
                        _log.info("Demoting [" + _shortHash + "]" +
                                  " -> Average response is over twice timeout value");
                } catch (NumberFormatException nfe) { /* ignored */ }
                return false;
            }

            if (!data.profile.isLowLatency() &&
                data.capabilities != null && data.isReachable && testAvg < (timeout * 2) &&
                isHighOrMidBandwidthTier(data)) {
                // testAvg is a whole-tunnel round trip, so it does not measure
                // this peer's latency. The flag is set from the measured
                // direct-link RTT instead; the demotion paths that key on a slow
                // or unreachable test are left in place.
                if (_log.shouldInfo())
                    _log.info("Test round trip within tolerance for [" + _shortHash +
                              "] -> Low latency judged from the direct link");
                _matchFound = true;
                return true;
            }

            return false;
        }

        /**
         * <p>Checks whether the peer is high or mid bandwidth.
         *
         * @param data the peer's test data
         * @return true if the peer is high or mid bandwidth
         */
        private boolean isHighOrMidBandwidthTier(PeerData data) {
            return data.bandwidthTier.equals("O") || data.bandwidthTier.equals("P") ||
                   data.bandwidthTier.equals("X") || data.bandwidthTier.equals("N");
        }
        /**
         * <p>Whether a matching reply was found.
         *
         * @return true if the reply matched
         */
        public boolean matchFound() { return _matchFound; }
        /**
         * <p>String form of this selector for logging.
         */
        @Override
        public String toString() {
            return "Test peer [" + _shortHash + "] with nonce: " + _nonce;
        }
    }

    /**
     * <p>Called when the peer's response is found.
     */
    private class PeerReplyFoundJob extends JobImpl implements ReplyJob {
        /** <p>The peer that replied. */
        private final RouterInfo _peer;
        /** <p>When the test started. */
        private final long _testBegin;
        /** <p>The tunnel the reply arrived on. */
        private final TunnelInfo _replyTunnel;
        /** <p>The tunnel the test was sent on. */
        private final TunnelInfo _sendTunnel;

        /**
         * <p>Starts the clock when the tested peer's reply arrived.
         *
         * @param context the router context
         * @param peer the peer that replied
         * @param replyTunnel the tunnel the reply arrived on
         * @param sendTunnel the tunnel the test was sent on
         */
        public PeerReplyFoundJob(RouterContext context, RouterInfo peer, TunnelInfo replyTunnel, TunnelInfo sendTunnel) {
            super(context);
            _peer = peer;
            _replyTunnel = replyTunnel;
            _sendTunnel = sendTunnel;
            _testBegin = context.clock().now();
        }
        /**
         * <p>Name of this job.
         *
         * @return the name this job is listed under in the job queue and the logs,
         *         "Verify Peer Test"
         */
        public String getName() { return "Verify Peer Test"; }
        /**
         * <p>Process the matched reply and record the test result.
         */
        public void runJob() {
            long responseTime = getContext().clock().now() - _testBegin;
            String shortHash = _peer.getIdentity().getHash().toShortBase64();
            if (_log.shouldDebug()) {
                _log.debug("[" + shortHash + "] -> Test succeeded in " +
                           DataHelper.formatDuration(responseTime) + "\n* " + _sendTunnel + "\n* " + _replyTunnel);
            } else if (_log.shouldInfo()) {
                _log.info("[" + shortHash + "] -> Test succeeded in " + DataHelper.formatDuration(responseTime));
            }
            getContext().profileManager().dbLookupSuccessful(_peer.getIdentity().getHash(), responseTime);
            // we know the tunnels are working
            _sendTunnel.testSuccessful((int)responseTime);
            _replyTunnel.testSuccessful((int)responseTime);

            Hash h = _peer.getIdentity().getHash();
            if (h != null) {
                RouterInfo peerInfo = getContext().netDb().lookupRouterInfoLocally(h);
                if (peerInfo != null) {
                    String cap = peerInfo.getCapabilities();
                    boolean reachable = cap != null && cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0;
                    String bw = peerInfo.getBandwidthTier();
                    PeerProfile prof = getContext().profileOrganizer().getProfile(h);
                    if (prof != null && cap != null && reachable && (bw.equals("O") || bw.equals("P") || bw.equals("X"))) {
                        // No flag is written here. Advertised capability and
                        // bandwidth tier say nothing about how fast this peer
                        // answers, and the flag gates fast-tier admission.
                        // Low latency is set from the measured direct-link RTT,
                        // in ProfileOrganizer.noteFirstHopRtt.
                    }
                    if (prof != null && cap != null && (!reachable || bw.equals("L") || (bw.equals("M")))) {
                        try {
                            getContext().profileOrganizer().demoteIfHighLatency(h);
                            if (_log.shouldInfo())
                                _log.info("Demoting [" + _peer.toBase64().substring(0,6) + "] -> L or M tier or unreachable");
                        } catch (NumberFormatException nfe) { /* ignored */ }
                        return;
                    } else if (prof != null && cap == null) {
                        try {
                            getContext().profileOrganizer().demoteIfHighLatency(h);
                            if (_log.shouldInfo())
                                _log.info("Demoting [" + _peer.toBase64().substring(0,6) +
                                          "] -> No capabilities published in RouterInfo");
                        } catch (NumberFormatException nfe) { /* ignored */ }
                        return;
                    } else if (prof != null && cap != null &&
                               (cap.indexOf(Router.CAPABILITY_CONGESTION_MODERATE) >= 0 ||
                                cap.indexOf(Router.CAPABILITY_CONGESTION_SEVERE) >= 0)) {
                        try {
                            getContext().profileOrganizer().demoteIfCongested(h);
                            if (_log.shouldInfo())
                                _log.info("Demoting [" + _peer.toBase64().substring(0,6) +
                                          "] -> Congestion cap (D/E) detected");
                        } catch (NumberFormatException nfe) { /* ignored */ }
                        return;
                    }
                }
            }
        }

        /**
         * <p>Store the message for this job.
         */
        public void setMessage(I2NPMessage message) {
            // noop
        }

    }
    /**
     * <p>Called when the peer's response times out.
     */
    private class PeerReplyTimeoutJob extends JobImpl {
        /** <p>The peer whose test timed out. */
        private final RouterInfo _peer;
        /** <p>The tunnel the reply was expected on. */
        private final TunnelInfo _replyTunnel;
        /** <p>The tunnel the test was sent on. */
        private final TunnelInfo _sendTunnel;
        /** <p>The selector to remove from the job queue. */
        private final ReplySelector _selector;

        /**
         * <p>Schedules timeout handling when no reply arrived in time.
         *
         * @param context the router context
         * @param peer the peer whose test timed out
         * @param replyTunnel the tunnel the reply was expected on
         * @param sendTunnel the tunnel the test was sent on
         * @param sel the selector to remove from the job queue
         */
        public PeerReplyTimeoutJob(RouterContext context, RouterInfo peer, TunnelInfo replyTunnel, TunnelInfo sendTunnel, ReplySelector sel) {
            super(context);
            _peer = peer;
            _replyTunnel = replyTunnel;
            _sendTunnel = sendTunnel;
            _selector = sel;
        }
        /**
         * <p>Name of this job.
         *
         * @return the name this job is listed under in the job queue and the logs,
         *         "Timeout Peer Test"
         */
        public String getName() { return "Timeout Peer Test"; }
        /**
         * <p>Whether a test timeout should fail the peer.
         *
         * @return true, always
         */
        private boolean getShouldFailPeer() { return true; }
        /**
         * <p>Run the timeout handling job.
         */
        public void runJob() {
            if (_selector.matchFound())
                return;

            String shortHash = _peer.getIdentity().getHash().toShortBase64();
            if (getShouldFailPeer()) {getContext().profileManager().dbLookupFailed(_peer.getIdentity().getHash());} // NOSONAR S2589 always true

            if (_log.shouldDebug()) {
                _log.debug("Test failed (timeout reached) for [" + shortHash + "]" +
                           "\n* " + _sendTunnel + "\n* " + _replyTunnel);
            } else if (_log.shouldInfo()) {
                _log.info("Test failed (timeout reached) for [" + shortHash + "]");
            }

            // don't fail the tunnels, as the peer might just plain be down, or otherwise overloaded
            getContext().statManager().addRateData("peer.testTimeout", 1);

            PeerData data = new PeerData(getContext(), _peer.getIdentity().getHash());
            if (data.routerInfo != null && data.profile != null && data.capabilities != null &&
                (!data.isReachable || data.bandwidthTier.equals("L") || data.bandwidthTier.equals("M") || data.bandwidthTier.equals("N"))) {
                try {
                    getContext().profileOrganizer().demoteIfNotLowLatency(_peer.getIdentity().getHash());
                    if (_log.shouldInfo())
                        _log.info("Demoting [" +
                                  shortHash + "] -> Slow or unreachable");
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        }
    }
}
