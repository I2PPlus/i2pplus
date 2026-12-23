package net.i2p.router.tunnel;

import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.TunnelId;
import net.i2p.router.JobImpl;
import net.i2p.router.ProfileManager;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.networkdb.kademlia.MessageWrapper.OneTimeSession;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.util.Log;

/**
 * <p>Coordinate the info that the tunnel creator keeps track of, including what
 * peers are in the tunnel and what their configuration is
 * <p>
 * See PooledTunnelCreatorConfig for the non-abstract class.
 */
public abstract class TunnelCreatorConfig implements TunnelInfo {
    /**
     * <p>The router context.
     */
    protected final RouterContext _context;
    /** <p>Only necessary for client tunnels. */
    private final Hash _destination;
    /** <p>Gateway first. */
    private final HopConfig[] _config;
    /** <p>Gateway first. */
    private final Hash[] _peers;
    /** <p>When the tunnel expires. */
    private volatile long _expiration;
    /** <p>The hop order of the tunnel. */
    private List<Integer> _order;
    /** <p>Message id the build reply arrives on. */
    private long _replyMessageId;
    /** <p>True for an inbound tunnel. */
    private final boolean _isInbound;
    /** <p>Messages processed on the tunnel. */
    private final AtomicInteger _messagesProcessed = new AtomicInteger();
    /**
     * <p>Total verified bytes on this tunnel.  A {@link LongAdder} so the
     * per-fragment delivery path can add without the tunnel monitor; a
     * stale-by-one-add read of a monotonic counter is as good as synchronized.
     * @since 0.9.71+
     */
    private final LongAdder _verifiedBytesTransferred = new LongAdder();
    /**
     * <p>Bytes taken off this tunnel by us, and bytes we put onto it. These are the
     * traffic counters the tunnels and bandwidth pages read, and they are fed at the
     * hop objects that actually move the blocks: {@code InboundEndpointProcessor}
     * for bytes arriving at an endpoint we hold, {@code OutboundReceiver} for the
     * blocks we push onto a tunnel we gateway, and {@code TunnelGatewayZeroHop} for
     * a tunnel with no other hop. They are separate from
     * {@link #_verifiedBytesTransferred} because that total also drives the
     * throughput profiles and the test-trust decision, and crediting it per block
     * would double the credit the sending jobs already give.
     *
     * @since 0.9.72+
     */
    private final LongAdder _bytesIn = new LongAdder();
    /**
     * <p>The outbound half of the pair above.
     *
     * @since 0.9.72+
     */
    private final LongAdder _bytesOut = new LongAdder();
    /**
     * <p>Wall clock (ms) of the last production byte, volatile for the same
     * reason as {@link #_verifiedBytesTransferred}.
     * @since 0.9.71+
     */
    private volatile long _lastTransferredTime;
    /**
     * <p>Start of the current pre-connect retry window, 0 until the first retry.
     * Guarded by {@code this} along with {@link #_preConnectRetries}.
     * @since 0.9.72+
     */
    private long _preConnectWindowStart;
    /**
     * <p>Pre-connect retries already spent in the current window.
     * @since 0.9.72+
     */
    private int _preConnectRetries;
    /**
     * <p>Wall-clock time this config was created, i.e. when its build started.
     * Lets the test cycle give a freshly built tunnel a grace period before
     * its results count against it. A tunnel cannot fairly be judged on a
     * round trip it had no realistic chance to complete.  Deliberately not
     * on {@link TunnelInfo}: the test cycle is the only reader, and adding a
     * method to a public interface for one caller would break out-of-tree
     * implementors.
     * @since 0.9.71+
     */
    private final long _creationTime = System.currentTimeMillis();
    /** <p>Hard failures counted on the tunnel. */
    private final AtomicInteger _failures = new AtomicInteger();
    /** <p>Soft failures counted on the tunnel. */
    private final AtomicInteger _softFailures = new AtomicInteger();
    /**
     * <p>Wall-clock time of the most recent soft best-effort timeout, 0 if none.
     * With {@link #SOFT_FAILURE_WINDOW_MS} this bounds the soft streak at
     * read time: a failure older than the window decays out of the count, so
     * a tunnel that times out once in a while forever is never degraded or
     * rotated out, while a genuine burst still reaches the degraded and
     * removal bars.
     * @since 0.9.71+
     */
    private volatile long _lastSoftFailure;
    /**
     * <p>Raw count of spaced first-hop send failures.  Decay and spacing are
     * applied at read time, see {@link #recordFirstHopSendFailure}.
     * @since 0.9.71+
     */
    private final AtomicInteger _firstHopSendFailures = new AtomicInteger();
    /**
     * <p>Wall-clock time of the most recent counted first-hop send failure,
     * 0 if none.  Only stamped when the count actually advances, so a
     * burst cannot keep pushing the spacing deadline forward and never
     * reach the threshold.
     * @since 0.9.71+
     */
    private volatile long _lastFirstHopSendFailure;
    /**
     * <p>One-shot escalation latch: once the streak reached
     * {@link #FIRST_HOP_FAILURE_THRESHOLD} the caller is told exactly once.
     * The send-failure job is shared by every message on the tunnel and is
     * only deduped while queued, so without this a single burst would call
     * {@link #tunnelFailedFirstHop} for each failed message.
     * @since 0.9.71+
     */
    private volatile boolean _firstHopFailed;
    /** <p>Current test status of the tunnel. */
    private volatile TunnelTestStatus _testStatus = TunnelTestStatus.UNTESTED;
    /**
     * <p>When a test round last claimed this tunnel, written by
     * {@link #setTestStarted()} and read by {@link #getTestStartedAt()} to tell a
     * TESTING standing backed by a live round from one left behind by a round that
     * ended without writing a verdict.
     * @since 0.9.72+
     */
    private volatile long _testStartedAt;

    /** <p>True if the tunnel was reused for another pool. */
    private volatile boolean _reused;
    /** <p>Priority of the tunnel for bandwidth and builds. */
    private volatile int _priority;
    /**
     * <p>Whether a transport session to our local hop existed when this tunnel entered
     * the pool. Recorded once at build time by the pool, then read-only.
     * <p>See {@link net.i2p.router.TunnelInfo#hadLocalHopSession} for why the pool
     * needs the build-time fact rather than the current session state.
     * @since 0.9.71+
     */
    private volatile boolean _localHopSessionEstablished;

    /**
     * <p>When the local transport session was first seen missing. Zero when the session
     * is present, which is also the state for a tunnel that never lost it.
     */
    private volatile long _localHopMissingSince;
    /**
     * <p>Bytes verified on this tunnel since the last per-peer profile update.
     * A {@link LongAdder} because it is bumped once per 1KB fragment and does
     * not need the monitor guarding {@link #_peakThroughputLastCoallesce}.
     * @since 0.9.71+
     */
    private final LongAdder _peakThroughputCurrentTotal = new LongAdder();
    /**
     * <p>Wall clock (ms) of the last per-peer profile update.  Written under the
     * tunnel monitor by {@link #coalescePeakThroughput(long)} but read without
     * it, so that the per-fragment path can skip the monitor, hence volatile.
     * @since 0.9.71+
     */
    private volatile long _peakThroughputLastCoallesce = System.currentTimeMillis();
    /** <p>Blank hash used for the reply keys. */
    private Hash _blankHash;
    /** <p>ChaCha20 reply keys, by hop. */
    private SessionKey[] _ChaReplyKeys;
    /** <p>ChaCha20 reply additional data, by hop. */
    private byte[][] _ChaReplyADs;
    /** <p>AES reply keys, by hop. */
    private final SessionKey[] _AESReplyKeys;
    /** <p>AES reply IVs, by hop. */
    private final byte[][] _AESReplyIVs;
    /** <p>Garlic reply keys for the outbound endpoint only. */
    private OneTimeSession _garlicReplyKeys;
    /** <p>Logger for the tunnel. */
    private Log _log;

    /**
     * <p>IV length for {@link #getAESReplyIV}.
     * @since 0.9.48 moved from {@link HopConfig}
     */
    public static final int REPLY_IV_LENGTH = 16;

