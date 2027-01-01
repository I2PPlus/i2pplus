package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows for a direct NetDb lookup that arrived with its reply key set to this router - the
 * pre-0.9.67 loopback bug.
 * <p>The old pair read {@code "Fixing direct RouterInfo lookup from us, actually from [x]"} and
 * {@code "Dropping direct RouterInfo lookup from our own router"}: the first stated the bug as a
 * contradiction without saying what was corrected, and both were written once per lookup with no
 * throttle - 2,013 rows in one 6h41m live window.
 *
 * @since 0.9.72+
 */
public class LookupLoopbackRowTest {

    /**
     * <p>A fixture group for the loopback-lookup rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public LookupLoopbackRowTest() {}

    /**
     * <p>The finding is the correction: the reply key named us, so it is rewritten to the peer
     * the lookup actually came from.
     */
    @Test
    public void theFixedRowNamesTheCorrectionItMakes() {
        String row = FloodfillDatabaseLookupMessageHandler.loopbackFixedRow("RouterInfo", "abcd12");
        assertEquals("Fixing a direct RouterInfo lookup -> Its reply key named us," +
                     " rewriting it to [abcd12]", row);
        assertFalse(row, row.contains("actually from"));
        assertFalse(row, row.contains("from us"));
    }

    /**
     * <p>The one bracketed value is the peer's hash, at the six-character form the log page links.
     */
    @Test
    public void theRewrittenKeyIsBracketedAsAHash() {
        String row = FloodfillDatabaseLookupMessageHandler.loopbackFixedRow("LeaseSet", "abcd12");
        assertEquals(row, 1, row.split("\\[").length - 1);
        assertEquals(row, 6, row.indexOf(']') - row.indexOf('[') - 1);
        assertTrue(row, row.contains("rewriting it to [abcd12]"));
    }

    /**
     * <p>With no peer identified there is no reply key to write, and the row says that instead of
     * naming the constant the branch compared.
     */
    @Test
    public void theDroppedRowSaysWhyNothingCanAnswer() {
        String row = FloodfillDatabaseLookupMessageHandler.loopbackDroppedRow("RouterInfo");
        assertEquals("Dropping a direct RouterInfo lookup -> Its reply key is ours" +
                     " and no peer was identified", row);
        assertFalse(row, row.contains("our own router"));
    }

    /**
     * <p>Every lookup type the handler names, at the longest of them, and the row still sits on
     * one line inside the column - the type word is the only variable part of the head.
     */
    @Test
    public void everyLookupTypeFitsOneLine() {
        String[] types = {"Exploratory", "RouterInfo", "LeaseSet", "Any"};
        for (String type : types) {
            String fixed = FloodfillDatabaseLookupMessageHandler.loopbackFixedRow(type, "abcd12");
            String dropped = FloodfillDatabaseLookupMessageHandler.loopbackDroppedRow(type);
            for (String row : new String[] {fixed, dropped}) {
                assertEquals(row, 1, row.split("\n").length);
                assertEquals(row, 1, row.split("->").length - 1);
                assertTrue(row + " is " + row.length() + " cols", row.length() <= 100);
            }
        }
    }
}
