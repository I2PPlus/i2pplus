package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests whether a parameter's moves are answered by the stat it reads.
 * <p>A hill-climb inside a band cannot tell a lever that works from a lever that
 * does nothing: both walk to an end of the band and stay there, and the pinned
 * tally reads the same either way. Measured on a live router, 90 of 131
 * parameters sat at a bound, and the row could not say how many of them were
 * there because the band is too narrow and how many because the rule moves a
 * value its signal never reacts to. These tests pin the count that separates
 * them - it counts only, and changes no decision.
 *
 * @since 0.9.72+
 */
public class TunerDeadLeverTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerDeadLeverTest() {
    }

    /**
     * <p>A reading inside the deadband has not moved: the band is relative because
     * readings span from a build rate near 50 to a timeout near 5,000ms, and a
     * 1% shift of a timeout is 50ms while a 1% shift of a rate is nothing.
     */
    @Test
    public void testInsideTheDeadbandHasNotMoved() {
        assertFalse(Tuner.statMoved(5000, 5050));
        assertFalse(Tuner.statMoved(50, 50.4));
        assertFalse(Tuner.statMoved(0, 0));
    }

    /** <p>Past the deadband it has, in either direction. */
    @Test
    public void testPastTheDeadbandHasMoved() {
        assertTrue(Tuner.statMoved(5000, 5200));
        assertTrue(Tuner.statMoved(5000, 4800));
        assertTrue(Tuner.statMoved(0, 0.001));
    }

    /**
     * <p>A missing reading counts as moved. Absence of data says nothing about
     * whether the lever works, so it must not be tallied as an unanswered move.
     */
    @Test
    public void testAMissingReadingCountsAsMoved() {
        assertTrue(Tuner.statMoved(Double.NaN, 5000));
        assertTrue(Tuner.statMoved(5000, Double.NaN));
        assertTrue(Tuner.statMoved(Double.NaN, Double.NaN));
    }

    /** <p>No history, or a single cycle, has no move to judge. */
    @Test
    public void testTooFewCyclesIsNoMoves() {
        assertEquals(0, Tuner.deadLeverMoves(null, null, 0));
        assertEquals(0, Tuner.deadLeverMoves(new int[4], new double[4], 0));
        assertEquals(0, Tuner.deadLeverMoves(new int[] { 5 }, new double[] { 1 }, 1));
    }

    /** <p>Every move answered by its own cycle is a working lever. */
    @Test
    public void testAnsweredMovesAreNotCounted() {
        int[] values = { 10, 11, 12 };
        double[] stats = { 100, 130, 170 };
        assertEquals(0, Tuner.deadLeverMoves(values, stats, 3));
    }

    /** <p>A value that walks while the stat sits still is counted, newest first. */
    @Test
    public void testUnansweredMovesAreCounted() {
        int[] values = { 10, 11, 12, 13 };
        double[] stats = { 100, 100.5, 101, 99.5 };
        assertEquals(3, Tuner.deadLeverMoves(values, stats, 4));
    }

    /**
     * <p>The run is a trailing one: an answered move further back is not part of the
     * current walk, so a lever that only recently stopped answering is counted
     * from where it stopped.
     */
    @Test
    public void testTheRunStopsAtTheLastAnsweredMove() {
        int[] values = { 10, 11, 12, 13, 14 };
        double[] stats = { 100, 200, 200, 201, 200 };
        assertEquals(3, Tuner.deadLeverMoves(values, stats, 5));
    }

    /** <p>Cycles that held the value are skipped, not counted and not a break. */
    @Test
    public void testHoldingStillIsNeitherCountedNorABreak() {
        int[] values = { 10, 10, 11, 11, 12 };
        double[] stats = { 100, 100, 100, 100, 100 };
        assertEquals(2, Tuner.deadLeverMoves(values, stats, 5));
    }

    /** <p>A missing reading in the middle answers the move beside it. */
    @Test
    public void testAMissingReadingBreaksTheRun() {
        int[] values = { 10, 11, 12 };
        double[] stats = { Double.NaN, 100, 100 };
        assertEquals(1, Tuner.deadLeverMoves(values, stats, 3));
    }

    /**
     * <p>The history arrays are a fixed ring, so entries past the count are stale
     * and must not be read, and a count larger than the arrays must not run off
     * the end.
     */
    @Test
    public void testOnlyTheValidEntriesAreRead() {
        int[] values = { 10, 11, 99, 99 };
        double[] stats = { 100, 100, 1, 1 };
        assertEquals(1, Tuner.deadLeverMoves(values, stats, 2));
        int[] walked = { 10, 10, 11, 12 };
        double[] flat = { 100, 100, 100, 100 };
        assertEquals(2, Tuner.deadLeverMoves(walked, flat, 9));
    }

    /** <p>The threshold the tally uses is a counted finding, not a single cycle. */
    @Test
    public void testThresholdIsThreeMoves() {
        assertEquals(3, Tuner.DEAD_LEVER_MOVES);
        int[] four = { 10, 11, 12, 13 };
        int[] three = { 10, 11, 12 };
        double[] flat = { 100, 100, 100, 100 };
        assertTrue(Tuner.deadLeverMoves(four, flat, 4) >= Tuner.DEAD_LEVER_MOVES);
        assertFalse(Tuner.deadLeverMoves(three, flat, 3) >= Tuner.DEAD_LEVER_MOVES);
    }
}
