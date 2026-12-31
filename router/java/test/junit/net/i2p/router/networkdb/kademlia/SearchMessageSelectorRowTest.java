package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows one search writes as its message selector is created, answers and stops.
 * <p>All four opened with {@code [ID 12]} - a bracketed value the log page reads as a link to a
 * router or a lease set, and there is none - and the creation row then wrote
 * {@code Created: Search selector } with a trailing space and put the peer and the key on a
 * continuation line, two lines for one 78-character row.
 *
 * @since 0.9.72+
 */
public class SearchMessageSelectorRowTest {

    /**
     * <p>A fixture group for the search selector rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public SearchMessageSelectorRowTest() {}

    /**
     * <p>The row for a new selector names the peer queried and the key searched for, both in the
     * bracketed form the log page links, on the finding's own line.
     */
    @Test
    public void theCreatedRowNamesPeerAndKey() {
        String row = SearchMessageSelector.createdRow(12, "wMroU3", "ab2cd3ef");
        assertEquals("Search selector 12 created -> Waiting for a reply from [wMroU3]" +
                     " * Key: [ab2cd3ef]", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The row for a selector that stops says why - the reply arrived - and keeps the peer and
     * the key beside it, so one search's rows can be read side by side.
     */
    @Test
    public void theStoppedRowSaysWhyMatchingEnded() {
        String row = SearchMessageSelector.stoppedRow(12, "wMroU3", "ab2cd3ef");
        assertEquals("Search selector 12 stops matching -> The reply was received" +
                     " * Peer: [wMroU3] * Key: [ab2cd3ef]", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The row for a search answered by a DatabaseStore carries the caveat as the finding: a
     * store names no sender, so the answer may not have come from the peer queried. It used to
     * sit on a second line behind an explanation of its own.
     */
    @Test
    public void theStoreRowCarriesTheCaveatAsTheFinding() {
        String row = SearchMessageSelector.storeMatchRow(12);
        assertEquals("Search selector 12 matched a DatabaseStore for the key" +
                     " -> Matching stops, sender unknown", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The row for a reply from the queried peer names that peer in the linkable form.
     */
    @Test
    public void theReplyRowNamesThePeerThatAnswered() {
        String row = SearchMessageSelector.replyMatchRow(12, "wMroU3");
        assertEquals("Search selector 12 matched a search reply from [wMroU3] -> Matching stops",
                     row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>No row opens on a bracketed id and none spends a line on an id alone. The brackets the
     * log page links are for hashes, and every row here still carries the id for grepping.
     */
    @Test
    public void noRowSquatsOnTheLinkifierBrackets() {
        String[] rows = new String[] {
            SearchMessageSelector.createdRow(12, "wMroU3", "ab2cd3ef"),
            SearchMessageSelector.stoppedRow(12, "wMroU3", "ab2cd3ef"),
            SearchMessageSelector.storeMatchRow(12),
            SearchMessageSelector.replyMatchRow(12, "wMroU3"),
        };
        for (String row : rows) {
            assertFalse(row, row.startsWith("["));
            assertFalse(row, row.contains("[ID"));
            assertTrue(row, row.contains("12"));
            assertTrue(row, row.length() <= 100);
            assertEquals(row, 1, row.split("\n").length);
        }
    }
}
