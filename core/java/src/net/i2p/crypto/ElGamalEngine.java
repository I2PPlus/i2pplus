package net.i2p.crypto;

// License: BSD. See docs/LICENSES.md
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.util.Log;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SystemVersion;

import java.math.BigInteger;

/**
 * <p>ElGamal cryptographic engine for I2P encryption and signature operations.
 * <p>
 * This class implements the ElGamal public-key cryptosystem for encrypting data
 * up to 222 bytes in size. It incorporates integrity protection by prepending
 * a random byte and SHA-256 hash to data before encryption, which are
 * verified and stripped during decryption.
 * <p><strong>Note:</strong> ECIES or post-quantum schemes are preferred for new
 * applications, but this engine remains in active use by existing code.</p>
 * <p>The encryption process:</p>
 * <ol>
 * <li>Generate random nonce byte</li>
 * <li>Calculate SHA-256 hash of plaintext</li>
 * <li>Prepend nonce + hash + plaintext</li>
 * <li>Apply ElGamal encryption</li>
 * </ol>
 *
 * @since 0.8.0
 */
public final class ElGamalEngine {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Supplies the random source and precomputation. */
    private final I2PAppContext _context;
    /** <p>Precomputed y-k pairs for encryption. */
    private final YKGenerator _ykgen;

    /** <p>The ElGamal prime minus one, for range checks. */
    private static final BigInteger ELGPM1 = CryptoConstants.elgp.subtract(BigInteger.ONE);
    /** <p>Largest cleartext an ElGamal block can carry, in bytes. */
    private static final int ELG_CLEARTEXT_LENGTH = 222;
    /** <p>Size of an ElGamal block on the wire, in bytes. */
    private static final int ELG_ENCRYPTED_LENGTH = 514;
    /** <p>Half of that block, the size of each of its two halves. */
    private static final int ELG_HALF_LENGTH = ELG_ENCRYPTED_LENGTH / 2;

    /**
     * <p>The ElGamal engine should only be constructed and accessed through the
     * application context.  This constructor should only be used by the
     * appropriate application context itself.
     * <p>
     * Starts the YK precalc thread if context is RouterContext or Android.
     *
     * @param context application context supplying the log manager and the YK
                   generator; a RouterContext or Android context also starts
                   the YK precalc thread
     */
    public ElGamalEngine(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(ElGamalEngine.class);
        _ykgen = new YKGenerator(context);
        // Don't start the precalc thread for external applications,
        // benchmarks, or unit tests.
        // YKgen still works, it just won't precalc.
        // Known external users are Bote and Syndie.
        if (context.isRouterContext() || SystemVersion.isAndroid()) _ykgen.start();
    }

    /**
     * <p>Note that this stops the precalc thread and it cannot be restarted.
     *
     * @since 0.8.8
     */
    public void shutdown() {
        _ykgen.shutdown();
        SigUtil.clearCaches();
    }

    /**
     * <p>This is now a noop. Cannot be restarted.
     *
     * @since 0.8.8
     */
    public void restart() { /* noop, cannot be restarted */ }

    /**
     * <p>Takes the next precomputed y-k pair.
     *
     * @return the pair, freshly generated if none is ready
     */
    private BigInteger[] getNextYK() {
        return _ykgen.getNextYK();
    }

    /**
     * <p>Encrypt the data to the public key.
     * If the cleartext is smaller than 222 bytes, it is recommended that the caller pad
     * the cleartext to 222 bytes with random data, as the encrypted data may otherwise
     * contain a substantial number of zeros.
     *
     * @param data data to encrypt, must be 222 bytes or less
     * @param publicKey public key encrypt to
     * @return encrypted data, will be exactly 514 bytes long
     *         Contains the two-part encrypted data starting at bytes 0 and 257.
     *         If the encrypted parts are smaller than 257 bytes, they will be
     *         padded with leading zeros.
     *         The parts appear to always be 256 bytes or less, in other words,
     *         bytes 0 and 257 are always zero.
     */
    public byte[] encrypt(byte[] data, PublicKey publicKey) {
        if ((data == null) || (data.length > ELG_CLEARTEXT_LENGTH)) throw new IllegalArgumentException("Data to encrypt must be <= 222 bytes");
        if (publicKey == null) throw new IllegalArgumentException("Null public key specified");
        EncType type = publicKey.getType();
        if (type != EncType.ELGAMAL_2048) throw new IllegalArgumentException("Bad public key type " + type);

        long start = _context.clock().now();

        byte[] d2 = new byte[1 + Hash.HASH_LENGTH + data.length];
        // random nonzero byte
        do {
            _context.random().nextBytes(d2, 0, 1);
        } while (d2[0] == 0);
        _context.sha().calculateHash(data, 0, data.length, d2, 1);
        System.arraycopy(data, 0, d2, 1 + Hash.HASH_LENGTH, data.length);

        BigInteger m = new NativeBigInteger(1, d2);
        if (m.compareTo(CryptoConstants.elgp) >= 0) throw new IllegalArgumentException("ARGH.  Data cannot be larger than the ElGamal prime.  FIXME");
        NativeBigInteger aalpha = new NativeBigInteger(1, publicKey.getData());
        BigInteger[] yk = getNextYK();
        BigInteger k = yk[1];
        BigInteger y = yk[0];

        // Constant-time exponentiation - k is the secret ephemeral exponent,
        // and the decrypt side below already uses modPowCT. The elgp modulus
        // is an odd prime, as required by mpz_powm_sec.
        BigInteger d = aalpha.modPowCT(k, CryptoConstants.elgp);
        d = d.multiply(m);
        d = d.mod(CryptoConstants.elgp);

        byte[] ybytes = y.toByteArray();
        byte[] dbytes = d.toByteArray();
        byte[] out = new byte[ELG_ENCRYPTED_LENGTH];
        System.arraycopy(ybytes, 0, out, (ybytes.length < ELG_HALF_LENGTH ? ELG_HALF_LENGTH - ybytes.length : 0), (ybytes.length > ELG_HALF_LENGTH ? ELG_HALF_LENGTH : ybytes.length));
        System.arraycopy(dbytes, 0, out, (dbytes.length < ELG_HALF_LENGTH ? ELG_ENCRYPTED_LENGTH - dbytes.length : ELG_HALF_LENGTH), (dbytes.length > ELG_HALF_LENGTH ? ELG_HALF_LENGTH : dbytes.length));
        long end = _context.clock().now();

        long diff = end - start;
        if (diff > 1000 && _log.shouldWarn()) {
            _log.warn("Took too long to encrypt ElGamal block (" + diff + "ms)");
        }

        return out;
    }

