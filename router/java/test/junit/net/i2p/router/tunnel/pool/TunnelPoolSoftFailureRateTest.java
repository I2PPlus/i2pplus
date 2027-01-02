package net.i2p.router.tunnel.pool;

import java.util.Collections;
import java.util.List;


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
     * every value and an age rather than a timestamp, and every line of it stays
     * inside the log's width.
     */
    @Test
    public void testCondemnDetailNamesTheTraffic() {
        String row = TunnelPool.condemnRow("Client pool ZzzOT", "outbound ", 15, true,
                                           TunnelPool.softCondemnSegments(15, 3_000, NOW - 120_000,
                                                                         NOW));
        assertTrue("[" + row + "]", row.contains("Carried: 3000 messages"));
        assertTrue("[" + row + "]", row.contains("Share failed: 0.5%"));
        assertTrue("[" + row + "]", row.contains("Last real data: 120s"));
        assertTrue("[" + row + "]", row.startsWith("Client pool ZzzOT ->" +
                                                  " Marked outbound tunnel failing after 15"));
        for (String seg : row.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
    }

    /**
     * <p>A tunnel that carried nothing reports a full share and "never" rather than
     * an epoch duration, and the share never reads past 100%.
     */
    @Test
    public void testCondemnDetailHandlesNoTraffic() {
        String detail = join(TunnelPool.softCondemnSegments(15, 0, 0, NOW));
        assertTrue("[" + detail + "]", detail.contains("Carried: 0 messages"));
        assertTrue("[" + detail + "]", detail.contains("Share failed: 100%"));
        assertTrue("[" + detail + "]", detail.contains("Last real data: Never"));
        // more failures than messages, the share is capped, not 1500%
        String capped = join(TunnelPool.softCondemnSegments(15, 1, NOW - 1000, NOW));
        assertTrue("[" + capped + "]", capped.contains("Share failed: 100%"));
    }

    /**
     * <p>The two traffic values are different counters and the labels have to say so.
     * The count is every message through the tunnel, a test round included; the age
     * is stamped only where user data was delivered. A live router wrote "Carried:
     * 352 messages * Last traffic: Never" - 352 messages through a tunnel that
     * "never" had traffic, which reads as a broken row until the reader knows the
     * 352 were tests. So the age names the kind of traffic it has never seen.
     */
    @Test
    public void testTheCarriedCountAndTheRealDataAgeDoNotContradict() {
        String detail = join(TunnelPool.softCondemnSegments(15, 352, 0, NOW));
        assertTrue("[" + detail + "]", detail.contains("Carried: 352 messages"));
        assertTrue("[" + detail + "]", detail.contains("Last real data: Never"));
        assertFalse("no bare 'traffic' for the data stamp: " + detail,
                    detail.contains("Last traffic"));
    }

    /**
     * <p>The cumulative bar names what its count covers as a measurement beside the
     * row, not a parenthetical on a 110-column run of the old form.
     */
    @Test
    public void testCumulativeBarNamesWhatItCounted() {
        String row = TunnelPool.condemnRow("Outbound exploratory pool", "", 9999, false,
                                           Collections.<String>emptyList());
        assertTrue("[" + row + "]", row.contains("cumulative failures"));
        assertTrue("[" + row + "]", row.contains("Counted: data phase + test"));
        assertTrue("[" + row + "]", !row.contains("("));
        for (String seg : row.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
    }

    /**
     * <p>Segments joined the way a row carries them, so the assertions above read the
     * same text the log page shows.
     *
     * @param segs the segments to join
     * @return the joined text
     */
    private static String join(List<String> segs) {
        StringBuilder sb = new StringBuilder();
        for (String seg : segs) {
            sb.append(" * ").append(seg);
        }
        return sb.toString();
    }
}
