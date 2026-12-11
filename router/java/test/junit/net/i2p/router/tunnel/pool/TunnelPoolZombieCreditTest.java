package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

/**
 * <p>A lost local transport session is attributed once per peer per cooldown, not once
 * per health walk.
 *
 * <p>Measured on a live router: 376,323 unusable-zombie credits and 33,073 our-side
 * session losses in 50 minutes, against 3,287 build samples. The health counts run on
 * the ensure loop and each pass calls the attribution twice - once for the healthy
 * count, once for the usable one - so a session that stayed down for ten minutes was
 * credited hundreds of times, and the transport and cause split read as a frequency of
 * looking rather than a count of sessions lost.
 *
 * <p>Pins {@link TunnelPool#shouldCreditLoss(Long, long, long)}, the pure part of
 * {@link TunnelPool#creditSessionLoss(net.i2p.data.Hash, long)}.
 *
 * @since 0.9.72+
 */
public class TunnelPoolZombieCreditTest {

    /** <p>The shipped cooldown, so the pins move only if the policy does. */
    private static final long COOLDOWN = TunnelPool.LOSS_CREDIT_COOLDOWN_MS;

    /** <p>A wall-clock base for the arithmetic. */
    private static final long T0 = 1_764_000_000_000L;

    /**
     * <p>Builds nothing - the decisions under test are static.
     */
    public TunnelPoolZombieCreditTest() {
    }

    /** <p>A peer with no credit on record is credited. */
    @Test
    public void testAFirstLossIsCredited() {
        assertTrue(TunnelPool.shouldCreditLoss(null, T0, COOLDOWN));
    }

    /** <p>The same outage, seen again on the next walk, is not credited twice. */
    @Test
    public void testTheSameOutageIsNotCreditedAgain() {
        assertFalse(TunnelPool.shouldCreditLoss(T0, T0, COOLDOWN));
        assertFalse(TunnelPool.shouldCreditLoss(T0, T0 + 60_000, COOLDOWN));
        assertFalse("one ms short of the cooldown still suppresses",
                    TunnelPool.shouldCreditLoss(T0, T0 + COOLDOWN - 1, COOLDOWN));
    }

    /** <p>Past the cooldown the same peer is creditable again - a new outage. */
    @Test
    public void testALossAfterTheCooldownIsCreditedAgain() {
        assertTrue(TunnelPool.shouldCreditLoss(T0, T0 + COOLDOWN, COOLDOWN));
        assertTrue(TunnelPool.shouldCreditLoss(T0, T0 + COOLDOWN + 1, COOLDOWN));
    }

    /**
     * <p>The measured shape: one zombie session, walked on every ensure pass, each pass
     * attributing it under both the healthy and the usable figure. 1,200 attributions
     * for one lost session.
     */
    @Test
    public void testOneSessionAcrossManyWalksCreditsOnce() {
        Map<String, Long> ledger = new HashMap<>();
        String peer = "peer-a";
        int credits = 0;
        for (int walk = 0; walk < 600; walk++) {
            long now = T0 + walk * 1000L;
            for (int count = 0; count < 2; count++) {
                if (TunnelPool.shouldCreditLoss(ledger.get(peer), now, COOLDOWN)) {
                    credits++;
                    ledger.put(peer, now);
                }
            }
        }
        assertEquals("1,200 attributions over 10 min", 1, credits);
    }

    /**
     * <p>Several tunnels carried by the one session that died are one session loss,
     * which is what the stat counts.
     */
    @Test
    public void testTunnelsSharingAPeerCreditOnce() {
        Map<String, Long> ledger = new HashMap<>();
        int credits = 0;
        for (int tunnel = 0; tunnel < 6; tunnel++) {
            if (TunnelPool.shouldCreditLoss(ledger.get("peer-a"), T0, COOLDOWN)) {
                credits++;
                ledger.put("peer-a", T0);
            }
        }
        assertEquals(1, credits);
    }

    /** <p>Two peers that both lost their sessions are two losses. */
    @Test
    public void testTwoPeersCreditTwice() {
        Map<String, Long> ledger = new HashMap<>();
        int credits = 0;
        for (String peer : new String[] {"peer-a", "peer-b", "peer-a"}) {
            if (TunnelPool.shouldCreditLoss(ledger.get(peer), T0, COOLDOWN)) {
                credits++;
                ledger.put(peer, T0);
            }
        }
        assertEquals(2, credits);
    }

    /**
     * <p>A session lost, re-established and lost again inside one cooldown is the same
     * outage; a loss a cooldown later is a new one. The cooldown is the tunnel
     * lifetime, so the second case is the only one that can outlive a tunnel.
     */
    @Test
    public void testTheCooldownIsTheTunnelLifetime() {
        assertEquals(TunnelPool.MAX_TUNNEL_LIFETIME_MS, COOLDOWN);
        assertTrue("and a tunnel cannot outlive it", COOLDOWN >= TunnelPool.MAX_TUNNEL_LIFETIME_MS);
    }
}
