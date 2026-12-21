package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Whether the router-wide resend-delay floor may set a connection's retransmit
 * timer above what that connection's own path justifies.
 * Tuner.MinResendDelayParam drives it from the aggregate
 * {@code stream.rtt}, and computeRTO() used to clamp every timer to it as a hard
 * lower bound. On a live router measured 2026-12-21 that put a 1,000ms timer on a
 * connection whose own smoothed RTT was 16ms, and 1,000ms on a 307ms path whose
 * RFC 6298 value is 415ms — every loss on a fast path waited the floor while the
 * aggregate that raised it came from slower streams.
 * <p>The floor is now capped by the connection's own evidence: its RFC 6298 value,
 * or the round trip plus the time to emit one window, whichever is larger. These
 * tests pin both halves — the fast path comes down, and the raise a congested or
 * paced sender genuinely needs stays.
 */
public class ConnectionRtoFloorTest {

    private int _savedMin;
    private int _savedMax;
    private int _savedRto;

    @Before
    public void setUp() {
        _savedMin = ConnectionOptions.getMinResendDelayStatic();
        _savedMax = ConnectionOptions.getMaxResendDelayStatic();
        _savedRto = ConnectionOptions.getMaxRTOStatic();
    }

    @After
    public void tearDown() {
        ConnectionOptions.setMinResendDelay(_savedMin);
        ConnectionOptions.setMaxResendDelay(_savedMax);
        ConnectionOptions.setMaxRTO(_savedRto);
    }

    /**
     * <p>A fast path is not floored to the router-wide value: 16ms round trip, no
     * deviation, a 1,000ms floor from the Tuner.
     */
    @Test
    public void testFastPathIsNotFlooredToTheTunerValue() {
        assertEquals(ConnectionOptions.RTO_FLOOR_MIN_MS,
                     ConnectionOptions.rtoFloorFor(1000, 16, 16, 0));
    }

    /**
     * <p>A degenerate round trip still gets the absolute floor, so the cap on the
     * Tuner's raise cannot buy a retransmit storm.
     */
    @Test
    public void testDegenerateRttGetsTheAbsoluteFloor() {
        assertEquals(ConnectionOptions.RTO_FLOOR_MIN_MS,
                     ConnectionOptions.rtoFloorFor(5000, 2, 1, 0));
        assertEquals("the absolute floor is the stack's own minimum", 100,
                     ConnectionOptions.RTO_FLOOR_MIN_MS);
    }

    /**
     * <p>With no sample at all the router-wide floor is all the evidence there is,
     * and it applies unchanged.
     */
    @Test
    public void testNoSampleKeepsTheTunerFloor() {
        assertEquals(800, ConnectionOptions.rtoFloorFor(800, 0, 0, 0));
        assertEquals(ConnectionOptions.RTO_FLOOR_MIN_MS,
                     ConnectionOptions.rtoFloorFor(50, 0, 0, 0));
    }

    /**
     * <p>The floor may raise a timer up to the path's own headroom — 1.5 round
     * trips — and no further. 307ms RTT with a 1,000ms Tuner floor: the raise stops
     * at 460ms, where the old clamp went to 1,000ms.
     */
    @Test
    public void testRaiseStopsAtThePathsOwnHeadroom() {
        assertEquals(460, ConnectionOptions.rtoFloorFor(1000, 415, 307, 0));
    }

    /**
     * <p>A paced sender keeps the raise it needs: the timer waits for the ACK of the
     * first packet of a window, and that packet went out a whole emission time
     * before the timer was armed. 600ms RTT emitting a window in 1,800ms justifies
     * the full 1,000ms floor.
     */
    @Test
    public void testPacedSenderKeepsTheRaise() {
        assertEquals(1000, ConnectionOptions.rtoFloorFor(1000, 900, 600, 1800));
    }

    /**
     * <p>A floor below the path's own value is simply the floor — the cap only ever
     * lowers a raise, never invents one.
     */
    @Test
    public void testLowerFloorIsUsedAsIs() {
        assertEquals(300, ConnectionOptions.rtoFloorFor(300, 1500, 1000, 0));
    }

    /**
     * <p>End to end: the same 16ms path the live router reported, with the Tuner's
     * 1,000ms floor applied. The timer used to land on the floor; it now sits at the
     * absolute minimum, and the ceiling is untouched.
     */
    @Test
    public void testFastPathConnectionGetsItsOwnTimer() {
        ConnectionOptions.setMinResendDelay(1000);
        ConnectionOptions.setMaxResendDelay(20000);
        ConnectionOptions opts = new ConnectionOptions();
        opts.updateRTT(16);
        opts.updateRTT(16);
        assertEquals(16, opts.getRTT());
        assertEquals("a 16ms path was floored to the router-wide value",
                     ConnectionOptions.RTO_FLOOR_MIN_MS, opts.getRTO());
    }

    /**
     * <p>End to end on the slow side: a 2,000ms path is nowhere near the floor, so
     * its RFC 6298 timer is exactly what it was before the change.
     */
    @Test
    public void testSlowPathTimerIsUntouched() {
        ConnectionOptions.setMinResendDelay(1000);
        ConnectionOptions.setMaxResendDelay(20000);
        ConnectionOptions opts = new ConnectionOptions();
        opts.updateRTT(2000);
        opts.updateRTT(2000);
        // 2000 + 4 * 750, the deviation after two identical samples
        assertEquals("the floor was not binding here and must not bite", 5000,
                     opts.getRTO());
    }

    /**
     * <p>End to end for a paced bulk stream whose deviation has settled: its own RFC
     * value is 644ms, below the Tuner's 1,000ms floor, and the floor still applies —
     * the timer waits for the ACK of the first packet of a window that took 1,800ms
     * to emit, so the raise is justified by this path's own evidence.
     */
    @Test
    public void testPacedConnectionStillGetsTheFloor() {
        ConnectionOptions.setMinResendDelay(1000);
        ConnectionOptions.setMaxResendDelay(20000);
        ConnectionOptions opts = new ConnectionOptions();
        opts.setPacingEmissionMs(1800);
        for (int i = 0; i < 12; i++) {
            opts.updateRTT(600);
        }
        assertEquals("a paced stream lost the headroom its window needs", 1000,
                     opts.getRTO());
    }

    /**
     * <p>The same settled 600ms stream with no window to emit: nothing about this
     * path justifies a 1,000ms timer, so the raise stops at the path's own headroom
     * of 1.5 round trips. The old clamp took it to the floor.
     */
    @Test
    public void testSettledStreamWithoutAPacedWindowIsNotFloored() {
        ConnectionOptions.setMinResendDelay(1000);
        ConnectionOptions.setMaxResendDelay(20000);
        ConnectionOptions opts = new ConnectionOptions();
        for (int i = 0; i < 12; i++) {
            opts.updateRTT(600);
        }
        assertEquals(900, opts.getRTO());
    }
}
