package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Test;

/**
 * <p>Unit tests for the adaptive build-throttle helpers and tunable thresholds
 * added in the cascade-mitigation pass: concurrency throttle, stale build
 * pruning, first-hop failure history, and IB congestion gating.
 *
 * Tests exercise only the static/package-visible helpers and setters so
 * they run without a RouterContext.
 *
 * @since 0.9.71+
 */
public class BuildExecutorAdaptiveThrottleTest {

    /** <p>Restore defaults after each test to avoid cross-test pollution. */
    @After
    public void restoreDefaults() {
        BuildExecutor.setStaleBuildThresholdPct(60);
        BuildExecutor.setFirstHopFailureCooldownMs(5 * 60 * 1000L);
        BuildExecutor.setFirstHopFailureThreshold(3);
        BuildExecutor.setConcurrencyThrottleThresholdPct(30);
        BuildExecutor.setConcurrencyRestoreThresholdPct(15);
    }

    // ---- Concurrency restore threshold ----

    /** <p>The shipped default. */
    @Test
    public void testConcurrencyRestoreDefault() {
        assertEquals(15, BuildExecutor.getConcurrencyRestoreThresholdPct());
    }

    /**
     * <p>Out-of-range values are clamped, not wrapped or ignored. The throttle edge is
     * set first because the setter clamps against whatever throttle threshold is in
     * effect at the time - the Tuner applies the throttle param before this one for
     * that reason.
     */
    @Test
    public void testConcurrencyRestoreClamped() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(50);
        BuildExecutor.setConcurrencyRestoreThresholdPct(0);
        assertEquals(5, BuildExecutor.getConcurrencyRestoreThresholdPct());
        BuildExecutor.setConcurrencyRestoreThresholdPct(90);
        assertEquals(45, BuildExecutor.getConcurrencyRestoreThresholdPct());
    }

    /**
     * <p>The restore edge never reaches the throttle edge: one reading must not both
     * cut the concurrency ceiling and climb it back.
     */
    @Test
    public void testConcurrencyRestoreStaysBelowTheThrottleEdge() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(30);
        BuildExecutor.setConcurrencyRestoreThresholdPct(45);
        assertEquals(25, BuildExecutor.getConcurrencyRestoreThresholdPct());
        assertTrue(BuildExecutor.getConcurrencyRestoreThresholdPct() <
                   BuildExecutor.getConcurrencyThrottleThresholdPct());
    }

    /** <p>The gates follow the threshold that was set. */
    @Test
    public void testConcurrencyRestoreMovesTheGate() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(50);
        BuildExecutor.setConcurrencyRestoreThresholdPct(40);
        assertTrue(BuildExecutor.shouldRestoreConcurrency(0.35));
        assertFalse(BuildExecutor.shouldRestoreConcurrency(0.45));
    }

    // ---- Stale build pruning threshold ----

    @Test
    public void testStaleBuildDefault() {
        assertEquals(60, BuildExecutor.getStaleBuildThresholdPct());
    }

    @Test
    public void testStaleBuildClampedLow() {
        BuildExecutor.setStaleBuildThresholdPct(20);
        assertEquals(30, BuildExecutor.getStaleBuildThresholdPct());
    }

    @Test
    public void testStaleBuildClampedHigh() {
        BuildExecutor.setStaleBuildThresholdPct(90);
        assertEquals(80, BuildExecutor.getStaleBuildThresholdPct());
    }

    @Test
    public void testStaleBuildValidRange() {
        for (int pct = 30; pct <= 80; pct += 5) {
            BuildExecutor.setStaleBuildThresholdPct(pct);
            assertEquals(pct, BuildExecutor.getStaleBuildThresholdPct());
        }
    }

    // ---- First-hop failure cooldown ----

    @Test
    public void testFirstHopFailureCooldownDefault() {
        assertEquals(5 * 60 * 1000L, BuildExecutor.getFirstHopFailureCooldownMs());
    }

    @Test
    public void testFirstHopFailureCooldownClampedLow() {
        BuildExecutor.setFirstHopFailureCooldownMs(10_000);
        assertEquals(60_000, BuildExecutor.getFirstHopFailureCooldownMs());
    }

    @Test
    public void testFirstHopFailureCooldownClampedHigh() {
        BuildExecutor.setFirstHopFailureCooldownMs(900_000);
        assertEquals(600_000, BuildExecutor.getFirstHopFailureCooldownMs());
    }

    @Test
    public void testFirstHopFailureCooldownValidRange() {
        long[] validValues = {60_000, 120_000, 300_000, 600_000};
        for (long ms : validValues) {
            BuildExecutor.setFirstHopFailureCooldownMs(ms);
            assertEquals(ms, BuildExecutor.getFirstHopFailureCooldownMs());
        }
    }

    // ---- First-hop failure threshold ----

    @Test
    public void testFirstHopFailureThresholdDefault() {
        assertEquals(3, BuildExecutor.getFirstHopFailureThreshold());
    }

    @Test
    public void testFirstHopFailureThresholdClampedLow() {
        BuildExecutor.setFirstHopFailureThreshold(0);
        assertEquals(1, BuildExecutor.getFirstHopFailureThreshold());
    }

    @Test
    public void testFirstHopFailureThresholdClampedHigh() {
        BuildExecutor.setFirstHopFailureThreshold(11);
        assertEquals(10, BuildExecutor.getFirstHopFailureThreshold());
    }

    @Test
    public void testFirstHopFailureThresholdValidRange() {
        for (int i = 1; i <= 10; i++) {
            BuildExecutor.setFirstHopFailureThreshold(i);
            assertEquals(i, BuildExecutor.getFirstHopFailureThreshold());
        }
    }

    // ---- Concurrency throttle threshold ----

    @Test
    public void testConcurrencyThrottleDefault() {
        assertEquals(30, BuildExecutor.getConcurrencyThrottleThresholdPct());
    }

    @Test
    public void testConcurrencyThrottleClampedLow() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(10);
        assertEquals(15, BuildExecutor.getConcurrencyThrottleThresholdPct());
    }

    @Test
    public void testConcurrencyThrottleClampedHigh() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(60);
        assertEquals(50, BuildExecutor.getConcurrencyThrottleThresholdPct());
    }

    @Test
    public void testConcurrencyThrottleValidRange() {
        int[] validValues = {15, 20, 25, 30, 35, 40, 45, 50};
        for (int pct : validValues) {
            BuildExecutor.setConcurrencyThrottleThresholdPct(pct);
            assertEquals(pct, BuildExecutor.getConcurrencyThrottleThresholdPct());
        }
    }

    // ---- concurrency ceiling gates ----

    /**
     * <p>Above the throttle threshold the ceiling is cut. The boundary itself is not:
     * a window sitting exactly on the threshold is not a storm.
     */
    @Test
    public void ceilingIsCutOnlyAboveTheThrottleThreshold() {
        assertTrue(BuildExecutor.shouldThrottleConcurrency(0.31));
        assertFalse(BuildExecutor.shouldThrottleConcurrency(0.30));
        assertFalse(BuildExecutor.shouldThrottleConcurrency(0.0));
    }

    /**
     * <p>Below the restore threshold the ceiling climbs back. This is the branch that
     * used never to run: it also demanded a success rate over 80%, and a router
     * whose builds succeed 46-56% of the time could only ever cut the ceiling.
     */
    @Test
    public void ceilingRecoversBelowTheRestoreThreshold() {
        assertTrue(BuildExecutor.shouldRestoreConcurrency(0.14));
        assertFalse(BuildExecutor.shouldRestoreConcurrency(0.15));
        assertFalse(BuildExecutor.shouldRestoreConcurrency(0.9));
    }

    /**
     * <p>Between the two thresholds neither branch acts, and that is the hysteresis:
     * a ceiling cut at 35% timeouts is not walked back up the moment timeouts
     * reach 20%, or the two gates would fight each other window to window.
     */
    @Test
    public void hysteresisBandCutsNothingAndRestoresNothing() {
        for (double rate = 0.15; rate <= 0.30; rate += 0.01) {
            String at = "at timeout rate " + rate;
            assertFalse(at, BuildExecutor.shouldThrottleConcurrency(rate));
            assertFalse(at, BuildExecutor.shouldRestoreConcurrency(rate));
        }
    }

    /**
     * <p>The decision is made on the timeout rate alone. A window can be full of
     * rejections - a success rate no higher than 0.2 - and still have an idle
     * inbound reply path, and holding the ceiling down for that costs build
     * capacity for no reason the throttle was ever serving.
     */
    @Test
    public void recoveryIsNotGatedOnSuccessRate() {
        assertTrue("a rejection-heavy window with a quiet reply path recovers",
                   BuildExecutor.shouldRestoreConcurrency(0.05));
    }

    /** <p>Both gates read the Tuner's threshold, not a literal. */
    @Test
    public void gatesFollowTheTunedThreshold() {
        BuildExecutor.setConcurrencyThrottleThresholdPct(20);
        assertTrue(BuildExecutor.shouldThrottleConcurrency(0.25));
        assertFalse(BuildExecutor.shouldThrottleConcurrency(0.19));
        // The restore gate is the other side of the same tunable pair, so a
        // throttle threshold below the restore threshold leaves no band at all.
        BuildExecutor.setConcurrencyThrottleThresholdPct(15);
        assertFalse("exactly on the threshold is not a storm",
                    BuildExecutor.shouldThrottleConcurrency(0.15));
        assertTrue(BuildExecutor.shouldRestoreConcurrency(0.14));
    }

    // ---- countsAsPoolFailure (supplements BuildExecutorPacingRulesTest) ----

    @Test
    public void testCountsAsPoolFailureAllResults() {
        // Exhaustive: verify every Result enum value
        for (BuildExecutor.Result r : BuildExecutor.Result.values()) {
            switch (r) {
                case SUCCESS:
                case DUP_ID:
                case REJECT:
                case NO_TUNNELS:
                case NO_NETDB:
                case SKIPPED:
                    assertFalse(r + " should not count as pool failure",
                                BuildExecutor.countsAsPoolFailure(r));
                    break;
                default:
                    assertTrue(r + " should count as pool failure",
                               BuildExecutor.countsAsPoolFailure(r));
                    break;
            }
        }
    }

    // ---- Effective target ----

    @Test
    public void testEffectiveTargetKeepsConfiguredWhenFlagged() {
        net.i2p.router.TunnelPoolSettings s = new net.i2p.router.TunnelPoolSettings(false);
        s.setQuantity(5);
        // keepConfiguredQuantity = true returns the configured value directly
        assertEquals(5, BuildExecutor.effectiveTarget(null, s, true));
    }

    @Test
    public void testEffectiveTargetFloorWhenNotFlagged() {
        net.i2p.router.TunnelPoolSettings s = new net.i2p.router.TunnelPoolSettings(false);
        s.setQuantity(1);
        // Without context (null), getTunnelTargetMin returns default 2,
        // getTunnelTargetBuffer returns 0
        int result = BuildExecutor.effectiveTarget(null, s, false);
        // max(2, max(2, 1+0)) = 2
        assertTrue("floor should be at least 2", result >= 2);
    }

    @Test
    public void testEffectiveTargetAddsBufferWhenNotFlagged() {
        net.i2p.router.TunnelPoolSettings s = new net.i2p.router.TunnelPoolSettings(false);
        s.setQuantity(4);
        // With null context, buffer is 0, so target = max(2, max(2, 4+0)) = 4
        int result = BuildExecutor.effectiveTarget(null, s, false);
        assertTrue("target should be at least configured qty", result >= 4);
    }
}
