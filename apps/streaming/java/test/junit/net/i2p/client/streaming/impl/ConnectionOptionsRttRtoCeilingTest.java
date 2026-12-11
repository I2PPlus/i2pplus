package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the ceiling a connection's retransmit timers may use when the router-wide
 * ceiling sits under that path's own round trip.
 *
 * <p>{@code maxRTO} and {@code maxResendDelay} are router-wide numbers, taken from
 * an aggregate stat, and the Tuner walks them down under loss pressure. A path
 * whose RTT is above the ceiling they land on retransmits a healthy stream: the
 * timer expires before the ACK it was waiting for can return, so every resend is
 * spurious and each one adds to the head-of-line pressure that raised the RTT in
 * the first place. Measured on a live router, the ceiling sat at 2147ms on a path
 * whose RTT was 2191ms, and after a restart at 2856ms on a 2191ms path.
 *
 * @since 0.9.72+
 */
public class ConnectionOptionsRttRtoCeilingTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds only the measured fixtures the pure ceiling is called
     * with.
     *
     * @since 0.9.72+
     */
    public ConnectionOptionsRttRtoCeilingTest() {}

    /**
     * <p>The measured case: a ceiling under the path's own RTT-derived timeout is
     * raised to it, so the timer cannot expire before its ACK returns.
     */
    @Test
    public void testCeilingIsRaisedToThePathsOwnTimeout() {
        // 2191ms RTT with no deviation evidence: one and a half round trips
        assertEquals(3286, ConnectionOptions.rtoCeilingFor(2147, 3286));
        assertEquals(3286, ConnectionOptions.rtoCeilingFor(2856, 3286));
    }

    /** <p>No RTT evidence leaves the configured ceiling exactly as it is. */
    @Test
    public void testNoEvidenceKeepsTheConfiguredCeiling() {
        assertEquals(2856, ConnectionOptions.rtoCeilingFor(2856, -1));
        assertEquals(2856, ConnectionOptions.rtoCeilingFor(2856, 0));
    }

    /**
     * <p>A path faster than the ceiling does not pull the ceiling down — the raise is
     * one way, and a large configured ceiling is not an invitation to shorten a
     * timer.
     */
    @Test
    public void testAFastPathDoesNotLowerTheCeiling() {
        assertEquals(8000, ConnectionOptions.rtoCeilingFor(8000, 900));
        assertEquals(1000, ConnectionOptions.rtoCeilingFor(1000, 1));
    }

    /**
     * <p>The raise is a round trip with headroom, not the full RFC 6298 figure. A
     * deviation term is not a round trip, and a wild one must not lift a
     * router-wide ceiling on its own: 500ms of RTT with 7500ms of deviation asks
     * RFC 6298 for 30500ms and asks the path for 750ms.
     */
    @Test
    public void testTheRaiseIsARoundTripNotADeviation() {
        assertEquals(20000, ConnectionOptions.rtoCeilingFor(20000, 750));
        assertEquals(750, ConnectionOptions.rtoCeilingFor(600, 750));
    }

    /**
     * <p>The raise is bounded by the ceiling the setters themselves apply, so one
     * pathological sample cannot hand a connection an unbounded timer. A ceiling
     * the operator set above that bound is left alone - the bound is on the raise.
     */
    @Test
    public void testTheRaiseIsBoundedByTheSetterCeiling() {
        assertEquals(ConnectionOptions.MAX_RTO_CEILING_MS,
                     ConnectionOptions.rtoCeilingFor(2856, 10 * 60 * 1000));
        assertEquals("a configured ceiling above the bound is left alone",
                     Integer.MAX_VALUE, ConnectionOptions.rtoCeilingFor(Integer.MAX_VALUE, 500));
    }

    /**
     * <p>A ceiling already above the path's timeout is left alone — the raise is one
     * way, and a large configured ceiling is not an invitation to shorten a timer.
     */
    @Test
    public void testAGenerousCeilingIsLeftAlone() {
        assertEquals(20000, ConnectionOptions.rtoCeilingFor(20000, 3286));
    }

    /**
     * <p>The headroom a paced sender needs is its round trip plus the time to put a
     * whole window on the fabric, not the round trip alone. Measured on a live
     * router on 2026-12-06: a 591ms path emitting a 40-message window at 36 KB/s
     * needs 2.1s, and the ceiling parked at its 1000ms floor retransmitted about
     * half the stream - 2,886 paced resends, 2,819 of them on a packet sent once.
     */
    @Test
    public void testEmissionTimeRaisesTheHeadroom() {
        assertEquals(886, ConnectionOptions.rtoHeadroomMs(591, 0));
        assertEquals(2146, ConnectionOptions.rtoHeadroomMs(591, 1555));
        // a window that emits inside half a round trip changes nothing
        assertEquals(886, ConnectionOptions.rtoHeadroomMs(591, 100));
    }

    /**
     * <p>No RTT measurement is no evidence at all, however long the window takes to
     * emit: the emission time is measured against a path this connection has not
     * yet timed.
     */
    @Test
    public void testNoRttMeansNoHeadroom() {
        assertEquals(-1, ConnectionOptions.rtoHeadroomMs(0, 5000));
        assertEquals(-1, ConnectionOptions.rtoHeadroomMs(-1, 0));
    }

    /**
     * <p>The emission term feeds the same one-way raise as the round trip does, so a
     * fast path with a wide window still cannot be pushed under its own ceiling.
     */
    @Test
    public void testEmissionRaisedCeilingNeverLowersAConfiguredCeiling() {
        long headroom = ConnectionOptions.rtoHeadroomMs(591, 1555);
        assertEquals(8000, ConnectionOptions.rtoCeilingFor(8000, (int) headroom));
        assertEquals(2146, ConnectionOptions.rtoCeilingFor(1000, (int) headroom));
    }
}
