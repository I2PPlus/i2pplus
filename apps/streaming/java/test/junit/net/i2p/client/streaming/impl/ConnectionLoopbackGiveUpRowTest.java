package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row that says which leg of a loopback handshake died.
 *
 * <p>A loopback handshake - this router's proxy fetching from a site this router hosts
 * - runs through four of its own pools in series, and when it fails the log says
 * {@code SYN not acknowledged} about both ends, so the two legs are indistinguishable.
 * Measured on a live router on 2026-12-23: 64 SYNs reached a hosted destination while
 * 40 client connects gave up waiting for the SYN-ACK to come back. The failure was on
 * the return path, and that was only knowable by cross-counting two log patterns by
 * hand.
 *
 * <p>These pin that the row names the leg, names the packet that went unanswered in a
 * way that agrees with the leg, and stays inside the log-line limit at both ends of the
 * value ranges.
 *
 * @since 0.9.72+
 */
public class ConnectionLoopbackGiveUpRowTest {

    /** <p>A connection label in the house form, both hashes bracketed. */
    private static final String LABEL = "From: [a62uxinc] * To: [nro2cwb7]";

    /** <p>The hard sends the give-up budget allows. */
    private static final int SENDS = 8;

    /** <p>How long the packet sat unacknowledged. */
    private static final long AGE_MS = 15_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the row is built from.
     */
    public ConnectionLoopbackGiveUpRowTest() {}

    /**
     * <p>The two legs are named in words a reader can act on, and they differ: "our
     * SYN was not answered" and "our SYN-ACK was not answered" describe different
     * tunnels, and the same sentence for both is what made this unmeasurable.
     */
    @Test
    public void testBothLegsAreNamedAndDiffer() {
        String outbound = Connection.loopbackGiveUpLine(LABEL, false, SENDS, AGE_MS);
        String inbound = Connection.loopbackGiveUpLine(LABEL, true, SENDS, AGE_MS);
        assertTrue(outbound, outbound.contains("died on the outbound path"));
        assertTrue(inbound, inbound.contains("died on the return path"));
        assertFalse("the two rows must not be the same", outbound.equals(inbound));
    }

    /**
     * <p>The packet named has to agree with the leg. On a connection we opened the
     * unanswered packet is our SYN; on one the peer opened it is our SYN-ACK. A row
     * that names the wrong packet sends a reader to the wrong end of the handshake -
     * the tree has already been misled once by logging a server connection as a failed
     * outbound connect.
     */
    @Test
    public void testTheUnansweredPacketAgreesWithTheLeg() {
        String outbound = Connection.loopbackGiveUpLine(LABEL, false, SENDS, AGE_MS);
        String inbound = Connection.loopbackGiveUpLine(LABEL, true, SENDS, AGE_MS);
        assertTrue(outbound, outbound.contains("Unanswered: SYN "));
        assertFalse("no SYN-ACK on the outbound leg: " + outbound, outbound.contains("SYN-ACK"));
        assertTrue(inbound, inbound.contains("Unanswered: SYN-ACK"));
    }

    /**
     * <p>The house spine: the label leads, one arrow points at the finding, and the
     * three values are a breakdown of it on a continuation line.
     */
    @Test
    public void testRowFollowsTheArrowSpine() {
        String row = Connection.loopbackGiveUpLine(LABEL, true, SENDS, AGE_MS);
        String[] lines = row.split("\n");
        assertEquals("one continuation line", 2, lines.length);
        assertTrue("the label leads", lines[0].startsWith(LABEL));
        assertEquals("one arrow per row", row.indexOf("->"), row.lastIndexOf("->"));
        assertTrue("the arrow has to point at words on the same line",
                   lines[0].indexOf("-> ") > 0);
        assertFalse("no dangling arrow: " + row, row.contains("->\n"));
        assertFalse("no key=value: " + row, row.contains("="));
    }

    /**
     * <p>Every continuation segment is a {@code key: value} pair at the same level,
     * with a prose-form key, and the age carries its unit from the house formatter -
     * a bare {@code Age: 15000} asks the reader to guess it.
     */
    @Test
    public void testContinuationUsesHouseKeyStyle() {
        String row = Connection.loopbackGiveUpLine(LABEL, true, SENDS, AGE_MS);
        String[] segments = row.split("\n")[1].split(" \\* ");
        assertEquals("three segments", 3, segments.length);
        for (String segment : segments) {
            String key = segment.split(":")[0];
            assertTrue("segment without a key: " + segment, segment.contains(": "));
            assertEquals("key not in prose form: " + key, key,
                         key.substring(0, 1).toUpperCase() + key.substring(1));
            assertTrue("key is a code identifier: " + key, !key.contains("_"));
        }
        String age = segments[2];
        assertTrue("no unit on the age: " + age,
                   !age.substring(age.indexOf(": ") + 2).chars().allMatch(Character::isDigit));
        assertTrue("the send count stays a plain count: " + row,
                   row.contains("Sends: " + SENDS));
    }

    /**
     * <p>Neither emitted line runs past the log-line limit, at either end of the value
     * ranges - a give-up after one send and a give-up after the whole budget both have
     * to render inside it.
     */
    @Test
    public void testRowFitsTheLogLineLimit() {
        long[][] cases = {{1, 1L}, {SENDS, AGE_MS}, {999, 999_999_999L}};
        for (long[] c : cases) {
            for (boolean inbound : new boolean[] {true, false}) {
                String row = Connection.loopbackGiveUpLine(LABEL, inbound, (int) c[0], c[1]);
                for (String line : row.split("\n")) {
                    assertTrue("over 100 (" + line.length() + "): " + line, line.length() <= 100);
                }
            }
        }
    }
}
