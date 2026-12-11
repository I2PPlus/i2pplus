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
 * @since 0.9.72+
 */
public class BuildReplyLatencyTest {

    /**
     * <p>Runs the checks on the reply-latency ring and on the reply budget that gets
     * sized from it.
     */
    public BuildReplyLatencyTest() {
    }

    /** <p>Ring size used here, matching the production ring. */
    private static final int SIZE = BuildExecutor.WINDOW_SIZE;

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
}
