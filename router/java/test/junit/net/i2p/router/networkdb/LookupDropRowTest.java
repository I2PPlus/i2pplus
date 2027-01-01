package net.i2p.router.networkdb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows written when a NetDb lookup arrives in a form nothing can answer.
 * <p>Both used to be written once per query with no throttle - 2,013 and 244 rows in one 6h41m
 * live window - and neither named the reason: one said replies went to us, which is the condition
 * rather than why it cannot be answered, and the other named the constant instead of the key.
 *
 * @since 0.9.72+
 */
public class LookupDropRowTest {

    /**
     * <p>A fixture group for the dropped-lookup rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public LookupDropRowTest() {}

    /**
     * <p>The finding is that no tunnel was named to answer on, and the row says that rather than
     * restating the condition the branch already tested.
     */
    @Test
    public void theNoReplyTunnelRowNamesWhyNothingCanAnswer() {
        String row = HandleDatabaseLookupMessageJob.noReplyTunnelRow("abcd12");
        assertEquals("Dropping a NetDb Lookup for [abcd12] -> It asks for a reply to us" +
                     " with no reply tunnel", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row + " is " + row.length() + " cols", row.length() <= 100);
    }

    /**
     * <p>The one bracketed value is the key, at the six-character form the log page links as a
     * hash. A bracket around anything else reads as a broken link.
     */
    @Test
    public void theOnlyBracketsHoldTheKeyHash() {
        String row = HandleDatabaseLookupMessageJob.noReplyTunnelRow("abcd12");
        assertEquals(row, 1, row.split("\\[").length - 1);
        assertEquals(row, 6, row.indexOf(']') - row.indexOf('[') - 1);
        assertTrue(row, row.contains("[abcd12]"));
        assertFalse(row, row.contains("("));
    }

    /**
     * <p>The all-zeros key is what the reader needs, not the name of the constant the code
     * compares against.
     */
    @Test
    public void theFakeKeyRowSaysWhatIsWrongWithTheKey() {
        String row = HandleDatabaseLookupMessageJob.fakeSearchKeyRow();
        assertEquals("Dropping a NetDb Lookup -> The search key is the all-zeros hash", row);
        assertFalse(row, row.contains("fake"));
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row + " is " + row.length() + " cols", row.length() <= 100);
    }

    /**
     * <p>One arrow per row, pointing at the reason, and no unlabelled value left over - the old
     * pair ended on a bare noun phrase with no outcome to read.
     */
    @Test
    public void eachRowPointsOnceAtItsReason() {
        String[] rows = {HandleDatabaseLookupMessageJob.noReplyTunnelRow("abcd12"),
                         HandleDatabaseLookupMessageJob.fakeSearchKeyRow()};
        for (String row : rows) {
            assertEquals(row, 1, row.split("->").length - 1);
            assertFalse(row, row.contains("="));
            assertTrue(row, row.startsWith("Dropping a NetDb Lookup"));
        }
    }
}
