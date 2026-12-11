package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests whether a parameter sitting on an end of its band is a tuning finding.
 * <p>A pinned tally is meant to find a ladder the band is stopping. A parameter
 * whose shipped default already lies on that same end is holding the value it
 * ships with, and its own rule is what keeps it there. Measured on a live
 * router, the pinned row named {@code MAX_IB_ESTABLISH_TIME} as the most pinned
 * parameter, 64 cycles of 64, for a parameter at 5,000ms with a default of
 * 5,000ms inside a band of 4,000-5,000, held by its own rule against shortening
 * a handshake timeout while handshakes fail. Counting it inflated the headline
 * tally of 91 of 131.
 * <p>These tests pin the distinction: a bound the default sits on is not a
 * finding, a bound the default does not sit on is, and a default outside the
 * band is judged by where the band puts it, not by the number itself.
 *
 * @since 0.9.72+
 */
public class TunerPinnedAtDefaultTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerPinnedAtDefaultTest() {
    }

    /** <p>The measured live case: default 5,000ms, band 4,000-5,000, sitting at the ceiling. */
    @Test
    public void testCeilingHoldingTheDefaultIsNotAFinding() {
        assertTrue(Tuner.pinnedAtDefault(1, 5000, 4000, 5000));
    }

    /** <p>The same parameter pushed to its floor is a finding - the default is not there. */
    @Test
    public void testFloorAwayFromTheDefaultIsAFinding() {
        assertFalse(Tuner.pinnedAtDefault(-1, 5000, 4000, 5000));
    }

    /** <p>A default at the floor makes the floor the untuned state and the ceiling a finding. */
    @Test
    public void testDefaultAtTheFloor() {
        assertTrue(Tuner.pinnedAtDefault(-1, 4000, 4000, 5000));
        assertFalse(Tuner.pinnedAtDefault(1, 4000, 4000, 5000));
    }

    /**
     * <p>A default outside the band is judged where the band puts it, not by the
     * number itself: a shipped default of 8,000ms against a band of 1,000-1,323
     * sits at the ceiling once clamped, so the ceiling is the untuned state.
     */
    @Test
    public void testDefaultOutsideTheBandIsJudgedClamped() {
        assertTrue(Tuner.pinnedAtDefault(1, 8000, 1000, 1323));
        assertFalse(Tuner.pinnedAtDefault(-1, 8000, 1000, 1323));
        assertTrue(Tuner.pinnedAtDefault(-1, 50, 1000, 1323));
    }

    /**
     * <p>A band collapsed to a single value - floor equal to ceiling - has no room
     * to be pinned in either direction, and both ends are the untuned state.
     */
    @Test
    public void testSingleValueBandIsNotAFinding() {
        assertTrue(Tuner.pinnedAtDefault(-1, 7, 7, 7));
        assertTrue(Tuner.pinnedAtDefault(1, 7, 7, 7));
    }

    /**
     * <p>A default in the middle of the band leaves both ends findings - neither end
     * is where the parameter would sit untuned.
     */
    @Test
    public void testMidBandDefaultLeavesBothEndsFindings() {
        assertFalse(Tuner.pinnedAtDefault(-1, 4500, 4000, 5000));
        assertFalse(Tuner.pinnedAtDefault(1, 4500, 4000, 5000));
    }
}
