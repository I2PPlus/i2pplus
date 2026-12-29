package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Packing a log row's segments onto the head's line before breaking for a continuation.
 *
 * <p>A row that breaks after its head whatever the segments hold spends a whole line on a
 * short breakdown: a live router wrote 20 ban tallies whose second line carried one cause
 * under a 25-character head, 258 dropped-message rows whose second line carried one
 * duration, and 19 fetch-failure rows whose second line carried one hostname under a
 * 62-character reason.
 *
 * @since 0.9.72+
 */
public class LogRowPackTest {

    /** <p>The longest a rendered log line may run - the same limit the packer uses. */
    private static final int MAX_LINE = 100;

    /** <p>Holds no state; the packer is a static taking the row's parts. */
    public LogRowPackTest() {
    }

    /**
     * <p>Segments that fit share the head's line. The measured fetch-failure row - a
     * 62-character reason and a 27-character host - fits on one line with room to spare,
     * and used to spend two.
     */
    @Test
    public void segmentsThatFitShareTheHeadLine() {
        String row = Log.packRow("[Eepget] Fetch failed -> Connection timed out",
                                 "Host: opentracker.bt.i2p");
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertEquals("[Eepget] Fetch failed -> Connection timed out * Host: opentracker.bt.i2p",
                     row);
    }

    /**
     * <p>A segment that does not fit moves whole to a continuation line, and the break
     * falls between segments - never inside a value.
     */
    @Test
    public void anOverwideSegmentMovesWhole() {
        String longUrl = "URL: /a?info_hash=hidden&peer_id=%2dAZ5770&port=6881&ip=TV5peWqe" +
                         "AAAAAAAAAAAAAAAAAA.i2p&added=1";
        String row = Log.packRow("[Eepget] Fetch failed -> Connection timed out",
                                 "Host: opentracker.bt.i2p", longUrl, "Attempts: 3");
        String[] lines = row.split("\n");
        assertTrue("expected a wrap: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        // the URL is carried whole on one line, and the counts are not cut in half
        boolean whole = false;
        for (String line : lines) {
            if (line.endsWith(longUrl)) {whole = true;}
        }
        assertTrue("the URL stays whole on one line: " + row, whole);
        assertTrue("the counts stay whole: " + row, row.contains("Attempts: 3"));
    }

    /**
     * <p>A single segment wider than the column keeps its own line rather than being cut -
     * a value split across two rows is a value the reader cannot copy.
     */
    @Test
    public void aSegmentWiderThanTheColumnIsNotCut() {
        String huge = "URL: /" + new String(new char[140]).replace('\0', 'q');
        String row = Log.packRow("[Eepget] Fetch failed -> Connection timed out", huge);
        String[] lines = row.split("\n");
        assertEquals("one line for the head, one for the value: " + row, 2, lines.length);
        assertEquals("* " + huge, lines[1]);
    }

    /**
     * <p>An empty or absent segment is skipped, not written as an empty segment - a
     * trailing separator reads as a value the reader never gets.
     */
    @Test
    public void emptySegmentsAreSkipped() {
        String row = Log.packRow("Bans recorded -> 1 peer", "", null, "Invalid Hash: 1", "");
        assertEquals("Bans recorded -> 1 peer * Invalid Hash: 1", row);
        assertFalse("no dangling separator: " + row, row.endsWith("*"));
        assertFalse(row, row.contains(" * *"));
    }

    /**
     * <p>A head already at the column starts a continuation at once, and the segments that
     * fit share that continuation line.
     */
    @Test
    public void aFullHeadStartsTheSegmentsOnANewLine() {
        StringBuilder head = new StringBuilder("D");
        for (int i = 1; i < Log.LINE_LIMIT; i++) {
            head.append('x');
        }
        String row = Log.packRow(head.toString(), "Peers: 12", "RTT: 1.2s");
        String[] lines = row.split("\n");
        assertEquals("head, then the segments: " + row, 2, lines.length);
        assertEquals("* Peers: 12 * RTT: 1.2s", lines[1]);
    }

    /**
     * <p>No rendered line runs past the column, whatever the mix of segment widths - the
     * packer starts a new line rather than overflowing, and a segment wider than the
     * column keeps its own line rather than being cut.
     */
    @Test
    public void noRenderedLineOverflows() {
        String[] row = {Log.packRow("Walked udp.peer.minRTO to 700",
                                    "Continuing a run already reported", "From 850"),
                        Log.packRow("Terminations received -> 21 blocks",
                                    "Resource limits exceeded: 11", "Message 1 error: 5",
                                    "Banned: 2", "Remaining reasons: 3"),
                        Log.packRow("D", new String[0])};
        for (String r : row) {
            for (String line : r.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }
}
