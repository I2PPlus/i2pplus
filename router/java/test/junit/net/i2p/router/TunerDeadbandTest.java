package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The deadband that stops a Tuner parameter being shaken instead of tuned.
 * <p>
 * Three parameters were measured straddling one threshold in their signal over 41
 * minutes: {@code tunnel.pool.failureThreshold} wrote 39 rows for a net move of one,
 * {@code router.exploreBredth} 39 rows for one, {@code netdb.searchLimit} 35 rows for
 * thirteen. Each of those moves is applied to a live subsystem - a pool failure
 * threshold, an exploratory search breadth, a lookup candidate count - and undone a
 * cycle later.
 * <p>
 * A move no larger than the parameter's own tuning step is held. These tests pin
 * that the shake is stopped, that a real trend is still followed with one step of
 * lag, and that a parameter which does not ask for a deadband is untouched by any
 * of it.
 *
 * @since 0.9.72+
 */
public class TunerDeadbandTest {

    /** <p>The deadband the three shaking parameters are given. */
    private static final int ONE_STEP = 0;

    /** <p>Runs the rule; it holds no state. */
    public TunerDeadbandTest() {}

    /**
     * <p>A parameter that has not asked for a deadband is never held by it, at any
     * size of move. Every parameter the Tuner ships defaults to this.
     */
    @Test
    public void aParameterWithoutADeadbandIsNeverHeld() {
        assertFalse(Tuner.withinDeadband(100, 101, 1, -1));
        assertFalse(Tuner.withinDeadband(100, 100_000, 1, -1));
        assertFalse(Tuner.withinDeadband(100, 99, 5000, -1));
    }

    /**
     * <p>With the one-step deadband, a move of one step is held and a move of two
     * is made - the shake dies and the trend survives.
     */
    @Test
    public void oneStepIsHeldAndTwoAreNot() {
        assertTrue(Tuner.withinDeadband(6, 5, 1, ONE_STEP));
        assertTrue(Tuner.withinDeadband(6, 7, 1, ONE_STEP));
        assertFalse(Tuner.withinDeadband(6, 4, 1, ONE_STEP));
        assertFalse(Tuner.withinDeadband(6, 8, 1, ONE_STEP));
    }

    /**
     * <p>The deadband is at least one tuning step, so a parameter with a coarse step
     * is not shaken by moves below its own granularity either.
     */
    @Test
    public void theDeadbandIsNeverSmallerThanTheStep() {
        assertTrue(Tuner.withinDeadband(50_000, 45_000, 5000, ONE_STEP));
        assertFalse(Tuner.withinDeadband(50_000, 44_999, 5000, ONE_STEP));
    }

    /**
     * <p>A percentage widens the band around the running value for a parameter whose
     * one step is far too fine to be the noise floor - a 10% band at 20,000 holds a
     * 1,500 ask and makes a 2,500 one.
     */
    @Test
    public void aPercentageBandIsMeasuredAgainstTheRunningValue() {
        assertTrue(Tuner.withinDeadband(20_000, 18_500, 1, 10));
        assertFalse(Tuner.withinDeadband(20_000, 17_500, 1, 10));
        assertTrue(Tuner.withinDeadband(20_000, 21_000, 1, 10));
    }

    /**
     * <p>A running value of zero cannot carry a percentage, so the step floor is
     * what bounds it - a parameter parked at 0 still moves when asked for more than
     * a step.
     */
    @Test
    public void aZeroValueIsBoundedByTheStepNotThePercentage() {
        assertTrue(Tuner.withinDeadband(0, 1, 1, 50));
        assertFalse(Tuner.withinDeadband(0, 2, 1, 50));
    }

    /**
     * <p>The measured shake, replayed: a signal that asks for 5 on one pass and 7 on
     * the next, 39 times, against a parameter holding 6. Not one of those asks is
     * applied, and none of them is logged.
     */
    @Test
    public void aMeasuredShakeAppliesNothing() {
        int current = 6;
        int applied = 0;
        for (int pass = 0; pass < 39; pass++) {
            int asked = current == 6 ? (pass % 2 == 0 ? 5 : 7) : 6;
            if (!Tuner.withinDeadband(current, asked, 1, ONE_STEP)) {
                current = asked;
                applied++;
            }
        }
        assertEquals("the shake still moved the parameter", 0, applied);
        assertEquals(6, current);
    }

    /**
     * <p>A real trend is still followed: a signal drifting one unit a cycle moves the
     * parameter every other cycle, one step behind. Lag, not a frozen value.
     */
    @Test
    public void aDriftIsStillFollowed() {
        int current = 100;
        int applied = 0;
        for (int pass = 0; pass < 20; pass++) {
            int asked = 100 - pass;
            if (!Tuner.withinDeadband(current, asked, 1, ONE_STEP)) {
                current = asked;
                applied++;
            }
        }
        assertTrue("the drift was frozen at " + current, applied >= 9);
        assertTrue("the parameter must track the drift, ended at " + current, current <= 91);
    }

    /**
     * <p>A move that clears the band is not held at all - the deadband answers small
     * asks, it does not ramp large ones.
     */
    @Test
    public void aMovePastTheBandIsNotHeld() {
        assertFalse(Tuner.withinDeadband(100, 40, 1, ONE_STEP));
        assertFalse(Tuner.withinDeadband(100, 160, 1, ONE_STEP));
    }
}
