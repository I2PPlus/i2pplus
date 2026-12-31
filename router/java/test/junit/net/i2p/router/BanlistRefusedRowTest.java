package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pins the one-line shape of the refused-ban row. A banlist over its limit
 * refused every ban it was offered - 39,290 refusals in 11h28m in one measured
 * run - so a second rendered line is tens of thousands of lines spent on the
 * same event.
 */
public class BanlistRefusedRowTest {

    /** A cause long enough to have pushed the old two-line row over. */
    private static final String LONG_CAUSE =
            "Peer sent a RouterInfo whose signature did not verify against its own keys";

    @Test
    public void shortCauseStaysOnOneLine() {
        String row = Banlist.refusedBanRow(5000, "SSU handshake failed");
        assertEquals(1, row.split("\n").length);
        assertTrue(row, row.contains("Cause: SSU handshake failed"));
    }

    @Test
    public void longCauseStillStaysOnOneLine() {
        String row = Banlist.refusedBanRow(5000, LONG_CAUSE);
        assertEquals(1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    @Test
    public void worstCaseFitsTheBudget() {
        // A five-digit limit is the largest the property can hold, and a cause
        // with a run of newlines is what a stored multi-line reason looks like.
        String row = Banlist.refusedBanRow(99999, "first line\n   second line\tthird");
        assertEquals(1, row.split("\n").length);
        assertTrue("row is " + row.length() + " columns: " + row, row.length() <= 100);
    }

    @Test
    public void noCauseIsNamedNotBlank() {
        String row = Banlist.refusedBanRow(5000, null);
        assertTrue(row, row.contains("Cause: No cause recorded"));
        assertFalse(row, row.endsWith(":"));
    }

    @Test
    public void rowCarriesTheLimitAndItsUnit() {
        String row = Banlist.refusedBanRow(5000, "x");
        assertTrue(row, row.contains("Limit: 5000 bans"));
    }
}
