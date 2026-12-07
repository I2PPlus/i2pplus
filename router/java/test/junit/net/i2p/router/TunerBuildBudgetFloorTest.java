package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The build reply budget may not be walked below the time a build that did
 * succeed demonstrably took.
 *
 * <p>Measured on a live router over 98 minutes: the tuned budget sat at its 5000 ms
 * floor while successful client builds averaged 5571 ms and the slow ones that still
 * succeeded averaged 15442 ms. The budget is not only a deadline - {@code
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
}
