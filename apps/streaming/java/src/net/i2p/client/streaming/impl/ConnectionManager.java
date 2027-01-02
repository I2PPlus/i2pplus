package net.i2p.client.streaming.impl;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.IncomingConnectionFilter;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.ByteCache;
import net.i2p.util.Clock;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.ConvertToHash;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounter;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Coordinate all of the connections for a single local destination.
 */
class ConnectionManager {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the streaming session. */
    private final Log _log;
    /** <p>The session carrying the packets. */
    private final I2PSession _session;
    /** <p>Handles the session's messages. */
    private final MessageHandler _messageHandler;
    /** <p>Processes inbound packets. */
    private final PacketHandler _packetHandler;
    /** <p>Runs the connection state machines. */
    private final ConnectionHandler _connectionHandler;
    /** <p>Queue of outbound packets. */
    private final PacketQueue _outboundQueue;
    /** <p>Chooses the outbound packet scheduler. */
    private final SchedulerChooser _schedulerChooser;
    /** <p>Handles packets for one connection. */
    private final ConnectionPacketHandler _conPacketHandler;
    /** <p>Shares the congestion window between connections. */
    private final TCBShare _tcbShare;
    /** <p>Decides whether to accept inbound connections. */
    private final IncomingConnectionFilter _connectionFilter;
    /** <p>Inbound stream ID (Long) to Connection map. */
    private final ConcurrentHashMap<Long, Connection> _connectionByInboundId;
    /** <p>Outbound stream ID (Long) to Connection map — reverse index for O(1) lookup. */
    private final ConcurrentHashMap<Long, Connection> _connectionByOutboundId;
    /** <p>Ping ID (Long) to PingRequest. */
    private final ConcurrentHashMap<Long, PingRequest> _pendingPings;
    /** <p>Whether the throttlers have been created. */
    private volatile boolean _throttlersInitialized;
    /** <p>Options used for new connections. */
    private final ConnectionOptions _defaultOptions;
    /** <p>Threads waiting for an inbound connection slot. */
    private final AtomicInteger _numWaiting = new AtomicInteger();
    /** <p>Socket read timeout in ms. */
    private long _soTimeout;
    /** <p>Limits inbound connections per minute. */
    private volatile ConnThrottler _minuteThrottler;
    /** <p>Limits inbound connections per hour. */
    private volatile ConnThrottler _hourThrottler;
    /** <p>Limits inbound connections per day. */
    private volatile ConnThrottler _dayThrottler;
    /** <p>The retransmission timer for this manager. */
    private final RetransmissionTimer _timer;
    /** <p>Recently closed connections, to reject quick reopens. */
    private final Map<Long, Object> _recentlyClosed;
    /** <p>Pooled buffers for packet payloads. */
    private final ByteCache _cache = ByteCache.getInstance(32, 4*1024);
    /** <p>Placeholder value in the recently-closed map. */
    private static final Object DUMMY = new Object();

    /**
     * <p>Lock for interruptible cooldown wait in
     * {@link #connect(Destination, ConnectionOptions, I2PSession)} — notified on
     * shutdown.
     */
    private final Object _cooldownLock = new Object();

    /**
     * <p>Per-destination cooldown to avoid hammering unreachable peers.
     * Key is destination Hash, value is {ms of the last failure, consecutive
     * failures, whether that failure was a stream that died after it
     * established} - the strike count is what grows the cooldown, so a peer that
     * failed once is retried promptly and one that keeps failing is not. The
     * third element decides whether a successful connect may forget the record:
     * a connect that failed is forgotten once one succeeds, a stream that died
     * mid-life is not, because the connect before it dying succeeded too.
     * Mutated only through {@link #recordPathFailure} and the compute in
     * {@link #finalizeConnection}, so a record is never read half-updated.
     */
    private final ConcurrentHashMap<Hash, long[]> _destFailures = new ConcurrentHashMap<>(4);

    /**
     * <p>When we last logged the "Delaying connect" cooldown line per destination
     * (DEBUG). Complements {@link #_destFailures}: a dest that keeps failing
     * re-enters cooldown (and thus arms the line) on every attempt, so without
     * this the message would fire once per connect() against an unreachable
     * peer. The key is pruned together with {@link #_destFailures} using the
     * same cutoff.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, Long> _cooldownWarned = new ConcurrentHashMap<>(4);

    /**
     * <p>Whether to log another cooldown-delay line for a destination.
     * Rate-limits to one per cooldown window per destination so a peer
     * that keeps failing to connect cannot turn every retry into a log line.
     * A value of 0 (never logged, or pruned) always logs.
     *
     * @param lastWarnTime last timestamp the line was emitted for this dest, 0 if never
     * @param now          router clock time in milliseconds
     * @param cooldownMs   length of the cooldown window that arms the line
     * @return true if the line should be emitted
     * @since 0.9.71+
     */
    static boolean shouldLogCooldownWarn(long lastWarnTime, long now, long cooldownMs) {
        return lastWarnTime <= 0 || now - lastWarnTime >= cooldownMs;
    }

