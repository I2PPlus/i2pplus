package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How a dropped-message row is laid out across lines.
 *
 * <p>The pool wrote its phrase, then broke to a continuation line, then wrote the
 * segments - two rendered lines whatever the content. The commonest drop on a live
 * router is an expired TunnelDataMessage: 258 of them in 21 minutes, 85 characters of
 * finding split across a 67-character head and an 18-character tail. Segments now share
 * the head line while they fit inside the column, and only the overflow wraps.
 *
 * @since 0.9.72+
 */
public class InNetMessagePoolDropRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A phrase as long as the pool's commonest one. */
    private static final String PHRASE = "Dropping expired TunnelDataMessage -> Past expiry";

    /** <p>Holds no state; the row is a static that takes its parts as arguments. */
    public InNetMessagePoolDropRowTest() {
    }

    /**
     * <p>Segments that fit stay on the phrase's line. The measured expired drop has one
     * duration to report and 82 characters of row, and it used to spend a whole second
     * line on it.
     */
    @Test
    public void segmentsThatFitStayOnThePhraseLine() {
        String row = InNetMessagePool.dropRow(PHRASE, " * Expired: 3m ago");
        assertEquals(PHRASE + " * Expired: 3m ago", row);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /**
     * <p>An empty or absent segment contributes nothing - not a separator, not a
     * trailing space. The expired path passes an empty one where the pool id used to
     * go, and a dangling separator reads as a value that failed to print.
     */
    @Test
    public void anEmptySegmentWritesNothing() {
        String row = InNetMessagePool.dropRow(PHRASE, "", " * Expired: 126s ago", null);
        assertEquals(PHRASE + " * Expired: 126s ago", row);
        assertTrue("no dangling separator: " + row, !row.endsWith("*"));
        assertTrue("no double separator: " + row, !row.contains("  "));
    }

    /**
     * <p>The duplicate row carries four values and cannot fit one line. It breaks
     * between segments, never inside a value, and every line stays inside the column.
     */
    @Test
    public void theWidestRowBreaksBetweenSegments() {
        String row = InNetMessagePool.dropRow(
                "Dropping duplicate DatabaseLookupMessage -> Already seen",
                " * XOR MsgID: 3945846504", " * Expires in: 4s",
                " * Duplicates: 12894 * False positive rate: 0.00031");
        String[] lines = row.split("\n");
        assertTrue("expected a wrap: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
            assertTrue("a continuation starts with the segment marker: " + line,
                       lines[0].equals(line) || line.startsWith("* "));
        }
        // no value is split across the break
        assertTrue(row, row.contains("XOR MsgID: 3945846504"));
        assertTrue(row, row.contains("False positive rate: 0.00031"));
    }

    /**
     * <p>A row that fits is never wrapped, so the layout does not depend on how many
     * segments a caller happens to pass.
     */
    @Test
    public void aRowThatFitsIsNeverWrapped() {
        String row = InNetMessagePool.dropRow("Dropping X -> Bad", " * A: 1", " * B: 2");
        assertEquals("Dropping X -> Bad * A: 1 * B: 2", row);
    }
}
