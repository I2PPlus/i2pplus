package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;

/**
 * <p>What the ECIES/AEAD engine says when a message will not decrypt.
 *
 * <p>The failure line ran at info - 1,397 records in ten minutes on a router
 * with a muxed session key manager, where it is the expected outcome of a
 * message addressed to a different key manager - and joined its values with a
 * space, so "Type: X Data size: N" read as one value, and put the minimum size
 * in a parenthetical with no unit on the value beside it. The failure is already
 * counted by the frequency stat {@code crypto.eciesAEAD.decryptFailed}.
 *
 * @since 0.9.72+
 */
public class ECIESDecryptFailureLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static and take the sizes
     * directly, so no engine or key is needed.
     */
    public ECIESDecryptFailureLineTest() {
    }

    /** <p>The key type the line names. */
    private static final EncType TYPE = EncType.ELGAMAL_2048;

    /**
     * <p>Each value is its own segment on the house separator - the old line ran
     * them together with a single space.
     */
    @Test
    public void eachValueIsItsOwnSegment() {
        String line = ECIESAEADEngine.decryptFailedLine(true, TYPE, 456, 123);
        assertTrue(line, line.contains("* Type: " + TYPE));
        assertTrue(line, line.contains("* Data size: 456 bytes"));
        assertTrue(line, line.contains("* Minimum: 123 bytes"));
        assertFalse(line, line.contains("Type: " + TYPE + " Data size"));
    }

    /**
     * <p>The line names what was being decrypted and says the payload did not
     * decrypt - the outcome, not the bare word "failure".
     */
    @Test
    public void theLineSaysWhatWasBeingDecrypted() {
        String line = ECIESAEADEngine.decryptFailedLine(true, TYPE, 456, 123);
        assertTrue(line, line.startsWith("ECIES decryption of a NewSession failed -> The payload did not decrypt"));
        line = ECIESAEADEngine.decryptFailedLine(false, TYPE, 456, 123);
        assertTrue(line, line.startsWith("ECIES decryption of a NewSession or LeaseSet failed ->"));
    }

    /**
     * <p>A payload too short to attempt is a different finding, and says so in
     * words instead of the old "too small (N bytes) ... (minimum is M ...)" with
     * two parentheticals.
     */
    @Test
    public void aTooSmallPayloadSaysSoInWords() {
        String line = ECIESAEADEngine.decryptTooSmallLine(TYPE, 40, 123);
        assertTrue(line, line.startsWith("ECIES decryption of a NewSession failed -> The payload is too small"));
        assertTrue(line, line.contains("* Data size: 40 bytes"));
        assertTrue(line, line.contains("* Minimum: 123 bytes"));
        assertFalse(line, line.contains("(minimum"));
        assertFalse(line, line.contains("bytes)"));
    }

    /**
     * <p>Both sizes carry their unit - a bare number is not a measurement, and the
     * old line printed the minimum with none.
     */
    @Test
    public void everySizeCarriesItsUnit() {
        String line = ECIESAEADEngine.decryptFailedLine(true, TYPE, 456, 123);
        assertEquals(2, line.split(" bytes", -1).length - 1);
    }

    /**
     * <p>One arrow per line, pointing at the reason, with the measurements after it
     * on a continuation line.
     */
    @Test
    public void theArrowPointsAtTheReason() {
        String line = ECIESAEADEngine.decryptTooSmallLine(TYPE, 40, 123);
        assertEquals(line, 1, line.split("->", -1).length - 1);
        String[] parts = line.split("\n");
        assertEquals(2, parts.length);
        assertTrue(parts[0], parts[0].contains("-> The payload is too small"));
        assertTrue(parts[1], parts[1].startsWith("* "));
    }

    /**
     * <p>Neither emitted line runs past the log budget.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String[] lines = {ECIESAEADEngine.decryptFailedLine(false, EncType.ECIES_X25519, 123456, 98765),
                          ECIESAEADEngine.decryptTooSmallLine(EncType.ECIES_X25519, 123456, 98765)};
        for (String line : lines) {
            for (String part : line.split("\n")) {
                assertTrue(part + " (" + part.length() + ")", part.length() <= 100);
            }
        }
    }
}
