package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests how demand-side build parameters behave while builds are timing out.
 * <p>A low build success rate reads as "too few tunnels are being built", so the
 * spare tunnel buffer and the untested tunnel cap both walk up. When the loss is
 * timeouts the attempts are not failing to start - they start and never answer,
 * and each one occupies a reply window the next would have needed. Measured on a
 * live router: spare buffer 8 and untested cap 8, four times each default, with
 * 33 builds in flight and 40% of them timing out, while the concurrency cap sat
 * at its floor. Demand and supply were moving in opposite directions from the
 * same signal.
 * <p>These tests pin the coherence rule: while the timeout rate is above the
 * limit, the shipped default is the ceiling - a value above it steps back down,
 * a value at it holds, and a value below it is left to the normal ladder.
 *
 * @since 0.9.72+
 */
public class TunerDemandSupplyCoherenceTest {

    /** <p>The spare buffer and untested cap both step by one. */
    private static final int STEP = 1;

    /** <p>Code default of both parameters under test. */
    private static final int DEFAULT = 2;

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerDemandSupplyCoherenceTest() {
    }

    /**
     * <p>A timeout rate that has recorded nothing is not evidence, and a rate at
     * the limit is not over it - either way the ladder decides on its own.
     */
    @Test
    public void testNoOpinionWithoutTimeoutEvidence() {
        double limit = Tuner.BaseParam.DEMAND_TIMEOUT_RATE_PCT;
        assertEquals(-1, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, Double.NaN));
        assertEquals(-1, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, limit));
        assertEquals(-1, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, 5));
    }

    /**
     * <p>Above the limit, demand sitting over its default steps back down by the
     * parameter's own step.
     */
    @Test
    public void testDemandAboveDefaultStepsBack() {
        assertEquals(7, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, 40));
        assertEquals(3, Tuner.BaseParam.demandTimeoutTarget(4, DEFAULT, STEP, 40));
    }

    /**
     * <p>The default is a floor for the release, not a value to undershoot: the
     * shipped setting is what the subsystem runs on with no measurement at all.
     */
    @Test
    public void testReleaseStopsAtDefault() {
        assertEquals(DEFAULT, Tuner.BaseParam.demandTimeoutTarget(DEFAULT + 1, DEFAULT, STEP, 90));
        // A wide step stops at the default rather than jumping past it, and the
        // next pass finishes the walk.
        assertEquals(4, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, 4, 90));
        assertEquals(DEFAULT, Tuner.BaseParam.demandTimeoutTarget(4, DEFAULT, 4, 90));
    }

    /**
     * <p>Sitting on the default with builds timing out holds there - the raise
     * branches must not walk demand past it.
     */
    @Test
    public void testAtDefaultHolds() {
        assertEquals(DEFAULT, Tuner.BaseParam.demandTimeoutTarget(DEFAULT, DEFAULT, STEP, 40));
    }

    /**
     * <p>Below the default the parameter still has room the shipped setting
     * already allows, so the normal ladder keeps its move.
     */
    @Test
    public void testBelowDefaultLeftToLadder() {
        assertEquals(-1, Tuner.BaseParam.demandTimeoutTarget(1, DEFAULT, STEP, 40));
    }

    /**
     * <p>Repeated passes walk the measured live state - a spare buffer of 8 against
     * a default of 2 - back to the default and hold it there.
     */
    @Test
    public void testWalksBackToDefaultAndHolds() {
        int value = 8;
        for (int i = 0; i < 20; i++) {
            int next = Tuner.BaseParam.demandTimeoutTarget(value, DEFAULT, STEP, 40);
            value = next < 0 ? value : next;
        }
        assertEquals(DEFAULT, value);
        assertEquals(DEFAULT, Tuner.BaseParam.demandTimeoutTarget(value, DEFAULT, STEP, 40));
    }

    /**
     * <p>A step of zero cannot stall the release - it still moves one per pass.
     */
    @Test
    public void testZeroStepStillMoves() {
        assertEquals(7, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, 0, 40));
    }

    /**
     * <p>The limit is a rate, not a count: it sits below the 40% the live router
     * measured and above the band a healthy router runs in.
     */
    @Test
    public void testLimitSitsBetweenHealthyAndMeasuredRates() {
        double limit = Tuner.BaseParam.DEMAND_TIMEOUT_RATE_PCT;
        assertEquals(20, limit, 0.001);
        assertEquals(-1, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, limit - 0.1));
        assertEquals(7, Tuner.BaseParam.demandTimeoutTarget(8, DEFAULT, STEP, limit + 0.1));
    }
}
