package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.crypto.EncType;
import net.i2p.data.i2np.EncryptedBuildRecord;
import net.i2p.data.i2np.ShortEncryptedBuildRecord;
import org.junit.Test;

/**
 * <p>Which build key types can answer a short build message.
 *
 * <p>A short build message (proposal 152) carries short records, and only an
 * ECIES build key decrypts one. The ElGamal layout reads a 528-byte record out of
 * the 218-byte short record, so before this check a peer that sent a short build
 * to a router still holding an ElGamal or DSA build key walked off the end of an
 * array, and the {@code DataFormatException} the decrypt caller handles was never
 * reached: the exception escaped the build path instead of the request being
 * dropped.
 *
 * @since 0.9.72+
 */
public class BuildShortRecordForKeyTest {

    /**
     * <p>Builds nothing - the decision under test takes no state.
     */
    public BuildShortRecordForKeyTest() {
    }

    /**
     * <p>The premise the check rests on: a short record really is shorter than the
     * record an ElGamal build key reads, so the two cannot be mixed.
     */
    @Test
    public void aShortRecordIsShorterThanAnElGamalRecord() {
        assertTrue(ShortEncryptedBuildRecord.LENGTH < EncryptedBuildRecord.LENGTH);
        assertEquals(218, ShortEncryptedBuildRecord.LENGTH);
        assertEquals(528, EncryptedBuildRecord.LENGTH);
    }

    /** <p>A short message for an ECIES build key is answered, not refused.</p> */
    @Test
    public void anECIESKeyAnswersAShortBuild() {
        assertFalse(BuildMessageProcessor.refusedByKeyType(true, EncType.ECIES_X25519));
    }

    /** <p>A short message for an ElGamal build key is refused.</p> */
    @Test
    public void anElGamalKeyRefusesAShortBuild() {
        assertTrue(BuildMessageProcessor.refusedByKeyType(true, EncType.ELGAMAL_2048));
    }

    /**
     * <p>A short message is refused for every other build key type as well: the
     * decrypt path has one short-record branch, the ECIES one, so an EC or a
     * post-quantum key cannot read it either.
     */
    @Test
    public void everyOtherKeyTypeRefusesAShortBuild() {
        assertTrue(BuildMessageProcessor.refusedByKeyType(true, EncType.EC_P256));
        assertTrue(BuildMessageProcessor.refusedByKeyType(true, EncType.MLKEM768_X25519));
    }

    /**
     * <p>An ordinary build message is not refused for any key type - the check is
     * about the record size, not the key, and ElGamal is exactly what the long
     * record format was built for.
     */
    @Test
    public void aLongBuildIsNeverRefused() {
        assertFalse(BuildMessageProcessor.refusedByKeyType(false, EncType.ELGAMAL_2048));
        assertFalse(BuildMessageProcessor.refusedByKeyType(false, EncType.ECIES_X25519));
        assertFalse(BuildMessageProcessor.refusedByKeyType(false, EncType.MLKEM768_X25519));
    }
}
