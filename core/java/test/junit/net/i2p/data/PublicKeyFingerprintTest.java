package net.i2p.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;

/**
 * <p>How a public key is named in a log line. The routers used to print the first
 * six characters of a key's Base 64 in square brackets, and the console log
 * viewer turns any bracketed six characters into a link to a router and any
 * bracketed eight into a link to a lease set - so every key in a log line was a
 * link to an object that does not exist, and the reader had no way to tell the
 * key from a hash.
 *
 * @since 0.9.72+
 */
public class PublicKeyFingerprintTest {

    /**
     * <p>Runs the cases. The helper under test is a method on the key itself, so no
     * context or key manager is needed.
     */
    public PublicKeyFingerprintTest() {
    }

    /**
     * <p>Builds an ElGamal 2048 key from a pattern, so its Base 64 is predictable.
     *
     * @return a key of the length {@link EncType#ELGAMAL_2048} requires, non-null
     */
    private static PublicKey elgKey() {
        byte[] data = new byte[256];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7 + 1);}
        return new PublicKey(EncType.ELGAMAL_2048, data);
    }

    /**
     * <p>The fingerprint is eight characters of the key's Base 64 - enough to match
     * one key across lines and to see that two keys differ - and never the whole
     * 344-character key.
     */
    @Test
    public void theFingerprintIsEightCharactersOfTheBase64() {
        PublicKey key = elgKey();
        String whole = key.toBase64();
        assertEquals(344, whole.length());
        String fp = key.fingerprint();
        assertEquals(8, fp.length());
        assertTrue(whole, whole.startsWith(fp));
        assertFalse(fp, fp.contains(whole));
    }

    /**
     * <p>No brackets: the console log viewer parses a bracketed six or eight
     * characters as a router or a lease set and links it, and a public key is
     * neither.
     */
    @Test
    public void theFingerprintCarriesNoBrackets() {
        String fp = elgKey().fingerprint();
        assertFalse(fp, fp.contains("["));
        assertFalse(fp, fp.contains("]"));
    }

    /**
     * <p>A key with no data has nothing to fingerprint, so it is named in words
     * rather than throwing or printing the reference.
     */
    @Test
    public void aKeyWithNoDataIsNamedInWords() {
        PublicKey key = new PublicKey();
        assertNull(key.getData());
        assertEquals("no key", key.fingerprint());
    }

    /**
     * <p>Two keys over the same bytes name themselves the same way, so a reader can
     * follow one peer across a session's lines.
     */
    @Test
    public void theFingerprintIsStable() {
        assertEquals(elgKey().fingerprint(), elgKey().fingerprint());
    }

    /**
     * <p>Keys that differ in their leading bytes get different fingerprints - the
     * Base 64 prefix is what separates them, which is the point of printing one.
     */
    @Test
    public void differentKeysGetDifferentFingerprints() {
        byte[] one = new byte[256];
        byte[] two = new byte[256];
        one[0] = 1;
        two[1] = 1;
        String fp1 = new PublicKey(EncType.ELGAMAL_2048, one).fingerprint();
        String fp2 = new PublicKey(EncType.ELGAMAL_2048, two).fingerprint();
        assertFalse(fp1 + " == " + fp2, fp1.equals(fp2));
    }
}
