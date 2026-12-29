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
 * A move no larger than the parameter's own tuning step is held. These tests pin that the
 * shake is stopped, that a parameter which does not ask for a deadband is untouched by any
 * of it, and - measured on the build that added the band - that the band cannot hold a
 * one-step ask forever, since its floor is that step: six parameters were frozen that way
 * over 21 minutes, so the same ask held twice is released on the third cycle.
 *
 * <p>A band is measured as a share of the running value, so on a parameter whose band
 * runs to six figures it can exceed every move its rule can make, and a demand that
 * never changes size is then held forever. The last tests pin the exemption for a
 * target the RTT floor raised: measured at a 60,000ms retransmit ceiling with a 12%
 * band, the slowest peer's own estimate asked for 3,248ms inside a 7,200ms band, cycle
 * after cycle, while peers were being clamped under that ceiling.
 *
 * @since 0.9.72+
 */
public class TunerDeadbandTest {

    /** <p>The deadband the three shaking parameters are given. */
    private static final int ONE_STEP = 0;

    /** <p>The UDP retransmit ceiling the router held at its shipped default. */
    private static final int CEILING = 60_000;

    /** <p>The slowest peer's own retransmit estimate, from the transport's tail stat. */
    private static final int TAIL_FLOOR = 63_248;

    /** <p>The ceiling parameter's own tuning step, in ms. */
    private static final int CEILING_STEP = 1_000;

    /** <p>The percentage deadband the ceiling parameter asks for. */
    private static final int CEILING_DEADBAND_PCT = 12;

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

    /**
     * <p>The band on its own would have held the floor's ask: 3,248ms against a 12% band
     * of 7,200ms at the 60,000ms ceiling. That is the live state that never moved - the
     * ask does not change size, so nothing ever clears the band.
     */
    @Test
    public void theBandAloneWouldHoldAFloorDemand() {
        assertTrue(Tuner.withinDeadband(CEILING, TAIL_FLOOR, CEILING_STEP,
                                        CEILING_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(CEILING, CEILING + 1, CEILING_STEP,
                                        CEILING_DEADBAND_PCT));
    }

    /**
     * <p>A target the RTT floor raised is applied anyway. The floor is the slowest peer's
     * own retransmit estimate, not a signal straddling a threshold, and holding it left
     * peers clamped under a ceiling the rule had already agreed was too low.
     */
    @Test
    public void aFloorDemandIsNotHeld() {
        assertFalse(Tuner.deadbandHolds(CEILING, TAIL_FLOOR, CEILING_STEP,
                                        CEILING_DEADBAND_PCT, true));
    }

    /**
     * <p>The exemption covers a floor that moved this cycle's target and nothing else: a
     * one-step shake from the rule is held exactly as it was.
     */
    @Test
    public void aRuleShakeIsStillHeld() {
        assertTrue(Tuner.deadbandHolds(CEILING, CEILING - CEILING_STEP, CEILING_STEP,
                                       CEILING_DEADBAND_PCT, false));
        assertTrue(Tuner.deadbandHolds(6, 5, 1, ONE_STEP, false));
        assertFalse(Tuner.deadbandHolds(6, 4, 1, ONE_STEP, false));
    }

    /**
     * <p>The flag removes a hold, it never adds one - a parameter with no deadband, or a
     * target that is where it already is, is unaffected by it.
     */
    @Test
    public void theFlagNeverHoldsAnythingItself() {
        assertFalse(Tuner.deadbandHolds(100, 101, 1, -1, false));
        assertFalse(Tuner.deadbandHolds(100, 101, 1, -1, true));
        assertFalse(Tuner.deadbandHolds(100, 100, 1, 50, true));
    }

    /**
     * <p>An ask of exactly one step is inside the band whatever the percentage says, because
     * the band's floor is the step - and most of these ladders ask for exactly one step,
     * being written as {@code current - step}. Held forever, the tuning stops: measured over
     * 21 minutes {@code udp.peer.maxRTO} asked 59,000ms against a 60,000ms ceiling 133 times
     * and never moved, with {@code netdb.searchLimit}, {@code tunnel.pool.failureThreshold},
     * {@code router.exploreBredth}, {@code netdb.singleSearchTime} and
     * {@code netdb.maxSearchTime} held the same way.
     */
    @Test
    public void aPersistentAskIsNotHeldForever() {
        // the first two cycles, the band does its job
        assertTrue(Tuner.deadbandHolds(CEILING, 59_000, CEILING_STEP, CEILING_DEADBAND_PCT,
                                       false, 0));
        assertTrue(Tuner.deadbandHolds(CEILING, 59_000, CEILING_STEP, CEILING_DEADBAND_PCT,
                                       false, 1));
        // the third is the same ask again, which is a trend and not a shake
        assertFalse(Tuner.deadbandHolds(CEILING, 59_000, CEILING_STEP, CEILING_DEADBAND_PCT,
                                        false, 2));
        assertFalse(Tuner.deadbandHolds(CEILING, 59_000, CEILING_STEP, CEILING_DEADBAND_PCT,
                                        false, 133));
    }

    /**
     * <p>Only the same ask in a row counts toward persistence. A signal straddling a
     * threshold asks 5,750ms on one pass and 6,250ms on the next - measured on
     * {@code netdb.singleSearchTime}, 44 holds in 21 minutes - and must never accumulate
     * enough persistence to be released.
     */
    @Test
    public void onlyTheSameAskInARowCounts() {
        assertEquals(1, Tuner.heldAskCycles(Tuner.NO_HELD_ASK, 0, 5_750));
        assertEquals(2, Tuner.heldAskCycles(5_750, 1, 5_750));
        assertEquals(1, Tuner.heldAskCycles(5_750, 7, 6_250));
        assertTrue(Tuner.deadbandHolds(6_000, 5_750, 250, CEILING_DEADBAND_PCT, false, 1));
        assertTrue(Tuner.deadbandHolds(6_000, 6_250, 250, CEILING_DEADBAND_PCT, false, 1));
    }

    /**
     * <p>Persistence is a second brake, not a replacement for the floor exemption: a target
     * the slow peer's own retransmit estimate raised is released on the first cycle.
     */
    @Test
    public void aFloorDemandIsStillExemptAtOnce() {
        assertFalse(Tuner.deadbandHolds(CEILING, TAIL_FLOOR, CEILING_STEP,
                                        CEILING_DEADBAND_PCT, true, 0));
    }
}
