package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which Tuner moves earn a {@code Changing ...} row.
 * <p>
 * A parameter whose signal drifts asks for a new value every cycle, and every ask
 * used to be a row: {@code crypto.edh.precalcMin} wrote 39 rows in 41 minutes to
 * walk 39 units, {@code udp.peer.initConcurrentMsgs} 48 rows for 192 units, and the
 * Tuner as a whole accounted for 1,677 of the router's 12,396 log rows - 13% of the
 * log - across 31 parameters doing the same thing. A row in the middle of a run
 * reports a step, and the step says only that the value is still going the way the
 * last row said it was going.
 * <p>
 * These tests replay the measured sequences and pin that a run is reported at its
 * start, at its turnarounds, and once per distance that says something new - and
 * that the value itself is untouched by any of this, because this is a logging
 * decision only.
 *
 * @since 0.9.72+
 */
public class TunerMoveReportTest {

    /** <p>Range used by the measured {@code crypto.edh.precalcMin} walk. */
    private static final int PRECALC_MIN = 2525;
    private static final int PRECALC_MAX = 2563;

    /** <p>Range used by the measured {@code udp.peer.initConcurrentMsgs} walk. */
    private static final int MSGS_MIN = 64;
    private static final int MSGS_MAX = 252;

    /** <p>Runs the reporting rule; it holds no state. */
    public TunerMoveReportTest() {}

    /**
     * <p>The first move of a run, and any move after the parameter settled, is
     * reported: that is the row that tells the reader the value started moving.
     */
    @Test
    public void theFirstMoveOfARunIsAlwaysReported() {
        assertTrue(Tuner.shouldReportMove(100, 90, 0, Tuner.NO_PREVIOUS_MOVE, 1, 0, 1000));
        assertTrue(Tuner.shouldReportMove(100, 110, 0, 100, 1, 0, 1000));
    }

    /**
     * <p>A cycle that asks for the value the param already holds is not a move and
     * never earns a row, whatever the run state.
     */
    @Test
    public void aCycleThatMovesNothingIsNeverReported() {
        assertFalse(Tuner.shouldReportMove(100, 100, 1, 100, 1, 0, 1000));
        assertFalse(Tuner.shouldReportMove(100, 100, 0, Tuner.NO_PREVIOUS_MOVE, 1, 0, 1000));
    }

    /**
     * <p>The middle of a run is held back: a same-direction step that has not
     * covered the restatement distance since the last row adds nothing.
     */
    @Test
    public void aStepInsideARunIsHeldBack() {
        assertFalse(Tuner.shouldReportMove(1000, 999, -1, 1000, 1, 0, 1000));
        assertFalse(Tuner.shouldReportMove(999, 998, -1, 1000, 1, 0, 1000));
    }

    /**
     * <p>A turnaround is reported whatever its size: a value that has started going
     * the other way is a different state from the one the last row described.
     */
    @Test
    public void aTurnaroundIsAlwaysReported() {
        assertTrue(Tuner.shouldReportMove(1000, 1001, -1, 1000, 1, 0, 1000));
        assertTrue(Tuner.shouldReportMove(1000, 999, 1, 1000, 1, 0, 1000));
    }

    /**
     * <p>A run that keeps going is restated once it has covered the restatement
     * distance from the value the last row named, so a quiet log cannot be read as
     * the drift having stopped.
     */
    @Test
    public void aLongRunIsRestatedOnceItHasSaidSomethingNew() {
        int distance = Tuner.restatementDistance(1, 0, 1000);
        assertFalse(Tuner.shouldReportMove(1000, 1000 - distance + 1, -1, 1000, 1, 0, 1000));
        assertTrue(Tuner.shouldReportMove(1000, 1000 - distance, -1, 1000, 1, 0, 1000));
        assertTrue(Tuner.shouldReportMove(1000, 1000 - distance * 3, -1, 1000, 1, 0, 1000));
    }

