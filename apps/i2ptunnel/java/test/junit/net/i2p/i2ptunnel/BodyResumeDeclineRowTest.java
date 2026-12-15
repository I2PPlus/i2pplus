package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How a refused body resume is reported.
 * <p>A 25 MB download was abandoned at 1,231,701 bytes and the only row said so in five
 * words - "Leaving the download truncated" - while the reason sat on an Info line for a
 * class with no logger entry, so nothing in the log said whether the browser hung up, the
 * connect budget ran out or the deadline passed. The row now carries the callback's own
 * reason after the arrow, and this test pins both the reason form and the fallback used
 * when a callback has nothing to add.
 *
 * @since 0.9.72+
 */
public class BodyResumeDeclineRowTest {

    /** <p>Runs the rules; they hold no state. */
    public BodyResumeDeclineRowTest() {}

    /**
     * <p>The cause the callback recorded goes after the arrow, where a reader looks for
     * the reason, and the byte counts stay on the first line.
     */
    @Test
    public void theCauseFollowsTheArrow() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(
            1231701, 25289170, "The browser closed the connection");
        assertEquals("Body-resume reconnect declined at 1231701/25289170 bytes -> " +
                     "The browser closed the connection", row);
    }

    /**
     * <p>A callback with no reason recorded still gets a row that says what happened, so
     * a null reason cannot turn the only trace of the decision into a blank clause.
     */
    @Test
    public void aMissingReasonFallsBackToTheGenericClause() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(47264, 103578, null);
        assertEquals("Body-resume reconnect declined at 47264/103578 bytes -> " +
                     "No replacement stream was opened", row);
    }

    /**
     * <p>An empty reason is the same as no reason - a bare arrow would render as a
     * sentence that stops mid-thought.
     */
    @Test
    public void anEmptyReasonUsesTheFallbackToo() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(45452, 57048, "");
        assertTrue("no bare arrow: " + row,
                   row.endsWith("-> No replacement stream was opened"));
    }

    /**
     * <p>No ellipsis and no trailing arrow: the console renders the row as written, and a
     * line that ends on the arrow reports nothing.
     */
    @Test
    public void theRowNeverTrailsOff() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(
            1, 2, "The client tunnel pool has no tunnels");
        assertFalse("no ellipsis: " + row, row.contains("..."));
        assertFalse("arrow is not the end: " + row, row.trim().endsWith("->"));
        assertTrue("one emitted line: " + row, !row.contains("\n"));
    }

    /**
     * <p>The longest reason this file produces - the deadline clause, which carries the
     * configured deadline - still fits on one rendered line beside the byte counts of a
     * large download.
     */
    @Test
    public void theLongestReasonStillFitsOneLine() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(
            1231701, 25289170, "The reconnect deadline of 2m passed");
        assertTrue("row is " + row.length() + " chars", row.length() <= 100);
    }

    /**
     * <p>An unknown entity size is printed as the code records it (-1), because a resume
     * can be refused before any Content-Length arrived and a blank would read as zero
     * bytes delivered.
     */
    @Test
    public void anUnknownTotalIsPrintedAsSentinel() {
        String row = I2PTunnelRunner.bodyResumeDeclineRow(900, -1, "The connect budget ran out");
        assertTrue("sentinel kept: " + row, row.contains("900/-1 bytes"));
    }
}
