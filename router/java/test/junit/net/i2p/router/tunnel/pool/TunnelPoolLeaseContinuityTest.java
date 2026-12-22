package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;

import static org.mockito.Mockito.mock;

/**
 * <p>Tests that a pool's LeaseSet keeps advertising the leases a peer may already be
 * routing to, and turns one over only when the tunnel behind a lease is gone.
 *
 * <p>The regression: {@code QUALITY_COMPARATOR} orders candidates by latest expiration,
 * and the mint truncates to the pool's LeaseSet target, so whenever a pool held more GOOD
 * tunnels than its target every successful build evicted the oldest advertised lease. A
 * peer holding the previous copy of the LeaseSet was replying into a tunnel the pool had
 * stopped advertising, and a handshake in flight lost its reply path. Measured on a live
 * router over 15 minutes: 851 client-tunnel build timeouts fed replacement builds into
 * pools already above target (7 tunnels against a target of 4), one pool's advertised
 * lease set turned over seven times, 684 outbound messages carried a LeaseSet the
 * destination had never acknowledged, and 14 connects to one destination failed with no
 * SYN acknowledged.
 *
 * <p>Continuity is not stickiness, and the tests below pin both halves: a fresh build may
 * not cut in front of an advertised lease, but an advertised tunnel that is no longer a
 * candidate still loses its lease, so the earliest lease date keeps advancing and the
 * republish schedule and the floodfill's "is this newer" test stay fed.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseContinuityTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper of {@link TunnelPool},
     * so the instance carries no state.
     */
    public TunnelPoolLeaseContinuityTest() {
    }

    /** <p>Shared router context for the tunnel configs this test builds. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds, for the lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>LeaseSet target used throughout, the count of leases a mint may advertise. */
    private static final int WANTED = 4;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A fresh build does not evict an advertised lease. The new tunnel is the
     * freshest in the pool, so the quality order puts it first and a mint that simply
     * truncates would advertise it in place of the oldest existing lease.
     */
    @Test
    public void testFreshBuildKeepsTheAdvertisedLeases() {
        long now = _ctx.clock().now();
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                tunnel(1000, 1, now + 10 * MINUTE),
                tunnel(1001, 2, now + 11 * MINUTE),
                tunnel(1002, 3, now + 12 * MINUTE),
                tunnel(1003, 4, now + 13 * MINUTE),
                tunnel(1004, 5, now + 20 * MINUTE)));
        Collections.sort(candidates, TunnelPool.QUALITY_COMPARATOR);
        assertEquals("the fresh tunnel leads the quality order",
                     Long.valueOf(1004), id(candidates.get(0)));

        TunnelPool.preferAdvertisedTunnels(candidates, advertised(1000, 1001, 1002, 1003));

        List<Long> kept = ids(candidates.subList(0, WANTED));
        assertEquals("the four advertised tunnels are what a truncating mint keeps",
                     new HashSet<>(Arrays.asList(1000L, 1001L, 1002L, 1003L)),
                     new HashSet<>(kept));
        assertEquals("the fresh tunnel is the one left out",
                     Long.valueOf(1004), id(candidates.get(WANTED)));
    }

    /**
     * <p>The quality order survives inside each group. Continuity ranks the two groups
     * against each other and nothing else, so the mint still picks the best of the
     * already-advertised tunnels and the best of the spares.
     */
    @Test
    public void testQualityOrderSurvivesInsideEachGroup() {
        long now = _ctx.clock().now();
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                // advertised, deliberately offered out of quality order
                tunnel(1002, 3, now + 12 * MINUTE),
                tunnel(1000, 1, now + 10 * MINUTE),
                tunnel(1001, 2, now + 11 * MINUTE),
                // spares, also out of quality order
                tunnel(1005, 6, now + 18 * MINUTE),
                tunnel(1004, 5, now + 14 * MINUTE)));
        Collections.sort(candidates, TunnelPool.QUALITY_COMPARATOR);

        TunnelPool.preferAdvertisedTunnels(candidates, advertised(1000, 1001, 1002));

        assertEquals("advertised tunnels first, freshest of them first",
                     Arrays.asList(1002L, 1001L, 1000L), ids(candidates.subList(0, 3)));
        assertEquals("then the spares, freshest first",
                     Arrays.asList(1005L, 1004L), ids(candidates.subList(3, 5)));
    }

    /**
     * <p>With nothing advertised yet there is nothing to keep, and the mint must fall
     * back to the plain quality order rather than to an arbitrary one. Both the null
     * first mint and a LeaseSet carrying no leases are that case.
     */
    @Test
    public void testNothingAdvertisedLeavesTheQualityOrder() {
        long now = _ctx.clock().now();
        List<TunnelInfo> order = new ArrayList<>(Arrays.asList(
                tunnel(1000, 1, now + 10 * MINUTE),
                tunnel(1001, 2, now + 11 * MINUTE),
                tunnel(1002, 3, now + 12 * MINUTE)));
        Collections.sort(order, TunnelPool.QUALITY_COMPARATOR);

        TunnelPool.preferAdvertisedTunnels(order, null);
        assertEquals("a null cached LeaseSet changes nothing",
                     Arrays.asList(1002L, 1001L, 1000L), ids(order));

        TunnelPool.preferAdvertisedTunnels(order, new LeaseSet());
        assertEquals("an empty cached LeaseSet changes nothing",
                     Arrays.asList(1002L, 1001L, 1000L), ids(order));
    }

    /**
     * <p>An advertised tunnel that is no longer a candidate does not come back, and the
     * fresh tunnel takes its place. This is the half that keeps continuity from freezing
     * the set: the earliest lease date still advances, which is what
     * {@code scheduleRepublish()} and the floodfill's {@code isNewer} test read.
     */
    @Test
    public void testAdvertisedTunnelThatIsGoneLosesItsLease() {
        long now = _ctx.clock().now();
        // 1000 was advertised but has aged out of the candidate list entirely.
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                tunnel(1001, 2, now + 11 * MINUTE),
                tunnel(1002, 3, now + 12 * MINUTE),
                tunnel(1003, 4, now + 13 * MINUTE),
                tunnel(1004, 5, now + 20 * MINUTE)));
        Collections.sort(candidates, TunnelPool.QUALITY_COMPARATOR);

        TunnelPool.preferAdvertisedTunnels(candidates, advertised(1000, 1001, 1002, 1003));

        assertEquals("the three surviving advertised tunnels keep their places",
                     Arrays.asList(1003L, 1002L, 1001L), ids(candidates.subList(0, 3)));
        assertEquals("the fresh tunnel fills the gap the dead one left",
                     Arrays.asList(1004L), ids(candidates.subList(3, 4)));
    }

    /**
     * <p>A candidate with no hop-0 receive tunnel id cannot be matched to a lease, so it
     * ranks with the spares rather than being treated as already advertised.
     */
    @Test
    public void testCandidateWithoutAReceiveIdRanksBehindAdvertised() {
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig anonymous =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool());
        anonymous.setPeer(0, hash(9));
        anonymous.setExpiration(now + 30 * MINUTE);
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                anonymous,
                tunnel(1000, 1, now + 10 * MINUTE)));
        Collections.sort(candidates, TunnelPool.QUALITY_COMPARATOR);
        assertTrue("the anonymous tunnel is the freshest, so it leads the quality order",
                   anonymous == candidates.get(0));

        TunnelPool.preferAdvertisedTunnels(candidates, advertised(1000));

        assertEquals("the advertised tunnel is kept ahead of it",
                     Long.valueOf(1000), id(candidates.get(0)));
    }

    /**
     * <p>A one-candidate list has nothing to reorder, and a two-candidate list where both
     * are advertised is already correct - continuity must not shuffle either.
     */
    @Test
    public void testNothingToReorderIsLeftAlone() {
        long now = _ctx.clock().now();
        List<TunnelInfo> single =
            new ArrayList<>(Arrays.asList(tunnel(1000, 1, now + 10 * MINUTE)));
        TunnelPool.preferAdvertisedTunnels(single, advertised(1000));
        assertEquals("a single candidate is untouched", 1, single.size());
        assertEquals(Long.valueOf(1000), id(single.get(0)));

        List<TunnelInfo> both = new ArrayList<>(Arrays.asList(
                tunnel(1001, 2, now + 11 * MINUTE),
                tunnel(1000, 1, now + 10 * MINUTE)));
        TunnelPool.preferAdvertisedTunnels(both, advertised(1000, 1001));
        assertEquals("two advertised tunnels keep the order they came with",
                     Arrays.asList(1001L, 1000L), ids(both));
    }

    /**
     * <p>A LeaseSet advertising one lease per named tunnel id, gateway hashes chosen so
     * no two leases collide and none of them matches a candidate's own gateway - the
     * identity that matters is the tunnel id.
     *
     * @param tunnelIds hop-0 receive tunnel ids the cached LeaseSet routes replies to
     * @return an unsigned LeaseSet carrying one lease per id, never null
     */
    private static LeaseSet advertised(long... tunnelIds) {
        LeaseSet ls = new LeaseSet();
        long end = _ctx.clock().now() + 9 * MINUTE;
        for (int i = 0; i < tunnelIds.length; i++) {
            Lease lease = new Lease();
            lease.setEndDate(end + i);
            lease.setTunnelId(new TunnelId(tunnelIds[i]));
            lease.setGateway(hash(100 + i));
            ls.addLease(lease);
        }
        assertFalse("a cached LeaseSet with leases assembles at all",
                    ls.getLeaseCount() == 0);
        return ls;
    }

    /**
     * <p>A one-hop inbound tunnel with the given identity and expiry.
     *
     * @param receiveTunnelId hop-0 receive tunnel id, the value a lease carries
     * @param gateway ordinal the gateway hash is built from
     * @param expiration absolute time the tunnel dies, in ms
     * @return a one-hop tunnel config, never null
     */
    private static TunnelInfo tunnel(long receiveTunnelId, int gateway, long expiration) {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool());
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gateway));
        cfg.setExpiration(expiration);
        return cfg;
    }

    /**
     * <p>A pool for the tunnel configs to be built against. Its LeaseSet target is the
     * only load-bearing field here; the manager and the selector are mocks because no
     * build and no selection is ever run through them.
     *
     * @return a pool over the shared context asking for {@link #WANTED} tunnels, never null
     */
    private static TunnelPool pool() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(false);
        settings.setQuantity(WANTED);
        return new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                              mock(TunnelPeerSelector.class));
    }

    /**
     * <p>A gateway hash built from an ordinal, so each tunnel is distinct.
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
        return new Hash(data);
    }

    /**
     * <p>The hop-0 receive tunnel id of a candidate, as a plain long for assertions.
     *
     * @param tunnel the candidate to read
     * @return its hop-0 receive id, or -1 when it has none
     */
    private static Long id(TunnelInfo tunnel) {
        TunnelId id = tunnel.getReceiveTunnelId(0);
        return id == null ? Long.valueOf(-1) : Long.valueOf(id.getTunnelId());
    }

    /**
     * <p>The hop-0 receive ids of a slice of candidates, in list order.
     *
     * @param tunnels the candidates to read, in the order under test
     * @return one entry per tunnel, in the same order, never null
     */
    private static List<Long> ids(List<TunnelInfo> tunnels) {
        List<Long> out = new ArrayList<>(tunnels.size());
        for (TunnelInfo t : tunnels) {out.add(id(t));}
        return out;
    }
}
