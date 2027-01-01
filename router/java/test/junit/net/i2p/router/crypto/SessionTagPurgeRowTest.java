package net.i2p.router.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows a session-tag cleanup writes.
 * <p>The cleanup summary measured 270 columns on the page: one sentence ran seven counts together
 * with no separator between its clauses, and the two the reader wants - how many sets went, how
 * many tags remain - sat past the end of the line. The opener was a shout with the overage in a
 * semicolon clause.
 *
 * @since 0.9.72+
 */
public class SessionTagPurgeRowTest {

    /**
     * <p>A fixture group for the session-tag cleanup rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public SessionTagPurgeRowTest() {}

    /**
     * <p>The tally at the size that overflowed: 120 sets, 4,800 tags and a five-digit remainder.
     * Every line sits inside the page and both counts a reader needs are on the row.
     */
    @Test
    public void theMeasuredTallyFitsThePage() {
        String row = TransientSessionKeyManager.tagPurgeRow(120, 4800, 90, 15, 40, 6, 120000);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.contains("Removed: 120 tag sets"));
        assertTrue(row, row.contains("Tags left: 120000"));
        assertTrue(row, row.contains("Over 1,000 tags: 6 sets"));
    }

    /**
     * <p>The opener names the finding and the size of the overage on one line, with the
     * measurement in a labelled segment rather than a semicolon clause.
     */
    @Test
    public void theOpenerCarriesTheOverageOnOneLine() {
        String row = TransientSessionKeyManager.tagLimitRow(250);
        assertEquals(row, 1, row.split("\n").length);
        assertEquals(row, "Session tag limit exceeded -> Starting a cleanup" +
                          " * Over the limit: 250 tags", row);
    }
}
