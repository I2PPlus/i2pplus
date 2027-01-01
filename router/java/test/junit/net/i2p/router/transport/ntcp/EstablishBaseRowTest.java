package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;

import org.junit.Test;

/**
 * <p>Pins how {@link EstablishBase} lays out the rows both establish states write.
 *
 * <p>Both states built the handshake-failure row by hand, each with its own spacing
 * around the same three parts, and the read row broke after its subject whatever the
 * counts were. The helpers hand the parts to {@link net.i2p.util.Log#packRow} instead,
 * so the packer decides where the line breaks and the two states cannot drift apart.
 *
 * @since 0.9.72+
 */
public class EstablishBaseRowTest {

    /**
     * <p>Runs the cases. Every row under test is a static of the establish base taking
     * strings and counts, so no connection, buffer or router context is needed.
     */
    public EstablishBaseRowTest() {
    }

    /** <p>A state as {@link EstablishBase#prefix()} renders one. */
    private static final String STATE = "[xxxxxx] outbound NTCP2 (reading msg 3)";

    /**
     * <p>The read row names both counts with their units - the bytes in this read and
     * the bytes the state holds so far - and packs them onto the subject's line.
     */
    @Test
    public void theReadRowNamesBothCountsWithUnits() {
        String row = EstablishBase.receivingRow(STATE, 1400, 5600);
        assertTrue(row, row.startsWith(STATE));
        assertTrue(row, row.contains(" * Read: 1400 bytes * Received: 5600 bytes"));
        assertFalse("no key=value pairs: " + row, row.matches("(?s).*\\w+=\\w.*"));
    }

    /**
     * <p>A row that fits is one line. The subject is a fixed-length tag plus the
     * handshake stage, so the two counts ride on its line.
     */
    @Test
    public void aRowThatFitsStaysOnOneLine() {
        String row = EstablishBase.receivingRow(STATE, 1400, 5600);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row + " (" + row.length() + ')', row.length() <= 100);
    }

    /**
     * <p>A long subject - an IPv6 address and a peer hash - moves the counts down, not
     * past the page.
     */
    @Test
    public void aLongSubjectMovesDownNotPastThePage() {
        String row = EstablishBase.receivingRow(
                "[xxxxxx] inbound NTCP2 from [2001:db8::1]:12345 [abcdefgh]", 1400, 5600);
        for (String part : row.split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
        }
    }

    /**
     * <p>The failure row points the arrow at the reason and carries the connection and
     * the cause as segments. The cause used to be glued on with a continuation marker of
     * its own, which spent a line and hid the connection.
     */
    @Test
    public void theFailureRowPointsAtTheReason() {
        String row = EstablishBase.handshakeFailRow("Signature verification failed",
                                                    "[xxxxxx]",
                                                    EstablishBase.errorText(
                                                            new IOException("short read")));
        assertTrue(row, row.startsWith("[NTCP] Handshake failed -> Signature verification failed"));
        assertTrue(row, row.contains("[xxxxxx]"));
        assertTrue(row, row.contains("Error: IOException: short read"));
        assertEquals(row, 1, row.split("->", -1).length - 1);
    }

    /**
     * <p>A failure with no exception behind it says nothing about a cause - an empty
     * "Error: null" segment is clutter on a row written for every refused handshake.
     */
    @Test
    public void noCauseAddsNoSegment() {
        assertEquals("", EstablishBase.errorText(null));
        String row = EstablishBase.handshakeFailRow("Clock skew too large", "[xxxxxx]",
                                                    EstablishBase.errorText(null));
        assertFalse(row, row.contains("Error"));
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The cause segment carries no continuation marker of its own - the packer places
     * it - and every line of a failure row with a long reason and a long subject stays
     * inside the page.
     */
    @Test
    public void theCauseCarriesNoMarkerAndTheRowKeepsThePage() {
        String cause = EstablishBase.errorText(new IOException("the peer closed the connection mid-handshake"));
        assertFalse(cause, cause.startsWith("\n"));
        String row = EstablishBase.handshakeFailRow(
                "The third message did not match the handshake state",
                "[xxxxxx] inbound NTCP2 from [2001:db8::1]:12345 [abcdefgh]", cause);
        for (String part : row.split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            assertFalse("dangling arrow: " + part, part.endsWith("->"));
        }
    }
}
