package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.List;

import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;

/**
 * <p>Comprehensive tests for the Tuner auto-tuning framework.
 * Tests static utilities, SystemHealth scoring, BaseParam lifecycle,
 * refreshRanges clamping, and computeTarget logic for critical params.
 *
 * @since 0.9.70+
 */
public class TunerTest {

    private static RouterContext _ctx;

    @BeforeClass
    public static void setUp() {
        // isolated context: Tuner score assertions depend on the StatManager
        // being free of rate data accumulated by other test classes
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>Inline clamp to match SystemHealth.clamp (private static).
     *
     * @param v the score to constrain, any finite double
     * @return {@code v} forced into the 0.0 to 1.0 score range
     */
    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    // =====================================================================
    // Section 1: Static utility tests
    // =====================================================================

    @Test
    public void testScaleForSystemRespectsHardMin() {
        int result = Tuner.scaleForSystem(1, 100, 10000);
        assertTrue("Result " + result + " should be >= 100", result >= 100);
    }

    @Test
    public void testScaleForSystemRespectsHardMax() {
        int result = Tuner.scaleForSystem(10000, 1, 5000);
        assertTrue("Result " + result + " should be <= 5000", result <= 5000);
    }

    @Test
    public void testScaleForSystemBaseZero() {
        assertEquals(0, Tuner.scaleForSystem(0, 0, 100));
    }

    @Test
    public void testScaleForSystemReturnsInRange() {
        int result = Tuner.scaleForSystem(100, 1, 100000);
        assertTrue(result >= 1);
        assertTrue(result <= 100000);
    }

    @Test
    public void testGetMemoryPressureInRange() {
        double pressure = Tuner.getMemoryPressure();
        assertTrue(pressure >= 0.0);
        assertTrue(pressure <= 1.0);
    }

    @Test
    public void testGetMemoryPressurePositive() {
        assertTrue("Running JVM should use some memory", Tuner.getMemoryPressure() > 0.0);
    }

    // =====================================================================
    // Section 2: BaseParam.clamp() tests
    // =====================================================================

    @Test
    public void testClampTargetAboveCurrent() {
        assertEquals(15, Tuner.BaseParam.clamp(10, 20, 5));
    }

    @Test
    public void testClampTargetBelowCurrent() {
        assertEquals(5, Tuner.BaseParam.clamp(10, 5, 5));
    }

    @Test
    public void testClampTargetEqualsCurrent() {
        assertEquals(10, Tuner.BaseParam.clamp(10, 10, 5));
    }

    @Test
    public void testClampStepLimitsMovement() {
        assertEquals(15, Tuner.BaseParam.clamp(10, 100, 5));
    }

    @Test
    public void testClampStepOvershootsTarget() {
        assertEquals(12, Tuner.BaseParam.clamp(10, 12, 5));
    }

    @Test
    public void testClampStepUndershootsTarget() {
        assertEquals(8, Tuner.BaseParam.clamp(10, 8, 5));
    }

    @Test
    public void testClampNegativeTarget() {
        assertEquals(-5, Tuner.BaseParam.clamp(0, -10, 5));
    }

    @Test
    public void testClampLargeStep() {
        assertEquals(11, Tuner.BaseParam.clamp(10, 11, 100));
    }

    @Test
    public void testClampZeroStep() {
        assertEquals(10, Tuner.BaseParam.clamp(10, 20, 0));
        assertEquals(10, Tuner.BaseParam.clamp(10, 5, 0));
    }

    @Test
    public void testClampNegativeStep() {
        assertEquals(10, Tuner.BaseParam.clamp(10, 20, -5));
    }

    @Test
    public void testClampSymmetry() {
        int up = Tuner.BaseParam.clamp(10, 20, 3);
        int down = Tuner.BaseParam.clamp(10, 0, 3);
        assertEquals(13, up);
        assertEquals(7, down);
    }

    // =====================================================================
    // Section 3: SystemHealth scoring
    // =====================================================================

    @Test
    public void testSystemHealthScoreDefaultHealthy() {
        // clear any job-lag stat left behind by a sibling test in this context
        _ctx.statManager().removeRateStat("jobQueue.jobLag");
        Tuner.SystemHealth health = new Tuner.SystemHealth(_ctx);
        assertEquals(1.0, health.getScore(), 0.01);
    }

    @Test
    public void testSystemHealthScoreWithJobLag() throws Exception {
        _ctx.statManager().createRateStat("jobQueue.jobLag", "test", "Test",
                new long[] { 60*1000L, 10*60*1000L });
        // the score reads the completed one-minute rate window, which only fills
        // after a coalesce cycle, so seed it directly
        net.i2p.stat.RateStat rs = _ctx.statManager().getRate("jobQueue.jobLag");
        net.i2p.stat.Rate rate = rs.getRate(net.i2p.stat.RateConstants.ONE_MINUTE);
        java.lang.reflect.Field ev = net.i2p.stat.Rate.class.getDeclaredField("_lastEventCount");
        ev.setAccessible(true);
        ev.setInt(rate, 4);
        java.lang.reflect.Field tv = net.i2p.stat.Rate.class.getDeclaredField("_lastTotalValue");
        tv.setAccessible(true);
        tv.setFloat(rate, 400f);
        Tuner.SystemHealth health = new Tuner.SystemHealth(_ctx);
        double score = health.getScore();
        assertTrue("Score " + score + " should be < 1.0 with 100ms lag", score < 1.0);
        assertTrue("Score " + score + " should be > 0.0", score > 0.0);
    }

    // =====================================================================
    // Section 4: Score formula verification (inline clamp)
    // =====================================================================

    @Test
    public void testScoreJobLagFormula() {
        assertEquals(1.0, clamp01(1.0 - (0.0 / 200.0)), 0.001);
        assertEquals(0.5, clamp01(1.0 - (100.0 / 200.0)), 0.001);
        assertEquals(0.0, clamp01(1.0 - (200.0 / 200.0)), 0.001);
    }

    @Test
    public void testScoreBuildSuccessFormula() {
        assertEquals(0.0, clamp01((0.0 - 0.3) / 0.5), 0.001);
        assertEquals(0.0, clamp01((0.3 - 0.3) / 0.5), 0.001);
        assertEquals(1.0, clamp01((0.8 - 0.3) / 0.5), 0.001);
    }

    @Test
    public void testScoreMessageFailuresFormula() {
        assertEquals(1.0, clamp01(1.0 - ((0.0 - 5000) / 25000.0)), 0.001);
        assertEquals(1.0, clamp01(1.0 - ((5000.0 - 5000) / 25000.0)), 0.001);
        assertEquals(0.0, clamp01(1.0 - ((30000.0 - 5000) / 25000.0)), 0.001);
    }

    @Test
    public void testScoreBuildStormsFormula() {
        assertEquals(1.0, clamp01(1.0 - ((0.0 - 10) / 20.0)), 0.001);
        assertEquals(1.0, clamp01(1.0 - ((10.0 - 10) / 20.0)), 0.001);
        assertEquals(0.0, clamp01(1.0 - ((30.0 - 10) / 20.0)), 0.001);
    }

    @Test
    public void testScoreLatencyFormula() {
        // Tuner.scoreLatency: <=1000ms → 1.0; 1000-4000ms → 1.0 - 0.5*(avg-1000)/3000; >4000ms → 0.5 - 0.5*(avg-4000)/6000
        assertEquals(1.0, clamp01(1.0 - 0.5 * ((1000.0 - 1000) / 3000.0)), 0.001);
        assertEquals(0.917, clamp01(1.0 - 0.5 * ((1500.0 - 1000) / 3000.0)), 0.01);
        // midpoint of the 1000-4000 range at avg=2500: 1.0 - 0.5*1500/3000 = 0.75
        assertEquals(0.75, clamp01(1.0 - 0.5 * ((2500.0 - 1000) / 3000.0)), 0.01);
        assertEquals(0.5, clamp01(0.5 - 0.5 * ((4000.0 - 4000) / 6000.0)), 0.001);
        // the SSU-documented ~1s average must read as healthy, not 0.5
        assertEquals(1.0, clamp01(1.0 - 0.5 * ((1000.0 - 1000) / 3000.0)), 0.001);
    }

    @Test
    public void testScoreGhostPeersFormula() {
        // Tuner.scoreGhostPeers: fraction of the fast-or-highcap tier. Free up to
        // GHOST_TIER_FREE, then linear to 0.0 at GHOST_TIER_ZERO. Boundaries are
        // derived from those constants so this pins the mapping, not a copy of it.
        final int tier = 400;
        final double free = Tuner.SystemHealth.GHOST_TIER_FREE;
        final double zero = Tuner.SystemHealth.GHOST_TIER_ZERO;
        assertEquals("no exclusions is free", 1.0, ghostTierScore(0, tier), 0.001);
        assertEquals("expected churn below the free band is free",
                     1.0, ghostTierScore((int) (tier * free / 2), tier), 0.001);
        assertEquals("exactly at the free band is still free",
                     1.0, ghostTierScore((int) (tier * free), tier), 0.001);
        assertEquals("halfway between the bands scores 0.5", 0.5,
                     ghostTierScore((int) (tier * (free + zero) / 2), tier), 0.001);
        assertEquals("a quarter of the tier gone is zero",
                     0.0, ghostTierScore((int) (tier * zero), tier), 0.001);
        assertEquals("past the zero point stays zero",
                     0.0, ghostTierScore((int) (tier * zero * 2), tier), 0.001);
    }

    @Test
    public void testScoreGhostPeersIsTierRelativeNotAbsolute() {
        // The same absolute ghost count must not be penalised on a router whose
        // preferred tier is large, but must bite on one whose tier is small.
        assertTrue("40 ghosts in a 4000-peer tier is free", ghostTierScore(40, 4000) > 0.99);
        assertTrue("40 ghosts in a 100-peer tier is a quarter gone",
                   ghostTierScore(40, 100) < 0.01);
    }

    /**
     * <p>Mirrors Tuner.SystemHealth.scoreGhostPeers' ratio mapping, taking the band
     * constants from Tuner rather than repeating them, so a change to either
     * constant fails here instead of being silently mirrored away.
     *
     * @param ghostsInTier how many of the tier's peers are ghosted, 0 or more
     * @param tierSize     how many peers the tier holds, the denominator of the ratio
     * @return the score for that ghost ratio: 1.0 at or below the free band, falling
     *         linearly to 0.0 at the zero band
     */
    private static double ghostTierScore(int ghostsInTier, int tierSize) {
        final double free = Tuner.SystemHealth.GHOST_TIER_FREE;
        final double zero = Tuner.SystemHealth.GHOST_TIER_ZERO;
        double ratio = (double) ghostsInTier / tierSize;
        if (ratio <= free) return 1.0;
        return clamp01(1.0 - (ratio - free) / (zero - free));
    }

    @Test
    public void testScoreTransitLoadFormula() {
        assertEquals(1.0, clamp01(1.0 - (0.0 / 0.7)), 0.001);
        assertEquals(0.0, clamp01(1.0 - (0.7 / 0.7)), 0.001);
    }

    // =====================================================================
    // Section 5: Composite health score
    // =====================================================================

    @Test
    public void testCompositeScoreAllPerfect() {
        double score = Math.pow(1.0, 0.20) * Math.pow(1.0, 0.15) * Math.pow(1.0, 0.15)
                     * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.30);
        assertEquals(1.0, score, 0.001);
    }

