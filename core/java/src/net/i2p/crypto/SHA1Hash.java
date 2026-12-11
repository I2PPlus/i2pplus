package net.i2p.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.io.InputStream;
import net.i2p.data.DataFormatException;
import net.i2p.data.SimpleDataStructure;

/**
 * <p>I2P data structure for SHA-1 hash values.
 * <p>
 * This class provides a SimpleDataStructure wrapper for 20-byte SHA-1 hashes
 * used throughout I2P for data integrity and identification purposes.
 * It extends SimpleDataStructure to support I2P's serialization framework
 * and provides efficient caching of hash codes.
 * <p>Common uses include:</p>
 * <ul>
 *   <li>Router and destination identifiers</li>
 *   <li>Message integrity verification</li>
 *   <li>Data structure indexing and lookup</li>
 * </ul>
 *
 * @since 0.8.1
 */
@SuppressWarnings({"PMD.OverrideBothEqualsAndHashcode", "checkstyle:EqualsHashCode"})
public class SHA1Hash extends SimpleDataStructure {
    /** <p>Hash of the data, computed on demand and then kept. */
    private int _cachedHashCode;

    /**
     * <p>Number of bytes in a SHA-1 hash.
     */
    public static final int HASH_LENGTH = SHA1.HASH_LENGTH;

    /**
     * <p>Create an empty SHA-1 hash (data is null).
     * @since 0.9.9
     */
    public SHA1Hash() {
        super();
    }

    /**
     * <p>Create a SHA-1 hash from the given data.
     *
     * @param data the 20-byte SHA-1 hash data
     * @throws IllegalArgumentException if data is not 20 bytes (null is ok)
     */
    public SHA1Hash(byte[] data) {
        super(data);
    }

    /**
     * <p>Length of a SHA-1 hash.
     * @return 20, the hash length in bytes
     */
    @Override
    public int length() {
        return HASH_LENGTH;
    }

    /**
     * <p>IllegalArgumentException if data is not 20 bytes (null is ok).
     * @throws IllegalArgumentException if data is not 20 bytes (null is ok)
     */
    @Override
    public void setData(byte[] data) {
        super.setData(data);
        _cachedHashCode = super.hashCode();
    }

    /**
     * <p>Read the hash data from a stream.
     */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        super.readBytes(in);
        _cachedHashCode = super.hashCode();
    }

    /** <p>A Hash is a hash, so just use the first 4 bytes for speed. */
    @Override
    public int hashCode() {
        return _cachedHashCode;
    }
}
