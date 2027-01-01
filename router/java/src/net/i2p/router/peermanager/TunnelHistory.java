package net.i2p.router.peermanager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.router.RouterContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;

/**
 * <p>Tunnel related history information.
 */
public class TunnelHistory {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the tunnel history. */
    private final Log _log;
    /** <p>Build requests we agreed to, lifetime. */
    private final AtomicLong _lifetimeAgreedTo = new AtomicLong();
    /** <p>Build requests we rejected, lifetime. */
    private final AtomicLong _lifetimeRejected = new AtomicLong();
    /** <p>Builds that timed out, lifetime. */
    private final AtomicLong _lifetimeTimedOut = new AtomicLong();
    /**
     * <p>Builds we sent that included this peer and expired with no answer from
     * it, lifetime. Recorded for every hop of an expired build, unlike the
     * timeout counter, which only the peer we contacted earns.
     */
    private final AtomicLong _lifetimeAsked = new AtomicLong();
    /** <p>When we last agreed to a build request. */
    private volatile long _lastAgreedTo;
    /** <p>When we last rejected for a critical reason. */
    private volatile long _lastRejectedCritical;
    /** <p>When we last rejected for bandwidth. */
    private volatile long _lastRejectedBandwidth;
    /** <p>When we last rejected for a transient reason. */
    private volatile long _lastRejectedTransient;
    /** <p>When we last rejected probabilistically. */
    private volatile long _lastRejectedProbabalistic;
    /** <p>When a build last timed out. */
    private volatile long _lastTimedOut;
    /** <p>Tunnels that failed, lifetime. */
    private final AtomicLong _lifetimeFailed = new AtomicLong();
    /** <p>When a tunnel last failed. */
    private volatile long _lastFailed;
    /** <p>When a tunnel last passed a test. */
    private volatile long _lastTestedSuccessfully;
    /** <p>Tunnel tests through this peer that passed, lifetime. */
    private final AtomicLong _lifetimeTestSucceeded = new AtomicLong();
    /** <p>Tunnel tests through this peer that failed, lifetime. */
    private final AtomicLong _lifetimeTestFailed = new AtomicLong();
    /** <p>When a tunnel test last failed. */
    private volatile long _lastTestFailed;
    /** <p>Rate stat for the rejections. */
    private final RateStat _rejectRate;
    /** <p>Rate stat for the failures. */
    private final RateStat _failRate;
    /** <p>When the history was last written. */
    private volatile long _lastCoalesce = System.currentTimeMillis();
    /** <p>Rate periods for history tracking. */
    static final long[] RATES = new long[] {RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /** <p>Probabalistic tunnel rejection due to a flood of requests - infrequent. */
    public static final int TUNNEL_REJECT_PROBABALISTIC_REJECT = 10;
    /** <p>Tunnel rejection due to temporary cpu/job/tunnel overload - rare. */
    public static final int TUNNEL_REJECT_TRANSIENT_OVERLOAD = 20;
    /** <p>Tunnel rejection due to excess bandwidth usage - used for most rejections even if not really for bandwidth. */
    public static final int TUNNEL_REJECT_BANDWIDTH = 30;
    /** <p>Tunnel rejection due to system failure - not currently used. */
    public static final int TUNNEL_REJECT_CRIT = 50;
    /** <p>Streaming NACK - peer accepted tunnel but can't deliver data. */
    public static final int TUNNEL_REJECT_STREAMING_NACK = 100;

    /**
     * <p>Creates the per-peer reject and fail rate stats.
     *
     * @param context the router context this history is attached to
     * @param statGroup the statistics group the rate stats are filed under
     */
    public TunnelHistory(RouterContext context, String statGroup) {
        _context = context;
        _log = context.logManager().getLog(TunnelHistory.class);
        _rejectRate = new RateStat("tunnelHistory.rejectRate", "How often peer rejects a tunnel request?", statGroup, RATES);
        _failRate = new RateStat("tunnelHistory.failRate", "How often do tunnels this peer accepts fail?", statGroup, RATES);
    }

    /**
     * <p>Total tunnels the peer has agreed to participate in.
     *
     * @return the count since the last decay, applied every 8 hours by
     * {@link #decayLifetimeCounters(long)}
     */
    public long getLifetimeAgreedTo() {return _lifetimeAgreedTo.get();}
    /**
     * <p>Total tunnels the peer has refused to participate in (does not include timeouts).
     *
     * @return the count since the last decay, applied every 8 hours by
     * {@link #decayLifetimeCounters(long)}
     */
    public long getLifetimeRejected() {return _lifetimeRejected.get();}
    /**
     * <p>Total tunnel builds to this peer that timed out without a response.
     *
     * @return the count since the last decay, applied every 8 hours by
     * {@link #decayLifetimeCounters(long)}
     */
    public long getLifetimeTimedOut() {return _lifetimeTimedOut.get();}
    /**
     * <p>Total builds we sent that included this peer and expired with no answer
     * from it. This is a record of being asked, not a verdict: it carries no
     * blame, feeds no failure gate, and exists so a peer we have already tried
     * is not picked again as a fresh unknown forever.
     *
     * @return the count since the last decay, applied every 8 hours by
     * {@link #decayLifetimeCounters(long)}
     * @since 0.9.72+
     */
    public long getLifetimeAsked() {return _lifetimeAsked.get();}
    /**
     * <p>
     * Total tunnels the peer has agreed to participate in that were later marked as failed prematurely.
     *
     * @return the count since the last decay, applied every 8 hours by
     * {@link #decayLifetimeCounters(long)}
     */
    public long getLifetimeFailed() {return _lifetimeFailed.get();}
    /**
     * <p>When the peer last agreed to participate in a tunnel.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never agreed
     */
    public long getLastAgreedTo() {return _lastAgreedTo;}
    /**
     * <p>When the peer last refused to participate in a tunnel with level of critical.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never
     * rejected at this severity
     */
    public long getLastRejectedCritical() {return _lastRejectedCritical;}
    /**
     * <p>When the peer last refused to participate in a tunnel complaining of bandwidth overload.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never
     * rejected at this severity
     */
    public long getLastRejectedBandwidth() {return _lastRejectedBandwidth;}
    /**
     * <p>When the peer last refused to participate in a tunnel complaining of transient overload.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never
     * rejected at this severity
     */
    public long getLastRejectedTransient() {return _lastRejectedTransient;}
    /**
     * <p>When the peer last refused to participate in a tunnel probabalistically.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never
     * rejected at this severity
     */
    public long getLastRejectedProbabalistic() {return _lastRejectedProbabalistic;}
    /**
     * <p>When the peer last timed out without responding to a tunnel request.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never timed out
     */
    public long getLastTimedOut() {return _lastTimedOut;}
    /**
     * <p>When the last tunnel the peer participated in failed.
     *
     * @return milliseconds since the epoch, or 0 if no participating tunnel
     * has failed
     */
    public long getLastFailed() {return _lastFailed;}

    /**
     * <p>When the peer last took part in a build decision for us: agreed, refused at
     * any severity, timed out, or had a tunnel it joined fail.
     * <p>This is the freshness test for the lifetime accept/reject counts. Those
     * counts are decayed multiplicatively - {@link #decayLifetimeCounters(long)}
     * scales the numerator and the denominator by the same factor - so a ratio
     * built from them does not move as it ages, and integer truncation removes
     * proportionally more from the smaller side, which drifts a sub-threshold
     * ratio <em>down</em>. A ratio that has not been refreshed is therefore not a
     * measurement of the peer's present behaviour, and the timestamp is the only
     * way to tell.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never been asked
     * @since 0.9.72+
     */
    public long getLastBuildActivity() {
        long last = _lastAgreedTo;
        last = Math.max(last, _lastRejectedCritical);
        last = Math.max(last, _lastRejectedBandwidth);
        last = Math.max(last, _lastRejectedTransient);
        last = Math.max(last, _lastRejectedProbabalistic);
        last = Math.max(last, _lastTimedOut);
        return Math.max(last, _lastFailed);
    }

    /**
     * <p>When the peer last passed a tunnel test.
     *
     * @return milliseconds since the epoch, or 0 if the peer has never passed
     * a tunnel test
     */
    public long getLastTestedSuccessfully() {return _lastTestedSuccessfully;}

    /**
     * <p>When the peer last failed a tunnel test.
     *
     * @return milliseconds since the epoch, or 0 if no test through the peer
     *         has ever failed
     * @since 0.9.72+
     */
    public long getLastTestFailed() {return _lastTestFailed;}

    /**
     * <p>Tunnel tests through this peer that passed, decayed with the other
     * lifetime counters.
     *
     * @return the count, 0 if the peer has never been tested through
     * @since 0.9.72+
     */
    public long getLifetimeTestSucceeded() {return _lifetimeTestSucceeded.get();}

    /**
     * <p>Tunnel tests through this peer that failed, decayed with the other
     * lifetime counters.
     *
     * @return the count, 0 if no test through the peer has ever failed
     * @since 0.9.72+
     */
    public long getLifetimeTestFailed() {return _lifetimeTestFailed.get();}

    /**
     * <p>Record that a tunnel test through this peer succeeded.
     * This indicates the peer is actively participating in working tunnels.
     */
    public void incrementTestSucceeded() {
        _lifetimeTestSucceeded.incrementAndGet();
        _lastTestedSuccessfully = _context.clock().now();
    }

    /**
     * <p>Record that a tunnel test through this peer failed.
     * <p>Until now the test cycle wrote nothing to a profile on a failed round,
     * so the only test evidence a peer ever carried was the rounds that came
     * back. That is a survivor-biased record: a peer that silently eats our
     * test rounds accrues nothing against it while the peers that answer keep
     * lowering their test RTT, and a selection gate reading that RTT is
     * structurally blind to every round that never returned.
     * <p>Charged to the one hop a failed round can name — the peer we sent it
     * through — the same attribution a build timeout uses. A tunnel test is an
     * onion and any hop may drop it silently, so this is an upper bound on the
     * peer's share, not a verdict, which is why nothing here penalises the peer
     * yet. The counter has to exist and be measured before any demotion rule
     * built on it can be shown to help.
     *
     * @since 0.9.72+
     */
    public void incrementTestFailed() {
        _lifetimeTestFailed.incrementAndGet();
        _lastTestFailed = _context.clock().now();
    }

    /**
     * <p>The fraction of the build requests this peer was sent that it answered by
     * agreeing to take part.
     * <p>The denominator counts every request the peer was given the chance to
     * answer: agreements, explicit rejections, and the builds where it was the hop
     * we dispatched to and never replied. Leaving timeouts out made a silent peer
     * the best-scoring kind there is - asked ten times, answered none, ratio 1.0 -
     * so it passed the {@code > 0.5} proven-peer gates and was never caught by the
     * {@code < 0.3} ones. Reading the persisted profiles of a live router: of the
     * 1,196 peers with any build history, 1,127 scored as proven; with timeouts in
     * the denominator 159 of them do not, and 19 more fall under the 0.3 the
     * exclusion gates act on. {@code isReliable()},
     * {@code isLowAcceptanceRatio()} and the selector's soft fallback all read this
     * number.
     * <p>A timeout is weaker evidence than a rejection - the request may have died
     * inside the peer, or the reply on the way back - which is why the ghost-peer
     * path still wants a run of them before it excludes anyone. As a ratio over
     * counters that decay, it ranks candidates; it does not convict one.
     * <p>Use this to ask whether a peer is known to be <em>bad</em>: the
     * {@code < 0.3} exclusions are safe against an empty record, because 1.0
     * excludes nobody. To ask whether a peer is known to be <em>good</em>, read
     * {@link #getAnswerScore()} instead - 1.0 here means "no evidence", and a
     * gate that accepts it as proof promotes every peer we have never asked.
     *
     * @return ratio (0.0 to 1.0), or 1.0 if no build request was ever recorded
     * @see #getAnswerScore()
     */
    public double getAcceptanceRatio() {
        long agreed = _lifetimeAgreedTo.get();
        long rejected = _lifetimeRejected.get();
        long timedOut = _lifetimeTimedOut.get();
        long total = agreed + rejected + timedOut;
        if (total <= 0) {
            return 1.0;
        }
        return (double) agreed / total;
    }

    /**
     * <p>Build outcomes recorded against this peer: the agreements, rejections and
     * timeouts {@link #getAcceptanceRatio()} is computed from.
     * <p>The ratio is a fraction, so it says nothing about how much evidence
     * stands behind it: one agreement out of one and forty out of fifty-seven
     * both read as 1.0 and 0.7, and a peer we have never asked reads as 1.0 at
     * all. Every caller that treats the ratio as proof of quality has to check
     * this count first, or it ranks a guess above a measurement.
     *
     * @return the number of recorded build outcomes, saturated at
     *         {@link Integer#MAX_VALUE}
     * @since 0.9.72+
     */
    public int getBuildSampleCount() {
        long total = _lifetimeAgreedTo.get() + _lifetimeRejected.get() + _lifetimeTimedOut.get();
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
    }

    /**
     * <p>The peer's acceptance ratio discounted for how little we know: the lower
     * bound of a Wilson score interval at one-sided 90% confidence over the
     * recorded build outcomes.
     * <p>This is what a selection should rank on, where the raw ratio cannot be.
     * A peer with no build record scores 0 - it is unknown, not proven, and the
     * {@code > 0.5} proven-peer gates read the raw 1.0 of an empty record as a
     * perfect score, so a peer we have never asked outranks one that has
     * answered forty times. Two agreements out of two score 0.42, three out of
     * three 0.53, seven out of ten 0.44 and five out of ten 0.29, so a small
     * sample cannot beat a large one and a coin-flip peer cannot clear a
     * proven-peer floor.
     * <p>Monotonic in the sample for a fixed ratio, and never above the ratio
     * itself, so ranking by it can only ever move a peer down for lack of
     * evidence - it never invents quality the record does not show.
     *
     * @return the score in [0.0, 1.0]; 0 when no build outcome is recorded
     * @see #getAcceptanceRatio()
     * @since 0.9.72+
     */
    public double getAnswerScore() {
        long agreed = _lifetimeAgreedTo.get();
        long rejected = _lifetimeRejected.get();
        long timedOut = _lifetimeTimedOut.get();
        return wilsonLowerBound(agreed, agreed + rejected + timedOut);
    }

    /**
     * <p>Wilson score interval z-value for a one-sided 90% lower bound.
     *
     * @since 0.9.72+
     */
    static final double WILSON_Z_90 = 1.645;

    /**
     * <p>Lower bound of a Wilson score interval over {@code successes} out of
     * {@code trials} - the fraction of outcomes we would expect this peer to
     * keep achieving, given how few outcomes we have seen.
     * <p>A plain ratio is a point estimate over a sample of one or two, and
     * first-hop selection asks a lot of peers: 440 abandoned builds over 25.5
     * minutes on 2026-12-05 spread across 277 distinct hops, about 1.6 asks
     * each. At that sample size a ratio of 1.0 is noise, and ranking on it
     * re-picks the same lucky peers until the sample grows.
     * <p>Pure arithmetic - no context, no counters - so unit tests pin it
     * directly.
     *
     * @param successes the outcomes in the peer's favour
     * @param trials every outcome recorded for the peer, 0 or more
     * @return the lower bound in [0.0, 1.0]; 0 when there are no trials
     * @since 0.9.72+
     */
    static double wilsonLowerBound(long successes, long trials) {
        if (trials <= 0 || successes < 0) {
            return 0.0;
        }
        double n = (double) trials;
        double ph = (double) successes / n;
        double z2 = WILSON_Z_90 * WILSON_Z_90;
        double num = ph + z2 / (2 * n) -
                     WILSON_Z_90 * Math.sqrt((ph * (1 - ph) + z2 / (4 * n)) / n);
        double rv = num / (1 + z2 / n);
        if (rv < 0) {return 0.0;}
        if (rv > 1) {return 1.0;}
        return rv;
    }

    /**
     * <p>Processed message counter; legacy method, no longer tracked.
     *
     * @param processedSuccessfully the number of successfully processed messages, ignored
     * @param failedProcessing the number of messages that failed to process, ignored
     */
    public void incrementProcessed(int processedSuccessfully, int failedProcessing) {
        // intentionally empty - legacy method from strict speed calculator, no longer tracked
    }

    /**
     * <p>Count a tunnel participation agreement and record its time.
     */
    public void incrementAgreedTo() {
        _lifetimeAgreedTo.incrementAndGet();
        _lastAgreedTo = _context.clock().now();
    }

    /**
     * <p>Count a tunnel rejection at the given severity and record its time.
     *
     * @param severity how much the peer doesnt want to participate in the
     *                 tunnel (large == more severe)
     */
    public void incrementRejected(int severity) {
        _lifetimeRejected.incrementAndGet();
        long now = _context.clock().now();
        if (severity >= TUNNEL_REJECT_CRIT) {_lastRejectedCritical = now;}
        else if (severity >= TUNNEL_REJECT_BANDWIDTH) {_lastRejectedBandwidth = now;}
        else if (severity >= TUNNEL_REJECT_TRANSIENT_OVERLOAD) {_lastRejectedTransient = now;}
        else if (severity >= TUNNEL_REJECT_PROBABALISTIC_REJECT) {_lastRejectedProbabalistic = now;}
        // a rejection is always a rejection, don't factor based on severity,
        // which could impact our ability to avoid a congested peer
        _rejectRate.addData(1);
    }

    /**
     * <p>Count a tunnel build timeout (peer did not respond in time) and record when.
     * Tracked separately from rejections because a peer that is slow to answer is
     * not a peer that refused - the request may have died inside it, or the reply
     * on the way back.
     * <p>It does count toward {@link #getAcceptanceRatio}: a request that was never
     * answered is not one that was accepted.
     */
    public void incrementTimedOut() {
        _lifetimeTimedOut.incrementAndGet();
        _lastTimedOut = _context.clock().now();
        _rejectRate.addData(1);
    }

    /**
     * <p>Count a build that we sent through this peer and that expired unanswered.
     * <p>Every hop of an expired build earns this, while only the peer we
     * contacted earns {@link #incrementTimedOut()}: the request may never have
     * reached the others, so charging them a timeout would penalise them for a
     * failure this file cannot attribute. Recording the ask costs nothing and
     * fixes what that care left broken - an expired build used to leave no mark
     * at all on its middle hops, so they stayed "never asked" candidates and
     * exploratory selection kept betting on the same silent peers.
     * <p>No rate stat and no timestamp: this is not evidence about the peer,
     * only a note that probing it already bought its answer.
     *
     * @since 0.9.72+
     */
    public void incrementAsked() {
        _lifetimeAsked.incrementAndGet();
    }

    /**
     * <p>Define this rate as the probability it really failed.
     *
     * @param pct = probability * 100
     */
    public void incrementFailed(int pct) {
        _lifetimeFailed.incrementAndGet();
        _failRate.addData(pct);
        _lastFailed = _context.clock().now();
    }

    /**
     * <p>Rejection rate statistics for this peer.
     *
     * @return the rejection rate
     */
    public RateStat getRejectionRate() {return _rejectRate;}
    /**
     * <p>Failure rate statistics for this peer.
     *
     * @return the failed rate
     */
    public RateStat getFailedRate() {return _failRate;}

    /**
     * <p>How often the lifetime counters decay, as a whole interval.
     * <p>Eight hours, not fifteen minutes. At 3/4 per interval the shorter period
     * made a peer forget its own record faster than it could accumulate one: 50
     * accepted builds fell to 16 within an hour and under 1 within four, so a *good*
     * history decayed exactly as fast as a bad one. Eight hours gives a half-life
     * near 19 hours, so an established record takes about 128 hours to fall to 1%
     * and a peer's last few days of behaviour dominate its ratio.
     *
     * @since 0.9.71+
     */
    static final long DECAY_INTERVAL_MS = 8 * 60 * 60 * 1000L;
    /** <p>Numerator of the rejection rate decay. */
    private static final long DECAY_NUMERATOR = 3;
    /** <p>Denominator of the rejection rate decay. */
    private static final long DECAY_DENOMINATOR = 4;

    /**
     * <p>Apply the lifetime-counter decay if its interval has elapsed.
     * <p>Deliberately does not coalesce the {@link RateStat}s. Those are folded by
     * {@link #coalesceStats} on the caller's own cadence, and folding them again
     * here would advance their windows twice as often as the statistic's consumers
     * expect. A caller that only wants the decay — the tier reorganise walking every
     * candidate — can call this cheaply: one volatile read and one comparison, with
     * real work only on the pass that actually crosses the interval.
     * <p>Must be called with the write lock held when called from the reorganise, so
     * the tier membership being read and the counters being decayed are consistent.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    public void decayLifetimeCounters(long now) {
        if (now - _lastCoalesce < DECAY_INTERVAL_MS) {return;}
        _lastCoalesce = now;
        decayCounter(_lifetimeAgreedTo, "lifetimeAgreedTo");
        decayCounter(_lifetimeRejected, "lifetimeRejected");
        decayCounter(_lifetimeTimedOut, "lifetimeTimedOut");
        decayCounter(_lifetimeAsked, "lifetimeAsked");
        decayCounter(_lifetimeFailed, "lifetimeFailed");
        decayCounter(_lifetimeTestSucceeded, "lifetimeTestSucceeded");
        decayCounter(_lifetimeTestFailed, "lifetimeTestFailed");
    }

    /**
     * <p>Coalesce the rate statistics and periodically decay lifetime counters.
     * <p>Lifetime counters {@link #_lifetimeAgreedTo}, {@link #_lifetimeRejected},
     * {@link #_lifetimeTimedOut}, {@link #_lifetimeAsked}, {@link #_lifetimeFailed},
     * {@link #_lifetimeTestSucceeded} and {@link #_lifetimeTestFailed} are decayed
     * at 75% per 8 hours (matching {@link DBHistory}).  This prevents unbounded
     * growth across restarts and ensures stale history does not permanently
     * block peers from tiers.  Recency is handled by the RateStats
     * (10-minute and 1-hour windows) and by selection gates.
     */
    public void coalesceStats() {
        if (_log.shouldDebug()) {_log.debug("Coalescing Profile Manager stats");}
        _rejectRate.coalesceStats();
        _failRate.coalesceStats();

        decayLifetimeCounters(_context.clock().now());
    }

    /**
     * <p>Apply decay to a counter. 3/4 per 8 h = ~1% after 128 hours.
     *
     * @param counter the lifetime counter to scale down, left alone when already zero
     * @param name the counter's name, for the debug log
     */
    private void decayCounter(AtomicLong counter, String name) {
        long val = counter.get();
        if (val > 0) {
            long newVal = val * DECAY_NUMERATOR / DECAY_DENOMINATOR;
            if (newVal != val) {
                counter.set(newVal);
                if (_log.shouldDebug()) {
                    _log.debug("Decayed " + name + ": " + val + " -> " + newVal);
                }
            }
        }
    }

    /** <p>The platform line separator. */
    private static final String NL = System.getProperty("line.separator");
    /** <p>Comment rule line of the history file. */
    private static final String HR = "# ----------------------------------------------------------------------------------------";

    /**
     * <p>Write the tunnel history to the stream, including comments.
     *
     * @param out the stream to write the properties-formatted history to
     * @throws IOException if the stream rejects a write
     */
    public void store(OutputStream out) throws IOException {
        store(out, true);
    }

    /**
     * <p>Write the data from the profile to the stream.
     *
     * @param out the stream to write the properties-formatted history to
     * @param addComments add comment lines to the output
     * @throws IOException if the stream rejects a write
     * @since 0.9.41
     */
    public void store(OutputStream out, boolean addComments) throws IOException {
        StringBuilder buf = new StringBuilder(512);
        if (addComments) {
            buf.append(HR).append(NL);
            buf.append("# Tunnel History").append(NL);
            buf.append(HR).append(NL).append(NL);
        }
        if (_lastAgreedTo != 0) {addDate(buf, addComments, "lastAgreedTo", _lastAgreedTo, "Last time peer agreed to participate in a tunnel:");}
        if (_lastRejectedCritical != 0) {addDate(buf, addComments, "lastRejectedCritical", _lastRejectedCritical, "Last time peer refused tunnel participation (Critical):");}
        if (_lastRejectedBandwidth != 0) {addDate(buf, addComments, "lastRejectedBandwidth", _lastRejectedBandwidth, "Last time peer refused tunnel participation (Bandwidth):");}
        if (_lastRejectedTransient != 0) {addDate(buf, addComments, "lastRejectedTransient", _lastRejectedTransient, "Last time peer refused tunnel participation (Transient):");}
        if (_lastRejectedProbabalistic != 0) {addDate(buf, addComments, "lastRejectedProbabalistic", _lastRejectedProbabalistic, "Last time peer refused tunnel participation (Probabalistic):");}
        if (_lastFailed != 0) {addDate(buf, addComments, "lastFailed", _lastFailed, "Last time of participating tunnel failure for peer:");}
        if (_lastTestedSuccessfully != 0) {addDate(buf, addComments, "lastTestedSuccessfully", _lastTestedSuccessfully, "Last time a tunnel test through the peer passed:");}
        if (_lastTestFailed != 0) {addDate(buf, addComments, "lastTestFailed", _lastTestFailed, "Last time a tunnel test through the peer failed:");}
        if (_lifetimeAgreedTo.get() > 0) {add(buf, addComments, "lifetimeAgreedTo", _lifetimeAgreedTo.get(), "Total tunnels peer agreed to participate in: " + _lifetimeAgreedTo.get());}
        if (_lifetimeRejected.get() > 0) {add(buf, addComments, "lifetimeRejected", _lifetimeRejected.get(), "Total tunnels peer refused to participate in: " + _lifetimeRejected.get());}
        if (_lifetimeTimedOut.get() > 0) {add(buf, addComments, "lifetimeTimedOut", _lifetimeTimedOut.get(), "Total tunnel builds that timed out waiting for response: " + _lifetimeTimedOut.get());}
        if (_lifetimeAsked.get() > 0) {add(buf, addComments, "lifetimeAsked", _lifetimeAsked.get(), "Total builds sent through this peer that expired unanswered: " + _lifetimeAsked.get());}
        if (_lifetimeFailed.get() > 0) {add(buf, addComments, "lifetimeFailed", _lifetimeFailed.get(), "Total failed tunnels peer agreed to participate in: " + _lifetimeFailed.get());}
        if (_lifetimeTestSucceeded.get() > 0) {add(buf, addComments, "lifetimeTestSucceeded", _lifetimeTestSucceeded.get(), "Total tunnel tests the peer passed: " + _lifetimeTestSucceeded.get());}
        if (_lifetimeTestFailed.get() > 0) {add(buf, addComments, "lifetimeTestFailed", _lifetimeTestFailed.get(), "Total tunnel tests the peer failed: " + _lifetimeTestFailed.get());}
        out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        _rejectRate.store(out, "tunnelHistory.rejectRate", addComments);
        _failRate.store(out, "tunnelHistory.failRate", addComments);
    }

    /**
     * <p>Appends the date line to the history file.
     *
     * @param buf where the line is appended
     * @param addComments true to write the line as a comment
     * @param name the statistic name
     * @param val the statistic value, used as the date
     * @param description the text shown before the date
     */
    private static void addDate(StringBuilder buf, boolean addComments, String name, long val, String description) {
        if (addComments) {
            String when = val > 0 ? (new Date(val)).toString() : "Never";
            add(buf, true, name, val, description + ' ' + when);
            //buf.append("# ").append(description).append(' ').append(when).append(NL);
        } else {add(buf, false, name, val, description);}
    }

    /**
     * <p>Appends one statistic to the history file.
     *
     * @param buf where the line is appended
     * @param addComments true to write the line as a comment
     * @param name the statistic name
     * @param val the statistic value
     * @param description the text shown with the value
     */
    private static void add(StringBuilder buf, boolean addComments, String name, long val, String description) {
        if (addComments) {buf.append("# ").append(description).append(NL);}
        else {buf.append("tunnels.").append(name).append('=').append(val).append(NL);}
    }

    /**
     * <p>Restore the tunnel history fields from the given properties.
     *
     * @param props the persisted properties previously written by {@link #store(OutputStream, boolean)}
     */
    public void load(Properties props) {
        _lastAgreedTo = getLong(props, "tunnels.lastAgreedTo");
        _lastFailed = getLong(props, "tunnels.lastFailed");
        _lastTestedSuccessfully = getLong(props, "tunnels.lastTestedSuccessfully");
        _lastTestFailed = getLong(props, "tunnels.lastTestFailed");
        _lastRejectedCritical = getLong(props, "tunnels.lastRejectedCritical");
        _lastRejectedBandwidth = getLong(props, "tunnels.lastRejectedBandwidth");
        _lastRejectedTransient = getLong(props, "tunnels.lastRejectedTransient");
        _lastRejectedProbabalistic = getLong(props, "tunnels.lastRejectedProbabalistic");
        _lifetimeAgreedTo.set(getLong(props, "tunnels.lifetimeAgreedTo"));
        _lifetimeFailed.set(getLong(props, "tunnels.lifetimeFailed"));
        _lifetimeRejected.set(getLong(props, "tunnels.lifetimeRejected"));
        _lifetimeTimedOut.set(getLong(props, "tunnels.lifetimeTimedOut"));
        _lifetimeAsked.set(getLong(props, "tunnels.lifetimeAsked"));
        _lifetimeTestSucceeded.set(getLong(props, "tunnels.lifetimeTestSucceeded"));
        _lifetimeTestFailed.set(getLong(props, "tunnels.lifetimeTestFailed"));
        try {
            _rejectRate.load(props, "tunnelHistory.rejectRate", true);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("The persisted reject rate is corrupt -> Resetting it" + Log.errorWords(iae));
        }
        try {
            _failRate.load(props, "tunnelHistory.failRate", true);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("The persisted failure rate is corrupt -> Resetting it" + Log.errorWords(iae));
        }
    }

    /**
     * <p>Reads a long property with a default of zero.
     *
     * @param props the properties read
     * @param key the property name
     * @return the value, zero if unparseable
     */
    private static final long getLong(Properties props, String key) {
        return ProfilePersistenceHelper.getLong(props, key);
    }
}
