package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a floodfill store whose entry will not be verified.
 * <p>The row wrote the finding on one line and the key on a continuation, so a 15-character
 * segment spent a second line of the log page beside a 63-character finding that had the columns
 * for it. The packed row is 78 characters and fits.
 *
 * @since 0.9.72+
 */
public class FloodfillStoreVerifyRowTest {

    /**
     * <p>A fixture group for the floodfill store rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public FloodfillStoreVerifyRowTest() {}

    /**
     * <p>The key rides the finding's line. Both halves of the reason - no acknowledging router,
     * and no client hash - are named, and the key is the bracketed six-character form the log
     * page links.
     */
    @Test
    public void theKeyRidesTheFindingsLine() {
        String row = FloodfillStoreJob.noVerifyTargetRow("wMroU3");
        assertEquals("Skipping LeaseSet verify -> No successful router or client hash" +
                     " * Key: [wMroU3]", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The row stays inside the log page for any key. Six characters is the house form for a
     * router hash, so the value cannot grow.
     */
    @Test
    public void theRowStaysInsideThePage() {
        String row = FloodfillStoreJob.noVerifyTargetRow("abcdef");
        assertTrue(row, row.length() <= 100);
        assertEquals(row, 1, row.split("\n").length);
    }
}
