package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The inline log segment {@link RatchetSKM#keyFingerprint} builds for a
 * next-session key. The key's own toString() opens with a newline and its own
 * label, so prefixing it on a log line put "Forward key:" on one line with an
 * empty value and "Reverse key:" at the end of the forward key's line, and the
 * 44-character base64 of an X25519 key pushed the whole message past the log
 * width. The segment replaces that with an eight-character fingerprint,
 * unbracketed: the console log viewer turns any bracketed eight characters into
 * a lease-set link, and a session key is not a lease set, so the bracketed form
 * linked to a destination that does not exist.
 */
public class RatchetKeyFingerprintTest {

    /** <p>A 32-byte X25519 key, the only length the type accepts. */
    private static final byte[] KEY_DATA = keyData();

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the fixed key bytes
     * the segments are built from.
     *
     * @since 0.9.72+
     */
    public RatchetKeyFingerprintTest() {}

    /**
     * <p>Deterministic key bytes, so the expected fingerprint is fixed.
     *
     * @return 32 bytes, the length EncType.ECIES_X25519 requires
     */
    private static byte[] keyData() {
        byte[] data = new byte[32];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 7 + 3);
        }
        return data;
    }

    /**
     * <p>A forward key renders as an eight-character fingerprint plus its key id,
     * with the label first.
     */
    @Test
    public void testForwardKeySegment() {
        NextSessionKey key = new NextSessionKey(KEY_DATA, 3, false, false);
        String fp = key.toBase64().substring(0, 8);
        String seg = RatchetSKM.keyFingerprint(key, "Forward");
        assertEquals("Forward: " + fp + " ID: 3", seg);
    }

    /**
     * <p>The segment carries no newline, which is the whole point: the key's own
     * toString() begins with one, and that is what scattered the labels across
     * lines.
     */
    @Test
    public void testSegmentStaysOnOneLine() {
        NextSessionKey key = new NextSessionKey(KEY_DATA, 1, false, false);
        String seg = RatchetSKM.keyFingerprint(key, "Forward");
        assertFalse("segment wraps: " + seg, seg.contains("\n"));
    }

    /**
     * <p>The full key is not in the line. It goes on the wire in the PNBlock, so
     * the log only needs to identify it, and a 44-character value there is what
     * made the message too wide to keep on one line.
     */
    @Test
    public void testFullKeyIsNotEmitted() {
        NextSessionKey key = new NextSessionKey(KEY_DATA, 1, false, false);
        String seg = RatchetSKM.keyFingerprint(key, "Forward");
        assertFalse("full base64 leaked: " + seg, seg.contains(key.toBase64()));
        assertEquals(8, fingerprintOf(seg).length());
    }

    /**
     * <p>The fingerprint is not in brackets: the console log viewer parses any
     * bracketed eight characters as a lease set and links it, and a session key
     * is not a lease set.
     */
    @Test
    public void testFingerprintIsNotBracketed() {
        NextSessionKey key = new NextSessionKey(KEY_DATA, 1, false, false);
        String seg = RatchetSKM.keyFingerprint(key, "Forward");
        assertFalse(seg, seg.contains("["));
        assertFalse(seg, seg.contains("]"));
    }

    /**
     * <p>A key built for an ack or a request carries no data at all, so there is
     * nothing to fingerprint; the segment says so instead of throwing.
     */
    @Test
    public void testKeyWithoutDataRendersTbd() {
        NextSessionKey key = new NextSessionKey(7, true, true);
        assertNull("a data-less key should have no base64", key.toBase64());
        assertEquals("Reverse: TBD ID: 7", RatchetSKM.keyFingerprint(key, "Reverse"));
    }

    /**
     * <p>The direction label is whatever the caller names, so the same helper
     * serves the forward and the reverse key, and the key's own id is the
     * selector a reader greps for.
     */
    @Test
    public void testLabelAndIdCarriedThrough() {
        NextSessionKey key = new NextSessionKey(KEY_DATA, 65535, true, false);
        String seg = RatchetSKM.keyFingerprint(key, "Reverse");
        assertTrue(seg, seg.startsWith("Reverse: "));
        assertTrue(seg, seg.endsWith(" ID: 65535"));
    }

    /**
     * <p>The composed message — set label plus both keys — stays within the house
     * log width, which is the reason the fingerprint is eight characters.
     */
    @Test
    public void testComposedMessageFitsTheLogWidth() {
        NextSessionKey fwd = new NextSessionKey(KEY_DATA, 1, false, false);
        NextSessionKey rev = new NextSessionKey(KEY_DATA, 0, true, false);
        String line = RatchetSKM.sendingKeysLine("NSR/1", fwd, rev);
        assertTrue("line is " + line.length() + " chars: " + line, line.length() <= 100);
        assertFalse(line, line.contains("\n"));
    }

    /**
     * <p>The line names the tag set and both directions with their own key ids, so
     * a reader can tell which set rotated and which key the peer should use
     * next.
     */
    @Test
    public void testLineNamesTheSetAndBothKeys() {
        NextSessionKey fwd = new NextSessionKey(KEY_DATA, 3, false, false);
        NextSessionKey rev = new NextSessionKey(KEY_DATA, 4, true, false);
        String line = RatchetSKM.sendingKeysLine("NSR/1", fwd, rev);
        assertTrue(line, line.startsWith("Sending keys -> Set: NSR/1"));
        assertTrue(line, line.contains("Forward: " + fwd.toBase64().substring(0, 8) + " ID: 3"));
        assertTrue(line, line.contains("Reverse: " + rev.toBase64().substring(0, 8) + " ID: 4"));
    }

    /**
     * <p>A direction the session does not have is left out of the line entirely -
     * an empty "Reverse: " segment is a value the reader has to decode as
     * nothing, and the old line built one by concatenating an empty string.
     */
    @Test
    public void testMissingDirectionIsLeftOut() {
        NextSessionKey fwd = new NextSessionKey(KEY_DATA, 3, false, false);
        String line = RatchetSKM.sendingKeysLine("NSR/1", fwd, null);
        assertFalse(line, line.contains("Reverse"));
        assertFalse(line, line.endsWith(" "));
        line = RatchetSKM.sendingKeysLine("NSR/1", null, fwd);
        assertFalse(line, line.contains("Forward"));
        assertFalse(line, line.endsWith(" "));
    }

    /**
     * <p>One arrow, pointing at what the router did, with the keys after it as
     * segments - and no brackets anywhere, which is what makes the key
     * fingerprints links to nothing.
     */
    @Test
    public void testLineCarriesOneArrowAndNoBrackets() {
        NextSessionKey fwd = new NextSessionKey(KEY_DATA, 3, false, false);
        NextSessionKey rev = new NextSessionKey(KEY_DATA, 4, true, false);
        String line = RatchetSKM.sendingKeysLine("NSR/1", fwd, rev);
        assertEquals(line, 1, line.split("->", -1).length - 1);
        assertFalse(line, line.endsWith("->"));
        assertFalse(line, line.contains("["));
        assertFalse(line, line.contains("]"));
    }

    /**
     * <p>Pull the fingerprint out of a segment, between the label and the key id.
     *
     * @param seg the segment built by keyFingerprint
     * @return the fingerprint text
     */
    private static String fingerprintOf(String seg) {
        int start = seg.indexOf(": ");
        int end = seg.lastIndexOf(" ID: ");
        assertTrue("no fingerprint in " + seg, start > 0 && end > start);
        return seg.substring(start + 2, end);
    }
}
