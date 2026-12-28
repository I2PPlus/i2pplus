package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Checks the rows written for a streaming packet this router refuses before it
 * reaches the parser: one the parser itself rejected, and one dropped on its size
 * alone.
 *
 * <p>The row used to read "Received an invalid packet -> Too small for 41 NACKs and
 * 25600B of options * Size: 1210B * Minimum: 25786B" and named nobody: a live router
 * wrote three of them inside half a second, and a manager running more than one
 * streaming destination could not tell which of its own destinations a peer was
 * sending garbage to. The minimum was a third number for a fact the sentence had
 * already stated. The row now names the destination it arrived for, carries the size
 * once, and fits one line.
 *
 * <p>The size row is the other half: a peer may report or send more bytes than the
 * maximum this router advertises, and a packet past that maximum cannot be read into
 * the payload buffers, so it is dropped before {@code receiveMessage()} allocates for
 * it. The row says which of the two sizes it is holding - the compressed size the
 * session reported, or the bytes that actually arrived.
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

    /**
     * <p>The ceiling is the maximum packet size this router advertises, so a peer is
     * dropped for exactly what it was told not to exceed: one byte at the maximum is
     * accepted, one byte past it is not.
     */
    @Test
    public void theCeilingIsTheAdvertisedMaximum() {
        assertFalse(MessageHandler.oversized(Packet.DEFAULT_MAX_SIZE));
        assertTrue(MessageHandler.oversized(Packet.DEFAULT_MAX_SIZE + 1L));
        assertTrue(MessageHandler.oversized(Long.MAX_VALUE));
        assertFalse(MessageHandler.oversized(0));
    }

    /**
     * <p>A compressed size gets the gzip framing allowed for: a packet exactly at the
     * maximum we advertise arrives a few dozen bytes larger than it is, and dropping
     * that would cost the sender a resend for a packet it was entitled to send. The
     * slack stays small enough that a genuinely oversized packet cannot hide in it.
     */
    @Test
    public void aCompressedSizeAllowsForTheGzipFraming() {
        long max = Packet.DEFAULT_MAX_SIZE;
        long slack = MessageHandler.COMPRESSED_SLACK;
        assertFalse(MessageHandler.oversizedCompressed(max + slack));
        assertTrue(MessageHandler.oversizedCompressed(max + slack + 1L));
        assertTrue("slack " + slack + " is too wide to be framing overhead", slack < 1024);
    }

    /**
     * <p>The size row names which size it is holding. The compressed size is what the
     * session reported and the uncompressed size is what arrived, and a peer inflating
     * one into the other is a different finding, so the two words are what a reader
     * greps for.
     */
    @Test
    public void theSizeRowSaysWhichSizeItCarries() {
        String compressed = MessageHandler.oversizedPacketRow(DEST, 40000, true);
        String arrived = MessageHandler.oversizedPacketRow(DEST, 40000, false);
        assertTrue(compressed, compressed.contains("-> Compressed size: 40000B"));
        assertTrue(arrived, arrived.contains("-> Uncompressed size: 40000B"));
        assertFalse(compressed, compressed.equals(arrived));
    }

    /**
     * <p>Event then reason on one line, the destination named in the bracketed form
     * the console linkifier parses, the size carrying its unit, and no trailing space.
     */
    @Test
    public void theSizeRowIsOneLineWithAnArrow() {
        String row = MessageHandler.oversizedPacketRow(DEST, Packet.DEFAULT_MAX_SIZE + 1L, false);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("Dropping a streaming packet for [" + DEST + "] -> "));
        assertTrue(row, row.endsWith("B"));
        assertFalse(row, row.endsWith(" "));
    }

    /**
     * <p>The longest row the case can produce: a size is an int on the I2CP path, so
     * ten digits is the widest value, and the row still fits the log page.
     */
    @Test
    public void theSizeRowFitsTheLogPage() {
        String row = MessageHandler.oversizedPacketRow(DEST, Integer.MAX_VALUE, false);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }
}
