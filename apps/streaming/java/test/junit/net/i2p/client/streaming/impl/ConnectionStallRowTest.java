package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.Test;

/**
 * <p>Tests the liveness-backstop rows and the disconnect row that reports a peer
 * that answered nothing: each one names the destination it is about, and none of
 * them runs past the log page.
 *
 * <p>They did not use to. The throttle key behind them was one string for the whole
 * router, so a single stalled stream owned the throttle and every other stream's
 * stall was collapsed into its count. Measured over 115 minutes on a live router:
 * 91 {@code Holding the stream} rows, all of them about one destination, none of
 * them saying which, with {@code (1/30 shown)} counts beside them hiding every
 * other stalled stream in the process. Re-keying the throttle per destination only
 * helps if the row itself identifies the stream it speaks for.
 *
 * @since 0.9.72+
 */
public class ConnectionStallRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>The packing budget {@link Connection} fills a stall row's segment lines to - the
     * house column, {@link #MAX_LINE}, and not four columns short of it. The row used to
     * reserve the collapsed-repeats tally's sixteen columns on every line it wrote and almost
     * never collected them: a live router wrote 52 held rows in 24 minutes and none carried a
     * tally, while the reservation split the segments of 37 of them across two lines. The
     * tally's width is paid where it lands instead - {@code Log} re-wraps a row at a segment
     * boundary rather than pushing it past the column, pinned in the core log tests.
     */
    private static final int STALL_BUDGET = 100;

    /** <p>The worst-case collapsed-repeats tally the suppressor appends. */
    private static final String TALLY = " (1/1000 shown)";

    /** <p>A destination in the form the log linkifier parses. */
    private static final String PEER = "[nro2cwb7]";

    /** <p>A label in the form {@link Connection#shortLabel()} produces. */
    private static final String LABEL = "From: [us3xk7q] * To: " + PEER;

    /**
     * <p>A stream-ID pair in the form {@link Connection#streamIds()} prints - the
     * only thing that tells one of a destination's streams from another.
     */
    private static final String STREAM = "PgHS5g/XXZWXQ";

    /**
     * <p>Builds nothing - every row under test is a static of {@link Connection}
     * and its inputs are passed in as arguments.
     */
    public ConnectionStallRowTest() {
    }

    /**
     * <p>The held row is the one that used to name nobody. With a per-destination
     * throttle key it is the only thing that says which stream is being held, so
     * the destination has to be on the first line, where a reader sees it before
     * any of the numbers.
     * <p>The reason for holding is words after the arrow. It used to be a segment
     * with no value beside the two ages, which reads as a third measurement and
     * states nothing.
     * <p>The finding is worded as it is in the two rows that close the same stall -
     * {@code unacked}, not {@code unACKed} - so one search finds all three.
     */
    @Test
    public void heldRowNamesTheStreamItHolds() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 92_000L, 30, 0, 92_000L, STREAM);
        String first = row.split("\n")[0];
        assertTrue("the destination is on the first line: " + first, first.contains(PEER));
        assertTrue("the outcome follows the arrow: " + first,
                   first.startsWith("Oldest unacked packet stalled -> Peer still answering, " +
                                    "keeping the stream open with "));
        assertFalse("\"for\" reads as a duration and the value is a destination: " + first,
                    first.contains(" for ["));
    }

    /**
     * <p>The measured case: one live row read 112s stalled, 114s since progress and
     * 114s since anything was received. The progress age repeated the receipt, so it
     * is dropped and the row spends its segments on the measurements that differ - and
     * the three that remain fit one segment line under the packing budget, so the row
     * is the finding and one line of numbers.
     */
    @Test
    public void heldRowDropsAnAgeItWouldRepeat() {
        String row = Connection.stallHeldRow(PEER, 112_000L, 114_000L, 50, 0, 114_000L, STREAM);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the segments: " + row, 2, lines.length);
        assertFalse("the progress age repeats the receipt: " + row,
                    row.contains("Progress"));
        assertTrue(row, row.contains("Path stall: 112s"));
        assertTrue(row, row.contains("Last received: 114s"));
        assertTrue(row, row.contains("Resends: 50"));
        List<String> values = new ArrayList<>(5);
        for (int i = 1; i < lines.length; i++) {
            for (String seg : lines[i].split(" \\* ")) {
                values.add(valueOf(seg));
            }
        }
        assertEquals("one value under two labels: " + row, values.size(),
                     new HashSet<>(values).size());
    }

    /**
     * <p>The value part of a {@code key: value} segment - what two segments on one
     * row would be repeating.
     *
     * @param seg one segment of a rendered row
     * @return the value, or the segment itself when it carries no key
     */
    private static String valueOf(String seg) {
        int colon = seg.indexOf(": ");
        return colon < 0 ? seg : seg.substring(colon + 2);
    }

    /** <p>The forcing row names the stream it closed and carries the path age. */
    @Test
    public void forcingRowNamesTheStreamItCloses() {
        String row = Connection.stallForcingRow(PEER, 120_000L, 120_000L, STREAM);
        String first = row.split("\n")[0];
        assertTrue(first.contains(PEER));
        assertTrue("the stream is named beside the destination: " + first,
                   first.contains("Forcing disconnect for " + PEER + " on stream " + STREAM));
        assertTrue("the path age follows on the continuation line: " + row,
                   row.split("\n")[1].startsWith("* Path stall: "));
    }

    /**
     * <p>A re-anchored path ages from the re-anchor, not from the packet, and the
     * two ages differ: the shorter one is what the decision measured, so both are
     * printed - on the continuation line with the path age, never wrapped inside a
     * value. There is still a second line when the ages match, because the path age
     * moved off the finding line to keep that line inside the log page once the
     * stream IDs joined it.
     */
    @Test
    public void forcingRowSplitsTheAgesOnlyWhenTheyDiffer() {
        String[] same = Connection.stallForcingRow(PEER, 120_000L, 120_000L, STREAM).split("\n");
        assertEquals(2, same.length);
        assertFalse("one age earns no second segment", same[1].contains("Packet unacked for"));
        String[] lines = Connection.stallForcingRow(PEER, 120_000L, 45_000L, STREAM).split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].startsWith("* Path stall: "));
        assertTrue(lines[1].contains(" * Packet unacked for: "));
    }

    /**
     * <p>A peer that answered nothing for the whole inactivity window is reported
     * once, by the disconnect row, which names the peer and maps the cause to words.
     * The backstop used to write a row of its own beside it, repeating both and
     * adding only the window - a configured constant, printed as {@code (5m)} on
     * every occurrence. Measured on 2026-12-16: 9,034 rows standing in for 68,207
     * events, on top of the 527 rows for 115,710 events the disconnect row itself
     * wrote for the same closes.
     */
    @Test
    public void aSilentPeerIsReportedByTheDisconnectRowAlone() {
        String row = silentDisconnectRow(true);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertEquals("Hard disconnect from " + PEER +
                     " -> Peer silent for the full inactivity window", row);
        assertTrue("line runs " + (row + TALLY).length() + " chars: " + row + TALLY,
                   (row + TALLY).length() <= MAX_LINE);
    }

    /**
     * <p>No rendered line runs past the log page. The suppressor's worst-case tally is
     * not appended here: it is the caller's throttle that adds it, and the core log
     * tests pin that a row already at the column is re-wrapped at a segment boundary
     * when the tally will not fit, rather than pushed over.
     */
    @Test
    public void everyRowFitsTheLogPage() {
        String[] rows = {
            Connection.stallHeldRow(PEER, 3_600_000L, 3_600_000L, 12345, 0, 3_600_000L, STREAM),
            Connection.stallForcingRow(PEER, 3_600_000L, 61_000L, STREAM),
            Connection.stallExhaustedLine(LABEL, 3_600_000L, 6, 12345),
            silentDisconnectRow(true),
        };
        for (String row : rows) {
            String[] lines = row.split("\n");
            for (String line : lines) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>The held row keeps its measurements apart: the age of the path, the age of the
     * hole, the silence that made holding the right call, and how many times the head
     * packet has gone out. The receipt goes beside the path age, because the pair a
     * reader compares is what this path has seen and what the peer has answered - and
     * with the short labels all five fit one segment line, so the row is the finding
     * and one line of numbers even when every age differs.
     */
    @Test
    public void heldRowKeepsTheFourMeasurementsApart() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 45_000L, 30, 0, 600_000L, STREAM);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the numbers on one line: " + row, 2, lines.length);
        assertTrue(lines[1], lines[1].startsWith("* Stream: " + STREAM + " * "));
        assertTrue(lines[1], lines[1].contains("Path stall: 92s"));
        assertTrue(lines[1], lines[1].contains("Last received: 45s"));
        assertTrue(lines[1], lines[1].contains("Progress: 10m"));
        assertTrue(lines[1], lines[1].contains("Resends: 30"));
    }

    /**
     * <p>The row a live router actually wrote, with the stream ID and the three ages it
     * carried. Its five segments render at exactly the house column, so a budget four columns
     * short of it put the last two of them on a third line 31 characters long - 19 of the 58
     * held rows in a 44-minute window paid that line for nothing.
     */
    @Test
    public void theMeasuredFiveSegmentRowHoldsTwoLines() {
        String row = Connection.stallHeldRow("[w7rqnwkn]", 90_300L, 77_600L, 33, 0, 79_500L,
                                             "V-ZXWA/gEXDWw");
        String[] lines = row.split("\n");
        assertEquals("the finding, then all five numbers on one line: " + row, 2, lines.length);
        assertTrue("the segments need the whole column: " + lines[1], lines[1].length() > 96);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue(lines[1], lines[1].contains("Progress"));
        assertTrue(lines[1], lines[1].contains("Resends: 33"));
    }

    /**
     * <p>No segment sits alone on a line. A live router printed the resend count on a
     * 13-character line under a 72-character one, because the fourth segment missed
     * the packing budget by two characters - and a number alone under three others
     * reads as a different kind of measurement, when it is the fourth of four.
     */
    @Test
    public void heldRowNeverLeavesASegmentAlone() {
        // progress age == path age, so that segment is dropped and four remain
        String row = Connection.stallHeldRow(PEER, 125_000L, 180_000L, 43, 0, 125_000L, STREAM);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the numbers: " + row, 2, lines.length);
        for (int i = 1; i < lines.length; i++) {
            String[] segs = lines[i].split(" \\* ");
            assertTrue("line " + i + " holds one segment alone: " + lines[i], segs.length >= 2);
        }
        assertTrue(lines[1], lines[1].contains("Resends: 43"));
    }

    /**
     * <p>The packer itself, over every segment count the rows produce: no line past
     * the budget, no empty line, every segment surviving the packing, and no trailing
     * line holding one segment while the line above it could still hand one over.
     */
    @Test
    public void packSegmentsStaysInsideTheBudgetWithoutAnOrphan() {
        for (int n = 1; n <= 6; n++) {
            List<String> segs = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                // widths that miss the budget by one, two and three characters, the
                // cases that produced the orphan on the live router
                segs.add("Measurement " + i + ": " + digits(18 + 3 * i));
            }
            List<String> lines = Connection.packSegments(segs, STALL_BUDGET);
            assertFalse("no lines for " + n + " segments", lines.isEmpty());
            int packed = 0;
            for (String line : lines) {
                assertTrue(n + " segments, line runs " + line.length() + ": " + line,
                           line.length() <= STALL_BUDGET);
                assertTrue("line with no segments", line.length() > 0);
                packed += line.split(" \\* ").length;
            }
            assertEquals("every segment survives the packing of " + n, n, packed);
            if (lines.size() > 1) {
                int above = lines.size() - 2;
                assertNothingLeftToDonate(lines.get(above), lines.get(above + 1));
            }
        }
    }

    /**
     * <p>A short trailing line is only acceptable when the line above it cannot donate
     * a segment to it without going past the budget itself - the rebalance the packer
     * does when a move fits, and the reason the measured row came out three-and-one.
     *
     * @param prev the line above
     * @param last the trailing line
     */
    private static void assertNothingLeftToDonate(String prev, String last) {
        String[] lastSegs = last.split(" \\* ");
        String[] prevSegs = prev.split(" \\* ");
        if (lastSegs.length != 1 || prevSegs.length < 2) {
            return;
        }
        String donor = prevSegs[prevSegs.length - 1];
        int joined = 2 + donor.length() + 3 + lastSegs[0].length();
        assertTrue("the line above could still donate: " + prev + " / " + last,
                   joined > STALL_BUDGET);
    }

    /**
     * <p>A run of digits of the requested width, to build segments of an exact length.
     *
     * @param len how many characters
     * @return that many {@code '9'} characters
     */
    private static String digits(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append('9');
        }
        return sb.toString();
    }

    /**
     * <p>The path age and the progress age answer different questions, and only the
     * second one can show a grind: a stream that rotates its outbound tunnel every
     * stall window reports a fresh path age forever. Measured on a live router, one
     * loopback transfer ran 10 minutes at 485 bytes a second with the head packet
     * retransmitted 120 times, and no row said the stream had never advanced.
     */
    @Test
    public void heldRowShowsTheGrindThePathAgeHides() {
        String row = Connection.stallHeldRow(PEER, 30_000L, 2_000L, 120, 0, 600_000L, STREAM);
        assertTrue(row, row.contains("Path stall: 30s"));
        assertTrue(row, row.contains("Progress: 10m"));
    }

    /**
     * <p>A stream that has never had a byte acknowledged has no progress age to print,
     * and a negative age would read as a clock error rather than as nothing acked.
     */
    @Test
    public void heldRowSaysNeverWhenNothingWasAcked() {
        String row = Connection.stallHeldRow(PEER, 30_000L, 2_000L, 12, 0, -1L, STREAM);
        assertTrue(row, row.contains("Progress: never"));
        assertFalse(row, row.contains("-1"));
    }

    /**
     * <p>The exhaustion row is the one the application's patience is measured against,
     * so it carries the three numbers that make the wait decidable: how many outbound
     * tunnels the episode spent, how long the stream has gone without progress, and how
     * many resends it took to learn that. Until now the fact existed only as two rate
     * stats that never appear beside each other, and the stream's own deadline expired
     * first.
     */
    @Test
    public void exhaustedRowNamesTheAllowanceItSpent() {
        String row = Connection.stallExhaustedLine(LABEL, 92_000L, 6, 30);
        String first = row.split("\n")[0];
        assertTrue("the connection is on the first line: " + first, first.startsWith(LABEL));
        assertTrue("the outcome follows the arrow: " + first,
                   first.contains("-> Rotation allowance spent"));
        assertTrue(row.contains("Rotations: 6"));
        assertTrue(row.contains("Age: 92s"));
        assertTrue(row.contains("Retransmits: 30"));
        assertEquals("one line for the finding, one for the numbers", 2, row.split("\n").length);
    }

    /**
     * <p>The exhaustion row must not read as one more rotation. The rotation row is
     * level-triggered and repeats while the episode runs, so a row that repeated its
     * wording would make a reader count a tunnel that was never asked for - the whole
     * point of the exhaustion row is that the count has stopped.
     */
    @Test
    public void exhaustedRowDoesNotReadAsAnotherRotation() {
        String spent = Connection.stallExhaustedLine(LABEL, 92_000L, 6, 30);
        String rotating = Connection.stallRotationLine(LABEL, 92_000L, 30);
        assertFalse("the allowance row names an end, not another attempt: " + spent,
                    spent.contains("Rotating the outbound tunnel"));
        assertTrue(rotating.contains("Rotating the outbound tunnel"));
    }

    /**
     * <p>The hold-spent row is the close the bound produces: the peer never went
     * silent, so it has to read differently from the dead-session forcing row, and
     * the hold length is the number that says how long the wait for a path change
     * ran.
     */
    @Test
    public void holdSpentRowNamesTheHoldItRanOut() {
        String row = Connection.stallHoldSpentRow(PEER, 181_000L, 181_000L, 91_000L, STREAM);
        String first = row.split("\n")[0];
        assertTrue("the destination is on the first line: " + first, first.contains(PEER));
        assertTrue("the stream is named beside the destination: " + first,
                   first.contains(" on stream " + STREAM));
        assertTrue("the outcome follows the arrow: " + first,
                   first.startsWith("Oldest unacked packet stalled -> Forcing disconnect for "));
        assertTrue(row.contains("Path stall: 3m"));
        assertTrue(row.contains("Held for a live peer: 91s"));
        assertFalse("one age needs no second segment: " + row,
                    row.contains("Packet unacked for"));
    }

    /**
     * <p>The hold-spent row is a different finding from the forcing row - a live
     * session on a destination that will not take our data, not a dead one - so it
     * carries the hold beside the path age, and both ages when the path was
     * re-anchored.
     */
    @Test
    public void holdSpentRowSplitsTheAgesOnlyWhenTheyDiffer() {
        String[] lines = Connection.stallHoldSpentRow(PEER, 181_000L, 240_000L,
                                                      91_000L, STREAM).split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].startsWith("* Path stall: "));
        assertTrue(lines[1].contains(" * Held for a live peer: "));
        assertTrue(lines[1].contains(" * Packet unacked for: 4m"));
    }

    /** <p>No hold-spent row runs past the log page, tally included. */
    @Test
    public void holdSpentRowFitsTheLogPage() {
        String[] lines = (Connection.stallHoldSpentRow(PEER, 3_600_000L, 61_000L,
                                                       3_600_000L, STREAM) + TALLY).split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The one row a peer-silent close writes - the disconnect row, with the cause
     * mapped to words the way the caller maps it.
     *
     * @param removeFromConMgr true if the connection manager drops this connection,
     *                         which every caller except {@code ConnectionManager} does
     * @return the row {@link Connection#hardDisconnectLine} builds for
     *         {@link Connection#ERR_PEER_SILENT}
     */
    private static String silentDisconnectRow(boolean removeFromConMgr) {
        String cause = Connection.hardDisconnectCause(null, Connection.ERR_PEER_SILENT);
        return Connection.hardDisconnectLine(PEER, cause, removeFromConMgr);
    }

    /**
     * <p>The rare form - the one caller that keeps the connection - states that it
     * kept it, and that clause is a phrase that cannot be split or dropped. It is
     * pinned here at its measured length so a longer cause string is caught, rather
     * than pretending the row fits the page: 115 characters, 128 with the tally.
     */
    @Test
    public void theManagerClauseStaysOneLineAndItsLengthIsKnown() {
        String row = silentDisconnectRow(false);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertTrue(row, row.endsWith(" * Not removed from Connection Manager"));
        assertEquals(115, row.length());
    }

    /**
     * <p>A row taken from the middle of a path's report ladder says how many stalls
     * to that destination it stands for. Measured over 11h28m on a live router,
     * 36,911 of these rows named 36,911 streams and about 90 destinations - one
     * destination stalled a stream every hundred seconds or so for hours - so the
     * ladder now writes a handful per destination, and a reader who sees one row with
     * no count beside it would conclude the path stalled once.
     */
    @Test
    public void heldRowSaysHowManyStallsItStandsFor() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 92_000L, 30, 39, 92_000L, STREAM);
        assertTrue(row, row.contains("Earlier stalls not shown: 39"));
    }

    /**
     * <p>The first stall to a path writes no count: there is nothing behind it, and a
     * row that reported "0 not shown" would read as a measurement of something.
     */
    @Test
    public void heldRowWritesNoCountForTheFirstStall() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 92_000L, 30, 0, 92_000L, STREAM);
        assertFalse(row, row.contains("not shown"));
    }

    /**
     * <p>The count is one segment more on a row that already carries four to five, so
     * the worst case - every age differing and a five-digit count - still has to fit
     * the log page, and no segment may be left alone on a line by the packing.
     */
    @Test
    public void heldRowFitsThePageWithItsCount() {
        String row = Connection.stallHeldRow(PEER, 3_600_000L, 45_000L, 12345, 99_999,
                                             600_000L, STREAM);
        String[] lines = row.split("\n");
        for (int i = 0; i < lines.length; i++) {
            assertTrue("line " + i + " runs " + lines[i].length() + ": " + lines[i],
                       lines[i].length() <= MAX_LINE);
            if (i > 0) {
                assertTrue("line " + i + " holds one segment alone: " + lines[i],
                           lines[i].split(" \\* ").length >= 2);
            }
        }
    }
}
