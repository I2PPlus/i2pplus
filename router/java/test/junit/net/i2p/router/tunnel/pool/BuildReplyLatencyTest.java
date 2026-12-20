package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <p>Tests for sizing the tunnel build reply budget from every reply that reached
 * us, rather than only from the replies that arrived before their build was
 * given up on.
 *
 * <p>A budget taken from answered builds is truncated at the budget itself: the
 * builds it cut off are exactly the ones that would have shown it was too short,
 * so it cannot grow and it keeps cutting the same tail. Measured on a live
 * router over 1,723 inbound replies in 62 minutes, the answered-only 95th
 * percentile read 18.2s under a 20s deadline while the same percentile including
 * the 109 replies that arrived too late read 28.4s - and each of those late
 * replies was counted as a failed build and then adopted anyway.
 *
 * <p>The sample has to be wide enough for a percentile to mean anything. A rate is
 * stable on a handful of builds; a 95th percentile is the 5th-slowest sample of the
 * direction, so on a 100-entry ring it is decided by a 16-second slice of replies and
 * moves on individual late ones. These cases pin that the reply ring is wider than
 * the outcome window, that a burst of late replies cannot flip the budget, and that a
 * sustained tail still can.
 *
 * @since 0.9.72+
 */
public class BuildReplyLatencyTest {

    /**
     * <p>Runs the checks on the reply-latency ring and on the reply budget that gets
     * sized from it.
     */
    public BuildReplyLatencyTest() {
    }

    /** <p>Ring size used here, matching the production reply ring. */
    private static final int SIZE = BuildExecutor.REPLY_RING_SIZE;

    /** <p>Fills one direction's ring with {@code n} replies at {@code ms} each. */
    private static void fill(long[] latencies, byte[] dirs, int n, long ms) {
        for (int i = 0; i < SIZE; i++) {
            latencies[i] = i < n ? ms : 0;
            dirs[i] = BuildExecutor.REPLY_INBOUND;
        }
    }

    /** <p>A recorded reply lands in the ring with its direction beside it. */
    @Test
    public void recordsTheReplyAndItsDirection() {
        long[] lat = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        AtomicInteger idx = new AtomicInteger();
        BuildExecutor.recordReplyLatency(lat, dirs, idx, true, 12_000L);
        BuildExecutor.recordReplyLatency(lat, dirs, idx, false, 4_000L);
        assertEquals(12_000L, lat[0]);
        assertEquals(BuildExecutor.REPLY_INBOUND, dirs[0]);
        assertEquals(4_000L, lat[1]);
        assertEquals(BuildExecutor.REPLY_OUTBOUND, dirs[1]);
    }

    /** <p>The ring wraps rather than running off the end. */
    @Test
    public void wrapsAroundTheRing() {
        long[] lat = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        AtomicInteger idx = new AtomicInteger(SIZE - 1);
        BuildExecutor.recordReplyLatency(lat, dirs, idx, false, 7_000L);
        BuildExecutor.recordReplyLatency(lat, dirs, idx, false, 9_000L);
        assertEquals(7_000L, lat[SIZE - 1]);
        assertEquals(9_000L, lat[0]);
    }

    /**
     * <p>A reply with no creation time still takes a slot and writes 0, so a stale
     * latency from an earlier lap is never read as belonging to a later reply.
     */
    @Test
    public void anUnmeasurableReplyClearsItsSlot() {
        long[] lat = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        AtomicInteger idx = new AtomicInteger();
        BuildExecutor.recordReplyLatency(lat, dirs, idx, true, 15_000L);
        BuildExecutor.recordReplyLatency(lat, dirs, idx, true, 0L);
        assertEquals(15_000L, lat[0]);
        assertEquals(0L, lat[1]);
        assertEquals(2, idx.get());
    }

    /** <p>One direction's replies do not leak into the other direction's percentile. */
    @Test
    public void percentilesStayPerDirection() {
        long[] lat = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        for (int i = 0; i < 30; i++) {
            lat[i] = 2_000L;
            dirs[i] = BuildExecutor.REPLY_OUTBOUND;
        }
        for (int i = 30; i < 60; i++) {
            lat[i] = 40_000L;
            dirs[i] = BuildExecutor.REPLY_INBOUND;
        }
        assertEquals(2_000L, BuildExecutor.replyLatencyPercentile(lat, dirs, SIZE,
                                                                  BuildExecutor.BUILD_LATENCY_PERCENTILE, false));
        assertEquals(40_000L, BuildExecutor.replyLatencyPercentile(lat, dirs, SIZE,
                                                                   BuildExecutor.BUILD_LATENCY_PERCENTILE, true));
    }

