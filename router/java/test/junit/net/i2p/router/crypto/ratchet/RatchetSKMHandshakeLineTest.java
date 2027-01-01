package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.data.PublicKey;

/**
 * <p>What the ratchet says about the handshakes it runs.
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
     * <p>Runs the cases. The helpers under test are static and take the key, the
     * handshake id and the tag directly, so no session or context is needed.
     */
    public RatchetSKMHandshakeLineTest() {
    }

    /** <p>A key whose bytes are a pattern, so its Base 64 prefix is predictable. */
    private static final PublicKey KEY = makeKey();

    /**
     * <p>Builds an ElGamal 2048 key, the length that type requires.
     *
     * @return the key, non-null
     */
    private static PublicKey makeKey() {
        byte[] data = new byte[256];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7 + 1);}
        return new PublicKey(EncType.ELGAMAL_2048, data);
    }

    /**
     * <p>The peer label is eight characters of the key's Base 64 with no brackets
     * and no ellipsis: a bracketed short string is what the console linkifier
     * turns into a router or lease-set link, and a ratchet key is neither, while
     * the prefix never changes length. Eight is the length every other key in a
     * router log is named by, through {@link PublicKey#fingerprint()}.
     */
    @Test
    public void thePeerLabelIsEightCharactersWithNoBracketsOrEllipsis() {
        String label = RatchetSKM.peerKeyLabel(KEY);
        assertEquals(8, label.length());
        assertFalse(label, label.contains("["));
        assertFalse(label, label.contains("]"));
        assertFalse(label, label.contains("..."));
        assertTrue(KEY.toBase64(), KEY.toBase64().startsWith(label));
        assertEquals(KEY.fingerprint(), label);
    }

    /**
     * <p>A missing key is named in words, not as the reference "null" the old
     * helper returned.
     */
    @Test
    public void aMissingKeyIsNamedNoKey() {
        assertEquals("no key", RatchetSKM.peerKeyLabel(null));
    }

    /**
     * <p>The line for a NewSession we accepted names the peer and the handshake,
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
     * <p>The refused duplicate says it was refused - the old line named the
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
     * <p>The line for a second NewSession we sent counts the sessions already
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
     * <p>A completed handshake spells out the NextSessionReply - "NSR" is not
     * expandable by a reader with no source open.
     */
    @Test
    public void theCompletionLineSpellsOutTheReply() {
        String line = RatchetSKM.handshakeDoneLine(true, KEY, 42, 42);
        assertTrue(line, line.startsWith("Handshake completed as Bob -> Sent the NextSessionReply"));
        assertFalse(line, line.contains("NSR"));
    }

    /**
     * <p>As Alice the handshake state is cloned, so the line names both the state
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
     * <p>Every handshake line carries exactly one arrow, pointing at words, with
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

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Every session line sits inside the column at its widest real inputs - an
     * eight-character key fingerprint and a handshake id up to ten digits. Two of them
     * were measured over it on a live router, at 114 and 128 columns, and the refused
     * duplicate is the largest producer the ratchet has at INFO: 4,402 of those
     * over-column lines in one 5-hour ring with INFO turned on.
     */
    @Test
    public void everySessionLineFitsTheColumn() {
        String[] lines = {RatchetSKM.sessionOpenedLine(KEY, Integer.MAX_VALUE),
                          RatchetSKM.sessionDuplicateLine(KEY, Integer.MAX_VALUE),
                          RatchetSKM.sessionQueuedLine(KEY, Integer.MAX_VALUE, 9999),
                          RatchetSKM.sessionFirstLine(KEY, Integer.MAX_VALUE)};
        for (String line : lines) {
            for (String one : line.split("\n")) {
                assertTrue(line + "\nline runs " + one.length() + " chars: " + one,
                           one.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>The refused duplicate is the most frequent row of the family, and it now reads
     * on one line - the finding, the peer, and the handshake id it correlates with.
     */
    @Test
    public void theRefusedDuplicateRowHoldsOneLine() {
        String line = RatchetSKM.sessionDuplicateLine(KEY, Integer.MAX_VALUE);
        assertEquals(line, 1, line.split("\n").length);
        assertTrue(line, line.contains("* Handshake: " + Integer.MAX_VALUE));
    }

}
