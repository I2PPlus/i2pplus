package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a connect abandoned after the router reported no LeaseSet for the
 * destination too many times.
 *
 * <p>The row ran 88 times in a 30-minute window on a live router, and neither of its two
 * counts said what it counted. "Reports: 3" named no reporter and no subject - the router
 * is the one reporting, and what it reports is the missing LeaseSet - and "Took: 24.2s"
 * read as a finished action when nothing finished: the number is how long the connect had
 * been waiting on a LeaseSet search before the answer landed saying there wasn't one.
 *
 * <p>The row is a static that takes its parts as arguments, so no connection, session or
 * network is needed to run these cases.
 *
 * @since 0.9.72+
 */
public class ConnectionNoLeaseSetRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A destination in the form this connection renders it. */
    private static final String PEER = "[4cxcka62]";

    /**
     * <p>Runs the cases.
     */
    public ConnectionNoLeaseSetRowTest() {
    }

    /**
     * <p>The event leads and the outcome follows the arrow, so the row reads the way
     * every other row in the log does.
     */
    @Test
    public void theEventLeadsAndTheOutcomeFollowsTheArrow() {
        String row = Connection.noLeaseSetAbandonRow(PEER, 3, 24200L);
        assertTrue(row, row.startsWith("Connect abandoned to " + PEER +
                                       " -> No LeaseSet for the destination"));
    }

    /**
     * <p>A count names its actor and its subject. "Reports" alone is a bare key: the
     * reader cannot tell whether we reported, the peer reported, or the router did, nor
     * what was reported.
     */
    @Test
    public void theReportCountNamesWhoReportsWhat() {
        String row = Connection.noLeaseSetAbandonRow(PEER, 3, 24200L);
        assertTrue(row, row.contains("Router reports: 3"));
        assertFalse("a bare key is not a measurement: " + row, row.contains(" * Reports: "));
    }

    /**
     * <p>The duration is the age of a connect that never completed, not the time an
     * action took. "Took" is the house word for a finished action - a connect that
     * opened, a send that completed - and using it here describes something that did
     * not happen.
     */
    @Test
    public void theDurationSaysWhatItMeasures() {
        String row = Connection.noLeaseSetAbandonRow(PEER, 3, 24200L);
        assertTrue(row, row.contains("Connect age: 24.2s"));
        assertFalse("nothing was completed, so nothing took a time: " + row,
                    row.contains("Took: "));
    }

    /**
     * <p>The unit comes from the formatter, never from concatenation: a duration that
     * already carries "s" and a concatenated one prints "24.2ss", and a sub-second age
     * printed as whole seconds prints "0s".
     */
    @Test
    public void theDurationCarriesOneUnit() {
        String row = Connection.noLeaseSetAbandonRow(PEER, 3, 400L);
        assertTrue("a sub-second age keeps its unit: " + row, row.contains("Connect age: 400ms"));
        assertFalse(row, row.contains("msms"));
        assertFalse(row, row.contains("0s"));
    }

    /**
     * <p>Every rendered line stays inside the column, including with the longest tally
     * and age the row can carry.
     */
    @Test
    public void everyLineFitsTheColumn() {
        String row = Connection.noLeaseSetAbandonRow(PEER, Integer.MAX_VALUE, Long.MAX_VALUE);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
