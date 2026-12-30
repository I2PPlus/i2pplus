package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The close that cuts a transfer short with data still unacknowledged, on the
 * RESET exit.
 *
 * <p>A clean close of an established stream already reported its backlog, but a
 * transfer that stops mid-body does not close cleanly - it is cut short by a hard
 * disconnect - so the clean-close row never described the fetches that actually
 * failed. Measured on a live router on 2026-12-23: a 151 MB fetch delivered 21.8 MB,
 * died on a read timeout, and {@code stream.con.closedWithBacklog} stayed at 0.
 *
 * <p>These pin that the second exit reports the same four values under the same
 * guard, that its row keeps the house shape, and that the two stat names read as the
 * two halves of one measurement rather than as unrelated counters.
 *
 * @since 0.9.72+
 */
public class ConnectionHardCloseBacklogTest {

    /** <p>A peer tag in the house form, both hashes bracketed. */
    private static final String PEER = "[by7luzwh] * To: [nro2cwb7]";

    /** <p>The cause a retransmit-stall give-up records. */
    private static final String CAUSE = "Retransmission limit reached";

    /** <p>Packets sent and unacknowledged at the close. */
    private static final int OUTSTANDING = 12;

    /** <p>What the stream had delivered before it was cut short. */
    private static final long BYTES_SENT = 21_800_000L;

    /** <p>How long the peer had been silent. */
    private static final long PEER_SILENT_MS = 3_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the row is built from.
     */
    public ConnectionHardCloseBacklogTest() {}

    /**
     * <p>Both close exits share one guard, so the two counts describe the same
     * condition and can be added. Two guards would let one path drift - and the clean
     * path already had a guard that the failing path did not use at all.
     */
    @Test
    public void testBothExitsShareOneGuard() {
        assertTrue(Connection.closeEndsWithBacklog(true, OUTSTANDING));
        assertFalse("never established", Connection.closeEndsWithBacklog(false, OUTSTANDING));
        assertFalse("everything acknowledged", Connection.closeEndsWithBacklog(true, 0));
        assertFalse("no window to read", Connection.closeEndsWithBacklog(true, -1));
    }

    /**
     * <p>The two stat names are the same measurement read from the two exits, so they
     * line up in any listing, and neither carries a unit word - the console's
     * Prometheus exporter has already served event counts on a time axis because a
     * counter's name read as a duration.
     */
    @Test
    public void testTheTwoStatNamesPairAndCarryNoUnit() {
        String clean = Connection.STAT_CLEAN_CLOSE_BACKLOG;
        String hard = Connection.STAT_HARD_CLOSE_BACKLOG;
        assertFalse(clean.equals(hard));
        assertTrue(hard, hard.startsWith("stream.con."));
        String stem = "WithBacklog";
        assertTrue("the clean name must carry the shared stem: " + clean, clean.contains(stem));
        assertTrue("the hard name must carry the shared stem: " + hard, hard.contains(stem));
        for (String name : new String[] {clean, hard}) {
            String lower = name.toLowerCase();
            for (String unit : new String[] {"time", "ms", "second", "timeout", "duration"}) {
                assertFalse(name + " reads as a unit: " + unit, lower.contains(unit));
            }
        }
    }