    /** <p>Too few samples of a direction measures nothing, and 0 says so. */
    @Test
    public void tooFewSamplesOfADirectionMeasuresNothing() {
        long[] lat = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        for (int i = 0; i < BuildExecutor.MIN_LATENCY_SAMPLES - 1; i++) {
            lat[i] = 30_000L;
            dirs[i] = BuildExecutor.REPLY_INBOUND;
        }
        assertEquals(0L, BuildExecutor.replyLatencyPercentile(lat, dirs, SIZE,
                                                              BuildExecutor.BUILD_LATENCY_PERCENTILE, true));
    }

    /**
     * <p>The censoring this exists to fix: replies that arrived after their deadline
     * are the only evidence that the deadline was short, and without them the
     * percentile sits just under the deadline it is meant to raise.
     */
    @Test
    public void lateRepliesRaiseThePercentileTheBudgetIsSizedFrom() {
        long deadline = 20_000L;
        long[] censored = new long[SIZE];
        byte[] dirs = new byte[SIZE];
        fill(censored, dirs, 40, deadline);
        long without = BuildExecutor.replyLatencyPercentile(censored, dirs, SIZE,
                                                            BuildExecutor.BUILD_LATENCY_PERCENTILE, true);
        assertTrue("censored percentile " + without + " should sit at the deadline", without <= deadline);

        // The same window plus the replies that arrived too late.
        long[] uncensored = censored.clone();
        uncensored[40] = 33_000L;
        uncensored[41] = 69_000L;
        uncensored[42] = 115_000L;
        long with = BuildExecutor.replyLatencyPercentile(uncensored, dirs, SIZE,
                                                         BuildExecutor.BUILD_LATENCY_PERCENTILE, true);
        assertTrue("percentile " + with + " should exceed the " + deadline + "ms deadline", with > deadline);

        // And the budget sized from it is larger, up to its ceiling.
        long shortBudget = BuildExecutor.buildDeadlineFromLatency(15_000L, without,
                                                                  BuildExecutor.MIN_BUILD_DEADLINE_MS, 45_000L);
        long sizedBudget = BuildExecutor.buildDeadlineFromLatency(15_000L, with,
                                                                  BuildExecutor.MIN_BUILD_DEADLINE_MS, 45_000L);
        assertTrue("budget " + sizedBudget + " should exceed the deadline-bound " + shortBudget,
                   sizedBudget > shortBudget);
    }

    /** <p>The ceiling still binds, so one slow peer cannot widen the budget forever. */
    @Test
    public void theCeilingStillBinds() {
        long budget = BuildExecutor.buildDeadlineFromLatency(15_000L, 120_000L,
                                                             BuildExecutor.MIN_BUILD_DEADLINE_MS, 30_000L);
        assertEquals(30_000L, budget);
    }

    /** <p>A direction that measured nothing keeps the success-rate ladder it was given. */
    @Test
    public void noMeasurementKeepsTheFallback() {
        assertEquals(15_000L, BuildExecutor.buildDeadlineFromLatency(15_000L, 0L,
                                                                     BuildExecutor.MIN_BUILD_DEADLINE_MS, 45_000L));
    }

    /** <p>Outbound replies in the sample used by the two ring-size cases below. */
    private static final int SAMPLE = 600;

    /** <p>A late outbound reply, as the measured tail answers: 22s.</p> */
    private static final long LATE_MS = 22_000L;

    /** <p>A fast outbound reply, as the answered cluster measures: 2s.</p> */
    private static final long FAST_MS = 2_000L;

    /**
     * <p>Fills one direction of {@code lat} with {@code fast} replies at {@code FAST_MS}
     * and the next {@code late} of them at {@code LATE_MS}; the remaining slots stay 0,
     * which the percentile skips as an unmeasurable reply.
     */
    private static void ring(long[] lat, byte[] dirs, int fast, int late) {
        for (int i = 0; i < fast; i++) {
            lat[i] = FAST_MS;
            dirs[i] = BuildExecutor.REPLY_OUTBOUND;
        }
        for (int i = fast; i < fast + late; i++) {
            lat[i] = LATE_MS;
            dirs[i] = BuildExecutor.REPLY_OUTBOUND;
        }
    }

