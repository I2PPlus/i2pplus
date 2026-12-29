package net.i2p.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

import net.i2p.data.Base64;
import net.i2p.data.Hash;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;

/**
 * <p>Unit tests for how {@link DSAEngine} names the key and the data of a signature
 * that did not verify - {@link DSAEngine#verifyFailureMessage} and
 * {@link DSAEngine#keyFingerprint(SigningPublicKey)}.
 * <p>The line used to print the key as a bracketed six characters of Base 64. The
 * console log viewer turns a bracketed six characters into a router-info link and
 * a bracketed eight into a lease-set link, and this value is neither: it is the
 * SHA-256 of the key bytes alone, so every one of the 131 such lines one router
 * logged in 19 minutes linked to a netdb page for an object that does not exist.
 *
 * @since 0.9.72+
 */
public class DSAEngineVerifyFailureLogTest {

    /**
     * <p>Tests the wording of the signature-verification failure line.
     */
    public DSAEngineVerifyFailureLogTest() {}

    /** <p>A key of the type a modern router signs its RouterInfo with. */
    private static final SigType TYPE = SigType.EdDSA_SHA512_Ed25519;

    /**
     * <p>The fingerprint is eight characters of the Base 64 of the key's SHA-256 -
     * stable per key, so two failures naming one key can be matched, and two keys
     * are visibly different.
     */
    @Test
    public void fingerprintIsEightCharactersOfTheKeyHash() {
        byte[] key = new byte[TYPE.getPubkeyLen()];
        for (int i = 0; i < key.length; i++)
            key[i] = (byte) i;
        SigningPublicKey spk = new SigningPublicKey(TYPE);
        spk.setData(key);
        Hash hash = SHA256Generator.getInstance().calculateHash(key);
        String expected = Base64.encode(hash.getData()).substring(0, 8);
        assertEquals(expected, DSAEngine.keyFingerprint(spk));
        assertEquals(8, DSAEngine.keyFingerprint(spk).length());
    }

    /**
     * <p>The same key always fingerprints the same, and a different key does not -
     * otherwise the line cannot tell one failing peer from another.
     */
    @Test
    public void fingerprintsSeparateKeysAndRepeatForOneKey() {
        byte[] key = new byte[TYPE.getPubkeyLen()];
        Arrays.fill(key, (byte) 7);
        SigningPublicKey one = new SigningPublicKey(TYPE);
        one.setData(key);
        SigningPublicKey same = new SigningPublicKey(TYPE);
        same.setData(key);
        byte[] other = key.clone();
        other[0] = 8;
        SigningPublicKey two = new SigningPublicKey(TYPE);
        two.setData(other);
        assertEquals(DSAEngine.keyFingerprint(one), DSAEngine.keyFingerprint(same));
        assertFalse(DSAEngine.keyFingerprint(one).equals(DSAEngine.keyFingerprint(two)));
    }

    /**
     * <p>Nothing in the line is bracketed, so the log viewer cannot turn the key into
     * a link to a router or a lease set that does not exist.
     */
    @Test
    public void theFailureLineCarriesNoBrackets() {
        byte[] key = new byte[TYPE.getPubkeyLen()];
        Arrays.fill(key, (byte) 3);
        SigningPublicKey spk = new SigningPublicKey(TYPE);
        spk.setData(key);
        String msg = DSAEngine.verifyFailureMessage(TYPE, 64, spk);
        assertFalse("bracketed token links as a netdb object: " + msg, msg.indexOf('[') >= 0);
        assertFalse("bracketed token links as a netdb object: " + msg, msg.indexOf(']') >= 0);
        assertTrue(msg.indexOf("Key hash: " + DSAEngine.keyFingerprint(spk)) > 0);
    }

    /**
     * <p>The signature type names the check that failed and the size of the signed data
     * carries its unit, stated in the finding rather than on a segment of its own - a
     * live router logged 20 of these rows in 24 minutes, every one of them 64 bytes, and
     * the segment pushed the repeat tally onto a second line.
     */
    @Test
    public void theFailureLineNamesTheTypeAndUnitsTheSize() {
        byte[] key = new byte[TYPE.getPubkeyLen()];
        SigningPublicKey spk = new SigningPublicKey(TYPE);
        spk.setData(key);
        String msg = DSAEngine.verifyFailureMessage(TYPE, 64, spk);
        assertTrue(msg, msg.startsWith(TYPE.toString()));
        assertTrue(msg, msg.contains("signature over 64 bytes did not verify"));
        assertFalse("no segment for a size the finding already states: " + msg,
                    msg.contains(" * "));
    }

    /**
     * <p>The line stays on one row of the log page with the suppressor's repeat tally
     * appended - a four-digit total, well past the 131 in 19 minutes that made this
     * family a throttled one. A count too big to ride the line is re-wrapped by the
     * suppressor at a segment boundary, and this row has no segment to break at, so
     * the size has to earn its place inside the finding.
     */
    @Test
    public void theFailureLineCarriesTheTallyOnOneRow() {
        byte[] key = new byte[TYPE.getPubkeyLen()];
        SigningPublicKey spk = new SigningPublicKey(TYPE);
        spk.setData(key);
        String msg = DSAEngine.verifyFailureMessage(TYPE, 64, spk);
        String tallied = msg + Log.suppressedTally(9_999);
        assertFalse(tallied, tallied.contains("\n"));
        assertTrue(tallied.length() + " chars: " + tallied, tallied.length() <= 100);
    }

    /**
     * <p>A key with no data still produces a line. The hash of no data is null, and
     * the old code called a method on it while building the message, so the
     * failure that was being reported was replaced by a NullPointerException from
     * the logging itself.
     */
    @Test
    public void aKeyWithNoDataIsNamedAsUnknown() {
        SigningPublicKey spk = new SigningPublicKey(TYPE);
        assertEquals("unknown", DSAEngine.keyFingerprint(spk));
        String msg = DSAEngine.verifyFailureMessage(TYPE, 12, spk);
        assertNotNull(msg);
        assertTrue(msg, msg.contains("Key hash: unknown"));
    }
}
