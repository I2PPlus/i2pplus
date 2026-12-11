package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

/**
 * <p>The limits on what the scaler may do to the runner count: the gates in front
 * of a scale-up, which conditions are urgent enough to skip the pacing they
 * impose, and the floor under every removal — the configured minimum plus
 * whatever subsystems are holding under lease.
 *
 * <p>The breaker's dropped-jobs override used to be only a log line. The branch
 * that logged "allowing emergency scale-up" left both the breaker and the
 * cooldown in place, so no scale-up could follow it, and the pass went on to the
 * scale-down path while the queue was shedding work. The rollback floored itself
 * at the configured minimum alone and so took back runners a subsystem was still
 * counting on, which the floor path handed straight back on the next check. And
 * the emergency override answered a dropped-job storm with more threads even
 * when the machine was out of CPU or the bandwidth limiter was holding the
 * queue. These pin which conditions the override outranks, where a removal
 * stops, and when more runners cannot help at all.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerGateTest {

    /**
     * <p>The scale-up gate's cases. Every case calls the static decision, so the
     * instance holds no state and needs no router or job queue.
     */
    public JobQueueScalerGateTest() {
    }

    /**
     * <p>Out of cooldown, under the ceiling, breaker closed: the check may act.
     */
    @Test
    public void aQuietCheckUnderTheCeilingMayAct() {
        assertTrue(JobQueueScaler.canScaleUp(false, 8, 24, false, false));
    }

    /**
     * <p>The cooldown paces the scale events so each one gets a chance to show an
     * effect before the next is taken.
     */
    @Test
    public void cooldownHoldsTheNextEventBack() {
        assertFalse(JobQueueScaler.canScaleUp(true, 8, 24, false, false));
    }

    /**
     * <p>The ceiling is a ceiling: at it and above it there is nothing to add.
     */
    @Test
    public void theCeilingStandsRegardlessOfTheOtherGates() {
        assertFalse(JobQueueScaler.canScaleUp(false, 24, 24, false, false));
        assertFalse(JobQueueScaler.canScaleUp(false, 25, 24, false, false));
        // not even dropped jobs get runners past the ceiling
        assertFalse(JobQueueScaler.canScaleUp(true, 24, 24, true, true));
    }

    /**
     * <p>An open breaker stops scale-ups, which is what it is for.
     */
    @Test
    public void anOpenBreakerStopsScaleUps() {
        assertFalse(JobQueueScaler.canScaleUp(false, 8, 24, true, false));
        assertFalse(JobQueueScaler.canScaleUp(true, 8, 24, true, false));
    }

    /**
     * <p>Jobs being dropped outrank an open breaker and the cooldown it implies —
     * the case the bypass was written for and did not deliver.
     */
    @Test
    public void droppedJobsOutrankAnOpenBreaker() {
        assertTrue(JobQueueScaler.canScaleUp(true, 8, 24, true, true));
        assertTrue(JobQueueScaler.canScaleUp(false, 8, 24, true, true));
    }

    /**
     * <p>With the breaker closed, dropped jobs still outrank the cooldown. A queue
     * that has begun shedding work cannot wait out a pacing interval chosen for
     * ordinary events; the feedback check, not the cooldown, is what keeps a
     * drop storm from adding runners every check.
     */
    @Test
    public void droppedJobsOutrankTheCooldown() {
        assertTrue(JobQueueScaler.canScaleUp(true, 8, 24, false, true));
        assertTrue(JobQueueScaler.canScaleUp(false, 8, 24, false, true));
    }

    /**
     * <p>A rollback takes back no more than the failed scale-up added, and no more
     * than the pool can spare above the floor.
     */
    @Test
    public void aRollbackTakesBackOnlyWhatTheScaleUpAdded() {
        assertEquals(4, JobQueueScaler.rollbackCount(4, 20, 8));
        assertEquals(2, JobQueueScaler.rollbackCount(6, 10, 8));
    }

    /**
     * <p>At or below the floor there is nothing to take back, and the answer is
     * never a negative number of runners.
     */
    @Test
    public void aRollbackStopsAtTheFloor() {
        assertEquals(0, JobQueueScaler.rollbackCount(3, 8, 8));
        assertEquals(0, JobQueueScaler.rollbackCount(3, 7, 8));
    }

    /**
     * <p>The floor counts the runners subsystems hold under lease, so a rollback
     * cannot undo a runner another subsystem is still counting on — the pair of
     * thread creations that took it away and gave it back again.
     */
    @Test
    public void aRollbackRespectsAHeldLease() {
        // 12 runners, a base minimum of 4, and a lease holding 6 of them
        assertEquals(2, JobQueueScaler.rollbackCount(4, 12, 10));
        assertEquals(0, JobQueueScaler.rollbackCount(4, 10, 10));
    }

    /**
     * <p>A queue that is behind because the machine is out of CPU, or because the
     * bandwidth limiter is holding its jobs, is not answered by another thread.
     */
    @Test
    public void anEmergencyIsNotActionableWhenTheMachineIsTheBottleneck() {
        assertFalse(JobQueueScaler.emergencyActionable(true, false, false, false,
                                                       true, false, false));
        assertFalse(JobQueueScaler.emergencyActionable(false, true, false, false,
                                                       false, true, false));
        assertFalse(JobQueueScaler.emergencyActionable(false, false, true, false,
                                                       false, false, true));
        assertFalse(JobQueueScaler.emergencyActionable(true, true, true, true,
                                                       true, true, true));
    }

    /**
     * <p>With the machine's own resources free, each of the four signals is
     * actionable on the first check that sees it.
     */
    @Test
    public void anEmergencyIsActionableWhenRunnersAreTheBottleneck() {
        assertTrue(JobQueueScaler.emergencyActionable(true, false, false, false,
                                                       false, false, false));
        assertTrue(JobQueueScaler.emergencyActionable(false, true, false, false,
                                                       false, false, false));
        assertTrue(JobQueueScaler.emergencyActionable(false, false, true, false,
                                                       false, false, false));
        assertTrue(JobQueueScaler.emergencyActionable(false, false, false, true,
                                                       false, false, false));
    }

    /**
     * <p>A quiet check reports no emergency at all, whatever the machine is doing.
     */
    @Test
    public void aQuietCheckIsNeverAnEmergency() {
        assertFalse(JobQueueScaler.emergencyActionable(false, false, false,
                                                       false, false, false, false));
        assertFalse(JobQueueScaler.emergencyActionable(false, false, false,
                                                       false, true, true, true));
    }

    /**
     * <p>A low tunnel build success rate is congestion, and congestion is what the
     * queue's own exploratory and LeaseSet jobs relieve, so it is not counted
     * with the machine's own saturation.
     */
    @Test
    public void networkCongestionIsNotLocalSaturation() {
        assertFalse(JobQueueScaler.localResourcesSaturated(false, false, false));
        assertTrue(JobQueueScaler.localResourcesSaturated(true, false, false));
        assertTrue(JobQueueScaler.localResourcesSaturated(false, true, false));
        assertTrue(JobQueueScaler.localResourcesSaturated(false, false, true));
    }

    /**
     * <p>Congestion and a queued bandwidth limiter bound a routine scale-up's step
     * and refuse nothing. The exploratory, profile and LeaseSet jobs that find
     * better paths and rebuild the tunnels are the queue's own work, so a
     * refused scale-up withheld the runners that would have run them; the ceiling
     * is what keeps a bad network from being answered with a burst of runners
     * whose own build attempts make it worse.
     */
    @Test
    public void congestionAndAQueuedLimiterBoundTheStepAndNeverRefuseIt() {
        assertTrue("a routine scale-up on a congested network is bounded",
                   JobQueueScaler.stepIsCapped(true, false, false, false));
        assertTrue("a routine scale-up against a queued limiter is bounded too",
                   JobQueueScaler.stepIsCapped(false, true, false, false));
        assertFalse("a critical queue keeps the full step",
                    JobQueueScaler.stepIsCapped(true, true, false, true));
        assertFalse("a healthy network and an idle limiter bound nothing",
                    JobQueueScaler.stepIsCapped(false, false, false, false));
    }

    /**
     * <p>A build queue that is refusing tunnel requests lifts the congestion half
     * of the ceiling and nothing else. The refused requests are decrypted and
     * answered by job runners, so bounding the step there withholds the runners
     * that would have drained it, and the low build success rate on top of it is
     * the consequence of the backlog rather than a reason to hold back. The
     * bandwidth limiter is a different bottleneck and stays bounding.
     */
    @Test
    public void refusedTunnelRequestsLiftTheCongestionCeilingOnly() {
        assertFalse("congestion alone, build queue refusing, is no cap",
                    JobQueueScaler.stepIsCapped(true, false, true, false));
        assertTrue("the limiter's own queue is still a ceiling",
                   JobQueueScaler.stepIsCapped(true, true, true, false));
        assertTrue("and so it is on its own",
                   JobQueueScaler.stepIsCapped(false, true, true, false));
    }

    /**
     * <p>The limiter's pending depth, not its delay, is what queues work: the depth
     * moves first, because a parked request has not been held long enough to
     * reach the delay stat yet. One parked request is jitter between two checks;
     * the threshold is what keeps it from reading as a queue.
     */
    @Test
    public void theLimiterQueuesAtTheDepthNotBelowIt() {
        assertFalse("an idle limiter queues nothing",
                    JobQueueScaler.bandwidthParked(0, 0, 2));
        assertFalse("one parked request is jitter between checks",
                    JobQueueScaler.bandwidthParked(1, 0, 2));
        assertTrue("outbound at the threshold is a queue",
                   JobQueueScaler.bandwidthParked(2, 0, 2));
        assertTrue("inbound at the threshold is the same queue",
                   JobQueueScaler.bandwidthParked(0, 2, 2));
    }

    /**
     * <p>Either bandwidth direction on its own saturates. The limiter keeps a
     * pending list per direction and stamps each wait the same way, so reading
     * only the outbound one let a router throttled on inbound clear the gate and
     * be scaled up into runners with nothing to run.
     */
    @Test
    public void eitherBandwidthDirectionSaturates() {
        assertFalse(JobQueueScaler.bandwidthSaturated(0, 0, 500));
        assertTrue("outbound past the threshold",
                   JobQueueScaler.bandwidthSaturated(501, 0, 500));
        assertTrue("inbound past the threshold",
                   JobQueueScaler.bandwidthSaturated(0, 501, 500));
        assertFalse("at the threshold it is not saturation yet",
                    JobQueueScaler.bandwidthSaturated(500, 500, 500));
    }

    /**
     * <p>The GC gate has to sit above the router's ordinary collector activity, or
     * it vetoes scaling on a healthy JVM. Measured on a running router with a 4GB
     * G1 heap and 1.2GB committed: 283 checks over 9.3 minutes sat at 78-151
     * ms/min and not one of them was a storm, while the gate refused a routine
     * scale-up on every single one. The threshold is read by reflection because
     * it is the number under test, not the comparison around it.
     *
     * @throws Exception if the private threshold cannot be read
     */
    @Test
    public void ordinaryGcActivityDoesNotVetoScaling() throws Exception {
        assertFalse("the highest measured steady-state pause is not a storm",
                    JobQueueScaler.gcStorming(151, 5000));
        assertTrue("a collector competing with the jobs is",
                   JobQueueScaler.gcStorming(5001, 5000));
        assertFalse("at the threshold it is not a storm yet",
                    JobQueueScaler.gcStorming(5000, 5000));
        Field field = JobQueueScaler.class.getDeclaredField("GC_STORM_THRESHOLD");
        field.setAccessible(true);
        long threshold = field.getLong(null);
        assertTrue("the gate must clear the measured 151ms/min steady state, was " +
                   threshold, threshold > 151);
    }

    /**
     * <p>The decision is handed both waits. A signature that drops back to one
     * direction is the regression this pins, and it is invisible in a log line
     * that prints only the outbound value.
     */
    @Test
    public void theBandwidthDecisionTakesBothDirections() {
        int found = 0;
        for (Method m : JobQueueScaler.class.getDeclaredMethods()) {
            if ("bandwidthSaturated".equals(m.getName())) {
                found++;
                Class<?>[] params = m.getParameterTypes();
                assertEquals("bandwidthSaturated() takes both waits and the " +
                             "threshold", 3, params.length);
                for (Class<?> p : params) {
                    assertEquals(long.class, p);
                }
            }
        }
        assertEquals("bandwidthSaturated() is the decision that reads the " +
                     "limiter", 1, found);
    }
}
