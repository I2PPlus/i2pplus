package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The first hops a new selection is told to avoid, before it wastes a build on
 * one the dispatch guard would have held back.
 * <p>
 * The guard and the seed must agree: a hop the seed leaves out is a hop the
 * router pays a full selection for and then re-rolls, and the run measured on
 * 2026-12-03 re-selected 42,521 times against 17,922 build outcomes. These tests
 * pin that the seed reads the same hop the guard reads, holds the hop for the
 * same window the guard holds it, and never invents a hop the guard would let
 * through.
 *
 * @since 0.9.72+
 */
public class BuildExecutorBusyFirstHopSeedTest {

    /** <p>A stamp far enough back that no window of any size holds it. */
    private static final long OLD = 1_000_000L;

    /** <p>The instant the seed is asked about. */
    private static final long NOW = 10_000_000L;

    /** <p>Runs the collector; it holds no state. */
    public BuildExecutorBusyFirstHopSeedTest() {}

    /**
     * <p>A distinct hash built from an index, so a test can name the peer it means.
     *
     * @param b the byte every element of the digest is set to
     * @return a 32-byte hash of {@code b}
     */
    private static Hash hash(int b) {
        byte[] data = new byte[32];
        Arrays.fill(data, (byte) b);
        return new Hash(data);
    }

