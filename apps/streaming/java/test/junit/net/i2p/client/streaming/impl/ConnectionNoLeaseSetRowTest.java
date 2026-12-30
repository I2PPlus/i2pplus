package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.LogSuppressor;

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
 * <p>It was also keyed as throttled and collapsed nothing: the suppressor a
 * {@link net.i2p.util.Log} builds for itself allows a thousand repeats and then stays quiet
 * for 60 seconds, and an application retries a destination with no LeaseSet more slowly
 * than that window expires. 663 rows in 240 minutes on a live router carried no tally at
 * all, 188 of them the same sentence for one destination. The window is ten minutes now,
 * and the cases below replay the measured rate through both shapes.
 *
 * @since 0.9.72+
 */
public class ConnectionNoLeaseSetRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A destination in the form this connection renders it. */
    private static final String PEER = "[4cxcka62]";

    /** <p>Start of the replayed live window, an arbitrary fixed wall-clock ms. */
    private static final long T0 = 1700000000000L;

    /** <p>Spacing between retries of one destination, as measured on a live router. */
    private static final long LIVE_SPACING_MS = 77 * 1000L;

    /** <p>Abandon rows written for one destination in the measured 240-minute window. */
    private static final int LIVE_ABANDONS = 188;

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
        assertTrue(row, row.startsWith("Connect abandoned to " + PEER + " -> No LeaseSet"));
    }

    /**
     * <p>The condition after the arrow stands alone. The destination is named in front of
     * the arrow, so "for the destination" behind it pointed at what the reader was already
     * looking at - 18 columns on each of 176 rows in one 78-minute window, and the two
     * counts onto a second line of their own along with it.
     */
    @Test
    public void theConditionDoesNotNameTheDestinationTwice() {
        String row = Connection.noLeaseSetAbandonRow(PEER, 3, 24200L);
        String after = row.substring(row.indexOf(" -> "));
        assertFalse("the destination named twice: " + row, after.contains("destination"));
        // and the counts ride the finding's line instead of starting one of their own
        assertTrue(row, row.contains(" -> No LeaseSet * Router reports: 3"));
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

    /**
     * <p>The router's own throttle collapses the rate measured on a live router: 188
     * abandons to one destination at one every 77 seconds come out as one row per
     * ten-minute window, each carrying the tally of what it stands for.
     */
    @Test
    public void theThrottleCollapsesTheMeasuredRate() {
        String key = "noLeaseSet-" + System.nanoTime();
        int wrote = 0;
        for (int i = 0; i < LIVE_ABANDONS; i++) {
            if (Connection.NO_LEASESET_ROW_SUPPRESSOR.record(key, T0 + i * LIVE_SPACING_MS)
                        .log) {wrote++;}
        }
        assertTrue("wrote " + wrote + " rows for " + LIVE_ABANDONS + " abandons", wrote <= 25);
        assertTrue("a failure that goes quiet and comes back still reports: " + wrote, wrote >= 20);
    }

    /**
     * <p>The same replay through the shape a {@link net.i2p.util.Log} builds for itself
     * writes every row: the window is always expired by the time the next retry lands, so
     * the throttle call reads as a throttle and collapses nothing. That is what the row
     * did before the window was widened - 663 rows in 240 minutes, none with a tally.
     */
    @Test
    public void theDefaultShapeWouldHaveWrittenEveryRow() {
        LogSuppressor sup = new LogSuppressor();
        int wrote = 0;
        for (int i = 0; i < LIVE_ABANDONS; i++) {
            if (sup.record(PEER, T0 + i * LIVE_SPACING_MS).log) {wrote++;}
        }
        assertEquals(LIVE_ABANDONS, wrote);
    }

    /**
     * <p>One destination's silence does not hide another's: the throttle is keyed per
     * destination, so the first abandon for each of two destinations is written even when
     * they land in the same window, and the second for one of them is not.
     */
    @Test
    public void eachDestinationIsCollapsedApart() {
        LogSuppressor sup = new LogSuppressor(Connection.NO_LEASESET_ROW_BURST,
                                              Connection.NO_LEASESET_ROW_WINDOW_MS);
        assertTrue(sup.record("noLeaseSet-" + PEER, T0).log);
        assertTrue("a different destination is its own condition",
                   sup.record("noLeaseSet-[vej4thpw]", T0).log);
        assertFalse("the second row for one destination inside the window is hidden",
                    sup.record("noLeaseSet-" + PEER, T0 + 1000L).log);
    }
}
