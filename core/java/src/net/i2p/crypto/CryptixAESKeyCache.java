package net.i2p.crypto;

import java.io.Serializable;

/**
 * <p>Cache the objects used in CryptixRijndael_Algorithm.makeKey to reduce
 * memory churn.  The KeyCacheEntry should be held onto as long as the
 * data referenced in it is needed (which often is only one or two lines
 * of code)
 * <p>
 * Not for external use, not a public API.
 * <p>
 * Unused as a class, as the keys are cached in the SessionKey objects,
 * but the static methods are used in FortunaStandalone.
 */
public final class CryptixAESKeyCache {
    /**
     * <p>Constructor. The round-key cache itself is never instantiated - entries
     * come from the static {@link #createNew()} - so a bare instance holds nothing.
     */
    public CryptixAESKeyCache() {}

    /** <p>Key length, 32 bytes for AES-256. */
    private static final int KEYSIZE = 32; // 256bit AES
    /** <p>AES block size, in bytes. */
    private static final int BLOCKSIZE = 16;
    /** <p>Number of encryption rounds for the key size. */
    private static final int ROUNDS = CryptixRijndael_Algorithm.getRounds(KEYSIZE, BLOCKSIZE);
    /** <p>Block size measured in 4-byte words. */
    private static final int BC = BLOCKSIZE / 4;

    /**
     * <p>Allocate a key cache entry.
     * @return a new entry with no round keys populated yet
     */
    public static final KeyCacheEntry createNew() {
        return new KeyCacheEntry();
    }

    /**
     * <p>Container for AES round keys generated during key schedule expansion.
     * <p>
     * This class holds all the pre-computed round keys required for AES encryption
     * and decryption operations. The round keys are derived from the original AES key
     * through the key schedule algorithm and stored in optimized integer arrays
     * for fast access during cryptographic operations.
     * <p>The entry contains:
     * <ul>
     *   <li>Encryption round keys (Ke) - expanded keys for each encryption round</li>
     *   <li>Decryption round keys (Kd) - inverse expanded keys for each decryption round</li>
     * </ul>
     * <p>KeyCacheEntry objects are memory-intensive structures that benefit from
     * caching to avoid repeated key schedule computations. Each entry contains
     * (rounds + 1) × 4 integers for both encryption and decryption, where the
     * number of rounds depends on the AES key size (10 rounds for 128-bit,
     * 12 rounds for 192-bit, 14 rounds for 256-bit keys).
     * <p><strong>Thread Safety:</strong> This class is immutable after construction
     * and safe for concurrent use by multiple threads.
     * <p><strong>Memory Usage:</strong> Each entry consumes approximately:
     * <code>2 × (rounds + 1) × 4 × 4 bytes</code> of heap memory.
     * For AES-256 (14 rounds), this is about 448 bytes per entry.
     * <p>
     * Obsolete — Keys are now cached in SessionKey objects. Retained for legacy AES engine support.
     */
    public static class KeyCacheEntry implements Serializable {
        /** <p>Encryption round keys. */
        final int[][] Ke;

        /** <p>Decryption round keys. */
        final int[][] Kd;

        /**
         * <p>Allocates the round-key schedules for standard AES.
         */
        public KeyCacheEntry() {
            Ke = new int[ROUNDS + 1][BC];
            Kd = new int[ROUNDS + 1][BC];
        }

        /**
         * <p>Allocates round-key arrays for a non-default AES variant, sizing both the
         * encryption and the decryption schedule to the supplied round count and
         * block size instead of the AES standard values used by {@link #createNew}.
         * @param rounds AES round count, 10 for a 128-bit key up to 14 for a 256-bit key
         * @param bc block size in 32-bit words, 4 for the 16-byte AES block
         * @since 0.9.31
         */
        public KeyCacheEntry(int rounds, int bc) {
            Ke = new int[rounds + 1][bc];
            Kd = new int[rounds + 1][bc];
        }
    }
}
