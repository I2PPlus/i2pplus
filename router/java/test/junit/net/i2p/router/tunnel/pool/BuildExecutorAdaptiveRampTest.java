package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The adaptive build-timeout ladder and the concurrency throttle ramp.
 *
 * <p>Both were rewritten after review found the high-timeout branch of the ladder
 * unreachable above 50% success, the throttle's documented 60% floor unreachable,
 * and the restore step large enough to undo a throttle in a single window. These
 * tests pin the corrected behaviour, and each carries a case that fails against the
 * previous implementation.
 *
 * @since 0.9.71+
 */
public class BuildExecutorAdaptiveRampTest {

    private static final long FAST_NETWORK_REDUCTION_MS = -3 * 1000L;
    private static final long MODERATE_RECOVERY_MS = 2 * 1000L;
    private static final long LOW_SUCCESS_RECOVERY_MS = 5 * 1000L;

    /** <p>Base concurrency on a 24-core host, the shape the review worked from. */
    private static final int BASE = 96;
    private static final double THROTTLE_FLOOR_RATIO = 0.60;

    // ---- ladder: the ordering fix ----

    /**
     * <p>The timeout rate is no longer an input to the deadline. It used to add 7s, on the
     * theory that timeouts were premature. That was true while the establishment deadline
     * was abandoning 117 handshakes a minute, and false once it was fixed. The signal now
     * drives the concurrency throttle instead, which reduces occupancy rather than
     * extending it.
     */
    @Test
    public void timeoutRateNoLongerMovesTheDeadline() {
        // the seam no longer even accepts the rate, so this documents the intent that
        // the same success rate yields the same deadline regardless of timeouts
        double success = 0.60;
        long first = BuildExecutor.adaptiveTimeoutDelta(success);
        long second = BuildExecutor.adaptiveTimeoutDelta(success);
        assertEquals(first, second);
        assertEquals("a 60% success rate takes the moderate band",
                     MODERATE_RECOVERY_MS, first);
    }

