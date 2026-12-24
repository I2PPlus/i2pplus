package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

/**
 * <p>How the sidebar writes the number of tunnels being built right now.
 * <p>
 * The stat behind the Concurrency readout is a 1-minute average of a count, and it used
 * to be printed with a decimal place - "7.4" beside a label that means tunnels. No
 * router has 0.4 of a tunnel in flight, so the readout is rounded to whole tunnels.
 * These tests pin the rounding, and pin that a quiet router, a fresh router and a
 * missing stat all read as a plain 0 rather than a fraction or a minus sign.
 *
 * @since 0.9.72+
 */
public class SidebarConcurrencyCountTest {

    /** <p>Runs the formatting helper; it holds no state. */
    public SidebarConcurrencyCountTest() {}

    /**
     * <p>The case that prompted the change: a busy router's average of 7.4 concurrent
     * builds is seven tunnels, not seven and four tenths of one.
     */
    @Test
    public void roundsToWholeTunnels() {
        assertEquals("7", SidebarHelper.concurrencyCount(7.4D));
        assertEquals("8", SidebarHelper.concurrencyCount(7.6D));
        assertEquals("1235", SidebarHelper.concurrencyCount(1234.6D));
    }

    /**
     * <p>A router with a build in flight every few seconds averages below one tunnel.
     * The honest reading is nothing building now, not a decimal of a tunnel.
     */
    @Test
    public void quietRouterReadsZero() {
        assertEquals("0", SidebarHelper.concurrencyCount(0D));
        assertEquals("0", SidebarHelper.concurrencyCount(0.4D));
        assertEquals("1", SidebarHelper.concurrencyCount(0.5D));
    }

    /**
     * <p>A count is never negative and never a fraction of a tunnel, whatever the stat
     * window hands back - including the NaN and infinite readings a rate with no data,
     * or a window divided by a zero event count, can produce.
     */
    @Test
    public void noDataAndBadReadingsReadZero() {
        assertEquals("0", SidebarHelper.concurrencyCount(-1.5D));
        assertEquals("0", SidebarHelper.concurrencyCount(Double.NaN));
        assertEquals("0", SidebarHelper.concurrencyCount(Double.POSITIVE_INFINITY));
        assertEquals("0", SidebarHelper.concurrencyCount(Double.NEGATIVE_INFINITY));
    }

    /**
     * <p>No output may carry a decimal separator in any locale - the point of the change
     * is that the readout is a count, and a locale that writes a comma would put the
     * fraction back with different punctuation.
     */
    @Test
    public void neverWritesADecimalSeparator() {
        double[] values = {7.4D, 0.4D, 1.0D, 1234.56D, -0.5D, 0D};
        for (double value : values) {
            String out = SidebarHelper.concurrencyCount(value);
            assertFalse("separator in " + out, out.indexOf('.') >= 0 || out.indexOf(',') >= 0);
            assertFalse("sign in " + out, out.indexOf('-') >= 0);
        }
    }
}
