package org.klomp.snark;

import java.io.IOException;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row an announce writes when the tracker could not be reached.
 * <p>The tracker used to sit in the middle of the sentence. A base32 tracker host translated
 * to its {@code .i2p} name runs to 68 characters with the port, so on one live router 9 of
 * these rows reached 124 characters - past the log page - and the reason for the failure,
 * which is the part an operator acts on, was what fell off the end.
 *
 * @since 0.9.72+
 */
public class TrackerCommunicateRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>The live worst case: a 52-character base32 name, {@code .b32.i2p} and a port. */
    private static final String B32_HOST =
            "w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p:6969";

    /** <p>An opentracker host short enough to stay on the head line. */
    private static final String SHORT_HOST = "opentracker-public.i2p";

    /**
     * <p>Runs the cases. The row is a static of {@link TrackerClient}, so no torrent,
     * announce or router is needed.
     */
    public TrackerCommunicateRowTest() {
    }

    /**
     * <p>The failure is the finding, so it stays on the head line with the event, and the
     * tracker follows as a labelled segment rather than splitting the sentence.
     */
    @Test
    public void theFailureComesBeforeTheTracker() {
        String row = TrackerClient.communicateFailureRow(B32_HOST, "UDP announce error");
        String head = row.substring(0, row.indexOf('\n'));
        assertEquals(head, "Error communicating with the tracker -> UDP announce error");
        assertFalse("no host in the sentence: " + head, head.contains("b32.i2p"));
        assertTrue("the tracker is still named: " + row,
                   row.contains("* Tracker: " + B32_HOST));
    }

    /**
     * <p>The live row - a 73-character host and a two-word reason - fits the page once the
     * host is a segment of its own. Every one of the 9 measured rows was over it.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = TrackerClient.communicateFailureRow(B32_HOST, "UDP announce error");
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A tracker short enough to ride on the head line does - a row that needs two lines
     * when one would do spends a row of the log ring on nothing.
     */
    @Test
    public void aShortTrackerStaysOnTheHeadLine() {
        String row = TrackerClient.communicateFailureRow(SHORT_HOST, "No response");
        assertFalse("wrapped for no reason: " + row, row.contains("\n"));
        assertTrue(row, row.startsWith("Error communicating with the tracker -> No response"));
        assertTrue(row, row.contains(" * Tracker: " + SHORT_HOST));
    }

    /**
     * <p>An announce with no host to name says so. The old row printed
     * {@code Error communicating with  -> ...} with a double space where the host should
     * have been, which reads as a formatting mistake rather than as a tracker we have no
     * name for.
     */
    @Test
    public void anUnnamedTrackerSaysSo() {
        String row = TrackerClient.communicateFailureRow("", "Connection refused");
        assertTrue(row, row.contains("Tracker: not named"));
        assertFalse("a double space: " + row, row.contains("  "));
        assertFalse(row, TrackerClient.communicateFailureRow(null, "Timeout").contains("  "));
    }

    /**
     * <p>A fetch that came back with nothing is the fetcher's finding, and it writes its
     * own warning for it: the live log carried both rows for each of 366 failed
     * announces in 7h, one naming the reason and one naming only "No response". A
     * tracker that answered - badly, or with an empty body - is our finding, and keeps
     * its own warning.
     */
    @Test
    public void onlyAFailedFetchIsAlreadyReported() {
        assertTrue("the fetcher wrote this one: ",
                   TrackerClient.reportedByFetcher(new IOException("No response from tracker.x.i2p")));
        assertFalse("a tracker refusal is ours",
                    TrackerClient.reportedByFetcher(new IOException("tracker.x.i2p response: denied")));
        assertFalse("an empty body is ours",
                    TrackerClient.reportedByFetcher(new IOException("No data from tracker.x.i2p")));
        assertFalse("no message, no claim",
                    TrackerClient.reportedByFetcher(new IOException()));
    }
}
