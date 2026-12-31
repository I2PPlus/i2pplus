package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins the unit on a transfer rate written into a log row.
 *
 * <p>{@code DataHelper.formatSize2Decimal} renders a byte count and leaves the
 * unit letter to the caller. The congestion row appended a lower-case
 * {@code b/s}, so a peer sending 12,300 bytes a second read as 12.3 kilobits -
 * eight times slower than the number says, on the one row an operator uses to
 * judge whether a peer's send window is the problem.
 *
 * @since 0.9.72+
 */
public class PeerStateRateRowTest {

    /** <p>The unit is bytes. A lower-case b is bits, and the number is not in bits.</p> */
    @Test
    public void theUnitIsBytesNotBits() {
        String seg = PeerState.rateSegment(12_300d);
        assertTrue(seg, seg.endsWith("B/s"));
        assertFalse(seg, seg.contains("b/s"));
    }

    /** <p>The value the formatter renders is the byte rate, unchanged.</p> */
    @Test
    public void theNumberIsTheByteRate() {
        String seg = PeerState.rateSegment(12_300d);
        assertTrue(seg, seg.startsWith("12.3"));
    }

    /** <p>A rate under a thousand is written in whole bytes, with the unit still on it.</p> */
    @Test
    public void aSmallRateCarriesItsUnit() {
        String seg = PeerState.rateSegment(500d);
        assertEquals("500 B/s", seg);
    }

    /** <p>A zero rate is a measurement, not an empty string.</p> */
    @Test
    public void zeroIsWritten() {
        assertEquals("0 B/s", PeerState.rateSegment(0d));
    }
}
