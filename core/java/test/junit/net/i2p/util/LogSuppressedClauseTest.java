package net.i2p.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * How the repeat suppressor attaches its tally to the entry it writes.
 *
 * <p>A collapsed-repeats count rendered as its own continuation line spends a
 * whole row of the log on one word and a number, and splits one event into two
 * rows for a reader scanning the console. It belongs on the entry's last line as
 * a segment, and only moves down when that line is already at the house limit.
 *
 * @since 0.9.72+
 */
public class LogSuppressedClauseTest {

    /**
     * Runs the cases. The clause builder is static and holds nothing, so no
     * logger or suppressor is needed.
     */
    public LogSuppressedClauseTest() {
    }

    /** The first occurrence collapses nothing, so it gains no tally. */
    @Test
    public void nothingCollapsedLeavesTheEntryAlone() {
        assertEquals("Router [ab12cd] -> Session destroyed",
                     Log.suppressedClause("Router [ab12cd] -> Session destroyed", 0));
    }

    /**
     * A short entry takes the tally as a segment on its own line, in the house
     * {@code key: value} form.
     */
    @Test
    public void aShortEntryCarriesTheTallyOnItsOwnLine() {
        assertEquals("Router [ab12cd] -> Session destroyed * Suppressed: 12",
                     Log.suppressedClause("Router [ab12cd] -> Session destroyed", 12));
    }

    /**
     * A multi-line entry is one event, so the tally joins its last line rather
     * than becoming a row of its own.
     */
    @Test
    public void aWrappedEntryEndsWithTheTallyOnItsLastLine() {
        String entry = "Store validation failed [ab12cd] -> Key mismatch" +
                       "\n* LeaseSet bytes now: [xfdpxic] * First difference at byte 0 of 32";
        String out = Log.suppressedClause(entry, 999);
        assertTrue(out, out.startsWith(entry));
        assertTrue(out, out.endsWith(" * Suppressed: 999"));
        assertEquals("the tally must not start a new row: " + out,
                     entry.split("\n").length, out.split("\n").length);
    }

    /**
     * A last line already at the house limit cannot take the segment, and the
     * tally then does earn its own continuation line.
     */
    @Test
    public void aFullLastLinePushesTheTallyDown() {
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < 90; i++) {buf.append('x');}
        String out = Log.suppressedClause(buf.toString(), 5);
        assertEquals(buf.toString() + "\n* Suppressed: 5", out);
    }

    /**
     * Whichever way the tally is placed, no emitted line may pass the house
     * limit - the whole point of the segment is a line a reader can take in.
     */
    @Test
    public void noEmittedLinePassesTheHouseLimit() {
        String[] entries = {"Router [ab12cd] -> Session destroyed",
                            "Store validation failed [ab12cd] -> Key mismatch\n* Bytes: " +
                            "xfdpxicz72bwwltssep7eujzo7a52yk76lw4rh67cjqt2aixrruq.b32.i2p"};
        for (String entry : entries) {
            for (long n : new long[] {1L, 12L, 999L, 1_000_000L}) {
                String out = Log.suppressedClause(entry, n);
                for (String line : out.split("\n")) {
                    assertTrue("line over 100 chars (" + line.length() + "): " + line,
                               line.length() <= 100);
                }
            }
        }
    }

    /**
     * The short wording is what earns the fold. This is a row from a live ring,
     * 79 characters: the 21-character {@code Similar suppressed: } clause pushed
     * it over the house limit and spent a row of its own, and the 13-character
     * form lands it at 94.
     */
    @Test
    public void aRowThatNeededItsOwnRowForTheLongClauseFitsWithTheShortOne() {
        String entry = "Banning Router [wtIMao] -> Low bandwidth tier and unreachable" +
                       " * Version: 0.9.61";
        assertEquals("the row is 79 chars, 3 short of the old clause's budget",
                     79, entry.length());
        String out = Log.suppressedClause(entry, 4);
        assertEquals(entry + " * Suppressed: 4", out);
        assertEquals("one row, not two", 1, out.split("\n").length);
        assertTrue("and the folded row is still inside the house limit: " + out.length(),
                   out.length() <= 100);
    }

    /** A negative tally is not a count, and must not invent one. */
    @Test
    public void aNegativeTallyAddsNothing() {
        assertFalse(Log.suppressedClause("Router [ab12cd] -> Session destroyed", -1)
                    .contains("Suppressed"));
    }
}