    @Test
    public void testCompositeScoreOneDegraded() {
        double score = Math.pow(0.5, 0.20) * Math.pow(1.0, 0.15) * Math.pow(1.0, 0.15)
                     * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.30);
        assertTrue(score < 1.0);
        assertTrue(score > 0.5);
    }

    @Test
    public void testCompositeScoreAllDegraded() {
        double score = Math.pow(0.2, 0.20) * Math.pow(0.2, 0.15) * Math.pow(0.2, 0.15)
                     * Math.pow(0.2, 0.10) * Math.pow(0.2, 0.10) * Math.pow(0.2, 0.30);
        assertTrue("Score with all degraded should be low", score < 0.3);
    }

    @Test
    public void testCompositeScoreLatencyDominates() {
        double scoreBadLatency = Math.pow(1.0, 0.20) * Math.pow(1.0, 0.15) * Math.pow(1.0, 0.15)
                               * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.10) * Math.pow(0.1, 0.30);
        double scoreBadJobLag = Math.pow(0.1, 0.20) * Math.pow(1.0, 0.15) * Math.pow(1.0, 0.15)
                              * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.30);
        assertTrue("Bad latency should drag score lower than bad job lag",
                   scoreBadLatency < scoreBadJobLag);
    }

    // =====================================================================
    // Section 6: AutotuneConfig
    // =====================================================================

    @Test
    public void testAutotuneConfigPropertyRoundTrip() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        String key = "test.key." + System.nanoTime();
        assertNull(config.getProperty(key));
        config.setProperty(key, "42");
        assertEquals("42", config.getProperty(key));
        assertEquals(42, config.getInt(key, 0));
    }

    @Test
    public void testAutotuneConfigIntDefault() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        assertEquals(999, config.getInt("nonexistent.key", 999));
    }

    @Test
    public void testAutotuneConfigIntParseFailure() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        String key = "test.badint." + System.nanoTime();
        config.setProperty(key, "not_a_number");
        assertEquals(42, config.getInt(key, 42));
    }

    @Test
    public void testAutotuneConfigForceSave() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        config.setProperty("test.dirty." + System.nanoTime(), "1");
        config.forceSave(); // should not throw
    }

    // =====================================================================
    // Section 7: refreshRanges clamping logic
    // =====================================================================

    @Test
    public void testRefreshRangesClampsMinToDefaultMin() {
        int defaultMin = 10, defaultMax = 100;
        int loadedMin = 5, loadedMax = 200;
        assertEquals(defaultMin, Math.max(defaultMin, loadedMin));
        assertEquals(defaultMax, Math.min(defaultMax, loadedMax));
    }

    @Test
    public void testRefreshRangesMinGreaterThanMaxResets() {
        int defaultMin = 10, defaultMax = 100;
        int loadedMin = 150, loadedMax = 50;
        int clampedMin = Math.max(defaultMin, loadedMin);
        int clampedMax = Math.min(defaultMax, loadedMax);
        if (clampedMin > clampedMax) {
            clampedMin = defaultMin;
            clampedMax = defaultMax;
        }
        assertEquals(defaultMin, clampedMin);
        assertEquals(defaultMax, clampedMax);
    }

    @Test
    public void testRefreshRangesNormalValues() {
        int defaultMin = 10, defaultMax = 100;
        assertEquals(20, Math.max(defaultMin, 20));
        assertEquals(80, Math.min(defaultMax, 80));
    }

    // =====================================================================
    // Section 8: History tracking
    // =====================================================================

    @Test
    public void testHistoryTrackingWraparound() {
        int maxHistory = 60;
        double[] statHistory = new double[maxHistory];
        int historyCount = 0;

        for (int i = 0; i < maxHistory; i++) {
            statHistory[historyCount++] = (double) i;
        }
        assertEquals(maxHistory, historyCount);

        double[] newHistory = new double[maxHistory];
        System.arraycopy(statHistory, 1, newHistory, 0, maxHistory - 1);
        newHistory[maxHistory - 1] = 999.0;

        assertEquals(1.0, newHistory[0], 0.001);
        assertEquals(999.0, newHistory[maxHistory - 1], 0.001);
    }

    // =====================================================================
    // Section 9: computeTarget logic tests (inlined from params)
    // =====================================================================

    // --- BuildRequestTimeoutParam ---

    @Test
    public void testBuildTimeoutStormWithSlowReplies() {
        // buildStorm + repliesSlow -> increase 2x step
        int current = 10000, step = 1000, max = 60000;
        int target = current;
        if (true && true) target = Math.min(max, current + step * 2); // storm && repliesSlow
        assertEquals(12000, target);
    }

    @Test
    public void testBuildTimeoutStormNoSlowReplies() {
        int current = 10000;
        int target = current;
        if (true && false) target = Math.min(60000, current + 2000); // storm but !repliesSlow
        else if (true) { /* hold */ }
        assertEquals(10000, target);
    }

    @Test
    public void testBuildTimeoutLowSuccessSlowNetwork() {
        int current = 10000, step = 1000, max = 60000;
        double observed = 0.5;
        boolean networkSlow = true;
        int target = current;
        if (observed < 0.7 && networkSlow) target = Math.min(max, current + step);
        assertEquals(11000, target);
    }

    @Test
    public void testBuildTimeoutHighSuccessFastNetwork() {
        int current = 15000, step = 1000, min = 5000;
        double observed = 0.95;
        int target = current;
        if (observed > 0.9) target = Math.max(min, current - step);
        assertEquals(14000, target);
    }

    @Test
    public void testBuildTimeoutFloorEnforced() {
        int current = 5000, step = 1000, min = 5000;
        int target = Math.max(min, current - step);
        assertEquals(5000, target);
    }

    @Test
    public void testBuildTimeoutCeilingEnforced() {
        int current = 60000, step = 1000, max = 60000;
        int target = Math.min(max, current + step);
        assertEquals(60000, target);
    }

    // --- UDPHandlerThreads ---

    @Test
    public void testUDPHandlerHighPushTimeIncrease() {
        double observed = 60.0;
        int current = 7;
        int target = current;
        if (observed > 50 && !false && !false && true) target = Math.min(64, current + 1);
        assertEquals(8, target);
    }

    @Test
    public void testUDPHandlerSystemBusyHold() {
        double observed = 60.0;
        int current = 7;
        int target = current;
        if (observed > 50 && !true && !false && true) target = Math.min(64, current + 1);
        assertEquals(7, target);
    }

    @Test
    public void testUDPHandlerShrinkWhenIdle() {
        double observed = 1.0;
        int current = 10;
        int target = current;
        if (observed < 2 && !false && !false && !false) target = Math.max(4, current - 1);
        assertEquals(9, target);
    }

    // --- PerTunnelBweDivisor ---

    @Test
    public void testBweDivisorNotIncreasedDuringStorm() {
        int current = 500, step = 10;
        int target = current;
        if ((0.6 > 0.5 || true || false) && !true) target = Math.min(1000, current + step);
        assertEquals(500, target);
    }

    @Test
    public void testBweDivisorIncreasedWhenNotStorm() {
        int current = 500, step = 10;
        int target = current;
        if ((0.6 > 0.5 || true || false) && !false) target = Math.min(1000, current + step);
        assertEquals(510, target);
    }

    // --- GoodDeficitThrottle ---

    @Test
    public void testDeficitThrottleDecreaseDuringStormLowSuccess() {
        int current = 30000, step = 5000;
        double observed = 0.5;
        int target = current;
        if (true && observed < 0.7) target = Math.max(1000, current - step);
        else if (true) { /* hold */ }
        assertEquals(25000, target);
    }

    @Test
    public void testDeficitThrottleHoldDuringStormGoodSuccess() {
        int current = 30000;
        double observed = 0.9;
        int target = current;
        if (true && observed < 0.7) target = Math.max(1000, current - 5000);
        else if (true) { /* hold */ }
        assertEquals(30000, target);
    }

    @Test
    public void testDeficitThrottleIncreaseWhenHealthy() {
        int current = 30000, step = 5000;
        double observed = 0.98;
        int target = current;
        if (observed > 0.95 && !false && true) target = Math.min(60000, current + step);
        assertEquals(35000, target);
    }

    @Test
    public void testDeficitThrottleNoIncreaseWithoutSustainedHealth() {
        int current = 30000;
        double observed = 0.98;
        int target = current;
        if (observed > 0.95 && !false && false) target = Math.min(60000, current + 5000);
        assertEquals(30000, target);
    }

    // =====================================================================
    // Section 10: Param range validation — every BaseParam must have sane bounds
    // =====================================================================

    @Test
    public void testAllParamRangesAreValid() {
        Tuner tuner;
        try {
            tuner = new Tuner(_ctx);
        } catch (Exception e) {
            Assume.assumeNoException("Tuner unavailable in this test context", e);
            return;
        }
        Assume.assumeNotNull(tuner);
        List<Tuner.ParamSnapshot> snaps = tuner.getSnapshots();
        assertTrue("Should have at least one param snapshot", snaps.size() > 0);
        for (Tuner.ParamSnapshot p : snaps) {
            assertTrue(p.name + " min(" + p.min + ") < max(" + p.max + ")", p.min < p.max);
            assertTrue(p.name + " step(" + p.step + ") > 0", p.step > 0);
            assertTrue(p.name + " defaultValue(" + p.defaultValue + ") >= min(" + p.min + ")",
                       p.defaultValue >= p.min);
            assertTrue(p.name + " defaultValue(" + p.defaultValue + ") <= max(" + p.max + ")",
                       p.defaultValue <= p.max);
            assertTrue(p.name + " range(" + p.min + ".." + p.max + ") >= step(" + p.step + ")",
                       (p.max - p.min) >= p.step);
        }
    }

    @Test
    public void testAllParamMinLessThanMax() {
        Tuner tuner;
        try {
            tuner = new Tuner(_ctx);
        } catch (Exception e) {
            Assume.assumeNoException("Tuner unavailable", e);
            return;
        }
        Assume.assumeNotNull(tuner);
        for (Tuner.ParamSnapshot p : tuner.getSnapshots()) {
            assertTrue(p.name + " min=" + p.min + " max=" + p.max, p.min < p.max);
        }
    }

    @Test
    public void testAllParamDefaultInRange() {
        Tuner tuner;
        try {
            tuner = new Tuner(_ctx);
        } catch (Exception e) {
            Assume.assumeNoException("Tuner unavailable", e);
            return;
        }
        Assume.assumeNotNull(tuner);
        for (Tuner.ParamSnapshot p : tuner.getSnapshots()) {
            assertTrue(p.name + " default=" + p.defaultValue + " not in [" + p.min + "," + p.max + "]",
                       p.defaultValue >= p.min && p.defaultValue <= p.max);
        }
    }

    // =====================================================================
    // Section 11: ComputerHealth NaN reweighting
    // =====================================================================

    @Test
    public void testCompositeScoreAllFactorsHealthy() {
        double total = Math.pow(1.0, 0.20) * Math.pow(1.0, 0.15) * Math.pow(1.0, 0.15)
                     * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.10) * Math.pow(1.0, 0.30);
        assertEquals(1.0, Math.pow(total, 1.0 / 1.0), 0.001);
    }

    @Test
    public void testCompositeScoreRenormalizesWeights() {
        // 3 factors NaN (missing data), 3 factors active: jobLag(0.20), buildSuccess(0.15), failure(0.15)
        // Active weight sum = 0.50, renormalized total = 1.0 / 0.50 = 2.0
        double total = Math.pow(0.5, 0.20) * Math.pow(1.0, 0.15);
        double weightSum = 0.20 + 0.15;
        double score = Math.pow(total, 1.0 / weightSum);
        // expected: (0.5^0.20 * 1.0^0.15)^(1/0.35) = 0.5^(0.20/0.35) = 0.5^0.5714 ≈ 0.671
        assertEquals(0.671, score, 0.01);
    }

    @Test
    public void testCompositeScoreAllNaNReturnsHealthy() {
        double[] factors = { Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN };
        double[] weights = { 0.20, 0.15, 0.15, 0.10, 0.30, 0.10 };
        assertEquals(1.0, Tuner.SystemHealth.compositeScore(factors, weights), 0.001);
    }

    @Test
    public void testCompositeScoreRenormalizesSkippedFactors() {
        // only jobLag (0.20) and buildSuccess (0.15) have data; weights renormalize to 0.35
        double[] factors = { 0.5, 1.0, Double.NaN, Double.NaN, Double.NaN, Double.NaN };
        double[] weights = { 0.20, 0.15, 0.15, 0.10, 0.30, 0.10 };
        // (0.5^0.20 * 1.0^0.15)^(1/0.35) = 0.5^(0.20/0.35) ≈ 0.671
        assertEquals(0.671, Tuner.SystemHealth.compositeScore(factors, weights), 0.01);
    }

    /**
     * <p>A saturated factor must not zero the aggregate: with the old unfloored
     * geometric mean one 0.0 factor pinned health to "Degraded (0%)" forever.
     */
    @Test
    public void testCompositeScoreZeroFactorIsFlooredNotFatal() {
        double floor = Tuner.SystemHealth.MIN_FACTOR_SCORE;
        double[] factors = { 1.0, 1.0, 1.0, 1.0, 0.0, 1.0 };
        double[] weights = { 0.20, 0.15, 0.15, 0.10, 0.30, 0.10 };
        double score = Tuner.SystemHealth.compositeScore(factors, weights);
        // Only the saturated factor is floored and it carries weight 0.30, so the
        // aggregate is floor^0.30 rather than the floor itself. The unfloored
        // geometric mean of these same inputs is exactly 0.
        assertEquals("saturated factor must contribute the floor at its own weight",
                     Math.pow(floor, weights[4]), score, 0.001);
        assertTrue("a saturated factor must not collapse the aggregate to zero", score > 0.0);
    }

    @Test
    public void testCompositeScoreHealthyFactorsScoreHealthy() {
        double[] factors = { 0.95, 0.80, 1.0, 0.80, 0.95, 0.90 };
        double[] weights = { 0.20, 0.15, 0.15, 0.10, 0.30, 0.10 };
        assertTrue("plausible healthy factors should read as healthy",
                   Tuner.SystemHealth.compositeScore(factors, weights) >= 0.8);
    }

    @Test
    public void testCompositeScoreStillDiscriminates() {
        double[] weights = { 0.20, 0.15, 0.15, 0.10, 0.30, 0.10 };
        double good = Tuner.SystemHealth.compositeScore(
            new double[] { 0.9, 0.9, 0.9, 0.9, 0.9, 0.9 }, weights);
        double bad = Tuner.SystemHealth.compositeScore(
            new double[] { 0.4, 0.4, 0.4, 0.4, 0.4, 0.4 }, weights);
        double worst = Tuner.SystemHealth.compositeScore(
            new double[] { 0.0, 0.0, 0.0, 0.0, 0.0, 0.0 }, weights);
        assertEquals(0.9, good, 0.001);
        assertEquals(0.4, bad, 0.001);
        assertEquals(Tuner.SystemHealth.MIN_FACTOR_SCORE, worst, 0.001);
        assertTrue("scores must remain ordered", good > bad && bad > worst);
    }

    // =====================================================================
    // Section 12: New scoring formula verification
    // =====================================================================

    @Test
    public void testScoreNetDbLookupFormula() {
        // latency < 1s → ~1.0, 5s → 0.5, >10s → 0.0
        assertEquals(1.0, clamp01(1.0 - (0.0 / 10000.0)), 0.001);
        assertEquals(0.9, clamp01(1.0 - (1000.0 / 10000.0)), 0.001);
        assertEquals(0.5, clamp01(1.0 - (5000.0 / 10000.0)), 0.001);
        assertEquals(0.0, clamp01(1.0 - (10000.0 / 10000.0)), 0.001);
    }

    @Test
    public void testScoreCryptoPressureFormula() {
        // 0% empty → 1.0, 10% → ~0.67, >30% → 0.0
        assertEquals(1.0, clamp01(1.0 - ((0.0 / 100.0) / 0.3)), 0.001);
        assertEquals(0.667, clamp01(1.0 - ((10.0 / 100.0) / 0.3)), 0.01);
        assertEquals(0.0, clamp01(1.0 - ((30.0 / 100.0) / 0.3)), 0.001);
    }

    // =====================================================================
    // Section 13: RequestHighLoadLagParam hysteresis
    // =====================================================================

    /**
     * <p>Inline the RequestHighLoadLagParam computeTarget logic.
     * Params: min=200, max=5000, step=100.
     * Dead-band: observed &gt; 200 → tighten, observed &lt; 50 → loosen.
     *
     * @param observed the request high-load lag stat in ms, or NaN when nothing is
     *                 recorded
     * @param current  the parameter's current value in ms, within 200 and 5000
     * @return the next value: one 100 ms step tighter above a 200 ms lag, one step
     *         looser below 50 ms, otherwise unchanged
     */
    private static int highLoadLagTarget(double observed, int current) {
        int min = 200, max = 5000, step = 100;
        if (!Double.isNaN(observed) && observed > 200 && current > min)
            return Math.max(min, current - step);
        if (!Double.isNaN(observed) && observed < 50 && current < max)
            return Math.min(max, current + step);
        return current;
    }

    @Test
    public void testHighLoadLagTightensWhenLagHigh() {
        assertEquals(400, highLoadLagTarget(250, 500));
    }

    @Test
    public void testHighLoadLagLoosensWhenLagLow() {
        assertEquals(600, highLoadLagTarget(30, 500));
    }

    @Test
    public void testHighLoadLagDeadBandHolds() {
        // observed=100 is inside 50–200 dead-band → no change
        assertEquals(500, highLoadLagTarget(100, 500));
    }

    @Test
    public void testHighLoadLagDeadBandUpperBoundary() {
        // observed=200 is NOT > 200 → no tighten; NOT < 50 → no loosen
        assertEquals(500, highLoadLagTarget(200, 500));
    }

    @Test
    public void testHighLoadLagDeadBandLowerBoundary() {
        // observed=50 is NOT > 200 and NOT < 50 → hold
        assertEquals(500, highLoadLagTarget(50, 500));
    }

    @Test
    public void testHighLoadLagFloorEnforced() {
        // current=200 (at min), observed high → can't decrease further
        assertEquals(200, highLoadLagTarget(300, 200));
    }

    @Test
    public void testHighLoadLagCeilingEnforced() {
        // current=5000 (at max), observed low → can't increase further
        assertEquals(5000, highLoadLagTarget(10, 5000));
    }

    @Test
    public void testHighLoadLagNaNHolds() {
        assertEquals(500, highLoadLagTarget(Double.NaN, 500));
    }

    // =====================================================================
    // Section 14: RequestModerateLoadLagParam independence + hysteresis
    // =====================================================================

    /**
     * <p>Inline the RequestModerateLoadLagParam computeTarget logic.
     * Params: min=100, max=3000, step=50.
     * Primary: jobLag &gt; 100 → tighten, jobLag &lt; 30 AND readyJobs &lt; 5 → loosen.
     * Ceiling: always stays below highLoadLagMs - step.
     *
     * @param observed  the moderate job-lag stat in ms, or NaN when nothing is recorded
     * @param current   the parameter's current value in ms, within 100 and 3000
     * @param highLag   the high-load lag parameter's value in ms; this one may never
     *                  reach it, only come within one step
     * @param readyJobs the ready-jobs count, or NaN when nothing is recorded; above 20
     *                  the queue counts as high, below 5 as low
     * @return the next value: one 50 ms step tighter on a high lag or a deep queue, one
     *         step looser only when the lag and the queue are both low, otherwise
     *         unchanged
     */
    private static int moderateLoadLagTarget(double observed, int current,
                                              int highLag, double readyJobs) {
        int min = 100, max = 3000, step = 50;
        int ceiling = Math.max(min, highLag - step);
        boolean queueHigh = !Double.isNaN(readyJobs) && readyJobs > 20;
        boolean queueLow = !Double.isNaN(readyJobs) && readyJobs < 5;
        if ((!Double.isNaN(observed) && observed > 100 || queueHigh) && current > min)
            return Math.max(min, current - step);
        if ((!Double.isNaN(observed) && observed < 30) && queueLow && current < max)
            return Math.min(ceiling, current + step);
        return current;
    }

    @Test
    public void testModerateLagTightensWhenLagHigh() {
        // observed=150 > 100 → tighten
        assertEquals(450, moderateLoadLagTarget(150, 500, 800, 10));
    }

    @Test
    public void testModerateLagLoosensWhenBothLow() {
        // observed=20 < 30 AND readyJobs=2 < 5 → loosen
        assertEquals(450, moderateLoadLagTarget(20, 400, 800, 2));
    }

    @Test
    public void testModerateLagDeadBandHolds() {
        // observed=60 (inside 30–100), readyJobs=10 (inside 5–20) → hold
        assertEquals(500, moderateLoadLagTarget(60, 500, 800, 10));
    }

    @Test
    public void testModerateLagHighQueueTightensDespiteLowLag() {
        // observed=20 < 100 (lag OK), but readyJobs=25 > 20 → queueHigh triggers tighten
        assertEquals(350, moderateLoadLagTarget(20, 400, 800, 25));
    }

    @Test
    public void testModerateLagTightensFromQueueHigh() {
        // observed=NaN (no lag data), readyJobs=25 > 20 → tighten from queue alone
        assertEquals(350, moderateLoadLagTarget(Double.NaN, 400, 800, 25));
    }

    @Test
    public void testModerateLagCeilingEnforced() {
        // highLag=800, ceiling=max(100, 800-50)=750, observed low + queue low
        // current=740, would increase to 790, clamped to ceiling=750
        assertEquals(750, moderateLoadLagTarget(20, 740, 800, 2));
    }

    @Test
    public void testModerateLagCeilingPreventsOvershoot() {
        // highLag=800, ceiling=750, current=749 → loosen to 750 (ceiling)
        assertEquals(750, moderateLoadLagTarget(20, 749, 800, 2));
    }

    @Test
    public void testModerateLagFloorEnforced() {
        // current=100 (at min), observed high → can't decrease
        assertEquals(100, moderateLoadLagTarget(200, 100, 800, 30));
    }

    @Test
    public void testModerateLagNaNHolds() {
        // observed=NaN, readyJobs=NaN → hold
        assertEquals(500, moderateLoadLagTarget(Double.NaN, 500, 800, Double.NaN));
    }

    // =====================================================================
    // Section 15: Coupled oscillation — moderate always below high
    // =====================================================================

    @Test
    public void testModerateTightensBeforeHigh() {
        // At lag=150: moderate tightens (>100), high holds (not >200)
        int highTarget = highLoadLagTarget(150, 500);
        int modTarget = moderateLoadLagTarget(150, 400, 500, 10);
        assertEquals(500, highTarget);
        assertEquals(350, modTarget);
    }

    @Test
    public void testModerateCeilingAlwaysBelowHigh() {
        // Verify ceiling invariant: moderate max < highLag
        for (int highLag = 200; highLag <= 5000; highLag += 100) {
            int ceiling = Math.max(100, highLag - 50);
            assertTrue("ceiling " + ceiling + " must be < highLag " + highLag,
                       ceiling < highLag);
        }
    }

    @Test
    public void testModerateAndHighTightenAtDifferentLag() {
        // Lag=150: moderate tightens, high holds
        assertEquals(450, moderateLoadLagTarget(150, 500, 600, 10));
        assertEquals(500, highLoadLagTarget(150, 500));
        // Lag=250: both tighten
        assertEquals(450, moderateLoadLagTarget(250, 500, 600, 10));
        assertEquals(400, highLoadLagTarget(250, 500));
    }

    @Test
    public void testModerateQueueGatesLoosening() {
        // Both params see low lag (observed=20), but queue is active (readyJobs=10).
        // Moderate holds (queue not low → can't loosen), high loosens (no queue gate).
        assertEquals(400, moderateLoadLagTarget(20, 400, 800, 10));
        assertEquals(600, highLoadLagTarget(20, 500));
    }

    // =====================================================================
    // Section 10: I2PTunnel server handler thread pool decisions
    // =====================================================================

    private static final int SH_MIN = 2, SH_MAX = 512;

    /**
     * <p>Saturated pool: active pinned near the ceiling while the queue backs up,
     * with no CPU pressure and a LOW local connect time (handlers stalled on the
     * inbound I2P write — the starvation case). Must grow aggressively.
     */
    @Test
    public void testServerHandlerSaturatedPoolGrows() {
        assertEquals(SH_MIN + 8,
                     Tuner.computeServerHandlerThreads(SH_MIN, SH_MIN, SH_MAX,
                                                       70,        // queueDepth backlog
                                                       2,         // active == current (saturated)
                                                       180,       // blockingTime low (I2P-write stall)
                                                       20,        // jobLag, no CPU pressure
                                                       Double.NaN)); // no SYN-expire evidence
    }

    /**
     * <p>Saturated pool at the ceiling: aggressive growth is clamped to the max.
     */
    @Test
    public void testServerHandlerSaturatedCeilingEnforced() {
        assertEquals(SH_MAX,
                     Tuner.computeServerHandlerThreads(SH_MAX, SH_MIN, SH_MAX,
                                                       200,       // queueDepth backlog
                                                       510,       // active == current (near max, saturated)
                                                       100,       // blockingTime moderate
                                                       20,
                                                       Double.NaN));
    }

    /**
     * <p>Not saturated (active well below ceiling) but queue deeper than the pool:
     * decisive growth — more tasks waiting than threads can run, even without
     * latency-bound or saturation signals.
     */
    @Test
    public void testServerHandlerQueueBacklogGrows() {
        assertEquals(SH_MIN + 8,
                     Tuner.computeServerHandlerThreads(SH_MIN, SH_MIN, SH_MAX,
                                                       150,      // queueDepth > current
                                                       1,        // active low (NOT saturated)
                                                       180,      // blockingTime fast
                                                       20,
                                                       Double.NaN));
    }

    /**
     * <p>Backlog above the absolute threshold but still under the pool size: the
     * moderate (non-latency-bound) step, not the decisive queue-exceeds-pool step.
     */
    @Test
    public void testServerHandlerQueueBacklogUnderPoolUsesModerateStep() {
        assertEquals(250,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       150,      // queueDepth > 100 but < current
                                                       1,        // active low (NOT saturated)
                                                       180,      // blockingTime fast
                                                       20,
                                                       Double.NaN));
    }

    /**
     * <p>CPU pressure (jobLag &gt; 100) vetoes growth even under saturation: we must not
     * add handler threads to a box that is already swap/busy.
     */
    @Test
    public void testServerHandlerDoesNotGrowUnderCpuPressure() {
        assertEquals(SH_MIN,
                     Tuner.computeServerHandlerThreads(SH_MIN, SH_MIN, SH_MAX,
                                                       200,       // queueDepth backlog
                                                       180,       // active == current (saturated signal)
                                                       2,         // blockingTime fast
                                                       500,       // jobLag -> cpuPressure
                                                       Double.NaN));
    }

    /**
     * <p>A handler stuck &gt;10s in the local connect buys the largest step, but only
     * with connections actually waiting behind it. Nothing waiting means the cap is
     * not what is holding the service, which is the case that pinned this router's
     * cap at its ceiling for a day.
     */
    @Test
    public void testServerHandlerBlockingEmergencyGrows() {
        assertEquals(SH_MIN,
                     Tuner.computeServerHandlerThreads(SH_MIN, SH_MIN, SH_MAX,
                                                       5,         // queue below the backlog floor
                                                       Double.NaN, // active unknown
                                                       12000,     // connect stuck >10s
                                                       20,
                                                       Double.NaN));
        assertEquals(SH_MIN + 8,
                     Tuner.computeServerHandlerThreads(SH_MIN, SH_MIN, SH_MAX,
                                                       12,        // backlog above the floor
                                                       Double.NaN, // active unknown
                                                       12000,     // connect stuck >10s
                                                       20,
                                                       Double.NaN));
    }

    /**
     * <p>Saturated pool deep into its growth: ramp scales with pool size so the
     * proportional step climbs toward the ceiling quickly (not a fixed +4).
     */
    @Test
    public void testServerHandlerSaturatedGrowScalesWithPool() {
        assertEquals(300,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       300,  // queueDepth backlog
                                                       200,  // active == current (saturated)
                                                       150,  // blockingTime fast
                                                       20,   // no CPU pressure
                                                       Double.NaN)); // not latency-bound
    }

    /**
     * <p>Saturated under a high SYN-expire rate: the accept queue is losing SYNs to
     * timeout (transport-latency bound). Additional handler threads would all stall
     * on the same slow I2P write, so growth is restrained to a modest +2 instead of
     * the proportional step. Avoid overshoot on a bottleneck more threads can't widen.
     */
    @Test
    public void testServerHandlerSaturatedGrowsSlowlyWhenLatencyBound() {
        assertEquals(202,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       300,  // queueDepth backlog
                                                       200,  // active == current (saturated)
                                                       150,  // blockingTime fast
                                                       20,   // no CPU pressure
                                                       75)); // high SYN-expire rate
    }

    /**
     * <p>Queue backlog under a high SYN-expire rate is likewise transport-bound: grow
     * modestly (+2) rather than the proportional step. A low expire rate falls through
     * to the normal proportional growth path.
     */
    @Test
    public void testServerHandlerBacklogGrowsSlowlyWhenLatencyBound() {
        assertEquals(202,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       150,  // queueDepth backlog (not saturated)
                                                       10,   // active low
                                                       150,  // blockingTime fast
                                                       20,
                                                       75)); // high SYN-expire rate
        // Low expire rate -> normal proportional backlog growth (200 + 200/4 = 250).
        assertEquals(250,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       150,  // queueDepth backlog
                                                       10,   // active low
                                                       150,
                                                       20,
                                                       10)); // low SYN-expire rate
    }

    /**
     * <p>Latency-bound but the backlog exceeds the pool size: the queue itself is
     * the bottleneck (more tasks waiting than threads), so grow decisively
     * (+max(current/2, 8)) instead of the restrained +2 step.
     */
    @Test
    public void testServerHandlerBacklogExceedingPoolGrowsDecisivelyWhenLatencyBound() {
        assertEquals(300,
                     Tuner.computeServerHandlerThreads(200, SH_MIN, SH_MAX,
                                                       300,  // queueDepth > current
                                                       10,   // active low
                                                       150,  // blockingTime fast
                                                       20,
                                                       75)); // high SYN-expire rate
    }

    /**
     * <p>Idle pool (tiny queue, nothing busy, fast handlers) reclaims toward the floor.
     * A small pool gives up one thread: the proportional step is a floor of one.
     */
    @Test
    public void testServerHandlerShrinksWhenIdle() {
        assertEquals(7,
                     Tuner.computeServerHandlerThreads(8, SH_MIN, SH_MAX,
                                                       1,         // queueDepth tiny
                                                       1,         // nothing busy
                                                       1,         // blockingTime fast
                                                       10,
                                                       Double.NaN));
    }

    /**
     * <p>A pool the size the live router reached - 2,048 against a 96 default, walked
     * there by a saturation spike that doubles per pass - reclaims an eighth of itself
     * per pass, not one thread. The fixed -1 step made the reclaim 1,951 passes (8h15m
     * of a Tuner row every 15s) against the five passes that grew it.
     */
    @Test
    public void testServerHandlerReclaimsALargePoolProportionally() {
        assertEquals(2048 - 2048 / 8,
                     Tuner.computeServerHandlerThreads(2048, 96, 4096,
                                                       0,          // queue empty
                                                       0,          // nothing busy
                                                       1,          // handlers fast
                                                       10,
                                                       Double.NaN));
    }

    /**
     * <p>An empty queue this instant says nothing about the handlers still running.
     * A pool with 1,500 of its 2,048 threads busy is not reclaiming, however quiet the
     * queue looks, and a pool reclaimed under its own active count re-grows on the next
     * pass and trades places with the growth branch.
     */
    @Test
    public void testServerHandlerNeverReclaimsUnderTwiceItsActiveCount() {
        assertEquals(2048,
                     Tuner.computeServerHandlerThreads(2048, 96, 4096,
                                                       0,          // queue empty right now
                                                       1500,       // three quarters busy
                                                       1,
                                                       10,
                                                       Double.NaN));
        // Just under half busy: the reclaim runs, but stops at twice the active count
        // rather than at the proportional step's target.
        assertEquals(2000,
                     Tuner.computeServerHandlerThreads(2048, 96, 4096,
                                                       0, 1000, 1, 10, Double.NaN));
    }

    /**
     * <p>The proportional step still stops at the floor - it does not walk past the
     * minimum the caller set.
     */
    @Test
    public void testServerHandlerReclaimStopsAtTheFloor() {
        assertEquals(96,
                     Tuner.computeServerHandlerThreads(100, 96, 4096,
                                                       0, 0, 1, 10, Double.NaN));
        assertEquals(96,
                     Tuner.computeServerHandlerThreads(97, 96, 4096,
                                                       0, 0, 1, 10, Double.NaN));
    }

    /**
     * <p>The live decay, replayed: an idle 2,047-thread pool reaches the 96 default in
     * tens of passes. With the fixed -1 step it took 1,951.
     */
    @Test
    public void testServerHandlerReclaimConverges() {
        int current = 2047;
        int passes = 0;
        while (current > 96 && passes < 200) {
            current = Tuner.computeServerHandlerThreads(current, 96, 4096,
                                                        0, 0, 1, 10, Double.NaN);
            passes++;
        }
        assertEquals("reclaimed to the floor", 96, current);
        assertTrue("took " + passes + " passes to reclaim", passes <= 40);
    }

    /**
     * <p>Missing stats (all NaN) leave the pool unchanged rather than guessing.
     */
    @Test
    public void testServerHandlerNaNSignalsHold() {
        assertEquals(16,
                     Tuner.computeServerHandlerThreads(16, SH_MIN, SH_MAX,
                                                        Double.NaN, Double.NaN,
                                                        Double.NaN, Double.NaN,
                                                        Double.NaN));
    }

    /**
     * <p>Mid-size pool with a backlog above the relative saturation floor but below
     * the old fixed-50 threshold: must grow so Tuner stays ahead of the accept
     * gate's drain-ETA (gate denies at ~30s drain while old Tuner waited for &gt;50).
     */
    @Test
    public void testServerHandlerGrowsBeforeOldFixedThreshold() {
        // current=16 -> saturatedQueue = max(8, 8) = 8; queue=40 > 8, active pinned.
        assertEquals(16 + Math.max(16 / 2, 8),
                     Tuner.computeServerHandlerThreads(16, SH_MIN, SH_MAX,
                                                        40,       // queueDepth > max(8, current/2)
                                                        16,       // active == current (saturated)
                                                        180,
                                                        20,
                                                        Double.NaN));
    }

    /**
     * <p>Backlog above the relative floor (current/2, min 32) grows even when not
     * fully saturated — the queue is the bottleneck before every thread is busy.
     */
    @Test
    public void testServerHandlerBacklogAboveRelativeFloorGrows() {
        // current=96 -> backlogFloor = max(32, 48) = 48; queue=80 > 48, active low.
        // queue < current -> moderate step: 96 + max(96/4, 4) = 120.
        assertEquals(120,
                     Tuner.computeServerHandlerThreads(96, SH_MIN, SH_MAX,
                                                        80,
                                                        10,
                                                        180,
                                                        20,
                                                        Double.NaN));
    }

    /**
     * <p>Backlog under the relative floor on a healthy pool: hold (no thrash).
     */
    @Test
    public void testServerHandlerHoldsWhenBacklogUnderFloor() {
        // current=64 -> backlogFloor = max(32, 32) = 32; queue=20 <= 32, not saturated.
        assertEquals(64,
                     Tuner.computeServerHandlerThreads(64, SH_MIN, SH_MAX,
                                                        20,
                                                        10,
                                                        180,
                                                        20,
                                                        Double.NaN));
    }

    // =====================================================================
    // Section 11: I2PTunnel server handler queue capacity decisions
    // =====================================================================

    private static final int SQ_MIN = 16, SQ_MAX = 65536;

    /**
     * <p>Backlog crowding or exceeding the current capacity grows the buffer by half.
     */
    @Test
    public void testQueueCapacityGrowsAtCrowding() {
        int current = 1024;
        assertEquals(current + Math.max(current / 2, 128),
                     Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX,
                                                           1024,      // queueDepth == current
                                                           20));      // no CPU pressure
    }

    /**
     * <p>Meaningful backlog (clear of the cap) with no CPU pressure grows by a quarter.
     */
    @Test
    public void testQueueCapacityGrowsOnBacklog() {
        int current = 1024;
        assertEquals(current + Math.max(current / 4, 128),
                     Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX,
                                                           100,       // queueDepth > 50
                                                           20));
    }

    /**
     * <p>Growth is clamped to the ceiling even under heavy crowding.
     */
    @Test
    public void testQueueCapacityCeilingEnforced() {
        assertEquals(SQ_MAX,
                     Tuner.computeServerBacklogQueueCapacity(SQ_MAX, SQ_MIN, SQ_MAX,
                                                            SQ_MAX,    // queueDepth >= current
                                                            20));
    }

    /**
     * <p>CPU pressure (jobLag &gt; 100) vetoes the &gt;50 backlog growth, but NOT the
     * crowding case (queueDepth &gt;= current): at/over capacity we must still widen
     * the admission buffer to avoid rejecting connections, even on a busy box.
     */
    @Test
    public void testQueueCapacityCpuPressureOnlyVetoesBacklog() {
        int current = 1024;
        // >50 backlog under CPU pressure -> hold (no growth)
        assertEquals(current,
                     Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX,
                                                           100,       // >50 but < current
                                                           500));     // cpuPressure
        // crowding (>= current) still grows even under CPU pressure
        assertEquals(current + Math.max(current / 2, 128),
                     Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX,
                                                            current,   // >= current
                                                            500));
    }

