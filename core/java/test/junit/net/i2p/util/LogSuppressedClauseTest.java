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
 * logs. The tally now rides the entry's last line in shorthand, always.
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
}
