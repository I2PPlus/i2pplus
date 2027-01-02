package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.I2PSocketException;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.StallRegistry;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.BandwidthEstimator;
import net.i2p.util.Log;
import net.i2p.util.LogSuppressor;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

/**
 * <p>Maintain the state controlling a streaming connection between two destinations.
 */
class Connection {

    /** <p>Router context for accessing services and configuration. */
    private final I2PAppContext _context;
    /** <p>Logger for this connection. */
    private final Log _log;
    /** <p>Manager that created and tracks this connection. */
    private final ConnectionManager _connectionManager;
    /** <p>I2P session used to send and receive messages. */
    private final I2PSession _session;
    /** <p>Destination of the remote peer, or null if not yet established. */
    private Destination _remotePeer;
    /** <p>Transient signing key for this connection, or null if not using offline keys. */
    private SigningPublicKey _transientSPK;
    /** <p>Next outbound stream ID to assign. */
    private final AtomicLong _sendStreamId = new AtomicLong();
    /** <p>Next inbound stream ID to assign. */
    private final AtomicLong _receiveStreamId = new AtomicLong();
    /** <p>Timestamp of the last packet sent, in context clock ms. */
    private volatile long _lastSendTime;
    /** <p>ID of the last message sent. */
    private final AtomicLong _lastSendId;
    /** <p>Whether a RESET packet has been received from the remote peer. */
    private final AtomicBoolean _resetReceived = new AtomicBoolean();
    /** <p>Timestamp when a RESET was sent, or 0 if none. */
    private final AtomicLong _resetSentOn = new AtomicLong();
    /** <p>Timestamp when a RESET was received, or 0 if none. */
    private final AtomicLong _resetReceivedOn = new AtomicLong();
    /**
     * <p>Wall-clock ms of the last SYN-ACK <em>re-send</em> recorded for this
     * connection, or 0 when only the initial SYN-ACK has gone out. Only
     * {@link #recordSynAckResend} writes it; the spacing gate in
     * {@link #shouldResendSynAck} treats 0 as "never re-sent" and always
     * allows the first re-send.
     */
    private volatile long _lastSynAckSentOn;
    /**
     * <p>Count of SYN-ACK re-sends triggered by retransmitted SYNs for this
     * connection. Atomic because the duplicate-SYN path runs on whichever accept
     * worker took the SYN off the shared queue, and two workers can hold
     * retransmitted SYNs for the same connection at once. The count is what
     * {@link #handshakeAbandoned(long)} compares against the re-send cap, so a
     * lost update is a stalled handshake that keeps its connection one SYN
     * longer than the cap allows.
     */
    private final AtomicInteger _synAckResends = new AtomicInteger();
    /** <p>Whether the regenerated SYN-ACK WARN has been logged for this connection (rate limit). */
    private volatile boolean _synAckWarnLogged;
    /** <p>Whether the connection is currently established and usable. */
    private final AtomicBoolean _connected = new AtomicBoolean(true);
    /** <p>Whether the final disconnect sequence has been initiated. */
    private final AtomicBoolean _finalDisconnect = new AtomicBoolean();
    /**
     * <p>Slot-release claim: CAS'd exactly once when this connection's budget
     * slot is given back (reservation token consumed, or peer fallback when
     * no token was bound), and re-armed only when a new generation binds a
     * fresh token (assignReceiveStreamId). Lets every teardown path race to
     * release without any of them draining a slot twice. The failure mode
     * that lets a hard-disconnect sweep decrement a later stream's count.
     * @since 0.9.71+
     */
    private final AtomicBoolean _slotReleaseClaimed = new AtomicBoolean();
    /** <p>Whether the connection has been hard-disconnected (unrecoverable). */
    private volatile boolean _hardDisconnected;
    /** <p>Stream for receiving incoming data from the remote peer. */
    private final MessageInputStream _inputStream;
    /** <p>Stream for sending outgoing data to the remote peer. */
    private final MessageOutputStream _outputStream;
    /** <p>Selects the appropriate scheduler for packet pacing. */
    private final SchedulerChooser _chooser;
    /** <p>Locking: _nextSendLock. */
    private long _nextSendTime;
    /** <p>Packets acked by the peer. */
    private final AtomicLong _ackedPackets = new AtomicLong();
    /** <p>When the connection was created. */
    private final long _createdOn;
    /** <p>Timestamp CLOSE was sent, or 0. */
    private final AtomicLong _closeSentOn = new AtomicLong();
    /** <p>Timestamp CLOSE was received, or 0. */
    private final AtomicLong _closeReceivedOn = new AtomicLong();
    /** <p>Unacknowledged packets counter. */
    private final AtomicInteger _unackedPacketsReceived = new AtomicInteger();
    /** <p>Congestion window end. */
    private long _congestionWindowEnd;
    /** <p>Highest throughput byte acked so far, -1 when none. */
    private final AtomicLong _highestAckedThrough = new AtomicLong(-1);
    /**
     * <p>When the highest acked byte last advanced, 0 when it never has.
     * <p>This is the age of the hole itself, and no other measurement on this
     * connection gives it: the stall episode's own anchor moves when the path changes, so
     * a stream that rotates its outbound tunnel every 30s reports a 30s stall forever
     * while nothing it sends is ever acknowledged. Measured on a live router, one
     * loopback transfer ran 10 minutes at 485 bytes a second with the head packet
     * retransmitted 120 times and no row saying the stream had not advanced once.
     */
    private volatile long _lastAckProgressOn;
    /** <p>Duplicate ACK tracking for fast retransmit (accessed inside _outboundPacketsLock). */
    private int _dupAckCount;
    /** <p>Timestamp of the last duplicate ACK. */
    private long _lastDupAck;
    /** <p>Slow start threshold. */
    private volatile int _ssthresh;
    /**
     * <p>CAS accessor for {@link #_ssthresh}, so a raise from the ACK-cadence pin
     * check cannot clobber a cut taken under {@code _outboundPacketsLock}.
     *
     * @since 0.9.72+
     */
    private static final AtomicIntegerFieldUpdater<Connection> SSTHRESH_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(Connection.class, "_ssthresh");
    /** <p>Whether this is an inbound connection. */
    private final boolean _isInbound;
    /** <p>Whether share options have been updated. */
    private boolean _updatedShareOpts;
    /**
     * <p>Packet ID (Long) to PacketLocal for sent but unacked packets.
     * Lazily allocated on the first send so inbound-only connections allocate
     * no window at all. All access (including reads) happens under
     * {@link #_outboundPacketsLock}; null until first write.
     */
    private TreeMap<Long, PacketLocal> _outboundPackets;
    /** <p>Monitor for {@link #_outboundPackets} and the sender window. Exposed via
     * {@link #getWindowLock} so ConnectionPacketHandler serializes with us. */
    private final Object _outboundPacketsLock = new Object();
    /** <p>Outbound queue. */
    private final PacketQueue _outboundQueue;
    /** <p>Packet handler for this connection. */
    private final ConnectionPacketHandler _handler;
    /**
     * <p>Options for this connection. Volatile: {@link #setOptions} replaces it
     * from an app thread while the retransmit timer and the receive path read
     * it, and a non-volatile swap has no happens-before edge with those reads.
     */
    private volatile ConnectionOptions _options;
    /** <p>Data receiver for outbound packets. */
    private final ConnectionDataReceiver _receiver;
    /**
     * <p>I2P socket for this connection. Volatile: set on the connect thread,
     * read and nulled by teardown on the timer thread, read by the app thread
     * through {@link #getSocket}.
     */
    private volatile I2PSocketFull _socket;
    /**
     * <p>Why the connection failed or gave up, in the words an application reads
     * through {@link #getConnectionError()}. Set by the give-up paths just before
     * they disconnect; null while the connection is live.
     */
    private volatile String _connectionError;
    /**
     * <p>Why a caller is disconnecting the stream, named by that caller and read
     * only by the disconnect log line. Most give-up paths record the reason on
     * {@link #_connectionError} anyway; the ones that do not - a pooled stream
     * evicted for age, the manager shutting down, the application closing a
     * socket it still thinks is live - name it here instead, so the line never
     * reports only that the connection was removed.
     */
    private volatile String _disconnectCause;
    /** <p>Timestamp a disconnect was scheduled at, or 0. */
    private final AtomicLong _disconnectScheduledOn = new AtomicLong();
    /**
     * <p>Last received on. Written on the receive/notification thread
     * (packetReceived), read by the inactivity backstop timer
     * (remoteSilentTooLong, getLastActivityOn) — volatile for a stable
     * reading across threads.
     */
    private volatile long _lastReceivedOn;
    /** <p>Activity timer. */
    private final ActivityTimer _activityTimer;
    /** <p>Last congestion highest unacked. */
    private volatile long _lastCongestionHighestUnacked;
    /**
     * <p>Consecutive loss events since the last recovery (graduated backoff).
     * Reset in {@link #ackPackets(long, long[])} once the lost window is fully recovered, and
     * decayed by one tier in {@link ResendPacketEvent#retransmit()} when a fresh strike arrives more
     * than one smoothed RTT after the previous one (see
     * {@link #decayLossStrikes(int, long, long, long)}).
     * Accessed only under the _outboundPacketsLock.
     */
    private int _lossStrikes;
    /**
     * <p>Wall-clock ms of the most recent loss strike, for strike decay.
     * Same lock discipline as {@link #_lossStrikes}.
     */
    private long _lastLossStrikeTime;
    /**
     * <p>The window in force at the most recent congestion cut, in messages, or 0 when
     * no cut is outstanding. A second cut is only worth making once the connection has
     * regrown past the first one - see {@link #mayCutWindowOnLoss(int, int)} - which is
     * what stops a lossy path from conceding the window once per round trip. Cleared
     * with the strike count when the lost window is fully recovered.
     * <p>Same lock discipline as {@link #_lossStrikes}.
     */
    private volatile int _lastCutWindow;
    /**
     * <p>Whether the established-connection resume WARN was already logged for
     * this connection object when a data packet exceeded its retransmit
     * budget. There is no reset — a pooled reconnect builds a new Connection,
     * so "once per connection" is once per object. Volatile because the flag
     * is written from the retransmit timer pass and read from the resend
     * path.
     */
    private volatile boolean _establishedResumeWarned;
    /**
     * <p>Whether an immediate retransmit-timer fire has already been granted for the
     * current overdue head-of-line packet. Cleared as soon as the timer is no longer
     * overdue, so each new overdue period gets one immediate attempt. See
     * {@link #nextRetransmitDelay}.
     */
    private boolean _immediateRtoFired;
    /**
     * <p>Whether a retransmit-stall episode is open. Set on the rising edge, which keeps
     * the warning to one line per stall instead of one per timer firing, and cleared by
     * whichever edge sees the episode end first - forward ACK progress, the next
     * retransmit pass, or the stream closing. The compare-and-set is what makes the
     * episode's outcome land exactly once, so an atomic is used rather than a flag.
     * See the retransmit timer and {@link #endStallEpisode()}.
     */
    private final AtomicBoolean _retransmitStallLogged = new AtomicBoolean();
    /**
     * <p>Clock value at which the current run of retransmit firings without forward ACK
     * progress began, or 0 when there is no such run. The stall verdict is measured
     * from here rather than from a count of firings, because RTO doubling makes a
     * count mean a different duration on every connection.
     */
    private long _retransmitStallSince;
    /**
     * <p>How many outbound-tunnel rotations the current run of retransmit firings
     * without forward ACK progress has asked for. Cleared when forward ACK
     * progress resumes, so a recovered stream gets the whole allowance again.
     * See {@link #stallRotationDue(int, int, int, int, int, long, long, long)}.
     */
    private int _stallRotations;
    /**
     * <p>How many times the head-of-line clock ({@link #HOL_DEADLINE_MS}) has been
     * answered by changing the path instead of closing the stream. Cleared when
     * forward ACK progress resumes. See
     * {@link #headOfLineEscalationRoom(int, int)}.
     */
    private int _holEscalations;
    /**
     * <p>Clock value at which the head-of-line clock was last re-anchored by a path
     * change, or 0 before the first change of the episode. The deadline is measured
     * from the later of this and the packet's creation, so a replacement path is
     * judged on the time it was given rather than on how long the packet has existed.
     * Cleared with {@link #_holEscalations} when forward ACK progress resumes. See
     * {@link #headOfLineTrialAnchorMs(long, long)}.
     */
    private long _holTrialFromMs;
    /**
     * <p>Firing count at which this stall episode last asked for a new outbound
     * tunnel, so the next ask is spaced by {@link #STALL_ROTATION_PASSES}
     * firings instead of landing on the pass that follows it.
     */
    private int _stallRotationAtPass;

    /**
     * <p>Clock value at which this stall episode last asked for a new outbound
     * tunnel, or 0 when it has not asked yet. The firing-count spacing is evidence
     * that the path is not answering; this is the rate limit beside it, so a
     * connection on a short RTO cannot spend its whole rotation allowance inside a
     * few seconds. See {@link #stallRotationDue(int, int, int, int, int, long, long, long)}.
     */
    private long _stallRotationAtMs;

    /**
     * <p>Whether the current stall episode has already reported spending its whole
     * rotation allowance without forward ACK progress. Reset when progress resumes,
     * so the next episode gets to report once too.
     * See {@link #stallExhaustedNow(int, int, boolean)}.
     */
    private boolean _stallExhaustedReported;

    /**
     * <p>Clock value at which a stalled connection was handed a different outbound
     * tunnel, or 0 when it has kept the one it started with. The liveness backstop
     * measures its give-up budget from here rather than from the packet's creation,
     * once per connection, so the path that replaces a stalled one is tried for the
     * budget it is being given instead of the remainder of the old path's. See
     * {@link #stuckLifetimeAnchor(long, long)}.
     */
    private volatile long _pathReanchoredOn;

    /**
     * <p>Clock value at which a held send-stall last published the rotation signal to
     * the router, or 0 when this connection has never done so from the hold path. The
     * hold branch runs on every retransmit pass, and a mark re-raised after the router
     * has already acted on it condemns the replacement tunnel it chose, so one mark
     * per stall episode is the whole signal. See {@link #publishStallOnHold(long, long)}.
     */
    private volatile long _stallHoldPublishedOn;

    /**
     * <p>How long the retransmit timer must go without forward ACK progress before the
     * connection is called stalled. Matches {@link #STALL_GRACE_MS} so the timer-driven
     * and the goodput-driven detectors agree on what "stalled" means rather than one
     * firing on a condition the other considers normal.
     */
    private static final long RETRANSMIT_STALL_MS = 30000;
    /**
     * <p>Counts stall episodes: one event the first time a run of retransmit
     * firings goes without forward ACK progress, and none for the firings that
     * follow inside the same run.
     * <p>The counter exists for the one beside it. {@code stream.con.stallRotation}
     * counts decisions and is capped per episode at {@link #STALL_ROTATION_MAX}, so
     * its total cannot be read as streams affected: a live router logged 6,891
     * rotations in 38 minutes, which the cap says is at least 1,148 streams, while
     * {@code stream.con.stallDetected} reported 10 events - and that is a different
     * rule, the byte-level one in {@code evaluateFloor()}, which never sees a stream
     * that is acknowledged but not advancing. Without the episode count there is no
     * denominator for the rotations, and no way to tell a cadence change from a
     * traffic change.
     *
     * @since 0.9.72+
     */
    static final String STAT_NO_ACK_PROGRESS = "stream.con.noAckProgress";

    /**
     * <p>Path rotations a stall episode used before forward ACK progress resumed.
     * <p>The rotation counter is one event per tunnel asked for, so it can only be read
     * as a rate; this is the per-episode distribution - how many tunnels a stream needed
     * before its path answered - which is the number that says whether a smaller
     * allowance would have cost anything. Zero is a real answer: the stall cleared
     * without changing path.
     *
     * @since 0.9.72+
     */
    static final String STAT_STALL_ROTATION_OUTCOME = "stream.con.stallRotationOutcome";

    /**
     * <p>Path rotations a stall episode spent when it ended by the stream closing
     * instead of by forward ACK progress resuming.
     * <p>Written on the close exit because the resume edge cannot see every ending - an
     * episode that ends in a close records nothing there. Measured on a live router on
     * 2026-12-23, 76 episodes opened and one outcome sample landed. The two counters
     * together are the per-episode distribution the rotation allowance was sized
     * against; either one alone is not, and over 73 minutes they read 9 episodes
     * recovered at a mean of 3 rotations against 678 closed at a mean of 5.
     *
     * @since 0.9.72+
     */
    static final String STAT_STALL_ROTATION_UNRESOLVED = "stream.con.stallRotationUnresolved";

    /**
     * <p>Retransmit firings without forward ACK progress between two outbound-tunnel
     * rotations for one stalled stream.
     * <p>The stall verdict is measured in time because RTO doubling makes a firing
     * count a different duration on every connection; the retry spacing is counted
     * in firings because it has to track the path's own round trip. Four firings
     * measured 5.4s on a live router (23 firings in 31s), about twice the 2.2s
     * median round trip these destinations answer a handshake in, so each tunnel
     * gets a round trip and a half to produce forward ACK progress before the
     * stream moves off it.
     *
     * @since 0.9.72+
     */
    static final int STALL_ROTATION_PASSES = 4;
    /**
     * <p>Outbound-tunnel rotations one stall episode may ask for.
     * <p>Bounded so a destination that has simply gone cannot spend a whole pool
     * through one stream: the measured episode ran 76s and 60 retransmits of a
     * single head-of-line packet, which is six rotations at
     * {@link #STALL_ROTATION_PASSES} firings apart, and the liveness backstop ends
     * the stream after that whatever the rotations achieve.
     *
     * @since 0.9.72+
     */
    static final int STALL_ROTATION_MAX = 6;
    /**
     * <p>Minimum wall-clock spacing between two outbound-tunnel rotations of one
     * stalled stream, beside the {@link #STALL_ROTATION_PASSES} firing spacing.
     * <p>The firing count is the right evidence gate because it tracks the path's
     * own round trip, but it is not a rate. A connection whose RTO comes from its
     * own RTT sample spends the whole {@link #STALL_ROTATION_MAX} allowance in
     * under three seconds on a fast path: four firings at a 100ms floor is 400ms,
     * so six tunnels are tried and the stream has learned nothing new six times.
     * Measured on a live router running this build: 6,891 rotations in 38 minutes,
     * at least 1,148 streams behind them at the cap, against 10 byte-level stall
     * detections. Four firings measured 5.4s at the 1.1s round trip those paths
     * run, so this floor binds only below a 500ms RTO - it guards the fast path
     * P-1 made possible and leaves the measured ordinary cadence alone.
     *
     * @since 0.9.72+
     */
    static final long STALL_ROTATION_MIN_SPACING_MS = 2000;
    /**
     * <p>Outbound paths one send-stalled stream is tried on before the liveness
     * backstop closes it: the path it stalled on, plus the replacement its stall
     * mark buys it.
     * <p>The hold branch of the backstop leaves a stream whose peer still answers to
     * retransmit, and until now that hold ended only when the peer fell silent for a
     * whole inactivity window - five minutes on a live router, with the head packet
     * resent 50 times down a path that had not carried a byte since the hold began.
     * Nothing closed, so the application's own patience fired first and the stream
     * stayed a zombie the whole time. One replacement path per hold is the recovery
     * the hold exists to wait for; a second path that also spends the budget is
     * evidence the destination is gone, not that the path was wrong.
     *
     * @since 0.9.72+
     */
    static final int STALL_PATH_TRIALS = 2;

    /**
     * <p>Path trials a stream whose remote has gone silent is given, fewer than
     * {@link #STALL_PATH_TRIALS}.
     * <p>Silence used to be read only as proof the destination is gone, so a silent
     * stream was closed with its path trials unspent. Silence is also what a broken
     * forward path looks like from this end - the remote stops sending once our
     * acknowledgements stop reaching it - so one path change is tried before the
     * stream is given up. One, not two: a destination that is really gone pays one
     * extra trial window, not two.
     *
     * @since 0.9.72+
     */
    static final int SILENCE_STALL_PATH_TRIALS = 1;

    /**
     * <p>How far apart two stall marks for one path have to be to both take effect.
     * <p>The mark is path-level and one browser fetch is a dozen streams, so a path
     * with bad delivery was marked once per stalled stream - 332 marks a minute on a
     * live router, and 122 outbound-tunnel rotations a minute, every pair to that
     * destination leaving its tunnel at the once-per-5s rate a live mark permits. One
     * mark per window keeps the signal, since the path stays marked for the mark's own
     * lifetime, while a burst of streams can no longer re-blame the replacement tunnel
     * a rotation just chose.
     *
     * @since 0.9.72+
     */
    static final long STALL_MARK_WINDOW_MS = 30 * 1000L;

    /**
     * <p>How long a mark written by a connect giving up on an unacknowledged SYN
     * stands on its own.
     * <p>Shorter than the router's rotation cooldown, because the evidence behind it is
     * shorter. A retransmit stall is not declared until {@link #STALL_GRACE_MS} of no
     * forward progress and is re-tested on every retransmit pass after that; a give-up
     * is one unacknowledged packet and the 16-22s spent waiting for its SYN-ACK. 45s is
     * two measured connect windows, so the retry after a give-up is not handed the path
     * that just failed, and it is a quarter of the 3-minute cooldown the stall verdict
     * keeps. Measured over 20 minutes on a live router: 304 SYN marks a minute against
     * 10 stall marks in the same ring, so the shared lifetime had the weak verdict
     * holding healthy established tunnels off their path for eight connect windows
     * each.
     *
     * @since 0.9.72+
     */
    static final long SYN_MARK_TTL_MS = 45 * 1000L;

    /**
     * <p>Stat name for an established stream closed cleanly with data we had sent
     * still unacknowledged.
     * <p>This is the close that ends a transfer without anything above streaming
     * knowing why. A clean close is normally the second half of a two-CLOSE handshake
     * with nothing outstanding, and 3,017 of those in one 62-minute window are not a
     * finding. A clean close of a stream that still had unacked packets is: the
     * application gave up on a transfer the router was still carrying, and until now
     * the only row for it was at debug, where this router does not run streaming.
     * <p>The value written is the packets left unacknowledged at the close, so the sample
     * count answers how many closes were truncated and the distribution answers how much
     * was still on the wire when they were.
     *
     * @since 0.9.72+
     */
    static final String STAT_CLEAN_CLOSE_BACKLOG = "stream.con.closedWithBacklog";

    /**
     * <p>Stat name for an established stream cut short by a hard disconnect while
     * data we had sent was still unacknowledged.
     * <p>The other half of the same measurement. A transfer that stops mid-body ends
     * on a RESET, not a clean close, so {@link #STAT_CLEAN_CLOSE_BACKLOG} stays at 0
     * for it: measured on a live router on 2026-12-23 a 151 MB fetch delivered 21.8 MB
     * and then died on a read timeout, and the backlog row never fired. Counting both
     * exits is what makes the two close paths comparable; one of them alone reads as
     * "transfers do not end with a backlog".
     * <p>The value written is the packets left unacknowledged at the close, so the sample
     * count answers how many streams were cut short and the distribution answers how big
     * the cut was - one packet held at the head of the window and a window-full of
     * unsent body are not the same finding, and a count of 1 for both cannot tell them.
     *
     * @since 0.9.72+
     */
    static final String STAT_HARD_CLOSE_BACKLOG = "stream.con.hardClosedWithBacklog";

    /**
     * <p>Stat name for the subset of those hard disconnects whose close reason names the
     * path - a spent retransmit budget, a peer that answered nothing, or a send the
     * router could not carry.
     * <p>The total alone cannot be acted on. Measured on a live router on 2026-12-23,
     * 785 backlog events in 13 minutes were all one benign class - a packet arriving for
     * a stream this side had already closed - so the total reported a truncated-transfer
     * rate that contained no truncated transfers, and the path-failure subset that would
     * justify a longer budget or a different path was invisible without reading the log
     * and counting the causes by hand.
     * <p>Only this subset is split out. The stall class is already counted per episode as
     * {@link #STAT_STALL_ROTATION_UNRESOLVED}, and the application class is the total
     * less the other two, so a third counter would restate what the two already give.
     *
     * @since 0.9.72+
     */
    static final String STAT_HARD_CLOSE_BACKLOG_PATH = "stream.con.hardClosedBacklogPath";

    /** <p>Held streams that marked their destination for outbound tunnel rotation. */
    static final String STAT_STALL_HOLD_MARK = "stream.con.stallHoldMark";

    /** <p>Stall signals a mark already inside the write window made unnecessary. */
    static final String STAT_STALL_HOLD_MARK_SUPPRESSED = "stream.con.stallHoldMarkSuppressed";

    /**
     * <p>Every pass that left a stalled stream running because the peer was still
     * answering, whether or not a row was written for it.
     * <p>The hold row is on a per-path reporting ladder now, so the rows no longer
     * count the holds: measured over 11h28m on a live router, 36,911 rows named 36,911
     * streams and only about 90 destinations, and the ladder writes a handful per
     * destination. This is what keeps the family measurable once the rows are gone.
     *
     * @since 0.9.72+
     */
    static final String STAT_STALL_HELD = "stream.con.stallHeld";

    /**
     * <p>Fixed-point congestion-avoidance credit for the deterministic growth
     * ratchet in {@code ConnectionPacketHandler.adjustWindow}. Increments are
     * derived from accumulated ACK credit instead of a per-ACK random draw,
     * giving the same expected growth rate as the probabilistic gate without
     * RNG noise. Holds the 20-bit fractional remainder of the accumulator.
     * Must only be read/written while holding {@link #_outboundPacketsLock};
     * carried across a window cut by
     * {@link ConnectionPacketHandler#caCreditAfterCut(long)}, which caps what a
     * cut may carry rather than discarding it.
     * @since 0.9.71+
     */
    long _caWindowAccumulator;

    /** <p>Pacing rate in bytes per second, for smooth transmission. */
    private volatile long _pacingRate; // bytes per second; refreshed on window/RTT change, read by calculatePacingDelay
    /** <p>Last packet send time. */
    private volatile long _lastPacketSendTime;
    /** <p>Pacing lock. */
    private final Object _pacingLock = new Object();

    /** <p>Window size saved before the remote choked us, restored on unchoke.
     *  -1 means no saved value (not choked, or choked before field existed). */
    private volatile int _preChokeWindowSize = -1;
    /** <p>Whether the other side has choked us. */
    private volatile boolean _isChoked;
    /** <p>Whether we are choking the other side. */
    private volatile boolean _isChoking;
    /** <p>When we last sent a choke ACK, for persist-timer rate-limiting of re-asserts. */
    private volatile long _lastChokeAckTime;
    /** <p>When we last logged the persist-timer auto-unchoke WARN, to rate-limit it
     *  against a persistently choked peer. 0 = never (resets on unchoke). */
    private volatile long _lastPersistWarnTime;
    /** <p>When the current choke-toggle counting window opened, 0 when no toggle
     * has been counted. The window reopens after FLAP_WINDOW_MS so old toggles
     * cannot make a later one look like flapping. */
    private volatile long _chokedFlapStart;
    /** <p>Choke toggles counted since _chokedFlapStart, reset when the flapping
     *  row is logged so a long flap reports once per FLAP_TOGGLES toggles. */
    private volatile int _chokedToggles;
    /** <p>Unchoke messages pending. */
    private final AtomicInteger _unchokesToSend = new AtomicInteger();
    /** <p>Ack since congestion. */
    private final AtomicBoolean _ackSinceCongestion;
    /** <p>Notify this on connection (or connection failure). */
    private final Object _connectLock;
    /** <p>Locking for _nextSendTime. */
    private final Object _nextSendLock;
    /** <p>How many messages have been resent and not yet ACKed. */
    private final AtomicInteger _activeResends = new AtomicInteger();
    /**
     * <p>Set when a soft failure triggers an immediate retransmit pass, so the
     * resend loop can tag those resends as soft (not consuming the hard
     * retransmit budget).  Written on the router callback thread in
     * {@link #scheduleSoftFailureRetransmit}, read and cleared atomically on
     * the timer thread in {@link RetransmitEvent#timeReached}.  Cleared on
     * cancel so a cancelled soft pass cannot leak into a later RTO-driven
     * pass. An AtomicBoolean, not a plain flag, because the setter and the
     * timer's read-then-clear run without a shared monitor.
     */
    private final AtomicBoolean _softFailureResendPending = new AtomicBoolean();
    /**
     * <p>Asks the next send through {@link PacketQueue#enqueue(PacketLocal)} to use
     * {@link net.i2p.client.SendMessageOptions#setFreshConnection(boolean)} and
     * rotate to a different outbound tunnel instead of retrying the same one.
     * Three sites arm it: a soft send failure
     * ({@link #scheduleSoftFailureRetransmit}), a SYN or SYN-ACK the handshake has
     * to give up on, and a retransmit stall on an established stream. Only the
     * first packet after the arming carries the marker; the rest reuse the tunnel
     * it picked, so the handover settles before any data flows and an in-flight
     * download is never disturbed.
     * <p>Consumed exactly once, by
     * {@link #consumeNextSendFreshConnection()}, and deliberately not cleared when
     * the retransmit timer is cancelled: cancelling is routine - every fully
     * ACKed window does it - and dropping a pending rotation there threw away the
     * one recovery a stalled stream had asked for. An AtomicBoolean because the
     * setters and the consumer share no monitor.
     */
    private final AtomicBoolean _nextSendFreshConnection = new AtomicBoolean();

    /**
     * <p>How many outbound-tunnel rotations this connect has spent. A rotation
     * costs a fresh tunnel selection from the pool and discards the tunnel a
     * SYN-ACK may be travelling back on, so it is bounded rather than one per
     * resend: measured un-latched, one connect rotated on every resend - 2,186
     * rotations after two sends, 2,087 after three, 1,898 after four, down to 3
     * after thirteen, 12,918 rotations against 1,046 successful opens, and the
     * SYN cadence collapsed to roughly one send per 9s against a nominal 916ms
     * interval. Rotating repeatedly slows the handshakes it is meant to rescue.
     * The bound is what the handshake's own budget can pay for, not a constant
     * - see {@link #synRotationAllowance(long, long, int)}.
     */
    private final AtomicInteger _synRotations = new AtomicInteger();

    /**
     * <p>When this connect spent its most recent outbound-tunnel rotation, or 0
     * while it has spent none. The wait gate for the next rotation is measured
     * from here, not from the SYN's age, so a repeat rotation cannot fire on the
     * resend right after the first. Volatile: written on the retransmit timer
     * thread, read on the ACK path and at disconnect.
     *
     * @since 0.9.72+
     */
    private volatile long _synRotatedAt;

    /**
     * <p>Count of consecutive retransmit timer firings without ACK progress
     * (highestAckedThrough unchanged).  Used to detect stalled downloads
     * on slow/lossy paths where soft-failure rotation does not trigger.
     * Reset to 0 only when ackPackets() was called since the last
     * retransmit fire (i.e., when the peer actually delivered ACKs).
     * Mutated on the retransmit timer thread inside
     * {@link RetransmitEvent#checkRetransmitStall()}, a synchronized method,
     * so under the Connection monitor; volatile for the unlocked reads
     * elsewhere.
     */
    private volatile int _retransmitCount;
    /**
     * <p>Flag set when ackPackets() recorded forward progress since the
     * last RetransmitEvent.fire.  Used to decide whether to reset
     * _retransmitCount in {@link RetransmitEvent#timeReached}.
     * Written on the receive thread, consumed and reset to false by
     * {@link RetransmitEvent#checkRetransmitStall()} on the timer thread
     * under the Connection monitor.
     */
    private volatile boolean _ackProgress;
    /**
     * <p>Wall-clock time (ms) of the last permitted immediate retransmit scheduled
     * from {@link #scheduleSoftFailureRetransmit}.  Gates back-to-back soft
     * failures (e.g. NO_LEASESET while the LeaseSet fetch is in flight) so they
     * defer to the retransmit timer instead of firing a new immediate pass at
     * the I2CP round-trip rate, which exhausted the SYN give-up budget within
     * ~200ms.  Written on the router callback thread, read on itself.
     */
    private volatile long _lastSoftFailRetransmit;

    /**
     * <p>Wall-clock time (ms) of the last outbound-tunnel rotation asked for by
     * {@link #scheduleSoftFailureRetransmit}. Gates the rotation, not the
     * resend: one soft-failure storm asked the router for a fresh tunnel on
     * every permitted pass and moved the pair between two tunnels while a full
     * window was in flight. Written on the router callback thread, read on
     * itself.
     */
    private volatile long _lastSoftFailRotation;

    /**
     * <p>How many No LeaseSet statuses the router has reported for this connection.
     * Counted apart from the soft-failure retransmit pacing because it decides when
     * a connect stops being worth attempting, not when the next resend may run.
     * Written on the router callback thread, read on itself.
     */
    private final AtomicInteger _noLeaseSetStatuses = new AtomicInteger();
    /** <p>Connection event. */
    private final ConEvent _connectionEvent;
    /** <p>Retransmit event. */
    private final RetransmitEvent _retransmitEvent;
    /** <p>Paced event. */
    private final PacedPacketEvent _pacedEvent;
    /**
     * <p>Paced-send queue, lazy like {@link #_outboundPackets}: null until the
     * first paced packet, so connections that never pace allocate nothing.
     * All access happens under {@link #_pacedQueueLock}.
     */
    private LinkedList<PacketLocal> _pacedQueue;
    /** <p>Monitor for {@link #_pacedQueue}. */
    private final Object _pacedQueueLock = new Object();
    /** <p>Tlp event. */
    private final TLProbeEvent _tlpEvent;
    /** <p>Ack dup event. */
    private final AckDupEvent _ackDupEvent;
    /** <p>Acked list, reusable for ackPackets() — avoids per-call allocation.
     *  Only accessed from the receive thread, serialized by _dataLock. */
    private final List<PacketLocal> _ackedList;
    /** <p>Random wait. */
    private final int _randomWait;
    /** <p>Local port. */
    private final int _localPort;
    /** <p>Remote port. */
    private final int _remotePort;
    /** <p>Retransmission timer. */
    private final SimpleTimer2 _timer;
    /** <p>Bandwidth estimator. */
    private final BandwidthEstimator _bwEstimator;

    /**
     * <p>Recompute the per-stream window ceiling at most this often. The ceiling
     * feathers at the RTT/estimator cadence anyway, so a cached value remains
     * accurate across the several write attempts an eagerly blocked app will
     * issue.
     */
    private static final long BDP_CACHE_MS = 250;
    /**
     * <p>Headroom (%) applied to the BDP estimate for the per-stream ceiling.
     * The Westwood+ sample lags ACK cadence and the 500ms RTT floor
     * under-measures fast paths, so the raw estimate would park the window
     * just under the true pipe; loss — not the ceiling — bounds overshoot.
     * @since 0.9.71+
     */
    private static final int WINDOW_CEILING_HEADROOM_PCT = 125;
    /**
     * <p>Last {@link #getWindowCeiling} sample, ceiling and timestamp as ONE
     * value: two separate volatiles let a reader pair one writer's ceiling
     * with the other writer's newer (or its own later) timestamp, serving a
     * stale ceiling for another BDP_CACHE_MS or inverting the age check.
     * Volatile: written from the app-writer choke loop and the ACK path.
     * @since 0.9.71+
     */
    private volatile WindowCeilingSample _windowCeilingSample;

    /**
     * <p>Record every Nth choke-size stat sample. These fire per packet sent or
     * released; sampling the aggregate (scaling the value by the period)
     * preserves the display stats with a fraction of the Rate lock traffic.
     */
    private static final int TELEMETRY_SAMPLE_PERIOD = 16;
    /**
     * <p>Sample counters for the choke-size stats (one per call site).
     * Monotonic per connection: the emission test is a threshold on the counter,
     * so a counter that resets can only fire again once it has climbed back to
     * the period.
     */
    private int _chokeSizeBeginCnt;
    /** <p>Counts completed releases, driving the {@code stream.chokeSizeEnd} sample. */
    private int _chokeSizeEndCnt;

    // ---------------------------------------------------------------------
    // Adaptive throughput floor (stall / throttle detection)
    //
    // A streaming Connection is not bound to one of our outbound tunnels: the
    // egress tunnel is chosen per message in the router's
    // OutboundClientMessageOneShotJob. What a Connection can measure is the
    // goodput it is actually achieving, so the floor is self-referential rather
    // than a fixed bytes-per-second constant. The detectors below only report;
    // acting on the verdict is the router layer's decision.
    // ---------------------------------------------------------------------

    /**
     * <p>Verdict of one floor evaluation.
     *
     * @since 0.9.71+
     */
    enum StallState {
        /** <p>Healthy, or not enough history to judge. */
        NONE,
        /** <p>Bytes arriving, but far below this connection's own baseline. */
        THROTTLED,
        /** <p>No bytes at all for longer than the grace period. */
        STALLED
    }

    /**
     * <p>Consecutive sub-floor windows tolerated before the baseline is
     * re-established from the observed rate. Without this the baseline would
     * hold a stale high-water mark forever; with a plain EWMA it would instead
     * decay toward the degraded rate within a few windows and silently excuse
     * exactly the sustained slowdown the detector exists to catch. Requiring a
     * long run of sub-floor windows distinguishes a real capacity change from a
     * transient dip.
     * @since 0.9.71+
     */
    private static final int FLOOR_REBASE_WINDOWS = 10;

    /**
     * <p>Rolling goodput sample window.
     *
     * @since 0.9.71+
     */
    private static final long FLOOR_SAMPLE_MS = 10000;

    /**
     * <p>Samples required before the floor arms. A connection that starts slow
     * must never be judged against a baseline built from its own slow start,
     * which is the failure mode that would leave this detector permanently
     * inert on exactly the cold-pool case it exists to catch.
     * @since 0.9.71+
     */
    private static final int FLOOR_MIN_SAMPLES = 3;

    /**
     * <p>Fraction of the baseline below which the link counts as throttled.
     * @since 0.9.71+
     */
    private static final double FLOOR_RATIO = 0.35;

    /**
     * <p>Absolute floor in bytes/sec, capping the proportional floor so a very
     * small baseline is not held to a bar it can never clear.
     * @since 0.9.71+
     */
    private static final double FLOOR_ABSOLUTE_BPS = 8192;

    /**
     * <p>Grace with no bytes at all before reporting a hard stall. Generous
     * relative to {@link #FLOOR_SAMPLE_MS} so a single quiet window does not
     * trip it. Package-visible so the head-of-line deadline test can pin that it
     * comes after this grace period.
     * @since 0.9.71+
     */
    static final long STALL_GRACE_MS = 30000;

    /**
     * <p>Congestion window, in messages, at or below which a connection counts as
     * pinned at the floor rather than merely slow, when there is no peak to
     * compare against.
     * <p>The graduated loss cut floors the window at 4 messages so repeated RTO
     * events cannot collapse it below a usable minimum, so a window that stays
     * under this ceiling is a connection that keeps losing and never recovers -
     * the case path rotation was written for, and the one neither verdict can
     * see: bytes are still being acknowledged, just slowly, and a stream that
     * small is never below the goodput floor.
     * <p>On its own this ceiling cannot see the failure mode it is named for.
     * Measured on a live router 2026-12-21, a bulk stream held a window of 25-45
     * messages for minutes while its own peak was 937 and the Tuner allowed
     * 5,632 - a window that had lost 98 % of what it was achieving and never
     * recovered, and {@code stream.con.windowPinned} recorded nothing. The
     * relative ceiling below is what makes that visible; this one stays as the
     * fallback for a connection that has never had a bigger window to lose.
     *
     * @since 0.9.72+
     */
    static final int PINNED_WINDOW_CEILING_MSGS = 8;

    /**
     * <p>Percent of this connection's own peak window below which it counts as
     * pinned, once it has had a peak to lose.
     * <p>Half. The graduated loss cut already removes that much of a window in a
     * few strikes, so a window that has lost half of what this connection was
     * holding, and has not recovered it for {@link #PINNED_WINDOW_MS}, is a
     * connection stuck in the loss-cut tiers rather than one in slow start.
     * Relative to the connection's own peak, not to the Tuner's ceiling: at the
     * measured ceiling of 5,632 messages, 25 % is 1,408, and a stream with 1,000
     * messages in flight is not pinned at anything.
     *
     * @since 0.9.72+
     */
    static final int PINNED_WINDOW_PEAK_PCT = 50;

    /**
     * <p>How long the window must stay at or below {@link #PINNED_WINDOW_CEILING_MSGS}
     * before it is reported, in ms.
     * <p>Two minutes: at eight messages that is room for several round trips of
     * growth, so a pin that survives it is not one transient cut.
     *
     * @since 0.9.72+
     */
    static final long PINNED_WINDOW_MS = 2 * 60 * 1000;

    /**
     * <p>Weight of a new goodput sample in the baseline EWMA, scaled by 100.
     *
     * @since 0.9.71+
     */
    private static final int FLOOR_EWMA_PERCENT = 30;

    /**
     * <p>EWMA of achieved goodput in bytes/sec, 0 until the floor arms.
     * <p>
     * Volatile: written on the ACK path and read by {@link FloorCheckEvent} on the
     * timer thread. A non-volatile double is not required to be read atomically,
     * so the timer could see a half-written value and call a live connection
     * stalled, or vice versa.
     * @since 0.9.71+
     */
    private volatile double _floorBaselineBps;

    /**
     * <p>Completed goodput samples backing {@link #_floorBaselineBps}.
     * Volatile for the same cross-thread reason.
     * @since 0.9.71+
     */
    private volatile int _floorSamples;

    /**
     * <p>Whether the periodic floor check has been armed for this connection.
     * Set once, on the first acknowledged progress, so the timer is not
     * re-scheduled by every ACK batch afterwards.
     * @since 0.9.72+
     */
    private volatile boolean _floorCheckArmed;

    /**
     * <p>Bytes counted toward the sample open at {@link #_floorSampleStart}.
     * <p>Only the ACK path touches this pair: {@code ackPackets()} calls
     * {@link #noteProgress(int, int)}, and that is the only reader and writer of
     * either field, so the pair is consistent by thread confinement rather than
     * by volatility. {@link FloorCheckEvent} reads neither of them - it evaluates
     * the hard-stall rule with no sample at all - so unlike the fields above,
     * there is no cross-thread reader whose view of these two can be torn.
     * Volatile still earns its keep on a {@code long}: a non-volatile long read
     * from another thread is not required to be atomic, and a diagnostic read is
     * the likely future use.
     * @since 0.9.71+
     */
    private volatile long _floorSampleBytes;

    /**
     * <p>Clock value at which the current goodput sample opened, written and read
     * only by the ACK path, for the reason given on {@link #_floorSampleBytes}.
     * @since 0.9.71+
     */
    private volatile long _floorSampleStart;

    /**
     * <p>When the congestion window last sat above {@link #PINNED_WINDOW_CEILING_MSGS},
     * or 0 while it is above it. Volatile: written on the ACK path, read by the
     * floor-check timer and the stat page.
     *
     * @since 0.9.72+
     */
    private volatile long _windowPinnedSince;

    /**
     * <p>Largest congestion window, in messages, this connection has held at a
     * pin sample. The reference the relative pin ceiling is taken from: a window
     * is pinned when it has fallen away from what this connection was itself
     * achieving, not from a router-wide number it was never expected to reach.
     * Volatile and raised through a CAS: written on the ACK path and by the
     * floor-check timer, two threads, so a plain read-modify-write would let one
     * clobber the other's raise and under-read the peak.
     *
     * @since 0.9.72+
     */
    private volatile int _windowPeakMsgs;

    /**
     * <p>CAS accessor for {@link #_windowPeakMsgs}, so a raise from the ACK path
     * cannot clobber one from the floor-check timer, or the other way round.
     *
     * @since 0.9.72+
     */
    private static final AtomicIntegerFieldUpdater<Connection> WINDOW_PEAK_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(Connection.class, "_windowPeakMsgs");

    /**
     * <p>Whether the current pin has been reported, so a connection pinned for an
     * hour reports once instead of every sample. Cleared when the window
     * recovers, so a later pin is reported again.
     *
     * @since 0.9.72+
     */
    private volatile boolean _windowPinnedReported;

    /**
     * <p>Clock value of the most recent observed progress, for stall detection.
     * Volatile: the ACK path advances it and the timer thread reads it to decide
     * whether the connection has gone quiet.
     * @since 0.9.71+
     */
    private volatile long _lastProgressAt;

    /**
     * <p>Consecutive sample windows that fell below the floor. Reset by any
     * at-or-above-floor window. Written and read only inside
     * {@link #evaluateFloor(long, double)}, on the ACK path, so like the sample
     * pair it needs no cross-thread visibility today - unlike
     * {@link #_floorSamples} and {@link #_floorBaselineBps}, which the floor
     * timer reads while building a verdict.
     * @since 0.9.71+
     */
    private volatile int _floorBelowCount;

    /**
     * <p>Periodic floor evaluation. Armed only once a baseline exists, so a
     * connection that never transfers data does not pay for a timer, and it is
     * what makes a hard stall observable at all: the ACK path can only evaluate
     * the floor when bytes are being acknowledged, so a connection that has
     * gone entirely quiet would otherwise never be examined.
     * @since 0.9.71+
     */
    private final FloorCheckEvent _floorCheckEvent;

    /**
     * <p>Last reported verdict, so the caller can log a rising edge only. Volatile:
     * both the ACK path and {@link FloorCheckEvent} report verdicts, and each has
     * to see the other's to avoid logging the same edge twice.
     * @since 0.9.71+
     */
    private volatile StallState _lastStallState = StallState.NONE;

    /**
     * <p>CAS updater for {@link #_lastStallState} so the edge check and the
     * update are one atomic step — a plain read-compare-write let the ACK
     * path and FloorCheckEvent both see the old verdict and each emit the
     * same rising edge (double stat, double WARN, double rotation mark).
     */
    private static final AtomicReferenceFieldUpdater<Connection, StallState> _lastStallStateUpdater =
        AtomicReferenceFieldUpdater.newUpdater(Connection.class, StallState.class, "_lastStallState");


    /** <p>Lifetime bytes sent, for stats. */
    private final AtomicLong _lifetimeBytesSent = new AtomicLong();
    /** <p>Lifetime bytes received, for stats. */
    private final AtomicLong _lifetimeBytesReceived = new AtomicLong();
    /** <p>Lifetime duplicate messages sent, for stats. */
    private final AtomicLong _lifetimeDupMessageSent = new AtomicLong();
    /** <p>Lifetime duplicate messages received, for stats. */
    private final AtomicLong _lifetimeDupMessageReceived = new AtomicLong();
    /** <p>Lifetime duplicate bytes sent, for stats. */
    private final AtomicLong _lifetimeDupBytesSent = new AtomicLong();

    /**
     * <p>The {@code i2p.streaming.maxResendDelay} config property in ms, as an
     * operator set it.
     * <p>This is <em>not</em> the ceiling the streaming stack clamps a computed RTO
     * to: the Tuner writes that one every few minutes and it lives in
     * {@link ConnectionOptions#getMaxResendDelayStatic()}. Code that has to agree
     * with the RTO clamp reads the static; only the operator-facing default reads
     * this property.
     * @return the router-wide resend delay default in ms
     * @since 0.9.70+
     */
    public static int getMaxResendDelay() {
        return I2PAppContext.getGlobalContext().getProperty("i2p.streaming.maxResendDelay", 20*1000);
    }
    /**
     * <p>Default resend delay ({@code i2p.streaming.minResendDelay}) in ms.
     * @return the router-wide resend delay floor in ms
     * @since 0.9.70+
     */
    public static int getMinResendDelay() {
        return I2PAppContext.getGlobalContext().getProperty("i2p.streaming.minResendDelay", 100);
    }
    /**
     * <p>
     * Idle time after which an established connection is dropped ({@code i2p.streaming.disconnectTimeout}) in ms.
     * @return the disconnect timeout in ms
     * @since 0.9.70+
     */
    public static int getDisconnectTimeout() {
        return I2PAppContext.getGlobalContext().getProperty("i2p.streaming.disconnectTimeout", 2*60*1000);
    }
    /**
     * <p>Default <em>base</em> connect timeout in milliseconds (30 seconds), the
     * value used for an outbound connect that has none configured.  It is not
     * the effective connect window: that is this value (plus the connect delay
     * on the delayed-SYN path) scaled by {@link #getConnectTimeoutMultiplier}
     * and capped at {@link #getMaxConnectTimeout}.
     */
    public static final int DEFAULT_CONNECT_TIMEOUT = 30*1000;
    /**
     * <p>Router-wide absolute cap on the effective connect window, in
     * milliseconds.  Defaults to 75 seconds; an operator may raise or lower it
     * with {@link I2PSocketOptions#PROP_MAX_CONNECT_TIMEOUT}, and a
     * per-connection override (ConnectionOptions#setMaxConnectTimeout()) wins
     * when set.
     * @return the global cap in ms, never negative
     * @since 0.9.70+
     */
    static long getGlobalMaxConnectTimeout() {
        return I2PAppContext.getGlobalContext().getProperty(I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT, 75*1000);
    }
    /**
     * <p>Absolute cap on this connection's connect window, in milliseconds.
     * Uses the per-connection override (ConnectionOptions#getMaxConnectTimeout())
     * when set, otherwise the router-wide {@code i2p.streaming.maxConnectTimeout}.
     * @return the cap in ms, never negative
     * @since 0.9.71+
     */
    long getMaxConnectTimeout() {
        long override = _options.getMaxConnectTimeout();
        return override > 0 ? override : getGlobalMaxConnectTimeout();
    }

    /**
     * <p>Connect timeout multiplier (50-200, 100=1.0x), set by the Tuner based on
     * observed RTT. Scales each client's desired timeout so fast networks fail
     * fast and slow networks get enough time. Applied in waitForConnect().
     * @since 0.9.70+
     */
    private static volatile int connectTimeoutMultiplier = 100;

    /**
     * <p>Set the connect timeout multiplier, clamped to [30, 200] percent.
     * @param pct the multiplier percentage (100 = no scaling)
     * @since 0.9.70+
     */
    static void setConnectTimeoutMultiplier(int pct) {
        connectTimeoutMultiplier = Math.max(30, Math.min(200, pct));
    }

    /**
     * <p>Current Tuner-scaled connect timeout percentage.
     * @return the connect timeout multiplier percentage (100 = no scaling)
     * @since 0.9.70+
     */
    static int getConnectTimeoutMultiplier() {
        return connectTimeoutMultiplier;
    }

    /**
     * <p>Compute the effective connect timeout (ms) an outbound connect will wait, as used
     * by both {@link #waitForConnect(int)} and the SYN give-up budget in
     * {@link #getMaxSynSends}.
     * <p>Scales the desired base window ({@code connectDelay + connectTimeout}, or just
     * {@code connectTimeout}) by the Tuner connect-timeout multiplier, then applies the
     * {@link #CONNECT_TIMEOUT_FLOOR_MS} floor and the absolute {@code maxConnectTimeoutMs}
     * cap.  Both consumers must agree on this value: a SYN retransmit budget
     * <em>shorter</em> than this window was the cause of the spurious "Connection failed"
     * for live-but-slow peers, where the retransmit timer discarded the connection
     * error-free before waitForConnect reached its own timeout.
     * <p>The floor is applied <em>after</em> the cap, so a cap below it cannot take the
     * window under the handshake patience. The cap is usually the router-wide 75s and
     * never binds, but a failover leg sets a per-socket cap equal to its own time
     * budget, and a 10s leg then produced a 10s window: the SYN phase died at 9s with
     * the peer's server still answering for 16s. A window shorter than the patience is
     * not a shorter handshake, it is a handshake that cannot complete.
     *
     * @param desiredTimeoutMs   the base window (connectDelay + connectTimeout) in ms;
     * &lt;=0 means no connect timeout is configured
     * @param multiplier         the Tuner connect-timeout multiplier percentage (30-200)
     * @param maxConnectTimeoutMs the absolute cap ({@code i2p.streaming.maxConnectTimeout}) in ms
     * @return the effective window in ms, or 0 when no connect timeout is configured
     * @since 0.9.71+
     */
    static long computeEffectiveConnectTimeout(long desiredTimeoutMs, int multiplier, long maxConnectTimeoutMs) {
        if (desiredTimeoutMs <= 0) {return 0;}
        long totalTimeout;
        if (multiplier > 100) {
            // Scaling by >100% only grows the window; if the base is already past the
            // absolute cap the result is pinned there, which also sidesteps overflow.
            if (maxConnectTimeoutMs > 0 && desiredTimeoutMs > maxConnectTimeoutMs) {
                return Math.max(maxConnectTimeoutMs, CONNECT_TIMEOUT_FLOOR_MS);
            }
            totalTimeout = desiredTimeoutMs * multiplier / 100;
        } else {
            // Division-first form so the product can never overflow: for any
            // multiplier <= 100, (desired/100)*multiplier is bounded by desired itself.
            totalTimeout = (desiredTimeoutMs / 100) * multiplier + (desiredTimeoutMs % 100) * multiplier / 100;
        }
        if (maxConnectTimeoutMs > 0 && totalTimeout > maxConnectTimeoutMs) {totalTimeout = maxConnectTimeoutMs;}
        if (totalTimeout < CONNECT_TIMEOUT_FLOOR_MS) {totalTimeout = CONNECT_TIMEOUT_FLOOR_MS;}
        return totalTimeout;
    }

    /**
     * <p>Default window size cap used when no per-connection or global override is set.
     * This global is the guaranteed floor of the per-stream ceiling
     * ({@link #getWindowCeiling}), which the Tuner adjusts based on observed
     * RTT, bandwidth, loss, and memory pressure — every stream ramps at least
     * to this value, while its own BDP may lift the ceiling toward
     * {@link #ABSOLUTE_MAX_WINDOW} so a fast stream is not held back by
     * signals gathered from other streams.
     * <p>512 on a slow box, 1024 elsewhere: i2pd caps a stream at 512 messages and
     * the upstream Java stack at 128, while a measured live router ran 89 KB/s at a
     * 1.5s RTT - a bandwidth-delay product of 8 messages - and its streams still
     * reached a 629-message window, so 10 MB sat unacknowledged in tunnel queues
     * that drain in tens of seconds.
     */
    public static final int MAX_WINDOW_SIZE_DEFAULT = SystemVersion.isSlow() ? 512 : 1024;

    /**
     * <p>Absolute ceiling on in-flight packets regardless of BDP estimate.
     * Prevents runaway window growth from estimator noise or bugs.
     * Set to accommodate high-BDP paths (e.g. 50Mbps @ 1s RTT ~ 6250 packets @ 1KB).
     * Raised from 4096 to 8192 for high-throughput bulk transfers.
     */
    public static final int ABSOLUTE_MAX_WINDOW = 8192;

    /**
     * <p>Lowest ceiling floor the Tuner may park on every stream, in packets.
     * <p>A measured live router ran 89 KB/s at a 1.5s streaming RTT - a bandwidth-
     * delay product of 8 packets - and streams still reached a 629-packet window,
     * so 10 MB sat unacknowledged in tunnel queues that drain in tens of seconds.
     * The sends that overflowed came back as best-effort failures, and the stream
     * retransmitted them: 895 of every 1000 messages sent were duplicates. A floor
     * near the measured BDP is what lets a shrink reach a sick path at all.
     *
     * @since 0.9.72+
     */
    static final int MIN_GLOBAL_MAX_WINDOW = 64;

    /**
     * <p>Window ceiling floor shared by every stream, in messages; the per-stream
     * ceiling builds up from this before any BDP term.
     * @since 0.9.70+ mutable for adaptive tuning via Tuner
     */
    private static volatile int maxWindowSize = MAX_WINDOW_SIZE_DEFAULT;
    /**
     * <p>Ceiling floor every stream ramps at least to, whatever its own BDP says.
     * @return the Tuner-managed global window ceiling, in messages
     * @since 0.9.70+
     */
    public static int getGlobalMaxWindowSize() { return maxWindowSize; }
    /**
     * <p>Raise or lower the ceiling floor shared by every stream.
     * <p>The floor of the band is {@value #MIN_GLOBAL_MAX_WINDOW} packets, not 128:
     * a measured live router put its path at 89 KB/s with a 1.5s RTT, a bandwidth-
     * delay product of 8 packets, and the smallest ceiling the old band allowed was
     * 128 packets - 16 times the pipe. The Tuner could report a shrink all day and
     * the setter rewrote it back.
     *
     * @param val the global window ceiling in messages, clamped to
     *            [{@value #MIN_GLOBAL_MAX_WINDOW}, {@value #ABSOLUTE_MAX_WINDOW}]
     * @since 0.9.70+
     */
    public static void setGlobalMaxWindowSize(int val) {
        int old = maxWindowSize;
        maxWindowSize = Math.max(MIN_GLOBAL_MAX_WINDOW, Math.min(ABSOLUTE_MAX_WINDOW, val));
        // Independent witness for the tuner's apply. It logs the value it asked for;
        // this logs the value that actually landed, so a write the tuner believes
        // succeeded shows up as a tuner line with no line here.
        if (old != maxWindowSize) {
            // A static setter cannot use the instance log, and resolving one eagerly
            // would pull the log manager in at class-load time; this is the change
            // path only, so laziness costs nothing.
            I2PAppContext.getGlobalContext().logManager().getLog(Connection.class).info(
                "Global max window changing from " + old + " to " + maxWindowSize +
                " messages (ceiling floor for every stream)");
        }
    }

    /** <p>Number of remaining unchoke assertions to send. */
    private static final int UNCHOKES_TO_SEND = 8;
    /** <p>Multiplier for the Westwood BDP estimate used to calculate the new slow start threshold. */
    private static final int SSTHR_BW_FACTOR = 2;
    /** <p>Minimum slow start threshold after fast retransmit. */
    private static final int MIN_SSTHR_FAST_RETX = 16;
    /**
     * <p>Minimum RTT (ms) used when deriving the bandwidth slow-start threshold anchor.
     * A raw sub-second min-RTT would shrink the anchor toward the degenerate 16-packet
     * floor after the first loss event, locking a healthy pipe at ~10KB/s.
     */
    static final int SS_THRESH_BW_ANCHOR_MIN_RTT = 1000;

    /**
     * <p>The longest min-RTT believed to be a measurement. Anything at or above it is
     * treated as the never-measured sentinel rather than a reading: a real minimum
     * round trip inside the network is seconds at the very most, and the sentinel is
     * 24 days. Without the distinction the bandwidth anchor is computed against the
     * sentinel and the result is not a bandwidth estimate at all.
     *
     * @since 0.9.71+
     */
    static final int MAX_PLAUSIBLE_MIN_RTT_MS = 60_000;

    /**
     * <p>Give up resending an unacked SYN after this many sends.
     * SYN retransmission uses a fixed RTO interval (no backoff — there is no
     * congestion to manage before the connection is established), so the total
     * SYN budget equals maxSynResends * interval.  The interval is the
     * evidence-gated RTT-aware value from {@link #computeSynRetransmitInterval(int, int)}
     * — the initial RTO (default 9s) before any RTT measurement, or an interval
     * derived from the measured path RTT once evidence exists.  With the default 9s
     * interval and 12 sends the fallback budget is 108s, safely past the 75s
     * connect-window cap on a no-evidence dead path.
     * <p>This is the <em>per-connection floor</em> for the connect path:
     * {@link #getMaxSynSends} raises the effective give-up count as needed so the
     * retransmit budget never expires before the connect window
     * ({@link #computeEffectiveConnectTimeout(long, int, long)}) does.  Otherwise the
     * retransmit timer can tear the connection down error-free while
     * {@link #waitForConnect(int)} is still waiting, leaving the caller with a generic
     * "Connection failed" instead of an accurate message.
     * @since 0.9.70+ mutable for adaptive tuning
     */
    private static volatile int maxSynResends = 12;

    /**
     * <p>Minimum connect window (ms) after Tuner-multiplier scaling, so a fast network
     * never cuts a handshake below a full SYN retransmit cycle.
     * <p>16s, the {@link #SYN_HANDSHAKE_PATIENCE_MS} both ends of a handshake commit
     * to. The SYN-phase wall-clock budget is capped at the connect window, so a
     * window below the patience floor makes that floor unreachable: measured on a
     * live router, 22 of 43 outbound give-ups closed at
     * {@code SYN sends: 11-13 * Age: 9s} while our own hosted side kept answering
     * retransmitted SYNs for the full 16s in 448 cases. Both ends of those handshakes
     * were still willing and the attempt died anyway.
     *
     * @since 0.9.71+
     */
    static final long CONNECT_TIMEOUT_FLOOR_MS = 16*1000;

    /** <p>Accurate error set when an outbound SYN is never acknowledged within its retransmit budget.
     *  @since 0.9.71+ */
    static final String ERR_SYN_NOT_ACKNOWLEDGED = "Connection timed out: SYN not acknowledged";

    /**
     * <p>Accurate error set when the router reported, repeatedly, that it has no
     * LeaseSet for the destination: nothing was ever put on the wire for the peer
     * to acknowledge, so reporting a SYN timeout blames the peer for this router's
     * missing routing information.
     *
     * @since 0.9.72+
     */
    static final String ERR_NO_LEASESET = "Connection failed: No LeaseSet for destination";

    /**
     * <p>How many No LeaseSet reports a connection that has never been acknowledged
     * tolerates before the connect is abandoned. Enough for the router to run a
     * LeaseSet search and hold the send through it, and no more: 56% of the failed
     * connects in one 62-minute window were this status repeating, at 9.4 SYNs and
     * 16-61s per connect, none of which reached the peer.
     *
     * @since 0.9.72+
     */
    static final int NO_LEASESET_STATUS_LIMIT = 3;

    /**
     * <p>Abandon rows for one destination allowed through before suppressing.
     * <p>Above how many retries one destination manages inside the window below, so the
     * window is what paces the row, and a destination failing ten times at once is
     * reported without waiting for it.
     */
    static final int NO_LEASESET_ROW_BURST = 10;

    /** <p>How long one destination's abandon rows stay hidden, in ms. */
    static final long NO_LEASESET_ROW_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * <p>Collapses the abandon rows of one destination into a tally.
     * <p>The default shape cannot do it here: an application retries a destination with no
     * LeaseSet on its own schedule, and a repeat that lands after the default 60-second
     * window is due the moment it arrives. Measured on a live router on 2026-12-30, 663
     * abandon rows in 240 minutes carried no tally at all, 188 of them for one destination
     * at one every 77 seconds - the same sentence, on average, 45 times an hour. Ten
     * minutes keeps the first attempt of a fresh failure visible and spends one row per
     * destination per window on the rest, with the count of what it stands for beside it:
     * those 188 rows come out as 24.
     *
     * @since 0.9.72+
     */
    static final LogSuppressor NO_LEASESET_ROW_SUPPRESSOR =
            new LogSuppressor(NO_LEASESET_ROW_BURST, NO_LEASESET_ROW_WINDOW_MS);

    /** <p>Accurate error set when an established data packet exceeds its retransmit limit.
     *  @since 0.9.71+ */
    static final String ERR_RETRANSMIT_LIMIT = "Connection failed: Retransmission limit reached";

    /**
     * <p>Accurate error set when the peer answered nothing at all for the whole
     * inactivity window. This is not {@link #ERR_RETRANSMIT_LIMIT}: the
     * retransmit budget was never spent, the peer simply stopped answering, and
     * the application reads the difference through
     * {@link #getConnectionError()} - a client that sees "retransmission limit"
     * retries the path, one that sees an unresponsive peer retries the
     * destination.
     *
     * @since 0.9.72+
     */
    static final String ERR_PEER_SILENT = "Connection failed: Peer silent for the full inactivity window";

    /** <p>Accurate error set when the remote closes an outbound connection before it was established.
     *  @since 0.9.71+ */
    static final String ERR_CONNECTION_REFUSED = "Connection failed: Closed by remote before establishment";

    /** <p>Accurate error reported by {@link #waitForConnect(int)} on its own timeout.
     *  @since 0.9.71+ */
    static final String ERR_CONNECTION_TIMED_OUT = "Connection timed out";

    /**
     * <p>Accurate error set when the thread waiting for a connect is interrupted.
     * The value used to be the exception's class name, {@code InterruptedException}, and
     * it travels out as the message of the {@code IOException} the client is handed - so
     * a fetch that gave up this way read {@code Fetch failed -> InterruptedException}, a
     * name the reader has to look up to learn that nothing reached the peer and the wait
     * was cut short from inside this router.
     *
     * @since 0.9.72+
     */
    static final String ERR_CONNECT_INTERRUPTED = "Connection failed: Interrupted while waiting";

    /**
     * <p>Cause named by {@code ConnectionHandler} when a handshake we accepted stopped
     * answering our SYN-ACK. A constant rather than a literal at the call site: the
     * close paths compare on it to decide whether the path or the application ended the
     * stream, and a drifted literal silently reclassifies every one of those closes.
     *
     * @since 0.9.72+
     */
    static final String CAUSE_SYN_ACK_UNANSWERED = "SYN-ACK unanswered";

    /**
     * <p>Cause named by {@code PacketQueue} when the router reported that a send for
     * this stream failed. The fabric, not the peer and not the application, is the
     * actor here.
     *
     * @since 0.9.72+
     */
    static final String CAUSE_SEND_FAILED = "Packet send failed";

    /**
     * <p>Cause named by {@code ConnectionPacketHandler} when a packet arrived for a
     * stream this side had already closed. The transfer was over before the packet
     * came; it is not evidence of a truncated one.
     *
     * @since 0.9.72+
     */
    static final String CAUSE_DATA_AFTER_LOCAL_CLOSE = "Data received after local close";

    /**
     * <p>Cause named by the activity timer when a stream went quiet in both directions
     * for the whole inactivity window and the timer closed it. The application is told
     * through the two stream error paths; the disconnect row is written from what is
     * recorded on the connection, and until now nothing was, so every one of those
     * closes read "No cause recorded on the connection" - 262 of them in 11 minutes on a
     * live router on 2026-12-30, the largest single family of hard disconnects the router
     * wrote, with no reason on any of them. It is deliberately not one of the causes
     * {@link #isPathFailureCause(String, String)} accepts: the timer fires on our own
     * silence as much as the peer's, and a quiet application is not a broken path.
     *
     * @since 0.9.72+
     */
    static final String CAUSE_INACTIVITY_TIMEOUT = "No traffic for the full inactivity window";

    /**
     * <p>Minimum SYN retransmit interval (ms) ever used once positive RTT evidence for
     * the path exists.  Keeps a fresh SYN from re-firing faster than the fabric can
     * plausibly round-trip even on a very fast tunnel, avoiding a retransmit storm on
     * a peer that is merely slow to complete the handshake.
     */
    static final int SYN_RTO_MIN = 750;

    /**
     * <p>How often one connection may ask the router for a fresh outbound tunnel
     * after a soft failure.
     * <p>The router holds a source-destination pair on the tunnel it has just
     * moved to for 5s before it will switch again
     * ({@code OutboundClientMessageOneShotJob.MIN_TUNNEL_USAGE}), so asking more
     * often than that does not rotate any faster - it makes the pair flip back
     * and forth, and every flip splits the window of in-flight packets across
     * two paths with different latency and loss. Measured on a live 350 MB
     * download: 93 soft failures in 19 minutes for one stream, 23 rotations of
     * that pair's outbound tunnel, and a window of 126-270 packets in flight.
     * Twice the router's hold is the spacing that lets one rotation be judged
     * before the next is asked for.
     */
    static final long SOFT_ROTATION_SPACING_MS = 10 * 1000L;

    /**
     * <p>Headroom factor applied to a measured path RTT to derive the SYN retransmit
     * interval.  A single RTT sample is a lower bound on the true round-trip under a
     * congested tunnel, so scale it up (as a percentage, e.g. 150 = 1.5x) to give the
     * SYN and its ACK room to complete without a spurious retransmit.
     */
    private static final int SYN_RTO_HEADROOM_PCT = 150;

    /**
     * <p>Ceiling on the SYN retransmit spacing (ms) for a handshake with no RTT
     * evidence, however long its caller's window is.
     * <p>The spacing on an unmeasured path is sized from the connect window so the
     * configured probes fit inside it, and the SYN-phase wall-clock budget is
     * {@link #SYN_PHASE_BUDGET_MIN_PROBES} probes at that spacing - so the window
     * sets the spacing and the spacing sets how long the handshake waits. A 48s
     * window therefore spaced its probes 4s apart and waited 32s for them, on a
     * fabric whose own smoothed round trip was measured at 1,222ms and whose
     * healthy handshakes to the same destination opened in 0.8-4.4s. Measured on a
     * live router on 2026-12-04: {@code stream.synUnackedSends} averaged 7.997 -
     * every give-up at the probe count, never the window - while
     * {@code stream.connectFailed} averaged 54,475ms against 3,863ms for the
     * connects that opened, and 43 of 91 outbound connects in ten minutes ended
     * unanswered.
     * <p>Spacing is a property of the path, not of the caller's patience, so cap it
     * at 2s - 1.6x that measured round trip, the same headroom
     * {@link #computeSynRetransmitInterval(int, int)} applies once an RTT sample
     * exists. The probe count is unchanged at eight; they now all reach the fabric
     * inside 16s instead of 32, and the phase ends in half the time so the caller's
     * retry loop gets its fresh outbound tunnel sooner -
     * {@code stream.synRotationOpened} records a rotated handshake opening
     * 3,000ms later.
     *
     * @since 0.9.72+
     */
    static final int SYN_RTO_NO_EVIDENCE_MAX = 2000;

    /**
     * <p>Whether this connection has unacknowledged data it could be stuck behind.
     * <p>Read without {@link #_outboundPacketsLock}: the verdict is evaluated from a
     * timer as well as from the ACK path, and taking the send lock from the timer
     * invites the established ordering problem with the bandwidth estimator. The
     * cheap proxy answers the question the verdict cares about - has anything ever
     * got through, so that silence afterwards is meaningful - without locking.
     *
     * @return true once forward progress has been made on this connection
     */
    private boolean hasOutstandingData() {
        return _highestAckedThrough.get() >= 0;
    }

    /**
     * <p>Decide whether the retransmit timer has gone long enough without forward ACK
     * progress to call it a stall.
     * <p>Time, not a count of firings. RTO doubles on every firing for an established
     * connection, so "two firings" is about three seconds early in a connection's life
     * and over a minute late in one that has been running - the same number meaning two
     * very different things, and always far too eager at the start. A duration has one
     * meaning.
     * <p>Requires an established session. Before the handshake completes there is no
     * forward ACK progress to be missing, so a connection still setting up cannot be
     * stalled; counting its ordinary SYN retransmissions produced a large volume of
     * warnings about connections that were never broken.
     *
     * @param established true once any packet has been acknowledged
     * @param now current clock value in ms
     * @param stallSinceMs clock value at which the current no-progress run began, or 0
     * @param thresholdMs how long without progress counts as a stall
     * @return true only for an established connection idle past the threshold
     * @since 0.9.71+
     */
    static boolean isRetransmitStalledNow(boolean established, long now, long stallSinceMs,
    long thresholdMs) {
        if (!established || stallSinceMs <= 0) {
            return false;
        }
        return now - stallSinceMs >= thresholdMs;
    }

    /**
     * <p>Whether this firing should produce a stall warning, given the latch state.
     * <p>The stall condition holds for as long as the path is stuck and the timer
     * keeps firing, so an unconditional warning emits once per RTO tick. That produced
     * over 90,000 identical lines in under an hour here, which is worse than no report
     * at all: it buries the lines that carry signal and trains the reader to skip the
     * class. One line per episode, and an INFO when it ends.
     *
     * @param stallDetached true when this firing meets the stall condition
     * @param alreadyLogged true when this episode has already been reported
     * @return true only on the rising edge of a stall
     * @since 0.9.71+
     */
    static boolean shouldLogStallEdge(boolean stallDetached, boolean alreadyLogged) {
        return stallDetached && !alreadyLogged;
    }

    /**
     * <p>Closes an open retransmit-stall episode: records what it cost, gives the next
     * episode the whole rotation allowance, and reports the recovery at INFO.
     * <p>Called by whichever edge ends the episode first, and only by the thread that won
     * the compare-and-set on the episode flag, so one episode produces one sample however
     * it ended. The ACK path is the edge that actually sees a recovery: a stream that
     * recovers and finishes its transfer drains the window, an empty window does not
     * re-arm the retransmit timer, and the pass that would have recorded the recovery
     * never runs - the close exit then counts a completed transfer as an unresolved
     * episode.
     *
     * @since 0.9.72+
     */
    private void endStallEpisode() {
        _context.statManager().addRateData(STAT_STALL_ROTATION_OUTCOME, _stallRotations);
        _stallRotations = 0;
        _stallRotationAtPass = 0;
        _stallRotationAtMs = 0;
        _stallExhaustedReported = false;
        _holEscalations = 0;
        _holTrialFromMs = 0;
        if (_log.shouldInfo()) {
            _log.info(shortLabel() + " -> Forward ACK progress resumed");
        }
    }

    /**
     * <p>Pure decision: does this stalled stream get another outbound tunnel?
     * <p>The stall condition holds on every firing once the threshold is crossed,
     * but the rotation used to be armed only on the rising edge because it shared
     * its gate with the once-per-episode warning - so a log-volume rule decided how
     * many times a stalled stream could change path, and the answer was once. One
     * live download retransmitted a single head-of-line packet 60 times over 76s
     * and changed path once, while a handshake in this same file changes path up
     * to three times; measured over 100 minutes, 74 stall episodes produced 23
     * tunnel moves.
     * <p>The two gates do different jobs and both are needed. The firing count is
     * the evidence: it says the path has not produced forward ACK progress for a
     * span measured in its own round trips. The clock is the rate: a firing count
     * is not a duration, and once the RTO comes from the connection's own RTT
     * sample a fast path fires four times in a fraction of a second and burns the
     * whole allowance on six tunnels that have not had a chance to answer. The
     * floor never delays the first ask of an episode, which the firing count has
     * already earned after {@link #RETRANSMIT_STALL_MS} without progress.
     *
     * @param passesWithoutAck retransmit firings in the current run without forward
     *                         ACK progress
     * @param passesAtLastRotation firing count at which this episode last asked for
     *                             a tunnel, 0 when it has not asked yet
     * @param rotationsDone rotations this episode has already asked for
     * @param spacingPasses firings between two rotations, {@link #STALL_ROTATION_PASSES}
     * @param maxRotations rotations one episode may ask for, {@link #STALL_ROTATION_MAX}
     * @param nowMs clock value at this firing, in ms
     * @param lastRotationAtMs clock value this episode last rotated at, 0 when it
     *                         has not asked yet
     * @param minSpacingMs minimum ms between two rotations of one episode,
     *                     {@link #STALL_ROTATION_MIN_SPACING_MS}
     * @return true to arm a fresh outbound tunnel for this firing
     * @since 0.9.72+
     */
    static boolean stallRotationDue(int passesWithoutAck, int passesAtLastRotation,
                                    int rotationsDone, int spacingPasses, int maxRotations,
                                    long nowMs, long lastRotationAtMs, long minSpacingMs) {
        if (rotationsDone >= maxRotations) {return false;}
        if (passesWithoutAck - passesAtLastRotation < spacingPasses) {return false;}
        return lastRotationAtMs <= 0 || nowMs - lastRotationAtMs >= minSpacingMs;
    }

    /**
     * <p>Pure decision: has this stall episode used up its rotation allowance without
     * progress, so the fact is worth recording exactly once?
     * <p>{@link #stallRotationDue(int, int, int, int, int, long, long, long)} answers
     * the same threshold with false and stays silent, so the allowance running out is
     * invisible: a router can report 6,389 rotations a minute and never say how many
     * episodes asked six times and stayed stuck. That is the number that decides
     * whether rotating is the answer at all, or whether the allowance is simply being
     * spent.
     * <p>Once per episode, because the firing loop keeps running after the last
     * rotation - every later firing would otherwise add an event.
     *
     * @param rotationsDone rotations this episode has already asked for
     * @param maxRotations rotations one episode may ask for,
     *                     {@link #STALL_ROTATION_MAX}
     * @param alreadyReported this episode has already reported spending its allowance
     * @return true to record the exhaustion for this episode now
     * @since 0.9.72+
     */
    static boolean stallExhaustedNow(int rotationsDone, int maxRotations,
                                     boolean alreadyReported) {
        return !alreadyReported && rotationsDone >= maxRotations;
    }

    /**
     * <p>Delay before the next retransmit-timer fire.
     * <p>An overdue head-of-line packet is worth exactly one immediate attempt.
     * Before this, every subsequent ACK re-armed the timer with {@code schedule(0)},
     * so on a stalled connection each arriving ACK enqueued another immediate run.
     * With a large population of stalled connections that is enough to keep a
     * two-thread timer permanently saturated - and because the coalesce task shares
     * that pool, every graph in the router stops recording at once. After the first
     * immediate attempt the timer falls back to a full RTO, which still bounds
     * recovery time without letting the queue grow per ACK.
     * <p>Pure decision, extracted so the once-only rule can be pinned by tests.
     *
     * @param now current clock value in ms
     * @param oldestLastSend send time of the oldest unacked packet, or 0 if none
     * @param rto the connection's current RTO in ms
     * @param immediateAlreadyFired true if an immediate fire already happened for
     *                              this overdue episode
     * @return delay in ms; 0 requests an immediate fire
     */
    static int nextRetransmitDelay(long now, long oldestLastSend, long rto,
                                   boolean immediateAlreadyFired) {
        long deadline = (oldestLastSend > 0) ? Math.max(now, oldestLastSend + rto) : now + rto;
        long delay = Math.max(0, deadline - now);
        if (delay > 0)
            return (int) Math.min(Integer.MAX_VALUE, delay);
        // Overdue. The first attempt fires at once; after that fall back to a full
        // RTO so a flood of ACKs cannot each enqueue an immediate run. The floor of
        // 1ms matters: returning 0 would mean "immediate", which is the very busy
        // loop this replaces, so a degenerate zero RTO must still not spin.
        if (immediateAlreadyFired)
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, rto));
        return 0;
    }

    /**
     * <p>Compute the inter-SYN retransmit interval for an outbound connection, evidence-gated
     * and RTT-aware.
     * <p>SYN retransmission uses a fixed interval (no backoff — there is no congestion to
     * manage before the connection is established), so the total SYN budget is {@code
     * maxSynResends * interval}.  The historical behavior is a fixed {@code initialRtoMs}
     * (default 9000) for every connection, which overshoots the 30s connect timeout on a
     * dead path (12 * 9s = 108s) and under-utilizes the window on a healthy path whose
     * round-trip is far below the default.
     * <p><b>Gate.</b> The measured RTT {@code measuredRttMs} is <em>positive</em> only when
     * there is genuine path evidence for this peer (a valid analytic ACK, or a dampened RTT
     * seeded from the TCB cache for a recently-contacted destination — see
     * {@link TCBShare}).  When it is {@code <= 0} there is no evidence (fresh or
     * blackholed peer — {@code Received: 0} throughout, so {@code getRTT()} never advances
     * past its initial default), and this returns the configured {@code initialRtoMs}
     * unchanged.  A path with no measurement is treated conservatively here, but the
     * caller still shortens it to spend its own connect window on attempts —
     * {@link #getSynRetransmitInterval()} applies {@link #fitSynBudgetToWindow(int, long, int)},
     * capped at {@link #SYN_RTO_NO_EVIDENCE_MAX} — because the window is the one
     * deadline the caller actually set.
     * <p><b>RTT-aware interval.</b> With evidence, the interval becomes
     * {@code headroomPct% * measuredRttMs}, floored at {@link #SYN_RTO_MIN} (no storm on a fast fabric) and
     * capped at the configured {@code initialRtoMs} (never worse than the current default,
     * so a genuinely slow-but-alive path keeps its handshake room).  A measured RTT below
     * the 9000ms default therefore packs more SYN attempts into the connect window
     * (better odds of catching a momentarily-congested tunnel) and, if the path is dead,
     * lets SYN resends exhaust near the 30s connect timeout instead of running the full
     * configured budget — so the proxy can emit the "Website Unreachable" page sooner.
     *
     * @param measuredRttMs a recent round-trip time for this peer in ms, or &lt;=0 when no
     * RTT evidence is available (never measured, no cache entry)
     * @param initialRtoMs  the configured initial RTO ({@code i2p.streaming.initialRTO}) in ms
     * @return the fixed inter-SYN retransmit interval (ms) to use
     * @since 0.9.70+ evidence-gated and RTT-aware SYN pacing
     */
    static int computeSynRetransmitInterval(int measuredRttMs, int initialRtoMs) {
        if (initialRtoMs <= 0) {return initialRtoMs;}
        if (measuredRttMs <= 0) {return initialRtoMs;}
        long interval = (long) measuredRttMs * SYN_RTO_HEADROOM_PCT / 100;
        if (interval < SYN_RTO_MIN) {interval = SYN_RTO_MIN;}
        if (interval > initialRtoMs) {interval = initialRtoMs;}
        return (int) interval;
    }

    /**
     * <p>Compute the effective number of SYN sends before this connection gives up, used by
     * {@link #getMaxSynSends} on each give-up decision.
     * <p>The total SYN budget is {@code sends * synIntervalMs} (fixed interval, no backoff).
     * With RTT evidence the interval can collapse toward {@link #SYN_RTO_MIN} (750ms), so a
     * fixed {@code configuredMax} budget can end well before {@link #waitForConnect(int)}'s
     * window does — {@code 12 * 750ms = 9s} against the {@link #CONNECT_TIMEOUT_FLOOR_MS}
     * 16s floor — leaving waitForConnect to mislabel the handshake as "Connection failed".
     * This returns at least enough sends
     * that {@code sends * synIntervalMs &gt;= connectWindowMs}, so the connect-timeout gate
     * (which reports an accurate error) fires first on genuinely-dead paths, while a
     * live-but-slow peer keeps receiving SYN retransmits for the full window.
     *
     * @param configuredMax   the configured static give-up count ({@link #maxSynResends})
     * @param synIntervalMs   the fixed inter-SYN retransmit interval (ms) in use
     * @param connectWindowMs the effective connect window from
     * {@link #computeEffectiveConnectTimeout(long, int, long)};
     * 0 means no connect timeout is configured
     * @return the number of sends before giving up, never less than {@code configuredMax}
     * @since 0.9.71+
     */
    static int computeSynResendBudget(int configuredMax, int synIntervalMs, long connectWindowMs) {
        if (configuredMax <= 0 || synIntervalMs <= 0 || connectWindowMs <= 0) {return configuredMax;}
        long needed = (connectWindowMs + synIntervalMs - 1) / synIntervalMs;
        if (needed <= configuredMax) {return configuredMax;}
        return (int) Math.min(needed, Integer.MAX_VALUE);
    }

    /**
     * <p>How long one handshake attempt is worth keeping alive at both ends of it:
     * as a client, how long we keep retransmitting a SYN before giving up on the
     * attempt; as a server, how long we keep answering a peer's retransmitted
     * SYN before closing the half-open connection.
     * <p>16s, the horizon our own server was already keeping. Measured on a live
     * router on 2026-12-06: 327 hosted handshakes closed with
     * {@code SYN-ACK sends: 8 * Age: 16s} against 28 outbound ones that gave up
     * at {@code SYN sends: 10 * Age: 8s}. The two ends of one failed handshake
     * were both still willing - the peer was answering our ninth and tenth SYN
     * after our client had torn the connection down - and neither side would
     * yield, so the attempt died with an answer in flight.
     * <p>One constant for both halves is the point. Two independently chosen ones
     * drifted to a factor of two apart, and a handshake cannot complete while one
     * end has stopped and the other has not.
     *
     * @since 0.9.72+
     */
    static final long SYN_HANDSHAKE_PATIENCE_MS = 16_000;

    /**
     * <p>Floor for the SYN-phase wall-clock budget (ms), used when the path's own
     * evidence would allow a shorter one.
     * <p>16s, the {@link #SYN_HANDSHAKE_PATIENCE_MS} both ends commit to, and
     * still capped by the caller's connect window. It was 8s, half the horizon a
     * server keeps, which is the mismatch above.
     * <p>Before that it was 4s, measured after deploying: the give-ups landed on
     * connections that had sent one or two SYNs and simply had not been answered
     * yet (2,014 at two sends, 473 at one, every one with no ACK), against 1,046
     * successful opens. It is also well above the slowest healthy handshake
     * measured on a warm router (1,704ms).
     * <p>This is a floor, not the budget. The budget is
     * {@link #SYN_PHASE_BUDGET_MIN_PROBES} probes at the live interval, so on a
     * path whose interval the Tuner has walked out to 12-18s the floor is far
     * below one probe gap and the probe count governs; the floor only binds on a
     * fast path, where the probes are cheap.
     *
     * @since 0.9.72+
     */
    static final long SYN_PHASE_BUDGET_MIN_MS = SYN_HANDSHAKE_PATIENCE_MS;

    /**
     * <p>SYN sends the wall-clock budget must cover, so the phase never ends before
     * the last probe it sent could have been answered.
     * <p>Eight, not four. Measured on a live router on 2026-11-24, the outbound
     * give-ups were concentrated at exactly four sends — 16 of them, at ages of
     * 24s and 26s — which is this constant deciding, not the clock: on a path with
     * no RTT sample the retransmit interval was then the configured initial RTO, so
     * four probes was about one window and the probe count bound first. Meanwhile
     * the peer on the traced handshake was still answering: it re-sent the SYN-ACK
     * in reply to the sixth SYN, roughly a second after our client stopped sending.
     * The server side gives up on its SYN-ACK after four sends too, so a client
     * that also stops at four guarantees both sides stop on the same probe with
     * the two packets in flight past each other.
     * <p>Eight probes is the smallest count that outlasts the peer's own patience
     * on both sides. On a fast path it stays below the {@link #SYN_PHASE_BUDGET_MIN_MS}
     * floor and changes nothing; on a slow one the connect window caps it, so the
     * worst it can do is let the handshake use the window its caller asked for.
     *
     * @since 0.9.72+
     */
    static final int SYN_PHASE_BUDGET_MIN_PROBES = 8;

    /**
     * <p>Wall-clock budget (ms) for the unacknowledged-SYN phase of a handshake.
     * <p>{@link #computeSynResendBudget} deliberately scales the send count so the
     * retransmits cover the whole connect window, which is right for a peer that is
     * slow but alive. It is wrong for a path that is dropping the SYN-ACK: measured
     * on a remote eepsite, five of six handshakes to one peer completed in
     * 647-1704 ms while the sixth retransmitted a SYN every ~916 ms for 10,446 ms
     * before the reply landed. The send-count budget alone let that handshake run
     * to the caller's full 39,650 ms window, so an interactive client — the HTTP
     * proxy — sat on a dead path for ten seconds while a fresh connection to the
     * same peer was consistently opening in under a second.
     * <p>This bounds the phase by elapsed time so the caller's retry loop — which
     * opens a fresh connection, and so a fresh outbound tunnel — gets to run.
     * Sized from the measured path: {@link #SYN_PHASE_BUDGET_MIN_PROBES} probes at
     * the live interval when there is no RTT sample, ten RTTs once there is but
     * never fewer than those probes, floored at {@link #SYN_PHASE_BUDGET_MIN_MS}
     * so a fast path is not cut off before one healthy handshake would have
     * finished, and capped at the connect window so this never fires before the
     * window it lives inside. The probe floor matters because the Tuner walks the
     * interval out on a slow path: a budget of ten RTTs at a 12s interval would
     * otherwise end the phase after two probes, and a peer that answers on the
     * third would never get the chance. It is also what binds on a path with no
     * RTT sample at all, where the interval is the configured initial RTO: the
     * give-ups measured on 2026-11-24 sat at exactly that probe count, at ages of
     * 24s and 26s, with the peer still answering the sixth SYN a second later.
     *
     * @param connectWindowMs the effective connect window from
     *                        {@link #computeEffectiveConnectTimeout(long, int, long)}; 0
     *                        means no connect timeout is configured, and 0 is
     *                        returned to mean "no extra bound"
     * @param measuredRttMs the peer's RTT evidence (ms), or &lt;= 0 when there is
     *                      none. Pass {@link ConnectionOptions#getRTT()} only when
     *                      {@link ConnectionOptions#receivedAck()} says an ACK has
     *                      been seen for this path: otherwise that field is the
     *                      {@link ConnectionOptions#DEFAULT_INITIAL_RTT} seed, a
     *                      placeholder, and a placeholder multiplied by
     *                      {@link #SYN_PHASE_BUDGET_RTT_PCT} is a deadline the peer
     *                      was never given a chance to meet
     * @param synIntervalMs the live inter-SYN retransmit interval (ms) from
     *                      {@link #computeSynRetransmitInterval(int, int)}
     * @return the budget in ms, or 0 for no bound
     * @since 0.9.72+
     */
    static long computeSynPhaseBudgetMs(long connectWindowMs, int measuredRttMs, int synIntervalMs) {
        if (connectWindowMs <= 0) {return 0;}
        long probes = (long) SYN_PHASE_BUDGET_MIN_PROBES * Math.max(0, synIntervalMs);
        long budget = measuredRttMs > 0
                      ? Math.max((long) measuredRttMs * SYN_PHASE_BUDGET_RTT_PCT / 100, probes)
                      : probes;
        if (budget < SYN_PHASE_BUDGET_MIN_MS) {budget = SYN_PHASE_BUDGET_MIN_MS;}
        return Math.min(budget, connectWindowMs);
    }

    /**
     * <p>Minimum SYNs that must have reached the tunnel fabric before the wall-clock
     * budget may end the handshake.
     * <p>The send-count bound discounts router-side soft failures
     * ({@link #synGiveUpBudgetExceeded(int, int, int)}): a SYN the router never
     * put on the fabric is not evidence about the peer. The wall clock has no
     * such discount of its own, so without this a connect whose every SYN was a
     * soft failure (no outbound tunnel, expired message) still dies on a clock
     * that started when the packet was built, not when it was transmitted.
     *
     * @since 0.9.72+
     */
    static final int SYN_PHASE_MIN_FABRIC_SENDS = 1;

    /**
     * <p>RTT multiplier for {@link #computeSynPhaseBudgetMs}, in percent, so 1000 is
     * ten round trips. A healthy handshake needs one round trip; ten covers the
     * retransmit ladder of a path that is losing single packets without letting a
     * path that is losing everything run for the whole connect window.
     *
     * @since 0.9.72+
     */
    static final int SYN_PHASE_BUDGET_RTT_PCT = 1000;

    /**
     * <p>Pure decision: has the unacknowledged-SYN phase spent its wall-clock budget?
     *
     * @param elapsedMs the SYN phase's age so far (ms), from
     *                  {@link #synPhaseAgeMs(long, long)}
     * @param budgetMs  the budget from {@link #computeSynPhaseBudgetMs(long, int, int)};
     *                  &lt;= 0 means no bound, so this never fires
     * @return true if the SYN phase has run out of time and the connection should
     *         be torn down so the caller can retry on a fresh one
     * @since 0.9.72+
     */
    static boolean synPhaseBudgetExceeded(long elapsedMs, long budgetMs) {
        return budgetMs > 0 && elapsedMs >= budgetMs;
    }

    /**
     * <p>Pure decision: has the unacknowledged-SYN phase spent its wall-clock budget,
     * and did the peer actually get a SYN to answer?
     * <p>The two bounds in the give-up branch discount router-side soft failures
     * differently, and this overload makes them agree: a phase in which every send
     * was a soft failure never reached the fabric, so its elapsed time says nothing
     * about the peer and the wall clock must not end it.
     *
     * @param elapsedMs the SYN phase's age so far (ms), from
     *                  {@link #synPhaseAgeMs(long, long)}
     * @param budgetMs  the budget from {@link #computeSynPhaseBudgetMs(long, int, int)};
     *                  &lt;= 0 means no bound, so this never fires
     * @param totalSends the SYN's completed sends
     *                   ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSends()})
     * @param softResends the send attempts that were router soft failures
     *                    ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSoftResends()})
     * @return true if the SYN phase has run out of time <em>and</em> the peer has
     *         been given at least one on-fabric SYN
     * @since 0.9.72+
     */
    static boolean synPhaseBudgetExceeded(long elapsedMs, long budgetMs, int totalSends, int softResends) {
        return synPhaseBudgetExceeded(elapsedMs, budgetMs) &&
               Math.max(0, totalSends - softResends) >= SYN_PHASE_MIN_FABRIC_SENDS;
    }

    /**
     * <p>Pure decision: does this packet leave so little of our send window that it
     * should ask the peer for an ack right away?
     * <p>The peer cannot see our window size, so we ask for him: below a fixed floor
     * of three unused slots, and below a fifth of the window, rounded up. A fifth,
     * not a third: an ack request that fires while a third of the window is still
     * free buys an ack we did not need yet, and every one of them makes the peer
     * send a packet that carries no data.
     *
     * @param remaining unused slots in the send window, in packets, negative when
     *                  the window shrank under us
     * @param windowSize our current send window, in packets
     * @return true if this packet should request an ack with no delay
     * @since 0.9.72+
     */
    static boolean requestsImmediateAck(int remaining, int windowSize) {
        return remaining < 3 || remaining < (windowSize + 4) / 5;
    }

    /**
     * <p>Age of the SYN phase (ms), measured from when the SYN packet was created.
     * <p>Not the connection's lifetime. A connect is constructed before it has a
     * route, a LeaseSet, or the first SYN: {@link
     * ConnectionOptions#getConnectDelay()} delays the SYN send via
     * {@link SchedulerPreconnect}, so measuring from {@link #getCreatedOn()}
     * spends the handshake budget on waiting that has nothing to do with the
     * peer answering. Measured after
     * deploying a connection-anchored clock: 473 give-ups had sent exactly one
     * SYN, and the give-up dumps were spaced ~9s apart, so the clock was
     * expiring on connects that had barely started.
     *
     * @param nowMs the current time (ms)
     * @param synPacketCreatedOnMs {@link
     *                             net.i2p.client.streaming.impl.PacketLocal#getCreatedOn()}
     *                             of the SYN being resent; &lt;= 0 (no clock)
     *                             yields 0, so the budget never fires
     * @return the SYN phase's age in ms, never negative
     * @since 0.9.72+
     */
    static long synPhaseAgeMs(long nowMs, long synPacketCreatedOnMs) {
        if (synPacketCreatedOnMs <= 0) {return 0;}
        return Math.max(0, nowMs - synPacketCreatedOnMs);
    }

    /**
     * <p>Minimum spacing (ms) between SYN-ACK re-sends to an existing connection in
     * response to retransmitted SYNs.
     * <p>This is the <em>floor</em>: the live spacing used by
     * {@link #shouldResendSynAck(long)} is the connection's own
     * {@link #getSynRetransmitInterval} — the same RTT-aware interval the client
     * uses for its SYN retransmit timer — so every client retransmit can receive a
     * SYN-ACK response even as the Tuner adapts the initial RTO.  At 3s the server
     * skipped every other retransmit, starving lossy I2P paths where the initial
     * SYN-ACK was lost and each re-send must traverse a degraded tunnel.
     * <p>The amplification bound is preserved by the resend cap
     * ({@link #computeSynAckResendCap(long, long)}): spacing
     * ensures one answer per RTO, the count cap hard-bounds the total.
     *
     * @since 0.9.71+
     */
    static final long SYN_ACK_RESEND_MIN_SPACING_MS = 2000;

    /**
     * <p>Maximum number of SYN-ACK re-sends to an existing connection in response to
     * retransmitted SYNs, per connection lifetime.
     * <p>Used when no connection window is configured (connect timeout absent).
     * The live cap is {@link #computeSynAckResendCap(long, long)}, derived from the
     * client's effective connect window so a connection that spins in a half-open
     * state (client stuck retransmitting at its RTO, handshake never completes)
     * cannot mint SYN-ACKs past the point the client itself has given up.
     *
     * @since 0.9.71+
     */
    static final int SYN_ACK_RESEND_MAX = Integer.MAX_VALUE;

    /**
     * <p>Compute the per-connection SYN-ACK re-send cap: the number of retransmitted
     * SYNs the client can fit within its effective connect window, given the
     * inter-SYN interval in use.  Answering past this point is wasted work — by
     * then the client has given up on the handshake — so the cap hard-bounds
     * SYN-ACK minting without ever starving a live-but-slow peer.
     * <p>The window is floored at {@link #SYN_HANDSHAKE_PATIENCE_MS}. The window
     * here is our estimate of the peer's connect timeout, taken from our own
     * defaults rather than a value the peer sends us, and an estimate that is too
     * small answers a live peer into silence: measured on a live router on
     * 2026-12-06, hosted handshakes were answered to 16s while outbound ones gave
     * up at 8s, so both ends of one handshake were still willing and it died
     * anyway.
     *
     * @param connectWindowMs the client's effective connect window
     * ({@link #getEffectiveConnectWindow}); &lt;=0 means no
     * window is configured and no cap is applied
     * @param spacingMs       the inter-SYN-ACK spacing in use; &lt;=0 means no spacing
     * is derived and no cap is applied
     * @return the cap; never less than 1, or {@link #SYN_ACK_RESEND_MAX} when no
     * window is configured
     * @since 0.9.71+
     */
    static int computeSynAckResendCap(long connectWindowMs, long spacingMs) {
        if (connectWindowMs <= 0 || spacingMs <= 0) {return SYN_ACK_RESEND_MAX;}
        long window = Math.max(connectWindowMs, SYN_HANDSHAKE_PATIENCE_MS);
        long cap = (window + spacingMs - 1) / spacingMs;
        if (cap < 1) {cap = 1;}
        return (int) Math.min(cap, Integer.MAX_VALUE);
    }

    /**
     * <p>Decide whether to re-send a SYN-ACK for an existing connection in response to
     * a retransmitted SYN.
     * <p>Bound is applied <em>before</em> the SYN-ACK is minted so a throttled
     * retransmit costs nothing (no packet object, no signature, no enqueue).  The
     * decision is purely a function of connection send history and wall clock, which
     * keeps the hot path branch-free and the rule testable without a running router.
     * <p><b>Rules.</b> A re-send is allowed when:
     * <ol>
     *   <li>fewer than {@code maxResends} re-sends have already been performed
     *       ({@code resends < maxResends}), and</li>
     *   <li>either no SYN-ACK has been sent yet in connection history
     *       ({@code lastSynAckSentOn <= 0} — nothing to space against), or the
     *       interval since the last SYN-ACK is at least {@code minSpacingMs}.</li>
     * </ol>
     * History is authoritative: calls do not mutate state, so a rejected re-send
     * neither extends nor advances the throttle window (state snapshotting; see
     * AGENTS.md "State Snapshotting").
     *
     * @param lastSynAckSentOn wall-clock ms of the last SYN-ACK sent for the
     *                         connection (initial or re-send), or &lt;=0 if none yet
     * @param resends          number of SYN-ACK re-sends already performed for this
     *                         connection
     * @param now              current wall-clock ms ({@code I2PAppContext.clock()})
     * @param minSpacingMs     minimum interval between re-sends in ms
     * @param maxResends       maximum SYN-ACK re-sends per connection lifetime
     * @return true if a SYN-ACK should be re-sent now
     * @since 0.9.71+
     */
    static boolean shouldResendSynAck(long lastSynAckSentOn, int resends, long now,
                                      long minSpacingMs, int maxResends) {
        if (resends >= maxResends) {return false;}
        if (lastSynAckSentOn <= 0) {return true;}
        return now - lastSynAckSentOn >= minSpacingMs;
    }

    /**
     * <p>Whether this connection should re-send a SYN-ACK for a retransmitted SYN
     * right now, given its own send history.  Pure delegate over
     * {@link #shouldResendSynAck(long, int, long, long, int)} using the
     * RTT-aware spacing this connection actually arms, so the heuristic is
     * exercised through the same code path tests cover.
     *
     * @param now current wall-clock ms from {@code I2PAppContext.clock()}
     * @return true if a SYN-ACK should be re-sent now
     * @since 0.9.71+
     */
    boolean shouldResendSynAck(long now) {
        int spacing = getSynRetransmitInterval();
        return shouldResendSynAck(_lastSynAckSentOn, _synAckResends.get(), now, spacing,
                                  computeSynAckResendCap(getEffectiveConnectWindow(), spacing));
    }

    /**
     * <p>Record that a SYN-ACK was sent for this connection at {@code now} (initial
     * re-send from {@code ConnectionHandler#resendSynAck} only. The initial
     * handshake SYN-ACK is a normal outbound packet and is not counted here).  This
     * snapshot advances the throttle window so subsequent retransmitted SYNs are
     * spaced {@link #SYN_ACK_RESEND_MIN_SPACING_MS} after the last answer.
     *
     * @param now wall-clock ms the SYN-ACK was enqueued
     * @since 0.9.71+
     */
    void recordSynAckResend(long now) {
        _lastSynAckSentOn = now;
        _synAckResends.incrementAndGet();
    }

    /**
     * <p>Pure decision: has a hosted handshake run out of both answers and evidence?
     * <p>{@link #shouldResendSynAck(long, int, long, long, int)} answers no for two
     * different reasons — the re-send spacing has not elapsed, or the re-send cap is
     * spent — and only the second one can end a handshake. A peer that retransmits
     * faster than the spacing is merely impatient and must keep its connection. A
     * peer that has outlived its own connect window without completing the
     * handshake never will acknowledge, and the connection then sits in the dispatch
     * table until the peer's RESET, or until the inactivity action sends a keepalive
     * and re-arms the timer five minutes on.
     * <p>The silence test is what keeps an established connection safe: the
     * duplicate-SYN path never calls {@link #packetReceived()}, so
     * {@code lastReceivedOn} stays at the original SYN for a stream whose only
     * traffic is SYNs, while any live stream has received something recently.
     *
     * @param synAckResends   SYN-ACK re-sends already performed for this connection
     * @param connectWindowMs the effective connect window in ms from
     *                        {@link #computeEffectiveConnectTimeout(long, int, long)};
     *                        &lt;= 0 means no window is configured and no cap applies
     * @param spacingMs       the inter-SYN-ACK spacing, as
     *                        {@link #shouldResendSynAck(long, int, long, long, int)} sees it;
     *                        &lt;= 0 means no cap is derived
     * @param lastReceivedOn  when a packet was last processed on this connection, or
     *                        &lt;= 0 for never
     * @param now             current wall-clock ms ({@code I2PAppContext.clock()})
     * @return true if the re-send cap is spent and the peer has sent nothing but
     *         SYNs for a full connect window
     * @since 0.9.72+
     */
    static boolean handshakeAbandoned(int synAckResends, long connectWindowMs, long spacingMs,
                                      long lastReceivedOn, long now) {
        if (connectWindowMs <= 0 || spacingMs <= 0) {return false;}
        if (synAckResends < computeSynAckResendCap(connectWindowMs, spacingMs)) {return false;}
        return lastReceivedOn <= 0 || now - lastReceivedOn >= connectWindowMs;
    }

    /**
     * <p>Whether this hosted connection's handshake is over: the SYN-ACK re-send cap
     * derived from its own connect window is spent, and the peer has sent nothing
     * but SYNs for that whole window. Pure delegate over
     * {@link #handshakeAbandoned(int, long, long, long, long)} using the same spacing
     * and window {@link #shouldResendSynAck(long)} applies, so the two decisions
     * cannot disagree about the cap.
     * <p>Only a connection we accepted can be abandoned this way: the duplicate-SYN
     * path is the peer retransmitting a SYN to us, which never happens on a
     * connection we opened.
     *
     * @param now current wall-clock ms from {@code I2PAppContext.clock()}
     * @return true if the handshake should be closed rather than answered again
     * @since 0.9.72+
     */
    boolean handshakeAbandoned(long now) {
        if (!_isInbound) {return false;}
        int spacing = getSynRetransmitInterval();
        return handshakeAbandoned(_synAckResends.get(), getEffectiveConnectWindow(), spacing,
                                  _lastReceivedOn, now);
    }

    /**
     * <p>How many SYN-ACK re-sends this connection has performed, so the abandoned
     * handshake can be logged with the budget it ran out of.
     *
     * @return the re-send count, 0 if the SYN-ACK has never been re-sent
     * @since 0.9.72+
     */
    int synAckResendCount() {
        return _synAckResends.get();
    }

    /**
     * <p>Whether the "re-sending SYN-ACK" WARN has already been logged for this
     * connection, and mark it logged on first check.  Prevents a retransmit storm
     * against a single stuck connection from flooding the log with identical WARN
     * lines (observed as ~15% of log volume during the tracker-tunnel storm); the
     * first re-send logs WARN, subsequent ones drop to DEBUG.
     *
     * @return true if the WARN was already logged (caller should log at DEBUG),
     *         false if this is the first re-send (caller should log at WARN)
     * @since 0.9.71+
     */
    boolean synAckWarnAlreadyLogged() {
        if (_synAckWarnLogged) {return true;}
        _synAckWarnLogged = true;
        return false;
    }

    /**
     * <p>Maximum number of packets to retransmit when the timer hits.
     * Default 32 allows faster loss recovery on wide windows (256-packet window
     * backlog clears in 4 rounds instead of 8).
     * @since 0.9.70+
     */
    private static volatile int maxRetransmissions = 32;
    /**
     * <p>Maximum packets to retransmit per timer fire.
     * @return the resend batch size cap
     * @since 0.9.70+
     */
    public static int getMaxRetransmissionsStatic() { return maxRetransmissions; }
    /**
     * <p>Resend batch size cap, clamped to [8, 128] packets.
     * @param val the resend batch size cap in packets
     * @since 0.9.70+
     */
    public static void setMaxRetransmissions(int val) { maxRetransmissions = Math.max(8, Math.min(128, val)); }
    /**
     * <p>Configured give-up count for an unacknowledged SYN.
     * @return the SYN give-up count before {@link #getMaxSynSends} scaling
     * @since 0.9.70+
     */
    public static int getMaxSynResendsStatic() { return maxSynResends; }
    /**
     * <p>Configured SYN give-up count, clamped to [3, 16].
     * @param val the SYN give-up count
     * @since 0.9.70+
     */
    public static void setMaxSynResends(int val) { maxSynResends = Math.max(3, Math.min(16, val)); }

    /**
     * <p>Set the flag so the next send through PacketQueue uses a fresh
     * connection, rotating to a different outbound tunnel when the
     * current one has stalled. Cleared on first use.
     * @since 0.9.71+
     */
    synchronized void setNextSendFreshConnection() { _nextSendFreshConnection.set(true); }

    /**
     * <p>Claim one of this connect's outbound-tunnel rotations, if its allowance
     * has any left.
     * <p>A rotation is not free: it discards the tunnel a SYN-ACK may be
     * travelling back on and asks the pool for a fresh selection, which on a
     * degraded pool is itself a delay. Spending it on every resend measured as
     * one SYN per ~9s, so the recovery starved the handshakes it was chasing.
     * The allowance from {@link #synRotationAllowance(long, long, int)} is what
     * the handshake's own wall-clock budget can pay for, and the caller's age
     * and room gates decide when each one may be spent.
     *
     * @param allowance rotations this connect may spend, at least 1
     * @return true if this call took one, false once the allowance is spent
     * @since 0.9.72+
     */
    boolean claimSynRotation(int allowance) {
        int used = _synRotations.get();
        while (used < Math.max(1, allowance)) {
            if (_synRotations.compareAndSet(used, used + 1)) {
                _synRotatedAt = _context.clock().now();
                return true;
            }
            used = _synRotations.get();
        }
        return false;
    }

    /**
     * <p>How much of the SYN-phase budget is left for a rotated tunnel to build, be
     * selected and shake hands in.
     * <p>A rotation asks the pool for a fresh outbound tunnel. If the pool has a
     * spare, that is instant; if it does not, the rotation starts a build that
     * this connect may not live to see - and on a degraded pool the build is
     * taken out of the same capacity the running tunnels need. 1,342 rotations
     * were logged across one log set, one per failed connect, and nothing
     * recorded how much handshake time any of them had left. Live, one connect
     * rotated at 2.5s into an 8.8s SYN phase and died 6.25s later: enough room
     * for a spare tunnel, not nearly enough for a build. This is the number that
     * decides whether the rotation should wait for headroom.
     *
     * @param budgetMs the connect's SYN-phase wall-clock budget, 0 if none is set
     * @param ageMs how much of that phase has already run; a negative value, from
     *              a clock that stepped backwards, counts as no time run
     * @return the ms left, never negative; 0 when no budget is configured
     * @since 0.9.72+
     */
    static long synRotationRoomMs(long budgetMs, long ageMs) {
        if (budgetMs <= 0)
            return 0;
        return Math.max(0, budgetMs - Math.max(0, ageMs));
    }

    /**
     * <p>Count the last outbound-tunnel rotation this handshake spent as what it was
     * spent for, once its synchronize packet is acknowledged, and clear the
     * tracker so a connection reports at most once. The acknowledgement is the
     * peer's SYN-ACK on a connection we opened, or its ACK of our SYN-ACK on one
     * it opened.
     * <p>The value is the gap between spending the rotation and the handshake
     * completing - the only direct measure of what a rotation buys. Read beside
     * {@code stream.synRotationRoomMs}, which records how much SYN-phase budget
     * was left when it was spent, it says whether a rotated tunnel could be used
     * at all: a rotation with 6s left either rides a spare tunnel that already
     * exists or starts a build this connect will not live to see.
     */
    private void noteSynRotationOpened() {
        long at = _synRotatedAt;
        if (at <= 0)
            return;
        _synRotatedAt = 0;
        long elapsed = Math.max(0, _context.clock().now() - at);
        _context.statManager().addRateData("stream.synRotationOpened", elapsed);
    }
    /**
     * <p>Returns true if the next send should use a fresh connection
     * (tunnel rotation). Cleared on read so only the first send
     * in a soft-failure pass triggers rotation.
     * @return true if the next send should rotate to a fresh connection
     * @since 0.9.71+
     */
    synchronized boolean isNextSendFreshConnection() { return _nextSendFreshConnection.get(); }
    /**
     * <p>Clears the pending tunnel-rotation flag, so the next soft-failure pass
     * does not rotate again.
     * @since 0.9.71+
     */
    synchronized void clearNextSendFreshConnection() { _nextSendFreshConnection.set(false); }
    /**
     * <p>Returns true (once) if the next send should rotate to a fresh
     * connection, clearing the flag in the same atomic step. An AtomicBoolean
     * getAndSet, not the is-then-clear pair, because the setter runs on the
     * router callback thread without the Connection monitor — a check-then-act
     * sequence can swallow a rotation requested between the two calls.
     *
     * @return true if this caller consumed the rotation request
     * @since 0.9.72+
     */
    boolean consumeNextSendFreshConnection() { return _nextSendFreshConnection.getAndSet(false); }
    /**
     * <p>Returns the current retransmit count (consecutive retransmit
     * timer firings without ACK progress). Used by external callers
     * to detect stalled downloads.
     * @return the consecutive no-progress retransmit firings
     * @since 0.9.71+
     */
    synchronized int getRetransmitCount() { return _retransmitCount; }
    /**
     * <p>Returns true if the retransmit count exceeds the stall threshold,
     * indicating a stalled download on a slow/lossy path.
     * @return true when two or more firings have passed with no ACK progress
     * @since 0.9.71+
     */
    synchronized boolean isRetransmitStall() { return _retransmitCount >= 2; }

    /**
     * <p>Returns the number of milliseconds between the last send
     * and now, for external stall detection callers.
     * @return milliseconds elapsed since the last send
     * @since 0.9.71+
     */
    long getTimeSinceLastSend() { return _context.clock().now() - _lastSendTime; }

    /**
     * <p>Maximum number of packets to retransmit in a single timer fire.
     * This caps the resend batch size only; the give-up threshold is
     * {@link ConnectionOptions#getMaxResends}, checked separately.
     * Tunable via {@code i2p.streaming.maxRetransmissions} (default: 32).
     * @return the max rtx
     */
    private int getMaxRtx() {
        return maxRetransmissions;
    }

    /**
     * <p>The fixed interval between SYN retransmits for this connection, evidence-gated.
     * <p>Delegate for {@link #computeSynRetransmitInterval(int, int)} using this
     * connection's current path evidence ({@code ConnectionOptions#getRTT()} is a real
     * measurement only once {@code ConnectionOptions#receivedAck()} is true — either a
     * valid handshake ACK or a dampened TCB-cache value seeded from a prior connection to
     * this destination) and the configured initial RTO.  Pure so the give-up math is
     * testable directly through {@link #computeSynRetransmitInterval(int, int)}.
     *
     * @return the fixed inter-SYN retransmit interval (ms) to arm the retransmit timer with
     */
    private int getSynRetransmitInterval() {
        int rtt = synPhaseEvidenceRttMs(_options.getRTT(), _options.receivedAck());
        int interval = computeSynRetransmitInterval(rtt, ConnectionOptions.getInitialRTO());
        // Only a path with no measurement gets the window-sized interval. With
        // evidence the interval already tracks the round trip, and shortening
        // it would fire resends before that round trip can come back.
        return rtt > 0 ? interval
                       : fitSynBudgetToWindow(interval, getEffectiveConnectWindow(), maxSynResends);
    }

    /**
     * <p>Delay to arm this connection's retransmit timer with for its next probe.
     * <p>A handshake that has not seen its first ACK is paced at the fixed
     * SYN-phase interval; an established path is paced at the connection's RTO.
     * Every arming site must go through here, because the SYN-phase wall-clock
     * budget ({@link #getSynPhaseBudgetMs()}) and the send-count budget
     * ({@link #getMaxSynSends()}) are both sized from that same interval.
     * Arming the first pass with the RTO while the budgets assume the SYN
     * interval spends the whole handshake before its first retransmit can
     * fire: measured on a live router, a proxy connect with a 15s window fitted
     * twelve probes into 1250ms each and kept the 8s budget floor, then armed
     * the first pass at the 9s initial RTO, so the handshake died at 9.0s
     * having put one SYN on the fabric - while handshakes to the same
     * destination that got past the first tunnel opened in 0.8-3s.
     * <p>Never lengthens the gap on a measured path: the SYN interval only ever
     * caps the RTO, so a path whose measured RTO is already shorter keeps its
     * faster cadence. A seed RTO - one taken from the initial RTT estimate before
     * any sample - does not get to shorten it. The handshake's wall-clock and
     * send-count budgets are both sized from the SYN interval, so arming a
     * shorter gap than the one they were sized from ends the handshake before the
     * probes they promised: with a 171,950ms Snark window the interval is the
     * {@link #SYN_RTO_NO_EVIDENCE_MAX} cap and the wall-clock budget buys its eight
     * probes in 16s, and a 1.2s seed would have spent that budget in the first
     * 9.6s of a handshake the caller said could take three minutes.
     *
     * @param rtoMs the RTO the established path would arm with
     * @return the arm delay in ms
     * @since 0.9.72+
     */
    private int retransmitArmDelayMs(int rtoMs) {
        return computeRetransmitArmDelay(_highestAckedThrough.get() < 0,
                                         getSynRetransmitInterval(), rtoMs,
                                         _options.isRTTEstablished());
    }

    /**
     * <p>Pure decision behind {@link #retransmitArmDelayMs(int)}: the handshake is
     * paced at the SYN interval, or at the RTO when the RTO is a measurement of
     * this path; an established path is paced at the RTO.
     *
     * @param awaitingFirstAck true while no ACK has advanced this connection
     *                         past its initial SYN
     * @param synIntervalMs the SYN-phase interval from
     *                      {@link #getSynRetransmitInterval()}
     * @param rtoMs the RTO the established path would arm with
     * @param rtoIsMeasured whether {@code rtoMs} came from a round-trip sample on
     *                      this path rather than from the pre-measurement seed
     * @return the arm delay in ms
     * @since 0.9.72+
     */
    static int computeRetransmitArmDelay(boolean awaitingFirstAck, int synIntervalMs,
                                         int rtoMs, boolean rtoIsMeasured) {
        if (!awaitingFirstAck) {return rtoMs;}
        return rtoIsMeasured ? Math.min(synIntervalMs, rtoMs) : synIntervalMs;
    }

    /**
     * <p>Size the blind SYN retransmit interval so the configured SYN budget fits
     * the caller's own connect window.
     * <p>With no RTT evidence for the path,
     * {@link #computeSynRetransmitInterval(int, int)} returns the configured
     * initial RTO — 9s by default. Measured on a live router whose proxy asked
     * for a 58s connect, that made the effective spacing 12s once the retransmit
     * pass was counted, so about five SYN sends went out before the window
     * expired and seven of the twelve the operator configured through
     * {@code i2p.streaming.maxSYNRetransmissions} were never made. The window is
     * the one deadline the caller actually set, so spend it on attempts rather
     * than on waiting.
     * <p>Never below {@link #SYN_RTO_MIN}: round trips inside the network are
     * seconds, and a SYN re-fired faster than that is a storm against a peer
     * that is merely slow to answer.
     * <p>Never above {@link #SYN_RTO_NO_EVIDENCE_MAX} either: a long window buys
     * patience, not silence between probes, and a 4s spacing on a path whose
     * round trip is 1.2s spends the caller's window waiting between SYNs.
     * <p>Only ever shortens the interval, so a short window cannot make the
     * handshake louder than the configured initial RTO already had it.
     *
     * @param intervalMs the interval the path evidence produced
     * @param connectWindowMs the caller's connect window in ms; 0 or less when
     *                        no connect timeout is configured, in which case
     *                        there is nothing to size against
     * @param configuredSends the configured SYN send budget
     *                        ({@link #maxSynResends})
     * @return the interval to arm the retransmit timer with
     * @since 0.9.72+
     */
    static int fitSynBudgetToWindow(int intervalMs, long connectWindowMs, int configuredSends) {
        if (intervalMs <= 0 || connectWindowMs <= 0 || configuredSends <= 0) {return intervalMs;}
        long fit = (connectWindowMs + configuredSends - 1) / configuredSends;
        if (fit < SYN_RTO_MIN) {fit = SYN_RTO_MIN;}
        if (fit > SYN_RTO_NO_EVIDENCE_MAX) {fit = SYN_RTO_NO_EVIDENCE_MAX;}
        return (int) Math.min(fit, intervalMs);
    }

    /**
     * <p>Effective SYN give-up count for this connection: {@link #maxSynResends} scaled up so
     * the retransmit budget (count * inter-SYN interval) covers the connect window, so the
     * retransmit timer cannot tear this connection down while {@link #waitForConnect(int)}
     * is still waiting.
     * <p>The base window mirrors {@link ConnectionManager#connect}: connectDelay is added to
     * connectTimeout only on the delayed-SYN path, which is exactly how waitForConnect is
     * invoked there ({@code connectDelay + connectTimeout}).
     *
     * @return the number of SYN sends before giving up on an unacknowledged SYN
     * @since 0.9.71+
     */
    private int getMaxSynSends() {
        long window = getEffectiveConnectWindow();
        return computeSynResendBudget(maxSynResends, getSynRetransmitInterval(), window);
    }

    /**
     * <p>Pure decision: is this RTT value evidence the SYN-phase budget may be sized
     * from, or a placeholder?
     * <p>{@link ConnectionOptions#getRTT()} is initialised to
     * {@link ConnectionOptions#DEFAULT_INITIAL_RTT} and keeps that value until an
     * ACK is seen, so on a connection that has never been acknowledged it is a
     * seed, not a measurement. Sizing a deadline from it gives a peer a fixed
     * 10 x seed milliseconds to answer a SYN it has not yet been sent.
     * {@link ConnectionOptions#receivedAck()} is true for a real handshake ACK and
     * for a TCB-cache value carried over from an earlier connection to the same
     * destination; both are evidence about this path.
     *
     * @param rttMs the value of {@link ConnectionOptions#getRTT()}
     * @param ackSeen whether {@link ConnectionOptions#receivedAck()} is true
     * @return the RTT to size the budget from, or -1 for "no evidence"
     * @since 0.9.72+
     */
    static int synPhaseEvidenceRttMs(int rttMs, boolean ackSeen) {
        return ackSeen ? rttMs : -1;
    }

    /**
     * <p>This connection's SYN-phase wall-clock budget, read from its own options so
     * the retransmit loop applies one consistent view of the path.
     *
     * @return the budget in ms from {@link #computeSynPhaseBudgetMs(long, int, int)},
     *         0 when no connect timeout is configured
     * @since 0.9.72+
     */
    long getSynPhaseBudgetMs() {
        // Evidence, not the seed. ConnectionOptions#getRTT() is initialised to
        // DEFAULT_INITIAL_RTT and stays there until an ACK is seen, so reading it
        // ungated hands computeSynPhaseBudgetMs a fabricated 2s "measurement" and
        // 10x that becomes the handshake deadline - 20s, against the minutes a
        // torrent client asks for. receivedAck() is true for a real handshake ACK
        // and for a TCB-cache value carried over from a previous connection to
        // this destination; both are evidence. getSynRetransmitInterval() below
        // applies the same gate, and the two must agree about the same path.
        int rtt = synPhaseEvidenceRttMs(_options.getRTT(), _options.receivedAck());
        return computeSynPhaseBudgetMs(getEffectiveConnectWindow(), rtt,
                                       getSynRetransmitInterval());
    }

    /**
     * <p>Assemble the un-scaled base connect window (ms) for a connection's options.
     * <p>connectDelay is added to connectTimeout only on the delayed-SYN path (both
     * set), so the base matches how {@link ConnectionManager#connect} invokes
     * {@code waitForConnect(int)} — there the SYN has not yet been sent and {@code
     * connectDelay} is added to the timeout so the handshake is not cut short while
     * the SYN is still waiting to be transmitted.
     *
     * @param connectTimeoutMs the option's connect timeout in ms (&lt;=0 means none)
     * @param connectDelayMs   the option's connect delay in ms
     * @return the base connect window in ms; 0 when no connect timeout is configured
     * @since 0.9.71+
     */
    static long computeConnectBase(long connectTimeoutMs, long connectDelayMs) {
        if (connectTimeoutMs <= 0) {return 0;}
        if (connectDelayMs > 0) {return connectTimeoutMs + connectDelayMs;}
        return connectTimeoutMs;
    }

    /**
     * <p>The total time (ms) from connection creation during which this connecting
     * connection may wait for its SYN to be acknowledged before the connect path
     * tears the handshake down.
     * <p>This is the single authoritative connect window shared by
     * {@link #waitForConnect(int)}, {@link #getMaxSynSends}, and
     * {@link SchedulerConnecting}, so no path can tear an unacknowledged SYN down
     * before the others have given it the full Tuner-scaled budget.  It is the
     * (connectDelay + connectTimeout) base — connectDelay counted only on the
     * delayed-SYN path, exactly as {@link ConnectionManager#connect} invokes
     * waitForConnect — scaled by the Tuner's connect-timeout multiplier, floored at
     * {@link #CONNECT_TIMEOUT_FLOOR_MS}, and capped at the absolute max connect
     * timeout.
     * <p>Using the raw un-scaled connectTimeout here (as SchedulerConnecting once did)
     * lets the scheduler race ahead of waitForConnect on high-RTT paths where the
     * Tuner has raised the multiplier above 100%, killing the handshake with a generic
     * error instead of the accurate "SYN not acknowledged".
     *
     * @return the effective connect window in milliseconds; 0 when no connect timeout
     * is configured (no budget, caller should not give up on timeout)
     * @since 0.9.71+
     */
    long getEffectiveConnectWindow() {
        long base = computeConnectBase(_options.getConnectTimeout(), _options.getConnectDelay());
        return computeEffectiveConnectTimeout(base, getConnectTimeoutMultiplier(), getMaxConnectTimeout());
    }

    /**
     * <p>Constructor for this connection.
     * @param ctx application context supplying the clock, logger and stats
     * @param manager the owning connection manager
     * @param session the I2P session this connection runs over
     * @param chooser scheduler used for delayed connects
     * @param timer the shared timer that drives this connection's events
     * @param queue the outbound packet queue
     * @param handler the inbound packet handler
     * @param opts per-connection options; may be null, a default set is created
     * @param isInbound true for a connection we accepted rather than dialled
     */
    public Connection(I2PAppContext ctx, ConnectionManager manager,
                      I2PSession session, SchedulerChooser chooser,
                      SimpleTimer2 timer,
                      PacketQueue queue, ConnectionPacketHandler handler, ConnectionOptions opts,
                      boolean isInbound) {
        _context = ctx;
        _connectionManager = manager;
        _session = session;
        _chooser = chooser;
        _outboundQueue = queue;
        _handler = handler;
        _isInbound = isInbound;
        _log = _context.logManager().getLog(Connection.class);
        _receiver = new ConnectionDataReceiver(_context, this);
        _options = (opts != null ? opts : new ConnectionOptions());
        _inputStream = new MessageInputStream(_context, _options.getMaxMessageSize(),
                                              _options.getMaxWindowSize(), _options.getInboundBufferSize(),
                                               _options.getMaxPacketCount());
        _outputStream = new MessageOutputStream(_context, timer, _receiver,
                                                _options.getMaxMessageSize(), _options.getMaxInitialMessageSize(),
                                                _options.getPassiveFlushDelay());
        _timer = timer;
        // _outboundPackets and _pacedQueue are lazily allocated on first use
        // (see the fields) so inbound-only connections are allocation-free.
        if (opts != null) {
            _localPort = opts.getLocalPort();
            _remotePort = opts.getPort();
        } else {
            _localPort = 0;
            _remotePort = 0;
        }
        _outputStream.setWriteTimeout((int)_options.getWriteTimeout());
        _inputStream.setReadTimeout((int)_options.getReadTimeout());
        _lastSendId = new AtomicLong(-1);
        _nextSendTime = -1;
        _createdOn = _context.clock().now();
        _congestionWindowEnd = _options.getWindowSize()-1;
        _ssthresh = initialSsthresh(ConnectionPacketHandler.getMaxSlowStartWindow(_context),
                                    _options.getMaxWindowSize(),
                                    ConnectionOptions.getInitialWindowSize());
        _lastCongestionHighestUnacked = -1;
        _lastReceivedOn = -1;
        _activityTimer = new ActivityTimer();
        _ackSinceCongestion = new AtomicBoolean(true);
        _connectLock = new Object();
        _nextSendLock = new Object();

        // Initialize pacing
        _pacingRate = calculatePacingRate();
        _lastPacketSendTime = 0;

        // Initialize connection event, retransmit event, and paced packet event
        _connectionEvent = new ConEvent();
        _retransmitEvent = new RetransmitEvent();
        _pacedEvent = new PacedPacketEvent();
        _tlpEvent = new TLProbeEvent();
        _floorCheckEvent = new FloorCheckEvent();
        _ackDupEvent = new AckDupEvent();
        _ackedList = new ArrayList<>(8);

        // Initialize random wait for activity timer randomization and bandwidth estimator
        _randomWait = _context.random().nextInt(3*1000); // 0-3 seconds randomization
        _bwEstimator = new SimpleBandwidthEstimator(_context, _options);
    }

    /**
     * <p>Calculate pacing rate based on current congestion window and RTT.
     * Rate = (cwnd * mss) / rtt to smooth transmission.
     * @return the pacing rate in bytes per second, rescued by
     * {@link ConnectionOptions#getMinPacingRate} only when the window's own pace
     * would stall the stream, or {@link Long#MAX_VALUE} when the RTT, window or
     * MSS is still unset (pacing disabled)
     */
    private long calculatePacingRate() {
        return effectivePacingRate(_options.getWindowSize(), _options.getMaxMessageSize(),
                                   _options.getRTT(), ConnectionOptions.getMinPacingRate());
    }

    /**
     * <p>Inter-packet spacing, in ms, at which the configured pacing floor is allowed
     * to outrun the congestion window.
     * <p>At the house MSS of 1400 bytes, 100ms of spacing is a derived pace of
     * 14 KB/s - the same region the 16 KB/s shipped floor names. Below that the
     * floor is a rescue for a stream the window would otherwise stall; above it
     * the window is already moving and the floor is just a second, unrelated
     * speed limit on top of it.
     *
     * @since 0.9.72+
     */
    static final long PACING_FLOOR_STALL_MS = 100;

    /**
     * <p>Pacing rate for one connection: the rate the congestion window itself
     * supports, with the configured floor applied only when that rate would space
     * packets further apart than {@link #PACING_FLOOR_STALL_MS}.
     * <p>The floor used to be a plain {@code max(derived, floor)}, so whenever the
     * Tuner held it above the derived pace it replaced congestion control: live,
     * a 128-message window at a 1,578ms RTT derives 111 KB/s while the Tuner held
     * the floor at 192 KB/s, and the pacer released that window 1.7x faster than
     * the path could acknowledge it. That is a loop, not a floor - the burst loss
     * it caused is what made the Tuner raise the floor further.
     *
     * @param cwnd congestion window in messages
     * @param mss maximum message size in bytes
     * @param rtt smoothed round trip in ms
     * @param minRate the configured pacing floor in bytes per second
     * @return the pacing rate in bytes per second, or {@link Long#MAX_VALUE} when
     *         the RTT, window or MSS is unset (pacing disabled)
     * @since 0.9.72+
     */
    static long effectivePacingRate(int cwnd, int mss, int rtt, long minRate) {
        if (rtt <= 0 || cwnd <= 0 || mss <= 0)
            return Long.MAX_VALUE;
        long derived = (long) cwnd * mss * 1000 / rtt;
        if (minRate <= derived)
            return derived;
        // The floor only earns the right to outrun the window when the window's
        // own pace would leave the stream idle between packets.
        long spacing = derived > 0 ? (long) mss * 1000 / derived : Long.MAX_VALUE;
        return spacing > PACING_FLOOR_STALL_MS ? minRate : derived;
    }

    /**
     * <p>Pure decision: how long this connection needs to put one full congestion
     * window on the fabric at a given pacing rate, in ms.
     * <p>That is the interval a retransmit timer must outlast, and a measured RTT
     * does not cover it: the timer is armed for the ACK of the first packet of the
     * window, and the rest of the window goes out behind it. A ceiling under this
     * figure retransmits a stream that is not losing - see
     * {@link ConnectionOptions#rtoHeadroomMs(int, long)}.
     *
     * @param windowMsgs the congestion window in messages
     * @param mssBytes the message size the pacing rate is sized by, in bytes -
     *                 the same value {@link #calculatePacingRate()} passes to
     *                 {@link #effectivePacingRate(int, int, int, long)}
     * @param pacingRateBps the pacing rate in bytes per second; the
     *                      {@link Long#MAX_VALUE} "no pacing" sentinel and any
     *                      non-positive rate mean no pacing evidence
     * @return the emission time in ms, 0 when there is nothing to measure
     * @since 0.9.72+
     */
    static long pacingEmissionMs(int windowMsgs, int mssBytes, long pacingRateBps) {
        if (windowMsgs <= 0 || mssBytes <= 0 || pacingRateBps <= 0 ||
            pacingRateBps == Long.MAX_VALUE) {
            return 0;
        }
        return (long) windowMsgs * mssBytes * 1000 / pacingRateBps;
    }

    /**
     * <p>Refresh the cached pacing rate when the congestion window or RTT changes.
     * {@link #calculatePacingDelay(int)} reads this cache rather than recomputing
     * the rate per packet, so it must be called whenever an input to
     * {@link #calculatePacingRate} changes.
     * <p>The window emission time is published to the options here as well: it is
     * the same three inputs, and it is what bounds the retransmit ceiling above
     * the round trip.
     */
    private void updatePacingRate() {
        long rate;
        synchronized (_pacingLock) {
            rate = _pacingRate = calculatePacingRate();
        }
        _options.setPacingEmissionMs(pacingEmissionMs(_options.getWindowSize(),
                                                     _options.getMaxMessageSize(), rate));
    }

    /**
     * <p>Calculate delay needed for pacing based on packet size and current rate.
     * Pacing delay = (packetSize / rate) - timeSinceLastPacket.
     * <p>
     * Uses the cached {@link #_pacingRate} (refreshed on every window / RTT change)
     * instead of recomputing cwnd·mss/rtt per packet.
     * @param packetSize size in bytes of the packet about to go out
     * @return delay in ms, 0 if no pacing needed
     */
    private long calculatePacingDelay(int packetSize) {
        long rate = _pacingRate;
        if (rate == Long.MAX_VALUE || rate <= 0) {
            return 0;
        }
        return calculatePacingDelay(packetSize, rate);
    }

    /**
     * <p>Same as above, but for a rate the caller has already computed.
     *
     * @param packetSize size in bytes of the packet about to go out
     * @param pacingRate rate in bytes per second; must be a real rate, as the
     *                   {@link Long#MAX_VALUE} "no pacing" sentinel is screened by the caller
     * @return delay in ms, 0 if no pacing needed
     */
    private long calculatePacingDelay(int packetSize, long pacingRate) {
        synchronized (_pacingLock) {
            long now = _context.clock().now();
            long timeSinceLastPacket = now - _lastPacketSendTime;
            long expectedInterval = (long) packetSize * 1000 / pacingRate;
            if (timeSinceLastPacket >= expectedInterval) {
                return 0;
            }
            return expectedInterval - timeSinceLastPacket;
        }
    }

    /**
     * <p>Current slow-start threshold: the window at which congestion avoidance
     * takes over from exponential slow start.
     * @return the slow-start threshold in messages
     * @since 0.9.46
     */
    int getSSThresh() {return _ssthresh;}

    /**
     * <p>The slow-start threshold a freshly constructed connection starts with,
     * clamped so it can never exceed the connection's window ceiling.
     * <p>{@code ConnectionPacketHandler.adjustWindow()} picks its growth path on
     * {@code window < ssthresh}: below is exponential slow start, at or above is
     * linear congestion avoidance. The ceiling from
     * {@link #computeWindowCeiling(int, float, int, int, int)} is
     * {@code min(absMax, max(globalMax, initialWindowSize))} before any BDP term,
     * so a connection can never grow past that base. Initialising {@code ssthresh}
     * to the Tuner-managed {@code maxSlowStartWindow} therefore risks
     * {@code ssthresh > ceiling} whenever the Tuner has raised the slow-start cap
     * above the window ceiling — and then {@code window < ssthresh} is permanently
     * true, the deficit-multiplier recovery path in congestion avoidance never
     * runs, and every window change is governed by the slow-start branch alone.
     * <p>Both inputs are Tuner-tunable over overlapping ranges
     * ({@code maxWindowSize} 512-8192, {@code maxSlowStartWindow} 128-8192), so
     * nothing else maintains the {@code ssthresh <= ceiling} invariant; this is
     * where it is enforced. Clamping to the pre-BDP base rather than
     * {@link #getWindowCeiling} keeps the constructor free of the bandwidth
     * estimator, which is not yet constructed at this point.
     *
     * @param maxSlowStartWindow the Tuner-managed slow-start cap, in messages
     * @param globalMaxWindow the Tuner-managed window ceiling floor
     * ({@code i2p.streaming.maxWindowSize}), in messages
     * @param initialWindowSize the configured starting window, in messages
     * @return the initial slow-start threshold in messages, in
     * {@code [1, maxSlowStartWindow]}
     * @since 0.9.71+
     */
    static int initialSsthresh(int maxSlowStartWindow, int globalMaxWindow, int initialWindowSize) {
        int cap = Math.max(1, maxSlowStartWindow);
        int ceilingBase = Math.max(1, Math.max(globalMaxWindow, initialWindowSize));
        return Math.min(cap, ceilingBase);
    }

    /**
     * <p>Modulus of the 4-byte unsigned on-wire sequence field. Both sides count
     * packets monotonically, but only the low 32 bits reach the wire.
     */
    static final long SEQ_MOD = 0x100000000L;

    /**
     * <p>Half the modulus - the range within which a wrapped value is resolved.
     */
    static final long SEQ_HALF = SEQ_MOD / 2;

    /**
     * <p>Next outbound packet sequence number. The first number handed out is 0
     * — the SYN/SYN-ACK consumes block 0, and the peer's promotion gate in
     * {@link MessageInputStream#messageReceived(long, net.i2p.data.ByteArray)}
     * ({@code _highestReadyBlockId + 1 == messageId}, ready id starting at -1)
     * only accepts the stream's first data block when the SYN registered 0.
     * After that, never hands out a number whose low 32 bits are zero: the
     * wire format uses sequence 0 to mean "ack-only, no data", so a data
     * packet landing on 0 after 2^32 sends would have its payload stripped by
     * the peer and by our own send path. The skip advances the counter past
     * the reserved value in the same atomic step, so ids stay unique and
     * monotonic across callers.
     *
     * @return the next sequence number: 0 for the first packet, afterwards
     *         never congruent to 0 mod 2^32
     */
    public long getNextOutboundPacketNum() {
        // CAS loop: unique and monotonic under concurrent callers, and a
        // wrapped value congruent to 0 mod 2^32 is skipped (never handed out),
        // so no two callers can collide on the replacement.
        long cur, next;
        do {
            cur = _lastSendId.get();
            next = nextSeqNumAfter(cur);
        } while (!_lastSendId.compareAndSet(cur, next));
        return next;
    }

    /**
     * <p>Pure successor step used by the CAS loop in
     * {@link #getNextOutboundPacketNum()}: increment cur, stepping over a
     * wrapped wire-zero value. The first step (-1 to 0) is NOT a step-over —
     * block 0 is the SYN's own block and the receiver's in-order gate
     * requires the stream to start there.
     *
     * @param cur the current counter value, -1 when nothing has been sent yet
     * @return the next counter value to publish
     * @since 0.9.72+
     */
    static long nextSeqNumAfter(long cur) {
        long next = cur + 1;
        if (!isUsableSeqNum(next))
            next++;
        return next;
    }

    /**
     * <p>Pure wire-zero skip rule used by tests: whether a raw counter value may
     * be used as a sequence number. 0 is usable exactly once — as block 0, the
     * SYN/SYN-ACK's block — while a wrapped value whose low 32 bits are zero
     * would go out as wire sequence 0 ("ack-only") and lose its payload. The
     * CAS loop in {@link #getNextOutboundPacketNum()} steps over a rejected
     * value in the same atomic update, so the skipped value is consumed and no
     * two callers can collide on the replacement.
     *
     * @param id the raw counter value just incremented to
     * @return true if the value is usable on the wire
     * @since 0.9.72+
     */
    static boolean isUsableSeqNum(long id) {
        return id == 0 || (id & 0xffffffffL) != 0;
    }

    /**
     * <p>Resolve a 4-byte on-wire sequence value into the unbounded local counter
     * space against a reference point from the same stream. Past 2^32 packets a
     * raw comparison sees the peer's ACK land "behind" our own counter and the
     * send window wedges permanently, so every value taken off the wire must be
     * mapped back before it is compared. This picks the value congruent to
     * wire that is nearest ref - the only one a live stream can have meant,
     * since the in-flight window is orders of magnitude below 2^31.
     *
     * @param wire the unsigned 32-bit value read off the wire
     * @param ref a local sequence number from the same stream, or negative
     *            when nothing has been seen yet
     * @return the equivalent local sequence number
     * @since 0.9.72+
     */
    static long unwrapSeq(long wire, long ref) {
        long w = wire & 0xffffffffL;
        if (ref < 0)
            return w;
        long v = (ref - (ref & 0xffffffffL)) | w;
        if (v - ref > SEQ_HALF)
            v -= SEQ_MOD;
        else if (ref - v > SEQ_HALF)
            v += SEQ_MOD;
        return v;
    }

    /**
     * <p>Resolve a received packet's sequence number into this connection's
     * receive space, referenced against the highest block the input stream
     * already knows about.
     *
     * @param wire the unsigned 32-bit sequence from the received packet
     * @return the equivalent local message id
     * @since 0.9.72+
     */
    long unwrapReceiveSeq(long wire) {
        MessageInputStream in = getInputStream();
        return in != null ? unwrapSeq(wire, in.getHighestBlockId()) : (wire & 0xffffffffL);
    }

    /**
     * <p>This doesn't "send a choke". Rather, it blocks if the outbound window is full,
     * thus choking the sender that calls this.
     * <p>
     * Block until there is an open outbound packet slot or the write timeout expires.
     * PacketLocal is the only caller, generally with -1.
     * <p>
     * A persist timer prevents deadlock when the remote chokes us (window=1) and
     * then never sends an unchoke signal.  After RTO (min 5s), we auto-unchoke and
     * allow the retransmission mechanism to restore the window, with exponential
     * backoff so a persistently choked peer does not cause a tight probe loop.
     * <p>The wait loop polls every 50ms (instead of 250ms) to reduce latency
     * when an ACK arrives to free a window slot.
     *
     * @param timeoutMs 0 or negative means wait forever, 5 minutes max
     * @return true if the packet should be sent, false for a fatal error
     *         will return false after 5 minutes even if timeoutMs is &lt;= 0.
     * @throws IOException if the peer reset the connection, or either side closed
     *                     the socket, while waiting for a window slot
     * @throws InterruptedException if interrupted while waiting on the window lock
     */
    public boolean packetSendChoke(long timeoutMs) throws IOException, InterruptedException {
        long start = _context.clock().now();
        long now = start;
        long writeExpire = start + timeoutMs;
        boolean started = false;
        int persistBackoff = 0;
        while (true) {
            long timeLeft = writeExpire - now;
            // Sample the ceiling outside the lock; the estimator has its own
            // lock, and the timer/estimator thread takes _outboundPacketsLock
            // in the opposite order (see ackPackets / RetransmitEvent comments).
            int windowCeiling = getWindowCeiling();
              boolean send = false;
              int chokeSize = 0;
              synchronized (_outboundPacketsLock) {
                  // Sample while !started: these are the iterations that observe
                  // the window actually full, which is what the stat measures.
                  if (!started && shouldSampleChokeSizeBegin(++_chokeSizeBeginCnt)) {
                      _chokeSizeBeginCnt = 0;
                      _context.statManager().addRateData("stream.chokeSizeBegin",
                                                         outboundSizeLocked());
                  }
                  if (start + 5*60*1000 < now) {return false;}

                if (!isConnectedOrError()) {return false;}
                started = true;

                int unacked = outboundSizeLocked();
                int wsz = _options.getWindowSize();
                if (shouldWait(unacked, wsz, windowCeiling)) {
                    if (_isChoked) {
                        long persistDelay = Math.max(_options.getRTO(), 2000L);
                        if (persistBackoff > 0) {
                            persistDelay = Math.min(persistDelay << persistBackoff, 15000L);
                        }
                        if (now - start >= persistDelay) {
                            // Consume the rate-limit token regardless of level so a
                            // stream spamming writes cannot keep the WARN hot.
                            if (shouldLogPersistWarn(_lastPersistWarnTime, now, persistDelay)) {
                                _lastPersistWarnTime = now;
                                if (_log.shouldWarn()) {
                                    _log.warn(shortLabel() + " -> Persist timer expired, auto-unchoking");
                                }
                            }
                            persistBackoff = Math.min(persistBackoff + 1, 5);
                            setChoked(false);
                            continue;
                        }
                    }
                    if (timeoutMs > 0) {
                        if (timeLeft <= 0) {
                            _log.infoThrottled("streaming-window-full",
                                shortLabel() + " -> Outbound window full * Choked: " + (_isChoked ? "yes" : "no") +
                                "\n* Unacked: " + unacked + " * Active resends: " + _activeResends +
                                " * Waited: " + (timeoutMs - timeLeft) + "ms");
                            return false;
                        }
                        _outboundPacketsLock.wait(Math.min(timeLeft, 50));
                    } else {
                        _outboundPacketsLock.wait(50);
                    }
                    now = _context.clock().now();
                } else {
                    chokeSize = outboundSizeLocked();
                    send = true;
                }
            }
                if (send) {
                    if (shouldSampleChokeSizeEnd(++_chokeSizeEndCnt)) {
                        _chokeSizeEndCnt = 0;
                        _context.statManager().addRateData("stream.chokeSizeEnd", chokeSize);
                    }
                    return true;
                }
        }
    }

    /**
     * <p>Assert the connection is still usable, throwing instead of reporting it.
     *
     * @return true, always; unusable connections throw rather than return false
     * @throws IOException if the peer reset, the socket closed, or the output
     *                     stream closed
     */
    private boolean isConnectedOrError() throws IOException {
        if (!_connected.get()) {
            if (getResetReceived()) {throw new I2PSocketException(I2PSocketException.STATUS_CONNECTION_RESET);}
            throw new IOException("Socket closed");
        }
        if (_outputStream.getClosed()) {throw new IOException("Output stream closed");}
        return true;
    }

    /**
     * <p>Per-stream window ceiling: the minimum of {@link #ABSOLUTE_MAX_WINDOW}
     * and the larger of the Tuner-managed global ceiling (or the per-connection
     * override) and this stream's own bandwidth-delay product scaled by
     * {@link #WINDOW_CEILING_HEADROOM_PCT}. The global value is the FLOOR of
     * the cap. Every stream can always ramp to the Tuner's base capacity —
     * while a proven pipe lifts its own ceiling toward the absolute cap. Each
     * stream responds to its own RTT and delivered-bandwidth estimate, and the
     * Tuner still pulls the floor down under memory or loss pressure while
     * {@link #ABSOLUTE_MAX_WINDOW} bounds every stream unconditionally.
     * <p>Before any ACK sample exists the ceiling falls back to the global
     * floor, so an uncalibrated stream ramps exactly as before (bounded by
     * slow-start's ssthresh and the global ceiling).
     * <p>The result is cached for {@link #BDP_CACHE_MS} so a persistently full
     * window (the app keeps writing, the choke loop keeps blocking) does not
     * re-lock the synchronized estimator and re-read RTT on every write
     * attempt; the Westwood+ sample only moves on ACK cadence anyway. Both
     * writer threads may populate the cache; a ceiling from either is valid,
     * and ceiling + timestamp are stored as one value ({@code WindowCeilingSample}) so a reader can
     * never pair one writer's ceiling
     * with the other writer's newer timestamp — which would pin the cache
     * hit to the older ceiling for extra BDP_CACHE_MS windows — nor invert
     * the age check by pairing a stale timestamp with a fresh ceiling.
     *
     * @return max allowed in-flight packets for this stream, at least the
     * global/floor base and never above {@code ABSOLUTE_MAX_WINDOW}
     * @since 0.9.71+
     */
    int getWindowCeiling() {
        long now = _context.clock().now();
        WindowCeilingSample sample = _windowCeilingSample;
        if (sample != null && now - sample.at < BDP_CACHE_MS) {return sample.ceiling;}
        float bwe = _bwEstimator.getBandwidthEstimate(); // packets/ms
        int rtt = Math.max(_options.getRTT(), 500);       // ms
        int ceiling = computeWindowCeiling(_options.getMaxWindowSize(), bwe, rtt,
                                           ConnectionOptions.getInitialWindowSize(),
                                           ABSOLUTE_MAX_WINDOW);
        _windowCeilingSample = new WindowCeilingSample(ceiling, now);
        return ceiling;
    }

    /**
     * <p>One {@link #getWindowCeiling} cache entry: ceiling + sample time as a
     * single atomically-published value (see the field's Javadoc).
     * @since 0.9.71+
     */
    private static final class WindowCeilingSample {
        /** <p>Computed ceiling in messages. */
        final int ceiling;
        /** <p>Router-clock ms of the sample. */
        final long at;

        /**
         * <p>Immutable ceiling/timestamp pair, published in one shot.
         *
         * @param ceiling computed ceiling in messages
         * @param at router-clock ms of the sample
         */
        WindowCeilingSample(int ceiling, long at) {
            this.ceiling = ceiling;
            this.at = at;
        }
    }

    /**
     * <p>Pure decision helper for {@link #getWindowCeiling}: the per-stream
     * window ceiling in messages —
     * {@code min(absMax, max(globalMax, floor, headroom * bwe * rtt))}, falling
     * back to {@code min(absMax, max(globalMax, floor))} when no bandwidth
     * sample exists yet.
     * <p>The Tuner global is the FLOOR of the cap, never its ceiling: a
     * measured-goodput BDP term that binds downward is self-defeating — the
     * window gets pinned at the floor, measured goodput cannot grow past the
     * pinned window, and the ceiling stays pinned there forever (the
     * observed 128-message absorbing state that capped a fast path at
     * ~85 KB/s). With the global as the floor, slow start and congestion
     * avoidance always ramp to at least the Tuner base, the BDP term may
     * lift the cap toward {@code absMaxMsgs} once the path proves capacity,
     * loss response stays with the graduated window cuts, and the Tuner's
     * memory/loss shrink still lowers the guaranteed base on every stream.
     *
     * @param globalMax Tuner-managed global or per-connection ceiling in messages; the guaranteed floor
     * @param bwePerMs Westwood+ estimate in packets/ms; NaN or {@code <= 0} means no sample yet
     * @param rttMs round-trip time in ms (caller applies the 500ms floor)
     * @param floorMsgs minimum ceiling regardless of the estimate (the initial window, so the cap is
     *                  never below a connection's starting cwnd)
     * @param absMaxMsgs absolute ceiling regardless of inputs (ABSOLUTE_MAX_WINDOW)
     * @return ceiling in messages, in
     * {@code [min(absMax, max(1, globalMax, floorMsgs)), absMaxMsgs]}
     * @since 0.9.71+
     */
    static int computeWindowCeiling(int globalMax, float bwePerMs, int rttMs,
                                    int floorMsgs, int absMaxMsgs) {
        int base = Math.min(absMaxMsgs,
                            Math.max(Math.max(1, globalMax), Math.max(1, floorMsgs)));
        if (Float.isNaN(bwePerMs) || bwePerMs <= 0.0f || rttMs <= 0)
            return base;
        long bdp = (long) (bwePerMs * rttMs * (WINDOW_CEILING_HEADROOM_PCT / 100.0f));
        return (int) Math.min(absMaxMsgs, Math.max(base, bdp));
    }

    /**
     * <p>Tail Loss Probe timeout (PTO).
     * Time after which we send a probe if no ACK has been received for the
     * oldest unacked packet. Fires at ~2*RTT to detect loss before RTO.
     *
     * @return probe timeout in ms, from {@link #computeProbeTimeoutMs} with this
     *         connection's own RTT estimate and retransmit timer
     */
    private int getPTO() {
        return computeProbeTimeoutMs(_options.getRTT(), _options.getRTO());
    }

    /** <p>Floor for the tail loss probe: no probe fires under this, however fast the path. */
    static final int PROBE_MIN_MS = 200;
    /**
     * <p>Floor for the probe ceiling. It is also the ceiling the formula had before
     * the ceiling was derived from the path, so a path under ~1s RTT is unaffected.
     */
    static final int PROBE_CEILING_MIN_MS = 2000;
    /** <p>Ceiling when no RTT is known: half the retransmit timer, never past this. */
    static final int PROBE_NO_RTT_MAX_MS = 3000;

    /**
     * <p>Pure decision: when to send the tail loss probe for a path.
     * <p>The target is two round trips, the point at which a tail packet has been
     * unacknowledged long enough to be presumed lost rather than delayed. The
     * ceiling used to be a flat 2000 ms, and that is what broke it here: this
     * tree's retransmit timer is {@code SRTT + 4*RTTVAR}, about 1.5 round trips on
     * a steady path, so on any path slower than ~1s the probe fired inside one
     * round trip, before the acknowledgement it was waiting for could physically
     * arrive. A 3s path probed at 2s, 0.67 RTT, so every stall bought a guaranteed
     * wasted probe - and the probes are excluded from the SYN and retransmit
     * evidence counts precisely because they are not evidence of anything.
     * <p>Derive the ceiling from the connection's own retransmit timer instead:
     * three quarters of it, so the probe still pre-empts the timer it exists to
     * pre-empt, floored at {@link #PROBE_CEILING_MIN_MS} so a fast path keeps the
     * cadence it has always had.
     *
     * @param rttMs the smoothed round trip, 0 or less when nothing is measured yet
     * @param rtoMs the connection's current retransmit timeout
     * @return the probe timeout in ms, never below {@link #PROBE_MIN_MS}; with no
     *         RTT known, half the retransmit timer up to {@link #PROBE_NO_RTT_MAX_MS}
     * @since 0.9.72+
     */
    static int computeProbeTimeoutMs(int rttMs, int rtoMs) {
        long rto = Math.max(0, rtoMs);
        if (rttMs <= 0)
            return (int) Math.min(PROBE_NO_RTT_MAX_MS, rto / 2);
        long ceiling = Math.max(PROBE_CEILING_MIN_MS, rto * 3 / 4);
        return (int) Math.max(PROBE_MIN_MS, Math.min((long) rttMs * 2, ceiling));
    }

    /**
     * <p>Whether the sender should block.
     * @param unacked number of unacked packets
     * @param wsz the current window size
     * @param windowCeiling per-stream window ceiling from {@link #getWindowCeiling}, sampled outside the lock
     * @return true if the sender should block (window full or choked)
     */
    private boolean shouldWait(int unacked, int wsz, int windowCeiling) {
        return _isChoked || unacked >= wsz ||
               _lastSendId.get() - _highestAckedThrough.get() >= windowCeiling;
    }

    /**
     * <p>Whether to log another persist-timer auto-unchoke WARN.
     * Guard: emit at most one WARN per persist interval per connection. The
     * persist branch in {@link #packetSendChoke(long)} is re-armed on every
     * block and its backoff is a per-call local, so an application that keeps
     * writing into a persistently choked window would otherwise log on every
     * write attempt.
     *
     * @param lastWarnTime last timestamp the WARN was emitted, 0 if never
     * @param now          router clock time in milliseconds
     * @param minIntervalMs minimum ms between WARNs (the persist delay itself)
     * @return true if the WARN should be emitted
     * @since 0.9.71+
     */
    static boolean shouldLogPersistWarn(long lastWarnTime, long now, long minIntervalMs) {
        return lastWarnTime <= 0 || now - lastWarnTime >= minIntervalMs;
    }

    /**
     * <p>Whether a completed packet release should emit a
     * {@code stream.chokeSizeEnd} sample.
     * <p>Pure helper for the send branch of {@link #packetSendChoke(long)} so the
     * sampling cadence is unit-testable without a router. The caller increments
     * its counter once per successful send and emits when this returns true.
     *
     * @param counter post-increment value of the per-connection end-sample counter
     * @return true if this release should be recorded
     * @since 0.9.71+
     */
    static boolean shouldSampleChokeSizeEnd(int counter) {
        return counter >= TELEMETRY_SAMPLE_PERIOD;
    }

    /**
     * <p>Whether a first-block iteration should emit a {@code stream.chokeSizeBegin}
     * sample.
     * <p>Pure helper for the wait branch of {@link #packetSendChoke(long)}. The
     * stat exists to tell the Tuner how deep the outbound window was when we
     * started blocking, so it must be emitted while {@code started} is still
     * false — that is, on the iterations that actually observe the window full.
     * <p>The prior expression combined {@code !started} with a power-of-two mask
     * on a counter incremented in the same statement, so the only iterations that
     * could satisfy both were the 1st (counter=1) and the 17th — and the 17th
     * has {@code started == true} and is filtered out. No iteration could ever
     * emit, leaving the stat permanently zero and every Tuner parameter reading
     * {@code stream.chokeSizeBegin} pinned at its default.
     *
     * @param counter post-increment value of the per-connection begin-sample counter
     * @return true if this first block should be recorded
     * @since 0.9.71+
     */
    static boolean shouldSampleChokeSizeBegin(int counter) {
        return counter >= TELEMETRY_SAMPLE_PERIOD;
    }

    /**
     * <p>Decide whether a connection is delivering far below its own established
     * rate, is fully stalled, or is healthy.
     * <p>Pure, so the arming rules are testable without a router. The order
     * matters: a hard stall is reported even when the baseline is unknown,
     * because "no bytes at all" is unambiguous on its own, while a throttle
     * verdict is only available once there is a baseline to compare against.
     * <p>A throttle requires {@code observedBps > 0}. A window that saw no bytes
     * is either a stall — which the grace above already covers — or simply a
     * quiet window, and a latency-bound stream produces those routinely, so
     * scoring them as throttled would report a fault on a healthy path.
     *
     * @param now            current clock value
     * @param lastProgressAt clock value of the last observed progress
     * @param observedBps    goodput measured over the current sample window
     * @param ratio          fraction of baseline below which the link is throttled
     * @param samples        completed goodput samples backing the baseline
     * @param baselineBps    EWMA baseline, 0 if not yet established
     * @param absFloorBps    absolute floor capping the proportional floor
     * @param stallGraceMs   time with no bytes before a hard stall is reported
     * @return the verdict; never null
     * @since 0.9.71+
     */
    static StallState stallVerdict(long now, long lastProgressAt, double observedBps, double ratio,
                                   int samples, double baselineBps, double absFloorBps,
                                   long stallGraceMs) {
        return stallVerdict(now, lastProgressAt, observedBps, ratio, samples, baselineBps,
                            absFloorBps, stallGraceMs, true);
    }

    /**
     * <p>Decide the stall verdict for one window, told whether anything is actually in
     * flight to be stalled on.
     * <p>{@code outstandingData} is the guard against the false positive that made this
     * detector harmful: a download that is simply waiting on a slow peer sends nothing,
     * so nothing is acknowledged, so an ACK-only rule concludes the path is dead and
     * marks the destination for tunnel rotation. The transfer was never broken; the
     * churn it caused was. With nothing in flight there is nothing to be stuck behind.
     *
     * @param now clock value at the sample boundary
     * @param lastProgressAt clock value of the last observed progress, or 0 for none
     * @param observedBps goodput measured over the current sample window
     * @param ratio fraction of baseline below which the link is throttled
     * @param samples completed goodput samples backing the baseline
     * @param baselineBps EWMA baseline, 0 if not yet established
     * @param absFloorBps absolute floor capping the proportional floor
     * @param stallGraceMs time with no bytes before a hard stall is reported
     * @param outstandingData true when unacknowledged data is waiting on the wire
     * @return the verdict; never null
     */
    static StallState stallVerdict(long now, long lastProgressAt, double observedBps, double ratio,
                                   int samples, double baselineBps, double absFloorBps,
                                   long stallGraceMs, boolean outstandingData) {
        // Application-limited: nothing in flight, so no ACK is expected and a missing
        // one says nothing about the path. Never STALLED, never rotated.
        if (!outstandingData) {
            return StallState.NONE;
        }
        if (lastProgressAt > 0 && now - lastProgressAt >= stallGraceMs) {
            return StallState.STALLED;
        }
        // The minimum sample count is the real arming guard: a baseline built
        // from one or two observations is compared against its own slow start,
        // which would make the floor fire immediately or never, depending on
        // which way that start happened to fall.
        if (samples < FLOOR_MIN_SAMPLES || baselineBps <= 0 || observedBps <= 0) {
            return StallState.NONE;
        }
        double floor = baselineBps * ratio;
        if (floor > absFloorBps) {
            floor = absFloorBps;
        }
        if (observedBps < floor) {
            return StallState.THROTTLED;
        }
        return StallState.NONE;
    }

    /**
     * <p>Fold a completed goodput sample into the baseline EWMA.
     * <p>Pure. The baseline tracks capacity changes rather than freezing at the
     * first observation, but it moves slowly enough that a transient dip does
     * not immediately become the new reference the next window is judged
     * against — without that, a single slow window would excuse itself.
     *
     * @param baseline  current EWMA, 0 if none
     * @param sampleBps goodput of the sample just completed
     * @param percent   weight of the new sample, scaled by 100
     * @return the updated EWMA
     * @since 0.9.71+
     */
    static double updatedBaseline(double baseline, double sampleBps, int percent) {
        if (baseline <= 0) {
            return sampleBps;
        }
        if (percent <= 0) {
            return baseline;
        }
        if (percent >= 100) {
            return sampleBps;
        }
        return baseline + (sampleBps - baseline) * (percent / 100.0);
    }

    /**
     * <p>Roll the goodput sample forward, returning the rate of the window that
     * just closed.
     * <p>Pure. A window that closed having seen no bytes reports 0, which the
     * caller feeds to {@link #updatedBaseline} — a quiet window must not be
     * allowed to pull the baseline to zero and disarm the detector.
     *
     * @param bytes     bytes counted in the closing window
     * @param elapsedMs duration of the closing window
     * @return goodput in bytes/sec, 0 if the window was too short to measure
     * @since 0.9.71+
     */
    static double sampleRateBps(long bytes, long elapsedMs) {
        if (bytes <= 0 || elapsedMs <= 0) {
            return 0;
        }
        return (bytes * 1000.0) / elapsedMs;
    }

    /**
     * <p>Whether the periodic floor check should run for a connection.
     * <p>One acknowledged-progress observation is enough to start looking. The
     * hard-stall rule in {@link #stallVerdict} needs no baseline and no goodput
     * windows, so arming the check only once the floor has three windows means a
     * transfer that goes silent inside its first 30 seconds is never examined
     * for a stall at all — the detector exists but never runs. A connection that
     * has never been acknowledged is left to the retransmit machinery, which
     * already owns that case.
     *
     * @param lastProgressAt clock value of the last acknowledged progress, 0 if
     *                       the connection has never made any
     * @return true once the periodic check should be running
     * @since 0.9.72+
     */
    static boolean shouldArmFloorCheck(long lastProgressAt) {
        return lastProgressAt > 0;
    }

    /**
     * <p>Record acknowledged progress and, when a goodput window has closed, fold
     * its rate into the baseline and evaluate the floor.
     * <p>Called from the ACK path outside {@code _outboundPacketsLock}. Only
     * the rising edge of a verdict is reported, so a persistently throttled
     * connection does not re-report on every ACK.
     *
     * @param ackedPackets packets acknowledged in this batch
     * @param messageSize  negotiated message size, used to convert to bytes
     * @since 0.9.71+
     */
    private void noteProgress(int ackedPackets, int messageSize) {
        long now = _context.clock().now();
        if (_floorSampleStart == 0) {
            _floorSampleStart = now;
        }
        // Must advance on every observed progress, not only on the first: held
        // at its initial value it makes now-_lastProgressAt grow without bound,
        // so the stall grace trips once and every healthy connection then
        // reports STALLED for the rest of its life.
        _lastProgressAt = now;
        // Arm the periodic check here rather than after three goodput windows.
        // The hard-stall rule needs no baseline and no samples (see
        // stallVerdict), so a transfer that goes quiet inside its first 30s is
        // never examined at all if the check waits for the floor to be ready:
        // measured live on 2026-11-25 a proxy body went silent for 162 seconds
        // and stream.con.stallDetected had no events at all.
        if (!_floorCheckArmed && shouldArmFloorCheck(_lastProgressAt)) {
            _floorCheckArmed = true;
            _floorCheckEvent.arm();
        }
        _floorSampleBytes += Math.max(0, ackedPackets) * (long) Math.max(0, messageSize);
        long elapsed = now - _floorSampleStart;
        if (elapsed < FLOOR_SAMPLE_MS) {
            return;
        }
        double bps = sampleRateBps(_floorSampleBytes, elapsed);
        _floorSampleBytes = 0;
        _floorSampleStart = now;
        _floorCheckEvent.scheduleCheck(FLOOR_SAMPLE_MS);
        noteWindowPin(now);
        evaluateFloor(now, bps);
    }

    /**
     * <p>Track and report a congestion window stuck at the floor.
     * <p>Telemetry only. Unlike a hard stall this does not mark the destination
     * for tunnel rotation: a pinned window is a path that keeps losing without
     * ever being proven dead, and rotating tunnels on it is a change to be made
     * once the pin can be measured, not before.
     *
     * @param now clock value of the goodput sample that just closed
     * @since 0.9.72+
     */
    private void noteWindowPin(long now) {
        int window = _options.getWindowSize();
        int peak = raiseWindowPeak(window);
        int ceiling = windowPinCeiling(peak, PINNED_WINDOW_CEILING_MSGS,
                                       PINNED_WINDOW_PEAK_PCT);
        long since = noteWindowPinned(now, _windowPinnedSince, window, ceiling);
        if (since == 0) {
            _windowPinnedSince = 0;
            _windowPinnedReported = false;
            return;
        }
        _windowPinnedSince = since;
        if (_windowPinnedReported || !windowPinnedLongEnough(since, now, PINNED_WINDOW_MS))
            return;
        _windowPinnedReported = true;
        long age = now - since;
        _context.statManager().addRateData("stream.con.windowPinned", age);
        // Act on the pin, once per episode. The window itself is left alone - a
        // burst of unacknowledged messages into a path that is still losing is what
        // caused the pin - but the threshold is lifted to the size this connection
        // demonstrably carried, so the regrowth runs in slow start instead of one
        // message per round trip.
        int streamCeiling = getWindowCeiling();
        int maxSS = ConnectionPacketHandler.getMaxSlowStartWindow(_context);
        raiseSsthreshTo(pinRecoverySsthresh(_ssthresh, peak, streamCeiling, maxSS));
        if (_log.shouldWarn()) {
            _log.warn(shortLabel() + " -> Congestion window pinned at the floor" +
                      "\n* Window: " + window + " messages * Peak: " + peak +
                      " messages * Ceiling: " + ceiling + " messages" +
                      " * Age: " + DataHelper.formatDuration(age) +
                      "\n* Slow-start threshold raised to " + _ssthresh + " messages");
        }
    }

    /**
     * <p>Lift {@link #_ssthresh} to {@code target} without lowering it, without
     * clobbering a cut taken under {@code _outboundPacketsLock} while this was
     * computing. Called from the ACK-cadence pin check, which runs outside that lock.
     *
     * @param target the threshold to reach, in messages
     * @since 0.9.72+
     */
    private void raiseSsthreshTo(int target) {
        int current;
        do {
            current = _ssthresh;
            if (current >= target) {return;}
        } while (!SSTHRESH_UPDATER.compareAndSet(this, current, target));
    }

    /**
     * <p>Pure decision: the largest congestion window seen so far, with this
     * sample included.
     *
     * @param peakMsgs the peak as it stands, 0 before the first sample
     * @param windowSize window at this sample, in messages
     * @return the peak to carry forward, in messages
     * @since 0.9.72+
     */
    static int noteWindowPeak(int peakMsgs, int windowSize) {
        return windowSize > peakMsgs ? windowSize : peakMsgs;
    }

    /**
     * <p>Record the congestion window of an ACK-cadence sample, keeping the high
     * water mark.
     * <p>Called wherever {@code stream.sendWindowSize} is sampled, so the peak is
     * the largest window the stream actually held rather than the largest window
     * that happened to be standing when the floor-check timer next ran. The pin
     * ceiling is taken from this number, and a peak read once every
     * {@link #FLOOR_SAMPLE_MS} under-reads a window that grew and was cut back
     * between two samples - which is exactly what a loss event does to it.
     *
     * @param windowMsgs congestion window at this sample, in messages
     * @since 0.9.72+
     */
    void noteWindowHighWater(int windowMsgs) {
        raiseWindowPeak(windowMsgs);
    }

    /**
     * <p>Raise the high-water mark to {@code windowMsgs} if that is higher, without
     * losing a raise from the other caller. The mark only ever grows, so a failed
     * CAS means the winner recorded a value at least as large as the loser's — the
     * retry settles on the next round rather than spinning.
     *
     * @param windowMsgs window at this sample, in messages
     * @return the peak after the raise, in messages
     * @since 0.9.72+
     */
    private int raiseWindowPeak(int windowMsgs) {
        int peak = _windowPeakMsgs;
        int raised = noteWindowPeak(peak, windowMsgs);
        while (!WINDOW_PEAK_UPDATER.compareAndSet(this, peak, raised)) {
            peak = _windowPeakMsgs;
            raised = noteWindowPeak(peak, windowMsgs);
        }
        return raised;
    }

    /**
     * <p>Largest congestion window this connection has held, in messages.
     * <p>Published at close as {@code stream.con.lifetimePeakWindowMsgs}, and the
     * input to the bytes-in-flight figure beside it. Zero until the first ACK
     * sample, which is the honest answer for a stream that never got one.
     *
     * @return peak window in messages, 0 when never sampled
     * @since 0.9.72+
     */
    int getWindowPeakMsgs() {
        return _windowPeakMsgs;
    }

    /**
     * <p>Pure decision: what a window of {@code peakMsgs} messages is worth on the
     * wire, given the message size the two ends negotiated.
     * <p>Every window figure in streaming - the Tuner's ceiling, the per-stream
     * ceiling, the pin detector - counts messages, while the quantity the network
     * carries is bytes. The two only agree at one message size: at the negotiated
     * 1730 B a 512-message window is 885 KB in flight and at the 512 B floor it is
     * 256 KB, so a message-count ceiling is 3.4x tighter in byte terms on the
     * small-message path. Anything that wants to compare a window with a pipe has
     * to convert through the message size first, and this is the one place that
     * conversion is written down.
     *
     * @param peakMsgs window in messages, 0 or less means nothing was measured
     * @param mtuBytes negotiated message size, bytes
     * @return peak bytes in flight, 0 when either input is unusable
     * @since 0.9.72+
     */
    static long bytesInFlight(int peakMsgs, int mtuBytes) {
        if (peakMsgs <= 0 || mtuBytes <= 0) {return 0L;}
        return (long) peakMsgs * mtuBytes;
    }

    /**
     * <p>Pure decision: the window size at or below which this connection counts as
     * pinned at the floor.
     * <p>Half of the connection's own peak window, and never below the absolute
     * fallback ceiling, so a connection that has had a bigger window and lost it is
     * caught at the point it lost it, while one that never grew is still only
     * caught at the floor the loss cut enforces. The peak is the connection's own
     * achievement rather than the Tuner's ceiling on purpose: at the measured
     * ceiling of 5,632 messages, a quarter of it is 1,408, and a stream holding
     * 1,000 messages in flight is pinned at nothing.
     *
     * @param peakMsgs largest window this connection has held, 0 when unmeasured
     * @param absoluteCeilingMsgs fallback ceiling, in messages
     * @param peakPct percent of the peak that still counts as pinned, 1-100
     * @return the ceiling in messages, at least absoluteCeilingMsgs
     * @since 0.9.72+
     */
    static int windowPinCeiling(int peakMsgs, int absoluteCeilingMsgs, int peakPct) {
        if (peakMsgs <= 0) {return absoluteCeilingMsgs;}
        return Math.max(absoluteCeilingMsgs, peakMsgs * peakPct / 100);
    }

    /**
     * <p>Pure decision: the slow-start threshold to leave in force when a pinned
     * window is reported.
     * <p>A pin says the window has sat at or below half of its own peak for
     * {@link #PINNED_WINDOW_MS}. Nothing else in the connection remembers that the
     * path carried that much: after a cut, {@code ssthresh} is the post-cut
     * threshold, and once the window climbs back to it, growth drops to congestion
     * avoidance - one message per round trip. At the measured 1.1s round trip,
     * recovering a 17-message window takes 17 seconds of a 150-second pin, and the
     * next cut lands before the peak is reached, so the connection spends the whole
     * transfer below half of what it has already proven.
     * <p>Raising the threshold to the peak puts the connection back into slow start
     * - roughly a message per ACK, not per round trip - without touching the window
     * itself, so no unacknowledged burst is added to a path that is still losing
     * packets. The peak is the cap: exponential growth is only allowed to a size
     * this connection has demonstrably carried, and the Tuner's slow-start maximum
     * and the per-stream ceiling still bound it.
     *
     * @param currentSsthresh the threshold in force, in messages
     * @param peakMsgs largest window this connection has held, 0 when unmeasured
     * @param ceilingMsgs the per-stream window ceiling, in messages
     * @param maxSlowStartMsgs the Tuner's maximum slow-start window, in messages
     * @return the threshold to use, never below {@code currentSsthresh} and never
     *         above the smallest of the three caps
     * @since 0.9.72+
     */
    static int pinRecoverySsthresh(int currentSsthresh, int peakMsgs, int ceilingMsgs,
                                   int maxSlowStartMsgs) {
        if (peakMsgs <= 0) {return currentSsthresh;}
        int target = Math.min(peakMsgs, Math.min(ceilingMsgs, maxSlowStartMsgs));
        return Math.max(currentSsthresh, target);
    }

    /**
     * <p>Advance the pinned-window tracker for one sample.
     * <p>Pure: it moves a timestamp and decides nothing else. A window above the
     * ceiling clears the tracker, so the recovery edge is visible to the caller;
     * a window at or below it keeps the time the pin began, so the pin's age is
     * measured from the first sample that saw it, not from the last.
     *
     * @param now clock value at the sample
     * @param pinnedSince the tracker as it stands, 0 when not pinned
     * @param windowSize congestion window at this sample, in messages
     * @param ceiling pin threshold, in messages
     * @return the tracker to carry forward: 0 once the window has recovered,
     *         otherwise the clock value the pin began at
     * @since 0.9.72+
     */
    static long noteWindowPinned(long now, long pinnedSince, int windowSize, int ceiling) {
        if (windowSize > ceiling)
            return 0;
        return pinnedSince > 0 ? pinnedSince : now;
    }

    /**
     * <p>Has the congestion window been pinned at the floor long enough to report?
     * <p>Pure. The pin must have a start time: a tracker of 0 means the window
     * is above the ceiling, not that it has been pinned since the epoch.
     *
     * @param pinnedSince clock value the current pin began at, 0 if not pinned
     * @param now clock value at the sample
     * @param requiredMs how long a pin must last before it counts, in ms
     * @return true once the pin has run for requiredMs or longer
     * @since 0.9.72+
     */
    static boolean windowPinnedLongEnough(long pinnedSince, long now, long requiredMs) {
        return pinnedSince > 0 && now - pinnedSince >= requiredMs;
    }

    /**
     * <p>Roll the baseline forward and report the verdict for one closed window.
     * <p>The baseline is only moved by a window that met the floor, or by a
     * long enough run of windows that did not. Letting a single slow window
     * pull the baseline down is what makes a self-referential floor disarm
     * itself: the reference falls to meet the observation and the next window
     * trivially passes.
     *
     * @param now  clock value the window closed at
     * @param bps  goodput measured over the window
     * @since 0.9.71+
     */
    private void evaluateFloor(long now, double bps) {
        // Report first: the verdict must reflect the floor that was in force
        // when the window closed, not one already moved by this same window.
        reportStallState(stallVerdict(now, _lastProgressAt, bps, FLOOR_RATIO, _floorSamples,
                                      _floorBaselineBps, FLOOR_ABSOLUTE_BPS, STALL_GRACE_MS));
        if (bps <= 0) {
            // A quiet window must not drag the baseline to zero and disarm the
            // detector, so only a sample that actually saw bytes updates it.
            return;
        }
        if (_floorBaselineBps <= 0) {
            _floorBaselineBps = bps;
        } else if (bps < Math.min(_floorBaselineBps * FLOOR_RATIO, FLOOR_ABSOLUTE_BPS)) {
            _floorBelowCount++;
            if (_floorBelowCount >= FLOOR_REBASE_WINDOWS) {
                // Sustained: treat as a genuine capacity change and adopt it,
                // rather than reporting THROTTLED forever.
                _floorBaselineBps = bps;
                _floorBelowCount = 0;
            }
        } else {
            _floorBelowCount = 0;
            _floorBaselineBps = updatedBaseline(_floorBaselineBps, bps, FLOOR_EWMA_PERCENT);
        }
        _floorSamples++;
    }
    /**
     * <p>Periodic evaluation of the throughput floor.
     * <p>The ACK path can only reach the floor while bytes are being
     * acknowledged, so a connection that has gone entirely quiet would never
     * be examined and a hard stall would be undetectable from there. This
     * timer closes that gap. It is armed at the first acknowledged progress,
     * so a connection that has never had anything acknowledged does not pay
     * for it — the retransmit machinery already owns that case.
     *
     * @since 0.9.71+
     */
    private class FloorCheckEvent extends SimpleTimer2.TimedEvent {

        /**
         * <p>Bind to the connection's shared timer with a 500ms reschedule
         * threshold, so re-arming within that window of the pending fire is
         * coalesced instead of churning the timer.
         */
        FloorCheckEvent() {
            super(_timer);
            setFuzz(500);
        }

        /** <p>Start the periodic check for a connection that has made progress. */
        void arm() {
            schedule(FLOOR_SAMPLE_MS);
        }

        /**
         * <p>Reschedule on the next sample boundary.
         *
         * @param delay wait in ms until the next evaluation
         */
        void scheduleCheck(long delay) {
            schedule(delay);
        }

        @Override
        public void timeReached() {
            // No sample-count guard here: the hard-stall rule needs no
            // baseline, and bailing out used to stop the chain as well as the
            // verdict, so a connection that stalled before its third goodput
            // window was never examined again.
            if (!_connected.get()) {
                return;
            }
            long now = _context.clock().now();
            reportStallState(stallVerdict(now, _lastProgressAt, 0, FLOOR_RATIO, _floorSamples,
                                          _floorBaselineBps, FLOOR_ABSOLUTE_BPS, STALL_GRACE_MS,
                                          Connection.this.hasOutstandingData()));
            schedule(FLOOR_SAMPLE_MS);
        }
    }

    /**
     * <p>Emit {@code stream.con.stallDetected} and {@code stream.con.throttleDetected}
     * on the rising edge of a verdict.
     *
     * @param verdict the StallState just computed, compared against the last one
     * @since 0.9.71+
     */
    private void reportStallState(StallState verdict) {
        StallState prev = _lastStallState;
        if (verdict == prev) {
            return;
        }
        // CAS, not assign: whoever wins the edge reports it, the loser's
        // verdict is already recorded by the winner.
        if (!_lastStallStateUpdater.compareAndSet(this, prev, verdict)) {
            return;
        }
        switch (verdict) {
            case STALLED:
                _context.statManager().addRateData("stream.con.stallDetected", 1);
                markStalledForRotation();
                // One stream stalling is news; 51 streams to the same peer
                // stalling inside a minute is one event, and 350 of these lines
                // were 17% of everything the router logged during one pool
                // collapse. The edge stays per-stream, so the count is what has
                // to carry the event: the first stall to a destination is
                // written at once and the rest collapse into its tally.
                _log.warnThrottled(stallKey(remoteTag()), stallLine(shortLabel(), STALL_GRACE_MS));
                break;
            case THROTTLED:
                _context.statManager().addRateData("stream.con.throttleDetected", 1);
                if (_log.shouldWarn()) {
                    _log.warn(shortLabel() + " -> Stream throttled, goodput far below the baseline");
                }
                break;
            default:
                break;
        }
    }

    /**
     * <p>The stall entry: which stream, and how long nothing has been acknowledged.
     *
     * @param label the connection label from {@link #shortLabel()}
     * @param graceMs how long a stream may go unacknowledged before it is a stall
     * @return the single-line entry, e.g. {@code From: [ab12cd34] * To:
     *         [ef56gh78] -> Stream stalled, nothing acknowledged for 30s}
     * @since 0.9.72+
     */
    static String stallLine(String label, long graceMs) {
        return label + " -> Stream stalled, nothing acknowledged for " +
               DataHelper.formatDuration(graceMs);
    }

    /**
     * <p>The throttle key for the stall entry: one per remote destination, so a
     * burst of parallel streams to one peer reports once and counts the rest.
     *
     * @param remoteTag the remote peer's truncated hash from {@link #remoteTag()}
     * @return a key that does not vary per occurrence, as {@link Log#warnThrottled}
     *         requires
     * @since 0.9.72+
     */
    static String stallKey(String remoteTag) {
        return "stalled:" + remoteTag;
    }

    /**
     * <p>Publish a stall to the router so outbound tunnel selection can prefer a
     * different path for this destination.
     * <p>Only STALLED marks, not THROTTLED: a slow-but-delivering path is not
     * proven dead, and rotating on it would churn a destination that simply has
     * no better route. A hard stall is unambiguous.
     * <p>The connection is deliberately left open. Egress is chosen per message
     * in the router, so the router can move this stream onto another tunnel
     * without touching it, and the client sees a retransmitted gap rather than
     * an aborted download.
     *
     * @since 0.9.71+
     */
    private void markStalledForRotation() {
        if (publishStallSignal()) {
            // Once per connection. The point is that the tunnel the router prefers
            // from here gets its own full trial, not the remainder of the budget
            // the abandoned path burned; re-anchoring again on every stall would
            // let a stream that keeps stalling never reach the backstop at all.
            _pathReanchoredOn = stuckLifetimeReanchor(_context.clock().now(), _pathReanchoredOn);
        }
    }

    /**
     * <p>Writes the destination's stall mark, without touching this connection's
     * liveness anchor.
     * <p>The hold branch of the liveness backstop needs the rotation signal but not
     * the re-anchor: it is asking for a different path while the give-up budget it
     * was already running is still the clock that ends the hold, and moving the
     * anchor there would hand the replacement path a second full budget on top of
     * the one {@link #STALL_PATH_TRIALS} already gives it.
     * <p>A mark inside the registry's write window is counted as suppressed and the
     * earlier timestamp kept, which is what stops a dozen streams to one destination
     * holding every pair to a permanent rotation; the destination is marked either
     * way, so the caller's own path decision is unchanged.
     *
     * @return true if the destination carries a stall mark; false if it is unknown or
     *         the write threw
     * @since 0.9.72+
     */
    private boolean publishStallSignal() {
        try {
            Hash remote = remoteHash();
            if (remote == null) {return false;}
            boolean written = StallRegistry.markStalled(localHash(), remote,
                                                       _context.clock().now(),
                                                       STALL_MARK_WINDOW_MS);
            _context.statManager().addRateData(written ? STAT_STALL_HOLD_MARK
                                                       : STAT_STALL_HOLD_MARK_SUPPRESSED, 1);
            return true;
        } catch (RuntimeException re) {
            // Never let a telemetry path break a live stream.
            if (_log.shouldWarn()) {
                _log.warn("Could not publish the stall signal for rotation -> Telemetry only: " + re);
            }
            return false;
        }
    }
    /**
     * <p>Tell the router that the outbound path this connect died on is not usable
     * for this destination, so its next send prefers another tunnel.
     * <p>The only other writer of this signal is the retransmit-stall watchdog,
     * and it cannot fire in the SYN phase: it wants {@link #STALL_GRACE_MS} of no
     * forward progress on a connection that has something acknowledged, while a
     * connect gives up on an unacknowledged SYN at 16-22s. Measured on a live
     * router: four resume attempts to one destination, each ending at
     * {@code SYN not acknowledged * Elapsed: 22s}, with no
     * {@code Switching from stalled tunnel} row anywhere in the window - the
     * router handed every attempt the same egress because nothing had told it the
     * first one had failed.
     * <p>Path-level, as the registry is: streaming can name both of its own ends but
     * not the tunnel its message rode, and the router blames the tunnel it has
     * cached for this pair.
     *
     * @since 0.9.72+
     */
    void markEgressUnusable() {
        Destination peer = _remotePeer;
        Hash hash = peer != null ? peer.calculateHash() : null;
        markEgressUnusable(localHash(), hash, _context.clock().now());
        if (hash != null) {
            _context.statManager().addRateData("stream.con.synEgressMarked", 1);
        }
    }

    /**
     * <p>Writes the mark the router reads. Split out, and taking the hashes directly,
     * so the writer-to-consumer contract is testable without a live connection.
     * <p>The mark carries its own {@link #SYN_MARK_TTL_MS}, not the router's full
     * rotation cooldown: one unacknowledged SYN is not the finding a retransmit stall
     * is, and the router's cooldown is a ceiling on how long a mark may stand, never a
     * floor on how long this one stands.
     *
     * @param local this side of the connection, ignored when null - a session torn
     *              down before its destination was known marks a path no send can
     *              match, which is better than marking every local destination
     * @param remote the destination whose path failed, ignored when null - a
     *               connect torn down before its peer was known marks nothing
     * @param now current time in ms
     * @since 0.9.72+
     */
    static void markEgressUnusable(Hash local, Hash remote, long now) {
        if (remote == null) {return;}
        StallRegistry.markStalled(local, remote, now, STALL_MARK_WINDOW_MS, SYN_MARK_TTL_MS);
    }

    /**
     * <p>This connection's own destination hash, or null when the session is gone or
     * has no destination.
     * <p>The other half of the registry key. {@code I2PSession.getMyDestination()}
     * does expose it, contrary to the note that used to justify keying the registry
     * by peer alone; the router reads the same key with the source destination of the
     * message it is selecting a tunnel for, so both halves line up.
     *
     * @return the local destination hash, null when unknown
     * @since 0.9.72+
     */
    private Hash localHash() {
        I2PSession session = _session;
        if (session == null) {return null;}
        Destination local = session.getMyDestination();
        return local != null ? local.calculateHash() : null;
    }

    /**
     * <p>The peer's destination hash, or null while the connection has no peer yet.
     * <p>The other half of the registry key, and the half the stall report ladder is
     * keyed by - so every writer of a stall signal and every reader of that ladder has
     * to take it from the same place, or the ladder never lines up with the mark.
     *
     * @return the remote destination hash, null when unknown
     * @since 0.9.72+
     */
    private Hash remoteHash() {
        Destination peer = getRemotePeer();
        return peer != null ? peer.calculateHash() : null;
    }

    /**
     * <p>How many packets a retransmission timeout resends: at most half the
     * packets in flight (RFC 5681 section 4.3), never more than the retransmit
     * cap, and at least one so a lone lost packet is not skipped.
     *
     * @param inFlight unacked packets in the window, &gt;= 1
     * @param maxRtx the retransmit cap, &gt;= 1
     * @return how many of the oldest in-flight packets to resend
     * @since 0.9.72+
     */
    static int retransmitCount(int inFlight, int maxRtx) {
        return Math.max(1, Math.min(maxRtx, inFlight / 2));
    }

    /**
     * <p>Pure decision: the cap on one retransmission pass, given what this
     * connection has outstanding.
     * <p>The configured cap is a router-wide number, driven by the Tuner from the
     * aggregate {@code stream.rtt}, and the console describes it as the count before
     * a stream is dropped — so it is steered like a give-up budget while the code
     * uses it as a burst size. On a live router measured 2026-12-21 it sat at 128 and
     * a stalled stream with 389 packets in flight retransmitted 128 of them, about
     * 218 KB, every timer, into a path already dropping packets: congestion the
     * router inflicted on itself from the same loop that had raised the resend delay
     * to slow retransmission down.
     * <p>A quarter of what is outstanding bounds the burst by this connection's own
     * window instead. The floor is 8, the same minimum
     * {@link #setMaxRetransmissions(int)} applies, so a narrow window still gets a
     * pass worth sending.
     *
     * @param inFlight unacked packets in the window
     * @param configuredCap the configured retransmit cap, from {@code getMaxRtx()}
     * @return the cap for this pass, at least 1
     * @since 0.9.72+
     */
    static int retransmitPassCap(int inFlight, int configuredCap) {
        if (inFlight <= 0) {return 1;}
        return Math.min(configuredCap, Math.max(8, inFlight / 4));
    }

    /**
     * <p>Pure decision: does this retransmit pass cut the congestion window and the
     * slow-start threshold at all?
     * <p>A cut is a congestion response, and a connection that has never had a
     * packet acknowledged has no congestion measured: it has not completed a
     * round trip, its window is still the configured initial value, and its
     * bandwidth estimate is empty. Cutting it because a SYN went unacked throws
     * away a ramp that has not started, and the strike it records makes the
     * first real data loss cut one tier harder than the loss profile intends —
     * a connect that retried once opens in the 3/4 tier instead of the 7/8 one.
     * An unacked SYN is a path or peer problem, bounded by
     * {@link #getMaxSynSends()} and answered by rotating to a fresh outbound
     * tunnel, not by shrinking a window nothing is using yet.
     * <p>Every pass cuts once the connection has carried data. The rule used to be
     * {@code sendsSoFar <= 2} as well, to discount a tail loss probe that re-sends
     * the head of line and bumps the send count - but the count does not say which
     * of its sends were probes, so after one probe the window was never cut again.
     * A stream stuck on one unacknowledged packet kept its pre-loss window through
     * 90-310 resends (measured live on 2026-12-06: p90 90, max 310, 294 events at
     * ten or more), and the strike that drives the graduated 7/8 -&gt; 3/4 -&gt; 1/2
     * backoff was never recorded, so the next real loss cut one tier too gently. A
     * retransmit timeout is the congestion signal; the probe that preceded it is
     * not a second one, and the graduated window is what escalates a packet that
     * keeps timing out.
     *
     * @param hasForwardProgress true once any packet has been acknowledged on the
     *                           connection (Connection._highestAckedThrough &gt;= 0)
     * @return true if the window and the slow-start threshold should be cut
     * @since 0.9.72+
     */
    static boolean cutsWindowOnLoss(boolean hasForwardProgress) {
        return hasForwardProgress;
    }

    /**
     * <p>Floor for {@link #nackTrustFlightMs(long)}, in ms: a NACK about a packet
     * sent less than this ago cannot have been provoked by that send on any path
     * this network routes.
     * @since 0.9.72+
     */
    static final long NACK_TRUST_FLIGHT_MIN_MS = 500;

    /**
     * <p>The least time a packet must have been in flight before a NACK naming it
     * counts as loss evidence and earns a fast retransmit.
     * <p>A NACK is only evidence about a packet that has had time to reach the
     * peer and come back as a complaint, so the honest floor is one way: half
     * the smoothed RTT. Anything larger is a guess about a stale NACK describing
     * an earlier send, and a guess large enough to be safe is large enough to
     * switch fast recovery off outright — the floor here until now was
     * {@code max(4000, RTT)}, while a peer NACKs a hole about one RTT after the
     * send. On I2P's 1-2 s paths the NACK therefore always arrived too early to
     * count: fast retransmit never once fired on a live stream, the duplicate-ACK
     * congestion stat recorded no events in a running router's whole lifetime,
     * and every head-of-line loss escalated to a retransmit-timeout pass that
     * cut the window.
     * <p>The floor keeps an unmeasured connection (initial RTT 2 s) honest and
     * stops a sub-second path from resending on a NACK that was already in the
     * fabric when the packet went out.
     *
     * @param rttMs the connection's smoothed RTT in ms; &lt;= 0 means unmeasured
     * @return the least flight time in ms before a NACK triggers a fast resend
     * @since 0.9.72+
     */
    static long nackTrustFlightMs(long rttMs) {
        if (rttMs <= 0) {
            return NACK_TRUST_FLIGHT_MIN_MS;
        }
        return Math.max(rttMs / 2, NACK_TRUST_FLIGHT_MIN_MS);
    }

    /**
     * <p>Pure decision: is a NACK naming this packet trusted as loss evidence, so
     * that it should earn a fast retransmit?
     * <p>See {@link #nackTrustFlightMs(long)} for why the trust test is one way
     * and not a fixed delay. A packet that has never been sent has no flight
     * time and is never trusted.
     *
     * @param flightMs how long the packet has been in flight since its last
     *                 send, or a negative value if it was never sent
     * @param rttMs the connection's smoothed RTT in ms; &lt;= 0 means unmeasured
     * @return true if the NACK describes a send the peer has had time to see
     * @since 0.9.72+
     */
    static boolean nackIsLossEvidence(long flightMs, long rttMs) {
        return flightMs >= 0 && flightMs >= nackTrustFlightMs(rttMs);
    }

    /**
     * <p>Pure decision: how long to wait before retransmitting a packet whose NACK
     * storm was declined.
     * <p>A decline says only that this NACK may describe an earlier send of the
     * packet rather than the one in flight — it is not evidence that the packet
     * arrived. Leaving the packet to the connection's RTO makes a wrong decline cost
     * a full timer: on a live router measured 2026-12-21 the ratio was 5,846
     * declines a minute against 263 fast retransmits, and one packet NACKed 47 times
     * sat on the head of a 389 packet window for 90s while the reverse path proved
     * alive. Arming the packet's own resend for the moment the NACK does describe
     * the send in flight bounds the cost of a decline at the trust floor instead of
     * a 1-10s timer.
     * <p>A packet that has never gone out is not re-sent either: {@link PacketQueue}
     * still holds it and its first write is what the peer is waiting for, so
     * arming a resend for it would send it twice.
     *
     * @param flightMs how long the packet has been in flight since its last send,
     *                 or a negative value if it was never sent
     * @param rttMs the connection's smoothed RTT in ms; &lt;= 0 means unmeasured
     * @return the delay in ms before the retransmit fires, or -1 when nothing
     *         should be armed
     * @since 0.9.72+
     */
    static long nackDeclineWaitMs(long flightMs, long rttMs) {
        if (flightMs < 0) {return -1;}
        long wait = nackTrustFlightMs(rttMs) - flightMs;
        return wait > 0 ? wait : 0;
    }

    /**
     * <p>Graduated congestion response: the window is cut by an amount that
     * scales with the number of CONSECUTIVE loss events since the last
     * recovery, so a single failed packet does not collapse the connection
     * while persistent loss still backs off.
     * <p>The 0.9.71+ profile ("ramp fast, decline slowly") makes every tier
     * gentler than the classic halves/quarters — a first strike cuts only
     * 1/8, a second another 1/4, and persistent loss settles at half — so a
     * single loss event on a high-BDP connection does not undo an RTT of
     * window growth, while genuinely congested paths still concede capacity.
     *
     * @param strikes consecutive loss events (&gt;= 1) since the last recovery
     * @param wsize current window size
     * @return new window size, floored at 4 (never below a usable minimum)
     * @since 0.9.71+
     */
    static int graduatedLossWindow(int strikes, int wsize) {
        if (strikes <= 1) {
            return Math.max(4, wsize * 7 / 8);
        } else if (strikes == 2) {
            return Math.max(4, wsize * 3 / 4);
        } else {
            return Math.max(4, wsize / 2);
        }
    }

    /**
     * <p>May this loss event cut the window at all?
     * <p>A cut is a claim about the capacity of the path, and it is only worth
     * restating once the connection has proved the higher rate again. On a path that
     * loses roughly one packet per round trip - the measured case, 8-13.6% of data
     * sends retransmitted - an RTO fires every round trip, and with the graduated cut
     * at its persistent tier the window loses half of itself per RTT while slow start
     * adds only about a third of it. The equilibrium of those two rates is the cut
     * floor of 4 messages, which is what held a bulk transfer at 40 KB/s on a path that
     * had demonstrably carried 80. Requiring the window to regrow past the level of the
     * previous cut removes the multiplicative term: the connection concedes once per
     * proven-over-capacity episode instead of once per round trip.
     * <p>This is the same "once per window" rule the fast-retransmit path already
     * applies through {@link #cutsWindowOncePerWindow(boolean, long, long)}, expressed
     * against the window rather than the sequence numbers, because the RTO pass has no
     * packet sequence number to compare and re-arms its own congestion mark on every
     * pass.
     *
     * @param wsize the window in force now, in messages
     * @param lastCutWindow the window in force at the previous cut, or 0 when no cut
     *                      is outstanding
     * @return true when a cut would give up capacity that has not been re-earned
     * @since 0.9.72+
     */
    static boolean mayCutWindowOnLoss(int wsize, int lastCutWindow) {
        return lastCutWindow <= 0 || wsize > lastCutWindow;
    }

    /**
     * <p>Slow-start threshold for a graduated loss response: never below the
     * graduated window (so the connection can regrow to at least its post-cut
     * capacity) and never below the bandwidth-derived estimate.
     *
     * @param strikes consecutive loss events since the last recovery
     * @param wsize current window size
     * @param bwBasedSsthresh the bandwidth-estimate-derived threshold (&gt;= 1)
     * @return slow-start threshold, floored at 1
     */
    static int graduatedLossSsthresh(int strikes, int wsize, int bwBasedSsthresh) {
        return Math.max(graduatedLossWindow(strikes, wsize), Math.max(bwBasedSsthresh, 1));
    }

    /**
     * <p>Slow-start threshold to leave behind after a loss cut: a high-water mark,
     * not a second cut.
     * <p>The window has already conceded capacity through
     * {@link #graduatedLossWindow(int, int)}. Setting the threshold equal to
     * that cut — which is what {@link #graduatedLossSsthresh(int, int, int)}
     * alone gives whenever the bandwidth anchor is low — leaves the connection
     * in congestion avoidance from its own floor, climbing one packet per RTT,
     * and the bandwidth anchor cannot rescue it because that estimate is
     * measured from ACK arrivals, which fall precisely because the window is
     * small: the self-reinforcing low-window lock the anchor's own javadoc
     * describes. Flooring the threshold at the window held before the cut lets
     * the connection slow-start back to the size it had and no further. The
     * floor is not fixed — the pre-cut window is itself already reduced by
     * every earlier cut — so sustained loss still walks the threshold down.
     *
     * @param strikes consecutive loss events (&gt;= 1) since the last recovery
     * @param wsize the window size before this cut
     * @param bwBasedSsthresh the bandwidth-estimate-derived anchor (&gt;= 1);
     *                        kept when it is the larger of the two
     * @return the threshold, never below the pre-cut window and never below the
     *         graduated window or the anchor
     * @since 0.9.72+
     */
    static int lossRecoverySsthresh(int strikes, int wsize, int bwBasedSsthresh) {
        return Math.max(wsize, graduatedLossSsthresh(strikes, wsize, bwBasedSsthresh));
    }

    /**
     * <p>Pure decision: does this retransmit cut the send window only because the
     * last cut has already been acknowledged?
     * <p>A retransmit that proves nothing new should not cut twice. The guard is an
     * ACK since the last cut plus a sequence number past the highest unacked at that
     * cut, which is what "once per window" means in the caller.
     *
     * @param ackSinceCongestion an ACK has arrived since the last window cut
     * @param seqNum sequence number of the packet being resent
     * @param lastHighestUnacked highest unacked sequence number at the last cut
     * @return true when this retransmit is entitled to cut the window
     * @since 0.9.72+
     */
    static boolean cutsWindowOncePerWindow(boolean ackSinceCongestion, long seqNum,
                                           long lastHighestUnacked) {
        return ackSinceCongestion && seqNum > lastHighestUnacked;
    }

    /**
     * <p>Pure decision: is this retransmit about to cut the send window, so that the
     * window it cuts from is worth recording?
     * <p>{@code stream.con.windowSizeAtCongestion} is the Tuner's answer to "is any
     * stream anywhere near the ceiling you are about to lower", and a retransmit is
     * the only moment that is known. Both cut paths in
     * {@code ResendPacketEvent.retransmit()} should have written it and only one did,
     * so a congestion episode that arrived as a choke - the peer asked for a delay and
     * the window went to 1 - left no sample at all. Measured live the stat carried 7
     * events in a minute, and a minute with none reads NaN, which the gate falls back
     * on as "no evidence".
     * <p>The choke path is unconditional: it cuts the window every time it runs, so
     * there is no once-per-window guard for it to respect.
     *
     * @param choked the peer has us choked and the window is going to 1
     * @param ackSinceCongestion an ACK has arrived since the last window cut
     * @param seqNum sequence number of the packet being resent
     * @param lastHighestUnacked highest unacked sequence number at the last cut
     * @return true when the window in force right now is about to be cut
     * @since 0.9.72+
     */
    static boolean recordsWindowCut(boolean choked, boolean ackSinceCongestion, long seqNum,
                                    long lastHighestUnacked) {
        return choked || cutsWindowOncePerWindow(ackSinceCongestion, seqNum, lastHighestUnacked);
    }

    /**
     * <p>The bandwidth-derived slow-start threshold anchor: the packets the pipe
     * can hold, estimated as measured bandwidth times the effective RTT times
     * the growth factor, floored at the given minimum.
     * <p>The effective RTT is floored at {@link #SS_THRESH_BW_ANCHOR_MIN_RTT}
     * (1s): a raw sub-second min-RTT would otherwise shrink the anchor below
     * the classic fast-retransmit floor (16 packets) on a healthy path, and
     * once the window is pinned there the low ACK rate lowers the measured
     * bandwidth, confirming the low anchor — a self-reinforcing ~10KB/s lock.
     *
     * @param bwEstPacketsPerMs measured bandwidth in packets/ms (&gt;= 0)
     * @param minRttMs the connection's raw min-RTT in ms (&gt;= 0)
     * @param factor growth factor applied to the BDP estimate (&gt;= 1)
     * @param floor minimum anchor in packets (&gt;= 1)
     * @return anchor in packets, never below {@code floor}
     */
    static int bandwidthSsthreshAnchor(float bwEstPacketsPerMs, int minRttMs, int factor, int floor) {
        // A min-RTT that has never been measured is Integer.MAX_VALUE, not zero, so a
        // plain max() against the floor passes it straight through and computes the BDP
        // against 24 days of round trip. Substitute the floor instead: the sentinel and
        // anything implausibly long say the same thing, which is "not measured".
        int sanitised = (minRttMs > 0 && minRttMs <= MAX_PLAUSIBLE_MIN_RTT_MS)
            ? minRttMs : 0;
        int effRttMs = Math.max(sanitised, SS_THRESH_BW_ANCHOR_MIN_RTT);
        return Math.max(Math.round(bwEstPacketsPerMs * effRttMs * factor), floor);
    }


    /**
     * <p>Whether a congestion episode's lost window has been fully recovered.
     * <p>Recovery is declared once the ACK stream has passed the congestion
     * mark <em>and</em> no retransmits remain outstanding. The window itself
     * need not be empty: a pipe dribbling data must not stay locked in the
     * graduated tiers merely because it never fully drains. Requiring zero
     * outstanding retransmits still guards against a stale ACK claiming
     * recovery on a NACK path before the paced resends have cleared.
     *
     * @param hadCongestionMark true when a congestion cut has ever occurred
     * @param ackThrough highest contiguously-acked sequence number
     * @param lastCongestionHighestUnacked highest unacked sequence number at
     *                                     the cut, -1 if none
     * @param activeResends retransmits still awaiting their ACK
     * @return true when the lost window has been recovered
     * @since 0.9.71+
     */
    static boolean lossEpisodeRecovered(boolean hadCongestionMark, long ackThrough,
                                        long lastCongestionHighestUnacked, int activeResends) {
        return hadCongestionMark && ackThrough > lastCongestionHighestUnacked && activeResends == 0;
    }

    /**
     * <p>Strike decay: a loss strike is forgiven once the path has gone
     * {@link #STRIKE_DECAY_RTTS} smoothed round trips without conceding capacity
     * again, floored at {@link #STRIKE_DECAY_MIN_MS}, rolling the graduated backoff
     * back down toward the gentle tier. One-off losses are normal
     * on I2P, and keying the decay to elapsed time rather than ACK count means a
     * stale lone strike cannot keep the window depressed forever.
     * <p>The interval is several round trips, not one, because one round trip is
     * exactly the cadence at which a lossy path loses: the measured bulk transfer
     * retransmitted 8-13.6% of its data sends, so an RTO fires about every round
     * trip and a decay keyed to a single RTT forgave each strike just before the
     * next one landed. The strike count then never rose above 1, the graduated
     * response never left its gentlest 1/8 tier, and nothing distinguished a path
     * that lost one packet from a path that kept running over its own capacity -
     * which is the distinction the graduated tiers exist to make.
     *
     * <p>Pure and side-effect free for unit testing; call sites apply the result
     * and refresh {@code _lastLossStrikeTime} under {@code _outboundPacketsLock}.
     *
     * @param strikes current consecutive-loss count (&gt;= 0)
     * @param lastLossTime wall-clock ms of the most recent strike (&lt;= 0 if none)
     * @param now wall-clock ms to compare the elapsed interval against
     * @param smoothedRtt the connection's smoothed RTT in ms (&gt;= 0)
     * @return strikes - 1 when at least max(smoothedRtt * {@link #STRIKE_DECAY_RTTS},
     *         {@link #STRIKE_DECAY_MIN_MS}) ms have elapsed since the last strike,
     *         otherwise the current count; never below 0
     * @since 0.9.71+
     */
    static int decayLossStrikes(int strikes, long lastLossTime, long now, long smoothedRtt) {
        if (strikes <= 0)
            return 0;
        long minDecayInterval = strikeDecayIntervalMs(smoothedRtt);
        if (lastLossTime > 0 && now - lastLossTime >= minDecayInterval)
            return Math.max(0, strikes - 1);
        return Math.max(0, strikes);
    }

    /**
     * <p>Round trips of quiet the path must buy before one loss strike is forgiven.
     *
     * @since 0.9.72+
     */
    static final int STRIKE_DECAY_RTTS = 4;

    /**
     * <p>Floor on the strike-decay interval, so a fast path does not forgive a strike
     * in a fraction of a second and the graduated ladder stays reachable.
     *
     * @since 0.9.72+
     */
    static final long STRIKE_DECAY_MIN_MS = 5000L;

    /**
     * <p>Pure helper: how long a path must go without conceding capacity before a
     * strike is forgiven - {@link #STRIKE_DECAY_RTTS} smoothed round trips, floored at
     * {@link #STRIKE_DECAY_MIN_MS}. The floor matters on the fast paths, the multiple
     * on the slow ones: at a measured 1.1s round trip the old single-RTT interval was
     * 1.1s, shorter than the gap between two losses on a path that loses every round
     * trip, so the strike count could not accumulate.
     *
     * @param smoothedRtt the connection's smoothed RTT in ms (&gt;= 0)
     * @return the decay interval in ms, never below {@link #STRIKE_DECAY_MIN_MS}
     * @since 0.9.72+
     */
    static long strikeDecayIntervalMs(long smoothedRtt) {
        long rtt = Math.max(smoothedRtt, 0);
        // A never-measured RTT is the 24-day sentinel, not a measurement; treat
        // anything implausibly long as unmeasured and use the floor.
        if (rtt > MAX_PLAUSIBLE_MIN_RTT_MS)
            rtt = 0;
        return Math.max(rtt * STRIKE_DECAY_RTTS, STRIKE_DECAY_MIN_MS);
    }

    /**
     * <p>What the liveness backstop measures its give-up budget from.
     * <p>A stalled connection is handed a different outbound tunnel and the packet
     * that stalled is retransmitted out of that one. Measured from the packet's
     * creation, the trial the new path gets is whatever was left when the old one
     * was abandoned: read live on 2026-11-25, a stream that stalled 30s into the
     * 90s give-up window had 60s left for a tunnel that had not yet carried a
     * single byte, and one that stalled late had almost none. Anchor at the
     * hand-over instead, so each path is tried for the budget it is being given.
     *
     * @param createdOn creation time of the oldest unacked packet, in ms since
     *                  epoch, or &lt;= 0 if unknown
     * @param reanchoredOn when this connection was handed a new tunnel, or 0 if it
     *                     never was
     * @return the later of the two, so a connection that never rotated keeps the
     *         creation-anchored deadline it has always had
     * @since 0.9.72+
     */
    static long stuckLifetimeAnchor(long createdOn, long reanchoredOn) {
        return reanchoredOn > createdOn ? reanchoredOn : createdOn;
    }

    /**
     * <p>Pure decision: the clock value a connection should record for the hand-over
     * that moves its liveness anchor.
     * <p>The first stall only, so the backstop can be postponed exactly once. A
     * stream that stalls repeatedly on each new path in turn would otherwise move
     * its own deadline forward forever and never be closed, which is the failure
     * mode the backstop exists to bound.
     *
     * @param now current time in ms since epoch
     * @param already the hand-over already recorded, or 0 if there is none
     * @return {@code now} if no hand-over has been recorded yet, otherwise the one
     *         already recorded
     * @since 0.9.72+
     */
    static long stuckLifetimeReanchor(long now, long already) {
        return already != 0 ? already : now;
    }

    /**
     * <p>Pure decision: does a stream closed by the liveness backstop still owe the
     * router a stall signal for tunnel rotation?
     * <p>The goodput-floor watchdog publishes one when it declares a hard stall, and
     * it arms only once the connection has had something acknowledged
     * ({@link #shouldArmFloorCheck(long)}), so a stream that dies before its first
     * ACK has never published one. Closing it without publishing leaves the router
     * free to build the next stream to that destination on the same path that
     * killed this one.
     *
     * @param reanchoredOn the hand-over recorded by {@link #markStalledForRotation()},
     *                     or 0 if this connection never published one
     * @return true to publish the signal as the connection is closed
     * @since 0.9.72+
     */
    static boolean publishStallOnGiveUp(long reanchoredOn) {
        return reanchoredOn == 0;
    }

    /**
     * <p>Pure decision: does this pass of a held send-stall owe the router a fresh
     * rotation mark?
     * <p>The hold branch runs on every retransmit firing of a stalled stream, and the
     * mark it would write is read by the router's per-pair tunnel cache, which acts on
     * it by switching the pair to another tunnel. Re-raising the mark after that
     * switch condemns the tunnel the switch just chose - measured on a live router as
     * 33 stall switches for one destination in 19 minutes, the stream's packets split
     * across both paths. One mark per stall episode is the whole signal, so the mark
     * is written when no mark has been written yet, or when the current run of
     * retransmit firings without forward ACK progress began after the last one.
     *
     * @param stallEpisodeStartMs when the current run of retransmit firings without
     *                            forward ACK progress began
     *                            ({@code Connection._retransmitStallSince}), or 0 when
     *                            no such run is recorded
     * @param publishedOnMs when this connection last published from the hold path, or
     *                      0 if it never has
     * @return true to publish the mark on this pass
     * @since 0.9.72+
     */
    static boolean publishStallOnHold(long stallEpisodeStartMs, long publishedOnMs) {
        return publishedOnMs <= 0 || stallEpisodeStartMs > publishedOnMs;
    }

    /**
     * <p>Pure decision: has a held send-stall used up the replacement path it was
     * held for?
     * <p>A hold is not a licence to retransmit forever: it is waiting for the router
     * to move the stream onto another outbound tunnel, and that trial is bounded by
     * the same give-up budget the stall itself was measured against. The hold begins
     * the moment the budget is first spent, so the budget times
     * {@link #STALL_PATH_TRIALS} measured from the same anchor is the instant the
     * replacement has been tried for a full budget and the stream is still stuck -
     * at which point the destination, not the path, is the problem, and the
     * application is better served by a closed stream it can retry than by a zombie
     * it cannot.
     * <p>Exact-inequality comparison, as elsewhere in the backstop: a stream on the
     * boundary is still inside its trial.
     *
     * @param stallBudgetMs the wall-clock budget for one unacked packet, as for
     *                      {@link #stuckLifetimeExceeded(long, long, long)};
     *                      {@code <= 0} disables the check
     * @param now current time in ms since epoch
     * @param anchor what the stall budget is measured from, as for
     *               {@link #stuckLifetimeAnchor(long, long)}; {@code <= 0} if unknown
     * @param trials how many paths the stream is tried on, {@link #STALL_PATH_TRIALS}
     * @return true to close the stream even though the peer is still answering
     * @since 0.9.72+
     */
    static boolean stallHoldSpent(long stallBudgetMs, long now, long anchor, int trials) {
        if (stallBudgetMs <= 0 || anchor <= 0 || trials < 1)
            return false;
        return now - anchor > stallBudgetMs * trials;
    }

    /**
     * <p>Pure predicate: has the oldest unacked packet been in flight beyond the
     * worst-case retransmit budget, measured from the anchor the caller supplies?
     * <p>The worst case is one transmission per RTO for the full per-packet
     * retransmit budget, which the caller computes from the configured
     * {@code maxResends * maxRto} before calling. Anchoring the budget at
     * the packet's creation (instead of its last transmission) gives a fixed
     * wall-clock deadline that retransmission activity cannot extend: an
     * established connection in resume mode keeps retransmitting a
     * budget-exhausted head-of-line packet every RTO (refreshing its last send
     * time) precisely so it can surge forward when the path clears, and that
     * deadline must still hold so a genuinely dead path is closed rather than
     * retried forever. An exact-inequality comparison keeps a live path on the
     * budget boundary from being killed.
     *
     * @param budgetMs the worst-case in-flight budget in ms, computed by the
     * caller as the retransmit budget times the maximum single
     * retransmit timeout; {@code <= 0} disables the check
     * @param now current time in ms since epoch
     * @param createdOn the anchor to measure from, in ms since epoch: the creation
     * time of the oldest packet
     * ({@link net.i2p.client.streaming.impl.PacketLocal#getCreatedOn}), or the later
     * path hand-over from {@link #stuckLifetimeAnchor(long, long)}; &lt;= 0 if unknown
     * @return true if the packet has been in flight beyond the budget and
     * recovery is presumed dead
     * @since 0.9.71+
     */
    static boolean stuckLifetimeExceeded(long budgetMs, long now, long createdOn) {
        if (budgetMs <= 0 || createdOn <= 0)
            return false;
        return now - createdOn > budgetMs;
    }

    /**
     * <p>Pure decision: is a send-side stall enough on its own to close the
     * connection, or is the remote still proving the session alive?
     * <p>A stalled head-of-line packet says only that one direction is broken.
     * Measured on a live router over 48 minutes of an IRC session: all 20 stall
     * episodes kept receiving from the peer - 13 lines arrived inside one 120s
     * episode - and 388 of 394 episodes ended with no disconnect at all. The
     * force-disconnect was what turned a recoverable stall into a dropped session,
     * so a stall closes the connection only once the remote has also gone silent
     * for the full inactivity window; a stream the peer is still talking to is left
     * to retransmit. The hold that decision opens is bounded separately, by
     * {@link #stallHoldSpent(long, long, long, int)} - this predicate answers only
     * what the peer's own behaviour proves, not how long the recovery may take.
     * <p>A remote that has never sent a packet is not a live peer: treating "nothing
     * received yet" as alive would make the backstop unreachable.
     *
     * @param stallBudgetMs the wall-clock budget for one unacked packet, as for
     *                      {@link #stuckLifetimeExceeded(long, long, long)};
     *                      {@code <= 0} disables the check
     * @param now current time in ms since epoch
     * @param anchor what the stall budget is measured from, as for
     *               {@link #stuckLifetimeAnchor(long, long)}; {@code <= 0} if unknown
     * @param lastReceivedOn when the remote last sent us anything, in ms since epoch,
     *                       or {@code <= 0} if it never has
     * @param inactivityWindow the remote-silence window, from
     *                         {@link #effectiveSilenceWindowMs(int, int, long)}
     * @return true to close the connection on the stall; false to hold it open and
     *         keep retransmitting
     * @since 0.9.72+
     */
    static boolean sendStallIsFatal(long stallBudgetMs, long now, long anchor,
                                    long lastReceivedOn, int inactivityWindow) {
        if (!stuckLifetimeExceeded(stallBudgetMs, now, anchor))
            return false;
        return lastReceivedOn <= 0 ||
               remoteSilentTooLong(lastReceivedOn, inactivityWindow, now);
    }

    /**
     * <p>Pure predicate: has the remote sent nothing at all for a full inactivity
     * window, while unacked packets are still in flight?
     * <p>An ACK (or a data packet) is emitted by a live remote on receipt within
     * the ack window, so a connection that has unacked in-flight packets AND has
     * received zero bytes for the configured inactivity timeout can no longer be
     * making progress in either direction: either our sends are not arriving
     * (dead outbound leg) or the remote is gone. Holding such a connection longer
     * cannot resume it — per the protocol the remote's own inactivity timer
     * (default 120s, {@code i2p.streaming.inactivityTimeout}) has already closed
     * it, and its close is lost on the dead path back. This gives an established
     * connection in resume mode — which otherwise retransmits a budget-exhausted
     * head-of-line packet every RTO until the creation-anchored backstop
     * ({@link #stuckLifetimeExceeded(long, long, long)}, default
     * {@code i2p.streaming.stallGiveupMs} = 90s) fires — a tighter wall-clock deadline so the
     * application gets EOF within ~one inactivity window instead of hanging on a
     * zombie stream it can never resume.
     * <p>Anchoring at the last RECEIVED packet (not the last send) is deliberate:
     * resume mode refreshes the last send time on every retransmit, so a
     * last-send-anchored check would defer forever. A receive-anchored check only
     * fires when the remote has truly gone silent; a healthy path that
     * acknowledges our data — even slowly — resets {@code lastReceivedOn} and
     * never hits this bound. An exact-inequality comparison keeps a connection on
     * the boundary alive.
     *
     * @param lastReceivedOn timestamp of the last packet received from the remote,
     *                       in ms since epoch (Connection#packetReceived()), or
     *                       &lt;= 0 if nothing has ever been received (connect phase,
     *                       which is bounded separately by the SYN give-up budget)
     * @param inactivityTimeout configured inactivity timeout in ms (&gt; 0)
     * @param now current time in ms since epoch
     * @return true if the remote has been silent for the full inactivity window
     *         while unacked packets are in flight
     * @since 0.9.71+
     */
    static boolean remoteSilentTooLong(long lastReceivedOn, int inactivityTimeout, long now) {
        if (lastReceivedOn <= 0 || inactivityTimeout <= 0)
            return false;
        return now - lastReceivedOn > inactivityTimeout;
    }

    /**
     * <p>Floor for the remote-silence bound ({@link #remoteSilentTooLong(long, int, long)})
     * when no positive inactivity window is configured: the protocol's default
     * inactivity window (120s). A connection must never be held past this on a
     * dead path just because an options object carries a non-positive timeout.
     */
    static final int REMOTE_SILENT_FALLBACK_MS = 120000;

    /**
     * <p>Effective inactivity window for the remote-silence bound.
     * <p>The predicate requires a positive window and is silently disarmed by a
     * {@code <= 0} configured timeout, which would leave a dead path hanging
     * until the creation-anchored backstop
     * ({@link #stuckLifetimeExceeded(long, long, long)}) — by default 90s
     * resends * maxRTO ≈ 6 min. Floor the window at the protocol default (120s)
     * so a zombie stream still dies within ~one inactivity window; the bound is
     * deliberately never tightened below that.
     *
     * @param configured the connection's configured inactivity timeout in ms
     * @param fallbackMs the floor to use when the configured window is not positive
     * @return {@code configured} if {@code configured > 0}, else {@code fallbackMs}
     * @since 0.9.71+
     */
    static int effectiveInactivityTimeout(int configured, int fallbackMs) {
        return configured > 0 ? configured : fallbackMs;
    }

    /**
     * <p>Ceiling for the per-path raise of the remote-silence window: the ceiling the
     * Tuner itself puts on <code>i2p.streaming.inactivityTimeout</code>, so a
     * path's own evidence can never out-patience the operator's bound on the
     * parameter.
     *
     * @since 0.9.72+
     */
    static final int MAX_SILENCE_WINDOW_MS = 600_000;

    /**
     * <p>Pure decision: the shortest remote-silence window that does not end a stream
     * while the recovery it is holding for is still in flight.
     * <p>The hold's terminal bound is the remote going silent for one inactivity
     * window, and the recovery it waits for is bounded by
     * {@link #HOL_DEADLINE_MS}. Those two numbers were the same: the Tuner parks
     * the parameter at its 120s floor and the deadline is 120s, so the clock that
     * ends the hold lands at the same instant as the clock that says the recovery
     * failed - with nothing left for the round trip and the retransmitted window
     * the recovery itself needs. Measured on a live router on 2026-12-06: RTT
     * 591ms and 1.55s to emit one window, so the recovery envelope ran about 2.2s
     * past the deadline the hold was sized on.
     * <p>One-way: this is a floor, never a ceiling, and it is bounded by
     * {@link #MAX_SILENCE_WINDOW_MS} so a pathological sample cannot hold a stream
     * open indefinitely.
     *
     * @param holDeadlineMs the head-of-line bound, {@link #HOL_DEADLINE_MS};
     *                      &lt;= 0 disables the bound and yields no floor
     * @param rttMs the connection's smoothed RTT in ms; &lt;= 0 counts as no
     *              round-trip evidence and adds nothing
     * @param emissionMs the time to emit one congestion window, from
     *                   {@code Connection.pacingEmissionMs(int, int, long)};
     *                   &lt;= 0 adds nothing
     * @return the floor in ms, 0 when there is nothing to size one from
     * @since 0.9.72+
     */
    static long silenceRecoveryFloorMs(long holDeadlineMs, int rttMs, long emissionMs) {
        if (holDeadlineMs <= 0) {return 0;}
        long floor = holDeadlineMs + Math.max(0, rttMs) + Math.max(0, emissionMs);
        return Math.min(floor, MAX_SILENCE_WINDOW_MS);
    }

    /**
     * <p>Pure decision: the remote-silence window in force, the configured one raised
     * when it lands inside the recovery it is meant to wait for.
     * <p>The configured window is never lowered: an operator or Tuner value above
     * the floor is the answer, and a {@code <= 0} configured value falls back to
     * {@link #effectiveInactivityTimeout(int, int)} as before.
     *
     * @param configured the connection's configured inactivity timeout in ms
     * @param fallbackMs the floor for a non-positive configured value
     * @param floorMs the recovery floor, from
     *                {@link #silenceRecoveryFloorMs(long, int, long)}; &lt;= 0
     *                leaves the configured window alone
     * @return the window in force, in ms
     * @since 0.9.72+
     */
    static int effectiveSilenceWindowMs(int configured, int fallbackMs, long floorMs) {
        return (int) Math.max(effectiveInactivityTimeout(configured, fallbackMs),
                              Math.min(floorMs, MAX_SILENCE_WINDOW_MS));
    }

    /**
     * <p>The remote-silence window in force for this connection, sized by this path's
     * own round trip and window emission time.
     *
     * @return the window in ms, always positive
     */
    private int silenceWindowMs() {
        return effectiveSilenceWindowMs(_options.getInactivityTimeout(), REMOTE_SILENT_FALLBACK_MS,
                                        silenceRecoveryFloorMs(HOL_DEADLINE_MS, _options.getRTT(),
                                                               _options.getPacingEmissionMs()));
    }

    /**
     * <p>Human name of the configured inactivity action, so a log line says what
     * the router will do instead of printing a bare option number.
     *
     * @param action one of {@link ConnectionOptions#INACTIVITY_ACTION_NOOP},
     *               {@link ConnectionOptions#INACTIVITY_ACTION_DISCONNECT} or
     *               {@link ConnectionOptions#INACTIVITY_ACTION_SEND}
     * @return the action name; "Unknown" for a value outside that set
     * @since 0.9.72+
     */
    static String inactivityActionName(int action) {
        switch (action) {
            case ConnectionOptions.INACTIVITY_ACTION_NOOP: return "No action";
            case ConnectionOptions.INACTIVITY_ACTION_DISCONNECT: return "Disconnect";
            case ConnectionOptions.INACTIVITY_ACTION_SEND: return "Send keepalive";
            default: return "Unknown";
        }
    }

    /**
     * <p>Pure decision: has the number of HARD send attempts (sends that took the
     * router's reply as something to retry after, i.e. not router soft failures)
     * exceeded the retransmit budget?
     * <p>A router soft failure (NO_TUNNELS / EXPIRED / LOCAL) means the message
     * was never put on the tunnel fabric, so the attempt is not evidence of
     * on-wire loss. Counting soft-failure-triggered resends against
     * {@code maxResends} makes a long stream abort during a tunnel handover:
     * each soft failure immediately re-fires the retransmit timer, so ~30
     * router-side failures exhaust the budget and kill the connection even
     * though the packet never left. Only genuine loss should consume the
     * budget. The subtraction is clamped at zero so an early-tagged paced
     * resend cannot undercount below the true hard count.
     *
     * @param totalSends total send attempts incl. resends
     *                   ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSends})
     * @param softResends of those, resends tagged as soft-failure-triggered
     * ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSoftResends})
     * @param maxResends configured per-packet retransmit budget (&gt; 0)
     * @return true if the non-soft send attempts exceed the budget
     * @since 0.9.71+
     */
    static boolean hardResendBudgetExceeded(int totalSends, int softResends, int maxResends) {
        return Math.max(0, totalSends - softResends) > maxResends;
    }

    /**
     * <p>Times the connect-phase resend budget an established stream may spend on
     * one packet.  See {@link #effectiveEstablishedMaxResends(int, int)}.
     */
    private static final int ESTABLISHED_BUDGET_MULTIPLIER = 4;

    /**
     * <p>Pure decision: the per-packet resend budget for a stream that has already
     * made forward progress.
     * <p>An established stream is deliberately allowed past the connect-phase
     * budget - see {@link #budgetExhaustionClosesConnection(boolean, boolean)} -
     * because a head-of-line hole is not a dead path. "Past" was unbounded,
     * though: the only thing that ended it was the wall-clock backstop, by which
     * point one packet had been retransmitted 181 times in 90s. Deriving the
     * ceiling from {@code maxResends} keeps a single knob, so raising the
     * connect-phase budget raises the established one with it.
     * <p>The multiplier is four, not two. Measured on a live router over 16
     * minutes, all 8 kills landed at 61 or 62 sends - the ceiling ended them,
     * not the path - while an IRC stream whose head-of-line packet had been
     * resent 30 times across 61s was acknowledged and went on carrying data.
     * Two sends per connect-phase send cut a stream off just past the point
     * where its hole closed; four leaves room for the hole and still bounds
     * the spin.
     *
     * @param configured the per-connection override, 0 to derive it
     * @param maxResends the connect-phase budget
     * @return the send count past which an established stream stops resending
     *         the packet, never below 1
     * @since 0.9.72+ (four times the connect-phase budget by default)
     */
    static int effectiveEstablishedMaxResends(int configured, int maxResends) {
        return configured > 0 ? configured :
               Math.max(1, maxResends * ESTABLISHED_BUDGET_MULTIPLIER);
    }

    /**
     * <p>Pure decision: has an established stream exhausted its (larger) per-packet
     * resend budget? Soft-failure resends are excluded exactly as in
     * {@link #hardResendBudgetExceeded(int, int, int)} - a resend the router
     * asked for never reached the tunnel fabric, so it is not evidence of a hole
     * in the path.
     *
     * @param totalSends times this packet has been sent, including soft resends
     * @param softResends of those, the sends triggered by a router soft failure
     * @param configuredMax the per-connection established override, 0 to derive
     * @param maxResends the connect-phase budget
     * @return true if the packet has been resent past the established budget
     * @since 0.9.72+
     */
    static boolean establishedResendBudgetExceeded(int totalSends, int softResends,
                                                   int configuredMax, int maxResends) {
        return Math.max(0, totalSends - softResends) >
               effectiveEstablishedMaxResends(configuredMax, maxResends);
    }

    /**
     * <p>Pure decision: does the fast-retransmit path end the connection when a
     * packet has used up its resend budget?
     * <p>It applies the two exclusions the retransmit pass already applies and this
     * path did not. A resend the router asked for after a soft failure never
     * reached the tunnel fabric, so it is not evidence of a dead path
     * ({@link #hardResendBudgetExceeded(int, int, int)}); and a connection that has
     * acknowledged data has a hole in one path, not a dead destination, so it is
     * resumed rather than closed. Without them a NACK-driven retransmit closed
     * mid-body streams the retransmit pass was deliberately keeping alive: 7 hard
     * closes in 60 minutes on a live router on 2026-12-22, each after 5-28
     * outbound-tunnel rotations had already been spent trying to recover the
     * stream. See {@link #budgetExhaustionClosesConnection(boolean, boolean)}.
     * <p>A CLOSE packet keeps the old behaviour. Teardown is bounded by the
     * dedicated close-resend cap at the call site, and exempting it here would turn
     * a graceful close into another resend round.
     *
     * @param isClose true when the packet carries {@link Packet#FLAG_CLOSE}
     * @param totalSends resends of this packet so far, soft resends included
     * @param softResends of those, the resends triggered by a router soft failure
     * @param hasForwardProgress true once the connection has acknowledged data
     * @param maxResends the connect-phase resend budget
     * @return true to cancel the packet and disconnect
     * @since 0.9.72+
     */
    static boolean fastRetxClosesConnection(boolean isClose, int totalSends, int softResends,
                                            boolean hasForwardProgress, int maxResends) {
        if (!hardResendBudgetExceeded(totalSends, softResends, maxResends)) {return false;}
        return isClose || !hasForwardProgress;
    }

    /**
     * <p>How long one packet may hold the head of an established stream's send
     * window, in ms, however many times it has been resent.
     * <p>Two minutes. The other bound is a send count - four times the
     * connect-phase budget, 120 sends at the shipped defaults - and a count
     * bounds the spin only if the interval is known: at a backed-off RTO the same
     * 120 sends is many minutes of a caller waiting on a byte that will not
     * arrive. Measured on a live router: one head-of-line packet was resent 181
     * times in the 90s before the wall clock closed the stream, 220 streams were
     * held past the count budget, 17 reached the stall backstop and 96 were
     * disconnected anyway. At a 7s resend spacing the count bound cannot be
     * reached inside this one - five streams closed at 35 to 49 sends of the 120,
     * every one of them at 121 to 126s of head-of-line time - so the clock is
     * what ends a slow path and the count what ends a fast one.
     * <p>Longer than {@link #STALL_GRACE_MS}, deliberately: the retransmit-stall
     * rotation gets first chance to move the stream onto a different outbound
     * tunnel, and this bound assumes that recovery has already been offered.
     *
     * @since 0.9.72+
     */
    static final long HOL_DEADLINE_MS = 120_000;

    /**
     * <p>Pure decision: which clock does the head-of-line deadline run from right now?
     * <p>The later of the packet's creation and the moment the stream last changed
     * path for this hole. A path change has to restart the clock or it buys nothing:
     * the deadline is already spent when the pass that changed the path finishes, so
     * the next firing of the same pass re-reads it as expired and spends the next
     * trial immediately. Measured on a live router on 2026-12-23, on the stream
     * carrying a 151.3 MB fetch: the row that changed the path and the row that gave
     * up on the stream were written in the same millisecond of the same retransmit
     * pass, so both path trials were spent without either one being given a send.
     * <p>The trials are still bounded by {@link #STALL_PATH_TRIALS} and the stream by
     * the liveness backstop, so re-anchoring cannot turn a hole into an unbounded wait.
     *
     * @param packetCreatedOnMs {@link
     *                          net.i2p.client.streaming.impl.PacketLocal#getCreatedOn()}
     *                          of the head-of-line packet; {@code <= 0} means it has
     *                          no clock of its own
     * @param trialFromMs when this episode last changed path, from
     *                    {@link #_holTrialFromMs}; {@code <= 0} before the first change
     * @return the anchor to measure the hold from, {@code <= 0} when neither side has a
     *         value, which leaves the deadline unable to fire
     * @since 0.9.72+
     */
    static long headOfLineTrialAnchorMs(long packetCreatedOnMs, long trialFromMs) {
        if (trialFromMs <= 0) {return packetCreatedOnMs;}
        return Math.max(packetCreatedOnMs, trialFromMs);
    }

    /**
     * <p>Pure decision: has one packet held the head of an established stream's send
     * window past the point where waiting longer can help?
     * <p>The anchor is the packet's creation until the stream changes path for this
     * hole, and the time of the change afterwards - see
     * {@link #headOfLineTrialAnchorMs(long, long)}. An anchor of 0 or less, meaning a
     * packet with no clock of its own, is never expired by this bound; the count
     * bound still applies to it.
     *
     * @param anchorMs the anchor, from
     *                 {@link #headOfLineTrialAnchorMs(long, long)}; &lt;= 0 means no clock
     * @param nowMs the current clock reading
     * @param deadlineMs the bound, {@link #HOL_DEADLINE_MS}; &lt;= 0 disables it
     * @return true if the packet has held the head of line for the whole bound
     * @since 0.9.72+
     */
    static boolean headOfLineDeadlineExceeded(long anchorMs, long nowMs, long deadlineMs) {
        if (deadlineMs <= 0 || anchorMs <= 0) {return false;}
        return nowMs - anchorMs >= deadlineMs;
    }

    /**
     * <p>Pure decision: the head-of-line clock has run out on an established stream
     * whose remote is still answering - is there a path trial left to spend, or is
     * this the one that ends the stream?
     * <p>The deadline runs from the packet's creation until the stream changes path for
     * the hole, and from the change afterwards - see
     * {@link #headOfLineTrialAnchorMs(long, long)} - so each trial is judged on the time
     * that path was given, the way the liveness backstop re-anchors itself when a stall
     * is published ({@link #stuckLifetimeAnchor(long, long)}). Measured on a live router
     * on 2026-12-22: 13 established streams closed at this bound in 19 minutes, at a
     * mean of 57 sends of a cap of 120 and a mean hold of 122s, with the peer last
     * heard from 8s earlier and 59 packets still queued - the count bound was reached
     * by none of them, so the clock alone ended a transfer that was carrying 729
     * KB/s minutes earlier.
     * <p>So the deadline is answered the way the count bound already is: change the
     * path and keep the stream, once per trial the backstop allows. A stream whose
     * remote has gone silent is not making progress in either direction and the
     * deadline ends it, as does a stream that has already spent its trials.
     *
     * @param escalations path changes this stall episode has already answered the
     *                    deadline with
     * @param trials how many paths one episode is tried on,
     *               {@link #STALL_PATH_TRIALS}; &lt;= 0 disables the escalation and
     *               the deadline closes the stream as it used to
     * @return true if the deadline should be answered with another path instead of
     *         a close
     * @since 0.9.72+
     */
    static boolean headOfLineEscalationRoom(int escalations, int trials) {
        return trials > 0 && escalations < trials;
    }

    /**
     * <p>Whether a stream whose remote has gone silent gets a path trial anyway.
     * <p>The audible case is the easy one: the remote answers, so the hole is in one
     * direction on one path. Silence is ambiguous - the destination may be gone, or
     * our own acknowledgements may have stopped arriving, which stops the remote
     * sending - and the old code read it only as the first. Bounding the silent case
     * to fewer trials than the audible one is what keeps a genuinely dead destination
     * from paying the whole allowance.
     *
     * @param escalations path trials this episode has already spent
     * @param trials the allowance for an audible remote, {@link #STALL_PATH_TRIALS}
     * @return true if a silent stream still has a trial left
     * @since 0.9.72+
     */
    static boolean headOfLineSilenceTrialRoom(int escalations, int trials) {
        return headOfLineEscalationRoom(escalations, Math.min(trials, SILENCE_STALL_PATH_TRIALS));
    }

    /**
     * <p>The clock anchor for a trial taken while the remote is silent - a trial that
     * starts part-way through its deadline instead of at the start of one.
     * <p>Re-anchoring a silent trial at the full deadline, as an audible trial is,
     * would give a dead destination two more minutes before the next pass judges it.
     * The trial is worth taking and worth judging quickly, so it gets the silence
     * bound minus the grace a rotation needs to prove itself, never less than
     * {@link #MIN_SILENCE_TRIAL_MS} and never more than the deadline itself.
     *
     * @param nowMs the current time in ms
     * @param deadlineMs the full clock bound, {@link #HOL_DEADLINE_MS}
     * @param silenceBoundMs how long silence the hold tolerates, from
     *                       {@link #holdSilenceBoundMs(long, int, long, long)}
     * @param stallGraceMs the grace before a stall rotation, {@link #STALL_GRACE_MS}
     * @return the anchor time in ms, such that the deadline is reached
     *         {@link #MIN_SILENCE_TRIAL_MS} to {@code silenceBoundMs - stallGraceMs}
     *         later
     * @since 0.9.72+
     */
    static long silenceTrialAnchorMs(long nowMs, long deadlineMs, long silenceBoundMs,
                                     long stallGraceMs) {
        if (deadlineMs <= 0) {return nowMs;}
        long budget = silenceBoundMs > stallGraceMs ? silenceBoundMs - stallGraceMs : 0;
        budget = Math.max(MIN_SILENCE_TRIAL_MS, Math.min(budget, deadlineMs));
        return nowMs - Math.max(0, deadlineMs - budget);
    }

    /**
     * <p>Shortest window a silent-remote trial is given before it is judged, in ms.
     *
     * @since 0.9.72+
     */
    static final long MIN_SILENCE_TRIAL_MS = 15_000;

    /**
     * <p>The row for an established stream whose head-of-line deadline was answered
     * with a path change rather than a close.
     *
     * @param label the stream's short label from {@link #shortLabel()}
     * @param sends how many times the head-of-line packet has been sent
     * @param heldMs how long it has held the head of line on the path being tried, in ms
     * @param peerSilentMs how long since the remote last sent anything, in ms
     * @param trials path trials this episode has spent, including this one
     * @param maxTrials the allowance, {@link #STALL_PATH_TRIALS}
     * @param silentTrial true when the remote had said nothing since the hold began,
     *                    which is the case that used to close the stream instead of
     *                    trying another path
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String holEscalationLine(String label, int sends, long heldMs, long peerSilentMs,
                                    int trials, int maxTrials, boolean silentTrial) {
        List<String> segs = new ArrayList<>(4);
        segs.add("Sends: " + sends);
        segs.add("Held on this path: " + DataHelper.formatDuration(heldMs));
        segs.add("Peer silent: " + DataHelper.formatDuration(peerSilentMs));
        segs.add("Paths tried: " + trials + " of " + maxTrials);
        return Log.packRow(label + " -> Head-of-line deadline reached" +
                           (silentTrial ? " with the remote silent, changing the path"
                                        : ", changing the path"), segs);
    }

    /**
     * <p>Pure decision: an established stream has spent its per-packet resend
     * budget on one packet - does that end the stream, or is it still alive in
     * the direction the remote is sending?
     * <p>The budget borrows its patience from the connect phase, where nothing
     * has ever been acknowledged and an unanswered packet is the only evidence
     * there is. Once the stream has carried data, the remote's own packets say
     * whether the path works: a download keeps the remote audible for minutes
     * while one head-of-line packet digs a hole, and closing then throws away a
     * transfer the fabric is still carrying. Measured on a live router, 33
     * streams died at this ceiling in 57 minutes and every one of them at 121 or
     * 122 sends of a cap of 120 - the ceiling ended them, not the path - while
     * the same window held 60 stalls open because the peer was still sending.
     * <p>Holding is bounded, not unbounded: the terminal bound is the remote
     * going silent for a full inactivity window, the same bound the stall
     * backstop applies ({@link #sendStallIsFatal(long, long, long, long, int)}),
     * and the inactivity job closes the stream on its own schedule. A stream that
     * has never received a packet has no live peer to wait for, so the ceiling
     * still ends it.
     *
     * @param now current time in ms since epoch
     * @param lastReceivedOn when the remote last sent us anything, in ms since
     *                       epoch, or {@code <= 0} if it never has
     * @param inactivityWindow the remote-silence window, from
     *                         {@link #effectiveSilenceWindowMs(int, int, long)}
     * @return true to close the stream on the exhausted budget; false to hold it
     *         open and keep retransmitting
     * @since 0.9.72+
     */
    static boolean establishedCapClosesConnection(long now, long lastReceivedOn, int inactivityWindow) {
        return lastReceivedOn <= 0 || remoteSilentTooLong(lastReceivedOn, inactivityWindow, now);
    }

    /**
     * <p>Pure decision: how long a held stream may wait on a remote that has stopped
     * answering.
     * <p>The hold exists to let the retransmit-stall rotation move the stream onto
     * another outbound tunnel, and that rotation is offered at
     * {@link #STALL_GRACE_MS}. Once it has been offered, the only further evidence
     * the hold waits on is the remote's next packet - an ACK of the resent window,
     * or data. A remote silent for the grace plus a recovery envelope of one round
     * trip and one congestion window's emission time is not going to answer on
     * this path, and the caller stays blocked on a byte that will not arrive.
     * <p>Measured on a live router on 2026-12-08: a download's stream was held 121s
     * while the peer had been silent 91s, and the client spent that window on five
     * reconnect attempts that transferred nothing each.
     * <p>Floored at twice the grace, so a rotation always gets a full window to
     * prove itself, and capped at {@code ceilingMs} - the clock bound already ends
     * the hold there, so this bound can only ever release a stream sooner.
     *
     * @param stallGraceMs the retransmit-stall grace before a rotation,
     *                     {@link #STALL_GRACE_MS}
     * @param rttMs the connection's smoothed RTT in ms; {@code <= 0} adds nothing
     * @param emissionMs the time to emit one congestion window, from
     *                   {@link ConnectionOptions#getPacingEmissionMs()};
     *                   {@code <= 0} adds nothing
     * @param ceilingMs the clock bound this one may only precede,
     *                  {@link #HOL_DEADLINE_MS}; {@code <= 0} disables the bound
     * @return the silence bound in ms, or {@code <= 0} when silence does not bound
     *         the hold
     * @since 0.9.72+
     */
    static long holdSilenceBoundMs(long stallGraceMs, int rttMs, long emissionMs, long ceilingMs) {
        if (ceilingMs <= 0 || stallGraceMs <= 0) {return 0;}
        long recovery = stallGraceMs + Math.max(0, rttMs) + Math.max(0, emissionMs);
        return Math.min(ceilingMs, Math.max(2 * stallGraceMs, recovery));
    }

    /**
     * <p>Pure decision: has the remote been silent past the bound a held stream may
     * give it?
     * <p>A stream that has never heard from the peer has no silence to measure, and
     * the clock and count bounds end that one.
     *
     * @param now current time in ms since epoch
     * @param lastReceivedOn when the remote last sent us anything, in ms since
     *                       epoch, or {@code <= 0} if it never has
     * @param boundMs the bound, from
     *                {@link #holdSilenceBoundMs(long, int, long, long)};
     *                {@code <= 0} disables the check
     * @return true to stop holding the stream
     * @since 0.9.72+
     */
    static boolean remoteSilentPastHoldBound(long now, long lastReceivedOn, long boundMs) {
        if (boundMs <= 0 || lastReceivedOn <= 0) {return false;}
        return now - lastReceivedOn > boundMs;
    }

    /**
     * <p>The row for an established stream held past its bounds because the remote is
     * still sending. The send count and the cap say how deep the hole is; how long
     * the packet has held the head of line on the path being tried says how close this
     * stream is to the deadline that ends it, how long the remote has been audible for
     * says why it was not closed, and the silence bound says how much longer it will be
     * held.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param sends times this packet has been sent
     * @param cap the send budget those sends have passed
     * @param peerSilentMs how long ago the remote last sent us a packet
     * @param heldMs how long this packet has been unacknowledged on the path being tried
     * @param silenceBoundMs how long that silence may run before the hold ends,
     *                       from {@link #holdSilenceBoundMs(long, int, long, long)}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String establishedHoldLine(String label, int sends, int cap, long peerSilentMs,
                                      long heldMs, long silenceBoundMs) {
        List<String> segs = new ArrayList<>(5);
        segs.add("Sends: " + sends);
        segs.add("Cap: " + cap);
        segs.add("Held on this path: " + DataHelper.formatDuration(heldMs));
        segs.add("Peer silent: " + DataHelper.formatDuration(peerSilentMs));
        segs.add("Silence bound: " + DataHelper.formatDuration(silenceBoundMs));
        return Log.packRow(label + " -> Established stream held past its bounds", segs);
    }

    /**
     * <p>The row for an established stream given up on. Both bounds and both
     * measurements are printed so the reader can see which one fired: sends past
     * the cap is the count bound, held past {@link #HOL_DEADLINE_MS} is the clock
     * bound, and remote silence past
     * {@link #holdSilenceBoundMs(long, int, long, long)} is the silence bound. The
     * trial tally says whether the stream still had paths left to try, which is what
     * separates a give-up the escalation could not help from one it never could.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param sends times this packet has been sent
     * @param cap the send budget, printed even when the clock ended the stream
     * @param heldMs how long the packet has held the head of line on the last path tried
     * @param peerSilentMs how long ago the remote last sent us a packet
     * @param trials path trials this episode spent, {@code 0} if it never changed path
     * @param maxTrials the allowance, {@link #STALL_PATH_TRIALS}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String establishedCloseLine(String label, int sends, int cap, long heldMs,
                                       long peerSilentMs, int trials, int maxTrials) {
        List<String> segs = new ArrayList<>(5);
        segs.add("Sends: " + sends);
        segs.add("Cap: " + cap);
        segs.add("Held on this path: " + DataHelper.formatDuration(heldMs));
        segs.add("Peer silent: " + DataHelper.formatDuration(peerSilentMs));
        segs.add("Paths tried: " + trials + " of " + maxTrials);
        return Log.packRow(label + " -> Established stream given up, closing", segs);
    }

    /**
     * <p>Pure decision: log this resend, or let a later line carry the count?
     * <p>One line per send per packet is the largest single producer of log
     * volume in this layer: 123,962 lines in one 22-minute rotation, 71% of them
     * from a single connection, with the tail reaching 181 sends of one packet.
     * The first sends of a packet are where a stall becomes visible, so keep
     * those and every tenth send, and let {@link #logResend(PacketLocal)} collapse
     * the first group per connection and the tenth-and-later group per
     * connection, writing only the crossing into the second group in full.
     *
     * @param numSends times this packet has been sent, as reported in the line
     * @return true if this resend should be logged
     * @since 0.9.72+
     */
    static boolean shouldLogResend(int numSends) {
        return numSends <= 3 || numSends % 10 == 0;
    }

    /**
     * <p>Sends of one packet past which a resend row is written in full instead of
     * collapsed. Ten sends is where a packet has stopped being one hiccup and
     * started being a stalled stream.
     */
    static final int RESEND_ESCALATION_SENDS = 10;

    /**
     * <p>Write one resend row, collapsing the routine ones.
     * <p>A packet's first few resends are the ordinary shape of a stall: 12,612 of
     * 19,600 resend rows in one 107-minute window of a live router's log were a
     * packet's second or third send. Collapsing them per connection did not
     * contain them: the suppressor allows one row a minute per key, and those rows
     * came from 844 destinations, so the volume was the destination count - 118
     * rows a minute. They share one key now, and the row that survives carries the
     * count of everything it stands for.
     * <p>A packet's tenth send used to be written unthrottled, once per packet. It
     * is a finding, but 6,369 packets crossed it in that window from 227
     * destinations, and the crossing of a destination's second packet says no more
     * than the first. It rides the destination's deep-resend key now, where the
     * suppressor writes the first of them in full and one a minute after that.
     *
     * @param packet the packet queued for another send
     */
    private void logResend(PacketLocal packet) {
        String label = shortLabel();
        _log.infoThrottled(resendThrottleKey(packet.getNumSends(), label),
                           resendLine(label, packet));
    }

    /**
     * <p>The throttle key for one resend row.
     * <p>A routine resend names nothing a reader can act on - the peer has not
     * acknowledged a packet yet - so all of them share one key and the router
     * reports the condition once a minute. A deep resend is the opposite: the
     * destination is the finding, so each keeps its own counter and reports its own
     * stall once a minute.
     * <p>Deep resends used to be written unthrottled, on the theory that a
     * packet's tenth send is a finding by itself. It is - once. Past the
     * crossing each further send says the same thing about the same stream, and
     * one held stream produced 1,913 such rows for a single connection in a
     * 75-minute window.
     *
     * @param numSends times this packet has been sent, as reported in the line
     * @param label the connection's {@link #shortLabel()} prefix
     * @return a stable throttle key, non-null
     * @since 0.9.72+
     */
    static String resendThrottleKey(int numSends, String label) {
        return numSends >= RESEND_ESCALATION_SENDS ? "resend-deep-" + label : "resend";
    }

    /**
     * <p>Whether the resend line carries the packet's full dump. Pure decision.
     * <p>The first send of a packet is the one whose shape is worth reading;
     * after that the line already carries the send count and the sequence, and
     * the dump is nine lines of unchanged flags and payload size on a line that
     * appeared 22,711 times in one 48-minute rotation of a live router's log.
     *
     * @param numSends times this packet has been sent, as reported in the line
     * @return true if the dump should be appended
     * @since 0.9.72+
     */
    static boolean shouldDumpResentPacket(int numSends) {
        return numSends <= 1;
    }

    /**
     * <p>The line for a packet put back on the outbound queue to be sent again.
     * <p>The two retransmit paths - direct and the paced queue's zero-delay
     * fallback - reported the same event in identical words, so both are served
     * by this one method. The line used to say "Resending packet" at the
     * enqueue, which overstates: {@code PacketQueue} has written nothing when
     * {@code enqueue()} returns. It also printed the send count as "Sends so
     * far" while reading it before the increment that {@code PacketQueue} does
     * on the real write, so the number shown was always one short of the send
     * being described.
     * <p>The finding and its two measurements fit one line, so they are kept on
     * one: the wrap this row used to carry spent a physical line on a 31-character
     * segment, and the row fires on every resend of every packet. Only the packet
     * dump - the first resend's flags and framing, which is a genuine breakdown -
     * still opens a continuation line.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param packet the packet queued for another send
     * @return the line to log
     * @since 0.9.72+
     */
    static String resendLine(String label, PacketLocal packet) {
        int priorSends = packet.getNumSends();
        return label + " -> Queued packet for a resend"
               + " * Prior sends: " + priorSends + " * Sequence: " + packet.getSequenceNum() +
               (shouldDumpResentPacket(priorSends) ? packet.formatAsString(false) : "");
    }

    /**
     * <p>The line for a resend the outbound queue would not take. Same shape as
     * {@link #resendLine(String, PacketLocal)} so the two read together, with
     * the packet dump for the one case where the reader needs its shape. The
     * subject is shortened to {@code Resend refused by the queue} so the finding
     * and both measurements stay on the caller's line - the row names the queue
     * as the actor, which is what the longer wording was spending columns on.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param packet the packet the queue refused
     * @return the line to log
     * @since 0.9.72+
     */
    static String resendRefusedLine(String label, PacketLocal packet) {
        return label + " -> Resend refused by the queue"
               + " * Prior sends: " + packet.getNumSends() +
               " * Sequence: " + packet.getSequenceNum() +
               packet.formatAsString(false);
    }

    /**
     * <p>The line for a resend held on the paced queue instead of going straight
     * out. The direct path has reported its resends at info for years while the
     * paced path - the route most resends take once a burst is past the
     * immediate window - reported nothing, so a reader could not tell a paced
     * resend from a packet the router gave up on. Debug only: the paced path is
     * the high-volume one.
     * <p>The prior-send count is left to {@link #resendLine(String, PacketLocal)}:
     * the packet reaches that row when the hold ends and it actually goes out, so
     * printing it here spent the columns this row needs to stay on one line - it is
     * the most frequent resend row on a loaded router, 12,175 of them in one log
     * ring, and the joined text ran 124 characters.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param packet the packet held for pacing
     * @param delayMs how long it is held, in ms
     * @return the line to log
     * @since 0.9.72+
     */
    static String pacedResendLine(String label, PacketLocal packet, long delayMs) {
        return label + " -> Holding the resend for pacing"
               + " * Delay: " + DataHelper.formatDuration(delayMs) +
               " * Sequence: " + packet.getSequenceNum();
    }

    /**
     * <p>Suppressor key for one of this connection's recurring debug lines. Pure.
     * <p>The key names the condition, never the occurrence, so the suppressor
     * can collapse the repeats and print how many it collapsed. A key carrying
     * a sequence number or a timer delay would let every line through and flood
     * the log anyway.
     *
     * @param label this connection's log label, see {@link #shortLabel()}
     * @param condition a fixed name for the recurring event
     * @return the key to hand the suppressor
     * @since 0.9.72+
     */
    static String periodicDebugKey(String label, String condition) {
        return label + ':' + condition;
    }

    /**
     * <p>Write one of this connection's recurring debug lines through the
     * router-wide suppressor: the first occurrence, then once per burst or once
     * the window expires, with the collapsed count on the line.
     * <p>These fire per ACK pass or per timer fire, so a busy stream writes
     * hundreds of copies of one fact per second. One 100 MB rotation of a live
     * router's log, 48 minutes of traffic, held 304,699 of these lines: 67,296
     * delay-request lines, 65,078 timer fires, 64,714 ACK passes, 48,092 window
     * no-cuts, 28,390 tail loss probes, 16,983 window cuts and 14,146 timer
     * pushes. One connection wrote 31,301 of the timer fires on its own. Each
     * condition is still reported, per connection, once a burst or a window
     * instead of once a packet.
     * <p>The connect-phase lines go through here too. Measured in a later
     * 80-minute window, with the seven conditions above already collapsed, the
     * SYN-phase pair still wrote 38,961 lines on its own - 20,234 rotations to a
     * fresh outbound tunnel and 18,727 give-ups - almost all of them one client
     * tunnel dialing peers that never answer.
     * <p>A line that carries a full packet report cannot use this helper: the
     * report has to be built before the call, so the caller checks
     * {@link Log#shouldDebug()} itself and calls
     * {@link Log#debugThrottled(String, String)} with {@link #periodicDebugKey}.
     *
     * @param condition a fixed name for the recurring event, part of the key
     * @param msg the line to write
     */
    private void debugPeriodic(String condition, String msg) {
        if (_log.shouldDebug()) {
            _log.debugThrottled(periodicDebugKey(shortLabel(), condition), msg);
        }
    }

    /**
     * <p>Write the delay-flag line for one resent packet, through the same
     * suppressor as {@link #debugPeriodic}.
     * <p>This one is asked per packet, not per pass - 67,296 lines in one
     * rotation - so the level is checked before the line is built: at the
     * default INFO level a bulk stream must not allocate a label and a message
     * for every packet it retransmits.
     *
     * @param condition a fixed name for the recurring event, part of the key
     * @param action what the line says happened to the packet's send delay
     * @param packet the packet the flag was set or cleared on
     */
    private void debugDelayFlag(String condition, String action, PacketLocal packet) {
        if (_log.shouldDebug()) {
            _log.debugThrottled(periodicDebugKey(shortLabel(), condition),
                                shortLabel() + " -> " + action +
                                " * Sequence: " + packet.getSequenceNum());
        }
    }

    /**
     * <p>Pure decision: should an exhausted per-packet retransmit budget close the
     * connection?
     * <p>Once a connection has made forward progress (any packet acknowledged) it
     * may carry an in-flight download with app-level state to preserve. A single
     * head-of-line packet that exhausts its budget is then evidence of a
     * TEMPORARY path failure (a hole at a congested hop), not a dead path:
     * tearing the whole stream down forces the application to reconnect and
     * re-transfer, which is the observed "download fails and restarts" churn.
     * Such connections keep the packet in the window and keep retransmitting —
     * they resume — instead of closing. Only a connection that never got a single
     * packet through (connect phase, nothing to resume) keeps the fatal close.
     * <p>The {@code budgetExhausted} input already excludes SYN and CLOSE
     * packets: connect-phase give-up is decided separately
     * ({@link #synGiveUpBudgetExceeded(int, int, int)} with a distinct error),
     * and CLOSE packets are bounded by the dedicated close-resend cap.
     *
     * @param budgetExhausted true if a non-SYN, non-CLOSE packet's hard send
     *                        count has exceeded its retransmit budget
     * @param hasForwardProgress true if any packet has been acknowledged on the
     *                           connection (Connection._highestAckedThrough &gt;= 0)
     * @return true if the connection should close (budget exhausted AND no
     *         forward progress); false if it should resume over closing
     * @since 0.9.71+
     */
    static boolean budgetExhaustionClosesConnection(boolean budgetExhausted, boolean hasForwardProgress) {
        return !hasForwardProgress && budgetExhausted;
    }

    /**
     * <p>Pure decision: has the retransmit loop exceeded the SYN give-up budget
     * after excluding soft-failure-triggered resends?
     * <p>Mirror of {@link #hardResendBudgetExceeded(int, int, int)} for the
     * SYN-phase give-up.  A SYN resent only because the router reported a soft
     * failure (e.g. NO_LEASESET while its LeaseSet fetch is in flight) never
     * reached the tunnel fabric, so it is not evidence of a dead path; counting
     * it against {@code maxSynSends} lets a burst of router-side soft failures
     * kill a connect in a few hundred ms with a spurious "SYN not acknowledged".
     * Only genuine on-wire retransmits should consume the give-up budget.
     *
     * @param totalSends total SYN send attempts incl. resends
     *                   ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSends})
     * @param softResends of those, resends tagged as soft-failure-triggered
     * ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSoftResends})
     * @param maxSynSends per-connection SYN give-up budget ({@link #getMaxSynSends()})
     * @return true if the non-soft SYN send attempts exceed the budget
     * @since 0.9.71+
     */
    static boolean synGiveUpBudgetExceeded(int totalSends, int softResends, int maxSynSends) {
        return Math.max(0, totalSends - softResends) >= maxSynSends;
    }

    /**
     * <p>Hard SYN sends to allow on the outbound tunnel picked for a connect before
     * a resend rotates to a fresh one.
     *
     * @since 0.9.72+
     */
    static final int SYN_RESEND_ROTATION_SENDS = 2;

    /**
     * <p>SYN sends that count as evidence the peer is not answering.
     * <p>{@link net.i2p.client.streaming.impl.PacketLocal#getNumSends} counts
     * every send, including two kinds that say nothing about the peer:
     * <ul>
     *   <li>router soft-failure resends, which never reached the tunnel fabric
     *       and which {@link #scheduleSoftFailureRetransmit()} rotates for
     *       already, as in {@link #synGiveUpBudgetExceeded(int, int, int)};</li>
     *   <li>tail loss probes, which the PTO timer raises as a loss
     *       <em>hypothesis</em> and which fire routinely on a healthy connect —
     *       measured at 17,700 probes on the SYN packet in a single log
     *       rotation, with 2,656 of them reading as a second "send" on a
     *       connection that had sent one SYN.</li>
     * </ul>
     * Counting probes as sends made every healthy connect look like a stalled
     * one. The subtraction is clamped at zero so a probe tagged before its send
     * lands cannot undercount below the true hard count.
     *
     * @param totalSends total send attempts incl. resends and probes
     *                   ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSends})
     * @param softResends of those, resends tagged as soft-failure-triggered
     *                    ({@link net.i2p.client.streaming.impl.PacketLocal#getNumSoftResends})
     * @param tlpProbes of those, tail loss probes
     *                  ({@link net.i2p.client.streaming.impl.PacketLocal#getNumTlpProbes})
     * @return the send count that is evidence of an unanswered SYN, at least 0
     * @since 0.9.72+
     */
    static int synHardSends(int totalSends, int softResends, int tlpProbes) {
        return Math.max(0, totalSends - softResends - tlpProbes);
    }

    /**
     * <p>Pure decision: should this SYN resend go out a fresh outbound tunnel?
     * <p>A connect picks one outbound tunnel, and the SYN-ACK can go missing
     * because that tunnel, or its gateway, is dropping the reply. The established
     * path has a way out — a retransmit stall arms
     * {@link #setNextSendFreshConnection()} so the next send rotates — but
     * {@link #isRetransmitStalledNow(boolean, long, long, long)} deliberately
     * returns false until the first ACK, and its threshold is
     * {@link #RETRANSMIT_STALL_MS}, so a handshake never gets that recovery.
     * Measured on a remote eepsite, one handshake retransmitted a SYN every
     * ~916ms for 10,446ms with every copy on the same outbound tunnel, while
     * handshakes to the same peer opened in 647-1704ms; the tunnel was the
     * variable that changed between the two.
     * <p>So rotate after {@code rotationSends} hard sends, giving the original
     * tunnel enough attempts to cover ordinary one-off loss before blaming it.
     * Feed it {@link #synHardSends(int, int, int)}, not the raw send count:
     * counting probes rotated the tunnel of healthy connects at the first PTO,
     * 12,918 rotations in one log rotation against 1,046 successful opens.
     *
     * @param synPacket true if the packet being resent carries
     *                  {@link Packet#FLAG_SYNCHRONIZE}
     * @param synPhase true while the connection has no ACK yet
     *                 ({@code _highestAckedThrough < 0}), so data resends of a
     *                 live connection are never rotated
     * @param hardSends the SYN sends that are evidence of an unanswered SYN,
     *                  from {@link #synHardSends(int, int, int)}
     * @param rotationSends hard sends to allow before rotating
     *                      ({@link #SYN_RESEND_ROTATION_SENDS})
     * @return true if the next send should use a fresh outbound tunnel
     * @since 0.9.72+
     */
    static boolean synResendNeedsFreshTunnel(boolean synPacket, boolean synPhase,
                                             int hardSends, int rotationSends) {
        if (!synPacket || !synPhase) {return false;}
        return Math.max(0, hardSends) >= rotationSends;
    }

    /**
     * <p>Retransmit periods an unanswered SYN must outlast before a resend may
     * rotate the connect onto a fresh outbound tunnel.
     * <p>Three, not the rotation's own send count. The measured false positive
     * fired every rotation in one 15-minute window about 2s into a 20s phase, on
     * paths whose RTT was 600-2,000 ms — one round trip plus the probe already in
     * flight. The resend interval is floored at {@link #SYN_RTO_MIN}, so three
     * periods is the shortest wait that stays past that. How many tunnels a
     * handshake can afford to try is a different question, and it is
     * {@link #SYN_ROTATION_AFFORD_PERIODS}.
     *
     * @since 0.9.72+
     */
    static final int SYN_ROTATION_MIN_PERIODS = 3;

    /**
     * <p>Retransmit periods a rotated tunnel must still have left in the handshake's
     * budget for that rotation to be affordable.
     * <p>Two, deliberately the same number that triggers the rotation,
     * {@link #SYN_RESEND_ROTATION_SENDS}: a fresh tunnel is worth switching to
     * when it can be given the probes it took to condemn the old one.
     * <p>Reusing the three-period wait floor here made the allowance
     * unaffordable exactly where connects fail. The allowance is
     * {@code budget / (periods × interval)}, the phase budget's floor is
     * {@link #SYN_PHASE_BUDGET_MIN_MS} at 8s, and with no RTT evidence the
     * interval is capped at {@link #SYN_RTO_NO_EVIDENCE_MAX} at 2s, so
     * {@code 8000 / (3 × 2000)} is 1 — one tunnel, and that was the one already
     * dropping SYNs. Measured on a live router on 2026-12-06: 22 connects to one
     * hosted destination established none of them, each spending its whole 8-13s
     * on a single outbound tunnel.
     *
     * @since 0.9.72+
     */
    static final int SYN_ROTATION_AFFORD_PERIODS = 2;

    /**
     * <p>Pure decision: has this handshake waited long enough on the tunnel it
     * picked for a rotation to be a verdict rather than a guess?
     * <p>The send-count threshold alone is not a measure of time. SYN retransmits
     * are paced at {@link #getSynRetransmitInterval()}, which tracks the path —
     * 150% of a measured RTT, floored at {@link #SYN_RTO_MIN}, capped at the
     * configured initial RTO — so a fixed send count means a different amount of
     * patience on every path. Measured live on 2026-11-25, all 12 rotations in a
     * 15-minute window fired with {@code Budget left: 18s} of a 20s phase, so at
     * about 2s in, on the third send, against RTTs of 600-2,000ms on those same
     * paths: one round trip, plus the retransmit that was already in flight. A
     * merely slow peer is judged a dead one, and the rotation discards the tunnel
     * a SYN-ACK may be travelling back on.
     * <p>Three periods is the smallest count that cannot be explained by one lost
     * SYN and one slow answer: the interval is already 1.5 round trips, so three
     * of them is 4.5 RTTs of the peer's silence. It costs a fast path nothing —
     * at a 750ms interval it moves the trigger from 1.8s to 2.25s — and it stops
     * the no-sample path, paced at the initial RTO, from rotating before its
     * first two SYNs could have been answered.
     *
     * @param ageMs how long the SYN has been unacknowledged, from
     *              {@link #synPhaseAgeMs(long, long)}
     * @param synIntervalMs the live inter-SYN retransmit interval (ms), the same
     *                      value the phase's two budgets are sized from
     * @return true if enough of the path's own clock has run to blame the tunnel
     * @since 0.9.72+
     */
    static boolean synRotationWaitedEnough(long ageMs, int synIntervalMs) {
        if (synIntervalMs <= 0) {return true;}
        return ageMs >= (long) SYN_ROTATION_MIN_PERIODS * synIntervalMs;
    }

    /**
     * <p>Ceiling on the outbound-tunnel rotations one handshake may spend, however
     * long its budget is.
     * <p>Each rotation is a fresh tunnel selection and a fresh set of SYN
     * retransmits; past a handful the connect is no longer trying paths, it is
     * holding a caller thread and a pool slot. Measured live on 2026-12-04, one
     * 27-minute window carried 137 failed connects, every one of them at the
     * full 48s wall-clock budget with 8 unanswered SYN sends
     * (stream.synUnackedSends average 8.0) and a single tunnel, while connects
     * to live destinations opened in 1.1-2.4s.
     *
     * @since 0.9.72+
     */
    static final int SYN_ROTATION_MAX = 3;

    /**
     * <p>Pure decision: how many outbound-tunnel rotations this handshake's
     * wall-clock budget can pay for.
     * <p>A rotation only counts as a try at a new path if the new tunnel gets the
     * patience the first one got - {@link #SYN_ROTATION_AFFORD_PERIODS}
     * retransmit intervals of its own - otherwise it is a second chance spent on
     * a tunnel this connect cannot use. Dividing the budget by that much is the
     * whole rule, clamped to [1, {@code maxRotations}]. A budget of 0 means the
     * caller set no wall-clock bound, so nothing runs out and the ceiling
     * applies. Measured live on 2026-12-04: the failed connects gave up after 8
     * unanswered SYN sends in a 48s phase, a SYN every ~6s, and that budget pays
     * for the ceiling where they used exactly one tunnel.
     *
     * @param budgetMs the handshake's wall-clock budget, from
     *                 {@link #computeSynPhaseBudgetMs(long, int, int)}; 0 or
     *                 less means no bound
     * @param intervalMs the SYN retransmit interval, from
     *                   {@link #getSynRetransmitInterval()}; 0 or less means no
     *                   cadence is known
     * @param maxRotations the ceiling, see {@link #SYN_ROTATION_MAX}
     * @return rotations this connect may spend, never below 1
     * @since 0.9.72+
     */
    static int synRotationAllowance(long budgetMs, long intervalMs, int maxRotations) {
        if (maxRotations <= 1) {return Math.max(1, maxRotations);}
        if (budgetMs <= 0 || intervalMs <= 0) {return maxRotations;}
        long periods = budgetMs / ((long) SYN_ROTATION_AFFORD_PERIODS * intervalMs);
        if (periods < 1) {return 1;}
        return (int) Math.min(maxRotations, periods);
    }

    /**
     * <p>Pure decision: does the handshake still have enough budget left for a
     * rotated tunnel to be worth rotating to?
     * <p>The room is asked for in SYN retransmit intervals: a fresh tunnel has to
     * be selected, carry a SYN and bring the answer back at all, and less than
     * one interval of budget left means it cannot do that much. Measured live on
     * 2026-12-04, stream.synRotationRoomMs recorded 16.5s of room at the
     * rotations that did happen and stream.synRotationOpened shows those
     * handshakes opening 5.9s later, so this gate refuses only the rotations
     * spent with seconds to go. A handshake with no wall-clock bound never runs
     * out, so this gate cannot refuse one.
     *
     * @param budgetMs the handshake's wall-clock budget, 0 or less for no bound
     * @param ageMs how long the unacknowledged-SYN phase has already run
     * @param intervalMs the SYN retransmit interval, 0 or less if unknown
     * @return true if a rotated tunnel still has a chance to pay
     * @since 0.9.72+
     */
    static boolean synRotationRoomEnough(long budgetMs, long ageMs, long intervalMs) {
        if (intervalMs <= 0 || budgetMs <= 0) {return true;}
        return budgetMs - Math.max(0, ageMs) >= intervalMs;
    }

    /**
     * <p>Pure decision: how long this connect has waited on the outbound tunnel it
     * is about to blame.
     * <p>The first rotation is judged against the SYN's own age. A repeat
     * rotation has to be judged against the previous rotation instead, or the
     * age gate that cleared for the first one clears for the second on the very
     * next resend, and the connect rotates twice over one lost packet - the
     * pattern that measured as one SYN per ~9s once upon a time.
     *
     * @param nowMs the current router time
     * @param lastRotationAtMs when the previous rotation was spent, 0 if none
     * @param synAgeMs the unacknowledged-SYN phase's age
     * @return the wait to measure against {@link #SYN_ROTATION_MIN_PERIODS}
     * @since 0.9.72+
     */
    static long synRotationWaitMs(long nowMs, long lastRotationAtMs, long synAgeMs) {
        return lastRotationAtMs > 0 ? Math.max(0, nowMs - lastRotationAtMs) : synAgeMs;
    }

    /**
     * <p>Pure decision: should this packet's retransmit be paced through the paced
     * queue rather than sent directly?
     * <p>The first {@link #IMMEDIATE_RETX_BURST} packets of a timer fire are sent
     * directly to avoid flooding the I2CP queue with a single-timer-fire burst.
     * Beyond that, pacing spreads the load. Packets already transmitted
     * {@link #MAX_PACED_RETX} times or more are recovery-critical and always
     * sent directly so they cannot starve behind a stale pacing rate in the
     * paced queue (hard drain deadline).
     *
     * @param burstCount number of direct sends already made in this timer fire
     * @param nResends transmissions this packet has undergone
     * @return true if the retransmit should go through pacing
     * @since 0.9.71+
     */
    static boolean shouldPaceRetx(int burstCount, int nResends) {
        return burstCount >= IMMEDIATE_RETX_BURST && nResends < MAX_PACED_RETX;
    }

    /**
     * <p>Notify all threads waiting in {@link #packetSendChoke}.
     * Also update pacing rate since window size may have changed.
     */
    void windowAdjusted() {
        synchronized (_outboundPacketsLock) {_outboundPacketsLock.notifyAll();}
        updatePacingRate();
    }

    /** <p>Ack immediately. */
    void ackImmediately() {
        PacketLocal packet;
        // if we don't have anything to retransmit, send a small ACK
        // this calls sendPacket() below
        packet = _receiver.send(null, 0, 0);
        // One of these per ACK, and the packet report opens a second line on top of it:
        // 6,188 records wrote 13,368 physical lines in one 80-minute window of a live
        // router's log. The dump is kept, it just rides a burst rather than a packet.
        if (_log.shouldDebug()) {
            _log.debugThrottled(periodicDebugKey(shortLabel(), "ack-sent"),
                                shortLabel() + " -> Sending a new ACK * Sequence: " +
                                packet.getSequenceNum() + packet.formatInline());
        }
    }

    /**
     * <p>Got a packet we shouldn't have, send 'em a reset.
     * More than one reset may be sent.
     */
    private void sendReset() {
        long now = _context.clock().now();
        if (_resetSentOn.get() + 10*1000 > now) {return;} // don't send resets too fast
        if (_resetReceived.get()) {return;}
        // Unconditionally set
        _resetSentOn.set(now);
        Destination remotePeer;
        synchronized(this) {
            remotePeer = _remotePeer;
        }
        if ((remotePeer == null) || (_sendStreamId.get() <= 0)) {return;}
        PacketLocal reply = new PacketLocal(_context, remotePeer, this);
        reply.setFlag(Packet.FLAG_RESET);
        reply.setFlag(Packet.FLAG_SIGNATURE_INCLUDED);
        reply.setSendStreamId(_sendStreamId.get());
        reply.setReceiveStreamId(_receiveStreamId.get());
        // As of 0.9.20 we do not require FROM
        reply.setLocalPort(_localPort);
        reply.setRemotePort(_remotePort);
        // this just sends the packet - no retries or whatnot
        if (_outboundQueue.enqueue(reply)) {
            _unackedPacketsReceived.set(0);
            _lastSendTime = now;
            // Don't re-arm the activity timer while tearing down — disconnect()
            // cancels it just before calling this on the hard path, and
            // re-arming here only burns a timer slot for a connection that is
            // already gone (the timer's !_connected guard exits immediately).
            if (_connected.get())
                resetActivityTimer();
        }
    }

    /**
     * <p>Flush any data that we can. Non-blocking.
     */
    void sendAvailable() {
        // this grabs the data, builds a packet, and queues it up via sendPacket
        try {_outputStream.flushAvailable(_receiver, false);}
        catch (IOException ioe) {
            if (_log.shouldError()) {_log.error("Error flushing available", ioe);}
        }
    }

    /**
     * <p>Trigger immediate retransmission of unacked packets after a soft failure
     * (e.g., tunnel expiry, no tunnels). This schedules the retransmit event
     * with zero delay to retry sending on a new tunnel without waiting for RTO.
     * <p>Immediate reschedules are rate-limited: when the router soft-fails
     * every message (STATUS_SEND_FAILURE_NO_LEASESET while the LeaseSet fetch for
     * a fresh destination is still in flight), each report used to cancel the
     * retransmit timer and fire IMMEDIATELY.  Back-to-back reports arrived at
     * the I2CP round-trip rate (~10ms) and each immediate pass bumped the
     * SYN's send count once, exhausting the SYN give-up budget
     * (getMaxSynSends()) in ~200ms and killing the connect with a spurious
     * "SYN not acknowledged" before the LeaseSet could be fetched.  During the
     * SYN phase the minimum gap is the SYN retransmit interval, so retries are
     * interval-spaced exactly as the give-up budget math assumes; for
     * established connections a small fixed floor prevents any spin while still
     * hopping a replacement tunnel far sooner than the (possibly doubled) RTO.
     *
     * @since 0.9.70+
     */
    void scheduleSoftFailureRetransmit() {
        synchronized (_outboundPacketsLock) {
            if (_outboundPackets == null || _outboundPackets.isEmpty()) {
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Soft failure, but no unacked packets to retransmit");
                }
                return;
            }
        }
        long minSpacing = softFailureSpacingMs(_highestAckedThrough.get() < 0,
                                               getSynRetransmitInterval(),
                                               _options.getRTO(),
                                               SYN_RTO_MIN);
        long now = _context.clock().now();
        if (shouldRateLimitSoftRetransmit(now, _lastSoftFailRetransmit, minSpacing)) {
            // The retransmit timer is already armed at the SYN interval (SYN
            // phase) or the doubled RTO (established), so the deferred retry
            // happens automatically without an I2CP send burst.
            if (_log.shouldDebug()) {
                _log.debug(shortLabel() + " -> Soft failure, deferring to the retransmit timer"
                           + "\n* Last retransmit: " + DataHelper.formatDuration(now - _lastSoftFailRetransmit)
                           + " ago * Minimum spacing: " + DataHelper.formatDuration(minSpacing));
            }
            return;
        }
        _lastSoftFailRetransmit = now;
        // Force immediate reschedule, cancelling any pending timer
        // pushBackRTO(0) cannot shorten a running timer (reschedule uses false for useEarliestTime),
        // so we must cancel and re-schedule instead.
        // Mark the resulting pass as soft so the resend loop doesn't count it
        // against the hard retransmit budget (tunnel outage != on-wire loss).
        _softFailureResendPending.set(true);
        // Ask for a different outbound tunnel, but at most once per spacing:
        // see SOFT_ROTATION_SPACING_MS. The resend and the rotation are gated
        // apart because the retry has to be prompt while the rotation has to be
        // rare - a rotation moves the next packet to another path while the
        // rest of the window is still in flight on the old one.
        if (shouldRotateOnSoftFailure(now, _lastSoftFailRotation, SOFT_ROTATION_SPACING_MS)) {
            _lastSoftFailRotation = now;
            _nextSendFreshConnection.set(true);
        }
        _retransmitEvent.forceRescheduleNow();
        if (_log.shouldInfo()) {
            _log.info("Soft failure -> Scheduled immediate retransmit to " +
                      getRemotePeerString() + " on stream " + streamIds());
        }
    }

    /**
     * <p>Pure decision: is this soft-failure report too close to the last
     * permitted immediate retransmit to fire another now?
     * <p>Derived from {@link #scheduleSoftFailureRetransmit}; extracted for
     * testability.  A report at exactly {@code minSpacingMs} after the last is
     * allowed, mirroring the strict-inequality pacing of the retransmit timer.
     *
     * @param now wall-clock time of this soft-failure report (ms)
     * @param lastSoftFailRetransmit wall-clock time of the last permitted
     * immediate retransmit (ms), 0 if none yet this connection
     * @param minSpacingMs minimum gap between immediate retransmits (ms)
     * @return true if the retransmit should be deferred to the existing timer
     * @since 0.9.71+
     */
    static boolean shouldRateLimitSoftRetransmit(long now, long lastSoftFailRetransmit, long minSpacingMs) {
        if (lastSoftFailRetransmit <= 0) {
            return false;
        }
        return now - lastSoftFailRetransmit < minSpacingMs;
    }

    /**
     * <p>Pure decision: how long must pass before a soft-failure report may force
     * another immediate retransmit pass?
     * <p>An established connection is paced by its own retransmit timeout, not
     * by the SYN-phase floor. The floor is a SYN constant - 750ms, chosen for a
     * handshake with no RTT evidence - and an established connection has
     * measured the path: on a live 350 MB download the smoothed RTT was 1.1s
     * and the RTO 1.65s or more, so a 750ms floor re-sent the window roughly
     * twice per round trip. Each forced pass cancels the armed retransmit timer
     * and resends up to half the window, so the exponential backoff of
     * RFC 6298 section 5.5 never runs: the head-of-line packet of that stream
     * went from 10 sends to 110 in 61s (1.6 resends per second), 86% of the
     * router's streaming messages became duplicates, and the stream died at the
     * established retransmit cap of 120 sends - a budget that paced at the RTO
     * covers a quarter hour of silence rather than 90 seconds. A retry faster
     * than one round trip is not recovery, it is the loss.
     * <p>The SYN phase keeps its path-derived interval: there is no RTT to pace
     * by and a stalled handshake is what the interval exists to rescue.
     *
     * @param synPhase true while no packet of this connection has been acknowledged
     * @param synIntervalMs the SYN-phase resend interval, already path-derived
     * @param rtoMs the connection's current retransmit timeout
     * @param floorMs the minimum spacing, so a degenerately small RTO cannot
     *                re-fire faster than the fabric can round-trip
     * @return the minimum ms between immediate retransmit passes
     * @since 0.9.72+
     */
    static long softFailureSpacingMs(boolean synPhase, long synIntervalMs, long rtoMs, long floorMs) {
        if (synPhase) {
            return synIntervalMs;
        }
        return Math.max(rtoMs, floorMs);
    }

    /**
     * <p>Pure decision: may this soft failure ask the router for a fresh outbound
     * tunnel, or has the connection rotated recently enough that another ask
     * would only move the pair again?
     * <p>See {@link #SOFT_ROTATION_SPACING_MS} for why the rotation is paced
     * apart from the resend it travels with.
     *
     * @param now wall-clock time of this soft-failure report (ms)
     * @param lastSoftFailRotation wall-clock time of the last rotation asked for
     *                             (ms), 0 if none yet this connection
     * @param spacingMs minimum ms between rotation requests
     * @return true if the next send may carry the fresh-tunnel marker
     * @since 0.9.72+
     */
    static boolean shouldRotateOnSoftFailure(long now, long lastSoftFailRotation, long spacingMs) {
        if (lastSoftFailRotation <= 0) {
            return true;
        }
        return now - lastSoftFailRotation >= spacingMs;
    }

    /**
     * <p>Record one No LeaseSet status from the router, and decide whether this
     * connect should be abandoned rather than resent.
     * <p>The router holds a client message while it searches for the destination's
     * LeaseSet, so a second and third report are the search failing again, not a
     * transient gap. At the limit the connect ends with {@link #ERR_NO_LEASESET} -
     * the accurate reason, which the SYN give-up path otherwise hides behind
     * "SYN not acknowledged" - and the destination is recorded as a path failure so
     * the per-destination cooldown applies to the next attempt.
     *
     * @return true if the connect was abandoned, so the caller must not resend
     * @since 0.9.72+
     */
    boolean reportNoLeaseSetStatus() {
        int reports = _noLeaseSetStatuses.incrementAndGet();
        _context.statManager().addRateData("stream.con.noLeaseSetStatus", 1);
        if (!noLeaseSetAbandonsConnect(reports, _highestAckedThrough.get() >= 0,
                                       NO_LEASESET_STATUS_LIMIT)) {
            return false;
        }
        _context.statManager().addRateData("stream.con.noLeaseSetAbandoned", 1);
        // What being sent away costs, not only how often it happens: the connect had
        // already spent part of its window waiting on a LeaseSet search before the
        // router's answer landed, and the count alone cannot show that.
        long elapsed = _context.clock().now() - _createdOn;
        _context.statManager().addRateData("stream.con.noLeaseSetConnectMs", elapsed);
        if (_connectionError == null) {setConnectionError(ERR_NO_LEASESET);}
        _log.warnThrottled(NO_LEASESET_ROW_SUPPRESSOR, "noLeaseSet-" + remoteTag(),
                           noLeaseSetAbandonRow(getRemotePeerString(), reports, elapsed));
        recordPathFailure();
        disconnect(false);
        return true;
    }

    /**
     * <p>The row for a connect ended because the router reported no LeaseSet too many
     * times.
     * <p>The two counts used to be bare keys. "Reports: 3" did not say who was reporting
     * or what they were reporting, and "Took: 24.2s" read as a completed action when
     * nothing finished - the number is how long the connect had been waiting on a
     * LeaseSet search when the answer finally said there wasn't one. Both now name what
     * they measure, and the row is packed so the tally never wraps off the finding.
     * <p>The condition stands alone after the arrow. It used to read "No LeaseSet for the
     * destination", and 176 rows in one 78-minute window spent 18 columns pointing at the
     * destination that is already named in front of the arrow - enough to push the two
     * counts onto a second line by themselves.
     *
     * @param peer the destination as this connection renders it, in brackets
     * @param reports how many times the router reported no LeaseSet, at least the
     *                abandonment limit
     * @param elapsedMs how long the connect had been running when it was abandoned
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String noLeaseSetAbandonRow(String peer, int reports, long elapsedMs) {
        return Log.packRow("Connect abandoned to " + peer + " -> No LeaseSet",
                           "Router reports: " + reports,
                           "Connect age: " + DataHelper.formatDuration(elapsedMs));
    }

    /**
     * <p>Pure decision: has this connection been told often enough that the router has
     * no LeaseSet for the destination to stop attempting the connect?
     * <p>An established connection is left alone: the status describes a send that
     * could not be routed, and a connection already carrying acknowledged data has
     * a LeaseSet that works.
     *
     * @param reports No LeaseSet statuses reported on this connection so far
     * @param established true once the peer has acknowledged any data
     * @param limit how many reports a not-yet-established connection tolerates
     * @return true if the connect should be abandoned
     * @since 0.9.72+
     */
    static boolean noLeaseSetAbandonsConnect(int reports, boolean established, int limit) {
        return !established && reports >= limit;
    }

    /**
     * <p>The row for a stream closed because its oldest unacked packet ran out its
     * wall-clock budget while the peer stayed silent.
     * <p>The destination is named because the throttle key is per destination: a row
     * that did not say which stream it closed would be the only way to tell, and the
     * suppressor writes one row per destination per minute.
     * <p>The stream IDs go beside it because the destination alone does not identify
     * the stream. Measured over 36 minutes on a live router, one destination a hosted
     * server was serving took 951 requests and appeared in 5 of these rows, and nothing
     * in any of them said which of its streams was closed - so the rows could not be
     * counted per stream, which is the only way to tell a hold that bought a recovery
     * from one that only spent time.
     *
     * @param peer the remote destination, in its bracketed hash form
     * @param stalledMs how long the path has been stuck, measured from the anchor
     * @param packetAgeMs how long the head packet itself has been unacked, equal to
     *                    {@code stalledMs} unless the path was re-anchored
     * @param streamIds this connection's receive and send stream IDs, as
     *                  {@link #streamIds()} prints them
     * @return the row on two lines - the finding with the stream it closes, then the
     *         ages - with the packet age only where it differs from the path age
     * @since 0.9.72+
     */
    static String stallForcingRow(String peer, long stalledMs, long packetAgeMs, String streamIds) {
        return "Oldest unacked packet stalled -> Forcing disconnect for " + peer +
               " on stream " + streamIds +
               "\n* Path stall: " + DataHelper.formatDuration(stalledMs) +
               (packetAgeMs == stalledMs
                ? ""
                : " * Packet unacked for: " + DataHelper.formatDuration(packetAgeMs));
    }

    /**
     * <p>The row for a stream closed because its hold ran out: the oldest unacked
     * packet is still stuck, the replacement path its stall mark bought is spent as
     * well, and the peer is still answering.
     * <p>Distinct from {@link #stallForcingRow(String, long, long, String)} because the two
     * closes mean different things to whoever reads them at 3am. That row is a dead
     * session - nothing came back at all. This one is a live session on a destination
     * that will not take our data, which is why the hold length is printed beside the
     * path age: it is the time spent waiting for a path change that did not help.
     *
     * @param peer the remote destination, in its bracketed hash form
     * @param stalledMs how long the path has been stuck, measured from the anchor
     * @param packetAgeMs how long the head packet itself has been unacked, equal to
     *                    {@code stalledMs} unless the path was re-anchored
     * @param holdMs how long the stream was held open on a peer that kept answering
     * @param streamIds this connection's receive and send stream IDs, as
     *                  {@link #streamIds()} prints them
     * @return the row on two lines - the finding with the stream it closes, then the
     *         hold and the two ages
     * @since 0.9.72+
     */
    static String stallHoldSpentRow(String peer, long stalledMs, long packetAgeMs, long holdMs,
                                    String streamIds) {
        return "Oldest unacked packet stalled -> Forcing disconnect for " + peer +
               " on stream " + streamIds +
               "\n* Path stall: " + DataHelper.formatDuration(stalledMs) +
               " * Held for a live peer: " + DataHelper.formatDuration(holdMs) +
               (packetAgeMs == stalledMs
                ? ""
                : " * Packet unacked for: " + DataHelper.formatDuration(packetAgeMs));
    }

    /**
     * <p>The row for a stream left to retransmit: its oldest unacked packet is stuck,
     * but the peer answered inside the inactivity window, so the session is not dead.
     * <p>The destination is named on the first line. Without it the row is a
     * router-wide statement about a stream nobody can identify, and one badly-behaved
     * destination owns the throttle: measured over 115 minutes, 91 of these rows all
     * named nobody and all belonged to a single destination, while the collapsed
     * counts beside them hid every other stalled stream. The preposition names the
     * relationship, not a span - the row read "holding the stream for [hash]", where
     * "for" makes the reader expect a duration and the value is a destination.
     * <p>The reason for holding is words in the arrow, not a label of its own. It used
     * to be a segment with no value - "Silence under the inactivity window" - beside
     * the two ages, and the resend count stood on a third line: 9,719 rows of this one
     * family were 1.7 MB of the 6.8-hour ring, the largest family at INFO or above.
     * <p>An age is printed once. The three ages are measured from different clocks and
     * usually agree to the second - a live row on 2026-12-27 read 112s, 114s and 114s,
     * and the progress age repeated the receipt beside it - so a fourth segment that
     * carries a value already on the line is dropped, and the row spends its segments on
     * the measurements that differ. The receipt stays even when it matches the path age,
     * because it is the evidence for holding: the arrow says the peer is answering.
     * <p>The labels are kept to what one segment line can hold: the stream, the path
     * age, the receipt, the hole's age and the resend count fit a single continuation
     * line under {@link #STALL_SEG_LINE_MAX}, so the row is the finding and one line of
     * numbers however many of the ages differ. "Stalled on this path" became "Path
     * stall" and "Last progress" became "Progress" for those four columns' sake; the
     * sibling close rows renamed the path label with it, so one search finds all three.
     *
     * @param peer the remote destination, in its bracketed hash form
     * @param stalledMs how long the path has been stuck, measured from the anchor
     * @param lastReceivedMs how long since anything was received from the peer
     * @param resends how many times the head packet has been sent, the depth of the
     *                hole that separates a stall which closes from one that does not
     * @param collapsed how many earlier stalls to this same destination were left
     *                  unreported by the per-path ladder, from {@link
     *                  StallRegistry#takeReport(Hash, Hash, long)} - 0 writes no
     *                  segment for it
     * @param progressAgeMs how long since the highest acked byte advanced, or a negative
     *                      value when it never has - the age of the hole itself, which
     *                      the path anchor cannot give, because a path change resets it
     * @param streamIds this connection's receive and send stream IDs, as
     *                  {@link #streamIds()} prints them - the destination is not enough
     *                  to identify the stream, because one destination holds many
     * @return the row - the finding, then its segments packed onto as few lines as the
     *         log page allows, the progress age only where it differs from the other
     *         two - never null
     * @since 0.9.72+
     */
    static String stallHeldRow(String peer, long stalledMs, long lastReceivedMs, int resends,
                               int collapsed, long progressAgeMs, String streamIds) {
        String path = DataHelper.formatDuration(stalledMs);
        String received = DataHelper.formatDuration(lastReceivedMs);
        String progress = progressAgeMs >= 0 ? DataHelper.formatDuration(progressAgeMs) : "never";
        List<String> segs = new ArrayList<>(6);
        segs.add("Stream: " + streamIds);
        segs.add("Path stall: " + path);
        segs.add("Last received: " + received);
        // The hole's own age only earns its place when it says something the path age
        // and the receipt do not - that the hole outlives this path, or that nothing
        // has ever been acked.
        if (!progress.equals(path) && !progress.equals(received)) {
            segs.add("Progress: " + progress);
        }
        segs.add("Resends: " + resends);
        // What the ladder skipped, so the row that survives says how much silence it
        // stands for. Without it a reader sees one stall where there were forty.
        if (collapsed > 0) {
            segs.add("Earlier stalls not shown: " + collapsed);
        }
        StringBuilder row = new StringBuilder(192);
        row.append("Oldest unacked packet stalled -> Peer still answering, " +
                   "keeping the stream open with ").append(peer);
        // Packed, not fixed: the row has three to five segments and which ones survive
        // depends on the ages, so a fixed break would leave a two-word line whenever a
        // segment is dropped. The budget is the house column, not the column minus the
        // throttle's tally - see STALL_SEG_LINE_MAX.
        for (String line : packSegments(segs, STALL_SEG_LINE_MAX)) {
            row.append('\n').append(line);
        }
        return row.toString();
    }

    /**
     * <p>Packs the segments of a row onto as few lines as the budget allows, and never
     * leaves one segment alone on a line.
     * <p>Filling each line to the budget before starting the next is right up to the
     * last segment: when that one misses the budget by a character or two it sits on a
     * line of its own, and a row whose numbers come out three-and-one reads as though
     * the last value stood apart from the three above it. A live router printed
     * {@code * Resends: 43} on a 13-character line under a 72-character one, because
     * the fourth segment missed the budget by two. So the last segment of the previous
     * line moves down beside it and the two lines come out as even as the budget
     * allows. The move is skipped when it would push a line past the budget - a row
     * running off the log page is the worse defect.
     *
     * @param segs the {@code "key: value"} segments, in the order they read best
     * @param budget the most characters one rendered line may hold, the leading
     *               {@code "* "} included
     * @return one entry per rendered line, each starting with {@code "* "} - one line
     *         when everything fits, never empty
     * @since 0.9.72+
     */
    static List<String> packSegments(List<String> segs, int budget) {
        List<List<String>> groups = new ArrayList<>(3);
        for (String seg : segs) {
            if (groups.isEmpty()) {
                groups.add(new ArrayList<>(5));
            }
            List<String> cur = groups.get(groups.size() - 1);
            cur.add(seg);
            if (cur.size() > 1 && rendered(cur) > budget) {
                cur.remove(cur.size() - 1);
                List<String> next = new ArrayList<>(5);
                next.add(seg);
                groups.add(next);
            }
        }
        // The rebalance walks back only as far as it helps: a line left with nothing on
        // it would be the same defect moved one line up.
        while (groups.size() > 1) {
            List<String> last = groups.get(groups.size() - 1);
            List<String> prev = groups.get(groups.size() - 2);
            if (last.size() != 1 || prev.size() < 2) {
                break;
            }
            String move = prev.remove(prev.size() - 1);
            last.add(0, move);
            if (rendered(prev) > budget || rendered(last) > budget) {
                last.remove(0);
                prev.add(move);
                break;
            }
        }
        List<String> rv = new ArrayList<>(groups.size());
        for (List<String> group : groups) {
            StringBuilder line = new StringBuilder(96);
            for (String seg : group) {
                line.append(line.length() > 0 ? " * " : "* ").append(seg);
            }
            rv.add(line.toString());
        }
        return rv;
    }

    /**
     * <p>How wide a line of these segments renders, the leading {@code "* "} and the
     * {@code " * "} separators included - the width the log page sees, not the sum of
     * the parts.
     *
     * @param segs the segments on one line
     * @return the rendered length in characters, 0 for no segments
     */
    private static int rendered(List<String> segs) {
        int len = 0;
        for (int i = 0; i < segs.size(); i++) {
            len += (i == 0 ? 2 : 3) + segs.get(i).length();
        }
        return len;
    }

    /**
     * <p>How much of a rendered line the segments of a stall row may fill.
     * <p>This used to be 84, reserving sixteen columns for the {@code " (1/N shown)"}
     * tally the log throttle appends to a throttled row. That reservation was paid on
     * every stall row and collected on almost none: the throttle key is per connection,
     * so a live router wrote 52 stall rows in 24 minutes and not one carried a tally,
     * while the 84-column budget split the segments of 37 of them across two lines. It
     * then sat four columns short of the house maximum, a margin the row cannot pay for:
     * the tree's own packer, {@link net.i2p.util.Log#packRow(String, String...)}, fills
     * to the maximum, and on the measured five-segment row those four columns are the
     * whole difference between two lines and three - its segments render at exactly 100
     * characters, so at 96 the last two of them fell onto a 31-character third line. 19
     * of the 58 held rows in a 44-minute live window paid that line. When a tally does
     * land, {@link net.i2p.util.Log#placeTally(String, String)} re-wraps the row at a
     * segment boundary rather than pushing it past the limit - that is where the tally's
     * width is paid for, on the one row that has one.
     *
     * @since 0.9.72+
     */
    private static final int STALL_SEG_LINE_MAX = 100;

    /**
     * <p>This sends all 'normal' packets (acks and data) for the first time.
     * Retransmits are done in ResendPacketEvent below.
     * Resets, pings, and pongs are done elsewhere in this class,
     * or in {@link ConnectionManager} or ConnectionHandler.
     *
     * @param packet the ACK or data packet to send for the first time;
     *               null is ignored
     */
    void sendPacket(PacketLocal packet) {
        if (packet == null) {
            return;
        }

        setNextSendTime(-1);
        if (_options.getRequireFullySigned()) {
            packet.setFlag(Packet.FLAG_SIGNATURE_INCLUDED);
            packet.setFlag(Packet.FLAG_SIGNATURE_REQUESTED);
        }

        if ((packet.getSequenceNum() == 0) && (!packet.isFlagSet(Packet.FLAG_SYNCHRONIZE))) {
            // ACK-only
            if (_isChoking) {
                packet.setOptionalDelay(Packet.SEND_DELAY_CHOKE);
                packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
            } else if (_unchokesToSend.decrementAndGet() > 0) {
                // don't worry about wrapping around
                packet.setOptionalDelay(0);
                packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
            }
            if (_outboundQueue.enqueue(packet)) {
                packet.markEnqueued();
                _unackedPacketsReceived.set(0);
                _lastSendTime = _context.clock().now();
                resetActivityTimer();
            }
            return;
        } else {
            int windowSize;
            int remaining;
            int timeout;
            synchronized (_outboundPacketsLock) {
                TreeMap<Long, PacketLocal> ob = outboundPackets();
                ob.put(Long.valueOf(packet.getSequenceNum()), packet);
                windowSize = _options.getWindowSize();
                remaining = windowSize - ob.size();
                _outboundPacketsLock.notifyAll();

                if (_isChoking) {
                    packet.setOptionalDelay(Packet.SEND_DELAY_CHOKE);
                    packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
                } else if (packet.isFlagSet(Packet.FLAG_CLOSE) ||
                    _unchokesToSend.decrementAndGet() > 0 ||
                    requestsImmediateAck(remaining, windowSize)) {
                    packet.setOptionalDelay(0);
                    packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
                }

                timeout = _options.getRTO();
                packet.setTimeout(timeout);
            }

            // Pace or send immediately.
            // Skip pacing during slow-start (small windows) where the window
            // itself is the bottleneck and the pacing rate is computed from a
            // stale initial RTT (DEFAULT_INITIAL_RTT = 2s), which would
            // artificially throttle throughput to ~108 KB/s regardless of the
            // actual path capacity. Pacing is only useful at larger windows to
            // prevent bursts; at small windows the window is the throttle.
            int wsz = _options.getWindowSize();
            long pacingDelay = (wsz < PACING_SLOWSTART_THRESHOLD)
                ? 0
                : calculatePacingDelay(packet.getPayloadSize());
            if (pacingDelay > 0) {
                synchronized (_pacedQueueLock) {
                    LinkedList<PacketLocal> pq = pacedQueue();
                    boolean first = pq.isEmpty();
                    pq.add(packet);
                    if (first) {
                        _pacedEvent.forceReschedule(pacingDelay);
                    }
                }
                packet.markEnqueued();
            } else if (_outboundQueue.enqueue(packet)) {
                packet.markEnqueued();
                _unackedPacketsReceived.set(0);
                _lastSendTime = _context.clock().now();
                synchronized (_pacingLock) {
                    _lastPacketSendTime = _context.clock().now();
                }
                resetActivityTimer();
            }
            // Schedule retransmit timer outside _outboundPacketsLock
            // to prevent deadlock with RetransmitEvent.timeReached()
            // TLP scheduled at ~2*RTT to detect loss before RTO.
            // The packet keeps the RTO as its own timeout (that is the TTL the
            // router holds the message for), while the timer is armed at the
            // SYN-phase interval during a handshake, so the first probe gap is
            // the gap the SYN budgets were sized from.
            if (_retransmitEvent.scheduleIfNotRunning(retransmitArmDelayMs(timeout))) {
               _tlpEvent.scheduleProbe(getPTO());
            }
        }
    }

    /**
     * <p>Process the acks and nacks received in a packet.
     * <p>Note: the returned list is a reused, internally-owned buffer
     * ({@code _ackedList}) that is cleared at the start of the next
     * {@code ackPackets()} call. Callers MUST fully consume it before the
     * next ack is processed. This is safe because acks are serialized on the
     * receive thread; do not retain a reference across calls.
     *
     * @param ackThrough the highest packet sequence number the peer has
     *                   received contiguously; anything lower counts as ACKed unless
     *                   NACKed
     * @param nacks sequence numbers explicitly reported as lost, or null or
     *              empty if the peer sent none
     * @return List of packets acked for the first time (empty if none);
     *         a shared mutable buffer, not a fresh copy
     */
    public List<PacketLocal> ackPackets(long ackThrough, long[] nacks) {
        // The wire carries only 32 bits of the sequence space; resolve the
        // peer's values into our counter space before comparing, or the
        // window wedges once either side passes 2^32 packets.
        final long ref = _lastSendId.get();
        final long unwrappedAck;
        if (ref >= SEQ_MOD) {
            unwrappedAck = unwrapSeq(ackThrough, ref);
            if (nacks != null) {
                for (int i = 0; i < nacks.length; i++)
                    nacks[i] = unwrapSeq(nacks[i], ref);
            }
        } else {
            unwrappedAck = ackThrough;
        }
        long oldHighest = _highestAckedThrough.get();
        if (nacks == null || nacks.length == 0) {
            _highestAckedThrough.updateAndGet(cur -> Math.max(cur, unwrappedAck));
        } else {
            long lowest = -1;
            for (int i = 0; i < nacks.length; i++) {
                if ((lowest < 0) || (nacks[i] < lowest)) {lowest = nacks[i];}
            }
            // New val.
            final long newVal = lowest - 1;
            _highestAckedThrough.updateAndGet(cur -> Math.max(cur, newVal));
        }
        // Signal that ackPackets() recorded forward progress,
        // so the stall counter in timeReached() can reset.
        if (_highestAckedThrough.get() > oldHighest) {
            _ackProgress = true;
            // The hole's own age starts here. The stall episode's anchor moves when the
            // path changes, so only this stamp can tell a stream that stalled 30s ago
            // from one that has not advanced a byte in ten minutes across six paths.
            _lastAckProgressOn = _context.clock().now();
            // The stall episode ends here, on the progress itself, not on the next
            // retransmit pass: a stream that recovers and finishes its transfer drains
            // the window, an empty window does not re-arm the timer, and the pass that
            // would have closed the episode never runs - the close exit then counts the
            // recovery as an unresolved episode.
            if (_retransmitStallLogged.compareAndSet(true, false)) {
                endStallEpisode();
            }
            // Proof of life for the handshake cooldown: an ACK says this peer's return
            // path is carrying our packets right now, which outranks a handshake that
            // failed earlier. Stamped on every forward progress, not only the first,
            // because the cooldown refuses the very handshakes that would produce a
            // first one.
            Destination peer = _remotePeer;
            if (peer != null) {
                _connectionManager.notePeerAcked(peer.getHash());
            }
            // The first ACK is the handshake completing: the peer's SYN-ACK on a
            // connection we opened, its ACK of our SYN-ACK on one it opened. Either
            // way it settles the one question the rotation cost is measured against -
            // whether the fresh tunnel it asked the pool for is what opened the
            // handshake. Gating this on !_isInbound hid every rotation on an inbound
            // connection, and measured live those are the overwhelming majority
            // (19 logged rotations carried 117, 127, 80 and 79 similar suppressed, all
            // inbound), so the stat read "no events" while the rotation ran 115 times
            // a minute.
            if (oldHighest < 0) {
                noteSynRotationOpened();
                // The handshake completed, so the record that said this peer could not
                // carry our SYN-ACK back has done its job. Without this the strike
                // count only ever grows, and each later stall walks a healthy peer up
                // to the cooldown ceiling.
                if (peer != null) {
                    _connectionManager.forgetSynAckFailure(peer.getHash());
                }
            }
        }

        _ackedList.clear();
        boolean anyLeft = false;
        boolean doPushBack = false;
        boolean doCancel = false;
        boolean doReArmTLP = false;
        boolean doCancelTLP = false;
        int pushBackDelay = 0;
        long oldestLastSend = -1;
        synchronized (_outboundPacketsLock) {
            TreeMap<Long, PacketLocal> ob = _outboundPackets;
            long prevHead = -1;
            if (ob != null && !ob.isEmpty()) {  // short circuit iterator
                prevHead = ob.firstKey();
                for (Iterator<Map.Entry<Long, PacketLocal>> iter = ob.entrySet().iterator(); iter.hasNext(); ) {
                    Map.Entry<Long, PacketLocal> e = iter.next();
                    long id = e.getKey().longValue();
                    if (id <= unwrappedAck) {
                        boolean nacked = false;
                        if (nacks != null && nacks.length > 0) {
                            // linear search since its probably really tiny
                            for (int i = 0; i < nacks.length; i++) {
                                if (nacks[i] == id) {
                                    nacked = true;
                                    PacketLocal nackedPacket = e.getValue();
                                    // this will do a fast retransmit if appropriate
                                    nackedPacket.incrementNACKs();
                                    break; // NACKed
                                }
                            }
                        }
                        if (!nacked) { // aka ACKed
                            PacketLocal ackedPacket = e.getValue();
                            ackedPacket.ackReceived();
                            _ackedList.add(ackedPacket);
                            iter.remove();
                        }
                    } else {
                        // Packets > ackThrough are implicitly NACKed; see below for
                        // dup-ACK-based fast retransmit of the first missing packet
                        break; // the window map is ordered
                    }
                } // for
            } // !isEmpty()
            // Dup-ACK fast retransmit (implicit NACK of packets beyond ackThrough).
            // Count consecutive duplicate ACKs; at threshold, retransmit the oldest
            // unacked packet. Only fires when peer sends data (ACKs piggybacked).
            if (ob != null && !ob.isEmpty()) {
                if (nacks == null || nacks.length == 0) {
                    if (unwrappedAck > oldHighest) {
                        _dupAckCount = 0;
                        // Reset the last dup-ACK marker on forward progress so a stale
                        // value can't spuriously match and trigger fast retransmit on
                        // the first (rather than the third) duplicate ACK.
                        _lastDupAck = -1;
                        if (prevHead >= 0 && !ob.isEmpty() && prevHead == ob.firstKey()) {
                            // The head of the window did not move while later packets
                            // were ACKed: the head packet is stuck and a hole has opened.
                            // Re-arm the TLP probe instead of cancelling it so the head
                            // gets retransmitted at ~2*RTT; without this, the RTO (which
                            // RFC 6298 section 5.3 keeps deferring on these trickle ACKs)
                            // may never fire — the mid-download freeze.
                            doReArmTLP = true;
                        }
                    } else {
                        if (unwrappedAck == _lastDupAck) {
                            _dupAckCount++;
                            if (_dupAckCount >= FAST_RETRANSMIT_THRESHOLD) {
                                Map.Entry<Long, PacketLocal> first = ob.firstEntry();
                                if (first != null && first.getValue().getNumSends() > 0) {
                                    first.getValue().incrementNACKs();
                                }
                                _dupAckCount = 0;
                            }
                        } else {
                            _lastDupAck = unwrappedAck;
                            _dupAckCount = 1;
                        }
                    }
                } else {
                    _dupAckCount = 0;
                }
            }
            if (!_ackedList.isEmpty()) {
                _ackedPackets.addAndGet(_ackedList.size());
                for (int i = 0; i < _ackedList.size(); i++) {
                    PacketLocal p = _ackedList.get(i);
                    // removed from the window map above in the iterator
                    if (p.getNumSends() > 1) {
                        // floor at 0: a paced resend may be acked before the
                        // increment that sourced this decrement lands (or the
                        // ack beats the paced queue flush), and negative
                        // resends would skew the loss-recovery accounting.
                        _activeResends.updateAndGet(v -> Math.max(0, v - 1));
                        // The packet report opens its own continuation line, so the tally
                        // has to precede it, and the volume is a per-burst fact, not a
                        // per-packet one: 28,199 of these wrote 63,061 physical lines, 7.2%
                        // of everything the router logged in one 80-minute window. The tally
                        // fits the head line, so it no longer opens a line of its own - of
                        // those 63,061 physical lines, 28,199 were this segment alone.
                        if (_log.shouldDebug()) {
                            _log.debugThrottled(periodicDebugKey(shortLabel(), "resend-acked"),
                                                shortLabel() + " -> Resent packet acknowledged" +
                                                " * Sequence: " + p.getSequenceNum() +
                                                " * Active resends: " + _activeResends.get() +
                                                p.formatAsString(false));
                        }
                    }
                }
                _ackSinceCongestion.set(true);
            }
            if ((ob == null || ob.isEmpty()) && (_activeResends.get() != 0)) {
                if (_log.shouldInfo()) {
                    _log.info("All outbound packets ACKed, clearing " + _activeResends);
                }
                _activeResends.set(0);
            }

            anyLeft = ob != null && !ob.isEmpty();
            _outboundPacketsLock.notifyAll();

            if (lossEpisodeRecovered(_lastCongestionHighestUnacked >= 0, unwrappedAck, _lastCongestionHighestUnacked, _activeResends.get())) {
                _lossStrikes = 0;
                // The outstanding cut is paid for: the window that was lost has been
                // carried and acknowledged, so the next loss is a new episode and may
                // cut again - see mayCutWindowOnLoss().
                _lastCutWindow = 0;
            }

            if (!_ackedList.isEmpty()) {
                if (anyLeft) {
                    Map.Entry<Long, PacketLocal> first = ob == null ? null : ob.firstEntry();
                    oldestLastSend = (first != null) ? first.getValue().getLastSend() : -1;
                    doPushBack = true;
                } else {
                    doCancel = true;
                    doCancelTLP = true;
                }
            }
        }
        // Outside the lock: the bandwidth estimator (which has its own lock)
        // and the TLP timer. The timer thread takes _outboundPacketsLock in the
        // opposite order, so these must not run inside the critical section.
        if (!_ackedList.isEmpty()) {
            _bwEstimator.addSample(_ackedList.size());
            noteProgress(_ackedList.size(), _options.getMaxMessageSize());
        }
        if (doReArmTLP) {
            _tlpEvent.scheduleProbe(getPTO());
        }
        if (doCancelTLP) {
            _tlpEvent.cancel();
        _floorCheckEvent.cancel();
        }
        // Call RetransmitEvent outside _outboundPacketsLock
        // to prevent deadlock with RetransmitEvent.timeReached()
        if (doPushBack) {
            long now = _context.clock().now();
            int rto = _options.getRTO();
            pushBackDelay = nextRetransmitDelay(now, oldestLastSend, rto, _immediateRtoFired);
            if (pushBackDelay == 0) {
                // First immediate attempt for this overdue head-of-line packet.
                // Record it so the next ACK does not ask for another one.
                _immediateRtoFired = true;
                _retransmitEvent.forceRescheduleNow();
            } else {
                // Timer is no longer overdue: the episode is over, so the next
                // genuine overdue period is again entitled to one immediate fire.
                _immediateRtoFired = false;
                _retransmitEvent.pushBackRTOBounded(pushBackDelay);
            }
            debugPeriodic("retx-push", shortLabel() + " -> Not all packets ACKed, pushing timer out " +
                                             pushBackDelay + "ms");
        } else if (doCancel) {
            _retransmitEvent.cancel();
            debugPeriodic("retx-cancel", shortLabel() + " -> All outstanding packets ACKed, "
                                            + "cancelling the retransmit timer");
        }
        return _ackedList;
    }

    /**
     * <p>Notify the scheduler that an event occurred on this connection.
     */
    void eventOccurred() {
        TaskScheduler sched = _chooser.getScheduler(this);
        // The clock is read only for the >250ms WARN; a cached context read
        // keeps the unconditional per-event cost to a single cheap read.
        long before = _context.clock().now();

        sched.eventOccurred(this);
        if (_log.shouldWarn()) {
            long elapsed = _context.clock().now() - before;
            if (elapsed > 250) {
                _log.warn(schedulerPassRow(shortLabel(), elapsed, sched.toString()));
            }
        }
    }

    /**
     * <p>The row for a scheduler pass that ran long enough to be worth reporting.
     * <p>Which scheduler pumped the connection through it is a segment, not a third value on
     * the sentence. The connection label is 35 characters and the scheduler name runs to 37,
     * so the row reached 105 characters on a live router - past the log page - and the
     * scheduler name, which is what identifies the stuck path, was what fell off.
     *
     * @param connection the connection whose pass ran long, as {@link #shortLabel()} renders it
     * @param elapsedMs how long the pass took, in ms, always over the 250ms report floor
     * @param scheduler the scheduler that ran the pass, by its own name
     * @return the row, every emitted line inside the log page, never null
     * @since 0.9.72+
     */
    static String schedulerPassRow(String connection, long elapsedMs, String scheduler) {
        return Log.packRow(connection + " -> Scheduler pass took " + elapsedMs + "ms",
                           "Pumped through " + scheduler);
    }


    /**
     * <p>Tell the manager this path to the peer died, so the next connect to that
     * destination waits out its cooldown instead of paying the stall again.
     * <p>Only a death after the stream established belongs here: a connect that
     * never established is recorded by
     * {@link ConnectionManager#finalizeConnection} from the error
     * {@code waitForConnect()} reports, and recording it here as well would
     * escalate one failure into two strikes.
     *
     * @since 0.9.72+
     */
    void recordPathFailure() {
        Destination peer = _remotePeer;
        if (peer != null && _highestAckedThrough.get() >= 0)
            _connectionManager.recordPathFailure(peer.calculateHash());
    }

    /**
     * <p>Called by CPH when a CLOSE packet is sent.
     * Idempotent: only the first call sets the timestamp.
     */
    public void notifyCloseSent() {
        if (!_closeSentOn.compareAndSet(0, _context.clock().now())) {
            // Idempotent: CAS prevents duplicate timestamp; the output stream is already
            // closed, so subsequent packets (e.g. from ackImmediately()) are ack-only
            // and do not carry the CLOSE flag. This log is a safety net for unexpected
            // code paths that bypass the CLOSE-flag guard in ConnectionDataReceiver.
            //
            // The condition is already handled correctly, so a WARN per occurrence is noise
            // rather than signal — measured at roughly one per second under an ordinary
            // streaming workload, which is enough to bury the warnings that matter. Count it
            // every time, report it occasionally, and let the suppressed total stay visible.
            long now = _context.clock().now();
            long duplicate = _duplicateCloseSent.incrementAndGet();
            _context.statManager().addRateData("streaming.duplicateCloseSent", 1);
            if (_log.shouldWarn() && shouldLogDuplicateClose(now)) {
                long suppressed = _duplicateCloseSuppressed.getAndSet(0);
                _log.warn(duplicateCloseRow(duplicate, suppressed, shortLabel()));
            }
        }
        // that's it, wait for notifyLastPacketAcked() or closeReceived()
    }

    /** <p>Interval between "Duplicate CLOSE sent" reports. */
    private static final long DUPLICATE_CLOSE_LOG_INTERVAL_MS = 60 * 1000L;

    /** <p>Duplicate-close notifications seen since startup. */
    private static final AtomicLong _duplicateCloseSent = new AtomicLong();

    /** <p>Notifications suppressed since the last emitted report. */
    private static final AtomicLong _duplicateCloseSuppressed = new AtomicLong();

    /** <p>When the last report was emitted. */
    private static final AtomicLong _lastDuplicateCloseLog = new AtomicLong();

    /**
     * <p>Rate-limit the duplicate-close report.
     *
     * @param now current time in milliseconds
     * @return true if this occurrence should be reported
     */
    private static boolean shouldLogDuplicateClose(long now) {
        long last = _lastDuplicateCloseLog.get();
        if (now - last < DUPLICATE_CLOSE_LOG_INTERVAL_MS) {
            _duplicateCloseSuppressed.incrementAndGet();
            return false;
        }
        _lastDuplicateCloseLog.set(now);
        return true;
    }

    /** <p>How long one rendered line of a log row may run. */
    private static final int LOG_LINE_MAX = 100;

    /**
     * <p>The row for a CLOSE flag reported more than once on one connection.
     * <p>The count is the finding, so it goes after the arrow as a tally total, and the
     * connection it happened on is a segment beside it. The old form wrote
     * {@code Duplicate CLOSE sent -> Total duplicates: 1} and then broke to a
     * continuation line for the connection: the arrow pointed back at its own subject -
     * "duplicate", then "Total duplicates" - and the second line ran 36 characters wide
     * under a 42-character head, 20 of these rows in a 21-minute window on a live router.
     * <p>Pure formatting - no state, safe for unit tests.
     *
     * @param duplicate duplicate CLOSE notifications since startup, 1 or more
     * @param suppressed how many of them this row stands in for, 0 for none
     * @param connection the connection it happened on, as {@link #shortLabel()} renders it
     * @return the row, on one line when the connection fits the log column, never null
     * @since 0.9.72+
     */
    static String duplicateCloseRow(long duplicate, long suppressed, String connection) {
        String head = "Duplicate CLOSE sent -> " + duplicate +
                      (duplicate == 1 ? " duplicate" : " duplicates") +
                      Log.suppressedTally(suppressed);
        // Only the connection moves down a line, and never in the middle of it.
        return head.length() + connection.length() + 3 <= LOG_LINE_MAX ?
               head + " * " + connection : head + "\n* " + connection;
    }

    /**
     * <p>Notify that a close was received.
     * Called by CPH.
     * May be called multiple times.
     */
    public void closeReceived() {
        if (_closeReceivedOn.compareAndSet(0, _context.clock().now())) {
            _inputStream.closeReceived();
            if (_closeSentOn.get() > 0) {
                // We sent close first, peer acked it
                disconnect(true);
            } else if (!_isInbound && _sendStreamId.get() <= 0) {
                // Outbound connection that never completed - treat as reset/failure.
                // The send id is the completion marker: connect() assigns the receive
                // id before the SYN is ever sent, so that one is always set here, and
                // only the SYN-ACK (PacketHandler) fills in the send id. Testing the
                // receive id made this branch dead and a CLOSE that arrived before
                // the SYN-ACK fell through to the normal-close path, which cancels the
                // retransmit timer and leaves waitForConnect() to report a generic
                // timeout after the whole window instead of a refusal.
                // Set an accurate error so any waitForConnect() caller sees why the
                // remote closed before establishment instead of the generic fallback.
                if (_connectionError == null) {setConnectionError(ERR_CONNECTION_REFUSED);}
                disconnect(false);
            } else {
                // Normal close from peer — cancel timers; we'll send
                // our own CLOSE and then disconnect in notifyLastPacketAcked.
                _retransmitEvent.cancel();
                _tlpEvent.cancel();
        _floorCheckEvent.cancel();
                _activityTimer.cancel();
                synchronized (_connectLock) {_connectLock.notifyAll();}
            }
        }
    }

    /**
     * <p>Notify that a close that we sent, and all previous packets, were acked.
     * Called by CPH. Only call this once.
     * @since 0.9.9
     */
    public void notifyLastPacketAcked() {
        long cso = _closeSentOn.get();
        if (cso <= 0) {throw new IllegalStateException();}
        // we only create one CLOSE packet so we will only get called once,
        // no need to check
        long cro = _closeReceivedOn.get();
        if (cro > 0 && cro < cso) {disconnect(true);} // received before sent
    }

    /**
     * <p>Notify that a reset was received.
     * May be called multiple times.
     */
    public void resetReceived() {
        if (!_resetReceived.compareAndSet(false, true)) {return;}
        _resetReceivedOn.set(_context.clock().now());
        IOException ioe = new I2PSocketException(I2PSocketException.STATUS_CONNECTION_RESET);
        _outputStream.streamErrorOccurred(ioe);
        _inputStream.streamErrorOccurred(ioe);
        _connectionError = "Connection reset";
        synchronized (_connectLock) {_connectLock.notifyAll();}
        // RFC 793 end of section 3.4: We are completely done.
        disconnectComplete();
    }

    /**
     * <p>Check if a reset has been received on this connection.
     *
     * @return true if a reset was received
     */
    public boolean getResetReceived() {return _resetReceived.get();}

    /**
     * <p>Timestamp when a reset was received.
     * @return 0 if not received
     */
    public long getResetReceivedOn() {return _resetReceivedOn.get();}

    /**
     * <p>Check if this is an inbound connection.
     *
     * @return true if inbound
     */
    public boolean isInbound() {return _isInbound;}

    /**
     * <p>Always true at the start, even if we haven't gotten a reply on an
     * outbound connection. Only set to false on disconnect.
     * For outbound, use {@link #getHighestAckedThrough()} &gt;= 0 also,
     * to determine if the connection is up.
     * <p>
     * In general, this is true until either:
     * - CLOSE received and CLOSE sent and our CLOSE is acked
     * - RESET received or sent
     * - closed on the socket side.
     * @return the is connected
     */
    public boolean getIsConnected() {return _connected.get();}

    /**
     * <p>Check if this connection has been hard-disconnected (via RESET).
     *
     * @return true if hard-disconnected
     */
    public boolean getHardDisconnected() {return _hardDisconnected;}

    /**
     * <p>Check if a reset has been sent on this connection.
     *
     * @return true if a reset was sent
     */
    public boolean getResetSent() {return _resetSentOn.get() > 0;}

    /**
     * <p>Timestamp when a reset was sent.
     * @return 0 if not sent
     */
    public long getResetSentOn() {return _resetSentOn.get();}

    /**
     * <p>Timestamp when the disconnect was scheduled.
     * @return 0 if not scheduled
     */
    public long getDisconnectScheduledOn() {return _disconnectScheduledOn.get();}

    /**
     * <p>Must be called when we are done with this connection.
     * Enters TIME-WAIT if necessary, and removes from connection manager.
     * May be called multiple times.
     * This closes the socket side.
     * In normal operation, this is called when a CLOSE has been received,
     * AND a CLOSE has been sent, AND EITHER:
     * received close before sent close AND our CLOSE has been acked
     * OR received close after sent close.
     *
     * @param cleanDisconnect if true, normal close; if false, send a RESET
     */
    public void disconnect(boolean cleanDisconnect) {
        disconnect(cleanDisconnect, true);
    }

    /**
     * <p>Must be called when we are done with this connection.
     * May be called multiple times.
     * This closes the socket side.
     * In normal operation, this is called when a CLOSE has been received,
     * AND a CLOSE has been sent, AND EITHER:
     * received close before sent close AND our CLOSE has been acked
     * OR received close after sent close.
     *
     * @param cleanDisconnect if true, normal close; if false, send a RESET
     * @param removeFromConMgr if true, enters TIME-WAIT if necessary.
     *                         if false, MUST call {@link #disconnectComplete()} later.
     *                         Should always be true unless called from ConnectionManager.
     */
    public void disconnect(boolean cleanDisconnect, boolean removeFromConMgr) {
        if (!_connected.compareAndSet(true, false)) {
            return;
        }
        // Cancel timers immediately to prevent spurious events during
        // TIME-WAIT. disconnectComplete() calls cancel() again but that
        // is idempotent.
        _retransmitEvent.cancel();
        _tlpEvent.cancel();
        _floorCheckEvent.cancel();
        _activityTimer.cancel();
        synchronized (_connectLock) {_connectLock.notifyAll();}

        if (_closeReceivedOn.get() <= 0) {
            _inputStream.closeReceived();
        }

        // A stall episode that ends by close instead of by forward progress leaves no
        // outcome recorded at all, and the close exit is the only edge that can see it:
        // over 73 minutes on a live router on 2026-12-23 the two counters read 9
        // episodes recovered against 678 closed. Same value, recorded from the other
        // exit, and only while an episode is actually open.
        // disconnect() may be called more than once, and the ACK path may end the
        // episode first, so the flag is closed by compare-and-set; the value is kept
        // for the close row below, which reports the episode as it was.
        boolean stallOpenAtClose = _retransmitStallLogged.compareAndSet(true, false);
        if (stallOpenAtClose) {
            _context.statManager().addRateData(STAT_STALL_ROTATION_UNRESOLVED, _stallRotations);
        }

        if (cleanDisconnect) {
            if (_log.shouldDebug()) {
                _log.debug("Clean disconnecting from " + getRemotePeerString() +
                           " -> " + disconnectManagerClause(removeFromConMgr));
            }
            // Read the window before closeInternal() queues our own CLOSE, or the
            // backlog this row is about is no longer distinguishable from the close
            // handshake.
            int outstanding = getUnackedPacketsSent();
            // Same guard as the RESET exit, so the two close paths count one condition
            // and can be added - see closeBacklogClass() for why the bare backlog is
            // not the finding.
            if (closeBacklogClass(_highestAckedThrough.get() >= 0, outstanding,
                                  _disconnectCause, _connectionError,
                                  stallOpenAtClose) != null) {
                _context.statManager().addRateData(STAT_CLEAN_CLOSE_BACKLOG, outstanding);
                // INFO, not debug: this router runs streaming at INFO, and this is the
                // only row that says a transfer ended with the router still carrying
                // it. Once per stream, and the established-plus-backlog guard is what
                // keeps the thousands of ordinary clean closes at debug.
                if (_log.shouldInfo())
                    _log.info(cleanCloseBacklogLine(shortLabel(), outstanding,
                                                    _lifetimeBytesSent.get(),
                                                    Math.max(0, _context.clock().now() - _lastReceivedOn),
                                                    stallOpenAtClose));
            }
            _outputStream.closeInternal();
        } else {
            _hardDisconnected = true;
            boolean sendReset = _inputStream.getHighestBlockId() >= 0 && !getResetReceived();
            // only send a RESET if we ever got a packet (and he didn't RESET us),
            // otherwise don't waste crypto and session tags.
            // Throttled per condition rather than per peer: a departing peer can
            // repeat this thousands of times an hour, and one line per occurrence
            // buried everything else and drove log rotation. The reported line still
            // names a peer and states how many were collapsed.
            // A hard disconnect is a RESET - saying so again spent a segment - and
            // every caller but ConnectionManager drops the connection, so the
            // manager clause is written only for the caller that kept it and owes
            // disconnectComplete(). The cause is the whole finding, and with the
            // tally this now reads as one line.
            // Read the outstanding window before streamErrorOccurred() tears the
            // output side down, or the backlog this row is about is gone.
            int outstanding = getUnackedPacketsSent();
            String hardCause = hardDisconnectCause(_disconnectCause, _connectionError);
            // Not every unacked packet at close is a truncated transfer: our own CLOSE
            // is unacked data at that moment, so the bare backlog guard reports every
            // ordinary close. The class says which closes actually cut something short.
            String backlogClass = closeBacklogClass(_highestAckedThrough.get() >= 0, outstanding,
                                                    _disconnectCause, _connectionError,
                                                    stallOpenAtClose);
            boolean withBacklog = backlogClass != null;
            if (withBacklog) {
                _context.statManager().addRateData(STAT_HARD_CLOSE_BACKLOG, outstanding);
                if (BACKLOG_PATH.equals(backlogClass)) {
                    _context.statManager().addRateData(STAT_HARD_CLOSE_BACKLOG_PATH,
                                                       outstanding);
                }
            }
            // A backlog gets one throttle key per class so the ordinary hard disconnects,
            // which run thousands an hour, cannot collapse the rows that carry a
            // truncated transfer.
            _log.warnThrottled(hardDisconnectKey(backlogClass, sendReset),
                               withBacklog
                                   ? hardDisconnectBacklogLine(getRemotePeerString(), hardCause,
                                                               removeFromConMgr, outstanding,
                                                               _lifetimeBytesSent.get(),
                                                               peerSilenceMs(hardCause, _context.clock().now(),
                                                                             _lastReceivedOn),
                                                               stallOpenAtClose)
                                   : hardDisconnectLine(getRemotePeerString(), hardCause,
                                                        removeFromConMgr));
            if (sendReset) {sendReset();}
            _outputStream.streamErrorOccurred(new IOException("Hard disconnect"));
        }

        if (removeFromConMgr) {
            if (!cleanDisconnect) {disconnectComplete();}
            else {
                long cro = _closeReceivedOn.get();
                long cso = _closeSentOn.get();
                // RACE NOTE: cro and cso are read non-compound — a concurrent
                // closeReceived() could set cro between the two reads.  All
                // races here err conservatively: we enter TIME-WAIT when we
                // could have skipped it (minor resource waste), never the
                // reverse.  The extra safety is worth the occasional extra
                // timeout slot.
                if (cro > 0 && cro < cso && getUnackedPacketsSent() <= 0) {
                    // One row for every clean close — 3,017 of them in one
                    // 62-minute window on a router doing short HTTP fetches. The
                    // skip is the normal outcome of a two-CLOSE handshake, not a
                    // finding; what would be one is failing to reach it.
                    if (_log.shouldDebug()) {
                        _log.debug(shortLabel() + " -> Skipping TIME-WAIT, both CLOSEs acknowledged");
                    }
                    // They sent the first CLOSE.
                    // We do not need to enter TIME-WAIT, we are done.
                    // clean disconnect, don't schedule TIME-WAIT
                    // remove conn
                    disconnectComplete();
                } else {scheduleDisconnectEvent();}
            }
        }
    }

    /**
     * <p>Must be called when we are done with this connection.
     * Final disconnect. Remove from conn manager.
     * May be called multiple times.
     */
    public void disconnectComplete() {
        if (!_finalDisconnect.compareAndSet(false, true)) {return;}
        _connected.set(false);
        I2PSocketFull s = _socket;
        if (s != null) {
            s.destroy2();
            _socket = null;
        }
        _outputStream.destroy();
        _receiver.destroy();
        _activityTimer.cancel();
        _retransmitEvent.cancel();
        _tlpEvent.cancel();
        _floorCheckEvent.cancel();
        _inputStream.streamErrorOccurred(new IOException("Socket closed"));

        // DEBUG, not INFO. This is the teardown of every stream that ever
        // opened, and on an eepsite front that is one line per proxied
        // request: 28,301 of them in the 25 minutes the log ring holds, the
        // second largest INFO message in the router. The connect bookend of the
        // same pair is written only from waitForConnect(), i.e. for the streams
        // this side initiated, so at INFO the two halves of the lifecycle were
        // not comparable. The counts are already stats - stream.connectionCreated
        // against this teardown - so nothing is lost by moving the line down.
        if (_log.shouldDebug()) {
            _log.debug("Disconnected from " + getRemotePeerString() +
                       " -> Closed stream " + streamIds());
        }
        // Counted before the publisher so a failure below still records that
        // this teardown ran; compared with stream.connectionCreated it separates
        // a stream that never finished disconnecting from one whose stats were
        // lost.
        _context.statManager().addRateData("stream.connectionClosed", 1);
        // Published ahead of the unlink: the lifetime counters describe the
        // connection, not the dispatch table, so they must survive a table that
        // was already swept by disconnectAllHard() or failed to unlink.
        _connectionManager.publishLifetimeStats(this);
        _connectionManager.removeConnection(this);
        killOutstandingPackets();
    }

    /**
     * <p>Cancel and remove all packets awaiting ack.
     * <p>One row for the whole batch, at the head of the teardown: the per-packet
     * row {@code PacketLocal.cancelled()} used to write fired once per unacked
     * packet here, so a stream torn down mid-transfer wrote one line per packet
     * and never said how many were lost.
     */
    private void killOutstandingPackets() {
        synchronized (_outboundPacketsLock) {
            TreeMap<Long, PacketLocal> ob = outboundPackets();
            if (ob.isEmpty()) {return;} // short circuit iterator
            int lost = ob.size();
            for (PacketLocal pl : ob.values()) {pl.cancelled();}
            ob.clear();
            _outboundPacketsLock.notifyAll();
            if (_log.shouldDebug()) {
                _log.debug(shortLabel() + " -> Dropped " + lost +
                           " unacknowledged packets on the teardown");
            }
        }
    }

    /**
     * <p>Schedule the end of the TIME-WAIT state,
     * but only if not previously scheduled.
     * Must call either this or disconnectComplete().
     *
     * @return true if a new event was scheduled; false if already scheduled
     * @since 0.9.9
     */
    private boolean scheduleDisconnectEvent() {
        if (!_disconnectScheduledOn.compareAndSet(0, _context.clock().now())) {return false;}
        _timer.addEvent(new DisconnectEvent(), getDisconnectTimeout());
        return true;
    }

    /** <p>Disconnect scheduled event. */
    private class DisconnectEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Log that the TIME-WAIT window opened on this connection.
         */
        DisconnectEvent() {
            super();
            if (_log.shouldInfo()) {
                _log.info("TIME-WAIT started on " + getRemotePeerString() +
                          " -> Dropping in " + DataHelper.formatDuration(getDisconnectTimeout()));
            }
        }
        /**
         * <p>Disconnect the connection when the timer fires.
         */
        public void timeReached() {disconnectComplete();}
    }

    /**
     * <p>Called from {@link SchedulerImpl}.
     *
     * @param msToWait wait in ms before the ConEvent releases its waiters
     * @since 0.9.23 moved here so we can use our timer
     */
    public void scheduleConnectionEvent(long msToWait) {
        _timer.addEvent(_connectionEvent, msToWait);
    }

    /**
     * <p>Schedule an event on our timer.
     * The event should use the no-arg constructor; the pool is set here.
     *
     * @return the reusable AckDupEvent for duplicate ACK scheduling
     * @since 0.9.23
     */
    AckDupEvent getAckDupEvent() { return _ackDupEvent; }

    /**
     * <p>Destination of the remote peer.
     * @return peer Destination or null if unset
     */
    public synchronized Destination getRemotePeer() {return _remotePeer;}

    /**
     * <p>Short label for the remote peer, for log lines.
     * @return the first 8 base32 chars of the peer hash in brackets,
     *         or "[Unknown]" while the peer is still unset
     */
    private synchronized String getRemotePeerString() {
        return "[" + remoteTag() + "]";
    }

    /**
     * <p>The remote peer's truncated hash on its own, for the log-throttle keys
     * that must not carry the brackets a log line needs, and for the tallies that
     * group by destination rather than by connection and add the brackets when
     * they render.
     *
     * @return the first 8 base32 chars of the peer hash, or {@code Unknown}
     *         while the peer is still unset
     * @since 0.9.72+
     */
    synchronized String remoteTag() {
        Destination peer = _remotePeer;
        return peer != null ? peer.calculateHash().toShortBase32() : "Unknown";
    }

    /**
     * <p>Remote peer of this connection, non-null.
     * @param peer non-null
     */
    public void setRemotePeer(Destination peer) {
        if (peer == null) {throw new NullPointerException();}
        synchronized(this) {
            if (_remotePeer != null) {
                throw new IllegalStateException("Remote peer already set [" + _remotePeer + ", " + peer + "]");
            }
            _remotePeer = peer;
        }
        // now that we know who the other end is, get the rtt etc. from the cache
        _connectionManager.updateOptsFromShare(this);
    }

    /**
     * <p>The key to verify signatures with.
     * The transient SPK if previously received,
     * else {@link #getRemotePeer()}.getSigningPublicKey() if previously received,
     * else null.
     *
     * @return peer Destination or null if unset
     * @since 0.9.39
     */
    public synchronized SigningPublicKey getRemoteSPK() {
        if (_transientSPK != null) {return _transientSPK;}
        if (_remotePeer != null) {return _remotePeer.getSigningPublicKey();}
        return null;
    }

    /**
     * <p>Transient signing public key of the remote peer.
     * @param transientSPK null ok
     * @since 0.9.39
     */
    public void setRemoteTransientSPK(SigningPublicKey transientSPK) {
        synchronized(this) {
            if (_transientSPK != null) {
                throw new IllegalStateException("Remote Signing Public Key already set");
            }
            _transientSPK = transientSPK;
        }
    }

    /**
     * <p>What stream do we send data to the peer on?
     * @return non-global stream sending ID, or 0 if unknown
     */
    public long getSendStreamId() {return _sendStreamId.get();}

    /**
     * <p>Stream ID that we send data on.
     * @param id 0 to 0xffffffff
     * @throws IllegalStateException if already set to nonzero
     */
    public void setSendStreamId(long id) {
        if (!_sendStreamId.compareAndSet(0, id)) {
            throw new IllegalStateException("Send Stream ID already set [" + _sendStreamId + ", " + id + "]");
        }
        _connectionManager.registerOutboundId(this);
    }

    /**
     * <p>The stream ID of a peer connection that sends data to us, or zero if unknown.
     * @return receive stream ID, or 0 if unknown
     */
    public long getReceiveStreamId() {return _receiveStreamId.get();}

    /**
     * <p>Claim this connection's slot release, once per generation. The winner
     * (first CAS false→true) owns the budget release; every other teardown
     * path — a disconnectAllHard() sweep racing disconnectComplete(), a
     * failed bind's catch racing a later teardown — sees true and must skip
     * its release, or the dest's stream count is decremented for slots it
     * never took.
     *
     * @return true if the caller now owns the one release for this generation
     * @since 0.9.71+
     */
    boolean claimSlotRelease() {
        return _slotReleaseClaimed.compareAndSet(false, true);
    }

    /**
     * <p>Re-arm the slot-release claim for a new generation, called by
     * {@link net.i2p.client.streaming.impl.ConnectionManager#assignReceiveStreamId} when a pooled connection
     * binds a fresh reservation token: the next teardown of this object must
     * be able to claim again.
     * @since 0.9.71+
     */
    void resetSlotRelease() {
        _slotReleaseClaimed.set(false);
    }

    /**
     * <p>Clear both stream IDs so this connection can be bound to a fresh pair.
     * <p>{@link #setSendStreamId(long)} and {@link #setReceiveStreamId(long)} are
     * one-shot {@code compareAndSet(0, id)} and throw when the slot is occupied,
     * so a connection handed back by the stream pool could never be re-bound:
     * every reuse threw out of {@code connect()} after the reservation was
     * already taken. Callers must have unlinked the dispatch tables first
     * ({@link net.i2p.client.streaming.impl.ConnectionManager#removeConnection} does), or a packet for the previous
     * generation routes into a connection that no longer owns those IDs.
     *
     * @since 0.9.72+
     */
    void resetStreamIds() {
        _sendStreamId.set(0);
        _receiveStreamId.set(0);
    }

    /**
     * <p>Stream ID that the peer sends data on.
     * @param id 0 to 0xffffffff
     * @throws IllegalStateException if already set to nonzero
     */
    public void setReceiveStreamId(long id) {
        if (!_receiveStreamId.compareAndSet(0, id)) {
            throw new IllegalStateException("Receive Stream ID already set [" + _receiveStreamId + ", " + id + "]");
        }
        synchronized (_connectLock) {_connectLock.notifyAll();}
    }

    /**
     * <p>When did we last send anything to the peer?
     * @return Last time we sent data
     */
    public long getLastSendTime() {return _lastSendTime;}

    /**
     * <p>What was the last packet Id sent to the peer?
     * @return The last sent packet ID
     */
    public long getLastSendId() {return _lastSendId.get();}
    /**
     * <p>Retrieve the current ConnectionOptions.
     * @return the current ConnectionOptions, non-null
     */
    public ConnectionOptions getOptions() {return _options;}
    /**
     * <p>ConnectionOptions for this connection.
     * @param opts ConnectionOptions non-null
     */
    public void setOptions(ConnectionOptions opts) {_options = opts;}

    /**
     * <p>The ConnectionManager that created this connection.
     * @return the owning connection manager
     * @since 0.9.21
     */
    public ConnectionManager getConnectionManager() {return _connectionManager;}

    /**
     * <p>I2P session for this connection.
     *
     * @return the I2PSession this connection sends and receives over
     */
    public I2PSession getSession() {return _session;}

    /**
     * <p>Socket associated with this connection.
     *
     * @return the socket, or null if not yet set
     */
    public I2PSocketFull getSocket() {return _socket;}

    /**
     * <p>Socket associated with this connection.
     *
     * @param socket the socket the connection will read and write on once it is
     *               established
     */
    public void setSocket(I2PSocketFull socket) {_socket = socket;}

    /**
     * <p>The remote port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getPort() {return _remotePort;}

    /**
     * <p>Local port of this connection.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getLocalPort() {return _localPort;}

    /**
     * <p>Why this connection failed or gave up, in the words an application reads
     * back after a failed connect.
     *
     * @return the recorded reason, or null while no failure has been recorded
     */
    public String getConnectionError() {return _connectionError;}

    /**
     * <p>Records why this connection failed or gave up. The give-up paths call this
     * just before {@link #disconnect(boolean)} so the disconnect line can name the
     * rule that fired; an application reading it after a failed connect gets the
     * same words.
     *
     * @param err the reason, in words the application can show
     */
    public void setConnectionError(String err) {_connectionError = err;}

    /**
     * <p>Names the reason a caller is disconnecting the stream, for the disconnect
     * log line only. Use it where no application-facing error is recorded - a
     * pooled stream evicted for age, the manager shutting down - so the line does
     * not have to fall back to saying nothing was recorded.
     *
     * @param cause the reason, in words; the last caller to name one wins
     * @since 0.9.72+
     */
    void setDisconnectCause(String cause) {_disconnectCause = cause;}

    /**
     * <p>Lifetime of this connection in milliseconds.
     *
     * @return connection lifetime in ms
     */
    public long getLifetime() {
        long cso = _closeSentOn.get();
        if (cso <= 0) {return _context.clock().now() - _createdOn;}
        else {return cso - _createdOn;}
    }

    /**
     * <p>Packet handler for this connection.
     *
     * @return the packet handler
     */
    public ConnectionPacketHandler getPacketHandler() {return _handler;}

    /**
     * <p>Total bytes sent on this connection.
     *
     * @return lifetime bytes sent
     */
    public long getLifetimeBytesSent() {return _lifetimeBytesSent.get();}

    /**
     * <p>Total bytes received on this connection.
     *
     * @return lifetime bytes received
     */
    public long getLifetimeBytesReceived() {return _lifetimeBytesReceived.get();}

    /**
     * <p>Total duplicate messages sent on this connection.
     *
     * @return lifetime duplicate messages sent
     */
    public long getLifetimeDupMessagesSent() {return _lifetimeDupMessageSent.get();}

    /**
     * <p>Total duplicate bytes sent on this connection.
     *
     * @return lifetime duplicate bytes sent
     */
    public long getLifetimeDupBytesSent() {return _lifetimeDupBytesSent.get();}

    /**
     * <p>Total duplicate messages received on this connection.
     *
     * @return lifetime duplicate messages received
     */
    public long getLifetimeDupMessagesReceived() {return _lifetimeDupMessageReceived.get();}

    /**
     * <p>Increment the lifetime bytes sent counter.
     *
     * @param bytes number of bytes to add
     */
    public void incrementBytesSent(int bytes) {_lifetimeBytesSent.addAndGet(bytes);}

    /**
     * <p>Increment the lifetime duplicate messages sent counter.
     *
     * @param msgs number of duplicate messages to add
     */
    public void incrementDupMessagesSent(int msgs) {_lifetimeDupMessageSent.addAndGet(msgs);}

    /**
     * <p>Increment the lifetime duplicate bytes sent counter.
     *
     * @param bytes number of duplicate bytes to add
     */
    public void incrementDupBytesSent(int bytes) {_lifetimeDupBytesSent.addAndGet(bytes);}

    /**
     * <p>Increment the lifetime bytes received counter.
     *
     * @param bytes number of bytes to add
     */
    public void incrementBytesReceived(int bytes) {_lifetimeBytesReceived.addAndGet(bytes);}

    /**
     * <p>Increment the lifetime duplicate messages received counter.
     *
     * @param msgs number of duplicate messages to add
     */
    public void incrementDupMessagesReceived(int msgs) {_lifetimeDupMessageReceived.addAndGet(msgs);}

    /**
     * <p>Time when the scheduler next want to send a packet, or -1 if
     * never.  This should be set when we want to send on timeout, for
     * instance, or want to delay an ACK.
     * @return the next time the scheduler will want to send a packet, or -1 if never.
     */
    public long getNextSendTime() {
        synchronized(_nextSendLock) {return _nextSendTime;}
    }

    /**
     * <p>If the next send time is currently &gt;= 0 (i.e. not "never"),
     * this may make the next time sooner but will not make it later.
     * If the next send time is currently &lt; 0 (i.e. "never"),
     * this will set it to the time specified, but not later than
     * options.getSendAckDelay() from now (1000 ms).
     *
     * @param when the desired send time in ms since the epoch, or &lt; 0 for
     * "never"
     */
    public void setNextSendTime(long when) {
        synchronized(_nextSendLock) {
            if (_nextSendTime >= 0) {
                if (when < _nextSendTime) {_nextSendTime = when;}
            } else {_nextSendTime = when;}

            if (_nextSendTime >= 0) {
                long max = _context.clock().now() + _options.getSendAckDelay();
                if (max < _nextSendTime) {_nextSendTime = max;}
            }
        }
    }

    /**
     * <p>Choking state toward the other side.
     * If on is true or the value has changed, this will call ackImmediately().
     * @param on true for choking
     * @since 0.9.29
     */
    public void setChoking(boolean on) {
        if (on != _isChoking) {
            _isChoking = on;
            if (_log.shouldWarn()) {_log.warn(shortLabel() + " -> Choking changed to " + (on ? "on" : "off"));}
            if (!on) {_unchokesToSend.set(UNCHOKES_TO_SEND);}
            _lastChokeAckTime = _context.clock().now();
            ackImmediately();
        } else if (on) {
            // Re-assert an active choke: re-notify the peer in case the prior choke
            // ACK was lost, otherwise the peer may resume sending. Rate-limit this
            // like a TCP persist timer so a persistently choked peer does not make
            // us emit a stream of redundant signed ACKs (wasted CPU and session tags).
            long now = _context.clock().now();
            if (now - _lastChokeAckTime >= _options.getSendAckDelay()) {
                _lastChokeAckTime = now;
                ackImmediately();
            }
        }
    }

    /**
     * <p>Choked state set by the other side.
     * @param on true for choked
     * @since 0.9.29
     */
    public void setChoked(boolean on) {
        if (on != _isChoked) {
           _isChoked = on;
           logChokedToggle(on);
           if (!on) {
                // Episode boundary for the persist WARN gate: once the remote
                // unchokes us, a fresh persist episode in a later window may log.
                _lastPersistWarnTime = 0;
                // Restore only what this connection actually demonstrated, not
                // max(saved, ssthresh). ssthresh is an asymptotic target (it
                // starts at maxSlowStartWindow), not a measure of what the path
                // can carry, so folding it in reinflated even a window that had
                // genuinely collapsed back up to the full ceiling on every
                // unchoke. The remote chokes precisely because it is overloaded,
                // so that burst lands on a path still in congestion and causes
                // the loss that triggers the next cut - a choke/unchoke feedback
                // loop, and a fixed-size burst regardless of the evidence. TCP
                // avoids this because a zero-window event never lowers cwnd: it
                // resumes at min(cwnd, rwnd), the window it had, not the one it
                // wishes for. The anti-crawl intent of the old max(saved, ssthresh)
                // is now much weaker a concern: growth after a cut is fast.
                int saved = _preChokeWindowSize;
                _preChokeWindowSize = -1;
                if (saved > 0) {
                    int ceiling = getWindowCeiling();
                    int restored = restoredWindowOnUnchoke(saved, ceiling);
                    _options.setWindowSize(restored);
                    // The choke branch refreshes the cached pacing rate; the
                    // restore path did not, leaving it describing the old window.
                    updatePacingRate();
                    if (_log.shouldInfo()) {
                        _log.info(shortLabel() + " -> Restored the window on unchoke to "
                                  + restored + " messages" +
                                  "\n* Pre-Choke: " + saved + " messages * Ceiling: " + ceiling
                                  + " messages * SSThresh: " + _ssthresh + " messages");
                    }
                }
                windowAdjusted();
            }
        }
        if (on) {
            congestionOccurred();
            /*
             * https: *en.wikipedia.org/wiki/Transmission_Control_Protocol
             * When a receiver advertises a window size of 0, the sender stops sending data and starts the persist timer.
             *
             * The persist timer is used to protect TCP from a deadlock situation that could arise if a subsequent window
             * size update from the receiver is lost, and the sender cannot send more data until receiving a new window
             * size update from the receiver.
             *
             * When the persist timer expires, the TCP sender attempts recovery by sending a small packet
             * so that the receiver responds by sending another acknowledgement containing the new window size.
             *
             * We don't do any of that, but we set the window size to 1, and let the retransmission
             * of packets do the "attempted recovery".
             */
            // Only save the window on the first choke; a re-assert while
            // already choked must not overwrite the pre-choke value with 1.
            if (_preChokeWindowSize < 0) {
                _preChokeWindowSize = _options.getWindowSize();
            }
            _options.setWindowSize(1);
            updatePacingRate(); // Update pacing when window changes
        }
    }

    /** <p>Choke toggles on one connection inside {@link #FLAP_WINDOW_MS} before the
     *  flapping earns a WARN of its own. */
    static final int FLAP_TOGGLES = 8;

    /** <p>Window those toggles have to fall inside, in ms. */
    static final long FLAP_WINDOW_MS = 5 * 60 * 1000L;

    /**
     * <p>Report one change of the remote's choke state: the change itself at INFO,
     * and once the state will not settle, one WARN naming the connection as
     * flapping.
     * <p>A toggle is flow control, not a fault, and the peer sends it whenever its
     * receive buffer fills, so one row per toggle at WARN is not a finding: a
     * single connection whose window would not settle emitted 476 rows in 37
     * minutes of the default log - 10% of everything the router wrote at WARN in
     * that window. What is worth a WARN is the flap itself, named once per
     * {@link #FLAP_TOGGLES} toggles rather than twice per round trip.
     *
     * @param on true for choked, as the remote just reported it
     */
    private void logChokedToggle(boolean on) {
        long now = _context.clock().now();
        if (startsChokeWindow(_chokedFlapStart, now)) {
            _chokedFlapStart = now;
            _chokedToggles = 1;
        } else {
            _chokedToggles++;
        }
        if (_log.shouldInfo()) {_log.info(chokedToggleLine(shortLabel(), on));}
        if (isChokedFlapping(_chokedToggles)) {
            int toggles = _chokedToggles;
            _chokedToggles = 0;
            if (_log.shouldWarn())
                {_log.warn(chokedFlapLine(shortLabel(), toggles, now - _chokedFlapStart));}
        }
    }

    /**
     * <p>Pure decision: does this toggle open a fresh counting window, or add to
     * the one already open? A window older than {@link #FLAP_WINDOW_MS} is spent,
     * so a toggle from an earlier episode cannot make a later one look like
     * flapping, and a clock that moves backwards reopens the window rather than
     * extending one that has already run its length.
     *
     * @param windowStart when the current window opened, 0 if none has
     * @param now router clock time in ms
     * @return true to open a new window at {@code now}
     * @since 0.9.72+
     */
    static boolean startsChokeWindow(long windowStart, long now) {
        return windowStart <= 0 || now < windowStart || now - windowStart >= FLAP_WINDOW_MS;
    }

    /**
     * <p>Pure decision: has this connection changed its choke state often enough
     * in the current window to be called flapping?
     *
     * @param toggles toggles counted in the window
     * @return true to log the flapping row
     * @since 0.9.72+
     */
    static boolean isChokedFlapping(int toggles) {
        return toggles >= FLAP_TOGGLES;
    }

    /**
     * <p>The row for one change of the remote's choke state.
     *
     * @param label the connection's {@link #shortLabel()}, which names both ends
     * @param on true for choked
     * @return the single-line entry, e.g. {@code From: [abcd2345] * To: [ab12cd]
     *         -> Choked state enabled}
     * @since 0.9.72+
     */
    static String chokedToggleLine(String label, boolean on) {
        return label + " -> Choked state " + (on ? "enabled" : "disabled");
    }

    /**
     * <p>The row naming a connection whose choke state will not settle, with how
     * many toggles it has taken and how long that has gone on.
     *
     * @param label the connection's {@link #shortLabel()}, which names both ends
     * @param toggles toggles counted since the window opened
     * @param spanMs ms since the window opened
     * @return the single-line entry, e.g. {@code From: [abcd2345] * To: [ab12cd]
     *         -> Choked state flapping * Toggles: 8 * Window: 2m}
     * @since 0.9.72+
     */
    static String chokedFlapLine(String label, int toggles, long spanMs) {
        return label + " -> Choked state flapping * Toggles: " + toggles +
               " * Window: " + DataHelper.formatDuration(spanMs);
    }

    /**
     * <p>Whether the other side is choking us.
     * @return true if the remote has advertised a zero window
     * @since 0.9.29
     */
    public boolean isChoked() {return _isChoked;}

    /**
     * <p>The window to restore when the remote unchokes us.
     * <p>Restores the pre-choke window and nothing more, capped at the current
     * per-stream ceiling so a window saved under a more generous ceiling cannot
     * jump the queue past what the pipe and heap allow now.
     * <p>The window deliberately does <em>not</em> consider {@code ssthresh}.
     * Folding it in (the old {@code max(saved, ssthresh)}) made every unchoke
     * restore the ceiling instead of the demonstrated window, because ssthresh
     * starts at {@code maxSlowStartWindow} and is an asymptotic growth target
     * rather than a capacity measurement. A connection whose window had genuinely
     * collapsed to a handful of packets would be reinflated to the full ceiling
     * on every unchoke, and since a remote only chokes when it is overloaded,
     * that fixed burst fed the loss that caused the next cut.
     *
     * @param saved the window captured when the choke began, always positive at
     *              the call site
     * @param ceiling the current per-stream window ceiling, in messages
     * @return the window to restore, in {@code [1, ceiling]}
     * @since 0.9.71+
     */
    static int restoredWindowOnUnchoke(int saved, int ceiling) {
        return Math.max(1, Math.min(saved, Math.max(1, ceiling)));
    }

    /**
     * <p>How many packets have we sent and the other side has ACKed?
     * @return Count of how many packets ACKed.
     */
    public long getAckedPackets() {return _ackedPackets.get();}
    /**
     * <p>Timestamp when this connection was created.
     *
     * @return router clock time in milliseconds at construction
     */
    public long getCreatedOn() {return _createdOn;}

    /**
     * <p>Timestamp when a close was sent.
     * @return 0 if not sent
     */
    public long getCloseSentOn() {return _closeSentOn.get();}

    /**
     * <p>Timestamp when a close was received.
     * @return 0 if not received
     */
    public long getCloseReceivedOn() {return _closeReceivedOn.get();}

    /**
     * <p>Update shared options from the TCB cache.
     */
    public void updateShareOpts() {
        if (_closeSentOn.get() > 0 && !_updatedShareOpts) {
            _connectionManager.updateShareOpts(this);
            _updatedShareOpts = true;
        }
    }

    /**
     * <p>Increment the count of unacked packets received.
     */
    public void incrementUnackedPacketsReceived() {_unackedPacketsReceived.incrementAndGet();}

    /**
     * <p>Count of unacked packets received.
     *
     * @return number of unacked packets received
     */
    public int getUnackedPacketsReceived() {return _unackedPacketsReceived.get();}

    /**
     * <p>How many packets have we sent but not yet received an ACK for?
     * @return Count of packets in-flight.
     */
    public int getUnackedPacketsSent() {
        synchronized (_outboundPacketsLock) {return outboundSizeLocked();}
    }

    /**
     * <p>For {@link net.i2p.client.streaming.impl.ConnectionPacketHandler#adjustWindow}.
     *
     * @return the monitor guarding the outbound window map
     * @since 0.9.71
     */
    public Object getWindowLock() {return _outboundPacketsLock;}

    /**
     * <p>Lazily allocate the sender-side unacked-window map.
     * Caller must hold {@link #_outboundPacketsLock}.
     *
     * @return the non-null window map
     * @since 0.9.71+
     */
    private TreeMap<Long, PacketLocal> outboundPackets() {
        if (_outboundPackets == null)
            _outboundPackets = new TreeMap<>();
        return _outboundPackets;
    }

    /**
     * <p>Null-safe window size.
     * Caller must hold {@link #_outboundPacketsLock}.
     *
     * @return 0 when the window was never allocated
     * @since 0.9.71+
     */
    private int outboundSizeLocked() {
        return _outboundPackets == null ? 0 : _outboundPackets.size();
    }

    /**
     * <p>Lazily allocate the paced-send queue.
     * Caller must hold {@link #_pacedQueueLock}.
     *
     * @return the non-null paced queue
     * @since 0.9.71+
     */
    private LinkedList<PacketLocal> pacedQueue() {
        if (_pacedQueue == null)
            _pacedQueue = new LinkedList<>();
        return _pacedQueue;
    }

    /**
     * <p>Congestion window end sequence number.
     *
     * @return the congestion window end
     */
    public long getCongestionWindowEnd() {return _congestionWindowEnd;}

    /**
     * <p>Congestion window end sequence number.
     *
     * @param endMsg the new congestion window end
     */
    public void setCongestionWindowEnd(long endMsg) {_congestionWindowEnd = endMsg;}

    /**
     * <p>Highest outbound packet we have received an ack for.
     * @return the message id, -1 until the first ack
     */
    public long getHighestAckedThrough() {return _highestAckedThrough.get();}

    /**
     * <p>Timestamp of the last send or receive activity.
     *
     * @return the later of last send time and last receive time
     */
    public long getLastActivityOn() {
        return (_lastSendTime > _lastReceivedOn ? _lastSendTime : _lastReceivedOn);
    }

    /** <p>Congestion occurred. */
    private void congestionOccurred() {
        // Record the highest unacked packet ID at the time of congestion.
        // This is used by ResendPacketEvent to determine whether to shrink
        // the window — only the first loss in a window triggers reduction
        // to avoid multiple reductions for correlated losses.
        if (_ackSinceCongestion.compareAndSet(true, false)) {
            _lastCongestionHighestUnacked = _lastSendId.get();
        }
    }

    /**
     * <p>Called when a packet is received on this connection.
     * Updates the last received timestamp and resets the activity timer.
     */
    void packetReceived() {
        _lastReceivedOn = _context.clock().now();
        resetActivityTimer();
        synchronized (_connectLock) {_connectLock.notifyAll();}
    }

    /**
     * <p>Wait for the connection to be established, with the option's connectTimeout.
     */
     void waitForConnect() {
         waitForConnect(0);
     }

    /**
     * <p>Wait for the connection to be established, but no longer than timeoutMs.
     * If the connection fails or the timeout is exceeded, sets _connectionError.
     * @param timeoutMs max wait in ms; if &lt;= 0 uses the connection option's connectTimeout
     */
      void waitForConnect(int timeoutMs) {
          long desired = timeoutMs > 0 ? timeoutMs : _options.getConnectTimeout();
          boolean hasTimeout = desired > 0;
          // Apply network-condition multiplier from the Tuner so fast networks
          // fail fast and slow networks have enough time for retransmits, and keep
          // the same computation available to the SYN give-up budget (getMaxSynSends()).
          long totalTimeout = hasTimeout ? computeEffectiveConnectTimeout(desired,
                              getConnectTimeoutMultiplier(), getMaxConnectTimeout()) : 0;
          long start = _context.clock().now();
          long expiry = hasTimeout ? start + totalTimeout : 0;
          String peerName = getRemotePeerString();
          // Throttled per destination, not per attempt: a blocking connect to a peer
          // that never answers writes this row once per attempt, and the attempt count
          // is not the finding - the give-up row below is. Measured on a live router on
          // 2026-12-23, one unreachable peer wrote 294 of these in 20 minutes while
          // every one of its connects ended the same way.
          _log.infoThrottled(connectWaitKey(remoteTag()),
                             connectWaitLine(peerName, hasTimeout ? totalTimeout : 0));
          while (true) {
              if (_connected.get() && (_receiveStreamId.get() > 0) && (_sendStreamId.get() > 0)) {
                  // DEBUG, not INFO: waitForConnect() is only ever called from
                  // ConnectionManager.connect(), and that call reports the same opened
                  // connect, to the same destination, with the same elapsed time, at
                  // INFO. A successful connect was therefore written twice - 253 pairs
                  // in one 15-minute window - and the second row added no fact the
                  // first did not carry. The wait entry above and the give-up entry
                  // below stay at INFO: one names the budget being waited on, the other
                  // is this waiter's own verdict, which the caller does not report.
                  if (_log.shouldDebug()) {
                      _log.debug(connectDoneLine(peerName, _context.clock().now() - start, false));
                  }
                  return;
              }
              if (_connectionError != null) {
                  return;
              }
              if (!_connected.get()) {
                  if (_connectionError == null) {
                      _connectionError = "Connection failed";
                  }
                  return;
              }
              if (hasTimeout) {
                  long timeLeft = expiry - _context.clock().now();
                  if (timeLeft <= 0) {
                      if (_connectionError == null) {
                          _connectionError = ERR_CONNECTION_TIMED_OUT;
                          disconnect(false);
                      }
                      if (_log.shouldInfo()) {
                          _log.info(connectDoneLine(peerName,
                                                    _context.clock().now() - start, true));
                      }
                      return;
                  }
                  try {
                      synchronized (_connectLock) { _connectLock.wait(Math.min(timeLeft, 1000)); }
                  } catch (InterruptedException ie) {
                      _connectionError = ERR_CONNECT_INTERRUPTED;
                      Thread.currentThread().interrupt();
                      return;
                  }
              } else {
                  try {
                      synchronized (_connectLock) { _connectLock.wait(60000); }
                  } catch (InterruptedException ie) {
                      _connectionError = ERR_CONNECT_INTERRUPTED;
                      Thread.currentThread().interrupt();
                      return;
                  }
              }
          }
      }

    /**
     * <p>The entry a blocking connect writes while it waits, naming how long it is
     * prepared to wait for the handshake to finish.
     *
     * @param peer the remote peer as the bracketed hash truncation
     * @param timeoutMs the wait budget in ms, 0 if the wait is unbounded
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String connectWaitLine(String peer, long timeoutMs) {
        return "Waiting for the connection to open " + peer + " -> " +
               (timeoutMs > 0 ? "Timeout: " + DataHelper.formatDuration(timeoutMs)
                              : "No timeout");
    }

    /**
     * <p>The throttle key for the blocking-connect wait entry: one per remote
     * destination, so a peer that never answers writes one row and counts the rest.
     * <p>The key must not carry anything that varies per attempt - the wait budget is
     * recomputed from the Tuner multiplier on every call, so a key built from it would
     * never repeat and the throttle would be a no-op.
     *
     * @param remoteTag the remote peer's truncated hash from {@link #remoteTag()}
     * @return a key that does not vary per occurrence, as {@link Log#infoThrottled}
     *         requires
     * @since 0.9.72+
     */
    static String connectWaitKey(String remoteTag) {
        return "connect-wait-" + remoteTag;
    }

    /**
     * <p>The entry for the end of a blocking connect's wait, whether it ended with
     * a connection or with the timeout giving up.
     *
     * @param peer the remote peer as the bracketed hash truncation
     * @param elapsedMs ms spent waiting
     * @param timedOut true if the wait ran out instead of connecting
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String connectDoneLine(String peer, long elapsedMs, boolean timedOut) {
        return timedOut ? "Connection still not open " + peer +
                          " -> Gave up after: " + DataHelper.formatDuration(elapsedMs)
                        : "Connection opened while waiting " + peer +
                          " -> Took: " + DataHelper.formatDuration(elapsedMs);
    }

    /**
     * <p>The entry for a handshake that stops resending its synchronize packet
     * because the peer has never acknowledged it.
     * <p>The send count is the point of the line: it says whether the give-up
     * fired on the send budget or on the wall clock, and 18,727 of these entries
     * in one 80-minute log set carried neither number. Only the hard sends are
     * evidence of an unanswered SYN - see {@link #synHardSends}.
     * <p>Name the packet that went unanswered. A connection the peer opened never
     * sends a SYN at all - its sequence-0 packet is the SYN-ACK - so logging that
     * side as "SYN not acknowledged" describes the reverse of what died, and a
     * reader looking for a failed outbound connect finds a server connection
     * instead.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param inbound true for a connection the peer opened, where the packet
     *                going unanswered is our SYN-ACK
     * @param synSends hard SYN sends that went unanswered
     * @param softResends resends triggered by a soft failure, which never reached
     *                    the tunnel fabric and are not evidence of a dead path
     * @param ageMs how long the SYN has been unacknowledged
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String synGiveUpLine(String label, boolean inbound, int synSends,
                                int softResends, long ageMs) {
        String packet = inbound ? "SYN-ACK" : "SYN";
        return label + " -> " + packet + " not ACKed, closing" +
               " * " + packet + " sends: " + synSends + " * Soft resends: " + softResends +
               " * Age: " + DataHelper.formatDuration(ageMs);
    }

    /**
     * <p>The entry for a handshake give-up where both ends are destinations of this
     * router - a loopback handshake, the proxy fetching from a site hosted here.
     * <p>Which leg died is the whole finding, and nothing else in the log says it. On
     * a connection we opened the packet that went unanswered is our SYN, so the leg
     * that failed is our own outbound path to the hosted destination; on a connection
     * the peer opened it is our SYN-ACK, so the leg that failed is the hosted
     * destination's outbound path back to us. Measured on a live router on 2026-12-23,
     * 64 SYNs reached a hosted destination while 40 client connects gave up waiting for
     * the SYN-ACK to come back - the return leg, not the outbound one.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param inbound true for a connection the peer opened, where the packet going
     *                unanswered is our SYN-ACK and the failed leg is the return path
     * @param synSends hard sends of that packet that went unanswered
     * @param ageMs how long that packet has been unacknowledged
     * @return the log entry, never null, wrapped onto one continuation line
     * @since 0.9.72+
     */
    static String loopbackGiveUpLine(String label, boolean inbound, int synSends, long ageMs) {
        return label + " -> Loopback handshake died on the " +
               (inbound ? "return path" : "outbound path") +
               "\n* Unanswered: " + (inbound ? "SYN-ACK" : "SYN") +
               " * Sends: " + synSends + " * Age: " + DataHelper.formatDuration(ageMs);
    }

    /**
     * <p>The entry for spending a handshake's one outbound-tunnel rotation.
     * <p>The budget left is the point of the line: it says whether the rotation
     * can ride a tunnel the pool already holds or has to start a build this
     * handshake will not live to see.
     * <p>Name the packet that went unanswered. On a connection the peer opened,
     * the sequence-0 packet is our SYN-ACK, and the fresh outbound tunnel exists
     * to carry that SYN-ACK - "SYN unacked" on that side reads as a failed
     * outbound connect, which is the opposite connection.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param inbound true for a connection the peer opened, where the packet
     *                going unanswered is our SYN-ACK
     * @param sends sends of that packet so far
     * @param roomMs SYN-phase budget left, in ms, when the rotation was claimed
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String synRotationLine(String label, boolean inbound, int sends, long roomMs) {
        String packet = inbound ? "SYN-ACK" : "SYN";
        return label + " -> Rotating the outbound tunnel"
               + "\n* Reason: " + packet + " unanswered * Sends: " + sends
               + " * Budget left: " + DataHelper.formatDuration(roomMs);
    }

    /**
     * <p>The entry for a stalled established connection rotating its outbound tunnel.
     * <p>The run length and the firing count are what make the line actionable:
     * they say whether this is one lost packet or a tunnel that is not carrying
     * anything, and the rotation is the router's answer to the second case.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param ageMs how long the connection has gone without forward ACK progress
     * @param firings retransmit timer firings in that run
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String stallRotationLine(String label, long ageMs, int firings) {
        return label + " -> Rotating the outbound tunnel"
               + "\n* Reason: No forward ACK progress * Age: " + DataHelper.formatDuration(ageMs)
               + " * Retransmits: " + firings;
    }

    /**
     * <p>The entry for a stall episode that has spent its whole rotation allowance and
     * is still stuck.
     * <p>This is the row the application's patience is measured against. The rotations
     * are counted as a rate stat and the episode as another, so without this line a
     * router reports that a stream asked for six tunnels and stayed stuck only as two
     * unrelated numbers; the row names the stream, how many tunnels it spent, and how
     * long it has been waiting, which is what says whether the wait is worth continuing
     * or the path is simply gone.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param ageMs how long the connection has gone without forward ACK progress
     * @param rotations outbound tunnels this episode has already asked for
     * @param firings retransmit timer firings in the current run
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String stallExhaustedLine(String label, long ageMs, int rotations, int firings) {
        return label + " -> Rotation allowance spent, the path still does not answer"
               + "\n* Rotations: " + rotations + " * Age: " + DataHelper.formatDuration(ageMs)
               + " * Retransmits: " + firings;
    }

    /**
     * <p>The words for why a stream is being hard-disconnected, for the arrow of the
     * disconnect line. A caller that decided the reason names it; otherwise the
     * error recorded on the connection is the reason, with the
     * {@code "Connection failed: "} or {@code "Connection timed out: "} prefix the
     * {@code ERR_} constants carry for the application dropped - the arrow already
     * says the connection failed. Without either, the line says so rather than
     * naming a rule nobody recorded.
     * <p>The words name the condition and nothing else. The destination is the subject of
     * the line they follow ("Hard disconnect from [xxxxxxxx] -> ..."), so a phrase that
     * points back at it spends columns on what the reader is already looking at.
     *
     * @param cause a reason named by the caller that decided to disconnect, may be null
     * @param error the error recorded on the connection, may be null
     * @return the reason to log, never null
     * @since 0.9.72+
     */
    static String hardDisconnectCause(String cause, String error) {
        String rv = cause != null && !cause.isEmpty() ? cause : error;
        if (rv == null || rv.isEmpty()) {return "No cause recorded on the connection";}
        if (ERR_RETRANSMIT_LIMIT.equals(rv)) {return "Retransmission limit reached";}
        if (ERR_PEER_SILENT.equals(rv)) {return "Peer silent for the full inactivity window";}
        if (ERR_SYN_NOT_ACKNOWLEDGED.equals(rv)) {return "SYN not acknowledged";}
        if (ERR_NO_LEASESET.equals(rv)) {return "No LeaseSet";}
        if (ERR_CONNECTION_REFUSED.equals(rv)) {return "Closed by remote before establishment";}
        if (ERR_CONNECTION_TIMED_OUT.equals(rv)) {return "Timed out while connecting";}
        return rv;
    }

    /**
     * <p>The entry one hard disconnect writes.
     * <p>The RESET is what a hard disconnect <em>is</em>, so it is not a finding
     * worth a segment, and every caller except {@code ConnectionManager} drops
     * the connection - the clause is written only for the caller that kept it and
     * owes {@link #disconnectComplete()}. What is left is the peer and the cause,
     * which is the whole reason the line exists, and the entry plus its
     * suppression tally now fits one row.
     *
     * @param peerTag the remote peer as {@link #getRemotePeerString()} renders it
     * @param cause the reason from {@link #hardDisconnectCause(String, String)}
     * @param removeFromConMgr true if the connection manager drops this connection
     * @return the single-line entry, e.g. {@code Hard disconnect from [abcdefgh]
     *         -> Data received after local close}
     * @since 0.9.72+
     */
    static String hardDisconnectLine(String peerTag, String cause, boolean removeFromConMgr) {
        return "Hard disconnect from " + peerTag + " -> " + cause +
               (removeFromConMgr ? "" : " * " + disconnectManagerClause(false));
    }

    /**
     * <p>The entry for a hard disconnect that cut a transfer short with data still
     * unacknowledged.
     * <p>The cause alone is not enough to act on. {@code Retransmission limit reached}
     * says the give-up fired but not how much of the entity was served or whether the
     * router was mid-recovery when it fired, and those are the two facts that decide
     * whether the next step is a longer budget or a different path. A mid-body stall
     * ends here rather than on the clean-close path, which is why the clean-close row
     * never described the fetches that actually failed.
     *
     * @param peerTag the remote peer as {@link #getRemotePeerString()} renders it
     * @param cause the reason from {@link #hardDisconnectCause(String, String)}
     * @param removeFromConMgr true if the connection manager drops this connection, in
     *                         which case no clause is written
     * @param outstanding packets sent and not acknowledged, 1 or more
     * @param bytesSent bytes the stream sent over its lifetime, including resends
     * @param peerSilentMs ms since the last packet came from the peer, from
     *                     {@link #peerSilenceMs(String, long, long)} - a negative
     *                     value writes no segment at all
     * @param stallOpen true when a retransmit-stall episode was open at the close
     * @return the entry, with the cause on the first line and the values on one
     *         continuation line
     * @since 0.9.72+
     */
    static String hardDisconnectBacklogLine(String peerTag, String cause,
                                            boolean removeFromConMgr, int outstanding,
                                            long bytesSent, long peerSilentMs,
                                            boolean stallOpen) {
        return "Hard disconnect from " + peerTag + " -> " + cause +
               "\n* Outstanding: " + ConnectionPacketHandler.packets(outstanding) + " * Sent: " +
               DataHelper.formatSize(bytesSent) +
               (peerSilentMs >= 0 ? " * Peer silent: " + DataHelper.formatDuration(peerSilentMs) : "") +
               " * Retransmit stall: " + (stallOpen ? "Open" : "None") +
               // The values already fill the line; the manager clause is only
               // owed by the one caller that kept the connection, so it gets its own.
               (removeFromConMgr ? "" : "\n* " + disconnectManagerClause(false));
    }

    /**
     * <p>How long the peer has been silent, for the row that reports it, or -1
     * when the cause of the disconnect makes the question meaningless.
     * <p>A close caused by data that <em>arrived</em> is a close with a peer that
     * was not silent at all, so the row printed {@code Peer silent: 0ms} beside
     * {@code Data received after local close} - 16 of them in 11h28m on a live
     * router, and a reader cannot tell whether the peer went quiet or answered the
     * moment we hung up. A send failure is the other case: there the zero is the
     * finding, since the peer is answering fine and our own write is what failed,
     * so only the receipt cause writes no segment.
     *
     * @param cause the reason from {@link #hardDisconnectCause(String, String)}
     * @param now the current time, per the router clock
     * @param lastReceivedOn when the last packet arrived, 0 when none ever did
     * @return ms since the peer was last heard from, or -1 for a receipt cause
     * @since 0.9.72+
     */
    static long peerSilenceMs(String cause, long now, long lastReceivedOn) {
        return CAUSE_DATA_AFTER_LOCAL_CLOSE.equals(cause) ? -1 : Math.max(0, now - lastReceivedOn);
    }

    /**
     * <p>The connection-manager half of a disconnect entry. The clean-disconnect
     * path reports both halves; the hard-disconnect path writes it only for the
     * caller that kept the connection, since every other caller drops it.
     * Printing the boolean would read as "true" where the reader needs to know
     * whether the manager dropped the connection.
     *
     * @param removeFromConMgr true if the connection manager dropped it, false
     *                         if the caller kept it and owes a
     *                         {@link #disconnectComplete()} call later
     * @return the clause, never null
     * @since 0.9.72+
     */
    static String disconnectManagerClause(boolean removeFromConMgr) {
        return removeFromConMgr ? "Removed from Connection Manager"
                                : "Not removed from Connection Manager";
    }

    /**
     * <p>Whether a close ended a transfer with data still unacknowledged.
     * <p>A close happens thousands of times an hour on a router doing short proxied
     * fetches, and it is only a finding when the stream was established - something was
     * acknowledged, so there was a transfer to end - and packets we had sent were still
     * unacknowledged when it closed. A connect that was never established and is then
     * closed cleanly is a caller changing its mind, not a truncated transfer.
     * <p>Both close exits reach this guard through {@link #closeBacklogClass}, so the
     * clean-close count and the hard-disconnect count describe the same condition and
     * can be added.
     *
     * @param established true when at least one outbound packet has been acknowledged
     * @param outstanding packets sent and not yet acknowledged at the moment of the
     *                    close, before the caller's own CLOSE is queued
     * @return true when the close ended a transfer with data still on the wire
     * @since 0.9.72+
     */
    static boolean closeEndsWithBacklog(boolean established, int outstanding) {
        return established && outstanding > 0;
    }

    /**
     * <p>How many packets a close's own handshake can leave unacknowledged while the
     * transfer it closes was served in full.
     * <p>Two: our CLOSE, and at most one data or CLOSE packet still in flight behind it.
     * Measured on a live router on 2026-12-23, the whole population of hard closes
     * carrying a backlog - 785 in 13 minutes - sat at 1 or 2 outstanding packets with
     * 870 bytes to 4.8 Ki sent and the peer silent 0-2 ms, which is a close handshake,
     * not a truncated transfer. Anything past this count was cut short by something.
     *
     * @since 0.9.72+
     */
    static final int CLOSE_HANDSHAKE_PACKETS = 2;

    /**
     * <p>Backlog class: the fabric or the peer ended the stream - a spent retransmit
     * budget, a peer that answered nothing, or a send the router could not carry.
     *
     * @since 0.9.72+
     */
    static final String BACKLOG_PATH = "path";

    /**
     * <p>Backlog class: a retransmit-stall episode was open when the stream closed, so
     * the router was mid-recovery on another tunnel and never got back to the data.
     *
     * @since 0.9.72+
     */
    static final String BACKLOG_STALL = "stall";

    /**
     * <p>Backlog class: neither of the above - the stream had a backlog larger than its
     * own close handshake and no path verdict, so the application above streaming ended
     * a transfer the router was still carrying.
     *
     * @since 0.9.72+
     */
    static final String BACKLOG_APP = "app";

    /**
     * <p>Whether a close reason names the path, rather than the peer's protocol or the
     * application, as the actor that ended the stream.
     * <p>Only causes that can occur on an established stream are listed. The
     * connect-phase causes {@link #ERR_SYN_NOT_ACKNOWLEDGED}, {@link #ERR_NO_LEASESET},
     * {@link #ERR_CONNECTION_REFUSED} and {@link #ERR_CONNECTION_TIMED_OUT} describe a
     * connect that never had a transfer to truncate, and
     * {@link #closeEndsWithBacklog(boolean, int)} already excludes those.
     *
     * @param cause a reason named by the caller that decided to disconnect, may be null
     * @param error the error recorded on the connection, may be null
     * @return true when the reason is a path failure
     * @since 0.9.72+
     */
    static boolean isPathFailureCause(String cause, String error) {
        String rv = cause != null && !cause.isEmpty() ? cause : error;
        if (rv == null || rv.isEmpty()) {return false;}
        return ERR_RETRANSMIT_LIMIT.equals(rv) || ERR_PEER_SILENT.equals(rv) ||
               CAUSE_SEND_FAILED.equals(rv) || CAUSE_SYN_ACK_UNANSWERED.equals(rv);
    }

    /**
     * <p>Why a close that left data unacknowledged left it unacknowledged, or null when
     * the backlog is only the close's own handshake and nothing was cut short.
     * <p>{@link #closeEndsWithBacklog(boolean, int)} alone is not a finding: on a router
     * doing short proxied fetches it is satisfied by every ordinary close, because our
     * CLOSE packet is itself unacked data at the moment of the close. Measured on a live
     * router on 2026-12-23, that made up 785 of 785 backlog events in 13 minutes, and
     * the throttle they shared collapsed them to four rows - so the one case the row
     * exists for, a mid-body stall, was the least likely of the four to print.
     * <p>Ordering is deliberate. A path verdict is the actionable class and the stall
     * flag is already on the row, so a close that is both is filed as {@code path}.
     *
     * @param established true when at least one outbound packet has been acknowledged
     * @param outstanding packets sent and not yet acknowledged at the moment of the
     *                    close, before the caller's own CLOSE is queued
     * @param cause a reason named by the caller that decided to disconnect, may be null
     * @param error the error recorded on the connection, may be null
     * @param stallOpen true when a retransmit-stall episode was open at the close
     * @return {@link #BACKLOG_PATH}, {@link #BACKLOG_STALL} or {@link #BACKLOG_APP}, or
     *         null when the close carries no truncated transfer
     * @since 0.9.72+
     */
    static String closeBacklogClass(boolean established, int outstanding, String cause,
                                    String error, boolean stallOpen) {
        if (!closeEndsWithBacklog(established, outstanding)) {return null;}
        if (isPathFailureCause(cause, error)) {return BACKLOG_PATH;}
        if (stallOpen) {return BACKLOG_STALL;}
        return outstanding > CLOSE_HANDSHAKE_PACKETS ? BACKLOG_APP : null;
    }

    /**
     * <p>The throttle key for a hard disconnect: one per backlog class, so a class that
     * runs thousands an hour cannot collapse the rows of a class that runs a handful.
     * <p>The single backlog key measured live on 2026-12-23: 785 events in 13 minutes
     * printed four rows, one of them carrying {@code (1/356 shown)}. Every one of those
     * 356 was the benign close-handshake class, and the path-failure class the row was
     * written for shared the same budget - so the row that mattered was the least likely
     * of the four to survive its own throttle.
     * <p>The class is a bounded set of three tokens, not a per-connection value: a key
     * carrying a peer or a sequence number never repeats, which makes the throttle a
     * no-op while still looking like a throttle in the source.
     *
     * @param backlogClass the class from {@link #closeBacklogClass}, null when the close
     *                     carries no truncated transfer
     * @param sendReset true when the disconnect sends a RESET rather than nothing
     * @return a key that does not vary per occurrence, as {@link Log#infoThrottled}
     *         requires
     * @since 0.9.72+
     */
    static String hardDisconnectKey(String backlogClass, boolean sendReset) {
        if (backlogClass != null) {return "connHardDisconnectBacklog-" + backlogClass;}
        return sendReset ? "connHardDisconnectReset" : "connHardDisconnect";
    }

    /**
     * <p>The row for a clean close that ended a transfer with data still unacknowledged.
     * <p>The four values are the ones that decide what to do next. The outstanding
     * count and the bytes sent say how much of the entity was served; the peer silence
     * says whether the far end had gone quiet or was still answering when the close
     * happened; and the stall flag says whether the router was mid-recovery - a path
     * rotation in progress - or nothing was wrong with the path at all. Without the
     * last two, a close like this reads only as "the transfer stopped", which is the
     * question this row exists to answer.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param outstanding packets sent and not acknowledged, 1 or more
     * @param bytesSent bytes the stream sent over its lifetime, including resends
     * @param peerSilentMs ms since the last packet came from the peer
     * @param stallOpen true when a retransmit-stall episode was open at the close
     * @return the row, with the values on a continuation line
     * @since 0.9.72+
     */
    static String cleanCloseBacklogLine(String label, int outstanding, long bytesSent,
                                        long peerSilentMs, boolean stallOpen) {
        return label + " -> Established stream closed with data unacknowledged" +
               "\n* Outstanding: " + ConnectionPacketHandler.packets(outstanding) + " * Sent: " +
               DataHelper.formatSize(bytesSent) + " * Peer silent: " +
               DataHelper.formatDuration(peerSilentMs) +
               " * Retransmit stall: " + (stallOpen ? "Open" : "None");
    }

    /**
     * <p>The smallest remaining inactivity window the timer will wait out instead
     * of performing the inactivity action, in ms. It is the fuzz the timer is
     * built with, so it is the granularity at which the deadline is actually
     * maintained.
     *
     * @since 0.9.72+
     */
    static final long INACTIVITY_RESCHEDULE_FLOOR_MS = 5 * 1000;

    /**
     * <p>Whether a fired inactivity timer should wait out the time left on the
     * window instead of performing the inactivity action now.
     *
     * <p>{@code resetActivityTimer()} arms the deadline at
     * {@code inactivityTimeout + _randomWait}, and the event is built with a
     * 5-second fuzz, so a send shortly before the deadline refreshes the
     * activity timestamp without moving the timer. The fire then finds a hair
     * of the window left - 1 to 4,785ms, 2,907 times for one destination in a
     * live router's 133-minute window - and re-arming for that buys a second
     * timer fire, two more log lines, and an action that is seconds early
     * either way. Anything inside the fuzz is treated as elapsed.
     *
     * @param leftMs time left on the inactivity window when the timer fired,
     *               negative once it has passed
     * @return true to wait out {@code leftMs} rather than act now
     * @since 0.9.72+
     */
    static boolean inactivityWaitOut(long leftMs) {
        return leftMs > INACTIVITY_RESCHEDULE_FLOOR_MS;
    }

    /**
     * <p>Pure decision: the inactivity window has elapsed and the disconnect action
     * is configured - does the stream still have data on our side that the
     * application has not read?
     * <p>A remote that has sent nothing for the window while we are still
     * holding unread bytes is not evidence about the path. We are the side that
     * cannot take more: the receive buffer holds what the application has not
     * consumed, and the sender's own estimate of our room runs down to match it.
     * Ending the stream there throws away a transfer the fabric already
     * delivered, and the application has to reconnect and re-request it - the
     * shape a large download dies in.
     * <p>Holding is bounded: the buffer is capped, so the memory is not open
     * ended, and a remote that is genuinely gone closes the stream with its own
     * inactivity timer, which we then read as a close rather than a timeout.
     *
     * @param readyBytes bytes received and ready but not yet read, from
     *                   {@link MessageInputStream#getTotalReadySize()}
     * @return true to re-arm the timer instead of disconnecting
     * @since 0.9.72+
     */
    static boolean inactivityHoldsForUnreadData(long readyBytes) {
        return readyBytes > 0;
    }

    /**
     * <p>The row for an inactivity timeout that did not close the stream because
     * the application still has unread data in hand. The unread count is the
     * number that says how far behind the reader is, which is what separates a
     * slow application from a dead path.
     *
     * @param label the connection's {@link #shortLabel()} prefix
     * @param readyBytes bytes received and ready but not yet read
     * @param windowMs the inactivity window that elapsed
     * @return the log row, with the values on a continuation line
     * @since 0.9.72+
     */
    static String inactivityHoldLine(String label, long readyBytes, long windowMs) {
        return label + " -> Inactivity window elapsed, holding for unread data" +
               "\n* Unread: " + readyBytes + " bytes * Window: " +
               DataHelper.formatDuration(windowMs);
    }

    /** <p>Reset activity timer. */
    private void resetActivityTimer() {
        long howLong = _options.getInactivityTimeout();
        if (howLong <= 0) {return;}
        howLong += _randomWait; // randomize it a bit, so both sides don't do it at once
        _activityTimer.reschedule(howLong, false); // use the later of current and previous timeout
    }

    /** <p>Activity timer. */
    private class ActivityTimer extends SimpleTimer2.TimedEvent {
        /**
         * <p>Registers the inactivity event on the connection timer with a 5 second fuzz.
         */
        public ActivityTimer() {
            super(_timer);
            // Sloppy timer, don't reschedule unless at least 5s later. The floor
            // in inactivityWaitOut() is this same number, and they have to stay
            // equal: the fuzz is why a fire can find a hair of the window left.
            setFuzz((int) INACTIVITY_RESCHEDULE_FLOOR_MS);
        }
        /**
         * <p>Perform the configured inactivity action.
         */
        public void timeReached() {
            debugPeriodic("inactivity-fire",
                          shortLabel() + " -> Inactivity timer fired");
            // uh, nothing more to do...
            if (!_connected.get()) {
                if (_log.shouldDebug()) {
                    _log.debug("Inactivity timeout on " + getRemotePeerString() +
                               " -> Connection already closed, nothing to do");
                }
                return;
            }
            // we got rescheduled already
            long left = getTimeLeft();
            if (inactivityWaitOut(left)) {
                debugPeriodic("inactivity-reschedule",
                              shortLabel() + " -> Rescheduled * Time left: " +
                              DataHelper.formatDuration(left));
                schedule(left);
                return;
            }
            // Check if the remote has been silent for the full inactivity window.
            // getTimeLeft() uses getLastActivityOn() (max of send+receive), so
            // during retransmits _lastSendTime refreshes and the timer stays alive.
            // This secondary check catches a dead remote even while we are still
            // sending: if we haven't RECEIVED anything for the full timeout, the
            // remote is gone regardless of our outbound activity.
            if (getUnackedPacketsSent() > 0 &&
                !remoteSilentTooLong(_lastReceivedOn, silenceWindowMs(),
                                     _context.clock().now())) {
                if (_log.shouldDebug()) {
                    _log.debug("Inactivity timeout on " + getRemotePeerString() +
                               " -> Unacked packets and peer not silent\n* Keeping the connection open");
                }
                return;
            }
            // this shouldn't have been scheduled
            if (_options.getInactivityTimeout() <= 0) {
                if (_log.shouldDebug()) {
                    _log.debug("Inactivity timeout on " + getRemotePeerString() +
                               " -> Timeout disabled, ignoring the event");
                }
                return;
            }

            debugPeriodic("inactivity-action",
                          shortLabel() + " -> Inactivity window elapsed * Action: " +
                          inactivityActionName(_options.getInactivityAction()));

            // bugger it, might as well do the hard work now
            switch (_options.getInactivityAction()) {
                case ConnectionOptions.INACTIVITY_ACTION_NOOP:
                    if (_log.shouldInfo()) {
                        _log.info("Inactivity timeout on " + getRemotePeerString() +
                                  " -> No action configured, keeping the connection");
                    }
                    break;
                case ConnectionOptions.INACTIVITY_ACTION_SEND:
                    if (_closeSentOn.get() <= 0 && _closeReceivedOn.get() <= 0) {
                        // No line of its own: the action line above already names
                        // what is about to be sent, and this one wrote 5,464 INFO
                        // lines for a single destination in 133 minutes.
                        _receiver.send(null, 0, 0, true);
                        break;
                    } // else fall through
                case ConnectionOptions.INACTIVITY_ACTION_DISCONNECT:
                    // fall through
                default:
                    // The application has not read what we already have, so the
                    // remote's silence is not evidence about the path - our own
                    // buffer is the thing that can be holding the transfer.
                    // Re-arm and let the application catch up instead of ending a
                    // download the fabric already delivered. 216 inactivity
                    // closes fired in a 57-minute window; the row below makes the
                    // ones this hold catches countable.
                    long unread = _inputStream.getTotalReadySize();
                    if (inactivityHoldsForUnreadData(unread)) {
                        _log.infoThrottled("connInactivityHeld",
                                           inactivityHoldLine(shortLabel(), unread,
                                                              silenceWindowMs()));
                        resetActivityTimer();
                        return;
                    }
                    // One record for the event, not two: a class at DEBUG passes the
                    // INFO record too, so the separate counters record was a second
                    // line for the same timeout, and it divided the timeout by 1000
                    // by hand, which printed "0s" for any sub-second setting.
                    if (_log.shouldInfo()) {
                        long now = _context.clock().now();
                        _log.info(shortLabel() + " -> Closing inactive connection" +
                                  "\n* Timeout: " + DataHelper.formatDuration(_options.getInactivityTimeout()) +
                                  " * Last sent: " + DataHelper.formatDuration(now - _lastSendTime) +
                                  " * Last received: " + DataHelper.formatDuration(now - _lastReceivedOn));
                    }

                    IOException ioe = new IOException("Inactivity timeout");
                    _inputStream.streamErrorOccurred(ioe);
                    _outputStream.streamErrorOccurred(ioe);
                    // Name the reason on the connection as well as on the two streams.
                    // disconnect() writes its row from what the connection carries, and
                    // the INFO row above this is not a level this router runs at, so the
                    // only thing an operator saw of 262 of these in 11 minutes was that a
                    // stream had been torn down.
                    setDisconnectCause(CAUSE_INACTIVITY_TIMEOUT);
                    // Clean disconnect if we have already scheduled one
                    // (generally because we already sent a close)
                    disconnect(_disconnectScheduledOn.get() > 0);
                    break;
            }
        }

        /**
         * <p>Time left before the inactivity timeout.
         * @return the time left
         */
        public final long getTimeLeft() {
            if (getLastActivityOn() > 0) {
                return getLastActivityOn() + _options.getInactivityTimeout() - _context.clock().now();
            } else {
                return _createdOn + _options.getInactivityTimeout() - _context.clock().now();
            }
        }
    }

    /**
     * <p>Input stream that the local peer receives data on.
     *
     * @return the inbound message stream, non-null
     */
    public MessageInputStream getInputStream() {return _inputStream;}

    /**
     * <p>Output stream that the local peer sends data to the remote peer on.
     *
     * @return the outbound message stream, non-null
     */
    public MessageOutputStream getOutputStream() {return _outputStream;}

    /**
     * <p>Receive/send stream IDs as {@code "recv/send"}, {@code "Unknown"} when
     * not yet assigned.
     *
     * @return the receive and send stream IDs joined with a slash, never null
     */
    String streamIds() {
        long r = _receiveStreamId.get();
        long s = _sendStreamId.get();
        return (r > 0 ? Packet.toId(r) : "Unknown") + '/' + (s > 0 ? Packet.toId(s) : "Unknown");
    }

    /**
     * <p>Our end of the connection, as the bracketed eight-character base32 the console
     * log linkifier parses as a lease set, so a log line names which of this router's
     * services owns the stream.
     * <p>Bracketed: the peer's tag beside it in the same subject already is, and an
     * unbracketed hash is dead text in the log page - the reader sees two identifiers
     * and only one of them resolves. {@code unknown} until the session has a local
     * destination, never an empty pair of brackets the linkifier would misread.
     *
     * @return the tag, {@code [xxxxxxxx]}, or {@code [unknown]}
     * @since 0.9.72+ (bracketed; the earlier form left the hash bare)
     */
    private String localTag() {
        return destTag(_session.getMyDestination());
    }

    /**
     * <p>A local destination as the bracketed eight-character base32 the console log
     * linkifier parses as a lease set.
     * <p>Bracketed: the peer's tag beside it in the same subject already is, and an
     * unbracketed hash is dead text in the log page - the reader sees two identifiers
     * and only one of them resolves. A destination that is missing, or whose hash cannot
     * be read yet, degrades to a word rather than to "null" or an empty pair of brackets
     * the linkifier would misread.
     *
     * @param local the session's local destination, null tolerated
     * @return the tag, {@code [xxxxxxxx]}, or {@code [unknown]}
     * @since 0.9.72+
     */
    static String destTag(Destination local) {
        String b32 = null;
        if (local != null) {
            try {
                Hash h = local.calculateHash();
                b32 = h != null ? h.toShortBase32() : null;
            } catch (IllegalStateException e) {
                // A destination whose keys and certificate are not filled in yet:
                // calculateHash() throws rather than returning null. There is no
                // hash to name, which is what the word below says.
            }
        }
        return '[' + (b32 != null ? b32 : "unknown") + ']';
    }

    /**
     * <p>One-line identity for log lines that have to stay short: which of this
     * router's services owns the stream, and the peer at the other end.
     * {@link #toString()} is a multi-line diagnostic dump, and a per-event line
     * built from it buries the log — the tail loss probe alone emitted 17,700
     * dumps in one log rotation.
     *
     * @return a single-line label, e.g. {@code Connection [462diuko] to [4bpcp4fm]}
     * @since 0.9.72+
     */
    String shortLabel() {
        return shortLabel(localTag(), getRemotePeerString(), _isInbound);
    }

    /**
     * <p>The two ends of a connection, ordered by who opened it.
     * <p>The pair used to be two segments — {@code From: [x] * To: [y]} — and a row that
     * opens with segments has no subject: the reader meets two identifiers before any
     * words, and the arrow then points from values at an outcome. 33 rows in a
     * 21-minute window on a live router opened this way, "From: [x] * To: [y] ->
     * Established stream given up, closing" among them. Naming the object gives those
     * rows a subject, and ordering the pair by direction says which end opened a stream
     * we are tearing down — the old form named our own destination first whatever the
     * direction was.
     * <p>The stream-ID pair stays out: it is raw base64 sitting between the two bracketed
     * hashes that already identify the connection, and {@link #toString()} carries it for
     * the times the IDs themselves matter.
     *
     * @param localTag our end, bracketed, as {@link #localTag()} renders it
     * @param remoteTag the peer's end, bracketed, as {@link #getRemotePeerString()}
     *                  renders it
     * @param inbound true when the peer opened this connection - the pair is then
     *                ordered from the peer, not from us
     * @return the label, on one line, never null
     * @since 0.9.72+
     */
    static String shortLabel(String localTag, String remoteTag, boolean inbound) {
        return inbound ? "Connection " + remoteTag + " to " + localTag
                       : "Connection " + localTag + " to " + remoteTag;
    }

    /**
     * <p>Human-readable summary of this connection.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append("Connection ").append(localTag()).append(": ").append(streamIds());
        if (_isInbound) {buf.append(" from ");}
        else {buf.append(" to ");}
        Destination remotePeer = getRemotePeer();
        if (remotePeer != null) {buf.append("[").append(remotePeer.calculateHash().toShortBase32()).append("]");}
        else {buf.append("Unknown");}
        long now = _context.clock().now();
        // Gated on debug, not info. toString() is called by whatever log line or
        // exception message happens to name a connection, so at info this block
        // emitted a full per-stream report for every one of those - 27064 lines in
        // six hours, which buried the diagnostics the log exists to carry. It is
        // detail for investigating one connection, which is what debug is for.
        if  (_log.shouldDebug()) {
            // Two bullets per group, not one: with the values filled in, a single
            // line for the window and timing state ran to 116 characters and the
            // counters to 125, both past the house limit.
            buf.append("\n* Up: ").append(DataHelper.formatDuration(now - _createdOn))
               .append(" * Window size: ").append(_options.getWindowSize()).append(" messages")
               .append(" * Congestion window: ").append(_congestionWindowEnd - _highestAckedThrough.get()).append(" messages")
               .append("\n* RTT: ").append(_options.getRTT()).append("ms")
               .append(" * RTO: ").append(_options.getRTO()).append("ms")
            // not synchronized to avoid some kooky races
               .append(" * UnACKed out: ").append(_outboundPackets == null ? 0 : _outboundPackets.size())
               .append(" * UnACKed in: ").append(getUnackedPacketsReceived());
            int missing = 0;
            long[] nacks = _inputStream.getNacks();
            if (nacks != null) {
                missing = nacks.length;
                // A bracketed count reads as a broken link in the log viewer, and
                // the number is a count of messages, not a hash.
                buf.append(" * Missing: ").append(missing).append(" messages");
            }
            buf.append("\n* Sent: ").append(1 + _lastSendId.get())
               .append(" * Received: ").append(1 + _inputStream.getHighestBlockId() - missing)
               .append(" * ACKThru: ").append(_highestAckedThrough.get())
               .append("\n* SSThresh: ").append(_ssthresh).append(" messages")
               .append(" * MinRTT: ").append(_options.getMinRTT()).append("ms")
               .append(" * MaxWin: ").append(_options.getMaxWindowSize()).append(" messages")
               .append(" * MTU: ").append(_options.getMaxMessageSize()).append("B");
            if (getResetSent())
                buf.append("\n* Reset sent: ").append(DataHelper.formatDuration(now - getResetSentOn())).append(" ago");
            if (getResetReceived())
                buf.append(" * Reset received: ").append(DataHelper.formatDuration(now - getResetReceivedOn())).append(" ago");
            if (getCloseSentOn() > 0) {
                long timeSinceClose = now - getCloseSentOn();
                buf.append("\n* Close sent: ")
                   .append(DataHelper.formatDuration(timeSinceClose))
                   .append(" ago");
            }
            if (getCloseReceivedOn() > 0)
                buf.append(" * Close received: ").append(DataHelper.formatDuration(now - getCloseReceivedOn())).append(" ago");
        }
        return buf.toString();
    }

    /**
     * <p>Tail Loss Probe: fire at ~2*RTT to detect loss before the RTO timer.
     * Re-sends the oldest unacked packet as a probe. If the original was lost,
     * the probe fills the gap and the peer's ACK triggers fast recovery.
     * If the original was delivered, the duplicate triggers ackImmediately().
     * <p>
     * Re-armed in ackPackets() whenever the head of the window is stuck while
     * later packets are ACKed, so a single lost head-of-line packet is probed
     * at ~2*RTT instead of waiting on an RTO that partial-ACK push-back keeps
     * deferring. Does NOT trigger congestion control (probe may not be lost).
     */
    private class TLProbeEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Whether a probe is already scheduled. Every read and write,
         * including the clear in timeReached(), happens under this event's
         * monitor — clearing it unlocked let a scheduleProbe() racing the
         * fire get dropped: the flag was still true for the scheduler, then
         * the fire cleared it, leaving nothing armed.
         */
        private boolean _pending;

        /** <p>The timer event that fires a throughput probe. */
        TLProbeEvent() { super(_timer); }

        /**
         * <p>Schedules a throughput probe.
         *
         * @param delayMs how long to wait before probing, in milliseconds
         */
        synchronized void scheduleProbe(int delayMs) {
            if (!_pending) {
                _pending = true;
                schedule(delayMs);
            }
        }

        /**
         * <p>Cancel the pending probe, if any.
         */
        @Override
        public synchronized boolean cancel() {
            _pending = false;
            return super.cancel();
        }

        /**
         * <p>Send the tail loss probe when the timer fires.
         */
        @Override
        public void timeReached() {
            synchronized (this) {
                _pending = false;
            }
            sendTLProbe();
        }
    }

    /**
     * <p>Send a tail loss probe: re-enqueue the oldest unacked packet.
     * No congestion control — TLP is a probe, not a confirmed loss.
     */
    private void sendTLProbe() {
        PacketLocal oldest = null;
        synchronized (_outboundPacketsLock) {
            TreeMap<Long, PacketLocal> ob = _outboundPackets;
            if (ob != null) {
                for (Map.Entry<Long, PacketLocal> e : ob.entrySet()) {
                    PacketLocal p = e.getValue();
                    // Skip packets already acked or cancelled (payload released back
                    // to the pool): resending a released packet is use-after-release.
                    if (p.getAckTime() > 0 || p.writeReleased())
                        continue;
                    oldest = p;
                    break;
                }
            }
            if (oldest == null) return;
        }
        // Re-check outside the lock, same use-after-release TOCTOU guard the
        // retransmit loop applies: an ack or cancel can release the payload
        // between the scan above and the enqueue here.
        if (oldest.writeReleased())
            return;
        if (_outboundQueue.enqueue(oldest)) {
            _unackedPacketsReceived.set(0);
            _lastSendTime = _context.clock().now();
            resetActivityTimer();
            // Counted apart from the send it adds to getNumSends(): a probe is a
            // loss hypothesis from the PTO timer, and it fires routinely on a
            // healthy connect, so the SYN-phase decision must be able to exclude
            // it (see synHardSends()).
            oldest.incrementTlpProbes();
            debugPeriodic("tlp-probe", shortLabel() + " -> Re-enqueued the oldest unacked packet as a "
                                   + "tail loss probe");
        }
    }

    /**
     * <p>A single retransmit timer for all packets.
     * See RFCs 5681 and 6298.
     *
     * @since 0.9.46
     */
    class RetransmitEvent extends SimpleTimer2.TimedEvent {

        /**
         * <p>Whether a timer event is pending. Every read and write happens
         * under this event's monitor — including the clear at the top of
         * timeReached() — so a schedule racing the pass cannot observe a
         * half-updated state.
         */
        private boolean _scheduled;

        /**
         * <p>True while a retransmit pass (timeReached) is executing. Kept under
         * this event's monitor so schedulers racing the pass can tell that
         * _scheduled == false is transient (the pass is mid-flight) rather
         * than "no timer pending, arm a fresh one the pass will overwrite".
         */
        private boolean _passRunning;

        /**
         * <p>Set when a caller armed a fresh timer while a pass was running.
         * The pass then skips its own end-of-pass re-arm, so a soft-failure
         * immediate retry or an ACK-anchored deadline is not clobbered by a
         * full-RTO push-back issued after the pass had already read the
         * schedule state.
         */
        private boolean _freshArmedDuringPass;

        /** <p>Retransmit event. */
        RetransmitEvent() {super(_timer);}

        /**
         * <p>Cancel the pending retransmission timer.
         */
        @Override
        public synchronized boolean cancel() {
            _scheduled = false;
            _softFailureResendPending.set(false);
            // _nextSendFreshConnection is left alone: it is a directive to the next
            // send, not scheduling state, and the send that reads it clears it.
            return super.cancel();
        }

        /**
         * <p>Schedule the retransmit timer if it is not already running.
         * While a pass is executing this reports "already running" without
         * arming: the pass re-arms at its end, or has been superseded by a
         * fresh arm which it then skips, so a caller racing the timer
         * cannot end up with two events queued.
         *
         * @param delay how long from now to wait before firing the retransmit
         *              (ms), normally the packet's timeout
         * @return true if the timer was armed, false if one was already
         *         running or a pass was mid-flight
         */
        public synchronized boolean scheduleIfNotRunning(long delay) {
            if (_scheduled || _passRunning) {return false;}
            _scheduled = true;
            schedule(delay);
            return true;
        }

        /**
         * <p>Force immediate reschedule with minimum delay, cancelling any
         * pending timer. Used by scheduleSoftFailureRetransmit() so that
         * a soft-failure notification triggers a retransmit without
         * waiting for the current RTO to elapse.
         * <p>
         * Unlike {@link #pushBackRTO}, this always schedules a new timer event
         * rather than relying on reschedule(..., false) which won't
         * shorten a running timer. If a pass is mid-flight it still fires a
         * fresh event, and marks that arm so the running pass skips its own
         * end-of-pass re-arm instead of overwriting this immediate one.
         */
        public synchronized void forceRescheduleNow() {
            super.cancel();
            _scheduled = true;
            if (_passRunning) {
                _freshArmedDuringPass = true;
            }
            schedule(0);
        }

        /**
         * <p>Push back the retransmission timeout to the given RTO.
         *
         * @param rto the new retransmission timeout (ms)
         */
        public synchronized void pushBackRTO(int rto) {
            if (!_scheduled) {
                _scheduled = true;
                schedule(rto);
            } else {
                reschedule(rto, false);
            }
        }

        /**
         * <p>Push back the retransmission timer to the given DELAY FROM NOW, but
         * allow the fire time to move EARLIER if the new deadline is earlier
         * than the currently scheduled one. RFC 6298 section 5.3 restarts the
         * timer at the full RTO on every new ACK; with trickle ACKs that keeps
         * deferring an overdue head-of-line retransmission indefinitely (the
         * mid-download freeze). Callers anchor the delay to the oldest unacked
         * packet's send time + RTO so the timer is guaranteed to fire.
         *
         * @param delayMs delay from now (the anchored deadline minus now); a
         *                value &lt;= 0 forces an immediate fire
         */
        public synchronized void pushBackRTOBounded(int delayMs) {
            if (delayMs <= 0) {
                forceRescheduleNow();
            } else if (!_scheduled) {
                _scheduled = true;
                if (_passRunning) {
                    _freshArmedDuringPass = true;
                }
                schedule(delayMs);
            } else {
                reschedule(delayMs, true);
            }
        }

        /**
         * <p>Re-arm the timer at the end of a retransmit pass. Skipped when a
         * caller armed a fresh event while the pass was running — a
         * soft-failure immediate retry or an ACK-anchored deadline — since
         * re-arming here would push that earlier fire time back out to a
         * full RTO and swallow the fast retry.
         *
         * @param rto the retransmission timeout to arm (ms)
         * @return true if the timer was re-armed by this call
         * @since 0.9.72+
         */
        synchronized boolean reArmAfterPass(int rto) {
            if (_freshArmedDuringPass) {
                _freshArmedDuringPass = false;
                return false;
            }
            pushBackRTO(rto);
            return true;
        }

        /**
         * <p>Retransmit packets and adjust congestion state when the timer fires.
         */
        @Override
        public void timeReached() {
            // Under the monitor: a sender racing this pass must never see a
            // bare "_scheduled == false" and arm an event this pass then
            // overwrites. _passRunning tells it the pass is mid-flight.
            synchronized (this) {
                _scheduled = false;
                _passRunning = true;
            }
            try {
                timeReachedInternal();
            } finally {
                synchronized (this) {
                    _passRunning = false;
                }
            }
        }

        /**
         * <p>The retransmit pass itself, split out of timeReached() so the
         * monitor-scoped bookkeeping around it stays legible. Runs with no
         * lock held.
         */
        private void timeReachedInternal() {
            // Is this pass soft-failure-triggered?  If so, resends of unacked
            // packets are tagged as soft and don't consume the hard retransmit
            // budget (see hardResendBudgetExceeded()). getAndSet so a soft tag
            // raised while this pass is starting cannot be swallowed.
            final boolean softPass = _softFailureResendPending.getAndSet(false);

           if (_resetSentOn.get() > 0 || _resetReceived.get() || _finalDisconnect.get()) {
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Rtx event after close or reset");
                }
                return;
            }

            // Liveness backstop and retransmit-stall detection
            boolean stallDetected = checkRetransmitStall();
            String backstopCause = checkLivenessBackstop();
            if (backstopCause != null) {
                // The backstop names which of its two conditions closed the stream -
                // a spent retransmit budget or a peer that answered nothing - so the
                // application and the disconnect row are told what actually happened.
                if (_connectionError == null) {setConnectionError(backstopCause);}
                recordPathFailure();
                disconnect(false);
                return;
            }
            if (stallDetected) {
                // The rotation is level-triggered, the warning edge-triggered. They
                // used to share the edge, so a log-volume rule capped the recovery at
                // one path change: the measured stall below retransmitted one packet
                // 60 times over 76s and moved tunnel once, at 31s, then sat on the
                // replacement for the remaining 45s. Arming on a spacing keeps one
                // warning line per episode and lets the stream keep trying tunnels.
                // The spacing is a firing count AND a clock: the count is the
                // evidence about the path, the clock is the rate, because a firing
                // count on a connection whose RTO comes from its own RTT sample is
                // a fraction of a second, not the 5.4s it measured on the paths
                // this was tuned against.
                int passes = _retransmitCount;
                long rotationNow = _context.clock().now();
                if (stallRotationDue(passes, _stallRotationAtPass, _stallRotations,
                                     STALL_ROTATION_PASSES, STALL_ROTATION_MAX,
                                     rotationNow, _stallRotationAtMs,
                                     STALL_ROTATION_MIN_SPACING_MS)) {
                    _stallRotations++;
                    _stallRotationAtPass = passes;
                    _stallRotationAtMs = rotationNow;
                    // Arm the fresh-tunnel flag the send path honours in
                    // PacketQueue.enqueue(), so the next packet of this pass -
                    // resends go through enqueue() too - leaves on a different tunnel.
                    setNextSendFreshConnection();
                    _context.statManager().addRateData("stream.con.stallRotation", 1);
                }
                // The allowance running out is a finding, not the absence of one: it
                // says this episode asked for STALL_ROTATION_MAX tunnels and the path
                // still did not answer, which is the evidence for whether rotating
                // helps at all. Reported once - the firing loop keeps running.
                if (stallExhaustedNow(_stallRotations, STALL_ROTATION_MAX,
                                      _stallExhaustedReported)) {
                    _stallExhaustedReported = true;
                    _context.statManager().addRateData("stream.con.stallRotationExhausted", 1);
                    // The spent allowance is the strongest evidence this connection has
                    // that the egress is the problem rather than one lost packet, so it is
                    // published as the stall mark the router reads: the next send for this
                    // destination prefers another tunnel, and the application's own retry -
                    // a proxy re-issuing a request, a client resuming a download - starts on
                    // a path that is not the one just spent. Mark only, no re-anchor: the
                    // give-up budget already running stays the clock that ends the episode,
                    // so publishing here cannot lengthen the hold.
                    publishStallSignal();
                    if (_log.shouldWarn()) {
                        long stallAge = getRetransmitStallAgeMs(_context.clock().now());
                        _log.warnThrottled("streaming-stall-exhausted",
                                           stallExhaustedLine(shortLabel(), stallAge,
                                                              _stallRotations, _retransmitCount));
                    }
                }
                if (shouldLogStallEdge(true, _retransmitStallLogged.get()) &&
                    _retransmitStallLogged.compareAndSet(false, true)) {
                    // One event per episode, on the same edge as the warning. The
                    // rotations this episode goes on to ask for are capped, so
                    // without this there is no denominator for them - see the
                    // constant's javadoc for the measurement that found that.
                    _context.statManager().addRateData(STAT_NO_ACK_PROGRESS, 1);
                    // The stall edge is the only signal an established connection
                    // gets that its outbound tunnel is the problem, and until now it
                    // was only ever logged: a measured IRC path carried 16 retransmit
                    // firings of one packet for 91s without a single packet coming
                    // back, and the application's own patience ran out first.
                    if (_log.shouldWarn()) {
                        _log.warnThrottled("streaming-no-ack-progress",
                                           stallRotationLine(shortLabel(),
                                                             getRetransmitStallAgeMs(_context.clock().now()),
                                                             _retransmitCount));
                    }
                }
            } else if (_retransmitStallLogged.compareAndSet(true, false)) {
                // What the episode cost and how it ended. The rotation counter is one
                // event per tunnel asked for, so it can only be read as a rate; this
                // is the per-episode distribution - how many tunnels a stream needed
                // before its path answered - which is the number that says whether a
                // smaller allowance would have cost anything. Zero is a real answer:
                // the stall cleared without changing path. The ACK path normally wins
                // this race; the pass is the fallback for progress recorded while a
                // pass was already running.
                endStallEpisode();
            }
            debugPeriodic("retx-pass", shortLabel() + " -> Retransmit timer fired, starting a retransmit pass");

            congestionOccurred();

            // 1. Empty-window guard, checked BEFORE any re-arm. If nothing is
            //    in flight there is nothing to retransmit and no timer to
            //    re-arm — the next send arms it via scheduleIfNotRunning().
            //    Re-arming first (as this used to) leaves a warn-every-RTO
            //    chain when the window emptied via a path that did not cancel
            //    the event. Exception: if a caller armed a fresh pass while
            //    this one ran (scheduleIfNotRunning defers to us while
            //    _passRunning is set), we own that arm — re-arm here or the
            //    packet that requested it is left un-timed.
            boolean freshDuringPass;
            synchronized (this) {
                freshDuringPass = _freshArmedDuringPass;
            }
            synchronized(_outboundPacketsLock) {
                TreeMap<Long, PacketLocal> ob = _outboundPackets;
                Map.Entry<Long, PacketLocal> e = ob == null ? null : ob.firstEntry();
                if (e == null) {
                    if (freshDuringPass) {
                        reArmAfterPass(retransmitArmDelayMs(_options.getRTO()));
                    } else if (_log.shouldWarn()) {
                        _log.warn(shortLabel() + " -> Retransmission timer hit but nothing transmitted");
                    }
                    return;
                }
            }

            // 2. RTO backoff: for established connections (ACK received), double RTO
            //    per RFC 6298 sec 5.5-5.6. For SYN-phase connections, no congestion
            //    to manage — keep RTO fixed so each retry gets the same window.
            //    SYN retries are bounded by getMaxSynSends(), scaled so the budget
            //    (sends * interval) covers the connect() window.
            if (_highestAckedThrough.get() >= 0) {
                if (_retransmitEvent.reArmAfterPass(_options.doubleRTO())) {
                    // Dark connection: re-arm the tail loss probe so a re-lost
                    // head-of-line packet is detected at ~2*RTT instead of waiting
                    // on the next, pushed-back RTO. Forward progress in ackPackets()
                    // still cancels/re-arms the probe as before.
                    _tlpEvent.scheduleProbe(getPTO());
                }
            } else {
                // SYN phase: fixed interval, no backoff. Evidence-gated + RTT-aware so the
                // interval tracks the measured path (packing more attempts into the connect
                // window on a healthy but slower-than-default fabric); with no evidence at
                // all it is shortened to fit the configured probe count inside the connect
                // window, never below SYN_RTO_MIN. Same helper as the arm that put the SYN
                // on the fabric, so the first gap and every later one match and the
                // SYN-phase budgets size against the cadence that actually runs.
                _retransmitEvent.reArmAfterPass(retransmitArmDelayMs(_options.getRTO()));
            }

            // 3. cut ssthresh to bandwidth estimate, window to 1
            List<PacketLocal> toResend = null;
            // Sampled before taking _outboundPacketsLock: getWindowCeiling()
            // locks the bandwidth estimator, and the nesting used elsewhere in
            // this class is _outboundPacketsLock -> estimator (the resend
            // section below calls _bwEstimator while holding the window lock),
            // so sampling inside would invert that order and extend the window
            // lock across the estimator call. The result only bounds the cut
            // below.
            final int ceiling = getWindowCeiling();
            synchronized(_outboundPacketsLock) {
                TreeMap<Long, PacketLocal> ob = _outboundPackets;
                Map.Entry<Long, PacketLocal> e = ob == null ? null : ob.firstEntry();
                if (e == null) {
                    // Emptied between the guard above and this lock; the
                    // re-arm already happened, the resend loop below is a
                    // no-op on an empty snapshot.
                    return;
                }

                // Cut the window on a timeout, and only once the connection has
                // proved it can carry anything at all - see cutsWindowOnLoss() - and
                // only when the cut gives up capacity the connection has not already
                // re-earned - see mayCutWindowOnLoss().
                final boolean forwardProgress = _highestAckedThrough.get() >= 0;
                final int wsize = _options.getWindowSize();
                if (cutsWindowOnLoss(forwardProgress) && mayCutWindowOnLoss(wsize, _lastCutWindow)) {
                    debugPeriodic("window-cut", shortLabel() + " -> Cutting SlowStartThreshold and Window");
                    long now = _context.clock().now();
                    _lossStrikes = decayLossStrikes(_lossStrikes, _lastLossStrikeTime, now, _options.getRTT());
                    _lossStrikes++;
                    _lastLossStrikeTime = now;
                    int strikes = _lossStrikes;
                    _lastCutWindow = wsize;
                    _caWindowAccumulator = ConnectionPacketHandler.caCreditAfterCut(_caWindowAccumulator);
                    int bwSsthresh = Math.max(bandwidthSsthreshAnchor(_bwEstimator.getBandwidthEstimate(), _options.getMinRTT(), 1, 2),
                                              graduatedLossWindow(strikes, wsize));
                    // Graduated cut: a single failed packet shrinks the window only
                    // mildly (7/8), escalated strikes back off harder (3/4, then 1/2).
                    // The threshold is left at the window the connection held before
                    // the cut, not at the cut itself, so it slow-starts back to that
                    // size instead of entering congestion avoidance at its own floor.
                    int maxSS = ConnectionPacketHandler.getMaxSlowStartWindow(_context);
                    _ssthresh = Math.min(maxSS, lossRecoverySsthresh(strikes, wsize, bwSsthresh));
                    // Floor at 4 so repeated RTO events don't collapse the window
                    // below a usable minimum — prevents degenerative behavior
                    // where each retransmit halves the window to 1, making every
                    // subsequent send a single-packet-at-a-time ordeal. Never above
                    // the per-stream ceiling: the graduated cut alone could leave a
                    // fast stream's window over its own BDP-derived pipe.
                    _options.setWindowSize(Math.min(ceiling, Math.min(maxSS, graduatedLossWindow(strikes, wsize))));
                    updatePacingRate();
                } else {
                    debugPeriodic("window-no-cut", shortLabel()
                                  + " -> Not cutting SlowStartThreshold and Window"
                                  + (forwardProgress
                                     ? " -> Already cut at this level"
                                       + " * Window: " + wsize + " messages"
                                       + " * Previous cut: " + _lastCutWindow + " messages"
                                     : " -> Nothing acknowledged yet"));
                }

                // The window map is a TreeMap, so values() already returns
                // packets in ascending sequence number order (lower = higher priority).
                // Round down (RFC 5681 section 4.3 "MUST be no more than half")
                // https://datatracker.ietf.org/doc/html/rfc5681#section-4.3
                // Walk to the front half instead of copying the window to find
                // it: the copy cost a list as long as the window, up to
                // ABSOLUTE_MAX_WINDOW entries, on every RTO, and only the first
                // pass cap of them are ever resent.
                int outstanding = ob.size();
                int toResendCount = retransmitCount(outstanding,
                                                    retransmitPassCap(outstanding, getMaxRtx()));
                toResend = new ArrayList<PacketLocal>(toResendCount);
                for (PacketLocal packet : ob.values()) {
                    if (toResend.size() >= toResendCount) {
                        break;
                    }
                    toResend.add(packet);
                }
            }

            // 4. Retransmit up to half of the packets in flight (RFC 6298 section 5.4 and RFC 5681 section 4.3)
            //    Send first 4 immediately, pace the rest to avoid I2CP burst.
            boolean sentAny = false;
            int burstCount = 0;
            for (PacketLocal packet : toResend) {
                // Skip packets acknowledged or cancelled after the ob.values()
                // snapshot was built but before this resend runs.
                // ackPackets() and cancelled() release the payload back to the
                // buffer pool under a different lock, so a stale reference here
                // would re-enqueue a packet whose _payload is now null and
                // crash the I2CP write (use-after-release TOCTOU; mirrors the
                // paced-path guard below).
                if (packet.writeReleased()) {
                    // A cancelled-but-still-mapped packet can never be
                    // retransmitted and freezes every give-up branch below
                    // (getNumSends() never advances), leaving this timer to fire
                    // into a no-op forever — the "stuck packet forever" zombie.
                    // Drop it from the window map once (removal is a no-op if
                    // ackPackets already removed it).
                    long staleSeq = packet.getSequenceNum();
                    synchronized (_outboundPacketsLock) {
                        TreeMap<Long, PacketLocal> ob = outboundPackets();
                        if (ob.remove(Long.valueOf(staleSeq)) != null) {
                            _outboundPacketsLock.notifyAll();
                            if (_log.shouldWarn()) {
                                _log.warn(shortLabel() + " -> Removed a stale packet from the outbound window"
                                          + packet.formatAsString(false));
                            }
                        }
                    }
                    continue;
                }
                // N resends.
                final int nResends = packet.getNumSends();
                // "Resume, don't close": once forward progress has been made an
                // established download must not be torn down merely because one
                // head-of-line DATA packet exhausted its retransmit budget — that
                // is a temporary path hole, not a dead path, and closing forces
                // the application to reconnect and re-transfer. Only a
                // connect-phase connection (no packet ever acknowledged, so
                // nothing to resume) keeps the fatal close below. Established
                // connections keep retransmitting; the creation-anchored liveness
                // backstop above is their terminal bound. CLOSE packets are left
                // to the dedicated close-resend cap so teardown still terminates.
                final boolean forwardProgress = _highestAckedThrough.get() >= 0;
                final boolean budgetExhausted = !packet.isFlagSet(Packet.FLAG_SYNCHRONIZE) &&
                                                !packet.isFlagSet(Packet.FLAG_CLOSE) &&
                                                hardResendBudgetExceeded(nResends,
                                                                         packet.getNumSoftResends(),
                                                                         _options.getMaxResends());
                if (budgetExhaustionClosesConnection(budgetExhausted, forwardProgress)) {
                    if (_log.shouldDebug()) {
                        _log.debug(shortLabel() + " -> Packet resent too many times, closing"
                                   + packet.formatAsString(false));
                    }
                    packet.cancelled();
                    if (_connectionError == null) {setConnectionError(ERR_RETRANSMIT_LIMIT);}
                    disconnect(false);
                    return;
                }
                if (budgetExhausted && !_establishedResumeWarned) {
                    _establishedResumeWarned = true;
                    // Debug, not warn. The budget is the connect-phase give-up
                    // rule; once the connection is established and has
                    // acknowledged data the exhaustion does not bind - the packet
                    // is a path hole, not a dead path. The terminal bounds are the
                    // larger established budget just below and the creation-
                    // anchored stall backstop. Nothing for the operator to do, and
                    // 359 of these fired in four minutes.
                    if (_log.shouldDebug())
                        _log.debug(shortLabel() + " -> Established, resends continue past the connect-phase budget");
                }
                // The established bounds: past the connect-phase cap, but not
                // unbounded, and bounded three times. The count bound is four times
                // the connect-phase budget - measured on a live router, one
                // head-of-line packet was resent 181 times in the 90s before the
                // wall clock closed the stream. A count is not a wait: at a
                // backed-off RTO 120 sends is minutes, so HOL_DEADLINE_MS bounds
                // the same situation by the clock. Either bound ends the hold; the
                // count bound ends the stream only once the remote has gone silent
                // as well - see establishedCapClosesConnection() below - and since
                // 0.9.72 the clock bound is answered the same way while the remote
                // is still answering, by changing the path, and the clock restarts
                // with the new path so the trial is judged on the time it was given
                // (see headOfLineTrialAnchorMs()). The third bound is the remote's
                // own silence past the recovery envelope the hold waits on: by then
                // the stall rotation has been offered, so nothing is left to wait
                // for but a packet that has not come, and the caller stays blocked
                // on a byte that will not arrive.
                // Same error as the connect-phase give-up so the application sees
                // one failure shape, and the destination is cooled down because
                // this is the death the connect-time cooldown never recorded.
                // Throttled with no shouldWarn() guard, like the stall backstop:
                // the suppressor has to see every occurrence for its count.
                final long capNow = _context.clock().now();
                final long holAnchorMs = headOfLineTrialAnchorMs(packet.getCreatedOn(),
                                                                 _holTrialFromMs);
                final long heldMs = Math.max(0, capNow - holAnchorMs);
                final boolean heldPastDeadline = headOfLineDeadlineExceeded(holAnchorMs,
                                                                           capNow, HOL_DEADLINE_MS);
                if (forwardProgress &&
                    (heldPastDeadline ||
                     establishedResendBudgetExceeded(nResends, packet.getNumSoftResends(),
                                                     _options.getEstablishedMaxResends(),
                                                     _options.getMaxResends()))) {
                    int cap = effectiveEstablishedMaxResends(_options.getEstablishedMaxResends(),
                                                              _options.getMaxResends());
                    // The rotation has been offered by now (the stall job fires at
                    // STALL_GRACE_MS), so the only thing left to wait for is the
                    // remote's next packet. Silence past the recovery envelope ends
                    // the hold without waiting on the clock bound.
                    final long silenceBoundMs =
                        holdSilenceBoundMs(STALL_GRACE_MS, _options.getRTT(),
                                           _options.getPacingEmissionMs(), HOL_DEADLINE_MS);
                    final long peerSilentMs = Math.max(0, capNow - _lastReceivedOn);
                    final boolean peerAudible =
                        !remoteSilentPastHoldBound(capNow, _lastReceivedOn, silenceBoundMs) &&
                        !establishedCapClosesConnection(capNow, _lastReceivedOn, silenceWindowMs());
                    boolean silentTrial = !peerAudible;
                    if (heldPastDeadline &&
                        (peerAudible
                         ? headOfLineEscalationRoom(_holEscalations, STALL_PATH_TRIALS)
                         : headOfLineSilenceTrialRoom(_holEscalations, STALL_PATH_TRIALS))) {
                        // An audible remote puts the hole in one direction on one
                        // path. A silent one is ambiguous, and the reading that closed
                        // the stream here used to be the only one offered - but our
                        // acknowledgements are what keep the remote sending, so a
                        // forward path that stops carrying them stops the data too,
                        // and this end sees that as silence. Either way, publish the
                        // stall (which re-anchors the backstop so the replacement path
                        // gets its own budget) and arm the fresh-path flag, so the
                        // next send leaves on another outbound tunnel and, since the
                        // router honours that flag, on another lease.
                        _holEscalations++;
                        // Re-anchor the clock for the path we are moving onto. Without
                        // this the deadline is already spent when the next packet in
                        // the same pass is judged, so every remaining trial burns in
                        // that pass and the stream closes without a send on any of the
                        // new paths. A silent remote is judged on a shorter window:
                        // the trial is worth taking, but a destination that is really
                        // gone is not worth two more minutes of a blocked caller.
                        _holTrialFromMs = peerAudible
                                          ? capNow
                                          : silenceTrialAnchorMs(capNow, HOL_DEADLINE_MS,
                                                                 silenceBoundMs,
                                                                 STALL_GRACE_MS);
                        markStalledForRotation();
                        setNextSendFreshConnection();
                        _context.statManager().addRateData("stream.con.holEscalated", 1);
                        _log.infoThrottled("streaming-hol-escalate",
                                           holEscalationLine(shortLabel(), nResends, heldMs,
                                                             peerSilentMs, _holEscalations,
                                                             STALL_PATH_TRIALS, silentTrial));
                    } else if (!peerAudible || heldPastDeadline) {
                        _log.warnThrottled("streaming-established-cap",
                                           establishedCloseLine(shortLabel(), nResends, cap, heldMs,
                                                                peerSilentMs, _holEscalations,
                                                                STALL_PATH_TRIALS));
                        packet.cancelled();
                        if (_connectionError == null) {setConnectionError(ERR_RETRANSMIT_LIMIT);}
                        recordPathFailure();
                        disconnect(false);
                        return;
                    } else {
                        _log.warnThrottled("streaming-established-hold",
                                           establishedHoldLine(shortLabel(), nResends, cap,
                                                               peerSilentMs, heldMs, silenceBoundMs));
                    }
                }
                if (packet.getNumSends() >= 3 &&
                           packet.isFlagSet(Packet.FLAG_CLOSE) &&
                           packet.getPayloadSize() <= 0) {
                    // Bug workaround to prevent 5 minutes of CLOSE retransmission.
                    // If the remote has also closed, 3 sends is enough.
                    // If they haven't, cap at 8 sends (~90s with backoff) instead of
                     // the full maxResends (~4 min).
                    int maxClose = getCloseReceivedOn() > 0 ? 3 : 8;
                    if (packet.getNumSends() >= maxClose) {
                        if (_log.shouldDebug()) {
                            _log.debug(shortLabel() + " -> Too many close resends, closing");
                        }
                        packet.cancelled();
                        setDisconnectCause("CLOSE packet not acknowledged");
                        disconnect(false);
                        return;
                    }
                } else if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE) &&
                           (synGiveUpBudgetExceeded(packet.getNumSends(),
                                                    packet.getNumSoftResends(),
                                                    getMaxSynSends())
                            || synPhaseBudgetExceeded(synPhaseAgeMs(_context.clock().now(),
                                                                    packet.getCreatedOn()),
                                                      getSynPhaseBudgetMs(),
                                                      packet.getNumSends(),
                                                      packet.getNumSoftResends()))) {
                    // The synchronize packet was never ACKed and the handshake has
                    // run out of budget, so stop resending instead of running to
                    // maxResends (~4 min). On a connection the peer opened, the
                    // sequence-0 packet is our SYN-ACK, not a SYN, and it is the
                    // SYN-ACK that went unanswered. Two independent bounds: the send
                    // count (getMaxSynSends(), scaled up from maxSynResends so it
                    // covers the connect window) and the wall clock, measured from
                    // the SYN packet's own creation (synPhaseAgeMs()) against
                    // getSynPhaseBudgetMs() — not from the connection's creation,
                    // which includes route lookup, LeaseSet fetch and the
                    // delayed-SYN wait, none of which are the peer's silence.
                    // SYN retransmits use a fixed RTO interval (no backoff), so the
                    // count budget is getMaxSynSends() * interval.
                    // Soft-failure-triggered resends are excluded
                    // (synGiveUpBudgetExceeded()): they never reached the tunnel
                    // fabric and should not count as evidence of a dead path
                    // (see scheduleSoftFailureRetransmit()).
                    // Record an accurate error *before* the error-free disconnect, so
                    // waitForConnect() returns "Connection timed out: SYN not
                    // acknowledged" instead of the generic "Connection failed".
                    // 18,727 of these in one 80-minute window, 2.1% of the whole log, and
                    // they repeat per connect attempt against the same unreachable peer.
                    // None of them said how many SYNs died - the count is what says
                    // whether the give-up fired on its send budget or on the wall clock.
                    int synSends = synHardSends(packet.getNumSends(),
                                                packet.getNumSoftResends(),
                                                packet.getNumTlpProbes());
                    _context.statManager().addRateData("stream.synUnackedSends", synSends);
                    debugPeriodic("syn-give-up",
                                  synGiveUpLine(shortLabel(), _isInbound, synSends,
                                                packet.getNumSoftResends(),
                                                synPhaseAgeMs(_context.clock().now(),
                                                              packet.getCreatedOn())));
                    // A handshake between two destinations of this router - the proxy
                    // fetching from a site hosted here - is the one case where the two
                    // legs cannot be told apart from the outside. Measured on a live
                    // router on 2026-12-23: 64 SYNs reached a hosted destination while
                    // 40 client connects gave up waiting for the SYN-ACK to come back,
                    // and the only way to see which leg had failed was to cross-count
                    // two log patterns by hand. The debug row above is not a level this
                    // router runs streaming at, so the loopback case gets its own INFO
                    // row, throttled per peer and per leg.
                    Hash loopPeer = _remotePeer != null ? _remotePeer.calculateHash() : null;
                    if (ConnectionManager.isLocalDestination(loopPeer)) {
                        _log.infoThrottled("streaming-loopback-giveup-" +
                                           loopPeer.toShortBase32() +
                                           '-' + (_isInbound ? "return" : "outbound"),
                                           loopbackGiveUpLine(shortLabel(), _isInbound, synSends,
                                                              synPhaseAgeMs(_context.clock().now(),
                                                                            packet.getCreatedOn())));
                    }
                    packet.cancelled();
                    if (_connectionError == null) {setConnectionError(ERR_SYN_NOT_ACKNOWLEDGED);}
                    // Nothing else in the SYN phase tells the router this path
                    // failed, so without this the next attempt is handed the same
                    // outbound tunnel and pays the whole window again.
                    markEgressUnusable();
                    // On a connection the peer opened, the window we just spent
                    // buying nothing will be spent again as soon as it retries,
                    // and it does retry: 62 give-ups against one peer in 30
                    // minutes. Tell the manager, so the next SYN from that peer
                    // is refused at the door instead of answered 8 more times.
                    if (_isInbound) {
                        Destination peer = _remotePeer;
                        _connectionManager.recordSynAckGiveUp(peer != null
                                                              ? peer.calculateHash() : null);
                    }
                    disconnect(false);
                    return;
                } else {

                    if (_isChoking) {
                        debugDelayFlag("delay-choking", "Choking the peer, requesting a pause", packet);
                        packet.setOptionalDelay(Packet.SEND_DELAY_CHOKE);
                        packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
                    } else if (_unchokesToSend.get() > 0) {
                        debugDelayFlag("delay-unchoked", "Unchoke assertion, requesting no delay", packet);
                        // Don't worry about wrapping around
                        packet.setOptionalDelay(0);
                        packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
                    } else {
                        debugDelayFlag("delay-cleared", "Clearing the delay request on the resend", packet);
                        // clear flag
                        packet.setFlag(Packet.FLAG_DELAY_REQUESTED, false);
                    }

                    // SYN-phase tunnel rotation. The retransmit-stall detector
                    // (isRetransmitStalledNow()) deliberately ignores a
                    // connection with no ACK yet, and its threshold is 30s, so a
                    // connect has no other way to abandon an outbound tunnel that
                    // is dropping the SYN-ACK. Measured on a remote eepsite: one
                    // handshake retransmitted a SYN every ~916ms for 10,446ms,
                    // every copy going out the same outbound tunnel, while
                    // handshakes to the same peer opened in 647-1704ms.
                    // Counting tail loss probes as sends made this fire on
                    // healthy connects at the first PTO (2,656 rotations after a
                    // single real SYN), and re-arming it on every resend collapsed
                    // the SYN cadence to ~1 send per 9s, so: hard sends only, and
                    // only as many rotations as this handshake's budget can pay
                    // for. The send count is not a measure of
                    // time, though - the resend interval tracks the path - so the
                    // age gate below is what makes the patience the same on every
                    // path.
                    long synNowMs = _context.clock().now();
                    long synAgeMs = synPhaseAgeMs(synNowMs, packet.getCreatedOn());
                    long synBudgetMs = getSynPhaseBudgetMs();
                    int synIntervalMs = getSynRetransmitInterval();
                    if (synResendNeedsFreshTunnel(packet.isFlagSet(Packet.FLAG_SYNCHRONIZE),
                                                  _highestAckedThrough.get() < 0,
                                                  synHardSends(packet.getNumSends(),
                                                               packet.getNumSoftResends(),
                                                               packet.getNumTlpProbes()),
                                                  SYN_RESEND_ROTATION_SENDS)
                        && synRotationWaitedEnough(synRotationWaitMs(synNowMs, _synRotatedAt,
                                                                     synAgeMs), synIntervalMs)
                        && synRotationRoomEnough(synBudgetMs, synAgeMs, synIntervalMs)
                        && claimSynRotation(synRotationAllowance(synBudgetMs, synIntervalMs,
                                                                 SYN_ROTATION_MAX))) {
                        setNextSendFreshConnection();
                        long room = synRotationRoomMs(synBudgetMs, synAgeMs);
                        _context.statManager().addRateData("stream.synRotationRoomMs", room);
                        // 20,234 of these in one 80-minute window at DEBUG, 2.3% of the
                        // whole log - so throttled rather than per-send, and at a level
                        // the standard config can see, because the budget left is the
                        // number that says whether a rotated tunnel could ever pay.
                        // Measured live on 2026-11-23, they are not one client tunnel
                        // dialing dead peers: 19 logged lines carried 117, 127, 80 and
                        // 79 similar suppressed, and every one of them was an inbound
                        // connection to a locally hosted server destination whose
                        // SYN-ACK never arrived.
                        _log.infoThrottled("streaming-syn-rotate",
                                           synRotationLine(shortLabel(), _isInbound,
                                                           packet.getNumSends(), room));
                    }

                    packet.setResendDelay(_options.getResendDelay() / 1000);
                    if (packet.getReceiveStreamId() <= 0) {packet.setReceiveStreamId(_receiveStreamId.get());}
                    if (packet.getSendStreamId() <= 0) {packet.setSendStreamId(_sendStreamId.get());}
                    packet.setTimeout(_options.getRTO());

                    // Direct or paced? The first IMMEDIATE_RETX_BURST go directly; the rest
                    // are paced unless recovery-critical (see shouldPaceRetx()).
                    if (!shouldPaceRetx(burstCount, nResends)) {
                        if (_outboundQueue.enqueue(packet)) {
                            burstCount++;
                            if (softPass) {packet.incrementSoftResends();}
                            if (_log.shouldInfo() && shouldLogResend(packet.getNumSends())) {
                                logResend(packet);
                            }
                            if (nResends == 1) {_activeResends.incrementAndGet();}
                            sentAny = true;
                        } else if (_log.shouldDebug()) {
                            _log.debug(resendRefusedLine(shortLabel(), packet));
                        }
                    } else {
                        long pacingDelay = calculatePacingDelay(packet.getPayloadSize());
                        if (pacingDelay > 0) {
                            synchronized (_pacedQueueLock) {
                                LinkedList<PacketLocal> pq = pacedQueue();
                                pq.add(packet);
                                if (softPass) {packet.incrementSoftResends();}
                                if (nResends == 1) {_activeResends.incrementAndGet();}
                                if (pq.size() == 1) {
                                    _pacedEvent.forceReschedule(pacingDelay);
                                }
                                if (_log.shouldDebug()) {
                                    _log.debug(pacedResendLine(shortLabel(), packet, pacingDelay));
                                }
                            }
                        } else {
                            if (_outboundQueue.enqueue(packet)) {
                                if (softPass) {packet.incrementSoftResends();}
                                if (_log.shouldInfo() && shouldLogResend(packet.getNumSends())) {
                                    logResend(packet);
                                }
                                if (nResends == 1) {_activeResends.incrementAndGet();}
                                sentAny = true;
                            } else if (_log.shouldDebug()) {
                                _log.debug(resendRefusedLine(shortLabel(), packet));
                            }
                        }
                    }
                }
            }

            if (sentAny) {
                _lastSendTime = _context.clock().now();
                resetActivityTimer();
                windowAdjusted();
            }
        }
        /**
         * <p>Records a retransmit timer firing and detects stalls.
         * If ackPackets() was called since the last retransmit, resets the
         * counter. Otherwise increments it, and reports a stall once the run
         * without forward ACK progress passes RETRANSMIT_STALL_MS on a
         * connection the handshake has established. The caller turns that edge
         * into a tunnel rotation via _nextSendFreshConnection.
         *
         * @return true if a retransmit stall was detected
         * @since 0.9.71+
         */
synchronized boolean checkRetransmitStall() {
            long now = _context.clock().now();
            if (_ackProgress) {
                _retransmitCount = 0;
                _ackProgress = false;
                _retransmitStallSince = 0;
                return false;
            }
            _retransmitCount++;
            if (_retransmitStallSince <= 0) {
                _retransmitStallSince = now;
            }
            return isRetransmitStalledNow(_highestAckedThrough.get() >= 0, now,
                                          _retransmitStallSince, RETRANSMIT_STALL_MS);
        }

        /**
         * <p>Length of the current run of retransmit firings without forward ACK
         * progress.
         *
         * @param now the clock reading to measure from (ms since the epoch)
         * @return ms elapsed since the run began, or 0 if none is in progress
         */
        synchronized long getRetransmitStallAgeMs(long now) {
            return _retransmitStallSince <= 0 ? 0 : Math.max(0, now - _retransmitStallSince);
        }

        /**
         * <p>Checks liveness backstops: if the remote has been silent for the full
         * inactivity window, or has been silent while the oldest unacked packet is
         * also past its wall-clock budget, forces a disconnect. A send-side stall
         * alone does not close the connection - see {@link #sendStallIsFatal(long,
         * long, long, long, int)} - but it does not stay open for free either: the
         * first pass of the hold tells the router to move the destination onto
         * another outbound tunnel, and the hold ends when that replacement has spent
         * its own budget, see {@link #stallHoldSpent(long, long, long, int)}.
         * <p>The answer is the cause, not just a yes: the two conditions are
         * different failures and the caller records whichever one fired, so the
         * application is not told a retransmit budget ran out when the peer simply
         * stopped answering.
         *
         * @return the error to record for the backstop that fired - {@link
         *         #ERR_RETRANSMIT_LIMIT} when the packet's wall-clock budget ran
         *         out, {@link #ERR_PEER_SILENT} when the silence window did - or
         *         null if no backstop fired
         * @since 0.9.71+ (the cause, rather than a flag, since 0.9.72+)
         */
        String checkLivenessBackstop() {
            TreeMap<Long, PacketLocal> ob;
            Map.Entry<Long, PacketLocal> first;
            synchronized (_outboundPacketsLock) {
                ob = _outboundPackets;
                first = ob == null ? null : ob.firstEntry();
                if (first == null) return null;
            }
            long now = _context.clock().now();
            long createdOn = first.getValue().getCreatedOn();
            long anchor = stuckLifetimeAnchor(createdOn, _pathReanchoredOn);
            long inactivityWindow = silenceWindowMs();
            long stallBudget = _options.getStallGiveupMs();
            // The throttle key carries the destination. A single key for the whole
            // router lets one stalled stream own the throttle and collapse every
            // other stream's stall into its count: measured over 115 minutes, 91
            // rows and every collapsed count belonged to one destination, and no
            // row said which.
            String tag = remoteTag();
            if (stuckLifetimeExceeded(stallBudget, now, anchor)) {
                boolean peerGone = sendStallIsFatal(stallBudget, now, anchor, _lastReceivedOn,
                                                    (int) inactivityWindow);
                if (peerGone || stallHoldSpent(stallBudget, now, anchor, STALL_PATH_TRIALS)) {
                    // Publish the rotation signal if this stream never did. The
                    // goodput-floor watchdog is the only other writer, and it arms
                    // on the first acknowledged progress (shouldArmFloorCheck), so a
                    // stream that dies before its first ACK closes without ever
                    // telling the router the path failed. Live on 2026-12-14: every
                    // one of the 4,947 forced-stall rows measured from the packet's
                    // creation, with no re-anchor line beside it, and the same ten
                    // destinations reappear in cohort after cohort across eight
                    // hours - each new stream to them is built on the path that
                    // just killed the last one.
                    if (publishStallOnGiveUp(_pathReanchoredOn)) {
                        markStalledForRotation();
                    }
                    // Throttled, and with no shouldWarn() guard: a stalled stream lands
                    // here on every retransmit pass, and the suppressor has to see each
                    // occurrence for its collapsed count to be right. Both ages are
                    // printed when they differ, because the shorter one is what this
                    // decision measured and a reader comparing the line against the
                    // configured budget has to be able to tell which is which.
                    if (peerGone) {
                        _log.warnThrottled("connStalled-" + tag,
                                           stallForcingRow(getRemotePeerString(), now - anchor,
                                                           now - createdOn, streamIds()));
                    } else {
                        // The peer never stopped answering, so the only thing that
                        // changed is that the replacement path spent its own budget.
                        // Counted separately from the rotations: the rotation says a
                        // stall was reported, this says a reported stall did not help.
                        _context.statManager().addRateData("stream.con.stallHoldSpent", 1);
                        _log.warnThrottled("connStalled-" + tag,
                                           stallHoldSpentRow(getRemotePeerString(), now - anchor,
                                                             now - createdOn,
                                                             now - anchor - stallBudget,
                                                             streamIds()));
                    }
                    return ERR_RETRANSMIT_LIMIT;
                }
                // The peer answered inside the inactivity window, so the session is
                // not dead yet and this stream is left to retransmit. The row is what
                // makes the hold countable: without it a stall that used to be a
                // disconnect row leaves no trace at all. The head packet's send count
                // says how deep the hole is, which is the one number that separates a
                // hole that closes from one that does not.
                //
                // A hold with no path change in it is only a longer stall, so the
                // first pass of each episode tells the router to pick another outbound
                // tunnel for this destination. The retransmit pass asks for a fresh
                // tunnel for the next packet it sends; this asks the pool to prefer a
                // different one for the destination, which is the level that can move
                // a stream already riding a cached pair. Live on 2026-12-14, one
                // stream held for 5m retransmitted one packet 50 times with the pool
                // never told, and the download behind it never resumed.
                if (publishStallOnHold(_retransmitStallSince, _stallHoldPublishedOn)) {
                    _stallHoldPublishedOn = now;
                    publishStallSignal();
                }
                _context.statManager().addRateData(STAT_STALL_HELD, 1);
                // One row per path per ladder rung, not one per stalled stream. The
                // ladder is in the registry because the streams to one bad destination
                // are the problem and no single stream can see the others: measured
                // over 11h28m, 36,911 rows named 36,911 streams and about 90
                // destinations, three lines each, 37% of everything this router warned.
                // The count of what was skipped rides on the row that is taken.
                int collapsed = StallRegistry.takeReport(localHash(), remoteHash(), now);
                if (collapsed >= 0) {
                    _log.warnThrottled("connStallHeld-" + tag,
                                       stallHeldRow(getRemotePeerString(), now - anchor,
                                                    now - _lastReceivedOn,
                                                    first.getValue().getNumSends(),
                                                    collapsed,
                                                    _lastAckProgressOn > 0 ?
                                                    now - _lastAckProgressOn : -1,
                                                    streamIds()));
                }
            }
            // No row of its own. The caller records this cause and disconnects, and the
            // disconnect row already names the peer and maps this cause to words - a row
            // here repeated both and added only the window, a configured constant.
            // Measured on 2026-12-16: 9,034 rows for 68,207 events beside the 527 rows
            // for 115,710 events the disconnect row itself wrote.
            if (remoteSilentTooLong(_lastReceivedOn, (int) inactivityWindow, now)) {
                return ERR_PEER_SILENT;
            }
            return null;
        }

    }

    /**
     * <p>Inner class for paced packet transmission.
     * Drains from _pacedQueue, one packet per firing.
     * If more packets remain, reschedules itself with the next packet's delay.
     */
    private class PacedPacketEvent extends SimpleTimer2.TimedEvent {

        /** <p>The timer event that sends the next paced packet. */
        PacedPacketEvent() {
            super(_timer);
        }

        /**
         * <p>Send the next paced packet when the timer fires.
         */
        public void timeReached() {
            PacketLocal packet;
            long nextDelay;
            synchronized (_pacedQueueLock) {
                packet = _pacedQueue == null ? null : _pacedQueue.poll();
                if (packet == null) {
                    return;
                }
                nextDelay = !_pacedQueue.isEmpty() ? calculatePacingDelay(_pacedQueue.peek().getPayloadSize()) : -1;
            }
            if (!_connected.get() || packet.writeReleased()) {
                if (nextDelay >= 0) {
                    synchronized (_pacedQueueLock) {
                        if (_pacedQueue != null && !_pacedQueue.isEmpty()) {
                            forceReschedule(calculatePacingDelay(_pacedQueue.peek().getPayloadSize()));
                        }
                    }
                }
                return;
            }
            if (_outboundQueue.enqueue(packet)) {
                packet.markEnqueued();
                _unackedPacketsReceived.set(0);
                _lastSendTime = _context.clock().now();
                synchronized (_pacingLock) {
                    _lastPacketSendTime = _context.clock().now();
                }
                resetActivityTimer();
                if (_retransmitEvent.scheduleIfNotRunning(packet.getTimeout()) && _log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Paced resend, arming the timer for " + packet.getTimeout() + "ms"
                               + packet.formatAsString(false));
                }
            }
            if (nextDelay >= 0) {
                forceReschedule(nextDelay);
            }
        }
    }

    /** <p>Reusable event to send an ACK for a duplicate packet after a short delay. */
    class AckDupEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Timestamp of the last ACK DUP mark. Volatile: written on the
         * receive thread by mark(), read on the timer thread by
         * timeReached(); a plain long also permits a torn read.
         */
        private volatile long _created;

        /** <p>Ack dup event. */
        AckDupEvent() {
            super(_timer);
        }

        /** <p>Call before each forceReschedule() to record the creation time. */
        void mark() {
            _created = _context.clock().now();
        }

        /**
         * <p>Send an ACK for a duplicate packet when the timer fires.
         */
        public void timeReached() {
            // Same guard the other per-connection timers carry — a dup-ACK
            // timer armed just before teardown must not ackImmediately() on
            // a connection that is already gone.
            if (!_connected.get()) {
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Duplicate ACK timer fired, already disconnected");
                }
                return;
            }
            boolean sent = false;
            if (getLastSendTime() <= _created) {
                if (getResetReceived() || getResetSent()) {
                    if (_log.shouldDebug()) {
                        _log.debug(shortLabel() + " -> Duplicate ACK timer fired, the connection was reset");
                    }
                    return;
                }

                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Nothing sent since the duplicate arrived, acking now");
                }
                ackImmediately();
                sent = true;
            } else {
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Sent a packet "
                               + DataHelper.formatDuration(getLastSendTime() - _created)
                               + " after the duplicate, deferring the ACK");
                }
            }
            _context.statManager().addRateData("stream.ack.dup.sent", sent ? 1 : 0);
        }
    }

    /**
     * <p>Notify waiters to reschedule the connection event.
     */
    class ConEvent extends SimpleTimer2.TimedEvent {
        /** <p>Con event. */
        ConEvent() {super();}
        /**
         * <p>Notify event waiters when the timer fires.
         */
        public void timeReached() {eventOccurred();}
        /**
         * <p>Description of the event.
         */
        @Override
        public String toString() {return "event on connection to " + getRemotePeerString();}
    }

    /**
     * <p>If we have been explicitly NACKed three times, retransmit the packet even if
     * there are other packets in flight.
     */
    static final int FAST_RETRANSMIT_THRESHOLD = 3;

    /**
     * <p>Number of retransmits sent directly per RTO fire before remaining
     * retransmits are paced, to avoid flooding the I2CP queue with a
     * single-timer-fire burst. @since 0.9.71+.
     */
    static final int IMMEDIATE_RETX_BURST = 4;

    /**
     * <p>Once a packet has been transmitted this many times, always send it
     * directly instead of pacing it: a repeatedly-resent packet is
     * recovery-critical and must not starve behind a stale pacing rate in the
     * paced queue (hard drain deadline). @since 0.9.71+.
     */
    static final int MAX_PACED_RETX = 4;

    /**
     * <p>Window size below which pacing is bypassed to avoid the stale-initial-RTT
     * throttle.  During slow-start the window itself is the bottleneck and the
     * pacing rate (computed from {@code DEFAULT_INITIAL_RTO = 2s}) would cap
     * throughput at ~108 KB/s regardless of actual path capacity.
     * @since 0.9.71+
     */
    static final int PACING_SLOWSTART_THRESHOLD = 8;

    /**
     * <p>A new ResendPacketEvent from the pool or a fresh instance.
     * @param packet the packet the event will retransmit
     * @return the reused-or-new event, already bound to that packet
     * @since 0.9.46
     */
    ResendPacketEvent newResendPacketEvent(PacketLocal packet) {
        ResendPacketEvent evt = _resendEventPool.poll();
        if (evt != null) {
            evt._packet = packet;
        } else {
            evt = new ResendPacketEvent(packet);
        }
        return evt;
    }

    /** <p>Pool of reusable ResendPacketEvent instances for fast retransmit. */
    private final ConcurrentLinkedQueue<ResendPacketEvent> _resendEventPool = new ConcurrentLinkedQueue<>();

    /**
     * <p>Timer event that resends a single outbound packet when it fires and then
     * offers itself back to {@code _resendEventPool} for reuse.
     */
    class ResendPacketEvent extends SimpleTimer2.TimedEvent {
        /** <p>The packet to retransmit. */
        private PacketLocal _packet;

        /**
         * <p>Bind the event to a packet and the router's shared timer.
         *
         * @param packet the packet to retransmit when the event fires
         */
        public ResendPacketEvent(PacketLocal packet) {
            super(_timer);
            _packet = packet;
        }

        /**
         * <p>Retransmit the packet when the timer fires, then return this
         * event to the pool for reuse.
         */
        public void timeReached() {
            retransmit();
            _resendEventPool.offer(this);
        }

        /**
         * <p>Fire an immediate retransmit instead of waiting out the current RTO.
         * @since 0.9.46
         */
        void fastRetransmit() {reschedule(0);}

        /**
         * <p>Retransmit after a delay, instead of leaving the packet to the
         * connection's retransmit pass. Already-scheduled events keep the earlier
         * of the two times, so a NACK storm cannot stack one event per NACK.
         *
         * @param delayMs how long to wait before the retransmit fires
         * @since 0.9.72+
         */
        void delayedRetransmit(long delayMs) {reschedule(delayMs);}

        /**
         * <p>Retransmit the packet if we need to.
         * <p>
         * ackImmediately() above calls directly in here, so
         * we have to use forceReschedule() instead of schedule() below,
         * to prevent duplicates in the timer queue.
         * <p>
         * Don't synchronize this, deadlock with ackPackets-&gt;ackReceived-&gt;SimpleTimer2.cancel
         * <p>Historical note on the lock warning: SimpleTimer2 now invokes
         * {@code TimedEvent.timeReached()}/run() outside any SimpleTimer2 monitor
         * (only checkAndPrepareRun/updateStateAfterRun are brief synchronized
         * scopes), so the called-from-across-the-wire locks taken in
         * ackPackets() and here cannot form a monitor cycle with this thread.
         * A short synchronized (_outboundPacketsLock) in the reset path below is
         * therefore deadlock-safe; ackPackets() holds the same lock only for
         * mapping + ack bookkeeping, never while calling SimpleTimer2.
         *
         * @return true if the packet was sent, false if it was not
         */
        private boolean retransmit() {
            if (_packet.getAckTime() > 0) {return false;}

            if (_closeReceivedOn.get() > 0 || _resetSentOn.get() > 0 || _resetReceived.get() || _finalDisconnect.get()) {
                _packet.cancelled();
                // cancelled() does NOT remove the packet from the window map.
                // Left mapped, getNumSends() is frozen so no give-up branch in
                // RetransmitEvent.timeReached() can ever count this packet, and
                // every later RTO fire no-ops on the writeReleased() skip — the
                // "stuck packet forever" zombie. Drop it from the window now.
                synchronized (_outboundPacketsLock) {
                    TreeMap<Long, PacketLocal> ob = outboundPackets();
                    ob.remove(Long.valueOf(_packet.getSequenceNum()));
                    _outboundPacketsLock.notifyAll();
                }
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Tearing down, cancelled and dropped the packet"
                               + _packet.formatAsString(false));
                }
                return false;
            }

            // revamp various fields, in case we need to ack more, etc
            if (_isChoking) {
                _packet.setOptionalDelay(Packet.SEND_DELAY_CHOKE);
                _packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
            } else if (_unchokesToSend.get() > 0) {
                // don't worry about wrapping around
                _packet.setOptionalDelay(0);
                _packet.setFlag(Packet.FLAG_DELAY_REQUESTED);
            } else {
                _packet.setFlag(Packet.FLAG_DELAY_REQUESTED, false); // clear flag
            }

            _packet.setResendDelay(_options.getResendDelay() / 1000);
            if (_packet.getReceiveStreamId() <= 0) {_packet.setReceiveStreamId(_receiveStreamId.get());}
            if (_packet.getSendStreamId() <= 0) {_packet.setSendStreamId(_sendStreamId.get());}

            // Sampled before taking _outboundPacketsLock for the same lock-order
            // reason as ResendPacketEvent.timeReached(); result bounds the
            // fast-retransmit window cut below.
            final int ceiling = getWindowCeiling();
            synchronized(_outboundPacketsLock) {
                int newWindowSize = _options.getWindowSize();
                // The window in force, recorded before either branch cuts it. Both
                // branches cut - the choke path takes it to 1, the dup path halves it
                // into ssthresh - and only the second one wrote the stat, so the
                // Tuner's binding gate never saw a congestion episode that arrived as
                // a choke. See recordsWindowCut().
                if (recordsWindowCut(_isChoked, _ackSinceCongestion.get(),
                                     _packet.getSequenceNum(), _lastCongestionHighestUnacked)) {
                    _context.statManager().addRateData("stream.con.windowSizeAtCongestion",
                                                       newWindowSize, _packet.getLifetime());
                }
                if (_isChoked) {
                    congestionOccurred();
                    _options.setWindowSize(1);
                    _caWindowAccumulator = ConnectionPacketHandler.caCreditAfterCut(_caWindowAccumulator);
                } else if (cutsWindowOncePerWindow(_ackSinceCongestion.get(),
                                                   _packet.getSequenceNum(),
                                                   _lastCongestionHighestUnacked)) {
                    // only shrink the window once per window
                    congestionOccurred();
                    /*
                     * RTO doubling enabled - TCP-style backoff for better congestion control.
                     * Tunnel failover still provides redundancy, but we now also use RTO
                     * backoff for more aggressive retransmit timing.
                     * Window size shrinks for congestion control.
                     */
                    _options.doubleRTO();

                    _caWindowAccumulator = ConnectionPacketHandler.caCreditAfterCut(_caWindowAccumulator);
                    int wsize = _options.getWindowSize();
                    if (_packet.getNumSends() == 1 && mayCutWindowOnLoss(wsize, _lastCutWindow)) {
                        // The strike counts capacity the connection has conceded, not
                        // a loss that happened: a dup-ack that arrives while the window
                        // is still under its previous cut has proven nothing new, and
                        // escalating on it pins the graduated response at its halving
                        // tier for the rest of the transfer.
                        _lossStrikes = decayLossStrikes(_lossStrikes, _lastLossStrikeTime, _context.clock().now(), _options.getRTT());
                        _lossStrikes++;
                        _lastLossStrikeTime = _context.clock().now();
                        int strikes = _lossStrikes;
                        int bwSsthresh = bandwidthSsthreshAnchor(_bwEstimator.getBandwidthEstimate(), _options.getMinRTT(),
                                                  SSTHR_BW_FACTOR, MIN_SSTHR_FAST_RETX);
                        bwSsthresh = Math.min(ConnectionPacketHandler.getMaxSlowStartWindow(_context), bwSsthresh);
                        // Floor ssthresh at the graduated window so the connection
                        // can regrow quickly after recovery, but keep the classic
                        // fast-retransmit window choice (min(ssthresh, wsize)),
                        // never above the per-stream ceiling.
                        int maxSS = ConnectionPacketHandler.getMaxSlowStartWindow(_context);
                        _lastCutWindow = wsize;
                        _ssthresh = Math.min(maxSS, Math.max(graduatedLossWindow(strikes, wsize), bwSsthresh));
                        _options.setWindowSize(Math.min(ceiling, Math.min(_ssthresh, wsize)));
                        updatePacingRate(); // Update pacing when window changes
                    }

                    if (_log.shouldInfo()) {
                        // The packet's own segments go on the same row as the window:
                        // formatAsString(false) opens its own "\n* " continuation, which
                        // put the window on one line and the flags, payload size and
                        // NACK count on another. formatInline() joins them instead, and
                        // the packer decides how many lines the row needs.
                        StringBuilder packet = _packet.formatInline();
                        _log.info(Log.packRow(shortLabel() + " -> Network congestion, resending packet",
                                              "Window packets: " + newWindowSize + " to " +
                                                  _options.getWindowSize(),
                                              packet.length() > 3 ? packet.substring(3) : null));
                    }
                    windowAdjusted();
                }
            }

            int numSends = _packet.getNumSends() + 1;
            // Snapshot the window size under its contract lock — all access
            // to _outboundPackets, including reads, happens under
            // _outboundPacketsLock. The value only gates the CLOSE-resend
            // workaround below, so a slightly stale snapshot is fine; an
            // unlocked TreeMap read is not.
            final int windowSize;
            synchronized (_outboundPacketsLock) {
                windowSize = outboundSizeLocked();
            }
            // The same give-up decision the retransmit pass makes (see retransmit()),
            // not the raw send count. This site had neither refinement that pass
            // applies: it charged router-side soft-failure resends to the peer's
            // silence, and it closed an established connection that had already
            // acknowledged data. Measured on a live router on 2026-12-22, 7 streams
            // were hard-closed here in 60 minutes, every one of them after 5-28
            // outbound-tunnel rotations had already been spent trying to recover it,
            // while the retransmit pass was logging "Established, resends continue
            // past the connect-phase budget" for the same connection.
            if (!_packet.isFlagSet(Packet.FLAG_SYNCHRONIZE) &&
                fastRetxClosesConnection(_packet.isFlagSet(Packet.FLAG_CLOSE),
                                         numSends - 1, _packet.getNumSoftResends(),
                                         _highestAckedThrough.get() >= 0,
                                         _options.getMaxResends())) {
                if (_log.shouldDebug()) {
                    _log.debug(shortLabel() + " -> Retransmission budget exhausted, closing" +
                               _packet.formatAsString(false));
                }
                _packet.cancelled();
                if (_connectionError == null) {setConnectionError(ERR_RETRANSMIT_LIMIT);}
                recordPathFailure();
                disconnect(false);
            } else if (numSends >= 3 &&
                       _packet.isFlagSet(Packet.FLAG_CLOSE) &&
                       _packet.getPayloadSize() <= 0 &&
                       windowSize <= 1 &&
                       getCloseReceivedOn() > 0) {
                /*
                 * Bug workaround to prevent 5 minutes of retransmission
                 * Routers before 0.9.9 have bugs, they won't ack anything after
                 * they sent a close. Only send 3 CLOSE packets total, then
                 * shut down normally.
                 */
                if (_log.shouldInfo()) {
                    _log.info(shortLabel() + " -> Too many CLOSE resends, disconnecting");
                }
                _packet.cancelled();
                disconnect(true);
            } else {
                int timeout = _options.getRTO();
                // The live ceiling, the same one computeRTO() clamped this RTO to.
                // Reading the config property here let a 20s default sit beside a
                // Tuner ceiling of 1.6s, so a stalled RTO was re-armed far past the
                // ceiling the rest of the stack is using.
                int mrd = ConnectionOptions.getMaxResendDelayStatic();
                if ((timeout > mrd) || (timeout <= 0)) {timeout = mrd;}
                // set this before enqueue() as it passes it on to the router
                _packet.setTimeout(timeout);

                if (_outboundQueue.enqueue(_packet)) {
                    if (_retransmitEvent.scheduleIfNotRunning(retransmitArmDelayMs(timeout)) && _log.shouldDebug()) {
                        _log.debug(shortLabel() + " -> Fast resend enqueued, timer scheduled");
                    }

                    // first resend for this packet ?
                    if (numSends == 2) {_activeResends.incrementAndGet();}
                    if (_log.shouldInfo()) {
                        // formatAsString() emits its own "\n* " bullet, so the values
                        // go on the first line to keep this at two. The window size
                        // is on the congestion line, the lifetime is a configured
                        // constant, so neither is shown here. One NACK burst queues a
                        // fast resend per NACK, so the burst is collapsed to one row
                        // per connection per minute with the count beside it.
                        _log.infoThrottled("fast-resend-" + shortLabel(),
                                           shortLabel() + " -> Fast resend queued" +
                                           " * Next in: " + DataHelper.formatDuration(timeout) +
                                           "\n* Active resends: " + _activeResends.get() +
                                           _packet.formatAsString(false));
                    }
                    _unackedPacketsReceived.set(0);
                    _lastSendTime = _context.clock().now();
                    resetActivityTimer();
                }
            }

            // The ACK landed while this resend was going out, so the resend is
            // already accounted for: drop the outstanding-resend count and wake
            // anyone waiting on the outbound queue rather than letting it age out.
            if ((_packet.getAckTime() > 0) && (_packet.getNumSends() > 1)) {
                _activeResends.decrementAndGet();
                synchronized (_outboundPacketsLock) {
                    _outboundPacketsLock.notifyAll();
                }
            }
            return true;
        }
    }

}
