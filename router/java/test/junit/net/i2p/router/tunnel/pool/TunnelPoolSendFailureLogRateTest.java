package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the per-pool rate limit on data-phase failure and condemnation log
 * lines, {@link TunnelPool#shouldLogSendFailure(long, long)}.
 *
 * <p>One congestion event can time out on every tunnel a client races, and
 * each timeout reported one INFO plus, over the bar, one WARN. Unthrottled that
 * produced 2598 lines in 55 minutes, in bursts of 40-70 inside a single second.
 * The pool state changes are never throttled — only the log line is.
 *
 * @since 0.9.71+
 */
public class TunnelPoolSendFailureLogRateTest {

    /**
     * <p>Runs the cases. Both helpers under test are static and hold nothing, so no
     * router or pool is needed.
     */
    public TunnelPoolSendFailureLogRateTest() {
    }

    /** <p>The per-pool gap between data-phase failure and condemnation lines, ms. */
    private static final long INTERVAL = 10_000L;

    /** <p>The gap after which an unchanged soft-failure state is restated, ms. */
    private static final long RESTATE = 5L * 60 * 1000;

    /** <p>A point well past uptime, so the clock comparisons are unambiguous. */
    private static final long BASE = 1_000_000L;

    /**
     * <p>The first line after a quiet period is written.
     */
    @Test
    public void firstLineAfterAQuietPeriodIsLogged() {
        assertTrue(TunnelPool.shouldLogSendFailure(1_000_000L, 0));
    }

    /**
     * <p>Two reports in the same millisecond produce one line.
     */
    @Test
    public void sameMillisecondIsSuppressed() {
        long now = 1_000_000L;
        assertFalse(TunnelPool.shouldLogSendFailure(now, now));
    }

    /**
     * <p>Anything inside the interval is suppressed, up to but not including the
     * boundary.
     */
    @Test
    public void withinTheIntervalIsSuppressed() {
        long base = 1_000_000L;
        assertFalse(TunnelPool.shouldLogSendFailure(base + 1, base));
        assertFalse(TunnelPool.shouldLogSendFailure(base + INTERVAL - 1, base));
    }

    /**
     * <p>The boundary itself is inclusive.
     */
    @Test
    public void exactlyAtTheIntervalIsLogged() {
        long base = 1_000_000L;
        assertTrue(TunnelPool.shouldLogSendFailure(base + INTERVAL, base));
    }

    /**
     * <p>A burst of reports inside one interval yields a single line.
     */
    @Test
    public void aBurstYieldsOneLinePerInterval() {
        // The observed failure mode: 70 condemns in a 10ms window. The first
        // report is the one that logs, the rest are inside the interval.
        long base = 1_000_000L;
        int lines = 0;
        long last = 0;
        for (int i = 0; i < 70; i++) {
            long now = base + (i * 10L);
            if (TunnelPool.shouldLogSendFailure(now, last)) {
                lines++;
                last = now;
            }
        }
        assertEquals("a burst inside one interval must produce exactly one line", 1, lines);
    }

    /**
     * <p>A sustained stream is throttled, not silenced: the signal keeps arriving at
     * the interval.
     */
    @Test
    public void sustainedFailuresAreThrottledNotSilenced() {
        // Over 10 minutes at one failure per second, the limit must still report
        // regularly: the point is to throttle, not to hide the signal.
        long base = 1_000_000L;
        long last = 0;
        int lines = 0;
        for (long t = base; t < base + 600_000L; t += 1000L) {
            if (TunnelPool.shouldLogSendFailure(t, last)) {
                lines++;
                last = t;
            }
        }
        assertEquals(600_000L / INTERVAL, lines);
    }

    /**
     * <p>A backwards clock step cannot wedge the stream shut for good.
     */
    @Test
    public void clockGoingBackwardsDoesNotSuppressForever() {
        // A backwards step makes now - last negative; the comparison must still
        // permit a later line rather than wedging the stream.
        long base = 1_000_000L;
        assertFalse(TunnelPool.shouldLogSendFailure(base - 5_000L, base));
        assertTrue(TunnelPool.shouldLogSendFailure(base + INTERVAL, base));
    }

    // ---- shouldWarnStressSpare ----

    /**
     * <p>The first time a pool keeps a soft-failing tunnel in service, the row is
     * written whatever the clock says.
     */
    @Test
    public void theFirstSoftFailureStateIsReported() {
        assertTrue(TunnelPool.shouldWarnStressSpare(true, BASE, BASE));
    }

    /**
     * <p>An unchanged state is held back. This is the measured defect: one pool wrote
     * 111 byte-identical rows in 21 minutes - {@code Build success: 65% * Soft
     * failures: 32} each - because the pool re-enters the branch on every soft failure
     * while the printed values sit still.
     */
    @Test
    public void anUnchangedStateIsNotRestatedOnEveryVisit() {
        long last = BASE;
        int lines = 0;
        for (long t = BASE; t < BASE + 21L * 60 * 1000; t += 11_000L) {
            if (TunnelPool.shouldWarnStressSpare(false, t, last)) {
                lines++;
                last = t;
            }
        }
        assertEquals("21 minutes of an unchanged state restates itself on the 5-minute gap",
                     4, lines);
    }

    /**
     * <p>A state that moves is reported at once, however recently the previous row was
     * written - the whole point of the row is the movement.
     */
    @Test
    public void aChangedStateIsReportedImmediately() {
        assertTrue(TunnelPool.shouldWarnStressSpare(true, BASE + 1, BASE));
    }

    /**
     * <p>A standing condition is still restated on the restate gap, so a log that goes
     * quiet on it cannot be mistaken for one where it ended.
     */
    @Test
    public void anUnchangedStateIsRestatedOnTheGap() {
        assertFalse(TunnelPool.shouldWarnStressSpare(false, BASE + RESTATE - 1, BASE));
        assertTrue(TunnelPool.shouldWarnStressSpare(false, BASE + RESTATE, BASE));
    }

    /**
     * <p>A backwards clock step with an unchanged state suppresses that visit but does
     * not wedge the row shut forever.
     */
    @Test
    public void aBackwardsClockStepDoesNotSilenceTheStateForever() {
        assertFalse(TunnelPool.shouldWarnStressSpare(false, BASE - 5_000L, BASE));
        assertTrue(TunnelPool.shouldWarnStressSpare(false, BASE + RESTATE, BASE));
    }

    // ---- stressSpareStateChanged ----

    /**
     * <p>The first time a pool reports the state there is nothing to compare with, so
     * it is a change whatever the values are.
     */
    @Test
    public void theFirstReportIsAlwaysAChange() {
        assertTrue(TunnelPool.stressSpareStateChanged(-1, -1, 65, 3));
        assertTrue(TunnelPool.stressSpareStateChanged(65, -1, 65, 3));
    }

    /**
     * <p>Drift inside the bands is not a state change. The build-success figure is a
     * moving average, and a tunnel crossing the soft removal bar and back on
     * consecutive sweeps moves the kept count by one, so on nearly every sweep both
     * figures differ from the last row.
     */
    @Test
    public void driftInsideTheBandsIsNotAChange() {
        assertFalse(TunnelPool.stressSpareStateChanged(65, 3, 66, 3));
        assertFalse(TunnelPool.stressSpareStateChanged(65, 3, 65, 4));
        assertFalse(TunnelPool.stressSpareStateChanged(65, 3, 65, 2));
        assertFalse(TunnelPool.stressSpareStateChanged(65, 3, 68, 3));
    }

    /**
     * <p>A move across a band is a change in either direction - a pool recovering is
     * as worth a row as one getting worse.
     */
    @Test
    public void aBandMoveIsAChangeInEitherDirection() {
        assertTrue(TunnelPool.stressSpareStateChanged(65, 3, 70, 3));
        assertTrue(TunnelPool.stressSpareStateChanged(65, 3, 60, 3));
        assertTrue(TunnelPool.stressSpareStateChanged(65, 3, 65, 5));
        assertTrue(TunnelPool.stressSpareStateChanged(65, 3, 65, 1));
    }

    /**
     * <p>Over a sustained build-stress event the row tracks the state, not the sweep
     * count: 21 minutes of sweeps, with both printed figures drifting as they do
     * live, yields a handful of rows where reporting any difference yields one per
     * sweep. The floor of that handful is the restate interval, so a quiet log
     * cannot be read as the condition having ended.
     */
    @Test
    public void aSustainedEventReportsTheStateNotEverySweep() {
        int sweeps = 21 * 60 * 1000 / 15_000 + 1;
        int bandRule = countStressSpareRows(true);
        int exactRule = countStressSpareRows(false);
        assertEquals(85, sweeps);
        assertTrue("expected a handful of rows from the band rule, got " + bandRule,
                   bandRule <= 12);
        assertTrue("the standing state must still be restated, got " + bandRule,
                   bandRule >= 4);
        assertTrue("the band rule must report less often than an exact-difference rule: " +
                   bandRule + " vs " + exactRule, bandRule < exactRule);
    }

    /**
     * <p>Runs 21 minutes of ensure sweeps, one every 15 seconds, with the two printed
     * figures drifting as they do live - success wandering by a point or two, the
     * kept-tunnel count jittering by one - and returns how many rows the gate writes.
     *
     * @param useBands true to treat only a band move as a state change, false to
     *                 treat any difference as one
     * @return the number of rows written
     */
    private static int countStressSpareRows(boolean useBands) {
        int lastPct = 65;
        int lastKept = 2;
        long last = BASE;
        int rows = 0;
        int sweep = 0;
        for (long t = BASE; t < BASE + 21L * 60 * 1000; t += 15_000L) {
            sweep++;
            int pct = 65 + (sweep % 3) - 1;
            int kept = 3 + (sweep % 2);
            boolean changed = useBands
                ? TunnelPool.stressSpareStateChanged(lastPct, lastKept, pct, kept)
                : pct != lastPct || kept != lastKept;
            if (TunnelPool.shouldWarnStressSpare(changed, t, last)) {
                rows++;
                last = t;
                lastPct = pct;
                lastKept = kept;
            }
        }
        return rows;
    }
}
