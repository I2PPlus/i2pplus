package net.i2p.crypto;

import net.i2p.I2PAppContext;
import net.i2p.crypto.HMAC256Generator.HMACKey;

import java.security.GeneralSecurityException;

import javax.crypto.Mac;
import javax.crypto.SecretKey;

/**
 * <p>HMAC-based Key Derivation Function (HKDF) implementation using HMAC-SHA256.
 * <p>
 * This class implements the HKDF algorithm as specified in RFC 5869 for
 * deriving cryptographic keys from input key material. It provides secure key
 * expansion functionality essential for I2P's cryptographic operations including
 * session key generation and key derivation.
 * <p>Features and capabilities:
 * <ul>
 * <li>HMAC-SHA256 based derivation for cryptographic security</li>
 * <li>Support for one or two output keys with optional info parameter</li>
 * <li>Thread-safe operation with no internal state</li>
 * <li>Fixed 32-byte output size for consistency across I2P</li>
 * <li>Reusable instances for performance optimization</li>
 * </ul>
 *
 * @see <a href="https://tools.ietf.org/html/rfc5869">RFC 5869 - HKDF</a>
 * @since 0.9.38
 */
public final class HKDF {

    /** <p>Supplies the PRNG the derivation runs on. */
    private final I2PAppContext _context;
    /** <p>The byte 1, first value the expand step hashes. */
    private static final byte[] ONE = new byte[] {1};

    /**
     * <p>Create an instance bound to an application context.
     *
     * @param context the app context
     */
    public HKDF(I2PAppContext context) {
        _context = context;
    }

    /**
     * <p>One output, no info.
     *
     * @param key first 32 bytes used as the key
     * @param data the input data
     * @param out must be exactly 32 bytes
     */
    public void calculate(byte[] key, byte[] data, byte[] out) {
        HMAC256Generator hmac = _context.hmac256();
        // Extract using out as a temp buffer
        hmac.calculate(key, data, 0, data.length, out, 0);
        // Expand
        // HMAC with 0x01
        // output to out
        hmac.calculate(out, ONE, 0, 1, out, 0);
    }

    /**
     * <p>One output with info.
     *
     * @param key first 32 bytes used as the key
     * @param data the input data
     * @param info non-null ASCII, "" if none
     * @param out must be exactly 32 bytes
     */
    public void calculate(byte[] key, byte[] data, String info, byte[] out) {
        HMAC256Generator hmac = _context.hmac256();
        int ilen = info.length();
        // Extract using out as a temp buffer
        hmac.calculate(key, data, 0, data.length, out, 0);
        byte[] tmp = new byte[ilen + 1];
        for (int i = 0; i < ilen; i++) {
            tmp[i] = (byte) info.charAt(i);
        }
        tmp[ilen] = 1;
        // Expand
        // HMAC with info and 0x01
        // output to out
        hmac.calculate(out, tmp, 0, tmp.length, out, 0);
    }

    /**
     * <p>Two outputs, no info.
     *
     * @param key first 32 bytes used as the key
     * @param data the input data the output keys are derived from
     * @param out 32 bytes will be copied to here
     * @param out2 32 bytes will be copied to here, may be the same as out
     * @param off2 offset for copy to out2
     */
    public void calculate(byte[] key, byte[] data, byte[] out, byte[] out2, int off2) {
        calculate(key, data, "", out, out2, off2);
    }

    /**
     * <p>Two outputs with info.
     *
     * @param key first 32 bytes used as the key
     * @param data the input data the output keys are derived from
     * @param info non-null ASCII, "" if none
     * @param out 32 bytes will be copied to here
     * @param out2 32 bytes will be copied to here, may be the same as out
     * @param off2 offset for copy to out2
     */
    public void calculate(byte[] key, byte[] data, String info, byte[] out, byte[] out2, int off2) {
        int ilen = info.length();
        byte[] tmp = new byte[ilen + 1];
        for (int i = 0; i < ilen; i++) {
            tmp[i] = (byte) info.charAt(i);
        }
        tmp[ilen] = 1;
        try {
            // here we use Java Mac directly rather than
            // HMAC256Generator for efficiency.
            HMAC256Generator hmac = _context.hmac256();
            Mac mac = hmac.acquire();
            // SecretKeySpec copies the data in the constructor, HMACKey doesn't
            SecretKey keyObj = new HMACKey(key);
            mac.init(keyObj);
            mac.update(data);
            // Extract to out as a tmp
            mac.doFinal(out, 0);
            // PRK
            // HMACKey references out instead of copying it, which is safe here
            // because 'out' is exactly the 32 bytes HmacSHA256 reads from a key
            keyObj = new HMACKey(out);
            mac.init(keyObj);
            // Expand
            // HMAC 1 with info and 0x01
            // output 1 to out
            mac.update(tmp, 0, ilen + 1);
            mac.doFinal(out, 0);
            tmp[ilen] = 2;
            // HMAC 2 with output 1, info, and 0x02
            // output 2 to out2
            // reset() discards the message state but keeps the PRK key schedule
            mac.reset();
            mac.update(out, 0, 32);
            mac.update(tmp, 0, ilen + 1);
            mac.doFinal(out2, off2);
            hmac.release(mac);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("HmacSHA256", e);
        }
    }
}
