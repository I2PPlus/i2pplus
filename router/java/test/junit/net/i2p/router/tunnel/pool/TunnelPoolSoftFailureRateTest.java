package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The traffic gate on soft-failure condemnation: a status-3 timeout is a
 * destination event, so the count bar alone condemns busy tunnels whose clients
 * send to destinations that never answer. These tests pin the share of a
 * tunnel's own traffic that has to time out before the count condemns it, and
 * the cases where the count stands on its own.
 */
public class TunnelPoolSoftFailureRateTest {

    /**
     * <p>Runs the rate-gate cases; the gate is a static function of the failing streak,
     * the traffic it sits in and the tunnel's age, so the instance carries no state.
     */
    public TunnelPoolSoftFailureRateTest() {}

    private static final long NOW = 1_700_000_000_000L;
    private static final int BAR = TunnelPool.SOFT_REMOVAL_THRESHOLD;
    private static final int STRESSED_BAR = TunnelPool.SOFT_REMOVAL_THRESHOLD_STRESSED;

    /**
     * <p>A tunnel that carried enough traffic not to have timed out its way out of
     * the pool: the measured case of one absorbing 170 charged timeouts while
     * pumping thousands of messages.
     */
    @Test
    public void testBusyTunnelIsNotCondemnedByCountAlone() {
        assertFalse(TunnelPool.softFailuresCondemn(15, 3_000, NOW - 60_000, NOW, BAR));
        assertFalse(TunnelPool.softFailuresCondemn(170, 40_000, NOW - 60_000, NOW,
                                                   STRESSED_BAR));
        // right at the tolerance: 15 failures may cover 15*20 = 300 messages
        assertFalse(TunnelPool.softFailuresCondemn(15, 300, NOW - 60_000, NOW, BAR));
    }

    /**
     * <p>A tunnel whose sends really do time out is still condemned: the share
     * above the tolerance, and the same count on a tunnel that carried almost
     * nothing.
     */
    @Test
    public void testSickTunnelIsStillCondemned() {
        assertTrue(TunnelPool.softFailuresCondemn(15, 299, NOW - 60_000, NOW, BAR));
        assertTrue(TunnelPool.softFailuresCondemn(8, 20, NOW - 60_000, NOW, BAR));
        // never carried a message at all
        assertTrue(TunnelPool.softFailuresCondemn(8, 0, NOW - 60_000, NOW, BAR));
    }

    /**
     * <p>The count bar still decides first — a streak under the bar never condemns,
     * however little the tunnel carried.
     */
    @Test
    public void testCountBarStillGates() {
        assertFalse(TunnelPool.softFailuresCondemn(BAR, 0, NOW - 60_000, NOW, BAR));
        assertFalse(TunnelPool.softFailuresCondemn(0, 0, NOW - 60_000, NOW, BAR));
        assertFalse(TunnelPool.softFailuresCondemn(STRESSED_BAR, 1, NOW - 60_000, NOW,
                                                   STRESSED_BAR));
    }

    /**
     * <p>A lifetime denominator is only fair while the tunnel is still carrying
     * traffic. Quiet for the soft-failure window, the count stands on its own —
     * otherwise a tunnel that went sick after a long healthy run would be
     * excused by traffic it earned weeks ago.
     */
    @Test
    public void testQuietTunnelKeepsNoCreditForOldTraffic() {
        long window = SoftFailureAttribution.WINDOW_MS;
        // still audible inside the window: the traffic counts
        assertFalse(TunnelPool.softFailuresCondemn(15, 3_000, NOW - window + 1, NOW,
                                                   BAR));
        // silent for the whole window: it does not
        assertTrue(TunnelPool.softFailuresCondemn(15, 3_000, NOW - window, NOW, BAR));
        // never carried real traffic at all
        assertTrue(TunnelPool.softFailuresCondemn(15, 3_000, 0, NOW, BAR));
    }

    /**
     * <p>The tolerance is what it is documented to be, so a change to it shows up
     * here rather than only in a live pool.
     */
    @Test
    public void testToleranceIsTheDocumentedShare() {
        int tol = TunnelPool.SOFT_FAILURE_MESSAGE_TOLERANCE;
        assertEquals(20, tol);
        // exactly the tolerance of traffic excuses, one message less condemns
        int fails = BAR + 1;
        assertFalse(TunnelPool.softFailuresCondemn(fails, fails * tol, NOW - 60_000, NOW,
                                                   BAR));
        assertTrue(TunnelPool.softFailuresCondemn(fails, fails * tol - 1, NOW - 60_000, NOW,
                                                  BAR));
    }

    /**
     * <p>The condemnation row names the traffic the gate weighed, with a unit on
     * every value and an age rather than a timestamp, and stays inside the log's
     * width.
     */
    @Test
    public void testCondemnDetailNamesTheTraffic() {
        String detail = TunnelPool.softCondemnDetail(15, 3_000, NOW - 120_000, NOW);
        assertTrue("[" + detail + "]", detail.contains("Carried: 3000 messages"));
        assertTrue("[" + detail + "]", detail.contains("Share failed: 0.5%"));
        assertTrue("[" + detail + "]", detail.contains("Last traffic: 120s"));
        for (String seg : detail.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
    }

    /**
     * <p>A tunnel that carried nothing reports a full share and "never" rather than
     * an epoch duration, and the share never reads past 100%.
     */
    @Test
    public void testCondemnDetailHandlesNoTraffic() {
        String detail = TunnelPool.softCondemnDetail(15, 0, 0, NOW);
        assertTrue("[" + detail + "]", detail.contains("Carried: 0 messages"));
        assertTrue("[" + detail + "]", detail.contains("Share failed: 100%"));
        assertTrue("[" + detail + "]", detail.contains("Last traffic: Never"));
        // more failures than messages, the share is capped, not 1500%
        String capped = TunnelPool.softCondemnDetail(15, 1, NOW - 1000, NOW);
        assertTrue("[" + capped + "]", capped.contains("Share failed: 100%"));
    }
}
