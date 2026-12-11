package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.TunnelId;
import net.i2p.router.TunnelInfo;

/**
 * <p>Lease rotation for floodfill propagation must not cut the lease a live
 * connection is sitting on, and the bound that stops a busy router from
 * postponing propagation forever.
 *
 * @since 0.9.72+
 */
public class TunnelPoolRotationTrafficTest {

    private static final long MINUTE = 60 * 1000L;
    /** <p>Arbitrary positive "now" - the helpers use absolute timestamps, 0 means never. */
    private static final long NOW = 1_000_000_000L;
    private static final long WINDOW = TunnelPool.LEASE_TRAFFIC_WINDOW_MS;

    private static Hash hash(byte b) {
        Hash rv = new Hash(new byte[32]);
        rv.getData()[0] = b;
        return rv;
    }

    /**
     * <p>A tunnel whose only relevant facts are its identity and its last real
     * traffic.
     *
     * @param gw this tunnel's gateway
     * @param id the receive tunnel id the gateway advertises
     * @param lastRealTraffic when it last carried real traffic, 0 for never
     * @return a mock tunnel
     */
    private static TunnelInfo tunnel(Hash gw, long id, long lastRealTraffic) {
        TunnelInfo ti = mock(TunnelInfo.class);
        when(ti.getPeer(0)).thenReturn(gw);
        when(ti.getReceiveTunnelId(0)).thenReturn(new TunnelId(id));
        when(ti.getLastRealTraffic()).thenReturn(lastRealTraffic);
        return ti;
    }

    /** <p>A lease naming a gateway and a receive tunnel id; -1 leaves the id unset. */
    private static Lease lease(Hash gw, long id) {
        Lease rv = new Lease();
        rv.setGateway(gw);
        if (id >= 0) {rv.setTunnelId(new TunnelId(id));}
        rv.setEndDate(NOW + 60 * MINUTE);
        return rv;
    }

    // ---------- the withhold decision ----------

    /** <p>A tunnel carrying traffic inside the window is a live connection - leave it alone. */
    @Test
    public void testLiveTrafficWithholdsRotation() {
        TunnelInfo ti = tunnel(hash((byte) 1), 11, NOW - MINUTE);
        assertTrue(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, 0));
    }

    /** <p>A tunnel that has never carried traffic is idle, and rotation is free. */
    @Test
    public void testNoTrafficEverAllowsRotation() {
        TunnelInfo ti = tunnel(hash((byte) 2), 12, 0);
        assertFalse(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, 0));
    }

    /** <p>Traffic older than the window is a connection that has already gone quiet. */
    @Test
    public void testStaleTrafficAllowsRotation() {
        TunnelInfo ti = tunnel(hash((byte) 3), 13, NOW - WINDOW - MINUTE);
        assertFalse(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, 0));
    }

    /** <p>The window is exclusive: traffic exactly one window old no longer protects the lease. */
    @Test
    public void testWindowBoundary() {
        TunnelInfo justInside = tunnel(hash((byte) 4), 14, NOW - WINDOW + 1);
        TunnelInfo exactly = tunnel(hash((byte) 5), 15, NOW - WINDOW);
        assertTrue(TunnelPool.shouldWithholdRotation(justInside, NOW, WINDOW, 0));
        assertFalse(TunnelPool.shouldWithholdRotation(exactly, NOW, WINDOW, 0));
    }

    /**
     * <p>The bound: a busy router still re-floods its LeaseSet. Propagation is what
     * rotation exists for, so after the cap the traffic loses.
     */
    @Test
    public void testWithholdingIsBounded() {
        TunnelInfo ti = tunnel(hash((byte) 6), 16, NOW - MINUTE);
        int cap = TunnelPool.ROTATION_WITHHOLD_MAX;
        assertTrue(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, cap - 1));
        assertFalse(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, cap));
        assertFalse(TunnelPool.shouldWithholdRotation(ti, NOW, WINDOW, cap + 5));
    }

    /** <p>A lease with no tunnel behind it cannot be carrying anything. */
    @Test
    public void testNoTunnelAllowsRotation() {
        assertFalse(TunnelPool.shouldWithholdRotation(null, NOW, WINDOW, 0));
    }

    // ---------- lease to tunnel matching ----------

    /** <p>The identity of a lease is the (gateway, receive tunnel id) pair. */
    @Test
    public void testMatchesGatewayAndTunnelId() {
        Hash gw = hash((byte) 7);
        List<TunnelInfo> tunnels = Arrays.asList(tunnel(hash((byte) 8), 21, 0), tunnel(gw, 22, 0));
        assertSame(tunnels.get(1), TunnelPool.tunnelForLease(tunnels, lease(gw, 22)));
    }

    /** <p>The same gateway with a different tunnel id is a different tunnel. */
    @Test
    public void testDifferentTunnelIdDoesNotMatch() {
        Hash gw = hash((byte) 9);
        List<TunnelInfo> tunnels = Collections.singletonList(tunnel(gw, 23, 0));
        assertNull(TunnelPool.tunnelForLease(tunnels, lease(gw, 24)));
    }

    /** <p>A lease the pool does not hold has no tunnel, and nothing is protected. */
    @Test
    public void testUnknownGatewayDoesNotMatch() {
        List<TunnelInfo> tunnels = Collections.singletonList(tunnel(hash((byte) 10), 25, 0));
        assertNull(TunnelPool.tunnelForLease(tunnels, lease(hash((byte) 11), 25)));
    }

    /** <p>Degenerate inputs match nothing rather than throwing. */
    @Test
    public void testDegenerateMatching() {
        List<TunnelInfo> tunnels = Collections.singletonList(tunnel(hash((byte) 12), 26, 0));
        assertNull(TunnelPool.tunnelForLease(null, lease(hash((byte) 12), 26)));
        assertNull(TunnelPool.tunnelForLease(tunnels, null));
        assertNull(TunnelPool.tunnelForLease(tunnels, lease(null, 26)));
        assertNull(TunnelPool.tunnelForLease(tunnels, lease(hash((byte) 12), -1)));
    }

    /** <p>The boolean view of the same match stays consistent with the lookup. */
    @Test
    public void testHoldsTunnelForAgreesWithLookup() {
        Hash gw = hash((byte) 13);
        List<TunnelInfo> tunnels = Collections.singletonList(tunnel(gw, 27, 0));
        assertTrue(TunnelPool.holdsTunnelFor(tunnels, lease(gw, 27)));
        assertFalse(TunnelPool.holdsTunnelFor(tunnels, lease(gw, 28)));
    }
}