    /**
     * <p>Maximum consecutive test failures before the tunnel is retired.
     */
    public static final int MAX_CONSECUTIVE_TEST_FAILURES = 3;
    /**
     * <p>Window in which soft best-effort send timeouts accumulate into a
     * consecutive streak (status-3 timeouts only. Hard dispatch failures
     * use {@link #MAX_CONSECUTIVE_TEST_FAILURES}).  A soft failure older
     * than this is decayed out of the count, bounding both the degraded bar
     * ({@code TunnelPool.SOFT_DEGRADED_FOR_ENSURE}) and the soft removal bar
     * so sparse congestion timeouts over a long tunnel lifetime can never
     * retire a tunnel that carries data when it is sent.
     * @since 0.9.71+
     */
    static final long SOFT_FAILURE_WINDOW_MS = 10 * 60 * 1000L;
    /**
     * <p>Ceiling for the soft failure streak. The count exists only to cross the
     * soft removal bar, so saturating well above it costs nothing and stops a
     * retained tunnel that keeps timing out from reporting a streak long
     * enough to be mistaken for a count of independent failures.
     * @since 0.9.71+
     */
    static final int MAX_SOFT_FAILURES = 32;
    /**
     * <p>Consecutive first-hop send failures before an outbound tunnel is
     * retired.  Send failures are not proof the tunnel is dead: most come
     * from local congestion (expired-on-queue, CoDel drops, no-bid replies)
     * and land on a shared job that runs once per failed message, so the
     * bar sits above a single burst.  The count is spaced out by
     * {@link #FIRST_HOP_FAILURE_SPACING_MS} so a local stall collapses to
     * 1 while a genuinely unreachable first hop reaches the bar on its own
     * within {@link #FIRST_HOP_FAILURE_WINDOW_MS}.
     * @since 0.9.71+
     */
    public static final int FIRST_HOP_FAILURE_THRESHOLD = 3;
    /**
     * <p>Ceiling for {@link #incrementTestFailures}.  Comfortably above the
     * largest removal threshold any caller can compute (degraded mode with a
     * thin pool), so saturation never changes a decision. It only stops the
     * reported count from drifting.
     * @since 0.9.71+
     */
    public static final int FAILURE_COUNT_CEILING = 32;

    /**
     * <p>Minimum spacing between first-hop send failures that count towards
     * {@link #FIRST_HOP_FAILURE_THRESHOLD}.  Failures closer together are
     * one event, so a burst of 40 messages failing in the same second
     * records 1, not 40.
     * @since 0.9.71+
     */
    public static final long FIRST_HOP_FAILURE_SPACING_MS = 5 * 1000L;
    /**
     * <p>Window in which spaced first-hop send failures accumulate, mirroring
     * {@link #SOFT_FAILURE_WINDOW_MS}.  A failure older than this is decayed
     * out at read time, so an idle tunnel that finally loses a send never
     * inherits an unbounded streak.
     * @since 0.9.71+
     */
    public static final long FIRST_HOP_FAILURE_WINDOW_MS = 60 * 1000L;
    /**
     * <p>Window over which this tunnel's throughput is totaled before the
     * per-peer profiles are updated, in ms.  Matches the window
     * {@code PeerProfile} coalesces its own peak throughput on.
     * @since 0.9.71+
     */
    private static final long PEAK_THROUGHPUT_COALESCE_MS = 60 * 1000L;
    /** <p>Latency samples kept per tunnel. */
    private static final int LATENCY_SAMPLE_SIZE = 3;
    /** <p>Most recent latency sample, in ms, -1 if none. */
    private volatile int _lastLatency = -1;
    /** <p>Ring of the recent latency samples. */
    private final int[] _latencyHistory = new int[LATENCY_SAMPLE_SIZE];
    /** <p>Write index into the latency ring. */
    private volatile int _latencyIdx = 0;
    /** <p>Latency samples recorded so far. */
    private volatile int _latencyCount = 0;
    /** <p>True when the tunnel needs an expedited test. */
    private volatile boolean _needsExpeditedTest = false;
    /**
     * <p>Recent-traffic test exemptions used.
     * A tunnel with recent verified data gets a few free passes on test
     * failures (reply-path false negatives), but not unlimited — after
     * one exemption, failures count normally so the tunnel doesn't become immortal.
     * <p>Atomic because the count is the budget test: {@code TestJob} runs on
     * whichever job-queue thread picks the round up, so rounds of one tunnel
     * can reach this from different threads, and a lost increment is a free
     * pass that was never granted.
     * @since 0.9.69+
     */
    private final AtomicInteger _recentTestExemptions = new AtomicInteger();
    /**
     * <p>Consecutive test rounds this tunnel was deferred because no usable partner
     * tunnel could be found, or the one it had was suspect.
     * <p>Held on the tunnel, not on the test job: a job is one round and is
     * discarded, and its retest is only re-queued while the tunnel has lifetime
     * left, so per-job counters restart on the next round. Measured over 42
     * minutes: 34 deferrals, every one printing a count of 1, so none of the
     * documented caps could ever be reached and a paired pool sitting at 0-1
     * usable tunnels was never rebuilt.
     * <p>Atomic for the reason given on {@link #_recentTestExemptions}: the
     * value returned by {@link #bumpTestDeferrals()} is what the caller compares
     * against the cap, so a lost update is a round the budget should have refused.
     * @since 0.9.72+
     */
    private final AtomicInteger _testDeferrals = new AtomicInteger();
    /**
     * <p>Paired-pool rebuilds this tunnel has caused. Lifetime, not consecutive:
     * the budget bounds how many rebuilds one tunnel may ask for, and a tunnel
     * that keeps failing gets no fresh allowance for having waited.
     * Atomic for the same reason as {@link #_testDeferrals}.
     * @since 0.9.72+
     */
    private final AtomicInteger _pairedPoolKicks = new AtomicInteger();
    /**
     * <p>Test rounds deferred since the last paired-pool rebuild. This is the
     * termination condition for a tunnel whose paired pool never comes back.
     * @since 0.9.72+
     */
    private final AtomicInteger _postKickDeferrals = new AtomicInteger();
    /**
     * <p>Consecutive test rounds deferred because this GOOD tunnel was carrying
     * real traffic. Held on the tunnel for the same reason as
     * {@link #_testDeferrals}: the wait spans rounds, not one job. Without a
     * budget the defer has no exit — a continuously-busy tunnel re-checks
     * contention every 5-30 s forever, and each re-check is a job-queue run
     * that keeps holding an instance slot and a test registration. Measured
     * over 25 minutes: 1,622 deferral rounds against 335 rounds that sent a
     * test, 45 % of them for a tunnel that had carried traffic less than a
     * second earlier.
     * Atomic for the same reason as {@link #_testDeferrals}.
     * @since 0.9.72+
     */
    private final AtomicInteger _trafficDeferrals = new AtomicInteger();
    /**
     * <p>Consecutive rounds excused because the partner leg, not this tunnel, was
     * the suspect half of the round. Cleared when the round is finally charged
     * or the tunnel passes a test.
     * Atomic for the same reason as {@link #_testDeferrals}.
     * @since 0.9.72+
     */
    private final AtomicInteger _partnerDeferrals = new AtomicInteger();
    /**
     * <p>Consecutive rounds deferred because the reply partner had already been
     * blamed for a failed round. Weaker evidence than
     * {@code _partnerDeferrals}, so a smaller budget.
     * Atomic for the same reason as {@link #_testDeferrals}.
     * @since 0.9.72+
     */
    private final AtomicInteger _replyPartnerDeferrals = new AtomicInteger();
    /** <p>Optional pool nickname for log display. */
    private String _destinationNickname;

    /**
     * <p>For exploratory only (null destination).
     *
     * @param ctx the router context
     * @param length 1 minimum (0 hop is length 1)
     * @param isInbound true to build an inbound tunnel
     */
    public TunnelCreatorConfig(RouterContext ctx, int length, boolean isInbound) {
        this(ctx, length, isInbound, null);
    }

    /**
     * <p>Optional display nickname for this tunnel (e.g. pool name like I2PSnark).
     *
     * @param name the nickname to show in logs
     * @since 0.9.70+
     */
    public void setDestinationNickname(String name) { _destinationNickname = name; }

    /**
     * <p>Pool nickname for this tunnel, or null if not set.
     * @return the pool nickname if set, null otherwise
     * @since 0.9.70+
     */
    public String getDestinationNickname() { return _destinationNickname; }

    /**
     * <p>Allocates the hop configs and peer arrays for the given length.
     *
     * @param ctx the router context
     * @param length 1 minimum (0 hop is length 1)
     * @param isInbound true to build an inbound tunnel
     * @param destination null for exploratory
     */
    public TunnelCreatorConfig(RouterContext ctx, int length, boolean isInbound, Hash destination) {
        _context = ctx;
        if (length <= 0) {throw new IllegalArgumentException("0 length? 0 hop tunnels are 1 length!");}
        _config = new HopConfig[length];
        _peers = new Hash[length];
        for (int i = 0; i < length; i++) {_config[i] = new HopConfig();}
        _isInbound = isInbound;
        _destination = destination;
        _AESReplyKeys = new SessionKey[length];
        _AESReplyIVs = new byte[length][];
    }

    /**
     * <p>How many hops are there in the tunnel?
     * INCLUDING US.
     * i.e. one more than the TunnelCreatorConfig length.
     * @return the number of hops, counting ourselves as one
     */
    public int getLength() {return _config.length;}

