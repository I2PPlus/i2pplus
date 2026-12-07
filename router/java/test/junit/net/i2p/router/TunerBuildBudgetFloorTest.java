package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The build reply budget may not be walked below the time a build that did
 * succeed demonstrably took.
 *
 * <p>Measured on a live router over 98 minutes: the tuned budget sat at its 5000 ms
 * floor while successful client builds averaged 5571 ms and the slow ones that still
 * succeeded averaged 15442 ms. A later 30-minute window showed the same pin at
 * 5000 ms against a 4560 ms average - the floor had become the p50 of the builds it
 * was meant to cover, and 187 outbound and 105 inbound builds expired at it while
 * replies were still arriving at 10-12s ({@code Handled reply in 11804ms}). The
 * budget is not only a deadline - {@code
 * BuildExecutor} caps its latency-derived adaptive deadline at this value plus
 * LATENCY_HEADROOM_MS - so a budget under the measured build time lowers the ceiling
 * for every build that follows it.
 *
 * <p>The decrease paths in {@code BuildRequestTimeoutParam.computeTarget} each consult
 * {@link Tuner#mayLowerBuildBudget(int, int, double)}; the increase path uses the same
 * measurement, so the pair holds the value in a band rather than letting one side walk
 * it to a constant floor.
 *
 * @since 0.9.72+
 */
public class TunerBuildBudgetFloorTest {

    /** The measured successful-build average, in ms. */
    private static final double MEASURED = 5571;

    /** The shipped step of the build request timeout param. */
    private static final int STEP = 1000;

    /** The live budget at measurement, pinned at the param's floor. */
    private static final int AT_FLOOR = 5000;

    /**
     * The live state is a defect, not a setting: the floor is below what a
     * successful build took.
     */
    @Test
    public void testTheFloorSitsBelowTheMeasuredBuildTime() {
        assertTrue("5000 ms floor must be below the measured 5571 ms build", AT_FLOOR < MEASURED);
        assertFalse("and the param may not step down from there",
                    Tuner.mayLowerBuildBudget(AT_FLOOR, STEP, MEASURED));
    }

    /** A step that stays at or above the measured time is allowed. */
    @Test
    public void testAStepThatStaysAboveTheMeasurementIsAllowed() {
        assertTrue(Tuner.mayLowerBuildBudget(7000, STEP, MEASURED));
        assertTrue("exactly at the measurement is still allowed",
                   Tuner.mayLowerBuildBudget((int) MEASURED + STEP, STEP, MEASURED));
        assertFalse("one ms short is not",
                    Tuner.mayLowerBuildBudget((int) MEASURED + STEP - 1, STEP, MEASURED));
    }

    /** A double step is held to the same bar, not to half of it. */
    @Test
    public void testADoubleStepIsHeldToTheSameBar() {
        assertFalse(Tuner.mayLowerBuildBudget(7000, STEP * 2, MEASURED));
        assertTrue(Tuner.mayLowerBuildBudget(8000, STEP * 2, MEASURED));
    }

    /**
     * No data allows the step. An idle router has nothing to be conservative
     * about, and a param that refused to move on empty stats would sit wherever
     * startup left it.
     */
    @Test
    public void testNoDataAllowsTheStep() {
        assertTrue(Tuner.mayLowerBuildBudget(AT_FLOOR, STEP, Double.NaN));
        assertTrue(Tuner.mayLowerBuildBudget(AT_FLOOR, STEP, 0));
        assertTrue(Tuner.mayLowerBuildBudget(AT_FLOOR, STEP, -1));
    }

    /**
     * The raise predicate and the decrease gate cannot both hold, so the value
     * settles in a band instead of oscillating: it is raised while under the
     * measurement and may only be lowered while at least one step clear of it.
     */
    @Test
    public void testRaiseAndLowerCannotBothFire() {
        for (int current = 1000; current <= 60_000; current += 100) {
            boolean raise = current < MEASURED;
            boolean lower = Tuner.mayLowerBuildBudget(current, STEP, MEASURED);
            assertFalse("budget " + current + " would both raise and lower", raise && lower);
        }
    }

    /** Walking down from a high budget stops at the measurement, not at the floor. */
    @Test
    public void testWalkingDownStopsAtTheMeasurement() {
        int current = 30_000;
        int passes = 0;
        while (Tuner.mayLowerBuildBudget(current, STEP, MEASURED) && passes < 100) {
            current -= STEP;
            passes++;
        }
        assertTrue("walked to " + current + ", below the measured build time", current >= MEASURED);
        assertTrue("and it stopped within one step of it: " + current, current < MEASURED + STEP);
    }

    /**
     * The measured router: successful client builds averaged 4560 ms while the
     * budget sat pinned at its 5000 ms hard floor, so the floor was the p50 of the
     * builds it was meant to cover and 187 outbound and 105 inbound builds expired
     * at it in the same 30 minutes. The floor the measurements support is above
     * that hard floor.
     */
    @Test
    public void testTheMeasuredRouterWouldNotSitAtTheHardFloor() {
        int floor = Tuner.buildBudgetFloorMs(4560, 12_300, 5000, 30_000);
        assertTrue("floor " + floor + " sits at the p50 it replaced", floor > 5000);
        assertTrue("and above the average successful build", floor > 4560);
    }

    /** An average is not a bound: the floor clears it by the multiplier. */
    @Test
    public void testTheFloorClearsTheAverageByTheMultiplier() {
        int floor = Tuner.buildBudgetFloorMs(4000, Double.NaN, 5000, 30_000);
        assertEquals((int) (4000 * Tuner.BUILD_BUDGET_FLOOR_MULTIPLIER), floor);
    }

    /**
     * Builds that were slow and still succeeded are the network's own answer to how
     * long waiting is worth, so they cap what the multiplier asks for.
     */
    @Test
    public void testSlowSuccessfulBuildsCapTheFloor() {
        assertEquals("capped at the slow-build average", 12_300,
                     Tuner.buildBudgetFloorMs(9000, 12_300, 5000, 30_000));
        assertTrue("and never above it",
                   Tuner.buildBudgetFloorMs(20_000, 12_300, 5000, 30_000) <= 12_300);
    }

    /** No measurements leave the parameter's own floor alone. */
    @Test
    public void testNoDataUsesTheHardFloor() {
        assertEquals(5000, Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, 5000, 30_000));
        assertEquals(5000, Tuner.buildBudgetFloorMs(0, 0, 5000, 30_000));
        assertEquals(5000, Tuner.buildBudgetFloorMs(-1, -1, 5000, 30_000));
    }

    /** The floor is always inside the parameter's bounds, whatever the stats say. */
    @Test
    public void testTheFloorStaysInsideTheBounds() {
        assertEquals("a long-build network cannot ask for more than the ceiling", 30_000,
                     Tuner.buildBudgetFloorMs(20_000, 40_000, 5000, 30_000));
        assertEquals("a fast network cannot ask for less than the hard floor", 5000,
                     Tuner.buildBudgetFloorMs(1000, 1200, 5000, 30_000));
    }

    /**
     * The floor and the decrease gate cannot both hold at the hard floor, so the
     * value cannot park there while the measurements say builds take longer.
     */
    @Test
    public void testTheFloorAndTheRaiseCannotBothBeStuck() {
        int floor = Tuner.buildBudgetFloorMs(MEASURED, Double.NaN, 5000, 30_000);
        for (int current = 5000; current <= 30_000; current += 100) {
            boolean raise = current < floor;
            boolean lower = Tuner.mayLowerBuildBudget(current, STEP, MEASURED);
            if (raise && lower) {
                assertTrue("budget " + current + " both raises and lowers, and the floor is " + floor,
                           current >= MEASURED);
            }
        }
    }
}
