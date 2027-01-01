package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.SigType;

/**
 * <p>The rows a streaming packet writes when its signature cannot be trusted.
 * <p>The verification row printed the words {@code SigningPublicKey} twice - once in its own
 * sentence, once at the head of the key's text - and ran 110 columns on a live router with the
 * packet description glued to the key with no separator. The other two rows named their sizes in
 * prose and said "Signature failed" for a malformed option block, a type mismatch and a bad key
 * alike, so a reader could not tell a broken packet from a spoofed one.
 *
 * @since 0.9.72+
 */
public class PacketSignatureRowTest {

    /**
     * <p>A fixture group for the packet signature rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PacketSignatureRowTest() {}

    /**
     * <p>The packet description as {@code formatAsString()} writes it for the live row.
     *
     * @return the description, never null
     */
    private static String packet() {
        return "[Stream Kl0FlA/PtqSSA] [2] * Flags: ACK * Data: 120 bytes";
    }

    /**
     * <p>The live fixture: an Ed25519 key whose own text opens with the class name. The key is
     * labelled once, the packet is a segment of its own, and every line sits inside the page.
     */
    @Test
    public void theMeasuredVerificationRowFitsThePage() {
        String row = Packet.signatureFailRow(
                "SigningPublicKey EdDSA_SHA512_Ed25519 d3daPw", packet());
        assertFalse(row, row.contains("SigningPublicKey SigningPublicKey"));
        assertTrue(row, row.contains("Key: SigningPublicKey EdDSA_SHA512_Ed25519 d3daPw"));
        assertTrue(row, row.contains("[Stream Kl0FlA/PtqSSA]"));
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>A type mismatch and a bad key are different findings: the first says the packet is
     * malformed, the second that the sender is not who it claims.
     */
    @Test
    public void aMalformedPacketIsNotReportedAsABadKey() {
        String type = Packet.signatureTypeRow("sigtype mismatch", packet());
        String key = Packet.signatureFailRow("EdDSA_SHA512_Ed25519 d3daPw", packet());
        assertTrue(type, type.startsWith("Signature type in a received packet"));
        assertTrue(key, key.startsWith("Signature on a received packet"));
        assertFalse(type, type.equals(key));
    }

    /**
     * <p>The rebuild failure carries both sizes as measurements, not as a sentence about
     * how many bytes were written for how many option bytes.
     */
    @Test
    public void theRebuildFailureCarriesBothSizes() {
        String row = Packet.optionBlockRow(SigType.EdDSA_SHA512_Ed25519, 64, 40, 52, packet());
        assertTrue(row, row.contains("Signature: EdDSA_SHA512_Ed25519 over 64 bytes"));
        assertTrue(row, row.contains("Rebuilt: 40 of 52 bytes"));
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }
}
