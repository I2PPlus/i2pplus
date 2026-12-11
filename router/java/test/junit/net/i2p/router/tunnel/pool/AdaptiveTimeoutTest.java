package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Adaptive build timeout arithmetic in {@link BuildExecutor#computeAdaptiveTimeout}.
 *
 * The per-config input is tunnel length; CPU load and the RTT floor are hoisted
 * once per scan, so the arithmetic must be identical whether they arrive
 * pre-fetched or are looked up per config. Direction is not an input: it enters
 * through the base budget, which is measured per direction by
 * {@link BuildExecutor#deadlineFor(boolean)}.
 *
 * @since 0.9.71+
 */
public class AdaptiveTimeoutTest {

    /**
     * <p>Runs the checks on the arithmetic that scales a direction's reply budget by
     * hop count, system load and the measured RTT floor.
     */
    public AdaptiveTimeoutTest() {
    }

    private static final long BASE = 20 * 1000L;
    private static final long CEILING = 45 * 1000L;

    /** <p>Lengths 0..5: lengths above 3 add 5s per extra hop. */
    private static final int[] LENGTHS = {0, 1, 2, 3, 4, 5};
    /** <p>Tiers bracketing the &gt;80 (+2s) and &gt;90 (+3s) boundaries. */
    private static final int[] CPU_LOADS = {0, 80, 81, 90, 91};

    /**
     * <p>Verbatim copy of the pre-hoisting inline logic, used as the oracle: the
     * extracted arithmetic must be bit-identical to it for every combination
     * of length, load tier and floor.
     *
     * @param baseTimeout starting timeout in ms, before any adjustment
     * @param length number of hops in the tunnel, 0-5 in these tests; lengths
     *               above 3 add 5s per extra hop
     * @param cpuLoad CPU load percentage; above 80 adds 2s, above 90 adds 3s
     * @param rttFloor minimum timeout in ms the result is raised to, 0 for none
     * @return the adjusted timeout in ms, capped at 45s
     */
    private static long referenceAdaptiveTimeout(long baseTimeout, int length,
                                                 int cpuLoad, long rttFloor) {
        long base = baseTimeout;
        if (length > 3) {
            base += (long) (length - 3) * 5 * 1000L;
        }
        if (cpuLoad > 90) {
            base += 3 * 1000;
        } else if (cpuLoad > 80) {
            base += 2 * 1000;
        }
        if (rttFloor > base) {
            base = rttFloor;
        }
        return Math.min(base, 45 * 1000L);
    }

    /**
     * <p>The extracted arithmetic equals the inline logic it was lifted from, for
     * every combination of length, load tier and RTT floor - including the floors
     * that sit above the computed value and the ones that are clamped away.
     */
    @Test
    public void testMatchesPreHoistingLogicAcrossMatrix() {
        long[] floors = {0, 5000L, 20000L, 30000L, 60000L};
        for (int length : LENGTHS) {
            for (int cpuLoad : CPU_LOADS) {
                for (long rttFloor : floors) {
                    assertEquals("length=" + length + " cpuLoad=" + cpuLoad +
                                 " rttFloor=" + rttFloor,
                                 referenceAdaptiveTimeout(BASE, length, cpuLoad, rttFloor),
                                 BuildExecutor.computeAdaptiveTimeout(BASE, length, cpuLoad, rttFloor));
                }
            }
        }
    }

    /** <p>Hoisting the invariant inputs must not change the result for any base. */
    @Test
    public void testMatchesPreHoistingLogicAcrossBaseTimeouts() {
        long[] bases = {0, 5000L, 10000L, 20000L, 45000L, 60000L};
        for (long base : bases) {
            for (int length : LENGTHS) {
                for (int cpuLoad : CPU_LOADS) {
                    assertEquals("base=" + base + " length=" + length + " cpuLoad=" + cpuLoad,
                                 referenceAdaptiveTimeout(base, length, cpuLoad, 0),
                                 BuildExecutor.computeAdaptiveTimeout(base, length, cpuLoad, 0));
                }
            }
        }
    }

    /** <p>Lengths at or below the 3-hop baseline add nothing. */
    @Test
    public void testShortTunnelsUnadjusted() {
        for (int length = 0; length <= 3; length++) {
            assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, length, 0, 0));
        }
    }

    /** <p>Each hop past the baseline adds exactly 5s. */
    @Test
    public void testLengthTermIsFiveSecondsPerExtraHop() {
        assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, 0));
        assertEquals(BASE + 5 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 4, 0, 0));
        assertEquals(BASE + 10 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 5, 0, 0));
    }

    /** <p>Load tiers are exclusive: &gt;90 takes +3s and does not also take +2s. */
    @Test
    public void testCpuLoadTiers() {
        assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, 0));
        assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 80, 0));
        assertEquals(BASE + 2 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 81, 0));
        assertEquals(BASE + 2 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 90, 0));
        assertEquals(BASE + 3 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 91, 0));
    }

    /**
     * <p>Direction carries no fixed term. It used to: outbound builds were handed a
     * flat +8s on the belief that their reply path was the slow one. Measured over
     * 1,392 answered builds the slow direction is inbound - a 95th percentile of
     * 32s against outbound's 1.5s - so the flat term was buying time for the fast
     * direction and starving the slow one. The two directions now differ only in
     * the budget they are handed.
     */
    @Test
    public void testDirectionEntersOnlyThroughTheBase() {
        long inboundBudget = 28 * 1000L;
        long outboundBudget = 5 * 1000L;
        assertEquals(inboundBudget, BuildExecutor.computeAdaptiveTimeout(inboundBudget, 3, 0, 0));
        assertEquals(outboundBudget, BuildExecutor.computeAdaptiveTimeout(outboundBudget, 3, 0, 0));
        // The same adjustment applies to both: one extra hop is 5s whichever way
        // the tunnel runs.
        assertEquals(inboundBudget + 5 * 1000L, BuildExecutor.computeAdaptiveTimeout(inboundBudget, 4, 0, 0));
        assertEquals(outboundBudget + 5 * 1000L, BuildExecutor.computeAdaptiveTimeout(outboundBudget, 4, 0, 0));
    }

    /** <p>A floor at or below the computed timeout changes nothing. */
    @Test
    public void testFloorBelowTimeoutIsIgnored() {
        assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, BASE));
        assertEquals(BASE, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, BASE - 1000L));
    }

    /** <p>A larger floor wins, including over the length and load terms. */
    @Test
    public void testFloorWinsWhenLarger() {
        // 20s base + 10s length + 3s load = 33s, exactly the floor, so the floor
        // cannot be observed here
        assertEquals(33 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 5, 91, 33 * 1000L));
        // 20s base; a 30s floor raises it
        assertEquals(30 * 1000L, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, 30 * 1000L));
    }

    /** <p>The 45s ceiling clamps both the computed value and an oversized floor. */
    @Test
    public void testSafetyCeiling() {
        // 30s base + 10s length + 3s load = 43s, under the ceiling
        assertEquals(43 * 1000L, BuildExecutor.computeAdaptiveTimeout(30 * 1000L, 5, 91, 0));
        // 40s base + 10s length + 3s load = 53s, clamped
        assertEquals(CEILING, BuildExecutor.computeAdaptiveTimeout(40 * 1000L, 5, 91, 0));
        assertEquals(CEILING, BuildExecutor.computeAdaptiveTimeout(BASE, 3, 0, 60 * 1000L));
        assertEquals(CEILING, BuildExecutor.computeAdaptiveTimeout(60 * 1000L, 0, 0, 0));
    }

    /** <p>Every combination of the documented input ranges stays within the ceiling. */
    @Test
    public void testCeilingHoldsAcrossMatrix() {
        for (int length : LENGTHS) {
            for (int cpuLoad : CPU_LOADS) {
                for (long rttFloor : new long[]{0, 20000L, 60000L}) {
                    long result = BuildExecutor.computeAdaptiveTimeout(BASE, length, cpuLoad, rttFloor);
                    assertTrue("exceeded ceiling: " + result, result <= CEILING);
                    assertTrue("floor ignored: " + result, result >= Math.min(rttFloor, CEILING));
                }
            }
        }
    }
}
