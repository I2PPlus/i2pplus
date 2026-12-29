package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a CLOSE flag reported more than once on one streaming connection.
 *
 * <p>The row used to read "Duplicate CLOSE sent -> Total duplicates: 1" and then break to
 * a continuation line for the connection. The arrow pointed back at its own subject -
 * "duplicate", then "Total duplicates" - and the second line ran 36 characters wide under
 * a 42-character head. 20 of these rows landed in a 21-minute window on a live router.
 *
 * @since 0.9.72+
 */
public class DuplicateCloseRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A connection as {@link Connection#shortLabel()} renders it. */
    private static final String CONN = "Connection [by7luzwh] to [g6gkqxwg]";

    /**
     * <p>Runs the cases. The row builder is a static of {@link Connection} taking its
     * parts as arguments, so no stream or session is needed.
     */
    public DuplicateCloseRowTest() {
    }

    /**
     * <p>The count is the finding, so it goes after the arrow as a tally total. "Total
     * duplicates" after an arrow that already says "Duplicate CLOSE sent" spends the
     * arrow restating its own subject.
     */
    @Test
    public void theArrowPointsAtACountNotItsOwnSubject() {
        String row = Connection.duplicateCloseRow(10, 0, CONN);
        assertFalse("no restated label: " + row, row.contains("Total duplicates"));
        assertTrue("the total follows the arrow: " + row,
                   row.startsWith("Duplicate CLOSE sent -> 10 duplicates"));
    }

    /** <p>One duplicate is one duplicate, not one duplicates.</p> */
    @Test
    public void oneDuplicateIsSingular() {
        assertTrue(Connection.duplicateCloseRow(1, 0, CONN).contains("-> 1 duplicate *"));
        assertTrue(Connection.duplicateCloseRow(2, 0, CONN).contains("-> 2 duplicates"));
        assertFalse(Connection.duplicateCloseRow(1, 0, CONN).contains("1 duplicates"));
    }

    /**
     * <p>The collapsed-repeats tally belongs beside the total it qualifies, in the one
     * shorthand the tree uses, and nothing is dropped when it is absent.
     */
    @Test
    public void theSuppressedTallyRidesTheTotal() {
        String row = Connection.duplicateCloseRow(10, 8, CONN);
        assertTrue(row, row.contains("-> 10 duplicates (1/9 shown) * "));
        assertFalse("nothing collapsed, nothing printed: " + row,
                    Connection.duplicateCloseRow(10, 0, CONN).contains("shown"));
    }

    /**
     * <p>The connection is a segment of the finding, not a row of its own - the head and
     * the label together fit the column - and no rendered line runs past it.
     */
    @Test
    public void theConnectionSharesTheTotalLine() {
        String row = Connection.duplicateCloseRow(1, 0, CONN);
        String[] lines = row.split("\n");
        assertEquals("one rendered line: " + row, 1, lines.length);
        assertTrue("the label is a segment: " + row, row.endsWith(" * " + CONN));
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A label too wide for the head line moves down whole - the break is between
     * segments, never inside a value - and every rendered line stays inside the column.
     */
    @Test
    public void anOverwideLabelBreaksBetweenSegments() {
        StringBuilder tag = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            tag.append('x');
        }
        String label = "Connection [" + tag + "] to [" + tag + "]";
        String row = Connection.duplicateCloseRow(999999, 999999, label);
        String[] lines = row.split("\n");
        assertEquals("the label is not split: " + row, 2, lines.length);
        assertEquals("the whole label is on the second line: " + row, "* " + label, lines[1]);
        assertTrue("the total keeps its line: " + lines[0], lines[0].length() <= MAX_LINE);
    }
}