    /**
     * <p>Wait out the remainder of a destination's connect cooldown.
     * Re-arms after every wakeup until the deadline passes, so a notify - the
     * one shutdown sends, or a spurious one - cannot cut the cooldown short and
     * let a connect through to a peer we just failed to reach. The deadline is
     * fixed at entry, so an early wakeup costs one more short wait, never a
     * longer cooldown. An interrupt does end the wait, since that is a
     * deliberate cancellation rather than a stray signal.
     *
     * @param lock the monitor to wait on, notified on shutdown
     * @param delay milliseconds of cooldown left to sit out, non-positive to skip
     * @param clock the clock the deadline is measured against
     * @return milliseconds actually waited
     * @since 0.9.72+
     */
    static long awaitCooldown(Object lock, long delay, Clock clock) {
        if (delay <= 0) {
            return 0;
        }
        long start = clock.now();
        long until = start + delay;
        synchronized (lock) {
            long remaining;
            while ((remaining = until - clock.now()) > 0) {
                try {
                    lock.wait(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return clock.now() - start;
    }

    /**
     * <p>Pure decision: how long a destination stays in connect cooldown after a
     * failure.
     * <p>A flat window is the wrong size at both ends. Measured on a live
     * router: one stream to a peer established, then died on the 90s liveness
     * backstop six times in thirteen minutes, each attempt reconnecting ~16s
     * after the last - a flat 5s window against a 90s failure cost spends 6% of
     * the time waiting. But a peer that merely lost one connect should not be
     * punished for an hour. So the window doubles per consecutive failure,
     * from the configured base up to the ceiling.
     *
     * @param failures consecutive failures recorded for this destination, 1 for the first
     * @param baseMs the configured base window, non-positive to disable the cooldown
     * @param maxMs the ceiling the escalating window may reach
     * @return ms to wait before the next connect attempt, 0 if disabled
     * @since 0.9.72+
     */
    static long destCooldownMs(int failures, long baseMs, long maxMs) {
        if (baseMs <= 0)
            return 0;
        long ceiling = Math.max(baseMs, maxMs);
        long ms = baseMs;
        for (int i = 1; i < failures && ms < ceiling; i++)
            ms = ceiling - ms >= ms ? ms * 2 : ceiling;
        return ms;
    }

    /**
     * <p>Pure decision: the record to store for a failure against a destination.
     * The strike count only grows on failures spaced far enough apart to be
     * separate events, so a record read concurrently with a second failure
     * cannot lose the escalation.
     * <p>Spacing matters because a connect failure is usually not one event.
     * Measured on a live router: eight browser asset connects to one locally
     * hosted destination were in flight together, all eight died in the same
     * millisecond when the local send path stalled, and each one was counted as
     * a strike - seven strikes, a 300s cooldown, and every later click on a
     * destination that was demonstrably alive refused instantly for five
     * minutes, 616 refusals in the first minute alone. One stall is one failure.
     *
     * @param prior the destination's existing record, or null if none
     * @param now the clock time of this failure, in ms since the epoch
     * @param fromPath true if a stream died after it established, false for a
     *                 connect that never got there
     * @param spacingMs how far apart two failures must be to count separately;
     *                  0 or less counts every failure as its own event
     * @return {time of this failure, consecutive strikes, 1 if fromPath else 0}
     * @since 0.9.72+
     */
    static long[] recordFailure(long[] prior, long now, boolean fromPath, long spacingMs) {
        if (prior == null)
            return new long[] {now, 1, fromPath ? 1 : 0};
        int strikes = (int) Math.max(1, prior[1]);
        // The timestamp still moves on a coalesced failure, so the window is
        // always measured from the most recent failure; only the escalation is
        // held back, which is what a burst must not be allowed to buy.
        if (spacingMs <= 0 || now - prior[0] >= spacingMs)
            strikes++;
        return new long[] {now, strikes, fromPath ? 1 : 0};
    }

    /**
     * <p>Pure decision: the spacing two failures against this record must have to be
     * separate events.
     * <p>The configured base window is the wrong spacing as soon as the record has
     * escalated, and the escalation is what breaks it: the wait the record arms
     * spaces the next attempt past the base, so every retry lands outside the merge
     * window and buys a strike of its own - the ladder can only climb. Measured on a
     * live router on 2026-12-23 against a destination hosted here: 21 consecutive
     * failures, each one parked 11s by the window the previous failure had armed, so
     * each arrived 11s after the last against a 5s merge window.
     * <p>A failure that arrives inside the wait its own record caused is the same
     * stall, not a new one. The escalation still runs at the boundary: an attempt
     * that waits the whole window and then fails is spaced exactly the window apart,
     * which counts.
     *
     * @param record the destination's existing record, or null when it has never failed
     * @param baseMs the configured base window, 0 or less when the cooldown is off
     * @param maxMs the configured ceiling on the window
     * @param refuseAfterMs the cooldown left past which a connect is refused, as
     *                      {@link #destCooldownCeiling(long[], long, long)} takes it
     * @return the spacing that counts a failure as its own event, never below
     *         {@code baseMs}
     * @since 0.9.72+
     */
    static long failureSpacingMs(long[] record, long baseMs, long maxMs, long refuseAfterMs) {
        if (record == null || baseMs <= 0)
            return baseMs;
        int strikes = (int) Math.max(1, record[1]);
        return Math.max(baseMs, destCooldownMs(strikes, baseMs,
                                               destCooldownCeiling(record, maxMs, refuseAfterMs)));
    }

    /**
     * <p>Pure decision: may a connect that succeeded forget this destination's
     * failure record?
     * <p>A connect that failed and a connect that then worked says the path was
     * briefly broken, so the record has done its job. A stream that died after it
     * established says something different: the connect that preceded the death
     * also succeeded, so clearing on the next success throws away everything the
     * deaths taught us and the destination is retried at the base window forever.
     * Measured: one peer's stream established and died on the 90s backstop six
     * times in thirteen minutes, each reconnect clearing the record.
     *
     * @param record the destination's record, or null if none
     * @return true if a successful connect may drop the record
     * @since 0.9.72+
     */
    static boolean forgetsOnConnectSuccess(long[] record) {
        return record != null && record[2] == 0;
    }

    /**
     * <p>Pure decision: is a failure record still worth keeping? Pruning on the
     * base window would drop a destination whose escalating cooldown has outgrown
     * it while that cooldown is still in force, letting the very peer the
     * escalation was for connect immediately.
     *
     * @param failedOn ms since the epoch of the failure the record holds
     * @param now the current clock reading, in ms since the epoch
     * @param maxCooldownMs the longest cooldown the escalation can reach
     * @return true if the record is older than any cooldown it could arm
     * @since 0.9.72+
     */
    static boolean failureRecordExpired(long failedOn, long now, long maxCooldownMs) {
        return failedOn < now - maxCooldownMs;
    }

    /**
     * <p>Pure decision: may a connect that arrived after the destination's cooldown
     * lapsed retire the failure record it found?
     * <p>Retiring it there resets the strike count for every attempt that happens
     * to arrive past the window - which is what a caller whose retry cadence is
     * longer than the window always does. Measured live on 2026-12-04: three
     * threads dialing one destination that never answered ran 42 connects in 63
     * minutes, 48s each, arriving 40-100s after the previous failure and so always
     * past the 5s-to-30s window. Each one found the record, retired it, and failed
     * into a fresh strike-1 record, so the escalation never reached its second
     * step and 4 refusals came out of 255 failed connects. A record is retired by a
     * connect that succeeded ({@link #forgetsOnConnectSuccess(long[])}) and by
     * pruning once it is older than any window it could arm
     * ({@link #failureRecordExpired(long, long, long)}); an attempt that was merely
     * allowed to run is not evidence about the peer.
     *
     * @param record the record this connect found, or null when there is none
     * @param now the current clock reading, in ms since the epoch
     * @param maxCooldownMs the longest cooldown the escalation can reach
     * @return true if the record may be dropped because it can no longer arm a
     *         cooldown, not merely because this attempt was allowed to run
     * @since 0.9.72+
     */
    static boolean forgetsOnCooldownLapse(long[] record, long now, long maxCooldownMs) {
        return record != null && failureRecordExpired(record[0], now, maxCooldownMs);
    }

    /**
     * <p>The error a connect carries when the destination's own connect cooldown
     * has grown too long to sit out: the attempt was refused before a SYN went
     * out, not rejected by the peer.
     * <p>Measured on a live router: 539 failed connects to 24 destinations in
     * 133 minutes, 371 of them within a minute of the previous failure to the
     * same destination. Waiting out the cooldown parked every thread dialing
     * that peer and then let all of them send at once, so the escalation bought
     * a burst of attempts rather than one attempt per window - each paying three
     * SYNs, a fresh outbound tunnel and the full connect timeout. Refusing the
     * extras is what makes the escalation cost anything.
     *
     * @since 0.9.72+
     */
    static final String ERR_CONNECT_BACKOFF = "Connect deferred: destination in connect cooldown";

    /**
     * <p>What {@link #backoffError(long)} appends to {@link #ERR_CONNECT_BACKOFF} to
     * carry how much of the window is still to run.
     *
     * @since 0.9.72+
     */
    static final String BACKOFF_LEFT = " * Cooldown left: ";

    /**
     * <p>The error a refused connect carries: the refusal, plus the window a caller
     * with a longer budget than the refused leg has to wait out.
     * <p>The refusal alone made the wait unactionable. Measured on a live router
     * on 2026-11-24, one HTTP connect walked 8 attempts: the first sent SYNs and
     * failed, arming a 4-strike window, and the next seven were refused in 0 ms
     * while the caller slept its fixed 1s, 2s, 4s, 8s, 16s and 32s ladder — 63s
     * spent inside a 39s window, so it never made an attempt after the window
     * lapsed and died at its deadline having sent one SYN. The caller knows its
     * own deadline; it cannot know ours.
     * <p>The remaining time is written as whole seconds rounded up, always with
     * the {@code s} suffix and never escalated to minutes, because
     * {@link #backoffRefusalMs(String)} parses this back and
     * {@link DataHelper#formatDuration(long)} is one-way. Rounding up means the
     * caller waits slightly long rather than slightly short.
     *
     * @param remainingMs the cooldown left before an attempt may run, in ms;
     *                    non-positive means the window has run out
     * @return the error string, never null
     * @since 0.9.72+
     */
    static String backoffError(long remainingMs) {
        long seconds = (Math.max(0, remainingMs) + 999) / 1000;
        return ERR_CONNECT_BACKOFF + BACKOFF_LEFT + seconds + 's';
    }

    /**
     * <p>How much of a destination's connect cooldown a refused connect was told to
     * wait out, read back out of the error {@link #backoffError(long)} produced.
     * <p>An exact match on {@link #ERR_CONNECT_BACKOFF} is not enough: the
     * message now carries the window, so the classification is a prefix test and
     * the number is a separate read. Anything that is not a refusal, or is a
     * refusal written by an older release without the window, reports -1 and the
     * caller falls back to its own pacing.
     *
     * @param error the connect error, may be null
     * @return the cooldown left in ms, or -1 when the error is not a refusal or
     *         carries no window
     * @since 0.9.72+
     */
    static long backoffRefusalMs(String error) {
        if (error == null || !error.startsWith(ERR_CONNECT_BACKOFF + BACKOFF_LEFT)) {
            return -1;
        }
        int at = (ERR_CONNECT_BACKOFF + BACKOFF_LEFT).length();
        long ms = 0;
        int digits = 0;
        while (at < error.length() && Character.isDigit(error.charAt(at))) {
            ms = ms * 10 + (error.charAt(at) - '0');
            digits++;
            at++;
        }
        // No digits, or not the seconds unit we write, is not our message.
        if (digits == 0 || at >= error.length() || error.charAt(at) != 's') {
            return -1;
        }
        return ms * 1000;
    }

    /**
     * <p>Pure decision: should this connect refuse the destination's remaining
     * cooldown rather than sit it out?
     * <p>Waiting is right while the window is short: the application expects
     * connect() to block, and a peer that lost one connect should be retried
     * promptly. Once the escalating window runs to tens of seconds, waiting
     * buys nothing - every thread dialing the peer parks for the same window
     * and they all send the moment it lapses.
     *
     * @param remainingMs the cooldown left before an attempt may run, in ms
     * @param refuseAfterMs the cooldown length past which waiting is abandoned,
     *                      non-positive to always wait it out
     * @return true if the connect should be refused now instead of delayed
     * @since 0.9.72+
     */
    static boolean refuseCooldown(long remainingMs, long refuseAfterMs) {
        return refuseAfterMs > 0 && remainingMs > refuseAfterMs;
    }

    /**
     * <p>Pure decision: is a destination's cooldown still running when an attempt
     * arrives this long after the failure that armed it?
     * <p>A negative elapsed means the clock moved backwards under us; the record
     * is then treated as spent rather than armed, so a clock adjustment cannot
     * hold a healthy destination out of connect for a full window.
     *
     * @param elapsedMs ms since the failure that armed the cooldown
     * @param cooldownMs the window that failure armed, in ms
     * @return true if an attempt now is still inside the cooldown
     * @since 0.9.72+
     */
    static boolean cooldownRunning(long elapsedMs, long cooldownMs) {
        return elapsedMs >= 0 && elapsedMs < cooldownMs;
    }

    /**
     * <p>What to do with a connect aimed at a destination that has failed before:
     * refuse it outright, hold it for the rest of its window, or let it through
     * and retire the record.
     *
     * @see #cooldownGate(long[], long, long, long, long)
     * @since 0.9.72+
     */
    static final class CooldownGate {
        /** <p>True to fail the connect now, with no SYN sent and no tunnel used. */
        final boolean refused;
        /** <p>How long to park the caller before attempting, in ms; 0 to go now. */
        final long waitMs;
        /** <p>Consecutive failures recorded against the destination, at least 1. */
        final int strikes;
        /** <p>Cooldown left on the destination, in ms; 0 once the window has run. */
        final long remainingMs;

        /**
         * <p>Build one gate outcome.
         *
         * @param refused true to fail the connect without reaching the peer
         * @param waitMs how long to hold the caller before attempting, in ms
         * @param strikes the strike count the window was computed from
         * @param remainingMs the cooldown left, in ms
         */
        CooldownGate(boolean refused, long waitMs, int strikes, long remainingMs) {
            this.refused = refused;
            this.waitMs = waitMs;
            this.strikes = strikes;
            this.remainingMs = remainingMs;
        }
    }

    /**
     * <p>Pure decision: consult the escalating per-destination connect cooldown for
     * this connect at all?
     * <p>Three callers are exempt. A pooled connection was established long ago and
     * is only being reused, so it is not evidence about reaching the destination.
     * The second is a leg of a tunnel-failover walk: the walk reaches one
     * destination over several of our outbound tunnels, and the strike that
     * refuses its second leg was earned by its first leg, on a different
     * tunnel. Measured on a live router on 2026-12-06, 138 walks stopped at leg 1
     * of 4 and only 15 reached leg 2, because the refusal lands before any SYN of
     * the next leg is queued and the walk reads a refusal as a reason to stop.
     * <p>The third is a destination this router hosts itself. There is no peer to
     * pace: the answer is local, and what failed is one of our own tunnels, which
     * the pool machinery already sees and repairs. The cooldown only taxes the
     * application, and it taxes it once per asset - measured on a live router on
     * 2026-12-23 loading a page from a destination hosted here, 21 consecutive
     * failures against that destination, each later asset's connect parked 11s by
     * the window the previous failure armed, on a destination whose pool was at
     * 11 of 8 inbound tunnels the whole time. The SYN-ACK cooldown already exempts
     * local destinations for the same reason - see {@link #recordSynAckGiveUp(Hash)}.
     *
     * @param fromPool true when the connect comes from the connection pool
     * @param skipRequested true when the caller asked this connect to ignore the
     *                      cooldown, see {@code i2p.streaming.skipConnectCooldown}
     * @param locallyHosted true when the peer is a destination this router hosts
     * @return true when the cooldown gate should be consulted
     * @since 0.9.71+ (the locally-hosted exemption added 0.9.72+)
     */
    static boolean connectCooldownApplies(boolean fromPool, boolean skipRequested,
                                          boolean locallyHosted) {
        return !fromPool && !skipRequested && !locallyHosted;
    }

    /**
     * <p>Pure decision: consult one destination's cooldown for a connect about to
     * run, with no caller window to respect.
     *
     * @see #cooldownGate(long[], long, long, long, long, long)
     * @param record the destination's failure record, or null when it has never failed
     * @param now the current clock reading, in ms since the epoch
     * @param baseMs the window a first failure arms, 0 or less disables the cooldown
     * @param maxMs the ceiling the window escalates to
     * @param refuseAfterMs the cooldown left past which a connect is refused
     *                      rather than held, non-positive to always hold
     * @return the outcome to act on, never null
     * @since 0.9.72+
     */
    static CooldownGate cooldownGate(long[] record, long now, long baseMs, long maxMs,
                                     long refuseAfterMs) {
        return cooldownGate(record, now, baseMs, maxMs, refuseAfterMs, -1);
    }

    /**
     * <p>Pure decision: the ceiling this particular record may escalate to.
     * <p>A connect that never established escalates to one doubling past the point
     * where the gate stops waiting and refuses outright, and no further. Past that
     * the window stops pacing the caller and starts locking the destination out, and
     * a connect failure is weak evidence about a peer in a tunnel network: the path
     * that failed is one of our outbound tunnels, not the peer's address. Measured
     * on a live router on 2026-11-24, one destination that was demonstrably
     * answering — its server re-sent the SYN-ACK two seconds after our client gave
     * up — reached 4 strikes and 308 legs were refused in 0 ms against 49 that ever
     * sent a SYN, which is why the cap is one doubling and not the 5-minute ceiling
     * a path death earns.
     * <p>Capping it at the threshold itself made the refusal unreachable: the window
     * could never hold more than {@code refuseAfterMs}, and
     * {@link #refuseCooldown(long, long)} refuses only what is strictly longer than
     * it, so a connect-phase record escalated 5s, 10s, 20s, 30s and then stopped
     * mattering at every strike count. Measured live on 2026-12-04: 255 failed
     * connects to 24 destinations in 63 minutes produced 4 refusals, and 75 of
     * those failures landed within 20s of the previous failure to the same
     * destination - the concurrent burst the refusal exists to stop, each still
     * paying a full handshake. Reaching 4 strikes now takes four separate failures,
     * because {@link #recordFailure(long[], long, boolean, long)} counts a burst of
     * simultaneous ones as one.
     * <p>A stream that died <em>after</em> it established is different evidence,
     * about a peer that was reached and then went away, and it keeps the full
     * configured ceiling.
     * <p>This is the ceiling on the record, not on what one caller waits:
     * {@link #cooldownGate(long[], long, long, long, long, long)} also holds a
     * connect-phase window down to the budget the caller itself offered, so a
     * browser leg with 8s in hand is never parked for a minute and is never
     * locked out of trying at all.
     *
     * @param record the destination's record {@code {failedOn, strikes, fromPath}},
     *               or null when it has never failed
     * @param maxMs the configured ceiling
     * @param refuseAfterMs the cooldown left past which the gate refuses rather
     *                      than waits, non-positive when refusal is switched off
     * @return the ceiling to escalate to, never above {@code maxMs}
     * @since 0.9.72+
     */
    static long destCooldownCeiling(long[] record, long maxMs, long refuseAfterMs) {
        if (record != null && record[2] == 0 && refuseAfterMs > 0) {
            // One doubling past the threshold, written without overflow: the
            // multiply only runs when 2 * refuseAfterMs is below maxMs, and a
            // threshold at or above the configured ceiling leaves the ceiling.
            return refuseAfterMs >= maxMs - refuseAfterMs ? maxMs : refuseAfterMs * 2;
        }
        return maxMs;
    }

    /**
     * <p>Pure decision: consult one destination's cooldown for a connect about to
     * run, with the caller's own connect window taken into account.
     * <p>The three outcomes live in one function because they were measured apart.
     * A live router refused 71 connects in 55 minutes, the window escalated to
     * 39s, 40s, 64s and 148s by 4, 5 and 6 consecutive failures, and
     * {@code stream.connectBackoffRefused} still read "No lifetime events" - the
     * refusal returned from {@link #finalizeConnection} before the block that
     * counts it, so the stat that justifies the feature stayed empty while the
     * feature ran. One decision, one exit, is what keeps the counting and the
     * branching from drifting apart again.
     * <p>A cooldown wait is invisible to the caller: it is not part of the connect
     * timeout the caller asked for, and nothing measured it. A live router reported
     * failed outbound connects averaging 49,894ms against a 30,000ms connect
     * timeout - the wait stacked on top of the handshake window, so a caller that
     * budgeted 30s for one attempt parked for 20s of it and then paid for the
     * handshake as well. A caller that states its window is therefore held for at
     * most half of it, leaving the other half for the handshake, and it is not
     * refused for the length of the window: measured live on 2026-12-04, browser
     * legs with 8.4s of connect window each were refused for a full minute
     * ("Cooldown left: 60s") against a destination at 7 strikes, a page burned its
     * 35-step retry ladder in seconds, and a 4MB transfer ended having sent no
     * bytes at all - a leg that is refused never sends a SYN. Only a caller whose
     * window is already spent - one that could not run a handshake inside its own
     * promise - is refused, and callers that state no window at all keep the
     * refusal by length, having offered nothing to protect.
     *
     * @param record the destination's failure record {@code {failedOn, strikes,
     *               fromPath}}, or null when it has never failed
     * @param now the current clock reading, in ms since the epoch
     * @param baseMs the window a first failure arms, 0 or less disables the cooldown
     * @param maxMs the ceiling the window escalates to
     * @param refuseAfterMs the cooldown left past which a connect that stated no
     *                      window is refused rather than held, non-positive to
     *                      always hold
     * @param callerBudgetMs milliseconds left in the caller's own connect window;
     *                       such a caller is held at most half of it, is refused
     *                       only when that window is already spent, and is never
     *                       refused for the length of the cooldown; negative when
     *                       the caller set no window
     * @return the outcome to act on, never null
     * @since 0.9.72+
     */
    static CooldownGate cooldownGate(long[] record, long now, long baseMs, long maxMs,
                                     long refuseAfterMs, long callerBudgetMs) {
        if (record == null || baseMs <= 0) {return new CooldownGate(false, 0, 0, 0);}
        int strikes = (int) Math.max(1, record[1]);
        long cooldown = destCooldownMs(strikes, baseMs,
                                       destCooldownCeiling(record, maxMs, refuseAfterMs));
        long elapsed = now - record[0];
        if (!cooldownRunning(elapsed, cooldown)) {return new CooldownGate(false, 0, strikes, 0);}
        long remaining = cooldown - elapsed;
        if (callerBudgetMs >= 0) {
            // A stated window is a promise, and the cooldown may not spend it. The
            // application is the one trying to reach this peer, and a leg that is
            // parked past its own deadline - or refused outright, which is what the
            // old outlives-the-caller rule did - never loads what it asked for.
            // Measured live on 2026-12-04: browser legs with about 8s of connect
            // window each were refused for a full minute against a destination that
            // had reached 7 strikes ("Cooldown left: 60s"), the page burned its
            // 35-step retry ladder in seconds, and a 4MB download ended having sent
            // no bytes at all. Hold at most half of what the caller offered, so the
            // handshake keeps the other half, and always let the attempt run.
            // A caller with none of it left cannot run a handshake at all, and
            // queueing one would repeat the 49,894ms leg against a 30,000ms window.
            return callerBudgetMs == 0
                ? new CooldownGate(true, 0, strikes, remaining)
                : new CooldownGate(false, Math.min(remaining, callerBudgetMs / 2),
                                   strikes, remaining);
        }
        return refuseCooldown(remaining, refuseAfterMs)
            ? new CooldownGate(true, 0, strikes, remaining)
            : new CooldownGate(false, remaining, strikes, remaining);
    }

    /**
     * <p>Is this connection error our own refusal to connect, rather than a
     * failure the peer caused? A refusal must not be recorded as a strike: the
     * attempt never ran, so counting refusals would escalate the window on
     * refusals alone, without the peer ever being reached.
     *
     * @param error the connection's error, may be null
     * @return true if the connect was deferred by the destination's cooldown
     * @since 0.9.72+
     */
    static boolean isBackoffRefusal(String error) {
        return error != null && error.startsWith(ERR_CONNECT_BACKOFF);
    }

    /**
     * <p>The log line for a refused connect: which destination, how much of its
     * cooldown is left, and how many failures put it there.
     *
     * @param dest the destination whose cooldown refused the connect
     * @param remainingMs the cooldown left, in ms
     * @param strikes the consecutive failures recorded against it
     * @return the line, never null
     * @since 0.9.72+
     */
    static String backoffRefusal(Hash dest, long remainingMs, int strikes) {
        return "Refusing connect to [" + dest.toShortBase64() +
               "] -> Still cooling down * Cooldown left: " +
               DataHelper.formatDuration(remainingMs) +
               " * Consecutive failures: " + strikes;
    }

    /**
     * <p>The log line for a connect attempt that ran to its end, opened or not.
     * <p>It used to lead with the method name and concatenate the elapsed time
     * as raw milliseconds, so a 45s attempt read as "45000ms" beside every other
     * line's formatted duration, and the reason the attempt failed sat after a
     * colon where the house form puts the outcome after an arrow.
     *
     * @param dest the destination connected to, as the bracketed hash truncation
     * @param error the connection's error, null if the connect opened
     * @param elapsedMs how long the attempt ran, in ms, excluding any cooldown wait
     * @return the line, never null
     * @since 0.9.72+
     */
    static String connectResultLine(String dest, String error, long elapsedMs) {
        return (error != null ? "Connect to [" + dest + "] failed -> " + error
                              : "Connect to [" + dest + "] opened") +
               " * Elapsed: " + DataHelper.formatDuration(elapsedMs);
    }

    /**
     * <p>The throttle key for the connect result entry: one per remote destination and
     * one per outcome, so a peer that never answers writes one row and counts the rest.
     * <p>Keyed on the destination and the outcome only. The elapsed time and the error
     * both vary per attempt, and a key carrying either would never repeat, which is how
     * a throttle becomes a no-op while still looking like a throttle in the source.
     * <p>The outcome has to be in the key even though the row already says it. One
     * destination hosting a looped service measured 159 streams accepted against 55
     * failed connects on 2026-12-23, and the result rows read one opened and 55 failed:
     * the opens shared the destination's single budget with the failures, so the
     * destination that was working was reported as one that was not, and the ratio that
     * would have shown the difference could not be printed.
     *
     * @param destBase32 the destination as {@code Hash.toShortBase32()} renders it
     * @param opened true when the connect opened, false when it ended in an error
     * @return a key that does not vary per occurrence, as {@link Log#infoThrottled}
     *         requires
     * @since 0.9.72+
     */
    static String connectResultKey(String destBase32, boolean opened) {
        return "connect-result-" + (opened ? "opened-" : "failed-") + destBase32;
    }

    /**
     * <p>Pure decision: how long the handshake of a connect attempt took, with the
     * destination's cooldown wait taken back out.
     * <p>The attempt is timed from the moment the caller entered {@code connect()}
     * to the moment the handshake finished, and the cooldown wait sits inside that
     * window - it is charged before the SYN is queued. So on a destination already
     * in cooldown, the elapsed figure is mostly the wait, and both the connect
     * stats and the result line describe the penalty rather than the connect.
     * Measured live on 2026-12-22: {@code stream.connectTime} averaged 50.9s while
     * a handshake opened 2.35s after an outbound tunnel rotation and the cooldown
     * wait averaged 50.5s, and the same blending had already been removed from the
     * failure side by counting {@code stream.connectCooldownMs} apart. The wait is
     * still reported, on its own stat and its own line; it simply stops standing in
     * for the handshake it happened before.
     *
     * @param totalMs the whole attempt, from entering connect to its end, in ms
     * @param cooldownWaitMs milliseconds this attempt spent waiting out a cooldown
     *                       before the SYN, 0 when it did not wait
     * @return the handshake time alone, in ms, never negative
     * @since 0.9.72+
     */
    static long connectHandshakeMs(long totalMs, long cooldownWaitMs) {
        return cooldownWaitMs > 0 ? Math.max(0, totalMs - cooldownWaitMs) : totalMs;
    }

    /**
     * <p>Stream connection pool — reuses established streams to the same destination.
     * Key: destination Hash, Value: deque of pooled connections.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, ConcurrentLinkedDeque<PooledConnection>> _streamPools =
        new ConcurrentHashMap<>(32);

    /**
     * <p>Max idle time before a pooled stream is closed and evicted.
     * Default 20s — balances reuse vs staleness.
     * Tunable via {@code i2p.streaming.poolMaxIdleMs}.
     * @return the pool max idle ms
     */
    private long getPoolMaxIdleMs() {
        return _context.getProperty("i2p.streaming.poolMaxIdleMs", 120 * 1000);
    }

    /**
     * <p>Max pooled streams per destination.
     * Default 8 — limits memory per peer.
     * Tunable via {@code i2p.streaming.poolMaxPerDestination}.
     * @return the pool max per destination
     */
    private int getPoolMaxPerDestination() {
        return _context.getProperty("i2p.streaming.poolMaxPerDestination", 8);
    }

    /**
     * <p>Whether stream pooling is enabled.
     * Disabled by default — pooled connections retain stale remote state
     * that causes zero-data-flow after reuse. Enable only with proper
     * connection state reset.
     * Tunable via {@code i2p.streaming.streamPool.enabled} (default: false).
     * @return whether pool enabled
     */
    private boolean isPoolEnabled() {
        return _context.getProperty("i2p.streaming.streamPool.enabled", false);
    }

    /**
     * <p>Base cooldown between connection attempts to the same failed destination.
     * A destination's actual window escalates from this up to
     * {@link #getDestCooldownMaxMs()} - see {@link #destCooldownMs(int, long, long)}.
     * Tunable via {@code i2p.streaming.destinationCooldownMs} (default: 5000).
     * 0 disables the cooldown entirely.
     *
     * @return the base dest cooldown ms
     */
    private long getDestCooldownMs() {
        return _context.getProperty("i2p.streaming.destinationCooldownMs", 5*1000);
    }

    /**
     * <p>Ceiling for the escalating cooldown of a destination that keeps failing.
     * Tunable via {@code i2p.streaming.destinationCooldownMaxMs} (default: 300000).
     * It is also the age past which a failure record is pruned, so a record
     * cannot be dropped while the window it arms is still running.
     *
     * @return the dest cooldown ceiling ms
     * @since 0.9.72+
     */
    private long getDestCooldownMaxMs() {
        return _context.getProperty("i2p.streaming.destinationCooldownMaxMs", 5*60*1000);
    }

    /**
     * <p>How long a connect will sit out a destination's cooldown before it
     * refuses instead. Below this the caller waits, as it always has; above it
     * the connect fails at once, with no SYN sent and no outbound tunnel used.
     * Tunable via {@code i2p.streaming.destinationCooldownRefuseMs}
     * (default: 30000). Non-positive always waits, which restores the behaviour
     * of waiting out even a multi-minute cooldown.
     *
     * @return the cooldown length past which a connect is refused, in ms
     * @since 0.9.72+
     */
    private long getDestCooldownRefuseMs() {
        return _context.getProperty("i2p.streaming.destinationCooldownRefuseMs", 30*1000);
    }

    /**
     * <p>Remove expired entries from {@link #_destFailures} and {@link #_cooldownWarned}.
     * Called on every failure to prevent unbounded growth, and pruned on the
     * cooldown ceiling rather than the base window - see
     * {@link #failureRecordExpired(long, long, long)}.
     */
    private void trimDestFailures() {
        long now = _context.clock().now();
        long maxMs = getDestCooldownMaxMs();
        long cutoff = now - maxMs;
        for (Iterator<Map.Entry<Hash, long[]>> it = _destFailures.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Hash, long[]> e = it.next();
            if (failureRecordExpired(e.getValue()[0], now, maxMs))
                it.remove();
        }
        for (Iterator<Map.Entry<Hash, Long>> it = _cooldownWarned.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Hash, Long> e = it.next();
            if (e.getValue() < cutoff)
                it.remove();
        }
    }

    /** <p>Rate stat periods for the throttler stats. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Sample periods for the stream-close retransmission ratios. The five
     * minute period is mandatory, not cosmetic: {@code Tuner.getAdditionalStat5Min()}
     * reads exactly FIVE_MINUTES from both stats to measure routing
     * congestion, and a RateStat without that period makes addRateData()
     * silently drop those samples, leaving the tuner with NaN forever.
     * @since 0.9.71+
     */
    static final long[] RTX_RATIO_RATES = { RateConstants.ONE_MINUTE, RateConstants.FIVE_MINUTES,
                                             RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Sample periods for the send-event counters whose ratio the streaming
     * ceiling reads. The five-minute period is required so the event-count
     * ratio can be compared against {@link #RTX_RATIO_RATES} on the same
     * window — without it the two signals live on different clocks and every
     * comparison mixes a 60 s event figure with a 5 min byte figure.
     *
     * @since 0.9.71+
     */
    static final long[] EVENT_RATES = { RateConstants.ONE_MINUTE, RateConstants.FIVE_MINUTES,
                                        RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Register the stream-close retransmission ratio stats, including the
     * five-minute period the router's congestion tuner samples. Separated
     * from the constructor so tests can register against a fresh StatManager
     * without building a whole manager.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.71+
     */
    static void registerRtxRatioStats(StatManager sm) {
        sm.createRequiredRateStat("stream.rtxRatio",
                "Retransmitted share of a stream's transmissions (per mille)",
                "Stream", RTX_RATIO_RATES);
        sm.createRequiredRateStat("stream.rtxRatioBytes",
                "Retransmitted share of a stream's bytes (per mille), the bandwidth-overhead view, less sensitive to small-message connections",
                "Stream", RTX_RATIO_RATES);
    }

    /**
     * <p>Register the three stats that report a connect the router could not route
     * because it has no LeaseSet for the destination: how many sends it refused, how
     * many connects it ended for that reason, and how long one of those ran.
     * <p>Registration is not decoration — {@link StatManager#addRateData(String, long)}
     * looks the name up and drops the sample when the name was never created, so
     * an undeclared stat records nothing and reads as absent rather than wrong.
     * Separated from the constructor, like
     * {@link #registerRtxRatioStats(StatManager)}, so a test can register against
     * a fresh stat manager without building a whole connection manager.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerNoLeaseSetStats(StatManager sm) {
        sm.createRequiredRateStat("stream.con.noLeaseSetStatus",
                "Sends refused, no LeaseSet (count)", "Stream", RATES);
        sm.createRequiredRateStat("stream.con.noLeaseSetAbandoned",
                "Connects ended by No LeaseSet (count)", "Stream", RATES);
        // The count says how often the router sends us away; this says what being
        // sent away costs. Measured live on 2026-12-12, 12 connects a minute ended
        // this way across 17 destinations, while the per-destination cooldown parked
        // callers for up to 45s and never refused one, so nothing separated the wait
        // from the handshake. Whether that churn deserves a harder penalty is a
        // decision this number, not the count, settles.
        sm.createRequiredRateStat("stream.con.noLeaseSetConnectMs",
                "No-LeaseSet connect runtime (ms)", "Stream", RATES);
    }

    /**
     * <p>Register the per-stream lifetime counters published when a stream closes.
     * Separated from the constructor, like
     * {@link #registerRtxRatioStats(StatManager)}, so a test can register
     * against a fresh stat manager without building a whole connection manager.
     * <p>The messages-sent counter uses {@link #EVENT_RATES}, not the shorter
     * throttler periods: {@code Tuner.getAdditionalStat5Min()} reads it and
     * {@code stream.con.lifetimeDupMessagesSent} as the two sides of one
     * volume-weighted loss ratio, and a counter registered without the
     * five-minute period publishes nothing at the window the tuner samples.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerLifetimeStats(StatManager sm) {
        sm.createRequiredRateStat("stream.con.lifetimeMessagesSent", "Messages we send on a stream (messages)", "Stream", EVENT_RATES);
        sm.createRateStat("stream.con.lifetimeMessagesReceived", "Messages we receive on a stream (messages)", "Stream", RATES);
        sm.createRateStat("stream.con.lifetimeBytesSent", "Bytes we send on a stream (bytes)", "Stream", EVENT_RATES);
        sm.createRateStat("stream.con.lifetimeBytesReceived", "Bytes we receive on a stream (bytes)", "Stream", RATES);
        sm.createRateStat("stream.con.lifetimeDupMessagesSent", "Duplicate messages we send on a stream (messages)", "Stream", EVENT_RATES);
        sm.createRateStat("stream.con.lifetimeDupBytesSent", "Bytes we resend on a stream (bytes)", "Stream", EVENT_RATES);
        sm.createRateStat("stream.con.lifetimeDupMessagesReceived", "Duplicate messages we receive on a stream (messages)", "Stream", RATES);
    }

    /** <p>Cache of the property to detect changes. */
    private static volatile String currentBlacklist = "";
    /** <p>Destinations blacklisted across all managers. */
    private static final Set<Hash> _globalBlacklist = new ConcurrentHashSet<>();

    /**
     * <p>Temporary bans keyed by destination hash -&gt; bannedUntil epoch ms.
     * Autoban hammering dests for 24h (or {@code i2p.streaming.tempBanMinutes}).
     * Enforced in {@link #shouldRejectConnection(Packet)} before the
     * port/budget counters so a banned dest no longer consumes its per-dest
     * budget or per-peer throttlers. Expired entries are removed by BanExpiry.
     *
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, Long> _tempBanUntil = new ConcurrentHashMap<>();

    /**
     * <p>Trigger reason for an active temp-ban, kept alongside _tempBanUntil so the
     * enforcement path can tell a client *why* it was banned (e.g. the per-minute
     * limit it tripped). Written on ban, removed on expiry by BanExpiry.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, String> _tempBanReason = new ConcurrentHashMap<>();

    /**
     * <p>Temp bans this destination has already been given inside
     * {@link #BAN_ESCALATION_WINDOW_MS}, with when the last of them was issued.
     * The pair is {@code {count, lastBanAt}}; it outlives the ban itself, so a
     * peer whose 5-minute hold expired and then flooded again is escalated
     * rather than reset. Pruned by {@link BanExpiry} once the window has passed.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, long[]> _banHistory = new ConcurrentHashMap<>();

    /**
     * <p>Rolling refusals per destination, incremented each time the
     * MAXIMUM streams gate refuses a SYN from that dest. Empties when a
     * dest is banned or when BanExpiry clears the window.
     * @since 0.9.71+
     */
    private final ObjectCounter<Hash> _refusalCounter = new ObjectCounter<>();

    /**
     * <p>Live concurrent-stream count keyed by remote destination. Each remote dest
     * gets its own stream budget (captured from the same effective max as the old
     * global gate), so a flood from one dest can no longer starve legitimate
     * clients sharing the listener. Slots are only ever taken by
     * {@link #reserveStreamSlot(ConcurrentHashMap, Hash, int)} (an atomic
     * check-and-reserve, so two SYNs racing the gate cannot both observe "room
     * left") and released through {@link #_streamReservations} so a teardown
     * cannot double-count. Shrunk toward the live table by {@link BanExpiry}
     * only after the same excess is seen twice. @since 0.9.71+.
     */
    private final ConcurrentHashMap<Hash, AtomicInteger> _streamsByDest = new ConcurrentHashMap<>();

    /**
     * <p>Reservation tokens: receive stream ID &rarr; the dest whose budget the
     * stream was admitted under. Bound inside
     * {@link #assignReceiveStreamId(Connection, Hash)} in the same critical
     * section that publishes the ID, and consumed exactly once by
     * {@link #releaseReservation(long)} when that ID leaves the manager. The
     * token, not the connection's remote peer, is the source of truth on
     * teardown, so a connection torn down before its peer was ever learned
     * (or one whose dest hash is expensive to recompute) still returns its
     * slot to the right budget. @since 0.9.71+.
     */
    private final ConcurrentHashMap<Long, Hash> _streamReservations = new ConcurrentHashMap<>(32);

    /**
     * <p>Reconciliation memory: what {@link BanExpiry} last observed for a dest
     * whose ledger count exceeded the live connection table. The excess is
     * only rebased downward when it repeats on a consecutive sweep, which
     * rules out an in-flight reservation (accepted, ID not yet published).
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, Integer> _streamShrinkCandidates = new ConcurrentHashMap<>(16);

    /**
     * <p>Admission barrier: readers hold it across a whole reserve-to-bind span
     * (tryReserveStream through assignReceiveStreamId) so a reservation can
     * never straddle {@link #disconnectAllHard()}'s ledger clear. Without the barrier
     * a SYN admitted mid-clear would bind a token against an erased count and
     * its teardown would then decrement a DIFFERENT stream's fresh count.
     * The write side wraps only the hard-disconnect loop and the clears, so
     * the rare teardown pays for quiescing the (microsecond) admission spans.
     * @since 0.9.71+
     */
    private final ReentrantReadWriteLock _admissionLock = new ReentrantReadWriteLock();

    /**
     * <p>The sweeper owned by this manager. Held so {@link #shutdown} can stop
     * it: a fired-and-cancelled TimedEvent would otherwise re-arm itself from
     * inside {@link BanExpiry#timeReached}, outliving the manager it reads.
     *
     * @since 0.9.71+
     */
    private volatile BanExpiry _banExpiry;

    /**
     * <p>Per-destination burst state for the sub-second SYN gate: value is a two-element
     * array {burstStartMs, count}, updated at most once per validated SYN via
     * compare-and-swap (replace). A dest that quiesces naturally falls out of the
     * next window. No per-dest entries accumulate beyond one array, so this is bounded
     * and cheap on the hot path. Reset per-dest by the SYN-rate sweeper. @since 0.9.71+.
     */
    private final ConcurrentHashMap<Hash, long[]> _recentSyns = new ConcurrentHashMap<>();

    /**
     * <p>Each dest's most recent SYN-burst strikes: the start of the burst window
     * that crossed the threshold, the time that strike was recorded, and how
     * many distinct windows have tripped inside the current strike window.
     * Forgiveness ages from the strike time — window start can precede the
     * strike by up to a whole burst window, and aging from it would forgive
     * a later window's trip early. A trip from a DIFFERENT burst window
     * within {@link #STRIKE_WINDOW_MS} of the last strike adds one, and
     * reaching {@link #PROP_TEMP_BAN_STRIKES} of them autobans; repeat trips
     * inside the window that already struck are ignored, so a single unlucky
     * page-load burst never bans no matter how far over threshold it goes.
     * After the strike window the entry is swept by BanExpiry.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Hash, SynStrike> _synBurstStrikes = new ConcurrentHashMap<>();

    /**
     * <p>Cached sub-second burst config, refreshed by the BanExpiry sweeper rather than
     * re-read from the property store on every validated SYN (hot path).
     * @since 0.9.71+
     */
    private volatile long _synRateMs = DEFAULT_TEMP_BAN_RATE_MS;
    /** <p>SYNs in a burst that trigger a temp ban. */
    private volatile int _synBurst = DEFAULT_TEMP_BAN_SYN_BURST;
    /**
     * <p>Cached strikes-to-ban count, refreshed by the BanExpiry sweeper. 0 or 1
     * is raised to 2 at the decision point, so no setting can let a single
     * burst window ban on its own.
     * @since 0.9.71+
     */
    private volatile int _tempBanStrikes = DEFAULT_TEMP_BAN_STRIKES;

    /**
     * <p>Cached autoban duration (ms) and refusal threshold, refreshed by the
     * BanExpiry sweeper so the hot path (isTempBanned / refusal latch) avoids
     * per-SYN property-store reads. Snapshot-at-mark-time still holds: a ban uses
     * the duration current when it was placed.
     * @since 0.9.71+
     */
    private volatile long _tempBanMs = DEFAULT_TEMP_BAN_MINUTES * 60L * 1000L;
    /** <p>Ceiling a repeat ban doubles up to, see {@link #PROP_TEMP_BAN_ESCALATE_MAX_MINUTES}. */
    private volatile long _tempBanMaxMs = DEFAULT_TEMP_BAN_ESCALATE_MAX_MINUTES * 60L * 1000L;
    /** <p>Refusals that trigger a temp ban. */
    private volatile long _tempBanRefusals = DEFAULT_TEMP_BAN_REFUSALS;

    /**
     * <p>Handshakes refused to one destination inside
     * {@link #SYN_ACK_REFUSAL_WINDOW_MS} before it is banned outright, see
     * {@link #PROP_SYN_ACK_REFUSAL_BAN}.
     */
    private volatile int _synAckRefusalBan = DEFAULT_SYN_ACK_REFUSAL_BAN;

    /**
     * <p>Cached autoban switch ({@link #PROP_AUTOBAN}), refreshed by the BanExpiry
     * sweeper like the other hot-path config. When false, banPeer() is a no-op,
     * the SYN burst gates do not count or strike, and no SYN is dropped for a
     * would-ban trip. Bans placed while it was enabled still expire naturally.
     * @since 0.9.71+
     */
    private volatile boolean _autobanEnabled = DEFAULT_AUTOBAN != 0;

    /**
     * <p>Blacklist property for streaming.
     * @since 0.9.3
     */
    public static final String PROP_BLACKLIST = "i2p.streaming.blacklist";

    /**
     * <p>Autoban property: a dest is temporarily banned until this many minutes after
     * it first trips a flood threshold. Default 5 minutes. Short enough that
     * a legitimate client's retry window (30s connect timeout) overlaps with
     * the ban expiry, so retries succeed on the next attempt.  The previous
     * 24-hour default was far too aggressive: a burst of page-load SYNs from
     * a browser (local or remote) could ban a peer for an entire day.
     * Tunable via {@code i2p.streaming.tempBanMinutes}. 0 disables autoban. @since 0.9.71+.
     */
    public static final String PROP_TEMP_BAN_MINUTES = "i2p.streaming.tempBanMinutes";
    /** <p>The default temp ban lasts 5 minutes. */
    private static final long DEFAULT_TEMP_BAN_MINUTES = 5;

    /**
     * <p>Autoban property: the ceiling a repeat temp ban grows to inside
     * {@link #BAN_ESCALATION_WINDOW_MS}, doubling from {@link #PROP_TEMP_BAN_MINUTES}
     * with each further trip. Default 30 minutes; a value at or below the base
     * turns escalation off.
     * <p>A flat 5-minute ban does not hold out a peer that floods us for hours.
     * Measured live on 2026-12-07 over 18 hours: two destinations took 145 of
     * the 334 autobans this router issued - 73 and 72 bans each, one every
     * 15 minutes - so each was banned only about a third of the time while
     * sending 3,800 and 3,330 refused SYNs an hour. Escalation is what makes the
     * hold outlast the flood instead of pacing it. Only the SYN-flood and
     * refusal gates escalate; the connection-count limits, which a busy
     * legitimate client reaches on volume alone, do not.
     * <p>Tunable via {@code i2p.streaming.tempBanEscalateMaxMinutes}.
     *
     * @since 0.9.72+
     */
    public static final String PROP_TEMP_BAN_ESCALATE_MAX_MINUTES = "i2p.streaming.tempBanEscalateMaxMinutes";
    /** <p>Repeat bans double up to half an hour. */
    private static final int DEFAULT_TEMP_BAN_ESCALATE_MAX_MINUTES = 30;

    /**
     * <p>How far back a previous temp ban still counts as a repeat for the same
     * destination.
     * <p>Six hours: the two repeat flooders measured on 2026-12-07 banned every
     * 15 minutes for most of a day, so a window of hours is what lets the hold
     * climb through a long flood, while a one-off burst a day ago stays a
     * one-off.
     *
     * @since 0.9.72+
     */
    static final long BAN_ESCALATION_WINDOW_MS = 6 * 60 * 60 * 1000L;

    /**
     * <p>Autoban property: whether autoban enforcement is enabled.
     * 0 disables (no new bans are recorded and the SYN flood gates do not
     * strike or drop); nonzero enables. Default on. The BanExpiry sweeper runs
     * regardless, so per-dest gate state stays bounded and the cached autoban
     * config keeps refreshing while enforcement is off. @since 0.9.71+.
     */
    public static final String PROP_AUTOBAN = "i2p.streaming.autoban";
    /** <p>Negative means no permanent autoban. */
    private static final int DEFAULT_AUTOBAN = -1;

    /**
     * <p>Autoban property: refusals from a single dest within a one-minute window
     * (as counted by _refusalCounter) at which the dest is auto-banned.
     * Tunable via {@code i2p.streaming.tempBanRefusals}. @since 0.9.71+.
     */
    public static final String PROP_TEMP_BAN_REFUSALS = "i2p.streaming.tempBanRefusals";
    /** <p>Default refused connections that trigger a temp ban. */
    private static final long DEFAULT_TEMP_BAN_REFUSALS = 100;

    /**
     * <p>Autoban property: handshakes refused to one destination, because its last
     * SYN-ACK went unanswered, at which the peer is held out outright instead of
     * refused per SYN. {@code 0} turns the gate off.
     * <p>The cooldown gate refuses a peer's SYNs at the door while its cooldown
     * runs, and a peer that keeps retrying never leaves that state: over 568
     * minutes one destination was refused 216 times and another 53, and both kept
     * arriving at roughly one SYN per second. Refusing is a per-packet decision
     * with no memory; a ban is what ends it.
     * Tunable via {@code i2p.streaming.synAckRefusalBan}.
     *
     * @since 0.9.72+
     */
    public static final String PROP_SYN_ACK_REFUSAL_BAN = "i2p.streaming.synAckRefusalBan";
    /**
     * <p>Refusals inside {@link #SYN_ACK_REFUSAL_WINDOW_MS} that trigger the ban.
     * <p>Two hundred, read off the measured refusal pace. A peer whose return path
     * to us is down retries at roughly one SYN a second, and the cooldown re-arms
     * each time one of its accepted handshakes gives up, so it is refused almost
     * continuously: the refusals stat peaked at 96 in one minute across all peers
     * ({@code stream.synAckCooldownRefused}) and one destination filled 216 of the
     * logged refusals of a 568-minute window. Two hundred refusals is about three
     * minutes of that pace - long enough that a client whose path blipped once is
     * never held out, short enough that the loop ends in minutes rather than hours.
     * A peer held out this way could not have established with us in any case: the
     * condition that armed the cooldown is that it cannot carry our SYN-ACK back.
     */
    static final int DEFAULT_SYN_ACK_REFUSAL_BAN = 200;

    /**
     * <p>Autoban property: a dest sending more than tempBanSynBurst SYNs within a
     * tempBanSynRate-ms rolling window is auto-banned. This is the sub-second
     * rate gate: a legit client (e.g. a BitTorrent announce on a timer) never bursts
     * tens of SYNs within a few hundred ms, but the observed tracker flood does
     * (~25 SYNs in 259ms). Catches the burst before it consumes the stream budget.
     * @since 0.9.71+
     */
    public static final String PROP_TEMP_BAN_RATE_MS = "i2p.streaming.tempBanSynRate";
    /** <p>The default SYN rate window is 1 second. */
    private static final long DEFAULT_TEMP_BAN_RATE_MS = 1000;

    /**
     * <p>Autoban property: sub-second burst threshold (SYNs within rate window).
     * Default 40 SYNs per 1s = 40 req/s instantaneous.
     * A browser page load can fire 15-20 parallel connections, each with SYN
     * retransmits; empty-response retry dual-race adds up to 4 SYNs/s per
     * dest. The threshold must sit well above legitimate bursts so only a
     * serious abuser trips it. First trip is a strike (no ban); a second
     * trip within {@link #STRIKE_WINDOW_MS} autobans.
     * @since 0.9.71+
     */
    public static final String PROP_TEMP_BAN_SYN_BURST = "i2p.streaming.tempBanSynBurst";
    /** <p>Default SYNs in a burst that trigger a temp ban. */
    private static final int DEFAULT_TEMP_BAN_SYN_BURST = 40;

    /**
     * <p>Autoban property: how many DISTINCT burst windows inside
     * {@link #STRIKE_WINDOW_MS} a dest must trip before the SYN-burst gate
     * autobans it. Default 3.
     * <p>A single burst window is not abuse: a browser page load, a client with
     * a high concurrent-stream ceiling, or a peer resuming after a pause can all
     * legitimately cross the sub-second threshold. Two was low enough that a
     * merely busy peer could lose five minutes of connectivity, so the default
     * demands sustained tripping of the gate. Raise it further on a
     * high-legitimate-traffic router, or set {@link #PROP_AUTOBAN} 0 to turn
     * off autoban entirely (which also disables the refusal-based ban).
     * <p>Values below 2 are raised to 2: a single window must never ban alone.
     * Tunable via {@code i2p.streaming.tempBanStrikes}.
     * @since 0.9.71+
     */
    public static final String PROP_TEMP_BAN_STRIKES = "i2p.streaming.tempBanStrikes";
    /** <p>Temp bans before a permanent ban. */
    private static final int DEFAULT_TEMP_BAN_STRIKES = 3;

    /**
     * <p>Strike window for the multi-strike SYN-burst gate: strikes more than
     * this many ms apart are forgiven, so the required count has to be met
     * inside one rolling window. A dest that trips once and then quiesces for
     * the window is forgiven (single unlucky page-load burst).
     * @since 0.9.71+
     */
    static final long STRIKE_WINDOW_MS = 60 * 1000;

    /**
     * <p>Ban a dest for the configured duration. Idempotent; an existing longer ban
     * is left in place so repeated abuse can't shrink it. No-op when autoban is
     * disabled ({@link #PROP_AUTOBAN} 0) or the duration is 0.
     *
     * @param h dest hash to ban
     * @param why human-readable trigger, e.g. "exceeded max 50 conns/minute"
     * @param now current clock time
     * @param escalate whether this trigger escalates. True for the SYN-flood and
     *                 refusal gates, whose thresholds only behaviour that looks
     *                 abusive reaches, so a repeat inside
     *                 {@link #BAN_ESCALATION_WINDOW_MS} is a pattern. False for
     *                 the connection-count limits, which a busy legitimate client
     *                 reaches on volume alone - escalating those would lock a
     *                 proxy out for half an hour for being busy.
     * @return true if the dest is banned after this call (newly banned,
     *         extended, or already banned); false if bans are disabled
     * @since 0.9.71+
     */
    boolean banPeer(Hash h, String why, long now, boolean escalate) {
        return banPeer(h, why, now, _tempBanMs, escalate);
    }

    /**
     * <p>As {@link #banPeer(Hash, String, long, boolean)}, with the first-offense hold
     * named by the trigger rather than taken from the configured temp-ban minutes.
     * <p>A gate that only fires on behaviour already judged abusive wants a hold of
     * its own size: the SYN-ACK refusal gate holds an hour, where the shared
     * five-minute hold is over before a peer retrying at a SYN a second changes
     * anything. Escalation still applies above it, so a ceiling below the base
     * simply leaves the base alone.
     *
     * @param h dest hash to ban
     * @param why human-readable reason the trigger fired, logged with the ban
     * @param now current clock time
     * @param baseMs the first-offense hold in ms, 0 or less for no ban
     * @param escalate whether a repeat inside {@link #BAN_ESCALATION_WINDOW_MS}
     *                 grows the hold
     * @return true if the dest is banned after this call
     * @since 0.9.72+
     */
    boolean banPeer(Hash h, String why, long now, long baseMs, boolean escalate) {
        long ms = baseMs;
        if (ms <= 0 || !_autobanEnabled)
            return false;
        int repeats = 0;
        if (escalate) {
            // One atomic read-modify-write. The SYN-burst gate runs on an accept
            // worker and the refusal gate on a packet handler, and both can reach
            // this for the same destination in the same instant. A get-then-put
            // pair lets each read the same ordinal and write the same next one, so
            // the doubling loses a step - the two flooding peers were banned 73 and
            // 72 times in 18 hours and escalated fewer times than that - and the row
            // below reports a hold the map never recorded.
            repeats = recordBan(_banHistory, h, now, BAN_ESCALATION_WINDOW_MS);
            ms = banDurationMs(ms, _tempBanMaxMs, repeats);
        }
        long until = now + ms;
        // One ban per destination until it expires. A hold already in force is
        // never re-timed - not by a shorter trigger and not by a longer one - so
        // the escalation recorded above takes effect at the next mint, after this
        // ban has run its course.
        //
        // An entry whose expiry has passed is not a hold in force, and
        // putIfAbsent() let one win anyway. BanExpiry drops lapsed entries once a
        // minute, so for up to a minute after a hold ran its course the trigger
        // minted nothing at all: the row claimed a ban was kept, the escalation
        // step was spent on nothing, and the destination connected freely.
        // Measured 1,382 such rows in one ring file, the oldest entry 34s past
        // its expiry. compute() replaces a lapsed entry in the same step, so the
        // next hold lands the moment the previous one ends.
        final long[] keptUntil = new long[] {NO_HOLD};
        _tempBanUntil.compute(h, (k, prev) -> {
            long next = installHold(prev, until, now);
            keptUntil[0] = prev != null && next == prev.longValue() ? prev.longValue() : NO_HOLD;
            return Long.valueOf(next);
        });
        boolean isNew = keptUntil[0] == NO_HOLD;
        if (isNew) {_tempBanReason.put(h, why);}
        _refusalCounter.clear(h);
        if (_log.shouldInfo()) {
            String who = "[" + h.toShortBase32() + "]";
            String event;
            String outcome;
            if (isNew) {
                event = "Autobanning " + who;
                outcome = "Held out for " + DataHelper.formatDuration(ms);
            } else {
                // The trigger fired and nothing changed: the ban already in force
                // runs to its own expiry. Say what is in effect and how long it
                // has left, rather than writing "Autobanning" over a hold that
                // was never re-timed. installHold() only keeps a live entry, so
                // the remaining time is never negative.
                event = "Banning " + who;
                outcome = "A ban already in force is kept * Remaining: " +
                          DataHelper.formatDuration(keptUntil[0] - now);
            }
            _log.info(event + " -> " + outcome + "\n* Reason: " + why +
                      (repeats > 1 ? " * Ban number: " + repeats : ""));
        }
        return true;
    }

    /**
     * <p>Sentinel for "no hold is in force", used where a hold's expiry would
     * otherwise be confused with a real epoch time.
     */
    private static final long NO_HOLD = -1;

    /**
     * <p>The expiry to record for a destination being banned now: a hold still in
     * force keeps its own expiry, and anything else - no entry at all, or one
     * whose time has already passed - takes the new one.
     * <p>The lapsed case is the whole point. Entries are pruned on a one-minute
     * sweep, so between a hold expiring and the next sweep the map still holds a
     * dead expiry, and treating that as a ban in force drops the new ban.
     *
     * @param prev the expiry recorded for the destination, null if it has none
     * @param until the expiry this trigger would mint, in ms since the epoch
     * @param now current clock time, in ms since the epoch
     * @return the expiry to store, in ms since the epoch
     * @since 0.9.72+
     */
    static long installHold(Long prev, long until, long now) {
        return banActive(prev, now) ? prev.longValue() : until;
    }

    /**
     * <p>Pure admission decision for the per-dest stream budget: one more stream
     * fits while the dest's live count is strictly below the ceiling.
     * A non-positive ceiling disables the gate entirely (no cap enforced).
     * @param held streams currently reserved by the dest
     * @param max the per-dest concurrent stream ceiling
     * @return true if a further stream would stay under the ceiling
     * @since 0.9.71+
     */
    static boolean canReserveStream(int held, int max) {
        return max <= 0 || held < max;
    }

    /**
     * <p>Pure decision for the per-destination stream budget: a dest is over budget
     * once its live concurrent-stream count reaches the per-dest ceiling.
     * A non-positive ceiling disables the gate entirely.
     * @param streamCount live streams currently held by the dest
     * @param max the per-dest concurrent stream ceiling
     * @return true if the dest is at or over its own budget
     * @since 0.9.71+
     */
    static boolean tooManyStreamsForDest(int streamCount, int max) {
        return max > 0 && streamCount >= max;
    }

    /**
     * <p>Atomically take one stream slot from a dest's budget: the ceiling check
     * and the increment happen inside a single per-key {@code compute()}, so
     * two SYNs racing the gate can no longer both observe "room left" and
     * admit past the ceiling (the check-then-add this replaced).
     * <p>Refusal leaves the counter untouched, so a rejected SYN never costs
     * the dest anything. An unknown dest (null hash) is admitted without
     * accounting, matching the old gate's "no hash, no budget" behavior.
     *
     * @param ledger the per-dest stream ledger, non-null
     * @param h remote dest hash, may be null
     * @param max the per-dest concurrent stream ceiling; &le; 0 disables the gate
     * @return true if the slot was taken (the caller now owns a slot and must
     *         either bind it to a reservation token or release it)
     * @since 0.9.71+
     */
    static boolean reserveStreamSlot(ConcurrentHashMap<Hash, AtomicInteger> ledger,
                                     Hash h, int max) {
        if (h == null)
            return true;
        final boolean[] admitted = new boolean[1];
        ledger.compute(h, (key, cur) -> {
            int held = cur == null ? 0 : cur.get();
            if (!canReserveStream(held, max))
                return cur;
            admitted[0] = true;
            if (cur == null)
                return new AtomicInteger(1);
            cur.incrementAndGet();
            return cur;
        });
        return admitted[0];
    }

    /**
     * <p>Return one stream slot to a dest's budget. The count is clamped at zero
     * and the entry is dropped once drained, so a mismatched teardown can
     * never drive a budget negative (which would hand out free slots) and an
     * idle dest leaves no entry behind.
     *
     * @param ledger the per-dest stream ledger, non-null
     * @param h remote dest hash, null-safe
     * @since 0.9.71+
     */
    static void releaseStreamSlot(ConcurrentHashMap<Hash, AtomicInteger> ledger, Hash h) {
        if (h == null)
            return;
        ledger.computeIfPresent(h, (key, cur) -> {
            cur.updateAndGet(v -> v > 1 ? v - 1 : 0);
            return cur.get() > 0 ? cur : null;
        });
    }

    /**
     * <p>Read the stream count a dest is actually holding in the ledger, or 0 if
     * it holds none.
     * @param ledger the per-dest stream ledger, non-null
     * @param h remote dest hash, non-null
     * @return the reserved stream count for the dest, never negative
     * @since 0.9.71+
     */
    static int streamSlotCount(ConcurrentHashMap<Hash, AtomicInteger> ledger, Hash h) {
        if (h == null)
            return 0;
        AtomicInteger c = ledger.get(h);
        return c == null ? 0 : Math.max(0, c.get());
    }

    /**
     * <p>Consume the reservation token bound to a receive stream ID, releasing
     * the dest budget slot it owns. A token is removed first and released
     * after, so concurrent teardowns of the same ID cannot both return the
     * slot; a missing token is a no-op rather than a guess about which dest
     * to debit.
     *
     * @param tokens receive stream ID &rarr; dest hash, non-null
     * @param ledger the per-dest stream ledger, non-null
     * @param receiveStreamId the connection's receive stream ID
     * @return the dest hash whose slot was released, or null if no token was bound
     * @since 0.9.71+
     */
    static Hash consumeReservation(ConcurrentHashMap<Long, Hash> tokens,
                                   ConcurrentHashMap<Hash, AtomicInteger> ledger,
                                   long receiveStreamId) {
        Hash h = tokens.remove(Long.valueOf(receiveStreamId));
        if (h != null)
            releaseStreamSlot(ledger, h);
        return h;
    }

    /**
     * <p>Decrement a connect-attempt waiter count without ever going negative.
     * <p>Waiters are released from a {@code finally} around the wait loop, so
     * an abandoned or failed attempt always drains its own increment exactly
     * once and a double release can only stop at zero.
     *
     * @param waiting the waiter counter, non-null
     * @return the value after the release, or the unchanged value if it was
     *         already zero
     * @since 0.9.71+
     */
    static int releaseWaiting(AtomicInteger waiting) {
        for (;;) {
            int n = waiting.get();
            if (n <= 0)
                return n;
            if (waiting.compareAndSet(n, n - 1))
                return n - 1;
        }
    }

    /**
     * <p>Pure reconciliation step for one dest: how much of a ledger count that
     * exceeds the live connection table should survive this sweep.
     * <p>The excess is only dropped when the SAME excess was recorded by the
     * previous sweep (the candidate), which means it persisted across a whole
     * sweep interval and therefore cannot be an in-flight reservation
     * admitted moments before the first sweep. Counts at or below the table
     * are never raised: the ledger only ever shrinks toward observed reality,
     * so a sweep can free leaked slots but can never hand out new ones.
     * <p>Even a repeated candidate cannot shrink below the bound-token floor.
     * A release followed by a re-reserve can return the count to the same
     * value while the observed snapshot still shows the old, smaller table
     * (ABA): shrinking to observed there would erase brand-new reservations.
     * Tokens are bound one-per-admission, so {@code max(observed, boundTokens)}
     * is never below the live floor and a genuine leak (no token behind the
     * excess) still shrinks to observed.
     *
     * @param held the count currently in the ledger
     * @param observed the count of live connections for the dest
     * @param candidate the excess last sweep recorded for this dest, or null
     * @param boundTokens reservation tokens bound for this dest right now
     * @return the count to keep in the ledger this sweep
     * @since 0.9.71+
     */
    static int reconcileStreamCount(int held, int observed, Integer candidate, int boundTokens) {
        if (observed >= held)
            return held;
        if (candidate != null && candidate.intValue() == observed) {
            int floor = Math.max(observed, boundTokens);
            return floor < held ? floor : held;
        }
        return held;
    }

    /**
     * <p>Reconcile the per-dest stream ledger against the live connection table.
     * See {@link #reconcileStreamCount(int, int, Integer, int)} for the policy;
     * this walks the ledger, records or clears per-dest candidates, and prunes
     * candidates for dests that have left the ledger.
     * <p>A rebase is applied with a compare-and-set on the count we read, so a
     * reserve or release landing mid-sweep makes us skip that dest rather than
     * overwrite the newer value.
     *
     * @param ledger the per-dest stream ledger, non-null
     * @param observed live connection count per dest, non-null
     * @param candidates sweep-over-sweep observation memory, non-null
     * @param boundTokens reservation tokens bound per dest, non-null
     * @since 0.9.71+
     */
    static void reconcileStreamSlots(ConcurrentHashMap<Hash, AtomicInteger> ledger,
                                     Map<Hash, Integer> observed,
                                     ConcurrentHashMap<Hash, Integer> candidates,
                                     Map<Hash, Integer> boundTokens) {
        for (Map.Entry<Hash, AtomicInteger> e : ledger.entrySet()) {
            Hash h = e.getKey();
            Integer obs = observed.get(h);
            int obsCount = obs == null ? 0 : obs.intValue();
            Integer tok = boundTokens.get(h);
            int tokens = tok == null ? 0 : tok.intValue();
            AtomicInteger c = e.getValue();
            int held = c.get();
            int kept = reconcileStreamCount(held, obsCount, candidates.get(h), tokens);
            if (kept < held) {
                for (;;) {
                    int cur = c.get();
                    if (cur != held || cur <= kept)
                        break;
                    if (c.compareAndSet(cur, kept))
                        break;
                }
                // The observed excess was accepted, so this dest owes no
                // further candidate; a fresh one starts on the next sighting.
                candidates.remove(h);
            } else if (obsCount < held) {
                candidates.put(h, Integer.valueOf(obsCount));
            } else {
                candidates.remove(h);
            }
            // Idle dests must not leave zero entries behind (they are not
            // released through releaseStreamSlot()'s drain path above).
            ledger.computeIfPresent(h, (key, cur) -> cur.get() > 0 ? cur : null);
        }
        candidates.keySet().retainAll(ledger.keySet());
    }

    /**
     * <p>Take a stream slot from this dest's budget. See
     * {@link #reserveStreamSlot(ConcurrentHashMap, Hash, int)}.
     * @param h remote dest hash, non-null on every real path
     * @param max the per-dest concurrent stream ceiling
     * @return true if the slot was taken
     * @since 0.9.71+
     */
    private boolean tryReserveStream(Hash h, int max) {
        return reserveStreamSlot(_streamsByDest, h, max);
    }

    /**
     * <p>Return a stream slot taken outside the token protocol (a SYN rejected
     * after admission, or a connection built before a token was bound).
     * @param h remote dest hash, null-safe
     * @since 0.9.71+
     */
    private void releaseStream(Hash h) {
        releaseStreamSlot(_streamsByDest, h);
    }

    /**
     * <p>Consume the reservation bound to a receive stream ID, releasing its slot.
     * @param receiveStreamId the connection's receive stream ID
     * @return the dest hash released, or null if no token was bound
     * @since 0.9.71+
     */
    private Hash releaseReservation(long receiveStreamId) {
        return consumeReservation(_streamReservations, _streamsByDest, receiveStreamId);
    }

    /**
     * <p>Release whatever this connection still holds against a dest budget:
     * first its reservation token, and only if no token was bound, its remote
     * peer (a connection built outside the reservation protocol, so the slot
     * must still be drained or the budget leaks forever).
     * <p>The release is claimed on the connection first: any path may reach
     * here for a connection whose slot was already returned (a hard-disconnect
     * sweep racing an async teardown, or a teardown after the sweeper
     * released it), and the peer fallback would then decrement a DIFFERENT
     * stream's count. The claim is re-armed by
     * {@link #assignReceiveStreamId(Connection, Hash)} when a pooled connection
     * starts a new generation.
     *
     * @param con the connection leaving the manager, non-null
     * @return the dest hash released, or null if nothing was held
     * @since 0.9.71+
     */
    private Hash releaseConnectionReservation(Connection con) {
        if (!con.claimSlotRelease())
            return null;
        Hash released = releaseReservation(con.getReceiveStreamId());
        if (released != null)
            return released;
        Destination peer = con.getRemotePeer();
        if (peer != null)
            releaseStream(peer.calculateHash());
        return null;
    }

    /**
     * <p>The stored trigger description for an active temp-ban, if any.
     * @param h destination hash to look up
     * @return the recorded reason, or null if none stored
     * @since 0.9.71+
     */
    private String tempBanReason(Hash h) {
        return _tempBanReason.get(h);
    }

    /**
     * <p>Repeat bans one destination is tracked for. Doubling from 5 minutes reaches
     * the 30-minute ceiling on the fourth trip, so counting further changes
     * nothing and only risks the counter running away.
     *
     * @since 0.9.72+
     */
    static final int MAX_BAN_REPEATS = 8;

    /**
     * <p>Pure decision: which temp ban this destination is on, counting the one
     * being placed now.
     * <p>A ban a day ago is a one-off, not a pattern, so the count restarts once
     * {@code windowMs} has passed since the last one. Measured live on
     * 2026-12-07: the two flooding destinations were banned 73 and 72 times in
     * 18 hours - one every 15 minutes - and each time the hold started again at
     * five minutes, so the ban paced the flood instead of ending it.
     *
     * @param history the destination's {@code {count, lastBanAt}} pair, or null
     *                if it has never been banned
     * @param nowMs current time in ms
     * @param windowMs how far back an earlier ban still counts as a repeat
     * @return the ordinal of this ban, at least 1 and at most
     *         {@link #MAX_BAN_REPEATS}
     * @since 0.9.72+
     */
    static int banRepeatCount(long[] history, long nowMs, long windowMs) {
        if (history == null || nowMs - history[1] >= windowMs) {return 1;}
        return (int) Math.min(MAX_BAN_REPEATS, Math.max(1, history[0]) + 1);
    }

    /**
     * <p>Pure decision: the history entry for the ban being placed now - which ban
     * of the window it is, and when it was placed.
     * <p>One step, so the map update that stores it can be a single
     * {@code compute()}. The SYN-burst gate runs on an accept worker and the
     * refusal gate on a packet handler, and both can ban the same destination in
     * the same instant; a read-then-write pair hands both the same ordinal, so
     * the doubling loses a step.
     *
     * @param history the destination's {@code {count, lastBanAt}} pair, or null
     *                if it has never been banned
     * @param nowMs current time in ms
     * @param windowMs how far back an earlier ban still counts as a repeat
     * @return the {@code {ordinal, nowMs}} pair to store, never null
     * @since 0.9.72+
     */
    static long[] nextBanHistory(long[] history, long nowMs, long windowMs) {
        return new long[] {banRepeatCount(history, nowMs, windowMs), nowMs};
    }

    /**
     * <p>Record the ban being placed now and report which ban of the window it is.
     * <p>The read and the write are one {@code compute()} on the map, which is
     * the point: the SYN-burst gate runs on an accept worker and the refusal gate
     * on a packet handler, and both can ban the same destination in the same
     * instant. A get-then-put pair hands both the same ordinal, so the doubling
     * loses a step and the log names a hold the map never stored.
     *
     * @param history the per-destination {@code {count, lastBanAt}} map, never null
     * @param peer the destination being banned
     * @param nowMs current time in ms
     * @param windowMs how far back an earlier ban still counts as a repeat
     * @return the ordinal of this ban, at least 1 and at most
     *         {@link #MAX_BAN_REPEATS}
     * @since 0.9.72+
     */
    static int recordBan(Map<Hash, long[]> history, Hash peer, long nowMs, long windowMs) {
        return (int) history.compute(peer, (k, cur) -> nextBanHistory(cur, nowMs, windowMs))[0];
    }

    /**
     * <p>Pure decision: how long to hold a destination out, given which ban of the
     * window it is.
     * <p>Doubling, capped: the first hold stays the short one that lets a
     * legitimate client's own retry succeed on the next attempt, while a peer
     * that floods again the moment its hold expires is held out longer each
     * time, up to the configured ceiling. A ceiling at or below the base turns
     * escalation off, and a base of 0 means no ban at all.
     *
     * @param baseMs the first-offense hold in ms, 0 or less for no ban
     * @param ceilingMs the longest hold escalation may reach
     * @param repeats which ban this is, from {@link #banRepeatCount(long[], long, long)},
     *                or 0 from a trigger that does not escalate - a connection-count
     *                limit, where volume alone reaches the threshold and a busy
     *                proxy must not be held out longer for being busy
     * @return the hold in ms, never below {@code baseMs} unless {@code baseMs}
     *         is not positive
     * @since 0.9.72+
     */
    static long banDurationMs(long baseMs, long ceilingMs, int repeats) {
        if (baseMs <= 0) {return 0;}
        long ms = baseMs;
        for (int i = 1; i < Math.max(1, repeats) && ms < ceilingMs; i++) {
            ms = Math.min(ceilingMs, ms * 2);
        }
        return ms;
    }

    /**
     * <p>Whether the dest is currently temp-banned.
     * @param h dest hash to check
     * @param now current clock time
     * @return true if temp-banned and not yet expired
     * @since 0.9.71+
     */
    boolean isTempBanned(Hash h, long now) {
        if (_tempBanMs <= 0)
            return false;
        return banActive(_tempBanUntil.get(h), now);
    }

    /**
     * <p>Whether a bannedUntil time is still in the future.
     * @param bannedUntil epoch ms; null treated as not banned
     * @param now current clock time
     * @return true if bannedUntil is non-null and greater than now
     * @since 0.9.71+
     */
    static boolean banActive(Long bannedUntil, long now) {
        return bannedUntil != null && bannedUntil.longValue() > now;
    }

    /**
     * <p>Whether a dest has tripped the autoban refusal threshold.
     * @param refusals count of refusals seen for the dest in the current window
     * @param threshold configured refusals-to-ban threshold
     * @return true when refusals exceed threshold
     * @since 0.9.71+
     */
    static boolean refusalThresholdMet(long refusals, long threshold) {
        return threshold > 0 && refusals > threshold;
    }

    /**
     * <p>Pure decision for the sub-second SYN-burst gate: whether a dest has sent
     * more than {@code burst} SYNs within the last {@code windowMs} ms.
     * @param burstStartMs epoch ms of the first SYN in the current burst window
     *                     (the ''oldest'' still counted), null if none
     * @param count number of SYNs attributed to the open window
     * @param now current clock time
     * @param windowMs rolling window length
     * @param burst SYNs-per-window that constitutes an abusive burst
     * @return true if the dest tripped the burst gate
     * @since 0.9.71+
     */
    static boolean synBurstTripped(Long burstStartMs, int count, long now, long windowMs, int burst) {
        if (windowMs <= 0 || burst <= 0)
            return false;
        if (burstStartMs == null)
            return false;
        if (now - burstStartMs.longValue() >= windowMs)
            return false;
        return count > burst;
    }

    /**
     * <p>Whether a SYN from a dest tripped the sub-second burst gate. Side effects:
     * records the SYN in the per-dest rolling window. Allocation-free on the hot
     * path: an existing window is bumped in place rather than replaced, and the
     * window/burst limits are read from cached volatile fields refreshed by the
     * BanExpiry sweeper. Call only for a validated SYN source.
     * <p>The autoban policy is a parameter, snapshotted once per SYN by the
     * caller, so one SYN can never be counted under one policy and then
     * recorded (or not) under a different one that changed mid-evaluation.
     *
     * @param h dest hash to record against
     * @param now current clock time
     * @param autoban the autoban policy snapshotted when this SYN was evaluated
     * @return the window start of the burst window that tripped (used to key
     *         the strike to a distinct burst), or -1 if this SYN did not trip
     *         the gate (below threshold, window just re-armed, gate disabled,
     *         or autoban enforcement off)
     * @since 0.9.71+
     */
    private long checkSynBurst(Hash h, long now, boolean autoban) {
        if (!autoban)
            return -1;
        long windowMs = _synRateMs;
        int burst = _synBurst;
        if (windowMs <= 0 || burst <= 0)
            return -1;
        long[] cur = _recentSyns.get(h);
        if (cur == null) {
            // no active window: start a fresh one. One allocation per new dest
            // is fine; the flood path for an already-banned dest is
            // short-circuited before this is ever reached.
            long[] init = {now, 1};
            long[] prev = _recentSyns.putIfAbsent(h, init);
            if (prev == null)
                return -1;
            cur = prev;
        }
        // Hot path: bump in place under the per-dest window lock so concurrent
        // SYNs can only be lost to a (safe) under-count, never a lost update
        // that over-counts a dest toward a ban. The age check is done inside
        // the lock too: once the window ages out, putIfAbsent can never replace
        // the stale entry, so without re-arming in place the burst gate would go
        // dead until the periodic sweep removes the entry.
        synchronized (cur) {
            if (now - cur[0] >= windowMs) {
                cur[0] = now;
                cur[1] = 1;
                return -1;
            }
            cur[1] = cur[1] + 1;
            if (synBurstTripped(cur[0], (int) cur[1], now, windowMs, burst))
                return cur[0];
            return -1;
        }
    }

    /**
     * <p>Outcome of evaluating one SYN burst-gate trip against the dest's recorded
     * strike.
     * @since 0.9.71+
     */
    enum SynBurstAction {
        /** <p>Repeat trip inside the window that already struck, or the gate is disabled. */
        IGNORE,
        /** <p>First trip, or a prior strike that aged out: record a strike, do not ban. */
        RECORD,
        /** <p>Nth distinct burst window inside the strike window: autoban. */
        BAN
    }

    /**
     * <p>A recorded SYN-burst strike, and how many distinct burst windows this dest
     * has tripped inside the current strike window. Forgiveness ages from the
     * strike TIME, not from the burst window that caused it: a burst window is
     * only milliseconds long, so keying forgiveness to the window start (the
     * pre-0.9.71+ value) forgave a strike almost immediately and the
     * multi-strike autoban never fired.
     * <p>{@link #strikeTime} is the time of the MOST RECENT strike, so the
     * window is rolling: a dest must produce every one of its strikes inside
     * {@link #STRIKE_WINDOW_MS} of the previous one to reach the ban count.
     * A dest that trips once and then stays quiet for the window is forgiven.
     *
     * @since 0.9.71+
     */
    static final class SynStrike {
        /** <p>Window start of the most recent burst (identity for same-window IGNORE). */
        final long windowStart;
        /** <p>Clock time of the most recent strike (forgiveness ages from here). */
        final long strikeTime;
        /** <p>Distinct burst windows recorded in this run, including this one. */
        final int count;

        /**
         * <p>A single strike, i.e. the first trip from this dest.
         *
         * @param windowStart window start of the burst that recorded the strike
         * @param strikeTime clock time at which the strike was recorded
         */
        SynStrike(long windowStart, long strikeTime) {
            this(windowStart, strikeTime, 1);
        }

        /**
         * <p>Records a strike with the running count of distinct burst windows seen for this dest.
         * @param windowStart window start of the burst that recorded the strike
         * @param strikeTime clock time at which the strike was recorded
         * @param count distinct burst windows recorded so far, at least 1
         */
        SynStrike(long windowStart, long strikeTime, int count) {
            this.windowStart = windowStart;
            this.strikeTime = strikeTime;
            this.count = count;
        }
    }

    /**
     * <p>Whether {@code last} has aged out of the forgiveness window (or was
     * stamped in the future by a clock adjustment, which is treated the same
     * way so a skewed clock can never ban).
     * <p>Single source of truth: the decision function uses it to choose BAN
     * vs RECORD, and the recorder uses it to decide whether a RECORD extends
     * the running strike count or restarts it at 1. Sharing it keeps those two
     * from drifting, which would otherwise let a dest accumulate strikes across
     * unrelated hours of traffic.
     *
     * @param last recorded strike to age-check, non-null
     * @param now wall-clock ms to measure the strike's age against
     * @param strikeWindowMs strike forgiveness window (pass {@link #STRIKE_WINDOW_MS})
     * @return true if the strike is old enough (or future-stamped) to be
     *         forgiven, false while it still counts toward a ban
     * @since 0.9.71+
     */
    private static boolean strikeForgiven(SynStrike last, long now, long strikeWindowMs) {
        long age = now - last.strikeTime;
        return age < 0 || age >= strikeWindowMs;
    }

    /**
     * <p>Pure decision for the multi-strike SYN-burst gate. Strikes mean DISTINCT
     * burst windows: repeat trips inside the window that recorded the most
     * recent strike are IGNOREd, so a single unlucky page-load burst can never
     * cost a 5-minute outage however far over threshold it goes. Only when a
     * dest has tripped {@code requiredStrikes} distinct windows inside
     * {@link #STRIKE_WINDOW_MS} of each other is this trip a BAN, i.e. the
     * demonstrable pattern of sustained abuse. After the window the count is
     * forgiven and a new one RECORDs instead.
     * <p>Forgiveness ages from the most recent strike time, so the window is
     * rolling and the clock starts when the strike was recorded, not when the
     * (millisecond-scale) burst window began.
     *
     * @param last recorded strike for this dest, or null if this dest has none
     * @param windowStart window start of the burst window that just tripped
     * @param now current clock time
     * @param strikeWindowMs strike forgiveness window (pass {@link #STRIKE_WINDOW_MS})
     * @param requiredStrikes distinct burst windows needed to ban; values below
     *                        2 are raised to 2 so a single window can never ban on its own
     * @return the action to take for this trip
     * @since 0.9.71+
     */
    static SynBurstAction synBurstStrikeAction(SynStrike last, long windowStart, long now,
                                                long strikeWindowMs, int requiredStrikes) {
        if (strikeWindowMs <= 0)
            return SynBurstAction.IGNORE;
        int needed = (requiredStrikes < 2) ? 2 : requiredStrikes;
        if (last == null)
            return SynBurstAction.RECORD;
        if (last.windowStart == windowStart)
            // same burst window: the recorded strike already covers this episode
            return SynBurstAction.IGNORE;
        if (strikeForgiven(last, now, strikeWindowMs))
            return SynBurstAction.RECORD;
        return (last.count + 1 >= needed) ? SynBurstAction.BAN : SynBurstAction.RECORD;
    }

    /**
     * <p>Atomically evaluate and apply a burst-gate trip against {@code h}'s
     * recorded strike. The read-modify-write runs under
     * {@link ConcurrentHashMap#compute} so concurrent trips from one dest can
     * neither both miss a just-recorded first strike (double-counting a single
     * burst as two strikes) nor lose it to a racing put (letting a sustained
     * flood escape the ban).
     *
     * @param strikes per-dest strike map
     * @param h remote dest hash, non-null
     * @param windowStart window start of the burst window that just tripped
     * @param now current clock time
     * @param strikeWindowMs strike forgiveness window (pass {@link #STRIKE_WINDOW_MS})
     * @param requiredStrikes distinct burst windows needed to autoban
     * @return the action taken
     * @since 0.9.71+
     */
    static SynBurstAction applySynBurstStrike(ConcurrentHashMap<Hash, SynStrike> strikes, Hash h,
                                              long windowStart, long now, long strikeWindowMs,
                                              int requiredStrikes) {
        final SynBurstAction[] taken = { SynBurstAction.IGNORE };
        strikes.compute(h, (k, prev) -> {
            SynBurstAction action = synBurstStrikeAction(prev, windowStart, now, strikeWindowMs, requiredStrikes);
            taken[0] = action;
            if (action != SynBurstAction.RECORD)
                return prev;
            // a forgiven strike restarts the count at 1; a live one extends it,
            // so the running total only ever spans one rolling window
            int count = (prev != null && !strikeForgiven(prev, now, strikeWindowMs))
                        ? prev.count + 1 : 1;
            return new SynStrike(windowStart, now, count);
        });
        return taken[0];
    }

    /**
     * <p>Record a SYN-burst strike for {@code h} and decide whether this trip
     * autobans (see {@link #synBurstStrikeAction}). First trip in a window (or
     * a trip after the strike window): store the strike, return false.
     * Repeat trips in an already-struck window: no-op, return false. Second
     * distinct window inside the strike window: leave the original strike in
     * place (the ban supersedes further strikes), return true.
     * <p>Autoban is re-checked live here (the callers already gate
     * {@link #checkSynBurst(Hash, long, boolean)} on a per-SYN snapshot): if
     * enforcement is switched off
     * between the trip and this record, no strike may be stored, or the map
     * would keep evidence recorded under a policy the operator has since
     * disabled. Callers' snapshot decides BAN for the trip in flight; this
     * check only gates the record.
     *
     * @param h remote dest hash, non-null
     * @param windowStart window start of the burst window that just tripped
     * @param now current clock time
     * @return true if this trip should autoban
     * @since 0.9.71+
     */
    private boolean noteSynBurstStrike(Hash h, long windowStart, long now) {
        if (!_autobanEnabled)
            return false;
        // mirror the clamp in synBurstStrikeAction so the log reports the count
        // actually in force
        int needed = Math.max(2, _tempBanStrikes);
        SynBurstAction action = applySynBurstStrike(_synBurstStrikes, h, windowStart, now,
                                                    STRIKE_WINDOW_MS, needed);
        if (action == SynBurstAction.BAN)
            return true;
        if (action == SynBurstAction.RECORD && _log.shouldWarn()) {
            _log.warn("SYN burst strike for [" + h.toShortBase32() + "] -> " +
                      needed + " burst windows within " + DataHelper.formatDuration(STRIKE_WINDOW_MS) +
                      " autobans");
        }
        return false;
    }

    /**
     * <p>Package-visible flood gate for the retransmit-SYN path in
     * {@link ConnectionHandler#receiveNewSyn(Packet)}. A retransmitted SYN carries the
     * stream IDs of a connection that already exists in the manager, so it never
     * reaches {@link #receiveConnection(Packet)} (and thus never passes the
     * {@link #checkSynBurst(Hash, long, boolean)} gate at the top of that method). An
     * attacker exploits that by planting a handful of half-open connections and
     * then blasting retransmitted SYNs against them. Without this gate every hit
     * makes {@code ConnectionHandler.resendSynAck} mint and enqueue a fresh
     * SYN-ACK, consuming CPU and egress, and the connection never establishes.
     * <p>This routes the retransmit through the <em>same</em> per-destination
     * sub-second burst window as fresh SYNs, so a dest that crosses the burst
     * threshold in {@link #PROP_TEMP_BAN_STRIKES} DISTINCT windows within the
     * strike window — the demonstrable pattern of sustained abuse — is autobanned
     * and dropped. A single burst only strikes, and with autoban disabled
     * ({@link #PROP_AUTOBAN} 0) nothing is recorded or dropped here. Once banned,
     * subsequent calls return {@code true} (drop) immediately.
     *
     * @param h remote dest hash, non-null
     * @param now current clock time
     * @return true if this SYN should be dropped (dest already temp-banned, or
     * this SYN is a second distinct burst strike and just banned it)
     * @since 0.9.71+
     */
    boolean checkInboundSynFlood(Hash h, long now) {
        if (h == null)
            return false;
        if (isTempBanned(h, now))
            return true;
        // One snapshot for gate + record of this SYN (see receiveConnection()).
        final boolean autoban = _autobanEnabled;
        long windowStart = checkSynBurst(h, now, autoban);
        if (windowStart >= 0 && noteSynBurstStrike(h, windowStart, now))
            return banPeer(h, "exceeded max " + _synBurst + " SYNs/" + _synRateMs +
                               "ms on inbound retransmit", now, true);
        return false;
    }

    /**
     * <p>Read-only view of a destination's SYN burst window: is it already over the
     * burst threshold, without recording this SYN into it?
     * <p>The admission path asks this so a flooding peer's SYNs stop taking slots
     * in the one accept queue every peer of this hosted destination shares. It
     * records nothing and strikes nothing - the strike and autoban accounting stays
     * with {@link #checkInboundSynFlood(Hash, long)}, so one SYN is never counted
     * twice toward a ban.
     * <p>The window only exists while the burst gate is enabled, which needs
     * {@code i2p.streaming.tempBanSynBurst} and {@code tempBanSynRate} positive and
     * autoban on, because that gate is what maintains it; with the gate off this
     * is always false.
     *
     * @param h remote dest hash, null for none
     * @param now current clock time
     * @return true if this destination is mid-burst right now
     * @since 0.9.72+
     */
    boolean synBurstActive(Hash h, long now) {
        if (h == null)
            return false;
        long[] cur = _recentSyns.get(h);
        if (cur == null)
            return false;
        // Same per-dest window lock checkSynBurst() bumps under, so the count read
        // here is one the gate actually recorded, not a torn half-update.
        synchronized (cur) {
            return synBurstActive((int) cur[1], now - cur[0], _synRateMs, _synBurst);
        }
    }

    /**
     * <p>Pure decision behind {@link #synBurstActive(Hash, long)}.
     *
     * @param recorded SYNs already counted in this destination's window
     * @param elapsedMs how long ago that window opened
     * @param windowMs the burst window length, 0 or less when the gate is off
     * @param burst the threshold, 0 or less when the gate is off
     * @return true if the window is live and at or over the threshold
     * @since 0.9.72+
     */
    static boolean synBurstActive(int recorded, long elapsedMs, long windowMs, int burst) {
        return windowMs > 0 && burst > 0 && elapsedMs < windowMs && recorded >= burst;
    }

    /**
     * <p>Returns the temp ban length from the config.
     *
     * @return the ban length in minutes
     */
    private long getTempBanMinutes() {
        return _context.getProperty(PROP_TEMP_BAN_MINUTES, (int) DEFAULT_TEMP_BAN_MINUTES);
    }

    /**
     * <p>The concurrent-stream cap to enforce right now. Normally this is the value
     * captured into {@link #_defaultOptions} at init (the user-configured
     * {@code i2p.streaming.maxConcurrentStreams}); if the router's Tuner has armed an
     * override via {@link I2PSocketManagerFull#setMaxStreamsOverride}, the effective
     * cap is the <em>lower</em> of the two so a user ceiling is never exceeded a
     * Tuner. A volatile read; no config lookup per call.
     * @return the cap; &le; 0 means no cap is enforced
     * @since 0.9.71+
     */
    private int getEffectiveMaxStreams() {
        int override = ConnectionOptions.getMaxConcurrentStreamsOverride();
        int user = _defaultOptions.getMaxConns();
        if (override > 0)
            return Math.min(user, override);
        return user;
    }

    /**
     * <p>The per-destination stream cap to enforce right now. The manager-wide cap
     * from {@link #getEffectiveMaxStreams} already limits one destination, but it
     * limits <em>all</em> of them together, so a single host can spend the whole
     * budget — a router with the default unlimited manager cap has held thousands
     * of half-open streams from one destination while every other host was
     * unthrottled. This is the second, independent gate on the same per-dest
     * ledger: the lower of the two caps binds, and either one being unlimited
     * (&le; 0) leaves it out of the min.
     *
     * @return the per-destination cap; &le; 0 means no per-dest cap is enforced
     * @since 0.9.72+
     */
    private int getEffectiveMaxStreamsPerDest() {
        return computePerDestCap(getConfiguredMaxStreamsPerDest(), getEffectiveMaxStreams());
    }

    /**
     * <p>The configured per-destination stream cap, read from {@code router.config}
     * on each admission check rather than captured into the connection options at
     * startup. The router rereads its config file every minute, so an edit there
     * binds on the next admission without a restart; the read is one map lookup on
     * the admission path, not the per-packet path.
     *
     * @return the configured cap, &lt;= 0 for no per-destination limit
     * @since 0.9.72+
     */
    private int getConfiguredMaxStreamsPerDest() {
        return _context.getProperty(ConnectionOptions.PROP_MAX_STREAMS_PER_DEST, 0);
    }

    /**
     * <p>Pure decision: the per-destination ceiling to enforce given the two caps.
     * Either cap being unlimited (&le; 0) is simply left out of the min, so an
     * unlimited manager cap no longer lets one destination spend the whole
     * admission budget when a per-destination cap is configured.
     *
     * @param perDestCap configured per-destination cap, &le; 0 for unlimited
     * @param managerCap effective manager-wide cap, &le; 0 for unlimited
     * @return the binding cap, &le; 0 only when both are unlimited
     * @since 0.9.72+
     */
    static int computePerDestCap(int perDestCap, int managerCap) {
        if (perDestCap <= 0)
            return managerCap;
        if (managerCap <= 0)
            return perDestCap;
        return Math.min(perDestCap, managerCap);
    }

    /**
     * <p>How many streams this destination currently holds in the admission ledger,
     * including slots reserved by SYNs that have not become connections yet. The
     * refusal copy uses it so the reader sees the count that actually hit the cap
     * rather than having to infer it.
     *
     * @param h remote dest hash, null-safe
     * @return the live count, 0 for an untracked dest
     * @since 0.9.72+
     */
    private int streamsForDest(Hash h) {
        if (h == null)
            return 0;
        AtomicInteger held = _streamsByDest.get(h);
        return held != null ? held.get() : 0;
    }

    /**
     * <p>The cap to <em>report</em> in refusal log messages: the Tuner's current
     * override when it has armed one, otherwise the user-configured ceiling.
     * <p>This deliberately differs from {@link #getEffectiveMaxStreams}, which
     * min's the override against the user ceiling and is the real enforcement
     * limit at the per-destination stream budget gate
     * ({@link #reserveStreamSlot(ConcurrentHashMap, Hash, int)}).
     * When the Tuner relaxes a healthy
     * host back up toward its own max (e.g. 512) that is higher than a user's
     * configured ceiling (e.g. 256), the enforcement limit stays 256 while the
     * operator reading the log wants to see the Tuner's current target (512).
     *
     * @return the tuner override when armed, else the configured cap
     * @since 0.9.71+
     */
    private int getLogMaxStreams() {
        int override = ConnectionOptions.getMaxConcurrentStreamsOverride();
        if (override > 0)
            return override;
        return _defaultOptions.getMaxConns();
    }

    /**
     * <p>The clause a stream-cap refusal reports: which of the two caps bound, and
     * for the per-destination one, how many streams the dest actually holds. A
     * refusal that only ever names the manager-wide cap reads as a lie when the
     * manager cap is unlimited and the per-dest gate is what said no.
     *
     * @param perDestCap the per-destination cap in force, &le; 0 if unlimited
     * @param managerCap the manager-wide cap in force for logging, &le; 0 if unlimited
     * @param held live streams this destination holds
     * @return the refusal clause, ending the log line
     * @since 0.9.72+
     */
    static String streamCapRefusal(int perDestCap, int managerCap, int held) {
        if (perDestCap > 0 && (managerCap <= 0 || perDestCap < managerCap))
            return "Maximum " + perDestCap + " concurrent streams for this destination" +
                   " exceeded (Held: " + held + ')';
        return "Maximum " + managerCap + " concurrent streams exceeded";
    }

    /**
     * <p>The refusal clause for an inbound SYN, naming the dest's live count from
     * the ledger. See {@link #streamCapRefusal(int, int, int)}.
     *
     * @param h remote dest hash, null-safe
     * @return the refusal clause, ending the log line
     * @since 0.9.72+
     */
    private String streamCapRefusal(Hash h) {
        return streamCapRefusal(getConfiguredMaxStreamsPerDest(), getLogMaxStreams(),
                                streamsForDest(h));
    }

    /**
     * <p>Maximum ping timeout. Tunable via {@code i2p.streaming.maxPingTimeout} (default: 300000).
     * @return the max ping timeout
     */
    private long getMaxPingTimeout() {
        return _context.getProperty("i2p.streaming.maxPingTimeout", 5*60*1000);
    }

    /** <p>Largest pong payload accepted, in bytes. */
    private static final int MAX_PONG_PAYLOAD = 32;

    /**
     * <p>Once over throttle limits, respond this many times before just dropping.
     * Tunable via {@code i2p.streaming.dropOverLimit} (default: 3).
     * @return the drop over limit
     */
    private int getDropOverLimit() {
        return _context.getProperty("i2p.streaming.dropOverLimit", 3);
    }

    /**
     * <p>Config key enabling the PONG response delay.
     *
     * @since 0.9.54+
     */
    private static final String PROP_ENABLE_PONG_DELAY = "i2p.streaming.enablePongDelay";
    /** <p>Pong delay is off by default. */
    private static final boolean DEFAULT_ENABLE_PONG_DELAY = false;
    /** <p>Longest artificial pong delay, in ms. */
    private static final int MAX_PONG_DELAY = 50;
    /** <p>Property: maximum pong delay in ms. */
    static final String PROP_MAX_PONG_DELAY = "i2p.streaming.maxPongDelay";

    /**
     * <p>The http 429 response sent when over the limit.
     * See also: <a href="https://datatracker.ietf.org/doc/html/rfc6585">RFC 6585 (additional HTTP status codes)</a>
     * See also: <a href="https://stackoverflow.com/questions/16022624/examples-of-http-api-rate-limiting-http-response-headers">rate limit responses</a>
     */
    private static final String LIMIT_HTTP_RESPONSE =
         "HTTP/1.1 429 Too Many Requests\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Content-Security-Policy: default-src 'none'\r\n" +
         "X-Content-Type-Options: nosniff\r\n" +
         "Retry-After: 600\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!DOCTYPE html>\n" +
         "<html lang=en>\n" +
         "<head>\n" +
         "<meta charset=utf-8>\n" +
         "<meta name=viewport content=\"width=device-width, initial-scale=1\">\n" +
         "<title>429 Too Many Requests</title>\n" +
         "</head>\n" +
         "<body>\n" +
         "<center><h1>429 Too Many Requests</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";
    /**
     * <p>Manage all conns for this session.
     *
     * @param context the I2P app context
     * @param session the primary session, packets may come in on subsessions also
     * @param defaultOptions the default connection options
     * @param connectionFilter the incoming connection filter
     */
    public ConnectionManager(I2PAppContext context,
                             I2PSession session,
                             ConnectionOptions defaultOptions,
                             IncomingConnectionFilter connectionFilter) {
        _context = context;
        _session = session;
        _defaultOptions = defaultOptions;
        _connectionFilter = connectionFilter;
        _log = _context.logManager().getLog(ConnectionManager.class);
        // Ours, so a handshake from one of our own tunnels is recognised as
        // loopback where only the receiving manager is looking - see _localDests.
        _myDestHash = session.getMyDestination().calculateHash();
        _localDests.add(_myDestHash);
        _connectionByInboundId = new ConcurrentHashMap<>(32);
        _connectionByOutboundId = new ConcurrentHashMap<>(32);
        _pendingPings = new ConcurrentHashMap<>(4);
        _messageHandler = new MessageHandler(_context, this);
        _packetHandler = new PacketHandler(_context, this);
        _schedulerChooser = new SchedulerChooser(_context);
        _conPacketHandler = new ConnectionPacketHandler(_context);
        _timer = new RetransmissionTimer(_context, "Strm" +
                                         session.getMyDestination().calculateHash().toBase64().substring(0, 4));
        _connectionHandler = new ConnectionHandler(_context, this, _timer.getSharedTimer());
        _tcbShare = new TCBShare(_context, _timer.getSharedTimer());
        // Listen on the streaming protocol only. The pre-mux PROTO_ANY
        // wildcard is no longer accepted, so packets on any other protocol are
        // never dispatched to the streaming mux listener.
        int protocol = I2PSession.PROTO_STREAMING;
        _session.addMuxedSessionListener(_messageHandler, protocol, defaultOptions.getLocalPort());
        _outboundQueue = new PacketQueue(_context, _timer.getSharedTimer());
        _recentlyClosed = new LHMCache<>(512);
        // Socket timeout for accept()
        _soTimeout = -1;

        registerStats(_context.statManager());
        // Always schedule the sweeper: it bounds the per-dest burst/strike/ban
        // maps and refreshes the cached autoban config, even when autoban
        // enforcement (i2p.streaming.autoban=0) is off.
        _autobanEnabled = _context.getProperty(PROP_AUTOBAN, DEFAULT_AUTOBAN) != 0;
        _banExpiry = new BanExpiry();
    }

    /**
     * <p>Register the streaming stats this class and the classes it owns report.
     * <p>Out of the constructor so {@link StreamStats} can register the whole
     * family from the router, before any client app starts. A consumer that
     * enumerates the stat manager once - the Prometheus exporter does, at its own
     * startup - sees only what exists by then, and the first connection manager of
     * a router run is built long after that, so every stream.* stat was missing
     * from the export while the one streaming stat the router registers itself was
     * there.
     * <p>Idempotent: StatManager keeps the first definition of a name, so the
     * constructor calling this again after the router has is a no-op.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerStats(StatManager sm) {
        // Stats for this class and for the classes it owns.
        registerLifetimeStats(sm);
        registerRtxRatioStats(sm);
        registerNoLeaseSetStats(sm);
        // Loss-recovery decisions. The fast-retransmit branch is a debug line on
        // a logger the standard config does not enable, so the decision is
        // counted here too: the pair separates "we acted on a NACK storm" from
        // "we did not trust it yet", which is what S-03 changed.
        sm.createRateStat("stream.fastRetransmit",
                "Packets fast-retransmitted on a NACK storm before the retransmit timer fired (count)",
                "Stream", RATES);
        sm.createRateStat("stream.fastRetransmitDeclined",
                "NACK storms not trusted as loss evidence, the packet had not been in flight one way round (count)",
                "Stream", RATES);
        sm.createRequiredRateStat("stream.con.lifetimeRTT", "Final RTT when a stream closes (ms)", "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        sm.createRequiredRateStat("stream.con.lifetimeSendWindowSize",
                "Final send window size when a stream closes (messages)", "Stream",
                new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        // The byte view of the same stream, for the same reason the window is
        // published at all: every window figure in streaming counts messages while
        // the network carries bytes, and the two only agree at one message size.
        // EVENT_RATES, not the array above, because the Tuner reads the five-minute
        // average - a stat without that period reads NaN to it and the decision
        // silently falls back.
        sm.createRequiredRateStat("stream.con.lifetimePeakWindowMsgs",
                "Largest send window the stream held (messages)", "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.lifetimeMaxMessageSize",
                "Message size the two ends negotiated when the stream closed (bytes)",
                "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.lifetimeBytesInFlight",
                "Largest window held times the negotiated message size (bytes)",
                "Stream", EVENT_RATES);
        sm.createRateStat("stream.receiveActive", "Active streams when a new one is received, the period being not yet dropped (count)", "Stream", RATES);
        // Counts teardowns, not connections: a stream that never completes
        // disconnectComplete() publishes none of its lifetime stats at all, so
        // comparing this with stream.connectionCreated tells a broken teardown
        // (hard kill / never completed) apart from a broken publisher. Note
        // that a completed teardown of a connection killed before its first
        // RTT sample still publishes no RTT or window size — see
        // publishLifetimeStats().
        sm.createRateStat("stream.connectionClosed", "Number of streams whose disconnect completed (count)", "Stream", RATES);
        // Stats for Connection
        sm.createRequiredRateStat("stream.con.windowSizeAtCongestion",
                "Size of our send window when we send a dup (messages)", "Stream",
                new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        sm.createRateStat("stream.connectionReceived", "Number of stream connections received (count)", "Stream", RATES);
        // Published by ConnectionHandler when the per-destination inbound SYN rate
        // guard sheds a handshake. Read beside stream.connectionReceived to tell a
        // flood being shed from a flood being answered.
        sm.createRateStat("stream.inboundSynShed", "Inbound SYNs reset by the per-destination rate cap (count)", "Stream", RATES);
        // Published by ConnectionHandler on each SYN sample-window rollover; read by the
        // Tuner (stream.con.synExpireRate) to tell latency-bound accept stalls (high
        // expire rate) from genuinely parallelizable load.
        sm.createRateStat("stream.con.synExpireRate", "Queued SYNs that expired un-accepted during the sample window (percent)", "Stream", RATES);
        sm.createRequiredRateStat("stream.connectionCreated",
                "Number of outbound stream connections created (count)", "Stream",
                new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        sm.createRequiredRateStat("stream.connectFailed", "Failed outbound connect handshake (ms)", "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        sm.createRequiredRateStat("stream.connectBackoffRefused", "Outbound connects refused by the destination's connect cooldown, no SYN sent (count)", "Stream", RATES);
        // A SYN-phase rotation asks the pool for a fresh outbound tunnel. Room is
        // how much of the handshake's own SYN budget was left when it was spent -
        // enough for a spare tunnel, or not nearly enough for a build; opened is the
        // gap between spending it and the synchronize packet being acknowledged, so
        // the two together say whether the rotation is what opened the handshake.
        // 1,342 rotations ran through one log set with neither number recorded
        // anywhere. Both count either direction: on a connection the peer opened, the
        // packet the fresh tunnel is there to carry is our SYN-ACK, and those are the
        // majority. An earlier gate on the outbound side alone left opened reporting
        // no events at all while the rotation ran 115 times a minute.
        sm.createRequiredRateStat("stream.synRotationRoomMs",
                "SYN-phase budget left when the outbound tunnel was rotated (ms)", "Stream", RATES);
        sm.createRequiredRateStat("stream.synRotationOpened",
                "Time from an outbound tunnel rotation to the handshake it opened (ms)", "Stream", RATES);
        // A connect that gives up on an unanswered SYN says nothing about how many
        // SYNs it burned doing so - 18,727 give-ups in one 80-minute log set, none
        // of them counted anywhere. The value is the hard SYN sends only, excluding
        // soft-failure resends and tail-loss probes - see Connection.synHardSends().
        // A connection the peer opened counts its unanswered SYN-ACKs here too: the
        // same budget decides both, and the two are told apart in the log entry, not
        // in the stat.
        sm.createRequiredRateStat("stream.synUnackedSends",
                "SYN or SYN-ACK sends that went unanswered when the handshake gave up (count)",
                "Stream", RATES);
        sm.createRequiredRateStat("stream.connectCooldownMs",
                "Time parked in a destination's connect cooldown (ms)", "Stream", RATES);
        sm.createRequiredRateStat("stream.connectSlotWaitMs",
                "Time waiting for a free stream slot before connecting (ms)", "Stream", RATES);
        sm.createRequiredRateStat("stream.connectTime", "Successful outbound connect handshake (ms)", "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
          sm.createRequiredRateStat("stream.chokeSizeBegin", "Number of outstanding messages when we started to choke (messages)", "Stream", RATES);
          sm.createRequiredRateStat("stream.chokeSizeEnd", "Number of outstanding messages when we stopped being choked (messages)", "Stream", RATES);
          // Adaptive throughput floor, reported by Connection.noteProgress() on the
          // rising edge of a verdict. STALLED = no bytes acknowledged for the
          // grace period; THROTTLED = bytes arriving but far below this
          // connection's own established baseline (see Connection.stallVerdict).
          sm.createRequiredRateStat("stream.con.stallDetected", "Streams that stopped delivering bytes entirely (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.con.throttleDetected", "Streams delivering far below their own established rate (count)", "Stream", RATES);
          // The denominator for stream.con.stallRotation below: rotations are capped
          // per episode, so their total cannot be read as streams affected until the
          // episodes are counted. One event per episode, at the same edge as the
          // warning - see Connection.STAT_NO_ACK_PROGRESS.
          sm.createRequiredRateStat(Connection.STAT_NO_ACK_PROGRESS, "Runs of retransmit firings that made no forward ACK progress (count)", "Stream", RATES);
          // The SYN-phase writer of the same rotation signal: a connect that gives
          // up on an unacknowledged SYN marks its destination, so the router
          // prefers another outbound tunnel for the next attempt instead of
          // handing it the path that just timed out.
          sm.createRequiredRateStat("stream.con.synEgressMarked", "Connects that reported their outbound path to the router as unusable (count)", "Stream", RATES);
          // The other half of the same measurement: how many SYNs we refuse at the
          // door because this peer never acknowledged our last SYN-ACK. Without it
          // the refusals are invisible and the cooldown looks like a dropped peer.
          sm.createRequiredRateStat("stream.synAckCooldownRefused", "Handshakes refused because this peer never acknowledged our last SYN-ACK (count)", "Stream", RATES);
          // How often that refusal loop was ended outright, one event per peer held
          // out. Read beside the refusals above, it is the share of a peer's
          // refusals that crossed the limit and became a ban.
          sm.createRequiredRateStat("stream.synAckAbuseBanned", "Peers banned for repeated handshakes refused at the door (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.synAckCooldownProofOfLife", "SYNs allowed through the handshake cooldown because the peer is acknowledging on a live stream (count)", "Stream", RATES);
          // A SYN that named no sender cannot be keyed, gated or answered - it is
          // dropped before any SYN-ACK is sent - and until now the only trace was
          // a DEBUG line, so "is anyone still sending us the old handshake form?"
          // had no number to answer it.
          sm.createRateStat("stream.con.synNoFromDropped", "Inbound SYNs dropped for naming no sender (count)", "Stream", RATES);
          // The accept queue with no numbers on it: until now the only trace of a
          // backlog was the reset row it forced, which says nothing about how deep
          // the queue was, how long a SYN sat in it, or how many workers were
          // draining it. Those three are what separate "queue too small" from
          // "not enough workers" from "one destination flooding", and the Tuner's
          // accept knobs cannot be judged without them.
          sm.createRateStat("stream.con.synQueueDepth", "SYNs waiting in the accept queue, sampled each sweep (count)", "Stream", RATES);
          sm.createRateStat("stream.con.synResidenceMs", "Time an accepted SYN waited in the accept queue (ms)", "Stream", RATES);
          sm.createRateStat("stream.con.acceptWorkers", "Accept worker threads draining the queue, sampled each sweep (count)", "Stream", RATES);
          // The two door guards, counted apart from the queue cap that answers with
          // a reset: a duplicate SYN for a handshake already answered, and a SYN
          // from a destination already mid-burst. Both drop without a reply, so
          // without a counter they are invisible - and they are the two cases the
          // queue was being filled by.
          sm.createRequiredRateStat("stream.synDupDropped", "Inbound SYNs dropped at the door as duplicates (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.synBurstShed", "Inbound SYNs dropped at the door mid-burst (count)", "Stream", RATES);
          // The answer to a stall, not another way to see it: an established stream
          // with no forward ACK progress for RETRANSMIT_STALL_MS puts its next send -
          // resends go through PacketQueue.enqueue() too - on a different outbound
          // tunnel. Counted once per stall episode, so against stallDetected it says
          // how often a stalled stream changed path instead of only reporting that it
          // was stuck.
          sm.createRequiredRateStat("stream.con.stallRotation", "Established streams that changed outbound tunnel on a retransmit stall (count)", "Stream", RATES);
          // What one stall episode cost, and how it ended. The counter above is one
          // event per rotation, so it can only be read as a rate - 6,389 rotations a
          // minute said nothing about whether any of them worked, and the allowance
          // is 6 per episode, so the rate could not even say how many episodes were
          // out of options. These two are per episode: the first is the rotations an
          // episode used before forward ACK progress came back, the second counts the
          // episodes that spent the whole allowance and stayed stuck.
          sm.createRequiredRateStat(Connection.STAT_STALL_ROTATION_OUTCOME, "Rotations one stall episode used before ACK progress resumed (count)", "Stream", RATES);
          sm.createRequiredRateStat(Connection.STAT_STALL_ROTATION_UNRESOLVED, "Rotations one stall episode used before the stream closed instead (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.con.stallRotationExhausted", "Stall episodes that used their whole rotation allowance without progress (count)", "Stream", RATES);
          // What the hold branch of the liveness backstop asks for, and whether it
          // worked. A stream held because the peer kept answering used to sit there
          // retransmitting with the pool never told - one measured stream held for
          // 5m and resent one packet 50 times - so nothing could distinguish a hold
          // that was waiting for a path change from one that had simply stopped
          // trying. The mark is counted once per stall episode; the second counter
          // is the hold ending because the replacement path spent its budget too.
          // Every hold decision, row or no row: the hold row now rides a per-path
          // reporting ladder, because 36,911 rows in 11h28m named 36,911 streams and
          // only about 90 destinations, so the rows no longer count the holds and this
          // is what keeps them countable.
          sm.createRequiredRateStat(Connection.STAT_STALL_HELD, "Passes that left a stalled stream running because the peer kept answering (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.con.stallHoldMark", "Held streams that marked their destination for outbound tunnel rotation (count)", "Stream", RATES);
          // Stall signals the registry refused because a mark for that destination is
          // already inside its write window. A browser fetch is a dozen streams to one
          // destination, and every one of them used to re-mark it, which held every
          // pair to that destination rotating off its tunnel; this counts the signals
          // the window dropped, so the damping can be measured against the marks that
          // still got through.
          sm.createRequiredRateStat("stream.con.stallHoldMarkSuppressed", "Stall marks a recent mark for the same destination made unnecessary (count)", "Stream", RATES);
          sm.createRequiredRateStat("stream.con.stallHoldSpent", "Streams closed after a held stall spent its replacement path (count)", "Stream", RATES);
          // The head-of-line clock is anchored to the packet and does not restart
          // when the path changes, so it used to close streams the count bound was
          // holding: 13 in 19 minutes at a mean 57 sends of a 120 cap, with the peer
          // heard 8s earlier. This counts the deadline being answered with a path
          // change instead; the close it prevents is still counted by
          // stream.con.stallHoldSpent when the replacement path also fails.
          sm.createRequiredRateStat("stream.con.holEscalated", "Streams kept past the head-of-line deadline by changing path (count)", "Stream", RATES);
          // A clean close of an established stream that still had packets unacked is
          // the application giving up on a transfer the router was carrying, and the
          // only close that ends a download early without a row above streaming
          // saying so. Ordinary clean closes - both CLOSEs acked, nothing outstanding
          // - stay at debug; this counts only the truncated ones.
          sm.createRequiredRateStat(Connection.STAT_CLEAN_CLOSE_BACKLOG, "Established streams closed cleanly with data still unacknowledged (packets)", "Stream", RATES);
          sm.createRequiredRateStat(Connection.STAT_HARD_CLOSE_BACKLOG, "Established streams cut short by a hard disconnect with data still unacknowledged (packets)", "Stream", RATES);
          // The total above is not actionable on its own: measured live on 2026-12-23,
          // 785 backlog events in 13 minutes were all one benign class, a packet arriving
          // for a stream this side had already closed. This counts only the closes whose
          // reason names the path - the subset that decides whether the next step is a
          // longer budget or a different path.
          sm.createRequiredRateStat(Connection.STAT_HARD_CLOSE_BACKLOG_PATH, "Hard disconnects that cut a transfer short after the path failed (packets)", "Stream", RATES);
          // A congestion window that stays at the loss-cut floor for minutes. Neither
          // verdict above can see it: bytes keep being acknowledged, just slowly, and
          // a stream that small is never below the goodput floor. This is the case
          // path rotation was written for, so it is measured before anything acts
          // on it. The value is how long the window had been pinned, in ms.
          sm.createRequiredRateStat("stream.con.windowPinned", "A stream's window held at the congestion floor (ms)", "Stream", RATES);
        // Stats for PacketQueue
        sm.createRequiredRateStat("stream.con.sendMessageSize", "Size of a message sent on a connection (bytes)", "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.sendDuplicateSize", "Size of a message resent on a connection (bytes)", "Stream", EVENT_RATES);
        // The pair above is the Tuner's streaming loss input, and on a router
        // closing 1,484 connections a minute at 2.4 messages each it is mostly
        // handshakes: 0.222 against a 0.20 threshold, while the streams actually
        // transferring data retransmitted 4.8 % of their sends. These two are the
        // same samples, gated on a stream that has sent a full initial window, and
        // the third is the half that gate excludes - so the split can be checked
        // against the old pair rather than trusted.
        sm.createRequiredRateStat("stream.con.dataSendMessageSize", "Bytes of a message sent by a stream past its first window (bytes)", "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.dataSendDuplicateSize", "Bytes of a message resent by a stream past its first window (bytes)", "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.smallDuplicateSize", "Bytes of a message resent by a stream under 32 messages (bytes)", "Stream", EVENT_RATES);
        // A send parks while the I2CP write queue is full. The output stream
        // holds its data lock across the send, so the park blocks every writer
        // on that stream, and nothing measured either the park or the hold.
        sm.createRequiredRateStat("stream.con.sendMessageTime", "Time to hand a message to the session (ms)", "Stream", EVENT_RATES);
        sm.createRequiredRateStat("stream.con.sendUnderLock", "Time a send takes while the stream data lock is held (ms)", "Stream", EVENT_RATES);
        // A message that never reached the session at all. Until now the only
        // record of one was a WARN, and a burst of them against a closed session
        // is exactly what the log throttle suppresses.
        sm.createRequiredRateStat("stream.con.sendDropped", "Messages dropped while being sent (messages)", "Stream", EVENT_RATES);
        // The same drops in payload bytes, so the bandwidth page can price what a
        // dying stream threw away instead of only counting it.
        sm.createRequiredRateStat("stream.con.sendDroppedBytes", "Payload bytes dropped while being sent (bytes)", "Stream", EVENT_RATES);
    }

    /**
     * <p>Look up a connection by its inbound stream ID.
     *
     * @param id the inbound stream ID
     * @return the connection, or null if not found
     */
    Connection getConnectionByInboundId(long id) {
        return _connectionByInboundId.get(Long.valueOf(id));
    }

    /**
     * <p>Look up a connection by its outbound stream ID.
     * Not guaranteed to be unique, but in case we receive more than one packet
     * on an inbound connection that we haven't ack'ed yet...
     *
     * @param id the outbound stream ID
     * @return the connection, or null if not found
     */
    Connection getConnectionByOutboundId(long id) {
        return _connectionByOutboundId.get(id);
    }

    /**
     * <p>How many connections are open through this manager right now, inbound and
     * outbound alike. Every connection has a receive stream ID, so the inbound
     * map holds all of them.
     *
     * @return the live connection count, 0 or more
     * @since 0.9.72+
     */
    int getConnectionCount() {
        return _connectionByInboundId.size();
    }

    /**
     * <p>Was this conn recently closed?
     * @param inboundID the inbound stream ID to look up in the recently-closed LRU
     * @return true if the connection was closed recently and is still being tracked
     * @since 0.9.12
     */
    public boolean wasRecentlyClosed(long inboundID) {
        synchronized(_recentlyClosed) {
            // use get() instead of containsKey() to update LRU access order,
            // as we may get additional packets with the same ID
            return _recentlyClosed.get(Long.valueOf(inboundID)) != null;
        }
    }

    /**
     * <p>Socket accept() timeout.
     * @param x accept timeout in milliseconds, passed through to the listener's accept()
     */
    public void setSoTimeout(long x) {
        _soTimeout = x;
    }

    /**
     * <p>Socket accept() timeout.
     * @return accept timeout in ms.
     */
    public long getSoTimeout() {
        return _soTimeout;
    }

    /**
     * <p>Enable or disable acceptance of incoming connections.
     * When first enabled, initializes throttlers if needed.
     *
     * @param allow true to accept incoming connections
     */
    public void setAllowIncomingConnections(boolean allow) {
        _connectionHandler.setActive(allow);
        if (allow) {
            synchronized(this) {
                if (!_throttlersInitialized) {
                    updateOptions();
                    _throttlersInitialized = true;
                }
            }
        }
    }

    /**
     * <p>Update the throttler options.
     *
     * @since 0.9.3
     */
    public synchronized void updateOptions() {
            if ((_defaultOptions.getMaxConnsPerMinute() > 0 || _defaultOptions.getMaxTotalConnsPerMinute() > 0) &&
                _minuteThrottler == null) {
               _context.statManager().createRateStat("stream.con.throttledMinute", "Dropped for conn limit", "Stream", RATES);
               _minuteThrottler = new ConnThrottler(_defaultOptions.getMaxConnsPerMinute(), _defaultOptions.getMaxTotalConnsPerMinute(),
                                                     (long) 60*1000, _timer.getSharedTimer());
            } else if (_minuteThrottler != null) {
               _minuteThrottler.updateLimits(_defaultOptions.getMaxConnsPerMinute(), _defaultOptions.getMaxTotalConnsPerMinute());
            }
            if ((_defaultOptions.getMaxConnsPerHour() > 0 || _defaultOptions.getMaxTotalConnsPerHour() > 0) &&
                _hourThrottler == null) {
               _context.statManager().createRateStat("stream.con.throttledHour", "Dropped for conn limit", "Stream", RATES);
               _hourThrottler = new ConnThrottler(_defaultOptions.getMaxConnsPerHour(), _defaultOptions.getMaxTotalConnsPerHour(),
                                                   60*(long) 60*1000, _timer.getSharedTimer());
            } else if (_hourThrottler != null) {
               _hourThrottler.updateLimits(_defaultOptions.getMaxConnsPerHour(), _defaultOptions.getMaxTotalConnsPerHour());
            }
            if ((_defaultOptions.getMaxConnsPerDay() > 0 || _defaultOptions.getMaxTotalConnsPerDay() > 0) &&
                _dayThrottler == null) {
               _context.statManager().createRateStat("stream.con.throttledDay", "Dropped for conn limit", "Stream", RATES);
               _dayThrottler = new ConnThrottler(_defaultOptions.getMaxConnsPerDay(), _defaultOptions.getMaxTotalConnsPerDay(),
                                                  24*60*(long) 60*1000, _timer.getSharedTimer());
            } else if (_dayThrottler != null) {
               _dayThrottler.updateLimits(_defaultOptions.getMaxConnsPerDay(), _defaultOptions.getMaxTotalConnsPerDay());
            }
    }

    /**
     * <p>Whether incoming connections are accepted.
     * @return if we should accept connections
     */
    public boolean getAllowIncomingConnections() {
        return _connectionHandler.getActive();
    }

    /**
     * <p>Create a new connection based on the SYN packet we received.
     * <p>
     * Ownership of the packet's pooled payload is decided here:
     * {@link #acceptSyn(Packet)} never touches it, so every exit from that stage
     * - all of the rejections, and any throw - returns the buffer. The
     * {@code receivePacket()} call below takes ownership, and nothing after it
     * may release the payload, its own verification-failure path included.
     *
     * @param synPacket SYN packet to process
     * @return created Connection with the packet's data already delivered to it,
     *         or null if the syn's streamId was already taken,
     *         or if the connection was rejected
     */
    public Connection receiveConnection(Packet synPacket) {
        Connection con;
        try {
            con = acceptSyn(synPacket);
        } catch (RuntimeException | Error e) {
            // Never reached the handoff, so the payload is still ours to return.
            synPacket.releasePayload();
            throw e;
        }
        if (con == null) {
            synPacket.releasePayload();
            return null;
        }
        // finally, we know enough that we can log the packet with the conn filled in
        if (I2PSocketManagerFull.pcapWriter != null &&
            _context.getBooleanProperty(I2PSocketManagerFull.PROP_PCAP))
            synPacket.logTCPDump(con);
        try {
            // This validates the packet, and sets the con's SendStreamID and RemotePeer.
            // Ownership of the payload transfers at this call: receivePacket()
            // releases it, except when it passes it to the MessageInputStream.
            con.getPacketHandler().receivePacket(synPacket, con);
        } catch (I2PException ie) {
            _connectionByInboundId.remove(Long.valueOf(con.getReceiveStreamId()));
            // Token lookup, not the peer: the peer may never have been learned
            // on this failure path, and it can be expensive to recompute.
            // Claimed so a timer armed by the half-run receivePacket cannot
            // release this slot a second time on its async teardown.
            releaseConnectionReservation(con);
            return null;
        }

        _context.statManager().addRateData("stream.connectionReceived", 1);
        // One row per destination per window. This router accepted 1,479 inbound
        // streams a minute and could not say who sent them: the stat above is one
        // global counter, and the only per-destination rows are for the streams it
        // refused. The throttle key is the peer, so the row names the destination
        // that kept opening streams, and the throttle's own tally says how many
        // repeats the row stands in for.
        if (_log.shouldInfo()) {
            Destination from = con.getRemotePeer();
            if (from != null) {
                String peer = from.calculateHash().toShortBase32();
                _log.infoThrottled(acceptThrottleKey(peer), acceptLine(peer, con.getLocalPort()));
            }
        }
        return con;
    }

    /**
     * <p>Pure formatting: the row for an inbound stream that was accepted.
     * <p>The peer is bracketed as an 8-character base32 hash, the form the console
     * linkifier parses for a destination. Our own side is named by the port the
     * stream opened on, not by our hash - a log line carrying this router's own
     * hash is an anonymity leak, and the port is the actionable half anyway: it
     * says which service the peer is opening streams at.
     * <p>Half the rows on a live router carried no port at all, 1,643 of 3,216
     * reading {@code Port: 0}, because a stream the peer opens on a connection this
     * side initiated has no local listening port to report. A zero is not a port, so
     * the row says which case it is instead of printing a value that names nothing.
     *
     * @param peer the peer's 8-character base32 hash, without brackets
     * @param port the local port the stream was accepted on, 0 or less when the
     *             stream has no local listener
     * @return the message, never null
     * @since 0.9.72+
     */
    static String acceptLine(String peer, int port) {
        return "Accepted an inbound stream from [" + peer + "] -> " +
               (port > 0 ? "Port: " + port : "Reply stream on a connection we opened");
    }

    /**
     * <p>Pure formatting: the throttle key for the accept row, one per destination,
     * so a peer that opens 40 streams a minute writes one row and the tally shows
     * the rate.
     *
     * @param peer the peer's 8-character base32 hash
     * @return the throttle key, never null
     * @since 0.9.72+
     */
    static String acceptThrottleKey(String peer) {
        return "streaming-accept-" + peer;
    }

    /**
     * <p>Everything about a new inbound connection up to the point where its
     * payload is handed over: the SYN burst gates, the admission reservation,
     * the options and MTU negotiation, and the connection's construction.
     * Leaves the packet's payload alone - the caller owns it and returns it on
     * every exit from here.
     *
     * @param synPacket the SYN packet to process
     * @return the connection with its receive slot bound, or null if the SYN was
     *         dropped or refused
     * @since 0.9.72+ split out of {@link #receiveConnection(Packet)} to give the
     *        payload handoff a single visible boundary
     */
    private Connection acceptSyn(Packet synPacket) {
        Destination from = synPacket.getOptionalFrom();
        if (from == null) {
            // Debug: a SYN with no FROM is junk a peer can send per packet, and
            // the drop is counted. The payload size is the only packet fact
            // worth the line, so it rides in line 1, not as a bullet.
            _context.statManager().addRateData("stream.con.synNoFromDropped", 1);
            _log.debugThrottled("streaming-syn-accept-no-from",
                                "Received a SYN packet (" + synPacket.getPayloadSize() +
                                " bytes) without FROM -> Dropped it");
            return null;
        }
        // SHA-256 of the peer dest; used by every gate below (flood, refusal,
        // response, accounting). Computed once — calculateHash() on a fresh
        // SYN payload is real work.
        Hash fromHash = from.calculateHash();
        // A dest already under a temporary ban is dropped here, before its
        // signature is verified. The verification is the expensive part of a SYN,
        // and the gate that has meant this since 0.9.29 sits below it, so a
        // banned dest pays full price per SYN. Measured live on 2026-12-04: one
        // peer put 481,013 SYNs through full verification in 42 minutes, 190 a
        // second and 89% of every inbound SYN this router validated, while the
        // autoban was in force.
        long banNow = _context.clock().now();
        if (isTempBanned(fromHash, banNow)) {
            if ((!_defaultOptions.getDisableRejectLogging()) && _log.shouldDebug()) {
                _log.debugThrottled("streaming-syn-banned-drop",
                                    "Dropped a SYN from a temp-banned destination [" +
                                    fromHash.toShortBase32() + "]");
            }
            return null;
        }
        ByteArray ba = _cache.acquire();
        boolean sigOk = synPacket.verifySignature(_context, ba.getData());
        // verifySignature() hashes the received buffer in place, or rebuilds
        // the packet into this one, so no stale bytes are read - skip the memset
        _cache.release(ba, false);
        if (sigOk) {
            long[] nacks = synPacket.getNacks();
            if (nacks != null && nacks.length == 8) {
                // we use the packet's session because it may be a subsession
                Hash localHash = synPacket.getSession().getMyDestination().calculateHash();
                if (!synNacksMatch(nacks, localHash)) {
                    if (_log.shouldWarn()) {
                        // glue it back together for logging only
                        byte[] g = new byte[32];
                        for (int j = 0; j < 8; j++) {
                            DataHelper.toLong(g, j << 2, 4, nacks[j]);
                        }
                        Hash ghash = new Hash(g);
                        _log.warn("Signature passed but the SYN hash check failed -> Sending reset" +
                                  "\n* Expected: [" + localHash.toShortBase32() + "]" +
                                  " * Received: [" + ghash.toShortBase32() + "]" +
                                  " * From: [" + fromHash.toShortBase32() + "]");
                    }
                    _packetHandler.sendResetUnverified(synPacket);
                    return null;
                }
                if (sigOk && _log.shouldDebug()) {
                    // A routine validation that passed, so DEBUG, and guarded so a
                    // SYN at the default level builds no key at all: throttled per
                    // sender it still wrote 5,466 INFO lines and swallowed 473,290
                    // repeats in one 42-minute live window - 21% of every line in
                    // the log - because a sender retransmitting a SYN writes it
                    // once per retransmit. The failure case above stays an
                    // unthrottled WARN.
                    _log.debugThrottled("syn-nacks " + fromHash.toShortBase32(),
                                        "Validated SYN NACKS from [" + fromHash.toShortBase32() + "]");
                }
            }
        }
        if (!sigOk) {
            _log.warnThrottled("streaming-syn-unsigned",
                               "Received an unsigned or forged SYN packet apparently from [" +
                               from.getHash().toShortBase32() + "] -> Dropped" + synPacket.formatAsString(false));
            return null;
        }

        boolean reject = false;
        int retryAfter = 0;
        // getHash() is cached on the Destination and toShortBase32() on the Hash;
        // toBase32().substring() allocated a 59-char string plus a copy on every
        // inbound SYN. Unbracketed here - the call sites add the brackets, and
        // were doubling them.
        String client = synPacket.getOptionalFrom() == null ? "unknown" :
                        synPacket.getOptionalFrom().getHash().toShortBase32();

        // Sub-second SYN burst gate: a dest that blasts > tempBanSynBurst SYNs
        // within tempBanSynRate-ms records a strike, and tempBanStrikes DISTINCT
        // burst windows inside the strike window autoban and drop this SYN. The
        // gate runs before the stream budget and refusal counters are consulted,
        // so only that final window is stopped there — every earlier window
        // deliberately passes even far over threshold (grace: a busy but
        // legitimate peer is never punished with a 5-minute outage), with the
        // per-dest stream budget still capping what its connections may hold.
        // The autoban policy is read once here and snapshotted for the whole
        // evaluation of this SYN, so one SYN can never be gated under one
        // policy and then recorded under another that changed mid-flight.
        if (from != null) {
            long now = _context.clock().now();
            final boolean autoban = _autobanEnabled;
            if (!isTempBanned(fromHash, now)) {
                long windowStart = checkSynBurst(fromHash, now, autoban);
                if (windowStart >= 0 && noteSynBurstStrike(fromHash, windowStart, now) &&
                    banPeer(fromHash, "exceeded max " + _synBurst + " SYNs/" + _synRateMs + "ms",
                            now, true)) {
                    // strike count reached: dump the SYN like the temp-banned drop below
                    return null;
                }
            }
        }

        // Read side of the admission barrier: reserve through bind is ONE span
        // so disconnectAllHard()'s write side cannot clear the ledger between
        // them (a token bound over an erased count would later decrement a
        // different stream's slot). The span is wait-free by construction —
        // nothing between reserve and bind blocks, no waitForConnect, no
        // finalizeConnection — so holding the read lock here can never stall
        // the write side behind a network wait; reject paths that return from
        // inside the span release it via the finally.
        Connection con;
        _admissionLock.readLock().lock();
        try {
            // The budget gate is the reservation: the ceiling check and the slot
            // take are one atomic step, so a burst of concurrent SYNs can no longer
            // all read "room left" and admit past the per-dest ceiling. The slot is
            // bound to a reservation token once the connection has a receive ID; a
            // SYN rejected below never gets that far and gives its slot back here.
            boolean reserved = tryReserveStream(fromHash, getEffectiveMaxStreamsPerDest());
            if (!reserved) {
                // If already temp-banned, drop the SYN silently before any processing,
                // SYN-ACK, or refusal logging, so a banned dest can't keep hammering.
                if (isTempBanned(fromHash, _context.clock().now())) {
                    if ((!_defaultOptions.getDisableRejectLogging()) && _log.shouldDebug())
                        _log.debug("Dropping SYN from temp-banned [" + from.toBase32().substring(0, 8) + "]");
                    return null;
                }
                if ((!_defaultOptions.getDisableRejectLogging()) && _log.shouldWarn()) {
                    // Log the peer so a rejection burst can be attributed to a single source rather than
                    // a faceless count. Matches the client logging in the shouldRejectConnection() branch below.
                    _log.warn("Refusing connection from [" + client + "] -> " + streamCapRefusal(fromHash));
                }
                // A dest refused this many times in the current window is hammering its
                // per-dest budget; promote it to an autoban so its SYNs are dropped
                // before they can keep starving legitimate announces.
                if (refusalThresholdMet(_refusalCounter.increment(fromHash), _tempBanRefusals))
                    banPeer(fromHash, "exceeded max " + _tempBanRefusals + " refusals/min",
                            _context.clock().now(), true);
                reject = true;
                retryAfter = 120;
            } else {
                // this may not be right if more than one is enabled
                Reason why = shouldRejectConnection(synPacket);
                if (why != null) {
                    if ((!_defaultOptions.getDisableRejectLogging()) && !why.isSilent() &&
                        _log.shouldInfo())
                        _log.info("Refusing connection from [" + client + "] -> " + why);
                    reject = true;
                    retryAfter = why.getSeconds();
                }
            }
            _context.statManager().addRateData("stream.receiveActive", 1);

            if (reject) {
                if (reserved)
                    // Admitted, then refused for an unrelated reason (throttler,
                    // filter, ...): the slot was never bound to a token, so it is
                    // released directly. Without this the refused SYN would hold a
                    // slot until the sweeper noticed the drift.
                    releaseStream(fromHash);
                sendRejectResponse(synPacket, from, fromHash, retryAfter);
                return null;
            }

            ConnectionOptions opts = new ConnectionOptions(_defaultOptions);
            opts.setPort(synPacket.getRemotePort());
            opts.setLocalPort(synPacket.getLocalPort());

            // set up the MTU for the connection
            int size;
            if (synPacket.isFlagSet(Packet.FLAG_MAX_PACKET_SIZE_INCLUDED)) {
                size = synPacket.getOptionalMaxSize();
                if (size < ConnectionOptions.MIN_MESSAGE_SIZE) {
                    // log.error? connection reset?
                    size = ConnectionOptions.MIN_MESSAGE_SIZE;
                }
            } else {
                // specs not clear if MTU may be omitted in SYN
                size = ConnectionOptions.DEFAULT_MAX_MESSAGE_SIZE;
            }
            int mtu = opts.getMaxMessageSize();
            if (size < mtu) {
                if (_log.shouldInfo())
                    _log.info("Reducing MTU for Inbound connection to " + size
                              + " bytes from " + mtu);
                opts.setMaxMessageSize(size);
                opts.setMaxInitialMessageSize(size);
            } else if (size > opts.getMaxInitialMessageSize()) {
                if (size > mtu)
                    size = mtu;
                if (size != mtu) {
                    opts.setMaxMessageSize(size);
                    if (_log.shouldInfo())
                        _log.info("Increasing MTU for Inbound connection to " + size + " bytes from " + mtu);
                }
                opts.setMaxInitialMessageSize(size);
            }

            con = null;
            try {
                con = new Connection(_context, this, synPacket.getSession(), _schedulerChooser,
                                     _timer.getSharedTimer(), _outboundQueue, _conPacketHandler, opts, true);
                _tcbShare.updateOptsFromShare(con);
                // Binds the reservation token: from here the token, not this frame,
                // owns the slot, so every later teardown path releases exactly once.
                assignReceiveStreamId(con, fromHash);
            } catch (RuntimeException | Error e) {
                // Still holding the reservation taken at the gate. Claim the
                // release so a later async teardown of this half-built connection
                // cannot drain a fresh stream's count, then release by token if
                // the bind made it far enough, otherwise straight by dest.
                if (con == null || con.claimSlotRelease()) {
                    Hash bound = con != null ? releaseReservation(con.getReceiveStreamId()) : null;
                    if (bound == null)
                        releaseStream(fromHash);
                }
                throw e;
            }
        } finally {
            _admissionLock.readLock().unlock();
        }

        return con;
    }

    /**
     * <p>Send the configured response for a rejected SYN (RESET, HTTP-style
     * Retry-After payload, or custom payload), subject to the peer's throttler
     * status. Only called when the SYN was already judged rejectable;
     * extracted from {@link #receiveConnection(Packet)} to bound its
     * complexity.
     *
     * @param synPacket the incoming SYN being rejected
     * @param from the peer destination
     * @param fromHash {@code from.calculateHash()} (already computed by the caller)
     * @param retryAfter seconds for the Retry-After header; {@link #MAX_TIME}
     *                   means never retry (silent drop)
     */
    private void sendRejectResponse(Packet synPacket, Destination from, Hash fromHash, int retryAfter) {
        String resp = _defaultOptions.getLimitAction();
        if ("drop".equals(resp)) {
            // always drop
            return;
        }
        if (retryAfter >= MAX_TIME) {
            // always drop these regardless of setting
            return;
        }
        // getDropOverLimit() reads a synchronized property and parses it; it was
        // evaluated three times in this one condition
        int over = getDropOverLimit();
        if ((_minuteThrottler != null && _minuteThrottler.isOverBy(fromHash, over)) ||
            (_hourThrottler != null && _hourThrottler.isOverBy(fromHash, over)) ||
            (_dayThrottler != null && _dayThrottler.isOverBy(fromHash, over))) {
            // A signed RST/close packet + ElGamal + session tags is fairly expensive, so
            // once a limit is significantly exceeded for a particular peer, don't even send it.
            // This is a tradeoff, because it will keep retransmitting the SYN for a while,
            // thus more inbound, but let's not spend several KB on the outbound.
            if (_log.shouldInfo())
                _log.info("Dropping limit response to [" + from.toBase32().substring(0, 8) + "]");
            return;
        }
        String sendResponse = limitResponse(resp, retryAfter, synPacket.getLocalPort() == 443);
        PacketLocal reply = new PacketLocal(_context, from, synPacket.getSession());
        if (sendResponse != null) {
            reply.setFlag(Packet.FLAG_SYNCHRONIZE | Packet.FLAG_CLOSE | Packet.FLAG_SIGNATURE_INCLUDED);
            reply.setSequenceNum(0);
            ByteArray payload = new ByteArray(DataHelper.getUTF8(sendResponse));
            reply.setPayload(payload);
        } else {
            reply.setFlag(Packet.FLAG_RESET | Packet.FLAG_SIGNATURE_INCLUDED);
        }
        reply.setAckThrough(synPacket.getSequenceNum());
        reply.setSendStreamId(synPacket.getReceiveStreamId());
        reply.setReceiveStreamId(assignRejectId());
        reply.setOptionalFrom();
        reply.setLocalPort(synPacket.getLocalPort());
        reply.setRemotePort(synPacket.getRemotePort());
        if (_log.shouldInfo())
            _log.info("Over limit, sending " + reply + " to [" + from.toBase32().substring(0, 8) + "]");
        // this just sends the packet - no retries or whatnot
        _outboundQueue.enqueue(reply);
    }

    /**
     * <p>The payload to send in a limit-response SYN/CLOSE, or null for a RESET.
     * <p>Pure decision helper (extracted from {@code receiveConnection}):
     * the "reset" limit action, an empty action, and port 443 (the synth
     * HTTPS over I2P port, which must not be tricked into a text payload)
     * all produce a plain RESET. "http" produces an HTTP Retry-After body;
     * anything else is echoed verbatim after normalizing {@code \r}/\code{n}
     * escape sequences. HTTPS (443) always stacks the port check too, per RFC-compliant
     * servers that disregard limit responses on that port.
     *
     * @param limitAction the configured {@code i2p.streaming.limitAction} value, may be null
     * @param retryAfter seconds for the Retry-After header, or 0 to omit it
     * @param sslPort true if the SYN arrived on local port 443
     * @return the response payload, or null for a RESET
     * @since 0.9.71
     */
    static String limitResponse(String limitAction, int retryAfter, boolean sslPort) {
        if (limitAction == null || limitAction.equals("reset") || limitAction.length() <= 0 || sslPort)
            return null;
        if ("http".equals(limitAction)) {
            // The template's placeholder is "600" (the historical suggestion
            // for a 429); the caller's computed retryAfter replaces it, or the
            // whole header is dropped when 0 (the caller said "retry later"
            // without a number).
            if (retryAfter > 0)
                return LIMIT_HTTP_RESPONSE.replace("600", Integer.toString(retryAfter));
            return LIMIT_HTTP_RESPONSE.replace("Retry-After: 600\r\n", "");
        }
        return limitAction.replace("\\r", "\r").replace("\\n", "\n");
    }

    /**
     * <p>Whether a SYN's 8 NACK words match the local destination hash.
     * A NACK that does not match the local hash means the sender is wrong
     * about who we are; extracted so the word-split comparison is unit-testable.
     *
     * @param nacks the packet's NACK values, or null
     * @param localHash the local destination hash to compare against
     * @return true if the NACKs are absent or all 8 words match
     * @since 0.9.71
     */
    static boolean synNacksMatch(long[] nacks, Hash localHash) {
        if (nacks == null || nacks.length != 8)
            return true;
        byte[] h = localHash.getData();
        for (int i = 0; i < 8; i++) {
            if (nacks[i] != DataHelper.fromLong(h, i << 2, 4))
                return false;
        }
        return true;
    }

    /**
     * <p>Process a ping by checking for throttling, etc., then sending a pong.
     *
     * @param con null if unknown
     * @param ping Ping packet to process, must have From and Sig fields,
     * with signature already verified, only if {@link #answerPings()} returned true
     * @return true if we sent a pong
     * @since 0.9.12 from {@code PacketHandler.receivePing()}
     */
    public boolean receivePing(Connection con, Packet ping) {
        Destination dest = ping.getOptionalFrom();
        if (dest == null)
            return false;
        if (con == null) {
            // Use the same throttling as for connections
            Reason why = shouldRejectConnection(ping);
            if (why != null) {
                if ((!_defaultOptions.getDisableRejectLogging()) || _log.shouldWarn())
                    _log.logAlways(Log.WARN, Log.packRow("Dropping ping -> " + why,
                                                         "From: [" + dest.calculateHash().toShortBase32() + ']'));
                return false;
            }
        } else {
            // A ping that arrived on an existing connection may only come from
            // that connection's remote peer; treating it as an open relay would
            // let one peer probe a third party through our tunnels.
            if (!dest.equals(con.getRemotePeer())) {
                // The peer is a router, so its hash goes in the six-character Base 64
                // form the log viewer links as a router; the destination the ping
                // claims to come from keeps the eight-character Base 32 form.
                _log.logAlways(Log.WARN, "Dropping a ping relayed to a third party -> From: [" +
                                         con.getRemotePeer().calculateHash().toShortBase64() + "]" +
                                         " * Target: [" + dest.calculateHash().toShortBase32() + "]");
                return false;
            }
        }
        PacketLocal pong = new PacketLocal(_context, dest, ping.getSession());
        pong.setFlag(Packet.FLAG_ECHO | Packet.FLAG_NO_ACK);
        pong.setReceiveStreamId(ping.getSendStreamId());
        pong.setLocalPort(ping.getLocalPort());
        pong.setRemotePort(ping.getRemotePort());
        // Echo the payload back, truncated to MAX_PONG_PAYLOAD
        ByteArray payload = ping.getPayload();
        if (payload != null) {
            if (payload.getValid() > MAX_PONG_PAYLOAD)
                payload.setValid(MAX_PONG_PAYLOAD);
            pong.setPayload(payload);
        }

        int pongDelay = _context.getProperty(PROP_MAX_PONG_DELAY, MAX_PONG_DELAY);
        int randomDelay = _context.random().nextInt(pongDelay);
        boolean enableDelay = _context.getProperty(PROP_ENABLE_PONG_DELAY, DEFAULT_ENABLE_PONG_DELAY);
        // getHash() is cached on the Destination, toShortBase32() on the Hash
        String b32 = dest.getHash().toShortBase32();
        if (enableDelay) {
            try { Thread.sleep(randomDelay); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            if (_log.shouldInfo())
                _log.info("Pong queued for [" + b32 + "] -> Delayed " + randomDelay + "ms");
        } else {
            if (_log.shouldInfo())
                _log.info("Pong queued for [" + b32 + "]");
        }
        _outboundQueue.enqueue(pong);
        return true;
    }

    /**
     * <p>Pick a new random stream ID for the con and assign it,
     * taking care to avoid duplicates, and put it in the connection table.
     * <p>Binds this stream's budget reservation here, inside the same critical
     * section that publishes the ID, so the token becomes the source of truth
     * for the slot from the moment the ID is visible to teardown paths. An
     * earlier id the con may have held is deliberately NOT re-released: a
     * pooled connection hands back its previous slot when it leaves the
     * manager, and releasing here as well would double-count.
     *
     * @param con the connection to assign an ID to
     * @param destHash the remote dest whose budget admitted this stream; the
     *                 reservation token for the new ID points here
     * @since 0.9.12 consolidated from {@link #receiveConnection(Packet)} and connect();
     *        destHash added 0.9.71+ for reservation binding
     */
    private void assignReceiveStreamId(Connection con, Hash destHash) {
        // A pooled connection's previous generation already claimed its slot
        // release; re-arm the claim before this generation binds a new token.
        // Done before publishing the id so no teardown can observe a live
        // token behind a stale claim (which would strand the slot forever).
        con.resetSlotRelease();
        // Both ids, not just the receive one: setReceiveStreamId() and
        // setSendStreamId() are one-shot CAS(0, id) and throw if the slot is
        // occupied, so a reused connection carrying its previous generation's
        // pair threw IllegalStateException out of connect() on every reuse. The
        // dispatch tables were already unlinked by removeConnection() before
        // returnToPool(), so clearing them here strands nothing.
        con.resetStreamIds();
        long receiveId;
        synchronized(_recentlyClosed) {
            Long rcvID;
            do {
                receiveId = _context.random().nextLong(Packet.MAX_STREAM_ID-1)+1;
                rcvID = Long.valueOf(receiveId);
            } while (_recentlyClosed.containsKey(rcvID) ||
                     _pendingPings.containsKey(rcvID) ||
                     _connectionByInboundId.putIfAbsent(rcvID, con) != null);
            con.setReceiveStreamId(receiveId);
            if (destHash != null)
                _streamReservations.put(rcvID, destHash);
        }
    }

    /**
     * <p>Pick a new random stream ID for a ping and assign it,
     * taking care to avoid duplicates, and return it.
     *
     * @param req the ping request to register under the new ID
     * @return the fresh receive stream ID the ping is pending under
     * @since 0.9.12
     */
    private long assignPingId(PingRequest req) {
        long receiveId;
        synchronized(_recentlyClosed) {
            Long rcvID;
            do {
                receiveId = _context.random().nextLong(Packet.MAX_STREAM_ID-1)+1;
                rcvID = Long.valueOf(receiveId);
            } while (_recentlyClosed.containsKey(rcvID) ||
                     _connectionByInboundId.containsKey(rcvID) ||
                     _pendingPings.putIfAbsent(rcvID, req) != null);
        }
        return receiveId;
    }

    /**
     * <p>Pick a new random stream ID that we are rejecting,
     * taking care to avoid duplicates, and return it.
     *
     * @return the fresh stream ID recorded in the recently-closed set
     * @since 0.9.34
     */
    private long assignRejectId() {
        long receiveId;
        synchronized(_recentlyClosed) {
            Long rcvID;
            do {
                receiveId = _context.random().nextLong(Packet.MAX_STREAM_ID-1)+1;
                rcvID = Long.valueOf(receiveId);
            } while (_recentlyClosed.containsKey(rcvID) ||
                     _connectionByInboundId.containsKey(rcvID));
            _recentlyClosed.put(rcvID, DUMMY);
        }
        return receiveId;
    }

    /**
     * <p>Default stream delay maximum when no connect timeout is set.
     * Tunable via {@code i2p.streaming.defaultStreamDelayMax} (default: 10000).
     * @return the default stream delay max
     */
    private long getDefaultStreamDelayMax() {
        return _context.getProperty("i2p.streaming.defaultStreamDelayMax", 10*1000);
    }

    /**
     * <p>Build a new connection to the given peer.  This blocks if there is no
     * connection delay, otherwise it returns immediately.
     *
     * @param peer Destination to contact, non-null
     * @param opts connection options, never null
     * @param session generally the session from the constructor, but could be a subsession
     * @return new connection, or null if we have exceeded our limit
     */
public Connection connect(Destination peer, ConnectionOptions opts, I2PSession session) {
          if (peer == null) {throw new NullPointerException();}
          Connection con = null;
          long connectStart = _context.clock().now();
          // Captured once: every admission (pool reuse and the wait loop) gates
          // against the same ceiling, and calculateHash() on the peer is real work.
          final Hash destHash = peer.calculateHash();
          final int max = getEffectiveMaxStreams();
          // The admission gate takes the lower of the manager-wide and the
          // per-destination cap; the waiter-queue depth check below is still sized
          // from the manager-wide cap, since that queue is manager-wide too.
          final int perDestMax = getEffectiveMaxStreamsPerDest();

          // Try to acquire a pooled connection first
          if (isPoolEnabled()) {
              Connection pooled = acquireFromPool(peer);
              if (pooled != null) {
                  boolean admitted = false;
                  // Read side of the admission barrier: reserve through bind
                  // is one span so disconnectAllHard() cannot clear the ledger
                  // between them (a token bound over an erased count would make
                  // this teardown decrement a later stream's slot).
                  _admissionLock.readLock().lock();
                  try {
                      if (tryReserveStream(destHash, perDestMax)) {
                          // Update connection options and session if needed
                          try {
                              pooled.setRemotePeer(peer);
                              // Assign new stream IDs since this is a new logical connection;
                              // this also binds the reservation token, which now owns the slot.
                              assignReceiveStreamId(pooled, destHash);
                          } catch (RuntimeException | Error e) {
                              // The slot was taken but the bind did not complete:
                              // claim the release so no later teardown of this
                              // connection can drain a different stream's count.
                              if (pooled.claimSlotRelease()) {
                                  Hash bound = releaseReservation(pooled.getReceiveStreamId());
                                  if (bound == null)
                                      releaseStream(destHash);
                              }
                              returnToPool(pooled);
                              throw e;
                          }
                          admitted = true;
                      } else {
                          // At this dest's stream ceiling: return the pooled connection
                          // rather than abandoning it outside the pool.
                          returnToPool(pooled);
                      }
                  } finally {
                      _admissionLock.readLock().unlock();
                  }
                  if (admitted) {
                      if (_log.shouldDebug()) {
                          _log.debug("Reusing pooled connection to [" + destHash.toShortBase32() + "]");
                      }
                      // Skip to post-creation setup (fromPool=true — skip cooldown)
                      return finalizeConnection(pooled, peer, opts, connectStart, true);
                  }
              }
          }
          long expiration = _context.clock().now();
          long tmout = opts.getConnectTimeout();
          if (tmout <= 0) {expiration += getDefaultStreamDelayMax();}
          else {expiration += tmout;}
          // Time parked waiting for a stream slot. It is charged against the
          // caller's connect window and it is part of what a slow connect feels
          // like, so it has to be measurable apart from the handshake.
          long slotWaitMs = 0;
          _numWaiting.incrementAndGet();
          try {
              while (true) {
                  long remaining = expiration - _context.clock().now();
                  if (remaining <= 0) {
                      _log.logAlways(Log.WARN, "Refusing connection -> " + streamCapRefusal(destHash));
                      return null;
                  }

                  // Admission is the reservation itself: the ceiling check and the
                  // slot take are one atomic step, so two concurrent connect()s to
                  // the same dest can never both observe room left and both pass.
                  // Reserve through bind runs under the admission barrier's read
                  // lock (see _admissionLock); the wait below must stay outside it.
                  boolean admitted = false;
                  _admissionLock.readLock().lock();
                  try {
                      if (tryReserveStream(destHash, perDestMax)) {
                          try {
                              con = new Connection(_context, this, session, _schedulerChooser, _timer.getSharedTimer(),
                                                   _outboundQueue, _conPacketHandler, opts, false);
                              con.setRemotePeer(peer);
                              assignReceiveStreamId(con, destHash);
                          } catch (RuntimeException | Error e) {
                              // Token-first: releases the slot exactly once whether
                              // or not the reservation made it onto a token; falls
                              // back to the dest when the con never came up. Claimed
                              // so no later teardown of this half-built connection
                              // can drain another stream's count.
                              if (con == null || con.claimSlotRelease()) {
                                  Hash bound = con != null ? releaseReservation(con.getReceiveStreamId()) : null;
                                  if (bound == null)
                                      releaseStream(destHash);
                              }
                              throw e;
                          }
                          admitted = true;
                      }
                  } finally {
                      _admissionLock.readLock().unlock();
                  }
                  if (admitted)
                      break; // stop looping as a psuedo-wait
                  // allow a full buffer of pending/waiting streams
                  if (_numWaiting.get() > max) {
                      _log.logAlways(Log.WARN, "Refusing connection -> " + streamCapRefusal(destHash) +
                                               ", with " + _numWaiting + " queued");
                      return null;
                  }

                  // no remaining streams, let's wait a bit
                  long napStart = _context.clock().now();
                  try { Thread.sleep(remaining/4); }
                  catch (InterruptedException ie) {
                      // Honoring the interrupt: restore the flag and abandon
                      // the connect rather than burning the whole wait window
                      // re-throwing on every sleep iteration (see below).
                      Thread.currentThread().interrupt();
                      return null;
                  }
                  slotWaitMs += _context.clock().now() - napStart;
              }

              if (slotWaitMs > 0) {
                  _context.statManager().addRateData("stream.connectSlotWaitMs", slotWaitMs);
              }

              // Delegate to shared finalizeConnection for cooldown, waitForConnect, and stats.
              // fromPool=false so cooldown is applied for new connections.
              return finalizeConnection(con, peer, opts, connectStart, false);
          } finally {
              // Single drain point for the increment above: every exit (admit,
              // timeout, over-buffer, interrupt, exception) returns this
              // attempt's waiter exactly once, and the CAS clamp in
              // releaseWaiting() keeps the count non-negative.
              releaseWaiting(_numWaiting);
          }
      }

      /**
       * <p>Common post-creation setup for both pooled and new connections.
       * Handles cooldown, waitForConnect, stats recording. A destination whose
       * cooldown has outgrown the refusal threshold is refused here, before any
       * SYN is queued - see {@link #refuseCooldown(long, long)}.
       *
       * @param con the new or pooled connection being set up, non-null
       * @param peer the remote destination, used for the per-dest cooldown and
       *             failure bookkeeping
       * @param opts options supplying the connect delay and timeout passed to
       *             waitForConnect
       * @param connectStart wall-clock ms when the connect attempt began, for
       *                     the elapsed-time stats
       * @param fromPool if true, skip cooldown delay (connection already established)
       * @return the same con, after waitForConnect; a failed connect is
       *         reported through getConnectionError(), not a null return. A
       *         refused connect carries {@link #ERR_CONNECT_BACKOFF} and never
       *         reached the peer.
       */
      private Connection finalizeConnection(Connection con, Destination peer,
                                             ConnectionOptions opts, long connectStart,
                                             boolean fromPool) {
          // ok we're in...
          Hash destHash = peer.calculateHash();
          // Skip the cooldown for pooled connections — the connection is
          // already established — and for the later legs of a tunnel-failover
          // walk, and for a destination this router hosts itself, see
          // connectCooldownApplies().
          // How long this attempt sat in the destination's cooldown before the
          // handshake ran. Kept apart from the handshake so the connect stats and
          // the result line can report the two separately - see
          // connectHandshakeMs().
          long cooldownWaitedMs = 0;
          boolean refused = false;
          if (connectCooldownApplies(fromPool, opts.getSkipConnectCooldown(),
                                     isLocalDestination(destHash))) {
              long[] failure = _destFailures.get(destHash);
              // What the caller itself budgeted for this connect, less whatever
              // the wait for a stream slot has already taken. The cooldown must
              // not be allowed to spend time the caller never offered it.
              long legMs = opts.getConnectTimeout() > 0 ? opts.getConnectTimeout()
                                                       : getDefaultStreamDelayMax();
              // Clamped at zero, not passed raw: a negative value is how the gate
              // spells "this caller stated no window", and this caller stated one.
              long callerLeftMs = Math.max(0, legMs - (_context.clock().now() - connectStart));
              CooldownGate gate = cooldownGate(failure, _context.clock().now(), getDestCooldownMs(),
                                              getDestCooldownMaxMs(), getDestCooldownRefuseMs(),
                                              callerLeftMs);
              if (gate.refused) {
                  // Refused before eventOccurred(), so no SYN is queued and no
                  // outbound tunnel is used. The caller closes the connection, as
                  // it does for any connect that comes back with an error, and the
                  // shared outcome block below is what counts the refusal.
                  con.setConnectionError(backoffError(gate.remainingMs));
                  refused = true;
                  _log.warnThrottled("connect-backoff-" + destHash.toShortBase32(),
                                     backoffRefusal(destHash, gate.remainingMs, gate.strikes));
              } else if (gate.waitMs > 0) {
                  Long lw = _cooldownWarned.get(destHash);
                  long lastWarn = lw == null ? 0 : lw.longValue();
                  if (shouldLogCooldownWarn(lastWarn, _context.clock().now(), gate.waitMs)) {
                      _cooldownWarned.put(destHash, Long.valueOf(_context.clock().now()));
                      if (_log.shouldDebug())
                          _log.debug("Delaying connect to [" + destHash.toShortBase32() +
                                     "] -> Cooling down for " +
                                     DataHelper.formatDuration(gate.waitMs) +
                                     " * Consecutive failures: " + gate.strikes);
                  }
                  long waited = awaitCooldown(_cooldownLock, gate.waitMs, _context.clock());
                  cooldownWaitedMs = waited;
                  if (waited > 0) {
                      // Counted apart from the handshake: connectFailed blends
                      // the two, which is how a 30s connect timeout came to
                      // report a 49,894ms average.
                      _context.statManager().addRateData("stream.connectCooldownMs", waited);
                  }
              } else if (forgetsOnCooldownLapse(failure, _context.clock().now(),
                                                getDestCooldownMaxMs())) {
                  // Not "the window ran out, so forget it" - that reset the strike
                  // count on every attempt arriving past the window, which is how
                  // a destination that never answers stayed at strike 1 forever.
                  // Only a record older than any window it could arm is retired.
                  _destFailures.remove(destHash, failure);
              }
          }
          if (!refused) {
              con.eventOccurred();

              if (_log.shouldDebug())
                  _log.debug("Connecting with SYN send delayed -> Delay: " + opts.getConnectDelay() + "ms");
              if (opts.getConnectDelay() <= 0) {
                  con.waitForConnect();
              } else {
                  // The SYN send is delayed by connectDelay ms (SchedulerPreconnect).
                  // Wait for the connection to establish with enough margin for the
                  // SYN delay plus the configured connect timeout (which governs
                  // RTO doubling and retry budget). The connectTimeout from opts
                  // (_connectTimeout, default 30s) is the authoritative limit.
                  // Sets _connectionError on timeout.
                  long boundedTimeout = (long) opts.getConnectDelay() + opts.getConnectTimeout();
                  // long math so a huge/saturated connect timeout can't overflow the
                  // int sum; clamp into waitForConnect's int range.
                  con.waitForConnect((int) Math.min(boundedTimeout, Integer.MAX_VALUE));
              }
          }
          long connectElapsed = _context.clock().now() - connectStart;
          // What the handshake itself cost, with the cooldown wait taken back out.
          // connectElapsed is the wall clock of the whole attempt, so on a
          // destination already in cooldown it is mostly the wait, and the wait is
          // already counted on its own as stream.connectCooldownMs. Live on
          // 2026-12-22: stream.connectTime averaged 50.9s while a handshake opened
          // 2.35s after a tunnel rotation and the cooldown wait averaged 50.5s -
          // the stat was reporting the penalty, not the connect.
          long handshakeMs = connectHandshakeMs(connectElapsed, cooldownWaitedMs);
          // The refusal is already reported, at WARN, by backoffRefusal(); a second
          // line here would say the same connect twice, and "failed in 0ms" would
          // read as a measurement when nothing was attempted.
          if (!refused) {
              // Throttled per destination and per outcome, not per attempt: a peer that
              // never answers repeats this row once per connect, and the repeats carry no
              // fact the cooldown row does not already state - one unreachable
              // destination wrote 116 of them in 20 minutes on a live router on
              // 2026-12-23. The outcome is in the key so a destination's successes are
              // not collapsed by its own failures.
              _log.infoThrottled(connectResultKey(destHash.toShortBase32(),
                                                  con.getConnectionError() == null),
                                 connectResultLine(destHash.toShortBase32(),
                                                   con.getConnectionError(), handshakeMs));
          }
           // Record failure for cooldown; a success forgets the record only if the
           // failure was a connect that never established - see forgetsOnConnectSuccess()
           String err = con.getConnectionError();
           if (isBackoffRefusal(err)) {
              // Not a failure and not a strike: nothing reached the peer, and
              // counting a refusal would escalate the window on refusals alone.
              // Counted separately so the deferrals show up beside the attempts
              // that did run, and still counted as a created connection, since a
              // Connection object was made and torn down like any other.
              _context.statManager().addRateData("stream.connectBackoffRefused", 1);
           } else if (err != null) {
              _context.statManager().addRateData("stream.connectFailed", handshakeMs, handshakeMs);
              // Not recorded for a destination this router hosts: the failure says
              // one of our own tunnels did not carry the SYN, and the only thing a
              // record changes is how long the application's next request to that
              // destination is parked. See connectCooldownApplies().
              if (!isLocalDestination(destHash)) {
                  _destFailures.compute(destHash,
                                        (k, prior) -> recordFailure(prior, _context.clock().now(), false,
                                                                    failureSpacingMs(prior, getDestCooldownMs(),
                                                                                   getDestCooldownMaxMs(),
                                                                                   getDestCooldownRefuseMs())));
                  // Opportunistic trim: prevent unbounded growth from abandoned destinations
                  trimDestFailures();
              }
          } else {
              _context.statManager().addRateData("stream.connectTime", handshakeMs, handshakeMs);
              long[] prior = _destFailures.get(destHash);
              if (forgetsOnConnectSuccess(prior))
                  _destFailures.remove(destHash, prior);
          }
          // No _numWaiting adjustment here: connect()'s finally block is the
          // single drain point for the increment (releaseWaiting() clamps the
          // CAS at zero). Decrementing again for non-pooled completions —
          // the pre-0.9.71+ behavior — stole a genuinely-waiting connect's
          // slot and drove the count negative under concurrent queued connects.

         _context.statManager().addRateData("stream.connectionCreated", 1);
         return con;
    }

    /**
     * <p>Record that a path to a destination died after the stream had established
     * - the retransmit limit, or a liveness backstop firing on a stalled stream.
     * <p>{@link #finalizeConnection} records only what {@code waitForConnect()}
     * reports, so a stream that connects cleanly and then stalls for its full
     * budget leaves no failure behind, and the application reconnects
     * immediately to pay the whole stall again. Measured: one peer cycle of
     * stall, disconnect, reconnect ~16s later, repeat - six times in thirteen
     * minutes. This is the missing half of that bookkeeping.
     * <p>Callers must not record a connect-phase failure here: that failure is
     * already recorded once by finalizeConnection, and counting it twice
     * escalates a single failure as if the peer had failed twice.
     * <p>A destination this router hosts is not recorded at all - see
     * {@link #connectCooldownApplies(boolean, boolean, boolean)} and
     * {@link #_localDests}. The path that died is one of our own tunnels, which
     * the pool machinery already sees, and the only thing the record changes is
     * how long the application's next request to that destination waits.
     *
     * @param dest the destination whose path failed, ignored if null
     * @since 0.9.72+
     */
    void recordPathFailure(Hash dest) {
        if (dest == null || isLocalDestination(dest))
            return;
        _destFailures.compute(dest,
                              (k, prior) -> recordFailure(prior, _context.clock().now(), true,
                                                          failureSpacingMs(prior, getDestCooldownMs(),
                                                                           getDestCooldownMaxMs(),
                                                                           getDestCooldownRefuseMs())));
        trimDestFailures();
    }

    /**
     * <p>Handshakes we answered and the peer never completed, per peer, in the same
     * shape as {@link #_destFailures}: {time of the last one, consecutive strikes,
     * 1 if a stream died after it established else 0}.
     * <p>Separate from {@link #_destFailures} on purpose: that map delays connects
     * <em>we</em> initiate, and a peer that cannot carry our SYN-ACK back says
     * nothing about whether we can reach it. Measured on a live router: 1,036
     * SYN-ACK give-ups in 30 minutes, 62 of them from a single peer, every one of
     * them paying 8 sends over 16s with nothing learned between the attempts.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, long[]> _synAckFailures = new ConcurrentHashMap<>(4);

    /**
     * <p>Handshake refusals per destination, {@code {count, window start}}, counted
     * while the SYN-ACK cooldown is refusing that peer's SYNs. The cooldown is a
     * per-packet decision with no memory across packets, so a peer that retries at
     * a SYN a second is refused forever and never held out; this tally is what ends
     * it. Pruned with the failure records by {@link #trimSynAckFailures}.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, long[]> _synAckRefusals = new ConcurrentHashMap<>(4);

    /**
     * <p>The last clock reading at which each destination acknowledged data on a
     * stream it has with us, whatever the state of its handshakes.
     * <p>This is the exit the handshake cooldown never had. The cooldown prices one
     * question - can this peer carry our SYN-ACK back - and answers it from the last
     * handshake that failed. But the only event that proves the answer is now yes is
     * a completed handshake, and the cooldown refuses the SYNs that would complete
     * one: measured live on 2026-12-23, the two busiest visitors of one of this
     * router's own sites, at 495 and 180 requests a minute, each accumulated two
     * give-ups, were refused 200 times inside the hour, and were then held out for
     * 60 minutes by the refusal tally the gate itself produced. A peer with a live
     * stream that keeps acknowledging is a peer whose return path works, and no
     * number of failed handshakes says otherwise.
     * <p>Written on ack progress, so it costs one map put per ACK that advances the
     * window, and pruned with the failure records by {@link #trimSynAckFailures}.
     *
     * @since 0.9.72+
     */
    private final ConcurrentHashMap<Hash, Long> _peerAckedOn = new ConcurrentHashMap<>(4);

    /**
     * <p>The destination hashes of the local destinations this JVM runs a streaming
     * manager for - our own client and server tunnel destinations.
     * <p>Static because the question is asked by the manager serving one of our
     * tunnels about a handshake started by another of them. A client tunnel that
     * connects to a server tunnel on this router is a loopback handshake: the
     * server side sees the SYN as inbound from the client side's destination, and
     * has no way to know the sender is us. Measured live on 2026-12-07 while
     * fetching 185MB through the local HTTP proxy from this router's own server
     * tunnel: one unanswered SYN-ACK put our own proxy destination in the
     * handshake cooldown, and the next 688 SYNs from it were refused by us, so
     * every retry answered 504 for 23 minutes.
     * <p>Registered when a manager is built, dropped when it shuts down. Two
     * managers for one destination in one JVM is a configuration error, and the
     * worst a shared entry can do is let one of them clear the other's record.
     *
     * @since 0.9.72+
     */
    private static final ConcurrentHashSet<Hash> _localDests = new ConcurrentHashSet<>(8);

    /**
     * <p>This manager's own local destination hash, kept so {@link #shutdown()} can
     * take it out of {@link #_localDests}.
     *
     * @since 0.9.72+
     */
    private final Hash _myDestHash;

    /**
     * <p>This manager's own destination hash, for a row that has to say which hosted
     * destination it is about. The rate guard and the handshake gates are per listener,
     * and a row that names neither the listener nor the peer cannot be acted on.
     *
     * @return the hash of the destination this manager listens for, never null
     * @since 0.9.72+
     */
    Hash localDestHash() {
        return _myDestHash;
    }

    /**
     * <p>Whether this destination is one of ours - a local tunnel destination this
     * JVM runs a streaming manager for.
     * <p>A handshake between two of our own tunnels has no third party to blame
     * for a failed leg, and refusing it takes away a tunnel from a local client
     * that is trying its best, so the handshake cooldown neither records against
     * nor refuses these destinations.
     *
     * @param destHash the destination to test, null to get false
     * @return true if a streaming manager here owns this destination
     * @since 0.9.72+
     */
    static boolean isLocalDestination(Hash destHash) {
        return destHash != null && _localDests.contains(destHash);
    }

    /**
     * <p>Base handshake cooldown: how long a peer is refused after the first
     * unanswered SYN-ACK, doubling per consecutive failure up to
     * {@link #getSynAckCooldownMaxMs()}.
     * <p>Longer than the connect cooldown (5s) because the failure it prices is
     * the whole handshake window, measured at 16s, so a shorter wait would be
     * paid back in full by the next attempt.
     *
     * @return ms, non-positive to stop refusing
     * @since 0.9.72+
     */
    private long getSynAckCooldownMs() {
        return _context.getProperty("i2p.streaming.synAckCooldownMs", 30*1000);
    }

    /**
     * <p>Ceiling on the handshake cooldown, separate from the connect cooldown's
     * {@link #getDestCooldownMaxMs()}.
     * <p>The connect cooldown prices a destination <em>we</em> keep failing to
     * reach, and ten minutes of that costs us nothing. This one prices a
     * handshake we answered eight times, and the refusal is aimed at a peer that
     * may be perfectly reachable in every other direction - a peer refused here
     * cannot open a stream to us at all. Measured: the 10-minute ceiling let one
     * twice-stalled destination sit out a third of an hour. Two minutes covers
     * four handshake windows, which is enough to stop the resend cost, and a peer
     * that keeps failing after that is caught by the SYN-burst gate, which is
     * the one aimed at peers flooding us.
     *
     * @return ms, non-positive for no ceiling beyond the base
     * @since 0.9.72+
     */
    private long getSynAckCooldownMaxMs() {
        return _context.getProperty("i2p.streaming.synAckCooldownMaxMs", 2*60*1000);
    }

    /**
     * <p>Forget a peer's handshake record because it completed a handshake with us.
     * <p>Proof of life, the same rule {@link #forgetsOnConnectSuccess(long[])}
     * applies to the connect cooldown: a peer that ACKed our SYN-ACK has shown
     * the return path works, so the record that said it did not has done its job.
     * Without this, every later stall adds to a count that never resets and the
     * cooldown walks a healthy peer up to the ceiling.
     *
     * @param peer the destination that completed the handshake, ignored when null
     * @since 0.9.72+
     */
    void forgetSynAckFailure(Hash peer) {
        if (peer != null) {
            _synAckFailures.remove(peer);
        }
    }

    /**
     * <p>Note that a peer never acknowledged our SYN-ACK, so that if it fails again
     * its next SYN is refused at the door rather than answered another full
     * handshake window.
     * <p>The first give-up is recorded but refuses nothing on its own - see
     * {@link #SYN_ACK_ARM_STRIKES}. A give-up that arrives inside the window the
     * record has already armed is the same event, not a new one - see
     * {@link #failureSpacingMs(long[], long, long, long)} - so a browser opening
     * six assets from one page cannot escalate a peer into minutes of refusal on a
     * single stall. A destination of our own is not recorded at all - see
     * {@link #isLocalDestination(Hash)}.
     *
     * @param peer the destination whose handshake we gave up on, ignored when null
     * @since 0.9.72+
     */
    void recordSynAckGiveUp(Hash peer) {
        if (peer == null || isLocalDestination(peer))
            return;
        long now = _context.clock().now();
        _synAckFailures.compute(peer,
                                (k, prior) -> recordFailure(prior, now, false,
                                                            failureSpacingMs(prior, getSynAckCooldownMs(),
                                                                             getSynAckCooldownMaxMs(), -1)));
        trimSynAckFailures(now);
    }

    /**
     * <p>Whether a new SYN from this peer should be refused because its last
     * handshake was never completed. A destination of our own is never refused -
     * see {@link #_localDests} - and neither is a peer that is carrying bytes for us
     * right now - see {@link #notePeerAcked(Hash)}.
     * <p>Clearing the record on that proof is what keeps the refusal tally honest:
     * the tally counts SYNs refused by this gate, and a peer that is refused while
     * its own streams are healthy is not being refused for abuse.
     *
     * @param peerDest the destination that sent the SYN, null to allow the SYN
     * @param now current time in ms
     * @return true to refuse this peer's handshake for now
     * @since 0.9.72+
     */
    boolean inSynAckCooldown(Hash peerDest, long now) {
        if (peerDest == null || isLocalDestination(peerDest))
            return false;
        long[] record = _synAckFailures.get(peerDest);
        if (record == null)
            return false;
        Long ackedOn = _peerAckedOn.get(peerDest);
        if (proofOfLifeAlive(ackedOn == null ? 0L : ackedOn.longValue(), now,
                             getSynAckProofWindowMs())) {
            // The peer has acknowledged data on a live stream inside the window, so
            // the return path the cooldown prices is working. Drop the record and the
            // refusals it caused; the next give-up starts from one strike again.
            _synAckFailures.remove(peerDest, record);
            _synAckRefusals.remove(peerDest);
            _context.statManager().addRateData("stream.synAckCooldownProofOfLife", 1);
            if (_log.shouldDebug())
                _log.debug("Handshake cooldown lifted for [" + peerDest.toShortBase32() +
                           "] -> Streams acknowledged recently * Last ack: " +
                           DataHelper.formatDuration(now - ackedOn.longValue()));
            return false;
        }
        return synAckCooldownActive(record, now,
                                    destCooldownMs((int) record[1],
                                                   getSynAckCooldownMs(),
                                                   getSynAckCooldownMaxMs()));
    }

    /**
     * <p>How long an acknowledgement on a live stream keeps a destination out of the
     * handshake cooldown.
     * <p>One minute: the cooldown it overrides is 30s escalating to 2 minutes, so a
     * proof shorter than the window it replaces would let the gate re-arm on the next
     * SYN and the peer would oscillate. A peer whose streams are healthy acknowledges
     * every round trip, so one minute is many proofs for it and none at all for a
     * peer that has lost the path.
     *
     * @return ms, non-positive to stop honouring the proof
     * @since 0.9.72+
     */
    long getSynAckProofWindowMs() {
        return _context.getProperty("i2p.streaming.synAckProofWindowMs", SYN_ACK_PROOF_WINDOW_MS);
    }

    /**
     * <p>The window an acknowledgement on a live stream is honoured for, when no
     * property overrides it.
     *
     * @since 0.9.72+
     */
    static final long SYN_ACK_PROOF_WINDOW_MS = 60 * 1000L;

    /**
     * <p>Pure decision: does an acknowledgement this old still prove the peer can
     * carry our SYN-ACK back?
     *
     * @param ackedOnMs the clock reading of the peer's last acknowledgement, 0 when
     *                  it has never acknowledged one to this manager
     * @param now current time in ms
     * @param windowMs how long the proof stands, 0 or less to ignore it
     * @return true to let the peer's SYNs through
     * @since 0.9.72+
     */
    static boolean proofOfLifeAlive(long ackedOnMs, long now, long windowMs) {
        // A stamp ahead of the clock (a skew or a step) counts as proof: the way this
        // gate fails safe is by answering a SYN it need not have answered, not by
        // refusing one from a peer the clock says is acking in the future.
        return ackedOnMs > 0 && windowMs > 0 && now - ackedOnMs < windowMs;
    }

    /**
     * <p>Record that this destination acknowledged data on a stream it has with us.
     * <p>Called from the ack path of any connection, inbound or outbound, so the
     * proof keeps refreshing for as long as the stream is carrying data and not only
     * when a handshake completes - the handshakes are what the cooldown is refusing.
     *
     * @param peer the destination that acknowledged, ignored when null
     * @since 0.9.72+
     */
    void notePeerAcked(Hash peer) {
        if (peer != null) {
            _peerAckedOn.put(peer, _context.clock().now());
        }
    }

    /**
     * <p>Count one handshake refused to a peer whose last SYN-ACK went unanswered, and
     * hold the peer out outright once it is past the limit.
     * <p>The cooldown gate is not a punishment and never ends by itself: it refuses
     * each SYN as it arrives, and the peer's own retry cadence sets the pace. Over
     * 568 minutes one destination was refused 216 times and another 53, both at
     * roughly one SYN a second, and neither ever stopped being refused. A peer that
     * crosses the limit has been abusive for the whole window on that evidence, and
     * a ban is what ends the loop - it also drops the SYN earlier, so the refusals
     * stop being logged one at a time.
     *
     * @param peer the destination whose SYN was refused, null counts nothing
     * @param now current time in ms
     * @return the refusal count for the current window, 0 when nothing was counted
     * @since 0.9.72+
     */
    int noteSynAckRefusal(Hash peer, long now) {
        if (peer == null) {return 0;}
        long[] tally = _synAckRefusals.compute(peer,
                (k, cur) -> nextSynAckRefusal(cur, now, SYN_ACK_REFUSAL_WINDOW_MS));
        int refusals = (int) tally[0];
        if (!synAckAbuseCrosses(refusals, _synAckRefusalBan)) {return refusals;}
        _synAckRefusals.remove(peer);
        if (banPeer(peer, "handshake refused " + refusals + " times in " +
                          DataHelper.formatDuration(SYN_ACK_REFUSAL_WINDOW_MS),
                          now, SYN_ACK_ABUSE_BAN_MS, true)) {
            _context.statManager().addRateData("stream.synAckAbuseBanned", 1);
        }
        return refusals;
    }

    /**
     * <p>Give-ups a peer must accumulate before the handshake cooldown starts
     * refusing its SYNs.
     * <p>One unanswered SYN-ACK is a path problem, not a peer problem, and
     * refusing for it makes an outage we caused: 31 give-ups in a 54-minute
     * window were spread over 30 different peers, one each, and every one of
     * those peers had a LeaseSet we could reach and had just been sent data. A
     * peer that fails twice at the spacing {@link #recordFailure} requires to
     * count them as separate events is stuck on a dead return path or is
     * scanning us, and those are the peers the cooldown was priced for - one such
     * peer offered 52,323 handshakes to this router in that same window.
     *
     * @since 0.9.72+
     */
    static final int SYN_ACK_ARM_STRIKES = 2;

    /**
     * <p>How long the refusals that arm the outright handshake ban are counted over.
     * An hour, not the cooldown window: the cooldown is what makes refusing the
     * peer's SYNs cheap, and a peer still inside it an hour later has shown the
     * same behaviour for an hour.
     *
     * @since 0.9.72+
     */
    static final long SYN_ACK_REFUSAL_WINDOW_MS = 60 * 60 * 1000L;

    /**
     * <p>How long a peer past {@link #PROP_SYN_ACK_REFUSAL_BAN} is held out.
     * An hour: such a peer retries at about one SYN a second, so a five-minute
     * hold ends long before anything about its behaviour changes, and the ban
     * exists to end the loop rather than to pace it.
     *
     * @since 0.9.72+
     */
    static final long SYN_ACK_ABUSE_BAN_MS = 60 * 60 * 1000L;

    /**
     * <p>Pure decision: does this peer's record still hold it out of the handshake
     * business?
     * <p>Pure so the boundary can be pinned without a running connection manager:
     * the cooldown must cover the whole window the failure cost (16s measured) and
     * must expire on its own, or one bad path locks a peer out forever. A single
     * give-up does not arm it at all - see {@link #SYN_ACK_ARM_STRIKES}.
     *
     * @param record the peer's failure record, or null if it has never failed
     * @param now current time in ms
     * @param cooldownMs the window this record arms, 0 or less to allow the SYN
     * @return true while the cooldown still runs
     * @since 0.9.72+
     */
    static boolean synAckCooldownActive(long[] record, long now, long cooldownMs) {
        return record != null && record[1] >= SYN_ACK_ARM_STRIKES &&
               cooldownMs > 0 && now - record[0] < cooldownMs;
    }

    /**
     * <p>Pure decision: the refusal tally for a destination after one more handshake
     * is refused to it.
     * <p>The window restarts on the first refusal after it lapses, so a peer that
     * floods for an hour and then stops does not still carry yesterday's
     * count when it comes back.
     *
     * @param record the peer's {@code {count, window start}} tally, or null when it
     *               has not been refused in the current window
     * @param nowMs current time in ms
     * @param windowMs how long refusals are counted together
     * @return the tally to store, never null
     * @since 0.9.72+
     */
    static long[] nextSynAckRefusal(long[] record, long nowMs, long windowMs) {
        if (record == null || nowMs - record[1] >= windowMs) {return new long[] {1L, nowMs};}
        return new long[] {record[0] + 1, record[1]};
    }

    /**
     * <p>Pure decision: has this peer been refused often enough to be held out
     * outright rather than refused packet by packet?
     *
     * @param refusals refusals counted against it in the current window
     * @param limit the configured trigger, 0 or less to turn the gate off
     * @return true when the peer should be banned
     * @since 0.9.72+
     */
    static boolean synAckAbuseCrosses(int refusals, int limit) {
        return limit > 0 && refusals >= limit;
    }

    /**
     * <p>Drop handshake records older than any cooldown they could still arm.
     *
     * @param now current time in ms
     * @since 0.9.72+
     */
    private void trimSynAckFailures(long now) {
        long maxMs = getSynAckCooldownMaxMs();
        for (Iterator<Map.Entry<Hash, long[]>> it = _synAckFailures.entrySet().iterator();
             it.hasNext(); ) {
            if (failureRecordExpired(it.next().getValue()[0], now, maxMs))
                it.remove();
        }
        // A refusal tally whose window has passed can arm nothing, so the map is
        // kept to the peers still inside a window.
        for (Iterator<Map.Entry<Hash, long[]>> it = _synAckRefusals.entrySet().iterator();
             it.hasNext(); ) {
            if (now - it.next().getValue()[1] >= SYN_ACK_REFUSAL_WINDOW_MS)
                it.remove();
        }
        // A proof older than the window proves nothing, and a peer that has gone
        // away entirely stops refreshing it, so the map stays bounded by the same
        // sweep as the records it overrides.
        long proofMs = getSynAckProofWindowMs();
        for (Iterator<Map.Entry<Hash, Long>> it = _peerAckedOn.entrySet().iterator();
             it.hasNext(); ) {
            if (!proofOfLifeAlive(it.next().getValue().longValue(), now, proofMs))
                it.remove();
        }
    }

    /**
     * <p>How long a destination the tunnel filter blocks is told to wait before it
     * may retry. The filter is configuration, so a change takes effect well
     * before this expires; and it is far short of {@link #MAX_TIME}, which means
     * "do not come back" and is what the blacklist refusals use.
     *
     * @since 0.9.72+
     */
    static final int FILTER_RETRY_AFTER_S = 3600;

    /**
     * <p>The refusal handed to a destination the tunnel filter blocks. Kept as a
     * helper so the retry-after and the wording are stated once and can be
     * pinned without a SYN and a running connection manager.
     *
     * @return the refusal, never null, logged on every occurrence until the
     *         autoban that accompanies it expires
     * @since 0.9.72+
     */
    static Reason tunnelFilterRefusal() {
        return new Reason("Destination blocked by Tunnel Filter",
                          FILTER_RETRY_AFTER_S);
    }

    /**
     * <p>Encapsulates a connection rejection reason with an optional
     * Retry-After duration in seconds.
     *
     * @since 0.9.49
     */
    static class Reason {
        /** <p>The refusal message to log. */
        private final String txt;
        /** <p>How long the peer is told to wait before retrying, in seconds. */
        private final int seconds;
        /** <p>True to keep the refusal out of the logs. */
        private final boolean silent;

        /**
         * <p>Record a rejection reason that logs at WARN on every occurrence.
         *
         * @param text text recorded as the reason and returned by {@link #toString()}
         * @param secs seconds for the Retry-After header
         */
        public Reason(String text, int secs) {
            txt = text; seconds = secs; silent = false;
        }

        /**
         * <p>Record a rejection reason, optionally suppressing its WARN log.
         *
         * @param text text recorded as the reason and returned by toString()
         * @param secs seconds for the Retry-After header
         * @param silentFlags if true, suppress the per-rejection WARN log. Used for
         *                    repeated rejections of an already-temp-banned dest so a hammering
         *                    peer doesn't spam the log on every SYN.
         */
        public Reason(String text, int secs, boolean silentFlags) {
            txt = text; seconds = secs; silent = silentFlags;
        }

        /**
         * <p>Text description of the reason.
         */
        @Override
        public String toString() { return txt; }

        /**
         * <p>Seconds for the Retry-After header.
         * @return the Retry-After delay in seconds, 0 for none
         */
        public int getSeconds() { return seconds; }

        /**
         * <p>Whether per-rejection logging should be suppressed.
         * @return true to skip the WARN log for this rejection
         */
        public boolean isSilent() { return silent; }
    }

    /** <p>Largest ban length accepted, effectively forever. */
    private static final int MAX_TIME = 9999999;


    /**
     * <p>Check if a connection should be rejected based on blacklists,
     * access lists, throttling, and the connection filter.
     *
     * @param syn the incoming SYN packet
     * @return a Reason with seconds for Retry-After header; MAX_TIME for
     *         drop, 0 if unknown; or null if not rejected
     */
    private Reason shouldRejectConnection(Packet syn) {
        // unfortunately we don't have access to the router client manager here,
        // so we can't whitelist local access
        Destination from = syn.getOptionalFrom();
        if (from == null)
            return new Reason("null", MAX_TIME);
        Hash h = from.calculateHash();

        // As of 0.9.9, run the blacklist checks BEFORE the port counters,
        // so blacklisted dests will not increment the counters and
        // possibly trigger total-counter blocks for others.

        // Temp autoban first, so a banned dest dumps all SYNs before they
        // consume its per-dest budget or the per-peer throttlers below.
        // Reason is reported once at ban time; per-rejection logging is silent so
        // a hammering dest doesn't spam WARN on every SYN.
        if (isTempBanned(h, _context.clock().now())) {
            String why = tempBanReason(h);
            String txt = "Temp banned (" + getTempBanMinutes() + " min)" +
                         (why != null ? " - " + why : "");
            return new Reason(txt, MAX_TIME, true);
        }

        // if the sig is absent or bad it will be caught later (in CPH)
        String hashes = _context.getProperty(PROP_BLACKLIST, "");
        if (!currentBlacklist.equals(hashes)) {
            // rebuild _globalBlacklist when property changes
            synchronized(_globalBlacklist) {
                if (!hashes.isEmpty()) {
                    Set<Hash> newSet = new HashSet<>();
                    StringTokenizer tok = new StringTokenizer(hashes, ",; ");
                    while (tok.hasMoreTokens()) {
                        String hashstr = tok.nextToken();
                        Hash hh = ConvertToHash.getHash(hashstr);
                        if (hh != null)
                            newSet.add(hh);
                        else
                            _log.error("Bad blacklist entry: " + hashstr);
                    }
                    _globalBlacklist.addAll(newSet);
                    _globalBlacklist.retainAll(newSet);
                    currentBlacklist = hashes;
                } else {
                    _globalBlacklist.clear();
                    currentBlacklist = "";
                }
            }
        }
        if (!hashes.isEmpty() && _globalBlacklist.contains(h))
            return new Reason("Blacklisted globally", MAX_TIME);

        if (_defaultOptions.isAccessListEnabled() &&
            !_defaultOptions.getAccessList().contains(h))
            return new Reason("not whitelisted", MAX_TIME);
        if (_defaultOptions.isBlacklistEnabled() &&
            _defaultOptions.getBlacklist().contains(h))
            return new Reason("blacklisted", MAX_TIME);

        if (_dayThrottler != null && _dayThrottler.shouldThrottle(h)) {
            _context.statManager().addRateData("stream.con.throttledDay", 1);
            banPeer(h, "exceeded max " + _defaultOptions.getMaxConnsPerDay() + " conns/day",
                    _context.clock().now(), false);
            if (_defaultOptions.getMaxConnsPerDay() <= 0)
                return new Reason("Total daily limit of " + _defaultOptions.getMaxTotalConnsPerDay() +
                        " connections reached", 86400);
            else if (_defaultOptions.getMaxTotalConnsPerDay() <= 0)
                return new Reason("Per-peer daily limit of " + _defaultOptions.getMaxConnsPerDay() +
                        " connections reached", 86400);
            else
                return new Reason("Per-peer limit of " + _defaultOptions.getMaxConnsPerDay() +
                        " or total daily limit of " + _defaultOptions.getMaxTotalConnsPerDay() +
                        " connections reached", 86400);
        }
        if (_hourThrottler != null && _hourThrottler.shouldThrottle(h)) {
            _context.statManager().addRateData("stream.con.throttledHour", 1);
            banPeer(h, "exceeded max " + _defaultOptions.getMaxConnsPerHour() + " conns/hour",
                    _context.clock().now(), false);
            if (_defaultOptions.getMaxConnsPerHour() <= 0)
                return new Reason("total hourly limit of " + _defaultOptions.getMaxTotalConnsPerHour() +
                        " reached", 3600);
            else if (_defaultOptions.getMaxTotalConnsPerHour() <= 0)
                return new Reason("Per-peer hourly limit of " + _defaultOptions.getMaxConnsPerHour() +
                        " connections", 3600);
            else
                return new Reason("Per-peer hourly limit of " + _defaultOptions.getMaxConnsPerHour() +
                        " or total hourly limit of " + _defaultOptions.getMaxTotalConnsPerHour() +
                        " connections reached", 3600);
        }
        if (_minuteThrottler != null && _minuteThrottler.shouldThrottle(h)) {
            _context.statManager().addRateData("stream.con.throttledMinute", 1);
            banPeer(h, "exceeded max " + _defaultOptions.getMaxConnsPerMinute() + " conns/min",
                    _context.clock().now(), false);
            if (_defaultOptions.getMaxConnsPerMinute() <= 0)
                return new Reason("Total limit of " + _defaultOptions.getMaxTotalConnsPerMinute() +
                        " connections per minute reached", 60);
            else if (_defaultOptions.getMaxTotalConnsPerMinute() <= 0)
                return new Reason("Per-peer limit of " + _defaultOptions.getMaxConnsPerMinute() +
                        " connections per minute reached", 60);
            else
                return new Reason("Per-peer limit of " + _defaultOptions.getMaxConnsPerMinute() +
                        " connections per minute or total limit of " + _defaultOptions.getMaxTotalConnsPerMinute() +
                        " connections per minute reached", 60);
        }

        if (!_connectionFilter.allowDestination(from)) {
            // The only refusal here that carried neither a wait nor a ban: 0
            // seconds means "omit the header", so the peer was told to retry at
            // once and every attempt cost a full SYN handshake, a reject
            // response and a log line - 11,745 of them from two destinations in
            // 133 minutes. Ban it as the per-minute throttler above does, so the
            // next SYN takes the silent temp-ban branch.
            banPeer(h, "blocked by Tunnel Filter", _context.clock().now(), true);
            return tunnelFilterRefusal();
        }

        return null;
    }


    /**
     * <p>Message handler for this manager.
     * @return the message handler
     */
    public MessageHandler getMessageHandler() { return _messageHandler; }
    /**
     * <p>Packet handler for this manager.
     * @return the packet handler
     */
    public PacketHandler getPacketHandler() { return _packetHandler; }

    /**
     * <p>This is the primary session only.
     *
     * @return the primary session passed to the constructor, not a subsession
     */
    public I2PSession getSession() { return _session; }

    /**
     * <p>Update opts from share.
     * @param con the connection whose options are being refreshed
     */
    public void updateOptsFromShare(Connection con) { _tcbShare.updateOptsFromShare(con); }
    /**
     * <p>Update share opts.
     * @param con the connection whose options are being refreshed
     */
    public void updateShareOpts(Connection con) { _tcbShare.updateShareOpts(con); }
    /**
     * <p>Connection handler for this manager.
     * @return the handler running the connection state machines
     */
    public ConnectionHandler getConnectionHandler() { return _connectionHandler; }
    /**
     * <p>Outbound packet queue.
     * @return the queue of packets waiting to be sent
     */
    public PacketQueue getPacketQueue() { return _outboundQueue; }
    /**
     * <p>Do we respond to pings that aren't on an existing connection?
     *
     * @return true if we answer pings
     */
    public boolean answerPings() { return _defaultOptions.getAnswerPings(); }

    /**
     * <p>Drop every connection, sending a RESET instead of a CLOSE handshake.
     * This will not close the ServerSocket.
     * This will not kill the timer threads.
     * <p>
     * CAN continue to use the manager.
     */
    public void disconnectAllHard() {
        // Write side of the admission barrier: every reserve→bind span in
        // connect()/receiveConnection() holds the read lock, so acquiring the
        // write lock here first waits for in-flight admissions to finish binding
        // their tokens; once held, no new admission can start, and the loop
        // below can disconnect, unlink, and release each stream's slot as one
        // atomic step against admission. Without the barrier an admission could
        // re-reserve from the ledger mid-loop and bind a token over counts the
        // clear below is about to erase — that stream's later teardown would
        // then decrement a slot it never took.
        _admissionLock.writeLock().lock();
        try {
            for (Iterator<Connection> iter = _connectionByInboundId.values().iterator(); iter.hasNext(); ) {
                Connection con = iter.next();
                con.setDisconnectCause("Connection manager shutting down");
                con.disconnect(false, false);
                iter.remove();
                // disconnect(false, false) never reaches removeConnection(), so this
                // is the only place a hard-killed stream gives its budget slot back.
                // Token lookup only: a token exists for exactly the connections in
                // this table, so this can neither miss nor double-count. Claimed on
                // the connection first, so a teardown racing this loop cannot have
                // the slot released a second time.
                releaseConnectionReservation(con);
                // removeFromConMgr=false defers disconnectComplete() to the caller
                // and nothing else was finishing the job: the socket, its streams
                // and its lifetime stats were left dangling for every hard kill.
                // Idempotent (one-shot CAS) and safe under the write lock; the
                // second releaseConnectionReservation() inside is a claim no-op.
                con.disconnectComplete();
            }
            // Every connection above has released its own slot; whatever the
            // ledger still holds is either a bound-but-orphaned token or a leak
            // from a stream that failed before its ID was published. With no
            // connections left there is no budget to preserve, so drop it all.
            _streamReservations.clear();
            _streamShrinkCandidates.clear();
            _streamsByDest.clear();
            synchronized(_recentlyClosed) {
                _recentlyClosed.clear();
            }
            _pendingPings.clear();
        } finally {
            _admissionLock.writeLock().unlock();
        }
        synchronized (_cooldownLock) {
            _cooldownLock.notifyAll();
        }
        // Timer threads are shared via ctx.simpleTimer2() — no per-pool threads to stop.
    }

    /**
     * <p>Kill all connections and the timers.
     * Don't bother sending close packets.
     * As of 0.9.17, this will close the ServerSocket, killing one thread in accept().
     * <p>
     * CANNOT continue to use the manager or restart.
     *
     * @since 0.9.7
     */
    public void shutdown() {
        // Stop the sweeper FIRST: it re-arms itself from inside timeReached(),
        // so letting it fire while the maps below are torn down risks a sweep
        // against a half-dead manager, and one fired after cancel() would
        // outlive this manager entirely. stop() both cancels and blocks
        // re-arming, unlike a bare cancel() from here.
        BanExpiry sweeper = _banExpiry;
        if (sweeper != null)
            sweeper.stop();
        disconnectAllHard();
        _destFailures.clear();
        _localDests.remove(_myDestHash);
        int protocol = I2PSession.PROTO_STREAMING;
        _session.removeListener(protocol, _defaultOptions.getLocalPort());
        _tcbShare.stop();
        _timer.stop();
        _outboundQueue.close();
        _connectionHandler.setActive(false);
        _packetHandler.shutdownDispatcher();
    }

    /**
     * <p>Wrapper for a pooled connection with metadata.
     * @since 0.9.71+
     */
    private static class PooledConnection {
        /** <p>The pooled connection. */
        final Connection connection;
        /** <p>When the connection entered the pool. */
        final long pooledAt;
        /** <p>When the connection was last used. */
        final AtomicLong lastUsed;

        /**
         * <p>Puts one connection in the pool.
         *
         * @param con the connection to pool
         * @param now the current time
         */
        PooledConnection(Connection con, long now) {
            this.connection = con;
            this.pooledAt = now;
            this.lastUsed = new AtomicLong(now);
        }

        /**
         * <p>Whether the pooled connection has exceeded max idle time.
         *
         * @param maxIdleMs the most time a connection may sit idle, in milliseconds
         * @param now the current time
         * @return true when idle past the maximum
         */
        boolean isStale(long maxIdleMs, long now) {
            return now - lastUsed.get() > maxIdleMs;
        }

        /**
         * <p>Update the last-used timestamp.
         *
         * @param now the time to record
         */
        void touch(long now) {
            lastUsed.set(now);
        }
    }

    /**
     * <p>Try to acquire a pooled connection for the given destination.
     * Returns a valid connection or null if none available.
     *
     * @param peer the destination whose pool bucket is polled, non-null
     * @return an established, healthy pooled connection, or null if the bucket
     *         is empty or every entry was stale or unhealthy
     */
    private Connection acquireFromPool(Destination peer) {
        Hash destHash = peer.calculateHash();
        ConcurrentLinkedDeque<PooledConnection> pool = _streamPools.get(destHash);
        if (pool == null || pool.isEmpty()) {
            return null;
        }

        long now = _context.clock().now();
        long maxIdle = getPoolMaxIdleMs();
        PooledConnection pc;

        while ((pc = pool.pollFirst()) != null) {
            // Evict stale entries
            if (pc.isStale(maxIdle, now)) {
                if (_log.shouldDebug()) {
                    _log.debug("Evicting stale pooled connection to [" + destHash.toShortBase32() + "]");
                }
                pc.connection.setDisconnectCause("Pooled stream idle too long");
                pc.connection.disconnect(false, false);
                continue;
            }
            // Validate: connection must be established and healthy
            if (pc.connection.getIsConnected() && pc.connection.getConnectionError() == null) {
                pc.touch(now);
                if (_log.shouldDebug()) {
                    _log.debug("Reusing pooled connection to [" + destHash.toShortBase32() + "]" +
                               " (idle " + (now - pc.pooledAt) + "ms)");
                }
                return pc.connection;
            } else {
                // Unhealthy, discard
                pc.connection.disconnect(false, false);
            }
        }
        return null;
    }

    /**
     * <p>Return a connection to the pool if healthy.
     * Called from {@link #removeConnection(Connection)}.
     *
     * @param con the connection being retired; skipped unless it is
     *            established, healthy and has clean streams, null is ignored
     */
    private void returnToPool(Connection con) {
        if (!isPoolEnabled())
            return;
        if (con == null || con.getRemotePeer() == null) {
            return;
        }
        // Only pool established, healthy connections
        if (!con.getIsConnected() || con.getConnectionError() != null) {
            return;
        }
        // Check if input/output streams are clean
        if (con.getInputStream().isLocallyClosed() || con.getOutputStream().getClosed()) {
            return;
        }

        Hash destHash = con.getRemotePeer().calculateHash();
        ConcurrentLinkedDeque<PooledConnection> pool = _streamPools.computeIfAbsent(destHash,
            k -> new ConcurrentLinkedDeque<>());

        // Enforce per-destination limit. Exactly one connection is added per call,
        // so evicting at most one oldest entry preserves the bound. ConcurrentLinkedDeque
        // .size() is O(n), so a while-loop over it was O(n^2); a single check keeps it O(1).
        int maxPerDest = getPoolMaxPerDestination();
        if (pool.size() >= maxPerDest) {
            PooledConnection oldest = pool.pollFirst();
            if (oldest != null) {
                oldest.connection.setDisconnectCause("Stream pool limit for the destination reached");
                oldest.connection.disconnect(false, false);
            }
        }

        PooledConnection pc = new PooledConnection(con, _context.clock().now());
        pool.addLast(pc);

        if (_log.shouldDebug()) {
            _log.debug("Pooled connection to [" + destHash.toShortBase32() + "]" +
                       " (pool size: " + pool.size() + ")");
        }
    }

    /**
     * <p>Periodic pool cleanup — evicts stale connections, then drops the buckets
     * they leave behind. Without the second step the {@link #_streamPools} key
     * set grows with every destination the manager has ever pooled a stream to:
     * an emptied deque is still a map entry, and a destination that is never
     * requested again is never drained by {@link #acquireFromPool}.
     */
    void cleanupPool() {
        long now = _context.clock().now();
        long maxIdle = getPoolMaxIdleMs();
        for (Map.Entry<Hash, ConcurrentLinkedDeque<PooledConnection>> entry : _streamPools.entrySet()) {
            ConcurrentLinkedDeque<PooledConnection> pool = entry.getValue();
            PooledConnection pc;
            while ((pc = pool.peekFirst()) != null && pc.isStale(maxIdle, now)) {
                pool.pollFirst();
                pc.connection.setDisconnectCause("Pooled stream idle too long");
                pc.connection.disconnect(false, false);
            }
        }
        pruneEmptyPoolBuckets(_streamPools);
    }

    /**
     * <p>Remove destination buckets whose connection deque has gone empty, so a
     * destination that is no longer contacted does not keep a (now-empty) pool
     * entry alive forever. {@link #returnToPool} recreates a bucket on demand via
     * {@code computeIfAbsent}, so dropping an empty one is safe. Weakly-consistent
     * iteration, so it never blocks a concurrent pool acquire/return. Generic over
     * the value type so the prune is testable without constructing a
     * {@code PooledConnection}.
     *
     * @param pools the per-destination pool map to prune in place
     * @return the number of empty buckets removed
     * @since 0.9.71+
     */
    static int pruneEmptyPoolBuckets(Map<Hash, ? extends Collection<?>> pools) {
        int before = pools.size();
        pools.entrySet().removeIf(e -> e.getValue().isEmpty());
        return before - pools.size();
    }
    /**
     * <p>Register outbound id.
     *
     * @param con the connection whose send stream ID is bound to it, ignored when &lt;= 0
     */
    void registerOutboundId(Connection con) {
        long sendId = con.getSendStreamId();
        if (sendId > 0)
            _connectionByOutboundId.put(sendId, con);
    }

    /**
     * <p>Remove a connection from the manager.
     *
     * @param con Connection to drop.
     */
    public void removeConnection(Connection con) {

        // Unlink the dispatch tables before the pooled-connection handover: a
        // pooled connection gets fresh stream IDs on reuse, and if it stayed
        // reachable by the old ones a late packet would route into a foreign
        // logical connection. returnToPool() runs after the unlink.
        Long rcvID = Long.valueOf(con.getReceiveStreamId());
        synchronized(_recentlyClosed) {
            _recentlyClosed.put(rcvID, DUMMY);
        }

        // Two-arg removes: if this id was already recycled, a stale entry must
        // not unlink the live connection that now owns it.
        boolean removed = _connectionByInboundId.remove(rcvID, con);
        // Token lookup first: the reservation records the dest that was
        // actually charged at admission, so teardown neither misses nor
        // mis-attributes the slot (and never has to recompute the peer hash).
        // Claim-guarded on the connection, so a disconnectAllHard() sweep that
        // raced this teardown cannot have the slot released twice.
        releaseConnectionReservation(con);
        long sendId = con.getSendStreamId();
        if (sendId > 0)
            _connectionByOutboundId.remove(Long.valueOf(sendId), con);

        // Attempt to return to pool after removing from the dispatch tables
        returnToPool(con);

        if (_log.shouldDebug())
            _log.debug("Removing a connection " + con.shortLabel() + " -> Removed: " + removed
                       + " * Remaining connections: " + _connectionByInboundId.size());
        if (!removed && _log.shouldDebug()) {
            // Not the map itself. On a busy host the dispatch table runs into the
            // low thousands, and values() is a multi-line dump of every one of
            // them - measured at 646 KB per teardown, 22 teardowns a second, which
            // rotated an 8 x 100 MB log ring every 30 seconds and buried the
            // finding it was meant to explain. The ids and the count are what a
            // reader can act on: the entry is either already gone or now owned by
            // a different connection.
            _log.debug("Failed to unlink a connection -> Stream ID already unlinked"
                       + "\n* Stream ID: " + rcvID + "/" + sendId
                       + " * Connections: " + _connectionByInboundId.size());
        }
    }

    /**
     * <p>Pure decision: the retransmitted share of one stream's traffic, in
     * per-mille.
     * <p>The denominator is the transmissions the stream made - the messages it
     * sent plus the retransmissions among them - not the distinct messages alone.
     * Dividing repeats by originals gives "retransmissions per message", a number
     * that legitimately passes 1,000 and is a share of nothing: this router's
     * closing streams made 1,377 retransmissions among 2,412 messages, 570 per
     * mille on that formula, and the tuning page - averaging those per-connection
     * readings over closings - showed 78.3 % of traffic retransmitted when the
     * share of transmissions was 36.3 %. The Tuner's fallback tier had to clamp
     * the value at 1,000 to use it as a rate at all. The byte ratio beside this
     * one has always divided by all transmissions, so the two are now the same
     * quantity, one counted in messages and one in bytes.
     * <p>Both counters are conservative by construction: {@code PacketQueue} counts
     * a transmission as a duplicate only from the third one on, so a packet resent
     * exactly once is in neither side of the ratio.
     *
     * @param messagesSent distinct messages the stream sent, &gt;= 0
     * @param dupMessages transmissions that were retransmissions, &gt;= 0
     * @return retransmitted share in per-mille, 0 when the stream sent nothing
     * @since 0.9.72+
     */
    static long retransmitRatioPerMille(long messagesSent, long dupMessages) {
        long total = messagesSent + dupMessages;
        if (total <= 0) {return 0;}
        return 1000L * dupMessages / total;
    }

    /**
     * <p>Publish a closing connection's lifetime counters. Called once per stream
     * from {@link net.i2p.client.streaming.impl.Connection#disconnectComplete}, which is the single funnel every
     * teardown goes through — deliberately not gated on whether the dispatch
     * table still held the connection. A hard-killed or already-unlinked stream
     * would otherwise silently lose every lifetime stat, and with them the
     * retransmission ratios the Tuner reads for its loss decisions.
     * <p>RTT and send-window are the exception: they are only published once a
     * real sample exists, since a connection killed during connect holds class
     * defaults rather than observations.
     *
     * @param con Connection that is done; never null
     * @since 0.9.71+
     */
    void publishLifetimeStats(Connection con) {
        _context.statManager().addRateData("stream.con.lifetimeMessagesSent", 1+con.getLastSendId(), con.getLifetime());
        // Static-scan "stream may not be closed": false positive. The
        // MessageInputStream is owned by Connection and is signalled closed
        // via streamErrorOccurred() + _receiver.destroy() in
        // Connection.disconnectComplete(), which always runs before this.
        // Nothing here acquires the stream.
        MessageInputStream stream = con.getInputStream();
        long rcvd = 1 + stream.getHighestBlockId();
        long[] nacks = stream.getNacks();
        if (nacks != null)
            rcvd -= nacks.length;
        _context.statManager().addRateData("stream.con.lifetimeMessagesReceived", rcvd, con.getLifetime());
        _context.statManager().addRateData("stream.con.lifetimeBytesSent", con.getLifetimeBytesSent(), con.getLifetime());
        _context.statManager().addRateData("stream.con.lifetimeBytesReceived", con.getLifetimeBytesReceived(), con.getLifetime());
        _context.statManager().addRateData("stream.con.lifetimeDupMessagesSent", con.getLifetimeDupMessagesSent(), con.getLifetime());
        // Absolute resend volume, not a ratio. stream.rtxRatioBytes records
        // 1000*dupBytes/bytesSent per close, so its mean is a mean of per-stream
        // ratios and cannot be divided into anything to recover a message size.
        // The byte and message counts are recorded at the same close event on the
        // same periods, so their window means divide into a size.
        _context.statManager().addRateData("stream.con.lifetimeDupBytesSent", con.getLifetimeDupBytesSent(), con.getLifetime());
        _context.statManager().addRateData("stream.con.lifetimeDupMessagesReceived", con.getLifetimeDupMessagesReceived(), con.getLifetime());
        // Retransmission share of this stream's traffic, in per-mille - a path-loss
        // signal independent of message size, unlike sendDuplicateSize (bytes).
        long msgsSent = 1 + con.getLastSendId();
        if (msgsSent > 0) {
            _context.statManager().addRateData("stream.rtxRatio",
                                               retransmitRatioPerMille(msgsSent,
                                                                       con.getLifetimeDupMessagesSent()),
                                               con.getLifetime());
        }
        // Byte-weighted view of the same share: retransmitted bytes over all bytes
        // sent, so a connection carrying many small messages cannot move it.
        long bytesSent = con.getLifetimeBytesSent();
        if (bytesSent > 0) {
            long rtxBytesPerMille = 1000L * con.getLifetimeDupBytesSent() / bytesSent;
            _context.statManager().addRateData("stream.rtxRatioBytes", rtxBytesPerMille, con.getLifetime());
        }
        // RTT and send-window are only meaningful once a sample exists. A
        // connection killed during connect still reports the ConnectionOptions
        // defaults (DEFAULT_INITIAL_RTT, initialWindowSize), and publishing
        // those as observations would drag every lifetime aggregate toward the
        // floor once per hard kill. The counters above are genuine zeros and
        // stay: a stream that moved nothing is worth recording.
        if (con.getOptions().isRTTEstablished()) {
            _context.statManager().addRateData("stream.con.lifetimeRTT", con.getOptions().getRTT(), con.getLifetime());
            _context.statManager().addRateData("stream.con.lifetimeSendWindowSize", con.getOptions().getWindowSize(), con.getLifetime());
            // The window in messages says nothing about the pipe it was filling:
            // the same 512-message window is 885 KB at the negotiated 1730 B and
            // 256 KB at the 512 B floor. These three are the byte view of the same
            // stream - the largest window it held, the message size it held it at,
            // and the product - so a ceiling can be compared with a bandwidth
            // without guessing the message size. A stream that never saw an ACK
            // sample has no peak and publishes no peak or product; the message
            // size it negotiated is a fact either way.
            int peakMsgs = con.getWindowPeakMsgs();
            int mtuBytes = con.getOptions().getMaxMessageSize();
            long inFlightBytes = Connection.bytesInFlight(peakMsgs, mtuBytes);
            if (peakMsgs > 0) {
                _context.statManager().addRateData("stream.con.lifetimePeakWindowMsgs", peakMsgs, con.getLifetime());
            }
            if (inFlightBytes > 0) {
                _context.statManager().addRateData("stream.con.lifetimeBytesInFlight", inFlightBytes, con.getLifetime());
            }
            _context.statManager().addRateData("stream.con.lifetimeMaxMessageSize", mtuBytes, con.getLifetime());
        }
        if (I2PSocketManagerFull.pcapWriter != null)
            I2PSocketManagerFull.pcapWriter.flush();
    }

    /**
     * <p>Connections currently managed.
     * @return set of Connection objects
     */
    public Set<Connection> listConnections() {
            return new HashSet<>(_connectionByInboundId.values());
    }

    /**
     * <p>Ping the destination and wait for a pong.
     *
     * @param peer the resolved destination to ping
     * @param timeoutMs greater than zero
     * @return true if pong received
     */
    public boolean ping(Destination peer, long timeoutMs) {
        return ping(peer, 0, 0, timeoutMs, true, null);
    }

    /**
     * <p>Ping the destination and wait for a pong.
     *
     * @param peer the resolved destination to ping
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @return true if pong received
     * @since 0.9.12 added port args
     */
    public boolean ping(Destination peer, int fromPort, int toPort, long timeoutMs) {
        return ping(peer, fromPort, toPort, timeoutMs, true, null);
    }

    /**
     * <p>Ping the destination, optionally waiting for a pong.
     *
     * @param peer the resolved destination to ping
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @param blocking true to block until pong
     * @return true if blocking and pong received
     * @since 0.9.12 added port args
     */
    public boolean ping(Destination peer, int fromPort, int toPort, long timeoutMs, boolean blocking) {
        return ping(peer, fromPort, toPort, timeoutMs, blocking, null);
    }

    /**
     * <p>Ping the destination, optionally waiting for a pong.
     *
     * @param peer the resolved destination to ping
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @param blocking true to block until pong
     * @param notifier may be null
     * @return true if blocking and pong received
     * @since 0.9.12 added port args
     */
    public boolean ping(Destination peer, int fromPort, int toPort, long timeoutMs,
                        boolean blocking, PingNotifier notifier) {
        PingRequest req = new PingRequest(notifier);
        long id = assignPingId(req);
        PacketLocal packet = new PacketLocal(_context, peer, _session);
        packet.setSendStreamId(id);
        packet.setFlag(Packet.FLAG_ECHO |
                       Packet.FLAG_NO_ACK |
                       Packet.FLAG_SIGNATURE_INCLUDED);
        packet.setOptionalFrom();
        packet.setLocalPort(fromPort);
        packet.setRemotePort(toPort);
        if (timeoutMs > getMaxPingTimeout())
            timeoutMs = getMaxPingTimeout();
        if (_log.shouldInfo()) {
            _log.info(pingRow(peer.calculateHash(), toPort, fromPort, timeoutMs, blocking, -1, false));
        }

        _outboundQueue.enqueue(packet);
        packet.releasePayload();

        if (blocking) {
            synchronized (req) {
                if (!req.pongReceived())
                    try { req.wait(timeoutMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            }
            _pendingPings.remove(id);
        } else {
            PingFailed pf = new PingFailed(id, notifier);
            pf.schedule(timeoutMs);
        }

        return req.pongReceived();
    }

    /**
     * <p>Ping the destination with a payload and wait for the pong.
     *
     * @param peer the resolved destination to ping
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @param payload non-null, include in packet, up to 32 bytes may be returned in pong
     *                not copied, do not modify
     * @return the payload received in the pong, zero-length if none, null on failure or timeout
     * @since 0.9.18
     */
    public byte[] ping(Destination peer, int fromPort, int toPort, long timeoutMs,
                        byte[] payload) {
        PingRequest req = new PingRequest(null);
        long id = assignPingId(req);
        PacketLocal packet = new PacketLocal(_context, peer, _session);
        packet.setSendStreamId(id);
        packet.setFlag(Packet.FLAG_ECHO |
                       Packet.FLAG_NO_ACK |
                       Packet.FLAG_SIGNATURE_INCLUDED);
        packet.setOptionalFrom();
        packet.setLocalPort(fromPort);
        packet.setRemotePort(toPort);
        // Byte array.
        packet.setPayload(new ByteArray(payload));
        if (timeoutMs > getMaxPingTimeout())
            timeoutMs = getMaxPingTimeout();
        if (_log.shouldInfo()) {
            _log.info(pingRow(peer.calculateHash(), toPort, fromPort, timeoutMs, true, payload.length, false));
        }

        _outboundQueue.enqueue(packet);
        packet.releasePayload();

        synchronized (req) {
            if (!req.pongReceived())
                try { req.wait(timeoutMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
        }
        _pendingPings.remove(id);

        boolean ok = req.pongReceived();
        if (!ok)
            return null;
        return pongPayload(req.getPayload());
    }

    /**
     * <p>Ping the destination through a specific subsession, waiting for the pong.
     *
     * @param peer the resolved destination to ping
     * @param session the subsession to use (must not be null)
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @return true if pong received
     * @since 0.9.71+
     */
    public boolean ping(Destination peer, I2PSession session, int fromPort, int toPort, long timeoutMs) {
        return ping(peer, session, fromPort, toPort, timeoutMs, true);
    }

    /**
     * <p>Ping the destination through a specific subsession, optionally blocking.
     *
     * @param peer the resolved destination to ping
     * @param session the subsession to use (must not be null)
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @param blocking true to block until pong
     * @return true if blocking and pong received
     * @since 0.9.71+
     */
    public boolean ping(Destination peer, I2PSession session, int fromPort, int toPort, long timeoutMs, boolean blocking) {
        PingRequest req = new PingRequest(null);
        long id = assignPingId(req);
        PacketLocal packet = new PacketLocal(_context, peer, session);
        packet.setSendStreamId(id);
        packet.setFlag(Packet.FLAG_ECHO |
                        Packet.FLAG_NO_ACK |
                        Packet.FLAG_SIGNATURE_INCLUDED);
        packet.setOptionalFrom();
        packet.setLocalPort(fromPort);
        packet.setRemotePort(toPort);
        if (timeoutMs > getMaxPingTimeout())
            timeoutMs = getMaxPingTimeout();
        if (_log.shouldInfo()) {
            _log.info(pingRow(peer.calculateHash(), toPort, fromPort, timeoutMs, blocking, -1, true));
        }

        _outboundQueue.enqueue(packet);
        packet.releasePayload();

        if (blocking) {
            synchronized (req) {
                if (!req.pongReceived())
                    try { req.wait(timeoutMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            }
            _pendingPings.remove(id);
        } else {
            PingFailed pf = new PingFailed(id, null);
            pf.schedule(timeoutMs);
        }

        return req.pongReceived();
    }

    /**
     * <p>Ping the destination with a payload through a specific subsession.
     *
     * @param peer the resolved destination to ping
     * @param session the subsession to use (must not be null)
     * @param fromPort the source port
     * @param toPort the destination port
     * @param timeoutMs greater than zero
     * @param payload non-null, include in packet, up to 32 bytes may be returned in pong
     * @return the payload received in the pong, zero-length if none, null on failure or timeout
     * @since 0.9.71+
     */
    public byte[] ping(Destination peer, I2PSession session, int fromPort, int toPort, long timeoutMs, byte[] payload) {
        PingRequest req = new PingRequest(null);
        long id = assignPingId(req);
        PacketLocal packet = new PacketLocal(_context, peer, session);
        packet.setSendStreamId(id);
        packet.setFlag(Packet.FLAG_ECHO |
                        Packet.FLAG_NO_ACK |
                        Packet.FLAG_SIGNATURE_INCLUDED);
        packet.setOptionalFrom();
        packet.setLocalPort(fromPort);
        packet.setRemotePort(toPort);
        // Byte array.
        packet.setPayload(new ByteArray(payload));
        if (timeoutMs > getMaxPingTimeout())
            timeoutMs = getMaxPingTimeout();
        if (_log.shouldInfo()) {
            _log.info(pingRow(peer.calculateHash(), toPort, fromPort, timeoutMs, true, payload.length, true));
        }

        _outboundQueue.enqueue(packet);
        packet.releasePayload();

        synchronized (req) {
            if (!req.pongReceived())
                try { req.wait(timeoutMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
        }
        _pendingPings.remove(id);

        boolean ok = req.pongReceived();
        if (!ok)
            return null;
        return pongPayload(req.getPayload());
    }

    /**
     * <p>Copies a pong's payload out of the buffer it arrived in. Both ping
     * overloads hand the caller the same private copy, because the received
     * payload is a pooled {@link ByteArray} the stack releases as soon as the
     * packet is done with, and its valid bytes start at an offset inside it.
     *
     * @param ba the payload as received, null when the pong carried nothing
     * @return the payload's bytes as the caller may keep, empty if there was no
     *         payload
     * @since 0.9.72+
     */
    static byte[] pongPayload(ByteArray ba) {
        if (ba == null)
            return new byte[0];
        byte[] rv = new byte[ba.getValid()];
        System.arraycopy(ba.getData(), ba.getOffset(), rv, 0, ba.getValid());
        return rv;
    }

    /**
     * <p>The row for a ping about to be sent, naming the peer by the eight
     * characters of its base32 address that the console links, and carrying every
     * value with its unit.
     * <p>The four ping overloads each built this row with {@code String.format},
     * printing the destination's whole 44-character base64 hash unbracketed - dead
     * text in the log viewer, and 44 columns of it on a row written per ping - while
     * the timeout and the payload size were bare numbers and a non-blocking ping
     * said nothing at all about not waiting.
     *
     * @param peerHash the destination being pinged, not null
     * @param toPort the port on the peer
     * @param fromPort the port the ping is sent from
     * @param timeoutMs how long to wait for the pong, in ms
     * @param blocking true when the caller blocks until the pong arrives
     * @param payloadBytes size of the payload sent, or -1 for a ping with none
     * @param viaSubsession true when the ping goes through a named subsession
     * @return the row to write, never null
     * @since 0.9.72+
     */
    static String pingRow(Hash peerHash, int toPort, int fromPort, long timeoutMs,
                          boolean blocking, int payloadBytes, boolean viaSubsession) {
        StringBuilder buf = new StringBuilder(112);
        buf.append("Pinging [").append(peerHash.toShortBase32()).append("] -> ")
           .append(blocking ? "Waiting for the pong" : "Not waiting")
           .append(" * To port: ").append(toPort)
           .append(" * From port: ").append(fromPort)
           .append(" * Timeout: ").append(DataHelper.formatDuration(timeoutMs));
        if (payloadBytes >= 0 || viaSubsession) {
            buf.append("\n*");
            if (payloadBytes >= 0)
                buf.append(" Payload: ").append(payloadBytes).append(" bytes");
            if (viaSubsession)
                buf.append(" Via subsession");
        }
        return buf.toString();
    }


    /**
     * <p>The callback interface for a pong.
     * Unused? Not part of the public streaming API.
     */
    public interface PingNotifier {
        /**
         * <p>Notify the caller that the ping completed.
         * @param ok true if pong received; false if timed out
         */
        public void pingComplete(boolean ok);
    }

    /**
     * <p>Timer event that removes a pending ping from the map
     * and notifies the caller on timeout.
     */
    private class PingFailed extends SimpleTimer2.TimedEvent {
        /** <p>The ping id that timed out. */
        private final Long _id;
        /** <p>Notified that the ping failed. */
        private final PingNotifier _notifier;

        /**
         * <p>Create the timeout event for one outstanding ping.
         *
         * @param id the id of the outstanding ping
         * @param notifier the notifier to call on timeout
         */
        public PingFailed(Long id, PingNotifier notifier) {
            super(_timer.getSharedTimer());
            _id = id;
            _notifier = notifier;
        }

        /**
         * <p>Remove the pending ping and notify the caller on timeout.
         */
        public void timeReached() {
            PingRequest pr = _pendingPings.remove(_id);
            if (pr != null) {
                if (_notifier != null)
                    _notifier.pingComplete(false);
                _log.infoThrottled("streaming-ping-failed",
                                   "Ping timed out -> No pong * MsgID: " + _id);
            }
        }
    }

    /**
     * <p>Live connection count per dest, preferring the reservation token (the
     * dest that was actually charged at admission) and falling back to the
     * connection's remote peer for anything bound outside the protocol.
     * Built per sweep. A dest with no live connection is simply absent.
     *
     * @return observed stream count per dest, never null
     * @since 0.9.71+
     */
    private Map<Hash, Integer> observedStreamCounts() {
        Map<Hash, Integer> observed = new HashMap<>();
        for (Connection con : _connectionByInboundId.values()) {
            Hash h = _streamReservations.get(Long.valueOf(con.getReceiveStreamId()));
            if (h == null && con.getRemotePeer() != null)
                h = con.getRemotePeer().calculateHash();
            if (h == null)
                continue;
            Integer n = observed.get(h);
            observed.put(h, Integer.valueOf(n == null ? 1 : n.intValue() + 1));
        }
        return observed;
    }

    /**
     * <p>Bound reservation tokens per dest: the ABA floor for
     * {@link #reconcileStreamCount(int, int, Integer, int)}. A token exists
     * for exactly the admissions that own a slot (it is bound after the
     * connection is published and released together with the count), so a
     * stale shrink candidate can never claim slots that are genuinely held.
     *
     * @return tokens per dest; empty when nothing is bound, never null
     * @since 0.9.71+
     */
    private Map<Hash, Integer> tokenStreamCounts() {
        Map<Hash, Integer> counts = new HashMap<>();
        for (Hash h : _streamReservations.values()) {
            if (h == null)
                continue;
            Integer n = counts.get(h);
            counts.put(h, Integer.valueOf(n == null ? 1 : n.intValue() + 1));
        }
        return counts;
    }

    /**
     * <p>Periodically drops temp-bans whose time has elapsed and resets the
     * per-dest refusal window, so a ban always expires (24h default) and the
     * refusal counter doesn't grow unbounded. Mirrors ConnThrottler.Cleaner.
     * Also reconciles the per-dest stream budgets against the live
     * connection table.
     * @since 0.9.71+
     */
    private class BanExpiry extends SimpleTimer2.TimedEvent {
        /** <p>Ban expiry passes run every 1 minute. */
        private static final long PERIOD = 60 * 1000;

        /**
         * <p>Set by stop(); blocks both further sweeps and, critically, the
         * self re-arm at the end of timeReached(). {@code TimedEvent.schedule()}
         * unconditionally clears _cancelAfterRun, so a bare cancel() racing
         * a sweep that had already started would be undone by that
         * re-arming schedule(). The event would fire again on a shut-down
         * manager. Reading the flag makes shutdown sticky either way.
         */
        private volatile boolean _stopped;

        /** <p>Prepares the periodic ban expiry pass. */
        BanExpiry() {
            super(_context.simpleTimer2());
            schedule(PERIOD + (PERIOD / 2));
        }

        /**
         * <p>Shut this sweeper down permanently: cancel the pending run and
         * prevent timeReached() from re-arming itself. Called from
         * {@link net.i2p.client.streaming.impl.ConnectionManager#shutdown}, which owns this instance.
         * @since 0.9.71+
         */
        void stop() {
            _stopped = true;
            cancel();
        }

        /**
         * <p>Whether {@link #stop} has been called.
         * @return true once stopped
         * @since 0.9.71+
         */
        boolean isStopped() {
            return _stopped;
        }

        public void timeReached() {
            if (_stopped)
                return;
            long now = _context.clock().now();
            // Refresh cached autoban config once per sweep so the hot path never
            // re-reads the property store on every validated SYN.
            _tempBanMs = _context.getProperty(PROP_TEMP_BAN_MINUTES, (int) DEFAULT_TEMP_BAN_MINUTES)
                        * 60L * 1000L;
            _tempBanMaxMs = _context.getProperty(PROP_TEMP_BAN_ESCALATE_MAX_MINUTES,
                                                 DEFAULT_TEMP_BAN_ESCALATE_MAX_MINUTES) * 60L * 1000L;
            _tempBanRefusals = _context.getProperty(PROP_TEMP_BAN_REFUSALS, DEFAULT_TEMP_BAN_REFUSALS);
            _synAckRefusalBan = _context.getProperty(PROP_SYN_ACK_REFUSAL_BAN,
                                                     DEFAULT_SYN_ACK_REFUSAL_BAN);
            _synRateMs = _context.getProperty(PROP_TEMP_BAN_RATE_MS, DEFAULT_TEMP_BAN_RATE_MS);
            _synBurst = _context.getProperty(PROP_TEMP_BAN_SYN_BURST, DEFAULT_TEMP_BAN_SYN_BURST);
            _tempBanStrikes = _context.getProperty(PROP_TEMP_BAN_STRIKES, DEFAULT_TEMP_BAN_STRIKES);
            final boolean autoban = _context.getProperty(PROP_AUTOBAN, DEFAULT_AUTOBAN) != 0;
            if (_autobanEnabled && !autoban) {
                // Enforcement just turned off: strikes recorded under the old
                // policy must not outlive it, or a later flip back on would ban
                // on pre-disable evidence. Burst windows go too, so nothing is
                // counted under the disabled policy and replayed when re-enabled.
                _synBurstStrikes.clear();
                _recentSyns.clear();
            }
            _autobanEnabled = autoban;
            long ms = _tempBanMs;
            if (ms > 0) {
                // Two-arg removes: a ban refreshed between the value read and
                // the remove keeps its entry (removeIf would drop the newer ban).
                for (Map.Entry<Hash, Long> e : _tempBanUntil.entrySet()) {
                    Long until = e.getValue();
                    if (until.longValue() <= now && _tempBanUntil.remove(e.getKey(), until))
                        _tempBanReason.remove(e.getKey());
                }
                if (_log.shouldDebug() && !_tempBanUntil.isEmpty())
                    _log.debug("Temp bans: " + _tempBanUntil.size());
            }
            // Escalation state outlives the ban it describes - that is the whole
            // point of it - so it ages out on its own window instead of with the
            // hold. Once BAN_ESCALATION_WINDOW_MS has passed since a
            // destination's last ban, its next one is a first offence again.
            for (Map.Entry<Hash, long[]> e : _banHistory.entrySet()) {
                long[] cur = e.getValue();
                if (now - cur[1] >= BAN_ESCALATION_WINDOW_MS)
                    _banHistory.remove(e.getKey(), cur);
            }
            // Drop burst-window state for dests whose window aged out, so a dest that
            // surged (but stayed under threshold) can't keep a stale entry indefinitely.
            // The age re-check runs under the window's own monitor because
            // checkSynBurst() re-arms an expired window in place under that lock;
            // the two-arg remove then drops the entry only if it did not change,
            // so a freshly re-armed window is never swept away.
            long windowMs = _synRateMs;
            if (windowMs > 0) {
                for (Map.Entry<Hash, long[]> e : _recentSyns.entrySet()) {
                    long[] cur = e.getValue();
                    synchronized (cur) {
                        if (now - cur[0] >= windowMs)
                            _recentSyns.remove(e.getKey(), cur);
                    }
                }
            }
            // Forgive strikes older than the strike window so a single unlucky
            // page-load burst never carries a ban across a long idle gap. Age is
            // measured from the strike time, not the (millisecond-scale) burst
            // window that caused it. With autoban off, drop all strikes each
            // sweep: they are evidence recorded under an inactive policy.
            if (!autoban) {
                _synBurstStrikes.clear();
            } else {
                for (Map.Entry<Hash, SynStrike> e : _synBurstStrikes.entrySet()) {
                    SynStrike strike = e.getValue();
                    if (strike == null || now - strike.strikeTime >= STRIKE_WINDOW_MS)
                        _synBurstStrikes.remove(e.getKey(), strike);
                }
            }
            // Reconcile per-dest stream budgets against the live connection table
            // once per sweep, so a teardown that slipped past every release path
            // cannot permanently inflate a dest's budget. Shrink-only and
            // two-strike (see reconcileStreamCount), never a blind rebuild: a
            // rebuild erases slots held by connections that are mid-admission,
            // handing out more than the ceiling for up to a sweep. Bound tokens
            // floor the shrink so a stale candidate can never claim slots a
            // concurrent admission already owns (see tokenStreamCounts()).
            reconcileStreamSlots(_streamsByDest, observedStreamCounts(), _streamShrinkCandidates,
                                 tokenStreamCounts());
            // Refusals decay by half each 60s sweep instead of being cleared to
            // zero. A hard clear lets a sustained-but-spread flood (< burst + under
            // the full 60s-window threshold) slip through forever, since no single
            // 60s window ever accumulates >tempBanRefusals. Decay keeps a slow,
            // persistent abuser accumulating toward the ban while an isolated spike
            // (e.g. a legit announce rollout) fades to nothing within a few sweeps.
            _refusalCounter.decay(2);
            // Drain stale pooled connections and drop their empty buckets on the
            // same 60s cadence. acquireFromPool only ages out a destination's
            // pool when that destination is requested again, so a destination
            // that goes quiet would otherwise keep its pooled connections (and
            // the map entry) forever. No-op when pooling is off.
            if (isPoolEnabled())
                cleanupPool();
            if (!_stopped)
                schedule(PERIOD);
        }
    }

    /**
     * <p>Holds the state for a pending ping request, including
     * optional payload and notification callback.
     */
    private static class PingRequest {
        /** <p>Whether the pong has arrived. */
        private boolean _ponged;
        /** <p>The payload echoed back by the pong. */
        private ByteArray _payload;
        /** <p>Notified when the pong arrives. */
        private final PingNotifier _notifier;

        /**
         * <p>Ping request.
         * @param notifier may be null
         */
        public PingRequest(PingNotifier notifier) {
            _notifier = notifier;
        }

        /**
         * <p>Record the pong and notify the caller.
         * @param payload may be null
         */
        public void pong(ByteArray payload) {
            // static, no log
            synchronized (this) {
                _ponged = true;
                _payload = payload;
                notifyAll();
            }
            if (_notifier != null)
                _notifier.pingComplete(true);
        }

        /**
         * <p>Whether a pong has been received.
         *
         * @return true when the pong arrived
         */
        public synchronized boolean pongReceived() { return _ponged; }

        /**
         * <p>Payload received in the pong.
         * @return null if no payload or no pong received
         * @since 0.9.18
         */
        public synchronized ByteArray getPayload() { return _payload; }
    }

    /**
     * <p>Process a received pong response.
     *
     * @param pingId the ping stream ID to match
     * @param payload the pong payload, may be null
     */
    void receivePong(long pingId, ByteArray payload) {
        PingRequest req = _pendingPings.remove(Long.valueOf(pingId));
        if (req != null)
            req.pong(payload);
    }

    /**
     * <p>Connection summary for log messages.
     *
     * @since 0.9.21
     */
    @Override
    public String toString() {
        return "ConnectionManager for " + _session;
    }
}
