package net.i2p.sam;

import java.io.IOException;
import java.net.NoRouteToHostException;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for {@link SAMUtils#connectFailureLine}, the one line
 * written for a failed STREAM CONNECT.
 * <p>
 * The line used to be two: the catch block logged the exception and
 * {@code reportError()} logged it again at the same millisecond, and only the
 * first of the pair named the destination - the one the default WARN level
 * hides. It also named the exception's class, which is a package the reader has
 * to decode before getting to the reason.
 */
public class SAMStreamConnectLineTest {

    /**
     * <p>The reason a real failed proxy connect carried on a live router -
     * {@code NoRouteToHostException} from a streaming connect whose SYN was never
     * acknowledged. Long enough to be the interesting case for line length.
     */
    private static final String TIMEOUT_REASON = "Connection timed out: SYN not acknowledged";

    /**
     * <p>A failed connect names the destination, the reason and the SAM result code
     * the client was handed, in that order - the code on its own segment, so the
     * reason cannot push the finding line past the log page.
     */
    @Test
    public void testLineCarriesDestinationReasonAndCode() {
        String line = connect("CANT_REACH_PEER", new NoRouteToHostException(TIMEOUT_REASON));
        assertEquals("STREAM CONNECT to [abcdefgh] failed -> " + TIMEOUT_REASON +
                     "\n* Result: CANT_REACH_PEER", line);
    }

    /**
     * <p>The destination is the one bracketed value on the line - eight characters
     * of base32, the form the console log linkifier turns into a link to a
     * destination. A six-character base64 hash would be read as a router instead.
     */
    @Test
    public void testOnlyTheHashIsBracketed() {
        String line = SAMUtils.connectFailureLine("TIMEOUT",
                                                            new IOException("Connect timed out"),
                                                            "[abcdefgh]");
        assertEquals(line, 1, line.chars().filter(c -> c == '[').count());
        assertEquals(line, 1, line.chars().filter(c -> c == ']').count());
        assertTrue(line, line.startsWith("STREAM CONNECT to [abcdefgh]"));
    }

    /**
     * <p>The exception's own class name is not written: the message says what
     * happened, and {@code java.net.NoRouteToHostException:} adds a package in
     * front of the reason without adding a fact.
     */
    @Test
    public void testNoExceptionClassName() {
        String line = SAMUtils.connectFailureLine(
            "CANT_REACH_PEER", new NoRouteToHostException("Connection refused"), "[abcdefgh]");
        assertFalse(line, line.contains("NoRouteToHostException"));
        assertFalse(line, line.contains("java.net"));
        assertFalse(line, line.contains("Exception"));
    }

    /**
     * <p>An exception with no message still gets a reason - its simple class name -
     * rather than the word {@code null} where the reason belongs.
     */
    @Test
    public void testMissingMessageFallsBackToTheClass() {
        String line = connect("I2P_ERROR", new IOException());
        assertEquals("STREAM CONNECT to [abcdefgh] failed -> IOException\n* Result: I2P_ERROR",
                     line);
    }

    /**
     * <p>An empty message is the same as no message.
     */
    @Test
    public void testEmptyMessageFallsBackToTheClass() {
        String line = connect("CONNECTION_REFUSED", new ConnectExceptionLike(""));
        assertEquals("STREAM CONNECT to [abcdefgh] failed -> " +
                     "ConnectExceptionLike\n* Result: CONNECTION_REFUSED", line);
    }

    /**
     * <p>A typical failure fits the house limit for one emitted log line, on every
     * line it renders.
     */
    @Test
    public void testTypicalLineFitsOneLine() {
        String line = connect("CANT_REACH_PEER", new NoRouteToHostException(TIMEOUT_REASON));
        for (String one : line.split("\n")) {
            assertTrue("line runs " + one.length() + " chars: " + one, one.length() <= 100);
        }
    }

    /**
     * <p>The measured live case: the reason is a sentence another subsystem wrote,
     * 46 characters of it, and with the code in a parenthetical beside it the row ran
     * to 102 characters. The reason is kept whole and the code moves to a segment.
     */
    @Test
    public void testTheLongestLiveReasonStillFits() {
        String line = connect("CANT_REACH_PEER",
                              new IOException("Connection failed: No LeaseSet for destination"));
        String[] lines = line.split("\n");
        assertTrue("first line runs " + lines[0].length() + " chars: " + lines[0],
                   lines[0].length() <= 100);
        assertEquals("* Result: CANT_REACH_PEER", lines[1]);
    }

    /**
     * <p>A reason longer than the row holds is cut at a word boundary, never
     * mid-word, and carries no ellipsis - the guide bans one.
     */
    @Test
    public void testAnOverLongReasonIsCutAtAWordBoundary() {
        StringBuilder reason = new StringBuilder("Connection failed: ");
        while (reason.length() < 200) {
            reason.append("the proxy said it could not reach that destination ");
        }
        String line = connect("CANT_REACH_PEER", new IOException(reason.toString()));
        String first = line.split("\n")[0];
        assertTrue("first line runs " + first.length() + " chars: " + first,
                   first.length() <= 100);
        assertFalse("cut mid-word: " + first, first.endsWith("destination"));
        assertFalse("an ellipsis in the row: " + first, first.contains("..."));
        // the cut lands on a word boundary, so the row ends on a whole word
        assertTrue("ends mid-word: " + first, first.matches(".*\\w$"));
        assertTrue(line, line.endsWith("* Result: CANT_REACH_PEER"));
    }

    /**
     * <p>The line under test, with the destination the real caller always supplies.
     *
     * @param status the SAM result code sent to the client
     * @param e the failure being reported
     * @return the log line
     */
    private static String connect(String status, Exception e) {
        return SAMUtils.connectFailureLine(status, e, "[abcdefgh]");
    }

    /**
     * <p>Stand-in for a checked exception whose simple name is used as the reason.
     */
    private static class ConnectExceptionLike extends IOException {
        private static final long serialVersionUID = 1L;

        /**
         * @param msg the detail message, possibly empty
         */
        ConnectExceptionLike(String msg) {
            super(msg);
        }
    }
}
