package com.southernstorm.noise.protocol;

import com.southernstorm.noise.crypto.Poly1305;
import com.southernstorm.noise.crypto.chacha20.ChaChaCore;
import java.util.Arrays;
import javax.crypto.BadPaddingException;
import javax.crypto.ShortBufferException;

/**
 * <p>Implements the ChaChaPoly cipher for Noise.
 */
public class ChaChaPolyCipherState implements CipherState {

    /** <p>The Poly1305 MAC calculator. */
    private final Poly1305 poly;
    /** <p>Scratch words for the ChaCha20 block. */
    private final int[] input;
    /** <p>Output words of the ChaCha20 block. */
    private final int[] output;
    /** <p>The one-time key for the MAC. */
    private final byte[] polyKey;
    /** <p>The nonce counter. */
    private long n;
    /** <p>True once a key has been set. */
    private boolean haskey;
    /** <p>Copy of the initial key, debug only. */
    private byte[] initialKey;

    /** <p>Switch for the key-dump debug logs. */
    private static final boolean DEBUG = false;

    /**
     * <p>Constructs a new cipher state for the "ChaChaPoly" algorithm.
     */
    public ChaChaPolyCipherState() {
        poly = new Poly1305();
        input = new int [16];
        output = new int [16];
        polyKey = new byte [32];
        n = 0;
        haskey = false;
    }

    /**
     * <p>Copy constructor for cloning.
     *
     * @param o the cipher state to copy
     * @throws CloneNotSupportedException if cloning is not supported
     * @since 0.9.44
     */
    protected ChaChaPolyCipherState(ChaChaPolyCipherState o) throws CloneNotSupportedException {
        poly = o.poly.clone();
        input = Arrays.copyOf(o.input, o.input.length);
        output = Arrays.copyOf(o.output, o.output.length);
        polyKey = Arrays.copyOf(o.polyKey, o.polyKey.length);
        n = o.n;
        haskey = o.haskey;
        initialKey = o.initialKey;
    }

    @Override
    public void destroy() {
        poly.destroy();
        Arrays.fill(input, 0);
        Arrays.fill(output, 0);
        Noise.destroy(polyKey);
    }

    @Override
    public String getCipherName() {return "ChaChaPoly";}

    @Override
    public int getKeyLength() {return 32;}

    @Override
    public int getMACLength() {return haskey ? 16 : 0;}

    @Override
    public void initializeKey(byte[] key, int offset) {
        // Checked before ChaChaCore.initKey256() can read past the end of the
        // array, which it would do unchecked.
        if (key == null || offset < 0 || offset > key.length - 32) {
            throw new IllegalArgumentException("Key range " + offset + "+32 is outside the buffer");
        }
        if (DEBUG) {
            initialKey = new byte[32];
            System.arraycopy(key, 0, initialKey, 0, 32);
        }
        ChaChaCore.initKey256(input, key, offset);
        n = 0;
        haskey = true;
    }

    @Override
    public boolean hasKey() {return haskey;}

    /**
     * <p>Set up to encrypt or decrypt the next packet.
     * I2P add off/len
     *
     * @param ad The associated data for the packet.
     * @param off where in ad the associated data starts
     * @param len how many bytes of ad to absorb, all of them when ad is non-null
     * @since 0.9.54 added off/len
     */
    private void setup(byte[] ad, int off, int len) {
        if (n == -1L) {throw new IllegalStateException("Nonce has wrapped around");}
        // n will be incremented on success below
        ChaChaCore.initIV(input, n);
        ChaChaCore.hash(output, input);
        Arrays.fill(polyKey, (byte)0);
        ChaChaCore.xorBlock(polyKey, 0, polyKey, 0, 32, output);
        poly.reset(polyKey, 0);
        if (ad != null) {
            poly.update(ad, off, len);
            poly.pad();
        }
        if (++(input[12]) == 0) {++(input[13]);}
    }

    /**
     * <p>Puts a 64-bit integer into a buffer in little-endian order.
     *
     * @param output The output buffer.
     * @param offset The offset into the output buffer.
     * @param value The 64-bit integer value.
     */
    private static void putLittleEndian64(byte[] output, int offset, long value) {
        output[offset] = (byte)value;
        output[offset++] = (byte)value;
        output[offset++] = (byte)(value >> 8);
        output[offset++] = (byte)(value >> 16);
        output[offset++] = (byte)(value >> 24);
        output[offset++] = (byte)(value >> 32);
        output[offset++] = (byte)(value >> 40);
        output[offset++] = (byte)(value >> 48);
        output[offset] = (byte)(value >> 56);
    }

