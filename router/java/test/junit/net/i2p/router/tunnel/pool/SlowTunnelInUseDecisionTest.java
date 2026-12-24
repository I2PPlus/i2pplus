package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import net.i2p.data.TunnelId;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelInfo;
import org.junit.Test;

/**
 * <p>What the slow-tunnel pass does with one tunnel it is allowed to remove.
 * <p>
 * A streaming connection is bound to one tunnel for its whole life, so expiring the
 * tunnel a transfer is using does not hand that transfer to a faster tunnel - it ends
 * the transfer. Measured on a live router: the pass scheduled 657 tunnels for early
 * expiry in 109 minutes while one 46 MB proxy fetch retransmitted 46.7% of its bytes.
 * <p>
 * The in-use rule must be asked only of a tunnel the pass has already decided to replace.
 * Asked earlier, as it first was, 1,050 tunnels in 55 minutes were reported as kept for a
 * transfer when only 231 were slower than the 1,500ms floor, 458 were faster than it, and
 * 361 had never been tested at all - and those 361 lost the expedited latency test they
 * were the candidates for, so a busy tunnel never became measurable. These tests pin the
 * window at its edges, pin that a tunnel which never carried traffic is not protected, and
 * pin that a busy tunnel with too few tests is still owed a test.
 *
 * @since 0.9.72+
 */
public class SlowTunnelInUseDecisionTest {

    /** <p>The default early-expiry delay, the window the pass schedules. */
    private static final long DELAY = TunnelPool.DEFAULT_PRUNE_EARLY_EXPIRY;

    /** <p>The latency floor this router ran the pass at, the value it judged against. */
    private static final long THRESHOLD = 1500L;

    /** <p>Runs the decision helpers; they hold no state. */
    public SlowTunnelInUseDecisionTest() {}

