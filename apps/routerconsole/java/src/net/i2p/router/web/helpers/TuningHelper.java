package net.i2p.router.web.helpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.Tuner;
import net.i2p.router.Tuner.ParamSnapshot;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.TuningFormHandler;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;

/**
 * <p>Helper for the transport tuning page (tuning.jsp).
 * Renders tunable param tables with inline SVG sparklines.
 *
 * @since 0.9.70+
 */
public class TuningHelper extends HelperBase {

    /**
     * <p>No CSRF nonce set yet, so the rendered form would carry an empty hidden field
     * until {@link #setNonce} is called.
     */
    public TuningHelper() {}

    /** <p>Width of a sparkline graph, in pixels. */
    private static final int SPARK_W = 140;
    /** <p>Height of a sparkline graph, in pixels. */
    private static final int SPARK_H = 36;
    /** <p>Nonce proving the tuner form came from this router. */
    private String _nonce;

    /**
     * <p>Records the CSRF nonce embedded in the rendered tuning form.
     * @param nonce the console CSRF nonce to embed in the hidden field of the
     *              rendered tuning form
     */
    public void setNonce(String nonce) { _nonce = nonce; }

    /**
     * <p>Param name to human label. Package-private so the conformance test can
     * verify the two maps stay in step; see {@code TuningHelperParamConformanceTest},
     * which lives in the test tree and so is not on the javadoc classpath.
     */
    static final Map<String, String> DISPLAY_NAMES = new HashMap<>();
    static {
        DISPLAY_NAMES.put("ACK_FREQUENCY", _x("Acknowledgement Frequency"));
        DISPLAY_NAMES.put("DATA_MESSAGE_TIMEOUT", _x("Data Message Timeout"));
        DISPLAY_NAMES.put("MAX_OB_ESTABLISH_TIME", _x("Outbound Establish Timeout"));
        DISPLAY_NAMES.put("MAX_IB_ESTABLISH_TIME", _x("Inbound Establish Timeout"));
        DISPLAY_NAMES.put("NTCP_ESTABLISH_TIMEOUT", _x("NTCP Establish Timeout"));
        DISPLAY_NAMES.put("REQUEUE_TIME", _x("Tunnel Requeue Delay"));
        DISPLAY_NAMES.put("REPLENISH_FREQUENCY", _x("Tunnel Replenish Frequency"));
        DISPLAY_NAMES.put("SELECTOR_LOOP_DELAY", _x("Tunnel Selector Loop Delay"));
        DISPLAY_NAMES.put("MAX_OB_MSGS_PER_PUMP", _x("Outbound Messages Per Pump"));
        DISPLAY_NAMES.put("MAX_IB_MSGS_PER_PUMP", _x("Inbound Messages Per Pump"));
        DISPLAY_NAMES.put("INITIAL_WINDOW_SIZE", _x("Initial Congestion Window"));
        DISPLAY_NAMES.put("INITIAL_RTO", _x("Initial RTO"));
        DISPLAY_NAMES.put("INITIAL_ACK_DELAY", _x("ACK Delay"));
        DISPLAY_NAMES.put("PASSIVE_FLUSH_DELAY", _x("Nagle Flush Delay"));
        DISPLAY_NAMES.put("i2p.streaming.maxSlowStartWindow", _x("Slow Start Window Cap"));
        DISPLAY_NAMES.put("i2p.streaming.maxInboundBuffer", _x("Max Inbound Buffer"));
        DISPLAY_NAMES.put("MAX_STREAMS", _x("Max Concurrent Streams"));
        DISPLAY_NAMES.put("i2p.streaming.maxSynResends", _x("Max SYN Sends"));
        DISPLAY_NAMES.put("i2p.streaming.maxRTO", _x("Max RTO"));
        DISPLAY_NAMES.put("i2p.streaming.maxResendDelay", _x("Max Resend Delay"));
        DISPLAY_NAMES.put("i2p.streaming.maxRetransmissions", _x("Max Retransmissions"));
        DISPLAY_NAMES.put("i2p.streaming.receiveWorkerThreads", _x("Receive Worker Threads"));
        DISPLAY_NAMES.put("i2p.streaming.maxQueueSize", _x("SYN Accept Queue"));
        DISPLAY_NAMES.put("i2p.streaming.acceptWorkerThreads", _x("Accept Worker Threads"));
        DISPLAY_NAMES.put("i2p.streaming.maxInboundSynRate", _x("Inbound SYN Rate Cap"));
        DISPLAY_NAMES.put("CLIENT_WRITER_QUEUE_SIZE", _x("Writer Queue Size"));
        DISPLAY_NAMES.put("CODEL_TARGET", _x("CoDel Target Delay"));
        DISPLAY_NAMES.put("CODEL_INTERVAL", _x("CoDel Interval"));
        DISPLAY_NAMES.put("WESTWOOD_DECAY_FACTOR", _x("Westwood Decay Factor"));
        DISPLAY_NAMES.put("RED_MIN_THRESHOLD", _x("RED Minimum Queue Threshold"));
        DISPLAY_NAMES.put("RED_MAX_THRESHOLD", _x("RED Maximum Queue Threshold"));
        DISPLAY_NAMES.put("RED_MAX_DROP_PROB", _x("RED Maximum Drop Probability"));
        DISPLAY_NAMES.put("crypto.x25519.precalcMin", _x("X25519 Precalculate Minimum"));
        DISPLAY_NAMES.put("crypto.edh.precalcMin", _x("EDH Precalculate Minimum"));
        DISPLAY_NAMES.put("crypto.mlkem.precalcMin", _x("ML-KEM Precalculate Minimum"));
        DISPLAY_NAMES.put("ntcp.sendFinisher.maxThreads", _x("NTCP Maximum Send Threads"));
        DISPLAY_NAMES.put("ntcp.sendFinisher.threads", _x("NTCP Send Finisher Threads"));
        DISPLAY_NAMES.put("ntcp.sendFinisher.queueCapacity", _x("NTCP Send Queue Capacity"));
        DISPLAY_NAMES.put("udp.packetHandler.maxThreads", _x("UDP Maximum Handler Threads"));
        DISPLAY_NAMES.put("rdns.corePoolSize", _x("rDNS Executor Threads"));
        DISPLAY_NAMES.put("router.peerOutboundQueueSize", _x("Peer Outbound Queue Size"));
        DISPLAY_NAMES.put("router.transitThrottleFactor", _x("Transit Throttle Factor"));
        DISPLAY_NAMES.put("router.throttleRejectExponent", _x("Throttle Reject Exponent"));
        DISPLAY_NAMES.put("router.maxParticipatingTunnels", _x("Maximum Participating Tunnels"));
        DISPLAY_NAMES.put("i2p.timer.threads", _x("Timer Threads"));
        DISPLAY_NAMES.put("router.buildHandlerMaxQueue", _x("Build Handler Maximum Queue"));
        DISPLAY_NAMES.put("i2p.tunnel.goodDeficitThrottle", _x("Rebuild Throttle Interval"));
        DISPLAY_NAMES.put("router.tunnel.perTunnelBweDivisor", _x("Per-Tunnel Bandwidth Divisor"));
        DISPLAY_NAMES.put("router.tunnelGrowthFactor", _x("Tunnel Growth Tolerance"));
        DISPLAY_NAMES.put("netdb.searchLimit", _x("Peers Per Search"));
        DISPLAY_NAMES.put("netdb.maxConcurrent", _x("Max Concurrent Searches"));
        DISPLAY_NAMES.put("netdb.singleSearchTime", _x("Search Timeout"));
        DISPLAY_NAMES.put("netdb.maxSearchTime", _x("Search Cap"));
        DISPLAY_NAMES.put("netdb.resendTimeout", _x("Republish Window"));
        DISPLAY_NAMES.put("netdb.leaseResendCount", _x("Republish Fanout"));
        DISPLAY_NAMES.put("router.exploreBredth", _x("Exploratory Breadth"));
        DISPLAY_NAMES.put("MAX_LS_LOOKUP_TIME", _x("LeaseSet Lookup Timeout"));
        DISPLAY_NAMES.put("MAX_RI_LOOKUP_TIME", _x("RouterInfo Lookup Timeout"));
        DISPLAY_NAMES.put("i2np.udp.maxConcurrentEstablish", _x("Max Concurrent Handshakes"));
        DISPLAY_NAMES.put("profileOrganizer.maxProfiles", _x("Maximum Peer Profiles"));
        DISPLAY_NAMES.put("profileOrganizer.minFastPeers", _x("Minimum Fast Peers"));
        DISPLAY_NAMES.put("profileOrganizer.maxFastPeers", _x("Maximum Fast Peers"));
        DISPLAY_NAMES.put("profileOrganizer.minHighCapacityPeers", _x("Minimum High Capacity Peers"));
        DISPLAY_NAMES.put("profileOrganizer.maxHighCapacityPeers", _x("Maximum High Capacity Peers"));
        DISPLAY_NAMES.put("profileOrganizer.lossyThreshold", _x("Lossy Peer Demotion Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.build.requestTimeout", _x("Tunnel Build Request Timeout"));
        DISPLAY_NAMES.put("i2p.tunnel.build.firstHopTimeout", _x("Tunnel Build First Hop Timeout"));
        DISPLAY_NAMES.put("tunnel.build.maxConcurrent", _x("Max Concurrent Tunnel Builds"));
        DISPLAY_NAMES.put("tunnel.build.urgentPerPass", _x("Urgent Builds Per Pass"));
        DISPLAY_NAMES.put("tunnel.build.perPassCap", _x("Builds Per Pass Cap"));
        DISPLAY_NAMES.put("i2p.tunnel.build.maxLookupLimit", _x("Max Concurrent RI Lookups"));
        DISPLAY_NAMES.put("i2p.tunnel.build.percentLookupLimit", _x("Next-Hop Lookup %"));
        DISPLAY_NAMES.put("tunnel.testJob.maxQueued", _x("Max Concurrent Test Jobs"));
        DISPLAY_NAMES.put("tunnel.testJob.minTestDelay", _x("Min Delay Between Tests"));
        DISPLAY_NAMES.put("tunnel.testJob.maxTestDelay", _x("Max Delay Between Tests"));
        DISPLAY_NAMES.put("i2p.tunnel.testJob.maxTestPeriod", _x("Tunnel Test Failure Window"));
        DISPLAY_NAMES.put("i2p.tunnel.testJob.minTestPeriod", _x("Tunnel Test Failure Window Floor"));
        DISPLAY_NAMES.put("tunnel.build.firstHopCooldown", _x("First-Hop Failure Cooldown"));
        DISPLAY_NAMES.put("tunnel.build.firstHopThreshold", _x("First-Hop Failure Threshold"));
        DISPLAY_NAMES.put("tunnel.build.inboundCongestion", _x("Inbound Congestion Threshold"));
        DISPLAY_NAMES.put("tunnel.build.staleThreshold", _x("Stale Build Pruning Threshold"));
        DISPLAY_NAMES.put("tunnel.build.concurrencyThrottle", _x("Concurrency Throttle Threshold"));
        DISPLAY_NAMES.put("tunnel.build.concurrencyRestore", _x("Concurrency Restore Threshold"));
        DISPLAY_NAMES.put("ntcp.reader.threads", _x("NTCP Reader Threads"));
        DISPLAY_NAMES.put("ntcp.writer.threads", _x("NTCP Writer Threads"));
        DISPLAY_NAMES.put("ntcp.failsafe.iterationFreq", _x("NTCP Pumper Failsafe Interval"));
        DISPLAY_NAMES.put("ntcp.pumper.maxIdleLps", _x("NTCP Pumper Max Idle Loop Rate"));
        DISPLAY_NAMES.put("udp.peer.concurrentMaxMessages", _x("Max Concurrent Peer Messages"));
        DISPLAY_NAMES.put("udp.peer.initConcurrentMsgs", _x("Initial UDP Concurrent Messages"));
        DISPLAY_NAMES.put("udp.peer.minConcurrentMsgs", _x("Min UDP Concurrent Messages"));
        DISPLAY_NAMES.put("udp.peer.initRTO", _x("Initial UDP RTO"));
        DISPLAY_NAMES.put("udp.peer.minRTO", _x("Min UDP RTO"));
        DISPLAY_NAMES.put("udp.peer.maxRTO", _x("Max UDP RTO"));
        DISPLAY_NAMES.put("udp.peer.maxSendWindow", _x("Max UDP Send Window"));
        DISPLAY_NAMES.put("udp.peer.postRTOWindowMTUs", _x("Post-RTO Window Restart"));
        DISPLAY_NAMES.put("ntcp.sendPool.capacity", _x("NTCP Send Pool Capacity"));
        DISPLAY_NAMES.put("i2cp.internalQueueSize", _x("Internal Queue Size"));
        DISPLAY_NAMES.put("udp.peer.sentMessagesCleanTime", _x("Sent Messages Clean Time"));
        DISPLAY_NAMES.put("udp.peer.outboundMsgExpiration", _x("Outbound Message Expiration"));
        DISPLAY_NAMES.put("udp.establish.maxQueuedOutbound", _x("Max Pending Handshakes"));
        DISPLAY_NAMES.put("ntcp.maxWriteBufs", _x("NTCP Max Write Buffers Per Connection"));
        DISPLAY_NAMES.put("i2p.streaming.minResendDelay", _x("Min Resend Delay"));
        DISPLAY_NAMES.put("i2p.streaming.congestionAvoidanceGrowthRateFactor", _x("Congestion Avoidance Growth Rate"));
        DISPLAY_NAMES.put("i2p.streaming.slowStartGrowthRateFactor", _x("Slow Start Growth Rate"));
        DISPLAY_NAMES.put("i2p.streaming.minPacingRate", _x("Min Pacing Rate"));
        DISPLAY_NAMES.put("i2p.streaming.maxRtt", _x("RTT Cap"));
        DISPLAY_NAMES.put("i2p.streaming.initialResendDelay", _x("Initial Resend Delay"));
        DISPLAY_NAMES.put("i2p.streaming.immediateAckDelay", _x("Dup ACK Delay"));
        DISPLAY_NAMES.put("i2p.streaming.ackDelayRttDivisor", _x("ACK Delay RTT Cap"));
        DISPLAY_NAMES.put("i2p.streaming.inactivityTimeout", _x("Inactivity Timeout"));
        DISPLAY_NAMES.put("i2p.streaming.maxWindowSize", _x("Max Window Size"));
        DISPLAY_NAMES.put("CONNECT_TIMEOUT_MULTIPLIER", _x("Connect Timeout Multiplier"));
        DISPLAY_NAMES.put("i2p.router.maxDispatchAge", _x("Max Message Queue Age"));
        DISPLAY_NAMES.put("i2p.router.handlerThreadPriority", _x("I/O Thread Priority"));
        DISPLAY_NAMES.put("tunnel.pumper.queueCapacity", _x("Pumper Queue Capacity"));
        DISPLAY_NAMES.put("tunnel.pumper.threads", _x("Pumper Threads"));
        DISPLAY_NAMES.put("i2ptunnel.serverHandler.threads", _x("Server Handler Threads"));
        DISPLAY_NAMES.put("i2ptunnel.serverHandler.queueCapacity", _x("Server Handler Queue Capacity"));
        DISPLAY_NAMES.put("i2ptunnel.server.threads", _x("Server Default Threads per Tunnel"));
        DISPLAY_NAMES.put("i2ptunnel.serverIO.threads", _x("I/O Transfer Threads"));
        DISPLAY_NAMES.put("i2ptunnel.serverIO.stallTimeoutMs", _x("I/O Stall Timeout"));
        DISPLAY_NAMES.put("router.buildHandlerThreads", _x("Build Handler Threads"));
        DISPLAY_NAMES.put("i2ptunnel.clientRunner.max", _x("Client Runner Max Threads"));
        DISPLAY_NAMES.put("i2ptunnel.maxConnections", _x("Client Default Max Connections"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.minLimit", _x("Participating Throttle Min"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.maxLimit", _x("Participating Throttle Max"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.percentLimit", _x("Participating Throttle Percent"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.minLimit", _x("Request Throttle Min"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.maxLimit", _x("Request Throttle Max"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.percentLimit", _x("Request Throttle Percent"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.burst1sThreshold", _x("Request Throttle Burst Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.highLoadLagMs", _x("High-Load Lag Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.highLoadCpuPct", _x("High-Load CPU Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.moderateLoadLagMs", _x("Moderate-Load Lag Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.moderateLoadCpuPct", _x("Moderate-Load CPU Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.sustainedModerateLoadMs", _x("Sustained Moderate-Load Window"));
        DISPLAY_NAMES.put("tunnel.peerSelection.activityWindowMultiplier", _x("Peer Activity Window Multiplier"));
        DISPLAY_NAMES.put("tunnel.pool.failureThreshold", _x("Pool Build Failure Threshold"));
        DISPLAY_NAMES.put("tunnel.pool.backoffMs", _x("Pool Build Backoff"));
        DISPLAY_NAMES.put("tunnel.pool.rotationReserve", _x("Pool Rotation Reserve"));
        DISPLAY_NAMES.put("i2p.tunnel.targetBuffer", _x("Pool Spare Tunnel Buffer"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.rejectThreshold", _x("Transit Reject Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.rejectSteepness", _x("Transit Reject Steepness"));
        DISPLAY_NAMES.put("i2p.tunnel.participatingThrottle.loadWeight", _x("Transit Load Weight"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.rejectThreshold", _x("Request Reject Threshold"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.rejectSteepness", _x("Request Reject Steepness"));
        DISPLAY_NAMES.put("i2p.tunnel.requestThrottle.loadWeight", _x("Request Load Weight"));
        DISPLAY_NAMES.put("i2p.streaming.rtoMultiplier", _x("RTO Backoff Multiplier"));
        DISPLAY_NAMES.put("i2p.tunnel.socketConnectTimeout", _x("Socket Connect Timeout"));
        DISPLAY_NAMES.put("i2p.tunnel.untestedMultiplier", _x("Untested Tunnel Cap Multiplier"));
        DISPLAY_NAMES.put("i2p.tunnel.ivFilterM", _x("Tunnel IV Filter Size"));
        DISPLAY_NAMES.put("router.defaultProcessingTimeThrottle", _x("Message Processing Throttle"));
    }

    /**
     * <p>Param name to console description, at most 70 characters since it renders
     * beside its control in the tuning page. Package-visible for the same
     * reason as {@link #DISPLAY_NAMES}.
     */
    static final Map<String, String> PARAM_DESCRIPTIONS = new HashMap<>();
    static {
        PARAM_DESCRIPTIONS.put("ACK_FREQUENCY", _x("Data packets between each ACK."));
        PARAM_DESCRIPTIONS.put("DATA_MESSAGE_TIMEOUT", _x("Time before a message is declared lost (ms)."));
        PARAM_DESCRIPTIONS.put("MAX_OB_ESTABLISH_TIME", _x("Outbound SSU handshake timeout (ms)."));
        PARAM_DESCRIPTIONS.put("MAX_IB_ESTABLISH_TIME", _x("Inbound SSU handshake timeout (ms)."));
        PARAM_DESCRIPTIONS.put("NTCP_ESTABLISH_TIMEOUT", _x("NTCP2 handshake timeout (ms)."));
        PARAM_DESCRIPTIONS.put("REQUEUE_TIME", _x("Pumper idle wait before re-checking work (ms)."));
        PARAM_DESCRIPTIONS.put("REPLENISH_FREQUENCY", _x("Bandwidth token refill interval (ms)."));
        PARAM_DESCRIPTIONS.put("SELECTOR_LOOP_DELAY", _x("NIO selector sleep between loops (ms)."));
        PARAM_DESCRIPTIONS.put("MAX_OB_MSGS_PER_PUMP", _x("Outbound messages batched per gateway pump."));
        PARAM_DESCRIPTIONS.put("MAX_IB_MSGS_PER_PUMP", _x("Inbound messages batched per gateway pump."));
        PARAM_DESCRIPTIONS.put("INITIAL_WINDOW_SIZE", _x("Starting congestion window (packets)."));
        PARAM_DESCRIPTIONS.put("INITIAL_RTO", _x("Starting retransmission timeout (ms)."));
        PARAM_DESCRIPTIONS.put("INITIAL_ACK_DELAY", _x("Ceiling on the ACK wait for piggybacking (ms)."));
        PARAM_DESCRIPTIONS.put("PASSIVE_FLUSH_DELAY", _x("Nagle flush delay (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxSlowStartWindow", _x("Max congestion window during slow start."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxInboundBuffer", _x("Per-connection inbound buffer cap (bytes)."));
        PARAM_DESCRIPTIONS.put("i2p.timer.threads", _x("Timer worker threads; higher reduces event delay."));
        PARAM_DESCRIPTIONS.put("MAX_STREAMS", _x("Dynamic cap on concurrent streams per destination."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxSynResends", _x("Total SYN attempts before giving up on a handshake."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxRTO", _x("Max retransmission timeout (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxResendDelay", _x("Max time between retransmissions (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxRetransmissions", _x("Packets retransmitted per pass; smaller eases a congested path."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.receiveWorkerThreads", _x("Inbound packet processing threads per streaming session."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxQueueSize", _x("Handshakes queued before accept; larger absorbs bursts."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.acceptWorkerThreads", _x("Threads draining the SYN accept queue; more accepts faster."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxInboundSynRate", _x("Per-destination SYNs per window; 0 disables the guard."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.inactivityTimeout", _x("Max idle time before dropping a stream (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxWindowSize", _x("Max unacknowledged packets per stream connection."));
        PARAM_DESCRIPTIONS.put("CLIENT_WRITER_QUEUE_SIZE", _x("I2CP write queue depth."));
        PARAM_DESCRIPTIONS.put("CODEL_TARGET", _x("CoDel drop target delay (ms)."));
        PARAM_DESCRIPTIONS.put("CODEL_INTERVAL", _x("CoDel measurement window (ms)."));
        PARAM_DESCRIPTIONS.put("WESTWOOD_DECAY_FACTOR", _x("Westwood EWMA smoothing factor."));
        PARAM_DESCRIPTIONS.put("RED_MIN_THRESHOLD", _x("Min RED queue size before probabilistic drops (bytes)."));
        PARAM_DESCRIPTIONS.put("RED_MAX_THRESHOLD", _x("Max RED queue size for full drops (bytes)."));
        PARAM_DESCRIPTIONS.put("RED_MAX_DROP_PROB", _x("Max RED drop probability when queue is full (ppm)."));
        PARAM_DESCRIPTIONS.put("crypto.x25519.precalcMin", _x("Precomputed X25519 key pool minimum."));
        PARAM_DESCRIPTIONS.put("crypto.edh.precalcMin", _x("Precomputed EDH key pool minimum."));
        PARAM_DESCRIPTIONS.put("crypto.mlkem.precalcMin", _x("Precomputed ML-KEM key pool minimum."));
        PARAM_DESCRIPTIONS.put("ntcp.sendFinisher.maxThreads", _x("Thread pool cap for NTCP send completion."));
        PARAM_DESCRIPTIONS.put("ntcp.sendFinisher.threads", _x("Active threads completing NTCP sends."));
        PARAM_DESCRIPTIONS.put("ntcp.sendFinisher.queueCapacity", _x("NTCP send finalizer queue size."));
        PARAM_DESCRIPTIONS.put("udp.packetHandler.maxThreads", _x("Thread pool cap for UDP packet dispatch."));
        PARAM_DESCRIPTIONS.put("rdns.corePoolSize", _x("Threads performing reverse DNS lookups."));
        PARAM_DESCRIPTIONS.put("router.peerOutboundQueueSize", _x("Per-peer outbound queue size."));
        PARAM_DESCRIPTIONS.put("router.transitThrottleFactor", _x("Transit rejection aggressiveness (50-100%)."));
        PARAM_DESCRIPTIONS.put("router.throttleRejectExponent", _x("Steepness of the transit rejection curve."));
        PARAM_DESCRIPTIONS.put("router.maxParticipatingTunnels", _x("Transit tunnel capacity."));
        PARAM_DESCRIPTIONS.put("router.buildHandlerMaxQueue", _x("Max queued build requests."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.goodDeficitThrottle", _x("Delay between rebuild rounds when pools are healthy (ms)."));
        PARAM_DESCRIPTIONS.put("router.tunnel.perTunnelBweDivisor", _x("Divides bandwidth among transit tunnels."));
        PARAM_DESCRIPTIONS.put("router.tunnelGrowthFactor", _x("How aggressively new tunnels are accepted before throttling."));
        PARAM_DESCRIPTIONS.put("netdb.searchLimit", _x("Peers queried per iterative search."));
        PARAM_DESCRIPTIONS.put("netdb.maxConcurrent", _x("Max simultaneous NetDB lookups."));
        PARAM_DESCRIPTIONS.put("netdb.singleSearchTime", _x("Per-peer lookup timeout (ms)."));
        PARAM_DESCRIPTIONS.put("netdb.maxSearchTime", _x("Hard deadline for each iterative search (ms)."));
        PARAM_DESCRIPTIONS.put("netdb.resendTimeout", _x("Lifetime of lease republish store messages (ms)."));
        PARAM_DESCRIPTIONS.put("netdb.leaseResendCount", _x("Max peers that receive a republished lease after a search."));
        PARAM_DESCRIPTIONS.put("router.exploreBredth", _x("Concurrent exploratory searches per cycle."));
        PARAM_DESCRIPTIONS.put("MAX_LS_LOOKUP_TIME", _x("Adaptive deadline cap for LeaseSet lookups (ms)."));
        PARAM_DESCRIPTIONS.put("MAX_RI_LOOKUP_TIME", _x("Adaptive deadline cap for RouterInfo lookups (ms)."));
        PARAM_DESCRIPTIONS.put("i2np.udp.maxConcurrentEstablish", _x("Max simultaneous SSU handshakes."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.maxProfiles", _x("Memory cap for peer profiles."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.minFastPeers", _x("Min fast peers in routing table."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.maxFastPeers", _x("Max fast peers in routing table."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.minHighCapacityPeers", _x("Min high-capacity peers in routing table."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.maxHighCapacityPeers", _x("Max high-capacity peers in routing table."));
        PARAM_DESCRIPTIONS.put("profileOrganizer.lossyThreshold", _x("Loss ratio that demotes a peer from the fast tiers (%)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.build.requestTimeout", _x("Build reply timeout (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.build.firstHopTimeout", _x("First-hop build forward timeout (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.build.maxConcurrent", _x("Max concurrent tunnel builds."));
        PARAM_DESCRIPTIONS.put("tunnel.build.urgentPerPass", _x("Urgent builds one pass may start; higher recovers pools sooner."));
        PARAM_DESCRIPTIONS.put("tunnel.build.perPassCap", _x("Most builds one pass may start; higher drains demand sooner."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.build.maxLookupLimit", _x("Max concurrent RI lookups during builds."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.build.percentLookupLimit", _x("Concurrent next-hop lookup limit as % of transit tunnels."));
        PARAM_DESCRIPTIONS.put("tunnel.testJob.maxQueued", _x("Max concurrent tunnel test jobs."));
        PARAM_DESCRIPTIONS.put("tunnel.testJob.minTestDelay", _x("Min interval between tunnel tests (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.testJob.maxTestDelay", _x("Max interval between tunnel tests (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.testJob.maxTestPeriod", _x("Max time a tunnel test may take before failure (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.testJob.minTestPeriod", _x("Floor for the tunnel test failure window (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.build.firstHopCooldown", _x("How long a peer is skipped after first-hop failures (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.build.firstHopThreshold", _x("Failures before a peer is skipped during cooldown."));
        PARAM_DESCRIPTIONS.put("tunnel.build.inboundCongestion", _x("Inbound tunnel count below which builds are throttled."));
        PARAM_DESCRIPTIONS.put("tunnel.build.staleThreshold", _x("Queue-wait fraction of timeout budget before pruning a build (%)."));
        PARAM_DESCRIPTIONS.put("tunnel.build.concurrencyThrottle", _x("Timeout rate that triggers concurrent build reduction (%)."));
        PARAM_DESCRIPTIONS.put("tunnel.build.concurrencyRestore", _x("Timeout rate that lets build slots climb back (%); lower is stricter."));
        PARAM_DESCRIPTIONS.put("ntcp.reader.threads", _x("Threads decrypting inbound NTCP data."));
        PARAM_DESCRIPTIONS.put("ntcp.writer.threads", _x("Threads that encrypt outbound NTCP messages."));
        PARAM_DESCRIPTIONS.put("ntcp.failsafe.iterationFreq", _x("Failsafe scan interval for stuck NTCP pumps (ms)."));
        PARAM_DESCRIPTIONS.put("ntcp.pumper.maxIdleLps", _x("Cap on idle NTCP pump iterations per second (loops/s)."));
        PARAM_DESCRIPTIONS.put("udp.peer.concurrentMaxMessages", _x("In-flight message limit per UDP peer."));
        PARAM_DESCRIPTIONS.put("udp.peer.initConcurrentMsgs", _x("Initial concurrent messages per peer."));
        PARAM_DESCRIPTIONS.put("udp.peer.minConcurrentMsgs", _x("Min concurrent messages per peer."));
        PARAM_DESCRIPTIONS.put("udp.peer.initRTO", _x("Initial retransmission timeout (ms)."));
        PARAM_DESCRIPTIONS.put("udp.peer.minRTO", _x("Min retransmission timeout (ms)."));
        PARAM_DESCRIPTIONS.put("udp.peer.maxRTO", _x("Max retransmission timeout (ms)."));
        PARAM_DESCRIPTIONS.put("udp.peer.maxSendWindow", _x("Max unacknowledged messages per peer."));
        PARAM_DESCRIPTIONS.put("udp.peer.postRTOWindowMTUs", _x("Window restart size (MTUs) after RTO collapse."));
        PARAM_DESCRIPTIONS.put("ntcp.sendPool.capacity", _x("Priority-aware buffer where client messages jump transit."));
        PARAM_DESCRIPTIONS.put("i2cp.internalQueueSize", _x("I2CP session buffer size."));
        PARAM_DESCRIPTIONS.put("udp.peer.sentMessagesCleanTime", _x("Interval between sweeps of ACKed sent-messages."));
        PARAM_DESCRIPTIONS.put("udp.peer.outboundMsgExpiration", _x("Max age for undelivered outbound messages."));
        PARAM_DESCRIPTIONS.put("udp.establish.maxQueuedOutbound", _x("Pending outbound handshake queue."));
        PARAM_DESCRIPTIONS.put("ntcp.maxWriteBufs", _x("Write buffer per NTCP connection."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.minResendDelay", _x("Min time between retransmissions (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.congestionAvoidanceGrowthRateFactor", _x("Window growth per RTT after slow start; higher recovers faster."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.slowStartGrowthRateFactor", _x("Window growth per ACK during slow start; higher ramps faster."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.minPacingRate", _x("Minimum send rate before pacing kicks in (KB/s)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.maxRtt", _x("Upper bound on RTT estimate (ms)."));
        PARAM_DESCRIPTIONS.put("CONNECT_TIMEOUT_MULTIPLIER", _x("Scales each client's connect timeout by network RTT (30-200%)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.initialResendDelay", _x("Delay before first retransmit (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.immediateAckDelay", _x("Delay for dup or OOO packet ACKs (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.ackDelayRttDivisor",
                               _x("ACK wait capped at RTT divided by this; higher ACKs sooner."));
        PARAM_DESCRIPTIONS.put("i2p.router.maxDispatchAge", _x("Max message age in queue before drop (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.router.handlerThreadPriority", _x("Dynamic priority for I/O handler threads."));
        PARAM_DESCRIPTIONS.put("tunnel.pumper.queueCapacity", _x("Gateway pumper queue size."));
        PARAM_DESCRIPTIONS.put("tunnel.pumper.threads", _x("Gateway pumper thread count."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.serverHandler.threads", _x("Handler threads for incoming I2PTunnel connections."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.serverHandler.queueCapacity", _x("Inbound connections that may wait for a free server handler thread."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.server.threads", _x("Default cap on server handler threads for each server tunnel."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.serverIO.threads", _x("Dedicated pool for Server→Client transfers, unblocks handlers."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.serverIO.stallTimeoutMs", _x("Stall timeout for Server→Client data transfers (ms)."));
        PARAM_DESCRIPTIONS.put("router.buildHandlerThreads", _x("Thread pool for inbound build request processing."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.clientRunner.max", _x("Ceiling for client proxy thread pool."));
        PARAM_DESCRIPTIONS.put("i2ptunnel.maxConnections", _x("Default client connection cap."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.minLimit", _x("Min transit tunnels any peer can hold."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.maxLimit", _x("Max transit tunnels a single peer can hold."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.percentLimit", _x("Max share of transit tunnels for a single peer."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.minLimit", _x("Min inbound requests accepted from any peer."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.maxLimit", _x("Max inbound requests accepted from any peer."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.percentLimit", _x("Max share of tunnel requests from a single peer."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.burst1sThreshold", _x("Burst threshold: requests per second before a ban."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.highLoadLagMs", _x("Job queue lag triggering high-load request gating (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.highLoadCpuPct", _x("System load percent triggering high-load request gating."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.moderateLoadLagMs", _x("Job queue lag triggering moderate-load peer disconnect (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.moderateLoadCpuPct", _x("System load percent triggering moderate-load disconnect."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.sustainedModerateLoadMs", _x("Duration of moderate load before declining requests (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.peerSelection.activityWindowMultiplier", _x("Widens the peer recency window when fast peers run short."));
        PARAM_DESCRIPTIONS.put("tunnel.pool.failureThreshold", _x("Consecutive failures before pool backoff."));
        PARAM_DESCRIPTIONS.put("tunnel.pool.backoffMs", _x("Cooldown duration after pool failure threshold (ms)."));
        PARAM_DESCRIPTIONS.put("tunnel.pool.rotationReserve", _x("Spare tunnels per pool to rotate a stalled send onto."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.targetBuffer", _x("Target spare tunnel count per pool."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.untestedMultiplier", _x("Widens untested tunnel cap when testing stalls."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.rejectThreshold", _x("Load threshold where probabilistic transit rejection starts (%)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.rejectSteepness", _x("Steepness of the transit rejection probability curve."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.participatingThrottle.loadWeight", _x("Load score multiplier for transit rejection (% of computed load)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.rejectThreshold", _x("Load threshold where probabilistic request throttling starts (%)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.rejectSteepness", _x("Steepness of the request throttling probability curve."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.requestThrottle.loadWeight", _x("Load score multiplier for request throttling (% of computed load)."));
        PARAM_DESCRIPTIONS.put("i2p.streaming.rtoMultiplier", _x("RTO growth multiplier per retransmission timeout (%, 100 = flat)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.socketConnectTimeout", _x("TCP socket connect timeout for tunnel server handler threads (ms)."));
        PARAM_DESCRIPTIONS.put("i2p.tunnel.ivFilterM", _x("IV dedup filter size; too small drops valid tunnel data."));
        PARAM_DESCRIPTIONS.put("router.defaultProcessingTimeThrottle", _x("Max average message delay before rejecting transit (ms)."));
    }

    /** <p>Subsystems in the order the tuner page displays them, alphabetical. */
    private static final String[] SUBSYSTEM_ORDER = {
        Tuner.SUB_CONGESTION,
        Tuner.SUB_CRYPTO,
        Tuner.SUB_I2CP,
        Tuner.SUB_NETDB,
        Tuner.SUB_PEER,
        Tuner.SUB_ROUTER,
        Tuner.SUB_STREAMING,
        Tuner.SUB_TRANSIT,
        Tuner.SUB_TUNNEL,
        Tuner.SUB_TRANSPORT
    };

    /** <p>Single-word section heading for each subsystem. */
    private static final Map<String, String> SECTION_LABELS = new LinkedHashMap<>();
    static {
        SECTION_LABELS.put(Tuner.SUB_TRANSPORT, _x("Transport"));
        SECTION_LABELS.put(Tuner.SUB_TRANSIT, _x("Transit"));
        SECTION_LABELS.put(Tuner.SUB_TUNNEL, _x("Tunnel"));
        SECTION_LABELS.put(Tuner.SUB_STREAMING, _x("Streaming"));
        SECTION_LABELS.put(Tuner.SUB_I2CP, _x("I2CP"));
        SECTION_LABELS.put(Tuner.SUB_CONGESTION, _x("Congestion"));
        SECTION_LABELS.put(Tuner.SUB_CRYPTO, _x("Crypto"));
        SECTION_LABELS.put(Tuner.SUB_ROUTER, _x("Router"));
        SECTION_LABELS.put(Tuner.SUB_NETDB, _x("NetDB"));
        SECTION_LABELS.put(Tuner.SUB_PEER, _x("Peers"));
    }

    /**
     * <p>Main content: editable tables of tunable params with sparklines.
     * @return the tuning tables as HTML, or a notice if auto-tuning is unavailable
     */
    public String getTuning() {
        Tuner tuner = getTuner();
        if (tuner == null)
            return "<div class=infowarn id=tuning>" + _t("Auto-Tuning is not available") + "</div>";

        List<ParamSnapshot> snaps = tuner.getSnapshots();
        double healthScore = tuner.getHealthScore();

        // group by subsystem for ordering
        Map<String, List<ParamSnapshot>> groups = new LinkedHashMap<>();
        for (String sub : SUBSYSTEM_ORDER)
            groups.put(sub, new ArrayList<>());
        for (ParamSnapshot s : snaps) {
            List<ParamSnapshot> list = groups.get(s.subsystem);
            if (list == null) {
                list = new ArrayList<>();
                groups.put(s.subsystem, list);
            }
            list.add(s);
        }
        // Pre-compute display names for sorting
        Map<String, String> dn = new HashMap<>();
        for (ParamSnapshot s : snaps) {
            String display = DISPLAY_NAMES.get(s.name);
            dn.put(s.name, display != null ? display : s.name);
        }
        // Sort each group by display name
        for (List<ParamSnapshot> list : groups.values()) {
            Collections.sort(list, new Comparator<ParamSnapshot>() {
                // Order params by display name within a subsystem group.
                @Override
                public int compare(ParamSnapshot a, ParamSnapshot b) {
                    return dn.get(a.name).compareToIgnoreCase(dn.get(b.name));
                }
            });
        }

        StringBuilder buf = new StringBuilder(8192);
        buf.append("<div class=main id=tuning>");

        // System health + purpose paragraph
        buf.append("<p class=infohelp>")
           .append(_t("Auto-Tuning continuously monitors router performance and adjusts parameters to optimize throughput, reduce latency, and maintain stability."))
           .append(' ').append(_t("Uncheck the Auto box on any row to pin that parameter and prevent further adjustments.")).append(" <span id=health>");
        if (!Double.isNaN(healthScore)) {
            String healthLabel;
            if (healthScore >= 0.8) {
                healthLabel = _t("Healthy");
            } else if (healthScore >= 0.5) {
                healthLabel = _t("Fair");
            } else {
                healthLabel = _t("Degraded");
            }
            int pct = (int)(healthScore * 100);
            buf.append(_t("Current system health:")).append(" <b>")
               .append(healthLabel).append(" (").append(pct).append("%)</b>.");
        } else {
            buf.append(_t("System health assessment is not yet available."));
        }
        buf.append("</span></p>");

        // Defer health rings for 5 min after restart so all have consistent data
        boolean deferRings = _context.router().getUptime() < 5 * 60 * 1000;

        // Subsystem ring chart dashboard
        buf.append(renderSubsystemRings(tuner, deferRings));

        buf.append("<form id=tuningform method=POST target=processForm>")
           .append("<input type=hidden name=nonce value=\"").append(_nonce != null ? _nonce : "").append("\">")
           .append("<div class=tablewrap><table id=tuningtable><thead>")
           .append("<tr>")
           .append("<th class=parameter>").append(_t("Parameter")).append("</th>")
           .append("<th class=value>").append(_t("Current")).append("</th>")
           .append("<th class=default>").append(_t("Default")).append("</th>")
           .append("<th class=min>").append(_t("Min")).append("</th>")
           .append("<th class=max>").append(_t("Max")).append("</th>")
           .append("<th class=step>").append(_t("Step")).append("</th>")
           .append("<th class=history>").append(_t("History")).append("</th>")
           .append("<th class=auto>").append(_t("Auto")).append("</th>")
           .append("</tr></thead>");

        for (Map.Entry<String, List<ParamSnapshot>> entry : groups.entrySet()) {
            List<ParamSnapshot> params = entry.getValue();
            if (params.isEmpty()) continue;

            String sectionLabel = SECTION_LABELS.get(entry.getKey());
            if (sectionLabel != null)
                buf.append("<thead class=section><tr><td>").append(_t(sectionLabel)).append("</td><td colspan=7></td></tr></thead>");

            buf.append("<tbody>");

            for (ParamSnapshot s : params) {
                String prefix = TuningFormHandler.getFormPrefix(s.name);
                // The delta and the chart are measured against the default the
                // band can hold, not the shipped one - see reachableDefault().
                int bandDefault = reachableDefault(s.defaultValue, s.min, s.max);
                String sparkSvg = renderSparkline(s.valueHistory, bandDefault);

                buf.append("<tr");
                if (prefix != null)
                    buf.append(" data-prefix=\"").append(prefix).append("\"");
                buf.append(" data-current=\"").append(s.currentValue).append("\">")
                   .append("<td class=parameter title=\"").append(esc(s.name)).append("\">").append(esc(getDisplayName(s.name)));
                String desc = PARAM_DESCRIPTIONS.get(s.name);
                if (desc != null) {
                    buf.append("<br><span class=paramdesc>").append(esc(_t(desc))).append("</span>");
                }
                buf.append("</td>");

                // col2: value (with parenthesized delta when different from default)
                buf.append("<td class=value>").append(s.currentValue);
                if (s.currentValue != bandDefault) {
                    buf.append("<br><span class=delta>").append(s.currentValue - bandDefault >= 0 ? "+" : "")
                       .append(s.currentValue - bandDefault).append("</span>");
                }
                buf.append("</td>");

                if (prefix != null) {
                    // col3: editable default value
                    buf.append("<td class=default><input type=number size=6 name=\"").append(prefix).append("Default\" value=\"").append(s.defaultValue).append("\"></td>");

                    buf.append("<td class=min><input type=number size=6 name=\"").append(prefix).append("Min\" value=\"").append(s.min).append("\"></td>")
                       .append("<td class=max><input type=number size=6 name=\"").append(prefix).append("Max\" value=\"").append(s.max).append("\"></td>")
                       .append("<td class=step><input type=number size=4 name=\"").append(prefix).append("Step\" value=\"").append(s.step).append("\"></td>")
                       .append("<td class=history>").append(sparkSvg).append("</td>")
                       .append("<td class=auto>")
                       // hidden field sends current value when checkbox unchecked
                       .append("<input type=hidden name=\"").append(prefix).append("Override\" value=\"").append(s.currentValue).append("\">")
                       // checkbox sends -1 when checked (auto-tuning on)
                       .append("<input type=checkbox class=\"optbox slider tuning-toggle\" name=\"").append(prefix).append("Override\" value=\"-1\"")
                       .append(s.autoTuning ? " checked" : "").append("></td>");
                } else {
                    // autotuner-only param: no user overrides, display read-only
                    buf.append("<td class=default>").append(s.defaultValue).append("</td>")
                       .append("<td class=min>").append(s.min).append("</td>")
                       .append("<td class=max>").append(s.max).append("</td>")
                       .append("<td class=step>").append(s.step).append("</td>")
                       .append("<td class=history>").append(sparkSvg).append("</td>")
                       .append("<td class=auto></td>");
                }
                buf.append("</tr>");
            }

            buf.append("</tbody>");
        }

        buf.append("<tr><td class=optionsave colspan=8><input type=submit name=action class=accept style=float:left value=\"")
           .append(_t("Restore Defaults"))
           .append("\"> <input type=submit name=action class=accept value=\"")
           .append(_t("Save"))
           .append("\"></td></tr></table></form></div>");
        return buf.toString();
    }

    /**
     * <p>Return a human-readable display name for a raw param name,
     * falling back to the raw name if unmapped.
     * @param name the raw Tuner parameter name to look up
     * @return the display name
     */
    private String getDisplayName(String name) {
        String display = DISPLAY_NAMES.get(name);
        if (display == null) return name;
        return _t(display);
    }

    /**
     * <p>The untuned value this parameter can actually hold.
     * <p>A range ceiling is sometimes derived from another parameter - the
     * resend-delay cap bounds the retransmit backoff ceiling - so a shipped
     * default can end up above the ceiling the derived band allows. Measuring
     * the tuned value against that default reports a change of seconds the Tuner
     * never made, and it flattens the history chart, whose scale comes from the
     * deviation from the same number.
     *
     * @param defaultValue the shipped default
     * @param min the range floor
     * @param max the range ceiling
     * @return the default, moved into the range
     * @since 0.9.72+
     */
    static int reachableDefault(int defaultValue, int min, int max) {
        return Math.max(min, Math.min(max, defaultValue));
    }

    /**
     * <p>Render an inline SVG sparkline.
     * Diverging bar chart: center line = default value, bars in the single
     * tuner graph colour, above the line when tuned up and below when tuned
     * down. Newest sample on the left.
     *
     * @param values the sampled tuner values, newest sample drawn on the left
     * @param defaultValue the untuned value, drawn as the chart's center line
     * @return the inline SVG markup, or a "Collecting..." span if fewer than two samples
     */
    private static String renderSparkline(int[] values, int defaultValue) {
        int n = values.length;
        if (n < 2) return "<span class=\"spark init\">Collecting...</span>";

        int pad = 4;
        int pw = SPARK_W - pad * 2;
        int ph = SPARK_H - pad * 2;
        int midY = pad + ph / 2;

        StringBuilder sb = new StringBuilder(512);
        sb.append("<svg class=\"spark\" viewBox=\"0 0 ").append(SPARK_W).append(" ").append(SPARK_H).append("\">");

        // center line = default value
        sb.append("<line x1=\"").append(pad).append("\" y1=\"").append(midY)
          .append("\" x2=\"").append(pad + pw).append("\" y2=\"").append(midY)
          .append("\" stroke=\"#888\" stroke-width=\"0.5\" opacity=\"0.5\"/>");

        // compute scale: max deviation from default in either direction
        int maxDev = 1;
        for (int i = 0; i < n; i++) {
            int dev = Math.abs(values[i] - defaultValue);
            if (dev > maxDev) maxDev = dev;
        }

        int halfH = ph / 2;

        // diverging bars: above center when tuned up, below when tuned down
        // newest on left, oldest on right
        int barW = Math.max(1, pw / n);
        for (int i = 0; i < n; i++) {
            int bx = pad + ((n - 1 - i) * pw) / n;
            int dev = values[i] - defaultValue;
            int bh = (int)((double) Math.abs(dev) / maxDev * halfH);
            if (bh < 1 && dev != 0) bh = 1;
            String color = "var(--tunerGraph)";
            int barY = (dev >= 0) ? midY - bh : midY;
            sb.append("<rect x=\"").append(bx).append("\" y=\"").append(barY)
              .append("\" width=\"").append(barW).append("\" height=\"").append(Math.max(1, bh))
              .append("\" fill=\"").append(color).append("\"/>");
        }

        sb.append("</svg>");
        return sb.toString();
    }

    /**
     * <p>Escapes a value for display in HTML.
     *
     * @param s the text to escape
     * @return the text to show
     */
    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * <p>Maps each Tuner subsystem metric identifier (as reported by
     * {@link Tuner.SubsystemScore#details}) to the stat that backs it and a
     * value format, so ring tooltips can show live values. Metrics with no
     * backing stat are absent and omitted from the tooltip - a bare
     * identifier without a value tells the reader nothing.
     * <p>
     * Format is one of: "ms" (duration average), "pct" (0-100 average),
     * "pct1000" (per-mille average), "count" (events in the last minute),
     * "num" (plain average).
     *
     * @since 0.9.71
     */
    private static final Map<String, String[]> METRIC_STATS = new HashMap<>();
    static {
        // Router
        METRIC_STATS.put("jobQueue.jobLag", new String[] {"jobQueue.jobLag", "ms"});
        METRIC_STATS.put("readyJobs", new String[] {"jobQueue.readyJobs", "num"});
        METRIC_STATS.put("droppedJobs", new String[] {"jobQueue.droppedJobs", "count"});
        // Tunnel
        METRIC_STATS.put("tunnel.buildSuccessRate", new String[] {"tunnel.buildSuccessRate", "pct"});
        METRIC_STATS.put("buildHandler.queueSize", new String[] {"tunnel.buildHandler.queueSize", "num"});
        METRIC_STATS.put("buildBanHit", new String[] {"tunnel.buildBanHit", "count"});
        // Transit
        METRIC_STATS.put("bwLimiter.queue", new String[] {"bwLimiter.participatingBandwidthQueue", "num"});
        // Transport
        METRIC_STATS.put("transport.sendProcessingTime", new String[] {"transport.sendProcessingTime", "ms"});
        METRIC_STATS.put("sendMessageFailureLifetime", new String[] {"transport.sendMessageFailureLifetime", "ms"});
        METRIC_STATS.put("sendMessageSize", new String[] {"transport.sendMessageSize", "num"});
        METRIC_STATS.put("ntcp.sendPool.utilization", new String[] {"ntcp.sendPool.utilization", "num"});
        METRIC_STATS.put("udp.avgRTO", new String[] {"udp.avgRTO", "ms"});
        // NetDB
        METRIC_STATS.put("router.knownPeers", new String[] {"router.knownPeers", "num"});
        METRIC_STATS.put("netDb.lookupsDropped", new String[] {"netDb.lookupsDropped", "count"});
        METRIC_STATS.put("netDb.floodThrottled", new String[] {"netDb.floodThrottled", "count"});
        METRIC_STATS.put("netDb.ackTime", new String[] {"netDb.ackTime", "ms"});
        // Streaming
        METRIC_STATS.put("RTT", new String[] {"stream.rtt", "ms"});
        METRIC_STATS.put("rtx ratio", new String[] {"stream.rtxRatio", "pct1000"});
        METRIC_STATS.put("reset rate", new String[] {"stream.resetReceived", "count"});
        // I2CP
        METRIC_STATS.put("serverHandler.queueDepth", new String[] {"i2ptunnel.serverHandler.queueDepth", "num"});
        // The handler-thread rule decides on the queue summed across every server
        // tunnel pool, not on the per-tunnel sample above, so the tooltip that
        // explains a thread change has to carry the sum as well.
        METRIC_STATS.put("serverHandler.queueDepthTotal", new String[] {"i2ptunnel.serverHandler.queueDepthTotal", "num"});
        METRIC_STATS.put("serverHandler.activeTotal", new String[] {"i2ptunnel.serverHandler.activeTotal", "num"});
        METRIC_STATS.put("client.sendDropped", new String[] {"client.sendDropped", "count"});
        // Peers
        METRIC_STATS.put("peer.fastPeerCount", new String[] {"peer.fastPeerCount", "num"});
        METRIC_STATS.put("peer.highCapPeerCount", new String[] {"peer.highCapPeerCount", "num"});
        METRIC_STATS.put("router.unreachablePeers", new String[] {"router.unreachablePeers", "num"});
        METRIC_STATS.put("router.activePeers", new String[] {"router.activePeers", "num"});
        // Congestion
        METRIC_STATS.put("udp.congestionOccurred", new String[] {"udp.congestionOccurred", "count"});
        METRIC_STATS.put("udp.retransmitEvents", new String[] {"udp.retransmitEvents", "count"});
        METRIC_STATS.put("udp.sendExpired", new String[] {"udp.sendExpired", "count"});
        METRIC_STATS.put("inNetPool.dropped", new String[] {"inNetPool.dropped", "count"});
    }

    /**
     * <p>Format one metric value for a ring tooltip.
     *
     * @param format one of "ms", "pct", "pct1000", "count", "num"
     * @param avg the 1-minute average event value
     * @param count1m events in the last minute (current partial window preferred)
     * @return the formatted value, or null when the metric has no data to show
     * @since 0.9.71
     */
    static String formatMetricValue(String format, double avg, long count1m) {
        switch (format) {
            case "ms":
                if (avg <= 0 || Double.isNaN(avg)) return null;
                return avg >= 1000 ? String.format("%.1fs", avg / 1000) : (long) avg + "ms";
            case "pct":
                return (avg > 0 ? (int) avg : 0) + "%";
            case "pct1000":
                return (avg > 0 ? String.format("%.1f", avg / 10) : "0") + "%";
            case "count":
                return (count1m > 0 ? count1m : 0) + "/min";
            default: // "num"
                return String.valueOf(avg > 0 ? (long) avg : 0);
        }
    }

    /**
     * <p>Resolve a subsystem's metric identifiers to tooltip lines carrying each
     * stat's live value, e.g. "{@code jobQueue.jobLag}: 12ms". Metrics with no mapping
     * or no stat are skipped. Returns null when nothing resolves, so the ring
     * simply gets no tooltip instead of an identifier list.
     *
     * @param metrics the metric identifiers from the subsystem score, may be null
     * @return tooltip lines, or null if none resolve
     * @since 0.9.71
     */
    private String[] metricDetails(String[] metrics) {
        if (metrics == null || metrics.length == 0) return null;
        List<String> lines = new ArrayList<>(metrics.length);
        for (String m : metrics) {
            String[] info = METRIC_STATS.get(m);
            if (info == null) continue;
            RateStat rs = _context.statManager().getRate(info[0]);
            if (rs == null) continue;
            Rate r = rs.getRate(RateConstants.ONE_MINUTE);
            if (r == null) continue;
            long count = r.getCurrentEventCount() > 0 ? r.getCurrentEventCount() : r.getLastEventCount();
            String val = formatMetricValue(info[1], r.getAverageValue(), count);
            if (val != null)
                lines.add(info[0] + ": " + val);
        }
        return lines.isEmpty() ? null : lines.toArray(new String[0]);
    }

    /**
     * <p>Render the subsystem ring chart dashboard.
     * Returns an HTML div with a grid of SVG ring charts, one per subsystem.
     * NaN-scored subsystems show a gray "collecting..." ring.
     *
     * @param tuner the Tuner whose subsystem scores are rendered
     * @param defer true to force every score to NaN, showing gray collecting rings
     * @return the HTML div with the ring grid, empty if there are no subsystem scores
     * @since 0.9.70+
     */
    private String renderSubsystemRings(Tuner tuner, boolean defer) {
        List<Tuner.SubsystemScore> scores = tuner.getSubsystemScores();
        if (scores.isEmpty()) return "";
        if (defer) {
            for (Tuner.SubsystemScore ss : scores)
                ss.score = Double.NaN;
        }

        StringBuilder buf = new StringBuilder(2048);
        buf.append("<div id=tuningstats>");

        for (Tuner.SubsystemScore ss : scores) {
            String[] details = metricDetails(ss.details);
            if (Double.isNaN(ss.score)) {
                buf.append(RingRenderer.renderRingCell(-1, ss.label, "\u2014", details));
            } else {
                int pct = (int) (ss.score * 100);
                String pctStr = pct + "%";
                buf.append(RingRenderer.renderRingCell(ss.score, ss.label, pctStr, details));
            }
        }

        buf.append("</div>");
        return buf.toString();
    }

    /**
     * <p>Get the SSU transport tuner instance.
     *
     * @return the UDPTransport's Tuner, or null
     */
    private Tuner getTuner() {
        if (_context == null) return null;
        CommSystemFacade cs = _context.commSystem();
        if (cs == null) return null;
        SortedMap<String, Transport> transports = cs.getTransports();
        Transport udp = transports.get(UDPTransport.STYLE);
        if (udp instanceof UDPTransport) {
            return ((UDPTransport) udp).getTuner();
        }
        return null;
    }
}