    /**
     * <p>Finishes up the authentication tag for a packet.
     * I2P changed ad to adLength; ad data not used here
     *
     * @param adLength The length of the associated data, 0 if none.
     * @param length The length of the plaintext data.
     * @since 0.9.54 changed ad to adLength
     */
    private void finish(int adLength, int length) {
        poly.pad();
        putLittleEndian64(polyKey, 0, adLength);
        putLittleEndian64(polyKey, 8, length);
        poly.update(polyKey, 0, 16);
        poly.finish(polyKey, 0);
    }

    /**
     * <p>Encrypts or decrypts a buffer of bytes for the active packet.
     *
     * @param plaintext The plaintext data to be encrypted.
     * @param plaintextOffset The offset to the first plaintext byte.
     * @param ciphertext The ciphertext data that results from encryption.
     * @param ciphertextOffset The offset to the first ciphertext byte.
     * @param length The number of bytes to encrypt.
     */
    /**
     * <p>Whether an offset and a length address bytes that exist in the buffer.
     * <p>
     * Checked before {@link #setup} runs. setup() rewrites the nonce schedule and
     * derives the one-time MAC key, so a range that only fails inside it has
     * already changed what the next packet on this state is encrypted with, and
     * the caller gets an unchecked index exception out of the bargain.
     *
     * @param buf the buffer the range is read from
     * @param offset where the range starts in it
     * @param length how many bytes the range covers
     * @return true if every byte of the range exists
     */
    private static boolean addressable(byte[] buf, int offset, int length) {
        return buf != null && offset >= 0 && length >= 0 && length <= buf.length &&
               offset <= buf.length - length;
    }

    /**
     * <p>The associated-data range, checked the same way. A null ad means no
     * associated data, which is only consistent with a length of zero.
     *
     * @param ad the buffer, null for no associated data
     * @param offset where in it the associated data starts
     * @param length how many bytes to absorb
     * @throws ShortBufferException if the range is not addressable
     */
    private static void checkAd(byte[] ad, int offset, int length) throws ShortBufferException {
        if (ad == null) {
            if (length != 0) {throw new ShortBufferException();}
        } else if (!addressable(ad, offset, length)) {
            throw new ShortBufferException();
        }
    }

    /**
     * <p>XOR the plaintext against the ChaCha20 keystream, one 64-byte block at a
     * time, advancing the block counter after each block. No Poly1305 tag is
     * produced here - the caller authenticates what this returns.
     *
     * @param plaintext the bytes to be encrypted
     * @param plaintextOffset where in {@code plaintext} the run begins
     * @param ciphertext the array the keystream result is written into
     * @param ciphertextOffset where in {@code ciphertext} the run begins
     * @param length bytes to encrypt; both runs are this long
     */
    private void encrypt(byte[] plaintext, int plaintextOffset, byte[] ciphertext, int ciphertextOffset, int length) {
        while (length > 0) {
            int tempLen = 64;
            if (tempLen > length) {tempLen = length;}
            ChaChaCore.hash(output, input);
            ChaChaCore.xorBlock(plaintext, plaintextOffset, ciphertext, ciphertextOffset, tempLen, output);
            if (++(input[12]) == 0) {++(input[13]);}
            plaintextOffset += tempLen;
            ciphertextOffset += tempLen;
            length -= tempLen;
        }
    }

    @Override
    public int encryptWithAd(byte[] ad, byte[] plaintext, int plaintextOffset,
           byte[] ciphertext, int ciphertextOffset, int length) throws ShortBufferException {
        return encryptWithAd(ad, 0, ad != null ? ad.length : 0, plaintext, plaintextOffset,
                             ciphertext, ciphertextOffset, length);
    }

