package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a pinned parameter's band runs from the shipped default to the bound it is
 * stuck at, and no further.
 *
 * <p>That shape is a calibration fact rather than a tuning result: the tuner has spent
 * the whole span the band allows and cannot move the value any further in the direction
 * its own signals point. Measured on a live router, 34 of 149 parameters ship their
 * default on an end of their band and eight of those were pinned at the other end -
 * {@code udp.peer.concurrentMaxMessages} ships 768 with a band of 768-1,024 and sat at
 * 1,024, {@code netdb.resendTimeout} ships 30,000ms with a band of 15,000-30,000 and sat
 * at 15,000, {@code MAX_RI_LOOKUP_TIME} ships 5,000ms with a band of 5,000-12,000 and sat
 * at 12,000. The row said only "at maximum" or "at minimum", which is equally true of a
 * pin in a wide band, so the band was never named as the limit an operator can widen.
 *
 * @since 0.9.72+
 */
public class TunerPinnedBandTest {

    /**
     * <p>Runs the band-shape cases; the helper under test is static and pure, so the
     * instance holds no state.
     */
    public TunerPinnedBandTest() {
    }

    /** <p>The live ceiling of the UDP per-peer concurrency cap, in messages. */
    private static final int CONCURRENT_CAP = 1_024;

    /** <p>The value that cap ships with, and its band floor. */
    private static final int CONCURRENT_SHIPPED = 768;

    /** <p>The live floor of the NetDb resend timeout, in ms. */
    private static final int RESEND_FLOOR = 15_000;

    /** <p>The resend timeout's shipped value, and its band ceiling. */
    private static final int RESEND_SHIPPED = 30_000;

    /**
     * <p>Pinned at the ceiling of a band whose floor is the shipped value: the tuner has
     * used the whole span above the shipped value and the band, not the ladder, is what
     * stops it. This is the live {@code udp.peer.concurrentMaxMessages}.
     */
    @Test
    public void pinnedAboveAShippedFloorIsTheBand() {
        assertTrue(Tuner.defaultAtTheOtherBound(1, CONCURRENT_SHIPPED, CONCURRENT_SHIPPED,
                                                CONCURRENT_CAP));
    }

    /**
     * <p>The same shape pointing the other way: the shipped value is the ceiling and the
     * tuner is pinned at the floor, as the live {@code netdb.resendTimeout} was.
     */
    @Test
    public void pinnedBelowAShippedCeilingIsTheBand() {
        assertTrue(Tuner.defaultAtTheOtherBound(-1, RESEND_SHIPPED, RESEND_FLOOR, RESEND_SHIPPED));
    }

    /**
     * <p>A default in the middle of the band leaves room on both sides, so a pin at
     * either end is the ladder reaching a limit the band chose freely, not a band that
     * ran out at the shipped value.
     */
    @Test
    public void aDefaultInsideTheBandLeavesRoom() {
        assertFalse(Tuner.defaultAtTheOtherBound(1, 900, 300, 5_000));
        assertFalse(Tuner.defaultAtTheOtherBound(-1, 900, 300, 5_000));
    }

    /**
     * <p>Pinned at the same end the shipped value already sits on is the untuned state,
     * not a band that ran out - that case belongs to the "held at the default" segment,
     * and the two must not both fire for one parameter.
     */
    @Test
    public void pinnedWhereTheDefaultSitsIsNotThis() {
        assertFalse(Tuner.defaultAtTheOtherBound(-1, CONCURRENT_SHIPPED, CONCURRENT_SHIPPED,
                                                 CONCURRENT_CAP));
        assertFalse(Tuner.defaultAtTheOtherBound(1, RESEND_SHIPPED, RESEND_FLOOR, RESEND_SHIPPED));
        assertFalse(Tuner.defaultAtTheOtherBound(-1, 300, 300, 5_000));
        assertFalse(Tuner.defaultAtTheOtherBound(1, 5_000, 300, 5_000));
    }

    /**
     * <p>A parameter inside its range is not pinned at all, whatever its default sits on,
     * and a band with a single position has no span to run out of.
     */
    @Test
    public void notPinnedAndASinglePositionBandAreNeither() {
        assertFalse(Tuner.defaultAtTheOtherBound(0, CONCURRENT_SHIPPED, CONCURRENT_SHIPPED,
                                                 CONCURRENT_CAP));
        assertFalse(Tuner.defaultAtTheOtherBound(0, RESEND_SHIPPED, RESEND_FLOOR, RESEND_SHIPPED));
        assertFalse(Tuner.defaultAtTheOtherBound(-1, 64, 64, 64));
        // an inverted band, which the range refresh collapses rather than leaves
        assertFalse(Tuner.defaultAtTheOtherBound(1, 100, 200, 100));
    }

    /**
     * <p>A default outside the band is clamped into it before the comparison, as it is
     * everywhere else in the Tuner: a shipped value below the floor sits at the floor, so
     * a parameter pinned at the ceiling has still spent the whole span from the shipped
     * value. The default being outside the band is its own, separately reported finding.
     */
    @Test
    public void aDefaultOutsideTheBandIsClampedFirst() {
        assertTrue(Tuner.defaultAtTheOtherBound(1, 100, 200, 1_000));
        assertTrue(Tuner.defaultAtTheOtherBound(-1, 5_000, 200, 1_000));
        assertFalse(Tuner.defaultAtTheOtherBound(-1, 100, 200, 1_000));
    }
}