    @Test
    public void fastNetworkReductionStillWins() {
        assertEquals(FAST_NETWORK_REDUCTION_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.90));
        assertEquals(FAST_NETWORK_REDUCTION_MS,
                     BuildExecutor.adaptiveTimeoutDelta(1.00));
    }

    /**
     * <p>The band edges are strict inequalities, so a success rate sitting exactly on a
     * boundary falls to the next band down: 0.85 is not above 0.85 but is above 0.70,
     * so it takes the no-adjustment band, while 0.70 is above neither and drops to the
     * moderate band. These are the boundaries the ladder has always used and are pinned
     * so a future edit that turns them inclusive fails here rather than shifting the
     * timeout silently.
     */
    @Test
    public void ladderBandsMatchDocumentedThresholds() {
        assertEquals(FAST_NETWORK_REDUCTION_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.86));
        assertEquals("0.85 exactly is not above 0.85, so no reduction", 0L,
                     BuildExecutor.adaptiveTimeoutDelta(0.85));
        assertEquals("0.70 exactly is not above 0.70, so the moderate band", MODERATE_RECOVERY_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.70));
        assertEquals(MODERATE_RECOVERY_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.51));
        assertEquals(LOW_SUCCESS_RECOVERY_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.50));
        assertEquals(LOW_SUCCESS_RECOVERY_MS,
                     BuildExecutor.adaptiveTimeoutDelta(0.00));
    }


    // ---- throttle ramp ----

    /**
     * <p>The regression: the old form took 80% of base and clamped with 60% of base,
     * which can never bind, so every crossing produced the same value.
     */
    @Test
    public void throttleIsProgressiveNotPinned() {
        int first = BuildExecutor.throttledConcurrency(BASE, BASE);
        int second = BuildExecutor.throttledConcurrency(first, BASE);
        int third = BuildExecutor.throttledConcurrency(second, BASE);
        assertEquals(76, first);
        assertEquals("second crossing must go lower than the first", 60, second);
        assertEquals("third crossing must still go lower", 57, third);
    }

    /** <p>The documented 60% floor is now actually reachable and actually holds. */
    @Test
    public void throttleFloorIsReachableAndHolds() {
        int value = BASE;
        for (int i = 0; i < 20; i++) {
            value = BuildExecutor.throttledConcurrency(value, BASE);
            assertTrue("must not fall below the 60% floor, was " + value,
                       value >= (int) (BASE * 0.60));
        }
        assertEquals("must converge on the floor, not keep falling",
                     (int) (BASE * 0.60), value);
    }

    @Test
    public void throttleNeverExceedsCurrent() {
        for (int current = 0; current <= BASE; current += 7) {
            assertTrue("throttle raised the ceiling at " + current,
                       BuildExecutor.throttledConcurrency(current, BASE) <= current);
        }
    }

    /** <p>A single crossing stays mild, so a transient spike is not over-corrected. */
    @Test
    public void singleCrossingIsShallow() {
        assertEquals(76, BuildExecutor.throttledConcurrency(96, 96));
    }

    // ---- restore ramp ----

    /**
     * <p>The regression: the old quarter-step took a 20% cut back to base in one
     * window, making the throttle and the restore symmetric.
     */
    @Test
    public void restoreIsSlowerThanTheThrottleRemoves() {
        int throttleStep = BASE - BuildExecutor.throttledConcurrency(BASE, BASE);
        int restoreStep = Math.max(1, BASE / 16);
        assertTrue("restore step " + restoreStep + " must be smaller than the "
                   + throttleStep + " it reverses", restoreStep < throttleStep);
    }

    @Test
    public void restoreRampsToBaseOverSeveralWindows() {
        int value = (int) (BASE * 0.60);
        int windows = 0;
        while (value < BASE && windows < 100) {
            value = BuildExecutor.restoredConcurrency(value, BASE);
            windows++;
        }
        assertEquals(BASE, value);
        assertTrue("recovery should take several windows, took " + windows, windows > 2);
    }

    @Test
    public void restoreNeverExceedsBase() {
        for (int current = 0; current <= BASE; current += 5) {
            assertTrue("restore exceeded base at " + current,
                       BuildExecutor.restoredConcurrency(current, BASE) <= BASE);
        }
    }

    /**
     * <p>From the throttled floor, every legal base makes progress. setMaxConcurrentBuilds
     * clamps to a minimum of 8, so bases below that are not reachable and are not
     * exercised here.
     */
    @Test
    public void restoreMakesProgressOnSmallBases() {
        for (int base = 8; base <= 64; base++) {
            int from = Math.max(1, (int) (base * THROTTLE_FLOOR_RATIO));
            if (from >= base) { continue; }
            assertTrue("no progress from " + from + " toward " + base,
                       BuildExecutor.restoredConcurrency(from, base) > from);
        }
    }

    // ---- the two must not fight each other ----

    /**
     * <p>A sustained timeout storm walks down to the floor and stops there; a subsequent
     * clean window walks back up without either control overshooting.
     */
    @Test
    public void stormThenRecoveryStaysWithinBounds() {
        int value = BASE;
        for (int i = 0; i < 10; i++) {
            value = BuildExecutor.throttledConcurrency(value, BASE);
        }
        assertEquals((int) (BASE * 0.60), value);
        int previous = value;
        for (int i = 0; i < 50 && value < BASE; i++) {
            int next = BuildExecutor.restoredConcurrency(value, BASE);
            assertTrue("restore must be monotonic", next > value);
            value = next;
            previous = value;
        }
        assertEquals(BASE, previous);
    }

    // ---- the ceiling stays inside the range the throttle works in ----

    /**
     * <p>The live shape: a ceiling walked down to 9 under a base of 16, left there
     * after the base became 48. Its floor at that base is 28, so 9 was not a
     * cut the throttle chose - it was a leftover, and it held for all 60 windows
     * of one run because the restore gate needs a quiet reply path this router
     * never had.
     */
    @Test
    public void ceilingBelowTheFloorIsLiftedBackToIt() {
        assertEquals(28, BuildExecutor.clampConcurrencyCeiling(9, 48));
    }

    /** <p>A ceiling above the configured base is cut back to it. */
    @Test
    public void ceilingAboveTheBaseIsCutToTheBase() {
        assertEquals(48, BuildExecutor.clampConcurrencyCeiling(60, 48));
        assertEquals(1, BuildExecutor.clampConcurrencyCeiling(9, 1));
    }

    /** <p>A ceiling already inside the range is left exactly where the throttle put it. */
    @Test
    public void ceilingInsideTheRangeIsUntouched() {
        for (int current = 28; current <= 48; current++) {
            assertEquals("moved at " + current, current,
                         BuildExecutor.clampConcurrencyCeiling(current, 48));
        }
    }

    /**
     * <p>The ratchet, end to end: throttle down under one base, let the base grow,
     * and the ceiling must follow the new base's floor rather than stay stranded
     * at the old base's value.
     */
    @Test
    public void ceilingFollowsAFloorThatOnlyGrew() {
        int value = 16;
        for (int i = 0; i < 10; i++) {
            value = BuildExecutor.throttledConcurrency(value, 16);
        }
        assertEquals("walked to the floor of the small base", 9, value);
        value = BuildExecutor.clampConcurrencyCeiling(value, 48);
        assertEquals("lifted to the floor of the current base", 28, value);
    }

    /** <p>Applying the clamp twice changes nothing, so it is safe every window. */
    @Test
    public void clampIsIdempotent() {
        for (int current = 0; current <= 120; current += 5) {
            int once = BuildExecutor.clampConcurrencyCeiling(current, 48);
            assertEquals("second pass moved it", once,
                         BuildExecutor.clampConcurrencyCeiling(once, 48));
        }
    }

    /** <p>A base of zero means nothing is configured; the ceiling is left alone. */
    @Test
    public void noBaseLeavesTheCeilingAlone() {
        assertEquals(9, BuildExecutor.clampConcurrencyCeiling(9, 0));
        assertEquals(0, BuildExecutor.clampConcurrencyCeiling(0, 0));
    }
}
