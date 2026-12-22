package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests the two lease-eligibility floors a pool mints a LeaseSet at.
 *
 * <p>The pool's normal floor ({@code LEASE_MIN_REMAINING_MS}, 3 minutes) is a
 * propagation rule: an advertised lease has to outlive the trip to the floodfills.
 * A mint that is keeping a lapsing copy alive is not chasing propagation, and on a
 * live router holding to the floor there cost reachability outright — pools holding
 * 4 or 5 tunnels published "Have 1 of 3" with 2 tunnels refused as "Expiring", the
 * hosted copy then lapsed, and 679 lookups in 20 minutes answered "Locally hosted
 * LeaseSet not in this NetDb" while the sends that depend on it died 24s later.
 * The emergency floor ({@link TunnelPool#EMERGENCY_LEASE_MIN_REMAINING_MS}) lets
 * that mint advertise what the pool is actually holding.
 *
 * @since 0.9.72+
 */
public class TunnelPoolMintFloorTest {

    /**
     * <p>JUnit fixture object; every test builds its own pool over the shared
     * context, so the instance carries no state.
     */
    public TunnelPoolMintFloorTest() {
    }

    /** <p>Shared router context for the pools and tunnels this test builds. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds, for the lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /**
     * <p>How long past a tunnel's expiry the dispatcher still routes for it, mirroring the
     * grace period {@link ExpireJob} keeps a retired tunnel alive for. A lease dated from
     * the gateway hop can run past a tunnel whose expiry was pulled in by an early-expiry
     * mark, and this is the window that makes that deliverable rather than lost - so it is
     * the bound a lease has to stay inside.
     */
    private static final long DISPATCHER_GRACE_MS = 10 * MINUTE;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A started client inbound pool wanting the given number of tunnels.
     *
     * <p>Started, because a dead pool refuses to mint a LeaseSet at all and the
     * floor under test would never be reached. {@code _alive} is set directly
     * rather than by calling {@code startup()}, which also publishes an initial
     * LeaseSet and creates rate stats — machinery this test does not exercise.
     *
     * @param quantity tunnels the pool is configured to hold, its LeaseSet target
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool(int quantity) {
        assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(quantity);
        TunnelPool pool = new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                                         mock(TunnelPeerSelector.class));
        pool._alive = true;
        return pool;
    }

    /**
     * <p>A tested-GOOD three-hop inbound tunnel with the given identity and remaining
     * life.
     *
     * <p>Three hops, not one: the collection pass turns a zero-hop tunnel away
     * unless the pool is expressly configured to expose the router directly, so a
     * one-hop fixture would be rejected for a reason unrelated to the floor under
     * test. Every hop's own expiration is set as well, the way
     * {@code TunnelPool.createConfig()} does for a real tunnel — a
     * {@code HopConfig} starts at {@code -1}, and
     * {@code buildLeaseFromTunnel()} takes the lease date from the earlier of the
     * tunnel and its gateway hop, so an unset hop would floor every lease to 60s
     * and every assertion below would measure that instead of the floor.
     *
     * @param owner the pool that will hold it, so the config's pool lookups
     *              resolve the way they do in the running router
     * @param receiveTunnelId receive tunnel id of the inbound gateway hop, the
     *                        value a lease for this tunnel carries
     * @param gateway ordinal the gateway hash is built from
     * @param remaining ms of life left on the tunnel at creation
     * @return a three-hop tunnel that has passed a test, never failed
     */
    private static PooledTunnelCreatorConfig tunnel(TunnelPool owner, long receiveTunnelId,
                                                    int gateway, long remaining) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 3, true, null, owner);
        long expires = _ctx.clock().now() + remaining;
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gateway));
        cfg.setPeer(1, hash(gateway + 100));
        cfg.setPeer(2, hash(gateway + 200));
        for (int i = 0; i < 3; i++) {
            cfg.getConfig(i).setExpiration(expires);
        }
        cfg.setExpiration(expires);
        cfg.testSuccessful(120);
        return cfg;
    }

    /**
     * <p>A gateway hash built from an ordinal, so each fixture tunnel is distinct.
     *
     * @param ordinal written into the hash's first four bytes, big-endian
     * @return a hash whose first four bytes are the ordinal and the rest zero
     */
    private static Hash hash(int ordinal) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) (ordinal >>> 24);
        data[1] = (byte) (ordinal >>> 16);
        data[2] = (byte) (ordinal >>> 8);
        data[3] = (byte) ordinal;
        return Hash.create(data);
    }

    /**
     * <p>The receive tunnel id of the lease at the given index.
     *
     * @param ls the minted LeaseSet
     * @param index which lease to read
     * @return the id that lease advertises, so a test can name the tunnel it came from
     */
    private static long advertisedId(LeaseSet ls, int index) {
        return ls.getLease(index).getTunnelId().getTunnelId();
    }

    /**
     * <p>The end date of the lease at the given index, in ms since the epoch.
     *
     * @param ls the minted LeaseSet
     * @param index which lease to read
     * @return the date that lease advertises
     */
    private static long advertisedEnd(LeaseSet ls, int index) {
        return ls.getLease(index).getEndDate().getTime();
    }

    // ---- the two floors ----

    /**
     * <p>A pool holding one healthy and one near-expiry tunnel advertises only the
     * healthy one at the normal floor, and both at the emergency floor.
     *
     * <p>This is the live-router case exactly: a pool with tunnels in hand, one of
     * them inside the three-minute propagation floor, publishing a thinner LeaseSet
     * than it has tunnels for. The lower floor is what makes the mint advertise the
     * tunnel the router is actually holding.
     *
     * <p>Each mint runs on its own pool. A pool that has already published a
     * LeaseSet also runs the propagation rotation, which is a separate rule with its
     * own tests, and here it would drop the very lease the widening added.
     */
    @Test
    public void theEmergencyMintAdvertisesTheTunnelTheNormalMintTurnsAway() {
        TunnelPool normalPool = pool(2);
        normalPool.addTunnel(tunnel(normalPool, 1000, 1, 8 * MINUTE));
        normalPool.addTunnel(tunnel(normalPool, 1001, 2, 2 * MINUTE));

        LeaseSet normal = normalPool.getInboundTunnelsAsLeaseSet();
        assertNotNull(normal);
        assertEquals("the normal mint advertised a tunnel inside its floor",
                     1, normal.getLeaseCount());
        assertEquals(1000L, advertisedId(normal, 0));

        TunnelPool widePool = pool(2);
        widePool.addTunnel(tunnel(widePool, 1000, 1, 8 * MINUTE));
        widePool.addTunnel(tunnel(widePool, 1001, 2, 2 * MINUTE));

        LeaseSet emergency =
            widePool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull("the emergency mint published nothing from a tunnel it holds", emergency);
        assertEquals("the emergency mint did not advertise the near-floor tunnel",
                     2, emergency.getLeaseCount());
    }

    /**
     * <p>A pool whose only tunnel sits inside the normal floor publishes nothing at
     * that floor when it has never published a GOOD LeaseSet.
     *
     * <p>The degraded fallback is withheld until a GOOD set has been published once,
     * so the mint answers null rather than a lease the network would not have time to
     * propagate.
     */
    @Test
    public void aNearFloorTunnelIsNotAdvertisedByTheNormalMint() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 2 * MINUTE));
        assertNull("the normal mint must not advertise a tunnel inside its floor",
                   pool.getInboundTunnelsAsLeaseSet());
    }

    /**
     * <p>The advertised lease still carries an honest end date.
     *
     * <p>{@code computeLeaseEndDate} subtracts a 60s safety margin and floors the
     * result at 60s, so a tunnel with two minutes of life yields a lease of one
     * minute — never a lease that outlives the tunnel behind it.
     */
    @Test
    public void theEmergencyLeaseEndDateStaysInsideTheTunnelsLife() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 2 * MINUTE));
        long before = _ctx.clock().now();
        LeaseSet ls =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(ls);
        long after = _ctx.clock().now();
        long end = advertisedEnd(ls, 0);
        // The 60s floor is applied at mint time, so measure from mint time; a
        // second of clock movement between the mint and the read is not a defect.
        assertTrue("lease ends " + (end - before) + "ms out, before the 60s floor",
                   end >= before + MINUTE - 1000);
        assertTrue("lease ends " + (end - after) + "ms out, past the tunnel's own expiry",
                   end <= after + 2 * MINUTE);
    }

    /**
     * <p>The lower floor does not reach down to a tunnel it cannot honestly name.
     *
     * <p>Ten seconds of life is under even the emergency floor, and the lease that
     * would come out of it is floored at 60s — a date the tunnel cannot keep. The
     * mint must still refuse it.
     */
    @Test
    public void theEmergencyMintStillRefusesATunnelItCannotAdvertiseHonestly() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 10_000L));
        assertNull("the emergency mint advertised a tunnel with 10s of life",
                   pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS));
    }

    /**
     * <p>A tunnel that clears both floors is advertised identically by both mints —
     * the widening must not change the healthy path.
     */
    @Test
    public void aHealthyTunnelIsAdvertisedByBothMints() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        LeaseSet normal = pool.getInboundTunnelsAsLeaseSet();
        LeaseSet emergency =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(normal);
        assertNotNull(emergency);
        assertEquals(1, normal.getLeaseCount());
        assertEquals("the two mints disagree about a tunnel that clears both floors",
                     advertisedEnd(normal, 0), advertisedEnd(emergency, 0));
    }

    /**
     * <p>The emergency mint does not answer from the cached LeaseSet.
     *
     * <p>The cached copy was assembled under the normal floor, so it is exactly what an
     * emergency caller is asking to replace. The probe is the object identity, not the
     * lease date: a lease is dated from the gateway hop's build-time expiration, which an
     * early-expiry mark on the tunnel does not move, so re-reading the tunnel legitimately
     * produces the same date. Asserting a shorter one would re-assert the pre-0.9.72 rule
     * that dated a lease from the tunnel's own revised expiration - which made every
     * re-mint publish the same lease with an earlier end date, the thing upstream's
     * "ExpireJob reduces the expiration ... so it isn't stored" comment exists to prevent.
     */
    @Test
    public void theEmergencyMintDoesNotServeTheCachedCopy() {
        TunnelPool pool = pool(2);
        PooledTunnelCreatorConfig cfg = tunnel(pool, 1000, 1, 8 * MINUTE);
        pool.addTunnel(cfg);
        LeaseSet cached = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(cached);
        long cachedEnd = advertisedEnd(cached, 0);

        cfg.setExpiration(_ctx.clock().now() + 2 * MINUTE);
        LeaseSet fresh =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(fresh);
        assertNotSame("the emergency mint answered from the cached copy", cached, fresh);
        long freshEnd = advertisedEnd(fresh, 0);
        assertEquals("the lease is dated from the hop, which the mark does not move",
                     cachedEnd, freshEnd);
        assertTrue("the emergency mint's lease ends " + (freshEnd - _ctx.clock().now()) +
                   "ms out, past what the dispatcher still routes for this tunnel",
                   freshEnd <= _ctx.clock().now() + 2 * MINUTE + DISPATCHER_GRACE_MS);
    }

    /**
     * <p>A hop whose expiration was never set does not shorten the lease.
     *
     * <p>{@code HopConfig} starts its expiration at {@code -1}, and
     * {@code buildLeaseFromTunnel()} bounds the lease by the gateway hop's
     * expiration. Taking that sentinel as a date min()s the bound into the past, and
     * the 60s floor of {@code computeLeaseEndDate} then advertises what should be a
     * 10-minute lease as a one-minute one — the destination looks about to die on
     * every publish, and the re-publish job chases it.
     */
    @Test
    public void anUnsetHopExpirationDoesNotShortenTheLease() {
        TunnelPool pool = pool(1);
        PooledTunnelCreatorConfig cfg = tunnel(pool, 1000, 1, 10 * MINUTE);
        for (int i = 0; i < 3; i++) {
            cfg.getConfig(i).setExpiration(-1);
        }
        pool.addTunnel(cfg);
        long before = _ctx.clock().now();
        LeaseSet ls = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(ls);
        long after = _ctx.clock().now();
        long end = advertisedEnd(ls, 0);
        // The tunnel lives 10 minutes and the lease cap is 10 minutes, so the
        // honest answer is the 60s safety margin short of the tunnel's expiry.
        assertTrue("lease ends " + (end - before) + "ms out, not the 9m the tunnel supports",
                   end >= before + 9 * MINUTE - 1000);
        assertTrue("lease ends " + (end - after) + "ms out, past the tunnel's own expiry",
                   end <= after + 10 * MINUTE);
    }

    /**
     * <p>A hop that does carry a date still bounds the lease — the guard above must
     * not disable the real rule.
     *
     * <p>The gateway hop is what actually routes the bytes, so a lease may not
     * outlive it even when the tunnel config says otherwise.
     */
    @Test
    public void aHopWithARealEarlierExpirationStillBoundsTheLease() {
        TunnelPool pool = pool(1);
        PooledTunnelCreatorConfig cfg = tunnel(pool, 1000, 1, 10 * MINUTE);
        long now = _ctx.clock().now();
        cfg.getConfig(0).setExpiration(now + 4 * MINUTE);
        pool.addTunnel(cfg);
        LeaseSet ls = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(ls);
        long end = advertisedEnd(ls, 0);
        assertTrue("lease ends " + (end - now) + "ms out, past the gateway hop's 4m expiry",
                   end <= now + 4 * MINUTE);
        assertTrue("lease ends " + (end - now) + "ms out, not the hop expiry less the 60s margin",
                   end >= now + 3 * MINUTE - 1000);
    }

    /**
     * <p>The normal mint does answer from the cache, so the emergency path is the only
     * one that re-reads the tunnels.
     *
     * <p>Pins the other half of the cache rule: the cache is not bypassed for
     * ordinary refreshes, which is what keeps a busy router from rebuilding its
     * LeaseSet on every call.
     */
    @Test
    public void theNormalMintServesTheCachedCopy() {
        TunnelPool pool = pool(2);
        PooledTunnelCreatorConfig cfg = tunnel(pool, 1000, 1, 8 * MINUTE);
        pool.addTunnel(cfg);
        LeaseSet first = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(first);
        LeaseSet second = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(second);
        assertEquals("the normal mint rebuilt the LeaseSet instead of using the cache",
                     advertisedEnd(first, 0), advertisedEnd(second, 0));
    }
}
