package net.i2p.crypto;

/*
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

/**
 * <p>Abstract base class for AES cipher operations in I2P.
 * <p>
 * This class provides the interface and common functionality for AES encryption
 * and decryption operations. The base implementation contains placeholder methods
 * that log warnings when called. The actual AES implementation is provided
 * by {@link CryptixAESEngine} which extends this class.
 * <p>This design pattern allows for:</p>
 * <ul>
 * <li>Consistent API across different AES implementations</li>
 * <li>Graceful fallback when AES is unavailable</li>
 * <li>Easy swapping of underlying AES providers</li>
 * </ul>
 *
 * @see CryptixAESEngine
 * @since 0.8.0
 */
public class AESEngine {
    /** <p>Logger instance. */
    protected final Log _log;

    /** <p>I2P application context. */
    protected final I2PAppContext _context;

    /**
     * <p>Constructor for subclasses.
     *
     * @param ctx I2P application context
     */
    protected AESEngine(I2PAppContext ctx) {
        _context = ctx;
        _log = _context.logManager().getLog(getClass());
        if (getClass().equals(AESEngine.class)) _log.logAlways(Log.WARN, "AES is disabled");
    }

    /** <p>Encrypt the payload with the session key.
     *
     * @param payload data to be encrypted
     * @param payloadIndex index into the payload to start encrypting
     * @param out where to store the result
     * @param outIndex where in out to start writing
     * @param sessionKey private esession key to encrypt to
     * @param iv IV for CBC, must be 16 bytes
     * @param length how much data to encrypt
     */
    public void encrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int length) {
        encrypt(payload, payloadIndex, out, outIndex, sessionKey, iv, 0, length);
    }

    /**
     * <p>Encrypt payload with session key.
     * This just copies payload to out, see extension for the real thing.
     *
     * @param payload data to be encrypted
     * @param payloadIndex index into payload to start encrypting
     * @param out where to store result
     * @param outIndex where in out to start writing
     * @param sessionKey private session key to encrypt to
     * @param iv IV for CBC
     * @param ivOffset offset into IV
     * @param length how much data to encrypt
     */
    public void encrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int ivOffset, int length) {
        System.arraycopy(payload, payloadIndex, out, outIndex, length);
        _log.logAlways(Log.WARN, "AES is disabled");
    }

    /**
     * <p>Encrypt SHA-256 Hash of IV, 4 byte length, and payload,
     * with random padding up to paddedSize, rounded up to next multiple of 16.
     *
     * @param payload data to be encrypted
     * @param sessionKey session key for encryption
     * @param iv IV for CBC, must be 16 bytes
     * @param paddedSize minimum size of output
     * @return encrypted data or null on error
     *         Obsolete — prefer encrypt(byte[], int, byte[], int, SessionKey, byte[], int).
     */
    public byte[] safeEncrypt(byte[] payload, SessionKey sessionKey, byte[] iv, int paddedSize) {
        if ((iv == null) || (payload == null) || (sessionKey == null) || (iv.length != 16)) return null;

        int size = Hash.HASH_LENGTH + 4 // sizeof(payload)
                        + payload.length;
        int padding = getPaddingSize(size, paddedSize);

        byte[] data = new byte[size + padding];
        _context.sha().calculateHash(iv, 0, 16, data, 0);
        int cur = Hash.HASH_LENGTH;

        DataHelper.toLong(data, cur, 4, payload.length);
        cur += 4;
        System.arraycopy(payload, 0, data, cur, payload.length);
        cur += payload.length;
        // Fill the padding region of 'data' in place. The bytes there are
        // uninitialized and are only read back after encrypt(), so a separate
        // padding buffer plus an arraycopy would be pure waste.
        _context.random().nextBytes(data, cur, padding);

        encrypt(data, 0, data, 0, sessionKey, iv, data.length);
        return data;
    }

    /**
     * <p>See {@link #safeEncrypt} for description.
     * WARNING - no check for maximum length here, OOM DOS possible, fix it if you're going to use this.
     *
     * @param payload data to be decrypted
     * @param sessionKey session key for decryption
     * @param iv IV for CBC, must be 16 bytes
     * @return decrypted data or null on error
     *         Obsolete — prefer decrypt(byte[], int, byte[], int, SessionKey, byte[], int).
     */
    public byte[] safeDecrypt(byte[] payload, SessionKey sessionKey, byte[] iv) {
        if ((iv == null) || (payload == null) || (sessionKey == null) || (iv.length != 16)) return null;

        byte[] decr = new byte[payload.length];
        decrypt(payload, 0, decr, 0, sessionKey, iv, payload.length);

        byte[] h = SimpleByteCache.acquire(Hash.HASH_LENGTH);
        _context.sha().calculateHash(iv, 0, 16, h, 0);
        boolean eq = DataHelper.eqCT(decr, 0, h, 0, Hash.HASH_LENGTH);
        SimpleByteCache.release(h);
        if (!eq) {
            _log.error("Hash does not match -> Discarding the decrypted payload (IV: " +
                       DataHelper.toString(iv, iv.length) + ')');
            return null;
        }
        int cur = Hash.HASH_LENGTH;

        long len = DataHelper.fromLong(decr, cur, 4);
        cur += 4;

        if (cur + len > decr.length) {
            _log.error("Not enough to read");
            return null;
        }

        byte[] data = new byte[(int) len];
        System.arraycopy(decr, cur, data, 0, (int) len);
        return data;
    }

    /** <p>Decrypt the data with the session key.
     *
     * @param payload data to be decrypted
     * @param payloadIndex index into the payload to start decrypting
     * @param out where to store the cleartext
     * @param outIndex where in out to start writing
     * @param sessionKey private session key to decrypt to
     * @param iv IV for CBC
     * @param length how much data to decrypt
     */
    public void decrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int length) {
        decrypt(payload, payloadIndex, out, outIndex, sessionKey, iv, 0, length);
    }

    /**
     * <p>Decrypt the data with the session key.
     * This just copies payload to out, see extension for the real thing.
     *
     * @param payload data to be decrypted
     * @param payloadIndex index into the payload to start decrypting
     * @param out where to store the cleartext
     * @param outIndex where in out to start writing
     * @param sessionKey private session key to decrypt to
     * @param iv IV for CBC
     * @param ivOffset offset into IV
     * @param length how much data to decrypt
     */
    public void decrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int ivOffset, int length) {
        System.arraycopy(payload, payloadIndex, out, outIndex, length);
        _log.logAlways(Log.WARN, "AES is disabled");
    }

    /**
     * <p>This just copies payload to out, see extension for the real thing.
     *
     * @param payload data to encrypt
     * @param inIndex starting index in payload
     * @param sessionKey the private session key, unused because this base class only copies
     * @param out buffer receiving the copy, filled from {@code outIndex} to its end
     * @param outIndex starting index in output
     */
    public void encryptBlock(byte[] payload, int inIndex, SessionKey sessionKey, byte[] out, int outIndex) {
        System.arraycopy(payload, inIndex, out, outIndex, out.length - outIndex);
    }

    /**
     * <p>This just copies payload to rv, see extension for the real thing.
     *
     * @param payload encrypted data, copied through unchanged by this base class
     * @param inIndex starting index in payload
     * @param sessionKey private session key
     * @param rv buffer receiving the copy, filled from {@code outIndex} to its end
     * @param outIndex starting index in output
     */
    public void decryptBlock(byte[] payload, int inIndex, SessionKey sessionKey, byte[] rv, int outIndex) {
        System.arraycopy(payload, inIndex, rv, outIndex, rv.length - outIndex);
    }

    /**
     * <p>Return random bytes for padding the data to a mod 16 size so that it is
     * at least minPaddedSize
     * <p>
     * Public for ElGamalAESEngine.
     * Not a public API, not for external use.
     *
     * @param context I2P application context
     * @param curSize current data size
     * @param minPaddedSize minimum padded size
     * @return random bytes to append, as many as {@link #getPaddingSize} requires
     * @since 0.9.38 moved from ElGamalAESEngine
     */
    public static final byte[] getPadding(I2PAppContext context, int curSize, long minPaddedSize) {
        int size = getPaddingSize(curSize, minPaddedSize);
        byte[] rv = new byte[size];
        context.random().nextBytes(rv);
        return rv;
    }

    /**
     * <p>Return size for padding the data to a mod 16 size so that it is
     * at least minPaddedSize
     * <p>
     * Public for ElGamalAESEngine.
     * Not a public API, not for external use.
     *
     * @param curSize current data size
     * @param minPaddedSize minimum padded size
     * @return padding size required
     * @since 0.9.38 moved from ElGamalAESEngine
     */
    public static final int getPaddingSize(int curSize, long minPaddedSize) {
        int diff = 0;
        if (curSize < minPaddedSize) {
            diff = (int) minPaddedSize - curSize;
        }

        int numPadding = diff;
        if (((curSize + diff) % 16) != 0) numPadding += (16 - ((curSize + diff) % 16));
        return numPadding;
    }
}
