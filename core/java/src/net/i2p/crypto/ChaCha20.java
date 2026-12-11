package net.i2p.crypto;

// License: MIT. See docs/LICENSES.md

import com.southernstorm.noise.crypto.chacha20.ChaChaCore;

import java.util.Arrays;

import net.i2p.data.DataHelper;

/**
 * <p>ChaCha20, wrapper around Noise ChaChaCore.
 * RFC 7539.
 *
 * @since 0.9.39
 */
public final class ChaCha20 {

    /**
     * <p>Number of 32-bit words in a ChaCha20 state block.
     *
     * @since 0.9.71+
     */
    private static final int STATE_WORDS = 16;

    /**
     * <p>Per-thread scratch pair: {@code [0]} is the input state block,
     * {@code [1]} is the keystream block.
     * <p>
     * Both arrays are strictly internal - they never escape
     * {@link #encrypt(byte[], byte[], int, byte[], int, byte[], int, int)},
     * so no caller can retain or observe them, and a thread-confined instance
     * is safe. Reentry is impossible: the only callees are
     * {@link ChaChaCore} statics and {@link DataHelper#fromLongLE}, all of
     * which are leaf code with no callbacks back into this class.
     * <p>
     * This saves two 128-byte allocations per call; SSU2 protects 2-5 header
     * blocks per packet and NTCP2/LS2 do the same per session.
     *
     * @since 0.9.71+
     */
    private static final ThreadLocal<int[][]> _SCRATCH =
            ThreadLocal.withInitial(() -> new int[2][STATE_WORDS]);

    /** <p>Utility class, not intended for instantiation. */
    private ChaCha20() {}

    /**
     * <p>Encrypt from plaintext to ciphertext.
     *
     * @param key first 32 bytes used as the key
     * @param iv first 12 bytes used as the iv
     * @param plaintext the plaintext to encrypt
     * @param plaintextOffset offset in plaintext
     * @param ciphertext the ciphertext output buffer
     * @param ciphertextOffset offset in ciphertext
     * @param length number of bytes to encrypt
     */
    public static void encrypt(byte[] key, byte[] iv, byte[] plaintext, int plaintextOffset, byte[] ciphertext, int ciphertextOffset, int length) {
        encrypt(key, iv, 0, plaintext, plaintextOffset, ciphertext, ciphertextOffset, length);
    }

    /**
     * <p>Encrypt from plaintext to ciphertext.
     *
     * @param key first 32 bytes used as the key
     * @param iv first 12 bytes starting at ivOffset used as the iv
     * @param ivOffset offset into iv array
     * @param plaintext the plaintext input buffer
     * @param plaintextOffset offset into plaintext buffer
     * @param ciphertext the ciphertext output buffer
     * @param ciphertextOffset offset into ciphertext buffer
     * @param length the number of bytes to encrypt
     * @since 0.9.54
     */
    public static void encrypt(byte[] key, byte[] iv, int ivOffset, byte[] plaintext, int plaintextOffset, byte[] ciphertext, int ciphertextOffset, int length) {
        if (length <= 0) return;
        int[][] scratch = _SCRATCH.get();
        int[] input = scratch[0];
        int[] output = scratch[1];
        ChaChaCore.initKey256(input, key, 0);
        input[12] = 1;
        input[13] = (int) DataHelper.fromLongLE(iv, ivOffset, 4);
        input[14] = (int) DataHelper.fromLongLE(iv, ivOffset + 4, 4);
        input[15] = (int) DataHelper.fromLongLE(iv, ivOffset + 8, 4);
        while (length > 0) {
            int tempLen = 64;
            if (tempLen > length) {
                tempLen = length;
            }
            ChaChaCore.hash(output, input);
            ChaChaCore.xorBlock(plaintext, plaintextOffset, ciphertext, ciphertextOffset, tempLen, output);
            if (++(input[12]) == 0) {
                ++(input[13]);
            }
            plaintextOffset += tempLen;
            ciphertextOffset += tempLen;
            length -= tempLen;
        }
        // Wipe the key schedule and keystream from the reused scratch so they
        // do not linger on the thread past this operation. The next call
        // re-initializes via ChaChaCore.initKey256 anyway.
        Arrays.fill(input, 0);
        Arrays.fill(output, 0);
    }

    /**
     * <p>Encrypt from ciphertext to plaintext.
     *
     * @param key first 32 bytes used as the key
     * @param iv first 12 bytes used as the iv
     * @param ciphertext the ciphertext to decrypt
     * @param ciphertextOffset offset in ciphertext
     * @param plaintext the plaintext output buffer
     * @param plaintextOffset offset in plaintext
     * @param length number of bytes to decrypt
     */
    public static void decrypt(byte[] key, byte[] iv, byte[] ciphertext, int ciphertextOffset, byte[] plaintext, int plaintextOffset, int length) {
        // it's symmetric!
        encrypt(key, iv, 0, ciphertext, ciphertextOffset, plaintext, plaintextOffset, length);
    }

    /**
     * <p>Encrypt from ciphertext to plaintext.
     *
     * @param key first 32 bytes used as the key
     * @param iv first 12 bytes starting at ivOffset used as the iv
     * @param ivOffset offset into iv array
     * @param ciphertext the ciphertext to decrypt
     * @param ciphertextOffset offset in ciphertext
     * @param plaintext the plaintext output buffer
     * @param plaintextOffset offset in plaintext
     * @param length number of bytes to decrypt
     * @since 0.9.54
     */
    public static void decrypt(byte[] key, byte[] iv, int ivOffset, byte[] ciphertext, int ciphertextOffset, byte[] plaintext, int plaintextOffset, int length) {
        // it's symmetric!
        encrypt(key, iv, ivOffset, ciphertext, ciphertextOffset, plaintext, plaintextOffset, length);
    }
}
