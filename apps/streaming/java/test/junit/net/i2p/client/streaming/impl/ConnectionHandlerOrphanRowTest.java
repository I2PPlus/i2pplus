package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A closer run that could not close its orphans reports itself once.
 *
 * <p>It used to report each connection. One handler stop drained 523 orphaned
 * connections and wrote 523 WARN rows, each carrying a six-frame trace for an
 * {@code IOException("disconnected")} - 270 KB of the ring in 6.85 hours, seven
 * rendered lines per failure, every one of them saying that a connection nobody
 * took was already gone. The run is the event; the connections are its count.
 *
 * @since 0.9.72+
 */
public class ConnectionHandlerOrphanRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Builds nothing - the row under test is a static of {@link ConnectionHandler}
     * and its inputs are passed in as arguments.
     */
    public ConnectionHandlerOrphanRowTest() {
    }

    /**
     * <p>One row for the whole run, whatever it closed: the finding on the first
     * line, the error and the clean count on one continuation line.
     */
    @Test
    public void oneRowPerCloserRun() {
        String row = ConnectionHandler.orphanCloseRow(523, 0, "disconnected");
        String[] lines = row.split("\n");
        assertEquals("two rendered lines: " + row, 2, lines.length);
        assertEquals("Closing the connections no caller took -> 523 of 523 failed", lines[0]);
        assertEquals("* Error: disconnected * Closed cleanly: 0", lines[1]);
    }

    /**
     * <p>The tally says how many failed out of how many, so a run that lost one
     * connection in five hundred reads differently from one that lost all of them.
     */
    @Test
    public void theRowCountsTheFailuresAgainstTheRun() {
        String row = ConnectionHandler.orphanCloseRow(500, 497, "socket closed");
        assertTrue(row, row.contains("3 of 500 failed"));
        assertTrue(row, row.contains("Closed cleanly: 497"));
    }

    /**
     * <p>The failure's own words survive without the throwable - the trace was the
     * whole cost of the old row, and the message is the whole content of it.
     */
    @Test
    public void theRowCarriesTheErrorWords() {
        String row = ConnectionHandler.orphanCloseRow(4, 3, "connection reset");
        assertTrue(row, row.contains("Error: connection reset"));
    }

    /** <p>No rendered line runs past the log page.</p> */
    @Test
    public void theRowFitsTheLogPage() {
        for (String line : ConnectionHandler.orphanCloseRow(1_000_000, 0,
                                                             "an unusually long error message")
                                                              .split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