    /**
     * <p>The tunnel pool options.
     *
     * @return null, no pool options are supported
     */
    public Properties getOptions() {return null;}

    /**
     * <p>Retrieve the config for the given hop.  the gateway is
     * hop 0.
     *
     * @param hop the hop number, gateway is 0
     * @return the config for that hop, non-null
     */
    public HopConfig getConfig(int hop) {return _config[hop];}

    /**
     * <p>Retrieve the tunnelId that the given hop receives messages on.
     * the gateway is hop 0.
     *
     * @return the receive tunnel id
     */
    public TunnelId getReceiveTunnelId(int hop) {return _config[hop].getReceiveTunnel();}

    /**
     * <p>Retrieve the tunnelId that the given hop sends messages on.
     * the gateway is hop 0.
     *
     * @return the send tunnel id
     */
    public TunnelId getSendTunnelId(int hop) {return _config[hop].getSendTunnel();}

    /**
     * <p>Retrieve the peer at the given hop (the gateway is hop 0).
     *
     * @param hop the hop number, gateway is 0
     * @return the peer at that hop
     */
    public Hash getPeer(int hop) {return _peers[hop];}
    /**
     * <p>The peer at the given hop.
     *
     * @param hop the hop number, gateway is 0
     * @param peer the peer to use at that hop
     */
    public void setPeer(int hop, Hash peer) {_peers[hop] = peer;}

    /**
     * <p>For convenience.
     * @return getPeer(0)
     * @since 0.8.9
     */
    public Hash getGateway() {return _peers[0];}

    /**
     * <p>For convenience.
     * @return getPeer({@link #getLength()} - 1)
     * @since 0.8.9
     */
    public Hash getEndpoint() {return _peers[_peers.length - 1];}

    /**
     * <p>For convenience.
     * @return {@link #isInbound()} ? getGateway() : getEndpoint()
     * @since 0.8.9
     */
    public Hash getFarEnd() {return _peers[_isInbound ? 0 : _peers.length - 1];}

    /** <p>Is this an inbound tunnel? */
    public boolean isInbound() {return _isInbound;}

    /**
     * <p>If this is a client tunnel, what destination is it for?
     * @return null for exploratory
     */
    public Hash getDestination() {return _destination;}

    /**
     * <p>The tunnel expiration, in ms since the epoch.
     *
     * @return the time the tunnel expires, in ms since the epoch
     */
    public long getExpiration() {return _expiration;}
    /**
     * <p>The tunnel expiration, in ms since the epoch.
     */
    public void setExpiration(long when) {_expiration = when;}

    /**
     * <p>Whether this tunnel held a transport session to its local hop when it was
     * built. False when never recorded.
     */
    public boolean hadLocalHopSession() {return _localHopSessionEstablished;}

    /**
     * <p>Record whether a transport session to the local hop existed at build time.
     *
     * @param established the session state observed when the tunnel entered the pool
     */
    public void setLocalHopSessionEstablished(boolean established) {
        _localHopSessionEstablished = established;
    }

    /**
     * <p>When the local transport session was first seen missing, or 0 when present.
     */
    public long getLocalHopMissingSince() {return _localHopMissingSince;}

    /**
     * <p>Record or clear when the local transport session was first seen missing.
     *
     * @param when the time in ms, or 0 to mark the session present
     */
    public void setLocalHopMissingSince(long when) {
        _localHopMissingSince = when;
    }

    /**
     * <p>Component ordering in the new style request.
     *
     * @return the component ordering, never null
     */
    public List<Integer> getReplyOrder() {return _order;}
    /**
     * <p>The component ordering for the new style request.
     *
     * @param order the components in the order they should be requested
     */
    public void setReplyOrder(List<Integer> order) {_order = order;}

    /**
     * <p>The message ID for the new style reply.
     *
     * @return the reply message ID, 0 when none has been set
     */
    public long getReplyMessageId() {return _replyMessageId;}
    /**
     * <p>The message ID for the new style reply.
     *
     * @param id the message ID to return to the client
     */
    public void setReplyMessageId(long id) {_replyMessageId = id;}

    /** <p>Take note of a message being pumped through this tunnel. */
    public void incrementProcessedMessages() {_messagesProcessed.incrementAndGet();}
    /**
     * <p>The number of messages pumped through this tunnel.
     *
     * @return the processed messages count
     */
    public int getProcessedMessagesCount() {return _messagesProcessed.get();}

    /**
     * <p>Record that {@code bytes} moved through this tunnel, counting as real
     * traffic: it also stamps the last-real-traffic clock that
     * {@link #getLastTransferred} reports and the data-verified test trust
     * in TestJob keys off.  Only the real delivery paths — inbound data
     * arrival and outbound message dispatch — may call this.
     *
     * @param bytes bytes counted against the tunnel
     * @since 0.9.71+
     */
    public void incrementVerifiedBytesTransferred(int bytes) {
        incrementVerifiedBytesTransferred(bytes, true);
    }

    /**
     * <p>Record that {@code bytes} moved through this tunnel, optionally
     * counting as real traffic.
     * <p>The distinction matters because two things read this state.  The
     * throughput profile wants *every* byte, including the 1024 a test round
     * pushes, or the per-peer throughput figures understate a busy tunnel.
     * The data-verified test trust wants *only* real traffic, because it
     * reads {@link #getLastTransferred()} to decide the tunnel has proven itself in
     * production.  When the test round called the unconditional form, a
     * passing test stamped the real-traffic clock on the tunnel under test —
     * which for an outbound test is the tunnel itself — so a tunnel that had
     * never carried a single production byte could grant itself the trust
     * that is meant to mean the opposite.
     *
     * @param bytes bytes counted against the tunnel
     * @param realTraffic true when this is production traffic, false for
     *                    test or synthetic traffic
     * @since 0.9.71+
     */
    public void incrementVerifiedBytesTransferred(int bytes, boolean realTraffic) {
        // No monitor: this is the inbound endpoint's per-1KB-fragment path and
        // every counter it touches is a LongAdder or a volatile.
        _verifiedBytesTransferred.add(bytes);
        _peakThroughputCurrentTotal.add(bytes);
        long now = System.currentTimeMillis();
        if (realTraffic) {
            _lastTransferredTime = now;
        }
        if (now - _peakThroughputLastCoallesce >= PEAK_THROUGHPUT_COALESCE_MS) {
            coalescePeakThroughput(now);
        }
    }

    /**
     * <p>Take note of bytes crossing this tunnel, in one direction.
     * <p>Every caller already holds the size: the endpoint that recovered a block has
     * its length, the gateway that queued one has the message size. This is the
     * traffic figure the pages report; it is not the verified total, which is a
     * test-trust signal and is credited at the sending jobs instead.
     *
     * @param bytes the bytes that crossed, 0 or less is ignored
     * @param inbound true for bytes taken off this tunnel by us, false for bytes we
     *                put onto it
     * @since 0.9.72+
     */
    public void incrementProcessedBytes(int bytes, boolean inbound) {
        if (bytes > 0) {
            if (inbound) {
                _bytesIn.add(bytes);
            } else {
                _bytesOut.add(bytes);
            }
        }
    }

    /**
     * <p>The bytes taken off this tunnel by us since it was built.
     *
     * @return the received bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesIn() { return _bytesIn.sum(); }

    /**
     * <p>The bytes we put onto this tunnel since it was built.
     *
     * @return the sent bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesOut() { return _bytesOut.sum(); }

    /**
     * <p>Periodically push this tunnel's throughput into the per-peer profiles.
     * <p>Run once a minute from
     * {@link #incrementVerifiedBytesTransferred(int, boolean)}, crediting both
     * {@code tunnelDataPushed()} (raw period bytes) and
     * {@code tunnelDataPushed1m()} (that total normalized to a minute): both
     * are pure sums, so bulk crediting equals per-fragment crediting.
     *
     * @param now wall clock at the call site, already compared against the
     *            coalesce deadline so the fast path never gets here
     * @since 0.9.71+
     */
    private synchronized void coalescePeakThroughput(long now) {
        long timeSince = now - _peakThroughputLastCoallesce;
        // Re-tested under the monitor: inbound arrival and outbound dispatch can
        // both race in, and the loser must not reset the period twice.
        if (timeSince < PEAK_THROUGHPUT_COALESCE_MS) {return;}
        long tot = _peakThroughputCurrentTotal.sumThenReset();
        // Exact in long: tot * 60000 does not overflow for any byte count a
        // minute can hold, and avoids the double multiply/divide.
        long normalized = tot * PEAK_THROUGHPUT_COALESCE_MS / timeSince;
        _peakThroughputLastCoallesce = now;
        // Capture peers and context for iteration outside the lock.
        // The slice drops our own end of the tunnel; ProfileManagerImpl drops
        // our hash as well.
        ProfileManager pm = _context != null ? _context.profileManager() : null;
        if (pm != null && _peers.length > 0) {
            int start = _isInbound ? 0 : 1;
            int end = _isInbound ? _peers.length - 1 : _peers.length;
            Hash[] peersCopy = Arrays.copyOfRange(_peers, start, end);
            _context.jobQueue().addJob(new JobImpl(_context) {
                /**
                 * <p>Update the per-peer throughput profiles with the normalized total.
                 */
                @Override
                public void runJob() {
                    for (Hash peer : peersCopy) {
                        pm.tunnelDataPushed(peer, 0, tot);
                        pm.tunnelDataPushed1m(peer, normalized);
                    }
                }
                /**
                 * <p>The name of this job.
                 *
                 * @return the fixed descriptive name {@code "TunnelCreatorConfig profile update"}
                 *         of the job that writes the per-peer throughput profiles
                 */
                @Override
                public String getName() { return "TunnelCreatorConfig profile update"; }
            });
        }
    }

