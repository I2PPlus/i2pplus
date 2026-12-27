/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLException;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketException;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.i2ptunnel.util.LimitOutputStream.DoneCallback;
import net.i2p.stat.RateConstants;
import net.i2p.util.ByteCache;
import net.i2p.util.Clock;
import net.i2p.util.I2PAppThread;
import net.i2p.util.InternalSocket;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.ThreadNames;

/**
 * <p>Thread that forwards traffic between an I2PSocket and a TCP Socket.
 * <p>
 * I2PTunnelRunner implements the core bidirectional data forwarding between
 * I2P and TCP network connections. Operates two StreamForwarders: the
 * I2P to TCP direction runs inline and the TCP to I2P direction runs
 * concurrently via a shared executor pool.
 * </p>
 * <p>
 * <b>Connection Flow:</b>
 * <ol>
 * <li>Runner is created with connected I2PSocket and TCP Socket</li>
 * <li>Initial data may be sent immediately via initialI2PData/initialSocketData</li>
 * <li>Two StreamForwarders run for bidirectional streaming; TCP to I2P via executor pool</li>
 * <li>Runner monitors both connections for errors or disconnection</li>
 * <li>On completion or failure, callbacks may be invoked and sockets are closed</li>
 * </ol>
 * <p>
 * <b>Keep-Alive Support:</b> When keep-alive is enabled for either connection,
 * the runner may skip spawning one direction of forwarding if no data is expected.
 * This optimization is used for simple GET requests that don't require responses.
 * </p>
 * <p>
 * <b>Thread Safety:</b> This class uses locks (slock) to coordinate socket access
 * and prevent concurrent writes from multiple threads. The finishLock ensures
 * thread-safe state transitions.
 * </p>
 *
 * @see #toI2P
 * @see #fromI2P
 * @see I2PTunnelServer
 */
public class I2PTunnelRunner extends I2PAppThread implements DoneCallback {
    /** <p>The runner's logger, from the global context's log manager. */
    protected final Log _log;
    /** <p>The runner thread numbers, harvested back when a runner's run() ends. */
    private static final ThreadNames.Pool _runnerNames = new ThreadNames.Pool();
    /** <p>This runner's id, for the logs. */
    private final int _runnerId;
    /**
     * <p>Max bytes streamed in a packet - smaller ones might be filled up to this size.
     * Larger ones are not split (at least not on Sun's impl of BufferedOutputStream),
     * but that is the streaming api's job...
     */
    static final int MAX_PACKET_SIZE = 4 * 1024;
    /** <p>Network buffer size for buffered streams. */
    static final int NETWORK_BUFFER_SIZE = MAX_PACKET_SIZE * 8;
    /**
     * <p>Max number of consecutive <em>no-progress</em> cycles (stalls) the outer
     * empty-response / body-resume reconnect loop may invoke the callback for.
     * The callback's own for-loop handles connect-failure backoff, but when the
     * destination is reachable yet always sends zero bytes, each cycle succeeds
     * on attempt 1 and the outer loop would spin forever.  This is the
     * baseline for entities under {@link #RETRY_RAMP_UNIT_BYTES};
     * {@link #stallCycleLimit(long)} ramps the cap by one cycle per 1MB of
     * Content-Length so a large file can outlive proportionally more
     * tunnel-pool churn.  A cycle that makes any forward progress on
     * the entity body resets this budget (see {@link #MAX_RESUME_CYCLES}).
     *
     * @since 0.9.71+
     */
    static final int MAX_EMPTY_RECONNECT_CYCLES = 4;
    /**
     * <p>Absolute safety cap on total body-resume cycles regardless of progress.
     * Progress resets the stall budget ({@link #MAX_EMPTY_RECONNECT_CYCLES})
     * so a slowly-advancing transfer is never abandoned mid-body for lack of
     * progress, but a pathological trickle (one byte per cycle forever) must
     * still terminate.  Well above any legitimate need: a healthy resume
     * completes in 1–2 cycles.
     *
     * @since 0.9.71+
     */
    static final int MAX_RESUME_CYCLES = 32;
    /**
     * <p>Entity-size unit for retry-budget ramping: size-scaled limits gain one
     * cycle (or connect attempt) per this many bytes of Content-Length.
     * Entities smaller than this keep the baseline caps untouched.
     *
     * @since 0.9.71+
     */
    static final long RETRY_RAMP_UNIT_BYTES = 1024 * 1024;
    /**
     * <p>Multiplier applied to a baseline budget to cap the size-scaled ramps.
     * The historical caps were 8x baseline under a 4MB ramp unit, i.e. 7x
     * baseline of headroom.  The 1MB unit is 4x finer, so preserving the same
     * saturation sizes (112MB for the stall budget, 896MB for the total
     * budget) needs 4 * 7 = 28x baseline of headroom, 29x baseline in total.
     *
     * @since 0.9.71+
     */
    static final int SCALED_CAP_MULTIPLIER = 29;
    /**
     * <p>Hard cap on the size-scaled stall budget
     * ({@link #SCALED_CAP_MULTIPLIER} times baseline), bounding
     * worst-case browser wait when the destination is genuinely stuck.
     *
     * @since 0.9.71+
     */
    static final int MAX_SCALED_STALL_CYCLES = MAX_EMPTY_RECONNECT_CYCLES * SCALED_CAP_MULTIPLIER;
    /**
     * <p>Hard cap on the size-scaled total cycle budget
     * ({@link #SCALED_CAP_MULTIPLIER} times baseline).
     *
     * @since 0.9.71+
     */
    static final int MAX_SCALED_RESUME_CYCLES = MAX_RESUME_CYCLES * SCALED_CAP_MULTIPLIER;

    /**
     * <p>Sentinel for "no wall-clock deadline", matching
     * {@code I2PTunnelClientBase.NO_DEADLINE}.
     *
     * @since 0.9.71+
     */
    static final long NO_DEADLINE = -1;

    /**
     * <p>No-progress wall-clock window on one entity's resume/reconnect
     * sequence (ms), independent of Content-Length.
     * <p>The cycle caps in {@link #stallCycleLimit(long)} and
     * {@link #totalCycleLimit(long)} bound attempt <i>count</i>, but each
     * attempt may block for a full connect timeout, so a large entity's
     * 29x-scaled budget can keep a runner busy for hours against a
     * destination that is answering but never finishing. This deadline is
     * the only bound expressed in the unit the browser actually waits in.
     * <p>It is a <i>no-progress</i> window, not an absolute one: every
     * resume that delivers new body bytes slides it forward, capped by
     * {@link #RESUME_BACKSTOP_MS}, so a multi-hundred-MB download crawling
     * at a few hundred B/s is not abandoned at a flat 30 minutes while
     * bytes keep flowing. A transfer that stops advancing still dies within
     * one window of the last progress.
     * <p>Set well above what the baseline caps can consume (4 empty-reconnect
     * cycles, each bounded by a connect timeout) so ordinary small-entity
     * reconnects are never cut short; it only bounds the size-scaled ramp.
     *
     * @since 0.9.71+
     */
    static final long RESUME_DEADLINE_MS = 30 * 60 * 1000;

    /**
     * <p>Absolute ceiling on one entity's resume/reconnect sequence (ms) that
     * progress-sliding of {@link #RESUME_DEADLINE_MS} can never pass.
     * <p>Without it, a destination that dribbles a few bytes per attempt
     * forever could hold a runner and its sockets indefinitely; the sliding
     * window rewards progress but must not become a licence for an
     * unbounded trickle. Four hours sits far beyond any honest transfer at
     * the tunnel's sustained rate while still terminating the pathological
     * case within one browser-session patience.
     *
     * @since 0.9.72+
     */
    static final long RESUME_BACKSTOP_MS = 4 * 60 * 60 * 1000;

    /**
     * <p>Largest Content-Length that may enlarge the retry ramp (bytes).
     * <p>The ramp exists because a genuinely long transfer survives
     * proportionally more tunnel-pool churn than a small file. A
     * Content-Length beyond this is not a long transfer, it is an upstream
     * claim no honest peer makes, and it must not be able to buy extra retry
     * budget: the cap is already saturated long before this size, so clamping
     * the input costs nothing real and denies a hostile or broken destination
     * the largest rung of the ladder.
     *
     * @since 0.9.71+
     */
    static final long RETRY_RAMP_MAX_BYTES = 1024L * 1024L * 1024L;

    /**
     * <p>Base delay before empty-retry cycle N+1 (ms). Combined with exponential
     * growth this keeps successful-connect-but-empty retries from spinning
     * back-to-back and stampeding the remote SYN-burst gate.
     * @since 0.9.71+
     */
    static final long EMPTY_CYCLE_BASE_DELAY_MS = 150;
    /**
     * <p>Cap for empty-retry inter-cycle delay (ms).
     *
     * @since 0.9.71+
     */
    static final long EMPTY_CYCLE_MAX_DELAY_MS = 1200;
    /**
     * <p>Per-dest race token bucket capacity (SYNs worth of budget).
     *
     * @since 0.9.71+
     */
    static final int RACE_TOKENS_MAX = 6;
    /**
     * <p>Token refill rate: tokens per second, keyed per remote dest.
     *
     * @since 0.9.71+
     */
    static final int RACE_REFILL_PER_SEC = 6;
    /**
     * <p>Budget cost of one dual-race open (two SYNs).
     *
     * @since 0.9.71+
     */
    static final int RACE_COST_TOKENS = 2;
    /**
     * <p>Budget cost of one single-socket open on the empty path.
     *
     * @since 0.9.71+
     */
    static final int SINGLE_COST_TOKENS = 1;
    /**
     * <p>Stagger between the two race connects (ms) to avoid same-tick double SYN.
     *
     * @since 0.9.71+
     */
    static final long RACE_STAGGER_MS = 100;
    /**
     * <p>Overall wait for a race winner's first response byte (ms).
     *
     * @since 0.9.71+
     */
    static final long EMPTY_RACE_TIMEOUT_MS = 30 * 1000;
    /**
     * <p>How many empty-response cycles may pay for a dual race.
     * <p>One. The race is a bet on the path — one of two fresh tunnels is
     * healthy, the other black-holes — and one bet per attempt is enough to
     * test that. A cycle that follows a raced cycle has already watched two
     * independent tunnels answer the same request with nothing, which moves the
     * blame from the path to the destination, and a second pair of streams
     * doubles what the request costs a destination that is already failing.
     * Halves what one dead path costs the fabric: 8 streams out of the retry
     * loop, 10 counting the early race, down to 5 and 6.
     *
     * @since 0.9.72+
     */
    static final int EMPTY_RACE_MAX_CYCLE = 1;
    /**
     * <p>Upstream silence (ms) after a request write before the runner races
     * fresh sockets against the still-open primary connection.
     * <p>The full {@link #INITIAL_RESPONSE_TIMEOUT_MS} (120s) is the right
     * give-up bound for a slow-but-live peer, but it is the wrong bound for
     * <i>recovery</i>: a peer that accepts and then says nothing used to
     * block the empty-response retry for two full minutes per cycle, which
     * on a churned fabric is where "some assets never load" came from. At
     * this threshold the runner opens fresh connections and races them
     * against the silent primary; whichever side answers first wins, so a
     * genuinely slow peer is not punished — it just has to beat the fresh
     * attempts fairly.
     *
     * @since 0.9.72+
     */
    static final long EARLY_RACE_RESPONSE_TIMEOUT_MS = 20 * 1000;
    /**
     * <p>Effective early-race silence threshold (ms), read per watchdog tick.
     * Non-positive disables the early race (the 120s close still applies).
     * Test hook; do not modify in production.
     * @since 0.9.72+
     */
    static volatile long earlyRaceResponseTimeoutMs = EARLY_RACE_RESPONSE_TIMEOUT_MS;
    /**
     * <p>No-bytes read timeout (ms) once a response body has started streaming.
     * Armed after the first body byte so a black-holed tunnel fails over to
     * Range resume instead of pinning the runner for the full browser window.
     * <p>This is the timeout for the failover, not for the transfer: when the
     * failover is refused, {@link #bodyPatienceWindowMs} re-arms a longer read
     * so the body is not abandoned while streaming is still retransmitting.
     * @since 0.9.71+
     */
    static final long BODY_STALL_READ_TIMEOUT_MS = 30 * 1000;

    /**
     * <p>Streaming's own wall-clock budget for one unacked packet (ms), restating
     * {@code ConnectionOptions.DEFAULT_STALL_GIVEUP_MS}. i2ptunnel does not compile
     * against streaming, so the two meet only through the property name
     * {@link #PROP_STALL_GIVEUP_MS} - this is the same default, not an import, and
     * it is what the patience window below is measured against.
     *
     * @since 0.9.72+
     */
    static final long DEFAULT_STALL_GIVEUP_MS = 90 * 1000;

    /**
     * <p>Operator override for the transport's per-packet stall budget, the same
     * property {@code ConnectionOptions} reads and {@code I2PTunnelIRCClient}
     * restates. Read here so the body's patience follows an operator who has
     * widened or narrowed streaming's budget.
     *
     * @since 0.9.72+
     */
    static final String PROP_STALL_GIVEUP_MS = "i2p.streaming.stallGiveupMs";

    /**
     * <p>Extra time (ms) past the transport's stall budget that a body transfer waits on
     * a stream that is still open. The transport retransmits and rotates the path inside
     * its budget; a margin past it covers the rotation landing, so the transfer is only
     * truncated once the transport has stopped trying.
     *
     * @since 0.9.72+
     */
    static final long BODY_PATIENCE_MARGIN_MS = 15 * 1000;

    /**
     * <p>Sample periods for the body-transfer stats. A stalled download is a
     * per-transfer event, so the one-minute view is the one that shows whether
     * it is happening now, and the hour view is what an operator compares
     * against the transfers that finished.
     */
    private static final long[] BODY_RATES = {
        RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };
    /**
     * <p>Deadline for the very first response byte after a request is written
     * upstream (ms). Without it, a peer that accepts the connection but never
     * sends a byte pins the runner forever: the body stall timeout is only
     * armed after the first byte and streaming inactivity is disabled for
     * HTTP tunnels, so nothing else bounds the wait. The anchor slides forward
     * on every request-side write, so a slow POST upload never trips it; it is
     * re-armed on each empty-response reconnect. 120s matches streaming's
     * default inactivity window and stays well inside browser patience (~300s)
     * across the empty-retry budget. Superseded permanently by the first
     * response byte, which hands off to {@link #BODY_STALL_READ_TIMEOUT_MS}.
     * @since 0.9.71+
     */
    static final long INITIAL_RESPONSE_TIMEOUT_MS = 120 * 1000;
    /**
     * <p>Watchdog poll interval (ms); SimpleTimer2 rejects periods under 5s.
     *
     * @since 0.9.71+
     */
    static final long INITIAL_WATCHDOG_POLL_MS = 5 * 1000;

    /**
     * <p>Maximum a single write toward the local browser may block (ms) before
     * the connection is torn down.
     * <p>Java sockets have no write timeout: a browser that stops reading
     * (full receive window, wedged tab) leaves the receive forwarder parked
     * in {@code out.write()} indefinitely, pinning a runner thread and an
     * I2P socket — up to the 4h read timeout — while the download is already
     * dead from the browser's side. Only an <i>in-flight</i> write counts:
     * an idle tunnel (CONNECT, keepalive between requests) never enters the
     * write and is never touched.
     *
     * @since 0.9.72+
     */
    static final long BROWSER_WRITE_STALL_MS = 60 * 1000;

    /**
     * <p>Effective browser-write stall threshold (ms), read per watchdog tick.
     * Non-positive disables the watchdog entirely. Test hook; do not
     * modify in production.
     * @since 0.9.72+
     */
    static volatile long browserWriteStallMs = BROWSER_WRITE_STALL_MS;

    /**
     * <p>Whether a browser-facing write has been in flight past the stall
     * threshold (pure predicate).
     *
     * @param writeStartedMs epoch-ms the in-flight write began, 0 when no
     *                       write is in progress
     * @param nowMs current epoch-ms, comparable with writeStartedMs
     * @param thresholdMs max allowed write duration; non-positive disables
     * @return true if a write is stuck past the threshold
     * @since 0.9.72+
     */
    static boolean browserWriteStalled(long writeStartedMs, long nowMs, long thresholdMs) {
        return thresholdMs > 0 && writeStartedMs > 0 && nowMs - writeStartedMs >= thresholdMs;
    }

