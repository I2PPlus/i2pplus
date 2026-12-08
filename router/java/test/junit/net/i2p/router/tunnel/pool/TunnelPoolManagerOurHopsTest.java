package net.i2p.router.tunnel.pool;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;

import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the hop set behind {@link TunnelPoolManager#isOurTunnelHop} - the
 * guard that stops a dropped build request from agreeing to an idle disconnect from a
 * peer that carries one of our own tunnels.
 */
public class TunnelPoolManagerOurHopsTest {

    private static final long TTL = TunnelPoolManager.OUR_HOPS_CACHE_MS;

    private static Hash hash(char c) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) c);
        return new Hash(b);
    }

    private static TunnelInfo tunnel(Hash... hops) {
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getLength()).thenReturn(hops.length);
        for (int i = 0; i < hops.length; i++) {
            when(t.getPeer(i)).thenReturn(hops[i]);
        }
        return t;
    }

    @Test
    public void testFreshSetIsNotRebuilt() {
        assertFalse(TunnelPoolManager.shouldRebuildHops(10_000L, 10_000L + TTL - 1, TTL));
    }

    @Test
    public void testAgedSetIsRebuilt() {
        assertTrue(TunnelPoolManager.shouldRebuildHops(10_000L, 10_000L + TTL, TTL));
    }

    /**
     * The router adjusts its clock while it runs. A comparison that only measures
     * elapsed time would keep a stale set in use until the clock caught back up, so a
     * backwards step must rebuild as readily as a forwards one.
     */
    @Test
    public void testClockBackwardsRebuilds() {
        assertTrue(TunnelPoolManager.shouldRebuildHops(60_000L, 50_000L, TTL));
    }

    @Test
    public void testEveryHopIsCollected() {
        Hash a = hash('a');
        Hash b = hash('b');
        Hash c = hash('c');
        Set<Hash> out = new HashSet<>();
        TunnelPoolManager.addTunnelHops(out, Collections.singletonList(tunnel(a, b, c)));
        assertEquals(3, out.size());
        assertTrue(out.contains(a));
        // the far end of the tunnel matters as much as the hop next to us - the
        // transport closes a session to any peer and the tunnel dies either way
        assertTrue(out.contains(c));
    }

    @Test
    public void testNullHopsAreSkipped() {
        Hash a = hash('a');
        Set<Hash> out = new HashSet<>();
        TunnelPoolManager.addTunnelHops(out, Collections.singletonList(tunnel(a, null)));
        assertEquals(Collections.singleton(a), out);
    }

    @Test
    public void testEmptyTunnelListLeavesSetUntouched() {
        Hash a = hash('a');
        Set<Hash> out = new HashSet<>();
        out.add(a);
        TunnelPoolManager.addTunnelHops(out, Collections.<TunnelInfo> emptyList());
        assertEquals(Collections.singleton(a), out);
    }

    /**
     * A peer shared by two pools is one peer: the set, not a list, is what makes the
     * containment test O(1) on a path that runs for every dropped build request.
     */
    @Test
    public void testSharedHopIsRecordedOnce() {
        Hash shared = hash('s');
        List<TunnelInfo> tunnels = Arrays.asList(tunnel(shared, hash('x')),
                                                 tunnel(shared, hash('y')));
        Set<Hash> out = new HashSet<>();
        TunnelPoolManager.addTunnelHops(out, tunnels);
        assertEquals(3, out.size());
        assertTrue(out.contains(shared));
    }
}
