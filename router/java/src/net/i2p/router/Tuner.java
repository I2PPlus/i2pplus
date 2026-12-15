package net.i2p.router;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.lang.reflect.Method;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.i2ptunnel.I2PTunnelHTTPServer;
import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.transport.udp.PeerState;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.transport.udp.SimpleBandwidthEstimator;
import net.i2p.router.transport.udp.EstablishmentManager;
import net.i2p.router.tunnel.BloomFilterIVValidator;
import net.i2p.router.tunnel.TunnelDispatcher;
import net.i2p.router.tunnel.pool.BuildHandler;
import net.i2p.router.tunnel.pool.BuildExecutor;
import net.i2p.router.tunnel.pool.BuildRequestor;
import net.i2p.router.tunnel.pool.GhostPeerManager;
import net.i2p.router.tunnel.pool.ParticipatingThrottler;
import net.i2p.router.tunnel.pool.RequestThrottler;
import net.i2p.router.tunnel.pool.TestJob;
import net.i2p.router.tunnel.pool.TunnelPeerSelector;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.tunnel.pool.TunnelPoolManager;
import net.i2p.router.transport.FIFOBandwidthRefiller;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.ntcp.NTCPConnection;
import net.i2p.router.transport.ntcp.Reader;
import net.i2p.router.transport.ntcp.Writer;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.util.SyntheticREDQueue;
import net.i2p.router.client.ClientManagerFacadeImpl;
import net.i2p.router.networkdb.kademlia.ExploreJob;
import net.i2p.router.networkdb.kademlia.IterativeSearchJob;
import net.i2p.router.networkdb.kademlia.SearchJob;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.util.CoDelBlockingQueue;
import net.i2p.router.util.CoDelPriorityBlockingQueue;
import net.i2p.router.util.DecayingBloomFilter;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

/**
 * <p>General-purpose adaptive tuner. Observes network and system stats,
 * adjusts tunable parameters to optimize router performance.
 * <p>Runs every 5 seconds via {@link SimpleTimer2}. Each tick samples
 * transport worker-stage CPU and updates the transport thread pool params;
 * every 15th-second tick runs the full cycle for all other params. Each
 * parameter implements an AIMD-style feedback loop bounded within safe ranges:
 * <ol>
 *   <li>Read observed stat (60s rolling average)</li>
 *   <li>Compute target value from observed stat + cross-references</li>
 *   <li>Clamp target to [min, max]</li>
 *   <li>Apply health-based dampening when system is degraded</li>
 *   <li>Accelerate rollback when param diverges from default</li>
 *   <li>Call applyValue() to push the new value to the router</li>
 * </ol>
 * <p>New parameters are added by extending {@link BaseParam} and
 * implementing:
 * <ul>
 *   <li>{@code applyValue(int)} — push value to router subsystem</li>
 *   <li>{@code getRuntimeValue()} — read current value from subsystem</li>
 *   <li>{@code getObservedStat(RouterContext)} — read primary signal</li>
 *   <li>{@code computeTarget(double)} — feedback logic with cross-refs</li>
 * </ul>
 * <p>Params can be tuned live via the console UI or persisted to
 * {@code autotune.config} (separate from {@code router.config}).
 * Auto-revert to factory defaults triggers when system health drops
 * below 0.3.
 *
 * @since 0.9.70+
 */
public class Tuner extends SimpleTimer2.TimedEvent {

    /** <p>The router context supplying stats and config. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The tunable parameters, in registration order. */
    private final List<TunableParam> _params;
    /**
     * <p>The same parameters keyed by name, built once after registration, for the
     * cross-parameter invariant checks in {@link #enforceInvariants}.
     */
    private final Map<String, BaseParam> _paramsByName = new HashMap<String, BaseParam>();
    /** <p>Whether the unregistered-invariant-name warning has been emitted. */
    private boolean _invariantGapWarned;
    /** <p>The autotune settings read from the config. */
    private final AutotuneConfig _autotune;
    /** <p>Transport worker thread params updated every {@link #FAST_CYCLE_MS}. */
    private final Set<TunableParam> _fastParams = new HashSet<TunableParam>();
    /** <p>Time of the last fast tuning pass. */
    private long _lastFastCycle;
    /** <p>Time of the last slow tuning pass. */
    private long _lastSlowCycle;
    /**
     * <p>The interval between full tuning passes, in ms. Named because the pinned
     * report converts a cycle count into a duration with it.
     */
    static final int SLOW_CYCLE_MS = 15 * 1000;
    /**
     * <p>The interval between passes for the params in {@link #_fastParams}, in ms.
     * Named because the confirmation gates are counted in time and have to be
     * converted into passes of the param's own cycle - see
     * {@link #confirmCycles(long, long)}.
     */
    static final int FAST_CYCLE_MS = 5 * 1000;
    /** <p>Health from the most recent slow cycle, shared with fast-cycle params. */
    private SystemHealth _lastHealth;

    /** <p>Period for short-term bandwidth stats. */
    static final long STAT_PERIOD = RateConstants.ONE_MINUTE;
    /** <p>Period for long-term bandwidth stats. */
    static final long STAT_PERIOD_LONG = RateConstants.TEN_MINUTES;
    /**
     * <p>Max history samples for sparklines. 120 samples at the 15s cycle is 30
     * minutes of history; the transport thread params sample every 5s, so the
     * same 120 samples cover 10 minutes.
     */
    static final int MAX_HISTORY = 120;

    /**
     * <p>Cross-parameter ordering invariants, as {lower, upper} param-name pairs.
     * <p>Each pair is tuned independently against its own feedback stat, so the
     * hill-climber can drive the "lower" member to its ceiling while the "upper"
     * member sits at its floor — a state no single param's range check can see.
     * When the pair inverts, the code that consumes it degenerates: streaming's
     * {@code computeRTO()} clamps to {@code [minResendDelay, maxResendDelay]},
     * and an inverted pair clamps every RTO to a value below the path RTT, so
     * every packet retransmits before its ACK can return.
     * <p>The peer-tier pairs are here for the same reason: each tier's floor
     * and ceiling only keep their own distance to the other in mind
     * ({@code min + 100} / {@code max - 100}), and the ranges allow the
     * crossing - a floor may climb to 2000 while its ceiling sinks toward 200.
     * <p>The tunnel-test pairs are here for the same reason. {@code TestJob}
     * clamps a test period into {@code [minTestPeriod, maxTestPeriod]} and a
     * retest delay between {@code minTestDelay} and twice {@code maxTestDelay},
     * and the bands allow the crossing: the period floor reaches 10,000ms while
     * the period ceiling starts at 3,000ms. Measured live, the two test periods
     * met at 10,000ms and 11,000ms - one step of range left between them.
     * <p>The RED pair is here because the two thresholds are one ramp:
     * {@code SyntheticREDQueue} scales drop probability across
     * {@code maxThreshold - minThreshold}, and its setters drop an update that would
     * cross them, so an inverted pair leaves one member pinned where the tuner keeps
     * proposing it and nothing moves. Its bands overlap once they are scaled from
     * the share bandwidth, so the crossing is reachable.
     * <p>Checked once per slow cycle; a violated pair resets both members to
     * their factory defaults.
     *
     * @since 0.9.72+
     */
    static final String[][] ORDER_INVARIANTS = {
        {"i2p.streaming.minResendDelay", "i2p.streaming.maxResendDelay"},
        {"i2p.streaming.maxRTO", "i2p.streaming.maxResendDelay"},
        {"i2p.streaming.initialResendDelay", "i2p.streaming.maxResendDelay"},
        {"RED_MIN_THRESHOLD", "RED_MAX_THRESHOLD"},
        {"udp.peer.minRTO", "udp.peer.initRTO"},
        {"udp.peer.initRTO", "udp.peer.maxRTO"},
        {"profileOrganizer.minFastPeers", "profileOrganizer.maxFastPeers"},
        {"profileOrganizer.minHighCapacityPeers",
         "profileOrganizer.maxHighCapacityPeers"},
        {"i2p.tunnel.testJob.minTestPeriod", "i2p.tunnel.testJob.maxTestPeriod"},
        {"tunnel.testJob.minTestDelay", "tunnel.testJob.maxTestDelay"},
    };

    /**
     * <p>Find the ordering invariants a set of parameter values violates.
     * <p>Pure helper so the pairing logic is unit-testable without a router.
     * A pair whose lower or upper member is not present in {@code values} is
     * skipped — a param that is not registered (or not yet readable) cannot be
     * said to violate anything.
     *
     * @param invariants pairs of {lower, upper} param names, see {@link #ORDER_INVARIANTS}
     * @param values current value of each parameter, keyed by param name
     * @return the violated pairs in table order; empty when every lower &lt;= upper
     * @since 0.9.72+
     */
    static List<String[]> findInversions(String[][] invariants, Map<String, Integer> values) {
        List<String[]> rv = new ArrayList<String[]>(invariants.length);
        for (String[] pair : invariants) {
            Integer lower = values.get(pair[0]);
            Integer upper = values.get(pair[1]);
            if (lower == null || upper == null)
                continue;
            if (lower.intValue() > upper.intValue())
                rv.add(pair);
        }
        return rv;
    }

    /**
     * <p>The second name of a pair with the package prefix the two share removed, so
     * the line states the shared prefix once. The cut is made at a dot, never
     * mid-word, and a pair that shares no prefix is printed in full both times.
     * <p>Pure helper so the layout is unit-testable.
     *
     * @param name the name to shorten
     * @param sibling the other member of the pair, whose shared prefix is implied
     * @return the shortened name, or {@code name} when there is no shared prefix
     * @since 0.9.72+
     */
    static String pairName(String name, String sibling) {
        int i = 0;
        while (i < name.length() && i < sibling.length() && name.charAt(i) == sibling.charAt(i))
            i++;
        int dot = name.lastIndexOf('.', i);
        return dot > 0 ? name.substring(dot + 1) : name;
    }

    /**
     * <p>Hold a target at or below a paired parameter's current value. A value of zero
     * or less means the partner has nothing readable to be a ceiling — the streaming
     * reflector returns 0 when the class is not loaded — so the target is left alone
     * rather than pinned at zero.
     * <p>Pure helper so the ordering is unit-testable without a router.
     *
     * @param target the proposed target
     * @param ceiling the paired parameter's current value
     * @return the target, lowered to the ceiling if it was above it
     * @since 0.9.72+
     */
    static int clampCeiling(int target, int ceiling) {
        return ceiling > 0 && target > ceiling ? ceiling : target;
    }

    /**
     * <p>Hold a target at or above a paired parameter's current value. See
     * {@link #clampCeiling} for the unreadable-partner case.
     *
     * @param target the proposed target
     * @param floor the paired parameter's current value
     * @return the target, raised to the floor if it was below it
     * @since 0.9.72+
     */
    static int clampFloor(int target, int floor) {
        return floor > 0 && target < floor ? floor : target;
    }

    /**
     * <p>Hold a value restored from autotune.config inside the range the parameter
     * has now.
     * <p>The persisted value is applied on the first pass, before any
     * measurement is read, and the range is code-level. Raising a parameter's
     * bound — as {@link #TEST_WINDOW_FLOOR_MIN} raises the tunnel test window
     * floor from 1000ms to 3000ms — leaves the previous session's value outside
     * it, and applying that value verbatim puts the collapsed limit back in
     * force for the whole session, in front of every measurement that would
     * have rejected it.
     *
     * @param value the value the previous session left in autotune.config
     * @param min the parameter's current lower bound
     * @param max the parameter's current upper bound
     * @return the value, inside [min, max]
     * @since 0.9.72+
     */
    static int clampRestoredValue(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * <p>Scale an observed round-trip time into a tuning floor for a timeout that
     * must stay above it.
     * <p>Pure helper so the no-data handling is unit-testable. A missing stat
     * (NaN) or a zero/negative average means "no evidence", not "zero RTT", so
     * the floor is 0 and the param's own range governs.
     *
     * @param observedRtt the observed RTT in ms, NaN when the stat has no events
     * @param multiplier headroom to allow above the RTT, e.g. 1.5 for one and a half RTTs
     * @return the floor in ms, or 0 when the RTT or the multiplier is unusable
     * @since 0.9.72+
     */
    static int rttFloorMs(double observedRtt, double multiplier) {
        if (Double.isNaN(observedRtt) || observedRtt <= 0 || multiplier <= 0)
            return 0;
        double floor = observedRtt * multiplier;
        return floor > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.round(floor);
    }

    /**
     * <p>Headroom a retransmit ceiling needs above the observed round-trip time, as a
     * multiple of it.
     * <p>A ceiling is where a backed-off timer lands, not where a healthy one
     * fires, so it has to sit above what the estimate can grow to. The estimate is
     * the smoothed RTT plus four times its variance, and a variance of half the
     * RTT - ordinary on a tunnel path with a 1.5s round trip - already needs three
     * RTTs. At 1.5 RTTs the ceiling is the timer value itself: every loss
     * retransmits at it, and the ceiling answers nothing. Measured live, both
     * streaming ceilings sat at 2,227ms on a 1,485ms path with 24.5% of sent
     * messages retransmitted.
     */
    static final double RETRANSMIT_CEILING_RTT_MULTIPLIER = 4.0d;

    /**
     * <p>Floor for a streaming retransmit ceiling - the observed round-trip time with
     * {@link #RETRANSMIT_CEILING_RTT_MULTIPLIER} of headroom above it.
     *
     * @param observedRtt the smoothed streaming RTT in ms, NaN when the stat has
     *                    no events
     * @return the floor in ms, or 0 when there is no RTT to scale
     * @since 0.9.72+
     */
    static int streamingCeilingFloorMs(double observedRtt) {
        return rttFloorMs(observedRtt, RETRANSMIT_CEILING_RTT_MULTIPLIER);
    }

    /**
     * <p>Absolute floor for the streaming resend-delay ceiling, in ms.
     * <p>The RTT multiple is only a floor while there is an RTT to multiply:
     * {@link #rttFloorMs} returns 0 for a signal with no events, and the ladder's
     * one downward branch then parks the ceiling on the band minimum - 1,000ms,
     * below one round trip on every path this router has. Measured live the pair
     * sat at 3,931ms, exactly four times a 983ms RTT, against shipped defaults of
     * 20,000ms here and 8,000ms for {@code i2p.streaming.maxRTO}; mainline lets
     * the same timer back off to 45,000ms ({@code Connection.MAX_RESEND_DELAY}).
     * A ceiling that cannot reach half the value the code ships is not a backoff
     * ceiling, it is a resend interval, and every stream to a silent peer hammers
     * at it: 4,299 retransmissions per 1,000 sends on the measured router.
     * <p>Half the shipped default, not the whole of it - the ladder is free to come
     * down from the ceiling on a fast clean path, but not below the point where a
     * backoff stops being a backoff.
     *
     * @see #MAX_RESEND_DELAY_CEILING_MIN_MS
     * @since 0.9.72+
     */
    static final int MAX_RESEND_DELAY_CEILING_MIN_MS = 10 * 1000;

    /**
     * <p>Absolute floor for the streaming RTO ceiling, in ms - half the 8,000ms
     * {@code i2p.streaming.maxRTO} ships with, for the reason given on
     * {@link #MAX_RESEND_DELAY_CEILING_MIN_MS}. Kept below that one because the
     * pair ordering holds this ceiling under the resend-delay ceiling, and an
     * effective RTO is {@code min(maxRTO, maxResendDelay)} at the point of use.
     *
     * @since 0.9.72+
     */
    static final int MAX_RTO_CEILING_MIN_MS = 4 * 1000;

    /**
     * <p>Floor for a streaming retransmit ceiling with the absolute minimum applied.
     * <p>{@link #streamingCeilingFloorMs} answers 0 when the RTT signal has no
     * events, which leaves a ceiling with nothing holding it up; this keeps the
     * RTT multiple when there is one and falls back to the shipped-default floor
     * when there is not.
     *
     * @param observedRtt the smoothed streaming RTT in ms, NaN when the stat has
     *                    no events
     * @param absoluteMinMs the floor to fall back to, see
     *                      {@link #MAX_RESEND_DELAY_CEILING_MIN_MS}
     * @return the floor in ms, never below {@code absoluteMinMs}
     * @since 0.9.72+
     */
    static int streamingCeilingFloorWithMinMs(double observedRtt, int absoluteMinMs) {
        return Math.max(streamingCeilingFloorMs(observedRtt), absoluteMinMs);
    }

    /**
     * <p>Floor for a retransmit ceiling - the slowest peer's own retransmit estimate
     * and the router-average confirm RTT with headroom, whichever is higher. A
     * ceiling is global and peer latencies are not, so a value tuned to the
     * average parks under the slow tail: every send to those peers expires its
     * retransmit timer before the ACK returns, collapsing the send window to one
     * MTU over and over on a path that is not lossy at all. The average cannot
     * see that tail; the worst per-peer estimate can.
     *
     * @param observedRtt the router-average confirm RTT in ms, NaN when no events
     * @param worstEstimate the highest per-peer retransmit estimate in ms,
     *                      {@code <= 0} or NaN when no peer has an RTT sample
     * @return the floor in ms, or 0 when neither input is usable
     * @since 0.9.72+
     */
    static int rtoCeilingFloorMs(double observedRtt, double worstEstimate) {
        int fromAverage = rttFloorMs(observedRtt, 1.5);
        if (Double.isNaN(worstEstimate) || worstEstimate <= 0) { return fromAverage; }
        int fromTail = worstEstimate > Integer.MAX_VALUE ? Integer.MAX_VALUE
                                                         : (int) Math.round(worstEstimate);
        return Math.max(fromAverage, fromTail);
    }

    /**
     * <p>Stat windows a slow signal may be read from, longest first.
     * <p>A slow signal is read over a long window so a one-minute dip cannot move a
     * parameter. A window that has not closed yet holds no events, and stats do not
     * cross a restart, so for the first hour of every session the longest window is
     * empty - the shorter ones are what a young router has instead.
     *
     * @since 0.9.72+
     */
    static final long[] STAT_WINDOWS = {
        RateConstants.ONE_HOUR, RateConstants.FIVE_MINUTES, RateConstants.ONE_MINUTE
    };

    /**
     * <p>Stat windows a trend is confirmed over, longest first.
     * <p>A trend read exists to look past a short-term spike, so the shortest
     * window - one minute - is deliberately not one of them. It is here so a
     * trend rule still has something to read before the hour has closed.
     *
     * @since 0.9.72+
     */
    static final long[] TREND_WINDOWS = {
        RateConstants.ONE_HOUR, RateConstants.FIVE_MINUTES
    };

    /**
     * <p>Stat windows a build duration is read over when it bounds a budget, longest
     * first.
     * <p>The one-minute window is excluded deliberately: it is the blip, and a
     * duration read from it is a floor that moves every pass. Measured live over 40
     * minutes, {@code i2p.tunnel.build.requestTimeout} was rewritten 125 times
     * between 5,323ms and 8,323ms while its own step is 1,000ms, because the floor
     * under it was twice a one-minute average of {@code tunnel.buildClientSuccess}
     * - a mean of a handful of builds, which swings by seconds on its own. The
     * five-minute window is not a fallback here because the build stats are
     * registered with one-minute, ten-minute and hourly rates only, so asking for
     * five minutes answers "no such window" and the floor would fall to its hard
     * minimum for the first hour of every session.
     *
     * @since 0.9.72+
     */
    static final long[] BUILD_DURATION_WINDOWS = {
        RateConstants.ONE_HOUR, RateConstants.TEN_MINUTES
    };

    /**
     * <p>Pure decision: the average of the longest window that has closed.
     * <p>Windows are given longest first, and a window with no closed events is
     * skipped rather than read as zero - an empty window is "nothing measured",
     * not "measured nothing".
     *
     * @param eventCounts events in each window's last closed period, same order as
     *                    {@code averages}, 0 when the window has not closed
     * @param averages    each window's average value, NaN when unreadable
     * @return the average of the longest window with events, NaN when none has any
     * @since 0.9.72+
     */
    static double firstClosedWindowAverage(long[] eventCounts, double[] averages) {
        if (eventCounts == null || averages == null)
            return Double.NaN;
        int count = Math.min(eventCounts.length, averages.length);
        for (int i = 0; i < count; i++) {
            if (eventCounts[i] > 0)
                return averages[i];
        }
        return Double.NaN;
    }

    /**
     * <p>Pure decision: the rate whose close time identifies a stat's current reading.
     * <p>Prefer the window the tuning rules read, so the stamp advances exactly when
     * the figure a decision used can change. A stat registered without that window
     * has no such rate - {@code udp.sendConfirmTime} carries one minute, ten minutes
     * and an hour - and asking a {@link RateStat} for a period nobody registered
     * answers null, which every caller reads as "no stamp" and treats as a fresh
     * reading. Measured live, the window-reuse counter stayed at zero for five hours
     * on a router that moved its parameters 10,639 times, because the helper asked
     * for a five-minute rate the stat never had.
     * <p>Failing that, take the shortest window the stat does carry: that is how
     * often a new reading can appear, which is the same question.
     *
     * @param rs the stat to choose from, or null when the name was never registered
     * @return the rate to read a close time from, or null when there is none to read
     * @since 0.9.72+
     */
    static Rate statPeriodRate(RateStat rs) {
        if (rs == null) {return null;}
        Rate rate = rs.getRate(STAT_PERIOD);
        if (rate != null) {return rate;}
        long[] periods = rs.getPeriods();
        if (periods == null || periods.length == 0) {return null;}
        long shortest = Long.MAX_VALUE;
        for (long period : periods) {
            if (period > 0 && period < shortest) {shortest = period;}
        }
        return shortest == Long.MAX_VALUE ? null : rs.getRate(shortest);
    }

    /** <p>Stat prefix for per-stage CPU usage (pct of one core, 100 = full core). */
    static final String STAGE_STAT_PREFIX = "tuner.stageCpu.";

    /**
     * <p>Transport worker thread name prefixes tracked for CPU saturation. Each
     * entry is the stem the owning transport class gives its worker threads -
     * the same string that class passes to its thread factory - so a stage is
     * matched by the name the thread actually carries. Five entries once
     * drifted from the stems at the naming sites: the handler pool names its
     * threads {@code UDPPktH} while the table said {@code UDPPktHandler}, and
     * the NTCP reader, writer and finisher sites say {@code NTCPRX},
     * {@code NTCPTX} and {@code NTCPFin} while the table carried longer forms.
     * Those stages matched no live thread, reported no CPU, and the pool-scaling
     * rules that read them saw an idle transport. The test
     * TunerCpuStageNamesTest pins every entry to the stem the owning class
     * actually uses.
     * <p>No stage is listed for the UDP message-receiver pool: SSU2 reassembles
     * and delivers inside the peer state, so that pool's queue is never fed and
     * its threads never run.
     */
    private static final String[] CPU_STAGES = {
        "UDPPktH", "NTCPRX", "NTCPTX", "NTCPFin",
        "UDPReceiver", "UDPSender", "UDPEstab", "UDPPktPusher", "NTCPPumper"
    };

    /** <p>Per-thread CPU time source; getThreadCpuTime() returns -1 on unsupported JVMs. */
    private static final ThreadMXBean _threadMXBean = ManagementFactory.getThreadMXBean();
    /** <p>Per-stage CPU state, updated each cycle by {@link #sampleStageCpu}. */
    private final Map<String, StageCpu> _stageCpu = new HashMap<String, StageCpu>();
    /** <p>Per-thread stage and previous CPU time, keyed by thread id. */
    private final ThreadCpuTable _threadCpu = new ThreadCpuTable();
    /** <p>Wall clock of the previous CPU sample cycle. */
    private long _lastCpuSampleMs;

    /** <p>CPU saturation state of one transport worker stage. */
    private static class StageCpu {
        /** <p>Stage name, matches a {@link #CPU_STAGES} prefix. */
        final String name;
        /** <p>Per-cycle accumulator, flushed to {@link #coresPct} at cycle end. */
        double sum;
        /** <p>Total cores consumed last cycle (1.0 = one full core). */
        double coresPct;
        /** <p>Consecutive cycles at or above 75% of a core. */
        int streak;

        /**
         * <p>Creates the CPU record for one named stage.
         *
         * @param name the stage name
         */
        StageCpu(String name) { this.name = name; }
    }

    /** <p>Sample per-thread CPU time per stage, once per fast tune cycle (5s). */
    private void sampleStageCpu() {
        long now = System.currentTimeMillis();
        if (_lastCpuSampleMs > 0) {
            long wallMs = now - _lastCpuSampleMs;
            // The MXBean allocates a fresh id array per call, so ids are enumerated once
            // per cycle and everything keyed off them lives in the table's own
            // primitive arrays.
            long[] ids = _threadMXBean.getAllThreadIds();
            int count = ids.length;
            _threadCpu.beginCycle(ids, count);
            resolveThreadNames(ids, count);
            for (int i = 0; i < count; i++) {
                long id = ids[i];
                // A thread outside the tracked stages is never attributed, so
                // its CPU time is never read. Ids are 1-based; the bean rejects
                // anything else.
                int stage = _threadCpu.stageOf(id);
                if (stage < 0 || id < 1) continue;
                long cpu;
                try {
                    cpu = _threadMXBean.getThreadCpuTime(id);
                } catch (IllegalArgumentException | UnsupportedOperationException e) {
                    continue;
                }
                if (cpu < 0) continue;
                long prev = _threadCpu.cpuOf(id);
                _threadCpu.setCpu(id, cpu);
                if (prev < 0) continue;
                long delta = cpu - prev;
                if (delta < 0) {
                    // The counter ran backwards, which means this id has been
                    // handed to a different thread: drop the cached stage so
                    // the name is read again instead of trusted.
                    _threadCpu.setStage(id, ThreadCpuTable.UNRESOLVED);
                    continue;
                }
                double cores = delta / 1e9 / (wallMs / 1000.0);
                if (cores <= 0) continue;
                double pct = Math.min(1000.0, cores * 100.0);
                String stageName = CPU_STAGES[stage];
                StageCpu sc = _stageCpu.get(stageName);
                if (sc == null) {
                    sc = new StageCpu(stageName);
                    _stageCpu.put(stageName, sc);
                }
                sc.sum += pct;
                _context.statManager().addRateData(STAGE_STAT_PREFIX + stageName, Math.round(pct));
            }
            for (StageCpu sc : _stageCpu.values()) {
                sc.coresPct = sc.sum;
                sc.sum = 0;
                if (sc.coresPct >= 75) {
                    sc.streak++;
                } else {
                    sc.streak = 0;
                }
            }
        }
        _lastCpuSampleMs = now;
    }

    /**
     * <p>Stage a thread belongs to, by name.  First match in {@link #CPU_STAGES}
     * order wins, and it is the prefix, not the full name, that names the stat
     * and the {@code StageCpu} entry.
     *
     * @param threadName a live thread's name, never null
     * @return index into {@link #CPU_STAGES}, or {@link ThreadCpuTable#NO_STAGE}
     * @since 0.9.71+
     */
    static int stageFor(String threadName) {
        for (int i = 0; i < CPU_STAGES.length; i++) {
            if (threadName.startsWith(CPU_STAGES[i]))
                return i;
        }
        return ThreadCpuTable.NO_STAGE;
    }

    /**
     * <p>Read the names of threads this cycle has not classified yet.
     * <p>Caching a thread id's stage is sound because a running thread is never
     * renamed: every {@code setName} call in the router sits inside a thread
     * factory, before the thread starts.  An id whose CPU counter ran backwards
     * is a reused id and is reset to {@link ThreadCpuTable#UNRESOLVED} by
     * {@link #sampleStageCpu}, so its name is read again rather than trusted.
     *
     * @param ids thread ids sampled this cycle, in any order; ids below 1 are
     *            ignored
     * @param count how many entries at the start of ids are valid, never more
     *              than ids.length
     */
    private void resolveThreadNames(long[] ids, int count) {
        long[] unseenIds = nameBatch(ids, count, _threadCpu);
        if (unseenIds.length == 0) return;
        ThreadInfo[] infos;
        try {
            infos = _threadMXBean.getThreadInfo(unseenIds, 0);
        } catch (IllegalArgumentException iae) {
            // A bean rejection must not take the tune cycle with it: this runs on a
            // shared SimpleTimer2 thread, and losing it stops all autotuning.
            if (_log.shouldWarn())
                _log.warn("Skipping per-thread CPU attribution this cycle: " + iae);
            return;
        }
        for (int i = 0; i < unseenIds.length; i++) {
            ThreadInfo info = infos[i];
            String name = (info != null) ? info.getThreadName() : null;
            _threadCpu.setStage(unseenIds[i], (name != null) ? stageFor(name) : ThreadCpuTable.NO_STAGE);
        }
    }

    /**
     * <p>The thread ids whose stage is not known yet, as one exact-length batch for
     * {@link ThreadMXBean#getThreadInfo(long[], int)}.
     * <p>The batch is allocated here rather than filled into a reused field,
     * because a tune cycle is not single-threaded with respect to itself:
     * {@link #timeReached()} schedules the next cycle before running this one, so
     * two cycles can be inside the sample at once. A shared scratch buffer then
     * hands {@code getThreadInfo} slots the other cycle never wrote, and the bean
     * rejects an id of 0 by voiding the whole batch - one cycle loses every
     * thread it was about to name.
     * <p>Thread ids are 1-based and the bean throws on anything else, so an id
     * below 1 is dropped here rather than passed on and caught.
     *
     * @param ids thread ids sampled this cycle, in any order
     * @param count how many entries at the start of ids are valid, never more
     *              than ids.length
     * @param table the cycle's stage table, read for each id's state
     * @return the ids needing a name, in input order, empty if every id is
     *         already classified
     * @since 0.9.72+
     */
    static long[] nameBatch(long[] ids, int count, ThreadCpuTable table) {
        long[] batch = new long[count];
        int unseen = 0;
        for (int i = 0; i < count; i++) {
            long id = ids[i];
            if (id < 1)
                continue;
            if (table.stageOf(id) == ThreadCpuTable.UNRESOLVED)
                batch[unseen++] = id;
        }
        return unseen == count ? batch : Arrays.copyOf(batch, unseen);
    }

    /**
     * <p>Thread-id keyed sample state for {@link #sampleStageCpu}: per live
     * thread, which {@link #CPU_STAGES} entry its name matched and the CPU
     * nanoseconds recorded at the previous sample.
     * <p>Open addressed with linear probing.  Entries are never deleted one by
     * one: a cycle republishes the still-live ids into a spare table and swaps
     * it in, so a dead thread's stage and baseline leave together.
     */
    static final class ThreadCpuTable {
        /** <p>Name read, and it matches no {@link #CPU_STAGES} prefix. */
        static final int NO_STAGE = -1;
        /** <p>Name not read yet; needs a {@link ThreadInfo} lookup next cycle. */
        static final int UNRESOLVED = -2;
        /** <p>No CPU baseline recorded for this id yet. */
        static final long NO_CPU = -1L;
        /** <p>Empty slot marker; no live thread is reported with id 0. */
        private static final long EMPTY = 0L;

        /** <p>Live generation of the table. */
        private Slots _live = new Slots(64);
        /** <p>Scratch the next cycle fills before it becomes the live generation. */
        private Slots _spare = new Slots(64);

        /**
         * <p>One generation of the table: parallel arrays probed by the same index,
         * keyed by thread id so no id is ever boxed.
         */
        private static final class Slots {
            /** <p>Thread id per slot, {@link ThreadCpuTable#EMPTY} when free. */
            long[] ids;
            /** <p>CPU ns at the previous sample, {@link ThreadCpuTable#NO_CPU} when none. */
            long[] cpu;
            /** <p>{@link #CPU_STAGES} index, {@link ThreadCpuTable#UNRESOLVED} when unknown. */
            byte[] stage;
            /** <p>Capacity minus one, so a probe wraps with a mask instead of a modulo. */
            int mask;
            /** <p>Entries in use. */
            int size;

            /**
             * <p>Creates an open-addressed id table of the given capacity.
             *
             * @param capacity minimum number of ids it must hold
             */
            Slots(int capacity) {
                int cap = 64;
                while (cap < capacity * 2) cap <<= 1;
                ids = new long[cap];
                cpu = new long[cap];
                stage = new byte[cap];
                mask = cap - 1;
                size = 0;
            }

            /** <p>Empties the table. */
            void clear() {
                Arrays.fill(ids, EMPTY);
                Arrays.fill(cpu, NO_CPU);
                Arrays.fill(stage, (byte) UNRESOLVED);
                size = 0;
            }

            /**
             * <p>Finds the slot holding the id in the open addressed table.
             *
             * @param id the id to look up
             * @return the slot holding it, -1 when it is absent
             */
            int index(long id) {
                int idx = hash(id) & mask;
                while (ids[idx] != EMPTY) {
                    if (ids[idx] == id) return idx;
                    idx = (idx + 1) & mask;
                }
                return -1;
            }

            /**
             * <p>Records a build id with its stage and CPU time.
             *
             * @param id the build id to record
             * @param stageVal the stage index
             * @param cpuNs the CPU time used, in ns
             * @return the slot the record was placed in
             */
            int insert(long id, int stageVal, long cpuNs) {
                if ((size + 1) * 2 > ids.length) rehash();
                int idx = hash(id) & mask;
                while (ids[idx] != EMPTY)
                    idx = (idx + 1) & mask;
                ids[idx] = id;
                stage[idx] = (byte) stageVal;
                cpu[idx] = cpuNs;
                size++;
                return idx;
            }

            /** <p>Doubles the table and reinserts every record. */
            private void rehash() {
                long[] oldIds = ids;
                byte[] oldStage = stage;
                long[] oldCpu = cpu;
                int cap = ids.length;
                ids = new long[cap * 2];
                cpu = new long[cap * 2];
                stage = new byte[cap * 2];
                mask = ids.length - 1;
                size = 0;
                for (int i = 0; i < cap; i++) {
                    if (oldIds[i] != EMPTY)
                        insert(oldIds[i], oldStage[i], oldCpu[i]);
                }
            }
        }

        /**
         * <p>Empty table; threads are admitted by the first
         * {@link #beginCycle(long[], int)}.
         */
        ThreadCpuTable() {}

        /**
         * <p>Start a sample cycle: carry stage and CPU baseline forward for the
         * given live thread ids and make them the table's contents.
         * <p>An id the previous generation did not hold enters
         * {@link #UNRESOLVED} with {@link #NO_CPU}; an id no longer reported
         * drops out.  A reused id whose predecessor was still live one cycle
         * ago does carry a stale entry forward — {@link #sampleStageCpu} spots
         * it as a backwards CPU counter and resets the stage.
         *
         * @param ids   live thread ids from the MXBean
         * @param count number of valid entries in {@code ids}
         */
        void beginCycle(long[] ids, int count) {
            Slots live = _live;
            _spare.clear();
            for (int i = 0; i < count; i++) {
                long id = ids[i];
                int idx = live.index(id);
                if (idx < 0)
                    _spare.insert(id, UNRESOLVED, NO_CPU);
                else
                    _spare.insert(id, live.stage[idx], live.cpu[idx]);
            }
            _live = _spare;
            _spare = live;
        }

        /**
         * <p>Stage recorded for a thread id.
         *
         * @param id 1-based MXBean thread id from the current sample
         * @return index into {@link #CPU_STAGES}, or {@link #NO_STAGE} /
         *         {@link #UNRESOLVED}
         */
        int stageOf(long id) {
            int idx = _live.index(id);
            return (idx < 0) ? UNRESOLVED : _live.stage[idx];
        }

        /**
         * <p>Record the stage a thread id belongs to.
         *
         * @param id    1-based MXBean thread id from the current sample
         * @param stage {@link #CPU_STAGES} index, {@link #NO_STAGE} or
         *              {@link #UNRESOLVED}
         */
        void setStage(long id, int stage) {
            Slots live = _live;
            int idx = live.index(id);
            if (idx < 0)
                live.insert(id, stage, NO_CPU);
            else
                live.stage[idx] = (byte) stage;
        }

        /**
         * <p>CPU nanoseconds recorded at the previous sample.
         *
         * @param id 1-based MXBean thread id from the current sample
         * @return the baseline, or {@link #NO_CPU} when there is none
         */
        long cpuOf(long id) {
            int idx = _live.index(id);
            return (idx < 0) ? NO_CPU : _live.cpu[idx];
        }

        /**
         * <p>Record the CPU nanoseconds for this sample.
         *
         * @param id  1-based MXBean thread id from the current sample
         * @param cpu nanoseconds, as returned by the MXBean
         */
        void setCpu(long id, long cpu) {
            int idx = _live.index(id);
            if (idx >= 0)
                _live.cpu[idx] = cpu;
        }

        /**
         * <p>Number of live threads currently tracked.
         *
         * @return count of occupied slots in the live generation
         */
        int size() { return _live.size; }

        /**
         * <p>Mixes an id into a table slot index.
         *
         * @param id the build id
         * @return the slot index
         */
        private static int hash(long id) {
            int h = (int) (id ^ (id >>> 32));
            h *= 0x9E3779B1;
            return h ^ (h >>> 16);
        }
    }

    /**
     * <p>Thread growth step for a CPU-saturated stage: +1 at &gt;= 75% of a core
     * sustained over two cycles, +2 at &gt;= 150%, +3 at &gt;= 300%.  Severe
     * saturation (&gt;= 200% total) triggers immediately after a single cycle.
     *
     * @param stage a {@link #CPU_STAGES} prefix
     * @return 0 when not saturated, else the number of threads to add
     */
    private int stageGrowth(String stage) {
        StageCpu sc = _stageCpu.get(stage);
        if (sc == null || sc.coresPct < 75)
            return 0;
        if (sc.coresPct >= 200 && sc.streak >= 1)
            return 3;
        if (sc.streak < 2)
            return 0;
        if (sc.coresPct >= 300)
            return 3;
        if (sc.coresPct >= 150)
            return 2;
        return 1;
    }

    /**
     * <p>Whether the JVM has CPU headroom to add worker threads.
     * Gated on 60s-smoothed process load: growth is allowed while at least one
     * full core of capacity remains unused, so 1-core machines never grow.
     *
     * @return true if at least one core of capacity is free
     */
    private boolean cpuHeadroom() {
        return SystemVersion.getCPULoadCores() < SystemVersion.getCores() - 1;
    }

    /**
     * <p>Cap pool size by active transport connections: one extra thread above the
     * minimum per {@code divisor} connections. Bounds worst-case thread count
     * without creating threads on its own — demand signals drive actual growth.
     *
     * @param t the transport, or null if not running (no constraint)
     * @param min the pool minimum
     * @param max the pool maximum
     * @param divisor connections per extra thread
     * @return the effective cap
     */
    private int peerScaledCap(Transport t, int min, int max, int divisor) {
        if (t == null) return max;
        int peers = t.countActivePeers();
        if (peers <= 0) return max;
        return Math.max(min, Math.min(max, min + peers / divisor));
    }

    /**
     * <p>UDP transport, or null if not available.
     *
     * @return the UDP transport or null
     */
    private UDPTransport getUDPTransport() {
        Transport t = _context.commSystem().getTransports().get(UDPTransport.STYLE);
        return t instanceof UDPTransport ? (UDPTransport) t : null;
    }

    /**
     * <p>NTCP transport, or null if not available.
     *
     * @return the NTCP transport or null
     */
    private NTCPTransport getNTCPTransport() {
        Transport t = _context.commSystem().getTransports().get(NTCPTransport.STYLE);
        return t instanceof NTCPTransport ? (NTCPTransport) t : null;
    }

    /** <p>I2CP internal queue size — static so ClientManager can read it without circular dep. */
    private static volatile int internalQueueSize = SystemVersion.isSlow() ? 256 : 512;

    /**
     * <p>Untested tunnel cap multiplier, tuned in-memory only.
     * No subsystem consumer reads {@code i2p.tunnel.untestedMultiplier}, so the value
     * lives in this static (not {@code router.config}) purely to track the last
     * autotuned setting across applyValue/getRuntimeValue calls.
     * -1 = no tuned value yet; use the config-or-default path.
     * @since 0.9.71+
     */
    private static volatile int untestedMultiplier = -1;

    /** <p>Max time (ms) a message may sit in the outbound dispatch queue before being dropped. */
    private static volatile int maxDispatchAgeMs = 3000;

    /**
     * <p>The last autotuned CoDel target and interval, in ms. The queues carry the
     * value per instance and offer no reading, and the tuning path never writes the
     * {@code router.codelTarget} / {@code router.codelInterval} config properties,
     * so reading those back reported a value that never moved after an apply.
     * Like {@link #untestedMultiplier} these track the last autotuned setting only.
     * -1 = no tuned value yet; use the config-or-default path.
     * @since 0.9.72+
     */
    private static volatile int codelTargetMs = -1;
    /** <p>Cached CoDel interval in ms, -1 until first set. */
    private static volatile int codelIntervalMs = -1;

    /**
     * <p>The value a param last applied, or the config-or-default reading when nothing
     * has been applied yet.
     *
     * <p>Some params push a value into a component that offers no reading back - the
     * CoDel queues hold theirs per instance, with no static getter. Those params'
     * getRuntimeValue() used to read a config property the tuning path never writes,
     * so a successful apply was indistinguishable from a setter that refused to move,
     * and the cycle re-applied and re-warned forever. They record what they applied
     * and read it back through here instead.
     *
     * @param tuned the last applied value, or -1 when nothing has been applied
     * @param fallback the config-or-default reading to use until then
     * @return the applied value if there is one, otherwise fallback
     * @since 0.9.72+
     */
    static int tunedOr(int tuned, int fallback) {
        return tuned >= 0 ? tuned : fallback;
    }

    /**
     * <p>Records the tuned dispatch age. The startup tunables, the auto-tuner's apply
     * and the console override all write it here, so the verify and the transport's
     * GetBidsJob read one value.
     *
     * @param value the max time in ms a message may sit in the outbound dispatch queue
     * @since 0.9.72+
     */
    static void setMaxDispatchAgeMs(int value) {
        maxDispatchAgeMs = value;
    }

    /** <p>Priority for I/O handler threads — boosted under load, reduced when idle. */
    private static volatile int handlerThreadPriority = Thread.NORM_PRIORITY;

    /**
     * <p>Records the tuned I/O handler thread priority, so the verify and
     * {@link #getHandlerThreadPriority()} read one value.
     *
     * @param priority the thread priority to apply, in {@link Thread} scale
     * @since 0.9.72+
     */
    static void setHandlerThreadPriority(int priority) {
        handlerThreadPriority = priority;
    }

    /**
     * <p>Per-pool test budget for client tunnels — high enough to never throttle.
     * Global caps (maxQueuedTests, hardLimit) protect the job queue instead.
     */

    private static volatile int testClientBudget = 256;

    /**
     * <p>Retest delay backoff multiplier (percent, 100 = 1x).
     * Increases under job queue pressure to free test capacity for UNTESTED tunnels.
     * Range 100 (no backoff) to 800 (8x).
     */
    private static volatile int testRetestBackoff = 100;

    /**
     * <p>Extra tunnels to build beyond target per pool when build failure rate is high.
     * Computed from build success rate. Range 0-10.
     */
    private static volatile int buildFailureBuffer = 0;

    /**
     * <p>Minimum INITIAL_RTO target (ms) in the Tuner's {@code computeTarget(double)}.
     * Prevents the Tuner from setting RTO too low, which causes
     * spurious retransmits and wasted bandwidth.
     * Default 6000ms — accommodates typical I2P RTT up to ~3s without
     * premature retransmit (coherent with the 9000ms streaming-side default);
     * the Tuner raises from there for higher-latency paths.
     * @since 0.9.70+
     */
    private static volatile int initialRtoFloor = 6000;

    /**
     * <p>The handler thread priority.
     * @return the target priority for I/O handler threads
     * @since 0.9.70+
     */
    public static int getHandlerThreadPriority() { return handlerThreadPriority; }

    /**
     * <p>Adjust the current thread's priority to the target handler priority.
     * Call this from handler thread main loops — lightweight volatile read.
     * Critical threads (watchdog, event pumper, job queue) should NOT call this.
     *
     * @since 0.9.70+
     */
    public static void adjustHandlerPriority() {
        int target = handlerThreadPriority;
        Thread t = Thread.currentThread();
        if (t.getPriority() != target) {
            try { t.setPriority(target); }
            catch (SecurityException se) { /* ignore */ }
        }
    }

    /**
     * <p>The max dispatch age in ms.
     * @return the age, in ms
     * @since 0.9.70+
     */
    public static int getMaxDispatchAgeMs() { return maxDispatchAgeMs; }

    /**
     * <p>The I2CP internal queue size.
     * @return the current I2CP internal queue size
     * @since 0.9.70+
     */
    public static int getInternalQueueSize() { return internalQueueSize; }

    /**
     * <p>The test client budget.
     * @return tunnels tested concurrently per client pool (default 256)
     */
    public static int getTestClientBudget() { return testClientBudget; }
    /**
     * <p>The test retest backoff.
     * @return retest delay multiplier as a percent, 100 = no backoff, up to 800
     */
    public static int getTestRetestBackoff() { return testRetestBackoff; }
    /**
     * <p>The build failure buffer.
     * @return extra tunnels built beyond target per pool, 0-10
     */
    public static int getBuildFailureBuffer() { return buildFailureBuffer; }

    /**
     * <p>The I2CP internal queue size, clamped to a sane range (called by Tuner).
     *
     * @param size the queue size
     * @since 0.9.70+
     */
    public static void setInternalQueueSize(int size) {
        internalQueueSize = Math.max(internalQueueSizeMin(),
                                     Math.min(internalQueueSizeMax(), size));
    }

    /**
     * <p>The smallest queue size {@link #setInternalQueueSize} accepts.
     *
     * @return half the platform default, in messages
     * @since 0.9.72+
     */
    static int internalQueueSizeMin() {
        return (SystemVersion.isSlow() ? 256 : 512) / 2;
    }

    /**
     * <p>The largest queue size {@link #setInternalQueueSize} accepts.
     *
     * @return four times the platform default, in messages
     * @since 0.9.72+
     */
    static int internalQueueSizeMax() {
        return (SystemVersion.isSlow() ? 256 : 512) * 4;
    }

    /** <p>Subsystem labels for grouping in the UI. */
    public static final String SUB_TRANSPORT = "Transport";
    /** <p>Tunnel subsystem identifier. */
    public static final String SUB_TUNNEL = "Tunnel";
    /** <p>Streaming subsystem identifier. */
    public static final String SUB_STREAMING = "Streaming";
    /** <p>I2CP subsystem identifier. */
    public static final String SUB_I2CP = "I2CP";
    /** <p>Congestion subsystem identifier. */
    public static final String SUB_CONGESTION = "Congestion";
    /** <p>Crypto subsystem identifier. */
    public static final String SUB_CRYPTO = "Crypto";
    /** <p>Router subsystem identifier. */
    public static final String SUB_ROUTER = "Router";
    /** <p>NetDB subsystem identifier. */
    public static final String SUB_NETDB = "NetDB";
    /** <p>Peers subsystem identifier. */
    public static final String SUB_PEER = "Peers";
    /** <p>Transit subsystem identifier. */
    public static final String SUB_TRANSIT = "Transit";

    /** <p>Maximum heap available, in bytes. */
    private static final long MAX_MEMORY = SystemVersion.getMaxMemory();
    /** <p>CPU cores available. */
    private static final int CORES = SystemVersion.getCores();
    /** <p>True on a machine too slow for the default budgets. */
    private static final boolean IS_SLOW = SystemVersion.isSlow();
    /** <p>Memory scale factor, one per 256 MB of heap, at least 1. */
    private static final int MEM_FACTOR = Math.max(1, (int)(MAX_MEMORY / (256L * 1024 * 1024)));
    /** <p>Core count for scaling, at least 1. */
    private static final int CORE_FACTOR = Math.max(1, CORES);

    /**
     * <p>Memory-derived ceiling for per-peer initial concurrent messages:
     * ~1 message per 8MB of max heap, clamped to a sane band. Mirrors the
     * scaling used by {@link MaxConcurrentMessagesParam} so the initial value
     * can never exceed what the JVM can reasonably hold.
     *
     * @return one initial concurrent message per 8 MB of max heap, clamped to
     *         [64, 1024]
     */
    private static int memoryDerivedInitMsgMax() {
        return Math.max(64, Math.min(1024, (int) (SystemVersion.getMaxMemory() / (8 * 1024 * 1024))));
    }

    /**
     * <p>The ceiling the tuner may propose for udp.peer.initConcurrentMsgs.
     *
     * <p>Capped by what {@link net.i2p.router.transport.udp.PeerState#setInitConcurrentMsgs}
     * itself accepts: a target above that is rewritten back to the current value and
     * then reads forever as a param that will not take effect.
     *
     * @return the memory-derived ceiling, never past the setter's own 256
     * @since 0.9.72+
     */
    static int initConcurrentMsgsMax() {
        return Math.min(memoryDerivedInitMsgMax(), 256);
    }

    /**
     * <p>The floor the tuner may propose for {@code MAX_RI_LOOKUP_TIME}.
     *
     * <p>{@link IterativeSearchJob#setMaxRouterInfoLookupTime} floors its argument at
     * 5s. The parameter declared 3s as its minimum, so every target in 3000-4999 was
     * rewritten up to 5000 on the way in and the parameter could never reach its own
     * bottom — it reported the floor as unreachable rather than as already applied.
     *
     * @return the setter's own floor, in ms
     * @since 0.9.72+
     */
    static int riLookupFloorMs() {
        return 5000;
    }

    /**
     * <p>The ceiling the tuner may propose for {@code MAX_LS_LOOKUP_TIME}.
     *
     * <p>{@link IterativeSearchJob#setMaxLeaseSetLookupTime} clamps to the total
     * search-time cap, which the operator controls through
     * {@code netdb.maxSearchTime} (floor 10s). A fixed 15s ceiling left a 5s band of
     * the range unreachable on such a router: every target in it was rewritten on the
     * way in and read back as "did not take effect".
     *
     * @return the highest value the setter can hold, in ms
     * @since 0.9.72+
     */
    static int lsLookupCeilingMs() {
        return (int) IterativeSearchJob.getMaxSearchTime();
    }
    /**
     * <p>Memory-derived ceiling for the I2PTunnel client worker pool and its admission
     * gate. A thread-per-connection {@link java.util.concurrent.SynchronousQueue} pool
     * holds one OS thread (JVM stack + framing) per admitted connection, so the pool
     * (and the gate that floors it) must never be allowed past a thread count the max
     * heap can plausibly host. ~1 thread per 2MB of max heap, floored at 256 so even a
     * constrained router keeps a sane baseline, clamped to the 16384 hard cap. Mirrors
     * the memory scaling pattern of {@link #memoryDerivedInitMsgMax}.
     *
     * @return the memory-feasible thread ceiling for the client proxy pool
     * @since 0.9.71+
     */
    private static int memoryDerivedClientThreadMax() {
        return Math.max(256, Math.min(16384, (int) (SystemVersion.getMaxMemory() / (2 * 1024 * 1024))));
    }
    /**
     * <p>Ceiling for one server tunnel's private handler pool, given the summed
     * handler-thread budget every server tunnel shares.
     * <p>The per-tunnel ceiling and the summed budget used to be derived the same
     * way, both from {@link #memoryDerivedClientThreadMax()}, so on a 4 GiB heap
     * each tunnel's pool could reach the whole 2,048-thread budget and the
     * ceilings summed to N times it. A live router moved both parameters to
     * 2,044-2,048 in lockstep, because both read the same aggregate queue depth,
     * and the only thing keeping the total honest was
     * {@code TunnelControllerGroup.scaleDemandsToCeiling()} trimming the pools
     * after they had been sized. Dividing the budget across the pools that have
     * to share it is what makes the ceilings sum to the budget by construction.
     *
     * @param budget the summed handler-thread budget all server tunnels share
     * @param pools how many server tunnels own a handler pool; 0, 1 or a failed
     *              lookup (-1) leaves the whole budget to the one pool
     * @param min the floor, so a large number of tunnels cannot starve one
     * @param hardMax the parameter's own ceiling, above which it cannot go
     * @return the ceiling for one tunnel's private pool, at least {@code min}
     * @since 0.9.72+
     */
    static int perTunnelThreadCap(int budget, int pools, int min, int hardMax) {
        int cap = pools > 1 ? budget / pools : budget;
        return Math.max(min, Math.min(hardMax, cap));
    }
    /** <p>ML-KEM precalc min/max — each pair ~3.5KB, scale with cores and memory. */
    private static final int MLKEM_FACTOR = Math.max(MEM_FACTOR, CORE_FACTOR);
    /** <p>Smallest ML-KEM precomputation pool allowed. */
    private static final int MLKEM_PRECALC_MIN = Math.max(512, 8 * MLKEM_FACTOR);
    /** <p>Largest ML-KEM precomputation pool allowed. */
    private static final int MLKEM_PRECALC_MAX = Math.max(16384, 64 * MLKEM_FACTOR);

    /**
     * <p>The ceiling the tuner may propose for crypto.mlkem.precalcMin.
     *
     * <p>The factory caps the pool at its byte budget rather than at its hard cap, so
     * a floor above that is rewritten back on the way in and the param looks stuck.
     *
     * @return the declared ceiling, never past {@code MLKEMKeyFactory.getByteCap()}
     * @since 0.9.72+
     */
    static int mlkemPreCalcMax() {
        return Math.min(MLKEM_PRECALC_MAX, net.i2p.router.crypto.pqc.MLKEMKeyFactory.getByteCap());
    }
    /** <p>X25519/EDH precalc — each pair ~64 bytes, scale with cores and memory. */
    private static final int XDH_FACTOR = Math.max(MEM_FACTOR, CORE_FACTOR);
    /** <p>Smallest X25519 precomputation pool allowed. */
    private static final int XDH_PRECALC_MIN = Math.max(256, 128 * XDH_FACTOR);
    /** <p>Largest X25519 precomputation pool allowed. */
    private static final int XDH_PRECALC_MAX = Math.max(32768, 2048 * XDH_FACTOR);
    /** <p>Smallest EDH precomputation pool allowed. */
    private static final int EDH_PRECALC_MIN = Math.max(128, 64 * XDH_FACTOR);
    /** <p>Largest EDH precomputation pool allowed. */
    private static final int EDH_PRECALC_MAX = Math.max(16384, 1024 * XDH_FACTOR);

    /**
     * <p>Compute a system-scaled value: base * factor, bounded by min and max.
     * Factor is max(memFactor, coreFactor), halved for slow systems.
     *
     * @param base unscaled value for the detected hardware
     * @param hardMin floor the result is clamped to
     * @param hardMax ceiling the result is clamped to
     * @return the scaled value, constrained to [hardMin, hardMax]
         */
    static int scaleForSystem(int base, int hardMin, int hardMax) {
        int factor = Math.max(MEM_FACTOR, CORE_FACTOR);
        if (IS_SLOW) factor = Math.max(1, factor / 2);
        return Math.max(hardMin, Math.min(hardMax, base * factor));
    }

    /**
     * <p>Returns current heap memory pressure as a ratio from 0.0 (no pressure)
     * to 1.0 (heap full). Used to scale cache sizes and buffer pools.
     * <p>Public because it is the router-wide reading for this signal, and
     * tunables outside this class size themselves against it too.
     *
     * @return heap pressure, 0.0 to 1.0
     * @since 0.9.70+
     */
    public static double getMemoryPressure() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0) return 0.0;
        long used = rt.totalMemory() - rt.freeMemory();
        return Math.min(1.0, Math.max(0.0, (double) used / max));
    }

    /**
     * <p>Manages the autotune.config file — separate from {@code router.config}.
     * <p>Stores tuner metadata (value, default, min, max, step) for each
     * param, and is the only file the tuner persists to. Each param's
     * {@code applyValue()} sets the runtime value in the live subsystem
     * (streaming, transport, ...) and deliberately does not write
     * {@code router.config}, so an auto-tuned value never outlives the tuning
     * decision that produced it and never competes with an operator's
     * {@code router.config} entry. The one deliberate {@code router.config} write is the
     * one-time legacy cleanup in {@code purgeOldTunerProps()}, which
     * deletes pre-autotune.config {@code tuner.*} keys and sets the
     * migration marker.
     * <p>Writes are throttled: values are marked dirty and flushed to
     * disk at most once per 5 minutes ({@link #save}). Use
     * {@link #forceSave} for unconditional writes (e.g. shutdown).
     *
     * @since 0.9.70+
     */
    public static class AutotuneConfig {
        /** <p>File the tuned values are saved to. */
        private static final String FILENAME = "autotune.config";
        /** <p>Shortest time between saves of the tuned values. */
        private static final long SAVE_INTERVAL_MS = 5 * 60 * 1000L;
        /** <p>The autotune.config file. */
        private final File _file;
        /** <p>The tuned values read from or written to the file. */
        private final Properties _props;
        /** <p>Logger for this class. */
        private final Log _log;
        /** <p>True since a tuned value changed without a save. */
        private volatile boolean _dirty;
        /** <p>Time of the last save of the tuned values. */
        private volatile long _lastSaveMs;

        /**
         * <p>Load the autotune config for the given context.
         *
         * @param ctx the router context
         */
        public AutotuneConfig(RouterContext ctx) {
            _file = new File(ctx.getRouterDir(), FILENAME);
            _props = new Properties();
            _log = ctx.logManager().getLog(Tuner.class);
            load();
        }

        /** <p>Reads the saved tuned values from the file. */
        private void load() {
            if (!_file.exists()) return;
            FileInputStream fis = null;
            try {
                fis = new FileInputStream(_file);
                _props.load(fis);
            } catch (IOException ioe) {
                _log.warn("Error loading " + _file, ioe);
            } finally {
                if (fis != null) { try { fis.close(); } catch (IOException ig) { /* load already failed and was logged; a close failure adds nothing */ } }
            }
        }

        /** <p>Write to disk only if dirty and ≥5min since last write. */
        public void save() {
            if (!_dirty) return;
            long now = System.currentTimeMillis();
            if (now - _lastSaveMs < SAVE_INTERVAL_MS) return;
            write();
        }

        /** <p>Unconditional write — used on shutdown and form saves. */
        public void forceSave() {
            if (!_dirty) return;
            write();
        }

        /** <p>Writes the tuned values to the file. */
        private void write() {
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(_file);
                _props.store(fos, "Auto-tuner persisted state — do not edit manually");
                _dirty = false;
                _lastSaveMs = System.currentTimeMillis();
            } catch (IOException ioe) {
                _log.warn("Error saving " + _file, ioe);
            } finally {
                if (fos != null) { try { fos.close(); } catch (IOException ig) { /* save already failed and was logged; a close failure adds nothing */ } }
            }
        }

        /**
         * <p>Read a property value.
         *
         * @param key property key
         * @return the stored value, or null if the key is unset
         */
        String getProperty(String key) {
            return _props.getProperty(key);
        }

        /**
         * <p>Read an integer property value.
         *
         * @param key property key
         * @param defaultVal value to return when the key is unset or unparseable
         * @return the stored value as an int, or defaultVal
         */
        int getInt(String key, int defaultVal) {
            String val = _props.getProperty(key);
            if (val != null) {
                try { return Integer.parseInt(val); }
                catch (NumberFormatException nfe) { /* corrupt or hand-edited value; use the caller default */ }
            }
            return defaultVal;
        }

        /**
         * <p>Property to set in the tuner config.
         *
         * @param key the property key
         * @param value the property value
         */
        public void setProperty(String key, String value) {
            _props.setProperty(key, value);
            _dirty = true;
        }

        /**
         * <p>Property to drop from the tuner config, so a cleared manual override
         * does not linger as a key the next restart reads back as a pin.
         *
         * @param key the property key to drop
         * @since 0.9.72+
         */
        public void removeProperty(String key) {
            if (_props.remove(key) != null) {
                _dirty = true;
            }
        }

        /**
         * <p>Autotune config file.
         *
         * @return the backing file, which need not exist until the first save
         */
        File getFile() { return _file; }
    }

    /**
     * <p>The tuner with all tunable parameters.
     *
     * @param ctx the router context
     */
    public Tuner(RouterContext ctx) {
        super(ctx.simpleTimer2());
        _context = ctx;
        _log = ctx.logManager().getLog(Tuner.class);
        _autotune = new AutotuneConfig(ctx);
        applyStartupTunables(_autotune, ctx);
        _params = new ArrayList<TunableParam>(72);

        // Transport — NTCP/UDP/SSU
        _params.add(new AckFrequencyParam());
        _params.add(new DataMessageTimeoutParam());
        _params.add(new HandlerThreadPriorityParam());
        _params.add(new IbEstablishTimeParam());
        _params.add(new MaxConcurrentEstablishParam());
        _params.add(new MaxConcurrentMessagesParam());
        _params.add(new InitConcurrentMsgsParam());
        _params.add(new MinConcurrentMsgsParam());
        InitRTOParam initRto = new InitRTOParam();
        _params.add(initRto);
        addFastParam(initRto);
        MinRTOParam minRto = new MinRTOParam();
        _params.add(minRto);
        addFastParam(minRto);
        UdpMaxRtoParam udpMaxRto = new UdpMaxRtoParam();
        _params.add(udpMaxRto);
        addFastParam(udpMaxRto);
        _params.add(new MaxSendWindowParam());
        _params.add(new PostRTOWindowParam());
        _params.add(new MaxDispatchAgeParam());
        _params.add(new MaxQueuedOutboundParam());
        _params.add(new MaxWriteBufsParam());
        _params.add(new NtcpFailsafeFreqParam());
        _params.add(new NTCPQueueCapacityParam());
        NtcpReaderThreadsParam ntcpReader = new NtcpReaderThreadsParam();
        _params.add(ntcpReader);
        addFastParam(ntcpReader);
        NtcpSendFinisherThreadsParam ntcpFinisher = new NtcpSendFinisherThreadsParam();
        _params.add(ntcpFinisher);
        addFastParam(ntcpFinisher);
        NtcpWriterThreadsParam ntcpWriter = new NtcpWriterThreadsParam();
        _params.add(ntcpWriter);
        addFastParam(ntcpWriter);
        _params.add(new NtcpEstablishTimeParam());
        _params.add(new ObEstablishTimeParam());
        _params.add(new RdnsPoolSizeParam());
        _params.add(new SendPoolCapacityParam());
        UDPHandlerThreadsParam udpHandler = new UDPHandlerThreadsParam();
        _params.add(udpHandler);
        addFastParam(udpHandler);
        _params.add(new SentMessagesCleanTimeParam());
        _params.add(new OutboundMsgExpirationParam());

        // Tunnel
        _params.add(new BuildFirstHopTimeoutParam());
        _params.add(new BuildHandlerMaxQueueParam());
        _params.add(new BuildRequestTimeoutParam());
        _params.add(new IbMsgsPerPumpParam());
        _params.add(new MaxConcurrentBuildsParam());
        _params.add(new ActivityWindowParam());
        _params.add(new LookupLimitParam());
        _params.add(new PercentLookupLimitParam());
        _params.add(new MaxParticipatingTunnelsParam());
        _params.add(new ObMsgsPerPumpParam());
        _params.add(new PerTunnelBweDivisorParam());
        _params.add(new PumperQueueCapacityParam());
        _params.add(new PumperThreadsParam());
        _params.add(new ReplenishFrequencyParam());
        _params.add(new RequeueTimeParam());
        _params.add(new SelectorLoopDelayParam());
        _params.add(new PumperIdleLpsParam());
        _params.add(new TestJobMaxDelayParam());
        _params.add(new TestJobMaxPeriodParam());
        _params.add(new TestJobMaxQueuedParam());
        _params.add(new TestJobMinDelayParam());
        _params.add(new TestJobMinPeriodParam());
        _params.add(new TunnelGrowthFactorParam());
        _params.add(new I2PTunnelServerHandlerThreadsParam());
        _params.add(new I2PTunnelServerThreadsParam());
        _params.add(new I2PTunnelServerBacklogParam());
        I2PTunnelServerIOTransferParam ioTransfer = new I2PTunnelServerIOTransferParam();
        _params.add(ioTransfer);
        // Fast cycle: body-transfer backlog must grow the budget within ~5s,
        // not wait for the 15s slow tick — a 15s lag under concurrent downloads
        // pushes Senders into the browser body-stall window.
        addFastParam(ioTransfer);
        _params.add(new I2PTunnelServerIOStallTimeoutParam());
        I2PTunnelClientRunnerMaxParam clientRunnerMax = new I2PTunnelClientRunnerMaxParam();
        _params.add(clientRunnerMax);
        addFastParam(clientRunnerMax);
        I2PTunnelClientMaxConnectionsParam clientMaxConnections = new I2PTunnelClientMaxConnectionsParam();
        _params.add(clientMaxConnections);
        addFastParam(clientMaxConnections);
        _params.add(new SocketConnectTimeoutParam());
        _params.add(new BuildHandlerThreadsParam());

        // Throttling
        _params.add(new ParticipatingThrottleMinParam());
        _params.add(new ParticipatingThrottleMaxParam());
        _params.add(new ParticipatingThrottlePctParam());
        _params.add(new TransitRejectThresholdParam());
        _params.add(new TransitRejectSteepnessParam());
        _params.add(new TransitLoadWeightParam());
        _params.add(new RequestThrottleMinParam());
        _params.add(new RequestThrottleMaxParam());
        _params.add(new RequestThrottlePctParam());
        _params.add(new RequestThrottleBurstParam());
        _params.add(new RequestRejectThresholdParam());
        _params.add(new RequestRejectSteepnessParam());
        _params.add(new RequestLoadWeightParam());
        // Sustained load thresholds
        _params.add(new RequestHighLoadLagParam());
        _params.add(new RequestHighLoadCpuParam());
        _params.add(new RequestModerateLoadLagParam());
        _params.add(new RequestModerateLoadCpuParam());
        _params.add(new RequestSustainedModerateLoadParam());
        // Pool backoff
        _params.add(new PoolFailureThresholdParam());
        _params.add(new PoolBackoffMsParam());
        _params.add(new TunnelTargetBufferParam());
        _params.add(new UntestedMultiplierParam());
        _params.add(new FirstHopFailureCooldownParam());
        _params.add(new FirstHopFailureThresholdParam());
        _params.add(new StaleBuildThresholdParam());
        _params.add(new ConcurrencyThrottleThresholdParam());
        _params.add(new ConcurrencyRestoreThresholdParam());

        // Streaming
        _params.add(new CongestionAvoidanceGrowthParam());
        _params.add(new ImmediateAckDelayParam());
        _params.add(new InitialAckDelayParam());
        _params.add(new InitialResendDelayParam());
        _params.add(new InitialRTOParam());
        InitialWindowSizeParam initialWindowSize = new InitialWindowSizeParam();
        _params.add(initialWindowSize);
        // Fast cycle: the initial window governs the first few RTTs of every
        // new connection, so it is worth reacting within 5s of a path change
        // rather than waiting out the 15s slow cycle.
        addFastParam(initialWindowSize);
        _params.add(new StreamingReceiveWorkersParam());
        // The accept path's three knobs. None of them was reachable from the
        // tuning page before: the queue cap and the worker pool had override hooks
        // nothing wrote, so only router.config governed them in a running router,
        // and the per-destination SYN guard had no hook at all and had never shed
        // a single SYN.
        _params.add(new SynQueueSizeParam());
        _params.add(new AcceptWorkersParam());
        _params.add(new InboundSynRateParam());
        _params.add(new MaxRetransmissionsParam());
        _params.add(new MaxResendDelayParam());
        _params.add(new MaxRTOParam());
        _params.add(new RTOMultiplierParam());
        _params.add(new MaxRttParam());
        _params.add(new MaxSlowStartWindowParam());
        _params.add(new TimerThreadsParam());
        MaxWindowSizeParam maxWindowSize = new MaxWindowSizeParam();
        _params.add(maxWindowSize);
        // Fast cycle: a single fast stream's throughput is pinned to this
        // ceiling; climbing within 5s (not 15s) unlocks a fast pipe quickly
        // and lets memory/loss pressure pull a bad ceiling back down quickly.
        addFastParam(maxWindowSize);
        _params.add(new MinResendDelayParam());
        _params.add(new MinPacingRateParam());
        _params.add(new PassiveFlushDelayParam());
        _params.add(new SlowStartGrowthParam());
        _params.add(new InactivityTimeoutParam());
        _params.add(new MaxSynResendsParam());
        _params.add(new ConnectTimeoutMultiplierParam());
        _params.add(new MaxInboundBufferParam());
        _params.add(new MaxStreamsParam());

        // I2CP
        _params.add(new InternalQueueSizeParam());
        _params.add(new WriterQueueSizeParam());

        // Congestion — CoDel + Westwood + RED
        _params.add(new CodelIntervalParam());
        _params.add(new CodelTargetParam());
        _params.add(new REDMaxDropProbParam());
        _params.add(new REDMaxThresholdParam());
        _params.add(new REDMinThresholdParam());
        _params.add(new WestwoodDecayFactorParam());

        // Crypto — precalc pools
        _params.add(new EDHPreCalcMinParam());
        _params.add(new MLKEMPreCalcMinParam());
        _params.add(new XDHPreCalcMinParam());

        // Router
        _params.add(new GoodDeficitThrottleParam());
        _params.add(new PeerOutboundQueueParam());
        _params.add(new ThrottleRejectExponentParam());
        _params.add(new TransitThrottleFactorParam());
        _params.add(new MessageProcessingThrottleParam());

        // NetDB
        _params.add(new NetDBMaxConcurrentParam());
        _params.add(new NetDBSearchLimitParam());
        _params.add(new NetDBSingleSearchTimeParam());
        _params.add(new NetDBMaxSearchTimeParam());
        _params.add(new LsLookupTimeoutParam());
        _params.add(new RiLookupTimeoutParam());
        _params.add(new ResendTimeoutParam());
        _params.add(new LeaseResendCountParam());
        _params.add(new ExploreBredthParam());
        _params.add(new TunnelIVFilterMParam());

        // Peers
        _params.add(new MaxFastPeersParam());
        _params.add(new MaxProfilesParam());
        _params.add(new MinFastPeersParam());
        _params.add(new LossyThresholdParam());
        _params.add(new MinHighCapPeersParam());
        _params.add(new MaxHighCapPeersParam());

        // Index the params by name for the cross-parameter invariant checks
        for (TunableParam param : _params)
            _paramsByName.put(param.getName(), (BaseParam) param);
        linkOrderInvariants();

        // Purge stale tuner.* keys from router.config (one-time cleanup)
        purgeOldTunerProps(ctx);
        // Per-stage CPU usage stats, one per tracked transport worker stage
        long[] cpuRates = new long[] { RateConstants.ONE_MINUTE };
        for (String stage : CPU_STAGES) {
            _context.statManager().createRequiredRateStat(STAGE_STAT_PREFIX + stage,
                "CPU usage of " + stage + " worker threads (pct of one core)", "Tuner", cpuRates);
        }
        // A param that throws every cycle is otherwise invisible: the cycle
        // handler swallows it and the param silently never tunes.
        _context.statManager().createRequiredRateStat(PARAM_UPDATE_FAILED_STAT,
            "Tunable params whose update threw during a tuning cycle", "Tuner", cpuRates);
        // How many params are held at one end of their range. Written every slow
        // cycle since it was added, and never created: StatManager drops an unknown
        // name with only a DEBUG line, so the one number that says how much of the
        // Tuner has stopped optimizing recorded nothing while looking like a working
        // counter. The hour and day buckets are what a range change gets judged
        // against - the minute bucket is four cycles and moves with the load.
        _context.statManager().createRequiredRateStat(PARAM_PINNED_STAT,
            "Tunable params held at one end of their range", "Tuner",
            new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR, RateConstants.ONE_DAY });
        // How many params never read a number from the stat they are tuned on.
        // Written every slow cycle once the stat windows have filled; a param
        // whose signal is missing is not optimizing either, and the pinned
        // counter above cannot tell that case from a range that is too tight.
        _context.statManager().createRequiredRateStat(PARAM_BLIND_STAT,
            "Tunable params whose signal produced no value since startup", "Tuner",
            new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR, RateConstants.ONE_DAY });
        // Steps taken on a stat window the Tuner had already acted on. A counter
        // for a suspicion, not a fix: the cycle is 15s and the shortest bucket a
        // rule reads is a minute, and no pacing constant is chosen until this
        // says how many steps that is actually costing.
        _context.statManager().createRequiredRateStat(PARAM_WINDOW_REUSE_STAT,
            "Tunable param steps taken on an already-read stat window", "Tuner",
            new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR, RateConstants.ONE_DAY });
        // The throttle target as the rule computed it. The units of the Tuner's
        // raw integers had only ever been inferred from a logged clamp, and this
        // gauge is what settles them from the next window - written every cycle
        // since it was added, and never created, so it settled nothing.
        _context.statManager().createRequiredRateStat(
            MessageProcessingThrottleParam.THROTTLE_TARGET_STAT,
            "Message processing throttle target as the rule computed it", "Tuner", cpuRates);
    }

    /**
     * <p>Apply the configured values at startup, clamped to the tunable ranges
     * enforced by MaxDispatchAgeParam / HandlerThreadPriorityParam. These
     * fields feed {@link #adjustHandlerPriority()} and GetBidsJob before the tunable
     * machinery takes over; an out-of-range priority would make setPriority()
     * throw in every handler loop, and a negative dispatch age is nonsense.
     * Kept in a static method (called once from the constructor) so the
     * statics are not written from instance construction.
     *
     * @param autotune the shared autotune config used as the BaseParam fallback
     * @param ctx the router context
     */
    private static void applyStartupTunables(AutotuneConfig autotune, RouterContext ctx) {
        BaseParam.sharedAutotune = autotune;
        setMaxDispatchAgeMs(Math.max(2000, Math.min(30000,
                ctx.getProperty("i2p.router.maxDispatchAge", 3000))));
        setHandlerThreadPriority(Math.max(Thread.MIN_PRIORITY + 2,
                Math.min(Thread.MAX_PRIORITY - 1,
                ctx.getProperty("i2p.router.handlerThreadPriority", Thread.NORM_PRIORITY))));
    }

    /**
     * <p>Remove old tuner.* properties from {@code router.config} that were written there
     * before autotune.config was introduced. Only purges keys we know about
     * ({@code tuner.PARAM.value}/default/min/max/step), leaves user-configured props alone.
     *
     * @param ctx the context whose router.config is scanned and rewritten
     */
    private void purgeOldTunerProps(RouterContext ctx) {
        String markerKey = "tuner._migrated_to_autotune";
        if (ctx.getProperty(markerKey) != null)
            return;
        List<String> toRemove = new ArrayList<String>();
        for (String key : ctx.getPropertyNames()) {
            if (key.startsWith(PROP_PREFIX) && !key.equals(markerKey)) {
                toRemove.add(key);
            }
        }
        if (!toRemove.isEmpty()) {
            ctx.router().saveConfig(null, toRemove);
            if (_log.shouldInfo())
                _log.info("Purged " + toRemove.size() + " stale tuner.* keys from router.config");
        }
        ctx.router().saveConfig(markerKey, "true");
    }

    /** <p>Expire entries and reschedule the next check. */
    public void timeReached() {
        schedule(FAST_CYCLE_MS);
        long now = _context.clock().now();
        // Fast cycle: transport worker thread pools react to CPU saturation
        // and idle-drain quickly. Everything else stays on the slow cycle.
        fastCycle(now);
        slowCycle(now);
    }

    /**
     * <p>Put a parameter on the fast cycle.
     * <p>The set is what the slow pass skips over, and the parameter's own cycle is
     * what its confirmation gates are converted against - see
     * {@link #confirmCycles(long, long)} - so both have to be told at once. Registering
     * in the set alone leaves a fast parameter damped as if it ran on the slow cycle.
     *
     * @param param the parameter to retune every {@link #FAST_CYCLE_MS}
     */
    private void addFastParam(TunableParam param) {
        _fastParams.add(param);
        if (param instanceof BaseParam)
            ((BaseParam) param).setCycleMs(FAST_CYCLE_MS);
    }

    /**
     * <p>Fast cycle: transport worker thread pools react to CPU saturation.
     *
     * @param now current time in ms, compared with the last fast cycle
     */
    private void fastCycle(long now) {
        if (now - _lastFastCycle >= FAST_CYCLE_MS) {
            _lastFastCycle = now;
            sampleStageCpu();
            for (TunableParam param : _fastParams) {
                try {
                    BaseParam bp = (BaseParam) param;
                    bp.refreshRanges(_context);
                    bp.refreshDefault(_context);
                    bp.setHealth(_lastHealth);
                    param.update();
                } catch (Exception e) {
                    if (_log.shouldWarn())
                        _log.warn("Tuner: error updating " + param.getName(), e);
                }
            }
        }
    }

    /**
     * <p>Slow 15s cycle: system health, param updates, crypto pools and derived values.
     *
     * @param now current time in ms, compared with the last slow cycle
     */
    private void slowCycle(long now) {
        if (now - _lastSlowCycle >= SLOW_CYCLE_MS) {
            _lastSlowCycle = now;
            // Compute system health once per cycle, shared by all params
            SystemHealth health = new SystemHealth(_context);
            _lastHealth = health;
            _lastHealthScore = health.getScore();
            _lastSubsystemScores = health.computeSubsystemScores();
            updateSlowParams(health);
            // Say which values the ladder has run out of room to move.
            reportPinnedParams();
            // Say which values never moved because the rule could not read
            // anything - a different finding, with a different fix.
            reportBlindSignals();
            // Heal cross-parameter inversions the independent hill-climbers can
            // each stay inside their own range while creating together
            enforceInvariants();
            refreshCryptoPoolSizes();
            // Compute derived test/build tuning values from subsystem scores
            computeTuningValues();
            // Expunge stale queue weak references (queues from cycled tunnels)
            SyntheticREDQueue.expungeStaleInstances();
            CoDelBlockingQueue.expungeStaleInstances();
            CoDelPriorityBlockingQueue.expungeStaleInstances();
            // Flush dirty state to disk (at most once per 5min, per AutotuneConfig throttle)
            _autotune.save();
        }
    }

    /**
     * <p>Update all non-fast params on the 15s cycle.
     *
     * @param health the system health snapshot computed for this cycle and handed
     *               to each param
     */
    private void updateSlowParams(SystemHealth health) {
        for (TunableParam param : _params) {
            try {
                if (_fastParams.contains(param))
                    continue;
                if (param instanceof BaseParam) {
                    BaseParam bp = (BaseParam) param;
                    bp.refreshRanges(_context);
                    bp.refreshDefault(_context);
                    bp.setHealth(health);
                }
                param.update();
            } catch (Exception e) {
                noteParamUpdateFailure(param, e);
            }
        }
    }

    /**
     * <p>Give every parameter named in {@link #ORDER_INVARIANTS} the paired members
     * it must stay ordered against, so {@code clampTarget()} cannot propose a
     * value that inverts the pair in the first place.
     * <p>Without this the two members are hill-climbed independently and the
     * only thing that notices is {@link #enforceInvariants()} on the next slow
     * cycle, which resets both to their factory defaults and throws away the
     * tuning of the member that was correct. On the live router that cost was
     * paid twice over: the ceiling walked down to its RTT floor while the floor
     * walked up 50 ms a cycle toward its own ceiling, and the ranges allow the
     * crossing because the floor's ceiling (3000) is three times the ceiling's
     * floor (1000).
     *
     * @since 0.9.72+
     */
    private void linkOrderInvariants() {
        for (String[] pair : ORDER_INVARIANTS) {
            BaseParam lower = _paramsByName.get(pair[0]);
            BaseParam upper = _paramsByName.get(pair[1]);
            if (lower == null || upper == null)
                continue;
            lower.addCeiling(upper);
            upper.addFloor(lower);
        }
    }

    /**
     * <p>Reset the members of any ordering invariant the tuning has inverted.
     * <p>Each parameter hill-climbs independently against its own stat, so a
     * pair like {@code minResendDelay} / {@code maxResendDelay} can end up with
     * the floor above the ceiling — both values legal for their own range, the
     * combination fatal for the code that clamps between them. Streaming then
     * clamps every RTO to the inverted pair's lower bound, which sits below the
     * path RTT, so every packet retransmits before its ACK returns and the
     * retransmit pressure the Tuner was reacting to keeps feeding itself.
     * <p>Both members of a violated pair are reset to their factory defaults and
     * persisted, so the healing survives a restart. Members the operator pinned
     * with {@code .autoTuning = false} are left alone — the pin is deliberate,
     * and the streaming setters clamp the pair into order at apply time anyway.
     * <p>Runs on every slow cycle, so a poisoned {@code autotune.config} is
     * healed within 15s of startup, before the first tunnels are built.
     *
     * @since 0.9.72+
     */
    private void enforceInvariants() {
        Map<String, Integer> values = new HashMap<String, Integer>(16);
        for (String[] pair : ORDER_INVARIANTS)
            for (String name : pair)
                if (!values.containsKey(name))
                    readRuntimeValue(name, values);
        List<String[]> violations = findInversions(ORDER_INVARIANTS, values);
        if (violations.isEmpty())
            return;
        Set<BaseParam> reset = new HashSet<BaseParam>(violations.size() * 2);
        for (String[] pair : violations) {
            Integer lower = values.get(pair[0]);
            Integer upper = values.get(pair[1]);
            if (_log.shouldWarn())
                _log.warn("Auto-Tuner inverted " + pair[0] + ' ' + lower + " above " +
                          pairName(pair[1], pair[0]) + ' ' + upper + " -> Reset both to defaults");
            for (String name : pair) {
                BaseParam bp = _paramsByName.get(name);
                if (bp == null || !bp._autoTuning)
                    continue;
                reset.add(bp);
            }
        }
        for (BaseParam bp : reset) {
            try {
                bp.resetToFactoryDefault("Ordering invariant violated");
            } catch (RuntimeException re) {
                if (_log.shouldWarn())
                    _log.warn("Could not reset " + bp.getName() +
                              " to its factory default", re);
            }
        }
    }

    /**
     * <p>Read one parameter's current runtime value into the invariant snapshot.
     * <p>A parameter whose subsystem is still starting up throws out of
     * {@code getRuntimeValue()}; leaving its key absent is what tells
     * {@link #findInversions} to skip the pairs it belongs to, rather than
     * comparing it against a half-initialized default. A name the tuner never
     * registered is a defect in {@link #ORDER_INVARIANTS} itself, so it is
     * reported once — otherwise a mistyped pair would silently never be checked.
     *
     * @param name the parameter's registered name
     * @param values the snapshot being built; nothing is added when unreadable
     */
    private void readRuntimeValue(String name, Map<String, Integer> values) {
        BaseParam bp = _paramsByName.get(name);
        if (bp == null) {
            if (!_invariantGapWarned) {
                _invariantGapWarned = true;
                _log.warn("Auto-Tuner invariant names an unregistered parameter -> " + name);
            }
            return;
        }
        try {
            values.put(name, bp.getRuntimeValue());
        } catch (RuntimeException re) {
            // not readable yet
        }
    }

    /**
     * <p>Record that a param's tuning cycle threw.
     * <p>A throwing param is invisible: the cycle handler swallows it, the
     * param never updates, and nothing anywhere shows it as dead. That is how
     * {@code i2p.tunnel.build.requestTimeout} sat permanently inert — it threw
     * on every cycle for the life of the router and the only evidence was a
     * repeated stack trace in a log file nobody reads.
     * <p>Two things make it visible now: a counter on
     * {@code tuner.paramUpdateFailed} that appears on {@code /stats}, and a
     * per-param rate limit so a permanently broken param logs once with its
     * trace and then stays quiet instead of re-printing every 15 seconds.
     * Both are needed — the counter says a param is dead, the single trace
     * says why.
     *
     * @param param the param that failed
     * @param e     the exception the cycle handler swallowed
     * @since 0.9.71+
     */
    private void noteParamUpdateFailure(TunableParam param, Exception e) {
        try {
            _context.statManager().addRateData(PARAM_UPDATE_FAILED_STAT, 1);
        } catch (RuntimeException ignored) {
            // The counter is best effort; never let it mask the real failure.
        }
        String name = param != null ? param.getName() : "?";
        long now = _context.clock().now();
        if (!_paramFailureLogged.contains(name) || now - _lastParamFailureLog.getOrDefault(name, 0L)
                >= PARAM_FAILURE_LOG_INTERVAL_MS) {
            _paramFailureLogged.add(name);
            _lastParamFailureLog.put(name, now);
            if (_log.shouldWarn()) {
                _log.warn("Tuner: error updating " + name, e);
            }
        }
    }

    /** <p>Params whose update failure has already been logged at least once. */
    private final Set<String> _paramFailureLogged = new HashSet<>();
    /** <p>Last failure-log time per param name, for the rate limit. */
    private final Map<String, Long> _lastParamFailureLog = new HashMap<>();
    /** <p>Minimum gap between repeated failure logs for the same param, ms. */
    private static final long PARAM_FAILURE_LOG_INTERVAL_MS = 5L * 60 * 1000;
    /**
     * <p>Counts params that threw during a tuning cycle.
     *
     * @see #noteParamUpdateFailure
     */
    static final String PARAM_UPDATE_FAILED_STAT = "tuner.paramUpdateFailed";

    /**
     * <p>Counts parameters sitting against one end of their range, per tuning
     * cycle. A hill-climber that has reached a bound has stopped optimizing:
     * the bound, not the measurement, is what holds the value, and nothing else
     * in the Tuner says so.
     *
     * @see #reportPinnedParams()
     */
    static final String PARAM_PINNED_STAT = "tuner.paramPinned";

    /**
     * <p>Cycles at one bound, within the last {@link #PINNED_WINDOW_CYCLES}, before a pin
     * counts as settled rather than as a walk still in progress. Twenty of sixty-four
     * slow cycles is five pinned cycles out of every sixteen minutes - enough that a
     * value crossing its range under real load, which spends its cycles inside the
     * range as it crosses, does not clear it, and enough that a value the range is
     * actually holding does.
     *
     * @see #PINNED_REPORT_INTERVAL_MS
     * @see #PINNED_WINDOW_CYCLES
     */
    static final int PINNED_REPORT_CYCLES = 20;

    /**
     * <p>How many cycles a pin is judged over. A long holds one bit per cycle, so the
     * window is exact and costs two longs per parameter with no allocation, and at the
     * 15s slow cycle it covers sixteen minutes - long enough to outlast a tuning
     * change and short enough to report inside a console session.
     *
     * @since 0.9.72+
     */
    static final int PINNED_WINDOW_CYCLES = Long.SIZE;

    /** <p>Minimum gap between the pinned-parameter tally rows. */
    private static final long PINNED_REPORT_INTERVAL_MS = 30L * 60 * 1000;

    /** <p>When the pinned-parameter tally was last written. */
    private long _lastPinnedReportMs;
    /** <p>The count the last tally row carried, -1 before the first row. */
    private int _lastPinnedCount = -1;

    /**
     * <p>Counts parameters whose signal has never produced a number, per tuning
     * cycle. A parameter tuned on a stat that does not exist, or that exists and
     * records nothing, is not adapting to anything: the cycle reads NaN, returns,
     * and the value stays wherever it started with nothing in the Tuner saying
     * otherwise. This is the counter that separates "the range is too tight" from
     * "the rule cannot see".
     *
     * @see #reportBlindSignals()
     */
    static final String PARAM_BLIND_STAT = "tuner.paramBlind";

    /**
     * <p>Counts steps the Tuner has taken on a stat window it had already acted on.
     * The cycle is 15s and the shortest bucket a rule reads is a minute, so this
     * is the 4x amplification that drives a short range to its bound inside a
     * minute: the count is the measurement a pacing decision needs, and nothing
     * is paced until it is read.
     *
     * @see BaseParam#noteSignalWindowReuse()
     */
    static final String PARAM_WINDOW_REUSE_STAT = "tuner.paramWindowReuse";

    /**
     * <p>How long a parameter runs before a signal that has never fired is reported.
     * Every signal is read through a {@code RateStat} bucket, and the slowest rules
     * read the one-hour bucket, so a bucket that empty is what a freshly started
     * router looks like for the first hour no matter what the network is doing.
     * Judging before the window has filled would report every parameter on the
     * tree, which is how a diagnostic gets turned off.
     *
     * @see #BLIND_REPORT_INTERVAL_MS
     */
    static final long BLIND_GRACE_MS = 60L * 60 * 1000;

    /**
     * <p>Minimum gap between rows about the same set of blind parameters. A signal
     * that does not fire stays that way for the whole session, so the row is worth
     * writing once and then only often enough to confirm it is still true.
     */
    private static final long BLIND_REPORT_INTERVAL_MS = 6L * 60 * 60 * 1000;

    /** <p>How many blind parameters a row names before tallying the rest. */
    private static final int BLIND_LIST_LIMIT = 8;

    /** <p>When the blind-parameter tally was last written. */
    private long _lastBlindReportMs;
    /** <p>The count the last blind tally row carried, -1 before the first row. */
    private int _lastBlindCount = -1;

    /** <p>Window-reuse steps counted up to the previous tuning cycle. */
    private long _lastWindowReuseTotal;
    /** <p>Window-reuse steps counted up to the last pinned row. */
    private long _lastWindowReuseAtRow;

    /**
     * <p>Tally the parameters that have spent {@link #PINNED_REPORT_CYCLES} of the last
     * {@link #PINNED_WINDOW_CYCLES} cycles against one end of their range, and write
     * one row about the set.
     *
     * <p>Each parameter hill-climbs inside its own {@code [min, max]} band, so a
     * value that reaches a bound stays there and reports success: the ladder is
     * still running, the stat it reads is still moving, and only the bound keeps
     * the value from following it. Measured on a live router, 92 of 143
     * parameters were pinned this way - 48 at their minimum and 44 at their
     * maximum - including the two that decide how a tunnel pool recovers, parked
     * at the punishing ends of their bands. The count is a stat every cycle; the
     * row is rate-limited, because a pinned set that has not changed needs
     * saying once.
     *
     * <p>Parameters tuned on the 5s cycle are counted in their own segment. Their
     * window of {@link #PINNED_WINDOW_CYCLES} cycles is five minutes, not
     * sixteen, so a pin there is a much shorter hold than a pin in the headline
     * count, and folding the two together would report one number that means two
     * things.
     */
    private void reportPinnedParams() {
        int atMin = 0;
        int atMax = 0;
        int pinned = 0;
        int total = 0;
        int blind = 0;
        int defaultOutside = 0;
        // The parameters whose stored range excludes the value the code ships.
        StringBuilder outsideBand = new StringBuilder(128);
        int atDefault = 0;
        int deadLever = 0;
        int fastPinned = 0;
        int fastTotal = 0;
        String longestName = null;
        int longestCycles = 0;
        for (TunableParam param : _params) {
            if (!(param instanceof BaseParam))
                continue;
            BaseParam bp = (BaseParam) param;
            // A fast-cycle param's 64-cycle window is five minutes, not sixteen, so
            // its pins are counted beside the slow ones rather than inside the same
            // tally - they are a different measurement of a different hold time.
            if (_fastParams.contains(param)) {
                fastTotal++;
                if (pinnedReportSettled(bp.getPinnedCycles(), bp.getPinnedBound(),
                                        bp._factoryDefault, bp._min, bp._max))
                    fastPinned++;
                continue;
            }
            total++;
            int cycles = bp.getPinnedCycles();
            if (cycles < PINNED_REPORT_CYCLES)
                continue;
            // Sitting on the end the shipped default already sits on is not a
            // tuning result - see pinnedAtDefault().
            if (pinnedAtDefault(bp.getPinnedBound(), bp._factoryDefault, bp._min, bp._max)) {
                atDefault++;
                continue;
            }
            pinned++;
            if (bp.getPinnedBound() < 0) { atMin++; } else { atMax++; }
            if (BaseParam.pinnedWithoutSignal(bp._statName, bp.getEvidenceCycles()))
                blind++;
            if (bp._factoryDefault != BaseParam.revertTarget(bp._factoryDefault, bp._min, bp._max) &&
                !bp.rangeTracksLiveState()) {
                // A band derived from a moving figure is deliberately not the code
                // band - udp.peer.concurrentMaxMessages follows the live peer count and
                // ntcp.sendPool.capacity the active peer count - so the shipped default
                // sitting outside it is what that band means, not a range that needs
                // editing. Only a constant band that has drifted away from its own
                // default is a finding.
                defaultOutside++;
                // Named, not just counted: the fix is one edit of the stored range,
                // and a tally of 2 gives nobody the parameter to edit. The stored band
                // is printed beside the shipped value because the two are what the
                // reader compares.
                if (outsideBand.length() > 0)
                    outsideBand.append(" * ");
                if (defaultOutside <= BLIND_LIST_LIMIT)
                    outsideBand.append(param.getName()).append(" default ").append(bp._factoryDefault)
                                .append(" outside ").append(bp._min).append('-').append(bp._max);
                else if (defaultOutside == BLIND_LIST_LIMIT + 1)
                    outsideBand.append("and more");
            }
            if (bp.getDeadLeverMoves() >= DEAD_LEVER_MOVES)
                deadLever++;
            if (cycles > longestCycles) {
                longestCycles = cycles;
                longestName = param.getName();
            }
        }
        try {
            _context.statManager().addRateData(PARAM_PINNED_STAT, pinned);
        } catch (RuntimeException ignored) {
            // The counter is best effort; never let it mask the tuning cycle.
        }
        // Steps taken on a window already acted on, since startup, summed over
        // every parameter. The stat carries the change since the last cycle and
        // the row the change since the last row: the lifetime total only ever
        // rises and says nothing about the present.
        long reuseTotal = 0;
        for (TunableParam param : _params) {
            if (param instanceof BaseParam)
                reuseTotal += ((BaseParam) param).getSignalWindowReuse();
        }
        long reuseSinceCycle = reuseTotal - _lastWindowReuseTotal;
        long reuseSinceRow = reuseTotal - _lastWindowReuseAtRow;
        _lastWindowReuseTotal = reuseTotal;
        try {
            _context.statManager().addRateData(PARAM_WINDOW_REUSE_STAT, reuseSinceCycle);
        } catch (RuntimeException ignored) {
            // The counter is best effort; never let it mask the tuning cycle.
        }
        long now = _context.clock().now();
        if (!pinnedReportDue(now, _lastPinnedReportMs, pinned, _lastPinnedCount,
                             PINNED_REPORT_INTERVAL_MS))
            return;
        _lastPinnedReportMs = now;
        _lastPinnedCount = pinned;
        _lastWindowReuseAtRow = reuseTotal;
        if (_log.shouldWarn()) {
            _log.warn("Parameters pinned at a range bound -> " + pinned + " of " + total +
                      " (" + PINNED_REPORT_CYCLES + " of " + PINNED_WINDOW_CYCLES + " cycles)" +
                      "\n* At minimum: " + atMin + " params * At maximum: " + atMax + " params" +
                      (blind > 0 ? "\n* No signal read since startup: " + blind + " params" : "") +
                      (defaultOutside > 0 ?
                       "\n* Factory default outside the range: " + defaultOutside +
                       " params\n* " + outsideBand : "") +
                      (deadLever > 0 ?
                       "\n* Signal unmoved by its own moves: " + deadLever + " params" : "") +
                      (atDefault > 0 ?
                       "\n* Held at the default, not counted above: " + atDefault + " params" : "") +
                      (fastPinned > 0 ?
                       "\n* Fast-cycle params at a bound: " + fastPinned + " of " + fastTotal : "") +
                      (reuseSinceRow > 0 ?
                       "\n* Steps on an already-read window: " + reuseSinceRow : "") +
                      "\n* Most pinned: " + longestName +
                      " (" + longestCycles + " of " + PINNED_WINDOW_CYCLES + " cycles)");
        }
        if (_log.shouldDebug())
            _log.debug(listPinnedParams());
    }

    /**
     * <p>Pure decision: is the bound a parameter sits on the bound its untuned value
     * would sit on too?
     * <p>A pinned count is meant to find a ladder the band is stopping. A
     * parameter whose shipped default already lies on that same end of its band
     * is not stopped from anything - it is holding the value it ships with, and
     * the ladder's own rule is what keeps it there. Measured on a live router,
     * the row named {@code MAX_IB_ESTABLISH_TIME} as the most pinned parameter,
     * 64 cycles of 64, for a parameter sitting at 5,000ms with a default of
     * 5,000ms and a band of 4,000-5,000, held by its own "do not shorten a
     * handshake timeout while handshakes are failing" rule. Counting it made the
     * headline number - 91 of 131 - read as far more of the tuning stuck than it
     * was.
     * <p>The untuned value is clamped into the band first, because a default
     * outside the band is a finding of its own, already reported separately.
     *
     * @param pinnedBound the end it has been sitting at, negative for the floor,
     *                    positive for the ceiling
     * @param factoryDefault the shipped default
     * @param min the band floor
     * @param max the band ceiling
     * @return true when sitting at that end is the untuned state
     * @since 0.9.72+
     */
    static boolean pinnedAtDefault(int pinnedBound, int factoryDefault, int min, int max) {
        return BaseParam.revertTarget(factoryDefault, min, max) ==
               (pinnedBound < 0 ? min : max);
    }

    /**
     * <p>Pure decision: does this parameter's pin belong in the tally?
     * <p>Both conditions have to hold: enough of the window spent at one end that
     * the range, not a walk still in progress, is what holds the value, and an end
     * the shipped default would not sit on by itself.
     *
     * @param pinnedCycles cycles at one end within the last
     *                     {@link #PINNED_WINDOW_CYCLES} cycles
     * @param pinnedBound which end, negative for the floor, positive for the ceiling
     * @param factoryDefault the shipped default
     * @param min the band floor
     * @param max the band ceiling
     * @return true when the pin is a settled tuning result
     * @since 0.9.72+
     */
    static boolean pinnedReportSettled(int pinnedCycles, int pinnedBound, int factoryDefault,
                                       int min, int max) {
        return pinnedCycles >= PINNED_REPORT_CYCLES &&
               !pinnedAtDefault(pinnedBound, factoryDefault, min, max);
    }

    /**
     * <p>Relative change a stat reading has to show, between the cycle before a move
     * and the cycle the move landed, to count as a reaction at all.
     */
    static final double STAT_MOVE_DEADBAND = 0.02;

    /**
     * <p>Consecutive moves that left the stat unmoved before the parameter's lever is
     * reported as disconnected from its signal.
     */
    static final int DEAD_LEVER_MOVES = 3;

    /**
     * <p>Pure decision: did a stat reading move between two tuning cycles?
     * <p>The band is relative because the readings span six orders of magnitude -
     * a build rate near 50 and a handshake timeout near 5,000ms - and a fixed
     * epsilon would call one of them frozen. A reading that is missing is counted
     * as moved: absence of data says nothing about whether the lever works.
     *
     * @param before the reading taken before the move
     * @param now the reading taken after it
     * @return true when the two differ by more than {@link #STAT_MOVE_DEADBAND}
     * @since 0.9.72+
     */
    static boolean statMoved(double before, double now) {
        if (Double.isNaN(before) || Double.isNaN(now))
            return true;
        return Math.abs(now - before) > Math.abs(before) * STAT_MOVE_DEADBAND;
    }

    /**
     * <p>Pure decision: how many of a parameter's most recent moves left the stat it
     * reads exactly where it was?
     * <p>A hill-climb inside a band has no way to tell a lever that helps from a
     * lever that does nothing. Both walk to an end of the band and stay there, and
     * the pinned tally cannot separate them: one needs the band widened, the other
     * needs the rule rewritten. This counts the walk that was never answered - the
     * moves whose own cycles produced no reaction - so the second kind can be
     * named. It counts only, and changes no decision: whether a dead lever should
     * stop moving is a policy, and the count is what makes it an informed one.
     * <p>Cycles that did not change the value are skipped rather than counted, so
     * a slow ladder is not judged for the cycles it spent holding still.
     *
     * @param values the values in effect, oldest first, one entry per cycle
     * @param stats the stat readings paired with those values
     * @param count how many leading entries of both arrays hold a reading
     * @return the length of the trailing run of moves that produced no reaction,
     *         0 when the last move was answered
     * @since 0.9.72+
     */
    static int deadLeverMoves(int[] values, double[] stats, int count) {
        if (values == null || stats == null || count < 2)
            return 0;
        int limit = Math.min(count, Math.min(values.length, stats.length));
        int moves = 0;
        for (int i = limit - 1; i > 0; i--) {
            if (values[i] == values[i - 1])
                continue;
            if (statMoved(stats[i - 1], stats[i]))
                break;
            moves++;
        }
        return moves;
    }

    /**
     * <p>Whether a tally row is due: the set has to have changed since the last row,
     * or enough time has passed to say it is still the same set. Shared by the
     * pinned and the blind-signal tallies, whose sets both stay put for a whole
     * session once they form.
     *
     * @param now current time in ms
     * @param lastReport the time of the last row, 0 before the first
     * @param pinned how many params the tally holds now
     * @param lastCount the count the last row carried, -1 before the first
     * @param intervalMs minimum gap between rows
     * @return true if a row should be written
     */
    static boolean pinnedReportDue(long now, long lastReport, int pinned, int lastCount,
                                   long intervalMs) {
        if (pinned == 0)
            return lastCount > 0;
        if (lastCount < 0 || pinned != lastCount)
            return true;
        return now - lastReport >= intervalMs;
    }

    /**
     * <p>The pinned parameters by name, one DEBUG row: a header naming how many are
     * held, then one parameter per continuation line, so a tally of 92 can be read
     * without opening autotune.config and no rendered line runs past the log page.
     * <p>Each name carries why the Tuner thinks it is pinned, because the reasons
     * get opposite fixes: a parameter that never read its signal needs the signal
     * fixed, one whose factory default falls outside its range needs the range
     * widened, one whose moves never moved its signal needs the rule rewritten,
     * and one with none of those markers is a ladder the range really is holding -
     * the only kind a range change answers. A name the 5s cycle tunes is marked as
     * one, because its pin has been held for minutes, not the sixteen the headline
     * count measures.
     *
     * @return the header, then one line per named parameter, capped at a screenful
     */
    private String listPinnedParams() {
        StringBuilder buf = new StringBuilder(512);
        int shown = 0;
        int pinned = 0;
        for (TunableParam param : _params) {
            if (!(param instanceof BaseParam))
                continue;
            BaseParam bp = (BaseParam) param;
            boolean fast = _fastParams.contains(param);
            if (bp.getPinnedCycles() < PINNED_REPORT_CYCLES)
                continue;
            if (pinnedAtDefault(bp.getPinnedBound(), bp._factoryDefault, bp._min, bp._max))
                continue;
            pinned++;
            if (shown >= PINNED_LIST_LIMIT)
                continue;
            shown++;
            buf.append("\n* ").append(pinnedParamEntry(param.getName(), bp.getPinnedBound() < 0, fast,
                                                      BaseParam.pinnedWithoutSignal(bp._statName,
                                                                                    bp.getEvidenceCycles()),
                                                      bp._factoryDefault !=
                                                      BaseParam.revertTarget(bp._factoryDefault, bp._min, bp._max),
                                                      bp.getDeadLeverMoves() >= DEAD_LEVER_MOVES));
        }
        return pinnedParamsHeader(shown, pinned) + buf;
    }

    /**
     * <p>Header of the pinned-parameter DEBUG row: what the row is and how many of
     * the pinned set it goes on to name.
     *
     * @param shown how many parameters the row names
     * @param pinned how many are pinned
     * @return the header line, ending in an arrow pointing at the count
     * @since 0.9.72+
     */
    static String pinnedParamsHeader(int shown, int pinned) {
        if (pinned == 0)
            return "Pinned parameters by name -> none";
        if (pinned == shown)
            return "Pinned parameters by name -> " + shown;
        return "Pinned parameters by name -> " + shown + " of " + pinned;
    }

    /**
     * <p>One pinned parameter's entry in the DEBUG row: the name, the bound it sits
     * on, then every reason the Tuner has for thinking the range is holding it. The
     * reasons are joined with commas so one parameter is one rendered line.
     *
     * @param name the parameter's config name
     * @param atMinimum true at the low bound, false at the high one
     * @param fastCycle true when the 5s cycle tunes it, so its pin is minutes old
     * @param noSignal true when the parameter's stat has never produced a number
     * @param defaultOutsideRange true when the factory default falls outside the band
     * @param signalUnmoved true when its own moves never moved the signal it reads
     * @return the entry, with no line break in it
     * @since 0.9.72+
     */
    static String pinnedParamEntry(String name, boolean atMinimum, boolean fastCycle, boolean noSignal,
                                   boolean defaultOutsideRange, boolean signalUnmoved) {
        StringBuilder buf = new StringBuilder(96);
        buf.append(name).append(atMinimum ? " at minimum" : " at maximum");
        if (fastCycle)
            buf.append(", fast cycle");
        if (noSignal)
            buf.append(", no signal");
        else if (defaultOutsideRange)
            buf.append(", default out of range");
        if (signalUnmoved)
            buf.append(", signal unmoved");
        return buf.toString();
    }

    /** <p>How many pinned parameters the DEBUG row names before tallying the rest. */
    private static final int PINNED_LIST_LIMIT = 12;

    /**
     * <p>Pure decision: is the router up long enough for a signal that has never
     * fired to count as dead rather than as a stat window still filling?
     *
     * @param uptimeMs how long this router has been running
     * @param graceMs how long to wait before judging, {@link #BLIND_GRACE_MS}
     * @return true when the grace window has passed
     * @since 0.9.72+
     */
    static boolean blindScanDue(long uptimeMs, long graceMs) {
        return uptimeMs >= graceMs;
    }

    /**
     * <p>Report the parameters whose signal has never produced a number, so a value
     * that has not moved for an hour can be read as "the rule cannot see" instead
     * of "the network is calm".
     * <p>Two findings, kept apart because they get different fixes: a signal name
     * StatManager has never heard of is a defect in the Tuner itself, while a
     * registered signal that recorded nothing may simply be an event this router
     * has not had yet - a stall counter on a router that has not stalled. The
     * first is written as part of the same row and is the one to chase.
     * <p>A blind parameter keeps the value it started with, held there by the
     * NaN check in {@link BaseParam#update()} - moving it to something arbitrary
     * because a stat is missing would be a change made on no evidence at all.
     * A value parked against an end of its range is the exception: that bound is
     * a measurement this session cannot see, so the parameter goes back to its
     * code default, while a value inside the band is left alone.
     *
     * @see #BLIND_GRACE_MS
     * @see BaseParam#hasRegisteredSignal()
     */
    private void reportBlindSignals() {
        long uptime = _context.router().getUptime();
        if (!blindScanDue(uptime, BLIND_GRACE_MS))
            return;
        long now = _context.clock().now();
        int blind = 0;
        int total = 0;
        StringBuilder unregistered = new StringBuilder(128);
        StringBuilder silent = new StringBuilder(128);
        for (TunableParam param : _params) {
            if (!(param instanceof BaseParam))
                continue;
            BaseParam bp = (BaseParam) param;
            // A parameter with no signal of its own, one the operator pinned, and
            // one whose auto-tuning is off are not blind: they are not trying to
            // read anything, and reporting them hides the ones that are.
            if (bp._statName == null || bp._statName.isEmpty() ||
                bp._override >= 0 || !bp._autoTuning)
                continue;
            total++;
            if (bp.getEvidenceCycles() > 0)
                continue;
            blind++;
            if (blind > BLIND_LIST_LIMIT)
                continue;
            StringBuilder into = bp.hasRegisteredSignal() ? silent : unregistered;
            if (into.length() > 0)
                into.append(" * ");
            into.append(param.getName()).append(" on ").append(bp._statName);
        }
        try {
            _context.statManager().addRateData(PARAM_BLIND_STAT, blind);
        } catch (RuntimeException ignored) {
            // The counter is best effort; never let it mask the tuning cycle.
        }
        if (!pinnedReportDue(now, _lastBlindReportMs, blind, _lastBlindCount,
                             BLIND_REPORT_INTERVAL_MS))
            return;
        _lastBlindReportMs = now;
        _lastBlindCount = blind;
        if (blind == 0) {
            if (_log.shouldDebug())
                _log.debug("Every auto-tuned parameter read its signal since startup");
            return;
        }
        if (_log.shouldWarn()) {
            _log.warn("Tuner signal never produced a number -> " + blind + " of " + total +
                      " parameters cannot adapt" +
                      (unregistered.length() > 0 ? "\n* Stat never registered: " + unregistered : "") +
                      (silent.length() > 0 ? "\n* No events since startup: " + silent : "") +
                      (blind > BLIND_LIST_LIMIT ? "\n* Remaining parameters: " + (blind - BLIND_LIST_LIMIT) : ""));
        }
    }


    /** <p>Refresh XDH, EDH and MLKEM precomputation pool sizes. */
    private void refreshCryptoPoolSizes() {
        // Refresh XDH pool sizes based on current system conditions
        X25519KeyFactory xdh = X25519KeyFactory.getInstance();
        if (xdh != null) {
            try { xdh.refreshPoolSize(); }
            catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Tuner: error refreshing XDH pool", e);
            }
        }
        // Refresh EDH pool sizes based on current system conditions
        net.i2p.router.crypto.ratchet.Elg2KeyFactory edh =
            net.i2p.router.crypto.ratchet.Elg2KeyFactory.getInstance();
        if (edh != null) {
            try { edh.refreshPoolSize(); }
            catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Tuner: error refreshing EDH pool", e);
            }
        }
        // Refresh MLKEM pool sizes based on current system conditions
        net.i2p.router.crypto.pqc.MLKEMKeyFactory mlkem =
            net.i2p.router.crypto.pqc.MLKEMKeyFactory.getInstance();
        if (mlkem != null) {
            try { mlkem.refreshPoolSize(); }
            catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Tuner: error refreshing MLKEM pool", e);
            }
        }
    }

    /**
     * <p>Compute derived tuning values from subsystem scores and job queue stats.
     * Updates static volatile fields read by {@link TestJob} and TunnelPool.
     * Called once per tune cycle from {@link #timeReached}.
     */
    private void computeTuningValues() {
        // Build failure buffer: how many extra tunnels to build per pool
        // when failure rate is high (maintain effective coverage despite losses).
        // Uses hourly build success rate to avoid over-reacting to transient dips.
        double successRate = getBuildSuccessRate();
        if (Double.isNaN(successRate) || successRate >= 0.80) {
            buildFailureBuffer = 0;
        } else if (successRate >= 0.60) {
            buildFailureBuffer = 1;
        } else if (successRate >= 0.40) {
            buildFailureBuffer = 2;
        } else {
            buildFailureBuffer = 3;
        }

        // Test retest backoff: multiplier (percent) on retest delay for reliable
        // tunnels when the job queue is under pressure.  This slows retesting of
        // GOOD tunnels to free test capacity for UNTESTED ones — no per-pool
        // budgets ever deny a test outright.
        double pressure = getJobQueuePressure();
        testRetestBackoff = 100 + (int)(pressure * 700); // 0.0→100(1x), 1.0→800(8x)

        // testClientBudget stays at 256 — we never throttle testing at the pool level.
        // Global caps (maxQueuedTests, hardLimit) protect the job queue instead.
    }

    /**
     * <p>Build success rate from hourly stats, as a fraction 0.0-1.0.
     * <p>{@code tunnel.buildSuccessRate} is emitted as a percentage -
     * {@code BuildExecutor} records {@code (successes * 100) / count} - and this
     * averages the success, failure and timeout markers and divides out the
     * percentage through {@link #buildSuccessFraction}. Every threshold in this
     * file is a fraction, so a param that reads the stat through
     * {@code getObservedStat()} converts it there too; reading one scale with the
     * other's thresholds pins a param on a single branch forever.
     *
     * @return success rate or NaN if insufficient data
     */
    private double getBuildSuccessRate() {
        double success = getHourlyAvgStat("tunnel.buildSuccessRate");
        double failure = getHourlyAvgStat("tunnel.buildFailureRate");
        double timeout = getHourlyAvgStat("tunnel.buildTimeoutRate");
        double total = success + failure + timeout;
        if (Double.isNaN(total) || total <= 0) return Double.NaN;
        return buildSuccessFraction(success);
    }

    /**
     * <p>Build success, as a fraction 0.0-1.0, below which builds are failing badly
     * enough to shrink a peer tier or a pool.
     *
     * @since 0.9.72+
     */
    static final double BUILD_SUCCESS_POOR = 0.4d;

    /**
     * <p>Build success at which enough tunnels still get built for a param to leave
     * its build-path timings alone. Deliberately below
     * {@link #BUILD_SUCCESS_HEALTHY}: this is the bar for "not broken", the one a
     * first-hop cooldown or a stale-build threshold asks, not the one that
     * justifies growing anything.
     * <p>Those four params gated their walk on 80 % until 0.9.71, and a router
     * running 70-77 % success saw "not healthy" permanently - each walked to one
     * of its bounds and stayed there, the first-hop cooldown pinned at its 600 s
     * ceiling while the concurrency throttle sat at its maximum. 80 % is a
     * healthy-I2P target, not this network's operating point; 50 % still
     * separates the broken case (single digits) from the working one without
     * demanding a target the network cannot reach.
     *
     * @since 0.9.72+
     */
    static final double BUILD_SUCCESS_USABLE = 0.5d;

    /**
     * <p>Build success above which the network is healthy enough for a param to
     * grow a pool, a peer tier or a concurrency limit.
     *
     * @since 0.9.72+
     */
    static final double BUILD_SUCCESS_HEALTHY = 0.7d;

    /**
     * <p>Build success above which builds are going cleanly, the bar for shortening
     * a cooldown, a rebuild backoff or a pool spare buffer.
     *
     * @since 0.9.72+
     */
    static final double BUILD_SUCCESS_STRONG = 0.9d;

    /**
     * <p>Puts {@code tunnel.buildSuccessRate} on the fraction scale every threshold
     * in this file uses.
     * <p>The stat is emitted as a percentage - {@code BuildExecutor} records
     * {@code (successes * 100) / count} - and a param that reads it through
     * {@code getObservedStat()} used to get it raw, so eight params compared
     * against 50, 60, 70, 80, 85 and 90 while the rest of the file compared
     * against 0.4 to 0.95. Reading one scale with the other's thresholds pins a
     * param on a single branch forever, so every param that observes this stat
     * converts here and every threshold is a fraction.
     *
     * @param percent the stat's average value on the 0-100 scale, NaN for no data
     * @return the same rate as a fraction 0.0-1.0, NaN for no data
     * @since 0.9.72+
     */
    static double buildSuccessFraction(double percent) {
        return Double.isNaN(percent) ? Double.NaN : percent / 100.0;
    }

    /**
     * <p>Are builds failing badly enough to shrink a peer tier or a pool?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true below {@link #BUILD_SUCCESS_POOR}; false when there is no data
     * @since 0.9.72+
     */
    static boolean buildsPoor(double buildSuccess) {
        return buildSuccess < BUILD_SUCCESS_POOR;
    }

    /**
     * <p>Are enough tunnels getting built for the build-path timings to be left
     * alone?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true at or above {@link #BUILD_SUCCESS_USABLE}; false when there is
     *         no data
     * @since 0.9.72+
     */
    static boolean buildsUsable(double buildSuccess) {
        return buildSuccess >= BUILD_SUCCESS_USABLE;
    }

    /**
     * <p>Pure decision: where to move the concurrency restore threshold, the timeout
     * rate below which the build ceiling climbs back and a dispatch pass drains its
     * queued builds instead of rationing them.
     * <p>Three rules, in order:
     * <ul>
     * <li>no data holds the value. A param that acted on a NaN would move on the
     * strength of nothing.</li>
     * <li>timeouts above the <i>throttle</i> threshold lower it. That is the band
     * doing its job - the ceiling is being cut and it should not be climbing back
     * until the rate falls further.</li>
     * <li>timeouts below the current threshold while pools still want builds raises
     * it. The rationing is then costing pools builds and relieving nothing, which is
     * the state measured over 8h45m: a 31-41% timeout rate held the pass cap at 8
     * against 248.7 starved builds, with those timeouts spread over 118-180 peers.</li>
     * </ul>
     * <p>The raise is bounded below the throttle threshold by one step, so the
     * hysteresis band cannot close; and a value already above that ceiling is pulled
     * back to it, which is what happens when the throttle threshold itself is lowered
     * underneath this one.
     *
     * @param current the threshold in effect, as a percentage
     * @param throttlePct the throttle threshold in effect, as a percentage
     * @param timeoutRate unanswered builds over the tuning window, NaN for no data
     * @param starved true when pools queued build requests that got no slot
     * @param min the lowest the parameter may hold
     * @param max the highest the parameter may hold
     * @return the target threshold, inside {@code min} and {@code max}
     * @since 0.9.72+
     */
    static int restoreThresholdTarget(int current, int throttlePct, double timeoutRate,
                                      boolean starved, int min, int max) {
        if (Double.isNaN(timeoutRate)) {
            return current;
        }
        int band = 5;
        int ceiling = Math.min(max, throttlePct - band);
        if (timeoutRate > throttlePct) {
            return Math.max(min, current - band);
        }
        if (timeoutRate < current && starved) {
            return Math.min(ceiling, current + band);
        }
        return Math.min(Math.max(current, min), ceiling);
    }

    /**
     * <p>Are builds failing badly enough that a build-path timing should move? The
     * opposite of {@link #buildsUsable}, named so a caller does not have to
     * negate it and read no data as a finding.
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true below {@link #BUILD_SUCCESS_USABLE}; false when there is no
     *         data
     * @since 0.9.72+
     */
    static boolean buildsUnusable(double buildSuccess) {
        return buildSuccess < BUILD_SUCCESS_USABLE;
    }

    /**
     * <p>Is build success below the bar for growing anything?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true below {@link #BUILD_SUCCESS_HEALTHY}; false when there is no
     *         data
     * @since 0.9.72+
     */
    static boolean buildsWeak(double buildSuccess) {
        return buildSuccess < BUILD_SUCCESS_HEALTHY;
    }

    /**
     * <p>Is build success above the bar for growing a pool, a peer tier or a
     * concurrency limit?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true above {@link #BUILD_SUCCESS_HEALTHY}; false when there is no
     *         data
     * @since 0.9.72+
     */
    static boolean buildsHealthy(double buildSuccess) {
        return buildSuccess > BUILD_SUCCESS_HEALTHY;
    }

    /**
     * <p>Is build success below the bar for shortening a cooldown or a backoff?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true below {@link #BUILD_SUCCESS_STRONG}; false when there is no
     *         data
     * @since 0.9.72+
     */
    static boolean buildsBelowStrong(double buildSuccess) {
        return buildSuccess < BUILD_SUCCESS_STRONG;
    }

    /**
     * <p>Are builds going cleanly enough to shorten a cooldown, a rebuild backoff or
     * a pool spare buffer?
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, NaN for no data
     * @return true above {@link #BUILD_SUCCESS_STRONG}; false when there is no
     *         data
     * @since 0.9.72+
     */
    static boolean buildsStrong(double buildSuccess) {
        return buildSuccess > BUILD_SUCCESS_STRONG;
    }

    /**
     * <p>May the build reply budget step down without dropping below the time a
     * build that did succeed demonstrably took?
     * <p>The budget is not only a deadline: {@code BuildExecutor} caps its
     * latency-derived adaptive deadline at this value plus
     * {@code BuildExecutor.LATENCY_HEADROOM_MS}, so a budget walked below the
     * measured duration of a successful build lowers the ceiling for every build
     * that follows. Measured here over 98 minutes: the budget sat at its 5000 ms
     * floor while successful client builds averaged 5571 ms and the slow ones
     * that still succeeded averaged 15442 ms.
     * <p>No data allows the step: an idle router has nothing to be conservative
     * about, and a param that refused to move on empty stats would sit wherever
     * startup left it.
     *
     * @param currentMs the budget as it stands
     * @param stepMs the amount the param wants to take off it
     * @param measuredMs the average duration of builds that did succeed, NaN for
     *                   no data
     * @return true if the step keeps the budget at or above the measured time
     * @since 0.9.72+
     */
    static boolean mayLowerBuildBudget(int currentMs, int stepMs, double measuredMs) {
        return Double.isNaN(measuredMs) || measuredMs <= 0 || currentMs - stepMs >= measuredMs;
    }

    /**
     * <p>How many times the average successful build the budget floor sits above it.
     * <p>An average leaves half of the builds it describes on the wrong side of it,
     * and a build answered after the deadline is a tunnel thrown away: measured
     * here, {@code Handled reply in 11804ms} on an inbound client tunnel whose build
     * had already been written off at 5s. Twice the average covers the ordinary
     * spread of a build that does get answered without holding a slot for as long
     * as the slowest ones.
     *
     * @since 0.9.72+
     */
    static final double BUILD_BUDGET_FLOOR_MULTIPLIER = 2.0;

    /**
     * <p>The lowest build reply budget the current measurements support.
     * <p>{@link #mayLowerBuildBudget(int, int, double)} only stops the walk from
     * going under the <em>average</em> successful build, and an average is not a
     * bound: measured over 30 minutes the budget sat at its 5000 ms floor while
     * successful client builds averaged 4560 ms - so the floor was the p50 of the
     * thing it was meant to cover, and 187 outbound and 105 inbound builds expired
     * at it in that window while replies were still arriving at 10-12s.
     * <p>A RateStat carries no percentile, so the floor is built from the averages
     * that do exist: twice the successful-build duration, never more than the
     * duration of the builds that were slow and still succeeded, because that
     * second number is the network's own answer to "how long is too long to wait".
     * <p>Neither average can see the builds the budget lost. A build answered after
     * its own deadline is the network replying "I did have an answer, it was just
     * later than you allowed", and it is the only measurement of the tail the
     * deadline cut off: measured over 2h on a live router, {@code
     * tunnel.buildClientLate} held 19 samples averaging 30,346 ms while the inbound
     * deadline sat at 21-26s - pinned there because {@code BuildExecutor} caps its
     * latency-derived deadline at this parameter plus {@link
     * BuildExecutor#LATENCY_HEADROOM_MS}. A floor that ignored those samples kept
     * the cap under the answers that arrived.
     * <p>The late-answer term is a floor in its own right and the slow-build cap
     * does not apply to it: a 15s slow-success average must not pull a 30s
     * late-answer floor down to 15s, because the two measure different builds.
     * <p>It is gated on how many builds that tail accounts for, because holding slots
     * is not free. Over 8h45m on a live router, 15,818 client builds expired and 117
     * of them (0.74%) were answered afterwards - the tail was real and it was almost
     * the whole population of nothing. Its average of 23-29s sat above the
     * successful-build term and was the binding half of this floor, so the budget was
     * being held 2-6s above twice the successful-build average to catch 1 build in
     * 135, while every expired build held its slot for the whole budget and the pass
     * cap rationed 248.7 queued builds down to 8.
     * <p>The gate is a feedback loop, not a switch: a shorter budget pushes more
     * answers past their deadline, the share rises, and the term comes back on its
     * own.
     *
     * @param successMs the average duration of builds that succeeded, NaN for none
     * @param slowSuccessMs the average duration of builds that were slow and still
     *                      succeeded, NaN for none
     * @param lateAnswerMs the average duration of builds answered after their own
     *                     deadline, NaN for none
     * @param lateAnswerShare the share of expired builds that were answered
     *                        afterwards, from {@link #lateAnswerShare(long, long)},
     *                        NaN for no data, which keeps the term
     * @param hardFloorMs the smallest budget the parameter may hold at all
     * @param ceilingMs the largest budget the parameter may hold at all
     * @return the floor, inside {@code hardFloorMs} and {@code ceilingMs}
     * @since 0.9.72+
     */
    static int buildBudgetFloorMs(double successMs, double slowSuccessMs, double lateAnswerMs,
                                  double lateAnswerShare, int hardFloorMs, int ceilingMs) {
        double floor = hardFloorMs;
        if (!Double.isNaN(successMs) && successMs > 0) {
            floor = successMs * BUILD_BUDGET_FLOOR_MULTIPLIER;
            if (!Double.isNaN(slowSuccessMs) && slowSuccessMs > 0) {
                floor = Math.min(floor, slowSuccessMs);
            }
        }
        // The deadline the base produces is the base plus the headroom, so a late
        // answer of N ms asks for a base of at least N - headroom. Below the
        // headroom the term asks for nothing: the headroom alone already covers it.
        // And below the share it asks for nothing either: a tail of 1 build in 135
        // does not pay for holding every expired build's slot longer. No share data
        // keeps the term - a bucket with no expirations recorded in it is not evidence
        // the tail is worthless, and a late answer's own expiry may sit in the bucket
        // before it.
        if (!Double.isNaN(lateAnswerMs) && lateAnswerMs > BuildExecutor.LATENCY_HEADROOM_MS &&
            (Double.isNaN(lateAnswerShare) || lateAnswerShare >= LATE_ANSWER_SHARE_MIN)) {
            floor = Math.max(floor, lateAnswerMs - BuildExecutor.LATENCY_HEADROOM_MS);
        }
        return (int) Math.max(hardFloorMs, Math.min(ceilingMs, floor));
    }

    /**
     * <p>The measured floor moved down onto the grid the parameter walks on.
     * <p>{@code BuildRequestTimeoutParam} moves in steps of 1,000ms and every
     * decrease path floors the value with {@code Math.max(floor, current - step)},
     * so a floor of 6,454ms writes a value the parameter could never have stepped
     * to itself, and the next pass's ramp lifts it a step off a floor that has
     * already moved again. Measured live over 40 minutes that pair rewrote the
     * parameter 125 times, 5,323ms to 8,323ms and back, while the timeout-rate
     * signal driving both branches never changed state. On the grid, the floor only
     * moves when the measurements behind it move by a whole step.
     * <p>Rounded down, because this is a bound the budget must not go under and
     * rounding up would turn a floor of 5,001ms into a demand for 6,000ms - the
     * jitter, amplified. The hard floor is honoured either way, so a parameter
     * whose minimum is not a multiple of its step keeps its minimum exactly.
     *
     * @param floorMs the floor the measurements support, from {@link
     *                #buildBudgetFloorMs(double, double, double, double, int, int)}
     * @param stepMs the parameter's step, the most it may move in one pass
     * @param hardFloorMs the smallest value the parameter may hold at all
     * @return the floor, at or below {@code floorMs} and on a multiple of
     *         {@code stepMs} unless that would fall under {@code hardFloorMs}
     * @since 0.9.72+
     */
    static int budgetFloorOnStepGrid(int floorMs, int stepMs, int hardFloorMs) {
        if (stepMs <= 0) {
            return Math.max(hardFloorMs, floorMs);
        }
        return Math.max(hardFloorMs, floorMs / stepMs * stepMs);
    }

    /**
     * <p>Would a timeout-rate ramp take the budget off the floor its own
     * measurements support?
     * <p>True while the budget sits within one step of that floor. The decrease
     * branch of {@code BuildRequestTimeoutParam.computeTarget} floors itself at the
     * measured floor, and the timeout-rate ramps raise by one step, so a budget
     * resting at the floor is walked one step up by a ramp and pulled straight back
     * down by the decrease on the next pass. Measured live over 2h08m: the budget
     * moved 343 times with 178 direction reversals, a change every 22 seconds,
     * bouncing between the floor and one step above it while the timeout-rate
     * signal driving both branches never changed state.
     * <p>A ramp is not evidence about the tail the floor is built from - the floor
     * already counts the replies that arrived after their deadline - so raising
     * from it on the timeout rate alone undoes itself. The aggressive ramp at a
     * timeout rate above 30% is not gated: that is the state where the budget may
     * genuinely have to climb out.
     *
     * @param currentMs the budget the parameter holds now
     * @param floorMs the floor the current measurements support, as returned by
     *                {@link #buildBudgetFloorMs(double, double, double, double, int, int)}
     * @param stepMs the parameter's step, the most a ramp may move it in a cycle
     * @return true while the budget sits within one step of the measured floor, so
     *         a ramp raise would lift it off the band the measurements support
     * @since 0.9.72+
     */
    static boolean rampLeavesMeasuredFloor(int currentMs, int floorMs, int stepMs) {
        return currentMs <= floorMs + stepMs;
    }

    /**
     * <p>Share of the builds this router gave up on that the network answered anyway.
     * <p>A late answer is also an expired build - {@code tunnel.buildClientLate} is
     * written when a reply arrives after the build it belongs to has already expired -
     * so the denominator is the expired count, not the two added together.
     *
     * @param lateAnswers late answers in the window, 0 or more
     * @param expiredBuilds builds that expired in the window, 0 or more
     * @return the share 0.0-1.0, NaN when nothing expired
     * @since 0.9.72+
     */
    static double lateAnswerShare(long lateAnswers, long expiredBuilds) {
        return expiredBuilds <= 0 ? Double.NaN : (double) lateAnswers / expiredBuilds;
    }

    /**
     * <p>Share of expired builds that came back answered, at which the late-answer term
     * of {@link #buildBudgetFloorMs} starts being worth holding slots for.
     * <p>An order of magnitude above the 0.74% measured over 8h45m. At 5% one expired
     * build in twenty is answered, which is a deadline cutting answers off; at
     * 0.74% the builds are not being answered at all and a longer deadline only holds
     * the slot. The gate is a feedback loop either way - a shorter budget moves more
     * answers past their deadline and raises the share back over the threshold.
     *
     * @since 0.9.72+
     */
    static final double LATE_ANSWER_SHARE_MIN = 0.05d;

    /**
     * <p>May the timeout-rate ramps raise the build reply budget at all?
     * <p>A timeout rate on its own is not evidence that a longer deadline would have
     * produced a tunnel. It says builds are being given up on; only
     * {@code tunnel.buildClientLate} says any of them were answered afterwards, which
     * is the one thing a longer deadline buys. Where that tail is measured and thin,
     * the ramp is spending slot-time on builds the fabric was never going to answer.
     * <p>Measured live on 2026-12-15: the timeout rate sat at 33% for a whole window,
     * and the budget walked 5,000 -&gt; 7,000 -&gt; 6,000 -&gt; 5,000 ms inside fifteen
     * minutes while {@code tunnel.buildClientLate} recorded no events at all and the
     * "open session, no answer" tally spread 200 credits across 195 peers - the fabric
     * not answering, not a deadline cutting answers off. The ramp raised the budget on
     * the timeout rate, the measured-floor decrease pulled it back, and the pair
     * rewrote the parameter every cycle without ever changing the outcome.
     * <p>No share data allows the ramp: a window with no expirations recorded in it has
     * measured nothing, and a param that froze on an empty stat could never be raised
     * by the timeout-rate signal at all. The gate is a feedback loop, like the floor
     * term it shares its threshold with - a deadline that really is too short starts
     * answering late, the share rises over the threshold, and the ramp returns on its
     * own.
     *
     * @param lateAnswerShare the share of expired builds answered afterwards, from
     *                        {@link #lateAnswerShare(long, long)}, NaN for no data
     * @return true when the timeout-rate ramps are allowed to raise the budget
     * @since 0.9.72+
     */
    static boolean timeoutRateRampJustified(double lateAnswerShare) {
        return Double.isNaN(lateAnswerShare) || lateAnswerShare >= LATE_ANSWER_SHARE_MIN;
    }

    /**
     * <p>Is the tunnel build success rate good enough for a param to act on it?
     * <p>No data counts as healthy rather than failing: a param that stopped
     * growing whenever the stats were empty would sit wherever startup left it,
     * and empty stats are the ordinary state of a router that has not built
     * tunnels in the window. Every other predicate in this block is false for no
     * data, because there a false answer leaves the value alone.
     *
     * @param buildSuccess build success as a fraction 0.0-1.0, or NaN for no
     *                     data in the window
     * @return true when builds are succeeding well enough to raise a value
     * @since 0.9.72+
     */
    static boolean networkHealthy(double buildSuccess) {
        return Double.isNaN(buildSuccess) || buildsHealthy(buildSuccess);
    }

    /**
     * <p>How long a move opposite to the last one has to be asked for, in a row,
     * before it is applied.
     *
     * <p>Two slow cycles, because one cycle of a stat is noise: the Tuner runs every
     * {@link #SLOW_CYCLE_MS}, and a param sitting on a branch boundary of its own
     * {@code computeTarget()} alternates direction on consecutive passes. Live
     * over one log rotation, {@code netdb.maxSearchTime} moved 44 times, 10 of
     * them straight back to where the previous pass had just put it, and
     * {@code i2p.streaming.minPacingRate} 50 times with 4 such reversals - 374
     * param writes and 374 INFO lines in 17 minutes, each reversal also
     * rewriting autotune.config.
     * <p>Held in time rather than passes, because the Tuner does not have one cycle:
     * the params in {@link #_fastParams} run every {@link #FAST_CYCLE_MS}, so a gate
     * counted in passes gave them a third of the damping these counts were calibrated
     * on. {@code udp.peer.maxRTO} reversed direction 132 times in 5h20m on that
     * cycle.
     */
    static final int REVERSAL_CONFIRM_MS = 2 * SLOW_CYCLE_MS;

    /**
     * <p>How long a move that walks the param back over ground its last move just
     * covered has to be asked for, in a row, before it is applied.
     * <p>One full stat window, because that is the shortest interval in which the
     * signal can be re-measured: the slow cycle runs every {@link #SLOW_CYCLE_MS}
     * while the fastest bucket a rule reads is {@link #STAT_PERIOD}, so four passes
     * are the same closed window read four times. An undo asked for twice is still
     * the window that produced the move being undone; an undo asked for across a
     * whole window is a signal that has genuinely turned around.
     * <p>Measured live over 2h08m: {@code i2p.tunnel.build.requestTimeout} moved
     * 343 times with 178 reversals, a direction change every 43 seconds, and the
     * ask alternated on a period of three passes - long enough to clear two
     * confirmation cycles every time, so the gate delayed the churn without
     * damping it. 88% of all 1,989 param writes in that window moved by no more
     * than one step, and 30% of consecutive writes went back the way the previous
     * one came.
     */
    static final int UNDO_CONFIRM_MS = (int) STAT_PERIOD;

    /**
     * <p>Sentinel for a parameter that has not applied a move yet, so there is no
     * earlier value to walk back to. It is deliberately a value no parameter
     * holds: every range the Tuner applies is a timeout, a count, a size or a
     * small factor, and none of them reaches this low.
     */
    static final int NO_PREVIOUS_MOVE = Integer.MIN_VALUE;

    /**
     * <p>Pure decision: how many passes of one parameter's tuning cycle a
     * confirmation window spans.
     * <p>The confirmation windows are held in time and the Tuner runs on two cycles,
     * so each parameter's gate has to be counted in its own passes: two slow cycles
     * is two passes for a param on {@link #SLOW_CYCLE_MS} and six for one on
     * {@link #FAST_CYCLE_MS}. Rounded up, so a window shorter than one pass still
     * costs a pass, and a window that is not a whole multiple of the cycle is never
     * under-counted.
     *
     * @param confirmMs the confirmation window in ms, 0 or more
     * @param cycleMs the parameter's tuning cycle in ms, 0 or less answers one pass
     * @return the passes in a row the parameter must be held for, at least one
     * @since 0.9.72+
     */
    static int confirmCycles(long confirmMs, long cycleMs) {
        if (cycleMs <= 0) {return 1;}
        return (int) Math.max(1L, (confirmMs + cycleMs - 1) / cycleMs);
    }

    /**
     * <p>Decide whether this cycle's target may be applied, or whether the param
     * is held where it is because the move reverses the last one and has not
     * been asked for long enough to be believed.
     * <p>A move in the direction the param already moved, and a rollback toward
     * the factory default while the stat has turned against that divergence,
     * are never held: a trend still moves every cycle and the recovery path
     * stays as fast as it was. Only a fresh reversal is made to wait for
     * confirmation, and a reversal that only walks the param back over the ground
     * its last move covered - {@link #undoesMove(int, int, int)} - has to wait a
     * full stat window, because that is the shortest interval in which the signal
     * can have changed its mind.
     *
     * @param current the value the param holds now
     * @param target the value this cycle's {@code computeTarget()} asked for,
     *               already clamped to the param's range
     * @param lastDir direction of the last applied move: 1 up, -1 down, 0 when
     *                the param has not moved
     * @param heldCycles cycles in a row this param has already been held
     *                   instead of making this opposite move, 0 or more
     * @param recovery true when the move rolls back a divergence the stat has
     *                 turned against, which is never held
     * @param undoesLastMove true when the target falls inside the span the last
     *                       applied move covered, which needs the longer
     *                       confirmation, see {@link #UNDO_CONFIRM_MS}
     * @param cycleMs the param's own tuning cycle, converted to passes by
     *                {@link #confirmCycles(long, long)}
     * @return the value to apply, or {@code current} to leave the param where
     *         it is
     * @since 0.9.72+
     */
    static int confirmReversal(int current, int target, int lastDir, int heldCycles,
                               boolean recovery, boolean undoesLastMove, long cycleMs) {
        if (target == current) {return current;}
        if (recovery || lastDir == 0) {return target;}
        int dir = target > current ? 1 : -1;
        if (dir == lastDir) {return target;}
        int needed = confirmCycles(undoesLastMove ? UNDO_CONFIRM_MS : REVERSAL_CONFIRM_MS,
                                   cycleMs);
        return heldCycles + 1 >= needed ? target : current;
    }

    /**
     * <p>Does this move walk the param back over ground its last move just
     * covered?
     * <p>True when the target falls between the value the param held before its
     * last applied move and the value it holds now, inclusive: the move undoes
     * part or all of that move rather than continuing past it. A target beyond
     * the pre-move value is a signal that has moved somewhere the param has not
     * been since, which is evidence of a real turnaround and is not treated as
     * an undo.
     * <p>This is what separates the two cases the reversal gate used to treat
     * alike: a param whose signal straddles one threshold, which asks for the
     * undo on every other pass forever, and a param whose signal has genuinely
     * turned around, which asks for a value clear of where it last stood.
     *
     * @param current the value the param holds now
     * @param target the value this cycle asked for
     * @param preMoveValue the value the param held before its last applied move,
     *                     or {@link #NO_PREVIOUS_MOVE} when it has never moved
     * @return true if the move retraces the last one
     * @since 0.9.72+
     */
    static boolean undoesMove(int current, int target, int preMoveValue) {
        if (preMoveValue == NO_PREVIOUS_MOVE) {return false;}
        return target >= Math.min(current, preMoveValue) &&
               target <= Math.max(current, preMoveValue);
    }

    /**
     * <p>Job queue pressure score (0.0 = idle, 1.0 = severe).
     * Combines jobLag, readyJobs, and droppedJobs into a single metric.
     * @return the job queue pressure
     */
    private double getJobQueuePressure() {
        double jobLag = getAvgStat("jobQueue.jobLag");
        double readyJobs = getAvgStat("jobQueue.readyJobs");
        double dropped = getEventCountStat("jobQueue.droppedJobs");

        double pressure = 0.0;
        if (!Double.isNaN(jobLag) && jobLag > 20) {
            pressure = Math.min(1.0, (jobLag - 20) / 180.0);
        }
        if (!Double.isNaN(readyJobs) && readyJobs > 500) {
            double rp = Math.min(1.0, (readyJobs - 500) / 1500.0);
            if (rp > pressure) pressure = rp;
        }
        if (!Double.isNaN(dropped) && dropped > 0) {
            if (0.7 > pressure) pressure = 0.7;
            if (dropped > 10) pressure = 1.0;
        }
        return pressure;
    }

    /**
     * <p>60s rolling average of the named stat, or NaN if unavailable.
     *
     * @param name the statManager rate name to read
     * @return 60s rolling average of a stat, or NaN if unavailable
     */
    private double getAvgStat(String name) {
        RateStat rs = _context.statManager().getRate(name);
        if (rs == null) return Double.NaN;
        Rate rate = rs.getRate(STAT_PERIOD);
        if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
        return rate.getAverageValue();
    }

    /**
     * <p>Hourly rolling average of the named stat, or NaN if unavailable.
     *
     * @param name the rate whose hourly average is wanted
     * @return hourly rolling average of a stat, or NaN if unavailable
     */
    private double getHourlyAvgStat(String name) {
        RateStat rs = _context.statManager().getRate(name);
        if (rs == null) return Double.NaN;
        Rate rate = rs.getRate(RateConstants.ONE_HOUR);
        if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
        return rate.getAverageValue();
    }

    /**
     * <p>Event count in the last 60s for the named stat, or NaN if unavailable.
     *
     * @param name the rate whose event count is wanted
     * @return event count in the last 60s for a stat, or NaN if unavailable
     */
    private double getEventCountStat(String name) {
        RateStat rs = _context.statManager().getRate(name);
        if (rs == null) return Double.NaN;
        Rate rate = rs.getRate(STAT_PERIOD);
        if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
        return rate.getLastEventCount();
    }

    /** <p>Flush on shutdown — unconditional write if dirty. */
    public void shutdown() {
        _autotune.forceSave();
        cancel();
    }

    /**
     * <p>Snapshots of all tunable params.
     * @return list of param snapshots
     */
    public List<ParamSnapshot> getSnapshots() {
        List<ParamSnapshot> snaps = new ArrayList<ParamSnapshot>(_params.size());
        for (TunableParam p : _params) {
            snaps.add(p.snapshot());
        }
        return snaps;
    }

    /**
     * <p>Latest system health score (0.0 = worst, 1.0 = perfect).
     * Returns NaN if health hasn't been computed yet.
     * @return the health score
     */
    public double getHealthScore() {
        return _lastHealthScore;
    }

    /** <p>Overall health score from the last computation, NaN before the first. */
    private volatile double _lastHealthScore = Double.NaN;
    /** <p>Per-subsystem scores from the last computation. */
    private volatile Map<String, double[]> _lastSubsystemScores = Collections.emptyMap();

    /**
     * <p>Per-subsystem health scores. Each entry: {score, ...detail values}.
     * Score is 0.0-1.0. Updated once per tuning cycle alongside the overall health score.
     *
     * @since 0.9.70+
     */
    public static class SubsystemScore {
        /** <p>Subsystem identifier. */
        public final String name;
        /** <p>Human-readable label. */
        public final String label;
        /** <p>Health score 0.0-1.0. */
        public double score;
        /** <p>Detailed metric labels. */
        public final String[] details;

        /**
         * <p>A snapshot of one subsystem's health for display.
         *
         * @param name subsystem key from {@link #SUB_ROUTER} and its siblings
         * @param label human-readable subsystem label
         * @param score health score, clamped into 0.0-1.0
         * @param details metric labels behind the score, or null for none
         */
        SubsystemScore(String name, String label, double score, String[] details) {
            this.name = name;
            this.label = label;
            this.score = Math.max(0.0, Math.min(1.0, score));
            this.details = details != null ? details : new String[0];
        }
    }

    /**
     * <p>Per-subsystem health scores computed during the last tuning cycle.
     * Returns a list of SubsystemScore sorted by the SUBSYSTEM_ORDER used on the tuning page.
     * @return list of subsystem scores
     * @since 0.9.70+
     */
    public List<SubsystemScore> getSubsystemScores() {
        Map<String, double[]> scores = _lastSubsystemScores;
        List<SubsystemScore> result = new ArrayList<SubsystemScore>();
        String[] order = {
            SUB_ROUTER, SUB_TUNNEL, SUB_TRANSIT, SUB_TRANSPORT, SUB_NETDB,
            SUB_STREAMING, SUB_I2CP, SUB_PEER, SUB_CONGESTION, SUB_CRYPTO
        };
        String[] labels = {
            "Router", "Tunnel", "Transit", "Transport", "NetDB",
            "Streaming", "I2CP", "Peers", "Congestion", "Crypto"
        };
        String[][] metrics = {
            { "jobQueue.jobLag", "readyJobs", "droppedJobs", "jobWait" },
            { "tunnel.buildSuccessRate", "pool alive/deficit", "buildHandler.queueSize", "buildBanHit" },
            { "participatingThrottle", "bwLimiter.queue", "transit utilization" },
            { "transport.sendProcessingTime", "sendMessageFailureLifetime", "sendMessageSize", "ntcp.sendPool.utilization", "udp.avgRTO" },
            { "router.knownPeers", "netDb.lookupsDropped", "netDb.floodThrottled", "netDb.ackTime" },
            { "connect success rate", "RTT", "rtx ratio", "reset rate" },
            { "serverHandler.queueDepth", "client.sendDropped" },
            { "peer.fastPeerCount", "peer.highCapPeerCount", "router.unreachablePeers", "router.activePeers" },
            { "udp.congestionOccurred", "udp.retransmitEvents", "udp.sendExpired", "inNetPool.dropped" },
            { "EDHEmpty/Used", "XDHEmpty/Used", "MLKEMEmpty/Used" }
        };
        for (int i = 0; i < order.length; i++) {
            double[] vals = scores.get(order[i]);
            double score = (vals != null && vals.length > 0) ? vals[0] : Double.NaN;
            result.add(new SubsystemScore(order[i], labels[i], score, metrics[i]));
        }
        return result;
    }

    /**
     * <p>Shared AutotuneConfig instance.
     * Form handlers should use this (not new AutotuneConfig()) so writes
     * go to the same in-memory instance the Tuner reads from.
     * @return the autotune config
     * @since 0.9.70+
     */
    public AutotuneConfig getAutotune() {
        return _autotune;
    }

    /**
     * <p>Tunable param by name.
     * @param name the param name
     * @return the param or null
     */
    public TunableParam getParam(String name) {
        for (TunableParam p : _params) {
            if (p.getName().equals(name))
                return p;
        }
        return null;
    }

    /**
     * <p>An override value for a param.
     * @param name the param name
     * @param value the override value
     */
    public void setOverride(String name, int value) {
        TunableParam p = getParam(name);
        if (p != null)
            p.setOverride(value);
    }

    /** <p>Restore all params to factory defaults (code-level, not persisted). */
    public void restoreDefaults() {
        for (TunableParam param : _params) {
            if (param instanceof BaseParam) {
                BaseParam bp = (BaseParam) param;
                int prev = bp.getRuntimeValue();
                // The range keys are part of what "defaults" means here. They are
                // not touched by the tuning cycle, so a range left over from an
                // older release - netdb.searchLimit kept a stored ceiling of 24
                // long after the code moved to 40 - survives every other reset and
                // keeps binding the param inside a band the code no longer asks for.
                int floor = bp.getDefaultMin(_context);
                int ceil = bp.getDefaultMax(_context);
                int step = bp.getDefaultStep(_context);
                // The factory default is only a reachable value if the range holds it.
                // Three parameters on a live router had a range whose floor sat above
                // the shipped default - the two RED thresholds scale their floor with
                // the bandwidth share and the X25519 precalc floor scales with the
                // machine. Writing the raw default handed the subsystem a value its own
                // setter rejects and stored an out-of-range default, and the next cycle
                // answered with "Clamped persisted value".
                int factory = BaseParam.revertTarget(bp._factoryDefault, floor, ceil);
                bp._autotune.setProperty(bp._keyValue, String.valueOf(factory));
                bp._autotune.setProperty(bp._keyDefault, String.valueOf(factory));
                bp._autotune.removeProperty(bp._keyOverride);
                String prevRange = bp._autotune.getProperty(bp._keyRange);
                String stamp = BaseParam.rangeStamp(floor, ceil, step);
                boolean rangeMoved = !stamp.equals(prevRange) ||
                                     !String.valueOf(floor).equals(bp._autotune.getProperty(bp._keyMin)) ||
                                     !String.valueOf(ceil).equals(bp._autotune.getProperty(bp._keyMax)) ||
                                     !String.valueOf(step).equals(bp._autotune.getProperty(bp._keyStep));
                bp._autotune.setProperty(bp._keyMin, String.valueOf(floor));
                bp._autotune.setProperty(bp._keyMax, String.valueOf(ceil));
                bp._autotune.setProperty(bp._keyStep, String.valueOf(step));
                bp._autotune.setProperty(bp._keyRange, stamp);
                bp._min = floor;
                bp._max = ceil;
                bp._step = step;
                bp.applyValue(factory);
                bp._defaultValue = factory;
                bp._autoTuning = true;
                bp._override = -1;
                if (_log.shouldInfo()) {
                    // The range is only worth a line of its own when it moved;
                    // 145 params that say "Range: 1-100" every time is noise.
                    StringBuilder why = new StringBuilder(96);
                    if (rangeMoved)
                        why.append(" -> Stale range reset").append("\n* Range: ").
                           append(floor).append('-').append(ceil).
                           append(" * Step: ").append(step);
                    if (factory != bp._factoryDefault) {
                        // Say which value was asked for and could not be had, or the
                        // row reads as if the shipped default were the number that
                        // went in.
                        if (why.length() == 0)
                            why.append(" -> Factory default ").append(bp._factoryDefault).
                               append(" is outside the range").
                               append("\n* Range: ").append(floor).append('-').append(ceil);
                        else
                            why.append("\n* Factory default ").append(bp._factoryDefault).
                               append(" is outside that range");
                    }
                    _log.info("Restored " + bp._name + " from " + prev + " to " + factory + why);
                }
            }
        }
        _autotune.forceSave();
    }

    /**
     * <p>A tunable parameter with name, description, bounds, and default value.
     */
    public interface TunableParam {
        /**
         * <p>The unique name of this parameter.
         * @return the name, as used in the config
         */
        String getName();
        /**
         * <p>The param description.
         * @return one-line human-readable explanation of the param
         */
        String getDescription();
        /**
         * <p>The subsystem name.
         * @return name of the subsystem this param belongs to
         */
        String getSubsystem();
        /**
         * <p>The current value.
         * @return the value in effect now
         */
        int getCurrentValue();
        /**
         * <p>The minimum value.
         * @return the lowest value the tuner will apply
         */
        int getMin();
        /**
         * <p>The maximum value.
         * @return the highest value the tuner will apply
         */
        int getMax();
        /**
         * <p>The step size.
         * @return the increment used when adjusting this param
         */
        int getStep();
        /**
         * <p>Whether auto-tuning is enabled.
         * @return true if auto-tuning is enabled
         */
        boolean isAutoTuning();
        /** <p>Update the runtime value. */
        void update();
        /**
         * <p>An override value.
         * @param value the override value
         */
        void setOverride(int value);
        /**
         * <p>Snapshot of this param.
         * @return the snapshot for display
         */
        ParamSnapshot snapshot();
        /**
         * <p>Sparkline value history.
         * @return recent value history for sparkline (newest last)
         */
        int[] getValueHistory();
        /**
         * <p>Sparkline stat history.
         * @return recent observed stat history for sparkline (newest last)
         */
        double[] getStatHistory();
    }

    /**
     * <p>Snapshot of a subsystem's tunable parameter values at a point in time.
     */
    public static class ParamSnapshot {
        /** <p>Subsystem identifier. */
        public final String name;
        /** <p>Human-readable description. */
        public final String description;
        /** <p>Subsystem identifier. */
        public final String subsystem;
        /**
         * <p>Current value.
         */
        public final int currentValue;
        /**
         * <p>Default value.
         */
        public final int defaultValue;
        /**
         * <p>Lowest value this param may be tuned to.
         */
        public final int min;
        /**
         * <p>Highest value this param may be tuned to.
         */
        public final int max;
        /** <p>Adjustment step size. */
        public final int step;
        /**
         * <p>Auto-tuning enabled.
         */
        public final boolean autoTuning;
        /**
         * <p>Observed stat key.
         */
        public final String observedStat;
        /**
         * <p>Observed stat value.
         */
        public final double observedStatValue;
        /**
         * <p>Value history.
         */
        public final int[] valueHistory;
        /**
         * <p>Stat history.
         */
        public final double[] statHistory;

        /**
         * <p>A tunable parameter with the given name, description and subsystem.
         *
         * @param name the param name
         * @param description the param description
         * @param subsystem the subsystem name
         * @param currentValue the current value
         * @param defaultValue the default value
         * @param min the minimum value
         * @param max the maximum value
         * @param step the step size
         * @param autoTuning whether auto-tuning is enabled
         * @param observedStat the observed stat name
         * @param observedStatValue the observed stat value
         * @param valueHistory the value history array
         * @param statHistory the stat history array
         */
        public ParamSnapshot(String name, String description, String subsystem, int currentValue,
                             int defaultValue, int min, int max, int step, boolean autoTuning,
                             String observedStat, double observedStatValue,
                             int[] valueHistory, double[] statHistory) {
            this.name = name;
            this.description = description;
            this.subsystem = subsystem;
            this.currentValue = currentValue;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
            this.step = step;
            this.autoTuning = autoTuning;
            this.observedStat = observedStat;
            this.observedStatValue = observedStatValue;
            this.valueHistory = valueHistory;
            this.statHistory = statHistory;
        }
    }

    /**
     * <p>Property prefix for tuner ranges.
     * Format: tuner.{paramName}.min, tuner.{paramName}.max, tuner.{paramName}.step.
     */
    static final String PROP_PREFIX = "tuner.";

    /**
     * <p>Base class for tunable params with history tracking and auto-revert.
     * <p>Each param wraps a single router configuration value. The tuning
     * loop reads an observed stat, computes a target, and applies it:
     * <pre>
     * observed = getObservedStat()
     * target   = computeTarget(observed)
     * target   = clamp(target, min, max)
     * target   = dampenByHealth(target, current)
     * target   = accelerateRollback(target, current, defaultValue)
     * applyValue(target)
     * </pre>
     * <p>Min/max/step ranges are stored in {@code autotune.config} and
     * can be changed at runtime via the console UI (no restart needed).
     * Factory defaults are captured on first run and persisted for
     * auto-revert when system health is degraded.
     * <p>Thread safety: all fields are accessed only from the Tuner
     * timer thread, except {@code _override} and {@code _autoTuning}
     * which are set from the console form handler.
     *
     * @since 0.9.70+
     */
    abstract static class BaseParam implements TunableParam {
        /** <p>Shared instance — set once in Tuner constructor, used by all BaseParams. */
        static volatile AutotuneConfig sharedAutotune;
        /** <p>Internal config property key (e.g. "{@code i2p.tunnel.socketConnectTimeout}"). */
        protected final String _name;
        /** <p>Human-readable label for display in the Tuner UI. */
        protected final String _description;
        /** <p>Subsystem identifier this parameter belongs to. */
        protected final String _subsystem;
        /** <p>Config key prefix for property lookups. */
        protected final String _propPrefix;
        /**
         * <p>Autotune.config keys for this param's range and persisted state.
         * Built once because the name is final while the range refresh runs
         * every cycle.
         *
         * @since 0.9.71+
         */
        private final String _keyMin;
        /** <p>Config key the tuned maximum is stored under. */
        private final String _keyMax;
        /** <p>Config key the tuned step is stored under. */
        private final String _keyStep;
        /**
         * <p>Config key recording the code range the stored min/max/step were
         * written under.
         * <p>A range change in code is otherwise invisible to a running router:
         * {@code netdb.searchLimit} went from 8-24 to 16-40, and every router
         * that had the old keys in autotune.config kept tuning inside 16-24,
         * because refreshRanges() clamps a stored range <em>toward</em> the code
         * range but never widens it. The stamp makes the code range the thing
         * that decides, while an operator narrowing the range by hand - the
         * stamp still matches - keeps their narrowing.
         *
         * @since 0.9.72+
         */
        private final String _keyRange;
        /** <p>Config key the tuned value is stored under. */
        private final String _keyValue;
        /**
         * <p>Config key a manual override is stored under, on its own. The shared
         * {@code .value} key carries whatever auto-tuning last wrote as well, so
         * it cannot tell a value the operator pinned from one the tuner settled
         * on - and the params that refuse to restore a peer-driven value at boot
         * would throw the pin away with it.
         *
         * @since 0.9.72+
         */
        private final String _keyOverride;
        /** <p>Config key the original default is remembered under. */
        private final String _keyDefault;
        /** <p>Default minimum value from code or config. */
        protected final int _defaultMin;
        /** <p>Default maximum value from code or config. */
        protected final int _defaultMax;
        /** <p>Default step/increment size for adjustments. */
        protected final int _defaultStep;
        /** <p>Current minimum value (may differ from default after tuning). */
        protected int _min;
        /** <p>Current maximum value (may differ from default after tuning). */
        protected int _max;
        /** <p>Effective ceiling = min(_max, memory-derived bound); never exceeds _max. */
        protected int _effMax;
        /** <p>Current step/increment size (may differ from default). */
        protected int _step;
        /** <p>Router stat name for observed value feedback. */
        protected final String _statName;
        /** <p>Factory default: value before any tuning. Persisted on first run for auto-revert. */
        protected int _defaultValue;
        /** <p>Code-level default captured at construction time. Used by {@link #restoreDefaults()}. */
        protected final int _factoryDefault;
        /** <p>Last known value (from persistence or runtime default). Used as tuning baseline. */
        protected final int _initialValue;
        /** <p>True until first {@link #update()} call — applies persisted value from autotune.config. */
        protected boolean _firstTick = true;
        /**
         * <p>True once a stale persisted default has been reported, so the
         * permanent condition is logged at DEBUG exactly once per param
         * instead of on every tuning cycle.
         * @since 0.9.71+
         */
        private boolean _staleDefaultLogged;
        /** <p>User-set override value, or -1 when there is none. */
        protected volatile int _override;
        /** <p>Whether autotuning is active for this parameter. */
        protected volatile boolean _autoTuning;
        /** <p>Health score and subsystem for autotune decisions. */
        protected SystemHealth _health;
        /**
         * <p>The target most recently applied, or 0 when the last take effect. Used to
         * tell a param that is genuinely moving from one that is stuck retrying the
         * same value.
         *
         * @since 0.9.71+
         */
        private int _lastAppliedTarget;

        /**
         * <p>Whether an ineffective apply has already been reported for this param, so
         * it is logged once instead of on every tuning cycle.
         *
         * @since 0.9.71+
         */
        private boolean _noEffectReported;

        /**
         * <p>Direction of the last move this param applied: 1 up, -1 down, 0 when it
         * has not moved, or moved back to the value it started the cycle on.
         * Together with {@link #_reversalCycles} it is what makes a reversal have
         * to be asked for more than once.
         *
         * @since 0.9.72+
         */
        private int _lastMoveDir;

        /**
         * <p>The value this param held before its most recent applied move, so a
         * later move can be recognised as walking back over the ground that move
         * covered. Updated on every applied move, and read only while
         * {@link #_lastMoveDir} says the param has moved.
         *
         * @since 0.9.72+
         */
        private int _preMoveValue = NO_PREVIOUS_MOVE;

        /**
         * <p>How many cycles in a row this param has been asked to move the opposite
         * way from its last move, and has been held at instead. Reset on a
         * converged cycle, on an applied move, and whenever the ask matches the
         * direction it last moved.
         *
         * @since 0.9.72+
         */
        private int _reversalCycles;

        /**
         * <p>How often this parameter is retuned, in ms.
         * <p>The Tuner runs two cycles, and the confirmation gates are held in time,
         * so a parameter has to know which cycle it runs on to convert a gate into
         * the right number of passes. Set by {@link Tuner#addFastParam(TunableParam)};
         * everything not registered there runs on the slow cycle.
         *
         * @since 0.9.72+
         */
        private long _cycleMs = SLOW_CYCLE_MS;

        /**
         * <p>The stat window this parameter last acted on, as that window's close
         * time. {@code NaN} until the first move.
         *
         * @since 0.9.72+
         */
        private double _lastMoveStamp = Double.NaN;

        /**
         * <p>How many steps this parameter has taken on a stat window it had already
         * acted on.
         *
         * @since 0.9.72+
         */
        private int _windowReuse;

        /**
         * <p>Whether this param reacts to CPU saturation and idle-drain even when
         * its observed stat is quiet (no events in the window). Transport worker
         * thread pools must shed parked threads and grow on CPU signals without
         * waiting for latency events.
         */
        protected boolean _cpuDriven;
        /** <p>Rolling window of recent tunable values for trend analysis. */
        protected final int[] _valueHistory;
        /** <p>Rolling window of recent stat values for trend analysis. */
        protected final double[] _statHistory;
        /** <p>Number of valid entries in _valueHistory / _statHistory. */
        protected int _historyCount;
        /** <p>Class logger. */
        protected final Log _log;
        /** <p>Router context. */
        protected final RouterContext _ctx;
        /** <p>Autotune profile for this tunable parameter. */
        protected final AutotuneConfig _autotune;

/**
 * <p>A tunable parameter with the given name, description and subsystem.
 *
 * @param name internal property key (e.g. "{@code i2p.tunnel.socketConnectTimeout}")
 * @param description human-readable label shown in Tuner UI (e.g. "Socket connect timeout (ms)")
 * — keep short, include unit in parens; same convention for all new params
 * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
 * @param defaultMin minimum allowed value
 * @param defaultMax maximum allowed value
 * @param defaultStep tuning step size
 * @param statName router stat name for observed feedback
 * @param ctx router context; dereferenced here, so it must not be null
         */
        protected BaseParam(String name, String description, String subsystem,
                            int defaultMin, int defaultMax,
                            int defaultStep, String statName, RouterContext ctx) {
            this(name, description, subsystem, defaultMin, defaultMax, defaultStep, statName, ctx, null);
        }

        /**
         * <p>A tunable parameter with the given name, description and subsystem.
         *
         * @param name internal property key
         * @param description human-readable label shown in Tuner UI
         * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
         * @param defaultMin minimum allowed value
         * @param defaultMax maximum allowed value
         * @param defaultStep tuning step size
         * @param statName router stat name for observed feedback
         * @param ctx router context; dereferenced here, so it must not be null
         * @param autotune autotune config, or null for shared
         */
        protected BaseParam(String name, String description, String subsystem,
                            int defaultMin, int defaultMax,
                            int defaultStep, String statName, RouterContext ctx,
                            AutotuneConfig autotune) {
            this(name, description, subsystem, defaultMin, defaultMax, defaultStep, statName, ctx, autotune, 0);
        }

        /**
         * <p>A tunable parameter with the given name, description and subsystem.
         * <p>The {@code defaultValue} is the code-level default for this
         * parameter. It is captured as {@link #_factoryDefault} and used
         * as the authoritative source of truth for auto-revert decisions,
         * so that stale persisted values from previous Tuner versions
         * cannot corrupt the tuning baseline. If {@code defaultValue} is
         * zero or negative, falls back to {@link #getRuntimeValue}.
         *
         * @param name internal property key
         * @param description human-readable label shown in Tuner UI
         * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
         * @param defaultMin minimum allowed value
         * @param defaultMax maximum allowed value
         * @param defaultStep tuning step size
         * @param statName router stat name for observed feedback
         * @param ctx router context; dereferenced here, so it must not be null
         * @param autotune autotune config, or null for shared
         * @param defaultValue the code-level default value, or 0 to use runtime default
         * @since 0.9.71+
         */
        protected BaseParam(String name, String description, String subsystem,
                            int defaultMin, int defaultMax,
                            int defaultStep, String statName, RouterContext ctx,
                            AutotuneConfig autotune, int defaultValue) {
            _name = name;
            _description = description;
            _subsystem = subsystem;
            _propPrefix = PROP_PREFIX + name + ".";
            _keyMin = name + ".min";
            _keyMax = name + ".max";
            _keyStep = name + ".step";
            _keyRange = name + ".range";
            _keyValue = name + ".value";
            _keyOverride = name + ".override";
            _keyDefault = name + ".default";
            _statName = statName;
            _defaultMin = defaultMin;
            _defaultMax = defaultMax;
            _defaultStep = defaultStep;
            _min = defaultMin;
            _max = defaultMax;
            _effMax = defaultMax;
            _step = defaultStep;
            _log = ctx.logManager().getLog(Tuner.class);
            _ctx = ctx;
            _autotune = (autotune != null) ? autotune : sharedAutotune;
            // Capture factory default from code-level default parameter,
            // falling back to runtime value if not provided.
            // This ensures the factory default reflects the actual code
            // default, not a stale runtime value modified by a previous
            // Tuner version.
            if (defaultValue > 0) {
                _factoryDefault = defaultValue;
            } else {
                _factoryDefault = getRuntimeValue();
            }
            String existingDefault = _autotune.getProperty(_keyDefault);
            boolean changed = false;
            boolean defaultHealed = false;
            if (existingDefault == null) {
                // Clamp the factory default into the computed range, same as a
                // persisted default would be, so the invariant min <= default <= max
                // holds even when hardware scales the range above the code default.
                _defaultValue = Math.max(_min, Math.min(_max, _factoryDefault));
                _autotune.setProperty(_keyDefault, String.valueOf(_defaultValue));
                _autotune.setProperty(_keyValue, String.valueOf(_defaultValue));
                changed = true;
            } else {
                try {_defaultValue = Integer.parseInt(existingDefault);}
                catch (NumberFormatException nfe) {_defaultValue = _min;}
                // 1. Clamp to [min, max] — catches out-of-range (e.g. -1)
                if (_defaultValue < _min || _defaultValue > _max) {
                    int prev = _defaultValue;
                    _defaultValue = Math.max(_min, Math.min(_max, _defaultValue));
                    if (_log.shouldWarn())
                        _log.warn("Clamped default for " + _name + ": " + prev +
                                  " -> " + _defaultValue +
                                  " (range " + _min + "-" + _max + ")");
                }
                // 2. Heal persisted default to code factory default when stale
                //    Catches in-range corruptions (e.g. 2600 for MinResendDelay)
                //    and stale values from before code changes (e.g. INITIAL_ACK_DELAY=10
                //    when the module's getDefaultInitialAckDelay() now returns 500).
                if (_factoryDefault > 0 && _defaultValue != _factoryDefault) {
                    int prev = _defaultValue;
                    _defaultValue = Math.max(_min, Math.min(_max, _factoryDefault));
                    // Report the heal only if the clamp left anything to report. A
                    // factory default below the range floor is clamped straight back
                    // to where it started, and "Healed default for X: 500 -> 500"
                    // reads as a change that did not happen.
                    if (_defaultValue != prev && _log.shouldWarn())
                        _log.warn("Healed default for " + _name + ": " + prev +
                                  " -> " + _defaultValue);
                    defaultHealed = true;
                }
                int parsedExisting;
                try {parsedExisting = Integer.parseInt(existingDefault);}
                catch (NumberFormatException nfe) {parsedExisting = _defaultValue;}
                if (_defaultValue != parsedExisting) {
                    _autotune.setProperty(_keyDefault, String.valueOf(_defaultValue));
                    changed = true;
                }
            }
            // Read persisted tuned value (clamped to current range) — catches stale
            // autotune.config values from before code changes (e.g. max lowered 512→20)
            int raw = _autotune.getInt(_keyValue, _defaultValue);
            int initial = Math.max(_min, Math.min(_max, raw));
            // Heal stale persisted value up to the new default when the default itself
            // was healed. A param removed then re-added (e.g. MaxSendWindow) leaves a
            // ratcheted-down .value in autotune.config from before the removal; without
            // this, the first-tick restore in update() would re-freeze CWIN at that stale
            // floor and nullify the re-add.
            if (defaultHealed && initial < _defaultValue) {
                int prev = initial;
                initial = _defaultValue;
                if (_log.shouldWarn())
                    _log.warn("Healed persisted value " + prev +
                              " up to default " + initial + " for " + _name);
                _autotune.setProperty(_keyValue, String.valueOf(initial));
                changed = true;
            }
            _initialValue = initial;
            // Persist clamped value so autotune.config reflects reality
            // (prevents stale out-of-range values lingering in the file)
            if (raw != _initialValue) {
                if (_log.shouldWarn())
                    _log.warn("Clamped persisted value " + raw +
                              " to " + _initialValue + " for " + _name +
                              " (range " + _min + "-" + _max + ")");
                _autotune.setProperty(_keyValue, String.valueOf(_initialValue));
                changed = true;
            }
            if (changed)
                _autotune.forceSave();
            // A manual override outlives the session only as its own key. Read it
            // back here so the pin also keeps the param off the auto-tuning path:
            // with _autoTuning true the first pass moves the value the operator
            // pinned, and the shared .value key cannot tell a pinned value from
            // an auto-tuned one. A pin outside the current range - the range
            // scales with the hardware - is clamped and rewritten.
            int pinned = _autotune.getInt(_keyOverride, -1);
            if (pinned >= 0) {
                int clamped = Math.max(_min, Math.min(_max, pinned));
                if (clamped != pinned)
                    _autotune.setProperty(_keyOverride, String.valueOf(clamped));
                _override = clamped;
                _autoTuning = false;
            } else {
                _override = -1;
                _autoTuning = true;
            }
            _valueHistory = new int[MAX_HISTORY];
            _statHistory = new double[MAX_HISTORY];
            _historyCount = 0;
        }

        /**
         * <p>Param name.
         * @return the internal property key this param is registered under,
         *         which also forms the prefix of its min, max, step, value, and
         *         default properties
         */
        public String getName() { return _name; }
        /**
         * <p>Param description.
         * @return the label the tuning page renders for this param
         */
        public String getDescription() { return _description; }
        /**
         * <p>Subsystem name.
         * @return the {@code SUB_*} group this param is scored under
         */
        public String getSubsystem() { return _subsystem; }
        /**
         * <p>Minimum value.
         * @return the live lower bound, after autotune.config overrides
         */
        public int getMin() { return _min; }
        /**
         * <p>Maximum value.
         * @return the live upper bound, after autotune.config overrides
         */
        public int getMax() { return _max; }
        /**
         * <p>Step size.
         * @return the live increment, after autotune.config overrides
         */
        public int getStep() { return _step; }
        /**
         * <p>Default value.
         * @return the value before any tuning
         */
        public int getDefaultValue() { return _defaultValue; }
        /**
         * <p>Whether auto-tuning is enabled.
         * @return true if auto-tuning is enabled
         */
        public boolean isAutoTuning() { return _autoTuning; }

        /**
         * <p>Current share bandwidth in bytes per second.
         * Useful for params whose ranges should scale with bandwidth.
         *
         * @param ctx router context supplying the configured share bandwidth
         * @return the share bps
         * @since 0.9.70+
         */
        protected static int getShareBps(RouterContext ctx) {
            return 1000 * TunnelDispatcher.getShareBandwidth(ctx);
        }

        /**
         * <p>Effective default min — override for bandwidth-scaled params.
         * Called by {@link #refreshRanges} instead of _defaultMin.
         *
         * @param ctx router context passed by refreshRanges, for bandwidth-scaled
         *            overrides
         * @return the default min
         * @since 0.9.70+
         */
        protected int getDefaultMin(RouterContext ctx) { return _defaultMin; }

        /**
         * <p>Effective default max — override for bandwidth-scaled params.
         * Called by refreshRanges() instead of _defaultMax.
         *
         * @param ctx router context passed by refreshRanges, for bandwidth-scaled
         *            overrides
         * @return the default max
         * @since 0.9.70+
         */
        protected int getDefaultMax(RouterContext ctx) { return _defaultMax; }

        /**
         * <p>Transit bandwidth threshold for "heavy" — 80% of configured share bandwidth.
         * Replaces the old hardcoded 50 KB/s which was far too low for any real router.
         * @param ctx router context supplying the configured share bandwidth
         * @return the heavy transit threshold
         * @since 0.9.70+
         */
        protected static int getHeavyTransitThreshold(RouterContext ctx) {
            return getShareBps(ctx) * 4 / 5;
        }

        /**
         * <p>Transit bandwidth threshold for "sustained heavy" — 50% of configured share.
         * @param ctx router context supplying the configured share bandwidth
         * @return the sustained heavy transit threshold
         * @since 0.9.70+
         */
        protected static int getSustainedHeavyTransitThreshold(RouterContext ctx) {
            return getShareBps(ctx) / 2;
        }

        /**
         * <p>Effective default step — override for bandwidth-scaled params.
         * Called by refreshRanges() instead of _defaultStep.
         *
         * @param ctx router context passed by refreshRanges, for bandwidth-scaled
         *            overrides
         * @return the default step
         * @since 0.9.70+
         */
        protected int getDefaultStep(RouterContext ctx) { return _defaultStep; }

        /**
         * <p>Whether this parameter's code range is a function of live state.
         * <p>The range stamp beside a stored range exists to notice a range that
         * moved <em>in code</em> - an upgrade widening {@code netdb.searchLimit} from
         * 8-24 to 16-40 - and re-derive the stored range when it does. A handful of
         * parameters build their range from a number that moves every cycle: the
         * active peer count, or the value another Tuner parameter currently holds.
         * For those the stamp never matches twice, so the re-derivation runs on
         * every pass: measured live over 5h20m it fired 1,425 times for
         * {@code ntcp.sendPool.capacity} (floor 196, 199, 201, 211&hellip;) and 280
         * times for {@code i2p.streaming.maxRTO}, each one rewriting the whole
         * autotune.config and logging a row that claims the range moved in code.
         * <p>Answer true for those. Their stored range is then ignored outright:
         * a min, max or step written down cannot describe a range that moves under
         * it, and honouring one is what ratchets a chained ceiling to the lowest
         * point it has ever sat at - {@code i2p.streaming.maxRTO} held 4,462 against
         * a constructor ceiling of 60,000 because that is the value its ceiling
         * source once dipped to.
         *
         * @return true when the range is derived from a moving figure rather than
         *         from a constant in code
         * @since 0.9.72+
         */
        protected boolean rangeTracksLiveState() {
            return false;
        }

        /**
         * <p>The stamp stored beside a param's range: the code range those stored
         * min, max and step were written under.
         * <p>Kept as one string so a comparison is a comparison, and so the
         * stored value in autotune.config reads as the range it describes.
         *
         * @param floor the code minimum for the param
         * @param ceil the code maximum for the param
         * @param step the code step for the param
         * @return the stamp, stored under {@code name.range}
         * @since 0.9.72+
         */
        static String rangeStamp(int floor, int ceil, int step) {
            return floor + "-" + ceil + "-" + step;
        }

        /**
         * <p>Is a stored range stale rather than a narrowing kept on purpose?
         * <p>A stored band is worth keeping when it can still hold the value the code
         * ships: an operator who narrowed a range around that value gets what they
         * asked for, and the tuner's revert-to-default, its healing of a persisted
         * value and its RTT-derived floor all land inside it. A stored band that puts
         * the shipped value outside itself while the code band holds it cannot have
         * been written under the code that is running - it is what an older build left
         * behind, and each of those three mechanisms is then clamped to a number the
         * code no longer ships. Measured live on {@code profileOrganizer.maxProfiles}:
         * a ceiling of 8,000 written under a 1GB heap survived a move to 4GB, against
         * a code range of 800-16,000, so the profile cap stayed halved and the store
         * evicted continuously against it.
         *
         * @param storedMin the range minimum in the config file
         * @param storedMax the range maximum in the config file
         * @param floor the code minimum for the param
         * @param ceil the code maximum for the param
         * @param factoryDefault the value the code ships
         * @return true when the stored range excludes the shipped value that the code
         *         range includes
         * @since 0.9.72+
         */
        static boolean staleStoredRange(int storedMin, int storedMax, int floor, int ceil,
                                        int factoryDefault) {
            return factoryDefault >= floor && factoryDefault <= ceil &&
                   (factoryDefault < storedMin || factoryDefault > storedMax);
        }

        /**
         * <p>Re-read min/max/step from autotune.config — live update, no restart.
         * <p>Called once per tuning cycle before computeTarget(). Clamps
         * loaded ranges to constructor limits to prevent stale config
         * values from exceeding actual setter limits. Also clamps the
         * persisted value to the new range if it was set before a code
         * change lowered the max.
         * <p>A stored range is only honoured for the code range stamped beside
         * it, so widening a range in code reaches routers that already hold the
         * old keys - see {@link #rangeStamp(int, int, int)}. A parameter whose
         * range is derived from live state has no stamp and no stored range at
         * all - see {@link #rangeTracksLiveState()}.
         *
         * @param ctx router context, forwarded to the range overrides below
         * @since 0.9.70+
         */
        public void refreshRanges(RouterContext ctx) {
            int floor = getDefaultMin(ctx);
            int ceil = getDefaultMax(ctx);
            int step = getDefaultStep(ctx);
            if (rangeTracksLiveState()) {
                // The code range is the only range this parameter has. It moves every
                // cycle, so a range written down cannot describe it and a stamp
                // comparing it fires forever - see rangeTracksLiveState(). The stored
                // keys are ignored rather than clamped toward the live range, because
                // clamping is what ratchets a chained ceiling to its lowest point.
                _min = floor;
                _max = ceil;
                _step = step;
                if (_max < _min) {
                    // A live floor can outrun the code ceiling. An inverted range
                    // clamps every target, so collapse it to the floor instead.
                    _max = _min;
                }
            } else {
                refreshStoredRanges(floor, ceil, step);
            }
            // Clamp persisted value to new range — prevents stale autotune.config
            // values from exceeding caps after code changes (e.g. max lowered)
            int val = _autotune.getInt(_keyValue, _defaultValue);
            if (val < _min || val > _max) {
                int clamped = Math.max(_min, Math.min(_max, val));
                if (_log.shouldInfo())
                    _log.info("Clamped persisted value " + val + " to " + clamped + " for " + _name +
                              " (range " + _min + "-" + _max + ")");
                _autotune.setProperty(_keyValue, String.valueOf(clamped));
            }
        }

        /**
         * <p>Take this parameter's range from the stored keys, re-deriving them when
         * the code range they were written under has moved.
         *
         * @param floor the code minimum for the param
         * @param ceil the code maximum for the param
         * @param step the code step for the param
         */
        private void refreshStoredRanges(int floor, int ceil, int step) {
            // A stored range is only authoritative for the code range it was
            // written under. refreshRanges() clamps a stored range toward the code
            // range but never widens it, so a range change in code is invisible to
            // a running router: netdb.searchLimit went from 8-24 to 16-40 and every
            // router holding the old keys still tunes inside 16-24, because the
            // stored ceiling of 24 is what binds. Record the code range beside the
            // stored one and re-derive the stored one when that stamp moves.
            // A param with no stamp yet keeps its stored range only when that range
            // can still hold the value the code ships, and is stamped with what the
            // code asks for, so the next code change is seen.
            String stamp = rangeStamp(floor, ceil, step);
            String stored = _autotune.getProperty(_keyRange);
            if (stored == null) {
                // No stamp yet. The stored range predates stamping, so it is not a
                // range an operator narrowed by hand under a code range we could
                // compare it against - it is whatever an older build wrote, and it
                // would otherwise outlive every range change since. Keep it when it
                // can still hold the value the code ships (that is a narrowing worth
                // preserving) and reset it when it cannot. See staleStoredRange().
                int storedMin = _autotune.getInt(_keyMin, floor);
                int storedMax = _autotune.getInt(_keyMax, ceil);
                if (staleStoredRange(storedMin, storedMax, floor, ceil, _factoryDefault)) {
                    _autotune.setProperty(_keyMin, String.valueOf(floor));
                    _autotune.setProperty(_keyMax, String.valueOf(ceil));
                    _autotune.setProperty(_keyStep, String.valueOf(step));
                    if (_log.shouldInfo())
                        _log.info("Reset the tuning range for " + _name +
                                  " -> The stored range predates the range stamp" +
                                  "\n* Stored: " + storedMin + '-' + storedMax +
                                  " * Now: " + floor + '-' + ceil);
                }
                _autotune.setProperty(_keyRange, stamp);
                // Throttled, not forced: every param runs this on its first cycle
                // after an upgrade, and 145 unconditional writes of the whole file
                // in one cycle is a file write per param for no gain.
                _autotune.save();
            } else if (!stored.equals(stamp)) {
                _autotune.setProperty(_keyMin, String.valueOf(floor));
                _autotune.setProperty(_keyMax, String.valueOf(ceil));
                _autotune.setProperty(_keyStep, String.valueOf(step));
                _autotune.setProperty(_keyRange, stamp);
                _autotune.save();
                if (_log.shouldInfo())
                    _log.info("Reset the tuning range for " + _name +
                              " -> The range moved in code" +
                              "\n* Was: " + stored + " * Now: " + stamp);
            } else {
                int storedMin = _autotune.getInt(_keyMin, floor);
                int storedMax = _autotune.getInt(_keyMax, ceil);
                if (staleStoredRange(storedMin, storedMax, floor, ceil, _factoryDefault)) {
                    // The stamp says this range was written under the code range that
                    // is running, yet the stored min and max are not that range and
                    // exclude the value the code ships: the stamp landed and the range
                    // keys did not. Measured live on profileOrganizer.maxProfiles - a
                    // stamp of 800-16000-200 beside a stored ceiling of 8,000 and a
                    // value of 8,000, so the profile cap stayed halved after the heap
                    // quadrupled and the store evicted against it with 7,138 peers
                    // known. A narrowing that still brackets the shipped default is
                    // left alone here as well.
                    _autotune.setProperty(_keyMin, String.valueOf(floor));
                    _autotune.setProperty(_keyMax, String.valueOf(ceil));
                    _autotune.setProperty(_keyStep, String.valueOf(step));
                    _autotune.save();
                    if (_log.shouldInfo())
                        _log.info("Reset the tuning range for " + _name +
                                  " -> The stored range excluded the shipped default" +
                                  "\n* Stored: " + storedMin + '-' + storedMax +
                                  " * Default: " + _factoryDefault + " * Now: " + stamp);
                }
            }
            _min = _autotune.getInt(_keyMin, floor);
            _max = _autotune.getInt(_keyMax, ceil);
            _step = _autotune.getInt(_keyStep, step);
            // Clamp loaded ranges to effective defaults (enforce setter constraints)
            // Prevents stale autotune.config values from exceeding actual setter limits
            _min = Math.max(floor, _min);
            _max = Math.min(ceil, _max);
            if (_min > _max) {
                _min = floor;
                _max = ceil;
            }
        }

        /**
         * <p>Re-read the default value from autotune.config for live updates.
         * <p>Called once per tuning cycle. When a user saves a new default
         * via the console form, this method picks it up and uses it as the
         * auto-revert target. If the persisted default differs from the
         * factory default (code-level default), it is treated as stale and
         * ignored. The factory default is the authoritative source of truth.
         * <p>A stale default is a persistent config state, not a recurring
         * event: it stays in autotune.config until edited, so re-announcing it
         * every cycle produced thousands of identical WARN lines for a
         * condition the code already handles correctly. It is therefore
         * reported once per param at DEBUG, and WARN stays free for things
         * that actually need attention.
         *
         * @param ctx router context, unused here; kept for symmetry with
         * refreshRanges
         * @since 0.9.70+
         */
        public void refreshDefault(RouterContext ctx) {
            int persistedDefault = _autotune.getInt(_keyDefault, _factoryDefault);
            // Only accept the persisted default if it matches the factory default.
            // A mismatch indicates stale persistence from a previous code version,
            // and overriding _defaultValue would break auto-revert below.
            if (persistedDefault != _factoryDefault) {
                if (_log.shouldDebug() && !_staleDefaultLogged) {
                    _log.debug("Ignoring stale persisted default " + persistedDefault +
                               " for " + _name + " -> Using factory default " + _factoryDefault);
                    _staleDefaultLogged = true;
                }
                return;
            }
            if (persistedDefault != _defaultValue) {
                if (_log.shouldInfo())
                    _log.info("Changed default for " + _name + " from " + _defaultValue +
                              " to " + persistedDefault);
                _defaultValue = persistedDefault;
            }
        }

        /**
         * <p>Persist a tuned value to autotune.config.
         * <p>Writes are throttled: the value is marked dirty and flushed
         * to disk at most once per 5 minutes by {@link AutotuneConfig#save}.
         * This avoids excessive I/O from params that change every cycle.
         *
         * @param ctx   the router context
         * @param value the new value to persist
         * @since 0.9.70+
         */
        protected void persistValue(RouterContext ctx, int value) {
            _autotune.setProperty(_keyValue, String.valueOf(value));
        }

        /**
         * <p>A manual override value. Disables auto-tuning until cleared.
         * <p>Called from the console form handler when a user manually
         * sets a param value. Setting value &lt; 0 re-enables auto-tuning.
         * The override is applied immediately via {@link #applyValue} and
         * persisted to autotune.config under its own {@code .override} key, so a
         * restart still knows the value was pinned by the operator and not
         * settled on by the tuner; clearing it drops that key.
         *
         * @param value the override value, or &lt; 0 to re-enable auto-tuning
         * @since 0.9.70+
         */
        public void setOverride(int value) {
            _override = value;
            _autoTuning = (value < 0);
            if (value >= 0) {
                int clamped = Math.max(_min, Math.min(_max, value));
                int prev = getRuntimeValue();
                if (_log.shouldInfo())
                    _log.info("Set override for " + _name + " from " + prev + " to " + clamped +
                              " (value: " + value + ", range " + _min + "-" + _max + ")");
                applyValue(clamped);
                persistValue(_ctx, clamped);
                // Its own key, so the pin is still recognisable as a pin after a
                // restart, whatever auto-tuning writes to .value afterwards.
                _autotune.setProperty(_keyOverride, String.valueOf(clamped));
            } else {
                // Clearing the override must clear the key too, or the next
                // restart re-pins a value nobody asked for.
                _autotune.removeProperty(_keyOverride);
            }
        }

        /**
         * <p>The current system health score for this update cycle.
         *
         * @param health health snapshot computed by the tuner
         */
        void setHealth(SystemHealth health) { _health = health; }

        /**
         * <p>Rolling window of recent tunable values.
         *
         * @return the values, oldest first
         */
        public int[] getValueHistory() { return _valueHistory; }
        /**
         * <p>Rolling window of recent stat values.
         *
         * @return the stat values, oldest first
         */
        public double[] getStatHistory() { return _statHistory; }

        /** <p>Capture snapshot of current tunable state for display. */
        public ParamSnapshot snapshot() {
            int[] vh = new int[_historyCount];
            double[] sh = new double[_historyCount];
            System.arraycopy(_valueHistory, 0, vh, 0, _historyCount);
            System.arraycopy(_statHistory, 0, sh, 0, _historyCount);
            double obsVal = Double.NaN;
            try {
                obsVal = getObservedStat(_ctx);
            } catch (Exception e) {
                if (_log.shouldDebug()) _log.debug("Snapshot stat unavailable for " + _name, e);
            }
            return new ParamSnapshot(_name, _description, _subsystem, getCurrentValue(),
                                     _defaultValue, _min, _max, _step, _autoTuning,
                                     _statName, obsVal, vh, sh);
        }

        /**
         * <p>Apply the tunable value to the router configuration.
         *
         * @param value the tunable value to apply to router configuration
         */
        protected abstract void applyValue(int value);
        /**
         * <p>Current runtime value read from the router configuration.
         *
         * @return current runtime value read from router config
         */
        protected abstract int getRuntimeValue();
        /**
         * <p>Observed stat value used for autotuning.
         * <p>{@code ctx} is always this param's own context: {@link Tuner} takes a
         * single {@code RouterContext}, hands the same instance to every
         * {@code BaseParam} constructor, and both call sites pass {@link #_ctx}.
         * It was previously passed as {@code null}, which silently broke any
         * implementation that used the argument instead of the field — a param
         * reading a cross-reference stat then threw on every tuning cycle, was
         * caught by the cycle handler, and never tuned at all, with nothing but
         * a repeated WARN to show for it. Implementations may use either
         * {@code ctx} or {@link #_ctx}; both are the same object.
         *
         * @param ctx router context, never null
         * @return observed stat value for autotuning
         */
        protected abstract double getObservedStat(RouterContext ctx);
        /**
         * <p>Target tunable value computed from the observed stat.
         *
         * @param observed current stat value
         * @return target tunable value
         */
        protected abstract int computeTarget(double observed);

        /**
         * <p>Fetch an additional stat value for cross-reference decisions.
         * <p>Cross-reference stats are used alongside the primary stat to
         * make more informed tuning decisions. For example, a streaming
         * param might use {@code transport.sendProcessingTime} as its
         * primary signal but also check {@code jobQueue.jobLag} to avoid
         * increasing load when the CPU is already saturated.
         *
         * @param ctx      the router context
         * @param statName the stat to query (e.g. "{@code jobQueue.jobLag}")
         * @return the 60s rolling average, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalStat(RouterContext ctx, String statName) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>Fetch an additional stat value using the 1-hour average.
         * <p>Useful for less time-sensitive decisions where we want to
         * confirm a trend rather than react to a short-term spike.
         * For example, build success rate should be checked over an
         * hour to avoid over-reacting to a brief network glitch.
         * <p>A window that has not closed holds no events, and stats do not cross
         * a restart, so the hour is empty for the first hour of every session -
         * and a rule that only fires on a confirmed trend does nothing at all in
         * that hour. The 5-minute window is consulted when the hour has not
         * closed. The 1-minute window is not: a one-minute average is the blip
         * this read exists to look past.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the 1-hour rolling average, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalStatHourly(RouterContext ctx, String statName) {
            return getAdditionalStatWindow(ctx, statName, TREND_WINDOWS);
        }

        /**
         * <p>Fetch an additional stat value from the longest window in {@code windows}
         * that has closed events.
         * <p>Which windows to ask for is the whole decision - a budget's bound wants
         * a window long enough that the number in it cannot move the parameter by
         * itself, and one short enough to have something in it after a restart. The
         * windows are given longest first and an empty window is skipped, not read as
         * zero.
         *
         * @param ctx the router context
         * @param statName the stat to query
         * @param windows the rate periods to try, longest first
         * @return the average of the longest window with events, NaN when none has
         *         any or the stat is not registered
         * @since 0.9.72+
         */
        protected double getAdditionalStatWindow(RouterContext ctx, String statName, long[] windows) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            int count = windows.length;
            long[] events = new long[count];
            double[] averages = new double[count];
            for (int i = 0; i < count; i++) {
                Rate rate = rs.getRate(windows[i]);
                events[i] = rate != null ? rate.getLastEventCount() : 0;
                averages[i] = rate != null ? rate.getAverageValue() : Double.NaN;
            }
            return firstClosedWindowAverage(events, averages);
        }

        /**
         * <p>Fetch an additional stat value from the longest window that has closed.
         * <p>A long window keeps a brief glitch from moving a parameter, but a
         * window that has not closed holds no events, and stats do not cross a
         * restart - so for the first hour of every session an hourly-only read
         * answers "no data" and the rules written to act on it do nothing at all.
         * Measured live, the spare tunnel buffer and the untested build cap both
         * walked to their ceilings of 8 against a default of 2 inside that first
         * hour while 27.6% of builds were timing out.
         * <p>Used for signals that say what the router is doing right now, such as
         * the build rates. Bandwidth and other sizing signals stay hourly, where a
         * one-minute average would classify a quiet router as a busy one.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the average of the longest closed window, or NaN when no window
         *         has events
         * @since 0.9.72+
         */
        protected double getAdditionalStatClosedWindow(RouterContext ctx, String statName) {
            return getAdditionalStatWindow(ctx, statName, STAT_WINDOWS);
        }

        /**
         * <p>Fetch how many events a stat recorded over one period, for the decisions
         * where the share of a population matters and its average does not. An average
         * of 117 samples says the tail is long; the count beside it says whether the
         * tail is 0.74% of the expired builds or a third of them.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @param period   the rate period, e.g. {@link RateConstants#ONE_HOUR}
         * @return the events in the current bucket, 0 when the stat or rate is absent
         * @since 0.9.72+
         */
        protected long getAdditionalStatEvents(RouterContext ctx, String statName, long period) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return 0;
            Rate rate = rs.getRate(period);
            return rate == null ? 0 : rate.getLastEventCount();
        }

        /**
         * <p>Fetch an additional stat value using the 10-minute average.
         * <p>The 10-minute period is a medium-term signal. Slower to react than
         * the 60s period but less prone to gaps from brief idle windows. Use this
         * as the first fallback when the 60s stat has no recent events, since most
         * streaming stats are registered with both ONE_MINUTE and TEN_MINUTES rates.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the 10-minute rolling average, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalStatLong(RouterContext ctx, String statName) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD_LONG);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>Fetch the event count for an additional stat using the 60s period.
         * <p>For event-count stats where {@code addRateData(name, 1)} is called,
         * {@link #getAdditionalStat} returns {@code getAverageValue()} which is
         * always 1.0 when events exist. This method returns the raw event count
         * instead, which is the correct metric for "how many events occurred".
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the event count in the last 60s, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalEventCount(RouterContext ctx, String statName) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getLastEventCount();
        }

        /**
         * <p>When the window behind a stat's event count last completed, in ms, or
         * NaN when it cannot be determined.
         *
         * <p>A coalesced {@link Rate} stamps the wall clock of every coalesce, and
         * coalescing is what closes a period, so this advances exactly once per
         * window. It is the identity of the window, which is what a caller needs to
         * tell "a new reading exists" from "the same reading as last cycle".
         * <p>The event count itself cannot serve: two periods can carry identical
         * counts, an idle period repeats (0, 0) forever, and a count of zero means
         * the ratio is undefined rather than low. Any of those reads as "unchanged"
         * and freezes a decision that depends on it.
         *
         * @param ctx the router context
         * @param statName the stat to query
         * @return the last coalesce time in ms, or NaN
         * @since 0.9.71+
         */
        protected double getStatPeriodStamp(RouterContext ctx, String statName) {
            Rate rate = statPeriodRate(ctx.statManager().getRate(statName));
            if (rate == null) return Double.NaN;
            return rate.getLastCoalesceNow();
        }

        /**
         * <p>Whether a signal reading is from a window that closed since the stored
         * stamp. Pure, so the gate can be pinned without a router.
         *
         * @param periodStamp the current window's close time, or NaN
         * @param lastStamp the close time this decision was last taken on, or NaN
         * @return true when the reading is new enough to act on; an unknown stamp
         *         returns true so an unreadable signal falls back to the prior
         *         behaviour rather than freezing the param
         * @since 0.9.71+
         */
        static boolean signalIsFresh(double periodStamp, double lastStamp) {
            if (Double.isNaN(periodStamp)) { return true; }
            return periodStamp != lastStamp;
        }

        /**
         * <p>Fetch an additional stat value using the 5-minute average.
         * <p>Useful for medium-term decisions that need more signal than
         * a 60s spike but faster reaction than a 1-hour trend. For example,
         * retransmit ratio over 5 minutes filters out transient bursts
         * while still catching sustained loss within a minute or two.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the 5-minute rolling average, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalStat5Min(RouterContext ctx, String statName) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(RateConstants.FIVE_MINUTES);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>Fetch the event count for an additional stat using the 1-hour period.
         *
         * @param ctx      the router context
         * @param statName the stat to query
         * @return the event count in the last hour, or NaN if not available
         * @since 0.9.70+
         */
        protected double getAdditionalEventCountHourly(RouterContext ctx, String statName) {
            RateStat rs = ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(RateConstants.ONE_HOUR);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getLastEventCount();
        }

        /**
         * <p>Recent streaming retransmission rate for this tuning cycle.
         * <p>One place to compute the rate so every streaming param asks the
         * same question with the same units, instead of each one re-inventing
         * a threshold against {@code sendDuplicateSize}, a mean message size
         * in bytes and not a rate — see {@code STREAM_LOSSY_RATE}.
         *
         * @param ctx the router context
         * @return retransmission rate in [0.0, 1.0], or NaN when there is no signal
         * @see Tuner#streamingLossRate
         * @since 0.9.71+
         */
        protected double getStreamingLossRate(RouterContext ctx) {
            double dupEvents = getAdditionalEventCount(ctx, "stream.con.sendDuplicateSize");
            double sendEvents = getAdditionalEventCount(ctx, "stream.con.sendMessageSize");
            double rtxPerMille = getAdditionalStat5Min(ctx, "stream.rtxRatio");
            double rtxBytesPerMille = getAdditionalStat5Min(ctx, "stream.rtxRatioBytes");
            double dupMessages = getAdditionalStat5Min(ctx, "stream.con.lifetimeDupMessagesSent");
            double messagesSent = getAdditionalStat5Min(ctx, "stream.con.lifetimeMessagesSent");
            return streamingLossRate(dupEvents, sendEvents, dupMessages, messagesSent,
                                     rtxPerMille, rtxBytesPerMille);
        }

        /**
         * <p>Compute actual tunnel build success rate from event counts.
         * <p>The build success/failure/timeout stats are event-count markers
         * ({@code addRateData(name, 100, 0)}), so {@link #getAdditionalStat}
         * <p>BuildExecutor emits these stats as 0-100 integer percentages with
         * {@code addRateData(name, rate, 0)}. The {@code eventDuration=0} parameter is
         * <em>not</em> an event count delta — event count always increments by 1 per call.
         * {@link #getAdditionalStat} returns {@code getAverageValue()} = average of emitted
         * rates, which is the correct success percentage. Do NOT use
         * {@link #getAdditionalEventCount} here — it returns the call count,
         * always 1.0 when all three stats are emitted together, not the rate value.
         *
         * @param ctx the router context
         * @return success rate as 0.0–1.0, or NaN if no build events
         * @since 0.9.70+
         */
        protected double getBuildSuccessRate(RouterContext ctx) {
            // The longest closed window, not the 60s one. A brief tunnel-build dip
            // (e.g. the 1-2 min window after a LeaseSet republish drops a dead
            // tunnel and rebuilds) must not read as sustained network failure
            // and shrink streaming windows globally. The three build-rate stats
            // are emitted in one call, so the success stat's own event count says
            // whether any build was measured in that window.
            RateStat rs = ctx.statManager().getRate("tunnel.buildSuccessRate");
            if (rs == null) return Double.NaN;
            for (long window : STAT_WINDOWS) {
                Rate rate = rs.getRate(window);
                if (rate == null || rate.getLastEventCount() == 0) continue;
                return buildSuccessFraction(rate.getAverageValue());
            }
            return Double.NaN;
        }

        /**
         * <p>Reclaim parked threads from a thread pool that is massively
         * under-utilized. Returns the new (shrunk) thread count when the pool
         * utilization is below {@code idleThreshold} and more than {@code min}
         * threads are allocated, otherwise {@code -1} (no change).
         * <p>Utilization is the ratio of threads actively doing work to the
         * total pool size. When this sits near zero for an extended window the
         * extra threads are just parked — there is no point keeping them around,
         * so we shed one (or two, when extremely idle) to track demand.
         *
         * @param utilization   current pool utilization (0.0–1.0), or NaN
         * @param current       current thread count
         * @param min           minimum thread count (floor)
         * @param idleThreshold utilization below which threads are reclaimed
         * @return shrunk count, or -1 if no change
         * @since 0.9.70+
         */
        protected static int reclaimIfIdle(double utilization, int current, int min, double idleThreshold) {
            if (Double.isNaN(utilization)) return -1;
            if (utilization >= idleThreshold) return -1;
            if (current <= min) return -1;
            // Massively idle (near zero) — shed two to converge faster;
            // moderately idle — shed one.
            int shrinkBy = utilization < idleThreshold * 0.25 ? 2 : 1;
            return Math.max(min, current - shrinkBy);
        }

        /** <p>Idle samples in a row required before a reclaim sheds a thread. */
        static final int IDLE_SAMPLES_TO_SHED = 2;

        /**
         * <p>Pure decision: whether an idle sample is enough to shed a thread.
         * <p>Pool utilization is a point-in-time occupancy reading - the number
         * of threads inside the loop when the pass happened to look. A pool that
         * clears a burst every few seconds reads zero at most samples, so one
         * idle sample cannot tell a parked pool from a busy one sampled between
         * two items. The first idle sample is noted; only a second consecutive
         * one sheds.
         *
         * @param priorIdleSamples idle samples already noted in a row
         * @return true when this sample may shed
         * @since 0.9.72+
         */
        static boolean idleShedDue(int priorIdleSamples) {
            return priorIdleSamples >= IDLE_SAMPLES_TO_SHED - 1;
        }

        /** <p>Idle samples seen in a row by this parameter, for the reclaim window. */
        private int _idleSamples;

        /**
         * <p>{@link #reclaimIfIdle} held over a two-sample window, so a single
         * idle reading cannot shed a thread. A non-idle reading clears the
         * window.
         *
         * @param utilization current pool utilization (0.0-1.0), or NaN
         * @param current current thread count
         * @param min minimum thread count (floor)
         * @param idleThreshold utilization below which threads are reclaimed
         * @return shrunk count, or -1 if no change this pass
         * @since 0.9.72+
         */
        protected int reclaimIfIdleWindowed(double utilization, int current, int min, double idleThreshold) {
            int reclaimed = reclaimIfIdle(utilization, current, min, idleThreshold);
            if (reclaimed < 0) {
                _idleSamples = 0;
                return -1;
            }
            if (!idleShedDue(_idleSamples)) {
                _idleSamples++;
                return -1;
            }
            _idleSamples = 0;
            return reclaimed;
        }

        /**
         * <p>Combines an idle-reclaim suggestion with what the demand signals ask
         * for. Demand outranks a reclaim, so a pool sampled between two work
         * items can still grow; two independent idle signals shed further than
         * either one alone.
         *
         * @param reclaimed the reclaim suggestion, or -1 when the pool is not idle
         * @param target the value the demand ladder asked for
         * @param current the runtime thread count
         * @return the thread count to apply
         * @since 0.9.72+
         */
        static int combineReclaim(int reclaimed, int target, int current) {
            if (reclaimed < 0)
                return target;
            return target > current ? Math.max(reclaimed, target) : Math.min(reclaimed, target);
        }

        /**
         * <p>Build timeout rate, percent of attempts, above which extra build
         * demand deepens the loss instead of covering it.
         */
        static final double DEMAND_TIMEOUT_RATE_PCT = 20;

        /**
         * <p>Pure decision: what a demand-side build parameter does while the
         * builds it asks for are timing out.
         * <p>A low build success rate reads as "not enough tunnels are being
         * built", so every demand knob - spare buffer, untested cap - walks up.
         * When the loss is timeouts, the attempts are not failing to start, they
         * are starting and not answering, and each extra one consumes a reply
         * window the next one would have needed. Measured on a live router: a
         * spare buffer of 8 and an untested cap of 8, both four times their
         * defaults, with 33 builds in flight and 40% of them timing out.
         * <p>While the timeout rate says that, the shipped default is the
         * ceiling: a value above it steps back down, a value at it holds, and a
         * value below it is left to the normal ladder.
         *
         * @param current the runtime value
         * @param factoryDefault the code-level default
         * @param step the parameter's own step
         * @param timeoutRatePct hourly build timeout rate, 0-100, NaN when it
         *                       recorded no events
         * @return the value to apply, or -1 when the ladder decides on its own
         * @since 0.9.72+
         */
        static int demandTimeoutTarget(int current, int factoryDefault, int step, double timeoutRatePct) {
            if (Double.isNaN(timeoutRatePct) || timeoutRatePct <= DEMAND_TIMEOUT_RATE_PCT)
                return -1;
            if (current > factoryDefault)
                return Math.max(factoryDefault, current - Math.max(1, step));
            return current == factoryDefault ? current : -1;
        }

        /**
         * <p>Fetch the total CoDel drop event count across all priority levels.
         * <p>CoDelPriorityBlockingQueue emits per-priority stats with names like
         * {@code codel.UDP-Sender.drop.0}, {@code codel.UDP-Sender.drop.100}, etc.
         * This method sums the event counts across all priorities.
         *
         * @param ctx      the router context
         * @param prefix   the stat prefix (e.g. "{@code codel.UDP-Sender.drop}")
         * @return the total drop event count, or NaN if no priorities have events
         * @since 0.9.70+
         */
        protected double getCoDelDropEventCount(RouterContext ctx, String prefix) {
            // CoDelPriorityBlockingQueue priorities: {0, 100, 200, 300, 400, 500}
            final int[] priorities = {0, 100, 200, 300, 400, 500};
            double total = 0;
            boolean found = false;
            for (int p : priorities) {
                RateStat rs = ctx.statManager().getRate(prefix + p);
                if (rs == null) continue;
                Rate rate = rs.getRate(STAT_PERIOD);
                if (rate == null || rate.getLastEventCount() == 0) continue;
                total += rate.getLastEventCount();
                found = true;
            }
            return found ? total : Double.NaN;
        }

        /**
         * <p>Fetch observed RTT, falling back to {@code udp.sendConfirmTime}
         * when the primary stat has no events (lightly loaded router).
         * <p>The primary stat is typically a streaming-specific metric
         * (e.g. {@code stream.lifetimeRTT}) which only fires when active
         * streaming connections exist. On a lightly loaded router, this
         * may be NaN. The fallback {@code udp.sendConfirmTime} is always
         * available when any UDP traffic is present.
         *
         * @param ctx         the router context
         * @param primaryStat the streaming-specific RTT stat name
         * @return the observed RTT in ms, or NaN if neither stat has events
         * @since 0.9.70+
         */
        protected double getObservedRTT(RouterContext ctx, String primaryStat) {
            double val = getAdditionalStat(ctx, primaryStat);
            if (!Double.isNaN(val)) return val;
            val = getAdditionalStatLong(ctx, primaryStat);
            if (!Double.isNaN(val)) return val;
            val = getAdditionalStatHourly(ctx, primaryStat);
            if (!Double.isNaN(val)) return val;
            return getAdditionalStat(ctx, "udp.sendConfirmTime");
        }

        /**
         * <p>NTCP reader pool utilization (0.0-1.0).
         * @param ctx router context supplying the NTCP transport to read
         * @return the reader utilization
         * @since 0.9.70+
         */
        protected double getReaderUtilization(RouterContext ctx) {
            Transport t = ctx.commSystem().getTransports().get(NTCPTransport.STYLE);
            return (t instanceof NTCPTransport) ? ((NTCPTransport) t).getReaderUtilization() : Double.NaN;
        }

        /**
         * <p>NTCP writer pool utilization (0.0-1.0).
         * @param ctx router context supplying the NTCP transport to read
         * @return the writer utilization
         * @since 0.9.70+
         */
        protected double getWriterUtilization(RouterContext ctx) {
            Transport t = ctx.commSystem().getTransports().get(NTCPTransport.STYLE);
            return (t instanceof NTCPTransport) ? ((NTCPTransport) t).getWriterUtilization() : Double.NaN;
        }

        /**
         * <p>NTCP send finisher pool utilization (0.0-1.0).
         * @param ctx router context supplying the NTCP transport to read
         * @return the send finisher utilization
         * @since 0.9.70+
         */
        protected double getSendFinisherUtilization(RouterContext ctx) {
            Transport t = ctx.commSystem().getTransports().get(NTCPTransport.STYLE);
            return (t instanceof NTCPTransport) ? ((NTCPTransport) t).getSendFinisherUtilization() : Double.NaN;
        }

        /**
         * <p>UDP packet handler pool utilization (0.0-1.0).
         * @param ctx router context supplying the UDP transport to read
         * @return the packet handler utilization
         * @since 0.9.70+
         */
        protected double getPacketHandlerUtilization(RouterContext ctx) {
            Transport t = ctx.commSystem().getTransports().get(UDPTransport.STYLE);
            return (t instanceof UDPTransport) ? ((UDPTransport) t).getPacketHandlerUtilization() : Double.NaN;
        }

        /**
         * <p>Tunnel pumper pool utilization (0.0-1.0).
         * @param ctx router context, unused here; the pumper pool is read statically
         * @return the pumper utilization
         * @since 0.9.70+
         */
        protected double getPumperUtilization(RouterContext ctx) {
            return TunnelDispatcher.getPumperUtilization();
        }

        /**
         * <p>The value in effect right now.
         * @return the runtime value
         */
        public int getCurrentValue() { return getRuntimeValue(); }

        /**
         * <p>Record history.
         *
         * @param observed the stat reading this value was judged against
         */
        protected void recordHistory(double observed) {
            if (_historyCount < MAX_HISTORY) {
                _valueHistory[_historyCount] = getRuntimeValue();
                _statHistory[_historyCount] = observed;
                _historyCount++;
            } else {
                System.arraycopy(_valueHistory, 1, _valueHistory, 0, MAX_HISTORY - 1);
                System.arraycopy(_statHistory, 1, _statHistory, 0, MAX_HISTORY - 1);
                _valueHistory[MAX_HISTORY - 1] = getRuntimeValue();
                _statHistory[MAX_HISTORY - 1] = observed;
            }
        }

        /** <p>Health score below which the tuner reverts its changes. */
        private static final double DEGRADED_THRESHOLD = 0.3;
        /** <p>True once the tuner has reverted to defaults. */
        private boolean _reverted;

        /**
         * <p>Whether the value left in autotune.config is applied on the first
         * tuning pass after a restart.
         * <p>
         * True for everything this router's own load drives: whatever it settled
         * on last session describes this machine, and starting from it avoids a
         * slow walk back up through the range. Overridden to false where remote
         * peers drive the measurement. A transit throttle raised by a flood of
         * transit requests describes the flood, not the router, and the flood is
         * not there at boot — so restoring it hands every later session the
         * loosest limit the worst session ever reached, with nothing left to
         * decay it. Those params start from the configured value instead, and the
         * measurements raise them again if the load is real.
         *
         * @return true if a persisted value is applied on the first pass
         * @since 0.9.72+
         */
        protected boolean restorePersistedValue() {
            return true;
        }

        /**
         * <p>Main tuning loop for this param. Called each tune cycle: every 5s
         * for transport thread pool params, every 15s for all others.
         * <p>Sequence:
         * <ol>
         *   <li>Read observed stat via {@link #getObservedStat}</li>
         *   <li>Record value/stat history for sparklines</li>
         *   <li>On the first pass only, apply the value left in autotune.config,
         *       unless {@link #restorePersistedValue()} says the param is
         *       peer-driven</li>
         *   <li>Skip if auto-tuning disabled or stat unavailable</li>
         *   <li>Auto-revert to default if system health &lt; 0.3</li>
         *   <li>Compute target via {@link #computeTarget}</li>
         *   <li>Apply health-based dampening (reduces step when degraded)</li>
         *   <li>Clamp to [min, max]</li>
         *   <li>Accelerate rollback when param diverges from default</li>
         *   <li>Call {@link #applyValue} and {@link #persistValue}</li>
         * </ol>
         *
         * @since 0.9.70+
         */
        public void update() {
            // Sample the pin before anything else can move the value, so a param
            // that never tunes - no stat events, auto-reverted - is still counted.
            notePinnedState();
            double observed = getObservedStat(_ctx);
            noteEvidence(observed);
            recordHistory(observed);
            // First tick: restore persisted value from autotune.config
            if (_firstTick) {
                _firstTick = false;
                int current = getRuntimeValue();
                if (_override >= 0) {
                    // The operator pinned this value, so it is applied whatever
                    // the param's restore policy is: that policy is about a value
                    // remote peers drove, not about one this router was told to
                    // hold.
                    if (_override != current) {
                        applyValue(_override);
                        persistValue(_ctx, _override);
                        if (_log.shouldInfo())
                            _log.info("Restoring the pinned value for " + _name +
                                      " -> Operator override" +
                                      "\n* Pinned: " + _override + " * Runtime: " + current);
                    }
                } else if (_initialValue != current) {
                    if (restorePersistedValue()) {
                        // The range is code-level and the persisted value is not:
                        // a bound raised in code makes last session's value out of
                        // range, and restoring it verbatim would put the collapsed
                        // limit in force ahead of every measurement this session
                        // has not taken yet.
                        int restored = clampRestoredValue(_initialValue, _min, _max);
                        if (restored != _initialValue && _log.shouldInfo()) {
                            _log.info("Restored value outside the range for " + _name +
                                      " -> Clamped to the parameter's bounds" +
                                      "\n* Persisted: " + _initialValue + " * Applied: " + restored +
                                      " * Bounds: " + _min + " to " + _max);
                        }
                        if (restored != current) {
                            if (_log.shouldInfo())
                                _log.info("Restoring persisted value " + restored + " for " + _name +
                                          " (current: " + current + ")");
                            applyValue(restored);
                            persistValue(_ctx, restored);
                        }
                    } else if (_log.shouldInfo()) {
                        _log.info("Not restoring " + _name + " from autotune.config" +
                                  " -> Remote peers drive it\n* Persisted: " + _initialValue +
                                  " * Runtime: " + current);
                    }
                }
            }
            if (!_autoTuning)
                return;
            if (Double.isNaN(observed) && !_cpuDriven) {
                unwindBlindEdge();
                return;
            }
            // Auto-revert to factory default when system is severely degraded
            if (autoRevertToDefault())
                return;
            _reverted = false;
            int target = computeTarget(observed);
            // Health-based dampening: reduce step size when degraded
            if (_health != null && _health.getScore() < 0.6)
                target = dampenTarget(target);
            target = clampTarget(target);
            applyTarget(target);
        }

        /**
         * <p>How many tuning cycles this parameter has read a real number from its
         * signal.
         * <p>Absence of data is not the same as a calm network, and the Tuner
         * cannot tell the two apart from one cycle: {@link #getObservedStat}
         * returns NaN when the stat name is not registered or when it registered
         * but recorded no events, and the cycle stops there. The parameter keeps
         * the value it started with, keeps reporting itself as tuned, and never
         * moves again. Measured on a live router, six parameters were tuned on
         * {@code jobQueue.loadRecoveryTime} while that stat recorded no events in
         * the current window - all six sat at a range bound - and four more read
         * {@code tunnel.throttleParticipatingReject}, a stat with three emit
         * sites that has recorded nothing since startup.
         */
        private int _evidenceCycles;

        /**
         * <p>Counts a cycle in which the signal produced a number.
         *
         * @param observed the value read from the signal, NaN when the stat is not
         *                 registered or recorded no events in its window
         */
        private void noteEvidence(double observed) {
            if (!Double.isNaN(observed))
                _evidenceCycles++;
        }

        /**
         * <p>How many cycles this parameter has had a number to tune on.
         *
         * @return cycles with a real signal value; 0 means the signal has never
         *         fired since this router started
         */
        int getEvidenceCycles() {
            return _evidenceCycles;
        }

        /**
         * <p>Whether StatManager knows the signal this parameter is tuned on. A name
         * that was never handed to {@code createRequiredRateStat} is a typo, or a
         * stat deleted while the rule that reads it stayed, and every read of it
         * is NaN forever - which is a different finding from a stat that exists
         * and simply has not fired yet.
         *
         * @return true when StatManager holds a rate under this parameter's signal
         *         name
         */
        boolean hasRegisteredSignal() {
            return _statName != null && _ctx.statManager().getRate(_statName) != null;
        }

        /**
         * <p>Which end of its range the runtime value sat at, one bit per cycle for the
         * last {@link Tuner#PINNED_WINDOW_CYCLES} cycles - bit 0 is the oldest cycle
         * still in the window. Zero means no cycle in the window was at that end.
         */
        private long _atMinHistory;
        /** <p>As {@link #_atMinHistory}, for cycles at the range ceiling. */
        private long _atMaxHistory;

        /**
         * <p>Count the cycles this parameter's runtime value has sat against one end
         * of its range.
         * <p>A hill-climber at a bound looks healthy from the outside: it keeps
         * evaluating its stat and keeps proposing a value, and only the range
         * refuses it. The operator override is excluded - an operator pinned that
         * value on purpose, and reporting it as stuck would bury the pins that
         * are not.
         */
        private void notePinnedState() {
            if (_override >= 0) {
                _atMinHistory = 0;
                _atMaxHistory = 0;
                return;
            }
            int bound = boundAt(getRuntimeValue(), _min, _max);
            _atMinHistory = (_atMinHistory << 1) | (bound < 0 ? 1L : 0L);
            _atMaxHistory = (_atMaxHistory << 1) | (bound > 0 ? 1L : 0L);
        }

        /**
         * <p>Which end of a range a value sits against.
         *
         * @param value the value to test
         * @param min the range floor
         * @param max the range ceiling
         * @return -1 at or below the floor, 1 at or above the ceiling, 0 inside
         */
        static int boundAt(int value, int min, int max) {
            if (value <= min)
                return -1;
            if (value >= max)
                return 1;
            return 0;
        }

        /**
         * <p>Pure decision: the value to leave a parameter with no signal at when it
         * sits against an end of its range.
         * <p>A bound is a measurement, and a session that read nothing all uptime
         * can neither confirm it nor give it up, so a bound stays in force long
         * after the conditions that earned it are gone. The code default is the
         * one value for which no measurement is needed - it is what the subsystem
         * was built to run on - so a blind parameter parked at a bound goes back
         * to it, clamped by {@link #revertTarget} when the range cannot hold it.
         * A blind parameter inside the band is left where it is: nothing here
         * argues against a value the band accepts.
         *
         * @param current the runtime value
         * @param factoryDefault the code-level default
         * @param min the range floor
         * @param max the range ceiling
         * @return the default clamped into the range, or current when it is not at
         *         a bound
         * @since 0.9.72+
         */
        static int blindEdgeTarget(int current, int factoryDefault, int min, int max) {
            return boundAt(current, min, max) == 0 ? current : revertTarget(factoryDefault, min, max);
        }

        /**
         * <p>Pure decision: the value to revert to when the code default may not fit
         * inside the range.
         * <p>A range is not fixed. It is recomputed from live conditions - the
         * bandwidth share a throttle is sized against, the ceiling another
         * parameter tuned to - so a default that sat inside the band when the
         * parameter was written can fall outside it later. On a measured live
         * router {@code i2p.streaming.maxRTO} carried a default of 8,000ms against
         * a range of 1,000-2,511, because the resend-delay parameter it is bounded
         * by had tuned itself down to 2,511. Writing the default anyway puts a value
         * the range forbids into the subsystem, and the next cycle's clamp pulls it
         * back: the revert and the clamp then fight on every cycle health stays
         * degraded, and the value oscillates instead of settling.
         *
         * @param factoryDefault the code-level default to revert to
         * @param min the range floor
         * @param max the range ceiling
         * @return the default when the range holds it, otherwise the bound nearest it
         * @since 0.9.72+
         */
        static int revertTarget(int factoryDefault, int min, int max) {
            return Math.max(min, Math.min(max, factoryDefault));
        }

        /**
         * <p>Pure decision: is a parameter pinned with nothing to tune on?
         * <p>A pin is only a tuning result if the parameter was reading something.
         * A parameter whose signal never produced a number is held by the NaN
         * check in {@link #update()}, not by its measurement, and widening its
         * range would change nothing. A parameter with no signal name of its own -
         * one driven by CPU load, say - is not in that group: it is not trying to
         * read anything.
         *
         * @param statName the signal the parameter is tuned on, null when it has
         *                 none
         * @param evidenceCycles cycles in which that signal produced a number
         * @return true when the parameter has a signal and has never read it
         * @since 0.9.72+
         */
        static boolean pinnedWithoutSignal(String statName, int evidenceCycles) {
            return statName != null && !statName.isEmpty() && evidenceCycles == 0;
        }

        /**
         * <p>Pure decision: has this parameter spent enough of its recent cycles against
         * one end of its range to count as settled there?
         * <p>A window, not a streak. A param at a bound does not sit motionless - it
         * keeps proposing a value past the bound and the clamp puts it back - but a
         * param whose stat moves can spend a cycle or two inside its range every few
         * cycles and be at the bound again after that. Requiring an unbroken streak was
         * what kept this report silent for 7h30m on a live router while 76 of 145
         * parameters sat at a range bound.
         *
         * @param atMinHistory one bit per cycle for the window, set for a cycle at the
         *                     range floor
         * @param atMaxHistory one bit per cycle for the window, set for a cycle at the
         *                     range ceiling
         * @param required how many cycles in the window must be at one end
         * @return true when either end clears the requirement
         * @since 0.9.72+
         */
        static boolean pinnedInWindow(long atMinHistory, long atMaxHistory, int required) {
            return Math.max(Long.bitCount(atMinHistory), Long.bitCount(atMaxHistory)) >= required;
        }

        /**
         * <p>Pure decision: which end of the range the window is mostly spent at. A param
         * that visits both ends is reported at whichever it visits more, because the
         * report's whole purpose is to say which bound to widen.
         *
         * @param atMinHistory one bit per cycle for the window, set for a cycle at the
         *                     range floor
         * @param atMaxHistory one bit per cycle for the window, set for a cycle at the
         *                     range ceiling
         * @return -1 when the floor dominates, 1 when the ceiling does, 0 when the
         *         window holds no pinned cycle at all
         * @since 0.9.72+
         */
        static int dominantBound(long atMinHistory, long atMaxHistory) {
            int atMin = Long.bitCount(atMinHistory);
            int atMax = Long.bitCount(atMaxHistory);
            if (atMin == 0 && atMax == 0)
                return 0;
            return atMin >= atMax ? -1 : 1;
        }

        /**
         * <p>How many of its recent cycles this parameter spent against one end of its
         * range.
         *
         * @return the pinned cycle count within the last
         *         {@link Tuner#PINNED_WINDOW_CYCLES} cycles, 0 while the value stays
         *         inside its range
         */
        int getPinnedCycles() {
            return Math.max(Long.bitCount(_atMinHistory), Long.bitCount(_atMaxHistory));
        }

        /**
         * <p>Which bound {@link #getPinnedCycles()} is counting - whichever end of the
         * range the window is mostly spent at.
         *
         * @return -1 at the range floor, 1 at the range ceiling, 0 inside the range
         */
        int getPinnedBound() {
            return dominantBound(_atMinHistory, _atMaxHistory);
        }

        /**
         * <p>Release a parameter that has had no signal at all and is parked
         * against an end of its range.
         * <p>The NaN check in {@link #update()} holds such a parameter still,
         * which is right for a value the last session earned and wrong for a
         * range bound: the bound was earned by measurements this session cannot
         * see, and nothing here can confirm or release it, so it stays in force
         * for the whole uptime. Going back to {@link #_factoryDefault} ends it,
         * and the value is persisted so the next start does not re-park it.
         */
        private void unwindBlindEdge() {
            if (_evidenceCycles > 0 || _reverted || _override >= 0)
                return;
            Router r = _ctx.router();
            if (r == null || !blindScanDue(r.getUptime(), BLIND_GRACE_MS))
                return;
            int current = getRuntimeValue();
            int target = blindEdgeTarget(current, _factoryDefault, _min, _max);
            if (target == current)
                return;
            applyValue(target);
            persistValue(_ctx, target);
            if (_log.shouldInfo())
                _log.info("Releasing " + _name + " from its range bound -> No signal since startup" +
                          "\n* Bound: " + current + " * Applied: " + target +
                          " * Default: " + _factoryDefault +
                          " * Range: " + _min + " to " + _max);
        }

        /**
         * <p>Auto-revert to the factory default when system health is severely degraded.
         * <p>Uses {@link #_factoryDefault}, the code-level default captured at
         * construction time, rather than {@link #_defaultValue} which may have
         * been overwritten by stale persisted values from {@link #refreshDefault}.
         * The reverted value is persisted to autotune.config so that
         * {@link #refreshDefault} will not undo it on subsequent cycles.
         *
         * @return true if system health is degraded and revert was attempted
         * @since 0.9.70+
         */
        private boolean autoRevertToDefault() {
            if (_health != null && _health.getScore() < DEGRADED_THRESHOLD) {
                int current = getRuntimeValue();
                int target = revertTarget(_factoryDefault, _min, _max);
                if (current != target && !_reverted) {
                    if (_log.shouldInfo()) {
                        if (target != _factoryDefault) {
                            _log.info("Auto-reverting " + _name + " from " + current + " to " + target +
                                      " -> Factory default outside the range" +
                                      "\n* Default: " + _factoryDefault +
                                      " * Bounds: " + _min + " to " + _max +
                                      " * Health: " + _health.getScore());
                        } else {
                            _log.info("Auto-reverting " + _name + " from " + current +
                                      " to factory default " + _factoryDefault +
                                      " (health: " + _health.getScore() + ")");
                        }
                    }
                    applyValue(target);
                    persistValue(_ctx, target);
                    _reverted = true;
                }
                return true;
            }
            return false;
        }

        /**
         * <p>Reset this param to its factory default and persist it, regardless of
         * the current system health.
         * <p>Used by the cross-parameter invariant check: an inverted pair is a
         * defect in the tuning state itself, not a symptom of a degraded router,
         * so it is repaired immediately instead of waiting for the health score
         * to drop below {@link #DEGRADED_THRESHOLD}. Persisting the default also
         * overwrites the poisoned value in autotune.config, so the same inversion
         * cannot simply be reloaded on the next restart.
         *
         * @param why short capitalized clause naming the reason, logged after an arrow
         * @since 0.9.72+
         */
        void resetToFactoryDefault(String why) {
            int current = getRuntimeValue();
            int target = revertTarget(_factoryDefault, _min, _max);
            if (current == target)
                return;
            if (_log.shouldWarn()) {
                if (target != _factoryDefault) {
                    _log.warn("Reset " + _name + " from " + current + " to " + target + " -> " + why +
                              "\n* Factory default outside the range" +
                              " * Default: " + _factoryDefault +
                              " * Bounds: " + _min + " to " + _max);
                } else {
                    _log.warn("Reset " + _name + " from " + current + " to factory default " +
                              _factoryDefault + " -> " + why);
                }
            }
            applyValue(target);
            persistValue(_ctx, target);
            _reverted = false;
            _lastAppliedTarget = 0;
            _noEffectReported = false;
        }

        /**
         * <p>Dampen the computed target: reduce step size when system is degraded.
         *
         * @param target the target proposed by the param's feedback logic
         * @return the target moved toward current by the fraction the health score
         *         allows, and at least one step toward target whenever the two differ
         */
        private int dampenTarget(int target) {
            int current = getRuntimeValue();
            int rawDelta = target - current;
            // scale delta by health: at health=0.3 → 0% of delta, at health=0.6 → 100%
            int dampened = current + (int)(rawDelta * ((_health.getScore() - DEGRADED_THRESHOLD) / 0.3));
            // clamp to at least 1 step toward target
            if (dampened == current && target != current)
                dampened = current + (rawDelta > 0 ? Math.min(_step, rawDelta) : Math.max(-_step, rawDelta));
            return dampened;
        }

        /** <p>Whether the clamp warning was already emitted for this target. */
        private boolean _clampWarned;

        /**
         * <p>Lower bound on this param's target derived from an observed round-trip
         * time, for params that configure a timeout which must stay above the RTT
         * it is guarding.
         * <p>A param's own {@code [min, max]} range says nothing about the RTT of
         * the path it applies to, so a hill-climber reacting to a transient can
         * park a retransmit ceiling below one RTT — every packet then resends
         * before its ACK can return, and the resulting retransmit pressure is the
         * very signal that pushed the value down. Overriding this with an
         * RTT-derived floor breaks that loop; the default 0 means "no RTT
         * relationship, the range governs alone".
         *
         * @param ctx the router context to read the RTT stat from
         * @return the floor in ms, 0 when this param has no RTT-derived floor
         * @see #rttFloorMs(double, double)
         * @since 0.9.72+
         */
        protected int rttFloor(RouterContext ctx) {
            return 0;
        }

        /**
         * <p>Hard clamp the target to [min, max] before comparison.
         *
         * @param target the proposed target, possibly outside the param's range
         * @return the target limited to [_min, _max], raised to {@link #rttFloor},
         *         then held inside any pair this param is registered in
         */
        private int clampTarget(int target) {
            // Hard clamp to [min, max] BEFORE comparison — prevents stale persisted values
            // from exceeding caps after code changes, even when computeTarget() returns
            // unclamped current or dampening pushes target outside range
            int unclamped = target;
            target = Math.max(_min, Math.min(_max, target));
            // Only warn on a clamp that actually moved the value. The target often
            // lands inside [min, max] but within a step of the current value, where
            // computeTarget returns current unchanged; warning there reported a
            // clamp that never happened, which for the worst offender was 249
            // identical lines an hour.
            // The runtime read is only needed to tell a real clamp from a deadband
            // no-op, so it is deferred until the value was actually clamped.
            if (unclamped != target && target != getRuntimeValue()) {
                // A static out-of-range config would otherwise repeat
                // this every cycle; warn once per target, then debug.
                if (!_clampWarned && _log.shouldWarn()) {
                    _clampWarned = true;
                    _log.warn("Clamped target " + unclamped + " to " + target +
                              " for " + _name + " (range " + _min + '-' + _max + ')');
                } else if (_log.shouldDebug()) {
                    _log.debug("Clamped target " + unclamped + " to " + target +
                               " for " + _name);
                }
            }
            // Raise to the RTT-derived floor last, so a param whose range allows a
            // sub-RTT value still cannot be tuned below the RTT it guards. Capped at
            // _max so the floor can never push the value outside the param's range.
            int floor = Math.min(rttFloor(_ctx), _max);
            if (floor > target) {
                if (_log.shouldDebug() && floor != getRuntimeValue())
                    _log.debug("Raised target " + target + " to RTT floor " + floor +
                               " for " + _name);
                target = floor;
            }
            // The pair ordering is the last word, so a target can never be the one
            // that inverts a pair.
            return clampPairs(target);
        }

        /** <p>Params this one may not exceed, from {@link #ORDER_INVARIANTS}. */
        private List<BaseParam> _ceilings;

        /** <p>Params this one may not fall below, from {@link #ORDER_INVARIANTS}. */
        private List<BaseParam> _floors;

        /**
         * <p>Pair this param against a member it must stay at or below.
         *
         * @param upper the paired param, whose runtime value is the ceiling
         * @since 0.9.72+
         */
        void addCeiling(BaseParam upper) {
            if (_ceilings == null)
                _ceilings = new ArrayList<BaseParam>(2);
            _ceilings.add(upper);
        }

        /**
         * <p>Pair this param against a member it must stay at or above.
         *
         * @param lower the paired param, whose runtime value is the floor
         * @since 0.9.72+
         */
        void addFloor(BaseParam lower) {
            if (_floors == null)
                _floors = new ArrayList<BaseParam>(2);
            _floors.add(lower);
        }

        /**
         * <p>Keep a target on the correct side of every paired param.
         * <p>The partner's runtime value is already range-clamped and RTT-floored
         * by its own cycle, so ordering against it cannot push this param below
         * the RTT it guards — in the streaming trio the ceiling's RTT floor is
         * 1.5 x RTT and the floor's is 1.0 x RTT, so the ceiling can never be
         * driven under the floor's own floor.
         *
         * @param target the target after the range and RTT clamps
         * @return the target, held inside its pair
         */
        private int clampPairs(int target) {
            int rv = target;
            if (_ceilings != null)
                for (BaseParam upper : _ceilings)
                    rv = clampCeiling(rv, upper.getRuntimeValue());
            if (_floors != null)
                for (BaseParam lower : _floors)
                    rv = clampFloor(rv, lower.getRuntimeValue());
            if (rv != target && _log.shouldDebug())
                _log.debug("Held target " + target + " to " + rv + " for " + _name);
            return rv;
        }

        /**
         * <p>Why the current target was chosen, for the change line. Optional.
         *
         * <p>Returned as a short clause appended after an arrow, so the line reads as
         * event then cause. It is asked only on a cycle that actually moves the value,
         * which is what keeps a diagnostic like this from becoming a per-cycle dump
         * while still tracing every decision that had an effect.
         *
         * @return the reason, or null when the param has nothing to report
         * @since 0.9.71+
         */
        protected String decisionReason() {
            return null;
        }

        /**
         * <p>Apply the target value, accelerating rollback when diverged from default.
         *
         * @param target the value to move the param to, already clamped to its range
         */
        private void applyTarget(int target) {
            // Fast rollback: when current has diverged from _defaultValue and the stat
            // has moved against the divergence, snap back faster (2x step)
            int current = getRuntimeValue();
            if (target == current) {
                // Converged. Forget any ineffective-apply state so a genuinely new
                // move later is reported again.
                _lastAppliedTarget = 0;
                _noEffectReported = false;
                _lastMoveDir = 0;
                _reversalCycles = 0;
                return;
            }
            boolean divergedUp = current > _defaultValue;
            boolean divergedDown = current < _defaultValue;
            boolean statMovedAgainst = (divergedUp && target < current) ||
                                       (divergedDown && target > current);
            boolean recovery = statMovedAgainst && Math.abs(target - current) > _step;
            if (recovery) {
                // accelerate rollback: 2x step in the revert direction
                int fastStep = _step * 2;
                if (target < current)
                    target = Math.max(target, current - fastStep);
                else
                    target = Math.min(target, current + fastStep);
            }
            boolean undoes = undoesMove(current, target, _preMoveValue);
            long cycleMs = cycleLengthMs();
            int needed = confirmCycles(undoes ? UNDO_CONFIRM_MS : REVERSAL_CONFIRM_MS, cycleMs);
            target = confirmReversal(current, target, _lastMoveDir, _reversalCycles, recovery,
                                     undoes, cycleMs);
            if (target == current) {
                // Held. Count the cycle so a reversal that persists still lands, and
                // say nothing: a move that was not made has no reason line to report.
                _reversalCycles++;
                if (_log.shouldDebug()) {
                    _log.debug("Held the reversal for " + _name + " -> Asked for " + target +
                               " again, pass " + (_reversalCycles + 1) + " of " + needed +
                               (undoes ? "\n* Retraces the last move" : ""));
                }
                return;
            }
            // Remember what this move walked away from, so the next pass can tell a
            // move that walks it back from one that goes somewhere new.
            _preMoveValue = current;
            _lastMoveDir = target > current ? 1 : -1;
            _reversalCycles = 0;
            noteSignalWindowReuse();
            // Retrying a target that already failed to take effect is not tuning:
            // it emits the same log line every cycle while the value never moves.
            boolean repeatingNoEffect = target == _lastAppliedTarget;
            String reason = decisionReason();
            if (_log.shouldInfo() && !repeatingNoEffect) {
                if (reason != null) {
                    _log.info("Changing " + _name + " from " + current + " to " + target +
                              " (default: " + _defaultValue + ") -> " + reason);
                } else {
                    _log.info("Changing " + _name + " from " + current + " to " + target +
                              " (default: " + _defaultValue + ")");
                }
            }
            applyValue(target);
            persistValue(_ctx, target);
            if (getRuntimeValue() == current) {
                _lastAppliedTarget = target;
                if (!_noEffectReported) {
                    _noEffectReported = true;
                    // One line. The third line used to promise that repeats would
                    // not be logged, which is a fact about the logging, not about
                    // the failure.
                    _log.warn("Target " + target + " for " + _name + " did not take effect"
                              + " -> Runtime still reports " + current);
                }
            } else {
                _lastAppliedTarget = 0;
                _noEffectReported = false;
            }
        }

        /**
         * <p>Record the cycle this parameter runs on.
         *
         * @param cycleMs the interval between this parameter's tuning passes, in ms
         */
        void setCycleMs(long cycleMs) {
            _cycleMs = cycleMs;
        }

        /**
         * <p>How often this parameter is retuned.
         *
         * @return the tuning cycle in ms, {@link Tuner#FAST_CYCLE_MS} for a parameter
         *         on the fast set and {@link Tuner#SLOW_CYCLE_MS} for every other one
         * @since 0.9.72+
         */
        long cycleLengthMs() {
            return _cycleMs;
        }

        /**
         * <p>Counts a step taken on a stat window this parameter had already acted
         * on.
         * <p>The shortest bucket a rule reads is a minute, so one closed window is
         * what a step should cost. A step taken before the window closes is taken on a
         * reading this parameter already used: on a live router every 1-minute
         * window was consumed about four times, which is how a range of a handful
         * of steps saturates inside a minute and stays there. This counts those
         * steps and changes nothing else - a pacing constant is a decision, and
         * the count is what makes it an informed one.
         */
        private void noteSignalWindowReuse() {
            double stamp = getStatPeriodStamp(_ctx, _statName);
            if (!signalIsFresh(stamp, _lastMoveStamp))
                _windowReuse++;
            _lastMoveStamp = stamp;
        }

        /**
         * <p>How many steps this parameter has taken on a window it had already read.
         *
         * @return the reuse count since this router started, 0 while every step has
         *         followed a closed window
         */
        int getSignalWindowReuse() {
            return _windowReuse;
        }

        /**
         * <p>How many of this parameter's most recent moves left its own stat where
         * it was - the count behind the dead-lever tally in the pinned row.
         *
         * @return the unanswered moves, 0 when the last move was answered
         * @since 0.9.72+
         */
        int getDeadLeverMoves() {
            return deadLeverMoves(_valueHistory, _statHistory, _historyCount);
        }

        /**
         * <p>Move from current toward target, but at most one step per cycle.
         * Used by computeTarget() implementations to prevent large jumps.
         *
         * @param current the current runtime value
         * @param target  the desired target value
         * @param step    the maximum change per cycle
         * @return current moved by at most step toward target; the value is
         *         computed and returned, not applied
         * @since 0.9.70+
         */
        protected static int clamp(int current, int target, int step) {
            if (step <= 0) {return current;}
            if (target > current)
                return Math.min(target, current + step);
            else if (target < current)
                return Math.max(target, current - step);
            return current;
        }
    }

    /** <p>Methods whose reflective call has already been reported, keyed class#name. */
    private static final Set<String> _reflectorFailures =
        new java.util.concurrent.ConcurrentHashMap<String, Boolean>().keySet(true);

    /**
     * <p>Find a static method reflectively and make it callable.
     *
     * <p>Two properties of the targets break the obvious lookup, and both fail
     * quietly. The member may be package-private, which {@link Class#getMethod}
     * does not see at all, and it may sit on a package-private class, which makes
     * even a public member throw IllegalAccessException at invoke time. Streaming's
     * {@code ConnectionOptions} and {@code Connection} are non-public classes with
     * public static members, so a getMethod-based call site took the first branch
     * and a bare invoke took the second: either way the param tuned nothing while
     * its getter handed back a fallback that looked like a live reading.
     *
     * <p>Superclasses are walked because the members are not all declared on the
     * class named at the call site.
     *
     * @param c the class to search
     * @param name the static method name
     * @param args the parameter types, empty for a getter
     * @return the method, already made accessible
     * @throws NoSuchMethodException if no class in the hierarchy declares it
     * @since 0.9.72+
     */
    static Method findStaticMethod(Class<?> c, String name, Class<?>... args)
                                                            throws NoSuchMethodException {
        // The call sites guard this, so a null class is a programming error reaching
        // here, not a runtime state: say so in the exception rather than throwing an
        // NullPointerException out of the failure path below.
        if (c == null)
            throw new NoSuchMethodException("(class not loaded)." + name);
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, args);
                // setAccessible rather than trySetAccessible: the source level is 8.
                // If the boundary cannot be crossed the exception reaches the call
                // site's Throwable handler, which reports it once.
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                // keep walking
            }
        }
        throw new NoSuchMethodException(c.getName() + '.' + name);
    }

    /**
     * <p>Report a reflective failure once per method.
     *
     * <p>A getter returning its sentinel is indistinguishable from "unknown" at the
     * call site, where it becomes a plausible-looking fallback, so a swallowed
     * exception here reads downstream as a healthy runtime reading.
     *
     * @param c the class the call was made against
     * @param name the method that failed
     * @param t what went wrong
     * @since 0.9.72+
     */
    static void reportReflectorFailure(Class<?> c, String name, Throwable t) {
        if (!shouldReportReflectorFailure(c, name))
            return;
        try {
            // Resolved lazily and only on the failure path: holding a Log in a
            // static field would pull the log manager in at class-load time.
            String key = reflectorFailureKey(c, name);
            I2PAppContext.getGlobalContext().logManager().getLog(Tuner.class)
                .warn("Auto-tuning call " + key + " failed -> Disabled for this param"
                      + "\n* Any param it backs cannot be auto-tuned", t);
        } catch (Throwable t2) {
            // Reporting must not cost the caller its fallback. An unreachable param
            // stays untuned, which is a degraded but working router; a logger that
            // cannot be resolved here would instead throw out of the tuning cycle
            // from inside the handler that was meant to contain the failure.
        }
    }

    /**
     * <p>The identity a reflective failure is deduplicated by.
     *
     * @param c the class the call was made against, null when it is not loaded
     * @param name the static method that failed
     * @return the dedup key for that class and method
     * @since 0.9.72+
     */
    static String reflectorFailureKey(Class<?> c, String name) {
        return c != null ? c.getName() + '#' + name : name;
    }

    /**
     * <p>Whether a reflective failure has not been reported yet, claiming the one
     * report it is owed.
     *
     * <p>Every method the tuner calls through reflection is reported the first time
     * it fails and never again, because the call site cannot tell a sentinel apart
     * from a reading: silence after the first failure is what let a whole set of
     * streaming params tune nothing while their getters reported plausible values.
     *
     * @param c the class the call was made against, null when it is not loaded
     * @param name the static method that failed
     * @return true the first time this class and method pair fails, false afterwards
     * @since 0.9.72+
     */
    static boolean shouldReportReflectorFailure(Class<?> c, String name) {
        return _reflectorFailures.add(reflectorFailureKey(c, name));
    }

    /**
     * <p>Invoke a static int getter, or return {@code fallback} if it cannot be reached.
     *
     * @param c the class to call, null when it is not loaded yet
     * @param name the static method name
     * @param fallback the value to return when the call is unavailable
     * @return the value read, or fallback
     * @since 0.9.72+
     */
    static int callStaticInt(Class<?> c, String name, int fallback) {
        if (c == null) return fallback;
        try {
            Object rv = findStaticMethod(c, name).invoke(null);
            return rv instanceof Integer ? (Integer) rv : fallback;
        } catch (Throwable t) {
            reportReflectorFailure(c, name, t);
            return fallback;
        }
    }

    /**
     * <p>Invoke a static int setter, reporting a call that cannot be made.
     *
     * @param c the class to call, null when it is not loaded yet
     * @param name the static method name
     * @param value the value to hand over
     * @since 0.9.72+
     */
    static void callStaticSetInt(Class<?> c, String name, int value) {
        if (c == null) return;
        try {
            findStaticMethod(c, name, int.class).invoke(null, value);
        } catch (Throwable t) {
            reportReflectorFailure(c, name, t);
        }
    }

    /**
     * <p>Invoke a static double getter, or return {@code fallback} if it cannot be reached.
     *
     * @param c the class to call, null when it is not loaded yet
     * @param name the static method name
     * @param fallback the value to return when the call is unavailable
     * @return the value read, or fallback
     * @since 0.9.72+
     */
    static double callStaticDouble(Class<?> c, String name, double fallback) {
        if (c == null) return fallback;
        try {
            Object rv = findStaticMethod(c, name).invoke(null);
            return rv instanceof Double ? (Double) rv : fallback;
        } catch (Throwable t) {
            reportReflectorFailure(c, name, t);
            return fallback;
        }
    }

    /**
     * <p>Invoke a static long getter, or return {@code fallback} if it cannot be reached.
     *
     * @param c the class to call, null when it is not loaded yet
     * @param name the static method name
     * @param fallback the value to return when the call is unavailable
     * @return the value read, or fallback
     * @since 0.9.72+
     */
    static long callStaticLong(Class<?> c, String name, long fallback) {
        if (c == null) return fallback;
        try {
            Object rv = findStaticMethod(c, name).invoke(null);
            return rv instanceof Long ? (Long) rv : fallback;
        } catch (Throwable t) {
            reportReflectorFailure(c, name, t);
            return fallback;
        }
    }

    /**
     * <p>Invoke a static long setter, reporting a call that cannot be made.
     *
     * @param c the class to call, null when it is not loaded yet
     * @param name the static method name
     * @param value the value to hand over
     * @since 0.9.72+
     */
    static void callStaticSetLong(Class<?> c, String name, long value) {
        if (c == null) return;
        try {
            findStaticMethod(c, name, long.class).invoke(null, value);
        } catch (Throwable t) {
            reportReflectorFailure(c, name, t);
        }
    }

    /**
     * <p>The class each reflectively-tuned static is declared on, keyed by method name.
     *
     * <p>Streaming and i2ptunnel are not on the router's compile classpath, so the
     * tuner reaches their statics by name. Choosing the class at the call site is
     * what broke: three params named a real method on the wrong class, the lookup
     * failed, the failure was swallowed, and the param tuned nothing while its
     * getter handed back a fallback that read like a live value. The class is
     * declared once here instead, and TunerReflectorTargetTest pins every entry
     * against the classes as they are actually compiled.
     *
     * @since 0.9.72+
     */
    private static final Map<String, String> _reflectorTargets = new HashMap<String, String>(96);

    /**
     * <p>Record the class that declares a group of reflectively-called statics.
     *
     * @param cls the declaring class, by name, so no module need be on the classpath
     * @param names the static method names the tuner calls on it
     * @since 0.9.72+
     */
    private static void bindReflectorTargets(String cls, String... names) {
        for (String name : names)
            _reflectorTargets.put(name, cls);
    }

    static {
        bindReflectorTargets("net.i2p.client.streaming.impl.I2PSocketManagerFull",
                             "getDefaultInactivityTimeout", "getDefaultInitialAckDelay",
                             "getDefaultPassiveFlushDelay", "getInitialRTO", "getInitialWindowSize",
                             "getInboundSynRateCap", "getMaxInboundBuffer", "getMaxMaxConcurrentStreams",
                             "getMaxStreamsOverride", "getMaxSYNQueueSize",
                             "getReceiveWorkerThreads", "resizeReceiveWorkers",
                             "getAcceptWorkerThreads",
                             "setDefaultInactivityTimeout", "setDefaultInitialAckDelay",
                             "setDefaultPassiveFlushDelay", "setInitialRTO", "setInitialWindowSize",
                             "setInboundSynRateCap", "setMaxInboundBuffer", "setMaxStreamsOverride",
                             "setMaxSYNQueueSize", "setAcceptWorkerThreads");

        bindReflectorTargets("net.i2p.client.streaming.impl.ConnectionOptions",
                             "getDefaultCongestionAvoidanceGrowthRateFactorStatic",
                             "getDefaultResendDelayStatic",
                             "getDefaultSlowStartGrowthRateFactorStatic",
                             "getImmediateAckDelayStatic", "getMaxResendDelayStatic",
                             "getMaxRTOStatic", "getMaxRttStatic", "getMaxSlowStartWindowStatic",
                             "getMinPacingRateKBps", "getMinResendDelayStatic", "getRTOMultiplier",
                             "setDefaultCongestionAvoidanceGrowthRateFactor",
                             "setDefaultResendDelay", "setDefaultSlowStartGrowthRateFactor",
                             "setImmediateAckDelay", "setMaxResendDelay", "setMaxRTO", "setMaxRtt",
                             "setMaxSlowStartWindow", "setMinPacingRateKBps", "setMinResendDelay",
                             "setRTOMultiplier");

        bindReflectorTargets("net.i2p.client.streaming.impl.Connection",
                             "getConnectTimeoutMultiplier", "getGlobalMaxWindowSize",
                             "getMaxRetransmissionsStatic", "getMaxSynResendsStatic",
                             "setConnectTimeoutMultiplier", "setGlobalMaxWindowSize",
                             "setMaxRetransmissions", "setMaxSynResends");

        bindReflectorTargets("net.i2p.client.streaming.impl.SimpleBandwidthEstimator",
                             "setDecayFactor");

        bindReflectorTargets("net.i2p.i2ptunnel.TunnelControllerGroup",
                             "getClientDefaultMaxConnections", "getClientRunnerMax",
                             "getIOMaxPoolUtilization", "getIOPoolCount",
                             "getIOStallTimeoutMs", "getIOSumPoolMaxima",
                             "getIOTransferActiveCount",
                             "getIOTransferThreads", "getLiveServerHandlerActiveCount",
                             "getLiveServerHandlerQueueDepth", "getServerBacklogQueueCapacity",
                             "getServerHandlerPoolCount", "getServerHandlerThreads",
                             "getServerThreadsPerTunnel",
                             "getSocketConnectTimeout", "getStallEventCount",
                             "setClientDefaultMaxConnections", "setClientRunnerMax",
                             "setIOStallTimeoutMs", "setIOTransferThreads",
                             "setServerBacklogQueueCapacity", "setServerHandlerThreads",
                             "setServerThreadsPerTunnel", "setSocketConnectTimeout");
    }

    /**
     * <p>The target table, for the test that pins it against the compiled classes.
     *
     * @return an unmodifiable view of method name to declaring class name
     * @since 0.9.72+
     */
    static Map<String, String> reflectorTargets() {
        return Collections.unmodifiableMap(_reflectorTargets);
    }

    /** <p>Classes named by {@link #_reflectorTargets}, loaded on first use. */
    private static final Map<String, Class<?>> _reflectorClasses =
        new java.util.concurrent.ConcurrentHashMap<String, Class<?>>(8);

    /**
     * <p>The class a reflectively-called static is declared on, loaded on demand.
     *
     * <p>A name missing from {@link #_reflectorTargets} is reported the way a failed
     * lookup is, because the call site cannot tell it apart from a module that is
     * simply not installed, and an unbound name tunes nothing.
     *
     * @param name the static method name a reflector is about to call
     * @return the declaring class, or null if the name is unbound or its module is
     *         not installed
     * @since 0.9.72+
     */
    static Class<?> reflectorTargetClass(String name) {
        String className = _reflectorTargets.get(name);
        if (className == null) {
            reportReflectorFailure(null, name,
                                   new NoSuchMethodException("(no target bound for) " + name));
            return null;
        }
        Class<?> c = _reflectorClasses.get(className);
        if (c != null)
            return c;
        try {
            c = Class.forName(className);
        } catch (ClassNotFoundException e) {
            // The module is not installed - the ordinary case, and silent by design.
            return null;
        } catch (Throwable t) {
            reportReflectorFailure(null, name, t);
            return null;
        }
        _reflectorClasses.put(className, c);
        return c;
    }

    /**
     * <p>The piggyback-ACK wait the streaming module ships, in ms, and the value the
     * Tuner treats as this parameter's factory default. The framework heals the
     * persisted default to it and force-applies it on the first tick, so a literal
     * here that disagrees with the module replaces a delay the module chose
     * deliberately — streaming picked 500 ms as a delayed-ACK window for I2P's
     * high-latency paths, and a floor-valued literal here pinned every install to
     * a quarter of it.
     *
     * @return the initial ACK delay in ms, matching
     *         {@code ConnectionOptions.getDefaultInitialAckDelay()}
     * @since 0.9.72+
     */
    static int streamingInitialAckDelayDefault() {
        return 500;
    }

    /**
     * <p>The Nagle flush delay the streaming module ships, in ms, and the value the
     * Tuner treats as this parameter's factory default. Machine-scaled, so a slow
     * box batches longer than a fast one.
     *
     * @return the passive flush delay in ms, matching
     *         {@code MessageOutputStream.getDefaultPassiveFlushDelay()}
     * @since 0.9.72+
     */
    static int streamingPassiveFlushDelayDefault() {
        return SystemVersion.isSlow() ? 200 : 100;
    }

    /**
     * <p>The window-ceiling floor the streaming module ships, in messages, and the
     * value the Tuner treats as this parameter's factory default. Machine-scaled,
     * and it is also the recovery floor's anchor - computeStreamingMaxWindowTarget()
     * will not shrink a ceiling below half this number - so the pair of values is
     * how much unacknowledged data a stream may hold on the worst path this router
     * measures. A measured live router ran 89 KB/s at a 1.5s streaming RTT, a
     * bandwidth-delay product of 8 messages, and its streams still reached a
     * 629-message window, so this ceiling, not the loss signals, is what kept the
     * pipe open: 10 MB sat in tunnel queues that drain in tens of seconds, and the
     * sends that overflowed came back as best-effort failures to be retransmitted.
     * i2pd caps a stream at 512 messages.
     *
     * @return the global window ceiling in messages, matching
     *         {@code Connection.MAX_WINDOW_SIZE_DEFAULT}
     * @since 0.9.72+
     */
    static int streamingMaxWindowSizeDefault() {
        return SystemVersion.isSlow() ? 512 : 1024;
    }

    /**
     * <p>Lowest initial congestion window the Tuner will set, in messages.
     * <p>Declared here and used as the parameter's floor so a test can hold it
     * against the value streaming ships and the band its setter accepts: a floor
     * above the shipped default means the hill-climber can never travel down to
     * the measured path, and a floor outside the setter's band means every shrink
     * it proposes is rewritten on the way in.
     *
     * @return the floor in messages, 16 - the measured bandwidth-delay product of
     *         a live router's path (89 KB/s at a 1.5s RTT) with headroom
     * @since 0.9.72+
     */
    static int initialWindowSizeMin() {
        return 16;
    }

    /**
     * <p>Lowest window ceiling the Tuner will set, in messages.
     *
     * @return the floor in messages, 64 - eight times the measured bandwidth-delay
     *         product, and the only value at which a shrink is reachable at all
     * @since 0.9.72+
     */
    static int maxWindowSizeMin() {
        return 64;
    }

    /**
     * <p>Reflection helper for the streaming module's tuned statics.
     * <p>Streaming depends on router, not vice versa, so the calls are reflective.
     * Which streaming class declares a name comes from {@link #_reflectorTargets},
     * not from the call site, and the lookup goes through findStaticMethod() because
     * ConnectionOptions and Connection are non-public classes whose public statics
     * throw IllegalAccessException on a bare invoke.
     *
     * @since 0.9.70+
     */
    private static class StreamingReflector {

        /** <p>Mirrors the streaming parameters into the running context. */
        private StreamingReflector() {}
        /**
         * <p>Calls a static int getter via reflection.
         *
         * @param methodName the getter to call
         * @return the value, -1 if it cannot be resolved
         */
        static int invokeGetInt(String methodName) {
            return callStaticInt(reflectorTargetClass(methodName), methodName, -1);
        }

        /**
         * <p>Calls a static int setter via reflection.
         *
         * @param methodName the setter to call
         * @param value the value to set
         */
        static void invokeSetInt(String methodName, int value) {
            callStaticSetInt(reflectorTargetClass(methodName), methodName, value);
        }
    }

    /**
     * <p>Reflection helper for accessing TunnelControllerGroup across module boundaries.
     * i2ptunnel is not compiled into the router module, so we reflect; the class
     * behind each name comes from {@link #_reflectorTargets}.
     *
     * @since 0.9.70+
     */
    private static class I2PTunnelReflector {

        /** <p>Mirrors the tunnel parameters into the running context. */
        private I2PTunnelReflector() {}
        /**
         * <p>Calls a static int getter via reflection.
         *
         * @param methodName the getter to call
         * @return the value, -1 if it cannot be resolved
         */
        static int invokeGetInt(String methodName) {
            return callStaticInt(reflectorTargetClass(methodName), methodName, -1);
        }

        /**
         * <p>Calls a static double getter via reflection.
         * Returns {@code -1.0d} when the class or method cannot be resolved —
         * a sentinel the caller must treat as "no data", not as a measurement.
         *
         * @param methodName the getter to call
         * @return the value, -1.0 if it cannot be resolved
         */
        static double invokeGetDouble(String methodName) {
            return callStaticDouble(reflectorTargetClass(methodName), methodName, -1.0d);
        }

        /**
         * <p>Calls a static int setter via reflection.
         *
         * @param methodName the setter to call
         * @param value the value to set
         */
        static void invokeSetInt(String methodName, int value) {
            callStaticSetInt(reflectorTargetClass(methodName), methodName, value);
        }

        /**
         * <p>Calls a static long getter via reflection.
         *
         * @param methodName the getter to call
         * @return the value, -1 if it cannot be resolved
         */
        static long invokeGetLong(String methodName) {
            return callStaticLong(reflectorTargetClass(methodName), methodName, -1L);
        }

        /**
         * <p>Calls a static long setter via reflection.
         *
         * @param methodName the setter to call
         * @param value the value to set
         */
        static void invokeSetLong(String methodName, long value) {
            callStaticSetLong(reflectorTargetClass(methodName), methodName, value);
        }
    }

    /**
     * <p>A parameter whose value describes a condition in force when it was written -
     * a path, a load of transit, a load spike - rather than the machine it runs on.
     * <p>{@link BaseParam} restores last session's value from autotune.config on its
     * first pass. That is right for a queue sized by this router's own load and wrong
     * for a timeout sized by the path it carried: the restored number is a record of
     * the worst condition the previous session happened to meet, and nothing in a
     * fresh session decays it. The parameter starts at the bound that condition
     * pushed it to, and if its stat records nothing in the new session it never moves
     * again. Measured 25 min after a restart on a live router: 93 of 144 parameters
     * sat at a range bound, and six whose only signal is {@code jobQueue.loadRecoveryTime}
     * held values a previous session had written while that stat recorded no events
     * at all in this one.
     * <p>These parameters start from the code default instead, and the measurements
     * raise them again if the condition is really there. This class exists to
     * override {@link BaseParam#restorePersistedValue()} in one place rather than in
     * sixty rules.
     *
     * @since 0.9.72+
     */
    abstract static class ConditionDrivenParam extends BaseParam {

        /**
         * <p>Creates a parameter that starts each session from its code default.
         *
         * @param name internal property key
         * @param description human-readable label shown in Tuner UI
         * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
         * @param defaultMin minimum allowed value
         * @param defaultMax maximum allowed value
         * @param defaultStep tuning step size
         * @param statName router stat name for observed feedback
         * @param ctx router context; dereferenced here, so it must not be null
         */
        protected ConditionDrivenParam(String name, String description, String subsystem,
                                       int defaultMin, int defaultMax,
                                       int defaultStep, String statName, RouterContext ctx) {
            super(name, description, subsystem, defaultMin, defaultMax, defaultStep, statName, ctx);
        }

        /**
         * <p>Creates a parameter that starts each session from its code default.
         *
         * @param name internal property key
         * @param description human-readable label shown in Tuner UI
         * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
         * @param defaultMin minimum allowed value
         * @param defaultMax maximum allowed value
         * @param defaultStep tuning step size
         * @param statName router stat name for observed feedback
         * @param ctx router context; dereferenced here, so it must not be null
         * @param autotune autotune config, or null for shared
         */
        protected ConditionDrivenParam(String name, String description, String subsystem,
                                       int defaultMin, int defaultMax,
                                       int defaultStep, String statName, RouterContext ctx,
                                       AutotuneConfig autotune) {
            super(name, description, subsystem, defaultMin, defaultMax, defaultStep, statName, ctx, autotune);
        }

        /**
         * <p>Creates a parameter that starts each session from its code default.
         *
         * @param name internal property key
         * @param description human-readable label shown in Tuner UI
         * @param subsystem subsystem identifier (e.g. "i2ptunnel", "streaming")
         * @param defaultMin minimum allowed value
         * @param defaultMax maximum allowed value
         * @param defaultStep tuning step size
         * @param statName router stat name for observed feedback
         * @param ctx router context; dereferenced here, so it must not be null
         * @param autotune autotune config, or null for shared
         * @param defaultValue the code-level default value, or 0 to use runtime default
         */
        protected ConditionDrivenParam(String name, String description, String subsystem,
                                       int defaultMin, int defaultMax,
                                       int defaultStep, String statName, RouterContext ctx,
                                       AutotuneConfig autotune, int defaultValue) {
            super(name, description, subsystem, defaultMin, defaultMax, defaultStep, statName, ctx, autotune,
                  defaultValue);
        }

        /**
         * <p>A condition in force last session is not in force at boot, so the value it
         * produced is not a starting point: the measurements raise it again if the
         * condition is back.
         *
         * @return false, so this session starts from the configured value
         */
        protected boolean restorePersistedValue() {
            return false;
        }
    }

    // ==================== Transport Params ====================

    /**
     * <p>Tunes ACK_FREQUENCY based on network round-trip time.
     * Lower frequency = more ACKs, less loss. Higher = fewer ACKs, less overhead.
     * Target: decrease frequency (more ACKs) when RTT is high,
     * increase (fewer ACKs) when RTT is low and no loss.
     */
    private class AckFrequencyParam extends ConditionDrivenParam {
        /** <p>Observed RTT below which the ACK interval is lowered, in ms. */
        private static final double LOW_THRESHOLD = 200;
        /** <p>Observed RTT above which the ACK interval is raised, in ms. */
        private static final double HIGH_THRESHOLD = 500;

        /** <p>Creates the parameter that tunes the ACK interval in packets. */
        AckFrequencyParam() {
            super("ACK_FREQUENCY", "ACK interval (packets)",
                  SUB_TRANSPORT, 50, 300, 10, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setAckFrequency(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getAckFrequency();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sendConfirmTime (actual network RTT, ms)
            // Cross-refs: sendMessageFailureLifetime (congestion), jobLag (CPU),
            //             udp.sendExpired (message timeouts)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double sendExpired = getAdditionalStat(_context, "udp.sendExpired");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasLoss = !Double.isNaN(sendExpired) && sendExpired > 0;

            // Dead zone: RTT is in healthy range
            if (observed >= LOW_THRESHOLD && observed <= HIGH_THRESHOLD && !hasLoss)
                return current;

            // High RTT or loss: decrease frequency (more ACKs to detect loss faster)
            if (observed > HIGH_THRESHOLD || hasLoss) {
                if (systemBusy) return current;
                return Math.max(_min, current - _step);
            }

            // Low RTT + no loss + no congestion: increase frequency (fewer ACKs, less overhead)
            if (observed < LOW_THRESHOLD && !congested && !systemBusy && !hasLoss)
                return Math.min(_max, current + _step);

            return current;
        }
    }

        // ==================== Tunnel Params ====================

        /**
         * <p>Tunes the tunnel IV filter size.
         * <p>The filter rejects repeated tunnel IVs, so an undersized filter
         * shows up as legitimate tunnel data being dropped, which costs
         * throughput and adds latency. The exponent is therefore driven by the
         * entries actually seen in the last decay window, not by the configured
         * share, and the share is never on its own a reason to shrink.
         * <p>The ceiling is the largest exponent whose two buffers fit in the
         * filter's share of the heap. See
         * {@code wip/decaying-filter-adaptive-sizing-20260928.md}.
         */
        private class TunnelIVFilterMParam extends BaseParam {
            /** <p>Creates the parameter that tunes the tunnel IV filter size as a bits exponent. */
            TunnelIVFilterMParam() {
                super("i2p.tunnel.ivFilterM", "Tunnel IV filter size (bits exponent)",
                      SUB_TUNNEL,
                      BloomFilterIVValidator.MIN_FILTER_M, DecayingBloomFilter.MAX_M, 1,
                      "tunnel.ivFilterEntries", _context,
                      null, BloomFilterIVValidator.DEFAULT_FILTER_M);
            }

            /**
             * <p>Gives the sizer this parameter drives.
             *
             * @return the IV filter sizer
             */
            private BloomFilterIVValidator.IVFilterSizer sizer() {
                TunnelDispatcher td = _context.tunnelDispatcher();
                if (td == null)
                    return null;
                BloomFilterIVValidator v = td.getIVValidator();
                return (v == null) ? null : v.getSizer();
            }

            protected void applyValue(int value) {
                BloomFilterIVValidator.IVFilterSizer s = sizer();
                if (s == null)
                    return;
                s.getValidator().reconfigure(value, s.getKBps());
            }

            protected int getRuntimeValue() {
                BloomFilterIVValidator.IVFilterSizer s = sizer();
                if (s == null)
                    return _defaultValue;
                return s.getValidator().getFilterM();
            }

            /** <p>Entries in the last completed decay window, from the filter itself. */
            protected double getObservedStat(RouterContext ctx) {
                BloomFilterIVValidator.IVFilterSizer s = sizer();
                if (s == null)
                    return Double.NaN;
                return s.getValidator().getLastWindowCount();
            }

            /**
             * <p>Observed is the number of entries in the last decay window.
             * Cross-refs: the live false positive rate and the heap pressure the
             *              sizer reads for itself.
             */
            protected int computeTarget(double observed) {
                BloomFilterIVValidator.IVFilterSizer s = sizer();
                if (s == null)
                    return _defaultValue;
                return BloomFilterIVValidator.IVFilterSizer.computeTargetM(
                    s.getValidator().getFilterM(), (int) observed,
                    s.getValidator().getMeasuredFalsePositiveRate(),
                    BloomFilterIVValidator.filterBudgetBytes(), getMemoryPressure());
            }
        }

    /**
     * <p>Tunes DATA_MESSAGE_TIMEOUT based on observed send confirm time
     * and LeaseSet lookup performance. Data messages must survive long
     * enough for the router to find the destination's LeaseSet before
     * the transport even begins sending; LeaseSet lookups can take
     * 15-20s when the network is congested.
     */
    private class DataMessageTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the streaming data timeout in ms. */
        DataMessageTimeoutParam() {
            super("DATA_MESSAGE_TIMEOUT", "Streaming data timeout (ms)",
                  SUB_TRANSPORT, 15000, 120000, 2000, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            UDPTransport.setDataMessageTimeout(value);
        }

        protected int getRuntimeValue() {
            return (int) UDPTransport.getDataMessageTimeout();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sendConfirmTime (ms, actual SSU send+confirm RTT)
            // Cross-refs: udp.sendExpired (SSU message timeouts), sendMessageFailureLifetime (congestion),
            //             jobLag (CPU), participating InBps (transit load),
            //             initialRTT (streaming connection establishment latency),
            //             leaseSetFailed/Found (NetDB lookup time)
            double sendExpired = getAdditionalStat(_context, "udp.sendExpired");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double initialRTT = getAdditionalStat(_context, "stream.con.initialRTT.out");
            double leaseFailedTime = getAdditionalStat(_context, "client.leaseSetFailedRemoteTime");
            double leaseFoundTime = getAdditionalStat(_context, "client.leaseSetFoundRemoteTime");
            double leaseFailedTimeHourly = getAdditionalStatHourly(_context, "client.leaseSetFailedRemoteTime");

            boolean hasTimeouts = !Double.isNaN(sendExpired) && sendExpired > 0;
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 5000;
            boolean heavyTransit = !Double.isNaN(transitBps) && transitBps > getHeavyTransitThreshold(_context);
            boolean slowStreaming = !Double.isNaN(initialRTT) && initialRTT > 10000;
            boolean leaseFailed = (!Double.isNaN(leaseFailedTime) && leaseFailedTime > 0) ||
                                  (!Double.isNaN(leaseFailedTimeHourly) && leaseFailedTimeHourly > 5000);
            boolean lookupsSlow = !Double.isNaN(leaseFoundTime) && leaseFoundTime > 5000;

            // Base target: 3x observed send confirm time, with higher floor.
            // If no RTT data, hold at the floor — secondary signals below will
            // raise it if lookups are failing.
            int target;
            if (Double.isNaN(observed)) {
                target = 15000;
            } else {
                target = Math.max(15000, (int) (observed * 3));
            }

            // LeaseSet lookups are failing — ensure timeout covers lookup + delivery
            if (leaseFailed) {
                double lookupCost = !Double.isNaN(leaseFailedTime) ? leaseFailedTime : leaseFailedTimeHourly;
                target = Math.max(target, (int) (lookupCost + observed));
            }

            // LeaseSet lookups are succeeding but slow — add headroom
            if (lookupsSlow) {
                target = Math.max(target, (int) (leaseFoundTime * 3));
            }

            // Dead zone: if current is already within 30% of target, hold steady
            if (current >= target * 0.7 && current <= target * 1.3 && !hasTimeouts && !congested && !leaseFailed)
                return current;

            // Never decrease when there are timeouts, congestion, heavy transit,
            // slow streaming, or failing LeaseSet lookups
            if (target < current && (hasTimeouts || congested || heavyTransit || slowStreaming || leaseFailed))
                return current;

            // Force increase when send confirm time is very high (>15s)
            if (!Double.isNaN(observed) && observed > 15000 && current < _max) {
                target = Math.max(target, (int) Math.min(_max, observed * 4));
            }

            target = Math.max(15000, target);
            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Lowest value either establish-timeout param may be tuned to.
     * <p>Measured on a live router: at 2250 the outbound path abandoned roughly 117
     * session establishments per minute, every one expiring on the deadline rather than
     * on an observed peer failure, and 99.6% of them inside the SSU2 token exchange,
     * which costs one round trip more than SSU1. Raising the budget to 5000 took that to
     * zero - but build success fell from 64.5% to 56.0% and throughput 12%, because the
     * patience moves out of the establishment path and into the build slot. 4000 is the
     * compromise: comfortably above the value known to be harmful, below the one where
     * slot occupancy starts costing builds. The original floor of 1500 sat well below the
     * harmful value, so a slider drag or a restore-defaults could silently reintroduce
     * the failure.
     *
     * @since 0.9.71+
     */
    public static final int ESTABLISH_TIMEOUT_MIN = 4000;

    /**
     * <p>Target establish timeout for an observed mean handshake duration.
     * <p>Four times the observed mean, floored by the param's own minimum. The floor must
     * come from {@code min} rather than a literal: a hardcoded floor here can sit far
     * below the value the setter enforces, and {@link BaseParam#clamp} walks the stored
     * value toward the target by {@code _step} without consulting {@code min} at all - so
     * the stored value would drift down while the runtime value stayed clamped, leaving
     * the console permanently displaying a number the router was not using.
     *
     * @param observed mean successful handshake duration in ms, or NaN if unknown
     * @param min the param's configured minimum
     * @return the target in ms, never below {@code min}
     * @since 0.9.71+
     */
    static int establishTimeoutTarget(double observed, int min) {
        if (Double.isNaN(observed)) {
            return min;
        }
        return Math.max(min, (int) (observed * 4));
    }

    /** <p>Tunes the outbound SSU2 handshake timeout. */
    private class ObEstablishTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the outbound establish timeout in ms. */
        ObEstablishTimeParam() {
            super("MAX_OB_ESTABLISH_TIME", "Outbound establish timeout (ms)",
                  SUB_TRANSPORT,

                  ESTABLISH_TIMEOUT_MIN, 10000, 250, "udp.outboundEstablishTime", _context);
        }

        protected void applyValue(int value) {
            UDPTransport.setMaxObEstablishTime(value);
        }

        protected int getRuntimeValue() {
            return (int) UDPTransport.getMaxObEstablishTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double sendExpired = getAdditionalStat(_context, "udp.sendExpired");
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean hasEstablishFailures = !Double.isNaN(sendExpired) && sendExpired > 0;
            boolean highRTT = !Double.isNaN(confirmTime) && confirmTime > 5000;
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 5000;

            int target;
            if (Double.isNaN(observed)) {
                target = current;
            } else {
                target = establishTimeoutTarget(observed, _min);
            }

            if (current >= target * 0.5 && current <= target * 1.5 && !hasEstablishFailures)
                return current;

            if (target < current && (hasEstablishFailures || highRTT || congested))
                return current;

            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Tunes MAX_IB_ESTABLISH_TIME based on inbound establish time stat.
     * Target: ~4x observed average inbound establish time with floor.
     */
    private class IbEstablishTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the inbound establish timeout in ms. */
        IbEstablishTimeParam() {
            super("MAX_IB_ESTABLISH_TIME", "Inbound establish timeout (ms)",
                  SUB_TRANSPORT,

                  ESTABLISH_TIMEOUT_MIN, 10000, 250, "udp.inboundEstablishTime", _context);
        }

        protected void applyValue(int value) {
            UDPTransport.setMaxIbEstablishTime(value);
        }

        protected int getRuntimeValue() {
            return (int) UDPTransport.getMaxIbEstablishTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double sendExpired = getAdditionalStat(_context, "udp.sendExpired");
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean hasEstablishFailures = !Double.isNaN(sendExpired) && sendExpired > 0;
            boolean highRTT = !Double.isNaN(confirmTime) && confirmTime > 5000;
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 5000;

            int target;
            if (Double.isNaN(observed)) {
                target = current;
            } else {
                target = establishTimeoutTarget(observed, _min);  // see ObEstablishTimeParam
            }

            if (current >= target * 0.5 && current <= target * 1.5 && !hasEstablishFailures)
                return current;

            if (target < current && (hasEstablishFailures || highRTT || congested))
                return current;

            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Tunes NTCP ESTABLISH_TIMEOUT based on outbound establish time stat.
     * Single shared timeout for both inbound and outbound NTCP2 handshakes.
     * Primary signal: {@code ntcp.outboundEstablishTime}.
     * When establish failures are present and no success data is available,
     * pushes toward the maximum to provide more headroom for slow or
     * firewalled connections.
     *
     * @since 0.9.70+
     */
    private class NtcpEstablishTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the NTCP handshake timeout in ms. */
        NtcpEstablishTimeParam() {
            super("NTCP_ESTABLISH_TIMEOUT", "NTCP establish timeout (ms)",
                  SUB_TRANSPORT,
                  1500, 10000, 250, "ntcp.outboundEstablishTime", _context);
        }

        protected void applyValue(int value) {
            NTCPTransport.setEstablishTimeout(value);
        }

        protected int getRuntimeValue() {
            return NTCPTransport.getEstablishTimeout();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double ibTime = getAdditionalStat(_context, "ntcp.inboundEstablishTime");
            double sendFailed = getAdditionalStat(_context, "ntcp.outboundEstablishFailed");

            double inboundFailed = getAdditionalStat(_context, "ntcp.inboundEstablishFailed");
            boolean hasFailures = (!Double.isNaN(sendFailed) && sendFailed > 0) ||
                                  (!Double.isNaN(inboundFailed) && inboundFailed > 0);

            // When we have no successful establish time data but are seeing
            // failures, push toward max — we don't know what the establish
            // time would be but failures signal we need more headroom.
            if (hasFailures && Double.isNaN(observed)) {
                if (current >= _max)
                    return current;
                return clamp(current, _max, _step);
            }

            if (Double.isNaN(observed)) {
                return current;
            }

            double worstObserved = observed;
            if (!Double.isNaN(ibTime) && ibTime > worstObserved)
                worstObserved = ibTime;

            int target = Math.max(1500, (int) (worstObserved * 4));

            if (!hasFailures) {
                if (current >= target * 0.5 && current <= target * 1.5)
                    return current;
                return clamp(current, target, _step);
            }

            // Failures present: raise timeout toward failTarget.
            // target is based on successful connections only; failures signal
            // we need more headroom, so converge toward 1.5x target.
            int failTarget = (int) (target * 1.5);
            if (failTarget <= current)
                return current;
            return clamp(current, failTarget, _step);
        }
    }

    /**
     * <p>Tunes rDNS executor core pool size based on queue depth.
     * Only active when {@link net.i2p.router.CommSystemFacade#enableReverseLookups} is true.
     * Primary signal: {@code rdns.executor.queueSize}.
     *
     * @since 0.9.70+
     */
    private class RdnsPoolSizeParam extends BaseParam {

        /** <p>Creates the parameter that tunes the rDNS executor thread count. */
        RdnsPoolSizeParam() {
            super("rdns.corePoolSize", "rDNS executor threads",
                  SUB_TRANSPORT,
                  2, 8, 1, "rdns.executor.queueSize", _context);
        }

        protected void applyValue(int value) {
            CommSystemFacadeImpl.setRdnsCorePoolSize(value);
        }

        protected int getRuntimeValue() {
            return CommSystemFacadeImpl.getRdnsCorePoolSize();
        }

        protected double getObservedStat(RouterContext ctx) {
            if (!_context.commSystem().enableReverseLookups())
                return Double.NaN;
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // Skip tuning when rDNS is disabled
            if (!_context.commSystem().enableReverseLookups())
                return current;
            double queueSize = observed;
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 50;

            // Queue building up — scale up
            if (!Double.isNaN(queueSize) && queueSize > 5 && !cpuPressure)
                return Math.min(_max, current + 1);

            // Queue empty and headroom — scale down
            if ((Double.isNaN(queueSize) || queueSize < 1) && !cpuPressure)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>The value the max-dispatch-age loop rests at when nothing is measurably
     * wrong. The band is the point: the old loop raised on a healthy delivery
     * ratio and lowered on a high average lifetime of expired messages, and on a
     * busy router both are true at once, so the two branches traded the value
     * every cycle - a measured 2000 to 3000 limit cycle every 15 seconds. A
     * decrease branch that stops at the band and a recovery branch that stops at
     * the band cannot trade, so the loop rests.
     *
     * @since 0.9.72+
     */
    public static final int DISPATCH_AGE_BAND_MS = 2500;

    /**
     * <p>Outbound messages queued across all peers at which the queue counts as
     * backlogged, so holding messages longer starts costing slots.
     *
     * @since 0.9.72+
     */
    static final int DEEP_QUEUE_MESSAGES = 2000;

    /**
     * <p>Job-lag under which the router counts as having CPU to spare.
     *
     * @since 0.9.72+
     */
    static final int CPU_FREE_LAG_MS = 20;

    /**
     * <p>Messages per minute the age cap must be dropping for the cap to count as
     * the binding constraint. Below this the cap is not what is costing sends,
     * so there is nothing for raising it to buy.
     *
     * @since 0.9.72+
     */
    static final int CAP_DROP_EVENTS_PER_MIN = 100;

    /**
     * <p>Expiration share of completed sends at which expirations are a volume
     * problem worth reacting to, paired with {@link #HEAVY_EXPIRATION_EVENTS_PER_MIN}
     * so a busy router's small share of a huge count stays quiet.
     *
     * @since 0.9.72+
     */
    static final double HEAVY_EXPIRATION_SHARE = 0.2;

    /**
     * <p>Expirations per minute at which expirations are a volume problem worth
     * reacting to, paired with {@link #HEAVY_EXPIRATION_SHARE}.
     *
     * @since 0.9.72+
     */
    static final int HEAVY_EXPIRATION_EVENTS_PER_MIN = 100;

    /**
     * <p>Expiration share of completed sends at which delivery has collapsed: most
     * of what the outbound path finishes is expiring, not being sent.
     *
     * @since 0.9.72+
     */
    static final double COLLAPSE_EXPIRATION_SHARE = 0.7;

    /**
     * <p>Share of completed sends that expired while queued.
     * <p>The volume of expirations has to be measured against the volume of
     * successful sends. The stat the old loop used for this - the average
     * <em>lifetime</em> of expired messages - carries no count at all: a router
     * delivering 25,766 messages a minute against 55 expirations was read as
     * "lots of expirations" purely because the dead messages had been alive for
     * nine seconds.
     *
     * @param delivered messages delivered per minute, NaN when unknown
     * @param expiredQ messages expired while queued, per minute, NaN when unknown
     * @return the share of completions that expired, 0 to 1, NaN when neither
     *         side is known
     * @since 0.9.72+
     */
    static double expirationShare(double delivered, double expiredQ) {
        double sent = Double.isNaN(delivered) ? 0 : delivered;
        double expired = Double.isNaN(expiredQ) ? 0 : expiredQ;
        double total = sent + expired;
        return total <= 0 ? Double.NaN : expired / total;
    }

    /**
     * <p>Are queue expirations a volume problem: at least
     * {@link #HEAVY_EXPIRATION_EVENTS_PER_MIN} per minute <em>and</em> at least
     * {@link #HEAVY_EXPIRATION_SHARE} of completed sends.
     * <p>Both halves are needed. A raw count of 500 expirations a minute is noise
     * against a million deliveries; a 50% share of a handful of sends is a
     * near-idle router, not a backlog.
     *
     * @param delivered messages delivered per minute, NaN when unknown
     * @param expiredQ messages expired while queued, per minute, NaN when unknown
     * @return true when the volume of expirations is worth reacting to
     * @since 0.9.72+
     */
    static boolean expirationsAreHeavy(double delivered, double expiredQ) {
        if (Double.isNaN(expiredQ) || expiredQ < HEAVY_EXPIRATION_EVENTS_PER_MIN) {return false;}
        double share = expirationShare(delivered, expiredQ);
        return !Double.isNaN(share) && share >= HEAVY_EXPIRATION_SHARE;
    }

    /**
     * <p>Target max dispatch age from the measured pressure on the outbound path.
     * <p>
     * The cap is the thing being tuned, so the loop is driven by what the cap
     * does: {@code transport.dispatchExpired} counts the messages the cap itself
     * dropped, and raising the cap is only worth anything when that count is
     * high. The old loop's primary signal was
     * {@code transport.expiredOnQueueLifetime} - the lifetime of messages that
     * expired on their <em>own</em> deadline in the requeue path, a different
     * expiry path the cap does not govern. Measured on a live router, the cap
     * had never dropped a message - zero lifetime events on
     * {@code transport.dispatchExpired} - while the loop moved the value every
     * 15 seconds, and the expirations it was reacting to averaged 8.9 seconds of
     * lifetime - three times the cap's ceiling, so no setting in the range could
     * have reached them.
     *
     * @param current the value in effect, in ms
     * @param capDrops messages per minute dropped by the cap, from
     *                 {@code transport.dispatchExpired}, NaN when none
     * @param queueDepth messages queued across all peers, NaN when unknown
     * @param jobLag job lag in ms, NaN when unknown
     * @param delivered messages delivered per minute, NaN when unknown
     * @param expiredQ messages expired while queued, per minute, NaN when unknown
     * @param min the param's configured minimum, in ms
     * @param step the param's configured step, in ms
     * @return the target in ms; the caller clamps it to the param's range
     * @since 0.9.72+
     */
    static int maxDispatchAgeTarget(int current, double capDrops, double queueDepth, double jobLag,
                                    double delivered, double expiredQ, int min, int step) {
        boolean deepQueue = !Double.isNaN(queueDepth) && queueDepth > DEEP_QUEUE_MESSAGES;
        boolean cpuFree = Double.isNaN(jobLag) || jobLag < CPU_FREE_LAG_MS;
        boolean heavy = expirationsAreHeavy(delivered, expiredQ);
        double share = expirationShare(delivered, expiredQ);
        boolean collapsing = !Double.isNaN(share) && share >= COLLAPSE_EXPIRATION_SHARE;

        // Delivery collapsed under a backlog: almost everything the outbound path
        // finishes is expiring, so messages are dying before a transport slot
        // opens. Lowering the cap cannot create a slot, it only guarantees the
        // death, so the answer is patience - up to the cap above the band, and
        // only while the value is below it.
        if (collapsing && deepQueue && current < DISPATCH_AGE_BAND_MS + step)
            return Math.min(DISPATCH_AGE_BAND_MS + step, current + step);

        // The cap is the binding constraint: it is dropping messages the router
        // could otherwise have sent, with no backlog and CPU to spare. Widen it.
        if (!Double.isNaN(capDrops) && capDrops >= CAP_DROP_EVENTS_PER_MIN && !deepQueue && cpuFree)
            return current + step;

        // Backlogged and expiring, but still delivering most of what it finishes:
        // free slots by dropping stale messages sooner. This is the only branch
        // allowed below the band, and it is gated against the collapse case above,
        // so the two cannot point in opposite directions on the same signals -
        // that pair is exactly what made the old loop oscillate.
        if (deepQueue && heavy && !collapsing && current > min)
            return Math.max(min, current - 2 * step);

        // Expiring, no backlog: same direction, one step, and never below the band,
        // so it cannot trade the value with the branches above. Gated against the
        // collapse case, which is the same signals read the other way: lowering a
        // cap while delivery is collapsing only guarantees the messages die.
        if (heavy && !collapsing && current > DISPATCH_AGE_BAND_MS)
            return Math.max(DISPATCH_AGE_BAND_MS, current - step);

        return current;
    }

    /**
     * <p>Tunes max message dispatch age — messages older than this are dropped
     * instead of cycling through bid/send/fail/requeue until expiry.
     * <p>Primary signal: {@code transport.dispatchExpired}, the drops the cap
     * itself causes. Cross-refs: {@code udp.outboundQueueDepth},
     * {@code transport.expiredOnQueueCount}, {@code transport.messagesDelivered},
     * {@code jobQueue.jobLag}.
     *
     * @since 0.9.70+
     */
    private class MaxDispatchAgeParam extends BaseParam {

        /** <p>Creates the parameter that tunes the maximum message queue age in ms. */
        MaxDispatchAgeParam() {
            super("i2p.router.maxDispatchAge", "Max message queue age (ms)",
                  SUB_TRANSPORT,

                  2000, 30000, 1000, "transport.dispatchExpired", _context);
        }

        protected void applyValue(int value) {
            setMaxDispatchAgeMs(value);
        }

        /**
         * <p>Read the live static, not the config property. applyValue writes the static
         * and {@link net.i2p.router.transport.GetBidsJob} reads it, so reading the
         * property here reported a value that never moved even after a successful
         * apply, and the param looked stuck while it was tuning fine.
         */
        protected int getRuntimeValue() {
            return getMaxDispatchAgeMs();
        }

        /**
         * <p>Sets the runtime value for this parameter.
         *
         * @param value the value to apply
         */
        protected void setRuntimeValue(int value) {
            setMaxDispatchAgeMs(value);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _ctx.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // capDrops is the event count, not the average: the average is the
            // lifetime of the messages the cap dropped, which says how old they
            // were, not how many the cap cost us.
            double capDrops = getAdditionalEventCount(_context, "transport.dispatchExpired");
            double queueDepth = getAdditionalStat(_context, "udp.outboundQueueDepth");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double delivered = getAdditionalEventCount(_context, "transport.messagesDelivered");
            double expiredQ = getAdditionalEventCount(_context, "transport.expiredOnQueueCount");
            return maxDispatchAgeTarget(getRuntimeValue(), capDrops, queueDepth, jobLag,
                                        delivered, expiredQ, _min, _step);
        }
    }

    /**
     * <p>Tunes I/O handler thread priority based on dispatch latency and queue backlogs.
     * Higher priority under load helps handler threads抢占 CPU from idle work.
     * Lower priority when idle lets other work run.
     * <p>Primary signal: {@code transport.sendProcessingTime}.
     * Cross-refs: {@code ntcp.readQueueSize}, {@code ntcp.sendFinisher.queueSize},
     *             {@code jobQueue.jobLag}.
     *
     * @since 0.9.70+
     */
    private class HandlerThreadPriorityParam extends BaseParam {

        /** <p>Creates the parameter that tunes the I/O thread priority. */
        HandlerThreadPriorityParam() {
            super("i2p.router.handlerThreadPriority", "I/O thread priority",
                  SUB_TRANSPORT,

                  Thread.MIN_PRIORITY + 2, Thread.MAX_PRIORITY - 1, 1,
                  "transport.sendProcessingTime", _context);
        }

        protected void applyValue(int value) {
            setHandlerThreadPriority(value);
        }

        /**
         * <p>Read the live static, not the config property. applyValue writes the static
         * and {@link #getHandlerThreadPriority()} is what the I/O threads read, so
         * reading the property here reported a value that never moved even after a
         * successful apply, and the param looked stuck while it was tuning fine.
         */
        protected int getRuntimeValue() {
            return getHandlerThreadPriority();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _ctx.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = transport.sendProcessingTime (ms, dispatch latency)
            // Cross-refs: ntcp.readQueueSize, ntcp.sendFinisher.queueSize, jobQueue.jobLag,
            //             udp.outboundQueueDepth (outbound pressure)
            double readQueue = getAdditionalStat(_context, "ntcp.readQueueSize");
            double finisherQueue = getAdditionalStat(_context, "ntcp.sendFinisher.queueSize");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double queueDepth = getAdditionalStat(_context, "udp.outboundQueueDepth");

            boolean highLatency = observed > 200;
            boolean moderateLatency = observed > 100;
            boolean queuesBackedUp = (!Double.isNaN(readQueue) && readQueue > 5) ||
                                     (!Double.isNaN(finisherQueue) && finisherQueue > 5);
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 50;
            boolean deepQueue = !Double.isNaN(queueDepth) && queueDepth > 2000;

            // Deep outbound queue + moderate latency = boost priority to drain faster
            if (deepQueue && moderateLatency)
                return Math.min(_max, current + 2);

            // High latency + backed up queues = boost priority hard
            if (highLatency && queuesBackedUp)
                return Math.min(_max, current + 2);

            // Moderate latency or queues building = boost slightly
            if (moderateLatency || queuesBackedUp)
                return Math.min(_max, current + _step);

            // Low latency + idle queues + no CPU pressure = reduce priority
            if (observed < 50 && !queuesBackedUp && !cpuPressure)
                return Math.max(_min, current - _step);

            // CPU pressure = boost (don't let handlers starve)
            if (cpuPressure && moderateLatency)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    // ==================== Tunnel Params ====================

    /**
     * <p>Tunes TunnelGatewayPumper REQUEUE_TIME based on pumper queue depth.
     * Lower requeue time = faster retry = lower latency under load.
     * Target: increase requeue time when queue depth is high (reduce CPU thrash),
     * decrease when queue depth is low (reduce latency).
     */
    private class RequeueTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the tunnel pumper requeue delay in ms. */
        RequeueTimeParam() {
            super("REQUEUE_TIME", "Tunnel pumper requeue delay (ms)",
                  SUB_TUNNEL,

                  10, 200, 5, "tunnel.participating InBps", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setRequeueTime(value);
        }

        protected int getRuntimeValue() {
            return (int) TunnelDispatcher.getRequeueTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = participating InBps (transit inbound bandwidth)
            // Cross-refs: gateway overflow drops, queue sizes, NTCP pumper loop rate
            double obDrops = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflowOB");
            double ibDrops = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflowIB");
            double obQueue = getAdditionalStat(_context, "tunnel.obgw.queueSize");
            double ibQueue = getAdditionalStat(_context, "tunnel.ibgw.queueSize");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double pumperLoops = getAdditionalStat(_context, "ntcp.pumperLoopsPerSecond");

            boolean hasDrops = (!Double.isNaN(obDrops) && obDrops > 0) ||
                               (!Double.isNaN(ibDrops) && ibDrops > 0);
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean queuesBackedUp = (!Double.isNaN(obQueue) && obQueue > 200) ||
                                     (!Double.isNaN(ibQueue) && ibQueue > 200);
            boolean pumperSpinning = !Double.isNaN(pumperLoops) && pumperLoops > 10000;

            // NTCP pumper spinning at extreme rate — increase requeue to reduce total loop pressure
            if (pumperSpinning && !queuesBackedUp)
                return Math.min(_max, current + _step);

            // Low transit + spare capacity + queues empty = decrease requeue (faster retry, lower latency)
            if (observed < 10000 && !hasDrops && !systemBusy && !queuesBackedUp)
                return Math.max(_min, current - _step);

            // Heavy transit + drops OR queues backed up = increase requeue (back off, clear backlog)
            // But if CPU is overloaded, hold steady
            if ((observed > 50000 && hasDrops) || queuesBackedUp) {
                if (systemBusy) return current;
                return Math.min(_max, current + _step);
            }

            return current;
        }
    }

    /**
     * <p>Tunes TunnelGatewayPumper queue capacity based on gateway queue depth.
     * Larger queue = more buffering before drops under burst load.
     * Primary signal: {@code tunnel.pumperQueueDepth} (pumper queue usage).
     * Cross-refs: {@code tunnel.pumperQueueFull} (drop events), {@code tunnel.ibgw}/obgw.queueSize.
     *
     * @since 0.9.70+
     */
    private class PumperQueueCapacityParam extends BaseParam {

        /** <p>Creates the parameter that tunes the tunnel pumper queue capacity. */
        PumperQueueCapacityParam() {
            super("tunnel.pumper.queueCapacity", "Tunnel pumper queue capacity",
                  SUB_TUNNEL,

                  256, 4096, 128, "tunnel.pumperQueueFull", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setPumperQueueCapacity(value);
            TunnelDispatcher.resizePumperQueue(value);
        }

        protected int getRuntimeValue() {
            return TunnelDispatcher.getPumperQueueCapacity();
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.pumperQueueFull event count (drop events per period)
            // Cross-refs: tunnel.ibgw/obgw.queueSize, tunnel.dispatchParticipant,
            //             jobQueue.jobLag (CPU), memory pressure
            double ibgwQueue = getAdditionalStat(_context, "tunnel.ibgw.queueSize");
            double obgwQueue = getAdditionalStat(_context, "tunnel.obgw.queueSize");
            double transitLoad = getAdditionalEventCount(_context, "tunnel.dispatchParticipant");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean memOk = memPressure < 0.75;
            boolean memCritical = memPressure > 0.85;
            boolean hasDrops = !Double.isNaN(observed) && observed > 0;
            boolean queuesBackedUp = (!Double.isNaN(ibgwQueue) && ibgwQueue > 50) ||
                                     (!Double.isNaN(obgwQueue) && obgwQueue > 50);
            boolean heavyTransit = !Double.isNaN(transitLoad) && transitLoad > 2000;

            // Memory critical: shrink immediately
            if (memCritical && current > _min)
                return Math.max(_min, current - _step * 2);

            // Drops or backed-up queues + no CPU + memory OK = grow queue
            if ((hasDrops || queuesBackedUp) && !cpuPressure && memOk)
                return Math.min(_max, current + _step);

            // Heavy transit + no pressure + memory OK = grow proactively
            if (heavyTransit && !cpuPressure && memOk && current < _max / 2)
                return Math.min(_max, current + _step);

            // No drops + low queues + light load = shrink to save memory
            if (!hasDrops && !queuesBackedUp && !heavyTransit && !cpuPressure && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Tunes TunnelGatewayPumper thread count based on pumper backlog.
     * More threads = more parallel gateway pumping = lower latency.
     * Primary signal: {@code tunnel.pumperQueueDepth} (pumper queue usage).
     * Cross-refs: {@code tunnel.ibgw}/obgw.queueSize, {@code jobQueue.jobLag} (CPU).
     *
     * @since 0.9.70+
     */
    private class PumperThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the tunnel pumper thread count. */
        PumperThreadsParam() {
            super("tunnel.pumper.threads", "Tunnel pumper threads",
                  SUB_TUNNEL,

                  2, 16, 1, "tunnel.pumperQueueDepth", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setPumperMaxThreads(value);
            TunnelDispatcher.adjustPumperThreads(value);
        }

        protected int getRuntimeValue() {
            return TunnelDispatcher.getPumperMaxThreads();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int reclaimed = reclaimIfIdleWindowed(getPumperUtilization(_context), current, _min, 0.05);
            return combineReclaim(reclaimed, pumperDemandTarget(observed, current), current);
        }

        /**
         * <p>Demand ladder for gateway pumper threads - queue, latency and CPU signals.
         *
         * @param observed the primary signal, NaN when it recorded no events
         * @param current the runtime thread count
         * @return the thread count the demand signals ask for
         */
        private int pumperDemandTarget(double observed, int current) {
            // observed = tunnel.pumperQueueDepth (avg items in pumper queue)
            // Cross-refs: tunnel.ibgw/obgw.queueSize, tunnel.pumperQueueFull,
            //             jobQueue.jobLag (CPU)
            double ibgwQueue = getAdditionalStat(_context, "tunnel.ibgw.queueSize");
            double obgwQueue = getAdditionalStat(_context, "tunnel.obgw.queueSize");
            double drops = getAdditionalStat(_context, "tunnel.pumperQueueFull");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean queueHigh = !Double.isNaN(observed) && observed > 20;
            boolean hasDrops = !Double.isNaN(drops) && drops > 0;
            boolean queuesBackedUp = (!Double.isNaN(ibgwQueue) && ibgwQueue > 50) ||
                                     (!Double.isNaN(obgwQueue) && obgwQueue > 50);

            // Utilization: ratio of threads actively pumping vs total pool size
            double utilization = getPumperUtilization(_context);
            boolean highUtilization = !Double.isNaN(utilization) && utilization > 0.8;
            boolean lowUtilization = !Double.isNaN(utilization) && utilization < 0.2;

            // Queue depth high, drops, or backed up + no CPU = add threads
            if ((queueHigh || hasDrops || queuesBackedUp) && !cpuPressure)
                return Math.min(_max, current + 1);

            // High utilization + queue pressure = add threads
            if (highUtilization && (queueHigh || queuesBackedUp) && !cpuPressure)
                return Math.min(_max, current + 1);

            // Idle + no pressure = remove threads
            if (!queueHigh && !hasDrops && !queuesBackedUp && !cpuPressure && lowUtilization && current > _min)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Tunes FIFOBandwidthRefiller REPLENISH_FREQUENCY based on bandwidth utilization.
     * More frequent refill = smoother bandwidth = lower latency.
     * Target: decrease frequency (faster refill) when bandwidth is high,
     * increase (save CPU) when bandwidth is low.
     */
    private class ReplenishFrequencyParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the bandwidth token refill interval in ms. */
        ReplenishFrequencyParam() {
            super("REPLENISH_FREQUENCY", "Bandwidth token refill interval (ms)",
                  SUB_TUNNEL,

                  5, 200, 5, "tunnel.participating OutBps", _context);
        }

        protected void applyValue(int value) {
            FIFOBandwidthRefiller.setReplenishFrequency(value);
        }

        protected int getRuntimeValue() {
            return (int) FIFOBandwidthRefiller.getReplenishFrequency();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = participating OutBps (transit outbound bandwidth)
            // Cross-refs: sendMessageFailureLifetime (starvation), jobLag (CPU)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean starving = !Double.isNaN(failLifetime) && failLifetime > 10000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;

            // Low bandwidth + spare capacity = decrease interval (faster refill, smoother latency)
            if (observed < 10000 && !starving && !systemBusy)
                return Math.max(_min, current - _step);

            // High bandwidth + starvation = increase interval (batch refills, reduce CPU)
            if (observed > 50000 && starving) {
                if (systemBusy) return current;
                return Math.min(_max, current + _step);
            }

            return current;
        }
    }

    /**
     * <p>Tunes the EventPumper max idle loop rate ({@code ntcp.pumper.maxIdleLps}) against
     * the observed NTCP loop rate. This is the real CPU governor for idle
     * busy-spin: the pumper enforces a minimum idle iteration time, so lowering
     * the rate curbs busy-spin even when selector wakeups defeat the select()
     * timeout. Target: raise the ceiling when real I/O is flowing so work is
     * never throttled, hold when idle - the observed rate tracks the cap while
     * the limiter is engaged - and settle back to default.
     */
    private class PumperIdleLpsParam extends BaseParam {

        /** <p>Creates the parameter that caps the NTCP pumper idle loops per second. */
        PumperIdleLpsParam() {
            super("ntcp.pumper.maxIdleLps", "NTCP pumper max idle loops/s",
                  SUB_TRANSPORT,
                  1, 5000, 200, "ntcp.pumperLoopsPerSecond", _context);
        }

        protected void applyValue(int value) {
            NTCPTransport.setMaxIdleLps(value);
        }

        protected int getRuntimeValue() {
            return NTCPTransport.getMaxIdleLps();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (current <= 0)
                return _defaultValue;
            // observed = ntcp.pumperLoopsPerSecond (the pumper's actual loop rate).
            // When the limiter is engaged the observed idle rate tracks the cap, so
            // observed > current signals real I/O pushing the rate up — raise the
            // ceiling so that work is never throttled.
            if (observed > current && current < _max)
                return Math.min(_max, current + _step);

            // Rate well under the cap: the loop is naturally slow (e.g. select()
            // blocking properly), so the cap is unnecessarily high — settle back
            // toward the default rather than holding an inflated ceiling.
            if (observed > 0 && observed < current * 0.5 && current > _defaultValue)
                return Math.max(_defaultValue, current - _step);

            return current;
        }
    }

    /**
     * <p>Tunes EventPumper SELECTOR_LOOP_DELAY based on NTCP loop rate.
     * Lower delay = more responsive I/O = lower latency.
     * Target: decrease delay (more responsive) when loop rate is moderate,
     * increase (save CPU) when loop rate is very high.
     */
    private class SelectorLoopDelayParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP selector sleep in ms. */
        SelectorLoopDelayParam() {
            super("SELECTOR_LOOP_DELAY", "NTCP selector sleep (ms)",
                  SUB_TRANSPORT,
                  // The ceiling is the transport's own clamp bound, read from
                  // NTCPTransport: a slow system's pumper ships 100ms, and a band
                  // stopping at 20 cannot hold or restore that default.
                  1, (int) NTCPTransport.getSelectorLoopDelayCeiling(), 1,
                  "ntcp.pumperLoopsPerSecond", _context);
        }

        protected void applyValue(int value) {
            NTCPTransport.setSelectorLoopDelay(value);
        }

        protected int getRuntimeValue() {
            return (int) NTCPTransport.getSelectorLoopDelay();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = ntcp.pumperLoopsPerSecond (NTCP event loop rate)
            // Scale on the IDLE ratio (idle loops / total loops), not raw volume:
            // a high loop rate doing real I/O is healthy and must stay responsive,
            // while a high loop rate that is idle busy-spin (select() returning
            // nothing) is pure wasted CPU and should be throttled hard.
            double idleLoops = getAdditionalStat(_context, "ntcp.pumperIdleLoops");
            double idleRatio = (observed > 0 && !Double.isNaN(idleLoops)) ? idleLoops / (idleLoops + observed) : 0d;
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double writeQueueFull = getAdditionalStat(_context, "ntcp.writeQueueFull");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 50;
            boolean ntcpPressure = !Double.isNaN(writeQueueFull) && writeQueueFull > 0;

            // Idle busy-spin dominates (>90% of loops do no work) = crush it.
            // Even at a moderate loop rate this is wasted CPU, so raise delay hard.
            if (idleRatio > 0.9 && current < _max)
                return Math.min(_max, current + _step * 5);

            // Mostly idle spin (>50%) = steady delay increase
            if (idleRatio > 0.5 && current < _max)
                return Math.min(_max, current + _step * 2);

            // Idle spin present but mixed (>10%) = small increase to nudge it down
            if (idleRatio > 0.1 && current < _max)
                return Math.min(_max, current + _step);

            // Low idle ratio (pumper doing useful work) + spare capacity =
            // decrease delay for responsiveness / burst handling
            if (idleRatio < 0.1 && observed < 5000 && !systemBusy && !ntcpPressure && !highLoad)
                return Math.max(_min, current - _step);

            // NTCP pressure = decrease delay immediately (responsiveness wins)
            if (ntcpPressure && !systemBusy && current > _min)
                return Math.max(_min, current - _step);

            // CPU loaded = increase delay (reduce CPU pressure)
            if (systemBusy && !highLoad && current < _max)
                return Math.min(_max, current + _step);

            // High system load = increase delay (reduce CPU pressure)
            if (highLoad && current < _max)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Tunes PumpedTunnelGateway MAX_OB_MSGS_PER_PUMP based on gateway queue depth.
     * Higher batch = more throughput per pump, but higher latency per message.
     * Target: decrease batch when queue is filling (reduce latency),
     * increase when queue is empty and no pressure (maximize throughput).
     */
    private class ObMsgsPerPumpParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the outbound gateway batch size. */
        ObMsgsPerPumpParam() {
            super("MAX_OB_MSGS_PER_PUMP", "Outbound gateway batch size",
                  SUB_TUNNEL,

                  8, 1024, 16, "tunnel.obgw.queueSize", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setMaxObMsgsPerPump(value);
        }

        protected int getRuntimeValue() {
            return TunnelDispatcher.getMaxObMsgsPerPump();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.obgw.queueSize (queue depth, messages waiting)
            // Cross-refs: tunnel.dropGatewayOverflowOB (drops), jobLag (CPU), memory
            // Note: dropGatewayOverflowOB is an event-count stat (addRateData(1));
            //       getAdditionalStat() returns 1.0 always when events exist,
            //       so we use getAdditionalEventCount() for the raw count.
            double drops = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflowOB");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasDrops = !Double.isNaN(drops) && drops > 5;
            boolean queueFilling = observed > 200;

            // Queue filling fast + drops: decrease (reduce batch to lower latency)
            if (queueFilling && hasDrops)
                return Math.max(_min, current - _step);

            // Drops under load: decrease to reduce latency
            if (hasDrops && (cpuPressure || highLoad))
                return Math.max(_min, current - _step);

            // Queue deep + no headroom: decrease
            if (queueFilling && (cpuPressure || highLoad))
                return Math.max(_min, current - _step);

            // No drops + queue empty + headroom: increase batch for throughput
            if (!hasDrops && observed < 50 && !cpuPressure && !highLoad && memPressure < 0.6)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Tunes PumpedTunnelGateway MAX_IB_MSGS_PER_PUMP based on gateway queue depth.
     * Higher batch = more throughput per pump, but higher latency per message.
     * Target: decrease batch when queue is filling (reduce latency),
     * increase when queue is empty and no pressure (maximize throughput).
     */
    private class IbMsgsPerPumpParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the inbound gateway batch size. */
        IbMsgsPerPumpParam() {
            super("MAX_IB_MSGS_PER_PUMP", "Inbound gateway batch size",
                  SUB_TUNNEL,

                  8, 1024, 8, "tunnel.ibgw.queueSize", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setMaxIbMsgsPerPump(value);
        }

        protected int getRuntimeValue() {
            return TunnelDispatcher.getMaxIbMsgsPerPump();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.ibgw.queueSize (queue depth, messages waiting)
            // Cross-refs: tunnel.dropGatewayOverflowIB (drops), transit InBps, jobLag, memory
            // Note: dropGatewayOverflowIB is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount() for the raw count.
            double drops = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflowIB");
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();

            boolean heavyTransit = !Double.isNaN(transitBps) && transitBps > getHeavyTransitThreshold(_context);
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasDrops = !Double.isNaN(drops) && drops > 5;
            boolean queueFilling = observed > 200;

            // Drops under pressure: decrease
            if (hasDrops) {
                if (heavyTransit && systemBusy) return current;
                return Math.max(_min, current - _step);
            }

            // Queue filling fast: decrease (reduce batch to lower latency)
            if (queueFilling && (systemBusy || highLoad))
                return Math.max(_min, current - _step);

            // No drops + queue empty + headroom + heavy transit: increase for throughput
            if (observed < 50 && heavyTransit && !systemBusy && !highLoad && memPressure < 0.6)
                return Math.min(_max, current + _step);

            // No drops + queue empty + headroom + no transit: grow cautiously
            if (observed < 50 && !heavyTransit && !systemBusy && !highLoad && memPressure < 0.5)
                return Math.min(_max, current + Math.max(1, _step / 2));

            return current;
        }
    }

    // ==================== Streaming Params ====================

    /**
     * <p>Tunes streaming INITIAL_WINDOW_SIZE based on observed RTT.
     * Higher initial window = faster ramp-up for new connections.
     * Target: increase when RTT is low (fast pipe), decrease when dropping (congestion).
     */
    private class InitialWindowSizeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the initial congestion window. */
        InitialWindowSizeParam() {
            super("INITIAL_WINDOW_SIZE", "Initial congestion window",
                  SUB_STREAMING,

                  // Floor 16 packets, not 128: a measured live router put its path
                  // at 89 KB/s with a 1.5s streaming RTT - a bandwidth-delay product
                  // of 8 packets - so a 128-packet opening burst queued 16 times the
                  // pipe into the tunnel gate on every connection, and with a hundred
                  // proxy connections up at once the overflow came back as
                  // best-effort failures to retransmit. Slow start doubles the window
                  // each RTT, so a clean path still reaches 128 in three round trips.
                  // i2pd opens at 10, the upstream Java stack at 3.
                  initialWindowSizeMin(), 1024, 64, "stream.con.initialRTT.in", _context,
                  null, initialWindowSizeMin());
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setInitialWindowSize", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getInitialWindowSize");
            return v >= 0 ? v : initialWindowSizeMin();
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.initialRTT.in (inbound RTT, ms)
            // Cross-refs: sendMessageFailureLifetime (congestion), buildSuccessRate (network health),
            //             sendDuplicateSize (drops!), lifetimeRTT (completed stream RTT),
            //             lifetimeSendWindowSize (final window size at stream close),
            //             chokeSizeBegin (choke pressure),
            //             windowSizeAtCongestion (window size when a dup/congestion hit),
            //             rtxRatio (resends per 1000 sends — size-independent loss signal)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double buildSuccess = getBuildSuccessRate(_context);
            double lossRate = getStreamingLossRate(_context);
            double lifetimeRTT = getAdditionalStat(_context, "stream.con.lifetimeRTT");
            double lifetimeWindowSize = getAdditionalStat(_context, "stream.con.lifetimeSendWindowSize");
            double chokeSize = getAdditionalStat(_context, "stream.chokeSizeBegin");
            double congestionWindow = getAdditionalStat(_context, "stream.con.windowSizeAtCongestion");
            double resets = getAdditionalEventCount(_context, "stream.resetReceived");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean networkHealthy = networkHealthy(buildSuccess);
            // A sustained retransmission rate means genuine path loss regardless
            // of how big the resent messages are.
            boolean dropping = isStreamLossy(lossRate);
            boolean streamsSlow = !Double.isNaN(lifetimeRTT) && lifetimeRTT > 5000;
            boolean windowsSmall = !Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize < 4;
            boolean choking = !Double.isNaN(chokeSize) && chokeSize > 5;
            // Frequent peer RESETs suggest we may be too aggressive — hold off growing
            // (a soft brake, not a forced shrink; normal teardowns also emit RESETs).
            boolean frequentResets = !Double.isNaN(resets) && resets > 5;
            // Congestion repeatedly struck at or below the current window: don't grow past
            // a size the path has proven it can't sustain (restrains growth only).
            boolean atCongestionCeiling = !Double.isNaN(congestionWindow) && current >= congestionWindow;

            // FAST PATH: confirmed loss = congestion-driven shrink, at the ordinary
            // step while the rate is moderate and doubled once it is severe.
            // High latency alone is not a reason to shrink streaming windows —
            // it's often transit load or warm-up. Only shrink when the loss rate
            // confirms the window is too aggressive for the path.
            if (dropping) {
                int aggression = isStreamLossSevere(lossRate) ? _step * 2 : _step;
                return Math.max(_min, current - aggression);
            }

            // Congestion = shrink (loss minimization)
            if (congested)
                return Math.max(_min, current - _step);

            // Network unhealthy = shrink toward default
            if (!networkHealthy) {
                if (current > _defaultValue)
                    return Math.max(_defaultValue, current - _step);
                return current;
            }

            // Exponential clean-path climb: one step near min, then a quarter of
            // the current value, so a healthy pipe reaches the cap in a handful
            // of (fast) cycles instead of one step at a time.
            int climb = exponentialClimb(current, _step);

            // Completed streams slow + windows small = increase (pipe can handle larger windows)
            if (streamsSlow && windowsSmall && !dropping && !congested)
                return Math.min(_max, current + climb);

            // Choking = decrease (window too aggressive for path)
            if (choking)
                return Math.max(_min, current - _step);

            // At the congestion ceiling: hold or shrink toward the proven-safe size,
            // regardless of RTT (never grow into a window that keeps triggering dups).
            if (atCongestionCeiling)
                return current > congestionWindow ? Math.max(_min, current - _step) : current;

            // Frequent RESETs = hold current window (don't push a peer that keeps resetting)
            if (frequentResets)
                return current;

            // Low RTT (fast pipe) + no drops + no congestion = increase window
            if (observed < 10000 && !dropping && !congested)
                return Math.min(_max, current + climb);

            // High RTT (slow pipe) + no drops + healthy network = cautiously increase
            if (observed > 7000 && !dropping && !congested && networkHealthy)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Tunes streaming INITIAL_RTO based on observed RTT and congestion signals.
     * Higher RTO = more tolerant of latency spikes, lower = faster loss detection.
     * Target: 2x RTT as baseline, adjust based on congestion and network health.
     */
    private class InitialRTOParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the first retransmit timeout in ms. */
        InitialRTOParam() {
            super("INITIAL_RTO", "First retransmit timeout (ms)",
                    SUB_STREAMING,

                    1000, 30000, 3000, "stream.con.initialRTT.out", _context, null, 9000);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setInitialRTO", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getInitialRTO");
            // The streaming default, the same value this param declares as its
            // factory default below. Falling back to the Tuner's own 6000ms floor
            // reported a value the streaming stack never holds, and computeTarget()
            // then tuned against a phantom baseline.
            return v >= 0 ? v : 9000;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.initialRTT.out (outbound RTT in ms)
            // Cross-refs: sendMessageFailureLifetime (congestion), buildSuccessRate (network health),
            //             udp.sendConfirmTime (actual RTT), sendDuplicateSize (drops!),
            //             connectFailed (SYN handshake never ACKed — initial RTO too low)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double buildSuccess = getBuildSuccessRate(_context);
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double lossRate = getStreamingLossRate(_context);
            double connectFailed = getAdditionalEventCount(_context, "stream.connectFailed");

            // Retransmit ratio (per-mille) from closed streams: a lossy-path
            // signal complementary to the absolute dup-size above.
            // Fall back through hourly → 10-minute periods so retransmit
            // detection is available within ~10 min of router start (instead
            // of waiting a full hour for the hourly stat to populate).
            double rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatio");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatLong(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatLong(_context, "stream.rtxRatio");
            boolean retransmitting = !Double.isNaN(rtxRatio) && rtxRatio > 200;

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean spuriousRetransmits = isStreamLossy(lossRate);
            boolean highRTT = (!Double.isNaN(observed) && observed > 7000) ||
                              (!Double.isNaN(confirmTime) && confirmTime > 7000);
            // Connects are failing (SYN never ACKed): the initial RTO gives up before
            // the path's real RTT — raise it so the SYN retransmit waits long enough.
            boolean connectsFailing = !Double.isNaN(connectFailed) && connectFailed > 2;

            // Target: 2x RTT as baseline (standard TCP-like behavior)
            // Floor of 6000ms prevents premature SYN retransmit on higher-latency links
            // (too-low RTO causes spurious retransmits and wasted bandwidth).
            int rtoFloor = initialRtoFloor;
            int target;
            if (Double.isNaN(observed)) {
                target = current;
            } else {
                target = Math.max(rtoFloor, Math.min(_max, (int) (observed * 2)));
            }

            // Connect failures = raise initial RTO (handshake needs more patience)
            // Only raise if current is BELOW the RTT-based target — if already above,
            // the RTO is not the bottleneck and further increases just waste time.
            if (connectsFailing && !congested && current < target)
                return Math.min(_max, current + _step);

            // FAST PATH: latency target violated — raise RTO toward target
            if (highRTT && target > current)
                return Math.min(_max, current + _step);

            // Spurious retransmits = raise RTO (stop wasting bandwidth)
            if (spuriousRetransmits && target > current)
                return Math.min(_max, current + _step);

            // High retransmit ratio = lossy path; raise initial RTO for patience
            // so new connections don't give up (and don't hammer) too early.
            if (retransmitting && target > current)
                return Math.min(_max, current + _step);

            // Congested or network unhealthy = don't lower RTO
            // ...unless RTO far exceeds the RTT-based target, meaning the high RTO
            // itself is causing the failures (connections time out before completing).
            if ((congested || !networkHealthy) && target < current && current <= target * 2)
                return current;
            // else RTO >> target — fall through to decrease toward RTT target

            // Dead zone: if current is within 50% of target and no drops, hold
            if (current >= target * 0.5 && current <= target * 1.5 && !spuriousRetransmits)
                return current;

            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Tunes the count of inbound packet receive worker shards, the
     * {@code i2p.streaming.receiveWorkerThreads} setting. Grows the
     * per-destination dispatch pool while producers are blocked on a full receive
     * shard queue - throughput, since a slow connection then no longer stalls the
     * session notifier and more connections are processed in parallel - and
     * reclaims threads while the shard queue stays near-empty, so the pool holds
     * only as many threads as the traffic needs. Refuses to shrink while the path
     * is lossy, so retransmission traffic keeps its dispatch capacity. Live
     * dispatchers are resized immediately via
     * {@code I2PSocketManagerFull.resizeReceiveWorkers}.
     * Primary signal: {@code stream.receiveBacklogged}. Cross-refs: {@code stream.receiveQueueDepth},
     * {@code stream.rtxRatio}, {@code jobQueue.jobLag}.
     */
    private class StreamingReceiveWorkersParam extends BaseParam {

        /** <p>Creates the parameter that tunes the streaming receive worker threads. */
        StreamingReceiveWorkersParam() {
            super("i2p.streaming.receiveWorkerThreads", "Receive worker threads",
                  SUB_STREAMING,

                  2, 8, 1, "stream.receiveBacklogged", _context);
        }

        /** <p>Apply the tunable value to the worker default and every live dispatcher. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("resizeReceiveWorkers", value);
        }

        /** <p>Current live worker default; falls back to the core-derived count. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getReceiveWorkerThreads");
            // SystemVersion.getCores(), not availableProcessors(): the former is
            // cached and sees parked cores, and it is what the rest of the router
            // sizes thread pools from.
            return v > 0 ? v : Math.max(2, Math.min(8, SystemVersion.getCores()));
        }

        /**
         * <p>Read the observed stat (receiveBacklogged avg per period). Returns NaN only
         * when there is no inbound packet traffic at all, so a healthy router with
         * light traffic still reaches the reclaim decision: with no backlog events but
         * live queue-depth observations, the cycle runs with observed == 0, letting
         * {@code computeTarget} shrink a pool that has stopped blocking.
         */
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate != null && rate.getLastEventCount() > 0) return rate.getAverageValue();
            // No backlog events this period — idle or healthy. Require real packet
            // traffic (queue-depth observations) before driving the reclaim branch.
            RateStat qd = _context.statManager().getRate("stream.receiveQueueDepth");
            if (qd == null) return Double.NaN;
            Rate qr = qd.getRate(STAT_PERIOD);
            if (qr == null || qr.getLastEventCount() == 0) return Double.NaN;
            return 0.0;
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double queueDepth = getAdditionalStat(_context, "stream.receiveQueueDepth");
            double rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatio");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStat(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStat(_context, "stream.rtxRatio");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            return computeReceiveWorkers(current, _min, _max, observed, queueDepth, rtxRatio, jobLag);
        }
    }

    /**
     * <p>Tunes the accept-queue depth, {@code i2p.streaming.maxQueueSize}.
     * <p>Grows while the queue is running near its cap or SYNs are expiring
     * un-accepted - either way the queue, not the network, is what refused the
     * handshake - and eases back toward the shipped default once the queue drains
     * and handshakes stop expiring. Applied live: {@code ConnectionHandler} re-reads
     * the cap for every SYN, so a change lands on the next inbound packet.
     * <p>Primary signal: {@code stream.con.synQueueDepth}. Cross-refs:
     * {@code stream.con.synExpireRate}, {@code stream.con.synResidenceMs}.
     *
     * @since 0.9.72+
     */
    private class SynQueueSizeParam extends BaseParam {

        /** <p>Creates the parameter that sizes the SYN accept queue. */
        SynQueueSizeParam() {
            super("i2p.streaming.maxQueueSize", "SYN accept queue size",
                  SUB_STREAMING,
                  // 256 is the smallest queue worth tuning: below it a router with
                  // several hosted destinations sheds handshakes on any burst. The
                  // ceiling is the deque's own capacity, past which a bigger number
                  // changes nothing.
                  256, 16384, 256,
                  "stream.con.synQueueDepth", _context, null, 4096);
        }

        /** <p>Apply the cap as the streaming override; 0 would mean "use config". */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxSYNQueueSize", value);
        }

        /** <p>Current cap: the override if one is set, else the config default. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxSYNQueueSize");
            if (v > 0) return v;
            int cfg = _context.getProperty("i2p.streaming.maxQueueSize", 0);
            return cfg > 0 ? cfg : 4096;
        }

        /** <p>Observed stat: mean queue depth over the sample window. */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStat(_context, _statName);
        }

        /** <p>Grow on a near-full queue or expiring SYNs, ease back when both clear. */
        protected int computeTarget(double observed) {
            double expirePct = getAdditionalStat(_context, "stream.con.synExpireRate");
            double residenceMs = getAdditionalStat(_context, "stream.con.synResidenceMs");
            return synQueueSizeTarget(getRuntimeValue(), _min, _max, observed, expirePct, residenceMs);
        }
    }

    /**
     * <p>Queue depth, as a fraction of the cap, at which the queue itself is the
     * thing refusing handshakes.
     *
     * @since 0.9.72+
     */
    static final double SYN_QUEUE_FILL_RATIO = 0.75d;

    /**
     * <p>Percent of queued SYNs expiring un-accepted at which the accept queue is
     * held too short, whatever its depth says.
     *
     * @since 0.9.72+
     */
    static final int SYN_EXPIRE_PRESSURE_PCT = 10;

    /**
     * <p>Pure accept-queue decision, the counterpart of {@code
     * ConnectionHandler.effectiveQueueLimit} on the tuning side.
     * <p>Depth alone cannot tell a queue that is full from a queue that is full
     * *and* losing handshakes, and an expiry is the event either way: 203,050 SYNs
     * were refused as "queue full" in 12.7 hours on one router while the expire
     * rate reached 29%. Growth doubles toward the ceiling; the way back is one
     * halving per cycle down to the shipped default, never below it, so a router
     * that has stopped flooding is not left holding a queue it no longer needs.
     *
     * @param current the cap being re-evaluated, in SYNs
     * @param min hard lower clamp, in SYNs
     * @param max hard upper clamp, in SYNs
     * @param depth mean queue depth over the window, NaN for no observation
     * @param expirePct percent of queued SYNs that expired, NaN for no sample
     * @param residenceMs mean time an accepted SYN spent queued, NaN for none
     * @return the cap to move to, clamped to {@code [min, max]}
     * @since 0.9.72+
     */
    static int synQueueSizeTarget(int current, int min, int max, double depth,
                                  double expirePct, double residenceMs) {
        if (Double.isNaN(depth) && Double.isNaN(expirePct))
            return current;
        boolean nearFull = !Double.isNaN(depth) && depth >= current * SYN_QUEUE_FILL_RATIO;
        boolean expiring = !Double.isNaN(expirePct) && expirePct >= SYN_EXPIRE_PRESSURE_PCT;
        if (nearFull || expiring)
            return Math.min(max, Math.max(current + 1, current * 2));
        boolean idle = !Double.isNaN(depth) && depth <= current / 4 &&
                       (Double.isNaN(expirePct) || expirePct <= 2) &&
                       (Double.isNaN(residenceMs) || residenceMs < 250);
        if (idle && current > 4096)
            return Math.max(4096, current / 2);
        return Math.max(min, Math.min(max, current));
    }

    /**
     * <p>Tunes the accept worker pool, {@code i2p.streaming.acceptWorkerThreads}.
     * <p>The queue is only as deep as the drain is slow, so this is the knob that
     * answers a deep queue without enlarging it. Grows while accepted SYNs are
     * sitting in the queue for seconds, shrinks when the queue is empty and the
     * residence sample is near zero. The SYN reaper raises a running pool to this
     * count within one sweep, so a raise lands without waiting for the next
     * listener.
     * <p>Primary signal: {@code stream.con.synResidenceMs}. Cross-refs:
     * {@code stream.con.synQueueDepth}, {@code stream.con.acceptWorkers}.
     *
     * @since 0.9.72+
     */
    private class AcceptWorkersParam extends BaseParam {

        /** <p>Creates the parameter that sizes the SYN accept worker pool. */
        AcceptWorkersParam() {
            super("i2p.streaming.acceptWorkerThreads", "Accept worker threads",
                  SUB_STREAMING,
                  // 2 keeps one accept path plus one drainer; 16 is the ceiling the
                  // streaming scale-up rule honours. The way back stops at the
                  // shipped default, not at 2.
                  2, 16, 1,
                  "stream.con.synResidenceMs", _context, null, SYN_ACCEPT_WORKERS_DEFAULT);
        }

        /** <p>Apply the count as the streaming accept-worker override. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setAcceptWorkerThreads", value);
        }

        /** <p>Current count: the override if one is set, else the config default. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getAcceptWorkerThreads");
            if (v > 0) return v;
            int cfg = _context.getProperty("i2p.streaming.acceptWorkerThreads", 0);
            return cfg > 0 ? cfg : 4;
        }

        /** <p>Observed stat: mean queue residence in ms over the sample window. */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStat(_context, _statName);
        }

        /** <p>One worker per cycle, up or down, on residence and depth together. */
        protected int computeTarget(double observed) {
            double depth = getAdditionalStat(_context, "stream.con.synQueueDepth");
            return acceptWorkersTarget(getRuntimeValue(), _min, _max, observed, depth);
        }
    }

    /**
     * <p>Queue residence at which the accept path, not the network, is holding the
     * handshake: a SYN that waited a second in our queue before a worker picked it
     * up was never delayed by the tunnel.
     *
     * @since 0.9.72+
     */
    static final int SYN_RESIDENCE_SLOW_MS = 1000;

    /**
     * <p>Queue residence under which an accept worker is doing nothing worth a
     * thread: the queue is empty and the last accepted SYN was picked up at once.
     *
     * @since 0.9.72+
     */
    static final int SYN_RESIDENCE_IDLE_MS = 50;

    /**
     * <p>Shipped accept-worker count, {@code i2p.streaming.acceptWorkerThreads}'s
     * default - the size the way back stops at, for the same reason the accept queue
     * stops at its shipped 4,096: below it the first burst is served by a pool
     * smaller than the one the streaming scale-up rule assumes, and has to be
     * climbed again one worker per cycle.
     *
     * @since 0.9.72+
     */
    static final int SYN_ACCEPT_WORKERS_DEFAULT = 4;

    /**
     * <p>Pure accept-worker pool decision.
     * <p>Depth and residence are read together on purpose. A deep queue with a
     * near-zero residence is a queue being drained faster than it fills, and adding
     * a thread to it changes nothing; a shallow queue with a multi-second residence
     * is one worker behind. Measured on a live router: one hosted destination ran
     * with no accept worker at all, its queue climbed from 47 to 1,039, and 887
     * handshakes were reset before the pressure rule added one.
     * <p>The way back gives one worker per cycle and stops at the shipped default,
     * never below it - a pool an operator set below the default is left where they
     * set it rather than raised.
     *
     * @param current workers running now
     * @param min hard lower clamp, reachable only by hand
     * @param max hard upper clamp, the streaming ceiling
     * @param residenceMs mean queue residence, NaN for no observation
     * @param depth mean queue depth, NaN for no observation
     * @return the worker count to move to, clamped to {@code [min, max]}
     * @since 0.9.72+
     */
    static int acceptWorkersTarget(int current, int min, int max, double residenceMs, double depth) {
        if (Double.isNaN(residenceMs))
            return current;
        boolean slow = residenceMs >= SYN_RESIDENCE_SLOW_MS ||
                       (!Double.isNaN(depth) && depth >= 8 && residenceMs >= 250);
        if (slow)
            return Math.min(max, current + 1);
        boolean idle = residenceMs <= SYN_RESIDENCE_IDLE_MS &&
                       (Double.isNaN(depth) || depth <= 0);
        if (idle)
            return Math.min(current, Math.max(Math.max(min, SYN_ACCEPT_WORKERS_DEFAULT),
                                              current - 1));
        return Math.max(min, Math.min(max, current));
    }

    /**
     * <p>Tunes the inbound SYN rate cap,
     * {@code i2p.streaming.maxInboundSynRate}.
     * <p>A hosted destination has one accept queue and one accept pool, shared by
     * every peer connecting to it, so with the cap off a burst of handshakes of any
     * origin fills that queue and resets handshakes: 203,050 resets in 12.7 hours
     * on one router, all of them by the queue cap, while the rate cap had never
     * shed one. This turns the cap on when the queue is
     * filling, at headroom over the SYNs actually arriving at that destination -
     * accepted plus refused, counted over the enforcement window, which is 10s
     * unless {@code i2p.streaming.inboundSynRateWindow} says otherwise - and eases
     * it back toward off when the queue stops filling.
     * <p>Primary signal: {@code stream.connectionReceived}. Cross-refs:
     * {@code stream.con.synQueueDepth}, {@code stream.inboundSynShed},
     * {@code stream.synBurstShed}, {@code stream.synDupDropped}.
     *
     * @since 0.9.72+
     */
    private class InboundSynRateParam extends BaseParam {

        /** <p>Creates the parameter that caps inbound SYNs per destination. */
        InboundSynRateParam() {
            super("i2p.streaming.maxInboundSynRate", "Inbound SYN rate cap",
                  SUB_STREAMING,
                  // 0 means "guard off", the shipped default; the band tops out at
                  // 2,000 SYNs per window, far past any destination measured here.
                  0, 2000, 50,
                  "stream.connectionReceived", _context, null, 0);
        }

        /** <p>Apply the cap as the streaming override; 0 falls back to config. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setInboundSynRateCap", value);
        }

        /** <p>Current cap: the override if one is set, else the config default. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getInboundSynRateCap");
            if (v > 0) return v;
            int cfg = _context.getProperty("i2p.streaming.maxInboundSynRate", 0);
            return cfg > 0 ? cfg : 0;
        }

        /** <p>Observed stat: handshakes accepted per 60s window. */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        /** <p>Enable on a filling queue, at headroom over the SYNs arriving per window. */
        protected int computeTarget(double observed) {
            double depth = getAdditionalStat(_context, "stream.con.synQueueDepth");
            // Per second, like the accepted rate: the three counts are the same kind
            // of number and the cap is a rate, so none of them may stay a raw count.
            double shed = getAdditionalEventCount(_context, "stream.inboundSynShed") / 60d;
            double burstShed = getAdditionalEventCount(_context, "stream.synBurstShed") / 60d;
            int windowSec = _context.getProperty(PROP_SYN_RATE_WINDOW, SYN_RATE_WINDOW_SEC_DEFAULT);
            return inboundSynRateTarget(getRuntimeValue(), _min, _max, _step,
                                        observed / 60d, depth, shed, burstShed, windowSec);
        }
    }

    /**
     * <p>Accept-queue depth at which the shared queue counts as filling, and the
     * per-destination guard is worth turning on.
     * <p>Below this the queue is absorbing everything offered and the guard would
     * only be adding resets of its own.
     *
     * @since 0.9.72+
     */
    static final int SYN_QUEUE_FILLING_SYNS = 64;

    /**
     * <p>How far above the handshake rate this router is actually accepting the
     * per-destination cap is set. A flood is one peer; the headroom is what keeps
     * a busy but legitimate destination from being capped by its own traffic.
     *
     * @since 0.9.72+
     */
    static final int SYN_RATE_HEADROOM = 4;

    /**
     * <p>Smallest cap worth turning on, in SYNs per window. Below it a normal
     * burst of handshakes from a legitimate destination starts getting resets.
     *
     * @since 0.9.72+
     */
    static final int SYN_RATE_MIN_CAP = 50;

    /**
     * <p>Config key for the window the per-destination cap is counted over, in
     * seconds - {@code ConnectionHandler.PROP_INBOUND_SYN_WINDOW}, named as a
     * literal because the cap is enforced in the streaming module and this side only
     * has to convert rates into the same unit the enforcement uses.
     *
     * @since 0.9.72+
     */
    static final String PROP_SYN_RATE_WINDOW = "i2p.streaming.inboundSynRateWindow";

    /**
     * <p>Window the cap is counted over when the config does not say, in seconds -
     * {@code ConnectionHandler.INBOUND_SYN_WINDOW_DEFAULT}. The two must agree; a
     * cap computed for a 10s window and enforced over 60s is six times too tight,
     * and the reverse sheds nothing at all.
     *
     * @since 0.9.72+
     */
    static final int SYN_RATE_WINDOW_SEC_DEFAULT = 10;

    /**
     * <p>Pure per-destination SYN rate cap decision.
     * <p>The cap is a count <em>per enforcement window</em>, not per second, so the
     * need is {@code SYN_RATE_HEADROOM} times the SYNs arriving in one window: at a
     * 10s window, a destination taking 20 handshakes a second needs 800, and a cap
     * of 80 resets four fifths of its traffic.
     * <p>The arrival rate is accepted plus shed, not accepted alone. A cap that is
     * too low refuses handshakes, and the refused ones never reach the accepted
     * count, so a cap sized from accepts is sized from the traffic it already
     * destroyed - measured live at one hosted destination, a cap of 50 per 10s shed
     * about 1,000 handshakes in a window while the accept queue sat empty.
     * <p>Off until the shared accept queue is filling, then at least the need. While
     * the queue is not filling, a cap that is shedding is raised to the need, and a
     * cap that is not shedding is eased down one step per cycle toward the need -
     * and to off when nothing is arriving at all. The easing used to be gated on the
     * guard having shed nothing, which pinned the cap: its own resets were the shed
     * count the gate demanded be zero, so a cap below the legitimate rate could
     * never be raised or lowered again.
     *
     * @param current the cap in force, in SYNs per window, 0 for off
     * @param min hard lower clamp (0 keeps "off" reachable)
     * @param max hard upper clamp
     * @param step per-cycle adjustment and the rounding grid for a new cap
     * @param synPerSec handshakes accepted per second, NaN for no traffic
     * @param depth mean accept-queue depth, NaN for no observation
     * @param shed SYNs per second the shared queue cap reset, NaN for none
     * @param burstShed SYNs per second the per-destination guard shed, NaN for none
     * @param windowSec window the enforcement counts over, in seconds
     * @return the cap to move to, in SYNs per window, clamped to {@code [min, max]}
     * @since 0.9.72+
     */
    static int inboundSynRateTarget(int current, int min, int max, int step, double synPerSec,
                                    double depth, double shed, double burstShed, int windowSec) {
        if (Double.isNaN(depth))
            return current;
        double arrivals = zeroIfNaN(synPerSec) + zeroIfNaN(shed) + zeroIfNaN(burstShed);
        int want = neededSynRateCap(arrivals, step, windowSec);
        if (depth >= SYN_QUEUE_FILLING_SYNS) {
            if (arrivals <= 0)
                return Math.max(current, Math.min(max, SYN_RATE_MIN_CAP));
            return clampCap(current, Math.max(current, Math.max(want, SYN_RATE_MIN_CAP)), min, max);
        }
        boolean shedding = zeroIfNaN(shed) > 0 || zeroIfNaN(burstShed) > 0;
        if (shedding)
            return current < want ? clampCap(current, want, min, max) : current;
        if (current > 0 && depth <= 0)
            return clampCap(current, Math.min(current, Math.max(want, current - Math.max(1, step))),
                            min, max);
        return current;
    }

    /**
     * <p>The cap a destination needs: {@link #SYN_RATE_HEADROOM} times the SYNs it
     * receives in one enforcement window, rounded up to the step. Zero arrivals, an
     * unusable window or a NaN rate all mean no cap is needed, which is how the
     * guard reaches "off".
     *
     * @param arrivalsPerSec SYNs arriving per second, accepted plus refused
     * @param step the rounding grid, ignored below 2
     * @param windowSec enforcement window in seconds
     * @return the cap in SYNs per window, 0 when nothing needs capping
     * @since 0.9.72+
     */
    static int neededSynRateCap(double arrivalsPerSec, int step, int windowSec) {
        if (Double.isNaN(arrivalsPerSec) || arrivalsPerSec <= 0 || windowSec <= 0)
            return 0;
        double perWindow = arrivalsPerSec * windowSec * SYN_RATE_HEADROOM;
        if (perWindow > Integer.MAX_VALUE)
            return Integer.MAX_VALUE;
        int want = (int) Math.ceil(perWindow);
        if (step > 1)
            want = ((want + step - 1) / step) * step;
        return want;
    }

    /**
     * <p>Treats a missing stat sample as no traffic rather than no decision.
     *
     * @param value the sample, NaN when the stat has no events
     * @return the sample, or 0 when there was none
     * @since 0.9.72+
     */
    private static double zeroIfNaN(double value) {
        return Double.isNaN(value) ? 0d : value;
    }

    /**
     * <p>Moves the cap to {@code target} and keeps it inside the band.
     *
     * @param current the cap in force
     * @param target the cap being moved to
     * @param min hard lower clamp
     * @param max hard upper clamp
     * @return the new cap, within {@code [min, max]}
     * @since 0.9.72+
     */
    private static int clampCap(int current, int target, int min, int max) {
        return Math.max(min, Math.min(max, target));
    }

    /**
     * <p>Tunes connect timeout multiplier based on observed RTT.
     * Scales each client's desired connect timeout so low-latency paths fail fast
     * and high-latency paths have enough time for SYN retransmits.
     * Multiplier range: 30-200 (0.3x-2.0x), centered on 100 (1.0x).
     * Target: RTO / 5000 * 100, i.e. proportional to the dynamic initial RTO.
     * The 5000 is a normalisation anchor, not the streaming default: the default
     * initial RTO is 9000ms, which lands the multiplier at 180% until the Tuner
     * walks the RTO down.
     */
    private class ConnectTimeoutMultiplierParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that scales the connect timeout, 30 to 200 percent. */
        ConnectTimeoutMultiplierParam() {
            super("CONNECT_TIMEOUT_MULTIPLIER", "Connect timeout multiplier (30-200%)",
                  SUB_STREAMING,
                  30, 200, 10, "stream.rtt", _context);
        }

        /** <p>Apply to Connection's static multiplier, clamped to [30,200]. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setConnectTimeoutMultiplier", value);
        }

        /** <p>Read current multiplier from Connection. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getConnectTimeoutMultiplier");
            return v >= 0 ? v : 100;
        }

        /** <p>Read RTT stat as the basis for multiplier computation. */
        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        /** <p>Compute multiplier: proportional to current RTO with a floor/ceiling. */
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int rto = StreamingReflector.invokeGetInt("getInitialRTO");
            // The streaming default, so a failed read leaves the target where the
            // stack actually sits rather than at an arbitrary midpoint.
            if (rto <= 0) { rto = 9000; }
            // Target: RTO / 5000 * 100, clamped to param range
            int target = (int) Math.round((double) rto * 100.0 / 5000.0);
            target = Math.max(_min, Math.min(_max, target));
            // Dead zone: avoid thrashing when within 10% of target
            if (Math.abs(current - target) <= 10) { return current; }
            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Per-connection inbound buffer cap (bytes).
     * Raise when choke pressure is high (receiver can't keep up) or retransmissions are
     * frequent (more in-flight capacity needed). Lower when memory pressure is high.
     *
     * @since 0.9.70+
     */
    private class MaxInboundBufferParam extends BaseParam {

        /** <p>Creates the parameter that tunes the streaming inbound buffer cap in bytes. */
        MaxInboundBufferParam() {
            super("i2p.streaming.maxInboundBuffer", "Max inbound buffer (bytes)",
                    SUB_STREAMING,
                    // 64 MB is the highest ceiling setMaxInboundBufferStatic can
                    // accept; on a small-heap router a share of the heap binds it
                    // first, and offering more only produced a target that was
                    // rewritten back.
                    8388608, 64 * 1024 * 1024, 8388608,
                    // The stat the decision below acts on: how many streams began
                    // choking, and how deep their outbound queues were. It was
                    // stream.con.lifetimeBytesReceived, whose event count is simply
                    // how many streams closed - 1,230/min here, so the "choking"
                    // flag was never false and the cap sat on its ceiling.
                    "stream.chokeSizeBegin", _context, null, 8388608);
        }

        /** <p>Apply the cap via I2PSocketManagerFull. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxInboundBuffer", value);
        }

        /** <p>Read current cap from I2PSocketManagerFull. */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxInboundBuffer");
            return v > 0 ? v : 8 * 1024 * 1024;
        }

        /** <p>Observed stat: choke activations per 60s window. */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        /** <p>Compute target based on choke pressure, retransmissions, and memory pressure. */
        protected int computeTarget(double observed) {
            // observed = stream.chokeSizeBegin events per 60s (streams that began
            //            choking); its average value is the queue depth at the time
            // Cross-refs: retransmission rate, memory pressure
            double chokeDepth = getAdditionalStat(_context, _statName);
            double lossRate = getStreamingLossRate(_context);
            return maxInboundBufferTarget(getRuntimeValue(), _min, _max, _step,
                                          _defaultValue, observed, chokeDepth,
                                          lossRate, Tuner.getMemoryPressure());
        }
    }

    /**
     * <p>Outstanding messages at or above which a choke counts as real pressure on
     * the inbound buffer.
     * <p>{@code stream.chokeSizeBegin} records the outbound queue depth at the
     * moment a stream began choking. Live here its average is 1 message while its
     * peak-period average is 96, so a choke that starts with a single message
     * queued is a momentary pause, not a backed-up pipe, and must not be read as
     * pressure worth doubling the cap.
     * <p>Package-visible so the threshold can be derived from it in tests rather
     * than re-declared as a second literal that could drift.
     *
     * @since 0.9.72+
     */
    static final int CHOKE_PRESSURE_MESSAGES = 32;

    /**
     * <p>Heap pressure above which the inbound buffer must stop growing.
     *
     * @since 0.9.72+
     */
    private static final double MEMORY_TIGHT_RATIO = 0.75d;

    /**
     * <p>Pure inbound-buffer cap decision, extracted from
     * {@code MaxInboundBufferParam.computeTarget}.
     * <p>Grows when streams are choking with a deep queue, or when the streaming
     * path is losing enough that more in-flight capacity is wanted - but not while
     * the heap is tight, which is the case the growth used to win anyway: the cap
     * is per connection and the ceiling is 64 MB, so growth under memory pressure
     * is what put this router at 67,108,864 bytes per stream against a 4 GiB heap
     * with 1,024 stream slots. Shrinks one step toward the factory default under
     * memory pressure or when the pressure has gone away.
     *
     * @param current the cap being re-evaluated, in bytes
     * @param min hard lower clamp in bytes
     * @param max hard upper clamp in bytes
     * @param step per-cycle adjustment in bytes
     * @param defaultValue the factory default in bytes, the floor to ease back to
     * @param chokeEvents {@code stream.chokeSizeBegin} events per 60s, NaN if none
     * @param chokeDepth  {@code stream.chokeSizeBegin} average queue depth, NaN if
     *                    no stream choked
     * @param lossRate rate from {@link #streamingLossRate}, possibly NaN
     * @param memPressure heap pressure ratio 0.0-1.0
     * @return the new cap, already clamped to {@code [min, max]}
     * @since 0.9.72+
     */
    static int maxInboundBufferTarget(int current, int min, int max, int step,
                                      int defaultValue, double chokeEvents,
                                      double chokeDepth, double lossRate,
                                      double memPressure) {
        boolean choking = !Double.isNaN(chokeEvents) && chokeEvents > 0 &&
                          !Double.isNaN(chokeDepth) &&
                          chokeDepth >= CHOKE_PRESSURE_MESSAGES;
        boolean retransmitting = isStreamLossy(lossRate);
        boolean memoryTight = memPressure > MEMORY_TIGHT_RATIO;

        // Choking with a deep queue, or sustained retransmission, wants more
        // in-flight capacity - but never while the heap is tight.
        if ((choking || retransmitting) && !memoryTight) {
            return Math.min(max, current + Math.max(step, current / 2));
        }

        // Memory pressure, or the pressure simply going away: ease back one step
        // toward the factory default rather than staying on the ceiling.
        if (current > defaultValue) {
            return Math.max(defaultValue, current - step);
        }

        return current;
    }

    /**
     * <p>Tunes streaming INITIAL_ACK_DELAY based on sends-before-ACK stat.
     * Lower delay = more responsive ACKs, higher = more piggybacking.
     * Target: decrease when sends are backing up, increase when stable.
     */
    private class InitialAckDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the piggyback ACK wait in ms. */
        InitialAckDelayParam() {
            super("INITIAL_ACK_DELAY", "Piggyback ACK wait (ms)",
                    SUB_STREAMING,

                    25, 500, 25, "stream.sendsBeforeAck", _context, null,
                    streamingInitialAckDelayDefault());
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setDefaultInitialAckDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getDefaultInitialAckDelay");
            return v >= 0 ? v : streamingInitialAckDelayDefault();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.sendsBeforeAck (avg sends before standalone ACK)
            // Cross-refs: sendMessageSize (message size), udp.sendConfirmTime (actual RTT),
            //             sendDuplicateSize (drops!)
            double msgSize = getAdditionalStat(_context, "stream.con.sendMessageSize");
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double lossRate = getStreamingLossRate(_context);

            boolean largeMessages = !Double.isNaN(msgSize) && msgSize > 1000;
            boolean dropping = isStreamLossy(lossRate);
            boolean highRTT = !Double.isNaN(confirmTime) && confirmTime > 7000;

            // FAST PATH: latency + drops = sender needs fast feedback
            if (highRTT && dropping) {
                int aggression = confirmTime > 25000 ? _step * 2 : _step;
                return Math.max(_min, current - aggression);
            }

            // Drops + many sends = decrease delay (sender needs faster feedback)
            if (dropping && observed > 3)
                return Math.max(_min, current - _step);

            // High sends + small messages = increase delay (more piggybacking)
            if (observed > 5 && !largeMessages)
                return Math.min(_max, current + _step);

            // Low sends OR large messages = decrease delay (more responsive)
            if (observed < 2 || largeMessages)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Tunes streaming PASSIVE_FLUSH_DELAY based on message send size stat.
     * Lower delay = lower latency, higher = better batching.
     * Target: decrease under load (low latency), increase when idle (batch efficiency).
     */
    private class PassiveFlushDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the Nagle flush delay in ms. */
        PassiveFlushDelayParam() {
            super("PASSIVE_FLUSH_DELAY", "Nagle flush delay (ms)",
                    SUB_STREAMING,

                    50, 500, 50, "stream.rtt", _context, null,
                    streamingPassiveFlushDelayDefault());
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setDefaultPassiveFlushDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getDefaultPassiveFlushDelay");
            // The stack's default is machine-scaled, and the fallback is what the
            // framework heals the persisted default back to.
            return v >= 0 ? v : streamingPassiveFlushDelayDefault();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.sendMessageSize (avg outgoing message size)
            // Cross-refs: sendsBeforeAck, udp.sendConfirmTime (actual RTT),
            //             sendDuplicateSize (drops!)
            double sendsBeforeAck = getAdditionalStat(_context, "stream.sendsBeforeAck");
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double lossRate = getStreamingLossRate(_context);

            boolean manySends = !Double.isNaN(sendsBeforeAck) && sendsBeforeAck > 3;
            boolean dropping = isStreamLossy(lossRate);
            boolean highRTT = !Double.isNaN(confirmTime) && confirmTime > 7000;

            // FAST PATH: latency + drops = flush immediately (clear HOL blocking)
            if (highRTT && dropping) {
                int aggression = confirmTime > 25000 ? _step * 2 : _step;
                return Math.max(_min, current - aggression);
            }

            // Drops + many sends = decrease delay (reduce HOL blocking)
            if (dropping && manySends)
                return Math.max(_min, current - _step);

            // Large messages + many sends = decrease delay (optimize latency)
            if (observed > 1000 && manySends)
                return Math.max(_min, current - _step);

            // Small messages + few sends = increase delay (batch small writes)
            if (observed < 200 && !manySends)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Tunes streaming max slow start window.
     * Controls how large a stream's congestion window can grow during slow start.
     * Higher = more aggressive ramp-up, lower = gentler.
     */
    private class MaxSlowStartWindowParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the streaming slow start window. */
        MaxSlowStartWindowParam() {
            super("i2p.streaming.maxSlowStartWindow", "Streaming slow start cap",
                    SUB_STREAMING,

                    128, 8192, 128, "stream.rtt", _context, null,
                    SystemVersion.isSlow() ? 1024 : 2048);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxSlowStartWindow", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxSlowStartWindowStatic");
            // The stack's default is machine-scaled; a flat 1024 healed it down from
            // 2048 on every non-slow box.
            return v > 0 ? v : (SystemVersion.isSlow() ? 1024 : 2048);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double lossRate = getStreamingLossRate(_context);
            return maxSlowStartWindow(current, _min, _max, _step, _factoryDefault, observed, failLifetime, lossRate);
        }
    }

    /**
     * <p>Streaming retransmission rate at or above which a path counts as lossy:
     * send-window growth is held and windows start backing off. Package-visible
     * so the ceiling's dead-band can be derived from it in tests rather than
     * re-declared as a second literal that could drift from it.
     * <p>20% sits well above the few-percent retransmission that ordinary I2P
     * tunnel churn produces, while still catching a window that is outrunning
     * the path. The rate is a rate, not the mean resent message size in bytes
     * {@code sendDuplicateSize} reports (sampled &times;16) - a size compared
     * against 500/1000/2000 asks whether the average resent message is bigger
     * than 31 bytes, which is true whenever anything is retransmitted at all.
     *
     * @since 0.9.71+
     */
    static final double STREAM_LOSSY_RATE = 0.20d;

    /**
     * <p>Streaming retransmission rate at or above which loss is severe enough
     * to take the doubled shrink step instead of the ordinary one.
     * <p>Split from {@link #STREAM_LOSSY_RATE} so a mildly lossy path still
     * backs off (single step) but is not torn down at full aggression every
     * cycle — before this split, {@code sendDuplicateSize > 1000} put every
     * cycle on the aggressive tier because the threshold was a size, not a
     * rate.
     *
     * @since 0.9.71+
     */
    private static final double STREAM_SEVERE_LOSS_RATE = 0.60d;

    /**
     * <p>Compute the recent streaming retransmission rate.
     * <p>The 60-second send/duplicate event counts are the freshest signal
     * and are always available while traffic flows: {@code PacketQueue}
     * samples both counters once per 16 events, so the ratio of their event
     * counts is the ratio of the populations they sample. Note that
     * {@code PacketQueue} only counts a transmission as a duplicate once
     * {@code numSends > 1}, i.e. from the third transmission onward, so a
     * packet resent exactly once contributes no duplicate events — the
     * returned rate is therefore a conservative (under-counting) estimate of
     * retransmission pressure.
     * <p>The closed-stream per-mille ratios are consulted only as a fallback:
     * they are emitted when a stream is torn down, so they are the better
     * signal once available but say nothing during startup or on a long-lived
     * connection.
     *
     * @param dupEvents      60s event count of {@code stream.con.sendDuplicateSize}, or NaN
     * @param sendEvents     60s event count of {@code stream.con.sendMessageSize}, or NaN
     * @param rtxPerMille    {@code stream.rtxRatio} (resends per 1000 messages), or NaN
     * @param rtxBytesPerMille {@code stream.rtxRatioBytes} (resend bytes per 1000 bytes), or NaN
     * @return the retransmission rate clamped to [0.0, 1.0], or NaN when no
     *         signal is available at all
     * @since 0.9.71+
     */
    static double streamingLossRate(double dupEvents, double sendEvents,
                                    double rtxPerMille, double rtxBytesPerMille) {
        return streamingLossRate(dupEvents, sendEvents, Double.NaN, Double.NaN,
                                 rtxPerMille, rtxBytesPerMille);
    }

    /**
     * <p>The retransmission rate, preferring the volume-weighted view.
     * <p>The primary path counts observed events. The fallback that replaced it
     * matters when no events were observed in the window but connections did
     * close: the per-mille message ratio is computed per connection as
     * {@code 1000 * dupMessagesSent / messagesSent}, so a connection that sent
     * three messages and retransmitted a few records thousands per mille.
     * Averaged over closings it saturates the rate at 1.0 - 100% loss - while the
     * byte-weighted ratio for the same window reads around 2%. Both aggregate
     * counters are emitted once per connection closing, so their ratio is those
     * connections' lifetime totals divided as one aggregate, not an average of
     * per-connection ratios - a three-message connection contributes three
     * messages to the denominator instead of one vote of equal weight. It is
     * still the lifetime of the connections that closed, not the window's own
     * traffic: measured on a live router on 2026-12-11 the event counts read
     * 3 resent of 11 sent in the last minute (0.27) while the same router's
     * closing-connection aggregates read 5.219 of 9.171 (0.57) for the five
     * minutes those connections lived. That is why the event counts stay first
     * whenever sends were observed.
     *
     * @param dupEvents duplicate-send events observed, or NaN
     * @param sendEvents send events observed, or NaN
     * @param dupMessages duplicate messages sent over the window, or NaN
     * @param messagesSent messages sent over the window, or NaN
     * @param rtxPerMille per-connection message retransmit ratio in per-mille
     * @param rtxBytesPerMille byte-weighted retransmit ratio in per-mille
     * @return retransmission rate in [0.0, 1.0], or NaN when there is no signal
     * @since 0.9.71+
     */
    static double streamingLossRate(double dupEvents, double sendEvents,
                                    double dupMessages, double messagesSent,
                                    double rtxPerMille, double rtxBytesPerMille) {
        if (!Double.isNaN(sendEvents) && sendEvents > 0 && !Double.isNaN(dupEvents)) {
            double rate = dupEvents / sendEvents;
            if (rate < 0.0d) return 0.0d;
            if (rate > 1.0d) return 1.0d;
            return rate;
        }
        // Volume-weighted aggregates, ahead of the per-mille ratios.
        if (!Double.isNaN(messagesSent) && messagesSent > 0 && !Double.isNaN(dupMessages)) {
            double rate = dupMessages / messagesSent;
            if (rate < 0.0d) return 0.0d;
            if (rate > 1.0d) return 1.0d;
            return rate;
        }
        if (!Double.isNaN(rtxBytesPerMille) && rtxBytesPerMille >= 0.0d)
            return Math.min(1.0d, rtxBytesPerMille / 1000.0d);
        if (!Double.isNaN(rtxPerMille) && rtxPerMille >= 0.0d)
            return Math.min(1.0d, Math.min(rtxPerMille, 1000.0d) / 1000.0d);
        return Double.NaN;
    }

    /**
     * <p>Is the streaming path losing enough that windows should stop growing?
     *
     * @param lossRate rate from {@link #streamingLossRate}, possibly NaN
     * @return true when the rate is at or above {@link #STREAM_LOSSY_RATE}
     * @since 0.9.71+
     */
    static boolean isStreamLossy(double lossRate) {
        return !Double.isNaN(lossRate) && lossRate >= STREAM_LOSSY_RATE;
    }

    /**
     * <p>Fraction of the streaming RTT clamp at or above which a measurement counts
     * as pinned to it. The smoother is an EWMA, so a stream whose samples are all
     * clamped settles below the clamp rather than exactly on it, and a reading
     * this close to the clamp is the clamp being too low.
     * <p>Package-visible so the threshold can be derived from it in tests rather
     * than re-declared as a second literal that could drift.
     *
     * @since 0.9.72+
     */
    static final double RTT_CLAMP_PRESSURE = 0.85d;

    /**
     * <p>The streaming default for {@code i2p.streaming.maxRtt}, used when the
     * reflector cannot read the live value.
     *
     * @since 0.9.72+
     */
    private static final int DEFAULT_RTT_CLAMP_MS = 10000;

    /**
     * <p>Is the measured streaming RTT pinned against the clamp its samples pass
     * through?
     * <p>{@code ConnectionOptions.clampRttSample()} reins every sample to
     * {@code i2p.streaming.maxRtt} before it enters the smoother, and
     * {@code stream.rtt} reports that smoothed value, so the measurement can
     * never exceed the clamp. A fixed threshold above the clamp is therefore
     * unsatisfiable: the clamp's own floor is 5000 ms while the parameters that
     * act on this signal tested for more than 7000 ms, so once the tighten branch
     * had pulled the clamp to its floor no RTT measurement could ever raise it
     * again, and a genuinely slow path stayed measured at the ceiling for the
     * life of the router. Compare against the live clamp instead, so a pinned
     * sample is the signal at any clamp value.
     *
     * @param observed the observed RTT in ms, NaN when nothing was measured
     * @param clampMs the live {@code i2p.streaming.maxRtt} in ms; zero or
     *                negative means the clamp is off and nothing is ever pinned
     * @return true when the measurement sits at or near the clamp
     * @since 0.9.72+
     */
    static boolean rttPinnedToClamp(double observed, int clampMs) {
        return clampMs > 0 && !Double.isNaN(observed) &&
               observed >= clampMs * RTT_CLAMP_PRESSURE;
    }

    /**
     * <p>The live {@code i2p.streaming.maxRtt} that the streaming RTT smoother
     * clamps its samples to.
     *
     * @return the clamp in ms, {@link #DEFAULT_RTT_CLAMP_MS} when the reflector
     *         cannot read a live value
     * @since 0.9.72+
     */
    static int rttClampMs() {
        int v = StreamingReflector.invokeGetInt("getMaxRttStatic");
        return v > 0 ? v : DEFAULT_RTT_CLAMP_MS;
    }

    /**
     * <p>Is the streaming path losing enough to justify the aggressive shrink?
     *
     * @param lossRate rate from {@link #streamingLossRate}, possibly NaN
     * @return true when the rate is at or above {@link #STREAM_SEVERE_LOSS_RATE}
     * @since 0.9.71+
     */
    static boolean isStreamLossSevere(double lossRate) {
        return !Double.isNaN(lossRate) && lossRate >= STREAM_SEVERE_LOSS_RATE;
    }

    /**
     * <p>Clean-path climb for a window-sized parameter: {@code max(step, current / 4)}.
     * <p>Near the bottom of the range this degenerates to the plain linear
     * {@code step} so a parameter parked at {@code min} cannot take a
     * disproportionate jump, but once it has room the growth is geometric.
     * A healthy window reaches its cap in a handful of cycles instead of
     * one step per cycle for as many cycles as the range spans.
     *
     * @param current current runtime value
     * @param step tuning step size
     * @return the number of units to add this cycle
     * @since 0.9.71+
     */
    static int exponentialClimb(int current, int step) {
        return Math.max(step, current / 4);
    }

    /**
     * <p>Compute the streaming congestion-window target from the bandwidth-delay product.
     * <p>How big the pipe can be depends on the real streaming message size: the
     * congestion window counts messages, and each message carries up to
     * {@code messageSize} payload bytes (default 1730, two tunnel messages).  Using
     * the historical 4096 there under-sized the target by ~2.4x and capped sustained
     * throughput below what the network could carry.
     * <p>Returned value is clamped into {@code [min, max]}.  Returns {@code -1} when
     * there is no usable signal (no bandwidth, or an RTT too short to measure), so the
     * caller can fall back to holding its current value.
     *
     * @param bwSendBps measured average send bandwidth in bytes per second
     * @param rttMs observed streaming RTT in milliseconds
     * @param messageSize streaming payload bytes per window slot, already clamped to a sane range
     * @param min lower bound for the window (inclusive)
     * @param max upper bound for the window (inclusive)
     * @return the BDP window target in {@code [min, max]}, or -1 if there is no usable signal;
     *         never returns a value outside {@code [min, max]}
     * @since 0.9.71+
     */
    static int computeStreamingBdpTarget(double bwSendBps, double rttMs, int messageSize, int min, int max) {
        if (!(bwSendBps > 0) || !(rttMs > 100.0) || messageSize <= 0)
            return -1;
        int target = (int)(bwSendBps * (rttMs / 1000.0) / messageSize);
        return Math.max(min, Math.min(max, target));
    }

    /**
     * <p>Compute the streaming max-window ceiling target for one tuning cycle.
     * <p>The ceiling bounds in-flight messages per connection. It is an upper
     * bound, not a reservation — in-flight data still tracks the ACK-driven
     * congestion window — so a high ceiling never loads a slow path; it only
     * removes a throttle from a fast one.
     * <p>The former logic additionally shrunk the ceiling whenever the
     * bandwidth-delay product fell below current, but that bandwidth is measured
     * <i>through</i> the current ceiling: on a capped connection a low average
     * is an artifact of the cap, not evidence the cap should drop, and ratcheting
     * the cap down on that artifact produced a down-only spiral: a sub-ceiling
     * bandwidth read-out justifies shrinking the cap, which lowers the read-out
     * further, and so on.
     * <p>The ceiling therefore shrinks ONLY on hard negative signals - duplicate
     * retransmits, gateway congestion, memory pressure - and climbs on a clean
     * path, bounded upward and gated on heap headroom so a large jump can never
     * be the event that pushes the heap into pressure.
     * <p>The clean-path climb is hyper-responsive: with strong headroom
     * (heap below 40%) it takes four steps per cycle, with moderate headroom
     * (below 50%) two, and at 50% or above it holds until memory frees rather
     * than spending headroom it may need. Combined with the 5s fast cycle,
     * the 8192-message ceiling is reachable from the factory default in four
     * strong cycles (~20s) instead of ~4 slow minutes; every climb is still
     * bounded by {@code max} and scaled down by health dampening in
     * {@code BaseParam.update()}.
     * <p>Below the recovery floor ({@code max(min, defaultValue / 2)}) and
     * otherwise healthy, the ceiling climbs two steps toward the factory
     * default; under hard signals it shrinks half a step but never below the
     * recovery floor, so a depression cannot be torn back down to the floor
     * trim. Shrinking is deliberately the fastest way to lose headroom: loss,
     * congestion, or heap above 60% all pull the ceiling back within one
     * (fast) cycle.
     *
     * @param current current ceiling value (Connection#getGlobalMaxWindowSize)
     * @param min lower bound for the ceiling (inclusive)
     * @param max upper bound for the ceiling (inclusive)
     * @param step one tuning step; clean-path climbs use four steps under
     *             strong heap headroom and two otherwise, hard-signal
     *             shrinks use half a step
     * @param defaultValue factory default ceiling; the recovery floor is max(min, defaultValue / 2)
     * @param failLifetime stat {@code transport.sendMessageFailureLifetime} in ms, or NaN if absent
     * @param lossRate streaming retransmission rate (0.0-1.0), or NaN if absent;
     *                 see {@link #streamingLossRate}
     * @param memPct stat {@code jobQueue.memoryUsedPercent}, or NaN if absent
     * @return the new ceiling target within {@code [min, max]}
     * @since 0.9.71+
     */
    static int computeStreamingMaxWindowTarget(int current, int min, int max, int step, int defaultValue,
                                               double failLifetime, double lossRate, double memPct) {
        boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
        boolean dropping = isStreamLossy(lossRate);
        double memPressure = !Double.isNaN(memPct) ? memPct : 0.0;

        // Recovery floor: never shrink below half the default; below it and
        // healthy, climb back toward the factory default.
        int recoveryFloor = Math.max(min, defaultValue / 2);
        if (current < recoveryFloor && !congested && !dropping)
            return Math.min(defaultValue, current + step * 2);

        // Hard negative signals: drops, congestion, or memory > 60% — shrink
        // half a step, floored at recovery.
        if (dropping || congested || memPressure > SHRINK_MEM_PCT)
            return Math.max(recoveryFloor, current - Math.max(1, step / 2));

        if (current >= max)
            return max;
        // Hyper-responsive climb, gated on heap headroom (see javadoc): four
        // steps under strong headroom, two under moderate, hold at 50%+.
        // The former BDP-based shrink is gone because low measured bandwidth
        // on a capped connection is an artifact of the cap and was never
        // legitimate evidence to reduce it.
        if (memPressure < STRONG_CLEAN_MEM_PCT)
            return Math.min(max, current + step * 4);
        if (memPressure < CLIMB_HEADROOM_MEM_PCT)
            return Math.min(max, current + step * 2);
        return current;
    }

    /**
     * <p>Say why the streaming ceiling took the value it did. Pure, so the wording and
     * the branch it names can be pinned by tests.
     *
     * <p>The ceiling's direction is decided by three gated signals and the branch
     * that shrinks is reached only when one of them is true. Reproducing those gates
     * here rather than instrumenting the branch itself keeps the diagnostic next to
     * the policy it explains, and because it is emitted only when the value actually
     * moves, a run of it reads as a trace of the decisions the router made rather
     * than as a per-cycle dump.
     *
     * <p>This exists because the two disagreed on a live router: the ceiling spent
     * three quarters of a run stepping down by half a step while every one of the
     * three signals measured below its threshold, and no amount of reading the stats
     * page could say which gate was open. Naming the values alongside the verdict is
     * what makes that visible in the log.
     *
     * @param failLifetime stat {@code transport.sendMessageFailureLifetime} in ms, or NaN
     * @param lossRate the driver signal — the true byte-weighted rate, 0.0-1.0, or NaN
     * @param memPct stat {@code jobQueue.memoryUsedPercent} in %, or NaN
     * @param dupEvents resend event count behind the event-count ratio, 0 when unread
     * @param sendEvents send event count behind the event-count ratio, 0 when unread
     * @param avgDupSize mean bytes per retransmitted message, or NaN when unread
     * @param eventRatio event-count ratio, 0.0-1.0, or NaN — observation only, never the driver
     * @return the verdict on the first line, then the values behind it on
     *         {@code \n* } evidence lines, never null
     * @since 0.9.71+
     * @see #maxWindowDecisionFrom for the named-argument entry point callers should use
     */
    static String maxWindowDecision(double failLifetime, double lossRate, double memPct,
                                    long dupEvents, long sendEvents,
                                    double avgDupSize, double eventRatio) {
        boolean congested = !Double.isNaN(failLifetime) && failLifetime > CONGESTION_GATE_MS;
        boolean dropping = isStreamLossy(lossRate);
        double memPressure = !Double.isNaN(memPct) ? memPct : 0.0;
        boolean memory = memPressure > SHRINK_MEM_PCT;
        StringBuilder sb = new StringBuilder(128);
        // The driver first, tagged with the signal that decided, so no reader infers
        // the non-driving one caused the verdict. `lossRate` is the driver by
        // contract; `eventRatio` is the observation, and the two must not be
        // confused — the ceiling decides on `lossRate` and only reports
        // `eventRatio`.
        sb.append("\n* Driver: bytes(5m) loss ").append(pct(lossRate))
          .append(" trueByte * Events(60s): ").append(pct(eventRatio));
        if (dupEvents > 0 && sendEvents > 0) {
            sb.append("\n* Dup events: ").append(dupEvents)
              .append(" * Dup events/s: ")
              // Divided by the constant the counts were read on, not a literal:
              // STAT_PERIOD has already moved once in this line of work, and a
              // literal divisor would silently report a wrong rate rather than
              // fail when it moves again.
              .append(String.format(Locale.ROOT, "%.1f", dupEvents / (STAT_PERIOD / 1000.0d)));
            if (!Double.isNaN(avgDupSize) && avgDupSize >= 0.0d) {
                sb.append(" * Dup size: ").append(String.format(Locale.ROOT, "%.0f", avgDupSize)).append("B(5m)");
            }
        } else if (!Double.isNaN(avgDupSize) && avgDupSize >= 0.0d) {
            // The resend size, labelled with its window: it is read on the 5 minute
            // window, not the 60 s the event counts come from, so leaving it bare
            // would invite the same cross-window comparison the labels above prevent.
            sb.append("\n* Dup size: ").append(String.format(Locale.ROOT, "%.0f", avgDupSize)).append("B(5m)");
        }
        if (congested || memory) {
            sb.append("\n*");
            if (congested) {sb.append(" Congestion: ").append(secs(failLifetime));}
            if (memory) {sb.append(congested ? " * Memory: " : " Memory: ").append(wholePct(memPct));}
        }
        // The verdict leads, so the caller's line reads
        // "Changing ... -> Shrink" and the evidence follows.
        if (dropping || congested || memory) {
            return "Shrink" + sb;
        }
        // No driver at all is never a reason to climb. computeTarget holds on a NaN
        // loss rate via the dead-band and documents that contract; without this the
        // line would print "Climb" from the heap band on a ceiling that actually
        // held, which is the same class of disagreement the driver tag exists to
        // prevent.
        if (Double.isNaN(lossRate)) {
            return "Hold (no driver signal)" + sb;
        }
        // No gate open, so the direction came from the heap bands. An unmeasured heap
        // is never read as maximum headroom: holding is the only safe answer when
        // nothing is known, and reading NaN as 0% would climb on a signal that does
        // not exist.
        if (Double.isNaN(memPct)) {
            return "Hold (no heap signal)" + sb;
        }
        if (memPressure < STRONG_CLEAN_MEM_PCT) {
            return "Climb (clean " + wholePct(memPct) + " heap)" + sb;
        }
        if (memPressure < CLIMB_HEADROOM_MEM_PCT) {
            return "Climb (moderate " + wholePct(memPct) + " heap)" + sb;
        }
        return "Hold (tight " + wholePct(memPct) + " heap)" + sb;
    }

    /**
     * <p>Assemble the ceiling's decision reason from its signals, with the two loss
     * rates named so the slot assignment cannot be transposed.
     *
     * <p>This seam exists because {@link #maxWindowDecision} takes seven positional
     * parameters and the two loss rates are the pair most easily swapped. A previous
     * commit passed the event-count ratio where the true byte-weighted rate belonged,
     * so the line reported a verdict the ceiling had not taken — and no test caught
     * it, because every test called {@code maxWindowDecision} directly with the
     * driver already in the driver slot. The function was right and the wiring was
     * wrong. Naming the two rates here states the mapping in one place and makes it
     * directly testable.
     *
     * @param failLifetime stat {@code transport.sendMessageFailureLifetime} in ms, or NaN
     * @param driverRate the true byte-weighted rate that decides — 0.0-1.0, or NaN
     * @param eventRate the event-count ratio, reported but not deciding — 0.0-1.0, or NaN
     * @param memPct stat {@code jobQueue.memoryUsedPercent} in %, or NaN
     * @param dupEvents resend event count behind {@code eventRate}, 0 when unread
     * @param sendEvents send event count behind {@code eventRate}, 0 when unread
     * @param avgDupSize mean bytes per retransmitted message, or NaN when unread
     * @return a short clause naming the verdict and the values behind it, never null
     * @since 0.9.71+
     */
    static String maxWindowDecisionFrom(double failLifetime, double driverRate,
                                        double eventRate, double memPct,
                                        long dupEvents, long sendEvents,
                                        double avgDupSize) {
        return maxWindowDecision(failLifetime, driverRate, memPct, dupEvents,
                                 sendEvents, avgDupSize, eventRate);
    }

    /**
     * <p>The gateway send-failure lifetime above which the ceiling treats the path as
     * congested.
     *
     * @since 0.9.71+
     */
    private static final long CONGESTION_GATE_MS = 8000L;

    /**
     * <p>Fraction of the lossy threshold below which the ceiling may climb again.
     *
     * <p>The same threshold would otherwise serve both directions, so a signal
     * sitting on it crosses it repeatedly and the ceiling bangs between the floor
     * and the cap without resting in between - which is what a measured 50-second
     * limit cycle looked like before this gap existed.
     *
     * @since 0.9.71+
     */
    private static final double CEILING_CLIMB_FRACTION = 0.5;

    /**
     * <p>Windows the signal must hold one direction before the ceiling moves in it.
     *
     * <p>A single reading is one period of a small-sample ratio, which crosses a
     * threshold on its own. Two consecutive periods in the same direction is the
     * cheapest debounce that still reacts within a loss episode rather than after
     * it.
     *
     * @since 0.9.71+
     */
    static final int CEILING_CONFIRM_WINDOWS = 2;

    /** <p>The ceiling should shrink. */
    static final int CEILING_SHRINK = 1;
    /** <p>The ceiling should climb. */
    static final int CEILING_CLIMB = -1;
    /** <p>The ceiling should hold where it is. */
    static final int CEILING_HOLD = 0;

    /**
     * <p>Which way the ceiling wants to move, with a dead-band between the two
     * directions. Pure, so the band and the confirm count can be pinned without a
     * router.
     *
     * <p>The dead-band is the point. One threshold serving both directions means the
     * signal only has to sit on it, and a small-sample ratio sits on it by
     * construction. Shrinking at the full lossy threshold and climbing at half of it
     * leaves a band where the honest answer is "unchanged", which is what lets the
     * ceiling rest at an intermediate value.
     *
     * <p>Boundaries: shrink is inclusive at {@code STREAM_LOSSY_RATE} and above;
     * climb is inclusive at {@code STREAM_LOSSY_RATE * CEILING_CLIMB_FRACTION} and
     * below; the open interval between them is the dead-band. A direction is
     * returned only after {@code CEILING_CONFIRM_WINDOWS} consecutive windows in
     * that zone — a single reading is one period of a small-sample ratio.
     *
     * @param lossRate event-count retransmission rate 0.0-1.0, or NaN
     * @param riseShrink consecutive windows already held in the shrink direction
     * @param riseClimb consecutive windows already held in the climb direction
     * @return the direction to move, or {@link #CEILING_HOLD}
     * @since 0.9.71+
     */
    static int ceilingDirection(double lossRate, int riseShrink, int riseClimb) {
        if (Double.isNaN(lossRate)) return CEILING_HOLD;
        double climbAt = STREAM_LOSSY_RATE * CEILING_CLIMB_FRACTION;
        if (lossRate >= STREAM_LOSSY_RATE) {
            return riseShrink + 1 >= CEILING_CONFIRM_WINDOWS ? CEILING_SHRINK : CEILING_HOLD;
        }
        if (lossRate <= climbAt) {
            return riseClimb + 1 >= CEILING_CONFIRM_WINDOWS ? CEILING_CLIMB : CEILING_HOLD;
        }
        return CEILING_HOLD;
    }

    /**
     * <p>A value already expressed in percent, as a whole-percent string.
     *
     * @param percent the value on a 0-100 scale
     * @return the rounded percent with a % sign, or "no signal" for NaN
     */
    private static String wholePct(double percent) {
        if (Double.isNaN(percent)) {return "no signal";}
        return Math.round(percent) + "%";
    }

    /**
     * <p>A fraction as a whole-percent string; NaN becomes "no signal".
     *
     * @param rate the fraction on a 0-1 scale
     * @return the rate as a whole percent with a % sign
     */
    private static String pct(double rate) {
        if (Double.isNaN(rate)) {return "no signal";}
        return Math.round(rate * 100.0d) + "%";
    }

    /**
     * <p>A millisecond duration as a seconds string with one decimal.
     *
     * @param ms the duration in milliseconds
     * @return the duration in seconds with one decimal, or "no signal" for NaN
     */
    private static String secs(double ms) {
        if (Double.isNaN(ms)) {return "no signal";}
        return String.format(java.util.Locale.US, "%.1fs", ms / 1000.0d);
    }

    /**
     * <p>Heap % below which the streaming ceiling takes the full four-step jump.
     * @since 0.9.71+
     */

    private static final double STRONG_CLEAN_MEM_PCT = 40.0;
    /**
     * <p>Heap % below which a clean path may take a two-step climb; holds at or
     * above this until memory frees.
     *
     * @since 0.9.71+
     */

    private static final double CLIMB_HEADROOM_MEM_PCT = 50.0;
    /**
     * <p>Heap % above which the streaming ceiling shrinks half a step.
     * @since 0.9.71+
     */

    private static final double SHRINK_MEM_PCT = 60.0;

    /**
     * <p>Tunes the global max window size ceiling for all streaming connections.
     * Higher = more in-flight data, higher peak throughput, but more memory
     * and worse loss recovery when congestion hits.  Adjusted based on loss,
     * congestion, and memory pressure so the cap lifts off clean paths, letting
     * a fast pipe actually reach it, and only comes back down under hard
     * negative signals, without over-committing memory on constrained routers.
     * The ceiling spans the full streaming range up to the absolute cap of 8192,
     * mirroring streaming's ABSOLUTE_MAX_WINDOW, so that on a low-RTT,
     * high-bandwidth path the window can reach ~15.7 MB/s - 8192 messages
     * &times; 1730 bytes over a 0.89 s RTT.
     */
    private class TimerThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the timer thread count. */
        TimerThreadsParam() {
            // No observed stat: the timer reports its own backlog directly rather
            // than through a RateStat, so the reading is exact and costs nothing.
            super("i2p.timer.threads", "Timer Threads",
                  SUB_ROUTER,
                  2, 16, 1, null, _context, null, 2);
        }

        /**
         * <p>How far behind the timer is running, in ms. Zero when nothing is late.
         * <p>This rather than an occupancy or queue-depth reading because an executor
         * whose events run back-to-back looks idle between them: the queue is often
         * empty at any instant while every event is late. The delay is what the router
         * experiences, so it is what the worker count is sized against.
         *
         * @return the worst recent execution delay in ms
         * @since 0.9.71+
         */
        private double timerBacklogMs() {
            long backlog = _context.simpleTimer2().getBacklogMs();
            return backlog > 0 ? (double) backlog : 0.0;
        }

        protected void applyValue(int value) {
            _context.simpleTimer2().setThreadCount(value);
        }

        protected int getRuntimeValue() {
            return _context.simpleTimer2().getThreadCount();
        }

        protected double getObservedStat(RouterContext ctx) {
            // A reading of zero means nothing is late, which is a valid signal to
            // shrink; NaN means the timer could not be asked, which is not.
            double backlog = timerBacklogMs();
            return Double.isNaN(backlog) ? Double.NaN : backlog;
        }

        protected int computeTarget(double observed) {
            if (Double.isNaN(observed))
                return getRuntimeValue();
            return SimpleTimer2.desiredThreads((int) Math.min(observed, Integer.MAX_VALUE),
                                               getRuntimeValue(), _max,
                                               TIMER_GROW_MS, TIMER_SHRINK_MS);
        }
    }

    /** <p>Backlog at or above which the timer gains a worker, in ms. */
    private static final int TIMER_GROW_MS = 5_000;
    /** <p>Backlog at or below which the timer releases a worker, in ms. */
    private static final int TIMER_SHRINK_MS = 1_000;

    /** <p>Tunes the streaming maximum congestion window, scaled to available memory. */
    private class MaxWindowSizeParam extends BaseParam {

        /** <p>Creates the parameter that tunes the streaming max window size. */
        MaxWindowSizeParam() {
            super("i2p.streaming.maxWindowSize", "Streaming max window size",
                    SUB_STREAMING,

                    // Step 512, fast (5s) cycle: on a clean path with heap
                    // headroom the 8192-message ceiling (~15.7 MB/s at 0.89s
                    // RTT, matching streaming's ABSOLUTE_MAX_WINDOW) is
                    // reached from the default in four four-step cycles
                    // (~20s), before health dampening.
                    //
                    // Floor 64 messages, not 512: 512 messages is 8 MB of
                    // unacknowledged data, and the floor is what the hill-climber
                    // hits, not what it avoids. A measured live router ran 89 KB/s
                    // at a 1.5s RTT - a bandwidth-delay product of 8 messages - and
                    // streams still reached a 629-message window, so 10 MB sat in
                    // tunnel queues that drain in tens of seconds while the sends
                    // that overflowed came back as best-effort failures.
                    maxWindowSizeMin(), 8192, 512, "stream.rtt", _context, null,
                    streamingMaxWindowSizeDefault());
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setGlobalMaxWindowSize", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getGlobalMaxWindowSize");
            // Connection.MAX_WINDOW_SIZE_DEFAULT is machine-scaled; a flat 1024
            // healed it down from 2048 on every non-slow box. The same value is the
            // factory default the framework heals back to, so both sides read it
            // from streamingMaxWindowSizeDefault() and cannot drift apart again.
            return v > 0 ? v : streamingMaxWindowSizeDefault();
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        /** <p>Close time of the loss window this decision was last taken on. */
        private double _lastLossStamp = Double.NaN;

        /** <p>Consecutive windows in the shrink direction. */
        private int _riseShrink;

        /** <p>Consecutive windows in the climb direction. */
        private int _riseClimb;

        protected int computeTarget(double observed) {
            // Act at most once per closed 60s window. The tuner ticks every 5s while
            // the event counts only change when a window closes, so without this the
            // same reading drove up to 12 identical steps - a measured cascade of
            // 2560 -> 512 in 35s, about 2000 units of travel from one reading.
            double stamp = getStatPeriodStamp(_context, "stream.con.sendMessageSize");
            if (!signalIsFresh(stamp, _lastLossStamp)) {
                return getRuntimeValue();
            }
            _lastLossStamp = stamp;
            int current = getRuntimeValue();
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            // Primary signal: the true byte-weighted retransmission rate (total
            // resent bytes / total sent bytes over the 5-minute window). The
            // event-count ratio reads ~52 % on this router and drives the ceiling
            // to the floor; the mean-of-ratios byte stat reads ~3 % and understates
            // loss. The true byte-weighted figure is the right measure for a
            // byte-in-flight ceiling. It stays in the decision log for observation.
            // NaN (no 5-min data yet) reads as HOLD via the dead-band, never as
            // climb on no evidence.
            double lossRate = trueByteWeightedLossRate();
            double memPct = getAdditionalStat(_context, "jobQueue.memoryUsedPercent");
            // Update confirm counts from the raw signal zone, not the gated
            // return. Gating the count on the return deadlocks at zero:
            // ceilingDirection returns HOLD until the count is reached, so the
            // count never reaches it and the ceiling freezes permanently.
            double climbAt = STREAM_LOSSY_RATE * CEILING_CLIMB_FRACTION;
            if (Double.isNaN(lossRate)) {
                _riseShrink = 0; _riseClimb = 0;
            } else if (lossRate >= STREAM_LOSSY_RATE) {
                _riseShrink++; _riseClimb = 0;
            } else if (lossRate <= climbAt) {
                _riseClimb++; _riseShrink = 0;
            }
            // dead-band: leave both unchanged — a brief dip during an episode
            // should not reset the confirm count
            int want = ceilingDirection(lossRate, _riseShrink, _riseClimb);
            if (want == CEILING_HOLD) {
                return current;
            }
            return computeStreamingMaxWindowTarget(current, _min, _max, _step, _defaultValue,
                                                   failLifetime, lossRate, memPct);
        }

        /**
         * <p>Name the gate that decided the ceiling's direction.
         * <p>Reads the same three signals {@link #computeTarget} decides from. Asked
         * only on a cycle that moves the value, so the extra reads cost nothing.
         */
        @Override
        protected String decisionReason() {
            // Assembled through a named seam so the slot assignment is testable.
            // The previous version called maxWindowDecision directly with the two
            // rates in the opposite positions, which no test could catch because
            // every test called maxWindowDecision with the driver already in the
            // driver slot - the function was right and the wiring was wrong.
            return maxWindowDecisionFrom(
                       getAdditionalStat(_context, "transport.sendMessageFailureLifetime"),
                       trueByteWeightedLossRate(),
                       getStreamingLossRate(_context),
                       getAdditionalStat(_context, "jobQueue.memoryUsedPercent"),
                       (long) getAdditionalEventCount(_context, "stream.con.sendDuplicateSize"),
                       (long) getAdditionalEventCount(_context, "stream.con.sendMessageSize"),
                       averageDuplicateMessageSize());
        }

        /**
         * <p>Mean size in bytes of a retransmitted message, or NaN when unread.
         *
         * <p>The discriminator the two loss ratios cannot supply. The event-count
         * ratio counts every resend alike and the byte ratio weights by bytes, so
         * their divergence says the two disagree but not whether the resends are
         * small control-plane messages that a byte-in-flight window can ignore or
         * real payload that it cannot. This is the size of an average resend.
         *
         * <p>Both inputs are recorded at the same stream-close event over the same
         * 5-minute window, so the two window means divide into the size. The
         * byte figure cannot be recovered from {@code stream.rtxRatioBytes}: that
         * stat records 1000*dupBytes/bytesSent per close, so its mean is a mean of
         * per-stream ratios and dividing it into anything to get a size is invalid.
         *
         * <p>Bounded by the streams that closed inside the window, so it is a
         * closure-biased lifetime figure rather than a true traffic-rate one: one
         * long stream closing in the window contributes its whole lifetime.
         *
         * @return bytes per retransmitted message, or NaN when either input is absent
         * @since 0.9.71+
         */
        private double averageDuplicateMessageSize() {
            double dupBytes = getAdditionalStat5Min(_context, "stream.con.lifetimeDupBytesSent");
            double dupMessages = getAdditionalStat5Min(_context, "stream.con.lifetimeDupMessagesSent");
            if (Double.isNaN(dupBytes) || Double.isNaN(dupMessages) || dupMessages <= 0.0d
                || dupBytes < 0.0d) {
                return Double.NaN;
            }
            return dupBytes / dupMessages;
        }

        /**
         * <p>The true byte-weighted retransmission rate: total bytes resent divided by
         * total bytes sent over the window.
         *
         * <p>Unlike {@code stream.rtxRatioBytes} this is not a mean of
         * per-connection ratios. That stat records 1000*dupBytes/bytesSent once per
         * closed connection, so its window mean is a mean of ratios: a three-message
         * connection that resent everything counts the same as a
         * three-thousand-message connection that resent one record, and on this
         * router it reads 3.47 % while the byte-weighted figure reads 39-58 %. This
         * method divides the window's total resent bytes by its total sent bytes, so
         * a connection that carried most of the bytes in the window carries most of
         * the weight — the quantity a byte-in-flight ceiling actually needs.
         *
         * <p>Both inputs are recorded at the same stream-close event over the same
         * 5-minute window, so the two window means divide into a rate.
         *
         * <p>Bounded by the streams that closed inside the window, so it is a
         * closure-biased lifetime figure rather than a true traffic-rate one: one
         * long stream closing in the window contributes its whole lifetime.
         *
         * @return the byte-weighted rate 0.0-1.0, or NaN when either input is absent
         * @since 0.9.71+
         */
        private double trueByteWeightedLossRate() {
            double dupBytes = getAdditionalStat5Min(_context, "stream.con.lifetimeDupBytesSent");
            double sentBytes = getAdditionalStat5Min(_context, "stream.con.lifetimeBytesSent");
            if (Double.isNaN(dupBytes) || Double.isNaN(sentBytes) || sentBytes <= 0.0d
                || dupBytes < 0.0d) {
                return Double.NaN;
            }
            return Math.min(dupBytes / sentBytes, 1.0d);
        }
    }

    // ==================== I2CP Params ====================

    /**
     * <p>Tunes I2CP CLIENT_WRITER_QUEUE_SIZE based on network load.
     * Higher queue = more buffer for slow clients, lower = less memory per client.
     * Target: increase when network is slow (clients back up),
     * decrease when fast and no overflow pressure.
     */
    private class WriterQueueSizeParam extends BaseParam {

        /** <p>Creates the parameter that tunes the I2CP write queue in messages. */
        WriterQueueSizeParam() {
            super("CLIENT_WRITER_QUEUE_SIZE", "I2CP write queue (messages)",
                  SUB_I2CP,

                  32, 2048, 32, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            ClientManagerFacadeImpl.setWriterQueueSize(value);
        }

        protected int getRuntimeValue() {
            return ClientManagerFacadeImpl.getWriterQueueSize();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sendConfirmTime (ms, actual network RTT)
            // Cross-refs: client.writerQueueFull (overflow events), client.dispatchSendTime, jobLag (CPU), sendProcessingTime
            // Note: writerQueueFull is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount/Hourly() for raw counts.
            double overflows = getAdditionalEventCount(_context, "client.writerQueueFull");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double sendTime = getAdditionalStat(_context, "transport.sendProcessingTime");
            double dispatchSend = getAdditionalStat(_context, "client.dispatchSendTime");
            double hourlyOverflows = getAdditionalEventCountHourly(_context, "client.writerQueueFull");
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasOverflows = !Double.isNaN(overflows) && overflows > 0;
            boolean sustainedOverflows = !Double.isNaN(hourlyOverflows) && hourlyOverflows > 2;
            boolean highRTT = !Double.isNaN(observed) && observed > 7000;
            boolean moderateRTT = !Double.isNaN(observed) && observed > 4000;
            boolean lowLatency = !Double.isNaN(sendTime) && sendTime < 50;
            boolean dispatchSlow = !Double.isNaN(dispatchSend) && dispatchSend > 200;

            // Overflow or sustained overflows + headroom = increase queue
            if ((hasOverflows || sustainedOverflows) && !systemBusy)
                return Math.min(_max, current + _step);

            // High RTT + no CPU pressure = increase queue (clients back up on slow links)
            if (highRTT && !systemBusy)
                return Math.min(_max, current + _step);

            // Moderate RTT + internal processing slow = increase queue
            if (moderateRTT && !Double.isNaN(sendTime) && sendTime > 100 && !systemBusy)
                return Math.min(_max, current + Math.max(1, _step / 2));

            // Dispatch send time high = queue contention, increase capacity
            if (dispatchSlow && !systemBusy && !hasOverflows)
                return Math.min(_max, current + _step);

            // Low latency + no overflows + fast dispatch = decrease queue (save memory)
            if (lowLatency && !hasOverflows && !sustainedOverflows && !systemBusy && !dispatchSlow && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    // ==================== CoDel Params ====================

    /**
     * <p>Tunes CoDel target delay based on observed queue latency.
     * Lower target = more aggressive dropping, less bufferbloat.
     * Higher target = less dropping, more latency.
     * Uses codel.*.delay as the observed stat.
     */
    private class CodelTargetParam extends BaseParam {

        /** <p>Creates the parameter that tunes the CoDel queuing target. */
        CodelTargetParam() {
            super("CODEL_TARGET",
                  "CoDel drop target",
                   SUB_CONGESTION, 1, 10, 1, "codel.UDP-Sender.delay", _context);
        }

        protected void applyValue(int value) {
            codelTargetMs = value;
            CoDelBlockingQueue.updateAllTargets(value);
            CoDelPriorityBlockingQueue.updateAllTargets(value);
        }

        protected int getRuntimeValue() {
            return tunedOr(codelTargetMs, _context.getProperty("router.codelTarget", 5));
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = codel.UDP-Sender.delay (avg queue sojourn time, ms)
            // Cross-refs: codel.UDP-Sender.drop.<priority> (drop events), jobLag (CPU)
            // Note: CoDel drop stats are per-priority; sum all priorities.
            double drops = getCoDelDropEventCount(_context, "codel.UDP-Sender.drop.");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;

            boolean hasDrops = !Double.isNaN(drops) && drops > 5;

            // Delay approaching current target = tighten target for more aggressive dropping
            if (observed > current * 0.6 && hasDrops)
                return Math.max(_min, current - _step);

            // Active drops without high delay = early congestion signal, tighten
            if (hasDrops && observed > 2)
                return Math.max(_min, current - _step);

            // High system load = lower target to keep queues short under pressure
            if (highLoad && observed > 1)
                return Math.max(_min, current - _step);

            // Queue delay well under target (less than half) + no drops = healthy,
            // drift back toward default gradually (not toward max)
            int defaultVal = 5;
            if (observed < current * 0.3 && !hasDrops && !highLoad) {
                if (current > defaultVal)
                    return Math.max(defaultVal, current - _step);
                if (current < defaultVal)
                    return Math.min(defaultVal, current + _step);
            }

            return current;
        }
    }

    /**
     * <p>Tunes CoDel interval based on observed queue sojourn time.
     * Shorter interval = faster reaction to congestion.
     * Longer interval = smoother behavior when delay is low.
     */
    private class CodelIntervalParam extends BaseParam {

        /** <p>Creates the parameter that tunes the CoDel sliding interval. */
        CodelIntervalParam() {
            super("CODEL_INTERVAL",
                  "CoDel measurement window",
                   SUB_CONGESTION, 20, 200, 10, "codel.UDP-Sender.delay", _context);
        }

        protected void applyValue(int value) {
            codelIntervalMs = value;
            CoDelBlockingQueue.updateAllIntervals(value);
            CoDelPriorityBlockingQueue.updateAllIntervals(value);
        }

        protected int getRuntimeValue() {
            return tunedOr(codelIntervalMs, _context.getProperty("router.codelInterval", 50));
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = codel.UDP-Sender.delay (avg queue sojourn time, ms)
            // Cross-refs: codel.UDP-Sender.drop.<priority> (drop events), jobLag (CPU)
            // Note: CoDel drop stats are per-priority; sum all priorities.
            double drops = getCoDelDropEventCount(_context, "codel.UDP-Sender.drop.");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;

            boolean hasDrops = !Double.isNaN(drops) && drops > 5;

            // Active congestion with drops = shorten interval for faster reaction
            if (hasDrops && observed > 5)
                return Math.max(_min, current - _step);

            // High system load + any delay = shorten interval
            if (highLoad && observed > 2)
                return Math.max(_min, current - _step);

            // Well under default + no drops = drift back toward default (not toward max)
            int defaultVal = 50;
            if (observed < 2 && !hasDrops && !highLoad) {
                if (current > defaultVal)
                    return Math.max(defaultVal, current - _step);
                if (current < defaultVal)
                    return Math.min(defaultVal, current + _step);
            }

            return current;
        }
    }

    // ==================== Westwood Params ====================

    /**
     * <p>Tunes Westwood+ EWMA decay factor based on bandwidth stability.
     * Lower factor = faster adaptation to bandwidth changes.
     * Higher factor = smoother estimates, less jitter.
     * Uses {@code transport.sendProcessingTime} as the observed stat (proxy for RTT stability).
     */
    private class WestwoodDecayFactorParam extends BaseParam {

        /** <p>Creates the parameter that tunes the Westwood window decay factor. */
        WestwoodDecayFactorParam() {
            super("WESTWOOD_DECAY_FACTOR",
                  "Westwood EWMA smoothing",
                   SUB_CONGESTION, 2, 16, 1, "transport.sendProcessingTime", _context);
        }

        protected void applyValue(int value) {
            SimpleBandwidthEstimator.setDecayFactor(value);
            // Also set on streaming estimator via reflection
            StreamingReflector.invokeSetInt("setDecayFactor", value);
        }

        protected int getRuntimeValue() {
            return SimpleBandwidthEstimator.getDecayFactor();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = transport.sendProcessingTime (ms, proxy for RTT variability)
            // Cross-refs: sendMessageFailureLifetime (congestion), jobLag (CPU)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;

            // High send time variability + no congestion = lower factor (faster adaptation)
            if (observed > 300 && !congested && !systemBusy)
                return Math.max(_min, current - _step);

            // Low variability = raise factor (smoother EWMA estimates)
            if (observed < 200 && !congested)
                return Math.min(_max, current + _step);

            // During congestion, hold steady (don't change EWMA while network is unstable)
            return current;
        }
    }

    /**
     * <p>Band for the RED queue thresholds.
     * <p>{@code SyntheticREDQueue} builds its thresholds from the share bandwidth -
     * low at {@code bwBps / 4}, high at {@code bwBps / 2}
     * ({@code DEFAULT_LOW_THRESHOLD_DIV} / {@code DEFAULT_HIGH_THRESHOLD_DIV} there,
     * mirrored here because the band has to bracket the value the queue starts
     * with). A band that does not hold that value is not conservative, it is
     * broken: the tuner drives the threshold to the nearest bound and stays there.
     * Measured live on a 11,669KB/s outbound share, the fixed byte caps this rule
     * used to apply ({@code 131072} floor, {@code 262144} ceiling for the low
     * threshold) held it at 262,144 against a shipped 2,917,250 - the router was
     * told to start dropping at a twelfth of the queue its own bandwidth class
     * implies, and the shipped value was unreachable from either end.
     *
     * @since 0.9.72+
     */
    static final int RED_LOW_THRESHOLD_DIV = 4;

    /** <p>Divisor for the high threshold, see {@link #RED_LOW_THRESHOLD_DIV}. */
    static final int RED_HIGH_THRESHOLD_DIV = 2;

    /**
     * <p>Largest RED queue threshold the tuner will consider, in bytes.
     * <p>A ceiling, not a reservation - the queue itself is bounded by the bandwidth
     * limiter - but past this the threshold has stopped describing a queue anyone
     * can fill, and a step computed from the band width stops being a useful size.
     */
    static final int RED_THRESHOLD_CAP = 32 * 1024 * 1024;

    /**
     * <p>The low threshold a {@code SyntheticREDQueue} of this share bandwidth ships
     * with - the value the band must be able to hold.
     *
     * @param shareBps participating share bandwidth in bytes per second
     * @return the shipped threshold in bytes, at least 1
     * @since 0.9.72+
     */
    static int redShippedMinThreshold(int shareBps) {
        return Math.max(1, shareBps / RED_LOW_THRESHOLD_DIV);
    }

    /**
     * <p>The high threshold a queue of this share bandwidth ships with.
     *
     * @param shareBps participating share bandwidth in bytes per second
     * @return the shipped threshold in bytes, at least 1
     * @since 0.9.72+
     */
    static int redShippedMaxThreshold(int shareBps) {
        return Math.max(1, shareBps / RED_HIGH_THRESHOLD_DIV);
    }

    /**
     * <p>Band floor that can still reach the shipped threshold: the bandwidth-scaled
     * floor, pulled down to the shipped value whenever scaling would put the floor
     * above it.
     *
     * @param scaledFloor the bandwidth-scaled floor, in bytes
     * @param shipped the threshold the queue starts with, in bytes
     * @return the band floor in bytes, never above {@code shipped}
     * @since 0.9.72+
     */
    static int redBandFloor(int scaledFloor, int shipped) {
        return Math.min(scaledFloor, shipped);
    }

    /**
     * <p>Band ceiling that can still reach the shipped threshold: the bandwidth-scaled
     * ceiling, raised to the shipped value, capped at {@link #RED_THRESHOLD_CAP}
     * without ever cutting below the shipped value, and left at least a full step
     * above the floor so the ladder has somewhere to go.
     *
     * @param scaledCeiling the bandwidth-scaled ceiling, in bytes
     * @param shipped the threshold the queue starts with, in bytes
     * @param floor this band's floor, in bytes
     * @return the band ceiling in bytes, never below {@code shipped}
     * @since 0.9.72+
     */
    static int redBandCeiling(int scaledCeiling, int shipped, int floor) {
        int ceil = Math.max(shipped, Math.min(RED_THRESHOLD_CAP, Math.max(scaledCeiling, shipped)));
        return Math.max(ceil, floor * 2);
    }

    /**
     * <p>Step for a RED threshold band - a sixteenth of the band, so the ladder can
     * cross it in a handful of cycles instead of the hundreds a bandwidth-divided
     * step gave it on a fast router.
     *
     * @param floor the band floor in bytes
     * @param ceiling the band ceiling in bytes
     * @return the step in bytes, at least 512
     * @since 0.9.72+
     */
    static int redBandStep(int floor, int ceiling) {
        return Math.max(512, (ceiling - floor) / 16);
    }

    /**
     * <p>SyntheticREDQueue minimum queue threshold (bytes).
     * Below this queue size, no packets are dropped.
     * Increase when healthy to reduce unnecessary drops; decrease under heavy congestion.
     */
    private class REDMinThresholdParam extends BaseParam {

        /** <p>Creates the parameter that tunes the RED drop floor. */
        REDMinThresholdParam() {
            super("RED_MIN_THRESHOLD",
                  "RED min queue threshold",
                   SUB_CONGESTION, 1024, 65536, 512,
                   "bwLimiter.participatingBandwidthQueue", _context);
        }

        /**
         * <p>Scale min/max/step with share bandwidth.
         * Default = bwBps / 4; range = [bwBps/16 .. bwBps], widened at either end to
         * hold the default the queue ships with. See {@link #RED_LOW_THRESHOLD_DIV}
         * for what a band that cannot hold it does.
         * @return the default min
         */
        @Override
        protected int getDefaultMin(RouterContext ctx) {
            return redBandFloor(Math.max(1024, getShareBps(ctx) / 16),
                                redShippedMinThreshold(getShareBps(ctx)));
        }

        @Override
        protected int getDefaultMax(RouterContext ctx) {
            int share = getShareBps(ctx);
            return redBandCeiling(share, redShippedMinThreshold(share), getDefaultMin(ctx));
        }

        @Override
        protected int getDefaultStep(RouterContext ctx) {
            return redBandStep(getDefaultMin(ctx), getDefaultMax(ctx));
        }

        protected void applyValue(int value) {
            SyntheticREDQueue.updateAllMinThresholds(value);
        }

        protected int getRuntimeValue() {
            return SyntheticREDQueue.getCurrentMinThreshold();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = participating bandwidth queue (bytes) — growing = more transit load
            double drops = getAdditionalEventCount(_context, "tunnel.participatingMessageDropped");
            double overflow = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflow");
            double codelDelay = getAdditionalStat(_context, "codel.OBGW.delay");

            boolean congested = (!Double.isNaN(drops) && drops > 10) ||
                                (!Double.isNaN(overflow) && overflow > 10);
            boolean hasCapacity = Double.isNaN(drops) || drops < 1;
            boolean lowDelay = !Double.isNaN(codelDelay) && codelDelay < 1;

            // Drops present + queue building: lower threshold (drop earlier to protect downstream)
            if (congested && observed > 1000)
                return Math.max(_min, current - _step);

            // No drops, low CoDel delay, queue building slowly: raise threshold (allow bursts)
            if (hasCapacity && lowDelay && observed < 500)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>SyntheticREDQueue maximum queue threshold (bytes).
     * Above this, ALL packets are dropped (100% drop probability).
     * Should scale with bandwidth and available memory.
     */
    private class REDMaxThresholdParam extends BaseParam {

        /** <p>Creates the parameter that tunes the RED drop ceiling. */
        REDMaxThresholdParam() {
            super("RED_MAX_THRESHOLD",
                  "RED max queue threshold",
                   SUB_CONGESTION, 2048, 131072, 1024,
                   "bwLimiter.participatingBandwidthQueue", _context);
        }

        /**
         * <p>Scale min/max/step with share bandwidth.
         * Default = bwBps / 2; range = [bwBps/8 .. bwBps*2], widened at either end to
         * hold the default the queue ships with - see
         * {@link #RED_LOW_THRESHOLD_DIV} for the reason that matters.
         * @return the default min
         */
        @Override
        protected int getDefaultMin(RouterContext ctx) {
            return redBandFloor(Math.max(2048, getShareBps(ctx) / 8),
                                redShippedMaxThreshold(getShareBps(ctx)));
        }

        @Override
        protected int getDefaultMax(RouterContext ctx) {
            int share = getShareBps(ctx);
            // Doubled, with the overflow guard: a share above 1GB/s would wrap the
            // int and hand back a ceiling below the floor.
            int doubled = share > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : share * 2;
            return redBandCeiling(doubled, redShippedMaxThreshold(share), getDefaultMin(ctx));
        }

        @Override
        protected int getDefaultStep(RouterContext ctx) {
            return redBandStep(getDefaultMin(ctx), getDefaultMax(ctx));
        }

        protected void applyValue(int value) {
            SyntheticREDQueue.updateAllMaxThresholds(value);
        }

        protected int getRuntimeValue() {
            return SyntheticREDQueue.getCurrentMaxThreshold();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int minThreshold = getRuntimeValue(); // fallback
            try {
                // Read the current min threshold from the instance
                List<SyntheticREDQueue> instances = SyntheticREDQueue.getInstances();
                if (!instances.isEmpty()) {
                    minThreshold = instances.get(0).getMinThreshold();
                }
            } catch (Exception e) { /* use fallback */ }

            // Note: participatingMessageDropped is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount() for the raw count.
            double drops = getAdditionalEventCount(_context, "tunnel.participatingMessageDropped");
            boolean hardDrops = !Double.isNaN(drops) && drops > 50;

            // Hard drops occurring: raise max threshold (allow deeper queue before 100% drop)
            if (hardDrops)
                return Math.min(_max, current + _step);

            // Queue healthy, no hard drops: lower max toward 2x min (tighter bound)
            if (Double.isNaN(drops) || drops == 0) {
                int target = Math.max(minThreshold * 2, _min);
                if (current > target)
                    return Math.max(target, current - _step);
            }

            return current;
        }
    }

    /**
     * <p>SyntheticREDQueue maximum drop probability.
     * Controls how aggressively RED drops when queue is between min and max thresholds.
     * Higher = more aggressive drops under congestion; lower = gentler, buffer-heavy.
     */
    private class REDMaxDropProbParam extends BaseParam {

        /** <p>Creates the parameter that caps the RED drop probability. */
        REDMaxDropProbParam() {
            // Convert float probability to integer micro-units for BaseParam (long integer type)
            // 0.005f = 5000 micro-units, min 100 (0.01%), max 50000 (5%), step 1000
            super("RED_MAX_DROP_PROB",
                  "RED max drop probability",
                   SUB_CONGESTION, 100, 50000, 1000,
                   "tunnel.participatingMessageDropped", _context);
        }

        protected void applyValue(int value) {
            float prob = value / 1_000_000.0f;
            SyntheticREDQueue.updateAllMaxDropProbability(prob);
        }

        protected int getRuntimeValue() {
            float prob = SyntheticREDQueue.getCurrentMaxDropProbability();
            return Math.round(prob * 1_000_000);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.participatingMessageDropped event count
            double overflow = getAdditionalEventCount(_context, "tunnel.dropGatewayOverflow");
            double codelDelay = getAdditionalStat(_context, "codel.OBGW.delay");
            boolean systemBusy = !Double.isNaN(overflow) && overflow > 10;

            // Heavy drops + CoDel delay rising: increase drop probability (drop harder)
            if (!Double.isNaN(observed) && observed > 20 && !Double.isNaN(codelDelay) && codelDelay > 3)
                return Math.min(_max, current + _step);

            // Some drops with moderate delay: mild increase (early congestion signal)
            if (!Double.isNaN(observed) && observed > 5 && !Double.isNaN(codelDelay) && codelDelay > 1)
                return Math.min(_max, current + _step);

            // Active traffic with measurable CoDel queuing: converge toward _max / 10
            // This prevents the always-decrease drift when traffic is flowing
            // but RED drops haven't happened yet (drop prob too low to cause them)
            int convergeTarget = _max / 10;
            if (!Double.isNaN(codelDelay) && codelDelay > 0.2 &&
                (Double.isNaN(observed) || observed < 5)) {
                if (current > convergeTarget)
                    return Math.max(convergeTarget, current - _step);
                if (current < convergeTarget)
                    return Math.min(convergeTarget, current + _step);
                return current;
            }

            // No drops, very low delay: decrease probability (buffer more gently)
            if ((Double.isNaN(observed) || observed == 0) && !systemBusy)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    // =====================================================================
    // Buffer & Thread params
    // =====================================================================

    /**
     * <p>X25519 key precalculation minimum pool size.
     * Scales up when usage is high, scales down when idle.
     */
    private class XDHPreCalcMinParam extends BaseParam {

        /** <p>Creates the parameter that tunes the minimum precomputed X25519 key pairs. */
        XDHPreCalcMinParam() {
            super("crypto.x25519.precalcMin", "Min precomputed X25519 key pairs",
                  SUB_CRYPTO,

                  XDH_PRECALC_MIN, XDH_PRECALC_MAX, 8, "crypto.XDHUsed", _context);
        }

        protected void applyValue(int value) {
            X25519KeyFactory f = X25519KeyFactory.getInstance();
            if (f != null) f.setMinSize(value);
        }

        protected int getRuntimeValue() {
            X25519KeyFactory f = X25519KeyFactory.getInstance();
            return f != null ? f.getMinSize() : _min;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            // Clamp to bounds first — config may have stale value beyond current range
            int current = Math.min(Math.max(getRuntimeValue(), _min), _max);
            // observed = crypto.XDHUsed event count (key consumption per period)
            // Cross-refs: crypto.XDHEmpty (empty pool events — the only trigger to grow),
            //             jobLag (CPU pressure), memory pressure, system load
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double empties = getAdditionalStat(_context, "crypto.XDHEmpty");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean poolEmptying = !Double.isNaN(empties) && empties > 0;

            // Severe memory pressure: shrink fast
            if (memPressure > 0.85)
                return Math.max(_min, current - _step * 2);

            // Pool is emptying under load = grow to absorb demand
            if (poolEmptying && !highLoad && memPressure < 0.7) {
                int step = (memPressure < 0.5 && sysLoad < 40) ? _step * 2 : _step;
                return Math.min(_max, current + step);
            }

            // Pool emptying under memory pressure = hold
            if (poolEmptying)
                return current;

            // Not emptying + idle or loaded = shrink toward factory default
            if (!poolEmptying && (highLoad || memPressure > 0.6 || systemBusy))
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>EDH (Elligator2) key precalculation minimum pool size.
     * Scales up only when pool is emptying, scales down when idle.
     */
    private class EDHPreCalcMinParam extends BaseParam {

        /** <p>Creates the parameter that tunes the minimum precomputed EDH key pairs. */
        EDHPreCalcMinParam() {
            super("crypto.edh.precalcMin", "Min precomputed EDH key pairs",
                  SUB_CRYPTO,

                  EDH_PRECALC_MIN, EDH_PRECALC_MAX, 8, "crypto.EDHUsed", _context);
        }

        protected void applyValue(int value) {
            net.i2p.router.crypto.ratchet.Elg2KeyFactory f = net.i2p.router.crypto.ratchet.Elg2KeyFactory.getInstance();
            if (f != null) f.setMinSize(value);
        }

        protected int getRuntimeValue() {
            net.i2p.router.crypto.ratchet.Elg2KeyFactory f = net.i2p.router.crypto.ratchet.Elg2KeyFactory.getInstance();
            return f != null ? f.getMinSize() : _min;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = Math.min(Math.max(getRuntimeValue(), _min), _max);
            // observed = crypto.EDHUsed event count (key consumption per period)
            // Cross-refs: crypto.EDHEmpty (empty pool events — the only trigger to grow),
            //             jobLag, memory pressure, system load
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double empties = getAdditionalStat(_context, "crypto.EDHEmpty");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean poolEmptying = !Double.isNaN(empties) && empties > 0;

            if (memPressure > 0.85)
                return Math.max(_min, current - _step * 2);

            if (poolEmptying && !highLoad && memPressure < 0.7) {
                int step = (memPressure < 0.5 && sysLoad < 40) ? _step * 2 : _step;
                return Math.min(_max, current + step);
            }

            if (poolEmptying)
                return current;

            if (!poolEmptying && (highLoad || memPressure > 0.6 || systemBusy))
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>ML-KEM key precalculation minimum pool size.
     */
    private class MLKEMPreCalcMinParam extends BaseParam {

        /** <p>Creates the parameter that tunes the minimum precomputed ML-KEM key pairs. */
        MLKEMPreCalcMinParam() {
            super("crypto.mlkem.precalcMin", "Min precomputed ML-KEM key pairs",
                  SUB_CRYPTO,

                  // The factory caps the pool at its byte budget, not at HARD_MAX, so
                  // the tuner must not offer a floor above it.
                  MLKEM_PRECALC_MIN, mlkemPreCalcMax(),
                  64, "crypto.MLKEMEmpty", _context);
        }

        protected void applyValue(int value) {
            net.i2p.router.crypto.pqc.MLKEMKeyFactory f = net.i2p.router.crypto.pqc.MLKEMKeyFactory.getInstance();
            if (f != null) f.setMinSize(value);
        }

        protected int getRuntimeValue() {
            net.i2p.router.crypto.pqc.MLKEMKeyFactory f = net.i2p.router.crypto.pqc.MLKEMKeyFactory.getInstance();
            return f != null ? f.getMinSize() : _min;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = Math.min(Math.max(getRuntimeValue(), _min), _max);
            // observed = crypto.MLKEMEmpty event count (queue empty events per period)
            // Cross-refs: crypto.MLKEMUsed (key consumption rate), jobLag (CPU), memory pressure, system load
            // Note: MLKEMUsed is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount() for the raw count.
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double used = getAdditionalEventCount(_context, "crypto.MLKEMUsed");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            double memPressure = getMemoryPressure();
            boolean highUsage = !Double.isNaN(used) && used > 10;

            // Severe memory pressure: shrink fast
            if (memPressure > 0.85)
                return Math.max(_min, current - _step * 2);

            // Pool emptying under high usage = grow aggressively to absorb demand
            if (observed > 0 && highUsage && !highLoad && memPressure < 0.7)
                return Math.min(_max, current + _step * 2);

            // Pool emptying under load = grow to absorb demand
            if (observed > 0 && !highLoad && memPressure < 0.7) {
                int step = (memPressure < 0.5 && sysLoad < 40) ? _step * 2 : _step;
                return Math.min(_max, current + step);
            }

            // Pool emptying under memory pressure = hold
            if (observed > 0)
                return current;

            // Not emptying + idle or loaded = shrink toward factory default
            if (observed == 0 && (highLoad || memPressure > 0.6 || systemBusy))
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>NTCP send finisher queue capacity. Scales with send path load.
     * <p>Primary signal: {@code ntcp.sendTime} (ms). Cross-refs:
     * {@code ntcp.writeQueueFull}, {@code ntcp.sendQueueSize},
     * {@code jobQueue.jobLag}.
     * <p>Increases when the send path is congested - high send time plus queue
     * buildup. Decreases when the send path is fast and the queue is empty.
     *
     * @since 0.9.70+
     */
    private class NTCPQueueCapacityParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP send queue capacity. */
        NTCPQueueCapacityParam() {
            super("ntcp.sendFinisher.queueCapacity", "NTCP send queue capacity",
                  SUB_TRANSPORT,

                  256, 16384, 256, "ntcp.sendTime", _context);
        }

        protected void applyValue(int value) {
            NTCPTransport.setSendFinisherQueueCapacity(value);
        }

        protected int getRuntimeValue() {
            return NTCPTransport.getSendFinisherQueueCapacity();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = ntcp.sendTime (ms, message lifetime in finisher pipeline)
            // Cross-refs: jobLag (CPU), transit OutBps (bandwidth load),
            //             ntcp.sendFinisher.queueSize, ntcp.writeQueueFull
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double transitBps = getAdditionalStat(_context, "tunnel.participating OutBps");
            double hourlyBps = getAdditionalStatHourly(_context, "tunnel.participating OutBps");
            double writeQueueFull = getAdditionalStat(_context, "ntcp.writeQueueFull");
            double finisherQ = getAdditionalStat(_context, "ntcp.sendFinisher.queueSize");
            double memPressure = getMemoryPressure();

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean heavyTransit = !Double.isNaN(transitBps) && transitBps > getHeavyTransitThreshold(_context);
            boolean sustainedHeavyTransit = !Double.isNaN(hourlyBps) && hourlyBps > getSustainedHeavyTransitThreshold(_context);
            boolean queueOverflow = !Double.isNaN(writeQueueFull) && writeQueueFull > 0;
            boolean sendSlow = observed > 100;
            boolean finisherBacklog = !Double.isNaN(finisherQ) && finisherQ > 200;

            // Send slow or queue full or finisher backlog + CPU headroom = increase
            if ((sendSlow || queueOverflow || finisherBacklog) && !systemBusy)
                return Math.min(_max, current + _step);

            // Proactive growth: heavy transit + headroom
            if (!systemBusy && memPressure < 0.7 && (heavyTransit || sustainedHeavyTransit))
                return Math.min(_max, current + _step);

            // Idle: send fast + no backlog + no transit = shrink
            if (observed < 30 && !queueOverflow && !finisherBacklog
                && !heavyTransit && !sustainedHeavyTransit && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>UDP packet handler thread count. Dynamically adjusts based on
     * packet processing latency and transit load.
     * <p>Primary signal: {@code udp.pushTime}, the milliseconds to push a packet
     * to a handler. Cross-refs: {@code tunnel.participating InBps},
     * {@code jobQueue.jobLag}, system load, memory pressure.
     * <p>Increases when push time is high and CPU/system have headroom.
     * Decreases when push time is low and no heavy transit. Supports
     * dynamic thread addition/removal via the UDP packet handler's
     * adjustThreads().
     *
     * @since 0.9.70+
     */
    private class UDPHandlerThreadsParam extends BaseParam {

        /** <p>Creates the parameter that caps the UDP packet handler threads. */
        UDPHandlerThreadsParam() {
            super("udp.packetHandler.maxThreads", "Max UDP packet handler threads",
                  SUB_TRANSPORT,

                  2, 16, 1, "udp.pushTime", _context);
            _cpuDriven = true;
        }

        protected void applyValue(int value) {
            UDPTransport.setPacketHandlerMaxThreads(value);
            Transport udp = _context.commSystem().getTransports().get(UDPTransport.STYLE);
            if (udp instanceof UDPTransport) ((UDPTransport) udp).adjustPacketHandlerThreads();
        }

        protected int getRuntimeValue() {
            return UDPTransport.getPacketHandlerMaxThreads();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int reclaimed = reclaimIfIdleWindowed(getPacketHandlerUtilization(_context), current, _min, 0.05);
            return combineReclaim(reclaimed, packetHandlerDemandTarget(observed, current), current);
        }

        /**
         * <p>Demand ladder for UDP packet handler threads - queue, latency and CPU signals.
         *
         * @param observed the primary signal, NaN when it recorded no events
         * @param current the runtime thread count
         * @return the thread count the demand signals ask for
         */
        private int packetHandlerDemandTarget(double observed, int current) {
            // observed = udp.pushTime (avg time to push packet to handler, ms)
            // Cross-refs: transit InBps, jobLag (CPU), memory,
            //             udp.outboundQueueDepth (outbound pressure)
            // CPU saturation trigger: handlers pegging >= 75% of a core, growing
            // +1/+2/+3 with severity, immediate on >= 200%. Checked before latency
            // signals — a pegged stage that keeps queues short never fires them.
            boolean headroom = cpuHeadroom();
            int cap = peerScaledCap(getUDPTransport(), _min, _max, 512);
            int growth = stageGrowth("UDPPktH");
            if (growth > 0 && headroom && current < cap)
                return Math.min(cap, current + growth);
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double queueDepth = getAdditionalStat(_context, "udp.outboundQueueDepth");
            boolean highLoad = !headroom;
            double memPressure = getMemoryPressure();

            boolean heavyTransit = !Double.isNaN(transitBps) && transitBps > getHeavyTransitThreshold(_context);
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean deepQueue = !Double.isNaN(queueDepth) && queueDepth > 2000;

            // Utilization: ratio of handlers actively processing vs max
            double utilization = getPacketHandlerUtilization(_context);
            boolean lowUtilization = !Double.isNaN(utilization) && utilization < 0.2;

            // Idle: shrink first — handlers keeping up fine means threads are wasted.
            // Transit volume is irrelevant for shrink; only handler load matters.
            // Use utilization (not push-time) as the demand signal so parked
            // threads are reclaimed whenever handler load is genuinely low, even
            // if a small steady trickle keeps push-time above zero.
            if (lowUtilization && current > _min)
                return Math.max(_min, current - 1);

            // Deep outbound queue = add threads (process acks faster to drain)
            if (deepQueue && !systemBusy && !highLoad && memPressure < 0.7)
                return Math.min(cap, current + 1);

            // Any push time pressure + no CPU = add threads (max throughput)
            if (!Double.isNaN(observed) && observed > 10 && !systemBusy && !highLoad)
                return Math.min(cap, current + 1);

            // Heavy transit + headroom = add threads proactively
            if (heavyTransit && !systemBusy && !highLoad && memPressure < 0.7)
                return Math.min(cap, current + 1);

            // No downstream-queue term: SSU2 reassembles and delivers inside the
            // peer state, so nothing is ever handed to the message-receiver queue
            // these rules used to read, and a depth taken from it is always zero.
            return current;
        }
    }

    /**
     * <p>SSU2 sent-messages cleanup interval. Lower = more aggressive cleanup
     * of unacked packet tracking, preventing _sentMessages backlog.
     */
    private class SentMessagesCleanTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the SSU2 sent-message ACK sweep interval. */
        SentMessagesCleanTimeParam() {
            super("udp.peer.sentMessagesCleanTime", "SSU2 sent-messages ACK sweep interval",
                  SUB_TRANSPORT,

                  2000, 300000, 5000, "udp.sentMessagesDepth", _context);
        }

        protected void applyValue(int value) {
            PeerState.setSentMessagesCleanTime(value);
        }

        protected int getRuntimeValue() {
            return (int) PeerState.getSentMessagesCleanTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sentMessagesDepth (avg pending-ACK entries across peers)
            // Cross-refs: udp.peerCount (total connections), udp.peerExpired (expiration rate),
            //             jobLag (CPU), tunnel.buildSuccessRate (network health)
            double peerCount = getAdditionalStat(_context, "udp.peerCount");
            double expired = getAdditionalStat(_context, "udp.peerExpired");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            boolean manyPeers = !Double.isNaN(peerCount) && peerCount > 500;
            boolean deepBacklog = !Double.isNaN(observed) && observed > 50;
            boolean lowExpiry = !Double.isNaN(expired) && expired < 10;
            boolean cpuFree = Double.isNaN(jobLag) || jobLag < 20;
            boolean memOk = memPressure < 0.75;
            boolean memCritical = memPressure > 0.85;

            // Memory critical: aggressive cleanup regardless
            if (memCritical)
                return Math.max(_min, current - _step * 2);

            // Deep backlog + low expiry = cleanup isn't keeping up, accelerate
            if (deepBacklog && lowExpiry && cpuFree && memOk)
                return Math.max(_min, current - _step);

            // Many peers + backlog = accelerate cleanup
            if (manyPeers && deepBacklog && cpuFree)
                return Math.max(_min, current - _step);

            // Clean backlog resolved, ease up to save CPU
            if (!deepBacklog && !manyPeers && current < _defaultValue)
                return Math.min(_defaultValue, current + _step);

            // Deep backlog but CPU pressure — can't clean faster without harming sends
            if (deepBacklog && !cpuFree)
                return current;

            return current;
        }
    }

    /**
     * <p>Outbound message expiration timeout. Shorter = messages fail faster,
     * preventing OutboundMessageState + OutNetMessage pileup behind stuck peers.
     */
    private class OutboundMsgExpirationParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the outbound message expiration timeout. */
        OutboundMsgExpirationParam() {
            super("udp.peer.outboundMsgExpiration", "Outbound message expiration timeout",
                  SUB_TRANSPORT,

                  5000, 300000, 5000, "udp.peerCount", _context);
        }

        protected void applyValue(int value) {
            PeerState.setOutboundMsgExpiration(value);
        }

        protected int getRuntimeValue() {
            return (int) PeerState.getOutboundMsgExpiration();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.peerCount (total SSU connections)
            // Cross-refs: udp.sentMessagesDepth, udp.peerExpired, memPressure, jobLag
            double sentDepth = getAdditionalStat(_context, "udp.sentMessagesDepth");
            double expired = getAdditionalStat(_context, "udp.peerExpired");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            boolean manyPeers = !Double.isNaN(observed) && observed > 500;
            boolean deepSent = !Double.isNaN(sentDepth) && sentDepth > 50;
            boolean highExpiry = !Double.isNaN(expired) && expired > 50;
            boolean cpuFree = Double.isNaN(jobLag) || jobLag < 20;
            boolean memOk = memPressure < 0.75;
            boolean memCritical = memPressure > 0.85;

            // Memory critical: shortest expiration to drain queues fast
            if (memCritical)
                return Math.max(_min, current - _step * 2);

            // Many peers + deep sent-messages = expire messages faster to shed load
            if (manyPeers && deepSent && cpuFree && memOk)
                return Math.max(_min, current - _step);

            // High expiry rate means messages are timing out anyway — accelerate
            if (highExpiry && cpuFree)
                return Math.max(_min, current - _step);

            // Back to normal: restore default
            if (!manyPeers && !deepSent && current < _defaultValue)
                return Math.min(_defaultValue, current + _step);

            return current;
        }
    }

    /**
     * <p>Per-peer outbound message queue size.
     * Scales with peer count and network load.
     */
    private class PeerOutboundQueueParam extends BaseParam {

        /** <p>Creates the parameter that caps router outbound messages per peer. */
        PeerOutboundQueueParam() {
            super("router.peerOutboundQueueSize", "Max router outbound messages (per peer)",
                  SUB_ROUTER,

                  50, 2000, 50, "peer.activeProfileCount", _context);
        }

        protected void applyValue(int value) {
            PeerState.setOutboundQueueSize(value);
        }

        protected int getRuntimeValue() {
            int v = PeerState.getOutboundQueueSize(_context, 0);
            return v > 0 ? v : _min;
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = peer.activeProfileCount (active profiles in RAM)
            // Cross-refs: udp.rejectConcurrentActive (rejections), jobLag, memory,
            //             udp.outboundQueueDepth (outbound pressure)
            double rejections = getAdditionalStat(_context, "udp.rejectConcurrentActive");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double hourlyRejections = getAdditionalStatHourly(_context, "udp.rejectConcurrentActive");
            double queueDepth = getAdditionalStat(_context, "udp.outboundQueueDepth");
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasRejections = !Double.isNaN(rejections) && rejections > 0;
            boolean sustainedRejections = !Double.isNaN(hourlyRejections) && hourlyRejections > 5;
            boolean manyPeers = observed > 500;
            boolean deepQueue = !Double.isNaN(queueDepth) && queueDepth > 2000;

            // Deep queue + headroom = increase cap to avoid throttling
            if (deepQueue && !systemBusy && !highLoad && memPressure < 0.5)
                return Math.min(_max, current + _step);

            // Rejections + headroom = increase queue
            if ((hasRejections || sustainedRejections) && !systemBusy && !highLoad)
                return Math.min(_max, current + _step);

            // Many peers + no rejections + headroom: grow proactively
            if (manyPeers && !hasRejections && !systemBusy && !highLoad && memPressure < 0.5)
                return Math.min(_max, current + Math.max(1, _step / 2));

            // Few peers + no rejections + headroom = shrink (save memory)
            if (!manyPeers && !hasRejections && !systemBusy && !highLoad)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    // =====================================================================
    // Router Core params
    // =====================================================================

    /**
     * <p>Transit message throttle factor.
     * Controls how aggressively transit messages are dropped under bandwidth pressure.
     */
    private class TransitThrottleFactorParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes how aggressively transit load is throttled. */
        TransitThrottleFactorParam() {
            super("router.transitThrottleFactor", "Transit throttle aggressiveness",
                  SUB_ROUTER,

                  50, 100, 5, "tunnel.participating InBps", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setTransitThrottleFactor(value / 100.0f);
        }

        protected int getRuntimeValue() {
            return (int)(TunnelDispatcher.getTransitThrottleFactor(_context, 0.95f) * 100);
        }

        protected double getObservedStat(RouterContext ctx) {
            // Primary: tunnel.participating InBps (transit bandwidth)
            // Fallback: transport.sendProcessingTime (latency proxy)
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs != null) {
                Rate rate = rs.getRate(STAT_PERIOD);
                if (rate != null && rate.getLastEventCount() > 0) return rate.getAverageValue();
            }
            RateStat fb = _context.statManager().getRate("transport.sendProcessingTime");
            if (fb != null) {
                Rate rate = fb.getRate(STAT_PERIOD);
                if (rate != null && rate.getLastEventCount() > 0) return rate.getAverageValue();
            }
            return Double.NaN;
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int maxBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1024;
            if (maxBps <= 0) return current;

            // Check if primary stat (participating InBps) has events
            RateStat primaryRs = _context.statManager().getRate(_statName);
            Rate primaryRate = primaryRs != null ? primaryRs.getRate(STAT_PERIOD) : null;
            boolean hasTransitTraffic = primaryRate != null && primaryRate.getLastEventCount() > 0;

            double usagePct;
            if (hasTransitTraffic) {
                // observed = participating InBps; factor = fraction of transit KEPT
                usagePct = observed / maxBps;
            } else {
                // No transit traffic — observed is sendProcessingTime (latency)
                // Map latency to usage: <50ms = low usage, >200ms = high usage
                usagePct = observed < 50 ? 0.1 : observed < 200 ? 0.5 : 0.8;
            }

            // Cross-refs: buildSuccessRate (network health), sendMessageFailureLifetime (congestion),
            //             participatingMessageCountAvgPerTunnel (per-tunnel load)
            // Hourly trend: confirm bandwidth usage trend isn't just a short-term spike
            double buildSuccess = getBuildSuccessRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double hourlyBps = getAdditionalStatHourly(_context, _statName);
            double msgsPerTunnel = getAdditionalStat(_context, "tunnel.participatingMessageCountAvgPerTunnel");

            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // Confirm high usage is a sustained trend, not just a spike
            boolean sustainedHighUsage = !Double.isNaN(hourlyBps) && hourlyBps / maxBps > 0.6;
            boolean perTunnelHigh = !Double.isNaN(msgsPerTunnel) && msgsPerTunnel > 200;

            // High bandwidth usage + network healthy = increase throttle (manage load proactively)
            // Require sustained trend to avoid over-reacting to brief spikes
            if (usagePct > 0.7 && networkHealthy && sustainedHighUsage)
                return Math.min(_max, current + _step);

            // Per-tunnel load high + congestion = increase throttle (each tunnel is overloaded)
            if (perTunnelHigh && congested)
                return Math.min(_max, current + _step);

            // Low bandwidth usage = decrease throttle (we have room, accept more transit)
            if (usagePct < 0.3 && !congested && !perTunnelHigh)
                return Math.max(_min, current - _step);

            // Congested but low usage = don't change (something else is wrong)
            return current;
        }
    }

    /**
     * <p>Threshold for the message-processing-latency transit throttle
     * ({@code router.defaultProcessingTimeThrottle}, read by RouterThrottleImpl). When
     * the 1-minute sendProcessingTime average stays above this for the sustain
     * window, tunnel requests are rejected as transient overload.
     * <p>
     * The target tracks the router's *stable* processing baseline, the 10-minute
     * average, not the live spiking value, so a router that routinely runs at
     * higher latency raises its own threshold instead of throttling on its
     * normal recoverable load — while a router under genuine, sustained
     * congestion still trips the throttle. Floor/ceiling keep protection on.
     */
    private class MessageProcessingThrottleParam extends BaseParam {

        /** <p>Creates the parameter that tunes the message processing time throttle in ms. */
        MessageProcessingThrottleParam() {
            super("router.defaultProcessingTimeThrottle", "Message processing throttle (ms)",
                  SUB_ROUTER,

                  2000, 8000, 500, "transport.sendProcessingTime", _context);
        }

        protected void applyValue(int value) {
            RouterThrottleImpl.setMaxProcessingTime(value);
        }

        protected int getRuntimeValue() {
            return RouterThrottleImpl.getMaxProcessingTimeTuned(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            // Stable baseline: 10-minute average of sendProcessingTime. Avoids
            // ratcheting the threshold up to match a transient spike.
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(RateConstants.TEN_MINUTES);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>The raw target the formula produces, recorded as a rate stat.
         *
         * <p>This exists because the units of the Tuner's raw integers were only
         * ever inferred: the logged clamp showed target 1500 against min 2000, and
         * observed 38-55 ms, and those two are consistent with 0.1 ms units, which
         * make the min 200 ms, or with ms units and a different reading, but not
         * with both at once. A stat whose value is the target as computed settles it
         * from the next window instead of another round of inference.
         *
         * @since 0.9.71+
         */
        private static final String THROTTLE_TARGET_STAT =
            "router.defaultProcessingTimeThrottleTarget";

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // Target ~4x the stable baseline, so the throttle only fires on
            // latency well above normal operation.
            int target = (int) (observed * 4);
            _context.statManager().addRateData(THROTTLE_TARGET_STAT, target);
            // Hysteresis: leave alone when already close to target.
            if (current >= target - _step && current <= target + _step)
                return current;
            return clamp(current, target, _step);
        }
    }

    /**
     * <p>Tunnel rejection curve steepness. Higher exponent = sharper transition
     * from accepting to rejecting.
     * <p>Primary signal: {@code tunnel.buildSuccessRate}. Cross-refs:
     * {@code tunnel.concurrentBuilds}, {@code transport.sendMessageFailureLifetime}.
     * <p>Increases when build success drops (reject tunnels more aggressively).
     * Decreases when builds succeed consistently (accept more tunnels).
     *
     * @since 0.9.70+
     */
    private class ThrottleRejectExponentParam extends BaseParam {

        /** <p>Creates the parameter that tunes the steepness of the rejection curve. */
        ThrottleRejectExponentParam() {
            super("router.throttleRejectExponent", "Rejection curve steepness",
                  SUB_ROUTER,

                  // The read path clamps to the throttle's own validity window, so a
                  // target outside it lands back on the current value and the param
                  // reads as one that will not take effect.
                  RouterThrottleImpl.throttleRejectExponentMin(),
                  RouterThrottleImpl.throttleRejectExponentMax(),
                  1, "tunnel.buildSuccessRate", _context);
        }

        protected void applyValue(int value) {
            RouterThrottleImpl.setThrottleRejectExponent(value);
        }

        protected int getRuntimeValue() {
            return RouterThrottleImpl.getThrottleRejectExponent(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = build success ratio (0.0-1.0)
            // Cross-refs: concurrentBuilds (storm), participating InBps (load)
            // Hourly trend: confirm build success trend isn't just a short-term dip
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double hourlySuccess = buildSuccessFraction(getAdditionalStatHourly(_context, _statName));

            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;
            boolean heavyLoad = !Double.isNaN(transitBps) && transitBps > 80000;
            // Confirm sustained low success rate
            boolean sustainedLowSuccess = buildsWeak(hourlySuccess);

            // Build storm = hold steady (don't change rejection curve mid-storm)
            if (buildStorm) return current;

            // High success + low load = increase exponent (sharper cutoff, can be aggressive)
            if (buildsStrong(observed) && !heavyLoad)
                return Math.min(_max, current + _step);

            // Low success = decrease exponent (gentler rejection curve, less abrupt)
            // Require sustained trend to avoid over-reacting to brief dips
            if (buildsUnusable(observed) && sustainedLowSuccess)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Per-tunnel BWE divisor.
     * Controls how much bandwidth each transit tunnel gets.
     * Lower divisor = more bandwidth per tunnel = more aggressive transit.
     * Higher divisor = less bandwidth per tunnel = conservative transit.
     * Auto-scales with capacity: lower when spare, higher when near limits.
     */
    private class PerTunnelBweDivisorParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that divides bandwidth estimates across tunnels. */
        PerTunnelBweDivisorParam() {
            // Cap at 40 so even on high-bandwidth routers each tunnel gets ≥2.5% of share.
            // Higher values starve individual tunnels — the per-tunnel floor does not compensate.
            super("router.tunnel.perTunnelBweDivisor", "Per-tunnel bandwidth divisor",
                  SUB_TRANSIT,

                  2, 40, 2, "tunnel.participating InBps", _context);
        }

        protected void applyValue(int value) {
            TunnelDispatcher.setPerTunnelBweDivisor(value);
        }

        protected int getRuntimeValue() {
            return TunnelDispatcher.getPerTunnelBweDivisor(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int maxBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1024;
            if (maxBps <= 0) return current;
            double usagePct = observed / maxBps;

            double buildSuccess = getBuildSuccessRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");

            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;

            // Scale divisor with actual tunnel count: share / numTunnels
            // When spare capacity: lower divisor = each tunnel gets more bandwidth
            if (usagePct < 0.1 && networkHealthy && !congested && !systemBusy && numTunnels > 0) {
                // Target: share / numTunnels (each tunnel gets fair share)
                int targetDivisor = Math.max(10, Math.min(_max, maxBps / Math.max(numTunnels, 1)));
                if (targetDivisor < current)
                    return Math.max(_min, current - _step);
                if (targetDivisor > current)
                    return Math.min(_max, current + _step);
                return current;
            }

            // Heavy load: increase divisor (each tunnel gets less)
            // But NOT during build storms — congestion is temporary, divisor will recover
            if ((usagePct > 0.5 || congested || systemBusy) && !buildStorm)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Tunnel growth factor for probabilistic acceptance.
     * Higher factor = more tunnels accepted before throttling kicks in.
     * Lower factor = throttle sooner when growing fast.
     * Relaxes when capacity is available.
     */
    private class TunnelGrowthFactorParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes how far tunnels may grow past their share. */
        TunnelGrowthFactorParam() {
            super("router.tunnelGrowthFactor", "Tunnel growth tolerance",
                  SUB_TRANSIT,

                  10, 100, 5, "tunnel.participating InBps", _context);
        }

        protected void applyValue(int value) {
            RouterThrottleImpl.setTunnelGrowthFactor(value / 10.0d);
        }

        protected int getRuntimeValue() {
            return (int)(RouterThrottleImpl.getTunnelGrowthFactorTuned(_context) * 10);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int maxBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1024;
            if (maxBps <= 0) return current;
            double usagePct = observed / maxBps;

            double buildSuccess = getBuildSuccessRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;

            // Spare capacity + healthy: increase factor (accept more aggressively)
            if (usagePct < 0.1 && networkHealthy && !congested && !systemBusy)
                return Math.min(_max, current + _step);

            // Heavy load or congested: decrease factor (throttle sooner)
            if (usagePct > 0.5 || congested || systemBusy)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Transit usage below this fraction of the cap means the cap is idle, and it
     * walks back toward the configured value.
     */
    private static final double LOW_TRANSIT_UTILIZATION = 0.25;
    /** <p>Transit usage above this fraction of the cap is worth raising the cap for. */
    private static final double CAPACITY_HEADROOM_FRACTION = 0.5;
    /** <p>Transit usage above this fraction of the cap raises it at twice the step. */
    private static final double CAPACITY_PRESSURE_FRACTION = 0.7;
    /** <p>Heap pressure above which the transit cap is reduced. */
    private static final double MEMORY_PRESSURE_REDUCE = 0.9;

    /**
     * <p>One tuning pass for the cap on the tunnels this router offers for transit.
     * <p>
     * The cap is raised when the tunnels actually in use approach it, which is a
     * peer-driven signal, and it used to be lowered only under heap pressure
     * above 90%. A router that carried heavy transit once kept the raised cap for
     * the rest of the session however quiet it became. It now walks back toward
     * the configured value while transit usage stays well under it — the count is
     * the ten-minute average, so that is a settled reading and not one quiet
     * minute. The walk only starts above the configured value and stops there:
     * the tuner may raise the cap for transit it is carrying and give it back when
     * that transit goes away, and only heap pressure takes it under the
     * configured value, to the range minimum.
     *
     * @param current the cap as it stands
     * @param min range minimum, reachable only under heap pressure
     * @param defaultValue the cap the operator configured
     * @param max range maximum, the ceiling the cap may be raised to
     * @param step size of one move
     * @param tunnelCount transit tunnels in use, from the ten-minute average
     * @param networkHealthy true if builds are succeeding
     * @param congested true if sends have been failing for a long time
     * @param systemBusy true if the job queue is lagging
     * @param memPressure used heap over max heap, 0 to 1
     * @return the value to move the cap to
     * @since 0.9.72+
     */
    static int participatingTunnelsTarget(int current, int min, int defaultValue, int max, int step,
                                          double tunnelCount, boolean networkHealthy, boolean congested,
                                          boolean systemBusy, double memPressure) {
        double countPct = current > 0 ? tunnelCount / current : 0;

        // Transit tunnels are provisioned by peers — max is capacity, not a target.
        // Scale up when approaching capacity and healthy.
        if (countPct > CAPACITY_PRESSURE_FRACTION && networkHealthy && !congested && !systemBusy) {
            return Math.min(max, current + step * 2);
        }
        if (countPct > CAPACITY_HEADROOM_FRACTION && networkHealthy && !congested && !systemBusy) {
            return Math.min(max, current + step);
        }

        // Heap pressure is the only thing that takes the cap below the configured value
        if (memPressure > MEMORY_PRESSURE_REDUCE) {
            return Math.max(min, current - step);
        }

        // Quiet transit: give back the headroom a busy stretch bought. A cap the
        // operator set, or one heap pressure took under it, is left where it is.
        if (countPct < LOW_TRANSIT_UTILIZATION && current > defaultValue) {
            return Math.max(defaultValue, current - step);
        }

        return current;
    }

    /**
     * <p>Max participating tunnels.
     * Master knob for transit capacity.
     */
    private class MaxParticipatingTunnelsParam extends BaseParam {

        /** <p>Creates the parameter that caps the tunnels used for transit. */
        MaxParticipatingTunnelsParam() {
            super("router.maxParticipatingTunnels", "Max transit tunnels",
                  SUB_ROUTER,

                  500, 20000, 500, "tunnel.participating InBps", _context);
        }

        /**
         * <p>The cap is raised by transit peers asking for tunnels, so a raised cap
         * in autotune.config records how much transit one session carried, not
         * what this router can carry. The next session starts from the configured
         * value and raises it again if the transit is really there.
         *
         * @return false, so the cap a previous session persisted is skipped and
         *         this one starts from the configured value
         * @since 0.9.72+
         */
        protected boolean restorePersistedValue() {
            return false;
        }

        protected void applyValue(int value) {
            RouterThrottleImpl.setDefaultMaxTunnels(value);
        }

        protected int getRuntimeValue() {
            return RouterThrottleImpl.getDefaultMaxTunnels();
        }

        protected double getObservedStat(RouterContext ctx) {
            // Primary: tunnel.participating InBps
            // Fallback: transport.sendProcessingTime
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs != null) {
                Rate rate = rs.getRate(STAT_PERIOD);
                if (rate != null && rate.getLastEventCount() > 0) return rate.getAverageValue();
            }
            RateStat fb = _context.statManager().getRate("transport.sendProcessingTime");
            if (fb != null) {
                Rate rate = fb.getRate(STAT_PERIOD);
                if (rate != null && rate.getLastEventCount() > 0) return rate.getAverageValue();
            }
            return Double.NaN;
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int maxBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1024;
            if (maxBps <= 0) {return current;}

            // Use actual tunnel count vs max as the trigger — not bandwidth.
            Rate avgTunnels = _context.statManager().getRate("tunnel.participatingTunnels") != null
                ? _context.statManager().getRate("tunnel.participatingTunnels").getRate(RateConstants.TEN_MINUTES)
                : null;
            double tunnelCount = (avgTunnels != null && avgTunnels.getLastEventCount() > 0)
                ? avgTunnels.getAverageValue() : 0;

            // Cross-refs: buildSuccessRate, sendMessageFailureLifetime, jobLag
            double buildSuccess = getBuildSuccessRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;

            return participatingTunnelsTarget(current, _min, _defaultValue, _max, _step, tunnelCount,
                                              networkHealthy, congested, systemBusy, getMemoryPressure());
        }
    }

    /**
     * <p>Build handler max queue size.
     * Overflow drops tunnel build requests.
     */
    private class BuildHandlerMaxQueueParam extends BaseParam {

        /** <p>Creates the parameter that tunes the tunnel build handler queue size. */
        BuildHandlerMaxQueueParam() {
            super("router.buildHandlerMaxQueue", "Tunnel build handler queue",
                  SUB_ROUTER,

                  64, 2048, 32, "jobQueue.jobLag", _context);
        }

        protected void applyValue(int value) {
            BuildHandler.setMaxQueue(value);
        }

        protected int getRuntimeValue() {
            return BuildHandler.getMaxQueue();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = jobQueue.jobLag (ms)
            // Cross-refs: buildSuccessRate, concurrentBuilds, memory
            double buildSuccess = getBuildSuccessRate(_context);
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double hourlyLag = getAdditionalStatHourly(_context, _statName);
            int sysLoad = SystemVersion.getSystemLoad();
            boolean highLoad = sysLoad > 80;
            double memPressure = getMemoryPressure();

            boolean networkHealthy = networkHealthy(buildSuccess);
            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;
            boolean sustainedHighLag = !Double.isNaN(hourlyLag) && hourlyLag > 500;

            // Build storm: hold steady
            if (observed > 1000 && buildStorm) return current;

            // High lag + degraded builds + sustained = increase queue
            if (observed > 1000 && !networkHealthy && sustainedHighLag && !highLoad)
                return Math.min(_max, current + _step);

            // Proactive: builds happening + headroom + healthy = grow buffer for spikes
            if (!buildStorm && networkHealthy && !highLoad && memPressure < 0.5
                && observed < 500)
                return Math.min(_max, current + Math.max(1, _step / 2));

            // Shrink only when truly idle or under real pressure
            if (observed < 200 && networkHealthy && !buildStorm && !highLoad && memPressure < 0.6)
                return Math.max(_min, current - _step);

            if (highLoad && observed < 500)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Good deficit throttle interval.
     * Minimum time between rebuilds when pools are healthy.
     */
    private class GoodDeficitThrottleParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that throttles rebuilds of good tunnels, in ms. */
        GoodDeficitThrottleParam() {
            super("i2p.tunnel.goodDeficitThrottle", "Rebuild throttle interval (ms)",
                  SUB_ROUTER,

                  1000, 60000, 5000, "tunnel.buildSuccessRate", _context);
        }

        protected void applyValue(int value) {
            BuildExecutor.setGoodDeficitThrottle(value);
        }

        protected int getRuntimeValue() {
            return (int) BuildExecutor.getGoodDeficitThrottle(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.buildSuccessRate (normalized 0.0-1.0)
            // Cross-refs: concurrentBuilds (storm), participating InBps (load),
            //             participatingMessageCountAvgPerTunnel (per-tunnel load)
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double msgsPerTunnel = getAdditionalStat(_context, "tunnel.participatingMessageCountAvgPerTunnel");

            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;
            boolean heavyLoad = !Double.isNaN(transitBps) && transitBps > 80000;
            boolean perTunnelHigh = !Double.isNaN(msgsPerTunnel) && msgsPerTunnel > 200;

            // Build storm + low success = increase throttle (back off, let congestion clear)
            if (buildStorm && buildsWeak(observed))
                return Math.min(_max, current + _step);

            // Build storm but good success = hold (throttle is working)
            if (buildStorm) return current;

            // Low success + light load = increase throttle (conservative, avoid transport burn)
            if (buildsWeak(observed) && !heavyLoad && !perTunnelHigh)
                return Math.min(_max, current + _step);

            // High success + low load = decrease throttle (builds are cheap, replenish quickly)
            if (buildsStrong(observed) && !heavyLoad && !perTunnelHigh)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    // =====================================================================
    // Streaming congestion params
    // =====================================================================

    /**
     * <p>Max retransmission timeout. Caps the upper bound for streaming RTO.
     * <p>Primary signal: {@code stream.rtt} with {@code udp.sendConfirmTime}
     * fallback for a lightly loaded router. Cross-refs:
     * {@code stream.con.sendDuplicateSize}, {@code stream.con.lifetimeRTT}.
     * <p>Increases when duplicates detected (congestion). Decreases when
     * connection is healthy with low loss, but never below {@link #rttFloor} —
     * a ceiling near one RTT leaves a backed-off timer nowhere to go.
     *
     * @since 0.9.70+
     */
    private class MaxRTOParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the streaming retransmit timeout in ms. */
        MaxRTOParam() {
            super("i2p.streaming.maxRTO", "Streaming max RTO (ms)",
                  SUB_STREAMING,

                  // Not 1000ms - see MAX_RTO_CEILING_MIN_MS on the floor and on why
                  // it sits under the resend-delay ceiling's own minimum.
                  MAX_RTO_CEILING_MIN_MS, 60000, 1000, "stream.rtt", _context);
        }

        /**
         * <p>Ceiling the backoff can actually reach.
         * <p>The backoff ceiling is bounded by the resend-delay ceiling
         * {@code ConnectionOptions.effectiveMaxRTO()} applies, and that ceiling is
         * itself Tuner-driven — it sat at 2856ms on a measured live router.
         * Offering the constructor's 60s left this parameter proposing values no
         * connection could reach, so the Tuner saw "did not take effect" and
         * hill-climbed against a number the stack never used.
         *
         * @param ctx router context, unused
         * @return the highest effective backoff ceiling available
         * @since 0.9.72+
         */
        @Override
        protected int getDefaultMax(RouterContext ctx) {
            int resendDelay = StreamingReflector.invokeGetInt("getMaxResendDelayStatic");
            return resendDelay > 0 ? Math.min(_defaultMax, resendDelay) : _defaultMax;
        }

        /**
         * <p>This parameter's ceiling is the backoff ceiling another Tuner parameter
         * holds right now, so it moves every cycle and no stored range can track it.
         *
         * @return true, the ceiling is another parameter's applied value
         */
        @Override
        protected boolean rangeTracksLiveState() {
            return true;
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxRTO", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxRTOStatic");
            // The streaming default, not a round number: this value is what the
            // framework heals i2p.streaming.maxRTO.default back to and
            // force-applies on the first tick, so a fallback of 10000 quietly
            // raised the stack's 8000ms default before any measurement was taken.
            return v > 0 ? v : 8000;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        /**
         * <p>Four streaming RTTs - the ceiling is where a backed-off timer lands, so
         * it has to sit above what the retransmit estimate can grow to. Never below
         * half the 8,000ms this ceiling ships with, so a quiet {@code stream.rtt}
         * cannot drop it to the band minimum.
         *
         * @param ctx the router context to read the RTT stat from
         * @return the floor in ms, never below {@link #MAX_RTO_CEILING_MIN_MS}
         */
        @Override
        protected int rttFloor(RouterContext ctx) {
            return streamingCeilingFloorWithMinMs(getObservedRTT(ctx, _statName),
                                                  MAX_RTO_CEILING_MIN_MS);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.rtt (ms, end-to-end streaming RTT; udp.sendConfirmTime
            //            only as the lightly-loaded fallback in getObservedRTT())
            // Cross-refs: stream.con.sendDuplicateSize (retransmit pressure),
            //             transport.sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // stream.rtt is clamped by i2p.streaming.maxRtt, a different parameter
            // from this one, so a fixed 7000 ms threshold was unsatisfiable
            // whenever that clamp sat at or below it - which its own floor of
            // 5000 ms lets the tuner arrange. Test against the live clamp.
            boolean highRTT = rttPinnedToClamp(observed, rttClampMs());
            boolean highDups = isStreamLossy(lossRate);

            // High retransmit pressure + high RTT = raise RTO ceiling (allow more headroom)
            if (highDups && highRTT && !congested)
                return Math.min(_max, current + _step);

            // Congestion + high RTT = raise ceiling (slow pipe needs larger timeout)
            if (congested && highRTT)
                return Math.min(_max, current + _step);

            // Low RTT + no dups + no congestion = tighten loss detection
            if (observed < 5000 && !congested && !highDups)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>RTO backoff multiplier percentage (100 = 1.0x, 125 = 1.25x).
     * Controls how aggressively RTO grows on each retransmission timeout.
     * Lower = gentler backoff, more retries before hitting maxRTO.
     * Higher = faster to maxRTO, fewer retries.
     *
     * @since 0.9.70+
     */
    private class RTOMultiplierParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the RTO backoff multiplier in percent. */
        RTOMultiplierParam() {
            super("i2p.streaming.rtoMultiplier", "RTO backoff multiplier (%)",
                  SUB_STREAMING,
                  100, 300, 5, "stream.con.sendDuplicateSize", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setRTOMultiplier", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getRTOMultiplier");
            // The streaming default — see MaxRTOParam on why the fallback matters.
            return v > 0 ? v : 120;
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.sendDuplicateSize (retained for sparkline history only)
            // Cross-refs: udp.sendConfirmTime (actual RTT)
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double lossRate = getStreamingLossRate(_context);
            boolean highRTT = !Double.isNaN(confirmTime) && confirmTime > 7000;
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean highDups = isStreamLossy(lossRate);

            // Heavy duplicate pressure + congestion = increase multiplier (faster to max)
            if (highDups && congested)
                return Math.min(_max, current + _step);

            // High RTT with no congestion = lower multiplier (gentler backoff)
            if (highRTT && !congested && !highDups)
                return Math.max(_min, current - _step);

            // Healthy: converge toward default (1.25x)
            int defaultVal = 125;
            if (!highDups && !congested && !highRTT) {
                if (current > defaultVal)
                    return Math.max(defaultVal, current - _step);
                if (current < defaultVal)
                    return Math.min(defaultVal, current + _step);
            }
            return current;
        }
    }

    /**
     * <p>Max delay between retransmissions.
     * Controls how long to wait before retrying a lost packet.
     */
    private class MaxResendDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the streaming resend delay in ms. */
        MaxResendDelayParam() {
            super("i2p.streaming.maxResendDelay", "Streaming max resend delay (ms)",
                  SUB_STREAMING,

                  // Not 1000ms: the band minimum is where the ladder lands when the
                  // RTT signal goes quiet, and a 1s ceiling on a 1s path retransmits
                  // a healthy stream. See MAX_RESEND_DELAY_CEILING_MIN_MS.
                  MAX_RESEND_DELAY_CEILING_MIN_MS, 60000, 1000, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxResendDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxResendDelayStatic");
            // The streaming default — see MaxRTOParam on why the fallback matters.
            // A fallback of 15000 healed the persisted default down from the
            // stack's 20000ms before the Tuner had observed anything, and that
            // ceiling is what clamps every computed RTO.
            return v > 0 ? v : 20000;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        /**
         * <p>Four streaming RTTs - this is the ceiling the computed RTO is clamped
         * to, so a ceiling near one RTT leaves a backed-off timer nowhere to go.
         * Four RTTs of a fast path is not enough on its own, so the floor never
         * falls below half the 20,000ms this ceiling ships with.
         *
         * @param ctx the router context to read the RTT stat from
         * @return the floor in ms, never below {@link #MAX_RESEND_DELAY_CEILING_MIN_MS}
         */
        @Override
        protected int rttFloor(RouterContext ctx) {
            return streamingCeilingFloorWithMinMs(getObservedRTT(ctx, _statName),
                                                  MAX_RESEND_DELAY_CEILING_MIN_MS);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.rtt (ms, end-to-end streaming RTT)
            // Cross-refs: stream.con.sendDuplicateSize (retransmit pressure),
            //             stream.sendsBeforeAck (ACK efficiency),
            //             transport.sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double sendsBeforeAck = getAdditionalStat(_context, "stream.sendsBeforeAck");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // Against the live clamp, not a fixed 7000 ms. stream.rtt is the
            // smoothed value ConnectionOptions.clampRttSample() reins in to
            // i2p.streaming.maxRtt, whose own floor is 5000 ms, so a threshold
            // above the clamp is unsatisfiable and this branch - the only one
            // that lifts a ceiling already pinned at its rttFloor() - never
            // fires. See MaxRTOParam, which had the same defect.
            boolean highRTT = rttPinnedToClamp(observed, rttClampMs());
            boolean highDups = isStreamLossy(lossRate);
            boolean inefficientAck = !Double.isNaN(sendsBeforeAck) && sendsBeforeAck > 8;

            // Spurious retransmits (high dups) + slow network = raise delay (stop hammering)
            if (highDups && highRTT)
                return Math.min(_max, current + _step);

            // Inefficient ACKs + congestion = raise delay (ACKs are slow)
            if (inefficientAck && congested)
                return Math.min(_max, current + _step);

            // Low RTT + no spurious retransmits + no congestion = lower delay (fast recovery)
            if (observed < 5000 && !highDups && !congested)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Max retransmissions before giving up.
     * Controls how many times to retry a lost packet before abandoning the stream.
     */
    private class MaxRetransmissionsParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the streaming retransmission count. */
        MaxRetransmissionsParam() {
            super("i2p.streaming.maxRetransmissions", "Streaming max retransmissions",
                  SUB_STREAMING,

                  8, 128, 8, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxRetransmissions", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxRetransmissionsStatic");
            return v > 0 ? v : 32;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.rtt (ms, smoothed end-to-end streaming RTT;
            //            udp.sendConfirmTime only as the fallback in getObservedRTT())
            // Cross-refs: stream.con.sendDuplicateSize (retransmit volume),
            //             stream.con.lifetimeSendWindowSize (connection health),
            //             transport.sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double lifetimeWindowSize = getAdditionalStat(_context, "stream.con.lifetimeSendWindowSize");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // Against the live clamp, as in MaxRTOParam and MaxResendDelayParam -
            // stream.rtt cannot exceed i2p.streaming.maxRtt, so a fixed 7000 ms
            // threshold is unsatisfiable once that clamp sits on its 5000 ms floor.
            boolean highRTT = rttPinnedToClamp(observed, rttClampMs());
            boolean retransmitsWorking = !Double.isNaN(lossRate) && lossRate > 0;
            boolean healthyWindow = !Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize > 32;

            // Healthy stream + retransmits working + no congestion = allow more retries
            if (healthyWindow && retransmitsWorking && !congested)
                return Math.min(_max, current + _step);

            // High RTT + no congestion = allow more retries (slow pipe needs persistence)
            if (highRTT && !congested)
                return Math.min(_max, current + _step);

            // Low RTT + fast network + congestion = fewer retries needed
            if (observed < 5000 && congested)
                return Math.max(_min, current - _step);

            // Low RTT + no retransmit success + congestion = give up sooner
            if (observed < 5000 && !retransmitsWorking && congested)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Min delay between retransmissions.
     * Targets 80% of observed RTT to avoid spurious retransmits on slow paths
     * while staying below RTT for fast loss detection. During congestion the
     * delay is raised above the RTT target to reduce retransmit volume.
     */
    private class MinResendDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that floors the streaming resend delay in ms. */
        MinResendDelayParam() {
            super("i2p.streaming.minResendDelay", "Streaming min resend delay (ms)",
                  SUB_STREAMING,

                  300, 5000, 100, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMinResendDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMinResendDelayStatic");
            // Deliberately the range floor, not the stack's 100ms default: the
            // framework heals the persisted default to this value and force-applies
            // it on the first tick, and 100ms sits below the 300ms floor this
            // parameter exists to hold.
            return v > 0 ? v : 300;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.rtt (ms, end-to-end streaming RTT)
            // Cross-refs: stream.con.sendDuplicateSize (spurious retransmit rate),
            //             transport.sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            boolean spuriousFlood = isStreamLossSevere(lossRate);

            // Spurious flood = raise min delay (stop hammering the pipe)
            if (spuriousFlood)
                return Math.min(_max, current + _step);

            // Congestion = raise min delay above RTT target
            if (congested)
                return Math.min(_max, current + _step);

            // Target 80% of observed RTT to avoid spurious retransmits
            // while keeping loss detection faster than one full RTT
            if (!Double.isNaN(observed)) {
                int target = (int) Math.round(observed * 0.8);
                target = Math.max(_min, Math.min(_max, target));
                if (Math.abs(target - current) >= _step)
                    return clamp(current, target, _step);
            }

            return current;
        }
    }

    /**
     * <p>Congestion avoidance growth rate factor.
     * Higher Tuner value = faster window growth, since a higher value maps to a
     * lower code factor, meaning fewer ACKs per window increment. Range [1,4]
     * limits code factors 1-4 so growth is never slower than 1/4th per ACK,
     * which avoids the pathologically slow settings the old [1,16] range allowed.
     * Primary signal: {@code stream.con.sendDuplicateSize}, retransmit pressure.
     */
    private class CongestionAvoidanceGrowthParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the streaming congestion-avoidance growth rate. */
        CongestionAvoidanceGrowthParam() {
            super("i2p.streaming.congestionAvoidanceGrowthRateFactor", "Streaming CA growth rate",
                  SUB_STREAMING,

                  1, 4, 1, "stream.con.sendDuplicateSize", _context);
        }

        protected void applyValue(int value) {
            // Invert: Tuner treats higher=more aggressive, but code treats higher=slower
            StreamingReflector.invokeSetInt("setDefaultCongestionAvoidanceGrowthRateFactor",
                                            _min + _max - value);
        }

        protected int getRuntimeValue() {
            int codeVal = StreamingReflector.invokeGetInt(
                "getDefaultCongestionAvoidanceGrowthRateFactorStatic");
            if (codeVal <= 0) codeVal = 1;
            return Math.max(_min, Math.min(_max, _min + _max - codeVal));
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.sendDuplicateSize (retained for sparkline history only)
            // Cross-refs: sendMessageFailureLifetime (congestion), buildSuccessRate (network health),
            //             lifetimeRTT (completed stream RTT), lifetimeSendWindowSize (final window),
            //             chokeSizeBegin (choke pressure), windowSizeAtCongestion (CWIN at dup)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double buildSuccess = getBuildSuccessRate(_context);
            double lifetimeRTT = getAdditionalStat(_context, "stream.con.lifetimeRTT");
            double lifetimeWindowSize = getAdditionalStat(_context, "stream.con.lifetimeSendWindowSize");
            double chokeSize = getAdditionalStat(_context, "stream.chokeSizeBegin");
            double congWindowSize = getAdditionalStat(_context, "stream.con.windowSizeAtCongestion");
            double lossRate = getStreamingLossRate(_context);

            // Retransmit ratio (per-mille) from closed streams. Prefer the
            // byte-weighted stat (stream.rtxRatioBytes) for a bandwidth-overhead
            // view; fall back to the message-count stat if no byte data yet.
            // Use both hourly (trend) and 5-minute (recent) windows so sustained
            // loss is caught minutes earlier than the 1-hour stat allows.
            double rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatio");
            double rtxRatio5 = getAdditionalStat5Min(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio5))
                rtxRatio5 = getAdditionalStat5Min(_context, "stream.rtxRatio");
            return congestionAvoidanceGrowthTarget(current, _min, _max, _step, _defaultValue,
                                                   buildSuccess, failLifetime, lossRate, lifetimeRTT,
                                                   lifetimeWindowSize, chokeSize, congWindowSize,
                                                   rtxRatio, rtxRatio5);
        }
    }

    /**
     * <p>Compute the target for {@code CongestionAvoidanceGrowthParam}.
     * <p>Extracted as a static method for unit testing, matching
     * {@link #maxSlowStartWindow}.
     *
     * @param current current runtime value
     * @param min minimum allowed value
     * @param max maximum allowed value
     * @param step tuning step size
     * @param defaultValue factory default value
     * @param buildSuccess tunnel build success rate (0.0-1.0), or NaN if unknown
     * @param failLifetime sendMessageFailureLifetime stat (ms), or NaN
     * @param lossRate streaming retransmission rate (0.0-1.0), or NaN
     * @param lifetimeRTT completed stream RTT (ms), or NaN
     * @param lifetimeWindowSize final send window of closed streams, or NaN
     * @param chokeSize choke-depth stat, or NaN
     * @param congWindowSize window size at congestion, or NaN
     * @param rtxRatio hourly retransmit ratio (per-mille), or NaN
     * @param rtxRatio5 5-minute retransmit ratio (per-mille), or NaN
     * @return target value clamped to [min, max]
     * @since 0.9.71+
     */
    static int congestionAvoidanceGrowthTarget(int current, int min, int max, int step, int defaultValue,
                                               double buildSuccess, double failLifetime, double lossRate,
                                               double lifetimeRTT, double lifetimeWindowSize,
                                               double chokeSize, double congWindowSize,
                                               double rtxRatio, double rtxRatio5) {
        boolean retransmitting = (!Double.isNaN(rtxRatio) && rtxRatio > 200) ||
                                 (!Double.isNaN(rtxRatio5) && rtxRatio5 > 160);
        boolean retransmitLow = (!Double.isNaN(rtxRatio) && rtxRatio < 50) ||
                                (!Double.isNaN(rtxRatio5) && rtxRatio5 < 40);

        boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
        boolean networkHealthy = networkHealthy(buildSuccess);
        boolean dropping = isStreamLossy(lossRate);
        // Lower threshold to 3000ms so connections on modest-latency paths
        // (e.g. 3.5s RTT) are treated as slow and eligible for faster growth.
        boolean streamsSlow = !Double.isNaN(lifetimeRTT) && lifetimeRTT > 3000;
        boolean windowsSmall = !Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize < 4;
        boolean choking = !Double.isNaN(chokeSize) && chokeSize > 5;
        boolean collapsed = windowsCongesting(congWindowSize);
        boolean strongGrowth = (streamsSlow && windowsSmall) ||
                               (!Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize > 20);

        // Recovery floor: if below 50% of default, always increase back toward default
        int recoveryFloor = Math.max(min, defaultValue / 2);
        if (current < recoveryFloor && !congested)
            return Math.min(defaultValue, current + step);

        // Below default: climb back toward the default. Evaluated BEFORE the
        // dead zone, because that zone spans [default-1, default+1] — three of
        // the four values in this range — so a factor that decays into it is
        // pinned there. Both increase branches further down are gated on
        // retransmitLow, a signal a struggling path cannot produce: the same
        // loss that pushed the factor down keeps the retransmit ratio high, so
        // the factor could never climb back and the halved growth rate became
        // permanent. Gating only on the hard negatives still keeps a genuinely
        // lossy path from climbing, while giving a merely noisy one a way back.
        if (current < defaultValue && networkHealthy && !dropping && !congested &&
            !collapsed && !retransmitting)
            return Math.min(max, current + step);

        // Drops, congestion, or high retransmit ratio = slow growth (loss minimization)
        if (dropping || congested || collapsed || retransmitting)
            return Math.max(recoveryFloor, current - step);

        // Network unhealthy = slow growth
        if (!networkHealthy)
            return Math.max(recoveryFloor, current - step);

        // Choking = decrease growth (too aggressive)
        if (choking)
            return Math.max(recoveryFloor, current - step);

        // Dead zone: hold within one step of default so a wobbling signal
        // can't ping-pong the factor, but let a strong growth signal with a
        // low retransmit ratio through. The old band was
        // [recoveryFloor, default*2]; with range [1,4] and default 3 that
        // covered the whole range, so every increase branch below was dead.
        if (current >= defaultValue - 1 && current <= defaultValue + 1 &&
            !dropping && !congested && !collapsed && networkHealthy &&
            !(strongGrowth && retransmitLow))
            return current;

        // Completed streams slow + windows small = increase growth (need faster ramp).
        // Require a low retransmit ratio (hysteresis) so we don't grow into loss.
        if (streamsSlow && windowsSmall && !dropping && !congested && !collapsed && retransmitLow)
            return Math.min(max, current + step);

        // Large window at congestion + healthy network + no drops = increase growth.
        // Require a low retransmit ratio (hysteresis) so we don't grow into loss.
        if (!Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize > 20 && networkHealthy &&
            !dropping && !congested && !collapsed && retransmitLow)
            return Math.min(max, current + step);

        return current;
    }

    /**
     * <p>Whether the congestion window at recent congestion events was too small to
     * count as a real congestion signal — the shared "window collapsed" predicate
     * for both streaming growth-factor targets, so the two cannot drift apart.
     *
     * @param congWindowSize window size at congestion stat, or NaN
     * @return true if the window at congestion was below 5 messages
     * @since 0.9.71+
     */
    private static boolean windowsCongesting(double congWindowSize) {
        return !Double.isNaN(congWindowSize) && congWindowSize < 5;
    }

    /**
     * <p>Slow start growth rate factor.
     * Higher Tuner value = faster ramp-up (maps to lower code factor).
     * Range [1,4] limits code factors 1-4 so initial window growth is
     * never slower than 1/4th per ACK. Dead zone: hold at default unless
     * signal is strong. This prevents the classic ping-pong where RTT
     * fluctuates around the threshold.
     */
    private class SlowStartGrowthParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the streaming slow-start growth rate. */
        SlowStartGrowthParam() {
            super("i2p.streaming.slowStartGrowthRateFactor", "Streaming SS growth rate",
                  SUB_STREAMING,

                  1, 4, 1, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            // Invert: Tuner treats higher=more aggressive, but code treats higher=slower
            StreamingReflector.invokeSetInt("setDefaultSlowStartGrowthRateFactor",
                                            _min + _max - value);
        }

        protected int getRuntimeValue() {
            int codeVal = StreamingReflector.invokeGetInt(
                "getDefaultSlowStartGrowthRateFactorStatic");
            if (codeVal <= 0) codeVal = 1;
            return Math.max(_min, Math.min(_max, _min + _max - codeVal));
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.initialRTT.out (RTT, ms)
            // Cross-refs: buildSuccessRate (network health), sendMessageFailureLifetime (congestion),
            //             sendDuplicateSize (drops!), lifetimeSendWindowSize (final window size
            //             at stream close), chokeSizeBegin (choke pressure)
            double buildSuccess = getBuildSuccessRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            double lossRate = getStreamingLossRate(_context);
            double lifetimeWindowSize = getAdditionalStat(_context, "stream.con.lifetimeSendWindowSize");
            double chokeSize = getAdditionalStat(_context, "stream.chokeSizeBegin");
            double congWindowSize = getAdditionalStat(_context, "stream.con.windowSizeAtCongestion");
            double rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio))
                rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatio");
            double rtxRatio5 = getAdditionalStat5Min(_context, "stream.rtxRatioBytes");
            if (Double.isNaN(rtxRatio5))
                rtxRatio5 = getAdditionalStat5Min(_context, "stream.rtxRatio");
            return slowStartGrowthTarget(current, _min, _max, _step, _defaultValue, observed,
                                         buildSuccess, failLifetime, lossRate, lifetimeWindowSize,
                                         chokeSize, congWindowSize, rtxRatio, rtxRatio5);
        }
    }

    /**
     * <p>Compute the target for {@code SlowStartGrowthParam}.
     * <p>Extracted as a static method for unit testing, matching
     * {@link #congestionAvoidanceGrowthTarget}.
     *
     * @param current current runtime value
     * @param min minimum allowed value
     * @param max maximum allowed value
     * @param step tuning step size
     * @param defaultValue factory default value
     * @param observed outbound RTT in ms (may be NaN)
     * @param buildSuccess tunnel build success rate (0.0-1.0), or NaN if unknown
     * @param failLifetime sendMessageFailureLifetime stat (ms), or NaN
     * @param lossRate streaming retransmission rate (0.0-1.0), or NaN
     * @param lifetimeWindowSize final send window of closed streams, or NaN
     * @param chokeSize choke-depth stat, or NaN
     * @param congWindowSize window size at congestion, or NaN
     * @param rtxRatio hourly retransmit ratio (per-mille), or NaN
     * @param rtxRatio5 5-minute retransmit ratio (per-mille), or NaN
     * @return target value clamped to [min, max]
     * @since 0.9.71+
     */
    static int slowStartGrowthTarget(int current, int min, int max, int step, int defaultValue,
                                     double observed, double buildSuccess, double failLifetime, double lossRate,
                                     double lifetimeWindowSize, double chokeSize, double congWindowSize,
                                     double rtxRatio, double rtxRatio5) {
        boolean retransmitLow = (!Double.isNaN(rtxRatio) && rtxRatio < 50) ||
                                (!Double.isNaN(rtxRatio5) && rtxRatio5 < 40);

        boolean networkHealthy = networkHealthy(buildSuccess);
        boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
        boolean dropping = isStreamLossy(lossRate);
        // Use observed (initialRTT.out) as primary RTT for "streams slow"
        // since that's the RTT new connections see — more relevant than
        // lifetimeRTT for page-load connections. Lower threshold to 3000ms
        // so 3-4s paths are treated as eligible for faster growth.
        boolean streamsSlow = !Double.isNaN(observed) && observed > 3000;
        boolean windowsSmall = !Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize < 4;
        boolean choking = !Double.isNaN(chokeSize) && chokeSize > 5;
        boolean collapsed = windowsCongesting(congWindowSize);
        boolean strongGrowth = (streamsSlow && windowsSmall) ||
                               (!Double.isNaN(lifetimeWindowSize) && lifetimeWindowSize > 20);

        // Recovery floor: if below 50% of default, always increase back toward default
        int recoveryFloor = Math.max(min, defaultValue / 2);
        if (current < recoveryFloor && !congested)
            return Math.min(defaultValue, current + step);

        // Below default: climb back toward the default. Evaluated BEFORE the
        // dead zone for the same reason as in
        // {@link #congestionAvoidanceGrowthTarget}: the zone spans
        // [default-1, default+1], three of the four values in this range, so
        // the below-default branch below it would otherwise be unreachable for
        // any factor sitting one step under the default.
        if (current < defaultValue && networkHealthy && !dropping && !congested && !collapsed)
            return Math.min(max, current + step);

        // Drops or congestion = slow ramp (loss minimization)
        if (dropping || congested || collapsed)
            return Math.max(recoveryFloor, current - step);

        // Network unhealthy = slow ramp
        if (!networkHealthy)
            return Math.max(recoveryFloor, current - step);

        // Choking = decrease ramp (too aggressive)
        if (choking)
            return Math.max(recoveryFloor, current - step);

            // Dead zone: hold within one step of default so a wobbling RTT can't
        // ping-pong the factor, but let a strong growth signal with a low
        // retransmit ratio (or a genuinely high RTT above default) through.
        // The old band was [recoveryFloor, default*2]; with range [1,4] and
        // default 3 that covered the whole range, so the increase and
        // decrease branches below were both dead and the factor froze.
        if (current >= defaultValue - 1 && current <= defaultValue + 1 &&
            !dropping && !congested && !collapsed && networkHealthy &&
            !(strongGrowth && retransmitLow) &&
            !(current > defaultValue && rttPinnedToClamp(observed, rttClampMs())))
            return current;

        // Completed streams slow + windows small = increase ramp (need faster ramp)
        if (streamsSlow && windowsSmall && !dropping && !congested && !collapsed && retransmitLow)
            return Math.min(max, current + step);

        // Above default: decrease if RTT is high OR network unhealthy. "High" is
        // measured against the live i2p.streaming.maxRtt, not a fixed 8000 ms:
        // stream.rtt is clamped to that value and the clamp's floor is 5000 ms,
        // so the fixed test was never true and a pinned, slow path kept the
        // aggressive ramp. Same defect as MaxRTOParam's old threshold.
        if (current > defaultValue && (rttPinnedToClamp(observed, rttClampMs()) || !networkHealthy))
            return Math.max(recoveryFloor, current - step);

        return current;
    }

    /**
     * <p>Tunes the minimum pacing rate for streaming connections.
     * Pacing smooths packet transmission to avoid burst loss.
     * Higher = allows pacing on slower connections (more smoothing),
     * lower = only pace on fast connections.
     * Observed: {@code bw.sendBps} (KB/s). Cross-refs:
     * {@code transport.sendMessageFailureLifetime} (congestion),
     * {@code stream.con.sendDuplicateSize} (retransmit pressure).
     * @since 0.9.70+
     */
    private class MinPacingRateParam extends BaseParam {

        /** <p>Creates the parameter that floors the pacing rate in KB/s. */
        MinPacingRateParam() {
            super("i2p.streaming.minPacingRate", "Min pacing rate (KB/s)",
                  SUB_STREAMING,

                  1, 256, 4, "bw.sendBps", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMinPacingRateKBps", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMinPacingRateKBps");
            return v >= 0 ? v : DEFAULT_MIN_PACING_KBPS;
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null)
                return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0)
                return Double.NaN;
            // Return in KB/s
            return rate.getAverageValue() / 1024.0;
        }

        protected int computeTarget(double observed) {
            // observed = bw.sendBps (average send bandwidth in KB/s)
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");
            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            return nextMinPacingRateKBps(getRuntimeValue(), observed, congested,
                                         isStreamLossy(getStreamingLossRate(_context)),
                                         _min, _max, DEFAULT_MIN_PACING_KBPS, _step);
        }
    }

    /**
     * <p>Shipped streaming floor for the pacing rate, in KB/s. The Tuner converges
     * back to this rather than to its own 1 KB/s bracket floor: below it the
     * parameter stops rescuing the streams it exists for, and nothing observed
     * argues for going further.
     * <p>Kept in step with {@code ConnectionOptions.minPacingRate}'s shipped
     * default — the router cannot see the streaming module except through the
     * reflector, so this is a comment-level coupling, as with
     * {@code MaxSynResendsParam.DEFAULT_MAX_SYN_SENDS}.
     *
     * @since 0.9.72+
     */
    static final int DEFAULT_MIN_PACING_KBPS = 16;

    /**
     * <p>Send bandwidth, in KB/s, at which the router is moving enough data that the
     * congestion window, not the floor, sets the pace of every stream.
     *
     * @since 0.9.72+
     */
    static final double PACING_HIGH_BANDWIDTH_KBPS = 100;

    /**
     * <p>Send bandwidth, in KB/s, below which streams are running at paces where the
     * floor is the only thing keeping them moving.
     *
     * @since 0.9.72+
     */
    static final double PACING_LOW_BANDWIDTH_KBPS = 25;

    /**
     * <p>Highest the Tuner will take the pacing floor, whatever its bracket and the
     * setter allow.
     * <p>{@code Connection.effectivePacingRate} lets the floor outrun the
     * congestion window only when the window's own pace would space packets more
     * than 100ms apart - a derived pace near 14 KB/s. A floor far above that
     * turns each rescued window into a back-to-back burst, which is the thing
     * pacing exists to prevent.
     *
     * @since 0.9.72+
     */
    static final int PACING_RATE_TUNER_MAX_KBPS = 64;

    /**
     * <p>Next streaming pacing floor for one tuning cycle.
     * <p>The old policy raised the floor whenever the router was both busy and
     * lossy, which is exactly the state a bulk download creates: live it reached
     * 192 KB/s against a 16 KB/s default, and because the pacing rate was
     * {@code max(window-derived pace, floor)}, the floor replaced the congestion
     * window's pace - 192 KB/s against a derived 111 KB/s - so the pacer released
     * the window faster than the path could acknowledge it, and the burst loss
     * that caused was what made the Tuner raise the floor again.
     * <p>A congested or lossy cycle now lowers the floor, and a healthy busy
     * router lowers it too: in both cases the window is setting the pace and the
     * floor is dead weight. It only climbs on a healthy router whose streams are
     * moving too little, and only as far as {@link #PACING_RATE_TUNER_MAX_KBPS} -
     * a value an operator set above that is left where they put it, never pulled
     * down to the cap.
     *
     * @param current the floor in effect, in KB/s
     * @param sendKBps average send bandwidth in KB/s, or NaN when no send events
     * @param congested whether the transports are reporting send backpressure
     * @param dropping whether streams are currently retransmitting
     * @param min bracket floor in KB/s, the value the setter itself enforces
     * @param max bracket ceiling in KB/s
     * @param defaultValue the shipped streaming default the policy converges to
     * @param step maximum movement per cycle, in KB/s
     * @return the floor to apply, in KB/s
     * @since 0.9.72+
     */
    static int nextMinPacingRateKBps(int current, double sendKBps, boolean congested,
                                     boolean dropping, int min, int max, int defaultValue,
                                     int step) {
        if (Double.isNaN(sendKBps))
            return current;
        if (congested || dropping || sendKBps >= PACING_HIGH_BANDWIDTH_KBPS)
            return Math.max(Math.max(min, defaultValue), current - step);
        if (sendKBps < PACING_LOW_BANDWIDTH_KBPS) {
            int ceiling = Math.min(max, PACING_RATE_TUNER_MAX_KBPS);
            // an operator above the cap stays above it
            if (current >= ceiling)
                return current;
            return Math.min(ceiling, current + step);
        }
        return current;
    }

    /**
     * <p>Caps the RTT estimate to prevent pathological values from breaking RTO.
     * I2P typically has 2-10s RTT. Lower cap = tighter RTO bounds.
     * Min of 5000 keeps the cap at or above normal I2P RTT so genuine
     * measurements are not clamped.
     */
    private class MaxRttParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the streaming RTT estimate in ms. */
        MaxRttParam() {
            super("i2p.streaming.maxRtt", "Streaming RTT cap (ms)",
                  SUB_STREAMING,

                  5000, 60000, 1000, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxRtt", value);
        }

        protected int getRuntimeValue() {
            return rttClampMs();
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.initialRTT.out (ms), falling back to udp.sendConfirmTime
            // Cross-refs: stream.con.sendDuplicateSize (retransmit pressure),
            //             transport.sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // This parameter is the clamp the observed stat passes through, so the
            // sample is pinned when it reaches this parameter's own value. The old
            // fixed 7000 ms threshold sat above the 5000 ms floor: once the tighten
            // branch below had pulled the cap there, the raise branch could never
            // fire again and the cap stayed on its floor whatever the path did.
            boolean highRTT = rttPinnedToClamp(observed, current);
            boolean highDups = isStreamLossy(lossRate);

            // Spurious retransmits + congestion = raise cap (RTT spikes are real)
            if (highDups && congested)
                return Math.min(_max, current + _step);

            // High RTT = raise cap (need headroom)
            if (highRTT)
                return Math.min(_max, current + _step);

            // Low RTT + no dups + no congestion = tighten cap
            if (observed < 5000 && !highDups && !congested)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Delay before the first retransmission of an unACKed packet.
     * Lower = faster loss detection, higher = avoid spurious retransmits on slow pipes.
     */
    private class InitialResendDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the first streaming resend delay in ms. */
        InitialResendDelayParam() {
            super("i2p.streaming.initialResendDelay", "Streaming initial resend delay (ms)",
                  SUB_STREAMING,

                  100, 3000, 50, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setDefaultResendDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getDefaultResendDelayStatic");
            return v > 0 ? v : 1000;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        /**
         * <p>One streaming RTT — the first retransmit timer must not fire before the
         * first ACK of a healthy path can come back, or every connection looks
         * lossy.
         *
         * @param ctx the router context to read the RTT stat from
         * @return the floor in ms, 0 while {@code stream.rtt} has no events
         */
        @Override
        protected int rttFloor(RouterContext ctx) {
            return rttFloorMs(getObservedRTT(ctx, _statName), 1.0);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.rtt (ms, end-to-end streaming RTT)
            // Cross-refs: sendsBeforeAck (ACK efficiency),
            //             sendDuplicateSize (spurious retransmit rate),
            //             sendMessageFailureLifetime (congestion)
            double sendsBeforeAck = getAdditionalStat(_context, "stream.sendsBeforeAck");
            double lossRate = getStreamingLossRate(_context);
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // High sends-before-ACK = ACKs are slow, retransmits may be spurious
            boolean slowAcks = !Double.isNaN(sendsBeforeAck) && sendsBeforeAck > 8;
            // Severe loss = retransmits are dominating the stream
            boolean spuriousRetransmits = isStreamLossSevere(lossRate);

            // Spurious retransmits or slow ACKs = raise delay (avoid hammering the pipe)
            if (spuriousRetransmits || (slowAcks && congested))
                return Math.min(_max, current + _step);

            // Low RTT + efficient ACKs + no spurious retransmits = lower delay (fast loss recovery)
            if (observed < 10000 && !slowAcks && !spuriousRetransmits && !congested)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Delay before sending an ACK for a duplicate or out-of-order packet.
     * Lower = faster sender feedback, higher = allow piggybacking on data.
     */
    private class ImmediateAckDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the duplicate ACK delay in ms. */
        ImmediateAckDelayParam() {
            super("i2p.streaming.immediateAckDelay", "Streaming dup ACK delay (ms)",
                  SUB_STREAMING,

                  1, 1000, 10, "stream.rtt", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setImmediateAckDelay", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getImmediateAckDelayStatic");
            // The stack's default is machine-scaled; a single fallback healed it to
            // 80ms on every box, above the fast-path default and below the slow one.
            return v > 0 ? v : (SystemVersion.isSlow() ? 100 : 40);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getObservedRTT(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = stream.con.initialRTT.out (RTT, ms)
            // Cross-refs: sendDuplicateSize (retransmit pressure),
            //             sendMessageSize (throughput opportunity),
            //             sendMessageFailureLifetime (congestion)
            double lossRate = getStreamingLossRate(_context);
            double msgSize = getAdditionalStat(_context, "stream.con.sendMessageSize");
            double failLifetime = getAdditionalStat(_context, "transport.sendMessageFailureLifetime");

            boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
            // Lossy path = sender is retransmitting = needs faster ACK feedback
            boolean retransmitPressure = isStreamLossy(lossRate);
            // Large messages = more data to piggyback ACKs on
            boolean largeMessages = !Double.isNaN(msgSize) && msgSize > 2000;

            // Retransmit pressure = lower delay (sender needs to know packets arrived)
            if (retransmitPressure && !congested)
                return Math.max(_min, current - _step);

            // Large messages + no congestion = raise delay (allow ACK piggybacking)
            if (largeMessages && !congested)
                return Math.min(_max, current + _step);

            // Congestion = raise delay (don't add ACK-only packets to congested pipe)
            if (congested)
                return Math.min(_max, current + _step);

            return current;
        }
    }

    /**
     * <p>Inactivity timeout for streaming connections.
     * Higher values keep slow transfers alive; lower values free resources faster.
     * Primary signal: {@code stream.con.lifetimeRTT} (completed stream RTT).
     * Cross-ref: {@code stream.con.sendDuplicateSize} (retransmit pressure).
     * <p>The timeout governs how long we wait to hear anything at all on a stream,
     * so it is tuned on the stream's own round trip. It was tuned on
     * {@code udp.sendConfirmTime} — 80-107ms live against a completed-stream RTT of
     * 1,407ms — so its tighten branch was true on every cycle and the value sat
     * pinned at the 120s floor whatever the streams were doing.
     */
    private class InactivityTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the streaming inactivity timeout in ms. */
        InactivityTimeoutParam() {
            super("i2p.streaming.inactivityTimeout", "Streaming inactivity timeout (ms)",
                  SUB_STREAMING,

                  120000, 600000, 30000, "stream.con.lifetimeRTT", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setDefaultInactivityTimeout", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getDefaultInactivityTimeout");
            return v > 0 ? v : 300000;
        }

        /**
         * <p>The completed-stream RTT, with no transport fallback.
         * {@link BaseParam#getObservedRTT} falls back to
         * {@code udp.sendConfirmTime} when no stream has completed, and that
         * fallback is the defect: a transport send-confirm time says nothing about
         * how long a stream may stay silent, and reading it here is what pinned the
         * timeout to its floor. No completed stream means no signal, so the cycle
         * holds the value rather than inventing one.
         *
         * @param ctx the router context
         * @return the completed-stream RTT in ms, or NaN when none has completed
         */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStat(ctx, _statName);
        }

        protected int computeTarget(double observed) {
            return nextInactivityTimeoutMs(getRuntimeValue(), observed,
                                           isStreamLossy(getStreamingLossRate(_context)),
                                           _min, _max, _step);
        }
    }

    /**
     * <p>Round trips of silence the streaming inactivity timeout must cover before
     * silence looks like a dead stream rather than a slow one. The shipped
     * bracket implies the multiple: the 120s floor is 100 round trips at 1.2s, the
     * 300s default at 3s, and the 600s ceiling at 6s — the range of stream RTTs
     * this router reports.
     *
     * @since 0.9.72+
     */
    static final int INACTIVITY_RTT_ROUNDS = 100;

    /**
     * <p>Next streaming inactivity timeout for one tuning cycle: one step toward the
     * target the completed-stream RTT implies.
     * <p>The old policy was a pair of thresholds on the transport RTT, and because
     * the transport RTT is always far below them it only ever had one direction —
     * tighten to the floor. This targets the quantity the timeout is about: how
     * many round trips of a stream's own RTT we are prepared to hear nothing for.
     * A cycle within one step of the target holds, so the value settles instead of
     * walking past it, and a cycle with no completed stream to measure holds too.
     * The dead zone is strictly under one step: a target exactly one step away is
     * landed on, so the bracket's own floor and ceiling stay reachable.
     * A cycle while streams are retransmitting also holds: the RTT sample is
     * inflated by the retransmit waits themselves, so it cannot say which way the
     * timeout should move.
     *
     * @param current the timeout in effect, in ms
     * @param streamRttMs completed-stream RTT in ms, or NaN when none has completed
     * @param dropping whether streams are currently retransmitting
     * @param min floor in ms, the value the streaming setter itself enforces
     * @param max ceiling in ms
     * @param step maximum movement per cycle, in ms
     * @return the timeout to apply, in [min, max]
     * @since 0.9.72+
     */
    static int nextInactivityTimeoutMs(int current, double streamRttMs, boolean dropping,
                                       int min, int max, int step) {
        if (Double.isNaN(streamRttMs) || streamRttMs <= 0 || dropping)
            return current;
        double want = streamRttMs * INACTIVITY_RTT_ROUNDS;
        int target = (int) Math.min(max, Math.max(min, want));
        // less than one step from the target already: moving would risk a limit
        // cycle, and exactly one step moves so the floor and ceiling stay reachable
        if (Math.abs((long) current - target) < step)
            return current;
        return current < target ? Math.min(max, current + step)
                                : Math.max(min, current - step);
    }

    /**
     * <p>The streaming-side default the SYN send allowance converges back to when the
     * path is healthy — the initial value of {@code Connection.maxSynResends}. Kept
     * in step with it: converging to anything else silently re-picks the default
     * under the streaming stack, and the SYN send budget moves with it.
     *
     * @since 0.9.72+
     */
    static final int DEFAULT_MAX_SYN_SENDS = 12;

    /**
     * <p>Time to failure (ms) at which a handshake is already patient enough, so
     * raising the SYN allowance only lengthens a wait that is not paying off.
     * Measured on a live router on 2026-12-11: {@code stream.connectFailed}
     * averaged 13,388ms while {@code stream.synUnackedSends} averaged 8.0 - every
     * give-up spent its probes in 16s, long before any caller's window, and the
     * retries that succeeded opened in 2.6-4.8s.
     *
     * @since 0.9.72+
     */
    static final double SYN_PATIENCE_CEILING_MS = 45 * 1000D;

    /**
     * <p>Decide the next SYN send allowance from the handshake's own measurements.
     * <p>The allowance only helps a peer that is silent through every probe it is
     * already allowed, and only while the wait for that verdict is short enough to
     * be worth lengthening. Both signals come from the handshake: the transport's
     * send-confirm and message-failure lifetimes describe the UDP path under it,
     * and measured on a live router on 2026-12-11 they sat at 114ms and 587ms
     * against gates of 7,000ms and 8,000ms while 78 connects in ten minutes ended
     * unanswered - a rule gated on them never saw the SYN path at all.
     *
     * @param current the allowance in force now (sends)
     * @param max the ceiling the streaming setter accepts (sends)
     * @param step how far one tick may move the allowance (sends), positive
     * @param connectFailures failed outbound connects in the sample window, or
     *                        {@link Double#NaN} when the stat has no data
     * @param probesSpent mean SYN probes spent per give-up (sends), or
     *                    {@link Double#NaN} when no handshake gave up in the window
     * @param failElapsedMs mean ms spent before a connect failed, or
     *                      {@link Double#NaN} when the stat has no data
     * @return the allowance to apply, never outside {@code [DEFAULT_MAX_SYN_SENDS, max]}
     *         by a raise, and never below {@code DEFAULT_MAX_SYN_SENDS}
     * @since 0.9.72+
     */
    static int computeSynResendsTarget(int current, int max, int step, double connectFailures,
                                       double probesSpent, double failElapsedMs) {
        boolean connectsFailing = !Double.isNaN(connectFailures) && connectFailures > 0;
        // The peer was silent through every probe the allowance allows, so a
        // larger allowance is the only lever left on this path.
        boolean exhausted = !Double.isNaN(probesSpent) && probesSpent >= current;
        // Already waiting long enough that more probes buy time, not results.
        boolean patientEnough = !Double.isNaN(failElapsedMs) &&
                                failElapsedMs >= SYN_PATIENCE_CEILING_MS;

        if (connectsFailing && exhausted && !patientEnough)
            return Math.min(max, current + step);

        // The path never spends the allowance it is given - the probes spent are
        // half of it or less - so hand the unused half back.
        if (!Double.isNaN(probesSpent) && probesSpent <= current / 2)
            return Math.max(DEFAULT_MAX_SYN_SENDS, current - step);

        // No failures = converge toward the streaming default.
        if (!connectsFailing) {
            if (current > DEFAULT_MAX_SYN_SENDS)
                return Math.max(DEFAULT_MAX_SYN_SENDS, current - step);
            if (current < DEFAULT_MAX_SYN_SENDS)
                return Math.min(DEFAULT_MAX_SYN_SENDS, current + step);
        }
        return current;
    }

    /**
     * <p>Maximum SYN sends before giving up on a handshake.
     * SYN retransmission uses a fixed interval - there is no congestion to manage
     * before the connection establishes - so the allowance sets how many probes a
     * silent peer gets, and on a short-window connect it also sets the spacing:
     * the interval is fitted so the allowance fits the connect window. It is not
     * the connect timeout: an unmeasured path caps the spacing at 2s and the
     * handshake has its own wall-clock bound, so the allowance is spent well
     * inside a long caller window.
     * Raise while connects are failing and the probes actually spent have reached
     * the allowance, so the extra sends go to a peer that was silent through
     * every probe already allowed, and never past the point where the measured
     * time to failure shows the handshake is already patient.
     *
     * @since 0.9.70+
     */
    private class MaxSynResendsParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps streaming SYN retransmissions. */
        MaxSynResendsParam() {
            // _min is set to 3, the floor setMaxSynResends() applies. Offering 2
            // only produced a target the setter rewrote back to 3, so the Tuner
            // could never observe its own minimum. _max is set to 16, the same
            // setter's ceiling: at 12 the ceiling sat on the shipped default, so
            // the raise branch below could never lift the SYN budget above the
            // value the streaming stack starts from - on an RTT-evidenced path
            // the interval is the round trip, not the 9s initial RTO, and 12
            // sends of a shorter interval no longer fill the connect window.
            super("i2p.streaming.maxSynResends", "Streaming max SYN sends",
                  SUB_STREAMING,
                  3, 16, 1, "stream.connectFailed", _context);
        }

        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxSynResends", value);
        }

        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxSynResendsStatic");
            return v > 0 ? v : DEFAULT_MAX_SYN_SENDS;
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            // observed = stream.connectFailed event count in last 60s
            return computeSynResendsTarget(getRuntimeValue(), _max, _step, observed,
                                           getAdditionalStat(_context, "stream.synUnackedSends"),
                                           getAdditionalStat(_context, "stream.connectFailed"));
        }
    }

    /**
     * <p>Elastic, demand-following cap on concurrent streams shared by the streaming
     * subsystem. Normally the streaming jar uses the user-configured
     * {@code i2p.streaming.maxConcurrentStreams}, captured at init; this param
     * pushes the override UP as legitimate demand or cap-refusals appear, so
     * bursts on locally hosted services and the HTTP proxy are not dropped, and
     * only steps it DOWN under true router starvation - job lag plus congestion.
     * The
     * <em>effective</em> cap in the streaming jar is {@code min(configured, override)},
     * so the Tuner can never exceed a user ceiling. Malicious floods are handled at
     * the refusal layer (SYN-rate gate + 24h auto-ban), not by crippling this cap.
     *
     * @since 0.9.71+
     */
    private class MaxStreamsParam extends BaseParam {

        /** <p>Creates the parameter that caps concurrent streams. */
        MaxStreamsParam() {
            super("MAX_STREAMS", "Concurrent stream cap (streams)",
                  SUB_STREAMING,
                  16, _context.getProperty("i2p.streaming.maxMaxConcurrentStreams", 1024), 32,
                  "stream.receiveActive", _context);
        }

        /**
         * <p>Ceiling the setter will actually accept, read live.
         * <p>{@code setMaxConcurrentStreamsOverride()} clamps to
         * {@code ConnectionOptions.getMaxMaxConcurrentStreams()}, the operator's
         * {@code i2p.streaming.maxMaxConcurrentStreams}. The constructor captures
         * that property once, at Tuner construction, so an operator raising or
         * lowering it without a restart left this parameter's ceiling stale: the
         * Tuner kept proposing against the boot-time number while the setter
         * clamped to the new one.
         *
         * @param ctx router context, unused
         * @return the highest value {@code setMaxConcurrentStreamsOverride()} can hold
         * @since 0.9.72+
         */
        @Override
        protected int getDefaultMax(RouterContext ctx) {
            int ceil = StreamingReflector.invokeGetInt("getMaxMaxConcurrentStreams");
            return ceil > 0 ? ceil : _defaultMax;
        }

        /** <p>Apply the tunable value to the streaming override. */
        protected void applyValue(int value) {
            StreamingReflector.invokeSetInt("setMaxStreamsOverride", value);
        }

        /**
         * <p>Read the current effective override the Tuner believes is in force.
         * <p>An override of 0 means the Tuner has never armed, so the user's
         * configured per-host maxConcurrent ceiling governs. The framework derives
         * the persisted default from this value and force-applies it on the first
         * tick, so reporting 0 here would clamp the default to {@code _min} at 16
         * and silently cripple a
         * healthy tracker to 16 concurrent streams. Instead we report the top of the
         * working range ({@code ConnectionOptions#getMaxMaxConcurrentStreams()}):
         * first tick then sees initial == runtime == ceiling and the Tuner stays
         * unarmed until real saturation produces a target below the ceiling.
         *
         * @return the effective cap to autotune against (0 stored override maps to ceiling)
         */
        protected int getRuntimeValue() {
            int v = StreamingReflector.invokeGetInt("getMaxStreamsOverride");
            // 0 = never armed: report the top of the working range so the framework's
            // first-tick default clamp and auto-revert do not drop us to the 16 floor.
            // The streaming layer holds min(userCeiling, override); override == ceiling is a
            // no-op on a healthy tracker, so this only ever bounds a bad Tuner value downward.
            return v > 0 ? v : getMax();
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStat(_context, _statName);
        }

        /**
         * <p>Compute the elastic, demand-following stream ceiling.
         * <p>The cap is a headroom knob, not a DoS throttle: abuse is already shed at
         * the refusal layer by the SYN-rate gate and the 24h auto-ban, so the ceiling's
         * job is to keep legitimate streams flowing on locally hosted services and the
         * HTTP proxy while the router stays responsive. Refusals and rising demand
         * therefore push the ceiling UP toward the user's configured {@code maxConcurrent}
         * ceiling, since the streaming layer's {@code min(user, override)} never
         * lets us exceed it; only genuine latency or distress pulls it DOWN, and
         * only one step at a time.
         * <p>Signals consumed, all registered live streaming or system stats:
         * <ul>
         *   <li>{@code stream.con.throttledHour}/{@code stream.con.throttledMinute} —
         *       streams turned away by the "Dropped for conn limit" guard in the last
         *       window (event counts); firing = raise so bursts stop being refused.</li>
         *   <li>{@code stream.receiveActive} — active-stream demand; the working cap is
         *       kept a few steps above it so bursts are absorbed rather than refused.</li>
         *   <li>{@code jobQueue.jobLag} (ms) — CPU/system starvation; super-high lag is
         *       the only trigger for lowering the ceiling.</li>
         *   <li>{@code stream.rtxRatioBytes} — retransmit overhead (per-mille bytes);
         *       raised with jobLag it confirms network/congestion distress.</li>
         *   <li>{@code stream.connectFailed} — ms spent failing outbound connects; an
         *       early-to-middle latency signal that suppresses aggressive raises.</li>
         * </ul>
         *
         * @param observed the {@code stream.receiveActive} stat (active streams)
         * @return the target ceiling for the streaming override
         */
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int max = getMax();

            boolean refusing = (!Double.isNaN(getAdditionalEventCount(_context, "stream.con.throttledMinute")) &&
                                getAdditionalEventCount(_context, "stream.con.throttledMinute") >= 1) ||
                               (!Double.isNaN(getAdditionalEventCountHourly(_context, "stream.con.throttledHour")) &&
                                getAdditionalEventCountHourly(_context, "stream.con.throttledHour") >= 3);
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double rtxBytes = getAdditionalStat5Min(_context, "stream.rtxRatioBytes");
            double connectFailed = getAdditionalStat(_context, "stream.connectFailed");
            boolean distress = !Double.isNaN(jobLag) && jobLag > 500 &&
                               ((!Double.isNaN(rtxBytes) && rtxBytes > 50) ||
                                (!Double.isNaN(connectFailed) && connectFailed > 5000));

            return streamCeilingTarget(observed, current, _min, max, _step, refusing, distress);
        }
    }

    /**
     * <p>Pure decision logic for the stream ceiling.
     * <p>Demand-following elasticity: raise the ceiling as legitimate demand or
     * cap-refusals appear so locally hosted services and the HTTP proxy keep
     * flowing; only genuine router starvation ({@code distress}) pulls it down, and
     * one step at a time so bursts survive. Malicious floods are handled by the
     * refusal-layer SYN gate and 24h auto-ban, not by crippling this cap.
     *
     * @param active     active-stream demand on the last arrival (NaN when idle)
     * @param current    the current ceiling (never 0 here; caller maps unarmed to max)
     * @param min        the config floor for the ceiling
     * @param max        the config ceiling (top of working range)
     * @param step       the Tuner step size
     * @param refusing   true when the "dropped for conn limit" guards fired recently
     * @param distress   true only under super-high job-lag WITH congestion/latency
     * @return the target ceiling for the streaming override
     * @since 0.9.71+
     */
    static int streamCeilingTarget(double active, int current, int min, int max, int step,
                                   boolean refusing, boolean distress) {
        boolean haveDemand = !Double.isNaN(active) && active > 0;

        // 1. Refusing clients: raise decisively (two steps) so legitimate bursts get
        //    let through instead of dropped, unless the box is itself distressed.
        if (refusing && !distress)
            return Math.min(max, current + step * 2);

        // 2. Demand climbing toward the ceiling: add headroom so active streams do
        //    not collide with the cap on the next spike.
        if (haveDemand && (int) active >= current - step * 2)
            return Math.min(max, current + step);

        // 3. Only super-high latency/distress pulls the ceiling down, and a single
        //    step, never below the floor.
        if (distress)
            return Math.max(min, current - step);

        // 4. Healthy headroom eases the ceiling back up toward the top of range; the
        //    streaming min(user, override) holds it at the user's ceiling, so a
        //    healthy tracker converges to the configured cap and stays responsive.
        return Math.min(max, current + step);
    }

    // =====================================================================
    // NetDB params
    // =====================================================================

    /**
     * <p>Completed outgoing NetDb searches that must have finished before a failure
     * ratio is trusted. Below this the ratio is noise: one failed lookup on a
     * quiet router would otherwise re-arm every search budget in the group.
     *
     * @since 0.9.72+
     */
    static final int MIN_SEARCH_SAMPLES = 4;

    /**
     * <p>Outgoing-search failure ratio above which no NetDb search budget may be
     * tightened, and above which the budgets grow instead.
     *
     * @since 0.9.72+
     */
    static final double SEARCH_FAIL_RATIO = 0.25;

    /**
     * <p>Failure ratio of this router's own outgoing NetDb searches.
     * <p>Use the per-search outcome stats: {@code netDb.successTime} and
     * {@code netDb.failedTime} each fire once per completed iterative search in
     * {@link net.i2p.router.networkdb.kademlia.IterativeSearchJob}, so their
     * event counts are our successes and our failures.
     * <p>Do not use {@code netDb.lookupsMatched} or
     * {@code netDb.lookupsMatchedLeaseSet} for this — those are written by
     * {@link net.i2p.router.networkdb.HandleDatabaseLookupMessageJob} when this
     * router ANSWERS another router's lookup. They measure floodfill service,
     * not our own searches, and sit near zero on a non-floodfill, which reads as
     * "every lookup failed" and parks the whole budget group at its floor.
     *
     * @param successes event count of {@code netDb.successTime}, or NaN
     * @param failures event count of {@code netDb.failedTime}, or NaN
     * @return the failure ratio in [0, 1], or NaN when too few searches completed
     * @since 0.9.72+
     */
    static double searchFailureRatio(double successes, double failures) {
        return outcomeRatio(successes, failures, MIN_SEARCH_SAMPLES);
    }

    /**
     * <p>Failure ratio from per-attempt outcome event counts.
     * <p>Both arguments are event counts of stats that fire once per completed
     * attempt, one on the success path and one on the failure path. A NaN side is
     * read as zero events, so a stat with no traffic in the window does not skew
     * the ratio; it just lowers the sample count.
     *
     * @param successes event count of the success-path stat, or NaN
     * @param failures event count of the failure-path stat, or NaN
     * @param minSamples completed attempts needed before the ratio is trusted
     * @return the failure ratio in [0, 1], or NaN when too few attempts completed
     * @since 0.9.72+
     */
    static double outcomeRatio(double successes, double failures, int minSamples) {
        double ok = Double.isNaN(successes) ? 0 : successes;
        double bad = Double.isNaN(failures) ? 0 : failures;
        double total = ok + bad;
        if (total < minSamples) {return Double.NaN;}
        return bad / total;
    }

    /**
     * <p>Per-peer reply budget implied by a completed successful search.
     * <p>{@code netDb.successTime} is the whole multi-round search and
     * {@code netDb.successRetries} is (peers queried - 1), so the quotient is the
     * mean cost of one round; doubling it leaves headroom for a slow round
     * without letting the per-peer window run out to the total search cap.
     *
     * @param successTime mean successful search duration in ms, or NaN
     * @param successRetries mean additional queries per successful search, or NaN
     * @return the per-peer budget in ms, or NaN when there is no signal
     * @since 0.9.72+
     */
    static double perPeerSearchTimeMs(double successTime, double successRetries) {
        if (Double.isNaN(successTime) || successTime <= 0) {return Double.NaN;}
        double rounds = Double.isNaN(successRetries) ? 1 : Math.max(1, successRetries + 1);
        return successTime / rounds * 2;
    }

    /**
     * <p>NetDB search limit (max peers per iterative search).
     * Grows while our own searches are failing or a failed search burns the whole
     * candidate budget, and only shrinks when searches converge well inside it.
     */
    private class NetDBSearchLimitParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the NetDB search candidate limit. */
        NetDBSearchLimitParam() {
            // 16..40 brackets the untuned values (32 normally, 24 on a floodfill);
            // the old 8..24 range sat entirely below stock, so the tuner could only
            // ever cut the candidate set, and it did so hardest when lookups failed.
            super("netdb.searchLimit", "NetDB peers per search",
                  SUB_NETDB,

                   16, 40, 1, "netDb.failedRetries", _context);
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setSearchLimit(value);
        }

        protected int getRuntimeValue() {
            return IterativeSearchJob.getSearchLimit(_context, 16);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.failedRetries: peers queried beyond the first by
            // searches that failed anyway. At or above the limit those searches
            // exhausted the candidate set, so more peers is the fix.
            double successes = getAdditionalEventCount(_context, "netDb.successTime");
            double failures = getAdditionalEventCount(_context, "netDb.failedTime");
            double okRetries = getAdditionalStat(_context, "netDb.successRetries");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            double ratio = searchFailureRatio(successes, failures);
            boolean failing = !Double.isNaN(ratio) && ratio > SEARCH_FAIL_RATIO;
            boolean exhausted = !Double.isNaN(observed) && observed + 1 >= current;

            if (systemBusy)
                return current;

            // Searches are failing, or failed searches queried up to the limit and
            // still came up empty: widen the candidate set. Cutting it here removes
            // the only peers a slow network has left to ask.
            if (failing || exhausted)
                return Math.min(_max, current + _step);

            // Healthy searches that converge well inside the limit: give the
            // query traffic back.
            if (!Double.isNaN(okRetries) && okRetries + 1 < current / 2)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>NetDB total search time cap (ms) — the hard deadline each iterative search
     * works within, bounding the LS deadline cap and the per-hop message window.
     * Tracks how long our own failed searches actually run: when they die at the
     * cap, the cap and not the network ended them, so the cap grows. It relaxes
     * toward the floor only while searches succeed and finish well inside it.
     */
    private class NetDBMaxSearchTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the total NetDB search time budget in ms. */
        NetDBMaxSearchTimeParam() {
            // Floor is the untuned default (15s). The old 10s floor let the tuner
            // cut the cap below stock, which is where live routers were pinning it
            // while LeaseSet searches died at the deadline.
            super(IterativeSearchJob.PROP_MAX_SEARCH_TIME, "NetDB search cap (ms)",
                  SUB_NETDB,

                  15 * 1000, 30 * 1000, 1000, "netDb.failedTime", _context);
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setMaxSearchTime(value);
        }

        protected int getRuntimeValue() {
            return (int) IterativeSearchJob.getMaxSearchTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.failedTime (ms): how long a failed search ran. A
            // failure landing at the cap means the cap ended it, not the network.
            double successes = getAdditionalEventCount(_context, "netDb.successTime");
            double failures = getAdditionalEventCount(_context, "netDb.failedTime");
            double successTime = getAdditionalStat(_context, "netDb.successTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            double ratio = searchFailureRatio(successes, failures);
            boolean failing = !Double.isNaN(ratio) && ratio > SEARCH_FAIL_RATIO;
            boolean capBinding = !Double.isNaN(observed) && observed >= current * 0.9;

            if (systemBusy)
                return current;

            // Failed searches are dying at the deadline: widen it so the next
            // round of a slow-but-viable search fits.
            if (capBinding || failing)
                return Math.min(_max, current + _step);

            // Successful searches finish inside a quarter of the budget: relax,
            // but never below the floor, so multi-round searches keep room.
            if (!Double.isNaN(successTime) && successTime < current * 0.25)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Idle target for the NetDB max concurrent searches param.
     * <p>Mirrors the untuned default in
     * {@link net.i2p.router.networkdb.kademlia.IterativeSearchJob}: 16, or 4 on
     * a slow router. A quiet router settles here rather than at the hard
     * {@code min}, so the router keeps enough search capacity to resolve a cold
     * destination without ramping up from the floor one slot per cycle.
     *
     * @since 0.9.72+
     */
    static final int MAX_CONCURRENT_IDLE_TARGET = 16;

    /**
     * <p>NetDB max concurrent searches - how many peers one iterative search may
     * have asking at a time. Bounded by demand: it grows while searches are held
     * at the cap with peers still queued to be asked, and settles back to
     * {@link #MAX_CONCURRENT_IDLE_TARGET} when nothing is held.
     */
    private class NetDBMaxConcurrentParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps concurrent NetDB searches. */
        NetDBMaxConcurrentParam() {
            super("netdb.maxConcurrent", "NetDB max concurrent searches",
                  SUB_NETDB,

                  4, 64, 1, "netDb.searchFanoutCapped", _context);
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setMaxConcurrentDefault(value);
        }

        protected int getRuntimeValue() {
            return IterativeSearchJob.getMaxConcurrentDefault();
        }

        /**
         * <p>Cap-bound searches this cycle, counted as events. The stat's value is
         * how many queries were outstanding when the cap closed the search, so
         * the mean says how deep the fan-out was, not how often the cap bound.
         */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(ctx, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.searchFanoutCapped events: searches with peers left
            // to ask that the cap stopped, which is this cap binding, measured
            // where it happens.
            double searchCount = getAdditionalEventCount(_context, "netDb.searchCount");
            double lsDropped = getAdditionalStat(_context, "client.requestLeaseSetDropped");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean leaseRequestsDropped = !Double.isNaN(lsDropped) && lsDropped > 0;

            if (systemBusy)
                return current;

            // Searches are queueing on the cap: add a slot. Refuse the growth only
            // if the leaseSet request path is already shedding work.
            if (!Double.isNaN(observed) && observed > 0)
                return leaseRequestsDropped ? current : Math.min(_max, current + _step);

            // Nothing queueing and search volume well under the cap: settle toward
            // the idle target, so a quiet router keeps real search capacity rather
            // than drifting to the floor and ramping up one slot per cycle when the
            // first cold destination shows up.
            if (!Double.isNaN(searchCount) && searchCount < current &&
                current != MAX_CONCURRENT_IDLE_TARGET)
                return current > MAX_CONCURRENT_IDLE_TARGET ? Math.max(MAX_CONCURRENT_IDLE_TARGET, current - _step)
                                                            : Math.min(MAX_CONCURRENT_IDLE_TARGET, current + _step);

            return current;
        }
    }

    /**
     * <p>NetDB single search time (per-peer reply budget, ms).
     * Derived from how long our own successful searches take divided by the rounds
     * they needed. While searches are failing this only ever grows: a peer that
     * misses the window is written off as a dead peer, so tightening the window
     * during a failure converts slow peers into failed ones and feeds the loop.
     */
    private class NetDBSingleSearchTimeParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes one NetDB search round in ms. */
        NetDBSingleSearchTimeParam() {
            // 2500..8000 brackets the untuned SINGLE_SEARCH_TIME of 6s. The old
            // 1000ms floor was a sixth of stock, and live routers were pinned there
            // with LeaseSet searches timing out per peer.
            super("netdb.singleSearchTime", "NetDB search timeout (ms)",
                  SUB_NETDB,

                  2500, 8000, 250, "netDb.successTime", _context);
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setSingleSearchTime(value);
        }

        protected int getRuntimeValue() {
            return IterativeSearchJob.getSingleSearchTime(_context, 6000);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.successTime (ms): the whole outgoing search, which
            // is what this per-peer budget bounds. netDb.successRetries says how
            // many extra rounds that search needed, so the pair gives the mean
            // cost of one round — the per-peer figure — without borrowing the
            // total cap's job.
            double successes = getAdditionalEventCount(_context, "netDb.successTime");
            double failures = getAdditionalEventCount(_context, "netDb.failedTime");
            double okRetries = getAdditionalStat(_context, "netDb.successRetries");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            double ratio = searchFailureRatio(successes, failures);
            boolean failing = !Double.isNaN(ratio) && ratio > SEARCH_FAIL_RATIO;

            if (systemBusy)
                return current;

            // Searches are failing: raise the per-peer budget. This is the whole
            // point of the group — a lookup failure must widen the time the next
            // lookup gets, never narrow it.
            if (failing)
                return Math.min(_max, current + _step);

            double perPeer = perPeerSearchTimeMs(observed, okRetries);
            // No completed successful search to learn from: hold. Drifting to the
            // floor here is what starved cold-destination lookups.
            if (Double.isNaN(perPeer))
                return current;

            int target = (int) Math.max(_min, Math.min(_max, perPeer));
            // Dead zone: a value within one step of target is close enough.
            if (Math.abs(target - current) <= _step)
                return current;

            return clamp(current, target, _step);
        }
    }

    /**
     * <p>LeaseSet lookup deadline cap, in ms.
     * Adaptive: targets ~4x the observed client.leaseSetFoundRemoteTime so client
     * connects don't stall behind a doomed LeaseSet search, which streaming
     * retransmits paper over. RouterInfo lookups are unaffected.
     * Grows toward the ceiling when failing lookups run up against the deadline,
     * meaning client.leaseSetFailedRemoteTime near the cap, and won't shrink while
     * LeaseSet lookups are failing or the system is congested.
     */
    private class LsLookupTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the LeaseSet lookup timeout in ms. */
        LsLookupTimeoutParam() {
            super("MAX_LS_LOOKUP_TIME", "LeaseSet lookup timeout (ms)",
                  SUB_NETDB,

                  3000, 15000, 1000, "client.leaseSetFoundRemoteTime", _context);
        }

        /**
         * <p>Ceiling the setter will actually accept.
         * <p>{@link IterativeSearchJob#setMaxLeaseSetLookupTime} clamps to
         * {@code getMaxSearchTime()}, which the operator controls through
         * {@code netdb.maxSearchTime} (floor 10s). With the constructor's fixed 15s
         * ceiling, an operator who set the search time to 10s left this parameter a
         * 5s band it could never move into: every target above 10s was rewritten on
         * the way in and read back as unchanged.
         *
         * @param ctx router context, unused
         * @return the highest value {@code setMaxLeaseSetLookupTime()} can hold
         * @since 0.9.72+
         */
        @Override
        protected int getDefaultMax(RouterContext ctx) {
            return Math.min(_defaultMax, lsLookupCeilingMs());
        }

        /**
         * <p>This parameter's ceiling is the search-time cap another Tuner parameter
         * holds right now, so it moves whenever that one does and no stored range can
         * track it.
         *
         * @return true, the ceiling is another parameter's applied value
         */
        @Override
        protected boolean rangeTracksLiveState() {
            return true;
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setMaxLeaseSetLookupTime(value);
        }

        protected int getRuntimeValue() {
            return IterativeSearchJob.getMaxLeaseSetLookupTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = client.leaseSetFoundRemoteTime (ms): time for successful
            // remote LeaseSet lookups, the exact operation this cap bounds.
            // Base target ~4x avg success time, floored by _min.
            // Cross-refs:
            //   client.leaseSetFailedRemoteTime — how long failing LS lookups run;
            //     if near the current cap, the cap is truncating searches.
            //   netDb.lookupsFailedLeaseSet — failure event count (are we failing?).
            //   jobQueue.jobLag — CPU pressure; don't chase timeouts while congested.
            double failTime = getAdditionalStat(_context, "client.leaseSetFailedRemoteTime");
            double lsFails = getAdditionalEventCount(_context, "netDb.lookupsFailedLeaseSet");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean failsElevated = !Double.isNaN(lsFails) && lsFails > 0;
            // Failures are running up against the deadline: searches are being
            // truncated, so a longer cap would let more of them complete.
            boolean capBinding = failsElevated && !Double.isNaN(failTime) &&
                                 failTime >= current * 0.9;

            // Refresh this cycle's runner request in one call. Growing the
            // timeout means each search occupies a job runner longer, so ask
            // for headroom while the cap is truncating searches, and withdraw
            // the claim when it is not. A release-then-request pair let the
            // scaler's check land between the two and see a floor 2 lower.
            _context.jobQueue().setJobRunners("ls-lookup", capBinding ? 2 : 0, 30_000);

            int target;
            if (Double.isNaN(observed)) {
                target = current;
            } else {
                target = Math.max(_min, (int) (observed * 4));
            }

            // Grow toward the ceiling when the cap is truncating otherwise-viable
            // searches — successTime alone can't see this (only fast wins count).
            if (capBinding)
                return Math.min(_max, current + _step);

            // Don't shrink while LeaseSet lookups are failing or the system is
            // congested — give in-flight searches room to complete.
            if (target < current && (failsElevated || systemBusy))
                return current;

            // Hysteresis: leave alone when already close to target.
            if (current >= target - _step && current <= target + _step)
                return current;

            return clamp(current, target, _step);
        }
    }

    /**
     * <p>RouterInfo lookup deadline cap, in ms. One value, two consumers: the
     * iterative search itself ({@code IterativeSearchJob.setMaxRouterInfoLookupTime()})
     * and the time a transit build is left waiting for its next hop
     * ({@code BuildHandler.setNextHopLookupTimeout()}).
     * <p>Adaptive: targets ~6x the observed {@code netDb.successTime}, the average
     * time of a successful NetDb lookup of a RouterInfo or a LeaseSet, so a search
     * that is merely slow is not cut off, and grows toward the ceiling while failed
     * searches run up against it ({@code netDb.failedTime} near the cap). Cutting
     * off a viable search is what inflates the network-wide build timeout rate: a
     * dropped next-hop lookup sends no reject, so the originator burns its whole
     * reply budget waiting for a build that was never going to be answered.
     * <p>The search's deadline and the build's patience are different budgets, so
     * the value handed to the build path is capped to the reply budget that build
     * is being held inside, where the build reads it - see
     * {@code BuildHandler.getNextHopLookupTimeout()}.
     */
    private class RiLookupTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the RouterInfo lookup timeout in ms. */
        RiLookupTimeoutParam() {
            // Primary signal is netDb.successTime: "Time for successful NetDb lookup"
            // (RouterInfo AND LeaseSet), which fires on every successful iterative
            // lookup. Cross-refs from tunnel.buildLookupSuccess catch the all-fail
            // case where netDb.successTime has no events.
            super("MAX_RI_LOOKUP_TIME", "RouterInfo lookup timeout (ms)",
                  SUB_NETDB,

                  // 5000..12000: the ladder's own binding test is "failed searches
                  // run to the cap", and it has been true continuously - failed
                  // NetDb searches average 8.7s and peak at 12.9s while 81% of the
                  // deferred lookups a transit build depends on fail. A cap of 8s
                  // left the parameter pinned at its ceiling with the signal still
                  // asking for more. The build path is protected separately, by
                  // clamping what it is handed to the reply budget it serves.
                  // The min is setMaxRouterInfoLookupTime()'s own floor of 5s —
                  // it was 3s here, so every target in 3000-4999 was rewritten up
                  // to 5000 on the way in and the parameter could never reach its
                  // own bottom. Step 500 keeps changes gradual across the range.

                  5000, 12000, 500, "netDb.successTime", _context);
        }

        /**
         * <p>Floor the setter honours, so the parameter's own minimum is reachable.
         *
         * @param ctx router context, unused
         * @return {@link #riLookupFloorMs()}
         * @since 0.9.72+
         */
        @Override
        protected int getDefaultMin(RouterContext ctx) {
            return riLookupFloorMs();
        }

        protected void applyValue(int value) {
            IterativeSearchJob.setMaxRouterInfoLookupTime(value);
            BuildHandler.setNextHopLookupTimeout(value);
        }

        protected int getRuntimeValue() {
            return IterativeSearchJob.getMaxRouterInfoLookupTime();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(RateConstants.TEN_MINUTES);
            if (rate == null || rate.getLastEventCount() == 0) {
                rate = rs.getRate(RateConstants.ONE_HOUR);
                if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.successTime (ms): avg successful NetDb lookup (RI + LS).
            // Scale ~6x the avg so the cap comfortably covers slow searches, floored by _min.
            double riFails = getAdditionalEventCount(_context, "netDb.lookupsFailedRouterInfo");
            double failTime = getAdditionalStat(_context, "netDb.failedTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double buildLookupSuccess = getAdditionalStat(_context, "tunnel.buildLookupSuccess");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean failsElevated = !Double.isNaN(riFails) && riFails > 0;
            // Failed RI lookups are running up against the deadline: the cap is
            // truncating otherwise-viable searches, so grow it (success-time alone
            // can't see this — only the fast wins are counted).
            boolean capBinding = failsElevated && !Double.isNaN(failTime)
                                 && failTime >= current * 0.9;
            // tunnel.buildLookupSuccess records 0 per failed deferred lookup, 1 per
            // success. An avg < 0.5 means more failures than successes — all-fail
            // is the most common scenario when the timeout is too short.
            boolean lookupAllFailing = !Double.isNaN(buildLookupSuccess)
                                       && buildLookupSuccess < 0.5;

            // Refresh this cycle's runner request in one call, withdrawing it
            // when the lookups are not all failing. Setting the claim replaces
            // it, so it cannot accumulate across cycles the way a request with
            // no matching release does.
            _context.jobQueue().setJobRunners("ri-lookup", lookupAllFailing ? 2 : 0, 30_000);

            int target;
            if (Double.isNaN(observed)) {
                target = current;
            } else {
                target = Math.max(_min, (int) (observed * 6));
            }

            // Grow toward the ceiling when the cap is truncating searches or
            // when deferred lookups are failing en masse (timeout too short).
            // If lookups still all fail after a few growth steps, stop growing —
            // the problem isn't the timeout, so burning more time on doomed
            // lookups just adds latency.
            if (capBinding)
                return Math.min(_max, current + _step);
            if (lookupAllFailing) {
                if (current >= _min + _step * 2)
                    return current;
                return Math.min(_max, current + _step);
            }

            // Don't shrink while RouterInfo lookups are failing or the system is
            // congested — give in-flight searches room to complete.
            if (target < current && (failsElevated || systemBusy))
                return current;

            // Hysteresis: leave alone when already close to target.
            if (current >= target - _step && current <= target + _step)
                return current;

            return clamp(current, target, _step);
        }
    }

    // =====================================================================
    // NetDB: lease republish window and fanout
    // =====================================================================

    /**
     * <p>Lease republish message window (ms) — how long the store sent to heal
     * the network after a successful search may live. A too-short window drops
     * the multi-hop store messages on a loaded network, so lease copies never
     * reach the closest floodfills. Scales with network latency and grows when
     * republished searches are failing.
     */
    private class ResendTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the NetDB republish window in ms. */
        ResendTimeoutParam() {
            // Floor 15s: the untuned value is 30s and a 5s window was measured to
            // drop the heal stores outright, so the tuner may relax only this far.
            super("netdb.resendTimeout", "NetDB republish window (ms)",
                  SUB_NETDB,

                  15 * 1000, 30 * 1000, 2000, "netDb.ackTime", _context);
        }

        protected void applyValue(int value) {
            SearchJob.setResendTimeout(value);
        }

        protected int getRuntimeValue() {
            return (int) SearchJob.getResendTimeout();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.ackTime (ms): how long a peer takes to ACK a DbStore,
            // i.e. the round trip this window has to cover for the republish stores.
            // transport.sendProcessingTime measured local queueing on successful
            // sends only, so it read "fast" exactly when stores were not landing.
            double republishFails = getAdditionalEventCount(_context, "netDb.republishLeaseSetFail");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");

            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean failing = !Double.isNaN(republishFails) && republishFails > 0;

            if (systemBusy)
                return current;

            // Republish stores are not landing: widen the window so the multi-hop
            // stores survive the trip.
            if (failing)
                return Math.min(_max, current + _step);

            // Stores are ACKed promptly and nothing is failing: relax toward the
            // floor, keeping four round trips of headroom.
            if (!Double.isNaN(observed) && observed * 4 < current)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Max peers a lease is republished to after a successful search, on top of
     * the peers that already answered. More copies = healthier lease storage,
     * but each copy is a real store message. AIMD on the republish volume:
     * grow the fanout when republished stores stay missing, shrink it when the
     * system or the network is congested.
     */
    private class LeaseResendCountParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the lease republish fanout. */
        LeaseResendCountParam() {
            super("netdb.leaseResendCount", "Lease republish fanout",
                  SUB_NETDB,

                  5, 10, 1, "netDb.republishQuantity", _context);
        }

        protected void applyValue(int value) {
            SearchJob.setLeaseResendCount(value);
        }

        protected int getRuntimeValue() {
            return SearchJob.getLeaseResendCount();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = netDb.republishQuantity: how many peers got a republish
            // per completed successful search. Near the cap means the heal fanout
            // is saturating; a trickle or silence (NaN) means copies are few.
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;

            if (systemBusy)
                return current;

            // No republish events at all: searches aren't healing, fan out.
            if (Double.isNaN(observed) || observed <= 0)
                return Math.min(_max, current + _step);

            // Copy volume near the cap: leave headroom instead of sitting maxed.
            if (observed >= current)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Breadth (concurrent exploratory searches) of the exploratory search
     * cycle. Scaffolds the network while there are few routers known; raising
     * it warms more neighbors at the cost of more query traffic. Config value
     * is read by {@link ExploreJob} at each job construction.
     * <p>The stat it watches is the fast-tier peer count - the population the
     * exploratory tunnels are picked from - because that is what a wider search
     * is for. The search volume the parameter itself sets cannot be its own
     * feedback: a breadth of 1 makes {@code netDb.searchCount} average 1.0, so
     * the value confirms itself at any setting.
     */
    private class ExploreBredthParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the exploratory search breadth. */
        ExploreBredthParam() {
            super("router.exploreBredth", "Exploratory search breadth",
                  SUB_NETDB,

                  1, 6, 1, "peer.fastPeerCount", _context);
        }

        protected void applyValue(int value) {
            ExploreJob.setExploreBredth(value);
        }

        protected int getRuntimeValue() {
            int tuned = ExploreJob.getExploreBredth(_context);
            if (tuned > 0)
                return tuned;
            int rv = _context.getProperty(ExploreJob.PROP_EXPLORE_BREDTH, -1);
            if (rv < 1 || rv > _max)
                rv = ExploreJob.EXPLORE_BREDTH;
            return rv;
        }

        /** <p>Read the observed stat for autotuning decisions. */
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // observed = peer.fastPeerCount, the tier a wider search exists to fill
            int current = getRuntimeValue();
            double known = _context.netDb().getKnownRouters();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean systemBusy = !Double.isNaN(jobLag) && jobLag > 100;
            boolean tierShort = !Double.isNaN(observed) &&
                                observed < ProfileOrganizer.getDefaultMinFastPeers();
            return exploreBreadthTarget(current, _factoryDefault, _min, _max,
                                        known, systemBusy, tierShort);
        }
    }

    /**
     * <p>Pure decision: how many exploratory searches to run concurrently.
     * <p>A search costs one outbound message per breadth, so the ceiling is a
     * traffic question, not a correctness one. What makes it worth spending is
     * demand for peers: a network database still being built, or a fast-tier
     * population below the floor the peer selector wants. What makes it worth
     * holding down is the job queue being behind.
     * <p>With none of those signals the answer is the shipped value. Walking to
     * the range floor whenever the network database is merely large leaves every
     * healthy router searching one peer a cycle, and nothing in the rule can
     * reverse it - measured live, breadth sat at 1 of a 1-6 band with 6,097
     * routers known and the fast tier at its own floor.
     *
     * @param current the breadth in effect
     * @param factoryDefault the shipped breadth
     * @param min the band floor
     * @param max the band ceiling
     * @param knownRouters routers in the network database, 0 or NaN when unknown
     * @param systemBusy true while the job queue is behind
     * @param tierShort true while the fast-tier peer count is under its floor
     * @return the breadth to apply, inside {@code [min, max]}
     * @since 0.9.72+
     */
    static int exploreBreadthTarget(int current, int factoryDefault, int min, int max,
                                    double knownRouters, boolean systemBusy,
                                    boolean tierShort) {
        if (systemBusy)
            return Math.max(min, current - 1);
        if (!Double.isNaN(knownRouters) && knownRouters > 0 &&
            knownRouters < BOOTSTRAP_KNOWN_ROUTERS)
            return Math.min(max, current + 1);
        if (tierShort)
            return Math.min(max, current + 1);
        int settled = Math.min(max, Math.max(min, factoryDefault));
        if (current > settled)
            return current - 1;
        if (current < settled)
            return current + 1;
        return current;
    }

    /**
     * <p>Network-database size below which the router is still learning the network
     * and a wider search pays for itself.
     *
     * @since 0.9.72+
     */
    static final int BOOTSTRAP_KNOWN_ROUTERS = 1500;

    // =====================================================================
    // Transport params (additional)
    // =====================================================================

    /**
     * <p>Max concurrent SSU session establishment.
     */
    private class MaxConcurrentEstablishParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps concurrent I2NP handshakes. */
        MaxConcurrentEstablishParam() {
            super("i2np.udp.maxConcurrentEstablish", "I2NP max concurrent handshakes",
                  SUB_TRANSPORT,

                  32, 1024, 32, "udp.outboundEstablishTime", _context);
        }

        protected void applyValue(int value) {
            EstablishmentManager.setMaxConcurrentEstablish(value);
        }

        protected int getRuntimeValue() {
            return EstablishmentManager.getMaxConcurrentEstablishTuned(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.outboundEstablishTime (avg ms per outbound handshake)
            // Cross-refs: udp.establishRejected (hitting limit), udp.establishOverflow (queue overflow),
            //             udp.sendFailed (hard failures), jobLag (CPU)
            double rejected = getAdditionalStat(_context, "udp.establishRejected");
            double overflow = getAdditionalStat(_context, "udp.establishOverflow");
            double sendFailed = getAdditionalStat(_context, "udp.sendFailed");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;

            boolean slowEstablish = !Double.isNaN(observed) && observed > 5000;
            boolean hittingLimit = !Double.isNaN(rejected) && rejected > 0;
            boolean overflowing = !Double.isNaN(overflow) && overflow > 0;
            boolean failing = !Double.isNaN(sendFailed) && sendFailed > 0;

            // Hitting the limit + fast establishes + no CPU pressure = raise limit
            if (hittingLimit && !slowEstablish && !cpuPressure)
                return Math.min(_max, current + _step * 2);

            // Overflow + fast establishes = raise limit
            if (overflowing && !slowEstablish && !cpuPressure)
                return Math.min(_max, current + _step);

            // Failures + fast establishes + no CPU = raise limit
            if (failing && !slowEstablish && !cpuPressure)
                return Math.min(_max, current + _step);

            // Slow establishes + hitting limit = hold (latency problem, not concurrency)
            if (slowEstablish && hittingLimit)
                return current;

            // Slow establishes = decrease (overloaded, reduce concurrency)
            if (slowEstablish && cpuPressure)
                return Math.max(_min, current - _step);

            // No pressure + low establish time + headroom = grow for spikes
            if (!slowEstablish && !hittingLimit && !overflowing && !failing && !cpuPressure && observed < 1000)
                return Math.min(_max, current + Math.max(1, _step / 2));

            // High load + no establishment activity = shrink
            if (cpuPressure && !hittingLimit && !overflowing && !failing)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    // =====================================================================
    // Peer management params
    // =====================================================================

    /**
     * <p>Max peer profiles in memory.
     */
    private class MaxProfilesParam extends BaseParam {

        /** <p>Creates the parameter that caps the peer profiles kept in RAM. */
        MaxProfilesParam() {
            super("profileOrganizer.maxProfiles", "Max peer profiles in RAM",
                  SUB_PEER,

                  800, Math.min(ProfileOrganizer.ABSOLUTE_MAX_PROFILES,
                      Math.max(ProfileOrganizer.MIN_MAX_PROFILES,
                          (int) (SystemVersion.getMaxMemory() / (128 * 1024)))),
                  200, "peer.activeProfileCount", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setDefaultMaxProfiles(value);
        }

        protected int getRuntimeValue() {
            return ProfileOrganizer.getDefaultMaxProfilesValue();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>Compute the target value from memory headroom.
         * <p>This parameter bounds a memory store, so memory is the only input it
         * needs. It previously took {@code peer.fastPeerCount} and an hourly
         * profile-count trend instead, which made it a memory cap governed by peer
         * quality: raising it required more than 30% of the current cap to be fast
         * peers, so a router holding 1594 profiles and 375 fast peers could never
         * raise its own cap. {@link ProfileOrganizer#enforceProfileCap} then
         * pinned the store one profile above the cap and evicted continuously to
         * stay there, shedding roughly 80 profiles a minute against a network
         * database of more than 5000 peers. The cap could not respond to the churn
         * because the churn was the reason the gate never opened.
         * <p>Peer count is retained only as a tiebreak on how much headroom to
         * grant, so a growing profile store is not penalised while memory is free
         * and a shrinking one is not expanded while memory is tight.
         *
         * @param observed current value of the bound stat, {@code peer.activeProfileCount}
         * @return the target profile count
         * @since 0.9.71+
         */
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double memPressure = getMemoryPressure();

            // Memory is short: give the profiles back immediately, regardless of how
            // many peers we would like to remember.
            if (memPressure > 0.85) { return Math.max(_min, current - _step * 2); }

            // Memory is comfortable. There is no reason to hold the cap down, so let
            // it reach the ceiling the heap can support and stay there. Stopping short
            // of _max here is what produced the permanent churn: the cap parked at an
            // arbitrary mid-range value with the store pinned against it.
            if (memPressure < 0.60) { return _max; }

            // 60-85% used: no strong signal either way. Hold unless the store is
            // nearly empty, in which case reclaim.
            if (!Double.isNaN(observed) && observed < current * 0.2)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Minimum fast-tier peers.
     */
    private class MinFastPeersParam extends BaseParam {

        /** <p>Creates the parameter that floors the fast-tier peer count. */
        MinFastPeersParam() {
            super("profileOrganizer.minFastPeers", "Min fast-tier peers",
                  SUB_PEER,

                  50, 2000, 50, "peer.fastPeerCount", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setDefaultMinFastPeers(value);
        }

        protected int getRuntimeValue() {
            return ProfileOrganizer.getDefaultMinFastPeers();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int maxFast = ProfileOrganizer.getDefaultMaxFastPeers();
            // observed = peer.fastPeerCount (fast peers available)
            // Cross-refs: activeProfileCount, build success rate, send confirm time
            double activeProfiles = getAdditionalStat(_context, "peer.activeProfileCount");
            double buildSuccess = getBuildSuccessRate(_context);
            double confirmTime = getAdditionalStat(_context, "transport.sendProcessingTime");
            double hourlyFastPeers = getAdditionalStatHourly(_context, _statName);

            // Ensure min always stays below max - 100
            int ceiling = Math.max(maxFast - 100, _min);

            boolean largePool = !Double.isNaN(activeProfiles) && activeProfiles > 500;
            boolean sustainedHighFastPeers = !Double.isNaN(hourlyFastPeers) && hourlyFastPeers > current;

            // Peer quality: low latency + good acceptance = more fast peers are useful
            boolean lowLatency = !Double.isNaN(confirmTime) && confirmTime < 200;
            boolean goodAcceptance = buildsHealthy(buildSuccess);
            boolean poorQuality = buildsPoor(buildSuccess) ||
                                  (!Double.isNaN(confirmTime) && confirmTime > 500);

            // Many fast peers + large pool + quality peers = raise minimum
            if (observed > current * 1.5 && largePool && sustainedHighFastPeers)
                return Math.min(ceiling, Math.min(_max, current + _step));

            // Good quality + available peers = raise minimum (quality peers worth keeping)
            if (goodAcceptance && lowLatency && observed > current && largePool)
                return Math.min(ceiling, Math.min(_max, current + _step));

            // Poor quality peers: decrease (fast count is inflated by low-quality peers)
            if (poorQuality && observed < current * 1.2)
                return Math.max(_min, current - _step);

            // Few fast peers OR small pool = decrease minimum
            if (observed < current * 0.6 || !largePool)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Lossy peer demotion threshold.
     * <p>
     * Dynamic version of {@link ProfileOrganizer#PROP_LOSSY_THRESHOLD}: the demotion
     * bar is set from the average loss ratio measured across all peers with fresh
     * loss data, multiplied by the loss factor property (default 1.5), clamped to the
     * configured min/max range. On a clean network the median is near zero and the
     * threshold sits at the configured floor; on a lossy network it rises with the
     * median so only peers meaningfully worse than the typical tier member are demoted.
     *
     * @since 0.9.71+
     */
    private class LossyThresholdParam extends ConditionDrivenParam {

        /** <p>Config property for the multiplier over the average peer loss ratio. */
        private static final String PROP_LOSSY_FACTOR = "profileOrganizer.lossyFactor";

        /** <p>Creates the parameter that sets the lossy-peer demotion threshold in percent. */
        LossyThresholdParam() {
            super("profileOrganizer.lossyThreshold", "Lossy peer demotion threshold (%)",
                  SUB_PEER,

                  5, 50, 1, "udp.packetsRetransmitted", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setLossyThreshold(value / 100.0f);
        }

        protected int getRuntimeValue() {
            return Math.round(ProfileOrganizer.getLossyThreshold(_context) * 100.0f);
        }

        protected double getObservedStat(RouterContext ctx) {
            return _context.profileOrganizer().getMedianLossRatio() * 100.0;
        }

        protected int computeTarget(double observed) {
            // No fresh loss data anywhere: keep the current value, don't chase noise
            if (observed <= 0.0) return getRuntimeValue();
            float factor = _context.getProperty(PROP_LOSSY_FACTOR, 1.5f);
            double target = observed * factor;
            return (int) Math.max(_min, Math.min(_max, Math.round(target)));
        }
    }

    /**
     * <p>Maximum fast-tier peers.
     */
    private class MaxFastPeersParam extends BaseParam {

        /** <p>Creates the parameter that caps the fast-tier peer count. */
        MaxFastPeersParam() {
            super("profileOrganizer.maxFastPeers", "Max fast-tier peers",
                  SUB_PEER,

                  200, 3000, 50, "peer.qualityPeerCount", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setDefaultMaxFastPeers(value);
        }

        protected int getRuntimeValue() {
            return ProfileOrganizer.getDefaultMaxFastPeers();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int minFast = ProfileOrganizer.getDefaultMinFastPeers();
            // observed = peer.qualityPeerCount (fast/high-cap peers with good acceptance + recent activity)
            // Cross-refs: peer.fastPeerCount (raw count), peer.activeProfileCount (total pool)
            double activeProfiles = getAdditionalStat(_context, "peer.activeProfileCount");
            double hourlyQuality = getAdditionalStatHourly(_context, _statName);

            boolean largePool = !Double.isNaN(activeProfiles) && activeProfiles > 500;
            boolean sustainedHighQuality = !Double.isNaN(hourlyQuality) && hourlyQuality > current * 0.8;

            // Ensure max always stays above min + 100
            int floor = Math.min(minFast + 100, _max);

            // Quality peers near or above max + large pool + sustained = raise max
            if (observed > current * 0.85 && largePool && sustainedHighQuality)
                return Math.max(floor, Math.min(_max, current + _step));

            // Well below max = decrease (save resources)
            if (observed < current * 0.4 && observed < floor)
                return Math.max(floor, current - _step);

            // Quality peers declining but still above min = tighten slightly
            if (observed < current * 0.6 && !sustainedHighQuality)
                return Math.max(floor, current - _step);

            return current;
        }
    }

    /**
     * <p>Floor on the high-capacity peer tier, in peers - the size
     * {@code ProfileOrganizer} refills that tier toward.
     */
    private class MinHighCapPeersParam extends BaseParam {

        /** <p>Creates the parameter that floors the high-capacity peer count. */
        MinHighCapPeersParam() {
            super("profileOrganizer.minHighCapacityPeers", "Min high-capacity peers",
                  SUB_PEER,

                  50, 2000, 50, "peer.qualityPeerCount", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setMinHighCapacityPeers(value);
        }

        protected int getRuntimeValue() {
            return ProfileOrganizer.getMinHighCapacityPeers();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int maxHighCap = ProfileOrganizer.getDefaultMaxHighCapPeers();
            // observed = peer.qualityPeerCount (fast/high-cap peers with good acceptance + recent activity)
            // Cross-refs: peer.fastPeerCount, tunnel build success rate
            double fastPeers = getAdditionalStat(_context, "peer.fastPeerCount");
            double buildSuccess = getBuildSuccessRate(_context);
            double hourlyQuality = getAdditionalStatHourly(_context, _statName);

            boolean manyFastPeers = !Double.isNaN(fastPeers) && fastPeers > 300;
            boolean goodBuild = buildsHealthy(buildSuccess);
            boolean sustainedHighQuality = !Double.isNaN(hourlyQuality) && hourlyQuality > current;

            // Ensure min always stays below max - 100
            int ceiling = Math.max(maxHighCap - 100, _min);

            // Quality peers growing + good build success + sustained = raise minimum
            if (observed > current * 1.5 && manyFastPeers && sustainedHighQuality)
                return Math.min(ceiling, Math.min(_max, current + _step));

            // Good build acceptance + many fast peers = more high-cap peers useful
            if (goodBuild && manyFastPeers && observed > current)
                return Math.min(ceiling, Math.min(_max, current + _step));

            // Poor build success or small pool = decrease minimum
            if (buildsPoor(buildSuccess) || observed < current * 0.5)
                return Math.max(_min, Math.max(current - _step, _min));

            // Few quality peers = decrease minimum
            if (observed < current * 0.6)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Ceiling on the high-capacity peer tier, in peers.
     * {@code ProfileOrganizer} never grows the tier past it, however large the
     * NetDb gets, and {@link MinHighCapPeersParam} holds the floor it may not
     * fall below.
     */
    private class MaxHighCapPeersParam extends BaseParam {

        /** <p>Creates the parameter that caps the high-capacity peer count. */
        MaxHighCapPeersParam() {
            super("profileOrganizer.maxHighCapacityPeers", "Max high-capacity peers",
                  SUB_PEER,

                  200, 4000, 50, "peer.qualityPeerCount", _context);
        }

        protected void applyValue(int value) {
            ProfileOrganizer.setDefaultMaxHighCapPeers(value);
        }

        protected int getRuntimeValue() {
            return ProfileOrganizer.getDefaultMaxHighCapPeers();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int minHighCap = ProfileOrganizer.getMinHighCapacityPeers();
            // observed = peer.qualityPeerCount (fast/high-cap peers with good acceptance + recent activity)
            // Cross-refs: peer.fastPeerCount, minHighCapacityPeers (must stay above min)
            double fastPeers = getAdditionalStat(_context, "peer.fastPeerCount");
            double hourlyQuality = getAdditionalStatHourly(_context, _statName);

            boolean manyFastPeers = !Double.isNaN(fastPeers) && fastPeers > 300;
            boolean sustainedHighQuality = !Double.isNaN(hourlyQuality) && hourlyQuality > current * 0.8;

            // Ensure max always stays above min + 100
            int floor = Math.min(minHighCap + 100, _max);

            // Quality peers growing + many fast peers + sustained = raise max
            if (observed > current * 0.85 && manyFastPeers && sustainedHighQuality)
                return Math.max(floor, Math.min(_max, current + _step));

            // Well below max = decrease (save resources)
            if (observed < current * 0.4 && observed < floor)
                return Math.max(floor, current - _step);

            // Quality peers declining but still above min = tighten slightly
            if (observed < current * 0.6 && !sustainedHighQuality)
                return Math.max(floor, current - _step);

            return current;
        }
    }

    // =====================================================================
    // Build timeout params
    // =====================================================================

    /**
     * <p>Build request reply timeout.
     * <p>Primary signal: {@code tunnel.buildTimeoutRate}, a 1-minute average
     * timeout percentage from 0 to 100.  The ratio is volume-independent — 5
     * timeouts in 10 builds, 50%, correctly triggers a ramp, while 5 timeouts in
     * 200 builds, 2.5%, does not.  The raw expire count
     * {@code tunnel.buildClientExpire}
     * inflates with build volume and causes the tuner to over-react at scale.
     * <p>Secondary signals: concurrentBuilds (storm detection),
     * buildSuccessRate (overall health), testSuccessTime (actual tunnel latency),
     * dropLoadBacklog (queue pressure).
     * <p>The value is held in a band by two measurements: {@code
     * tunnel.buildClientSuccess}, the duration of builds that did succeed, and
     * {@code tunnel.buildClientLate}, the duration of the builds that were answered
     * <em>after</em> their deadline. The second only counts when it accounts for a
     * meaningful share of the builds that expired - see {@link
     * #lateAnswerShare(long, long)} - because a tail of 117 answers out of 15,818
     * expirations is the fabric not answering, and holding every expired build's slot
     * longer to catch it costs the throughput the pools are short of. It is raised
     * while under the floor those measurements support and may only be lowered while
     * above it, see {@link
     * #mayLowerBuildBudget(int, int, double)} and
     * {@link #buildBudgetFloorMs(double, double, double, double, int, int)}. The band
     * is not decoration - {@code BuildExecutor}
     * caps its latency-derived deadline at this value plus {@code
     * BuildExecutor.LATENCY_HEADROOM_MS}, so a budget walked under the measured build
     * time lowers the ceiling for every build that follows.
     */
    private class BuildRequestTimeoutParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the build request reply timeout in ms. */
        BuildRequestTimeoutParam() {
            super("i2p.tunnel.build.requestTimeout", "Build request reply timeout (ms)",
                  SUB_ROUTER,

                  // Ceiling raised from 15000 to 30000 so it matches the clamp
                  // calculateAdaptiveTimeoutFromSuccess() already applies to the adaptive value.
                  // The two disagreed: the ladder would allow 30s while every one of this
                  // parameter's increase paths is Math.min(_max, ...), so the autotuner could
                  // never reach the range the ladder permitted and sat pinned at its ceiling
                  // whenever the timeout rate was high - which it is, at roughly 60%. One
                  // layer's ceiling should not silently cap the other's.
                  //
                  // Floor back down from 10000 to 5000. The 10s floor was justified by
                  // BuildExecutor adding an 8s outbound surcharge and an RTT floor of
                  // roughly 10s on top of this base, so "a 5s base cannot produce a budget
                  // below ~10s in any case" - which is circular reasoning that pinned the
                  // value: the floor was high because the surcharges were high, and the
                  // surcharges stayed high because nothing measured the builds. Measured
                  // here over 57 minutes, 93% of successful client builds finished inside
                  // 5s and 1,903 timed out, of which 76 (4%) were answered at all. The
                  // budget was not cutting off builds that would have succeeded; it was
                  // holding a slot for twice as long as an answered build needed. The floor
                  // now matches BuildExecutor.MIN_BUILD_DEADLINE_MS, the bound below which
                  // three hops of crypto and a reply cannot complete honestly.
                  5000, 30000, 1000, "tunnel.buildTimeoutRate", _context);
        }

        protected void applyValue(int value) {
            BuildRequestor.setRequestTimeout(value);
        }

        protected int getRuntimeValue() {
            return BuildRequestor.getRequestTimeout(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStat(ctx, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.buildTimeoutRate (0-100, 1-minute average timeout percentage)
            // Primary signal: ratio of timed-out builds to total builds, smoothed
            // over one minute.  Volume-independent: 5 timeouts in 10 builds (50%)
            // correctly triggers a ramp, while 5 in 200 (2.5%) does not.
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double buildSuccess = getBuildSuccessRate(_context);
            double testTime = getAdditionalStat(_context, "tunnel.testSuccessTime");
            double backlog = getAdditionalStat(_context, "tunnel.dropLoadBacklog");

            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;
            boolean tunnelSlow = !Double.isNaN(testTime) && testTime > 5000;
            boolean buildsBackedUp = !Double.isNaN(backlog) && backlog > 10;

            // No data: no change
            if (Double.isNaN(observed)) return current;
            // Measured completion time is the primary evidence; timeout rate is a proxy that
            // points the wrong way here. Slot-time is dominated by builds that never arrive:
            // over 8h and 26586 builds, 13241 succeeded at 0.58s each (~7.7k slot-seconds)
            // while 11926 timed out at their full 30-45s budget (~441k). Over 98% of build
            // capacity was held by requests that never succeeded.
            //
            // That is not the same as "waiting never converts a timeout". A later 2h
            // window held 2,427 client expiries of which 230 (9.5%) were answered
            // afterwards, at 23-64s, so a tenth of the builds given up on had an answer
            // coming. The floor below turns that evidence into a budget; the decrease
            // stays ahead of the timeout-rate ramps because the builds that never answer
            // at all are still the majority, and holding their slots longer is a pure loss.
            //
            // Checked before the ramps deliberately: the observed>30 and observed>15 branches
            // below raise this value *because* builds are timing out, which is exactly the
            // state in which waiting longer has been shown not to help. Left in front, they
            // made the decrease unreachable and pinned the parameter at its ceiling.
            // Read over BUILD_DURATION_WINDOWS, not the one-minute average this used to
            // read. The same number bounds the budget twice over - it is the floor's
            // main term and the test that says the budget sits far above what builds
            // measure - so a one-minute mean of a handful of builds moved the
            // parameter itself: 125 rewrites in 40 minutes between 5,323ms and
            // 8,323ms, against a 1,000ms step and a timeout-rate signal that never
            // changed state.
            double buildTime = getAdditionalStatWindow(_context, "tunnel.buildClientSuccess",
                                                       BUILD_DURATION_WINDOWS);
            if (Double.isNaN(buildTime)) {
                buildTime = getAdditionalStatWindow(_context, "tunnel.buildExploratorySuccess",
                                                    BUILD_DURATION_WINDOWS);
            }
            double slowBuildTime = getAdditionalStatWindow(_context, "tunnel.buildClientSlow",
                                                           BUILD_DURATION_WINDOWS);
            // The tail this budget cut off, measured from the replies that arrived after
            // their own deadline. Read over an hour, not a minute: this router records
            // 19 late client answers in two hours, so a one-minute window is a coin flip
            // and its average would be a single build's accident.
            double lateAnswerMs = getAdditionalStatHourly(_context, "tunnel.buildClientLate");
            // How much of the expired population that tail accounts for, over the same
            // hour as its average. The average alone cannot carry the decision: 117
            // late answers beside 15,818 expirations is a deadline that gave up on
            // builds nobody answered, and holding every expired build's slot longer to
            // catch them costs the throughput the pools are short of.
            long lateEvents = getAdditionalStatEvents(_context, "tunnel.buildClientLate",
                                                      RateConstants.ONE_HOUR);
            long expiredEvents = getAdditionalStatEvents(_context, "tunnel.buildClientExpire",
                                                         RateConstants.ONE_HOUR);
            double lateShare = lateAnswerShare(lateEvents, expiredEvents);
            // The floor the measurements support, in place of the parameter's own
            // minimum, so the walk below cannot park the budget at the p50 of a
            // successful build - see buildBudgetFloorMs(). Put on the parameter's own
            // step grid so a floor that drifts by less than a step cannot rewrite the
            // value - see budgetFloorOnStepGrid().
            int floor = budgetFloorOnStepGrid(
                    buildBudgetFloorMs(buildTime, slowBuildTime, lateAnswerMs, lateShare,
                                       _min, _max),
                    _step, _min);
            // It used to read tunnel.buildRequestTime, which is not a build duration
            // at all: that stat records how long BuildExecutor took to dispatch the
            // request - message create, map insert, send - a lifetime average of
            // 0.5ms here. Read as if it were seconds and multiplied by 1000, it came
            // out at 500ms against a 10s budget, so "the budget is far above what
            // builds measure" held in every window, the walk ran down to its floor,
            // and the floor alone was keeping the value at 10s.
            //
            // The floor is part of the gate, not just of the step's lower bound:
            // this branch outranks every ramp below it, so with the floor above the
            // current value the two fought each other and the budget oscillated at
            // twice the successful-build average no matter what the late tail said.
            // Measured live on 2026-12-08: the base walked to 6,056ms, capping the
            // inbound deadline at 21s, while late answers averaged 30,346ms.
            boolean budgetFarAboveMeasured =
                !Double.isNaN(buildTime) && buildTime < current * 0.5 && current > floor;
            if (budgetFarAboveMeasured && observed > 10 &&
                mayLowerBuildBudget(current, _step, buildTime))
                return Math.max(floor, current - _step);

            // The budget is below what the measurements say a build takes, so the
            // ceiling BuildExecutor derives from it sits under a duration the
            // network has already beaten. Raise it back into the band.
            // The decrease paths below are gated on the same comparison, so the
            // two together hold the value between the measured floor and the
            // ceiling.
            if (!Double.isNaN(buildTime) && buildTime > 0 && current < floor)
                return Math.min(_max, current + _step);

            // Build storm: DON'T decrease timeout when builds are timing out.
            // If builds expire, the timeout is too short — the storm may be *caused* by
            // short timeouts triggering replacement builds.  Only decrease when the
            // storm has zero expirations (genuine load, not timeout-driven churn).
            // When builds are expiring during a storm, fall through to the normal
            // increase logic below so the timeout grows until expirations stop.
            if (buildStorm) {
                if (observed < 10 && buildsHealthy(buildSuccess) &&
                    mayLowerBuildBudget(current, _step * 2, buildTime))
                    return Math.max(floor, current - _step * 2);
                if (observed < 10)
                    return current;
            }

            // High timeout rate (>30%): aggressive increase — peers need more time.
            // Gated on the late tail: with no answers arriving after the deadline, the
            // extra time buys nothing and this branch fights the measured-floor decrease
            // for the parameter - see timeoutRateRampJustified().
            if (observed > 30 && timeoutRateRampJustified(lateShare))
                return Math.min(_max, current + _step * 2);

            // Moderate timeout rate (15-30%) + low success or builds backed up: increase.
            // Gated on the floor: at the floor the decrease branch above undoes this
            // raise on the next pass, and the two walk the budget across the boundary
            // every cycle - see rampLeavesMeasuredFloor().
            if (observed > 15 && timeoutRateRampJustified(lateShare) &&
                !rampLeavesMeasuredFloor(current, floor, _step) &&
                (buildsBackedUp ||
                buildsWeak(buildSuccess)))
                return Math.min(_max, current + _step);

            // Tunnel tests slow + timeout rate elevated: network latency is high
            if (tunnelSlow && observed > 10 && timeoutRateRampJustified(lateShare) &&
                !rampLeavesMeasuredFloor(current, floor, _step))
                return Math.min(_max, current + _step);

            // Storm cleared (concurrentBuilds < 5) + low timeout rate + no backlog = decrease aggressively
            if (!Double.isNaN(concurrentBuilds) && concurrentBuilds < 5 &&
                observed < 5 && !buildsBackedUp &&
                mayLowerBuildBudget(current, _step * 2, buildTime))
                return Math.max(floor, current - _step * 2);

            // Low timeout rate + high success + no backlog = decrease (room to go faster)
            if (observed < 10 && buildsStrong(buildSuccess) &&
                !buildsBackedUp && mayLowerBuildBudget(current, _step, buildTime))
                return Math.max(floor, current - _step);

            return current;
        }
    }

    /**
     * <p>Build first-hop delivery timeout.
     * Primary signal: {@code tunnel.buildFailFirstHop} (direct first-hop failures).
     */
    private class BuildFirstHopTimeoutParam extends ConditionDrivenParam {

        /**
         * <p>Creates the parameter that tunes the build first-hop delivery
         * timeout in ms. Its bounds are the band {@link BuildRequestor}
         * enforces, not a range of its own: tuning outside it buys a value no
         * dispatch will ever use.
         */
        BuildFirstHopTimeoutParam() {
            super("i2p.tunnel.build.firstHopTimeout", "Build first-hop delivery timeout (ms)",
                  SUB_ROUTER,

                  BuildRequestor.MIN_FIRST_HOP_TIMEOUT_MS, BuildRequestor.MAX_FIRST_HOP_TIMEOUT_MS, 1000,
                  "tunnel.buildFailFirstHop", _context);
        }

        protected void applyValue(int value) {
            BuildRequestor.setFirstHopTimeout(value);
        }

        protected int getRuntimeValue() {
            return BuildRequestor.getFirstHopTimeout(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.buildFailFirstHop event count (first-hop delivery failures per period)
            // Primary signal: if first hops are failing, we need MORE delivery time.
            // Cross-refs: concurrentBuilds (storm detection), dropLoadBacklog (pending build queue),
            //             testSuccessTime (actual tunnel latency),
            //             buildTimeoutRate (overall timeout rate — primary driver of low success)
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double testTime = getAdditionalStat(_context, "tunnel.testSuccessTime");
            double backlog = getAdditionalStat(_context, "tunnel.dropLoadBacklog");
            double timeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");

            boolean buildStorm = !Double.isNaN(concurrentBuilds) && concurrentBuilds > 15;
            boolean tunnelSlow = !Double.isNaN(testTime) && testTime > 5000;
            boolean buildsBackedUp = !Double.isNaN(backlog) && backlog > 10;
            boolean highTimeoutRate = !Double.isNaN(timeoutRate) && timeoutRate > 35;

            // Build storm: DON'T increase (storm = too many concurrent, not timeout issue)
            if (buildStorm) return current;

            // High timeout rate + first-hop failures: increase aggressively
            // (both symptoms point to premature timeout expiry)
            if (highTimeoutRate && observed > 2)
                return Math.min(_max, current + _step * 2);

            // High timeout rate alone: builds need more delivery time
            if (highTimeoutRate)
                return Math.min(_max, current + _step);

            // Builds backed up + first-hop failures: increase (queue pressure + delivery issue)
            if (buildsBackedUp && observed > 2)
                return Math.min(_max, current + _step * 2);

            // First-hop failures = increase timeout (OB delivery needs more time)
            if (observed > 5)
                return Math.min(_max, current + _step * 2);

            // Tunnel tests slow + first-hop failures = increase more aggressively
            if (tunnelSlow && observed > 1)
                return Math.min(_max, current + _step * 2);

            if (observed > 2)
                return Math.min(_max, current + _step);

            // Storm cleared + no first-hop failures + backlog drained + low timeout rate = decrease
            if (!Double.isNaN(concurrentBuilds) && concurrentBuilds < 5 && observed < 1 && !buildsBackedUp && !highTimeoutRate)
                return Math.max(_min, current - _step * 2);

            // No failures + backlog drained + low timeout rate = decrease (room to go faster)
            if (observed < 1 && !buildsBackedUp && !highTimeoutRate)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Floor for {@code MaxConcurrentBuildsParam}. A build reply arrives in
     * milliseconds on a healthy path, so at these rates the cap is not
     * protecting anything - it is the queue in front of every replacement
     * build. On a live router carrying 1,498 tunnels the ladder had walked the
     * value down to the old floor of 16, where a pool whose tunnels die in a
     * burst waits behind every other pool for a slot.
     *
     * @since 0.9.72+
     */
    static final int MAX_CONCURRENT_BUILDS_FLOOR = 64;

    /**
     * <p>Ceiling for {@code MaxConcurrentBuildsParam} - twice the floor, so the
     * ladder still has room to widen the queue on a router with more pools than
     * the floor covers, while staying below the limit {@code BuildExecutor}
     * would clamp to anyway.
     *
     * @since 0.9.72+
     */
    static final int MAX_CONCURRENT_BUILDS_CEILING = 2 * MAX_CONCURRENT_BUILDS_FLOOR;

    /**
     * <p>Tunes maximum concurrent tunnel builds based on success rate and backlog.
     * <p>Primary signal: {@code tunnel.buildSuccessRate} (0.0-1.0).
     * Cross-refs: {@code tunnel.concurrentBuilds}, {@code tunnel.buildClientExpire},
     * {@code tunnel.dropLoadBacklog}, {@code tunnel.testSuccessTime},
     * {@code jobQueue.jobLag}, {@code udp.avgSendWindow}, {@code udp.congestionOccurred},
     * {@code tunnel.buildRequestTime}, {@code tunnel.buildHandler.queueSize},
     * {@code tunnel.nextHopLookupSuccessTime}, {@code router.tunnelBacklog}.
     * <p>Increases when builds fail or hit banned or rejected peers, since more
     * attempts are needed to find cooperative ones. Decreases only under
     * transport congestion, CPU pressure, or handler backup.  The old
     * death-spiral path - decrease on low success plus slow builds - is replaced
     * with an increase: when success is low, we need more volume to find good peers.
     * Uses 2x step for aggressive increase during ban-hit cascades.
     *
     * @since 0.9.70+
     */
    private class MaxConcurrentBuildsParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps concurrent tunnel builds. */
        MaxConcurrentBuildsParam() {
            super("tunnel.build.maxConcurrent", "Tunnel max concurrent builds",
                  SUB_TUNNEL,

                  MAX_CONCURRENT_BUILDS_FLOOR, MAX_CONCURRENT_BUILDS_CEILING, 4,
                  "tunnel.buildSuccessRate", _context);
        }

        protected void applyValue(int value) {
            BuildExecutor.setMaxConcurrentBuilds(value);
        }

        protected int getRuntimeValue() {
            return BuildExecutor.getMaxConcurrentBuilds();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.buildSuccessRate (normalized 0.0-1.0)
            // Cross-refs: concurrentBuilds (current usage), buildClientExpire (timeouts),
            //             dropLoadBacklog (pending builds), testSuccessTime (latency),
            //             buildRequestTime (build latency), buildHandler.queueSize (queue depth),
            //             congestionOccurred (CWIN at congestion)
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            double buildExpires = getAdditionalEventCount(_context, "tunnel.buildClientExpire");
            double backlog = getAdditionalStat(_context, "tunnel.dropLoadBacklog");
            double testTime = getAdditionalStat(_context, "tunnel.testSuccessTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double sendWindow = getAdditionalStat(_context, "udp.avgSendWindow");
            boolean cwinCollapsed = !Double.isNaN(sendWindow) && sendWindow < 20000;
            double congCWIN = getAdditionalStat(_context, "udp.congestionOccurred");
            boolean congestionActive = transportCongested(congCWIN);
            double buildTime = getAdditionalStat(_context, "tunnel.buildRequestTime");
            boolean buildsSlow = !Double.isNaN(buildTime) && buildTime > 15000;
            double handlerQueue = getAdditionalStat(_context, "tunnel.buildHandler.queueSize");
            boolean handlerBackedUp = !Double.isNaN(handlerQueue) && handlerQueue > 50;
            double lookupTime = getAdditionalStat(_context, "tunnel.nextHopLookupSuccessTime");
            boolean lookupsSlow = !Double.isNaN(lookupTime) && lookupTime > 10000;
            double banHits = getAdditionalEventCount(_context, "tunnel.buildBanHit");
            double testFails = getAdditionalStat(_context, "tunnel.testFailedTime");
            double buildRejects = getAdditionalEventCount(_context, "tunnel.buildClientReject");
            double buildTimeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            boolean timeoutsHigh = !Double.isNaN(buildTimeoutRate) && buildTimeoutRate > 20;

            boolean successHigh = buildsStrong(observed);
            boolean successLow = buildsWeak(observed);
            boolean successSteady = buildsHealthy(observed) && buildsBelowStrong(observed);
            boolean buildsExpiring = !Double.isNaN(buildExpires) && buildExpires > 10;
            boolean buildsBackedUp = !Double.isNaN(backlog) && backlog > 20;
            boolean buildsSlowLegacy = !Double.isNaN(testTime) && testTime > 10000;
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean usingCapacity = !Double.isNaN(concurrentBuilds) && concurrentBuilds > current * 0.7;
            boolean banHitsHigh = !Double.isNaN(banHits) && banHits > 20;
            boolean testsFailing = !Double.isNaN(testFails) && testFails > 0;
            boolean rejectionsHigh = !Double.isNaN(buildRejects) && buildRejects > 10;

            // Transport congested: builds compete with data for bandwidth — back off hard
            if (cwinCollapsed || congestionActive)
                return Math.max(_min, current - _step * 2);

            // Build handler backed up + slow = decrease (processing bottleneck, not demand)
            if (handlerBackedUp && buildsSlow)
                return Math.max(_min, current - _step);

            // Ban hits high + success low = increase (need more attempts to find eligible peers)
            if (banHitsHigh && successLow)
                return Math.min(_max, current + _step * 2);

            // Tests failing + success low + no congestion = increase (replace dead tunnels faster)
            if (testsFailing && successLow && !cwinCollapsed && !congestionActive && !cpuPressure)
                return Math.min(_max, current + _step);

            // Builds being rejected + success low + no congestion = increase (find cooperative peers)
            if (rejectionsHigh && successLow && !cwinCollapsed && !congestionActive && !cpuPressure)
                return Math.min(_max, current + _step);

            // Startup / high demand: builds backed up + success ok = increase
            if (buildsBackedUp && (successHigh || buildsHealthy(observed)) && !cpuPressure && !cwinCollapsed && !congestionActive)
                return Math.min(_max, current + _step * 2);

            // Builds expiring + success ok = increase (peers can handle more)
            if (buildsExpiring && (successHigh || buildsHealthy(observed)) && !cpuPressure && !cwinCollapsed && !congestionActive)
                return Math.min(_max, current + _step);

            // Using most capacity + no issues = increase cautiously
            if (usingCapacity && successHigh && !buildsExpiring && !cpuPressure && !cwinCollapsed && !congestionActive)
                return Math.min(_max, current + _step);

            // Success dropping + builds slow + no congestion/pressure = increase (need volume for good peers)
            if (successLow && (buildsSlowLegacy || buildsSlow) && !cpuPressure && !cwinCollapsed && !congestionActive)
                return Math.min(_max, current + _step);

            // High timeout rate + success low + no congestion = increase (need more attempts for slow network)
            if (timeoutsHigh && successLow && !cpuPressure && !cwinCollapsed && !congestionActive)
                return Math.min(_max, current + _step);

            // Low success + CPU pressure = hold steady (system can't handle more)
            if (successLow && cpuPressure)
                return current;

            // Low success + lookups slow + no congestion = hold (wait for looksups to recover)
            if (successLow && lookupsSlow && !cwinCollapsed && !congestionActive)
                return current;

            // Steady state + no strong signals = hold (avoid oscillation)
            if (successSteady && !buildsBackedUp && !buildsExpiring && !cpuPressure
                && !cwinCollapsed && !congestionActive && !timeoutsHigh && !testsFailing)
                return current;

            // Using less than 30% capacity + high success + no backlog = decrease (steady state)
            if (!Double.isNaN(concurrentBuilds) && concurrentBuilds < current * 0.3
                && successHigh && !buildsBackedUp && !buildsExpiring && !cwinCollapsed && !congestionActive)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Consecutive cycles with ample peer supply required before the activity
     * window tightens again. A single ample reading must not withdraw relief
     * from pools that are still refilling, so the window holds for this many
     * cycles rather than snapping to the floor immediately.
     * @since 0.9.71+
     */
    private static final int HEALTHY_CYCLES_TO_TIGHTEN = 3;

    /**
     * <p>Next window multiplier for a tuning cycle, keyed on peer supply.
     * <p>Pure so the policy is testable without a router. The multiplier is the
     * ceiling {@link net.i2p.router.tunnel.pool.TunnelPeerSelector#windowMultiplierFor}
     * allows for the current fast-peer count, and widening applies in one step
     * because scarcity is not noisy the way a single build-success sample was.
     * Tightening waits for {@link #HEALTHY_CYCLES_TO_TIGHTEN} consecutive cycles
     * with ample supply, so a momentary dip cannot withdraw relief from a pool
     * that is still refilling.
     *
     * @param fastPeers    peers currently classified fast
     * @param startupGrace true during the startup grace period
     * @param healthyCycles consecutive cycles observed with ample peer supply
     * @param min          floor, e.g. 1
     * @param max          ceiling, e.g. 4
     * @param step         retained for call-site symmetry; the gate is continuous
     * @return the multiplier to apply
     * @since 0.9.71+
     */
    static int nextWindowMultiplier(int fastPeers, boolean startupGrace, int healthyCycles,
                                    int min, int max, int step) {
        return nextWindowMultiplier(fastPeers, startupGrace, healthyCycles, min, max, step,
                                    TunnelPeerSelector.SCARCE_FAST_PEERS);
    }

    /**
     * <p>As above, with the scarcity threshold derived from the router's fast-tier
     * minimum.
     *
     * @param fastPeers    peers currently classified fast
     * @param startupGrace true during the startup grace period
     * @param healthyCycles consecutive cycles observed with ample peer supply
     * @param min          floor, e.g. 1
     * @param max          ceiling, e.g. 4
     * @param step         retained for call-site symmetry; the gate is continuous
     * @param scarceThreshold the fast-peer count at or above which supply is ample
     * @return the multiplier to apply
     * @since 0.9.72+
     */
    static int nextWindowMultiplier(int fastPeers, boolean startupGrace, int healthyCycles,
                                    int min, int max, int step, int scarceThreshold) {
        int target = TunnelPeerSelector.windowMultiplierFor(fastPeers, startupGrace, min, max, scarceThreshold);
        boolean ample = fastPeers >= scarceThreshold && !startupGrace;
        if (ample && healthyCycles + 1 < HEALTHY_CYCLES_TO_TIGHTEN) {
            // Hold the previous value one more cycle to avoid flapping.
            return Math.max(target, min + step);
        }
        return target;
    }

    /**
     * <p>Tunes the peer-selection activity-window multiplier to the recency window
     * that peer supply actually warrants.
     * <p>The window exists to trade recency for pool thickness when, and only
     * when, the router is short of the peers selection would otherwise use. An
     * earlier version drove it from {@code tunnel.buildSuccessRate} instead,
     * which was a category error: build success measures outcomes, not supply,
     * and is depressed just as much by unresponsive peers, build timeouts and
     * unreachable destinations as by an over-tight recency window. Keying the
     * window to it closed a positive feedback loop — worse builds widened the
     * window, admitting older peers, which worsened the builds — and did so
     * while ample fast and high-capacity peers sat unused.
     * <p>The sole gate is now peer supply, shared with
     * {@link net.i2p.router.tunnel.pool.TunnelPeerSelector} and the pool
     * starvation bypass so all three callers agree. Above
     * {@link net.i2p.router.tunnel.pool.TunnelPeerSelector#SCARCE_FAST_PEERS}
     * fast peers the multiplier stays at its floor regardless of build success.
     * The one exception is the startup grace period, where a cold profile set
     * makes every peer look stale for want of test history rather than fault.
     * <p>Value is a multiplier (1-4) applied to the base activity window.
     *
     * @since 0.9.70+
     */
    private class ActivityWindowParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that multiplies the peer selection activity window. */
        ActivityWindowParam() {
            super("tunnel.peerSelection.activityWindowMultiplier",
                  "Peer activity window multiplier",
                  SUB_TUNNEL,
                  1, 4, 1, "tunnel.buildSuccessRate", _context);
        }

        protected void applyValue(int value) {
            TunnelPeerSelector.setWindowMultiplier(value);
        }

        protected int getRuntimeValue() {
            return TunnelPeerSelector.getWindowMultiplier();
        }

        /**
         * <p>Consecutive cycles observed with ample peer supply, counting toward
         * {@link #HEALTHY_CYCLES_TO_TIGHTEN}. Reset whenever supply is scarce
         * or the router is in its startup grace period, so relief is withdrawn
         * only after sustained evidence that it is no longer needed.
         * @since 0.9.71+
         */
        private int _healthyCycles;

        /**
         * <p>Observed stat, retained for the base-class contract and the console
         * cross-reference only. This param no longer gates on it: build success
         * is an outcome, not a measure of peer supply, so widening the recency
         * window in response to it fed back on itself. See the class javadoc.
         *
         * @return the current build success rate, or NaN when unavailable
         * @since 0.9.71+
         */
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) {return Double.NaN;}
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) {return Double.NaN;}
            return buildSuccessFraction(rate.getAverageValue());
        }

        /**
         * <p>Compute the target multiplier from peer supply, ignoring the observed
         * build success rate. Ample fast peers pin the window at its floor no
         * matter how degraded builds look. Scarcity, or the startup grace
         * period, is the only thing that widens it.
         *
         * @param observed build success rate; carried for the base-class contract
         * and deliberately not consulted
         * @return the multiplier to apply
         * @since 0.9.71+
         */
        protected int computeTarget(double observed) {
            int fastPeers = _context.profileOrganizer().countFastPeers();
            boolean startupGrace = TunnelPeerSelector.isInStartupGracePeriod(_context);
            int scarceThreshold = TunnelPeerSelector.scarceFastPeers(_context);
            boolean ample = fastPeers >= scarceThreshold && !startupGrace;
            _healthyCycles = ample ? _healthyCycles + 1 : 0;
            return nextWindowMultiplier(fastPeers, startupGrace, _healthyCycles,
                                        _min, _max, _step, scarceThreshold);
        }
    }

    /**
     * <p>Tunes the maximum concurrent next-hop RouterInfo lookups.
     * <p>Primary signal: {@code tunnel.dropLookupThrottle} (dropped builds from lookup limit).
     * Cross-refs: {@code tunnel.pendingLookupQueue} (pending lookup queue depth),
     *             {@code tunnel.buildClientExpire} (timed-out builds).
     *
     * @since 0.9.70+
     */
    private class LookupLimitParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps concurrent RouterInfo lookups for builds. */
        LookupLimitParam() {
            super("i2p.tunnel.build.maxLookupLimit", "Tunnel max concurrent RI lookups",
                  SUB_TUNNEL,
                  10, 64, 2, "tunnel.dropLookupThrottle", _context);
        }

        protected void applyValue(int value) {
            BuildHandler.setMaxLookupLimit(value);
        }

        protected int getRuntimeValue() {
            return BuildHandler.getMaxLookupLimit(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(_context, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double pendingQueue = getAdditionalStat(_context, "tunnel.pendingLookupQueue");
            double buildExpires = getAdditionalEventCount(_context, "tunnel.buildClientExpire");

            boolean lookupsDropped = !Double.isNaN(observed) && observed > 5;
            boolean queueBackedUp = !Double.isNaN(pendingQueue) && pendingQueue > 10;
            boolean buildsFailing = !Double.isNaN(buildExpires) && buildExpires > 20;

            // Lookups dropping + queue backed up = increase aggressively
            if (lookupsDropped && queueBackedUp)
                return Math.min(_max, current + _step * 2);

            // Builds failing from lookups = increase
            if (lookupsDropped && buildsFailing)
                return Math.min(_max, current + _step);

            // No drops + low usage = decrease cautiously
            if (!lookupsDropped && !queueBackedUp) {
                double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
                if (!Double.isNaN(concurrentBuilds) && concurrentBuilds < 5)
                    return Math.max(_min, current - _step);
            }

            return current;
        }
    }

    /**
     * <p>Tunes the percentage of participating tunnels used to throttle
     * concurrent next-hop RI lookups for incoming tunnel build requests.
     * <p>Controls how aggressively concurrent lookups scale with tunnel count.
     * The effective limit is:
     * {@code max(minLimit, min(maxLimit, numTunnels * percent / 100))}.
     * <p>Primary signal: {@code tunnel.nextHopLookupSuccessTime} (ms).
     * Cross-refs: {@code tunnel.pendingLookupQueue}, {@code tunnel.dropLookupThrottle},
     *             {@code tunnel.rejectTimeout}.
     * <p>Policy is starvation-first: a backed-up queue or lookup drops with a
     * responsive netdb means demand exceeds concurrency, so the limit rises
     * aggressively — lowering it there ratchets toward the floor and converts
     * resolvable lookups into build drops. The limit only falls when lookups
     * are genuinely slow while nothing is queued - netdb overload, where spare
     * vetting is pure cost.
     *
     * @since 0.9.70+
     */
    private class PercentLookupLimitParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the next-hop lookup share in percent. */
        PercentLookupLimitParam() {
            super("i2p.tunnel.build.percentLookupLimit", "Tunnel next-hop lookup %",
                  SUB_TUNNEL,
                  10, 80, 5, "tunnel.nextHopLookupSuccessTime", _context);
        }

        protected void applyValue(int value) {
            BuildHandler.setPercentLookupLimit(value);
        }

        protected int getRuntimeValue() {
            return BuildHandler.getPercentLookupLimit(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            double observed = getAdditionalStat(_context, "tunnel.nextHopLookupSuccessTime");
            if (!Double.isNaN(observed))
                return observed;
            // No success data — fall back to rejectTimeout. If lookups are timing
            // out, return a high value (>5000) to signal netdb slowness; whether
            // that raises or lowers the limit is decided with the queue state.
            double rejectTimeout = getAdditionalEventCount(_context, "tunnel.rejectTimeout");
            if (!Double.isNaN(rejectTimeout) && rejectTimeout > 5)
                return 10000.0;
            return Double.NaN;
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double pendingQueue = getAdditionalStat(_context, "tunnel.pendingLookupQueue");
            double dropThrottle = getAdditionalEventCount(_context, "tunnel.dropLookupThrottle");

            boolean hasData = !Double.isNaN(observed);
            boolean lookupsSlow = hasData && observed > 5000;
            boolean lookupsFast = hasData && observed < 2000;
            boolean queueBackedUp = !Double.isNaN(pendingQueue) && pendingQueue > 10;
            boolean dropsHappening = !Double.isNaN(dropThrottle) && dropThrottle > 5;

            return lookupLimitTarget(current, _min, _max, _step,
                                     lookupsSlow, queueBackedUp, dropsHappening, lookupsFast);
        }
    }

    /**
     * <p>Pure starvation-first decision for next-hop lookup concurrency
     * (see PercentLookupLimitParam):
     * <ul>
     *    <li>queue full or overflowing while lookups succeed in time →
     *        demand exceeds the lid; raise aggressively so queued entries
     *        convert instead of expiring as silent build drops</li>
     *    <li>lookups genuinely slow with nothing queued → netdb overload;
     *        less vetting is cheaper</li>
     *    <li>fast and quiet → more vetting is cheap</li>
     *    <li>anything else (mixed signals) → hold</li>
     *  </ul>
     * <p>
     * Static and package visible for tests.
     *
     * @param current current percent value
     * @param min minimum allowed value
     * @param max maximum allowed value
     * @param step the adjustment increment, doubled on a backed-up queue and
     *             subtracted in full on slow lookups
     * @param lookupsSlow true when successful lookups average &gt; 5000ms
     * @param queueBackedUp true when the pending-lookup queue averages high
     * @param dropsHappening true when queue-full drops occurred recently
     * @param lookupsFast true when successful lookups average &lt; 2000ms
     * @return the target percent value, clamped to [min, max]
     * @since 0.9.71+
     */
    static int lookupLimitTarget(int current, int min, int max, int step,
                                 boolean lookupsSlow, boolean queueBackedUp,
                                 boolean dropsHappening, boolean lookupsFast) {
        if ((queueBackedUp || dropsHappening) && !lookupsSlow)
            return Math.min(max, current + step * 2);
        if (lookupsSlow && !queueBackedUp)
            return Math.max(min, current - step);
        if (lookupsFast && !queueBackedUp && !dropsHappening)
            return Math.min(max, current + step);
        return current;
    }

    /**
     * <p>Tunes NTCP reader thread count from the inbound connection backlog.
     * <p>Primary signal: {@code ntcp.readQueueSize}, the average number of
     * connections waiting for a reader. Cross-refs: {@code ntcp.readError} for
     * failed reads, {@code jobQueue.jobLag} for CPU pressure, and the share of
     * reader threads busy at the instant of the pass.
     * <p>Increases when the backlog outruns the threads and the CPU has headroom.
     * Decreases when the queue drains and the threads sit parked.
     * Supports dynamic thread addition/removal via
     * {@link Reader#adjustThreads}.
     *
     * @since 0.9.70+
     */
    private class NtcpReaderThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP reader threads. */
        NtcpReaderThreadsParam() {
            super("ntcp.reader.threads", "NTCP reader threads",
                  SUB_TRANSPORT,

                  2, 16, 1, "ntcp.readQueueSize", _context);
            _cpuDriven = true;
        }

        protected void applyValue(int value) {
            Reader.setThreadCount(value);
            Transport t = _context.commSystem().getTransports().get(NTCPTransport.STYLE);
            if (t instanceof NTCPTransport) ((NTCPTransport) t).adjustReaderThreads();
        }

        protected int getRuntimeValue() { return Reader.getThreadCount(); }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int reclaimed = reclaimIfIdleWindowed(getReaderUtilization(_context), current, _min, 0.05);
            return combineReclaim(reclaimed, readerDemandTarget(observed, current), current);
        }

        /**
         * <p>Demand ladder for NTCP reader threads - queue, latency and CPU signals.
         *
         * @param observed the primary signal, NaN when it recorded no events
         * @param current the runtime thread count
         * @return the thread count the demand signals ask for
         */
        private int readerDemandTarget(double observed, int current) {
            // CPU saturation trigger: readers pegging >= 75% of a core, growing
            // +1/+2/+3 with severity, immediate on >= 200%. Checked before latency
            // signals — a pegged stage that keeps queues short never fires them.
            boolean headroom = cpuHeadroom();
            int cap = peerScaledCap(getNTCPTransport(), _min, _max, 64);
            int growth = stageGrowth("NTCPRX");
            if (growth > 0 && headroom && current < cap)
                return Math.min(cap, current + growth);
            // observed = ntcp.readQueueSize (avg pending connections waiting for a reader)
            // With 300+ connections, queue averages ~1. Threads grab a connection,
            // decrypt + parse, return it. No I/O blocking — EventPumper fills buffers.
            // Scale based on queue pressure relative to thread count.
            // Note: ntcp.readError is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount() for the raw count.
            double readErrors = getAdditionalEventCount(_context, "ntcp.readError");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean errorsHigh = !Double.isNaN(readErrors) && readErrors > 10;
            int queue = !Double.isNaN(observed) ? (int) Math.round(observed) : 0;

            // Utilization: ratio of threads actively processing vs total pool size.
            // Directly measures CPU consumption by reader threads.
            double utilization = getReaderUtilization(_context);
            boolean highUtilization = !Double.isNaN(utilization) && utilization > 0.8;
            boolean lowUtilization = !Double.isNaN(utilization) && utilization < 0.2;

            // Growing: queue is backing up faster than current threads can drain
            if (queue > current * 2 && !cpuPressure)
                return Math.min(cap, current + Math.max(1, queue / current));

            // High utilization + queue pressure = definitely need more threads
            if (highUtilization && queue > current && !cpuPressure)
                return Math.min(cap, current + 1);

            // High utilization alone (threads saturated, queue drained as fast as
            // filled) = demand exceeds capacity, add a thread to keep up
            if (highUtilization && !cpuPressure)
                return Math.min(cap, current + 1);

            // Urgent: errors + queue backing up
            if (errorsHigh && queue > current && !cpuPressure)
                return Math.min(cap, current + 1);

            // Shrinking: queue is well below capacity — threads sitting idle
            // Shrink faster when queue is empty and utilization is low
            if (queue < current / 2 && current > _min) {
                int shrinkBy = (queue == 0 && lowUtilization) ? 2 : 1;
                return Math.max(_min, current - shrinkBy);
            }

            // Low utilization = threads parked even if a trickle keeps queue non-empty.
            // Reclaim one to match demand.
            if (lowUtilization && !errorsHigh && !cpuPressure && current > _min)
                return Math.max(_min, current - 1);

            // Long-term idle: queue near zero, no errors, no CPU pressure
            if (queue == 0 && !errorsHigh && !cpuPressure && lowUtilization && current > _min)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Tunes NTCP writer thread count based on send path latency.
     * <p>Primary signal: {@code ntcp.sendTime} (ms, message send latency).
     * Cross-refs: {@code ntcp.writeQueueFull}, {@code ntcp.sendBacklogTime},
     * {@code jobQueue.jobLag}.
     * <p>Increases when send is slow/backlogged and CPU has headroom.
     * Decreases when send is fast, no backlog, and CPU is idle.
     * Supports dynamic thread addition/removal via
     * {@link Writer#adjustThreads}.
     *
     * @since 0.9.70+
     */
    private class NtcpWriterThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP writer threads. */
        NtcpWriterThreadsParam() {
            super("ntcp.writer.threads", "NTCP writer threads",
                  SUB_TRANSPORT,

                  2, 16, 1, "ntcp.sendTime", _context);
            _cpuDriven = true;
        }

        protected void applyValue(int value) {
            Writer.setThreadCount(value);
            Transport t = _context.commSystem().getTransports().get(NTCPTransport.STYLE);
            if (t instanceof NTCPTransport) ((NTCPTransport) t).adjustWriterThreads();
        }

        protected int getRuntimeValue() { return Writer.getThreadCount(); }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int reclaimed = reclaimIfIdleWindowed(getWriterUtilization(_context), current, _min, 0.05);
            return combineReclaim(reclaimed, writerDemandTarget(observed, current), current);
        }

        /**
         * <p>Demand ladder for NTCP writer threads - queue, latency and CPU signals.
         *
         * @param observed the primary signal, NaN when it recorded no events
         * @param current the runtime thread count
         * @return the thread count the demand signals ask for
         */
        private int writerDemandTarget(double observed, int current) {
            // CPU saturation trigger: writers pegging >= 75% of a core, growing
            // +1/+2/+3 with severity, immediate on >= 200%. Checked before latency
            // signals — a pegged stage that keeps queues short never fires them.
            boolean headroom = cpuHeadroom();
            int cap = peerScaledCap(getNTCPTransport(), _min, _max, 64);
            int growth = stageGrowth("NTCPTX");
            if (growth > 0 && headroom && current < cap)
                return Math.min(cap, current + growth);
            // observed = ntcp.sendTime (ms, avg message send latency)
            // Writers are pure CPU — encrypt + prepare buffer. EventPumper does NIO write.
            // Scale based on send latency and downstream pressure.
            double sendPoolUtil = getAdditionalStat(_context, "ntcp.sendPool.utilization");
            double writeBufs = getAdditionalStat(_context, "ntcp.writeBufs.size");
            double writeQueueFull = getAdditionalStat(_context, "ntcp.writeQueueFull");
            double backlogTime = getAdditionalStat(_context, "ntcp.sendBacklogTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double finisherQueue = getAdditionalStat(_context, "ntcp.sendFinisher.queueSize");
            double evicted = getAdditionalStat(_context, "transport.sendPool.evicted");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean sendSlow = !Double.isNaN(observed) && observed > 50;
            boolean queueFull = !Double.isNaN(writeQueueFull) && writeQueueFull > 0;
            boolean backlogged = !Double.isNaN(backlogTime) && backlogTime > 20;
            boolean poolBusy = !Double.isNaN(sendPoolUtil) && sendPoolUtil > 50;
            boolean bufsHigh = !Double.isNaN(writeBufs) && writeBufs > current * 16;
            boolean finisherBacklogged = !Double.isNaN(finisherQueue) && finisherQueue > 20;
            boolean finisherSevere = !Double.isNaN(finisherQueue) && finisherQueue > 100;
            boolean highEvictions = !Double.isNaN(evicted) && evicted > 100;

            // Utilization: ratio of threads actively encrypting vs total pool size
            double utilization = getWriterUtilization(_context);
            boolean highUtilization = !Double.isNaN(utilization) && utilization > 0.8;
            boolean lowUtilization = !Double.isNaN(utilization) && utilization < 0.2;

            int pressure = (sendSlow ? 1 : 0) + (queueFull ? 1 : 0) + (backlogged ? 1 : 0)
                         + (poolBusy ? 1 : 0) + (bufsHigh ? 1 : 0) + (finisherBacklogged ? 1 : 0)
                         + (highEvictions ? 1 : 0);

            // High pressure: multiple signals firing + no CPU = add threads
            if (pressure >= 2 && !cpuPressure)
                return Math.min(cap, current + 1);

            // Severe finisher backlog + no CPU = add threads immediately (write pipeline blocked)
            if (finisherSevere && !cpuPressure)
                return Math.min(cap, current + 1);

            // High utilization + any pressure = add threads
            if (highUtilization && (sendSlow || backlogged || poolBusy || highEvictions) && !cpuPressure)
                return Math.min(cap, current + 1);

            // Moderate pressure: single signal + no CPU = add threads only if near saturation
            if (pressure == 1 && !cpuPressure && (sendSlow || backlogged || poolBusy || highEvictions))
                return Math.min(cap, current + 1);

            // Idle: no pressure signals, queue not backing up = shrink
            if (pressure == 0 && current > _min) {
                int shrinkBy = (!sendSlow && !backlogged && !poolBusy && !highEvictions && lowUtilization) ? 2 : 1;
                return Math.max(_min, current - shrinkBy);
            }

            // Low utilization with no pressure = reclaim parked threads
            if (lowUtilization && pressure == 0 && current > _min)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Connection count above which the failsafe sweep is numerous enough to be
     * worth spacing out - only when the sweep is measurably costing something
     * (see {@link #failsafeFreqTarget}).
     *
     * @since 0.9.72+
     */
    static final int FAILSAFE_HIGH_CONNECTIONS = 500;

    /**
     * <p>Iteration time in ms above which a failsafe pass counts as slow, so
     * spacing the passes out is a saving.
     *
     * @since 0.9.72+
     */
    static final int FAILSAFE_SLOW_ITERATION_MS = 50;

    /**
     * <p>Iteration time in ms below which a failsafe pass counts as cheap, so a
     * long interval is buying nothing. The gap between this and
     * {@link #FAILSAFE_SLOW_ITERATION_MS} is the dead band that keeps the two
     * directions from trading the value every cycle.
     *
     * @since 0.9.72+
     */
    static final int FAILSAFE_CHEAP_ITERATION_MS = 10;

    /**
     * <p>Job lag in ms above which the router counts as CPU-contended, so the
     * sweep's cost matters even when the sweep itself measures fast.
     *
     * @since 0.9.72+
     */
    static final int FAILSAFE_CPU_PRESSURE_LAG_MS = 50;

    /**
     * <p>Target failsafe iteration interval from the measured cost of the sweep.
     * <p>
     * The interval is sized against the cost of iterating the connections, so
     * that cost is what moves it: raise when a pass is slow, or when the sweep is
     * large <em>and</em> the router is CPU-contended, and lower when a pass is
     * measurably cheap and CPU is free. The connection count alone is not
     * evidence of cost, and treating it as such is what made this loop a one-way
     * ratchet: it raised above 500 connections and lowered only below 100, so a
     * router sitting at 1,288 connections could only ever climb. Measured there,
     * a failsafe pass took 0.0 ms with a job lag of 0.8 ms, and the interval had
     * ratcheted to 28,000 ms of its 30,000 ms ceiling - a 28 second idle window
     * on every NTCP connection, in exchange for saving a sweep that costs nothing.
     *
     * @param current the value in effect, in ms
     * @param observed mean failsafe iteration time in ms, NaN when no pass in
     *                 the window ran
     * @param keysetSize connection count, NaN when unknown
     * @param jobLag job lag in ms, NaN when unknown
     * @param min the param's configured minimum, in ms
     * @param max the param's configured maximum, in ms
     * @param step the param's configured step, in ms
     * @return the target in ms, inside [min, max]
     * @since 0.9.72+
     */
    static int failsafeFreqTarget(int current, double observed, double keysetSize, double jobLag,
                                  int min, int max, int step) {
        boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > FAILSAFE_CPU_PRESSURE_LAG_MS;
        boolean slowSweep = !Double.isNaN(observed) && observed > FAILSAFE_SLOW_ITERATION_MS;
        boolean cheapSweep = !Double.isNaN(observed) && observed < FAILSAFE_CHEAP_ITERATION_MS;
        int connections = !Double.isNaN(keysetSize) ? (int) keysetSize : 0;
        boolean manyConnections = connections > FAILSAFE_HIGH_CONNECTIONS;

        // CPU is contended and the sweep is big or slow: space the passes out.
        if ((slowSweep || manyConnections) && cpuPressure)
            return Math.min(max, current + step);

        // The pass itself is slow: spacing it out is a direct saving.
        if (slowSweep)
            return Math.min(max, current + step);

        // The pass is measurably cheap and CPU is free, so the interval is paying
        // for nothing: walk it back toward the default. A stale stat reads as NaN,
        // which fails this test, so the loop never relaxes on no data.
        if (cheapSweep && !cpuPressure && current > min)
            return Math.max(min, current - step);

        return current;
    }

    /**
     * <p>Tunes NTCP failsafe iteration frequency based on connection count.
     * <p>Primary signal: {@code ntcp.failsafeIterationTime} (ms, iteration duration).
     * Cross-refs: {@code ntcp.pumperKeySetSize} (connection count), {@code jobQueue.jobLag} (CPU).
     * <p>Increases interval when a pass is slow, or the sweep is large under CPU
     * pressure, to reduce pumper overhead. Decreases it when passes are measurably
     * cheap, for faster idle detection.
     *
     * @since 0.9.70+
     */
    private class NtcpFailsafeFreqParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP pumper failsafe interval in ms. */
        NtcpFailsafeFreqParam() {
            super("ntcp.failsafe.iterationFreq", "NTCP pumper failsafe interval (ms)",
                  SUB_TRANSPORT,

                  2000, 30000, 1000, "ntcp.failsafeIterationTime", _context);
        }

        protected void applyValue(int value) {
            NTCPTransport.setFailsafeIterationFreq(value);
        }

        protected int getRuntimeValue() {
            return (int) NTCPTransport.getFailsafeIterationFreq();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // observed = ntcp.failsafeIterationTime (ms, time to iterate all connections)
            // Cross-refs: ntcp.pumperKeySetSize (connection count), jobQueue.jobLag (CPU)
            double keysetSize = getAdditionalStat(_context, "ntcp.pumperKeySetSize");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            return failsafeFreqTarget(getRuntimeValue(), observed, keysetSize, jobLag,
                                      _min, _max, _step);
        }
    }

    /**
     * <p>Tunes NTCP send finisher thread count based on send pool utilization
     * and send finisher queue depth. More threads when the pool is saturated
     * or the finisher queue is backing up.
     * Primary signal: {@code ntcp.sendPool.utilization}.
     * Cross-refs: {@code ntcp.sendFinisher.queueSize}, {@code ntcp.writeBufs.size}.
     *
     * @since 0.9.70+
     */
    private class NtcpSendFinisherThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the NTCP send finisher threads. */
        NtcpSendFinisherThreadsParam() {
            super("ntcp.sendFinisher.threads", "NTCP send finisher threads",
                  SUB_TRANSPORT,

                  2, 16, 1, "ntcp.sendPool.utilization", _context);
            _cpuDriven = true;
        }

        protected void applyValue(int value) {
            NTCPTransport.setSendFinisherMaxThreads(value);
            Transport t = _context.commSystem().getTransports().get(NTCPTransport.STYLE);
            if (t instanceof NTCPTransport)
                ((NTCPTransport) t).adjustSendFinisherThreads(value);
        }

        protected int getRuntimeValue() {
            return NTCPTransport.getSendFinisherMaxThreads();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int reclaimed = reclaimIfIdleWindowed(getSendFinisherUtilization(_context), current, _min, 0.05);
            return combineReclaim(reclaimed, sendFinisherDemandTarget(observed, current), current);
        }

        /**
         * <p>Demand ladder for NTCP send finisher threads - queue, latency and CPU signals.
         *
         * @param observed the primary signal, NaN when it recorded no events
         * @param current the runtime thread count
         * @return the thread count the demand signals ask for
         */
        private int sendFinisherDemandTarget(double observed, int current) {
            // CPU saturation trigger: finishers pegging >= 75% of a core, growing
            // +1/+2/+3 with severity, immediate on >= 200%. Checked before latency
            // signals — a pegged stage that keeps queues short never fires them.
            boolean headroom = cpuHeadroom();
            int cap = peerScaledCap(getNTCPTransport(), _min, _max, 64);
            int growth = stageGrowth("NTCPFin");
            if (growth > 0 && headroom && current < cap)
                return Math.min(cap, current + growth);
            // observed = ntcp.sendPool.utilization (0-100%)
            // Cross-refs: ntcp.sendFinisher.queueSize, ntcp.writeBufs.size,
            //             transport.sendPool.evicted (priority eviction rate)
            double finisherQueue = getAdditionalStat(_context, "ntcp.sendFinisher.queueSize");
            double writeBufs = getAdditionalStat(_context, "ntcp.writeBufs.size");
            double evicted = getAdditionalStat(_context, "transport.sendPool.evicted");
            boolean highUtilization = !Double.isNaN(observed) && observed > 50;
            boolean finisherBacklog = !Double.isNaN(finisherQueue) && finisherQueue > 50;
            boolean highWriteBufs = !Double.isNaN(writeBufs) && writeBufs > current * 16;
            boolean highEvictions = !Double.isNaN(evicted) && evicted > 100;

            // Utilization: ratio of threads actively finishing vs total pool size
            double utilization = getSendFinisherUtilization(_context);
            boolean highUtil = !Double.isNaN(utilization) && utilization > 0.8;
            boolean lowUtil = !Double.isNaN(utilization) && utilization < 0.2;

            // High send pool utilization, finisher backlog, or evictions = increase threads
            if (highUtilization || finisherBacklog || highWriteBufs || highEvictions)
                return Math.min(cap, current + 1);

            // High utilization + any queue pressure = add threads
            if (highUtil && (finisherBacklog || highWriteBufs))
                return Math.min(cap, current + 1);

            // Idle + no work = shrink (threads doing nothing useful)
            if (!highUtilization && !finisherBacklog && !highWriteBufs && !highEvictions && lowUtil && current > _min)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Tunes max concurrent outbound messages per peer.
     * Higher values allow more parallelism. Lower values reduce congestion.
     * Primary signal: {@code udp.rejectConcurrentActive} (rejection rate).
     * Cross-refs: {@code udp.sendConfirmTime} (RTT), {@code tunnel.participating} InBps (bandwidth).
     *
     * @since 0.9.70+
     */
    private class MaxConcurrentMessagesParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps concurrent UDP messages per peer. */
        MaxConcurrentMessagesParam() {
            super("udp.peer.concurrentMaxMessages", "Max UDP concurrent messages",
                  SUB_TRANSPORT,

                  // Scale min with cores: at least 128, more on multi-core
                  Math.max(128, SystemVersion.getCores() * 32),
                  // Scale max with memory: 1 concurrent msg per 4MB heap, clamped
                  Math.max(1024, Math.min(32768,
                      (int) (SystemVersion.getMaxMemory() / (4 * 1024 * 1024)))),
                  64, "udp.allowConcurrentActive", _context);
        }

        protected void applyValue(int value) {
            PeerState.setMaxConcurrentMessages(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getMaxConcurrentMessages();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.allowConcurrentActive (avg concurrent messages per peer)
            // Cross-refs: udp.sendConfirmTime (RTT), tunnel.participating InBps (transit load),
            //             udp.rejectConcurrentActive (rejection events), jobQueue.jobLag (CPU),
            //             udp.outboundQueueDepth (total outbound pressure)
            double rtt = getAdditionalStat(_context, "udp.sendConfirmTime");
            double transitBps = getAdditionalStat(_context, "tunnel.participating InBps");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double rejections = getAdditionalStat(_context, "udp.rejectConcurrentActive");
            double sendPoolUtil = getAdditionalStat(_context, "ntcp.sendPool.utilization");
            double queueDepth = getAdditionalStat(_context, "udp.outboundQueueDepth");
            double memPressure = getMemoryPressure();
            boolean cpuFree = jobLag < 5 || Double.isNaN(jobLag);
            boolean lowRTT = !Double.isNaN(rtt) && rtt < 200;
            boolean moderateRTT = !Double.isNaN(rtt) && rtt < 500;
            boolean highUsage = !Double.isNaN(observed) && observed > current * 0.7;
            boolean nearCapacity = !Double.isNaN(observed) && observed > current * 0.9;
            boolean heavyTransit = !Double.isNaN(transitBps) && transitBps > getHeavyTransitThreshold(_context);
            boolean hasRejections = !Double.isNaN(rejections) && rejections > 0;
            boolean poolFree = !Double.isNaN(sendPoolUtil) && sendPoolUtil < 30;
            boolean deepQueue = !Double.isNaN(queueDepth) && queueDepth > 2000;
            boolean memOk = memPressure < 0.75;
            boolean memCritical = memPressure > 0.85;
            double bidFails = getAdditionalEventCount(_context, "transport.bidFailAllTransports");
            boolean highBidFails = !Double.isNaN(bidFails) && bidFails > 20;

            // Memory critical: shrink immediately regardless of other signals
            if (memCritical && current > _min)
                return Math.max(_min, current - _step * 4);

            // Deep queue + acceptable RTT + CPU free = grow aggressively to drain
            if (deepQueue && moderateRTT && cpuFree && memOk)
                return Math.min(_max, current + _step * 4);

            // Near capacity + low RTT + CPU free + memory OK = grow aggressively (4× step)
            if (nearCapacity && lowRTT && cpuFree && memOk)
                return Math.min(_max, current + _step * 4);

            // Near capacity + moderate RTT + CPU free + memory OK = grow fast (2× step)
            if (nearCapacity && moderateRTT && cpuFree && memOk)
                return Math.min(_max, current + _step * 2);

            // High usage + low RTT + CPU free + send pool headroom + memory OK = grow fast
            if (highUsage && lowRTT && cpuFree && poolFree && memOk)
                return Math.min(_max, current + _step * 2);

            // Heavy transit + low RTT + CPU free + memory OK = grow to handle load
            if (heavyTransit && lowRTT && cpuFree && memOk)
                return Math.min(_max, current + _step * 2);

            // Moderate usage + low RTT + CPU free + memory OK = grow proactively
            if (!Double.isNaN(observed) && observed > current * 0.4 && lowRTT && cpuFree && memOk)
                return Math.min(_max, current + _step);

            // Rejections + CPU headroom + memory OK = increase (need throughput even if RTT rises)
            if (hasRejections && cpuFree && memOk)
                return Math.min(_max, current + _step);

            // High bid failures + CPU free + memory OK = grow (more parallelism when bidding fails)
            if (highBidFails && cpuFree && memOk)
                return Math.min(_max, current + _step);

            // Low usage + high RTT + no transit = decrease to reduce pressure
            if ((!Double.isNaN(observed) && observed < current * 0.3) && !heavyTransit && !moderateRTT && current > _min)
                return Math.max(_min, current - _step);

            // High RTT + no rejections = decrease to reduce pressure
            if (!Double.isNaN(rtt) && rtt > 2000 && !hasRejections && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Initial concurrent messages per peer — starting point for new connections.
     * Lower = conservative start, higher = aggressive start.
     * Primary signal: {@code udp.sendConfirmTime} (RTT).
     *
     * @since 0.9.70+
     */
    private class InitConcurrentMsgsParam extends ConditionDrivenParam {

        /**
         * <p>Memory-derived ceiling: ~1 concurrent init message per 8MB of max
         * heap, clamped to a sane band. Mirrors the scaling used by
         * {@link MaxConcurrentMessagesParam} so the initial value can never
         * exceed what the JVM can reasonably hold.
         */
        InitConcurrentMsgsParam() {
            super("udp.peer.initConcurrentMsgs", "Initial UDP concurrent messages",
                  SUB_TRANSPORT,

                  // PeerState.setInitConcurrentMsgs clamps to [16, 256]; a tuner range
                  // above that only produced targets the setter rewrote back.
                  16, initConcurrentMsgsMax(), 4, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setInitConcurrentMsgs(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getInitConcurrentMsgs();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        /**
         * <p>Dynamic ceiling based on current free heap, so we never push the
         * initial concurrency higher than the JVM can currently sustain even
         * if the constructor ceiling was computed against a larger max heap.
         *
         * @return the concurrency ceiling scaled to the current heap
         */
        private int memoryScaledMax() {
            Runtime rt = Runtime.getRuntime();
            long free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
            int byFree = (int) (free / (8 * 1024 * 1024));
            return Math.max(_min, Math.min(_max, byFree));
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            boolean cpuFree = jobLag < 10 || Double.isNaN(jobLag);
            boolean lowRTT = !Double.isNaN(observed) && observed < 500;
            boolean highRTT = !Double.isNaN(observed) && observed > 2000;
            boolean memOk = memPressure < 0.75;
            int memMax = memoryScaledMax();

            // Memory critical: shrink immediately regardless of other signals
            if (memPressure > 0.85) { return Math.max(_min, current - _step * 2); }
            // Free heap too low to support another concurrent message: hold or shrink
            if (current >= memMax) {
                if (memPressure > 0.6 && current > _min)
                    return Math.max(_min, current - _step);
                return current;
            }
            if (lowRTT && cpuFree && memOk) { return Math.min(memMax, current + _step); }
            if (highRTT && current > _min) { return Math.max(_min, current - _step); }
            return current;
        }
    }

    /**
     * <p>Minimum concurrent messages per peer — floor below which we never drop.
     * Scales down under memory/CPU pressure, up when idle headroom available.
     *
     * @since 0.9.70+
     */
    private class MinConcurrentMsgsParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that floors the concurrent UDP messages per peer. */
        MinConcurrentMsgsParam() {
            super("udp.peer.minConcurrentMsgs", "Min UDP concurrent messages",
                  SUB_TRANSPORT,

                  8, 128, 2, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setMinConcurrentMsgs(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getMinConcurrentMsgs();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double memPressure = getMemoryPressure();
            boolean highRTT = !Double.isNaN(observed) && observed > 2000;

            if (memPressure > 0.85) { return Math.max(_min, current - _step); }
            if (highRTT && current > _min) { return Math.max(_min, current - _step); }
            return current;
        }
    }

    /**
     * <p>Initial RTO for new UDP peers — starting point before RTT estimation kicks in.
     * Lower = faster retransmit on lossy links, higher = avoids spurious retransmits on high-latency links.
     * Primary signal: {@code udp.sendConfirmTime} (measured RTT).
     * Cross-refs: {@code peer.testOK} (peer test time), {@code peer.testTimeout} (timeout frequency).
     *
     * @since 0.9.70+
     */
    private class InitRTOParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the initial UDP retransmit timeout in ms. */
        InitRTOParam() {
            super("udp.peer.initRTO", "Initial UDP RTO (ms)",
                  SUB_TRANSPORT,

                  // Ceiling from PeerState's own clamp, so the band cannot drift
                  // under the value the setter accepts.
                  500, PeerState.INIT_RTO_CEILING, 50, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setInitRTO(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getInitRTO();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = avg RTT in ms
            // Cross-refs: peer.testOK (peer test time), peer.testTimeout (timeout freq)
            double peerTestTime = getAdditionalStat(_context, "peer.testOK");
            double testTimeouts = getAdditionalStat(_context, "peer.testTimeout");
            boolean hasTestTimeouts = !Double.isNaN(testTimeouts) && testTimeouts > 5;

            if (!Double.isNaN(observed) && observed > 0) {
                // Floor at 1.5× observed RTT — never set initRTO below real RTT
                int target = (int)(observed * 1.5);
                if (hasTestTimeouts)
                    target = Math.max(target, current + _step);
                return Math.max(_min, Math.min(_max, target));
            }
            if (!Double.isNaN(peerTestTime) && peerTestTime > 0) {
                int target = (int)(peerTestTime * 1.5);
                if (hasTestTimeouts)
                    target = Math.max(target, current + _step);
                return Math.max(_min, Math.min(_max, target));
            }
            return current;
        }
    }

    /**
     * <p>Minimum RTO — floor for retransmission timeout.
     * Lower = more aggressive retransmit, higher = avoids retransmit storms.
     * Primary signal: {@code udp.sendConfirmTime} (RTT) and {@code udp.retransmitEvents} (retransmit count).
     * Cross-refs: {@code udp.avgSendWindow} (CWIN), {@code udp.congestionOccurred} (congestion events),
     * {@code udp.congestedRTO} (RTO inflation during congestion).
     *
     * @since 0.9.70+
     */
    private class MinRTOParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that floors the UDP retransmit timeout in ms. */
        MinRTOParam() {
            super("udp.peer.minRTO", "Min UDP RTO (ms)",
                  SUB_TRANSPORT,

                  // The bounds PeerState clamps to, so the shipped default
                  // (1,000ms) is inside the band and the Tuner can hold a peer
                  // at the value the transport itself starts from.
                  PeerState.MIN_RTO_FLOOR, PeerState.MIN_RTO_CEILING, 50,
                  "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setMinRTO(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getMinRTO();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double retransmits = getAdditionalStat(_context, "udp.retransmitEvents");
            boolean hasRetransmits = !Double.isNaN(retransmits) && retransmits > 0;
            double sendWindow = getAdditionalStat(_context, "udp.avgSendWindow");
            boolean cwinCollapsed = !Double.isNaN(sendWindow) && sendWindow < 20000;
            double congCWIN = getAdditionalStat(_context, "udp.congestionOccurred");
            boolean congestionActive = transportCongested(congCWIN);
            double congestedRTO = getAdditionalStat(_context, "udp.congestedRTO");
            boolean rtoInflated = !Double.isNaN(congestedRTO) && congestedRTO > current * 2;
            // Emergency: rtxRatio > 1000 = stream death spiral
            double rtxRatio = getAdditionalStat(_context, "stream.rtxRatio");
            boolean deathSpiral = !Double.isNaN(rtxRatio) && rtxRatio > 1000;

            // CWIN collapse = lower minRTO for faster loss detection (aggressive)
            if (cwinCollapsed) {
                return Math.max(_min, current - _step * 3);
            }
            // Active congestion + RTO already inflated = lower aggressively
            if (congestionActive && rtoInflated) {
                return Math.max(_min, current - _step * 2);
            }
            // Death spiral (rtxRatio > 1000) = crush minRTO to floor
            if (deathSpiral) {
                return _min;
            }
            // Normal retransmits without CWIN collapse = raise to avoid storms
            if (hasRetransmits) { return Math.min(_max, current + _step); }
            // No retransmits + low RTT = can safely lower
            if (!Double.isNaN(observed) && observed < 300 && !hasRetransmits) {
                return Math.max(_min, current - _step);
            }
            return current;
        }
    }

    /**
     * <p>Maximum RTO — ceiling for retransmission timeout.
     * Lower = fail peers faster, higher = tolerates longer outages.
     * Primary signal: {@code udp.sendConfirmTime} (RTT) and {@code udp.sendExpired} (timeout failures).
     * Cross-refs: {@code udp.avgSendWindow} (CWIN), {@code udp.congestionOccurred} (congestion events),
     * {@code udp.congestedRTO} (RTO inflation during congestion),
     * {@code udp.worstRTOEstimate} and {@code udp.rtoClamped} (the slow-peer tail).
     * <p>The ceiling is global and peer latencies are not, so the ladder may not
     * drive it from the router-average confirm RTT alone: that average was 117ms
     * on a live router while individual peers ran seconds, and a ceiling parked at
     * the ladder's floor of 3s retransmits to those peers before their ACKs
     * return. {@link #rttFloor} therefore also holds the value at the slowest
     * peer's own estimate.
     * <p>That floor is capped at the parameter's own ceiling, so the band is
     * {@link PeerState}'s clamp, not a narrower range: a band under the
     * transport's 60,000ms default cut the floor as well as the default, and the
     * rule spent its cycles clamping a value it could not apply.
     *
     * @since 0.9.70+
     */
    private class UdpMaxRtoParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the UDP retransmit timeout in ms. */
        UdpMaxRtoParam() {
            super("udp.peer.maxRTO", "Max UDP RTO (ms)",
                  SUB_TRANSPORT,

                  // The bounds PeerState clamps to. The band has to hold the
                  // 60,000ms default the transport ships and the slow-peer
                  // estimate rttFloor() asks for, both of which sat above the
                  // 30,000ms this rule used to stop at.
                  PeerState.MAX_RTO_FLOOR, PeerState.MAX_RTO_CEILING, 1000,
                  "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            PeerState.setMaxRTO(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getMaxRTO();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        /**
         * <p>One and a half peer-confirm RTTs, or the slowest peer's own retransmit
         * estimate if that is higher — a peer whose confirmations take {@code n} ms
         * cannot have its retransmit ceiling parked below {@code n}, and neither can
         * a peer whose latency samples already produce an estimate of {@code n}.
         * <p>The tail estimate is read over the longest closed window, not one
         * minute. It is a maximum over the peer set, so one peer going deaf for one
         * window moves it to the {@link PeerState#MAX_RTO_CEILING} cap: measured
         * live, the floor dragged the ceiling 82,102 - 93,184 - 104,106 - 120,000 in
         * four cycles and the rule then spent sixty cycles walking back down by its
         * 1,000ms step, 1,822 moves in five hours. A peer that stays deaf still
         * raises an hourly average; one that does not, no longer does.
         *
         * @param ctx the router context to read the RTT stats from
         * @return the floor in ms, 0 while neither stat has events
         */
        @Override
        protected int rttFloor(RouterContext ctx) {
            return rtoCeilingFloorMs(getAdditionalStat(ctx, _statName),
                                     getAdditionalStatClosedWindow(ctx, PeerState.STAT_WORST_RTO_ESTIMATE));
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double failures = getAdditionalStat(_context, "udp.sendExpired");
            boolean hasFailures = !Double.isNaN(failures) && failures > 0;
            double sendWindow = getAdditionalStat(_context, "udp.avgSendWindow");
            boolean cwinCollapsed = !Double.isNaN(sendWindow) && sendWindow < 20000;
            double congCWIN = getAdditionalStat(_context, "udp.congestionOccurred");
            boolean congestionActive = transportCongested(congCWIN);
            double congestedRTO = getAdditionalStat(_context, "udp.congestedRTO");
            boolean rtoInflated = !Double.isNaN(congestedRTO) && congestedRTO > current * 1.5;
            double rtxRatio = getAdditionalStat(_context, "stream.rtxRatio");
            boolean deathSpiral = !Double.isNaN(rtxRatio) && rtxRatio > 1000;

            // Death spiral: rtxRatio > 1000 = cut maxRTO to minimum
            if (deathSpiral) {
                return _min;
            }
            // CWIN collapse = congestion is active, tighten maxRTO for fast failover
            if (cwinCollapsed) { return Math.max(_min, current - _step * 3); }
            // Active congestion + RTO already inflated = tighten aggressively
            if (congestionActive && rtoInflated) {
                return Math.max(_min, current - _step * 3);
            }
            // Severely inflated RTO (>3× maxRTO) = cut hard to break spiral
            if (!Double.isNaN(congestedRTO) && congestedRTO > current * 3) {
                return Math.max(_min, current - _step * 3);
            }
            // Failures + low RTT = fail peers faster, don't let maxRTO balloon
            if (hasFailures && !Double.isNaN(observed) && observed < 3000) {
                return Math.max(_min, current - _step);
            }
            // Failures + high RTT = raise cautiously (slow network, not dead peer)
            if (hasFailures && !Double.isNaN(observed) && observed > 5000) {
                return Math.min(_max, current + _step);
            }
            // No failures + low RTT = lower to fail faster
            if (!hasFailures && !Double.isNaN(observed) && observed < 1000) {
                return Math.max(_min, current - _step);
            }
            return current;
        }
    }

    /**
     * <p>Max send window (CWIN) — bytes in flight per peer.
     * Higher = more aggressive sending, lower = less buffering.
     * Primary signal: {@code udp.avgSendWindow} (current usage across peers).
     * Cross-refs: {@code udp.retransmitEvents} (retransmits), {@code udp.congestionOccurred} (congestion events),
     * {@code jobQueue.jobLag} (CPU pressure).
     *
     * @since 0.9.70+
     */
    private class MaxSendWindowParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the UDP send window in bytes. */
        MaxSendWindowParam() {
            super("udp.peer.maxSendWindow", "Max UDP send window (bytes)",
                  SUB_TRANSPORT,

                  // Min and max are the transport's own clamp bounds, read from
                  // PeerState rather than repeated here: a floor above the 32KB a
                  // slow system ships with leaves the band unable to hold its own
                  // default. Step 512KB so the window pre-ramps on clean paths and
                  // grows fast when used.
                  PeerState.getMinSendWindowFloor(),
                  PeerState.getMaxSendWindowCeiling(),
                  512 * 1024, "udp.avgSendWindow", _context);
        }

        /** <p>Apply the tunable value to the in-memory CWIN. */
        protected void applyValue(int value) {
            PeerState.setMaxSendWindow(value);
        }

        /** <p>Read the current runtime value of this tunable. */
        protected int getRuntimeValue() {
            return PeerState.getMaxSendWindow();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double retransmits = getAdditionalStat(_context, "udp.retransmitEvents");
            double congCWIN = getAdditionalStat(_context, "udp.congestionOccurred");
            double sendWindow = getAdditionalStat(_context, "udp.avgSendWindow");
            double rtxRatio = getAdditionalStatHourly(_context, "stream.rtxRatio");
            double failsafeCloses = getAdditionalEventCount(_context, "ntcp.failsafeCloses");
            double mtuDecrease = getAdditionalEventCount(_context, "udp.mtuDecrease");
            int idleFloor = Math.max(_defaultValue, _min);
            return sendWindowTarget(getRuntimeValue(), _min, _max, _step, idleFloor,
                                    observed, jobLag, getMemoryPressure(),
                                    retransmits, congCWIN, sendWindow,
                                    rtxRatio, failsafeCloses, mtuDecrease);
        }
    }

    /**
     * <p>Congestion-window size, in bytes, at or below which a congestion event
     * means the peer's window has actually shut down rather than merely lost a
     * packet. It is the RFC 5681 initial window ({@code 3 * MTU}) that
     * {@code PeerState} gives a fresh peer, at the default MTU.
     * <p>Package-visible so the threshold can be derived from it in tests rather
     * than re-declared as a second literal that could drift.
     *
     * @since 0.9.72+
     */
    static final int CONGESTED_CWIN_BYTES = 3 * PeerState.DEFAULT_MTU;

    /**
     * <p>Is the UDP transport congested, as opposed to simply retransmitting on a
     * healthy path?
     * <p>{@code udp.congestionOccurred} records the peer's send window in bytes
     * at the moment of the event ({@code PeerState.messageRetransmitted}), so its
     * average is a size and is never zero while any event fires. Every call site
     * tested {@code > 0} and was therefore true on any router that retransmits at
     * all: this one reports 141 events/min at an average window of 11,574 bytes
     * while the average window across all peers is a healthy 39,534, and the
     * always-true flag held {@code tunnel.build.maxConcurrent} on its
     * hard-decrease branch every pass. Read the magnitude the stat carries
     * instead - a congestion event at a window of a few packets is a collapsed
     * path, one at a full window is ordinary loss.
     *
     * @param cwinAtCongestion the {@code udp.congestionOccurred} average in
     *                         bytes, NaN while no event has fired
     * @return true when congestion arrived with the window at its initial size
     * @since 0.9.72+
     */
    static boolean transportCongested(double cwinAtCongestion) {
        return !Double.isNaN(cwinAtCongestion) && cwinAtCongestion > 0 &&
               cwinAtCongestion <= CONGESTED_CWIN_BYTES;
    }

    /**
     * <p>Pure CWIN growth/shrink decision for the max send window, extracted from
     * {@code MaxSendWindowParam#computeTarget} so the branches are unit-testable
     * without a Tuner context.
     * <p>Priority: memory-critical shrink, death-spiral growth, failsafe/MTU
     * shrink, congestion-growth, high-usage growth, stale-ratchet recovery,
     * clean-path pre-ramp, low-usage shrink. The shrink branch never drives the
     * window below the anti-ratchet idle floor (the stable default) — the 64KB
     * floor that previously froze CWIN is only reachable via memory pressure,
     * and growth always wins under congestion. The stale-ratchet recovery
     * climbs any value parked below the idle floor back up, so a leftover low
     * ratchet cannot permanently cap the CWIN, and the clean-path pre-ramp
     * climbs a healthy, non-idle window toward the ceiling so a fast pipe is
     * never capped by the transport window.
     *
     * @param current    the current runtime CWIN in bytes
     * @param min        hard lower clamp in bytes
     * @param max        hard upper clamp in bytes
     * @param step       per-cycle adjustment in bytes
     * @param idleFloor  anti-ratchet floor for idle shrink (max of default and min)
     * @param observed   {@code udp.avgSendWindow} usage (NaN = no data)
     * @param jobLag     {@code jobQueue.jobLag} (NaN = unknown)
     * @param memPressure heap pressure ratio 0.0-1.0
     * @param retransmits     {@code udp.retransmitEvents} recent count
     * @param congCWIN        {@code udp.congestionOccurred} average send window in
     *                        bytes at the moment of a congestion event
     * @param sendWindow      {@code udp.avgSendWindow} for collapse detection
     * @param rtxRatio        {@code stream.rtxRatio} hourly ratio
     * @param failsafeCloses  {@code ntcp.failsafeCloses} recent count
     * @param mtuDecrease     {@code udp.mtuDecrease} recent count
     * @return the new CWIN target, already clamped to [min, max]
     * @since 0.9.71+
     */
    static int sendWindowTarget(int current, int min, int max, int step, int idleFloor,
                                double observed, double jobLag, double memPressure,
                                double retransmits, double congCWIN, double sendWindow,
                                double rtxRatio, double failsafeCloses, double mtuDecrease) {
            boolean cpuFree = jobLag < 10 || Double.isNaN(jobLag);
            boolean memOk = memPressure < 0.75;
            boolean highUsage = !Double.isNaN(observed) && observed > current * 0.7;
            boolean congested = !Double.isNaN(retransmits) && retransmits > 0;
            boolean congestionActive = transportCongested(congCWIN);
            boolean cwinCollapsed = !Double.isNaN(sendWindow) && sendWindow < 20000;
            boolean deathSpiral = !Double.isNaN(rtxRatio) && rtxRatio > 1000;
            boolean failsafeActive = !Double.isNaN(failsafeCloses) && failsafeCloses > 0;
            boolean mtuShrinking = !Double.isNaN(mtuDecrease) && mtuDecrease > 0;

            // Memory critical: shrink fast
            if (memPressure > 0.85) { return Math.max(min, current - step * 4); }
            // Death spiral: rtxRatio > 1000 = grow window to break logjam
            if (deathSpiral && cpuFree && memOk) {
                return Math.min(max, current + step * 4);
            }
            // Failsafe closes or MTU shrinking = extreme congestion — shrink window
            if (failsafeActive || mtuShrinking) {
                return Math.max(min, current - step * 2);
            }
            // CWIN collapse during congestion: grow aggressively to provide headroom
            // (the old "low usage" logic incorrectly shrunk during collapse)
            if ((congested || congestionActive) && cpuFree && memOk) {
                return Math.min(max, current + step * 4);
            }
            // High usage + CPU free + memory OK = grow fast (4x step so a
            // saturated window reaches 8 MB in ~60 s, outpacing the 3x
            // pre-ramp and the 1x shrink below: fast up, slow down)
            if (highUsage && cpuFree && memOk) { return Math.min(max, current + step * 4); }
            boolean lowUsage = !Double.isNaN(observed) && observed < current * 0.3;
            // Stale-ratchet recovery: a persisted value pinned below the idle
            // floor (e.g. the 64KB freeze from before the param was re-added, or
            // a slow-device boot default) is not a legitimate steady state —
            // climb back toward the floor even while idle, so a leftover low
            // ratchet cannot permanently cap the CWIN.
            if (current < idleFloor) {
                if (cpuFree && memOk) { return Math.min(idleFloor, current + step); }
                return current;
            }
            // Clean-path pre-ramp: no memory/CPU constraint and the window not
            // idling low → climb toward the ceiling so a fast pipe is never
            // capped by the transport window. A high ceiling never loads a slow
            // path — in-flight bytes are actual usage, not a reservation (same
            // rationale as the streaming max-window ceiling) — so pre-ramping
            // while quiet lets 8 MB/s links start at full speed. Climb at 3x
            // step (1.5 MB per 15 s → 8 MB in ~80 s) while the shrink below
            // walks down at 1x step: fast up, slow down. Gated on !lowUsage so
            // an idle router with live stats doesn't jitter between the floor
            // and floor + step (the shrink below pulls it back).
            if (!lowUsage && cpuFree && memOk && current < max) {
                return Math.min(max, current + step * 3);
            }
            // Low usage + no congestion + healthy = shrink to reduce buffering,
            // but never below the stable default (anti-ratchet floor).
            // Don't shrink when CWIN is collapsed — that's a death spiral!
            if (lowUsage && !congested && !congestionActive && !cwinCollapsed && current > idleFloor) {
                return Math.max(idleFloor, current - step);
            }
            return current;
    }

    /**
     * <p>Compute the target value for {@code MaxSlowStartWindowParam}.
     * <p>This is extracted to a static method for unit testing,
     * matching the pattern of {@link #sendWindowTarget}.
     * <p>Clean-path increases are exponential: a cycle adds
     * {@code max(step, current / 4)}, so a healthy cap climbs from the
     * recovery floor to {@code max} in ~8 cycles, about 2 minutes on the 15s
     * slow cycle, instead of one linear {@code step} per cycle - 48 cycles,
     * 12 minutes - unlocking slow start's exponential ramp on high-BDP paths
     * much sooner. Near {@code min} the term degenerates to the linear
     * {@code step}, and shrink branches are untouched: loss still pulls the
     * cap back fast. Health dampening in {@code BaseParam.update()} still
     * applies on top.
     *
     * @param current current runtime value of the parameter
     * @param min minimum allowed value
     * @param max maximum allowed value
     * @param step tuning step size
     * @param factoryDefault factory default value
     * @param observed outbound RTT in ms (may be NaN)
     * @param failLifetime sendMessageFailureLifetime stat (may be NaN)
     * @param lossRate streaming retransmission rate (0.0-1.0), or NaN if absent;
     *                 see {@link #streamingLossRate}
     * @return target value clamped to [min, max]
     * @since 0.9.71+
     */
    static int maxSlowStartWindow(int current, int min, int max, int step,
                                     int factoryDefault, double observed,
                                     double failLifetime, double lossRate) {
        boolean congested = !Double.isNaN(failLifetime) && failLifetime > 8000;
        boolean dropping = isStreamLossy(lossRate);

        int recoveryFloor = factoryDefault / 2;
        int climb = exponentialClimb(current, step);

        // At min: don't shrink below min
        if (current <= min) {
            if (dropping || congested || observed > 7000)
                return min;
            return Math.min(factoryDefault, current + step);
        }

        // Below recovery floor: increase toward factory default
        if (current < recoveryFloor && !congested && observed <= 7000)
            return Math.min(factoryDefault, current + climb);

        // Severe drops or congestion = shrink window cap
        if (dropping || congested) {
            if (current <= factoryDefault)
                return recoveryFloor;
            return Math.max(recoveryFloor, current - step);
        }

        // Above factory default: decrease if RTT is high
        if (current > factoryDefault && observed > 7000)
            return recoveryFloor;

        // Below factory default: increase toward factory default
        if (current < factoryDefault && !dropping && !congested)
            return Math.min(factoryDefault, current + climb);

        // Above factory default: increase toward max (dead zone removed for faster convergence)
        if (current >= factoryDefault && !dropping && !congested)
            return Math.min(max, current + climb);

        return current;
    }

    /**
     * <p>Post-RTO window restart size, in MTUs.
     * After an RTO-timeout collapse the send window restarts at this many MTUs
     * (1 = RFC 5681 loss window). Raising it speeds slow-start recovery for bulk
     * peers; the trade-off is more in-flight bytes immediately after loss, which
     * can increase drops. Kept conservative (default 1) and only widened when the
     * window is collapsing under congestion while sends are NOT expiring.
     * Primary signal: {@code udp.avgSendWindow} (CWIN across peers).
     * Cross-refs: {@code udp.congestionOccurred}, {@code udp.retransmitEvents}, {@code udp.sendExpired}.
     *
     * @since 0.9.70+
     */
    private class PostRTOWindowParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the post-RTO restart window in MTUs. */
        PostRTOWindowParam() {
            super("udp.peer.postRTOWindowMTUs", "Post-RTO window restart (MTUs)",
                  SUB_CONGESTION,

                   1, 8, 1, "udp.avgSendWindow", _context);
        }

        protected void applyValue(int value) {
            PeerState.setPostRTOWindowMTUs(value);
        }

        protected int getRuntimeValue() {
            return PeerState.getPostRTOWindowMTUs();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) { return Double.NaN; }
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) { return Double.NaN; }
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double congCWIN = getAdditionalStat(_context, "udp.congestionOccurred");
            boolean congestionActive = transportCongested(congCWIN);
            double retransmits = getAdditionalEventCount(_context, "udp.retransmitEvents");
            boolean hasRetransmits = !Double.isNaN(retransmits) && retransmits > 0;
            double expired = getAdditionalEventCount(_context, "udp.sendExpired");
            boolean dropsRising = !Double.isNaN(expired) && expired > 0;
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuFree = jobLag < 10 || Double.isNaN(jobLag);
            boolean cwinCollapsed = !Double.isNaN(observed) && observed < 20000;

            // Sends expiring = too much in flight after loss; pull back toward the
            // conservative RFC loss window to minimise drops.
            if (dropsRising) { return Math.max(_min, current - _step); }
            // Windows collapsing under repeated congestion while CPU is free and
            // nothing is expiring: widen the restart to speed bulk recovery.
            if (congestionActive && hasRetransmits && cwinCollapsed && cpuFree) {
                return Math.min(_max, current + _step);
            }
            // No congestion pressure: relax back toward the conservative default.
            if (!congestionActive && !hasRetransmits && current > _min) {
                return Math.max(_min, current - _step);
            }
            return current;
        }
    }

    /**
     * <p>Tunes NTCP send pool capacity based on peer count, latency, backlog, and eviction rate.
     * <p>The send pool is the shared handoff buffer between producer threads
     * (I2CP handlers, tunnel gateways) and the EventPumper dispatch path.
     * With priority eviction, lower-priority transit messages are evicted to
     * make room for client data — but excessive evictions signal undersizing.
     * <p>Signals:
     * <ul>
     *   <li>Primary: {@code ntcp.sendPool.utilization} (pct 0–100)</li>
     *   <li>Cross-ref: {@code transport.sendProcessingTime} (latency), active peers count</li>
     *   <li>Cross-ref: {@code ntcp.sendFinisher.queueSize} (backlog), {@code udp.sendConfirmTime} (RTT)</li>
     *   <li>Cross-ref: {@code transport.sendPool.evicted} (eviction rate)</li>
     * </ul>
     *
     * @since 0.9.70+
     */
    private class SendPoolCapacityParam extends BaseParam {

/** <p>Creates the parameter that tunes the NTCP send pool capacity. */
SendPoolCapacityParam() {
            super("ntcp.sendPool.capacity", "NTCP send pool capacity",
                  SUB_TRANSPORT,

                  // Scale min with cores: at least 64, up to 256 on 16+ cores
                  Math.max(64, SystemVersion.getCores() * 16),
                  // Scale max with cores and memory: 16 slots per core, or 1 per MB heap,
                  // but never past what setSendPoolCapacity itself accepts
                  Math.min(TransportImpl.sendPoolCapacityMax(),
                  Math.max(2048, Math.min(16384,
                      Math.max(SystemVersion.getCores() * 512,
                          (int) (SystemVersion.getMaxMemory() / (2 * 1024 * 1024)))))),
                  64, "ntcp.sendPool.utilization", _context);
        }

        @Override
        protected int getDefaultMin(RouterContext ctx) {
            // Floor: at least 64, or 1 peer per slot up to 256, scaled by cores
            int active = ctx.commSystem().countActivePeers();
            int cores = SystemVersion.getCores();
            return Math.max(64, Math.min(256 * Math.max(1, cores / 4), active / Math.max(4, cores / 2)));
        }

        /**
         * <p>This parameter's floor is derived from the active peer count, so it moves
         * every cycle - measured live it walked 196, 199, 201, 211 and on, resetting
         * the stored range 1,425 times in 5h20m.
         *
         * @return true, the floor is a live peer count
         */
        @Override
        protected boolean rangeTracksLiveState() {
            return true;
        }

        @Override
        protected int getDefaultMax(RouterContext ctx) {
            int cores = SystemVersion.getCores();
            long memMB = SystemVersion.getMaxMemory() / (1024 * 1024);
            // Scale max with cores: more connections = more queued sends.
            // Also scale with memory: 1 slot per 2MB heap
            int byCores = Math.max(cores * 512, cores * 256 * Math.max(1, cores / 4));
            int byMem = Math.max(2048, (int) (memMB / 2));
            // Cap at what the setter accepts. refreshRanges() takes this method as
            // the ceiling and overwrites the constructor's, which is already capped
            // by sendPoolCapacityMax(); uncapped, this scales to 36864 on 24 cores
            // while the setter rewrites anything above 12288, so the tuner proposes
            // a value that never lands and every cycle reads back as "did not take
            // effect" - the live router proposed 12352 against a ceiling of 12288.
            return Math.min(TransportImpl.sendPoolCapacityMax(), Math.max(byCores, byMem));
        }

        protected void applyValue(int value) {
            TransportImpl.setSendPoolCapacity(value);
            Transport t = _context.commSystem().getTransports().get(NTCPTransport.STYLE);
            if (t instanceof TransportImpl) ((TransportImpl) t).resizeSendPool();
        }

        protected int getRuntimeValue() {
            return TransportImpl.getSendPoolCapacity();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

/** <p>Compute target value based on observed stat and configured limits. */
protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            int activePeers = _context.commSystem().countActivePeers();
            // observed = ntcp.sendPool.utilization (pct 0–100)
            double sendTime = getAdditionalStat(_context, "transport.sendProcessingTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double finisherQ = getAdditionalStat(_context, "ntcp.sendFinisher.queueSize");
            double rtt = getAdditionalStat(_context, "udp.sendConfirmTime");
            double memPressure = getMemoryPressure();
            double evicted = getAdditionalStat(_context, "transport.sendPool.evicted");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean memOk = memPressure < 0.75;
            boolean memCritical = memPressure > 0.85;
            boolean criticalUtilization = !Double.isNaN(observed) && observed > 80;
            boolean highUtilization = !Double.isNaN(observed) && observed > 60;
            boolean finisherBacklog = !Double.isNaN(finisherQ) && finisherQ > 200;
            boolean highEvictions = !Double.isNaN(evicted) && evicted > 50;
            boolean extremeEvictions = !Double.isNaN(evicted) && evicted > 200;
            double dispatchExpired = getAdditionalStat(_context, "transport.dispatchExpired");
            boolean dispatchPressure = !Double.isNaN(dispatchExpired) && dispatchExpired > 100;
            double queueLifetime = getAdditionalStat(_context, "transport.expiredOnQueueLifetime");
            boolean queueStalling = !Double.isNaN(queueLifetime) && queueLifetime > 10000;
            boolean queueHealthy = !Double.isNaN(queueLifetime) && queueLifetime < 1000;
            boolean lowLatency = !Double.isNaN(sendTime) && sendTime < 50;
            boolean lowRTT = !Double.isNaN(rtt) && rtt < 200;

            // Scale target with active peers and cores: ~1 slot per 4 peers, more on multi-core
            int peerTarget = Math.max(_min, activePeers / Math.max(4, SystemVersion.getCores() / 2));

            // Memory critical: shrink immediately
            if (memCritical && current > _min)
                return Math.max(_min, current - _step * 2);

            // Death spiral: CWIN collapsed + high latency = shrink pool to force backpressure upstream
            // This prevents the pool from absorbing messages that will just expire
            if (queueStalling && !cpuPressure && memOk && highUtilization) {
                return Math.max(_min, current - _step * 2);
            }

            // Extreme evictions + critical utilization = grow aggressively
            if (extremeEvictions && criticalUtilization && !cpuPressure && memOk)
                return Math.min(_max, Math.max(peerTarget, current) + _step * 2);

            // Critical saturation: pool IS the bottleneck, grow regardless of latency
            if (criticalUtilization && !cpuPressure && memOk)
                return Math.min(_max, current + _step * 2);

            // High evictions + high utilization = pool too small for workload
            if (highEvictions && highUtilization && !cpuPressure && memOk)
                return Math.min(_max, Math.max(peerTarget, current) + _step);

            // Dispatch pressure + no CPU + memory OK = grow to absorb backlog
            if (dispatchPressure && !criticalUtilization && !cpuPressure && memOk)
                return Math.min(_max, current + _step);

            // Healthy: low utilization + low latency + no queue pressure = grow proactively to absorb bursts
            if (!Double.isNaN(observed) && observed < 40 && !cpuPressure && lowLatency && lowRTT && memOk) {
                if (current < peerTarget)
                    return Math.min(_max, Math.min(peerTarget, current + _step));
                return Math.min(_max, current + _step);
            }

            // Low utilization + no backlog + no evictions + queue healthy = shrink toward peer target
            if ((observed < 20 || Double.isNaN(observed)) && !cpuPressure
                && !finisherBacklog && !highEvictions && queueHealthy && current > _min) {
                int target = Math.max(_min, Math.min(peerTarget, current - _step));
                return Math.max(_min, target);
            }

            return current;
        }
    }

    /**
     * <p>Tunes I2CP internal client queue size.
     * Sweet spot: large enough to prevent client drops, small enough to avoid buffering latency.
     * Primary signal: {@code udp.sendConfirmTime} (actual network RTT).
     * Cross-refs: client.writerQueueFull (overflow events), jobLag (CPU), {@code transport.sendProcessingTime}.
     *
     * @since 0.9.70+
     */
    private class InternalQueueSizeParam extends BaseParam {

        /** <p>Creates the parameter that tunes the I2CP internal queue in messages. */
        InternalQueueSizeParam() {
            super("i2cp.internalQueueSize", "I2CP internal queue (messages)",
                  SUB_I2CP,

                  // Min and max are the bounds setInternalQueueSize itself accepts: a
                  // target outside them is rewritten back and reads as a param that
                  // will not take effect.
                  internalQueueSizeMin(),
                  Math.min(internalQueueSizeMax(),
                      Math.max(512, Math.min(4096,
                          (int) (SystemVersion.getMaxMemory() / (2 * 1024 * 1024))))),
                  64, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            Tuner.setInternalQueueSize(value);
        }

        protected int getRuntimeValue() {
            return Tuner.getInternalQueueSize();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sendConfirmTime (ms, actual network RTT)
            // Cross-refs: client.writerQueueFull (overflow events), client.dispatchTime, jobLag (CPU), sendProcessingTime
            double overflows = getAdditionalEventCount(_context, "client.writerQueueFull");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double sendTime = getAdditionalStat(_context, "transport.sendProcessingTime");
            double dispatchTime = getAdditionalStat(_context, "client.dispatchTime");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean hasOverflows = !Double.isNaN(overflows) && overflows > 0;
            boolean highRTT = !Double.isNaN(observed) && observed > 1000;
            boolean lowLatency = !Double.isNaN(sendTime) && sendTime < 50;
            boolean dispatchSlow = !Double.isNaN(dispatchTime) && dispatchTime > 500;

            // Overflow events + headroom = increase queue (prevent client drops)
            if (hasOverflows && !cpuPressure)
                return Math.min(_max, current + _step);

            // High RTT + no CPU pressure = increase queue (clients back up on slow links)
            if (highRTT && !cpuPressure)
                return Math.min(_max, current + _step);

            // Dispatch time high = queuing delays, increase capacity
            if (dispatchSlow && !cpuPressure && !hasOverflows)
                return Math.min(_max, current + _step);

            // Low latency + no overflows + fast dispatch = decrease queue (reduce buffering)
            if (lowLatency && !hasOverflows && !cpuPressure && !dispatchSlow && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Tunes max queued outbound SSU connections.
     * Sweet spot: large enough to prevent connection drops, small enough to avoid stale connections.
     * Primary signal: {@code udp.sendConfirmTime} (ms, handshake round trip).
     * Cross-refs: {@code udp.establishBadIP} (failed attempts),
     * {@code jobQueue.jobLag} (CPU pressure).
     *
     * @since 0.9.70+
     */
    private class MaxQueuedOutboundParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps pending UDP handshakes. */
        MaxQueuedOutboundParam() {
            super("udp.establish.maxQueuedOutbound", "Max pending UDP handshakes",
                  SUB_TRANSPORT,

                  32, 512, 8, "udp.sendConfirmTime", _context);
        }

        protected void applyValue(int value) {
            EstablishmentManager.setMaxQueuedOutbound(value);
        }

        protected int getRuntimeValue() {
            return EstablishmentManager.getMaxQueuedOutbound();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = udp.sendConfirmTime (ms, actual network RTT)
            // Cross-refs: udp.establishBadIP (bad connection attempts), jobLag (CPU)
            // Note: establishBadIP is an event-count stat (addRateData(1));
            //       use getAdditionalEventCount() for the raw count.
            double badIP = getAdditionalEventCount(_context, "udp.establishBadIP");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean highRTT = !Double.isNaN(observed) && observed > 1000;
            boolean lowRTT = !Double.isNaN(observed) && observed < 200;
            boolean hasBadIPs = !Double.isNaN(badIP) && badIP > 5;

            // High RTT + no CPU pressure = increase queue (slow connections back up)
            if (highRTT && !cpuPressure)
                return Math.min(_max, current + _step);

            // Bad IPs + high RTT = increase queue (connection attempts failing)
            if (hasBadIPs && highRTT && !cpuPressure)
                return Math.min(_max, current + _step);

            // Low RTT + no bad IPs = decrease queue (connections establishing fast)
            if (lowRTT && !hasBadIPs && !cpuPressure && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Tunes max write buffers per NTCP connection.
     * Sweet spot: large enough to prevent write stalls, small enough to avoid memory waste.
     * Queue-thread coupling: must scale with {@code ntcp.writer.threads}.
     * Primary signal: {@code ntcp.writeBufs.size} (avg write buffer count).
     * Cross-refs: {@code ntcp.writer.threads}, {@code transport.sendProcessingTime}.
     *
     * @since 0.9.70+
     */
    private class MaxWriteBufsParam extends BaseParam {

        /** <p>Creates the parameter that caps NTCP write buffers per connection. */
        MaxWriteBufsParam() {
            super("ntcp.maxWriteBufs", "NTCP max write buffers per connection",
                  SUB_TRANSPORT,

                  128, 2048, 16, "ntcp.writeBufs.size", _context);
        }

        protected void applyValue(int value) {
            NTCPConnection.setMaxWriteBufs(value);
        }

        protected int getRuntimeValue() {
            return NTCPConnection.getMaxWriteBufs();
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = ntcp.writeBufs.size (avg write buffer count per connection)
            // Cross-refs: ntcp.writer.threads, udp.sendConfirmTime (RTT),
            //             transport.sendProcessingTime, ntcp.writeQueueFull
            int writers = Writer.getThreadCount();
            double rtt = getAdditionalStat(_context, "udp.sendConfirmTime");
            double sendTime = getAdditionalStat(_context, "transport.sendProcessingTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double writeQueueFull = getAdditionalStat(_context, "ntcp.writeQueueFull");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean highUtilization = !Double.isNaN(observed) && observed > current * 0.5;
            boolean queueFull = !Double.isNaN(writeQueueFull) && writeQueueFull > 0;
            boolean highRTT = !Double.isNaN(rtt) && rtt > 200;
            boolean lowLatency = !Double.isNaN(sendTime) && sendTime < 50;

            // High utilization or queue full + no CPU = increase (more buffering for throughput)
            if ((highUtilization || queueFull) && !cpuPressure) {
                // Queue-thread coupling: don't exceed writers * 128
                int maxByThreads = writers * 128;
                return Math.min(Math.min(_max, maxByThreads), current + _step);
            }

            // High RTT + writer headroom + no CPU = increase (slow links need more buffering)
            if (highRTT && !cpuPressure && writers > 2)
                return Math.min(_max, current + _step);

            // Low utilization + low latency + no queue pressure = decrease (reduce memory)
            if ((observed < current * 0.2 || Double.isNaN(observed)) && lowLatency
                && !queueFull && !highRTT && current > _min)
                return Math.max(_min, current - _step);

            return current;
        }
    }

    /**
     * <p>Completed tunnel test rounds needed before a failure ratio is trusted.
     *
     * @since 0.9.72+
     */
    static final int MIN_TEST_SAMPLES = 4;

    /**
     * <p>Tunnel-test failure ratio above which the test schedule may not be relaxed.
     *
     * @since 0.9.72+
     */
    static final double TEST_FAIL_RATIO = 0.25;

    /**
     * <p>Tunes max concurrent test jobs.
     * Grows while test batches are turned away for want of a slot, and while tests
     * are failing — the pool needs detection and replacement of dead tunnels most
     * at that moment, so shedding test concurrency then is self-harm.
     * Primary signal: {@code tunnel.testBatchDenied} (event count).
     * <p>
     * The value also floors the TestJob instance bound — see
     * {@link TestJob#effectiveHardLimit(int, int)}. The bound is the gate the
     * batch pump applies to the very counter this parameter reads, so a ceiling
     * below the bound left the parameter unable to relieve the denials it was
     * reacting to; the range now reaches past the default 512 bound for that
     * reason.
     *
     * @since 0.9.70+
     */
    private class TestJobMaxQueuedParam extends BaseParam {

        /** <p>Creates the parameter that caps concurrent tunnel test jobs. */
        TestJobMaxQueuedParam() {
            super("tunnel.testJob.maxQueued", "Tunnel max concurrent test jobs",
                  SUB_TUNNEL,

                  12, 512, 4, "tunnel.testBatchDenied", _context);
        }

        protected void applyValue(int value) {
            TestJob.maxQueuedTests = value;
        }

        protected int getRuntimeValue() {
            return TestJob.maxQueuedTests;
        }

        /**
         * <p>Denial events this cycle, not the stat's mean value — the stat is a
         * counter, so its average is a constant 1 whenever anything was denied.
         */
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalEventCount(ctx, _statName);
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.testBatchDenied events: batches turned away
            // because too many tests were already in flight.
            double successes = getAdditionalEventCount(_context, "tunnel.testSuccessTime");
            double failures = getAdditionalEventCount(_context, "tunnel.testFailedTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 50;
            double ratio = outcomeRatio(successes, failures, MIN_TEST_SAMPLES);
            boolean failing = !Double.isNaN(ratio) && ratio > TEST_FAIL_RATIO;

            // Tests are failing: keep, or add to, the test concurrency. Cutting it
            // here delays replacing dead tunnels, which is exactly when the pool
            // needs the tests.
            if (failing)
                return cpuPressure ? current : Math.min(_max, current + _step);

            // Batches are being turned away: raise the cap.
            if (!Double.isNaN(observed) && observed > 0)
                return Math.min(_max, current + _step);

            // Tests are healthy and the job queue is behind: shed some pressure.
            if (cpuPressure)
                return Math.max(_min, current - _step * 2);

            return current;
        }
    }

    /**
     * <p>Tunes minimum delay between tests per tunnel.
     * Shortens while tests are failing, so a dying tunnel is retested and replaced
     * inside the failure window; lengthens only when tests pass and the transport
     * is slow to confirm them.
     * Primary signal: {@code tunnel.testSuccessTime} (ms per passing test).
     *
     * @since 0.9.70+
     */
    private class TestJobMinDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that floors the tunnel test delay in ms. */
        TestJobMinDelayParam() {
            super("tunnel.testJob.minTestDelay", "Tunnel min test delay (ms)",
                  SUB_TUNNEL,

                  10000, 120000, 5000, "tunnel.testSuccessTime", _context);
        }

        protected void applyValue(int value) {
            TestJob.setMinTestDelay(value);
        }

        protected int getRuntimeValue() {
            return TestJob.getMinTestDelay(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.testSuccessTime (ms): how long a passing test takes.
            // transport.sendProcessingTime measured local queueing on successful
            // sends only, so it read "quiet" while tests were failing outright.
            double successes = getAdditionalEventCount(_context, "tunnel.testSuccessTime");
            double failures = getAdditionalEventCount(_context, "tunnel.testFailedTime");
            double confirmTime = getAdditionalStat(_context, "udp.sendConfirmTime");
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 50;
            double ratio = outcomeRatio(successes, failures, MIN_TEST_SAMPLES);
            boolean failing = !Double.isNaN(ratio) && ratio > TEST_FAIL_RATIO;

            // Tests are failing: shorten the delay. Lengthening it while tunnels
            // die keeps broken tunnels in the pool longer, which is the opposite
            // of what the failures are asking for.
            if (failing)
                return Math.max(_min, current - _step);

            if (cpuPressure)
                return current;

            // Tests pass but the transport is slow to confirm them: back off.
            if (!Double.isNaN(confirmTime) && confirmTime > 1000)
                return Math.min(_max, current + _step);

            // Healthy and quick: test more often, staying clear of the max delay.
            int maxDelay = _context.getProperty("i2p.tunnel.testJob.maxTestDelay", 90000);
            if (current > _min)
                return Math.max(_min, Math.min(current - _step, maxDelay));

            return current;
        }
    }

    /**
     * <p>Tunes maximum delay between tests per tunnel.
     * Works with min delay — max caps the backoff for healthy tunnels. Pulls the
     * ceiling in while tests are failing, and only widens the backoff while the
     * periods actually in use are running up against it.
     * Primary signal: {@code tunnel.testPeriod} (the period in effect, ms).
     *
     * @since 0.9.70+
     */
    private class TestJobMaxDelayParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that caps the tunnel test delay in ms. */
        TestJobMaxDelayParam() {
            super("tunnel.testJob.maxTestDelay", "Tunnel max test delay (ms)",
                  SUB_TUNNEL,

                  60000, 600000, 10000, "tunnel.testPeriod", _context);
        }

        protected void applyValue(int value) {
            TestJob.setMaxTestDelay(value);
        }

        protected int getRuntimeValue() {
            return TestJob.getMaxTestDelay(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = tunnel.testPeriod (ms): the test period actually in use,
            // the quantity this ceiling bounds.
            double successes = getAdditionalEventCount(_context, "tunnel.testSuccessTime");
            double failures = getAdditionalEventCount(_context, "tunnel.testFailedTime");
            double ratio = outcomeRatio(successes, failures, MIN_TEST_SAMPLES);
            boolean failing = !Double.isNaN(ratio) && ratio > TEST_FAIL_RATIO;

            // Tests are failing: pull the ceiling in so a tunnel that looks healthy
            // is retested inside the failure window, not at the backoff cap.
            if (failing)
                return Math.max(_min, current - _step);

            // Nothing failing and the periods in use crowd the ceiling: healthy
            // tunnels may back off further.
            if (!Double.isNaN(observed) && observed >= current * 0.9)
                return Math.min(_max, current + _step);

            // Periods well inside the ceiling: relax the backoff, staying clear of
            // the configured min delay.
            if (!Double.isNaN(observed) && observed < current * 0.5) {
                int minDelay = _context.getProperty("i2p.tunnel.testJob.minTestDelay", 30000);
                return Math.max(Math.max(_min, minDelay), current - _step);
            }

            return current;
        }
    }

    /**
     * <p>Next ceiling for the tunnel test failure window
     * ({@code i2p.tunnel.testJob.maxTestPeriod}).
     * <p>Pure, so the survivor-bias rule is testable without a router. The
     * observed successful-test RTT only contains rounds that finished
     * <em>inside</em> the window this parameter bounds, so while most rounds
     * fail it cannot be used to shrink that window: shrinking it excludes more
     * rounds, which lowers the measured mean further, which shrinks it again.
     * Measured live, that loop ran the ceiling from 15s to 3.8s and the floor
     * from 3s to 1s while 84 outbound rounds a minute failed against 29 that
     * passed. While the cycle is failing, the window is the thing being missed,
     * so it grows.
     * <p>The growth condition this replaces, {@code testFailedTime > 2x
     * current}, was dead code: a failed round is timed out at the deadline, so
     * its recorded duration sits at the window and never above twice it. The
     * ceiling could therefore only ever fall.
     *
     * @param current the window ceiling in effect, ms
     * @param min the lowest this tuner may set the ceiling, ms
     * @param max the highest this tuner may set the ceiling, ms
     * @param step the largest change per tuning pass, ms
     * @param successTimeAvgMs average successful-test RTT, NaN if unmeasured
     * @param failureRatio share of recent rounds that failed, NaN if too few rounds
     * @param floor the minTestPeriod floor in effect, the target's lower bound, ms
     * @return the next ceiling in ms, inside [min, max]
     * @since 0.9.72+
     */
    static int testWindowCeilingTarget(int current, int min, int max, int step,
                                       double successTimeAvgMs, double failureRatio,
                                       int floor) {
        // No measurements yet — hold the current window rather than guessing.
        if (Double.isNaN(successTimeAvgMs) || successTimeAvgMs <= 0)
            return current;
        // Most rounds failing: widen, one step at a time, up to the ceiling.
        if (!Double.isNaN(failureRatio) && failureRatio > TEST_FAIL_RATIO)
            return Math.min(max, current + step);
        int target = (int) Math.round(2 * successTimeAvgMs);
        // Never let the window drift below the configured floor.
        if (target < floor)
            target = floor;
        // Hysteresis: leave alone when already close to target.
        if (current >= target - step && current <= target + step)
            return current;
        if (target > current)
            return Math.min(max, current + step);
        return Math.max(min, current - step);
    }

    /**
     * <p>Next value for the tunnel test failure window floor
     * ({@code i2p.tunnel.testJob.minTestPeriod}).
     * <p>Pure. The floor is anchored at 1x the measured late-reply latency —
     * the rounds that answered just after the window closed — because those are
     * the rounds the floor decides the fate of. Anchoring it at the successful-
     * test RTT instead drove it to its bound on a fast network while replies
     * kept arriving late: a live router measured 916ms successes, a floor pinned
     * at its 3000ms bound, and a 4,055ms late-reply population. It is never
     * pushed above the max window, and never pulled below
     * {@link #TEST_WINDOW_FLOOR_MIN} — see that constant.
     *
     * @param current the floor in effect, ms
     * @param min the lowest this tuner may set the floor, ms
     * @param max the highest this tuner may set the floor, ms
     * @param step the largest change per tuning pass, ms
     * @param lateReplyAvgMs average latency of replies that arrived after the
     *                       window closed, NaN if none were measured
     * @param maxWindow the maxTestPeriod in effect, the floor's upper bound, ms
     * @return the next floor in ms, inside [min, max]
     * @since 0.9.72+
     */
    static int testWindowFloorTarget(int current, int min, int max, int step,
                                     double lateReplyAvgMs, int maxWindow) {
        if (Double.isNaN(lateReplyAvgMs) || lateReplyAvgMs <= 0)
            return current;
        int target = (int) Math.round(lateReplyAvgMs);
        // Never push the floor above the max window.
        if (target > maxWindow)
            target = maxWindow;
        // Hysteresis: leave alone when already close to target.
        if (current >= target - step && current <= target + step)
            return current;
        if (target > current)
            return Math.min(max, current + step);
        return Math.max(min, current - step);
    }

    /**
     * <p>Lowest the auto-tuner may push the tunnel test failure window floor
     * ({@code i2p.tunnel.testJob.minTestPeriod}).
     * <p>Equal to the shipped default of {@code minTestPeriod}, because this
     * parameter's job is to raise the floor when the network is slow, not to
     * undercut the default when the network looks fast. The old bound of 1000ms
     * let the tuner take the floor below the time a 6-hop round trip needs on
     * a loaded router, which is what put the window in use at 1.4s and
     * false-failed three quarters of the outbound test rounds.
     * @since 0.9.72+
     */
    static final int TEST_WINDOW_FLOOR_MIN = 3000;

    /**
     * <p>Tunes the maximum tunnel test failure window ({@code i2p.tunnel.testJob.maxTestPeriod}).
     * The window is how long a tunnel test may take before the tunnel is declared
     * failed. Target is 2x the measured successful-test RTT ({@code tunnel.testSuccessTime}):
     * a test answered in ~2.3s is almost certainly dead if it needs more than ~4.6s.
     * While most rounds fail the window grows instead — the successful-test RTT
     * only samples the rounds that already finished inside it, so it cannot
     * describe the rounds that did not. See {@link #testWindowCeilingTarget}.
     * Cross-refs: {@code tunnel.testFailedTime} for failing tests, and
     * {@code tunnel.testPeriod} for the window actually applied by TestJob.
     */
    private class TestJobMaxPeriodParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that tunes the tunnel test failure window in ms. */
        TestJobMaxPeriodParam() {
            super("i2p.tunnel.testJob.maxTestPeriod", "Tunnel test failure window (ms)",
                  SUB_TUNNEL,

                  3000, 15000, 1000, "tunnel.testSuccessTime", _context);
        }

        protected void applyValue(int value) {
            TestJob.setMaxTestPeriod(value);
        }

        protected int getRuntimeValue() {
            return TestJob.getMaxTestPeriod(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // observed = tunnel.testSuccessTime (ms): measured RTT of successful tests.
            double successes = getAdditionalEventCount(_context, "tunnel.testSuccessTime");
            double failures = getAdditionalEventCount(_context, "tunnel.testFailedTime");
            double ratio = outcomeRatio(successes, failures, MIN_TEST_SAMPLES);
            return testWindowCeilingTarget(getRuntimeValue(), _min, _max, _step, observed, ratio,
                                           TestJob.getMinTestPeriod(_context));
        }
    }

    /**
     * <p>Tunes the minimum tunnel test failure window floor
     * ({@code i2p.tunnel.testJob.minTestPeriod}). Anchored at 1x the measured
     * late-reply latency ({@code tunnel.testFailedLateReplyTime}) — the rounds
     * that answered after the window closed — so the floor sits at the latency
     * of the rounds it decides the fate of, and a fast success mean cannot pull
     * it under a population that is still answering late. Never pushed above
     * the configured max window, and never pulled below
     * {@link #TEST_WINDOW_FLOOR_MIN}.
     * Cross-refs: {@code tunnel.testFailedLateReplyTime} (primary),
     * {@code tunnel.testSuccessTime}, {@code tunnel.testPeriod}.
     */
    private class TestJobMinPeriodParam extends ConditionDrivenParam {

        /** <p>Creates the parameter that floors the tunnel test failure window in ms. */
        TestJobMinPeriodParam() {
            super("i2p.tunnel.testJob.minTestPeriod", "Tunnel test failure window floor (ms)",
                  SUB_TUNNEL,

                  TEST_WINDOW_FLOOR_MIN, 10000, 1000, "tunnel.testFailedLateReplyTime", _context);
        }

        protected void applyValue(int value) {
            TestJob.setMinTestPeriod(value);
        }

        protected int getRuntimeValue() {
            return TestJob.getMinTestPeriod(_context);
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // observed = tunnel.testFailedLateReplyTime (ms): latency of the
            // rounds that answered after the window closed.
            return testWindowFloorTarget(getRuntimeValue(), _min, _max, _step, observed,
                                         TestJob.getMaxTestPeriod(_context));
        }
    }

    /**
     * <p>Tunes the I2PTunnel server handler thread pool size.
     * Primary signal: serverHandler.queueDepth (tasks waiting for a handler thread).
     * Cross-refs: {@code jobQueue.jobLag} (CPU pressure), serverHandler.blockingHandleTime.
     *
     * @since 0.9.70+
     */
    private class I2PTunnelServerHandlerThreadsParam extends BaseParam {
        /** <p>Creates the parameter that tunes the shared I2PTunnel server handler threads. */
        I2PTunnelServerHandlerThreadsParam() {

            super("i2ptunnel.serverHandler.threads", "I2PTunnel server threads",
                  SUB_TUNNEL,
                  2, 16384, 1, "i2ptunnel.serverHandler.queueDepth", _context);
            // Effective ceiling from available heap — the summed budget for the
            // per-tunnel handler pools must never exceed a thread count the max
            // heap can host (see memoryDerivedClientThreadMax). A heap-constrained
            // router cannot host thousands of OS threads; clamping here bounds the
            // reachable ceiling at what the JVM can actually hold without OOM.
            _effMax = Math.min(_max, memoryDerivedClientThreadMax());
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setServerHandlerThreads", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getServerHandlerThreads");
        }

        /**
         * <p>Read the live aggregate queue depth across all server tunnel pools.
         * Bypasses the 60s Rate average for instant saturation detection.
         */
        protected double getObservedStat(RouterContext ctx) {
            return I2PTunnelReflector.invokeGetInt("getLiveServerHandlerQueueDepth");
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double blockingTime = getAdditionalStat(_context, "i2ptunnel.serverHandler.blockingHandleTime");
            double active = I2PTunnelReflector.invokeGetInt("getLiveServerHandlerActiveCount");
            double synExpire = getAdditionalStat(_context, "stream.con.synExpireRate");
            return computeServerHandlerThreads(current, _min, _effMax, observed, active,
                                              blockingTime, jobLag, synExpire);
        }
    }

    /**
     * <p>Pure decision logic for the I2PTunnel server handler pool size.
     * Extracted (package-visible, static) so unit tests can exercise the policy
     * without a live {@link RouterContext}.
     * <p>Signals:
     * <ul>
     * <li>{@code queueDepth} — handler tasks waiting for a free pool thread.</li>
     * <li>{@code active} — number of handler threads currently busy
     * ({@code i2ptunnel.serverHandler.active}). When this pins the pool
     * ceiling while the queue backs up, handlers are starving connections.
     * {@code blockingHandleTime} stays low in that case because it only
     * measures the fast local socket connect to the app, not the slow
     * inbound I2P write to the peer, so saturation is the reliable signal.</li>
     * <li>{@code blockingTime} — local handler connect time (not the I2P write).</li>
     * <li>{@code jobLag} — {@code jobQueue.jobLag} as a CPU-pressure veto: never
     * grow a pool on a swap/busy box.</li>
     * <li>{@code synExpire} — router-wide SYN accept-queue expire rate percent
     * ({@code stream.con.synExpireRate}). A high rate is direct latency
     * evidence: SYNs are expiring in the accept queue because the inbound I2P
     * write is slow, NOT because the handler pool is under-provisioned. Handlers
     * stall on the same slow transport, so adding threads cannot drain faster;
     * aggressive growth here would just pile up more blocked sockets. A high
     * expire rate therefore moderates growth rather than vetoing it.</li>
     * </ul>
     *
     * @param current      current pool size
     * @param min          the floor the shrink branch stops at
     * @param max          the ceiling every growth branch clamps to
     * @param queueDepth   60s avg of {@code i2ptunnel.serverHandler.queueDepth}, or NaN
     * @param active       60s avg of {@code i2ptunnel.serverHandler.active}, or NaN
     * @param blockingTime 60s avg of {@code i2ptunnel.serverHandler.blockingHandleTime}, or NaN
     * @param jobLag       60s avg of {@code jobQueue.jobLag}, or NaN
     * @param synExpire    60s avg of {@code stream.con.synExpireRate} (percent), or NaN
     * @return the new pool size
     * @since 0.9.71+
     */
    static int computeServerHandlerThreads(int current, int min, int max,
                                           double queueDepth, double active,
                                           double blockingTime, double jobLag,
                                           double synExpire) {
        boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
        boolean blockedSlow = !Double.isNaN(blockingTime) && blockingTime > 2000;
        boolean blockedAny = !Double.isNaN(blockingTime) && blockingTime > 1000;
        // High SYN expire rate = the accept queue is actively losing SYNs to
        // timeout. The transport (inbound I2P write) is the bottleneck, not handler
        // throughput, so restrain aggressive pool growth to a modest step.
        boolean latencyBound = !Double.isNaN(synExpire) && synExpire >= 50;
        // Saturation: the fixed pool is fully busy and connections are backing up.
        // Threshold is relative to the pool (not a fixed 50) so a small split pool
        // grows before the accept gate's drain-ETA trips — the gate and this policy
        // must stay aligned or the gate denies while Tuner still thinks all is well.
        int saturatedQueue = Math.max(8, current / 2);
        boolean saturated = !Double.isNaN(active) && !Double.isNaN(queueDepth)
                            && active >= current * 0.9 && queueDepth > saturatedQueue;

        // Growth is proportional to the current pool size so the ramp accelerates as
        // the pool grows, letting a persistently saturated shared server-handler pool
        // climb to the (high) ceiling in a handful of Tuner cycles. The CPU-pressure
        // veto still guards the pathological swap/busy box, and a high SYN-expire
        // (latency-bound) signal restrains the step so we never pile threads onto a
        // bottleneck that more threads cannot widen. High-volume server tunnels (e.g.
        // trackers) exhaust a fixed +4-step ramp before the ceiling is reached;
        // scaling the step keeps the boundary reachable under sustained load.

        // Emergency: handlers blocked >10s on the local connect side -> largest step
        if (!cpuPressure && !Double.isNaN(blockingTime) && blockingTime > 10000) {
            return Math.min(max, current + Math.max(current / 2, 8));
        }
        // Saturated handler pool with a backlog -> aggressive growth so the accept
        // loop stops starving connections (never shrink a saturated pool). Restrained
        // when latency-bound: a pool stalled on the transport gains nothing from more
        // threads, so step modestly to avoid overshoot on a box that is draining as
        // fast as the I2P fabric allows.
        if (!cpuPressure && saturated) {
            return latencyBound
                ? Math.min(max, current + 2)
                : Math.min(max, current + Math.max(current / 2, 8));
        }
        // Queue backlog + no CPU pressure -> grow pool. When the backlog exceeds
        // the pool size the queue is the bottleneck (more tasks waiting than
        // threads can run), so grow decisively even if latency-bound — a high
        // SYN-expire rate alone must not stall a pool that is demonstrably
        // under-provisioned relative to its own queue. Absolute floor of 32 keeps
        // a tiny pool from thrashing on single-digit jitter; relative floor
        // (current/2) fires before the gate's drain-ETA on large pools.
        int backlogFloor = Math.max(32, current / 2);
        if (!cpuPressure && queueDepth > backlogFloor) {
            if (queueDepth > current)
                return Math.min(max, current + Math.max(current / 2, 8));
            return Math.min(max, current + (latencyBound ? 2 : Math.max(current / 4, 4)));
        }

        // Handlers blocking >2s -> grow pool to reduce per-handler load
        if (blockedSlow && !cpuPressure)
            return Math.min(max, current + Math.max(current / 4, 2));

        // Handlers blocking >1s -> grow pool
        if (blockedAny && !cpuPressure)
            return Math.min(max, current + Math.max(current / 8, 1));

        // Idle pool with minimal queue and handlers not blocking -> reclaim threads.
        // The step is proportional, like every growth branch above it. It used to be a
        // fixed -1, which made the two halves of the policy asymmetric by three
        // orders of magnitude: a saturation spike doubles the pool every pass
        // (current/2), so the live pool reached 2,048 in about five passes and then
        // took 1,951 passes - 8h15m of one thread every 15s - to get back to the 96
        // default, writing a Tuner row each time, while its queue stayed empty.
        // One eighth matches the smallest growth step, so a reclaim can never outrun
        // the slowest way back up, and a pool that re-grows after reclaiming too far
        // does so in a quarter of the passes it took to reclaim.
        // Never reclaim below twice what the pool has busy right now: an empty queue
        // this instant says nothing about the handlers still running, and a pool
        // reclaimed under its own active count re-grows on the next pass and trades
        // places with the growth branch.
        if (queueDepth < 5 && !blockedAny && current > min) {
            int busyFloor = Double.isNaN(active) ? min : Math.max(min, (int) (active * 2));
            int target = Math.max(busyFloor, current - Math.max(1, current / 8));
            // A busy floor above the pool is not a reason to grow it here - this is
            // the reclaim branch, and the growth branches above already cover load.
            return Math.max(min, Math.min(current, target));
        }

        return current;
    }

    /**
     * <p>Average entries waiting per receive shard that says the dispatcher is
     * falling behind - eight times the {@code 0.25} quiet threshold, and short
     * of the full queue the refusal event waits for.
     */
    static final double RECEIVE_QUEUE_BUILD_DEPTH = 2;

    /**
     * <p>Pure decision logic for the Tuner-managed inbound receive-worker default
     * {@code i2p.streaming.receiveWorkerThreads}. Extracted as package-visible
     * static methods so unit tests can exercise the policy without a live
     * {@link RouterContext}.
     * <p>Signals:
     * <ul>
     * <li>{@code backlogged} — 60s avg of {@code stream.receiveBacklogged}
     * (producer-blind events on a full receive shard queue), NaN when none.
     * <li>{@code queueDepth} — 60s avg of {@code stream.receiveQueueDepth}.
     * <li>{@code rtxRatio} — resends per 1000 sends (loss signal), NaN when
     * unknown. Threshold 50 = 5% resends, matching InitialWindowSizeParam.
     * <li>{@code jobLag} — 60s avg of {@code jobQueue.jobLag} (CPU pressure),
     * NaN when unknown.
     * </ul>
     * <p>Policy (throughput / latency / reliability):
     * <ul>
     * <li>Grow by one shard when producers were blind on a full queue this
     * period and the CPU is not pegged — the dispatcher is the bottleneck,
     * so parallelize the inflow (throughput).
     * <li>Grow by one shard when the queue holds {@code >= 2} entries per shard
     * on average even with no refusal event: the refusal only fires on a full
     * queue, and a queue that never drains to empty is already waiting on the
     * pool. Between the quiet {@code 0.25} and this threshold the pool holds —
     * a deadband so the two branches cannot trade places every cycle.
     * <li>Never shrink while the path is lossy ({@code rtxRatio > 50}): the
     * retransmission burst still needs its dispatch capacity, and shrinking
     * under loss risks re-backlogging a just-relieved queue.
     * <li>Slowly reclaim a shard when the queue holds near-empty,
     * {@code queueDepth <= 0.25}, with no growth veto active — a leaner pool
     * keeps the same latency. The probe requires real observations, not NaN, so a
     * genuinely idle manager is left alone rather than churned.
     * </ul>
     *
     * @param current     current live worker count
     * @param min         lower bound (2)
     * @param max         upper bound (8)
     * @param backlogged  60s avg of {@code stream.receiveBacklogged}, or NaN
     * @param queueDepth  60s avg of {@code stream.receiveQueueDepth}, or NaN
     * @param rtxRatio    resends per 1000 sends, or NaN
     * @param jobLag      60s avg of {@code jobQueue.jobLag} (CPU pressure), or NaN
     * @return the new worker count, clamped to [min, max]
     * @since 0.9.71+
     */
    static int computeReceiveWorkers(int current, int min, int max,
                                     double backlogged, double queueDepth,
                                     double rtxRatio, double jobLag) {
        boolean backlog = !Double.isNaN(backlogged) && backlogged > 0;
        boolean lossy = !Double.isNaN(rtxRatio) && rtxRatio > 50;
        boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
        boolean queueQuiet = !Double.isNaN(queueDepth) && queueDepth <= 0.25;
        boolean queueBuilding = !Double.isNaN(queueDepth) && queueDepth >= RECEIVE_QUEUE_BUILD_DEPTH;

        // Dispatcher is the bottleneck: producers were blind on a full shard queue.
        // Parallelize the inflow, unless the CPU is already pegged (more threads
        // would only lengthen the queues). Backlog outranks the quiet probe below,
        // so a pin at the ceiling is never preceded by a spurious reclaim.
        if (backlog && !cpuPressure && current < max)
            return Math.min(max, current + 1);

        // A shard queue that sits deep without ever refusing is the same
        // bottleneck one pass earlier: producers are already waiting on it, and
        // the refusal event only fires once the queue is full - by then the
        // packets have been queued past every worker the pool could have had.
        if (queueBuilding && !cpuPressure && current < max)
            return Math.min(max, current + 1);

        // Load subsided (no backlog this period) and the loss signal is clean:
        // reclaim one shard.
        if (!backlog && queueQuiet && !lossy && !cpuPressure && current > min)
            return Math.max(min, current - 1);

        return current;
    }

    /**
     * <p>Pure decision logic for the Tuner-managed default client concurrent-connection
     * cap ({@code i2ptunnel.maxConnections} default). Extracted (package-visible, static) so
     * unit tests can exercise the policy without a live {@link RouterContext}.
     * <p>Signals:
     * <ul>
     * <li>{@code shedRate} — events/minute of {@code i2ptunnel.clientConnectionShed}.
     * A non-zero rate means the accept loop is closing excess inbound
     * connections (zero bytes) because the cap is too low; this is the primary
     * "raise" signal and the direct observable of the empty-response symptom.</li>
     * <li>{@code activeThreads} — {@code i2ptunnel.clientRunner.activeThreads},
     * a 60s average of true executor load. When it pins near {@code maxRunner} the
     * executor is
     * saturated, so raising the connection cap would only pile onto a busy pool.</li>
     * <li>{@code current}/{@code min}/{@code max} — the current default, leaving
     * per-tunnel overrides untouched, plus the floor and the ceiling.</li>
     * </ul>
     * <p>Policy: any shed (admission-gate overflow or executor-full rejection) is the
     * unambiguous overload signal — grow the gate decisively and fast so excess
     * connections are admitted and served instead of dropped as empty responses. The
     * worker pool is floored at this gate in {@code TunnelControllerGroup.setClientRunnerMax},
     * so a decisive gate rise also pulls the executor ceiling up (no more 256-vs-27 wedge).
     * Near-saturated executor grows moderately; healthy load grows gently; idle decays
     * slowly so a quiet spell does not throw away burst headroom. Rise is deliberately
     * much faster than decay to fully absorb bursts.
     *
     * @param current     current default cap
     * @param min         floor for the default cap
     * @param max         ceiling for the default cap
     * @param shedRate    60s avg of {@code i2ptunnel.clientConnectionShed}, or NaN
     * @param activeThreads 60s avg of {@code i2ptunnel.clientRunner.activeThreads}, or NaN
     * @param maxRunner   the client executor max pool size (saturation reference point)
     * @return the new default cap
     * @since 0.9.71+
     */
    static int computeClientMaxConnections(int current, int min, int max,
                                           double shedRate, double activeThreads, int maxRunner) {
        boolean shedding = !Double.isNaN(shedRate) && shedRate > 0;
        boolean busy = !Double.isNaN(activeThreads) && maxRunner > 0 && activeThreads >= maxRunner * 0.75;
        boolean healthy = !Double.isNaN(activeThreads) && activeThreads > 0 && activeThreads >= current * 0.5;
        // Idle is an observed (non-NaN) near-zero load, never a missing signal.
        boolean idle = !Double.isNaN(activeThreads) && activeThreads >= 0 &&
                       activeThreads < maxRunner * 0.25;
        // The admission gate tracks the worker pool asymmetrically: it must rise fast
        // and far enough to fully absorb a burst (each shed is a zero-byte close the
        // browser reports as an empty response), but it should decay slowly so a quiet
        // spell does not immediately undo the burst headroom. The worker pool itself is
        // floored at this gate in TunnelControllerGroup.setClientRunnerMax, so growing
        // the gate also pulls the executor ceiling up; shrinking only happens via the
        // separate slow-decay branch so the two cannot re-collapse into a wedge.
        if (shedding) {
            // Any shed (admission-gate OR executor-full rejection) — grow decisively so
            // excess connections get a worker instead of an empty close. Clamp to ceiling.
            return Math.min(max, current + Math.max(current / 2, 32));
        }
        // Executor near-saturated but not rejecting yet: pre-emptively grow admission so
        // the burst is handed to (ramping) workers rather than shed at the cap.
        if (busy) {
            return Math.min(max, current + Math.max(current / 4, 32));
        }
        // Healthy load with headroom: grow gently to absorb short bursts without pushing
        // past the cap. Only when there is real (non-zero) activity.
        if (healthy) {
            return Math.min(max, current + Math.max(current / 16, 8));
        }
        // Idle (observed zero/near-zero activity): ease back toward the floor slowly so
        // an idle tunnel stops hoarding FDs without discarding burst headroom too fast.
        if (idle && current > min) {
            return Math.max(min, current - Math.max(current / 8, 8));
        }
        // Unknown (NaN, router just started) or mid-load: hold steady.
        return current;
    }

    /**
     * <p>Tunes the Tuner-managed default per-tunnel cap on server handler threads.
     * Primary signal: serverHandler.queueDepth (tasks waiting for a handler thread).
     * Cross-refs: {@code jobQueue.jobLag} (CPU pressure), serverHandler.blockingHandleTime.
     * <p>Each server tunnel owns a private handler pool sized at most this cap,
     * unless the tunnel sets an explicit {@code i2ptunnel.server.threads}
     * override; the pools are summed under the global budget tuned by
     * {@link I2PTunnelServerHandlerThreadsParam}. The cap is that budget divided
     * across the server tunnels which have to share it, so the ceilings sum to
     * the budget instead of every tunnel being allowed all of it - see
     * {@link #perTunnelThreadCap(int, int, int, int)}. The same saturation
     * policy as the global budget applies here so the default moves with
     * aggregate load while a single flood stays contained to its own port.
     *
     * @since 0.9.71+
     */
    private class I2PTunnelServerThreadsParam extends BaseParam {
        /** <p>Creates the parameter that tunes the default per-tunnel I2PTunnel server threads. */
        I2PTunnelServerThreadsParam() {
            super("i2ptunnel.server.threads", "I2PTunnel server threads per tunnel (default)",
                  SUB_TUNNEL,
                  2, 4096, 8, "i2ptunnel.serverHandler.queueDepth", _context);
            // Hard bound at what the max heap can host as OS threads (see
            // memoryDerivedClientThreadMax). The ceiling actually applied is a
            // share of that, per server tunnel - see computeTarget().
            _effMax = Math.min(_max, memoryDerivedClientThreadMax());
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setServerThreadsPerTunnel", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getServerThreadsPerTunnel");
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double blockingTime = getAdditionalStat(_context, "i2ptunnel.serverHandler.blockingHandleTime");
            double active = getAdditionalStat(_context, "i2ptunnel.serverHandler.active");
            double synExpire = getAdditionalStat(_context, "stream.con.synExpireRate");
            // A share of the summed budget, recomputed each pass: the number of
            // server tunnels changes as they are started and stopped, and the
            // ceiling only stays honest if it tracks them.
            int pools = I2PTunnelReflector.invokeGetInt("getServerHandlerPoolCount");
            int cap = perTunnelThreadCap(memoryDerivedClientThreadMax(), pools, _min, _effMax);
            return computeServerHandlerThreads(current, _min, cap, observed, active,
                                              blockingTime, jobLag, synExpire);
        }
    }

    /**
     * <p>Tunes the number of inbound connections that may wait in the I2PTunnel
     * server handler bounded queue before overflow rejection. A larger buffer
     * absorbs bursts without closing connections, at the cost of holding an
     * I2PSocket per queued task; too small a buffer rejects connections under
     * load even though the handler pool is not yet saturated.
     * <p>
     * Policy: grow toward the ceiling as the observed backlog, queueDepth over
     * 60s, approaches the current capacity, grow a little when backlog &gt;50 but
     * still clear of the cap and no CPU pressure, and shrink back toward the
     * floor when the backlog is consistently near-empty.
     */
    private class I2PTunnelServerBacklogParam extends BaseParam {

        /** <p>Creates the parameter that tunes the I2PTunnel server queue capacity. */
        I2PTunnelServerBacklogParam() {
            super("i2ptunnel.serverHandler.queueCapacity", "I2PTunnel server queue capacity",
                  SUB_TUNNEL,
                   16, 65536, 128, "i2ptunnel.serverHandler.queueDepth", _context);
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setServerBacklogQueueCapacity", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getServerBacklogQueueCapacity");
        }

        /**
         * <p>Read the live aggregate queue depth across all server tunnel pools.
         * Bypasses the 60s Rate average for instant saturation detection.
         */
        protected double getObservedStat(RouterContext ctx) {
            return I2PTunnelReflector.invokeGetInt("getLiveServerHandlerQueueDepth");
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            return computeServerBacklogQueueCapacity(current, _min, _max, observed, jobLag);
        }
    }

    /**
     * <p>Tuner param for the global Server→Client I/O transfer thread budget.
     * Ceiling set by max heap (scales with available memory).
     *
     * <p>The budget is a cap on what the per-tunnel pools may commit to, not an
     * equal split: each live tunnel holds one reserved worker and takes more on
     * demand at submit time. Growth reacts to absolute demand — transfers
     * running plus transfers queued across every pool — on the 5s fast cycle,
     * doubling when demand reaches the budget; shrink only when demand is under
     * a fifth of it, and never below the live tunnel count, so every tunnel
     * keeps its reserved worker however long the router stays quiet.
     *
     * @since 0.9.71+
     */
    private class I2PTunnelServerIOTransferParam extends BaseParam {

        /** <p>Creates the parameter that tunes the I2PTunnel server I/O transfer budget. */
        I2PTunnelServerIOTransferParam() {
            // Ceiling from available heap, matching the I/O pool's own derived
            // maximum. The two must agree: a Tuner max above the pool's ceiling
            // would let the policy command a budget the pool clamps away, and one
            // below it would strand reachable headroom on a router that can
            // afford it. 4 MB per thread because an I/O thread holds 16 KB of
            // buffer plus a 16 KB BufferedInputStream and is blocked for a whole
            // body transfer, against microsecond runner tasks at 2 MB each.
            super("i2ptunnel.serverIO.threads", "I2PTunnel I/O transfer threads",
                  SUB_TUNNEL,
                    8, I2PTunnelHTTPServer.maxIOThreads(), 4,
                    "i2ptunnel.serverIO.activeCount", _context);
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setIOTransferThreads", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getIOTransferThreads");
        }

        protected double getObservedStat(RouterContext ctx) {
            return I2PTunnelReflector.invokeGetDouble(IO_DEMAND_SIGNAL);
        }

        protected int computeTarget(double observed) {
            // The floor is not the static _min: every live tunnel is guaranteed
            // one reserved body-transfer worker, so the budget can never be
            // shrunk below the number of tunnels actually transferring.
            int floor = Math.max(_min, I2PTunnelReflector.invokeGetInt("getIOPoolCount"));
            return computeIOTransferTarget(getRuntimeValue(), observed, floor, _max);
        }
    }

    /**
     * <p>Reflector name of the signal the I/O transfer budget tunes from: absolute
     * transfers running plus queued across every per-tunnel pool. Named at the
     * class level so the test can pin the signal without reaching into the
     * private param that reads it.
     *
     * @since 0.9.72+
     */
    static final String IO_DEMAND_SIGNAL = "getIOTransferActiveCount";

    /**
     * <p>Pure growth policy for the global Server→Client I/O budget.
     * Extracted (package-visible, static) so unit tests can exercise the
     * policy without a live RouterContext.
     * <p>Observed is absolute demand — transfers running plus transfers queued
     * across every per-tunnel pool — not a utilisation ratio. A ratio whose
     * denominator is the pool's own maximum measures the pool against itself:
     * the tuner sets that maximum, so at a small budget a single blocked
     * transfer reads as half-utilised and lands in the hold band no matter how
     * much work queues behind it, and the budget parks at its floor for the
     * router's whole uptime. Demand is compared against the budget instead, so
     * the budget tracks the transfers the router is actually serving.
     * <p>At or above the budget the step doubles it, because an I/O thread is
     * blocked for a whole body transfer and a download burst must not wait out
     * a small additive crawl; above 70% of it growth is still aggressive. Below
     * 20% the budget steps down by one, floored at {@code min} — which the
     * caller raises to the live tunnel count so the shrink can never strand a
     * tunnel's reserved worker.
     *
     * @param current current runtime budget (clamped to [min,max] first)
     * @param observed transfers running plus queued across all pools; NaN or negative
     *                 leaves the value unchanged
     * @param min inclusive lower bound (the caller floors it at the live pool count)
     * @param max inclusive upper bound
     * @return target budget in [min, max]
     * @since 0.9.71+
     */
    static int computeIOTransferTarget(int current, double observed, int min, int max) {
        if (current < min) {current = min;}
        if (current > max) {current = max;}
        if (Double.isNaN(observed) || observed < 0) {return current;}
        int target;
        if (observed >= current) {
            // Demand at or over the whole budget: transfers are queued behind
            // workers that will not free until a body finishes.
            long step = Math.max(16L, (long) current);
            target = (int) Math.min((long) max, (long) current + step);
        } else if (observed > current * 0.7d) {
            int step = Math.max(8, current / 4);
            target = Math.min(max, current + step);
        } else if (observed < current * 0.2d && current > min) {
            target = Math.max(min, current - 1);
        } else {
            target = current;
        }
        return Math.max(min, Math.min(max, target));
    }

    /**
     * <p>Floor and default for the I/O stall window, ms. Sized for a bulk
     * transfer: a large download over a congested path routinely pauses longer
     * than a few seconds between copy steps, and a window shorter than that
     * aborts healthy transfers rather than freeing threads.
     *
     * @since 0.9.71+
     */
    static final int STALL_TIMEOUT_FLOOR_MS = 60_000;

    /**
     * <p>Next I/O stall window for an observed per-cycle stall delta.
     * <p>Pure, so the policy is testable without a router.
     * <p>The window only <b>loosens above the floor</b> when transfers are
     * being cut off, and relaxes back to the floor when they are not. It never
     * goes below the floor, and there is deliberately no "no stalls, tighten"
     * branch: a shorter window kills more legitimate transfers, which produces
     * more stall events, which loosens the window, which then tightens again on
     * the next quiet cycle. That limit cycle parked the window at its 5s
     * floor, shorter than any pause in a bulk transfer, and aborted 45MB
     * downloads partway through.
     *
     * @param current  the window in effect, ms
     * @param observed stall events in this cycle
     * @param minMs    the floor in ms; a negative value is raised to 0
     * @param maxMs    the ceiling in ms; the returned window never exceeds it
     * @return the next window, ms
     * @since 0.9.71+
     */
    static int nextStallTimeoutMs(int current, double observed, int minMs, int maxMs) {
        int floor = Math.max(0, minMs);
        int target;
        if (observed > 2) {
            // Transfers are being cut off: give them room.
            target = current + 10_000;
        } else if (observed < 0.5) {
            // Nothing is being cut off: settle back to the floor, never below.
            target = Math.max(current - 10_000, floor);
        } else {
            target = current;
        }
        return Math.max(floor, Math.min(maxMs, target));
    }

    /**
     * <p>Tunes the timeout after which a stalled I2PTunnel server connection is
     * closed. When no data arrives for this long on a server-to-client transfer,
     * the Sender is interrupted and the handler thread continues to cleanup.
     * Lower values free threads faster when peers are unresponsive; higher
     * values tolerate legitimate slow transfers without premature cancellation.
     * <p>Signal: delta stall events per tuning cycle. A high stall rate means the
     * current timeout is too aggressive and is cutting off legitimate transfers,
     * so tightening further would make it worse; a low stall rate means the
     * timeout can be loosened to tolerate slower peers.
     */
    private class I2PTunnelServerIOStallTimeoutParam extends BaseParam {
        /** <p>Stall count at the last check, to spot new stalls. */
        private long _prevStallCount;

        /** <p>Creates the parameter that tunes the I2PTunnel I/O stall timeout in ms. */
        I2PTunnelServerIOStallTimeoutParam() {
            // The stat name is emitted by I2PTunnelHTTPServer.noteStallEvent();
            // the decision signal is the live counter, read below, because the
            // Tuner acts on this cycle rather than on a closed stat window.
            super("i2ptunnel.serverIO.stallTimeoutMs", "I2PTunnel I/O stall timeout (ms)",
                  SUB_TUNNEL,
                   STALL_TIMEOUT_FLOOR_MS, 300_000, STALL_TIMEOUT_FLOOR_MS, "i2ptunnel.serverIO.stallEvents", _context);
            _prevStallCount = I2PTunnelReflector.invokeGetLong("getStallEventCount");
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetLong("setIOStallTimeoutMs", (long) value);
        }

        protected int getRuntimeValue() {
            return (int) I2PTunnelReflector.invokeGetLong("getIOStallTimeoutMs");
        }

        /**
         * <p>Observe the delta stall events since last tuning cycle.
         * A monotonically increasing counter; we return the per-cycle delta
         * so the Tuner sees a rate, not an accumulator.
         */
        protected double getObservedStat(RouterContext ctx) {
            long now = I2PTunnelReflector.invokeGetLong("getStallEventCount");
            long delta = now - _prevStallCount;
            _prevStallCount = now;
            return delta;
        }

        /**
         * <p>Adjust timeout based on stall rate:
         * - High stall rate (>2 per cycle): the timeout is too tight, loosen it
         * - Zero stalls: timeout may be too conservative, tighten slightly
         * - Low stall rate (1 per cycle): no change.
         */
        protected int computeTarget(double observed) {
            return nextStallTimeoutMs(getRuntimeValue(), observed, _min, _max);
        }
    }

    /**
     * <p>Idle autotune target for the I2PTunnel server handler queue capacity.
     * A quiet server settles here rather than at the hard {@code min}, so a healthily
     * sized burst buffer is always retained: the live value can never collapse to the
     * 16-hard-floor under a merely-quiet (60s-avg {@code queueDepth}) monitoring window.
     */
    static final int SERVER_BACKLOG_IDLE_FLOOR = 256;

    /**
     * <p>Pure decision logic for the I2PTunnel server handler queue capacity.
     * Extracted (package-visible, static) so unit tests can exercise the policy
     * without a live {@link RouterContext}.
     * <p>The queue is the admission buffer between the accept loop and the
     * handler pool. {@code queueDepth} (60s avg) is how deeply it is actually
     * used. Growing it widens the burst window; shrinking it bounds memory
     * (each queued task holds an {@code I2PSocket}).
     * <p>Signals:
     * <ul>
     * <li>{@code queueDepth} — handler tasks waiting for a free pool thread.</li>
     * <li>{@code jobLag} — {@code jobQueue.jobLag} as a CPU-pressure veto: never
     * grow the buffer on a swap/busy box.</li>
     * </ul>
     * <p>Idle handling converges the buffer to {@link #SERVER_BACKLOG_IDLE_FLOOR}
     * rather than to {@code min}: a too-large buffer shrinks, a too-small one grows,
     * so a quiet server retains a burst buffer and can never be parked at the hard
     * 16 floor. {@code min} remains only the external setter clamp.
     *
     * @param current    current queue capacity
     * @param min        the setter's lower clamp, unused here; the idle floor
     * sets the low end instead
     * @param max        the ceiling every growth branch clamps to
     * @param queueDepth 60s avg of {@code i2ptunnel.serverHandler.queueDepth}, or NaN
     * @param jobLag     60s avg of {@code jobQueue.jobLag}, or NaN
     * @return the new queue capacity
     * @since 0.9.71+
     */
    static int computeServerBacklogQueueCapacity(int current, int min, int max,
                                                 double queueDepth, double jobLag) {
        boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
        // Backlog crowding or exceeding the current capacity -> grow the buffer.
        if (!Double.isNaN(queueDepth) && queueDepth >= current) {
            return Math.min(max, current + Math.max(current / 2, 128));
        }
        // Meaningful backlog but clear of the cap -> modest growth when no CPU pressure.
        if (!Double.isNaN(queueDepth) && queueDepth > 50 && !cpuPressure) {
            return Math.min(max, current + Math.max(current / 4, 128));
        }
        // Consistently near-empty backlog -> converge toward the idle floor: shrink an
        // oversized buffer but grow a too-small one, so a quiet box always lands on a
        // healthy burst buffer instead of collapsing to (or lingering at) the hard min.
        if (!Double.isNaN(queueDepth) && queueDepth < 5 && current != SERVER_BACKLOG_IDLE_FLOOR) {
            int step = Math.max(current / 4, 128);
            if (current > SERVER_BACKLOG_IDLE_FLOOR)
                return Math.max(SERVER_BACKLOG_IDLE_FLOOR, current - step);
            return Math.min(SERVER_BACKLOG_IDLE_FLOOR, current + step);
        }
        return current;
    }

    /**
     * <p>The floor the tuner may propose for i2ptunnel.clientRunner.max.
     *
     * <p>{@code TunnelControllerGroup.setClientRunnerMax} floors the pool at the
     * tunnel's admission gate, {@code clientDefaultMaxConnections}, whose own floor
     * is {@code I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS}. A target below the gate
     * is rewritten back on the way in, so the tuner must never offer one. The floor
     * is hardcoded here because the router module cannot reference the i2ptunnel
     * constant; {@code TunerCalleeBoundsTest} pins it against the live value.
     *
     * @return the lowest client runner pool size the setter will accept
     * @since 0.9.72+
     */
    static int clientRunnerMaxMin() {
        return 256;
    }

    /**
     * <p>Tunes I2PTunnel client runner max pool size.
     * Pool is cached-style (core=0, SynchronousQueue), so threads are created on demand
     * and time out after 2 min idle. Grow fast on a shed so every burst connection gets
     * a thread; decay slowly so a quiet spell does not discard burst headroom. The lower
     * bound is floored at the Tuner-managed admission gate by the setter.
     */
    private class I2PTunnelClientRunnerMaxParam extends BaseParam {

        /** <p>Creates the parameter that caps the I2PTunnel client runner threads. */
        I2PTunnelClientRunnerMaxParam() {
            // TunnelControllerGroup.setClientRunnerMax floors the value at the tunnel's
            // admission gate, so a lower target was rewritten back every cycle.
            super("i2ptunnel.clientRunner.max", "I2PTunnel client threads",
                  SUB_TUNNEL,
                   clientRunnerMaxMin(), 16384, 4,
                   "i2ptunnel.clientRunner.activeThreads", _context);
            // Engaged on the fast cycle even when primary stats are quiet so the worker
            // pool can decay slowly (idle) rather than freezing at a burst-inflated size.
            _cpuDriven = true;
            // Effective ceiling from available heap — the pool must never exceed a thread
            // count the max heap can host (see memoryDerivedClientThreadMax). Kept below
            // the declared 16384 max so a small-heap router cannot OOM on a burst.
            _effMax = Math.min(_max, memoryDerivedClientThreadMax());
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setClientRunnerMax", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getClientRunnerMax");
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            // Cross-ref the shed stat (admission-gate overflow OR executor-full rejection):
            // a non-zero rate is the direct empty-response observable. Raise the worker
            // pool decisively on a shed so the burst gets a thread instead of a zero-byte
            // close; on idle decay slowly so a quiet spell does not quickly undo headroom.
            double shed = getAdditionalStat(_context, "i2ptunnel.clientConnectionShed");
            int current = getRuntimeValue();
            boolean shedding = !Double.isNaN(shed) && shed > 0;
            // Fast, decisive rise on shed — a burst must be absorbed, not shed. The rise
            // is clamped to _effMax (the memory-derived ceiling) so a small-heap router
            // cannot spawn unbounded threads on a burst.
            if (shedding && current < _effMax) {
                return Math.min(_effMax, current + Math.max(current / 2, 32));
            }
            // Active threads near the max ceiling -> the pool is working hard; grow fast.
            if (observed > current * 0.75 && current < _effMax) {
                return Math.min(_effMax, current + Math.max(current / 4, 16));
            }
            // Well below max -> lower the ceiling, but slowly, so burst headroom survives.
            if (observed < current * 0.25 && current > _min) {
                return Math.max(_min, current - Math.max(current / 8, 8));
            }
            return current;
        }
    }

    /**
     * <p>Tunes the Tuner-managed default client concurrent-connection cap
     * ({@code i2ptunnel.maxConnections} default). Primary signal:
     * {@code i2ptunnel.clientConnectionShed}. A non-zero rate means excess inbounds are
     * closed empty (an HTTP proxy browser reads that as an empty response), so the
     * gate rises fast to serve the burst and the worker pool follows (floored here).
     */
    private class I2PTunnelClientMaxConnectionsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the default I2PTunnel client connection cap. */
        I2PTunnelClientMaxConnectionsParam() {
            super("i2ptunnel.maxConnections", "I2PTunnel client connection cap (default)",
                  SUB_TUNNEL,
                   256, 16384, 32, "i2ptunnel.clientConnectionShed", _context);
            // Engaged on the fast cycle even when the shed rate is zero (its primary
            // observed stat goes NaN between bursts) so the gate can both grow fast on a
            // burst and decay slowly on sustained idle instead of freezing at one value.
            _cpuDriven = true;
            // The gate floors the worker pool (setClientRunnerMax), so it must share the
            // runner's memory-derived ceiling: admitting more than the heap can host would
            // pull the pool past a feasible thread count and risk OOM.
            _effMax = Math.min(_max, memoryDerivedClientThreadMax());
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setClientDefaultMaxConnections", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getClientDefaultMaxConnections");
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            double activeThreads = getAdditionalStat(_context, "i2ptunnel.clientRunner.activeThreads");
            int current = getRuntimeValue();
            // Cross-ref the executor ceiling so we do not raise the gate to pile work
            // onto an already-saturated pool. Best-effort; -1 propagates as "unknown"
            // (treated by the policy as not saturated). The policy clamps to _effMax (the
            // memory-derived ceiling) so the gate cannot out-admit the runner's feasible
            // thread count — a higher gate would floor the pool past what the heap can host.
            int maxRunner = I2PTunnelReflector.invokeGetInt("getClientRunnerMax");
            return computeClientMaxConnections(current, _min, _effMax, observed, activeThreads, maxRunner);
        }
    }

    /**
     * <p>Tunes the TCP connect timeout for I2PTunnel server socket connections.
     * When socket connect times are high (target server unreachable), this keeps
     * handler threads from blocking for OS-default timeouts (75s+). Lower timeout
     * means faster failover; higher allows slow-but-reachable servers.
     * Target: match the observed connect time plus a modest headroom.
     */
    private class SocketConnectTimeoutParam extends BaseParam {

        /** <p>Creates the parameter that tunes the server socket connect timeout in ms. */
        SocketConnectTimeoutParam() {
            super("i2p.tunnel.socketConnectTimeout", "Server socket connect timeout (ms)",
                  SUB_TUNNEL,
                  5000, 120000, 5000, "i2ptunnel.serverHandler.socketConnectTime", _context);
        }

        protected void applyValue(int value) {
            I2PTunnelReflector.invokeSetInt("setSocketConnectTimeout", value);
        }

        protected int getRuntimeValue() {
            return I2PTunnelReflector.invokeGetInt("getSocketConnectTimeout");
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // observed = i2ptunnel.serverHandler.socketConnectTime (60s rolling avg, ms)
            // Cross-refs: i2ptunnel.serverHandler.blockingHandleTime (handler pool pressure)
            double blockingTime = getAdditionalStat(_context, "i2ptunnel.serverHandler.blockingHandleTime");
            double queueDepth = getAdditionalStat(_context, "i2ptunnel.serverHandler.queueDepth");

            boolean poolPressure = !Double.isNaN(queueDepth) && queueDepth > 10;
            boolean handlerStarvation = !Double.isNaN(blockingTime) && blockingTime > 30000;

            // Handler pool is starving — tighten timeout to free threads
            if (poolPressure || handlerStarvation) {
                int tighter = Math.max(5000, (int) observed * 2);
                return Math.min(current, Math.max(_min, tighter));
            }

            // Dead zone: observed is comfortably below timeout, hold
            if (!Double.isNaN(observed) && observed > 0 && observed < current * 0.5)
                return current;

            // Match timeout to observed + 100% headroom
            if (!Double.isNaN(observed) && observed > 0) {
                int target = Math.max(_min, Math.min(_max, (int) observed * 2));
                return clamp(current, target, _step);
            }

            return current;
        }
    }

    /**
     * <p>Tunes BuildHandler thread count based on inbound build request backlog.
     * BuildHandler processes incoming tunnel build requests. More threads reduce
     * backlog when under load; fewer threads save resources when idle.
     */
    private class BuildHandlerThreadsParam extends BaseParam {

        /** <p>Creates the parameter that tunes the tunnel build handler threads. */
        BuildHandlerThreadsParam() {
            super("router.buildHandlerThreads", "Tunnel build handler threads",
                  SUB_ROUTER,
                  2, 8, 1, "tunnel.buildHandler.queueSize", _context);
        }

        protected void applyValue(int value) {
            if (_context.tunnelManager() instanceof TunnelPoolManager) {
                ((TunnelPoolManager) _context.tunnelManager()).setBuildHandlerThreads(value);
                ((TunnelPoolManager) _context.tunnelManager()).adjustBuildHandlerThreads(value);
            }
        }

        protected int getRuntimeValue() {
            int stored = TunnelPoolManager.getBuildHandlerThreads();
            if (_context.tunnelManager() instanceof TunnelPoolManager) {
                TunnelPoolManager mgr = (TunnelPoolManager) _context.tunnelManager();
                int actual = mgr.getBuildHandlerThreadCount();
                if (actual != stored) {
                    if (_log.shouldWarn())
                        _log.warn("BuildHandler thread mismatch: stored: " + stored + " * actual: " + actual + " -> Reconciled to " + actual);
                    TunnelPoolManager.setBuildHandlerThreads(actual);
                    stored = actual;
                }
                if (stored < 2) {
                    if (_log.shouldWarn())
                        _log.warn("BuildHandler thread count " + stored + " below floor 2 -> Rescaled to 2");
                    stored = 2;
                    TunnelPoolManager.setBuildHandlerThreads(2);
                    mgr.adjustBuildHandlerThreads(2);
                }
            }
            return stored;
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            double concurrentBuilds = getAdditionalStat(_context, "tunnel.concurrentBuilds");
            // Reclaim parked threads when build demand is far below the pool size
            // and the inbound queue is idle — extra handler threads are doing nothing.
            boolean queueIdle = observed < 1;
            boolean lowDemand = Double.isNaN(concurrentBuilds) || concurrentBuilds < current * 0.5;
            if (queueIdle && lowDemand && current > _min)
                return Math.max(_min, current - 1);
            double acceptLoad = getAdditionalStat(_context, "tunnel.acceptLoad");
            boolean dropping = getAdditionalStat(_context, "tunnel.dropLoadProactive") > 0 ||
                               getAdditionalStat(_context, "tunnel.rejectOverloaded") > 0;

            // CPU saturated — hold
            if (cpuPressure)
                return current;

            // Scale up on queue backlog — only when genuine need
            if (observed > 0 && current < _max) {
                // Strong signal: dropping or rejecting requests — scale up aggressively
                if (dropping) {
                    int inc = Math.min(Math.max(1, (int) observed / 2), 3);
                    return Math.min(_max, current + inc);
                }
                // Moderate signal: backlog with significant queue wait time (>500ms avg)
                if (!Double.isNaN(acceptLoad) && acceptLoad > 500) {
                    int inc = Math.min(Math.max(1, (int) observed / 3), 2);
                    return Math.min(_max, current + inc);
                }
                // Backlog but fast service — transient, don't scale
                return current;
            }

            // Scale up when concurrent builds exceed threads
            if (!Double.isNaN(concurrentBuilds) && concurrentBuilds > current * 2 && current < _max) {
                int inc = Math.min(Math.max(1, (int) concurrentBuilds / 6), 2);
                return Math.min(_max, current + inc);
            }

            return current;
        }
    }

    /**
     * <p>Minimum uptime (ms) before system health scoring begins.
     * During this window, getScore() returns NaN (UI shows "not yet available")
     * and subsystem rings show gray "collecting" per their own min-event checks.
     */
    private static final long STARTUP_GRACE_MS = 5 * 60 * 1000L;

    /** <p>Tracks overall router health score for adaptive tuning decisions. */
    static class SystemHealth {
        /**
         * <p>Floor applied to each factor before the composite is computed.
         * <p>The composite is a weighted geometric mean, so its factors
         * multiply: one factor that saturates at 0.0 drives the product — and
         * therefore the health shown on the tuning page — to exactly 0% no
         * matter how healthy the rest of the router is.  That 0% is also below
         * {@code BaseParam.DEGRADED_THRESHOLD}, so a score pinned there silently
         * freezes every auto-tuned param at its factory default, which makes the
         * page read "Degraded (0%)" and stops tuning without any hint why.
         * Flooring keeps one saturated factor worth only its own weight share
         * while the all-bad worst case still sits well under the degraded
         * threshold, so the safety behaviour is preserved.
         *
         * @since 0.9.71+
         */
        static final double MIN_FACTOR_SCORE = 0.05;

        /** <p>The router being scored. */
        private final RouterContext _ctx;
        /** <p>The computed health score, NaN before the first computation. */
        private double _score = Double.NaN;
        /** <p>Router uptime when this score was created. */
        private final long _uptime;

        /**
         * <p>System health.
         *
         * @param ctx router context supplying uptime and the stats the score reads
         */
        SystemHealth(RouterContext ctx) {
            _ctx = ctx;
            _uptime = ctx.router().getUptime();
            compute();
        }

        /**
         * <p>Computed score.
         *
         * @return the health score, where 1.0 is healthy and lower is worse
         */
        double getScore() { return _score; }

        /**
         * <p>Weighted geometric mean of the available factors.
         * <p>NaN factors mean "insufficient data" and are skipped along with
         * their weights, so the remaining weights are renormalized to 1.0.
         * Every participating factor is floored at {@link #MIN_FACTOR_SCORE}
         * first — without that floor a single saturated factor zeroes the
         * aggregate and the score stops discriminating between bad and
         * catastrophic.
         *
         * @param factors per-factor scores in [0,1]; NaN for no data
         * @param weights matching per-factor weights, summing to 1.0
         * @return the composite score in [0,1], or 1.0 if no factor has data
         * @see #MIN_FACTOR_SCORE
         * @since 0.9.71+
         */
        static double compositeScore(double[] factors, double[] weights) {
            double product = 1.0;
            double weightSum = 0;
            for (int i = 0; i < factors.length; i++) {
                double factor = factors[i];
                if (Double.isNaN(factor)) continue;
                double weight = weights[i];
                product *= Math.pow(Math.max(MIN_FACTOR_SCORE, factor), weight);
                weightSum += weight;
            }
            return (weightSum > 0) ? Math.pow(product, 1.0 / weightSum) : 1.0;
        }

        /**
         * <p>Per-factor weights for the composite in {@link #compute()}, in the same
         * order as the factors there: job lag, build success, send failure, build
         * storms, latency, ghost peers, streaming. They must sum to 1.0 — the
         * composite renormalizes over the weights that have data, so a table that
         * does not sum to 1.0 silently rescales every factor's influence.
         *
         * @since 0.9.72+
         */
        static final double[] HEALTH_WEIGHTS = { 0.15, 0.15, 0.10, 0.10, 0.25, 0.10, 0.15 };

        /** <p>Scores every subsystem and combines them into the health score. */
        private void compute() {
            // Defer assessment during startup — too few events = unreliable
            if (_uptime < STARTUP_GRACE_MS) {
                _score = Double.NaN;
                return;
            }
            double[] factors = {
                scoreJobLag(), scoreBuildSuccess(), scoreSendFailure(),
                scoreBuildStorms(), scoreLatency(), scoreGhostPeers(),
                scoreStreaming()
            };
            _score = compositeScore(factors, HEALTH_WEIGHTS);
        }

        /**
         * <p>Job queue lag: 0ms = 1.0, &gt;50ms = degraded, &gt;200ms = 0.0
         * Also considers jobRunSlow (jobs &gt;1s) as sustained overload signal.
         *
         * @return the job-lag health factor in [0,1], or NaN if the period holds
         *         fewer than three job-lag events
         */
        private double scoreJobLag() {
            RateStat rs = _ctx.statManager().getRate("jobQueue.jobLag");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() < 3) return Double.NaN;
            double avg = rate.getAverageValue();
            if (avg <= 0) return 1.0;
            // 0ms→1.0, 50ms→0.75, 200ms→0.0
            double lagScore = clamp(1.0 - (avg / 200.0));
            // jobRunSlow: sustained jobs >1s — penalize if frequent
            RateStat slowRs = _ctx.statManager().getRate("jobQueue.jobRunSlow");
            if (slowRs != null) {
                Rate slowRate = slowRs.getRate(STAT_PERIOD);
                if (slowRate != null && slowRate.getLastEventCount() > 0) {
                    double slowAvg = slowRate.getAverageValue();
                    // slowAvg is avg duration of slow jobs; >5000ms = severe
                    if (slowAvg > 5000) lagScore *= 0.5;
                    else if (slowAvg > 2000) lagScore *= 0.75;
                }
            }
            return lagScore;
        }

        /**
         * <p>Ready (queued) jobs as a fraction of pool capacity.
         * &gt;50% of pool capacity queued = overload indicator.
         *
         * @return the ready-jobs health factor in [0,1], or NaN if the period holds
         *         fewer than three samples
         */
        private double scoreReadyJobs() {
            RateStat rs = _ctx.statManager().getRate("jobQueue.readyJobs");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() < 3) return Double.NaN;
            double avg = rate.getAverageValue();
            if (avg <= 0) return 1.0;
            // JobQueue pool capacity is JobQueue.POOL_SIZE = 4096
            double ratio = avg / 4096.0;
            // 0%→1.0, 25%→0.5, 50%→0.0
            return clamp(1.0 - (ratio / 0.5));
        }

        /**
         * <p>Dropped jobs per interval — any dropped job is a severe overload signal.
         *
         * @return the dropped-jobs health factor in [0,1], 1.0 when nothing was
         *         dropped, or NaN if the stat is unavailable
         */
        private double scoreDroppedJobs() {
            RateStat rs = _ctx.statManager().getRate("jobQueue.droppedJobs");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() <= 0) return 1.0;
            double count = rate.getLastEventCount();
            // 0→1.0, 10→0.5, 50→0.0
            return clamp(1.0 - (count / 50.0));
        }

        /**
         * <p>How long jobs wait in the queue before execution.
         * 0ms→1.0, 500ms→0.5, 2000ms→0.0.
         *
         * @return the job-wait health factor in [0,1], or NaN if the period holds
         *         fewer than three samples
         */
        private double scoreJobWait() {
            RateStat rs = _ctx.statManager().getRate("jobQueue.jobWait");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() < 3) return Double.NaN;
            double avg = rate.getAverageValue();
            if (avg <= 0) return 1.0;
            return clamp(1.0 - (avg / 2000.0));
        }

        /**
         * <p>Build success rate from 60-second event counts.
         * More responsive than SystemVersion's 10-minute window and
         * avoids NaN when that window hasn't accumulated events yet.
         * Requires 10+ total events (exploratory + client) for stability.
         * When firewalled, lower thresholds since inbound builds are rejected.
         *
         * @return the build-success health factor in [0,1], or NaN if fewer than 10
         *         build events landed in the period
         */
        private double scoreBuildSuccess() {
            double explS = getEventCount("tunnel.buildExploratorySuccess");
            double explR = getEventCount("tunnel.buildExploratoryReject");
            double explE = getEventCount("tunnel.buildExploratoryExpire");
            double clientS = getEventCount("tunnel.buildClientSuccess");
            double clientR = getEventCount("tunnel.buildClientReject");
            double clientE = getEventCount("tunnel.buildClientExpire");
            double total = explS + explR + explE + clientS + clientR + clientE;
            if (total < 10) {return Double.NaN;}
            double pct = (explS + clientS) * 100.0 / total;
            if (isFirewalled()) {
                // firewalled: 10%→0.0, 50%→1.0
                return clamp((pct - 10.0) / 40.0);
            }
            // normal: 30%→0.0, 80%→1.0
            return clamp((pct - 30.0) / 50.0);
        }

        /**
         * <p>Fraction of registered tunnel pools that are alive.
         * 1.0 = all alive, 0.0 = half or more dead.
         *
         * @return the pool-alive health factor in [0,1], or NaN when no tunnel pools
         *         are configured
         */
        private double scorePoolAlive() {
            TunnelManagerFacade mgr = _ctx.tunnelManager();
            List<TunnelPool> pools = new ArrayList<>();
            mgr.listPools(pools);
            if (pools.isEmpty()) return Double.NaN;
            int alive = 0;
            for (TunnelPool p : pools) {
                if (p.isAlive()) alive++;
            }
            // 0 alive → 0.0, 50% alive → 0.0, 100% alive → 1.0
            // Mapping: alive/total → (2*alive/total - 1)
            double pct = (double) alive / pools.size();
            return clamp(2.0 * pct - 1.0);
        }

        /**
         * <p>Fraction of alive pools meeting their target tunnel count.
         * 1.0 = all pools meet target, 0.0 = none do.
         * Linear ramp: 0%→0.0, 70%→1.0. Pools still building at startup
         * won't penalize until sufficient time has passed to meet targets.
         *
         * @return the pool-target health factor in [0,1], or NaN when no tunnel pools
         *         are configured
         */
        private double scorePoolDeficit() {
            TunnelManagerFacade mgr = _ctx.tunnelManager();
            List<TunnelPool> pools = new ArrayList<>();
            mgr.listPools(pools);
            if (pools.isEmpty()) return Double.NaN;
            int alive = 0;
            int met = 0;
            for (TunnelPool p : pools) {
                if (!p.isAlive()) continue;
                alive++;
                int target = p.getSettings().getTotalQuantity();
                // within 1 of target is acceptable (build in flight)
                if (p.getActiveTunnelCount() >= target - 1) met++;
            }
            if (alive == 0) return 0.0;
            double pct = (double) met / alive;
            // 0%→0.0, 70%→1.0
            return clamp(pct / 0.7);
        }

        /**
         * <p>True if any transport reports firewalled status.
         *
         * @return true if a transport is firewalled
         */
        private boolean isFirewalled() {
            CommSystemFacade.Status status = _ctx.commSystem().getStatus();
            return status == CommSystemFacade.Status.REJECT_UNSOLICITED
                || status.toString().contains("FIREWALLED");
        }

        /**
         * <p>Fetch the event count for a stat using the given period (ms).
         *
         * @param statName the statManager rate name to read
         * @param period the rate period in ms, e.g. {@code RateConstants.ONE_HOUR}
         * @return the event count in that period, 0 if the stat or rate has no data
         */
        private double getEventCount(String statName, long period) {
            RateStat rs = _ctx.statManager().getRate(statName);
            if (rs == null) return 0;
            Rate rate = rs.getRate(period);
            if (rate == null || rate.getLastEventCount() == 0) return 0;
            return rate.getLastEventCount();
        }

        /**
         * <p>Fetch the event count for a stat using the 60s period.
         *
         * @param statName the statManager rate name to read
         * @return the event count in the 60s period, 0 if the stat has no data
         */
        private double getEventCount(String statName) {
            return getEventCount(statName, STAT_PERIOD);
        }

        /**
         * <p>Return lifetime event count for a stat.
         * Use for low-frequency stats where 60s window is too narrow.
         *
         * @param statName the statManager rate name to read
         * @return the number of events recorded since the stat was created, 0 if the
         *         stat is unavailable
         */
        private double getLifetimeEventCount(String statName) {
            RateStat rs = _ctx.statManager().getRate(statName);
            if (rs == null) return 0;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null) return 0;
            return rate.getLifetimeEventCount();
        }

        /**
         * <p>Build storms: 0 concurrent = 1.0, linear decay to 0 at 100.
         * Startup bursts (30-50 concurrent) are normal; only penalize
         * sustained high concurrency.
         *
         * @return the build-storm health factor in [0,1], or NaN if the period holds
         *         fewer than five samples
         */
        private double scoreBuildStorms() {
            RateStat rs = _ctx.statManager().getRate("tunnel.concurrentBuilds");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() < 5) return Double.NaN;
            double avg = rate.getAverageValue();
            if (avg <= 0) return 1.0;
            // 0→1.0, 50→0.5, 100→0.0
            return clamp(1.0 - (avg / 100.0));
        }

        /**
         * <p>Transport send failure rate: failed sends vs total sends.
         * Uses event counts (each send = 1 event, each failure = 1 event).
         * Requires 500+ sends to skip noisy startup window.
         * &lt;1% = 1.0, &gt;10% = 0.0.
         *
         * @return the send-failure health factor in [0,1], or NaN if fewer than 500
         *         sends were recorded in the period
         */
        private double scoreSendFailure() {
            double failures = getEventCount("transport.sendMessageFailureLifetime");
            double sends = getEventCount("transport.sendMessageSize");
            if (sends < 500) return Double.NaN;
            double failRate = failures / sends;
            // 0%→1.0, 1%→1.0, 10%→0.0
            return clamp(1.0 - ((failRate - 0.01) / 0.09));
        }

        /**
         * <p>Message send latency: how long an outbound message waits in the
         * transport send queue ({@code transport.sendProcessingTime}).
         * ≤1s → 1.0, 4s → 0.5, ≥10s → 0.0.
         * <p>Anchored on what the router itself treats as normal versus
         * congested: {@code RouterThrottleImpl} documents ~25ms for NTCP and
         * ~1000ms for SSU as ordinary, since SSU includes ack time and can be
         * much more than RTT, and starts refusing participating tunnel requests once
         * the smoothed average passes {@code maxProcessingTime} — 2000ms, 3000ms
         * on slow systems.  {@code BuildExecutor} likewise backs builds off above
         * a 2000ms average.  The old mapping reached 0.0 at 5000ms, only 2.5×
         * the router's own congestion gate, so a plain SSU router sitting at its
         * documented average scored 0.5 and one with slow acks scored 0.0.
         *
         * @return the send-latency health factor in [0,1], or NaN if the period holds
         *         fewer than three samples
         */
        private double scoreLatency() {
            RateStat rs = _ctx.statManager().getRate("transport.sendProcessingTime");
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() < 3) return Double.NaN;
            double avg = rate.getAverageValue();
            if (avg <= 1000) return 1.0;
            if (avg <= 4000) return 1.0 - 0.5 * (avg - 1000) / 3000;
            return clamp(0.5 - 0.5 * (avg - 4000) / 6000);
        }

        /**
         * <p>Share of the fast or high-capacity tier that ghost exclusions may consume
         * before the factor starts to bite, and the share at which it bottoms out.
         */

        static final double GHOST_TIER_FREE = 0.10;
        /** <p>Share of the tier at which the ghost-exclusion factor bottoms out at 0.0. */
        static final double GHOST_TIER_ZERO = 0.25;

        /**
         * <p>Ghost exclusions as a fraction of the fast or high-capacity tier — the
         * pool tunnel builds actually draw from.  Up to
         * {@link #GHOST_TIER_FREE} of the tier excluded is free; the factor then
         * ramps to 0.0 at {@link #GHOST_TIER_ZERO}.
         * <p>Fraction, not absolute count: marks accrue routinely, a few per
         * minute against multi-minute cooldowns, expire on their own, and clear
         * the moment the peer answers, so any fixed count threshold fires on every
         * healthy router — which is what pinned the composite to 0%. Scaling by the
         * tier keeps a large router free while still catching the case that
         * matters, where exclusions consume enough of the preferred pool to starve
         * selection.
         * <p>Numerator and denominator must cover the same population: the count is
         * tier-matched, because dividing an all-tier ghost count by a tier size
         * would overstate whenever the tier is smaller than the ghost population.
         *
         * @return the ghost health factor in [0,1], or NaN if the tier is unknown
         */
        private double scoreGhostPeers() {
            TunnelManagerFacade mgr = _ctx.tunnelManager();
            if (mgr == null) return Double.NaN;
            GhostPeerManager ghostMgr = mgr.getGhostPeerManager();
            if (ghostMgr == null) return Double.NaN;
            int tier = _ctx.profileOrganizer().getFastOrHighCapCount();
            if (tier <= 0) return Double.NaN;
            double ratio = (double) ghostMgr.getFastOrHighCapGhostCount() / tier;
            if (ratio <= GHOST_TIER_FREE) return 1.0;
            return clamp(1.0 - (ratio - GHOST_TIER_FREE) / (GHOST_TIER_ZERO - GHOST_TIER_FREE));
        }

        /**
         * <p>Streaming health: multi-signal score combining connection success rate,
         * RTT at close, retransmission overhead, and inbound reset rate.
         * Connection success rate dominates for client-heavy routers.
         *
         * @return the weighted streaming health factor in [0,1], or NaN when no
         *         signal has enough events to score
         */
        private double scoreStreaming() {
            // 1. Connection success rate (40% weight) - outbound connect success vs failure
            double successEvents = getEventCount("stream.connectTime");
            double failEvents = getEventCount("stream.connectFailed");
            double totalEvents = successEvents + failEvents;
            double successRate = (totalEvents >= 3) ? successEvents / totalEvents : Double.NaN;

            // 2. RTT at connection close (30% weight) - quality of established connections
            double rttScore = Double.NaN;
            double rtt = getStatValue("stream.con.lifetimeRTT");
            if (!Double.isNaN(rtt)) {
                double conns = getLifetimeEventCount("stream.con.lifetimeMessagesSent");
                if (conns >= 3) {
                    // <1000ms→1.0, 3000ms→0.5, >5000ms→0.0
                    rttScore = clamp(1.0 - ((rtt - 1000) / 4000.0));
                }
            }

            // 3. Retransmission ratio (20% weight) - overhead on closed connections
            double rtxScore = Double.NaN;
            double rtx = getStatValue("stream.rtxRatio");
            if (!Double.isNaN(rtx)) {
                // <500→1.0, 10000→0.0
                rtxScore = clamp(1.0 - ((rtx - 500) / 9500.0));
            }

            // 4. Inbound reset rate (10% weight) - abnormal connection termination
            double resetScore = Double.NaN;
            double resets = getEventCount("stream.resetReceived");
            double connsReceived = getEventCount("stream.connectionReceived");
            if (connsReceived >= 3) {
                double resetRate = resets / connsReceived;
                // <5%→1.0, >50%→0.0
                resetScore = clamp(1.0 - ((resetRate - 0.05) / 0.45));
            }

            // Combine with fixed weights
            double weightedSum = 0;
            double totalWeight = 0;

            if (!Double.isNaN(successRate)) { weightedSum += successRate * 0.40; totalWeight += 0.40; }
            if (!Double.isNaN(rttScore)) { weightedSum += rttScore * 0.30; totalWeight += 0.30; }
            if (!Double.isNaN(rtxScore)) { weightedSum += rtxScore * 0.20; totalWeight += 0.20; }
            if (!Double.isNaN(resetScore)) { weightedSum += resetScore * 0.10; totalWeight += 0.10; }

            if (totalWeight <= 0) return Double.NaN;
            return weightedSum / totalWeight;
        }

        /**
         * <p>Limits a score to the valid range.
         *
         * @param v the raw score
         * @return the score, clamped to 0 to 1
         */
        private static double clamp(double v) {
            return Math.max(0.0, Math.min(1.0, v));
        }

        /**
         * <p>Compute per-subsystem health scores for the ring chart dashboard.
         * Each subsystem gets a score based on its most relevant stat(s).
         *
         * @return map of subsystem key → {score, ...detail}
         * @since 0.9.70+
         */
        Map<String, double[]> computeSubsystemScores() {
            Map<String, double[]> scores = new LinkedHashMap<String, double[]>();

            // Router: job lag + ready jobs + dropped jobs + queue depth
            double routerScore = Double.NaN;
            double jl = scoreJobLag();
            if (!Double.isNaN(jl)) routerScore = jl;
            double rj = scoreReadyJobs();
            if (!Double.isNaN(rj)) routerScore = Double.isNaN(routerScore) ? rj : Math.min(routerScore, rj);
            double dj = scoreDroppedJobs();
            if (!Double.isNaN(dj)) routerScore = Double.isNaN(routerScore) ? dj : Math.min(routerScore, dj);
            double jw = scoreJobWait();
            if (!Double.isNaN(jw)) routerScore = Double.isNaN(routerScore) ? jw : Math.min(routerScore, jw);
            scores.put(SUB_ROUTER, new double[] {
                Double.isNaN(routerScore) ? 1.0 : routerScore
            });

            // Tunnel: build success + pool health + deficit + build queue + ban hits
            double tunnelScore = Math.min(Math.min(scoreBuildSuccess(), scorePoolAlive()), scorePoolDeficit());
            double bq = scoreBuildQueue();
            if (!Double.isNaN(bq)) tunnelScore = Math.min(tunnelScore, bq);
            double bh = scoreBanHit();
            if (!Double.isNaN(bh)) tunnelScore = Math.min(tunnelScore, bh);
            scores.put(SUB_TUNNEL, new double[] {
                tunnelScore
            });

            // Transit: participating throttle reject ratio + utilization
            scores.put(SUB_TRANSIT, new double[] {
                scoreTransit()
            });

            // Transport: latency + send failure rate + send pool pressure + RTO
            double latency = scoreLatency();
            double sendFail = scoreSendFailure();
            double transportScore = Math.min(latency, sendFail);
            double sp = scoreSendPool();
            if (!Double.isNaN(sp)) transportScore = Math.min(transportScore, sp);
            double rto = scoreAvgRTO();
            if (!Double.isNaN(rto)) transportScore = Math.min(transportScore, rto);
            scores.put(SUB_TRANSPORT, new double[] {
                transportScore,
                latency,
                sendFail
            });

            // NetDB: lookup success rate + drops + flood throttle + ack time
            scores.put(SUB_NETDB, new double[] {
                scoreNetDbHealth()
            });

            // Streaming: multi-signal score (success rate + RTT + rtx + reset)
            double streamScore = scoreStreaming();
            scores.put(SUB_STREAMING, new double[] { streamScore });

            // I2CP: queue utilization + client drops
            scores.put(SUB_I2CP, new double[] {
                scoreI2cpHealth()
            });

            // Peers: fast/highCap counts + unreachable ratio + active ratio
            scores.put(SUB_PEER, new double[] {
                scorePeerHealth()
            });

            // Congestion: BW throttle + congestion events
            scores.put(SUB_CONGESTION, new double[] {
                scoreCongestion()
            });

            // Crypto: DH queue pressure
            scores.put(SUB_CRYPTO, new double[] {
                scoreCryptoPressure()
            });

            return scores;
        }

        /**
         * <p>Scores transit capacity against the tunnels offered.
         *
         * @return the score, 0 to 1
         */
        private double scoreTransit() {
            double accepts = getEventCount("tunnel.throttleParticipatingAccept");
            double rejects = getEventCount("tunnel.throttleParticipatingReject");
            double total = accepts + rejects;
            double rejectScore = 1.0;
            if (total >= 10) {
                double rejectRate = rejects / total;
                rejectScore = clamp(1.0 - (rejectRate / 0.6));
            }

            double bwQueue = getStatValue("bwLimiter.participatingBandwidthQueue");
            double bwScore = 1.0;
            if (!Double.isNaN(bwQueue) && bwQueue > 0) {
                bwScore = clamp(1.0 - (bwQueue / 200000.0));
            }

            double activePeers = getStatValue("router.activePeers");
            double transitUsed = getStatValue("tunnel.dispatchParticipant");
            double utilScore = 1.0;
            if (!Double.isNaN(activePeers) && !Double.isNaN(transitUsed)) {
                double ratio = transitUsed / Math.max(1, activePeers);
                utilScore = clamp(1.0 - (ratio / 80.0));
            }

            return Math.min(Math.min(rejectScore, bwScore), utilScore);
        }

        /**
         * <p>Scores the tunnel build handler queue depth.
         *
         * @return the score, 0 to 1
         */
        private double scoreBuildQueue() {
            double qs = getStatValue("tunnel.buildHandler.queueSize");
            if (Double.isNaN(qs) || qs <= 0) return Double.NaN;
            return clamp(1.0 - (qs / 200.0));
        }

        /**
         * <p>Scores how often peers are banned on contact.
         *
         * @return the score, 0 to 1
         */
        private double scoreBanHit() {
            double hits = getEventCount("tunnel.buildBanHit", STAT_PERIOD_LONG);
            if (hits <= 0) return Double.NaN;
            // Ban hits reflect active peer filtering (botnet defense), not failure.
            // 0→1.0, 500→0.5, 1000→0.0
            return clamp(1.0 - (hits / 1000.0));
        }

        /**
         * <p>Scores the UDP send pool saturation.
         *
         * @return the score, 0 to 1
         */
        private double scoreSendPool() {
            double util = getStatValue("ntcp.sendPool.utilization");
            if (Double.isNaN(util) || util <= 0) return Double.NaN;
            // 0%→1.0, 100%→0.33, 150%→0.0
            return clamp(1.0 - (util / 1.5));
        }

        /**
         * <p>Scores the average UDP retransmit timeout.
         *
         * @return the score, 0 to 1
         */
        private double scoreAvgRTO() {
            double rto = getStatValue("udp.avgRTO");
            if (Double.isNaN(rto) || rto <= 0) return Double.NaN;
            if (rto <= 1000) return 1.0;
            return clamp(1.0 - ((rto - 1000) / 9000.0));
        }

        /**
         * <p>Scores network database lookup success and speed.
         *
         * @return the score, 0 to 1
         */
        private double scoreNetDbHealth() {
            double known = getStatValue("router.knownPeers");
            double knownScore = !Double.isNaN(known) && known >= 0 ? clamp(known / 500.0) : Double.NaN;

            double drops = getEventCount("netDb.lookupsDropped");
            double dropScore = drops > 0 ? clamp(1.0 - (drops / 2000.0)) : Double.NaN;

            double flood = getEventCount("netDb.floodThrottled");
            double floodScore = flood > 0 ? clamp(1.0 - (flood / 500.0)) : Double.NaN;

            double ack = getStatValue("netDb.ackTime", STAT_PERIOD_LONG);
            double ackScore = !Double.isNaN(ack) && ack > 0 ? clamp(1.0 - (ack / 10000.0)) : Double.NaN;

            double best = Double.NaN;
            for (double s : new double[]{knownScore, dropScore, floodScore, ackScore}) {
                if (!Double.isNaN(s)) best = Double.isNaN(best) ? s : Math.min(best, s);
            }
            return best;
        }

        /**
         * <p>Scores I2CP client session health.
         *
         * @return the score, 0 to 1
         */
        private double scoreI2cpHealth() {
            double handlerDepth = getStatValue("i2ptunnel.serverHandler.queueDepth");
            double handlerScore = Double.NaN;
            if (!Double.isNaN(handlerDepth) && handlerDepth > 0) {
                handlerScore = clamp(1.0 - (handlerDepth / 500.0));
            }

            double dropped = getEventCount("client.sendDropped");
            double dropScore = Double.NaN;
            if (dropped > 0) {
                dropScore = clamp(1.0 - (dropped / 20.0));
            }

            double best = Double.NaN;
            for (double s : new double[]{handlerScore, dropScore}) {
                if (!Double.isNaN(s)) best = Double.isNaN(best) ? s : Math.min(best, s);
            }
            return Double.isNaN(best) ? 1.0 : best;
        }

        /**
         * <p>Scores peer connectivity and profile quality.
         *
         * @return the score, 0 to 1
         */
        private double scorePeerHealth() {
            double fast = getStatValue("peer.fastPeerCount");
            double highCap = getStatValue("peer.highCapPeerCount");
            if (Double.isNaN(fast) || Double.isNaN(highCap)) return Double.NaN;
            int minFast = ProfileOrganizer.getDefaultMinFastPeers();
            int minHighCap = ProfileOrganizer.getMinHighCapacityPeers();
            double fastScore = minFast > 0 ? clamp(fast / (double) minFast) : 1.0;
            double highCapScore = minHighCap > 0 ? clamp(highCap / (double) minHighCap) : 1.0;

            double unReach = getStatValue("router.unreachablePeers");
            double known = getStatValue("router.knownPeers");
            double reachScore = Double.NaN;
            if (!Double.isNaN(unReach) && !Double.isNaN(known) && known > 0) {
                double reachableRatio = Math.max(0.0, 1.0 - (unReach / known));
                reachScore = clamp(reachableRatio / 0.5);
            }

            double active = getStatValue("router.activePeers");
            double activeScore = Double.NaN;
            if (!Double.isNaN(active) && !Double.isNaN(known) && known > 0) {
                double activeRatio = active / known;
                activeScore = clamp(activeRatio / 0.3);
            }

            double best = Math.min(fastScore, highCapScore);
            if (!Double.isNaN(reachScore)) best = Math.min(best, reachScore);
            if (!Double.isNaN(activeScore)) best = Math.min(best, activeScore);
            return best;
        }

        /**
         * <p>Congestion: fraction of message send outcomes that triggered a
         * window-reduction (congestion) event.
         * <p>The denominator is {@code udp.sendConfirmTime}, which fires once per
         * ACKed message, so this is a true per-message congestion rate rather than
         * a per-packet count. {@code udp.congestionOccurred} fires per RTO-timeout
         * or fast-retransmit window reduction.
         * <p>Thresholds are calibrated for UDP/SSU over a lossy anonymizing overlay,
         * where normal AIMD keeps a busy router in the 5-15% band. A wired-TCP-style
         * 5% cap would flag healthy routers as congested.
         * &lt;=5% congestion &rarr; 1.0, 25% &rarr; 0.0.
         * <p>Requires at least 100 confirmed sends in the period for a stable ratio.
         *
         * @return the worst of the congestion, retransmit, expiry and inbound-drop
         *         health factors, each in [0,1]
         */
        private double scoreCongestion() {
            double congEvents = getEventCount("udp.congestionOccurred");
            double confirmedSends = getEventCount("udp.sendConfirmTime");
            double effectiveSends = Math.max(100, confirmedSends);
            double congRatio = Math.min(1.0, congEvents / (effectiveSends + congEvents));
            double congScore = clamp(1.0 - ((congRatio - 0.05) / 0.20));

            double retransEvents = getEventCount("udp.retransmitEvents");
            double retransRatio = Math.min(1.0, retransEvents / (effectiveSends + retransEvents));
            double retransScore = clamp(1.0 - ((retransRatio - 0.03) / 0.15));

            double expiredEvents = getEventCount("udp.sendExpired");
            double expiredRatio = Math.min(1.0, expiredEvents / (effectiveSends + expiredEvents));
            double expiredScore = clamp(1.0 - ((expiredRatio - 0.005) / 0.05));

            double drops = getEventCount("inNetPool.dropped");
            double dropsScore = clamp(1.0 - (drops / 50.0));

            return Math.min(Math.min(congScore, retransScore), Math.min(expiredScore, dropsScore));
        }

        /**
         * <p>Crypto: DH queue empty events vs used events.
         * Frequent empty queue = key generation bottleneck.
         * Only evaluates pools with actual activity; returns NaN when no crypto ops.
         *
         * @return the worst crypto-pool health factor in [0,1], or NaN when no pool
         *         did any work in the window
         */
        private double scoreCryptoPressure() {
            double bestScore = Double.NaN;
            // Score each pool independently using 10-minute window for stability.
            // The longer period smooths bursty empty rates and reflects sustained
            // pool health rather than momentary spikes.
            long p = STAT_PERIOD_LONG;
            double[][] pools = new double[][] {
                {getEventCount("crypto.EDHEmpty", p), getEventCount("crypto.EDHUsed", p)},
                {getEventCount("crypto.XDHEmpty", p), getEventCount("crypto.XDHUsed", p)},
                {getEventCount("crypto.MLKEMEmpty", p), getEventCount("crypto.MLKEMUsed", p)}
            };
            for (double[] pool : pools) {
                double empty = pool[0];
                double used = pool[1];
                if (used <= 0) continue;
                double poolScore = clamp(1.0 - ((empty / used) / 0.3));
                if (Double.isNaN(bestScore) || poolScore < bestScore) {
                    bestScore = poolScore;
                }
            }
            return bestScore;
        }

        /**
         * <p>Read a stat's average value using the given period (ms).
         * Returns NaN if stat unavailable.
         *
         * @param statName the statManager rate name to read
         * @param period the rate period in ms, e.g. {@code STAT_PERIOD_LONG}
         * @return the stat's average value over that period, NaN if unavailable
         */
        private double getStatValue(String statName, long period) {
            RateStat rs = _ctx.statManager().getRate(statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(period);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        /**
         * <p>Read a stat's average value using the 60s period.
         * Returns NaN if stat unavailable.
         *
         * @param statName the statManager rate name to read
         * @return the stat's average value over 60s, NaN if unavailable
         */
        private double getStatValue(String statName) {
            return getStatValue(statName, STAT_PERIOD);
        }
    }

    /**
     * <p>How far a raise justified only by what peers ask us to carry may take a
     * transit limit above the configured value.
     *
     * @see #peerDrivenCeiling(int, int)
     */
    private static final int PEER_RAISE_CEILING_FACTOR = 2;

    /**
     * <p>The highest value a peer-driven raise may reach on one of the transit
     * limits.
     * <p>
     * The throttle's accept, reject and drop counts are generated by the peers
     * being throttled, so "the throttle is rejecting most of what it is asked"
     * is evidence that peers want more transit, not evidence that we can give it
     * to them. Read as a reason to raise the allowance with no bound on it, that
     * is a ratchet a peer drives: ask for more, get rejected, the allowance
     * rises, ask for more again. The lab left one router with a per-peer
     * allowance about 3.3 times the shipped one this way. A raise justified by
     * our own headroom — builds succeeding with nothing queueing — is not
     * bounded by this, and neither is a param's range maximum.
     *
     * @param defaultValue the value the operator configured for this limit
     * @param hardMax the param's range maximum
     * @return the ceiling for a raise justified only by peer demand
     * @since 0.9.72+
     */
    static int peerDrivenCeiling(int defaultValue, int hardMax) {
        return Math.min(hardMax, defaultValue * PEER_RAISE_CEILING_FACTOR);
    }

    /**
     * <p>Whether the transit throttle is rejecting most of what it is asked to
     * accept — the peer-driven signal behind a raise.
     * <p>
     * The three counts are event counts, not averages, so they are read with
     * {@link BaseParam#getAdditionalEventCount}. A window with no throttle
     * activity at all is not a tight throttle.
     *
     * @param accept accepts in the window, NaN if the stat is unavailable
     * @param reject rejects in the window, NaN if the stat is unavailable
     * @param drop drops in the window, NaN if the stat is unavailable
     * @return true if under 30% of the throttle's decisions were accepts
     * @since 0.9.72+
     */
    static boolean transitThrottleIsTight(double accept, double reject, double drop) {
        if (Double.isNaN(accept) || Double.isNaN(reject) || Double.isNaN(drop)) return false;
        double total = accept + reject + drop;
        return total > 0 && accept / total < TIGHT_ACCEPT_RATIO;
    }

    /** <p>Accept ratio below which the transit throttle counts as tight. */
    private static final double TIGHT_ACCEPT_RATIO = 0.3;

    /**
     * <p>One tuning pass for a per-participant transit limit.
     * <p>
     * Stress is tested first and it wins. A router that is failing builds,
     * lagging its job queue or queueing transit bandwidth has nothing to give,
     * and the pass used to ask the peer-driven question first: a tight throttle
     * raised the allowance before stress was considered at all, so a flood of
     * transit requests raised the limit while the router was already overloaded.
     * A raise that rests only on the tight throttle is held to
     * {@link #peerDrivenCeiling(int, int)}; a raise resting on our own headroom
     * may go as far as the range maximum.
     *
     * @param current the limit as it stands
     * @param min range minimum, the floor a stressed router walks down to
     * @param max range maximum, reachable on our own headroom
     * @param step size of one move
     * @param peerCeiling ceiling for a raise resting only on peer demand
     * @param hasCapacity true if builds succeed with nothing queueing
     * @param stressed true if builds fail or CPU or bandwidth is queueing
     * @param tightThrottle true if the throttle is rejecting most requests
     * @return the value to move the limit to
     * @since 0.9.72+
     */
    static int transitThrottleTarget(int current, int min, int max, int step, int peerCeiling,
                                     boolean hasCapacity, boolean stressed, boolean tightThrottle) {
        if (stressed) return Math.max(min, current - step);
        if (tightThrottle) return Math.min(peerCeiling, current + step);
        if (hasCapacity) return Math.min(max, current + step);
        return current;
    }

    /**
     * <p>Shared tuning for the three per-participant transit limits in
     * {@link ParticipatingThrottler} — the minimum, the maximum and the target
     * percentage. All three are tuned from the same measurements and move
     * together, so they share the read and the decision, and each supplies only
     * the getter and setter for the limit it owns.
     *
     * @since 0.9.72+
     */
    private abstract static class ParticipatingThrottleParam extends BaseParam {

        /** <p>The build success rate all three limits are tuned against. */
        private static final String THROTTLE_STAT = "tunnel.buildSuccessRate";
        /** <p>Transit bandwidth queued, in bytes, that counts as pressure. */
        private static final double BW_QUEUE_PRESSURE = 50000;
        /** <p>Job queue lag, in ms, that counts as CPU pressure. */
        private static final double JOB_LAG_PRESSURE = 100;
        /** <p>Build success percentage above which there is capacity to spare. */
        private static final double CAPACITY_BUILD_SUCCESS = 90;
        /** <p>Build success percentage below which the router is stressed. */
        private static final double STRESS_BUILD_SUCCESS = 70;

        /**
         * <p>One of the three transit limits, tuned against the shared build-success
         * stat and filed under the transit section of the Tuner page.
         *
         * @param name the config key the limit is stored under
         * @param description the label shown on the Tuner page
         * @param min range minimum, in the unit the limit is measured in
         * @param max range maximum, in the unit the limit is measured in
         * @param step size of one move, in the unit the limit is measured in
         * @param ctx the router context
         */
        ParticipatingThrottleParam(String name, String description, int min, int max, int step,
                                   RouterContext ctx) {
            super(name, description, SUB_TRANSIT, min, max, step, THROTTLE_STAT, ctx);
        }

        /**
         * <p>A limit a peer drove up in autotune.config is not carried into the next
         * session: the throttle starts from the configured value and the
         * measurements raise it again if the transit load is really there.
         *
         * @return false, so the limit a previous session persisted is skipped and
         *         this one starts from the configured value
         * @since 0.9.72+
         */
        protected boolean restorePersistedValue() {
            return false;
        }

        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _ctx.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }

        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_ctx, "jobQueue.jobLag");
            // Note: throttleParticipating{Accept,Reject,Drop} are event-count stats
            //       (addRateData(..., 1)); use getAdditionalEventCount() for raw counts.
            double accept = getAdditionalEventCount(_ctx, "tunnel.throttleParticipatingAccept");
            double reject = getAdditionalEventCount(_ctx, "tunnel.throttleParticipatingReject");
            double drop = getAdditionalEventCount(_ctx, "tunnel.throttleParticipatingDrop");
            double bwQueue = getAdditionalStat(_ctx, "bwLimiter.participatingBandwidthQueue");
            boolean bwPressure = !Double.isNaN(bwQueue) && bwQueue > BW_QUEUE_PRESSURE;
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > JOB_LAG_PRESSURE;
            boolean hasCapacity = !Double.isNaN(observed) && observed > CAPACITY_BUILD_SUCCESS &&
                                  !cpuPressure && !bwPressure;
            boolean stressed = (!Double.isNaN(observed) && observed < STRESS_BUILD_SUCCESS) ||
                               cpuPressure || bwPressure;
            boolean tightThrottle = transitThrottleIsTight(accept, reject, drop);
            return transitThrottleTarget(current, _min, _max, _step,
                                         peerDrivenCeiling(_defaultValue, _max),
                                         hasCapacity, stressed, tightThrottle);
        }
    }

    /**
     * <p>Tunes the minimum per-participant transit tunnel limit in {@link ParticipatingThrottler}.
     * Raises when we have capacity (high build success, low CPU), lowers under stress.
     */
    private class ParticipatingThrottleMinParam extends ParticipatingThrottleParam {
        /** <p>Creates the parameter that floors the transit tunnel throttle, in tunnels. */
        ParticipatingThrottleMinParam() {
            super("i2p.tunnel.participatingThrottle.minLimit", "Transit throttle min (tunnels)",
                  20, 500, 4, _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setParticipatingMinLimit(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getParticipatingMinLimit(); }
    }

    /**
     * <p>Tunes the maximum per-participant transit tunnel limit in ParticipatingThrottler.
     */
    private class ParticipatingThrottleMaxParam extends ParticipatingThrottleParam {
        /** <p>Creates the parameter that caps the transit tunnel throttle, in tunnels. */
        ParticipatingThrottleMaxParam() {
            super("i2p.tunnel.participatingThrottle.maxLimit", "Transit throttle max (tunnels)",
                  50, 1000, 8, _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setParticipatingMaxLimit(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getParticipatingMaxLimit(); }
    }

    /**
     * <p>Tunes the percentage-based transit tunnel limit in ParticipatingThrottler.
     */
    private class ParticipatingThrottlePctParam extends ParticipatingThrottleParam {
        /** <p>Creates the parameter that tunes the transit throttle target in percent. */
        ParticipatingThrottlePctParam() {
            super("i2p.tunnel.participatingThrottle.percentLimit", "Transit throttle target (%)",
                  5, 100, 1, _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setParticipatingPctLimit(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getParticipatingPctLimit(); }
    }

    /**
     * <p>
     * Tunes the transit rejection threshold (%) — start rejecting at count/limit ratio this high.
     * Lower = more aggressive (reject earlier). Modulated by load score at runtime.
     */
    private class TransitRejectThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the transit rejection threshold in percent. */
        TransitRejectThresholdParam() {
            super("i2p.tunnel.participatingThrottle.rejectThreshold", "Transit reject threshold (%)",
                  SUB_TRANSIT, 30, 100, 2, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setRejectThreshold(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getRejectThreshold(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Fast recovery (< 15s): loosen threshold, accept more transit
            if (observed < 15_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            // Slow recovery (> 60s): tighten threshold, reject earlier
            if (observed > 60_000 && current > _min)
                return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>
     * Tunes the transit rejection steepness — 100=linear, 200=quadratic (faster ramp at high ratios).
     * Higher values escalate rejection probability more quickly past the threshold.
     */
    private class TransitRejectSteepnessParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the transit rejection curve steepness. */
        TransitRejectSteepnessParam() {
            super("i2p.tunnel.participatingThrottle.rejectSteepness", "Transit reject steepness",
                  SUB_TRANSIT, 100, 500, 10, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setRejectSteepness(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getRejectSteepness(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Slow recovery (> 60s): steepen so rejection ramps up faster and sheds load
            if (observed > 60_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            // Fast recovery (< 15s): soften toward linear, avoid over-rejecting
            if (observed < 15_000 && current > _min)
                return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes how much system load inflates the effective count/limit ratio.
     * 0 = no load sensitivity, 100 = 2x at full load, 300 = 4x at full load.
     */
    private class TransitLoadWeightParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that weights transit load in percent. */
        TransitLoadWeightParam() {
            super("i2p.tunnel.participatingThrottle.loadWeight", "Transit load weight (%)",
                  SUB_TRANSIT, 0, 300, 10, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { ParticipatingThrottler.setLoadWeight(value); }
        protected int getRuntimeValue() { return ParticipatingThrottler.getLoadWeight(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Fast recovery (< 15s): reduce load sensitivity
            if (observed < 15_000 && current > _min)
                return Math.max(_min, current - _step);
            // Slow recovery (> 60s): increase load sensitivity
            if (observed > 60_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            return current;
        }
    }

    /**
     * <p>Tunes the minimum per-peer request throttle limit.
     */
    private class RequestThrottleMinParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that floors the build request throttle in ms. */
        RequestThrottleMinParam() {
            super("i2p.tunnel.requestThrottle.minLimit", "Build request throttle min (ms)",
                  SUB_TRANSIT, 1, 100, 2, "tunnel.throttleParticipatingReject", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestMinLimit(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestMinLimit(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int maxTunnels = net.i2p.router.RouterThrottleImpl.getDefaultMaxTunnels();
            double utilization = (double) numTunnels / Math.max(1, maxTunnels);
            boolean lowUtilization = utilization < 0.3;
            boolean hasCapacity = lowUtilization && !cpuPressure;
            boolean rejecting = !Double.isNaN(observed) && observed > 0;
            if (hasCapacity) return Math.min(_max, current + _step * 2);
            if (rejecting || cpuPressure) return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes the maximum per-peer request throttle limit.
     */
    private class RequestThrottleMaxParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that caps the build request throttle in ms. */
        RequestThrottleMaxParam() {
            super("i2p.tunnel.requestThrottle.maxLimit", "Build request throttle max (ms)",
                  SUB_TRANSIT, 10, 1000, 8, "tunnel.throttleParticipatingReject", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestMaxLimit(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestMaxLimit(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int maxTunnels = net.i2p.router.RouterThrottleImpl.getDefaultMaxTunnels();
            double utilization = (double) numTunnels / Math.max(1, maxTunnels);
            boolean lowUtilization = utilization < 0.3;
            boolean hasCapacity = lowUtilization && !cpuPressure;
            boolean rejecting = !Double.isNaN(observed) && observed > 0;
            // Raise ceiling faster when underutilized
            if (hasCapacity) return Math.min(_max, current + _step * 2);
            if (rejecting || cpuPressure) return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes the percentage-based request throttle limit.
     * When utilization is low, raise faster to ensure limits keep pace
     * with the capacity factor in RequestThrottle.
     */
    private class RequestThrottlePctParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the build request throttle target in percent. */
        RequestThrottlePctParam() {
            super("i2p.tunnel.requestThrottle.percentLimit", "Build request throttle target (%)",
                  SUB_TRANSIT, 1, 100, 1, "tunnel.throttleParticipatingReject", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestPctLimit(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestPctLimit(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int maxTunnels = net.i2p.router.RouterThrottleImpl.getDefaultMaxTunnels();
            double utilization = (double) numTunnels / Math.max(1, maxTunnels);
            boolean lowUtilization = utilization < 0.3;
            boolean hasCapacity = lowUtilization && !cpuPressure;
            boolean rejecting = !Double.isNaN(observed) && observed > 0;
            if (hasCapacity) return Math.min(_max, current + _step * 2);
            if (rejecting || cpuPressure) return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes the 1-second burst detection threshold in {@link RequestThrottler}.
     * Higher = less sensitive (fewer false positives). Lower = more aggressive (more bans).
     * Relax when healthy, tighten under stress.
     */
    private class RequestThrottleBurstParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the one-second build request burst threshold. */
        RequestThrottleBurstParam() {
            super("i2p.tunnel.requestThrottle.burst1sThreshold", "Build request burst threshold",
                  SUB_TRANSIT, 5, 20, 1, "tunnel.throttleParticipatingReject", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestBurst1sThreshold(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestBurst1sThreshold(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            int numTunnels = _context.tunnelManager().getParticipatingCount();
            int maxTunnels = net.i2p.router.RouterThrottleImpl.getDefaultMaxTunnels();
            double utilization = (double) numTunnels / Math.max(1, maxTunnels);
            boolean lowUtilization = utilization < 0.3;
            boolean hasCapacity = lowUtilization && !cpuPressure;
            boolean rejecting = !Double.isNaN(observed) && observed > 0;
            if (hasCapacity) return Math.min(_max, current + _step * 2);
            if (rejecting || cpuPressure) return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes the request rejection threshold (%) — start rejecting requests at count/limit ratio
     * this high. Lower = more aggressive. Modulated by load score at runtime.
     */
    private class RequestRejectThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the build request rejection threshold in percent. */
        RequestRejectThresholdParam() {
            super("i2p.tunnel.requestThrottle.rejectThreshold", "Request reject threshold (%)",
                  SUB_TRANSIT, 30, 100, 2, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestRejectThreshold(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestRejectThreshold(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Fast recovery (< 15s): loosen threshold, send more build requests
            if (observed < 15_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            // Slow recovery (> 60s): tighten threshold, throttle build requests sooner
            if (observed > 60_000 && current > _min)
                return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes the request rejection steepness — 100=linear, 200=quadratic.
     * Higher values escalate rejection probability more quickly past the threshold.
     */
    private class RequestRejectSteepnessParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the request rejection curve steepness. */
        RequestRejectSteepnessParam() {
            super("i2p.tunnel.requestThrottle.rejectSteepness", "Request reject steepness",
                  SUB_TRANSIT, 100, 500, 10, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestRejectSteepness(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestRejectSteepness(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Slow recovery (> 60s): steepen so rejection ramps up faster and sheds load
            if (observed > 60_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            // Fast recovery (< 15s): soften toward linear, avoid over-rejecting
            if (observed < 15_000 && current > _min)
                return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes how much system load inflates the effective request count/limit ratio.
     * 0 = no load sensitivity, 100 = 2x at full load, 300 = 4x at full load.
     */
    private class RequestLoadWeightParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that weights request load in percent. */
        RequestLoadWeightParam() {
            super("i2p.tunnel.requestThrottle.loadWeight", "Request load weight (%)",
                  SUB_TRANSIT, 0, 300, 10, "jobQueue.loadRecoveryTime", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setRequestLoadWeight(value); }
        protected int getRuntimeValue() { return RequestThrottler.getRequestLoadWeight(); }
        protected double getObservedStat(RouterContext ctx) {
            return getAdditionalStatHourly(_context, "jobQueue.loadRecoveryTime");
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (Double.isNaN(observed)) return current;
            // Fast recovery (< 15s): reduce load sensitivity
            if (observed < 15_000 && current > _min)
                return Math.max(_min, current - _step);
            // Slow recovery (> 60s): increase load sensitivity
            if (observed > 60_000 && current < _max)
                return Math.min(_max, current + _step * 2);
            return current;
        }
    }

    /**
     * <p>Tunes the high-load job lag threshold in RequestThrottler.
     * Higher = more tolerant (only rejects under severe lag).
     * Lower = more sensitive (rejects sooner under moderate lag).
     * <p>Hysteresis dead-band: tighten (decrease threshold) when avg jobLag &gt; 200ms,
     * loosen (increase threshold) when avg jobLag &lt; 50ms.  The 150ms dead-band
     * between 50ms and 200ms prevents flip-flopping when lag oscillates near the
     * boundary — no action is taken inside the dead-band.
     *
     * @since 0.9.70+
     */
    private class RequestHighLoadLagParam extends BaseParam {
        /** <p>Creates the parameter that sets the high-load job lag threshold in ms. */
        RequestHighLoadLagParam() {
            super("i2p.tunnel.requestThrottle.highLoadLagMs", "High-load lag threshold (ms)",
                  SUB_TRANSIT, 200, 5000, 100, "jobQueue.jobLag", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setHighLoadLagMs(value); }
        protected int getRuntimeValue() { return RequestThrottler.getHighLoadLagMs(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        /**
         * <p>Target for the high-load lag threshold, tightened or loosened by lag hysteresis.
         * <p>observed &gt; 200ms → tighten (decrease threshold);
         * observed &lt; 50ms → loosen (increase threshold).  The 150ms
         * dead-band (50–200) prevents oscillation near the boundary.
         *
         * @param observed the 60s avg jobLag in ms
         * @return the target high-load lag threshold (ms)
         */
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            if (!Double.isNaN(observed) && observed > 200 && current > _min)
                return Math.max(_min, current - _step);
            if (!Double.isNaN(observed) && observed < 50 && current < _max)
                return Math.min(_max, current + _step);
            return current;
        }
    }

    /**
     * <p>Tunes the high-load CPU threshold in RequestThrottler.
     * <p>Intentionally static — the CPU threshold depends on core count and
     * hardware and is not load-reactive.  Autotuning is present for
     * UI consistency with other params.
     *
     * @since 0.9.70+
     */
    private class RequestHighLoadCpuParam extends BaseParam {
        /** <p>Creates the parameter that sets the high-load CPU threshold in percent. */
        RequestHighLoadCpuParam() {
            super("i2p.tunnel.requestThrottle.highLoadCpuPct", "High-load CPU threshold (%)",
                  SUB_TRANSIT, 50, 100, 1, "jobQueue.jobLag", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setHighLoadCpuPct(value); }
        protected int getRuntimeValue() { return RequestThrottler.getHighLoadCpuPct(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            // Hold steady — CPU threshold is system-dependent, not load-reactive
            return getRuntimeValue();
        }
    }

    /**
     * <p>Tunes the moderate-load job lag threshold in RequestThrottler.
     * Controls when low-share peers start being disconnected.
     * <p>Independently tunes based on observed jobLag, not derived from
     * {@link RequestThrottler#getHighLoadLagMs}, to avoid lockstep
     * oscillation with {@link RequestHighLoadLagParam}.  Uses the secondary
     * signal {@code jobQueue.readyJobs} to break coupling when both params
     * share the same primary lag signal.
     * <p>Hysteresis dead-band: tighten when avg jobLag &gt; 100ms OR
     * readyJobs &gt; 20; loosen when avg jobLag &lt; 30ms AND readyJobs &lt; 5.
     * The asymmetric dead-band (30–100ms primary) plus the queue-depth
     * cross-reference prevents correlated oscillation with the high-load
     * param (which uses a 50–200ms dead-band on the same primary signal).
     * <p>Ceiling invariant: always stays at least {@code _step} below
     * {@link RequestThrottler#getHighLoadLagMs} to maintain the
     * ordering moderate &lt; high.
     *
     * @since 0.9.70+
     */
    private class RequestModerateLoadLagParam extends BaseParam {
        /** <p>Creates the parameter that sets the moderate-load job lag threshold in ms. */
        RequestModerateLoadLagParam() {
            super("i2p.tunnel.requestThrottle.moderateLoadLagMs", "Moderate-load lag threshold (ms)",
                  SUB_TRANSIT, 100, 3000, 50, "jobQueue.jobLag", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setModerateLoadLagMs(value); }
        protected int getRuntimeValue() { return RequestThrottler.getModerateLoadLagMs(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        /**
         * <p>Target for the moderate-load lag threshold, decoupled from the high-load param.
         * <p>Uses independent thresholds on the primary signal (jobLag) and
         * a secondary signal (readyJobs) to decouple from the high-load param.
         * Tighten when lag &gt; 100ms or queue depth &gt; 20. Loosen only when
         * both are low (lag &lt; 30ms and readyJobs &lt; 5).
         *
         * @param observed the 60s avg jobLag in ms
         * @return the target moderate-load lag threshold (ms)
         */
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // Ceiling: moderate must always stay below high-load threshold
            int highLag = RequestThrottler.getHighLoadLagMs();
            int ceiling = Math.max(_min, highLag - _step);
            // Secondary signal: readyJobs (queue depth) breaks coupling with
            // RequestHighLoadLagParam — both share jobLag as primary, but
            // queue pressure provides an independent dimension.
            double readyJobs = getAdditionalStat(_ctx, "jobQueue.readyJobs");
            boolean queueHigh = !Double.isNaN(readyJobs) && readyJobs > 20;
            boolean queueLow = !Double.isNaN(readyJobs) && readyJobs < 5;
            // Tighten (decrease threshold = more aggressive) when lag or queue is high
            if ((!Double.isNaN(observed) && observed > 100 || queueHigh) && current > _min)
                return Math.max(_min, current - _step);
            // Loosen (increase threshold = less aggressive) only when both are low
            if ((!Double.isNaN(observed) && observed < 30) && queueLow && current < _max)
                return Math.min(ceiling, current + _step);
            return current;
        }
    }

    /**
     * <p>Tunes the moderate-load CPU threshold in RequestThrottler.
     *
     * @since 0.9.70+
     */
    private class RequestModerateLoadCpuParam extends BaseParam {
        /** <p>Creates the parameter that sets the moderate-load CPU threshold in percent. */
        RequestModerateLoadCpuParam() {
            super("i2p.tunnel.requestThrottle.moderateLoadCpuPct", "Moderate-load CPU threshold (%)",
                  SUB_TRANSIT, 40, 100, 1, "jobQueue.jobLag", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setModerateLoadCpuPct(value); }
        protected int getRuntimeValue() { return RequestThrottler.getModerateLoadCpuPct(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            return getRuntimeValue();
        }
    }

    /**
     * <p>Tunes how long moderate load must persist before disconnecting low-share peers.
     *
     * @since 0.9.70+
     */
    private class RequestSustainedModerateLoadParam extends BaseParam {
        /** <p>Creates the parameter that sets the sustained moderate-load window in ms. */
        RequestSustainedModerateLoadParam() {
            super("i2p.tunnel.requestThrottle.sustainedModerateLoadMs", "Sustained moderate-load window (ms)",
                  SUB_TRANSIT, 10_000, 300_000, 5000, "jobQueue.jobLag", _context);
        }
        protected void applyValue(int value) { RequestThrottler.setSustainedModerateLoadMs(value); }
        protected int getRuntimeValue() { return (int) RequestThrottler.getSustainedModerateLoadMs(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return rate.getAverageValue();
        }
        protected int computeTarget(double observed) {
            return getRuntimeValue();
        }
    }

    /**
     * <p>Floor for {@code PoolFailureThresholdParam} - the shipped default, and the
     * least tolerance a pool may be given before a run of failed builds parks it.
     *
     * @since 0.9.72+
     */
    static final int POOL_FAILURE_THRESHOLD_FLOOR = 5;

    /**
     * <p>Ceiling for {@code PoolFailureThresholdParam}.
     *
     * @since 0.9.72+
     */
    static final int POOL_FAILURE_THRESHOLD_CEILING = 20;

    /**
     * <p>Ceiling for {@code PoolBackoffMsParam} - one build round. Cooling a pool for
     * longer than it takes to dispatch a build, reach the first hop and get a
     * reply removes it from the race rather than protecting anything.
     *
     * @since 0.9.72+
     */
    static final int POOL_BACKOFF_CEILING_MS = 15_000;

    /**
     * <p>Pure decision: are the two halves of the pool recovery pair sitting at the
     * corner neither of them is meant to reach alone?
     * <p>{@code PoolFailureThresholdParam} lowers its count when builds look weak
     * and {@code PoolBackoffMsParam} lengthens the cool when builds look weak.
     * Each is reasonable read alone and ruinous read together: a pool that backs
     * off after five failures and is then cooled for a full build round is out of
     * the race for as long as a tolerant pool would have been, and neither ladder
     * has a reason to back off once it is there. Measured on a live router the
     * pair sat at exactly that corner - threshold 5 of 5-20, backoff 15,000ms of
     * 1,000-15,000 - with the build rate at 65.6% holding both, and the eepget
     * symptom was a run of attempts that transferred nothing between partial
     * transfers.
     * <p>"Long cool" is half the ceiling and up, because the ceiling is itself one
     * build round and half of it is already two passes of the 15s tuning cycle.
     *
     * @param threshold the consecutive-failure count in force
     * @param thresholdFloor the lowest count the threshold parameter allows
     * @param backoffMs the pool cool-off in force, ms
     * @param backoffCeilingMs the longest cool-off the backoff parameter allows, ms
     * @return true when the count is at its floor and the cool is at least half
     *         its ceiling
     * @since 0.9.72+
     */
    static boolean poolRecoveryPairAtCorner(int threshold, int thresholdFloor,
                                            long backoffMs, long backoffCeilingMs) {
        return threshold <= thresholdFloor + 1 && backoffMs >= backoffCeilingMs / 2;
    }

    /**
     * <p>Tunes the consecutive failure threshold for pool backoff.
     * Higher = more tolerant (pools keep building through failures).
     * Lower = more sensitive (backoff kicks in sooner).
     * <p>The floor is the shipped default, not below it. The ladder walks this
     * down whenever builds look weak, and on a live router it reached the old
     * floor of 3 while {@code PoolBackoffMsParam} sat at its ceiling of 30s -
     * three consecutive timeouts parked a client pool for half a minute, which
     * is what an eepget run showed as five attempts transferring nothing
     * between each partial transfer. A pool that cannot build is the one that
     * needs the tolerance, so lowering the threshold on weak builds punishes
     * exactly the pools it is meant to protect.
     */
    private class PoolFailureThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the pool failure count threshold. */
        PoolFailureThresholdParam() {
            super("tunnel.pool.failureThreshold", "Pool failure threshold (count)",
                  SUB_TUNNEL, POOL_FAILURE_THRESHOLD_FLOOR, POOL_FAILURE_THRESHOLD_CEILING, 1,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) { BuildExecutor.setPoolFailureThreshold(value); }
        protected int getRuntimeValue() { return BuildExecutor.getPoolFailureThreshold(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            // The corner first: with the cool already long, this ladder's own
            // rule - lower the count when builds are weak - is what keeps the
            // pool out of the race. Tolerance is the half that can move without
            // costing a build round, so the pair leaves the corner through here.
            if (poolRecoveryPairAtCorner(current, _min, BuildExecutor.getPoolBackoffMs(),
                                         POOL_BACKOFF_CEILING_MS))
                return Math.min(_max, current + 1);
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean healthy = buildsStrong(observed) && !cpuPressure;
            boolean failing = buildsWeak(observed);
            if (healthy) return Math.min(_max, current + 1);
            if (failing) return Math.max(_min, current - 1);
            return current;
        }
    }

    /**
     * <p>Tunes the pool backoff duration.
     * Shorter = faster recovery after failures. Longer = more cooling during storms.
     * <p>The ceiling is 15s, half the old one. A build round - dispatch, first
     * hop, reply - is measured in seconds here, so a pool parked for 30s skips
     * two rounds of builds it could have tried, and the ladder walked the value
     * to that ceiling on a live router while a weak build rate kept re-arming
     * it. Cooling longer than a build round does not cool anything: it removes
     * the pool from the race.
     */
    private class PoolBackoffMsParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the pool rebuild backoff in ms. */
        PoolBackoffMsParam() {
            super("tunnel.pool.backoffMs", "Pool rebuild backoff (ms)",
                  SUB_TUNNEL, 1000, POOL_BACKOFF_CEILING_MS, 2000,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) { BuildExecutor.setPoolBackoffMs(value); }
        protected int getRuntimeValue() { return (int) BuildExecutor.getPoolBackoffMs(); }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            double buildTimeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean healthy = buildsStrong(observed) && !cpuPressure;
            boolean failing = buildsBelowStrong(observed)
                              || (!Double.isNaN(buildTimeoutRate) && buildTimeoutRate > 20);
            // Under memory pressure, recover faster (shorter cooldown) so pools
            // stop holding rebuild resources they can't afford
            if (memPressure > 0.85)
                return Math.max(_min, current - 2000);
            if (healthy) return Math.max(_min, current - 2000);
            // The other half of the pair. A pool that gives up after almost no
            // failures is already as sensitive as its partner allows, so adding a
            // longer cool on top of that buys no cooling and is the corner the
            // threshold ladder exists to walk out of.
            boolean countIsSensitive =
                BuildExecutor.getPoolFailureThreshold() <= POOL_FAILURE_THRESHOLD_FLOOR + 1;
            if (failing && !countIsSensitive) return Math.min(_max, current + 2000);
            return current;
        }
    }

    /**
     * <p>Tunes the spare tunnel buffer above target for each pool.
     * Increases when build success is low or pools have deficit
     * (builds extra spares to prevent collapse). Decreases toward
     * zero when pools are healthy and at target (saves bandwidth).
     */
    private class TunnelTargetBufferParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the spare tunnel buffer per pool. */
        TunnelTargetBufferParam() {
            super("i2p.tunnel.targetBuffer", "Pool spare tunnel buffer",
                  SUB_TUNNEL, 2, 8, 1, "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setTunnelTargetBuffer(value);
        }
        protected int getRuntimeValue() {
            return BuildExecutor.getTunnelTargetBuffer(_context);
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double jobLag = getAdditionalStat(_context, "jobQueue.jobLag");
            double memPressure = getMemoryPressure();
            boolean cpuPressure = !Double.isNaN(jobLag) && jobLag > 100;
            boolean healthy = buildsStrong(observed) && !cpuPressure;
            boolean failing = buildsWeak(observed);
            // Spare tunnels cost memory; don't build a buffer when the heap is tight
            boolean memOk = memPressure < 0.75;

            // Check pool deficits: only count pools with ZERO active tunnels.
            // A pool with 1 of 2 active is cycling normally — the spare buffer
            // covers that.  Counting every `activeCount < target` pool drives the
            // buffer to max and inflates the target to wantedCount + 8, creating
            // 37+ concurrent builds for pools that need 2 tunnels.
            TunnelManagerFacade mgr = _context.tunnelManager();
            boolean anyDeficit = false;
            List<TunnelPool> pools = new ArrayList<>();
            mgr.listPools(pools);
            for (TunnelPool p : pools) {
                if (!p.isAlive()) continue;
                if (p.getActiveTunnelCount() == 0) {
                    anyDeficit = true;
                    break;
                }
            }

            // Demand and supply move together: while the builds are timing out,
            // extra demand deepens the loss instead of covering it.
            double timeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            int coherent = demandTimeoutTarget(current, _factoryDefault, _step, timeoutRate);
            if (coherent >= 0)
                return coherent;

            // Failing or deficit = increase buffer (more spares prevent collapse),
            // but only when memory allows it
            if ((failing || anyDeficit) && memOk)
                return Math.min(_max, current + 1);

            // Memory critical = drop any buffer immediately
            if (memPressure > 0.85)
                return Math.max(_min, current - 1);

            // Healthy and no deficit = decrease buffer toward 0
            if (healthy && !anyDeficit)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Tunes the untested tunnel cap multiplier for each pool.
     * Base cap is effectiveTarget * multiplier.
     * Increases when build success is low or tests are failing
     * (allows more untested accumulation during testing stalls).
     * Decreases toward default when healthy (prevents wasteful backlog).
     */
    private class UntestedMultiplierParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that multiplies the cap on untested tunnels. */
        UntestedMultiplierParam() {
            super("i2p.tunnel.untestedMultiplier", "Untested tunnel cap multiplier",
                  SUB_TUNNEL, 1, 8, 1, "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            untestedMultiplier = value;
        }
        protected int getRuntimeValue() {
            if (untestedMultiplier > 0)
                return untestedMultiplier;
            return _context.getProperty("i2p.tunnel.untestedMultiplier", 2);
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double memPressure = getMemoryPressure();
            double testFailed = getAdditionalStat(_context, "tunnel.testFailedTime");
            boolean testsFailing = !Double.isNaN(testFailed) && testFailed > 0;
            boolean healthy = buildsStrong(observed) && !testsFailing;
            boolean failing = buildsWeak(observed) || testsFailing;
            boolean memOk = memPressure < 0.75;

            // Check pool deficits
            TunnelManagerFacade mgr = _context.tunnelManager();
            boolean anyDeficit = false;
            List<TunnelPool> pools = new ArrayList<>();
            mgr.listPools(pools);
            for (TunnelPool p : pools) {
                if (!p.isAlive()) continue;
                int target = p.getSettings().getTotalQuantity();
                if (p.getActiveTunnelCount() < target) {
                    anyDeficit = true;
                    break;
                }
            }

            // Demand and supply move together: while the builds are timing out,
            // a larger untested backlog adds attempts that will not answer.
            double timeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            int coherent = demandTimeoutTarget(current, _factoryDefault, _step, timeoutRate);
            if (coherent >= 0)
                return coherent;

            // Failing or tests stuck or deficit = increase cap
            if ((failing || anyDeficit) && memOk)
                return Math.min(_max, current + 1);

            // Memory critical = tighten immediately
            if (memPressure > 0.85)
                return Math.max(_min, current - 1);

            // Healthy and no deficit = decrease toward default
            if (healthy && !anyDeficit)
                return Math.max(_min, current - 1);

            return current;
        }
    }

    /**
     * <p>Tunes the cooldown applied after repeated first-hop build failures.
     * A longer cooldown keeps a flaky peer out longer; a shorter one is more
     * forgiving of transient issues.
     */
    private class FirstHopFailureCooldownParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that tunes the first-hop failure cooldown. */
        FirstHopFailureCooldownParam() {
            super("tunnel.build.firstHopCooldown",
                    // Ceiling lowered from 600_000. A ten-minute skip on a first-hop
                    // failure parks a peer far longer than it takes to learn whether
                    // it recovered, and Hop1 -- the first *remote* hop -- is where
                    // builds most often go silent, so a long ceiling shrinks exactly
                    // the pool recovery depends on. 180s spans several build cycles:
                    // enough to avoid re-selecting a peer that is genuinely down,
                    // without stranding one that was merely busy.
                    "First-hop cooldown",
                    SUB_TUNNEL, 60_000, 180_000, 30_000,
                    "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setFirstHopFailureCooldownMs(value);
        }
        protected int getRuntimeValue() {
            return (int) BuildExecutor.getFirstHopFailureCooldownMs();
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double timeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            boolean timeoutsHigh = !Double.isNaN(timeoutRate) && timeoutRate > 25;
            boolean healthy = buildsUsable(observed);
            // Hysteresis: the walk must settle, not reverse every pass. Without this,
            // success hovering near the healthy bound makes the cooldown climb and fall
            // by one step alternately -- a limit cycle, not a convergence. Stay put
            // until the value is more than one step from where it started.
            if (Math.abs(current - _initialValue) <= _step)
                return current;
            if (timeoutsHigh && !healthy)
                return Math.min(_max, current + _step);
            if (healthy)
                return Math.max(_min, current - _step);
            return current;
        }
    }

    /**
     * <p>Tunes how many first-hop failures within the cooldown window are
     * required before a peer is skipped.  Higher values are more tolerant;
     * lower values skip peers after fewer failures.
     */
    private class FirstHopFailureThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the first-hop failure count threshold. */
        FirstHopFailureThresholdParam() {
            super("tunnel.build.firstHopThreshold",
                  "First-hop threshold",
                  SUB_TUNNEL, 1, 10, 1,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setFirstHopFailureThreshold(value);
        }
        protected int getRuntimeValue() {
            return BuildExecutor.getFirstHopFailureThreshold();
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double pacedOut = getAdditionalEventCount(_context, "tunnel.buildPacedOut");
            boolean manyPacedOut = !Double.isNaN(pacedOut) && pacedOut > 30;
            boolean healthy = buildsUsable(observed);
            if (manyPacedOut && !healthy)
                return Math.min(_max, current + 1);
            if (buildsUnusable(observed))
                return Math.max(_min, current - 1);
            return current;
        }
    }

    /**
     * <p>Tunes the stale-build pruning threshold percentage.  Builds whose
     * queue-wait has consumed this fraction of the adaptive timeout budget
     * are pruned before dispatch.  Higher values let older builds through
     * (more tolerant). Lower values prune sooner (more aggressive).
     */
    private class StaleBuildThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the age at which builds are pruned. */
        StaleBuildThresholdParam() {
            super("tunnel.build.staleThreshold",
                  "Stale build pruning threshold",
                  SUB_TUNNEL, 30, 80, 5,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setStaleBuildThresholdPct(value);
        }
        protected int getRuntimeValue() {
            return BuildExecutor.getStaleBuildThresholdPct();
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double stalePruned = getAdditionalEventCount(_context, "tunnel.buildStalePruned");
            boolean manyPruned = !Double.isNaN(stalePruned) && stalePruned > 20;
            boolean healthy = buildsUsable(observed);
            if (manyPruned && !healthy)
                return Math.min(_max, current + 5);
            if (healthy)
                return Math.max(_min, current - 5);
            return current;
        }
    }

    /**
     * <p>Tunes the timeout-rate threshold at which concurrent builds are
     * throttled.  Lower values throttle earlier (more conservative);
     * higher values allow more timeouts before throttling.
     */
    private class ConcurrencyThrottleThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the concurrency throttle threshold. */
        ConcurrencyThrottleThresholdParam() {
            super("tunnel.build.concurrencyThrottle",
                  "Concurrency throttle threshold",
                  SUB_TUNNEL, 15, 50, 5,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setConcurrencyThrottleThresholdPct(value);
        }
        protected int getRuntimeValue() {
            return BuildExecutor.getConcurrencyThrottleThresholdPct();
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        protected int computeTarget(double observed) {
            int current = getRuntimeValue();
            double timeoutRate = getAdditionalStatClosedWindow(_context, "tunnel.buildTimeoutRate");
            boolean timeoutsHigh = !Double.isNaN(timeoutRate) && timeoutRate > 35;
            boolean healthy = buildsUsable(observed);
            if (timeoutsHigh && !healthy)
                return Math.max(_min, current - 5);
            if (healthy)
                return Math.min(_max, current + 5);
            return current;
        }
    }

    /**
     * <p>Tunes the timeout-rate threshold at which the concurrent-build ceiling climbs
     * back, and with it the point at which a dispatch pass drains its queued builds
     * instead of rationing them.
     * <p>Its sibling {@link ConcurrencyThrottleThresholdParam} has Tuned the other
     * edge of the same band since 0.9.71; this one was fixed at 15%, so the band was
     * 35 points wide and only one edge could move. Measured over 8h45m the throttle
     * edge sat pinned at its 50% maximum while the fixed edge held the per-iteration
     * cap at 8.0 against 248.7 starved builds a pass.
     */
    private class ConcurrencyRestoreThresholdParam extends ConditionDrivenParam {
        /** <p>Creates the parameter that sets the concurrency restore threshold. */
        ConcurrencyRestoreThresholdParam() {
            super("tunnel.build.concurrencyRestore",
                  "Concurrency restore threshold",
                  SUB_TUNNEL, 5, 45, 5,
                  "tunnel.buildSuccessRate", _context);
        }
        protected void applyValue(int value) {
            BuildExecutor.setConcurrencyRestoreThresholdPct(value);
        }
        protected int getRuntimeValue() {
            return BuildExecutor.getConcurrencyRestoreThresholdPct();
        }
        protected double getObservedStat(RouterContext ctx) {
            RateStat rs = _context.statManager().getRate(_statName);
            if (rs == null) return Double.NaN;
            Rate rate = rs.getRate(STAT_PERIOD);
            if (rate == null || rate.getLastEventCount() == 0) return Double.NaN;
            return buildSuccessFraction(rate.getAverageValue());
        }
        /**
         * <p>Reads the timeout rate over the tuning window rather than the hour bucket:
         * {@link #getAdditionalStatHourly} reports NaN whenever the current clock-hour
         * bucket holds no events, which for a build signal means the first bucket after
         * every restart and every hour boundary.
         */
        protected int computeTarget(double observed) {
            double timeoutRate = getAdditionalStat(_context, "tunnel.buildTimeoutRate");
            double starved = getAdditionalStat(_context, "tunnel.buildPassStarvedBuilds");
            return restoreThresholdTarget(getRuntimeValue(),
                                          BuildExecutor.getConcurrencyThrottleThresholdPct(),
                                          timeoutRate,
                                          !Double.isNaN(starved) && starved > 0,
                                          _min, _max);
        }
    }
}
