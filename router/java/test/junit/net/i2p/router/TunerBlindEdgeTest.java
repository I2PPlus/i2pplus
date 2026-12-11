package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests what happens to a parameter that has read no signal at all and is
 * parked against an end of its range.
 * <p>A range bound is a measurement, and a session whose signal never fired can
 * neither confirm it nor give it up, so the bound stays in force for the whole
 * uptime however far it sits from the value the subsystem was built to run on.
 * Measured on a live router after 14 hours: {@code i2p.streaming.receiveWorker-
 * Threads} held 2 of a code default of 8 inside a 2-8 range, on a stat with no
 * events since startup, because the only emit site needs the queue those 2
 * workers keep empty.
 * <p>These tests pin the release rule: a blind parameter at a bound goes back to
 * its code default, a default the range cannot hold lands on the nearest bound,
 * and a blind parameter that is not at a bound, or is already at its default, is
 * left alone.
 *
 * @since 0.9.72+
 */
public class TunerBlindEdgeTest {

    /** <p>Band floor used by most cases. */
    private static final int FLOOR = 2;

    /** <p>Band ceiling used by most cases. */
    private static final int CEILING = 16;

    /**
     * <p>JUnit creates one instance per test method; the helper under test is
     * static, so there is nothing to carry between tests.
     */
    public TunerBlindEdgeTest() {
    }

    /**
     * <p>A value inside the band is left alone - the release is about bounds, not
     * about any value a blind parameter happens to hold.
     */
    @Test
    public void testInsideBandNotMoved() {
        assertEquals(8, Tuner.BaseParam.blindEdgeTarget(8, 12, FLOOR, CEILING));
        assertEquals(12, Tuner.BaseParam.blindEdgeTarget(12, 12, FLOOR, CEILING));
    }

    /**
     * <p>A value parked at either bound goes back to the code default.
     */
    @Test
    public void testBoundReleasesToDefault() {
        assertEquals(12, Tuner.BaseParam.blindEdgeTarget(FLOOR, 12, FLOOR, CEILING));
        assertEquals(12, Tuner.BaseParam.blindEdgeTarget(CEILING, 12, FLOOR, CEILING));
    }

    /**
     * <p>A parameter whose default is the bound it sits at is at the value the
     * subsystem was built with, and has nothing to release. This is the live
     * shape of {@code i2p.tunnel.build.maxLookupLimit}: 64 of a default of 64,
     * at a ceiling of 64.
     */
    @Test
    public void testAtDefaultNotMoved() {
        assertEquals(FLOOR, Tuner.BaseParam.blindEdgeTarget(FLOOR, FLOOR, FLOOR, CEILING));
        assertEquals(64, Tuner.BaseParam.blindEdgeTarget(64, 64, 10, 64));
    }

    /**
     * <p>A default the range cannot hold lands on the nearest bound instead of
     * being written outside the range - the same clamp a health revert uses.
     * This is the live shape of a resend-delay-bounded RTO range of 1,000-1,910
     * against a code default of 8,000ms.
     */
    @Test
    public void testDefaultOutsideBandLandsOnNearestBound() {
        assertEquals(1910, Tuner.BaseParam.blindEdgeTarget(1000, 8000, 1000, 1910));
        assertEquals(1000, Tuner.BaseParam.blindEdgeTarget(1910, 500, 1000, 1910));
    }

    /**
     * <p>A band with no room cannot be stepped within, and the value in it is the
     * only value allowed.
     */
    @Test
    public void testDegenerateBandNotMoved() {
        assertEquals(7, Tuner.BaseParam.blindEdgeTarget(7, 3, 7, 7));
    }

    /**
     * <p>The live finding: 2 receive workers of a default of 8, in a 2-8 range, on
     * a signal with no events. The release lands on 8, and a second pass over
     * the released value has nothing left to do, so the row is logged once.
     */
    @Test
    public void testReceiveWorkersReleasedOnce() {
        int released = Tuner.BaseParam.blindEdgeTarget(2, 8, 2, 8);
        assertEquals(8, released);
        assertEquals(released, Tuner.BaseParam.blindEdgeTarget(released, 8, 2, 8));
    }

    /**
     * <p>A release never leaves the range, whichever way the default sits relative
     * to it.
     */
    @Test
    public void testReleaseStaysInRange() {
        for (int def : new int[] { -50, 0, 3, 9, 15, 9999 }) {
            int target = Tuner.BaseParam.blindEdgeTarget(FLOOR, def, FLOOR, CEILING);
            assertTrue("below floor: " + def, target >= FLOOR);
            assertTrue("above ceiling: " + def, target <= CEILING);
        }
    }
}
