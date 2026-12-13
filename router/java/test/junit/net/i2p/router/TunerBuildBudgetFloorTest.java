package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.stat.RateConstants;
import net.i2p.router.tunnel.pool.BuildExecutor;

/**
 * <p>The build reply budget may not be walked below the time a build that did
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
 * <p>A second measurement sets the floor from the other side: {@code
 * tunnel.buildClientLate} records the builds that were answered <em>after</em> their
 * own deadline, and it is the only view of the tail the deadline cut off. Measured on
 * a live router over 2h on 2026-12-08: 19 samples averaging 30,346 ms, 230 rows saying
 * {@code Build answered after its deadline} at 23-64s, against an inbound deadline
 * pinned at 21-26s because {@code BuildExecutor} caps its latency-derived deadline at
 * this parameter plus LATENCY_HEADROOM_MS. The base had walked to 6,056 ms while the
 * network was still answering at 30s.
 *
 * @since 0.9.72+
 */
public class TunerBuildBudgetFloorTest {

    /**
     * <p>Builds nothing - every rule under test is a static of {@link Tuner}, and the
     * measurements they read are passed in as arguments.
     */
    public TunerBuildBudgetFloorTest() {}

    /** <p>The measured successful-build average, in ms. */
    private static final double MEASURED = 5571;

    /** <p>The shipped step of the build request timeout param. */
    private static final int STEP = 1000;

    /** <p>The live budget at measurement, pinned at the param's floor. */
    private static final int AT_FLOOR = 5000;

    /**
     * <p>The floor the 2026-12-12 window supports: late answers averaged 22,249 ms
     * at a 8.9% share of expired builds, so the late term asks for 22,249 less the
     * 15,000 ms headroom {@code BuildExecutor} adds on top of this parameter.
     */
    private static final int FLOOR_LIVE = 7249;

    /**
     * <p>The live state is a defect, not a setting: the floor is below what a
     * successful build took.
     */
    @Test
    public void testTheFloorSitsBelowTheMeasuredBuildTime() {
        assertTrue("5000 ms floor must be below the measured 5571 ms build", AT_FLOOR < MEASURED);
        assertFalse("and the param may not step down from there",
                    Tuner.mayLowerBuildBudget(AT_FLOOR, STEP, MEASURED));
    }

    /** <p>A step that stays at or above the measured time is allowed. */
    @Test
    public void testAStepThatStaysAboveTheMeasurementIsAllowed() {
        assertTrue(Tuner.mayLowerBuildBudget(7000, STEP, MEASURED));
        assertTrue("exactly at the measurement is still allowed",
                   Tuner.mayLowerBuildBudget((int) MEASURED + STEP, STEP, MEASURED));
        assertFalse("one ms short is not",
                    Tuner.mayLowerBuildBudget((int) MEASURED + STEP - 1, STEP, MEASURED));
    }

    /** <p>A double step is held to the same bar, not to half of it. */
    @Test
    public void testADoubleStepIsHeldToTheSameBar() {
        assertFalse(Tuner.mayLowerBuildBudget(7000, STEP * 2, MEASURED));
        assertTrue(Tuner.mayLowerBuildBudget(8000, STEP * 2, MEASURED));
    }

    /**
     * <p>No data allows the step. An idle router has nothing to be conservative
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
     * <p>The raise predicate and the decrease gate cannot both hold, so the value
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

    /** <p>Walking down from a high budget stops at the measurement, not at the floor. */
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
     * <p>The measured router: successful client builds averaged 4560 ms while the
     * budget sat pinned at its 5000 ms hard floor, so the floor was the p50 of the
     * builds it was meant to cover and 187 outbound and 105 inbound builds expired
     * at it in the same 30 minutes. The floor the measurements support is above
     * that hard floor.
     */
    @Test
    public void testTheMeasuredRouterWouldNotSitAtTheHardFloor() {
        int floor = Tuner.buildBudgetFloorMs(4560, 12_300, Double.NaN, Double.NaN, 5000, 30_000);
        assertTrue("floor " + floor + " sits at the p50 it replaced", floor > 5000);
        assertTrue("and above the average successful build", floor > 4560);
    }

    /** <p>An average is not a bound: the floor clears it by the multiplier. */
    @Test
    public void testTheFloorClearsTheAverageByTheMultiplier() {
        int floor = Tuner.buildBudgetFloorMs(4000, Double.NaN, Double.NaN, Double.NaN, 5000, 30_000);
        assertEquals((int) (4000 * Tuner.BUILD_BUDGET_FLOOR_MULTIPLIER), floor);
    }

