package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Method;

import org.junit.Test;

/**
 * <p>The scaler's scale-up decision: how many runners one pass adds, and what may
 * enlarge that number.
 *
 * <p>The step used to be sized by the backlog signals and then widened by
 * network congestion as well, in the same pass that had just suppressed a
 * routine scale-up because the network, not the thread count, was the
 * bottleneck. One signal therefore had two opposite readings, and a congested
 * minute could both hold a scale-up back and make it bigger. The step is sized
 * by the backlog alone, and congestion enters only as a ceiling on it. These
 * pin that, along with the ladder's boundaries — the delay tiers, the
 * proportional path's own cap, the ceiling every signal together may not pass,
 * and the one a congested network may not pass.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerStepTest {

    /**
     * <p>A lag threshold high enough that the delay-proportional branch stays off,
     * so a case can pin the delay tiers on their own.
     */
    private static final int QUIET_THRESHOLD = 1000;

    /**
     * <p>The step ladder's cases. Every case calls the static decision, so the
     * instance holds no state and needs no router or job queue.
     */
    public JobQueueScalerStepTest() {
    }

    /**
     * <p>The step for a backlog of one oldest job's delay, with no other signal
     * firing and the delay-proportional branch held off.
     *
     * @param maxLag ms the oldest ready job has waited
     * @return runners the pass would add
     */
    private static int stepForLag(long maxLag) {
        return JobQueueScaler.scaleUpStep(maxLag, QUIET_THRESHOLD, false, 0,
                                          0, false, 0, false);
    }

    /**
     * <p>The step with nothing but a trigger to explain it: the floor, not zero,
     * because a scale-up that adds nothing leaves the queue exactly as loaded
     * as it was and buys another cooldown before the next attempt.
     */
    @Test
    public void theFloorStepIsTwo() {
        assertEquals(2, stepForLag(0));
    }

    /**
     * <p>The 500 ms tier is exclusive: at it, the step is still the floor.
     */
    @Test
    public void halfASecondOfLagIsNotYetATier() {
        assertEquals(2, stepForLag(500));
        assertEquals(3, stepForLag(501));
    }

    /**
     * <p>The 1 s tier is exclusive too, and it tops the tier ladder — nothing
     * climbs further by tier alone.
     */
    @Test
    public void aSecondOfLagTopsTheTiers() {
        assertEquals(3, stepForLag(1000));
        assertEquals(4, stepForLag(1001));
        assertEquals(4, stepForLag(4999));
    }

    /**
     * <p>Once lag is more than five times the configured threshold, the step is
     * sized from the lag itself — and that path has its own cap of 6, below the
     * ceiling, so the other signals still have room to add to it.
     */
    @Test
    public void aLateQueueSizesTheStepOnItsOwnScale() {
        // threshold 100ms, so the branch starts above 500ms of lag
        assertEquals(3, JobQueueScaler.scaleUpStep(600, 100, false, 0, 0, false, 0, false));
        assertEquals(6, JobQueueScaler.scaleUpStep(1200, 100, false, 0, 0, false, 0, false));
        // far past that, the branch's own cap holds it at 6
        assertEquals(6, JobQueueScaler.scaleUpStep(4000, 100, false, 0, 0, false, 0, false));
    }

    /**
     * <p>The proportional branch starts above five times the threshold, not at it,
     * and its answer can be smaller than the tiers it replaces.
     */
    @Test
    public void theProportionalBranchStartsAboveFiveTimesTheThreshold() {
        // 5000 against a 1000ms threshold is exactly 5x, so the tiers alone
        // still size the step
        assertEquals(4, stepForLag(5000));
        // one ms past it, 5001/1000/2 sizes the step at 2
        assertEquals(2, JobQueueScaler.scaleUpStep(5001, 1000, false, 0, 0, false, 0, false));
    }

    /**
     * <p>A threshold of 0 or less turns the proportional path off rather than
     * dividing by it: the tier ladder still sizes the step.
     */
    @Test
    public void aZeroThresholdNeverDivides() {
        assertEquals(4, JobQueueScaler.scaleUpStep(5000, 0, false, 0, 0, false, 0, false));
        assertEquals(4, JobQueueScaler.scaleUpStep(5000, -5, false, 0, 0, false, 0, false));
    }

    /**
     * <p>Rapid queue growth adds the ratio of that growth to one check's worth of
     * jobs, and a growth under one check's worth adds nothing.
     */
    @Test
    public void queueGrowthAddsItsRatio() {
        assertEquals(3, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, true, 2,
                                                   0, false, 0, false));
        assertEquals(5, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, true, 6,
                                                   0, false, 0, false));
        assertEquals(2, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, true, 1,
                                                   0, false, 0, false));
    }

    /**
     * <p>Jobs dropped outright is the strongest backlog signal there is, and it
     * sizes the step by how many: a queue shedding a handful and one shedding
     * hundreds are not the same emergency, and the boolean this signal used to
     * be could not tell them apart. The floor of two is kept, so a small count
     * still buys the response the boolean gave.
     */
    @Test
    public void droppedJobsSizeTheStepByHowMany() {
        assertEquals("a handful still adds the floor of two",
                     4, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   4, false, 0, false));
        assertEquals("a hundred jobs shed adds ten, capped by the ceiling",
                     8, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   100, false, 0, false));
        assertEquals("the count is what changes the answer, not the fact",
                     6, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   40, false, 0, false));
        assertEquals("nothing dropped adds nothing",
                     2, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, false, 0, false));
    }

    /**
     * <p>TestJobs count a third of a runner each, and always worth at least one,
     * so a queue with a handful of them still gets a runner rather than nothing.
     */
    @Test
    public void dominantTestJobsAddAtLeastOne() {
        assertEquals(3, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, true, 1, false));
        assertEquals(3, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, true, 2, false));
        assertEquals(5, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, true, 9, false));
    }

    /**
     * <p>Every signal at once cannot take more than the ceiling from one pass:
     * each scale event creates OS threads, and the feedback check only judges
     * the pass after it has run.
     */
    @Test
    public void everySignalTogetherStaysUnderTheCeiling() {
        assertEquals(8, JobQueueScaler.scaleUpStep(1001, 100, true, 8, 100, true, 30, false));
        assertEquals(8, JobQueueScaler.scaleUpStep(60_000, 1, true, 1000, 10_000,
                                                   true, 10_000, false));
    }

    /**
     * <p>Congestion bounds the step instead of refusing the scale-up. A congested
     * minute used to be able to both hold a routine scale-up back and, on an
     * emergency override, enlarge it; now it never enlarges it and never adds
     * more than one runner, so the network is re-read before the next one is
     * added. Each case names the step the same backlog earns on a healthy
     * network, so the cap is the only difference between the pair.
     */
    @Test
    public void congestionBoundsTheStepAndNeverEnlargesIt() {
        assertEquals("the base step is bounded, not refused",
                     1, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, false, 0, true));
        assertEquals("the same backlog adds 2 uncapped",
                     2, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, false, 0, false));
        assertEquals("a proportional step is bounded too",
                     1, JobQueueScaler.scaleUpStep(1200, 100, false, 0,
                                                   0, false, 0, true));
        assertEquals("the same backlog adds 6 uncapped",
                     6, JobQueueScaler.scaleUpStep(1200, 100, false, 0,
                                                   0, false, 0, false));
        assertEquals("dropped jobs do not lift the cap",
                     1, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   100, false, 0, true));
        assertEquals("starved TestJobs do not lift the cap either",
                     1, JobQueueScaler.scaleUpStep(0, QUIET_THRESHOLD, false, 0,
                                                   0, true, 9, true));
    }

    /**
     * <p>The step is sized by the backlog signals plus one ceiling input. A
     * saturation signal that let this pass through on an emergency override must
     * not also enlarge it: the gate that suppressed the routine scale-up already
     * read that saturation as evidence that more threads are not the answer.
     * Pinning the decision's inputs makes re-adding one fail here, in a message,
     * rather than surfacing later as a step nobody can attribute.
     */
    @Test
    public void noSaturationSignalEnlargesTheStep() {
        int found = 0;
        for (Method m : JobQueueScaler.class.getDeclaredMethods()) {
            if ("scaleUpStep".equals(m.getName())) {
                found++;
                assertEquals("scaleUpStep() takes the backlog signals and the " +
                             "congestion ceiling only",
                             8, m.getParameterCount());
                Class<?>[] params = m.getParameterTypes();
                assertEquals("the drop signal is a count, not a boolean",
                             int.class, params[4]);
            }
        }
        assertEquals("scaleUpStep() is the decision that sizes a scale-up", 1, found);
    }
}
