package i2p.susi.webmail.pop3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>Pins how {@link POP3MailBox} writes the row for a re-check that did not complete.
 *
 * <p>Both call sites spelled the same sentence by hand and the second wrote its own marker
 * in front of the error, so the error sat on a line of its own even beside a short server
 * name that left room for it, and an exception carrying no message logged
 * {@code Error: null}. The helper hands the parts to {@link Log#packRow} and takes the
 * error from {@link Log#errorSegment}, which names the exception class instead. The server
 * is a segment, not part of the sentence, so a host name longer than the page costs a line
 * rather than carrying the finding off it with it.
 *
 * @since 0.9.72+
 */
public class POP3MailBoxRecheckRowTest {

    /**
     * <p>Runs the cases. The row builder is a static taking the server and the failure
     * directly, so no socket, login or mail box is needed.
     */
    public POP3MailBoxRecheckRowTest() {
    }

    /** <p>A POP3 server as a user configures it. */
    private static final String HOST = "pop.postman.i2p";

    /** <p>The stock POP3 port. */
    private static final int PORT = 110;

    /**
     * <p>A short server name and a one line error fill one line - 94 characters carry the
     * finding, what the mail box does next, the server and the failure, where the
     * hand-placed marker spent two lines on them.
     */
    @Test
    public void aShortServerAndErrorFillOneLine() {
        String row = POP3MailBox.recheckRow(HOST, PORT, "Reconnecting",
                                            "Error: Connection refused");
        assertEquals(row, 1, row.split("\n").length);
        assertEquals("Rechecking POP3 mail -> Reconnecting" +
                     " * Server: " + HOST + ':' + PORT +
                     " * Error: Connection refused", row);
    }

    /**
     * <p>The row for a timeout has no exception to report, and it says nothing about an
     * error rather than inventing an empty one - the finding and the server are the row.
     */
    @Test
    public void theTimeoutRowCarriesNoErrorSegment() {
        String row = POP3MailBox.recheckRow(HOST, PORT, "No response before the timeout", null);
        assertEquals("Rechecking POP3 mail -> No response before the timeout" +
                     " * Server: " + HOST + ':' + PORT, row);
        assertEquals(row, 1, row.split("\n").length);
        assertFalse(row, row.contains("Error"));
    }

    /**
     * <p>An exception with no message still names what failed - the old row concatenated
     * {@code getLocalizedMessage()} and logged {@code Error: null}, which reads as though
     * nothing went wrong.
     */
    @Test
    public void anExceptionWithNoMessageNamesTheClass() {
        String row = POP3MailBox.recheckRow(HOST, PORT, "Reconnecting",
                                            Log.errorSegment(new IOException()));
        assertTrue(row, row.contains(" * Error: java.io.IOException"));
        assertFalse(row, row.contains("null"));
    }

    /**
     * <p>A host name longer than the page is user text and indivisible, so it takes a line
     * of its own whole and the error follows below it - the finding keeps the first line,
     * which is what the old row got wrong by putting the error there instead.
     */
    @Test
    public void aLongServerNameCostsALineNotTheFinding() {
        StringBuilder name = new StringBuilder();
        while (name.length() < 90) {
            name.append("mailbox");
        }
        String row = POP3MailBox.recheckRow(name.toString(), PORT, "Reconnecting",
                                            "Error: Read timed out");
        String[] lines = row.split("\n");
        assertEquals(row, 3, lines.length);
        assertEquals("Rechecking POP3 mail -> Reconnecting", lines[0]);
        assertTrue(lines[1], lines[1].startsWith("* Server: mailbox"));
        assertTrue(lines[1], lines[1].endsWith(":110"));
        assertEquals("* Error: Read timed out", lines[2]);
    }

    /**
     * <p>The finding's line stays inside the page and no line ends with a dangling arrow,
     * for both outcomes and a host name longer than the page. The only line allowed past
     * the page is the one carrying the host name, and only because it cannot be cut.
     */
    @Test
    public void theFindingLineKeepsThePageWhateverTheHost() {
        StringBuilder name = new StringBuilder();
        while (name.length() < 140) {
            name.append("host");
        }
        String[] hosts = {HOST, name.toString()};
        String[] outcomes = {"Reconnecting", "No response before the timeout"};
        for (String h : hosts) {
            for (String o : outcomes) {
                String row = POP3MailBox.recheckRow(h, 65535, o,
                                                    "Error: Connection reset by peer");
                assertEquals(row, 1, row.split("->", -1).length - 1);
                String[] lines = row.split("\n");
                assertTrue(lines[0] + " (" + lines[0].length() + ')',
                           lines[0].length() <= 100);
                for (String line : lines) {
                    assertTrue("dangling arrow: " + line, !line.endsWith("->"));
                    if (line.length() > 100) {
                        assertTrue("over-long line: " + line, line.startsWith("* Server: "));
                    }
                }
            }
        }
    }
}
