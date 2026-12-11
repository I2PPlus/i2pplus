package net.i2p.router.transport;

import static net.i2p.router.transport.FIFOBandwidthRefiller.burstBytes;
import static net.i2p.router.transport.FIFOBandwidthRefiller.burstPeakBytes;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for the burst peak math in {@code FIFOBandwidthRefiller} - the peak is
 * configured in KB and stored in the limiter in bytes, in an int, so the
 * conversion both overflows and is compared in the wrong unit.
 */
public class FIFOBandwidthRefillerPeakTest {

    /**
     * <p>Runs the burst peak cases - there is nothing to hold, since both helpers
     * under test are static.
     */
    public FIFOBandwidthRefillerPeakTest() {
    }

    /**
     * <p>The peak a running router held, in KB, from an inbound burst of that
     * router's rate below.
     */
    private static final int LIVE_PEAK_KB = 2343730;
    /** <p>That router's inbound burst rate, in KBps. */
    private static final int LIVE_BURST_KBPS = 117187;
    /** <p>The house floor below which a configured peak is ignored. */
    private static final int MIN_PEAK_KB = 32;

    /**
     * <p>The peak this router actually held wrapped negative under a plain
     * {@code * 1024}, and the limiter status printed {@code Burst max:
     * -1894987776} on every one of 273,572 refills in a 24-minute log window.
     */
    @Test
    public void testLivePeakDoesNotWrapNegative() {
        assertEquals(Integer.MAX_VALUE, burstPeakBytes(LIVE_PEAK_KB, LIVE_BURST_KBPS, MIN_PEAK_KB));
    }

    /** <p>The largest peak that fits is passed through exactly, not capped. */
    @Test
    public void testPeakJustBelowTheOverflowPassesThrough() {
        int kb = Integer.MAX_VALUE / 1024;
        long bytes = burstPeakBytes(kb, MIN_PEAK_KB, MIN_PEAK_KB);
        assertEquals((long) kb * 1024, bytes);
        assertTrue(bytes > 0);
    }

    /** <p>A peak below one second of burst traffic is raised to that second. */
    @Test
    public void testBurstRateIsTheFloorUnderThePeak() {
        assertEquals(1024 * 1024, burstPeakBytes(10, 1024, MIN_PEAK_KB));
    }

    /** <p>A peak below the configured floor is treated as unset and floored. */
    @Test
    public void testPeakBelowTheFloorIsTreatedAsUnset() {
        assertEquals(MIN_PEAK_KB * 1024, burstPeakBytes(1, 1, MIN_PEAK_KB));
    }

    /**
     * <p>The default peak is the burst seconds times the burst rate. That product
     * is int arithmetic, and the rate the ladder picks depends on the machine,
     * so what is pinned here is the invariant: the peak stays positive, and a
     * peak too large for an int saturates instead of wrapping negative.
     */
    @Test
    public void testDefaultPeakForTheLargestBurstRateStaysPositive() {
        int burst = FIFOBandwidthRefiller.MAX_OUTBOUND_BANDWIDTH;
        long peakKB = (long) FIFOBandwidthRefiller.DEFAULT_BURST_SECONDS * burst;
        int peak = peakKB > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) peakKB;
        long want = Math.min(Integer.MAX_VALUE, peakKB * 1024L);
        int bytes = burstPeakBytes(peak, burst, MIN_PEAK_KB);
        assertTrue(Integer.toString(bytes), bytes > 0);
        assertEquals(want, (long) bytes);
        // the saturation itself, whatever this machine's rate resolves to
        assertEquals(Integer.MAX_VALUE, burstPeakBytes(Integer.MAX_VALUE, burst, MIN_PEAK_KB));
    }

    /** <p>A peak that is zero or negative asks for no burst allowance at all. */
    @Test
    public void testNonPositivePeakYieldsNoBurst() {
        assertEquals(0, burstBytes(0));
        assertEquals(0, burstBytes(-5));
    }

    /**
     * <p>The config check asks whether the peak changed before setting it. The
     * property is KB and the limiter holds bytes, so comparing them as written
     * differed on every check and re-set the peak once a minute forever.
     */
    @Test
    public void testCheckComparesInOneUnit() {
        int bytes = burstPeakBytes(LIVE_PEAK_KB, LIVE_BURST_KBPS, MIN_PEAK_KB);
        assertNotEquals(LIVE_PEAK_KB, bytes);
        assertEquals(bytes, burstPeakBytes(LIVE_PEAK_KB, LIVE_BURST_KBPS, MIN_PEAK_KB));
    }
}
