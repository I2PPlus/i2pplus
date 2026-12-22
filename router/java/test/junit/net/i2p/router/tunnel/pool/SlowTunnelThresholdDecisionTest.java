package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the latency threshold a slow-tunnel pass derives when nothing is
 * configured ({@link TunnelPoolManager#derivedSlowTunnelThresholdMs(double, int)}).
 *
 * <p>The old rule was {@code max(average, 10s)} and the 10s floor decided every case.
 * Measured over three log rotations, the pass reported an average latency of
 * 1,161-1,500ms and replaced nothing at all, because nothing in any pool was near 10s,
 * while the streams riding those tunnels paid a 1.2-2.1s round trip and a bulk
 * transfer held 40 KB/s on a path that had demonstrably carried 80 messages of window.
 * Round trip is a direct multiplier on throughput at a fixed window, so a tunnel at
 * twice the pool's own average is worth replacing.
 *
 * <p>Pure and static, so no router is needed.
 *
 * @since 0.9.72+
 */
public class SlowTunnelThresholdDecisionTest {

    /** <p>The measured case: a healthy pool with one bad tunnel. */
    private static final double MEASURED_AVG_MS = 1500;

    /** <p>Fastest tunnel in the same pools, from the same pass. */
    private static final int MEASURED_MIN_MS = 600;

    /**
     * <p>The measured pool: the spread term, not the average, sets the threshold, and
     * the result is a number a slow tunnel in that pool can actually exceed. The old
     * 10s floor could not be exceeded by anything in it.
     */
    @Test
    public void theMeasuredPoolGetsAThresholdItCanExceed() {
        long threshold = TunnelPoolManager.derivedSlowTunnelThresholdMs(MEASURED_AVG_MS,
                                                                       MEASURED_MIN_MS);
        assertEquals(3600, threshold);
        assertTrue("a 4s tunnel must be replaceable in a pool averaging 1.5s",
                   4000 > threshold);
    }

    /**
     * <p>A fast pool is still thresholded by its own fastest tunnel: a tunnel 3s
     * slower than a 100ms one is ten times slower, however low the average is. The
     * floor is what stops the threshold chasing jitter when both terms are tiny.
     */
    @Test
    public void aFastPoolIsThresholdedByItsFastestTunnel() {
        assertEquals(3100, TunnelPoolManager.derivedSlowTunnelThresholdMs(300, 100));
        assertEquals(TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS,
                     TunnelPoolManager.derivedSlowTunnelThresholdMs(0, 0));
    }

    /**
     * <p>The average term carries a slow pool: a tunnel at twice the pool's own
     * average is an outlier by construction, however high that average is.
     */
    @Test
    public void aSlowPoolIsThresholdedByItsOwnAverage() {
        assertEquals(12_000,
                     TunnelPoolManager.derivedSlowTunnelThresholdMs(6000, 5500));
    }

    /**
     * <p>An unmeasured minimum contributes nothing, so the average term and the floor
     * decide - the pass must not invent a spread out of a zero.
     */
    @Test
    public void anUnmeasuredMinimumIsNotASpread() {
        assertEquals(3000, TunnelPoolManager.derivedSlowTunnelThresholdMs(1500, 0));
        assertEquals(3000, TunnelPoolManager.derivedSlowTunnelThresholdMs(1500, -1));
    }

    /**
     * <p>A uniformly slow pool replaces nothing, and that is the right answer: every
     * tunnel is near the average, so a replacement is likely to be as slow as the one
     * it replaces and the pass would spend builds for no gain.
     */
    @Test
    public void aUniformlySlowPoolReplacesNothing() {
        long threshold = TunnelPoolManager.derivedSlowTunnelThresholdMs(8000, 7000);
        assertTrue("threshold " + threshold + " must sit above the pool itself",
                   threshold > 8000);
    }

    /**
     * <p>The threshold never falls below the floor whatever the inputs, including a
     * nonsense average.
     */
    @Test
    public void theFloorAlwaysHolds() {
        for (double avg : new double[] {-50, 0, 1, 500, 50_000}) {
            for (int min : new int[] {-1, 0, 1, 500, 50_000}) {
                long threshold = TunnelPoolManager.derivedSlowTunnelThresholdMs(avg, min);
                assertTrue("threshold " + threshold + " for avg " + avg + " min " + min,
                           threshold >= TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS);
            }
        }
    }
}
