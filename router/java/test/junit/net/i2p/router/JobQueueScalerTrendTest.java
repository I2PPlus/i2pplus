package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The scaler's load signals: when a growing queue is a trend worth acting on,
 * when a backlog has wanted runners long enough to act, and when the queue is
 * loaded enough to be called an overload at all.
 *
 * <p>All three used to be looser than the router's own noise. A ready depth of
 * four jobs moving by three between two checks counted as rapid growth, and any
 * trend signal waived the three-check requirement entirely, so one sample could
 * open a scale event. Measured on a running router over 4,059 checks: 51
 * scale-ups, 63 scale-downs and 167 runner threads created, while the worst
 * ready-job lag averaged 0.38ms — the scaler was churning threads against a
 * queue that was never behind. The same noise put 207 "episodes", averaging
 * 2.4s each, into {@code jobQueue.loadRecoveryTime}.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerTrendTest {

    /**
     * <p>The early-warning cases. Every case calls a static decision, so the
     * instance holds no state and needs no router or job queue.
     */
    public JobQueueScalerTrendTest() {
    }

    /**
     * <p>Jitter in a shallow queue is not growth: the depth has to be approaching
     * the pool that serves it before a rise means runners are needed.
     */
    @Test
    public void aShallowQueueDoesNotTrend() {
        // the measured idle case: 4 ready jobs against 19 runners
        assertFalse(JobQueueScaler.rapidQueueGrowth(3, 4, 19));
        assertFalse(JobQueueScaler.rapidQueueGrowth(10, 4, 19));
    }

    /**
     * <p>A backlog climbing toward the size of its runner pool is the early
     * warning: the ratio gate needs twice that much backlog before it opens.
     */
    @Test
    public void aBacklogApproachingThePoolTrends() {
        assertTrue(JobQueueScaler.rapidQueueGrowth(3, 10, 19));
        assertTrue(JobQueueScaler.rapidQueueGrowth(3, 40, 19));
    }

    /**
     * <p>The depth test is half the pool, exclusive: at exactly half, the queue is
     * still being served faster than it fills.
     */
    @Test
    public void halfThePoolIsNotYetABacklog() {
        assertFalse(JobQueueScaler.rapidQueueGrowth(3, 9, 19));
        assertTrue(JobQueueScaler.rapidQueueGrowth(3, 10, 19));
        assertFalse(JobQueueScaler.rapidQueueGrowth(3, 10, 20));
        assertTrue(JobQueueScaler.rapidQueueGrowth(3, 11, 20));
    }

    /**
     * <p>Growth must still exceed one check's worth of jobs, however deep the
     * backlog is — a queue that is merely large is not a queue that is filling.
     */
    @Test
    public void aSteadyBacklogIsNotGrowth() {
        assertFalse(JobQueueScaler.rapidQueueGrowth(2, 40, 19));
        assertFalse(JobQueueScaler.rapidQueueGrowth(0, 40, 19));
        assertFalse(JobQueueScaler.rapidQueueGrowth(-5, 40, 19));
    }

    /**
     * <p>Work with no runner to serve it trends immediately, however small the
     * queue: there is nothing to compare the depth against.
     */
    @Test
    public void workWithNoRunnersTrends() {
        assertTrue(JobQueueScaler.rapidQueueGrowth(3, 1, 0));
    }

    /**
     * <p>Three checks in a row must want the runners before they are added.
     */
    @Test
    public void aTrendMustBeSustained() {
        assertFalse(JobQueueScaler.sustainedOrEmergency(0, false, false, false, false));
        assertFalse(JobQueueScaler.sustainedOrEmergency(1, false, false, false, false));
        assertFalse(JobQueueScaler.sustainedOrEmergency(2, false, false, false, false));
        assertTrue(JobQueueScaler.sustainedOrEmergency(3, false, false, false, false));
        assertTrue(JobQueueScaler.sustainedOrEmergency(4, false, false, false, false));
    }

    /**
     * <p>A lag at the critical multiple, a wedged active job, jobs being dropped,
     * or a backlog past the severe ratio cannot wait out the count.
     */
    @Test
    public void anEmergencySkipsTheCount() {
        assertTrue(JobQueueScaler.sustainedOrEmergency(1, true, false, false, false));
        assertTrue(JobQueueScaler.sustainedOrEmergency(1, false, true, false, false));
        assertTrue(JobQueueScaler.sustainedOrEmergency(1, false, false, true, false));
        assertTrue(JobQueueScaler.sustainedOrEmergency(1, false, false, false, true));
    }

    /**
     * <p>The severe ratio is twice the ratio that opens the ordinary backlog
     * trigger, measured against the pool that has to serve the queue. With a
     * 2.0 ratio and 19 runners, the ordinary trigger opens at 38 ready jobs and
     * the severe one at 76.
     */
    @Test
    public void severeBacklogIsTwiceTheBacklogTrigger() {
        assertFalse(JobQueueScaler.severeBacklog(38, 19, 2.0));
        assertFalse(JobQueueScaler.severeBacklog(76, 19, 2.0));
        assertTrue(JobQueueScaler.severeBacklog(77, 19, 2.0));
        // the measured idle depth is nowhere near it
        assertFalse(JobQueueScaler.severeBacklog(4, 19, 2.0));
    }

    /**
     * <p>With no runners there is no ratio to measure against, and the queue is
     * behind by definition — but the decision does not divide by nothing.
     */
    @Test
    public void noRunnersIsNotASevereRatio() {
        assertFalse(JobQueueScaler.severeBacklog(100, 0, 2.0));
    }

    /**
     * <p>The lag limit follows the router's own average once that average is above
     * the level worth acting on, and the action level until then. A router
     * averaging a millisecond of lag is not loaded by a three millisecond
     * jitter.
     */
    @Test
    public void theLoadLagLimitFollowsTheRouterNotTheJitter() {
        // the measured idle router: 1ms average lag against a 10ms action level
        assertEquals(20, JobQueueScaler.loadLagLimit(1, 10));
        assertEquals(20, JobQueueScaler.loadLagLimit(0, 10));
        // a router that really is behind: its own average sets the bar
        assertEquals(400, JobQueueScaler.loadLagLimit(200, 10));
    }

    /**
     * <p>An unthrottled router reports no send delay at all, so the baseline
     * cannot be the whole limit — the floor is the delay that would justify
     * scaling up.
     */
    @Test
    public void theLoadDelayLimitHasAFloor() {
        assertEquals(250, JobQueueScaler.loadMessageDelayLimit(0, 200));
        assertEquals(250, JobQueueScaler.loadMessageDelayLimit(1, 200));
        // a router already sending 400ms behind: its own baseline sets the bar
        assertEquals(500, JobQueueScaler.loadMessageDelayLimit(400, 200));
    }

    /**
     * <p>No samples means no baseline, and a baseline of 0 keeps the spike trigger
     * off rather than letting it fire against nothing.
     */
    @Test
    public void noSamplesMeansNoBaseline() {
        assertEquals(0, JobQueueScaler.medianOf(new long[6], 0));
    }

    /**
     * <p>The ring is filled from index 0 and only wrapped once it is full, so the
     * entries past the count are leftovers from an earlier buffer state and must
     * not be averaged in. Reading them would drag the baseline toward whatever
     * the router was doing before the current samples began.
     */
    @Test
    public void theBaselineIgnoresTheStaleTailOfTheRing() {
        long[] ring = new long[] {5, 6, 7, 900, 900, 900};
        assertEquals(6, JobQueueScaler.medianOf(ring, 3));
        assertEquals(900, JobQueueScaler.medianOf(ring, 6));
    }

    /**
     * <p>An even sample count takes the upper of the two middle samples. That is
     * the conservative side for a spike threshold: a higher baseline is a
     * harder trigger to clear, and a trigger that fires on the router's own
     * noise is the failure this scaler has already been measured making.
     */
    @Test
    public void anEvenSampleCountTakesTheUpperMiddle() {
        assertEquals(20, JobQueueScaler.medianOf(new long[] {10, 20}, 2));
        assertEquals(30, JobQueueScaler.medianOf(new long[] {10, 20, 30, 40}, 4));
        assertEquals(20, JobQueueScaler.medianOf(new long[] {20, 10}, 2));
    }

    /**
     * <p>One spike must not lift the baseline it is measured against, or the
     * trigger sustains itself for the six checks the window is long: the spike
     * becomes the normal level, and the scale-up it justified is never
     * explained again.
     */
    @Test
    public void aSingleSpikeDoesNotMoveTheBaseline() {
        long[] window = new long[] {5, 5, 5, 5, 5, 600};
        long baseline = JobQueueScaler.medianOf(window, 6);
        assertEquals(5, baseline);
        assertFalse("a lone spike is not twice a median of 5",
                    JobQueueScaler.messageDelaySpike(600, baseline));
    }
}
