package net.i2p.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * No warranty of any kind, either expressed or implied.
 */

import net.i2p.data.SimpleDataStructure;

/**
 * <p>SHA-384 secure hash algorithm implementation.
 * <p>
 * This class provides the SHA-384 hash algorithm as specified in FIPS PUB 180-4,
 * producing a 48-byte (384-bit) message digest. SHA-384 is part of the
 * SHA-2 family and offers higher security than SHA-256 with similar performance.
 * <p>Common uses in I2P include:</p>
 * <ul>
 *   <li>Enhanced security requirements for sensitive data</li>
 *   <li>Digital signature generation with longer hash outputs</li>
 *   <li>Cryptographic key derivation and verification</li>
 * </ul>
 *
 * @since 0.9.8
 */
public class Hash384 extends SimpleDataStructure {

    /** <p>48 bytes. */
    public static final int HASH_LENGTH = 48;

    /**
     * <p>Hash384.
     */
    public Hash384() {
        super();
    }

    /**
     * <p>IllegalArgumentException if data is not correct length (null is ok).
     * @param data the 48-byte digest to store, or null for an uninitialized hash
     * @throws IllegalArgumentException if data is not correct length (null is ok)
     */
    public Hash384(byte[] data) {
        super(data);
    }

    /**
     * <p>Hash length in bytes.
     * @return the hash length in bytes
     */
    @Override
    public int length() {
        return HASH_LENGTH;
    }
}