    /**
     * <p>Delay before empty-retry cycle {@code cycle} (1-based, after the cycle
     * counter has been incremented). Cycle 1 races immediately (the prior
     * attempt already failed). Later cycles back off exponentially so a
     * reachable-but-empty dest cannot spin at full rate.
     *
     * @param cycle 1-based empty-retry cycle number
     * @return delay in ms before invoking the reconnect callback
     * @since 0.9.71+
     */
    static long emptyCycleDelayMs(int cycle) {
        if (cycle <= 1) {return 0;}
        int shift = cycle - 2;
        if (shift > 3) {shift = 3;}
        return Math.min(EMPTY_CYCLE_MAX_DELAY_MS, EMPTY_CYCLE_BASE_DELAY_MS << shift);
    }

    /**
     * <p>Effective first-response deadline (ms), read per watchdog tick.
     * Non-positive disables the watchdog entirely. Test hook; do not
     * modify in production.
     * @since 0.9.71+
     */
    static volatile long initialResponseTimeoutMs = INITIAL_RESPONSE_TIMEOUT_MS;

    /**
     * <p>Whether the first-response deadline has elapsed for the current
     * request attempt (pure predicate).
     * <p>The deadline only ever arms before the first response byte: once
     * any upstream byte has arrived the watchdog retires permanently and
     * {@link #BODY_STALL_READ_TIMEOUT_MS} takes over. An unset anchor means
     * no request has been written (server-side runners, or a runner that
     * never started), so nothing can be late.
     *
     * @param lastRequestWriteMs epoch-ms of the most recent request-side
     *                           write upstream, 0 if none
     * @param firstByteMs epoch-ms of the first response byte, 0 if none yet
     * @param nowMs current epoch-ms, comparable with lastRequestWriteMs
     * @param timeoutMs deadline window in ms; non-positive disables it
     * @return true if the deadline expired with no response byte
     * @since 0.9.71+
     */
    static boolean initialResponseExpired(long lastRequestWriteMs, long firstByteMs,
                                          long nowMs, long timeoutMs) {
        if (timeoutMs <= 0 || firstByteMs > 0 || lastRequestWriteMs <= 0) {return false;}
        return nowMs - lastRequestWriteMs >= timeoutMs;
    }

    /**
     * <p>Whether the early reconnect race is due for the current request
     * attempt (pure predicate).
     * <p>Same arming conditions as {@link #initialResponseExpired} — armed
     * only before the first response byte and only after a request was
     * written — but a much shorter threshold: this asks "should we start
     * racing fresh sockets yet", not "should we give up".
     *
     * @param lastRequestWriteMs epoch-ms of the most recent request-side
     *                           write upstream, 0 if none
     * @param firstByteMs epoch-ms of the first response byte, 0 if none yet
     * @param nowMs current epoch-ms, comparable with lastRequestWriteMs
     * @param raceMs silence threshold for launching the race; non-positive
     *               disables the early race
     * @return true if the peer has been silent long enough to race
     * @since 0.9.72+
     */
    static boolean earlyRaceDue(long lastRequestWriteMs, long firstByteMs,
                                long nowMs, long raceMs) {
        if (raceMs <= 0 || firstByteMs > 0 || lastRequestWriteMs <= 0) {return false;}
        return nowMs - lastRequestWriteMs >= raceMs;
    }

    /**
     * <p>Refill a per-dest race token bucket in place. State is
     * {@code {tokensMilli, lastRefillMs}}; tokens are held in milli-units so
     * a whole-second refill can be applied from a millisecond delta without
     * truncation to zero.
     *
     * @param state non-null {@code long[2]} bucket, updated in place
     * @param now current epoch-ms, the base for the refill delta
     * @return the same state array
     * @since 0.9.71+
     */
    static long[] refillRaceBudget(long[] state, long now) {
        if (state == null) {return null;}
        if (now > state[1]) {
            long tokens = state[0] + (now - state[1]) * RACE_REFILL_PER_SEC;
            state[0] = Math.min(RACE_TOKENS_MAX * 1000L, tokens);
            state[1] = now;
        }
        return state;
    }

    /**
     * <p>Try to consume {@code costTokens} from the race budget, refilling first.
     * Insufficient balance leaves the bucket unchanged and returns false.
     *
     * @param state non-null {@code long[2]} bucket, updated in place when consumed
     * @param now current epoch-ms, forwarded to the refill
     * @param costTokens whole tokens to consume (1 = single open, 2 = dual-race)
     * @return true if the budget allowed the open
     * @since 0.9.71+
     */
    static boolean tryConsumeRaceBudget(long[] state, long now, int costTokens) {
        if (state == null || costTokens <= 0) {return false;}
        refillRaceBudget(state, now);
        long cost = costTokens * 1000L;
        if (state[0] < cost) {return false;}
        state[0] -= cost;
        return true;
    }

    /**
     * <p>Whether an empty-response cycle may ask the callback for a dual race.
     * <p>Pure decision; {@link #EMPTY_RACE_MAX_CYCLE} is why the answer is no
     * past the first cycle. The early race is a dual race too, so when it has
     * already fired for this attempt the attempt has spent its one race and the
     * empty-response loop that follows must not spend a second one on the same
     * bet.
     *
     * @param earlyRaceFired true if the early race already opened sockets for
     *                       this attempt
     * @param cycle the 1-based empty-response cycle about to run; a cycle below
     *              1 is refused
     * @return true to ask for two sockets, false to ask for one
     * @since 0.9.72+
     */
    static boolean emptyRaceAllowed(boolean earlyRaceFired, int cycle) {
        return !earlyRaceFired && cycle >= 1 && cycle <= EMPTY_RACE_MAX_CYCLE;
    }

    /**
     * <p>Size-scaled cap on consecutive no-progress resume cycles.
     * <p>A long transfer lives through proportionally more tunnel-pool churn
     * than a small file, so the stall budget ramps by one cycle per
     * {@link #RETRY_RAMP_UNIT_BYTES} of the entity's verified Content-Length.
     * Unknown or sub-1MB entities keep the
     * {@link #MAX_EMPTY_RECONNECT_CYCLES} baseline, and the result is capped
     * at {@link #MAX_SCALED_STALL_CYCLES} so a stuck destination still fails
     * within a bounded browser wait.
     *
     * @param contentLength entity Content-Length in bytes, or -1 if unknown
     * @return the stall-cycle cap for this entity; never below the baseline
     * @since 0.9.71+
     */
    static int stallCycleLimit(long contentLength) {
        return scaledCycleLimit(contentLength, MAX_EMPTY_RECONNECT_CYCLES, MAX_SCALED_STALL_CYCLES);
    }

    /**
     * <p>Size-scaled cap on total body-resume cycles regardless of progress.
     * <p>Progress resets the stall counter, but every resume attempt counts
     * against this absolute cap, so it must grow with the entity the same way
     * {@link #stallCycleLimit(long)} does: one cycle per
     * {@link #RETRY_RAMP_UNIT_BYTES} of verified Content-Length, baseline
     * below 1MB, capped at {@link #MAX_SCALED_RESUME_CYCLES} so a pathological
     * trickle still terminates.
     *
     * @param contentLength entity Content-Length in bytes, or -1 if unknown
     * @return the total-cycle cap for this entity; never below the baseline
     * @since 0.9.71+
     */
    static int totalCycleLimit(long contentLength) {
        return scaledCycleLimit(contentLength, MAX_RESUME_CYCLES, MAX_SCALED_RESUME_CYCLES);
    }

    /**
     * <p>Whether a resume sequence has run past its wall-clock deadline. Pure
     * decision so the bound can be pinned without a live transfer.
     * <p>The cycle caps in {@link #stallCycleLimit(long)} and
     * {@link #totalCycleLimit(long)} bound attempt <i>count</i>, not elapsed
     * time: every attempt may block for a full connect timeout, so a large
     * entity's 29x-scaled budget can hold a runner busy for hours against a
     * destination that keeps answering but never finishes. This is the only
     * bound expressed in the unit the browser actually waits in, and it must
     * hold even while progress is being made and cycle budget remains.
     *
     * @param deadlineMs absolute deadline in ms, or {@link #NO_DEADLINE}
     * @param nowMs current time in ms, ignored when no deadline applies
     * @return true if the deadline applies and has been reached
     * @since 0.9.71+
     */
    static boolean resumeDeadlineExpired(long deadlineMs, long nowMs) {
        if (deadlineMs == NO_DEADLINE) {return false;}
        return nowMs >= deadlineMs;
    }

    /**
     * <p>Shared size-scaled cycle cap. Pure so both limits stay pinned by one
     * set of tests and neither can drift back to accepting an unclamped
     * Content-Length.
     *
     * @param contentLength entity Content-Length in bytes, or -1 if unknown
     * @param baseline cap for entities at or below the ramp unit
     * @param maxCap hard ceiling on the ramp
     * @return the cap for this entity, never below the baseline
     * @since 0.9.71+
     */
    private static int scaledCycleLimit(long contentLength, int baseline, int maxCap) {
        // Clamp before dividing: a hostile or broken upstream can declare an
        // arbitrarily large length, and the ramp is the only thing that turns
        // that claim into extra retry attempts.
        long len = contentLength > RETRY_RAMP_MAX_BYTES ? RETRY_RAMP_MAX_BYTES : contentLength;
        long ramp = len > 0 ? len / RETRY_RAMP_UNIT_BYTES : 0;
        return (int) Math.min(baseline + ramp, maxCap);
    }

    /**
     * <p>Progress-based budget for body-resume cycles. Pure decision state so
     * the {@link #resumeIncompleteBody} loop stays thin and tests can pin
     * stall-reset and absolute-cap behaviour without a live transfer.
     * <p>Only consecutive no-progress cycles count against the size-scaled
     * stall cap ({@link #stallCycleLimit(long)}; baseline
     * {@link #MAX_EMPTY_RECONNECT_CYCLES}); any forward progress resets that
     * counter. {@link #totalCycleLimit(long)} bounds total attempts
     * regardless of progress so a pathological trickle still terminates.
     * <p>The wall-clock bound is a no-progress window: the production
     * constructor arms {@link #RESUME_DEADLINE_MS} from construction and
     * every attempt that delivers new bytes slides it forward, capped by
     * {@link #RESUME_BACKSTOP_MS}. A deadline passed to the two-arg
     * constructor is absolute (no sliding) so tests and legacy callers keep
     * their exact semantics.
     *
     * @since 0.9.71+
     */
    static final class ResumeBudget {
        /** <p>Watchdog cycles seen with no data. */
        private int stallCycles;
        /** <p>Watchdog cycles counted so far. */
        private int totalCycles;
        /** <p>Byte count seen at the last check. */
        private long lastBody = -1;
        /**
         * <p>End of the current no-progress wall-clock window, or
         * {@link #NO_DEADLINE}; slid forward by {@link #RESUME_DEADLINE_MS}
         * on each attempt that moves bytes when {@link #slideMs} is set.
         */
        private long deadlineMs;
        /**
         * <p>Absolute ceiling {@link #deadlineMs} may never slide past, or
         * {@link #NO_DEADLINE} for an absolute (non-sliding) deadline.
         */
        private final long backstopMs;
        /**
         * <p>How far new progress slides {@link #deadlineMs} forward (ms);
         * 0 disables sliding and keeps the deadline absolute.
         */
        private final long slideMs;
        /** <p>The clock for the deadline checks. */
        private final Clock _clock;

        /**
         * <p>Budget bounded by cycle caps alone, for callers that want the
         * historical behaviour and tests that pin the cycle arithmetic.
         */
        ResumeBudget() {
            this(NO_DEADLINE, NO_DEADLINE, 0, null);
        }

        /**
         * <p>Budget bounded by an absolute wall-clock deadline, so a stalled
         * tunnel cannot spend the sequence; the deadline does not slide on
         * progress.
         *
         * @param deadlineMs absolute wall-clock deadline for the whole resume
         */
        ResumeBudget(long deadlineMs) {
            this(deadlineMs, NO_DEADLINE, 0, null);
        }

        /**
         * <p>Production constructor: a no-progress window of
         * {@link #RESUME_DEADLINE_MS} that slides forward on every attempt
         * that delivers new body bytes, capped by an absolute
         * {@link #RESUME_BACKSTOP_MS} ceiling.
         *
         * @param clock the context clock, used for the deadline only
         */
        ResumeBudget(Clock clock) {
            this(clock.now() + RESUME_DEADLINE_MS, clock.now() + RESUME_BACKSTOP_MS,
                 RESUME_DEADLINE_MS, clock);
        }

        /**
         * <p>When a deadline is actually set (so the cycle-only path costs
         * no clock lookup at all). The deadline is absolute: no sliding.
         *
         * @param deadlineMs absolute wall-clock deadline, or {@link #NO_DEADLINE}
         * @param clock clock to read, or null to read the system clock only
         */
        ResumeBudget(long deadlineMs, Clock clock) {
            this(deadlineMs, NO_DEADLINE, 0, clock);
        }

        /**
         * <p>Full control of the wall-clock shape, for tests that pin the
         * sliding behaviour directly.
         *
         * @param deadlineMs end of the initial no-progress window, or {@link #NO_DEADLINE}
         * @param backstopMs absolute ceiling on sliding, or {@link #NO_DEADLINE}
         * @param slideMs ms a progress event slides {@code deadlineMs} forward; 0 disables sliding
         * @param clock clock to read, or null to read the system clock only
         * @since 0.9.72+
         */
        ResumeBudget(long deadlineMs, long backstopMs, long slideMs, Clock clock) {
            this.deadlineMs = deadlineMs;
            this.backstopMs = backstopMs;
            this.slideMs = slideMs;
            this._clock = clock;
        }

        /**
         * <p>Consume one resume cycle for the given body progress.
         *
         * @param bodyReceived entity-body bytes delivered so far
         * @param contentLength entity Content-Length in bytes, or -1 if
         *                      unknown; scales both caps
         * @return true if another resume attempt may proceed
         */
        boolean tryConsume(long bodyReceived, long contentLength) {
            boolean timed = deadlineMs != NO_DEADLINE || backstopMs != NO_DEADLINE;
            long now = timed ? _nowMs() : 0;
            if (resumeDeadlineExpired(deadlineMs, now) ||
                resumeDeadlineExpired(backstopMs, now)) {return false;}
            boolean progressed = lastBody >= 0 && bodyReceived > lastBody;
            if (progressed) {
                stallCycles = 0;
                // Reward demonstrable progress: a download that keeps moving
                // keeps its patience, but never past the absolute backstop.
                if (slideMs > 0) {
                    long slid = now + slideMs;
                    deadlineMs = backstopMs != NO_DEADLINE && slid > backstopMs ? backstopMs : slid;
                }
            }
            lastBody = bodyReceived;
            if (stallCycles >= stallCycleLimit(contentLength)) {return false;}
            if (totalCycles >= totalCycleLimit(contentLength)) {return false;}
            totalCycles++;
            stallCycles++;
            return true;
        }

        /**
         * <p>Returns the current time for the watchdog.
         *
         * @return the time, in ms
         */
        private long _nowMs() {
            return _clock != null ? _clock.now() : System.currentTimeMillis();
        }

        /**
         * <p>Stall cycles consumed so far (including the in-flight one).
         * @return the number of stall cycles this budget has burned
         * @since 0.9.71+
         */
        int getStallCycles() { return stallCycles; }
        /**
         * <p>Total resume attempts consumed so far.
         * @return the number of resume attempts this budget has burned
         * @since 0.9.71+
         */
        int getTotalCycles() { return totalCycles; }

        /**
         * <p>Refund the last consume's stall charge when a resume attempt failed
         * with a transient status (408/502/503/504) rather than a real stall.
         * A gateway timeout must not eat the empty/stall budget, or the next
         * non-Range retry would be blocked for an unrelated reason.
         * <p>Only the stall charge is refunded. The total count stays
         * consumed so {@link #totalCycleLimit(long)} remains an absolute cap
         * over ALL attempts; refunding it would let a persistently
         * transient-failing upstream reconnect forever.
         *
         * @since 0.9.71+
         */
        void refundLast() {
            if (stallCycles > 0) {stallCycles--;}
        }
    }

