package net.i2p.router.tunnel.pool;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.i2p.data.Hash;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.stat.StatManager;

import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>Unit tests for the hop set behind {@link TunnelPoolManager#isOurTunnelHop} - the
 * guard that stops a dropped build request from agreeing to an idle disconnect from a
 * peer that carries one of our own tunnels.
 */
public class TunnelPoolManagerOurHopsTest {

    private static final long TTL = TunnelPoolManager.OUR_HOPS_CACHE_MS;

    /** <p>The counter naming a forced disconnect the guard withheld. */
    private static final String HELD = TunnelPoolManager.STAT_FORCE_DISCONNECT_HELD;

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
     * <p>The router adjusts its clock while it runs. A comparison that only measures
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
     * <p>A peer shared by two pools is one peer: the set, not a list, is what makes the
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

    // ---- the guard on the forced side of the same decision ----

    /**
     * <p>A throttler that has just banned or throttled a peer follows its decision by
     * offering up the session. The decision does not need the session gone - the ban,
     * the throttle and the offence tally all stand without it - and if that peer
     * carries one of our tunnels, the session is the tunnel. Measured over 92 min,
     * 260 tunnels sat excluded from their pool's health counts because this router had
     * closed the session to the local hop, against 90 where the peer was gone; the
     * 177 "Banning OUG Router … Older than 0.9.69 and low share" rows were dropping
     * sessions with no guard at all.
     */
    @Test
    public void testForcedDisconnectIsHeldForOurHop() {
        Hash hop = hash('h');
        RouterContext ctx = context(hop, true);
        CommSystemFacade comms = ctx.commSystem();
        TunnelPoolManager.forceDisconnectUnlessOurHop(ctx, hop, "Transit request burst");
        verify(comms, never()).forceDisconnect(any(Hash.class), anyString());
        verify(ctx.statManager()).addRateData(HELD, 1);
    }

    /** <p>A peer carrying none of our tunnels is dropped, reason and all. */
    @Test
    public void testForcedDisconnectProceedsForOtherPeers() {
        Hash other = hash('o');
        RouterContext ctx = context(other, false);
        TunnelPoolManager.forceDisconnectUnlessOurHop(ctx, other, "Old version (0.9.40)");
        verify(ctx.commSystem()).forceDisconnect(other, "Old version (0.9.40)");
        verify(ctx.statManager(), never())
                .addRateData(eq(HELD), anyLong());
    }

    /** <p>No peer means no action of any kind - not a drop, and not a held count. */
    @Test
    public void testNullPeerDoesNothing() {
        RouterContext ctx = context(hash('h'), true);
        TunnelPoolManager.forceDisconnectUnlessOurHop(ctx, null, "Old version");
        verify(ctx.commSystem(), never()).forceDisconnect(any(Hash.class), anyString());
        verify(ctx.statManager(), never())
                .addRateData(eq(HELD), anyLong());
    }

    /**
     * <p>A context whose tunnel manager is not the pool manager cannot answer the hop
     * question, and guessing "not our hop" there would drop the session on no
     * evidence - so it falls through to the ordinary disconnect rather than counting
     * a hold it never made.
     */
    @Test
    public void testNoPoolManagerFallsThroughToTheDrop() {
        Hash peer = hash('p');
        RouterContext ctx = mock(RouterContext.class);
        StatManager stats = mock(StatManager.class);
        when(ctx.statManager()).thenReturn(stats);
        when(ctx.tunnelManager()).thenReturn(mock(TunnelManagerFacade.class));
        when(ctx.commSystem()).thenReturn(mock(CommSystemFacade.class));
        String reason = "Transit request throttle";
        TunnelPoolManager.forceDisconnectUnlessOurHop(ctx, peer, reason);
        verify(ctx.commSystem()).forceDisconnect(peer, reason);
        verify(stats, never()).addRateData(eq(HELD),
                                           anyLong());
    }

    /**
     * <p>The counter is registered. An unregistered name is dropped in silence by
     * {@link net.i2p.stat.StatManager#addRateData(String, long)}, which is how a
     * guard that fired thousands of times can still report nothing.
     */
    @Test
    public void testTheHeldCounterIsRegistered() {
        StatManager stats = mock(StatManager.class);
        BuildHandler.registerStats(stats);
        verify(stats).createRequiredRateStat(eq(HELD),
                                             anyString(), anyString(), any(long[].class));
    }

    /** <p>The counter's name is the one the tuning page and the log rows quote. */
    @Test
    public void testTheHeldCounterName() {
        assertEquals("tunnel.buildForceDisconnectHeld", HELD);
    }

    /**
     * <p>A context wired to a pool manager that answers the hop question one way.
     *
     * @param peer the peer whose hop status is being fixed
     * @param isHop true when that peer should count as one of our tunnel hops
     * @return the context, whose {@code commSystem()} is a mock to verify against
     */
    private static RouterContext context(Hash peer, boolean isHop) {
        RouterContext ctx = mock(RouterContext.class);
        TunnelPoolManager pools = mock(TunnelPoolManager.class);
        when(pools.isOurTunnelHop(peer)).thenReturn(isHop);
        when(ctx.tunnelManager()).thenReturn(pools);
        when(ctx.statManager()).thenReturn(mock(StatManager.class));
        when(ctx.commSystem()).thenReturn(mock(CommSystemFacade.class));
        return ctx;
    }
}
