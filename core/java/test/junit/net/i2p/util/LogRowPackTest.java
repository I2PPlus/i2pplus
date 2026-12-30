package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * <p>Packing a log row's segments onto the head's line before breaking for a continuation,
 * and placing a suppressed-repeats tally on the line it counts.
 *
 * <p>A row that breaks after its head whatever the segments hold spends a whole line on a
 * short breakdown: a live router wrote 20 ban tallies whose second line carried one cause
 * under a 25-character head, 258 dropped-message rows whose second line carried one
 * duration, and 19 fetch-failure rows whose second line carried one hostname under a
 * 62-character reason.
 *
 * <p>The other half is the opposite failure: a row already at the column with a tally
 * appended to it. 8,018 rows across 1,022 shapes of one ring's log got past the column
 * that way - more than half of every over-long row the router writes.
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

    /**
     * <p>A value of {@code n} {@code x} characters, to build rows of an exact width.
     *
     * @param n how many characters
     * @return the value, never null
     */
    private static String value(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append('x');
        }
        return sb.toString();
    }

    /**
     * <p>A tally rides the line it counts whenever it fits there - a tally alone on a row
     * reads as a separate finding, and 947 of them spent a whole row of one ring's log on
     * two words.
     */
    @Test
    public void aTallyThatFitsStaysOnItsLine() {
        String row = Log.placeTally("[SSU] Hole punch rejected -> Peer is banned\n" +
                                    "* Punches: 3 * Peer: 198.51.100.7:17616",
                                    Log.suppressedTally(1));
        assertEquals("[SSU] Hole punch rejected -> Peer is banned\n" +
                     "* Punches: 3 * Peer: 198.51.100.7:17616 (1/2 shown)", row);
    }

    /**
     * <p>A row already at the column plus the tally is over it, and that is how 8,018 rows
     * across 1,022 shapes of one ring got there. The last line is re-wrapped at its last
     * segment boundary: the tally stays with a segment, the event stays one event, and
     * both lines come back inside the limit.
     */
    @Test
    public void aTallyThatWouldOverflowRewrapsTheLastLine() {
        String row = Log.placeTally("[SSU] Corrupt SessionConfirmed received -> Rejected\n" +
                                    "* Reason: " + value(60) + " * Peer: 198.51.100.7:17616",
                                    Log.suppressedTally(4));
        String[] lines = row.split("\n");
        assertEquals("head, reason, peer with the tally: " + row, 3, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue("the tally stays with a segment: " + lines[2],
                   lines[2].equals("* Peer: 198.51.100.7:17616 (1/5 shown)"));
        assertTrue("the reason keeps its own line: " + lines[1],
                   lines[1].startsWith("* Reason: " + value(60)));
    }

    /**
     * <p>A row with no segment boundary to break at - one long indivisible value, a base64
     * blob, a path - keeps the tally inline and goes over by the clause's length. Cutting
     * the value to save the column would cost more than the overage.
     */
    @Test
    public void aRowWithNoBoundaryKeepsTheTallyInline() {
        String row = Log.placeTally("* Payload: " + value(88), Log.suppressedTally(2));
        assertEquals(1, row.split("\n").length);
        assertTrue(row, row.endsWith("(1/3 shown)"));
    }

    /** <p>No suppressed repeats leaves the row exactly as the caller wrote it. */
    @Test
    public void noRepeatsLeavesTheRowAlone() {
        String row = "[SSU] Hole punch rejected -> Peer is banned * Punches: 3";
        assertEquals(row, Log.placeTally(row, Log.suppressedTally(0)));
    }

    /**
     * <p>A named list is laid out the way a row is: entries share a continuation line while
     * they fit, and an entry that will not fit moves whole onto the next line. The
     * pinned-parameter row joined eight "name ships value range" entries onto one line and
     * wrote 454 columns, four times the page, with 12 such lines in one 78-minute window.
     */
    @Test
    public void aLongListBreaksBetweenEntriesNotInsideOne() {
        List<String> entries = Arrays.asList(value(40), value(40), value(40), value(40));
        String out = Log.packList(entries);
        StringBuilder joined = new StringBuilder();
        int lines = 0;
        for (String line : out.split("\n")) {
            if (line.isEmpty()) {continue;}
            lines++;
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
            assertTrue("a continuation line is missing its prefix: " + line, line.startsWith("* "));
            if (joined.length() > 0) {joined.append(" * ");}
            joined.append(line.substring(2));
        }
        assertTrue("four 40-char entries cannot fit one line", lines > 1);
        // Every entry survives whole - the break is between entries, never inside one.
        String[] back = joined.toString().split(" \\* ");
        assertEquals(entries.size(), back.length);
        for (String entry : back) {
            assertEquals("an entry was split: " + entry, 40, entry.length());
        }
    }

    /**
     * <p>A list that fits is one line. Packing is not wrapping: fixing the 454-column case
     * must not spend a second line on every short list the router writes.
     */
    @Test
    public void aShortListStaysOnOneLine() {
        String out = Log.packList(Arrays.asList("paramA ships 8 range 2-8",
                                                "paramB ships 50 range 50-2000"));
        assertEquals("\n* paramA ships 8 range 2-8 * paramB ships 50 range 50-2000", out);
        int lines = 0;
        for (String line : out.split("\n")) {
            if (!line.isEmpty()) {lines++;}
        }
        assertEquals("one continuation line: " + out, 1, lines);
    }

    /**
     * <p>Nothing to name spends no line at all, and a null or blank entry cannot leave a
     * dangling continuation prefix behind.
     */
    @Test
    public void nothingToNamesSpendsNoLine() {
        assertEquals("", Log.packList(Collections.<String>emptyList()));
        assertEquals("", Log.packList(null));
        assertEquals("\n* only", Log.packList(Arrays.asList("", null, "only", "")));
    }
}
