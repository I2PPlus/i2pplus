package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.data.PublicKey;

/**
 * What the ratchet says about the handshakes it runs.
 *
 * <p>The handshake lines put the handshake state's identity hash in square
 * brackets - the one form the console log viewer reads as a truncated hash - and
 * aimed their arrows at the peer, which is the subject of the line rather than
 * what happened to it. The completion lines said "NSR" and "ES", abbreviations a
 * reader at 3am has no way to expand, and the tag lines printed the whole
 * eight-byte session tag, which is the symmetric key of one message, into a log
 * the console shows to anyone who can open the router.
 *
 * @since 0.9.72+
 */
public class RatchetSKMHandshakeLineTest {

    /**
     * Runs the cases. The helpers under test are static and take the key, the
     * handshake id and the tag directly, so no session or context is needed.
     */
    public RatchetSKMHandshakeLineTest() {
    }

    /** A key whose bytes are a pattern, so its Base 64 prefix is predictable. */
    private static final PublicKey KEY = makeKey();

    /**
     * Builds an ElGamal 2048 key, the length that type requires.
     *
     * @return the key, non-null
     */
    private static PublicKey makeKey() {
        byte[] data = new byte[256];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7 + 1);}
        return new PublicKey(EncType.ELGAMAL_2048, data);
    }

    /**
     * The peer label is a fixed twelve-character Base 64 prefix with no brackets
     * and no ellipsis: a bracketed short string is what the console linkifier
     * turns into a router link, and a ratchet key is neither a router nor a
     * lease set, while the prefix never changes length.
     */
    @Test
    public void thePeerLabelIsTwelveCharactersWithNoBracketsOrEllipsis() {
        String label = RatchetSKM.peerKeyLabel(KEY);
        assertEquals(12, label.length());
        assertFalse(label, label.contains("["));
        assertFalse(label, label.contains("]"));
        assertFalse(label, label.contains("..."));
        assertTrue(KEY.toBase64(), KEY.toBase64().startsWith(label));
    }

    /**
     * A missing key is named in words, not as the reference "null" the old
     * helper returned.
     */
    @Test
    public void aMissingKeyIsNamedUnknown() {
        assertEquals("unknown", RatchetSKM.peerKeyLabel(null));
    }

    /**
     * The line for a NewSession we accepted names the peer and the handshake,
     * and the arrow points at what the router did, not at the peer.
     */
    @Test
    public void theOpeningLineNamesThePeerAndTheHandshake() {
        String line = RatchetSKM.sessionOpenedLine(KEY, 123456789);
        assertTrue(line, line.startsWith("New session as Bob -> Opened it * Peer: "));
        assertTrue(line, line.contains("* Handshake: 123456789"));
        assertFalse(line, line.contains("[123456789]"));
        assertFalse(line, line.contains("outbound session"));
    }

    /**
     * The refused duplicate says it was refused - the old line named the
     * situation ("Duplicate outbound session") without saying what the router
     * did about it.
     */
    @Test
    public void aDuplicateSaysItWasRefused() {
        String line = RatchetSKM.sessionDuplicateLine(KEY, 42);
        assertTrue(line, line.startsWith("New session as Bob -> Refused it"));
        assertTrue(line, line.contains("* Peer: " + RatchetSKM.peerKeyLabel(KEY)));
    }

    /**
     * The line for a second NewSession we sent counts the sessions already
     * waiting for that peer, under a key a reader can parse.
     */
    @Test
    public void theQueuedLineCountsTheSessionsWaiting() {
        String line = RatchetSKM.sessionQueuedLine(KEY, 42, 3);
        assertTrue(line, line.startsWith("New session as Alice -> Queued it"));
        assertTrue(line, line.contains("* Sessions waiting: 3"));
        assertFalse(line, line.contains("Total pending"));
    }

    /**
     * A completed handshake spells out the NextSessionReply - "NSR" is not
     * expandable by a reader with no source open.
     */
    @Test
    public void theCompletionLineSpellsOutTheReply() {
        String line = RatchetSKM.handshakeDoneLine(true, KEY, 42, 42);
        assertTrue(line, line.startsWith("Handshake completed as Bob -> Sent the NextSessionReply"));
        assertFalse(line, line.contains("NSR"));
    }

    /**
     * As Alice the handshake state is cloned, so the line names both the state
     * it grew out of and the one it became.
     */
    @Test
    public void theAliceCompletionNamesBothHandshakes() {
        String line = RatchetSKM.handshakeDoneLine(false, KEY, 43, 42);
        assertTrue(line, line.startsWith("Handshake completed as Alice -> Received the NextSessionReply"));
        assertTrue(line, line.contains("* Handshake: 42 now 43"));
        assertFalse(line, line.contains("NSR"));
    }

    /**
     * The tag is named by an eight-character fingerprint, never by the whole
     * tag: the tag is the symmetric key of one message, and its Base 64 is only
     * twelve characters, so the old line printed the key itself.
     */
    @Test
    public void theTagIsNamedByAFingerprintNotTheWholeTag() {
        byte[] data = new byte[RatchetSessionTag.LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i + 1);}
        RatchetSessionTag tag = new RatchetSessionTag(data);
        String fp = RatchetSKM.tagFingerprint(tag);
        assertEquals(10, fp.length());
        assertTrue(fp, fp.startsWith("["));
        assertTrue(fp, fp.endsWith("]"));
        String whole = tag.toBase64();
        assertTrue(whole, whole.length() > 8);
        assertFalse(fp, fp.contains(whole));
    }

    /**
     * Every handshake line carries exactly one arrow, pointing at words, with
     * the values after it as segments.
     */
    @Test
    public void everyLineCarriesOneArrow() {
        String[] lines = {RatchetSKM.sessionOpenedLine(KEY, 1),
                          RatchetSKM.sessionDuplicateLine(KEY, 1),
                          RatchetSKM.sessionQueuedLine(KEY, 1, 2),
                          RatchetSKM.sessionFirstLine(KEY, 1),
                          RatchetSKM.handshakeDoneLine(true, KEY, 1, 1),
                          RatchetSKM.handshakeDoneLine(false, KEY, 2, 1)};
        for (String line : lines) {
            assertEquals(line, 1, line.split("->", -1).length - 1);
            assertFalse(line, line.endsWith("->"));
            assertTrue(line, line.contains("* Peer: "));
        }
    }
}
