package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.tunnel.pool.BuildExecutor.Result;

/**
 * <p>Tests for sizing the tunnel build reply budget from what successful builds
 * actually took, rather than from the Tuner's base alone.
 *
 * <p>The budget decides how long an unanswered build holds a build slot, so both
 * directions matter: too short and honest builds are cut off and rebuilt, too long
 * and a peer that is never going to answer holds a slot that a working peer could
 * have used. Measured on a live router, 93% of successful client builds finished
 * inside 5s while 1,903 builds timed out and only 76 of those were ever answered,
 * so the budget was holding slots for peers that were not going to reply. These
 * tests pin the measurement path and the bounds around it.
 *
 * @since 0.9.72+
 */
public class BuildLatencyDeadlineTest {

    /**
     * <p>Runs the checks on the latency percentile taken from the build ring and on
     * the bounds that turn it into a reply budget.
     */
    public BuildLatencyDeadlineTest() {
    }

    /** <p>Ring big enough for the sample counts used here, matching the production size. */
    private static final int SIZE = BuildExecutor.WINDOW_SIZE;

    /**
     * <p>Fills both rings with {@code n} successes at {@code ms} each and the rest of
     * the ring with timeouts carrying a stale latency, which is what a slot looks
     * like after the ring laps.
     *
     * @param latencies the latency ring to fill
     * @param results the packed result ring to fill
     * @param successes how many leading entries are successes
     * @param ms the latency recorded for each success
     */
    private static void fill(long[] latencies, byte[] results, int successes, long ms) {
        for (int i = 0; i < SIZE; i++) {
            if (i < successes) {
                results[i] = BuildExecutor.windowEntry(Result.SUCCESS, false, false);
                latencies[i] = ms;
            } else {
                results[i] = BuildExecutor.windowEntry(Result.TIMEOUT, false, false);
                latencies[i] = 90_000L;
            }
        }
    }