    /**
     * <p>The total verified bytes transferred on this tunnel.
     *
     * @return the verified bytes transferred
     */
    public long getVerifiedBytesTransferred() {return _verifiedBytesTransferred.sum();}

    /**
     * <p>When we last sent or received data on this tunnel.
     * @return the last transferred
     */
    public long getLastTransferred() { return _lastTransferredTime; }

    /**
     * <p>Claim one of at most {@code maxRetries} pre-connect retries for this
     * tunnel, forgetting retries older than {@code windowMs}.
     * <p>
     * A first hop with no transport session re-dispatches the whole build through
     * BuildRequestor.preConnectFallback(), and each retry costs a full request
     * timeout. Nothing bounded that, so a dead first hop retried forever and kept
     * the tunnel pinned in the pool's in-progress set. The window is what makes
     * the bound fair: a tunnel that fails once every few minutes keeps its retry,
     * while a runaway loop, which retries on every timeout, spends its budget and
     * stops.
     *
     * @param now current time in ms
     * @param maxRetries retries one window may spend, 0 disables retrying
     * @param windowMs how long a spent retry is remembered
     * @return true if a retry was claimed, false if the budget is already spent
     * @since 0.9.72+
     */
    public synchronized boolean claimPreConnectRetry(long now, int maxRetries, long windowMs) {
        if (now - _preConnectWindowStart >= windowMs) {
            _preConnectWindowStart = now;
            _preConnectRetries = 0;
        }
        if (_preConnectRetries >= maxRetries)
            return false;
        _preConnectRetries++;
        return true;
    }

    /**
     * <p>When this tunnel was built, in wall-clock ms.  Never zero, so a caller
     * asking "is this young" needs no null or unset case.
     *
     * @return creation time in ms since the epoch
     * @since 0.9.71+
     */
    public long getCreationTime() { return _creationTime; }

    /**
     * <p>When the tunnel last carried real (non-test) traffic, or 0 if never.
     * Updated only at the real traffic delivery sites. Inbound data arrival
     * (InboundEndpointProcessor) and outbound message dispatch
     * (OutboundClientMessageOneShotJob) — never by TestJob, so test traffic
     * cannot pollute the proof that the tunnel works.
     * @since 0.9.71+
     */
    private volatile long _lastRealTraffic;

    /**
     * <p>Record that the tunnel carried real traffic.  Real data proves the
     * tunnel works, so any soft best-effort streak accumulated before it is
     * cleared alongside it.
     * <p>
     * It also refills the recent-traffic test exemption budget.  That budget
     * is spent when a test fails while the tunnel demonstrably carried data
     * — a reply-path false negative rather than evidence against the tunnel —
     * and it used to be refilled only by {@link #testSuccessful(int)}, so a
     * tunnel that could never answer a test but could still carry data got
     * exactly one free pass for its whole lifetime and was then condemned by
     * failures it had no way to clear.  Traffic is the stronger proof: the
     * inbound caller only fires after the tunnel's crypto verified, and the
     * outbound caller only fires after the remote peer ACKed.
     * <p>
     * Status itself is not touched here — see
     * {@link net.i2p.router.tunnel.pool.TunnelPool#clearFailingOnTraffic}, which owns promotion back to GOOD.
     *
     * @since 0.9.71+
     */
    public void recordRealTraffic() {
        _lastRealTraffic = System.currentTimeMillis();
        clearSoftFailures();
        clearFirstHopFailures();
        _recentTestExemptions.set(0);
        // Own traffic is the stronger proof, so it also consumes the pair
        // evidence of the same instant - a pair stamp no newer than this must
        // not buy a second refill a moment later.
        _lastPairRefill = _lastRealTraffic;
    }

    /**
     * <p>When the tunnel last carried real traffic.
     * @return the timestamp, or 0 if it never carried real traffic
     * @since 0.9.71+
     */
    public long getLastRealTraffic() {return _lastRealTraffic;}

    /**
     * <p>The pair-traffic time that last refilled the exemption budget, so one
     * advance in the opposite direction's clock buys at most one refill.
     * @since 0.9.72+
     */
    private volatile long _lastPairRefill;

    /**
     * <p>Refill the recent-traffic test exemption budget from data carried by the
     * opposite direction of this destination's tunnel pair instead of by this
     * tunnel.
     * <p>An outbound tunnel's own stamp is set only when a guaranteed message
     * comes back ACKed, so a bulk streaming transfer credits it with a
     * kilobyte or two no matter how much it actually delivered, and the
     * exemption budget that traffic is supposed to refill never refills.  The
     * pair carries the proof the counters miss: bytes arriving on the inbound
     * half exist only because something was delivered on the outbound half, so
     * a live inbound leg is evidence that the destination's outbound path
     * works.
     * <p>Weaker than own-leg proof, and stated so on purpose: the inbound bytes
     * may answer a message sent through a different tunnel of the same pool, so
     * this proves the pool's direction, not this tunnel's leg.  It is bounded by
     * the caller's recent-traffic window, so it shields a busy pool and stops
     * shielding as soon as the pair goes quiet.
     *
     * @param pairTrafficMs wall-clock ms of the newest real traffic on the
     *                      opposite-direction pool, or 0 when that pool has none
     * @return true if the budget was refilled from a pair stamp not seen before
     * @since 0.9.72+
     */
    public boolean refillExemptionsFromPairTraffic(long pairTrafficMs) {
        if (pairTrafficMs <= 0 || pairTrafficMs <= _lastPairRefill) {
            return false;
        }
        _lastPairRefill = pairTrafficMs;
        _recentTestExemptions.set(0);
        return true;
    }

    /**
     * <p>The newest pair-traffic time already credited to this tunnel.
     *
     * @return the wall-clock ms, or 0 if pair traffic has never refilled it
     * @since 0.9.72+
     */
    public long getLastPairRefill() {return _lastPairRefill;}

    /**
     * <p>The tunnel failed a test, so (maybe) stop using it.
     *
     * @return false if we stopped using it, true if still ok
     */
    public boolean tunnelFailed() {
        boolean rv = _failures.incrementAndGet() <= MAX_CONSECUTIVE_TEST_FAILURES;
        if (!rv) {_reused = true;} // don't allow it to be rebuilt
        return rv;
    }

    /**
     * <p>Increment the failure count without triggering pool removal or reuse flag.
     * Used when a previously GOOD tunnel fails a retest — we want to track
     * the failure for selection deprioritization but keep the tunnel alive
     * for further testing and data delivery.
     * <p>The count saturates.  Every caller compares the result against a
     * removal threshold, so once that threshold is passed the extra
     * increments change no decision — they only made the counter (and the
     * log line quoting it) grow without bound.  A condemned-but-retained
     * tunnel kept retesting reached counts in the hundreds, which made a
     * saturated metric impossible to read and hid the real failure ratio.
     * @since 0.9.69+
     */
    public void incrementTestFailures() {
        _failures.getAndUpdate(cur -> (cur >= FAILURE_COUNT_CEILING) ? cur : cur + 1);
    }

    /**
     * <p>Increment the soft best-effort timeout counter only.
     * Soft status-3 must not trip {@link #getTunnelFailed()} or selection gates
     * that key on the hard/test counter. Congestion is not tunnel death.
     * The streak is time-windowed: a failure that arrives after
     * {@link #SOFT_FAILURE_WINDOW_MS} without one starts the count over at
     * 1 instead of extending an aging streak forever.
     *
     * @since 0.9.71+
     */
    public void incrementSoftFailures() {
        long now = System.currentTimeMillis();
        synchronized (this) {
            int current = effectiveSoftFailures(_softFailures.get(), _lastSoftFailure,
                                                now, SOFT_FAILURE_WINDOW_MS);
            // Saturate rather than wrap: the count only has to cross the removal
            // bar, and an unbounded streak on a retained tunnel produced counts
            // in the thousands that read as distinct failures when they were one
            // condition counted once per timeout.
            _softFailures.set(current >= MAX_SOFT_FAILURES
                              ? MAX_SOFT_FAILURES : current + 1);
            _lastSoftFailure = now;
        }
    }

