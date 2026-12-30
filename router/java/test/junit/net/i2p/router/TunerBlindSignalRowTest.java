package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * <p>Unit tests for {@link Tuner#blindSignalsRow}, the row naming the auto-tuned
 * parameters whose signal has never produced a number.
 * <p>On a live router the row named its eight parameters on one line and that line ran
 * to 577 columns - longer than five screen widths, so the reader could not tell where
 * one parameter ended and the next began, and the log viewer wrapped it into an
 * unreadable block. The row also put both causes under one label each, so once the
 * entries wrapped a reader could not tell which parameters had an unregistered signal
 * and which had a signal that simply never fired.
 */
public class TunerBlindSignalRowTest {

    /**
     * <p>Runs the cases; the row is built from the tallies it is handed, so no Tuner or
     * router is needed.
     */
    public TunerBlindSignalRowTest() {
    }

    /** <p>The house limit on how many parameters a row names before tallying the rest. */
    private static final int LIST_LIMIT = 8;

    /** <p>How long an emitted line may run, per the house logging rules. */
    private static final int LINE_LIMIT = 100;

    /**
     * <p>A full list of parameters, in the form the scan builds them: the parameter name,
     * then the signal it never read.
     *
     * @param base the parameter name prefix, so entries differ
     * @param n how many entries
     * @return the entries, never null
     */
    private static List<String> params(String base, int n) {
        List<String> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rv.add(base + i + ".maxValue on " + base + i + ".signal");
        }
        return rv;
    }

    /**
     * <p>No emitted line may run past the column limit. A full eight-entry list of
     * unregistered signals used to be one 577-column line.
     */
    @Test
    public void noEmittedLineRunsPastTheColumnLimit() {
        String row = Tuner.blindSignalsRow(8, 60, params("i2p.router.param", 8),
                                           Collections.<String>emptyList(), LIST_LIMIT);
        for (String emitted : row.split("\n")) {
            assertTrue("over " + LINE_LIMIT + " (" + emitted.length() + "): " + emitted,
                       emitted.length() <= LINE_LIMIT);
        }
    }

    /**
     * <p>A list spanning both causes keeps both labels: the packer breaks the list
     * wherever the column runs out, so a label attached to only the first entry would
     * end up naming the wrong cause for the entries after it.
     */
    @Test
    public void everyEntryCarriesItsOwnCause() {
        String row = Tuner.blindSignalsRow(6, 60, params("i2p.router.unregistered", 3),
                                           params("i2p.tunnel.silent", 3), LIST_LIMIT);
        String[] lines = row.split("\n");
        // the head, then the entries
        assertTrue(lines[0], lines[0].startsWith("Tuner signal never produced a number -> " +
                                                 "6 of 60 parameters cannot adapt"));
        int unregistered = 0;
        int silent = 0;
        for (int i = 1; i < lines.length; i++) {
            assertTrue("a continuation line: " + lines[i], lines[i].startsWith("* "));
            for (String segment : lines[i].substring(2).split(" \\* ")) {
                if (segment.startsWith("Stat never registered: ")) {
                    unregistered++;
                } else if (segment.startsWith("No events since startup: ")) {
                    silent++;
                } else {
                    assertTrue("a labelled entry: " + segment, false);
                }
            }
        }
        assertEquals("unregistered entries", 3, unregistered);
        assertEquals("silent entries", 3, silent);
    }

    /**
     * <p>The tally of what the row left out rides on the row, so a reader knows the
     * list is a sample and not the whole set.
     */
    @Test
    public void theOverflowIsTallied() {
        String row = Tuner.blindSignalsRow(12, 60, params("i2p.router.param", LIST_LIMIT),
                                           Collections.<String>emptyList(), LIST_LIMIT);
        assertTrue(row, row.contains("Remaining parameters: 4"));
        // naming exactly the limit is not an overflow
        String exact = Tuner.blindSignalsRow(LIST_LIMIT, 60, params("i2p.router.param", LIST_LIMIT),
                                             Collections.<String>emptyList(), LIST_LIMIT);
        assertFalse(exact, exact.contains("Remaining parameters"));
    }

    /**
     * <p>A row with nothing to name beyond its own count is still a row - the count is
     * the finding, and the absence of entries must not leave a dangling label or an
     * empty continuation line.
     */
    @Test
    public void anEmptyListLeavesNoDanglingLabel() {
        String row = Tuner.blindSignalsRow(1, 60, Collections.<String>emptyList(),
                                           Collections.<String>emptyList(), LIST_LIMIT);
        assertEquals("Tuner signal never produced a number -> 1 of 60 parameters cannot adapt",
                     row);
    }

    /**
     * <p>One entry does not get a line to itself when the head has room for it, and does
     * not get a second line when it does not - the packer's rule, and the reason this row
     * uses it rather than writing a label and then the list.
     */
    @Test
    public void oneEntryTakesOneLine() {
        String row = Tuner.blindSignalsRow(1, 60,
                                           Arrays.asList("i2p.router.maxDispatchAge on " +
                                                         "transport.dispatchExpired"),
                                           Collections.<String>emptyList(), LIST_LIMIT);
        String[] lines = row.split("\n");
        assertEquals("head plus one entry: " + row, 2, lines.length);
        assertTrue(lines[1], lines[1].startsWith("* Stat never registered: "));
        for (String emitted : lines) {
            assertTrue("over " + LINE_LIMIT + " (" + emitted.length() + "): " + emitted,
                       emitted.length() <= LINE_LIMIT);
        }
    }
}
