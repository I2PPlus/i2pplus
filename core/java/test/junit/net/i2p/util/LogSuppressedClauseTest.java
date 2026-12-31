package net.i2p.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>How the repeat suppressor attaches its tally to the entry it writes.
 *
 * <p>A collapsed-repeats count rendered as {@code Suppressed: N} did not fit on a
 * 90-character row, so it was pushed onto a continuation line of its own: a whole
 * row of the log spent on two words, read as a separate finding rather than a
 * tally of the row above it, and 947 of them did that across one ring's worth of
 * logs. The tally rides the entry's last line in shorthand, and a last line too
 * long to carry it is re-wrapped at its last segment boundary rather than pushed
 * past the house maximum - 8,018 rows in one ring reached 100 characters that way.
 *
 * @since 0.9.72+
 */
public class LogSuppressedClauseTest {

    /**
     * <p>Runs the cases. The clause builder is static and holds nothing, so no
     * logger or suppressor is needed.
     */
    public LogSuppressedClauseTest() {
    }

    /** <p>The first occurrence collapses nothing, so it gains no tally. */
    @Test
    public void nothingCollapsedLeavesTheEntryAlone() {
        assertEquals("Router [ab12cd] -> Session destroyed",
                     Log.suppressedClause("Router [ab12cd] -> Session destroyed", 0));
    }

    /**
     * <p>The tally is a tally of the entry, so it reads as one of N occurrences
     * shown, and the total - the useful half - is the number printed.
     */
    @Test
    public void theTallyIsAShorthandTotal() {
        assertEquals("Router [ab12cd] -> Session destroyed (1/13 shown)",
                     Log.suppressedClause("Router [ab12cd] -> Session destroyed", 12));
    }

    /**
     * <p>One collapsed repeat still gets the tally, and it is the shortest form
     * there is: a single repeat must not cost more characters than a thousand.
     */
    @Test
    public void oneRepeatGetsTheSameShorthand() {
        assertEquals("Router [ab12cd] -> Session destroyed (1/2 shown)",
                     Log.suppressedClause("Router [ab12cd] -> Session destroyed", 1));
    }

    /**
     * <p>A multi-line entry is one event, so the tally joins its last line rather
     * than becoming a row of its own.
     */
    @Test
    public void aWrappedEntryEndsWithTheTallyOnItsLastLine() {
        String entry = "Store validation failed [ab12cd] -> Key mismatch" +
                       "\n* LeaseSet bytes now: [xfdpxic] * First difference at byte 0 of 32";
        String out = Log.suppressedClause(entry, 999);
        assertTrue(out, out.startsWith(entry));
        assertTrue(out, out.endsWith(" (1/1000 shown)"));
        assertEquals("the tally must not start a new row: " + out,
                     entry.split("\n").length, out.split("\n").length);
    }

