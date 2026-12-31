package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.Log;

/**
 * <p>The row for Snark holding requests back from one peer because its own bandwidth limit is
 * reached.
 * <p>It was written once per chunk received - this runs on every chunk from every peer while the
 * limit holds - and its two counters sat on a continuation line. The row is now throttled per
 * peer, so the suppressed count arrives with it, and the whole thing has to fit the log page with
 * that tally attached.
 *
 * @since 0.9.72+
 */
public class PeerStateHeldRequestsRowTest {

    /**
     * <p>A fixture group for the held-request row; it holds no state.
     *
     * @since 0.9.72+
     */
    public PeerStateHeldRequestsRowTest() {}

    /**
     * <p>The cause is our own limit, not the peer, and both counters ride the finding's line -
     * what is already asked for, and how much more this peer may have outstanding.
     */
    @Test
    public void theRowNamesTheCauseAndBothCounters() {
        String row = PeerState.heldRequestsRow("[abcdefgh]", 12, 32);
        assertEquals("Holding requests back from [abcdefgh] -> Our bandwidth limit" +
                     " * In flight: 12 * Request limit: 32", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>The row is throttled, so the count of collapsed repeats is attached to it. With the
     * tally on it, no rendered line may pass the log page - the row is written thousands of
     * times an hour, and a row that spends two of them is two thousand lines an hour.
     */
    @Test
    public void theRowStillFitsThePageWithItsTally() {
        String row = PeerState.heldRequestsRow("[abcdefgh]", 1234, 512);
        String tallied = Log.placeTally(row, Log.suppressedTally(1799));
        assertTrue(tallied, tallied.contains("(1/1800 shown)"));
        for (String line : tallied.split("\n")) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
    }

    /**
     * <p>An empty window and a full one both read: zero in flight is a real state, not a blank.
     */
    @Test
    public void anEmptyWindowStillReads() {
        String row = PeerState.heldRequestsRow("[abcdefgh]", 0, 0);
        assertTrue(row, row.contains("In flight: 0"));
        assertTrue(row, row.contains("Request limit: 0"));
    }
}
