package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.BindException;

import net.i2p.data.DataHelper;

import org.junit.Test;

/**
 * <p>Pins how {@link I2PTunnelClientBase} writes the row for a local listening socket that
 * could not be opened.
 *
 * <p>The old line put the socket in the sentence and the exception's own words after the
 * arrow, so a bind failure ran past the log page, and the message it reworded was
 * {@code Address already used} - not a string any JDK emits - so the advice about a second
 * I2P instance never reached an operator. The helper matches the words the JDKs actually
 * say, says what is in use (the port, not the address), and cuts a long message to a
 * computed budget instead of pushing the port off the finding's line.
 *
 * @since 0.9.72+
 */
public class ListenFailRowTest {

    /**
     * <p>Runs the cases. The row builder is a static taking the socket and the failure's
     * words, so no tunnel, server socket or listener thread is needed.
     */
    public ListenFailRowTest() {
    }

    /** <p>A loopback bind address as {@code InetAddress.getHostAddress()} renders it. */
    private static final String V4 = "127.0.0.1";

    /** <p>An IPv6 literal, the longest address the row can be given. */
    private static final String V6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334";

    /**
     * <p>A port held by another program is named in whole - address, port and the fact it
     * is in use - and the advice the old row meant to give finally arrives, on the line
     * below the finding rather than glued into the exception's words.
     */
    @Test
    public void aHeldPortIsNamedAndTheAdviceFollows() {
        String row = I2PTunnelClientBase.listenFailRow(V4, 8080,
                                                       "Address already in use (Bind failed)");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("Error listening for connections -> 127.0.0.1:8080 is already in use",
                     lines[0]);
        assertEquals("* Advice: Ensure you only have one instance of I2P running", lines[1]);
    }

    /**
     * <p>The Windows wording of the same failure is matched too - the old row compared
     * against a string no JDK prints, so neither one ever got the advice. The JDK's own
     * trailing detail is dropped once the row has said what it means.
     */
    @Test
    public void theWindowsSpellingOfAHeldPortMatches() {
        String row = I2PTunnelClientBase.listenFailRow(V4, 8080, "Address already in use: bind");
        assertEquals(row, 2, row.split("\n").length);
        assertTrue(row, row.startsWith("Error listening for connections -> 127.0.0.1:8080 is already in use"));
        assertFalse(row, row.contains("bind"));
    }

    /**
     * <p>A failure with no message still says what failed - {@code messageOf()} names the
     * exception class, and the port the tunnel could not bind is a segment beside it, so
     * the row fits one line.
     */
    @Test
    public void aMessagelessFailureNamesTheClassAndThePort() {
        String row = I2PTunnelClientBase.listenFailRow(V4, 8080,
                                                       DataHelper.messageOf(new BindException()));
        assertEquals("Error listening for connections -> BindException" +
                     " * Port: 127.0.0.1:8080", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>A JDK message longer than the page is cut, not dropped and not allowed to push the
     * port away from the finding - the budget is what the row has left once its fixed words
     * are on the line.
     */
    @Test
    public void aLongMessageIsCutToTheBudget() {
        StringBuilder words = new StringBuilder();
        while (words.length() < I2PTunnelClientBase.REASON_LIMIT * 2) {
            words.append("failed");
        }
        String row = I2PTunnelClientBase.listenFailRow(V4, 8080, words.toString());
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(lines[0], lines[0].startsWith("Error listening for connections -> failed"));
        assertTrue(lines[0], lines[0].endsWith("..."));
        assertEquals("* Port: 127.0.0.1:8080", lines[1]);
    }

    /**
     * <p>The budget is what it claims: a message at the cap fills the finding's line
     * exactly and nothing else about the failure is lost.
     */
    @Test
    public void theReasonBudgetFillsTheFindingLine() {
        StringBuilder words = new StringBuilder(I2PTunnelClientBase.REASON_LIMIT);
        while (words.length() < I2PTunnelClientBase.REASON_LIMIT) {
            words.append('r');
        }
        String row = I2PTunnelClientBase.listenFailRow(V4, 8080, words.toString());
        String first = row.split("\n")[0];
        assertEquals(I2PTunnelClientBase.REASON_LIMIT, words.length());
        assertEquals(100, first.length());
        assertTrue(first, first.endsWith("rrr"));
    }

    /**
     * <p>An IPv6 literal is the longest socket the row can be given and it is indivisible,
     * so it stays whole on the finding's line - 97 columns at the longest address and port.
     */
    @Test
    public void theLongestSocketStaysWholeOnTheFindingLine() {
        String row = I2PTunnelClientBase.listenFailRow(V6, 65535, "Address already in use");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("Error listening for connections -> " + V6 + ":65535 is already in use",
                     lines[0]);
        assertTrue(lines[0] + " (" + lines[0].length() + ')', lines[0].length() <= 100);
    }

    /**
     * <p>No row carries two arrows or ends one dangling, whatever the address or the
     * failure's words.
     */
    @Test
    public void everyRowPointsOneArrowAtWords() {
        String[] addrs = {V4, V6, "0.0.0.0"};
        String[] words = {"Address already in use (Bind failed)", "Address already in use: bind",
                          "Permission denied", "BindException",
                          "java.net.BindException: something far longer than the reason budget allows for it"};
        for (String a : addrs) {
            for (String w : words) {
                String row = I2PTunnelClientBase.listenFailRow(a, 65535, w);
                assertEquals(row, 1, row.split("->", -1).length - 1);
                for (String line : row.split("\n")) {
                    assertFalse("dangling arrow: " + line, line.endsWith("->"));
                }
            }
        }
    }
}
