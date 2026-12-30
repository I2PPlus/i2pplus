package net.i2p.i2ptunnel.irc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.Log;

/**
 * <p>The one row an IRC client session writes when it ends, and the rule that only
 * the first filter to notice the break writes it.
 * <p>An IRC session is two filter threads over one socket. Whichever sees the
 * break closes the socket and the other one fails afterwards with "Socket
 * closed", so a session used to end in two cause-free rows and the reason - the
 * server hanging up, our read timeout, or streaming giving up on the path - had
 * to be guessed from which thread wrote which row.
 *
 * @since 0.9.72+
 */
public class IrcSessionTeardownTest {

    /**
     * <p>Runs the cases. The end row is a static of its parts, and the once-only rule is
     * checked on a session built directly, with no tunnel or stream behind it.
     */
    public IrcSessionTeardownTest() {}

    /** <p>A documentation destination tag, never a live one. */
    private static final String PEER = "qiii4iqr";

    /** <p>The reason sits after the arrow, and the session's size beside it. */
    @Test
    public void rowNamesTheReasonThenTheSessionSize() {
        String row = IrcSession.endLine("IRC server closed the stream", PEER,
                                        750 * 1000L, 1234L, 56L, 139 * 1000L);
        assertEquals("[IRC Client] Session ended with [" + PEER + "] -> IRC server closed the stream",
                     row.split("\n")[0]);
        assertTrue(row, row.contains("* Duration: 12m"));
        assertTrue(row, row.contains("* Idle: 139s"));
        assertTrue(row, row.contains("* Lines in: 1234"));
        assertTrue(row, row.contains("* Lines out: 56"));
    }

    /**
     * <p>The peer tag is what joins this row to the streaming rows for the same
     * connection, so it is bracketed in the form the console linkifier parses.
     */
    @Test
    public void peerTagIsBracketedForLinking() {
        String row = IrcSession.endLine("IRC server closed the stream", PEER,
                                        60 * 1000L, 1L, 1L, 0L);
        assertTrue(row, row.contains("with [" + PEER + "]"));
    }

    /** <p>An unknown peer writes no brackets at all, not an empty pair. */
    @Test
    public void unknownPeerWritesNoBrackets() {
        String row = IrcSession.endLine("IRC client closed the connection", null,
                                        60 * 1000L, 0L, 0L, 0L);
        assertEquals("[IRC Client] Session ended -> IRC client closed the connection",
                     row.split("\n")[0]);
    }

    /**
     * <p>The tallies go on a continuation line: the first line plus all four
     * segments runs past the house width, and a value is never wrapped.
     */
    @Test
    public void segmentsSitOnOneContinuationLine() {
        String row = IrcSession.endLine("IRC server closed the stream", PEER,
                                        750 * 1000L, 1234L, 56L, 139 * 1000L);
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1], lines[1].startsWith("* "));
        for (String line : lines)
            assertTrue("over 80 columns: " + line, line.length() <= 80);
    }

    /** <p>Every measured value carries its unit - a bare number is not a measurement. */
    @Test
    public void durationsCarryUnits() {
        String row = IrcSession.endLine("IRC server closed the stream", PEER,
                                        45 * 1000L, 0L, 0L, 2 * 1000L);
        assertTrue(row, row.contains("* Duration: 45s"));
        assertTrue(row, row.contains("* Idle: 2s"));
    }

    /** <p>Only the first end is the event; the other filter's failure is its echo. */
    @Test
    public void firstEndReportsAndLaterOnesDoNot() {
        IrcSession session = new IrcSession(new Log(IrcSession.class), PEER);
        assertTrue(session.end("IRC server closed the stream", 1000L));
        assertFalse("the follower is not a second teardown",
                    session.end("IOException: Socket closed", 0L));
        assertFalse("and neither is a third",
                    session.end("IRC client closed the connection", 0L));
    }

    /** <p>A session that never carried a line still reports zero, not nothing. */
    @Test
    public void aSessionThatCarriedNothingCountsZero() {
        String row = IrcSession.endLine("Connect succeeded then the stream died", PEER,
                                        500L, 0L, 0L, 500L);
        assertTrue(row, row.contains("* Lines in: 0 * Lines out: 0"));
    }
}