    /**
     * <p>Soft best-effort timeout count, with failures older than
     * {@link #SOFT_FAILURE_WINDOW_MS} decayed out at read time (the
     * time-windowed form of the streak — no sweep required).
     * @return the effective soft failure count
     * @since 0.9.71+
     */
    public int getSoftFailures() {
        return effectiveSoftFailures(_softFailures.get(), _lastSoftFailure,
                                     System.currentTimeMillis(), SOFT_FAILURE_WINDOW_MS);
    }

    /**
     * <p>Reset the soft streak: verified traffic proves the tunnel carries
     * data, so congestion timeouts recorded before it no longer count.
     * Called from {@link #recordRealTraffic} and
     * {@link #clearTestFailures}, never from {@link #testSuccessful(int)} —
     * a passing test exercises the test path, not the data path.
     * @since 0.9.71+
     */
    public void clearSoftFailures() {
        // No-monitor fast path for the per-fragment caller: both fields are
        // atomic/volatile, and clearing an already-clear streak is a no-op, so
        // the unlocked read decides the same thing. A failure recorded
        // concurrently survives, the correct order for clear vs record.
        if (_softFailures.get() == 0 && _lastSoftFailure == 0) {return;}
        synchronized (this) {
            _softFailures.set(0);
            _lastSoftFailure = 0;
        }
    }

    /**
     * <p>Effective soft-failure streak for a raw count stamped at a point in
     * time.  Pure decision helper so the decay rule is unit-testable without
     * waiting out the real window.
     *
     * @param raw stored soft failure count, &lt;= 0 means none
     * @param lastSoftFailure wall-clock time of the most recent soft
     *                        failure (ms), &lt;= 0 means none
     * @param now current wall-clock time (ms)
     * @param windowMs window in which soft failures accumulate (ms)
     * @return the count to act on: 0 once the streak has aged out
     * @since 0.9.71+
     */
    static int effectiveSoftFailures(int raw, long lastSoftFailure, long now, long windowMs) {
        if (raw <= 0 || lastSoftFailure <= 0 || now < lastSoftFailure ||
            now - lastSoftFailure >= windowMs) {
            return 0;
        }
        return raw;
    }

    /**
     * <p>Effective first-hop send failure streak for a raw count stamped at a
     * point in time.  Same time-windowed decay rule as
     * {@link #effectiveSoftFailures(int, long, long, long)} — both are
     * read-time filters over a raw counter, so no sweep is required.
     *
     * @param raw stored first-hop failure count, &lt;= 0 means none
     * @param lastCounted wall-clock time of the most recent counted failure
     *                    (ms), &lt;= 0 means none
     * @param now current wall-clock time (ms)
     * @param windowMs window in which first-hop failures accumulate (ms)
     * @return the count to act on: 0 once the streak has aged out
     * @since 0.9.71+
     */
    static int effectiveFirstHopFailures(int raw, long lastCounted, long now, long windowMs) {
        return effectiveSoftFailures(raw, lastCounted, now, windowMs);
    }

    /**
     * <p>Next first-hop failure count for a send failure arriving at {@code now},
     * folding in both the decay window and the spacing rule.  Pure decision
     * helper so the burst/stale behaviour is unit-testable without real waits.
     *
     * @param raw stored first-hop failure count, &lt;= 0 means none
     * @param lastCounted wall-clock time of the most recent counted failure
     *                    (ms), &lt;= 0 means none
     * @param now current wall-clock time (ms)
     * @param spacingMs minimum spacing between counted failures (ms)
     * @param windowMs window in which first-hop failures accumulate (ms)
     * @return the new count (&gt;= 1), or -1 when this failure is a burst
     *         duplicate inside the spacing interval and must not be counted
     * @since 0.9.71+
     */
    static int nextFirstHopFailureCount(int raw, long lastCounted, long now,
                                        long spacingMs, long windowMs) {
        int effective = effectiveFirstHopFailures(raw, lastCounted, now, windowMs);
        if (effective <= 0) {
            return 1;
        }
        if (lastCounted > 0 && now >= lastCounted && now - lastCounted < spacingMs) {
            return -1;
        }
        return effective + 1;
    }

    /**
     * <p>Record a failed send to the first hop of an outbound tunnel.
     * <p>
     * Called from the outbound send-failure job, which fires for every
     * non-requeueable send failure (expired on queue, CoDel drop, no-bid
     * reply, dropped message). Most of which are local congestion, not a
     * dead peer.  Counting raw would retire the tunnel on one bad second,
     * so the streak is decayed by {@link #FIRST_HOP_FAILURE_WINDOW_MS} and
     * spaced by {@link #FIRST_HOP_FAILURE_SPACING_MS}.
     *
     * @return -1 if not applicable (inbound or zero-hop tunnel), 0 if this
     * failure changed nothing (inside the spacing interval, or the
     * threshold was already reached and escalated), otherwise the
     * current streak; a return value of
     * {@link #FIRST_HOP_FAILURE_THRESHOLD} or more means the caller
     * must fail the tunnel, and it is only handed that signal once
     * until {@link #clearFirstHopFailures} re-arms it
     * @since 0.9.71+
     */
    public int recordFirstHopSendFailure() {
        return recordFirstHopSendFailure(System.currentTimeMillis());
    }

    /**
     * <p>Timestamped form of {@link #recordFirstHopSendFailure}, so spacing,
     * decay and latching are testable without real waits.
     *
     * @param now wall-clock time (ms) of this failure
     * @return see {@link #recordFirstHopSendFailure}
     * @since 0.9.71+
     */
    int recordFirstHopSendFailure(long now) {
        if (isInbound() || getLength() <= 1) {return -1;}
        if (_firstHopFailed) {return 0;}
        synchronized (this) {
            int next = nextFirstHopFailureCount(_firstHopSendFailures.get(), _lastFirstHopSendFailure,
                                                now, FIRST_HOP_FAILURE_SPACING_MS,
                                                FIRST_HOP_FAILURE_WINDOW_MS);
            if (next <= 0) {return 0;}
            _firstHopSendFailures.set(next);
            // Only stamped on an advancing count, so a burst cannot extend
            // the spacing deadline and stall the streak below the bar.
            _lastFirstHopSendFailure = now;
            if (next >= FIRST_HOP_FAILURE_THRESHOLD) {_firstHopFailed = true;}
            return next;
        }
    }

    /**
     * <p>Effective first-hop send failure streak, with failures older than
     * {@link #FIRST_HOP_FAILURE_WINDOW_MS} decayed out at read time.
     *
     * @return the streak count, 0 if none
     * @since 0.9.71+
     */
    public int getFirstHopSendFailures() {
        return getFirstHopSendFailures(System.currentTimeMillis());
    }

    /**
     * <p>Timestamped form of {@link #getFirstHopSendFailures}.
     *
     * @param now wall-clock time (ms) to evaluate the decay against
     * @return the streak count, 0 if none
     * @since 0.9.71+
     */
    int getFirstHopSendFailures(long now) {
        return effectiveFirstHopFailures(_firstHopSendFailures.get(), _lastFirstHopSendFailure,
                                         now, FIRST_HOP_FAILURE_WINDOW_MS);
    }

    /**
     * <p>Reset the first-hop send failure streak and re-arm the escalation
     * latch.  Only a data-carrying send proves the path to the first hop
     * works, so the sole caller is {@link #recordRealTraffic}.
     * <p>
     * A passing test deliberately does not clear the streak: the round trip
     * proves the peer is not dead, but not that it is not flaky, and a first
     * hop that alternates fail/pass/fail/pass would never accumulate to
     * {@link #FIRST_HOP_FAILURE_THRESHOLD} if every pass reset it.  Staleness
     * is handled by the {@link #FIRST_HOP_FAILURE_WINDOW_MS} read-time decay
     * instead, which ages out a genuinely dead peer's old failures without
     * making accumulation impossible for a merely flaky one.
     * <p>
     * This differs from {@link #clearSoftFailures}, which likewise is never
     * called from {@link #testSuccessful(int)} for the same reason.
     *
     * @since 0.9.71+
     */
    public void clearFirstHopFailures() {
        // Same no-monitor fast path as clearSoftFailures().
        if (_firstHopSendFailures.get() == 0 && _lastFirstHopSendFailure == 0 && !_firstHopFailed) {return;}
        synchronized (this) {
            _firstHopSendFailures.set(0);
            _lastFirstHopSendFailure = 0;
            _firstHopFailed = false;
        }
    }

    /**
     * <p>The tunnel failed completely, so definitely stop using it.
     *
     * @since 0.9.53
     */
    public void tunnelFailedCompletely() {
        _failures.addAndGet(MAX_CONSECUTIVE_TEST_FAILURES + 1);
        _reused = true; // don't allow it to be rebuilt
    }

