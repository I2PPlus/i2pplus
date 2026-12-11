package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests how an idle-thread reclaim and a demand signal are combined.
 * <p>A pool sampled by a point-in-time occupancy reading looks idle between two
 * work items, so a reclaim that wins outright keeps a busy-but-never-sampled
 * pool at its floor forever. Measured on a live router: six thread pools sat at
 * their band minimum of 2 threads on a 24-core box running 1-2% CPU, with queue
 * signals of 0.35 to 1.06 items - too shallow to trigger growth, too busy to be
 * called idle by any measure that integrates over a window.
 * <p>These tests pin the combination rule: demand outranks a reclaim, two idle
 * signals shed further than one, and a pool already at its floor is not held
 * there by the reclaim.
 *
 * @since 0.9.72+
 */
public class TunerReclaimGrowthTest {

    /** Band floor used throughout. */
    private static final int FLOOR = 2;

    /** Band ceiling used throughout. */
    private static final int CEILING = 16;

    /**
     * JUnit creates one instance per test method; the helpers are static, so
     * there is nothing to carry between tests.
     */
    public TunerReclaimGrowthTest() {
    }

    /**
     * A pool that is not idle imposes no suggestion, and the demand ladder's
     * value is applied unchanged in every direction.
     */
    @Test
    public void testNoReclaimPassesTargetThrough() {
        assertEquals(9, Tuner.BaseParam.combineReclaim(-1, 9, 8));
        assertEquals(7, Tuner.BaseParam.combineReclaim(-1, 7, 8));
        assertEquals(8, Tuner.BaseParam.combineReclaim(-1, 8, 8));
    }

    /**
     * Demand outranks a reclaim: an idle sample must not veto a thread the
     * queue or CPU signals are asking for.
     */
    @Test
    public void testGrowthBeatsReclaim() {
        assertEquals(9, Tuner.BaseParam.combineReclaim(7, 9, 8));
        assertEquals(16, Tuner.BaseParam.combineReclaim(3, CEILING, 12));
        // A reclaim that lands on the same value as the growth is still growth.
        assertEquals(9, Tuner.BaseParam.combineReclaim(9, 9, 8));
    }

    /**
     * With nothing asking for more threads, the reclaim still reclaims - the
     * rule does not park idle threads.
     */
    @Test
    public void testHoldYieldsToReclaim() {
        assertEquals(7, Tuner.BaseParam.combineReclaim(7, 8, 8));
        assertEquals(6, Tuner.BaseParam.combineReclaim(6, 8, 8));
    }

    /**
     * Two independent idle signals shed further than either alone, and never
     * below the floor the reclaim already respects.
     */
    @Test
    public void testTwoIdleSignalsShedFurther() {
        assertEquals(6, Tuner.BaseParam.combineReclaim(7, 6, 8));
        assertEquals(FLOOR, Tuner.BaseParam.combineReclaim(FLOOR, FLOOR, 8));
    }

    /**
     * A pool at its floor gets no reclaim suggestion at all, which is what
     * leaves the growth branches reachable.
     */
    @Test
    public void testReclaimSilentAtFloor() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0d, FLOOR, FLOOR, 0.05d));
        assertTrue(Tuner.BaseParam.reclaimIfIdle(0d, FLOOR + 2, FLOOR, 0.05d) < FLOOR + 2);
    }

    /**
     * A utilization reading of NaN, the shape a pool that has not started its
     * runners gives, is not evidence of idleness.
     */
    @Test
    public void testUnknownUtilizationReclaimsNothing() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(Double.NaN, 12, FLOOR, 0.05d));
    }

    /**
     * A busy pool is not reclaimed, so the demand ladder decides on its own.
     */
    @Test
    public void testBusyPoolNotReclaimed() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0.9d, 12, FLOOR, 0.05d));
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0.05d, 12, FLOOR, 0.05d));
    }
}
