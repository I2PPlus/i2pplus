package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether the slow-tunnel pass may cut a tunnel that a transfer is riding.
 * <p>
 * A streaming connection is bound to one tunnel for its whole life, so expiring the
 * tunnel a transfer is using does not hand that transfer to a faster tunnel - it ends
 * the transfer. Measured on a live router during one 46 MB proxy fetch: 24 tunnels were
 * scheduled for early expiry while the fetch ran, two of them in the HTTP proxy's own
 * pool, and the fetch retransmitted 46.7% of its bytes. These tests pin the window the
 * pass asks that question with - its own early-expiry delay - at its edges, and pin
 * that a tunnel which has never carried traffic is not protected by it.
 *
 * @since 0.9.72+
 */
public class SlowTunnelInUseDecisionTest {

    /** <p>The default early-expiry delay, the window the pass schedules. */
    private static final long DELAY = TunnelPool.DEFAULT_PRUNE_EARLY_EXPIRY;

    /** <p>Runs the decision helper; it holds no state. */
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
}
