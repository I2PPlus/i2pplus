package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The pinned-parameter report - detecting that a value the Tuner owns is being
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
 * <p>A pin is judged over a window of the last 64 cycles, not as an unbroken
 * streak. A value the range is holding does not sit motionless - its stat moves
 * and the clamp puts it back at the bound - so a streak of 20 was a condition a
 * genuinely pinned parameter could fail forever, and the row stayed silent for
 * 7h30m while 76 of 145 parameters sat at a bound.
 *
 * @since 0.9.72+
 */
public class TunerPinnedParamTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerPinnedParamTest() {
    }

    /** <p>The minimum gap between tally rows, as Tuner sets it. */
    private static final long INTERVAL_MS = 30L * 60 * 1000;

    /**
     * <p>A value inside its range is not pinned, and one at either end is - the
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
     * <p>A value outside its range counts as pinned at that end. The Tuner clamps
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
     * <p>A degenerate band with one value in it is pinned, not free: a param whose
     * floor equals its ceiling cannot be tuned at all.
     */
    @Test
    public void aBandOfOneValueIsPinned() {
        assertEquals(-1, Tuner.BaseParam.boundAt(7, 7, 7));
    }

    /**
     * <p>The first pinned set is reported at once - a router that starts up with
     * values already against their bounds should say so without waiting out the
     * rate limit.
     */
    @Test
    public void firstPinnedSetIsReported() {
        assertTrue(Tuner.pinnedReportDue(1000, 0, 92, -1, INTERVAL_MS));
    }

    /**
     * <p>An unchanged pinned set is not re-announced every cycle: 92 params pinned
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
     * <p>A pinned set that moved materially is news - the count moving is the only
     * signal that a range change or a load change did something - but only after the
     * gap, because the set is still forming over the first window of cycles.
     */
    @Test
    public void aMaterialChangeAfterTheGapIsReported() {
        long last = 1_000_000L;
        long gap = Tuner.PINNED_REPORT_MIN_GAP_MS;
        assertTrue(Tuner.pinnedReportDue(last + gap, last, 40, 92, INTERVAL_MS));
        assertTrue(Tuner.pinnedReportDue(last + gap, last, 97, 92, INTERVAL_MS));
        assertFalse(Tuner.pinnedReportDue(last + gap - 1, last, 40, 92, INTERVAL_MS));
    }

    /**
     * <p>A count that moved by one or two parameters is the ladder walking a value
     * across its band, not a change in what is stuck. Measured on a live router a
     * startup ramp moved the count on six consecutive cycles and wrote six rows in
     * four minutes about a set that had not finished forming.
     */
    @Test
    public void aSmallChangeDoesNotEarnItsOwnRow() {
        long last = 1_000_000L;
        long gap = Tuner.PINNED_REPORT_MIN_GAP_MS;
        int step = Tuner.PINNED_REPORT_MIN_CHANGE;
        assertFalse(Tuner.pinnedReportDue(last + gap, last, 93, 92, INTERVAL_MS));
        assertFalse(Tuner.pinnedReportDue(last + gap, last, 92 - step + 1, 92,
                                          INTERVAL_MS));
        assertTrue(Tuner.pinnedReportDue(last + gap, last, 92 - step, 92, INTERVAL_MS));
        // and any change at all is told once the interval has passed
        assertTrue(Tuner.pinnedReportDue(last + INTERVAL_MS, last, 93, 92, INTERVAL_MS));
    }

    /**
     * <p>Nothing pinned is worth one row, and only one - the row that says the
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
     * <p>A router that has never pinned anything stays silent: no first row, and no
     * row about an empty set.
     */
    @Test
    public void nothingEverPinnedStaysSilent() {
        assertFalse(Tuner.pinnedReportDue(1000, 0, 0, -1, INTERVAL_MS));
        assertFalse(Tuner.pinnedReportDue(1000, 0, 0, 0, INTERVAL_MS));
    }

    /**
     * <p>The cycle count a pin must reach before it counts as settled has to be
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

    /**
     * <p>The row prints the wall-clock span it judges over beside the cycle counts.
     * A cycle count alone is not a duration: the same 64-cycle window is sixteen
     * minutes on the slow cycle and five on the fast one, so a reader comparing two
     * rows cannot tell a long hold from a short one without the period.
     */
    @Test
    public void thePinnedWindowIsPrintedInMinutes() {
        int minutes = Tuner.pinnedWindowMinutes();
        assertEquals(Tuner.PINNED_WINDOW_CYCLES * Tuner.SLOW_CYCLE_MS / 60_000, minutes);
        assertTrue("the window has to read as minutes, not 0", minutes >= 1);
        assertTrue("and stay inside one console session", minutes <= 60);
    }

    /**
     * <p>The same 64-cycle window is a different hold on each cycle, and the row has
     * to print both: a fast-cycle pin is a third of the wall-clock hold of a pin in
     * the headline count, which is why the two are counted apart.
     */
    @Test
    public void eachCycleRatesItsOwnWindow() {
        int slow = Tuner.pinnedWindowMinutes(Tuner.SLOW_CYCLE_MS);
        int fast = Tuner.pinnedWindowMinutes(Tuner.FAST_CYCLE_MS);
        assertEquals(Tuner.pinnedWindowMinutes(), slow);
        assertTrue("the fast window is a shorter hold", fast < slow);
        assertEquals(Tuner.PINNED_WINDOW_CYCLES * Tuner.FAST_CYCLE_MS / 60_000, fast);
    }

    // ---- the window a pin is judged over ----

    /** <p>An unbroken streak at a bound clears the requirement, as it always did. */
    @Test
    public void aStreakAtOneBoundIsPinned() {
        long streak = (1L << Tuner.PINNED_REPORT_CYCLES) - 1;
        assertTrue(Tuner.BaseParam.pinnedInWindow(streak, 0, Tuner.PINNED_REPORT_CYCLES));
    }

    /** <p>One cycle short of the requirement is not settled yet. */
    @Test
    public void oneCycleShortIsNotPinned() {
        long streak = (1L << (Tuner.PINNED_REPORT_CYCLES - 1)) - 1;
        assertFalse(Tuner.BaseParam.pinnedInWindow(streak, 0, Tuner.PINNED_REPORT_CYCLES));
    }

    /**
     * <p>The state the old rule could never report: a value at a bound every other
     * cycle, because its stat moves and the clamp puts it back. Thirty-two pinned
     * cycles of sixty-four is a parameter the range is holding, and an unbroken
     * streak of twenty is a condition it can never satisfy. This is what kept the
     * row silent for 7h30m on a live router with 76 of 145 parameters at a bound.
     */
    @Test
    public void aPinnedValueThatVisitsTheRangeIsStillPinned() {
        long alternating = 0x5555_5555_5555_5555L;
        assertEquals(32, Long.bitCount(alternating));
        assertTrue(Tuner.BaseParam.pinnedInWindow(alternating, 0,
                                                  Tuner.PINNED_REPORT_CYCLES));
    }

    /** <p>A value that spends most of the window inside its range is not pinned. */
    @Test
    public void aValueMostlyInsideItsRangeIsNotPinned() {
        long rare = 0x0000_0000_0000_FFFF0L;
        assertEquals(16, Long.bitCount(rare));
        assertFalse(Tuner.BaseParam.pinnedInWindow(rare, 0, Tuner.PINNED_REPORT_CYCLES));
    }

    /** <p>Either end counts on its own; the two ends are not added together. */
    @Test
    public void theTwoEndsAreNotPooled() {
        long atMin = (1L << 12) - 1;
        long atMax = (1L << 12) - 1;
        assertFalse("12 at each end is not 24 pinned",
                    Tuner.BaseParam.pinnedInWindow(atMin, atMax,
                                                   Tuner.PINNED_REPORT_CYCLES));
    }

    /** <p>The report names the bound to widen - whichever end the window favours. */
    @Test
    public void theDominantBoundIsTheOneReported() {
        long atMin = (1L << 25) - 1;
        long atMax = (1L << 21) - 1;
        assertEquals(-1, Tuner.BaseParam.dominantBound(atMin, atMax));
        assertEquals(1, Tuner.BaseParam.dominantBound(atMax << 8, atMin));
    }

    /** <p>A window with no pinned cycle at all has no bound to name. */
    @Test
    public void anEmptyWindowHasNoBound() {
        assertEquals(0, Tuner.BaseParam.dominantBound(0, 0));
    }

    /**
     * <p>A tie between the ends is reported at the floor. The row exists to say which
     * bound to widen, and a param that visits both ends is a range that is too
     * tight at both - naming one of them consistently is better than an arbitrary
     * choice that changes between cycles.
     */
    @Test
    public void aTieIsReportedAtTheFloor() {
        long bits = 0x0000_0000_FFFF_0000L;
        assertEquals(-1, Tuner.BaseParam.dominantBound(bits, bits));
    }

    /**
     * <p>The requirement has to be reachable inside the window: a threshold at or
     * above the window length would put the streak rule back in through the side
     * door, since a value that spends one cycle inside its range per few cycles
     * could never satisfy it.
     */
    @Test
    public void theRequirementFitsInsideTheWindow() {
        assertTrue(Tuner.PINNED_REPORT_CYCLES < Tuner.PINNED_WINDOW_CYCLES);
        assertEquals(Long.SIZE, Tuner.PINNED_WINDOW_CYCLES);
    }

    /**
     * <p>A parameter with a signal that has never produced a number is pinned by the
     * missing signal, not by its range, and the row has to say so - widening the
     * range of such a parameter changes nothing.
     */
    @Test
    public void aPinWithNoSignalReadIsAttributedToTheSignal() {
        assertTrue(Tuner.BaseParam.pinnedWithoutSignal("jobQueue.loadRecoveryTime", 0));
    }

    /** <p>A parameter that did read its signal is pinned by its range. */
    @Test
    public void aPinWithEvidenceIsAttributedToTheRange() {
        assertFalse(Tuner.BaseParam.pinnedWithoutSignal("stream.rtt", 1));
        assertTrue(Tuner.BaseParam.pinnedWithoutSignal("stream.rtt", 0));
    }

    /**
     * <p>A parameter with no signal of its own - one sized by CPU load or memory - is
     * not blind. It is not trying to read anything, and counting it as blind would
     * bury the parameters whose signal is actually missing.
     */
    @Test
    public void aParameterWithNoSignalIsNotBlind() {
        assertFalse(Tuner.BaseParam.pinnedWithoutSignal(null, 0));
        assertFalse(Tuner.BaseParam.pinnedWithoutSignal("", 0));
    }

    /**
     * <p>A pin counts when it has settled and sits at an end the shipped default
     * would not sit on. Measured live, the streaming receive pool was held at 2
     * threads of a 2-8 band with a default of 8 - the band, not the measurement,
     * was holding it.
     */
    @Test
    public void aSettledPinAwayFromTheDefaultCounts() {
        int slow = Tuner.settleCycles(Tuner.SLOW_CYCLE_MS);
        assertTrue(Tuner.pinnedReportSettled(slow, slow, -1, 8, 2, 8));
        assertTrue(Tuner.pinnedReportSettled(64, slow, 1, 50, 10, 100));
    }

    /**
     * <p>The settle requirement is a hold in time, converted to cycles at each
     * parameter's own rate. Twenty cycles is five minutes on the slow cycle and 100
     * seconds on the fast one, so judging both against 20 called a fast-cycle pin
     * settled three times over - measured live, 7 of 12 fast-cycle parameters were
     * reported that way while the slow pins had been judged five minutes longer.
     */
    @Test
    public void theSettleRequirementIsATimeNotACycleCount() {
        int slow = Tuner.settleCycles(Tuner.SLOW_CYCLE_MS);
        int fast = Tuner.settleCycles(Tuner.FAST_CYCLE_MS);
        assertEquals(Tuner.PINNED_REPORT_CYCLES, slow);
        assertEquals(60, fast);
        assertEquals(Tuner.PINNED_SETTLE_MS, (long) slow * Tuner.SLOW_CYCLE_MS);
        assertEquals(Tuner.PINNED_SETTLE_MS, (long) fast * Tuner.FAST_CYCLE_MS);
        // a fast-cycle param at the slow requirement has been held for 100 seconds,
        // not five minutes, and does not count yet
        assertFalse(Tuner.pinnedReportSettled(slow, fast, -1, 8, 2, 8));
        assertTrue(Tuner.pinnedReportSettled(fast, fast, -1, 8, 2, 8));
    }

    /**
     * <p>A value still walking its range is not a pin. It spends cycles at an end on
     * the way across, and a tally that counted those would report every parameter
     * that moves.
     */
    @Test
    public void aWalkStillInProgressDoesNotCount() {
        int slow = Tuner.settleCycles(Tuner.SLOW_CYCLE_MS);
        assertFalse(Tuner.pinnedReportSettled(slow - 1, slow, -1, 8, 2, 8));
        assertFalse(Tuner.pinnedReportSettled(0, slow, 1, 100, 10, 100));
    }

    /**
     * <p>A parameter parked at the end its default already sits on is holding the
     * value it ships with, not one the band stopped it from leaving.
     */
    @Test
    public void aPinTheDefaultAlreadySitsOnDoesNotCount() {
        int slow = Tuner.settleCycles(Tuner.SLOW_CYCLE_MS);
        assertFalse(Tuner.pinnedReportSettled(64, slow, 1, 64, 1, 64));
        assertFalse(Tuner.pinnedReportSettled(64, slow, -1, 10, 10, 100));
    }

    /**
     * <p>A default outside the band is a finding of its own, reported separately, so
     * a pin at the end it falls to is not counted twice.
     */
    @Test
    public void aDefaultOutsideTheBandIsNotCountedAsAPin() {
        int slow = Tuner.settleCycles(Tuner.SLOW_CYCLE_MS);
        assertFalse(Tuner.pinnedReportSettled(64, slow, -1, 500, 1000, 2000));
        assertTrue(Tuner.pinnedReportSettled(64, slow, 1, 500, 1000, 2000));
    }
}
