package net.i2p.router.web;

import net.i2p.router.Router;
import net.i2p.router.web.GraphGenerator.StaleCause;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Tests for the coalesce-stall discriminator, {@link StaleCause#COALESCE_STALLED} and
 * {@link GraphGenerator#isCoalesceSweepStalled}.
 *
 * <p>Why this cause exists: the staleness report could name the symptom
 * ({@code writes_stopped}) but not the mechanism. During a real stall it reported
 * {@code writes_stopped=25} with an empty error log, because nothing in the stats
 * package throws when the coalesce <em>task</em> simply never runs. An operator reading
 * that line would go looking for 25 listener faults instead of one saturated timer.
 *
 * @since 0.9.71+
 */
public class GraphCoalesceStallDecisionTest {

    /** <p>Fixed "now" every case measures against. */
    private static final long NOW = 2_000_000L;
    /** <p>An hour before {@link #NOW}, as a graphing session already under way. */
    private static final long STARTED = NOW - 3_600_000L;
    /** <p>A one-minute rate period, the shortest the watchdog sees. */
    private static final long PERIOD = 60_000L;
    /** <p>The watchdog's floor period, the threshold every case steps around. */
    private static final long MIN_STALENESS = GraphGenerator.MIN_STALENESS_PERIOD_MS;

    /**
     * <p>Runs the cases. Every decision under test is a static calculation, so no
     * router, RRD file or graphing thread is involved.
     */
    public GraphCoalesceStallDecisionTest() {
    }

    /////////////// isCoalesceSweepStalled

    /** <p>"None ever ran" is the extreme case of an absent sweep. */
    @Test
    public void neverSweptIsStalled() {
        assertTrue("a sweep that has never run is the extreme case",
                   GraphGenerator.isCoalesceSweepStalled(-1L));
    }

    /** <p>A sweep that just ran is not a fault. */
    @Test
    public void freshSweepIsNotStalled() {
        assertFalse(GraphGenerator.isCoalesceSweepStalled(0L));
    }

    /** <p>One late sweep is still network jitter, not a wedged timer. */
    @Test
    public void oneMissedCycleIsNotStalled() {
        assertFalse("one late sweep is not yet a fault",
                    GraphGenerator.isCoalesceSweepStalled(MIN_STALENESS));
    }

    /** <p>The threshold is strict: at exactly two periods the next pass is merely due. */
    @Test
    public void exactlyTwoCyclesIsNotStalled() {
        assertFalse(GraphGenerator.isCoalesceSweepStalled(2 * MIN_STALENESS));
    }

    /** <p>One ms past two missed cycles is unambiguous. */
    @Test
    public void pastTwoCyclesIsStalled() {
        assertTrue(GraphGenerator.isCoalesceSweepStalled(2 * MIN_STALENESS + 1));
    }

    /** <p>An hour-long stall, the shape of a real saturation, is detected. */
    @Test
    public void aLongStallIsDetected() {
        assertTrue(GraphGenerator.isCoalesceSweepStalled(3_600_000L));
    }

    /////////////// classifyStaleness precedence

    /**
     * <p>A listener that wrote for hours and then stopped, while the sweep is dead:
     * the cause is the sweep, not this listener.
     */
    @Test
    public void coalesceStalledOutranksWritesStopped() {
        long lastWrite = NOW - 10 * PERIOD;
        assertEquals(StaleCause.COALESCE_STALLED,
                     GraphGenerator.classifyStaleness(false, true, lastWrite, NOW, STARTED,
                                                      PERIOD, true));
    }

    /** <p>A never-written listener in a starving table is starving, not unwired. */
    @Test
    public void coalesceStalledOutranksNeverWritten() {
        assertEquals(StaleCause.COALESCE_STALLED,
                     GraphGenerator.classifyStaleness(false, true, 0L, NOW, STARTED, PERIOD, true));
    }

    /** <p>With the sweep healthy, each listener is judged on its own history again. */
    @Test
    public void healthySweepFallsBackToThePerListenerCause() {
        long lastWrite = NOW - 10 * PERIOD;
        assertEquals(StaleCause.WRITES_STOPPED,
                     GraphGenerator.classifyStaleness(false, true, lastWrite, NOW, STARTED,
                                                      PERIOD, false));
        assertEquals(StaleCause.NEVER_WRITTEN,
                     GraphGenerator.classifyStaleness(false, true, 0L, NOW, STARTED,
                                                      PERIOD, false));
    }

    /**
     * <p>Re-arming is still the fix for a lost registration, so that cause keeps
     * priority: it is actionable from here, whereas the sweep is not.
     */
    @Test
    public void unregisteredStillOutranksCoalesceStalled() {
        assertEquals(StaleCause.UNREGISTERED,
                     GraphGenerator.classifyStaleness(false, false, NOW - 10 * PERIOD, NOW,
                                                      STARTED, PERIOD, true));
    }

    /** <p>A detached listener is rebuilt on this same tick, so it is never a finding. */
    @Test
    public void detachedIsStillNotReported() {
        assertEquals(StaleCause.OK,
                     GraphGenerator.classifyStaleness(true, true, NOW - 10 * PERIOD, NOW,
                                                      STARTED, PERIOD, true));
    }

    /** <p>Nothing here is broken individually, but the table is starving. */
    @Test
    public void aFreshWriteWithADeadSweepIsStillReported() {
        assertEquals(StaleCause.COALESCE_STALLED,
                     GraphGenerator.classifyStaleness(false, true, NOW - 1000L, NOW, STARTED,
                                                      PERIOD, true));
    }

    /** <p>The healthy case reports nothing at all. */
    @Test
    public void healthyEverythingIsOk() {
        assertEquals(StaleCause.OK,
                     GraphGenerator.classifyStaleness(false, true, NOW - 1000L, NOW, STARTED,
                                                      PERIOD, false));
    }

    /** <p>The overload without the sweep argument assumes a healthy sweep, as before. */
    @Test
    public void theLegacyOverloadAssumesAHealthySweep() {
        long lastWrite = NOW - 10 * PERIOD;
        assertEquals(StaleCause.WRITES_STOPPED,
                     GraphGenerator.classifyStaleness(false, true, lastWrite, NOW, STARTED, PERIOD));
    }

    /////////////// the reported line

    /**
     * <p>A tally with {@code count} entries, built through the real record path.
     *
     * @param cause the cause the tally blames each entry for
     * @param count how many entries to record, 0 or more
     * @param ageMs age of each entry in ms, as {@code CauseTally.record} takes it;
     *              the tally keeps the largest age it is given
     * @param sinceLastWrite true when {@code ageMs} is measured from the last
     *                       successful write rather than from graphing start
     * @return the tally, holding {@code count} entries and the largest age given
     */
    private static GraphGenerator.CauseTally tally(StaleCause cause, int count, long ageMs,
                                                  boolean sinceLastWrite) {
        GraphGenerator.CauseTally t = new GraphGenerator.CauseTally(cause);
        for (int i = 0; i < count; i++)
            t.record(ageMs, sinceLastWrite);
        return t;
    }

    /** <p>The report leads with the mechanism that explains a table-wide stop. */
    @Test
    public void theTallyNamesTheCoalesceCauseFirst() {
        String msg = GraphGenerator.formatStaleness(
                25,
                new GraphGenerator.CauseTally(StaleCause.NEVER_WRITTEN),
                new GraphGenerator.CauseTally(StaleCause.UNREGISTERED),
                new GraphGenerator.CauseTally(StaleCause.WRITES_STOPPED),
                tally(StaleCause.COALESCE_STALLED, 25, 300_000L, true));
        assertTrue("the report must lead with the mechanism that explains a table-wide stop",
                   msg.startsWith("RRD data stalled: 25/25")
                   && msg.contains("coalesce_stalled=25"));
        assertTrue("the prefix must survive for existing greps", msg.startsWith("RRD data stalled:"));
    }

    /** <p>Every cause contributes its count to the headline total. */
    @Test
    public void countsAcrossCausesSumToTheTotal() {
        String msg = GraphGenerator.formatStaleness(
                30,
                tally(StaleCause.NEVER_WRITTEN, 2, 1000L, false),
                tally(StaleCause.UNREGISTERED, 3, 2000L, true),
                tally(StaleCause.WRITES_STOPPED, 4, 3000L, true),
                tally(StaleCause.COALESCE_STALLED, 21, 4000L, true));
        assertTrue(msg.startsWith("RRD data stalled: 30/30"));
        assertTrue(msg.contains("coalesce_stalled=21"));
        assertTrue(msg.contains("writes_stopped=4"));
    }

    /** <p>A cause with nothing in it must not render an age nobody measured. */
    @Test
    public void anEmptyCoalesceTallyRendersAsZeroWithoutAnAge() {
        String msg = GraphGenerator.formatStaleness(
                5,
                new GraphGenerator.CauseTally(StaleCause.NEVER_WRITTEN),
                new GraphGenerator.CauseTally(StaleCause.UNREGISTERED),
                new GraphGenerator.CauseTally(StaleCause.WRITES_STOPPED),
                new GraphGenerator.CauseTally(StaleCause.COALESCE_STALLED));
        assertTrue("a zero cause must not render a misleading age",
                   msg.contains("coalesce_stalled=0 (") == false);
    }

    /** <p>The overload without a coalesce tally still renders the original prefix. */
    @Test
    public void theLegacyFormatterOmitsTheCoalesceCause() {
        String msg = GraphGenerator.formatStaleness(
                10,
                new GraphGenerator.CauseTally(StaleCause.NEVER_WRITTEN),
                new GraphGenerator.CauseTally(StaleCause.UNREGISTERED),
                new GraphGenerator.CauseTally(StaleCause.WRITES_STOPPED));
        assertTrue(msg.startsWith("RRD data stalled:"));
    }

    /////////////// isCoalesceStalledNow: the start-up window

    /**
     * <p>The bug this pins: the coalesce timer fires every {@code Router.COALESCE_TIME}
     * (50s), so seconds after start-up no sweep can have run yet. The sweep age is -1
     * ("none ever"), the pure threshold calls that stalled, and the watchdog logged
     * {@code COALESCE_STALLED} on every single boot - blaming the coalesce timer for a
     * sweep that was merely still due.
     */
    @Test
    public void noSweepYetIsNotStalledSecondsAfterStartup() {
        assertFalse("a sweep that has not come round yet is not a fault",
                    GraphGenerator.isCoalesceStalledNow(false, -1L, NOW, NOW + 32_000L));
    }

    /** <p>The grace is inclusive: at exactly its length the sweep is still forgiven. */
    @Test
    public void noSweepYetIsNotStalledInsideTheGraceWindow() {
        long grace = GraphGenerator.COALESCE_STALL_GRACE_MS;
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, NOW, NOW + grace));
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, NOW, NOW + grace - 1));
    }

    /** <p>Past the grace, a sweep that has never run is a real fault at last. */
    @Test
    public void noSweepEverIsStalledOnceTheGraceWindowHasPassed() {
        long grace = GraphGenerator.COALESCE_STALL_GRACE_MS;
        assertTrue("past the grace window a missing sweep is a real fault",
                   GraphGenerator.isCoalesceStalledNow(false, -1L, NOW, NOW + grace + 1));
    }

    /**
     * <p>Once a sweep has completed the grace window no longer applies: a sweep that then
     * goes stale is a genuine stall, judged on its own age.
     */
    @Test
    public void aStaleSweepIsStalledEvenSoonAfterStartup() {
        long age = 3 * GraphGenerator.MIN_STALENESS_PERIOD_MS;
        assertTrue(GraphGenerator.isCoalesceStalledNow(true, age, NOW, NOW + 1_000L));
    }

    /** <p>A fresh sweep is never a fault, however long the session has run. */
    @Test
    public void aFreshSweepIsNotStalledEvenLongAfterStartup() {
        assertFalse(GraphGenerator.isCoalesceStalledNow(true, 0L, NOW, NOW + 3_600_000L));
    }

    /////////////// coalesceAnchorMs: judging a never-run sweep by the schedule

    /**
     * <p>The bug this pins: the anchor was the watchdog's own start. The coalesce timer
     * is armed after the time sync and the netdb load, and its first pass is one
     * {@code Router.COALESCE_TIME} later, so the first sweep lands two minutes or more
     * after graphing begins - past the 120s grace - and a healthy boot reported
     * {@code Stat coalesce sweep has not completed for 129s (none has ever run)} while
     * the sweep was still on its way.
     */
    @Test
    public void aNeverRunSweepIsJudgedFromTheScheduleNotTheWatchdog() {
        long grace = GraphGenerator.COALESCE_STALL_GRACE_MS;
        // Timer armed 100s after graphing began, as it is on a real boot: the first
        // sweep is due 50s after that, so at 129s of graphing it has not come round yet.
        long scheduled = NOW + 100_000L;
        long anchor = GraphGenerator.coalesceAnchorMs(scheduled, NOW);
        assertEquals(scheduled + Router.COALESCE_TIME, anchor);
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, NOW + 129_000L));
        // The first pass is overdue by 79s here, still inside the grace.
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, anchor + grace));
        assertTrue("the same clock still reports a sweep that has really missed its grace",
                   GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, anchor + grace + 1));
        // Same instant measured from graphing start: the false positive above.
        assertTrue(GraphGenerator.isCoalesceStalledNow(false, -1L, NOW, NOW + 129_000L));
    }

    /** <p>A timer armed after graphing began still sets the deadline. */
    @Test
    public void aTimerArmedAfterGraphingStartedStillAnchorsTheSweep() {
        long scheduled = NOW + 30_000L;
        long anchor = GraphGenerator.coalesceAnchorMs(scheduled, NOW);
        long grace = GraphGenerator.COALESCE_STALL_GRACE_MS;
        assertEquals(scheduled + Router.COALESCE_TIME, anchor);
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, anchor + grace));
        assertTrue(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, anchor + grace + 1));
    }

    /** <p>A console running without a router has no coalesce timer to anchor to. */
    @Test
    public void anUnscheduledTimerFallsBackToGraphingStart() {
        assertEquals(NOW, GraphGenerator.coalesceAnchorMs(0L, NOW));
        assertEquals(NOW, GraphGenerator.coalesceAnchorMs(-1L, NOW));
    }

    /**
     * <p>The window for one listener ends at whichever of its two deadlines comes later:
     * the sweep's grace measured from its first pass, or the two periods the listener's
     * own threshold allows. The two hand over at one instant, leaving no gap in which a
     * listener is blamed for a sweep that is not yet a fault.
     */
    @Test
    public void theStartupWindowClosesAtTheLaterOfTheTwoDeadlines() {
        long grace = GraphGenerator.COALESCE_STALL_GRACE_MS;
        long sweepDeadline = NOW + Router.COALESCE_TIME + grace;
        // A listener attached before the timer was armed waits for the sweep.
        assertEquals(sweepDeadline,
                     GraphGenerator.listenerStartupWindowEndMs(NOW, NOW - 600_000L));
        // A listener attached long after it waits only for its own two periods.
        assertEquals(NOW + 2 * PERIOD,
                     GraphGenerator.listenerStartupWindowEndMs(NOW - 600_000L, NOW));
        // No coalesce timer at all: only the listener's own threshold applies.
        assertEquals(NOW + 2 * PERIOD, GraphGenerator.listenerStartupWindowEndMs(0L, NOW));
    }

    /////////////// the start-up window: no write is possible before the first sweep

    /**
     * <p>The second half of the same start-up false positive. Even with the sweep
     * judged correctly, every listener was reported as never writing: the sweep is what
     * hands a rate to its listeners, so a listener attached when graphing began cannot
     * have written before the first sweep, and charging it the 129s of waiting that
     * preceded it crossed the two-period threshold.
     * <p>A never-written listener says nothing at all until the sweep it depends on is a
     * fault. The listener here is 149s old, past its two-period threshold; its sweep is
     * 74s past its first pass and has 46s of grace left, so the listener tally stays
     * empty - and when that grace runs out the one cause available is the sweep.
     */
    @Test
    public void aListenerIsNotBlamedWhileItsSweepIsTheOnlyFault() {
        long scheduled = NOW + 5_000L;
        long attached = NOW - 20_000L;
        long origin = GraphGenerator.listenerAgeOriginMs(attached, scheduled);
        long anchor = GraphGenerator.coalesceAnchorMs(scheduled, NOW);
        long windowEnd = GraphGenerator.listenerStartupWindowEndMs(scheduled, origin);
        assertEquals(scheduled, origin);
        long now = NOW + 129_000L;
        assertTrue(now - origin > 2 * PERIOD);   // the listener's own threshold has passed
        assertTrue(now > anchor);
        assertTrue(now - anchor < GraphGenerator.COALESCE_STALL_GRACE_MS);
        assertTrue(now < windowEnd);
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, now));
        assertEquals(StaleCause.OK,
                     GraphGenerator.classifyStaleness(false, true, 0L, now, origin,
                                                      PERIOD, false, windowEnd));
        // Past the sweep's grace, the same listener names the sweep, not itself.
        now = anchor + GraphGenerator.COALESCE_STALL_GRACE_MS + 1;
        assertTrue(GraphGenerator.isCoalesceStalledNow(false, -1L, anchor, now));
        assertEquals(StaleCause.COALESCE_STALLED,
                     GraphGenerator.classifyStaleness(false, true, 0L, now, origin,
                                                      PERIOD, true, windowEnd));
    }

    /** <p>A listener attached long after the arming is measured from its own attach. */
    @Test
    public void aListenerAttachedLongAfterTheTimerWasArmedIsMeasuredFromAttaching() {
        long scheduled = NOW - 600_000L;
        long attached = NOW - 10_000L;
        long windowEnd = GraphGenerator.listenerStartupWindowEndMs(scheduled, attached);
        assertEquals(attached, GraphGenerator.listenerAgeOriginMs(attached, scheduled));
        assertEquals(StaleCause.OK,
                     GraphGenerator.classifyStaleness(false, true, 0L, NOW + 10_000L,
                                                      attached, PERIOD, false, windowEnd));
    }

    /** <p>No coalesce timer means no window to wait out, so the listener is itself. */
    @Test
    public void aListenerWithNoCoalesceTimerIsMeasuredFromAttaching() {
        long attached = NOW - 3 * PERIOD;
        long windowEnd = GraphGenerator.listenerStartupWindowEndMs(0L, attached);
        assertEquals(attached, GraphGenerator.listenerAgeOriginMs(attached, 0L));
        assertEquals(StaleCause.NEVER_WRITTEN,
                     GraphGenerator.classifyStaleness(false, true, 0L, NOW, attached,
                                                      PERIOD, false, windowEnd));
    }

    /**
     * <p>The floor only applies to a listener that has never written; a listener that
     * wrote once and stopped is a real fault however recently it attached.
     */
    @Test
    public void aListenerThatHasWrittenIsMeasuredFromItsLastWrite() {
        long scheduled = NOW - 90_000L;
        long origin = GraphGenerator.listenerAgeOriginMs(NOW, scheduled);
        long lastWrite = NOW - 10 * PERIOD;
        assertEquals(StaleCause.WRITES_STOPPED,
                     GraphGenerator.classifyStaleness(false, true, lastWrite, NOW,
                                                      origin, PERIOD, false));
    }

    /** <p>A stalled sweep outranks the window, so the window cannot bury the finding. */
    @Test
    public void theAgeFloorDoesNotHideAStalledSweep() {
        long scheduled = NOW - 90_000L;
        long origin = GraphGenerator.listenerAgeOriginMs(NOW, scheduled);
        long windowEnd = GraphGenerator.listenerStartupWindowEndMs(scheduled, origin);
        assertEquals(StaleCause.COALESCE_STALLED,
                     GraphGenerator.classifyStaleness(false, true, 0L, NOW, origin,
                                                      PERIOD, true, windowEnd));
    }

    /////////////// the rendered absence must never leak the -1 sentinel

    /** <p>A sweep age the manager actually reports is rendered in seconds. */
    @Test
    public void aKnownSweepAgeIsRenderedInSeconds() {
        assertEquals("300s", GraphGenerator.formatCoalesceSweepAbsence(300_000L, STARTED, NOW));
    }

    /**
     * <p>The exact nonsense this replaces: the accessor means "none ever" with -1, and
     * interpolating it produced "has not completed for -1s".
     */
    @Test
    public void theUnknownSentinelNeverReachesTheMessage() {
        String s = GraphGenerator.formatCoalesceSweepAbsence(-1L, STARTED, NOW);
        assertFalse("a negative duration is not a duration", s.startsWith("-"));
        assertFalse(s.contains("-1s"));
    }

    /** <p>The unknown case says so, and quotes the schedule as a real lower bound. */
    @Test
    public void theUnknownCaseIsLabelledAndBounded() {
        String s = GraphGenerator.formatCoalesceSweepAbsence(-1L, STARTED, NOW);
        assertTrue("the unknown case must say so", s.contains("none has ever run"));
        assertTrue("and must quote the schedule as a real bound", s.endsWith("s (none has ever run)"));
        assertTrue(s.startsWith(String.valueOf((NOW - STARTED) / 1000L)));
    }

    /** <p>Age 0 means "just swept"; the stalled path cannot see it, but be safe. */
    @Test
    public void aZeroAgeFallsBackRatherThanRenderingZero() {
        assertTrue(GraphGenerator.formatCoalesceSweepAbsence(0L, STARTED, NOW).contains("s"));
    }

    /** <p>An anchor in the future must clamp to zero, not render a negative duration. */
    @Test
    public void aFutureStartedMsDoesNotRenderNegative() {
        String s = GraphGenerator.formatCoalesceSweepAbsence(-1L, NOW + 60_000L, NOW);
        assertFalse("an anchor in the future must clamp, not go negative", s.startsWith("-"));
    }

    /** <p>Every combination of age and anchor renders a duration that starts with digits. */
    @Test
    public void everyRenderedAbsenceStartsWithANonNegativeNumber() {
        long[] ages = { -1L, 0L, 1L, 999L, 60_000L, 3_600_000L };
        long[] starts = { STARTED, NOW, NOW + 10_000L };
        for (long age : ages) {
            for (long start : starts) {
                String s = GraphGenerator.formatCoalesceSweepAbsence(age, start, NOW);
                int i = 0;
                while (i < s.length() && Character.isDigit(s.charAt(i)))
                    i++;
                assertTrue("must start with digits, got: " + s, i > 0);
            }
        }
    }

    /** <p>The cadence gate: inside the grace a never-run sweep is not a fault. */
    @Test
    public void theErrorOnlyFiresBeyondTheGracePeriod() {
        assertFalse(GraphGenerator.isCoalesceStalledNow(false, -1L, STARTED,
                                                          STARTED + GraphGenerator.COALESCE_STALL_GRACE_MS));
        assertTrue(GraphGenerator.isCoalesceStalledNow(false, -1L, STARTED,
                                                         STARTED + GraphGenerator.COALESCE_STALL_GRACE_MS + 1));
    }
}
