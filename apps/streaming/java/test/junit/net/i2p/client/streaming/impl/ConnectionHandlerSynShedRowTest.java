package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a SYN the inbound rate guard shed.
 *
 * <p>The cap is per hosted destination, but the row named neither the destination it
 * protects nor the peer it shed: 961 sheds in one boot window read as
 * "some listener is being flooded", with no way to tell which site was under it or
 * which peer was doing it, and therefore nothing a reader could act on.
 *
 * <p>These pin that both identities are on the row, in the bracketed forms the console
 * linkifier resolves, and that the row still degrades to something readable when a SYN
 * arrives with no identity at all.
 *
 * @since 0.9.72+
 */
public class ConnectionHandlerSynShedRowTest {

    /** <p>A hosted destination tag, the 8-character base32 form. */
    private static final String HOSTED = "qiii4iqr";

    /** <p>A peer tag, the same form. */
    private static final String PEER = "4i57coem";

    /** <p>The cap in force, as the Tuner left it. */
    private static final int CAP = 550;

    /** <p>The window the cap counts over. */
    private static final long WINDOW_MS = 10 * 1000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the row is built from.
     */
    public ConnectionHandlerSynShedRowTest() {}

    /**
     * <p>Both identities are on the row. Without the hosted destination the reader
     * cannot tell which of the router's listeners is under flood; without the peer
     * they cannot tell who to look at.
     */
    @Test
    public void testRowNamesTheListenerAndThePeer() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, CAP, WINDOW_MS);
        assertTrue(row, row.contains("[" + HOSTED + ']'));
        assertTrue(row, row.contains("[" + PEER + ']'));
    }

    /**
     * <p>Both hashes are bracketed. The console linkifier only resolves the bracketed
     * forms, and a destination left bare is dead text - while an unbracketed 8-character
     * base32 string beside other text is not parsed at all.
     */
    @Test
    public void testHashesAreBracketed() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, CAP, WINDOW_MS);
        for (String tag : new String[] {HOSTED, PEER}) {
            assertTrue("not bracketed: " + tag, row.contains('[' + tag + ']'));
            assertFalse("bare hash in the row: " + tag,
                        row.replace("[" + tag + "]", "").contains(tag));
        }
    }

    /**
     * <p>The house spine: one arrow, pointing at words on the same line it sits on.
     * The values are a breakdown of that finding, so they follow it.
     */
    @Test
    public void testRowFollowsTheArrowSpine() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, CAP, WINDOW_MS);
        assertEquals("one arrow per row", row.indexOf("->"), row.lastIndexOf("->"));
        int arrow = row.indexOf("-> ");
        int newline = row.indexOf('\n');
        assertTrue("the arrow has to point at words on the same line: " + row,
                   arrow >= 0 && arrow < newline);
        assertFalse("no dangling arrow: " + row, row.contains("->\n"));
    }

    /**
     * <p>The cap and the window are the two values that make the finding actionable,
     * and the window carries its unit from the house formatter - a bare
     * {@code Window: 10000} asks the reader to do the division and guess the unit.
     */
    @Test
    public void testCapAndWindowAreStated() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, CAP, WINDOW_MS);
        assertTrue(row, row.contains("Allowed: " + CAP + " per "));
        String window = row.substring(row.indexOf("per ") + 4);
        assertTrue("no unit on the window: " + window,
                   !window.trim().chars().allMatch(Character::isDigit));
        assertFalse("no key=value: " + row, row.contains("="));
    }

    /**
     * <p>A SYN with no identity is the common flood case, and the row has to stay
     * readable for it - no empty brackets, no trailing separator, and the finding
     * still complete.
     */
    @Test
    public void testRowDegradesWithoutIdentities() {
        String row = ConnectionHandler.inboundSynShedLine(null, null, CAP, WINDOW_MS);
        assertFalse("empty brackets: " + row, row.contains("[]"));
        assertFalse("trailing separator: " + row, row.trim().endsWith("*"));
        assertTrue(row, row.contains("Inbound SYN rate over the cap -> Reset sent"));
        assertTrue(row, row.contains("Allowed: " + CAP));
    }

    /**
     * <p>A peer with no identity, and a listener with one, is the other half: the
     * destination still has to be named, because that is the half a reader can act on.
     */
    @Test
    public void testRowKeepsTheListenerWhenThePeerIsUnknown() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, null, CAP, WINDOW_MS);
        assertTrue(row, row.contains("[" + HOSTED + ']'));
        assertFalse("no From segment without a peer: " + row, row.contains("From"));
    }

    /**
     * <p>Neither emitted line runs past the log-line limit, including the widest cap
     * and the longest window the guard can be set to - the throttler appends a
     * {@code (1/N shown)} tally to the first line, so the row has to leave room for it.
     */
    @Test
    public void testRowFitsTheLogLineLimit() {
        long[][] cases = {{1L, 1000L}, {CAP, WINDOW_MS}, {Integer.MAX_VALUE, 3_600_000L}};
        for (long[] c : cases) {
            String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, (int) c[0], c[1]);
            String[] lines = row.split("\n");
            assertEquals("one continuation line", 2, lines.length);
            for (String line : lines) {
                assertTrue("over 100 (" + line.length() + "): " + line, line.length() <= 100);
            }
        }
    }

    /**
     * <p>Every continuation segment is a {@code key: value} pair at the same level,
     * with a prose-form key, and the hashes sit in brackets rather than squatting on a
     * key of their own.
     */
    @Test
    public void testContinuationUsesHouseKeyStyle() {
        String row = ConnectionHandler.inboundSynShedLine(HOSTED, PEER, CAP, WINDOW_MS);
        String[] segments = row.split("\n")[1].split(" \\* ");
        assertEquals("two segments", 2, segments.length);
        for (String segment : segments) {
            String key = segment.split(":")[0];
            assertTrue("segment without a key: " + segment, segment.contains(": "));
            assertEquals("key not in prose form: " + key, key,
                         key.substring(0, 1).toUpperCase() + key.substring(1));
            assertTrue("key is a code identifier: " + key, !key.contains("_"));
        }
    }
}