    /**
     * <p>Decrypt the data.
     * <p>
     * The too-small-payload branch below is effectively unreachable. The
     * encrypt side builds the masked value as one random non-zero byte, then a
     * 32-byte SHA-256, then the payload, so a correctly-recovered value always
     * has a non-zero leading byte and {@code payloadLen} is at least 0. Reaching
     * that branch requires {@code (d * y^a) mod p} to fall below 2^256 against a
     * 2048-bit prime, a probability of roughly 2^-1888 for any input an attacker
     * can supply. It is kept as a defensive guard, and the pooled buffer is
     * released on that path so the acquire/release accounting stays uniform
     * across every exit from this method.
     *
     * @param encrypted encrypted data, must be exactly 514 bytes
     * Contains the two-part encrypted data starting at bytes 0 and 257.
     * If the encrypted parts are smaller than 257 bytes, they must be
     * padded with leading zeros.
     *
     * @param privateKey private key to decrypt with
     * @return unencrypted data or null on failure
     */
    public byte[] decrypt(byte[] encrypted, PrivateKey privateKey) {
        EncType type = privateKey.getType();
        if (type != EncType.ELGAMAL_2048) throw new IllegalArgumentException("Bad private key type " + type);
        if ((encrypted == null) || (encrypted.length != ELG_ENCRYPTED_LENGTH)) throw new IllegalArgumentException("Data to decrypt must be exactly ELG_ENCRYPTED_LENGTH bytes");
        long start = _context.clock().now();

        BigInteger a = new NativeBigInteger(1, privateKey.getData());
        BigInteger y1p = ELGPM1.subtract(a);
        // we use this buf first for Y, then for D, then for the hash
        byte[] buf = SimpleByteCache.acquire(ELG_HALF_LENGTH);
        System.arraycopy(encrypted, 0, buf, 0, ELG_HALF_LENGTH);
        NativeBigInteger y = new NativeBigInteger(1, buf);
        // Reject out-of-range and small-subgroup y values before any DH work.
        // A valid y = g^k mod p lies strictly between 1 and p-1; y = 1 or
        // y = p-1 (order 2) would leak the parity of the static key through
        // the pad+hash check below, and is oracle-repeatable.
        if (y.compareTo(BigInteger.ONE) <= 0 || y.compareTo(ELGPM1) >= 0) {
            if (_log.shouldWarn())
                _log.warn("ElGamal decrypt rejected: y out of range (1, p-1)");
            SimpleByteCache.release(buf);
            return null;
        }
        BigInteger ya = y.modPowCT(y1p, CryptoConstants.elgp);
        System.arraycopy(encrypted, ELG_HALF_LENGTH, buf, 0, ELG_HALF_LENGTH);
        BigInteger d = new NativeBigInteger(1, buf);
        BigInteger m = ya.multiply(d);
        m = m.mod(CryptoConstants.elgp);
        byte[] val = m.toByteArray();
        int i;
        for (i = 0; i < val.length; i++) {
            if (val[i] != (byte) 0x00) break;
        }

        int payloadLen = val.length - i - 1 - Hash.HASH_LENGTH;
        if (payloadLen < 0) {
            if (_log.shouldError()) _log.error("Decrypted data is too small (" + (val.length - i) + ")");
            // Release before leaving - every other exit from this method does,
            // and buf is dead from here on. This branch is unreachable in
            // practice (see the method javadoc), but the accounting must stay
            // uniform so a future caller cannot leak.
            SimpleByteCache.release(buf);
            return null;
        }

        byte[] rv = new byte[payloadLen];
        System.arraycopy(val, i + 1 + Hash.HASH_LENGTH, rv, 0, rv.length);

        // we reuse buf here for the calculated hash
        _context.sha().calculateHash(rv, 0, payloadLen, buf, 0);
        boolean ok = DataHelper.eqCT(buf, 0, val, i + 1, Hash.HASH_LENGTH);
        SimpleByteCache.release(buf);

        long end = _context.clock().now();

        long diff = end - start;
        if (diff > 1500 && _log.shouldWarn()) {
            _log.warn("Took too long (" + diff + "ms) to decrypt block");
        }

        if (ok) {
            return rv;
        }
        if (_log.shouldDebug()) _log.debug("Doesn't match hash data: " + rv.length + " bytes");
        return null;
    }
}
