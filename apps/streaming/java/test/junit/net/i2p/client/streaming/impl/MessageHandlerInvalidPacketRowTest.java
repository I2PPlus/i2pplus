package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Checks the row written for a streaming packet the parser refused.
 *
 * <p>The row used to read "Received an invalid packet -> Too small for 41 NACKs and
 * 25600B of options * Size: 1210B * Minimum: 25786B" and named nobody: a live router
 * wrote three of them inside half a second, and a manager running more than one
 * streaming destination could not tell which of its own destinations a peer was
 * sending garbage to. The minimum was a third number for a fact the sentence had
 * already stated. The row now names the destination it arrived for, carries the size
 * once, and fits one line.
 *
 * @since 0.9.72+
 */
public class MessageHandlerInvalidPacketRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>An eight-character base32 destination hash, as the row prints it. */
    private static final String DEST = "abcdefgh";

    /**
     * <p>Builds nothing - both helpers are statics of {@link MessageHandler} and
     * take every value they use as an argument.
     */
    public MessageHandlerInvalidPacketRowTest() {
    }

    /**
     * <p>The destination the packet arrived for is named in the bracketed
     * eight-character form the console linkifier parses, and the preposition says
     * whose it is: the parser stopped before the stream IDs, so the remote peer is
     * unknowable and this is one of our own destinations.
     */
    @Test
    public void theRowNamesTheDestinationItArrivedFor() {
        String row = MessageHandler.invalidPacketRow(DEST, 1210, "Too small for its 30B header");
        assertTrue(row, row.contains("for [" + DEST + "]"));
    }

    /**
     * <p>Event and reason lead and the whole row stays on one line - three of these
     * arrived in half a second, and two lines each is what made the window unreadable.
     */
    @Test
    public void theRowIsOneLine() {
        String row = MessageHandler.invalidPacketRow(DEST, 1210,
                     "Too small for 41 NACKs and 25600B of options");
        assertEquals(row, 1, row.split("\n").length);
        assertTrue("event then reason: " + row,
                   row.startsWith("Dropping a 1210B streaming packet for ["));
        assertTrue("the arrow points at the finding: " + row, row.contains("] -> Too small for"));
        assertFalse("trailing space: " + row, row.endsWith(" "));
    }

    /**
     * <p>The size is stated once, in the subject - the parser's words no longer
     * repeat it. A NACK count is one byte and the option size two, and an I2CP
     * message, the packet's own transport, is capped at 16KB, so this is the longest
     * row the case can produce.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = MessageHandler.invalidPacketRow(DEST, 16384,
                     "Too small for 255 NACKs and 65535B of options");
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
        assertEquals("the size appears once: " + row, row.indexOf("16384B"), row.lastIndexOf("16384B"));
    }

    /**
     * <p>A session with no destination yet is named in words, not left as empty
     * brackets - an empty pair of brackets reads as a broken link in the log viewer.
     */
    @Test
    public void anUnknownDestinationSaysSo() {
        String row = MessageHandler.invalidPacketRow("unknown", 12, "Too small for its 30B header");
        assertTrue(row, row.contains("[unknown]"));
    }
}
