package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How an SSU2 header renders when a record quotes it.
 *
 * <p>The dump written before this one separated its fields with semicolons,
 * wrapped the packet number in square brackets - the one form the console log
 * viewer parses as a hash - printed the type as a bare byte, and ended with the
 * whole 44-character Base 64 ephemeral key, so every packet of one handshake
 * carried the same wall of text and a reader could not tell two packets apart at
 * a glance.
 *
 * <p>The connection ids and the token are printed as hex. They are random 64-bit
 * identifiers, not quantities, and a Java long writes half of them with a minus sign - a
 * live router logged a connection id as -7151825711813521182, which reads as an error, is
 * 20 characters wide, and is not the value that went on the wire.
 *
 * @since 0.9.72+
 */
public class SSU2HeaderLineTest {

    /**
     * <p>Runs the cases. A header is a byte array with a length, so each case builds
     * one directly and needs no transport, peer or router.
     */
    public SSU2HeaderLineTest() {
    }

    /** <p>A long header with every field set to a recognisable value. */
    private static SSU2Header.Header longHeader(int type) {
        SSU2Header.Header h = new SSU2Header.Header(SSU2Util.LONG_HEADER_SIZE);
        writeLong(h.data, 0, 1234567890L);                       // destination conn id
        writeInt(h.data, SSU2Util.PKT_NUM_OFFSET, 4294967295L);   // packet number
        h.data[SSU2Util.TYPE_OFFSET] = (byte) type;
        writeLong(h.data, SSU2Util.SRC_CONN_ID_OFFSET, 987654321L);
        writeLong(h.data, SSU2Util.TOKEN_OFFSET, 1234567890123456789L);
        return h;
    }

    /** <p>A handshake header: a long header plus the 32-byte ephemeral key. */
    private static SSU2Header.Header handshakeHeader(int type) {
        SSU2Header.Header h = new SSU2Header.Header(SSU2Util.SESSION_HEADER_SIZE);
        writeLong(h.data, 0, 1234567890L);
        writeInt(h.data, SSU2Util.PKT_NUM_OFFSET, 7L);
        h.data[SSU2Util.TYPE_OFFSET] = (byte) type;
        writeLong(h.data, SSU2Util.SRC_CONN_ID_OFFSET, 987654321L);
        writeLong(h.data, SSU2Util.TOKEN_OFFSET, 42L);
        for (int i = 0; i < 32; i++) {
            h.data[SSU2Util.LONG_HEADER_SIZE + i] = (byte) (i * 7 + 1);
        }
        return h;
    }

    /** <p>A short header with the flags field set. */
    private static SSU2Header.Header shortHeader(int flags) {
        SSU2Header.Header h = new SSU2Header.Header(SSU2Util.SHORT_HEADER_SIZE);
        writeLong(h.data, 0, 55L);
        writeInt(h.data, SSU2Util.PKT_NUM_OFFSET, 3L);
        h.data[SSU2Util.SHORT_HEADER_FLAGS_OFFSET] = (byte) flags;
        return h;
    }

    /** <p>The label every caller writes before the dump, part of the emitted line. */
    private static final String CALLER_LABEL = "* Packet header: ";

    /** <p>Writes a long big-endian into the header bytes. */
    private static void writeLong(byte[] data, int off, long value) {
        for (int i = 7; i >= 0; i--) {
            data[off + i] = (byte) (value & 0xff);
            value >>>= 8;
        }
    }

    /** <p>Writes a four-byte field big-endian, the packet number's width. */
    private static void writeInt(byte[] data, int off, long value) {
        for (int i = 3; i >= 0; i--) {
            data[off + i] = (byte) (value & 0xff);
            value >>>= 8;
        }
    }

    /**
     * <p>The fields are separated by the house marker, not semicolons, and the
     * packet number carries no brackets - the console log viewer parses any
     * bracketed value as a hash.
     */
    @Test
    public void theDumpUsesHouseSeparatorsAndNoBrackets() {
        String s = longHeader(SSU2Util.SESSION_REQUEST_FLAG_BYTE).toString();
        assertFalse(s, s.contains(";"));
        assertFalse(s, s.contains("["));
        assertFalse(s, s.contains("]"));
        assertTrue(s, s.contains(" * Src conn: 0x000000003ade68b1"));
        assertTrue(s, s.contains("* Packet: 4294967295"));
    }

    /**
     * <p>The type is named in words with its number beside it for grepping - the old
     * dump printed "Type: 0" and left the reader to look up what 0 is.
     */
    @Test
    public void theTypeIsNamedInWords() {
        String s = longHeader(SSU2Util.SESSION_REQUEST_FLAG_BYTE).toString();
        assertTrue(s, s.contains("* Type: Session Request (0)"));
        s = longHeader(SSU2Util.HOLE_PUNCH_FLAG_BYTE).toString();
        assertTrue(s, s.contains("* Type: Hole Punch (11)"));
    }

