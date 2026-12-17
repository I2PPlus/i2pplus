package net.i2p.data.i2np;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;

import net.i2p.crypto.EncType;
import net.i2p.data.DataFormatException;
import net.i2p.data.PrivateKey;
import net.i2p.router.RouterContext;
import org.junit.Test;

/**
 * <p>A short build record handed to an ElGamal build key.
 *
 * <p>The decrypting constructor is documented to throw {@link DataFormatException}
 * when the record cannot be decrypted, and its caller relies on that: it catches
 * it, logs, and tries the next record. But the ElGamal branch copies 512 bytes of
 * ciphertext out of the record, and a short record holds 218 bytes in total, so
 * the copy ran past the end of the array and threw an unchecked
 * IndexOutOfBoundsException straight through the caller's catch.
 *
 * @since 0.9.72+
 */
public class BuildRequestRecordShortRecordTest {

    /**
     * <p>Builds nothing - the record and the key are built in each test.
     */
    public BuildRequestRecordShortRecordTest() {
    }

    /**
     * <p>An ElGamal build key, the kind an upgraded install can still be holding.
     *
     * @return a private key of the ElGamal type, with zero key material
     */
    private static PrivateKey elGamalKey() {
        return new PrivateKey(EncType.ELGAMAL_2048, new byte[EncType.ELGAMAL_2048.getPrivkeyLen()]);
    }

    /**
     * <p>A short build record of the size a short build message carries.
     *
     * @return a record of {@link ShortEncryptedBuildRecord#LENGTH} bytes
     */
    private static ShortEncryptedBuildRecord shortRecord() {
        return new ShortEncryptedBuildRecord(new byte[ShortEncryptedBuildRecord.LENGTH]);
    }

    /**
     * <p>A short record for an ElGamal key is reported as the decrypt failure the
     * caller handles, and the reason says what arrived and what was asked for.
     */
    @Test
    public void aShortRecordForAnElGamalKeyIsADecryptFailure() {
        RouterContext ctx = mock(RouterContext.class);
        try {
            new BuildRequestRecord(ctx, elGamalKey(), shortRecord());
            fail("a short record cannot be decrypted with an ElGamal key");
        } catch (DataFormatException dfe) {
            String msg = dfe.getMessage();
            assertTrue("the reason should name both sides: " + msg,
                       msg != null && msg.contains("Short") && msg.contains("ElGamal"));
        }
    }

    /**
     * <p>The check is about the record size, not about ElGamal keys in general: a
     * full-length record gets past it and on to the decryption itself, which is
     * where a mock context takes over.
     */
    @Test
    public void aFullRecordForAnElGamalKeyGetsPastTheCheck() {
        RouterContext ctx = mock(RouterContext.class);
        EncryptedBuildRecord rec = new EncryptedBuildRecord(new byte[EncryptedBuildRecord.LENGTH]);
        try {
            new BuildRequestRecord(ctx, elGamalKey(), rec);
        } catch (DataFormatException dfe) {
            String msg = dfe.getMessage();
            assertTrue("a full record is not refused as short: " + msg,
                       msg == null || !msg.contains("Short"));
        } catch (RuntimeException re) {
            // reached the engine, which the mock does not provide - as expected
        }
    }

    /**
     * <p>The check sits in the ElGamal branch only: a short record sent to an
     * ECIES build key is the normal case, and it goes on to the handshake rather
     * than being refused as short.
     */
    @Test
    public void aShortRecordForAnECIESKeyIsNotRefusedAsShort() {
        RouterContext ctx = mock(RouterContext.class);
        PrivateKey key = new PrivateKey(EncType.ECIES_X25519, new byte[EncType.ECIES_X25519.getPrivkeyLen()]);
        try {
            new BuildRequestRecord(ctx, key, shortRecord());
        } catch (DataFormatException dfe) {
            String msg = dfe.getMessage();
            assertTrue("an ECIES key is not refused for a short record: " + msg,
                       msg == null || !msg.contains("Short"));
        } catch (RuntimeException re) {
            // reached the handshake, which the mock does not provide - as expected
        }
    }
}
