package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the time a paced connection needs to put one congestion window on the
 * fabric, the figure that bounds its retransmit ceiling above its own round trip.
 *
 * <p>A retransmit timer is armed for the ACK of the first packet of a window, and
 * the rest of the window goes out behind it. A ceiling under the window's
 * emission time therefore expires before the ACK it is waiting for could have
 * been sent, and the resend is self-inflicted. Measured on a live router on
 * 2026-12-06: an 8 MB transfer ran a 30-45 message window at a 39ms median pace,
 * 1.2-1.8s to emit, on a path whose RTT was 591ms, with the router-wide ceiling
 * parked at its 1000ms floor. That stream logged 2,886 paced resends, 2,819 of
 * them on a packet that had been sent exactly once, and a retransmit ratio of
 * 178.8% on a path that was not losing.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowEmissionTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no state.
     *
     * @since 0.9.72+
     */
    public ConnectionWindowEmissionTest() {}

    /** <p>The measured shape: a 40-message window of 1400-byte messages at 36 KB/s. */
    @Test
    public void testEmissionIsWindowTimesMessageOverRate() {
        assertEquals(1555, Connection.pacingEmissionMs(40, 1400, 36000));
        // the same window paced one packet per 39ms
        assertEquals(1560, Connection.pacingEmissionMs(40, 1400, 35897));
    }

    /**
     * <p>No pacing evidence of any kind means no emission time, including the
     * {@link Long#MAX_VALUE} "no pacing" sentinel the rate cache carries when the
     * window is smaller than one packet per stall interval.
     */
    @Test
    public void testDegenerateInputsGiveNoEmission() {
        assertEquals(0, Connection.pacingEmissionMs(0, 1400, 36000));
        assertEquals(0, Connection.pacingEmissionMs(40, 0, 36000));
        assertEquals(0, Connection.pacingEmissionMs(40, 1400, 0));
        assertEquals(0, Connection.pacingEmissionMs(40, 1400, -1));
        assertEquals("the no-pacing sentinel is not a rate", 0,
                     Connection.pacingEmissionMs(40, 1400, Long.MAX_VALUE));
    }

    /**
     * <p>A fast path emits its window well inside one round trip, so its ceiling
     * stays where the plain RTT headroom puts it.
     */
    @Test
    public void testAFastPathEmitsInsideItsRoundTrip() {
        long emit = Connection.pacingEmissionMs(16, 1400, 1_000_000);
        assertTrue("emission " + emit + "ms should sit under a round trip", emit < 100);
    }

    /**
     * <p>A wide window on a slow pace must not overflow the int-sized arithmetic the
     * ceiling is carried in.
     */
    @Test
    public void testAWideWindowDoesNotOverflow() {
        long emit = Connection.pacingEmissionMs(65535, 16384, 1);
        assertTrue(emit > 0);
        assertEquals(1_073_725_440_000L, emit);
    }
}