    /** <p>Plain TCP socket (local or remote endpoint). */
    private final Socket s;
    /**
     * <p>I2P socket (the tunnel connection). Non-final so an "empty response"
     * reconnect may replace it with a fresh connection while the local browser
     * socket stays open. Only ever reassigned within {@link #run} when a
     * {@link ReconnectCallback} is installed and yields a new connection.
     * Volatile so the initial-response watchdog on the timer thread sees the
     * swap when it fires.
     */
    private volatile I2PSocket i2ps;
    /** <p>Synchronization lock for socket access. */
    private final Object slock;
    /** <p>Lock for the finish state. */
    private final Object finishLock = new Object();
    /** <p>True once the session has finished. */
    private volatile boolean finished;
    /** <p>Data to send over I2P before normal forwarding starts. */
    private final byte[] initialI2PData;
    /** <p>Data to send over TCP before normal forwarding starts. */
    private final byte[] initialSocketData;
    /** <p>When runner started up. */
    private final long startedOn;
    /** <p>The I2P sockets this session opened. */
    private final List<I2PSocket> sockList;
    /** <p>If we die before receiving any data, run this job. */
    private final Runnable onTimeout;
    /** <p>Callback run when the session fails. */
    private final FailCallback _onFail;
    /** <p>Callback run when the session succeeds. */
    private SuccessCallback _onSuccess;
    /** <p>Optional reconnect callback for the empty-response retry; null = never retry. */
    private ReconnectCallback _reconnectCallback;
    /**
     * <p>Total bytes sent to I2P.
     * <p>One writer: the two forwarder threads each hold a fixed {@code _toI2P},
     * so the {@code _toI2P} branch gives this field exactly one writer thread and
     * {@link #totalReceived} the other, and neither increment can race itself. The
     * {@code volatile} is for the readers on the completion and failure paths.
     */
    private volatile long totalSent;
    /**
     * <p>Total bytes received from I2P.
     * <p>One writer, the forwarder whose {@code _toI2P} is false - see
     * {@link #totalSent} for how the two forwarders split the fields.
     */
    private volatile long totalReceived;
    /**
     * <p>Epoch-ms the receive forward last went silent mid-body, 0 when no stall
     * is awaiting a resume. Set where the read timeout ends a streaming body and
     * cleared by the first byte that arrives afterwards, so the gap measures the
     * resume itself - the part of a stalled download a browser waits for.
     *
     * @since 0.9.72+
     */
    private volatile long _bodyStalledMs;
    /** <p>Prevent the no-data failure callback from firing more than once across
     * the synchronous completion block and the exception/finally paths. */
    private boolean _noDataHandled;
    /**
     * <p>Sliding anchor: epoch-ms of the most recent request-side write upstream.
     * Refreshed by the toI2P forwarder so a slow upload never trips the
     * initial-response deadline; reset on each empty-response re-send.
     */
    private volatile long _lastRequestWriteMs;
    /** <p>Epoch-ms of the first response byte, 0 until one arrives; retires the
     * initial-response watchdog permanently. */
    private volatile long _firstByteMs;
    /**
     * <p>One-shot latch per request attempt so a fired deadline does not warn
     * and close again every watchdog tick; cleared when the anchor slides or
     * a re-send starts a new attempt.
     */
    private volatile boolean _initialDeadlineFired;
    /**
     * <p>One-shot latch per request attempt: set when the early reconnect race
     * has been launched, cleared when a request is (re-)written so every
     * fresh attempt may race once.
     */
    private volatile boolean _earlyRaceFired;
    /**
     * <p>Early-race winner handed from the race thread to run()'s empty-response
     * loop; null unless a fresh socket beat the silent primary. Cleared on
     * adoption or in run()'s finally.
     */
    private volatile RaceWin _earlyRaceWin;
    /**
     * <p>Attempt generation token, bumped on every request (re-)write. The race
     * thread captures it at launch and only publishes its winner while the
     * generation is unchanged, so a win for a retired attempt can never be
     * adopted nor close the wrong socket.
     * <p>
     * Atomic because two threads bump it: {@code run()}'s retry loop and the
     * browser-to-I2P forwarder, which {@code run()} deliberately leaves running
     * through a retry. A lost bump leaves the race holding a generation it
     * believes is current, and it then adopts - or retires - the wrong attempt.
     */
    private final AtomicLong _attemptGen = new AtomicLong();
    /** <p>Watchdog lifecycle: set on schedule, cleared on cancel, read by the
     * timer thread so a tick racing run()'s finally cannot re-arm. */
    private volatile boolean _initialWatchdogOn;
    /** <p>Watchdog for the initial connection, kept for cancelling. */
    private volatile SimpleTimer2.TimedEvent _initialWatchdog;
    /** <p>Watchdog for a stalled browser-facing write, kept for cancelling. */
    private volatile SimpleTimer2.TimedEvent _writeWatchdog;
    /** <p>Keep I2P socket alive after data transfer. */
    protected volatile boolean _keepAliveI2P;
    /** <p>Keep local socket alive after data transfer. */
    protected volatile boolean _keepAliveSocket;
    /** <p>Executor for submitting tasks; null = fallback to new Thread. */
    private volatile Executor _runnerExecutor;
    /** <p>Forwarder copying data to I2P. */
    private volatile StreamForwarder toI2P;
    /** <p>Forwarder copying data from I2P. */
    private volatile StreamForwarder fromI2P;

    /**
     * <p>For use in new constructor.
     */
    public interface FailCallback {
        /**
         * <p>Notified when the tunnel ends without delivering any payload beyond
         * the initial data, so a dead connection stays distinguishable from a
         * completed one.
         *
         * @param e the failure cause, or null for a clean empty transfer
         */
        public void onFail(Exception e);
    }

    /**
     * <p>Callback interface for successful tunnel operation completion.
     */
    public interface SuccessCallback {
        /** <p>Called on successful completion. */
        public void onSuccess();
    }

    /**
     * <p>Callback for reconnecting via a second route when the first attempt
     * completes with zero upstream bytes, or dies mid-body with an incomplete
     * Content-Length response (Range resume).
     * <p>Used by the HTTP client proxy to transparently retry an idempotent
     * GET/HEAD against a fresh I2P connection (a new tunnel) without tearing
     * down the browser socket (a silent zero-byte close becomes
     * {@code NS_ERROR_NET_EMPTY_RESPONSE} for the browser. A mid-body death
     * would truncate a download). The runner keeps the local socket open across
     * attempts; the callback supplies each new connection (or null to stop).
     *
     * @since 0.9.62
     */
    public interface ReconnectCallback {
        /**
         * <p>Supply the connection an empty or truncated response is retried on.
         *
         * @param cause the cause of the empty or mid-body completion, or null
         * @return a freshly connected I2P socket to retry on, or null to give up
         */
        public I2PSocket reconnect(Exception cause);

        /**
         * <p>Why the last {@link #reconnect(Exception)} returned null, in words for the
         * log, or null when the callback has nothing to add.
         * <p>A null return ends a body resume and leaves the browser a truncated entity,
         * and the row reporting it is the only trace of the decision. The callback knows
         * which of its branches refused - the browser hung up, the connect budget ran
         * out, the deadline passed - and the runner does not, so without this the row
         * names the outcome and leaves the cause to Info lines that are off by default.
         *
         * @return the reason for the most recent refusal, or null if none was recorded
         * @since 0.9.72+
         */
        public default String reconnectDeclineReason() {return null;}

        /**
         * <p>Open one or two sockets for an empty-response retry. Two sockets are
         * raced by the runner (first response byte wins) so a dest that black-holes
         * one tunnel path still recovers on the alternate. The default opens a
         * single socket via {@link #reconnect(Exception)} so existing callbacks
         * keep working unchanged.
         *
         * @param cause the cause of the empty completion, or null
         * @return 1–2 freshly connected sockets (index 0 is primary), or null to give up
         * @since 0.9.71+
         */
        public default I2PSocket[] reconnectPair(Exception cause) {
            I2PSocket s = reconnect(cause);
            return s == null ? null : new I2PSocket[]{s};
        }

        /**
         * <p>Open one or two sockets for an empty-response retry, with the
         * runner's verdict on whether a second socket is worth paying for.
         * <p>The runner has already decided the race is spent for this attempt
         * ({@link I2PTunnelRunner#emptyRaceAllowed(boolean, int)}), and a
         * callback that races on its own budget alone will keep opening pairs
         * to a destination that has answered empty on every pair so far.
         * Implementations that hold a dual-race path should honour
         * {@code mayRace} and open one socket when it is false; the default
         * ignores it, because a callback that never races has nothing to
         * decline.
         *
         * @param mayRace true if a second socket is worth opening for this cycle
         * @param cause the cause of the empty completion, or null
         * @return 1-2 freshly connected sockets (index 0 is primary), or null to give up
         * @since 0.9.72+
         */
        public default I2PSocket[] reconnectPair(boolean mayRace, Exception cause) {
            if (mayRace) {return reconnectPair(cause);}
            I2PSocket s = reconnect(cause);
            return s == null ? null : new I2PSocket[]{s};
        }

        /**
         * <p>Release any per-dest permit held for a dual-race's secondary socket.
         * Called by the runner as soon as the race settles (winner chosen or
         * both legs failed) so the extra permit is not held for the download.
         * Default no-op for single-socket callbacks.
         *
         * @since 0.9.71+
         */
        public default void releaseRacePermit() { /* no extra permit */ }
    }

