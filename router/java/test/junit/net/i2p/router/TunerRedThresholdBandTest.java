package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests the RED queue threshold bands against the thresholds
 * {@code SyntheticREDQueue} builds for the same share bandwidth.
 *
 * <p>A band that cannot hold the value the queue starts with is not a conservative
 * range, it is a broken one: the tuner drives the threshold to the nearest bound and
 * parks there, and the revert-to-default, the healing of a persisted value and the
 * RTT-derived floor are all clamped into the same band. The band this rule used to
 * apply stopped the low threshold at 262,144 bytes and the high one at 524,288 no
 * matter how fast the router was, against shipped thresholds of a quarter and a half
 * of the share bandwidth - on a measured 9,335KB/s share that is 2,333,750 and
 * 4,667,500, so the router was told to start dropping at an eighth of the queue its
 * own bandwidth class implies, with the shipped value unreachable from either end.
 *
 * @since 0.9.72+
 */
public class TunerRedThresholdBandTest {

    /** <p>Share bandwidths from a dial-up share to a 1GB/s one, in bytes per second. */
    private static final int[] SHARES = {
        64 * 1024, 256 * 1024, 1024 * 1024, 2 * 1024 * 1024,
        9 * 1024 * 1024 + 335 * 1024, 32 * 1024 * 1024, 117 * 1024 * 1024,
        Integer.MAX_VALUE / 2 + 1024
    };

    /** <p>Builds nothing - every decision under test is a static of {@link Tuner}. */
    public TunerRedThresholdBandTest() {
    }

    /**
     * <p>The low threshold's band holds the shipped low threshold at every share
     * bandwidth, and the high band holds the shipped high threshold.
     */
    @Test
    public void bandHoldsTheShippedThresholdAtEveryShare() {
        for (int share : SHARES) {
            int shippedLow = Tuner.redShippedMinThreshold(share);
            int shippedHigh = Tuner.redShippedMaxThreshold(share);
            int lowFloor = Tuner.redBandFloor(Math.max(1024, share / 16), shippedLow);
            int lowCeil = Tuner.redBandCeiling(share, shippedLow, lowFloor);
            int highFloor = Tuner.redBandFloor(Math.max(2048, share / 8), shippedHigh);
            int highCeil = Tuner.redBandCeiling(overflowSafeDouble(share), shippedHigh, highFloor);
            assertTrue(share + " low floor " + lowFloor + " above shipped " + shippedLow,
                       lowFloor <= shippedLow);
            assertTrue(share + " low ceiling " + lowCeil + " below shipped " + shippedLow,
                       lowCeil >= shippedLow);
            assertTrue(share + " high floor " + highFloor + " above shipped " + shippedHigh,
                       highFloor <= shippedHigh);
            assertTrue(share + " high ceiling " + highCeil + " below shipped " + shippedHigh,
                       highCeil >= shippedHigh);
        }
    }

    /**
     * <p>At the share measured on a live router, the constant each parameter is
     * constructed with sits far below the bandwidth-scaled band floor - 65,536 against
     * 583,437 and 131,072 against 1,166,875 - so the pinned-parameter report reads the
     * pair's factory default as unreachable and names both parameters in every report.
     * The threshold {@code SyntheticREDQueue} actually ships with at that share is
     * inside both bands, which is what makes the row a false positive about a constant,
     * not a band that needs editing.
     */
    @Test
    public void constructedConstantIsBelowTheFloorOnAFastShare() {
        int share = 9_335_000;
        int shippedLow = Tuner.redShippedMinThreshold(share);
        int shippedHigh = Tuner.redShippedMaxThreshold(share);
        int lowFloor = Tuner.redBandFloor(Math.max(1024, share / 16), shippedLow);
        int highFloor = Tuner.redBandFloor(Math.max(2048, share / 8), shippedHigh);
        assertEquals(583_437, lowFloor);
        assertEquals(1_166_875, highFloor);
        // the constructor's constants, as registered in the Tuner
        assertTrue("low default 65536 is not below the floor " + lowFloor,
                   65_536 < lowFloor);
        assertTrue("high default 131072 is not below the floor " + highFloor,
                   131_072 < highFloor);
        // and the values the queue ships with at this share are inside both bands
        int lowCeil = Tuner.redBandCeiling(share, shippedLow, lowFloor);
        int highCeil = Tuner.redBandCeiling(overflowSafeDouble(share), shippedHigh, highFloor);
        assertTrue(lowFloor <= shippedLow && shippedLow <= lowCeil);
        assertTrue(highFloor <= shippedHigh && shippedHigh <= highCeil);
    }

