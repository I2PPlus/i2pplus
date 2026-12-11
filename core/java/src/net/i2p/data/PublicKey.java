package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.crypto.EncType;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * <p>Cryptographic public key for asymmetric encryption in I2P.
 * <p>PublicKey provides the encryption component of I2P's asymmetric cryptography:</p>
 * <ul>
 * <li><strong>Default Algorithm:</strong> ElGamal 2048-bit (256 bytes)</li>
 * <li><strong>Modern Support:</strong> Variable length and type support since 0.9.38</li>
 * <li><strong>Key Structure:</strong> Contains only public exponent</li>
 * <li><strong>Constants:</strong> Prime numbers defined in crypto specification</li>
 * </ul>
 * <p><strong>Supported Algorithms:</strong></p>
 * <ul>
 * <li><strong>ElGamal 2048:</strong> Legacy algorithm, 256-byte keys</li>
 * <li><strong>ECIES X25519:</strong> Modern elliptic curve, 32-byte keys</li>
 * <li><strong>Unknown Types:</strong> Forward-compatible support for future algorithms</li>
 * </ul>
 * <p><strong>Key Format:</strong></p>
 * <ul>
 * <li><strong>ElGamal:</strong> 256-byte public exponent only</li>
 * <li><strong>Elliptic Curve:</strong> Variable length based on curve parameters</li>
 * <li><strong>Type Encoding:</strong> Algorithm type stored with key data</li>
 * <li><strong>Validation:</strong> Length and format checking per algorithm</li>
 * </ul>
 * <p><strong>Usage:</strong></p>
 * <ul>
 * <li><strong>Encryption:</strong> Encrypt messages for corresponding {@link PrivateKey}</li>
 * <li><strong>Key Exchange:</strong> Participate in ElGamal key exchange</li>
 * <li><strong>Identity:</strong> Part of {@link Destination} cryptographic identity</li>
 * <li><strong>Verification:</strong> Public key validation and distribution</li>
 * </ul>
 * <p><strong>Performance Features:</strong></p>
 * <ul>
 * <li><strong>LRU Caching:</strong> Frequently used keys cached for efficiency</li>
 * <li><strong>Factory Methods:</strong> Static creation methods for cache access</li>
 * <li><strong>Efficient Storage:</strong> Optimized byte representation</li>
 * <li><strong>Fast Comparison:</strong> Optimized {@link #equals} and hashCode()</li>
 * </ul>
 * <p><strong>Security Considerations:</strong></p>
 * <ul>
 * <li><strong>Algorithm Choice:</strong> Prefer modern algorithms (X25519)</li>
 * <li><strong>Key Validation:</strong> Verify key parameters before use</li>
 * <li><strong>Key Distribution:</strong> Safely transmit public keys</li>
 * <li><strong>Size Limits:</strong> Currently limited to 256 bytes maximum</li>
 * </ul>
 * <p><strong>Migration Path:</strong></p>
 * <ul>
 * <li><strong>Legacy:</strong> ElGamal 2048-bit for backward compatibility</li>
 * <li><strong>Modern:</strong> ECIES X25519 for better performance</li>
 * <li><strong>Future:</strong> Extensible design for new algorithms</li>
 * </ul>
 * <p><strong>Implementation Notes:</strong></p>
 * <ul>
 * <li><strong>Size Limitation:</strong> Support for keys &gt;256 bytes not yet implemented</li>
 * <li><strong>Cache Index:</strong> First 4 bytes used for LRU cache lookup</li>
 * <li><strong>Type Safety:</strong> Algorithm type validation on creation</li>
 * </ul>
 * <p><strong>Thread Safety:</strong></p>
 * <ul>
 * <li><strong>Immutable Data:</strong> Key data cannot be modified after creation</li>
 * <li><strong>Thread-Safe Cache:</strong> Static factory methods are thread-safe</li>
 * <li><strong>Safe Sharing:</strong> Instances can be safely shared between threads</li>
 * </ul>
 *
 */
public class PublicKey extends SimpleDataStructure {
    /** <p>Type assumed when a key names none. */
    private static final EncType DEF_TYPE = EncType.ELGAMAL_2048;
    /** <p>Default key size in bytes (256 for ElGamal). */
    public static final int KEYSIZE_BYTES = DEF_TYPE.getPubkeyLen();
    /**
     * <p>Shared result for the no-padding case. Zero-length arrays cannot be
     * mutated, so a single instance may be handed to every caller.
     */
    private static final byte[] EMPTY = new byte[0];
    /** <p>Keys held in the shared cache. */
    private static final int CACHE_SIZE = 1024;
    /** <p>Shared cache of parsed keys. */
    private static final SDSCache<PublicKey> _cache = new SDSCache<>(PublicKey.class, KEYSIZE_BYTES, CACHE_SIZE);
    /** <p>The encryption type of this key. */
    private final EncType _type;
    /** <p>The type number when the type is not known. */
    private final int _unknownTypeCode;

    /**
     * <p>Pull from cache or return new.
     * ELGAMAL_2048 only!
     * Deprecated - used only by deprecated {@code Destination.readBytes(}data, off).
     *
     * @param data the data to decrypt
     * @param off the offset into the data
     * @return the public key read from data, from the cache when possible
     * @since 0.8.3
     */
    public static PublicKey create(byte[] data, int off) {
        return _cache.get(data, off);
    }

    /**
     * <p>Pull from cache or return new.
     * ELGAMAL_2048 only!
     *
     * @param in the input stream
     * @return the public key read from in, from the cache when possible
     * @throws java.io.IOException if an I/O error occurs
     * @since 0.8.3
     */
    public static PublicKey create(InputStream in) throws IOException {
        return _cache.get(in);
    }

    /** <p>Creates a new PublicKey with the default ElGamal type. */
    public PublicKey() {
        this(DEF_TYPE);
    }

    /**
     * <p>New public key with the given encryption type.
     * @param type if null, type is unknown
     * @since 0.9.38
     */
    public PublicKey(EncType type) {
        super();
        _type = type;
        _unknownTypeCode = (type != null) ? type.getCode() : -1;
    }

    /**
     * <p>Public key from raw key data.
     * @param data must be non-null
     */
    public PublicKey(byte[] data) {
        this(DEF_TYPE, data);
    }

    /**
     * <p>New public key with the given encryption type and raw key data.
     * @param type if null, type is unknown
     * @param data must be non-null
     * @since 0.9.38
     */
    public PublicKey(EncType type, byte[] data) {
        this(type);
        if (data == null) {
            throw new IllegalArgumentException("Data must be specified");
        }
        setData(data);
    }

    /**
     * <p>Unknown type only.
     *
     * @param typeCode must not match a known type. 1-255
     * @param data must be non-null
     * @since 0.9.38
     */
    public PublicKey(int typeCode, byte[] data) {
        _type = null;
        if (data == null) {
            throw new IllegalArgumentException("Data must be specified");
        }
        _data = data;
        if (typeCode <= 0 || typeCode > 255) {
            throw new IllegalArgumentException();
        }
        _unknownTypeCode = typeCode;
    }

    /**
     * <p>Public key from a string of base64 data. ElGamal only.
     *
     * @param base64Data a string of base64 data (the output of .toBase64() called
     *                   on a prior instance of PublicKey
     * @throws net.i2p.data.DataFormatException if the data is malformed
     */
    public PublicKey(String base64Data) throws DataFormatException {
        this(DEF_TYPE);
        fromBase64(base64Data);
    }

    /** <p>Key length in bytes, determined by the encryption type. */
    @Override
    public int length() {
        if (_type != null) {
            return _type.getPubkeyLen();
        }
        if (_data != null) {
            return _data.length;
        }
        return KEYSIZE_BYTES;
    }

    /**
     * <p>Encryption type of this public key.
     *
     * @return null if unknown
     * @since 0.9.38
     */
    public EncType getType() {
        return _type;
    }

    /**
     * <p>Type code for unknown encryption types.
     * <p>
     * Only valid if {@link #getType()} returns null.
     *
     * @return the unknown type code
     * @since 0.9.38
     */
    public int getUnknownTypeCode() {
        return _unknownTypeCode;
    }

    /**
     * <p>Up-convert this from an untyped (type 0) PK to a typed PK based on the Key Cert given.
     * The type of the returned key will be null if the kcert sigtype is null.
     *
     * @param kcert the key certificate
     * @return the typed public key
     * @throws IllegalArgumentException if this is already typed to a different type
     * @since 0.9.42
     */
    PublicKey toTypedKey(KeyCertificate kcert) {
        if (_data == null) {
            throw new IllegalStateException();
        }
        EncType newType = kcert.getEncType();
        if (_type == newType) {
            return this;
        }
        if (_type != EncType.ELGAMAL_2048) {
            throw new IllegalArgumentException("Cannot convert " + _type + " to " + newType);
        }
        if (newType == null) {
            return new PublicKey(null, _data);
        } // unknown type, keep the 256 bytes of data
        int newLen = newType.getPubkeyLen();
        if (newLen == KEYSIZE_BYTES) {
            return new PublicKey(newType, _data);
        }
        byte[] newData = new byte[newLen];
        if (newLen < KEYSIZE_BYTES) {
            System.arraycopy(_data, 0, newData, 0, newLen);
        } // LEFT justified, padding at end
        else {
            throw new IllegalArgumentException("TODO");
        } // full 256 bytes + fragment in kcert
        return new PublicKey(newType, newData);
    }

    /**
     * <p>Padding portion of this (type 0) PK based on the Key Cert type given,
     * if any.
     *
     * @param kcert the key certificate
     * @return the trailing padding, or a shared empty array if there is no
     * padding or the type is unknown
     * @throws IllegalStateException if this is already typed to a different type
     * @since 0.9.42
     */
    public byte[] getPadding(KeyCertificate kcert) {
        if (_data == null) {
            throw new IllegalStateException();
        }
        EncType newType = kcert.getEncType();
        if (_type == newType || newType == null) {
            return EMPTY;
        }
        if (_type != EncType.ELGAMAL_2048) {
            throw new IllegalStateException("Cannot convert " + _type + " to " + newType);
        }
        int newLen = newType.getPubkeyLen();
        if (newLen >= KEYSIZE_BYTES) {
            return EMPTY;
        }
        int padLen = KEYSIZE_BYTES - newLen;
        byte[] pad = new byte[padLen];
        System.arraycopy(_data, _data.length - padLen, pad, 0, padLen);
        return pad;
    }

    /**
     * <p>Clears the public key cache.
     *
     * @since 0.9.17
     */
    public static void clearCache() {
        _cache.clear();
    }

    /**
     * <p>The key as eight characters of its Base 64, the form a log line names a key
     * by. Enough to match one key across lines and to see that two keys differ;
     * the whole key - 344 characters for an ElGamal one - is unreadable there and
     * is not what a reader greps for.
     * <p>
     * Unbracketed, deliberately: the console log viewer turns any bracketed
     * eight characters into a lease-set link and any bracketed six into a router
     * link, and a key is neither, so a bracketed key prefix is a link to an
     * object that does not exist.
     *
     * @return the first eight characters of the key's Base 64, or "no key" for a
     *         key with no data
     * @since 0.9.72+
     */
    public String fingerprint() {
        String b64 = toBase64();
        return b64 == null ? "no key" : b64.substring(0, Math.min(8, b64.length()));
    }

    /**
     * <p>String representation showing type and data size.
     *
     * @since 0.9.38
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(64);
        // The bracket opened here is closed by the append below - closing it in
        // the known-type branch as well printed "[ELG2P256]] ->" on every public
        // key the router logged.
        buf.append((_type != null) ? "[" + _type.toString() : "[Unknown type: " + _unknownTypeCode).append("] -> ");
        if (_data != null) {
            int length = length();
            if (length <= 32) {
                buf.append("[").append(toBase64()).append("]");
            } else {
                buf.append("Size: ").append(length).append(" bytes");
            }
        }
        return buf.toString();
    }

    /**
     * <p>Hash code combining the type and data.
     *
     * @since 0.9.42
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_type) ^ super.hashCode();
    }

    /**
     * <p>Compares this public key with another object for equality.
     *
     * @since 0.9.42
     */
    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (obj == null || !(obj instanceof PublicKey)) {
            return false;
        }
        PublicKey s = (PublicKey) obj;
        return _type == s._type && Arrays.equals(_data, s._data);
    }
}
