package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * <p>Tests the dead-band {@link Tuner#confirmReversal} now sits in front of every
 * param's value change.
 *
 * <p>A param's {@code computeTarget()} compares one observed stat against one
 * threshold, so a stat that hovers on that threshold sends the param one step
 * up on one pass and one step down on the next, every tuning cycle, forever.
 * Over one log rotation on a live router {@code netdb.maxSearchTime} moved 44
 * times and 10 of those moves went straight back to where the previous pass
 * had just put it; {@code i2p.streaming.minPacingRate} moved 50 times with 4
 * such reversals and {@code i2ptunnel.serverIO.threads} 67 times - 374 param
 * writes, each one rewriting autotune.config and writing an INFO line, in
 * 17 minutes.
 *
 * <p>Two cycles of confirmation is not enough when the signal's own period is a
 * measurement window. Measured over 2h08m on a live router, 34 parameters moved
 * 1,989 times - one write every 3.9 seconds - 88% of them by no more than one
 * step, and 30% of consecutive writes went back the way the previous one came.
 * {@code i2p.tunnel.build.requestTimeout} alone moved 343 times with 178
 * reversals, a direction change every 43 seconds, because its rule floors at the
 * measured floor on one branch and raises by one step on another. An undo is now
 * held for a whole stat window; a reversal to somewhere the param has not stood
 * since its last move still lands in two.
 *
 * @since 0.9.72+
 */
public class TunerReversalConfirmTest {

    /** <p>Cycle length the replayed live sequences were produced on. */
    private static final long SLOW = Tuner.SLOW_CYCLE_MS;

    /** <p>Cycle length the transport worker params are retuned on. */
    private static final long FAST = Tuner.FAST_CYCLE_MS;

    /**
     * <p>The reversal-confirmation cases. Every case calls the static decision, so
     * the instance holds no state and needs no router or param.
     */
    public TunerReversalConfirmTest() {
    }

    /** <p>One cycle of a stat is noise, so a reversal has to survive two of them. */
    @Test
    public void reversalNeedsTwoCycles() {
        assertEquals(2 * Tuner.SLOW_CYCLE_MS, Tuner.REVERSAL_CONFIRM_MS);
        assertEquals(2, Tuner.confirmCycles(Tuner.REVERSAL_CONFIRM_MS, Tuner.SLOW_CYCLE_MS));
    }

    /**
     * <p>A move that only walks the param back over ground its last move covered
     * has to survive a full stat window, not two cycles: the slow cycle is a
     * quarter of the fastest bucket a rule reads, so two cycles is the same
     * closed window read twice.
     */
    @Test
    public void undoNeedsAWholeWindow() {
        assertEquals(Tuner.STAT_PERIOD, Tuner.UNDO_CONFIRM_MS);
        assertEquals(4, Tuner.confirmCycles(Tuner.UNDO_CONFIRM_MS, Tuner.SLOW_CYCLE_MS));
    }

    /**
     * <p>The windows are held in time because the Tuner does not run one cycle: the
     * transport worker params are retuned every {@code FAST_CYCLE_MS}, and a
     * gate counted in fixed passes gave them a third of the damping the counts were
     * calibrated on. {@code udp.peer.maxRTO} reversed direction 132 times in 5h20m
     * on that cycle, 1,822 writes in all.
     * <p>Same wall clock, three times the passes, and a window that is not a whole
     * multiple of the cycle is never under-counted.
     */
    @Test
    public void fastCycleGetsTheSameWallClock() {
        assertEquals(6, Tuner.confirmCycles(Tuner.REVERSAL_CONFIRM_MS, FAST));
        assertEquals(12, Tuner.confirmCycles(Tuner.UNDO_CONFIRM_MS, FAST));
        // a fresh reversal is held for five fast passes and lands on the sixth
        assertEquals(10, Tuner.confirmReversal(10, 11, -1, 4, false, false, FAST));
        assertEquals(11, Tuner.confirmReversal(10, 11, -1, 5, false, false, FAST));
        // an undo outlives the whole fast-cycle window of the same stat
        assertEquals(10, Tuner.confirmReversal(10, 11, -1, 10, false, true, FAST));
        assertEquals(11, Tuner.confirmReversal(10, 11, -1, 11, false, true, FAST));
    }

    /** <p>A window shorter than one pass still costs a pass, and no cycle costs one. */
    @Test
    public void confirmCyclesNeverRoundsBelowOne() {
        assertEquals(1, Tuner.confirmCycles(1, Tuner.SLOW_CYCLE_MS));
        assertEquals(1, Tuner.confirmCycles(0, Tuner.SLOW_CYCLE_MS));
        assertEquals(1, Tuner.confirmCycles(Tuner.REVERSAL_CONFIRM_MS, 0));
        assertEquals(1, Tuner.confirmCycles(Tuner.REVERSAL_CONFIRM_MS, -1));
        // 45s over a 10s cycle is five passes, not four
        assertEquals(5, Tuner.confirmCycles(45 * 1000, 10 * 1000));
    }

    /** <p>A param that has not moved yet is never held - startup is not a reversal. */
    @Test
    public void firstMoveIsNeverHeld() {
        assertEquals(11, Tuner.confirmReversal(10, 11, 0, 0, false, false, SLOW));
        assertEquals(9, Tuner.confirmReversal(10, 9, 0, 0, false, false, SLOW));
    }

    /**
     * <p>A move in the direction the param already moved is applied on the cycle it
     * is asked for: a genuine trend is not slowed by the dead-band.
     */
    @Test
    public void trendMovesEveryCycle() {
        assertEquals(9, Tuner.confirmReversal(10, 9, -1, 0, false, true, SLOW));
        assertEquals(9, Tuner.confirmReversal(10, 9, -1, 5, false, true, SLOW));
        assertEquals(11, Tuner.confirmReversal(10, 11, 1, 0, false, true, SLOW));
    }

    /**
     * <p>The defect. A fresh reversal away from the last move is held on the cycle
     * it appears, so a stat that crosses its threshold for one pass out of two
     * leaves the param where it was instead of walking it back and forth.
     */
    @Test
    public void freshReversalIsHeld() {
        assertEquals(10, Tuner.confirmReversal(10, 11, -1, 0, false, false, SLOW));
        assertEquals(10, Tuner.confirmReversal(10, 9, 1, 0, false, false, SLOW));
    }

    /** <p>A reversal that persists is applied on the confirming cycle. */
    @Test
    public void sustainedReversalLands() {
        assertEquals(11, Tuner.confirmReversal(10, 11, -1, 1, false, false, SLOW));
        assertEquals(9, Tuner.confirmReversal(10, 9, 1, 1, false, false, SLOW));
    }

    /**
     * <p>The second half of the defect, measured live over 2h08m: a param whose
     * signal straddles one threshold asks for the reversal on pass after pass, so
     * two cycles of confirmation delays the walk without damping it.
     * {@code i2p.tunnel.build.requestTimeout} moved 343 times with 178 reversals,
     * a direction change every 43 seconds. An undo is held until the ask has
     * survived a whole measurement window.
     */
    @Test
    public void sustainedUndoIsHeldPastTwoCycles() {
        assertEquals(10, Tuner.confirmReversal(10, 11, -1, 1, false, true, SLOW));
        assertEquals(10, Tuner.confirmReversal(10, 11, -1, 2, false, true, SLOW));
        assertEquals(11, Tuner.confirmReversal(10, 11, -1, 3, false, true, SLOW));
    }

    /**
     * <p>A reversal to a value the param has not stood at since its last move is
     * not an undo and keeps the short confirmation: the signal has moved somewhere
     * new, which is evidence a real turnaround, not a threshold straddle.
     */
    @Test
    public void reversalPastTheLastMoveIsNotAnUndo() {
        assertEquals(12, Tuner.confirmReversal(10, 12, -1, 1, false, false, SLOW));
    }

    /**
     * <p>The recovery path is exempt: a param that has diverged from its default
     * and has the stat turn against that divergence snaps back on the cycle it
     * is asked for, exactly as before the dead-band.
     */
    @Test
    public void recoveryIsNeverHeld() {
        assertEquals(9, Tuner.confirmReversal(10, 9, 1, 0, true, true, SLOW));
        assertEquals(11, Tuner.confirmReversal(10, 11, -1, 0, true, true, SLOW));
    }

    /** <p>A converged cycle is not a move and is never rewritten. */
    @Test
    public void convergedCycleChangesNothing() {
        assertEquals(10, Tuner.confirmReversal(10, 10, 1, 0, false, true, SLOW));
        assertEquals(10, Tuner.confirmReversal(10, 10, -1, 3, true, true, SLOW));
    }

    /**
     * <p>A move that retraces part or all of the last one is an undo; a move past
     * the value the param held before that move is not.
     */
    @Test
    public void undoIsTheSpanTheLastMoveCovered() {
        // walked 12 -> 10, so anything back up to 12 retraces it
        assertTrue(Tuner.undoesMove(10, 11, 12));
        assertTrue(Tuner.undoesMove(10, 12, 12));
        assertTrue(Tuner.undoesMove(10, 10, 12));
        // 13 is above where the param stood before the move: a turnaround
        assertFalse(Tuner.undoesMove(10, 13, 12));
        // same in the other direction
        assertTrue(Tuner.undoesMove(12, 11, 10));
        assertFalse(Tuner.undoesMove(12, 9, 10));
    }

    /** <p>A param that has never moved has no ground to retrace. */
    @Test
    public void noPreviousMoveIsNoUndo() {
        assertFalse(Tuner.undoesMove(10, 11, Tuner.NO_PREVIOUS_MOVE));
        assertFalse(Tuner.undoesMove(10, 9, Tuner.NO_PREVIOUS_MOVE));
    }

    /**
     * <p>The live oscillation, replayed. {@code netdb.maxSearchTime} was asked for
     * 29000, 28000, 27000, 26000, then back up 27000, 28000, 29000, 30000, then
     * down again - 44 asks in one rotation, 10 of them immediate reversals.
     * Run through the same state machine {@code applyTarget()} now keeps, the
     * immediate reversals stop landing and the value stops walking.
     */
    @Test
    public void liveOscillationStopsWalking() {
        int[] asked = {28000, 27000, 26000, 27000, 28000, 29000, 30000, 29000,
                       28000, 27000, 26000, 27000, 28000, 29000, 28000, 27000};
        List<Integer> applied = apply(asked, 29000, false);
        assertEquals("every ask in the live sequence is a step, none is a recovery",
                     0, immediateReversals(applied));
        assertTrue("the dead-band moved fewer values than it was asked for",
                   applied.size() < asked.length);

        List<Integer> before = apply(asked, 29000, true);
        assertTrue("without the dead-band the same asks reverse themselves",
                   immediateReversals(before) > 0);
        assertEquals("no ask is dropped when nothing is held", asked.length, before.size());
    }

    /**
     * <p>The floor bounce, replayed. {@code i2p.tunnel.build.requestTimeout} was
     * asked 537 times in 2h08m and moved 343 of them, 178 of those straight back
     * the way the previous move came, because its rule's decrease branch floors at
     * the measured floor while its ramp branch raises by one step. Replayed with
     * the undo confirmation, the value stops walking across that boundary.
     */
    @Test
    public void floorBounceStopsWalking() {
        int[] asked = {5000, 5000, 6000, 6000, 7000, 7000, 6000, 5521, 5521, 6521,
                       6521, 5594, 7594, 7594, 6693, 6693, 5693, 5000, 5000, 6000,
                       6000, 5000, 5000, 6000, 6000, 5000, 6000, 7000, 7000, 6000};
        int before = apply(asked, 5000, true).size();
        int after = apply(asked, 5000, false).size();
        assertTrue("the undo confirmation moves the param less often than it is asked (" +
                   before + " vs " + after + ")", after < before);
        assertTrue("a signal that keeps asking still gets the param there eventually",
                   !apply(asked, 5000, false).isEmpty());
    }

    /**
     * <p>Replay of the per-cycle state {@code applyTarget()} keeps.
     *
     * @param asked the target each cycle asked for, in order
     * @param start the value the param holds at the first cycle
     * @param noDeadBand true to apply every ask, the way the Tuner did before
     *                   the confirmation existed
     * @return the values actually applied, in order
     */
    private static List<Integer> apply(int[] asked, int start, boolean noDeadBand) {
        List<Integer> applied = new ArrayList<>();
        int current = start;
        int lastDir = 0;
        int held = 0;
        int preMove = Tuner.NO_PREVIOUS_MOVE;
        for (int target : asked) {
            if (target == current) {
                lastDir = 0;
                held = 0;
                continue;
            }
            int next = noDeadBand ? target
                                  : Tuner.confirmReversal(current, target, lastDir, held, false,
                                                          Tuner.undoesMove(current, target,
                                                                           preMove), SLOW);
            if (next == current) {
                held++;
            } else {
                applied.add(next);
                preMove = current;
                lastDir = next > current ? 1 : -1;
                held = 0;
                current = next;
            }
        }
        return applied;
    }

    /**
     * @param values the applied values in order, each one step from the last
     * @return how many moves went straight back to the value the move before
     *         them came from
     */
    private static int immediateReversals(List<Integer> values) {
        int rev = 0;
        for (int i = 2; i < values.size(); i++) {
            int a = values.get(i - 2);
            int b = values.get(i - 1);
            int c = values.get(i);
            if (c == a && b != a) {rev++;}
        }
        return rev;
    }
}
