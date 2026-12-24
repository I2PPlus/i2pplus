package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how a slow first request is reported: every span named for what it
 * actually measures, and the two hand-off paths named apart.
 * <p>The row used to print one span covering everything from opening the backend
 * socket to finishing the request, labelled "Start runners". A persistent
 * connection runs its whole request inline on the handler thread, so that span is
 * the response transfer, not the cost of finding a runner. The outliers it
 * produced - 60, 93, 120, 160 and 227 seconds - read as a scheduling stall of
 * that length and sent the search in the wrong direction; the largest of them is
 * one large download.
 * <p>Splitting the span also splits the diagnosis: header preparation is our own
 * code, the hand-off is the runner pool's, and the read is the client's. Only two
 * of those three are ours to fix.
 *
 * @since 0.9.72+
 */
public class I2PTunnelHTTPServerTimingRowTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * tunnel or socket is needed.
     */
    public I2PTunnelHTTPServerTimingRowTest() {
    }

    /** <p>A client, already in the bracketed form the row carries. */
    private static final String CLIENT = "[abcdefghijklmnop]";

    /**
     * <p>An inline request's long span is its own handling, and the row has to say
     * so: the same number labelled as a hand-off is a claim that the runner pool
     * took 227 seconds to find a thread.
     */
    @Test
    public void testAnInlineRequestIsLabelledAsHandling() {
        String row = I2PTunnelHTTPServer.slowFirstRequestRow(227_000L, 1L, 0L, 226_999L, 0L,
                                                             CLIENT, true);
        assertTrue(row, row.contains("Handled inline: 226999ms"));
        assertFalse(row, row.contains("Runner hand-off"));
        assertFalse(row, row.contains("Start runners"));
    }

    /** <p>A request handed to the pool is labelled as the hand-off, not as handling. */
    @Test
    public void testAnOffloadedRequestIsLabelledAsAHandOff() {
        String row = I2PTunnelHTTPServer.slowFirstRequestRow(3_400L, 1L, 0L, 3_399L, 0L,
                                                             CLIENT, false);
        assertTrue(row, row.contains("Runner hand-off: 3399ms"));
        assertFalse(row, row.contains("Handled inline"));
    }

    /**
     * <p>The header read is the client's, and it is the span that dominates: a
     * 60-second ring of these rows put 98.4% of the time there, at a median of
     * 2.2s. It has to be named separately from anything the router does, or the
     * router is blamed for a slow client.
     */
    @Test
    public void testTheHeaderReadIsNamedApartFromOurOwnWork() {
        String row = I2PTunnelHTTPServer.slowFirstRequestRow(2_500L, 1L, 2L, 3L, 2_494L,
                                                             CLIENT, true);
        assertTrue(row, row.contains("Read headers: 2494ms"));
        assertTrue(row, row.contains("Header prep: 2ms"));
        assertTrue(row, row.contains("Socket create: 1ms"));
    }

    /** <p>The head line still leads with the total and the client, as before. */
    @Test
    public void testTheHeadLineNamesTheTotalAndTheClient() {
        String row = I2PTunnelHTTPServer.slowFirstRequestRow(2_100L, 15L, 1L, 2L, 2_082L,
                                                             CLIENT, false);
        assertTrue(row, row.startsWith("[HTTPServer] Slow first request (2100ms) from " + CLIENT));
    }

    /**
     * <p>One continuation line, and no emitted line over the house limit. The row
     * is the busiest latency row in the log and it is read in a console window.
     */
    @Test
    public void testTheRowFitsTheHouseLineBudget() {
        String row = I2PTunnelHTTPServer.slowFirstRequestRow(227_000L, 1_000L, 1_000L,
                                                             227_000L, 227_000L, CLIENT, true);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals(row, "* ", lines[1].substring(0, 2));
        for (String s : lines) {
            assertTrue(s + " (" + s.length() + ")", s.length() <= 100);
        }
    }
}
