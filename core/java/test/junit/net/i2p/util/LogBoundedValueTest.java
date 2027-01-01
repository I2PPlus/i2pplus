package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how a value this router does not size is bounded before it reaches a row.
 *
 * <p>A decoded datagram or what a client wrote to a socket is bounded only by what the
 * remote chose to send, so the row that reports dropping it can spend the whole log page
 * on it - one four-hundred-byte datagram rendered as fourteen rows to repeat what the
 * first line already said. {@link Log#bounded} cuts such a value to a budget and marks
 * the cut, with the marker counted inside the budget so the result never runs past it.
 *
 * @since 0.9.72+
 */
public class LogBoundedValueTest {

    /**
     * <p>Test instance; every test builds its own value, so the instance carries no state
     * between them.
     */
    public LogBoundedValueTest() {
    }

    /** <p>Text of the given length, the shape a remote can send.</p> */
    private static String value(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append((char) ('a' + i % 26));
        }
        return buf.toString();
    }

    /** <p>A value that fits is handed back as it was, with no marker on it.</p> */
    @Test
    public void aFittingValueIsUnchanged() {
        String s = value(40);
        assertSame(s, Log.bounded(s, 40));
    }

    /** <p>A value of exactly the budget is not a cut - the budget is inclusive.</p> */
    @Test
    public void theBoundaryIsNotACut() {
        String s = value(88);
        String out = Log.bounded(s, 88);
        assertEquals(88, out.length());
        assertFalse(out.endsWith("..."));
    }

    /**
     * <p>One character over the budget is cut to the budget, not to the budget plus the
     * three characters of the marker, and what is kept is a prefix of the value.
     */
    @Test
    public void theMarkerIsCountedInsideTheBudget() {
        String s = value(89);
        String out = Log.bounded(s, 88);
        assertEquals(88, out.length());
        assertTrue(out.endsWith("..."));
        assertEquals(s.substring(0, 85), out.substring(0, 85));
    }

    /**
     * <p>A budget taken from {@link Log#segmentBudget} rather than from the bare column
     * is what keeps the continuation line inside the house maximum: the line carries a
     * {@code * } prefix the caller never sees, and a value budgeted at the column
     * without it renders two columns over.
     */
    @Test
    public void aSegmentBuiltFromTheBudgetFitsTheLine() {
        int budget = Log.segmentBudget("Contents: ");
        String row = "\n* Contents: " + Log.bounded(value(4 * budget), budget);
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        assertEquals(Log.LINE_LIMIT, lines[1].length());
    }
}
