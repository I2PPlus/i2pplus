package net.i2p.client.streaming.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Hash;
import net.i2p.util.ConvertToHash;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Define the current options for the con (and allow custom tweaking midstream).
 * <p>Static fields with {@code volatile} and class-level setters (e.g.,
 * {@link #setInitialRTO(int)}, {@link #setMaxWindowSize(int)}) are
 * globally shared and adjusted by the Tuner.  Per-connection fields are
 * copied from these globals when a new {@code Connection} is created.
 */
class ConnectionOptions extends I2PSocketOptionsImpl {
    /** <p>Connect delay. */
    private int _connectDelay;
    /** <p>Fully signed. */
    private boolean _fullySigned;
    /** <p>Answer pings. */
    private boolean _answerPings;
    /** <p>Window size. */
    private volatile int _windowSize;
    /** <p>Connection traffic profile (only bulk supported). */
    private int _profile;
    /** <p>Smoothed rtt. Volatile: read from the throttle/retransmit hot path
     * (writer thread, timer thread, reader thread) without the monitor the
     * compound methods still use. */
    private volatile int _smoothedRtt;
    /** <p>Min rtt. Unknown until the first sample: seeding the floor with a
     * guess (e.g. the initial RTT) would fabricate a minimum on any path whose
     * real floor is higher, and _minRtt feeds the bandwidth-derived ssthresh
     * floor. Like mainline: Integer.MAX_VALUE until {@link #updateRTT(int)} narrows it. */
    private volatile int _minRtt = Integer.MAX_VALUE;
    /** <p>Rtt deviation. */
    private volatile int _rttDeviation;
    /**
     * <p>Time for this connection to put one full congestion window on the fabric at
     * its current pacing rate, in ms; 0 when there is no pacing evidence.
     * Published by {@code Connection.updatePacingRate()} whenever the window or
     * the RTT moves, and read by {@link #pathRttCeilingMs()} - see
     * {@link #rtoHeadroomMs(int, long)} for why a paced sender's ceiling is not
     * its round trip.
     */
    private volatile long _pacingEmissionMs;
    /**
     * <p>Retransmit timeout. Seeded from the path estimate through
     * {@link #initialRtoMs(int)}, not from the standalone initial-RTO constant -
     * see that method for why the two disagree.
     */
    private volatile int _retransmitTimeout = initialRtoMs(DEFAULT_INITIAL_RTT);
    /** <p>Retransmit delay. */
    private int _retransmitDelay;
    /** <p>Ack delay. */
    private int _ackDelay;
    /** <p>Max message size. */
    private int _maxMessageSize;
    /** <p>Max initial message size. */
    private int _maxInitialMessageSize;
    /** <p>Max resends. */
    private int _maxResends;
    /**
     * <p>Per-packet resend budget for a stream that has already made forward
     * progress; 0 derives it as four times {@link #_maxResends}. See
     * PROP_ESTABLISHED_MAX_RESENDS.
     */
    private int _establishedMaxResends;
    /** <p>Wall-clock ms an established connection may hold an unacked packet; see PROP_STALL_GIVEUP_MS. */
    private long _stallGiveupMs = DEFAULT_STALL_GIVEUP_MS;
    /** <p>Inactivity timeout. */
    private int _inactivityTimeout;
    /** <p>Inactivity action. */
    private int _inactivityAction;
    /** <p>Inbound buffer size. */
    private volatile int _inboundBufferSize;
    /** <p>Max window size. */
    private volatile int _maxWindowSize;
    /** <p>Congestion avoidance growth rate factor. */
    private volatile int _congestionAvoidanceGrowthRateFactor;
    /** <p>Slow start growth rate factor. */
    private volatile int _slowStartGrowthRateFactor;
    /** <p>Access list enabled. */
    private volatile boolean _accessListEnabled;
    /** <p>Black list enabled. */
    private volatile boolean _blackListEnabled;
    /** <p>Access list. */
    private Set<Hash> _accessList;
    /** <p>Black list. */
    private Set<Hash> _blackList;
    /** <p>Max conns per minute. */
    private volatile int _maxConnsPerMinute;
    /** <p>Max conns per hour. */
    private volatile int _maxConnsPerHour;
    /** <p>Max conns per day. */
    private volatile int _maxConnsPerDay;
    /** <p>Max total conns per minute. */
    private volatile int _maxTotalConnsPerMinute;
    /** <p>Max total conns per hour. */
    private volatile int _maxTotalConnsPerHour;
    /** <p>Max total conns per day. */
    private volatile int _maxTotalConnsPerDay;
    /** <p>Per-connection passive flush delay; &lt;= 0 means use Tuner-managed global default. */
    private volatile int _passiveFlushDelay;
    /** <p>Max conns. */
    private volatile int _maxConns;
    /** <p>Disable reject log. */
    private volatile boolean _disableRejectLog;
    /** <p>Limit action. */
    private volatile String _limitAction;
    /** <p>Tags to send. */
    private volatile int _tagsToSend;
    /** <p>Tag threshold. */
    private volatile int _tagThreshold;

    /** <p>Prevents RTO overshoot from rapid RetransmitEvent + ResendPacketEvent double-fires. */
    private long _lastRtoDoubleTime;

    /**
     * <p>Nanosecond time source for the RTO-doubling gap.
     * <p>Package-visible and replaceable so the gap can be tested without burning
     * real time: the guard is {@link #MIN_RTO_DOUBLE_GAP_MS} at minimum, so a
     * test that exercises it honestly has to wait a second per iteration.
     */
    java.util.function.LongSupplier _nanoTime = System::nanoTime;

    /** <p>Hybrid byte+packet buffer limit; default 1024 for optimal performance. */
    private volatile int _maxPacketCount = 1024;

    /** <p>RTT initialization state machine. */
    private enum RttState {
        /** <p>No sample yet; {@link #computeRTO} has nothing to derive a timer from. */
        INIT,
        /** <p>One sample seeded the smoother directly, with deviation guessed as half of it. */
        FIRST,
        /** <p>RFC 6298 smoothing, entered on the second sample or by {@link #loadFromCache}. */
        STEADY
    }

    /** <p>Synchronizes access to the RTT state. */
    private RttState _rttState = RttState.INIT;

    /** <p>No action taken when inactivity timeout fires. */
    public static final int INACTIVITY_ACTION_NOOP = 0;
    /** <p>Disconnect the connection when inactivity timeout fires. */
    public static final int INACTIVITY_ACTION_DISCONNECT = 1;
    /** <p>Send a keepalive when inactivity timeout fires. */
    public static final int INACTIVITY_ACTION_SEND = 2;

    /** <p>RFC 6298 RTT smoothing constants. */
    private static final float RTT_ALPHA = 1.0f/8;
    /** <p>Rtt beta. */
    private static final float RTT_BETA = 1.0f/4;
    /** <p>Rtt kappa. */
    private static final float RTT_KAPPA = 4;

    /**
     * <p>Minimum gap enforced between RTO doublings. Floors the once-per-RTT
     * guard in {@link #doubleRTO} so a degenerately small smoothed RTT
     * cannot make the guard a no-op.
     * @since 0.9.71+
     */
    static final long MIN_RTO_DOUBLE_GAP_MS = 1000;

    /**
     * <p>Per-socket override for the initial RTO. I2PSnark and the IRC client use it
     * to ask for a longer first timeout than the router-wide value, and a value
     * here wins outright over the seed {@link #initialRtoMs(int)} derives.
     */
    static final String PROP_INITIAL_RTO = "i2p.streaming.initialRTO";

    /**
     * <p>How long an established connection may keep a packet in flight with no forward
     * progress before it is force-closed, in ms.
     * <p>Deliberately its own setting rather than a product of {@code maxResends} and
     * {@code maxRTO}. {@code maxResends} is the per-<em>packet</em> budget and governs
     * loss tolerance; multiplying it by an RTO cap produced a four-minute connection
     * lifetime as a side effect of a loss-tolerance knob. While the client tunnel pool
     * is short of healthy tunnels, every second a dead stream is held is a second it
     * occupies capacity that a live stream needs, and the resulting reconnects starve
     * the pool further. Ninety seconds still rides out several firings past the RTO
     * cap, so a genuinely transient loss survives.
     */
    static final String PROP_STALL_GIVEUP_MS = "i2p.streaming.stallGiveupMs";

    /**
     * <p>Default initial RTO (ms) before any RTT measurement, and the ceiling on the
     * seed a connection starts with - see {@link #initialRtoMs(int)}, which caps
     * this by what the initial RTT estimate justifies and puts the result through
     * the resend-delay bounds. 9000 accommodates typical I2P RTT up to ~6s without
     * premature SYN retransmit, matching i2pd's INITIAL_RTO, and it is the blind
     * SYN-phase interval {@code Connection#getSynRetransmitInterval()} sizes the
     * handshake from. The Tuner adjusts this adaptively based on network conditions.
     *
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int defaultInitialRTO = 9000;

    /**
     * <p>Retransmit timeout in ms armed before any RTT measurement exists.
     * @return the initial RTO in ms
     */
    static int getInitialRTO() { return defaultInitialRTO; }
    /**
     * <p>Retransmit timeout in ms used before any RTT measurement, clamped to [500, 30000].
     * @param val the initial RTO in ms
     */
    static void setInitialRTO(int val) { defaultInitialRTO = Math.max(500, Math.min(30000, val)); }

    /**
     * <p>Default 8000 accommodates RTT up to ~4s with standard TCP deviation.
     * Shorter than the historical 30000 so a stalled path costs less: a lost
     * packet blocks the stream head-of-line until its RTO backoff expires, and
     * the Tuner only tightens this on paths that keep confirming sends. On a
     * dead path (no confirmTime events) the Tuner sees no signal, so the code
     * default IS the retransmit pace and the zombie-window backstop
     * (maxResends * maxRTO) for that path. 8000 keeps each loss stall modest
     * and the default 30-resend backstop (~4 min) inside a range a recovered
     * path can still resume from, instead of the 15-min hang the 30s default
     * gave. Tuner may raise this for very high-latency networks.
     */
    private static volatile int maxRTO = 8000;

    /**
     * <p>Highest any RTO ceiling may reach, in ms — the ceiling the setters apply and
     * the bound {@link #rtoCeilingFor(int, int)} holds a path's own RTT evidence
     * inside, so one pathological sample cannot make a timer unbounded.
     *
     * @since 0.9.72+
     */
    static final int MAX_RTO_CEILING_MS = 60000;

    /**
     * <p>Lowest retransmit timer any connection may be given, in ms. It holds a path
     * with a degenerate smoothed RTT — a loopback eepsite, a TCB-cache seed — off a
     * retransmit storm, and it is the same bound {@link #setMinResendDelay(int)}
     * applies to the router-wide floor, so the stack has one minimum retransmit
     * interval rather than two that can disagree.
     *
     * @since 0.9.72+
     */
    static final int RTO_FLOOR_MIN_MS = 100;

    /**
     * <p>Ceiling the RTO backoff in {@link #doubleRTO} may reach.
     * @return the max RTO in ms
     * @since 0.9.70+
     */
    public static int getMaxRTOStatic() { return maxRTO; }
    /**
     * <p>Ceiling on the backed-off RTO in ms, clamped to [1000, 60000].
     * <p>This stores the setting. The ceiling a connection actually backs off to is
     * {@link #effectiveMaxRTO()}, which is bounded by the resend-delay ceiling
     * {@link #computeRTO} applies. Bounding it here instead rewrote the value the
     * Tuner had just chosen: with the resend-delay ceiling at 2856ms on a measured
     * live router, every raise of this parameter landed back at 2856 the moment it
     * was set, and lifting the resend-delay ceiling afterwards did not undo the
     * rewrite — the pair ratcheted down together and could only come back up one
     * knob at a time. Bounding at the point of use makes the order the Tuner
     * applies its two parameters in irrelevant.
     * @param val the max RTO in ms
     * @since 0.9.70+
     */
    public static void setMaxRTO(int val) {
        maxRTO = Math.max(1000, Math.min(MAX_RTO_CEILING_MS, val));
    }

    /**
     * <p>The RTO backoff ceiling a connection actually gets: this parameter, bounded
     * by the resend-delay ceiling {@link #computeRTO} applies to an RTT-derived
     * RTO, so a backoff cannot outgrow the timer it is a backoff of.
     * <p>The two are one ladder, not two independent controls, and both are
     * Tuner-driven: on the measured live router they read the same 2856ms against
     * defaults of 8000 and 20000. Read this, not {@link #getMaxRTOStatic()}, for
     * any decision about how long a resend actually waits.
     *
     * @return the effective backoff ceiling in ms
     * @since 0.9.72+
     */
    static int effectiveMaxRTO() {
        return Math.min(maxRTO, maxResendDelay);
    }

    /** <p>RTO multiplier as percentage (e.g. 120 = 1.2x), clamped to [100, 500]. */
    static final String PROP_RTO_MULTIPLIER = "i2p.streaming.rtoMultiplier";

    /**
     * <p>Growth factor {@link #doubleRTO} applies to the RTO on congestion, as a
     * percentage; 100 means no growth, so the floor is 1.0x.
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int rtoMultiplier = 120;

    /**
     * <p>Factor {@link #doubleRTO} scales the RTO by on congestion.
     * @return the multiplier percentage (120 = 1.2x)
     * @since 0.9.70+
     */
    static int getRTOMultiplier() { return rtoMultiplier; }
    /**
     * <p>RTO backoff factor as a percentage, clamped to [100, 500].
     * @param val the multiplier percentage (100 = no growth)
     * @since 0.9.70+
     */
    static void setRTOMultiplier(int val) { rtoMultiplier = Math.max(100, Math.min(500, val)); }

    /** <p>Min resend delay. */
    private static volatile int minResendDelay = 100;

    /**
     * <p>Floor {@link #computeRTO} clamps the computed RTO to.
     * @return the min resend delay in ms
     * @since 0.9.70+
     */
    public static int getMinResendDelayStatic() { return minResendDelay; }
    /**
     * <p>Floor on the computed RTO in ms, clamped to [100, 5000].
     * Must not exceed the max resend delay, so this also raises the max
     * resend delay if the new minimum would exceed it — the pair can never be
     * inverted no matter what order the Tuner applies the values in.
     * @param val the min resend delay in ms
     * @since 0.9.70+
     */
    public static void setMinResendDelay(int val) {
        minResendDelay = Math.max(100, Math.min(5000, val));
        if (minResendDelay > maxResendDelay)
            maxResendDelay = minResendDelay;
    }

    /**
     * <p>
     * Max resend delay (ms). Raised to 20000 to accommodate high-RTT paths without premature retransmit
     * while still providing faster recovery than the 30000 default.
     */
    private static volatile int maxResendDelay = 20000;

    /**
     * <p>Ceiling {@link #computeRTO} clamps the computed RTO to.
     * @return the max resend delay in ms
     * @since 0.9.70+
     */
    public static int getMaxResendDelayStatic() { return maxResendDelay; }
    /**
     * <p>Ceiling on the computed RTO in ms, clamped to [1000, 60000].
     * Never drops below the min resend delay — the min is lowered to match,
     * keeping the [minResendDelay, maxResendDelay] clamp in {@link #computeRTO}
     * well-ordered regardless of the order the values are applied in.
     * @param val the max resend delay in ms
     * @since 0.9.70+
     */
    public static void setMaxResendDelay(int val) {
        maxResendDelay = Math.max(1000, Math.min(60000, val));
        if (minResendDelay > maxResendDelay)
            minResendDelay = maxResendDelay;
    }

    /**
     * <p>Instance-scoped view of the global minimum resend delay.
     * @return the min resend delay in ms
     */
    private int getMinResendDelay() { return minResendDelay; }
    /**
     * <p>Instance-scoped view of the global maximum resend delay.
     * @return the max resend delay in ms
     */
    private int getMaxResendDelay() { return maxResendDelay; }

    /** <p>Delay before starting connection setup, in ms. */
    public static final String PROP_CONNECT_DELAY = "i2p.streaming.connectDelay";
    /** <p>See {@link I2PSocketOptions#PROP_MAX_CONNECT_TIMEOUT}. */
    public static final String PROP_MAX_CONNECT_TIMEOUT = I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT;
    /** <p>Maximum size of a streaming message, in bytes. */
    public static final String PROP_MAX_MESSAGE_SIZE = "i2p.streaming.maxMessageSize";
    /** <p>Maximum number of times a message is resent. */
    public static final String PROP_MAX_RESENDS = "i2p.streaming.maxResends";

    /**
     * <p>Per-packet resend budget for a stream that has already acknowledged data.
     * 0 (the default) derives it as four times {@link #PROP_MAX_RESENDS}. The
     * connect-phase budget is what gives up on a dead path; an established
     * stream may carry a temporary path hole, but not indefinitely - without a
     * ceiling a single stuck head-of-line packet is retransmitted until the
     * wall-clock backstop closes the stream, measured at 181 sends of one
     * packet in 90s.
     * @since 0.9.72+
     */
    public static final String PROP_ESTABLISHED_MAX_RESENDS = "i2p.streaming.establishedMaxResends";
    /** <p>Initial delay before retransmitting, in ms. */
    public static final String PROP_INITIAL_RESEND_DELAY = "i2p.streaming.initialResendDelay";
    /** <p>Initial delay before sending an ACK, in ms. */
    public static final String PROP_INITIAL_ACK_DELAY = "i2p.streaming.initialAckDelay";
    /**
     * <p>Divisor applied to a stream's smoothed RTT to cap that ACK wait, in ms;
     * 0 leaves the configured delay uncapped.
     * @since 0.9.72+
     */
    public static final String PROP_ACK_DELAY_RTT_DIVISOR = "i2p.streaming.ackDelayRttDivisor";
    /** <p>Initial congestion window size (messages in flight). */
    public static final String PROP_INITIAL_WINDOW_SIZE = "i2p.streaming.initialWindowSize";
    /** <p>Idle time before inactivity action fires, in ms. */
    public static final String PROP_INACTIVITY_TIMEOUT = "i2p.streaming.inactivityTimeout";
    /** <p>Action to take on inactivity timeout. */
    public static final String PROP_INACTIVITY_ACTION = "i2p.streaming.inactivityAction";
    /** <p>Maximum congestion window size. */
    public static final String PROP_MAX_WINDOW_SIZE = "i2p.streaming.maxWindowSize";
    /** <p>Congestion avoidance window growth rate factor. */
    public static final String PROP_CONGESTION_AVOIDANCE_GROWTH_RATE_FACTOR = "i2p.streaming.congestionAvoidanceGrowthRateFactor";
    /** <p>Slow start window growth rate factor. */
    public static final String PROP_SLOW_START_GROWTH_RATE_FACTOR = "i2p.streaming.slowStartGrowthRateFactor";
    /** <p>Whether to respond to ping messages. */
    public static final String PROP_ANSWER_PINGS = "i2p.streaming.answerPings";
    /** <p>Enable destination access list filtering. */
    public static final String PROP_ENABLE_ACCESS_LIST = "i2cp.enableAccessList";
    /** <p>Enable destination blacklist filtering. */
    public static final String PROP_ENABLE_BLACKLIST = "i2cp.enableBlackList";
    /** <p>Comma-separated list of allowed or blocked destination hashes. */
    public static final String PROP_ACCESS_LIST = "i2cp.accessList";
    /** <p>Max connections per minute from a single peer. */
    public static final String PROP_MAX_CONNS_MIN = "i2p.streaming.maxConnsPerMinute";
    /** <p>Max connections per hour from a single peer. */
    public static final String PROP_MAX_CONNS_HOUR = "i2p.streaming.maxConnsPerHour";
    /** <p>Max connections per day from a single peer. */
    public static final String PROP_MAX_CONNS_DAY = "i2p.streaming.maxConnsPerDay";
    /** <p>Max total connections per minute across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_MIN = "i2p.streaming.maxTotalConnsPerMinute";
    /** <p>Max total connections per hour across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_HOUR = "i2p.streaming.maxTotalConnsPerHour";
    /** <p>Max total connections per day across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_DAY = "i2p.streaming.maxTotalConnsPerDay";

    /**
     * <p>Per-tunnel cap on concurrent streams; a manager's effective cap is
     * the min of this and the Tuner override.
     *
     * @since 0.9.3 moved from {@link I2PSocketManagerFull}.
     */
    public static final String PROP_MAX_STREAMS = "i2p.streaming.maxConcurrentStreams";

    /**
     * <p>Per-destination cap on concurrent streams, applied to the per-destination
     * ledger in {@code ConnectionManager} as a second, independent gate: the
     * effective per-dest ceiling is the lower of this and the manager-wide
     * {@link #PROP_MAX_STREAMS}, and 0 (the default) leaves the per-dest gate
     * closed. Unlike the manager-wide cap this is not Tuner-managed, so an
     * operator setting here is a floor the Tuner cannot raise.
     * <p>Read from {@code router.config} on each admission check rather than
     * captured into the options at startup; the router rereads its config file
     * every minute, so an edit there takes effect without a restart.
     * @since 0.9.72+
     */
    public static final String PROP_MAX_STREAMS_PER_DEST = "i2p.streaming.maxConcurrentStreamsPerDest";

    /**
     * <p>Operator-tunable ceiling for the Tuner's {@code maxConcurrentStreamsOverride}.
     * The effective cap taken by a manager is the min of its configured value
     * ({@link #PROP_MAX_STREAMS}) and the override, so this only bounds the Tuner;
     * it can never raise a manager above its own per-tunnel ceiling.
     * @since 0.9.71+
     */
    public static final String PROP_MAX_MAX_STREAMS = "i2p.streaming.maxMaxConcurrentStreams";

    /** <p>Default ceiling; operator may raise via PROP_MAX_MAX_STREAMS. @since 0.9.71+. */
    static volatile int maxMaxConcurrentStreams = 1024;

    /**
     * <p>Lowest ceiling the operator may set, in streams.
     * <p>A ceiling of 0 or less clamps the Tuner's stream-cap override to 0, which
     * {@code setMaxConcurrentStreamsOverride()} reads as "never armed" - the Tuner
     * stops being able to raise the cap at all and says nothing about it. The floor
     * keeps a mistyped {@code router.config} value from silently disarming it.
     *
     * @since 0.9.72+
     */
    static final int MIN_MAX_MAX_STREAMS = 64;

    /**
     * <p>Highest ceiling the operator may set, in streams.
     * <p>The setter clamped here while the {@code router.config} path clamped
     * nowhere, so an operator raising the ceiling past it - 65,536 was set live on
     * 2026-12-31 - got the higher number through the property and not through the
     * API. Both paths now honor this one band, and it is the number the Tuner's
     * {@code MAX_STREAMS} band ceiling is read from.
     *
     * @since 0.9.72+
     */
    static final int MAX_MAX_MAX_STREAMS = 65536;

    /** <p>Suppress connection rejection logging @since 0.9.4 default false. */
    public static final String PROP_DISABLE_REJ_LOG = "i2p.streaming.disableRejectLogging";

    /** <p>Reset, drop, http, or custom string; default reset @since 0.9.34. */
    public static final String PROP_LIMIT_ACTION = "i2p.streaming.limitAction";

    /** <p>Number of ElGamal tags a session sends up front; default 40 @since 0.9.34. */
    public static final String PROP_TAGS_TO_SEND = "crypto.tagsToSend";

    /** <p>Tag count below which the session treats itself as tag-short @since 0.9.34. */
    public static final String PROP_TAG_THRESHOLD = "crypto.lowTagThreshold";

    /**
     * <p>Passive flush delay in ms for MessageOutputStream. When set to 0 (default),
     * uses the Tuner-managed global default. When profile is INTERACTIVE and no
     * explicit value is set, defaults to half the Tuner global (min 10).
     * @since 0.9.70+
     */
    public static final String PROP_PASSIVE_FLUSH_DELAY = "i2p.streaming.passiveFlushDelay";

    /**
     * <p>Messages in flight when a stream starts.
     * <p>16 is the measured bandwidth-delay product of a live router's paths plus
     * headroom: 89 KB/s at a 1.5s streaming RTT is 8 packets of 16 KB, and the
     * slow-start rule here doubles the window every RTT, so a clean path reaches
     * 128 packets in three round trips anyway. The 128 this held was 16 times the
     * pipe: every stream opened by queueing 2 MB into a tunnel gate that drains in
     * tens of seconds, and with a hundred proxy connections up at once the sends
     * that overflowed came back as best-effort failures and were retransmitted -
     * 895 of every 1000 messages sent were duplicates. i2pd starts at 10 and the
     * upstream Java stack at 3, with a 128-message ceiling.
     *
     * @since 0.9.70+ mutable for adaptive tuning
     */
    static volatile int initialWindowSize = 16;

    /** <p>Default maximum number of times a single message will be retransmitted. */
    static final int DEFAULT_MAX_SENDS = 30;

    /**
     * <p>Default wall-clock budget for giving up on forward progress. See
     * {@link #PROP_STALL_GIVEUP_MS}.
     */
    static final long DEFAULT_STALL_GIVEUP_MS = 90000;

    /**
     * <p>Initial window size.
     * @return messages in flight at connection setup
     */
    static int getInitialWindowSize() { return initialWindowSize; }

    /**
     * <p>Initial window size, clamped to [4, 1024] to match the Tuner's
     * InitialWindowSizeParam bounds; the previous 512 cap silently
     * truncated the param's 513-1024 range.
     * @param val messages in flight to start with
     */
    static void setInitialWindowSize(int val) { initialWindowSize = Math.max(4, Math.min(1024, val)); }

    /**
     * <p>Reactive cap on concurrent streams (both per-manager inbound budget and the
     * outbound wait queue), written by the router's Tuner under saturation. Applies
     * to every ConnectionManager. 0 (the default) means "no override": each manager
     * uses its own configured {@code i2p.streaming.maxConcurrentStreams} captured at
     * init. When positive, a manager enforces the {@code min(configured, override)}.
     * @since 0.9.71+
     */
    static volatile int maxConcurrentStreamsOverride = 0;

    /**
     * <p>The Tuner's stream-cap override; 0 = none. @since 0.9.71+.
     * @return the reactive stream-cap override
     */
    static int getMaxConcurrentStreamsOverride() { return maxConcurrentStreamsOverride; }

    /**
     * <p>
     * The Tuner's stream-cap override; clamped to a sane [0, maxMaxConcurrentStreams]. @since 0.9.71+.
     * @param val the reactive stream-cap override; 0 means no override
     */
    static void setMaxConcurrentStreamsOverride(int val) {
        maxConcurrentStreamsOverride = Math.max(0, Math.min(maxMaxConcurrentStreams, val));
    }

    /**
     * <p>Tuner-managed default for inbound packet receive workers, read when a
     * {@code PacketDispatcher} is created. 0 (the default) means "no override":
     * each manager uses its configured {@code i2p.streaming.receiveWorkerThreads}
     * or the platform core count. When positive, new dispatchers start with this
     * many shards; the Tuner also resizes live dispatchers via
     * {@code PacketDispatcher.resizeAll}. Bounded by the per-manager cap used by
     * PacketHandler.
     * @since 0.9.71+
     */
    static volatile int receiveWorkerThreads = 0;

    /**
     * <p>The Tuner's receive-worker default; 0 = none. @since 0.9.71+.
     * @return the reactive receive-worker default
     */
    static int getReceiveWorkerThreads() { return receiveWorkerThreads; }

    /**
     * <p>
     * The Tuner's receive-worker default; clamped to a sane [0, PacketHandler.MAX_RECEIVE_WORKERS]. @since 0.9.71+.
     * @param val the reactive receive-worker default; 0 means no override
     */
    static void setReceiveWorkerThreads(int val) { receiveWorkerThreads = Math.max(0, Math.min(PacketHandler.MAX_RECEIVE_WORKERS, val)); }

    /**
     * <p>Accept worker threads, as an override set through
     * {@link I2PSocketManagerFull#setAcceptWorkerThreads(int)}; 0 = no override.
     * The Tuner has no parameter for it, so a running router falls through to the
     * {@code i2p.streaming.acceptWorkerThreads} config property.
     * @since 0.9.71+.
     */
    static volatile int acceptWorkerThreads = 0;

    /**
     * <p>The accept-worker override; 0 = no override, so the configured
     * {@code i2p.streaming.acceptWorkerThreads} applies. @since 0.9.71+.
     * @return the accept-worker override, or 0 if none
     */
    static int getAcceptWorkerThreads() { return acceptWorkerThreads; }

    /**
     * <p>The accept-worker override; clamped to [0, 16], the same ceiling the
     * accept-pool scale-up honours. Written by the Tuner's
     * {@code i2p.streaming.acceptWorkerThreads} parameter. @since 0.9.71+.
     * @param val the accept-worker override; 0 removes it
     */
    static void setAcceptWorkerThreads(int val) { acceptWorkerThreads = Math.max(0, Math.min(16, val)); }

    /**
     * <p>Inbound SYN rate cap per window, as an override set by the Tuner's
     * {@code i2p.streaming.maxInboundSynRate} parameter; 0 = no override, so the
     * config property of the same name applies - and that defaults to 0, which
     * leaves the guard off while one peer's flood fills the single accept queue
     * every peer of that destination shares. 203,050 SYNs were refused as "queue
     * full" in 12.7 hours with the guard never having shed a single one.
     * @since 0.9.72+
     */
    static volatile int inboundSynRateCap = 0;

    /**
     * <p>The Tuner's inbound SYN rate cap; 0 = none. @since 0.9.72+.
     * @return the per-destination SYN cap per window, or 0 if the config applies
     */
    static int getInboundSynRateCap() { return inboundSynRateCap; }

    /**
     * <p>The Tuner's inbound SYN rate cap, clamped to [0, 10000] SYNs per window.
     * The ceiling is headroom, not a target: the busiest hosted destination
     * measured here accepts a few dozen handshakes a second, and a cap above
     * 10,000 sheds nothing worth shedding. @since 0.9.72+.
     * @param val the per-destination SYN cap per window; 0 removes the override
     */
    static void setInboundSynRateCap(int val) { inboundSynRateCap = Math.max(0, Math.min(10000, val)); }

    /**
     * <p>Operator-tunable ceiling for the Tuner's stream-cap override.
     * Reads from {@code router.config} via {@code i2p.streaming.maxMaxConcurrentStreams},
     * falling back to the compiled default, and clamped to
     * [{@link #MIN_MAX_MAX_STREAMS}, {@link #MAX_MAX_MAX_STREAMS}] like the setter, so
     * the config path and the API cannot disagree about what the ceiling can be.
     * Deliberately re-read on every call: the router rereads its config file every
     * minute, so an edit takes effect without a restart.
     *
     * @return the current ceiling, never below {@link #MIN_MAX_MAX_STREAMS}
     * @since 0.9.71+
     */
    static int getMaxMaxConcurrentStreams() {
        int val = I2PAppContext.getGlobalContext().getProperty(PROP_MAX_MAX_STREAMS, maxMaxConcurrentStreams);
        return Math.max(MIN_MAX_MAX_STREAMS, Math.min(MAX_MAX_MAX_STREAMS, val));
    }

    /**
     * <p>Operator-tunable ceiling for the Tuner's stream-cap override; clamped to
     * [{@link #MIN_MAX_MAX_STREAMS}, {@link #MAX_MAX_MAX_STREAMS}], the same band
     * {@link #getMaxMaxConcurrentStreams()} applies to the config value.
     *
     * @param val the ceiling on the stream-cap override
     * @since 0.9.71+
     */
    static void setMaxMaxConcurrentStreams(int val) {
        maxMaxConcurrentStreams = Math.max(MIN_MAX_MAX_STREAMS, Math.min(MAX_MAX_MAX_STREAMS, val));
    }

    /**
     * <p>Initial RTT estimate before first measurement.
     * I2P typically has 2-10s RTT, so 2s provides a conservative starting
     * point without a long initial recovery window.
     */
    public static final int DEFAULT_INITIAL_RTT = 2*1000;

    /** <p>Max RTT to prevent pathological RTO cases. Tunable via {@code i2p.streaming.maxRtt} (default 10000). */
    private static volatile int maxRTT = 10*1000;

    /**
     * <p>Per-connection view of the global RTT sample ceiling.
     * @return the max RTT in ms
     */
    private int getMaxRtt() { return maxRTT; }

    /**
     * <p>Max RTT, clamped to [1000, 60000] ms.
     * @param val the per-connection RTT sample ceiling in ms
     */
    public static void setMaxRtt(int val) { maxRTT = Math.max(1000, Math.min(60000, val)); }

    /**
     * <p>Max RTT.
     * @return the max rtt static
     */
    public static int getMaxRttStatic() { return maxRTT; }

    /**
     * <p>500ms provides a reasonable delayed-ACK window for I2P's high-latency,
     * allowing data piggybacking and reducing ACK-only packet floods.
     * Ref: RFC 5681 sec. 4.3, RFC 1122 sec. 4.2.3.3, ticket #2706.
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int defaultInitialAckDelay = 500;

    /**
     * <p>Default initial ACK delay.
     * @return the default initial ack delay
     */
    public static int getDefaultInitialAckDelay() { return defaultInitialAckDelay; }

    /**
     * <p>Default initial ACK delay, clamped to [10, 500] ms.
     * @param val the initial ACK delay in ms
     */
    public static void setDefaultInitialAckDelay(int val) { defaultInitialAckDelay = Math.max(10, Math.min(500, val)); }

    /**
     * <p>Default inactivity timeout.
     * @return the default inactivity timeout
     */
    public static int getDefaultInactivityTimeout() { return defaultInactivityTimeout; }

    /**
     * <p>Default inactivity timeout, clamped to [60000, 600000] ms.
     * @param val the idle time before the inactivity action fires, in ms
     */
    public static void setDefaultInactivityTimeout(int val) { defaultInactivityTimeout = Math.max(60000, Math.min(600000, val)); }

    /** <p>Minimum congestion window size (one message in flight). */
    static final int MIN_WINDOW_SIZE = 1;

    /** <p>Default answer pings. */
    private static final boolean DEFAULT_ANSWER_PINGS = true;

    /** <p>Idle time before the inactivity action fires; default 300s @since 0.9.70+ mutable for adaptive tuning. */
    static volatile int defaultInactivityTimeout = 300000;

    /** <p>Default inactivity action. */
    private static final int DEFAULT_INACTIVITY_ACTION = INACTIVITY_ACTION_SEND;

    /** <p>Window at which slow start hands over to congestion avoidance @since 0.9.70+ mutable for adaptive tuning. */
    static volatile int maxSlowStartWindow = SystemVersion.isSlow() ? 1024 : 2048;

    /**
     * <p>Max slow start window static.
     * @return the slow-start/CA handover threshold in messages
     */
    static int getMaxSlowStartWindowStatic() { return maxSlowStartWindow; }

    /**
     * <p>Max slow start window, clamped to [8, Connection.ABSOLUTE_MAX_WINDOW].
     * @param val the slow-start/CA handover threshold in messages
     */
    static void setMaxSlowStartWindow(int val) { maxSlowStartWindow = Math.max(8, Math.min(Connection.ABSOLUTE_MAX_WINDOW, val)); }

    /** <p>Immediate ack delay. */
    private static volatile int immediateAckDelay = SystemVersion.isSlow() ? 100 : 40;

    /**
     * <p>Immediate ack delay static.
     * @return the cap in ms on how soon an immediate ACK may be scheduled
     */
    static int getImmediateAckDelayStatic() { return immediateAckDelay; }

    /**
     * <p>Immediate ack delay, clamped to [1, 1000] ms.
     * @param val the cap in ms on how soon an immediate ACK may be scheduled
     */
    static void setImmediateAckDelay(int val) { immediateAckDelay = Math.max(1, Math.min(1000, val)); }

    /**
     * <p>Divisor turning a stream's smoothed RTT into a ceiling on the delayed ACK
     * wait; 0 disables the ceiling.
     * @since 0.9.72+ mutable for adaptive tuning
     */
    static volatile int ackDelayRttDivisor = 8;

    /**
     * <p>ACK-delay RTT divisor static.
     * @return the divisor applied to the smoothed RTT, 0 when no ceiling is applied
     * @since 0.9.72+
     */
    static int getAckDelayRttDivisorStatic() { return ackDelayRttDivisor; }

    /**
     * <p>ACK-delay RTT divisor, clamped to [0, 64]; 0 disables the ceiling.
     * @param val the divisor applied to the smoothed RTT
     * @since 0.9.72+
     */
    static void setAckDelayRttDivisor(int val) { ackDelayRttDivisor = Math.max(0, Math.min(64, val)); }

    /**
     * <p>Pure decision: the ACK wait actually applied to a stream.
     * <p>The configured delay is one global number serving every stream: 500 ms costs
     * nothing on a 6s path and adds half a second of latency to a 400ms one. The
     * stream's own smoothed RTT is the only value that knows which case applies, so
     * the wait is capped at a fraction of it. The divisor is the Tuner's rather than
     * a constant because how much ACK traffic to trade for latency is exactly what
     * the Tuner watches.
     *
     * @param configured the stream's configured ACK delay (ms)
     * @param rttMs the stream's smoothed RTT (ms); a stream that has never measured
     *              one reports the initial estimate, and &lt;= 0 leaves configured alone
     * @param rttDivisor the divisor from {@link #getAckDelayRttDivisorStatic()},
     *                   &lt;= 0 disables the ceiling
     * @return the delay to schedule the ACK for, never more than configured and
     *         never negative
     * @since 0.9.72+
     */
    static int cappedAckDelay(int configured, int rttMs, int rttDivisor) {
        if (rttDivisor <= 0 || rttMs <= 0)
            return configured;
        return Math.max(0, Math.min(configured, rttMs / rttDivisor));
    }

    /**
     * <p>Delay before the first retransmit of a packet, in ms; the fallback for
     * {@link #PROP_INITIAL_RESEND_DELAY} when that property is absent.
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int defaultRetransmitDelay = 1000;

    /**
     * <p>Default resend delay.
     * @return the default resend delay static
     */
    public static int getDefaultResendDelayStatic() { return defaultRetransmitDelay; }

    /**
     * <p>Default resend delay, clamped to [100, 3000] ms and capped at the max
     * resend delay so the initial timer never exceeds its own ceiling.
     * @param val the default resend delay in ms
     */
    public static void setDefaultResendDelay(int val) {
        defaultRetransmitDelay = Math.max(100, Math.min(3000, val));
        if (defaultRetransmitDelay > maxResendDelay)
            defaultRetransmitDelay = maxResendDelay;
    }

    /**
     * <p>Divisor the linear congestion-avoidance growth uses, so the window gains
     * roughly 1/N messages per RTT; 1 is the slowest (1 per RTT).
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int defaultCongestionAvoidanceGrowthRateFactor = 1;

    /**
     * <p>Default congestion avoidance growth rate factor.
     * @return the default congestion avoidance growth rate factor static
     */
    public static int getDefaultCongestionAvoidanceGrowthRateFactorStatic() { return defaultCongestionAvoidanceGrowthRateFactor; }

    /**
     * <p>Default congestion avoidance growth rate factor, clamped to [1, 4].
     * @param val the congestion avoidance growth rate factor
     */
    public static void setDefaultCongestionAvoidanceGrowthRateFactor(int val) {
        defaultCongestionAvoidanceGrowthRateFactor = Math.max(1, Math.min(4, val));
    }

    /**
     * <p>Divisor the slow-start growth uses, so the window gains roughly acked/N
     * messages per ACK; 1 is the fastest (a full acked per ACK).
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int defaultSlowStartGrowthRateFactor = 2;

    /**
     * <p>Default slow start growth rate factor.
     * @return the default slow start growth rate factor static
     */
    public static int getDefaultSlowStartGrowthRateFactorStatic() { return defaultSlowStartGrowthRateFactor; }

    /**
     * <p>Default slow start growth rate factor, clamped to [1, 4].
     * @param val the slow start growth rate factor
     */
    public static void setDefaultSlowStartGrowthRateFactor(int val) {
        defaultSlowStartGrowthRateFactor = Math.max(1, Math.min(4, val));
    }

    /**
     * <p>Minimum pacing rate. Below this, pacing is disabled to avoid excessive delays.
     * Default 16 KB/s, tunable via Tuner.
     */
    private static volatile long minPacingRate = 16 * 1024;

    /**
     * <p>Min pacing rate.
     * @return the min pacing rate
     */
    public static long getMinPacingRate() { return minPacingRate; }

    /**
     * <p>Min pacing rate.
     * @param val the floor on pacing throughput in bytes/sec
     */
    public static void setMinPacingRate(long val) { minPacingRate = Math.max(1024, Math.min(256 * 1024, val)); }

    /**
     * <p>KB/s view of {@link #getMinPacingRate}.
     * @return the floor on pacing throughput in KB/s, rounded down
     * @since 0.9.70+
     */
    public static int getMinPacingRateKBps() { return (int) (minPacingRate / 1024); }

    /**
     * <p>KB/s wrapper for Tuner int reflection.
     * @param val the floor on pacing throughput in KB/s, clamped to [1, 256]
     */
    public static void setMinPacingRateKBps(int val) { minPacingRate = Math.max(1024, Math.min(256 * 1024, (long) val * 1024)); }

    /** <p>Action taken when connections exceed a limit; one of "reset", "drop", "http" @since 0.9.34. */
    private static final String DEFAULT_LIMIT_ACTION = "reset";

    /** <p>ElGamal tags sent up front before blocking on tag generation; default 40 @since 0.9.34. */
    public static final int DEFAULT_TAGS_TO_SEND = 40;

    /** <p>Tag count below which the session is considered tag-short; default 30 @since 0.9.34. */
    public static final int DEFAULT_TAG_THRESHOLD = 30;

    /*
     * Message size derivation (1730 == 2 tunnel messages):
     * 1024 Tunnel Message - 21 Header = 1003 Tunnel Payload
     * - 39 Unfragmented instructions = 964 Garlic Message
     * - 16 I2NP header - 4 length = 944 Garlic payload (AES padded)
     * - 32 tag - 2 count - 4 size - 32 hash - 1 flags - 1 clove count
     * - 33 delivery - 4 ID - 8 exp - 3 clove cert - 3 garlic cert - 4 ID - 8 exp
     * = 809 Data Message - 16 I2NP - 4 length = 789 Gzipped
     * - 23 gzip overhead = 766 - 28 streaming header = 738 (1 msg)
     *
     * With 2 tunnel messages: 738 * 2 + 254 = 1730
     * See also: 3 msgs = 2722, 4 msgs = 3714
     *
     * Historical values: 4096 (pre-0.6.1.14), 960 (0.6.1.14-0.6.4),
     * 1730 (0.6.5+). The earlier 960 didn't actually fit in one tunnel msg
     * due to leaseSet bundling overhead.
     */

    /** <p>Default maximum streaming message payload size, derived from 2 tunnel messages. */
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 1730;

    /** <p>Minimum allowed message size. */
    public static final int MIN_MESSAGE_SIZE = 512;

    /** <p>Override max message size for ratcheted connections per proposal 144 @since 0.9.47. */
    public static final int DEFAULT_MAX_MESSAGE_SIZE_RATCHET = 1812;

    /**
     * <p>Create options with default values from system properties.
     */
    public ConnectionOptions() {
        super();
        _smoothedRtt = DEFAULT_INITIAL_RTT;
        initFromProperties(System.getProperties());
    }

    /**
     * <p>Create options initialized from the given properties.
     *
     * @param opts properties to initialize from, may be null
     */
    public ConnectionOptions(Properties opts) {
        super(opts);
        _smoothedRtt = DEFAULT_INITIAL_RTT;
        initFromProperties(opts);
    }

    /**
     * <p>Create options as a copy of the given I2PSocketOptions,
     * then apply system property defaults for streaming-specific fields.
     *
     * @param opts options to copy, may be null
     */
    public ConnectionOptions(I2PSocketOptions opts) {
        super(opts);
        _smoothedRtt = DEFAULT_INITIAL_RTT;
        initFromProperties(System.getProperties());
    }

    /**
     * <p>Create options as a deep copy of the given ConnectionOptions,
     * applying system property defaults then overlaying all local fields.
     *
     * @param opts options to copy, may be null
     */
    public ConnectionOptions(ConnectionOptions opts) {
        super(opts);
        _smoothedRtt = DEFAULT_INITIAL_RTT;
        initFromProperties(System.getProperties());
        if (opts != null) {update(opts);}
    }

    /**
     * <p>Copy all parent-class options then overlay ours from opts.
     *
     * @param opts source options to copy from, may be null
     */
    public void updateAll(ConnectionOptions opts) {
        setConnectTimeout(opts.getConnectTimeout());
        setMaxConnectTimeout(opts.getMaxConnectTimeout());
        setReadTimeout(opts.getReadTimeout());
        setWriteTimeout(opts.getWriteTimeout());
        setMaxBufferSize(opts.getMaxBufferSize());
        setLocalPort(opts.getLocalPort());
        setPort(opts.getPort());
        setSkipConnectCooldown(opts.getSkipConnectCooldown());
        update(opts);
    }

    /**
     * <p>Copy all local (streaming-specific) options from opts.
     * Note: {@link #getMaxWindowSize()} returns the effective value (clamped by the
     * Tuner global), so copying that would pin the destination's window down-
     * only if the global ever decreased. Copy the raw configured value instead
     * so a later Tuner re-enable propagates to this connection.
     *
     * @param opts source options to copy from, may be null
     */
    private void update(ConnectionOptions opts) {
            setMaxWindowSize(opts._maxWindowSize);
            setConnectDelay(opts.getConnectDelay());
            setMaxConnectTimeout(opts.getMaxConnectTimeout());
            setProfile(opts.getProfile());
            setPassiveFlushDelay(opts.getPassiveFlushDelay());
            setRTTDev(opts.getRTTDev());
            setRTT(opts.getRTT());
            setRequireFullySigned(opts.getRequireFullySigned());
            setWindowSize(opts.getWindowSize());
            setResendDelay(opts.getResendDelay());
            setSendAckDelay(opts.getSendAckDelay());
            setMaxMessageSize(opts.getMaxMessageSize());
            setMaxResends(opts.getMaxResends());
            setEstablishedMaxResends(opts.getEstablishedMaxResends());
            setStallGiveupMs(opts.getStallGiveupMs());
            setInactivityTimeout(opts.getInactivityTimeout());
            setInactivityAction(opts.getInactivityAction());
            setInboundBufferSize(opts.getInboundBufferSize());
            setCongestionAvoidanceGrowthRateFactor(opts.getCongestionAvoidanceGrowthRateFactor());
            setSlowStartGrowthRateFactor(opts.getSlowStartGrowthRateFactor());
            setAnswerPings(opts.getAnswerPings());
            setDisableRejectLogging(opts.getDisableRejectLogging());
            initLists(opts);
            _maxConnsPerMinute = opts.getMaxConnsPerMinute();
            _maxConnsPerHour = opts.getMaxConnsPerHour();
            _maxConnsPerDay = opts.getMaxConnsPerDay();
            _maxTotalConnsPerMinute = opts.getMaxTotalConnsPerMinute();
            _maxTotalConnsPerHour = opts.getMaxTotalConnsPerHour();
            _maxTotalConnsPerDay = opts.getMaxTotalConnsPerDay();
            _maxConns = opts.getMaxConns();
            _limitAction = opts.getLimitAction();
            _tagsToSend = opts.getTagsToSend();
            _tagThreshold = opts.getTagThreshold();
            _retransmitTimeout = opts._retransmitTimeout;
    }

    /**
     * <p>Initialize from Properties with defaults (called from constructors).
     * Applies configured values or defaults for all properties.
     *
     * @param opts properties to initialize from, may be null
     */
    private void initFromProperties(Properties opts) {
        applyProperties(opts, false);
        if (_passiveFlushDelay <= 0 && _profile == PROFILE_INTERACTIVE) {
            _passiveFlushDelay = Math.max(10, MessageOutputStream.getDefaultPassiveFlushDelay() / 2);
        }
    }

    /**
     * <p>Update from properties — only applies explicitly set values.
     * Also handles PROP_CONNECT_TIMEOUT not covered by applyProperties
     * (it's in the parent class's constructor path).
     *
     * @param opts properties to apply, may be null
     */
    @Override
    public void setProperties(Properties opts) {
        super.setProperties(opts);
        applyProperties(opts, true);
        if (opts != null && opts.getProperty(PROP_CONNECT_TIMEOUT) != null) {
            setConnectTimeout(getInt(opts, PROP_CONNECT_TIMEOUT, Connection.DEFAULT_CONNECT_TIMEOUT));
        }
    }

    /**
     * <p>Apply properties from opts. When onlyIfSet is true, only properties
     * explicitly present in opts are applied (used by {@link #setProperties(Properties)}).
     * When false, defaults are applied for missing properties (used by constructors).
     *
     * @param opts properties to read from, ignored when null
     * @param onlyIfSet if true, only properties present in opts are applied
     */
    private void applyProperties(Properties opts, boolean onlyIfSet) {
        if (opts == null) return;

        if (opts.getProperty(PROP_MAX_WINDOW_SIZE) != null) {
            // Pass through without filtering: setMaxWindowSize() already
            // normalises ≤ 0 to the Tuner-managed global default (0 means
            // "no per-connection cap", not "ignore the property").
            int val = getInt(opts, PROP_MAX_WINDOW_SIZE, 0);
            setMaxWindowSize(val);
        }
        applyInt(opts, PROP_CONNECT_DELAY, -1, onlyIfSet, this::setConnectDelay);
        if (opts.getProperty(PROP_MAX_CONNECT_TIMEOUT) != null) {
            long val = getInt(opts, PROP_MAX_CONNECT_TIMEOUT, 0);
            if (val > 0) setMaxConnectTimeout(val);
        }
        applyInt(opts, PROP_PROFILE, PROFILE_BULK, onlyIfSet, this::setProfile);
        applyInt(opts, PROP_MAX_MESSAGE_SIZE, DEFAULT_MAX_MESSAGE_SIZE, onlyIfSet, this::setMaxMessageSize);
        applyInt(opts, PROP_INITIAL_RESEND_DELAY, defaultRetransmitDelay, onlyIfSet, this::setResendDelay);
        applyInt(opts, PROP_INITIAL_ACK_DELAY, defaultInitialAckDelay, onlyIfSet, this::setSendAckDelay);
        applyInt(opts, PROP_ACK_DELAY_RTT_DIVISOR, ackDelayRttDivisor, onlyIfSet,
                 ConnectionOptions::setAckDelayRttDivisor);
        applyInt(opts, PROP_INITIAL_WINDOW_SIZE, initialWindowSize, onlyIfSet, this::setWindowSize);
        applyInt(opts, PROP_MAX_RESENDS, DEFAULT_MAX_SENDS, onlyIfSet, this::setMaxResends);
        applyInt(opts, PROP_ESTABLISHED_MAX_RESENDS, 0, onlyIfSet, this::setEstablishedMaxResends);
        applyLong(opts, PROP_STALL_GIVEUP_MS, DEFAULT_STALL_GIVEUP_MS, onlyIfSet, this::setStallGiveupMs);
        applyInt(opts, PROP_INACTIVITY_TIMEOUT, defaultInactivityTimeout, onlyIfSet, this::setInactivityTimeout);
        applyInt(opts, PROP_INACTIVITY_ACTION, DEFAULT_INACTIVITY_ACTION, onlyIfSet, this::setInactivityAction);

        initializeInboundBufferSize();

        applyInt(opts, PROP_CONGESTION_AVOIDANCE_GROWTH_RATE_FACTOR,
                 defaultCongestionAvoidanceGrowthRateFactor, onlyIfSet,
                 this::setCongestionAvoidanceGrowthRateFactor);
        applyInt(opts, PROP_SLOW_START_GROWTH_RATE_FACTOR,
                 defaultSlowStartGrowthRateFactor, onlyIfSet,
                 this::setSlowStartGrowthRateFactor);
        applyInt(opts, PROP_PASSIVE_FLUSH_DELAY, 0, onlyIfSet, this::setPassiveFlushDelay);

        if (!onlyIfSet || opts.getProperty(PROP_ANSWER_PINGS) != null)
            setAnswerPings(getBool(opts, PROP_ANSWER_PINGS, DEFAULT_ANSWER_PINGS));
        if (!onlyIfSet || opts.getProperty(PROP_DISABLE_REJ_LOG) != null)
            setDisableRejectLogging(getBool(opts, PROP_DISABLE_REJ_LOG, false));

        initLists(opts);

        applyInt(opts, PROP_MAX_CONNS_MIN, 0, onlyIfSet, v -> _maxConnsPerMinute = v);
        applyInt(opts, PROP_MAX_CONNS_HOUR, 0, onlyIfSet, v -> _maxConnsPerHour = v);
        applyInt(opts, PROP_MAX_CONNS_DAY, 0, onlyIfSet, v -> _maxConnsPerDay = v);
        applyInt(opts, PROP_MAX_TOTAL_CONNS_MIN, 0, onlyIfSet, v -> _maxTotalConnsPerMinute = v);
        applyInt(opts, PROP_MAX_TOTAL_CONNS_HOUR, 0, onlyIfSet, v -> _maxTotalConnsPerHour = v);
        applyInt(opts, PROP_MAX_TOTAL_CONNS_DAY, 0, onlyIfSet, v -> _maxTotalConnsPerDay = v);
        applyInt(opts, PROP_MAX_STREAMS, 0, onlyIfSet, v -> _maxConns = v);

        if (!onlyIfSet || opts.getProperty(PROP_LIMIT_ACTION) != null) {
            _limitAction = opts.getProperty(PROP_LIMIT_ACTION, DEFAULT_LIMIT_ACTION);
        }
        applyInt(opts, PROP_TAGS_TO_SEND, DEFAULT_TAGS_TO_SEND, onlyIfSet, v -> _tagsToSend = v);
        applyInt(opts, PROP_TAG_THRESHOLD, DEFAULT_TAG_THRESHOLD, onlyIfSet, v -> _tagThreshold = v);

        // Absent property means "the seed this connection's own path estimate
        // implies", not the standalone constant - see initialRtoMs.
        applyInt(opts, PROP_INITIAL_RTO, initialRtoMs(_smoothedRtt), onlyIfSet, v -> _retransmitTimeout = v);
    }

    /**
     * <p>Apply an integer property: if onlyIfSet, skip when property key is absent.
     * Otherwise apply value (or default).
     *
     * @param opts properties to read from, may be null
     * @param key property key to look up
     * @param def default value if key is absent
     * @param onlyIfSet if true, skip when key is not present in opts
     * @param setter consumer to apply the parsed value
     */
    private void applyInt(Properties opts, String key, int def, boolean onlyIfSet, IntConsumer setter) {
        if (onlyIfSet && opts.getProperty(key) == null) return;
        setter.accept(getInt(opts, key, def));
    }

    /**
     * <p>Long-valued sibling of {@link #applyInt}, for budgets expressed in ms.
     *
     * @param opts properties to read from, ignored when null
     * @param key property key to look up
     * @param def default in ms used when key is absent or unparseable
     * @param onlyIfSet if true, skip when key is not present in opts
     * @param setter consumer to apply the parsed value
     */
    private void applyLong(Properties opts, String key, long def, boolean onlyIfSet, LongConsumer setter) {
        if (onlyIfSet && opts.getProperty(key) == null) return;
        String raw = opts.getProperty(key);
        if (raw == null) {
            setter.accept(def);
            return;
        }
        try {
            setter.accept(Long.parseLong(raw.trim()));
        } catch (NumberFormatException nfe) {
            // A malformed value must not silently become zero, which would disable the
            // backstop entirely; fall back to the documented default instead.
            setter.accept(def);
        }
    }

    /**
     * <p>Delay before starting the connection.
     * @return delay before starting connection, in ms
     */
    public int getConnectDelay() {return _connectDelay;}
    /**
     * <p>Delay before starting the connection.
     * @param delayMs delay before starting connection, in ms
     */
    public void setConnectDelay(int delayMs) {_connectDelay = delayMs;}

    /**
     * <p>Whether every packet on this connection must be signed, or only
     * SYN/FIN-class packets.
     * <p>Defaults to false, and no property or GUI setting exposes it: it is
     * only ever set in-process via {@link #setRequireFullySigned(boolean)} and
     * carried to a new connection when options are copied from an existing
     * one.  When true it takes effect in both directions: every outbound
     * packet gets FLAG_SIGNATURE_INCLUDED and FLAG_SIGNATURE_REQUESTED, and
     * ConnectionPacketHandler rejects any inbound packet that does not carry a
     * valid signature.
     *
     * @return true if all packets must be signed, false for SYN/FIN only
     */
    public boolean getRequireFullySigned() {return _fullySigned;}

    /**
     * <p>Whether all packets on this connection require signing.  See
     * {@link #getRequireFullySigned} for the effect; there is no property to
     * configure this with.
     *
     * @param sign true to require all packets signed
     */
    public void setRequireFullySigned(boolean sign) {_fullySigned = sign;}

    /**
     * <p>Whether ping messages are answered.
     * @return true if ping messages are answered
     */
    public boolean getAnswerPings() {return _answerPings;}

    /**
     * <p>Whether ping messages are answered.
     * @param yes true to respond to pings
     */
    public void setAnswerPings(boolean yes) {_answerPings = yes;}

    /**
     * <p>Whether connection reject logging is suppressed.
     * @return true if connection reject logging is suppressed
     * @since 0.9.4
     */
    public boolean getDisableRejectLogging() {return _disableRejectLog;}

    /**
     * <p>Whether connection reject logging is suppressed.
     * @param yes true to suppress reject log messages
     */
    public void setDisableRejectLogging(boolean yes) {_disableRejectLog = yes;}

    /**
     * <p>Messages in flight before waiting for ACK.
     *
     * @return current congestion window size in messages
     */
    public int getWindowSize() {return _windowSize;}

    /**
     * <p>Congestion window size in messages.
     * @param numMsgs clamped to [MIN_WINDOW_SIZE, maxWindowSize]
     */
    public void setWindowSize(int numMsgs) {
        if (numMsgs <= 0) {numMsgs = 1;}
        if (numMsgs < MIN_WINDOW_SIZE) {numMsgs = MIN_WINDOW_SIZE;}
        int maxWin = getMaxWindowSize();
        if (numMsgs > maxWin) {numMsgs = maxWin;}
        _windowSize = numMsgs;
    }

    /**
     * <p>Smoothed round-trip time estimate in ms.
     *
     * @return current SRTT value in ms
     */
    public int getRTT() {return _smoothedRtt;}

    /**
     * <p>Whether a real RTT sample has ever been recorded for this connection.
     * <p>Until the first sample arrives, {@link #getRTT} and
     * {@link #getWindowSize} hold the class defaults rather than a
     * measurement. A connection torn down before that — a hard kill during
     * connect, say — must not have those defaults published as though they
     * were observed, or every such teardown biases the lifetime aggregates the
     * Tuner reads toward the floor.
     *
     * @return true if at least one RTT sample has been recorded
     * @since 0.9.71+
     */
    public boolean isRTTEstablished() {
        return _rttState != RttState.INIT;
    }

    /**
     * <p>Minimum RTT observed, greater than zero.
     *
     * @return minimum RTT in ms
     * @since 0.9.46
     */
    public int getMinRTT() {return _minRtt;}

    /**
     * <p>Smoothed RTT. Not public, use updateRTT().
     * <p>The value is NOT clamped to maxRtt here: clamping the smoothed value
     * lets a stale outlier pin steady-state RTT at the ceiling, which in turn
     * pins RTO at its max and locks the recovery cadence. Single samples are
     * already clamped at ingestion (see {@link #updateRTT(int)}), and RTO is
     * independently bounded by {@link #computeRTO()}, so the smoothed value tracks the
     * path honestly.
     *
     * @param ms new RTT value in ms
     */
    private void setRTT(int ms) {
        _smoothedRtt = ms;
    }

    /**
     * <p>Pure clamp for a raw RTT sample before it enters the smoother.
     * <p>A clearly pathological single sample (e.g. tens of seconds from a
     * stale reference after a long idle) must not inject a step into the
     * smoothed RTT / RTO; the sample is reined to the per-connection ceiling
     * instead. Zero and negative samples pass through unchanged so the
     * caller's sentinel handling is preserved.
     *
     * @param sample raw measured RTT in ms (may be negative or zero)
     * @param maxRtt per-connection sample ceiling in ms; &lt;= 0 disables clamping
     * @return sample clamped to [0, maxRtt]
     * @since 0.9.71+
     */
    static int clampRttSample(int sample, int maxRtt) {
        if (maxRtt <= 0)
            return sample;
        return Math.max(0, Math.min(sample, maxRtt));
    }

    /**
     * <p>Retransmit timeout, clamped to [minResendDelay, maxResendDelay].
     *
     * @return current RTO in ms
     */
    public int getRTO() {return _retransmitTimeout;}

    /**
     * <p>RTT deviation for RTO calculation.
     *
     * @return RTT variance in ms
     * @since 0.9.8
     */
    int getRTTDev() {return _rttDeviation;}

    /**
     * <p>RTT deviation for RTO calculation.
     * @param rttDev RTT deviation in ms
     */
    private void setRTTDev(int rttDev) {_rttDeviation = rttDev;}

    /**
     * <p>Publish how long this connection takes to emit one congestion window at its
     * current pacing rate, so its retransmit ceiling can outlast that. Called
     * wherever the pacing rate is refreshed - the window and RTT changes in
     * {@code Connection.updatePacingRate()}.
     *
     * @param emissionMs the window emission time in ms; &lt;= 0 means no pacing
     *                   evidence and leaves the ceiling at the plain round trip
     * @since 0.9.72+
     */
    void setPacingEmissionMs(long emissionMs) {
        _pacingEmissionMs = emissionMs > 0 ? emissionMs : 0;
    }

    /**
     * <p>How long this connection takes to put one congestion window on the fabric at
     * its current pacing rate.
     *
     * @return the emission time in ms, 0 when there is no pacing evidence
     * @since 0.9.72+
     */
    long getPacingEmissionMs() {return _pacingEmissionMs;}

    /**
     * <p>Load cached RTT/deviation/window from TCB and transition directly to STEADY state.
     *
     * @param rtt cached RTT value in ms
     * @param rttDev cached RTT deviation in ms
     * @param wdw cached window size
     */
    synchronized void loadFromCache(int rtt, int rttDev, int wdw) {
        _rttState = RttState.STEADY;
        setRTT(rtt);
        setRTTDev(rttDev);
        setWindowSize(wdw);
        computeRTO();
    }

    /**
     * <p>Clamp a retransmit timeout into the [minResendDelay, maxResendDelay] pair,
     * tolerating an inverted pair.
     * <p>The setters keep the pair ordered, but a clamp written as
     * {@code max(min, min(v, max))} still resolves an inverted pair to its
     * numerically larger bound — a 1500 ms timer becomes 5000 ms once the floor
     * has been raised past the ceiling. Ordering the bounds first keeps the
     * clamp well-defined either way.
     *
     * @param rto the timeout to clamp, in ms
     * @param minRD the resend-delay floor in ms
     * @param maxRD the resend-delay ceiling in ms
     * @return the timeout limited to the ordered pair
     * @since 0.9.72+
     */
    static int clampRto(int rto, int minRD, int maxRD) {
        int lo = Math.min(minRD, maxRD);
        int hi = Math.max(minRD, maxRD);
        return Math.max(lo, Math.min(rto, hi));
    }

    /**
     * <p>The retransmit timeout a connection starts with, before it has measured
     * anything about its path.
     * <p>The seed used to be the initial-RTO constant on its own, and that value
     * was never put through the bounds {@link #computeRTO()} applies to every
     * computed RTO. Live on a router whose Tuner had pulled Max Resend Delay down
     * to 2,005 ms from its 20,000 default, the seed still read 9,000 ms - the
     * same quantity bounded two different ways, and the looser one won exactly
     * where it mattered: on a fresh connection, whose first loss then sat on the
     * head of the stream for nine seconds while the Tuner was saying two. The
     * seed is now the same 1.5x derivation {@link #computeRTO()} uses for a
     * connection's first sample, applied to the initial RTT estimate, capped by
     * the configured initial RTO so the Tuner keeps the knob in both directions,
     * and put through the same {@link #clampRto} bounds.
     * <p>The configured initial RTO still governs the SYN-phase cadence
     * ({@code Connection#getSynRetransmitInterval()} reads it directly), where
     * the wait is for a peer to answer, not for a round trip to come back.
     *
     * @param initialRttMs the connection's RTT estimate before any sample,
     *                     normally {@link #DEFAULT_INITIAL_RTT}
     * @return the timeout to start with, in ms, within the resend-delay bounds
     * @since 0.9.72+
     */
    static int initialRtoMs(int initialRttMs) {
        int fromRtt = initialRttMs + initialRttMs / 2;
        return clampRto(Math.min(fromRtt, defaultInitialRTO), minResendDelay, maxResendDelay);
    }

    /**
     * <p>Pure decision: the lower bound for one connection's retransmit timer.
     * <p>The router-wide floor cannot know the path. {@code Tuner.MinResendDelayParam}
     * sets it to 80 % of the aggregate {@code stream.rtt}, and on a live router
     * measured 2026-12-21 that gave a connection whose own smoothed RTT was 16 ms a
     * 1,000 ms timer — 62 round trips — and a 307 ms path a 1,000 ms timer where its
     * own RFC 6298 value is 415 ms. Every loss on a fast path then waited the full
     * floor, while the aggregate that raised the floor came from other, slower
     * streams: trouble raises the average RTT, which slows recovery on the healthy
     * streams too, which adds to the trouble.
     * <p>The floor may still raise a timer — that is what a congested fabric asks
     * for — but only up to what this connection's own evidence justifies: its RFC
     * 6298 value, or the round trip plus the time it takes to put one window on the
     * fabric ({@link #rtoHeadroomMs(int, long)}), whichever is larger. Past that the
     * timer is not waiting for anything this path can deliver, and the remainder is
     * pure head-of-line delay.
     *
     * @param tunerFloorMs the router-wide resend-delay floor in ms
     * @param rfcRtoMs the timer this connection's own smoothed RTT and deviation
     *                 give per RFC 6298; &lt;= 0 means no sample
     * @param rttMs the smoothed RTT in ms; &lt;= 0 means no sample
     * @param emissionMs the time to emit one window at the current pacing rate,
     *                   &lt;= 0 for no pacing evidence
     * @return the lower bound to clamp this connection's timer to, in ms
     * @since 0.9.72+
     */
    static int rtoFloorFor(int tunerFloorMs, int rfcRtoMs, int rttMs, long emissionMs) {
        long own = rfcRtoMs;
        long headroom = rtoHeadroomMs(rttMs, emissionMs);
        if (headroom > own) {own = headroom;}
        if (own <= 0) {return Math.max(RTO_FLOOR_MIN_MS, tunerFloorMs);}
        return (int) Math.max(RTO_FLOOR_MIN_MS, Math.min((long) tunerFloorMs, own));
    }

    /** <p>Recalculate RTO from current smoothed RTT and deviation per RFC 6298. */
    private synchronized void computeRTO() {
        switch(_rttState) {
        case INIT :
            throw new IllegalStateException();
        case FIRST :
            _retransmitTimeout = _smoothedRtt + _smoothedRtt / 2;
            break;
        case STEADY :
            _retransmitTimeout = _smoothedRtt + (int) (_rttDeviation * RTT_KAPPA);
            break;
        }

        // The floor is this connection's own evidence, capped by the router-wide
        // one — see rtoFloorFor().
        _retransmitTimeout = clampRto(_retransmitTimeout,
                                      rtoFloorFor(getMinResendDelay(), _retransmitTimeout,
                                                  _smoothedRtt, _pacingEmissionMs),
                                      rtoCeilingFor(getMaxResendDelay(), pathRttCeilingMs()));
    }

    /**
     * <p>The round trip this connection's own evidence says it has, with headroom:
     * one and a half smoothed RTTs, the same factor the first-sample RTO uses, or
     * the round trip plus the time it takes this connection to put one full
     * window on the fabric, whichever is longer.
     * <p>Headroom, not the full RFC 6298 figure: the ceiling is being raised
     * because the path's round trip exceeds it, and a deviation term is not a
     * round trip. A wild deviation must not lift a router-wide ceiling on its own.
     * <p>The emission term is what a paced sender needs and an RTT does not
     * cover: the timer waits for the ACK of the *first* packet of a window, and
     * that packet was sent a whole window's transmission time before the timer
     * was armed. Measured on a live router on 2026-12-06, an 8 MB transfer ran a
     * 30-45 message window at a 39ms median pace - 1.2-1.8s to emit - on a path
     * whose RTT was 591ms, with the router-wide ceiling parked at its 1000ms
     * floor. The head of the window timed out before its tail had been sent:
     * 2,886 paced resends on one stream, 2,819 of them on a packet that had been
     * sent once, a retransmit ratio of 178.8% on a path that was not losing.
     *
     * @return the RTT with headroom in ms, or -1 when the connection has measured
     *         no RTT yet
     */
    private int pathRttCeilingMs() {
        long headroom = rtoHeadroomMs(_smoothedRtt, _pacingEmissionMs);
        if (headroom <= 0) {return -1;}
        return (int) Math.min(headroom, MAX_RTO_CEILING_MS);
    }

    /**
     * <p>Pure decision behind {@link #pathRttCeilingMs()}: what one path's own
     * evidence says its retransmit ceiling should be, before the router-wide
     * ceiling and the absolute bound are applied.
     *
     * @param rttMs the smoothed RTT in ms; &lt;= 0 means no measurement and
     *              returns -1 for "no evidence"
     * @param emissionMs the time to emit one window at the current pacing rate,
     *                   from {@code Connection.pacingEmissionMs(int, int, long)};
     *                   &lt;= 0 means no pacing evidence, leaving the plain
     *                   round trip with headroom
     * @return the headroom in ms, or -1 for "no evidence"
     * @since 0.9.72+
     */
    static long rtoHeadroomMs(int rttMs, long emissionMs) {
        if (rttMs <= 0) {return -1;}
        long headroom = (long) rttMs + rttMs / 2;
        if (emissionMs > 0) {headroom = Math.max(headroom, (long) rttMs + emissionMs);}
        return headroom;
    }

    /**
     * <p>Ceiling for a connection's retransmit timers: the global one, raised to what
     * this connection's own RTT asks for if the global ceiling is below that.
     * <p>A ceiling under one round trip retransmits a healthy stream: measured on a
     * live router, the ceiling sat at 2147ms on a path whose RTT was 2191ms, so
     * every backed-off resend fired before the ACK it was waiting for could return,
     * and each spurious resend added to the head-of-line pressure that raised the
     * RTT in the first place. The global ceiling is a router-wide number taken from
     * an aggregate stat; it cannot know this path.
     * <p>The raise is bounded by {@link #MAX_RTO_CEILING_MS}, the same ceiling the
     * setters apply, so one pathological sample cannot make a timer unbounded. A
     * configured ceiling above that is left alone - the bound is on the raise, not
     * on what the operator set.
     *
     * @param globalCeilingMs the configured ceiling for this timer, in ms
     * @param rttHeadroomMs the connection's RTT with headroom, from
     *                      {@link #pathRttCeilingMs()}; &lt;= 0 means no evidence
     *                      and leaves the global ceiling alone
     * @return the ceiling to clamp this connection's timers to
     * @since 0.9.72+
     */
    static int rtoCeilingFor(int globalCeilingMs, int rttHeadroomMs) {
        if (rttHeadroomMs <= 0) {return globalCeilingMs;}
        return Math.max(globalCeilingMs, Math.min(rttHeadroomMs, MAX_RTO_CEILING_MS));
    }

    /**
     * <p>Double RTO after congestion per RFC 6298 sec. 5 item 5.5.
     * Guards against rapid double-fires from RetransmitEvent + ResendPacketEvent
     * by limiting to once per RTT, floored at {@link #MIN_RTO_DOUBLE_GAP_MS}
     * so a degenerate smoothed RTT cannot turn the guard into a no-op.
     *
     * @return the new RTO value in ms
     */
    synchronized int doubleRTO() {
        long now = _nanoTime.getAsLong();
        long minGapMs = Math.max(_smoothedRtt, MIN_RTO_DOUBLE_GAP_MS);
        if (_lastRtoDoubleTime != 0 &&
            now - _lastRtoDoubleTime < minGapMs * 1_000_000L) {
            return _retransmitTimeout;
        }
        _lastRtoDoubleTime = now;
        int doubled = _retransmitTimeout * rtoMultiplier / 100;
        // The ceiling is the global one raised to this path's own RTT evidence: a
        // backoff capped under one round trip retransmits a healthy stream, and
        // the aggregate stat the global ceiling comes from cannot know this path.
        int mrto = rtoCeilingFor(effectiveMaxRTO(), pathRttCeilingMs());
        // Never let a backoff shrink the timer: the effective ceiling can sit
        // below an RTO that computeRTO() already reached from a real RTT sample,
        // so a plain clamp here would take an already-large RTO (e.g. 13500) down
        // to 12000 exactly when congestion recovery wants it growing. Monotonic
        // non-shrink.
        _retransmitTimeout = Math.max(_retransmitTimeout, Math.min(doubled, mrto));
        return _retransmitTimeout;
    }

    /**
     * <p>Update the smoothed RTT with a new measurement.
     * <p>The dropout sample is clamped before entering the smoother
     * ({@link #clampRttSample}) so a single pathological reading can never pin
     * the smoothed RTT (and thus the RTO recovery cadence) at the ceiling. The
     * minimum-RTT floor is updated from the {@code raw} value instead: it feeds
     * the bandwidth-derived ssthresh, and clamping it first would fabricate a
     * 10s floor on any path slower than maxRtt.
     *
     * @param measuredValue must be positive
     */
    public synchronized void updateRTT(int measuredValue) {
        _minRtt = Math.min(_minRtt, measuredValue);
        measuredValue = clampRttSample(measuredValue, getMaxRtt());
        switch(_rttState) {
        case INIT:
            _rttState = RttState.FIRST;
            setRTT(measuredValue);
            _rttDeviation = _smoothedRtt / 2;
            break;
        case FIRST:
            _rttState = RttState.STEADY;
            // fallthrough
        case STEADY:
            _rttDeviation = Math.round((1-RTT_BETA) *_rttDeviation + RTT_BETA * Math.abs(measuredValue-_smoothedRtt));
            int smoothed = Math.round((1-RTT_ALPHA)*_smoothedRtt + RTT_ALPHA*measuredValue);
            setRTT(smoothed);
        }
        computeRTO();
    }

    /**
     * <p>Has at least one ACK been received?
     * @return true once an ACK has advanced the RTT state machine past INIT
     */
    public synchronized boolean receivedAck() {return _rttState != RttState.INIT;}

    /**
     * <p>Delay before retransmitting a packet in ms.
     * @return the retransmit timer delay in ms
     */
    public int getResendDelay() {return _retransmitDelay;}

    /**
     * <p>Resend delay, clamped to [minResendDelay, maxResendDelay].
     * @param ms the retransmit timer delay in ms
     */
    public void setResendDelay(int ms) {
        _retransmitDelay = clampRto(ms, getMinResendDelay(), getMaxResendDelay());
    }

    /**
     * <p>Delay before sending a forced ACK when no data packets arrive.
     * Ref: RFC 5681 sec. 4.3, RFC 1122 sec. 4.2.3.3, ticket #2706.
     * @return the send ack delay
     */
    public int getSendAckDelay() {return _ackDelay;}

    /**
     * <p>Changing the default is not recommended.
     * Ref: RFC 5681 sec. 4.3, RFC 1122 sec. 4.2.3.3, ticket #2706.
     * @param delayMs delay before a forced ACK, clamped to [10, 500] ms
     */
    public void setSendAckDelay(int delayMs) {_ackDelay = Math.max(10, Math.min(delayMs, 500));}

    /**
     * <p>Maximum message size (MTU/MRU).
     * @return the message size cap in bytes
     */
    public int getMaxMessageSize() {return _maxMessageSize;}

    /**
     * <p>Maximum message size, floored at MIN_MESSAGE_SIZE.
     * @param bytes the message size cap in bytes
     */
    public void setMaxMessageSize(int bytes) {
        _maxMessageSize = Math.max(bytes, MIN_MESSAGE_SIZE);
        _maxInitialMessageSize = Math.min(_maxMessageSize, DEFAULT_MAX_MESSAGE_SIZE);
    }

    /**
     * <p>Largest message to send in SYN; taken as the min of the current maximum
     * message size and {@code DEFAULT_MAX_MESSAGE_SIZE}. @since 0.9.47.
     * @return the SYN message size in bytes
     */
    public int getMaxInitialMessageSize() {return _maxInitialMessageSize;}

    /**
     * <p>Largest message to send in SYN; stored unclamped.
     * @param bytes the SYN message size in bytes
     * @since 0.9.47
     */
    public void setMaxInitialMessageSize(int bytes) {
        _maxInitialMessageSize = bytes;
    }

    /**
     * <p>Connection profile. Only bulk is supported. @since 0.9.64.
     * @return the traffic profile
     */
    public int getProfile() {return _profile;}
    /**
     * <p>Connection profile.
     * @param profile the traffic profile; only bulk is supported
     */
    public void setProfile(int profile) {_profile = profile;}

    /**
     * <p>Effective passive flush delay in ms.
     * @return effective passive flush delay in ms: explicit value if set,
     *         otherwise the Tuner-managed global default
     */
    public int getPassiveFlushDelay() {
        return _passiveFlushDelay > 0 ? _passiveFlushDelay : MessageOutputStream.getDefaultPassiveFlushDelay();
    }

    /**
     * <p>Passive flush delay for the output stream.
     * @param delayMs 0 to use Tuner-managed global default, positive for explicit delay
     */
    public void setPassiveFlushDelay(int delayMs) { _passiveFlushDelay = delayMs; }

    /**
     * <p>Maximum retries per message.
     * @return the per-packet resend budget
     */
    public int getMaxResends() {return _maxResends;}

    /**
     * <p>Wall-clock ms an established connection may hold a packet in flight with no
     * forward progress before being force-closed.
     *
     * @return the stall give-up budget in ms
     * @since 0.9.71+
     */
    public long getStallGiveupMs() {return _stallGiveupMs;}

    /**
     * <p>Wall-clock budget for giving up on forward progress. See
     * {@link #PROP_STALL_GIVEUP_MS}.
     *
     * @param ms wall-clock budget in ms; negative or zero disables the backstop
     * @since 0.9.71+
     */
    public void setStallGiveupMs(long ms) {_stallGiveupMs = Math.max(ms, 0);}

    /**
     * <p>Maximum retries per message.
     * @param numSends the per-packet resend budget; negative values clamp to 0,
     *                 which disables the retransmit give-up
     */
    public void setMaxResends(int numSends) {_maxResends = Math.max(numSends, 0);}

    /**
     * <p>Per-packet resend budget for a stream that has already acknowledged data.
     *
     * @return the configured budget, or 0 if it is to be derived from
     *         {@link #getMaxResends()}
     * @since 0.9.72+
     */
    public int getEstablishedMaxResends() {return _establishedMaxResends;}

    /**
     * <p>Per-packet resend budget for a stream that has already acknowledged data.
     * See {@link #PROP_ESTABLISHED_MAX_RESENDS}.
     *
     * @param numSends the budget; 0 derives four times {@link #getMaxResends()},
     *                 negative clamps to 0
     * @since 0.9.72+
     */
    public void setEstablishedMaxResends(int numSends) {_establishedMaxResends = Math.max(numSends, 0);}

    /**
     * <p>Inactivity timeout before action in ms.
     * @return the idle time before the inactivity action fires, in ms
     */
    public int getInactivityTimeout() {return _inactivityTimeout;}

    /**
     * <p>Inactivity timeout before action.
     * @param timeout the idle time before the inactivity action fires, in ms;
     *                stored unclamped
     */
    public void setInactivityTimeout(int timeout) {_inactivityTimeout = timeout;}

    /**
     * <p>Action taken when the inactivity timeout fires.
     * @return the inactivity action
     */
    public int getInactivityAction() {return _inactivityAction;}

    /**
     * <p>Action taken when the inactivity timeout fires.
     * @param action one of INACTIVITY_ACTION_NOOP, _DISCONNECT or _SEND
     */
    public void setInactivityAction(int action) {_inactivityAction = action;}

    /**
     * <p>Maximum window size cap.
     * @return per-connection cap if set, otherwise the Tuner-managed global ceiling
     */
    public int getMaxWindowSize() {
        if (_maxWindowSize > 0)
            return Math.min(_maxWindowSize, Connection.getGlobalMaxWindowSize());
        return Connection.getGlobalMaxWindowSize();
    }

    /**
     * <p>A value of 0 or less resets to the Tuner-managed global default.
     * Clamped to [2, ABSOLUTE_MAX_WINDOW].
     * @param msgs messages in flight; &lt;= 0 clears the per-connection override
     */
    public void setMaxWindowSize(int msgs) {
        if (msgs <= 0) {
            _maxWindowSize = 0;
        } else if (msgs > Connection.ABSOLUTE_MAX_WINDOW) {
            _maxWindowSize = Connection.ABSOLUTE_MAX_WINDOW;
        } else if (msgs < 2) {
            _maxWindowSize = 2;
        } else {
            _maxWindowSize = msgs;
        }
    }

    /**
     * <p>Inbound buffer size.
     * @return the inbound buffer size
     */
    public int getInboundBufferSize() {return _inboundBufferSize;}

    /**
     * <p>Inbound buffer size in bytes.
     * @param bytes the receive buffer size in bytes, stored unclamped
     */
    public void setInboundBufferSize(int bytes) {_inboundBufferSize = bytes;}

    /**
     * <p>Maximum packets to buffer regardless of byte size (hybrid byte+packet limit).
     * @return the inbound packet-count cap
     */
    public int getMaxPacketCount() {return _maxPacketCount;}

    /**
     * <p>In congestion avoidance, window grows at 1/(windowSize*factor).
     * I2P uses messages vs TCP's bytes, so factor=maxMessageSize mimics TCP;
     * smaller factor grows faster.
     * @return the congestion avoidance growth rate factor
     */
    public int getCongestionAvoidanceGrowthRateFactor() {return _congestionAvoidanceGrowthRateFactor;}

    /**
     * <p>Congestion avoidance growth rate factor.
     * @param factor window growth divisor in congestion avoidance
     */
    public void setCongestionAvoidanceGrowthRateFactor(int factor) {_congestionAvoidanceGrowthRateFactor = factor;}

    /**
     * <p>In slow start, window grows at 1/factor.
     * factor=maxMessageSize mimics TCP; smaller factor grows faster.
     * @return the slow start growth rate factor
     */
    public int getSlowStartGrowthRateFactor() {return _slowStartGrowthRateFactor;}
    /**
     * <p>Slow start growth rate factor.
     * @param factor window growth divisor during slow start
     */
    public void setSlowStartGrowthRateFactor(int factor) {_slowStartGrowthRateFactor = factor;}

    /**
     * <p>Max connections per minute from a single peer.
     * @return the max conns per minute
     * @since 0.7.14 no public setters
     */
    public int getMaxConnsPerMinute() {return _maxConnsPerMinute;}

    /**
     * <p>Max connections per hour.
     * @return the max conns per hour
     */
    public int getMaxConnsPerHour() {return _maxConnsPerHour;}

    /**
     * <p>Max connections per day.
     * @return the max conns per day
     */
    public int getMaxConnsPerDay() {return _maxConnsPerDay;}

    /**
     * <p>Max total connections per minute.
     * @return the max total conns per minute
     */
    public int getMaxTotalConnsPerMinute() {return _maxTotalConnsPerMinute;}

    /**
     * <p>Max total connections per hour.
     * @return the max total conns per hour
     */
    public int getMaxTotalConnsPerHour() {return _maxTotalConnsPerHour;}

    /**
     * <p>Max total connections per day.
     * @return the max total conns per day
     */
    public int getMaxTotalConnsPerDay() {return _maxTotalConnsPerDay;}

    /**
     * <p>Concurrent stream ceiling a manager enforces; see PROP_MAX_STREAMS.
     * @return the max concurrent streams
     * @since 0.9.3 no public setter
     */
    public int getMaxConns() {return _maxConns;}

    /**
     * <p>Whether the access list is enabled.
     * @return whether access list enabled
     */
    public boolean isAccessListEnabled() {return _accessListEnabled;}

    /**
     * <p>Whether the blacklist is enabled.
     * @return whether blacklist enabled
     */
    public boolean isBlacklistEnabled() {return _blackListEnabled;}

    /**
     * <p>Access list.
     * @return the access list
     */
    public Set<Hash> getAccessList() {return _accessList;}

    /**
     * <p>Destinations refused outright, consulted when blacklisting is enabled.
     * @return the set as held, without copying; null unless
     * {@link #isBlacklistEnabled} is true
     */
    public Set<Hash> getBlacklist() {return _blackList;}

    /**
     * <p>"reset", "drop", "http", or custom string; default "reset" @since 0.9.34.
     * @return the action taken when a connection limit is exceeded
     */
    public String getLimitAction() {return _limitAction;}

    /**
     * <p>
     * Mostly handled on router side; PacketQueue needs to know for override limits @since 0.9.34.
     * @return the number of ElGamal tags to send
     */
    public int getTagsToSend() {return _tagsToSend;}

    /**
     * <p>Tag count below which the session is considered tag-short.
     * @return the tag count below which the session is considered tag-short
     * @since 0.9.34
     */
    public int getTagThreshold() {return _tagThreshold;}

    /**
     * <p>Copy the access/blacklist sets and their enable flags from another instance.
     * @param opts source of the lists to share
     */
    private void initLists(ConnectionOptions opts) {
        _accessList = opts.getAccessList();
        _blackList = opts.getBlacklist();
        _accessListEnabled = opts.isAccessListEnabled();
        _blackListEnabled = opts.isBlacklistEnabled();
    }

    /**
     * <p>Build the access/blacklist sets from a comma, semicolon or space separated
     * {@link #PROP_ACCESS_LIST}, logging and skipping unparseable entries.
     * @param opts properties to read the enable flags and hash list from
     */
    private void initLists(Properties opts) {
        boolean accessListEnabled = getBool(opts, PROP_ENABLE_ACCESS_LIST, false);
        boolean blackListEnabled = getBool(opts, PROP_ENABLE_BLACKLIST, false);
        Set<Hash> accessList;
        Set<Hash> blackList;
        if (accessListEnabled) {accessList = new HashSet<>();}
        else {accessList = Collections.emptySet();}
        if (blackListEnabled) {blackList = new HashSet<>();}
        else {blackList = Collections.emptySet();}
        if (accessListEnabled || blackListEnabled) {
            String hashes = opts.getProperty(PROP_ACCESS_LIST);
            if (hashes == null) {return;}
            StringTokenizer tok = new StringTokenizer(hashes, ",; ");
            while (tok.hasMoreTokens()) {
                String hashstr = tok.nextToken();
                Hash h = ConvertToHash.getHash(hashstr);
                if (h == null) {error("Invalid entry in access list: " + hashstr);}
                else if (blackListEnabled) {blackList.add(h);}
                else {accessList.add(h);}
            }
        }
        _accessList = accessList;
        _blackList = blackList;
        _accessListEnabled = accessListEnabled;
        _blackListEnabled = blackListEnabled;
        if (_accessListEnabled && _accessList.isEmpty()) {
            error("Connection access list enabled but no valid entries; no peers can connect");
        } else if (_blackListEnabled && _blackList.isEmpty()) {
            error("Connection blacklist enabled but no valid entries; all peers can connect");
        }
    }

    /**
     * <p>Log an error message against the ConnectionOptions log.
     * @param s message describing the problem
     */
    private static void error(String s) {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        Log log = ctx.logManager().getLog(ConnectionOptions.class);
        log.error(s);
    }

    /**
     * <p>Human-readable summary of the options, as {@code * key: value} continuation
     * lines with a unit on every measured value.
     */
    @Override
    public String toString() {
        List<Option> opts = options();
        List<String> segs = new ArrayList<>(opts.size());
        for (Option o : opts) {segs.add(o._label + ": " + o._display);}
        return joinLogSegments(segs);
    }

    /**
     * <p>One option for the log formatters: the label a reader sees, the configured
     * value used to decide whether it changed, and the string to print. The
     * configured value is kept beside the display form because the display is
     * lossy - a scaled size renders 1730 and 1740 identically - so comparing
     * displays would drop a real change.
     */
    private static final class Option {
        /** <p>Prose label a reader sees. */
        private final String _label;
        /** <p>Configured value, in a form that compares exactly. */
        private final Object _raw;
        /** <p>Value with its unit, or the prose for a sentinel. */
        private final String _display;

        /**
         * <p>Binds the three forms of one setting together for the life of the entry,
         * so the full dump and the change diff read the same row.
         *
         * @param label the prose label a reader sees
         * @param raw the configured value, compared for equality
         * @param display the value with its unit, or the prose for a sentinel
         */
        Option(String label, Object raw, String display) {
            _label = label;
            _raw = raw;
            _display = display;
        }
    }

    /**
     * <p>Every option this object holds, in a fixed order, with a unit on every
     * measured value and prose in place of the numeric sentinels (-1, 0) a reader
     * would otherwise have to look up. Shared by {@link #toString()} and
     * {@link #describeChanges} so the full dump and the diff cannot disagree about
     * what a value means.
     *
     * @return all of the options, in display order, non-null
     * @since 0.9.72+
     */
    private List<Option> options() {
        List<Option> opts = new ArrayList<>(16);
        opts.add(new Option("Connect delay", Integer.valueOf(_connectDelay),
                            _connectDelay > 0 ? formatDuration(_connectDelay) : "none"));
        opts.add(new Option("Max message size", Integer.valueOf(_maxMessageSize), formatBytes(_maxMessageSize)));
        opts.add(new Option("Max initial size", Integer.valueOf(_maxInitialMessageSize),
                            formatBytes(_maxInitialMessageSize)));
        opts.add(new Option("RTT", Integer.valueOf(getRTT()), formatDuration(getRTT())));
        opts.add(new Option("Resend delay", Integer.valueOf(_retransmitDelay), formatDuration(_retransmitDelay)));
        opts.add(new Option("Ack delay", Integer.valueOf(_ackDelay), formatDuration(_ackDelay)));
        opts.add(new Option("Window size", Integer.valueOf(_windowSize), formatBytes(_windowSize)));
        opts.add(new Option("Max resends", Integer.valueOf(_maxResends), String.valueOf(_maxResends)));
        opts.add(new Option("Established resends", Integer.valueOf(_establishedMaxResends),
                            _establishedMaxResends > 0 ? String.valueOf(_establishedMaxResends) :
                                                        "four times max resends"));
        opts.add(new Option("Stall give-up", Long.valueOf(_stallGiveupMs), formatDuration(_stallGiveupMs)));
        opts.add(new Option("Write timeout", Long.valueOf(getWriteTimeout()), formatTimeout(getWriteTimeout())));
        opts.add(new Option("Read timeout", Long.valueOf(getReadTimeout()), formatTimeout(getReadTimeout())));
        opts.add(new Option("Inactivity timeout", Integer.valueOf(_inactivityTimeout),
                            _inactivityTimeout > 0 ? formatDuration(_inactivityTimeout) : "disabled"));
        opts.add(new Option("Inbound buffer", Integer.valueOf(_inboundBufferSize), formatBytes(_inboundBufferSize)));
        // 0 is not a zero-size cap: setMaxWindowSize() normalises it to the
        // Tuner-managed global, so say whose value is in force.
        opts.add(new Option("Max window size", Integer.valueOf(_maxWindowSize),
                            _maxWindowSize > 0 ? formatBytes(_maxWindowSize) : "Tuner default"));
        opts.add(new Option("Max connections", connLimitsRaw(_maxConnsPerMinute, _maxConnsPerHour, _maxConnsPerDay),
                            formatConnLimits(_maxConnsPerMinute, _maxConnsPerHour, _maxConnsPerDay)));
        opts.add(new Option("Max total connections",
                            connLimitsRaw(_maxTotalConnsPerMinute, _maxTotalConnsPerHour, _maxTotalConnsPerDay),
                            formatConnLimits(_maxTotalConnsPerMinute, _maxTotalConnsPerHour, _maxTotalConnsPerDay)));
        return opts;
    }

    /**
     * <p>Describes only the options that differ from this object's, so a log line
     * about a change does not repeat the whole set. The configured values are
     * compared, not the display forms, so a change too small to show up once
     * rounded is still reported.
     *
     * @param next the options being applied, non-null
     * @return {@code * label: old -> new} continuation lines for the changed
     *         options, empty if nothing differs, non-null
     * @since 0.9.72+
     */
    String describeChanges(ConnectionOptions next) {
        List<Option> before = options();
        List<Option> after = next.options();
        List<String> segs = new ArrayList<>(after.size());
        // Both lists come from options(), so they are the same length and carry the
        // same labels in the same order - pairing them by index is safe.
        for (int i = 0; i < after.size(); i++) {
            Option now = after.get(i);
            Option old = before.get(i);
            if (!Objects.equals(old._raw, now._raw))
                {segs.add(now._label + ": " + old._display + " -> " + now._display);}
        }
        return joinLogSegments(segs);
    }

    /**
     * <p>Joins {@code key: value} pairs onto {@code \n* } continuation lines,
     * breaking before a line would run past {@link #LOG_LINE_BUDGET} characters
     * or carry more than {@link #LOG_SEGS_PER_LINE} pairs, so a wide option set
     * cannot overflow the log's line-length budget.
     *
     * @param segs the pairs to render, in display order, non-null
     * @return the continuation lines, empty if there are no pairs, non-null
     * @since 0.9.72+
     */
    static String joinLogSegments(List<String> segs) {
        StringBuilder buf = new StringBuilder(segs.size() * 24);
        StringBuilder line = new StringBuilder(LOG_LINE_BUDGET + 8);
        int onLine = 0;
        for (String seg : segs) {
            if (onLine > 0 &&
                (onLine >= LOG_SEGS_PER_LINE || line.length() + seg.length() + 3 > LOG_LINE_BUDGET)) {
                buf.append("\n* ").append(line);
                line.setLength(0);
                onLine = 0;
            }
            if (onLine > 0) {line.append(" * ");}
            line.append(seg);
            onLine++;
        }
        if (onLine > 0) {buf.append("\n* ").append(line);}
        return buf.toString();
    }

    /**
     * <p>Formats a byte count with its unit. Exact rather than scaled: a diff reading
     * "1.7KiB -&gt; 1.7KiB" would hide a real change, and every size here is small
     * enough to read as a byte count.
     *
     * @param bytes the count to format
     * @return the value with its unit, e.g. "1730B"
     */
    private static String formatBytes(long bytes) {
        return bytes + "B";
    }

    /**
     * <p>Formats a duration in ms. {@link net.i2p.data.DataHelper#formatDuration}
     * rounds to the largest whole unit, so it would hide a change like 2000ms
     * becoming 2001ms, and it states 90s as "1m". These values are all set in
     * milliseconds, so they are printed the way they are set.
     *
     * @param ms the duration in milliseconds
     * @return the duration with its unit, exact
     */
    private static String formatDuration(long ms) {
        return ms + "ms";
    }

    /**
     * <p>Formats a socket timeout, naming the two sentinel values instead of
     * printing them as numbers: -1 never gives up, 0 never blocks.
     *
     * @param ms the timeout in milliseconds
     * @return the duration with its unit, or the prose for a sentinel
     */
    private static String formatTimeout(long ms) {
        if (ms < 0) {return "never";}
        if (ms == 0) {return "immediately";}
        return formatDuration(ms);
    }

    /**
     * <p>The three connection-rate limits as one comparable value, so a change to any
     * period shows up in the diff even when the display form names only the capped
     * ones.
     *
     * @param perMin connections allowed per minute, 0 for no limit
     * @param perHour connections allowed per hour, 0 for no limit
     * @param perDay connections allowed per day, 0 for no limit
     * @return the three counts, non-null
     */
    private static String connLimitsRaw(int perMin, int perHour, int perDay) {
        return perMin + "/" + perHour + "/" + perDay;
    }

    /**
     * <p>Formats one of the connection-rate limits, naming only the periods that
     * are actually capped.
     *
     * @param perMin connections allowed per minute, 0 for no limit
     * @param perHour connections allowed per hour, 0 for no limit
     * @param perDay connections allowed per day, 0 for no limit
     * @return e.g. "300/min", or "unlimited" when no period is capped
     */
    private static String formatConnLimits(int perMin, int perHour, int perDay) {
        StringBuilder buf = new StringBuilder(32);
        if (perMin > 0) {buf.append(perMin).append("/min");}
        if (perHour > 0) {
            if (buf.length() > 0) {buf.append(", ");}
            buf.append(perHour).append("/hour");
        }
        if (perDay > 0) {
            if (buf.length() > 0) {buf.append(", ");}
            buf.append(perDay).append("/day");
        }
        return buf.length() > 0 ? buf.toString() : "unlimited";
    }

    /**
     * <p>Maximum key: value pairs on one log continuation line, however short they are.
     */
    private static final int LOG_SEGS_PER_LINE = 8;

    /**
     * <p>Maximum characters of key: value pairs on one log continuation line,
     * leaving room for the leading "* " and the message that introduced them.
     */
    private static final int LOG_LINE_BUDGET = 88;

    /**
     * <p>Maximum inbound buffer cap, tunable via Tuner.
     * Default 8MB accommodates high-BDP paths without excess memory use.
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int maxInboundBuffer = 8 * 1024 * 1024;

    /**
     * <p>Maximum inbound buffer cap, tunable via Tuner.
     * @return the inbound buffer cap in bytes
     * @since 0.9.70+
     */
    public static int getMaxInboundBufferStatic() { return maxInboundBuffer; }
    /**
     * <p>Maximum inbound buffer cap, clamped to [512KB, a share of the heap].
     * @param val the inbound buffer cap in bytes
     * @since 0.9.70+
     */
    public static void setMaxInboundBufferStatic(int val) {
        maxInboundBuffer = inboundBufferCap(val, SystemVersion.getMaxMemory());
    }

    /**
     * <p>Smallest inbound buffer cap any router may be given, in bytes. Below this
     * a stream cannot hold a window's worth of the smallest messages, so a
     * reader that pauses briefly stalls the sender.
     *
     * @since 0.9.72+
     */
    static final int MIN_INBOUND_BUFFER = 512 * 1024;

    /**
     * <p>Largest inbound buffer cap any router may be given, in bytes, whatever the
     * heap. This is the bound the parameter has always had; the heap share below
     * can only bring it lower, never raise it.
     *
     * @since 0.9.72+
     */
    static final int MAX_INBOUND_BUFFER = 64 * 1024 * 1024;

    /**
     * <p>How many inbound streams' full buffers may together equal the heap. The
     * buffer is per stream, so this is the concurrency the heap is sized for: a
     * 4 GiB heap allows 64 MiB a stream, a 128 MiB heap allows 8 MiB.
     *
     * @since 0.9.72+
     */
    static final int INBOUND_BUFFER_HEAP_SHARES = 64;

    /**
     * <p>The bound to apply to a requested inbound buffer cap. Pure decision - no
     * context or runtime access, safe for unit tests.
     * <p>The ceiling used to be a constant: 64 MiB per inbound stream on every
     * router, while the formula that sizes the buffer,
     * {@code maxMessageSize x (6 x maxWindowSize / 2 + 2)}, evaluates to about
     * 3.2 GB at the shipped defaults, so the constant was always the binding
     * term. A 128 MiB router therefore let a single inbound stream buffer half
     * its heap, and a handful of them asked for more than the heap holds. The
     * heap is what actually bounds this, so the ceiling is now a share of it,
     * with the old constant kept as the absolute upper bound.
     *
     * @param requested the cap the Tuner or configuration asks for
     * @param maxMemoryBytes the JVM's maximum heap, as {@link SystemVersion}
     *                       reports it; 0 or less leaves the absolute bound in
     *                       force, for a runtime that cannot report one
     * @return the cap to use, never below {@link #MIN_INBOUND_BUFFER} and never
     *         above {@link #MAX_INBOUND_BUFFER}
     * @since 0.9.72+
     */
    static int inboundBufferCap(int requested, long maxMemoryBytes) {
        long ceiling = MAX_INBOUND_BUFFER;
        if (maxMemoryBytes > 0) {
            ceiling = Math.min(ceiling, maxMemoryBytes / INBOUND_BUFFER_HEAP_SHARES);
        }
        if (ceiling < MIN_INBOUND_BUFFER) {
            ceiling = MIN_INBOUND_BUFFER;
        }
        return Math.max(MIN_INBOUND_BUFFER, (int) Math.min(ceiling, Math.max(0, requested)));
    }

    /** <p>Initialize inbound buffer size and packet count cap. */
    private void initializeInboundBufferSize() {
        int minRequiredBufferSize = getMaxMessageSize() * ((6 * getMaxWindowSize()) / 2 + 2);
        setInboundBufferSize(Math.min(minRequiredBufferSize, maxInboundBuffer));
        _maxPacketCount = Math.max(_maxPacketCount, _inboundBufferSize / getMaxMessageSize() + 32);
    }

    /**
     * <p>Parse a boolean property from opts.
     *
     * @param opts properties to read from, may be null
     * @param name property key to look up
     * @param defaultVal fallback when opts is null or the key is absent
     * @return the parsed flag, or defaultVal if unset; anything
     *         {@link Boolean#parseBoolean} does not read as true is false
     */
    private static boolean getBool(Properties opts, String name, boolean defaultVal) {
        if (opts == null) return defaultVal;
        String val = opts.getProperty(name);
        if (val == null)  return defaultVal;
        return Boolean.parseBoolean(val);
    }

}
