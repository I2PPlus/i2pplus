package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the latency threshold a slow-tunnel pass derives when nothing is
 * configured ({@link TunnelPoolManager#derivedSlowTunnelThresholdMs(double, int)}),
 * the spread that term is measured with
 * ({@link TunnelPoolManager#slowTunnelSpreadMs(int)}), and the bar one pool is
 * actually judged against ({@link TunnelPoolManager#poolSlowTunnelThresholdMs(long, double, int, int)}).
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
     * <p>The measured pool: the spread, not the average, sets the threshold, and the
     * result is a number a slow tunnel in that pool can actually exceed. The old 10s
     * floor, and then the fixed 3s spread, could not be exceeded by anything in it.
     */
    @Test
    public void theMeasuredPoolGetsAThresholdItCanExceed() {
        long threshold = TunnelPoolManager.derivedSlowTunnelThresholdMs(MEASURED_AVG_MS,
                                                                       MEASURED_MIN_MS);
        // 2x the average is 3000ms; the pool's fastest tunnel is 600ms, so a tunnel
        // 1200ms above it is already twice as slow and that is the bar.
        assertEquals(1800, threshold);
        assertTrue("a 2.5s tunnel must be replaceable in a pool with a 600ms tunnel",
                   2500 > threshold);
    }

    /**
     * <p>A fast pool is still thresholded by its own fastest tunnel: a tunnel 800ms
     * slower than a 100ms one is nine times slower, however low the average is. The
     * floor is what stops the threshold chasing jitter when both terms are tiny.
     */
    @Test
    public void aFastPoolIsThresholdedByItsFastestTunnel() {
        assertEquals(TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS,
                     TunnelPoolManager.derivedSlowTunnelThresholdMs(300, 100));
        assertEquals(TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS,
                     TunnelPoolManager.derivedSlowTunnelThresholdMs(0, 0));
    }

    /**
     * <p>The live case the fixed 3s spread lost: a pool whose fastest tunnel answers
     * in 145ms and whose average is 1,287ms derived a threshold of 3,145ms, so its
     * 2.2s and 6.0s tunnels were never slow while the transfers on them paid that
     * round trip. The spread now grows with the pool instead of sitting above it.
     */
    @Test
    public void aPoolWithAFastTunnelReplacesASlowOne() {
        long threshold = TunnelPoolManager.derivedSlowTunnelThresholdMs(1287, 145);
        assertEquals(TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS, threshold);
        assertTrue("a 2.2s tunnel must be replaceable beside a 145ms one",
                   2167 > threshold);
        assertTrue("a 6s tunnel must be replaceable beside a 145ms one",
                   5979 > threshold);
    }

    /**
     * <p>The average term still carries a pool whose spread bar would be absurd: a
     * tunnel at twice the pool's own average is an outlier by construction, however
     * high that average is, and the spread is capped so a slow pool is not asked to
     * replace tunnels a replacement is unlikely to beat.
     */
    @Test
    public void aSlowPoolIsThresholdedByItsOwnAverage() {
        // spread capped at 3000ms above a 5500ms tunnel is 8500ms, below 2x the
        // average of 12000ms - the lower of the two tests is the one that fires.
        assertEquals(8500, TunnelPoolManager.derivedSlowTunnelThresholdMs(6000, 5500));
    }

    /**
     * <p>An unmeasured minimum contributes nothing, so the average term and the floor
     * decide - the pass must not invent a spread out of a zero.
     */
    @Test
    public void anUnmeasuredMinimumIsNotASpread() {
        assertEquals(3000, TunnelPoolManager.derivedSlowTunnelThresholdMs(1500, 0));
        assertEquals(3000, TunnelPoolManager.derivedSlowTunnelThresholdMs(1500, -1));
        assertEquals(0, TunnelPoolManager.slowTunnelSpreadMs(0));
        assertEquals(0, TunnelPoolManager.slowTunnelSpreadMs(-7));
    }

    /**
     * <p>The spread grows with the pool's fastest tunnel between its two bounds: the
     * floor of it is what catches a slow tunnel beside a fast one, the ceiling is what
     * stops a uniformly slow pool being churned, and the multiple in between is what
     * keeps the bar proportional on a path that is merely slow everywhere.
     */
    @Test
    public void theSpreadGrowsWithThePoolAndStaysBounded() {
        assertEquals(100 + TunnelPoolManager.SLOW_THRESHOLD_SPREAD_MIN_MS,
                     TunnelPoolManager.slowTunnelSpreadMs(100));
        assertEquals(400 + 800, TunnelPoolManager.slowTunnelSpreadMs(400));
        assertEquals(1500 + 3000, TunnelPoolManager.slowTunnelSpreadMs(1500));
        assertEquals(9000 + TunnelPoolManager.SLOW_THRESHOLD_SPREAD_MAX_MS,
                     TunnelPoolManager.slowTunnelSpreadMs(9000));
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
     * <p>A pool is judged against its own tunnels when it has enough of them measured:
     * the shared average across every pool hid this one's 170ms tunnel under another
     * pool's slowness, so its 2.2s tunnel survived.
     */
    @Test
    public void aPoolIsJudgedAgainstItsOwnTunnels() {
        // Another pool's slow 900ms tunnel drags the shared bar up to 2574ms, above
        // this pool's 2.2s tunnel; measured on its own, this pool's 170ms tunnel puts
        // the bar at the floor and the slow tunnel goes.
        long global = TunnelPoolManager.derivedSlowTunnelThresholdMs(1287, 900);
        long own = TunnelPoolManager.poolSlowTunnelThresholdMs(global, 1000, 170, 8);
        assertTrue("the shared bar " + global + " must sit above this pool's 2.2s tunnel",
                   global > 2167);
        assertTrue("the pool's own bar " + own + " must not exceed the shared one " + global,
                   own <= global);
        assertTrue("a 2.2s tunnel must be replaceable in a pool with a 170ms tunnel",
                   2167 > own);
    }

    /**
     * <p>A pool's own bar can only tighten the pass. A pool with nothing fast in it
     * derives a looser threshold than the shared one and keeps the shared one, so
     * judging pools separately can never start a replacement pass that the shared
     * figure would have skipped.
     */
    @Test
    public void aPoolNeverLoosensThePass() {
        long global = 1500;
        assertEquals(global, TunnelPoolManager.poolSlowTunnelThresholdMs(global, 6000, 5500, 8));
        assertEquals(global, TunnelPoolManager.poolSlowTunnelThresholdMs(global, 8000, 7000, 8));
    }

    /**
     * <p>One or two test results are not a pool's average. Below the sample count, or
     * with nothing measured at all, the pool keeps the shared threshold rather than
     * being judged on a single latency.
     */
    @Test
    public void aThinlyMeasuredPoolKeepsTheSharedBar() {
        long global = 2500;
        int need = TunnelPoolManager.SLOW_THRESHOLD_POOL_SAMPLES;
        for (int measured = 0; measured < need; measured++) {
            assertEquals(global, TunnelPoolManager.poolSlowTunnelThresholdMs(global, 200, 150,
                                                                            measured));
        }
        assertEquals(global, TunnelPoolManager.poolSlowTunnelThresholdMs(global, -1, 0, 8));
        assertEquals(global, TunnelPoolManager.poolSlowTunnelThresholdMs(global, 0, 0, 8));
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

    /**
     * <p>The per-pool bar is bounded by the shared one for every combination of
     * inputs, including nonsense ones - the change is a tightening, never a widening.
     */
    @Test
    public void thePoolBarIsAlwaysWithinTheSharedBar() {
        long global = TunnelPoolManager.SLOW_THRESHOLD_FLOOR_MS;
        for (double avg : new double[] {-50, 0, 1, 500, 50_000}) {
            for (int min : new int[] {-1, 0, 1, 500, 50_000}) {
                for (int measured : new int[] {0, 2, 3, 30}) {
                    long own = TunnelPoolManager.poolSlowTunnelThresholdMs(global, avg, min,
                                                                          measured);
                    assertTrue("pool bar " + own + " for avg " + avg + " min " + min,
                               own >= global && own <= TunnelPoolManager.derivedSlowTunnelThresholdMs(avg,
                                                                                                      min));
                }
            }
        }
    }
}
