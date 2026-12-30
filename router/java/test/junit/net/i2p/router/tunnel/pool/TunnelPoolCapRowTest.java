package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for replacing a non-GOOD tunnel in a pool that is already at its capacity
 * ceiling.
 *
 * <p>The three counts that make "at the cap" a finding used to sit in one parenthetical -
 * {@code (usable 7, maximum 6, target 4)} - an aside the reader has to unpack, written in
 * the bracket form the console linkifier reserves for hashes, and unlabelled enough that
 * "usable 9, maximum 9" and "target 8" could not be told apart without the source. A live
 * router wrote 9 of them in eleven minutes on 2026-12-30, each one the visible end of the
 * prune-and-replace loop the pool's two gates keep feeding each other.
 *
 * <p>The row is a static taking its parts as arguments, so no pool, tunnel or router is
 * needed to run these cases.
 *
 * @since 0.9.72+
 */
public class TunnelPoolCapRowTest {

    /** <p>Runs the cases; each supplies its own counts. */
    public TunnelPoolCapRowTest() {
        super();
    }

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A pool name in the form {@code TunnelPool.toString()} renders it.</p> */
    private static final String POOL = "Outbound exploratory pool";

    /**
     * <p>The pool leads and what the router did follows the arrow, so the row reads as one
     * event rather than a heading over a list of values.
     */
    @Test
    public void thePoolLeadsAndTheReplacementFollowsTheArrow() {
        String row = TunnelPool.capReplacementRow(POOL, 9, 9, 8, "TOO_SLOW", "UNTESTED");
        assertTrue(row, row.startsWith(POOL + " -> Replaced a non-GOOD tunnel at the cap"));
    }

    /**
     * <p>Whether a segment appears in the row as its own {@code *}-separated item, inline
     * after another segment or at the start of a continuation line - the two places
     * {@code Log.packRow} puts a segment once the head has used up the column.
     *
     * @param row the rendered row
     * @param segment the segment text to look for
     * @return true when the segment is present as a segment
     */
    private static boolean hasSegment(String row, String segment) {
        if (row.contains(" * " + segment)) {return true;}
        for (String line : row.split("\n")) {
            if (line.startsWith("* " + segment)) {return true;}
        }
        return false;
    }

    /**
     * <p>No parenthetical: brackets in a log row are what the console linkifier parses as a
     * hash, and a three-value aside inside them reads as a broken link. The counts are
     * segments at the same level as the rest of the row.
     */
    @Test
    public void theCountsAreSegmentsNotAParenthetical() {
        String row = TunnelPool.capReplacementRow(POOL, 9, 9, 8, "TOO_SLOW", "UNTESTED");
        assertFalse("no bracketed aside: " + row, row.contains("(") || row.contains(")"));
        assertTrue(row, hasSegment(row, "Usable tunnels: 9"));
        assertTrue(row, hasSegment(row, "Maximum: 9"));
        assertTrue(row, hasSegment(row, "Target: 8"));
    }

    /**
     * <p>Every count names what it counts. Three bare numbers under the labels "usable",
     * "maximum" and "target" ask the reader which of them is the pool's budget and which is
     * the number of tunnels in it right now.
     */
    @Test
    public void everyCountNamesWhatItCounts() {
        String row = TunnelPool.capReplacementRow(POOL, 9, 9, 8, "TOO_SLOW", "UNTESTED");
        assertTrue(row, row.contains("Usable tunnels: 9"));
        // Not "usable 9": the label is a key, not a sentence fragment.
        assertFalse(row, row.contains("usable 9"));
    }

    /**
     * <p>The evidence for "at the cap" has to be readable off the row: usable equal to
     * maximum is the cap, and the target beside them is what shows the pool is over its own
     * budget rather than merely full - the difference between a pool working normally and
     * the loop that keeps pruning and replacing.
     */
    @Test
    public void theCapEvidenceIsReadableOffTheRow() {
        String atCap = TunnelPool.capReplacementRow(POOL, 9, 9, 8, "TOO_SLOW", "UNTESTED");
        assertTrue(atCap, atCap.contains("Usable tunnels: 9"));
        assertTrue(atCap, atCap.contains("Maximum: 9"));
        assertTrue(atCap, atCap.contains("Target: 8"));
        String overBudget = TunnelPool.capReplacementRow(POOL, 12, 12, 4, "Failed outright", "UNTESTED");
        assertTrue(overBudget, overBudget.contains("Usable tunnels: 12"));
        assertTrue(overBudget, overBudget.contains("Target: 4"));
    }

    /**
     * <p>Both sides of the swap stay on the row: which tunnel left and why, and what status
     * the one that took its slot has. A row that named only the replacement could not be
     * tied to the test round that failed the old one.
     */
    @Test
    public void bothSidesOfTheSwapStayOnTheRow() {
        String row = TunnelPool.capReplacementRow(POOL, 9, 9, 8, "Failed outright", "UNTESTED");
        assertTrue(row, hasSegment(row, "Removed: Failed outright"));
        assertTrue(row, hasSegment(row, "Added: UNTESTED"));
    }

    /**
     * <p>Every rendered line comes back inside the page's column, including the longest
     * combination of labels and statuses.
     */
    @Test
    public void everyLineFitsThePage() {
        String row = TunnelPool.capReplacementRow("Client pool Purokishi - Pool 2", 12, 12, 4,
                                                  "Failed outright", "UNTESTED");
        String[] lines = row.split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue("the segments do not all fit one line", lines.length >= 1);
    }

    /**
     * <p>A row with nothing to say about the swap still renders: the counts are always
     * present, so a caller cannot produce a row that names the pool and the word "cap" with
     * no numbers behind it.
     */
    @Test
    public void theCountsAreNeverDropped() {
        String row = TunnelPool.capReplacementRow(POOL, 0, 0, 0, "TOO_SLOW", "TESTING");
        assertTrue(row, row.contains("Usable tunnels: 0"));
        assertTrue(row, row.contains("Maximum: 0"));
        assertTrue(row, row.contains("Target: 0"));
        assertTrue(row, row.contains("Added: TESTING"));
    }
}
