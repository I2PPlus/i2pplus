package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The pinned-parameter report - detecting that a value the Tuner owns is being
 * held by its range rather than by its measurement, and saying so once.
 *
 * <p>Each parameter hill-climbs inside its own {@code [min, max]} band. Nothing
 * in a single parameter can see that it has reached the end of that band and
 * stopped optimizing, so a range that is too tight reads as a settled value.
 * Measured on a live router, 92 of 143 parameters sat pinned at one bound or the
 * other, and the pair that governs how a tunnel pool recovers from failed builds
 * was pinned at the punishing ends of both bands - the failure threshold at its
 * floor and the pool backoff at its ceiling. The two helpers here are what turn
 * that state from invisible into one row.
 *
 * @since 0.9.72+
 */
public class TunerPinnedParamTest {

    /**
     * JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerPinnedParamTest() {
    }

    /** The minimum gap between tally rows, as Tuner sets it. */
    private static final long INTERVAL_MS = 30L * 60 * 1000;

    /**
     * A value inside its range is not pinned, and one at either end is - the
     * report distinguishes which end, because a value pinned at its floor and one
     * pinned at its ceiling are opposite failures needing opposite fixes.
     */
    @Test
    public void boundsNameWhichEnd() {
        assertEquals(0, Tuner.BaseParam.boundAt(50, 10, 100));
        assertEquals(-1, Tuner.BaseParam.boundAt(10, 10, 100));
        assertEquals(1, Tuner.BaseParam.boundAt(100, 10, 100));
    }

    /**
     * A value outside its range counts as pinned at that end. The Tuner clamps
     * targets into the range, but a param's runtime value is whatever the code it
     * drives holds, and that code has its own clamp - so a runtime value can sit
     * outside the Tuner's band, and that is the same failure, harder.
     */
    @Test
    public void outsideTheRangeCountsAtThatEnd() {
        assertEquals(-1, Tuner.BaseParam.boundAt(3, 10, 100));
        assertEquals(1, Tuner.BaseParam.boundAt(500, 10, 100));
    }

    /**
     * A degenerate band with one value in it is pinned, not free: a param whose
     * floor equals its ceiling cannot be tuned at all.
     */
    @Test
    public void aBandOfOneValueIsPinned() {
        assertEquals(-1, Tuner.BaseParam.boundAt(7, 7, 7));
    }

    /**
     * The first pinned set is reported at once - a router that starts up with
     * values already against their bounds should say so without waiting out the
     * rate limit.
     */
    @Test
    public void firstPinnedSetIsReported() {
        assertTrue(Tuner.pinnedReportDue(1000, 0, 92, -1, INTERVAL_MS));
    }

    /**
     * An unchanged pinned set is not re-announced every cycle: 92 params pinned
     * is one finding, and repeating it every 15s is 240 rows an hour about a
     * state nobody changed.
     */
    @Test
    public void anUnchangedPinnedSetWaitsForTheInterval() {
        long last = 1_000_000L;
        assertFalse(Tuner.pinnedReportDue(last + 15_000, last, 92, 92, INTERVAL_MS));
        assertTrue(Tuner.pinnedReportDue(last + INTERVAL_MS, last, 92, 92, INTERVAL_MS));
    }

    /**
     * A pinned set that grew or shrank is news - the count moving is the only
     * signal that a range change or a load change did something.
     */
    @Test
    public void aChangedPinnedSetIsReported() {
        long last = 1_000_000L;
        assertTrue(Tuner.pinnedReportDue(last + 15_000, last, 93, 92, INTERVAL_MS));
        assertTrue(Tuner.pinnedReportDue(last + 15_000, last, 40, 92, INTERVAL_MS));
    }

    /**
     * Nothing pinned is worth one row, and only one - the row that says the
     * router stopped pinning things. After that the report goes silent, so a
     * healthy Tuner costs no log volume.
     */
    @Test
    public void clearingThePinsIsAnnouncedOnce() {
        long last = 1_000_000L;
        assertTrue(Tuner.pinnedReportDue(last + 15_000, last, 0, 92, INTERVAL_MS));
        assertFalse(Tuner.pinnedReportDue(last + 30_000, last + 15_000, 0, 0, INTERVAL_MS));
    }

    /**
     * A router that has never pinned anything stays silent: no first row, and no
     * row about an empty set.
     */
    @Test
    public void nothingEverPinnedStaysSilent() {
        assertFalse(Tuner.pinnedReportDue(1000, 0, 0, -1, INTERVAL_MS));
        assertFalse(Tuner.pinnedReportDue(1000, 0, 0, 0, INTERVAL_MS));
    }

    /**
     * The cycle count a pin must reach before it counts as settled has to be
     * long enough that a value still walking its range is not reported, and short
     * enough to be seen within one console session.
     */
    @Test
    public void theSettleWindowIsMinutesNotHours() {
        long settleMs = (long) Tuner.PINNED_REPORT_CYCLES * Tuner.SLOW_CYCLE_MS;
        assertTrue("the settle window must outlast a walk across a range",
                   settleMs >= 60_000);
        assertTrue("and stay short enough to report within a session",
                   settleMs <= 15L * 60 * 1000);
    }
}
