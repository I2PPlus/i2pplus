package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The tuning page measures a tuned value against a default the parameter can
 * actually hold.
 *
 * <p>A range ceiling is not always a constant: the retransmit backoff ceiling
 * {@code i2p.streaming.maxRTO} is bounded by the resend-delay cap, and that cap
 * is itself tuned. On a live router the resend delay settled at 1,323ms, so the
 * backoff band became 1,000-1,323 while the shipped default stayed at 8,000 -
 * a default the band cannot hold. The page drew the value 1,323 with a delta of
 * -6,677, reading as though the Tuner had cut the backoff by six and a half
 * seconds, and the history chart, whose scale comes from the deviation from that
 * same default, flattened twelve samples of a 323ms range onto one bar height.
 *
 * <p>These tests pin the clamp: a default inside the band is used as given, and
 * one outside it is moved to the bound the band allows.
 *
 * @since 0.9.72+
 */
public class TuningHelperReachableDefaultTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TuningHelperReachableDefaultTest() {
    }

    /**
     * <p>A default the band holds is used unchanged, in either direction of a
     * tuned value - the clamp must not move a number that is already legal.
     */
    @Test
    public void testDefaultInsideTheBandIsUsedAsGiven() {
        assertEquals(5000, TuningHelper.reachableDefault(5000, 1000, 8000));
        assertEquals(1000, TuningHelper.reachableDefault(1000, 1000, 8000));
        assertEquals(8000, TuningHelper.reachableDefault(8000, 1000, 8000));
    }

    /**
     * <p>The measured live case: a shipped default of 8,000ms against a derived
     * ceiling of 1,323ms. The page measures against 1,323, so the value sitting
     * at the ceiling shows no delta at all.
     */
    @Test
    public void testDefaultAboveTheCeilingMovesToTheCeiling() {
        assertEquals(1323, TuningHelper.reachableDefault(8000, 1000, 1323));
        assertEquals(0, 1323 - TuningHelper.reachableDefault(8000, 1000, 1323));
    }

    /** <p>A default below the floor moves up to the floor. */
    @Test
    public void testDefaultBelowTheFloorMovesToTheFloor() {
        assertEquals(1000, TuningHelper.reachableDefault(500, 1000, 8000));
    }

    /**
     * <p>A degenerate band - floor above ceiling, which the Tuner repairs but the
     * page may still be shown a snapshot of - resolves to the floor rather than
     * to a value neither bound allows.
     */
    @Test
    public void testInvertedBandResolvesToTheFloor() {
        assertEquals(8000, TuningHelper.reachableDefault(1000, 8000, 1000));
    }

    /** <p>A zero-everywhere band, the shape an unresolved parameter reports, stays zero. */
    @Test
    public void testZeroBandStaysZero() {
        assertEquals(0, TuningHelper.reachableDefault(0, 0, 0));
    }
}
