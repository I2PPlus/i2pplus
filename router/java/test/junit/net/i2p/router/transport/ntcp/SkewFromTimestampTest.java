package net.i2p.router.transport.ntcp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>
 * Unit tests for {@link NTCPConnection#skewFromTimestamp(long, long, int)}, the
 * skew a received NTCP2 timestamp reports. A raw subtraction charges the trip the
 * timestamp spent on the wire to the clock difference, so the correction is half
 * the session's handshake round trip, rounded to the whole seconds the skew is
 * kept in. Pins the rounding boundary and the no-sample case so a future edit
 * cannot turn the correction into a bias of its own.
 *
 * @since 0.9.72+
 */
public class SkewFromTimestampTest {

    /**
     * <p>Holds the cases - JUnit builds one instance per test method, and the
     * cases read no state from it.
     */
    public SkewFromTimestampTest() {
    }

    /**
     * <p>With no handshake sample there is nothing to subtract, and the skew is
     * the plain difference.
     */
    @Test
    public void testNoSampleIsTheRawDifference() {
        assertEquals(7, NTCPConnection.skewFromTimestamp(1007, 1000, 0));
        assertEquals(-3, NTCPConnection.skewFromTimestamp(997, 1000, 0));
    }

    /**
     * <p>A round trip under a second rounds to zero seconds and changes nothing,
     * because the skew is a whole-second figure and inventing a fraction here
     * would be a made-up precision.
     */
    @Test
    public void testShortRoundTripIsUncorrected() {
        assertEquals(7, NTCPConnection.skewFromTimestamp(1007, 1000, 900));
        // half of 1000ms is 500ms, and the +500ms rounding puts it at exactly 1s
        assertEquals(6, NTCPConnection.skewFromTimestamp(1007, 1000, 1000));
    }

    /**
     * <p>A longer round trip removes half of it, rounded to the nearest second,
     * the same arithmetic the handshake applies to its own skew.
     */
    @Test
    public void testHalfTheRoundTripIsRemoved() {
        // half of 2400ms is 1200ms, plus the 500ms rounding, is 1s
        assertEquals(6, NTCPConnection.skewFromTimestamp(1007, 1000, 2400));
        // half of 3000ms is 1500ms, plus the rounding, is 2s
        assertEquals(5, NTCPConnection.skewFromTimestamp(1007, 1000, 3000));
    }

    /**
     * <p>The correction is subtracted whichever way the skew runs, so a peer whose
     * clock is ahead of ours is not pushed past zero by it.
     */
    @Test
    public void testNegativeSkewStaysNegative() {
        assertEquals(-3, NTCPConnection.skewFromTimestamp(997, 1000, 0));
        assertEquals(-5, NTCPConnection.skewFromTimestamp(997, 1000, 3000));
        assertEquals(-2, NTCPConnection.skewFromTimestamp(1000, 1000, 3000));
    }
}
