package net.i2p.data.i2np;

/**
 * <p>Small records.
 * 218 bytes.
 * Preliminary, see proposal 157.
 * <p>
 * Note that these are layer-encrypted and layer-decrypted in-place.
 * Do not cache.
 *
 * @since 0.9.49
 */
public class ShortEncryptedBuildRecord extends EncryptedBuildRecord {

    /** <p>Record data size in bytes. */
    public final static int LENGTH = ShortTunnelBuildMessage.SHORT_RECORD_SIZE;

    /**
     * <p>Encrypted record with the given data.
     *
     * @param data the layer-encrypted record bytes, LENGTH long or null
     * @throws IllegalArgumentException if data is not correct length (null is ok)
     */
    public ShortEncryptedBuildRecord(byte[] data) {
        super(data);
    }

    /** <p>Record size in bytes. */
    @Override
    public int length() {
        return LENGTH;
    }
}
