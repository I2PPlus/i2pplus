package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.router.Router;

import org.junit.Test;

/**
 * <p>Tests for the bandwidth tier labels the capacity tables print.
 *
 * <p>The production symptom this pins down: the tier bounds are the
 * {@code Router.MIN_BW_*} constants, which are counts of 1024-byte blocks per second -
 * the same unit the bandwidth configuration field is written in - but the table
 * multiplied them by 1.024 and printed decimal KB/s. A router configured for 64 was
 * described as sitting in a "66 - 130" band, so the number on the page was not the
 * number in the config, and the two could not be compared.
 *
 * <p>Everything under test is static and free of router context.
 */
public class TunnelRendererBandwidthRangeTest {

    /** <p>Runs the cases; the renderer holds nothing between them. */
    public TunnelRendererBandwidthRangeTest() {
    }

    /**
     * <p>A band prints the bounds it is given, in the unit the constants and the config
     * field use: no rescaling, so the page and the configuration say the same number.
     */
    @Test
    public void testABandPrintsTheNumbersItIsGiven() {
        assertEquals("64 - 64 KB/s", TunnelRenderer.range(64, 64));
        assertEquals("12 - 48 KB/s", TunnelRenderer.range(Router.MIN_BW_L, Router.MIN_BW_M));
    }

    /**
     * <p>The five bands the capacity tables draw, as the class thresholds define them:
     * a router at exactly the upper bound of a band is in that band, so the next band
     * opens one above it.
     */
    @Test
    public void testTheBandsMatchTheClassThresholds() {
        assertEquals("12 - 48 KB/s", TunnelRenderer.range(Router.MIN_BW_L, Router.MIN_BW_M));
        assertEquals("49 - 64 KB/s", TunnelRenderer.range(Router.MIN_BW_M + 1, Router.MIN_BW_N));
        assertEquals("65 - 128 KB/s", TunnelRenderer.range(Router.MIN_BW_N + 1, Router.MIN_BW_O));
        assertEquals("129 - 256 KB/s", TunnelRenderer.range(Router.MIN_BW_O + 1, Router.MIN_BW_P));
        assertEquals("257 - 2000 KB/s", TunnelRenderer.range(Router.MIN_BW_P + 1, Router.MIN_BW_X));
    }

    /**
     * <p>Adjacent bands must not overlap and must not leave a gap. The bounds are read
     * back out of the printed labels, so this checks what the page shows rather than the
     * arithmetic behind it: each band's last value is one below the next band's first,
     * which is what {@code Router.getBandwidthClass()}'s {@code bwLim <= MIN_BW_*} chain
     * means.
     */
    @Test
    public void testAdjacentBandsMeetWithoutOverlapOrGap() {
        String[] bands = {TunnelRenderer.range(Router.MIN_BW_L, Router.MIN_BW_M),
                          TunnelRenderer.range(Router.MIN_BW_M + 1, Router.MIN_BW_N),
                          TunnelRenderer.range(Router.MIN_BW_N + 1, Router.MIN_BW_O),
                          TunnelRenderer.range(Router.MIN_BW_O + 1, Router.MIN_BW_P),
                          TunnelRenderer.range(Router.MIN_BW_P + 1, Router.MIN_BW_X)};
        int previousEnd = -1;
        for (String band : bands) {
            String pair = band.substring(0, band.indexOf(" KB/s"));
            String[] bounds = pair.split(" - ");
            assertEquals("a band prints two bounds: " + band, 2, bounds.length);
            int start = Integer.parseInt(bounds[0].trim());
            int end = Integer.parseInt(bounds[1].trim());
            if (previousEnd >= 0) {
                assertEquals("the band after " + previousEnd + " opens one above it",
                             previousEnd + 1, start);
            }
            assertTrue("a band's start is at or below its end: " + band, start <= end);
            previousEnd = end;
        }
        assertEquals("the top band ends at the X threshold", Router.MIN_BW_X, previousEnd);
    }
}
