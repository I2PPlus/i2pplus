package net.i2p.router.transport.udp;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.util.CachedIteratorCollection;
import net.i2p.router.util.PriBlockingQueue;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import java.util.Collection;

/**
 * <p>Contain all of the state about a UDP connection to a peer.
 * This is instantiated only after a connection is fully established.
 * <p>
 * Public only for UI peers page. Not a public API, not for external use.
 */
public class PeerState {
    /** <p>The router context. */
    protected final RouterContext _context;
    /** <p>The log. */
    protected final Log _log;
    /**
     * <p>The peer are we talking to.  This should be set as soon as this
     * state is created if we are initiating a connection, but if we are
     * receiving the connection this will be set only after the connection
     * is established.
     */
    protected final Hash _remotePeer;
    /**
     * <p>Six-char base64 prefix of the remote peer hash, pre-computed for log
     * messages (the full encode per log line was hot on floodfills).
     *
     * @since 0.9.71+
     */
    protected final String _shortHash;

    /** <p>The key establishment time. */
    protected final long _keyEstablishedTime;

    /**
     * <p>How far off is the remote peer from our clock, in milliseconds?
     * A positive number means our clock is ahead of theirs.
     */
    private long _clockSkew;
    /** <p>Lock for the clock skew calculations. */
    private final Object _clockSkewLock = new Object();

    /** <p>When did we last send them a packet? */
    private long _lastSendTime;
    /** <p>When did we last send them a message that was ACKed. */
    private volatile long _lastSendFullyTime;
    /** <p>When did we last send them a ping? */
    private long _lastPingTime;
    /** <p>When did we last receive a packet from them? */
    private volatile long _lastReceiveTime;
    /** <p>How many consecutive messages have we sent and not received an ACK to. */
    private volatile int _consecutiveFailedSends;
    /** <p>When did we last send ACKs to the peer? */
    protected volatile long _lastACKSend;
    /** <p>When did we decide we need to ACK to this peer? */
    protected volatile long _wantACKSendSince;
    /** <p>How many bytes should we send to the peer in a second. */
    private final AtomicInteger _sendWindowBytes = new AtomicInteger();
    /** <p>How many bytes can we send to the peer in the current second. */
    private volatile int _sendWindowBytesRemaining;
    /** <p>Lock for the send window calculations. */
    private final Object _sendWindowBytesRemainingLock = new Object();
    /** <p>Estimator of the peer's bandwidth. */
    private final SimpleBandwidthEstimator _bwEstimator;
    /** <p>Smoothed receive rate, for display only. */
    private int _receiveBps;
    /** <p>Bytes received in the current period. */
    private int _receiveBytes;
    /** <p>When the receive period began. */
    private long _receivePeriodBegin;
    /** <p>When congestion last occurred. */
    private volatile long _lastCongestionOccurred;
    /** <p>When the path-unverified send-window growth freeze expires; 0 = not frozen. */
    private volatile long _pathUnverifiedUntil;
    /**
     * <p>When sendWindowBytes is below this, grow the window size quickly,
     * but after we reach it, grow it slowly.
     */
    private volatile int _slowStartThreshold;
    /** <p>What IP is the peer sending and receiving packets on? */
    protected final byte[] _remoteIP;
    /** <p>Cached IP address. */
    protected volatile InetAddress _remoteIPAddress;
    /** <p>What port is the peer sending and receiving packets on? */
    protected volatile int _remotePort;
    /** <p>Cached RemoteHostId, used to find the peerState by remote info. */
    protected volatile RemoteHostId _remoteHostId;

    /**
     * <p>If we are serving as an introducer to them, this is the the tag that
     * they can publish that, when presented to us, will cause us to send
     * a relay introduction to the current peer.
     */
    private long _weRelayToThemAs;
    /**
     * <p>If they have offered to serve as an introducer to us, this is the tag
     * we can use to publish that fact.
     */
    private long _theyRelayToUsAs;
    /** <p>What is the largest packet we can currently send to the peer? */
    protected volatile int _mtu;
    /** <p>The MTU for receiving from the peer. */
    private int _mtuReceive;
    /** <p>What is the largest packet we will ever send to the peer? */
    private int _largeMTU;
    /** <p>Smallest MTU allowed for this peer. */
    private final int _minMTU;
    /** <p>Consecutive small packets seen for MTU probing. */
    private long _consecutiveSmall;
    /** <p>MTU increases counted for this peer. */
    private int _mtuIncreases;
    /** <p>MTU decreases counted for this peer. */
    private int _mtuDecreases;
    /** <p>Current round trip time estimate. */
    protected volatile int _rtt;
    /** <p>Smoothed mean deviation in the RTT. */
    private volatile int _rttDeviation;
    /** <p>Current retransmission timeout. */
    private volatile int _rto;

    /** <p>How many packets will be considered within the retransmission rate calculation. */
    static final long RETRANSMISSION_PERIOD_WIDTH = SystemVersion.isSlow() ? 100 : 200;

    /** <p>Messages received from the peer. */
    private int _messagesReceived;
    /** <p>Messages sent to the peer. */
    private final AtomicInteger _messagesSent = new AtomicInteger();
    /** <p>Last time we logged a send rejection (for rate-limited logging). */
    private long _lastRejectionLogTime;
    /** <p>Interval between rejection log messages. */
    private static final long REJECTION_LOG_INTERVAL = 1000;  // 1 second
    /** <p>Packets transmitted to the peer. */
    private int _packetsTransmitted;
    /** <p>How many packets were retransmitted within the last RETRANSMISSION_PERIOD_WIDTH packets. */
    private int _packetsRetransmitted;
    /** <p>Last 5% loss-ratio bucket reported to the profile, -1 = nothing reported yet. Lock: _outboundLock. */
    private int _lastReportedLossBucket = -1;
    /**
     * <p>Minimum transmitted packets before a loss ratio is reported, from
     * {@link ProfileOrganizer#PROP_LOSSY_MIN_PACKETS}. Read once per peer
     * rather than per volley: {@link #reportLossRatio()} is called under _outboundLock,
     * and a property lookup there falls through to System.getProperty every
     * time. A peer reads it once at construction, which is off the hot path.
     *
     * @since 0.9.71+
     */
    private final int _lossyMinPackets;
    /** <p>Next outbound message sequence number. */
    private long _nextSequenceNumber;
    /** <p>True while a fast retransmit is pending. */
    private final AtomicBoolean _fastRetransmit = new AtomicBoolean();

    /** <p>How many duplicate packets were received within the last RETRANSMISSION_PERIOD_WIDTH packets. */
    protected volatile int _packetsReceivedDuplicate;
    /** <p>Packets received from the peer. */
    private int _packetsReceived;
    /** <p>True when the peer may be disconnected. */
    private volatile boolean _mayDisconnect;

    /** <p>List of InboundMessageState for active messages. */
    protected final ConcurrentMap<Long, InboundMessageState> _inboundMessages;

    /**
     * <p>Mostly messages that have been transmitted and are awaiting acknowledgement,
     * although there could be some that have not been sent yet.
     */
    private final CachedIteratorCollection<OutboundMessageState> _outboundMessages;

    /**
     * <p>Priority queue of messages that have not yet been sent.
     * They are taken from here and put in _outboundMessages.
     */
    private final PriBlockingQueue<OutboundMessageState> _outboundQueue;

    /** <p>When the retransmit timer is about to trigger. */
    private final AtomicLong _retransmitTimer = new AtomicLong();

    /** <p>The UDP transport. */
    protected final UDPTransport _transport;

    /** <p>Have we migrated away from this peer to another newer one? */
    protected volatile boolean _dead;

    /** <p>The minimum number of outstanding messages (NOT fragments/packets) — configurable. */
    private static volatile int MIN_CONCURRENT_MSGS = SystemVersion.isSlow() ? 8 : 32;
    /** <p>Maximum lifetime before a message is considered stuck and expired (60 seconds). */
    private static final long MAX_MESSAGE_LIFETIME = 60 * 1000L;
    /**
     * <p>Hard cap on partially-received inbound messages held per peer. Each entry
     * owns pooled fragment buffers of up to {@link UDPPacket#MAX_PACKET_SIZE}, and
     * a peer that sends one fragment per distinct message ID never trips the
     * same-ID expiry branch, so without a cap the map grows for the life of the
     * connection.
     */
    static final int MAX_INBOUND_MESSAGES = 64;
    /** <p>After this time, we start adding backoff delay (5 seconds). */
    private static final long BACKOFF_START_LIFETIME = 5 * 1000L;
    /** <p>Initial concurrent messages per peer — configurable. */
    private static volatile int INIT_CONCURRENT_MSGS = SystemVersion.isSlow() ? 16 : 64;
    /** <p>Cap on concurrent messages per peer this class ships with. */
    private static final int DEFAULT_MAX_CONCURRENT_MSGS = SystemVersion.isSlow() ? 64 : 256;
    /** <p>Hard cap on concurrent messages per peer — adjustable via Tuner. */
    private static volatile int MAX_CONCURRENT_MSGS = DEFAULT_MAX_CONCURRENT_MSGS;

    /**
     * <p>Max concurrent messages per peer this class ships with, before any tuning
     * - the cap that is in force when nothing has asked for another one. The
     * auto-tuner needs that figure to size its band around it: a band whose floor
     * sits above it cannot express the value the transport runs with.
     *
     * @return the shipped cap on concurrent messages per peer
     * @since 0.9.72+
     */
    public static int getDefaultMaxConcurrentMessages() { return DEFAULT_MAX_CONCURRENT_MSGS; }

    /**
     * <p>Max concurrent messages per peer.
     *
     * @return the current max concurrent messages per peer
     * @since 0.9.70+
     */
    public static int getMaxConcurrentMessages() { return MAX_CONCURRENT_MSGS; }

    /**
     * <p>Max concurrent messages per peer (called by Tuner).
     * Scales with available RAM: ~1/4 of RAM in MB, clamped 256-4096.
     *
     * @param max the max concurrent messages to set
     * @since 0.9.70+
     */
    public static void setMaxConcurrentMessages(int max) {
        int def = DEFAULT_MAX_CONCURRENT_MSGS;
        int ramScaled = (int) (SystemVersion.getMaxMemory() / (4 * 1024 * 1024));
        int hardMax = Math.max(256, Math.min(4096, ramScaled));
        MAX_CONCURRENT_MSGS = Math.max(def / 2, Math.min(hardMax, max));
    }

    /**
     * <p>Bridge to PeerState2.sentMessagesCleanTime for Tuner (different package).
     *
     * @return the sent messages clean time
     * @since 0.9.70+
     */
    public static long getSentMessagesCleanTime() { return PeerState2.getSentMessagesCleanTime(); }

    /**
     * <p>Bridge to PeerState2.setSentMessagesCleanTime for Tuner (different package).
     *
     * @param ms the clean time in ms
     * @since 0.9.70+
     */
    public static void setSentMessagesCleanTime(long ms) { PeerState2.setSentMessagesCleanTime(ms); }

    /**
     * <p>Bridge to OutboundMessageState.getMessageExpiration for Tuner (different package).
     *
     * @return the outbound message expiration
     * @since 0.9.70+
     */
    public static long getOutboundMsgExpiration() { return OutboundMessageState.getMessageExpiration(); }

    /**
     * <p>Bridge to OutboundMessageState.setMessageExpiration for Tuner (different package).
     *
     * @param ms the expiration in ms
     * @since 0.9.70+
     */
    public static void setOutboundMsgExpiration(long ms) { OutboundMessageState.setMessageExpiration(ms); }

    /**
     * <p>Load configurable UDP transport parameters from {@code router.config}.
     * Called once during UDPTransport initialization.
     *
     * @param ctx router context for property access
     * @since 0.9.70+
     */
    public static void loadConfig(RouterContext ctx) {
        boolean isSlow = SystemVersion.isSlow();

        // CWIN parameters
        int maxSendWindow = ctx.getProperty("i2p.transport.udp.maxSendWindow",
                                            isSlow ? MIN_SEND_WINDOW_FLOOR : 128*1024);
        MAX_SEND_WINDOW_BYTES = Math.max(MIN_SEND_WINDOW_FLOOR, Math.min(MAX_SEND_WINDOW_CEILING, maxSendWindow));

        // RTO parameters
        MIN_RTO = Math.max(MIN_RTO_FLOOR, Math.min(MIN_RTO_CEILING,
                   ctx.getProperty("i2p.transport.udp.minRTO", DEFAULT_MIN_RTO)));
        INIT_RTO = Math.max(INIT_RTO_FLOOR, Math.min(INIT_RTO_CEILING,
                    ctx.getProperty("i2p.transport.udp.initRTO", DEFAULT_INIT_RTO)));
        MAX_RTO = Math.max(MAX_RTO_FLOOR, Math.min(MAX_RTO_CEILING,
                   ctx.getProperty("i2p.transport.udp.maxRTO", DEFAULT_MAX_RTO)));

        // Concurrent message parameters
        MIN_CONCURRENT_MSGS = Math.max(8, Math.min(128,
                             ctx.getProperty("i2p.transport.udp.minConcurrentMsgs",
                                             isSlow ? 8 : 32)));
        INIT_CONCURRENT_MSGS = Math.max(16, Math.min(256,
                              ctx.getProperty("i2p.transport.udp.initConcurrentMsgs",
                                              isSlow ? 16 : 64)));

        // AIMD parameters
        TARGET_RTT = Math.max(500, Math.min(8000,
                   ctx.getProperty("i2p.transport.udp.targetRTT", 2000)));
        RTT_DECREASE_FACTOR = Math.max(2, Math.min(8,
                             ctx.getProperty("i2p.transport.udp.rttDecreaseFactor", 4)));
    }

    /**
     * <p>Stat carrying index 4 of {@link #getAggregateStats(Collection)} — the
     * highest RFC 2988 retransmit estimate anywhere in the peer set, before the
     * global ceiling. Named here so the emitter in
     * {@link OutboundMessageFragments} and the reader in the Tuner's
     * {@code udp.peer.maxRTO} rule cannot drift apart: a
     * {@link net.i2p.stat.StatManager} call for a name nobody registered is
     * dropped in silence, which is how this stat was written but never reported.
     *
     * @since 0.9.72+
     */
    public static final String STAT_WORST_RTO_ESTIMATE = "udp.worstRTOEstimate";

    /**
     * <p>Stat carrying index 5 of {@link #getAggregateStats(Collection)} — how many
     * peers the retransmit ceiling is holding under their own estimate, so the
     * ceiling's own rule can see whether it bites.
     *
     * @since 0.9.72+
     */
    public static final String STAT_RTO_CLAMPED_PEERS = "udp.rtoClamped";

    /**
     * <p>Stat carrying index 6 of {@link #getAggregateStats(Collection)} — the
     * messages waiting behind a send window across the whole peer set, the
     * outbound-pressure figure several Tuner rules cross-reference. Named here
     * so the registration in {@link UDPTransport} and the emitter in
     * {@link OutboundMessageFragments} cannot drift apart - the rules read a
     * name, and a name nobody emits reads as no pressure forever.
     *
     * @since 0.9.72+
     */
    public static final String STAT_OUTBOUND_QUEUE_DEPTH = "udp.outboundQueueDepth";

    /**
     * <p>Stat counting messages dropped because a peer's outbound queue was full —
     * one event per drop, valued at the queue size that refused it. This is the only
     * direct measurement of the cap {@code router.peerOutboundQueueSize} sets: the
     * drop path in {@link #add(OutboundMessageState)} logged and returned, so the
     * Tuner grew that cap on a concurrency-refusal stat instead, a different event
     * the cap cannot affect, and left the value pinned at 2,000 against a shipped
     * default of 50 with nothing recorded either way. Named here so the emitter below
     * and the registration in {@link UDPTransport} cannot drift apart.
     *
     * @since 0.9.72+
     */
    public static final String STAT_OUTBOUND_QUEUE_FULL = "udp.outboundQueueFull";

    /**
     * <p>Stat carrying index 7 of {@link #getAggregateStats(Collection)} — the highest
     * number of messages in flight on any single peer, the tail beside
     * {@code udp.avgConcurrentMsgs}. The mean is what the concurrency rules read, and a
     * mean of 330 messages is compatible with half the peer set sitting at the per-peer
     * cap while the rest are idle: the 167,737 concurrency refusals this router recorded
     * in 21 minutes arrive one peer at a time, and no average can show that. Named here
     * so the emitter in {@link OutboundMessageFragments} and the registration cannot
     * drift apart.
     *
     * @since 0.9.72+
     */
    public static final String STAT_WORST_CONCURRENT_MSGS = "udp.worstConcurrentMsgs";