    /**
     * <p>We failed to contact the first hop for an outbound tunnel,
     * so immediately stop using it.
     * For outbound non-zero-hop tunnels only.
     * <p>
     * Base hook: marks the tunnel as failed.  Subclasses with a pool
     * (PooledTunnelCreatorConfig) also notify the pool of the failure.
     *
     * @since 0.9.71+ (moved up from PooledTunnelCreatorConfig to break the
     *        tunnel -&gt; pool package cycle)
     */
    public void tunnelFailedFirstHop() {
        if (isInbound() || getLength() <= 1) {return;}
        tunnelFailedCompletely();
    }

    /**
     * <p>Hook invoked whenever the first-hop send failure streak advances.
     * Gives subclasses a chance to re-warm the path to the first hop: the
     * failure may be a local stall rather than a dead peer, and a fresh
     * transport session makes the next send likely to land.  Not invoked for
     * burst duplicates, so callers see at most one hook per
     * {@link #FIRST_HOP_FAILURE_SPACING_MS}.
     * <p>
     * The caller invokes this before it acts on the threshold, so the streak
     * handed in may equal {@link #FIRST_HOP_FAILURE_THRESHOLD}; a subclass
     * that only wants to re-warm a tunnel that is still going to be kept
     * alive must filter on the value itself — see
     * {@code PooledTunnelCreatorConfig.shouldPreConnect(int)}.
     * <p>
     * Base config has no pool and nothing to warm; see
     * {@code PooledTunnelCreatorConfig}.
     *
     * @param streak the current streak, from 1 up to and including
     *               {@link #FIRST_HOP_FAILURE_THRESHOLD}
     * @since 0.9.71+
     */
    public void firstHopSendFailureStreak(int streak) {
        // nothing to warm without a pool
    }

    /**
     * <p>Has the tunnel failed completely?
     *
     * @return the tunnel failed
     * @since 0.9.53
     */
    public boolean getTunnelFailed() {return _failures.get() > MAX_CONSECUTIVE_TEST_FAILURES;}

    /**
     * <p>The consecutive failure count.
     *
     * @return the tunnel failures
     */
    public int getTunnelFailures() {return _failures.get();}

    /**
     * <p>Reset the consecutive failure counter and mark the tunnel as GOOD.
     * Called only on traffic proof. Never by {@link #testSuccessful(int)},
     * which reaches GOOD by being tested rather than by carrying data — so
     * it also restores the recent-traffic test exemption budget and the
     * traffic-defer budget alongside the soft streak: a tunnel promoted back
     * from FAILING/FAILED must
     * resume normal service with a clean slate, not inherit the spend
     * that produced the mark.
     *
     * @since 0.9.69+
     */
    public void clearTestFailures() {
        _failures.set(0);
        _testStatus = TunnelTestStatus.GOOD;
        clearSoftFailures();
        clearLastChanceAdmission();
        _recentTestExemptions.set(0);
        clearTrafficDeferrals();
    }

    /**
     * <p>The number of recent-traffic test exemptions used.
     * @return the recent test exemptions
     * @since 0.9.69+
     */
    public int getRecentTestExemptions() {return _recentTestExemptions.get();}

    /**
     * <p>Increment the recent-traffic test exemption counter.
     * @since 0.9.69+
     */
    public void incrementRecentTestExemptions() {_recentTestExemptions.incrementAndGet();}

    /**
     * <p>Count one more test round deferred for this tunnel.
     *
     * @return the deferrals counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpTestDeferrals() {return _testDeferrals.incrementAndGet();}

    /**
     * <p>The test rounds deferred for this tunnel so far.
     *
     * @return the deferral count
     * @since 0.9.72+
     */
    public int getTestDeferrals() {return _testDeferrals.get();}

    /**
     * <p>Stop counting this tunnel's test deferrals, because the paired pool was
     * rebuilt and the next round is a fresh chance rather than another wait.
     *
     * @since 0.9.72+
     */
    public void clearTestDeferrals() {_testDeferrals.set(0);}

    /**
     * <p>Count one more test round deferred for this tunnel's own real traffic.
     *
     * @return the traffic deferrals counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpTrafficDeferrals() {return _trafficDeferrals.incrementAndGet();}

    /**
     * <p>The test rounds this tunnel's own traffic has deferred.
     *
     * @return the traffic deferral count
     * @since 0.9.72+
     */
    public int getTrafficDeferrals() {return _trafficDeferrals.get();}

    /**
     * <p>Stop counting this tunnel's traffic deferrals — the tunnel proved itself
     * with a fresh round, or the budget was spent and the next cycle starts
     * clean.
     *
     * @since 0.9.72+
     */
    public void clearTrafficDeferrals() {_trafficDeferrals.set(0);}

    /**
     * <p>Count one paired-pool rebuild caused by this tunnel.
     *
     * @return the rebuilds counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpPairedPoolKicks() {return _pairedPoolKicks.incrementAndGet();}

    /**
     * <p>The paired-pool rebuilds this tunnel has caused.
     *
     * @return the rebuild count
     * @since 0.9.72+
     */
    public int getPairedPoolKicks() {return _pairedPoolKicks.get();}

    /**
     * <p>Count one test round deferred since the last paired-pool rebuild.
     *
     * @return the post-kick deferrals counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpPostKickDeferrals() {return _postKickDeferrals.incrementAndGet();}

    /**
     * <p>The test rounds deferred since the last paired-pool rebuild.
     *
     * @return the post-kick deferral count
     * @since 0.9.72+
     */
    public int getPostKickDeferrals() {return _postKickDeferrals.get();}

    /**
     * <p>Stop counting post-kick deferrals, because the paired pool was rebuilt.
     *
     * @since 0.9.72+
     */
    public void clearPostKickDeferrals() {_postKickDeferrals.set(0);}

    /**
     * <p>Count one round excused because the partner leg was the suspect half.
     *
     * @return the partner deferrals counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpPartnerDeferrals() {return _partnerDeferrals.incrementAndGet();}

    /**
     * <p>The rounds excused for a suspect partner leg.
     *
     * @return the partner deferral count
     * @since 0.9.72+
     */
    public int getPartnerDeferrals() {return _partnerDeferrals.get();}

    /**
     * <p>Stop counting rounds excused for a suspect partner leg, because the
     * failure was charged or the tunnel passed.
     *
     * @since 0.9.72+
     */
    public void clearPartnerDeferrals() {_partnerDeferrals.set(0);}

    /**
     * <p>Count one round deferred because the reply partner was already implicated.
     *
     * @return the reply-partner deferrals counted so far, including this one
     * @since 0.9.72+
     */
    public int bumpReplyPartnerDeferrals() {return _replyPartnerDeferrals.incrementAndGet();}

    /**
     * <p>The rounds excused for an implicated reply partner.
     *
     * @return the reply-partner deferral count
     * @since 0.9.72+
     */
    public int getReplyPartnerDeferrals() {return _replyPartnerDeferrals.get();}

    /**
     * <p>Stop counting rounds excused for an implicated reply partner.
     *
     * @since 0.9.72+
     */
    public void clearReplyPartnerDeferrals() {_replyPartnerDeferrals.set(0);}

    /**
     * <p>Mark the tunnel as GOOD, recording the latency of the successful test.
     * Clears any last-chance admission — the test settled, so the early-expiry
     * gate no longer needs the bypass.  Does NOT clear the soft streak: a test
     * exercises the test path, not the data path.
     * <p>
     * Does NOT clear the first-hop send-failure streak.  A passing test is
     * evidence the peer is not dead, but not evidence it is not flaky — a
     * flaky first hop that alternates fail/pass/fail/pass would never reach
     * the failure threshold if each pass reset the streak.  The 60s decay
     * window (FIRST_HOP_FAILURE_WINDOW_MS) already ages the streak naturally,
     * so a genuinely dead peer's old failures expire without making
     * accumulation impossible for a merely flaky one.
     */
    public void testSuccessful(int ms) {
        _failures.set(0);
        _recentTestExemptions.set(0);
        _testStatus = TunnelTestStatus.GOOD;
        clearLastChanceAdmission();
        addLatencySample(ms);
    }

    /**
     * <p>Did we reuse this tunnel?
     * @since 0.8.11
     */
    public boolean wasReused() {return _reused;}

    /**
     * <p>Note that we reused this tunnel.
     * @since 0.8.11
     */
    public void setReused() {_reused = true;}

    /**
     * <p>Outbound message priority - for outbound tunnels only.
     * @return -25 to +25, default 0
     * @since 0.9.4
     */
    public int getPriority() {return _priority;}

    /**
     * <p>Outbound message priority - for outbound tunnels only.
     * @param priority -25 to +25, default 0
     * @since 0.9.4
     */
    public void setPriority(int priority) {_priority = priority;}