    /**
     * <p>A tally never earns a row of its own, not even on a last line already at
     * the house limit: the row goes over by the clause's length rather than
     * splitting one event into two rows a reader has to re-join.
     */
    @Test
    public void aFullLastLineStillCarriesTheTally() {
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < 90; i++) {buf.append('x');}
        String out = Log.suppressedClause(buf.toString(), 5);
        assertEquals(buf + " (1/6 shown)", out);
        assertEquals("one row, not two", 1, out.split("\n").length);
    }

    /**
     * <p>The shorthand is what keeps a long row inside the house limit. This is a row
     * from a live ring, 79 characters: the 17-character {@code Suppressed: N}
     * segment landed it at 98 and a wider count pushed it over, where the tally
     * took a row of its own.
     */
    @Test
    public void aRowThatTheLongClausePushedDownFitsWithTheShortOne() {
        String entry = "Banning Router [wtIMao] -> Low bandwidth tier and unreachable" +
                       " * Version: 0.9.61";
        assertEquals("the row is 79 chars", 79, entry.length());
        String out = Log.suppressedClause(entry, 4);
        assertEquals(entry + " (1/5 shown)", out);
        assertEquals("one row, not two", 1, out.split("\n").length);
        assertTrue("and the folded row is still inside the house limit: " + out.length(),
                   out.length() <= 100);
    }

    /**
     * <p>A row whose own text already reaches the limit takes the tally on the same
     * line and goes a little over - the alternative is the split this change
     * removed, and the tally is the shorter of the two costs.
     */
    @Test
    public void aRowAtTheLimitCarriesTheTallyAndGoesSlightlyOver() {
        StringBuilder buf = new StringBuilder();
        while (buf.length() < 89) {buf.append("x");}
        String out = Log.suppressedClause(buf.toString(), 6);
        assertEquals(1, out.split("\n").length);
        assertTrue("over by the clause, not by a row: " + out.length(), out.length() <= 102);
    }

    /** <p>A negative tally is not a count, and must not invent one. */
    @Test
    public void aNegativeTallyAddsNothing() {
        assertFalse(Log.suppressedClause("Router [ab12cd] -> Session destroyed", -1)
                    .contains("shown"));
    }

    /**
     * <p>A row already at the house maximum is re-wrapped at its last segment
     * boundary instead of being pushed over it. This is a row from a live ring,
     * 97 characters: the tally put it at 111, and 8,018 rows across 1,022 shapes
     * reached 100 characters the same way - the tally, not the row.
     */
    @Test
    public void aFullRowIsRewrappedAtItsLastSegment() {
        String entry = "PQ new session stage skipped -> Below the PQ minimum" +
                       " * Received: 1014 bytes * Minimum: 1303 bytes";
        assertEquals("the row is 97 chars", 97, entry.length());
        String out = Log.suppressedClause(entry, 367);
        String[] lines = out.split("\n");
        assertEquals("one extra line, not a tally of its own", 2, lines.length);
        assertEquals("PQ new session stage skipped -> Below the PQ minimum" +
                     " * Received: 1014 bytes", lines[0]);
        assertEquals("* Minimum: 1303 bytes (1/368 shown)", lines[1]);
        for (String line : lines) {
            assertTrue("every line inside the house limit: " + line,
                       line.length() <= Log.LINE_LIMIT);
        }
    }

    /**
     * <p>The tally never stands alone on a row: the line it moves to carries a
     * segment of the row with it, so the continuation reads as part of the event
     * above it.
     */
    @Test
    public void theTallyNeverSitsAloneOnARow() {
        String entry = "Signature verification failed -> Key hash: aIL4xSdA" +
                       " * Signed data: 64B * Algorithm: EdDSA_SHA512_Ed25519";
        String out = Log.suppressedClause(entry, 6);
        for (String line : out.split("\n")) {
            if (line.startsWith("* ")) {
                assertFalse("a continuation line carries more than the tally: " + line,
                            line.substring(2).startsWith("("));
            }
        }
        assertTrue(out, out.endsWith("(1/7 shown)"));
    }

    /**
     * <p>Only the last line moves. The entry's own continuation lines above it are
     * left exactly as the caller wrote them.
     */
    @Test
    public void onlyTheLastLineIsRewrapped() {
        String entry = "Store validation failed [ab12cd] -> Key mismatch" +
                       "\n* LeaseSet bytes now: [xfdpxic]" +
                       "\n* Re-saved the leaseset after the next publish and the next" +
                       " * and the one after that too, all of them identical";
        String[] before = entry.split("\n");
        String out = Log.suppressedClause(entry, 40);
        String[] after = out.split("\n");
        assertEquals("the first line is untouched", before[0], after[0]);
        assertEquals("the second line is untouched", before[1], after[1]);
        assertTrue(out, out.endsWith("(1/41 shown)"));
        for (String line : after) {
            assertTrue("every line inside the house limit: " + line,
                       line.length() <= Log.LINE_LIMIT);
        }
    }

    /**
     * <p>A row packed to the house column takes the tally the same way: this is the
     * worst case of the streaming stall row, whose segment line runs 95 characters and
     * whose throttle key is per connection, so the tally is rare and the row no longer
     * reserves sixteen columns on every line for it. The tally pushes the line to 110,
     * so the last segment moves down with it and both lines come back inside the limit.
     */
    @Test
    public void aRowPackedToTheColumnIsRewrappedNotPushedOver() {
        String entry = "Oldest unacked packet stalled -> Peer still answering, " +
                       "keeping the stream open with [nro2cwb7]" +
                       "\n* Stream: PgHS5g/XXZWXQ * Path stall: 60m" +
                       " * Last received: 45s * Progress: 10m * Resends: 12345";
        String last = entry.substring(entry.lastIndexOf('\n') + 1);
        assertEquals("the segment line is 95 chars", 95, last.length());
        String out = Log.suppressedClause(entry, 999);
        String[] lines = out.split("\n");
        assertEquals("the finding, the ages, then the count with the tally: " + out,
                     3, lines.length);
        assertTrue(out, out.endsWith("(1/1000 shown)"));
        for (String line : lines) {
            assertTrue("every line inside the house limit: " + line,
                       line.length() <= Log.LINE_LIMIT);
        }
    }

    /**
     * <p>A row with no segment boundary to break at keeps the tally inline and
     * goes over by the clause's length - splitting an indivisible value is worse
     * than a row a little over the limit.
     */
    @Test
    public void aRowWithNoSegmentBoundaryKeepsTheTallyInline() {
        StringBuilder buf = new StringBuilder("Read a single indivisible value -> ");
        while (buf.length() < 96) {buf.append('y');}
        String out = Log.suppressedClause(buf.toString(), 9);
        assertEquals(1, out.split("\n").length);
        assertTrue(out, out.endsWith("(1/10 shown)"));
    }

    /**
     * <p>A row whose segments cannot both fit on either side of any boundary keeps
     * the tally inline rather than producing a second over-long line.
     */
    @Test
    public void anUnwrappableRowKeepsTheTallyInline() {
        StringBuilder buf = new StringBuilder();
        while (buf.length() < 110) {buf.append('A');}
        buf.append(" * ");
        while (buf.length() < 150) {buf.append('B');}
        String out = Log.suppressedClause(buf.toString(), 3);
        assertEquals(1, out.split("\n").length);
        assertTrue(out, out.endsWith("(1/4 shown)"));
    }
}