    /**
     * <p>Traffic inside the window the pass is about to cut the tunnel off in means the
     * transfer is still running when the expiry lands.
     */
    @Test
    public void protectsTrafficInsideTheWindow() {
        long now = 1_000_000L;
        assertTrue(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - 1000L, now, DELAY));
        assertTrue(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - 60_000L, now, DELAY));
    }

    /**
     * <p>Traffic older than the window is a transfer that has finished, and the slow
     * tunnel is fair game again - otherwise one busy tunnel is exempt from the pass
     * forever.
     */
    @Test
    public void releasesTrafficOutsideTheWindow() {
        long now = 1_000_000L;
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - (DELAY + 1000L),
                                                                      now, DELAY));
        // the edge itself is outside: the window is [now - delay, now)
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - DELAY, now, DELAY));
    }

    /**
     * <p>A tunnel that has never carried traffic reports 0, and 0 is not a timestamp to
     * compare against the clock - read as one it is always ancient, read carelessly it
     * is always recent.
     */
    @Test
    public void neverCarriedTrafficIsNotInUse() {
        // now is inside the window measured from the epoch, so a 0 stamp would read as
        // "just transferred" if the count were compared as a timestamp
        long now = DELAY / 2;
        assertTrue(now - 0L < DELAY);
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(0L, now, DELAY));
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(-1L, now, DELAY));
    }

    /**
     * <p>A window of zero or less cuts the tunnel the moment the pass decides, so there
     * is no interval in which a transfer could still be running - nothing to protect.
     */
    @Test
    public void noWindowNothingToProtect() {
        long now = 10_000_000L;
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - 1L, now, 0L));
        assertFalse(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now - 1L, now, -5000L));
    }

    /**
     * <p>A stamp slightly in the future is clock jitter between the wall clock the
     * traffic stamp uses and the router's clock this pass reads. Keeping the tunnel is
     * the safe reading of a stamp that says "just now".
     */
    @Test
    public void futureStampIsTreatedAsCurrent() {
        long now = 10_000_000L;
        assertTrue(TunnelPoolManager.carriesTrafficInsideExpiryWindow(now + 500L, now, DELAY));
    }

    /**
     * <p>A tunnel measured slow and carrying nothing is what the pass exists to replace,
     * and that is the pre-existing behaviour the in-use rule must not weaken.
     */
    @Test
    public void replacesASlowTunnelCarryingNothing() {
        long now = 10_000_000L;
        assertEquals(TunnelPoolManager.SlowTunnelAction.REMOVE,
                     TunnelPoolManager.slowTunnelAction(config(4735, 4735, true, 0L),
                                                        THRESHOLD, now, DELAY));
        // and one whose last byte moved before the window the expiry is scheduled in
        PooledTunnelCreatorConfig aged = config(4735, 4735, true, now - DELAY - 1000L);
        assertEquals(TunnelPoolManager.SlowTunnelAction.REMOVE,
                     TunnelPoolManager.slowTunnelAction(aged, THRESHOLD, now, DELAY));
    }

    /**
     * <p>Slow and busy is the case the guard exists for: 148 of the 231 genuine keeps
     * measured on a live router had moved bytes less than 10 seconds before the pass ran.
     */
    @Test
    public void keepsASlowTunnelThatIsCarryingTraffic() {
        long now = 10_000_000L;
        assertEquals(TunnelPoolManager.SlowTunnelAction.KEEP_IN_USE,
                     TunnelPoolManager.slowTunnelAction(config(4735, 4735, true, now - 5000L),
                                                        THRESHOLD, now, DELAY));
    }

    /**
     * <p>A tunnel faster than the threshold is not a candidate at all, and must not be
     * counted as kept for a transfer: 458 of the 1,050 keeps measured on a live router
     * were this case, reported as saved from a cut that was never coming.
     */
    @Test
    public void leavesATunnelFasterThanTheThresholdAlone() {
        long now = 10_000_000L;
        long busy = now - 1000L;
        assertEquals(TunnelPoolManager.SlowTunnelAction.NONE,
                     TunnelPoolManager.slowTunnelAction(config(372, 372, true, busy),
                                                        THRESHOLD, now, DELAY));
        // the threshold itself is not slow: the pass cuts strictly above it
        assertEquals(TunnelPoolManager.SlowTunnelAction.NONE,
                     TunnelPoolManager.slowTunnelAction(config((int) THRESHOLD, 900, true, busy),
                                                        THRESHOLD, now, DELAY));
    }

    /**
     * <p>Fewer than three latency tests means the average cannot be trusted, so the most
     * a badly-behaved tunnel can earn is a faster test - never an expiry.
     */
    @Test
    public void asksForATestWhenTooFewTestsAndTheLastTestWasBad() {
        long now = 10_000_000L;
        // 1.5x the threshold is the bar for asking
        assertEquals(TunnelPoolManager.SlowTunnelAction.TEST_SOON,
                     TunnelPoolManager.slowTunnelAction(config(-1, 2400, false, 0L),
                                                        THRESHOLD, now, DELAY));
        assertEquals(TunnelPoolManager.SlowTunnelAction.NONE,
                     TunnelPoolManager.slowTunnelAction(config(-1, 1600, false, 0L),
                                                        THRESHOLD, now, DELAY));
    }

    /**
     * <p>The regression this test exists to keep out: a busy tunnel with too few tests is
     * owed its test. Asked before this branch, the in-use rule swallowed 361 such tunnels
     * in 55 minutes on a live router, so a tunnel that carried traffic never got the three
     * tests that would have made it judgeable at all.
     */
    @Test
    public void stillAsksForATestWhenTheTunnelIsBusy() {
        long now = 10_000_000L;
        assertEquals(TunnelPoolManager.SlowTunnelAction.TEST_SOON,
                     TunnelPoolManager.slowTunnelAction(config(-1, 2400, false, now - 1000L),
                                                        THRESHOLD, now, DELAY));
        // and an untested busy tunnel is not slow either - nothing to keep, nothing to cut
        assertEquals(TunnelPoolManager.SlowTunnelAction.NONE,
                     TunnelPoolManager.slowTunnelAction(config(-1, -1, false, now - 1000L),
                                                        THRESHOLD, now, DELAY));
    }

    /**
     * <p>An inbound tunnel starts at its gateway, so hop 0's receive ID names it; an
     * outbound tunnel ends there, and the ID that gateway knows it by is hop 0's send ID.
     * Reading the wrong end is what printed "Tunnel ID: null" in every outbound client
     * pool row of this pass.
     */
    @Test
    public void namesTheGatewayEndOfTheTunnel() {
        TunnelId recv = new TunnelId(3112457368L);
        TunnelId send = new TunnelId(1234567890L);
        TunnelInfo info = mock(TunnelInfo.class);
        when(info.getReceiveTunnelId(0)).thenReturn(recv);
        when(info.getSendTunnelId(0)).thenReturn(send);
        assertEquals(recv, TunnelPoolManager.gatewayTunnelId(pool(true), info));
        assertEquals(send, TunnelPoolManager.gatewayTunnelId(pool(false), info));
        // a tunnel with no ID at that end stays null rather than picking the other end,
        // which belongs to a peer that is not the gateway
        TunnelInfo bare = mock(TunnelInfo.class);
        assertNull(TunnelPoolManager.gatewayTunnelId(pool(false), bare));
    }

    /**
     * <p>A tunnel config with the latency readings and the traffic stamp this pass reads.
     *
     * @param average the average of its latency tests, -1 when unmeasured
     * @param last its most recent latency test, -1 when unmeasured
     * @param enough whether it has the three tests an average needs
     * @param lastTraffic when it last carried real traffic, 0 if never
     * @return a mock carrying exactly those readings
     */
    private static PooledTunnelCreatorConfig config(int average, int last, boolean enough,
                                                    long lastTraffic) {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.hasEnoughLatencyTests()).thenReturn(enough);
        when(cfg.getAverageLatency()).thenReturn(average);
        when(cfg.getLastLatency()).thenReturn(last);
        when(cfg.getLastRealTraffic()).thenReturn(lastTraffic);
        return cfg;
    }

    /**
     * <p>A pool whose direction is asked for by the gateway-ID helper.
     *
     * @param inbound true for a pool whose tunnels start at their gateway
     * @return a mock pool reporting that direction
     */
    private static TunnelPool pool(boolean inbound) {
        TunnelPool pool = mock(TunnelPool.class);
        TunnelPoolSettings settings = mock(TunnelPoolSettings.class);
        when(pool.getSettings()).thenReturn(settings);
        when(settings.isInbound()).thenReturn(inbound);
        return pool;
    }
}
