package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>How many builds one dispatch pass is allowed to start.
 *
 * <p>Pins {@link BuildExecutor#calculatePerIterationCap(double, int, int, double)}
 * and {@link BuildExecutor#countUrgentWanted(List)}. The congestion ladder alone
 * rationed the measured 272 queued builds down to 3 a pass, every 2.05s, while
 * 20 pools sat at 2-3 tunnels of their 8 - and a pool holding no usable tunnel
 * waited nine passes, 18s, for its first replacement even though
 * {@link BuildExecutor#refreshUrgentCeiling} had already lifted the concurrency
 * ceiling for it. The cap has to answer both the congestion and the demand.
 *
 * <p>It also has to answer <i>which</i> congestion. A 31-41% timeout rate held the
 * cap at 8.0 against 248.7 starved builds a pass for 8h45m while the unanswered
 * builds were spread over 118-180 peers per 200 credits - 1.1 to 1.7 each. That is
 * the fabric not answering, and no amount of rationing one pass's requests relieves
 * it; it only starves the pools. Concentrated timeouts are the opposite case, and
 * the ladder is right about those.
 *
 * @since 0.9.72+
 */
public class BuildExecutorPassCapDecisionTest {

    /** <p>A timeout rate in the middle of the ladder's 3-build band. */
    private static final double CONGESTED = 0.25;

    /** <p>A timeout rate below the restore threshold - the network is answering. */
    private static final double HEALTHY = 0.10;

    /** <p>The measured queue behind the cap: 272 wanted builds from 20 pools. */
    private static final int MEASURED_QUEUE = 272;

    /**
     * <p>Builds nothing; the rules under test are static and this class holds no
     * state.
     */
    public BuildExecutorPassCapDecisionTest() {}

    /**
     * <p>Congested and nothing time-critical: the ladder stands, and demand on its
     * own does not raise it.
     */
    @Test
    public void congestionWithoutUrgencyKeepsTheLadder() {
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 0));
    }

    /**
     * <p>A collapsed pool's builds are served in this pass: six wanted builds from a
     * pool that cannot wait outrank the ladder's three.
     */
    @Test
    public void urgentDemandIsServedThisPass() {
        assertEquals(6, BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 6));
    }

    /**
     * <p>Urgency is a floor, not a blank cheque: a pass cannot spend more than one
     * pool's own target on it, however many pools are collapsed.
     */
    @Test
    public void urgentDemandIsBounded() {
        assertEquals(BuildExecutor.MAX_URGENT_PASS_BUILDS,
                     BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 40));
    }

    /**
     * <p>A healthy network drains its queue instead of rationing it: 272 queued
     * builds over four passes is 68, and the pass ceiling holds it at 16.
     */
    @Test
    public void healthyNetworkDrainsTheQueue() {
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(HEALTHY, MEASURED_QUEUE, 0));
    }

    /**
     * <p>A small queue under a healthy network gets its own size, not the ceiling -
     * six wanted builds are six, not sixteen.
     */
    @Test
    public void smallQueueGetsItsOwnSize() {
        assertEquals(4, BuildExecutor.calculatePerIterationCap(HEALTHY, 12, 0));
    }

    /** <p>The pass ceiling holds however large the demand. */
    @Test
    public void passCeilingHoldsAgainstAnyDemand() {
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(0.0, 100_000, 100_000));
    }

    /**
     * <p>The scaling fires strictly below the restore threshold, so a rate sitting
     * exactly on it keeps the ladder's four - the same boundary the concurrency
     * throttle uses, pinned so the two cannot drift apart.
     */
    @Test
    public void thresholdBoundaryKeepsTheLadder() {
        double threshold = BuildExecutor.getConcurrencyRestoreThresholdPct() / 100d;
        assertEquals(4, BuildExecutor.calculatePerIterationCap(threshold, MEASURED_QUEUE, 0));
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(threshold - 0.01, MEASURED_QUEUE, 0));
    }

    /** <p>No demand and no urgency leaves the ladder exactly as it was. */
    @Test
    public void noDemandLeavesTheLadderAlone() {
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, 0, 0));
        assertEquals(4, BuildExecutor.calculatePerIterationCap(HEALTHY, 0, 0));
        assertEquals(1, BuildExecutor.calculatePerIterationCap(0.9, 0, 0));
    }

    // ---- the spread of the unanswered builds ----

    /**
     * <p>The measured state: a 31-41% timeout rate, 260 queued builds, and 200 credits
     * of "open session, no answer" spread over 118-180 peers. Rationing starved
     * every pool and relieved nobody, so the queue drains and the concurrency
     * ceiling is left to do the congestion control.
     */
    @Test
    public void spreadTimeoutsDrainTheQueue() {
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(0.35, 260, 0, 200d / 118));
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(0.35, 260, 0, 200d / 180));
    }

    /**
     * <p>Concentrated timeouts are the case the ladder exists for: a few first hops
     * being hammered answer slower the more is sent to them, so the cap stays down.
     */
    @Test
    public void concentratedTimeoutsKeepTheLadder() {
        double concentrated = 20d;
        double justOver = BuildExecutor.SILENT_HOP_SPREAD_MAX + 0.01;
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 0,
                                                               concentrated));
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 0,
                                                               justOver));
    }

    /** <p>The boundary is inclusive - at the limit the timeouts still count as spread. */
    @Test
    public void theSpreadBoundaryIsInclusive() {
        assertTrue(BuildExecutor.timeoutsAreSpread(BuildExecutor.SILENT_HOP_SPREAD_MAX));
        assertFalse(BuildExecutor.timeoutsAreSpread(BuildExecutor.SILENT_HOP_SPREAD_MAX + 0.01));
    }

    /**
     * <p>No credits yet is not evidence that the fabric is answering. A pass that has
     * seen nothing keeps the ladder rather than concluding there is nothing to
     * relieve.
     */
    @Test
    public void noSpreadDataKeepsTheLadder() {
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, MEASURED_QUEUE, 0,
                                                               Double.NaN));
        assertFalse(BuildExecutor.timeoutsAreSpread(Double.NaN));
    }

    /** <p>A spread fabric does not lift the pass ceiling. */
    @Test
    public void spreadDoesNotLiftThePassCeiling() {
        assertEquals(BuildExecutor.MAX_PER_ITERATION_CAP,
                     BuildExecutor.calculatePerIterationCap(0.9, 100_000, 0, 1.2));
    }

    /**
     * <p>A spread queue below the ceiling takes its drain share, not the ceiling: 20
     * queued builds over four passes is 5, and the ladder's 3 is only the floor.
     */
    @Test
    public void spreadQueueBelowTheCeilingTakesItsDrainShare() {
        assertEquals(5, BuildExecutor.calculatePerIterationCap(CONGESTED, 20, 0, 1.2));
    }

    /** <p>Negative inputs raise nothing and never produce a budget below one. */
    @Test
    public void negativeInputsCannotShrinkTheBudget() {
        assertEquals(3, BuildExecutor.calculatePerIterationCap(CONGESTED, -5, -3));
        assertEquals(1, BuildExecutor.calculatePerIterationCap(0.9, -1, -1));
    }

    /**
     * <p>A pool with leases inside the pre-build window is urgent; a pool below
     * target with hours on its leases is not - that one is served a pool per
     * pass in score order.
     */
    @Test
    public void onlyTimeCriticalPoolsCountAsUrgent() {
        TunnelPool lapsing = mock(TunnelPool.class);
        when(lapsing.getNearExpiryCount()).thenReturn(2);
        when(lapsing.getUsableTunnelCount()).thenReturn(5);
        TunnelPool shortButStable = mock(TunnelPool.class);
        when(shortButStable.getNearExpiryCount()).thenReturn(0);
        when(shortButStable.getUsableTunnelCount()).thenReturn(3);
        List<TunnelPool> wanted = Arrays.asList(lapsing, lapsing, shortButStable, shortButStable);
        assertEquals("two wanted builds from the lapsing pool", 2,
                     BuildExecutor.countUrgentWanted(wanted));
    }

    /** <p>A pool with no usable tunnel is urgent whatever its leases say. */
    @Test
    public void collapsedPoolIsUrgent() {
        TunnelPool collapsed = mock(TunnelPool.class);
        when(collapsed.getNearExpiryCount()).thenReturn(0);
        when(collapsed.getUsableTunnelCount()).thenReturn(0);
        assertEquals(1, BuildExecutor.countUrgentWanted(Arrays.asList(collapsed)));
    }

    /** <p>An empty wanted list is zero urgent builds, not an unknown. */
    @Test
    public void emptyListIsZero() {
        assertEquals(0, BuildExecutor.countUrgentWanted(Arrays.<TunnelPool>asList()));
    }
}
