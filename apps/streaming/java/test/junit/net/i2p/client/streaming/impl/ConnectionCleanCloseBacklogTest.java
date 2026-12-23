package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The row and the counter for a clean close that ends a transfer with data still
 * unacknowledged.
 *
 * <p>A clean close is the ordinary end of a two-CLOSE handshake - 3,017 of them in one
 * 62-minute window on a router doing short proxied fetches - and it is logged at debug,
 * which is not a level this router runs streaming at. So when a fetch ends early because
 * the application gave up on a stream the router was still carrying, the router records
 * nothing at all: the 151.3 MB fetch that reached 106.7 MB and then read-timed-out left
 * no close row behind it, and the difference between "the peer stopped answering" and
 * "the caller stopped reading" could not be measured.
 *
 * <p>These pin which closes count as truncated
 * ({@link Connection#cleanCloseEndsWithBacklog(boolean, int)}) and what the row says
 * about them - how much was outstanding, how much was sent, whether the peer had gone
 * silent, and whether a path rotation was in flight
 * ({@link Connection#cleanCloseBacklogLine(String, int, long, long, boolean)}).
 *
 * @since 0.9.72+
 */
public class ConnectionCleanCloseBacklogTest {

    /** <p>A connection label in the house form, with both hashes bracketed. */
    private static final String LABEL = "From: [nro2cwb7] * To: [o2zmiob6]";

    /** <p>Packets sent and unacked at the close - the fetch's last pass. */
    private static final int OUTSTANDING = 412;

    /** <p>Lifetime bytes sent, a little over 100 MB. */
    private static final long BYTES_SENT = 106_700_000L;

    /** <p>How long the peer had been silent at the close. */
    private static final long PEER_SILENT_MS = 34_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the row is built from.
     */
    public ConnectionCleanCloseBacklogTest() {}

    // ---------- which closes are a finding ----------

    /**
     * <p>An established stream with packets outstanding is a truncated transfer. This
     * is the only combination that is one: a stream that was never established has no
     * transfer to truncate, and an established stream with nothing outstanding ended
     * with everything acknowledged.
     */
    @Test
    public void testOnlyEstablishedWithBacklogCounts() {
        assertTrue(Connection.cleanCloseEndsWithBacklog(true, OUTSTANDING));
        assertFalse("never established", Connection.cleanCloseEndsWithBacklog(false, OUTSTANDING));
        assertFalse("everything acknowledged", Connection.cleanCloseEndsWithBacklog(true, 0));
        assertFalse("no window to read", Connection.cleanCloseEndsWithBacklog(true, -1));
        assertFalse("nothing established and nothing outstanding",
                    Connection.cleanCloseEndsWithBacklog(false, 0));
    }

    /**
     * <p>One packet outstanding is still a truncated transfer. The guard is
     * {@code > 0}, not a threshold, so a close that lost the last packet of an entity
     * is reported - which is the case an application sees as a short body.
     */
    @Test
    public void testOnePacketOutstandingCounts() {
        assertTrue(Connection.cleanCloseEndsWithBacklog(true, 1));
    }

    // ---------- the row ----------

    /**
     * <p>All four values are on the row. The outstanding count and the bytes sent say
     * how much of the entity was served; the peer silence and the stall flag say whether
     * the path was failing or the caller stopped reading, and those two are the whole
     * reason the row exists.
     */
    @Test
    public void testRowCarriesAllFourValues() {
        String row = Connection.cleanCloseBacklogLine(LABEL, OUTSTANDING, BYTES_SENT,
                                                      PEER_SILENT_MS, true);
        assertTrue(row, row.contains("Outstanding: " + OUTSTANDING + " packets"));
        assertTrue(row, row.contains("Sent: "));
        assertTrue(row, row.contains("Peer silent: "));
        assertTrue(row, row.contains("Retransmit stall: open"));
    }

    /**
     * <p>The stall flag is words, not a boolean. A reader at 3am cannot tell what
     * {@code true} means, and the other branch has to say what it is rather than stay
     * silent about a state the reader cannot distinguish.
     */
    @Test
    public void testStallFlagIsWordsNotABoolean() {
        String open = Connection.cleanCloseBacklogLine(LABEL, 1, 1024L, 0L, true);
        String closed = Connection.cleanCloseBacklogLine(LABEL, 1, 1024L, 0L, false);
        assertTrue(open, open.contains("Retransmit stall: open"));
        assertTrue(closed, closed.contains("Retransmit stall: none"));
        assertFalse(open, open.contains("true"));
        assertFalse(closed, closed.contains("false"));
    }

    /**
     * <p>The size and the duration come from the house formatters, so they carry their
     * own units - a bare {@code Sent: 106700000} asks the reader to do the division, and
     * a bare {@code Peer silent: 34000} asks them to guess the unit.
     */
    @Test
    public void testMeasuredValuesCarryUnits() {
        String row = Connection.cleanCloseBacklogLine(LABEL, OUTSTANDING, BYTES_SENT,
                                                      PEER_SILENT_MS, false);
        String sent = segment(row, "Sent: ");
        assertTrue("no unit on the size: " + sent, !sent.chars().allMatch(Character::isDigit));
        String silent = segment(row, "Peer silent: ");
        assertTrue("no unit on the duration: " + silent,
                   !silent.chars().allMatch(Character::isDigit));
        assertTrue("the packet count has to stay a plain count: " + row,
                   row.contains("Outstanding: " + OUTSTANDING + " packets"));
    }

    /**
     * <p>The house spine: the label, one arrow, then the finding; the values are a
     * breakdown of that finding on a continuation line. No dangling arrow, no second
     * arrow, and no {@code key=value} anywhere.
     */
    @Test
    public void testRowFollowsTheArrowSpine() {
        String row = Connection.cleanCloseBacklogLine(LABEL, OUTSTANDING, BYTES_SENT,
                                                      PEER_SILENT_MS, true);
        assertEquals("one arrow per row", row.indexOf("->"), row.lastIndexOf("->"));
        assertTrue("the arrow has to point at words on the same line",
                   row.indexOf("-> ") < row.indexOf("\n"));
        assertFalse("no key=value: " + row, row.contains("="));
        assertTrue("the label leads", row.startsWith(LABEL));
    }

    /**
     * <p>Every continuation segment is a {@code key: value} pair at the same level, with
     * a distinct prose-form key. A repeated key makes the tally unreadable, and a code
     * identifier as a key is not prose.
     */
    @Test
    public void testContinuationUsesHouseKeyStyle() {
        String row = Connection.cleanCloseBacklogLine(LABEL, OUTSTANDING, BYTES_SENT,
                                                      PEER_SILENT_MS, true);
        String[] lines = row.split("\n");
        assertEquals("the values are one continuation line", 2, lines.length);
        String[] segments = lines[1].split(" \\* ");
        assertEquals("four segments", 4, segments.length);
        for (String segment : segments) {
            assertTrue("segment without a key: " + segment, segment.contains(": "));
            String key = segment.split(":")[0];
            assertEquals("key not in prose form: " + key, key,
                         key.substring(0, 1).toUpperCase() + key.substring(1));
            assertTrue("key is a code identifier: " + key, !key.contains("_"));
        }
    }

    /**
     * <p>Neither emitted line runs past the log-line limit, at either end of the value
     * ranges - a close with one packet and a close with a hundred megabytes both have to
     * render inside the limit.
     */
    @Test
    public void testRowFitsTheLogLineLimit() {
        long[][] cases = {{1, 0L, 0L}, {OUTSTANDING, BYTES_SENT, PEER_SILENT_MS},
                          {999_999, 999_999_999_999L, 999_999_999L}};
        for (long[] c : cases) {
            String row = Connection.cleanCloseBacklogLine(LABEL, (int) c[0], c[1], c[2], true);
            for (String line : row.split("\n")) {
                assertTrue("over 100 (" + line.length() + "): " + line, line.length() <= 100);
            }
        }
    }

    /**
     * <p>The counter shares the streaming prefix and its name says what it counts, not a
     * duration - the tree has already been misled once by a stat whose name read as a
     * unit, when the console exporter read "Timeout" in a counter name as seconds and
     * served event counts on a time axis.
     */
    @Test
    public void testStatNameCountsStreamsAndNotTime() {
        assertTrue(Connection.STAT_CLEAN_CLOSE_BACKLOG.startsWith("stream.con."));
        String name = Connection.STAT_CLEAN_CLOSE_BACKLOG.toLowerCase();
        for (String unit : new String[] {"time", "ms", "second", "timeout", "duration"}) {
            assertFalse("the name reads as a unit: " + unit, name.contains(unit));
        }
    }

    /**
     * <p>The value of the named segment, up to the next separator or the end of the
     * line.
     *
     * @param row the rendered row
     * @param key the segment's key, with its trailing space
     * @return the text after the key
     */
    private static String segment(String row, String key) {
        int at = row.indexOf(key);
        assertTrue("no " + key + " segment: " + row, at >= 0);
        int end = row.indexOf(" * ", at);
        return end < 0 ? row.substring(at + key.length())
                       : row.substring(at + key.length(), end);
    }
}
