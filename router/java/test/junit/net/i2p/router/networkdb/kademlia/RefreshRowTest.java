package net.i2p.router.networkdb.kademlia;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pins the one-line shape of the router refresh row. The job refreshes one
 * router per run at a 1.5-6.5 s requeue, so a second rendered line is 600-1,400
 * lines an hour spent on a row that already fit on the first.
 */
public class RefreshRowTest {

    /** Columns the worst-case row is allowed to spend. */
    private static final int BUDGET = 90;

    /** The longest publish stamp formatTime renders in a supported locale. */
    private static final String WORST_DATE = "Dec 31, 2026, 12:41:20 PM";

    @Test
    public void rowFitsOnOneLine() {
        String row = RefreshRoutersJob.refreshRow(20, "by7luzwh", WORST_DATE);
        assertEquals(1, row.split("\n").length);
        assertTrue("row is " + row.length() + " columns: " + row, row.length() <= BUDGET);
    }

    @Test
    public void worstCaseStillFitsOnOneLine() {
        // A three-digit timeout is the largest value the property can hold
        // without the row losing its unit.
        String row = RefreshRoutersJob.refreshRow(999, "by7luzwh", WORST_DATE);
        assertEquals(1, row.split("\n").length);
        assertTrue("row is " + row.length() + " columns: " + row, row.length() <= BUDGET);
    }

    @Test
    public void rowNamesTheRouterAndBothMeasurements() {
        String row = RefreshRoutersJob.refreshRow(15, "by7luzwh", WORST_DATE);
        // The hash is bracketed so the console log linkifier turns it into a
        // link; an unbracketed hash is dead text in the log viewer.
        assertTrue(row, row.contains("[by7luzwh]"));
        assertTrue(row, row.contains("Timeout: 15s"));
        assertTrue(row, row.contains("Published: " + WORST_DATE));
    }

    @Test
    public void arrowPointsAtTheMeasurements() {
        String row = RefreshRoutersJob.refreshRow(10, "by7luzwh", WORST_DATE);
        int arrow = row.indexOf(" -> ");
        assertTrue(row, arrow > 0);
        assertTrue(row, row.indexOf("Timeout:", arrow) > 0);
        // one rendered line, so the arrow can never dangle at its end
        assertFalse(row, row.trim().endsWith("->"));
    }
}