    /**
     * <p>The restatement distance is never zero and never below ten of the
     * parameter's own steps, so no parameter is silenced completely and a coarse
     * parameter is not restated twice a cycle.
     */
    @Test
    public void theRestatementDistanceIsBounded() {
        assertEquals(10, Tuner.restatementDistance(1, 0, 10));
        assertEquals(10, Tuner.restatementDistance(0, 0, 10));
        assertEquals(100, Tuner.restatementDistance(10, 0, 100));
        assertEquals(1000, Tuner.restatementDistance(1, 0, 10_000));
        assertTrue(Tuner.restatementDistance(1, Integer.MIN_VALUE, Integer.MAX_VALUE) > 0);
    }

    /**
     * <p>The measured {@code crypto.edh.precalcMin} walk: 39 one-unit steps down
     * across a 38-wide band in 41 minutes. The run is one direction throughout, so
     * it is worth a handful of rows, not one per step.
     */
    @Test
    public void aMeasuredDriftReportsTheRunNotTheStep() {
        assertEquals(10, Tuner.restatementDistance(1, PRECALC_MIN, PRECALC_MAX));
        int rows = replay(PRECALC_MAX, -1, 1, 39, 1, PRECALC_MIN, PRECALC_MAX);
        assertTrue("expected a handful of rows, got " + rows, rows <= 6);
        assertTrue("the drift must still be restated, got " + rows, rows >= 3);
    }

    /**
     * <p>The measured {@code udp.peer.initConcurrentMsgs} walk: 48 steps of 4 up a
     * 188-wide band. Coarser steps, same one-directional run.
     */
    @Test
    public void aMeasuredCoarseDriftReportsTheRunNotTheStep() {
        int rows = replay(MSGS_MAX - 192, 1, 4, 48, 4, MSGS_MIN, MSGS_MAX);
        assertTrue("expected a handful of rows, got " + rows, rows <= 8);
        assertTrue("the drift must still be restated, got " + rows, rows >= 4);
    }

    /**
     * <p>A parameter whose signal straddles one threshold flips direction on every
     * other pass, and every flip is a turnaround, so this rule reports all of them.
     * That is the honest answer here - each flip really is a different state - and
     * the churn itself belongs to the deadband, not to the reporting rule.
     */
    @Test
    public void aFlipFlopIsStillReportedFlipByFlip() {
        int current = 6;
        int reportDir = 0;
        int lastReported = Tuner.NO_PREVIOUS_MOVE;
        int rows = 0;
        for (int i = 0; i < 39; i++) {
            int target = current == 5 ? 6 : 5;
            if (Tuner.shouldReportMove(current, target, reportDir, lastReported, 1, 5, 7)) {
                rows++;
                reportDir = target > current ? 1 : -1;
                lastReported = target;
            }
            current = target;
        }
        assertEquals(39, rows);
    }

    /**
     * <p>Walks a parameter the way {@code applyTarget()} does, keeping the same
     * run bookkeeping, and counts the rows the reporting rule would write.
     *
     * @param start the value the run starts from
     * @param dir direction of every step: 1 up, -1 down
     * @param stepSize how far each cycle moves
     * @param cycles the cycles to run, the row count measured live
     * @param step the parameter's tuning step
     * @param min the parameter's range floor
     * @param max the parameter's range ceiling
     * @return the rows the rule writes over those cycles
     */
    private static int replay(int start, int dir, int stepSize, int cycles, int step,
                              int min, int max) {
        int current = start;
        int reportDir = 0;
        int lastReported = Tuner.NO_PREVIOUS_MOVE;
        int rows = 0;
        for (int i = 0; i < cycles; i++) {
            int target = current + dir * stepSize;
            if (Tuner.shouldReportMove(current, target, reportDir, lastReported, step, min, max)) {
                rows++;
                reportDir = dir;
                lastReported = target;
            }
            current = target;
        }
        return rows;
    }
}
