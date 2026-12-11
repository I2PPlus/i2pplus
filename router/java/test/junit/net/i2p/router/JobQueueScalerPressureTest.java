package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;

import org.junit.Test;

/**
 * <p>Which signals ask the JobQueue for another runner, and which only watch it.
 *
 * <p>The scale-up trigger used to OR the transport send delay in beside the
 * queue's own numbers, at an absolute level of 200ms that nothing about the
 * router's operating point normalized. A router whose send delay sat steady
 * above it therefore added a runner on every check that could, and the idle
 * scale-down rule - readyJobs below the runners, average lag near zero - removed
 * it again after the dwell. Each cycle costs a runner thread and one of the five
 * attempts the circuit breaker counts, so the pair eventually left a real
 * backlog waiting on an open breaker.
 *
 * <p>These pin the split: the queue's own numbers are the pressure a runner can
 * answer, the send delay is a separate trigger whose absolute level is gone, and
 * the delay-only case is named so it can be counted rather than argued about.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerPressureTest {

    /**
     * <p>Runs the cases; it holds no state.
     */
    public JobQueueScalerPressureTest() {
    }

    /**
     * <p>{@code JobQueueScaler.queueLocalPressure()} with one signal set and the
     * rest clear.
     *
     * @param which the signal to set, 0 to 7 in the order the decision takes them
     * @return the decision for that one signal
     */
    private static boolean oneSignal(int which) {
        boolean[] v = new boolean[8];
        v[which] = true;
        return JobQueueScaler.queueLocalPressure(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7]);
    }

    /**
     * <p>An idle queue wants nothing. This is the half of the flap that made it
     * possible: with every queue-local number at zero, an added runner is
     * removed by the idle rule on the next opportunity, so a trigger that fires
     * here can only ever be undone.
     */
    @Test
    public void idleQueueReportsNoPressure() {
        assertFalse(JobQueueScaler.queueLocalPressure(false, false, false, false,
                                                      false, false, false, false));
    }

    /**
     * <p>Every queue-local signal still asks on its own, so narrowing the trigger
     * to the queue's own numbers did not close the door on a real backlog.
     */
    @Test
    public void everyQueueLocalSignalAsksOnItsOwn() {
        for (int i = 0; i < 8; i++) {
            assertTrue("signal " + i + " no longer asks for a runner", oneSignal(i));
        }
    }

    /**
     * <p>The send delay is not one of the queue's own numbers. Pinning the input
     * count and names makes re-adding it fail here with a message instead of
     * surfacing as a runner count nobody can attribute.
     */
    @Test
    public void sendDelayIsNotAQueueLocalInput() {
        int found = 0;
        for (Method m : JobQueueScaler.class.getDeclaredMethods()) {
            if ("queueLocalPressure".equals(m.getName())) {
                found++;
                Class<?>[] params = m.getParameterTypes();
                assertEquals("queueLocalPressure() takes the queue's own signals only",
                             8, params.length);
                for (Class<?> p : params) {
                    assertEquals("queueLocalPressure() takes signals, not levels",
                                 boolean.class, p);
                }
            }
        }
        assertEquals("queueLocalPressure() is the decision that reads the queue", 1, found);
    }

    /**
     * <p>A delay signal with nothing behind it is the case the counter exists for.
     * Both delay triggers are covered: the median-relative spike and the
     * accelerating delta.
     */
    @Test
    public void delaySignalAloneIsAttributableToTheDelay() {
        assertTrue(JobQueueScaler.delayOnlyPressure(true, false, false));
        assertTrue(JobQueueScaler.delayOnlyPressure(false, true, false));
        assertTrue(JobQueueScaler.delayOnlyPressure(true, true, false));
    }

    /**
     * <p>Once the queue itself is behind, the scale-up belongs to the backlog and
     * not to the delay, and the counter must not claim it.
     */
    @Test
    public void queuePressureTakesTheAttributionFromTheDelay() {
        assertFalse(JobQueueScaler.delayOnlyPressure(true, false, true));
        assertFalse(JobQueueScaler.delayOnlyPressure(false, true, true));
    }

    /**
     * <p>No signal at all is not a delay-only scale-up either, so the counter stays
     * at zero on an idle router.
     */
    @Test
    public void noSignalIsAttributedToNothing() {
        assertFalse(JobQueueScaler.delayOnlyPressure(false, false, false));
    }

    /**
     * <p>The critical multiple is read off ready-job lag alone, at the boundary and
     * past it. A critical signal outranks the cooldown, the feedback window and
     * the circuit breaker at once, so a transport number that could reach it used
     * to force all three open on a check where the queue reported nothing.
     */
    @Test
    public void criticalLagIsReadyJobLagAlone() {
        assertFalse("lag at the critical multiple is not critical",
                    JobQueueScaler.criticalLag(1000, 100));
        assertTrue("lag past the critical multiple must be critical",
                   JobQueueScaler.criticalLag(1001, 100));
        // A send delay of 2s against a 200ms threshold is ten times that
        // threshold, and no job has waited at all: the queue is not critical.
        assertFalse("an empty queue is never critical",
                    JobQueueScaler.criticalLag(0, 100));
    }

    /**
     * <p>The critical decision has no way to take a transport measurement: two
     * parameters, the oldest wait and the threshold it is compared with.
     */
    @Test
    public void criticalLagTakesNoTransportSignal() {
        int found = 0;
        for (Method m : JobQueueScaler.class.getDeclaredMethods()) {
            if ("criticalLag".equals(m.getName())) {
                found++;
                Class<?>[] params = m.getParameterTypes();
                assertEquals("criticalLag() takes the oldest wait and the threshold",
                             2, params.length);
                assertEquals(long.class, params[0]);
                assertEquals(int.class, params[1]);
            }
        }
        assertEquals("criticalLag() is the decision that calls a wait critical", 1, found);
    }

    /**
     * <p>The send-delay signal that survives is a step against the router's own
     * median, not a level against a constant. Pinned at the boundary, and at the
     * noise floor below which a median of 0 or 1ms would otherwise report a step
     * change on every jitter.
     */
    @Test
    public void survivingDelaySignalIsRelativeNotAbsolute() {
        assertFalse("a median at the noise floor cannot be doubled meaningfully",
                    JobQueueScaler.messageDelaySpike(1000, 5));
        assertFalse("at exactly twice the median it is not yet a step",
                    JobQueueScaler.messageDelaySpike(12, 6));
        assertTrue("above twice the median it is",
                   JobQueueScaler.messageDelaySpike(13, 6));
        // The case the absolute threshold got wrong: a router that sits at 400ms
        // of send delay as its normal operating level.
        assertFalse("a steady 400ms median is not a step change",
                    JobQueueScaler.messageDelaySpike(400, 400));
        assertTrue("400ms against a 5ms median is",
                   JobQueueScaler.messageDelaySpike(400, 5 + 1));
    }
}