    /**
     * <p>The cause leads on the first line with exactly one arrow pointing at it, and
     * the four values are a breakdown of it on a continuation line. A row that aims
     * the arrow at a value, or dangles it at the end of a line, reports nothing.
     */
    @Test
    public void testRowFollowsTheArrowSpine() {
        String row = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, OUTSTANDING,
                                                         BYTES_SENT, PEER_SILENT_MS, true);
        String[] lines = row.split("\n");
        assertEquals("one continuation line", 2, lines.length);
        assertTrue("the cause leads the first line", lines[0].endsWith(CAUSE));
        assertEquals("one arrow per row", row.indexOf("->"), row.lastIndexOf("->"));
        assertTrue("the arrow points at words on the same line", lines[0].contains("-> " + CAUSE));
        assertFalse("no dangling arrow: " + row, row.contains("->\n"));
        assertFalse("no key=value: " + row, row.contains("="));
    }

    /**
     * <p>Every continuation segment is a prose-form {@code key: value} pair at the
     * same level, and the two measured values carry their units - a bare
     * {@code Sent: 21800000} asks the reader to guess the scale, and the house
     * formatters supply it.
     */
    @Test
    public void testContinuationUsesHouseKeyStyle() {
        String row = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, OUTSTANDING,
                                                         BYTES_SENT, PEER_SILENT_MS, false);
        String[] segments = row.split("\n")[1].split(" \\* ");
        assertEquals("four segments", 4, segments.length);
        for (String segment : segments) {
            assertTrue("segment without a key: " + segment, segment.contains(": "));
            String key = segment.split(":")[0];
            assertEquals("key not in prose form: " + key, key,
                         key.substring(0, 1).toUpperCase() + key.substring(1));
            assertFalse("key is a code identifier: " + key, key.contains("_"));
        }
        // The two measured values come from the house formatters, so the test pins
        // that they carry a unit at all, not which form the formatter chose.
        for (String key : new String[] {"Sent", "Peer silent"}) {
            String value = segmentValue(row, key);
            assertFalse(key + " segment missing: " + row, value.isEmpty());
            assertFalse(key + " has no unit: " + value, value.chars().allMatch(Character::isDigit));
        }
        assertTrue("the packet count stays a plain count: " + row,
                   row.contains("Outstanding: " + OUTSTANDING + " packets"));
    }

    /**
     * <p>The value half of one {@code key: value} segment from the continuation line.
     *
     * @param row the row to read
     * @param key the segment's key, exactly as written
     * @return the text after {@code "key: "}, empty when no such segment exists
     */
    private static String segmentValue(String row, String key) {
        for (String segment : row.split("\n")[1].split(" \\* ")) {
            if (segment.startsWith(key + ": ")) {
                return segment.substring(key.length() + 2);
            }
        }
        return "";
    }

    /**
     * <p>Whether the router was mid-path-recovery when the give-up fired is the fact
     * that decides between a longer budget and a different path, so the two states
     * must read differently.
     */
    @Test
    public void testTheStallFlagDistinguishesBothStates() {
        String open = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, OUTSTANDING,
                                                          BYTES_SENT, PEER_SILENT_MS, true);
        String none = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, OUTSTANDING,
                                                          BYTES_SENT, PEER_SILENT_MS, false);
        assertTrue(open, open.contains("Retransmit stall: open"));
        assertTrue(none, none.contains("Retransmit stall: none"));
        assertFalse("the two states must not read the same", open.equals(none));
    }

    /**
     * <p>The manager clause is written only for the one caller that kept the
     * connection and owes a {@link Connection#disconnectComplete()} call, and it goes
     * on its own line: the four values already fill the continuation line, and a
     * fifth segment would push it past the log-line limit.
     */
    @Test
    public void testManagerClauseOnlyWhenOwedAndOnItsOwnLine() {
        String dropped = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, OUTSTANDING,
                                                             BYTES_SENT, PEER_SILENT_MS, true);
        String kept = Connection.hardDisconnectBacklogLine(PEER, CAUSE, false, OUTSTANDING,
                                                          BYTES_SENT, PEER_SILENT_MS, true);
        assertFalse("no clause when the manager dropped it: " + dropped,
                    dropped.contains("Connection Manager"));
        assertTrue(kept, kept.contains("Not removed from Connection Manager"));
        assertEquals("the clause gets its own line", 3, kept.split("\n").length);
        assertTrue("the clause must not share the values line",
                   kept.split("\n")[2].contains("Connection Manager"));
    }

    /**
     * <p>No emitted line runs past the log-line limit, at either end of the value
     * ranges and with or without the manager clause - a one-packet backlog and a
     * long cause string both have to render inside it.
     */
    @Test
    public void testRowFitsTheLogLineLimit() {
        int[][] sizes = {{1, 0}, {OUTSTANDING, (int) (BYTES_SENT / 1000)}, {9999, 999}};
        for (int[] s : sizes) {
            for (boolean kept : new boolean[] {true, false}) {
                for (boolean stall : new boolean[] {true, false}) {
                    String row = Connection.hardDisconnectBacklogLine(
                            PEER, "Data received after local close", kept, s[0], s[1],
                            PEER_SILENT_MS, stall);
                    for (String line : row.split("\n")) {
                        assertTrue("over 100 (" + line.length() + "): " + line,
                                   line.length() <= 100);
                    }
                }
            }
        }
    }

    /**
     * <p>A close caused by data that <em>arrived</em> writes no silence segment.
     * The peer was not silent - it had just answered - and 16 rows in 11h28m on a
     * live router put {@code Peer silent: 0ms} beside {@code Data received after
     * local close}, where a reader could not tell a quiet peer from one that
     * answered the moment we hung up.
     */
    @Test
    public void testAReceiptCauseWritesNoSilenceSegment() {
        String receipt = "Data received after local close";
        long silent = Connection.peerSilenceMs(receipt, 10_000L, 9_990L);
        String row = Connection.hardDisconnectBacklogLine(PEER, receipt, true, OUTSTANDING,
                                                          BYTES_SENT, silent, false);
        assertFalse(row, row.contains("Peer silent"));
        assertTrue(row, row.contains("Outstanding: 12 packets"));
        assertTrue(row, row.contains("Retransmit stall: none"));
    }

    /**
     * <p>A count of one carries its singular unit. Every one of the 183 hard-disconnect
     * rows a live router wrote in 240 minutes had exactly one packet outstanding, so
     * {@code Outstanding: 1 packets} was the only form anyone ever read.
     */
    @Test
    public void testOneOutstandingPacketIsSingular() {
        String row = Connection.hardDisconnectBacklogLine(PEER, CAUSE, true, 1, BYTES_SENT,
                                                          PEER_SILENT_MS, false);
        assertTrue(row, row.contains("Outstanding: 1 packet"));
        assertFalse("a count of one is not plural: " + row, row.contains("1 packets"));
    }

    /**
     * <p>Every other cause keeps the segment, a zero included: for a send failure
     * the zero is the finding, since the peer is answering fine and our own write
     * is what failed.
     */
    @Test
    public void testEveryOtherCauseKeepsTheSilenceSegment() {
        String cause = "Packet send failed";
        long silent = Connection.peerSilenceMs(cause, 10_000L, 10_000L);
        String row = Connection.hardDisconnectBacklogLine(PEER, cause, true, OUTSTANDING,
                                                          BYTES_SENT, silent, false);
        assertTrue(row, row.contains("Peer silent: 0ms"));
    }

    /**
     * <p>The helper returns -1 for the receipt cause and a non-negative age for
     * every other one - including a stream that never received a packet, which
     * reports its whole life rather than a negative duration.
     */
    @Test
    public void testPeerSilenceIsMeaninglessOnlyForAReceiptCause() {
        String receipt = "Data received after local close";
        assertEquals(-1, Connection.peerSilenceMs(receipt, 10_000L, 9_990L));
        assertEquals(10, Connection.peerSilenceMs("Packet send failed", 10_000L, 9_990L));
        assertEquals(0, Connection.peerSilenceMs("Packet send failed", 10_000L, 10_000L));
        assertEquals(10_000, Connection.peerSilenceMs("Retransmission limit reached",
                                                      10_000L, 0L));
        assertTrue(Connection.peerSilenceMs("Peer silent for the full inactivity window",
                                            10_000L, 5_000L) >= 0);
    }
}