    /**
     * <p>Below {@link BuildExecutor#MIN_LATENCY_SAMPLES} the ring measures nothing and
     * the caller keeps the budget it had. A router that has built six tunnels must
     * not move its whole build behaviour on six samples.
     */
    @Test
    public void testTooFewSamplesMeasuresNothing() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        fill(lat, res, BuildExecutor.MIN_LATENCY_SAMPLES - 1, 4000L);
        assertEquals(0, BuildExecutor.latencyPercentile(lat, res, SIZE,
                                                        BuildExecutor.BUILD_LATENCY_PERCENTILE,
                                                        null));
    }

    /**
     * <p>The percentile takes the next rank up rather than interpolating between
     * samples: of 21 samples the 95th percentile is the 20th, not the 19th, so a
     * small sample is never read as more optimistic than the builds in it.
     */
    @Test
    public void testPercentileTakesTheNextRankUp() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        for (int i = 0; i < BuildExecutor.MIN_LATENCY_SAMPLES + 1; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, false, false);
            lat[i] = (i + 1) * 100L;
        }
        for (int i = BuildExecutor.MIN_LATENCY_SAMPLES + 1; i < SIZE; i++) {
            res[i] = BuildExecutor.windowEntry(Result.TIMEOUT, false, false);
            lat[i] = 0;
        }
        // 21 samples, rank ceil(21 x 0.95) = 20, and the 20th sample is 2000ms.
        assertEquals(2000L, BuildExecutor.latencyPercentile(lat, res, SIZE,
                                                            BuildExecutor.BUILD_LATENCY_PERCENTILE,
                                                            null));
    }

    /**
     * <p>A slot is only a latency sample when its own entry recorded a success. The
     * rings are a lap-around buffer, so a failed build's slot still carries the
     * latency written there by an earlier build, and reading it would put a
     * build that never answered into the distribution of the ones that did.
     */
    @Test
    public void testFailedBuildsContributeNoLatency() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        fill(lat, res, 40, 1000L);
        assertEquals(1000L, BuildExecutor.latencyPercentile(lat, res, SIZE,
                                                            BuildExecutor.BUILD_LATENCY_PERCENTILE,
                                                            null));
    }

    /**
     * <p>A success recorded with no latency is not a sample. A build whose first hop
     * was never stamped with a creation time has no measurable duration, and a zero
     * read as a duration would drag the percentile toward instant.
     */
    @Test
    public void testUnstampedSuccessIsNotASample() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        for (int i = 0; i < 60; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, false, false);
            lat[i] = 0;
        }
        assertEquals(0, BuildExecutor.latencyPercentile(lat, res, SIZE,
                                                        BuildExecutor.BUILD_LATENCY_PERCENTILE,
                                                        null));
    }

    /**
     * <p>A count past the end of the rings is ignored rather than read out of bounds -
     * the write index keeps counting after the ring laps, so the caller's count is
     * routinely larger than the array.
     */
    @Test
    public void testCountPastTheRingEndIsSafe() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        fill(lat, res, 50, 3000L);
        assertEquals(3000L, BuildExecutor.latencyPercentile(lat, res, SIZE * 7,
                                                            BuildExecutor.BUILD_LATENCY_PERCENTILE,
                                                            null));
    }

    /**
     * <p>The two directions are measured apart, because a shared percentile is set by
     * whichever direction is slower and the faster one then holds its build slot for
     * the other's tail. Measured over 1,392 answered builds on a live router: the
     * outbound client 95th percentile was 1.5s, the inbound client one 32s.
     */
    @Test
    public void testDirectionsAreMeasuredApart() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        for (int i = 0; i < 60; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, false, false);
            lat[i] = 1_500L;
        }
        for (int i = 60; i < 90; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, true, false);
            lat[i] = 32_000L;
        }
        for (int i = 90; i < SIZE; i++) {
            res[i] = BuildExecutor.windowEntry(Result.TIMEOUT, true, false);
            lat[i] = 0;
        }
        int pct = BuildExecutor.BUILD_LATENCY_PERCENTILE;
        assertEquals(1_500L, BuildExecutor.latencyPercentile(lat, res, SIZE, pct, false));
        assertEquals(32_000L, BuildExecutor.latencyPercentile(lat, res, SIZE, pct, true));
        // One number for both is set by the slow direction - the defect the split
        // removes, and the reason the outbound budget used to sit near 26s.
        assertTrue(BuildExecutor.latencyPercentile(lat, res, SIZE, pct, null) > 1_500L);
    }

    /**
     * <p>A direction with too few of its own successes measures nothing and falls back
     * to the success-rate ladder rather than borrowing the other direction's
     * number. A pool that has only just started building inbound tunnels must not
     * inherit an outbound-sized budget, nor the reverse.
     */
    @Test
    public void testDirectionWithTooFewOfItsOwnSamplesMeasuresNothing() {
        long[] lat = new long[SIZE];
        byte[] res = new byte[SIZE];
        for (int i = 0; i < 60; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, false, false);
            lat[i] = 1_000L;
        }
        for (int i = 60; i < 65; i++) {
            res[i] = BuildExecutor.windowEntry(Result.SUCCESS, true, false);
            lat[i] = 40_000L;
        }
        for (int i = 65; i < SIZE; i++) {
            res[i] = BuildExecutor.windowEntry(Result.TIMEOUT, false, false);
            lat[i] = 90_000L;
        }
        int pct = BuildExecutor.BUILD_LATENCY_PERCENTILE;
        assertEquals(0L, BuildExecutor.latencyPercentile(lat, res, SIZE, pct, true));
        assertEquals(1_000L, BuildExecutor.latencyPercentile(lat, res, SIZE, pct, false));
    }

    /**
     * <p>With nothing measured, the budget is exactly what the operator's base and the
     * success-rate ladder produced - the cold-start behaviour is unchanged.
     */
    @Test
    public void testNoMeasurementKeepsTheFallback() {
        assertEquals(12_000L, BuildExecutor.buildDeadlineFromLatency(12_000L, 0L,
                                                                     5_000L, 25_000L));
    }

    /**
     * <p>The case this exists for. A router whose builds answer inside 5s was handing
     * every unanswered build a 12s slot because the Tuner base was pinned at 10s;
     * the measurement pulls the budget down to the tail it actually has to cover.
     */
    @Test
    public void testFastNetworkCutsTheBudget() {
        long deadline = BuildExecutor.buildDeadlineFromLatency(12_000L, 5_000L,
                                                               5_000L, 25_000L);
        assertEquals(5_000L + BuildExecutor.LATENCY_MARGIN_MS, deadline);
        assertTrue("the budget must come out below the pinned 10s base, got " + deadline,
                   deadline < 10_000L);
    }

    /**
     * <p>The other direction: a network that answers in 20s gets a budget that covers
     * it, without the operator having to notice and raise a Tuner value.
     */
    @Test
    public void testSlowNetworkRaisesTheBudget() {
        assertEquals(23_000L, BuildExecutor.buildDeadlineFromLatency(12_000L, 20_000L,
                                                                     5_000L, 25_000L));
    }

    /**
     * <p>Past the headroom the measurement is refused. A 40s tail says the peers being
     * selected are slow, and the answer to a slow peer is to stop selecting it: a
     * longer budget only holds the slot longer, and 96% of the builds that timed out
     * here were never answered at any length of budget.
     */
    @Test
    public void testHeadroomRefusesToChaseASlowPeer() {
        assertEquals(25_000L, BuildExecutor.buildDeadlineFromLatency(12_000L, 40_000L,
                                                                     5_000L, 25_000L));
    }

    /**
     * <p>No budget below the floor however fast the network answers: three hops of
     * crypto and a reply back through the network cost seconds even when the median
     * build is under one.
     */
    @Test
    public void testBudgetNeverFallsBelowTheFloor() {
        assertEquals(5_000L, BuildExecutor.buildDeadlineFromLatency(12_000L, 900L,
                                                                    5_000L, 25_000L));
    }

    /**
     * <p>The floor is a bound on the honest minimum, not a licence to sit at it: the
     * margin above the measured percentile is what covers the part of the tail past
     * the percentile.
     */
    @Test
    public void testMarginSitsAboveTheMeasuredPercentile() {
        long p95 = 8_000L;
        long deadline = BuildExecutor.buildDeadlineFromLatency(12_000L, p95, 5_000L, 45_000L);
        assertTrue("the budget must clear the measured percentile by the margin",
                   deadline >= p95 + BuildExecutor.LATENCY_MARGIN_MS);
    }

    /**
     * <p>The floor and the Tuner's floor for {@code i2p.tunnel.build.requestTimeout}
     * are the same number, and they have to stay that way: a Tuner that can walk
     * below the floor BuildExecutor enforces produces a base the budget never
     * reaches, which is the dead half of the parameter's range that the old 10s
     * floor was invented to avoid.
     */
    @Test
    public void testFloorMatchesTheTunerFloor() {
        assertEquals(5_000L, BuildExecutor.MIN_BUILD_DEADLINE_MS);
    }

    /**
     * <p>The headroom has to leave room for the outbound reply-path surcharge, or the
     * bound that refuses to chase a slow peer would also refuse the one legitimate
     * reason this router's outbound builds need a longer budget than its inbound
     * ones.
     */
    @Test
    public void testHeadroomCoversTheOutboundSurcharge() {
        assertTrue("headroom must exceed the outbound reply-path surcharge",
                   BuildExecutor.LATENCY_HEADROOM_MS > 8_000L);
    }

    /**
     * <p>A late exploratory reply is counted apart from a late client reply: the two
     * directions are budgeted separately, and one combined number would hide which
     * path is answering after its deadline.
     */
    @Test
    public void testLateStatSplitsByDirection() {
        PooledTunnelCreatorConfig expl = mock(PooledTunnelCreatorConfig.class);
        when(expl.getDestination()).thenReturn(null);
        assertEquals(BuildExecutor.STAT_LATE_EXPLORATORY, BuildExecutor.lateStat(expl));

        PooledTunnelCreatorConfig client = mock(PooledTunnelCreatorConfig.class);
        when(client.getDestination()).thenReturn(new Hash(new byte[32]));
        assertEquals(BuildExecutor.STAT_LATE_CLIENT, BuildExecutor.lateStat(client));
    }

    /**
     * <p>The ceiling is the base plus the headroom, and the hard cap takes over past
     * a base that would push it further.
     */
    @Test
    public void testCeilingIsBasePlusHeadroomCapped() {
        assertEquals(23_000L, BuildExecutor.deadlineCeilingMs(8000L));
        assertEquals(45_000L, BuildExecutor.deadlineCeilingMs(30_000L));
        assertEquals(45_000L, BuildExecutor.deadlineCeilingMs(60_000L));
    }

    /**
     * <p>The clamp counter says how much budget the bound cut off. A measurement
     * that fits under the ceiling is not a clamp, and a direction with too few
     * replies to measure is not one either - an unmeasured window must not count
     * as evidence that the bound is binding.
     */
    @Test
    public void testClampCountsOnlyWhatTheBoundCutOff() {
        long ceiling = BuildExecutor.deadlineCeilingMs(8000L);
        assertEquals(0L, BuildExecutor.deadlineClampMs(19_000L, ceiling));
        assertEquals(9_000L, BuildExecutor.deadlineClampMs(29_000L, ceiling));
        assertEquals(0L, BuildExecutor.deadlineClampMs(0L, ceiling));
        assertEquals(0L, BuildExecutor.deadlineClampMs(-1L, ceiling));
    }

    /**
     * <p>The live window, pinned. A floodfill running the base at 8s held its inbound
     * budget at the 23s base-derived bound while the 95th percentile of inbound replies
     * measured 29s, and 918 replies arrived after their deadline at a median 27s in 115
     * minutes. With that percentile in hand the bound now reaches the latency it was
     * cutting off, so the budget lands on the measurement and nothing is clamped.
     */
    @Test
    public void testLiveWindowIsCoveredByTheMeasuredPercentile() {
        long base = 8000L;
        long ceiling = BuildExecutor.deadlineCeilingMs(base, 29_000L);
        assertEquals(32_000L, ceiling);
        long budget = BuildExecutor.buildDeadlineFromLatency(base, 29_000L,
                                                             BuildExecutor.MIN_BUILD_DEADLINE_MS,
                                                             ceiling);
        assertEquals(32_000L, budget);
        assertEquals(0L, BuildExecutor.deadlineClampMs(29_000L, ceiling));
    }

    /**
     * <p>The router this was measured on had its base pinned at the 5,000ms floor, so the
     * base-derived bound was 20s while the inbound replies that succeeded answered at a
     * median 25s. The percentile lifts the bound to 31s and the budget reaches it.
     */
    @Test
    public void testAPinnedBaseNoLongerCapsAMeasuredInboundTail() {
        long ceiling = BuildExecutor.deadlineCeilingMs(5000L, 28_000L);
        assertEquals(31_000L, ceiling);
        assertEquals(0L, BuildExecutor.deadlineClampMs(28_000L, ceiling));
    }

    /**
     * <p>With nothing measured the bound is still base plus headroom - the percentile term
     * asks for nothing when the ring is empty, so a startup window cannot raise the budget.
     */
    @Test
    public void testNothingMeasuredKeepsTheBaseDerivedBound() {
        assertEquals(20_000L, BuildExecutor.deadlineCeilingMs(5000L, 0L));
        assertEquals(20_000L, BuildExecutor.deadlineCeilingMs(5000L, -1L));
    }

    /**
     * <p>The bound is per direction, so a fast outbound tail is never priced at the slow
     * inbound one: the same base gives outbound its base-derived 20s while inbound reaches
     * 31s.
     */
    @Test
    public void testTheBoundStaysPerDirection() {
        assertEquals(20_000L, BuildExecutor.deadlineCeilingMs(5000L, 1500L));
        assertEquals(31_000L, BuildExecutor.deadlineCeilingMs(5000L, 28_000L));
    }

    /**
     * <p>The absolute cap still binds, and the clamp counter still reports what it cut off:
     * a network answering at a 95th percentile of 60s is a peer-selection problem, and the
     * 18s the cap refused is recorded rather than hidden.
     */
    @Test
    public void testTheAbsoluteCapStillBindsAndIsCounted() {
        long ceiling = BuildExecutor.deadlineCeilingMs(5000L, 60_000L);
        assertEquals(45_000L, ceiling);
        assertEquals(18_000L, BuildExecutor.deadlineClampMs(60_000L, ceiling));
    }
}