    /**
     * <p>Builds that were slow and still succeeded are the network's own answer to how
     * long waiting is worth, so they cap what the multiplier asks for.
     */
    @Test
    public void testSlowSuccessfulBuildsCapTheFloor() {
        assertEquals("capped at the slow-build average", 12_300,
                     Tuner.buildBudgetFloorMs(9000, 12_300, Double.NaN, Double.NaN, 5000, 30_000));
        assertTrue("and never above it",
                   Tuner.buildBudgetFloorMs(20_000, 12_300, Double.NaN, Double.NaN,
                                            5000, 30_000) <= 12_300);
    }

    /** <p>No measurements leave the parameter's own floor alone. */
    @Test
    public void testNoDataUsesTheHardFloor() {
        assertEquals(5000,
                     Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                                               5000, 30_000));
        assertEquals(5000, Tuner.buildBudgetFloorMs(0, 0, Double.NaN, Double.NaN, 5000, 30_000));
        assertEquals(5000, Tuner.buildBudgetFloorMs(-1, -1, Double.NaN, Double.NaN, 5000, 30_000));
    }

    /** <p>The floor is always inside the parameter's bounds, whatever the stats say. */
    @Test
    public void testTheFloorStaysInsideTheBounds() {
        assertEquals("a long-build network cannot ask for more than the ceiling", 30_000,
                     Tuner.buildBudgetFloorMs(20_000, 40_000, Double.NaN, Double.NaN, 5000, 30_000));
        assertEquals("a fast network cannot ask for less than the hard floor", 5000,
                     Tuner.buildBudgetFloorMs(1000, 1200, Double.NaN, Double.NaN, 5000, 30_000));
    }

    /**
     * <p>The floor and the decrease gate cannot both hold at the hard floor, so the
     * value cannot park there while the measurements say builds take longer.
     */
    @Test
    public void testTheFloorAndTheRaiseCannotBothBeStuck() {
        int floor = Tuner.buildBudgetFloorMs(MEASURED, Double.NaN, Double.NaN, Double.NaN,
                                              5000, 30_000);
        for (int current = 5000; current <= 30_000; current += 100) {
            boolean raise = current < floor;
            boolean lower = Tuner.mayLowerBuildBudget(current, STEP, MEASURED);
            if (raise && lower) {
                assertTrue("budget " + current + " both raises and lowers, and the floor is " + floor,
                           current >= MEASURED);
            }
        }
    }

    /** <p>The live late-answer average - 19 builds answered after their own deadline. */
    private static final double LATE_ANSWER_MS = 30_346;

    /**
     * <p>A share of expired builds coming back answered at which the tail is worth
     * holding slots for - above the parameter's threshold, used by the tests that
     * are about the tail's <i>duration</i> rather than about whether it counts.
     */
    private static final double SHARE_JUSTIFIES = 0.2d;

    /**
     * <p>The live router: successful builds averaged 4,560 ms and the slow ones that
     * still succeeded 12,300 ms, so the success-derived floor was 9,120 ms - while
     * the network answered 19 builds at 30,346 ms after their deadline, 9.5% of the
     * builds it expired. The late tail is the higher measurement and the floor
     * follows it, because the base caps the deadline BuildExecutor actually uses.
     */
    @Test
    public void lateAnswersRaiseTheFloorAboveTheSuccessfulBuilds() {
        int fromSuccess = Tuner.buildBudgetFloorMs(4560, 12_300, Double.NaN, Double.NaN,
                                                   5000, 30_000);
        int withLate = Tuner.buildBudgetFloorMs(4560, 12_300, LATE_ANSWER_MS, SHARE_JUSTIFIES,
                                                5000, 30_000);
        assertTrue("floor " + withLate + " must clear the success-only floor " + fromSuccess,
                   withLate > fromSuccess);
        assertEquals("the late answer less the headroom BuildExecutor adds on top",
                     (int) (LATE_ANSWER_MS - BuildExecutor.LATENCY_HEADROOM_MS), withLate);
    }

    // ---- how much of the expired population the tail accounts for ----

    /**
     * <p>The 8h45m measurement: 15,818 client builds expired and 117 of them were
     * answered afterwards. The tail was real and it was almost the whole population
     * of nothing - 0.74% - and its 23-29s average was the binding half of this
     * floor, holding the budget 2-6s above twice the successful-build average to
     * catch one build in 135.
     */
    @Test
    public void lateAnswerShareIsMeasuredAgainstTheExpirations() {
        assertEquals(0.0074d, Tuner.lateAnswerShare(117, 15_818), 0.0001d);
        assertEquals(1d, Tuner.lateAnswerShare(10, 10), 0d);
    }

    /**
     * <p>A late answer is also an expired build, so the denominator is the expirations
     * alone. Adding the two together would report the same tail at half its size and
     * hide it under the threshold.
     */
    @Test
    public void nothingExpiredHasNoShare() {
        assertTrue(Double.isNaN(Tuner.lateAnswerShare(0, 0)));
        assertTrue(Double.isNaN(Tuner.lateAnswerShare(3, 0)));
    }

    /**
     * <p>The state that made this parameter a throughput tax: the late answers are the
     * only measurement available, their average is high, and they are 0.74% of the
     * builds that expired. Holding every expired build's slot for longer to catch
     * them costs the build capacity the pools are already short of, so the term
     * stands down and the successful-build average sizes the budget.
     */
    @Test
    public void aTailTooSmallToPayForItselfLeavesTheFloorToTheSuccessfulBuilds() {
        int fromSuccess = Tuner.buildBudgetFloorMs(4560, 12_300, Double.NaN, Double.NaN,
                                                   5000, 30_000);
        assertEquals(fromSuccess,
                     Tuner.buildBudgetFloorMs(4560, 12_300, LATE_ANSWER_MS, 0.0074d, 5000, 30_000));
        // And with no success average to fall back on, the floor is the parameter's
        // own minimum rather than a value justified by nothing.
        assertEquals(5000, Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, LATE_ANSWER_MS,
                                                    0.0074d, 5000, 30_000));
    }

    /**
     * <p>No share data is not a small share. A window that recorded no expirations
     * keeps the term the earlier release shipped, rather than concluding the tail is
     * worthless from having measured nothing.
     */
    @Test
    public void noShareDataKeepsTheLateAnswerFloor() {
        assertEquals((int) (LATE_ANSWER_MS - BuildExecutor.LATENCY_HEADROOM_MS),
                     Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, LATE_ANSWER_MS, Double.NaN,
                                              5000, 30_000));
    }

    /** <p>The threshold is inclusive, and the share below it is the one that stands down. */
    @Test
    public void theShareThresholdIsInclusive() {
        double at = Tuner.LATE_ANSWER_SHARE_MIN;
        assertEquals((int) (LATE_ANSWER_MS - BuildExecutor.LATENCY_HEADROOM_MS),
                     Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, LATE_ANSWER_MS, at,
                                              5000, 30_000));
        assertEquals(5000, Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, LATE_ANSWER_MS,
                                                    at - 0.001d, 5000, 30_000));
    }

    /**
     * <p>A late answer the headroom alone covers asks for nothing: the deadline is the
     * base plus the headroom, so a build answered inside that span was never cut
     * off by the base at all.
     */
    @Test
    public void lateAnswersInsideTheHeadroomAskForNothing() {
        long headroom = BuildExecutor.LATENCY_HEADROOM_MS;
        // The success-derived floor here is 8,000 ms, so the late term only takes
        // over past 8,000 + headroom.
        assertEquals(8000, Tuner.buildBudgetFloorMs(4000, Double.NaN, headroom, SHARE_JUSTIFIES,
                                                     5000, 30_000));
        assertEquals(8000,
                     Tuner.buildBudgetFloorMs(4000, Double.NaN, 8000 + headroom, SHARE_JUSTIFIES,
                                               5000, 30_000));
        assertEquals(8001,
                     Tuner.buildBudgetFloorMs(4000, Double.NaN, 8001 + headroom, SHARE_JUSTIFIES,
                                               5000, 30_000));
    }

    /**
     * <p>The slow-success average caps what the multiplier asks for, and must not cap
     * the late-answer floor with it: the two measure different builds, and letting
     * a 12,300 ms slow average pull a 15,000 ms late-answer floor down re-cuts the
     * tail that produced the sample.
     */
    @Test
    public void slowSuccessfulBuildsDoNotCapTheLateAnswerFloor() {
        assertEquals(12_300, Tuner.buildBudgetFloorMs(9000, 12_300, Double.NaN, Double.NaN,
                                                       5000, 30_000));
        assertEquals(15_000, Tuner.buildBudgetFloorMs(9000, 12_300, 30_000, SHARE_JUSTIFIES,
                                                       5000, 30_000));
    }

    /**
     * <p>Late answers set the floor even when no build succeeded in the window. A
     * router whose builds all miss their deadline has no success average to size
     * from, and the answers that came late are the only measurement there is.
     */
    @Test
    public void lateAnswersAloneSetTheFloor() {
        assertEquals(15_000,
                     Tuner.buildBudgetFloorMs(Double.NaN, Double.NaN, 30_000, SHARE_JUSTIFIES,
                                               5000, 30_000));
    }

    /** <p>No late answers in the window leave the floor exactly as the other two made it. */
    @Test
    public void noLateAnswersLeaveTheFloorAlone() {
        int without = Tuner.buildBudgetFloorMs(4560, 12_300, Double.NaN, Double.NaN, 5000, 30_000);
        assertEquals(without, Tuner.buildBudgetFloorMs(4560, 12_300, 0, SHARE_JUSTIFIES,
                                                        5000, 30_000));
        assertEquals(without, Tuner.buildBudgetFloorMs(4560, 12_300, -1, SHARE_JUSTIFIES,
                                                        5000, 30_000));
    }

    /** <p>The parameter's own ceiling bounds the late-answer floor like any other term. */
    @Test
    public void lateAnswersCannotPushTheFloorPastTheCeiling() {
        assertEquals(30_000, Tuner.buildBudgetFloorMs(4000, Double.NaN, 90_000, SHARE_JUSTIFIES,
                                                       5000, 30_000));
    }

    /** <p>The gate covers the floor itself and the one step above it, no further. */
    @Test
    public void rampIsGatedWithinOneStepOfTheFloor() {
        assertTrue(Tuner.rampLeavesMeasuredFloor(FLOOR_LIVE, FLOOR_LIVE, STEP));
        assertTrue(Tuner.rampLeavesMeasuredFloor(FLOOR_LIVE + STEP, FLOOR_LIVE, STEP));
        assertFalse(Tuner.rampLeavesMeasuredFloor(FLOOR_LIVE + 2 * STEP, FLOOR_LIVE, STEP));
    }

    /**
     * <p>The floor is a bound, not a target, and the rule used to treat it as a
     * target: its decrease branch floors at the measured floor while its
     * timeout-rate ramp raises by one step, so a budget that reached the floor was
     * walked off it and back on again on alternate passes. Measured live over
     * 2h08m, {@code i2p.tunnel.build.requestTimeout} moved 343 times with 178
     * reversals - a change every 22 seconds - while the timeout-rate signal that
     * drives both branches never changed state.
     * <p>Replaying the two branches with the live measurements: successful builds
     * averaged 3,198 ms, slow successes 15,987 ms and late answers 22,249 ms at a
     * 8.9% share, which puts the floor at 7,249 ms. Gated, the budget reaches the
     * floor and stays there; ungated, it crosses the boundary on every pass.
     */
    @Test
    public void budgetRestsOnTheFloorInsteadOfBouncingOffIt() {
        int ungated = walkBudget(false);
        int gated = walkBudget(true);
        assertTrue("the ungated rule moves the budget on almost every pass", ungated >= 15);
        assertTrue("the gated rule settles: " + gated + " moves in 20 passes", gated <= 2);
    }

    /**
     * <p>Runs the two branches that meet at the floor for twenty passes with the
     * live measurements, and counts how many of them move the budget.
     *
     * @param gated true to consult {@link Tuner#rampLeavesMeasuredFloor(int, int, int)}
     *              in the ramp branch, as the rule does now
     * @return the number of passes that changed the value
     */
    private static int walkBudget(boolean gated) {
        // The live window: buildClientSuccess 3198 ms, buildClientLate 22249 ms at
        // a 8.9% share of expired builds, and the timeout-rate ramp firing.
        double successMs = 3198;
        int floor = Tuner.buildBudgetFloorMs(successMs, 15_987, 22_249, 0.089, 5000, 30_000);
        int current = floor + 2 * STEP;
        int moves = 0;
        for (int pass = 0; pass < 20; pass++) {
            int next;
            if (current > floor && successMs < current * 0.5 &&
                Tuner.mayLowerBuildBudget(current, STEP, successMs)) {
                next = Math.max(floor, current - STEP);
            } else if (!gated || !Tuner.rampLeavesMeasuredFloor(current, floor, STEP)) {
                next = current + STEP;
            } else {
                next = current;
            }
            if (next != current) {moves++;}
            current = next;
        }
        return moves;
    }

    /**
     * <p>The floor moves onto the parameter's own step grid, so a value can only ever
     * be one the parameter could have stepped to itself.
     */
    @Test
    public void floorLandsOnTheStepGrid() {
        assertEquals(6000, Tuner.budgetFloorOnStepGrid(6454, STEP, 5000));
        assertEquals(6000, Tuner.budgetFloorOnStepGrid(6999, STEP, 5000));
        assertEquals(6000, Tuner.budgetFloorOnStepGrid(6000, STEP, 5000));
        assertEquals(5000, Tuner.budgetFloorOnStepGrid(5999, STEP, 5000));
    }

    /**
     * <p>Rounding is down, never up: this is a bound the budget must not go under, and
     * a floor of 5,001ms rounded up would demand 6,000ms - the jitter amplified. The
     * hard floor still wins when the grid would fall under it, and a parameter with no
     * step of its own is left alone.
     */
    @Test
    public void floorRoundsDownAndNeverUnderItsMinimum() {
        assertEquals(5000, Tuner.budgetFloorOnStepGrid(5001, STEP, 5000));
        assertEquals(4750, Tuner.budgetFloorOnStepGrid(4999, STEP, 4750));
        assertEquals(4750, Tuner.budgetFloorOnStepGrid(1000, STEP, 4750));
        assertEquals(6454, Tuner.budgetFloorOnStepGrid(6454, 0, 5000));
        assertEquals(6454, Tuner.budgetFloorOnStepGrid(6454, -1, 5000));
    }

    /**
     * <p>The defect, replayed. Measured live over 40 minutes the measurements put the
     * floor at 5,323ms to 8,323ms, a new value nearly every 15s pass, because it is
     * twice a one-minute average of a handful of builds. Every decrease path lands the
     * budget on that floor, so the parameter was rewritten 125 times - a value off its
     * own 1,000ms grid each time - while the timeout-rate signal behind both branches
     * never changed state.
     * <p>Drift inside one step is what the grid removes outright: five measurements
     * spread over 999ms are one floor. A span wider than a step still moves it, which
     * is the point - the grid moves the floor only when the measurements move by
     * something the parameter could act on in one pass.
     */
    @Test
    public void measurementNoiseInsideOneStepCannotRewriteTheParameter() {
        int[] drift = {6001, 6454, 6999, 6900, 6100};
        int grid = Tuner.budgetFloorOnStepGrid(drift[0], STEP, 5000);
        for (int floor : drift) {
            assertEquals("drift from " + drift[0] + " to " + floor + " moved the floor",
                         grid, Tuner.budgetFloorOnStepGrid(floor, STEP, 5000));
        }

        // The live 40-minute sequence: the grid never invents a move the raw floor
        // did not have, and it drops every move that was smaller than a step.
        int[] liveFloors = {5323, 6454, 7563, 8323, 8563, 7563, 6563, 5563, 5000, 7000};
        int rawMoves = 0, gridMoves = 0;
        int previousRaw = -1, previousGrid = -1;
        for (int floor : liveFloors) {
            int gridFloor = Tuner.budgetFloorOnStepGrid(floor, STEP, 5000);
            if (floor != previousRaw) {rawMoves++;}
            if (gridFloor != previousGrid) {gridMoves++;}
            previousRaw = floor;
            previousGrid = gridFloor;
            assertTrue("the grid floor " + gridFloor + " exceeds the measured " + floor,
                       gridFloor <= floor);
            assertEquals("the grid floor " + gridFloor + " is off the " + STEP + "ms step",
                         0, gridFloor % STEP);
        }
        assertTrue("the raw floor moved " + rawMoves + " times in 10 passes", rawMoves >= 9);
        assertTrue("the grid floor moved " + gridMoves + " times, no better than the raw one",
                   gridMoves < rawMoves);
    }

    /**
     * <p>A build duration that bounds a budget is never read from the one-minute
     * window. That window is the blip: it is what made the floor move on every pass.
     * The five-minute window is absent too, because the build stats register
     * one-minute, ten-minute and hourly rates only, so a five-minute read answers "no
     * such window" and the floor would fall to its hard minimum for the first hour of
     * every session.
     */
    @Test
    public void buildDurationWindowsSkipTheBlipAndTheMissingBucket() {
        long[] windows = Tuner.BUILD_DURATION_WINDOWS;
        assertTrue("a budget's bound is read over " + windows.length + " windows",
                   windows.length >= 2);
        for (long window : windows) {
            assertTrue("a one-minute average is the blip, not a bound",
                       window > RateConstants.ONE_MINUTE);
            assertTrue("the build stats carry no five-minute rate",
                       window != RateConstants.FIVE_MINUTES);
        }
        for (int i = 1; i < windows.length; i++) {
            assertTrue("windows must be longest first", windows[i - 1] > windows[i]);
        }
    }
}