    /**
     * <p>A type byte that this router does not define says so - a header read out of
     * a trial decryption is not authenticated, so the value may be keystream.
     */
    @Test
    public void anUndefinedTypeSaysSo() {
        assertEquals("Not a defined type (255)", SSU2Util.headerTypeLabel(255));
        assertTrue(longHeader(255).toString(), longHeader(255).toString().contains("Not a defined type (255)"));
    }

    /**
     * <p>The ephemeral key is a fingerprint, not the whole 44-character key: eight
     * characters of its Base 64, unbracketed, the form every other key in a log
     * line uses.
     */
    @Test
    public void theEphemeralKeyIsAFingerprint() {
        SSU2Header.Header h = handshakeHeader(SSU2Util.SESSION_REQUEST_FLAG_BYTE);
        String key = h.keyFingerprint();
        assertTrue(key, key.matches("[A-Za-z0-9~_-]{8}"));
        String s = h.toString();
        assertTrue(s, s.contains(" * Key: " + key));
        int at = s.indexOf(" * Key: ") + 8;
        int end = s.indexOf('\n', at);
        if (end < 0) {end = s.length();}
        assertEquals(s, 8, end - at);
    }

    /**
     * <p>A short header has no type byte of its own - the field is the flags
     * bitfield - so it is printed as a hex value, and the dump says which form it
     * is.
     */
    @Test
    public void aShortHeaderPrintsItsFlagsInHex() {
        String s = shortHeader(0x12).toString();
        assertTrue(s, s.startsWith("Short header * Dest conn: 0x0000000000000037"));
        assertTrue(s, s.contains(" * Flags: 0x12"));
        assertFalse(s, s.contains("Type:"));
    }

    /**
     * <p>The three header forms name themselves, so a reader can tell which fields
     * were present in the packet.
     */
    @Test
    public void eachHeaderFormNamesItself() {
        assertTrue(longHeader(0).toString().startsWith("Long header * "));
        assertTrue(handshakeHeader(0).toString().startsWith("Handshake header * "));
        assertTrue(shortHeader(0).toString().startsWith("Short header * "));
    }

    /**
     * <p>An id with the sign bit set is an identifier, not a negative quantity: sixteen hex
     * digits, the same width as every other id, and the value that went on the wire.
     */
    @Test
    public void anIdWithTheSignBitSetIsNotNegative() {
        SSU2Header.Header h = longHeader(SSU2Util.DATA_FLAG_BYTE);
        writeLong(h.data, 0, -7151825711813521182L);
        String s = h.toString();
        assertTrue(s, s.contains(" * Dest conn: 0x9cbf9c6837d990e2"));
        assertFalse("no signed decimal id: " + s, s.contains("-7151825711813521182"));
    }

    /**
     * <p>Every id renders as sixteen hex digits, zero-padded, so two ids of one session line
     * up and a reader can compare them by eye.
     */
    @Test
    public void anIdRendersAsSixteenHexDigits() {
        assertEquals("0x0000000000000000", SSU2Util.hexId(0));
        assertEquals("0x0000000000000037", SSU2Util.hexId(55));
        assertEquals("0xffffffffffffffff", SSU2Util.hexId(-1));
        assertEquals("0x9cbf9c6837d990e2", SSU2Util.hexId(-7151825711813521182L));
    }

    /**
     * <p>A mismatch names both values and says which is ours. The old message was {@code
     * "Connection ID mismatch -> 1: -7151825711813521182 2: 5241665311957534871"} - "1" and
     * "2" never said which value came from the packet, and both were signed decimals.
     */
    @Test
    public void aMismatchNamesBothSidesInHex() {
        String msg = SSU2Util.idMismatch("Connection ID", -7151825711813521182L,
                                         5241665311957534871L);
        assertTrue(msg, msg.startsWith("Connection ID mismatch -> Expected 0x"));
        assertTrue(msg, msg.contains(" got 0x"));
        assertFalse(msg, msg.contains("-7151825711813521182"));
        assertFalse("no anonymous 1: and 2: labels: " + msg, msg.contains("1:"));
    }

    /**
     * <p>Every emitted line fits the log budget once the caller's label is on it, with the
     * widest values the fields carry. The live rows reached 110 characters because two
     * 20-character signed ids were concatenated onto the label.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        for (String record : new String[] {longHeader(255).toString(),
                                           handshakeHeader(255).toString(),
                                           shortHeader(0xffffff).toString()}) {
            for (String part : (CALLER_LABEL + record).split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling separator: " + part, part.endsWith("*"));
                assertFalse("dangling separator: " + part, part.endsWith(";"));
            }
        }
    }
}