    /**
     * <p>Key and IV to encrypt the reply sent for the tunnel creation crypto.
     *
     * @param hop the hop number, gateway is 0
     * @param key the key to encrypt the reply with
     * @param iv the 16 byte IV
     * @throws IllegalArgumentException if iv not 16 bytes
     * @since 0.9.48 moved from HopConfig
     */
    public void setAESReplyKeys(int hop, SessionKey key, byte[] iv) {
        if (iv.length != REPLY_IV_LENGTH) {throw new IllegalArgumentException();}
        _AESReplyKeys[hop] = key;
        _AESReplyIVs[hop] = iv;
    }

    /**
     * <p>Key to encrypt the reply sent for the tunnel creation crypto.
     * Null for short build record.
     *
     * @param hop the hop number, gateway is 0
     * @return key or null
     * @throws IllegalArgumentException if iv not 16 bytes
     * @since 0.9.48 moved from HopConfig
     */
    public SessionKey getAESReplyKey(int hop) {return _AESReplyKeys[hop];}

    /**
     * <p>IV used to encrypt the reply sent for the tunnel creation crypto.
     * Null for short build record.
     *
     * @param hop the hop number, gateway is 0
     * @return 16 bytes or null
     * @since 0.9.48 moved from HopConfig
     */
    public byte[] getAESReplyIV(int hop) {return _AESReplyIVs[hop];}

    /**
     * <p>Checksum for blank record.
     * @return the blank hash
     * @since 0.9.48
     */
    public Hash getBlankHash() {return _blankHash;}

    /**
     * <p>Checksum for blank record.
     *
     * @param h the hash to use for a blank record
     * @since 0.9.48
     */
    public void setBlankHash(Hash h) {_blankHash = h;}

    /**
     * <p>The latency of the last completed test.
     * @param ms latency in milliseconds
     * @since 0.9.68+
     */
    public void setLastLatency(int ms) {
        addLatencySample(ms);
    }

    /**
     * <p>The last recorded test latency.
     *
     * @return latency in milliseconds, or -1 if not available
     * @since 0.9.68+
     */
    public int getLastLatency() {
        return _lastLatency;
    }

    /**
     * <p>Add a latency sample from a test result.
     * @param ms latency in milliseconds
     * @since 0.9.69+
     */
    public synchronized void addLatencySample(int ms) {
        _latencyHistory[_latencyIdx] = ms;
        _latencyIdx = (_latencyIdx + 1) % LATENCY_SAMPLE_SIZE;
        if (_latencyCount < LATENCY_SAMPLE_SIZE) _latencyCount++;
        _lastLatency = ms;
    }

    /**
     * <p>The average latency of the last 3 tests.
     * @return average latency in ms, or -1 if no tests yet
     * @since 0.9.69+
     */
    public int getAverageLatency() {
        int count = _latencyCount;
        if (count == 0) return -1;
        int samples = Math.min(count, LATENCY_SAMPLE_SIZE);
        int sum = 0;
        for (int i = 0; i < samples; i++) sum += _latencyHistory[i];
        return sum / samples;
    }

    /**
     * <p>Whether at least 3 latency samples have been collected.
     *
     * @return true if we have at least 3 latency samples
     * @since 0.9.69+
     */
    public boolean hasEnoughLatencyTests() {
        return _latencyCount >= LATENCY_SAMPLE_SIZE;
    }

    /**
     * <p>Whether the tunnel needs an expedited test due to slow detection.
     *
     * @return true if tunnel needs an expedited test due to slow detection
     * @since 0.9.69+
     */
    public boolean needsExpeditedTest() { return _needsExpeditedTest; }

    /**
     * <p>Clear the expedited test flag after running the expedited test.
     * @since 0.9.69+
     */
    public void clearExpeditedTest() { _needsExpeditedTest = false; }

    /**
     * <p>The tunnel appeared slow, so flag it for an expedited test.
     * @since 0.9.69+
     */
    public void requestExpeditedTest() { _needsExpeditedTest = true; }

    /**
     * <p>The current test status of this tunnel for UI display.
     * @return the current test status (UNTESTED, TESTING, GOOD, FAILING, or FAILED)
     * @since 0.9.68+
     */
    public TunnelTestStatus getTestStatus() {
        return _testStatus;
    }

    /**
     * <p>Called when a test is started.
     * @since 0.9.68+
     */
    public void setTestStarted() {
        _testStatus = TunnelTestStatus.TESTING;
        _testStartedAt = System.currentTimeMillis();
    }

    /**
     * <p>When a test round last claimed this tunnel.
     * <p>The stamp is written by {@link #setTestStarted()}, so a TESTING standing
     * with a stamp older than any round can still be running belongs to a round
     * that ended without writing a verdict - a job dropped on a shutdown path, a
     * callback that never fired. It is not the age of the TESTING status itself: a
     * retest re-stamps the tunnel each time it dispatches, so a live round keeps
     * the stamp young.
     *
     * @return the wall-clock ms of the most recent round claim, 0 if never claimed
     * @since 0.9.72+
     */
    public long getTestStartedAt() {return _testStartedAt;}

    /**
     * <p>Return the standing to what it was before a round claimed the tunnel.
     * <p>A round flips the standing to TESTING and may then give up - no partner
     * leg, no test slot, nothing dispatched - and TESTING left behind reads as a
     * verdict on its way when none exists. This records no verdict of its own: it
     * only undoes {@link #setTestStarted()}. The failure counters are deliberately
     * untouched, so a tunnel that has been failing rounds keeps its ladder.
     *
     * @param prior the standing to return to, ignored if null
     * @since 0.9.72+
     */
    public void restoreTestStanding(TunnelTestStatus prior) {
        if (prior != null) {_testStatus = prior;}
    }

    /**
     * <p>Called when a test fails.
     * Updates the test status based on consecutive failure count.
     * Only mark as FAILED after MAX_CONSECUTIVE_TEST_FAILURES (3) failures -
     * before that, it's just FAILING and still counts as a valid tunnel.
     * @since 0.9.68+
     */
    public void setTestFailed() {
        int failures = _failures.get();
        if (failures >= MAX_CONSECUTIVE_TEST_FAILURES) {
            _testStatus = TunnelTestStatus.FAILED;
        } else if (failures >= 1) {
            _testStatus = TunnelTestStatus.FAILING;
        } else {
            _testStatus = TunnelTestStatus.GOOD;
        }
    }

    /**
     * <p>Mark the tunnel FAILING regardless of the hard-failure counter.
     * {@link #setTestFailed} derives the status from {@code _failures}, so
     * it reports GOOD for a tunnel retained on soft send timeouts alone —
     * which would leave the tunnel selectable and hold its slot in the pool's
     * good-tunnel accounting while it keeps timing out.
     *
     * @since 0.9.71+
     */
    public void setTestFailing() {
        _testStatus = TunnelTestStatus.FAILING;
    }

    /**
     * <p>Mark tunnel as scheduled for early expiry (pruned from pool).
     * Revokes any last-chance admission — the pool decided to retire it.
     * @since 0.9.69+
     */
    public void setTestTooSlow() {
        _testStatus = TunnelTestStatus.TOO_SLOW;
        clearLastChanceAdmission();
    }

    /**
     * <p>Mark tunnel as scheduled for early expiry due to pool being over budget.
     * Revokes any last-chance admission — the pool decided to retire it.
     * @since 0.9.69+
     */
    public void setTestOverBudget() {
        _testStatus = TunnelTestStatus.OVER_BUDGET;
        clearLastChanceAdmission();
    }

    /**
     * <p>Why a tunnel that would normally be dropped by the early-expiry gate
     * was instead admitted for one last-chance test.  The admission is a
     * snapshot of intent taken when the pool offers the test, so the gate
     * cannot silently revoke it mid-schedule.
     *
     * @since 0.9.71+
     */
    public enum LastChanceReason {
        /** <p>Not admitted for a last-chance test (the default). */
        NONE,
        /** <p>Stale UNTESTED tunnel kept by the pool sweep for one first test. */
        STALE_UNTESTED
    }

    /** <p>Reason the tunnel was given a last chance. */
    private volatile LastChanceReason _lastChanceReason = LastChanceReason.NONE;
    /** <p>Deadline of the last chance window. */
    private volatile long _lastChanceDeadline;
    /** <p>When the tunnel entered the last chance window. */
    private volatile long _lastChanceAdmission;

    /**
     * <p>Admit this tunnel for a last-chance test despite its remaining life
     * being inside the early-expiry window.  The deadline is snapshotted
     * from the expiration at admission time so later pool state changes
     * cannot extend it. Natural expiry still bounds it.
     *
     * @param now current wall-clock time (ms)
     * @param reason why the tunnel was admitted; {@code null} clears
     * @since 0.9.71+
     */
    public void admitLastChance(long now, LastChanceReason reason) {
        if (reason == null || reason == LastChanceReason.NONE) {
            clearLastChanceAdmission();
            return;
        }
        _lastChanceAdmission = now;
        _lastChanceDeadline = _expiration;
        _lastChanceReason = reason;
    }

