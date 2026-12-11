package net.i2p.router;

import static org.junit.Assert.*;

import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests the pure I/O transfer budget growth policy
 * {@link Tuner#computeIOTransferTarget}, extracted from
 * {@code I2PTunnelServerIOTransferParam#computeTarget}.
 *
 * <p>Observed is an absolute count — transfers running plus transfers queued
 * across every per-tunnel pool — not a utilisation ratio. The ratio it replaced
 * divided by the pool's own maximum, which is the number this policy sets, so
 * the pool was measured against itself: a saturated pool at a small budget read
 * as half-utilised, landed in the hold band, and the budget parked at its floor
 * for the router's whole uptime. The regression test below pins exactly that
 * case.
 *
 * <p>Covers reactive growth when demand reaches the budget (double per cycle),
 * aggressive growth above 70% of it, idle shrink, the tunnel-count floor, and
 * clamping to [min,max].
 *
 * @since 0.9.71+
 */
public class TunerIOTransferTargetTest {

    private static final int MIN = 8;
    private static final int MAX = 256;
    private static final int CURRENT = 32;

    @Test
    public void idleShrinksTowardFloor() {
        // 2 transfers of a 32 budget -> a twentieth, well under the shrink line
        assertEquals(31, Tuner.computeIOTransferTarget(CURRENT, 2, MIN, MAX));
    }

    @Test
    public void idleNeverBelowFloor() {
        assertEquals(MIN, Tuner.computeIOTransferTarget(MIN, 0, MIN, MAX));
    }

    /**
     * <p>The floor is the live tunnel count, not the static minimum: a router with
     * 40 server tunnels transferring bodies cannot be tuned down to 8 threads
     * without stranding 32 tunnels of their one reserved worker.
     */
    @Test
    public void floorRaisedToTunnelCountIsNeverBreached() {
        int tunnels = 40;
        // Demand nil, budget already below the tunnel count: held at the floor.
        assertEquals(tunnels, Tuner.computeIOTransferTarget(12, 0, tunnels, MAX));
        // And a shrink from above stops at the raised floor, not at MIN.
        assertEquals(tunnels, Tuner.computeIOTransferTarget(tunnels + 1, 0, tunnels, MAX));
    }

    @Test
    public void moderateLoadHolds() {
        // 50% of the budget in flight -> no change
        int half = CURRENT / 2;
        assertEquals(CURRENT, Tuner.computeIOTransferTarget(CURRENT, half, MIN, MAX));
    }

    /**
     * <p>The regression this policy exists for. A pool saturated at a small budget
     * must grow the budget, and it used to hold: the observed value was
     * (active + queued) / the pool's own maximum, so 1 transfer in a 2-thread
     * pool read as 0.5 and sat in the hold band while every later body queued
     * behind it. Measured live on update.skank: the global budget sat at its
     * floor of 8 for a router's whole uptime while a 347 MB body moved 0 bytes
     * in 16 seconds.
     */
    @Test
    public void saturatedSmallBudgetGrows() {
        int target = Tuner.computeIOTransferTarget(8, 8, MIN, MAX);
        assertTrue("demand at the budget must grow it, got " + target, target > 8);
        assertEquals("demand at the budget doubles it", 24, target);
        // Demand past the budget (queued transfers) grows it the same way.
        assertEquals(24, Tuner.computeIOTransferTarget(8, 11, MIN, MAX));
    }

    @Test
    public void aboveSeventyPercentGrowsAggressively() {
        // 24 of 32 is 75% -> step = max(8, current/4) = 8
        int target = Tuner.computeIOTransferTarget(CURRENT, 24, MIN, MAX);
        assertTrue("expected growth, got " + target, target > CURRENT);
        assertEquals(CURRENT + 8, target);
    }

    @Test
    public void saturationDoublesBudget() {
        // demand >= budget -> step = max(16, current) = current (a true double)
        int target = Tuner.computeIOTransferTarget(CURRENT, CURRENT, MIN, MAX);
        assertEquals(CURRENT * 2, target);
        // larger current doubles
        assertEquals(128, Tuner.computeIOTransferTarget(64, 64, MIN, MAX));
    }

    @Test
    public void largeCurrentTakesBigStep() {
        // step = max(16, 128) = 128 -> 256
        assertEquals(256, Tuner.computeIOTransferTarget(128, 128, MIN, MAX));
    }

    @Test
    public void clampsAtMax() {
        assertEquals(MAX, Tuner.computeIOTransferTarget(MAX, MAX, MIN, MAX));
        assertEquals(MAX, Tuner.computeIOTransferTarget(MAX - 4, MAX, MIN, MAX));
    }

    @Test
    public void clampsCurrentBelowMinUpToMin() {
        assertEquals(MIN, Tuner.computeIOTransferTarget(2, 0, MIN, MAX));
    }

    @Test
    public void nanAndNegativeLeaveValueUnchanged() {
        assertEquals(CURRENT, Tuner.computeIOTransferTarget(CURRENT, Double.NaN, MIN, MAX));
        assertEquals(CURRENT, Tuner.computeIOTransferTarget(CURRENT, -1, MIN, MAX));
    }

    /**
     * <p>The signal this policy tunes from must be absolute demand, and it must be
     * bound. The name it replaced, {@code getIOMaxPoolUtilization}, divides by
     * the pool's own maximum — the number this same param sets — so the pool was
     * measured against itself: a saturated pool at a small budget read as
     * half-utilised, sat in the hold band, and the budget never moved however
     * many bodies queued behind the one transfer. A policy test cannot see that,
     * because the ratio is computed before the policy is called, so the signal
     * is pinned here by name and by binding.
     */
    @Test
    public void tunesFromAbsoluteDemandNotSelfReferentialUtilization() {
        assertEquals("the observed signal must be the absolute demand count",
                     "getIOTransferActiveCount",
                     Tuner.IO_DEMAND_SIGNAL);
        Map<String, String> targets = Tuner.reflectorTargets();
        assertEquals("and it must be bound to the class that declares it",
                     "net.i2p.i2ptunnel.TunnelControllerGroup",
                     targets.get(Tuner.IO_DEMAND_SIGNAL));
        assertEquals("the live pool count that floors the budget must be bound too",
                     "net.i2p.i2ptunnel.TunnelControllerGroup",
                     targets.get("getIOPoolCount"));
    }

    @Test
    public void queueBacklogTriggersGrowth() {
        // running + queued above the budget is a backlog, and must grow it
        int target = Tuner.computeIOTransferTarget(32, 40, MIN, MAX);
        assertTrue("backlog must grow budget, got " + target, target > 32);
    }
}