    /**
     * <p>Compute aggregate transport stats across all peers for tuner visibility.
     * Called periodically from {@link OutboundMessageFragments}.
     *
     * @param peers collection of active peer states
     * @return array: [avgSendWindow, avgRTO, avgConcurrentMsgs, avgEffectiveRTO,
     *         worstRTOEstimate, clampedPeers, queuedMessages, worstConcurrentMsgs],
     *         or null if no peers. Index 1 is
     *         the raw per-peer estimate (the historical series, unchanged for
     *         existing readers); index 3 is the clamped [MIN_RTO, MAX_RTO] value
     *         each peer actually uses to schedule retransmits, so the two can be
     *         compared. Index 4 is the highest RFC 2988 estimate anywhere in the
     *         set, before the ceiling, and index 5 counts the peers that ceiling
     *         is holding down - peers whose retransmit timer is shorter than
     *         their own RTT, so a send to them looks lost before its ACK can
     *         return. Both tell a tuner whether its ceiling bites. Index 6 is a
     *         total, not an average: the messages sitting in every peer's
     *         outbound queue, waiting for window and concurrency to come free -
     *         the outbound pressure the dispatch-age and pump rules size against.
     *         Index 7 is the busiest peer's in-flight count, the tail of the
     *         concurrency mean at index 2, so a rule can tell a peer set pinned at
     *         its per-peer cap from one evenly spread across it.
     * @since 0.9.70+; index 3 added 0.9.71+; indices 4 and 5 added 0.9.72+;
     *        index 6 added 0.9.72+; index 7 added 0.9.72+
     */
    public static long[] getAggregateStats(Collection<PeerState> peers) {
        if (peers == null || peers.isEmpty()) { return null; }
        long totalSendWindow = 0;
        long totalRTO = 0;
        long totalConcurrent = 0;
        long totalEffectiveRTO = 0;
        long worstEstimate = 0;
        long worstConcurrent = 0;
        long totalQueued = 0;
        int clamped = 0;
        int count = 0;
        for (PeerState ps : peers) {
            if (ps._dead) { continue; }
            totalSendWindow += ps._sendWindowBytes.get();
            totalRTO += ps._rto;
            totalEffectiveRTO += ps.getRTO();
            totalConcurrent += ps._concurrentMessagesAllowed;
            if (ps._concurrentMessagesAllowed > worstConcurrent) {
                worstConcurrent = ps._concurrentMessagesAllowed;
            }
            int estimate = rtoEstimate(ps._rtt, ps._rttDeviation);
            if (estimate > worstEstimate) { worstEstimate = estimate; }
            if (estimate > MAX_RTO) { clamped++; }
            totalQueued += ps._outboundQueue.size();
            count++;
        }
        if (count == 0) { return null; }
        return new long[] {
            totalSendWindow / count,
            totalRTO / count,
            totalConcurrent / count,
            totalEffectiveRTO / count,
            worstEstimate,
            clamped,
            totalQueued,
            worstConcurrent
        };
    }