    /**
     * <p>I2P
     * @since 0.9.54
     */
    @Override
    public int encryptWithAd(byte[] ad, int adOffset, int adLength, byte[] plaintext, int plaintextOffset,
            byte[] ciphertext, int ciphertextOffset, int length) throws ShortBufferException {
        checkAd(ad, adOffset, adLength);
        if (length < 0 || (length > 0 && !addressable(plaintext, plaintextOffset, length))) {
            throw new ShortBufferException();
        }
        int space;
        if (ciphertextOffset < 0 || ciphertextOffset > ciphertext.length) {
            // A negative offset used to make space larger than the buffer, so the
            // size checks below passed and the copy ran off the front of it.
            throw new ShortBufferException();
        } else {space = ciphertext.length - ciphertextOffset;}
        if (!haskey) {
            // The key is not set yet - return the plaintext as-is.
            if (length > space) {throw new ShortBufferException();}
            if (plaintext != ciphertext || plaintextOffset != ciphertextOffset) {
                System.arraycopy(plaintext, plaintextOffset, ciphertext, ciphertextOffset, length);
            }
            return length;
        }
        if (space < 16 || length > (space - 16)) {throw new ShortBufferException();}
        setup(ad, adOffset, adLength);
        encrypt(plaintext, plaintextOffset, ciphertext, ciphertextOffset, length);
        poly.update(ciphertext, ciphertextOffset, length);
        finish(adLength, length);
        System.arraycopy(polyKey, 0, ciphertext, ciphertextOffset + length, 16);
        n++;
        return length + 16;
    }

    @Override
    public int decryptWithAd(byte[] ad, byte[] ciphertext,
                             int ciphertextOffset, byte[] plaintext, int plaintextOffset,
                             int length) throws ShortBufferException, BadPaddingException {
        return decryptWithAd(ad, 0, ad != null ? ad.length : 0, ciphertext, ciphertextOffset,
                             plaintext, plaintextOffset, length);
    }

    /**
     * <p>I2P
     * @since 0.9.54
     */
    @Override
    public int decryptWithAd(byte[] ad, int adOffset, int adLength, byte[] ciphertext,
                             int ciphertextOffset, byte[] plaintext, int plaintextOffset,
                             int length) throws ShortBufferException, BadPaddingException {
        checkAd(ad, adOffset, adLength);
        if (length < 0 || ciphertextOffset < 0 || ciphertextOffset > ciphertext.length ||
            plaintextOffset < 0 || plaintextOffset > plaintext.length) {
            throw new ShortBufferException();
        }
        int space;
        space = ciphertext.length - ciphertextOffset;
        if (length > space) {throw new ShortBufferException();}
        space = plaintext.length - plaintextOffset;
        if (!haskey) {
            // The key is not set yet - return the ciphertext as-is.
            if (length > space) {throw new ShortBufferException();}
            if (plaintext != ciphertext || plaintextOffset != ciphertextOffset) {
                System.arraycopy(ciphertext, ciphertextOffset, plaintext, plaintextOffset, length);
            }
            return length;
        }
        if (length < 16) {Noise.throwBadTagException();}
        int dataLen = length - 16;
        if (dataLen > space) {throw new ShortBufferException();}
        setup(ad, adOffset, adLength);
        poly.update(ciphertext, ciphertextOffset, dataLen);
        finish(adLength, dataLen);
        int temp = 0;
        for (int index = 0; index < 16; ++index) {
            temp |= (polyKey[index] ^ ciphertext[ciphertextOffset + dataLen + index]);
        }
        if ((temp & 0xFF) != 0) {Noise.throwBadTagException();}
        encrypt(ciphertext, ciphertextOffset, plaintext, plaintextOffset, dataLen);
        n++;
        return dataLen;
    }

    @Override
    public CipherState fork(byte[] key, int offset) {
        CipherState cipher = new ChaChaPolyCipherState();
        cipher.initializeKey(key, offset);
        return cipher;
    }

    @Override
    public void setNonce(long nonce) {n = nonce;}

    /**
     * <p>I2P
     * @since 0.9.44
     */
    @Override
    public ChaChaPolyCipherState clone() throws CloneNotSupportedException {
        return new ChaChaPolyCipherState(this);
    }

    /**
     * <p>I2P debug
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("Cipher State:" + "\n* Nonce: ").append(n);
        // I2P debug
        if (DEBUG) {
            buf.append("\n* Init key: ");
            if (haskey) {buf.append(net.i2p.data.Base64.encode(initialKey));}
            else {buf.append("null");}
            buf.append("\n* Poly key: ");
            if (haskey) {buf.append(net.i2p.data.Base64.encode(polyKey));}
            else {buf.append("null");}
        }
        return buf.toString();
    }
}
