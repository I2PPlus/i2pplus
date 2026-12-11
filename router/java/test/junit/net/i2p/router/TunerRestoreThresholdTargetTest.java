package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Where the concurrency restore threshold should be moved, the timeout rate below
 * which the build ceiling climbs back and a dispatch pass drains its queued builds
 * instead of rationing them.
 *
 * <p>The throttle edge of this band has been Tuned since 0.9.71; the restore edge
 * was fixed at 15%. Measured over 8h45m on a live router the throttle edge sat
 * pinned at its 50% maximum while the fixed edge held the per-iteration cap at 8.0
 * against 248.7 starved builds a pass, with those timeouts spread over 118-180
 * peers - rationing that starved every pool and relieved nobody.
 *
 * @since 0.9.72+
 */
public class TunerRestoreThresholdTargetTest {

    /** <p>The parameter's own bounds. */
    private static final int MIN = 5;
    private static final int MAX = 45;

    /**
     * <p>Builds nothing; the rule under test is static and this class holds no state.
     */
    public TunerRestoreThresholdTargetTest() {
    }

    /** <p>No data holds the value rather than moving it on the strength of nothing. */
    @Test
    public void noDataHoldsTheValue() {
        assertEquals(15, Tuner.restoreThresholdTarget(15, 50, Double.NaN, true, MIN, MAX));
        assertEquals(30, Tuner.restoreThresholdTarget(30, 50, Double.NaN, false, MIN, MAX));
    }

    /**
     * <p>Timeouts above the throttle edge mean the band is doing its job - the ceiling
     * is being cut, and it should not climb back until the rate falls further.
     */
    @Test
    public void timeoutsAboveTheThrottleEdgeLowerIt() {
        assertEquals(10, Tuner.restoreThresholdTarget(15, 50, 55, false, MIN, MAX));
        assertEquals(MIN, Tuner.restoreThresholdTarget(5, 50, 90, true, MIN, MAX));
    }

    /**
     * <p>Timeouts below the current threshold while pools still want builds raises it:
     * the rationing is costing pools builds and relieving nothing.
     */
    @Test
    public void starvedPoolsUnderTheThresholdRaiseIt() {
        assertEquals(20, Tuner.restoreThresholdTarget(15, 50, 12, true, MIN, MAX));
    }

    /**
     * <p>Nothing to raise it for: a healthy network whose pools are already at target
     * has no starvation to trade against, and the value stays put.
     */
    @Test
    public void noStarvationLeavesTheValueAlone() {
        assertEquals(15, Tuner.restoreThresholdTarget(15, 50, 12, false, MIN, MAX));
    }

    /**
     * <p>The raise never reaches the throttle edge - the two are a hysteresis pair, and
     * a restore threshold at or above the throttle threshold would let one reading
     * both cut the ceiling and restore it.
     */
    @Test
    public void theRaiseStaysBelowTheThrottleEdge() {
        assertEquals(35, Tuner.restoreThresholdTarget(30, 40, 10, true, MIN, MAX));
        assertEquals(10, Tuner.restoreThresholdTarget(10, 15, 5, true, MIN, MAX));
    }

    /**
     * <p>A value left above the ceiling by the other edge moving underneath it is pulled
     * back in one cycle, without waiting for a raise or a lower to ask for it.
     */
    @Test
    public void aValueAboveTheCeilingIsPulledBack() {
        assertEquals(40, Tuner.restoreThresholdTarget(45, 45, 44, false, MIN, MAX));
    }

    /** <p>The parameter's own bounds hold in both directions. */
    @Test
    public void theRangeHolds() {
        assertEquals(MIN, Tuner.restoreThresholdTarget(MIN, 50, 99, false, MIN, MAX));
        assertEquals(MAX, Tuner.restoreThresholdTarget(MAX, 100, 10, true, MIN, MAX));
    }

    /**
     * <p>A rate sitting between the restore threshold and the throttle edge is the
     * middle of the band: neither branch fires and the value is left where it is.
     */
    @Test
    public void theMiddleOfTheBandHoldsTheValue() {
        assertEquals(20, Tuner.restoreThresholdTarget(20, 50, 35, true, MIN, MAX));
    }
}
