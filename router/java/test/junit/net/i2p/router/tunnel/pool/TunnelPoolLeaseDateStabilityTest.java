package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests that a published lease is dated from the gateway hop's build-time expiration, so
 * re-minting the same tunnel cannot give the same lease an earlier end date.
 *
 * <p>The regression: the lease was dated from the lesser of the tunnel's own expiration and
 * the hop's, and the tunnel's expiration is revised in place - {@code ExpireJob}
 * writes the batch expiry into the config as the tunnel is scheduled, and the prune and
 * slow-tunnel passes write an early expiry. Every re-mint therefore published the same
 * tunnel id with a shorter lease, and a floodfill comparing lease dates refused the newer
 * publication as not newer. Upstream dates the lease from the hop config for exactly this
 * reason and says so in a comment at its {@code locked_buildNewLeaseSet()}; this tree
 * inverted it in 653d0a55cc. Measured on a live router: advertised lease life 230-292 s
 * against a path routable for over 1,100 s, and 146 LeaseSet re-mints in 30 minutes.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseDateStabilityTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper of {@link TunnelPool},
     * so the instance carries no state.
     */
    public TunnelPoolLeaseDateStabilityTest() {
    }

    /** <p>Shared router context for the tunnel configs this test builds. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>The build-time lifetime a hop config is given, as the pool sets it. */
    private static final long LIFETIME = 11 * MINUTE;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>The whole point of the rule: marking a tunnel for early expiry moves its own
     * expiration, and the lease must not follow. Two mints of the same tunnel have to
     * produce the same lease date, or the second publication is older on the wire and the
     * floodfill drops it.
     */
    @Test
    public void testAnEarlyExpiryMarkDoesNotMoveTheLeaseDate() {
        long now = 1_700_000_000_000L;
        PooledTunnelCreatorConfig cfg = tunnel(now + LIFETIME, now + LIFETIME);
        long before = TunnelPool.leaseExpiration(cfg);
        assertEquals("a fresh tunnel's lease is dated from its hop", now + LIFETIME, before);

        // What ExpireJob and the prune pass do: the tunnel's own date is rewritten
        // in place, the hop config is left alone.
        cfg.setExpiration(now + 2 * MINUTE);
        assertEquals("the same tunnel still mints the same lease date",
                     before, TunnelPool.leaseExpiration(cfg));
    }

    /**
     * <p>When the tunnel's own expiration is the shorter of the two, the hop still bounds
     * the lease. The tunnel date is the one that drifts, and it is not a fact about the
     * gateway that a peer is being asked to route through.
     */
    @Test
    public void testTheHopBoundsTheLeaseEvenWhenTheTunnelIsShorter() {
        long now = 1_700_000_000_000L;
        PooledTunnelCreatorConfig cfg = tunnel(now + 3 * MINUTE, now + LIFETIME);
        assertEquals(now + LIFETIME, TunnelPool.leaseExpiration(cfg));
    }

    /**
     * <p>A hop config that was never given a date reports a sentinel, not a date in the
     * past, so it must not bound the lease - taking it literally would advertise a
     * full-lifetime tunnel as a 60 s one.
     */
    @Test
    public void testAHopWithoutADateFallsBackToTheTunnel() {
        long now = 1_700_000_000_000L;
        PooledTunnelCreatorConfig cfg = tunnel(now + LIFETIME, -1);
        assertEquals(now + LIFETIME, TunnelPool.leaseExpiration(cfg));
    }

    /**
     * <p>The lengthening stays inside what the path can actually serve: the lease ends at
     * or before the hop's own expiration, and the mint's cap still applies, so a lease
     * never outlives the gateway a peer is routing to.
     */
    @Test
    public void testTheLeaseNeverOutlivesTheHop() {
        long now = 1_700_000_000_000L;
        PooledTunnelCreatorConfig cfg = tunnel(now + LIFETIME, now + LIFETIME);
        long end = TunnelPool.computeLeaseEndDate(TunnelPool.leaseExpiration(cfg), now,
                                                  10 * MINUTE);
        assertTrue("the lease must end no later than the hop it advertises, got " +
                   (end - now) + "ms", end <= now + LIFETIME);
        assertTrue("and no later than the pool's lease cap, got " + (end - now) + "ms",
                   end <= now + 10 * MINUTE);
    }

    /**
     * <p>A one-hop inbound tunnel with the given tunnel expiration and hop expiration.
     *
     * @param tunnelExpiration the tunnel's own expiration, the value the pool revises
     * @param hopExpiration the hop-0 config's expiration, or -1 when it was never set
     * @return a tunnel config for {@link TunnelPool#leaseExpiration}, never null
     */
    private static PooledTunnelCreatorConfig tunnel(long tunnelExpiration,
                                                    long hopExpiration) {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool());
        cfg.setPeer(0, new Hash(new byte[Hash.HASH_LENGTH]));
        cfg.getConfig(0).setReceiveTunnelId(1000L);
        cfg.getConfig(0).setExpiration(hopExpiration);
        cfg.setExpiration(tunnelExpiration);
        return cfg;
    }

    /**
     * <p>A pool for the tunnel configs to be built against. Nothing is ever run through
     * it, so the manager and the selector are mocks.
     *
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(false);
        settings.setQuantity(4);
        return new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                              mock(TunnelPeerSelector.class));
    }
}
