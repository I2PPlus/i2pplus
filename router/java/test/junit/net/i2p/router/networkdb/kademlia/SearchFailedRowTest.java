package net.i2p.router.networkdb.kademlia;

import static net.i2p.router.networkdb.kademlia.IterativeSearchJob.SKIP_NO_TUNNEL;
import static net.i2p.router.networkdb.kademlia.IterativeSearchJob.SKIP_REASON_COUNT;
import static net.i2p.router.networkdb.kademlia.IterativeSearchJob.SKIP_TOO_OLD;
import static net.i2p.router.networkdb.kademlia.IterativeSearchJob.SKIP_UNENCRYPTED_LS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a NetDb search that ended with no answer.
 * <p>The count of peers asked sat on every row, and on the row where nobody was asked it
 * said the head twice - {@code "Search for RouterInfo [x] failed -> No peer was ever
 * queried"} over {@code "* Peers queried: 0"} - while being the segment that ran the
 * segment line to 101 columns, past the end of the log page. A live router wrote 33 of them
 * in 44 minutes.
 *
 * @since 0.9.72+
 */
public class SearchFailedRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A RouterInfo key, in the bracketed form the log page links. */
    private static final String KEY = "[IxNd4K]";

    /** <p>The reason for a search that never reached the network. */
    private static final String NEVER = "No peer was ever queried";

    /**
     * <p>Builds nothing - the row under test is a static of {@link IterativeSearchJob} and
     * its inputs are arguments.
     */
    public SearchFailedRowTest() {
    }

    /**
     * <p>The row a live router wrote at 101 columns: the finding, then its measurements on
     * a second line, and nothing over the column.
     */
    @Test
    public void theMeasuredRowHoldsTwoLinesInsideTheColumn() {
        String row = IterativeSearchJob.searchFailedRow("RouterInfo", KEY, NEVER, true, 0,
                                                        15L, 5000L, reasons(SKIP_NO_TUNNEL, 1));
        String[] lines = row.split("\n");
        assertEquals("the finding with what fits beside it, then the rest: " + row, 2, lines.length);
        assertEquals(lines[0], "Search for RouterInfo " + KEY + " failed -> " + NEVER +
                               " * Elapsed: 15ms * Window left: 5s", lines[0]);
        assertTrue("the head line is packed to the column: " + lines[0], lines[0].length() >= 96);
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The head already says nobody was asked, so the row does not print the same zero
     * under a second label - the repetition is also the segment that did not fit.
     */
    @Test
    public void aSearchThatNeverQueriedSaysItOnce() {
        String row = IterativeSearchJob.searchFailedRow("RouterInfo", KEY, NEVER, true, 0,
                                                        15L, 5000L, reasons(SKIP_NO_TUNNEL, 1));
        assertFalse("the count repeats the reason: " + row, row.contains("Peers queried"));
    }

    /**
     * <p>A search that did ask people keeps its count - there the number is not the reason,
     * it is how far the search got before it failed.
     */
    @Test
    public void aSearchThatQueriedKeepsItsCount() {
        String row = IterativeSearchJob.searchFailedRow("LeaseSet", KEY, "Every peer refused",
                                                        false, 3, 4500L, 1500L,
                                                        new int[SKIP_REASON_COUNT]);
        assertTrue(row, row.contains("Peers queried: 3"));
        assertInsideTheColumn(row, row.split("\n"));
    }

    /**
     * <p>Every tallyable reason at once is the widest row the code can write, and the
     * packer - not a hand-counted break - is what keeps it inside the column.
     */
    @Test
    public void everyReasonNamedStillFitsTheColumn() {
        int[] all = new int[SKIP_REASON_COUNT];
        for (int i = 0; i < SKIP_REASON_COUNT; i++) {all[i] = 1;}
        String row = IterativeSearchJob.searchFailedRow("RouterInfo", KEY, "No candidate left",
                                                        false, 12, 1234L, 999L, all);
        String[] lines = row.split("\n");
        assertTrue(row, lines.length >= 2);
        assertInsideTheColumn(row, lines);
        for (int i = 0; i < SKIP_REASON_COUNT; i++) {
            assertTrue("reason " + i + " dropped: " + row,
                       row.contains(IterativeSearchJob.skipReasonText(i) + ": 1"));
        }
    }

    /**
     * <p>Nothing skipped, no {@code Skipped} segment - a zero that says the search
     * considered nobody is worth a row, a zero that repeats the head is not.
     */
    @Test
    public void nothingSkippedAddsNoSegment() {
        String row = IterativeSearchJob.searchFailedRow("RouterInfo", KEY, "Timed out", false,
                                                        4, 5000L, 0L, new int[SKIP_REASON_COUNT]);
        assertFalse(row, row.contains("Skipped"));
        assertTrue(row, row.contains("Window left: 0ms"));
    }

    /**
     * <p>A skip tally with one reason non-zero.
     *
     * @param reason the reason to count
     * @param count how many candidates were passed over for it
     * @return the counts indexed by the {@code SKIP_*} constants
     */
    private static int[] reasons(int reason, int count) {
        int[] rv = new int[SKIP_REASON_COUNT];
        rv[reason] = count;
        return rv;
    }

    /**
     * <p>Every rendered line of the row sits inside the column - the defect being fixed was
     * a single line of 101 characters.
     *
     * @param row the row under test, for the failure message
     * @param lines its rendered lines
     */
    private static void assertInsideTheColumn(String row, String[] lines) {
        for (String line : lines) {
            assertTrue(row + "\nline runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