    /**
     * <p>The retransmit estimate one peer's own latency samples produce, before any
     * global ceiling - the smoothed RTT plus four deviations, the RFC 2988 K = 4
     * rule {@link #recalculateTimeouts} applies. Unlike {@code _rto}, which is
     * stored already clamped, this is the number the ceiling is compared against,
     * so it is the only way to see whether the ceiling sits below a peer's latency.
     *
     * @param rtt the smoothed RTT in ms, {@code <= 0} while the peer has no sample
     * @param rttDeviation the RTT variance estimate in ms
     * @return the un-clamped estimate in ms, or 0 when the peer has no RTT sample
     * @since 0.9.72+
     */
    static int rtoEstimate(int rtt, int rttDeviation) {
        if (rtt <= 0) { return 0; }
        long est = (long) rtt + ((long) rttDeviation << 2);
        return est > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) est;
    }

    /**
     * <p>Target RTT in ms — below this, increase concurrency; above this, decrease.
     * I2P network RTT through 2-4 hops is typically 500-2000ms.
     * High enough to avoid false congestion signals from normal network latency.
     * Configurable via {@code i2p.transport.udp.targetRTT}.
     */
    private static volatile int TARGET_RTT = 2000;
    /**
     * <p>RTT multiplier above which we multiplicative-decrease concurrency.
     * Only decrease when RTT &gt; TARGET_RTT * RTT_DECREASE_FACTOR — truly congested.
     * Configurable via {@code i2p.transport.udp.rttDecreaseFactor}.
     */
    private static volatile int RTT_DECREASE_FACTOR = 4;
    /** <p>When RTT &gt; TARGET_RTT but there are queued messages, increase modestly. */
    private static final int QUEUE_BACKPRESSURE_INCREASE = 4;
    /**
     * <p>How many concurrent outbound messages do we allow OutboundMessageFragments to send.
     * This counts full messages, NOT fragments (UDP packets).
     * Dynamically adjusted based on measured RTT: increased when RTT &lt; TARGET_RTT,
     * decreased when RTT &gt; TARGET_RTT * RTT_DECREASE_FACTOR.
     */
    private int _concurrentMessagesAllowed = INIT_CONCURRENT_MSGS;
    /** <p>How many concurrency rejections have we had in a row. */
    private int _consecutiveRejections;
    /** <p>Is it inbound? */
    protected final boolean _isInbound;
    /** <p>Last time it was made an introducer. */
    private long _lastIntroducerTime;

    /**
     * <p>Lowest CWIN the transport accepts, in bytes — the emergency/memory floor
     * {@link #setMaxSendWindow(int)} clamps to, and the value a slow system ships
     * with. Named so the Tuner's band for {@code udp.peer.maxSendWindow} can be
     * shown to hold what the transport ships: a band floored above the shipped
     * value cannot restore it, and the Tuner's revert-to-default and heal paths
     * land on a number no {@code PeerState} ever runs with.
     *
     * @since 0.9.72+
     */
    static final int MIN_SEND_WINDOW_FLOOR = 32*1024;

    /** <p>Max send window bytes — configurable via {@code i2p.transport.udp.maxSendWindow}. */
    private static volatile int MAX_SEND_WINDOW_BYTES = SystemVersion.isSlow() ? MIN_SEND_WINDOW_FLOOR : 128*1024;

    /**
     * <p>Heap-scaled CWIN ceiling: 1MB minimum, up to 16MB, roughly 1MB per
     * 256MB of heap. Replaces the fixed 1MB cap that clamped tuner growth
     * and kept high-memory routers below 1MB/s throughput (0.9.70+), and
     * doubled from heap/512 to heap/256 in 0.9.71+ so a 4GB router can
     * reach the streaming ceiling (~8 MB/s) instead of topping out at 2MB/s.
     *
     * @since 0.9.70+
     */
    static final int MAX_SEND_WINDOW_CEILING =
            Math.max(1024 * 1024, Math.min(16 * 1024 * 1024, (int) (SystemVersion.getMaxMemory() / 256)));


    /** <p>Default MTU. */
    public static final int DEFAULT_MTU = 1484;

    /**
     * <p>IPv4 minimum MTU, the floor {@link MTU#rectify} clamps an interface
     * reading up to.
     * <p>
     * Sized so a 1044 byte tunnel data message still fits in two packets: that
     * needs 522 fragment bytes each, plus 60 for the IP, UDP, data header and MAC,
     * and 13 for the ACK allowance, giving 595. This leaves headroom above that
     * floor (the smallest value
     * meeting the floor and the alignment rule below would be 604) because the
     * ACK allowance has to fit as well.
     * <p>
     * The IPv4 IP and UDP headers are 28 bytes, so the SSU payload area is
     * 620 - 28 = 592, which is 37 whole 16-byte blocks.
     * {@link net.i2p.router.transport.udp.PacketBuilder2#buildPacket} requires that alignment for its padding.
     * <p>
     * ACKs also have to fit, especially 1 + (4 * MAX_RESEND_ACKS_SMALL), so the
     * max acks are reduced when the small MTU is in use. That is a best effort:
     * a 2646 byte maximum-size message needs about 5 fragments at this MTU
     * (2646 / (620 - 73)), which the small-MTU ACK allowance does not cover.
     */
    public static final int MIN_MTU = 620;

    /**
     * <p>IPv6 minimum MTU. The IPv6 IP and UDP headers are 48 bytes, so
     * 1280 - 48 = 1232, which is 77 whole 16-byte blocks.
     */
    public static final int MIN_IPV6_MTU = 1280;

    /**
     * <p>IPv6 maximum MTU. 1488 - 48 = 1440, which is 90 whole 16-byte blocks, so
     * it satisfies the same payload alignment as {@link #MIN_IPV6_MTU}.
     */
    public static final int MAX_IPV6_MTU = 1488;

    /**
     * <p>Largest IPv4 MTU this transport uses, and the ceiling an IPv4 session's
     * MTU is grown up to.
     * <p>The binding constraint is the padding alignment. The IPv4 IP and UDP
     * headers are 28 bytes, and
     * {@link net.i2p.router.transport.udp.PacketBuilder2#buildPacket}
     * pads the SSU payload area to a whole number of 16-byte blocks, so 1480 would
     * leave 1452 bytes, not a multiple of 16, and the next aligned size is
     * 1484 - 28 = 1456 = 91 * 16.
     * <p>SSU v1 also needed 1480 to carry its largest message as two fragments:
     * 2646 / 2 = 1323 data bytes each, plus 157 bytes of per-packet overhead. An
     * SSU2 data packet carries that payload with 81 bytes of overhead - 60 for the
     * IP, UDP, data header and MAC, 3 + 5 for the fragment block, and 13 for the
     * ACK allowance - so the alignment rule decides the size.
     * <p>Measurements put most small I2NP messages well below this; messages
     * of 1900 to 4500 bytes do not fit any live network MTU anyway.
     */
    public static final int LARGE_MTU = 1484;

    /**
     * <p>Max of IPv4 and IPv6 max MTUs.
     * @since 0.9.28
     */
    public static final int MAX_MTU = Math.max(LARGE_MTU, MAX_IPV6_MTU);

    /**
     * <p>Amount to adjust up or down in {@link #adjustMTU(int, boolean)} - a
     * multiple of 16, the block size the packet builder pads to.
     */
    private static final int MTU_STEP = 64;

    /**
     * <p>Lower bound {@link #setMinRTO(int)} and {@link #loadConfig(RouterContext)}
     * allow for the retransmit-timeout floor — low enough that the Tuner's
     * death-spiral cut has somewhere to cut to. The Tuner's tuning band for
     * {@code udp.peer.minRTO} is built from these two bounds, so a band can never
     * be narrower than the clamp that accepts it.
     *
     * @since 0.9.72+
     */
    public static final int MIN_RTO_FLOOR = 100;

    /**
     * <p>Upper bound for the retransmit-timeout floor, above which a peer with no
     * RTT sample would sit un-retransmitted for longer than the floor is worth.
     *
     * @since 0.9.72+
     */
    public static final int MIN_RTO_CEILING = 2000;

    /**
     * <p>Lower bound for the RTO a peer gets before its first RTT sample.
     *
     * @since 0.9.72+
     */
    public static final int INIT_RTO_FLOOR = 250;

    /**
     * <p>Upper bound for the pre-measurement RTO, above which a new peer's first
     * loss would go undetected for an unreasonable time.
     *
     * @since 0.9.72+
     */
    public static final int INIT_RTO_CEILING = 2000;

    /**
     * <p>Lower bound for the retransmit-timeout ceiling — low enough that the
     * Tuner's death-spiral cut is effective.
     *
     * @since 0.9.72+
     */
    public static final int MAX_RTO_FLOOR = 3000;

    /**
     * <p>Upper bound for the retransmit-timeout ceiling. The Tuner's tuning band for
     * {@code udp.peer.maxRTO} is built from it, and its slow-peer floor is capped
     * at the band ceiling, so a ceiling below the slowest peer's own RFC 2988
     * estimate cannot be honoured at all.
     *
     * @since 0.9.72+
     */
    public static final int MAX_RTO_CEILING = 120 * 1000;

    /**
     * <p>Retransmit-timeout floor used when "{@code i2p.transport.udp.minRTO}" is
     * not configured.
     *
     * @since 0.9.72+
     */
    public static final int DEFAULT_MIN_RTO = 1000;

    /**
     * <p>Pre-measurement RTO used when "{@code i2p.transport.udp.initRTO}" is not
     * configured.
     *
     * @since 0.9.72+
     */
    public static final int DEFAULT_INIT_RTO = 1000;

    /**
     * <p>Retransmit-timeout ceiling used when "{@code i2p.transport.udp.maxRTO}" is
     * not configured — two minutes of tolerance for a high-latency peer.
     *
     * @since 0.9.72+
     */
    public static final int DEFAULT_MAX_RTO = 60 * 1000;

    /**
     * <p>Minimum retransmission timeout in milliseconds, configurable via
     * "{@code i2p.transport.udp.minRTO}" and clamped to
     * [{@link #MIN_RTO_FLOOR}, {@link #MIN_RTO_CEILING}].
     */
    private static volatile int MIN_RTO = DEFAULT_MIN_RTO;
    /**
     * <p>Initial RTO before first RTT sample — configurable via
     * "{@code i2p.transport.udp.initRTO}" and clamped to
     * [{@link #INIT_RTO_FLOOR}, {@link #INIT_RTO_CEILING}].
     */
    private static volatile int INIT_RTO = DEFAULT_INIT_RTO;
    /** <p>Initial round trip time estimate. */
    private static final int INIT_RTT = 0;
    /**
     * <p>Maximum retransmission timeout — configurable via
     * "{@code i2p.transport.udp.maxRTO}" and clamped to
     * [{@link #MAX_RTO_FLOOR}, {@link #MAX_RTO_CEILING}].
     */
    private static volatile int MAX_RTO = DEFAULT_MAX_RTO;
    /**
     * <p>Number of MTUs to restart the send window at after an RTO-timeout collapse.
     * 1 = RFC 5681 loss window (one packet, the conservative default). Higher
     * values speed slow-start recovery for bulk peers at the cost of more
     * in-flight bytes immediately after loss. Tuned via Tuner.
     */
    private static volatile int POST_RTO_WINDOW_MTUS = 3;
    /**
     * <p>Floor on the gap between full congestion responses (ms).
     * Congestion cooldown used to track {@code _rto}, which the death-spiral
     * fix pulled from tens of seconds down to ~1s — allowing a window collapse
     * every second under sustained loss. Real congestion still uses
     * {@code max(rto, this)}; migration never reaches this path.
     * @since 0.9.71+
     */
    static final long CONGESTION_COOLDOWN_MIN_MS = 5000;
    /**
     * <p>How long send-window growth stays frozen after a path-unverified
     * migration signal (ms). Refreshed while the path remains unverified;
     * cleared by {@link #pathVerified} when migration ends.
     * @since 0.9.71+
     */
    static final long PATH_UNVERIFIED_FREEZE_MS = 5000;
    /**
     * <p>Outbound message queue depth per peer, -1 = use router config.
     * Set by the Tuner when autotuning {@code router.peerOutboundQueueSize}.
     * @since 0.9.71+
     */
    private static volatile int OUTBOUND_QUEUE_SIZE = -1;
    /**
     * <p>Outbound message queue depth per peer (called by Tuner).
     * @param size queue depth; the Tuner clamps to 50-1000 before calling
     * @since 0.9.71+
     */
    public static void setOutboundQueueSize(int size) { OUTBOUND_QUEUE_SIZE = size; }
    /**
     * <p>Outbound message queue depth per peer.
     * @param ctx router context for config fallback when untuned
     * @param def fallback default when neither tuned nor configured
     * @return the queue depth to use
     * @since 0.9.71+
     */
    public static int getOutboundQueueSize(RouterContext ctx, int def) {
        int i = OUTBOUND_QUEUE_SIZE;
        if (i > 0) return i;
        return ctx.getProperty("router.peerOutboundQueueSize", def);
    }
    /**
     * <p>Outbound message queue depth per peer this class ships with, before any
     * operator property or tuned value is applied, scaled from the maximum heap
     * (16 messages at 4GB or less, 64 at 16GB). The auto-tuner needs that figure
     * as its revert target: reading the live value instead makes an operator's
     * own {@code router.peerOutboundQueueSize} the default the parameter heals
     * back to, and a router holding 1,000 there tuned against a ceiling it had
     * been handed rather than one it had earned.
     *
     * @return the shipped queue depth in messages per peer
     * @since 0.9.72+
     */
    public static int getDefaultOutboundQueueSize() {
        long maxMemory = SystemVersion.getMaxMemory();
        return Math.max(16, Math.min(64, (int) (maxMemory / (256 * 1024 * 1024L))));
    }
    /**
     * <p>Longest wait before a delayed ACK goes out as an ACK-only packet, in ms,
     * dynamically tuned. {@code ACKTimer.schedule()} caps its timer at this value;
     * it is not a packet count.
     */
    private static final AtomicInteger ACK_FREQUENCY = new AtomicInteger(300);
    /**
     * <p>Longest wait before a delayed ACK goes out as an ACK-only packet.
     *
     * @return the cap in ms, dynamically tuned
     * @since 0.9.70+
     */
    public static int getAckFrequency() { return ACK_FREQUENCY.get(); }
    /**
     * <p>Set the longest wait before a delayed ACK goes out as an ACK-only packet.
     *
     * @param freq the cap in ms, clamped to 50-300
     * @since 0.9.70+
     */
    public static void setAckFrequency(int freq) {
        ACK_FREQUENCY.set(Math.max(50, Math.min(300, freq)));
    }

    /**
     * <p>Initial RTO for new peers (called by Tuner).
     * @param ms initial RTO in ms, clamped [{@link #INIT_RTO_FLOOR},
     *           {@link #INIT_RTO_CEILING}]
     * @since 0.9.70+
     */
    public static void setInitRTO(int ms) { INIT_RTO = Math.max(INIT_RTO_FLOOR, Math.min(INIT_RTO_CEILING, ms)); }

    /**
     * <p>Minimum RTO floor (called by Tuner).
     * Floor is {@link #MIN_RTO_FLOOR} so the Tuner's death-spiral cut is effective;
     * {@link #recalculateTimeouts} still uses max(MIN_RTO, RTT-based estimate).
     * @param ms minimum RTO in ms, clamped [{@link #MIN_RTO_FLOOR},
     *           {@link #MIN_RTO_CEILING}]
     * @since 0.9.70+
     */
    public static void setMinRTO(int ms) { MIN_RTO = Math.max(MIN_RTO_FLOOR, Math.min(MIN_RTO_CEILING, ms)); }

    /**
     * <p>Maximum RTO ceiling (called by Tuner).
     * Floor is {@link #MAX_RTO_FLOOR} so the Tuner's death-spiral cut is effective;
     * the ceiling is {@link #MAX_RTO_CEILING}, which is also the top of the Tuner's
     * tuning band, so the band can hold both the shipped default
     * ({@link #DEFAULT_MAX_RTO}) and the slow-peer estimate the band's own floor
     * rule asks for.
     * @param ms maximum RTO in ms, clamped [{@link #MAX_RTO_FLOOR},
     *           {@link #MAX_RTO_CEILING}]
     * @since 0.9.70+
     */
    public static void setMaxRTO(int ms) { MAX_RTO = Math.max(MAX_RTO_FLOOR, Math.min(MAX_RTO_CEILING, ms)); }

    /**
     * <p>Max send window / CWIN (called by Tuner).
     *
     * @param bytes max send window in bytes, clamped 32KB to heap-scaled ceiling
     * @since 0.9.70+
     */
    public static void setMaxSendWindow(int bytes) {
        MAX_SEND_WINDOW_BYTES = Math.max(MIN_SEND_WINDOW_FLOOR, Math.min(MAX_SEND_WINDOW_CEILING, bytes));
    }

    /**
     * <p>Post-RTO-collapse window restart size.
     *
     * @return the post-RTO-collapse window restart size, in MTUs
     * @since 0.9.70+
     */
    public static int getPostRTOWindowMTUs() { return POST_RTO_WINDOW_MTUS; }

    /**
     * <p>Send-window restart size after an RTO-timeout collapse (called by Tuner).
     *
     * @param mtus number of MTUs, clamped 1-4 (1 = RFC 5681 loss window)
     * @since 0.9.70+
     */
    public static void setPostRTOWindowMTUs(int mtus) { POST_RTO_WINDOW_MTUS = Math.max(1, Math.min(8, mtus)); }

    /**
     * <p>Initial concurrent messages per peer (called by Tuner).
     *
     * @param msgs initial concurrent messages, clamped 16-256
     * @since 0.9.70+
     */
    public static void setInitConcurrentMsgs(int msgs) { INIT_CONCURRENT_MSGS = Math.max(16, Math.min(256, msgs)); }

    /**
     * <p>Minimum concurrent messages per peer (called by Tuner).
     *
     * @param msgs minimum concurrent messages, clamped 8-128
     * @since 0.9.70+
     */
    public static void setMinConcurrentMsgs(int msgs) { MIN_CONCURRENT_MSGS = Math.max(8, Math.min(128, msgs)); }

    /**
     * <p>Initial RTO for new peers.
     *
     * @return the initial RTO for new peers in ms
     * @since 0.9.70+
     */
    public static int getInitRTO() { return INIT_RTO; }

    /**
     * <p>Minimum RTO floor.
     *
     * @return the minimum RTO floor in ms
     * @since 0.9.70+
     */
    public static int getMinRTO() { return MIN_RTO; }

    /**
     * <p>Maximum RTO ceiling.
     *
     * @return the maximum RTO ceiling in ms
     * @since 0.9.70+
     */
    public static int getMaxRTO() { return MAX_RTO; }

    /**
     * <p>Max send window (CWIN).
     *
     * @return the max send window (CWIN) in bytes
     * @since 0.9.70+
     */
    public static int getMaxSendWindow() { return MAX_SEND_WINDOW_BYTES; }

    /**
     * <p>The heap-scaled CWIN ceiling, for use by the Tuner's MaxSendWindowParam
     * (max range must match the clamp applied in {@link #setMaxSendWindow(int)}).
     *
     * @return the CWIN ceiling in bytes
     * @since 0.9.70+
     */
    public static int getMaxSendWindowCeiling() { return MAX_SEND_WINDOW_CEILING; }

    /**
     * <p>The CWIN floor the transport clamps to, for use by the Tuner's
     * MaxSendWindowParam: the min range must match the clamp applied in
     * {@link #setMaxSendWindow(int)}, or the band cannot hold the 32KB a slow
     * system ships with.
     *
     * @return the CWIN floor in bytes
     * @since 0.9.72+
     */
    public static int getMinSendWindowFloor() { return MIN_SEND_WINDOW_FLOOR; }

    /**
     * <p>Concurrent messages a new peer starts with.
     *
     * @return the initial window, in messages
     * @since 0.9.70+
     */
    public static int getInitConcurrentMsgs() { return INIT_CONCURRENT_MSGS; }

    /**
     * <p>Concurrent messages a degraded peer is limited to.
     *
     * @return the minimum window, in messages
     * @since 0.9.70+
     */
    public static int getMinConcurrentMsgs() { return MIN_CONCURRENT_MSGS; }

    /**
     * <p>Clock skew fudge factor, two thirds of the delayed-ACK cap.
     *
     * @return the fudge in ms, derived from the current delayed-ACK cap
     * @since 0.9.70+
     */
    public static int getClockSkewFudge() { return (getAckFrequency() * 2) / 3; }

    /** <p>If this many acks arrive out of order, fast rtx. */
    private static final int FAST_RTX_ACKS = 3;

    /** <p>Lock for outbound operations. */
    private final Object _outboundLock = new Object() {
        private static final long serialVersionUID = 1L;
    };
    /** <p>Lock for inbound operations. */
    protected final Object _inboundLock = new Object();

    /** <p>Reusable lists for finishAndAllocate() — avoids per-volley allocation churn. */
    private final List<OutboundMessageState> _succeededBuffer = new ArrayList<>(4);
    /** <p>Messages that failed, buffered for retry. */
    private final List<OutboundMessageState> _failedBuffer = new ArrayList<>(4);

    /**
     * <p>Cached count from the most recent finishAndAllocate() pass.
     * Used by getNextVolley() to determine if a peer has messages.
     */
    private volatile int _cachedOutboundCount;

    /**
     * <p>Cached oldest message lifetime from the most recent finishAndAllocate() pass.
     * Updated during the finishAndAllocate() iteration across _outboundMessages.
     *
     * @since 0.9.70+
     */
    private volatile long _cachedOldestLifetime;

    /** <p>Failsafe push of the retransmit timer when a retransmit pass selected nothing. */
    private static final long RETRANSMIT_FAILSAFE_MS = 250;

    /**
     * <p>Result of classifying one outbound message during a finishAndAllocate()
     * scan over _outboundMessages.
     * @since 0.9.71+
     */
    enum Outcome {
        /** <p>All fragments were acknowledged; the message leaves the send queue. */
        COMPLETE,
        /** <p>The message's expiry has passed; it is dropped without further retransmits. */
        EXPIRED,
        /** <p>The message exceeded {@link OutboundMessageFragments#MAX_VOLLEYS} in one scan. */
        OVER_SENT,
        /** <p>The message may be sent this pass; it needs no further classification. */
        SENDABLE }

    /**
     * <p>Fast-retransmit recovery stage for a single message, by NACK count.
     * @since 0.9.71+
     */
    enum FastRtxMode {
        /** <p>No NACKs have arrived, so no recovery is in progress. */
        NONE,
        /** <p>The first NACK arrived and triggered a fast retransmit of the whole message. */
        START,
        /** <p>A further NACK arrived while the fast retransmit was still running. */
        CONTINUE }

    /**
     * <p>Per-message outcome in a finishAndAllocate() scan, computed once per
     * message so the scan loop stays a thin dispatcher. Precedence:
     * COMPLETE &gt; EXPIRED &gt; OVER_SENT &gt; SENDABLE - an expired message is
     * reported as EXPIRED even when it also exceeded the volley cap, keeping
     * the expire/aggressive stats distinct.
     *
     * @param complete the message finished (all fragments acked)
     * @param expired the message's expiry passed
     * @param overSent the message exceeded {@link OutboundMessageFragments#MAX_VOLLEYS}
     * @return the dominated outcome
     * @since 0.9.71+
     */
    static Outcome classifyOutcome(boolean complete, boolean expired, boolean overSent) {
        if (complete) {return Outcome.COMPLETE;}
        if (expired) {return Outcome.EXPIRED;}
        if (overSent) {return Outcome.OVER_SENT;}
        return Outcome.SENDABLE;
    }

    /**
     * <p>Decide the next retransmit-timer fire time after a volley. A new timer is
     * armed on first arming or while fast retransmit is active; otherwise the
     * existing timer is left alone. Pure so the RTO policy is unit-testable.
     *
     * @param firstArming true if no retransmit timer is currently armed
     * @param fastRetransmit whether fast retransmit is active
     * @param now the current clock reading in milliseconds
     * @param rto the current smoothed retransmit timeout
     * @return the fire time to arm, or -1L to leave the timer unchanged
     * @since 0.9.71+
     */
    static long retransmitFireTime(boolean firstArming, boolean fastRetransmit, long now, long rto) {
        return (firstArming || fastRetransmit) ? now + rto : -1L;
    }

    /**
     * <p>Whether to skip a message during a retransmit-mode scan. During fast
     * retransmit, messages that have not yet accumulated {@link #FAST_RTX_ACKS}
     * NACKs are spared — they were not implicated in the loss and resending
     * them would merely amplify congestion (RFC 5681 sec. 4.2). Pure so the
     * scan loop gate is unit-testable.
     *
     * @param fastRetransmit whether fast retransmit is currently active
     * @param nacks the message's current NACK count
     * @return true to leave the message alone during this pass
     * @since 0.9.71+
     */
    static boolean shouldSkipFastRetransmit(boolean fastRetransmit, int nacks) {
        return fastRetransmit && nacks < FAST_RTX_ACKS;
    }

    /**
     * <p>Whether a retransmit-mode scan has accumulated enough messages to stop.
     * Caps each pass at half of the pre-cleanup active set unless fast
     * retransmit is active (which deliberately floods the tail to trigger
     * duplicate ACKs, RFC 5681 sec. 4.2). Pure so the scan cap is
     * unit-testable.
     *
     * @param rvSize how many messages the current pass has selected
     * @param sizeBefore the active-message count before this pass
     * @param fastRetransmit whether fast retransmit is currently active
     * @return true when the pass should stop selecting
     * @since 0.9.71+
     */
    static boolean reachedRetransmitCap(int rvSize, int sizeBefore, boolean fastRetransmit) {
        return rvSize >= sizeBefore / 2 && !fastRetransmit;
    }

    /**
     * <p>Whether a failed outbound message counts as a total-first-message
     * failure. Only the first outbound message (sequence number 0) of an
     * outbound connection can destroy the peer. Failures of messages sent to
     * an inbound peer are never total. Pure so the destroy decision is
     * unit-testable.
     *
     * @param msg the failed message wrapper, may be null
     * @param isInbound whether this PeerState is the inbound side
     * @param seqNum the message's sequence number
     * @return true if this failure should destroy the peer
     * @since 0.9.71+
     */
    static boolean isTotalFail(OutNetMessage msg, boolean isInbound, long seqNum) {
        return msg != null && !isInbound && seqNum == 0;
    }

    /**
     * <p>Release the buffers held by packets we sent that the peer has not
     * acknowledged yet, at most once per clean interval.
     * <p>Only SSU2 tracks sent packets this way, so this base implementation does
     * nothing. {@link PeerState2} overrides it.
     *
     * @param now the current clock reading in milliseconds, used to age entries out
     * @since 0.9.72+
     */
    void sweepSentMessages(long now) {
    }

    /**
     * <p>Replaces the two-pass pattern of finishMessages() + allocateSend() with a single pass
     * through _outboundMessages. Cleans up completed/expired messages and selects messages
     * to send in one iteration.
     * <p>
     * Sets _cachedOutboundCount for hasOutbound() and _cachedOldestLifetime for getNextDelay().
     * Does NOT scan _outboundQueue for oldest start time — the _outboundMessages
     * iteration is sufficient for the delay heuristic, avoiding per-volley
     * PriorityBlockingQueue iterator allocation.
     *
     * @param now the current clock reading in milliseconds, used to age
     *            messages out of the queue
     * @return messages to send, or null if none ready
     * @since 0.9.70+
     */
    List<OutboundMessageState> finishAndAllocate(long now) {
        if (_dead) {
            dropOutbound();
            _cachedOutboundCount = 0;
            return null;
        }

        _succeededBuffer.clear();
        _failedBuffer.clear();
        List<OutboundMessageState> succeeded = _succeededBuffer;
        List<OutboundMessageState> failed = _failedBuffer;

        boolean shouldLogInfo = _log.shouldInfo();
        boolean shouldLogWarn = _log.shouldWarn();

        int failedSize = 0;
        int failedCount = 0;
        boolean totalFail = false;

        // Track the earliest creation time across active + queued messages; convert to
        // a lifetime once at the end, avoiding a per-element clock read under the lock.
        long oldestStartedOn = Long.MAX_VALUE;
        List<OutboundMessageState> rv = null;

        long retransmitTimer = _retransmitTimer.get();
        boolean canSendOld = retransmitTimer > 0 && now >= retransmitTimer;

        synchronized (_outboundLock) {
            if (_outboundMessages.isEmpty() && _outboundQueue.isEmpty()) {
                _cachedOutboundCount = 0;
                return null;
            }

            int sizeBefore = _outboundMessages.size();

            Iterator<OutboundMessageState> iter = _outboundMessages.iterator();
            while (iter.hasNext()) {
                OutboundMessageState state = iter.next();

                // Track oldest message
                long startedOn = state.getStartedOn();
                if (startedOn < oldestStartedOn) oldestStartedOn = startedOn;

                Outcome outcome = classifyOutcome(state.isComplete(), state.isExpired(now), state.getMaxSends() > OutboundMessageFragments.MAX_VOLLEYS);
                switch (outcome) {
                    case COMPLETE:
                        iter.remove();
                        succeeded.add(state);
                        continue;
                    case EXPIRED:
                    case OVER_SENT: {
                        // Remove expired / over-sent
                        iter.remove();
                        if (outcome == Outcome.EXPIRED) {
                            _context.statManager().addRateData("udp.sendExpired", state.getPushCount());
                        } else {
                            _context.statManager().addRateData("udp.sendAggressiveFailed", state.getPushCount());
                        }
                        failed.add(state);
                        failedSize += state.getUnackedSize();
                        failedCount += state.getUnackedFragments();
                        OutNetMessage msg = state.getMessage();
                        if (isTotalFail(msg, _isInbound, state.getSeqNum())) {
                            totalFail = true;
                        }
                        continue;
                    }
                    default:
                        break;
                }

                // Not removed — eligible for sending
                if (canSendOld) {
                    // Retransmit: bypass bandwidth check, send all eligible
                    if (shouldSkipFastRetransmit(_fastRetransmit.get(), state.getNACKs()))
                        continue;
                    if (rv == null) {
                        rv = new ArrayList<>(Math.max(4, (1 + sizeBefore) / 2));
                        _lastSendTime = now;
                    }
                    rv.add(state);
                    // Cap at half the pre-cleanup size (RFC 6298, RFC 5681)
                    if (reachedRetransmitCap(rv.size(), sizeBefore, _fastRetransmit.get())) {
                        _outboundMessages.releaseCurrentThreadIterator();
                        break;
                    }
                } else if (state.hasUnsentFragments()) {
                    // New message: one at a time, subject to bandwidth
                    if (locked_shouldSend(state, now)) {
                        if (rv == null) {
                            rv = new ArrayList<>(_concurrentMessagesAllowed);
                            _lastSendTime = now;
                        }
                        rv.add(state);
                    } else {
                        // Bandwidth exhausted — stop examining
                        _outboundMessages.releaseCurrentThreadIterator();
                        break;
                    }
                }
            }

            // Process queue: move eligible messages to active + send list
            if (!canSendOld) {
                while (true) {
                    OutboundMessageState state = _outboundQueue.peek();
                    if (state == null || !locked_shouldSend(state, now)) break;
                    state = _outboundQueue.poll();
                    if (state == null) break;
                    _outboundMessages.add(state);
                    if (rv == null) {
                        rv = new ArrayList<>(_concurrentMessagesAllowed);
                        _lastSendTime = now;
                    }
                    rv.add(state);
                    if (rv.size() >= _concurrentMessagesAllowed) break;
                }
            }

            _cachedOutboundCount = _outboundMessages.size() + _outboundQueue.size();
        }

        _cachedOldestLifetime = oldestStartedOn == Long.MAX_VALUE ? 0 : now - oldestStartedOn;

        // Process succeeded — callbacks outside lock
        for (int i = 0; i < succeeded.size(); i++) {
            OutboundMessageState state = succeeded.get(i);
            _transport.succeeded(state);
            OutNetMessage msg = state.getMessage();
            if (msg != null) msg.timestamp("sending complete");
        }

        // Process failed — callbacks outside lock
        if (!failed.isEmpty()) {
            if (handleFailed(failed, failedSize, failedCount, totalFail, shouldLogInfo, shouldLogWarn)) {
                return null;
            }
        }

        // Adjust retransmit timer (moved from allocateSend)
        if (rv != null && !rv.isEmpty()) {
            synchronized (this) {
                long fire = retransmitFireTime(_retransmitTimer.get() == 0, _fastRetransmit.get(), now, getRTO());
                if (fire >= 0) {_retransmitTimer.set(fire);}
            }
        } else if (canSendOld && _cachedOutboundCount > 0) {
            // failsafe: timer says retransmit but nothing was eligible — push timer
            synchronized (this) {
                _retransmitTimer.set(now + RETRANSMIT_FAILSAFE_MS);
            }
        }

        return rv;
    }

    /**
     * <p>Refund {@code refund} bytes into the send-window remaining budget,
     * capped at the window size (never let the remaining budget exceed the
     * congestion window, per RFC 5681). Pure so the refund bookkeeping is
     * unit-testable.
     *
     * @param remaining the current {@code _sendWindowBytesRemaining}
     * @param refund the byte count to add back (failed sends, freed blocks)
     * @param windowBytes the current {@code _sendWindowBytes}
     * @return the capped new remaining budget
     * @since 0.9.71+
     */
    static int cappedRefund(int remaining, int refund, int windowBytes) {
        int after = remaining + refund;
        if (after > windowBytes) {after = windowBytes;}
        return after;
    }

    /**
     * <p>The row for a peer dropped when its first outbound message timed out.
     * <p>The hold-off belongs on the drop's own line, because it is the drop's
     * consequence: the row used to end its values line with "Dial again in: 5m", and
     * that says three wrong things at once. Nothing on the line is being dialled - it
     * is a session with this peer; "again in" reads as a countdown measured from now,
     * when the value is the fixed back-off window the establisher was just told to
     * apply; and a reader cannot tell from it whether the router will try the peer at
     * all. 43 of these rows in a 21-minute live window.
     *
     * @param peerSummary the peer's own summary - hash, address and form, from
     *                    {@link #toShortString()}
     * @param holdOffMs how long no session will be attempted with this peer, or a
     *                  negative value when nothing holds the retry off
     * @return the row on two lines - the drop with its hold-off, then the peer
     * @since 0.9.72+
     */
    static String firstMessageFailRow(String peerSummary, long holdOffMs) {
        return "[SSU] First outbound message timed out -> Dropping the peer" +
               (holdOffMs >= 0 ? ", no session retry for " +
                                 DataHelper.formatDuration(holdOffMs) : "") +
               "\n* " + peerSummary;
    }

    /**
     * <p>Process failed outbound messages and their side effects, completely
     * outside _outboundLock. Window bytes for unacked fragments are refunded
     * under _sendWindowBytesRemainingLock (capped at the full window). A total
     * failure of the first outbound message destroys the peer with
     * REASON_FRAME_TIMEOUT and drops it.
     * <p>
     * Logging is suppressed for banlisted peers, and the rows that remain are written
     * once for the pass, not once per message.
     *
     * @param failed the collected failed states, never empty
     * @param failedSize total unacked size bytes to refund
     * @param failedCount total unacked fragments to refund overhead for
     * @param totalFail true if the first (seq 0) outbound message failed
     * @param shouldLogInfo whether info logs are enabled
     * @param shouldLogWarn whether warn logs are enabled
     * @return true if the peer was dropped (the caller must return null)
     * @since 0.9.71+
     */
    private boolean handleFailed(List<OutboundMessageState> failed, int failedSize, int failedCount, boolean totalFail,
                                 boolean shouldLogInfo, boolean shouldLogWarn) {
        boolean logInfo = shouldLogInfo;
        boolean logWarn = shouldLogWarn;
        Hash hash = knownPeerHash(_remotePeer, getRemoteHostId());
        if (hash != null && _context.banlist().isBanlisted(hash)) {
            logInfo = false;
            logWarn = false;
        }
        // One row for the pass, not one per message: a pass that lost a burst of sends
        // used to write a line for every message in it - 150 rows in a 44-minute live
        // window, the busiest single-line family in the log.
        List<Long> expired = logInfo ? new ArrayList<>(4) : null;
        List<Long> undeliverable = logWarn ? new ArrayList<>(4) : null;
        for (int i = 0; i < failed.size(); i++) {
            OutboundMessageState state = failed.get(i);
            OutNetMessage msg = state.getMessage();
            if (msg != null) {
                msg.timestamp("Expired in the active pool");
                _transport.failed(state);
                if (expired != null) {
                    expired.add(state.getMessageId());
                }
            } else if (undeliverable != null) {
                undeliverable.add(state.getMessageId());
            }
        }
        if (expired != null && !expired.isEmpty())
            if (_log.shouldInfo()) {
                _log.info(messagesRow("Message expired before it reached [" + _shortHash +
                                      "] -> Failing " + expired.size() + " messages", expired));
            }
        if (undeliverable != null && !undeliverable.isEmpty())
            if (_log.shouldWarn()) {
                _log.warn(messagesRow("Unable to send a direct message to [" + _shortHash +
                                      "] -> Dropping " + undeliverable.size() + " messages", undeliverable));
            }

        if (failedSize > 0) {
            if (totalFail) {
                // Hold off dialling them again before the row reports it, so the
                // window the row names is the one actually in force. Without it the
                // next message to them starts a fresh handshake and the same timeout
                // 30 seconds later: one peer was dropped this way 343 times in 13h30m
                // on a live router, 105 drops in an unbroken run.
                EstablishmentManager est = _transport.getEstablisher();
                boolean heldOff = hash != null && est != null;
                if (heldOff)
                    est.markFirstMessageFailure(hash);
                if (logWarn)
                    if (_log.shouldWarn()) {
                        _log.warn(firstMessageFailRow(toShortString(),
                                                      heldOff ? EstablishmentManager.FIRST_FAIL_BACKOFF_MS
                                                              : -1));
                    }
                _transport.sendDestroy(this, SSU2Util.REASON_FRAME_TIMEOUT);
                _transport.dropPeer(this, true, "OB First Message Fail");
                _cachedOutboundCount = 0;
                return true;
            }
            synchronized (_sendWindowBytesRemainingLock) {
                _sendWindowBytesRemaining = cappedRefund(_sendWindowBytesRemaining,
                    failedSize + failedCount * fragmentOverhead(), _sendWindowBytes.get());
            }
        }

        if (_cachedOutboundCount <= 0) {
            synchronized (this) {
                _retransmitTimer.set(0);
                exitFastRetransmit();
            }
        }
        return false;
    }

    /**
     * <p>How many message ids one failure row names by itself.
     * <p>Six ids at the width a real message id reaches, plus the label, still holds the row to
     * two lines; naming more spends a third line on values a reader cannot act on, and the count
     * in the finding is the measurement. Where the ids are wider than that, the row names fewer
     * of them rather than a line that overflows the column.
     *
     * @since 0.9.72+
     */
    static final int MSGID_LIMIT = 6;

    /**
     * <p>One row for a send pass that gave up on outbound messages to this peer, naming the
     * count in the finding and as many message ids as fit the page.
     * <p>The old code wrote a row per message inside the loop over the failed states, so one
     * pass that lost a burst of sends filled a line for every message in it - 150 of those rows
     * in a 44-minute live window, the busiest single-line family in the log.
     *
     * @param head the finding, with the count of messages already in it, never null
     * @param ids the message ids given up on, in the order the pass found them, never null
     * @return the row, on one line when the ids fit the head's line, and never a rendered line
     *         wider than the column, never null
     * @since 0.9.72+
     */
    static String messagesRow(String head, List<Long> ids) {
        if (ids.isEmpty()) {return head;}
        // The ids get a line of their own whenever they do not fit the head's, and that line
        // carries a continuation prefix the caller never sees - so the budget is the column
        // less that prefix and less the label, not the column.
        int budget = Log.segmentBudget("MsgIDs: ");
        StringBuilder buf = new StringBuilder(14 * Math.min(ids.size(), MSGID_LIMIT));
        int named = 0;
        int used = 0;
        for (int i = 0; i < ids.size() && named < MSGID_LIMIT; i++) {
            String id = Long.toString(ids.get(i));
            int add = named > 0 ? 2 + id.length() : id.length();
            if (used + add > budget) {break;}
            if (named > 0) {buf.append(", ");}
            buf.append(id);
            used += add;
            named++;
        }
        if (named == 0) {
            return Log.packRow(head, "More MsgIDs: " + ids.size());
        }
        return Log.packRow(head, "MsgIDs: " + buf,
                           ids.size() > named ? "More MsgIDs: " + (ids.size() - named) : null);
    }

    /**
     * <p>The peer's hash, for the banlist check and the first-message hold-off.
     * The connection's host id is not the source: it is built from the address and
     * port of a direct session, and its peer hash is only filled in for the
     * indirect (relay) form, so asking it for a hash answers null for every peer
     * we dialed ourselves. That left the hold-off marking nobody and
     * udp.establishFirstFailBackoff at zero on a live router while this same
     * failure filled the log ring - 4,165 rows across seven files.
     *
     * @param remotePeer the peer's hash as this state knows it, may be null for a
     *                   peer not identified yet
     * @param hostId the connection's host id, may be null
     * @return the hash to key the banlist and hold-off maps by, or null if the
     *         peer is unknown
     * @since 0.9.72+
     */
    static Hash knownPeerHash(Hash remotePeer, RemoteHostId hostId) {
        if (remotePeer != null) {return remotePeer;}
        return hostId != null ? hostId.getPeerHash() : null;
    }

    /**
     * <p>After a finishAndAllocate() pass, reports whether any outbound messages remain.
     *
     * @return true if there are pending outbound messages
     * @since 0.9.70+
     */
    boolean hasOutbound() { return _cachedOutboundCount > 0; }

    /**
     * <p>For SSU2.
     *
     * @param ctx the router context, supplying the log manager and tunables
     * @param transport the UDP transport that owns this peer state and can drop the peer
     * @param addr the remote socket address; its IP bytes and port seed _remoteIP and _remotePort
     * @param remotePeer the peer's RouterIdentity hash
     * @param isInbound true when the peer dialed us, false when we dialed the peer
     * @param rtt the round trip time in ms, or 0 when unmeasured, leaving the initial RTO in place
     * @since 0.9.54
     */
    protected PeerState(RouterContext ctx, UDPTransport transport,
                        InetSocketAddress addr, Hash remotePeer, boolean isInbound, int rtt) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _transport = transport;
        long now = ctx.clock().now();
        _keyEstablishedTime = now;
        _lastSendTime = now;
        _lastReceiveTime = now;
        _slowStartThreshold = MAX_SEND_WINDOW_BYTES/2;
        _receivePeriodBegin = now;
        // A dual-stack socket delivers an IPv4 peer as an IPv4-mapped IPv6 address, and
        // the family test two lines below is a length check, so keep the IPv4 bytes:
        // unnormalized, an IPv4 session asks for the IPv6 MTU.
        _remoteIP = Addresses.normalize(addr.getAddress().getAddress());
        _remotePort = addr.getPort();
        _mtu = PeerState2.MIN_MTU;
        _mtuReceive = PeerState2.MIN_MTU;
        boolean ipv6 = _remoteIP.length != 4;
        _largeMTU = largeMTU(transport.getSSU2MTU(ipv6), ipv6);
        _minMTU = PeerState2.MIN_MTU;
        // RFC 5681 sec. 3.1
        _sendWindowBytes.set(3 * _mtu);
        _sendWindowBytesRemaining = _sendWindowBytes.get();
        _rto = INIT_RTO;
        _rtt = INIT_RTT;
        if (rtt > 0) {recalculateTimeouts(rtt);}
        else {_rttDeviation = _rtt;}

        int outboundQueueSize = getOutboundQueueSize(ctx, getDefaultOutboundQueueSize());

        _inboundMessages = new ConcurrentHashMap<>(16);
        _outboundMessages = new CachedIteratorCollection<>();
        _outboundQueue = new PriBlockingQueue<>(ctx, "UDP-PeerState", outboundQueueSize);
        _remotePeer = remotePeer;
        _shortHash = remotePeer != null ? remotePeer.toShortBase64() : "null";
        _isInbound = isInbound;
        _remoteHostId = new RemoteHostId(_remoteIP, _remotePort);
        _bwEstimator = new SimpleBandwidthEstimator(ctx, this);
        _lossyMinPackets = Math.max(0, ctx.getProperty(ProfileOrganizer.PROP_LOSSY_MIN_PACKETS,
                                                        ProfileOrganizer.DEFAULT_LOSSY_MIN_PACKETS));
    }

    /**
     * <p>Peer SSU version. The SSU2 subclass overrides this with the version
     * negotiated for the session.
     *
     * @return the version number
     * @since 0.9.54
     */
    public int getVersion() {return 1;}

    /**
     * <p>Change the remote port.
     * Caller should sync; UDPTransport must remove and add to peersByRemoteHost map.
     *
     * @param newPort the new port number
     * @since 0.9.3
     */
    void changePort(int newPort) {
        if (newPort != _remotePort) {
            _remoteHostId = new RemoteHostId(_remoteIP, newPort);
            _remotePort = newPort;
        }
    }

    /**
     * <p>Remote peer hash.
     * The peer are we talking to. Non-null.
     *
     * @return the remote peer hash
     */
    public Hash getRemotePeer() {return _remotePeer;}

    /**
     * <p>When the cipher and MAC keys were established.
     * When were the current cipher and MAC keys established/rekeyed?
     * This is the connection uptime.
     *
     * @return the key establishment time
     */
    public long getKeyEstablishedTime() {return _keyEstablishedTime;}

    /**
     * <p>Clock skew.
     * How far off is the remote peer from our clock, in milliseconds?
     * A positive number means our clock is ahead of theirs.
     *
     * @return the clock skew in ms
     */
    public long getClockSkew() {return _clockSkew;}

    /**
     * <p>Last send time.
     * When did we last send them a packet?
     * Updated for data, relay, and peer test, but not acks, pings, or termination.
     *
     * @return the last send time
     */
    public long getLastSendTime() {return _lastSendTime;}

    /**
     * <p>Last send fully time.
     *
     * @return the time in ms of the last send that did not need a retransmit
     */
    public long getLastSendFullyTime() {return _lastSendFullyTime;}

    /**
     * <p>Last receive time.
     * When did we last receive a packet from them?
     * Updated for data, relay, and peer test, but not acks, pings, or termination.
     *
     * @return the last receive time
     */
    public long getLastReceiveTime() {return _lastReceiveTime;}

    /**
     * <p>Consecutive failed sends count.
     *
     * @return how many sends to this peer have failed back to back, reset by the
     *         first send that succeeds
     */
    public int getConsecutiveFailedSends() {return _consecutiveFailedSends;}

    /**
     * <p>Send window bytes.
     * How many bytes should we send to the peer in a second.
     * 1st stat in CWND column, otherwise unused,
     * candidate for removal.
     *
     * @return the send window bytes
     */
    public int getSendWindowBytes() {
        synchronized(_sendWindowBytesRemainingLock) {return _sendWindowBytes.get();}
    }

    /**
     * <p>Send window bytes remaining.
     *
     * @return the bytes still allowed in the current one-second send window
     */
    public int getSendWindowBytesRemaining() {
        synchronized(_sendWindowBytesRemainingLock) {return _sendWindowBytesRemaining;}
    }

    /**
     * <p>Remote IP address bytes.
     *
     * @return the raw address of the remote peer, 4 bytes for IPv4 and 16 for IPv6
     */
    public byte[] getRemoteIP() {return _remoteIP;}

    /**
     * <p>Cached remote IP address.
     *
     * @return may be null if IP is invalid
     */
    public InetAddress getRemoteIPAddress() {
        if (_remoteIPAddress == null) {
            try {_remoteIPAddress = InetAddress.getByAddress(_remoteIP);}
            catch (UnknownHostException uhe) {
                if (_log.shouldError()) {
                    _log.error("Peer IP address is not a valid address -> Not cached" +
                               " * Router: [" + _remotePeer.toShortBase64() + "]", uhe);
                }
                return null;
            }
        }
        return _remoteIPAddress;
    }

    /**
     * <p>Remote port.
     *
     * @return the UDP port number the remote peer is reached on
     */
    public int getRemotePort() {return _remotePort;}

    /**
     * <p>Tag we relay to them as.
     * If we are serving as an introducer to them, this is the the tag that
     * they can publish that, when presented to us, will cause us to send
     * a relay introduction to the current peer.
     * @return 0 (no relay) if unset previously
     */
    public long getWeRelayToThemAs() {return _weRelayToThemAs;}

    /**
     * <p>Tag they relay to us as.
     * If they have offered to serve as an introducer to us, this is the tag
     * we can use to publish that fact.
     * @return 0 (no relay) if unset previously
     */
    public long getTheyRelayToUsAs() {return _theyRelayToUsAs;}

    /**
     * <p>Maximum transmission unit.
     *
     * @return the largest packet we will send to this peer, in bytes
     */
    public int getMTU() {return _mtu;}

    /**
     * <p>Receive MTU estimate.
     * Estimate how large the other side's MTU is.
     * This could be wrong.
     * It is used only for the HTML status.
     * @return the receive MTU
     */
    public int getReceiveMTU() {return _mtuReceive;}

    /**
     * <p>Update the moving-average clock skew based on the current difference.
     * The raw skew will be adjusted for RTT/2 here.
     * A positive number means our clock is ahead of theirs.
     * @param skew milliseconds, NOT adjusted for RTT.
     */
    void adjustClockSkew(long skew) {
        // the real one-way delay is much less than RTT / 2, due to ack delays,
        // so add a fudge factor
        long actualSkew = skew + getClockSkewFudge() - (_rtt / 2);
        // First time...
        // This is important because we need accurate
        // skews right from the beginning, since the median is taken
        // and fed to the timestamper. Lots of connections only send a few packets.
        if (_packetsReceived <= 1) {
            synchronized(_clockSkewLock) {_clockSkew = actualSkew;}
            return;
        }
        double adj = 0.1 * actualSkew;
        synchronized(_clockSkewLock) {_clockSkew = (long) (0.9*_clockSkew + adj);}
    }

    /**
     * <p>Last send time.
     * When did we last send them a packet?
     * Updated for data, relay, and peer test, but not acks, pings, or termination.
     *
     * @param when the time to set
     */
    void setLastSendTime(long when) {_lastSendTime = when;}

    /**
     * <p>Last receive time.
     * When did we last receive a packet from them?
     * Updated for data, relay, and peer test, but not acks, pings, or termination.
     *
     * @param when the time to set
     */
    void setLastReceiveTime(long when) {_lastReceiveTime = when;}

    /**
     * <p>Last ping time.
     * Note ping sent. Does not update last send time.
     *
     * @param when the time to set
     * @since 0.9.3
     */
    void setLastPingTime(long when) {_lastPingTime = when;}

    /**
     * <p>Latest of last sent, last ACK, last ping.
     *
     * @return the latest time
     * @since 0.9.3
     */
    long getLastSendOrPingTime() {
        return Math.max(Math.max(_lastSendTime, _lastACKSend), _lastPingTime);
    }

    /**
     * <p>The Westwood+ bandwidth estimate.
     * <p>A display read: it does not consume the acknowledged-bytes sample, which
     * the congestion window is built from. Reading it here would spend that
     * sample once per peer row on the peers page, and twice per comparison when
     * the list is sorted by rate.
     *
     * @param now the current time, unused - the estimate is not recomputed
     * @return the smoothed send transfer rate
     */
    public int getSendBps(long now) {return (int) (_bwEstimator.peekBandwidthEstimate() * 1000);}

    /**
     * <p>Receive Bps estimate.
     * An approximation, for display only.
     *
     * @param now the current time
     * @return the smoothed receive transfer rate
     */
    public int getReceiveBps(long now) {
        synchronized (_inboundLock) {
            long duration = now - _receivePeriodBegin;
            if (duration >= 1000) {
                _receiveBps = (int)(0.9f*_receiveBps + 0.1f*(_receiveBytes * (1000f/duration)));
                _receiveBytes = 0;
                _receivePeriodBegin = now;
            }
            return _receiveBps;
        }
    }

    /**
     * <p>Increment consecutive failed sends.
     *
     * @return the consecutive failed send count after this increment
     */
    int incrementConsecutiveFailedSends() {
        synchronized(_outboundLock) {
            _consecutiveFailedSends++;
            return _consecutiveFailedSends;
        }
    }

    /**
     * <p>Time since the peer was last heard from or sent to fully.
     *
     * @return the time, in ms
     */
    public long getInactivityTime() {
        long now = _context.clock().now();
        long lastActivity = Math.max(_lastReceiveTime, _lastSendFullyTime);
        return now - lastActivity;
    }

    /**
     * <p>Decrement the remaining bytes in the current period's window,
     * returning true if the full size can be decremented, false if it
     * cannot.  If it is not decremented, the window size remaining is
     * not adjusted at all.
     * <p>
     * Caller should synch.
     *
     * @param state the message to allocate send-window space for
     * @param now current time in ms, recorded as the last send time when the
     *            allocation succeeds
     * @return true if the message's bytes were deducted from the send window,
     *         false if the concurrency limit or the remaining window blocked it
     */
    private boolean allocateSendingBytes(OutboundMessageState state, long now) {
        int messagePushCount = state.getPushCount();
        if (messagePushCount == 0 && _outboundMessages.size() > _concurrentMessagesAllowed) {
            _consecutiveRejections++;
            _context.statManager().addRateData("udp.rejectConcurrentActive", _outboundMessages.size(), _consecutiveRejections);
            return false;
        }
        final int sendRemaining = getSendWindowBytesRemaining();
        if (sendRemaining <= fragmentOverhead()) {return false;}

        int size = state.getSendSize(_sendWindowBytesRemaining);
        if (size > 0) {
            if (messagePushCount == 0) {
                _context.statManager().addRateData("udp.allowConcurrentActive", _outboundMessages.size(), _concurrentMessagesAllowed);
                if (_consecutiveRejections > 0) {
                    _context.statManager().addRateData("udp.rejectConcurrentSequence", _consecutiveRejections, _outboundMessages.size());
                }
                _consecutiveRejections = 0;
            }
            synchronized(_sendWindowBytesRemainingLock) {_sendWindowBytesRemaining -= size;}
            _lastSendTime = now;
            return true;
        } else {return false;}
    }

    /**
     * <p>
     * If we are serving as an introducer to them, this is the the tag that they can publish that,
     * when presented to us, will cause us to send a relay introduction to the current peer.
     * @param tag 1 to Integer.MAX_VALUE, or 0 if relaying disabled
     */
    void setWeRelayToThemAs(long tag) {_weRelayToThemAs = tag;}

    /**
     * <p>
     * If they have offered to serve as an introducer to us, this is the tag we can use to publish that fact.
     * @param tag 1 to Integer.MAX_VALUE, or 0 if relaying disabled
     */
    void setTheyRelayToUsAs(long tag) {_theyRelayToUsAs = tag;}

    /**
     * <p>Slow start threshold.
     * Stat in SST column, otherwise unused - candidate for removal.
     *
     * @return the slow start threshold
     */
    public int getSlowStartThreshold() {return _slowStartThreshold;}

    /**
     * <p>Concurrent sends count.
     * 2nd stat in CWND column, otherwise unused - candidate for removal.
     *
     * @return the concurrent sends count
     */
    public int getConcurrentSends() {
        synchronized(_outboundLock) {return _outboundMessages.size();}
    }

    /**
     * <p>Concurrent send window.
     * 3rd stat in CWND column, otherwise unused,
     * candidate for removal.
     *
     * @return the concurrent send window
     */
    public int getConcurrentSendWindow() {
        synchronized(_outboundLock) {return _concurrentMessagesAllowed;}
    }

    /**
     * <p>Records the peer's in-flight limit directly. The latency AIMD in
     * {@code locked_messageACKed} is what sets it in production; this exists so the
     * per-peer spread behind {@link #getAggregateStats(Collection)} index 7 can be
     * tested against known values instead of against whatever the AIMD leaves behind.
     *
     * @param count the in-flight limit, messages
     * @since 0.9.72+
     */
    void setConcurrentLimit(int count) {
        _concurrentMessagesAllowed = count;
    }

    /**
     * <p>Consecutive send rejections count.
     * 4th stat in CWND column, otherwise unused - candidate for removal.
     *
     * @return the consecutive send rejections count
     */
    public int getConsecutiveSendRejections() {
        synchronized(_outboundLock) {return _consecutiveRejections;}
    }

    /**
     * <p>Whether this is an inbound connection.
     *
     * @return true if we accepted this connection rather than dialling out
     */
    public boolean isInbound() {return _isInbound;}

    /**
     * <p>Whether the connection uses IPv6.
     *
     * @return whether the peer is using IPv6
     */
    public boolean isIPv6() {return _remoteIP.length == 16;}

    /**
     * <p>Last introducer time.
     *
     * @return the last time we used them as an introducer, or 0
     */
    long getIntroducerTime() {return _lastIntroducerTime;}

    /** <p>Record the last time we used them as an introducer. */
    void setIntroducerTime() {_lastIntroducerTime = _context.clock().now();}

    /**
     * <p>We received the message specified completely.
     *
     * @param messageId the message ID
     * @param bytes if less than or equal to zero, message is a duplicate.
     */
    void messageFullyReceived(Long messageId, int bytes) {
        long now = _context.clock().now();
        synchronized(_inboundLock) {
            if (bytes > 0) {
                _receiveBytes += bytes;
                _messagesReceived++;
            } else {_packetsReceivedDuplicate++;}

            long duration = now - _receivePeriodBegin;
            if (duration >= 1000) {
                _receiveBps = (int)(0.9f*_receiveBps + 0.1f*(_receiveBytes * (1000f/duration)));
                _receiveBytes = 0;
                _receivePeriodBegin = now;
            }
        }
        messagePartiallyReceived(now);
    }

    /**
     * <p>We received a partial message, or we want to send some acks.
     */
    void messagePartiallyReceived() {
        messagePartiallyReceived(_context.clock().now());
    }

    /**
     * <p>We received a partial message, or we want to send some acks.
     *
     * @param now the current time
     * @since 0.9.52
     */
    protected void messagePartiallyReceived(long now) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Expire partially received inbound messages, returning how many are still pending.
     * This should probably be fired periodically, in case a peer goes silent and we don't
     * try to send them any messages (and don't receive any messages from them either).
     *
     * @return the number of partially received inbound messages still pending
     */
    int expireInboundMessages() {
        int rv = 0;
        synchronized (_inboundLock) {
            for (Iterator<Map.Entry<Long, InboundMessageState>> iter = _inboundMessages.entrySet().iterator(); iter.hasNext(); ) {
                Map.Entry<Long, InboundMessageState> entry = iter.next();
                InboundMessageState state = entry.getValue();
                if (state.isExpired() || state.isComplete() || _dead) {
                    // Return pooled fragment buffers to the ByteCache; releaseResources() is idempotent
                    state.releaseResources();
                    iter.remove();
                } else {
                    rv++;
                }
            }
        }
        return rv;
    }

    /**
     * <p>Make room for one more partially-received inbound message. Expired and
     * complete entries go first, since they are dead weight that simply has not
     * been swept yet; only when none are left do we drop the live entry that has
     * been waiting longest, which under a fragment flood is the one least likely
     * ever to complete.
     * <p>
     * The caller must hold {@link #_inboundLock}.
     *
     * @param inbound the per-peer map of partial inbound messages
     * @return the evicted state, already released, or null if the map was empty
     * @since 0.9.72+
     */
    static InboundMessageState evictInboundMessage(
            ConcurrentMap<Long, InboundMessageState> inbound) {
        Map.Entry<Long, InboundMessageState> victim = null;
        long oldest = -1;
        for (Iterator<Map.Entry<Long, InboundMessageState>> iter = inbound.entrySet().iterator();
             iter.hasNext(); ) {
            Map.Entry<Long, InboundMessageState> entry = iter.next();
            InboundMessageState state = entry.getValue();
            if (state.isExpired() || state.isComplete()) {
                state.releaseResources();
                iter.remove();
                return state;
            }
            long lifetime = state.getLifetime();
            if (lifetime > oldest) {
                oldest = lifetime;
                victim = entry;
            }
        }
        if (victim == null)
            return null;
        InboundMessageState state = victim.getValue();
        state.releaseResources();
        inbound.remove(victim.getKey());
        return state;
    }

    /**
     * <p>Either they told us to back off, or we had to resend to get the data through.
     * Caller should synch on this.
     */
    private void congestionOccurred() {
        long now = _context.clock().now();
        if (!congestionCooldownElapsed(_lastCongestionOccurred, now, _rto)) {return;}
        _lastCongestionOccurred = now;
        // 1. Collapse window to POST_RTO_WINDOW_MTUS and cut ssthresh to BWE
        // 2. Retransmit up to half of the packets in flight (RFC 6298 section 5.4 and RFC 5681 section 4.3)
        // RTO is NOT doubled here — see nextCongestionRTO().
        int congestionAt = _sendWindowBytes.get();
        int oldsst = _slowStartThreshold;
        float bwe;
        // window and SST set in highestSeqNumAcked()
        if (_fastRetransmit.get()) {bwe = -1;} // for log below
        else {
            synchronized(_sendWindowBytesRemainingLock) {
                int mtus = POST_RTO_WINDOW_MTUS;
                _sendWindowBytes.set(PeerState2.MAX_MTU * mtus);
                bwe = _bwEstimator.getBandwidthEstimate(now);
                _slowStartThreshold = Math.max( (int)(bwe * _rtt), 2 * _mtu);
            }
        }

        int oldRto = _rto;
        _rto = nextCongestionRTO(_rto, _rtt, _rttDeviation, MIN_RTO, MAX_RTO);
        _retransmitTimer.set(now + _rto);
        if (_log.shouldInfo()) {
            _log.info("Outbound congestion with [" + _shortHash +
                      "] -> Collapsing the send window" +
                      (_fastRetransmit.get() ? " * Fast retransmit" :
                       " * Bandwidth estimate: " +
                       rateSegment(bwe * 1000)) +
                      "\n* RTO: " + oldRto + "ms to " + _rto + "ms" +
                      " * Window: " + congestionAt + " bytes to " + _sendWindowBytes.get() + " bytes" +
                      " * SST: " + oldsst + " bytes to " + _slowStartThreshold + " bytes");
        }
    }

    /**
     * <p>A transfer rate as a row writes it. The bandwidth estimate is a byte
     * rate, so the unit is {@code B/s}: the congestion row wrote {@code b/s}, and
     * a reader taking that as kilobits reads a send eight times slower than the
     * peer actually has.
     *
     * @param bytesPerSecond the rate, in bytes per second
     * @return the segment, with the unit the formatter leaves off
     * @since 0.9.72+
     */
    static String rateSegment(double bytesPerSecond) {
        return DataHelper.formatSize2Decimal((long) bytesPerSecond, false) + "B/s";
    }

    /**
     * <p>Compute the RTO to apply after a congestion signal.
     * <p>
     * Congestion must not inflate RTO. RFC 6298 §5.5 doubling applies to
     * retransmit-timer expiry, not every retransmit volley (which includes
     * fast retransmit). Doubling here under sustained loss drove avgRTO to
     * 33s while RTT stayed ~96ms — a death spiral that stalled each
     * retransmit for half a minute and collapsed CWIN. With a known RTT,
     * cap RTO at 4× the RFC 2988 estimate so historical inflation cannot
     * outlive fresh latency samples; without an RTT sample, leave the
     * current value unchanged (the RTT path in recalculateTimeouts()
     * remains the sole authority for growth).
     *
     * @param currentRTO current RTO in ms
     * @param rtt smoothed RTT in ms, or &lt;= 0 if unknown
     * @param rttDeviation RTT deviation in ms
     * @param minRTO floor in ms
     * @param maxRTO ceiling in ms
     * @return the RTO to store, clamped to [minRTO, maxRTO]
     * @since 0.9.71+
     */
    static int nextCongestionRTO(int currentRTO, int rtt, int rttDeviation, int minRTO, int maxRTO) {
        int clamped = Math.min(maxRTO, Math.max(minRTO, currentRTO));
        if (rtt <= 0) {return clamped;}
        // Floor applies only to the final result; applying minRTO to the
        // estimate before *4 would inflate the ceiling (e.g. 288→1000→4000).
        int ceiling = Math.min(maxRTO, (rtt + (rttDeviation << 2)) * 4);
        return Math.max(minRTO, Math.min(clamped, ceiling));
    }

    /**
     * <p>Whether enough time has elapsed since the last congestion response to
     * allow another one. Pure so the cooldown policy is unit-testable.
     * <p>
     * The cooldown is {@code max(rto, CONGESTION_COOLDOWN_MIN_MS)} so a low
     * RTO cannot shrink the gap to ~1s and collapse the window every second
     * under sustained loss.
     *
     * @param last congestion timestamp in ms, or 0 if never
     * @param now current time in ms
     * @param rto current RTO in ms
     * @return true if a new congestion response may proceed
     * @since 0.9.71+
     */
    static boolean congestionCooldownElapsed(long last, long now, int rto) {
        long cooldown = Math.max((long) rto, CONGESTION_COOLDOWN_MIN_MS);
        return now >= last + cooldown;
    }

    /**
     * <p>Whether send-window growth must be held because the path is unverified
     * (SSU2 connection migration). Pure so the freeze gate is unit-testable.
     *
     * @param now current time in ms
     * @param pathUnverifiedUntil freeze expiry in ms, or 0 if not frozen
     * @return true if window growth must not proceed
     * @since 0.9.71+
     */
    static boolean pathUnverifiedBlocksGrowth(long now, long pathUnverifiedUntil) {
        return pathUnverifiedUntil > 0 && now < pathUnverifiedUntil;
    }

    /**
     * <p>Compute the next concurrent-messages limit after an ACK, pure so the
     * AIMD tuning policy is unit-testable. Latency-based: additive increase
     * while RTT is healthy (backlog-aware, ramping faster far from the cap),
     * a soft *3/4 multiplicative decrease when RTT is well above target, a
     * modest bump when the RTT hysteresis zone still has queued messages, and
     * a hold otherwise. Retransmits ({@code numSends >= 2}) get a gentle /8
     * decrease to avoid grinding to the floor.
     *
     * @param numSends how many times the message was sent before the ACK
     * @param rtt the current smoothed RTT estimate (ms), or &lt;= 0 if unknown
     * @param current the current {@code _concurrentMessagesAllowed}
     * @param queued how many messages are currently in {@code _outboundQueue}
     * @param randomInt a uniform draw in [0, {@link #INIT_CONCURRENT_MSGS}); only
     *                  consumed when {@code rtt <= 0}, pass 0 otherwise
     * @return the new concurrent-message limit
     * @since 0.9.71+
     */
    static int nextConcurrentLimit(int numSends, int rtt, int current, int queued, int randomInt) {
        if (numSends >= 2) {
            // Retransmit — proportional decrease to avoid death spiral
            // /8 is gentle; avoids grinding from 64 to MIN in just a few retransmits
            int allow = current - Math.max(1, current / 8);
            if (allow < MIN_CONCURRENT_MSGS) {allow = MIN_CONCURRENT_MSGS;}
            return allow;
        }
        if (rtt <= 0) {
            // No RTT estimate yet — use conservative additive increase
            if (randomInt <= 0 && current < MAX_CONCURRENT_MSGS) {return current + 1;}
            return current;
        }
        if (rtt < TARGET_RTT) {
            // RTT below target — proportional additive increase
            // Ramp faster when far from max, slower near max (avoids oscillation)
            if (current < MAX_CONCURRENT_MSGS) {
                int headroom = MAX_CONCURRENT_MSGS - current;
                // Backlog-aware: if messages are queued, increase faster to drain
                int backlogBoost = Math.min(queued, 8);
                int increase = Math.max(1, (headroom + backlogBoost) / 16);
                return Math.min(MAX_CONCURRENT_MSGS, current + increase);
            }
            return current;
        }
        if (rtt >= TARGET_RTT * RTT_DECREASE_FACTOR) {
            // RTT well above target — soft multiplicative decrease
            // *3/4 instead of /2 to avoid death spirals from transient spikes
            int allow = (current * 3) / 4;
            if (allow < MIN_CONCURRENT_MSGS) {allow = MIN_CONCURRENT_MSGS;}
            return allow;
        }
        if (queued > 0) {
            // RTT in hysteresis zone but messages queued — modest increase to drain backlog
            if (current < MAX_CONCURRENT_MSGS) {
                return Math.min(MAX_CONCURRENT_MSGS, current + QUEUE_BACKPRESSURE_INCREASE);
            }
            return current;
        }
        // else: RTT in hysteresis zone, no queue — hold steady
        return current;
    }

    /**
     * <p>Whether an ACK should grow the send window. Classic slow-start /
     * congestion-avoidance split (RFC 5681): grow unconditionally while at or
     * below the slow-start threshold, otherwise grow probabilistically with
     * probability {@code bytesACKed / (2 * sendWindow)}. Pure so the growth
     * gate is unit-testable.
     *
     * @param sendWindow the current {@code _sendWindowBytes}
     * @param slowStartThreshold the current {@code _slowStartThreshold}
     * @param bytesACKed the byte count newly ACKed
     * @param randomFloat a uniform draw in [0, 1)
     * @return true if the window should grow by {@code bytesACKed}
     * @since 0.9.71+
     */
    static boolean shouldGrowSendWindow(int sendWindow, int slowStartThreshold, int bytesACKed, float randomFloat) {
        if (sendWindow <= slowStartThreshold) {return true;}
        float prob = ((float) bytesACKed) / ((float) (sendWindow << 1));
        float v = randomFloat;
        if (v < 0) {v = 0 - v;}
        return v <= prob;
    }

    /**
     * <p>We sent a message which was ACKed containing the given # of bytes.
     * Caller should synch on this.
     *
     * @param bytesACKed bytes newly confirmed by the ACK, added to the send window
     * @param maxPktSz full packet size of the ACKed message's first fragment,
     *                 including the block header and IP/UDP overhead
     * @param lifetime ms from the first send to this ACK, the RTT sample
     * @param numSends how many times the message was sent; below 2 the RTT, MTU
     *                 and congestion-window updates run
     * @param anyPending true if other sent messages are still unACKed; false clears
     *                   the retransmit timer and exits fast retransmit
     * @param anyQueued true if the outbound queue still holds messages, used to
     *                  decide whether to nudge the message fragments job
     */
    private void locked_messageACKed(int bytesACKed, int maxPktSz, long lifetime, int numSends, boolean anyPending, boolean anyQueued) {
        _consecutiveFailedSends = 0;
        // Latency-based AIMD for concurrent message limit
        int oldLimit = _concurrentMessagesAllowed;
        int queued = _outboundQueue.size();
        int randomInt = 0;
        if (numSends < 2 && _rtt <= 0) {
            // No RTT estimate yet — conservative additive increase gated by
            // a probabilistic draw in the extracted decision
            randomInt = _context.random().nextInt(INIT_CONCURRENT_MSGS);
        }
        _concurrentMessagesAllowed = nextConcurrentLimit(numSends, _rtt, _concurrentMessagesAllowed, queued, randomInt);
        if (numSends < 2 && _log.shouldDebug() && _concurrentMessagesAllowed != oldLimit) {
            _log.debug("Concurrent msg limit [" + _shortHash + "] " +
                       oldLimit + " -> " + _concurrentMessagesAllowed +
                       " (RTT: " + DataHelper.formatDuration(_rtt) + " * queued: " + queued + ")");
        }
        long now = _context.clock().now();
        int sendWindow = _sendWindowBytes.get();
        boolean grow = numSends < 2
                && !pathUnverifiedBlocksGrowth(now, _pathUnverifiedUntil)
                && shouldGrowSendWindow(sendWindow, _slowStartThreshold, bytesACKed, _context.random().nextFloat());
        if (grow) {
            _sendWindowBytes.addAndGet(bytesACKed);
            synchronized(_sendWindowBytesRemainingLock) {_sendWindowBytesRemaining += bytesACKed;}
        }
        _sendWindowBytes.updateAndGet(v -> Math.min(v, MAX_SEND_WINDOW_BYTES));
        _lastSendFullyTime = now;

        synchronized(_sendWindowBytesRemainingLock) {
            _sendWindowBytesRemaining += bytesACKed;
            if (_sendWindowBytesRemaining > _sendWindowBytes.get()) {_sendWindowBytesRemaining = _sendWindowBytes.get();}
        }

        if (numSends < 2) {
            // caller syncs
            recalculateTimeouts(lifetime);
            adjustMTU(maxPktSz, true);
        }

        if (!anyPending) {
            _retransmitTimer.set(0);
            exitFastRetransmit();
        } else {
            // any time new data gets acked, push out the timer
            long oldTimer = _retransmitTimer.get() - now;
            _retransmitTimer.set(now + getRTO());
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Packets acknowledged -> Pushing out the retransmit timer" +
                           "\n* Peer: [" + _shortHash + "]" +
                           "\n* Was: " + oldTimer + "ms * Now: " + (_retransmitTimer.get() - now) + "ms");
            }
        }
        if (anyPending || anyQueued) {_transport.getOMF().nudge();}
    }

    /**
     * <p>We sent a message which was ACKed containing the given # of bytes.
     * Takes the send-window lock and delegates to
     * {@link #locked_messageACKed(int, int, long, int, boolean, boolean)}.
     *
     * @param bytesACKed bytes newly confirmed by the ACK
     * @param maxPktSz full packet size of the ACKed message's first fragment
     * @param lifetime ms from the first send to this ACK, the RTT sample
     * @param numSends how many times the message was sent
     * @param anyPending true if other sent messages are still unACKed
     * @param anyQueued true if the outbound queue still holds messages
     */
    private void messageACKed(int bytesACKed, int maxPktSz, long lifetime, int numSends, boolean anyPending, boolean anyQueued) {
        synchronized(_sendWindowBytesRemainingLock) {
            locked_messageACKed(bytesACKed, maxPktSz, lifetime, numSends, anyPending, anyQueued);
            _bwEstimator.addSample(bytesACKed);
        }
        if (numSends >= 2 && _log.shouldDebug()) {
            _log.debug(ackedAfterRetransmitRow(shortRouterTag(), numSends, lifetime,
                                               bytesACKed));
        }
    }

    /**
     * <p>The row for a message the peer acknowledged only after more than one send -
     * one row per retransmitted message, at debug.
     * <p>The lifetime is the whole round trip across every send and the size is what
     * the peer acknowledged, so the row says what the retransmit cost rather than only
     * that it happened.
     *
     * @param routerTag the peer, in its bracketed hash form
     * @param numSends times the message was sent before the ACK, always two or more
     * @param lifetime how long the message lived from its first send to its ACK, in ms
     * @param bytesACKed size of the message the peer acknowledged, in bytes
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String ackedAfterRetransmitRow(String routerTag, int numSends, long lifetime,
                                          int bytesACKed) {
        return Log.packRow(routerTag + " -> ACKed after " + numSends + " sends",
                           "Lifetime: " + DataHelper.formatDuration(lifetime),
                           "Size: " + bytesACKed + " bytes");
    }

    /** <p>This is the value specified in RFC 2988. */
    private static final float RTT_DAMPENING = 0.125f;

    /**
     * <p>Adjust the tcp-esque timeouts.
     * Caller should synch on this.
     *
     * @param lifetime network RTT — time from first send to ACK (excludes queue time)
     */
    private void recalculateTimeouts(long lifetime) {
        if (_rtt <= 0) {
            // first measurement
            _rtt = (int) lifetime;
            _rttDeviation = _rtt /  2;
        } else {
            // the rttDev calculation matches that recommended in RFC 2988 (beta = 1/4)
            _rttDeviation = (int)((0.75 * _rttDeviation) + (0.25 * Math.abs(lifetime - _rtt)));
            _rtt = (int)((_rtt * (1.0f - RTT_DAMPENING)) + (RTT_DAMPENING * lifetime));
        }
        // K = 4
        _rto = Math.min(MAX_RTO, Math.max(MIN_RTO, _rtt + (_rttDeviation<<2)));
    }

    /**
     * <p>Whether a near-lossless transmission history warrants probing a larger MTU.
     * Requires a successful send on a link with an observed retransmit ratio under
     * 10%. Pure so the MTU tuning policy is unit-testable.
     *
     * @param success whether the triggering send completed without retransmit
     * @param packetsTransmitted the value of {@code _packetsTransmitted}
     * @param packetsRetransmitted the value of {@code _packetsRetransmitted}
     * @return true if the MTU should be considered for an increase
     * @since 0.9.71+
     */
    static boolean wantLargerMTU(boolean success, int packetsTransmitted, int packetsRetransmitted) {
        // heuristic to allow fairly lossy links to use large MTUs
        return success && (float) packetsRetransmitted / (float) packetsTransmitted < 0.10f;
    }

    /**
     * <p>Whether a larger MTU is eligible after a clean transmission. Requires the
     * probe packet to have credibly hit the current MTU ceiling, and, after any
     * prior decrease, a probabilistic gate (increasingly likely to allow the
     * probe the longer the link has stayed healthy). Pure so the eligibility
     * policy is unit-testable without the router RNG.
     *
     * @param mtu the value of {@code _mtu}
     * @param largeMTU the value of {@code _largeMTU}
     * @param maxPktSz the size of the ACKed maximum-size packet
     * @param mtuDecreases the value of {@code _mtuDecreases}
     * @param randomInt the uniform draw in [0, mtuDecreases), consumed only when
     *                  {@code mtuDecreases > 1}; pass 0 otherwise
     * @return true if the MTU may be increased
     * @since 0.9.71+
     */
    static boolean mtuIncreaseEligible(int mtu, int largeMTU, int maxPktSz, int mtuDecreases, int randomInt) {
        // we only increase if the size was close to the limit
        return mtu < largeMTU && maxPktSz > mtu - (MTU_STEP * 2) &&
               (mtuDecreases <= 1 || randomInt <= 0);
    }

    /**
     * <p>Whether the MTU should be reduced after a lossy transmission. Requires a
     * packet that credibly hit the current ceiling. Pure so the eligibility
     * policy is unit-testable.
     *
     * @param mtu the value of {@code _mtu}
     * @param minMTU the value of {@code _minMTU}
     * @param maxPktSz the size of the retransmitted maximum-size packet
     * @return true if the MTU may be decreased
     * @since 0.9.71+
     */
    static boolean mtuDecreaseEligible(int mtu, int minMTU, int maxPktSz) {
        return mtu > minMTU && maxPktSz > mtu - (MTU_STEP * 4);
    }

    /**
     * <p>The MTU ceiling a session starts with, from the reading taken for the
     * interface it goes out on.
     * <p>A reading of zero means there was no reading to take - no interface
     * carries the local address, the OS or JVM does not report an MTU, or
     * enumerating the interfaces failed. Kept as the ceiling it stops the session
     * ever outgrowing the floor it starts at: an increase is only eligible below
     * the ceiling, and {@link #setHisMTU(int)} returns as soon as the peer's own
     * MTU reaches it, so the peer's MTU is ignored for the life of the session.
     * Fall back instead to the largest size this transport uses for the family,
     * which is what the peer's own advertisement and {@link #adjustMTU} then
     * reduce.
     * <p>A reading above that maximum is taken down to it: {@link #LARGE_MTU} and
     * {@link #MAX_IPV6_MTU} are the sizes the packet padding and the ACK
     * allowances are sized for.
     *
     * @param interfaceMtu MTU of the interface the session goes out on, 0 or less
     *                     if it could not be read
     * @param ipv6 whether the session goes out over IPv6
     * @return the ceiling in bytes, never below {@link PeerState2#MIN_MTU}
     * @since 0.9.72+
     */
    static int largeMTU(int interfaceMtu, boolean ipv6) {
        int ceiling = ipv6 ? MAX_IPV6_MTU : LARGE_MTU;
        return interfaceMtu >= PeerState2.MIN_MTU ? Math.min(interfaceMtu, ceiling) : ceiling;
    }

    /**
     * <p>Adjust upward if a large packet was successfully sent without retransmission.
     * Adjust downward if a packet was retransmitted.
     * <p>
     * Caller should synch on this.
     *
     * @param maxPktSz the largest packet that was sent
     * @param success was it sent successfully?
     */
    private void adjustMTU(int maxPktSz, boolean success) {
        if (_packetsTransmitted > 0) {
            if (wantLargerMTU(success, _packetsTransmitted, _packetsRetransmitted)) {
                int randomInt = 0;
                if (_mtu < _largeMTU && maxPktSz > _mtu - (MTU_STEP * 2) && _mtuDecreases > 1) {
                    randomInt = _context.random().nextInt(_mtuDecreases);
                }
                if (mtuIncreaseEligible(_mtu, _largeMTU, maxPktSz, _mtuDecreases, randomInt)) {
                    _mtu = Math.min(_mtu + MTU_STEP, _largeMTU);
                    _mtuIncreases++;
                    _mtuDecreases = 0;
                    _context.statManager().addRateData("udp.mtuIncrease", _mtuIncreases);
                    if (_log.shouldDebug()) {
                        _log.debug("Increased MTU after " + maxPktSz + " byte packet acked on " + this);
                    }
                }
            } else {
                if (mtuDecreaseEligible(_mtu, _minMTU, maxPktSz)) {
                    _mtu = Math.max(_mtu - MTU_STEP, _minMTU);
                    _mtuDecreases++;
                    _mtuIncreases = 0;
                    _context.statManager().addRateData("udp.mtuDecrease", _mtuDecreases);
                    if (_log.shouldDebug()) {
                        _log.debug("Decreased MTU after retransmitting a " + maxPktSz + " byte packet on " + this);
                    }
                }
            }
        }
    }

    /**
     * <p>Remote peer's MTU.
     *
     * @param mtu the MTU to set
     * @since 0.9.2
     */
    void setHisMTU(int mtu) {
        synchronized (_outboundLock) {
            if (mtu <= _minMTU || mtu >= _largeMTU) {return;}
            if (mtu < _largeMTU) {_largeMTU = mtu;}
            if (mtu < _mtu) {_mtu = mtu;}
        }
    }

    /**
     * <p>Drop back to the minimum MTU because the path to this peer changed. The
     * probing that raised it measured the old path, so its result says nothing
     * about the new one. Under {@code _outboundLock}, the monitor every other
     * MTU change takes, or a concurrent probe can overwrite this one.
     *
     * @since 0.9.72+
     */
    void resetMTU() {
        synchronized (_outboundLock) {
            _mtu = _minMTU;
        }
    }

    /**
     * <p>Handle a message retransmission.
     *
     * @param packets the number of packets retransmitted
     * @param maxPktSz the maximum packet size
     */
    void messageRetransmitted(int packets, int maxPktSz) {
        synchronized(_outboundLock) {
            _context.statManager().addRateData("udp.congestionOccurred", _sendWindowBytes.get());
            _context.statManager().addRateData("udp.congestedRTO", _rto, _rttDeviation);
            _packetsRetransmitted += packets;
            congestionOccurred();
            adjustMTU(maxPktSz, false);
            reportLossRatio();
        }
    }

    /**
     * <p>Record that packets were transmitted.
     *
     * @param packets the number of packets just handed to the transport, not bytes
     */
    void packetsTransmitted(int packets) {
        synchronized(_outboundLock) {
            _packetsTransmitted += packets;
            reportLossRatio();
        }
    }

        /**
         * <p>Report the current retransmit ratio to the profile when it crosses a 5% bucket
         * boundary since the last report. Bucketing keeps profile writes to at most one
         * per bucket change per connection.
         * <p>
         * No report until the connection has transmitted at least
         * {@link ProfileOrganizer#PROP_LOSSY_MIN_PACKETS} packets, so the ratio is only
         * ever based on a meaningful sample. The bucket is not advanced in that case, so
         * the first bucket change after the minimum is reached still fires.
         * <p>
         * Caller must hold _outboundLock.
         *
         * @since 0.9.71+
         */
    private void reportLossRatio() {
        if (_packetsTransmitted < _lossyMinPackets) return;
        int bucket = (int) ((_packetsRetransmitted * 20L) / _packetsTransmitted);
        if (bucket != _lastReportedLossBucket) {
            _lastReportedLossBucket = bucket;
            _context.profileManager().peerLossEvent(_remotePeer,
                                                    (float) _packetsRetransmitted / (float) _packetsTransmitted);
        }
    }

    /**
     * <p>Round trip time.
     *
     * @return the RTT in ms
     */
    public int getRTT() {return _rtt;}
    /**
     * <p>Retransmission timeout.
     * <p>
     * Clamped to the current [MIN_RTO, MAX_RTO] so a peer that inflated
     * before the Tuner cut the ceiling is not stuck on a stale high RTO.
     *
     * @return the RTO in ms
     */
    public int getRTO() {return effectiveRTO(_rto, MIN_RTO, MAX_RTO);}

    /**
     * <p>Clamp a raw RTO estimate into the active [minRto, maxRto] window.
     * <p>
     * Extracted from {@link #getRTO} so telemetry can report the value a
     * packet actually waits under — raw estimates can sit outside the window
     * (set at INIT_RTO, then re-clamped only on the next RTT sample) and
     * would otherwise make the effective-vs-raw comparison untestable.
     *
     * @param rto the raw retransmission timeout estimate
     * @param minRto lower bound in ms
     * @param maxRto upper bound in ms; if below minRto it is ignored
     * @return the effective RTO in ms, within [minRto, maxRto]
     * @since 0.9.71+
     */
    public static int effectiveRTO(int rto, int minRto, int maxRto) {
        if (maxRto < minRto) { return rto < minRto ? minRto : rto; }
        return Math.min(maxRto, Math.max(minRto, rto));
    }
    /**
     * <p>I2NP messages sent - does not include duplicates.
     * As of 0.9.24, incremented when bandwidth is allocated just before sending, not when acked.
     *
     * @return the messages sent count
     */
    public int getMessagesSent() {
       synchronized(_outboundLock) {return _messagesSent.get();}
     }

    /**
     * <p>I2NP messages received.
     * As of 0.9.24, does not include duplicates.
     *
     * @return the messages received count
     */
    public int getMessagesReceived() {
        synchronized (_inboundLock) {return _messagesReceived;}
    }

    /**
     * <p>Packets transmitted count.
     *
     * @return how many packets have been handed to the transport for this peer
     */
    public int getPacketsTransmitted() {
        synchronized (_outboundLock) {return _packetsTransmitted;}
    }

    /**
     * <p>Packets retransmitted count.
     *
     * @return how many packets had to be sent again after loss or congestion
     */
    public int getPacketsRetransmitted() {
        synchronized (_outboundLock) {return _packetsRetransmitted;}
    }

    /**
     * <p>Packets received duplicate count.
     *
     * @return how many packets from this peer repeated data we had already stored
     */
    public int getPacketsReceivedDuplicate() {
        synchronized (_inboundLock) {return _packetsReceivedDuplicate;}
    }

    /** <p>Receive MTU change shown in the log. */
    private static final int MTU_RCV_DISPLAY_THRESHOLD = 20;
    /** <p>IPv4 packet overhead in bytes (IP + UDP + MAC + IV, 60). */
    private static final int OVERHEAD_SIZE = PacketBuilder2.IP_HEADER_SIZE + PacketBuilder2.UDP_HEADER_SIZE +
                                             UDPPacket.MAC_SIZE + UDPPacket.IV_SIZE;
    /** <p>IPv6 packet overhead in bytes (IP + UDP + MAC + IV, 80). */
    private static final int IPV6_OVERHEAD_SIZE = PacketBuilder2.IPV6_HEADER_SIZE + PacketBuilder2.UDP_HEADER_SIZE +
                                                  UDPPacket.MAC_SIZE + UDPPacket.IV_SIZE;

    /**
     * <p>Record a received packet.
     *
     * @param size not including IP header, UDP header, MAC or IV
     */
    void packetReceived(int size) {
        synchronized(_inboundLock) {
            _packetsReceived++;
            // SSU2 overhead header + MAC == SSU overhead IV + MAC
            if (_remoteIP.length == 4) {size += OVERHEAD_SIZE;}
            else {size += IPV6_OVERHEAD_SIZE;}
            if (size <= _minMTU) {
                _consecutiveSmall++;
                if (_consecutiveSmall >= MTU_RCV_DISPLAY_THRESHOLD) {_mtuReceive = _minMTU;}
            } else {
                _consecutiveSmall = 0;
                if (size > _mtuReceive) {_mtuReceive = size;}
            }
        }
    }

    /**
     * <p>Hold send-window growth while the path is unverified (SSU2 connection
     * migration, {@code limitSending}). Freezes growth only for a short window;
     * does not collapse CWIN or adjust RTO. Migration is a path change, not
     * congestion, and a full collapse thrashes multi-homed peers.
     * Growth resumes via {@link #pathVerified} or when the freeze expires.
     * @since 0.9.71+
     */
    void pathUnverified() {
        long now = _context.clock().now();
        _pathUnverifiedUntil = now + PATH_UNVERIFIED_FREEZE_MS;
        _context.statManager().addRateData("udp.pathUnverified", _sendWindowBytes.get());
    }

    /**
     * <p>Clear the path-unverified growth freeze (migration completed, failed,
     * or cancelled — the current path is again the verified one).
     * @since 0.9.71+
     */
    void pathVerified() {
        _pathUnverifiedUntil = 0;
    }

    /**
     * <p>Remote host ID.
     *
     * @return non-null
     */
    public RemoteHostId getRemoteHostId() {return _remoteHostId;}

    /**
     * <p>Add an outbound message state to the queue.
     *
     * @param state the outbound message state to add
     */
    void add(OutboundMessageState state) {
        synchronized (_outboundLock) {
            if (_dead) {
                _transport.failed(state, false);
                return;
            }
            if (state.getPeer() != this) {
                if (_log.shouldWarn()) _log.warn("[SSU] Received an outbound message state -> Not ours" +
                                                 "\n* " + toShortString());
                _transport.failed(state, false);
                return;
            }

            boolean fail;
            fail = !_outboundQueue.offer(state);
            state.setSeqNum(_nextSequenceNumber++);

            if (fail) {
                // The drop is the only direct evidence that this peer's queue cap was
                // reached, and the Tuner rule that owns that cap needs it.
                int queued = _outboundQueue.size();
                _context.statManager().addRateData(STAT_OUTBOUND_QUEUE_FULL, queued);
                if (_log.shouldInfo()) {
                    _log.info("[SSU] Outbound queue full -> Dropping the message" +
                              "\n* Queue: " + queued + " messages * " + toShortString());
                }
                _transport.failed(state, false);
            }
        }
    }

    /** <p>Drop all outbound messages. */
    void dropOutbound() {
        _dead = true;
        List<OutboundMessageState> tempList;
        synchronized (_outboundLock) {
            tempList = new ArrayList<>(_outboundMessages);
            _outboundMessages.clear();
        }
        synchronized (_outboundQueue) {_outboundQueue.drainTo(tempList);}
        for (OutboundMessageState oms : tempList) {_transport.failed(oms, false);}
        // so the ACKSender will drop this peer from its queue
        _wantACKSendSince = 0;
    }

    /**
     * <p>Outbound message count.
     *
     * @return number of active outbound messages remaining (unsynchronized)
     */
    public int getOutboundMessageCount() {
        if (_dead) return 0;
        return _outboundMessages.size() + _outboundQueue.size();
    }

    /**
     * <p>How long the oldest message already being sent to this peer has been
     * waiting, as cached by the most recent build pass.
     * <p>Not a live scan: the value is refreshed by {@code finishAndAllocate()},
     * and it covers messages that have started, not ones still waiting in the
     * queue for their turn. Read for the severe-latency report, where a peer
     * backed up for a minute is the finding even from a sample one build pass
     * old, and a full scan of both outbound maps on every slow send is not.
     *
     * @return the oldest wait in ms, 0 when nothing has started or nothing is queued
     * @since 0.9.72+
     */
    long getOldestOutboundLifetime() {
        return _dead ? 0 : _cachedOldestLifetime;
    }

    /**
     * <p>May disconnect to true.
     * @since 0.9.24
     */
    public void setMayDisconnect() {_mayDisconnect = true;}

    /**
     * <p>Whether we may disconnect.
     *
     * @return true if we may disconnect
     * @since 0.9.24
     */
    public boolean getMayDisconnect() {return _mayDisconnect;}

    /**
     * <p>Uses cached oldest lifetime from the most recent finishAndAllocate() pass.
     * <p>No lock: every value read here is a volatile field or an atomic, and the
     * window lock this used to hold is the one the ACK path takes to grow the
     * window, so a delay decision on the pusher was queueing behind it.
     *
     * @param now what time it is now
     * @return how long to wait before sending, or Integer.MAX_VALUE if we have nothing to send.
     *         If ready now, will return 0.
     * @since 0.9.48
     */
    int getNextDelay(long now) {
        if (_dead) return Integer.MAX_VALUE;
        if (_retransmitTimer.get() > 0) {
            return Math.max(0, (int)(_retransmitTimer.get() - now));
        }
        long oldestLifetime = _cachedOldestLifetime;
        if (oldestLifetime > MAX_MESSAGE_LIFETIME) {
            return 0;
        }
        if (oldestLifetime > BACKOFF_START_LIFETIME) {
            long backoffMs = Math.min(oldestLifetime - BACKOFF_START_LIFETIME, 500);
            return (int) backoffMs;
        }
        return Integer.MAX_VALUE;
    }

    /**
     * <p>Whether the peer is dead or its outbound queue is backlogged.
     *
     * @return true if the peer is dead or its outbound queue is full
     * @since 0.9.3
     */
    public boolean isBacklogged() {return _dead || _outboundQueue.isBacklogged();}

    /**
     * <p>Always leave room for this many explicit acks.
     * Only for data packets. Does not affect ack-only packets.
     * This directly affects data packet overhead, adjust with care.
     */
    private static final int MIN_EXPLICIT_ACKS = 3;
    /** <p>This is room for three explicit acks or two partial acks or one of each = 13. */
    private static final int MIN_ACK_SIZE = 1 + (4 * MIN_EXPLICIT_ACKS);

    /**
     * <p>How much payload data can we shove in there?
     * <p>The SSU2 subclass overrides this with the SSU2 fragment block sizes.
     *
     * @return MTU - 73 (IPv4), MTU - 93 (IPv6)
     */
    int fragmentSize() {
        // 20 + 8 + 16 + 16 = 60, plus 1 + (4 * 3) = 13 for the ack allowance = 73 (IPv4)
        // 40 + 8 + 16 + 16 = 80, plus 13 for the ack allowance = 93 (IPv6)
        return _mtu - (_remoteIP.length == 4 ? PacketBuilder2.MIN_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD) - MIN_ACK_SIZE;
    }

    /**
     * <p>Packet overhead plus room for acks.
     * <p>The SSU2 subclass overrides this with the SSU2 fragment block sizes.
     *
     * @return 73 (IPv4), 93 (IPv6)
     * @since 0.9.49
     */
    int fragmentOverhead() {
        // 20 + 8 + 16 + 16 = 60, plus 1 + (4 * 3) = 13 for the ack allowance = 73 (IPv4)
        // 40 + 8 + 16 + 16 = 80, plus 13 for the ack allowance = 93 (IPv6)
        return (_remoteIP.length == 4 ? PacketBuilder2.MIN_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD) + MIN_ACK_SIZE;
    }

    /**
     * <p>Locks this.
     *
     * @param state the message to allocate send-window space for
     * @param now current time in ms, used to throttle the rejection log
     * @return true if send-window space was allocated for the message, false if
     *         it was rejected and counted in udp.sendRejected
     */
    private boolean locked_shouldSend(OutboundMessageState state, long now) {
        if (allocateSendingBytes(state, now)) {
            if (state.getPushCount() == 0) {_messagesSent.incrementAndGet();}
            return true;
        } else {
            _context.statManager().addRateData("udp.sendRejected", state.getPushCount());
            if (_log.shouldDebug() && now - _lastRejectionLogTime > REJECTION_LOG_INTERVAL) {
                _lastRejectionLogTime = now;
                _log.debug("Allocation for [" + _shortHash + "] rejected -> Window too small"
                          + "\n* Window: " + getSendWindowBytes() + " bytes"
                          + " * Available: " + getSendWindowBytesRemaining() + " bytes"
                          + "\n* Message (MsgID " + state.getMessageId() + ')' + state);
            }
            return false;
        }
    }

    /**
     * <p>Compute the bytes newly confirmed by one incoming ACK for a single
     * message: the full previously-unacked size when the message just became
     * complete, otherwise only the delta newly covered by this ACK. Pure so
     * the partial-ACK byte accounting is unit-testable.
     *
     * @param unackedBefore the message's unacked byte count before this ACK
     * @param complete whether this ACK completed the message
     * @param unackedAfter the message's unacked byte count after this ACK
     * @return the byte count to credit toward the send window
     * @since 0.9.71+
     */
    static int newlyAckedBytes(int unackedBefore, boolean complete, int unackedAfter) {
        if (complete) {return unackedBefore;}
        return unackedBefore - unackedAfter;
    }

    /**
     * <p>An ACK of a fragment was received.
     * <p>
     * SSU 2 only.
     *
     * @param f the SSU2 fragment whose acknowledgement has arrived
     * @return true if this fragment of the message was acked for the first time
     */
    protected boolean acked(PacketBuilder2.Fragment f) {
        if (_dead) {return false;}

        final OutboundMessageState state = f.state;
        boolean isComplete;
        int ackedSize;
        synchronized(state) {
            int unackedBefore = state.getUnackedSize();
            if (unackedBefore <= 0) {return false;}
            isComplete = state.acked(f.num);
            ackedSize = newlyAckedBytes(unackedBefore, isComplete, state.getUnackedSize());
        }
        if (ackedSize <= 0) {return false;}
        boolean anyPending;
        synchronized (_outboundLock) {
            if (isComplete) {
                if (!_outboundMessages.remove(state)) {
                    // shouldn't happen except on race
                    if (_log.shouldDebug())
                        _log.debug("Received ACK of MsgID " + state.getMessageId() +
                                   " -> Not in the outbound set * Router: [" + _shortHash + ']');
                    return false;
                }
            }
            anyPending = !_outboundMessages.isEmpty();
        }

        int numSends = state.getMaxSends();
        _context.statManager().addRateData("udp.partialACKReceived", 1);
        long lifetime = state.getLifetime();
        // Use sendLifetime (first send → ACK) for RTT, not total lifetime (includes queue time)
        long sendLifetime = state.getSendLifetime();
        if (isComplete) {
            _context.statManager().addRateData("udp.sendConfirmTime", lifetime);
            if (state.getFragmentCount() > 1) {
                _context.statManager().addRateData("udp.sendConfirmFragments", state.getFragmentCount());
            }
            _context.statManager().addRateData("udp.sendConfirmVolley", numSends);
            _transport.succeeded(state);
            if (_log.shouldDebug()) {
                if (state.getFragmentCount() > 1) {
                    _log.debug("Received ACK of MsgID " + state.getMessageId() + " from [" +
                               _shortHash + "] -> Complete" +
                               "\n* Newly ACKed: " + ackedSize + " bytes * Fragments: " + state.getFragmentCount() +
                               " * Volleys: " + numSends + " * Since queued: " +
                               DataHelper.formatDuration(lifetime));
                } else {
                    _log.debug("Received ACK of MsgID " + state.getMessageId() + " from [" +
                               _shortHash + "] -> Complete * Since queued: " +
                               DataHelper.formatDuration(lifetime) + " * Volleys: " + numSends);
                }
            }
        } else {
            if (_log.shouldDebug()) {
                _log.debug("Received partial ACK of MsgID " + state.getMessageId() + " from ["
                      + _shortHash + "] -> Newly ACKed: " + ackedSize + " bytes"
                      + "\n* Fragment: " + f.num + " * UnACKed: " + state.getUnackedFragments() +
                      " of " + state.getFragmentCount() + " fragments * Volleys: " + numSends +
                      " * Since queued: " + DataHelper.formatDuration(lifetime));
            }
        }
        state.clearNACKs();
        boolean anyQueued;
        if (anyPending) {anyQueued = false;} // locked_messageACKed will nudge()
        else {
            synchronized (_outboundQueue) {anyQueued = !_outboundQueue.isEmpty();}
        }
        // This adjusts the rtt / rto / window etc
        int maxPktSz = state.fragmentSize(0) +
                       SSU2Payload.BLOCK_HEADER_SIZE +
                       (isIPv6() ? PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_DATA_PACKET_OVERHEAD);
        messageACKed(ackedSize, maxPktSz, sendLifetime, numSends, anyPending, anyQueued);
        return true;
    }

    /**
     * <p>Fast-retransmit progression as a function of the NACK count for a single
     * message. Threshold {@link #FAST_RTX_ACKS}: the first exactly-threshold
     * NACK starts fast retransmit (recovery begins, SST/cwnd set per RFC 5681
     * sec. 3.2 #2/#3); subsequent NACKs continue it (cwnd inflate per #4).
     * Below threshold there is no action. Pure so the recovery cascade is
     * unit-testable without router state.
     *
     * @param nacks the incremented NACK count for the message
     * @return NONE, START, or CONTINUE
     * @since 0.9.71+
     */
    static FastRtxMode fastRtxMode(int nacks) {
        if (nacks == FAST_RTX_ACKS) {return FastRtxMode.START;}
        if (nacks > FAST_RTX_ACKS) {return FastRtxMode.CONTINUE;}
        return FastRtxMode.NONE;
    }

    /**
     * <p>Enter or leave fast retransmit mode, and adjust SST and window variables accordingly.
     * See RFC 5681 sec. 2.4.
     *
     * @param highest the highest sequence number that was acked
     * @return true if we have something to fast-retransmit
     * @since 0.9.49
     */
    boolean highestSeqNumAcked(long highest) {
        boolean rv = false;
        boolean startFast = false;
        boolean continueFast = false;
        synchronized(_outboundLock) {
            for (Iterator<OutboundMessageState> iter = _outboundMessages.iterator(); iter.hasNext(); ) {
                OutboundMessageState state = iter.next();
                long sn = state.getSeqNum();
                if (sn >= highest) {
                    _outboundMessages.releaseCurrentThreadIterator();
                    break;
                }
                if (sn < highest) {
                    // This will also increment NACKs for a state that was just partially acked... ok?
                    int nacks = state.incrementNACKs();
                    switch (fastRtxMode(nacks)) {
                        case START:
                            startFast = true;
                            rv = true;
                            break;
                        case CONTINUE:
                            continueFast = true;
                            rv = true;
                            break;
                        default:
                            break;
                    }
                    if (_log.shouldDebug()) {_log.debug("Message NACKed: " + state);}
                }
            }
            if (rv) {
                // Set the variables for fast retransmit - timer will be reset below
                _fastRetransmit.set(true);
                // Caller (IMF) will wakeup OMF
                if (continueFast) {
                  // RFC 5681 sec. 3.2 #4 increase cwnd
                    synchronized(_sendWindowBytesRemainingLock) {
                        _sendWindowBytes.addAndGet(_mtu);
                        _sendWindowBytesRemaining += _mtu;
                    }
                    if (_log.shouldDebug()) {_log.debug("Continue fast restransmit, inflated window: " + this);}
                } else if (startFast) {
                   // RFC 5681 sec. 3.2 #2 set SST (equation 4)
                   // But use W+ BWE instead
                    synchronized(_sendWindowBytesRemainingLock) {
                        float bwe = _bwEstimator.getBandwidthEstimate();
                        _slowStartThreshold = Math.max((int)(bwe * _rtt), 2 * _mtu);
                        // RFC 5681 sec. 3.2 #3 set cwnd
                        _sendWindowBytes.set(_slowStartThreshold + (3 * _mtu));
                        _sendWindowBytesRemaining = _sendWindowBytes.get();
                    }
                    if (_log.shouldDebug()) {_log.debug("Start of fast restransmit, inflated window: " + this);}
                }
            } else {exitFastRetransmit();}
        }
        if (rv) {
            synchronized(this) {_retransmitTimer.set(_context.clock().now());}
        }
        return rv;
    }

    /**
     * <p>
     * Leave fast retransmit mode if we were in it, and adjust SST and window variables accordingly.
     * See RFC 5681 sec. 2.4.
     *
     * @since 0.9.49
     */
    private void exitFastRetransmit() {
        if (_fastRetransmit.compareAndSet(true, false)) {
            // RFC 5681 sec. 2.4 #6 deflate the window
            synchronized (_sendWindowBytesRemainingLock) {
                _sendWindowBytes.set(_slowStartThreshold);
                _sendWindowBytesRemaining = _sendWindowBytes.get();
            }
            if (_log.shouldDebug()) {
                _log.debug("End of fast restransmit, deflated window: " + this);
            }
        }
    }

    /**
     * <p>SSU 2 only.
     *
     * @return whether request immediate ack
     * @since 0.9.56
     */
    protected boolean shouldRequestImmediateAck() {
        synchronized(_sendWindowBytesRemainingLock) {
            return _sendWindowBytesRemaining < _sendWindowBytes.get() / 3;
        }
    }

    /**
     * <p>Transfer the basic activity/state from the old peer to the current peer
     * when a session is re-established with the same router.
     *
     * @param oldPeer non-null
     */
    void loadFrom(PeerState oldPeer) {
        _rto = oldPeer._rto;
        _rtt = oldPeer._rtt;
        _rttDeviation = oldPeer._rttDeviation;
        _slowStartThreshold = oldPeer._slowStartThreshold;
        _sendWindowBytes.set(oldPeer._sendWindowBytes.get());
        oldPeer._dead = true;

        Map<Long, InboundMessageState> msgs = new HashMap<>();
        synchronized (oldPeer._inboundLock) {
            msgs.putAll(oldPeer._inboundMessages);
            oldPeer._inboundMessages.clear();
        }
        if (!_dead) { synchronized (_inboundLock) {_inboundMessages.putAll(msgs);} }
        msgs.clear();

        List<OutboundMessageState> tmp2 = new ArrayList<>();
        synchronized (oldPeer._outboundLock) {
            tmp2.addAll(oldPeer._outboundMessages);
            oldPeer._outboundMessages.clear();
        }
        if (!_dead) { synchronized (_outboundLock) {_outboundMessages.addAll(tmp2);} }
    }

    /**
     * <p>Convenience for OutboundMessageState so it can fail itself.
     *
     * @return the UDPTransport this peer state belongs to
     * @since 0.9.3
     */
    UDPTransport getTransport() {return _transport;}

    /**
     * <p>The peer's hash alone, in the bracketed six-character base64 form the
     * console log linkifier parses. For a row that only has to say which peer it
     * is about: the stats block {@link #toString()} appends runs to six
     * continuation lines, which is more than the row it is attached to when that
     * row is emitted once per packet.
     *
     * @return the peer's hash in brackets, never null
     * @since 0.9.72+
     */
    String shortRouterTag() {
        return "[" + _shortHash + "]";
    }

    /**
     * <p>Compact peer identifier for log output: the peer as key-value segments -
     * hash, address and direction. No stats, and one line, so a caller
     * can put it after an arrow or a {@code " * "} and not start a paragraph.
     * <p>Every part carries its key. The row used to read {@code Router [hBwvos] *
     * Address: 101.200.181.47:11948 * SSU2 outbound} - 485 of these on a live router
     * in 9h52m - where "Router" was a label with no colon and the last segment was two
     * bare words with no label at all, so the reader had to know that SSU2 is a
     * transport and outbound is a direction before the line said anything.
     * <p>The transport is not one of the segments. A peer state's version is fixed by
     * its class, and the SSU2 form is the only one this transport ever establishes, so
     * {@code Transport: SSU2} named a fact the row could not vary - 105 of 105 rows
     * carrying it in one 78-minute window - under a leading {@code [SSU]} tag that
     * already names the family.
     *
     * @return the peer named in segments, on one line
     * @since 0.9.71+
     */
    String toShortString() {
        return String.join(" * ", peerSegments());
    }

    /**
     * <p>The same three facts as a list, for a caller that lays its row out with
     * {@link Log#packRow} and decides where the line breaks.
     * <p>A caller that labels this run gets a segment nested inside another segment's label:
     * {@code * Peer: Router: [~nOm4T] * Address: 172.56.24.207:35114 * Direction: Inbound}
     * ran 163 columns on one live router, and the nested label reads as a broken link and a
     * stray value. Handing over the segments lets the peer be named once, by its own labels.
     *
     * @return the three labelled segments, in order, never null
     * @since 0.9.72+
     */
    List<String> peerSegments() {
        return Arrays.asList("Router: [" + _shortHash + "]",
                             "Address: " + _remoteHostId,
                             "Direction: " + (_isInbound ? "Inbound" : "Outbound"));
    }

    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append("\n* Router: ").append(_remoteHostId.toString());
        buf.append(" [").append(_shortHash).append("]");

        buf.append(_isInbound ? " Inbound v" + getVersion() : " Outbound v" + getVersion());
        long now = _context.clock().now();
        buf.append("\n* Received: ").append(now-_lastReceiveTime).append("ms ago");
        if (_lastSendFullyTime != 0) {buf.append(" * Last successful send: ").append(now - _lastSendFullyTime).append("ms ago");}
        if (_lastSendTime != 0) {buf.append(" * Last attempted send: ").append(now - _lastSendTime).append("ms ago");}
        if (_lastACKSend != 0) {buf.append(" * Last ACK sent: ").append(now - _lastACKSend).append("ms ago");}
        if (_log.shouldInfo()) {
            int txQueue = _outboundQueue.size();
            boolean isQueued = _inboundMessages.size() > 0 || !_outboundMessages.isEmpty();
            buf.append("\n* Lifetime: ").append(now-_keyEstablishedTime).append("ms")
               .append(" * RTT: ").append(_rtt).append("ms")
               .append(" * RTT deviation: ").append(_rttDeviation).append("ms")
               .append(" * RTO: ").append(_rto).append("ms")
               .append(" * MTU: ").append(_mtu).append(" bytes")
               .append(" * Large MTU: ").append(_largeMTU).append(" bytes")
               .append("\n* Congestion window: ").append(_sendWindowBytes.get()).append(" bytes")
               .append(" * Active window: ").append(_sendWindowBytesRemaining).append(" bytes")
               .append(" * Slow start threshold: ").append(_slowStartThreshold).append(" bytes")
               .append(" * Fast retransmit: ").append(_fastRetransmit);
            if (_consecutiveFailedSends > 0)
                buf.append("\n* Consecutive failed sends: ").append(_consecutiveFailedSends);
            buf.append("\n* Messages (received / sent): ").append(_messagesReceived).append(" / ").append(_messagesSent)
               .append(isQueued ? " * Messages (in / out): " + _inboundMessages.size() + " / " + _outboundMessages.size() : "")
               .append(txQueue > 0 ? " * Outbound queue: " + txQueue + " packets" : "")
               .append("\n* Packets received (OK / Duplicate): ").append(_packetsReceived).append(" / ").append(_packetsReceivedDuplicate)
               .append(" * Packets sent (OK / Duplicate): ").append(_packetsTransmitted).append(" / ").append(_packetsRetransmitted);
        }
        return buf.toString();
    }

}
