package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for the two decisions behind repairing a lost local-hop transport
 * session: {@link TunnelPool#reconnectsLostHop(TunnelPool.SessionLoss)} and
 * {@link TunnelPool#shouldProbeLostHop(Long, long, long)}.
 * <p>A tunnel is a crypto path above the transport, so when the session to its local
 * hop dies the tunnel stays in the pool counted and unusable, and the pool's only
 * action used to be to exclude it and wait out the hysteresis window for a replacement
 * build. Measured on a live router on 2026-12-22 over 35 minutes, 256 zombie tunnels
 * were attributed to this router's own idle closes against 72 where the peer itself
 * went away - the repairable majority was being handled exactly like the
 * unrecoverable case.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLostHopProbeTest {

    private static final long NOW = 100L * 60 * 1000L;

    /**
     * <p>Test case carrying the decision cases; every case calls a static, so no pool,
     * selector or tunnel in flight is needed.
     */
    public TunnelPoolLostHopProbeTest() {
    }

    /**
     * <p>A session this router closed itself is the recoverable case: the peer is
     * reachable and would answer a handshake, so what is missing is the session, not
     * the tunnel.
     */
    @Test
    public void aSessionWeClosedIsRepaired() {
        assertTrue(TunnelPool.reconnectsLostHop(TunnelPool.SessionLoss.OURSIDE));
    }

    /**
     * <p>A peer that went away has nobody to ask, and an unattributable loss has no
     * evidence that asking helps; both stay on the hysteresis window and the
     * replacement build, which is the honest handling of a loss this router did not
     * cause.
     */
    @Test
    public void aLossWeDidNotCauseIsNotRepaired() {
        assertFalse(TunnelPool.reconnectsLostHop(TunnelPool.SessionLoss.PEER_DEAD));
        assertFalse(TunnelPool.reconnectsLostHop(TunnelPool.SessionLoss.UNKNOWN));
        assertFalse(TunnelPool.reconnectsLostHop(null));
    }

    /** <p>A hop that has never been probed is due for a probe. */
    @Test
    public void aHopNeverProbedIsDue() {
        assertTrue(TunnelPool.shouldProbeLostHop(null, NOW, 120 * 1000L));
    }

    /**
     * <p>Inside the cooldown the same hop is not asked twice: the health counts run
     * many times a minute, and without a per-hop rate one lost hop would put a message
     * to that peer on every pass.
     */
    @Test
    public void aHopProbedInsideTheCooldownIsSkipped() {
        long cooldown = 120 * 1000L;
        assertFalse(TunnelPool.shouldProbeLostHop(Long.valueOf(NOW - 1), NOW, cooldown));
        assertFalse(TunnelPool.shouldProbeLostHop(Long.valueOf(NOW - cooldown + 1), NOW, cooldown));
    }

    /** <p>At the cooldown the hop is due again, and past it as well. */
    @Test
    public void aHopAgedOutOfTheCooldownIsDueAgain() {
        long cooldown = 120 * 1000L;
        assertTrue(TunnelPool.shouldProbeLostHop(Long.valueOf(NOW - cooldown), NOW, cooldown));
        assertTrue(TunnelPool.shouldProbeLostHop(Long.valueOf(NOW - cooldown - 1), NOW, cooldown));
    }

    /**
     * <p>The probe rate is pinned against the two drop bars it exists to precede. It
     * must not be shorter than the advertised-tunnel bar, or one hop would be asked
     * several times on the way to being dropped, and it must not exceed the spare-
     * tunnel bar, or a hop still without a session when its spare tunnel is dropped has
     * only ever been asked once.
     */
    @Test
    public void theProbeRateSitsBetweenTheTwoDropBars() {
        assertTrue(TunnelPool.LOST_HOP_PROBE_COOLDOWN_MS >=
                   TunnelPool.ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS);
        assertTrue(TunnelPool.LOST_HOP_PROBE_COOLDOWN_MS <=
                   TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS);
    }

    /**
     * <p>The probe ledger is bounded, so it cannot grow with every distinct hop the
     * router loses a session to over its lifetime - and the bound has to be wide enough
     * to cover the hops of a full pool at once, or pruning starts discarding live
     * suppression and the rate limit stops meaning anything.
     */
    @Test
    public void theProbeLedgerIsBoundedButNotTiny() {
        assertTrue(TunnelPool.LOST_HOP_PROBE_MAX >= 64);
        assertEquals(512, TunnelPool.LOST_HOP_PROBE_MAX);
    }
}
