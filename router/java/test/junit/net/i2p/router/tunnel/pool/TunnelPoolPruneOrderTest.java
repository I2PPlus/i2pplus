package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests which spare tunnel a pool throws away
 * ({@link TunnelPool#SLOWEST_FIRST_COMPARATOR}).
 *
 * <p>The excess being pruned is capacity the pool does not need, so the choice among it
 * is free, and the old order - soonest expiry first - spent that choice at random: it
 * discarded a 600ms spare while keeping a 3s one because of when each happened to be
 * built. Round trip is the divisor on throughput, so keeping the faster spares is the
 * only ordering that buys anything.
 *
 * @since 0.9.72+
 */
public class TunnelPoolPruneOrderTest {

    /** <p>Context for the configs, which need one to be constructed. */
    private static RouterContext _ctx;

    /** <p>A fast spare, in ms. */
    private static final int FAST_MS = 600;

    /** <p>A slow spare, in ms - the one the pass should take. */
    private static final int SLOW_MS = 3000;

    /**
     * <p>Builds the context once; the comparator itself reads no router state.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>Builds a spare with a settled latency and a fixed expiry.
     *
     * @param latencyMs latency to record, negative for never tested
     * @param expiresAt expiry in ms since the epoch
     * @return a pooled config usable as a prune candidate
     */
    private static PooledTunnelCreatorConfig spare(int latencyMs, long expiresAt) {
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        TunnelPool pool = new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                                         mock(TunnelPeerSelector.class));
        PooledTunnelCreatorConfig cfg = new PooledTunnelCreatorConfig(_ctx, 3, false, null, pool);
        if (latencyMs >= 0) {
            cfg.addLatencySample(latencyMs);
            cfg.addLatencySample(latencyMs);
            cfg.addLatencySample(latencyMs);
        }
        cfg.setExpiration(expiresAt);
        return cfg;
    }

    /**
     * <p>The measured case: a 600ms spare that expires later and a 3s spare that
     * expires sooner. The slow one goes, whatever its expiry.
     */
    @Test
    public void theSlowestSpareIsPrunedFirst() {
        PooledTunnelCreatorConfig fast = spare(FAST_MS, 9_000_000L);
        PooledTunnelCreatorConfig slow = spare(SLOW_MS, 8_000_000L);
        List<TunnelInfo> order = order(Arrays.asList(slow, fast));
        assertEquals(slow, order.get(0));
        assertEquals(fast, order.get(1));
    }

    /**
     * <p>An untested spare is kept ahead of a measured-slow one: it is a fresh build
     * whose path has not been measured yet, and discarding it spends a build to learn
     * nothing.
     */
    @Test
    public void anUntestedSpareIsKeptAheadOfASlowOne() {
        PooledTunnelCreatorConfig untested = spare(-1, 9_000_000L);
        PooledTunnelCreatorConfig slow = spare(SLOW_MS, 8_000_000L);
        List<TunnelInfo> order = order(Arrays.asList(untested, slow));
        assertEquals(slow, order.get(0));
        assertEquals(untested, order.get(1));
    }

    /**
     * <p>Equal latencies, and the case where neither has been tested, fall back to the
     * order the pass has always used: soonest expiry first.
     */
    @Test
    public void tiesFallBackToSoonestExpiry() {
        PooledTunnelCreatorConfig later = spare(FAST_MS, 9_000_000L);
        PooledTunnelCreatorConfig sooner = spare(FAST_MS, 8_000_000L);
        List<TunnelInfo> order = order(Arrays.asList(later, sooner));
        assertEquals(sooner, order.get(0));

        PooledTunnelCreatorConfig untestedLater = spare(-1, 9_000_000L);
        PooledTunnelCreatorConfig untestedSooner = spare(-1, 8_000_000L);
        order = order(Arrays.asList(untestedLater, untestedSooner));
        assertEquals(untestedSooner, order.get(0));
    }

    /**
     * <p>The order is a total order over the candidates: slower first, untested last,
     * and expiry breaking ties.
     */
    @Test
    public void theOrderIsSlowerFirstUntestedLast() {
        PooledTunnelCreatorConfig fast = spare(FAST_MS, 1L);
        PooledTunnelCreatorConfig medium = spare(1500, 2L);
        PooledTunnelCreatorConfig slow = spare(SLOW_MS, 3L);
        PooledTunnelCreatorConfig untested = spare(-1, 4L);
        List<TunnelInfo> order =
            order(new ArrayList<>(Arrays.asList(fast, untested, slow, medium)));
        assertEquals(Arrays.<TunnelInfo>asList(slow, medium, fast, untested), order);
        assertTrue(TunnelPool.SLOWEST_FIRST_COMPARATOR.compare(fast, fast) == 0);
    }

    /**
     * <p>Sorts a list with the comparator under test.
     *
     * @param candidates the candidates in an arbitrary order
     * @return the prune order the pass would visit them in
     */
    private static List<TunnelInfo> order(List<TunnelInfo> candidates) {
        List<TunnelInfo> copy = new ArrayList<>(candidates);
        copy.sort(TunnelPool.SLOWEST_FIRST_COMPARATOR);
        return copy;
    }
}
