package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a scale-up did anything at all.
 *
 * <p>The feedback check asks one question - did the queue get worse - and a
 * scale-up that left every number where it found it answers "no". That verdict
 * read as a help: it cleared the failure counter, kept the runner threads the
 * scale-up had created, and left no trace in any stat. It is also the outcome
 * the router's goals are most sensitive to, because runners that shorten no wait
 * are pure cost - a thread, its stack, and one of the five attempts the circuit
 * breaker counts, spent on a queue that never needed them.
 *
 * <p>These pin the second verdict, and the margin that keeps a quiet interval
 * from manufacturing it.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerEffectTest {

    /**
     * <p>A scale-up of 2 runners taken by a queue holding 20 ready jobs and 50ms of
     * worst lag, averaging 10ms of lag and 100ms of send wait, with the same
     * ready-job and worst-lag figures as its 1-minute averages.
     */
    private static final JobQueueScaler.PreScaleSnapshot BUSY =
        new JobQueueScaler.PreScaleSnapshot(10L, 2, 100L, 20, 50L, 20L, 50L, 0L);

    /**
     * <p>Runs the cases; it holds no state.
     */
    public JobQueueScalerEffectTest() {
    }

    /**
     * <p>Every number identical is the case that used to be invisible.
     */
    @Test
    public void noChangeAtAllIsNoEffect() {
        assertTrue(JobQueueScaler.feedbackIneffective(BUSY, 10L, 100L, 20L, 50L));
    }

    /**
     * <p>Ordinary drift is still no effect. The degradation side tolerates a 1.5x
     * rise before it acts, so the improvement side has to demand a margin of its
     * own or the same noise that hides a bad scale-up would invent a good one.
     */
    @Test
    public void ordinaryDriftIsStillNoEffect() {
        assertTrue(JobQueueScaler.feedbackIneffective(BUSY, 9L, 90L, 19L, 45L));
    }

    /**
     * <p>One metric moved past the margin and the scale-up has an effect, even if
     * the others sit still.
     */
    @Test
    public void oneWaitShortenedIsAnEffect() {
        assertFalse(JobQueueScaler.feedbackIneffective(BUSY, 7L, 100L, 20L, 50L));
    }

    /**
     * <p>Any of the four waits can carry the effect, so the verdict cannot be
     * satisfied by a single lucky metric and cannot be denied by one stuck one.
     */
    @Test
    public void eachMetricCanCarryTheEffectOnItsOwn() {
        assertFalse("job lag", JobQueueScaler.feedbackIneffective(BUSY, 7L, 100L, 20L, 50L));
        assertFalse("send wait", JobQueueScaler.feedbackIneffective(BUSY, 10L, 70L, 20L, 50L));
        assertFalse("ready jobs", JobQueueScaler.feedbackIneffective(BUSY, 10L, 100L, 14L, 50L));
        assertFalse("worst lag", JobQueueScaler.feedbackIneffective(BUSY, 10L, 100L, 20L, 37L));
    }

    /**
     * <p>The margin is a quarter shorter, pinned at the boundary in both
     * directions.
     */
    @Test
    public void theMarginIsExactlyAQuarterShorter() {
        assertFalse("at a quarter shorter it is not yet an effect",
                    JobQueueScaler.waitShortened(100L, 75L));
        assertTrue("past a quarter shorter it is",
                   JobQueueScaler.waitShortened(100L, 74L));
        assertFalse("a metric that was already at zero had nothing to shorten",
                    JobQueueScaler.waitShortened(0L, 0L));
    }

    /**
     * <p>A scale-up taken with nothing to shorten - a subsystem's lease floor on a
     * queue already at zero lag - is not counted. "No effect" would say nothing
     * about it, and counting it would bury the cases the counter exists for.
     */
    @Test
    public void nothingToShortenIsNotCounted() {
        JobQueueScaler.PreScaleSnapshot idle =
            new JobQueueScaler.PreScaleSnapshot(0L, 2, 0L, 0, 0L, 0L, 0L, 0L);
        assertFalse(JobQueueScaler.feedbackIneffective(idle, 0L, 0L, 0L, 0L));
        assertFalse("a scale-up that made a quiet queue worse is judged degraded, " +
                    "not ineffective",
                    JobQueueScaler.feedbackIneffective(idle, 100L, 100L, 100L, 100L));
    }

    /**
     * <p>The shape the live router actually produces: an empty ready queue, zero
     * lag, and a 1ms send wait, with the runners added because a subsystem asked
     * for them under lease. A millisecond of send wait is not a backlog, so this
     * scale-up had nothing to shorten and is not counted.
     */
    @Test
    public void aFloorScaleUpOnAnIdleQueueIsNotCounted() {
        JobQueueScaler.PreScaleSnapshot floor =
            new JobQueueScaler.PreScaleSnapshot(0L, 2, 1L, 0, 0L, 0L, 0L, 0L);
        assertFalse("1ms of send wait is under the noise floor, not a wait",
                    JobQueueScaler.feedbackIneffective(floor, 0L, 1L, 0L, 0L));
    }

    /**
     * <p>Past the noise floor the send wait is a wait, and a scale-up that left it
     * where it found it is counted even with the queue itself empty.
     */
    @Test
    public void aSendWaitPastTheNoiseFloorIsSomethingToShorten() {
        JobQueueScaler.PreScaleSnapshot waiting =
            new JobQueueScaler.PreScaleSnapshot(0L, 2, 10L, 0, 0L, 0L, 0L, 0L);
        assertTrue(JobQueueScaler.feedbackIneffective(waiting, 0L, 10L, 0L, 0L));
        assertFalse("and shortening it is an effect",
                    JobQueueScaler.feedbackIneffective(waiting, 0L, 7L, 0L, 0L));
    }

    /**
     * <p>The shape the live router produced at 17:57:32: a lease-floor scale-up into
     * a queue that was empty at both ends of the event - ready jobs 0, worst lag
     * 0ms, send wait and average lag 1ms each - while the 1-minute averages still
     * read 4 ready jobs and 1ms of lag. The smoothed average lags a drained queue
     * by up to a minute, so it cannot say what the runners were added into, and
     * this scale-up is not counted. Counting it put 12 of 15 scale-ups in the
     * counter on a router that never had a backlog.
     */
    @Test
    public void aSmoothedAverageDoesNotManufactureABacklog() {
        JobQueueScaler.PreScaleSnapshot drained =
            new JobQueueScaler.PreScaleSnapshot(1L, 2, 1L, 0, 0L, 4L, 1L, 0L);
        assertFalse("smoothed ready jobs 4, instantaneous 0",
                    JobQueueScaler.feedbackIneffective(drained, 1L, 1L, 4L, 1L));
        assertTrue("but a queue that is still holding work is counted",
                   JobQueueScaler.feedbackIneffective(
                       new JobQueueScaler.PreScaleSnapshot(1L, 2, 1L, 4, 0L, 4L, 1L, 0L),
                       1L, 1L, 4L, 1L));
    }

    /**
     * <p>The pure decision measures improvement, not harm: a scale-up that made one
     * wait worse answers the same way as one that changed nothing. The caller
     * tells them apart, reaching this verdict only when the degradation check
     * has already declined the scale-up, so duplicating the degradation
     * thresholds here would let one scale-up be claimed by both verdicts.
     */
    @Test
    public void theDecisionMeasuresImprovementAndNotHarm() {
        assertTrue(JobQueueScaler.feedbackIneffective(BUSY, 10L, 200L, 20L, 50L));
    }
}