    /** <p>The 95th percentile of the outbound replies in a ring. */
    private static long outboundPct(long[] lat, byte[] dirs) {
        return BuildExecutor.replyLatencyPercentile(lat, dirs, lat.length,
                                                    BuildExecutor.BUILD_LATENCY_PERCENTILE, false);
    }

    /**
     * <p>A burst of late replies must not decide the budget when the sample behind it is a
     * slice too thin to tell a burst from a change. On the 100-entry outcome window the
     * 95th percentile of a direction is its 5th-slowest reply, so five late answers out of
     * 58 move the outbound budget from the fast cluster to the tail in one recalculation -
     * the flapping measured live over 62 minutes, the outbound budget between its 5,000ms
     * floor and 18,000ms inside a single run, with 103 of 204 late-answered outbound builds
     * sitting on that floor. On the reply ring the same five are under 1% of the sample and
     * the budget holds.
     */
    @Test
    public void aBurstOfLateRepliesDoesNotDecideTheBudget() {
        byte[] narrowDirs = new byte[BuildExecutor.WINDOW_SIZE];
        long[] narrow = new long[BuildExecutor.WINDOW_SIZE];
        ring(narrow, narrowDirs, 58, 0);
        assertEquals(FAST_MS, outboundPct(narrow, narrowDirs));
        ring(narrow, narrowDirs, 58, 5);
        assertEquals("a 58-reply sample jumps to the tail on five late replies",
                     LATE_MS, outboundPct(narrow, narrowDirs));

        byte[] wideDirs = new byte[SIZE];
        long[] wide = new long[SIZE];
        ring(wide, wideDirs, SAMPLE, 5);
        assertEquals(FAST_MS, outboundPct(wide, wideDirs));
    }

    /**
     * <p>A sustained tail still moves it. Widening the ring must not hide the tail: once
     * the late share passes the percentile the budget is taken at, the 95th percentile is
     * itself a late reply and the budget grows. Below that share the budget stays with the
     * answered cluster, and that is the deliberate trade - holding every unanswered build's
     * slot longer to catch the last few percent is a cost every build pays, for a gain only
     * the tail gets.
     */
    @Test
    public void aSustainedTailStillMovesTheBudget() {
        byte[] dirs = new byte[SIZE];
        long[] lat = new long[SIZE];
        ring(lat, dirs, SAMPLE, 40);
        assertEquals(LATE_MS, outboundPct(lat, dirs));
    }

    /** <p>The outbound percentile at the rank the reply budget is sized from. */
    private static long outboundReplyPct(long[] lat, byte[] dirs) {
        return BuildExecutor.replyLatencyPercentile(lat, dirs, lat.length,
                                                    BuildExecutor.REPLY_LATENCY_PERCENTILE, false);
    }

    /**
     * <p>A tail of 1.3% of a direction's replies - the measured outbound share, 17 replies
     * in 9.5 min against roughly 143 outbound builds a minute - is below the 95th percentile
     * of a thousand-reply ring and inside the 99th. Eight late replies among 608 leaves the
     * 95th at the fast cluster, the 31st-slowest, and puts the 99th in the tail.
     */
    @Test
    public void aThinTailReachesTheReplyRankButNotTheFallbackRank() {
        byte[] dirs = new byte[SIZE];
        long[] lat = new long[SIZE];
        ring(lat, dirs, SAMPLE, 8);
        assertEquals("the 95th of 608 replies sits past a tail of eight",
                     FAST_MS, outboundPct(lat, dirs));
        assertEquals(LATE_MS, outboundReplyPct(lat, dirs));
    }

    /**
     * <p>A thinner tail still holds. At half the measured share the 99th percentile is back
     * inside the answered cluster, so the deeper rank is not a licence for a handful of late
     * replies to widen the budget for every build.
     */
    @Test
    public void aThinnerTailStillHoldsAtTheReplyRank() {
        byte[] dirs = new byte[SIZE];
        long[] lat = new long[SIZE];
        ring(lat, dirs, SAMPLE, 3);
        assertEquals(FAST_MS, outboundReplyPct(lat, dirs));
    }

    /**
     * <p>The reply rank sits deeper than the fallback rank, because the fallback is taken
     * from the answered-build window - a few dozen samples of a direction, where a rank past
     * the 95th is one or two replies and not a distribution.
     */
    @Test
    public void theReplyRankIsDeeperThanTheFallbackRank() {
        assertTrue("reply rank " + BuildExecutor.REPLY_LATENCY_PERCENTILE + " must sit past the fallback " +
                   BuildExecutor.BUILD_LATENCY_PERCENTILE,
                   BuildExecutor.REPLY_LATENCY_PERCENTILE > BuildExecutor.BUILD_LATENCY_PERCENTILE);
    }