    /**
     * <p>Starts itself.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @deprecated use FailCallback constructor
     */
    @Deprecated
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData, List<I2PSocket> sockList) {
        this(s, i2ps, slock, initialI2PData, null, sockList, null, null, false, false, true);
    }

    /**
     * <p>Starts itself.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @deprecated use FailCallback constructor
     */
    @Deprecated
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                           byte[] initialSocketData, List<I2PSocket> sockList) {
        this(s, i2ps, slock, initialI2PData, initialSocketData, sockList, null, null, false, false, true);
    }

    /**
     * <p>Starts itself.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @param onTimeout May be null. If non-null and no data (except initial data) was received,
     * it will be run before closing s.
     * @deprecated use FailCallback constructor
     */
    @Deprecated
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                           List<I2PSocket> sockList, Runnable onTimeout) {
        this(s, i2ps, slock, initialI2PData, null, sockList, onTimeout, null, false, false, true);
    }

    /**
     * <p>Starts itself.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @param onTimeout May be null. If non-null and no data (except initial data) was received,
     * it will be run before closing s.
     * @deprecated use FailCallback constructor
     */
    @Deprecated
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                           byte[] initialSocketData, List<I2PSocket> sockList, Runnable onTimeout) {
        this(s, i2ps, slock, initialI2PData, initialSocketData, sockList, onTimeout, null, false, false, true);
    }

    /**
     * <p>Recommended new constructor. Does NOT start itself. Caller must call start().
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     *                 Will synchronize on slock when removing.
     * @param onFail May be null. If non-null and no data (except initial data) was received,
     *               it will be run before closing s.
     */
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                           byte[] initialSocketData, List<I2PSocket> sockList, FailCallback onFail) {
        this(s, i2ps, slock, initialI2PData, initialSocketData, sockList, onFail, false);
    }

    /**
     * <p>With keepAlive args. Does NOT start itself. Caller must call start().
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     *                 Will synchronize on slock when removing.
     * @param onFail May be null. If non-null and no data (except initial data) was received,
     *               it will be run before closing s.
     * @param keepAliveI2P Do not close the I2P socket when done.
     * @param keepAliveSocket Do not close the local socket when done.
     *                        For client side only; must be false for server side.
     *                        NO data will be forwarded from the socket to the i2psocket other than
     *                        initialI2PData if this is true.
     */
    public I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                           byte[] initialSocketData, List<I2PSocket> sockList, FailCallback onFail,
                           boolean keepAliveI2P, boolean keepAliveSocket) {
        this(s, i2ps, slock, initialI2PData, initialSocketData, sockList, null, onFail, keepAliveI2P, keepAliveSocket, false);
    }

    /**
     * <p>Base constructor.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @param onFail run when the transfer ends early; takes precedence over onTimeout
     * @param shouldStart should thread be started in constructor (bad, false recommended)
     */
    private I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                            byte[] initialSocketData, List<I2PSocket> sockList,
                            FailCallback onFail, boolean shouldStart) {
        this(s, i2ps, slock, initialI2PData, initialSocketData, sockList, null, onFail, false, false, shouldStart);
    }

    /**
     * <p>Base constructor with keepAlive args.
     *
     * @param s the local socket, non-null
     * @param i2ps the I2P socket carrying the tunnel, non-null
     * @param slock the socket lock, non-null
     * @param initialI2PData may be null
     * @param initialSocketData may be null
     * @param sockList may be null. Caller must add i2ps to the list! It will be removed here on completion.
     * Will synchronize on slock when removing.
     * @param onTimeout May be null. If non-null and no data (except initial data) was received,
     * it will be run before closing s.
     * @param onFail run when the transfer ends early; takes precedence over onTimeout
     * @param keepAliveI2P Do not close the I2P socket when done.
     * @param keepAliveSocket Do not close the local socket when done.
     * For client side only; must be false for server side.
     * NO data will be forwarded from the socket to the i2psocket other than
     * initialI2PData if this is true.
     * @param shouldStart should thread be started in constructor (bad, false recommended)
     */
    private I2PTunnelRunner(Socket s, I2PSocket i2ps, Object slock, byte[] initialI2PData,
                            byte[] initialSocketData, List<I2PSocket> sockList, Runnable onTimeout,
                            FailCallback onFail,
                            boolean keepAliveI2P, boolean keepAliveSocket,
                            boolean shouldStart) {
        this.sockList = sockList;
        this.s = s;
        this.i2ps = i2ps;
        this.slock = slock;
        this.initialI2PData = initialI2PData;
        this.initialSocketData = initialSocketData;
        this.onTimeout = onTimeout;
        _onFail = onFail;
        startedOn = Clock.getInstance().now();
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        _keepAliveI2P = keepAliveI2P;
        _keepAliveSocket = keepAliveSocket;
        if (_log.shouldLog(Log.INFO)) {_log.info("I2PTunnelRunner started");}
        _runnerId = _runnerNames.acquire();
        if (shouldStart) {
            setName("TunRun" + _runnerNames.suffix(_runnerId));
            start();
        }
    }

    /**
     * <p>Returns the timestamp when this runner started.
     * <p>
     * This value is set at construction time and represents when the runner
     * was created, not when it started executing.
     * </p>
     *
     * @return the timestamp in milliseconds since epoch when this runner was created
     */
    public long getStartedOn() {return startedOn;}

    /**
     * <p>Sets a callback to be invoked on successful data transfer.
     * <p>
     * The callback is invoked after the first byte of data is received from
     * the destination, not when the entire transfer completes. Only one of
     * SuccessCallback, onTimeout, or onFail will be called.
     * </p>
     *
     * @param sc the callback to invoke on success, may be null
     */
    public void setSuccessCallback(SuccessCallback sc) {
        _onSuccess = sc;
    }

    /**
     * <p>Set the reconnect callback used for the empty-response retry.
     * <p>When set, and this is a no-request-body transfer (GET/HEAD, i.e. the
     * {@code toI2P} forwarder was never started) that completes with zero
     * upstream bytes, {@link #run} will call the callback to obtain a fresh
     * I2P socket and re-drive the request on it, keeping the local browser
     * socket open. The same callback is used for mid-body Range resume when a
     * partial Content-Length body was already delivered. Only the
     * {@link #onNoDataFailure(Exception)} path triggers an <em>empty</em>
     * reconnect; a mid-body death with {@code totalReceived > 0} triggers
     * {@link #resumeIncompleteBody(OutputStream)} instead. A genuine non-empty
     * completion (full body, or no Content-Length to resume) never reconnects.
     *
     * @param rc the callback, or null to disable reconnects
     * @since 0.9.62
     */
    public void setReconnectCallback(ReconnectCallback rc) {
        _reconnectCallback = rc;
    }

    /**
     * <p>Set the executor for submitting forwarder tasks.
     * When null (default), forwarders use a fallback thread.
     *
     * @param exec the executor to run forwarders on, or null for the fallback thread
     */
    public void setExecutor(Executor exec) { _runnerExecutor = exec; }

    /**
     * <p>The tunnel's runner executor (set by {@link #setExecutor}), or null
     * when the runner will spawn a dedicated thread instead.
     *
     * @return the executor, or null
     * @since 0.9.71+
     */
    Executor getRunnerExecutor() { return _runnerExecutor; }

    /**
     * <p>Gets the TCP socket input stream.
     * <p>
     * This method is protected to allow subclasses to override socket access
     * for testing or special handling (e.g., SSL unwrapping).
     * </p>
     *
     * @return the TCP socket's input stream
     * @throws IOException if the socket is closed
     */
    protected InputStream getSocketIn() throws IOException { return s.getInputStream(); }

    /**
     * <p>Gets the TCP socket output stream.
     *
     * @return the TCP socket's output stream
     * @throws IOException if the socket is closed
     */
    protected OutputStream getSocketOut() throws IOException { return s.getOutputStream(); }

    /**
     * <p>Checks if the I2P socket should be kept open after data transfer.
     * <p>
     * On the client side, this is true only if the browser and server both
     * support HTTP keep-alive. On the server side, it's true only if the
     * client supports keep-alive.
     * </p>
     *
     * @return true if the I2P socket should remain open for reuse
     */
    boolean getKeepAliveI2P() {return _keepAliveI2P;}

    /**
     * <p>Checks if the local socket should be kept open after data transfer.
     * <p>
     * Usually true for client-side connections (browser to proxy).
     * Always false for server-side connections (I2P to local service).
     * </p>
     *
     * @return true if the local socket should remain open for reuse
     */
    boolean getKeepAliveSocket() {return _keepAliveSocket;}

    /**
     * <p>The DoneCallback for the I2P socket.
     */
    public void streamDone() {
        if (_keepAliveSocket && fromI2P != null) {
            // we are client-side
            // tell the from-I2P runner
            if (_log.shouldInfo()) {
                _log.info("I2P client stream closed by peer -> Total received: " + totalReceived + " bytes");
            }
            fromI2P.done = true;
        } else if (_keepAliveI2P && toI2P != null) {
            // we are server-side - tell the to-I2P runner
            if (_log.shouldInfo()) {
                _log.info("I2P server stream closed by peer -> Total sent: " + totalSent + " bytes");
            }
            toI2P.done = true;
        } else {
            if (_log.shouldInfo()) {_log.info("I2P stream closed prematurely");}
        }
    }

    /**
     * <p>Invoke the no-data failure callback when a transfer completes (or aborts)
     * without delivering any bytes from the I2P peer.
     * <p>This is the single choke point behind the "empty response" class of bugs:
     * without it, a connection that is established to the proxy but never yields an
     * upstream byte (server unresponsive, reset before first data, or the executor
     * rejecting the forwarder) would end by closing the local socket with nothing
     * written, which the browser reports as {@code NS_ERROR_NET_EMPTY_RESPONSE}.
     * The HTTP client runner wires its {@link FailCallback} to a handler that
     * writes a well-formed HTTP error page to the browser socket before closing;
     * this is what turns a silent empty close into a surfaced 5xx. The base
     * implementation simply dispatches to the configured {@link FailCallback} or
     * {@link #onTimeout}.
     * <p>Safe to call from any completion or exception path; {@link #_noDataHandled}
     * guarantees the callback runs at most once even when several paths race.
     * Run even when {@code totalSent > 0} (post body) — the absence of a response
     * is still a failure. Never run when any upstream bytes were received.
     *
     * @since 0.9.62
     */
    protected void onNoDataFailure() { onNoDataFailure(null); }

    /**
     * <p>Invoke the no-data failure callback with an optional cause.
     *
     * @param e the failure cause, or {@code null} for a clean empty transfer
     * @since 0.9.62
     */
    protected void onNoDataFailure(Exception e) {
        if (!shouldFireNoDataFailure(totalReceived, _noDataHandled)) {return;}
        synchronized (this) {
            if (_noDataHandled) {return;}
            _noDataHandled = true;
        }
        if (_log.shouldLog(Log.DEBUG)) {
            _log.debug("No data received from peer" + (e != null ? " (" + e + ")" : "") +
                       " -> Invoking failure callback, totalSent: " + totalSent);
        }
        if (_onFail != null) {
            _onFail.onFail(e);
        } else if (onTimeout != null) {
            onTimeout.run();
        }
    }

    /**
     * <p>Whether a transfer with the given upstream byte count and handling state
     * should trigger the no-data failure callback.
     * <p>This is the decision behind the "empty response" fix: the failure callback
     * must fire iff no upstream bytes were received (an empty transfer is still a
     * failure even when a POST body was sent upstream) and the callback has not
     * already fired for this transfer. Extracted as a pure static predicate so the
     * empty-response contract is unit-testable without a router or live socket.
     *
     * @param totalReceived upstream bytes received from the I2P peer
     * @param handled whether the no-data failure has already been signalled
     * @return true if the failure callback should fire
     * @since 0.9.62
     */
    static boolean shouldFireNoDataFailure(long totalReceived, boolean handled) {
        return totalReceived <= 0 && !handled;
    }

    /**
     * <p>Whether an empty-upstream transfer should be retried on a fresh I2P connection.
     * <p>The HTTP client proxy re-sends an idempotent (GET/HEAD) request against a fresh
     * I2P connection after a transfer that produced no upstream bytes, instead of closing
     * the browser socket with nothing (which the browser reports as
     * {@code NS_ERROR_NET_EMPTY_RESPONSE}). Reconnecting is only justified when the
     * transfer was genuinely empty: once the peer has reported a complete HTTP response
     * (even a definitive error such as a 5xx), {@code totalReceived} is positive and a
     * reconnect is both pointless and harmful - it re-drives a request the outproxy already
     * answered, contributing to the very congestion behind slow/failed streams. Guarding
     * on <em>upstream bytes actually received</em> (rather than bytes written to the
     * browser) is essential: a response whose browser write threw (e.g. {@code Pipe
     * closed}) still counts as received, so it must terminate, not retry.
     *
     * @param totalReceived upstream bytes received from the I2P peer since reconnect reset
     * @param hasReconnectCallback whether a reconnect callback is installed
     * @param retryableRequest whether the buffered request is an idempotent, body-less GET/HEAD
     * @return true if the transfer should be retried on a fresh connection
     * @since 0.9.62
     */
    static boolean shouldReconnectEmptyResponse(long totalReceived, boolean hasReconnectCallback,
                                                boolean retryableRequest) {
        return totalReceived <= 0 && hasReconnectCallback && retryableRequest;
    }

    /**
     * <p>Whether an incomplete Content-Length body should be resumed via HTTP Range
     * on a fresh I2P connection (new tunnel).
     * <p>Used when the browser has already been sent response headers with a
     * definite Content-Length, but the upstream stream died (tunnel failure,
     * write timeout, stall) after only part of the entity arrived. I2P delays
     * are expected; the download must not be abandoned. Reconnecting with
     * {@code Range: bytes=N-} fetches only the remainder so the browser-visible
     * byte stream stays contiguous. Only GET/HEAD qualify (idempotent, no
     * request body). Resume is refused when the body cannot be spliced safely
     * (unknown length, chunked, transparent gzip decode, or headers not yet
     * emitted — the latter is the empty-response case handled instead).
     *
     * @param bodyReceived entity-body bytes already delivered to the browser
     * @param dataExpected original response Content-Length, or -1 if unknown
     * @param hasReconnectCallback whether a reconnect callback is installed
     * @param retryableRequest whether the buffered request is an idempotent GET/HEAD
     * @param canRangeResume whether the response stream can safely splice (see
     *                       {@code HTTPResponseOutputStream.canRangeResume()})
     * @return true if the transfer should resume on a fresh connection
     * @since 0.9.71+
     */
    static boolean shouldResumeIncompleteBody(long bodyReceived, long dataExpected,
                                              boolean hasReconnectCallback,
                                              boolean retryableRequest,
                                              boolean canRangeResume) {
        return canRangeResume
               && dataExpected > 0
               && bodyReceived >= 0
               && bodyReceived < dataExpected
               && hasReconnectCallback
               && retryableRequest;
    }

    /**
     * <p>Whether a non-Range full re-request is safe after a transient status
     * (408/502/503/504) aborted a Range resume attempt.
     * <p>Used by the resume loop instead of {@link #shouldResumeIncompleteBody}
     * while the fallback is pending: the response stream's header-written
     * state was reset when it swallowed the failed resume headers, so the
     * Range-specific {@code canRangeResume} gate can no longer pass even
     * though headers and a partial body were already delivered to the
     * browser. The remaining requirements are the same splice invariants —
     * a definite Content-Length so the delivered prefix is known, and an
     * incomplete body so there is still something to fetch. The caller
     * (resume loop entry) has already required a reconnect callback and an
     * idempotent GET/HEAD.
     *
     * @param bodyReceived entity-body bytes already delivered to the browser
     * @param dataExpected original response Content-Length, or -1 if unknown
     * @return true if a fresh full-entity request may be issued
     * @since 0.9.71+
     */
    static boolean shouldFallbackFullBody(long bodyReceived, long dataExpected) {
        return dataExpected > 0
               && bodyReceived >= 0
               && bodyReceived < dataExpected;
    }

    /**
     * <p>Rewrite a buffered GET/HEAD request to resume at {@code start} via a
     * Range header, replacing any Range the browser already sent.
     * <p>The header is inserted immediately before the terminating blank line
     * of the header block. {@code start <= 0} returns the request unchanged
     * (full entity; no Range needed). A request with no header terminator is
     * returned unchanged rather than corrupted.
     *
     * @param request the raw request bytes (request-line + headers), may be null
     * @param start first byte offset of the remaining entity (inclusive)
     * @return a new request array with the Range header, or the original when
     *         no rewrite applies; never null if {@code request} is non-null
     * @since 0.9.71+
     */
    static byte[] withRangeHeader(byte[] request, long start) {
        if (request == null || start <= 0) {return request;}
        int end = indexOfHeaderEnd(request);
        if (end < 0) {return request;}
        // Strip any existing Range lines so the resume offset is authoritative.
        byte[] base = stripRangeHeader(request, end);
        end = indexOfHeaderEnd(base);
        if (end < 0) {return base;}
        byte[] range = DataHelper.getASCII("Range: bytes=" + start + "-\r\n");
        // end points at the \r of the first CRLF in the terminating CRLFCRLF;
        // insert after that CRLF so the new header is a full line before the blank.
        int insertAt = end + 2;
        if (insertAt > base.length) {return base;}
        byte[] out = new byte[base.length + range.length];
        System.arraycopy(base, 0, out, 0, insertAt);
        System.arraycopy(range, 0, out, insertAt, range.length);
        System.arraycopy(base, insertAt, out, insertAt + range.length, base.length - insertAt);
        return out;
    }

    /**
     * <p>Return {@code request} with every {@code Range:} header line removed —
     * the non-Range fallback form re-requested after a transient status
     * (408/502/503/504) aborts a Range resume. The response then starts at
     * byte 0, and the resume stream drops the already-delivered prefix so the
     * splice stays seamless.
     *
     * @param request the raw request bytes (request-line + headers), may be null
     * @return a copy without Range lines (original array when none present);
     *         null if {@code request} is null
     * @since 0.9.71+
     */
    static byte[] withoutRangeHeader(byte[] request) {
        if (request == null) {return null;}
        int end = indexOfHeaderEnd(request);
        if (end < 0) {return request;}
        return stripRangeHeader(request, end);
    }

    /**
     * <p>Index of the first {@code \r\n\r\n} (or {@code \n\n}) header terminator.
     *
     * @param data request or header bytes, may be null
     * @return index of the first byte of the terminator, or -1 if absent
     */
    private static int indexOfHeaderEnd(byte[] data) {
        if (data == null) {return -1;}
        for (int i = 0; i < data.length - 1; i++) {
            if (data[i] == '\r' && data[i + 1] == '\n') {
                if (i + 3 < data.length && data[i + 2] == '\r' && data[i + 3] == '\n') {
                    return i;
                }
            } else if (data[i] == '\n' && data[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /**
     * <p>Return a copy of {@code request} with any {@code Range:} header line removed.
     * Only lines before the header terminator are considered.
     *
     * @param request raw request bytes
     * @param headerEnd index from {@link #indexOfHeaderEnd(byte[])}
     * @return request without Range lines (new array if stripped, else original)
     */
    private static byte[] stripRangeHeader(byte[] request, int headerEnd) {
        // Scan header lines (after the request line) for a case-insensitive "Range:".
        int lineStart = 0;
        for (int i = 0; i < headerEnd; i++) {
            boolean eol = (request[i] == '\n')
                || (request[i] == '\r' && i + 1 < headerEnd && request[i + 1] == '\n');
            if (!eol) {continue;}
            int lineEnd = i + 1;
            if (request[i] == '\r') {lineEnd = i + 2;}
            if (isRangeHeaderLine(request, lineStart, lineEnd)) {
                byte[] out = new byte[request.length - (lineEnd - lineStart)];
                System.arraycopy(request, 0, out, 0, lineStart);
                System.arraycopy(request, lineEnd, out, lineStart, request.length - lineEnd);
                return out;
            }
            lineStart = lineEnd;
            if (request[i] == '\r') {i++;}
        }
        return request;
    }

    /**
     * <p>Whether {@code [start, end)} is a {@code Range:} header line (not the request line).
     *
     * @param data the request bytes, including the request line
     * @param start first byte of the line
     * @param end one past the line (including CRLF)
     * @return true if the line starts with {@code Range:} ignoring ASCII case
     */
    private static boolean isRangeHeaderLine(byte[] data, int start, int end) {
        final byte[] prefix = { 'r', 'a', 'n', 'g', 'e', ':' };
        if (end - start <= prefix.length) {return false;}
        for (int i = 0; i < prefix.length; i++) {
            byte b = data[start + i];
            if (b >= 'A' && b <= 'Z') {b += 32;}
            if (b != prefix[i]) {return false;}
        }
        return true;
    }

    /** <p>GET request prefix for proxy mode. */
    private static final byte[] GET = { 'G', 'E', 'T', ' ' };
    /** <p>HEAD request prefix for proxy mode. */
    private static final byte[] HEAD = { 'H', 'E', 'A', 'D', ' ' };
    /** <p>POST request prefix for proxy mode. */
    private static final byte[] POST = { 'P', 'O', 'S', 'T', ' ' };
    /** <p>PUT request prefix for proxy mode. */
    private static final byte[] PUT = { 'P', 'U', 'T', ' ' };

    /**
     * <p>Whether the buffered initial request is safe to re-send on a fresh connection
     * in the "empty response" retry.
     * <p>A request is retryable iff it is idempotent and carries no streamed body, so
     * re-sending it cannot duplicate a submission or split a byte stream mid-body. Only
     * GET and HEAD qualify: they have no request body by definition and repeating them
     * is safe. The leading ASCII method token is compared case-insensitively because
     * {@code initialI2PData} holds the raw request bytes as the browser sent them. This
     * mirrors the {@link #POST}/{@link #PUT} guard used when deciding whether to flush
     * the initial packet before the body arrives, and is deliberately independent of the
     * reconnect callback so a future caller cannot enable re-sends for a POST/PUT.
     *
     * @param initialData the buffered request (request-line + headers), may be null
     * @return true if the request starts with {@code GET} or {@code HEAD}
     * @since 0.9.62
     */
    static boolean isRetryableRequest(byte[] initialData) {
        return startsWithIgnoreCase(initialData, GET) || startsWithIgnoreCase(initialData, HEAD);
    }

    /**
     * <p>Entity-body progress for a mid-body Range resume. Default: no HTTP
     * response stream (server-side or non-HTTP runner) — resume never applies.
     *
     * @return body bytes delivered, content length (-1 if unknown), and whether
     *         headers were written / Range can splice; defaults disable resume
     * @since 0.9.71+
     */
    protected BodyProgress getBodyProgress() { return null; }

    /**
     * <p>Prepare the HTTP response stream to swallow the next header block
     * (mid-body Range resume). No-op when there is no response stream.
     *
     * @since 0.9.71+
     */
    protected void prepareBodyResume() { /* no HTTP response stream */ }

    /**
     * <p>Snapshot of body-delivery progress used by {@link #shouldResumeIncompleteBody}.
     *
     * @since 0.9.71+
     */
    protected static final class BodyProgress {
        /** <p>Entity-body bytes already written to the browser. */
        public final long bodyReceived;
        /** <p>Original Content-Length, or -1 if unknown. */
        public final long contentLength;
        /** <p>Whether the first response headers were emitted to the browser. */
        public final boolean headerWritten;
        /** <p>Whether a Content-Length body can be safely spliced (not gzip, etc.). */
        public final boolean canRangeResume;

        /**
         * <p>Capture a snapshot of body-delivery progress.
         *
         * @param bodyReceived entity-body bytes already written to the browser
         * @param contentLength original Content-Length, or -1 if unknown
         * @param headerWritten whether the first response headers already went
         *                      to the browser
         * @param canRangeResume whether a Content-Length body can be safely
         *                       spliced (not gzip, etc.)
         */
        public BodyProgress(long bodyReceived, long contentLength,
                            boolean headerWritten, boolean canRangeResume) {
            this.bodyReceived = bodyReceived;
            this.contentLength = contentLength;
            this.headerWritten = headerWritten;
            this.canRangeResume = canRangeResume;
        }
    }

    /**
     * <p>Re-drive the I2P→browser forwarder inline after a reconnect, waiting up
     * to the standard 180s for completion (same policy as the initial run).
     *
     * @param out browser-facing output stream (possibly HTTP-filtered)
     * @param i2pin input stream of the current I2P socket (updated field preferred)
     * @since 0.9.71+
     */
    private void redriveReceiveForwarder(OutputStream out, InputStream i2pin) {
        finished = false;
        InputStream pin = i2pin;
        // Preserve the caller-provided stream: the dual-race winner's pushback
        // wrapper still holds the first response byte unread, and reacquiring a
        // fresh socket stream would discard it, corrupting the response header.
        // Only reacquire when the caller supplied nothing.
        try {
            pin = pickRedriveStream(i2pin, i2ps);
        } catch (IOException ioe) {
            if (_log.shouldDebug()) {
                _log.debug("Re-acquiring I2P socket stream failed -> " +
                           "Falling back to caller-provided stream", ioe);
            }
        }
        fromI2P = new StreamForwarder(pin, out, false, _onSuccess);
        fromI2P.run();
        synchronized (finishLock) {
            long endTime = System.currentTimeMillis() + 3*60*1000;
            while (!finished) {
                long remaining = endTime - System.currentTimeMillis();
                if (remaining <= 0) {finished = true; finishLock.notifyAll(); break;}
                try {finishLock.wait(Math.min(remaining, 5000));}
                catch (InterruptedException ie) {Thread.currentThread().interrupt(); finished = true; break;}
            }
        }
    }

    /**
     * <p>Choose the stream a re-driven receive forwarder reads from.
     * <p>The caller-provided stream always wins when present: the dual-race
     * winner is delivered as a {@link PushbackInputStream} whose buffer holds
     * the first response byte the race already consumed, and reacquiring
     * {@code sock.getInputStream()} would start past that byte, truncating
     * the response header. A fresh socket stream is used only when the
     * caller supplied none.
     *
     * @param supplied caller-provided stream (race winner's pushback wrapper
     *                 or a fresh socket stream), may be null
     * @param sock current I2P socket to reacquire from, may be null
     * @return {@code supplied} when non-null; otherwise {@code sock}'s input
     *         stream; otherwise null
     * @throws IOException if {@code sock} cannot open its input stream
     * @since 0.9.71+
     */
    static InputStream pickRedriveStream(InputStream supplied, I2PSocket sock) throws IOException {
        if (supplied != null) {return supplied;}
        if (sock != null) {return sock.getInputStream();}
        return null;
    }

    /**
     * <p>Winner of a dual-race empty retry: the socket that produced the first
     * response byte, with a pushback stream that still holds that byte so the
     * forwarder never loses the head of the response.
     */
    static final class RaceWin {
        /** <p>The socket that won the race, and so holds the connection the caller must use. */
        final I2PSocket sock;
        /** <p>The winning socket's pushback stream, positioned before the response byte. */
        final InputStream in;

        /**
         * <p>Bind a winning socket to the stream that reads its response.
         *
         * @param sock the socket that produced the first response byte
         * @param in the pushback stream over {@code sock}, holding that byte unread
         */
        RaceWin(I2PSocket sock, InputStream in) {
            this.sock = sock;
            this.in = in;
        }
    }

    /**
     * <p>Race two freshly connected sockets for an empty-response retry: write
     * the buffered request to both, then the first socket to deliver a
     * non-EOF byte wins. The loser is closed. A total failure (both empty,
     * timed out, or errored) returns null so the outer cycle can burn an
     * attempt. Pure I/O — no budget/permit decisions live here. All socket
     * cleanup happens in {@code finally}: exactly the sockets not returned
     * are closed on every exit path, including unexpected exceptions.
     *
     * @param pair two non-null sockets from {@link ReconnectCallback#reconnectPair}
     * @param request buffered request bytes, may be null (nothing to re-send)
     * @return the winner with its pushback stream, or null if neither produced data
     * @since 0.9.71+
     */
    RaceWin raceEmptyPair(I2PSocket[] pair, byte[] request) {
        final I2PSocket sockA = pair[0];
        final I2PSocket sockB = pair[1];
        final AtomicReference<RaceWin> winner = new AtomicReference<>();
        final AtomicInteger failures = new AtomicInteger();
        final CountDownLatch settled = new CountDownLatch(1);
        RaceWin win = null;
        try {
            PushbackInputStream pA;
            PushbackInputStream pB;
            try {
                pA = new PushbackInputStream(sockA.getInputStream(), 32);
                pB = new PushbackInputStream(sockB.getInputStream(), 32);
                if (request != null) {
                    // isRetryableRequest() guarantees GET/HEAD — no body, flush is safe.
                    OutputStream outA = sockA.getOutputStream();
                    outA.write(request);
                    outA.flush();
                    OutputStream outB = sockB.getOutputStream();
                    outB.write(request);
                    outB.flush();
                }
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {_log.warn("Preparing the sockets for the first-byte race failed -> " +
                                                  "Abandoning the race" + Log.errorWords(ioe));}
                return null;
            }
            final PushbackInputStream inA = pA;
            final PushbackInputStream inB = pB;
            startRaceLeg("A", sockA, inA, winner, failures, settled);
            startRaceLeg("B", sockB, inB, winner, failures, settled);
            try {
                if (!settled.await(EMPTY_RACE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    if (_log.shouldWarn()) {_log.warn("No first byte from either socket -> Trying again (Timeout: " +
                                                      DataHelper.formatDuration(EMPTY_RACE_TIMEOUT_MS) + ")");}
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            win = winner.get();
            if (win != null && _log.shouldInfo()) {_log.info("The first-byte race selected a winner");}
            if (win == null && _log.shouldInfo()) {
                _log.info("Both legs of the first-byte race failed -> Burning this attempt" +
                          " * Settled: " + settled.getCount() + " * Failures: " + failures.get());
            }
            return win;
        } finally {
            // Close exactly what was not returned: the loser when a winner was
            // chosen, both sockets otherwise (failure, timeout, or exception).
            if (win != null) {
                closeQuietly(win.sock == sockA ? sockB : sockA);
            } else {
                closeQuietly(sockA);
                closeQuietly(sockB);
            }
        }
    }

    /**
     * <p>One race leg: read a single first byte, unread it into a pushback
     * stream, and publish the win. EOF / timeout / IOException counts as a
     * leg failure; the second failure (or overall timeout) settles the race.
     *
     * @param label "A" or "B" for log context
     * @param sock  the socket this leg is reading from (closed by caller on loss)
     * @param in    pushback stream wrapping that socket's input
     * @param winner shared winner slot (first CAS wins)
     * @param failures shared failure counter
     * @param settled counted down when the race has a winner or both legs failed
     * @since 0.9.71+
     */
    private void startRaceLeg(String label, final I2PSocket sock, final PushbackInputStream in,
                              final AtomicReference<RaceWin> winner,
                              final AtomicInteger failures, final CountDownLatch settled) {
        Runnable leg = new Runnable() {
            @Override
            public void run() {
                try {
                    int b = in.read();
                    if (b >= 0) {
                        in.unread(b);
                        if (winner.compareAndSet(null, new RaceWin(sock, in))) {
                            settled.countDown();
                            return;
                        }
                    }
                } catch (IOException ioe) {
                    if (_log.shouldDebug()) {_log.debug("First-byte race leg " + label + " failed -> " + ioe.getMessage());}
                }
                if (failures.incrementAndGet() >= 2) {
                    settled.countDown();
                }
            }
        };
        // threadnames: suffix=2 - the labels are A, B, E0, E1
        Thread t = new Thread(leg, "EmptyRace" + label);
        t.setDaemon(true);
        t.start();
    }

    /**
     * <p>Closes a socket, ignoring any error.
     *
     * @param sock the socket to close, may be null
     */
    private static void closeQuietly(I2PSocket sock) {
        if (sock == null) {return;}
        try {sock.close();} catch (IOException ioe) {/* ignored */}
    }

    /**
     * <p>Sleeps, reporting whether interrupted.
     *
     * @param delayMs how long to sleep, in ms
     * @return true if the sleep was interrupted
     */
    private static boolean sleepQuietly(long delayMs) {
        if (delayMs <= 0) {return true;}
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * <p>The row for a body resume the callback refused, naming why it refused.
     * <p>Split out and package-visible so the wording, the arrow and the fallback clause
     * can be pinned without a browser, a socket or a runner. The cause goes after the
     * arrow because the byte counts on the first line are the event, and the one thing a
     * reader at 3am cannot tell from them is whether the browser hung up or we could not
     * open another stream.
     *
     * @param received entity bytes already handed to the browser
     * @param total the entity size the response promised, -1 when it promised none
     * @param reason why the callback refused, from {@link
     *               ReconnectCallback#reconnectDeclineReason()}, or null for none
     * @return the row, with the cause after the arrow
     * @since 0.9.72+
     */
    static String bodyResumeDeclineRow(long received, long total, String reason) {
        String why = reason == null || reason.isEmpty()
                     ? "No replacement stream was opened"
                     : reason;
        return "Body-resume reconnect declined at " + received + '/' + total +
               " bytes -> " + why;
    }

    /**
     * <p>The transport's per-packet stall budget as configured, or the default when the
     * property is unset or unreadable. A value of 0 or less is honoured as "no waiting"
     * rather than falling back, so an operator who disables streaming's stall recovery
     * does not inherit a patience window this class invented.
     *
     * @param configured the raw {@link #PROP_STALL_GIVEUP_MS} value, null when unset
     * @param dflt the default to fall back to, in ms
     * @return the budget in ms, 0 or less when disabled
     * @since 0.9.72+
     */
    static long stallGiveupMs(String configured, long dflt) {
        if (configured == null) {return dflt;}
        try {
            long val = Long.parseLong(configured.trim());
            return val > 0 ? val : 0;
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /**
     * <p>How long the body has been silent, in ms, as of the moment passed in.
     * <p>The moment matters and is the whole reason this is a helper rather than an inline
     * subtraction: the silence has to be read when the resume is <em>attempted</em>, not
     * when it comes back. A reconnect attempt is this proxy's own work - a full connect
     * ladder, measured at up to 51s for one request - and the patience window that follows
     * is a share of what the transport has left of its stall budget. Measuring afterwards
     * charged the attempt to the transport and spent the window doing something else: the
     * window came out at 29-37s against the 75s the budget and its margin give, and 42
     * refused resumes were declined for 21 that were granted.
     * <p>Package-visible and static so the ordering can be pinned without a runner.
     *
     * @param lastBodyByteMs when the last body byte arrived, in ms since the epoch, or 0
     *                       when no body byte has arrived at all
     * @param nowMs the moment to measure at, in ms since the epoch
     * @return ms of silence, 0 when there is no body to have gone quiet on
     * @since 0.9.72+
     */
    static long bodySilenceMs(long lastBodyByteMs, long nowMs) {
        return lastBodyByteMs > 0 ? Math.max(0, nowMs - lastBodyByteMs) : 0;
    }

    /**
     * <p>How much longer a body transfer keeps reading the stream it has after the resume
     * was refused: what the transport has left of its own stall budget, plus a margin,
     * never past the first-response deadline.
     * <p>The 30s read timeout ends the forwarder while the stream underneath is still
     * retransmitting - streaming holds an unacked packet for 90s by default and rotates
     * the outbound tunnel partway through that - so a refused resume must not end the
     * transfer on its own. The transport's remaining budget is the honest bound, which is
     * why the window shrinks as the silence already observed grows.
     *
     * @param stallGiveupMs the transport's wall-clock budget for one unacked packet, from
     *                      {@link #PROP_STALL_GIVEUP_MS}; 0 or less disables waiting
     * @param idleMs how long the body has already been silent
     * @return ms to keep reading the same stream, 0 to truncate now
     * @since 0.9.72+
     */
    static long bodyPatienceWindowMs(long stallGiveupMs, long idleMs) {
        if (stallGiveupMs <= 0) {return 0;}
        long remaining = stallGiveupMs - Math.max(0, idleMs) + BODY_PATIENCE_MARGIN_MS;
        if (remaining <= 0) {return 0;}
        return Math.min(remaining, INITIAL_RESPONSE_TIMEOUT_MS);
    }

    /**
     * <p>Whether a declined resume may be answered by waiting on the live stream at all.
     * <p>Once per transfer: the wait spends no resume attempt, so an unbounded wait would
     * let a transfer that stalls every window run on forever. A closed stream has nothing
     * left to deliver, and a zero window says the transport's budget is already spent.
     *
     * @param streamOpen true if the I2P socket is still open
     * @param alreadyWaited true if this transfer has spent its one window already
     * @param patienceMs the window from {@link #bodyPatienceWindowMs}
     * @return true to keep reading the same stream instead of truncating
     * @since 0.9.72+
     */
    static boolean mayWaitOutLiveStream(boolean streamOpen, boolean alreadyWaited,
                                        long patienceMs) {
        return streamOpen && !alreadyWaited && patienceMs > 0;
    }

    /**
     * <p>Resume an incomplete Content-Length body on a fresh I2P connection.
     * <p>Rotates to a new tunnel via {@link ReconnectCallback}, re-sends the
     * buffered GET/HEAD with {@code Range: bytes=N-} for the undelivered
     * remainder, and splices the second response body onto the browser stream
     * without re-emitting headers.  After a transient status (408/502/503/504)
     * aborts a Range attempt the stream can no longer splice, so the next
     * attempt re-requests the full entity with all Range headers stripped;
     * the fresh 200's already-delivered prefix is then dropped so the splice
     * stays seamless.  The budget is progress-based: only
     * consecutive stall cycles (no new body bytes since the previous attempt)
     * count against the size-scaled cap from {@link #stallCycleLimit(long)}
     * (baseline {@link #MAX_EMPTY_RECONNECT_CYCLES}); any forward progress
     * resets that counter so a slowly-advancing download is never abandoned
     * for lack of progress.  {@link #totalCycleLimit(long)} is an absolute
     * safety cap on total attempts regardless of progress.
     *
     * @param out browser-facing output stream
     * @since 0.9.71+
     */
    private void resumeIncompleteBody(OutputStream out) {
        if (_reconnectCallback == null || !isRetryableRequest(initialI2PData)) {return;}
        ResumeBudget budget = new ResumeBudget(I2PAppContext.getGlobalContext().clock());
        // Set after a transient 408/502/503/504 aborts a Range attempt: the
        // response stream's header-written state was reset while swallowing
        // the failed resume headers, so Range eligibility (which requires
        // headerWritten) can never become true again until a response header
        // block completes. Without this flag the next eligibility check would
        // see headerWritten==false and silently abandon the download.
        boolean nonRangeFallback = false;
        // Set once the transfer has been left on its own stream after a refused resume.
        // The wait spends no resume attempt, so it is allowed exactly once per transfer.
        boolean patienceUsed = false;
        while (true) {
            BodyProgress bp = getBodyProgress();
            if (bp == null) {return;}
            boolean resume = nonRangeFallback
                    ? shouldFallbackFullBody(bp.bodyReceived, bp.contentLength)
                    : shouldResumeIncompleteBody(bp.bodyReceived, bp.contentLength,
                            true, true, bp.headerWritten && bp.canRangeResume);
            if (!resume) {return;}
            if (!budget.tryConsume(bp.bodyReceived, bp.contentLength)) {
                if (_log.shouldWarn()) {
                    _log.warn("Body-resume budget exhausted at " + bp.bodyReceived + '/' +
                              bp.contentLength + " bytes (stalls: " + budget.getStallCycles() +
                              "; attempts: " + budget.getTotalCycles() + ')');
                }
                return;
            }
            Exception e = fromI2P != null ? fromI2P.getFailure() : null;
            if (e == null && toI2P != null) {e = toI2P.getFailure();}
            // How long the body has been silent, read BEFORE the reconnect attempt. The
            // attempt is this proxy's own work - a full connect ladder, measured at up to
            // 51s for one request - and the patience window below is a share of what the
            // transport has left of its stall budget. Reading the silence afterwards spent
            // that budget on the attempt: the window came out at 29-37s against the 75s
            // the budget and its margin give, and 42 refused resumes were declined for 21
            // that were granted.
            long idleMs = bodySilenceMs(_bodyStalledMs, Clock.getInstance().now());
            I2PSocket fresh = _reconnectCallback.reconnect(e);
            if (fresh == null) {
                String why = _reconnectCallback.reconnectDeclineReason();
                I2PAppContext ctx = I2PAppContext.getGlobalContext();
                long patienceMs = bodyPatienceWindowMs(
                        stallGiveupMs(ctx != null ? ctx.getProperty(PROP_STALL_GIVEUP_MS) : null,
                                      DEFAULT_STALL_GIVEUP_MS),
                        idleMs);
                if (mayWaitOutLiveStream(!i2ps.isClosed(), patienceUsed, patienceMs)) {
                    // The resume was refused, but this stream is still open and still
                    // retransmitting: ending the transfer here abandons a body the
                    // transport is still trying to deliver. Spend the transport's own
                    // remaining budget on it once, then truncate if nothing arrives.
                    patienceUsed = true;
                    i2ps.setReadTimeout(patienceMs);
                    bodyStat("i2ptunnel.client.bodyStreamWaited",
                             "Body transfers left on the live stream after a refused resume (count)",
                             1);
                    if (_log.shouldWarn()) {
                        _log.warn(bodyResumeDeclineRow(bp.bodyReceived, bp.contentLength, why) +
                                  "\n* Staying on the live stream for: " +
                                  DataHelper.formatDuration(patienceMs));
                    }
                    redriveReceiveForwarder(out, null);
                    continue;
                }
                if (_log.shouldWarn()) {
                    _log.warn(bodyResumeDeclineRow(bp.bodyReceived, bp.contentLength, why));
                }
                return;
            }
            if (sockList != null) {synchronized (slock) {sockList.remove(i2ps);}}
            try {i2ps.close();} catch (IOException ioe) {/* ignored */}
            i2ps = fresh;
            InputStream i2pin;
            OutputStream i2pout;
            try {
                i2pin = i2ps.getInputStream();
                i2pout = i2ps.getOutputStream();
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {_log.warn("Body-resume: opening the streams of the new connection failed -> " +
                                                  "Abandoning the resume" + Log.errorWords(ioe));}
                return;
            }
            byte[] req = nonRangeFallback
                    ? withoutRangeHeader(initialI2PData)
                    : withRangeHeader(initialI2PData, bp.bodyReceived);
            try {
                // Swallow the second response's headers before any byte arrives.
                prepareBodyResume();
                if (req != null) {
                    i2pout.write(req);
                    i2pout.flush();
                }
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {_log.warn("Body-resume: sending the " +
                        (nonRangeFallback ? "non-Range" : "Range") + " request failed -> " +
                        "Abandoning the resume" + Log.errorWords(ioe));}
                return;
            }
            if (_log.shouldInfo()) {
                _log.info("Body resume " + (nonRangeFallback ? "from byte 0 (no Range)" :
                          "from byte " + bp.bodyReceived) + '/' + bp.contentLength +
                          " on a fresh I2P socket (tunnel rotation)");
            }
            redriveReceiveForwarder(out, i2pin);
            // Transient status (408/502/503/504) on this attempt: refund the
            // stall charge and switch to (or stay in) non-Range fallback so
            // the next iteration re-requests the full entity from byte 0.
            if (wasTransientResumeFailure()) {
                nonRangeFallback = true;
                budget.refundLast();
                if (_log.shouldInfo()) {
                    _log.info("Body-resume attempt hit a transient status -> " +
                              "Falling back to a non-Range re-request");
                }
            } else {
                // Successful splice (or a genuine stall) restores Range mode:
                // a completed header block re-enables headerWritten/canRangeResume.
                nonRangeFallback = false;
            }
        }
    }

    /**
     * <p>Whether the last body-resume attempt failed with a transient status
     * (408/502/503/504) rather than a real stall.  Subclasses with an HTTP
     * response stream override this; the base runner has no stream so it
     * always returns false.
     *
     * @return true if the last resume aborted with a transient status
     * @since 0.9.71+
     */
    protected boolean wasTransientResumeFailure() { return false; }

    /**
     * <p>Whether a transient status (408/502/503/504) is currently latched on
     * the response stream — observed without clearing, unlike
     * {@link #wasTransientResumeFailure}. The resume loop clears the latch
     * when it observes the failure. The forwarder's finally-block runs first
     * and uses this peek to keep the browser stream open while the non-Range
     * fallback is still pending.
     *
     * @return true if a transient status aborted the last resume attempt
     * and the loop has not yet observed it
     * @since 0.9.71+
     */
    protected boolean hasTransientResumeFailure() { return false; }

    /**
     * <p>Whether an incomplete body is still eligible for resume — used by
     * the forwarder finally-block to keep the browser stream open. A
     * latched transient status means the non-Range fallback is still
     * pending. Closing the browser stream now would sever the splice target
     * before the loop can re-request the full entity.
     *
     * @return true if resume should run (or may still run) after this forwarder
     * @since 0.9.71+
     */
    private boolean isBodyResumePending() {
        if (_reconnectCallback == null || !isRetryableRequest(initialI2PData)) {return false;}
        BodyProgress bp = getBodyProgress();
        if (bp == null) {return false;}
        if (hasTransientResumeFailure()) {
            return shouldFallbackFullBody(bp.bodyReceived, bp.contentLength);
        }
        return shouldResumeIncompleteBody(bp.bodyReceived, bp.contentLength,
                true, true, bp.headerWritten && bp.canRangeResume);
    }

    /**
     * <p>Case-insensitive ASCII prefix match of {@code prefix} against {@code data}.
     *
     * @param data the bytes to test, may be null
     * @param prefix the byte sequence to match at the start of {@code data}
     * @return true if {@code data} is non-null, at least as long as {@code prefix}, and
     *         equals {@code prefix} ignoring ASCII case
     * @since 0.9.62
     */
    private static boolean startsWithIgnoreCase(byte[] data, byte[] prefix) {
        if (data == null || prefix == null || data.length < prefix.length) {return false;}
        for (int i = 0; i < prefix.length; i++) {
            byte b = data[i];
            // Upper-case an ASCII lower-case letter in place comparison (byte is unsigned).
            if (b >= 'a' && b <= 'z') {b -= 32;}
            if (b != prefix[i]) {return false;}
        }
        return true;
    }

    /**
     * <p>Whether this runner type arms the first-response deadline watchdog.
     * False in the base runner so idle long-lived sessions (HTTP CONNECT,
     * SOCKS, IRC, server-side tunnels) are never torn down for silence; the
     * HTTP request/response runner overrides it to true. For CONNECT the
     * remote proxy's 200 response would retire the watchdog anyway, but the
     * default keeps the deadline strictly scoped to request/response flows.
     *
     * @return true to schedule the initial-response watchdog
     * @since 0.9.71+
     */
    protected boolean trackInitialResponseDeadline() { return false; }

    /**
     * <p>Record a request-side write upstream: start (or slide, or restart) the
     * first-response deadline for the current attempt. Sliding on every
     * toI2P write keeps a slow POST upload from tripping the deadline; a
     * re-send after an empty response restarts it for the fresh attempt.
     * Clears the fired latch so the new attempt may fire independently.
     */
    void noteRequestWritten() {
        noteRequestWritten(System.currentTimeMillis());
    }

    /**
     * <p>{@link #noteRequestWritten} with an explicit timestamp (test hook).
     * Bumps the attempt generation, retiring any in-flight early race from
     * the previous attempt, and re-arms the early-race latch for the fresh
     * attempt.
     *
     * @param nowMs epoch-ms to record as the request write anchor
     */
    void noteRequestWritten(long nowMs) {
        _lastRequestWriteMs = nowMs;
        _initialDeadlineFired = false;
        _earlyRaceFired = false;
        _attemptGen.incrementAndGet();
    }

    /**
     * <p>The current attempt generation, captured by the early-race thread before
     * it races a pair and re-checked before it publishes a winner.
     *
     * @return the number of requests this runner has written so far
     * @since 0.9.72+
     */
    long attemptGeneration() {
        return _attemptGen.get();
    }

    /**
     * <p>Record the first response byte upstream: permanently retires the
     * initial-response watchdog from here on ({@link #BODY_STALL_READ_TIMEOUT_MS}
     * covers further stalling).
     */
    void noteFirstResponseByte() {
        _firstByteMs = System.currentTimeMillis();
    }

    /**
     * <p>Enforce the first-response deadline: close the I2P socket if no
     * response byte arrived within {@link #initialResponseTimeoutMs} of the
     * last request-side write. Closing the socket is what unblocks the
     * receive forwarder (a blocked read throws once the stream closes), and
     * run()'s existing empty-transfer path then invokes the no-data failure
     * callback — the single choke point — so the browser sees a proper 5xx
     * instead of an indefinite hang. At most one close per request attempt;
     * a subsequent re-send re-arms via {@link #noteRequestWritten}.
     *
     * @param nowMs current epoch-ms, from {@link java.lang.System#currentTimeMillis}
     * @return true if the socket was closed by this call
     * @since 0.9.71+
     */
    boolean checkInitialResponseDeadline(long nowMs) {
        if (_initialDeadlineFired) {return false;}
        if (!initialResponseExpired(_lastRequestWriteMs, _firstByteMs, nowMs,
                                    initialResponseTimeoutMs)) {return false;}
        // Claim the fire, then re-check: a request write may have raced in
        // between the two checks above, in which case the deadline slid and
        // this attempt must not be torn down.
        _initialDeadlineFired = true;
        if (!initialResponseExpired(_lastRequestWriteMs, _firstByteMs, nowMs,
                                    initialResponseTimeoutMs)) {
            _initialDeadlineFired = false;
            return false;
        }
        I2PSocket sock = i2ps;
        if (sock == null) {return false;}
        if (_log.shouldWarn()) {
            _log.warn("No response from peer within " + (initialResponseTimeoutMs / 1000) +
                      "s of the request write (runner " + _runnerId + "), closing I2P socket");
        }
        try {sock.close();}
        catch (IOException ioe) { /* ignored */ }
        return true;
    }

    /**
     * <p>Arm the first-response watchdog after the request has been written.
     * Idempotent; a no-op when {@link #trackInitialResponseDeadline} is
     * false or the timer rejects scheduling (headless/broken context).
     */
    private void scheduleInitialResponseWatchdog() {
        if (!trackInitialResponseDeadline() || _initialWatchdog != null) {return;}
        _initialWatchdogOn = true;
        SimpleTimer2.TimedEvent wd = new InitialResponseWatchdog();
        _initialWatchdog = wd;
        try {
            I2PAppContext.getGlobalContext().simpleTimer2()
                         .addPeriodicEvent(wd, INITIAL_WATCHDOG_POLL_MS, INITIAL_WATCHDOG_POLL_MS);
        } catch (RuntimeException re) {
            _initialWatchdogOn = false;
            _initialWatchdog = null;
            if (_log.shouldWarn()) {_log.warn("Scheduling the initial-response watchdog failed -> " +
                                              "The response is not watched" + Log.errorWords(re));}
        }
    }

    /**
     * <p>Disarm the initial-response watchdog; called from run()'s finally so
     * a completed runner never leaves a timer event behind. Safe to call
     * when never scheduled.
     */
    private void cancelInitialResponseWatchdog() {
        _initialWatchdogOn = false;
        SimpleTimer2.TimedEvent wd = _initialWatchdog;
        _initialWatchdog = null;
        if (wd != null) {wd.cancel();}
    }

    /**
     * <p>Periodic tick enforcing {@link #INITIAL_RESPONSE_TIMEOUT_MS}.
     * <p>Deliberately does NOT stop on {@code finished}: that flag flips when
     * the forwarders end, before run()'s empty-response reconnect loop has
     * re-driven the request on a fresh socket. Exactly when a new attempt
     * needs its deadline. It retires only on a first response byte, or when
     * run()'s finally cancels it.
     */
    private final class InitialResponseWatchdog extends SimpleTimer2.TimedEvent {
        /** <p>Times out a tunnel that never answers. */
        private InitialResponseWatchdog() {}
        @Override
        public void timeReached() {
            if (!_initialWatchdogOn || _firstByteMs > 0) {
                cancel();
                return;
            }
            long now = System.currentTimeMillis();
            checkInitialResponseDeadline(now);
            maybeFireEarlyRace(now);
            if (_initialWatchdogOn) {schedule(INITIAL_WATCHDOG_POLL_MS);}
            else {cancel();}
        }
    }

    /**
     * <p>Launch the early reconnect race once per attempt if the peer has been
     * silent past {@link #earlyRaceResponseTimeoutMs}. The work runs on its
     * own thread: {@code reconnectPair} may sleep through backoff and the
     * race waits up to {@link #EMPTY_RACE_TIMEOUT_MS}, none of which may
     * block the shared SimpleTimer2 pool.
     *
     * @param nowMs current epoch-ms from the watchdog tick
     * @since 0.9.72+
     */
    private void maybeFireEarlyRace(long nowMs) {
        if (_earlyRaceFired || _reconnectCallback == null) {return;}
        // Same idempotence guard as the empty-response retry loop: only a
        // buffered GET/HEAD may be re-sent on the race sockets.
        if (!isRetryableRequest(initialI2PData)) {return;}
        if (!earlyRaceDue(_lastRequestWriteMs, _firstByteMs, nowMs,
                          earlyRaceResponseTimeoutMs)) {return;}
        _earlyRaceFired = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runEarlyRace();
            }
        }, "EarlyRace");
        t.setDaemon(true);
        t.start();
    }

    /**
     * <p>Race fresh connections against the still-silent primary on behalf of
     * the watchdog. Opens sockets through the reconnect callback, so
     * budget, permits and dead-pool fail-fast are identical to the
     * post-mortem retry, then races them for the first response byte and
     * hands the winner
     * to run()'s empty-response loop via {@link #_earlyRaceWin} before
     * closing the primary — closing it is what unblocks the parked receive
     * forwarder. If the primary answers first, or the attempt was replaced
     * (generation bump), the fresh sockets are discarded and nothing changes.
     *
     * @since 0.9.72+
     */
    private void runEarlyRace() {
        final I2PSocket primary = i2ps;
        final long gen = attemptGeneration();
        ReconnectCallback cb = _reconnectCallback;
        I2PSocket[] pair;
        try {
            pair = cb.reconnectPair(null);
        } catch (RuntimeException re) {
            if (_log.shouldWarn()) {_log.warn("Opening the sockets for the early reconnect race failed -> " +
                                              "Abandoning the race" + Log.errorWords(re));}
            return;
        }
        if (pair == null || pair.length == 0) {return;}
        RaceWin win = null;
        try {
            win = raceEarlyPair(pair, gen);
        } finally {
            cb.releaseRacePermit();
        }
        if (win == null) {return;}
        if (attemptGeneration() != gen || _firstByteMs > 0 || finished) {
            // The attempt moved on (primary answered, generation bumped, or
            // run() already completed its retry loops) while the race
            // settled; the winner is worthless.
            closeQuietly(win.sock);
            return;
        }
        _earlyRaceWin = win;
        if (_log.shouldInfo()) {
            _log.info("Early reconnect race beat a silent connection -> Swapping sockets");
        }
        // Unblock the receive forwarder parked on the silent primary; the
        // empty-response loop adopts the published winner.
        closeQuietly(primary);
    }

    /**
     * <p>Race freshly opened sockets against the live-but-silent primary for an
     * early reconnect: write the buffered request to each new socket, then
     * the first to deliver a non-EOF byte wins. The primary is not read
     * here — its receive forwarder owns that stream — so it competes via
     * liveness: if a first byte lands on it ({@link #_firstByteMs}) or the
     * attempt is replaced ({@link #_attemptGen} bump) before a new socket
     * wins, every new socket is discarded and the primary keeps running.
     * Exactly the sockets not returned are closed on every exit path.
     *
     * @param pair one or two freshly connected sockets from
     *             {@link ReconnectCallback#reconnectPair}
     * @param gen the attempt generation captured before the race started
     * @return the winner with its pushback stream, or null if the primary
     *         stayed preferred (answered, replaced, or no new socket answered)
     * @since 0.9.72+
     */
    RaceWin raceEarlyPair(I2PSocket[] pair, long gen) {
        final AtomicReference<RaceWin> winner = new AtomicReference<>();
        final AtomicInteger failures = new AtomicInteger();
        final CountDownLatch settled = new CountDownLatch(1);
        RaceWin win = null;
        try {
            PushbackInputStream[] streams = new PushbackInputStream[pair.length];
            try {
                for (int i = 0; i < pair.length; i++) {
                    streams[i] = new PushbackInputStream(pair[i].getInputStream(), 32);
                    if (initialI2PData != null) {
                        // isRetryableRequest() guarantees GET/HEAD — no body, flush is safe.
                        OutputStream out = pair[i].getOutputStream();
                        out.write(initialI2PData);
                        out.flush();
                    }
                }
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {_log.warn("Preparing the sockets for the early race failed -> " +
                                                  "Abandoning the race" + Log.errorWords(ioe));}
                return null;
            }
            for (int i = 0; i < pair.length; i++) {
                startRaceLeg("E" + i, pair[i], streams[i], winner, failures, settled);
            }
            // Wait out the race, but poll for the primary answering or the
            // attempt being replaced — either retires the race immediately.
            long until = System.currentTimeMillis() + EMPTY_RACE_TIMEOUT_MS;
            try {
                while (System.currentTimeMillis() < until) {
                    if (settled.await(500, TimeUnit.MILLISECONDS)) {break;}
                    if (_firstByteMs > 0 || attemptGeneration() != gen) {break;}
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            RaceWin w = winner.get();
            if (w == null || _firstByteMs > 0 || attemptGeneration() != gen) {
                if (_log.shouldInfo() && w != null) {
                    _log.info("Early race loser: the original connection answered first");
                }
                return null;
            }
            win = w;
            return win;
        } finally {
            // Close exactly what was not returned.
            for (I2PSocket sk : pair) {
                if (sk != null && (win == null || sk != win.sock)) {closeQuietly(sk);}
            }
        }
    }

    /**
     * <p>Periodic tick enforcing {@link #browserWriteStallMs} on the
     * browser-facing direction. A write parked toward a local side that
     * stopped reading is invisible to every read timeout — Java has no
     * write timeout — so without this the runner thread and its I2P socket
     * stay
     * pinned until the 4h socket timeout. Only an in-flight write counts —
     * an idle CONNECT or keepalive connection never enters one and is never
     * touched. On a confirmed stall the local socket is closed: that is what
     * breaks the blocked {@code write()}, and the existing IOException path
     * then tears both sides down exactly once.
     * <p>Retires on {@code finished} (both forwarders ended) or after it
     * fires; run()'s finally cancels it otherwise.
     *
     * @since 0.9.72+
     */
    private final class BrowserWriteWatchdog extends SimpleTimer2.TimedEvent {
        /** <p>Times out a write the browser stopped accepting. */
        private BrowserWriteWatchdog() {}
        @Override
        public void timeReached() {
            if (finished) {
                cancel();
                return;
            }
            StreamForwarder f = fromI2P;
            long started = f != null ? f.getWriteStartedMs() : 0;
            long now = System.currentTimeMillis();
            if (!browserWriteStalled(started, now, browserWriteStallMs)) {
                schedule(INITIAL_WATCHDOG_POLL_MS);
                return;
            }
            // Re-check the stamp: if the write completed (or a new one
            // started) since the read above, the browser is accepting again
            // and this connection is not stuck.
            if (f.getWriteStartedMs() != started) {
                schedule(INITIAL_WATCHDOG_POLL_MS);
                return;
            }
            if (_log.shouldWarn()) {
                _log.warn("Browser stopped accepting data -> Closing the local socket"
                          + " * Blocked write: " + DataHelper.formatDuration(now - started)
                          + " * Runner: " + _runnerId);
            }
            try {s.close();}
            catch (IOException ioe) { /* ignored */ }
            cancel();
        }
    }

    /**
     * <p>Arm the browser-write stall watchdog. Idempotent; a no-op when the
     * timer rejects scheduling (headless/broken context), in which case the
     * transfer runs unsupervised exactly as it did before the watchdog
     * existed.
     *
     * @since 0.9.72+
     */
    private void scheduleBrowserWriteWatchdog() {
        if (_writeWatchdog != null) {return;}
        SimpleTimer2.TimedEvent wd = new BrowserWriteWatchdog();
        _writeWatchdog = wd;
        try {
            I2PAppContext.getGlobalContext().simpleTimer2()
                         .addPeriodicEvent(wd, INITIAL_WATCHDOG_POLL_MS, INITIAL_WATCHDOG_POLL_MS);
        } catch (RuntimeException re) {
            _writeWatchdog = null;
            if (_log.shouldWarn()) {_log.warn("Scheduling the browser-write watchdog failed -> " +
                                              "The write is not watched" + Log.errorWords(re));}
        }
    }

    /**
     * <p>Disarm the browser-write watchdog; called from run()'s finally so a
     * completed runner never leaves a timer event behind. Safe to call when
     * never scheduled.
     *
     * @since 0.9.72+
     */
    private void cancelBrowserWriteWatchdog() {
        SimpleTimer2.TimedEvent wd = _writeWatchdog;
        _writeWatchdog = null;
        if (wd != null) {wd.cancel();}
    }

    /**
     * <p>Serves one connection: writes the buffered request, starts the forwarders
     * and keeps them going, reconnecting if the upstream returns nothing.
     */
    @Override
    public void run() {
        boolean i2pReset = false;
        boolean sockReset = false;
        InputStream in = null;
        OutputStream out = null;
        InputStream i2pin = null;
        OutputStream i2pout = null;
        try {
            out = getSocketOut();
            i2pin = i2ps.getInputStream();
            i2pout = i2ps.getOutputStream();
            String direction = (toI2P != null ? "[To I2P]" : "[From I2P]");

            if (out == null || i2pin == null || i2pout == null) {
                // An InternalSocket hands back null streams once it is closed, where a
                // TCP socket would throw SocketException, so a client that hung up
                // while we were queued on the runner pool lands here instead of in
                // the IOException path. Nothing can be forwarded; the finally closes
                // what is left.
                if (_log.shouldInfo())
                    _log.infoThrottled("runner-nothing-to-forward",
                                       direction + " Nothing to forward -> Local or I2P socket already closed");
                return;
            }

            if (initialI2PData != null) {
                i2pout.write(initialI2PData);
                /*
                 * Do NOT flush here, it will block and then onTimeout.run() won't happen on fail.
                 * But if we don't flush, then we have to wait for the connectDelay timer to fire
                 * in i2p socket? To be researched and/or fixed.
                 *
                 * AS OF 0.8.1, MessageOutputStream.flush() is fixed to only wait for accept,
                 * not for "completion" (i.e. an ACK from the far end).
                 *
                 * So we now get a fast return from flush(), and can do it here to save 250 ms.
                 * To make sure we are under the initial window size and don't hang waiting for accept,
                 * only flush if it fits in one message.
                 */
                // Don't flush if POST, so we can get POST data into the initial packet
                if (initialI2PData.length <= 1730 && (initialI2PData.length < 5 ||
                    !(DataHelper.eq(POST, 0, initialI2PData, 0, 5) ||
                      DataHelper.eq(PUT, 0, initialI2PData, 0, 4))))
                    i2pout.flush();
                noteRequestWritten();
            }
            scheduleInitialResponseWatchdog();
            if (initialSocketData != null) {out.write(initialSocketData);} // this does not increment totalReceived
            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("Initial data -> Starting the forwarders"
                           + " * Bytes to I2P: " + (initialI2PData != null ? initialI2PData.length : 0)
                           + " * Bytes to the socket: " + (initialSocketData != null ? initialSocketData.length : 0));

            }
            if (_keepAliveSocket) {
                // Standard GET or HEAD, no data, do not thread a forwarder because we don't need it
                // and we don't want it to swallow the next request
            } else {
                in = getSocketIn();
                // InternalSocket already has buffering
                if (!(s instanceof InternalSocket)) {in = new BufferedInputStream(in, 2*NETWORK_BUFFER_SIZE);}
                toI2P = new StreamForwarder(in, i2pout, true, null);
                Executor exec = _runnerExecutor;
                if (exec != null) {
                    try {
                        exec.execute(toI2P);
                    } catch (RejectedExecutionException ree) {
                        // All runner threads busy - drop this connection cleanly.
                        // Continuing would leave only the I2P-to-client forwarder
                        // running, so the client would hang instead of failing.
                        if (_log.shouldWarn())
                            _log.warnThrottled("runner-pool-saturated",
                                               direction + " Dropping the connection -> Runner pool saturated");
                        onNoDataFailure(ree);
                        try {i2ps.close();} catch (IOException ioe) { /* ignore */ }
                        try {s.close();} catch (IOException ioe) { /* ignore */ }
                        return;
                    }
                } else {
                    Thread t = new Thread(toI2P, "TunFwd" + _runnerNames.suffix(_runnerId));
                    t.setDaemon(true);
                    t.start();
                }
            }
            // Arm the browser-write stall before the inline receive forwarder
            // can park in a write to a local side that stopped reading.
            scheduleBrowserWriteWatchdog();
            fromI2P = new StreamForwarder(i2pin, out, false, _onSuccess);
            // We are already a thread, so run the second one inline
            fromI2P.run();
            synchronized (finishLock) {
                long endTime = System.currentTimeMillis() + 3*60*1000; // 180 second timeout
                while (!finished) {
                    long remaining = endTime - System.currentTimeMillis();
                    if (remaining <= 0) {
                        // Timeout reached
                        if (_log.shouldLog(Log.WARN)) {
                            _log.warn(direction + " Timed out waiting for completion -> Forcing cleanup");
                        }
                        finished = true;
                        finishLock.notifyAll();
                        break;
                    }
                    try {
                        // Wait for the remaining time or up to 5 seconds, whichever is smaller
                        finishLock.wait(Math.min(remaining, 5000));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("Both forwarders completed -> " + totalSent + " bytes sent, " +  totalReceived + " bytes received");
            }

            // This task is useful for the httpclient
            final boolean tookEmptyPath = (onTimeout != null || _onFail != null) && totalReceived <= 0;
            if (tookEmptyPath) {
                // "Empty response" retry: if a reconnect callback is installed and the
                // buffered request is idempotent (GET/HEAD only, verified by
                // isRetryableRequest() so a misconfigured callback can never re-send a
                // POST/PUT body), a transfer that completed with zero upstream bytes is
                // retried against a fresh I2P connection on the SAME browser socket
                // instead of surfacing an NS_ERROR_NET_EMPTY_RESPONSE close. This applies
                // to both keepalive-browser GET/HEAD (no toI2P forwarder) and
                // non-keepalive GET/HEAD (a toI2P forwarder ran but carried no body). We
                // loop as long as the callback offers a new connection, bailing to the
                // normal failure path once it declines (budget exhausted) or a re-drive
                // errors.
                //
                // MAX_EMPTY_RECONNECT_CYCLES caps the outer loop: the callback's own
                // for-loop handles connect-failure backoff, but when the destination is
                // reachable yet sends zero bytes each cycle succeeds on attempt 1 and
                // the outer loop would spin forever.  4 cycles × callback's 9-attempt
                // budget gives generous headroom for transient failures while bounding
                // the total to ~40 attempts / ~30s worst-case.
                //
                // Only the first of those cycles is offered a dual race
                // (emptyRaceAllowed): after two independent tunnels have answered the
                // same request with nothing the destination, not the path, is the
                // common factor, and a second pair of streams only doubles the load on
                // a destination that is already failing.
                int emptyReconnectCycles = 0;
                while (shouldReconnectEmptyResponse(totalReceived, _reconnectCallback != null, isRetryableRequest(initialI2PData))) {
                    if (emptyReconnectCycles++ >= MAX_EMPTY_RECONNECT_CYCLES) {
                        if (_log.shouldWarn()) {
                            _log.warn("Empty-response reconnect budget exhausted after " + MAX_EMPTY_RECONNECT_CYCLES + " cycles");
                        }
                        break;
                    }
                    // Pace later cycles so a reachable-but-empty dest cannot spin
                    // back-to-back SYNs through the remote burst gate.
                    if (emptyCycleDelayMs(emptyReconnectCycles) > 0 &&
                        !sleepQuietly(emptyCycleDelayMs(emptyReconnectCycles))) {
                        break;
                    }
                    // The early race may already have won a fresh socket while
                    // this attempt's primary sat silent (it closed the primary,
                    // which is what ended the forwarder and brought us here).
                    // Adopt that winner instead of paying for another round of
                    // connects.
                    RaceWin early = _earlyRaceWin;
                    if (early != null) {
                        _earlyRaceWin = null;
                        if (sockList != null) {synchronized (slock) {sockList.remove(i2ps);}}
                        try {i2ps.close();} catch (IOException ioe) {/* the race closed it already */}
                        i2ps = early.sock;
                        i2pin = early.in;
                        i2pout = null;
                        if (sockList != null) {synchronized (slock) {sockList.add(i2ps);}}
                        totalReceived = 0;
                        redriveReceiveForwarder(out, i2pin);
                        // The race already sent the request on the winner;
                        // restart the first-response deadline for this attempt.
                        noteRequestWritten();
                        continue;
                    }
                    Exception e = fromI2P.getFailure();
                    if (e == null && toI2P != null) {e = toI2P.getFailure();}
                    boolean mayRace = emptyRaceAllowed(_earlyRaceFired, emptyReconnectCycles);
                    I2PSocket[] pair = _reconnectCallback.reconnectPair(mayRace, e);
                    if (pair == null || pair.length == 0) {break;}
                    // The dead connection is done; retire it from the shared socket list
                    // and swap in the fresh one the callback obtained.
                    //
                    // A non-keepalive GET/HEAD may have started a browser->I2P forwarder; it is
                    // deliberately left untouched. For a body-less GET/HEAD that forwarder is
                    // blocked on the browser-input read (the request was already consumed into
                    // initialI2PData), so it is inert and will not write to the closing socket
                    // or interfere with the re-send. Stopping it would be actively harmful:
                    // its finally() closes the browser input stream when !_keepAliveSocket,
                    // which would sever the very browser socket we are trying to keep open.
                    if (sockList != null) {synchronized (slock) {sockList.remove(i2ps);}}
                    try {i2ps.close();} catch (IOException ioe) {/* ignored */}
                    if (pair.length >= 2) {
                        RaceWin win = null;
                        try {
                            try {
                                win = raceEmptyPair(pair, initialI2PData);
                            } finally {
                                _reconnectCallback.releaseRacePermit();
                            }
                            if (win == null) {continue;}
                            i2ps = win.sock;
                            i2pin = win.in;
                            i2pout = null;
                            if (sockList != null) {synchronized (slock) {sockList.add(i2ps);}}
                            if (_log.shouldInfo()) {
                                _log.info("Empty-response dual-race selected a winner socket");
                            }
                            totalReceived = 0;
                            redriveReceiveForwarder(out, i2pin);
                            // raceEmptyPair() already sent the request on the winner;
                            // restart the first-response deadline for this attempt.
                            noteRequestWritten();
                            continue;
                        } finally {
                            // A winner adopted above (i2ps = win.sock) is owned by run()'s
                            // outer finally; close one that never made it past the swap so
                            // an exception between the race and the adoption cannot leak it.
                            if (win != null && win.sock != i2ps) {closeQuietly(win.sock);}
                        }
                    }
                    i2ps = pair[0];
                    i2pin = i2ps.getInputStream();
                    i2pout = i2ps.getOutputStream();
                    if (initialI2PData != null) {
                        i2pout.write(initialI2PData);
                        // isRetryableRequest() guarantees no POST/PUT body, so a flush is safe.
                        i2pout.flush();
                    }
                    if (_log.shouldInfo()) {
                        _log.info("Empty upstream response, reconnected and re-sending on a fresh I2P socket");
                    }
                    // Re-drive the receive forwarder inline; totalReceived is updated by it.
                    totalReceived = 0;
                    redriveReceiveForwarder(out, i2pin);
                    noteRequestWritten();
                }
                if (totalReceived <= 0) {
                    Exception e = fromI2P.getFailure();
                    onNoDataFailure(e);
                }
            }

            // Mid-body Range resume: headers + partial Content-Length body already
            // reached the browser; the upstream tunnel died (or stalled out) before
            // the entity completed. I2P latency is expected — do not abandon the
            // download. Reconnect on a fresh tunnel (rotate) and fetch only the
            // remaining bytes via Range so the browser sees one contiguous body.
            // Runs after the empty path too, when that path recovered a partial body.
            if (totalReceived > 0) {
                resumeIncompleteBody(out);
            }

            // Detect a reset on one side, and propagate to the other.
            // Skipped when the empty path handled a still-empty transfer
            // (onNoDataFailure already ran) — matches the pre-resume else-branch.
            if (!tookEmptyPath || totalReceived > 0) {
                Exception e1 = fromI2P.getFailure();
                Exception e2 = toI2P != null ? toI2P.getFailure() : null;
                Throwable c1 = e1 != null ? e1.getCause() : null;
                Throwable c2 = e2 != null ? e2.getCause() : null;
                if (c1 != null && c1 instanceof I2PSocketException) {
                    I2PSocketException ise = (I2PSocketException) c1;
                    int status = ise.getStatus();
                    i2pReset = status == I2PSocketException.STATUS_CONNECTION_RESET;
                }
                if (!i2pReset && c2 != null && c2 instanceof I2PSocketException) {
                    I2PSocketException ise = (I2PSocketException) c2;
                    int status = ise.getStatus();
                    i2pReset = status == I2PSocketException.STATUS_CONNECTION_RESET;
                }
                if (!i2pReset && e1 != null && e1 instanceof SocketException) {
                    String msg = e1.getMessage();
                    sockReset = msg != null && msg.contains("reset");
                }
                if (!sockReset && e2 != null && e2 instanceof SocketException) {
                    String msg = e2.getMessage();
                    sockReset = msg != null && msg.contains("reset");
                }
            }

        } catch (SSLException she) {
            _log.error("SSL error", she);
            _keepAliveI2P = false;
            _keepAliveSocket = false;
            onNoDataFailure(she);
        } catch (IOException ex) {
            if (_log.shouldLog(Log.DEBUG)) {_log.debug("Error forwarding (" + ex.getMessage() + ")");}
            _keepAliveI2P = false;
            _keepAliveSocket = false;
            onNoDataFailure(ex);
        } catch (IllegalStateException ise) {
            if (_log.shouldWarn()) {_log.warn("The I2CP session failed -> Failing the connection" +
                                              Log.errorWords(ise));}
            _keepAliveI2P = false;
            _keepAliveSocket = false;
            onNoDataFailure(ise);
        } catch (RuntimeException e) {
            if (_log.shouldLog(Log.ERROR)) {_log.error("Internal error", e);}
            _keepAliveI2P = false;
            _keepAliveSocket = false;
            onNoDataFailure(e);
        } finally {
            // The runner is the thread, so this is where its name's number comes back.
            _runnerNames.release(_runnerId);
            cancelInitialResponseWatchdog();
            cancelBrowserWriteWatchdog();
            // An early-race winner run() never adopted (the attempt resolved
            // another way) must not leak its open socket.
            RaceWin leftover = _earlyRaceWin;
            if (leftover != null) {
                _earlyRaceWin = null;
                closeQuietly(leftover.sock);
            }
            removeRef();
            if (i2pReset) {
                if (_log.shouldWarn()) {_log.warn("Received an I2P reset -> Resetting the local socket");}
                // Flush buffered data before RST to avoid truncated HTTP responses
                if (out != null) {
                    try {out.flush();}
                    catch (IOException ioe) { /* ignored */ }
                }
                try {s.setSoLinger(true, 0);}
                catch (IOException ioe) { /* ignored */ }
                try {s.close();}
                catch (IOException ioe) { /* ignored */ }
                try {i2ps.close();}
                catch (IOException ioe) { /* ignored */ }
                _keepAliveI2P = false;
                _keepAliveSocket = false;
            } else if (sockReset) {
                if (_log.shouldWarn()) {_log.warn("Received a socket reset -> Resetting the I2P socket");}
                // Flush buffered data before closing to avoid truncated HTTP responses
                if (out != null) {
                    try {out.flush();}
                    catch (IOException ioe) { /* ignored */ }
                }
                try {i2ps.reset();}
                catch (IOException ioe) { /* ignored */ }
                try {s.close();}
                catch (IOException ioe) { /* ignored */ }
                _keepAliveI2P = false;
                _keepAliveSocket = false;
            } else {
                // Now one connection is dead - kill the other as well, after making sure we flush
                try {close(out, in, i2pout, i2pin, s, i2ps, null, null);}
                catch (InterruptedException ie) {Thread.currentThread().interrupt(); /* ignored */ }
            }
        }
    }

    /**
     * <p>Warning - overridden in {@link I2PTunnelHTTPClientRunner}.
     * Here we ignore keepalive and always close both sides.
     * The HTTP flavor handles keepalive.
     *
     * @param out may be null
     * @param in may be null
     * @param i2pout may be null
     * @param i2pin may be null
     * @param s the local socket to close, non-null
     * @param i2ps the I2P socket to close, non-null
     * @param t1 may be null
     * @param t2 may be null, ignored, we only join t1
     * @throws InterruptedException if the joining thread is interrupted while waiting on t1
     */
    protected void close(OutputStream out, InputStream in, OutputStream i2pout, InputStream i2pin,
                         Socket s, I2PSocket i2ps, Thread t1, Thread t2) throws InterruptedException {
        if (out != null) {
            try {out.flush();}
            catch (IOException ioe) { /* ignored */ }
        }
        if (i2pout != null) {
            try {i2pout.flush();}
            catch (IOException ioe) { /* ignored */ }
        }
        if (in != null) {
            try {in.close();}
            catch (IOException ioe) { /* ignored */ }
        }
        if (i2pin != null) {
            try {i2pin.close();}
            catch (IOException ioe) { /* ignored */ }
        }
        // There's a race here in theory, if data comes in after flushing and before closing, but it's better than before...
        try {s.close();}
        catch (IOException ioe) { /* ignored */ }
        try {i2ps.close();}
        catch (IOException ioe) { /* ignored */ }
        if (t1 != null) {t1.join((long) 30*1000);}
    }

    /**
     * <p>Remove this runner's I2PSocket from the shared socket list.
     */
    private void removeRef() {
        if (sockList != null) {
            synchronized (slock) {sockList.remove(i2ps);}
        }
    }

    /**
     * <p>Record one of the body-transfer stats, registering it first. A stat that
     * was never registered drops its data silently, and
     * {@code createRequiredRateStat} is idempotent, so the registration rides
     * along with the sample the way the server tunnel's I/O stats do.
     *
     * @param name the stat name as the console sees it
     * @param description what the console shows beside it
     * @param value the sample, a count or a duration in ms
     * @since 0.9.72+
     */
    private void bodyStat(String name, String description, long value) {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        if (ctx == null) {return;}
        ctx.statManager().createRequiredRateStat(name, description, "I2PTunnel", BODY_RATES);
        ctx.statManager().addRateData(name, value);
    }

    /**
     * <p>Note that bytes are arriving again after a mid-body stall, and how long
     * the browser waited for it. Nothing else in the router measures this: the
     * stream stays open with its window open, the tunnel looks healthy, and the
     * only symptom is a download that stops and starts.
     *
     * @since 0.9.72+
     */
    private void noteBodyResumed() {
        long stalledAt = _bodyStalledMs;
        if (stalledAt <= 0) {return;}
        _bodyStalledMs = 0;
        bodyStat("i2ptunnel.client.bodyResumeTime",
                 "Gap from a mid-body stall to the resumed byte (ms)",
                 Clock.getInstance().now() - stalledAt);
    }

    /**
     * <p>Forward data in one direction between two streams.
     * Reads from the input stream and writes to the output stream
     * until the stream is closed or an error occurs.
     */
    private class StreamForwarder implements Runnable {

        /** <p>Stream the bytes are read from. */
        private final InputStream in;
        /** <p>Stream the bytes are written to. */
        private final OutputStream out;
        /** <p>Direction label for the logs. */
        private final String direction;
        /** <p>True when copying toward I2P. */
        private final boolean _toI2P;
        /** <p>Pooled buffer used for the copies. */
        private final ByteCache _cache;
        /** <p>Run when the stream ends normally. */
        private final SuccessCallback _callback;
        /** <p>Exception that ended the forward, null until then. */
        private volatile Exception _failure;
        /** <p>Flag to signal this forwarder should stop. */
        public volatile boolean done;
        /** <p>True once the stall read-timeout has been armed on the I2P socket. */
        private boolean _stallArmed;
        /**
         * <p>Epoch-ms the current {@code out.write()} began, 0 when this
         * forwarder is not inside a write. Read by the browser-write
         * watchdog: a nonzero stamp older than the threshold means the
         * local side stopped accepting data and the write is parked.
         */
        private volatile long _writeStartedMs;
        /**
         * <p>Epoch-ms the last body chunk arrived on this forward, 0 before the
         * first one. Used only to measure the gap between chunks.
         */
        private long _lastBodyByteMs;
        /** <p>Longest gap between body chunks seen on this forward, ms, 0 if none. */
        private long _maxBodyIdleMs;

        /**
         * <p>Forwards data between a local socket and the tunnel.
         *
         * @param in the stream to read bytes from
         * @param out the stream to write bytes to
         * @param toI2P true when forwarding from the local socket to the I2P stream
         * @param cb may be null, only used for toI2P == false
         */
        public StreamForwarder(InputStream in, OutputStream out, boolean toI2P, SuccessCallback cb) {
            this.in = in;
            this.out = out;
            _toI2P = toI2P;
            _callback = cb;
            direction = (toI2P ? "[To I2P]" : "[From I2P]");
            _cache = ByteCache.getInstance(32, NETWORK_BUFFER_SIZE);
        }

        /**
         * <p>Fold the gap since the previous body chunk into this forward's idle
         * maximum. Nothing else measures this gap: the stream underneath stays
         * open with its window open, and the tunnel reports healthy while the
         * transfer goes silent.
         */
        private void noteBodyBytes() {
            long now = Clock.getInstance().now();
            long last = _lastBodyByteMs;
            _lastBodyByteMs = now;
            if (last > 0 && now - last > _maxBodyIdleMs) {_maxBodyIdleMs = now - last;}
        }

        /**
         * <p>Note a body that went silent past the read timeout, and fold the
         * silence into the idle maximum — the timeout is what ends a stalled
         * transfer, so without it the gap that stalled it is never measured.
         *
         * @param ex the exception that ended this forward; only a read timeout
         *           on a streaming body counts
         */
        private void noteBodyStall(IOException ex) {
            if (_toI2P || !_stallArmed || !(ex instanceof InterruptedIOException)) {return;}
            long now = Clock.getInstance().now();
            long last = _lastBodyByteMs;
            long idle = last > 0 ? now - last : 0;
            if (idle > _maxBodyIdleMs) {_maxBodyIdleMs = idle;}
            _bodyStalledMs = now;
            bodyStat("i2ptunnel.client.bodyStalled",
                     "Body transfers that went silent past the read timeout (count)", 1);
            if (_log.shouldWarn()) {
                _log.warn("A body transfer went silent mid-stream -> Idle: " +
                          DataHelper.formatDuration(idle) + " * Received: " + totalReceived + " bytes");
            }
        }

        /**
         * <p>Pumps bytes between one socket and the I2P stream until either side closes.
         */
        @Override
        public void run() {
            String from = i2ps.getThisDestination().calculateHash().toShortBase64();
            String to = i2ps.getPeerDestination().calculateHash().toShortBase64();

            if (_log.shouldLog(Log.DEBUG)) {_log.debug(direction + " Forwarding between [" + from + "] and [" + to + "]");}

            ByteArray ba = _cache.acquire();
            byte[] buffer = ba.getData();
            try {
                int len;
                // The null stream checks are for a closed InternalSocket, which
                // reports null instead of throwing on the getters.
                while (in != null && out != null && !done && (len = in.read(buffer)) != -1) {
                    if (len > 0) {
                        if (_toI2P) {totalSent += len;}
                        else {
                            if (totalReceived == 0 && _callback != null) {_callback.onSuccess();}
                            // First body byte: arm a stall timeout so a subsequent
                            // black-hole fails over instead of blocking forever.
                            if (!_stallArmed) {
                                _stallArmed = true;
                                noteFirstResponseByte();
                                noteBodyResumed();
                                try {i2ps.setReadTimeout(BODY_STALL_READ_TIMEOUT_MS);}
                                catch (RuntimeException re) { /* older socket impl */ }
                            }
                            noteBodyBytes();
                            // Count the upstream bytes BEFORE the browser write. If the
                            // browser socket is already closed (e.g. Pipe closed under a
                            // congested stream), the write throws and the bytes would
                            // otherwise be lost from totalReceived. A real upstream
                            // response (even a 502) is not an "empty transfer" - recording
                            // it here stops the empty-response reconnect loop from treating
                            // a definitive answer as a retryable no-data failure.
                            totalReceived += len;
                        }
                        // Stamp the in-flight write so the browser-write
                        // watchdog can see a parked write toward a local
                        // side that stopped reading.
                        _writeStartedMs = System.currentTimeMillis();
                        try {
                            out.write(buffer, 0, len);
                        } finally {
                            _writeStartedMs = 0;
                        }
                        // Slide the first-response deadline so a slow request
                        // upload (POST body) never trips the initial-response
                        // watchdog mid-flight.
                        if (_toI2P) {noteRequestWritten();}
                    }
                    try {
                        if (in.available() == 0) {out.flush();}
                    } catch (IOException ioex) {
                        // Ignore flush errors
                    }
                }
            } catch (SocketException ex) {
                // This *will* occur when other threads closes the socket
                if (_log.shouldDebug()) {
                    boolean fnshd;
                    synchronized (finishLock) {fnshd = finished;}
                    if (!fnshd) {_log.debug(direction + " IO Error: Error forwarding -> " + ex.getMessage());}
                    else {_log.debug(direction + " IO Error caused by other direction -> " + ex.getMessage());}
                }
                _failure = ex;
                // Force cleanup to prevent stuck threads
                synchronized (finishLock) {
                    finished = true;
                    finishLock.notifyAll();
                }
            } catch (IOException ex) {
                if (_log.shouldDebug())
                    _log.debug(direction + " IO Error: " + ex);
                noteBodyStall(ex);
                _failure = ex;
                synchronized (finishLock) {
                    finished = true;
                    finishLock.notifyAll();
                }
            } finally {
                _cache.release(ba);
                if (!_toI2P && _maxBodyIdleMs > 0) {
                    bodyStat("i2ptunnel.client.bodyIdleTime",
                             "Longest gap between body bytes on one transfer (ms)",
                             _maxBodyIdleMs);
                }
                boolean keepAliveFrom;
                boolean keepAliveTo;
                if (_toI2P) {
                    keepAliveFrom = _keepAliveSocket;
                    keepAliveTo = _keepAliveI2P;
                } else {
                    keepAliveFrom = _keepAliveI2P;
                    keepAliveTo = _keepAliveSocket;
                }
                if (_log.shouldLog(Log.INFO)) {
                    _log.info(direction + " Done forwarding " + (_toI2P ? totalSent : totalReceived) + " bytes" +
                              " from [" + from + "]" + (keepAliveFrom ? " (KeepAlive)" : "") +
                              " to [" + to + "]" + (keepAliveTo ? " (KeepAlive)" : ""));
                }
                if (!keepAliveFrom && in != null) {
                    try {in.close();}
                    catch (IOException ex) {
                        if (_log.shouldWarn()) {_log.warn(direction + " Error closing input stream (" + ex.getMessage() + ")");}
                    }
                }

                try {
                    /*
                     * Thread must close() before exiting for a PipedOutputStream, or else input end gives up
                     * and we have data loss - techtavern.wordpress.com/2008/07/16/whats-this-ioexception-write-end-dead/
                     *
                     * DON'T close if we have a timeout job and we haven't received anything, or else the timeout job can't
                     * write the error message to the stream.
                     * close() above will close it after the timeout job is run.
                     *
                     * Also keep the browser stream open when a mid-body Range resume
                     * is still pending — closing it would sever the splice target.
                     */
                    boolean resumePending = !_toI2P && isBodyResumePending();
                    if (out == null) {
                        // A closed InternalSocket reports null streams instead of
                        // throwing, so there is nothing left to flush or close.
                        if (_log.shouldDebug())
                            {_log.debug(direction + " Stream already closed by the socket -> Nothing to close");}
                    } else if (!((onTimeout != null || _onFail != null) && (!_toI2P) && totalReceived <= 0)) {
                        if (keepAliveTo || resumePending) {out.flush();}
                        else {out.close();}
                    } else {
                        if (_log.shouldInfo()) {_log.info(direction + " Keeping the stream open -> Writing the error message first");}
                        if (keepAliveTo || resumePending) {out.flush();}
                    }
                } catch (IOException ioe) {
                    if (_log.shouldLog(Log.DEBUG)) {_log.debug(direction + " Error flushing stream before close (" + ioe.getMessage() + ")");}
                }
                synchronized (finishLock) {
                    finished = true;
                    finishLock.notifyAll();
                    // the main thread will close sockets etc. now
                }
            }
        }

        /**
         * <p>The exception that ended the forward, if any.
         *
         * @return the exception that ended this direction, or null if it ran to completion
         */
         public Exception getFailure() {return _failure;}

        /**
         * <p>Epoch-ms the in-flight write toward this forwarder's output began,
         * or 0 when no write is currently in progress. Consumed by the
         * browser-write watchdog.
         *
         * @return the write start stamp, 0 when idle
         * @since 0.9.72+
         */
        long getWriteStartedMs() {return _writeStartedMs;}
    }

}