    /**
     * <p>Is a last-chance test admission still valid at {@code now}?  Only
     * expiration shortens the window. The snapshot deadline prevents a
     * re-read of a later expiration from extending it, and
     * {@link #clearLastChanceAdmission} revokes it once the test settles.
     *
     * @param now current wall-clock time (ms)
     * @return true if an unexpired admission is in effect
     * @since 0.9.71+
     */
    public boolean isLastChanceAdmitted(long now) {
        LastChanceReason reason = _lastChanceReason;
        if (reason == null || reason == LastChanceReason.NONE) {return false;}
        return now <= _lastChanceDeadline && now < _expiration;
    }

    /**
     * <p>Why this tunnel was admitted for a last-chance test.
     * @return the reason, never null ({@link LastChanceReason#NONE} when absent)
     * @since 0.9.71+
     */
    public LastChanceReason getLastChanceReason() {
        LastChanceReason reason = _lastChanceReason;
        return reason != null ? reason : LastChanceReason.NONE;
    }

    /**
     * <p>When the last-chance admission expires (deadline snapshot).
     * @return the deadline (ms), or 0 if never admitted
     * @since 0.9.71+
     */
    public long getLastChanceDeadline() {return _lastChanceDeadline;}

    /**
     * <p>When the last-chance admission was granted (ms), or 0 if never.
     *
     * @return the admission time in ms, 0 when never admitted
     * @since 0.9.71+
     */
    public long getLastChanceAdmission() {return _lastChanceAdmission;}

    /**
     * <p>Revoke the last-chance admission (test settled, or no longer needed).
     * @since 0.9.71+
     */
    public void clearLastChanceAdmission() {
        _lastChanceReason = LastChanceReason.NONE;
        _lastChanceDeadline = 0;
        _lastChanceAdmission = 0;
    }

    /**
     * <p>The number of consecutive test failures.
     * @return the count of consecutive failures
     * @since 0.9.68+
     */
    public int getConsecutiveFailures() {
        return _failures.get();
    }

    /**
     * <p>The ECIES reply key and associated data for the given hop.
     *
     * @param hop the hop number, gateway is 0
     * @param key the reply key
     * @param ad the associated data
     * @since 0.9.48
     */
    public void setChaChaReplyKeys(int hop, SessionKey key, byte[] ad) {
        if (_ChaReplyKeys == null) {
            _ChaReplyKeys = new SessionKey[_config.length];
            _ChaReplyADs = new byte[_config.length][];
        }
        _ChaReplyKeys[hop] = key;
        _ChaReplyADs[hop] = ad;
    }

    /**
     * <p>Is it an ECIES hop?
     *
     * @param hop the hop number, gateway is 0
     * @return whether e c
     * @since 0.9.48
     */
    public boolean isEC(int hop) {
        if (_ChaReplyKeys == null) {return false;}
        return _ChaReplyKeys[hop] != null;
    }

    /**
     * <p>The ECIES reply key for the given hop, or null.
     *
     * @param hop the hop number, gateway is 0
     * @return the cha cha reply key
     * @since 0.9.48
     */
    public SessionKey getChaChaReplyKey(int hop) {
        if (_ChaReplyKeys == null) {return null;}
        return _ChaReplyKeys[hop];
    }

    /**
     * <p>The ECIES reply associated data for the given hop, or null.
     *
     * @param hop the hop number, gateway is 0
     * @return the cha cha reply a d
     * @since 0.9.48
     */
    public byte[] getChaChaReplyAD(int hop) {
        if (_ChaReplyADs == null) {return null;}
        return _ChaReplyADs[hop];
    }

    /**
     * <p>ECIES short OBEP record only.
     *
     * @param keys the one time session carrying the short reply keys
     * @since 0.9.51
     */
    public void setGarlicReplyKeys(OneTimeSession keys) {_garlicReplyKeys = keys;}

    /**
     * <p>ECIES short OBEP record only.
     * @return null for ElGamal or ECIES long record or non-OBEP
     * @since 0.9.51
     */
    public OneTimeSession getGarlicReplyKeys() {return _garlicReplyKeys;}

    /**
     * <p>Human-readable description of the tunnel, its peers, and its state.
     */
    @Override
    public String toString() {
        // H0:1235 -> H1:2345 -> H2:2345
        if (_log == null) {_log = _context.logManager().getLog(TunnelCreatorConfig.class);}
        StringBuilder buf = new StringBuilder(toShortString());
        if (_log.shouldInfo()) {
            buf.append("\n* Gateway: ");
            for (int i = 0; i < _peers.length; i++) {
                buf.append("[" + _peers[i].toBase64().substring(0,6) + "]");
                buf.append(isEC(i) ? " EC:" : " ElG:");
                long id = _config[i].getReceiveTunnelId();
                if (id != 0) {
                    // don't show for "me" at OBGW or IBEP
                    if (!_isInbound || i != _peers.length - 1) {buf.append(isEC(i) ? " EC:" : " ElG:");}
                    else {buf.append(' ');}
                    buf.append(id);
                } else {buf.append(" local");}
                id = _config[i].getSendTunnelId();
                if (id != 0) {buf.append('.').append(id);}
                else if (_isInbound || i == 0) {buf.append(".local");}
                if (i + 1 < _peers.length) {buf.append(" -> ");}
            }
            if (_lastTransferredTime > 0)
                buf.append("\n* Last traffic: ").append(DataHelper.formatTime(_lastTransferredTime));
            buf.append("\n* Expires: ").append(DataHelper.formatTime(_expiration));
            if (_replyMessageId > 0) {buf.append(" * Reply MsgID: ").append(_replyMessageId);}
            int msgs = _messagesProcessed.get();
            if (msgs > 0) {
                buf.append(" with ").append(msgs).append(" messages (")
                   .append(_verifiedBytesTransferred.sum()).append(" bytes)");
            }
        }
        return buf.toString();
    }

    /**
     * <p>The tunnel's own name for log output - the nickname and short destination
     * in brackets, with no role or class prefix, for a sentence that already
     * says what kind of tunnel it is. {@link #toShortString()} is this with the
     * prefix added, so the two cannot drift apart.
     * <p>The nickname is left unbracketed and the hash bracketed on its own.
     * Brackets in a log line are reserved for hashes, and the console linkifier
     * reads a bracketed token as a lease set, so a pair holding both a name and
     * a hash links to nothing.
     *
     * @return " nick [hash]" or " [hash]", or "" for an exploratory tunnel,
     *         which has no destination to name
     * @since 0.9.72+
     */
    public String toShortName() {
        if (_destination == null) {return "";}
        StringBuilder buf = new StringBuilder(32);
        String nick = PeerLogFormatter.nickname(_destinationNickname);
        if (nick != null) {buf.append(' ').append(nick);}
        buf.append(" [").append(_destination.toShortBase32()).append(']');
        return buf.toString();
    }

    /**
     * <p>Compact one-line tunnel identifier for log output: role, client or
     * exploratory, nickname and short destination. No hop list, no newlines.
     *
     * @return the role, class, nickname and short destination, on one line
     * @since 0.9.71+
     */
    public String toShortString() {
        StringBuilder buf = new StringBuilder(64);
        if (_isInbound) {buf.append("Inbound");}
        else {buf.append("Outbound");}
        if (_destination == null) {buf.append(" Exploratory tunnel");}
        else {
            buf.append(" Client tunnel");
            buf.append(toShortName());
        }
        int fails = _failures.get();
        if (fails > 1) {buf.append(" (").append(fails).append(" consecutive failures)");}
        return buf.toString();
    }

    /**
     * <p>Render every hop, its peer, and its tunnel IDs, for a full description.
     * <p>It ends with the garlic reply key and tag, so DEBUG only - never log
     * the result at INFO or above.
     *
     * @return the multi-line description, never null
     * @since 0.9.51
     */
    public String toStringFull() {
        StringBuilder buf = new StringBuilder(1024);
        buf.append(toString());
        for (int i = 0; i < _peers.length; i++) {
            if (i == 0) {buf.append("\n* Gateway ");}
            else if (i == _peers.length - 1) {buf.append("\n* Endpoint ");}
            else {buf.append("\n* Hop ").append(i);}
            buf.append(": ").append(_config[i]);
        }
        if (_garlicReplyKeys != null) {
            buf.append("\n* Garlic Reply Key: ").append(_garlicReplyKeys.key);
            buf.append("\n* Tag: ").append(_garlicReplyKeys.rtag);
        }
        return buf.toString();
    }

}
