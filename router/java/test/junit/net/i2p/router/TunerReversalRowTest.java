package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a reversal the Tuner holds instead of applying.
 *
 * <p>A held reversal is one of two findings, and they are held for different lengths:
 * an ask that lands back on the value the last move walked away from is an undo and
 * waits a whole stat window, an ask that goes clear of it is a real turnaround and
 * waits two cycles. The live row read {@code Held the reversal for udp.peer.minRTO ->
 * Asked for 238 again, pass 10 of 12} followed by {@code * Retraces the last move} on
 * a line of its own - 76 characters spent without naming the value at issue, and the
 * one clause that distinguished the two kinds was three words on a continuation line
 * with nothing to check them against.
 *
 * @since 0.9.72+
 */
public class TunerReversalRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A parameter name as long as any the Tuner ships. */
    private static final String LONG_NAME = "tunnel.peerSelection.activityWindowMultiplier";

    /** <p>Holds no state; the row is a static that takes its inputs as arguments. */
    public TunerReversalRowTest() {
    }

    /**
     * <p>An undo names the value it would return to. That value is the whole claim -
     * without it the reader cannot tell an undo from any other held reversal, and
     * cannot check the Tuner's judgement at all.
     */
    @Test
    public void anUndoNamesTheValueItWouldReturnTo() {
        String row = Tuner.reversalHoldRow("udp.peer.minRTO", 238, 10, 12, 2596);
        assertTrue(row, row.contains("Undoing the move from 2596"));
        assertTrue(row, row.startsWith("Held reversal for udp.peer.minRTO -> "));
    }

    /**
     * <p>A reversal that does not retrace the last move says so instead, and the two
     * forms are distinguishable at a glance - they are held for different windows, so
     * a reader weighing whether the Tuner is stuck needs to know which one they are
     * looking at.
     */
    @Test
    public void anOrdinaryReversalSaysItIsNotAnUndo() {
        String undo = Tuner.reversalHoldRow("udp.peer.minRTO", 238, 10, 12, 2596);
        String plain = Tuner.reversalHoldRow("udp.peer.minRTO", 238, 10, 12,
                                             Tuner.NO_PREVIOUS_MOVE);
        assertFalse(plain, plain.contains("Undoing"));
        assertTrue(plain, plain.contains("Reversing the last move"));
        assertFalse(undo, undo.equals(plain));
    }

    /**
     * <p>The measured live row - a 15-character name, an ask of 238, pass 10 of 12 -
     * fits on one line with the retraced value added, where the old form needed two
     * lines without it. "again" restates the pass counter and "pass 10 of 12" is a
     * progress read, so both are cut to pay for the value.
     */
    @Test
    public void theMeasuredRowFitsOneLineWithItsValue() {
        String row = Tuner.reversalHoldRow("udp.peer.minRTO", 238, 10, 12, 2596);
        assertEquals("Held reversal for udp.peer.minRTO -> Undoing the move from 2596, " +
                     "asked for 238, pass 10/12", row);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertFalse("the pass counter already says it is a repeat: " + row,
                    row.contains(" again"));
    }

    /**
     * <p>The widest case the Tuner can write - its longest parameter name beside a
     * nine-digit value - stays inside the log column, and the wrap breaks between
     * segments, never inside a value.
     */
    @Test
    public void theWidestRowStillFitsTheColumn() {
        String row = Tuner.reversalHoldRow(LONG_NAME, 5634583, 10, 12, 5087611);
        String[] lines = row.split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        // the reason stays with the subject, and no value is split across the break
        assertTrue(row, lines[0].contains("Undoing the move from 5087611"));
        assertTrue(row, lines[1].contains("Asked for 5634583"));
        assertTrue(row, lines[1].contains("Pass 10/12"));
    }

    /**
     * <p>The pass counter is a progress read, so it carries the total it is a pass
     * toward - a bare "pass 10" says nothing about how much longer the hold runs.
     */
    @Test
    public void thePassCounterCarriesItsTotal() {
        String row = Tuner.reversalHoldRow("udp.peer.minRTO", 238, 3, 4,
                                           Tuner.NO_PREVIOUS_MOVE);
        assertTrue(row, row.contains("pass 3/4"));
    }
}
