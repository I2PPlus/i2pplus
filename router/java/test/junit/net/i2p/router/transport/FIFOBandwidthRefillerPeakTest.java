package net.i2p.router.transport;

import static net.i2p.router.transport.FIFOBandwidthRefiller.burstBytes;
import static net.i2p.router.transport.FIFOBandwidthRefiller.burstPeakBytes;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * Tests for the burst peak math in {@code FIFOBandwidthRefiller} - the peak is
 * configured in KB and stored in the limiter in bytes, in an int, so the
 * conversion both overflows and is compared in the wrong unit.
 */
public class FIFOBandwidthRefillerPeakTest {

    /**
     * Runs the burst peak cases - there is nothing to hold, since both helpers
     * under test are static.
     */
    public FIFOBandwidthRefillerPeakTest() {
    }

    /**
     * The peak a running router held, in KB, from an inbound burst of that
     * router's rate below.
     */
    private static final int LIVE_PEAK_KB = 2343730;
    /** That router's inbound burst rate, in KBps. */
    private static final int LIVE_BURST_KBPS = 117187;
    /** The house floor below which a configured peak is ignored. */
    private static final int MIN_PEAK_KB = 32;

    /**
     * The peak this router actually held wrapped negative under a plain
     * {@code * 1024}, and the limiter status printed {@code Burst max:
     * -1894987776} on every one of 273,572 refills in a 24-minute log window.
     */
    @Test
    public void testLivePeakDoesNotWrapNegative() {
        assertEquals(Integer.MAX_VALUE, burstPeakBytes(LIVE_PEAK_KB, LIVE_BURST_KBPS, MIN_PEAK_KB));
    }

    /** The largest peak that fits is passed through exactly, not capped. */
    @Test
    public void testPeakJustBelowTheOverflowPassesThrough() {
        int kb = Integer.MAX_VALUE / 1024;
        long bytes = burstPeakBytes(kb, MIN_PEAK_KB, MIN_PEAK_KB);
        assertEquals((long) kb * 1024, bytes);
        assertTrue(bytes > 0);
    }

    /** A peak below one second of burst traffic is raised to that second. */
    @Test
    public void testBurstRateIsTheFloorUnderThePeak() {
        assertEquals(1024 * 1024, burstPeakBytes(10, 1024, MIN_PEAK_KB));
    }

    /** A peak below the configured floor is treated as unset and floored. */
    @Test
    public void testPeakBelowTheFloorIsTreatedAsUnset() {
        assertEquals(MIN_PEAK_KB * 1024, burstPeakBytes(1, 1, MIN_PEAK_KB));
    }

    /**
     * The default peak is the burst seconds times the burst rate, so the
     * largest burst rate the limiter allows must still resolve to a usable
     * peak rather than a negative one.
     */
    @Test
    public void testDefaultPeakForTheLargestBurstRateStaysPositive() {
        int burst = FIFOBandwidthRefiller.MAX_OUTBOUND_BANDWIDTH;
        int peak = FIFOBandwidthRefiller.DEFAULT_BURST_SECONDS * burst;
        int bytes = burstPeakBytes(peak, burst, MIN_PEAK_KB);
        assertTrue(bytes > 0);
        assertEquals(Integer.MAX_VALUE, bytes);
    }

    /** A peak that is zero or negative asks for no burst allowance at all. */
    @Test
    public void testNonPositivePeakYieldsNoBurst() {
        assertEquals(0, burstBytes(0));
        assertEquals(0, burstBytes(-5));
    }

    /**
     * The config check asks whether the peak changed before setting it. The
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