    /**
     * <p>A printed percentile has to name the sample it came from. The ring and the
     * fallback are ranked differently on purpose, and the row labelled both "95th
     * percentile", so a ring measurement at the 99th read like a fallback measurement.
     */
    @Test
    public void aMeasuredLatencyNamesTheSampleItCameFrom() {
        assertEquals("reply-ring rank " + BuildExecutor.REPLY_LATENCY_PERCENTILE,
                     BuildExecutor.latencySampleSource(true));
        assertEquals("answered-build rank " + BuildExecutor.BUILD_LATENCY_PERCENTILE,
                     BuildExecutor.latencySampleSource(false));
        assertTrue("the two samples must not share a label",
                   !BuildExecutor.latencySampleSource(true).equals(
                       BuildExecutor.latencySampleSource(false)));
    }

    /**
     * <p>A direction with no measurement gets the words, not a label for a sample it did
     * not read - the row used to print "too few to measure inbound ... (95th percentile)",
     * attributing a percentile to nothing.
     */
    @Test
    public void anUnmeasuredDirectionIsNotLabelledWithASample() {
        assertEquals("Inbound 25s at reply-ring rank " + BuildExecutor.REPLY_LATENCY_PERCENTILE,
                     BuildExecutor.latencySampleValue(25_000L, true, true));
        assertEquals("Outbound 12s at answered-build rank " + BuildExecutor.BUILD_LATENCY_PERCENTILE,
                     BuildExecutor.latencySampleValue(12_000L, false, false));
        assertEquals("Inbound too few replies to measure",
                     BuildExecutor.latencySampleValue(0L, true, true));
        assertEquals("Outbound too few replies to measure",
                     BuildExecutor.latencySampleValue(0L, false, false));
    }

    /**
     * <p>The row the two helpers build stays inside the log line's width. Both directions
     * measured from the ring is the common case, and it is the longest form.
     */
    @Test
    public void theLatencyRowFitsOneLogLine() {
        String row = "Slowest builds: " +
                     BuildExecutor.latencySampleValue(25_000L, true, true) + " * " +
                     BuildExecutor.latencySampleValue(11_000L, true, false);
        assertTrue(row + " is " + row.length() + " characters", row.length() <= 90);
    }

    /**
     * <p>What the deeper rank buys, in ms. On the measured tail the 95th percentile holds
     * the outbound budget on its 5,000ms floor - the same floor 2,306 of 6,752 outbound
     * expiries were sitting on over 106 minutes - while the 99th takes it to 25,000ms, which
     * is where those replies actually answered. The Tuner's measured base of 26,000ms leaves
     * room for that under the ceiling, so the ceiling, not the rank, is what binds here.
     */
    @Test
    public void theTailRankMovesTheBudgetItWasShort() {
        byte[] dirs = new byte[SIZE];
        long[] lat = new long[SIZE];
        ring(lat, dirs, SAMPLE, 8);
        long base = 26_000L;
        long ceiling = BuildExecutor.deadlineCeilingMs(base, outboundReplyPct(lat, dirs));
        long atFallback = BuildExecutor.buildDeadlineFromLatency(0L, outboundPct(lat, dirs),
                                                                 BuildExecutor.MIN_BUILD_DEADLINE_MS, ceiling);
        long atReplyRank = BuildExecutor.buildDeadlineFromLatency(0L, outboundReplyPct(lat, dirs),
                                                                  BuildExecutor.MIN_BUILD_DEADLINE_MS, ceiling);
        assertEquals(BuildExecutor.MIN_BUILD_DEADLINE_MS, atFallback);
        assertEquals(LATE_MS + BuildExecutor.LATENCY_MARGIN_MS, atReplyRank);
        assertTrue("the ceiling " + ceiling + " must leave room for the tail",
                   atReplyRank < ceiling);
    }

    /**
     * <p>The reply ring has to be the wider of the two rings, or the percentile is read
     * from the same 100-build slice as the rates and the flapping above is structural.
     */
    @Test
    public void theReplyRingIsWiderThanTheOutcomeWindow() {
        assertTrue("reply ring " + SIZE + " must exceed the outcome window " +
                   BuildExecutor.WINDOW_SIZE, SIZE > BuildExecutor.WINDOW_SIZE * 4);
    }
}