    /**
     * <p>A config whose build request goes to {@code hop}.
     *
     * @param hop the peer the request is sent to
     * @param inbound whether the tunnel is inbound, which decides the slot the
     *                request target sits in
     * @return a config mock answering what {@link BuildRequestor#getBuildRequestPeer} asks
     */
    private static PooledTunnelCreatorConfig build(Hash hop, boolean inbound) {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.isInbound()).thenReturn(inbound);
        when(cfg.getLength()).thenReturn(3);
        when(cfg.getPeer(inbound ? 0 : 1)).thenReturn(hop);
        when(cfg.getPeer(inbound ? 1 : 0)).thenReturn(hash(99));
        return cfg;
    }

    /**
     * <p>An outbound build's request goes to config slot 1, not slot 0 - the seed
     * must collect the peer the request actually reaches, or it excludes the
     * wrong hop and the guard still fires.
     */
    @Test
    public void outboundBuildContributesItsRequestTarget() {
        Hash target = hash(1);
        Hash gateway = hash(99);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, Collections.singletonList(build(target, false)),
                                           null, NOW);
        assertEquals(Collections.singleton(target), into);
        assertFalse("collected the wrong slot", into.contains(gateway));
    }

    /** <p>An inbound build is dispatched to slot 0, the inbound gateway. */
    @Test
    public void inboundBuildContributesItsGateway() {
        Hash gateway = hash(2);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, Collections.singletonList(build(gateway, true)),
                                           null, NOW);
        assertEquals(Collections.singleton(gateway), into);
    }

    /**
     * <p>A zero-hop tunnel has no request target, so it must not put anything in
     * the exclusion set - excluding our own hash would make every inbound
     * selection retry for nothing.
     */
    @Test
    public void zeroHopBuildExcludesNobody() {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.isInbound()).thenReturn(false);
        when(cfg.getLength()).thenReturn(1);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, Collections.singletonList(cfg), null, NOW);
        assertTrue(into.isEmpty());
    }

    /** <p>A hop asked inside the spacing window is held; one asked earlier is not. */
    @Test
    public void recentlyAskedHopIsHeldAndAnOlderOneIsNot() {
        Map<Hash, Long> last = new HashMap<>(4);
        last.put(hash(3), NOW - 1);
        last.put(hash(4), NOW - BuildExecutor.MIN_BUILD_SPACING_MS - 1);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertTrue("a hop asked 1ms ago is free", into.contains(hash(3)));
        assertFalse("a hop past the window is free", into.contains(hash(4)));
    }

    /**
     * <p>The seed and the guard must agree at the boundary, or the seed excludes a
     * hop the guard would dispatch and the selection is narrowed for nothing.
     */
    @Test
    public void seedHoldsExactlyWhatTheGuardHolds() {
        for (long ago = 0; ago <= BuildExecutor.MIN_BUILD_SPACING_MS + 500; ago += 250) {
            Map<Hash, Long> last = new HashMap<>(2);
            last.put(hash(5), NOW - ago);
            Set<Hash> into = new HashSet<>(2);
            BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
            boolean held = BuildExecutor.staggerHoldMs(NOW - ago, NOW,
                                                       BuildExecutor.MIN_BUILD_SPACING_MS) > 0;
            assertEquals("disagreement at " + ago + "ms ago", held, into.contains(hash(5)));
        }
    }

    /**
     * <p>A stamp ahead of now is a clock that stepped backwards. The guard holds
     * that hop for the whole window rather than for the window plus the skew, and
     * the seed has to hold it too or the two disagree for the life of the entry.
     */
    @Test
    public void clockSkewForwardStillHoldsTheHop() {
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(hash(6), NOW + 60_000L);
        Set<Hash> into = new HashSet<>(2);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertTrue(into.contains(hash(6)));
    }

    /** <p>A peer that was never dispatched to (stamp 0) is free. */
    @Test
    public void neverDispatchedIsFree() {
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(hash(7), 0L);
        Set<Hash> into = new HashSet<>(2);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertTrue(into.isEmpty());
    }

    /**
     * <p>The seed adds to the caller's batch set rather than replacing it: the hops
     * already chosen by builds configured earlier in the same pass stay excluded.
     */
    @Test
    public void seedAddsToWhatTheBatchAlreadyHolds() {
        Set<Hash> into = new HashSet<>(4);
        into.add(hash(8));
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(hash(9), NOW - 10);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertEquals(new HashSet<>(Arrays.asList(hash(8), hash(9))), into);
    }

    /** <p>A hop both in flight and recently asked is one exclusion, not two. */
    @Test
    public void sameHopFromBothSourcesIsOneExclusion() {
        Hash shared = hash(10);
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(shared, NOW - 10);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, Collections.singletonList(build(shared, false)),
                                           last, NOW);
        assertEquals(1, into.size());
    }

    /** <p>Missing inputs are the normal case for a router with nothing building. */
    @Test
    public void nothingBuildingExcludesNobody() {
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, null, null, NOW);
        BuildExecutor.collectBusyFirstHops(into, Collections.<PooledTunnelCreatorConfig>emptyList(),
                                           new HashMap<Hash, Long>(), NOW);
        assertTrue(into.isEmpty());
    }

    /**
     * <p>A stale stamp left in the map by a prune that has not run yet must not park
     * a hop forever: the window is what bounds it, not the map's lifetime.
     */
    @Test
    public void staleMapEntryDoesNotParkTheHop() {
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(hash(11), OLD);
        Set<Hash> into = new HashSet<>(2);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertTrue(into.isEmpty());
    }

    /**
     * <p>The window the seed uses is the guard's own constant, so a Tuner or source
     * change to the spacing moves both at once.
     */
    @Test
    public void seedUsesTheGuardWindow() {
        Map<Hash, Long> last = new HashMap<>(2);
        last.put(hash(12), NOW - BuildExecutor.MIN_BUILD_SPACING_MS / 2);
        Set<Hash> into = new HashSet<>(2);
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertTrue(into.contains(hash(12)));
        // and one window and a half old is not held
        last.put(hash(12), NOW - BuildExecutor.MIN_BUILD_SPACING_MS * 3 / 2);
        into.clear();
        BuildExecutor.collectBusyFirstHops(into, null, last, NOW);
        assertFalse(into.contains(hash(12)));
    }

    /**
     * <p>A hop carrying two in-flight builds is excluded once, and a hop carrying
     * none of the sampled builds is not excluded at all.
     */
    @Test
    public void sharedHopIsExcludedOnceAndUnusedHopNotAtAll() {
        Hash shared = hash(13);
        Hash other = hash(14);
        Set<Hash> into = new HashSet<>(4);
        BuildExecutor.collectBusyFirstHops(into, Arrays.asList(build(shared, false),
                                                               build(shared, false),
                                                               build(other, false)),
                                           null, NOW);
        assertEquals(new HashSet<>(Arrays.asList(shared, other)), into);
        assertFalse(into.contains(hash(15)));
    }

    /**
     * <p>The collector reads the request target and nothing else: a build whose hop
     * config is missing still excludes the peer it was sent to, and no hop config
     * is consulted on the way.
     */
    @Test
    public void hopConfigIsNotConsulted() {
        PooledTunnelCreatorConfig cfg = build(hash(16), false);
        Set<Hash> into = new HashSet<>(2);
        BuildExecutor.collectBusyFirstHops(into, Collections.singletonList(cfg), null, NOW);
        assertTrue(into.contains(hash(16)));
        verify(cfg, never()).getConfig(anyInt());
    }
}
