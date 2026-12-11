package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.tunnel.TunnelCreatorConfig;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>What counts as a live data path, and what that protects from a prune.
 * <p>Every prune path asks the same question about a tunnel: is it something the
 * destination is using right now? A tunnel that built GOOD and has moved data
 * keeps working for the rest of its lease, and a lease is ten minutes, so the
 * tunnels a sweep early-expires during a transfer are not spare capacity - they
 * are the path, and the replacement has to be built and tested before the stream
 * can use it. These tests pin the decision that keeps a busy or advertised
 * tunnel in the pool, and the narrow set of conditions that release it.
 *
 * @since 0.9.72+
 */
public class TunnelPoolActiveUseTest {

    /** <p>Minute, for lease and grace arithmetic. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>Shared router context, from {@link RouterTestHelper}. */
    private static RouterContext _ctx;

    /**
     * <p>Declares the no-arg constructor the class would otherwise inherit, so
     * the test class itself is documented.
     *
     * @since 0.9.72+
     */
    public TunnelPoolActiveUseTest() {
    }

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A client inbound pool - a server pool, so it advertises a LeaseSet.
     *
     * @param quantity the LeaseSet target, i.e. the pool's configured quantity
     * @return a pool over the shared context
     */
    private static TunnelPool pool(int quantity) {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(quantity);
        return new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                              mock(TunnelPeerSelector.class));
    }

    /**
     * <p>A one-hop inbound tunnel with a distinct lease identity, promoted to GOOD
     * and holding {@code remaining} ms of life.
     *
     * @param pool the pool the fixture belongs to, carried by the config
     * @param receiveTunnelId the receive tunnel id of the single hop, the value a
     *                        lease carries
     * @param gatewayOrdinal the ordinal its gateway hash is built from
     * @param remaining life left before the tunnel expires, in ms
     * @return a GOOD one-hop inbound config
     */
    private static PooledTunnelCreatorConfig tunnel(TunnelPool pool, long receiveTunnelId,
                                                    int gatewayOrdinal, long remaining) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool);
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gatewayOrdinal));
        cfg.setExpiration(_ctx.clock().now() + remaining);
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
     * <p>A published LeaseSet holding one lease per tunnel, in the order given.
     *
     * @param tunnels the tunnels the leases name
     * @return a LeaseSet carrying exactly those leases, never null
     */
    private static LeaseSet leaseSetOf(TunnelInfo... tunnels) {
        LeaseSet ls = new LeaseSet();
        for (TunnelInfo tunnel : tunnels) {
            Lease lease = new Lease();
            lease.setGateway(tunnel.getPeer(0));
            lease.setTunnelId(tunnel.getReceiveTunnelId(0));
            lease.setEndDate(tunnel.getExpiration());
            ls.addLease(lease);
        }
        return ls;
    }

    /**
     * <p>A tunnel whose local transport session was seen gone at the given time.
     *
     * @param cfg the fixture tunnel to stamp, modified in place
     * @param missingSince wall-clock time the session was first seen missing, in ms
     * @return the same config, stamped
     */
    private static PooledTunnelCreatorConfig sessionGoneSince(PooledTunnelCreatorConfig cfg,
                                                              long missingSince) {
        cfg.setLocalHopMissingSince(missingSince);
        return cfg;
    }

    /**
     * <p>A tunnel demoted to the given test status, the way the test cycle does it.
     *
     * @param cfg the fixture tunnel to demote, modified in place
     * @param status the status to record
     * @return the same config, at that status
     */
    private static PooledTunnelCreatorConfig status(PooledTunnelCreatorConfig cfg,
                                                    TunnelTestStatus status) {
        try {
            Field f = TunnelCreatorConfig.class.getDeclaredField("_testStatus");
            f.setAccessible(true);
            f.set(cfg, status);
        } catch (Exception e) {
            throw new IllegalStateException("cannot set test status", e);
        }
        return cfg;
    }

    /**
     * <p>A list of tunnels, for the candidate calls.
     *
     * @param tunnels the tunnels to list
     * @return a mutable list of those tunnels
     */
    private static List<TunnelInfo> list(TunnelInfo... tunnels) {
        List<TunnelInfo> rv = new ArrayList<>();
        for (TunnelInfo t : tunnels) {
            rv.add(t);
        }
        return rv;
    }

    // ---- what counts as carrying traffic ----

    /** <p>A byte received inside the window is a live path. */
    @Test
    public void bytesWithinTheWindowCountAsTraffic() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, 9 * MINUTE);
        cfg.recordRealTraffic();
        assertTrue("a tunnel that just carried bytes is a live path",
                   TunnelPool.carriesTraffic(cfg, 0, _ctx.clock().now()));
    }

    /**
     * <p>The same tunnel, read one window later, is not. This is the whole point of
     * the window: the protection is for a transfer, not forever.
     */
    @Test
    public void bytesOlderThanTheWindowDoNot() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, 9 * MINUTE);
        cfg.recordRealTraffic();
        long later = _ctx.clock().now() + TunnelPool.TRAFFIC_HOLD_MS + 1000;
        assertFalse("the hold expires with the traffic",
                    TunnelPool.carriesTraffic(cfg, 0, later));
    }

    /**
     * <p>A download stamps the inbound half with every block and leaves the
     * outbound half's own stamp stale, because the client sends little. The
     * pair's newest stamp still speaks for an outbound tunnel that has itself
     * carried bytes - killing it closes the reply leg under the stream.
     */
    @Test
    public void thePairedDirectionSpeaksForATunnelThatHasCarriedBytes() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, 9 * MINUTE);
        cfg.incrementVerifiedBytesTransferred(4096);
        long pair = _ctx.clock().now();
        assertTrue("the pair is moving data through this tunnel",
                   TunnelPool.carriesTraffic(cfg, pair, pair));
    }

    /**
     * <p>The pair's traffic does not speak for a tunnel that has never carried
     * anything itself, so a fresh unused tunnel stays prunable while the pool
     * is busy.
     */
    @Test
    public void thePairedDirectionSpeaksForNothingOnATunnelNeverUsed() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, 9 * MINUTE);
        long pair = _ctx.clock().now();
        assertFalse("a tunnel with no bytes of its own is not a live path",
                    TunnelPool.carriesTraffic(cfg, pair, pair));
    }

    // ---- what counts as advertised ----

    /** <p>A lease naming this tunnel's gateway and receive id advertises it. */
    @Test
    public void aLeaseWePublishedNamesThisTunnel() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 0x1234L, 7, 9 * MINUTE);
        assertTrue(TunnelPool.isAdvertisedLease(cfg, leaseSetOf(cfg)));
    }

    /**
     * <p>The same receive id behind a different gateway is a different tunnel, so
     * the other lease does not protect it.
     */
    @Test
    public void aDifferentGatewayIsNotThisTunnel() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = pool(3);
        PooledTunnelCreatorConfig cfg = tunnel(pool, 0x1234L, 7, 9 * MINUTE);
        PooledTunnelCreatorConfig other = tunnel(pool, 0x1234L, 8, 9 * MINUTE);
        assertFalse(TunnelPool.isAdvertisedLease(cfg, leaseSetOf(other)));
    }

    /** <p>A pool that publishes nothing advertises nothing. */
    @Test
    public void noPublishedLeaseSetAdvertisesNothing() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 0x1234L, 7, 9 * MINUTE);
        assertFalse(TunnelPool.isAdvertisedLease(cfg, null));
    }

    // ---- when a busy tunnel is still out of service ----

    /** <p>A failed config cannot serve the destination whatever its counters say. */
    @Test
    public void aFailedTunnelIsOutOfService() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = status(tunnel(pool(3), 1, 1, 9 * MINUTE),
                                               TunnelTestStatus.FAILED);
        cfg.recordRealTraffic();
        assertTrue(TunnelPool.trulyDead(cfg, _ctx.clock().now()));
    }

    /** <p>A lease that has run out is over, however recently it carried bytes. */
    @Test
    public void aLeaseThatHasRunOutIsOutOfService() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, -1000);
        cfg.recordRealTraffic();
        assertTrue(TunnelPool.trulyDead(cfg, now));
    }

    /**
     * <p>With no session at the local hop, nothing can arrive through this lease,
     * so it is out of service once the health grace has passed - the same grace
     * the pool's own health counts use.
     */
    @Test
    public void aLostSessionIsOutOfServicePastTheGrace() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig cfg =
            sessionGoneSince(tunnel(pool(3), 1, 1, 9 * MINUTE),
                             now - TunnelPool.LOST_SESSION_GRACE_MS - 1000);
        cfg.recordRealTraffic();
        assertTrue(TunnelPool.trulyDead(cfg, now));
    }

    /** <p>Inside the grace a flapped session is not evidence, and the tunnel lives. */
    @Test
    public void aSessionInsideTheGraceIsNotOutOfService() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig cfg =
            sessionGoneSince(tunnel(pool(3), 1, 1, 9 * MINUTE),
                             now - TunnelPool.LOST_SESSION_GRACE_MS / 2);
        assertFalse(TunnelPool.trulyDead(cfg, now));
    }

    /** <p>A GOOD tunnel with a live lease and its session is worth protecting. */
    @Test
    public void aLiveGoodTunnelIsNotOutOfService() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = tunnel(pool(3), 1, 1, 9 * MINUTE);
        assertFalse(TunnelPool.trulyDead(cfg, _ctx.clock().now()));
    }

    /**
     * <p>Slow is not dead: a tunnel the tests have marked TOO_SLOW that is still
     * moving megabytes is delivering, and delivering is the proof that matters
     * mid-transfer.
     */
    @Test
    public void aSlowTunnelThatDeliversIsNotOutOfService() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = status(tunnel(pool(3), 1, 1, 9 * MINUTE),
                                               TunnelTestStatus.TOO_SLOW);
        cfg.recordRealTraffic();
        assertFalse(TunnelPool.trulyDead(cfg, _ctx.clock().now()));
    }

    // ---- the lease surge's candidates, under the same rule ----

    /**
     * <p>The surge wants fresher leases. A tunnel past the lease floor that is
     * carrying a transfer is still not its to take - the case a 190 MB download
     * hits, where the sweep traded a live path for a lease that could not be
     * advertised for another three minutes.
     */
    @Test
    public void aBusyTunnelPastTheLeaseFloorIsNotSacrificed() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig busy = tunnel(pool(3), 0x11L, 1, 30 * 1000L);
        busy.recordRealTraffic();
        assertTrue("a lease surge may not cut a live data path",
                   TunnelPool.leaseSurgeCandidates(list(busy), new ArrayList<>(), null, 0,
                                                   _ctx.clock().now()).isEmpty());
    }

    /**
     * <p>A tunnel the network is still sending this destination's traffic to stays,
     * even with its lease below the mint floor: dropping it strands every peer
     * holding that lease until the next publish lands.
     */
    @Test
    public void anAdvertisedTunnelPastTheLeaseFloorIsNotSacrificed() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = pool(3);
        PooledTunnelCreatorConfig advertised = tunnel(pool, 0x22L, 2, 30 * 1000L);
        assertTrue("an advertised lease is not spare capacity",
                   TunnelPool.leaseSurgeCandidates(list(advertised), new ArrayList<>(),
                                                   leaseSetOf(advertised), 0,
                                                   _ctx.clock().now()).isEmpty());
    }

    /**
     * <p>An advertised lease whose local hop has no session delivers nothing, so
     * the surge does take it - the only thing keeping it in the pool was the
     * advertisement, and the advertisement is a lie.
     */
    @Test
    public void anAdvertisedTunnelWithNoSessionIsStillGivenUp() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        TunnelPool pool = pool(3);
        PooledTunnelCreatorConfig dead =
            sessionGoneSince(tunnel(pool, 0x33L, 3, 30 * 1000L),
                             now - TunnelPool.LOST_SESSION_GRACE_MS - 1000);
        List<TunnelInfo> prunable =
            TunnelPool.leaseSurgeCandidates(list(dead), new ArrayList<>(),
                                            leaseSetOf(dead), 0, now);
        assertEquals(1, prunable.size());
        assertEquals(dead, prunable.get(0));
    }

    /**
     * <p>The control: an idle tunnel past the floor, advertised by nobody, is still
     * given up. The rule protects what is in use, not every old tunnel.
     */
    @Test
    public void anIdleUnadvertisedTunnelIsStillGivenUp() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig idle = tunnel(pool(3), 0x44L, 4, 30 * 1000L);
        List<TunnelInfo> prunable =
            TunnelPool.leaseSurgeCandidates(list(idle), new ArrayList<>(), null, 0, now);
        assertEquals(1, prunable.size());
        assertEquals(idle, prunable.get(0));
    }
}