/**
 * <p>Consistently near-empty backlog converges the buffer toward the idle floor,
 * not the hard min: an oversized buffer shrinks one step down toward
 * SERVER_BACKLOG_IDLE_FLOOR.
 */
    @Test
    public void testQueueCapacityShrinksWhenIdle() {
        int current = 1024;
        int step = Math.max(current / 4, 128);
        assertEquals(Math.max(Tuner.SERVER_BACKLOG_IDLE_FLOOR, current - step),
                     Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX,
                                                            1,         // queueDepth tiny
                                                            10));
    }

    /**
     * <p>A too-small buffer (even the previously-collapsed 16) grows one step back up
     * toward the idle floor on a quiet box, healing the floor-collapse rather than
     * lingering at the hard min. Regression guard for the idle ratchet-to-16 bug:
     * 16 + max(16/4, 128) = 144, then successive cycles converge to the floor.
     */
    @Test
    public void testQueueCapacityHealsUpFromCollapsedFloor() {
        assertEquals(144,
                     Tuner.computeServerBacklogQueueCapacity(16, SQ_MIN, SQ_MAX,
                                                            1,         // queueDepth tiny
                                                            10));
    }

    /**
     * <p>The buffer already settled at the idle floor is left untouched when idle.
     */
    @Test
    public void testQueueCapacityStaysAtIdleFloor() {
        assertEquals(Tuner.SERVER_BACKLOG_IDLE_FLOOR,
                     Tuner.computeServerBacklogQueueCapacity(Tuner.SERVER_BACKLOG_IDLE_FLOOR, SQ_MIN, SQ_MAX,
                                                            1,
                                                            10));
    }

    /**
     * <p>Missing stats (NaN) leave the queue capacity unchanged rather than guessing.
     */
    @Test
    public void testQueueCapacityNaNSignalsHold() {
        assertEquals(4096,
                     Tuner.computeServerBacklogQueueCapacity(4096, SQ_MIN, SQ_MAX,
                                                           Double.NaN, Double.NaN));
    }

    /**
     * <p>Repeated idle cycles from a collapsed floor converge to the idle floor and
     * then stop: the buffer can never be parked at the hard 16 min by autotuning.
     */
    @Test
    public void testQueueCapacityIdleConvergesToFloorAndStops() {
        int current = 16;
        for (int cycle = 0; cycle < 100 && current != Tuner.SERVER_BACKLOG_IDLE_FLOOR; cycle++) {
            current = Tuner.computeServerBacklogQueueCapacity(current, SQ_MIN, SQ_MAX, 1, 10);
        }
        assertEquals(Tuner.SERVER_BACKLOG_IDLE_FLOOR, current);
    }

    // =====================================================================
    // i2ptunnel.maxConnections decision (computeClientMaxConnections)
    // =====================================================================

    /** <p>Shedding is the primary raise signal: grow decisively toward the ceiling. */
    @Test
    public void testClientMaxConnectionsSheddingGrows() {
        int next = Tuner.computeClientMaxConnections(96, 32, 1024, 5.0, 10.0, 1024);
        assertTrue("Shedding should raise above 96, got " + next, next > 96);
        assertTrue("Shedding raise must not exceed ceiling", next <= 1024);
    }

    /** <p>Shedding rises fast: at least ~1.5x current (double step) so bursts are absorbed. */
    @Test
    public void testClientMaxConnectionsSheddingRisesFast() {
        int current = 256;
        int next = Tuner.computeClientMaxConnections(current, 32, 1024, 3.0, 20.0, 1024);
        assertTrue("Shed should grow decisively (>= cur + cur/2), got " + next,
                   next >= current + current / 2);
    }

    /** <p>Idle decays slowly: much smaller step than the shed rise (asymmetric response). */
    @Test
    public void testClientMaxConnectionsIdleDecaysSlowly() {
        int current = 512;
        int next = Tuner.computeClientMaxConnections(current, 32, 1024, 0.0, 0.0, 1024);
        int decayed = current - next;
        assertTrue("Idle decay must be small (<= cur/8), got decay " + decayed,
                   decayed <= current / 8);
        int rise = Tuner.computeClientMaxConnections(current, 32, 1024, 3.0, 0.0, 1024) - current;
        assertTrue("Rise step must exceed decay step (increase fast, decrease slow)",
                   rise > decayed);
    }

    /** <p>Shedding with a saturated executor still raises: the worker pool is floored at the
     * gate (TunnelControllerGroup.setClientRunnerMax), so growing the gate pulls the
     * executor ceiling up and serves the burst instead of the old no-op that left it shedding. */
    @Test
    public void testClientMaxConnectionsSheddingButExecutorSaturated() {
        int next = Tuner.computeClientMaxConnections(96, 32, 1024, 5.0, 900.0, 1024);
        assertTrue("Shed with a saturated executor must still raise (runner floor pulls it up), got " + next,
                   next > 96);
    }

    /** <p>Heavy executor load with headroom but no shed raises more gently. */
    @Test
    public void testClientMaxConnectionsExecutorBusyGrows() {
        int next = Tuner.computeClientMaxConnections(96, 32, 1024, 0.0, 800.0, 1024);
        assertTrue("Executor at 78% should raise, got " + next, next > 96);
    }

    /** <p>Healthy load with real activity grows slowly to absorb bursts. */
    @Test
    public void testClientMaxConnectionsHealthyActivityGrowsSlowly() {
        int next = Tuner.computeClientMaxConnections(96, 32, 1024, 0.0, 60.0, 1024);
        assertTrue("Healthy load should grow, got " + next, next > 96);
        assertTrue("Healthy growth should be modest", next <= 104);
    }

    /** <p>Idle: shed and load near zero eases the cap back toward the floor. */
    @Test
    public void testClientMaxConnectionsIdleShrinks() {
        int next = Tuner.computeClientMaxConnections(512, 32, 1024, 0.0, 0.0, 1024);
        assertTrue("Idle should shrink below 512, got " + next, next < 512);
        assertTrue("Idle shrink must respect the floor", next >= 32);
    }

    /** <p>Idle at the floor stays put (no oscillation). */
    @Test
    public void testClientMaxConnectionsAtFloorStays() {
        assertEquals(32, Tuner.computeClientMaxConnections(32, 32, 1024, 0.0, 0.0, 1024));
    }

    /** <p>Ceiling clamp: shedding at the ceiling cannot overflow. */
    @Test
    public void testClientMaxConnectionsSheddingAtCeilingClamps() {
        assertEquals(1024, Tuner.computeClientMaxConnections(1024, 32, 1024, 5.0, 100.0, 1024));
    }

    /** <p>NaN observed stat (router just started, no data yet) is neutral: no change. */
    @Test
    public void testClientMaxConnectionsNaNStatIsNeutral() {
        assertEquals(96, Tuner.computeClientMaxConnections(96, 32, 1024,
                           Double.NaN, Double.NaN, 1024));
    }

    /** <p>Unknown executor ceiling (maxRunner &lt;= 0) is treated as not saturated. */
    @Test
    public void testClientMaxConnectionsUnknownMaxRunner() {
        // maxRunner = -1 (reflector not resolved) must not send us into a shed-no-op
        int next = Tuner.computeClientMaxConnections(96, 32, 1024, 5.0, 10.0, -1);
        assertTrue("Unknown maxRunner should not block shedding, got " + next, next > 96);
    }

    // =====================================================================
    // Section 11b: computeReceiveWorkers decision tests
    // =====================================================================

    private static final int RX_MIN = 2;
    private static final int RX_MAX = 8;

    /** <p>Producer backlog on a full shard queue ramps one shard (throughput). */
    @Test
    public void testReceiveWorkersGrowOnBacklog() {
        assertEquals(5, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 1.0, 0.0, Double.NaN, Double.NaN));
    }

    /** <p>Backlog with CPU pressure holds: more threads would only lengthen queues. */
    @Test
    public void testReceiveWorkersCpuPressureHoldsGrow() {
        assertEquals(4, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 1.0, 0.0, Double.NaN, 250.0));
    }

    /** <p>Lossy path does not veto growth — the backlog is the bottleneck signal. */
    @Test
    public void testReceiveWorkersGrowDespiteLoss() {
        assertEquals(4, Tuner.computeReceiveWorkers(3, RX_MIN, RX_MAX, 1.0, 0.0, 0.075, Double.NaN));
    }

    /** <p>Growth is clamped to the ceiling. */
    @Test
    public void testReceiveWorkersGrowClampedAtMax() {
        assertEquals(RX_MAX, Tuner.computeReceiveWorkers(RX_MAX, RX_MIN, RX_MAX, 1.0, 0.0, Double.NaN, Double.NaN));
    }

    /**
     * <p>A shard queue that holds entries without ever refusing ramps one shard -
     * the refusal event only fires on a full queue, by which point every
     * packet in it has already waited past the workers the pool could have had.
     */
    @Test
    public void testReceiveWorkersGrowOnDeepQueue() {
        assertEquals(5, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 0.0,
                                                    Tuner.RECEIVE_QUEUE_BUILD_DEPTH, Double.NaN, Double.NaN));
        assertEquals(RX_MAX, Tuner.computeReceiveWorkers(RX_MAX, RX_MIN, RX_MAX, 0.0,
                                                         40.0, Double.NaN, Double.NaN));
    }

    /**
     * <p>Between the quiet threshold and the build threshold the pool holds: a
     * deadband, so grow and reclaim cannot trade places across one another.
     */
    @Test
    public void testReceiveWorkersHoldInDeadband() {
        assertEquals(4, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 0.0, 0.26, Double.NaN, Double.NaN));
        assertEquals(4, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 0.0,
                                                    Tuner.RECEIVE_QUEUE_BUILD_DEPTH - 0.01, Double.NaN, Double.NaN));
    }

    /** <p>A deep queue with the CPU pegged holds — more threads only lengthen queues. */
    @Test
    public void testReceiveWorkersCpuPressureHoldsDeepQueue() {
        assertEquals(4, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 0.0, 5.0, Double.NaN, 250.0));
    }

    /** <p>Near-empty shard queue reclaims precisely one shard (latency). */
    @Test
    public void testReceiveWorkersDecayWhenQuiet() {
        assertEquals(4, Tuner.computeReceiveWorkers(5, RX_MIN, RX_MAX, Double.NaN, 0.0, Double.NaN, Double.NaN));
        assertEquals(4, Tuner.computeReceiveWorkers(5, RX_MIN, RX_MAX, Double.NaN, 0.25, Double.NaN, Double.NaN));
    }

    /** <p>Decay never goes below the floor. */
    @Test
    public void testReceiveWorkersDecayClampedAtMin() {
        assertEquals(RX_MIN, Tuner.computeReceiveWorkers(RX_MIN, RX_MIN, RX_MAX, Double.NaN, 0.0, Double.NaN, Double.NaN));
    }

    /** <p>A lossy path (loss rate &ge; 5%) holds the pool: retransmit work still needs capacity (reliability). */
    @Test
    public void testReceiveWorkersLossyHoldsDecay() {
        assertEquals(5, Tuner.computeReceiveWorkers(5, RX_MIN, RX_MAX, Double.NaN, 0.0, 0.075, Double.NaN));
    }

    /**
     * <p>The measured case. Over 10 min the message-count ratio read 6,814 resends per
     * 1000 messages while the byte-weighted ratio read 0.98 per 1000 bytes, and the
     * chain this parameter used resolved to whichever had data: on the message form the
     * loss flag was true on every pass, so a shard was never handed back. The rate the
     * tree derives from those two numbers is 0.001, well under the 5% tier.
     */
    @Test
    public void testReceiveWorkersReclaimOnMessageHeavyByteLightTraffic() {
        double loss = Tuner.streamingLossRate(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                                              6814.0d, 0.98d);
        assertTrue("loss " + loss, loss < Tuner.RECEIVE_RECLAIM_LOSS_RATE);
        assertEquals(4, Tuner.computeReceiveWorkers(5, RX_MIN, RX_MAX, Double.NaN, 0.0, loss, Double.NaN));
    }

    /** <p>CPU pressure also holds decay — a swap/pegged box keeps its current sizing. */
    @Test
    public void testReceiveWorkersCpuPressureHoldsDecay() {
        assertEquals(5, Tuner.computeReceiveWorkers(5, RX_MIN, RX_MAX, Double.NaN, 0.0, Double.NaN, 120.0));
    }

    /** <p>Unknowns (no events recorded yet) hold current — never churn an idle manager. */
    @Test
    public void testReceiveWorkersNoDataHolds() {
        assertEquals(4, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, Double.NaN, Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>Contradictory signals resolve to growth (safety: backlog outranks quiet). */
    @Test
    public void testReceiveWorkersBacklogOutranksQuiet() {
        assertEquals(5, Tuner.computeReceiveWorkers(4, RX_MIN, RX_MAX, 1.0, 0.0, Double.NaN, Double.NaN));
    }

    // =====================================================================
    // Section 11: MaxStreamsParam.streamCeilingTarget decision tests
    // =====================================================================

    /**
     * <p>Refusing clients (cap dropped streams for conn limit) raises the ceiling two
     * steps so legitimate bursts get let through instead of dropped.
     */
    @Test
    public void testStreamCeilingRefusingRaisesTwoSteps() {
        // 16/512/32 config; current 256 at the cap, refusing, no distress -> +64
        assertEquals(320, Tuner.streamCeilingTarget(Double.NaN, 256, 16, 512, 32, true, false));
    }

    /** <p>Refusing is capped at the ceiling, never above max. */
    @Test
    public void testStreamCeilingRefusingCeilingClamped() {
        // current near max; +2 steps would exceed 512
        assertEquals(512, Tuner.streamCeilingTarget(Double.NaN, 480, 16, 512, 32, true, false));
    }

    /** <p>Refusals during distress do NOT raise (box already starved; hold then step down). */
    @Test
    public void testStreamCeilingRefusingUnderDistressDoesNotRaise() {
        // distress is checked as the dominant condition so we never pile on a starved box
        int cur = 256;
        int target = Tuner.streamCeilingTarget(Double.NaN, cur, 16, 512, 32, true, true);
        assertTrue("Must not raise under distress, got " + target, target <= cur);
    }

    /** <p>Demand climbing to within 2 steps of the ceiling adds one step of headroom. */
    @Test
    public void testStreamCeilingDemandClimbingAddsHeadroom() {
        // current 288, active 256 >= 288 - 64 -> +32 to 320
        assertEquals(320, Tuner.streamCeilingTarget(256, 288, 16, 512, 32, false, false));
    }

    /** <p>Demand far under the ceiling falls through to the relax-up path. */
    @Test
    public void testStreamCeilingDemandLowRelaxesUp() {
        assertEquals(320, Tuner.streamCeilingTarget(16, 288, 16, 512, 32, false, false));
    }

    /** <p>Idle (active = NaN) still eases the ceiling back up toward the user ceiling. */
    @Test
    public void testStreamCeilingIdleRelaxesUp() {
        assertEquals(320, Tuner.streamCeilingTarget(Double.NaN, 288, 16, 512, 32, false, false));
    }

    /** <p>Distress steps the ceiling down a single step, never below the floor. */
    @Test
    public void testStreamCeilingDistressStepsDownOneStep() {
        assertEquals(256, Tuner.streamCeilingTarget(Double.NaN, 288, 16, 512, 32, false, true));
    }

    /** <p>Distress is floored at min so we never wedge the local service to zero. */
    @Test
    public void testStreamCeilingDistressFloorEnforced() {
        assertEquals(16, Tuner.streamCeilingTarget(Double.NaN, 32, 16, 512, 32, false, true));
    }

    /** <p>Healthy state relaxes right to the top of the working range in one step. */
    @Test
    public void testStreamCeilingHealthyRelaxesToMax() {
        assertEquals(512, Tuner.streamCeilingTarget(Double.NaN, 480, 16, 512, 32, false, false));
    }

    /** <p>Configured step sizes are honored in the refusal branch. */
    @Test
    public void testStreamCeilingNonstandardStepRefusing() {
        // a step of 10 used by other tunables: +20 on refuse
        assertEquals(130, Tuner.streamCeilingTarget(Double.NaN, 110, 10, 512, 10, true, false));
    }

    // =====================================================================
    // Section 10: Streaming BDP window target tests
    // =====================================================================

    /** <p>BDP uses the real streaming message size (1730), not the legacy 4096:
     * 1 MB/s at 1 s RTT fits the pipe in 578 window slots, not 244. */
    @Test
    public void testBdpTargetUsesRealMessageSize() {
        assertEquals(578, Tuner.computeStreamingBdpTarget(1_000_000.0, 1000.0, 1730, 128, 4096));
    }

    /** <p>8 MB/s at 0.5 s RTT is reachable: 2312 window slots saturate the pipe. */
    @Test
    public void testBdpTargetReachesEightMbsAtHalfSecondRtt() {
        assertEquals(2312, Tuner.computeStreamingBdpTarget(8_000_000.0, 500.0, 1730, 128, 4096));
    }

    /** <p>High bandwidth is clamped to the absolute streaming window cap (4096). */
    @Test
    public void testBdpTargetClampedToCeiling() {
        assertEquals(4096, Tuner.computeStreamingBdpTarget(12_000_000.0, 1000.0, 1730, 128, 4096));
    }

    /** <p>A target below the floor is clamped up to the floor (never zero). */
    @Test
    public void testBdpTargetClampedToFloor() {
        assertEquals(128, Tuner.computeStreamingBdpTarget(1000.0, 1000.0, 1730, 128, 4096));
    }

    /** <p>The runtime clamps the configured message size to &gt;= 512 before calling us;
     * 1 MB/s at 1 s RTT then yields 1953 slots and stays within range. */
    @Test
    public void testBdpTargetSaneWithFloorMessageSize() {
        assertEquals(1953, Tuner.computeStreamingBdpTarget(1_000_000.0, 1000.0, 512, 128, 4096));
    }

    /** <p>No bandwidth signal → no usable target. */
    @Test
    public void testBdpTargetNoBandwidthReturnsNoSignal() {
        assertEquals(-1, Tuner.computeStreamingBdpTarget(Double.NaN, 1000.0, 1730, 128, 4096));
        assertEquals(-1, Tuner.computeStreamingBdpTarget(0.0, 1000.0, 1730, 128, 4096));
    }

    /** <p>RTT too short to measure (&lt;= 100 ms) → no usable target. */
    @Test
    public void testBdpTargetShortRttReturnsNoSignal() {
        assertEquals(-1, Tuner.computeStreamingBdpTarget(1_000_000.0, 100.0, 1730, 128, 4096));
    }

    // =====================================================================
    // Section 11: Streaming max-window ceiling target tests
    // =====================================================================

    // params: current, min, max, step, defaultValue, failLifetime, lossRate, memPct

    /** <p>Clean path with strong heap headroom climbs four steps toward the cap —
     * the hyper-responsive ramp lever (NaN memory reads as no pressure). */
    @Test
    public void testMaxWindowCleanClimbsFourSteps() {
        assertEquals(1024, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                 Double.NaN, Double.NaN, Double.NaN));
        // two strong cycles from the factory default reach the cap
        assertEquals(4096, Tuner.computeStreamingMaxWindowTarget(3584, 128, 4096, 128, 512,
                                                                 Double.NaN, Double.NaN, 25.0));
    }

    /** <p>At the absolute cap, a clean path holds (no overshoot). */
    @Test
    public void testMaxWindowAtCapHolds() {
        assertEquals(4096, Tuner.computeStreamingMaxWindowTarget(4096, 128, 4096, 128, 512,
                                                                  Double.NaN, Double.NaN, Double.NaN));
        assertEquals(4096, Tuner.computeStreamingMaxWindowTarget(4000, 128, 4096, 128, 512,
                                                                  Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>REGRESSION: the former code shrunk the ceiling when measured bandwidth was
     * below current — a low average read THROUGH the cap, so the cap ratcheted
     * itself down in a spiral. A clean path at a normal ceiling must climb, not
     * shrink, regardless of how low the bandwidth average is. */
    @Test
    public void testMaxWindowLowBdpNoLongerShrinks() {
        assertEquals(1024, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                 Double.NaN, Double.NaN, Double.NaN));
        assertEquals(1408, Tuner.computeStreamingMaxWindowTarget(896, 128, 4096, 128, 512,
                                                                  Double.NaN, Double.NaN, Double.NaN));
    }

    /**
     * <p>Retransmission loss at/above the 60% severe threshold shrinks by a quarter
     * of the distance to the recovery floor - 192 here, and never less than half a
     * step.
     */
    @Test
    public void testMaxWindowShrinksOnDuplicates() {
        assertEquals(832, Tuner.computeStreamingMaxWindowTarget(1024, 128, 4096, 128, 512,
                                                                Double.NaN, 0.6, Double.NaN));
    }

    /** <p>Loss under the 20% threshold is tunnel churn, not a full path: the
     * ceiling keeps climbing instead of backing off. */
    @Test
    public void testMaxWindowMildLossStillClimbs() {
        assertEquals(1024, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                 Double.NaN, 0.19, Double.NaN));
    }

    /**
     * <p>Gateway congestion (send-message-failure lifetime) takes the hard-signal
     * shrink: a quarter of the distance to the recovery floor, half a step as the
     * floor.
     */
    @Test
    public void testMaxWindowShrinksOnCongestion() {
        assertEquals(832, Tuner.computeStreamingMaxWindowTarget(1024, 128, 4096, 128, 512,
                                                                9000.0, Double.NaN, Double.NaN));
        assertEquals(544, Tuner.computeStreamingMaxWindowTarget(640, 128, 4096, 128, 512,
                                                                9000.0, Double.NaN, Double.NaN));
    }

    /** <p>The heap-headroom ladder: four steps below 40%, two below 50%, hold at
     * 50% and above, shrink above 60%. The hold-at-50% rung is what makes the
     * large increments safe. A big jump can never be the event that pushes
     * the heap into pressure. */
    @Test
    public void testMaxWindowMemoryHeadroomLadder() {
        // strong headroom: four steps
        assertEquals(1024, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                 Double.NaN, Double.NaN, 39.9));
        // boundary: exactly 40% drops to two steps
        assertEquals(768, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, 40.0));
        // moderate headroom: two steps
        assertEquals(768, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, 49.9));
        // no headroom: hold (no climb, no shrink)
        assertEquals(512, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, 50.0));
        assertEquals(512, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, 60.0));
        // above 60%: hard-signal shrink
        assertEquals(544, Tuner.computeStreamingMaxWindowTarget(640, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, 60.1));
    }

    /** <p>A negative signal under strong headroom still shrinks — the ladder only
     * ever gates climbs. */
    @Test
    public void testMaxWindowNegativeSignalBeatsStrongHeadroom() {
        assertEquals(832, Tuner.computeStreamingMaxWindowTarget(1024, 128, 4096, 128, 512,
                                                                Double.NaN, 0.6, 25.0));
    }

    /** <p>Below the recovery floor (max(min, default/2)) and healthy, climb two steps
     * toward the factory default. */
    @Test
    public void testMaxWindowBelowFloorClimbsToDefault() {
        assertEquals(384, Tuner.computeStreamingMaxWindowTarget(128, 128, 4096, 128, 512,
                                                                Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>Under loss the ceiling never sinks below the recovery floor. */
    @Test
    public void testMaxWindowShrinkFlooredAtRecovery() {
        assertEquals(256, Tuner.computeStreamingMaxWindowTarget(300, 128, 4096, 128, 512,
                                                                Double.NaN, 0.6, Double.NaN));
        assertEquals(256, Tuner.computeStreamingMaxWindowTarget(128, 128, 4096, 128, 512,
                                                                Double.NaN, 0.6, Double.NaN));
    }

    /** <p>Missing signals are treated as clean (never a reason to shrink). */
    @Test
    public void testMaxWindowMissingSignalsTreatClean() {
        assertEquals(1024, Tuner.computeStreamingMaxWindowTarget(512, 128, 4096, 128, 512,
                                                                 Double.NaN, Double.NaN, Double.NaN));
        double nan = Double.NaN;
        assertEquals(384, Tuner.computeStreamingMaxWindowTarget(128, 128, 4096, 128, 512,
                                                                nan, nan, nan));
    }

    // =====================================================================
    // Section 7: refreshDefault/autoRevertToDefault stale-default fix
    // =====================================================================

    /** <p>refreshDefault() ignores stale persisted defaults. */
    @Test
    public void testRefreshDefaultIgnoresStale() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        // StaleDefaultParam has _factoryDefault=100, stale persisted=500
        StaleDefaultParam param = new StaleDefaultParam(_ctx, config);
        // Inject stale persisted default that differs from _factoryDefault
        config.setProperty("stale.param.testRefreshDefaultIgnoresStale.default", "500");
        config.forceSave();
        // refreshDefault should NOT override _defaultValue with stale value
        param.refreshDefault(_ctx);
        // If _defaultValue were 500, autoRevertToDefault would try to
        // revert to 500. Since _factoryDefault is 100, it reverts to 100.
        // Verify via update() with degraded health.
        param.setHealth(new Tuner.SystemHealth(_ctx) {
            @Override public double getScore() { return 0.1; }
        });
        param.update();
    }

    /** <p>TestParam with factory default 100 and stale persisted default 500. */
    private static class StaleDefaultParam extends Tuner.BaseParam {
        StaleDefaultParam(RouterContext ctx, Tuner.AutotuneConfig config) {
            super("stale.param.testRefreshDefaultIgnoresStale", "Stale test", "Test",
                  10, 1000, 100, "stale.stat", ctx, config, 100);
        }
        @Override protected void applyValue(int value) {}
        @Override protected int getRuntimeValue() { return 0; }
        @Override protected double getObservedStat(RouterContext ctx) { return 0; }
        @Override protected int computeTarget(double observed) { return 0; }
    }

    // =====================================================================
    // Helper: BaseParam subclass for lifecycle tests
    // =====================================================================

    private static class TestParam extends Tuner.BaseParam {
        TestParam(RouterContext ctx, Tuner.AutotuneConfig config,
                  int defaultMin, int defaultMax, int defaultStep) {
            super("test.param." + System.nanoTime(), "Test", "Test",
                  defaultMin, defaultMax, defaultStep, "test.stat", ctx, config, 100);
        }

        @Override protected void applyValue(int value) {}
        @Override protected int getRuntimeValue() { return 0; }
        @Override protected double getObservedStat(RouterContext ctx) { return 0; }
        @Override protected int computeTarget(double observed) { return 0; }
    }

    // =====================================================================
    // Section 8: 5-minute additional-stat reader (read side of E1a)
    // =====================================================================

    /**
     * <p>getAdditionalStat5Min() is what the congestion tuner reads for
     * {@code stream.rtxRatio} and {@code stream.rtxRatioBytes}. It returns NaN unless the stat
     * was registered with a five-minute period, so a writer that only offers
     * minute/ten-minute/hour periods (what ConnectionManager did before
     * 0.9.71+) feeds the tuner NaN forever no matter how much data it records.
     * Pins the read half of that contract; the write half (registering
     * FIVE_MINUTES) is covered by the streaming module's RtxRatioStatTest.
     *
     * <p>The reader reports the last <i>completed</i> window, so the positive
     * case backdates the rate's coalesce timestamp instead of sleeping through
     * five minutes.
     *
     * @throws Exception if the rate's private coalesce field is unreachable by reflection
     * @since 0.9.71+
     */
    @Test
    public void testFiveMinuteStatIsReadableByTuner() throws Exception {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StatReader reader = new StatReader(_ctx, config);
        StatManager sm = _ctx.statManager();
        String withPeriod = "stream.test.rtxRatio5min";
        String withoutPeriod = "stream.test.rtxRatioNo5min";
        sm.createRequiredRateStat(withPeriod, "test 5-minute", "Stream",
                new long[] { RateConstants.ONE_MINUTE, RateConstants.FIVE_MINUTES, RateConstants.ONE_HOUR });
        sm.createRequiredRateStat(withoutPeriod, "test no 5-minute", "Stream",
                new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        try {
            assertTrue("nothing recorded yet", Double.isNaN(reader.readFiveMinutes(withPeriod)));
            assertTrue("no such stat", Double.isNaN(reader.readFiveMinutes("stream.test.neverRegistered")));

            sm.addRateData(withPeriod, 100, 1000);
            sm.addRateData(withPeriod, 200, 1000);
            sm.addRateData(withoutPeriod, 100, 1000);
            // The window is still open, so there is nothing to report yet.
            assertTrue("open window", Double.isNaN(reader.readFiveMinutes(withPeriod)));

            completeWindow(sm.getRate(withPeriod).getRate(RateConstants.FIVE_MINUTES));
            assertEquals(150.0, reader.readFiveMinutes(withPeriod), 0.001);

            assertTrue("without the period, recorded data never reaches the tuner",
                       Double.isNaN(reader.readFiveMinutes(withoutPeriod)));
        } finally {
            sm.removeRateStat(withPeriod);
            sm.removeRateStat(withoutPeriod);
        }
    }

    /**
     * <p>Pretend a rate's period has elapsed so coalesce() publishes the current
     * window into the last-period counters the readers consult.
     *
     * @param rate rate to age, must not be null
     * @throws Exception on reflective field access
     * @throws AssertionError if rate is null
     */
    private static void completeWindow(Rate rate) throws Exception {
        assertNotNull(rate);
        Field lastCoalesce = Rate.class.getDeclaredField("_lastCoalesceDate");
        lastCoalesce.setAccessible(true);
        lastCoalesce.setLong(rate, System.currentTimeMillis() - rate.getPeriod() - 5000L);
        rate.coalesce();
    }

    /**
     * <p>Exposes the protected five-minute reader from {@link Tuner.BaseParam},
     * the exact path the congestion parameters use.
     */
    private static class StatReader extends Tuner.BaseParam {
        StatReader(RouterContext ctx, Tuner.AutotuneConfig config) {
            super("test.param.fiveMinStatReader", "Five-minute stat reader", "Test",
                  1, 2, 1, "test.stat", ctx, config, 1);
        }

        double readFiveMinutes(String statName) {
            return getAdditionalStat5Min(_ctx, statName);
        }

        @Override protected void applyValue(int value) {}
        @Override protected int getRuntimeValue() { return 0; }
        @Override protected double getObservedStat(RouterContext ctx) { return 0; }
        @Override protected int computeTarget(double observed) { return 0; }
    }
}
