package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>How many of our own builds ride on one first hop, the number the first-hop cap
 * exists to bound.
 * <p>
 * The cap of {@link BuildExecutor#MAX_BUILDS_PER_FIRST_HOP} is an anonymity
 * argument - we never let one peer carry more than a couple of our builds at once -
 * and until it was measured the argument was unfalsifiable: nothing on a running
 * router reported the hop spread, so a change that quietly widened the sharing would
 * have looked exactly like the cap holding.
 * <p>
 * These tests pin what the sample means: it counts the build being dispatched, it
 * never double-counts a build already in the building map, and a build the gate
 * dispatches cannot push a hop past the cap.
 *
 * @since 0.9.72+
 */
public class BuildExecutorFirstHopSharingTest {

    /** <p>Runs the helper; it holds no state. */
    public BuildExecutorFirstHopSharingTest() {}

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
     * <p>A config whose outbound build request goes to {@code hop}.
     *
     * @param hop the peer the request is sent to
     * @return a config mock answering what {@link BuildRequestor#getBuildRequestPeer} asks
     */
    private static PooledTunnelCreatorConfig build(Hash hop) {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.isInbound()).thenReturn(false);
        when(cfg.getLength()).thenReturn(3);
        when(cfg.getPeer(1)).thenReturn(hop);
        when(cfg.getPeer(0)).thenReturn(hash(99));
        return cfg;
    }

    /**
     * <p>A lone dispatch reports one build on that hop, not zero. A sample that read
     * 0 would be indistinguishable from "no builds were dispatched", and the whole
     * point of the stat is that every sample is a build that really went out.
     */
    @Test
    public void aLoneDispatchCountsItself() {
        Hash hop = hash(1);
        PooledTunnelCreatorConfig self = build(hop);
        assertEquals(1, BuildExecutor.firstHopSharing(Collections.emptyList(), hop, self));
        assertEquals(1, BuildExecutor.firstHopSharing(Arrays.asList(self), hop, self));
    }

    /**
     * <p>Two builds already in flight to the same hop plus this one is three - the
     * number a reader compares against the cap.
     */
    @Test
    public void inFlightBuildsOnTheSameHopAreCounted() {
        Hash hop = hash(1);
        PooledTunnelCreatorConfig self = build(hop);
        List<PooledTunnelCreatorConfig> inFlight =
            Arrays.asList(build(hop), build(hop), build(hash(2)));
        assertEquals(3, BuildExecutor.firstHopSharing(inFlight, hop, self));
    }

    /**
     * <p>A build already sitting in the building map is not counted twice: the count
     * skips {@code self} and the helper adds exactly one for the build being
     * dispatched.
     */
    @Test
    public void theBuildBeingDispatchedIsCountedOnce() {
        Hash hop = hash(1);
        PooledTunnelCreatorConfig self = build(hop);
        List<PooledTunnelCreatorConfig> inFlight = Arrays.asList(self, build(hop));
        assertEquals(2, BuildExecutor.firstHopSharing(inFlight, hop, self));
    }

    /**
     * <p>A config with no request target, or an empty building map, still yields a
     * count of one rather than zero or a slip - the dispatch happened, and a zero
     * would read as the hop carrying nothing.
     */
    @Test
    public void aMissingHopOrMapStillCountsTheDispatch() {
        PooledTunnelCreatorConfig self = mock(PooledTunnelCreatorConfig.class);
        when(self.isInbound()).thenReturn(false);
        when(self.getLength()).thenReturn(3);
        assertEquals(1, BuildExecutor.firstHopSharing(null, hash(1), self));
        assertEquals(1, BuildExecutor.firstHopSharing(Collections.emptyList(), null, self));
    }

    /**
     * <p>The bound the stat exists to check: for every hop state the gate lets
     * through, the sharing this helper records stays within the cap. A gate change
     * that let a hop carry more would show up here as a failed assertion before it
     * ever reached a running router.
     */
    @Test
    public void aDispatchedBuildNeverPushesAHopPastTheCap() {
        long now = System.currentTimeMillis();
        for (int shared = 0; shared <= BuildExecutor.MAX_BUILDS_PER_FIRST_HOP; shared++) {
            BuildExecutor.FirstHopGate gate =
                BuildExecutor.firstHopGateReason(false, false, shared, 0L, now);
            if (gate != BuildExecutor.FirstHopGate.NONE) {continue;}
            int sharing = shared + 1;
            assertTrue("hop carrying " + shared + " then " + sharing,
                       sharing <= BuildExecutor.MAX_BUILDS_PER_FIRST_HOP);
        }
    }

    /**
     * <p>The cap is the value the stat is read against, so it is pinned here as well:
     * a hop already at the cap is held, and the largest sharing a dispatch can
     * record is the cap itself.
     */
    @Test
    public void theCapIsWhatTheStatIsJudgedAgainst() {
        int cap = BuildExecutor.MAX_BUILDS_PER_FIRST_HOP;
        long now = System.currentTimeMillis();
        assertEquals(BuildExecutor.FirstHopGate.IN_FLIGHT,
                     BuildExecutor.firstHopGateReason(false, false, cap, 0L, now));
        assertEquals(BuildExecutor.FirstHopGate.NONE,
                     BuildExecutor.firstHopGateReason(false, false, cap - 1, 0L, now));
    }
}