    /**
     * <p>The old fixed caps, shown against the share they were wrong for: at
     * 9,335KB/s the ceiling of 262,144 sat under a shipped 2,333,750, and the band
     * now reaches past it.
     */
    @Test
    public void fixedCapsUsedToExcludeTheShippedThreshold() {
        int share = 9 * 1024 * 1024 + 335 * 1024;
        int shippedLow = Tuner.redShippedMinThreshold(share);
        assertEquals(2445056, shippedLow);
        // what the rule used to compute, and why it could never hold that value
        assertTrue(262144 < shippedLow);
        int floor = Tuner.redBandFloor(Math.max(1024, share / 16), shippedLow);
        int ceil = Tuner.redBandCeiling(share, shippedLow, floor);
        assertEquals(611264, floor);
        assertEquals(share, ceil);
    }

    /** <p>A band is never inverted and always leaves room for more than one step.</p> */
    @Test
    public void bandIsNeverInverted() {
        for (int share : SHARES) {
            int shippedLow = Tuner.redShippedMinThreshold(share);
            int floor = Tuner.redBandFloor(Math.max(1024, share / 16), shippedLow);
            int ceil = Tuner.redBandCeiling(share, shippedLow, floor);
            assertTrue(share + " inverted " + floor + '-' + ceil, ceil > floor);
            assertTrue(share + " band narrower than two steps: " + floor + '-' + ceil,
                       ceil >= floor * 2);
            int step = Tuner.redBandStep(floor, ceil);
            assertTrue(share + " step " + step + " cannot cross the band",
                       step >= 512 && step <= ceil - floor);
        }
    }

    /**
     * <p>The cap on a threshold band is a cap on the tuner's ambition, not on the
     * shipped value: a share bandwidth whose own threshold is above the cap keeps a
     * band that holds it.
     */
    @Test
    public void capNeverCutsBelowTheShippedThreshold() {
        int share = 3 * Tuner.RED_THRESHOLD_CAP;
        int shippedLow = Tuner.redShippedMinThreshold(share);
        int floor = Tuner.redBandFloor(Math.max(1024, share / 16), shippedLow);
        int ceil = Tuner.redBandCeiling(share, shippedLow, floor);
        assertTrue("cap " + Tuner.RED_THRESHOLD_CAP + " below shipped " + shippedLow,
                   ceil >= shippedLow);
        assertTrue(ceil >= floor);
    }

    /**
     * <p>A share bandwidth large enough to overflow the doubled high-threshold
     * scaling still gets a band above the shipped value - the guard at the call
     * site is what keeps the doubled number from wrapping below the floor.
     */
    @Test
    public void doubledScalingDoesNotOverflow() {
        int share = Integer.MAX_VALUE / 2 + 1024;
        int shippedHigh = Tuner.redShippedMaxThreshold(share);
        int floor = Tuner.redBandFloor(Math.max(2048, share / 8), shippedHigh);
        int wrapped = share * 2;
        assertTrue("unguarded doubling wrapped to " + wrapped, wrapped < 0);
        int ceil = Tuner.redBandCeiling(overflowSafeDouble(share), shippedHigh, floor);
        assertTrue(ceil >= shippedHigh);
        assertTrue(ceil > floor);
    }

    /**
     * <p>The two thresholds are one ramp, so the pair is an ordering invariant: an
     * inverted pair leaves {@code SyntheticREDQueue} refusing one setter while the
     * tuner keeps proposing it.
     */
    @Test
    public void redPairIsAnOrderingInvariant() {
        boolean paired = false;
        for (String[] pair : Tuner.ORDER_INVARIANTS) {
            if ("RED_MIN_THRESHOLD".equals(pair[0]) && "RED_MAX_THRESHOLD".equals(pair[1]))
                paired = true;
        }
        assertTrue("RED_MIN_THRESHOLD must stay under RED_MAX_THRESHOLD", paired);
        Map<String, Integer> values = new HashMap<String, Integer>();
        values.put("RED_MIN_THRESHOLD", 900000);
        values.put("RED_MAX_THRESHOLD", 500000);
        List<String[]> inversions = Tuner.findInversions(Tuner.ORDER_INVARIANTS, values);
        assertEquals("one inverted pair: " + inversions, 1, inversions.size());
        values.put("RED_MAX_THRESHOLD", 1500000);
        assertTrue(Tuner.findInversions(Tuner.ORDER_INVARIANTS, values).isEmpty());
    }

    /**
     * <p>The doubled share bandwidth as the tuner computes it, with the overflow
     * guard the parameter applies.
     *
     * @param share the share bandwidth in bytes per second
     * @return {@code share * 2}, saturating instead of wrapping
     */
    private static int overflowSafeDouble(int share) {
        return share > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : share * 2;
    }
}
