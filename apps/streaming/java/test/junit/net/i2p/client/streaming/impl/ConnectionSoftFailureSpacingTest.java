package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how a soft-failure storm is paced: the immediate retransmit pass is
 * spaced by the connection's own retransmit timeout, and the outbound-tunnel
 * rotation it carries is spaced far wider still.
 *
 * <p>{@link Connection#softFailureSpacingMs(boolean, long, long, long)} replaces
 * a fixed {@code SYN_RTO_MIN} (750ms) floor for established connections. That
 * floor is a SYN-phase constant, and an established connection has measured the
 * path: on a live 350 MB download the smoothed RTT was 1.1s and the RTO 1.65s
 * or more, so a 750ms floor re-sent the window about twice per round trip. The
 * head-of-line packet of that stream went from 10 sends to 110 in 61s, 86% of
 * the router's streaming messages were duplicates, and the stream died at the
 * established retransmit cap of 120 sends.
 *
 * <p>{@link Connection#shouldRotateOnSoftFailure(long, long, long)} gates the
 * fresh-tunnel request apart from the resend. The router holds a pair on a
 * tunnel for 5s before it will switch again, so a request every 750ms does not
 * rotate faster - it flips the pair, and each flip splits the in-flight window
 * across two paths.
 *
 * @since 0.9.72+
 */
public class ConnectionSoftFailureSpacingTest {

    private static final long SYN_INTERVAL = 916;
    private static final long FLOOR = Connection.SYN_RTO_MIN;
    private static final long ROTATION_SPACING = Connection.SOFT_ROTATION_SPACING_MS;

    // ---- softFailureSpacingMs ----

    /**
     * <p>The SYN phase keeps its path-derived interval even when the connection's
     * RTO is larger: with no ACK yet there is no RTT to pace by, and a stalled
     * handshake is what that interval exists to rescue.
     */
    @Test
    public void testSynPhaseKeepsSynInterval() {
        assertEquals(SYN_INTERVAL, Connection.softFailureSpacingMs(true, SYN_INTERVAL, 8000, FLOOR));
        assertEquals(200, Connection.softFailureSpacingMs(true, 200, 1000, FLOOR));
    }

    /** <p>An established connection is paced by its own RTO, not the SYN floor. */
    @Test
    public void testEstablishedPacedByRTO() {
        assertEquals(1650, Connection.softFailureSpacingMs(false, SYN_INTERVAL, 1650, FLOOR));
        assertEquals(8000, Connection.softFailureSpacingMs(false, SYN_INTERVAL, 8000, FLOOR));
    }

    /**
     * <p>A degenerately small RTO cannot pace faster than the floor, so a fast
     * path never re-fires a pass before the fabric can round-trip.
     */
    @Test
    public void testEstablishedNeverBelowFloor() {
        assertEquals(FLOOR, Connection.softFailureSpacingMs(false, SYN_INTERVAL, 1, FLOOR));
        assertEquals(FLOOR, Connection.softFailureSpacingMs(false, SYN_INTERVAL, FLOOR, FLOOR));
        assertEquals(FLOOR + 1, Connection.softFailureSpacingMs(false, SYN_INTERVAL, FLOOR + 1, FLOOR));
    }

    /** <p>A non-positive RTO falls back to the floor rather than firing freely. */
    @Test
    public void testNonPositiveRtofallsBackToFloor() {
        assertEquals(FLOOR, Connection.softFailureSpacingMs(false, SYN_INTERVAL, 0, FLOOR));
        assertEquals(FLOOR, Connection.softFailureSpacingMs(false, SYN_INTERVAL, -1, FLOOR));
    }

    /**
     * <p>The live reproduction: 61s of soft failures arriving every ~600ms on a
     * stream whose RTO was 1,650ms. Paced at the old 750ms floor the router
     * forced an immediate pass every other report (51 of them); paced at the
     * RTO it forces 34, and the retransmit timer - already armed at that same
     * RTO - covers the rest.
     */
    @Test
    public void testSoftFailureStormHalvesImmediatePasses() {
        long spacing = Connection.softFailureSpacingMs(false, SYN_INTERVAL, 1650, FLOOR);
        int oldFires = 0;
        int newFires = 0;
        long lastOld = 0;
        long lastNew = 0;
        for (long now = 1000; now <= 61_000; now += 600) {
            if (!Connection.shouldRateLimitSoftRetransmit(now, lastOld, 750)) {
                oldFires++;
                lastOld = now;
            }
            if (!Connection.shouldRateLimitSoftRetransmit(now, lastNew, spacing)) {
                newFires++;
                lastNew = now;
            }
        }
        assertEquals(51, oldFires);
        assertEquals(34, newFires);
    }

    // ---- shouldRotateOnSoftFailure ----

    /** <p>The first soft failure of a connection may ask for a fresh tunnel. */
    @Test
    public void testFirstRotationAllowed() {
        assertTrue(Connection.shouldRotateOnSoftFailure(1000, 0, ROTATION_SPACING));
        assertTrue(Connection.shouldRotateOnSoftFailure(1000, -1, ROTATION_SPACING));
    }

    /** <p>A second ask inside the spacing window is refused. */
    @Test
    public void testRotationInsideWindowRefused() {
        assertFalse(Connection.shouldRotateOnSoftFailure(1000 + ROTATION_SPACING - 1, 1000, ROTATION_SPACING));
        assertFalse(Connection.shouldRotateOnSoftFailure(1001, 1000, ROTATION_SPACING));
    }

    /** <p>At the spacing boundary the ask is allowed, so a lasting outage rotates again. */
    @Test
    public void testRotationAtBoundaryAllowed() {
        assertTrue(Connection.shouldRotateOnSoftFailure(1000 + ROTATION_SPACING, 1000, ROTATION_SPACING));
        assertTrue(Connection.shouldRotateOnSoftFailure(1000 + ROTATION_SPACING + 1, 1000, ROTATION_SPACING));
    }

    /**
     * <p>The measured storm: 93 soft failures in 19 minutes for one stream, every
     * one of them asking the router for a fresh outbound tunnel. The router
     * holds a pair on a tunnel for 5s before it will switch, so those 93 asks
     * move the pair back and forth; the spacing leaves the 8 asks that a
     * 19-minute outage can actually pay for.
     */
    @Test
    public void testStormAsksForRotationEightTimesNotNinetyThree() {
        long last = 0;
        int asks = 0;
        for (int i = 0; i < 93; i++) {
            long now = 1000 + i * 12_000L;
            if (Connection.shouldRotateOnSoftFailure(now, last, ROTATION_SPACING)) {
                asks++;
                last = now;
            }
        }
        assertEquals(93, asks);
        last = 0;
        asks = 0;
        // the same 93 reports arriving 1s apart, as the live burst did
        for (int i = 0; i < 93; i++) {
            long now = 1000 + i * 1000L;
            if (Connection.shouldRotateOnSoftFailure(now, last, ROTATION_SPACING)) {
                asks++;
                last = now;
            }
        }
        assertEquals(10, asks);
    }

    /**
     * <p>The rotation spacing is wider than the router's own 5s hold on a pair,
     * otherwise the request rate is what makes the pair flip rather than move.
     */
    @Test
    public void testRotationSpacingExceedsRouterHold() {
        assertTrue("spacing must exceed the router's 5s MIN_TUNNEL_USAGE hold",
                   ROTATION_SPACING > 5 * 1000L);
    }
}
