package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows that report the newest lease date in a LeaseSet search's responses.
 * <p>All four printed the lease date as thirteen digits of epoch ms -
 * {@code with latest lease date: 1767225600000} - which is neither readable as a date nor the
 * quantity a reader is after. What matters is how stale the leases in the response are, and in
 * the one row that compared two of the stamps, the difference between them - the only finding in
 * the row - was never printed at all.
 *
 * @since 0.9.72+
 */
public class SearchStateLeaseAgeRowTest {

    /**
     * <p>A fixture group for the LeaseSet search rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public SearchStateLeaseAgeRowTest() {}

    /**
     * <p>A lease two hours old is said to be two hours old. The row keeps the peer's bracketed
     * hash, which is the only value in it that identifies who answered.
     */
    @Test
    public void theFirstResponseRowGivesAnAgeNotAStamp() {
        long now = 1_767_225_600_000L;
        String row = SearchState.firstLeaseSetRow("abcDEF", now - 2 * 60 * 60 * 1000L, now);
        assertEquals("First LeaseSet response from [abcDEF] -> Newest lease: 2h old", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>A lease dated ahead of this router's clock is named as what it is. A negative duration
     * is the only hint that a peer answered with a lease from the future, and it is a hint the
     * reader has to notice and then interpret.
     */
    @Test
    public void aLeaseDatedAheadIsSaidToBeInTheFuture() {
        long now = 1_767_225_600_000L;
        String row = SearchState.firstLeaseSetRow("abcDEF", now + 5 * 60 * 1000L, now);
        assertEquals("First LeaseSet response from [abcDEF] -> Newest lease: 5m in the future",
                     row);
    }

    /**
     * <p>The row for a newer response prints how much newer it is, which is the finding, and
     * neither of the two stamps it is derived from.
     */
    @Test
    public void theNewerResponseRowPrintsTheDifference() {
        long now = 1_767_225_600_000L;
        long first = now - 6 * 60 * 60 * 1000L;
        long newest = now - 2 * 60 * 60 * 1000L;
        String row = SearchState.newerLeaseSetRow(first, newest, now);
        assertEquals("Found a newer LeaseSet -> Newest lease: 2h old * Newer by: 4h", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The initial-phase rows count the responses and name the peer, and carry the same age in
     * place of the stamp.
     */
    @Test
    public void theInitialPhaseRowsCarryTheAgeToo() {
        long now = 1_767_225_600_000L;
        String row = SearchState.initialLeaseSetRow(3, "abcDEF", now - 45_000L, now);
        assertEquals("Initial LeaseSet response 3 from [abcDEF] -> Newest lease: 45s old", row);
        assertEquals(row, 1, row.split("\n").length);

        row = SearchState.bestInitialLeaseSetRow(now - 90 * 1000L, now);
        assertEquals("Best initial LeaseSet -> Newest lease: 90s old", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>No row carries an epoch stamp. A thirteen-digit number is what all four used to print,
     * and it is what makes the row unreadable, so the test pins that it cannot come back.
     */
    @Test
    public void noRowCarriesAnEpochStamp() {
        long now = 1_767_225_600_000L;
        String[] rows = new String[] {
            SearchState.firstLeaseSetRow("abcDEF", now - 1000L, now),
            SearchState.newerLeaseSetRow(now - 10_000L, now - 1000L, now),
            SearchState.initialLeaseSetRow(1, "abcDEF", now - 1000L, now),
            SearchState.bestInitialLeaseSetRow(now - 1000L, now),
        };
        for (String row : rows) {
            assertFalse(row, row.matches(".*\\d{7,}.*"));
            assertTrue(row + " is " + row.length() + " chars", row.length() <= 100);
        }
    }

    /**
     * <p>A lease dated at the epoch - what an unset or corrupt date reads as - is an age of
     * decades, and the row says so rather than printing a number no one can read.
     */
    @Test
    public void anUnsetDateReadsAsAnAgeNotADurationOverflow() {
        long now = 1_767_225_600_000L;
        String age = SearchState.leaseAge(0, now);
        assertTrue(age, age.endsWith(" old"));
        assertFalse(age, age.equals("n/a old"));
    }
}
