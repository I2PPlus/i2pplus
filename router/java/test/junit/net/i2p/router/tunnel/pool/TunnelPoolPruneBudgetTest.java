package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests that the prune pass asks a pool for no fewer tunnels than the add pass is
 * allowed to admit.
 *
 * <p>The regression: {@code addTunnel()} caps a pool at {@code target + 2} usable tunnels
 * (plus a spare earned by sustained build timeouts) so a tunnel lost to expiry still leaves
 * a full target's worth of leases while its replacement builds, but the prune threshold was
 * bare {@code target} for a healthy pool and for every server pool. A healthy pool was
 * therefore permanently two tunnels over its own budget, and the prune pass marked for early
 * expiry tunnels the pool had just been allowed to admit. Each early expiry asks for a
 * replacement build, which arrives at a full pool and replaces a non-GOOD tunnel instead of
 * being added - a loop that feeds itself. Measured on a live router: 130 tunnels pruned
 * "Over budget" across three log shards, every prune row carrying that reason alone, against
 * rows reading "Replaced a non-GOOD tunnel at the cap (usable 7, maximum 6, target 4)".
 *
 * <p>The tests below pin the relationship between the two gates rather than the numbers
 * themselves, so neither can be retuned without breaking the other.
 *
 * @since 0.9.72+
 */
public class TunnelPoolPruneBudgetTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper of {@link TunnelPool},
     * so the instance carries no state.
     */
    public TunnelPoolPruneBudgetTest() {
    }

    /** <p>A client pool's ordinary target, as the live router's pools are configured. */
    private static final int TARGET = 4;

    /** <p>Build success that counts as healthy - the pool keeps its full buffer. */
    private static final double HEALTHY = 1.0;

    /**
     * <p>The whole point of the fix: a healthy pool prunes above its capacity, not above
     * bare target. The live pool at target 4 holds 6 tunnels by right, and pruning at 4
     * threw two of them away every pass.
     */
    @Test
    public void testAHealthyPoolPrunesAtItsCapacityNotItsTarget() {
        assertEquals("the prune budget is the capacity the add gate grants",
                     TunnelPool.maxPoolCapacity(TARGET, HEALTHY, 0),
                     TunnelPool.computePruneThreshold(TARGET, false, HEALTHY, 0));
        assertEquals(TARGET + 2, TunnelPool.computePruneThreshold(TARGET, false, HEALTHY, 0));
    }

    /**
     * <p>The invariant that stops the treadmill, swept rather than sampled: for every
     * target, spare and build-success reading the pool can report, including no data yet,
     * the prune pass never asks for fewer tunnels than the add pass admits. One undercut
     * re-opens the loop, so a single untested combination is enough to fail this test.
     */
    @Test
    public void testThePruneBudgetNeverUndercutsTheAddCapacity() {
        double[] rates = {Double.NaN, 0.0, 0.39, 0.4, 0.5, 0.6, 0.7, 0.79, 0.8, 1.0};
        for (int target = 2; target <= 8; target++) {
            for (int spare = 0; spare <= 2; spare++) {
                for (double rate : rates) {
                    for (boolean server : new boolean[] {false, true}) {
                        int capacity = TunnelPool.maxPoolCapacity(target, rate, spare);
                        int threshold = TunnelPool.computePruneThreshold(target, server, rate,
                                                                         spare);
                        assertTrue("target " + target + " spare " + spare + " rate " + rate +
                                   " server " + server + " prunes at " + threshold +
                                   " but admits " + capacity, threshold >= capacity);
                    }
                }
            }
        }
    }

    /**
     * <p>The relaxation the old code applied under poor build success is kept, not
     * replaced: a pool that cannot rebuild must hold more than its capacity, never less,
     * or the fix trades a treadmill for a collapse.
     */
    @Test
    public void testPoorBuildSuccessStillKeepsMoreThanCapacity() {
        int capacity = TunnelPool.maxPoolCapacity(TARGET, 0.5, 0);
        int threshold = TunnelPool.computePruneThreshold(TARGET, false, 0.5, 0);
        assertTrue("at 50% build success the pool must hold past its capacity of " + capacity +
                   ", got " + threshold, threshold > capacity);
        assertEquals("target + 4 is the historical floor for this band, and it still is",
                     TARGET + 4, TunnelPool.computePruneThreshold(TARGET, false, 0.6, 0));
    }

    /**
     * <p>A server pool is not held to bare target either. It never prunes a GOOD or
     * FAILING tunnel, so the old threshold only ever expired the dead and untested spares
     * the add gate had already allowed - and each of those cost a replacement build.
     */
    @Test
    public void testAServerPoolKeepsItsBuffer() {
        assertEquals(TunnelPool.maxPoolCapacity(TARGET, HEALTHY, 0),
                     TunnelPool.computePruneThreshold(TARGET, true, HEALTHY, 0));
        assertTrue("a server pool must not prune the buffer it admits",
                   TunnelPool.computePruneThreshold(TARGET, true, HEALTHY, 0) > TARGET);
    }

    /**
     * <p>A spare earned while builds keep timing out is capacity, not excess. Pruning it
     * away the same pass that granted it is the loop this fix removes, and it bites hardest
     * exactly when builds are failing.
     */
    @Test
    public void testADifficultySpareIsNotPrunedAway() {
        assertEquals(TARGET + 2 + 2, TunnelPool.computePruneThreshold(TARGET, false, HEALTHY, 2));
        assertEquals("a server pool keeps its spare too",
                     TARGET + 2 + 2, TunnelPool.computePruneThreshold(TARGET, true, HEALTHY, 2));
    }

    /**
     * <p>No build statistics yet is treated as healthy, the same way the buffer treats it:
     * a pool must not shrink its budget before it has anything to judge, and a threshold
     * below capacity at startup would prune tunnels on the way in.
     */
    @Test
    public void testNoBuildStatisticsIsNotTreatedAsStress() {
        assertEquals(TARGET + 2, TunnelPool.computePruneThreshold(TARGET, false, Double.NaN, 0));
        assertEquals(TARGET + 2, TunnelPool.computePruneThreshold(TARGET, true, Double.NaN, 0));
    }

    /**
     * <p>The threshold never falls below the target itself, whatever the inputs, so a pool
     * is never asked to hold fewer tunnels than it is told to build.
     */
    @Test
    public void testTheBudgetNeverFallsBelowTheTarget() {
        double[] rates = {Double.NaN, 0.0, 0.2, 0.5, 0.9, 1.0};
        for (int target = 2; target <= 8; target++) {
            for (double rate : rates) {
                for (boolean server : new boolean[] {false, true}) {
                    int threshold = TunnelPool.computePruneThreshold(target, server, rate, 0);
                    assertTrue("target " + target + " rate " + rate + " server " + server +
                               " prunes at " + threshold, threshold >= target);
                }
            }
        }
    }
}
