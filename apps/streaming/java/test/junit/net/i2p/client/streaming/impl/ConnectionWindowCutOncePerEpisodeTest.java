package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A window cut is only worth making once the connection has re-earned the capacity
 * it gave up ({@link Connection#mayCutWindowOnLoss(int, int)}).
 *
 * <p>On the measured path a bulk transfer held 40 KB/s on a link that had already
 * carried 80 messages of window. The reason is two rates that do not balance: the
 * graduated cut settles at halving the window
 * ({@link Connection#graduatedLossWindow(int, int)}, strikes &gt;= 3) once per round
 * trip, because an RTO fires every round trip on a path retransmitting 8-13.6% of its
 * data sends, while slow start adds only about a third of the window per round trip
 * ({@code slowStartGrowthRateFactor} 3). Half lost against a third gained decays to the
 * cut floor of 4 messages, and 4 messages of 12.6 KB over a 1.1s round trip is 46 KB/s.
 *
 * <p>Gating the cut on the window having regrown past the previous cut removes the
 * multiplicative term. The connection still concedes on every episode in which it
 * genuinely ran over capacity - it just has to prove that capacity first.
 *
 * <p>These are the pure decision helpers behind the RetransmitEvent RTO cut and the
 * ResendPacketEvent fast-retransmit cut; both are static and stateless, so no router is
 * needed.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowCutOncePerEpisodeTest {

    /** <p>The persistent-loss tier the graduated response settles at. */
    private static final int PERSISTENT_STRIKES = 3;

    /** <p>The floor every graduated tier respects. */
    private static final int CUT_FLOOR = 4;

    /** <p>The window the measured path had demonstrably carried. */
    private static final int MEASURED_PEAK = 80;

    /**
     * <p>No cut is outstanding, so a loss may cut.
     */
    @Test
    public void firstCutIsAlwaysAllowed() {
        assertTrue(Connection.mayCutWindowOnLoss(MEASURED_PEAK, 0));
        assertTrue(Connection.mayCutWindowOnLoss(CUT_FLOOR, 0));
    }

    /**
     * <p>The window is at or under the level of the previous cut, so a second cut gives
     * up capacity that was never re-earned: the connection has not yet regrown, and a
     * second halving on the same evidence is what walks the window to the floor.
     */
    @Test
    public void aSecondCutWaitsForRegrowth() {
        assertFalse(Connection.mayCutWindowOnLoss(40, 80));
        assertFalse(Connection.mayCutWindowOnLoss(80, 80));
        assertTrue(Connection.mayCutWindowOnLoss(81, 80));
    }

    /**
     * <p>The decay the gate is meant to prevent, modelled: one loss per round trip,
     * growth of a third of the window per round trip. Without the gate the window
     * reaches the cut floor inside eight round trips and stays there; with it the
     * window oscillates around the capacity the path has been seen to carry.
     */
    @Test
    public void ungatedCutsDecayToTheFloorAndGatedCutsDoNot() {
        int ungated = MEASURED_PEAK;
        for (int rtt = 0; rtt < 20; rtt++) {
            ungated += Math.max(1, ungated / 3);
            ungated = Connection.graduatedLossWindow(PERSISTENT_STRIKES, ungated);
        }
        assertEquals(CUT_FLOOR, ungated);

        int gated = MEASURED_PEAK;
        int lastCut = 0;
        int low = gated;
        for (int rtt = 0; rtt < 20; rtt++) {
            gated += Math.max(1, gated / 3);
            if (Connection.mayCutWindowOnLoss(gated, lastCut)) {
                lastCut = gated;
                gated = Connection.graduatedLossWindow(PERSISTENT_STRIKES, gated);
            }
            low = Math.min(low, gated);
        }
        assertTrue("gated window floor was " + low, low > CUT_FLOOR * 4);
    }

    /**
     * <p>The gate does not silence the response: a path that keeps outrunning its
     * capacity is cut again, and repeatedly. Twenty round trips of a path that grows
     * past its last cut every time still produce several cuts.
     */
    @Test
    public void aPathThatKeepsOverrunningCapacityIsStillCut() {
        int window = 8;
        int lastCut = 0;
        int cuts = 0;
        for (int rtt = 0; rtt < 20; rtt++) {
            window += Math.max(1, window / 3);
            if (Connection.mayCutWindowOnLoss(window, lastCut)) {
                lastCut = window;
                window = Connection.graduatedLossWindow(PERSISTENT_STRIKES, window);
                cuts++;
            }
        }
        assertTrue("cuts were " + cuts, cuts >= 4);
    }

    /**
     * <p>A cut at the floor is a no-op on the window, so the gate must not be what keeps
     * the connection alive there: the graduated tiers already refuse to go below it.
     */
    @Test
    public void theFloorIsHeldByTheCutItself() {
        assertEquals(CUT_FLOOR, Connection.graduatedLossWindow(PERSISTENT_STRIKES, CUT_FLOOR));
        assertEquals(CUT_FLOOR, Connection.graduatedLossWindow(PERSISTENT_STRIKES, 6));
    }
}
